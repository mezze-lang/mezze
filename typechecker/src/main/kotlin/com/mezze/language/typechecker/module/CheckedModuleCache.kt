package com.mezze.language.typechecker.module

import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.ast.TypeSharing
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.store.MezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.typechecker.ResolverStats
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedModule
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

/**
 * Checked project modules, kept across runs: a module unchanged since it was last
 * checked is read back, not checked again.
 *
 * One entry per module, keyed by its source hash. What decides whether it is
 * still what checking would give is kept with it: its [CheckTrace] — the
 * interfaces of every module it imports, transitively, as they were — or, for
 * a module the trace cannot speak for ([Cutoff.trace] null), its identity,
 * which then must be unchanged. [ModuleTypeChecker] decides; this keeps and
 * reads. A store is wiped when a different compiler opens it, and a trace
 * names the compiler that wrote it.
 *
 * Kept as two parts: the INTERFACE (exports and their types — what importing the
 * module needs — with its [Cutoff]), and the BODY (its typed and parsed modules),
 * read only if something asks for it. Decoding every body was most of a cached run.
 *
 * Kept in [ModuleResolver.cacheStore]; off unless a command sets it, as `mez
 * check` does. The stdlib is never kept here — it is precompiled into the binary.
 */
@OptIn(ExperimentalSerializationApi::class)
object CheckedModuleCache {
    @Serializable
    private class Body(val typed: TypedModule, val parsed: ParsedModule?)

    /**
     * What is kept beside the interface's encoding: the module's [ModuleIface] and trace, and what
     * deciding whether to take it asks of the interface — so a module that is not imported by
     * anything checked is never decoded.
     */
    @Serializable
    private class Kept(
        val iface: ModuleIface,
        val trace: CheckTrace?,
        val identity: Hash?,
        val filePath: String?,
        val sourceHash: Hash?,
        /** Whether it carries lowered code. */
        val lowered: Boolean,
        /** Its effect and ability declarations: what the world's registry of them takes of every module cached. */
        val headers: List<com.mezze.language.parsedast.ParsedDecl>,
        /** Whether it was checked as a build checks it ([com.mezze.language.typechecker.Lowering.builds]). */
        val built: Boolean,
    )

    /** What is kept of a module: its interface, decoded, and its body, read when asked for. */
    class Stored internal constructor(
        private val modulePath: String,
        /** The identity it was checked under. */
        val identity: Hash?,
        private val filePath: String?,
        private val sourceHash: Hash?,
        /** Whether it carries lowered code. */
        val lowered: Boolean,
        /** Whether it was checked as a build checks it. */
        val built: Boolean,
        /** Its effect and ability declarations. */
        val headers: List<com.mezze.language.parsedast.ParsedDecl>,
        /** Its interface, decoded when first asked for. */
        val interfaceOf: Lazy<CachedModule>,
        val cutoff: Cutoff,
        private val body: () -> Pair<TypedModule?, ParsedModule?>,
    ) {
        /** The result as kept: its interface read when first asked for, its body when first asked for. */
        fun result(): TypedModuleResult =
            CachedModule.lazyResult(modulePath, filePath, sourceHash, identity, interfaceOf, headers, lazy(body), lazyOf(cutoff))
    }

    /** What is kept for [module], whatever it was checked against; null for nothing (or nothing readable). */
    fun read(module: LoadedModule): Stored? {
        // A store this run creates holds only what this run has kept.
        if (ModuleResolver.cacheStoreIsNew && module.modulePath !in kept) return null
        val (opened, key) = entryFor(module) ?: return null
        val store = opened ?: return null
        val raw = PhaseTiming.phase(module.modulePath, "cache-interface") {
            store.getCheckedInterface(module.modulePath, key)
        } ?: return null
        val (cachedBytes, cutoffBytes) = Interfaces.open(raw) ?: return null
        val kept = read(cutoffBytes, Kept.serializer()) ?: return null
        // Decoded when something reads it; a part that cannot be read then is a broken store, as a missing body is.
        val interfaceOf = lazy {
            val path = module.modulePath
            ResolverStats.interfacesDecoded.add(path)
            val cached = PhaseTiming.phase(path, "cache-interface") { decodeInterface(cachedBytes) }
                ?: error("the checked interface of $path is unreadable; delete .mez/store")
            check(cached.modulePath == path) { "the checked interface kept for $path is ${cached.modulePath}'s; delete .mez/store" }
            cached
        }
        return Stored(module.modulePath, kept.identity, kept.filePath, kept.sourceHash, kept.lowered, kept.built, kept.headers, interfaceOf, Cutoff(kept.iface, kept.trace, cachedBytes, kept.headers)) {
            // The interface was there, so the body is: one that cannot be read now
            // is a broken store, said so rather than taken as an empty module.
            val body = PhaseTiming.phase(module.modulePath, "cache-body") {
                store.getCheckedBody(module.modulePath, key)?.let { read(it, Body.serializer()) }
            } ?: error("the checked body of ${module.modulePath} is missing or unreadable; delete .mez/store")
            body.typed to body.parsed
        }
    }

    /** [result]'s interface without its parsed tree, encoded — what is kept, and what re-pointing rewrites. */
    internal fun encodeInterface(result: TypedModuleResult, ops: InherentImplOps? = null): ByteArray? =
        CachedModule.of(result, ops)?.let { write(CachedModule.serializer(), it.copy(parsedModule = null)) }

    /** [decls] with every identity in [map] replaced, as [Interfaces.replace] does the interface they are part of. */
    internal fun repointed(decls: List<com.mezze.language.parsedast.ParsedDecl>, map: Map<String, String>): List<com.mezze.language.parsedast.ParsedDecl> {
        if (decls.isEmpty() || map.isEmpty()) return decls
        val ser = kotlinx.serialization.builtins.ListSerializer(com.mezze.language.parsedast.ParsedDecl.serializer())
        return read(Interfaces.replace(write(ser, decls), map), ser) ?: error("re-pointed declarations are unreadable; delete .mez/store")
    }

    internal fun decodeInterface(bytes: ByteArray): CachedModule? = read(bytes, CachedModule.serializer())

    /**
     * Keep [result], checked from [module] — as a build checks it when [built] —
     * for later runs, in the background: encoding a checked module was a tenth of
     * checking a project cold, and nothing in this run reads it back. [flush]
     * waits for what is pending.
     */
    fun save(module: LoadedModule, result: TypedModuleResult, built: Boolean) {
        if (entryFor(module, open = false) == null) return
        val typed = result.typedModule ?: return
        kept.add(module.modulePath)
        pending.add(writers.submit {
            val (opened, key) = entryFor(module) ?: return@submit
            val store = opened ?: return@submit
            // No interface, no entry: a module kept without one could be taken
            // by nothing but its identity, which is what checking it again costs.
            val cutoff = PhaseTiming.phase(module.modulePath, "save-cutoff") { result.cutoff?.value } ?: return@submit
            val iface = PhaseTiming.phase(module.modulePath, "save-encode") { Interfaces.envelope(cutoff.cached, write(Kept.serializer(), Kept(cutoff.iface, cutoff.trace, result.identity, result.filePath, result.sourceHash, result.loweredFunctions.isNotEmpty(), result.effectAndAbilityHeaders, built))) }
            val body = PhaseTiming.phase(module.modulePath, "save-encode") { write(Body.serializer(), Body(typed, result.parsedModule)) }
            PhaseTiming.phase(module.modulePath, "save-put") { store.putCheckedModule(module.modulePath, key, iface, body) }
        })
    }

    /** Wait until every [save] so far is kept; a failed one is rethrown. */
    fun flush() {
        com.mezze.language.typechecker.StampRecords.flush()
        while (true) (pending.poll() ?: return).get()
    }

    private val pending = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()

    /** The modules [save] was asked to keep in this run. */
    private val kept: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Daemon threads: a run that ends without [flush] keeps what it finished. One per core: what is
     *  left when checking ends is what the run waits for, and then every core is free.
     *  Via [com.mezze.language.typechecker.MezzeExecutors] so the single-threaded
     *  WASM web image writes inline instead of crashing on Thread.start(). */
    private val writers = com.mezze.language.typechecker.MezzeExecutors.newPool(
        "checked-module-writer", Runtime.getRuntime().availableProcessors(), 0L)

    private fun <T> read(bytes: ByteArray, serializer: KSerializer<T>): T? = try {
        TypeSharing.read { CompactBinary.decode(serializer, bytes) }
    } catch (e: Exception) {
        // A schema this build cannot read: it is a cache — the module is checked instead.
        null
    }

    private fun <T> write(serializer: KSerializer<T>, value: T): ByteArray =
        TypeSharing.write { CompactBinary.encode(serializer, value) }

    /** Where [module] is kept, and under what key; with [open] false, only whether it would be. */
    private fun entryFor(module: LoadedModule, open: Boolean = true): Pair<MezzeStore?, String>? {
        if (ModulePathConventions.isStdlib(module.modulePath)) return null
        module.identity ?: return null
        val source = module.sourceHash ?: return null
        val cacheStore = ModuleResolver.cacheStore ?: return null
        return (if (open) cacheStore.value else null) to "$KEY_FORMAT:${source.hex}"
    }

    /** Bump when what an entry holds changes: one kept under another is never read. */
    private const val KEY_FORMAT = "v4"
}
