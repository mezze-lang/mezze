package com.mezze.interpreter.standalone

import com.mezze.language.truffleir.FunctionIR

/**
 * In-image holder for an AOT-compiled Mezze app's FunctionIRs +
 * metadata. Populated at native-image build time by [EmbeddedAppLoader]'s
 * static initializer (which native-image runs in the build JVM, then
 * snapshots the resulting heap into the binary's `.data` section).
 *
 * Runtime semantics — when [present] is true, [StandaloneMain] reads
 * the fields directly and skips the SQLite path entirely. No JDBC, no
 * resource decode, no CBOR deserialize at runtime. The deserialized
 * object graph is already laid out in memory.
 *
 * For the JVM jar build (no `mez build --native`), [EmbeddedAppLoader]
 * never runs its build-time init, [present] stays false, and the
 * existing SQLite path handles everything as before.
 */
object EmbeddedApp {
    @JvmStatic
    @Volatile
    var present: Boolean = false

    @JvmStatic
    var functions: List<FunctionIR> = emptyList()

    /**
     * A jar's program, decoded a function at a time ([EmbeddedAppLoader] on a
     * JVM). Null where the functions are [functions], decoded whole (a native
     * image's heap, a tail or sidecar CBOR).
     */
    @JvmStatic
    var program: com.mezze.interpreter.runtime.ClosedProgram? = null

    /** How many functions the app holds, whichever form they are in. */
    @JvmStatic
    val functionCount: Int get() = program?.size ?: functions.size

    @JvmStatic
    var performerRecords: List<Array<String>> = emptyList()

    /** Entry-point identity: entry function content-hash hex. Selection keys on this, never on a name. */
    @JvmStatic
    var entryHash: String? = null

    /** Display-only entry name; NEVER a selection key. */
    @JvmStatic
    var entryName: String? = null

    @JvmStatic
    var appName: String = ""
}
