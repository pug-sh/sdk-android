@file:OptIn(ExperimentalCoroutinesApi::class)

package sh.pug.android.internal.protocol

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import sh.pug.android.SDK_VERSION
import sh.pug.android.internal.Clock
import sh.pug.android.internal.FixedRandom
import sh.pug.android.internal.RecordingLogger
import sh.pug.android.internal.runtime.FakeTransport
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.transport.TransportException
import sh.pug.android.internal.wire.HelloRequest
import sh.pug.android.internal.wire.HelloResponse
import sh.pug.android.internal.wire.ProtocolPackage

class HelloTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    private val transport = FakeTransport { scheduler.currentTime }
    private val logger = RecordingLogger()

    @AfterTest
    fun cancelScope() {
        scope.cancel()
    }

    @Test
    fun `asks with the SDK's name, release and requirements`() {
        hello().start()
        scheduler.runCurrent()

        assertEquals(listOf(HelloRequest("sdk-android", SDK_VERSION, REQUIRES)), transport.helloRequests)
    }

    @Test
    fun `runs a package served at the minor it needs`() {
        val hello = hello(requires = mapOf(EVENTS to 2, PROFILES to 1))
        transport.answerNextHello(answer(entry(EVENTS, minor = 2), entry(PROFILES, minor = 3)))

        hello.start()
        scheduler.runCurrent()

        assertTrue(hello.allows(EVENTS))
        assertTrue(hello.allows(PROFILES))
        assertEquals(emptyList(), logger.entries)
    }

    @Test
    fun `holds a package served at a lower minor and says both minors`() {
        val hello = hello(requires = mapOf(EVENTS to 2, PROFILES to 2))
        transport.answerNextHello(
            answer(entry(EVENTS, minor = 1), entry(PROFILES, minor = 1, status = DEPRECATED)),
        )

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertFalse(hello.allows(PROFILES))
        assertEquals(
            listOf(
                "holding events: this server serves sdk.events.v1 minor 1, and sdk-android $SDK_VERSION needs " +
                    "minor 2 or later. They are kept (up to 1000) and sent once the server is upgraded. " +
                    "https://compat.pugs.dev/#sdk-android",
                "holding identify: this server serves sdk.profiles.v1 minor 1, and sdk-android $SDK_VERSION " +
                    "needs minor 2 or later. The latest identify is kept and sent once the server is upgraded. " +
                    "https://compat.pugs.dev/#sdk-android",
            ),
            logger.errors,
        )
        // A deprecation is worth a warning only for a package that runs.
        assertEquals(emptyList(), logger.warnings)
    }

    @Test
    fun `holds a package the answer doesn't list`() {
        val hello = hello()
        transport.answerNextHello(answer(entry(PROFILES)))

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertTrue(hello.allows(PROFILES))
        assertEquals(
            listOf(
                "holding events: this server doesn't serve sdk.events.v1 yet, and sdk-android $SDK_VERSION needs " +
                    "minor 1 or later. They are kept (up to 1000) and sent once the server is upgraded. " +
                    "https://compat.pugs.dev/#sdk-android",
            ),
            logger.errors,
        )
    }

    @Test
    fun `holds a disabled package`() {
        val hello = hello()
        transport.answerNextHello(answer(entry(EVENTS, status = DISABLED), entry(PROFILES)))

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertEquals(
            listOf("holding events: this server has sdk.events.v1 turned off. https://compat.pugs.dev/#sdk.events.v1"),
            logger.errors,
        )
    }

    @Test
    fun `holds a removed package and asks for an upgrade`() {
        val hello = hello()
        transport.answerNextHello(answer(entry(EVENTS, status = REMOVED), entry(PROFILES)))

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertEquals(
            listOf(
                "holding events: this server no longer serves sdk.events.v1; upgrade sdk-android past " +
                    "$SDK_VERSION. https://compat.pugs.dev/#sdk.events.v1",
            ),
            logger.errors,
        )
    }

    @Test
    fun `holds an unspecified or unknown status and asks for an upgrade`() {
        val hello = hello()
        transport.answerNextHello(answer(entry(EVENTS, status = 0), entry(PROFILES, status = 9)))

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertFalse(hello.allows(PROFILES))
        assertEquals(
            listOf(
                "holding events: this server marks sdk.events.v1 with a status sdk-android $SDK_VERSION doesn't " +
                    "know; upgrade sdk-android. https://compat.pugs.dev/#sdk.events.v1",
                "holding identify: this server marks sdk.profiles.v1 with a status sdk-android $SDK_VERSION " +
                    "doesn't know; upgrade sdk-android. https://compat.pugs.dev/#sdk.profiles.v1",
            ),
            logger.errors,
        )
    }

    @Test
    fun `the first of two entries for a package counts`() {
        val hello = hello()
        transport.answerNextHello(answer(entry(EVENTS, status = DISABLED), entry(EVENTS), entry(PROFILES)))
        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))

        transport.answerNextHello(answer(entry(EVENTS), entry(EVENTS, status = DISABLED), entry(PROFILES)))
        recheck(hello)

        assertTrue(hello.allows(EVENTS))
    }

    @Test
    fun `warns once about a deprecated package, with its sunset or without`() {
        val hello = hello()
        val deprecated =
            answer(entry(EVENTS, status = DEPRECATED, sunset = "2027-06-01"), entry(PROFILES, status = DEPRECATED))
        transport.answerNextHello(deprecated)
        hello.start()
        scheduler.runCurrent()

        assertTrue(hello.allows(EVENTS))
        assertTrue(hello.allows(PROFILES))
        transport.answerNextHello(deprecated)
        recheck(hello)
        assertTrue(hello.allows(EVENTS))

        assertEquals(
            listOf(
                "pug releases from 2027-06-01 may stop serving sdk.events.v1; upgrade sdk-android. " +
                    "https://compat.pugs.dev/#sdk.events.v1",
                "this server has deprecated sdk.profiles.v1; upgrade sdk-android. " +
                    "https://compat.pugs.dev/#sdk.profiles.v1",
            ),
            logger.warnings,
        )
    }

    @Test
    fun `holds everything when Hello answers unimplemented`() {
        val hello = hello()
        transport.failNextHello(RpcCode.UNIMPLEMENTED)

        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertFalse(hello.allows(PROFILES))
        assertEquals(
            listOf(
                "holding events: this server doesn't answer CheckCompatibility, so it is older than sdk-android " +
                    "$SDK_VERSION supports. They are kept (up to 1000) and sent once the server is upgraded. " +
                    "https://compat.pugs.dev/#sdk-android",
                "holding identify: this server doesn't answer CheckCompatibility, so it is older than sdk-android " +
                    "$SDK_VERSION supports. The latest identify is kept and sent once the server is upgraded. " +
                    "https://compat.pugs.dev/#sdk-android",
            ),
            logger.errors,
        )
        // An answer, not a failure: nothing says CheckCompatibility failed.
        assertEquals(emptyList(), logger.warnings)
    }

    @Test
    fun `re-asks a hold every 5 minutes, an unimplemented answer included`() {
        val hello = hello(requires = mapOf(EVENTS to 2, PROFILES to 1))
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        transport.answerNextHello(answer(entry(EVENTS, minor = 1), entry(PROFILES)))
        hello.start()
        scheduler.runCurrent()

        scheduler.advanceTimeBy(299_999)
        scheduler.runCurrent()
        assertEquals(listOf(0L), transport.helloTimes)

        scheduler.advanceTimeBy(1)
        scheduler.runCurrent()
        assertEquals(listOf(0L, 300_000L), transport.helloTimes)

        // The second answer holds too; the third serves both, which leaves no timer.
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(0L, 300_000L, 600_000L), transport.helloTimes)
    }

    @Test
    fun `sends nothing before the first answer and retries a failed Hello at 5 s, doubling to 5 minutes`() {
        val hello = hello()
        repeat(8) { transport.failNextHello(RpcCode.UNAVAILABLE) }

        hello.start()
        scheduler.runCurrent()
        assertFalse(hello.allows(EVENTS))
        scheduler.advanceTimeBy(615_000)
        scheduler.runCurrent()

        assertEquals(
            listOf(0L, 5_000L, 15_000L, 35_000L, 75_000L, 155_000L, 315_000L, 615_000L),
            transport.helloTimes,
        )
        assertFalse(hello.allows(EVENTS))
        assertFalse(hello.allows(PROFILES))
        assertEquals(emptyList(), logger.errors)
    }

    @Test
    fun `warns on the first failed Hello in a row, then logs at debug`() {
        val hello = hello()
        transport.failNextHello(RpcCode.UNAVAILABLE)
        transport.failNextHello(RpcCode.DEADLINE_EXCEEDED)

        hello.start()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        val warning = logger.entries.single { it.level == "warn" }
        assertEquals(
            "CheckCompatibility failed (unavailable: scripted); nothing is sent until the server answers. " +
                "Retrying in 5000 ms; until it answers, failures are logged at debug level",
            warning.message,
        )
        assertEquals(RpcCode.UNAVAILABLE, (warning.throwable as TransportException).code)
        assertEquals(
            listOf("CheckCompatibility failed (deadline_exceeded: scripted); retrying in 10000 ms"),
            logger.debugs,
        )
    }

    @Test
    fun `an exception the transport doesn't wrap fails the ask, and the next ask answers`() {
        val hello = hello()
        transport.throwNextHello(IllegalStateException("a bug"))
        transport.answerNextHello(answer(entry(EVENTS), entry(PROFILES)))

        hello.start()
        scheduler.runCurrent()
        assertFalse(hello.allows(EVENTS))
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(listOf(0L, 5_000L), transport.helloTimes)
        assertTrue(hello.allows(EVENTS))
        val warning = logger.entries.single { it.level == "warn" }
        assertEquals(
            "CheckCompatibility failed (internal: unexpected IllegalStateException); nothing is sent until the " +
                "server answers. Retrying in 5000 ms; until it answers, failures are logged at debug level",
            warning.message,
        )
        assertTrue(warning.throwable?.cause is IllegalStateException)
    }

    @Test
    fun `a failed refresh keeps the last answer`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOUR)
        transport.failNextHello(RpcCode.UNAVAILABLE)

        assertTrue(hello.allows(EVENTS))
        scheduler.runCurrent()

        assertTrue(hello.allows(EVENTS))
        assertEquals(listOf("CheckCompatibility failed (unavailable: scripted); retrying in 5000 ms"), logger.debugs)
        assertEquals(emptyList(), logger.warnings)
        // It retries on the failure backoff.
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        assertEquals(listOf(0L, HOUR, HOUR + 5_000), transport.helloTimes)
    }

    @Test
    fun `refreshes an hour-old answer at the next allows, without waiting for it`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()

        scheduler.advanceTimeBy(HOUR - 1)
        assertTrue(hello.allows(EVENTS))
        // No timer idles waiting for the hour: only an operation asks.
        scheduler.advanceTimeBy(2 * HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(0L), transport.helloTimes)

        transport.holdHello()
        assertTrue(hello.allows(EVENTS))
        scheduler.runCurrent()
        assertTrue(hello.allows(PROFILES))
        scheduler.runCurrent()

        assertEquals(listOf(0L, 3 * HOUR - 1), transport.helloTimes)
        transport.releaseHello()
        scheduler.runCurrent()
    }

    @Test
    fun `concurrent rechecks share one ask`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()
        transport.holdHello()

        val first = scope.async { hello.recheck() }
        val second = scope.async { hello.recheck() }
        scheduler.runCurrent()
        assertEquals(2, transport.helloRequests.size)
        assertTrue(first.isActive && second.isActive)

        transport.releaseHello()
        scheduler.runCurrent()
        // Each caller learns that the shared ask brought a fresh answer.
        assertTrue(first.getCompleted() && second.getCompleted())
        assertEquals(2, transport.helloRequests.size)
    }

    @Test
    fun `recheck reports whether it brought a fresh answer`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()

        assertTrue(recheck(hello))
        // A failed re-ask keeps the last answer, which it does not make fresh.
        transport.failNextHello(RpcCode.UNAVAILABLE)
        assertFalse(recheck(hello))
        assertTrue(hello.allows(EVENTS))
        // No Hello at all is an answer.
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        assertTrue(recheck(hello))
        assertFalse(hello.allows(EVENTS))
    }

    @Test
    fun `foreground asks at once while holding or failing, never while running`() {
        val hello = hello(requires = mapOf(EVENTS to 2, PROFILES to 1))
        transport.failNextHello(RpcCode.UNAVAILABLE)
        hello.start()
        scheduler.runCurrent()

        // Failing: asks at once rather than at the 5 s retry, whose timer goes.
        scheduler.advanceTimeBy(1_000)
        hello.foreground()
        scheduler.advanceTimeBy(10_000)
        scheduler.runCurrent()
        assertEquals(listOf(0L, 1_000L), transport.helloTimes)

        // Running: no ask.
        hello.foreground()
        scheduler.runCurrent()
        assertEquals(2, transport.helloRequests.size)

        // Holding: asks at once, and a second foreground joins the ask in flight.
        transport.answerNextHello(answer(entry(EVENTS, minor = 1), entry(PROFILES)))
        recheck(hello)
        transport.holdHello()
        hello.foreground()
        hello.foreground()
        scheduler.runCurrent()
        assertEquals(4, transport.helloRequests.size)
        transport.releaseHello()
        scheduler.runCurrent()
    }

    @Test
    fun `pause stops every timer, and start asks again at once`() {
        val hello = hello()
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        hello.start()
        scheduler.runCurrent()

        // The hold's re-check.
        hello.pause()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(0L), transport.helloTimes)

        // The failure backoff.
        transport.failNextHello(RpcCode.UNAVAILABLE)
        hello.start()
        scheduler.runCurrent()
        hello.pause()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(0L, HOUR), transport.helloTimes)

        hello.start()
        scheduler.runCurrent()
        assertEquals(listOf(0L, HOUR, 2 * HOUR), transport.helloTimes)
    }

    @Test
    fun `an ask in flight at pause lands and schedules nothing`() {
        val hello = hello()
        transport.holdHello()
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        hello.start()
        scheduler.runCurrent()

        hello.pause()
        transport.releaseHello()
        scheduler.runCurrent()
        assertFalse(hello.allows(EVENTS))
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(1, transport.helloRequests.size)
    }

    @Test
    fun `recheck and foreground ask nothing while paused`() {
        val hello = hello()
        // Paused until the first start.
        hello.foreground()
        assertFalse(recheck(hello))
        assertEquals(emptyList(), transport.helloRequests)

        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        hello.start()
        scheduler.runCurrent()
        hello.pause()
        hello.foreground()

        assertFalse(recheck(hello))
        assertEquals(1, transport.helloRequests.size)
    }

    @Test
    fun `destroy ignores the answer in flight and schedules nothing`() {
        val hello = hello()
        var changes = 0
        hello.onChange { changes++ }
        transport.holdHello()
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        hello.start()
        scheduler.runCurrent()

        hello.destroy()
        transport.releaseHello()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        hello.start()
        hello.foreground()
        recheck(hello)

        assertEquals(1, transport.helloRequests.size)
        assertEquals(0, changes)
        assertFalse(hello.allows(EVENTS))
        assertEquals(emptyList(), logger.entries)
    }

    @Test
    fun `close releases a recheck waiting on the ask in flight and keeps the last answer`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()
        transport.holdHello()
        val recheck = scope.async { hello.recheck() }
        scheduler.runCurrent()
        assertTrue(recheck.isActive)

        hello.close()
        scheduler.runCurrent()

        // Released with no fresh answer; the final flush still goes on the last answer, and nothing asks again.
        assertFalse(recheck.getCompleted())
        assertTrue(hello.allows(EVENTS))
        scheduler.advanceTimeBy(HOUR)
        assertTrue(hello.allows(EVENTS))
        scheduler.runCurrent()
        assertEquals(2, transport.helloRequests.size)
    }

    @Test
    fun `destroy releases a recheck waiting on the ask in flight`() {
        val hello = hello()
        hello.start()
        scheduler.runCurrent()
        transport.holdHello()
        val recheck = scope.async { hello.recheck() }
        scheduler.runCurrent()
        assertTrue(recheck.isActive)

        hello.destroy()
        scheduler.runCurrent()

        // Released with no fresh answer, and a destroyed gate lets nothing run.
        assertFalse(recheck.getCompleted())
        assertFalse(hello.allows(EVENTS))
    }

    @Test
    fun `logs a hold once, again when its facts change, and at info when it ends`() {
        val behind =
            "holding events: this server serves sdk.events.v1 minor 1, and sdk-android $SDK_VERSION needs minor 2 " +
                "or later. They are kept (up to 1000) and sent once the server is upgraded. " +
                "https://compat.pugs.dev/#sdk-android"
        val missing =
            "holding events: this server doesn't serve sdk.events.v1 yet, and sdk-android $SDK_VERSION needs " +
                "minor 2 or later. They are kept (up to 1000) and sent once the server is upgraded. " +
                "https://compat.pugs.dev/#sdk-android"
        val identifyMissing =
            "holding identify: this server doesn't serve sdk.profiles.v1 yet, and sdk-android $SDK_VERSION needs " +
                "minor 1 or later. The latest identify is kept and sent once the server is upgraded. " +
                "https://compat.pugs.dev/#sdk-android"
        val hello = hello(requires = mapOf(EVENTS to 2, PROFILES to 1))
        transport.answerNextHello(answer(entry(EVENTS, minor = 1)))
        hello.start()
        scheduler.runCurrent()

        assertFalse(hello.allows(EVENTS))
        assertFalse(hello.allows(PROFILES))
        assertFalse(hello.allows(EVENTS))
        assertEquals(listOf(behind, identifyMissing), logger.errors)

        transport.answerNextHello(answer())
        scheduler.advanceTimeBy(300_000)
        scheduler.runCurrent()
        assertEquals(listOf(behind, identifyMissing, missing), logger.errors)

        transport.answerNextHello(answer(entry(EVENTS, minor = 2), entry(PROFILES)))
        scheduler.advanceTimeBy(300_000)
        scheduler.runCurrent()
        assertEquals(
            listOf(
                "the server now serves sdk.events.v1 minor 2; sending held events.",
                "the server now serves sdk.profiles.v1 minor 1; sending held identify.",
            ),
            logger.infos,
        )
        assertTrue(hello.allows(EVENTS))

        // Once a hold has ended, the same facts make a new hold.
        transport.answerNextHello(answer(entry(EVENTS, minor = 1), entry(PROFILES)))
        recheck(hello)
        assertEquals(listOf(behind, identifyMissing, missing, behind), logger.errors)
    }

    @Test
    fun `reports only packages an operation asked for`() {
        val hello = hello()
        transport.failNextHello(RpcCode.UNIMPLEMENTED)
        hello.start()
        scheduler.runCurrent()
        assertEquals(emptyList(), logger.errors)

        assertFalse(hello.allows(EVENTS))
        transport.answerNextHello(answer())
        scheduler.advanceTimeBy(300_000)
        scheduler.runCurrent()

        assertEquals(listOf("holding events:", "holding events:"), logger.errors.map { it.take(15) })
        assertFalse(hello.allows(PROFILES))
        assertEquals("holding identify:", logger.errors.last().take(17))
    }

    @Test
    fun `runs the change listeners after every settled ask, failures included`() {
        val hello = hello()
        val seen = mutableListOf<String>()
        hello.onChange { seen += "first, events run: ${hello.allows(EVENTS)}" }
        hello.onChange { seen += "second" }
        transport.failNextHello(RpcCode.UNAVAILABLE)

        hello.start()
        scheduler.runCurrent()
        assertEquals(listOf("first, events run: false", "second"), seen)

        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        assertEquals(
            listOf("first, events run: false", "second", "first, events run: true", "second"),
            seen,
        )
    }

    @Test
    fun `jitters the retry and the re-check by up to 20 percent`() {
        val hello = hello(random = FixedRandom(0.0))
        transport.failNextHello(RpcCode.UNAVAILABLE)
        transport.failNextHello(RpcCode.UNIMPLEMENTED)

        hello.start()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(listOf(0L, 4_000L, 244_000L), transport.helloTimes)
    }

    private fun hello(requires: Map<String, Int> = REQUIRES, random: Random = FixedRandom()) =
        Hello(transport, logger.safe(), scope, Clock { scheduler.currentTime }, random, QUEUE_CAP, requires)

    private fun recheck(hello: Hello): Boolean {
        val recheck = scope.async { hello.recheck() }
        scheduler.runCurrent()
        return recheck.getCompleted()
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val QUEUE_CAP = 1000

        // public.protocol.v1.PackageStatus, by wire number.
        const val SERVED = 1
        const val DEPRECATED = 2
        const val DISABLED = 3
        const val REMOVED = 4

        fun answer(vararg packages: ProtocolPackage) = HelloResponse(packages.toList())

        fun entry(name: String, minor: Int = 1, status: Int = SERVED, sunset: String = "") =
            ProtocolPackage(name, minor, status, sunset)
    }
}
