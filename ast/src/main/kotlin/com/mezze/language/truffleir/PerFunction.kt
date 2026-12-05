package com.mezze.language.truffleir

import com.mezze.language.typedast.Hash

/**
 * A pass that rewrites each function on its own, reading the others but changing
 * none of them, run over every function of a program — on every core when there
 * are enough to pay for it.
 *
 * The result is the same whatever the thread count: each function's rewrite sees
 * only [functions], never another rewrite's output, and the map handed back is
 * filled in [functions]' own iteration order, so even the iteration order of the
 * result (which later passes walk) does not depend on which rewrite finished first.
 */
internal object PerFunction {
    /** Below this many functions a program is rewritten on one thread. */
    private const val PARALLEL_MIN = 256

    /** Threads (`-Dmezze.lowering.threads`), for tests that hold the result the same at any count; 0 is the common pool. */
    @Volatile
    var threads: Int = System.getProperty("mezze.lowering.threads")?.toIntOrNull() ?: 0

    /** [rewrite] of every function, in [functions]' order; null when it returned every function unchanged (the same instance). */
    fun rewriteEach(functions: Map<Hash, FunctionIR>, rewrite: (FunctionIR) -> FunctionIR): HashMap<Hash, FunctionIR>? {
        val entries = functions.entries.toList()
        val out = arrayOfNulls<FunctionIR>(entries.size)
        // The single-threaded WASM web image cannot start a thread (see MezzeExecutors).
        if (entries.size >= PARALLEL_MIN && threads != 1 && System.getProperty("mezze.wasm.singleThreaded") != "true") {
            val work = { java.util.stream.IntStream.range(0, entries.size).parallel().forEach { out[it] = rewrite(entries[it].value) } }
            if (threads > 1) java.util.concurrent.ForkJoinPool(threads).let { pool ->
                try { pool.submit(work).get() } finally { pool.shutdown() }
            } else work()
        } else {
            for (i in entries.indices) out[i] = rewrite(entries[i].value)
        }
        var changed = false
        val result = HashMap<Hash, FunctionIR>(functions.size)
        for (i in entries.indices) {
            val fn = out[i]!!
            if (fn !== entries[i].value) changed = true
            result[entries[i].key] = fn
        }
        return if (changed) result else null
    }
}
