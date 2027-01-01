package sh.pug.android.internal.event

import android.os.Build
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.truncateUtf8
import sh.pug.android.internal.wire.PropertyValue

/**
 * Maps host values onto `PropertyValue`, dropping what the server would reject: one bad value would
 * cost its whole event, and on a server before v0.0.55 the events sent alongside it too.
 */
internal class PropertyMapper(private val logger: SafeLogger, private val sdkInt: Int = Build.VERSION.SDK_INT) {
    /** Custom properties may not start with `$`, which is reserved for auto-properties. [PASSIVE] is the exception. */
    fun mapCustom(kind: String, properties: Map<String, Any?>): Map<String, PropertyValue> =
        map(kind, properties, auto = false)

    /** Auto-property keys must start with `$`. */
    fun mapAuto(kind: String, properties: Map<String, Any?>): Map<String, PropertyValue> =
        map(kind, properties, auto = true)

    private fun map(kind: String, properties: Map<String, Any?>, auto: Boolean): Map<String, PropertyValue> {
        val mapped = LinkedHashMap<String, PropertyValue>()
        val schema = if (auto) null else WellKnownEvents.byKind[kind]
        try {
            for (entry in properties.entries) {
                val key: String? = entry.key
                val value = entry.value ?: continue
                when {
                    key == null -> logger.warn("A property with a null key on event \"$kind\" was dropped")

                    key != PASSIVE && key.startsWith('$') != auto -> logger.warn(
                        if (auto) {
                            "Auto-property \"$key\" was dropped: auto-property keys start with '$'"
                        } else {
                            "Property \"$key\" on event \"$kind\" was dropped: keys starting with '$' are reserved"
                        },
                    )

                    else -> convert(kind, key, value)?.let { mapped[key] = coerce(schema, key, it) }
                }
            }
        } catch (t: Throwable) {
            logger.warn("The properties of event \"$kind\" could not be read; ${mapped.size} were kept", t)
        }
        return mapped
    }

    // A double-typed property of a well-known event gets one column type, even from `price: 10`.
    private fun coerce(schema: EventSchema?, key: String, value: PropertyValue): PropertyValue {
        if (value !is PropertyValue.IntValue || schema?.field(key)?.type != FieldType.DOUBLE) return value
        return PropertyValue.DoubleValue(value.value.toDouble())
    }

    private fun convert(kind: String, key: String, value: Any): PropertyValue? = try {
        if (key == PASSIVE) passiveMark(value) else truncate(kind, key, toPropertyValue(value))
    } catch (e: UnsupportedValueException) {
        logger.warn("Property \"$key\" on event \"$kind\" was dropped: ${e.message}")
        null
    } catch (t: Throwable) {
        logger.warn("Property \"$key\" on event \"$kind\" was dropped: reading it threw", t)
        null
    }

    private fun passiveMark(value: Any): PropertyValue {
        if (value is Boolean) return PropertyValue.BoolValue(value)
        throw UnsupportedValueException("expected true or false, got ${value::class.simpleName}")
    }

    private fun toPropertyValue(value: Any): PropertyValue = when (val scalar = scalarOf(value)) {
        is HostScalar.Text -> PropertyValue.StringValue(scalar.value)
        is HostScalar.Bool -> PropertyValue.BoolValue(scalar.value)
        is HostScalar.Integer -> PropertyValue.IntValue(scalar.value)
        is HostScalar.Decimal -> finite(scalar.value)
        is HostScalar.Digits -> PropertyValue.StringValue(scalar.value)
        null -> other(value)
    }

    private fun other(value: Any): PropertyValue {
        if (HostJson.isCollection(value)) {
            return PropertyValue.StringValue(HostJson.toJsonText(HostJson.toJsonValue(value, sdkInt)))
        }
        durationOf(value, sdkInt)?.let { return it }
        val millis = epochMillisOf(value, sdkInt) ?: return PropertyValue.StringValue(value.toString())
        return PropertyValue.TimestampValue(millis)
    }

    private fun finite(value: Double): PropertyValue {
        if (!value.isFinite()) throw UnsupportedValueException("$value is not a finite number")
        return PropertyValue.DoubleValue(value)
    }

    private fun truncate(kind: String, key: String, value: PropertyValue): PropertyValue {
        if (value !is PropertyValue.StringValue) return value
        val truncated = value.value.truncateUtf8(MAX_STRING_BYTES)
        if (truncated.length == value.value.length) return value
        logger.warn("Property \"$key\" on event \"$kind\" was truncated to $MAX_STRING_BYTES bytes")
        return PropertyValue.StringValue(truncated)
    }
}
