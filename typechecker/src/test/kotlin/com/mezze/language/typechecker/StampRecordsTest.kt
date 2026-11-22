package com.mezze.language.typechecker

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A module whose source and imports are unchanged since it was stamped is read
 * from its stamp record: not parsed, not stamped. Every test here compares what
 * the record path produces with what a COLD run of the same project produces —
 * the trees, the fingerprints, and what checking says — because a stale record
 * is a wrong answer given silently.
 *
 * "A new process" is a cleared resolver and checker cache over the same store:
 * the stdlib stays, as it does across a clear.
 */
class StampRecordsTest {

    @TempDir
    lateinit var project: Path

    private var store = InMemoryMezzeStore()

    private val files = mapOf(
        "base" to """
            pub type Box = { v: Int }
            pub let double = { x: Int } -> x * 2
            pub let triple = { x: Int } -> x * 3
            pub let spare = { x: Int } -> x + 100
        """,
        "mid" to """
            use base::{ double }
            pub let quad = { x: Int } -> double { x = x }
            pub let seven = { x: Int } -> x + 7
        """,
        "other" to """
            use base::{ triple }
            pub let nine = { x: Int } -> triple { x = triple { x = x } }
            pub let one = { x: Int } -> x + 1
        """,
        "top" to """
            use mid::{ quad, seven }
            pub let go = { x: Int } -> quad { x = seven { x = x } } + 1
        """,
    )

    private val app = """
        use top::{ go }
        use other::{ nine }
        let a = {} -> go { x = 1 }
        let b = {} -> nine { x = 2 }
    """.trimIndent()

    @BeforeEach
    fun setUp() {
        ModuleResolver.cacheStore = lazyOf(store)
        ModuleResolver.compilerTag = "test-a"
        Lowering.enabled = false
        newProcess()
        for ((name, text) in files) project.resolve("$name.mz").writeText(text.trimIndent())
    }

    @AfterEach
    fun tearDown() {
        ModuleResolver.cacheStore = null
        ModuleResolver.compilerTag = ""
        ModuleResolver.clearOverlay(World.DEFAULT)
        Lowering.enabled = true
        newProcess()
    }

    private fun newProcess() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
    }

    /** What checking the app says, and the project's modules as stamped by it. */
    private class Run(
        val outcome: String,
        val trees: Map<String, ParsedModule>,
        val fingerprints: Map<String, String>,
        /** The modules whose trees were read, before this test looked at all of them. */
        val treesRead: Set<String>,
    )

    private fun run(): Run {
        ResolverStats.reset()
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app, "app.mz"), project, enablePrelude = true)
        CheckedModuleCache.flush()
        val outcome = when (result) {
            is TypeChecker.TypeCheckResult.Success ->
                "OK\n" + result.typedModule!!.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                    .joinToString("\n") { it.name + ": " + com.mezze.language.ast.prettyPrintType(it.scheme.type) }
            is TypeChecker.TypeCheckResult.Failure -> "ERR\n" + result.errors.joinToString("\n") { it.message ?: "" }
        }
        val read = ResolverStats.treesRead.toSet()
        return Run(outcome, projectTrees(), projectFingerprints(), read)
    }

    private fun projectTrees(): Map<String, ParsedModule> =
        ModuleResolver.getAllStampedSources().filter { !ModulePathConventions.isStdlib(it.modulePath) }.associate { it.modulePath to it.module }

    private fun projectFingerprints(): Map<String, String> =
        ModuleResolver.snapshot().filterKeys { !ModulePathConventions.isStdlib(it) }.mapValues { it.value.identity!!.hex }

    /** The same project checked with no record to read: what the record path must equal. */
    private fun cold(): Run {
        val kept = store
        store = InMemoryMezzeStore()
        ModuleResolver.cacheStore = lazyOf(store)
        try {
            newProcess()
            return run()
        } finally {
            store = kept
            ModuleResolver.cacheStore = lazyOf(kept)
            newProcess()
        }
    }

    private fun edit(file: String, from: String, to: String) {
        val p = project.resolve("$file.mz")
        val text = Files.readString(p)
        assertTrue(from in text, "$file does not contain `$from`")
        p.writeText(text.replace(from, to))
    }

    private fun parsed() = ResolverStats.parsed.toSet()
    private fun stamped() = ResolverStats.stamped.toSet()

    private fun assertSameAsCold(afterRecords: Run) {
        val cold = cold()
        assertEquals(cold.outcome, afterRecords.outcome, "what checking says")
        assertEquals(cold.fingerprints, afterRecords.fingerprints, "every module's fingerprint")
        assertEquals(cold.trees, afterRecords.trees, "every stamped tree")
    }

    // 1 ----------------------------------------------------------------------

    @Test
    fun `an unchanged project run again parses and stamps nothing`() {
        val first = run()
        assertEquals(listOf("base", "mid", "other", "top"), ResolverStats.parsed.toList().sorted(), "a cold run parses every module once")
        assertEquals(setOf("base", "mid", "other", "top"), parsed(), "a cold run parses every module")
        assertEquals(setOf("base", "mid", "other", "top"), stamped())
        assertTrue(first.outcome.startsWith("OK"), first.outcome)

        newProcess()
        val second = run()
        assertEquals(emptySet<String>(), parsed(), "nothing is parsed")
        assertEquals(0, ResolverStats.stampedDecls.get(), "no declaration is stamped")
        assertEquals(emptySet<String>(), stamped())
        assertEquals(setOf("base", "mid", "other", "top"), ResolverStats.recordHits.toSet())
        // Only the modules the app imports are read — the rest answer from their records.
        assertTrue(second.treesRead.all { it in setOf("top", "other") }, "trees read: ${second.treesRead}")
        assertEquals(first.outcome, second.outcome)
        assertEquals(first.fingerprints, second.fingerprints)
        assertEquals(first.trees, second.trees)
    }

    @Test
    fun `checking ahead on several threads reads the tree of no module it need not`() {
        val first = run()
        val threads = com.mezze.language.typechecker.module.ParallelModuleChecker.threads
        com.mezze.language.typechecker.module.ParallelModuleChecker.threads = 4
        try {
            newProcess()
            val second = run()
            assertEquals(emptySet<String>(), parsed())
            assertTrue(second.treesRead.all { it in setOf("top", "other") }, "trees read: ${second.treesRead}")
            assertEquals(first.outcome, second.outcome)
        } finally {
            com.mezze.language.typechecker.module.ParallelModuleChecker.threads = threads
        }
    }

    // 2 ----------------------------------------------------------------------

    @Test
    fun `editing a body nothing references parses and stamps that module alone`() {
        run()
        edit("base", "x + 100", "x + 101")
        newProcess()
        val after = run()
        assertEquals(setOf("base"), parsed())
        assertEquals(setOf("base"), stamped())
        assertSameAsCold(after)
    }

    @Test
    fun `editing a body re-stamps what references it and keeps the rest`() {
        val before = run()
        edit("base", "x * 3", "x * 4")
        newProcess()
        val after = run()
        // `other` uses `triple`: its identity changes. `mid` and `top` do not use it.
        assertEquals(setOf("base", "other"), parsed())
        assertEquals(setOf("base", "other"), stamped())
        assertEquals(before.fingerprints.getValue("mid"), after.fingerprints.getValue("mid"))
        assertEquals(before.fingerprints.getValue("top"), after.fingerprints.getValue("top"))
        assertNotEquals(before.fingerprints.getValue("other"), after.fingerprints.getValue("other"))
        assertNotEquals(before.fingerprints.getValue("base"), after.fingerprints.getValue("base"))
        assertSameAsCold(after)
    }

    // 3 ----------------------------------------------------------------------

    @Test
    fun `a changed type in a bottom module is reported two imports above exactly as a cold check reports it`() {
        assertTrue(run().outcome.startsWith("OK"))
        // `quad` now returns Str, so `top`'s `quad … + 1` no longer type-checks.
        edit("base", "pub let double = { x: Int } -> x * 2", "pub let double = { x: Int } -> \"two\"")
        newProcess()
        val after = run()
        assertTrue(after.outcome.startsWith("ERR"), "no stale success: ${after.outcome}")
        assertSameAsCold(after)
        // And back: the cached failure is not what an unchanged project gives.
        edit("base", "pub let double = { x: Int } -> \"two\"", "pub let double = { x: Int } -> x * 2")
        newProcess()
        val healed = run()
        assertTrue(healed.outcome.startsWith("OK"), healed.outcome)
        assertSameAsCold(healed)
    }

    // 4 ----------------------------------------------------------------------

    @Test
    fun `adding a declaration gives dependents what a cold run gives`() {
        run()
        edit("base", "pub let spare", "pub let extra = { x: Int } -> x\npub let spare")
        newProcess()
        assertSameAsCold(run())
    }

    @Test
    fun `removing a declaration that is used is an error exactly as cold`() {
        run()
        edit("base", "pub let triple = { x: Int } -> x * 3\n", "")
        newProcess()
        val after = run()
        assertTrue(after.outcome.startsWith("ERR"), after.outcome)
        assertSameAsCold(after)
    }

    @Test
    fun `renaming a declaration and its uses gives dependents what a cold run gives`() {
        run()
        edit("base", "triple", "thrice")
        edit("other", "triple", "thrice")
        newProcess()
        val after = run()
        assertTrue(after.outcome.startsWith("OK"), after.outcome)
        assertSameAsCold(after)
    }

    @Test
    fun `changing an import list gives the module what a cold run gives`() {
        run()
        edit("other", "use base::{ triple }", "use base::{ triple, double }")
        edit("other", "pub let one = { x: Int } -> x + 1", "pub let one = { x: Int } -> double { x = x }")
        newProcess()
        val after = run()
        assertTrue(after.outcome.startsWith("OK"), after.outcome)
        assertEquals(setOf("other"), parsed())
        assertSameAsCold(after)
    }

    @Test
    fun `a module import replaced by a selective one gives what a cold run gives`() {
        edit("mid", "use base::{ double }", "use base")
        edit("mid", "double { x = x }", "base::double { x = x }")
        run()
        edit("mid", "use base\n", "use base::{ double }\n")
        edit("mid", "base::double", "double")
        newProcess()
        assertSameAsCold(run())
    }

    @Test
    fun `adding an impl in a dependency changes what its dependents are stamped with`() {
        project.resolve("kind.mz").writeText("ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |\n")
        project.resolve("user.mz").writeText("use kind::{ Kind, Render }\npub let go = { k: Kind } -> k.render {}\n")
        ModuleResolver(project).resolveModule("user")
        CheckedModuleCache.flush()
        val before = ModuleResolver.snapshot().getValue("user").identity

        project.resolve("kind.mz").writeText(
            "ability Render for 'a where { render: {it: 'a} -> Str }\npub type Kind = | MkKind |\nimpl Render for Kind where { render = { it } -> \"kind\" }\n",
        )
        newProcess()
        ResolverStats.reset()
        ModuleResolver(project).resolveModule("user")
        val after = ModuleResolver.snapshot().getValue("user").identity
        val withRecords = projectTrees()
        assertNotEquals(before, after, "`user` is stamped against an impl that answers `render` now")
        assertTrue("user" in stamped(), "stamped: ${stamped()}")

        val kept = store
        store = InMemoryMezzeStore(); ModuleResolver.cacheStore = lazyOf(store)
        newProcess()
        ModuleResolver(project).resolveModule("user")
        assertEquals(projectTrees(), withRecords)
        assertEquals(after, ModuleResolver.snapshot().getValue("user").identity)
        store = kept; ModuleResolver.cacheStore = lazyOf(kept)
    }

    @Test
    fun `modules that import each other are restored, and stamped again, as one`() {
        project.resolve("c1.mz").writeText("use c2::{ g }\npub let f = { x: Int } -> g { x = x }\n")
        project.resolve("c2.mz").writeText("use c1::{ f }\npub let g = { x: Int } -> x + 1\n")
        ResolverStats.reset()
        ModuleResolver(project).resolveModule("c1")
        CheckedModuleCache.flush()
        assertEquals(setOf("c1", "c2"), stamped())

        newProcess(); ResolverStats.reset()
        ModuleResolver(project).resolveModule("c1")
        assertEquals(emptySet<String>(), parsed())
        assertEquals(0, ResolverStats.stampedDecls.get())

        // A change to one is a change to the group.
        project.resolve("c2.mz").writeText("use c1::{ f }\npub let g = { x: Int } -> x + 2\n")
        newProcess(); ResolverStats.reset()
        ModuleResolver(project).resolveModule("c1")
        assertEquals(setOf("c1", "c2"), stamped())
        val withRecords = projectTrees()
        val kept = store
        store = InMemoryMezzeStore(); ModuleResolver.cacheStore = lazyOf(store)
        newProcess()
        ModuleResolver(project).resolveModule("c1")
        assertEquals(projectTrees(), withRecords)
        store = kept; ModuleResolver.cacheStore = lazyOf(kept)
    }

    // 5 ----------------------------------------------------------------------

    @Test
    fun `a record written by another compiler is ignored`() {
        val first = run()
        ModuleResolver.compilerTag = "test-b"
        newProcess()
        val second = run()
        assertEquals(setOf("base", "mid", "other", "top"), parsed(), "every module is parsed again")
        assertEquals(first.fingerprints, second.fingerprints)
        assertEquals(first.trees, second.trees)
    }

    @Test
    fun `a record written under another hash scheme or layout is ignored`() {
        run()
        val bytes = store.getStampRecord("base")!!
        assertTrue(StampRecord.decode(bytes, "test-a") != null)
        assertNull(StampRecord.decode(bytes, "test-b"))
        // The layout number and the hash scheme are the first two ints.
        fun withInt(at: Int, value: Int) = bytes.copyOf().also { b -> for (i in 0..3) b[at + i] = (value shr (24 - 8 * i)).toByte() }
        assertNull(StampRecord.decode(withInt(0, StampRecord.FORMAT + 1), "test-a"), "another layout")
        assertNull(StampRecord.decode(withInt(4, com.mezze.language.ast.hashing.HashScheme.VERSION + 1), "test-a"), "another hash scheme")
        assertNull(StampRecord.decode(bytes.copyOf(bytes.size / 2), "test-a"), "a truncated record")
    }

    // overlays ---------------------------------------------------------------

    @Test
    fun `an overlaid module never reads or writes a record keyed by the file on disk`() {
        run()
        val recordBefore = store.getStampRecord("base")!!.toList()
        val edited = Files.readString(project.resolve("base.mz")).replace("x * 3", "x * 5")
        newProcess()
        ModuleResolver.overlaySource(World.DEFAULT, "base", edited)
        val overlaid = run()
        assertTrue("base" in parsed(), "the overlay text is parsed, not the record read")
        assertEquals(recordBefore, store.getStampRecord("base")!!.toList(), "and no record is written under an overlay")
        // Same as the edit made on disk, checked cold.
        ModuleResolver.clearOverlay(World.DEFAULT)
        project.resolve("base.mz").writeText(edited)
        val kept = store
        store = InMemoryMezzeStore(); ModuleResolver.cacheStore = lazyOf(store)
        newProcess()
        val onDisk = run()
        store = kept; ModuleResolver.cacheStore = lazyOf(kept)
        assertEquals(onDisk.outcome, overlaid.outcome)
        assertEquals(onDisk.fingerprints, overlaid.fingerprints)
    }

    @Test
    fun `nothing is read from a record when there is no store`() {
        run()
        ModuleResolver.cacheStore = null
        newProcess()
        run()
        assertEquals(setOf("base", "mid", "other", "top"), parsed())
        assertFalse(ResolverStats.recordHits.isNotEmpty())
    }
}
