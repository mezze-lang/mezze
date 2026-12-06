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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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

    private fun run(appText: String = app): Run {
        ResolverStats.reset()
        val result = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText, "app.mz"), project, enablePrelude = true)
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
    private fun cold(appText: String = app): Run {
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

    private fun edit(file: String, from: String, to: String) {
        val p = project.resolve("$file.mz")
        val text = Files.readString(p)
        assertTrue(from in text, "$file does not contain `$from`")
        p.writeText(text.replace(from, to))
    }

    private fun parsed() = ResolverStats.parsed.toSet()
    private fun stamped() = ResolverStats.stamped.toSet()

    private fun assertSameAsCold(afterRecords: Run, appText: String = app) {
        val cold = cold(appText)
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

            // And on an edit run: the trees of the app's imports are read while the workers check, nothing else.
            edit("base", "x + 100", "x + 101")
            newProcess()
            val edited = run()
            assertEquals(setOf("top", "other"), edited.treesRead, "trees read on an edit run: ${edited.treesRead}")
            assertEquals(setOf("base"), stamped())
            assertSameAsCold(edited)
        } finally {
            com.mezze.language.typechecker.module.ParallelModuleChecker.threads = threads
        }
    }

    // 1b ---------------------------------------------------------------------
    // The records are read in one query per check, and validated from sources read
    // beside it; none of that changes what a module is restored as.

    @Test
    fun `restoring a project asks the store for its records once, not once per module`() {
        run()
        assertEquals(1, ResolverStats.recordBatches.get(), "a cold run reads the (empty) store once")

        newProcess()
        run()
        assertEquals(setOf("base", "mid", "other", "top"), ResolverStats.recordHits.toSet())
        assertEquals(1, ResolverStats.recordBatches.get(), "four modules restored from one read of the store")

        edit("base", "x + 100", "x + 101")
        newProcess()
        run()
        assertEquals(1, ResolverStats.recordBatches.get(), "and so is a check that stamps one of them")
    }

    @Test
    fun `an edited module is parsed once, though its source was read ahead`() {
        run()
        edit("base", "x + 100", "x + 101")
        newProcess()
        val after = run()
        assertEquals(listOf("base"), ResolverStats.parsed.toList(), "the module is parsed once, not again where it is stamped")
        assertEquals(setOf("base"), stamped())
        assertSameAsCold(after)
    }

    @Test
    fun `a record row that cannot be read costs that module its record and no other`() {
        val first = run()
        // `mid` has a row that is not a record: it is stamped again, and everything else restores.
        store.putStampedModule("mid", "garbage", ByteArray(40) { 7 }, ByteArray(1), ByteArray(1))
        newProcess()
        val after = run()
        assertEquals(setOf("mid"), parsed(), "only the module with no readable record is parsed")
        assertEquals(setOf("mid"), stamped())
        assertEquals(setOf("base", "other", "top"), ResolverStats.recordHits.toSet())
        assertEquals(first.fingerprints, after.fingerprints)
        assertSameAsCold(after)
    }

    @Test
    fun `a record saved in a check is the one a later read in that check gets`() {
        run()
        edit("base", "x + 100", "x + 101")
        newProcess()
        run()
        val newHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(Files.readString(project.resolve("base.mz")).toByteArray()).joinToString("") { "%02x".format(it) }
        // The batch was read before base was stamped; what the stamping saved replaces its row there.
        assertEquals(newHash, StampRecords.load("base")?.sourceHash)
    }

    @Test
    fun `an edit run reads the tree of each module the app imports, and of no other`() {
        run()
        edit("base", "x + 100", "x + 101")
        newProcess()
        val after = run()
        assertEquals(setOf("top", "other"), after.treesRead, "the app's own imports are read; base was stamped, mid is not needed")
        assertSameAsCold(after)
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

    // 3b ---------------------------------------------------------------------
    // A module's identity covers what its declarations reference, not everything
    // it imports. A module whose import breaks in a declaration it never names is
    // unchanged — and its kept result must still not be taken while that import
    // fails: cold, the import's errors reach the app through it.

    /** app -> top3 -> upper -> midl -> low; each uses only the first declaration of the next. */
    private fun writeChain() {
        project.resolve("low.mz").writeText(
            "pub let used = { x: Int } -> x + 1\npub let bent = { a: Int, b: Int } -> a + b\n",
        )
        project.resolve("midl.mz").writeText(
            "use low\npub let keep = { x: Int } -> low::used { x = x }\n" +
                "pub let breaks = { x: Int } -> low::bent { a = x, b = 1 } + 6\n",
        )
        project.resolve("upper.mz").writeText("use midl\npub let go = { x: Int } -> midl::keep { x = x }\n")
        project.resolve("top3.mz").writeText("use upper\npub let run = { x: Int } -> upper::go { x = x }\n")
    }

    private val viaUpper = "use upper::{ go }\nlet a = {} -> go { x = 1 }\n"
    private val viaTop3 = "use top3::{ run }\nlet a = {} -> run { x = 1 }\n"

    private fun <T> onThreads(threads: Int, body: () -> T): T {
        val was = com.mezze.language.typechecker.module.ParallelModuleChecker.threads
        com.mezze.language.typechecker.module.ParallelModuleChecker.threads = threads
        try {
            return body()
        } finally {
            com.mezze.language.typechecker.module.ParallelModuleChecker.threads = was
        }
    }

    /** Check [appText], break the chain with [from] -> [to] in [file], and check again, then heal. */
    private fun breakAndHeal(appText: String, file: String, from: String, to: String, unchanged: List<String>) {
        val first = run(appText)
        assertTrue(first.outcome.startsWith("OK"), first.outcome)
        edit(file, from, to)
        newProcess()
        val broken = run(appText)
        // The premise: the modules above the break are unchanged, so their kept
        // results key as they did.
        for (m in unchanged) assertEquals(first.fingerprints.getValue(m), broken.fingerprints.getValue(m), "$m is unchanged")
        assertTrue(broken.outcome.startsWith("ERR"), "no stale success: ${broken.outcome}")
        assertSameAsCold(broken, appText)
        edit(file, to, from)
        newProcess()
        val healed = run(appText)
        assertTrue(healed.outcome.startsWith("OK"), healed.outcome)
        assertSameAsCold(healed, appText)
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `an import broken in a declaration its cached importer never names is reported as cold reports it`(threads: Int) = onThreads(threads) {
        writeChain()
        // `bent` returns Str now: `midl.breaks` (`bent … + 6`) no longer checks.
        // `upper` names only `midl::keep` — it is unchanged, and kept.
        breakAndHeal(viaUpper, "low", "pub let bent = { a: Int, b: Int } -> a + b", "pub let bent = { a: Int, b: Int } -> \"nope\"", listOf("upper"))
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `an import broken two levels below a cached importer is reported as cold reports it`(threads: Int) = onThreads(threads) {
        writeChain()
        // `midl` breaks; `upper` and `top3` above it are both unchanged and kept.
        breakAndHeal(viaTop3, "low", "pub let bent = { a: Int, b: Int } -> a + b", "pub let bent = { a: Int, b: Int } -> \"nope\"", listOf("upper", "top3"))
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `an error in a declaration nothing uses, below importers cached at every level, is reported as cold reports it`(threads: Int) = onThreads(threads) {
        writeChain()
        // `low` itself no longer checks, in a declaration nobody imports: `midl`,
        // `upper` and `top3` are all unchanged and kept.
        breakAndHeal(viaTop3, "low", "pub let used = { x: Int } -> x + 1\n", "pub let used = { x: Int } -> x + 1\npub let bad = { x: Int } -> x + \"s\"\n", listOf("midl", "upper", "top3"))
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `in one process, as the editor and mez dev keep it, a broken import below a checked importer is reported as cold reports it`(threads: Int) = onThreads(threads) {
        writeChain()
        val from = "pub let bent = { a: Int, b: Int } -> a + b"
        val to = "pub let bent = { a: Int, b: Int } -> \"nope\""
        assertTrue(run(viaTop3).outcome.startsWith("OK"))
        // No new process: `upper` and `top3` are still checked in memory, under
        // the identities they keep. The editor forgets only the saved file.
        edit("low", from, to)
        com.mezze.language.typechecker.module.ModuleTypeChecker.invalidateModulePaths(listOf("low"))
        val broken = run(viaTop3)
        assertTrue(broken.outcome.startsWith("ERR"), "no stale success: ${broken.outcome}")
        edit("low", to, from)
        com.mezze.language.typechecker.module.ModuleTypeChecker.invalidateModulePaths(listOf("low"))
        val healed = run(viaTop3)
        assertTrue(healed.outcome.startsWith("OK"), healed.outcome)
        edit("low", from, to)
        assertSameAsCold(broken, viaTop3)
    }

    @Test
    fun `an unchanged chain is confirmed from its records — nothing checked, no tree read`() {
        writeChain()
        run(viaTop3)
        newProcess()
        val again = run(viaTop3)
        assertTrue(again.outcome.startsWith("OK"), again.outcome)
        assertEquals(emptyList<String>(), ResolverStats.checked.toList(), "nothing is checked")
        assertEquals(emptySet<String>(), parsed())
        // Only the module the app imports is read — the rest are confirmed from their records.
        assertTrue(again.treesRead.all { it == "top3" }, "trees read: ${again.treesRead}")
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a broken module is checked once, however many import paths lead to it`(threads: Int) = onThreads(threads) {
        // Five layers of two, each module importing both of the layer below: 2^4
        // import paths from the top to the bottom. Every module fails once the
        // bottom does; each was checked once per path to it.
        val layers = 5
        for (l in 0 until layers) for (k in 0..1) {
            val name = "d${l}_$k"
            val text = if (l == 0) "pub let v = { x: Int } -> x + 1\n"
            else "use d${l - 1}_0\nuse d${l - 1}_1\npub let v = { x: Int } -> d${l - 1}_0::v { x = x } + d${l - 1}_1::v { x = x }\n"
            project.resolve("$name.mz").writeText(text)
        }
        val top = "use d${layers - 1}_0::{ v }\nlet a = {} -> v { x = 1 }\n"
        edit("d0_0", "x + 1", "\"broken\"")
        val broken = run(top)
        assertTrue(broken.outcome.startsWith("ERR"), broken.outcome)
        val counts = ResolverStats.checked.groupingBy { it }.eachCount().filterKeys { it.startsWith("d") }
        // Every module but the top layer's second, which nothing imports.
        assertEquals(2 * layers - 1, counts.size, "modules checked: $counts")
        assertEquals(counts.keys.associateWith { 1 }, counts, "checks per module")
        assertSameAsCold(broken, top)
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
    fun `a record keeps its hashes as raw bytes, not as hex text`() {
        run()
        val bytes = store.getStampRecord("base")!!
        val record = StampRecord.decode(bytes, "test-a")!!
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(record.identity.hex in text, "the identity is kept as its 32 bytes")
        for (id in record.decls.values) assertFalse(id.hex in text, "a declaration's identity is kept as its 32 bytes")
        assertTrue(record.decls.isNotEmpty())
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
