package com.mezze.language.ast.hashing

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MezzeHashBuilderTest {
    @Test
    fun `a discarding builder takes every append and holds nothing`() {
        val b = MezzeHashBuilder(discard = true)
        b.append("name").appendInt(7).appendLong(9L).appendBoolean(true).append(byteArrayOf(1, 2)).append(MezzeHashBuilder().append("x").build())
        assertFailsWith<IllegalStateException> { b.build() }
    }

    @Test
    fun `a discarding builder does not disturb the next ordinary one`() {
        val expected = MezzeHashBuilder().append("a").appendInt(1).build()
        MezzeHashBuilder(discard = true).append("zzz").appendInt(99)
        assertEquals(expected, MezzeHashBuilder().append("a").appendInt(1).build())
    }
}
