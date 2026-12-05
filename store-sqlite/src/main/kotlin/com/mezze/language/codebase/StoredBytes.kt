package com.mezze.language.codebase

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * How the SQLite store keeps serialized trees: compressed, each value saying how.
 *
 * A typed tree is almost all repeated text, not data. Every node carries the
 * full class name of its type (`com.mezze.language.ast.MezzeType.RecordType`),
 * every field its name, every hash 128 hex characters, every location its file
 * path — it compresses two- to threefold.
 *
 * Each value starts with a tag naming its codec ([TAG], then [RAW] or
 * [DEFLATE]), so a reader never guesses and another codec can be added without
 * a new schema. A value without one is deflate, as every store wrote before the
 * tag: still read, never written. A value under [SMALL] bytes is kept as it is:
 * there is nothing for a codec to find in it.
 *
 * Deflate, for now. MEASURED on the stores of the 101- and 401-module bench
 * (JVM, warm): zstd(3) (aircompressor, pure Java) packs as well or better
 * (1.94x against 2.01x on a lowered declaration, 2.3-2.9x against 2.0-2.6x on
 * trees, records and interfaces) and decodes 1.6-2.2x faster (433 against 264
 * MB/s on lowered declarations); LZ4 decodes at 3-8 GB/s but saves only a third.
 * Neither ships yet: aircompressor reads memory through sun.misc.Unsafe, which
 * JDK 25 announces on stderr in every JVM `mez` (and every test that compares
 * output), and lz4-java's pure-Java codec is a separate decision. The tag is
 * what lets either come in later without a schema bump.
 *
 * A storage concern of this backend only: callers put and get the serialized
 * bytes, and nothing above the store knows.
 */
internal object StoredBytes {
    // One per thread, reset between uses: a deflater's native state is ~256 KB,
    // and a build packs one per function it stores.
    private val deflaters = ThreadLocal.withInitial { Deflater(Deflater.BEST_SPEED) }
    private val inflaters = ThreadLocal.withInitial { Inflater() }

    /** Below this many bytes a value is kept as it is. */
    private const val SMALL = 96

    /** First byte of a tagged value. A zlib stream starts 0x78 (deflate, 32 KB window), so this is never one. */
    private const val TAG: Byte = 0x5A
    private const val RAW: Byte = 0
    private const val DEFLATE: Byte = 1

    fun pack(bytes: ByteArray?): ByteArray? {
        if (bytes == null) return null
        if (bytes.size < SMALL) return tagged(RAW, bytes, bytes.size)
        val deflater = deflaters.get()
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream(bytes.size / 4 + 64)
            out.write(TAG.toInt()); out.write(DEFLATE.toInt())
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        } finally {
            deflater.reset()
        }
    }

    fun unpack(bytes: ByteArray?): ByteArray? {
        if (bytes == null) return null
        if (bytes.size >= 2 && bytes[0] == TAG) return when (bytes[1]) {
            RAW -> bytes.copyOfRange(2, bytes.size)
            DEFLATE -> inflate(bytes, 2)
            else -> error("a stored blob names a codec this build does not know (${bytes[1]}); delete .mez/store")
        }
        return inflate(bytes, 0)
    }

    private fun tagged(codec: Byte, bytes: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size + 2)
        out[0] = TAG; out[1] = codec
        System.arraycopy(bytes, 0, out, 2, size)
        return out
    }

    /** [bytes] from [from] on, deflated. */
    private fun inflate(bytes: ByteArray, from: Int): ByteArray {
        val inflater = inflaters.get()
        try {
            inflater.setInput(bytes, from, bytes.size - from)
            val out = ByteArrayOutputStream(bytes.size * 8)
            val buf = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    error("a stored blob is truncated or not deflated (${bytes.size} bytes)")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.reset()
        }
    }
}
