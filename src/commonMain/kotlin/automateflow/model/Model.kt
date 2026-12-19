package automateflow.model

import automateflow.schema.Catalog
import automateflow.schema.Encoding
import automateflow.schema.FieldRole
import automateflow.schema.TypeInfo
import automateflow.schema.TypeKind

/**
 * A flow: the blocks of one Automate flowchart.
 *
 * The model is an object graph. Two fields holding the same instance are written once
 * and then as a back-reference, exactly as the app does, so classes here use identity
 * (they deliberately do not override equals/hashCode).
 */
class Flow(
    /** Format version of the file. Reading keeps it; writing uses it. */
    var version: Int = Catalog.CURRENT_VERSION,
    /** Next free block id (the app keeps it above every id in use). */
    var nextId: Long = 1,
    val statements: MutableList<Block> = mutableListOf(),
) {
    /** Flow title and description are not stored in the file; the app takes the title from the file name. */
    fun block(id: Long): Block? = statements.firstOrNull { it.id == id }

    /** Adds a block with a fresh id. */
    fun <T : Block> add(block: T): T {
        if (block.id <= 0L) block.id = nextId
        nextId = maxOf(nextId, block.id + 1)
        statements += block
        return block
    }

    /** Problems the app's importer would reject (duplicate ids, connections to blocks not in the flow). */
    fun validate(): List<String> {
        val problems = mutableListOf<String>()
        val ids = HashSet<Long>()
        for (b in statements) if (!ids.add(b.id)) problems += "Duplicate block id ${b.id}"
        val members = statements.toHashSet()
        for (b in statements) for ((name, target) in b.connections()) {
            if (target != null && target !in members) problems += "Block ${b.id} ${b.type.name}.$name points to a block not in the flow"
        }
        return problems
    }
}

/** Anything that can appear in the object stream. */
sealed interface Node

/** Something that can stand where the app expects an expression. */
sealed interface Expr : Node

/**
 * An object whose layout comes from the [Catalog]: a block, a function call or a runtime task.
 * Field values are: [Node] or null for OBJECT fields, `MutableList<Node?>` for arrays,
 * Int / Long / Short / Byte / Boolean / Float / Double / String? for primitives,
 * [ByteArray] or null for parcels, [ConversionType] or null, [PluginConfig] and [FloatMatrix].
 */
sealed class SchemaObject(val type: TypeInfo) : Node {
    /** Field values by name, in stream order. Fields absent from the file's version are missing. */
    val fields: MutableMap<String, Any?> = LinkedHashMap()

    operator fun get(name: String): Any? = fields[name]

    operator fun set(name: String, value: Any?) {
        requireNotNull(type.field(name)) { "${type.name} has no field $name (fields: ${type.fields.joinToString { it.name }})" }
        fields[name] = value
    }

    /** Fills every field present in [version] with its default value. */
    fun initDefaults(version: Int = Catalog.CURRENT_VERSION) {
        for (f in type.fieldsIn(version)) if (f.name !in fields) fields[f.name] = defaultValue(f.encoding)
    }

    override fun toString(): String = "${type.name}$fields"

    companion object {
        fun defaultValue(e: Encoding): Any? = when (e) {
            Encoding.OBJECT, Encoding.PARCEL, Encoding.CONVERSION_TYPE, Encoding.NULLABLE_STRING, Encoding.URI,
            Encoding.FLOAT_MATRIX -> null
            Encoding.OBJECT_ARRAY, Encoding.VARIADIC_ARGS -> mutableListOf<Node?>()
            Encoding.ZINT, Encoding.VARINT, Encoding.I32, Encoding.U16 -> 0
            Encoding.ZLONG, Encoding.I64 -> 0L
            Encoding.I16 -> 0.toShort()
            Encoding.U8, Encoding.I8 -> 0.toByte()
            Encoding.BOOL -> false
            Encoding.F32 -> 0f
            Encoding.F64 -> 0.0
            Encoding.STRING -> ""
            Encoding.PLUGIN_CONFIG, Encoding.PLUGIN_SETTING_CONFIG -> PluginConfig()
        }
    }
}

/** A flowchart block. Every block has an id and a grid position. */
class Block(type: TypeInfo) : SchemaObject(type) {
    init {
        require(type.kind == TypeKind.BLOCK || type.kind == TypeKind.TASK) { "$type is not a block" }
    }

    var id: Long
        get() = fields["id"] as Long? ?: 0L
        set(v) { fields["id"] = v }
    var x: Int
        get() = fields["x"] as Int? ?: 0
        set(v) { fields["x"] = v }
    var y: Int
        get() = fields["y"] as Int? ?: 0
        set(v) { fields["y"] = v }

    /** Outgoing connections (onComplete, onPositive, onNegative, ...) by field name. */
    fun connections(): Map<String, Block?> =
        type.fields.filter { it.role == FieldRole.CONNECTION && it.name in fields }
            .associate { it.name to fields[it.name] as Block? }

    override fun toString(): String = "${type.name}#$id"

    companion object {
        /** A new block of the named type with every current-version field set to its default. */
        fun create(typeName: String, id: Long = 0, x: Int = 0, y: Int = 0): Block =
            Block(Catalog.require(typeName)).also {
                it.initDefaults()
                it.id = id; it.x = x; it.y = y
            }
    }
}

/** A call of an expression function, e.g. `concat(a, b)`. Arguments are the type's fields in order. */
class FunctionCall(type: TypeInfo) : SchemaObject(type), Expr {
    init {
        require(type.kind == TypeKind.FUNCTION) { "$type is not a function" }
    }

    /** The arguments in field order (for variadic functions, the argument list). */
    val args: List<Node?>
        get() = if (type.fields.singleOrNull()?.encoding == Encoding.VARIADIC_ARGS) {
            @Suppress("UNCHECKED_CAST")
            (fields["args"] as List<Node?>?).orEmpty()
        } else {
            type.fields.filter { it.name in fields && it.encoding == Encoding.OBJECT }.map { fields[it.name] as Node? }
        }

    companion object {
        fun of(name: String, vararg args: Expr?): FunctionCall {
            val call = FunctionCall(Catalog.require(name))
            call.initDefaults()
            val f = call.type.fields
            if (f.singleOrNull()?.encoding == Encoding.VARIADIC_ARGS) {
                call.fields["args"] = args.toMutableList<Node?>()
            } else {
                val objs = f.filter { it.encoding == Encoding.OBJECT }
                require(args.size <= objs.size) { "$name takes at most ${objs.size} arguments" }
                args.forEachIndexed { i, a -> call.fields[objs[i].name] = a }
            }
            return call
        }
    }
}

// ------------------------------------------------------------------ expressions

enum class Radix(val typeId: Int) { DECIMAL(104), HEX(101), BINARY(100) }

/** A number literal. All numbers are doubles; [radix] only affects how the editor shows it. */
class NumberLiteral(var value: Double, var radix: Radix = Radix.DECIMAL) : Expr {
    constructor(value: Int) : this(value.toDouble())
    override fun toString(): String = "NumberLiteral($value)"
}

class StringLiteral(var value: String) : Expr {
    override fun toString(): String = "StringLiteral($value)"
}

class Variable(var name: String) : Expr {
    override fun toString(): String = "Variable($name)"
}

/**
 * A string with embedded expressions: `parts[0] {exprs[0]} parts[1] ... parts[n]`.
 * [flags] holds one bit per expression as stored by the app (meaning not yet known; kept as-is).
 */
class StringTemplate(
    val parts: MutableList<String>,
    val exprs: MutableList<Node?>,
    var flags: ByteArray = ByteArray((exprs.size) / 8 + 1) { 0 }.also { b -> for (i in exprs.indices) b[i / 8] = (b[i / 8].toInt() or (1 shl (i % 8))).toByte() },
) : Expr {
    init {
        require(parts.size == exprs.size + 1) { "A template needs one more part than expressions" }
    }
}

/** An arbitrary-precision integer literal: sign (-1, 0, 1) and big-endian 32-bit magnitude words. */
class BigIntLiteral(var sign: Int, var magnitude: IntArray, var radix: Radix = Radix.DECIMAL) : Expr

enum class BinaryOperator(val typeId: Int, val symbol: String) {
    ADD(110, "+"), AND(111, "&&"), BIT_AND(112, "&"), SHL(114, "<<"), SHR(115, ">>"), USHR(116, ">>>"),
    BIT_OR(117, "|"), BIT_XOR(118, "^"), CONCAT(119, "++"), DIV(121, "/"), EQ(122, "="), GE(123, ">="),
    GT(124, ">"), LE(127, "<="), LT(128, "<"), MOD(129, "%"), MUL(130, "*"), NE(135, "!="), OR(136, "||"),
    SUBSCRIPT(137, "[]"), SUB(138, "-"), INT_DIV(141, "//");

    companion object {
        private val byId = entries.associateBy { it.typeId }
        fun of(typeId: Int): BinaryOperator? = byId[typeId]
    }
}

enum class UnaryOperator(val typeId: Int, val symbol: String) {
    BIT_NOT(113, "~"), GROUP(125, "()"), LENGTH(126, "#"), NEG(131, "-"), NOT(134, "!"), PLUS(139, "+"),
    INCREMENT(140, "++");

    companion object {
        private val byId = entries.associateBy { it.typeId }
        fun of(typeId: Int): UnaryOperator? = byId[typeId]
    }
}

class BinaryExpr(var op: BinaryOperator, var left: Node?, var right: Node?) : Expr

class UnaryExpr(var op: UnaryOperator, var operand: Node?) : Expr

/** `cond ? ifTrue : ifFalse` */
class ConditionalExpr(var condition: Node?, var ifTrue: Node?, var ifFalse: Node?) : Expr

class ArrayLiteral(val items: MutableList<Node?> = mutableListOf()) : Expr

class DictionaryLiteral(val entries: MutableList<Entry> = mutableListOf()) : Expr {
    class Entry(var key: Node?, var value: Node?, var type: ConversionType? = null)
}

/** The built-in constants. Each is a single shared instance, as in the app. */
class Constant private constructor(val typeId: Int, val name: String) : Expr {
    override fun toString(): String = name

    companion object {
        val NULL = Constant(103, "null")
        val INFINITY = Constant(200, "Infinity")
        val NAN = Constant(201, "NaN")
        val NOW = Constant(202, "Now")
        val PI = Constant(203, "Pi")
        val all: List<Constant> = listOf(NULL, INFINITY, NAN, NOW, PI)
        fun of(typeId: Int): Constant? = all.firstOrNull { it.typeId == typeId }
    }
}

/** Type hints used by dictionary entries ("as Type"). Stored as the ordinal. */
enum class ConversionType {
    Boolean, BooleanArray, Byte, ByteArray, Char, CharArray, Double, DoubleArray, Float, FloatArray, Int, IntArray,
    IntList, Long, LongArray, Short, ShortArray, String, StringArray, StringList, CharSequence, CharSequenceArray,
    CharSequenceList, Bundle, BundleArray, BundleList, Uri, UriArray, UriList, ComponentName, ComponentNameArray,
    ComponentNameList, Intent, IntentArray, IntentList, Rect, Uuid,
}

// ------------------------------------------------------------------ values

/** Boxed Java primitives and strings (stream ids 1..25). */
enum class BoxedKind(val typeId: Int) { BOOLEAN(1), BYTE(4), CHAR(7), DOUBLE(10), FLOAT(13), INT(16), LONG(19), SHORT(22), STRING(25) }

class BoxedValue(val kind: BoxedKind, var value: Any) : Node {
    override fun toString(): String = "$kind($value)"

    companion object {
        fun int(v: Int) = BoxedValue(BoxedKind.INT, v)
    }
}

/** Primitive arrays (stream ids 3, 6, 9, 12, 15, 18, 21, 24); [values] hold the boxed elements. */
enum class PrimitiveArrayKind(val typeId: Int) {
    BOOLEAN(3), BYTE(6), CHAR(9), DOUBLE(12), FLOAT(15), INT(18), LONG(21), SHORT(24)
}

class PrimitiveArray(val kind: PrimitiveArrayKind, val values: MutableList<Any>) : Node

/** Java object arrays (Boolean[], String[], Object[], int[][], ...), by stream id. */
class ObjectArray(val typeId: Int, val items: MutableList<Node?> = mutableListOf()) : Node

class BigIntValue(var sign: Int, var magnitude: IntArray) : Node

/** An Automate array value. */
class ArrayValue(val items: MutableList<Node?> = mutableListOf()) : Node

/** An Automate dictionary value. */
class DictionaryValue(val entries: MutableList<Entry> = mutableListOf()) : Node {
    class Entry(var key: String, var value: Node?, var type: ConversionType? = null)
}

class ByteMatrix(var rows: Int, var cols: Int, var values: ByteArray) : Node

class FloatMatrix(var rows: Int, var cols: Int, var values: FloatArray) : Node

/**
 * Configuration of a Locale/Tasker plug-in block. [bundle] is the plug-in's Android Bundle
 * as a marshalled Parcel; it is kept as opaque bytes.
 */
class PluginConfig(
    var packageName: String? = null,
    var className: String? = null,
    var bundle: ByteArray? = null,
    var blurb: String? = null,
    val relevantKeys: MutableList<String?> = mutableListOf(),
    val outputs: MutableList<Output> = mutableListOf(),
    var flag: Boolean = false,
    /** PlugInSetting only. */
    var timeout: Int = 0,
    /** PlugInSetting only, from version 84. */
    var flag2: Boolean = false,
) {
    class Output(var name: String?, var label: String?, var variable: Node?)
}
