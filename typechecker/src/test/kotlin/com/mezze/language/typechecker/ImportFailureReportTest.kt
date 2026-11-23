package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ParallelModuleChecker
import org.junit.jupiter.api.AfterEach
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
 * An importer reports its failed imports' diagnostics, each prefixed with the
 * import it came through. One error low in a diamond-shaped project used to
 * reach the top once per import PATH to it — exponential in the depth, enough
 * to run `mez check` out of memory on 40 modules. Each diagnostic is now
 * reported once, through the first import (in `use` order) that reaches it.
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

    /** The messages checking [appText] reports, in order: each one's first line. */
    private fun errors(appText: String): List<String> {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        assertTrue(result is TypeChecker.TypeCheckResult.Failure, "the check fails")
        return (result as TypeChecker.TypeCheckResult.Failure).errors.map { it.message.lines().first() }
    }

    // A leaf with one error, and modules that use it.
    private val leaf = "pub let f = { x: Int } -> x - \"s\"\npub let g = { x: Int } -> x + 1\n"
    private fun mid(dep: String, extra: String = "") =
        "use $dep\n\npub let f = { x: Int } -> $dep::f { x = x } + 1\npub let g = { x: Int } -> $dep::g { x = x }\n$extra"
    private fun app(vararg deps: String) =
        deps.joinToString("") { "use $it\n" } + "let total = {} -> " + deps.joinToString(" + ") { "$it::f { x = 1 }" } + "\nlet main = {} -> {}\n"

    private val leafError = "Cannot use '-' with Str, Int. To enable this, implement: impl NumSub Int for Str having 'out = ... where { ... }"
    private fun via(vararg modules: String) = modules.joinToString("") { "Cannot import '*' from '$it': " }

    @Test
    fun `a failing leaf imported by one module`() {
        write("l", leaf); write("m", mid("l"))
        assertEquals(listOf(
            via("m", "l") + leafError,
            via("m") + "Undefined variable or function: l::f. Did you mean: f",
            via("m") + "Undefined variable or function: l::g. Did you mean: g",
            "Undefined variable or function: m::f. Did you mean: main",
        ), errors(app("m")))
    }

    @Test
    fun `a failing leaf under a diamond is reported once, through the first import that reaches it`() {
        write("l", leaf); write("b", mid("l")); write("c", mid("l"))
        assertEquals(listOf(
            via("b", "l") + leafError,
            via("b") + "Undefined variable or function: l::f. Did you mean: f",
            via("b") + "Undefined variable or function: l::g. Did you mean: g",
            // `c`'s own errors; the leaf's, reached again through `c`, is not repeated.
            via("c") + "Undefined variable or function: l::f. Did you mean: f",
            via("c") + "Undefined variable or function: l::g. Did you mean: g",
            "Undefined variable or function: b::f",
            "Undefined variable or function: c::f",
        ), errors(app("b", "c")))
    }

    @Test
    fun `a failing leaf at the bottom of a chain of five`() {
        write("l", leaf); write("m1", mid("l")); write("m2", mid("m1")); write("m3", mid("m2")); write("m4", mid("m3"))
        assertEquals(listOf(
            via("m4", "m3", "m2", "m1", "l") + leafError,
            via("m4", "m3", "m2", "m1") + "Undefined variable or function: l::f. Did you mean: f",
            via("m4", "m3", "m2", "m1") + "Undefined variable or function: l::g. Did you mean: g",
            via("m4", "m3", "m2") + "Undefined variable or function: m1::f",
            via("m4", "m3", "m2") + "Undefined variable or function: m1::g",
            via("m4", "m3") + "Undefined variable or function: m2::f",
            via("m4", "m3") + "Undefined variable or function: m2::g",
            via("m4") + "Undefined variable or function: m3::f",
            via("m4") + "Undefined variable or function: m3::g",
            "Undefined variable or function: m4::f",
        ), errors(app("m4")))
    }

    @Test
    fun `two independent failing modules`() {
        write("x", leaf); write("y", "pub let f = { x: Int } -> x && true\n")
        assertEquals(listOf(
            via("x") + leafError,
            via("y") + "Cannot use '&&' with Int. To enable this, implement: impl LogicalAnd for Int where { ... }",
            via("y") + "Undefined variable or function: true. Did you mean: True, Err, Some",
            "Undefined variable or function: x::f",
            "Undefined variable or function: y::f",
        ), errors(app("x", "y")))
    }

    @Test
    fun `a failing module and an importer with an error of its own`() {
        write("l", leaf); write("m", mid("l", "pub let h = { x: Int } -> x && True\n"))
        assertEquals(listOf(
            via("m", "l") + leafError,
            via("m") + "Field 'r' type mismatch: expected Int, got Bool",
            via("m") + "Cannot use '&&' with Int. To enable this, implement: impl LogicalAnd for Int where { ... }",
            via("m") + "Undefined variable or function: l::f. Did you mean: f",
            via("m") + "Undefined variable or function: l::g. Did you mean: g",
            "Undefined variable or function: m::f. Did you mean: main",
        ), errors(app("m")))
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

        // Every diagnostic once: the broken module's own error, two per failed
        // import of every module above it (its `pick` and `same` are undefined),
        // and the app's five.
        val perModule = (broken + 1 until n).sumOf { i -> 2 * offsets.count { i - it >= broken } }
        assertEquals(1 + perModule + top.size, reported.size, "diagnostics reported")
        assertEquals(1, reported.count { it.endsWith(leafError) }, "the broken module's error, once")
        assertEquals(reported.size, reported.toSet().size, "no diagnostic twice")
    }
}
