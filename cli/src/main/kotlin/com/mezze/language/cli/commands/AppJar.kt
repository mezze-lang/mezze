package com.mezze.language.cli.commands

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * The app's jar: every entry of the runtime jar (bar its manifest and
 * signatures), then the app's IR and descriptor, then a manifest naming the app's
 * main class.
 *
 * The runtime's entries are copied straight out of the runtime jar — local
 * headers, data and all, a run of neighbours in one kernel copy — and its central
 * directory records with each entry's new offset; the app's three entries follow,
 * then the directory. Re-copying the runtime's ~12,000 entries one by one through
 * a zip writer was most of the jar's time on every build; a copy of the runtime
 * kept per project (a "template") cost a project's first build making it, and
 * was a second copy of the toolchain kept for nothing.
 *
 * A runtime jar that is not a plain zip (zip64, a trailing comment, one this
 * reader does not follow) is not copied this way; the caller writes the jar the
 * old way.
 */
internal object AppJar {
    private const val LOCAL = 0x04034b50
    private const val CENTRAL = 0x02014b50
    private const val END = 0x06054b50

    /**
     * The runtime's entries an app jar does not carry: its manifest (the app writes its own),
     * signatures, and the standard library's snapshot. A built app runs its own closure — every
     * stdlib function it reaches is in its IR, decoded a function at a time — and never reads the
     * snapshot (a native build strips it too): 54 MB raw, 7 MB compressed in every app jar.
     * `mez dev`'s runtime, which is handed programs one compile at a time, runs off the runtime
     * jar itself and keeps it.
     */
    fun skipsRuntimeEntry(name: String): Boolean =
        name == "META-INF/MANIFEST.MF" ||
            name in STDLIB_SNAPSHOT ||
            (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")))

    private val STDLIB_SNAPSHOT = setOf(
        "META-INF/mezze/stdlib-snapshot.cbor",
        "META-INF/mezze/stdlib-snapshot.fp",
        "META-INF/mezze/stdlib-runtime.cbor",
    )

    /**
     * An entry's bytes as the slices they are made of, in order — never joined
     * into one array: the app's IR is spliced from what the store kept, and a
     * copy of it whole was the largest allocation of an edit build's packing.
     *
     * A [stored] entry is written as it is (zip method STORED, no deflate): the
     * app's IR. Its bytes are handed to the writer as they come ([emit]) and its
     * CRC worked out on the way; the rest are deflated.
     */
    class Data(val parts: List<Part>, val stored: Boolean = false, private val stream: Stream? = null) {
        class Part(val array: ByteArray, val from: Int, val length: Int)

        /** Bytes of a known [size] handed on in order by [emit] — read as they are written, never held whole. */
        class Stream(val size: Long, val emit: ((ByteArray) -> Unit) -> Unit)

        val size: Long = stream?.size ?: parts.sumOf { it.length.toLong() }

        /** Every byte, in order, slice by slice. */
        fun emit(sink: (ByteArray, Int, Int) -> Unit) {
            if (stream != null) stream.emit { b -> sink(b, 0, b.size) } else for (p in parts) sink(p.array, p.from, p.length)
        }

        fun crc(): Long = CRC32().apply { emit { b, from, len -> update(b, from, len) } }.value

        /** The bytes joined (for a writer that needs them whole: the fallback path). */
        fun joined(): ByteArray {
            val out = ByteArray(Math.toIntExact(size)); var at = 0
            emit { b, from, len -> System.arraycopy(b, from, out, at, len); at += len }
            check(at == out.size) { "an entry's bytes are not its size" }
            return out
        }

        companion object {
            fun of(bytes: ByteArray, stored: Boolean = false) = Data(listOf(Part(bytes, 0, bytes.size)), stored)
            fun stored(size: Long, emit: ((ByteArray) -> Unit) -> Unit) = Data(emptyList(), stored = true, stream = Stream(size, emit))
        }
    }

    /** [write] of whole arrays. */
    fun write(outputJar: File, runtimeJar: File, templateDir: File, entries: List<Pair<String, ByteArray>>): Boolean =
        writeData(outputJar, runtimeJar, templateDir, entries.map { (n, b) -> n to Data.of(b) })

    /**
     * Write [outputJar]: [runtimeJar]'s entries copied as they are ([runtimePart]), then
     * [entries] (name → bytes: stored as they are when [Data.stored], else deflated at
     * the fastest level). [templateDir] is where an earlier mez kept a copy of the
     * runtime: removed. False when the runtime jar cannot be copied so: the caller
     * writes the jar itself.
     */
    fun writeData(outputJar: File, runtimeJar: File, templateDir: File, entries: List<Pair<String, Data>>): Boolean {
        // A template an earlier mez kept here is not used any more: the runtime jar is copied as it is.
        templateDir.listFiles()?.forEach { if (it.name.startsWith("runtime-")) it.delete() }
        val rt = com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-runtime-plan") { runtimePart(runtimeJar) } ?: return false
        val tmp = File(outputJar.parentFile, outputJar.name + ".tmp")
        try {
            FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { out ->
                FileChannel.open(runtimeJar.toPath(), StandardOpenOption.READ).use { tin ->
                    com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-runtime-copy") { for (r in rt.runs) copy(tin, r[0], r[1], out) }
                    var at = rt.size
                    val central = java.io.ByteArrayOutputStream()
                    val (time, date) = entryTime()
                    for ((name, data) in entries) {
                        val nameBytes = name.toByteArray(Charsets.UTF_8)
                        val method = if (data.stored) 0 else 8
                        val packedParts = if (data.stored) null else deflateParts(data)
                        val packedSize = packedParts?.sumOf { it.size.toLong() } ?: data.size
                        if (at + 30 + nameBytes.size + packedSize >= 0xFFFFFFFFL || data.size >= 0xFFFFFFFFL) return false
                        // A stored entry's CRC is worked out as its bytes are written, then put in its header.
                        var crc = if (data.stored) 0L else data.crc()
                        val local = ByteBuffer.allocate(30 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
                        local.putInt(LOCAL).putShort(if (data.stored) 10 else 20).putShort(0x0800).putShort(method.toShort())
                            .putShort(time).putShort(date).putInt(crc.toInt())
                            .putInt(packedSize.toInt()).putInt(data.size.toInt()).putShort(nameBytes.size.toShort()).putShort(0)
                            .put(nameBytes)
                        writeFully(out, local.flip())
                        if (packedParts != null) for (part in packedParts) writeFully(out, ByteBuffer.wrap(part))
                        else {
                            crc = com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-stored-entry") { writeStored(out, data) }
                            val patch = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.toInt()).flip()
                            while (patch.hasRemaining()) out.write(patch, at + 14 + (4 - patch.remaining()))
                        }
                        val rec = ByteBuffer.allocate(46 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
                        rec.putInt(CENTRAL).putShort(20).putShort(if (data.stored) 10 else 20).putShort(0x0800).putShort(method.toShort())
                            .putShort(time).putShort(date).putInt(crc.toInt())
                            .putInt(packedSize.toInt()).putInt(data.size.toInt()).putShort(nameBytes.size.toShort())
                            .putShort(0).putShort(0).putShort(0).putShort(0).putInt(0).putInt(at.toInt())
                            .put(nameBytes)
                        central.write(rec.array())
                        at += 30 + nameBytes.size + packedSize
                    }
                    val cdOffset = at
                    writeFully(out, ByteBuffer.wrap(rt.central))
                    val ours = central.toByteArray()
                    writeFully(out, ByteBuffer.wrap(ours))
                    val total = rt.entries + entries.size
                    val cdSize = rt.central.size.toLong() + ours.size
                    if (total >= 0xFFFF || cdOffset + cdSize >= 0xFFFFFFFFL) return false
                    val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                    end.putInt(END).putShort(0).putShort(0).putShort(total.toShort()).putShort(total.toShort())
                        .putInt(cdSize.toInt()).putInt(cdOffset.toInt()).putShort(0)
                    writeFully(out, end.flip())
                }
            }
            com.mezze.language.typechecker.PhaseTiming.phase(null, "jar-move") { replace(tmp, outputJar) }
            return true
        } catch (_: Exception) {
            return false
        } finally {
            tmp.delete()
        }
    }

    /**
     * What an app jar takes of [runtimeJar]: the byte ranges of the entries it carries (each entry's
     * local header, data and descriptor, as they are — runs of neighbours copied in one go), their
     * total, and their central directory records with each local offset moved to where the entry
     * lands. The runtime's manifest and signatures are left out, and a name seen before; order kept.
     * Null when the jar is not a plain zip this reads (zip64, a trailing comment, anything odd): the
     * caller writes the jar the old way. Worked out from the directory alone (~1 MB), every build —
     * no copy of the runtime is kept anywhere.
     */
    private class RuntimePart(val runs: List<LongArray>, val size: Long, val central: ByteArray, val entries: Int)

    private fun runtimePart(runtimeJar: File): RuntimePart? = try {
        FileChannel.open(runtimeJar.toPath(), StandardOpenOption.READ).use { ch -> runtimePart(ch) }
    } catch (_: java.io.IOException) {
        null
    }

    private fun runtimePart(ch: FileChannel): RuntimePart? {
        val len = ch.size()
        if (len < 22) return null
        val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        while (end.hasRemaining()) if (ch.read(end, len - 22 + end.position()) < 0) return null
        if (end.getInt(0) != END || end.getShort(20).toInt() != 0) return null
        val count = end.getShort(10).toInt() and 0xFFFF
        val cdSize = end.getInt(12).toLong() and 0xFFFFFFFFL
        val cdOffset = end.getInt(16).toLong() and 0xFFFFFFFFL
        if (count == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL || cdOffset + cdSize != len - 22) return null
        val cd = ByteBuffer.allocate(Math.toIntExact(cdSize)).order(ByteOrder.LITTLE_ENDIAN)
        while (cd.hasRemaining()) if (ch.read(cd, cdOffset + cd.position()) < 0) return null
        val bytes = cd.array()
        // Each record: where it is in the directory, how long, its entry's local offset, whether the jar keeps it,
        // its compressed size and whether a data descriptor follows its data.
        val at = IntArray(count); val size = IntArray(count); val local = LongArray(count); val keep = BooleanArray(count)
        val packed = LongArray(count); val described = BooleanArray(count)
        val seen = HashSet<String>(count * 2)
        var p = 0
        for (i in 0 until count) {
            if (p + 46 > bytes.size || cd.getInt(p) != CENTRAL) return null
            val n = cd.getShort(p + 28).toInt() and 0xFFFF
            val x = cd.getShort(p + 30).toInt() and 0xFFFF
            val c = cd.getShort(p + 32).toInt() and 0xFFFF
            if ((cd.getInt(p + 20).toLong() and 0xFFFFFFFFL) == 0xFFFFFFFFL || (cd.getInt(p + 24).toLong() and 0xFFFFFFFFL) == 0xFFFFFFFFL) return null
            local[i] = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
            packed[i] = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
            described[i] = (cd.getShort(p + 8).toInt() and 0x8) != 0
            if (local[i] == 0xFFFFFFFFL || local[i] >= cdOffset || p + 46 + n > bytes.size) return null
            val name = String(bytes, p + 46, n, Charsets.UTF_8)
            at[i] = p; size[i] = 46 + n + x + c
            keep[i] = !skipsRuntimeEntry(name) && seen.add(name)
            p += size[i]
        }
        if (p != bytes.size) return null
        // An entry's bytes are its local header, name and extra, its data and the descriptor after it if it has
        // one — and no more: a jar merged from many (a shadow jar) can hold local entries no record names
        // between two that are (each merged jar's own META-INF/LICENSE.txt). Copied up to the next entry,
        // those came along, and a reader that walks the local entries in order (JarInputStream: the native
        // build's) met a second LICENSE.txt and refused the jar ("duplicate entry").
        // Several records may name one entry: its bytes are copied once, when a record of it is kept.
        val keptAt = HashMap<Long, Int>()
        for (i in 0 until count) if (keep[i]) keptAt.putIfAbsent(local[i], i)
        val ends = HashMap<Long, Long>(keptAt.size * 2)
        val head = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        val sig = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        for ((from, i) in keptAt) {
            head.clear()
            while (head.hasRemaining()) if (ch.read(head, from + head.position()) < 0) return null
            if (head.getInt(0) != LOCAL) return null
            var end = from + 30 + (head.getShort(26).toInt() and 0xFFFF) + (head.getShort(28).toInt() and 0xFFFF) + packed[i]
            if (described[i]) {
                sig.clear()
                while (sig.hasRemaining()) if (ch.read(sig, end + sig.position()) < 0) return null
                end += if (sig.getInt(0) == 0x08074b50) 16 else 12
            }
            if (end > cdOffset) return null
            ends[from] = end
        }
        val movedTo = HashMap<Long, Long>(keptAt.size * 2)
        val runs = ArrayList<LongArray>()
        var out = 0L
        for (from in keptAt.keys.sorted()) {
            val to = ends.getValue(from)
            movedTo[from] = out
            val last = runs.lastOrNull()
            if (last != null && last[0] + last[1] == from) last[1] += to - from else runs.add(longArrayOf(from, to - from))
            out += to - from
        }
        val moved = LongArray(count) { i -> movedTo[local[i]] ?: 0L }
        val central = java.io.ByteArrayOutputStream(bytes.size)
        var kept = 0
        for (i in 0 until count) {
            if (!keep[i]) continue
            val rec = bytes.copyOfRange(at[i], at[i] + size[i])
            ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN).putInt(42, moved[i].toInt())
            central.write(rec)
            kept++
        }
        return RuntimePart(runs, out, central.toByteArray(), kept)
    }

    /**
     * [data]'s bytes written as they are, at the channel's position, through one
     * direct buffer (a write a few hundred KB, not one an element): its CRC.
     * Fails unless exactly [Data.size] bytes came.
     */
    private fun writeStored(out: FileChannel, data: Data): Long {
        val crc = CRC32()
        val buf = ByteBuffer.allocateDirect(STAGE)
        var n = 0L
        data.emit { b, from, len ->
            crc.update(b, from, len); n += len
            var at = from; val end = from + len
            while (at < end) {
                val m = minOf(end - at, buf.remaining())
                buf.put(b, at, m); at += m
                if (!buf.hasRemaining()) { writeFully(out, buf.flip()); buf.clear() }
            }
        }
        if (buf.position() > 0) writeFully(out, buf.flip())
        if (n != data.size) throw java.io.IOException("a stored entry's bytes are not its size ($n, not ${data.size})")
        return crc.value
    }

    private const val STAGE = 512 * 1024

    /** [data] as one raw deflate stream at the fastest level, as the compressed parts in order. */
    internal fun deflateParts(data: Data): List<ByteArray> = listOf(deflateChunk(data.parts))

    private fun deflateChunk(input: List<Data.Part>): ByteArray {
        val d = Deflater(Deflater.BEST_SPEED, true)
        try {
            val out = java.io.ByteArrayOutputStream(input.sumOf { it.length } / 4 + 64)
            val buf = ByteArray(64 * 1024)
            for (p in input) {
                d.setInput(p.array, p.from, p.length)
                while (!d.needsInput()) out.write(buf, 0, d.deflate(buf, 0, buf.size, Deflater.NO_FLUSH))
            }
            d.finish()
            while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            return out.toByteArray()
        } finally {
            d.end()
        }
    }

    /**
     * [tmp] in place of [jar]. The jar it replaces is renamed aside first, so [tmp] is renamed to a
     * name nothing has: a rename OVER a file makes ext4 write the new file's ~50 MB out before it
     * returns (its "auto_da_alloc" guard) — 50 to 120 ms of a bench edit's build, MEASURED, most of
     * it waiting — and freed the old jar's blocks besides. The old one is deleted on another
     * thread, beside the rest of the build; one a killed run left behind, by the next. Between the
     * two renames the jar's name is absent for a moment; a program already running from it keeps
     * its open file.
     */
    private fun replace(tmp: File, jar: File) {
        val dir = jar.parentFile
        val prefix = jar.name + ".old-"
        val aside = File(dir, prefix + System.nanoTime())
        val moved = jar.isFile && runCatching { Files.move(jar.toPath(), aside.toPath(), StandardCopyOption.ATOMIC_MOVE) }.isSuccess
        try {
            Files.move(tmp.toPath(), jar.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            if (moved) runCatching { Files.move(aside.toPath(), jar.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            throw e
        }
        val stale = dir.listFiles()?.filter { it.name.startsWith(prefix) }.orEmpty()
        if (stale.isEmpty()) return
        // Not a daemon: the process ends once it is done (the rest of the build — launchers, the store's
        // close — runs meanwhile), and leaves no second jar behind.
        Thread({ for (f in stale) f.delete() }, "mez-jar-old").apply { isDaemon = false; start() }
    }

    private fun copy(from: FileChannel, start: Long, count: Long, to: FileChannel) {
        var done = 0L
        while (done < count) {
            val n = from.transferTo(start + done, count - done, to)
            if (n <= 0) throw java.io.IOException("short copy")
            done += n
        }
    }

    private fun writeFully(ch: FileChannel, b: ByteBuffer) {
        while (b.hasRemaining()) ch.write(b)
    }

    /**
     * The modification time the app's own entries carry: fixed, never the build's clock,
     * so the same project builds the same jar, byte for byte, wherever and whenever it is
     * built (the runtime's entries keep the runtime jar's times). 2000-01-01 00:00, as
     * an MS-DOS time and date.
     */
    private fun entryTime(): Pair<Short, Short> {
        val time = 0
        val date = ((2000 - 1980) shl 9) or (1 shl 5) or 1
        return time.toShort() to date.toShort()
    }
}
