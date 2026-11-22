package com.mezze.language.stdlib

import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typedast.Hash
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import java.util.concurrent.ConcurrentHashMap

/** The lowered functions of one chunk of the snapshot: those of one stdlib source file. */
@Serializable
data class FunctionChunk(val name: String, val hashes: List<Hash>)

/**
 * The always-read part of the runtime view of the snapshot: the performer
 * records, and which chunk each lowered function lies in. The functions
 * themselves and the dependency graph are separate sections, read when asked.
 */
@Serializable
data class RuntimeCore(
    val version: Int = StdlibRuntimeSnapshot.CURRENT_VERSION,
    val performers: List<List<String>>,
    val functionChunks: List<FunctionChunk>,
)

/**
 * The runtime-only sections of the stdlib snapshot (see [SnapshotContainer]).
 *
 * Field set is the minimum needed by :interpreter at execution time:
 *   - `functions/<n>`: hash → FunctionIR for stdlib bodies, one chunk per source file
 *   - `runtime`: the performer records (handler chain init) and the chunk index
 *   - `dependencyGraph`: hash → set of referenced hashes (transitive closure walks)
 *
 * This lives in :stdlib, which depends only on :ast, so the interpreter reads
 * it without the typechecker. The compiler's own sections sit beside these in
 * the same file.
 */
object StdlibRuntimeSnapshot {
    const val CURRENT_VERSION = 2
    const val CORE_SECTION = "runtime"
    const val DEPENDENCY_SECTION = "dependencyGraph"
    fun functionSection(chunk: Int) = "functions/$chunk"

    val coreSerializer: KSerializer<RuntimeCore> get() = RuntimeCore.serializer()
    val chunkSerializer: KSerializer<List<FunctionIR>> get() = ListSerializer(FunctionIR.serializer())
    val dependencySerializer: KSerializer<Map<Hash, Set<Hash>>>
        get() = MapSerializer(Hash.serializer(), SetSerializer(Hash.serializer()))

    /** The runtime sections for the given data, to go into a [SnapshotContainer.assemble]. */
    fun sections(
        functions: Map<Hash, FunctionIR>,
        performers: List<List<String>>,
        dependencyGraph: Map<Hash, Set<Hash>>,
    ): LinkedHashMap<String, ByteArray> {
        // One chunk per source file: a module's functions are asked for together.
        val byFile = LinkedHashMap<String, MutableList<FunctionIR>>()
        for (fn in functions.values) byFile.getOrPut(fn.sourceFile) { ArrayList() }.add(fn)
        val chunks = byFile.entries.toList()
        val out = LinkedHashMap<String, ByteArray>()
        out[CORE_SECTION] = SnapshotContainer.encode(
            coreSerializer,
            RuntimeCore(
                performers = performers,
                functionChunks = chunks.map { (file, fns) -> FunctionChunk(file, fns.map { it.hash }) },
            ),
        )
        out[DEPENDENCY_SECTION] = SnapshotContainer.encode(dependencySerializer, dependencyGraph)
        for ((i, e) in chunks.withIndex()) out[functionSection(i)] = SnapshotContainer.encode(chunkSerializer, e.value)
        return out
    }
}

/**
 * The stdlib's lowered functions by hash, each chunk decoded when a function in
 * it is first asked for. Listing the KEYS or asking whether one is present reads
 * nothing; iterating the entries or values reads every chunk — correct, and what
 * the code that walks all of them always paid.
 *
 * Safe for concurrent first access: a chunk is decoded once, and every thread
 * that asked gets that one decode.
 */
class LazyFunctionMap(
    container: SnapshotContainer,
    private val chunks: List<FunctionChunk>,
) : AbstractMap<Hash, FunctionIR>() {
    @Volatile private var source: SnapshotContainer? = container
    private val chunkOf: Map<Hash, Int>
    private val decodedChunks = ConcurrentHashMap<Int, Map<Hash, FunctionIR>>()
    @Volatile private var everything: Map<Hash, FunctionIR>? = null

    init {
        val m = HashMap<Hash, Int>()
        for ((i, c) in chunks.withIndex()) for (h in c.hashes) m[h] = i
        chunkOf = m
    }

    private fun chunk(i: Int): Map<Hash, FunctionIR> {
        decodedChunks[i]?.let { return it }
        return decodedChunks.computeIfAbsent(i) {
            val c = source ?: error("the snapshot's bytes were released before chunk $i was read")
            c.decode(StdlibRuntimeSnapshot.functionSection(i), StdlibRuntimeSnapshot.chunkSerializer).associateBy { it.hash }
        }
    }

    override val size: Int get() = chunkOf.size
    override fun containsKey(key: Hash): Boolean = key in chunkOf
    override fun get(key: Hash): FunctionIR? {
        val i = chunkOf[key] ?: return null
        return chunk(i)[key]
    }
    override val keys: Set<Hash> get() = chunkOf.keys

    /** Every function, reading every chunk. */
    fun all(): Map<Hash, FunctionIR> {
        everything?.let { return it }
        val m = LinkedHashMap<Hash, FunctionIR>(chunkOf.size * 2)
        for (i in chunks.indices) m.putAll(chunk(i))
        everything = m
        return m
    }

    override val entries: Set<Map.Entry<Hash, FunctionIR>> get() = all().entries

    /** Decode every chunk and let go of the file's bytes — what a native-image build does so the image carries the functions, not the file. */
    fun forceAllAndDetach() {
        all()
        source = null
    }

    /** The chunks decoded so far, for tests. */
    fun decodedChunkCount(): Int = decodedChunks.size
}
