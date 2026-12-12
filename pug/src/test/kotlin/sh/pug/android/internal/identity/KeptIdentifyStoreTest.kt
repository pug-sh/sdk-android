package sh.pug.android.internal.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.json.JSONObject
import sh.pug.android.MemoryStorage
import sh.pug.android.internal.RecordingLogger
import sh.pug.android.internal.storage.StorageKeys
import sh.pug.android.internal.wire.JsonValue

class KeptIdentifyStoreTest {
    private val storage = MemoryStorage()
    private val key = StorageKeys("proj_1").keptIdentify
    private val logger = RecordingLogger()
    private val store = KeptIdentifyStore(storage, key, logger.safe())

    @Test
    fun `kept calls round trip through storage`() {
        val traits =
            mapOf(
                "none" to JsonValue.Null,
                "admin" to JsonValue.BoolValue(true),
                "ratio" to JsonValue.NumberValue(1.5),
                "big" to JsonValue.NumberValue(9.007199254740993E15),
                "city" to JsonValue.StringValue("Montr${Char(0xE9)}al"),
                "company" to
                    JsonValue.ObjectValue(
                        mapOf("name" to JsonValue.StringValue("Acme"), "size" to JsonValue.NumberValue(40.0)),
                    ),
                "tags" to
                    JsonValue.ArrayValue(
                        listOf(JsonValue.StringValue("a"), JsonValue.NumberValue(2.0), JsonValue.Null),
                    ),
            )
        val calls = listOf(StoredIdentify("user-1", traits, "anon-1"), StoredIdentify("user-2", emptyMap(), "anon-1"))

        store.save(calls)

        assertEquals(calls, KeptIdentifyStore(storage, key, logger.safe()).load())
        assertEquals(1, JSONObject(storage.getString(key)!!).getInt("format"))
    }

    @Test
    fun `no kept call removes the key`() {
        store.save(listOf(StoredIdentify("user-1", emptyMap(), "anon-1")))

        store.save(emptyList())

        assertNull(storage.getString(key))
    }

    @Test
    fun `a stored value outside the format is unreadable`() {
        val call = """{"externalId":"user-1","traits":{},"anonymousId":"anon-1"}"""
        val values =
            listOf(
                "not json",
                """{"format":2,"calls":[]}""",
                """{"format":1}""",
                """{"format":1,"calls":["x"]}""",
                """{"format":1,"calls":[$call,$call,$call]}""",
                """{"format":1,"calls":[{"externalId":"user-1","traits":{}}]}""",
                """{"format":1,"calls":[{"externalId":"user-1","traits":"x","anonymousId":"anon-1"}]}""",
            )
        for (value in values) {
            storage.putString(key, value)

            assertEquals(emptyList(), store.load(), value)
            assertNull(storage.getString(key), value)
        }
        assertEquals(List(values.size) { "A stored identify() could not be read; it was dropped" }, logger.debugs)
    }
}
