package com.mezze.language.typechecker.module

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.Lowering
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.TypedLetDecl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A module read back from the checked-module cache is imported through its
 * interface alone: checking an importer must not read its body, and must give
 * the importer the types a fresh check gives it.
 */
class CheckedModuleCacheTest {

    @TempDir
    lateinit var project: Path

    private val store = InMemoryMezzeStore()

    @BeforeEach
    fun setUp() {
        TypeChecker.clearCache()
        ModuleResolver.cacheStore = lazyOf(store)
        // As `mez check` runs: nothing is lowered.
        Lowering.enabled = false
        project.resolve("lib.mz").writeText(
            """
            use std::effects::log::{ println }

            pub type Shape = | Circle { r: Int }, Square { s: Int } |

            pub let circle: { r: Int } -> Shape = { r } -> Circle { r = r }

            impl Shape where {
              area = { it } ->
                match it is
                  Circle { r } -> r * r
                  Square { s } -> s * s
            }

            effect Tick where {
              tick: {} -> {} <Tick>
            }

            ## Performing it raises `Log`: its operation prints.
            impl Tick for LoudTick where {
              tick = {} -> println { msg = "tick" }
            }
            """.trimIndent(),
        )
    }

    @AfterEach
    fun tearDown() {
        CheckedModuleCache.releaseBodies = false
        ModuleResolver.cacheStore = null
        Lowering.enabled = true
        TypeChecker.clearCache()
    }

    private val app = """
        use std::effects::log::{ Console }
        use lib::{ Shape, circle, Tick, LoudTick }

        let area_of = {} -> (circle { r = 2 }).area {}
        let ticked = {} -> perform LoudTick in Tick.tick {}
        let printed = {} -> perform Console in ticked {}
    """.trimIndent()

    /** The app's declarations' types, checked with whatever the caches hold. */
    private fun check(): Map<String, String> {
        val parsed = MezzeParser().parseParsedModule(app, "app.mz")
        val result = TypeChecker().checkParsedModule(parsed, project, enablePrelude = true)
        CheckedModuleCache.flush()
        val ok = result as? TypeChecker.TypeCheckResult.Success ?: error("did not type-check: $result")
        return ok.typedModule!!.decls.filterIsInstance<TypedLetDecl>()
            .associate { it.name to prettyPrintType(it.scheme.type) }
    }

    /** The key lib is kept under: the source it was last checked from (its trace says against what). */
    private fun key(): String {
        val lib = ModuleResolver(project).resolveModule("lib")
        return CheckedModuleCache.keyFor(lib.sourceHash)!!
    }

    private fun lib(): TypedModuleResult =
        ModuleTypeChecker.getAllCachedModules().getValue("lib")

    @Test
    fun `an importer of a cached module is checked without reading its body`() {
        check()
        assertTrue(store.getCheckedInterface("lib", key()) != null, "the first check keeps lib in the store")

        TypeChecker.clearCache()
        check()
        assertFalse(lib().bodyRead, "lib came from the cache, and nothing read its body")
    }

    @Test
    fun `an importer of a cached module gets the types a fresh check gives it`() {
        val fresh = check()
        assertTrue("Log" in fresh.getValue("ticked"), "the performer's operation raises Log: ${fresh["ticked"]}")
        assertFalse("Log" in fresh.getValue("printed"), "and Console handles it: ${fresh["printed"]}")

        TypeChecker.clearCache()
        assertEquals(fresh, check())
        assertFalse(lib().bodyRead)
    }

    @Test
    fun `a module read back from the cache, body and all, is the module a cold check gives`() {
        check()
        val cold = lib()
        val coldTyped = cold.typedModule!!
        val coldParsed = cold.parsedModule!!

        TypeChecker.clearCache()
        check()
        val kept = lib()
        assertFalse(kept.bodyRead, "lib came from the cache")
        assertEquals(cold.identity, kept.identity)
        assertEquals(cold.exports, kept.exports)
        assertEquals(cold.typeContext, kept.typeContext)
        assertEquals(cold.declarationHeaders, kept.declarationHeaders)
        assertEquals(cold.buildTimeSummary, kept.buildTimeSummary)
        assertEquals(cold.performerEffects, kept.performerEffects)
        // Compared as JSON too: a format that wrote and read a part the same wrong way would still be equal to itself.
        val json = kotlinx.serialization.json.Json { allowStructuredMapKeys = true; classDiscriminator = "#k" }
        assertEquals(json.encodeToString(com.mezze.language.typedast.TypedModule.serializer(), coldTyped),
            json.encodeToString(com.mezze.language.typedast.TypedModule.serializer(), kept.typedModule!!))
        assertEquals(json.encodeToString(com.mezze.language.parsedast.ParsedModule.serializer(), coldParsed),
            json.encodeToString(com.mezze.language.parsedast.ParsedModule.serializer(), kept.parsedModule!!))
        assertEquals(coldTyped, kept.typedModule)
        assertEquals(coldParsed, kept.parsedModule)
    }

    /** Lowering reads the typed modules of a program's imports and none of their trees: reading one never decodes the other. */
    @Test
    fun `a kept module's typed module is read without its parsed module`() {
        check()
        val coldParsed = lib().parsedModule!!
        TypeChecker.clearCache()
        check()
        val kept = lib()
        kept.typedModule!!
        assertFalse(kept.parsedRead, "reading lib's typed module decoded its parsed module too")
        assertEquals(coldParsed, kept.parsedModule)
    }

    /**
     * Between the compiles of a `mez dev` session a module's body is the store's: let go
     * ([ModuleTypeChecker.forgetBodies]), it is read back, the same, when next asked for.
     */
    @Test
    fun `a body read from the store is let go between compiles and read back the same`() {
        check()
        TypeChecker.clearCache()
        check()
        val typed = lib().typedModule!!
        val parsed = lib().parsedModule!!
        assertTrue(lib().bodyRead && lib().parsedRead)
        ModuleTypeChecker.forgetBodies()
        assertFalse(lib().bodyRead, "the typed module is still held")
        assertFalse(lib().parsedRead, "the parsed module is still held")
        assertEquals(typed, lib().typedModule)
        assertEquals(parsed, lib().parsedModule)
    }

    /**
     * A body a compile let go once it was kept, and read back since (lowering reads every
     * module's body), is let go again between compiles: a `mez dev` session held every
     * module it ever lowered.
     */
    @Test
    fun `a released body read back is let go again between compiles`() {
        CheckedModuleCache.releaseBodies = true
        check()
        assertTrue(lib().bodyReleased)
        // Read back, as lowering reads it; nothing but lib holds it after.
        fun readBack() = lib().typedModule!!.let { java.lang.ref.WeakReference(it) to it.hash }
        val (weak, hash) = readBack()
        assertTrue(weak.get() != null)
        ModuleTypeChecker.forgetBodies()
        repeat(50) { if (weak.get() != null) { System.gc(); Thread.sleep(10) } }
        assertTrue(weak.get() == null, "the body read back is still held after the compile")
        assertEquals(hash, lib().typedModule!!.hash, "and is read back, the same, when next asked for")
    }

    /**
     * What `mez check` keeps is what a build reads: one typed module per module, under one key. A check
     * once kept a module "not as a build checks it" (lowering wired each `from_json` call into the typed
     * module it kept), so a build after a check took nothing a check kept and checked every module again.
     */
    @Test
    fun `a build after a check reads what the check kept, and checks nothing again`() {
        val checked = check()

        // A build, in a new process: lowered, over the same store.
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        Lowering.enabled = true
        com.mezze.language.typechecker.ResolverStats.reset()
        assertEquals(checked, check())
        assertFalse("lib" in com.mezze.language.typechecker.ResolverStats.checked,
            "lib is read back: ${com.mezze.language.typechecker.ResolverStats.checked.toList()}")
    }

    @Test
    fun `a changed module is checked again, not read back`() {
        check()
        project.resolve("lib.mz").writeText(Files.readString(project.resolve("lib.mz")) +
            "\npub let extra: {} -> Int = {} -> 1\n")
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        check()
        assertTrue(lib().bodyRead, "lib changed, so it was checked, not read from the cache")
    }

    @Test
    fun `a check that lowers nothing lets a kept module's typed body go, and reads back the one it kept`() {
        val types = check()
        val cold = lib()
        val coldTyped = cold.typedModule!!
        val coldTrace = cold.cutoff!!.value!!.trace

        // Checked again from nothing, as a cold `mez check` does.
        TypeChecker.clearCache()
        ModuleResolver.cacheStore = lazyOf(InMemoryMezzeStore())
        CheckedModuleCache.releaseBodies = true
        val released = CheckedModuleCache.bodiesReleased.get()
        val readBack = CheckedModuleCache.bodiesReloaded.get()
        val cutoffsReadBack = CheckedModuleCache.cutoffsReloaded.get()
        assertEquals(types, check(), "the importer's types are what they are when lib's body is held")
        val now = lib()
        assertTrue(now.bodyReleased, "lib was kept, so its typed body was let go")
        assertFalse(now.bodyRead)
        assertEquals(released + 1, CheckedModuleCache.bodiesReleased.get())
        assertEquals(readBack, CheckedModuleCache.bodiesReloaded.get(), "checking the importer read no body back")
        assertEquals(cutoffsReadBack, CheckedModuleCache.cutoffsReloaded.get(), "nor lib's trace")

        // Asked for, the body is the one it kept: what checking gave (its fresh variables numbered as this check numbered them).
        val json = kotlinx.serialization.json.Json { allowStructuredMapKeys = true; classDiscriminator = "#k" }
        fun text(t: com.mezze.language.typedast.TypedModule?) =
            json.encodeToString(com.mezze.language.typedast.TypedModule.serializer(), t!!).replace(Regex("\"id\":-?\\d+"), "\"id\":_")
        assertEquals(text(coldTyped), text(now.typedModule))
        assertEquals(readBack + 1, CheckedModuleCache.bodiesReloaded.get())
        assertEquals(coldTrace, now.cutoff!!.value!!.trace)
        assertEquals(cutoffsReadBack + 1, CheckedModuleCache.cutoffsReloaded.get())
    }

    @Test
    fun `a released typed body is not held`() {
        check()
        val lib = lib()
        var typed: com.mezze.language.typedast.TypedModule? = lib.typedModule!!
        val weak = java.lang.ref.WeakReference(typed)
        val hash = typed!!.hash
        typed = null
        lib.releaseBody(reload = { null })
        // Nothing else holds the checked module's typed body: what checking it made is collectable.
        repeat(50) { if (weak.get() != null) { System.gc(); Thread.sleep(10) } }
        assertTrue(weak.get() == null, "the released body is still reachable")
        assertTrue(lib.typedShell?.hash == hash, "what importing reads is kept")
    }

    @Test
    fun `a lowered program reads back the body of a module let go, as kept`() {
        // A run that lowers lets bodies go by the same policy: what a check keeps is what lowering reads.
        CheckedModuleCache.releaseBodies = true
        Lowering.enabled = true
        val types = check()
        assertTrue(lib().bodyReleased, "lib was kept, so its typed body was let go")
        // Lowered again from what is kept: lib's body is read back wherever it is asked for.
        TypeChecker.clearCache()
        assertEquals(types, check())
    }
}
