package com.music.bitchord.data

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.channels.FileChannel

/**
 * BitChord Audio: whose the memory is. [HeapCount] says what it is made of (so many texts, so
 * many songs); this follows every reference from the app's own stores, screens and services to
 * the objects they hold, and gives each object to the one that holds it most directly:
 * "LikedMusicCache._likedSongs 11.8 MB".
 *
 * The picture has millions of objects, so what is noted of them goes to files mapped from the
 * disk, outside the app's own memory; some 6 bytes an object are held in it.
 */
internal object HeapOwners {

    class Owner(val name: String, var objects: Long = 0, var bytes: Long = 0)

    private const val APP = "com.music.bitchord"
    /** Held by nobody: waiting to be collected. */
    const val NOBODY = "nothing any more"

    /** Classes whose objects are owners themselves: Android makes them, no store of the app's holds them. */
    private val LIVING = setOf("android.app.Activity", "android.app.Service", "android.app.Application", "androidx.lifecycle.ViewModel")

    /** Who holds the objects of the picture [file], the most first. [scratch]: an empty folder for its notes. */
    fun read(file: File, scratch: File): List<Owner> {
        val shape = Shape(file).also { s -> file.inputStream().use(s::go) }
        RandomAccessFile(File(scratch, "memory.notes"), "rw").use { notes ->
            return Graph(shape, notes.channel, file.length()).run(file)
        }
    }

    private class ClassShape(
        val parent: Long, val staticNames: LongArray, val staticValues: LongArray,
        val fieldNames: LongArray, val fieldTypes: ByteArray,
    )

    /** First reading: which objects there are, and the shape of each class. */
    private class Shape(file: File) {
        var idSize = 4
        val classes = HashMap<Long, ClassShape>()
        val classNameIds = HashMap<Long, Long>()
        val roots = ArrayList<Long>()
        var ids = IntArray((file.length() / 90).toInt().coerceAtLeast(1024))
        var count = 0

        fun key(id: Long): Int = if (idSize == 4) id.toInt() else (id ushr 3).toInt()

        fun go(input: java.io.InputStream) {
            object : Hprof(input) {
                private fun one(id: Long) {
                    this@Shape.idSize = idSize
                    if (count == ids.size) ids = ids.copyOf(count + count / 3)
                    ids[count++] = key(id)
                }
                override fun className(cls: Long, nameId: Long) { classNameIds[cls] = nameId }
                override fun classIs(cls: Long, parent: Long, staticNames: LongArray, staticValues: LongArray, fieldNames: LongArray, fieldTypes: ByteArray) {
                    classes[cls] = ClassShape(parent, staticNames, staticValues, fieldNames, fieldTypes)
                }
                override fun instance(id: Long, cls: Long, data: ByteArray, length: Int) = one(id)
                override fun objects(id: Long, cls: Long, data: ByteArray, length: Int) = one(id)
                override fun primitives(id: Long, type: Int, count: Int) = one(id)
                override fun root(id: Long) { roots += id }
            }.read()
            java.util.Arrays.sort(ids, 0, count)
        }

        /** The place of the object [id] among them all, or below 0. */
        fun place(id: Long): Int = if (id == 0L) -1 else java.util.Arrays.binarySearch(ids, 0, count, key(id))
    }

    /** Second reading: who refers to whom; then each owner's reach. */
    private class Graph(private val shape: Shape, channel: FileChannel, fileLength: Long) {
        private val n = shape.count
        private var mapped = 0L
        private fun ints(channel: FileChannel, count: Long): IntBuffer =
            channel.map(FileChannel.MapMode.READ_WRITE, mapped, count * 4).order(ByteOrder.nativeOrder()).asIntBuffer().also { mapped += count * 4 }

        private val sizes = ints(channel, n + 1L)
        /** Where each object's references begin in [refs]: first how many, then to whom. 0: none. */
        private val starts = ints(channel, n + 1L)
        private val queue = ints(channel, n + 1L)
        private val refs = ints(channel, fileLength / shape.idSize + n + 2L)
        private var written = 1
        private val ownerOf = ShortArray(n)
        private val owners = ArrayList<Owner>().apply { add(Owner(NOBODY)) }

        private val names = HashMap<Long, String>()
        /** Where a class's objects keep their references, and under which names. */
        private class Fields(val at: IntArray, val names: Array<String>)
        private val fields = HashMap<Long, Fields>()
        /** What the objects of [LIVING] classes hold, and themselves: the place, and whose it is. */
        private val living = ArrayList<Pair<Int, String>>()
        private val alive = HashMap<Long, Int>()
        private val livingClasses = HashMap<Long, Boolean>()

        private fun nameOf(cls: Long) = shape.classNameIds[cls]?.let(names::get)?.replace('/', '.').orEmpty()

        private fun isLiving(cls: Long): Boolean = livingClasses.getOrPut(cls) {
            generateSequence(cls) { shape.classes[it]?.parent?.takeIf { p -> p != 0L } }.any { nameOf(it) in LIVING }
        }

        private fun fieldsOf(cls: Long): Fields = fields.getOrPut(cls) {
            val places = ArrayList<Int>()
            val called = ArrayList<String>()
            var at = 0
            var c = cls
            while (c != 0L) {
                val s = shape.classes[c] ?: break
                // What a weak reference points to isn't held by it.
                val weak = nameOf(c) == "java.lang.ref.Reference"
                s.fieldTypes.forEachIndexed { i, type ->
                    val name = names[s.fieldNames[i]] ?: "?"
                    if (type.toInt() == Hprof.OBJECT && !(weak && name == "referent")) { places += at; called += name }
                    at += sizeOf(type.toInt())
                }
                c = s.parent
            }
            Fields(places.toIntArray(), called.toTypedArray())
        }

        private fun sizeOf(type: Int) = when (type) { Hprof.OBJECT -> shape.idSize; 4, 8 -> 1; 5, 9 -> 2; 6, 10 -> 4; else -> 8 }

        fun run(file: File): List<Owner> {
            // Only the names used below: a picture has a quarter of a million.
            val wanted = HashSet<Long>(shape.classNameIds.values)
            shape.classes.values.forEach { c -> c.staticNames.forEach(wanted::add); c.fieldNames.forEach(wanted::add) }
            file.inputStream().use { input ->
                object : Hprof(input) {
                    private val sharedParts = HashSet<Long>()
                    override val insides = true
                    override fun wantsText(id: Long, length: Int): Boolean = id in wanted || length <= 6
                    override fun text(id: Long, value: String) {
                        if (value == "zygote" || value == "image") sharedParts += id
                        if (id in wanted) names[id] = value
                    }
                    override fun part(nameId: Long) = nameId in sharedParts
                    private fun size(place: Int, bytes: Long) { sizes.put(place, if (shared) 0 else bytes.toInt()) }
                    override fun instance(id: Long, cls: Long, data: ByteArray, length: Int) {
                        val place = shape.place(id)
                        if (place < 0) return
                        size(place, length.toLong() + OBJECT_HEADER)
                        val fields = fieldsOf(cls)
                        begin(place)
                        for (o in fields.at) if (o + idSize <= length) refer(idIn(data, o))
                        finish(place)
                        if (!isLiving(cls)) return
                        // A second one of the same is most likely one that should have gone.
                        val nth = alive.merge(cls, 1, Int::plus)!!
                        val name = nameOf(cls).substringAfterLast('.') + if (nth > 1) " (no. $nth)" else ""
                        living += place to name
                        fields.at.forEachIndexed { i, o -> if (o + idSize <= length) living += shape.place(idIn(data, o)) to "$name.${fields.names[i]}" }
                    }
                    override fun objects(id: Long, cls: Long, data: ByteArray, length: Int) {
                        val place = shape.place(id)
                        if (place < 0) return
                        size(place, length.toLong() + ARRAY_HEADER)
                        begin(place)
                        var o = 0
                        while (o < length) { refer(idIn(data, o)); o += idSize }
                        finish(place)
                    }
                    override fun primitives(id: Long, type: Int, count: Int) {
                        val place = shape.place(id)
                        if (place >= 0) size(place, count.toLong() * sizeOf(type) + ARRAY_HEADER)
                    }
                }.read()
            }
            share()
            for (i in 0 until n) {
                val o = owners[ownerOf[i].toInt() and 0xffff]
                val bytes = sizes.get(i)
                if (bytes > 0) { o.objects++; o.bytes += bytes }
            }
            return owners.filter { it.bytes > 0 }.sortedByDescending { it.bytes }
        }

        private var from = 0
        private fun begin(place: Int) { from = written++ }
        private fun refer(id: Long) {
            val to = shape.place(id)
            if (to >= 0) refs.put(written++, to)
        }
        private fun finish(place: Int) {
            val some = written - from - 1
            if (some == 0) { written = from; return }
            refs.put(from, some)
            starts.put(place, from)
        }

        private var head = 0
        private var tail = 0
        private val byName = HashMap<String, Int>()

        /** [place] is [name]'s, unless it is somebody's already. */
        private fun give(place: Int, name: String) {
            if (place < 0 || ownerOf[place].toInt() != 0) return
            val owner = byName.getOrPut(name) {
                if (owners.size >= 0xffff) return@getOrPut owners.size - 1
                owners += Owner(name)
                owners.size - 1
            }
            ownerOf[place] = owner.toShort()
            queue.put(tail++, place)
        }

        /** Everything reached from what is in the queue, the nearest first. */
        private fun spread() {
            while (head < tail) {
                val place = queue.get(head++)
                val at = starts.get(place)
                if (at == 0) continue
                val owner = ownerOf[place]
                for (i in at + 1..at + refs.get(at)) {
                    val to = refs.get(i)
                    if (ownerOf[to].toInt() == 0) { ownerOf[to] = owner; queue.put(tail++, to) }
                }
            }
        }

        private fun share() {
            // First what is the app's own: its stores (what its classes keep) and what is alive in it.
            for ((cls, s) in shape.classes) {
                val name = nameOf(cls)
                if (!name.startsWith("$APP.")) continue
                val short = name.substringAfterLast('.').removeSuffix("\$Companion")
                s.staticValues.forEachIndexed { i, id -> give(shape.place(id), "$short.${names[s.staticNames[i]] ?: "?"}") }
            }
            for ((place, name) in living) give(place, name)
            spread()
            // Then what only the libraries and Android itself hold.
            for ((cls, s) in shape.classes) {
                val name = nameOf(cls)
                if (name.startsWith("$APP.")) continue
                val library = name.split('.').take(if (name.startsWith("com.") || name.startsWith("org.") || name.startsWith("androidx.")) 3 else 2).joinToString(".")
                s.staticValues.forEach { id -> give(shape.place(id), "library $library") }
            }
            spread()
            shape.roots.forEach { give(shape.place(it), "running code") }
            spread()
        }
    }
}
