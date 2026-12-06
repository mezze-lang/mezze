package com.mezze.language.typechecker.compiler

import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A chunk is deflated as its elements come, never joined: what makes that safe is
 * that the bytes are those of the elements deflated joined — a kept chunk and a
 * chunk deflated again must be interchangeable, whichever way each was made.
 */
class JarChunksTest {

    private fun elements(seed: Long): List<ByteArray> {
        val r = java.util.Random(seed)
        val words = listOf("fold", "map", "Int", "record", "let", "match", "\u0000\u0001", "hash")
        // Sizes from nothing to past the deflater's 64 KB output buffer; compressible, as IR is.
        return listOf(0, 1, 7, 300, 5000, 70_000, 2, 140_000, 33).map { n ->
            val out = java.io.ByteArrayOutputStream(n)
            while (out.size() < n) { val w = words[r.nextInt(words.size)].toByteArray(); out.write(w, 0, minOf(w.size, n - out.size())); if (r.nextInt(9) == 0 && out.size() < n) out.write(r.nextInt(256)) }
            out.toByteArray()
        }
    }

    private fun hashes(n: Int) = List(n) { i -> Hash("00" + "%062x".format(i)) }

    @Test
    fun `a chunk deflated element by element is the chunk deflated joined`() {
        for (seed in 1L..4L) {
            val es = elements(seed)
            val hs = hashes(es.size)
            val digests = es.map { FinalPrograms.digestOf(it) }
            val none = arrayOfNulls<JarChunks.Kept>(JarChunks.COUNT)
            val streamed = JarChunks.pack(es.size, { hs[it] }, { digests[it] }, { a, b, each -> for (i in a until b) each(es[i]) }, none)!!
            val joined = JarChunks.pack(es.size, { hs[it] }, { digests[it] }, { a, b, each ->
                val out = java.io.ByteArrayOutputStream(); for (i in a until b) out.write(es[i]); each(out.toByteArray())
            }, none)!!
            assertEquals(1, streamed.chunks.size)
            assertEquals(joined.crc, streamed.crc)
            assertEquals(joined.size, streamed.size)
            assertEquals(joined.parts.size, streamed.parts.size)
            for (i in joined.parts.indices) assertArrayEquals(joined.parts[i], streamed.parts[i], "seed $seed part $i")
            // And it is the elements: the stream inflates to them, behind and before the list's two bytes.
            val inflater = java.util.zip.Inflater(true)
            inflater.setInput(streamed.parts.fold(ByteArray(0)) { a, b -> a + b })
            val back = ByteArray(streamed.size.toInt())
            var at = 0
            while (at < back.size && !inflater.finished()) at += inflater.inflate(back, at, back.size - at)
            inflater.end()
            assertArrayEquals(byteArrayOf(0x9F.toByte()) + es.fold(ByteArray(0)) { a, b -> a + b } + byteArrayOf(0xFF.toByte()), back)
        }
    }
}
