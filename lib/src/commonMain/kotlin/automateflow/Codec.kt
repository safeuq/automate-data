package automateflow

import automateflow.io.FloFormatException
import automateflow.io.FloInput
import automateflow.io.FloOutput
import automateflow.model.*
import automateflow.schema.Catalog
import automateflow.schema.Encoding
import automateflow.schema.TypeInfo
import automateflow.schema.TypeKind

/** Reads and writes Automate flow files (.flo). */
object Flo {
    /** "LAFl" */
    const val MAGIC: Int = 0x4C41466C

    /** The format version Automate 1.54.0 writes; the app refuses files newer than this. */
    const val CURRENT_VERSION: Int = Catalog.CURRENT_VERSION

    /** Parses a .flo file. Every format version up to [CURRENT_VERSION] is accepted. */
    fun read(bytes: ByteArray): Flow = FloReader(FloInput(bytes)).readFlow()

    /**
     * Encodes [flow] in [version] (by default the flow's own version, which makes read/write
     * byte-exact). Writing another version only adds or drops fields: it does not apply the
     * app's semantic migrations for older versions.
     */
    fun write(flow: Flow, version: Int = flow.version): ByteArray {
        require(version in 1..CURRENT_VERSION) { "Version must be 1..$CURRENT_VERSION" }
        return FloWriter(FloOutput(version)).writeFlow(flow)
    }
}

private val OBJECT_ARRAY_IDS = setOf(2, 5, 8, 11, 14, 17, 20, 23, 26, 27, 30, 31, 32, 33, 34, 35, 36, 37, 41)

internal class FloReader(private val i: FloInput) {
    private val table = ArrayList<Any>()

    fun readFlow(): Flow {
        val magic = i.i32()
        if (magic != Flo.MAGIC) throw FloFormatException("Not an Automate flow: bad magic 0x${magic.toUInt().toString(16)}")
        val version = i.u16()
        if (version > Flo.CURRENT_VERSION) throw FloFormatException("Format version $version is newer than ${Flo.CURRENT_VERSION}")
        i.version = version
        i.longUtf = version >= 35
        val nextId = i.zlong()
        val n = i.count(1)
        val flow = Flow(version, nextId)
        repeat(n) {
            val at = i.pos
            val o = readObject()
            flow.statements += o as? Block ?: throw FloFormatException("Top-level entry at byte $at is not a block: $o")
        }
        if (!i.atEnd) throw FloFormatException("${i.remaining} unexpected bytes after the last block")
        return flow
    }

    private fun <T : Any> reg(o: T): T {
        table += o
        return o
    }

    fun readObject(): Node? {
        val tag = i.zint()
        if (tag == 0) return null
        if (tag < 0) {
            val k = -tag
            if (k > table.size) throw FloFormatException("Illegal back-reference $k at byte ${i.pos}")
            return table[k - 1] as Node
        }
        val at = i.pos
        try {
            return body(tag)
        } catch (e: FloFormatException) {
            if (e.message?.contains(" in type ") == true) throw e
            throw FloFormatException("${e.message} in type $tag (${Catalog[tag]?.name ?: "builtin"}) at byte $at", e)
        }
    }

    private fun body(t: Int): Node {
        Constant.of(t)?.let { return reg(it) }
        if (t < 100) return value(t)
        when (t) {
            100, 101, 104 -> return reg(NumberLiteral(0.0, Radix.entries.first { it.typeId == t })).also { it.value = i.f64() }
            102 -> return reg(Variable("")).also { it.name = i.utf() }
            106 -> return reg(StringLiteral("")).also { it.value = i.utf() }
            107, 108, 109 -> {
                val o = reg(BigIntLiteral(0, IntArray(0), when (t) { 108 -> Radix.BINARY; 109 -> Radix.HEX; else -> Radix.DECIMAL }))
                readBigInt { s, m -> o.sign = s; o.magnitude = m }
                return o
            }
            105 -> {
                val parts = mutableListOf<String>()
                val exprs = mutableListOf<Node?>()
                val o = reg(StringTemplate(mutableListOf(""), mutableListOf(), ByteArray(1)))
                val n = i.count(1)
                if (n < 1) throw FloFormatException("String template with no parts")
                repeat(n) { parts += i.utf() }
                repeat(n - 1) { exprs += readObject() }
                o.parts.clear(); o.parts += parts
                o.exprs += exprs
                o.flags = i.bytes((n - 1) / 8 + 1)
                return o
            }
            120 -> {
                val o = reg(ConditionalExpr(null, null, null))
                o.condition = readObject(); o.ifTrue = readObject(); o.ifFalse = readObject()
                return o
            }
            132 -> {
                val o = reg(ArrayLiteral())
                repeat(i.count(1)) { o.items += readObject() }
                return o
            }
            133 -> {
                val o = reg(DictionaryLiteral())
                repeat(i.count(3)) { o.entries += DictionaryLiteral.Entry(readObject(), readObject(), readConversion()) }
                return o
            }
        }
        BinaryOperator.of(t)?.let { op ->
            val o = reg(BinaryExpr(op, null, null))
            o.left = readObject(); o.right = readObject()
            return o
        }
        UnaryOperator.of(t)?.let { op ->
            val o = reg(UnaryExpr(op, null))
            o.operand = readObject()
            return o
        }
        val type = Catalog[t] ?: throw FloFormatException("Unknown type id $t")
        val o: SchemaObject = if (type.kind == TypeKind.FUNCTION) FunctionCall(type) else Block(type)
        reg(o)
        for (f in type.fields) {
            if (!f.presentIn(i.version)) continue
            o.fields[f.name] = readField(f.encoding)
        }
        return o
    }

    private fun value(t: Int): Node {
        if (t in OBJECT_ARRAY_IDS) {
            val o = reg(ObjectArray(t))
            repeat(i.count(1)) { o.items += readObject() }
            return o
        }
        return when (t) {
            28 -> reg(ArrayValue()).also { o -> repeat(i.count(1)) { o.items += readObject() } }
            29 -> reg(DictionaryValue()).also { o ->
                repeat(i.count(3)) { o.entries += DictionaryValue.Entry(i.utf(), readObject(), readConversion()) }
            }
            38 -> {
                val o = reg(ByteMatrix(0, 0, ByteArray(0)))
                o.rows = i.varint()
                if (o.rows <= 0) throw FloFormatException("Invalid matrix dimensions ${o.rows}")
                o.cols = i.varint()
                if (o.cols != 0) o.values = i.bytes(o.rows * o.cols)
                o
            }
            39 -> reg(readFloatMatrix())
            40 -> { var v: BigIntValue? = null; readBigInt { s, m -> v = BigIntValue(s, m) }; reg(v!!) }
            else -> {
                // boxed primitives and primitive arrays: registered after their body, like the app
                val v: Node = when (t) {
                    1 -> BoxedValue(BoxedKind.BOOLEAN, i.bool())
                    4 -> BoxedValue(BoxedKind.BYTE, i.u8().toByte())
                    7 -> BoxedValue(BoxedKind.CHAR, i.i16().toInt().toChar())
                    10 -> BoxedValue(BoxedKind.DOUBLE, i.f64())
                    13 -> BoxedValue(BoxedKind.FLOAT, i.f32())
                    16 -> BoxedValue(BoxedKind.INT, i.zint())
                    19 -> BoxedValue(BoxedKind.LONG, i.zlong())
                    22 -> BoxedValue(BoxedKind.SHORT, i.i16())
                    25 -> BoxedValue(BoxedKind.STRING, i.utf())
                    3 -> primArray(PrimitiveArrayKind.BOOLEAN) { i.bool() }
                    6 -> primArray(PrimitiveArrayKind.BYTE) { i.u8().toByte() }
                    9 -> primArray(PrimitiveArrayKind.CHAR) { i.i16().toInt().toChar() }
                    12 -> primArray(PrimitiveArrayKind.DOUBLE) { i.f64() }
                    15 -> primArray(PrimitiveArrayKind.FLOAT) { i.f32() }
                    18 -> primArray(PrimitiveArrayKind.INT) { i.zint() }
                    21 -> primArray(PrimitiveArrayKind.LONG) { i.zlong() }
                    24 -> primArray(PrimitiveArrayKind.SHORT) { i.i16() }
                    else -> throw FloFormatException("Unknown value type id $t")
                }
                reg(v)
            }
        }
    }

    private inline fun primArray(kind: PrimitiveArrayKind, read: () -> Any): PrimitiveArray {
        val n = i.count()
        val l = ArrayList<Any>(minOf(n, 1024))
        repeat(n) { l += read() }
        return PrimitiveArray(kind, l)
    }

    private inline fun readBigInt(set: (Int, IntArray) -> Unit) {
        val k = i.zint()
        if (k == Int.MIN_VALUE || kotlin.math.abs(k).toLong() * 4 > i.remaining) throw FloFormatException("Invalid big integer length $k")
        set(k.compareTo(0), IntArray(kotlin.math.abs(k)) { i.i32() })
    }

    private fun readFloatMatrix(): FloatMatrix {
        val rows = i.varint()
        if (rows <= 0) throw FloFormatException("Invalid matrix dimensions $rows")
        val cols = i.varint()
        if (rows.toLong() * cols * 4 > i.remaining) throw FloFormatException("Matrix ${rows}x$cols too large")
        return FloatMatrix(rows, cols, FloatArray(rows * cols) { i.f32() })
    }

    private fun readConversion(): ConversionType? {
        val k = i.zint()
        return ConversionType.entries.getOrNull(k)
    }

    private fun readField(e: Encoding): Any? = when (e) {
        Encoding.OBJECT -> readObject()
        Encoding.OBJECT_ARRAY -> MutableList(i.count(1)) { readObject() }
        Encoding.VARIADIC_ARGS -> if (i.version >= 47) MutableList(i.count(1)) { readObject() } else mutableListOf(readObject(), readObject())
        Encoding.ZINT -> i.zint()
        Encoding.ZLONG -> i.zlong()
        Encoding.VARINT -> i.varint()
        Encoding.STRING -> i.utf()
        Encoding.NULLABLE_STRING, Encoding.URI -> i.utf().ifEmpty { null }
        Encoding.I32 -> i.i32()
        Encoding.I64 -> i.i64()
        Encoding.I16 -> i.i16()
        Encoding.U16 -> i.u16()
        Encoding.BOOL -> i.bool()
        Encoding.F32 -> i.f32()
        Encoding.F64 -> i.f64()
        Encoding.U8, Encoding.I8 -> i.u8().toByte()
        Encoding.PARCEL -> i.count().let { n -> if (n == 0) null else i.bytes(n) }
        Encoding.CONVERSION_TYPE -> readConversion()
        Encoding.FLOAT_MATRIX -> readFloatMatrix()
        Encoding.PLUGIN_CONFIG, Encoding.PLUGIN_SETTING_CONFIG -> {
            val p = PluginConfig()
            p.packageName = i.utf().ifEmpty { null }
            p.className = i.utf().ifEmpty { null }
            p.bundle = i.count().let { n -> if (n == 0) null else i.bytes(n) }
            p.blurb = i.utf().ifEmpty { null }
            repeat(i.count(1)) { p.relevantKeys += i.utf().ifEmpty { null } }
            repeat(i.count(3)) {
                p.outputs += PluginConfig.Output(i.utf().ifEmpty { null }, i.utf().ifEmpty { null }, readObject())
            }
            p.flag = i.bool()
            if (e == Encoding.PLUGIN_SETTING_CONFIG) {
                p.timeout = i.zint()
                if (i.version >= 84) p.flag2 = i.bool()
            }
            p
        }
    }
}

internal class FloWriter(private val o: FloOutput) {
    /** Identity map: model classes do not override equals/hashCode. Boxed values get their own wrapper. */
    private val written = HashMap<Any, Int>()

    fun writeFlow(flow: Flow): ByteArray {
        o.i32(Flo.MAGIC)
        o.u16(o.version)
        o.zlong(flow.nextId)
        o.varint(flow.statements.size)
        for (b in flow.statements) writeObject(b)
        return o.toByteArray()
    }

    fun writeObject(n: Node?) {
        if (n == null) {
            o.zint(0); return
        }
        written[n]?.let { o.zint(-it); return }
        written[n] = written.size + 1
        o.zint(typeId(n))
        body(n)
    }

    private fun typeId(n: Node): Int = when (n) {
        is SchemaObject -> n.type.id
        is NumberLiteral -> n.radix.typeId
        is StringLiteral -> 106
        is Variable -> 102
        is StringTemplate -> 105
        is BigIntLiteral -> when (n.radix) { Radix.BINARY -> 108; Radix.HEX -> 109; Radix.DECIMAL -> 107 }
        is BinaryExpr -> n.op.typeId
        is UnaryExpr -> n.op.typeId
        is ConditionalExpr -> 120
        is ArrayLiteral -> 132
        is DictionaryLiteral -> 133
        is Constant -> n.typeId
        is BoxedValue -> n.kind.typeId
        is PrimitiveArray -> n.kind.typeId
        is ObjectArray -> n.typeId
        is BigIntValue -> 40
        is ArrayValue -> 28
        is DictionaryValue -> 29
        is ByteMatrix -> 38
        is FloatMatrix -> 39
    }

    private fun body(n: Node) {
        when (n) {
            is SchemaObject -> {
                for (f in n.type.fields) {
                    if (!f.presentIn(o.version)) continue
                    val v = if (f.name in n.fields) n.fields[f.name] else SchemaObject.defaultValue(f.encoding)
                    try {
                        writeField(f.encoding, v)
                    } catch (e: ClassCastException) {
                        throw FloFormatException("${n.type.name}.${f.name}: value $v does not fit ${f.encoding}", e)
                    }
                }
            }
            is NumberLiteral -> o.f64(n.value)
            is StringLiteral -> o.utf(n.value)
            is Variable -> o.utf(n.name)
            is StringTemplate -> {
                if (n.parts.size != n.exprs.size + 1) throw FloFormatException("String template needs parts = exprs + 1")
                o.varint(n.parts.size)
                n.parts.forEach { o.utf(it) }
                n.exprs.forEach { writeObject(it) }
                val need = (n.exprs.size) / 8 + 1
                o.bytes(n.flags.copyOf(need))
            }
            is BigIntLiteral -> writeBigInt(n.sign, n.magnitude)
            is BinaryExpr -> { writeObject(n.left); writeObject(n.right) }
            is UnaryExpr -> writeObject(n.operand)
            is ConditionalExpr -> { writeObject(n.condition); writeObject(n.ifTrue); writeObject(n.ifFalse) }
            is ArrayLiteral -> { o.varint(n.items.size); n.items.forEach { writeObject(it) } }
            is DictionaryLiteral -> {
                o.varint(n.entries.size)
                n.entries.forEach { writeObject(it.key); writeObject(it.value); writeConversion(it.type) }
            }
            is Constant -> {}
            is BoxedValue -> when (n.kind) {
                BoxedKind.BOOLEAN -> o.bool(n.value as Boolean)
                BoxedKind.BYTE -> o.u8((n.value as Byte).toInt())
                BoxedKind.CHAR -> o.i16((n.value as Char).code.toShort())
                BoxedKind.DOUBLE -> o.f64(n.value as Double)
                BoxedKind.FLOAT -> o.f32(n.value as Float)
                BoxedKind.INT -> o.zint(n.value as Int)
                BoxedKind.LONG -> o.zlong(n.value as Long)
                BoxedKind.SHORT -> o.i16(n.value as Short)
                BoxedKind.STRING -> o.utf(n.value as String)
            }
            is PrimitiveArray -> {
                o.varint(n.values.size)
                for (v in n.values) when (n.kind) {
                    PrimitiveArrayKind.BOOLEAN -> o.bool(v as Boolean)
                    PrimitiveArrayKind.BYTE -> o.u8((v as Byte).toInt())
                    PrimitiveArrayKind.CHAR -> o.i16((v as Char).code.toShort())
                    PrimitiveArrayKind.DOUBLE -> o.f64(v as Double)
                    PrimitiveArrayKind.FLOAT -> o.f32(v as Float)
                    PrimitiveArrayKind.INT -> o.zint(v as Int)
                    PrimitiveArrayKind.LONG -> o.zlong(v as Long)
                    PrimitiveArrayKind.SHORT -> o.i16(v as Short)
                }
            }
            is ObjectArray -> { o.varint(n.items.size); n.items.forEach { writeObject(it) } }
            is BigIntValue -> writeBigInt(n.sign, n.magnitude)
            is ArrayValue -> { o.varint(n.items.size); n.items.forEach { writeObject(it) } }
            is DictionaryValue -> {
                o.varint(n.entries.size)
                n.entries.forEach { o.utf(it.key); writeObject(it.value); writeConversion(it.type) }
            }
            is ByteMatrix -> {
                o.varint(n.rows); o.varint(n.cols)
                if (n.cols != 0) o.bytes(n.values)
            }
            is FloatMatrix -> writeFloatMatrix(n)
        }
    }

    private fun writeBigInt(sign: Int, magnitude: IntArray) {
        if (sign == 0 || magnitude.isEmpty()) {
            o.zint(0); return
        }
        o.zint(sign * magnitude.size)
        magnitude.forEach { o.i32(it) }
    }

    private fun writeFloatMatrix(m: FloatMatrix) {
        if (m.values.size != m.rows * m.cols) throw FloFormatException("Matrix size does not match ${m.rows}x${m.cols}")
        o.varint(m.rows); o.varint(m.cols)
        m.values.forEach { o.f32(it) }
    }

    private fun writeConversion(c: ConversionType?) = o.zint(c?.ordinal ?: -1)

    @Suppress("UNCHECKED_CAST")
    private fun writeField(e: Encoding, v: Any?) {
        when (e) {
            Encoding.OBJECT -> writeObject(v as Node?)
            Encoding.OBJECT_ARRAY -> {
                val l = (v as List<Node?>?).orEmpty()
                o.varint(l.size); l.forEach { writeObject(it) }
            }
            Encoding.VARIADIC_ARGS -> {
                val l = (v as List<Node?>?).orEmpty()
                if (o.version >= 47) {
                    o.varint(l.size); l.forEach { writeObject(it) }
                } else {
                    if (l.size != 2) throw FloFormatException("Before version 47 variadic functions take exactly 2 arguments")
                    l.forEach { writeObject(it) }
                }
            }
            Encoding.ZINT -> o.zint(v as Int)
            Encoding.ZLONG -> o.zlong(v as Long)
            Encoding.VARINT -> o.varint(v as Int)
            Encoding.STRING -> o.utf(v as String)
            Encoding.NULLABLE_STRING, Encoding.URI -> o.utf((v as String?) ?: "")
            Encoding.I32 -> o.i32(v as Int)
            Encoding.I64 -> o.i64(v as Long)
            Encoding.I16 -> o.i16(v as Short)
            Encoding.U16 -> o.u16(v as Int)
            Encoding.BOOL -> o.bool(v as Boolean)
            Encoding.F32 -> o.f32(v as Float)
            Encoding.F64 -> o.f64(v as Double)
            Encoding.U8, Encoding.I8 -> o.u8((v as Byte).toInt())
            Encoding.PARCEL -> {
                val b = v as ByteArray?
                o.varint(b?.size ?: 0); if (b != null) o.bytes(b)
            }
            Encoding.CONVERSION_TYPE -> writeConversion(v as ConversionType?)
            Encoding.FLOAT_MATRIX -> writeFloatMatrix(v as FloatMatrix)
            Encoding.PLUGIN_CONFIG, Encoding.PLUGIN_SETTING_CONFIG -> {
                val p = v as PluginConfig
                o.utf(p.packageName ?: ""); o.utf(p.className ?: "")
                o.varint(p.bundle?.size ?: 0); p.bundle?.let { o.bytes(it) }
                o.utf(p.blurb ?: "")
                o.varint(p.relevantKeys.size); p.relevantKeys.forEach { o.utf(it ?: "") }
                o.varint(p.outputs.size)
                p.outputs.forEach { o.utf(it.name ?: ""); o.utf(it.label ?: ""); writeObject(it.variable) }
                o.bool(p.flag)
                if (e == Encoding.PLUGIN_SETTING_CONFIG) {
                    o.zint(p.timeout)
                    if (o.version >= 84) o.bool(p.flag2)
                }
            }
        }
    }
}
