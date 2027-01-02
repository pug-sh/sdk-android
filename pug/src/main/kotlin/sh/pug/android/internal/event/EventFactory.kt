package sh.pug.android.internal.event

import sh.pug.android.internal.IdGenerator
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.wire.Event
import sh.pug.android.internal.wire.PropertyValue
import sh.pug.android.internal.wire.Wire

internal const val PLATFORM: String = "android"

// A crawler collector's kind: the server requires the crawler's request on it and no identity, so it
// drops every SDK event of this kind.
private const val CRAWLER_REQUEST = "crawler_request"

/** The server's limit on the kind of an incoming event. */
internal const val MAX_KIND_LENGTH: Int = 255

/** The server's `Event.kind` pattern, `^[a-zA-Z0-9_.-]+$`. */
internal fun isValidKind(kind: String): Boolean = kind.isNotEmpty() &&
    kind.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }

/** The one property starting with `$` that an app may set. */
internal const val PASSIVE: String = "\$passive"

/** Whether the event can come while the user isn't there: as its mark in [properties] says, else as its [kind] does. */
internal fun isPassive(kind: String, properties: Map<String, PropertyValue>): Boolean {
    val mark = properties[PASSIVE] as? PropertyValue.BoolValue
    return mark?.value ?: (WellKnownEvents.byKind[kind]?.passive == true)
}

internal class EventFactory(
    private val projectId: String,
    private val sdkName: String,
    private val sdkVersion: String,
    private val logger: SafeLogger,
    private val properties: PropertyMapper,
    private val ids: IdGenerator,
) {
    /** Logs and returns false for a kind the server would drop the event for (before v0.0.55, its batch). */
    fun acceptsKind(kind: String): Boolean {
        if (kind == CRAWLER_REQUEST) {
            logger.warn("Event \"$kind\" was dropped: the kind is reserved for server-side crawler collectors")
            return false
        }
        if (kind.isBlank()) {
            logger.warn("An event with a blank kind was dropped")
            return false
        }
        if (!isValidKind(kind)) {
            logger.warn("Event \"$kind\" was dropped: a kind may only contain letters, digits, '_', '.' and '-'")
            return false
        }
        if (kind.length > MAX_KIND_LENGTH) {
            logger.warn("Event \"$kind\" was dropped: a kind may be at most $MAX_KIND_LENGTH characters long")
            return false
        }
        return true
    }

    /** [timestamp] when the caller set a usable one, else the time of the call. */
    fun occurTime(kind: String, timestamp: Long?, callTimeMillis: Long): Long {
        if (timestamp == null) return callTimeMillis
        if (timestamp in OCCUR_TIME_MILLIS) return timestamp
        logger.warn("Event \"$kind\" has a timestamp outside 1970 to 9999 ($timestamp); using the time of the call")
        return callTimeMillis
    }

    /**
     * Builds the event for an already-accepted [kind] from [customProperties] the caller mapped, or
     * returns null when it would not fit in a request. `$projectId`, `$lib`, `$sdkVersion` and
     * `$platform` always come from the SDK. An event outside a session, whose [sessionId] is null,
     * carries its own id there, since the server requires one.
     */
    fun create(
        kind: String,
        customProperties: Map<String, PropertyValue>,
        autoProperties: Map<String, Any?>,
        distinctId: String,
        sessionId: String?,
        occurTimeMillis: Long,
    ): Event? {
        val auto = LinkedHashMap(properties.mapAuto(kind, autoProperties))
        auto["\$projectId"] = PropertyValue.StringValue(projectId)
        auto["\$lib"] = PropertyValue.StringValue(sdkName)
        auto["\$sdkVersion"] = PropertyValue.StringValue(sdkVersion)
        auto["\$platform"] = PropertyValue.StringValue(PLATFORM)
        customProperties[PASSIVE]?.let { auto[PASSIVE] = it }
        val eventId = ids.nextId()
        val event =
            Event(
                eventId = eventId,
                kind = kind,
                distinctId = distinctId,
                sessionId = sessionId ?: eventId,
                occurTimeMillis = occurTimeMillis,
                autoProperties = auto,
                customProperties = customProperties - PASSIVE,
            )
        val size = Wire.eventSize(event)
        if (size > MAX_BATCH_BYTES) {
            logger.error(
                "Event \"$kind\" was dropped: it encodes to $size bytes, over the $MAX_BATCH_BYTES-byte request limit",
            )
            return null
        }
        return event
    }
}
