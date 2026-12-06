package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.DeclKind
import com.mezze.language.store.EdgeKind
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.Lowering
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Checking writes each project module's declarations as rows (DeclFacts), once: kind, identity,
 * offsets, printed type, binary type, doc, exported, and DEPENDS edges. A module taken by its
 * interface after an edit below it has its rows re-pointed to the identities a cold check gives.
 */
class DeclRowsTest {

    @TempDir
    lateinit var project: Path

    private var store = InMemoryMezzeStore()

    private val lib = """
        ## Doubles it.
        pub let double = { x: Int } -> x * 2

        let helper = { x: Int } -> double { x = x } + BODY

        pub type Box = | Box { v: Int } |
        """.trimIndent()

    private val mid = """
        use lib::{ double }

        pub let quad = { x: Int } -> double { x = double { x = x } }
        """.trimIndent()

    private val app = """
        use mid::{ quad }

        let main = {} -> quad { x = 1 }
        """.trimIndent()

    @BeforeEach
    fun setUp() {
        fresh()
        project.resolve("lib.mz").writeText(lib.replace("BODY", "1"))
        project.resolve("mid.mz").writeText(mid)
    }

    private fun fresh() {
        TypeChecker.clearCache()
        store = InMemoryMezzeStore()
        ModuleResolver.cacheStore = lazyOf(store)
        Lowering.enabled = false
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        Lowering.enabled = true
        TypeChecker.clearCache()
    }

    private fun check() {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        assertTrue(result is TypeChecker.TypeCheckResult.Success, "did not type-check: $result")
    }

    private fun rows(module: String) = store.getDeclsForModule(module).associateBy { it.declName }

    private fun depends(h: Hash) = store.getEdgesFrom(h).filter { it.kind == EdgeKind.DEPENDS }.map { it.toHash }.toSet()

    @Test
    fun `checking writes every fact of a declaration`() {
        check()
        val text = project.resolve("lib.mz").readText()
        val r = rows("lib")
        assertEquals(setOf("double", "helper", "Box"), r.keys)
        val double = r.getValue("double")
        assertEquals(DeclKind.LET, double.declKind)
        assertEquals("let double = { x: Int } -> x * 2", text.substring(double.startOffset, double.endOffset))
        assertEquals("Doubles it.", double.doc?.trim())
        assertTrue(double.exported)
        assertFalse(r.getValue("helper").exported)
        assertEquals(DeclKind.TYPE, r.getValue("Box").declKind)
        val type = DeclFacts.decodeType(store.getDeclTypeBin(double.hash)!!)
        assertEquals(double.type, prettyPrintType(type), "the printed type is the binary type's")
        assertFalse(double.typeTooLarge)
        assertEquals(setOf(double.hash), depends(r.getValue("helper").hash), "helper depends on double")
        assertEquals(setOf(double.hash), depends(rows("mid").getValue("quad").hash))
        assertEquals(64, double.sourceHash.length)
    }

    @Test
    fun `a module taken by its interface names the identities a cold check gives`() {
        check()
        val before = rows("mid").getValue("quad").hash
        // A body edit below it: lib's interface is unchanged, its identities are not.
        project.resolve("lib.mz").writeText(lib.replace("BODY", "2").replace("x * 2", "x * 2 + 0"))
        TypeChecker.clearCache()
        check()
        val repointed = rows("mid").mapValues { it.value.hash }
        val edges = repointed.values.associateWith { depends(it) }
        assertNotEquals(before, repointed.getValue("quad"), "the edit moved quad's identity")
        fresh()
        check()
        assertEquals(rows("mid").mapValues { it.value.hash }, repointed)
        assertEquals(rows("mid").values.associate { it.hash to depends(it.hash) }, edges)
    }
}
