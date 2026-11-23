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
 * A summary is printed when the process ends and appended to the file
 * `MEZZE_CORE_OUT` names. `MEZZE_CORE_DUMP` names a directory each module's
 * typed tree is written to, one file per core.
 */
object CoreSwitch {
    enum class Mode { OLD, NEW, DIFF }

    private val asked: Mode = when (System.getenv("MEZZE_CORE")) {
        "new" -> Mode.NEW
        "diff" -> Mode.DIFF
        else -> Mode.OLD
    }

    /** One module's outcome, as [watching] hands it over: how it went, and each difference found. */
    class Outcome(val path: String?, val fallback: String?, val differences: List<Difference>, val steps: Long = 0)

    private class Watch(val mode: Mode, val seen: (Outcome) -> Unit) { var steps = 0L }

    /** The new core took [steps] unifications and node visits over a module it checked: handed over with that module's outcome. */
    fun counted(steps: Long) { watch.get()?.let { it.steps += steps } }
    private val watch = ThreadLocal<Watch?>()

    val mode: Mode get() = watch.get()?.mode ?: asked

    /** [body] run with [mode] on this thread, whatever the environment says; each module's outcome goes to [seen]. */
    fun <T> watching(mode: Mode, seen: (Outcome) -> Unit, body: () -> T): T {
        val before = watch.get()
        watch.set(Watch(mode, seen))
        try { return body() } finally { watch.set(before) }
    }

    /** Where a module with no path came from: the test that checked it, when the summary is asked to say. */
    private fun origin(path: String?): String {
        if (path != null) return path
        if (!origins) return "?"
        val f = Throwable().stackTrace.firstOrNull { it.className.endsWith("Test") || it.className.contains("Test$") } ?: return "?"
        return "${f.className.substringAfterLast('.')}.${f.methodName}:${f.lineNumber}"
    }

    private fun tell(path: String?, fallback: String?, differences: List<Difference> = emptyList()) {
        watch.get()?.let { w -> val steps = w.steps; w.steps = 0; w.seen(Outcome(path, fallback, differences, steps)) }
    }
    private val dumpDir: String? = System.getenv("MEZZE_CORE_DUMP")
    private val verbose: Boolean = System.getenv("MEZZE_CORE_VERBOSE") != null
    private val origins: Boolean = System.getenv("MEZZE_CORE_ORIGIN") != null
    private val kindOrigin = HashMap<String, String>()
    private val accepts = ArrayList<String>()
    private val differingAt = HashMap<String, Int>()

    private var modules = 0
    private var handled = 0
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
        if (origins) differingAt.merge("${(path ?: origin(null).substringBefore(':').substringBefore('$'))} | $kind: ${message.take(70)}", 1, Int::plus)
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

    @Synchronized
    fun compared(path: String?, old: TypedModule, new: TypedModule, norm: (MezzeType) -> MezzeType) {
        modules++; handled++
        val d = TreeDiff(norm)
        d.modules(old, new)
        tell(path, null, d.found)
        if (d.total == 0) identical++ else {
            differing++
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
        val name = (path ?: "module").replace(Regex("[^A-Za-z0-9_.-]"), "_")
        java.io.File(dir).mkdirs()
        java.io.File(dir, "$name.$which.txt").writeText(TreeDump.of(m, norm))
    }

    private fun report() {
        if (modules == 0) return
        val out = StringBuilder()
        out.append("CORE ${asked.name.lowercase()}: $modules modules — $handled through the new core, ${fallbacks.values.sum()} fell back, $crashed crashed")
        if (asked == Mode.DIFF) out.append("; of those through: $identical identical trees, $differing differing; old core rejected $oldRejected ($newOnlyAccepts accepted by the new one)")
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
        for (x in accepts) out.append("  accepted $x\n")
        for ((at, n) in differingAt.entries.sortedByDescending { it.value }.take(80)) out.append("  differing $n× $at\n")
        for (c in crashes) out.append("  crash $c\n")
        System.err.print(out)
        System.getenv("MEZZE_CORE_OUT")?.let { java.io.File(it).appendText(out.toString()) }
    }
}
