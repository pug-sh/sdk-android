@file:OptIn(ExperimentalCoroutinesApi::class)

package sh.pug.android.internal.runtime

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONArray
import org.json.JSONObject
import sh.pug.android.Logger
import sh.pug.android.MemoryStorage
import sh.pug.android.Options
import sh.pug.android.TrackOptions
import sh.pug.android.TrackingConsent.DENIED
import sh.pug.android.TrackingConsent.GRANTED
import sh.pug.android.internal.FixedRandom
import sh.pug.android.internal.RecordingLogger
import sh.pug.android.internal.SequentialIds
import sh.pug.android.internal.ThrowingStorage
import sh.pug.android.internal.identity.KeptIdentifyStore
import sh.pug.android.internal.identity.StoredIdentify
import sh.pug.android.internal.isUuid
import sh.pug.android.internal.platform.FakePlatform
import sh.pug.android.internal.protocol.EVENTS
import sh.pug.android.internal.protocol.PROFILES
import sh.pug.android.internal.queue.EventJson
import sh.pug.android.internal.storage.StorageKeys
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.HelloResponse
import sh.pug.android.internal.wire.IdentifyRequest
import sh.pug.android.internal.wire.JsonValue
import sh.pug.android.internal.wire.PropertyValue
import sh.pug.android.internal.wire.ProtocolPackage

class ClientTest {
    private val scheduler = TestCoroutineScheduler()
    private val worker = StandardTestDispatcher(scheduler)
    private val transport = FakeTransport { scheduler.currentTime }
    private val logger = RecordingLogger()
    private val storage = MemoryStorage()
    private val keys = StorageKeys(PROJECT)
    private val ids = SequentialIds()
    private val platform = FakePlatform()

    @Test
    fun `an event carries the session, the anonymous id and the time of the call`() {
        val client = client { batchMaxSize = 1 }

        scheduler.advanceTimeBy(1_000)
        client.track("add_to_cart", mapOf("productId" to "p1", "quantity" to 2), null)
        scheduler.runCurrent()

        val event = transport.batches.single().single()
        assertEquals("add_to_cart", event.kind)
        assertEquals(START + 1_000, event.occurTimeMillis)
        assertTrue(event.distinctId.startsWith("anon-"))
        assertTrue(event.sessionId.isUuid())
        assertEquals(
            mapOf("productId" to PropertyValue.StringValue("p1"), "quantity" to PropertyValue.IntValue(2)),
            event.customProperties,
        )
        assertEquals(PropertyValue.StringValue(PROJECT), event.autoProperties["\$projectId"])
    }

    @Test
    fun `properties are read during the call`() {
        val client = client { batchMaxSize = 1 }
        val count = AtomicInteger(1)
        val tags = mutableListOf("a")
        val properties = mutableMapOf<String, Any?>("count" to count, "tags" to tags)

        client.track("tick", properties, null)
        count.set(2)
        tags += "b"
        properties["late"] = true
        scheduler.runCurrent()

        assertEquals(
            mapOf("count" to PropertyValue.IntValue(1), "tags" to PropertyValue.StringValue("[\"a\"]")),
            transport.batches.single().single().customProperties,
        )
    }

    @Test
    fun `an untyped well-known event without a required property gets a debug hint`() {
        val client = client()

        client.track("add_to_cart", mapOf("price" to 10), null)
        client.track("add_to_cart", mapOf("productId" to "p1"), null)
        client.track("checkout", null, null)

        assertEquals(
            listOf("Event \"add_to_cart\" is missing its required \"productId\""),
            logger.debugs.filter { "missing" in it },
        )
    }

    @Test
    fun `a number for a well-known duration property is sent as it is, with a warning`() {
        val client = client { batchMaxSize = 3 }

        client.track("video_play", mapOf("videoId" to "v1", "position" to 1_500), null)
        client.track("video_play", mapOf("videoId" to "v1", "position" to 1.5), null)
        client.track("video_play", mapOf("videoId" to "v1", "position" to 1.5.seconds), null)
        scheduler.runCurrent()

        assertEquals(
            listOf(
                PropertyValue.IntValue(1_500),
                PropertyValue.DoubleValue(1.5),
                PropertyValue.DurationValue(1, 500_000_000),
            ),
            transport.batches.single().map { it.customProperties["position"] },
        )
        assertEquals(
            List(2) {
                "Property \"position\" on event \"video_play\" takes a Duration; the number given is sent as it is"
            },
            logger.warnings,
        )
    }

    @Test
    fun `a timestamp option sets when the event happened`() {
        val client = client { batchMaxSize = 1 }

        client.track("imported", null, TrackOptions { timestamp = 42L })
        scheduler.runCurrent()

        assertEquals(42L, transport.batches.single().single().occurTimeMillis)
    }

    @Test
    fun `an invalid kind is dropped`() {
        val client = client()

        client.track("add to cart", null, null)
        client.track(" ", null, null)
        client.flush()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertEquals(2, logger.warnings.size)
    }

    @Test
    fun `an immediate event is sent on its own`() {
        val client = client()
        // Hello answers first.
        scheduler.runCurrent()

        client.track("queued", null, null)
        client.track("urgent", null, TrackOptions { immediate = true })
        scheduler.runCurrent()

        assertEquals(listOf(listOf("urgent")), transport.kinds)
    }

    @Test
    fun `nothing is tracked or identified while consent is denied`() {
        val client = client { defaultTrackingConsent = DENIED }

        client.track("a", null, null)
        client.identify("user-1", null)
        client.rotateSession()
        client.flush()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertEquals(emptyList(), transport.identifies)
        assertTrue(keys.all.all { storage.getString(it) == null })
        assertTrue("Event \"a\" was dropped: tracking consent is denied" in logger.debugs)
        assertTrue("identify() was dropped: tracking consent is denied" in logger.debugs)
    }

    @Test
    fun `dryRun logs events and identify without sending them`() {
        val client = client { dryRun = true }

        client.track("a", null, TrackOptions { immediate = true })
        client.identify("user-1", null)
        client.flush()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertEquals(emptyList(), transport.identifies)
        assertTrue("dryRun: event \"a\" was not sent" in logger.debugs)
        assertTrue("dryRun: identify() was not sent" in logger.debugs)
        assertEquals(listOf("dryRun is on: events and identify() are logged, never sent"), logger.warnings)
    }

    @Test
    fun `the first identify links the anonymous id, and later events carry the external id`() {
        val client = client { batchMaxSize = 1 }

        client.track("before", null, null)
        client.identify("user-1", mapOf("plan" to "pro"))
        scheduler.runCurrent()
        val anonymousId = transport.batches.single().single().distinctId
        client.track("after", null, null)
        client.identify("user-1", null)
        scheduler.runCurrent()

        assertEquals(
            listOf(
                IdentifyRequest("user-1", mapOf("plan" to JsonValue.StringValue("pro")), anonymousId),
                IdentifyRequest("user-1", emptyMap(), anonymousId = null),
            ),
            transport.identifies,
        )
        assertEquals("user-1", transport.batches.last().single().distinctId)
        assertEquals("user-1", storage.getString(keys.externalId))
    }

    @Test
    fun `a failed identify is logged and leaves the user anonymous`() {
        transport.failNextIdentify(RpcCode.INVALID_ARGUMENT)
        val client = client()

        client.identify("user-1", null)
        scheduler.runCurrent()

        assertEquals(listOf("identify() failed (invalid_argument: scripted)"), logger.errors)
        assertNull(storage.getString(keys.externalId))
        // Only unimplemented asks Hello again.
        assertEquals(1, transport.helloRequests.size)
    }

    @Test
    fun `identify drops blank and reserved ids`() {
        val client = client()

        client.identify(" ", null)
        client.identify("cookieless-abc", null)
        client.identify("crawler-abc", null)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.identifies)
        assertEquals(
            listOf(
                "identify() was dropped: externalId is blank",
                "identify() was dropped: externalId may not start with \"cookieless-\"",
                "identify() was dropped: externalId may not start with \"crawler-\"",
            ),
            logger.errors,
        )
    }

    @Test
    fun `a reset during identify wins`() {
        val client = client()
        transport.hold()

        client.identify("user-1", null)
        scheduler.runCurrent()
        client.reset()
        scheduler.runCurrent()
        transport.releaseAll()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.externalId))
        assertTrue("identify() finished after the identity was reset; it was not applied" in logger.debugs)
    }

    @Test
    fun `an opt-out during identify wins`() {
        val client = client()
        transport.hold()

        client.identify("user-1", null)
        scheduler.runCurrent()
        client.optOutTracking()
        client.optInTracking()
        scheduler.runCurrent()
        transport.releaseAll()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.externalId))
        assertNull(storage.getString(keys.profile))
    }

    @Test
    fun `the last identify called wins, whichever finishes last`() {
        val client = client()
        // Hello answers first.
        scheduler.runCurrent()
        transport.hold()

        client.identify("user-1", null)
        client.identify("user-2", null)
        scheduler.runCurrent()
        transport.release(1)
        scheduler.runCurrent()
        transport.release(0)
        scheduler.runCurrent()

        assertEquals("user-2", storage.getString(keys.externalId))
        assertTrue("identify() finished after a later identify(); the later one stands" in logger.debugs)
    }

    @Test
    fun `reset starts a new identity and sends what the last user queued`() {
        val client = client()
        client.identify("user-1", null)
        scheduler.runCurrent()
        client.track("before", null, null)
        scheduler.runCurrent()

        client.reset()
        scheduler.runCurrent()
        client.track("after", null, null)
        client.flush()
        scheduler.runCurrent()

        val (before, after) = transport.batches.map { it.single() }
        assertEquals("before", before.kind)
        assertEquals("user-1", before.distinctId)
        assertTrue(after.distinctId.startsWith("anon-"))
        assertNotEquals(before.sessionId, after.sessionId)
        assertNull(storage.getString(keys.externalId))
    }

    @Test
    fun `reset while consent is denied clears an identity kept from before`() {
        storage.putString(keys.profile, """{"anonymousId":"anon-1","externalId":"user-1"}""")
        storage.putString(keys.externalId, "user-1")
        val client = client { defaultTrackingConsent = DENIED }

        client.reset()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.profile))
        assertNull(storage.getString(keys.externalId))
    }

    @Test
    fun `rotateSession starts a new session for the same user`() {
        val client = client { batchMaxSize = 1 }

        client.track("a", null, null)
        client.rotateSession()
        client.track("b", null, null)
        scheduler.runCurrent()

        val (a, b) = transport.batches.map { it.single() }
        assertNotEquals(a.sessionId, b.sessionId)
        assertEquals(a.distinctId, b.distinctId)
    }

    @Test
    fun `opting out drops queued events unsent and forgets the identity`() {
        val client = client()
        // Hello answers first.
        scheduler.runCurrent()
        client.identify("user-1", null)
        client.track("a", null, null)
        scheduler.runCurrent()

        client.optOutTracking()
        client.flush()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertTrue((keys.all - keys.consent).all { storage.getString(it) == null })
        assertEquals("denied", storage.getString(keys.consent))
        assertTrue("Dropped 1 event unsent: tracking consent is denied" in logger.debugs)
    }

    @Test
    fun `opting back in starts a fresh identity`() {
        val client = client { batchMaxSize = 1 }
        client.track("a", null, null)
        scheduler.runCurrent()

        client.optOutTracking()
        client.optInTracking()
        client.track("b", null, null)
        scheduler.runCurrent()

        val (a, b) = transport.batches.map { it.single() }
        assertNotEquals(a.distinctId, b.distinctId)
        assertNotEquals(a.sessionId, b.sessionId)
    }

    @Test
    fun `a stored opt-out purges the stored identity and queue at start`() {
        storage.putString(keys.consent, "denied")
        storage.putString(keys.profile, """{"anonymousId":"anon-1"}""")
        storage.putString(keys.queue, "[${EventJson.encode(event("a"))}]")
        val client = client()

        scheduler.runCurrent()

        assertNull(storage.getString(keys.profile))
        assertNull(storage.getString(keys.queue))
        assertEquals("denied", storage.getString(keys.consent))
        assertEquals(DENIED, client.trackingConsent)
        assertFalse(client.isConsentPending)
        assertFalse(client.isTrackingEnabled)
    }

    @Test
    fun `consent getters answer with the latest choice at once`() {
        val client = client()

        client.optOutTracking()

        assertEquals(DENIED, client.trackingConsent)
        assertFalse(client.isConsentPending)
        assertFalse(client.isTrackingEnabled)
        assertEquals(emptyList(), logger.warnings)
    }

    @Test
    fun `consent getters report the restored choice once started`() {
        storage.putString(keys.consent, "granted")
        val client = client { defaultTrackingConsent = DENIED }

        scheduler.runCurrent()

        assertEquals(GRANTED, client.trackingConsent)
        assertFalse(client.isConsentPending)
        assertTrue(client.isTrackingEnabled)
    }

    @Test
    fun `consent getters report the default as pending`() {
        val client = client()

        scheduler.runCurrent()

        assertEquals(GRANTED, client.trackingConsent)
        assertTrue(client.isConsentPending)
    }

    @Test
    fun `consent getters answer unknown at once before start-up has read consent`() {
        val client = client(previousTeardown = Job())

        scheduler.runCurrent()

        assertNull(client.trackingConsent)
        assertTrue(client.isConsentPending)
        assertFalse(client.isTrackingEnabled)
        assertEquals(
            listOf(
                "Tracking consent was asked for before Pug read it from storage; it is reported as unknown. " +
                    "Ask from Pug.whenConsentReady() instead",
            ),
            logger.warnings,
        )
    }

    @Test
    fun `a choice made before start-up has read consent wins over the stored one`() {
        storage.putString(keys.consent, "granted")
        val previousTeardown = Job()
        val client = client(previousTeardown)

        client.optOutTracking()
        previousTeardown.complete()
        scheduler.runCurrent()

        assertEquals(DENIED, client.trackingConsent)
        assertFalse(client.isConsentPending)
        assertEquals("denied", storage.getString(keys.consent))
    }

    @Test
    fun `a consent getter answers for one moment while consent changes on other threads`() {
        storage.putString(keys.consent, "denied")
        val previousTeardown = Job()
        lateinit var client: Client
        var interleaved = false
        // The warning that consent is unknown runs host code inside the getter. There the user opts
        // in, then start-up reads the stored opt-out, which that earlier opt-in overrides.
        val interleaving =
            object : Logger by logger {
                override fun warn(message: String, throwable: Throwable?) {
                    logger.warn(message, throwable)
                    if (interleaved || "reported as unknown" !in message) return
                    interleaved = true
                    client.optInTracking()
                    previousTeardown.complete()
                    scheduler.runCurrent()
                }
            }
        client = client(previousTeardown) { logger = interleaving }

        assertNull(client.trackingConsent)
        assertEquals(GRANTED, client.trackingConsent)
        assertEquals("granted", storage.getString(keys.consent))
    }

    @Test
    fun `whenConsentReady runs on the main thread once start-up has read the stored choice`() {
        storage.putString(keys.consent, "granted")
        val previousTeardown = Job()
        val client = client(previousTeardown) { defaultTrackingConsent = DENIED }
        val seen = mutableListOf<Pair<Any?, Boolean>>()

        client.whenConsentReady { seen += client.trackingConsent to client.isConsentPending }
        scheduler.runCurrent()
        platform.runMainThread()
        assertEquals(emptyList(), seen)

        previousTeardown.complete()
        scheduler.runCurrent()
        assertEquals(emptyList(), seen)
        platform.runMainThread()

        assertEquals(listOf<Pair<Any?, Boolean>>(GRANTED to false), seen)
        assertEquals(emptyList(), logger.warnings)
    }

    @Test
    fun `whenConsentReady after start-up runs on the main thread's next turn, once`() {
        val client = client()
        scheduler.runCurrent()
        var runs = 0

        client.whenConsentReady { runs++ }
        assertEquals(0, runs)
        platform.runMainThread()
        platform.runMainThread()

        assertEquals(1, runs)
    }

    @Test
    fun `a throwing whenConsentReady callback is contained`() {
        val client = client()
        scheduler.runCurrent()
        var ran = false

        client.whenConsentReady { throw IllegalStateException("boom") }
        client.whenConsentReady { ran = true }
        platform.runMainThread()

        assertTrue(ran)
        assertEquals(listOf("The callback given to Pug.whenConsentReady() failed"), logger.errors)
    }

    @Test
    fun `nothing runs until the previous client's teardown is over, then calls run in order`() {
        val previous = Job()
        val client = client(previousTeardown = previous) { batchMaxSize = 1 }

        client.track("a", null, null)
        client.optOutTracking()
        client.optInTracking()
        client.track("b", null, null)
        scheduler.advanceUntilIdle()
        assertTrue(keys.all.all { storage.getString(it) == null })
        assertEquals(emptyList(), transport.batches)
        previous.complete()
        scheduler.runCurrent()

        assertEquals(listOf(listOf("b")), transport.kinds)
    }

    @Test
    fun `flush sends now, even while a retry is pending`() {
        transport.failNextBatch(RpcCode.UNAVAILABLE)
        val client = client {
            batchMaxSize = 1
            batchMaxWaitMs = 60_000
        }

        client.track("a", null, null)
        scheduler.runCurrent()
        client.flush()
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a"), listOf("a")), transport.kinds)
        assertNull(storage.getString(keys.queue))
    }

    @Test
    fun `destroy sends what is queued and keeps the identity`() {
        val client = client()
        // Hello answers first: destroy ends an ask still in flight and sends nothing on it.
        scheduler.runCurrent()
        client.identify("user-1", null)
        client.track("a", null, null)

        val teardown = client.destroy()
        scheduler.runCurrent()

        assertTrue(teardown.isCompleted)
        assertEquals(listOf(listOf("a")), transport.kinds)
        assertNull(storage.getString(keys.queue))
        assertEquals("user-1", storage.getString(keys.externalId))
        assertNotNull(storage.getString(keys.session))
    }

    @Test
    fun `destroy waits for a batch in flight before letting go of storage`() {
        val client = client { batchMaxSize = 2 }
        transport.hold()
        client.track("a", null, null)
        client.track("b", null, null)
        scheduler.runCurrent()

        client.track("c", null, null)
        val teardown = client.destroy()
        scheduler.advanceTimeBy(5_000)
        assertFalse(teardown.isCompleted)
        transport.releaseAll()
        scheduler.runCurrent()

        assertTrue(teardown.isCompleted)
        assertEquals(listOf(listOf("a", "b"), listOf("c")), transport.kinds)
        assertNull(storage.getString(keys.queue))
    }

    @Test
    fun `destroy waits for an identify and an immediate event in flight`() {
        val client = client()
        transport.hold()
        client.identify("user-1", null)
        client.track("x", null, TrackOptions { immediate = true })
        scheduler.runCurrent()

        val teardown = client.destroy()
        scheduler.advanceTimeBy(5_000)
        assertFalse(teardown.isCompleted)
        transport.releaseAll()
        scheduler.runCurrent()

        assertTrue(teardown.isCompleted)
        assertEquals("user-1", storage.getString(keys.externalId))
        assertEquals(listOf(listOf("x")), transport.kinds)
        assertNull(storage.getString(keys.queue))
    }

    @Test
    fun `an immediate event that destroy stops waiting for is kept`() {
        val client = client()
        transport.hold()
        client.track("x", null, TrackOptions { immediate = true })

        client.destroy()
        scheduler.advanceTimeBy(TEARDOWN_TIMEOUT_MS)
        scheduler.runCurrent()

        assertEquals(listOf("x"), stored().map { it.kind })
    }

    @Test
    fun `destroy stops waiting for the network after ten seconds and keeps the events`() {
        val client = client()
        scheduler.runCurrent()
        transport.hold()
        client.track("a", null, null)

        val teardown = client.destroy()
        scheduler.advanceTimeBy(TEARDOWN_TIMEOUT_MS - 1)
        assertFalse(teardown.isCompleted)
        scheduler.advanceTimeBy(1)
        scheduler.runCurrent()
        assertTrue(teardown.isCompleted)
        transport.releaseAll()
        scheduler.advanceUntilIdle()

        assertEquals(listOf("a"), stored().map { it.kind })
        assertEquals(listOf("Pug.destroy() stopped waiting for the network after 10000 ms"), logger.warnings)
    }

    @Test
    fun `a send failing during destroy is not retried`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val client = client()
        scheduler.runCurrent()
        client.track("a", null, null)

        val teardown = client.destroy()
        scheduler.advanceUntilIdle()

        assertTrue(teardown.isCompleted)
        assertEquals(1, transport.batches.size)
        assertEquals(listOf("a"), stored().map { it.kind })
    }

    @Test
    fun `events a destroyed client could not send go out with the next one`() {
        transport.batchFailure = RpcCode.UNAVAILABLE
        val first = client()
        scheduler.runCurrent()
        first.track("a", null, null)
        val teardown = first.destroy()
        scheduler.advanceUntilIdle()
        transport.batchFailure = null

        val second = client(previousTeardown = teardown)
        second.flush()
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a"), listOf("a")), transport.kinds)
        assertNull(storage.getString(keys.queue))
    }

    @Test
    fun `calls after destroy are ignored`() {
        val client = client()

        client.destroy()
        client.track("late", null, null)
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.batches)
        assertTrue("Pug.track() was ignored: Pug was destroyed" in logger.debugs)
    }

    @Test
    fun `a failing storage falls back to memory and tracking goes on`() {
        val client = client {
            storage = ThrowingStorage(IllegalStateException("disk full"))
            batchMaxSize = 1
        }

        client.track("a", null, null)
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a")), transport.kinds)
        assertEquals(
            listOf("Storage failed; state is kept in memory only until the app restarts"),
            logger.warnings,
        )
    }

    @Test
    fun `a throwing logger changes nothing`() {
        val throwing =
            object : Logger {
                override fun debug(message: String): Unit = throw IllegalStateException("debug")

                override fun warn(message: String, throwable: Throwable?): Unit = throw IllegalStateException("warn")

                override fun error(message: String, throwable: Throwable?): Unit = throw IllegalStateException("error")
            }
        val client = client {
            logger = throwing
            batchMaxSize = 1
        }

        client.track("bad kind", null, null)
        client.track("a", null, null)
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a")), transport.kinds)
    }

    @Test
    fun `asks Hello once state is restored, without blocking calls`() {
        transport.holdHello()
        val client = client { batchMaxSize = 1 }

        client.track("a", null, null)
        scheduler.runCurrent()

        assertEquals(1, transport.helloRequests.size)
        // The call returned while Hello was in flight, and its event waits in the queue.
        assertEquals(emptyList(), transport.batches)
        assertEquals(listOf("a"), stored().map { it.kind })
    }

    @Test
    fun `events wait for Hello's first answer, then go`() {
        transport.holdHello()
        val client = client()

        client.track("a", null, null)
        client.track("b", null, TrackOptions { immediate = true })
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(emptyList(), transport.batches)
        transport.releaseHello()
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a", "b")), transport.kinds)
    }

    @Test
    fun `consent denied at launch sends no Hello, and opting in asks at once`() {
        val client = client { defaultTrackingConsent = DENIED }

        platform.foreground()
        scheduler.advanceTimeBy(HOUR)
        scheduler.runCurrent()
        assertEquals(emptyList(), transport.helloRequests)
        client.optInTracking()
        scheduler.runCurrent()

        assertEquals(1, transport.helloRequests.size)
    }

    @Test
    fun `opting out pauses Hello, with no re-check and no foreground ask`() {
        transport.answerNextHello(eventsHold())
        val client = client()
        scheduler.runCurrent()

        client.optOutTracking()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOUR)
        platform.foreground()
        scheduler.runCurrent()

        assertEquals(1, transport.helloRequests.size)
    }

    @Test
    fun `dryRun sends no Hello`() {
        val client = client { dryRun = true }

        client.track("a", null, null)
        client.identify("user-1", null)
        client.optOutTracking()
        client.optInTracking()
        platform.foreground()
        scheduler.advanceUntilIdle()

        assertEquals(emptyList(), transport.helloRequests)
    }

    @Test
    fun `keeps the latest identify while identify holds, and sends it when the hold ends`() {
        transport.answerNextHello(identifyHolds())
        val client = client()

        client.identify("user-1", null)
        client.identify("user-2", mapOf("plan" to "pro"))
        scheduler.runCurrent()
        assertEquals(emptyList(), transport.identifies)
        assertEquals(listOf("user-2"), keptCalls().map { it.externalId })
        // The hold's re-check finds identify served.
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        val sent = transport.identifies.single()
        assertEquals("user-2", sent.externalId)
        assertEquals(mapOf("plan" to JsonValue.StringValue("pro")), sent.traits)
        assertNotNull(sent.anonymousId)
        assertEquals("user-2", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a kept identify goes once, however often Hello settles after`() {
        transport.answerNextHello(identifyHolds())
        val client = client()
        client.identify("user-1", null)
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()
        assertEquals(1, transport.identifies.size)

        // An hour on, the next event refreshes the answer, and Hello settles again.
        scheduler.advanceTimeBy(HOUR)
        client.track("a", null, null)
        scheduler.runCurrent()

        assertEquals(3, transport.helloRequests.size)
        assertEquals(1, transport.identifies.size)
    }

    @Test
    fun `reset drops a kept identify`() {
        transport.answerNextHello(identifyHolds())
        val client = client()

        client.identify("user-1", null)
        scheduler.runCurrent()
        client.reset()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.identifies)
        assertTrue("identify() was dropped: reset() ran while it waited for the server" in logger.debugs)
    }

    @Test
    fun `opting out drops a kept identify`() {
        transport.answerNextHello(identifyHolds())
        val client = client()

        client.identify("user-1", null)
        scheduler.runCurrent()
        client.optOutTracking()
        client.optInTracking()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.identifies)
        assertTrue(
            "identify() was dropped: tracking consent was denied while it waited for the server" in logger.debugs,
        )
    }

    @Test
    fun `an identify answered unimplemented while identify still runs fails, as before`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)

        client.identify("user-1", null)
        scheduler.runCurrent()

        // The re-ask finds identify still served: the server refused this call.
        assertEquals(2, transport.helloRequests.size)
        assertEquals(listOf("identify() failed (unimplemented: scripted)"), logger.errors)
        assertNull(storage.getString(keys.externalId))
    }

    @Test
    fun `an identify answered unimplemented is kept when the re-ask holds`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.answerNextHello(identifyHolds())

        client.identify("user-1", null)
        scheduler.runCurrent()
        assertEquals(1, transport.identifies.size)
        assertEquals(emptyList(), logger.errors.filter { it.startsWith("identify() failed") })
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(2, transport.identifies.size)
        assertEquals("user-1", storage.getString(keys.externalId))
    }

    @Test
    fun `an identify answered unimplemented whose re-ask fails is kept`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.failNextHello(RpcCode.UNAVAILABLE)

        client.identify("user-1", null)
        scheduler.runCurrent()
        assertEquals(1, transport.identifies.size)
        assertEquals(emptyList(), logger.errors)
        // No fresh answer decides nothing: it goes again once Hello next settles, on its failure backoff.
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(2, transport.identifies.size)
        assertEquals("user-1", storage.getString(keys.externalId))
    }

    @Test
    fun `an identify answered unimplemented gives way to a newer identify`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.holdHello()

        client.identify("user-1", null)
        scheduler.runCurrent()
        // The re-ask is in flight, on an answer that still lets identify run: the newer call goes out.
        client.identify("user-2", null)
        scheduler.runCurrent()
        transport.answerNextHello(identifyHolds())
        transport.releaseHello()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        // The older call is never sent after the newer one, and giving way is no failure.
        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
        assertEquals("user-2", storage.getString(keys.externalId))
        assertEquals(emptyList(), logger.errors.filter { it.startsWith("identify() failed") })
    }

    @Test
    fun `a kept identify gives way to a newer one that goes out`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.failNextHello(RpcCode.UNAVAILABLE)

        client.identify("user-1", null)
        scheduler.runCurrent()
        // Kept with no fresh answer; the last answer still lets identify run, so the next call goes out.
        client.identify("user-2", null)
        scheduler.runCurrent()
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
        assertEquals("user-2", storage.getString(keys.externalId))
    }

    @Test
    fun `a reset during the re-ask of an identify answered unimplemented drops it`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.holdHello()

        client.identify("user-1", null)
        scheduler.runCurrent()
        client.reset()
        scheduler.runCurrent()
        transport.answerNextHello(identifyHolds())
        transport.releaseHello()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(1, transport.identifies.size)
        assertTrue("identify() finished after the identity was reset; it was not applied" in logger.debugs)
    }

    @Test
    fun `an opt-out during the re-ask of an identify answered unimplemented drops it`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.holdHello()

        client.identify("user-1", null)
        scheduler.runCurrent()
        // Consent leaves, and comes back, while the server is asked again.
        client.optOutTracking()
        client.optInTracking()
        scheduler.runCurrent()
        transport.answerNextHello(identifyHolds())
        transport.releaseHello()
        scheduler.runCurrent()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        // Opting out forgets the identity, so the call no longer belongs to anyone and is not kept.
        assertEquals(1, transport.identifies.size)
        assertTrue("identify() finished after the identity was reset; it was not applied" in logger.debugs)
    }

    @Test
    fun `a kept identify survives destroy`() {
        transport.answerNextHello(identifyHolds())
        val client = client()
        client.identify("user-1", null)
        scheduler.runCurrent()

        val destroyed = client.destroy()
        scheduler.runCurrent()

        assertTrue(destroyed.isCompleted)
        assertEquals(emptyList(), transport.identifies)
        val anonymousId = anonymousId()
        assertEquals(listOf(StoredIdentify("user-1", emptyMap(), anonymousId)), keptCalls())
        assertTrue("Keeping identify() for the next Pug.init()" in logger.debugs)

        // The next launch, on a server that now takes identify.
        client(destroyed)
        scheduler.runCurrent()

        val sent = transport.identifies.single()
        assertEquals("user-1", sent.externalId)
        assertEquals(anonymousId, sent.anonymousId)
        assertTrue("identify() from an earlier launch waits for the server" in logger.debugs)
        assertEquals("user-1", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a kept identify survives a killed process`() {
        transport.answerNextHello(identifyHolds())
        val killed = TestCoroutineScheduler()
        val client = client(worker = StandardTestDispatcher(killed))
        client.identify("user-1", null)
        killed.runCurrent()
        assertEquals(1, transport.helloRequests.size)

        // The process dies holding the call: no destroy, and its worker never runs again.
        client()
        scheduler.runCurrent()

        assertEquals(listOf("user-1"), transport.identifies.map { it.externalId })
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `an unreadable stored identify is dropped`() {
        storage.putString(keys.keptIdentify, "not json")

        client()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
        assertTrue("A stored identify() could not be read; it was dropped" in logger.debugs)
        assertEquals(emptyList(), transport.identifies)
    }

    @Test
    fun `a restored identify goes before a newer one`() {
        storeKeptIdentify()
        val client = client()
        client.identify("user-2", null)
        transport.hold()

        // Hello lets identify run: only the restored call goes, carrying the history it was made under.
        scheduler.runCurrent()
        assertEquals(listOf(IdentifyRequest("user-1", emptyMap(), "anon-1")), transport.identifies)

        // Once it has landed, the newer call goes, without the anonymous id the restored call linked.
        transport.releaseAll()
        scheduler.runCurrent()

        assertEquals(IdentifyRequest("user-2", emptyMap(), null), transport.identifies.last())
        assertEquals(2, transport.identifies.size)
        assertEquals("user-2", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a restored identify answered unimplemented stays first`() {
        storeKeptIdentify()
        val client = client()
        client.identify("user-2", null)
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.answerNextHello(served())
        transport.failNextHello(RpcCode.UNAVAILABLE)

        scheduler.runCurrent()
        // The re-ask brought no answer: the restored call is kept, still first, and the newer one waits behind it.
        assertEquals(listOf("user-1"), transport.identifies.map { it.externalId })
        assertEquals(listOf("user-1", "user-2"), keptCalls().map { it.externalId })
        assertEquals(emptyList(), logger.errors)

        // Hello next settles on its failure backoff.
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(listOf("user-1", "user-1", "user-2"), transport.identifies.map { it.externalId })
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a restored identify cut off by destroy goes again next launch`() {
        storeKeptIdentify()
        val client = client()
        transport.hold()
        scheduler.runCurrent()
        assertEquals(1, transport.identifies.size)

        // destroy waits its ten seconds for the call, then cancels it.
        val destroyed = client.destroy()
        scheduler.advanceTimeBy(TEARDOWN_TIMEOUT_MS)
        scheduler.runCurrent()
        assertTrue(destroyed.isCompleted)
        assertEquals(listOf(StoredIdentify("user-1", emptyMap(), "anon-1")), keptCalls())

        transport.releaseAll()
        client(destroyed)
        scheduler.runCurrent()

        assertEquals(listOf("user-1", "user-1"), transport.identifies.map { it.externalId })
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `destroy while the restored identify is in flight sends nothing more`() {
        storeKeptIdentify()
        val client = client()
        client.identify("user-2", null)
        transport.hold()
        scheduler.runCurrent()

        // The restored call lands while destroy waits for it: the newer call stays for the next launch.
        val destroyed = client.destroy()
        scheduler.runCurrent()
        transport.releaseAll()
        scheduler.runCurrent()

        assertTrue(destroyed.isCompleted)
        assertEquals(listOf("user-1"), transport.identifies.map { it.externalId })
        assertEquals(listOf(StoredIdentify("user-2", emptyMap(), "anon-1")), keptCalls())
        assertTrue("Keeping identify() for the next Pug.init()" in logger.debugs)
    }

    @Test
    fun `reset() drops a restored identify`() {
        storeKeptIdentify()
        transport.answerNextHello(identifyHolds())
        val client = client()
        scheduler.runCurrent()

        client.reset()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.identifies)
        assertNull(storage.getString(keys.keptIdentify))
        assertTrue("identify() was dropped: reset() ran while it waited for the server" in logger.debugs)
    }

    @Test
    fun `an opt-out drops a restored identify`() {
        storeKeptIdentify()
        transport.answerNextHello(identifyHolds())
        val client = client()
        scheduler.runCurrent()

        // Opting back in asks Hello again, on a server that now takes identify.
        client.optOutTracking()
        client.optInTracking()
        scheduler.advanceTimeBy(HOLD_RECHECK_MS)
        scheduler.runCurrent()

        assertEquals(emptyList(), transport.identifies)
        assertNull(storage.getString(keys.keptIdentify))
        assertTrue(
            "identify() was dropped: tracking consent was denied while it waited for the server" in logger.debugs,
        )
    }

    @Test
    fun `a restored identify whose send fails is dropped, and the newer call goes`() {
        storeKeptIdentify()
        transport.holdHello()
        val client = client()
        client.identify("user-2", null)
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNAVAILABLE)

        // Hello lets identify run: user-1 goes and fails, which settles it.
        transport.releaseHello()
        scheduler.runCurrent()

        assertTrue(logger.errors.any { it.startsWith("identify() failed") })
        // Nothing linked anon-1, so user-2 carries it.
        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
        assertEquals(IdentifyRequest("user-2", emptyMap(), "anon-1"), transport.identifies.last())
        assertEquals("user-2", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a restored identify answered unimplemented whose re-ask lets it run is dropped, and the newer call goes`() {
        storeKeptIdentify()
        transport.holdHello()
        val client = client()
        client.identify("user-2", null)
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)

        // Hello lets identify run: user-1 goes, is answered unimplemented, and the re-ask's fresh answer still
        // lets identify run.
        transport.releaseHello()
        scheduler.runCurrent()

        assertEquals(2, transport.helloRequests.size)
        assertTrue(logger.errors.any { it.startsWith("identify() failed") })
        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
        assertEquals("user-2", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a newer identify replaces the second call an earlier launch kept`() {
        storeKeptIdentify(listOf("user-1", "user-k"))
        transport.holdHello()
        val client = client()
        client.identify("user-2", null)
        scheduler.runCurrent()
        // The newest call takes the second place; the first stays first.
        assertEquals(listOf("user-1", "user-2"), keptCalls().map { it.externalId })

        transport.releaseHello()
        scheduler.runCurrent()

        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
        assertEquals("user-2", storage.getString(keys.externalId))
        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `dryRun leaves a stored identify alone`() {
        storage.putString(keys.keptIdentify, STORED_IDENTIFY)
        val client = client { dryRun = true }
        scheduler.runCurrent()

        val destroyed = client.destroy()
        scheduler.runCurrent()

        assertTrue(destroyed.isCompleted)
        assertEquals(STORED_IDENTIFY, storage.getString(keys.keptIdentify))
        assertFalse("identify() from an earlier launch waits for the server" in logger.debugs)
        assertFalse("Keeping identify() for the next Pug.init()" in logger.debugs)
    }

    @Test
    fun `reset() removes the stored identify`() {
        transport.answerNextHello(identifyHolds())
        val client = client()
        client.identify("user-1", null)
        scheduler.runCurrent()
        assertEquals(listOf("user-1"), keptCalls().map { it.externalId })

        client.reset()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `reset() in a dryRun launch removes the stored identify`() {
        storage.putString(keys.keptIdentify, STORED_IDENTIFY)
        val client = client { dryRun = true }

        // The call was never restored, so only storage holds it.
        client.reset()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `an opt-out removes the stored identify`() {
        transport.answerNextHello(identifyHolds())
        val client = client()
        client.identify("user-1", null)
        scheduler.runCurrent()
        assertEquals(listOf("user-1"), keptCalls().map { it.externalId })

        client.optOutTracking()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a recorded denial at start drops the stored identify`() {
        storage.putString(keys.consent, "denied")
        storage.putString(keys.keptIdentify, STORED_IDENTIFY)

        client()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
    }

    @Test
    fun `a denial by default at start drops the stored identify`() {
        storage.putString(keys.keptIdentify, STORED_IDENTIFY)
        val client = client { defaultTrackingConsent = DENIED }
        scheduler.runCurrent()

        // Consent granted later sends nothing the earlier launch kept.
        client.optInTracking()
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
        assertEquals(emptyList(), transport.identifies)
    }

    @Test
    fun `a newer identify replaces the stored one`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextIdentify(RpcCode.UNIMPLEMENTED)
        transport.failNextHello(RpcCode.UNAVAILABLE)
        client.identify("user-1", null)
        scheduler.runCurrent()
        // Kept with no fresh answer, and stored.
        assertEquals(listOf("user-1"), keptCalls().map { it.externalId })

        // The last answer still lets identify run, so the newer call goes out in its place.
        client.identify("user-2", null)
        scheduler.runCurrent()

        assertNull(storage.getString(keys.keptIdentify))
        assertEquals(listOf("user-1", "user-2"), transport.identifies.map { it.externalId })
    }

    @Test
    fun `a batch answered unimplemented whose re-ask fails is kept`() {
        val client = client { batchMaxSize = 1 }
        scheduler.runCurrent()
        transport.batchFailure = RpcCode.UNIMPLEMENTED
        repeat(7) { transport.failNextHello(RpcCode.UNAVAILABLE) }

        client.track("a", null, null)
        scheduler.advanceTimeBy(105_000)
        scheduler.runCurrent()

        // The batch goes again each time Hello settles, never at once. Each round counts two failed asks,
        // the scheduled one and the immediate re-ask, so the gaps grow fourfold: 5 s, 20 s, 80 s.
        assertEquals(listOf(0L, 5_000, 25_000, 105_000), transport.batchTimes)
        assertEquals(listOf("a"), stored().map { it.kind })
        assertEquals(emptyList(), logger.errors)
        assertEquals(
            listOf(
                "Sending 1 event failed (unimplemented: scripted); retrying once CheckCompatibility is asked again. " +
                    "Until a send succeeds, failures are logged at debug level",
            ),
            logger.warnings,
        )
    }

    @Test
    fun `flush() leaves a parked batch parked`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        transport.failNextHello(RpcCode.UNAVAILABLE)
        client.track("a", null, null)
        client.flush()
        scheduler.runCurrent()
        // Sent, answered unimplemented, and re-asked with no answer: parked.
        assertEquals(listOf(0L), transport.batchTimes)

        // However often the app flushes, the batch waits for the gate.
        client.flush()
        client.flush()
        scheduler.runCurrent()
        assertEquals(listOf(0L), transport.batchTimes)
        // The gate's next settle, its 5 s retry, sends it.
        scheduler.advanceTimeBy(5_000)
        scheduler.runCurrent()

        assertEquals(listOf(0L, 5_000L), transport.batchTimes)
        assertNull(storage.getString(keys.queue))
    }

    @Test
    fun `a batch answered unimplemented while destroy drains is kept for the next launch`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        client.track("a", null, null)
        scheduler.runCurrent()

        val destroyed = client.destroy()
        scheduler.runCurrent()

        // Destroy asks Hello nothing more, so the re-ask brings no answer and the batch stays.
        assertTrue(destroyed.isCompleted)
        assertEquals(1, transport.helloRequests.size)
        assertEquals(listOf("a"), stored().map { it.kind })
    }

    @Test
    fun `destroy before the first answer keeps events on disk`() {
        val client = client()
        client.track("a", null, null)

        val destroyed = client.destroy()
        scheduler.runCurrent()

        // destroy ignores the answer in flight, so nothing decides the final flush: the events wait.
        assertTrue(destroyed.isCompleted)
        assertEquals(emptyList(), transport.batches)
        assertEquals(listOf("a"), stored().map { it.kind })
    }

    @Test
    fun `destroy during a re-ask whose Hello hangs does not wait for it`() {
        val client = client()
        scheduler.runCurrent()
        transport.failNextBatch(RpcCode.UNIMPLEMENTED)
        transport.holdHello()
        client.track("a", null, null)
        client.flush()
        scheduler.runCurrent()
        assertEquals(2, transport.helloRequests.size)

        val destroyed = client.destroy()
        scheduler.runCurrent()

        // Destroy ends the hanging ask: the re-ask brings no answer, and the batch stays for the next launch.
        assertTrue(destroyed.isCompleted)
        assertEquals(listOf("a"), stored().map { it.kind })
    }

    @Test
    fun `destroy while events hold keeps them stored and does not wait for Hello`() {
        transport.holdHello()
        val client = client()
        client.track("a", null, null)
        scheduler.runCurrent()

        val destroyed = client.destroy()
        scheduler.runCurrent()
        assertTrue(destroyed.isCompleted)
        assertEquals(listOf("a"), stored().map { it.kind })
        assertEquals(emptyList(), transport.batches)
        transport.releaseHello()
        client(previousTeardown = destroyed)
        scheduler.runCurrent()

        assertEquals(listOf(listOf("a")), transport.kinds)
    }

    @Test
    fun `after destroy, nothing is asked or sent, however long time runs`() {
        val client = client()
        // Hello answers first, so events run: one batch goes, and stays in flight.
        scheduler.runCurrent()
        transport.hold()
        client.track("a", null, null)
        client.flush()
        scheduler.runCurrent()
        // An hour on, the next event refreshes the answer, which now holds events: the re-check falls due 5
        // minutes on.
        scheduler.advanceTimeBy(HOUR)
        transport.answerNextHello(eventsHold())
        client.track("b", null, null)
        scheduler.runCurrent()
        assertEquals(2, transport.helloRequests.size)
        assertEquals(1, transport.batches.size)

        // Destroyed 5 s before the re-check, so it falls due while teardown waits its ten seconds for the batch in
        // flight, which destroy then cancels; the cancelled call still finishes.
        scheduler.advanceTimeBy(HOLD_RECHECK_MS - 5_000)
        val teardown = client.destroy()
        scheduler.advanceTimeBy(TEARDOWN_TIMEOUT_MS)
        scheduler.runCurrent()
        assertTrue(teardown.isCompleted)
        transport.releaseAll()
        // Past the hourly refresh and the longest backoff.
        scheduler.advanceTimeBy(2 * HOUR)
        scheduler.runCurrent()

        assertEquals(2, transport.helloRequests.size)
        assertEquals(1, transport.batches.size)
        assertEquals(emptyList(), transport.identifies)
    }

    private fun client(
        previousTeardown: Job? = null,
        worker: CoroutineDispatcher = this.worker,
        configure: Options.Builder.() -> Unit = {},
    ): Client {
        val options =
            Options("pub_key") {
                logger = this@ClientTest.logger
                storage = this@ClientTest.storage
                debug = true
                configure()
            }
        return Client(
            PROJECT,
            options,
            transport,
            worker,
            platform,
            clock = { START + scheduler.currentTime },
            ids = ids,
            random = FixedRandom(),
            sdkInt = 26,
        ).also { it.start(previousTeardown) }
    }

    // A launch whose predecessor kept identify() calls, user-1 alone by default, made under the anonymous id it
    // restores, anon-1.
    private fun storeKeptIdentify(externalIds: List<String> = listOf("user-1")) {
        storage.putString(keys.profile, """{"anonymousId":"anon-1"}""")
        val calls = externalIds.joinToString(",") { """{"externalId":"$it","traits":{},"anonymousId":"anon-1"}""" }
        storage.putString(keys.keptIdentify, """{"format":1,"calls":[$calls]}""")
    }

    // The identify() calls kept in storage for the next launch.
    private fun keptCalls(): List<StoredIdentify> =
        KeptIdentifyStore(storage, keys.keptIdentify, RecordingLogger().safe()).load()

    private fun anonymousId(): String =
        JSONObject(assertNotNull(storage.getString(keys.profile))).getString("anonymousId")

    private fun stored(): List<Event> {
        val array = JSONArray(assertNotNull(storage.getString(keys.queue)))
        return List(array.length()) { assertNotNull(EventJson.decode(array.getJSONObject(it))) }
    }

    private fun event(kind: String) = Event(
        eventId = "00000000-0000-7000-8000-0000000000ff",
        kind = kind,
        distinctId = "anon-1",
        sessionId = "00000000-0000-7000-8000-0000000000aa",
        occurTimeMillis = START,
        autoProperties = emptyMap(),
        customProperties = emptyMap(),
    )

    // Hello's answer from a server that serves both packages.
    private fun served() =
        HelloResponse(listOf(ProtocolPackage(EVENTS, 1, SERVED, ""), ProtocolPackage(PROFILES, 1, SERVED, "")))

    // Hello's answer from a server that serves events but not yet profiles, so identify holds.
    private fun identifyHolds() = HelloResponse(listOf(ProtocolPackage(EVENTS, 1, SERVED, "")))

    // ... and from one that disabled events, so they hold.
    private fun eventsHold() =
        HelloResponse(listOf(ProtocolPackage(EVENTS, 1, DISABLED, ""), ProtocolPackage(PROFILES, 1, SERVED, "")))

    private companion object {
        const val PROJECT = "proj_1"
        const val START = 1_760_000_000_000L
        const val HOUR = 3_600_000L
        const val HOLD_RECHECK_MS = 300_000L

        // identify("user-1") as an earlier launch stored it, made under anon-1.
        const val STORED_IDENTIFY =
            """{"format":1,"calls":[{"externalId":"user-1","traits":{},"anonymousId":"anon-1"}]}"""

        // public.protocol.v1.PackageStatus, by wire number.
        const val SERVED = 1
        const val DISABLED = 3
    }
}
