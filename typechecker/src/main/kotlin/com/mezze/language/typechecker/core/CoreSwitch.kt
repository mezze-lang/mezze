package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.typedast.TypedModule
import java.util.concurrent.atomic.AtomicLong

/** A construct the new core does not handle yet: the module is left to the current core, counted under [reason]. */
class Unsupported(val reason: String) : RuntimeException(reason, null, false, false)

/**
 * Which inference core checks a module: `MEZZE_CORE=old` (the default), `new`
 * (the new core, a module falling back to the old one on [Unsupported]) or
 * `diff` (both, their typed modules compared).
 *
 * A summary is appended to the file `MEZZE_CORE_OUT` names when the process
 * ends, and printed when `MEZZE_CORE_SUMMARY` or `MEZZE_CORE_VERBOSE` asks. `MEZZE_CORE_DUMP` names a directory each module's
 * typed tree is written to, one file per core.
 */
object CoreSwitch {
    enum class Mode { OLD, NEW, DIFF }

    private val asked: Mode = when (System.getenv("MEZZE_CORE")) {
        "new" -> Mode.NEW
        "diff" -> Mode.DIFF
        "only" -> Mode.NEW
        else -> Mode.OLD
    }

    /** One module's outcome, as [watching] hands it over: how it went, and each difference found. */
    class Outcome(
        val path: String?, val fallback: String?, val differences: List<Difference>, val steps: Long = 0,
        /** The new core rejected the module and worded the diagnostics itself. */
        val rejected: Boolean = false,
    )

    private class Watch(val mode: Mode, val seen: (Outcome) -> Unit) { var steps = 0L }

    /** The new core took [steps] unifications and node visits over a module it checked: handed over with that module's outcome. */
    fun counted(steps: Long) { watch.get()?.let { it.steps += steps } }
    private val watch = ThreadLocal<Watch?>()

    val mode: Mode get() = watch.get()?.mode ?: asked

    /** The new core alone checks every module: nothing is left to the current core. */
    val only: Boolean = System.getenv("MEZZE_CORE") == "only"

    private val forcing = ThreadLocal<String?>()

    /**
     * For tests that compare the two routes: while [body] runs on this thread, a module declaring a top-level [name] is
     * left to the current core, as one with a construct the new core does not handle would be.
     */
    fun <T> fallingBackOn(name: String, body: () -> T): T {
        val before = forcing.get()
        forcing.set(name)
        try { return body() } finally { forcing.set(before) }
    }

    /** Why [module] is left to the current core by [fallingBackOn], or null. */
    internal fun forced(module: com.mezze.language.parsedast.ParsedModule): String? {
        val name = forcing.get() ?: return null
        val declares = module.decls.any { it is com.mezze.language.parsedast.ParsedLetDecl && it.isSimpleBinding && it.variableName == name }
        return if (declares) FORCED else null
    }
    const val FORCED = "a module a test sends back"

    /** `-Dmezze.dump.constraints=true` asks for the current core's constraints, which only that core has: it checks the module. */
    val dumpingConstraints: Boolean get() = System.getProperty("mezze.dump.constraints", "false") == "true"

    /** [body] run with [mode] on this thread, whatever the environment says; each module's outcome goes to [seen]. */
    fun <T> watching(mode: Mode, seen: (Outcome) -> Unit, body: () -> T): T {
        val before = watch.get()
        watch.set(Watch(mode, seen))
        try { return body() } finally { watch.set(before) }
    }

    /** Where a module with no path came from: the test that checked it, when the summary is asked to say. */
    private fun origin(path: String?): String {
        if (path != null) return path
        if (!origins && inventoryOut == null) return "?"
        // The test's helper, then the test that called it.
        val frames = Throwable().stackTrace.filter { it.className.endsWith("Test") || it.className.contains("Test$") }
        val f = frames.firstOrNull() ?: return "?"
        val caller = frames.firstOrNull { it.methodName != f.methodName && !it.methodName.contains("lambda") }
        return "${f.className.substringAfterLast('.')}.${f.methodName}:${f.lineNumber}" + (caller?.let { " in ${it.methodName}" } ?: "")
    }

    private fun tell(path: String?, fallback: String?, differences: List<Difference> = emptyList(), rejected: Boolean = false) {
        watch.get()?.let { w -> val steps = w.steps; w.steps = 0; w.seen(Outcome(path, fallback, differences, steps, rejected)) }
    }

    /** How many modules the current core was run on in this process. */
    val currentCoreRuns = AtomicLong()
    private val watchedRuns = ThreadLocal<ArrayList<String?>?>()

    /** The current core is about to check the module at [path]. */
    fun currentCoreRan(path: String?) {
        currentCoreRuns.incrementAndGet()
        watchedRuns.get()?.add(path)
    }

    /** [body] run, and each module the current core checked on this thread meanwhile, by its path — null for one checked from source alone. */
    fun <T> countingCurrentCore(body: () -> T): Pair<T, List<String?>> {
        val before = watchedRuns.get()
        val mine = ArrayList<String?>()
        watchedRuns.set(mine)
        try { return body() to mine } finally { watchedRuns.set(before); before?.addAll(mine) }
    }
    private val dumpDir: String? = System.getenv("MEZZE_CORE_DUMP")
    private val verbose: Boolean = System.getenv("MEZZE_CORE_VERBOSE") != null
    private val origins: Boolean = System.getenv("MEZZE_CORE_ORIGIN") != null
    private val kindOrigin = HashMap<String, String>()
    private val accepts = ArrayList<String>()
    private val differingAt = HashMap<String, Int>()

    private var modules = 0
    private var handled = 0
    private var rejected = 0
    private var identical = 0
    private var differing = 0
    private var crashed = 0
    private var oldRejected = 0
    private var newOnlyAccepts = 0
    private val fallbacks = HashMap<String, Int>()
    private val fallbackExample = HashMap<String, String>()
    private val fallbackAt = HashMap<String, HashMap<String, Int>>()
    private val kinds = HashMap<String, Int>()
    private val kindModules = HashMap<String, Int>()
    private val kindExample = HashMap<String, Difference>()
    private val crashes = ArrayList<String>()
    val coreNanos = AtomicLong()

    /** Time the new core spent on modules it then left to the current one: those it rejected, and those it does not handle. */
    val rejectedNanos = AtomicLong()
    val unsupportedNanos = AtomicLong()

    init {
        if (asked != Mode.OLD) Runtime.getRuntime().addShutdownHook(Thread { synchronized(this) { report() } })
    }

    @Synchronized
    fun fellBack(path: String?, reason: String) {
        modules++
        fallbacks.merge(reason, 1, Int::plus)
        fallbackExample.putIfAbsent(reason, origin(path))
        if (origins) fallbackAt.getOrPut(reason) { HashMap() }.merge(origin(path).substringBefore('$'), 1, Int::plus)
        tell(path, reason)
        if (verbose) System.err.println("CORE fallback ${origin(path)}: $reason")
    }

    /** The new core rejected the module, and its own diagnostics are the module's. */
    @Synchronized
    fun rejectedNew(path: String?) {
        modules++; handled++; rejected++
        tell(path, null, rejected = true)
        if (verbose) System.err.println("CORE new rejects $path")
    }

    @Synchronized
    fun handledNew(path: String?) {
        modules++; handled++
        tell(path, null)
        if (verbose) System.err.println("CORE new $path")
    }

    @Synchronized
    fun crash(path: String?, e: Throwable) {
        modules++; crashed++
        val text = "$path: $e\n      at ${e.stackTrace.take(8).joinToString("\n      at ")}"
        if (crashes.size < 20) crashes += text
        if (verbose) System.err.println("CORE crash $text")
    }

    /** The new core rejected a module the current one accepts. */
    @Synchronized
    fun rejectedByNew(path: String?, why: String, message: String) {
        modules++; handled++; differing++
        val kind = "rejects-what-old-accepts ($why)"
        kinds.merge(kind, 1, Int::plus)
        kindModules.merge(kind, 1, Int::plus)
        kindExample.putIfAbsent(kind, Difference(kind, origin(path), "accepted", message))
        if (origins) differingAt.merge("${(path ?: origin(null).let { o -> o.substringBefore(':').substringBefore('$') + o.substringAfter(" in ", "").let { c -> if (c.isEmpty()) "" else " in $c" } })} | $kind: ${message.take(420)}", 1, Int::plus)
        tell(path, null, listOf(Difference(kind, origin(path), "accepted", message)))
        if (verbose) System.err.println("CORE diff $kind at $path: $message")
    }

    /** The old core rejected the module with [why]; [accepted] says the new core let it through. */
    @Synchronized
    fun rejectedByOld(path: String?, accepted: Boolean, why: String) {
        modules++; oldRejected++
        if (accepted) {
            newOnlyAccepts++
            if (origins && accepts.size < 300) accepts += "${origin(path)}: ${why.take(150).replace('\n', ' ')}"
            val kind = "accepts-what-old-rejects (${why.substringBefore(':')})"
            kinds.merge(kind, 1, Int::plus)
            kindModules.merge(kind, 1, Int::plus)
            kindExample.putIfAbsent(kind, Difference(kind, path ?: "?", "rejected: $why", "accepted"))
            tell(path, null, listOf(Difference(kind, path ?: "?", "rejected: $why", "accepted")))
            if (verbose) System.err.println("CORE diff $kind at $path")
        }
    }

    private val inventoryOut: String? = System.getenv("MEZZE_CORE_INVENTORY")
    private val verdicts = HashMap<String, Int>()
    private val verdictExample = HashMap<String, String>()

    private fun same(a: com.mezze.language.typechecker.TypeChecker.TypeCheckError, b: com.mezze.language.typechecker.TypeChecker.TypeCheckError, text: Boolean): Boolean =
        a.code == b.code && a.loc == b.loc && (!text || (a.message == b.message && a.hints == b.hints))

    /**
     * A module the current core rejected with [old]: how the new core's own
     * diagnostics [new] compare — null when it had none to give, [outcome] saying why.
     */
    @Synchronized
    fun diagnostics(
        path: String?, old: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>,
        new: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>?, outcome: String,
    ) {
        val verdict = when {
            old.any { it.phase == "ImportResolution" } -> "not compared: an import failed"
            new == null -> "none: ${outcome.replace('\t', ' ').take(90)}"
            old.size == new.size && old.indices.all { same(old[it], new[it], true) } -> "identical"
            old.isNotEmpty() && new.isNotEmpty() && same(old[0], new[0], true) -> "first identical, the rest differ"
            old.size == new.size && old.indices.all { same(old[it], new[it], false) } -> "codes and places identical, text differs"
            old.isNotEmpty() && new.isNotEmpty() && same(old[0], new[0], false) -> "first code and place identical"
            else -> "differ"
        }
        verdicts.merge(verdict, 1, Int::plus)
        verdictExample.putIfAbsent(verdict, origin(path))
        val out = inventoryOut ?: return
        fun esc(x: String?) = (x ?: "").replace("\\", "\\\\").replace("\n", "\\n").replace("\t", " ")
        fun at(l: com.mezze.language.parsedast.Loc?) = l?.let { "${it.startLine}:${it.startCol}-${it.endLine}:${it.endCol}" }
        val sb = StringBuilder("MODULE\t${esc(origin(path))}\t$verdict\n")
        for (e in old) sb.append("OLD\t${e.code.name}\t${at(e.loc)}\t${e.phase}\t${esc(e.message)}\t${esc(e.hints.joinToString(" || "))}\t${e.fixHints.size}\n")
        for (e in new.orEmpty()) sb.append("NEW\t${e.code.name}\t${at(e.loc)}\t${e.phase}\t${esc(e.message)}\t${esc(e.hints.joinToString(" || "))}\t${e.fixHints.size}\n")
        sb.append("OUTCOME\t${outcome.split("\t").joinToString("\t") { esc(it) }}\n")
        java.io.File(out).appendText(sb.toString())
    }

    @Synchronized
    fun compared(path: String?, old: TypedModule, new: TypedModule, norm: (MezzeType) -> MezzeType) {
        modules++; handled++
        val d = TreeDiff(norm)
        d.modules(old, new)
        tell(path, null, d.found)
        if (d.total == 0) identical++ else {
            differing++
            // Every difference of every module, one block per module: what the differing trees are sorted by.
            System.getenv("MEZZE_CORE_DIFFS")?.let { f ->
                fun esc(x: String) = x.replace("\n", " ").replace("\t", " ").take(700)
                val sb = StringBuilder("MODULE\t${esc(origin(path))}\t${d.total}\n")
                for (x in d.found) sb.append("D\t${esc(x.kind)}\t${esc(x.where)}\t${esc(x.old)}\t${esc(x.new)}\n")
                java.io.File(f).appendText(sb.toString())
            }
            if (origins) differingAt.merge("${(path ?: origin(null).substringBefore(':').substringBefore('$'))} | ${d.found.first().kind}", 1, Int::plus)
            val seen = HashSet<String>()
            for (x in d.found) {
                kinds.merge(x.kind, 1, Int::plus)
                if (seen.add(x.kind)) kindModules.merge(x.kind, 1, Int::plus)
                if (kindExample.putIfAbsent(x.kind, x) == null && origins) kindOrigin[x.kind] = origin(null)
                if (verbose) System.err.println("CORE diff ${x.kind} at ${x.where}\n    old: ${x.old}\n    new: ${x.new}")
            }
        }
        dump(path, "old", old, norm)
        dump(path, "new", new) { it }
    }

    fun dump(path: String?, which: String, m: TypedModule, norm: (MezzeType) -> MezzeType) {
        val dir = dumpDir ?: return
        // A module with no path is told from the next by the file it was read from.
        val name = (path ?: "module-${m.path}").replace(Regex("[^A-Za-z0-9_.-]"), "_")
        java.io.File(dir).mkdirs()
        java.io.File(dir, "$name.$which.txt").writeText(TreeDump.of(m, norm))
    }

    private fun report() {
        if (modules == 0) return
        val out = StringBuilder()
        out.append("CORE ${asked.name.lowercase()}: $modules modules — $handled through the new core, ${fallbacks.values.sum()} fell back, $crashed crashed")
        if (asked == Mode.DIFF) out.append("; of those through: $identical identical trees, $differing differing; old core rejected $oldRejected ($newOnlyAccepts accepted by the new one)")
        if (asked == Mode.NEW) out.append("; $rejected rejected with the new core's own diagnostics; the current core ran on ${currentCoreRuns.get()} modules")
        out.append("; new core time ${coreNanos.get() / 1_000_000} ms")
        if (asked == Mode.NEW) out.append(", and before falling back: ${rejectedNanos.get() / 1_000_000} ms on rejected programs, ${unsupportedNanos.get() / 1_000_000} ms on what it does not handle")
        out.append("\n")
        for ((reason, n) in fallbacks.entries.sortedByDescending { it.value }.take(60)) {
            out.append("  fallback $n× $reason   (e.g. ${fallbackExample[reason]})\n")
            fallbackAt[reason]?.let { at -> for ((o, k) in at.entries.sortedByDescending { it.value }.take(12)) out.append("    from $k× $o\n") }
        }
        for ((kind, n) in kinds.entries.sortedByDescending { kindModules[it.key] ?: 0 }.take(60)) {
            val ex = kindExample.getValue(kind)
            out.append("  differs $n× in ${kindModules[kind]} modules: $kind\n      at ${ex.where}${kindOrigin[kind]?.let { " from $it" } ?: ""}\n      old: ${ex.old}\n      new: ${ex.new}\n")
        }
        for ((v, n) in verdicts.entries.sortedByDescending { it.value }) out.append("  diagnostics $n× $v   (e.g. ${verdictExample[v]})\n")
        for (x in accepts) out.append("  accepted $x\n")
        for ((at, n) in differingAt.entries.sortedByDescending { it.value }.take(80)) out.append("  differing $n× $at\n")
        for (c in crashes) out.append("  crash $c\n")
        // Asked for, never a side effect of the mode: what a check prints is the same under either core.
        if (verbose || System.getenv("MEZZE_CORE_SUMMARY") != null) System.err.print(out)
        System.getenv("MEZZE_CORE_OUT")?.let { java.io.File(it).appendText(out.toString()) }
    }
}
