package sh.pug.genprotocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject

class ProtocolTest {
    @Test
    fun `reads the entries of table proto's option alone`() {
        val image =
            JSONObject().put(
                "file",
                JSONArray()
                    .put(file("public/protocol/v1/protocol.proto", entry("other.v1", 9)))
                    .put(file(TABLE, entry("sdk.events.v1", 1), entry("sdk.profiles.v1", 2))),
            )

        assertEquals(listOf("sdk.events.v1", "sdk.profiles.v1"), readTable(image).map { it.getString("name") })
    }

    @Test
    fun `refuses an image without the table option`() {
        val table = JSONObject().put("name", TABLE).put("options", JSONObject())
        val image = JSONObject().put("file", JSONArray().put(table))

        val error = assertFailsWith<ProtocolException> { readTable(image) }

        assertEquals("the image has no [public.protocol.v1.packages] option in $TABLE", error.message)
    }

    @Test
    fun `copies each named package's minor from the table, sorted by name`() {
        val table = listOf(entry("b.v1", 3), entry("d.v1", 4), entry("a.v1", 2), entry("e.v1", 5), entry("c.v1", 7))
        val protocol = protocolJson(requires = listOf("e.v1", "b.v1", "d.v1", "a.v1"), optional = listOf("c.v1"))
        // The input's own order isn't sorted, so the order below comes from resolveProtocol.
        assertNotEquals(listOf("a.v1", "b.v1", "d.v1", "e.v1"), protocol.getJSONObject("requires").keySet().toList())

        val resolved = resolveProtocol(table, protocol)

        assertEquals(Protocol(mapOf("a.v1" to 2, "b.v1" to 3, "d.v1" to 4, "e.v1" to 5), mapOf("c.v1" to 7)), resolved)
        assertEquals(listOf("a.v1", "b.v1", "d.v1", "e.v1"), resolved.requires.keys.toList())
    }

    @Test
    fun `writes optional as an empty object when protocol json leaves it out`() {
        val protocol = JSONObject().put("format", 1).put("requires", JSONObject().put("sdk.events.v1", 0))

        val resolved = resolveProtocol(listOf(entry("sdk.events.v1", 1)), protocol)

        assertEquals(emptyMap(), resolved.optional)
        assertTrue("\"optional\": {}\n}\n" in renderProtocolJson(resolved))
    }

    @Test
    fun `refuses a format other than 1`() {
        val protocol = protocolJson(requires = listOf("sdk.events.v1")).put("format", 2)

        val error = assertFailsWith<ProtocolException> { resolveProtocol(listOf(entry("sdk.events.v1", 1)), protocol) }

        assertEquals("protocol.json has format 2; this script reads format 1", error.message)
    }

    @Test
    fun `refuses a package the table doesn't list`() {
        val error =
            assertFailsWith<ProtocolException> {
                resolveProtocol(listOf(entry("sdk.events.v1", 1)), protocolJson(requires = listOf("sdk.devices.v1")))
            }

        assertEquals("sdk.devices.v1 is not in $TABLE", error.message)
    }

    @Test
    fun `refuses a removed package`() {
        val removed = entry("sdk.events.v1", 1).put("status", "PACKAGE_STATUS_REMOVED")

        val error =
            assertFailsWith<ProtocolException> {
                resolveProtocol(listOf(removed), protocolJson(optional = listOf("sdk.events.v1")))
            }

        assertEquals(
            "sdk.events.v1 is removed in $TABLE: stop using it, then drop it from protocol.json",
            error.message,
        )
    }

    @Test
    fun `refuses a package with no minor or minor 0`() {
        val noMinor = JSONObject().put("name", "sdk.events.v1").put("status", "PACKAGE_STATUS_SERVED")
        val minorZero = entry("sdk.events.v1", 0)
        val protocol = protocolJson(requires = listOf("sdk.events.v1"))

        val missing = assertFailsWith<ProtocolException> { resolveProtocol(listOf(noMinor), protocol) }
        val zero = assertFailsWith<ProtocolException> { resolveProtocol(listOf(minorZero), protocol) }

        assertEquals("sdk.events.v1 has no minor in $TABLE; every package starts at minor 1", missing.message)
        assertEquals("sdk.events.v1 has minor 0 in $TABLE; every package starts at minor 1", zero.message)
    }

    @Test
    fun `renders protocol json byte for byte as sdk-browser does`() {
        val shipped = Protocol(mapOf("sdk.events.v1" to 1, "sdk.profiles.v1" to 1), emptyMap())
        val withOptional = Protocol(mapOf("sdk.events.v1" to 1), mapOf("sdk.devices.v1" to 2))

        assertEquals(
            """
            {
              "format": 1,
              "requires": {
                "sdk.events.v1": 1,
                "sdk.profiles.v1": 1
              },
              "optional": {}
            }
            """.trimIndent() + "\n",
            renderProtocolJson(shipped),
        )
        assertEquals(
            """
            {
              "format": 1,
              "requires": {
                "sdk.events.v1": 1
              },
              "optional": {
                "sdk.devices.v1": 2
              }
            }
            """.trimIndent() + "\n",
            renderProtocolJson(withOptional),
        )
    }

    @Test
    fun `renders OPTIONAL only when protocol json names an optional package`() {
        val bare = renderRequires(Protocol(mapOf("sdk.events.v1" to 1), emptyMap()))
        val withOptional = renderRequires(Protocol(mapOf("sdk.events.v1" to 1), mapOf("sdk.devices.v1" to 2)))

        assertTrue("internal val REQUIRES: Map<String, Int> = mapOf(\"sdk.events.v1\" to 1)\n" in bare)
        assertFalse("OPTIONAL" in bare)
        assertTrue("internal val OPTIONAL: Map<String, Int> = mapOf(\"sdk.devices.v1\" to 2)\n" in withOptional)
    }

    private fun entry(name: String, minor: Int): JSONObject =
        JSONObject().put("name", name).put("minor", minor).put("status", "PACKAGE_STATUS_SERVED")

    private fun file(name: String, vararg entries: JSONObject): JSONObject = JSONObject()
        .put("name", name)
        .put("options", JSONObject().put("[public.protocol.v1.packages]", JSONArray(entries.toList())))

    private fun protocolJson(requires: List<String> = emptyList(), optional: List<String> = emptyList()): JSONObject =
        JSONObject()
            .put("format", 1)
            .put("requires", JSONObject().apply { requires.forEach { put(it, 0) } })
            .put("optional", JSONObject().apply { optional.forEach { put(it, 0) } })

    private companion object {
        const val TABLE = "public/protocol/v1/table.proto"
    }
}
