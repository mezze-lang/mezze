package com.mezze.language.codebase

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.zip.Deflater

/** Stored values say which codec wrote them; what a store wrote before that (deflate) still reads. */
class StoredBytesTest {
    private val tree = ("com.mezze.language.ast.MezzeType.RecordType fields hash " + "ab".repeat(64) + " ").repeat(200).toByteArray()

    @Test
    fun `a value round-trips, tagged with its codec, and a large one is smaller`() {
        val packed = StoredBytes.pack(tree)!!
        assertEquals(0x5A.toByte(), packed[0], "tagged")
        assertEquals(1.toByte(), packed[1], "deflate")
        assertTrue(packed.size * 2 < tree.size, "${packed.size} of ${tree.size}")
        assertArrayEquals(tree, StoredBytes.unpack(packed))
    }

    @Test
    fun `a small value is kept as it is`() {
        val small = "tiny".toByteArray()
        val packed = StoredBytes.pack(small)!!
        assertEquals(0.toByte(), packed[1], "raw")
        assertEquals(small.size + 2, packed.size)
        assertArrayEquals(small, StoredBytes.unpack(packed))
        assertArrayEquals(ByteArray(0), StoredBytes.unpack(StoredBytes.pack(ByteArray(0))))
    }

    @Test
    fun `a value deflated by an earlier store still reads`() {
        val d = Deflater(Deflater.BEST_SPEED)
        d.setInput(tree); d.finish()
        val out = ByteArray(tree.size + 64)
        val n = d.deflate(out); d.end()
        assertArrayEquals(tree, StoredBytes.unpack(out.copyOf(n)))
    }
}
