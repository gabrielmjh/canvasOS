package com.getisolated.canvasos

import java.io.ByteArrayOutputStream

/**
 * Local addition: Apple's binary property list, as much of it as the Apple TV Remote's keyboard
 * needs ([AppleRemote]): what the phone types arrives as one, and the text field is described to
 * the phone in one. Dictionaries, lists, strings, bytes, whole numbers and the "UID" references
 * of a keyed archive; anything else reads as null.
 */
object Bplist {
    /** A keyed archive's reference to the n-th of its objects. */
    class Uid(val n: Int)

    fun write(root: Any): ByteArray {
        class Node(val o: Any, val refs: IntArray)
        val nodes = ArrayList<Node?>()
        fun add(o: Any): Int {
            val i = nodes.size
            nodes.add(null)
            val refs = when (o) {
                is Map<*, *> -> (o.keys.map { add(it!!) } + o.values.map { add(it!!) }).toIntArray()
                is List<*> -> o.map { add(it!!) }.toIntArray()
                else -> IntArray(0)
            }
            nodes[i] = Node(o, refs)
            return i
        }
        add(root)
        require(nodes.size < 256)
        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray())
        fun head(type: Int, n: Int) {
            if (n < 15) out.write(type or n) else { out.write(type or 15); out.write(0x11); out.write(n shr 8); out.write(n) }
        }
        fun long(v: Long) { for (i in 7 downTo 0) out.write((v ushr (8 * i)).toInt()) }
        val offsets = IntArray(nodes.size)
        nodes.forEachIndexed { i, node ->
            offsets[i] = out.size()
            val o = node!!.o
            when (o) {
                is Map<*, *> -> { head(0xD0, o.size); node.refs.forEach { out.write(it) } }
                is List<*> -> { head(0xA0, o.size); node.refs.forEach { out.write(it) } }
                is String -> if (o.all { it.code < 128 }) { head(0x50, o.length); out.write(o.toByteArray(Charsets.US_ASCII)) }
                    else { head(0x60, o.length); out.write(o.toByteArray(Charsets.UTF_16BE)) }
                is ByteArray -> { head(0x40, o.size); out.write(o) }
                is Uid -> { out.write(0x80); out.write(o.n) }
                is Number -> { out.write(0x13); long(o.toLong()) }
                else -> throw IllegalArgumentException("not written: ${o.javaClass}")
            }
        }
        val table = out.size()
        for (o in offsets) { out.write(o shr 8); out.write(o) }
        out.write(ByteArray(6))
        out.write(2) // bytes per offset
        out.write(1) // bytes per reference
        long(nodes.size.toLong()); long(0); long(table.toLong())
        return out.toByteArray()
    }

    /** The list's root object, or null when [d] is not a binary property list this reads. */
    fun read(d: ByteArray): Any? = runCatching { Reader(d).root() }.getOrNull()

    private class Reader(private val d: ByteArray) {
        private val offsetSize: Int
        private val refSize: Int
        private val count: Int
        private val top: Int
        private val table: Int

        init {
            require(d.size in 40..MAX && String(d, 0, 8, Charsets.US_ASCII) == "bplist00")
            val t = d.size - 32
            offsetSize = d[t + 6].toInt(); refSize = d[t + 7].toInt()
            count = int(t + 8, 8).toInt(); top = int(t + 16, 8).toInt(); table = int(t + 24, 8).toInt()
            require(offsetSize in 1..4 && refSize in 1..2 && count in 1..MAX_OBJECTS)
        }

        fun root() = obj(top, 0)

        private fun int(at: Int, n: Int): Long {
            var v = 0L
            for (i in 0 until n) v = (v shl 8) or (d[at + i].toLong() and 0xFF)
            return v
        }

        private fun obj(index: Int, depth: Int): Any? {
            require(index in 0 until count && depth < 24)
            var p = int(table + index * offsetSize, offsetSize).toInt()
            val mark = d[p].toInt() and 0xFF
            val type = mark shr 4
            var n = mark and 15
            p++
            if (n == 15 && type in setOf(4, 5, 6, 10, 13)) {
                val size = 1 shl (d[p].toInt() and 15)
                n = int(p + 1, size).toInt()
                p += 1 + size
                require(n in 0..MAX)
            }
            return when (type) {
                0 -> when (mark) { 8 -> false; 9 -> true; else -> null }
                1 -> int(p, 1 shl n)
                4 -> d.copyOfRange(p, p + n)
                5 -> String(d, p, n, Charsets.US_ASCII)
                6 -> String(d, p, n * 2, Charsets.UTF_16BE)
                8 -> Uid(int(p, n + 1).toInt())
                10 -> List(n) { obj(int(p + it * refSize, refSize).toInt(), depth + 1) }
                13 -> LinkedHashMap<Any?, Any?>().also { m ->
                    for (i in 0 until n) m[obj(int(p + i * refSize, refSize).toInt(), depth + 1)] = obj(int(p + (n + i) * refSize, refSize).toInt(), depth + 1)
                }
                else -> null
            }
        }
    }

    private const val MAX = 65536
    private const val MAX_OBJECTS = 4096
}
