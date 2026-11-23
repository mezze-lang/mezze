package com.mezze.language.cli

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.Lowering
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.ResolverStats
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typechecker.module.ParallelModuleChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A program's modules are checked while the rest of it is still being stamped
 * ([ParallelModuleChecker.Early]) — and what that gives is what checking them
 * one at a time gives: every module checked once, with the same identities and
 * types, whichever threads got to which first.
 *
 * Here, not with the type checker's tests: modules are checked beside the
 * stamping only where the stdlib is read from its snapshot, which the CLI has
 * on its class path and the type checker's tests do not.
 */
class EarlyModuleCheckTest {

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

    private val modules = 40

    /** Module [i] imports up to three below it; [broken] gives it a body that does not check. */
    private fun moduleText(i: Int, broken: Boolean = false): String = buildString {
        val deps = listOf(i - 1, i - 4, i - 9).filter { it >= 0 }
        for (d in deps) append("use g$d\n")
        append("\npub type Item$i = { id: Int, name: Str }\n")
        append("pub let make$i = { id: Int } -> { id = id + $i, name = \"n\" }\n")
        append("pub let pick$i = { a: Int, b: Int } -> if a > b then a + $i else b - ${if (broken) "\"x\"" else "$i"}\n")
        append("pub let same$i = { x } -> x\n")
        for (d in deps) append("pub let via${i}_$d = { x: Int } -> g$d::pick$d { a = x, b = $i } + (g$d::same$d { x = 1 })\n")
    }

    private val app: String = buildString {
        for (i in modules - 5 until modules) append("use g$i\n")
        append("let total = {} -> ")
        append((modules - 5 until modules).joinToString(" + ") { "g$it::pick$it { a = 1, b = 2 }" })
        append("\n")
    }

    private class Run(val outcome: String, val modules: Map<String, String>, val checked: List<String>, val parsed: List<String>, val early: Int)

    /** The program checked from nothing, on [threads] threads. */
    private fun cold(threads: Int): Run {
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        newProcess()
        val was = ParallelModuleChecker.threads
        ParallelModuleChecker.threads = threads
        try {
            val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app, "app.mz"), project, enablePrelude = true)
            CheckedModuleCache.flush()
            val outcome = when (result) {
                is TypeChecker.TypeCheckResult.Success ->
                    "OK\n" + result.typedModule!!.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                        .joinToString("\n") { it.name + ": " + prettyPrintType(it.scheme.type) + " " + it.hash.hex }
                is TypeChecker.TypeCheckResult.Failure -> "ERR\n" + result.errors.joinToString("\n") { it.message ?: "" }
            }
            val identities = ModuleResolver.snapshot().filterKeys { !ModulePathConventions.isStdlib(it) }
            val described = ModuleTypeChecker.getAllCachedModules().filterKeys { !ModulePathConventions.isStdlib(it) }.mapValues { (path, r) ->
                buildString {
                    append("identity ").append(r.identity?.hex).append(" resolver ").append(identities[path]?.identity?.hex).append('\n')
                    for ((k, e) in r.exports.entries.sortedBy { it.key })
                        append("export $k ${e.type} ${e.originalName} ${e.visibility} ${e.contentHash.hex} ${prettyPrintType(e.mezzeType)}\n")
                    for ((k, t) in r.typeContext.entries.sortedBy { it.key }) append("context $k ${prettyPrintType(t)}\n")
                }
            }
            return Run(outcome, described, ResolverStats.checked.toList(), ResolverStats.parsed.toList(), ParallelModuleChecker.lastStartedEarly)
        } finally {
            ParallelModuleChecker.threads = was
        }
    }

    @Test
    @Timeout(600)
    fun `modules checked while others are stamped are what one thread gives, each checked once`() {
        assertTrue(com.mezze.language.stdlib.StdlibSnapshotFile.bundled, "the stdlib snapshot is on the class path")
        for (i in 0 until modules) project.resolve("g$i.mz").writeText(moduleText(i))
        val one = cold(1)
        assertTrue(one.outcome.startsWith("OK"), one.outcome)
        assertEquals(modules, one.modules.size)
        var early = 0
        repeat(25) { round ->
            val many = cold(if (round % 2 == 0) 8 else 16)
            assertEquals(one.outcome, many.outcome, "round $round")
            assertEquals(one.modules, many.modules, "round $round")
            assertEquals(one.checked.sorted(), many.checked.sorted(), "round $round: each module is checked once")
            assertEquals(one.parsed.sorted(), many.parsed.sorted(), "round $round: each module is parsed once")
            early += many.early
        }
        // A module that imports no other is checked as soon as it is stamped, with thirty-nine left to stamp.
        assertTrue(early >= 25, "modules were checked before stamping was over: $early starts in 25 rounds")
    }

    @Test
    @Timeout(600)
    fun `a module that fails beside the stamping is reported as one thread reports it`() {
        // Near the top: a failing module is reported once for every chain of imports that reaches it.
        val bad = modules - 3
        for (i in 0 until modules) project.resolve("g$i.mz").writeText(moduleText(i, broken = i == bad))
        val one = cold(1)
        assertTrue(one.outcome.startsWith("ERR"), one.outcome)
        repeat(8) { round ->
            val many = cold(8)
            assertEquals(one.outcome, many.outcome, "round $round")
            assertEquals(1, many.checked.count { it == "g$bad" }, "round $round: the module that fails is checked once")
            assertEquals(many.checked.toSet().size, many.checked.size, "round $round: ${many.checked}")
        }
    }
}
