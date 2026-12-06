package com.mezze.language.ast

import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.HashIntern
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class HashInternTest {
    private fun raw(i: Int): ByteArray = MessageDigest.getInstance("SHA-512").digest("h$i".toByteArray())
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `a build reads each hash into one object, spelled as its bytes`() {
        HashIntern.open()
        try {
            // Enough to grow every stripe's table more than once.
            val firsts = (0 until 20_000).map { HashIntern.of(raw(it), 0, 64) }
            for (i in 0 until 20_000) {
                val b = raw(i)
                assertEquals(Hash(hex(b)), firsts[i])
                assertSame(firsts[i], HashIntern.of(b, 0, 64))
                assertSame(firsts[i], HashIntern.of(hex(b)))
            }
            // A slice of a larger array, as a decoder reads it.
            val framed = byteArrayOf(9, 9) + raw(7) + byteArrayOf(9)
            assertSame(firsts[7], HashIntern.of(framed, 2, 64))
            // Text that is not lowercase hex is not raw bytes: kept as written.
            assertEquals("ABCD", HashIntern.of("ABCD").hex)
        } finally {
            HashIntern.close()
        }
    }

    @Test
    fun `outside a build nothing is kept`() {
        HashIntern.close()
        val b = raw(1)
        val a = HashIntern.of(b, 0, 64)
        assertEquals(a, HashIntern.of(b, 0, 64))
        assertNotSame(a, HashIntern.of(b, 0, 64))
    }
}
