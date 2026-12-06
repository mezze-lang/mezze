package com.mezze.language.typechecker

/**
 * An exception the checker met where it had a way on without what it was after:
 * a module checked instead of read back, a program checked whole instead of by
 * what an edit reached, a result kept with no interface. The answer stays what
 * checking gives; only the time it takes moves. Such an exception is still a bug
 * of the checker's, and catching it silently hid bugs behind slower runs — or
 * behind unrelated test failures far from the fault.
 *
 * So it is never dropped:
 *  - where [strict] (every test JVM, `-Dmezze.internal.strict=1`; or
 *    `MEZZE_INTERNAL_STRICT=1`), [report] throws it on, so the test that met it fails at it;
 *  - otherwise it is said on standard error as an internal error, once per place
 *    in a run, and kept in [seen].
 *
 * What a place EXPECTS to meet (a module that does not check, a source that does
 * not parse) is not one of these: it is caught by its own type before it gets here.
 */
object InternalFailure {
    /** Whether an internal failure is thrown on rather than said: in tests. */
    val strict: Boolean =
        System.getProperty("mezze.internal.strict") == "1" || System.getenv("MEZZE_INTERNAL_STRICT") == "1"

    /** Every internal failure met in this run, as `where: exception`. */
    val seen: java.util.concurrent.ConcurrentLinkedQueue<String> = java.util.concurrent.ConcurrentLinkedQueue()

    private val said: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * [e], met at [where] by a caller that goes on without it: thrown on where [strict], said otherwise.
     * A [VirtualMachineError] (out of memory, a stack too deep) is the machine's, not the checker's: thrown on always.
     */
    fun report(where: String, e: Throwable) {
        if (e is VirtualMachineError) throw e
        if (e is InterruptedException) Thread.currentThread().interrupt()
        seen.add("$where: $e")
        if (strict) throw IllegalStateException("internal error in $where: $e", e)
        if (said.add(where)) System.err.println("mez: internal error in $where, worked around (please report): $e")
    }
}
