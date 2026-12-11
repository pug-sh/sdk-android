package sh.pug.android.internal.wire

import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.DynamicMessage

/**
 * Builds the protobuf-java equivalent of each domain model, field by field from the descriptors, so
 * the hand-rolled encoder can be compared against a real protobuf implementation. Map entries are
 * added in sorted key order, matching protobuf-java's deterministic serialization.
 */
internal object ReferenceMessages {
    val batchCreateRequest: Descriptor = ProtoDescriptors.message("sdk.events.v1.BatchCreateRequest")
    val batchCreateResponse: Descriptor = ProtoDescriptors.message("sdk.events.v1.BatchCreateResponse")
    val identifyRequest: Descriptor = ProtoDescriptors.message("sdk.profiles.v1.IdentifyRequest")
    val helloRequest: Descriptor = ProtoDescriptors.message("public.protocol.v1.CheckCompatibilityRequest")
    val helloResponse: Descriptor = ProtoDescriptors.message("public.protocol.v1.CheckCompatibilityResponse")
    private val protocolPackage = ProtoDescriptors.message("public.protocol.v1.Package")
    private val event = ProtoDescriptors.message("sdk.events.v1.Event")
    private val invalidEvent = ProtoDescriptors.message("sdk.events.v1.InvalidEvent")
    private val propertyValue = ProtoDescriptors.message("common.v1.PropertyValue")
    private val timestamp = ProtoDescriptors.message("google.protobuf.Timestamp")
    private val duration = ProtoDescriptors.message("google.protobuf.Duration")
    private val struct = ProtoDescriptors.message("google.protobuf.Struct")
    private val value = ProtoDescriptors.message("google.protobuf.Value")
    private val listValue = ProtoDescriptors.message("google.protobuf.ListValue")

    fun batch(events: List<Event>): DynamicMessage = DynamicMessage
        .newBuilder(batchCreateRequest)
        .apply { events.forEach { addRepeatedField(batchCreateRequest.field("events"), event(it)) } }
        .build()

    fun identify(request: IdentifyRequest): DynamicMessage = DynamicMessage
        .newBuilder(identifyRequest)
        .apply {
            setField(identifyRequest.field("external_id"), request.externalId)
            if (request.traits.isNotEmpty()) setField(identifyRequest.field("traits"), struct(request.traits))
            request.anonymousId?.let { setField(identifyRequest.field("anonymous_id"), it) }
        }.build()

    fun batchResponse(
        accepted: Int,
        dropped: Int,
        droppedByReason: Map<String, Int>,
        invalidEvents: List<InvalidEvent> = emptyList(),
    ): DynamicMessage {
        val field = batchCreateResponse.field("dropped_by_reason")
        return DynamicMessage
            .newBuilder(batchCreateResponse)
            .setField(batchCreateResponse.field("accepted"), accepted)
            .setField(batchCreateResponse.field("dropped"), dropped)
            .apply {
                droppedByReason.toSortedMap().forEach { (reason, count) ->
                    addRepeatedField(field, mapEntry(field.messageType, reason, count))
                }
                val invalid = batchCreateResponse.field("invalid_events")
                invalidEvents.forEach { addRepeatedField(invalid, invalidEvent(it)) }
            }.build()
    }

    fun hello(request: HelloRequest): DynamicMessage {
        val requires = helloRequest.field("required_minors")
        return DynamicMessage
            .newBuilder(helloRequest)
            .setField(helloRequest.field("sdk"), request.sdk)
            .setField(helloRequest.field("sdk_version"), request.sdkVersion)
            .apply {
                request.requires.toSortedMap().forEach { (name, minor) ->
                    addRepeatedField(requires, mapEntry(requires.messageType, name, minor))
                }
            }.build()
    }

    fun helloAnswer(packages: List<DynamicMessage>, serverVersion: String? = null): DynamicMessage = DynamicMessage
        .newBuilder(helloResponse)
        .apply {
            packages.forEach { addRepeatedField(helloResponse.field("packages"), it) }
            serverVersion?.let { setField(helloResponse.field("server_version"), it) }
        }.build()

    /** A `Package` with only the fields given; [status] is a wire number, known to this release or not. */
    fun protocolPackage(name: String, minor: Int? = null, status: Int? = null, sunset: String? = null): DynamicMessage =
        DynamicMessage
            .newBuilder(protocolPackage)
            .setField(protocolPackage.field("name"), name)
            .apply {
                minor?.let { setField(protocolPackage.field("minor"), it) }
                status?.let {
                    val field = protocolPackage.field("status")
                    setField(field, field.enumType.findValueByNumberCreatingIfUnknown(it))
                }
                sunset?.let { setField(protocolPackage.field("sunset_date"), it) }
            }.build()

    private fun invalidEvent(source: InvalidEvent): DynamicMessage = DynamicMessage
        .newBuilder(invalidEvent)
        .setField(invalidEvent.field("index"), source.index.toInt())
        .apply { source.violations.forEach { addRepeatedField(invalidEvent.field("violations"), it) } }
        .build()

    private fun event(source: Event): DynamicMessage = DynamicMessage
        .newBuilder(event)
        .apply {
            setField(event.field("event_id"), source.eventId)
            addProperties("auto_properties", source.autoProperties)
            addProperties("custom_properties", source.customProperties)
            setField(event.field("distinct_id"), source.distinctId)
            setField(event.field("kind"), source.kind)
            setField(event.field("occur_time"), timestamp(source.occurTimeMillis))
            setField(event.field("session_id"), source.sessionId)
        }.build()

    private fun DynamicMessage.Builder.addProperties(fieldName: String, properties: Map<String, PropertyValue>) {
        val field = event.field(fieldName)
        properties.toSortedMap().forEach { (key, value) ->
            addRepeatedField(field, mapEntry(field.messageType, key, propertyValue(value)))
        }
    }

    private fun propertyValue(source: PropertyValue): DynamicMessage {
        val builder = DynamicMessage.newBuilder(propertyValue)
        when (source) {
            is PropertyValue.StringValue -> builder.setField(propertyValue.field("string_value"), source.value)

            is PropertyValue.IntValue -> builder.setField(propertyValue.field("int_value"), source.value)

            is PropertyValue.DoubleValue -> builder.setField(propertyValue.field("double_value"), source.value)

            is PropertyValue.BoolValue -> builder.setField(propertyValue.field("bool_value"), source.value)

            is PropertyValue.TimestampValue -> builder.setField(
                propertyValue.field("timestamp_value"),
                timestamp(source.epochMillis),
            )

            is PropertyValue.DurationValue -> builder.setField(
                propertyValue.field("duration_value"),
                DynamicMessage
                    .newBuilder(duration)
                    .setField(duration.field("seconds"), source.seconds)
                    .setField(duration.field("nanos"), source.nanos)
                    .build(),
            )
        }
        return builder.build()
    }

    private fun timestamp(epochMillis: Long): DynamicMessage = DynamicMessage
        .newBuilder(timestamp)
        .setField(timestamp.field("seconds"), Math.floorDiv(epochMillis, 1000L))
        .setField(timestamp.field("nanos"), (Math.floorMod(epochMillis, 1000L) * 1_000_000L).toInt())
        .build()

    private fun struct(fields: Map<String, JsonValue>): DynamicMessage {
        val field = struct.field("fields")
        return DynamicMessage
            .newBuilder(struct)
            .apply {
                fields.toSortedMap().forEach { (key, v) ->
                    addRepeatedField(field, mapEntry(field.messageType, key, value(v)))
                }
            }
            .build()
    }

    private fun value(source: JsonValue): DynamicMessage {
        val builder = DynamicMessage.newBuilder(value)
        when (source) {
            JsonValue.Null -> builder.setField(
                value.field("null_value"),
                value.field("null_value").enumType.findValueByNumber(0),
            )

            is JsonValue.NumberValue -> builder.setField(value.field("number_value"), source.value)

            is JsonValue.StringValue -> builder.setField(value.field("string_value"), source.value)

            is JsonValue.BoolValue -> builder.setField(value.field("bool_value"), source.value)

            is JsonValue.ObjectValue -> builder.setField(value.field("struct_value"), struct(source.fields))

            is JsonValue.ArrayValue -> {
                val list =
                    DynamicMessage
                        .newBuilder(listValue)
                        .apply { source.values.forEach { addRepeatedField(listValue.field("values"), value(it)) } }
                        .build()
                builder.setField(value.field("list_value"), list)
            }
        }
        return builder.build()
    }

    private fun mapEntry(entryType: Descriptor, key: String, value: Any): DynamicMessage = DynamicMessage
        .newBuilder(entryType)
        .setField(entryType.field("key"), key)
        .setField(entryType.field("value"), value)
        .build()

    private fun Descriptor.field(name: String) = checkNotNull(findFieldByName(name)) { "no field $name on $fullName" }
}
