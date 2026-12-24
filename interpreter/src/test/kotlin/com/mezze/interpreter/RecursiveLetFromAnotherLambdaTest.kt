package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A recursive local function that CAPTURES something, used from inside ANOTHER lambda (2026-12-24: a
 * parallelops kernel crashed the compiler, `[BDSL] compile failed ... reason=emit-crash`, and so did the
 * Dec 18 launcher). The lowering re-created the closure at every reference from a lambda, with the
 * enclosing lambda's capture slots standing for the recursive function's own — right only inside the
 * function's OWN body. Inside `f` those slots are f's (here: none), so the emitter indexed an empty frame.
 */
class RecursiveLetFromAnotherLambdaTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(src: String): Any = MezzeTestHelper.run(src.trimIndent() + "\n")

    @Test fun `called in tail position of another lambda`() = assertEquals(3L * (49L * 50 / 2), run("""
        let thrice = { f } -> f {} + f {} + f {}
        let main = {} -> do
          let n = 50
          let go = { i, acc } -> if i >= n then acc else go { i = i + 1, acc = acc + i }
          let f = {} -> go { i = 0, acc = 0 }
          thrice { f = f }
        main {}
    """))

    @Test fun `called in non-tail position of another lambda`() = assertEquals(49L * 50 / 2 + 1, run("""
        let once = { f } -> f {}
        let main = {} -> do
          let n = 50
          let go = { i, acc } -> if i >= n then acc else go { i = i + 1, acc = acc + i }
          let f = {} -> go { i = 0, acc = 0 } + 1
          once { f = f }
        main {}
    """))

    @Test fun `passed as a value from another lambda`() = assertEquals(10L, run("""
        let apply = { g, x } -> g { i = x, acc = 0 }
        let main = {} -> do
          let n = 5
          let go = { i, acc } -> if i >= n then acc else go { i = i + 1, acc = acc + i }
          let f = {} -> apply { g = go, x = 0 }
          f {}
        main {}
    """))

    @Test fun `still recursive inside its own body, still called directly`() = assertEquals(49L * 50 / 2, run("""
        let main = {} -> do
          let n = 50
          let go = { i, acc } -> if i >= n then acc else go { i = i + 1, acc = acc + i }
          go { i = 0, acc = 0 }
        main {}
    """))
}
