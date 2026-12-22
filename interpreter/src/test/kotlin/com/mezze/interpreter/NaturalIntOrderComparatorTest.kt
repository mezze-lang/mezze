package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A sorted container whose comparator IS Int's natural three-way comparison compares natively instead of
 * calling the guest lambda per comparison (2026-12-22, NaturalIntOrder + ElementComparator.NaturalInt). The
 * recognition is structural, so these pin that the order is unchanged — including for grown Ints — and that a
 * type with its OWN Ord (a newtype over Int ordering in reverse) is not mistaken for Int.
 */
class NaturalIntOrderComparatorTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `from_map of Int keys is in ascending order, negatives included`() =
        assertEquals("List(-5, 0, 3, 7, 42)", run("""
            use std::collections::map
            use std::collections::sorted_map
            let f = {} -> do
              let m = map::insert { m = map::insert { m = map::insert { m = map::insert { m = map::insert { m = map::empty {}, k = 7, v = 1 }, k = -5, v = 2 }, k = 42, v = 3 }, k = 0, v = 4 }, k = 3, v = 5 }
              (sorted_map::keys { m = sorted_map::from_map { m = m } }).to_dbg {}
            f {}
        """))

    @Test fun `get and contains on Int keys`() =
        assertEquals(1001L, run("""
            use std::collections::sorted_map
            let f = {} -> do
              let s = sorted_map::insert { m = sorted_map::insert { m = sorted_map::insert { m = sorted_map::empty {}, k = 30, v = 3 }, k = 10, v = 1 }, k = 20, v = 2 }
              let g = match sorted_map::get { m = s, k = 20 } is
                Some { val } -> val
                None -> 0
              let c = if sorted_map::contains_key { m = s, k = 10 } then 10 else 0
              let d = if sorted_map::contains_key { m = s, k = 15 } then 100 else 0
              g * 500 + c + d - 9 + 0
            f {}
        """))

    @Test fun `grown Int keys sort among small ones`() =
        assertEquals("[-100000000000000000000000, 1, 100000000000000000000000]", run("""
            use std::collections::sorted_set
            let f = { big } -> (sorted_set::to_seq { s = sorted_set::add { s = sorted_set::add { s = sorted_set::add { s = sorted_set::empty {}, x = big }, x = 1 }, x = 0 - big } }).to_dbg {}
            f { big = 100000000000000000000000 }
        """))

    @Test fun `a newtype with its own reversed Ord keeps its order`() =
        assertEquals("[3, 2, 1]", run("""
            use std::collections::seq
            use std::collections::sorted_set
            use std::abilities::compare::{ Ord }
            newtype R = Int
            impl Ord for R where {
              lt = { it, r } -> match it is
                R.(a) -> match r is
                  R.(b) -> a > b,
              le = { it, r } -> match it is
                R.(a) -> match r is
                  R.(b) -> a >= b,
              gt = { it, r } -> match it is
                R.(a) -> match r is
                  R.(b) -> a < b,
              ge = { it, r } -> match it is
                R.(a) -> match r is
                  R.(b) -> a <= b
            }
            let f = {} -> do
              let s = sorted_set::add { s = sorted_set::add { s = sorted_set::add { s = sorted_set::empty {}, x = R.(1) }, x = R.(3) }, x = R.(2) }
              (seq::map { xs = sorted_set::to_seq { s = s }, f = { x } -> match x is
                R.(a) -> a }).to_dbg {}
            f {}
        """))
}
