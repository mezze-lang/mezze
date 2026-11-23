package com.mezze.language.typechecker

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typechecker.module.ParallelModuleChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Early cutoff by interface: a module whose source is unchanged, and whose
 * imports offer the interface they offered, is not checked again although its
 * identity changed — and what is taken instead is exactly what a cold check of
 * the same sources gives: what checking says, every module's identity, and every
 * identity-bearing part of every module's checked interface (export hashes,
 * inherent-op tables, build-time and performer summaries).
 *
 * "A new process" is a cleared resolver and checker cache over the same store.
 */
class InterfaceCutoffTest {

    @TempDir
    lateinit var project: Path

    private var store = InMemoryMezzeStore()

    @BeforeEach
    fun setUp() {
        ModuleResolver.cacheStore = lazyOf(store)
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
    }

    private fun write(name: String, text: String) = project.resolve("$name.mz").writeText(text.trimIndent() + "\n")

    private fun edit(file: String, from: String, to: String) {
        val p = project.resolve("$file.mz")
        val text = Files.readString(p)
        assertTrue(from in text, "$file does not contain `$from`")
        p.writeText(text.replace(from, to))
    }

    private class Run(val outcome: String, val modules: Map<String, String>, val checked: Set<String>, val reused: Set<String>, val decoded: Set<String>)

    private fun run(appText: String): Run {
        ResolverStats.reset()
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText.trimIndent() + "\n", "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        val outcome = when (result) {
            is TypeChecker.TypeCheckResult.Success ->
                "OK\n" + result.typedModule!!.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                    .joinToString("\n") { it.name + ": " + prettyPrintType(it.scheme.type) + " " + it.hash.hex }
            is TypeChecker.TypeCheckResult.Failure -> "ERR\n" + result.errors.joinToString("\n") { it.message ?: "" }
        }
        val checked = ResolverStats.checked.toSet()
        val reused = ResolverStats.reusedByInterface.toSet()
        // Before describing the modules, which reads every interface there is.
        val decoded = ResolverStats.interfacesDecoded.toSet()
        return Run(outcome, describeModules(), checked, reused, decoded)
    }

    /** Every project module's checked interface, identities included, as text. */
    private fun describeModules(): Map<String, String> {
        val identities = ModuleResolver.snapshotUnread(World.DEFAULT).filterKeys { !ModulePathConventions.isStdlib(it) }
        return ModuleTypeChecker.getAllCachedModules().filterKeys { !ModulePathConventions.isStdlib(it) }.mapValues { (path, r) ->
            buildString {
                append("identity ").append(r.identity?.hex).append(" resolver ").append(identities[path]?.identity?.hex).append('\n')
                for ((k, e) in r.exports.entries.sortedBy { it.key })
                    append("export $k ${e.type} ${e.originalName} ${e.visibility} ${e.contentHash.hex} ${prettyPrintType(e.mezzeType)}\n")
                for ((k, t) in r.typeContext.entries.sortedBy { it.key }) append("context $k ${prettyPrintType(t)}\n")
                r.inherentOps?.let { ops ->
                    for ((h, m) in ops.returnTypes.entries.sortedBy { it.key.hex }) for ((op, t) in m.entries.sortedBy { it.key })
                        append("op-return ${h.hex} $op ${prettyPrintType(t)}\n")
                    for ((h, m) in ops.paramTypes.entries.sortedBy { it.key.hex }) for ((op, t) in m.entries.sortedBy { it.key })
                        append("op-param ${h.hex} $op ${prettyPrintType(t)}\n")
                    for ((h, m) in ops.effects.entries.sortedBy { it.key.hex }) for ((op, t) in m.entries.sortedBy { it.key })
                        append("op-effects ${h.hex} $op ${prettyPrintType(t)}\n")
                }
                r.buildTimeSummary?.let { s ->
                    append("comptime ${s.compileTime.map { it.hex }.sorted()} ${s.leaves.map { it.hex }.sorted()} ${s.asking.map { it.hex }.sorted()}\n")
                }
                r.performerEffects?.let { s ->
                    append("performers ${s.effectNames.entries.map { it.key.hex + "=" + it.value }.sorted()} " +
                        "${s.added.entries.map { it.key.hex + "=" + it.value.sorted() }.sorted()} ${s.byName.entries.map { it.key + "=" + it.value.sorted() }.sorted()}\n")
                }
                for (h in r.declarationHeaders) append("header ${h::class.simpleName} ${(h as? com.mezze.language.parsedast.ParsedTypeDecl)?.contentHash?.hex}\n")
            }
        }
    }

    /** The same sources checked with nothing kept. */
    private fun cold(appText: String): Run {
        val kept = store
        store = InMemoryMezzeStore()
        ModuleResolver.cacheStore = lazyOf(store)
        try {
            newProcess()
            return run(appText)
        } finally {
            store = kept
            ModuleResolver.cacheStore = lazyOf(kept)
            newProcess()
        }
    }

    private fun assertSameAsCold(warm: Run, appText: String) {
        val cold = cold(appText)
        assertEquals(cold.outcome, warm.outcome, "what checking says")
        assertEquals(cold.modules.keys, warm.modules.keys, "the modules checked")
        for (m in cold.modules.keys) assertEquals(cold.modules[m], warm.modules[m], "module $m as cold")
    }

    private fun <T> onThreads(threads: Int, body: () -> T): T {
        val was = ParallelModuleChecker.threads
        ParallelModuleChecker.threads = threads
        try {
            return body()
        } finally {
            ParallelModuleChecker.threads = was
        }
    }

    // A chain: app -> top -> mid -> low -> base, each using one value of the next.
    private fun writeChain() {
        write("base", """
            pub type Rec = { a: Int }
            pub let bump = { x: Int } -> x + 1
            pub let twice = { x: Int } -> x * 2
            pub let shape = { x: Int } -> { v = x }
        """)
        write("low", """
            use base
            pub let lo = { x: Int } -> base::bump { x = x } + 10
            pub let lshape = { x: Int } -> base::shape { x = x }
        """)
        write("mid", """
            use low
            pub let mi = { x: Int } -> low::lo { x = x } + 100
            pub let mshape = { x: Int } -> low::lshape { x = x }
        """)
        write("top", """
            use mid
            pub let tp = { x: Int } -> mid::mi { x = x } * 3
        """)
        // Imports `base`, uses only `twice`.
        write("side", """
            use base
            pub let sd = { x: Int } -> base::twice { x = x }
        """)
    }

    private val chainApp = """
        use top::{ tp }
        use side::{ sd }
        let a = {} -> tp { x = 1 } + sd { x = 2 }
    """

    // 0 ----------------------------------------------------------------------
    // A module read back from the store is decoded when something reads its
    // exports, types or summaries — not when it is found to hold.

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `an edit run decodes the interfaces the app reads, not those of modules reused by interface`(threads: Int) = onThreads(threads) {
        writeChain()
        run(chainApp)

        edit("base", "x + 1", "x + 2")
        newProcess()
        val warm = run(chainApp)
        assertEquals(setOf("base"), warm.checked)
        assertEquals(setOf("low", "mid", "top"), warm.reused, "re-pointed, not decoded")
        // The app imports `top` and `side`. `low` and `mid` are above the edit, taken by their traces: nothing reads them.
        assertEquals(setOf("top", "side"), warm.decoded)
        assertSameAsCold(warm, chainApp)
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a module checked again reads the interfaces of what it imports and no others`(threads: Int) = onThreads(threads) {
        writeChain()
        run(chainApp)

        edit("mid", "+ 100", "+ 101")
        newProcess()
        val warm = run(chainApp)
        assertEquals(setOf("mid"), warm.checked)
        // `mid` imports `low`; the app imports `top` and `side`. `base` is imported by none of those being checked.
        assertEquals(setOf("low", "top", "side"), warm.decoded)
        assertSameAsCold(warm, chainApp)
    }

    // 1 ----------------------------------------------------------------------

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a body edited below a chain of four checks that module alone, and gives what cold gives`(threads: Int) = onThreads(threads) {
        writeChain()
        val first = run(chainApp)
        assertTrue(first.outcome.startsWith("OK"), first.outcome)
        assertEquals(setOf("base", "low", "mid", "top", "side"), first.checked)

        edit("base", "x + 1", "x + 2")
        newProcess()
        val warm = run(chainApp)
        assertEquals(setOf("base"), warm.checked, "only the edited module is checked")
        // Each of them references what changed, so each has a new identity — and is reused.
        assertEquals(setOf("low", "mid", "top"), warm.reused)
        for (m in listOf("low", "mid", "top"))
            assertNotEquals(first.modules[m]!!.lineSequence().first(), warm.modules[m]!!.lineSequence().first(), "$m's identity changed")
        assertSameAsCold(warm, chainApp)

        // Run again with nothing changed: still nothing but what was reused, and the same.
        newProcess()
        val again = run(chainApp)
        assertEquals(emptySet<String>(), again.checked)
        assertSameAsCold(again, chainApp)
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `in one process, as the editor keeps it, a body edit checks that module alone`(threads: Int) = onThreads(threads) {
        writeChain()
        assertTrue(run(chainApp).outcome.startsWith("OK"))
        edit("base", "x + 1", "x + 2")
        ModuleTypeChecker.invalidateModulePaths(listOf("base"))
        ModuleResolver.invalidateModulePaths(listOf("base"))
        val warm = run(chainApp)
        assertEquals(setOf("base"), warm.checked)
        assertEquals(setOf("low", "mid", "top"), warm.reused)
        assertSameAsCold(warm, chainApp)
    }

    @Test
    fun `a reused module's body, asked for, is checked again and is what cold gives`() {
        writeChain()
        run(chainApp)
        edit("base", "x + 1", "x + 2")
        newProcess()
        val warm = run(chainApp)
        assertTrue("mid" in warm.reused)
        val body = ModuleTypeChecker.getAllCachedModules().getValue("mid").typedModule!!
        assertTrue("mid" in ResolverStats.checked, "asked for, the body is checked again")
        val kept = store
        store = InMemoryMezzeStore(); ModuleResolver.cacheStore = lazyOf(store)
        try {
            newProcess()
            run(chainApp)
            val coldBody = ModuleTypeChecker.getAllCachedModules().getValue("mid").typedModule!!
            assertEquals(coldBody.hash, body.hash)
            assertEquals(coldBody.decls.map { it.hash }, body.decls.map { it.hash })
        } finally {
            store = kept; ModuleResolver.cacheStore = lazyOf(kept)
        }
    }

    // 2 ----------------------------------------------------------------------

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a changed type re-checks its users only`(threads: Int) = onThreads(threads) {
        writeChain()
        val app = """
            use mid::{ mshape }
            use side::{ sd }
            use top::{ tp }
            let a = {} -> sd { x = tp { x = 1 } }
            let b = {} -> mshape { x = 1 }
        """
        assertTrue(run(app).outcome.startsWith("OK"))
        edit("base", "pub let shape = { x: Int } -> { v = x }", "pub let shape = { x: Int } -> { v = x, w = x }")
        newProcess()
        val warm = run(app)
        // `low` and `mid` name what changed; `side` imports `base` but not `shape`; `top` names neither.
        assertEquals(setOf("base", "low", "mid"), warm.checked)
        assertTrue("side" !in warm.checked && "top" !in warm.checked)
        assertSameAsCold(warm, app)
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a value added that is not pub checks that module alone`(threads: Int) = onThreads(threads) {
        writeChain()
        assertTrue(run(chainApp).outcome.startsWith("OK"))
        edit("base", "pub let twice", "let hidden = { x: Int } -> x - 1\npub let twice")
        newProcess()
        val warm = run(chainApp)
        assertEquals(setOf("base"), warm.checked, "nothing that imports `base` can see `hidden`")
        assertSameAsCold(warm, chainApp)
    }

    @Test
    fun `a module that names in a use a value added that is not pub is told what cold tells it`() {
        writeChain()
        edit("mid", "use low", "use low\nuse base::{ hidden }")
        val missing = run(chainApp)
        assertTrue(missing.outcome.startsWith("ERR"), missing.outcome)
        edit("base", "pub let twice", "let hidden = { x: Int } -> x - 1\npub let twice")
        newProcess()
        val private = run(chainApp)
        assertTrue(private.outcome.startsWith("ERR"), private.outcome)
        assertNotEquals(missing.outcome, private.outcome)
        assertSameAsCold(private, chainApp)
    }

    @Test
    fun `a changed type that breaks a module two imports above is reported as cold reports it`() {
        writeChain()
        assertTrue(run(chainApp).outcome.startsWith("OK"))
        edit("base", "pub let bump = { x: Int } -> x + 1", "pub let bump = { x: Int } -> \"one\"")
        newProcess()
        val broken = run(chainApp)
        assertTrue(broken.outcome.startsWith("ERR"), broken.outcome)
        assertSameAsCold(broken, chainApp)
        edit("base", "pub let bump = { x: Int } -> \"one\"", "pub let bump = { x: Int } -> x + 1")
        newProcess()
        val healed = run(chainApp)
        assertTrue(healed.outcome.startsWith("OK"), healed.outcome)
        assertSameAsCold(healed, chainApp)
    }

    // 3 ----------------------------------------------------------------------
    // A dependency's interface changes while its plain type, or its user's text,
    // stays the same: the user is checked again.

    private fun interfaceChange(dep: String, before: String, after: String, user: String, app: String) {
        write("dep", before)
        write("user", user)
        val first = run(app)
        assertTrue("user" in first.checked)
        write("dep", after)
        newProcess()
        val warm = run(app)
        assertTrue("user" in warm.checked, "the user is checked again: checked ${warm.checked}, reused ${warm.reused}: ${warm.outcome} / first ${first.outcome}")
        assertSameAsCold(warm, app)
        // And back.
        write("dep", before)
        newProcess()
        // (Its first result, kept, holds again: taken or checked, it is what cold gives.)
        assertSameAsCold(run(app), app)
    }

    @Test
    fun `an effect added to a value's row re-checks its users`() = interfaceChange("dep",
        """
            use std::effects::log::{ println }
            pub let fx = { x: Int } -> x + 1
        """,
        """
            use std::effects::log::{ println }
            pub let fx = { x: Int } -> do
              println { msg = "hi" }
              x + 1
        """,
        "use dep\npub let ux = { x: Int } -> dep::fx { x = x }",
        "use user::{ ux }\nlet a = {} -> ux { x = 1 }",
    )

    @Test
    fun `an ability constraint added re-checks its users`() = interfaceChange("dep",
        "pub let sh: { x: 'a } -> 'a = { x } -> x",
        "pub let sh: { x: 'a } with Ord 'a -> 'a = { x } -> x",
        "use dep\npub type Bx = { v: Int }\npub let us = { b: Bx } -> dep::sh { x = b }",
        "use user::{ us }\nlet a = {} -> us { b = { v = 1 } }",
    )

    @Test
    fun `pub removed re-checks its users`() = interfaceChange("dep",
        "pub let gone = { x: Int } -> x",
        "let gone = { x: Int } -> x",
        "use dep\npub let ug = { x: Int } -> dep::gone { x = x }",
        "use user::{ ug }\nlet a = {} -> ug { x = 1 }",
    )

    @Test
    fun `an annotation that makes a polymorphic value monomorphic re-checks its users`() = interfaceChange("dep",
        "pub let idf = { x } -> x",
        "pub let idf: { x: Int } -> Int = { x } -> x",
        "use dep\npub let ui = {} -> dep::idf { x = \"s\" }",
        "use user::{ ui }\nlet a = {} -> ui {}",
    )

    @Test
    fun `a field added behind an open row re-checks its users`() = interfaceChange("dep",
        "pub let rd = { r: { id: Int, ... } } -> r.id",
        "pub let rd = { r: { id: Int, name: Str, ... } } -> r.id",
        "use dep\npub let ur = {} -> dep::rd { r = { id = 1 } }",
        "use user::{ ur }\nlet a = {} -> ur {}",
    )

    @Test
    fun `an impl added in a dependency re-checks its users`() = interfaceChange("dep",
        "ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |",
        "ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |\nimpl Render for Kind where { render = { it } -> \"kind\" }",
        "use dep::{ Kind, Render }\npub let go = { k: Kind } -> k.render {}",
        "use user::{ go }\nlet a = {} -> go { k = MkKind }",
    )

    @Test
    fun `an impl's header changed in a dependency re-checks its users`() = interfaceChange("dep",
        "ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |\npub type Other = | MkOther |\nimpl Render for Kind where { render = { it } -> \"kind\" }",
        "ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |\npub type Other = | MkOther |\nimpl Render for Other where { render = { it } -> \"kind\" }",
        "use dep::{ Kind, Render }\npub let go = { k: Kind } -> k.render {}",
        "use user::{ go }\nlet a = {} -> go { k = MkKind }",
    )

    @Test
    fun `an impl two imports away re-checks a module whose identity it does not move`() {
        // `user` reaches `Kind2` only through `wrap`; the impl lives with the type in
        // `kinds`, which `user` does not import. Removing it moves no identity of
        // `user` — no name `user` resolves changes — but what it can discharge does.
        write("ren", "pub type Unit0 = | U0 |\nability Render for 'a where { render: {it: 'a} -> Str }")
        write("kinds", "use ren::{ Render }\npub type Kind2 = | MkKind2 |\nimpl Render for Kind2 where { render = { it } -> \"kind\" }")
        write("wrap", "use kinds::{ Kind2 }\npub let mk = {} -> MkKind2")
        write("user", "use ren::{ Render }\nuse wrap\npub let go = {} -> wrap::mk {}.render {}")
        val app = "use user::{ go }\nlet a = {} -> go {}"
        val first = run(app)
        assertTrue(first.outcome.startsWith("OK"), first.outcome)
        edit("kinds", "impl Render for Kind2 where { render = { it } -> \"kind\" }", "")
        newProcess()
        val warm = run(app)
        assertEquals(first.modules["user"]!!.lineSequence().first().substringBefore(" resolver"),
            "identity " + ModuleResolver.snapshotUnread(World.DEFAULT)["user"]?.identity?.hex, "the premise: `user`'s identity is unchanged")
        assertTrue("user" in warm.checked, "checked ${warm.checked}: ${warm.outcome}")
        assertSameAsCold(warm, app)
    }

    @Test
    fun `an associated type changed in an impl re-checks its users`() = interfaceChange("dep",
        "effect Store having 'item where { get: {} -> 'item <Store> }\nimpl Store for MemStore having 'item = Int where { get = {} -> 1 }",
        "effect Store having 'item where { get: {} -> 'item <Store> }\nimpl Store for MemStore having 'item = Str where { get = {} -> \"1\" }",
        "use dep::{ Store, MemStore }\npub let ug = {} -> perform MemStore in Store.get {} + 1",
        "use user::{ ug }\nlet a = {} -> ug {}",
    )

    @Test
    fun `an inherent method added to a type re-checks its users`() = interfaceChange("dep",
        "pub type Box = { v: Int }",
        "pub type Box = { v: Int }\nimpl Box where { bump = { it } -> it.v + 1 }",
        "use dep::{ Box }\npub let ub = { b: Box } -> b.bump {}",
        "use user::{ ub }\nlet a = {} -> ub { b = { v = 1 } }",
    )

    @Test
    fun `an effect operation's signature changed re-checks its users`() = interfaceChange("dep",
        "effect Tick where { tick: {} -> Int <Tick> }\nimpl Tick for RealTick where { tick = {} -> 1 }",
        "effect Tick where { tick: {} -> Str <Tick> }\nimpl Tick for RealTick where { tick = {} -> \"1\" }",
        "use dep::{ Tick, RealTick }\npub let ut = {} -> perform RealTick in Tick.tick {} + 1",
        "use user::{ ut }\nlet a = {} -> ut {}",
    )

    @Test
    fun `a performer changed re-checks its users`() = interfaceChange("dep",
        "use std::effects::log::{ println }\neffect Tick where { tick: {} -> Int <Tick> }\nimpl Tick for RealTick where { tick = {} -> 1 }",
        "use std::effects::log::{ println }\neffect Tick where { tick: {} -> Int <Tick> }\nimpl Tick for RealTick where { tick = {} -> do\n  println { msg = \"t\" }\n  1\n}",
        "use dep::{ Tick, RealTick }\npub let ut = {} -> perform RealTick in Tick.tick {}",
        "use user::{ ut }\nlet a = {} -> ut {}",
    )

    // 4 ----------------------------------------------------------------------

    /** What lowering [appText] gives: every function, IR and all, by hash. */
    private fun lowered(appText: String): List<com.mezze.language.truffleir.FunctionIR> {
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText.trimIndent() + "\n", "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        assertTrue(result is TypeChecker.TypeCheckResult.Success, "$result")
        return (result as TypeChecker.TypeCheckResult.Success).loweredFunctions.orEmpty().sortedBy { it.hash.hex }
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `lowering after a cutoff gives exactly the IR a cold lowering gives`(threads: Int) = onThreads(threads) {
        writeChain()
        run(chainApp)
        edit("base", "x + 1", "x + 2")
        newProcess()
        val warm = run(chainApp)
        assertEquals(setOf("low", "mid", "top"), warm.reused, "the premise: reused by interface")
        Lowering.enabled = true
        try {
            // In the same process, as `mez dev` and the editor keep it: the reused results are in memory.
            val inProcess = lowered(chainApp)
            // A new process lowering over the store the cutoff left.
            newProcess()
            val afterStore = lowered(chainApp)
            val kept = store
            store = InMemoryMezzeStore(); ModuleResolver.cacheStore = lazyOf(store)
            val cold = try { newProcess(); lowered(chainApp) } finally { store = kept; ModuleResolver.cacheStore = lazyOf(kept) }
            assertTrue(cold.isNotEmpty())
            assertEquals(cold.map { it.hash.hex }, inProcess.map { it.hash.hex }, "the functions, in process")
            assertEquals(cold, inProcess, "their IR, in process")
            assertEquals(cold.map { it.hash.hex }, afterStore.map { it.hash.hex }, "the functions, from the store")
            assertEquals(cold, afterStore, "their IR, from the store")
        } finally {
            Lowering.enabled = false
        }
    }

    // 6 ----------------------------------------------------------------------

    @Test
    fun `a trace written by another compiler is not taken`() {
        writeChain()
        run(chainApp)
        edit("base", "x + 1", "x + 2")
        ModuleResolver.compilerTag = "test-b"
        newProcess()
        val warm = run(chainApp)
        assertTrue(warm.reused.isEmpty(), "reused ${warm.reused}")
        assertTrue(setOf("low", "mid", "top").all { it in warm.checked }, "checked ${warm.checked}")
        assertSameAsCold(warm, chainApp)
    }

    @Test
    fun `where IR is wanted, a module whose identity moved is checked`() {
        writeChain()
        run(chainApp)
        edit("base", "x + 1", "x + 2")
        newProcess()
        Lowering.enabled = true
        try {
            val warm = run(chainApp)
            assertTrue(warm.reused.isEmpty(), "reused ${warm.reused}")
            assertTrue(setOf("base", "low", "mid", "top").all { it in warm.checked }, "checked ${warm.checked}")
        } finally {
            Lowering.enabled = false
        }
    }
}
