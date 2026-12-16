package com.mezze.language.typechecker.module

import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.ast.TypeSharing
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.store.MezzeStore
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.typechecker.ResolverStats
import com.mezze.language.typechecker.TypeChecker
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
     * The typed module alone. Its parsed tree is the resolver's, kept with its stamp record: read from there
     * if something asks ([TypedModuleResult.parsedModule]), never kept twice.
     */
    @Serializable
    private class Body(val typed: TypedModule)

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
        /** How many warnings checking it gave: their rows are put beside it, before it. */
        val warned: Int,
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
        /** What checking it warned of: kept as rows beside it, read when asked for. */
        val warnings: KeptWarnings,
        private val body: () -> Pair<TypedModule?, ParsedModule?>,
    ) {
        /**
         * The result as kept: its interface read when first asked for, its typed and parsed modules each when
         * first asked for — and read again from the store if let go ([TypedModuleResult.forgetBody]).
         */
        fun result(): TypedModuleResult =
            CachedModule.lazyResult(modulePath, filePath, sourceHash, identity, interfaceOf, headers, lazy(body), lazyOf(cutoff), warnings,
                parsed = lazy { null }, source = body to { null })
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
        val (cachedBytes, cutoffBytes) = Interfaces.open(raw) ?: run {
            com.mezze.language.typechecker.InternalFailure.report("reading the checked module kept for ${module.modulePath}", IllegalStateException("not an interface envelope"))
            return null
        }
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
        // Kept under its file's NAME (src/app.mz — SourcePaths), as everything kept is: the file is the one read now.
        val filePath = module.filePath.takeIf { kept.filePath != null }
        return Stored(module.modulePath, kept.identity, filePath, kept.sourceHash, kept.lowered, kept.headers, interfaceOf, Cutoff(kept.iface, kept.trace, cachedBytes, kept.headers), KeptWarnings(module.modulePath, key, filePath, kept.warned)) {
            // The interface was there, so the body is: one that cannot be read now
            // is a broken store, said so rather than taken as an empty module.
            val body = PhaseTiming.phase(module.modulePath, "cache-body") {
                store.getCheckedBody(module.modulePath, key)?.let { read(it, Body.serializer()) }
            } ?: error("the checked body of ${module.modulePath} is missing or unreadable; delete .mez/store")
            body.typed to null
        }
    }

    /** [result]'s interface without its parsed tree, encoded — what is kept, and what re-pointing rewrites. */
    internal fun encodeInterface(result: TypedModuleResult, ops: InherentImplOps? = null): ByteArray? =
        // Its identities in its table: re-pointing rewrites the table (Interfaces.replace).
        // Its file by name (SourcePaths), as everything kept: a reader takes the file it read ([read]).
        CachedModule.of(result, ops)?.let { write(CachedModule.serializer(), it.copy(parsedModule = null, filePath = it.filePath?.let(ModuleResolver::sourceName)), rawHashes = true) }

    /** [decls] with every identity in [map] replaced, as [Interfaces.replace] does the interface they are part of. */
    internal fun repointed(decls: List<com.mezze.language.parsedast.ParsedDecl>, map: Map<String, String>): List<com.mezze.language.parsedast.ParsedDecl> {
        if (decls.isEmpty() || map.isEmpty()) return decls
        val ser = kotlinx.serialization.builtins.ListSerializer(com.mezze.language.parsedast.ParsedDecl.serializer())
        return read(Interfaces.replace(write(ser, decls, rawHashes = true), map), ser) ?: error("re-pointed declarations are unreadable; delete .mez/store")
    }

    internal fun decodeInterface(bytes: ByteArray): CachedModule? = read(bytes, CachedModule.serializer())

    /**
     * Keep [result], checked from [module], for later runs — the one entry a check, `dev`, the editor
     * and a build all read and write: checking keeps the same typed module whoever asks, in the background: encoding a checked module was a tenth of
     * checking a project cold, and nothing in this run reads it back. [flush]
     * waits for what is pending.
     */
    fun save(module: LoadedModule, result: TypedModuleResult, text: String? = null, tree: ParsedModule? = null) {
        if (entryFor(module, open = false) == null) return
        val typed = result.typedModule ?: return
        kept.add(module.modulePath)
        // Decided here, on the thread that checked it: the run's policy when it was checked.
        val release = releaseBodies
        // Encoded without the store: on a first check it is still being created, and only the put needs it.
        val (_, key) = entryFor(module, open = false) ?: return
        val cacheStore = ModuleResolver.cacheStore ?: return
        val path = module.modulePath
        pending.add(writers.submit {
            // Its warnings are kept whatever else is: what `mez check` prints of a module it does not check again.
            val warned = rowsOf(result.warnings, result.filePath)
            // No interface, no entry: a module kept without one could be taken
            // by nothing but its identity, which is what checking it again costs.
            val cutoff = PhaseTiming.phase(module.modulePath, "save-cutoff") { result.cutoff?.value } ?: run {
                pending.add(com.mezze.language.typechecker.StorePuts.submit { cacheStore.value.also { it.putCheckedWarnings(path, key, warned) } })
                return@submit
            }
            val iface = PhaseTiming.phase(module.modulePath, "save-encode") { Interfaces.envelope(cutoff.cached, write(Kept.serializer(), Kept(cutoff.iface, cutoff.trace, result.identity, result.filePath?.let(ModuleResolver::sourceName), result.sourceHash, result.loweredFunctions.isNotEmpty(), result.effectAndAbilityHeaders, warned.size), rawHashes = true)) }
            // Its identities (Hash or text) in its table, a third of their text.
            val body = PhaseTiming.phase(module.modulePath, "save-encode") { write(Body.serializer(), Body(typed), rawHashes = true) }
            // A run that will not lower holds the typed body no longer than it takes to keep it: read
            // back, if asked, from its encoding while that waits to be put, and from the store once it is.
            if (release) {
                result.releaseBody({ readBackTyped(path) { body } })
                if (result.bodyReleased) bodiesReleased.incrementAndGet()
            }
            // Its declarations as rows (DeclFacts): checking is their one writer.
            val decls = PhaseTiming.phase(module.modulePath, "save-decls") { DeclFacts.of(path, typed, text, tree) }
            declRows.add(path to decls)
            pending.add(com.mezze.language.typechecker.StorePuts.submit {
                val store = cacheStore.value
                // The rows first: a module kept is one whose warnings are.
                PhaseTiming.phase(path, "save-put") {
                    store.putCheckedWarnings(path, key, warned)
                    // Every module's rows queued by now, in one write (a commit a module cost more than the rows).
                    PhaseTiming.phase(path, "save-decl-rows") { writeQueuedDeclRows(store) }
                    store.putCheckedModule(path, key, iface, body)
                }
                if (release && result.bodyReleased) result.releaseBody({ readBackTyped(path) { store.getCheckedBody(path, key) } })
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
                result.releaseBody({ readBackTyped(path) { store.getCheckedBody(path, key) } })
            }
            ModuleResolver.releaseKept(com.mezze.language.typechecker.World.DEFAULT, path)
        }
    }

    /**
     * What checking a module kept here warned of: the rows [save] put beside it under [key], read when
     * first asked for — or, for many modules, together ([load]).
     */
    class KeptWarnings internal constructor(val path: String, val key: String, private val filePath: String?, private val count: Int) {
        @Volatile private var loaded: List<TypeChecker.TypeCheckWarning>? = null

        val value: List<TypeChecker.TypeCheckWarning>
            get() = loaded ?: run {
                load(listOf(this))
                loaded!!
            }

        val isLoaded: Boolean get() = loaded != null

        internal fun take(found: com.mezze.language.store.CheckedWarnings?) {
            // Rows under another key are another check's, of other text.
            val rows = found?.takeIf { it.key == key }?.rows.orEmpty()
            if (rows.size != count) com.mezze.language.typechecker.InternalFailure.report(
                "reading the warnings kept for $path", IllegalStateException("$count kept, ${rows.size} found; delete .mez/store"))
            loaded = warningsOf(rows, filePath)
        }

        companion object {
            /** Read every one of [kept] not yet read, in one query. */
            fun load(kept: Collection<KeptWarnings>) {
                // A module that warned of nothing has no rows to read.
                for (k in kept) if (k.count == 0 && !k.isLoaded) k.loaded = emptyList()
                val wanted = kept.filter { !it.isLoaded }
                if (wanted.isEmpty()) return
                val store = ModuleResolver.cacheStore?.value
                val found = store?.getCheckedWarnings(wanted.mapTo(HashSet()) { it.path }).orEmpty()
                for (k in wanted) k.take(found[k.path])
            }
        }
    }

    /**
     * Whether checking writes [modulePath]'s declaration rows ([DeclFacts]): every project module of a
     * run that keeps checked modules. Indexing ([com.mezze.language.store.MezzeStore.replaceCheckedDecls]
     * from a build's populate) writes them only where this is false: one writer.
     */
    fun writesDeclRows(modulePath: String): Boolean =
        ModuleResolver.cacheStore != null && !ModulePathConventions.isStdlib(modulePath)

    /**
     * [modulePath]'s declaration rows re-pointed as its result was, for a module taken by its interface:
     * its rows name the identities stamping gives it now ([identities], by symbol; [moved]: old hex -> new).
     */
    fun repointDecls(modulePath: String, identities: Map<String, Hash>?, moved: Map<String, String>) {
        if (!writesDeclRows(modulePath)) return
        val cacheStore = ModuleResolver.cacheStore ?: return
        // Read on the putter's thread: a record's table is decoded when first asked.
        pending.add(com.mezze.language.typechecker.StorePuts.submit {
            val store = cacheStore.value
            PhaseTiming.phase(modulePath, "repoint-decls") { store.repointCheckedDecls(modulePath, identities.orEmpty(), moved) }
            store
        })
    }

    /** Declaration rows waiting for the putter: [save] queues them, and whichever put comes first writes all there are. */
    private val declRows = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, List<com.mezze.language.store.CheckedDecl>>>()

    private fun writeQueuedDeclRows(store: MezzeStore) {
        val batch = LinkedHashMap<String, List<com.mezze.language.store.CheckedDecl>>()
        while (true) { val (p, d) = declRows.poll() ?: break; batch[p] = d }
        store.replaceCheckedDecls(batch)
    }

    /** The key a module of source [sourceHash] is kept under: what its warnings' rows are put under too. */
    fun keyFor(sourceHash: Hash?): String? = sourceHash?.let { "$KEY_FORMAT:${it.hex}" }

    private val CODES = com.mezze.language.parsedast.diagnostics.WarningCode.entries.associateBy { it.name }

    /** [warnings] as rows; a location in [filePath] has no file of its own, and none at all is line 0. */
    fun rowsOf(warnings: List<TypeChecker.TypeCheckWarning>, filePath: String?): List<com.mezze.language.store.WarningRow> =
        warnings.map { w ->
            val loc = w.loc
            val extra = WarningExtras.encode(w.hints, w.fixHints)
            if (loc == null) com.mezze.language.store.WarningRow(w.code?.name, null, 0, 0, 0, 0, w.message, extra)
            else com.mezze.language.store.WarningRow(w.code?.name, loc.file.takeIf { it != filePath }, loc.startLine, loc.startCol, loc.endLine, loc.endCol, w.message, extra)
        }

    /** [rows] as the warnings they were made from ([rowsOf]). */
    fun warningsOf(rows: List<com.mezze.language.store.WarningRow>, filePath: String?): List<TypeChecker.TypeCheckWarning> =
        rows.map { r ->
            val code = r.code?.let(CODES::get)
            val loc = if (r.startLine == 0) null
                else com.mezze.language.parsedast.Loc(r.file ?: filePath.orEmpty(), r.startLine, r.startCol, r.endLine, r.endCol)
            val (hints, fixHints) = WarningExtras.decode(r.extra)
            TypeChecker.TypeCheckWarning(r.message, loc, code, hints, fixHints)
        }

    /** A released typed body read back, from [bytes] — its kept encoding; its parsed module only when asked for. */
    private fun readBackTyped(path: String, bytes: () -> ByteArray?): Pair<TypedModule?, ParsedModule?> {
        bodiesReloaded.incrementAndGet()
        val body = PhaseTiming.phase(path, "cache-body") { bytes()?.let { read(it, Body.serializer()) } }
            ?: error("the checked body of $path is missing or unreadable; delete .mez/store")
        return body.typed to null
    }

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
        // A store another compiler wrote is wiped when this one opens it, and an entry's key names its
        // format: what this build wrote, it reads. The module is checked instead, and the fault said.
        com.mezze.language.typechecker.InternalFailure.report("decoding a kept ${serializer.descriptor.serialName.substringAfterLast('.')}", e)
        null
    }

    private fun <T> write(serializer: KSerializer<T>, value: T, rawHashes: Boolean = false): ByteArray =
        TypeSharing.write { CompactBinary.encode(serializer, value, rawHashes) }

    /** Where [module] is kept, and under what key; with [open] false, only whether it would be. */
    private fun entryFor(module: LoadedModule, open: Boolean = true): Pair<MezzeStore?, String>? {
        if (ModulePathConventions.isStdlib(module.modulePath)) return null
        module.identity ?: return null
        val source = module.sourceHash ?: return null
        val cacheStore = ModuleResolver.cacheStore ?: return null
        return (if (open) cacheStore.value else null) to "$KEY_FORMAT:${source.hex}"
    }

    /** Bump when what an entry holds changes: one kept under another is never read. */
    private const val KEY_FORMAT = "v13"
}
