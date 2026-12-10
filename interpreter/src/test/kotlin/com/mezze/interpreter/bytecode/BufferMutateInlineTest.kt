package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `buffer::clear` AND `buffer::write_byte` TAKE AN INLINE OPERATION, and the
 * route is asserted because the answer cannot tell the routes apart — the same
 * reason `ContainerSizeInlineTest` exists for the read-only pair.
 *
 * WHY THESE TWO. `buffer::size` and `buffer::is_empty` moved 16.7x and 19.6x by
 * leaving the record-ABI route (`@TruffleBoundary` + a per-call `MezzeRecord` +
 * a string-keyed `HANDLERS` lookup). These two were still on it. PERF-LOG used
 * to say of exactly these rows "the boundary is not what these rows pay",
 * inferring it from a field read at 6.9 ns sitting beside a real write at 12 —
 * and the A/B refuted it, because 94% of what `size` paid WAS the route. So
 * that row was evidence that `write_byte` pays the route too, on top of its own
 * work.
 *
 * WHAT IS DIFFERENT FROM THE READ-ONLY PAIR, and what these tests are therefore
 * for: these MUTATE. The buffer is the first mutable container to reach any of
 * these operations, and `write_byte` can GROW, which is an `Arrays.copyOf`.
 * Growth stays behind a boundary on purpose — PERF-LOG records a string change
 * that had to keep its boundary because the partially-evaluated formulation
 * pulled a bounds-check FAILURE path into the image and failed the analysis —
 * so the cases below have to cross the capacity, not just sit inside it.
 *
 * The arithmetic below is on ONE LINE each, deliberately: a continuation line
 * that STARTS with an operator does not parse — "Expected 'effect' but got '+'"
 * — because the newline has already ended the expression. Three of these cases
 * were written wrapped and all three failed that way.
 *
 * A MezzeBuffer's "functional" API returns the object it was handed, so these
 * never hold a before and an after of the same buffer at once: that compares an
 * object with itself. Each case folds what it checks into one value.
 */
class BufferMutateInlineTest {

    private val emitted = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        BytecodeCompiler.FUSED_EMITS.set(emitted)
    }

    @org.junit.jupiter.api.AfterEach
    fun tearDown() {
        BytecodeCompiler.FUSED_EMITS.remove()
    }

    private fun emitsFor(prefix: String): List<String> =
        emitted.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }

    @Test
    fun `write_byte reaches the inline operation`() {
        assertEquals(2L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            let b1 = buffer::write_byte { buf = buffer::new { capacity = 8 }, b = 65 }
            let b2 = buffer::write_byte { buf = b1, b = 66 }
            buffer::size { buf = b2 }
            """.trimIndent()
        ))
        assertTrue("__native_buffer_write_byte" in emitsFor("inline-buffer-write-byte:"),
            "buffer::write_byte did not reach InlineBufferWriteByte: $emitted")
    }

    @Test
    fun `clear reaches the inline operation`() {
        assertEquals(100L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            let w = buffer::write_byte { buf = buffer::new { capacity = 4 }, b = 7 }
            let c = buffer::clear { buf = w }
            buffer::size { buf = c } + (if buffer::is_empty { buf = c } then 100 else 0)
            """.trimIndent()
        ))
        assertTrue("__native_buffer_clear" in emitsFor("inline-buffer-clear:"),
            "buffer::clear did not reach InlineBufferClear: $emitted")
    }

    /**
     * THE BYTES ARE THE ONES THAT WERE WRITTEN, which the route change could
     * break without changing any count: the fast path stores at `position` and
     * increments, so an off-by-one would still give the right SIZE.
     */
    @Test
    fun `the bytes written come back in order`() {
        // 65, 66, 67 read back positionally: 65*10000 + 66*100 + 67.
        assertEquals(656667L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            use std::collections::bytes
            use std::option
            let at = { bs, i } -> option::get_or { opt = bytes::get { b = bs, i = i }, def = -1 }
            let b1 = buffer::write_byte { buf = buffer::new { capacity = 8 }, b = 65 }
            let b2 = buffer::write_byte { buf = b1, b = 66 }
            let b3 = buffer::write_byte { buf = b2, b = 67 }
            let bs = buffer::to_bytes { buf = b3 }
            at { bs = bs, i = 0 } * 10000 + at { bs = bs, i = 1 } * 100 + at { bs = bs, i = 2 }
            """.trimIndent()
        ))
    }

    /**
     * PAST THE CAPACITY, so the boundaried growth path runs and the inline fast
     * path's `hasRoom` guard is the thing deciding between them. A buffer of
     * capacity 2 taking four bytes grows at least once; all four must survive
     * it, in order, which is what an `Arrays.copyOf` of the wrong length or a
     * stale `position` would lose.
     */
    @Test
    fun `writing past the capacity grows and keeps every byte`() {
        // 1, 2, 3, 4 positionally, plus the size: 1020304 + 4.
        assertEquals(1020308L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            use std::collections::bytes
            use std::option
            let at = { bs, i } -> option::get_or { opt = bytes::get { b = bs, i = i }, def = -1 }
            let b1 = buffer::write_byte { buf = buffer::new { capacity = 2 }, b = 1 }
            let b2 = buffer::write_byte { buf = b1, b = 2 }
            let b3 = buffer::write_byte { buf = b2, b = 3 }
            let b4 = buffer::write_byte { buf = b3, b = 4 }
            let bs = buffer::to_bytes { buf = b4 }
            at { bs = bs, i = 0 } * 1000000 + at { bs = bs, i = 1 } * 10000 + at { bs = bs, i = 2 } * 100 + at { bs = bs, i = 3 } + bytes::size { b = bs }
            """.trimIndent()
        ))
    }

    /**
     * A ZERO-CAPACITY BUFFER, where the fast path can never be taken and the
     * first write has to grow from nothing. `Math.max(data.length * 2, needed)`
     * is 0 for an empty array, so this is the case that would expose an
     * ensureCapacity that doubles without a floor.
     */
    @Test
    fun `writing to a zero capacity buffer grows from nothing`() {
        // the one byte, times ten, plus the size: 9*10 + 1.
        assertEquals(91L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            use std::collections::bytes
            use std::option
            let w = buffer::write_byte { buf = buffer::new { capacity = 0 }, b = 9 }
            let bs = buffer::to_bytes { buf = w }
            option::get_or { opt = bytes::get { b = bs, i = 0 }, def = -1 } * 10 + bytes::size { b = bs }
            """.trimIndent()
        ))
    }

    /**
     * AND CLEAR THEN WRITE REUSES THE BUFFER, which is what `clear` is for: the
     * position goes back to zero and the next write lands at the start, so the
     * old bytes are not visible even though they are still in the array. The
     * fill that used to zero the whole capacity was deleted for 15.2x precisely
     * because nothing can see them; this is the case that says so.
     */
    @Test
    fun `clear then write starts again at the beginning`() {
        // byte 0 is the NEW 5 (not the old 1), the size is 1, and index 1 is
        // past the end even though the old 2 is still sitting in the array:
        // 5*100 + 1*10 + 1.
        assertEquals(511L, MezzeTestHelper.run(
            """
            use std::collections::buffer
            use std::collections::bytes
            use std::option
            let at = { bs, i } -> option::get_or { opt = bytes::get { b = bs, i = i }, def = -1 }
            let b1 = buffer::write_byte { buf = buffer::new { capacity = 4 }, b = 1 }
            let b2 = buffer::write_byte { buf = b1, b = 2 }
            let c = buffer::clear { buf = b2 }
            let w = buffer::write_byte { buf = c, b = 5 }
            let bs = buffer::to_bytes { buf = w }
            at { bs = bs, i = 0 } * 100 + bytes::size { b = bs } * 10 + (if at { bs = bs, i = 1 } == -1 then 1 else 0)
            """.trimIndent()
        ))
    }
}
