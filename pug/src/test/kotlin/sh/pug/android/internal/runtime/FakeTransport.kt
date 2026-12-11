package sh.pug.android.internal.runtime

import kotlinx.coroutines.CompletableDeferred
import sh.pug.android.internal.transport.RpcCode
import sh.pug.android.internal.transport.Transport
import sh.pug.android.internal.transport.TransportException
import sh.pug.android.internal.wire.BatchCreateResponse
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.HelloRequest
import sh.pug.android.internal.wire.HelloResponse
import sh.pug.android.internal.wire.IdentifyRequest
import sh.pug.android.internal.wire.ProtocolPackage

/**
 * Records every call and answers from a script, accepting everything by default. After [hold], batches
 * and identifies wait until released, which opens the window between a request and its answer;
 * [holdHello] does the same for Hello alone.
 */
internal class FakeTransport(private val now: () -> Long = { 0L }) : Transport {
    val batches = mutableListOf<List<Event>>()
    val batchTimes = mutableListOf<Long>()
    val identifies = mutableListOf<IdentifyRequest>()
    val helloRequests = mutableListOf<HelloRequest>()
    val helloTimes = mutableListOf<Long>()

    /** While set, every batch fails with this code. */
    var batchFailure: RpcCode? = null

    private val batchAnswers = ArrayDeque<() -> BatchCreateResponse?>()
    private val identifyAnswers = ArrayDeque<() -> Unit>()
    private val helloAnswers = ArrayDeque<() -> HelloResponse>()
    private var holding = false
    private val held = mutableListOf<CompletableDeferred<Unit>>()
    private var holdingHello = false
    private val heldHellos = mutableListOf<CompletableDeferred<Unit>>()

    val kinds: List<List<String>> get() = batches.map { batch -> batch.map { it.kind } }

    fun failNextBatch(code: RpcCode) {
        batchAnswers.addLast { throw failure(code) }
    }

    fun answerNextBatch(response: BatchCreateResponse?) {
        batchAnswers.addLast { response }
    }

    fun failNextIdentify(code: RpcCode) {
        identifyAnswers.addLast { throw failure(code) }
    }

    fun answerNextHello(response: HelloResponse) {
        helloAnswers.addLast { response }
    }

    fun failNextHello(code: RpcCode) {
        helloAnswers.addLast { throw failure(code) }
    }

    fun throwNextHello(error: Exception) {
        helloAnswers.addLast { throw error }
    }

    fun holdHello() {
        holdingHello = true
    }

    fun releaseHello() {
        holdingHello = false
        heldHellos.forEach { it.complete(Unit) }
        heldHellos.clear()
    }

    fun hold() {
        holding = true
    }

    /** Lets the [index]th held call, in call order, finish. */
    fun release(index: Int) {
        held[index].complete(Unit)
    }

    fun releaseAll() {
        holding = false
        held.forEach { it.complete(Unit) }
    }

    override suspend fun sendBatch(events: List<Event>): BatchCreateResponse? {
        batches += events
        batchTimes += now()
        awaitRelease()
        batchFailure?.let { throw failure(it) }
        val answer =
            batchAnswers.removeFirstOrNull()
                ?: return BatchCreateResponse(events.size.toLong(), emptyMap(), emptyList())
        return answer()
    }

    override suspend fun identify(request: IdentifyRequest) {
        identifies += request
        awaitRelease()
        identifyAnswers.removeFirstOrNull()?.invoke()
    }

    // Unscripted, the server serves every package the request names, at the minor it names.
    override suspend fun hello(request: HelloRequest): HelloResponse {
        helloRequests += request
        helloTimes += now()
        if (holdingHello) {
            val gate = CompletableDeferred<Unit>()
            heldHellos += gate
            gate.await()
        }
        val answer =
            helloAnswers.removeFirstOrNull()
                ?: return HelloResponse(request.requires.map { (name, minor) -> ProtocolPackage(name, minor, 1, "") })
        return answer()
    }

    private suspend fun awaitRelease() {
        if (!holding) return
        val gate = CompletableDeferred<Unit>()
        held += gate
        gate.await()
    }

    private fun failure(code: RpcCode) = TransportException(code, "scripted")
}
