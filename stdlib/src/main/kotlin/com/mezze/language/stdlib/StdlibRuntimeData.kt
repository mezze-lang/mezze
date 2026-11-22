package com.mezze.language.stdlib

import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typedast.Hash

/**
 * Runtime-only view of the precompiled stdlib.
 *
 * Lives in :stdlib (depends only on :ast) so :interpreter can read it
 * without dragging :typechecker onto the runtime classpath.
 *
 * # Loading
 *
 * `StdlibRuntimeData` is populated in one of two ways:
 *
 * 1. **Self-load from the snapshot.** Triggered by the `init {}` block on
 *    first class access. Reads the index and the small runtime section of
 *    `META-INF/mezze/stdlib-snapshot.cbor` ([SnapshotContainer]); the lowered
 *    functions are decoded a source file at a time as they are asked for, and
 *    the dependency graph when first asked for. This is the path user binaries
 *    take (native + JVM jar) and the warm-cache path for the CLI.
 *
 * 2. **Push from PrecompiledStdlib.** When :typechecker runs the full
 *    compile pipeline (no snapshot available — first `mez init`,
 *    snapshot rebuild, stdlib dev work), it calls [install] after
 *    computing the data. This is how non-snapshot CLI/LSP runs
 *    populate the runtime view.
 *
 * Native-image: this object is initialized at build time via
 *   --initialize-at-build-time=com.mezze.language.stdlib.StdlibRuntimeData
 * and at build time EVERYTHING is decoded (see [tryLoadFromResource]), so the
 * maps land in the binary's `.data` section and there is zero runtime decode
 * cost — the laziness is for a JVM, which pays for what it touches.
 */
object StdlibRuntimeData {

    @Volatile private var _preloweredFunctions: Map<Hash, FunctionIR> = emptyMap()
    @Volatile private var _preloweredPerformerRecords: List<Array<String>> = emptyList()
    @Volatile private var _dependencyGraph: Lazy<Map<Hash, Set<Hash>>> = lazyOf(emptyMap())
    @Volatile private var _present: Boolean = false

    /**
     * Whether the data has been settled: loaded from the snapshot, or pushed by [install].
     * The self-load happens at the first read, not when the class initialises, so a process
     * whose compiler pushes the data ([install], the first thing PrecompiledStdlib does)
     * never reads the snapshot's runtime section a second time.
     */
    @Volatile private var settled = false
    private val loadLock = Any()

    init {
        // A native image is built from a decode of everything, and the class is initialised in the build JVM.
        if (inImageBuild()) ensureLoaded()
    }

    private fun ensureLoaded() {
        if (settled) return
        synchronized(loadLock) {
            if (settled) return
            try { tryLoadFromResource() } finally { settled = true }
        }
    }

    val preloweredFunctions: Map<Hash, FunctionIR>
        get() { ensureLoaded(); return _preloweredFunctions }

    val preloweredPerformerRecords: List<Array<String>>
        get() { ensureLoaded(); return _preloweredPerformerRecords }

    val dependencyGraph: Map<Hash, Set<Hash>>
        get() { ensureLoaded(); return _dependencyGraph.value }

    /** True once data is available (either from snapshot or install()). */
    val present: Boolean
        get() { ensureLoaded(); return _present }

    /**
     * Push runtime data into this object.
     *
     * Called by :typechecker's PrecompiledStdlib when it compiles the
     * stdlib from sources (no snapshot path). Overwrites any prior load
     * — last writer wins, which matches the existing PrecompiledStdlib
     * semantics (one process = one stdlib snapshot).
     */
    @JvmStatic
    fun install(
        preloweredFunctions: Map<Hash, FunctionIR>,
        preloweredPerformerRecords: List<Array<String>>,
        dependencyGraph: Map<Hash, Set<Hash>>,
    ) {
        installLazy(preloweredFunctions, preloweredPerformerRecords, lazyOf(dependencyGraph))
    }

    /** As [install], with the graph read when first asked for. */
    @JvmStatic
    fun installLazy(
        preloweredFunctions: Map<Hash, FunctionIR>,
        preloweredPerformerRecords: List<Array<String>>,
        dependencyGraph: Lazy<Map<Hash, Set<Hash>>>,
    ) {
        synchronized(loadLock) {
            _preloweredFunctions = preloweredFunctions
            _preloweredPerformerRecords = preloweredPerformerRecords
            _dependencyGraph = dependencyGraph
            _present = true
            settled = true
        }
    }

    private fun tryLoadFromResource() {
        try {
            val container = StdlibSnapshotFile.container()
                ?: return  // No snapshot bundled — caller will install() later.
            val core = container.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
            if (core.version != StdlibRuntimeSnapshot.CURRENT_VERSION) return
            val functions = LazyFunctionMap(container, core.functionChunks)
            val graph = lazy { container.decode(StdlibRuntimeSnapshot.DEPENDENCY_SECTION, StdlibRuntimeSnapshot.dependencySerializer) }
            _preloweredFunctions = functions
            _preloweredPerformerRecords = core.performers.map { it.toTypedArray() }
            _dependencyGraph = graph
            _present = true
            if (inImageBuild()) {
                // The image keeps what is decoded, not the file: decode all of it now.
                container.awaitAll()
                functions.forceAllAndDetach()
                _dependencyGraph = lazyOf(graph.value)
                StdlibSnapshotFile.release()
            }
        } catch (e: Exception) {
            System.err.println(
                "[mezze] stdlib runtime snapshot decode failed (${e.javaClass.simpleName}): " +
                "${e.message ?: "<no message>"} — falling back to source compile " +
                "(slower boot). Set MEZZE_DEBUG=1 for full stacktrace."
            )
            if (System.getenv("MEZZE_DEBUG") != null) {
                e.printStackTrace(System.err)
            }
        }
    }

    /** True while a native image is being BUILT: this class is initialised then, in the build JVM. */
    internal fun inImageBuild(): Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") == "buildtime"
}
