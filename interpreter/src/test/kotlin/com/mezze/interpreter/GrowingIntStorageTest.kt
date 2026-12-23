package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * THE GROWING Int in the collections (step 6, 2026-12-21). An Int collection is stored unboxed — LongSeqStorage,
 * MezzeLongCons, LongTrieMapStorage, LongTrieSetStorage — so a value past 64 bits must move the collection to
 * its general storage, not fail a `(Long)` cast. And a grown result that fits again is a Long (BigInts.norm),
 * so `(int_max + 1) - 1` and `int_max` are the same element, the same key.
 */
class GrowingIntStorageTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val max = "9223372036854775807"
    private val big = "($max + 1)"

    private fun run(uses: String, body: String): Any =
        MezzeTestHelper.run("use std::int\n$uses\n\n$body\n")

    @Test fun `a seq holding a grown Int`() =
        assertEquals("9223372036854775808",
            run("use std::collections::seq", "int::to_str { n = seq::sum { xs = seq::map { xs = [1, 2, 3], f = { x } -> if x == 2 then $big else 0 } } }"))

    @Test fun `appending a grown Int to an Int seq`() =
        assertEquals("9223372036854775811",
            run("use std::collections::seq", "int::to_str { n = seq::sum { xs = seq::push { xs = [1, 2], x = $big } } }"))

    @Test fun `a list holding a grown Int`() =
        assertEquals("9223372036854775809",
            run("use std::collections::seq\nuse std::collections::list", "int::to_str { n = list::sum { xs = list::from_seq { xs = [1, $big] } } }"))

    @Test fun `a grown Int as a map value`() =
        assertEquals("9223372036854775808",
            run("use std::collections::map", "int::to_str { n = map::sum_values { m = map::insert { m = map::of { of = [{ k = 1, v = 2 }] }, k = 1, v = $big } } }"))

    @Test fun `a grown Int as a map key`() =
        assertEquals("7",
            run("use std::collections::map", """match map::get { m = map::insert { m = map::of { of = [{ k = 1, v = 2 }] }, k = $big, v = 7 }, k = $big } is
  Some { val } -> int::to_str { n = val }
  None -> "missing""""))

    @Test fun `a grown result that fits again is the same key`() =
        assertEquals("5",
            run("use std::collections::map", """match map::get { m = map::of { of = [{ k = $max, v = 5 }] }, k = $big - 1 } is
  Some { val } -> int::to_str { n = val }
  None -> "missing""""))

    @Test fun `a set of grown Ints`() =
        assertEquals(true,
            run("use std::collections::set", "set::contains { s = set::insert { s = set::from_seq { xs = [1, 2] }, x = $big }, x = $big } && set::size { s = set::from_seq { xs = [$big, $big, $max] } } == 2"))

    @Test fun `equality across the boundary`() =
        assertEquals(true, run("", "$big - 1 == $max && $big != $max && [$big] == [$big]"))

    // ── operations that walk an Int seq's storage directly ──

    private val mixed = "[3, $big, 0 - $big, 7, $big]"

    @Test fun `sort, min and max over grown Ints`() =
        assertEquals("-9223372036854775808,3,7,9223372036854775808,9223372036854775808|-9223372036854775808|9223372036854775808",
            run("use std::collections::seq", """do
  let xs = $mixed
  let s = seq::sort { xs = xs }
  let shown = seq::fold { xs = s, init = "", f = { acc, x } -> if acc == "" then int::to_str { n = x } else "$(acc),$(int::to_str { n = x })" }
  let lo = match seq::min { xs = xs } is
    Some { val } -> int::to_str { n = val }
    None -> "none"
  let hi = match seq::max { xs = xs } is
    Some { val } -> int::to_str { n = val }
    None -> "none"
  "$(shown)|$(lo)|$(hi)""""))

    @Test fun `contains, index_of, dedup and reverse over grown Ints`() =
        assertEquals(true,
            run("use std::collections::seq", """do
  let xs = $mixed
  seq::contains { xs = xs, x = $big } && seq::index_of { xs = xs, x = $big } == Some { val = 1 } && seq::size { xs = seq::dedup { xs = [3, $big, $big, 7] } } == 3 && seq::get { xs = seq::reverse { xs = xs }, i = 0 } == Some { val = $big }"""))

    /**
     * `seq::get` cast its index to `int` BEFORE the bounds check, so an index past 2^31 wrapped:
     * element 4 294 967 297 of a 2-element seq answered element 1. A grown Int index saturates to
     * Long.MAX_VALUE and is out of range too.
     */
    @Test fun `seq get with an index past 2^31 is None, not a wrapped element`() =
        assertEquals(true, run("use std::collections::seq",
            "seq::get { xs = [10, 20], i = 4294967297 } == None && seq::get { xs = [10, 20], i = $big } == None && seq::get { xs = [10, 20], i = 1 } == Some { val = 20 }"))
}

