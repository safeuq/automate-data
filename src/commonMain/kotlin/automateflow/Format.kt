package automateflow

import automateflow.model.*
import automateflow.schema.Encoding
import automateflow.schema.FieldRole
import kotlinx.serialization.json.*

/** Renders expressions in Automate's expression syntax, e.g. `concat("a", x) ++ "{y}"`. */
object ExprFormat {
    fun format(n: Node?): String = when (n) {
        null -> "null"
        is NumberLiteral -> number(n)
        is StringLiteral -> quote(n.value)
        is Variable -> n.name
        is StringTemplate -> buildString {
            append('"')
            n.parts.forEachIndexed { k, p ->
                append(escape(p))
                if (k < n.exprs.size) append('{').append(format(n.exprs[k])).append('}')
            }
            append('"')
        }
        is BigIntLiteral -> "bigint(${n.sign}:${n.magnitude.joinToString(",")})"
        is BinaryExpr -> if (n.op == BinaryOperator.SUBSCRIPT) "${format(n.left)}[${format(n.right)}]"
        else "${format(n.left)} ${n.op.symbol} ${format(n.right)}"
        is UnaryExpr -> if (n.op == UnaryOperator.GROUP) "(${format(n.operand)})" else "${n.op.symbol}${format(n.operand)}"
        is ConditionalExpr -> "${format(n.condition)} ? ${format(n.ifTrue)} : ${format(n.ifFalse)}"
        is ArrayLiteral -> n.items.joinToString(", ", "[", "]") { format(it) }
        is DictionaryLiteral -> n.entries.joinToString(", ", "{", "}") { e ->
            "${format(e.key)}: ${format(e.value)}" + (e.type?.let { " as $it" } ?: "")
        }
        is Constant -> n.name
        is FunctionCall -> {
            val args = n.args.toMutableList()
            while (args.isNotEmpty() && args.last() == null) args.removeAt(args.size - 1)
            args.joinToString(", ", "${n.type.name}(", ")") { format(it) }
        }
        is Block -> "@block(${n.id})"
        is BoxedValue -> n.value.toString()
        else -> n.toString()
    }

    private fun number(n: NumberLiteral): String {
        val v = n.value
        val isInt = v == kotlin.math.floor(v) && kotlin.math.abs(v) < 9.007199254740992E15
        return when {
            n.radix == Radix.HEX && isInt -> "0x" + v.toLong().toString(16)
            n.radix == Radix.BINARY && isInt -> "0b" + v.toLong().toString(2)
            isInt -> v.toLong().toString()
            else -> v.toString()
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("{", "\\{")
        .replace("\n", "\\n").replace("\t", "\\t")

    private fun quote(s: String) = "\"" + escape(s) + "\""
}

/** A readable JSON view of a flow (one-way; use [Flo.write] for the file format). */
object FloJson {
    fun toJson(flow: Flow): JsonObject = buildJsonObject {
        put("version", flow.version)
        put("nextId", flow.nextId)
        putJsonArray("blocks") {
            for (b in flow.statements) add(block(b))
        }
    }

    fun block(b: Block): JsonObject = buildJsonObject {
        put("type", b.type.name)
        put("id", b.id)
        put("x", b.x)
        put("y", b.y)
        for (f in b.type.fields) {
            if (f.name in setOf("id", "x", "y") || f.name !in b.fields) continue
            val v = b.fields[f.name] ?: continue
            put(f.name, value(v, f.role, f.encoding))
        }
    }

    private fun value(v: Any?, role: FieldRole, enc: Encoding): JsonElement = when {
        v == null -> JsonNull
        v is Block -> JsonPrimitive(v.id)
        v is Variable && role == FieldRole.VARIABLE -> JsonPrimitive(v.name)
        v is BoxedValue -> scalar(v.value)
        v is Node -> JsonPrimitive(ExprFormat.format(v))
        v is List<*> -> JsonArray(v.map { value(it, role, enc) })
        v is ByteArray -> JsonPrimitive(v.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
        v is PluginConfig -> buildJsonObject {
            put("package", v.packageName); put("class", v.className); put("blurb", v.blurb)
            put("bundleBytes", v.bundle?.size ?: 0)
            putJsonArray("outputs") { v.outputs.forEach { o -> add("${o.name}=${(o.variable as? Variable)?.name}") } }
        }
        else -> scalar(v)
    }

    private fun scalar(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }
}
