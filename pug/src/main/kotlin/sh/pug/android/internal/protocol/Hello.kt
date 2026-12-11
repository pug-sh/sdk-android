package sh.pug.android.internal.protocol

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.pug.android.SDK_VERSION
import sh.pug.android.internal.Clock
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.transport.Transport
import sh.pug.android.internal.transport.TransportException
import sh.pug.android.internal.wire.HelloRequest
import sh.pug.android.internal.wire.ProtocolPackage

private const val SDK_NAME = "sdk-android"
private const val SDK = "$SDK_NAME $SDK_VERSION"
private const val COMPAT = "https://compat.pugs.dev/#"
private const val FIRST_RETRY_MS = 5_000L
private const val FIVE_MINUTES_MS = 300_000L
private const val HOUR_MS = 3_600_000L
private const val JITTER = 0.2

// public.protocol.v1.PackageStatus. A status is kept as its number, so one newer than this release reads as
// unknown rather than failing to decode.
private const val STATUS_SERVED = 1
private const val STATUS_DEPRECATED = 2
private const val STATUS_DISABLED = 3
private const val STATUS_REMOVED = 4

/** What a send path asks before it sends. */
internal interface Gate {
    /** Whether the latest answer lets [pkg] run. */
    fun allows(pkg: String): Boolean

    /**
     * Asks now, or joins the ask in flight, and returns once it settles: true when an answer landed meanwhile.
     * Returns false at once while paused or destroyed.
     */
    suspend fun recheck(): Boolean
}

/**
 * The server's answer to Hello: which packages it serves, at which minor. A package the answer doesn't let
 * run is held: kept, not sent, and logged once. The answer lives in memory, per launch.
 *
 * Confined to the SDK worker: [scope] must run on it.
 */
internal class Hello(
    private val transport: Transport,
    private val logger: SafeLogger,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val random: Random,
    private val queueCap: Int,
    private val requires: Map<String, Int> = REQUIRES,
) : Gate {
    private val request = HelloRequest(SDK_NAME, SDK_VERSION, requires)
    private var answer: Answer? = null
    private var answeredAt = 0L

    // Counts the answers landed, so that a recheck can tell whether the ask it waited for brought one.
    private var answers = 0
    private var failures = 0
    private var inFlight: Job? = null
    private var timer: Job? = null

    // Paused until start(), so with consent denied at launch, or in dryRun, nothing asks.
    private var paused = true
    private var destroyed = false
    private val listeners = mutableListOf<() -> Unit>()

    // Packages an operation has consulted the gate for: only those get a hold line.
    private val asked = mutableSetOf<String>()
    private val logged = mutableMapOf<String, String>()
    private val warned = mutableSetOf<String>()

    /** Asks at once: the first ask, or again after [pause]. Idempotent while an ask is in flight. */
    fun start() {
        if (destroyed || !paused) return
        paused = false
        if (inFlight == null) ask()
    }

    /** Stops asking: cancels the timer. An ask in flight still lands, and schedules nothing. */
    fun pause() {
        paused = true
        cancelTimer()
    }

    /**
     * For teardown: pauses, and ends the ask in flight, so that a send waiting on its re-ask returns at once
     * with no fresh answer and destroy never waits for Hello. The last answer still decides the final flush.
     */
    fun close() {
        pause()
        inFlight?.cancel()
        inFlight = null
    }

    /** Also logs a hold once, its end at info and a deprecation once; past an hour, refreshes in the background. */
    override fun allows(pkg: String): Boolean {
        if (destroyed) return false
        asked += pkg
        if (stale()) ask()
        return report(pkg)
    }

    override suspend fun recheck(): Boolean {
        if (destroyed || paused) return false
        val before = answers
        (inFlight ?: ask()).join()
        return answers != before
    }

    /** Asks at once while any package holds or no answer is known, unless paused or in flight. */
    fun foreground() {
        if (destroyed || paused || inFlight != null) return
        if (holdsAny()) ask()
    }

    /** Runs [listener] on the worker after every settled ask, failures included. */
    fun onChange(listener: () -> Unit) {
        listeners += listener
    }

    /** Stops for good; an answer in flight is ignored. */
    fun destroy() {
        destroyed = true
        cancelTimer()
        // A cancelled ask never resumes past its suspension, even with its answer already on the way back,
        // and a recheck() joined on it returns: nothing waits for Hello past destroy.
        inFlight?.cancel()
        inFlight = null
        listeners.clear()
    }

    private fun ask(): Job {
        cancelTimer()
        return scope.launch {
            val answer =
                try {
                    Answer.Packages(transport.hello(request).packages)
                } catch (e: TransportException) {
                    // Only Unimplemented means the server is older than CheckCompatibility; anything else is a
                    // failure to retry.
                    if (e.code != RpcCode.UNIMPLEMENTED) {
                        land { retryLater(e) }
                        return@launch
                    }
                    Answer.NoHello
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The transport wraps every failure it expects, so this is a bug. It fails the ask like any other:
                    // ending without land() would leave inFlight on a finished job, and nothing would ask again.
                    land { retryLater(TransportException(RpcCode.INTERNAL, "unexpected ${e.javaClass.simpleName}", e)) }
                    return@launch
                }
            land { answered(answer) }
        }.also { inFlight = it }
    }

    // Records what an ask learned, then reports the packages asked for and runs the listeners.
    private fun land(record: () -> Unit) {
        inFlight = null
        record()
        for (pkg in asked) report(pkg)
        listeners.forEach { it() }
    }

    private fun answered(answer: Answer) {
        failures = 0
        answers++
        this.answer = answer
        answeredAt = clock.nowMillis()
        if (holdsAny()) schedule(jitter(FIVE_MINUTES_MS))
    }

    // A failed refresh keeps the last answer.
    private fun retryLater(failure: TransportException) {
        failures++
        val delayMs = retryDelayMs()
        if (answer == null && failures == 1) {
            logger.warn(
                "CheckCompatibility failed (${failure.detail}); nothing is sent until the server answers. " +
                    "Retrying in $delayMs ms; until it answers, failures are logged at debug level",
                failure,
            )
        } else {
            logger.debug("CheckCompatibility failed (${failure.detail}); retrying in $delayMs ms")
        }
        schedule(delayMs)
    }

    // An hour-old answer is asked again by the next operation that consults it, in the background: no timer
    // runs only to refresh, and a pending timer asks anyway.
    private fun stale(): Boolean =
        answer != null && !paused && inFlight == null && timer == null && clock.nowMillis() - answeredAt >= HOUR_MS

    // With no answer yet, nothing runs either.
    private fun holdsAny(): Boolean = requires.keys.any { verdict(it) !is Verdict.Runs }

    // Logs a hold once per line, its end at info and a deprecation once per package; returns whether pkg may run.
    private fun report(pkg: String): Boolean {
        val verdict = verdict(pkg)
        val held = logged[pkg]
        when (verdict) {
            is Verdict.Holds -> if (verdict.line != held) {
                logger.error(verdict.line)
                logged[pkg] = verdict.line
            }

            is Verdict.Runs -> {
                val entry = verdict.entry
                if (held != null) {
                    logged -= pkg
                    logger.info("the server now serves $pkg minor ${entry.minor}; sending held ${operation(pkg)}.")
                }
                if (entry.status == STATUS_DEPRECATED && warned.add(pkg)) logger.warn(deprecation(entry))
            }

            Verdict.Waiting -> Unit
        }
        return verdict is Verdict.Runs
    }

    private fun verdict(pkg: String): Verdict {
        val packages =
            when (val answer = answer) {
                null -> return Verdict.Waiting

                Answer.NoHello ->
                    return olderServer(
                        pkg,
                        "this server doesn't answer CheckCompatibility, so it is older than $SDK supports",
                    )

                is Answer.Packages -> answer.packages
            }
        val need = requires.getValue(pkg)
        val needs = "$SDK needs minor $need or later"
        // A package listed twice: the first entry counts.
        val entry =
            packages.firstOrNull { it.name == pkg }
                ?: return olderServer(pkg, "this server doesn't serve $pkg yet, and $needs")
        return when (entry.status) {
            STATUS_SERVED, STATUS_DEPRECATED ->
                if (entry.minor >= need) {
                    Verdict.Runs(entry)
                } else {
                    olderServer(pkg, "this server serves $pkg minor ${entry.minor}, and $needs")
                }

            STATUS_DISABLED -> unavailable(pkg, "this server has $pkg turned off")

            STATUS_REMOVED -> unavailable(pkg, "this server no longer serves $pkg; upgrade $SDK_NAME past $SDK_VERSION")

            // A status newer than this release, or none: holding loses nothing, running might.
            else -> unavailable(pkg, "this server marks $pkg with a status $SDK doesn't know; upgrade $SDK_NAME")
        }
    }

    // Behind, missing or older than CheckCompatibility: what is held waits for a server upgrade. Links
    // the SDK's anchor.
    private fun olderServer(pkg: String, facts: String) =
        Verdict.Holds("holding ${operation(pkg)}: $facts. ${kept(pkg)} $COMPAT$SDK_NAME")

    // Disabled, removed or a status this release doesn't know. Links the package's anchor.
    private fun unavailable(pkg: String, facts: String) =
        Verdict.Holds("holding ${operation(pkg)}: $facts. $COMPAT$pkg")

    // REQUIRES names exactly EVENTS and PROFILES (PackagesTest), so a package other than events is identify's.
    private fun operation(pkg: String) = if (pkg == EVENTS) "events" else "identify"

    private fun kept(pkg: String) = if (pkg == EVENTS) {
        "They are kept (up to $queueCap) and sent once the server is upgraded."
    } else {
        "The latest identify is kept and sent once the server is upgraded."
    }

    private fun deprecation(entry: ProtocolPackage): String {
        val pkg = entry.name
        val notice =
            if (entry.sunset.isEmpty()) {
                "this server has deprecated $pkg"
            } else {
                "pug releases from ${entry.sunset} may stop serving $pkg"
            }
        return "$notice; upgrade $SDK_NAME. $COMPAT$pkg"
    }

    private fun schedule(delayMs: Long) {
        if (paused) return
        timer =
            scope.launch {
                delay(delayMs)
                timer = null
                ask()
            }
    }

    private fun cancelTimer() {
        timer?.cancel()
        timer = null
    }

    // 5 s, doubling, capped at 5 minutes, as the dispatcher's retry grows.
    private fun retryDelayMs(): Long {
        var delayMs = FIRST_RETRY_MS
        repeat(minOf(failures - 1, 32)) {
            if (delayMs < FIVE_MINUTES_MS) delayMs = minOf(delayMs * 2, FIVE_MINUTES_MS)
        }
        return jitter(delayMs)
    }

    // Plus or minus 20%, the dispatcher's formula, so the devices a deploy restarted don't all ask again in step.
    private fun jitter(ms: Long): Long = (ms * (1 + JITTER * (2 * random.nextDouble() - 1))).toLong()

    private sealed interface Answer {
        class Packages(val packages: List<ProtocolPackage>) : Answer

        // CheckCompatibility itself answered Unimplemented: the server is older than it, and every package
        // holds.
        data object NoHello : Answer
    }

    private sealed interface Verdict {
        // No answer yet: nothing runs, and the ask logs its own failures.
        data object Waiting : Verdict

        class Runs(val entry: ProtocolPackage) : Verdict

        class Holds(val line: String) : Verdict
    }
}
