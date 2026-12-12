package sh.pug.android.internal.wire

import com.google.protobuf.ByteString
import com.google.protobuf.DynamicMessage
import com.google.protobuf.UnknownFieldSet
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import sh.pug.android.internal.event.MAX_DURATION_SECONDS

class WireTest {
    @Test
    fun `batch with every property value type matches protobuf-java byte for byte`() {
        val events = listOf(fullEvent(), minimalEvent())

        val encoded = Wire.encodeBatchCreateRequest(events)

        val reference = ReferenceMessages.batch(events)
        assertContentEquals(reference.toByteArray(), encoded)
        assertEquals(reference, DynamicMessage.parseFrom(ReferenceMessages.batchCreateRequest, encoded))
    }

    @Test
    fun `oneof members holding default values are still written`() {
        val defaults =
            mapOf(
                "zero" to PropertyValue.IntValue(0),
                "zeroDouble" to PropertyValue.DoubleValue(0.0),
                "false" to PropertyValue.BoolValue(false),
                "empty" to PropertyValue.StringValue(""),
                "epoch" to PropertyValue.TimestampValue(0),
                "noTime" to PropertyValue.DurationValue(0, 0),
            )
        val event = minimalEvent().copy(customProperties = defaults)

        val parsed = DynamicMessage.parseFrom(
            ReferenceMessages.batchCreateRequest,
            Wire.encodeBatchCreateRequest(listOf(event)),
        )

        val customProperties = parsed.repeated("events").single().repeated("custom_properties")
        assertEquals(defaults.size, customProperties.size)
        for (entry in customProperties) {
            val value = entry.getField(entry.descriptorForType.findFieldByName("value")) as DynamicMessage
            assertEquals(
                1,
                value.allFields.size,
                "PropertyValue for ${entry.getField(
                    entry.descriptorForType.findFieldByName("key"),
                )} has no oneof member set",
            )
        }
    }

    @Test
    fun `empty batch encodes to an empty message`() {
        assertContentEquals(ByteArray(0), Wire.encodeBatchCreateRequest(emptyList()))
    }

    @Test
    fun `event sizes add up to the encoded batch`() {
        val events =
            listOf(
                fullEvent(),
                minimalEvent(),
                minimalEvent().copy(eventId = "", distinctId = "", sessionId = "", kind = ""),
                minimalEvent().copy(
                    occurTimeMillis = -1L,
                    customProperties =
                        mapOf(
                            "lone \uD800" to PropertyValue.StringValue("\uDC00 ends high \uD83C"),
                            "long" to PropertyValue.StringValue("x".repeat(200)),
                            "longer" to PropertyValue.StringValue("y".repeat(20_000)),
                            "wholeSecond" to PropertyValue.TimestampValue(-1_000L),
                            "epoch" to PropertyValue.TimestampValue(0L),
                            "negative" to PropertyValue.IntValue(-1),
                            "noTime" to PropertyValue.DurationValue(0, 0),
                            "backwards" to PropertyValue.DurationValue(-1, -500_000_000),
                            "longest" to PropertyValue.DurationValue(-MAX_DURATION_SECONDS, -999_999_999),
                        ),
                ),
            )

        for (event in events) {
            assertEquals(Wire.encodeBatchCreateRequest(listOf(event)).size, Wire.eventSize(event), event.kind)
        }
        assertEquals(Wire.encodeBatchCreateRequest(events).size, events.sumOf { Wire.eventSize(it) })
    }

    @Test
    fun `identify with nested traits matches protobuf-java byte for byte`() {
        val request =
            IdentifyRequest(
                externalId = "user-42",
                anonymousId = "anon-0192f3a4-1b2c-7d3e-8f40-5a6b7c8d9e0f",
                traits =
                    mapOf(
                        "plan" to JsonValue.StringValue("pro"),
                        "seats" to JsonValue.NumberValue(3.0),
                        "score" to JsonValue.NumberValue(-0.5),
                        "active" to JsonValue.BoolValue(true),
                        "trial" to JsonValue.BoolValue(false),
                        "deleted" to JsonValue.Null,
                        "address" to
                            JsonValue.ObjectValue(
                                mapOf(
                                    "city" to JsonValue.StringValue("Zürich"),
                                    "zip" to JsonValue.NumberValue(8001.0),
                                ),
                            ),
                        "tags" to
                            JsonValue.ArrayValue(
                                listOf(
                                    JsonValue.StringValue("a"),
                                    JsonValue.NumberValue(0.0),
                                    JsonValue.Null,
                                    JsonValue.BoolValue(false),
                                    JsonValue.ArrayValue(emptyList()),
                                    JsonValue.ObjectValue(emptyMap()),
                                ),
                            ),
                    ),
            )

        val encoded = Wire.encodeIdentifyRequest(request)

        val reference = ReferenceMessages.identify(request)
        assertContentEquals(reference.toByteArray(), encoded)
        assertEquals(reference, DynamicMessage.parseFrom(ReferenceMessages.identifyRequest, encoded))
    }

    @Test
    fun `identify omits traits and anonymous id when absent`() {
        val request = IdentifyRequest(externalId = "user-42", traits = emptyMap(), anonymousId = null)

        val encoded = Wire.encodeIdentifyRequest(request)

        assertContentEquals(ReferenceMessages.identify(request).toByteArray(), encoded)
        val parsed = DynamicMessage.parseFrom(ReferenceMessages.identifyRequest, encoded)
        assertEquals(setOf("external_id"), parsed.allFields.keys.map { it.name }.toSet())
    }

    @Test
    fun `decodes a batch response and skips unknown fields`() {
        val unknown =
            UnknownFieldSet
                .newBuilder()
                .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(5).build())
                .addField(
                    100,
                    UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("future")).build(),
                )
                .addField(101, UnknownFieldSet.Field.newBuilder().addFixed32(7).addFixed64(9).build())
                .build()
        val response =
            ReferenceMessages
                .batchResponse(
                    accepted = 7,
                    dropped = 5,
                    droppedByReason = mapOf(
                        "salt_unavailable" to 2,
                        "day_out_of_range" to 1,
                        "invalid_event" to 2,
                    ),
                    invalidEvents = listOf(
                        InvalidEvent(0, listOf("event.kind: value is required", "event.occur_time: value is required")),
                        InvalidEvent(9, listOf("custom_properties: exactly one field is required in oneof")),
                    ),
                )
                .toBuilder()
                .setUnknownFields(unknown)
                .build()

        val decoded = Wire.decodeBatchCreateResponse(response.toByteArray())

        assertEquals(
            BatchCreateResponse(
                7,
                mapOf("salt_unavailable" to 2L, "day_out_of_range" to 1L, "invalid_event" to 2L),
                listOf(
                    InvalidEvent(0, listOf("event.kind: value is required", "event.occur_time: value is required")),
                    InvalidEvent(9, listOf("custom_properties: exactly one field is required in oneof")),
                ),
            ),
            decoded,
        )
    }

    @Test
    fun `decodes uint32 counts above Int MAX_VALUE`() {
        val response =
            ReferenceMessages.batchResponse(
                accepted = -1,
                dropped = 0,
                droppedByReason = emptyMap(),
                invalidEvents = listOf(InvalidEvent(-1, emptyList())),
            )

        val decoded = Wire.decodeBatchCreateResponse(response.toByteArray())

        assertEquals(4_294_967_295L, decoded.accepted)
        assertEquals(listOf(InvalidEvent(4_294_967_295L, emptyList())), decoded.invalidEvents)
    }

    @Test
    fun `an empty body decodes as nothing accepted`() {
        assertEquals(BatchCreateResponse(0, emptyMap(), emptyList()), Wire.decodeBatchCreateResponse(ByteArray(0)))
    }

    @Test
    fun `malformed responses fail to decode`() {
        val truncated = ReferenceMessages.batchResponse(1, 1, mapOf("salt_unavailable" to 1)).toByteArray().let {
            it.copyOf(it.size - 1)
        }

        assertFailsWith<ProtoDecodeException> { Wire.decodeBatchCreateResponse(truncated) }
        assertFailsWith<ProtoDecodeException> { Wire.decodeBatchCreateResponse(byteArrayOf(0x08)) }
        assertFailsWith<ProtoDecodeException> { Wire.decodeBatchCreateResponse(byteArrayOf(0x1A, 0x7F)) }
        assertFailsWith<ProtoDecodeException> { Wire.decodeBatchCreateResponse(byteArrayOf(0x0B)) }
    }

    @Test
    fun `hello request matches protobuf-java byte for byte`() {
        // Out of order: the encoder sorts the map, as protobuf-java's deterministic output does.
        val request =
            HelloRequest(
                sdk = "sdk-android",
                sdkVersion = "0.3.0",
                requires = linkedMapOf("sdk.profiles.v1" to 2, "sdk.events.v1" to 1),
            )

        val encoded = Wire.encodeHelloRequest(request)

        val reference = ReferenceMessages.hello(request)
        assertContentEquals(reference.toByteArray(), encoded)
        assertEquals(reference, DynamicMessage.parseFrom(ReferenceMessages.helloRequest, encoded))
    }

    @Test
    fun `hello response decodes what protobuf-java writes`() {
        val answer = ReferenceMessages.helloAnswer(helloPackages(), serverVersion = "v0.0.70")

        assertEquals(HelloResponse(decodedHelloPackages), Wire.decodeHelloResponse(answer.toByteArray()))
    }

    @Test
    fun `hello response skips fields a newer server adds`() {
        // Written by hand, since protobuf-java writes unknown fields last: here they come ahead of the fields
        // read after them, so a field not skipped whole throws the rest off. In the response, field 9 and the
        // server version; in the third package, field 7 as a varint and field 8 holding bytes that read as a
        // minor of 99.
        var answer =
            lengthDelimited(9, "a field from a newer server".toByteArray()) +
                lengthDelimited(2, "v0.0.70".toByteArray())
        helloPackages().forEachIndexed { index, entry ->
            val unknown = if (index == 2) byteArrayOf(0x38, 0x2A, 0x42, 0x02, 0x10, 0x63) else byteArrayOf()
            answer += lengthDelimited(1, unknown + entry.toByteArray())
        }

        assertEquals(HelloResponse(decodedHelloPackages), Wire.decodeHelloResponse(answer))
    }

    @Test
    fun `hello response reads a minor as the int32 it is, so a negative one stays negative`() {
        val answer =
            ReferenceMessages.helloAnswer(
                listOf(
                    ReferenceMessages.protocolPackage("sdk.events.v1", Int.MAX_VALUE, 1),
                    ReferenceMessages.protocolPackage("sdk.profiles.v1", -1, 1),
                ),
            )

        assertEquals(
            listOf(Int.MAX_VALUE, -1),
            Wire.decodeHelloResponse(answer.toByteArray()).packages.map { it.minor },
        )
    }

    // A duplicate entry, a status this release doesn't know (9), and a package with neither minor nor status.
    private fun helloPackages() = listOf(
        ReferenceMessages.protocolPackage("sdk.events.v1", minor = 3, status = 1),
        ReferenceMessages.protocolPackage("sdk.events.v1", minor = 9, status = 3),
        ReferenceMessages.protocolPackage("sdk.profiles.v1", minor = 1, status = 2, sunset = "2027-06-01"),
        ReferenceMessages.protocolPackage("shared.insights.v1", status = 9),
        ReferenceMessages.protocolPackage("x.y.v1"),
    )

    private val decodedHelloPackages = listOf(
        ProtocolPackage("sdk.events.v1", minor = 3, status = 1, sunset = ""),
        ProtocolPackage("sdk.events.v1", minor = 9, status = 3, sunset = ""),
        ProtocolPackage("sdk.profiles.v1", minor = 1, status = 2, sunset = "2027-06-01"),
        ProtocolPackage("shared.insights.v1", minor = 0, status = 9, sunset = ""),
        ProtocolPackage("x.y.v1", minor = 0, status = 0, sunset = ""),
    )

    // A field's tag and one-byte length, then its bytes: enough for the short fields here.
    private fun lengthDelimited(field: Int, bytes: ByteArray): ByteArray {
        check(bytes.size < 128)
        return byteArrayOf((field shl 3 or 2).toByte(), bytes.size.toByte()) + bytes
    }

    private fun fullEvent() = Event(
        eventId = "0192f3a4-1b2c-7d3e-8f40-5a6b7c8d9e0f",
        kind = "add_to_cart",
        distinctId = "anon-0192f3a4-0000-7000-8000-000000000001",
        sessionId = "0192f3a4-0000-7000-8000-000000000002",
        occurTimeMillis = 1_760_000_000_123L,
        autoProperties =
            mapOf(
                "\$platform" to PropertyValue.StringValue("android"),
                "\$screenWidth" to PropertyValue.IntValue(411),
                "\$screenScale" to PropertyValue.DoubleValue(2.625),
                "\$mobile" to PropertyValue.BoolValue(true),
            ),
        customProperties =
            mapOf(
                "productId" to PropertyValue.StringValue("sku-1"),
                "name" to PropertyValue.StringValue("héllo wörld 🌍 日本"),
                "quantity" to PropertyValue.IntValue(3),
                "negative" to PropertyValue.IntValue(-42),
                "min" to PropertyValue.IntValue(Long.MIN_VALUE),
                "max" to PropertyValue.IntValue(Long.MAX_VALUE),
                "price" to PropertyValue.DoubleValue(19.99),
                "negativeZero" to PropertyValue.DoubleValue(-0.0),
                "tiny" to PropertyValue.DoubleValue(Double.MIN_VALUE),
                "gift" to PropertyValue.BoolValue(false),
                "addedAt" to PropertyValue.TimestampValue(1_760_000_000_999L),
                "before1970" to PropertyValue.TimestampValue(-1L),
                "wholeSecond" to PropertyValue.TimestampValue(1_000L),
                "position" to PropertyValue.DurationValue(1, 500_000_000),
                "rewind" to PropertyValue.DurationValue(-1, -500_000_000),
                "nanoBack" to PropertyValue.DurationValue(0, -1),
                "minuteBack" to PropertyValue.DurationValue(-60, 0),
                "secondAndNano" to PropertyValue.DurationValue(1, 1),
                "longest" to PropertyValue.DurationValue(MAX_DURATION_SECONDS, 999_999_999),
                "longestBack" to PropertyValue.DurationValue(-MAX_DURATION_SECONDS, -999_999_999),
                "ü-key" to PropertyValue.StringValue("unicode key"),
                "Z-upper" to PropertyValue.StringValue("sorts before lowercase"),
            ),
    )

    private fun minimalEvent() = Event(
        eventId = "0192f3a4-1b2c-7d3e-8f40-000000000000",
        kind = "app_open",
        distinctId = "user-42",
        sessionId = "0192f3a4-0000-7000-8000-000000000003",
        occurTimeMillis = 0L,
        autoProperties = emptyMap(),
        customProperties = emptyMap(),
    )

    @Suppress("UNCHECKED_CAST")
    private fun DynamicMessage.repeated(name: String): List<DynamicMessage> =
        getField(descriptorForType.findFieldByName(name)) as List<DynamicMessage>
}
