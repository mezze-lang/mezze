package com.mezze.language.stdlib

import com.mezze.language.ast.TypeSharing
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import java.util.concurrent.ConcurrentHashMap

/** Where one named section of a [SnapshotContainer] lies, relative to the end of its index. */
@Serializable
data class SnapshotSection(val offset: Long, val length: Int)

/** The front of a snapshot file: its format, the schema it was written for, and where each section is. */
@Serializable
data class SnapshotIndex(
    val format: Int,
    /** Fingerprint of the serialization schema the writer used; the reader that knows the types compares it. */
    val schema: String,
    val sections: Map<String, SnapshotSection>,
)

/**
 * The file is not in the layout this reader reads — an older single-document
 * snapshot, or not a snapshot at all. Raised so a stale snapshot is refused by
 * name instead of being read as something it is not.
 */
class SnapshotLayoutException(message: String) : RuntimeException(message)

/**
 * A precompiled-stdlib snapshot: named sections, each independently decodable,
 * behind an index at the front.
 *
 * ```
 * magic (8)  index length (4, big endian)  index (CBOR)  section bytes ...
 * ```
 *
 * Every section is written with its OWN type-sharing scope
 * ([com.mezze.language.ast.TypeSharing]) — a shared type is numbered by its
 * place in the stream, so a section is decodable alone only if the numbering
 * starts and ends with it. That is what lets a run decode the modules it
 * touches and none of the rest: the file was one document before, and reading
 * any part of it meant reading all of it.
 *
 * Sections are decoded where they are used ([decode]); the file's bytes are
 * read once.
 */
class SnapshotContainer private constructor(
    /** The whole file, allocated at its full size; [filled] bytes of it are in. Empty where [reopen] reads each section. */
    private val bytes: ByteArray,
    private val dataStart: Int,
    val index: SnapshotIndex,
    filled: Int,
    /**
     * The file from its start, again, where reading part of it costs only that part ([openSeekable]): each
     * section is then read when asked for, and the file is never held whole.
     */
    private val reopen: (() -> java.io.InputStream)? = null,
) {
    private val fillLock = Object()
    @Volatile private var filled: Int = filled
    @Volatile private var failure: Throwable? = null

    val names: Set<String> get() = index.sections.keys

    fun has(name: String): Boolean = name in index.sections

    /** Block until the first [upTo] bytes of the file are in. */
    private fun awaitFilled(upTo: Int) {
        if (filled >= upTo) return
        synchronized(fillLock) {
            while (filled < upTo) {
                failure?.let { throw SnapshotLayoutException("the snapshot could not be read: ${it.message}") }
                fillLock.wait()
            }
        }
    }

    /** Wait for the whole file — what a build that keeps everything it decodes does before it starts. */
    fun awaitAll() { if (reopen == null) awaitFilled(bytes.size) }

    /** The bytes of section [name]; throws when there is none, which is a writer/reader disagreement. */
    fun bytesOf(name: String): ByteArray {
        val s = index.sections[name] ?: throw SnapshotLayoutException("the snapshot has no section '$name'")
        val from = dataStart + s.offset.toInt()
        reopen?.let { open ->
            return open().use { stream ->
                var skipped = 0L
                while (skipped < from) {
                    val n = stream.skip(from - skipped)
                    if (n <= 0) throw SnapshotLayoutException("the snapshot is shorter than its index says")
                    skipped += n
                }
                ByteArray(s.length).also { readFully(stream, it, 0) }
            }
        }
        awaitFilled(from + s.length)
        return bytes.copyOfRange(from, from + s.length)
    }

    /** Fill the rest of the file from [stream], publishing progress, so a reader waits only for the section it asks for. */
    private fun fillFrom(stream: java.io.InputStream, from: Int) {
        try {
            var at = from
            while (at < bytes.size) {
                val n = stream.read(bytes, at, minOf(1 shl 18, bytes.size - at))
                if (n < 0) throw java.io.EOFException("the snapshot is shorter than its index says")
                at += n
                synchronized(fillLock) { filled = at; fillLock.notifyAll() }
            }
        } catch (t: Throwable) {
            synchronized(fillLock) { failure = t; fillLock.notifyAll() }
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
    }

    /** Decode section [name] as [serializer] says, in a type-sharing scope of its own. */
    @OptIn(ExperimentalSerializationApi::class)
    fun <T> decode(name: String, serializer: KSerializer<T>): T {
        val raw = bytesOf(name)
        decoded.merge(name, 1, Int::plus)
        return TypeSharing.read { cbor.decodeFromByteArray(serializer, raw) }
    }

    companion object {
        /** The layout version this build reads and writes. Bump it with any change to the layout itself. */
        const val FORMAT = 2
        private val MAGIC = "MZSNAP\u0002\n".toByteArray(Charsets.ISO_8859_1)

        @OptIn(ExperimentalSerializationApi::class)
        private val cbor: Cbor = Cbor { ignoreUnknownKeys = true }

        /**
         * Every decode since the last [resetDecodeLog], by section name. For tests:
         * "this run decoded no lowered functions" is a statement about this log, not
         * about how long anything took.
         */
        private val decoded = ConcurrentHashMap<String, Int>()
        fun decodeLog(): Map<String, Int> = HashMap(decoded)
        fun resetDecodeLog() = decoded.clear()

        /** Read the index of [bytes]; the sections stay undecoded. */
        @OptIn(ExperimentalSerializationApi::class)
        fun parse(bytes: ByteArray): SnapshotContainer {
            if (bytes.size < MAGIC.size + 4 || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw SnapshotLayoutException(
                    "not a sectioned stdlib snapshot (an older single-document snapshot, or another file)"
                )
            }
            val len = ((bytes[8].toInt() and 0xff) shl 24) or ((bytes[9].toInt() and 0xff) shl 16) or
                ((bytes[10].toInt() and 0xff) shl 8) or (bytes[11].toInt() and 0xff)
            if (len < 0 || 12 + len > bytes.size) throw SnapshotLayoutException("the snapshot's index is cut off")
            val index = cbor.decodeFromByteArray(SnapshotIndex.serializer(), bytes.copyOfRange(12, 12 + len))
            if (index.format != FORMAT) {
                throw SnapshotLayoutException("snapshot layout ${index.format}, this reader reads layout $FORMAT")
            }
            return SnapshotContainer(bytes, 12 + len, index, bytes.size)
        }

        /**
         * Read the front of the file from [stream] — magic and index — and return at
         * once; a background thread reads the rest, and a section waits for its own
         * bytes only. The jar inflates the whole entry (about 50 MB), and a run that
         * needs the index and a few modules has no reason to wait for it.
         */
        @OptIn(ExperimentalSerializationApi::class)
        fun open(stream: java.io.InputStream): SnapshotContainer {
            val head = ByteArray(12)
            readFully(stream, head, 0)
            if (!head.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                stream.close()
                throw SnapshotLayoutException(
                    "not a sectioned stdlib snapshot (an older single-document snapshot, or another file)"
                )
            }
            val len = ((head[8].toInt() and 0xff) shl 24) or ((head[9].toInt() and 0xff) shl 16) or
                ((head[10].toInt() and 0xff) shl 8) or (head[11].toInt() and 0xff)
            if (len < 0 || len > (1 shl 28)) throw SnapshotLayoutException("the snapshot's index is cut off")
            val indexBytes = ByteArray(len)
            readFully(stream, indexBytes, 0)
            val index = cbor.decodeFromByteArray(SnapshotIndex.serializer(), indexBytes)
            if (index.format != FORMAT) {
                stream.close()
                throw SnapshotLayoutException("snapshot layout ${index.format}, this reader reads layout $FORMAT")
            }
            val dataStart = 12 + len
            val total = dataStart + index.sections.values.sumOf { it.length.toLong() }
            if (total > Int.MAX_VALUE) throw SnapshotLayoutException("the snapshot is over 2 GB")
            val buffer = ByteArray(total.toInt())
            System.arraycopy(head, 0, buffer, 0, 12)
            System.arraycopy(indexBytes, 0, buffer, 12, len)
            val c = SnapshotContainer(buffer, dataStart, index, dataStart)
            Thread({ c.fillFrom(stream, dataStart) }, "stdlib-snapshot-reader").also { it.isDaemon = true; it.start() }
            return c
        }

        /**
         * Read the front of the file from [stream] — magic and index — and nothing more: each section is read
         * from [reopen] when asked for. For a file whose bytes are already in memory, as a native image's
         * resources are: copying it whole put ~56 MB in the young generation of every run, which its first
         * collection then copied again into the old one. MEASURED: the native `mez check`'s first pause was
         * its longest, 125–200 ms.
         */
        @OptIn(ExperimentalSerializationApi::class)
        fun openSeekable(stream: java.io.InputStream, reopen: () -> java.io.InputStream): SnapshotContainer = stream.use {
            val head = ByteArray(12)
            readFully(stream, head, 0)
            if (!head.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw SnapshotLayoutException(
                    "not a sectioned stdlib snapshot (an older single-document snapshot, or another file)"
                )
            }
            val len = ((head[8].toInt() and 0xff) shl 24) or ((head[9].toInt() and 0xff) shl 16) or
                ((head[10].toInt() and 0xff) shl 8) or (head[11].toInt() and 0xff)
            if (len < 0 || len > (1 shl 28)) throw SnapshotLayoutException("the snapshot's index is cut off")
            val indexBytes = ByteArray(len)
            readFully(stream, indexBytes, 0)
            val index = cbor.decodeFromByteArray(SnapshotIndex.serializer(), indexBytes)
            if (index.format != FORMAT) throw SnapshotLayoutException("snapshot layout ${index.format}, this reader reads layout $FORMAT")
            SnapshotContainer(ByteArray(0), 12 + len, index, 0, reopen)
        }

        private fun readFully(stream: java.io.InputStream, into: ByteArray, from: Int) {
            var at = from
            while (at < into.size) {
                val n = stream.read(into, at, into.size - at)
                if (n < 0) throw SnapshotLayoutException("the snapshot is cut off")
                at += n
            }
        }

        /** Section [value] as [serializer] writes it, in a type-sharing scope of its own. */
        @OptIn(ExperimentalSerializationApi::class)
        fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray =
            TypeSharing.write { cbor.encodeToByteArray(serializer, value) }

        /** The file: [sections] in the order given, behind their index. */
        @OptIn(ExperimentalSerializationApi::class)
        fun assemble(schema: String, sections: Map<String, ByteArray>): ByteArray {
            var offset = 0L
            val placed = LinkedHashMap<String, SnapshotSection>()
            for ((name, data) in sections) {
                placed[name] = SnapshotSection(offset, data.size)
                offset += data.size
            }
            val index = cbor.encodeToByteArray(SnapshotIndex.serializer(), SnapshotIndex(FORMAT, schema, placed))
            val out = java.io.ByteArrayOutputStream(12 + index.size + offset.toInt())
            out.write(MAGIC)
            out.write(byteArrayOf((index.size ushr 24).toByte(), (index.size ushr 16).toByte(), (index.size ushr 8).toByte(), index.size.toByte()))
            out.write(index)
            for (data in sections.values) out.write(data)
            return out.toByteArray()
        }
    }
}

/**
 * The one copy of the snapshot file's bytes in a process, read on first ask.
 *
 * [StdlibRuntimeData] (the interpreter's side) and the compiler's
 * `StdlibSnapshotData` both read sections of it, so the file is read once, not
 * once each. Reading is the one cost that is paid whole — the jar inflates it
 * entire — so [preload] lets a process start it on another thread before anyone
 * asks.
 */
object StdlibSnapshotFile {
    const val RESOURCE_PATH = "META-INF/mezze/stdlib-snapshot.cbor"
    const val FINGERPRINT_RESOURCE_PATH = "META-INF/mezze/stdlib-snapshot.fp"

    private val lock = Any()
    @Volatile private var cached: SnapshotContainer? = null

    /** Whether the file is on the class path at all (without reading it). */
    val bundled: Boolean get() = StdlibSnapshotFile::class.java.classLoader.getResource(RESOURCE_PATH) != null

    /** The sibling schema fingerprint of the build that wrote the file, if bundled. */
    fun storedFingerprint(): String? =
        StdlibSnapshotFile::class.java.classLoader.getResourceAsStream(FINGERPRINT_RESOURCE_PATH)
            ?.use { String(it.readBytes(), Charsets.UTF_8).trim() }

    /**
     * The file's sections, or null when no snapshot is bundled. Returns once the
     * index is read; the rest of the file arrives while the caller works. A
     * snapshot in another layout throws [SnapshotLayoutException]: it is not read
     * as this one.
     */
    fun container(): SnapshotContainer? {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val loader = StdlibSnapshotFile::class.java.classLoader
            val stream = loader.getResourceAsStream(RESOURCE_PATH) ?: return null
            // A resource already in memory (a native image's) is read a section at a time, never copied whole.
            val opened = if (stream is java.io.ByteArrayInputStream)
                SnapshotContainer.openSeekable(stream) { loader.getResourceAsStream(RESOURCE_PATH) ?: throw SnapshotLayoutException("the snapshot is no longer there") }
            else SnapshotContainer.open(stream)
            cached = opened
            return opened
        }
    }

    /** Start reading the file now, so it is arriving by the time the first section is asked for. */
    fun preload() {
        if (cached != null || !bundled) return
        try { container() } catch (_: Throwable) { /* whoever asks for it gets the failure */ }
    }

    /** Forget the bytes (a native-image build, which has decoded everything it keeps, must not carry the file). */
    fun release() {
        synchronized(lock) { cached = null }
    }
}
