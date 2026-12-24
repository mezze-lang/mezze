package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A backwards `bytes_slice` / `bytes_fill_range` / `fill_range` and an out-of-range `bytes_copy` let a Java exception
 * escape the runtime — IllegalArgumentException("4 > 3"), ArrayIndexOutOfBoundsException (2026-12-24, found by
 * mutationops). The slices and fills now behave as their immutable counterparts (clamp; a backwards range is empty)
 * and an out-of-range copy is the program's error, reported as one (as Rust's copy panics).
 */
class MutRangeErrorTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val head = """
        use std::effects::mutation::{ LocalMut, bytes_to_mut, seq_to_mut, bytes_slice, bytes_fill_range, fill_range, bytes_copy, bytes_to_immut }
        use std::collections::bytes
        use std::collections::seq
    """.trimIndent()

    private fun run(body: String): Any = MezzeTestHelper.run("$head\n${body.trimIndent()}\n")

    private fun fails(body: String, op: String) {
        try {
            run(body)
            fail("expected $op to fail")
        } catch (e: Exception) {
            val msg = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            assertTrue(op in msg, "$op: the error does not name the operation: $msg")
            assertTrue("java.lang" !in msg && "IllegalArgument" !in msg && "IndexOutOfBounds" !in msg,
                "$op: a host exception reached the program: $msg")
        }
    }

    private val mb = "bytes_to_mut { bytes = bytes::from_str { s = \"abc\" } }"

    // As the immutable bytes::slice: a range past the end clamps, a backwards one is empty / fills nothing.
    @Test fun `bytes_slice backwards is empty`() = assertEquals(0L, run("perform LocalMut in bytes::size { b = bytes_slice { bytes = $mb, start = 2, end = 1 } }"))
    @Test fun `bytes_slice past the end clamps`() = assertEquals(3L, run("perform LocalMut in bytes::size { b = bytes_slice { bytes = $mb, start = 0, end = 9 } }"))
    @Test fun `bytes_fill_range backwards fills nothing`() = assertEquals(3L, run("""
        perform LocalMut in do
          let b = $mb
          bytes_fill_range { bytes = b, start = 3, end = 1, v = 0 }
          bytes::size { b = bytes_to_immut { bytes = b } }
    """))
    @Test fun `fill_range backwards fills nothing`() = assertEquals(3L, run("""
        perform LocalMut in do
          let s = seq_to_mut { seq = [1, 2, 3] }
          fill_range { seq = s, start = 2, end = 1, v = 9 }
          3
    """))
    // No immutable counterpart, and a silently partial copy hides a bug: out of range is an error, as in Rust.
    @Test fun `bytes_copy past the source is an error`() = fails("""
        perform LocalMut in bytes_copy { dest = bytes_to_mut { bytes = bytes::from_str { s = "abcdef" } }, src = $mb, src_offset = 1, dest_offset = 0, length = 5 }
    """, "bytes_copy")

    @Test fun `in range they still work`() = assertEquals(2L, run("""
        perform LocalMut in do
          let b = $mb
          bytes_fill_range { bytes = b, start = 0, end = 1, v = 120 }
          bytes::size { b = bytes_slice { bytes = b, start = 1, end = 3 } }
    """))
}
