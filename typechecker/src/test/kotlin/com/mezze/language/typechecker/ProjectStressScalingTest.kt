package com.mezze.language.typechecker

import com.mezze.language.ast.prettyPrintScheme
import com.mezze.language.parser.MezzeParser
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ModuleTypeChecker
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.writeText
import kotlin.test.assertTrue

/**
 * The worst shapes a PROJECT can take, measured at four sizes — n, 2n, 4n, 8n —
 * where a single file cannot show them: a deep chain of imports, checked cold
 * and again after an edit at its bottom; and a type that doubles at every level
 * when written out, kept in the store, offered to an importer, shown in a hover
 * and in an error message. Work is counted — bytes allocated by every thread,
 * bytes kept in the store, characters printed — never timed.
 *
 * Linear growth is eight times from n to 8n. The bound leaves room for a
 * logarithm: twelve times from n to 8n, three times for any one doubling.
 */
@org.junit.jupiter.api.Timeout(value = 600)
class ProjectStressScalingTest {
    @TempDir
    lateinit var root: Path

    private var store = InMemoryMezzeStore()
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @BeforeEach
    fun setUp() {
        ModuleResolver.cacheStore = lazyOf(store)
        ModuleResolver.compilerTag = "stress"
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

    /**
     * At most the square of the size — and nowhere near doubling per level: what a typed body holds of a type
     * that is a graph, where each level's body holds an instance of the level below at its own variable.
     */
    private fun atMostQuadratic(what: String, sizes: List<Int>, xs: List<Long>) {
        val table = sizes.zip(xs).joinToString(", ") { (s, x) -> "$s: $x" }
        assertTrue(xs.last() <= xs.first() * 64, "$what at $table: grew ${xs.last().toDouble() / xs.first()}x from n to 8n")
        for (i in 1 until xs.size) assertTrue(xs[i] <= xs[i - 1] * 9 / 2, "$what at $table: grew ${xs[i].toDouble() / xs[i - 1]}x in one doubling")
    }

    private fun linear(what: String, sizes: List<Int>, xs: List<Long>) {
        val table = sizes.zip(xs).joinToString(", ") { (s, x) -> "$s: $x" }
        assertTrue(xs.last() <= xs.first() * 12, "$what at $table: grew ${xs.last().toDouble() / xs.first()}x from n to 8n")
        for (i in 1 until xs.size) assertTrue(xs[i] <= xs[i - 1] * 3, "$what at $table: grew ${xs[i].toDouble() / xs[i - 1]}x in one doubling")
    }

    /** A fresh project directory with a fresh store, as a first `mez check` sees it. */
    private fun fresh(n: Int): Path {
        val dir = Files.createDirectories(root.resolve("p$n-${System.nanoTime()}"))
        store = InMemoryMezzeStore()
        ModuleResolver.cacheStore = lazyOf(store)
        newProcess()
        return dir
    }

    /** [app] checked in [dir], on a big stack; the bytes every thread allocated meanwhile, and the result. */
    private fun check(dir: Path, app: String): Pair<Long, TypeChecker.TypeCheckResult> {
        var out: Result<Pair<Long, TypeChecker.TypeCheckResult>>? = null
        val t = Thread(null, {
            out = runCatching {
                val before = threads.totalThreadAllocatedBytes
                val r = TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(app, "app.mz"), dir, enablePrelude = true)
                CheckedModuleCache.flush()
                (threads.totalThreadAllocatedBytes - before) to r
            }
        }, "stress", 1L shl 30)
        t.start(); t.join()
        return out!!.getOrThrow()
    }

    /** m0 <- m1 <- ... <- m(n-1) <- app: each module imports the one below it. */
    private fun chain(dir: Path, n: Int) {
        for (i in 0 until n) {
            val imp = if (i > 0) "use m${i - 1}\n" else ""
            val body = if (i > 0) "m${i - 1}::f { x = x } + 1" else "x"
            dir.resolve("m$i.mz").writeText("${imp}pub type T$i = { a: Int }\npub let f = { x: Int } -> $body\npub let g$i = { t: T$i } -> t.a\n")
        }
    }

    @Test
    fun `a deep chain of imports is checked, kept and checked again after an edit at its bottom in linear work`() {
        assertTimeoutPreemptively(Duration.ofSeconds(600)) {
            val sizes = listOf(25, 50, 100, 200)
            check(fresh(10).also { chain(it, 10) }, "use m9\nlet top = { x: Int } -> m9::f { x = x }\n") // warm
            val cold = ArrayList<Long>(); val kept = ArrayList<Long>(); val edit = ArrayList<Long>(); val rechecked = ArrayList<Long>()
            for (n in sizes) {
                val dir = fresh(n)
                chain(dir, n)
                val app = "use m${n - 1}\nlet top = { x: Int } -> m${n - 1}::f { x = x }\n"
                val (bytes, r) = check(dir, app)
                assertTrue(r is TypeChecker.TypeCheckResult.Success, "the chain of $n checks: $r")
                cold += bytes
                kept += store.checkedInterfaceBytes()
                // An edit at the bottom changes the identity of every module above it, and no interface.
                val m0 = dir.resolve("m0.mz")
                m0.writeText(Files.readString(m0).replace("-> x\n", "-> x + 0\n"))
                newProcess()
                ResolverStats.reset()
                val (editBytes, r2) = check(dir, app)
                assertTrue(r2 is TypeChecker.TypeCheckResult.Success, "the chain of $n checks after the edit: $r2")
                edit += editBytes
                rechecked += ResolverStats.checked.size.toLong().coerceAtLeast(1)
            }
            linear("bytes allocated checking the chain cold", sizes, cold)
            linear("bytes of interfaces kept", sizes, kept)
            linear("bytes allocated checking again after the edit", sizes, edit)
            linear("modules checked again after the edit", sizes, rechecked)
        }
    }

    /** p0 .. pL, each level's result two of the level below: written out, pL's type has 2^L parts. */
    private fun doubling(levels: Int): String {
        val out = StringBuilder("pub let p0 = { x } -> { a = x, b = x }\n")
        for (k in 1..levels) out.append("pub let p$k = { x } -> { a = p${k - 1} { x = x }, b = p${k - 1} { x = x } }\n")
        return out.toString()
    }

    @Test
    fun `a type that doubles at every level stays a graph in the store, in an importer, in a hover and in an error`() {
        assertTimeoutPreemptively(Duration.ofSeconds(600)) {
            val sizes = listOf(12, 24, 48, 96)
            val kept = ArrayList<Long>(); val allocated = ArrayList<Long>(); val hover = ArrayList<Long>(); val error = ArrayList<Long>()
            for (levels in sizes) {
                val dir = fresh(levels)
                dir.resolve("d.mz").writeText(doubling(levels))
                val (bytes, r) = check(dir, "use d\nlet top = { y: Int } -> d::p$levels { x = y }\n")
                assertTrue(r is TypeChecker.TypeCheckResult.Success, "$levels levels check: $r")
                allocated += bytes
                kept += store.checkedBytes()
                val exported = ModuleTypeChecker.getAllCachedModules().getValue("d").exports.getValue("p$levels")
                hover += prettyPrintScheme(exported.mezzeType, emptyList()).length.toLong()
                newProcess()
                val (_, bad) = check(fresh(levels).also { it.resolve("d.mz").writeText(doubling(levels)) },
                    "use d\nlet top = { y: Int } -> d::p$levels { x = y } + 1\n")
                assertTrue(bad is TypeChecker.TypeCheckResult.Failure, "$levels levels: adding to a record is refused")
                error += (bad as TypeChecker.TypeCheckResult.Failure).errors.sumOf { (it.message ?: "").length.toLong() }
            }
            linear("bytes allocated checking", sizes, allocated)
            // Inside p(k), `p(k-1) { x = x }` has the type of level k-1 at p(k)'s own variable: a graph of k parts
            // that no other level shares. The typed bodies kept hold those, so the store grows with the square of
            // the levels (written out, it would double with each).
            atMostQuadratic("bytes kept in the store", sizes, kept)
            // What the printer and the error hold is the type's graph, written out only as it is output
            // (LargeTypes; LargeTypePrintingTest checks the text written is the full type).
            linear("characters the printer holds for the exported type", sizes, hover)
            linear("characters the error holds", sizes, error)
        }
    }
}
