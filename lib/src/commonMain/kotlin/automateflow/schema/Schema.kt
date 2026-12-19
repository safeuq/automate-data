package automateflow.schema

/** How a field is laid out in the byte stream. */
enum class Encoding {
    /** Any object of the stream: a tag, then the object's body (or null / a back-reference). */
    OBJECT,

    /** varint count, then that many objects. */
    OBJECT_ARRAY,

    /** varint count, then that many objects (from version 47; exactly two objects before). */
    VARIADIC_ARGS,
    ZINT, ZLONG, VARINT,
    STRING,

    /** A string where the empty string means null. */
    NULLABLE_STRING,

    /** A nullable string holding a URI. */
    URI,
    I32, I64, I16, U16, BOOL, F32, F64, U8, I8,

    /** An Android Parcel blob: varint length + bytes, kept opaque. */
    PARCEL,
    CONVERSION_TYPE,
    PLUGIN_CONFIG,
    PLUGIN_SETTING_CONFIG,
    FLOAT_MATRIX,
}

/** What an [Encoding.OBJECT] field holds, from the field's declared Java type. */
enum class FieldRole {
    /** The next block (onComplete, onPositive, ...). Holds a Block or null. */
    CONNECTION,

    /** An expression (literal, variable, operator, function call). */
    EXPRESSION,

    /** A variable to store a result in. Holds a Variable or null. */
    VARIABLE,

    /** A boxed integer (continuity). */
    INTEGER,
    OTHER,
}

enum class TypeKind {
    /** A flowchart block (statement). */
    BLOCK,

    /** An expression function such as `concat(...)`. */
    FUNCTION,

    /** A runtime object of the app that is registered in the stream but not expected in flows. */
    TASK,
}

/** One field of a type, present in files with `minVersion <= version < maxVersion`. */
class FieldSpec(
    val name: String,
    val encoding: Encoding,
    val minVersion: Int = 0,
    val maxVersion: Int = Int.MAX_VALUE,
    val role: FieldRole = FieldRole.OTHER,
) {
    fun presentIn(version: Int): Boolean = version >= minVersion && version < maxVersion

    override fun toString(): String = "$name:$encoding" +
        (if (minVersion > 0) " v>=$minVersion" else "") +
        (if (maxVersion != Int.MAX_VALUE) " v<$maxVersion" else "")
}

/** A type described by the schema: its stream id, name, and ordered fields. */
class TypeInfo(
    val id: Int,
    val name: String,
    val kind: TypeKind,
    /** The app's Java class, for reference. */
    val javaClass: String,
    val fields: List<FieldSpec>,
    val inFlows: Boolean = true,
) {
    private val byName = fields.associateBy { it.name }

    fun field(name: String): FieldSpec? = byName[name]

    fun fieldsIn(version: Int): List<FieldSpec> = fields.filter { it.presentIn(version) }

    override fun toString(): String = "$name($id)"
}

/** Every block and function type of Automate 1.54.0, keyed by stream id and by name. */
object Catalog {
    const val CURRENT_VERSION: Int = GeneratedCatalog.CURRENT_VERSION

    val types: List<TypeInfo> = GeneratedCatalog.all
    private val byId: Map<Int, TypeInfo> = types.associateBy { it.id }
    private val byName: Map<String, TypeInfo> = types.associateBy { it.name }

    val blocks: List<TypeInfo> get() = types.filter { it.kind == TypeKind.BLOCK }
    val functions: List<TypeInfo> get() = types.filter { it.kind == TypeKind.FUNCTION }

    operator fun get(id: Int): TypeInfo? = byId[id]

    /** A block by class name (e.g. "ToastShow") or a function by its expression name (e.g. "concat"). */
    operator fun get(name: String): TypeInfo? = byName[name]

    fun require(name: String): TypeInfo = byName[name] ?: throw IllegalArgumentException("Unknown type: $name")
}
