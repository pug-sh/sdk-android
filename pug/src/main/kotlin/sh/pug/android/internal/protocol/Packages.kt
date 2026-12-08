package sh.pug.android.internal.protocol

import sh.pug.android.internal.transport.HttpTransport

/** The package of an RPC path: `/sdk.events.v1.EventsService/BatchCreate` is in `sdk.events.v1`. */
internal fun packageOf(path: String): String = path.removePrefix("/").substringBefore('/').substringBeforeLast('.')

internal val EVENTS: String = packageOf(HttpTransport.BATCH_CREATE_PATH)

internal val PROFILES: String = packageOf(HttpTransport.IDENTIFY_PATH)
