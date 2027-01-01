package sh.pug.android.internal.event

internal enum class FieldType { STRING, INT, DOUBLE, BOOLEAN, DURATION }

internal class FieldSchema(val name: String, val type: FieldType, val required: Boolean = false)

/** A well-known event: its [kind], its method on `Pug.track` (if it has one), and its properties in schema order. */
internal class EventSchema(val kind: String, method: String, vararg fields: FieldSchema, val passive: Boolean = false) {
    val fields: List<FieldSchema> = fields.asList()

    /** The method as calls name it in logs: `track.addToCart` for `Pug.track.addToCart()`. */
    val label: String = "track.$method"

    fun field(name: String): FieldSchema? = fields.firstOrNull { it.name == name }
}
