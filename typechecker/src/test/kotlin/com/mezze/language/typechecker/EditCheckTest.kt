package com.mezze.language.typechecker

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.EditCheck
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typechecker.module.ParallelModuleChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * A program checked again after an edit by what the edit reaches ([EditCheck]):
 * only the changed modules, those above them whose stamps move, and what those
 * import are read — and whenever it says the program's result stands, a check
 * of the program from nothing says the same of every module.
 *
 * "A new process" is a cleared resolver and checker cache over the same store.
 */
class EditCheckTest {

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
        TypeChecker.endContinued()
        newProcess()
    }

    private fun newProcess() {
        TypeChecker.clearCache()
        ModuleResolver.clearCache()
        ResolverStats.reset()
    }

    private fun write(name: String, text: String) = project.resolve("$name.mz").writeText(text.trimIndent() + "\n")

    private fun edit(file: String, from: String, to: String) {
        val p = project.resolve("$file.mz")
        val text = Files.readString(p)
        assertTrue(from in text, "$file does not contain `$from`")
        p.writeText(text.replace(from, to))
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

    /** What checking [appText] says, and every project module it leaves checked, identities and types. */
    private fun check(appText: String): Pair<String, Map<String, String>> {
        val result = try {
            TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(appText.trimIndent() + "\n", "app.mz"), project, enablePrelude = true)
        } catch (e: ModuleError) {
            return "THROWN\n${e.message}" to emptyMap()
        }
        CheckedModuleCache.flush()
        val outcome = when (result) {
            is TypeChecker.TypeCheckResult.Success ->
                "OK\n" + result.typedModule!!.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                    .joinToString("\n") { it.name + ": " + prettyPrintType(it.scheme.type) + " " + it.hash.hex }
            is TypeChecker.TypeCheckResult.Failure -> "ERR\n" + result.errors.joinToString("\n") { it.message ?: "" }
        }
        return outcome to describeModules()
    }

    private fun describeModules(): Map<String, String> {
        val identities = ModuleResolver.snapshotUnread(World.DEFAULT).filterKeys { !ModulePathConventions.isStdlib(it) }
        return ModuleTypeChecker.getAllCachedModules().filterKeys { !ModulePathConventions.isStdlib(it) }.mapValues { (path, r) ->
            buildString {
                append("identity ").append(r.identity?.hex).append(" resolver ").append(identities[path]?.identity?.hex).append('\n')
                for ((k, e) in r.exports.entries.sortedBy { it.key })
                    append("export $k ${e.type} ${e.originalName} ${e.visibility} ${e.contentHash.hex} ${prettyPrintType(e.mezzeType)}\n")
                for ((k, t) in r.typeContext.entries.sortedBy { it.key }) append("context $k ${prettyPrintType(t)}\n")
            }
        }
    }

    /** What a check prints of [outcome]: each value's name and type, without its identity. */
    private fun said(outcome: String) = outcome.lines().joinToString("\n") { it.substringBeforeLast(' ') }

    /** The same sources checked with nothing kept. */
    private fun cold(appText: String): Pair<String, Map<String, String>> {
        val kept = store
        store = InMemoryMezzeStore()
        ModuleResolver.cacheStore = lazyOf(store)
        try {
            newProcess()
            return check(appText)
        } finally {
            store = kept
            ModuleResolver.cacheStore = lazyOf(kept)
            newProcess()
        }
    }

    /** A first check of [appText] that passes, and what it leaves for checking an edit. */
    private fun first(appText: String): EditCheck.Project {
        val (outcome, _) = check(appText)
        assertTrue(outcome.startsWith("OK"), outcome)
        // As a command keeps it: with the modules the program names.
        val kept = EditCheck.capture(entry = MezzeParser().parseParsedModule(appText.trimIndent() + "\n", "app.mz")) { it }
        assertNotNull(kept, "a project of plain modules is kept")
        // As a command keeps it: as text.
        return EditCheck.Project.decode(kept!!.encode())!!
    }

    /** [EditCheck.recheck] in a new process; the modules it left in the resolver's cache. */
    private fun recheck(kept: EditCheck.Project, vararg changed: String): Pair<EditCheck.Project?, Set<String>> {
        newProcess()
        val now = EditCheck.recheck(project, kept, changed.toSet(), TypeChecker())
        CheckedModuleCache.flush()
        return now to ModuleResolver.snapshotUnread(World.DEFAULT).keys.filterTo(HashSet()) { !ModulePathConventions.isStdlib(it) }
    }

    /**
     * What [recheck] said stands: the modules it left checked are as a check from
     * nothing has them, and so is everything a check of the program in the next
     * process finds — which checks nothing again.
     */
    private fun assertStandsAsCold(appText: String, first: String) {
        val touched = describeModules()
        val cold = cold(appText)
        assertEquals(said(first), said(cold.first), "the program's result is what it was")
        for ((m, d) in touched) assertEquals(cold.second[m], d, "module $m as cold")
        newProcess()
        val next = check(appText)
        assertEquals(cold.first, next.first)
        assertEquals(cold.second, next.second)
        assertEquals(emptySet<String>(), ResolverStats.checked.toSet(), "the next check finds every module checked")
    }

    // A chain app -> top -> mid -> low -> base, `side` beside it, and `far`, which nothing but the app imports.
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
        """)
        write("top", """
            use mid
            pub let tp = { x: Int } -> mid::mi { x = x } * 3
        """)
        write("side", """
            use base
            pub let sd = { x: Int } -> base::twice { x = x }
        """)
        write("far", """
            pub let fr = { x: Int } -> x - 1
        """)
    }

    private val chainApp = """
        use top::{ tp }
        use side::{ sd }
        use far::{ fr }
        let a = {} -> tp { x = 1 } + sd { x = 2 } + fr { x = 3 }
    """

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `a body edit checks the module and reads only what the edit reaches`(threads: Int) = onThreads(threads) {
        writeChain()
        val kept = first(chainApp)
        val was = check(chainApp).first

        edit("base", "x + 1", "x + 2")
        val (now, loaded) = recheck(kept, "base")
        assertNotNull(now, "the program's result stands")
        assertEquals(setOf("base"), ResolverStats.checked.toSet())
        // `bump` moved, so `low`, which calls it, is stamped again; `side` calls only `twice`, and is as it was.
        assertEquals(setOf("base", "low", "mid", "top"), ResolverStats.stamped.toSet())
        // `side` was asked whether its stamp moved; `far` imports nothing that changed, and is never looked at.
        assertEquals(setOf("base", "low", "mid", "top", "side"), loaded)
        assertEquals(0, ResolverStats.recordBatches.get(), "records are read one at a time, not all of them")
        assertEquals(emptySet<String>(), ResolverStats.treesRead.toSet())
        assertTrue(now!!.nodes.getValue("base").token != kept.nodes.getValue("base").token)
        assertEquals(kept.nodes.getValue("far").token, now.nodes.getValue("far").token)
        assertStandsAsCold(chainApp, was)

        // What it left is what a check that passed would have left: the next edit is checked from it.
        edit("mid", "+ 100", "+ 101")
        val (after, _) = recheck(now, "mid")
        assertNotNull(after)
        assertEquals(setOf("mid"), ResolverStats.checked.toSet())
        assertStandsAsCold(chainApp, was)
    }

    /**
     * A module re-stamped reads the declarations of what it imports, and reading one back from the store gave
     * that import a second surface: its tree as the checker reads it, where an impl of an imported ability is no
     * longer a performer, so offers its operations. Every other module importing it, asked whether its names
     * still mean what they meant, was answered "no" by a name nothing changed — re-stamped, and so were its
     * importers. MEASURED on a 401-module project: a one-body edit re-stamped (and re-parsed) 85 modules.
     */
    @Test
    fun `an edit re-stamps what it changes, not what imports the same modules`() {
        write("base", """
            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }
        """)
        write("dep", """
            use base::{ Describe }
            pub type Dt = | Dt { n: Int } |
            impl Describe for Dt where {
              describe = { it } -> "dt"
            }
            pub let dv = { x: Int } -> x + 1
        """)
        write("mid", """
            use base::{ Describe }
            use dep
            pub type Mt = | Mt { n: Int } |
            impl Describe for Mt where {
              describe = { it } -> "mt"
            }
            pub let edited = { a: Int } -> a + 1
            pub let stable = { a: Int } -> dep::dv { x = a }
        """)
        write("top", """
            use base::{ Describe }
            use dep
            use mid
            pub let ys = { a: Int } -> mid::stable { a = a }
            pub let show: { v: 'a } with Describe 'a -> Str = { v } -> "<$(v.describe {})>"
        """)
        val app = """
            use top::{ ys }
            let a = {} -> ys { a = 1 }
        """
        val kept = first(app)
        val was = check(app).first

        edit("mid", "a + 1", "a + 7")
        val (now, _) = recheck(kept, "mid")
        assertNotNull(now, "the program's result stands")
        assertEquals(setOf("mid"), ResolverStats.stamped.toSet(), "`top` names nothing that moved")
        assertEquals(kept.nodes.getValue("top").token, now!!.nodes.getValue("top").token)
        assertStandsAsCold(app, was)
    }

    /**
     * A walk for impls past a module's imports reads, of each module it passes, which abilities its impls
     * implement — kept in its record — and the impls themselves only of the modules holding one of an ability
     * the check asks about. What it answers is what reading every impl answers. MEASURED before: every module
     * of the closure had its impls read from the store, on every edit, whatever was asked.
     */
    @ParameterizedTest(name = "a chain of {0}")
    @ValueSource(ints = [8, 24])
    fun `an edit reads the impls only of the modules holding one it asks about`(n: Int) {
        write("base", """
            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }
        """)
        for (i in 0 until n) write("c$i", (if (i > 0) "use c${i - 1}\n" else "") + """
            use base::{ Describe }
            pub type T$i = | T$i { n: Int } |
            impl Describe for T$i where {
              describe = { it } -> "t$i"
            }
            pub let v$i = { x: Int } -> x + $i
        """.trimIndent())
        // Above the chain, declaring no impl: what it checks asks nothing of `Describe`.
        write("top", """
            use c${n - 1}
            pub let tv = { x: Int } -> c${n - 1}::v${n - 1} { x = x } + 1
        """)
        write("asker", """
            use base::{ Describe }
            use c${n - 1}
            use c0::{ T0 }
            pub let said = { x: Int } -> (T0 { n = x }).describe {}
        """)
        val app = """
            use top::{ tv }
            use asker::{ said }
            let a = {} -> tv { x = 1 }
            let b = {} -> said { x = 2 }
        """
        val kept = first(app)
        val was = check(app).first

        // An edit that asks nothing of `Describe`: no module's impls are read.
        edit("top", "} + 1", "} + 2")
        val (now, _) = recheck(kept, "top")
        assertNotNull(now)
        assertEquals(emptySet<String>(), ResolverStats.implsRead.toSet(), "no impl of the closure is asked about")
        assertStandsAsCold(app, was)

        // One whose module asks for `Describe`: the impls of it are read, and answer as reading every impl does.
        val kept2 = first(app)
        val was2 = check(app).first
        edit("asker", "(T0 { n = x })", "(T0 { n = x + 1 })")
        val (now2, _) = recheck(kept2, "asker")
        assertNotNull(now2)
        assertTrue(ResolverStats.implsRead.isNotEmpty(), "`Describe`'s impls are asked about")
        assertStandsAsCold(app, was2)
    }

    @Test
    fun `a private value added checks its module alone`() {
        writeChain()
        val kept = first(chainApp)
        val was = check(chainApp).first

        Files.writeString(project.resolve("base.mz"), Files.readString(project.resolve("base.mz")) + "let hidden = { x: Int } -> x + 5\n")
        val (now, _) = recheck(kept, "base")
        assertNotNull(now)
        assertEquals(setOf("base"), ResolverStats.checked.toSet())
        assertEquals(setOf("base"), ResolverStats.stamped.toSet(), "nothing names the new value: no importer's stamp moves")
        assertStandsAsCold(chainApp, was)
    }

    @ParameterizedTest(name = "on {0} thread(s)")
    @ValueSource(ints = [1, 4])
    fun `an interface that moved leaves the program to be checked, and nothing is checked twice`(threads: Int) = onThreads(threads) {
        writeChain()
        val kept = first(chainApp)

        val was = check(chainApp).first
        // `bump` now gives a Float, and so does everything above it: the program must be checked to say so.
        edit("base", "pub let bump = { x: Int } -> x + 1", "pub let bump = { x: Int } -> 1.5")
        val (now, _) = recheck(kept, "base")
        assertNull(now, "the program is checked")
        assertTrue("base" in ResolverStats.checked)
        // The same thread's next check continues: what was checked here is not checked again.
        val (outcome, _) = check(chainApp)
        val checked = ResolverStats.checked.toList()
        assertEquals(checked.toSet().size, checked.size, "each module is checked once: $checked")
        assertEquals(cold(chainApp).first, outcome)
        assertTrue(said(outcome) != said(was), outcome)
    }

    /**
     * An exported value's type moved, and nothing else of its module's interface: only the modules that import it
     * themselves can read it differently. `low` names `shape` and is checked again; its own `lshape` moves too, but
     * `mid` names only `lo`, and `side` never names `shape` — both are read back by their traces, and the program,
     * which imports neither `base` nor `low`, stands.
     */
    @Test
    fun `a value's type that moved checks the modules that import it, and the program stands`() {
        writeChain()
        val kept = first(chainApp)
        val was = check(chainApp).first

        edit("base", "pub let shape = { x: Int } -> { v = x }", "pub let shape = { x: Int } -> { v = x, w = x }")
        val (now, _) = recheck(kept, "base")
        assertNotNull(now, "the program's result stands")
        assertEquals(setOf("base", "low"), ResolverStats.checked.toSet())
        assertTrue(now!!.nodes.getValue("base").iface != kept.nodes.getValue("base").iface)
        assertTrue(now.nodes.getValue("low").iface != kept.nodes.getValue("low").iface)
        assertEquals(kept.nodes.getValue("mid").iface, now.nodes.getValue("mid").iface)
        assertStandsAsCold(chainApp, was)

        // What it left is what the next edit is checked from: moved back, it stands again.
        edit("base", "pub let shape = { x: Int } -> { v = x, w = x }", "pub let shape = { x: Int } -> { v = x }")
        val (back, _) = recheck(now, "base")
        assertNotNull(back)
        assertEquals(kept.nodes.getValue("low").iface, back!!.nodes.getValue("low").iface)
        assertStandsAsCold(chainApp, was)
    }

    /**
     * What an edit cannot reach — a module neither changed nor importing, transitively, one that was — is not
     * confirmed again by reading the check kept for everything it imports: of a chain of [n] modules edited at
     * the top, the edited module's own imports are read, and none of theirs. MEASURED before: the kept check of
     * every module of the chain was read, so an edit cost grew with the project.
     */
    @ParameterizedTest(name = "a chain of {0}")
    @ValueSource(ints = [8, 24])
    fun `an edit reads the kept checks of what it reaches, not of the whole import closure`(n: Int) {
        for (i in 0 until n) write("c$i", (if (i > 0) "use c${i - 1}\n" else "") +
            "pub let v$i = { x: Int } -> " + (if (i > 0) "c${i - 1}::v${i - 1} { x = x } + 1" else "x"))
        val app = """
            use c${n - 1}::{ v${n - 1} }
            let a = {} -> v${n - 1} { x = 1 }
        """
        val kept = first(app)
        val was = check(app).first

        edit("c${n - 1}", "+ 1", "+ 2")
        val (now, _) = recheck(kept, "c${n - 1}")
        assertNotNull(now)
        assertEquals(setOf("c${n - 1}"), ResolverStats.checked.toSet())
        assertEquals(setOf("c${n - 2}"), ResolverStats.keptRead.toSet(), "only the edited module's import is read back")
        assertStandsAsCold(app, was)
    }

    /**
     * The walk for impls past an edited module's imports reads, of every module the edit cannot reach, the one
     * small row its stamping kept — what it imports and its impls' abilities — all in one query, instead of
     * restoring each from its record. MEASURED before: every module of the chain was restored, a record read
     * and decoded each, so an edit's cost grew with the depth of what it imports.
     */
    @ParameterizedTest(name = "a chain of {0}")
    @ValueSource(ints = [8, 24])
    fun `an edit walks for impls by the rows of what it cannot reach, not by restoring them`(n: Int) {
        write("base", """
            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }
        """)
        for (i in 0 until n) write("c$i", (if (i > 0) "use c${i - 1}\n" else "") + """
            use base::{ Describe }
            pub type T$i = | T$i { n: Int } |
            impl Describe for T$i where {
              describe = { it } -> "t$i"
            }
            pub let v$i = { x: Int } -> x + $i
        """.trimIndent())
        write("asker", """
            use base::{ Describe }
            use c${n - 1}
            use c0::{ T0 }
            pub let said = { x: Int } -> (T0 { n = x }).describe {}
        """)
        val app = """
            use asker::{ said }
            let b = {} -> said { x = 2 }
        """
        val kept = first(app)
        val was = check(app).first

        edit("asker", "(T0 { n = x })", "(T0 { n = x + 1 })")
        val (now, _) = recheck(kept, "asker")
        assertNotNull(now)
        val deep = (0 until n - 1).map { "c$it" }.filter { it != "c0" }
        assertEquals(emptySet<String>(), ResolverStats.recordHits.toSet().intersect(deep.toSet()), "no module past the edited one's imports is restored")
        assertTrue(ResolverStats.implsRead.isNotEmpty(), "`Describe`'s impls are asked about, and answer as reading every impl does")
        assertStandsAsCold(app, was)
    }

    /**
     * A `pub` value whose type keeps a constraint (`r : 'a with Convert 'a Int`): an edit to what it reads changes only
     * what the constraint asks — its own text, identity and type `'a` stay — and its importer is checked again, here to
     * find no impl for what it now asks.
     */
    @Test
    fun `a constrained value whose constraint changed leaves its importer to be checked`() {
        write("nums", "pub let n = 42")
        write("conv", """
            use std::int
            use nums::{n}
            ability Convert 'b for 'a where {
              convert : {it: 'a} -> 'b
            }
            impl Convert Str for Int where {
              convert = {it} -> int::to_str {n = it}
            }
            impl Convert Int for Float where {
              convert = {it} -> 1
            }
            pub let r = n.convert {}
        """)
        val app = """
            use conv::{r, Convert}
            let s: Str = r
        """
        val kept = first(app)
        edit("nums", "42", "4.2")
        val (now, _) = recheck(kept, "nums")
        assertNull(now, "the importer is checked")
        val (outcome, _) = check(app)
        assertTrue(outcome.startsWith("ERR"), outcome)
        assertEquals(cold(app).first, outcome)
    }

    @Test
    fun `an exported type that changed leaves the program to be checked`() {
        writeChain()
        val kept = first(chainApp)

        edit("far", "pub let fr = { x: Int } -> x - 1", "pub let fr = { x: Int } -> { v = x }")
        val (now, _) = recheck(kept, "far")
        assertNull(now, "`fr` has another type: the program, which calls it, is checked")
        val (outcome, _) = check(chainApp)
        assertEquals(cold(chainApp).first, outcome)
    }

    @Test
    fun `a module that fails leaves the program to report it, checked once`() {
        writeChain()
        val kept = first(chainApp)

        edit("mid", "+ 100", "+ \"a hundred\"")
        val (now, _) = recheck(kept, "mid")
        assertNull(now)
        assertEquals(listOf("mid"), ResolverStats.checked.toList())
        val (outcome, _) = check(chainApp)
        assertEquals(1, ResolverStats.checked.count { it == "mid" }, "the program's check continues: `mid` failed once, and is not checked again")
        assertEquals(cold(chainApp).first, outcome)
        assertTrue(outcome.startsWith("ERR"), outcome)
    }

    @Test
    fun `an import added or dropped leaves the program to be checked`() {
        writeChain()
        val kept = first(chainApp)

        edit("side", "use base\n", "use base\nuse far\n")
        val (added, loaded) = recheck(kept, "side")
        assertNull(added, "`side` names a module it did not")
        assertEquals(emptySet<String>(), ResolverStats.stamped.toSet(), "found from its source, before anything is stamped")
        assertEquals(emptySet<String>(), loaded)
        assertEquals(cold(chainApp).first, check(chainApp).first)

        val again = first(chainApp)
        edit("side", "use base\nuse far\n", "use base\n")
        val (dropped, _) = recheck(again, "side")
        assertNull(dropped, "`side` is stamped against fewer modules than it was")
        assertEquals(cold(chainApp).first, check(chainApp).first)
    }

    @Test
    fun `a module that now imports what imports it is left to the program's check`() {
        writeChain()
        val kept = first(chainApp)

        edit("base", "pub type Rec", "use top\npub type Rec")
        val (now, loaded) = recheck(kept, "base")
        assertNull(now)
        assertEquals(emptySet<String>(), loaded, "nothing is stamped from inside an import cycle")
        assertEquals(cold(chainApp).first, check(chainApp).first)
    }

    @Test
    fun `a module that does not parse is left to the program's check`() {
        writeChain()
        val kept = first(chainApp)

        edit("mid", "pub let mi = ", "pub let mi = = ")
        val (now, _) = recheck(kept, "mid")
        assertNull(now)
        assertEquals(cold(chainApp).first, check(chainApp).first)
    }

    @Test
    fun `a change that is no module of the project, or no change, is not checked here`() {
        writeChain()
        val kept = first(chainApp)
        newProcess()
        assertNull(EditCheck.recheck(project, kept, emptySet(), TypeChecker()))
        assertNull(EditCheck.recheck(project, kept, setOf("nowhere"), TypeChecker()))
    }

    @Test
    fun `what a project keeps reads back as it was written, and other text is no project`() {
        writeChain()
        val kept = first(chainApp)
        val text = kept.encode()
        assertEquals(text, EditCheck.Project.decode(text)!!.encode())
        assertEquals(setOf("base", "low", "mid", "top", "side", "far"), kept.nodes.keys)
        assertEquals(listOf("base"), kept.nodes.getValue("low").imports)
        assertNull(EditCheck.Project.decode("something else\n"))
        assertNull(EditCheck.Project.decode(text.replace("\tbase\t", "\tgone\t")), "an import that is no module of it")
    }

    // --- stress: a generated project, edited and rechecked many times on many threads ----------------------

    private val modules = 36

    private fun moduleText(i: Int, salt: Int, shape: Int, fields: Int = 0): String = buildString {
        val deps = listOf(i - 1, i - 3, i - 7).filter { it >= 0 }
        for (d in deps) append("use g$d\n")
        // The exported type an edit of [fields] changes: a module's shape, which no trace takes for what it was.
        append("\npub type Item$i = { id: Int, name: Str" + (1..fields).joinToString("") { ", extra$it: Int" } + " }\n")
        append("pub let make$i = { id: Int } -> { id = id + $i, name = \"n\" }\n")
        append("pub let pick$i = { a: Int, b: Int } -> if a > b then a + $salt else b - $salt\n")
        // The exported value an interface edit changes the type of.
        append(if (shape == 0) "pub let odd$i = { x: Int } -> x + 1\n" else "pub let odd$i = { x: Int } -> { v = x, w = $shape }\n")
        for (d in deps) append("pub let via${i}_$d = { x: Int } -> g$d::pick$d { a = x, b = $i } + 1\n")
    }

    private fun generatedApp(): String = buildString {
        for (i in modules - 4 until modules) append("use g$i\n")
        append("let total = {} -> ")
        append((modules - 4 until modules).joinToString(" + ") { "g$it::pick$it { a = 1, b = 2 }" })
        append("\n")
    }

    @Test
    @Timeout(600)
    fun `many edits on many threads each leave what a check from nothing gives`() = onThreads(8) {
        val salts = IntArray(modules) { 3 }
        val shapes = IntArray(modules)
        val fields = IntArray(modules)
        for (i in 0 until modules) project.resolve("g$i.mz").writeText(moduleText(i, salts[i], shapes[i], fields[i]))
        val app = generatedApp()
        var kept = first(app)
        var was = check(app).first
        val random = java.util.Random(7)
        var stood = 0
        var left = 0
        repeat(24) { round ->
            // One to three modules get a new body; every fifth round one changes an exported value's type
            // instead (followed to its importers), and every sixth an exported type (left to the program).
            val changed = List(1 + random.nextInt(3)) { random.nextInt(modules) }.distinct()
            for (i in changed) {
                when {
                    round % 5 == 4 && i == changed.first() -> shapes[i]++
                    round % 6 == 5 && i == changed.first() -> fields[i]++
                    else -> salts[i] += 1 + random.nextInt(50)
                }
                project.resolve("g$i.mz").writeText(moduleText(i, salts[i], shapes[i], fields[i]))
            }
            val (now, _) = recheck(kept, *changed.map { "g$it" }.toTypedArray())
            if (now != null) {
                stood++
                assertStandsAsCold(app, was)
                kept = now
            } else {
                left++
                val (outcome, described) = check(app)
                val cold = cold(app)
                assertEquals(cold.first, outcome, "round $round")
                newProcess()
                val next = check(app)
                assertEquals(cold.first, next.first, "round $round")
                assertEquals(cold.second, next.second, "round $round")
                assertTrue(described.keys == cold.second.keys, "round $round: only checked here ${described.keys - cold.second.keys}, only cold ${cold.second.keys - described.keys}")
                kept = first(app)
                was = check(app).first
            }
        }
        assertTrue(stood >= 12, "most body edits stand: $stood of ${stood + left}")
        assertTrue(left >= 3, "an exported type's edit is left to the program: $left")
    }
}
