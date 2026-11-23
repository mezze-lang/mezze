package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import java.time.Duration
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How the new core's work grows with a program. Each shape is checked at two
 * sizes and the work compared: by the core's own count of unifications, nodes
 * walked and impls tried where the cost was there, and by time — the best of a
 * few runs, a size against one eight times it — where it was in a scope or a
 * list read end to end. A shape that grows by the square of its size, or
 * doubles with each step, misses these bounds many times over.
 */
class CoreScalingTest {
    private fun check(mode: CoreSwitch.Mode, code: String): CoreSwitch.Outcome {
        val seen = ArrayList<CoreSwitch.Outcome>()
        CoreSwitch.watching(mode, { seen += it }) {
            TypeChecker().typeCheck(MezzeParser().parseParsedModule(code, "test.mz"), Paths.get("."))
        }
        return seen.last()
    }

    /** The new core's steps over [code], which it must handle itself. */
    private fun steps(code: String): Long {
        val own = check(CoreSwitch.Mode.NEW, code)
        assertNull(own.fallback, "the new core handles the module")
        return own.steps
    }

    /** The best of three timings of the new core over [code], in nanoseconds. */
    private fun time(code: String): Long = (1..3).minOf {
        val t0 = System.nanoTime()
        assertNull(check(CoreSwitch.Mode.NEW, code).fallback, "the new core handles the module")
        System.nanoTime() - t0
    }

    private fun nested(depth: Int): String {
        fun lit(k: Int): String = if (k == 0) "{ v = 1 }" else "{ v = $k, next = ${lit(k - 1)} }"
        val out = StringBuilder("let mk = { x: Int } -> ${lit(depth)}\n")
        for (k in 0 until 20) out.append("let g$k = { r } -> { ...r, v = r.v + $k }\n")
        out.append("let get = { r } -> r${".next".repeat(depth)}.v\n")
        out.append("let top = {} -> get { r = g19 { r = g18 { r = mk { x = 1 } } } }\n")
        return out.toString()
    }

    @Test
    fun `a nested record through a chain of spreading functions grows with its depth, not as two to the depth`() {
        // The current core, which a fallback would hand this to, does not finish at this depth.
        assertTimeoutPreemptively(Duration.ofSeconds(120)) {
            val shallow = steps(nested(8))
            val deep = steps(nested(40))
            assertTrue(deep < shallow * 10, "depth 8 took $shallow steps, depth 40 took $deep")
        }
    }

    private fun wide(constructors: Int, payload: Boolean, parameter: Boolean = false): String {
        val out = StringBuilder()
        val p = if (parameter) " 'a" else ""
        out.append("type V$p = | ")
        out.append((0 until constructors).joinToString(", ") { if (payload) "C$it { v: ${if (parameter) "'a" else "Int"} }" else "C$it" })
        out.append(" |\n")
        for (m in 0 until 3) {
            out.append("let m$m = { x: V${if (parameter) " Int" else ""} } -> match x is\n")
            for (i in 0 until constructors) out.append(if (payload) "  C$i { v } -> v + ${i + m}\n" else "  C$i -> ${i + m}\n")
        }
        out.append("let mk = { i: Int } -> C1${if (payload) " { v = i }" else ""}\n")
        return out.toString()
    }

    @Test
    fun `a match over a wide variant grows with the number of its constructors`() {
        for (payload in listOf(true, false)) {
            val narrow = steps(wide(40, payload))
            val broad = steps(wide(320, payload))
            assertTrue(broad < narrow * 16, "40 constructors took $narrow steps, 320 took $broad (payload: $payload)")
        }
        // With a parameter, every arm of a match shares the one copy of the declaration its scrutinee is.
        val few = steps(wide(40, payload = true, parameter = true))
        val many = steps(wide(320, payload = true, parameter = true))
        assertTrue(many < few * 16, "40 constructors of a type with a parameter took $few steps, 320 took $many")
        val narrow = time(wide(100, true))
        val broad = time(wide(800, true))
        assertTrue(broad < narrow * 12, "100 constructors took ${narrow / 1_000_000} ms, 800 took ${broad / 1_000_000} ms")
    }

    private fun doubling(levels: Int): String {
        val out = StringBuilder("let p0 = { x } -> { a = x, b = x }\n")
        for (k in 1..levels) out.append("let p$k = { x } -> { a = p${k - 1} { x = x }, b = p${k - 1} { x = x } }\n")
        return out.toString()
    }

    @Test
    fun `a type that doubles when written out is inferred as the graph it is`() {
        // Written out, the type at level 12 is sixteen times the one at level 8.
        val low = steps(doubling(8))
        val high = steps(doubling(12))
        assertTrue(high < low * 4, "8 levels took $low steps, 12 took $high")
    }

    private fun lets(n: Int): String {
        val out = StringBuilder("let big = { x: Int } -> do\n  let a0 = x\n")
        for (i in 1 until n) out.append("  let a$i = a${i - 1} + $i\n")
        out.append("  a${n - 1}\n")
        return out.toString()
    }

    @Test
    fun `a long block of lets grows with its length`() {
        time(lets(500))
        val short = time(lets(500))
        val long = time(lets(4000))
        assertTrue(long < short * 12, "500 lets took ${short / 1_000_000} ms, 4000 took ${long / 1_000_000} ms")
    }

    private fun impls(n: Int): String {
        val out = StringBuilder("use std::abilities::numeric::{ NumAdd }\nability Sh for 'a where {\n  sh: { it: 'a } -> Int\n}\n")
        for (i in 0 until n) {
            out.append("type T$i = | C$i { v: Int } |\n")
            out.append("impl NumAdd T$i for T$i having 'out = T$i where {\n  add = { it, r } -> match it is C$i { v } -> match r is C$i { v = w } -> C$i { v = v + w }\n}\n")
            out.append("impl Sh for T$i where {\n  sh = { it } -> match it is C$i { v } -> v\n}\n")
        }
        for (i in 0 until n) out.append("let u$i = { a: T$i, b: T$i } -> (a + b + a).sh {}\n")
        return out.toString()
    }

    @Test
    fun `an ability with many impls is asked for the one a use needs, not for each in turn`() {
        val few = steps(impls(20))
        val many = steps(impls(160))
        assertTrue(many < few * 16, "20 impls and uses took $few steps, 160 took $many")
    }
}
