package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A check that lowers nothing ([CheckedModuleCache.releaseBodies], as `mez check` runs) holds no
 * module's trees once the module is checked and kept in the store: the resolver lets go of its
 * parsed and stamped trees, source and index, and its checked result lets go of its body. What
 * imports it later is answered from its exports and checked interface — no tree is read back —
 * and says exactly what a check that kept everything says.
 */
class ReleasedTreesTest {
    @TempDir lateinit var project: Path

    private val files = mapOf(
        "base" to """
            pub type Box = { v: Int }
            pub type Shade = | Light, Dark |
            pub let double = { x: Int } -> x * 2
            pub let triple = { x: Int } -> x * 3
        """,
        "mid" to """
            use base::{ double, Box }
            pub let quad = { x: Int } -> double { x = x }
            pub let unbox = { b: Box } -> b.v
        """,
        "top" to """
            use mid::{ quad, unbox }
            use base
            pub let go = { x: Int } -> quad { x = unbox { b = { v = base::triple { x = x } } } }
        """,
    )

    private val app = """
        use top::{ go }
        let a = {} -> go { x = 1 }
    """.trimIndent()

    /** Imports the same modules again, a type and a constructor among them: all read from what was released. */
    private val app2 = """
        use base::{ Box, Shade, double }
        use mid::{ unbox }
        let b = { x: Box } -> double { x = unbox { b = x } }
        let s = { x: Shade } -> match x is
            Light -> 1
            Dark -> 2
    """.trimIndent()

    @BeforeEach fun setUp() {
        newProcess()
        for ((name, text) in files) project.resolve("$name.mz").writeText(text.trimIndent())
        Lowering.enabled = false
        ModuleResolver.compilerTag = "test-release"
    }

    @AfterEach fun tearDown() {
        ModuleResolver.cacheStore = null
        ModuleResolver.compilerTag = ""
        CheckedModuleCache.releaseBodies = false
        Lowering.enabled = true
        newProcess()
    }

    private fun newProcess() { TypeChecker.clearCache(); ModuleResolver.clearCache() }

    private fun outcome(text: String): String {
        val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(text, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        return when (r) {
            is TypeChecker.TypeCheckResult.Success -> "OK\n" + r.typedModule!!.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                .joinToString("\n") { it.name + ": " + com.mezze.language.ast.prettyPrintType(it.scheme.type) }
            is TypeChecker.TypeCheckResult.Failure -> "ERR\n" + r.errors.joinToString("\n") { it.message ?: "" }
        }
    }

    /** Both programs, one after the other in one process, with [release] as the run's policy. */
    private fun both(release: Boolean): Pair<String, String> {
        newProcess()
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        CheckedModuleCache.releaseBodies = release
        ResolverStats.reset()
        val first = outcome(app)
        if (release) {
            assertEquals(setOf("base", "mid", "top"), ResolverStats.released.toSet(), "the modules let go; the check said $first")
            for (m in listOf("base", "mid", "top")) {
                val held = ModuleResolver.peekFromCache(World.DEFAULT, m)!!
                assertNull(held.parsedModule, "$m's parsed tree")
                assertNull(held.source, "$m's stamped tree")
            }
            ResolverStats.treesRead.clear()
        }
        val second = outcome(app2)
        if (release) assertTrue(ResolverStats.treesRead.isEmpty(), "trees read back: ${ResolverStats.treesRead}")
        return first to second
    }

    @Test
    fun `a checked module's trees are let go and what imports it later checks as when they are kept`() {
        val kept = both(release = false)
        assertTrue(kept.first.startsWith("OK") && kept.second.startsWith("OK"), "$kept")
        val released = both(release = true)
        assertTrue(kept.first.startsWith("OK"), kept.first)
        assertTrue(kept.second.startsWith("OK"), kept.second)
        assertEquals(kept, released)
    }
}
