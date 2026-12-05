package com.mezze.language.typechecker.module

import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.Lowering
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.ResolverStats
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Where a program is lowered, only its entry is: the entry's lowering compiles
 * every module it imports, and that is the code that runs. A module checked as
 * an import is checked as a build checks it and kept so, without IR — and a
 * later build takes it back, where a module kept by `check` is checked again.
 */
class EntryLowersImportsTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        Lowering.enabled = true
        project.resolve("lib.mz").writeText(
            """
            pub type Shape = | Circle { r: Int }, Square { s: Int } |

            pub let circle: { r: Int } -> Shape = { r } -> Circle { r = r }

            pub let area: { s: Shape } -> Int = { s } ->
              match s is
                Circle { r } -> r * r
                Square { s } -> s * s
            """.trimIndent(),
        )
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        Lowering.enabled = true
        TypeChecker.clearCache()
    }

    private val app = """
        use lib::{ Shape, circle, area }

        let main = {} -> area { s = circle { r = 2 } }
    """.trimIndent()

    private fun check(): TypeChecker.TypeCheckResult.Success {
        val parsed = MezzeParser().parseParsedModule(app, "app.mz")
        val result = TypeChecker().checkParsedModule(parsed, project, enablePrelude = true)
        CheckedModuleCache.flush()
        return result as? TypeChecker.TypeCheckResult.Success ?: error("did not type-check: $result")
    }

    private fun lib(): TypedModuleResult =
        ModuleTypeChecker.getAllCachedModules().getValue("lib")

    private fun libDecl(name: String) =
        lib().typedModule!!.decls.filterIsInstance<TypedLetDecl>().single { it.name == name }.hash

    @Test
    fun `an imported module is not lowered, and the entry's lowering compiles it`() {
        val entry = check()
        assertTrue(lib().loweredFunctions.isEmpty(), "lib was lowered as an import: ${lib().loweredFunctions.map { it.name }}")
        val lowered = entry.loweredFunctions.orEmpty().map { it.hash }.toSet()
        assertTrue(libDecl("circle") in lowered && libDecl("area") in lowered, "the entry's lowering carries lib's functions")
    }

    @Test
    fun `a build takes back a module a build kept`() {
        check()
        TypeChecker.clearCache()
        ResolverStats.reset()
        val entry = check()
        assertFalse("lib" in ResolverStats.checked, "lib was kept by a build, so the next build reads it back")
        assertTrue(libDecl("area") in entry.loweredFunctions.orEmpty().map { it.hash }, "and still compiles it")
    }

    @Test
    fun `a build takes back a module that check kept, and still compiles it`() {
        // One writer, one key: check keeps the typed module a build reads (lowering wires decoders on its own copy).
        Lowering.enabled = false
        check()
        Lowering.enabled = true
        TypeChecker.clearCache()
        ResolverStats.reset()
        val entry = check()
        assertFalse("lib" in ResolverStats.checked, "lib was kept by check, so the build reads it back")
        assertTrue(libDecl("area") in entry.loweredFunctions.orEmpty().map { it.hash }, "and still compiles it")
    }
}
