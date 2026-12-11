package com.mezze.language.typechecker

/**
 * `MEZZE_TIMING=1`: how long each phase of checking a module takes, on stderr.
 * The tool for keeping the checker fast — measure the phase, not the process.
 *
 * Each line is `[timing] <module> <phase> <inclusive>ms self=<ms>ms`: `self` leaves out the
 * phases nested inside, so the selfs of one run add up to the outermost phase. A `check-module`
 * line adds `own=<ms>ms`, the module's time without the modules it imported; its `self` is what
 * no inner phase covers. [acc] times something that runs many times inside a phase and prints
 * one line for it when the phase ends: `<phase>/<name> self=<ms>ms n=<count>`. `end=` is when the
 * phase ended, in epoch ms: a timeline across threads. `cpu=` is the thread's CPU time over the
 * phase, nested phases left out as `self` leaves them out: a phase that waits, or runs on a loaded
 * machine, shows it as wall time over CPU time.
 */
object PhaseTiming {
    @JvmStatic
    val on: Boolean = System.getenv("MEZZE_TIMING") != null

    class Frame {
        var child = 0L
        var childCpu = 0L
        var startCpu = 0L
        var startAlloc = 0L
        var startTotal = 0L
        var childModules = 0L
        var accNanos: HashMap<String, LongArray>? = null
    }

    private val stack = ThreadLocal.withInitial { ArrayList<Frame>() }

    fun begin(): Long {
        if (!on) return 0L
        stack.get().add(Frame().also { it.startCpu = cpu(); it.startAlloc = alloc(); if (stack.get().size < 5) it.startTotal = totalAlloc() })
        return System.nanoTime()
    }

    private fun ms(nanos: Long) = nanos / 1_000 / 1000.0

    private val threads = java.lang.management.ManagementFactory.getThreadMXBean()

    private fun cpu(): Long = try { threads.currentThreadCpuTime } catch (_: Throwable) { 0L }

    /** Bytes this thread has allocated (where the VM says), so a phase's line says what it costs the collector. */
    private fun alloc(): Long = try { (threads as? com.sun.management.ThreadMXBean)?.currentThreadAllocatedBytes ?: 0L } catch (_: Throwable) { 0L }

    /**
     * Bytes every thread has allocated (where the VM says; -1 where not): what the
     * collector sees, workers included. Printed as `galloc=` for the outer depths.
     */
    fun totalAlloc(): Long = try { (threads as? com.sun.management.ThreadMXBean)?.totalThreadAllocatedBytes?.takeIf { it >= 0 } ?: usedHeap() } catch (_: Throwable) { usedHeap() }

    /** The heap in use: where the VM keeps no total, and no collection runs (a native build), what every thread has allocated. */
    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    fun end(module: String?, name: String, start: Long) {
        if (!on) return
        val dt = System.nanoTime() - start
        val s = stack.get()
        val f = s.removeAt(s.size - 1)
        val dc = cpu() - f.startCpu
        val parent = s.lastOrNull()
        parent?.let {
            it.child += dt
            it.childCpu += dc
            it.childModules += if (name == "check-module") dt else f.childModules
        }
        val label = module ?: "<entry>"
        val own = if (name == "check-module") " own=${ms(dt - f.childModules)}ms" else ""
        val galloc = if (s.size < 5 && f.startTotal > 0) " galloc=${(totalAlloc() - f.startTotal) / 1_000_000}MB" else ""
        System.err.println("[timing] $label $name ${ms(dt)}ms self=${ms(dt - f.child)}ms$own cpu=${ms(dc - f.childCpu)}ms alloc=${(alloc() - f.startAlloc) / 1_000_000}MB$galloc d=${s.size} end=${System.currentTimeMillis()} t=${Thread.currentThread().name}")
        f.accNanos?.forEach { (k, v) -> System.err.println("[timing] $label $name/$k self=${ms(v[0])}ms n=${v[1]} t=${Thread.currentThread().name}") }
    }

    fun endAcc(name: String, start: Long) {
        if (!on) return
        val dt = System.nanoTime() - start
        val s = stack.get()
        val f = s.removeAt(s.size - 1)
        val parent = s.lastOrNull() ?: return
        parent.child += dt
        parent.childCpu += cpu() - f.startCpu
        parent.childModules += f.childModules
        val m = parent.accNanos ?: HashMap<String, LongArray>().also { parent.accNanos = it }
        val e = m.getOrPut(name) { LongArray(2) }
        e[0] += dt - f.child
        e[1]++
    }

    inline fun <T> phase(module: String?, name: String, body: () -> T): T {
        if (!on) return body()
        val start = begin()
        try {
            return body()
        } finally {
            end(module, name, start)
        }
    }

    /** Adds up the time of every run of [body] inside the enclosing phase; free when timing is off. */
    inline fun <T> acc(name: String, body: () -> T): T {
        if (!on) return body()
        val start = begin()
        try {
            return body()
        } finally {
            endAcc(name, start)
        }
    }
}
