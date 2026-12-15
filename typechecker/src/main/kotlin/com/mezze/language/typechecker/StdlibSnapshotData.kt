package com.mezze.language.typechecker

import com.mezze.language.stdlib.LazyFunctionMap
import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.stdlib.SnapshotLayoutException
import com.mezze.language.stdlib.StdlibRuntimeSnapshot
import com.mezze.language.stdlib.StdlibSnapshotFile
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.module.CachedModule
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typechecker.module.TypedModuleResult
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.truffleir.FunctionIR
import java.util.concurrent.ConcurrentHashMap

/**
 * A map whose entries are read, one by key, the first time that key is asked for.
 * The key set is known; the values are not read until something wants them.
 * Iterating the entries (or values) reads every one, in key order — what code
 * that walks all of them always paid.
 *
 * Safe for concurrent first access: each value is read once.
 */
internal class SectionMap<K : Any, V : Any>(
    keyList: List<K>,
    @Volatile private var load: ((K) -> V)?,
) : AbstractMap<K, V>() {
    private val keyOrder: Set<K> = LinkedHashSet(keyList)
    private val cache = ConcurrentHashMap<K, V>()
    @Volatile private var everything: Map<K, V>? = null

    override val size: Int get() = keyOrder.size
    override fun containsKey(key: K): Boolean = key in keyOrder
    override val keys: Set<K> get() = keyOrder

    override fun get(key: K): V? {
        if (key !in keyOrder) return null
        cache[key]?.let { return it }
        return cache.computeIfAbsent(key) { k -> (load ?: error("the snapshot's bytes were released before $k was read"))(k) }
    }

    fun all(): Map<K, V> {
        everything?.let { return it }
        val m = LinkedHashMap<K, V>(keyOrder.size * 2)
        for (k in keyOrder) m[k] = get(k)!!
        everything = m
        return m
    }

    override val entries: Set<Map.Entry<K, V>> get() = all().entries

    /** Read everything now and drop the reader — a native-image build keeps the values, not the file. */
    fun forceAllAndDetach() { all(); load = null }

    /** How many values have been read, for tests. */
    fun readCount(): Int = cache.size
}

/** A map read whole the first time anything asks about it. */
internal class DeferredMap<K, V>(private val source: Lazy<Map<K, V>>) : Map<K, V> {
    private val m: Map<K, V> get() = source.value
    override val size: Int get() = m.size
    override val keys: Set<K> get() = m.keys
    override val values: Collection<V> get() = m.values
    override val entries: Set<Map.Entry<K, V>> get() = m.entries
    override fun isEmpty(): Boolean = m.isEmpty()
    override fun containsKey(key: K): Boolean = m.containsKey(key)
    override fun containsValue(value: V): Boolean = m.containsValue(value)
    override fun get(key: K): V? = m[key]
    override fun equals(other: Any?): Boolean = m == other
    override fun hashCode(): Int = m.hashCode()
    override fun toString(): String = if (source.isInitialized()) m.toString() else "DeferredMap(unread)"
}

/** A list read whole the first time anything asks about it. */
internal class DeferredList<T>(private val source: Lazy<List<T>>) : AbstractList<T>() {
    private val l: List<T> get() = source.value
    override val size: Int get() = l.size
    override fun get(index: Int): T = l[index]
}

/**
 * The precompiled stdlib, as a run reads it from the snapshot ([SnapshotContainer]).
 *
 * Only the index and the always-needed core ([SnapshotCore]) are read here. Every
 * module's parts — stamped, checked-for-import, parsed body, typed — and the
 * whole-stdlib tables (ability impls, dictionary methods, lowered functions,
 * dependency graph) are read the first time they are asked for, and counted in
 * [SnapshotContainer.decodeLog].
 */
object StdlibSnapshotData {
    val present: Boolean
    val importContext: ModuleImportContext?
    val performers: List<Array<String>>
    val declHashes: Set<Hash>
    val moduleHashes: Set<Hash>
    val identities: StdlibIdentityTable?
    /** Every stdlib module that is served from the snapshot as an importer reads it, in cache order. */
    val modules: List<SnapshotModuleEntry>
    /** The stdlib's lowered functions: read a source file's worth at a time. */
    val functions: Map<Hash, FunctionIR>
    val dependencyGraph: Map<Hash, Set<Hash>>
    val abilityImpls: List<TypedAbilityImpl>
    val dictMethods: Map<Hash, Set<String>>
    val typedModules: Map<Hash, TypedModule>
    /** [StdlibSnapshot.stamped], by module path. */
    val stamped: Map<String, StampedModule>
    /** Every constructor of a stdlib variant or newtype. */
    val constructorNames: Set<String>
    /** Every ability and effect name a stdlib module declares (the stamped modules' union). */
    val abilityNames: Set<String>
    val effectNames: Set<String>
    /** The effect and ability declarations of the modules in [modules]. */
    val headers: List<com.mezze.language.parsedast.ParsedDecl>

    @Volatile private var container: SnapshotContainer?
    private val cachedModules: SectionMap<String, CachedModule>
    private val parsedBodies: SectionMap<String, ParsedModule>

    init {
        //     stacktrace stays gated. See task #203 + #201.
        var opened: SnapshotContainer? = null
        var core: SnapshotCore? = null
        try {
            if (StdlibSnapshotFile.bundled) {
                // Schema-skew guard: the sibling fingerprint records the type schema
                // the snapshot was BUILT against. If it differs from THIS build's, a
                // serializable class changed (added/removed/reshaped) — reject cleanly
                // rather than let a section decode hit the mismatch and throw something
                // cryptic (what happened when MezzeType.BoolType was removed). Absent
                // fingerprint (older bundle) ⇒ proceed, staying backward-compatible.
                //
                // Computing this build's fingerprint walks every serializer (about 50 ms),
                // so it runs beside the index and core reads; a core that will not decode
                // is reported as skew when the fingerprints differ, which is what it is.
                val storedFp = StdlibSnapshotFile.storedFingerprint()
                val fingerprint = StdlibSnapshot.computeFingerprintInBackground()
                fun skewed(): Boolean { fingerprint.join(); return StdlibSnapshot.isSchemaSkew(storedFp) }
                try {
                    opened = try {
                        PhaseTiming.phase("<stdlib>", "snapshot-open") { StdlibSnapshotFile.container() }
                    } catch (e: SnapshotLayoutException) {
                        // An older single-document file, or a layout this reader does not read:
                        // refused as skew, never read as the layout it is not.
                        throw SchemaSkewException("the bundled snapshot is in another layout (${e.message})")
                    }
                    core = PhaseTiming.phase("<stdlib>", "snapshot-core") { opened?.decode(StdlibSnapshot.CORE, SnapshotCore.serializer()) }
                } catch (e: SchemaSkewException) {
                    throw e
                } catch (e: Exception) {
                    if (skewed()) throw SchemaSkewException(storedFp!!, StdlibSnapshot.schemaFingerprint)
                    throw e
                }
                if (skewed()) throw SchemaSkewException(storedFp!!, StdlibSnapshot.schemaFingerprint)
            }
        } catch (e: SchemaSkewException) {
            // EXPECTED, not corruption: the bundled snapshot was built against a
            // different type schema (a serializable class changed). Recompiling from
            // source is the correct, self-healing recovery; a clean rebuild
            // regenerates the snapshot. Named + loud so it is never mistaken for the
            // cryptic SerializationException it replaces.
            System.err.println(
                "[mezze] stdlib snapshot is STALE — ${e.message}. Recompiling from " +
                "source (slower boot); rebuild (installDist) regenerates the snapshot."
            )
            opened = null; core = null
        } catch (e: Exception) {
            System.err.println(
                "[mezze] stdlib snapshot decode failed (${e.javaClass.simpleName}): " +
                "${e.message ?: "<no message>"} — falling back to source/SQLite compile " +
                "(slower boot). Set MEZZE_TYPECHECK_DEBUG=true for full stacktrace."
            )
            DebugLogger.debug(DebugLogger.Category.Stdlib) { e.stackTraceToString() }
            opened = null; core = null
        }

        val c = opened
        if (c != null && core != null) {
            val rt = try {
                c.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
                    .takeIf { it.version == StdlibRuntimeSnapshot.CURRENT_VERSION }
            } catch (e: Exception) {
                System.err.println(
                    "[mezze] stdlib snapshot decode failed (${e.javaClass.simpleName}): " +
                    "${e.message ?: "<no message>"} — falling back to source/SQLite compile " +
                    "(slower boot). Set MEZZE_TYPECHECK_DEBUG=true for full stacktrace."
                )
                null
            }
            if (rt == null) {
                container = null
                present = false
            } else {
                container = c
                present = true
            }
            importContext = core.importContext
            declHashes = core.declHashes
            moduleHashes = core.moduleHashes
            identities = core.identities
            modules = core.modules
            constructorNames = core.constructorNames
            abilityNames = core.abilityNames
            effectNames = core.effectNames
            headers = core.headers
            performers = rt?.performers?.map { it.toTypedArray() } ?: emptyList()
            functions = if (rt != null) LazyFunctionMap(c, rt.functionChunks) else emptyMap()
            dependencyGraph = DeferredMap(lazy { read(StdlibRuntimeSnapshot.DEPENDENCY_SECTION, StdlibRuntimeSnapshot.dependencySerializer) })
            abilityImpls = DeferredList(lazy { read(StdlibSnapshot.ABILITY_IMPLS, StdlibSnapshot.implsSerializer) })
            dictMethods = DeferredMap(lazy { read(StdlibSnapshot.DICT_METHODS, StdlibSnapshot.dictSerializer) })
            typedModules = SectionMap(core.typedOrder) { h ->
                read(StdlibSnapshot.typedSection(h), TypedModule.serializer()).also {
                    // What the snapshot's identity table already says; checked again where a module is read.
                    StdlibIdentities.register(it)
                }
            }
            stamped = SectionMap(core.stamped) { read(StdlibSnapshot.stampedSection(it), StampedModule.serializer()) }
            cachedModules = SectionMap(core.modules.map { it.path }) { read(StdlibSnapshot.moduleSection(it), CachedModule.serializer()) }
            parsedBodies = SectionMap(core.modules.filter { it.hasParsed }.map { it.path }) {
                read(StdlibSnapshot.parsedSection(it), ParsedModule.serializer())
            }
            if (rt != null && System.getProperty("org.graalvm.nativeimage.imagecode") == "buildtime") {
                // A native image is built from a decode of EVERYTHING, so the image carries the values and none of the
                // 50 MB file: laziness is for a JVM, which pays for what it touches.
                c.awaitAll()
                (functions as LazyFunctionMap).forceAllAndDetach()
                listOf(dependencyGraph.size, abilityImpls.size, dictMethods.size)
                (typedModules as SectionMap).forceAllAndDetach()
                (stamped as SectionMap).forceAllAndDetach()
                cachedModules.forceAllAndDetach()
                parsedBodies.forceAllAndDetach()
                container = null
                StdlibSnapshotFile.release()
            }
        } else {
            present = false
            container = null
            importContext = null
            performers = emptyList()
            declHashes = emptySet()
            moduleHashes = emptySet()
            identities = null
            modules = emptyList()
            constructorNames = emptySet()
            abilityNames = emptySet()
            effectNames = emptySet()
            headers = emptyList()
            functions = emptyMap()
            dependencyGraph = emptyMap()
            abilityImpls = emptyList()
            dictMethods = emptyMap()
            typedModules = emptyMap()
            stamped = emptyMap()
            cachedModules = SectionMap<String, CachedModule>(emptyList()) { error("no snapshot") }
            parsedBodies = SectionMap<String, ParsedModule>(emptyList()) { error("no snapshot") }
        }
    }

    private fun <T> read(name: String, serializer: kotlinx.serialization.KSerializer<T>): T =
        (container ?: error("the snapshot's bytes were released before section '$name' was read")).decode(name, serializer)

    /**
     * Each name a stdlib module exports as a value, with the paths of the modules that export it.
     * Read the first time an "is exported from" hint asks, and the same in every run: it is the
     * snapshot's, not whatever modules this process happened to check before.
     */
    val valueExporters: Map<String, List<String>> by lazy {
        val byName = HashMap<String, MutableList<String>>()
        for (path in cachedModules.keys) for (e in cachedModules[path]!!.exports) {
            if (e.type == com.mezze.language.typechecker.module.ExportedItemType.FUNCTION &&
                e.visibility == com.mezze.language.parsedast.Visibility.PUBLIC) byName.getOrPut(e.name) { ArrayList(2) }.add(path)
        }
        byName
    }

    /**
     * Each stdlib module's public exports, name to kind: what an import diagnostic offers
     * instead of a name the module does not export. A constructor is left out: a tag
     * belongs to no module and is never imported.
     */
    val exportKinds: Map<String, Map<String, com.mezze.language.typechecker.module.ExportedItemType>> by lazy {
        val out = HashMap<String, Map<String, com.mezze.language.typechecker.module.ExportedItemType>>()
        for (path in cachedModules.keys) {
            if (path.substringAfterLast("::").startsWith("_")) continue
            val exports = cachedModules[path]!!.exports.filter { it.visibility == com.mezze.language.parsedast.Visibility.PUBLIC }
            out[path] = exports
                .filter { it.type != com.mezze.language.typechecker.module.ExportedItemType.CONSTRUCTOR }
                .associate { it.name to it.type }
        }
        out
    }

    /** [entry] as an importer reads it; its typed module and parsed body are read when first asked for. */
    fun moduleResult(entry: SnapshotModuleEntry): TypedModuleResult =
        cachedModules[entry.path]!!.toResult(lazy {
            typedModules[entry.typedModule] to (if (entry.hasParsed) parsedBodies[entry.path] else null)
        })
}

/**
 * Starts reading the snapshot's index and core on another thread, so a command
 * that is about to check does not wait for it when the checker first asks: the
 * command's own start-up (reading the project, parsing) is time the decode can use.
 * Lives apart from [StdlibSnapshotData] because calling a member of THAT object
 * initialises it on the calling thread.
 */
object StdlibSnapshotPreload {
    private val started = java.util.concurrent.atomic.AtomicBoolean()

    /** Safe to call any number of times: the first starts it; whoever asks for the data first waits for the one initialisation. */
    @JvmStatic
    fun start() {
        if (!StdlibSnapshotFile.bundled || !started.compareAndSet(false, true)) return
        Thread({ try { StdlibSnapshotData.present } catch (_: Throwable) { /* the first real ask reports it */ } }, "stdlib-snapshot-preload")
            .also { it.isDaemon = true; it.start() }
    }
}
