package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `list::span` was `{ take_while, drop_while }`, which called the predicate TWICE on every prefix element — an
 * effectful predicate performed its effect twice (2026-12-23). It is now `take_while`, then the rest by count.
 * Each collection is checked for its split and for how many times the predicate ran: once per prefix element
 * plus the first failure (seq and deque are natives that already did).
 */
class SpanOnceTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    private fun case(mod: String, src: String, param: String, build: String, size: String) = run("""
        use std::collections::seq
        use std::collections::$mod
        use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr }
        let main = {} -> perform LocalMut in do
          let calls = int_to_mut { n = 0 }
          let xs = $build
          let pred = { $param } -> do
            incr { n = calls, delta = 1 }
            $param < 4
          let r = $mod::span { $src = xs, p = pred }
          $size { $src = r.l } * 1000 + $size { $src = r.r } * 10 + read_int { n = calls }
        main {}
    """)

    // 0..9 split at 4: l has 4, r has 6, the predicate ran on 0,1,2,3 and 4 = 5 times.
    @Test fun `seq span`() = assertEquals(4L * 1000 + 6 * 10 + 5,
        case("seq", "xs", "x", "seq::range { start = 0, end = 10 }", "seq::size"))

    @Test fun `list span calls the predicate once per element`() = assertEquals(4L * 1000 + 6 * 10 + 5,
        case("list", "xs", "x", "list::from_seq { xs = seq::range { start = 0, end = 10 } }", "list::size"))

    @Test fun `deque span`() = assertEquals(4L * 1000 + 6 * 10 + 5,
        case("deque", "d", "val", "deque::from_seq { xs = seq::range { start = 0, end = 10 } }", "deque::size"))

    @Test fun `a predicate that never fails keeps everything`() = assertEquals(10L * 1000 + 0 * 10 + 10, run("""
        use std::collections::seq
        let r = seq::span { xs = seq::range { start = 0, end = 10 }, p = { x } -> x >= 0 }
        seq::size { xs = r.l } * 1000 + seq::size { xs = r.r } * 10 + 10
    """))
}
