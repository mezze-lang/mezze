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

    /** Engine options baked from Mezze.toml (below the run-time MEZZE_ENGINE_OPTS). */
    @JvmStatic
    var engineOptions: Map<String, String> = emptyMap()

    /** Engine options baked from `--engine-opt` (above the run-time MEZZE_ENGINE_OPTS). */
    @JvmStatic
    var engineOverrides: Map<String, String> = emptyMap()

    /**
     * Install a decoded app. The one place the descriptor's fields are copied —
     * the image-build loader, the tail-appended binary and the sidecar all
     * call it, so a new field cannot be set by one path and forgotten by another.
     */
    @JvmStatic
    fun install(functions: List<FunctionIR>, desc: com.mezze.language.store.StoreSerialization.DeserializedEmbeddedAppMeta) {
        this.functions = functions
        appName = desc.appName
        // Entry identity is the content HASH (D1/D2). Must be set or
        // PipelineRunner falls back to name/positional (functions.last()) —
        // the wrong entry runs when main isn't the last hash-sorted decl.
        entryHash = desc.entryHash
        entryName = desc.entryName
        performerRecords = desc.performerRecords
        engineOptions = desc.engineOptions
        engineOverrides = desc.engineOverrides
        present = true
    }
}
