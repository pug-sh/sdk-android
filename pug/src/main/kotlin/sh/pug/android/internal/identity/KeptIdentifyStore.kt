package sh.pug.android.internal.identity

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import sh.pug.android.Storage
import sh.pug.android.internal.logging.SafeLogger
import sh.pug.android.internal.wire.JsonValue

/** An identify() the server could not take yet, as stored for a later launch. */
internal data class StoredIdentify(
    val externalId: String,
    val traits: Map<String, JsonValue>,
    // The anonymous id the call was made under: the history it links to the user.
    val anonymousId: String,
)

/**
 * Keeps the identify() calls held for the server under one key, so that neither destroy nor a killed
 * process loses them: `{"format":1,"calls":[...]}`, at most two calls, in the order they go out. A
 * value it can't read is removed.
 */
internal class KeptIdentifyStore(
    private val storage: Storage,
    private val key: String,
    private val logger: SafeLogger,
) {
    fun load(): List<StoredIdentify> {
        val raw = storage.getString(key) ?: return emptyList()
        val calls =
            try {
                decode(raw)
            } catch (e: JSONException) {
                null
            }
        if (calls == null) {
            storage.remove(key)
            logger.debug("A stored identify() could not be read; it was dropped")
            return emptyList()
        }
        return calls
    }

    fun save(calls: List<StoredIdentify>) {
        if (calls.isEmpty()) {
            storage.remove(key)
            return
        }
        val array = JSONArray()
        for (call in calls) {
            array.put(
                JSONObject()
                    .put("externalId", call.externalId)
                    .put("traits", encodeObject(call.traits))
                    .put("anonymousId", call.anonymousId),
            )
        }
        storage.putString(key, JSONObject().put("format", FORMAT).put("calls", array).toString())
    }

    // Null for a value outside the format.
    private fun decode(raw: String): List<StoredIdentify>? {
        val root = JSONObject(raw)
        if (root.opt("format") as? Int != FORMAT) return null
        val array = root.optJSONArray("calls") ?: return null
        if (array.length() > MAX_CALLS) return null
        val calls = ArrayList<StoredIdentify>(array.length())
        for (index in 0 until array.length()) {
            val call = array.optJSONObject(index) ?: return null
            val externalId = call.opt("externalId") as? String ?: return null
            val traits = call.optJSONObject("traits") ?: return null
            val anonymousId = call.opt("anonymousId") as? String ?: return null
            calls += StoredIdentify(externalId, decodeObject(traits), anonymousId)
        }
        return calls
    }

    private fun encodeObject(fields: Map<String, JsonValue>): JSONObject {
        val json = JSONObject()
        for ((name, value) in fields) json.put(name, encodeValue(value))
        return json
    }

    private fun encodeValue(value: JsonValue): Any = when (value) {
        JsonValue.Null -> JSONObject.NULL
        is JsonValue.BoolValue -> value.value
        is JsonValue.NumberValue -> value.value
        is JsonValue.StringValue -> value.value
        is JsonValue.ObjectValue -> encodeObject(value.fields)
        is JsonValue.ArrayValue -> JSONArray().also { array -> value.values.forEach { array.put(encodeValue(it)) } }
    }

    private fun decodeObject(json: JSONObject): Map<String, JsonValue> {
        val fields = LinkedHashMap<String, JsonValue>()
        for (name in json.keys()) fields[name] = decodeValue(json.get(name))
        return fields
    }

    private fun decodeValue(value: Any?): JsonValue = when (value) {
        null, JSONObject.NULL -> JsonValue.Null
        is Boolean -> JsonValue.BoolValue(value)
        is Number -> JsonValue.NumberValue(value.toDouble())
        is String -> JsonValue.StringValue(value)
        is JSONObject -> JsonValue.ObjectValue(decodeObject(value))
        is JSONArray -> JsonValue.ArrayValue(List(value.length()) { decodeValue(value.get(it)) })
        else -> throw JSONException("A stored trait is a ${value.javaClass.simpleName}")
    }

    private companion object {
        const val FORMAT = 1
        const val MAX_CALLS = 2
    }
}
