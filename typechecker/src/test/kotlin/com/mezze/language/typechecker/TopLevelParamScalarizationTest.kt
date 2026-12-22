package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.ParamScalarizer
import com.mezze.language.typechecker.compiler.LoweringFlags
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import java.nio.file.Paths

/**
 * A TOP-LEVEL function's record parameter is split into scalars when — and only when —
 * the program's roots are known.
 *
 * `bench/cases/recsplit` row 5: a record carried through a top-level loop and updated
 * with a spread cost 3 303 ps an iteration against 439 for the identical loop written as
 * a local lambda, because the pass that splits the parameter refused every top-level
 * function: it may be called by name from outside. The user's rule is that the entry
 * point is always declared in Mezze.toml, so `mez build` says what the roots are, and
 * every other top-level `let` is then treated like a lambda.
 *
 * The roots are process-wide state, so this class runs ISOLATED from every other test.
 * It asserts the function's PARAMETER LIST, which is the direct evidence of a split. That
 * a split program still computes the same thing is held by the bench's checksum and by
 * every existing value test of the pass on lambdas — this harness cannot run a program
 * under known roots.
 */
@Isolated
class TopLevelParamScalarizationTest {

    @AfterEach
    fun clear() {
        LoweringFlags.closedWorldRoots = null
    }

    private fun lower(src: String): List<FunctionIR> =
        TypeChecker().typeCheck(
            MezzeParser().parseParsedModule(src.trimIndent(), "p.mz"),
            Paths.get("."), true, null,
        ).loweredFunctions

    /** The parameter lists of every copy of the loop that carries no dictionary: the
     *  loop's arithmetic is generic, so the copy that runs is its Int SPECIALISATION
     *  (which has no name), and the generic original keeps a `__dict_add`. */
    private fun paramsOf(src: String, name: String): Set<List<String>> =
        lower(src).filter { it.sourceFile == "p.mz" && it.paramNames.take(2) == listOf("i", "acc") && it.paramNames.none { p -> p.startsWith("__dict") } }
            .map { it.paramNames }.toSet().also { check(it.isNotEmpty()) { "no dictionary-free copy of `$name`" } }

    private val loop = """
        let go = { i, acc, r } ->
          if i <= 0 then acc
          else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
        let main = {} -> go { i = 10, acc = 0, r = { a = 1, b = 7 } }
    """

    @Test
    fun `with the roots known, a top-level loop's record parameter is split`() {
        LoweringFlags.closedWorldRoots = "main"
        assertEquals(setOf(listOf("i", "acc", "r__a", "r__b")), paramsOf(loop, "go"))
    }

    @Test
    fun `with the roots unknown, nothing top-level is split`() {
        LoweringFlags.closedWorldRoots = null
        assertEquals(setOf(listOf("i", "acc", "r")), paramsOf(loop, "go"))
    }

    @Test
    fun `a root is never split`() {
        // Annotated, so `go` is not generic and the function named `go` IS the copy that runs.
        LoweringFlags.closedWorldRoots = "main,go"
        val src = loop.replace("{ i, acc, r } ->", "{ i: Int, acc: Int, r } ->")
        assertEquals(setOf(listOf("i", "acc", "r")), paramsOf(src, "go"))
        LoweringFlags.closedWorldRoots = "main"
        assertEquals(setOf(listOf("i", "acc", "r__a", "r__b")), paramsOf(src, "go"))
    }

    @Test
    fun `a function also taken as a value keeps its record where it is the value`() {
        // `go` is generic, so `apply { f = go }` passes the GENERIC copy (it carries a
        // dictionary) and the direct call runs the Int SPECIALISATION, which nothing
        // takes as a value. Splitting the specialisation is sound; the generic copy —
        // the one a caller of `f` receives — must keep its record parameter.
        LoweringFlags.closedWorldRoots = "main"
        val src = """
            let go = { i, acc, r } ->
              if i <= 0 then acc
              else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
            let apply = { f } -> f { i = 3, acc = 0, r = { a = 1, b = 7 } }
            let main = {} -> go { i = 10, acc = 0, r = { a = 1, b = 7 } } + apply { f = go }
        """
        val copies = lower(src).filter { it.sourceFile == "p.mz" && it.paramNames.take(2) == listOf("i", "acc") }.map { it.paramNames }
        assertTrue(copies.any { "r" in it }, "the copy taken as a value lost its record: $copies")
    }

    @Test
    fun `call sites that disagree about the fields split on the fields they share`() {
        // 2026-12-22: was "left alone". The parameter is only field-read and spread into its own self call,
        // so a field outside the intersection is never observed; the site's inert extra (`c = 9`) is dropped.
        LoweringFlags.closedWorldRoots = "main"
        val src = """
            let go = { i, acc, r } ->
              if i <= 0 then acc
              else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
            let main = {} -> go { i = 10, acc = 0, r = { a = 1, b = 7 } } + go { i = 10, acc = 0, r = { a = 1, b = 7, c = 9 } }
        """
        assertEquals(setOf(listOf("i", "acc", "r__a", "r__b")), paramsOf(src, "go"))
    }

    @Test
    fun `an extra field whose value is a call keeps the record`() {
        // Dropping the field would drop the call: only inert extras (literals, reads) may go. A recursive callee,
        // so no pass inlines it to a literal first (a constant `seven {}` was, and then IS inert).
        LoweringFlags.closedWorldRoots = "main"
        val src = """
            let count = { k } -> if k <= 0 then 0 else 1 + count { k = k - 1 }
            let go = { i, acc, r } ->
              if i <= 0 then acc
              else go { i = i - 1, acc = acc + r.a, r = { ...r, a = i } }
            let main = {} -> go { i = 10, acc = 0, r = { a = 1, b = 7 } } + go { i = 10, acc = 0, r = { a = 1, b = 7, c = count { k = 3 } } }
        """
        assertEquals(setOf(listOf("i", "acc", "r")), paramsOf(src, "go"))
    }

    @Test
    fun `the two modules agree on the name the roots travel under`() =
        assertEquals(LoweringFlags.CLOSED_WORLD_ROOTS, ParamScalarizer.ROOTS_PROPERTY)
}
