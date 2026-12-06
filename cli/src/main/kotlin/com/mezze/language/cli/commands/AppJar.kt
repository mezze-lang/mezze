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
 * The runtime's part is the same for every build of every app on one toolchain,
 * so it is written ONCE, as a template (`.mez/build/jar-template/`), and each
 * build copies the template's entries — one kernel copy of ~30 MB — appends its
 * own three entries, and writes the central directory: the template's records
 * as they are, its own after them. Re-copying the runtime's ~12,000 entries one
 * by one through a zip writer was most of the jar's time on every build.
 *
 * The result is the jar the entry-by-entry writer produced: the same entries, in
 * the same order, with the same data. A template that is not a plain zip (zip64,
 * or one this reader does not follow) is not used; the caller writes the jar the
 * old way.
 */
internal object AppJar {
    private const val LOCAL = 0x04034b50
    private const val CENTRAL = 0x02014b50
    private const val END = 0x06054b50

    /** The runtime's entries an app jar does not carry: its manifest (the app writes its own) and signatures. */
    fun skipsRuntimeEntry(name: String): Boolean =
        name == "META-INF/MANIFEST.MF" ||
            (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC")))

    /**
     * An entry's bytes as the slices they are made of, in order — never joined
     * into one array: the app's IR is spliced from what the store kept, and a
     * copy of it whole was the largest allocation of an edit build's packing.
     */
    class Data(val parts: List<Part>, val pre: Deflated? = null) {
        class Part(val array: ByteArray, val from: Int, val length: Int)

        /** An entry deflated already, as one raw stream in [parts], with its CRC and length uncompressed. */
        class Deflated(val parts: List<ByteArray>, val crc: Long, val size: Long)

        val size: Long = pre?.size ?: parts.sumOf { it.length.toLong() }

        fun crc(): Long = pre?.crc ?: CRC32().apply { for (p in parts) update(p.array, p.from, p.length) }.value

        /** A [pre]-deflated entry's bytes, inflated (for a writer that deflates itself); null for one given as its bytes. */
        fun inflated(): ByteArray? = pre?.let { d ->
            val inf = java.util.zip.Inflater(true)
            try {
                val all = java.io.ByteArrayOutputStream(); for (p in d.parts) all.write(p)
                inf.setInput(all.toByteArray())
                val out = ByteArray(d.size.toInt()); var at = 0
                while (at < out.size && !inf.finished()) at += inf.inflate(out, at, out.size - at)
                out
            } finally { inf.end() }
        }

        /** The bytes from [from], [len] of them, as the slices of [parts] they fall in. */
        fun range(from: Long, len: Long): List<Part> {
            val out = ArrayList<Part>()
            var at = 0L
            val to = from + len
            for (p in parts) {
                val end = at + p.length
                if (end > from && at < to) {
                    val a = maxOf(from, at); val b = minOf(to, end)
                    out.add(Part(p.array, p.from + (a - at).toInt(), (b - a).toInt()))
                }
                if (end >= to) break
                at = end
            }
            return out
        }

        companion object {
            fun of(bytes: ByteArray) = Data(listOf(Part(bytes, 0, bytes.size)))
            fun deflated(parts: List<ByteArray>, crc: Long, size: Long) = Data(emptyList(), Deflated(parts, crc, size))
        }
    }

    /** [write] of whole arrays. */
    fun write(outputJar: File, runtimeJar: File, templateDir: File, entries: List<Pair<String, ByteArray>>): Boolean =
        writeData(outputJar, runtimeJar, templateDir, entries.map { (n, b) -> n to Data.of(b) })

    /** Where the end-of-central-directory record says the directory is. */
    private class Directory(val offset: Long, val size: Long, val entries: Int)

    /**
     * Write [outputJar] from the template for [runtimeJar] (made if missing, in
     * [templateDir]) and [entries] (name → bytes, deflated at the fastest level).
     * False when the template cannot be used: the caller writes the jar itself.
     */
    fun writeData(outputJar: File, runtimeJar: File, templateDir: File, entries: List<Pair<String, Data>>): Boolean {
        val template = template(runtimeJar, templateDir) ?: return false
        val dir = directory(template) ?: return false
        val tmp = File(outputJar.parentFile, outputJar.name + ".tmp")
        try {
            FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { out ->
                FileChannel.open(template.toPath(), StandardOpenOption.READ).use { tin ->
                    copy(tin, 0, dir.offset, out)
                    var at = dir.offset
                    val central = java.io.ByteArrayOutputStream()
                    val (time, date) = dosNow()
                    for ((name, data) in entries) {
                        val nameBytes = name.toByteArray(Charsets.UTF_8)
                        val crc = data.crc()
                        val packedParts = data.pre?.parts ?: deflateParts(data)
                        val packedSize = packedParts.sumOf { it.size.toLong() }
                        if (at + 30 + nameBytes.size + packedSize >= 0xFFFFFFFFL || data.size >= 0xFFFFFFFFL) return false
                        val local = ByteBuffer.allocate(30 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
                        local.putInt(LOCAL).putShort(20).putShort(0x0800).putShort(8)
                            .putShort(time).putShort(date).putInt(crc.toInt())
                            .putInt(packedSize.toInt()).putInt(data.size.toInt()).putShort(nameBytes.size.toShort()).putShort(0)
                            .put(nameBytes)
                        writeFully(out, local.flip())
                        for (part in packedParts) writeFully(out, ByteBuffer.wrap(part))
                        val rec = ByteBuffer.allocate(46 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
                        rec.putInt(CENTRAL).putShort(20).putShort(20).putShort(0x0800).putShort(8)
                            .putShort(time).putShort(date).putInt(crc.toInt())
                            .putInt(packedSize.toInt()).putInt(data.size.toInt()).putShort(nameBytes.size.toShort())
                            .putShort(0).putShort(0).putShort(0).putShort(0).putInt(0).putInt(at.toInt())
                            .put(nameBytes)
                        central.write(rec.array())
                        at += 30 + nameBytes.size + packedSize
                    }
                    val cdOffset = at
                    copy(tin, dir.offset, dir.size, out)
                    val ours = central.toByteArray()
                    writeFully(out, ByteBuffer.wrap(ours))
                    val total = dir.entries + entries.size
                    val cdSize = dir.size + ours.size
                    if (total >= 0xFFFF || cdOffset + cdSize >= 0xFFFFFFFFL) return false
                    val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                    end.putInt(END).putShort(0).putShort(0).putShort(total.toShort()).putShort(total.toShort())
                        .putInt(cdSize.toInt()).putInt(cdOffset.toInt()).putShort(0)
                    writeFully(out, end.flip())
                }
            }
            Files.move(tmp.toPath(), outputJar.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return true
        } catch (_: Exception) {
            return false
        } finally {
            tmp.delete()
        }
    }

    /**
     * The runtime's entries an app jar carries, as one zip, for [runtimeJar] as
     * it is now (keyed by its path, size and modification time). Written through
     * the same raw copy the jar writer used, once; an older template is removed.
     */
    private fun template(runtimeJar: File, templateDir: File): File? = try {
        val key = BuildInputs.sha256("${runtimeJar.absolutePath}\t${runtimeJar.length()}\t${runtimeJar.lastModified()}".toByteArray()).take(24)
        val f = File(templateDir, "runtime-$key.zip")
        if (!f.isFile) {
            templateDir.mkdirs()
            templateDir.listFiles()?.filter { it.name.startsWith("runtime-") }?.forEach { it.delete() }
            val tmp = File(templateDir, f.name + ".tmp")
            val seen = HashSet<String>()
            org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(java.io.FileOutputStream(tmp).buffered(64 * 1024)).use { out ->
                @Suppress("DEPRECATION")
                val src = org.apache.commons.compress.archivers.zip.ZipFile(runtimeJar)
                try {
                    src.copyRawEntries(out) { e -> !skipsRuntimeEntry(e.name) && seen.add(e.name) }
                } finally {
                    src.close()
                }
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        f
    } catch (_: Exception) {
        null
    }

    /** The template's central directory, from its end record; null for zip64 or a trailing comment. */
    private fun directory(zip: File): Directory? = FileChannel.open(zip.toPath(), StandardOpenOption.READ).use { ch ->
        val len = ch.size()
        if (len < 22) return null
        val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        ch.read(end, len - 22)
        end.flip()
        if (end.getInt(0) != END || end.getShort(20).toInt() != 0) return null
        val entries = end.getShort(10).toInt() and 0xFFFF
        val size = end.getInt(12).toLong() and 0xFFFFFFFFL
        val offset = end.getInt(16).toLong() and 0xFFFFFFFFL
        if (entries == 0xFFFF || size == 0xFFFFFFFFL || offset == 0xFFFFFFFFL || offset + size != len - 22) return null
        Directory(offset, size, entries)
    }

    /** Input deflated per chunk, on every core; the app's IR is ~20 MB, ~150 ms on one. */
    internal const val CHUNK = 1 shl 20

    /**
     * [data] as one raw deflate stream, its [CHUNK]s compressed on every core:
     * each but the last ends in a full flush (byte-aligned, no back-references
     * across it), so the parts concatenated are one valid stream — pigz's
     * construction. The output depends only on [data], never on the thread count.
     */
    internal fun deflate(data: ByteArray): ByteArray {
        val parts = deflateParts(Data.of(data))
        val out = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) { System.arraycopy(p, 0, out, at, p.size); at += p.size }
        return out
    }

    /** [deflate] of [data] in slices, as the compressed parts in order (written one after another, never joined). */
    internal fun deflateParts(data: Data): List<ByteArray> {
        val chunks = ((data.size + CHUNK - 1) / CHUNK).toInt()
        if (chunks <= 1) return listOf(deflateChunk(data.parts, last = true))
        return java.util.stream.IntStream.range(0, chunks).parallel().mapToObj { i ->
            val from = i.toLong() * CHUNK
            deflateChunk(data.range(from, minOf(data.size, from + CHUNK) - from), last = i == chunks - 1)
        }.toList()
    }

    private fun deflateChunk(input: List<Data.Part>, last: Boolean): ByteArray {
        val d = Deflater(Deflater.BEST_SPEED, true)
        try {
            val out = java.io.ByteArrayOutputStream(input.sumOf { it.length } / 4 + 64)
            val buf = ByteArray(64 * 1024)
            // Every slice but the chunk's last in as it comes; the last finishes or flushes the chunk.
            for (k in 0 until input.size - 1) {
                d.setInput(input[k].array, input[k].from, input[k].length)
                while (!d.needsInput()) out.write(buf, 0, d.deflate(buf, 0, buf.size, Deflater.NO_FLUSH))
            }
            input.lastOrNull()?.let { d.setInput(it.array, it.from, it.length) }
            if (last) {
                d.finish()
                while (!d.finished()) out.write(buf, 0, d.deflate(buf))
            } else {
                // FULL_FLUSH until a call leaves the buffer not full: then all input is out, aligned.
                while (true) {
                    val n = d.deflate(buf, 0, buf.size, Deflater.FULL_FLUSH)
                    out.write(buf, 0, n)
                    if (n < buf.size && d.needsInput()) break
                }
            }
            return out.toByteArray()
        } finally {
            d.end()
        }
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

    /** Now, as a zip entry's MS-DOS time and date. */
    private fun dosNow(): Pair<Short, Short> {
        val t = java.time.LocalDateTime.now()
        val time = (t.hour shl 11) or (t.minute shl 5) or (t.second / 2)
        val date = ((t.year - 1980).coerceAtLeast(0) shl 9) or (t.monthValue shl 5) or t.dayOfMonth
        return time.toShort() to date.toShort()
    }
}
