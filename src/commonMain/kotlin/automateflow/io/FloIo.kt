package automateflow.io

/** Thrown when bytes are not a valid Automate flow, or a model cannot be encoded. */
class FloFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Big-endian reader for the primitives of Automate's object stream
 * (com.llamalab.automate Q3.c / c4.e): LEB128 varints, zigzag ints and longs,
 * fixed-width numbers and Java modified UTF-8 strings.
 */
internal class FloInput(private val data: ByteArray) {
    var pos: Int = 0
        private set

    /** Format version of the file; fields are gated on it. */
    var version: Int = 0

    /** Strings carry a varint length from version 35, a u16 length before. */
    var longUtf: Boolean = false

    val atEnd: Boolean get() = pos >= data.size
    val remaining: Int get() = data.size - pos

    fun u8(): Int {
        if (pos >= data.size) throw FloFormatException("Unexpected end of data at byte $pos")
        return data[pos++].toInt() and 0xFF
    }

    fun bytes(n: Int): ByteArray {
        if (n < 0 || n > remaining) throw FloFormatException("Cannot read $n bytes at byte $pos ($remaining left)")
        val r = data.copyOfRange(pos, pos + n)
        pos += n
        return r
    }

    fun varint(): Int {
        var result = 0
        var shift = 0
        while (true) {
            val b = u8()
            if (b and 0x80 == 0) return result or (b shl shift)
            result = result or ((b and 0x7F) shl shift)
            shift += 7
            if (shift > 35) throw FloFormatException("Varint too long at byte $pos")
        }
    }

    /** A varint used as a count; rejects counts that cannot fit in the remaining bytes. */
    fun count(minBytesEach: Int = 0): Int {
        val n = varint()
        if (n < 0 || (minBytesEach > 0 && n.toLong() * minBytesEach > remaining)) {
            throw FloFormatException("Invalid count $n at byte $pos")
        }
        return n
    }

    fun zint(): Int {
        val v = varint()
        return (v ushr 1) xor -(v and 1)
    }

    fun zlong(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = u8()
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 63) throw FloFormatException("Varlong too long at byte $pos")
        }
        return (result ushr 1) xor -(result and 1L)
    }

    fun bool(): Boolean = u8() != 0

    fun i16(): Short = ((u8() shl 8) or u8()).toShort()

    fun u16(): Int = (u8() shl 8) or u8()

    fun i32(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()

    fun i64(): Long = (i32().toLong() shl 32) or (i32().toLong() and 0xFFFFFFFFL)

    fun f32(): Float = Float.fromBits(i32())

    fun f64(): Double = Double.fromBits(i64())

    fun utf(): String {
        val n = if (longUtf) count() else u16()
        return ModifiedUtf8.decode(bytes(n), pos - n)
    }
}

/** Mirror of [FloInput] (com.llamalab.automate Q3.d / c4.f). */
internal class FloOutput(val version: Int) {
    private var buf = ByteArray(256)
    var size: Int = 0
        private set

    val longUtf: Boolean = version >= 35

    private fun ensure(extra: Int) {
        if (size + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + extra))
    }

    fun u8(v: Int) {
        ensure(1)
        buf[size++] = v.toByte()
    }

    fun bytes(b: ByteArray) {
        ensure(b.size)
        b.copyInto(buf, size)
        size += b.size
    }

    fun varint(value: Int) {
        var v = value
        while (v and 0x7F.inv() != 0) {
            u8((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        u8(v)
    }

    fun zint(v: Int) = varint((v shl 1) xor (v shr 31))

    fun zlong(value: Long) {
        var v = (value shl 1) xor (value shr 63)
        while (v and 0x7FL.inv() != 0L) {
            u8(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        u8(v.toInt())
    }

    fun bool(v: Boolean) = u8(if (v) 1 else 0)

    fun i16(v: Short) {
        u8(v.toInt() shr 8)
        u8(v.toInt())
    }

    fun u16(v: Int) {
        u8(v shr 8)
        u8(v)
    }

    fun i32(v: Int) {
        u8(v ushr 24)
        u8(v ushr 16)
        u8(v ushr 8)
        u8(v)
    }

    fun i64(v: Long) {
        i32((v ushr 32).toInt())
        i32(v.toInt())
    }

    fun f32(v: Float) = i32(v.toRawBits())

    fun f64(v: Double) = i64(v.toRawBits())

    fun utf(s: String) {
        val raw = ModifiedUtf8.encode(s)
        if (longUtf) {
            varint(raw.size)
        } else {
            if (raw.size > 0xFFFF) throw FloFormatException("String longer than 65535 UTF bytes in a version $version file")
            u16(raw.size)
        }
        bytes(raw)
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)
}

/** Java's modified UTF-8: NUL is C0 80 and each UTF-16 unit (surrogates included) is encoded on its own. */
internal object ModifiedUtf8 {
    fun encode(s: String): ByteArray {
        var n = 0
        for (c in s) n += if (c.code in 1..0x7F) 1 else if (c.code <= 0x7FF) 2 else 3
        val out = ByteArray(n)
        var i = 0
        for (c in s) {
            val u = c.code
            when {
                u in 1..0x7F -> out[i++] = u.toByte()
                u <= 0x7FF -> {
                    out[i++] = (0xC0 or (u shr 6)).toByte()
                    out[i++] = (0x80 or (u and 0x3F)).toByte()
                }
                else -> {
                    out[i++] = (0xE0 or (u shr 12)).toByte()
                    out[i++] = (0x80 or ((u shr 6) and 0x3F)).toByte()
                    out[i++] = (0x80 or (u and 0x3F)).toByte()
                }
            }
        }
        return out
    }

    fun decode(b: ByteArray, offset: Int = 0): String {
        val sb = StringBuilder(b.size)
        var i = 0
        while (i < b.size) {
            val c = b[i].toInt() and 0xFF
            when {
                c < 0x80 -> {
                    sb.append(c.toChar()); i += 1
                }
                c and 0xE0 == 0xC0 -> {
                    if (i + 1 >= b.size || b[i + 1].toInt() and 0xC0 != 0x80) bad(offset + i)
                    sb.append((((c and 0x1F) shl 6) or (b[i + 1].toInt() and 0x3F)).toChar()); i += 2
                }
                c and 0xF0 == 0xE0 -> {
                    if (i + 2 >= b.size || b[i + 1].toInt() and 0xC0 != 0x80 || b[i + 2].toInt() and 0xC0 != 0x80) bad(offset + i)
                    sb.append((((c and 0x0F) shl 12) or ((b[i + 1].toInt() and 0x3F) shl 6) or (b[i + 2].toInt() and 0x3F)).toChar())
                    i += 3
                }
                else -> bad(offset + i)
            }
        }
        return sb.toString()
    }

    private fun bad(at: Int): Nothing = throw FloFormatException("Bad modified UTF-8 at byte $at")
}
