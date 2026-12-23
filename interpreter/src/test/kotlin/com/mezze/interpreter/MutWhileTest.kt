package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The stdlib `while` compiles to a loop at its call site (CompiledWhile, 2026-12-23) instead of performing
 * `Mut.loop`, whose native called `cond` and `body` through an IndirectCallNode (10.4 -> 1.4 ns a step).
 * The op calls each callback with its closure values and then the unit record, picked by closure count
 * (0-3 explicitly, more through an array), so these cover every count, both call positions, zero iterations
 * and nesting — each against a closed-form answer.
 */
class MutWhileTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    private val uses = "use std::effects::mutation::{ LocalMut, int_to_mut, read_int, incr, while, for_range }"

    @Test fun `while sums a counter, non-tail`() = assertEquals(45L, run("""
        $uses
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          let i = int_to_mut { n = 0 }
          while {
            cond = {} -> read_int { n = i } < 10,
            body = {} -> do
              incr { n = acc, delta = read_int { n = i } }
              incr { n = i, delta = 1 },
          }
          read_int { n = acc }
        f {}
    """))

    @Test fun `while in tail position of a helper`() = assertEquals(15L, run("""
        $uses
        let loop_to = { i, acc, n } -> while {
          cond = {} -> read_int { n = i } < n,
          body = {} -> do
            incr { n = i, delta = 1 }
            incr { n = acc, delta = read_int { n = i } },
        }
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          let i = int_to_mut { n = 0 }
          loop_to { i = i, acc = acc, n = 5 }
          read_int { n = acc }
        f {}
    """))

    @Test fun `a false condition runs no iteration`() = assertEquals(0L, run("""
        $uses
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          while { cond = {} -> False, body = {} -> incr { n = acc, delta = 1 } }
          read_int { n = acc }
        f {}
    """))

    // cond captures 1 value, body captures 5: the array branch.
    @Test fun `a body with five captures`() = assertEquals(4L * (1 + 2 + 3 + 4 + 5), run("""
        $uses
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          let left = int_to_mut { n = 4 }
          let a = 1
          let b = 2
          let c = 3
          while {
            cond = {} -> read_int { n = left } > 0,
            body = {} -> do
              incr { n = acc, delta = a + b + c + 4 + 5 }
              incr { n = left, delta = 0 - 1 },
          }
          read_int { n = acc }
        f {}
    """))

    // cond captures nothing but a constant bound inside: a closure count of 0 or 1, and a body with 3.
    @Test fun `a body with three captures`() = assertEquals(3L * 7, run("""
        $uses
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          let left = int_to_mut { n = 3 }
          let k = 7
          while {
            cond = {} -> read_int { n = left } > 0,
            body = {} -> do
              incr { n = acc, delta = k }
              incr { n = left, delta = 0 - 1 },
          }
          read_int { n = acc }
        f {}
    """))

    @Test fun `while nested in a for_range body`() = assertEquals(3L * 4, run("""
        $uses
        let f = {} -> perform LocalMut in do
          let acc = int_to_mut { n = 0 }
          for_range { start = 0, end = 3, step = 1, body = { i } -> do
            let j = int_to_mut { n = 0 }
            while {
              cond = {} -> read_int { n = j } < 4,
              body = {} -> do
                incr { n = acc, delta = 1 }
                incr { n = j, delta = 1 },
            }
          }
          read_int { n = acc }
        f {}
    """))
}
