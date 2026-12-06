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
    /**
     * A body as kept: its typed module and its parsed module, encoded apart, so a
     * reader of one never decodes the other — lowering reads the typed modules of a
     * project's imports and none of their trees, which were most of a body.
     */
    private object Body {
        fun encode(typed: TypedModule, parsed: ParsedModule?): ByteArray {
            val t = write(TypedModule.serializer(), typed)
            val p = parsed?.let { write(ParsedModule.serializer(), it) }
            val out = java.nio.ByteBuffer.allocate(5 + t.size + (p?.size ?: 0))
            out.put(if (p == null) 0 else 1).putInt(t.size).put(t)
            if (p != null) out.put(p)
            return out.array()
        }

        /** The typed half of [bytes]; null when unreadable. */
        fun typed(bytes: ByteArray): TypedModule? {
            if (bytes.size < 5) return null
            val n = java.nio.ByteBuffer.wrap(bytes, 1, 4).int
            if (n < 0 || 5 + n > bytes.size) return null
            return read(bytes.copyOfRange(5, 5 + n), TypedModule.serializer())
        }

        /** The parsed half of [bytes]: null when none was kept; [Unreadable] when it cannot be read. */
        fun parsed(bytes: ByteArray): ParsedModule? {
            if (bytes.size < 5) throw Unreadable()
            if (bytes[0].toInt() == 0) return null
            val n = java.nio.ByteBuffer.wrap(bytes, 1, 4).int
            if (n < 0 || 5 + n > bytes.size) throw Unreadable()
            return read(bytes.copyOfRange(5 + n, bytes.size), ParsedModule.serializer()) ?: throw Unreadable()
        }

        class Unreadable : RuntimeException()
    }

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
        /** Its effect and ability declarations. */
        val headers: List<com.mezze.language.parsedast.ParsedDecl>,
        /** Its interface, decoded when first asked for. */
        val interfaceOf: Lazy<CachedModule>,
        val cutoff: Cutoff,
        /** Its parsed module, read from the store when asked for, apart from the typed one. */
        private val parsed: () -> ParsedModule?,
        private val body: () -> Pair<TypedModule?, ParsedModule?>,
    ) {
        /**
         * The result as kept: its interface read when first asked for, its typed and parsed modules each when
         * first asked for — and read again from the store if let go ([TypedModuleResult.forgetBody]).
         */
        fun result(): TypedModuleResult =
            CachedModule.lazyResult(modulePath, filePath, sourceHash, identity, interfaceOf, headers, lazy(body), lazyOf(cutoff),
                parsed = lazy(parsed), source = body to parsed)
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
        ResolverStats.keptRead.add(module.modulePath)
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
        // Read from the store each time a half is asked for, and not held: the store keeps it.
        val bytes = {
            store.getCheckedBody(module.modulePath, key) ?: error("the checked body of ${module.modulePath} is missing; delete .mez/store")
        }
        return Stored(module.modulePath, kept.identity, kept.filePath, kept.sourceHash, kept.lowered, kept.headers, interfaceOf, Cutoff(kept.iface, kept.trace, cachedBytes, kept.headers), { parsedOf(module.modulePath, bytes()) }) {
            // The interface was there, so the body is: one that cannot be read now
            // is a broken store, said so rather than taken as an empty module.
            typedOf(module.modulePath, bytes()) to null
        }
    }

    private fun typedOf(path: String, bytes: ByteArray): TypedModule =
        PhaseTiming.phase(path, "cache-body") { Body.typed(bytes) } ?: error("the checked body of $path is unreadable; delete .mez/store")

    private fun parsedOf(path: String, bytes: ByteArray): ParsedModule? =
        PhaseTiming.phase(path, "cache-parsed") {
            try { Body.parsed(bytes) } catch (_: Body.Unreadable) { error("the checked body of $path is unreadable; delete .mez/store") }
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
     * Keep [result], checked from [module], for later runs — the one entry a check, `dev`, the editor
     * and a build all read and write: checking keeps the same typed module whoever asks, in the background: encoding a checked module was a tenth of
     * checking a project cold, and nothing in this run reads it back. [flush]
     * waits for what is pending.
     */
    fun save(module: LoadedModule, result: TypedModuleResult) {
        if (entryFor(module, open = false) == null) return
        val typed = result.typedModule ?: return
        kept.add(module.modulePath)
        // Decided here, on the thread that checked it: the run's policy when it was checked.
        val release = releaseBodies
        // Encoded without the store: on a first check it is still being created, and only the put needs it.
        val (_, key) = entryFor(module, open = false) ?: return
        val cacheStore = ModuleResolver.cacheStore ?: return
        pending.add(writers.submit {
            // No interface, no entry: a module kept without one could be taken
            // by nothing but its identity, which is what checking it again costs.
            val cutoff = PhaseTiming.phase(module.modulePath, "save-cutoff") { result.cutoff?.value } ?: return@submit
            val iface = PhaseTiming.phase(module.modulePath, "save-encode") { Interfaces.envelope(cutoff.cached, write(Kept.serializer(), Kept(cutoff.iface, cutoff.trace, result.identity, result.filePath, result.sourceHash, result.loweredFunctions.isNotEmpty(), result.effectAndAbilityHeaders))) }
            val body = PhaseTiming.phase(module.modulePath, "save-encode") { Body.encode(typed, result.parsedModule) }
            // A run that will not lower holds the typed body no longer than it takes to keep it: read
            // back, if asked, from its encoding while that waits to be put, and from the store once it is.
            val path = module.modulePath
            if (release) {
                result.releaseBody({ readBackTyped(path) { body } }) { readBackParsed(path) { body } }
                if (result.bodyReleased) bodiesReleased.incrementAndGet()
            }
            pending.add(com.mezze.language.typechecker.StorePuts.submit {
                val store = cacheStore.value
                PhaseTiming.phase(path, "save-put") { store.putCheckedModule(path, key, iface, body) }
                if (release && result.bodyReleased) result.releaseBody({ readBackTyped(path) { store.getCheckedBody(path, key) } }) { readBackParsed(path) { store.getCheckedBody(path, key) } }
                // Its stamp record was put before this (one putter, in order): the resolver's trees go now,
                // read back from the record if anything asks.
                if (release) ModuleResolver.releaseKept(com.mezze.language.typechecker.World.DEFAULT, path)
                // Its own trace and encoding are what keeping it needed; importers read its interface.
                if (release) cutoff.release {
                    cutoffsReloaded.incrementAndGet()
                    val (cachedBytes, cutoffBytes) = store.getCheckedInterface(path, key)?.let(Interfaces::open)
                        ?: error("the checked interface of $path is missing or unreadable; delete .mez/store")
                    val kept = read(cutoffBytes, Kept.serializer()) ?: error("the checked interface of $path is unreadable; delete .mez/store")
                    cachedBytes to kept.trace
                }
                store
            })
        })
    }

    /**
     * Let go of what this run checked and kept — each module's typed body, and the
     * resolver's tree of it — once it is in the store; read back from there if
     * anything asks. [releaseBodies] does it as each module is kept, for a run that
     * never lowers; a long-running session that does (`mez dev`) does it after each
     * compile, so between compiles the heap holds no module's body.
     */
    fun releaseKept() {
        flush()
        val cacheStore = ModuleResolver.cacheStore ?: return
        val store = cacheStore.value
        val results = ModuleTypeChecker.getAllCachedModules()
        for (path in kept) {
            val result = results[path] ?: continue
            val source = result.sourceHash ?: continue
            if (!result.bodyReleased && result.bodyRead) {
                val key = "$KEY_FORMAT:${source.hex}"
                if (store.getCheckedInterface(path, key) == null) continue
                result.releaseBody({ readBackTyped(path) { store.getCheckedBody(path, key) } }) { readBackParsed(path) { store.getCheckedBody(path, key) } }
            }
            ModuleResolver.releaseKept(com.mezze.language.typechecker.World.DEFAULT, path)
        }
    }

    /** A released typed body read back, from [bytes] — its kept encoding; its parsed module only when asked for. */
    private fun readBackTyped(path: String, bytes: () -> ByteArray?): Pair<TypedModule?, ParsedModule?> {
        bodiesReloaded.incrementAndGet()
        val b = bytes() ?: error("the checked body of $path is missing; delete .mez/store")
        return typedOf(path, b) to null
    }

    /** A released body's parsed module read back from [bytes]. */
    private fun readBackParsed(path: String, bytes: () -> ByteArray?): ParsedModule? =
        parsedOf(path, bytes() ?: error("the checked body of $path is missing; delete .mez/store"))

    /**
     * Whether a module's typed body (and its trace) is let go once it is kept ([save]) — read back
     * from the store if something asks for it again. A policy of the run, set by a command that
     * checks without lowering (`mez check`): only lowering reads the bodies of the modules a check
     * imports, and holding every one of them was most of what a cold check of a large project kept
     * live.
     */
    @Volatile
    var releaseBodies: Boolean = false

    /** Typed bodies let go by [releaseBodies], and read back since — for measuring. */
    val bodiesReleased = java.util.concurrent.atomic.AtomicInteger()
    val bodiesReloaded = java.util.concurrent.atomic.AtomicInteger()
    /** Cutoffs whose trace or encoding was read back after [releaseBodies] let them go — for measuring. */
    val cutoffsReloaded = java.util.concurrent.atomic.AtomicInteger()

    /** Wait until every [save] so far is kept; a failed one is rethrown. (A save's put is queued before the save is done.) */
    fun flush() {
        com.mezze.language.typechecker.StampRecords.flush()
        com.mezze.language.typechecker.compiler.LoweredUnits.flush()
        com.mezze.language.typechecker.compiler.LoweringFacts.flush()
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
    private const val KEY_FORMAT = "v8"
}
