package com.mezze.interpreter

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * VALUES for effect operations that TAKE ARGUMENTS, through the handler's trampoline.
 *
 * Two caches went into `TrampolineRootNode` on 2026-12-18 and both remember something
 * PER RECORD SHAPE: whether a one-parameter callee's record names the parameter, and —
 * for the argument unpack — the storage location of each field, now read off the cached
 * shape (`MezzeRecord.getFieldKnownShape`). `bench/cases/effectsurface` kernels 20-22
 * hold the speed (one argument 9 950 -> ~1 730 ps). These hold the part a bench cannot:
 * a per-shape cache that answered for the WRONG shape would hand a callee another call
 * site's fields, and that is a wrong VALUE, never an error.
 *
 * This harness runs the interpreter, not compiled code, so these tests do NOT fail
 * without the speed-up; they fail if the caches are wrong.
 */
class EffectOpArgumentsTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private val prelude = """
        effect Calc where {
          one: { a: Int } -> Int <Calc>,
          two: { a: Int, b: Int } -> Int <Calc>,
          mix: { n: Int, x: Float, s: Str } -> Str <Calc>
        }
        impl Calc for Plain {} where {
          one = { a } -> a * 2,
          two = { a, b } -> a * 10 + b,
          mix = { n, x, s } -> if x > 1.0 then s else "small"
        }
        impl Calc for Carrying { k: Int } where {
          one = { a } -> a + k,
          two = { a, b } -> a * k + b,
          mix = { n, x, s } -> s
        }
    """.trimIndent()

    private fun run(body: String): Any? = MezzeTestHelper.run(prelude + "\n" + body.trimIndent())

    @Test
    fun `one argument, performed many times`() {
        // sum of 2*i for i in 1..200
        assertEquals(
            40200L,
            run(
                """
                let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + Calc.one { a = i } }
                perform Plain {} in go { i = 200, acc = 0 }
                """,
            ),
        )
    }

    @Test
    fun `two arguments keep their own values, in both written orders`() {
        // Two call sites write the fields in opposite orders: two record shapes reach the
        // same handler operation. a must stay a and b must stay b in both.
        assertEquals(
            (12L * 10 + 5) + (12L * 10 + 5),
            run(
                """
                perform Plain {} in (Calc.two { a = 12, b = 5 } + Calc.two { b = 5, a = 12 })
                """,
            ),
        )
    }

    @Test
    fun `the two orders alternate in a loop without swapping`() {
        // (i*10 + 1) + (i*10 + 1) for i in 1..100  =  20 * 5050 + 200
        assertEquals(
            20L * 5050L + 200L,
            run(
                """
                let go = { i, acc } ->
                  if i <= 0 then acc
                  else go { i = i - 1, acc = acc + Calc.two { a = i, b = 1 } + Calc.two { b = 1, a = i } }
                perform Plain {} in go { i = 100, acc = 0 }
                """,
            ),
        )
    }

    @Test
    fun `Int, Float and Str arguments each arrive in their own parameter`() {
        assertEquals(
            "big",
            run("""perform Plain {} in Calc.mix { n = 1, x = 2.5, s = "big" }"""),
        )
        assertEquals(
            "small",
            run("""perform Plain {} in Calc.mix { s = "big", x = 0.5, n = 1 }"""),
        )
    }

    @Test
    fun `a handler that carries a value still gets the arguments, after its own`() {
        assertEquals(
            (3L + 100) + (3L * 100 + 4),
            run(
                """
                perform Carrying { k = 100 } in (Calc.one { a = 3 } + Calc.two { a = 3, b = 4 })
                """,
            ),
        )
    }

    @Test
    fun `one function called with a record that names its parameter and one that IS its parameter`() {
        // The one-parameter check: `f` takes a record and reads its fields; `g` takes a
        // named scalar. Both go through `apply`, so one call site reaches callees of both
        // kinds and each callee must be asked about its OWN record shape.
        assertEquals(
            (3L + 4) + 14L + (5L + 6) + 16L,
            run(
                """
                let f = { r } -> r.a + r.b
                let g = { v } -> v * 2
                let apply_rec = { h, a, b } -> h { r = { a = a, b = b } }
                let apply_val = { h, v } -> h { v = v }
                let first = apply_rec { h = f, a = 3, b = 4 } + apply_val { h = g, v = 7 }
                let second = apply_rec { h = f, a = 5, b = 6 } + apply_val { h = g, v = 8 }
                first + second
                """,
            ),
        )
    }
}
