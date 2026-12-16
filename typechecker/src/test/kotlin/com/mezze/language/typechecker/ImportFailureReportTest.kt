package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ParallelModuleChecker
import org.junit.jupiter.api.AfterEach
import com.mezze.language.parsedast.diagnostics.ErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * What a check reports when a module it imports, directly or not, fails.
 *
 * Each diagnostic is reported once, by the module that has it, as it said it and
 * where; a module whose import failed says only that, at its `use`. A module whose
 * `let`s failed to check is imported less them: a use of one, or of one that uses
 * one, says where the fault at the root is (TypeErrorImportTest has the rest). One error low
 * in a diamond-shaped project used to reach the top once per import PATH to it —
 * exponential in the depth, enough to run `mez check` out of memory on 40 modules
 * — and then once per import with every importer's prefix in front of it.
 *
 * An import cycle is one diagnostic: named from its least module, pointing at
 * each module's `use` of the next.
 */
class ImportFailureReportTest {

    @TempDir
    lateinit var project: Path

    @BeforeEach
    fun setUp() {
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        ModuleResolver.compilerTag = "test-a"
        Lowering.enabled = false
        newProcess()
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        ModuleResolver.compilerTag = ""
        Lowering.enabled = true
        newProcess()
    }

    private fun newProcess() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ResolverStats.reset()
    }

    private fun write(name: String, text: String) = project.resolve("$name.mz").writeText(text)

    private fun <T> onThreads(threads: Int, body: () -> T): T {
        val was = ParallelModuleChecker.threads
        ParallelModuleChecker.threads = threads
        try {
            return body()
        } finally {
            ParallelModuleChecker.threads = was
        }
    }

    /** What checking [appText] reports, in order: each diagnostic's file and the first line of its message. */
    private fun errors(appText: String): List<String> = failure(appText).errors.map { e ->
        "${e.loc?.file?.substringAfterLast('/') ?: "-"}: ${e.message.lines().first().replace(project.toString() + "/", "")}"
    }

    private fun failure(appText: String): TypeChecker.TypeCheckResult.Failure {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        assertTrue(result is TypeChecker.TypeCheckResult.Failure, "the check fails")
        return result as TypeChecker.TypeCheckResult.Failure
    }

    // A leaf with one error, and modules that use it.
    private val leaf = "pub let f = { x: Int } -> x - \"s\"\npub let g = { x: Int } -> x + 1\n"
    private fun mid(dep: String, extra: String = "") =
        "use $dep\n\npub let f = { x: Int } -> $dep::f { x = x } + 1\npub let g = { x: Int } -> $dep::g { x = x }\n$extra"
    private fun app(vararg deps: String) =
        deps.joinToString("") { "use $it\n" } + "let total = {} -> " + deps.joinToString(" + ") { "$it::f { x = 1 }" } + "\nlet main = {} -> {}\n"
    // A module with nothing wrong but its one import.
    private fun via(dep: String) = "use $dep\n\npub let f = { x: Int } -> $dep::f { x = x } + 1\n"

    private val leafError = "l.mz: Cannot use '-' on Int and Str: `Int - …` takes Float, Int or Nat on the right, and the right side is Str."
    /** At [at], the one line for a `use` of [module], which is in [cycle] (or imports a module in it, [through]). */
    private fun inCycle(at: String, module: String, cycle: String, through: Boolean = false) =
        "$at.mz: Module '$module' " + (if (through) "imports a module in an import cycle" else "is in an import cycle") +
            " ($cycle): nothing of it is imported until the cycle is broken"
    /** At [at], a use of [name], which is missing: its declaration failed to check, or uses [root], which did. */
    private fun missing(at: String, name: String, module: String, root: String? = null, file: String = "l", where: String = "1:31") =
        "$at.mz: '$name' in module '$module' " + (if (root == null) "has" else "uses '$root', which has") +
            " a type error ($file.mz:$where) \u2014 fix it there"
    private fun undefined(at: String, name: String, suggestion: String = "") =
        "$at.mz: Undefined variable or function: $name" + if (suggestion.isEmpty()) "" else ". Did you mean: $suggestion"

    @Test
    fun `a failing leaf imported by one module`() {
        write("l", leaf); write("m", mid("l"))
        // `l::g` checked and is imported; `l::f` did not, nor `m::f`, which uses it: each use says where the fault is.
        assertEquals(listOf(
            leafError,
            missing("m", "f", "l"),
            missing("app", "f", "m", "l::f"),
        ), errors(app("m")))
    }

    @Test
    fun `a failing leaf under a diamond is reported once, by the leaf`() {
        write("l", leaf); write("b", mid("l")); write("c", mid("l"))
        assertEquals(listOf(
            leafError,
            missing("b", "f", "l"),
            // `c`'s own; the leaf's, reached again through `c`, is not repeated.
            missing("c", "f", "l"),
            missing("app", "f", "b", "l::f"), missing("app", "f", "c", "l::f"),
        ), errors(app("b", "c")))
    }

    private fun unparsed(at: String, name: String, where: String) =
        "$at.mz: '$name' in module 'l' has a syntax error (l.mz:$where) \u2014 fix it there"

    @Test
    fun `a leaf that does not parse, under a diamond, is reported once where the parser stopped`() {
        write("l", "pub let f = { x: Int } -> x +\n\npub let g = (\n"); write("b", mid("l")); write("c", mid("l"))
        val reported = failure(app("b", "c")).errors
        assertEquals(listOf(
            // Each of the leaf's syntax errors, once, where it is: the `+` with nothing after
            // it (not the `{` its lambda starts at), and the `(` never closed.
            "l.mz: Expected expression after '+' operator",
            "l.mz: This `(` is never closed",
            // What parsed of `l` is imported: each use of a name that did not parse says where its
            // syntax error is - not "Module 'l' has errors" and "undefined".
            unparsed("b", "f", "1:29"), unparsed("b", "g", "3:13"),
            unparsed("c", "f", "1:29"), unparsed("c", "g", "3:13"),
            // `b::f` and `c::f` use `l::f`: missing in turn, and said where the fault is (by TypeErrorImportTest's rule).
            "app.mz: 'f' in module 'b' uses 'l::f', which has a syntax error (l.mz:1:29) \u2014 fix it there",
            "app.mz: 'f' in module 'c' uses 'l::f', which has a syntax error (l.mz:1:29) \u2014 fix it there",
        ), reported.map { "${it.loc?.file?.substringAfterLast('/') ?: "-"}: ${it.message.lines().first().replace(project.toString() + "/", "")}" })
        assertEquals(listOf(1 to 29, 3 to 13), reported.take(2).map { it.loc!!.let { l -> l.startLine to l.startCol } }, "where the parser stopped")
    }

    @Test
    fun `a failing leaf at the bottom of a chain of five`() {
        write("l", leaf); write("m1", mid("l")); write("m2", mid("m1")); write("m3", mid("m2")); write("m4", mid("m3"))
        assertEquals(listOf(
            leafError,
            // Each module up the chain is missing its `f`, which uses the one below: each says where the fault is.
            missing("m1", "f", "l"),
            missing("m2", "f", "m1", "l::f"),
            missing("m3", "f", "m2", "l::f"),
            missing("m4", "f", "m3", "l::f"),
            missing("app", "f", "m4", "l::f"),
        ), errors(app("m4")))
    }

    @Test
    fun `two independent failing modules`() {
        write("x", leaf); write("y", "pub let f = { x: Int } -> x && true\n")
        assertEquals(listOf(
            leafError.replace("l.mz", "x.mz"),
            "y.mz: Cannot use '&&' on Int: `&&` works on Bool, and the left side is Int.",
            undefined("y", "true", "True, Err, Some"),
            missing("app", "f", "x", file = "x"), missing("app", "f", "y", file = "y", where = "1:27"),
        ), errors(app("x", "y")))
    }

    @Test
    fun `a failing module and an importer with an error of its own`() {
        write("l", leaf); write("m", mid("l", "pub let h = { x: Int } -> x && True\n"))
        assertEquals(listOf(
            leafError,
            // One fault, once: the left side. Its right side, not the left side's type, is not a second fault.
            "m.mz: Cannot use '&&' on Int: `&&` works on Bool, and the left side is Int.",
            missing("m", "f", "l"),
            missing("app", "f", "m", "l::f"),
        ), errors(app("m")))
    }

    @Test
    fun `a selective import of a failing module`() {
        write("l", leaf)
        val reported = errors("use l::{ f }\nlet total = {} -> f { x = 1 }\nlet main = {} -> {}\n")
        // One error at the import, none at the use: `f` is missing from `l` until it checks.
        assertEquals(listOf(leafError, missing("app", "f", "l")), reported)
    }

    @Test
    fun `an import cycle is one diagnostic, at each use that forms it, and not a module outside it's own`() {
        write("a", via("b")); write("b", via("c")); write("c", via("a"))
        val reported = failure(app("a")).errors
        assertEquals(listOf(
            "a.mz: Circular dependency detected: a -> b -> c -> a",
            // Not "undefined" at each use of what the cycle's `use`s name, nor beyond it: the cycle is why, said once.
            inCycle("app", "a", "a -> b -> c -> a"),
        ), reported.map { "${it.loc?.file?.substringAfterLast('/') ?: "-"}: ${it.message.lines().first()}" })
        val cycle = reported.first()
        assertEquals(ErrorCode.M0802_CIRCULAR_DEPENDENCY, cycle.code)
        assertEquals(listOf("a.mz:1", "b.mz:1", "c.mz:1"),
            (listOf(cycle.loc!!) + cycle.related).map { "${it.file.substringAfterLast('/')}:${it.startLine}" }, "each module's `use` of the next")
    }

    @Test
    fun `an import cycle is named the same way wherever it is entered`() {
        write("a", via("b")); write("b", via("c")); write("c", via("a"))
        val reported = errors(app("c"))
        assertEquals(listOf("a.mz: Circular dependency detected: a -> b -> c -> a"), reported.filter { "Circular" in it })
        assertEquals(listOf(inCycle("app", "c", "a -> b -> c -> a")), reported.filter { "is in an import cycle" in it }, "only the module outside the cycle says its import failed")
    }

    @Test
    fun `a module that imports itself is a cycle of one`() {
        write("a", "use a\n\npub let f = { x: Int } -> x + 1\n"); write("c", via("a"))
        assertEquals(listOf(
            "a.mz: Circular dependency detected: a -> a",
            inCycle("c", "a", "a -> a"),
            inCycle("app", "c", "a -> a", through = true),
        ), errors(app("c")))
    }

    @Test
    fun `an import cycle beside an unrelated failure`() {
        write("a", via("b")); write("b", via("a")); write("x", leaf)
        assertEquals(listOf(
            "a.mz: Circular dependency detected: a -> b -> a",
            leafError.replace("l.mz", "x.mz"),
            // The cycle fails `a` as a whole; `x` is imported less its `f`.
            inCycle("app", "a", "a -> b -> a"), missing("app", "f", "x", file = "x"),
        ), errors(app("a", "x")))
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `one error low in a deep project is checked once and reported once`(threads: Int) = onThreads(threads) {
        // Module i imports i-1, i-4 and i-9: the import paths from the top to
        // module 7 number in the tens of thousands at 30 modules.
        val n = 30
        val broken = 7
        val offsets = listOf(1, 4, 9)
        for (i in 0 until n) {
            val deps = offsets.map { i - it }.filter { it >= 0 }
            val text = buildString {
                deps.forEach { append("use g$it\n") }
                append("pub let pick$i = { a: Int, b: Int } -> if a > b then a + $i else b - ${if (i == broken) "\"x\"" else "$i"}\n")
                append("pub let same$i = { x } -> x\n")
                deps.forEach { append("pub let via${i}_$it = { x: Int } -> g$it::pick$it { a = x, b = $i } + (g$it::same$it { x = 1 })\n") }
            }
            write("g$i", text)
        }
        val top = (n - 5 until n).toList()
        val reported = errors(
            top.joinToString("") { "use g$it\n" } +
                "let total = {} -> " + top.joinToString(" + ") { "g$it::pick$it { a = 1, b = 2 }" } + "\n"
        )

        val checks = ResolverStats.checked.groupingBy { it }.eachCount()
        assertEquals(1, checks["g$broken"], "the broken module is checked once: $checks")
        assertTrue(checks.values.all { it == 1 }, "no module is checked twice: $checks")

        // Every diagnostic once: the broken module's own error, and one at each use of its failed `pick`
        // (in each module that imports it directly, whose `via` that uses it is missing in turn - and used
        // by none above). What checked of each module is imported as usual: no other module fails.
        val usesOfBroken = offsets.count { broken + it < n }
        assertEquals(1 + usesOfBroken, reported.size, "diagnostics reported: $reported")
        assertEquals(usesOfBroken, reported.count { "'pick$broken' in module 'g$broken' has a type error" in it }, "$reported")
        assertEquals(1, reported.count { "Cannot use '-' on Int and Str" in it }, "the broken module's error, once")
        assertEquals(reported.size, reported.toSet().size, "no diagnostic twice")
    }
}
