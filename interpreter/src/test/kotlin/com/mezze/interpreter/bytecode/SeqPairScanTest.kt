package com.mezze.interpreter.bytecode

import com.mezze.interpreter.MezzeTestHelper
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `seq::equals` and `seq::starts_with` run as a compiled scan of the two sequences
 * zipped, the element comparison called from the loop, instead of a native calling it
 * through an indirect call per element (16 700 ps/elem on `bench/cases/seqops`).
 *
 * What must hold: the SIZE rule (decided before any element is compared), a mismatch
 * at any position, and that the comparison used is the ELEMENT TYPE'S — a newtype over
 * Int is a long at runtime, so anything keyed on storage would silently use Int's `==`.
 *
 * THESE TESTS PIN VALUES ONLY, and that is a known hole. In this harness `seq::equals`
 * is not inlined down to its native at the call site (the two-level stdlib wrapper
 * survives), so the rewrite does not fire here and a route assertion fails with nothing
 * emitted — while in a BUILT app it does fire (the bench rows moved 16 700 -> ~1 000
 * ps/elem). So these run the native path in this JVM and say the answers are right
 * either way; that the fused route is taken is held only by the ledger.
 */
class SeqPairScanTest {
    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun run(body: String): Any =
        MezzeTestHelper.run("use std::collections::seq\n\n${body.trimIndent()}")

    private fun b(expr: String, setup: String = ""): Any =
        run("let main = {} -> do\n$setup\n  $expr\nmain {}")

    private val two = "  let xs = seq::range { start = 0, end = 50 }\n  let ys = seq::map { xs = xs, f = { x } -> x + 0 }"

    @Test
    fun `equal sequences are equal`() {
        assertEquals(true, b("seq::equals { l = xs, r = ys }", two))
    }

    @Test
    fun `a mismatch at the first, a middle and the last element`() {
        for (at in listOf(0, 25, 49)) {
            assertEquals(
                false,
                b("seq::equals { l = xs, r = zs }", "$two\n  let zs = seq::map { xs = xs, f = { x } -> if x == $at then 0 - 1 else x }"),
                "mismatch at $at",
            )
        }
    }

    @Test
    fun `different sizes are unequal whichever side is longer, and empties are equal`() {
        val setup = "  let xs = seq::range { start = 0, end = 5 }\n  let ys = seq::range { start = 0, end = 6 }\n  let e = seq::range { start = 0, end = 0 }\n  let e2 = seq::filter { xs = xs, p = { x } -> x > 100 }"
        assertEquals(false, b("seq::equals { l = xs, r = ys }", setup))
        assertEquals(false, b("seq::equals { l = ys, r = xs }", setup))
        assertEquals(true, b("seq::equals { l = e, r = e2 }", setup))
        assertEquals(false, b("seq::equals { l = e, r = xs }", setup))
    }

    @Test
    fun `starts_with`() {
        val setup = "  let xs = seq::range { start = 0, end = 20 }\n  let p = seq::range { start = 0, end = 7 }\n  let q = seq::range { start = 1, end = 8 }\n  let long = seq::range { start = 0, end = 30 }\n  let e = seq::range { start = 0, end = 0 }"
        assertEquals(true, b("seq::starts_with { xs = xs, prefix = p }", setup))
        assertEquals(false, b("seq::starts_with { xs = xs, prefix = q }", setup))
        assertEquals(false, b("seq::starts_with { xs = xs, prefix = long }", setup))   // prefix longer
        assertEquals(true, b("seq::starts_with { xs = xs, prefix = e }", setup))       // empty prefix
        assertEquals(true, b("seq::starts_with { xs = xs, prefix = xs }", setup))      // itself
    }

    @Test
    fun `ends_with`() {
        // xs = 0..19; s = 13..19 (its tail), t = 12..18 (off by one), long = 0..20 (longer).
        val setup = "  let xs = seq::range { start = 0, end = 20 }\n  let s = seq::range { start = 13, end = 20 }\n  let t = seq::range { start = 12, end = 19 }\n  let long = seq::range { start = 0, end = 21 }\n  let e = seq::range { start = 0, end = 0 }\n  let one = seq::map { xs = seq::range { start = 0, end = 7 }, f = { x } -> if x == 0 then 99 else x + 13 }"
        assertEquals(true, b("seq::ends_with { xs = xs, suffix = s }", setup))
        assertEquals(false, b("seq::ends_with { xs = xs, suffix = t }", setup))
        assertEquals(false, b("seq::ends_with { xs = xs, suffix = long }", setup))   // suffix longer
        assertEquals(true, b("seq::ends_with { xs = xs, suffix = e }", setup))       // empty suffix
        assertEquals(true, b("seq::ends_with { xs = xs, suffix = xs }", setup))      // itself
        assertEquals(false, b("seq::ends_with { xs = xs, suffix = one }", setup))    // first of the tail differs
    }

    @Test
    fun `strings and records as elements`() {
        val setup = "  let a = [\"x\", \"yy\", \"z\"]\n  let b2 = [\"x\", \"yy\", \"z\"]\n  let c = [\"x\", \"yy\", \"q\"]\n  let r1 = [{ n = 1, s = \"a\" }, { n = 2, s = \"b\" }]\n  let r2 = [{ n = 1, s = \"a\" }, { n = 2, s = \"b\" }]\n  let r3 = [{ n = 1, s = \"a\" }, { n = 2, s = \"c\" }]"
        assertEquals(true, b("seq::equals { l = a, r = b2 }", setup))
        assertEquals(false, b("seq::equals { l = a, r = c }", setup))
        assertEquals(true, b("seq::equals { l = r1, r = r2 }", setup))
        assertEquals(false, b("seq::equals { l = r1, r = r3 }", setup))
        assertEquals(true, b("seq::starts_with { xs = a, prefix = [\"x\", \"yy\"] }", setup))
    }

    /** A newtype over Int is a long at runtime; its own Eq (mod 10) must be the one used. */
    @Test
    fun `a newtype over Int with its own Eq`() {
        val out = MezzeTestHelper.run(
            """
            use std::abilities::compare::{ Eq, Hash }
            use std::collections::seq
            pub newtype P = Int
            impl Hash for P where {
              hash = { it } -> match it is P.(a) -> a % 10
            }
            impl Eq for P where {
              eq = { it, r } -> match it is
                P.(a) -> match r is
                  P.(b) -> a % 10 == b % 10,
              neq = { it, r } -> match it is
                P.(a) -> match r is
                  P.(b) -> a % 10 != b % 10
            }
            let main = {} -> do
              let xs = [P.(1), P.(11), P.(25)]
              let ys = [P.(11), P.(1), P.(5)]
              let zs = [P.(11), P.(2), P.(5)]
              let pre = [P.(21), P.(31)]
              let a = if seq::equals { l = xs, r = ys } then 1 else 0
              let b = if seq::equals { l = xs, r = zs } then 1 else 0
              let c = if seq::starts_with { xs = xs, prefix = pre } then 1 else 0
              a * 100 + b * 10 + c
            main {}
            """.trimIndent(),
        )
        assertEquals(101L, out)
    }
}
