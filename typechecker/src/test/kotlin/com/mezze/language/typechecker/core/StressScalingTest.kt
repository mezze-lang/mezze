package com.mezze.language.typechecker.core

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.lang.management.ManagementFactory
import java.nio.file.Paths
import java.time.Duration
import kotlin.test.assertTrue

/**
 * The worst shapes a program can take, each checked at four sizes — n, 2n, 4n
 * and 8n — and the work compared, so a shape whose cost grows faster than its
 * size fails here and not in someone's project. Work is counted, not timed: the
 * steps inference takes ([CoreSteps]) and the bytes the checking thread
 * allocates while it parses and checks — every phase, not only inference. Both
 * are the same on a quiet machine and a loaded one.
 *
 * Linear work grows eight times from n to 8n; a shape growing with the square
 * of its size grows sixty-four times. The bound allows linear growth with room
 * for a logarithm (twelve times from n to 8n, three times for any one doubling).
 */
@org.junit.jupiter.api.Timeout(value = 600)
class StressScalingTest {
    // Checking is measured, as `mez check` checks: lowering is `mez build`'s.
    @org.junit.jupiter.api.BeforeEach
    fun noLowering() { com.mezze.language.typechecker.Lowering.enabled = false }

    @org.junit.jupiter.api.AfterEach
    fun lowering() { com.mezze.language.typechecker.Lowering.enabled = true }

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Work(val steps: Long, val bytes: Long, val parseBytes: Long)

    /** [body] on a thread with the stack every frontend checks on: checking recurses once per level of nesting. */
    private fun <T> onBigStack(body: () -> T): T {
        var result: Result<T>? = null
        val t = Thread(null, { result = runCatching(body) }, "stress", 1L shl 30)
        t.start(); t.join()
        return result!!.getOrThrow()
    }

    private fun work(code: String): Work = onBigStack { workHere(code) }

    private fun workHere(code: String): Work {
        // Each size starts from what a new process holds: what an earlier check cached is no part of this one's work.
        TypeChecker.clearCache()
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        System.gc()
        val t0 = threads.currentThreadAllocatedBytes
        val parsed = MezzeParser().parseParsedModule(code, "test.mz")
        val t1 = threads.currentThreadAllocatedBytes
        // A program that does not check throws: every shape here is one that must.
        val (_, steps) = CoreSteps.counting { TypeChecker().typeCheck(parsed, Paths.get(".")) }
        val t2 = threads.currentThreadAllocatedBytes
        return Work(steps, t2 - t0, t1 - t0)
    }

    /** [gen] at n, 2n, 4n, 8n: each measure grows at most linearly (with a logarithm's room). */
    private fun linear(what: String, n: Int, gen: (Int) -> String, steps: Boolean = true) {
        assertTimeoutPreemptively(Duration.ofSeconds(300)) {
            work(gen(n)) // the classes loaded, the stdlib read: what the first check alone pays
            // Every identifier of every size interned: the lexer's name table is process-wide, and the
            // size that happens to cross its resize threshold would otherwise pay for doubling it.
            MezzeParser().parseParsedModule(gen(8 * n), "warm.mz")
            val sizes = listOf(n, 2 * n, 4 * n, 8 * n)
            val ws = sizes.map { work(gen(it)) }
            fun check(name: String, xs: List<Long>) {
                val table = sizes.zip(xs).joinToString(", ") { (s, x) -> "$s: $x" }
                val msg = "$what — $name at $table"
                assertTrue(xs.last() <= xs.first() * 12, "$msg: grew ${xs.last().toDouble() / xs.first()}x from n to 8n")
                for (i in 1 until xs.size) assertTrue(xs[i] <= xs[i - 1] * 3, "$msg: grew ${xs[i].toDouble() / xs[i - 1]}x in one doubling")
            }
            if (steps) check("inference steps", ws.map { maxOf(1, it.steps) })
            check("bytes allocated", ws.map { it.bytes })
            check("bytes allocated parsing", ws.map { it.parseBytes })
        }
    }

    @Test fun `a file of many declarations`() =
        linear("declarations", 1250, { n -> (0 until n).joinToString("\n") { "let f$it = { x: Int } -> x + $it" } })

    @Test fun `a file of many generic declarations`() =
        linear("generic declarations", 1250, { n -> (0 until n).joinToString("\n") { "let f$it = { a, b } -> if a > b then a else b" } })

    @Test fun `lambdas nested deep`() =
        linear("nested lambdas", 125, { n ->
            "let f = " + (0 until n).joinToString("") { "{ a$it } -> " } + "a0\n" +
                "let g = " + (0 until n).joinToString("") { "{ a$it: Int } -> " } + (0 until n step 25).joinToString(" + ") { "a$it" }
        })

    @Test fun `a closure capturing hundreds of variables`() =
        linear("captures", 100, { n ->
            "let f = { x: Int } -> do\n" + (0 until n).joinToString("") { "  let v$it = x + $it\n" } +
                "  let g = { y } -> [" + (0 until n).joinToString(", ") { "v$it" } + ", y]\n  g { y = 1 }\n"
        })

    @Test fun `a list literal of many elements`() =
        linear("list literal", 12_500, { n -> "let xs = [" + (0 until n).joinToString(", ") + "]\n" })

    @Test fun `a list literal of many records`() =
        linear("list of records", 2_500, { n -> "let xs = [" + (0 until n).joinToString(", ") { "{ a = $it, b = \"s\" }" } + "]\n" })

    @Test fun `a record of many fields`() =
        linear("record fields", 125, { n ->
            "type R = { " + (0 until n).joinToString(", ") { "f$it: Int" } + " }\n" +
                "let mk = { x: Int } -> { " + (0 until n).joinToString(", ") { "f$it = x + $it" } + " }\n" +
                "let upd = { r: R } -> { ...r, f0 = r.f1 }\n" +
                "let sum = { r: R } -> " + (0 until n step 25).joinToString(" + ") { "r.f$it" } + "\n"
        })

    @Test fun `a long operator chain`() =
        linear("operator chain", 500, { n ->
            "let f = { x: Int } -> x" + (0 until n).joinToString("") { " + $it" } + "\n" +
                "let g = { x } -> x" + " + x".repeat(n) + "\n"
        })

    @Test fun `a long pipe chain`() =
        linear("pipe chain", 250, { n -> "let inc = { x: Int } -> x + 1\nlet f = { x: Int } -> x" + " |> inc { x = @ }".repeat(n) + "\n" })

    @Test fun `a large group of mutually recursive functions`() =
        linear("recursive group", 50, { n ->
            (0 until n).joinToString("\n") { "let f$it = { x } -> if x > 0 then f${(it + 1) % n} { x = x - 1 } else x" }
        })

    @Test fun `deep effect rows through nested callbacks`() =
        linear("effect rows", 10, { n ->
            (0 until n).joinToString("") { "effect E$it where { op$it: {} -> Int <E$it> }\n" } +
                "let all = {} -> " + (0 until n).joinToString(" + ") { "E$it.op$it {}" } + "\n" +
                "let w = { k: {} -> Int <...> } -> k {}\n" +
                "let deep = {} -> " + (0 until n).fold("all {}") { s, _ -> "w { k = {} -> $s }" } + "\n"
        })

    @Test fun `parentheses nested deep`() =
        linear("nested parentheses", 125, { n -> "let f = { x: Int } -> " + "(".repeat(n) + "x" + " + 1)".repeat(n) + "\n" })

    @Test fun `conditionals nested deep`() =
        linear("nested ifs", 125, { n -> "let f = { x: Int } -> " + (0 until n).fold("x") { s, i -> "if x > $i then $s else $i" } + "\n" })

    @Test fun `records nested deep`() =
        linear("nested records", 125, { n -> "let f = {} -> " + (0 until n).fold("1") { s, _ -> "{ a = $s }" } + "\n" })
}
