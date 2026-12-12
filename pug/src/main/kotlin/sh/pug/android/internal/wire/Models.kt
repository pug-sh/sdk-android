package sh.pug.android.internal.wire

internal sealed interface PropertyValue {
    data class StringValue(val value: String) : PropertyValue

    data class IntValue(val value: Long) : PropertyValue

    data class DoubleValue(val value: Double) : PropertyValue

    data class BoolValue(val value: Boolean) : PropertyValue

    data class TimestampValue(val epochMillis: Long) : PropertyValue

    data class DurationValue(val seconds: Long, val nanos: Int) : PropertyValue
}

internal data class Event(
    val eventId: String,
    val kind: String,
    val distinctId: String,
    val sessionId: String,
    val occurTimeMillis: Long,
    val autoProperties: Map<String, PropertyValue>,
    val customProperties: Map<String, PropertyValue>,
)

internal sealed interface JsonValue {
    data object Null : JsonValue

    data class NumberValue(val value: Double) : JsonValue

    data class StringValue(val value: String) : JsonValue

    data class BoolValue(val value: Boolean) : JsonValue

    data class ObjectValue(val fields: Map<String, JsonValue>) : JsonValue

    data class ArrayValue(val values: List<JsonValue>) : JsonValue
}

internal data class IdentifyRequest(
    val externalId: String,
    val traits: Map<String, JsonValue>,
    val anonymousId: String?,
)

internal data class BatchCreateResponse(
    val accepted: Long,
    val droppedByReason: Map<String, Long>,
    val invalidEvents: List<InvalidEvent>,
)

internal data class InvalidEvent(val index: Long, val violations: List<String>)

/** What the SDK asks the server's CheckCompatibility: its name, its release, and the minor each package needs. */
internal data class HelloRequest(val sdk: String, val sdkVersion: String, val requires: Map<String, Int>)

/** The server's answer to Hello: each package it knows, in the server's order. */
internal data class HelloResponse(val packages: List<ProtocolPackage>)

/** [status] stays the wire number, so a status newer than this release survives decoding as itself. */
internal data class ProtocolPackage(val name: String, val minor: Int, val status: Int, val sunset: String)
