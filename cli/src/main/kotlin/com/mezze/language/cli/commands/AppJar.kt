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

    /** Where the end-of-central-directory record says the directory is. */
    private class Directory(val offset: Long, val size: Long, val entries: Int)

    /**
     * Write [outputJar] from the template for [runtimeJar] (made if missing, in
     * [templateDir]) and [entries] (name → bytes: stored as they are when
     * [Data.stored], else deflated at the fastest level).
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
                            crc = writeStored(out, data)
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
