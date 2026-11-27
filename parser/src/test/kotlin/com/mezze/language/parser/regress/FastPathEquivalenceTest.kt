package com.mezze.language.parser.regress

import com.mezze.language.parser.tools.FastDiff
import com.mezze.language.parser.tools.FastDiffMain
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hand-written expression parser changes nothing a caller can see: over the stdlib, mutations
 * of it and deep nesting, every entry point gives the same module, the same errors (text, code,
 * place, hints) and spends the same parse budget with it on as with it off.
 */
class FastPathEquivalenceTest {
    private val stdlib: List<FastDiff.Input> by lazy {
        val root = listOf(File("../stdlib"), File("stdlib")).first { it.isDirectory }
        FastDiff.load(root).also { assertTrue(it.size > 50, "stdlib sources found under ${root.absolutePath}") }
    }

    private fun assertSame(inputs: Sequence<FastDiff.Input>, atLeast: Int) {
        val (n, diffs) = FastDiff.differences(inputs, keep = 3)
        assertTrue(n >= atLeast, "compared $n inputs")
        assertEquals(emptyList(), diffs.map { (inp, slow, fast) ->
            var i = 0
            while (i < slow.length && i < fast.length && slow[i] == fast[i]) i++
            "${inp.id}\n  off: ${slow.substring(maxOf(0, i - 100), minOf(slow.length, i + 200))}\n  on:  ${fast.substring(maxOf(0, i - 100), minOf(fast.length, i + 200))}"
        })
    }

    @Test
    fun `the stdlib parses the same`() = assertSame(stdlib.asSequence(), 50)

    @Test
    fun `mutated stdlib parses and fails the same`() =
        assertSame(stdlib.asSequence().flatMap { FastDiff.mutations(it, 12, 29L) }, 800)

    @Test
    fun `the pattern spellings parse and fail the same`() {
        // `_` is one positional value, `...` the rest; `let _`, `..._` and `field = _` are errors.
        val bodies = listOf(
            "let _ = g {}\n  1",
            "let { a, ... } = r\n  a",
            "let { a, b = _ } = r\n  a",
            "match xs is\n    [first, ..., last] -> first + last\n    [_, ...rest] -> 0\n    [...] -> 1",
            "match xs is\n    [..._] -> 1",
            "match xs is\n    [..., ...] -> 1",
            "match xs is\n    [...rest, last] -> 1",
            "match r is\n    Ok { ... } -> 1\n    Err { error = _ } -> 2",
            "match r is\n    { a, ...rest } -> 1",
            "match s is\n    \"a$(_)b\" -> 1\n    _ -> 2",
            "g { f = { a, ... } -> a }",
        )
        val inputs = bodies.mapIndexed { i, b -> FastDiff.Input("pattern-$i", "let f = { xs, r, s } -> do\n  $b\n") }
        assertSame(inputs.asSequence(), inputs.size)
    }

    @Test
    fun `deep nesting ends the same`() {
        val inputs = FastDiffMain.shapes.flatMap { (name, f) ->
            if (name == "lambdabr") emptyList() else listOf(1, 40, 255, 256, 257, 300).map { d -> FastDiff.Input("$name@$d", f(d)) }
        } + FastDiffMain.chains.map { (name, f) -> FastDiff.Input("chain-$name", f(3000)) }
        var failure: Throwable? = null
        // The stack the compiler parses on (Main.kt, FilePiecePool): deep enough that the nesting
        // limit, never the stack, ends these.
        val t = Thread(null, { try { assertSame(inputs.asSequence(), inputs.size) } catch (e: Throwable) { failure = e } }, "deep", 256L shl 20)
        t.start(); t.join()
        failure?.let { throw it }
    }
}
