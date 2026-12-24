package com.music.bitchord.data

import java.io.EOFException
import java.io.InputStream

/**
 * BitChord Audio: reads Android's picture of the memory (HPROF) once, from start to end, telling
 * each piece as it comes. Nothing is held: who listens keeps only what it needs.
 */
internal open class Hprof(private val input: InputStream) {

    /** 4 on Android, 8 elsewhere. */
    var idSize = 4
        private set
    /** Whether the pieces now read belong to what every app shares, not to this one. */
    var shared = false
        private set

    /** Whether the text [id] is wanted; [length] in bytes. */
    protected open fun wantsText(id: Long, length: Int) = false
    protected open fun text(id: Long, value: String) = Unit
    protected open fun className(cls: Long, nameId: Long) = Unit
    /** A class: its parent, its static references, and the names and types of its objects' own fields. */
    protected open fun classIs(cls: Long, parent: Long, staticNames: LongArray, staticValues: LongArray, fieldNames: LongArray, fieldTypes: ByteArray) = Unit
    /** An object; its fields are in [data], from 0 to [length], its class's first and its parents' after. */
    protected open fun instance(id: Long, cls: Long, data: ByteArray, length: Int) = Unit
    /** A list of objects; its ids are in [data], from 0 to [length]. */
    protected open fun objects(id: Long, cls: Long, data: ByteArray, length: Int) = Unit
    protected open fun primitives(id: Long, type: Int, count: Int) = Unit
    /** Held by running code: a thread, a call going on, native code. */
    protected open fun root(id: Long) = Unit

    /** Whether the insides of objects are wanted; else they are passed over. */
    protected open val insides: Boolean = false

    private val buffer = ByteArray(256 * 1024)
    private var at = 0
    private var end = 0
    private var left = 0L
    private var data = ByteArray(1024)

    fun read() {
        while (byte() != 0) Unit // "JAVA PROFILE 1.0.x"
        idSize = int()
        int(); int()
        while (at < end || fill()) {
            val tag = byte()
            int()
            left = int().toLong() and 0xffffffffL
            when (tag) {
                0x01 -> {
                    val id = id()
                    val n = left.toInt()
                    if (n in 0..300 && wantsText(id, n)) { into(n); text(id, String(data, 0, n)) }
                }
                0x02 -> { int(); val cls = id(); int(); className(cls, id()) }
                0x0C, 0x1C -> while (left > 0) piece()
            }
            skip(left)
        }
    }

    private fun piece() {
        when (val kind = byte()) {
            0xFF, 0x05, 0x07, 0x89, 0x8A, 0x8B, 0x8C, 0x8D, 0x90 -> root(id())
            0x01 -> { root(id()); id() }
            0x02, 0x03, 0x08, 0x8E -> { root(id()); int(); int() }
            0x04, 0x06 -> { root(id()); int() }
            // Which part of the memory follows: the app's, or what every app shares.
            0xFE -> { int(); shared = part(id()) }
            0x20 -> classDump()
            0x21 -> {
                val id = id(); int()
                val cls = id()
                val n = int()
                if (insides) into(n) else skip(n.toLong())
                instance(id, cls, data, n)
            }
            0x22 -> {
                val id = id(); int()
                val n = int() * idSize
                val cls = id()
                if (insides) into(n) else skip(n.toLong())
                objects(id, cls, data, n)
            }
            0x23, 0xC3 -> {
                val id = id(); int()
                val n = int()
                val type = byte()
                if (kind == 0x23) skip(n.toLong() * sizeOf(type))
                primitives(id, type, n)
            }
            else -> throw IllegalStateException("unknown piece $kind")
        }
    }

    /** Whether the part of the memory named by the text [nameId] is shared by every app. */
    protected open fun part(nameId: Long): Boolean = false

    private fun classDump() {
        val cls = id(); int()
        val parent = id()
        repeat(5) { id() }
        int()
        repeat(short()) { short(); skip(sizeOf(byte()).toLong()) }
        var refs = 0
        val statics = short()
        val names = LongArray(statics); val values = LongArray(statics)
        repeat(statics) {
            val name = id()
            val type = byte()
            if (type == OBJECT) { names[refs] = name; values[refs++] = id() } else skip(sizeOf(type).toLong())
        }
        val fields = short()
        val fieldNames = LongArray(fields); val types = ByteArray(fields)
        for (i in 0 until fields) { fieldNames[i] = id(); types[i] = byte().toByte() }
        classIs(cls, parent, names.copyOf(refs), values.copyOf(refs), fieldNames, types)
    }

    fun sizeOf(type: Int): Int = when (type) {
        OBJECT -> idSize
        4, 8 -> 1
        5, 9 -> 2
        6, 10 -> 4
        7, 11 -> 8
        else -> throw IllegalStateException("unknown type $type")
    }

    /** The id at [at] of [data]. */
    protected fun idIn(data: ByteArray, at: Int): Long {
        var v = 0L
        for (i in at until at + idSize) v = (v shl 8) or (data[i].toLong() and 0xff)
        return v
    }

    private fun fill(): Boolean {
        at = 0
        end = input.read(buffer).coerceAtLeast(0)
        return end > 0
    }

    private fun byte(): Int {
        if (at == end && !fill()) throw EOFException()
        left--
        return buffer[at++].toInt() and 0xff
    }
    private fun short(): Int = (byte() shl 8) or byte()
    private fun int(): Int = (short() shl 16) or short()
    private fun id(): Long {
        val high = int().toLong() and 0xffffffffL
        return if (idSize == 8) (high shl 32) or (int().toLong() and 0xffffffffL) else high
    }

    private fun into(n: Int) {
        if (data.size < n) data = ByteArray(maxOf(n, data.size * 2))
        var done = 0
        while (done < n) {
            if (at == end && !fill()) throw EOFException()
            val some = minOf(n - done, end - at)
            System.arraycopy(buffer, at, data, done, some)
            at += some; done += some
        }
        left -= n
    }

    private fun skip(bytes: Long) {
        var n = bytes
        while (n > 0) {
            if (at == end && !fill()) throw EOFException()
            val some = minOf(n, (end - at).toLong()).toInt()
            at += some; n -= some
        }
        left -= bytes
    }

    companion object {
        const val OBJECT = 2
        const val OBJECT_HEADER = 8
        const val ARRAY_HEADER = 12
    }
}
