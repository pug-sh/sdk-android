@file:OptIn(ExperimentalCoroutinesApi::class)

package sh.pug.android.internal.runtime

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONArray
import sh.pug.android.MemoryStorage
import sh.pug.android.internal.FixedRandom
import sh.pug.android.internal.RecordingLogger
import sh.pug.android.internal.protocol.EVENTS
import sh.pug.android.internal.protocol.Gate
import sh.pug.android.internal.queue.EventJson
import sh.pug.android.internal.queue.EventQueue
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.wire.BatchCreateResponse
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.InvalidEvent

class EventDispatcherTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    private val storage = MemoryStorage()
    private val logger = RecordingLogger()
    private val transport = FakeTransport { scheduler.currentTime }

    @AfterTest
    fun cancelScope() {
        scope.cancel()
    }

    @Test
    fun `a full batch is sent at once`() {
        val dispatcher = dispatcher()
        val events = events(0 until 3)

        events.forEach(dispatcher::enqueue)
        scheduler.runCurrent()

        assertEquals(listOf(events), transport.batches)
        assertEquals(listOf(0L), transport.batchTimes)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `fewer events go out maxWaitMs after the first of them`() {
        val dispatcher = dispatcher(maxWaitMs = 5_000)

        dispatcher.enqueue(event(0))
        scheduler.advanceTimeBy(4_000)
        dispatcher.enqueue(event(1))
        scheduler.advanceTimeBy(999)
        assertEquals(emptyList(), transport.batches)
        scheduler.advanceTimeBy(1)
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 2)), transport.batches)
        assertEquals(listOf(5_000L), transport.batchTimes)
    }

    @Test
    fun `one batch is in flight at a time, and a full queue keeps sending`() {
        val dispatcher = dispatcher()
        transport.hold()

        events(0 until 7).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(1, transport.batches.size)
        transport.releaseAll()
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 3), events(3 until 6)), transport.batches)
        assertEquals(listOf(event(6)), stored())
    }

    @Test
    fun `a transient failure keeps the batch and retries with exponential backoff`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val dispatcher = dispatcher(maxWaitMs = 5_000)
        val events = events(0 until 3)

        events.forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(20 * MINUTE)

        // 5 s doubling to the 5-minute cap.
        assertEquals(
            listOf(0L, 5_000, 15_000, 35_000, 75_000, 155_000, 315_000, 615_000, 915_000),
            transport.batchTimes,
        )
        assertEquals(events, stored())
        assertEquals(
            listOf(
                "Sending 3 events failed (unavailable: scripted); retrying in 5000 ms. Until a send succeeds, " +
                    "failures are logged at debug level",
            ),
            logger.warnings,
        )
        assertTrue("Sending 3 events failed (unavailable: scripted); retrying in 300000 ms" in logger.debugs)
    }

    @Test
    fun `retries start from a one-second floor`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val dispatcher = dispatcher(maxWaitMs = 0)

        dispatcher.enqueue(event(0))
        scheduler.advanceTimeBy(8_000)

        assertEquals(listOf(0L, 1_000, 3_000, 7_000), transport.batchTimes)
    }

    @Test
    fun `a retry can come up to a fifth early`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 10_000, random = FixedRandom(0.0))

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceUntilIdle()

        assertEquals(listOf(0L, 8_000), transport.batchTimes)
    }

    @Test
    fun `a retry can come up to a fifth late`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 10_000, random = FixedRandom(1.0))

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceUntilIdle()

        assertEquals(listOf(0L, 12_000), transport.batchTimes)
    }

    @Test
    fun `size triggers wait out a retry`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 1_000)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        events(3 until 6).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(999)
        assertEquals(1, transport.batches.size)
        scheduler.advanceTimeBy(1)
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 3), events(0 until 3), events(3 until 6)), transport.batches)
        assertEquals(listOf(0L, 1_000, 1_000), transport.batchTimes)
    }

    @Test
    fun `a success resets the backoff`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 1_000)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(3_000)
        scheduler.runCurrent()
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        events(3 until 6).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()

        assertEquals(listOf(0L, 1_000, 3_000, 3_000, 4_000), transport.batchTimes)
        assertNull(storage.getString(KEY))
        assertEquals(2, logger.warnings.size)
    }

    @Test
    fun `an answer from the server ends the wait for a retry`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val dispatcher = dispatcher(maxWaitMs = 1_000)

        dispatcher.sendNow(event(0))
        scheduler.advanceTimeBy(3_000)
        scheduler.runCurrent()
        transport.batchFailure = null
        dispatcher.sendNow(event(1))
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()

        // The next retry was due at 7 s; event 0 goes out maxWaitMs after the server answered instead.
        assertEquals(listOf(0L, 1_000, 3_000, 3_000, 4_000), transport.batchTimes)
        assertEquals(listOf(event(0)), transport.batches.last())
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `a permanent failure drops the batch`() {
        transport.failNextBatch(RpcCode.INVALID_ARGUMENT)
        val dispatcher = dispatcher()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceUntilIdle()

        assertEquals(1, transport.batches.size)
        assertNull(storage.getString(KEY))
        assertEquals(
            listOf("3 events dropped: rejected by the server (invalid_argument: scripted)"),
            logger.errors,
        )
    }

    @Test
    fun `a short acceptance is reported`() {
        transport.answerNextBatch(BatchCreateResponse(accepted = 1, mapOf("salt_unavailable" to 2L), emptyList()))
        val dispatcher = dispatcher()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()

        assertEquals(listOf("The server accepted 1 of 3 events (dropped: salt_unavailable: 2)"), logger.warnings)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `the events the server found invalid are named, the first three in full`() {
        val invalid =
            listOf(
                InvalidEvent(1, listOf("event.kind: value is required", "event.session_id: must be a UUID")),
                InvalidEvent(2, listOf("custom_properties: exactly one field is required in oneof")),
                InvalidEvent(4_294_967_295L, listOf("event_id: repeats an earlier event")),
                InvalidEvent(3, listOf("event.kind: value is required")),
                InvalidEvent(4, listOf("event.kind: value is required")),
            )
        transport.answerNextBatch(BatchCreateResponse(accepted = 0, mapOf("invalid_event" to 5L), invalid))
        val dispatcher = dispatcher(maxSize = 5)

        events(0 until 5).forEach(dispatcher::enqueue)
        scheduler.runCurrent()

        assertEquals(
            listOf(
                "The server accepted 0 of 5 events (dropped: invalid_event: 5). Invalid events: " +
                    "\"event_1\": event.kind: value is required; event.session_id: must be a UUID | " +
                    "\"event_2\": custom_properties: exactly one field is required in oneof | " +
                    "event 4294967295: event_id: repeats an earlier event | and 2 more",
            ),
            logger.warnings,
        )
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `an acknowledgement that cannot be read still delivers the batch, with a warning`() {
        transport.answerNextBatch(null)
        val dispatcher = dispatcher()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()

        assertNull(storage.getString(KEY))
        assertEquals(
            listOf("Sent 3 events, but the server's answer could not be read: any events it dropped are not reported"),
            logger.warnings,
        )
    }

    @Test
    fun `flush sends what is pending now, but not during a retry wait`() {
        val dispatcher = dispatcher(maxWaitMs = 60_000)

        dispatcher.enqueue(event(0))
        dispatcher.flush()
        scheduler.runCurrent()
        assertEquals(listOf(listOf(event(0))), transport.batches)

        transport.failNextBatch(RpcCode.UNAVAILABLE)
        dispatcher.enqueue(event(1))
        dispatcher.flush()
        scheduler.runCurrent()
        dispatcher.flush()
        scheduler.runCurrent()

        assertEquals(2, transport.batches.size)
        assertEquals(listOf(event(1)), stored())
    }

    @Test
    fun `drain sends everything, backoff or not`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 60_000)

        events(0 until 7).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        val drain = dispatcher.drain()
        scheduler.runCurrent()

        assertTrue(drain.isCompleted)
        assertEquals(
            listOf(events(0 until 3), events(0 until 3), events(3 until 6), events(6 until 7)),
            transport.batches,
        )
        assertNull(storage.getString(KEY))
        scheduler.advanceUntilIdle()
        assertEquals(4, transport.batches.size)
    }

    @Test
    fun `a drain ends at the first failure`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val dispatcher = dispatcher()

        events(0 until 2).forEach(dispatcher::enqueue)
        val drain = dispatcher.drain()
        scheduler.runCurrent()

        assertTrue(drain.isCompleted)
        assertEquals(1, transport.batches.size)
        assertEquals(events(0 until 2), stored())
    }

    @Test
    fun `an immediate event is sent alone right away`() {
        val dispatcher = dispatcher()

        dispatcher.enqueue(event(0))
        dispatcher.sendNow(event(1))
        scheduler.runCurrent()

        assertEquals(listOf(listOf(event(1))), transport.batches)
        assertEquals(listOf(event(0)), stored())
    }

    @Test
    fun `an immediate event that fails transiently joins the queue`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 1_000)

        dispatcher.sendNow(event(0))
        scheduler.runCurrent()
        assertEquals(listOf(event(0)), stored())
        scheduler.advanceTimeBy(1_000)
        scheduler.runCurrent()

        assertEquals(listOf(listOf(event(0)), listOf(event(0))), transport.batches)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `an immediate event that fails permanently is dropped`() {
        transport.failNextBatch(RpcCode.PERMISSION_DENIED)
        val dispatcher = dispatcher()

        dispatcher.sendNow(event(0))
        scheduler.advanceUntilIdle()

        assertEquals(1, transport.batches.size)
        assertNull(storage.getString(KEY))
        assertEquals(listOf("1 event dropped: rejected by the server (permission_denied: scripted)"), logger.errors)
    }

    @Test
    fun `an immediate event that fails after the queue was cleared is not queued again`() {
        val dispatcher = dispatcher()
        transport.hold()

        dispatcher.sendNow(event(0))
        scheduler.runCurrent()
        dispatcher.clear()
        transport.batchFailure = RpcCode.UNAVAILABLE
        transport.releaseAll()
        scheduler.advanceUntilIdle()

        assertNull(storage.getString(KEY))
        assertEquals(1, transport.batches.size)
    }

    @Test
    fun `a batch in flight when the queue is cleared is not put back`() {
        val dispatcher = dispatcher()
        transport.hold()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(3, dispatcher.clear())
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        transport.releaseAll()
        scheduler.runCurrent()

        assertNull(storage.getString(KEY))
        assertEquals(0, dispatcher.undelivered)
    }

    @Test
    fun `a batch in flight when the queue is cleared does not back off`() {
        val dispatcher = dispatcher()
        transport.hold()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        dispatcher.clear()
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        transport.releaseAll()
        scheduler.runCurrent()
        events(3 until 6).forEach(dispatcher::enqueue)
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 3), events(3 until 6)), transport.batches)
        assertEquals(emptyList(), logger.warnings)
    }

    @Test
    fun `an immediate event in flight at dispose stays stored`() {
        val dispatcher = dispatcher()
        transport.hold()

        dispatcher.sendNow(event(0))
        scheduler.runCurrent()
        dispatcher.dispose()

        assertEquals(listOf(event(0)), stored())
        assertEquals(1, dispatcher.undelivered)
    }

    @Test
    fun `an immediate event in flight when the queue is cleared is not stored at dispose`() {
        val dispatcher = dispatcher()
        transport.hold()

        dispatcher.sendNow(event(0))
        scheduler.runCurrent()
        dispatcher.clear()
        dispatcher.dispose()

        assertNull(storage.getString(KEY))
    }

    @Test
    fun `restored events go out maxWaitMs after start`() {
        EventQueue(storage, KEY, logger.safe(), maxQueueSize = 100).push(event(0))
        val dispatcher = dispatcher(maxWaitMs = 5_000)

        dispatcher.start()
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(listOf(listOf(event(0))), transport.batches)
        assertEquals(listOf(5_000L), transport.batchTimes)
    }

    @Test
    fun `close stops timed sends, and queued events stay stored`() {
        val dispatcher = dispatcher()

        dispatcher.enqueue(event(0))
        dispatcher.close()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertEquals(listOf(event(0)), stored())
    }

    @Test
    fun `a failure after close is not retried`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val dispatcher = dispatcher()

        dispatcher.enqueue(event(0))
        dispatcher.close()
        dispatcher.drain()
        scheduler.advanceUntilIdle()

        assertEquals(1, transport.batches.size)
        assertEquals(listOf(event(0)), stored())
        assertEquals(listOf("Sending 1 event failed (unavailable: scripted); kept in the queue"), logger.warnings)
    }

    @Test
    fun `a send that finishes after dispose leaves the queue alone`() {
        val dispatcher = dispatcher()
        transport.hold()

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        dispatcher.dispose()
        val stored = assertNotNull(storage.getString(KEY))
        transport.releaseAll()
        scheduler.advanceUntilIdle()

        assertEquals(stored, storage.getString(KEY))
        assertEquals(3, dispatcher.undelivered)
    }

    @Test
    fun `held events are kept and nothing is sent`() {
        val dispatcher = dispatcher(gate = FakeGate(open = false))

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.batches)
        assertEquals(events(0 until 3), stored())
    }

    @Test
    fun `a held immediate event joins the queue`() {
        val dispatcher = dispatcher(gate = FakeGate(open = false))

        dispatcher.sendNow(event(0))
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.batches)
        assertEquals(listOf(event(0)), stored())
    }

    @Test
    fun `the batch timer finds events held and starts no timer of its own`() {
        val gate = FakeGate()
        val dispatcher = dispatcher(gate = gate)

        dispatcher.enqueue(event(0))
        gate.open = false
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        val consulted = gate.asked.size
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.batches)
        assertEquals(consulted, gate.asked.size)
        assertEquals(listOf(event(0)), stored())
    }

    @Test
    fun `flush and drain while held send nothing and keep the queue`() {
        val dispatcher = dispatcher(gate = FakeGate(open = false))

        events(0 until 2).forEach(dispatcher::enqueue)
        dispatcher.flush()
        val drain = dispatcher.drain()
        scheduler.runCurrent()

        assertTrue(drain.isCompleted)
        assertEquals(emptyList(), transport.batches)
        assertEquals(events(0 until 2), stored())
    }

    @Test
    fun `once the gate lets events run, flush sends the queue`() {
        val gate = FakeGate(open = false)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 2).forEach(dispatcher::enqueue)
        gate.open = true
        // No timer started while events held: the flush that follows the gate's change sends them.
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(emptyList(), transport.batches)
        dispatcher.flush()
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 2)), transport.batches)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `restored events start no timer while held`() {
        EventQueue(storage, KEY, logger.safe(), maxQueueSize = 100).push(event(0))
        val gate = FakeGate(open = false)
        val dispatcher = dispatcher(gate = gate)

        dispatcher.start()
        gate.open = true
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.batches)
        assertEquals(listOf(event(0)), stored())
    }

    @Test
    fun `a batch held after a failed send goes out at the next flush once events run`() {
        val gate = FakeGate()
        gate.openAfterRecheck = false
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(maxWaitMs = 5_000, gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        // The retry is answered unimplemented, and the re-ask holds events: the server answered, so the
        // backoff is over.
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        assertEquals(2, transport.batches.size)
        gate.open = true
        dispatcher.flush()
        scheduler.runCurrent()

        assertEquals(3, transport.batches.size)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `events whose retry came due while they held go when the gate settles open`() {
        val gate = FakeGate()
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 5_000, gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(1, transport.batches.size)
        // Hello holds events before the retry comes due, so the retry sends nothing and starts no timer.
        gate.open = false
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(1, transport.batches.size)
        gate.open = true
        dispatcher.gateChanged()
        scheduler.runCurrent()

        assertEquals(2, transport.batches.size)
        assertNull(storage.getString(KEY))
    }

    @Test
    fun `the gate settling while a retry is waited out leaves the send to the retry`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val dispatcher = dispatcher(maxWaitMs = 5_000)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        dispatcher.gateChanged()
        scheduler.runCurrent()
        assertEquals(1, transport.batches.size)
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(2, transport.batches.size)
    }

    @Test
    fun `a batch answered unimplemented is kept when the re-ask holds events`() {
        val gate = FakeGate()
        gate.openAfterRecheck = false
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(1, transport.batches.size)
        assertEquals(1, gate.rechecks)
        assertEquals(events(0 until 3), stored())
        assertEquals(3, dispatcher.undelivered)
        // The gate logs the hold; the dispatcher adds nothing.
        assertEquals(emptyList(), logger.errors + logger.warnings)
    }

    @Test
    fun `a batch answered unimplemented while events still run is dropped, as before`() {
        val gate = FakeGate()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceUntilIdle()

        assertEquals(1, transport.batches.size)
        assertEquals(1, gate.rechecks)
        assertNull(storage.getString(KEY))
        assertEquals(listOf("3 events dropped: rejected by the server (unimplemented: scripted)"), logger.errors)
    }

    @Test
    fun `a batch whose re-ask brings no fresh answer waits for the gate to settle`() {
        val gate = FakeGate()
        gate.recheckFails = true
        transport.batchFailure = RpcCode.UNIMPLEMENTED
        val dispatcher = dispatcher(maxWaitMs = 5_000, gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        // No fresh answer: the last one is what the unimplemented contradicted, so it drops nothing. The
        // batch starts no timer, and neither newer events, their size nor a flush wakes it.
        events(3 until 6).forEach(dispatcher::enqueue)
        dispatcher.flush()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(0L), transport.batchTimes)
        dispatcher.gateChanged()
        scheduler.runCurrent()

        // Only the gate wakes it, and it goes first, ahead of the newer events.
        assertEquals(listOf(0L, HOUR), transport.batchTimes)
        assertEquals(events(0 until 3), transport.batches[1])
        assertEquals(2, gate.rechecks)
        assertEquals(events(0 until 6), stored())
        assertEquals(emptyList(), logger.errors)
        assertEquals(
            listOf(
                "Sending 3 events failed (unimplemented: scripted); retrying once CheckCompatibility is asked again. " +
                    "Until a send succeeds, failures are logged at debug level",
            ),
            logger.warnings,
        )
    }

    @Test
    fun `a drain sends a parked batch`() {
        val gate = FakeGate()
        gate.recheckFails = true
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        dispatcher.drain()
        scheduler.runCurrent()

        assertEquals(listOf(events(0 until 3), events(0 until 3)), transport.batches)
        assertEquals(0, dispatcher.undelivered)
    }

    @Test
    fun `a purge lets go of a parked batch`() {
        val gate = FakeGate()
        gate.recheckFails = true
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(maxWaitMs = 5_000, gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(3, dispatcher.clear())
        dispatcher.enqueue(event(3))
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        // Nothing is left parked: the next event goes on the usual timer.
        assertEquals(listOf(events(0 until 3), listOf(event(3))), transport.batches)
    }

    @Test
    fun `an immediate event whose re-ask brings no fresh answer waits with the queue`() {
        val gate = FakeGate()
        gate.recheckFails = true
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        dispatcher.sendNow(event(0))
        scheduler.runCurrent()
        dispatcher.sendNow(event(1))
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(listOf(listOf(event(0))), transport.batches)
        dispatcher.gateChanged()
        scheduler.runCurrent()

        assertEquals(listOf(listOf(event(0)), listOf(event(0), event(1))), transport.batches)
    }

    @Test
    fun `a parked batch goes at the gate's next settle even while failures are counted`() {
        val gate = FakeGate()
        gate.recheckFails = true
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(maxWaitMs = 5_000, gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()
        // The retry at 5 s was answered unimplemented, and its re-ask brought nothing, so it parked.
        dispatcher.gateChanged()
        scheduler.runCurrent()

        assertEquals(listOf(0L, 5_000, 5_000), transport.batchTimes)
        assertEquals(0, dispatcher.undelivered)
    }

    @Test
    fun `an immediate event answered unimplemented joins the queue when the re-ask holds events`() {
        val gate = FakeGate()
        gate.openAfterRecheck = false
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        dispatcher.sendNow(event(0))
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(1, transport.batches.size)
        assertEquals(listOf(event(0)), stored())
        assertEquals(emptyList(), logger.errors + logger.warnings)
    }

    @Test
    fun `a purge during the re-ask leaves nothing behind`() {
        val gate = FakeGate()
        gate.holdRechecks()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(1, gate.rechecks)
        assertEquals(3, dispatcher.clear())
        gate.releaseRechecks()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertNull(storage.getString(KEY))
        assertEquals(0, dispatcher.undelivered)
        // Events still run, yet the purged batch is not reported dropped a second time.
        assertEquals(emptyList(), logger.errors)
    }

    @Test
    fun `destroy during the re-ask of a batch answered unimplemented keeps the batch`() {
        val gate = FakeGate()
        gate.holdRechecks()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        val dispatcher = dispatcher(gate = gate)

        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.runCurrent()
        assertEquals(1, gate.rechecks)
        // Destroyed, the re-ask brings no fresh answer: the batch is kept, never dropped, and the destroyed
        // gate holds its retry.
        gate.destroy()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()

        assertEquals(1, transport.batches.size)
        assertEquals(events(0 until 3), stored())
        assertEquals(3, dispatcher.undelivered)
        assertEquals(emptyList(), logger.errors)
    }

    @Test
    fun `the gate is not consulted while the queue is empty`() {
        val gate = FakeGate()
        val dispatcher = dispatcher(gate = gate)

        dispatcher.start()
        dispatcher.flush()
        dispatcher.drain()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(emptyList(), gate.asked)

        // Three enqueues and the send's check; the empty queue after it asks nothing.
        events(0 until 3).forEach(dispatcher::enqueue)
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(List(4) { EVENTS }, gate.asked)
    }

    private fun dispatcher(
        maxSize: Int = 3,
        maxWaitMs: Long = 5_000,
        random: Random = FixedRandom(),
        gate: Gate = FakeGate(),
    ) = EventDispatcher(
        EventQueue(storage, KEY, logger.safe(), maxQueueSize = 100),
        transport,
        logger.safe(),
        scope,
        maxSize,
        maxWaitMs,
        random,
        gate,
    )

    private fun stored(): List<Event> {
        val array = JSONArray(assertNotNull(storage.getString(KEY)))
        return List(array.length()) { assertNotNull(EventJson.decode(array.getJSONObject(it))) }
    }

    private fun events(range: IntRange) = range.map(::event)

    private fun event(n: Int) = Event(
        eventId = "00000000-0000-7000-8000-%012x".format(n + 1),
        kind = "event_$n",
        distinctId = "anon-1",
        sessionId = "00000000-0000-7000-8000-0000000000aa",
        occurTimeMillis = 1_760_000_000_000L + n,
        autoProperties = emptyMap(),
        customProperties = emptyMap(),
    )

    private companion object {
        const val KEY = "__pug_proj_1_queue__"
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
