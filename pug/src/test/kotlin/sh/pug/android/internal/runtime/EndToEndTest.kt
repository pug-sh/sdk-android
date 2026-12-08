package sh.pug.android.internal.runtime

import com.google.protobuf.DynamicMessage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.QueueDispatcher
import mockwebserver3.RecordedRequest
import sh.pug.android.MemoryStorage
import sh.pug.android.Options
import sh.pug.android.internal.FixedRandom
import sh.pug.android.internal.platform.FakePlatform
import sh.pug.android.internal.storage.StorageKeys
import sh.pug.android.internal.transport.HttpTransport
import sh.pug.android.internal.wire.ReferenceMessages

/** The whole pipeline on a real worker, over HTTP, with requests decoded by protobuf-java. */
class EndToEndTest {
    private val server = MockWebServer().apply { dispatcher = HelloAnswering() }

    @BeforeTest
    fun startServer() {
        server.start()
    }

    @AfterTest
    fun stopServer() {
        server.close()
    }

    @Test
    fun `tracked events reach the server as one batch`() {
        server.enqueue(protobufResponse(ReferenceMessages.batchResponse(accepted = 3, dropped = 0, emptyMap())))
        val client = client { batchMaxSize = 3 }

        client.track("checkout_started", mapOf("cartId" to "c1", "items" to 2), null)
        client.track("add_to_cart", mapOf("price" to 9.99), null)
        client.track("purchase", null, null)

        // Hello is asked first, and the events wait for its answer.
        val hello = server.takeRequestWithin()
        assertEquals(HttpTransport.HELLO_PATH, hello.url.encodedPath)
        assertEquals(
            "sdk-android",
            DynamicMessage.parseFrom(ReferenceMessages.helloRequest, hello.bodyBytes()).string("sdk"),
        )
        val request = takeDataRequest()
        assertEquals("/sdk.events.v1.EventsService/BatchCreate", request.url.encodedPath)
        val events = request.decodeEvents()
        assertEquals(listOf("checkout_started", "add_to_cart", "purchase"), events.map { it.string("kind") })
        assertEquals(1, events.map { it.string("session_id") }.distinct().size)
        assertEquals(1, events.map { it.string("distinct_id") }.distinct().size)
        assertTrue(events.first().string("distinct_id").startsWith("anon-"))
        assertEquals(mapOf("cartId" to "c1", "items" to 2L), events[0].properties("custom_properties"))
        assertEquals(mapOf("price" to 9.99), events[1].properties("custom_properties"))
        assertEquals(PROJECT, events[2].properties("auto_properties")["\$projectId"])
        destroy(client)
    }

    @Test
    fun `identify reaches the server with the anonymous id`() {
        server.enqueue(protobufResponse(ByteArray(0)))
        server.enqueue(protobufResponse(ReferenceMessages.batchResponse(accepted = 1, dropped = 0, emptyMap())))
        val storage = MemoryStorage()
        val client = client(storage) { batchMaxSize = 1 }

        client.identify("user-42", mapOf("plan" to "pro"))
        val identify = takeDataRequest()
        awaitLinked(storage)
        client.track("after", null, null)
        val batch = takeDataRequest()

        assertEquals("/sdk.profiles.v1.ProfilesSDKService/Identify", identify.url.encodedPath)
        val message = DynamicMessage.parseFrom(ReferenceMessages.identifyRequest, identify.bodyBytes())
        assertEquals("user-42", message.string("external_id"))
        assertTrue(message.string("anonymous_id").startsWith("anon-"))
        assertEquals("user-42", batch.decodeEvents().single().string("distinct_id"))
        destroy(client)
    }

    @Test
    fun `a batch the server could not take is sent again`() {
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(protobufResponse(ReferenceMessages.batchResponse(accepted = 1, dropped = 0, emptyMap())))
        val client = client {
            batchMaxSize = 1
            batchMaxWaitMs = 0
        }

        client.track("app_open", null, null)
        val failed = takeDataRequest()
        val retried = takeDataRequest()

        assertContentEquals(failed.bodyBytes(), retried.bodyBytes())
        destroy(client)
    }

    private fun client(storage: MemoryStorage = MemoryStorage(), configure: Options.Builder.() -> Unit): Client {
        val options =
            Options("pub_test") {
                endpoint = server.url("/").toString()
                this.storage = storage
                configure()
            }
        val transport = HttpTransport(options.endpoint, options.apiKey, 5_000, 5_000)
        val worker = Dispatchers.IO.limitedParallelism(1)
        return Client(PROJECT, options, transport, worker, FakePlatform(), random = FixedRandom())
            .also { it.start(null) }
    }

    // The next request other than Hello, which the server answers on its own.
    private fun takeDataRequest(): RecordedRequest {
        while (true) {
            val request = server.takeRequestWithin()
            if (request.url.encodedPath != HttpTransport.HELLO_PATH) return request
        }
    }

    // The link lands on the worker after the response, so it can trail the server seeing the request.
    private fun awaitLinked(storage: MemoryStorage) = runBlocking {
        withTimeout(10_000) {
            while (storage.getString(StorageKeys(PROJECT).externalId) == null) delay(10)
        }
    }

    private fun destroy(client: Client) = runBlocking {
        withTimeout(10_000) { client.destroy().join() }
    }

    // Answers Hello as a server serving what this release requires, and every other request from the queue.
    private class HelloAnswering : QueueDispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
            if (request.url.encodedPath == HttpTransport.HELLO_PATH) {
                protobufResponse(servedHello())
            } else {
                super.dispatch(request)
            }
    }

    private companion object {
        const val PROJECT = "proj_e2e"
    }
}
