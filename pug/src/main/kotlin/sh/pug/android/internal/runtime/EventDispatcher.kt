package sh.pug.android.internal.runtime

import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import sh.pug.android.internal.event.MAX_BATCH_BYTES
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.protocol.EVENTS
import sh.pug.android.internal.protocol.Gate
import sh.pug.android.internal.queue.EventQueue
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.transport.Transport
import sh.pug.android.internal.transport.TransportException
import sh.pug.android.internal.wire.BatchCreateResponse
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.InvalidEvent

internal const val RETRY_FLOOR_MS: Long = 1_000L
internal const val RETRY_CAP_MS: Long = 5 * 60 * 1_000L
private const val RETRY_JITTER = 0.2
private const val MAX_INVALID_REPORTED = 3

/**
 * Delivers queued events: a batch goes out once [maxSize] are pending, [maxWaitMs] after the first of
 * them, or on request, and only one batch is in flight at a time. A transient failure returns the
 * batch to the queue and retries with exponential backoff, during which size triggers
 * wait for the retry; a permanent one drops it. While [gate] holds events, nothing is sent and no
 * timer starts: they stay queued until a flush finds them allowed. A batch answered unimplemented
 * whose re-ask brings no fresh answer parks the same way, ahead of the events behind it, until
 * [gateChanged] or a drain. Confined to the SDK worker, like the queue it drives.
 */
internal class EventDispatcher(
    private val queue: EventQueue,
    private val transport: Transport,
    private val logger: SafeLogger,
    private val scope: CoroutineScope,
    private val maxSize: Int,
    private val maxWaitMs: Long,
    private val random: Random,
    private val gate: Gate,
) {
    private var sender: Job? = null
    private var draining = false
    private var timer: Job? = null
    private var failures = 0

    // Set when a re-ask brings no fresh answer: nothing is sent and no timer starts until the gate settles
    // again or a drain. A purge clears it, leaving nothing to wait for.
    private var parked = false

    // Set by the first failed send in a row, whose warning says the rest go to debug; cleared once the
    // server answers.
    private var warned = false

    // Immediate events awaiting their send, which teardown puts back in the queue should it stop waiting.
    private val sendingNow = ArrayList<Event>()

    // Bumped by clear(), so an immediate send that fails after a purge does not refill the queue.
    private var generation = 0
    private var closed = false
    private var disposed = false

    /** Events not yet delivered, a batch in flight included. */
    val undelivered: Int get() = queue.totalSize

    /** Events restored from storage go out [maxWaitMs] after start, like new ones, unless events hold. */
    fun start() {
        if (queue.size > 0 && gate.allows(EVENTS)) schedule(maxWaitMs)
    }

    fun enqueue(event: Event) {
        queue.push(event)
        if (parked || !gate.allows(EVENTS)) return
        if (queue.size >= maxSize && failures == 0) send() else schedule(maxWaitMs)
    }

    /**
     * Sends [event] on its own right away. It joins the queue if events hold or a batch is parked, or if
     * the send fails transiently.
     */
    fun sendNow(event: Event) {
        if (parked || !gate.allows(EVENTS)) {
            queue.push(event)
            return
        }
        val generationAtSend = generation
        sendingNow.add(event)
        scope.launch {
            val outcome =
                try {
                    deliver(listOf(event), generationAtSend)
                } finally {
                    sendingNow.remove(event)
                }
            if (outcome == Outcome.Settled || disposed || generation != generationAtSend) return@launch
            queue.push(event)
            when (outcome) {
                is Outcome.Retry -> retryLater(outcome.failure, events = 1)
                is Outcome.Parked -> park(outcome.failure, events = 1)
                Outcome.Held, Outcome.Settled -> Unit
            }
        }
    }

    /** Sends the pending events now, unless a retry is being waited out. */
    fun flush() {
        if (failures == 0) send()
    }

    /**
     * The gate settled, answered or not. A parked batch goes again now, whatever failures are counted, and
     * so do events whose retry came due while they held, since no timer is left to send them.
     */
    fun gateChanged() {
        if (parked || timer?.isActive != true) {
            parked = false
            send()
        } else {
            flush()
        }
    }

    /**
     * Sends every pending event now, through a backoff, and through a parked batch when [unpark] is set, as going
     * to the background and destroy do. The app's own flush() leaves a parked batch to the gate, so an app that
     * flushes often can't resend a batch the server refused. The job ends once the queue is empty or a send fails.
     */
    fun drain(unpark: Boolean = true): Job {
        draining = true
        if (unpark) parked = false
        return send()
    }

    /** Drops every event, a batch in flight included, and returns how many there were. */
    fun clear(): Int {
        generation++
        parked = false
        cancelTimer()
        sendingNow.clear()
        return queue.clear()
    }

    /** Stops timed sends and retries. Sends in flight still settle, and what stays queued stays stored. */
    fun close() {
        closed = true
        cancelTimer()
    }

    /**
     * From here on nothing touches the queue, whose storage may then belong to a successor client.
     * Immediate events still in flight are queued first, so they are kept for the next launch.
     */
    fun dispose() {
        close()
        for (event in sendingNow) queue.push(event)
        sendingNow.clear()
        disposed = true
    }

    private fun send(): Job {
        sender?.takeIf { it.isActive }?.let { return it }
        cancelTimer()
        return scope.launch { sendBatches() }.also { sender = it }
    }

    private suspend fun sendBatches() {
        try {
            while (true) {
                // Held or parked, nothing is sent and no timer starts. The gate is consulted only with events
                // to send, so an app that sends nothing never logs a hold.
                if (queue.size > 0 && (parked || !gate.allows(EVENTS))) return
                val batch = queue.lock(maxSize, MAX_BATCH_BYTES) ?: break
                val generationAtSend = generation
                val outcome = deliver(batch.events, generationAtSend)
                if (disposed) return
                // Purged while in flight: there is nothing to put back or to back off for.
                if (generation != generationAtSend) continue
                when (outcome) {
                    Outcome.Settled -> queue.commit(batch)

                    Outcome.Held -> {
                        queue.rollback(batch)
                        return
                    }

                    is Outcome.Retry -> {
                        queue.rollback(batch)
                        retryLater(outcome.failure, batch.events.size)
                        return
                    }

                    is Outcome.Parked -> {
                        queue.rollback(batch)
                        park(outcome.failure, batch.events.size)
                        return
                    }
                }
                if (!draining && queue.size < maxSize) break
            }
            if (queue.size > 0) schedule(maxWaitMs)
        } finally {
            draining = false
        }
    }

    /** Sends [events] and logs the outcome. */
    private suspend fun deliver(events: List<Event>, generationAtSend: Int): Outcome {
        val response =
            try {
                transport.sendBatch(events)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TransportException) {
                return failed(e, events, generationAtSend)
            } catch (t: Throwable) {
                // A bug rather than the network, so a retry would fail the same way.
                logger.error("${eventCount(events.size)} dropped: the send failed unexpectedly", t)
                return Outcome.Settled
            }
        recovered()
        when {
            response == null -> logger.warn(
                "Sent ${eventCount(events.size)}, but the server's answer could not be read: " +
                    "any events it dropped are not reported",
            )

            response.accepted < events.size -> warnPartiallyAccepted(response, events)
        }
        if (logger.isDebugEnabled) logger.debug("Sent ${eventCount(events.size)}")
        return Outcome.Settled
    }

    // Unimplemented asks the gate again before anything is dropped: a server that stopped serving events
    // holds them instead.
    private suspend fun failed(failure: TransportException, events: List<Event>, generationAtSend: Int): Outcome {
        if (!failure.isPermanent) return Outcome.Retry(failure)
        if (failure.code == RpcCode.UNIMPLEMENTED) {
            val fresh = gate.recheck()
            // Purged or disposed during the re-ask: nothing is left to keep, or to report dropped.
            if (disposed || generation != generationAtSend) return Outcome.Settled
            // With no fresh answer, the last one is what this call just contradicted, so it decides nothing:
            // the events wait for the gate to settle again, on its failure backoff, never going at once.
            if (!fresh) return Outcome.Parked(failure)
            recovered()
            if (!gate.allows(EVENTS)) return Outcome.Held
        } else {
            recovered()
        }
        logger.error("${eventCount(events.size)} dropped: rejected by the server (${failure.detail})", failure)
        return Outcome.Settled
    }

    // The batch is not sent again, so this warning is the only trace of the events the server dropped.
    private fun warnPartiallyAccepted(response: BatchCreateResponse, events: List<Event>) {
        val reasons = response.droppedByReason.toSortedMap().entries.joinToString { "${it.key}: ${it.value}" }
        val detail = if (reasons.isEmpty()) "" else " (dropped: $reasons)"
        val invalid = invalidDetail(response.invalidEvents, events)
        logger.warn("The server accepted ${response.accepted} of ${eventCount(events.size)}$detail$invalid")
    }

    private fun invalidDetail(invalid: List<InvalidEvent>, events: List<Event>): String {
        if (invalid.isEmpty()) return ""
        val described = invalid.take(MAX_INVALID_REPORTED).map { describe(it, events) }
        val rest = invalid.size - described.size
        val parts = if (rest > 0) described + "and $rest more" else described
        return ". Invalid events: ${parts.joinToString(" | ")}"
    }

    private fun describe(invalid: InvalidEvent, events: List<Event>): String {
        val kind = events.getOrNull(invalid.index.toInt())?.kind
        val event = if (kind == null) "event ${invalid.index}" else "\"$kind\""
        return "$event: ${invalid.violations.joinToString("; ")}"
    }

    private fun retryLater(failure: TransportException, events: Int) {
        failures++
        cancelTimer()
        if (closed) {
            keptInQueue(failure, events)
            return
        }
        val delayMs = retryDelayMs()
        reportFailure(failure, events, "retrying in $delayMs ms")
        schedule(delayMs)
    }

    private fun park(failure: TransportException, events: Int) {
        parked = true
        cancelTimer()
        if (closed) {
            keptInQueue(failure, events)
        } else {
            reportFailure(failure, events, "retrying once CheckCompatibility is asked again")
        }
    }

    private fun keptInQueue(failure: TransportException, events: Int) {
        logger.warn("Sending ${eventCount(events)} failed (${failure.detail}); kept in the queue", failure)
    }

    // Only the first failure in a row is a warning, so that an outage logs one.
    private fun reportFailure(failure: TransportException, events: Int, next: String) {
        val reason = "Sending ${eventCount(events)} failed (${failure.detail}); $next"
        if (warned) {
            logger.debug(reason)
        } else {
            warned = true
            logger.warn("$reason. Until a send succeeds, failures are logged at debug level", failure)
        }
    }

    // The server answered, so a retry timer waiting out a failing server has nothing left to wait for.
    private fun recovered() {
        warned = false
        if (failures == 0) return
        failures = 0
        if (timer?.isActive == true) {
            cancelTimer()
            schedule(maxWaitMs)
        }
    }

    private fun retryDelayMs(): Long {
        val base = maxOf(maxWaitMs, RETRY_FLOOR_MS)
        val cap = maxOf(base, RETRY_CAP_MS)
        var delayMs = base
        repeat(minOf(failures - 1, 32)) {
            if (delayMs < cap) delayMs = minOf(delayMs * 2, cap)
        }
        return (delayMs * (1 + RETRY_JITTER * (2 * random.nextDouble() - 1))).toLong()
    }

    private fun schedule(delayMs: Long) {
        if (closed || timer?.isActive == true) return
        timer =
            scope.launch {
                delay(delayMs)
                timer = null
                send()
            }
    }

    private fun cancelTimer() {
        timer?.cancel()
        timer = null
    }

    // What became of a send: settled (delivered, dropped, or purged meanwhile), held by the gate, to retry,
    // or parked until the gate settles again.
    private sealed interface Outcome {
        data object Settled : Outcome

        data object Held : Outcome

        class Retry(val failure: TransportException) : Outcome

        class Parked(val failure: TransportException) : Outcome
    }
}

internal fun eventCount(events: Int): String = if (events == 1) "1 event" else "$events events"
