package sh.pug.android.internal.transport

import sh.pug.android.internal.wire.BatchCreateResponse
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.HelloRequest
import sh.pug.android.internal.wire.HelloResponse
import sh.pug.android.internal.wire.IdentifyRequest

internal interface Transport {
    /**
     * Returns the server's acknowledgement, or null when a 2xx body could not be decoded (the
     * request was still accepted). Throws [TransportException] for every failure.
     */
    suspend fun sendBatch(events: List<Event>): BatchCreateResponse?

    suspend fun identify(request: IdentifyRequest)

    /**
     * Asks which packages the server serves, without the API key. Throws [TransportException] for every
     * failure; a server older than CheckCompatibility answers [RpcCode.UNIMPLEMENTED].
     */
    suspend fun hello(request: HelloRequest): HelloResponse
}
