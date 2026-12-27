package com.getisolated.canvasos

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Local addition: OPACK, the encoding of the messages the iPhone's Apple TV Remote exchanges
 * ([AppleRemote]). After pyatv's (MIT): null, booleans, integers, floating point, text, bytes,
 * UUIDs, lists and dictionaries. Read: whole numbers come as [Long], or as [Sized] when the wire
 * gave them a width, so that an echo goes back as it came. Written without back-references,
 * which a reader never needs.
 */
object Opack {
    /** A whole number and the bytes it took on the wire. */
    data class Sized(val value: Long, val size: Int)

    /** The number in [v], however it came. */
    fun num(v: Any?): Long? = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Sized -> v.value
        is Double -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }

    fun real(v: Any?): Double? = when (v) {
        is Double -> v
        is String -> v.toDoubleOrNull()
        else -> num(v)?.toDouble()
    }

    fun pack(v: Any?): ByteArray = ByteArrayOutputStream().also { put(it, v) }.toByteArray()

    private fun le(o: ByteArrayOutputStream, v: Long, n: Int) { for (i in 0 until n) o.write((v ushr (8 * i)).toInt() and 0xFF) }

    private fun whole(o: ByteArrayOutputStream, v: Long, size: Int = 0) {
        when {
            size == 0 && v in 0 until 0x28 -> o.write(v.toInt() + 8)
            size == 1 || (size == 0 && v in 0..0xFF) -> { o.write(0x30); le(o, v, 1) }
            size == 2 || (size == 0 && v in 0..0xFFFF) -> { o.write(0x31); le(o, v, 2) }
            size == 4 || (size == 0 && v in 0..0xFFFFFFFFL) -> { o.write(0x32); le(o, v, 4) }
            else -> { o.write(0x33); le(o, v, 8) }
        }
    }

    private fun put(o: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> o.write(0x04)
            is Boolean -> o.write(if (v) 1 else 2)
            is UUID -> { o.write(0x05); o.write(ByteBuffer.allocate(16).putLong(v.mostSignificantBits).putLong(v.leastSignificantBits).array()) }
            is Sized -> whole(o, v.value, v.size)
            is Int -> whole(o, v.toLong())
            is Long -> whole(o, v)
            is Float -> put(o, v.toDouble())
            is Double -> { o.write(0x36); o.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array()) }
            is String -> {
                val b = v.toByteArray()
                when {
                    b.size <= 0x20 -> o.write(0x40 + b.size)
                    b.size <= 0xFF -> { o.write(0x61); le(o, b.size.toLong(), 1) }
                    else -> { o.write(0x62); le(o, b.size.toLong(), 2) }
                }
                o.write(b)
            }
            is ByteArray -> {
                when {
                    v.size <= 0x20 -> o.write(0x70 + v.size)
                    v.size <= 0xFF -> { o.write(0x91); le(o, v.size.toLong(), 1) }
                    else -> { o.write(0x92); le(o, v.size.toLong(), 2) }
                }
                o.write(v)
            }
            is List<*> -> {
                o.write(0xD0 + minOf(v.size, 0xF))
                v.forEach { put(o, it) }
                if (v.size >= 0xF) o.write(0x03)
            }
            is Map<*, *> -> {
                o.write(0xE0 + minOf(v.size, 0xF))
                v.forEach { (k, x) -> put(o, k); put(o, x) }
                if (v.size >= 0xF) o.write(0x03)
            }
            else -> throw IllegalArgumentException(v.javaClass.name)
        }
    }

    fun unpack(d: ByteArray): Any? = Reader(d).read()

    private class Reader(val d: ByteArray) {
        var p = 0
        /** What a back-reference points into, in order of first appearance; [marks] tell equal values of different kinds apart. */
        val refs = ArrayList<Any?>()
        val marks = HashSet<String>()

        fun le(n: Int): Long {
            var v = 0L
            for (i in 0 until n) if (i < 8) v = v or ((d[p + i].toLong() and 0xFF) shl (8 * i))
            p += n
            return v
        }

        fun take(n: Int): ByteArray { val b = d.copyOfRange(p, p + n); p += n; return b }

        fun note(mark: String, v: Any?): Any? {
            if (marks.add(mark)) refs.add(v)
            return v
        }

        fun text(n: Int): Any? { val s = String(take(n)); return if (n == 0) s else note("s$s", s) }

        fun bytes(n: Int): Any? { val b = take(n); return if (n == 0) b else note("b" + b.joinToString("") { "%02x".format(it) }, b) }

        fun read(): Any? {
            val t = d[p++].toInt() and 0xFF
            return when {
                t == 0x01 -> true
                t == 0x02 -> false
                t == 0x04 -> null
                t == 0x05 -> { val b = ByteBuffer.wrap(take(16)); UUID(b.long, b.long).let { note("u$it", it) } }
                t == 0x06 -> le(8).let { note("i0:$it", it) }
                t in 0x08..0x2F -> (t - 8).toLong()
                t == 0x35 -> ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).float.toDouble().let { note("f$it", it) }
                t == 0x36 -> ByteBuffer.wrap(take(8)).order(ByteOrder.LITTLE_ENDIAN).double.let { note("f$it", it) }
                t in 0x30..0x34 -> { val n = 1 shl (t and 0xF); Sized(le(n), n).let { note("i$n:${it.value}", it) } }
                t in 0x40..0x60 -> text(t - 0x40)
                t in 0x61..0x64 -> text(le(t and 0xF).toInt())
                t in 0x70..0x90 -> bytes(t - 0x70)
                t in 0x91..0x94 -> bytes(le(1 shl ((t and 0xF) - 1)).toInt())
                t in 0xA0..0xC0 -> refs[t - 0xA0]
                t in 0xC1..0xC4 -> refs[le(t - 0xC0).toInt()]
                (t and 0xF0) == 0xD0 -> {
                    val out = ArrayList<Any?>()
                    val n = t and 0xF
                    if (n == 0xF) { while ((d[p].toInt() and 0xFF) != 0x03) out.add(read()); p++ } else repeat(n) { out.add(read()) }
                    out
                }
                (t and 0xE0) == 0xE0 -> {
                    val out = LinkedHashMap<Any?, Any?>()
                    val n = t and 0xF
                    if (n == 0xF) { while ((d[p].toInt() and 0xFF) != 0x03) { val k = read(); out[k] = read() }; p++ }
                    else repeat(n) { val k = read(); out[k] = read() }
                    out
                }
                else -> throw IllegalArgumentException("opack 0x%02x".format(t))
            }
        }
    }
}
