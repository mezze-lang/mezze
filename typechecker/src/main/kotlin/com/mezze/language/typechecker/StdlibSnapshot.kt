package com.mezze.language.typechecker

import com.mezze.language.stdlib.SnapshotContainer
import com.mezze.language.stdlib.StdlibRuntimeSnapshot
import com.mezze.language.typechecker.module.CachedModule
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.truffleir.FunctionIR
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor

/** Thrown when a snapshot's embedded schema fingerprint doesn't match the running
 *  code's — the snapshot was written by a build whose serializable types differ (a
 *  MezzeType/IR class added, removed, or reshaped) or whose file layout differs
 *  from the one this build reads. The caller recompiles from
 *  source; this is a clean, named signal, not a cryptic decode crash. */
class SchemaSkewException : RuntimeException {
    constructor(snapshotFp: String, runtimeFp: String) : super(
        "stdlib snapshot built for a different type schema (snapshot=$snapshotFp, runtime=$runtimeFp)")
    constructor(message: String) : super(message)
}

/**
 * Where a stdlib module's parts lie in the snapshot, for the one entry the
 * checker's cache holds for it: its [CachedModule] (the interface an importer
 * reads), its parsed body, and its typed module by hash.
 */
@Serializable
data class SnapshotModuleEntry(
    val path: String,
    val typedModule: Hash,
    /** Whether the checked module's parsed form is in the snapshot (section `parsed/<path>`). */
    val hasParsed: Boolean,
)

/**
 * The part of the snapshot every run reads: what resolving imports, the prelude
 * and the stamp surfaces need of every stdlib module without reading any module.
 * Everything per module, and everything only lowering reads, is a section of its own.
 */
@Serializable
data class SnapshotCore(
    val importContext: ModuleImportContext,
    val declHashes: Set<Hash>,
    val moduleHashes: Set<Hash>,
    /** The typed modules the snapshot carries, in the order a full read lists them. */
    val typedOrder: List<Hash>,
    val identities: StdlibIdentityTable?,
    /** Every stdlib module as an importer reads it, in cache order. */
    val modules: List<SnapshotModuleEntry>,
    /** The paths of the stamped modules, in order. */
    val stamped: List<String>,
    /** Every constructor of a stdlib variant or newtype — what an anonymous constructor is checked against. */
    val constructorNames: Set<String>,
    /** Every ability and effect name any stamped stdlib module declares. */
    val abilityNames: Set<String>,
    val effectNames: Set<String>,
    /** The effect and ability declarations of the stdlib's modules, as the shared header index reads them. */
    val headers: List<com.mezze.language.parsedast.ParsedDecl>,
)

/**
 * The snapshot read whole, as it was before it was in sections: what the writer
 * is given and what [readEager] returns. The runtime does not use this; it is the
 * reference the lazy accessors are held against.
 */
data class StdlibSnapshot(
    val importContext: ModuleImportContext,
    val functions: Map<Hash, FunctionIR>,
    val performers: List<List<String>>,
    val dependencyGraph: Map<Hash, Set<Hash>>,
    val abilityImpls: List<TypedAbilityImpl>,
    val declHashes: Set<Hash>,
    val moduleHashes: Set<Hash>,
    // #415: mono's declIndex needs stdlib TypedModules to specialize any
    // callsite that flows through a stdlib polymorphic decl (fold, map, …).
    // Optional so pre-v2 snapshots keep decoding via ignoreUnknownKeys.
    val typedModules: Map<Hash, TypedModule> = emptyMap(),
    /** Every stdlib ability, effect and public type by identity — see [StdlibIdentities]. */
    val identities: StdlibIdentityTable? = null,
    /**
     * Every stdlib module as an importer reads it. Loaded into the checker's
     * cache at start, so `use std::…` finds the module checked instead of
     * checking it again from source in every process.
     */
    val modules: List<com.mezze.language.typechecker.module.CachedModule> = emptyList(),
    /**
     * Which stdlib functions take dictionary parameters, by hash. Derived from
     * [typedModules] by a prescan that took 100 ms at every start; derived once,
     * here, instead.
     */
    val dictMethods: Map<Hash, Set<String>> = emptyMap(),
    /**
     * Every stdlib module as STAMPED — the parse with its identities, before the
     * checker transforms it. Served to the resolver as is, so a run never reads,
     * parses or stamps stdlib source: that was 125 ms of every `mez check`.
     */
    val stamped: List<StampedModule> = emptyList(),
) {
    companion object {
        const val RESOURCE_PATH = com.mezze.language.stdlib.StdlibSnapshotFile.RESOURCE_PATH

        // The names of the sections this file owns; the runtime's are in StdlibRuntimeSnapshot.
        const val CORE = "core"
        const val ABILITY_IMPLS = "abilityImpls"
        const val DICT_METHODS = "dictMethods"
        fun typedSection(h: Hash) = "typed/${h.hex}"
        fun moduleSection(path: String) = "module/$path"
        fun parsedSection(path: String) = "parsed/$path"
        fun stampedSection(path: String) = "stamped/$path"

        internal val implsSerializer: KSerializer<List<TypedAbilityImpl>> get() = ListSerializer(TypedAbilityImpl.serializer())
        internal val dictSerializer: KSerializer<Map<Hash, Set<String>>>
            get() = MapSerializer(Hash.serializer(), SetSerializer(String.serializer()))

        /**
         * A deterministic hash of the SERIALIZATION SCHEMA reachable from every
         * section — every `@Serializable` class's serial name, fields, and
         * (for sealed types like `MezzeType`) subclass set — and of the file layout.
         * `CURRENT_VERSION` was a manual bump that silently missed structural changes —
         * e.g. removing `MezzeType.BoolType` kept version 1, so a stale snapshot decoded
         * until it hit the missing subclass and threw a cryptic `SerializationException`.
         * This fingerprint changes automatically with the schema, so skew is DETECTED.
         */
        val schemaFingerprint: String by lazy {
            // Types are written shared (TypeSharing) and the file is in sections: the
            // descriptors below show neither, so the format says so itself.
            val sb = StringBuilder("layout:${SnapshotContainer.FORMAT};runtime:${StdlibRuntimeSnapshot.CURRENT_VERSION};types:shared-1;")
            val seen = HashSet<String>()
            fun walk(d: SerialDescriptor) {
                if (!seen.add(d.serialName)) return
                sb.append(d.serialName).append(':').append(d.kind).append('(')
                for (i in 0 until d.elementsCount) {
                    sb.append(d.getElementName(i)).append(',')
                    runCatching { walk(d.getElementDescriptor(i)) }
                }
                sb.append(')')
            }
            for (d in listOf(
                SnapshotCore.serializer().descriptor,
                TypedModule.serializer().descriptor,
                CachedModule.serializer().descriptor,
                com.mezze.language.parsedast.ParsedModule.serializer().descriptor,
                StampedModule.serializer().descriptor,
                implsSerializer.descriptor,
                dictSerializer.descriptor,
                StdlibRuntimeSnapshot.coreSerializer.descriptor,
                StdlibRuntimeSnapshot.chunkSerializer.descriptor,
                StdlibRuntimeSnapshot.dependencySerializer.descriptor,
            )) walk(d)
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        /**
         * Compute [schemaFingerprint] on another thread; join the result to wait for it. Here and not
         * in the caller because a thread started from inside a class's initialiser that runs code of
         * that class would wait for the initialiser it was started from.
         */
        fun computeFingerprintInBackground(): Thread =
            Thread({ schemaFingerprint }, "stdlib-snapshot-fingerprint").also { it.isDaemon = true; it.start() }

        /** Sibling resource holding [schemaFingerprint] of the build that wrote the
         *  snapshot. Checked BEFORE decode so schema skew is caught without reading a section. */
        const val FINGERPRINT_RESOURCE_PATH = com.mezze.language.stdlib.StdlibSnapshotFile.FINGERPRINT_RESOURCE_PATH

        /** True iff [storedFingerprint] is present AND differs from THIS build's
         *  [schemaFingerprint] — i.e. the snapshot was built against a different type
         *  schema and must be rejected. A null/absent fingerprint (older bundle) is
         *  NOT skew: proceed and let decode/version handle it (backward-compatible). */
        fun isSchemaSkew(storedFingerprint: String?): Boolean =
            storedFingerprint != null && storedFingerprint != schemaFingerprint

        /** The file for [snapshot]: the always-read sections first, then the ones a run needs by module, then the ones a run may never need. */
        fun encode(snapshot: StdlibSnapshot): ByteArray {
            val typedPresent = snapshot.typedModules.values.toList()
            val ctorNames = HashSet<String>()
            for (m in typedPresent) for (d in m.decls) {
                if (d is com.mezze.language.typedast.TypedTypeDecl) when (val def = d.definition) {
                    is com.mezze.language.typedast.TypedVariantDef -> ctorNames.addAll(def.constructors.keys)
                    is com.mezze.language.typedast.TypedNewtypeDef -> ctorNames.add(def.constructor)
                    else -> {}
                }
            }
            val stampedDecls = snapshot.stamped.flatMap { it.module.decls }
            // A module whose typed form is not shipped (the slim snapshot's, or one over the size cap) is not served from the snapshot.
            val modules = snapshot.modules.filter { it.typedModule in snapshot.typedModules }
            val entries = modules.map { SnapshotModuleEntry(it.modulePath, it.typedModule, it.parsedModule != null) }
            val core = SnapshotCore(
                importContext = snapshot.importContext,
                declHashes = snapshot.declHashes,
                moduleHashes = snapshot.moduleHashes,
                typedOrder = snapshot.typedModules.keys.toList(),
                identities = snapshot.identities,
                modules = entries,
                stamped = snapshot.stamped.map { it.modulePath },
                constructorNames = ctorNames,
                abilityNames = stampedDecls.filterIsInstance<com.mezze.language.parsedast.ParsedAbilityDecl>().mapTo(HashSet()) { it.name },
                effectNames = stampedDecls.filterIsInstance<com.mezze.language.parsedast.ParsedEffectDecl>().mapTo(HashSet()) { it.name },
                headers = modules.flatMap { it.headers.orEmpty() }.filter {
                    it is com.mezze.language.parsedast.ParsedEffectDecl || it is com.mezze.language.parsedast.ParsedAbilityDecl
                },
            )
            val runtime = StdlibRuntimeSnapshot.sections(
                snapshot.functions, snapshot.performers, snapshot.dependencyGraph,
            )
            val out = LinkedHashMap<String, ByteArray>()
            out[CORE] = SnapshotContainer.encode(SnapshotCore.serializer(), core)
            out[StdlibRuntimeSnapshot.CORE_SECTION] = runtime.remove(StdlibRuntimeSnapshot.CORE_SECTION)!!
            for (m in modules) {
                out[moduleSection(m.modulePath)] = SnapshotContainer.encode(CachedModule.serializer(), m.copy(parsedModule = null))
            }
            for (st in snapshot.stamped) out[stampedSection(st.modulePath)] = SnapshotContainer.encode(StampedModule.serializer(), st)
            for (m in modules) {
                val parsed = m.parsedModule ?: continue
                out[parsedSection(m.modulePath)] = SnapshotContainer.encode(com.mezze.language.parsedast.ParsedModule.serializer(), parsed)
            }
            for ((h, t) in snapshot.typedModules) out[typedSection(h)] = SnapshotContainer.encode(TypedModule.serializer(), t)
            out[ABILITY_IMPLS] = SnapshotContainer.encode(implsSerializer, snapshot.abilityImpls)
            out[DICT_METHODS] = SnapshotContainer.encode(dictSerializer, snapshot.dictMethods)
            out.putAll(runtime)   // the functions, then the dependency graph
            return SnapshotContainer.assemble(schemaFingerprint, out)
        }

        /** Per-section sizes of [encode]'s file, largest first, for the build to print. */
        fun sectionSizes(file: ByteArray): List<Pair<String, Int>> =
            SnapshotContainer.parse(file).index.sections.map { it.key to it.value.length }.sortedByDescending { it.second }

        /**
         * Read every section of [container] back into the one object it was written
         * from. Not for a run — it decodes all of the file; it is the reference the lazy
         * accessors are checked against.
         */
        fun readEager(container: SnapshotContainer): StdlibSnapshot {
            val core = container.decode(CORE, SnapshotCore.serializer())
            val rt = container.decode(StdlibRuntimeSnapshot.CORE_SECTION, StdlibRuntimeSnapshot.coreSerializer)
            val functions = LinkedHashMap<Hash, FunctionIR>()
            for (i in rt.functionChunks.indices) {
                for (fn in container.decode(StdlibRuntimeSnapshot.functionSection(i), StdlibRuntimeSnapshot.chunkSerializer)) functions[fn.hash] = fn
            }
            return StdlibSnapshot(
                importContext = core.importContext,
                functions = functions,
                performers = rt.performers,
                dependencyGraph = container.decode(StdlibRuntimeSnapshot.DEPENDENCY_SECTION, StdlibRuntimeSnapshot.dependencySerializer),
                abilityImpls = container.decode(ABILITY_IMPLS, implsSerializer),
                declHashes = core.declHashes,
                moduleHashes = core.moduleHashes,
                typedModules = core.typedOrder.associateWith { container.decode(typedSection(it), TypedModule.serializer()) },
                identities = core.identities,
                modules = core.modules.map { e ->
                    val cm = container.decode(moduleSection(e.path), CachedModule.serializer())
                    if (e.hasParsed) cm.copy(parsedModule = container.decode(parsedSection(e.path), com.mezze.language.parsedast.ParsedModule.serializer())) else cm
                },
                dictMethods = container.decode(DICT_METHODS, dictSerializer),
                stamped = core.stamped.map { container.decode(stampedSection(it), StampedModule.serializer()) },
            )
        }
    }
}


/** A stdlib module as the resolver stamped it, for [StdlibSnapshot.stamped]. */
@Serializable
data class StampedModule(
    val modulePath: String,
    val filePath: String,
    val sourceHash: Hash?,
    val module: com.mezze.language.parsedast.ParsedModule,
)
