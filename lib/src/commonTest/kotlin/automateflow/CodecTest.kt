package automateflow

import automateflow.io.FloFormatException
import automateflow.io.FloInput
import automateflow.io.FloOutput
import automateflow.io.ModifiedUtf8
import automateflow.model.*
import automateflow.schema.Catalog
import automateflow.schema.TypeKind
import kotlin.test.*

class CodecTest {
    @Test
    fun varintsAndZigzagRoundTrip() {
        val ints = listOf(0, 1, -1, 63, -64, 64, 127, 128, 300, Int.MAX_VALUE, Int.MIN_VALUE)
        val longs = listOf(0L, 1L, -1L, 1L shl 40, Long.MAX_VALUE, Long.MIN_VALUE)
        val out = FloOutput(115)
        ints.forEach { out.zint(it) }
        longs.forEach { out.zlong(it) }
        out.varint(-1)
        val inp = FloInput(out.toByteArray())
        assertEquals(ints, ints.map { inp.zint() })
        assertEquals(longs, longs.map { inp.zlong() })
        assertEquals(-1, inp.varint())
        assertTrue(inp.atEnd)
    }

    @Test
    fun zigzagMatchesJava() {
        val out = FloOutput(115)
        out.zint(-1); out.zint(1); out.zint(1072)
        assertContentEquals(byteArrayOf(1, 2, 0xE0.toByte(), 0x10), out.toByteArray())
    }

    @Test
    fun modifiedUtf8() {
        val s = "a\u0000é€\uD83D\uDE00"
        val b = ModifiedUtf8.encode(s)
        assertContentEquals(byteArrayOf(0x61, 0xC0.toByte(), 0x80.toByte()), b.copyOf(3))
        assertEquals(1 + 2 + 2 + 3 + 6, b.size)
        assertEquals(s, ModifiedUtf8.decode(b))
    }

    @Test
    fun catalogIsConsistent() {
        assertEquals(Flo.CURRENT_VERSION, 115)
        assertTrue(Catalog.blocks.size > 400)
        for (t in Catalog.types.filter { it.kind == TypeKind.BLOCK }) {
            assertEquals(listOf("id", "x", "y"), t.fields.take(3).map { it.name }, "base fields of $t")
        }
        assertEquals(1072, Catalog.require("FlowBeginning").id)
        assertEquals(368, Catalog.require("concat").id)
    }

    @Test
    fun buildWriteReadFlow() {
        val flow = Flow()
        val begin = flow.add(Block.create("FlowBeginning", x = 0, y = 0))
        val toast = flow.add(Block.create("ToastShow", x = 0, y = 4))
        begin["onComplete"] = toast
        val msg = Variable("msg")
        toast["message"] = StringTemplate(mutableListOf("Hello ", "!"), mutableListOf(FunctionCall.of("concat", msg, StringLiteral("x"))))
        val bytes = Flo.write(flow)
        val back = Flo.read(bytes)
        assertEquals(115, back.version)
        assertEquals(2, back.statements.size)
        val b0 = back.statements[0]
        assertEquals("FlowBeginning", b0.type.name)
        assertSame(back.statements[1], b0["onComplete"], "connection resolves to the same block instance")
        assertEquals("\"Hello {concat(msg, \"x\")}!\"", ExprFormat.format(back.statements[1]["message"] as Node))
        assertContentEquals(bytes, Flo.write(back))
        assertEquals(emptyList(), back.validate())
    }

    @Test
    fun sharedInstancesBecomeBackReferences() {
        val flow = Flow()
        val v = Variable("x")
        val a = flow.add(Block.create("VariableAssign"))
        val b = flow.add(Block.create("VariableAssign"))
        a["variable"] = v
        b["variable"] = v
        val back = Flo.read(Flo.write(flow))
        assertSame(back.statements[0]["variable"], back.statements[1]["variable"])
    }

    @Test
    fun rejectsGarbage() {
        assertFailsWith<FloFormatException> { Flo.read(byteArrayOf(1, 2, 3, 4, 0, 1)) }
        assertFailsWith<FloFormatException> { Flo.read(byteArrayOf(0x4C, 0x41, 0x46, 0x6C, 0, 116, 0, 0)) }
        // truncated: one block announced, none present
        assertFailsWith<FloFormatException> { Flo.read(byteArrayOf(0x4C, 0x41, 0x46, 0x6C, 0, 115, 2, 1)) }
    }
}
