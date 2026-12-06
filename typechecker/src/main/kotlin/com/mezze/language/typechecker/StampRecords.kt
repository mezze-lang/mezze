package com.mezze.language.typechecker

import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.identity
import com.mezze.language.typedast.Hash
import com.mezze.language.store.MezzeStore
import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.TypeSharing

/**
 * Where [StampRecord]s and their trees are kept: the project store
 * ([ModuleResolver.cacheStore]), written in the background — nothing in the run
 * that stamped a module reads its record back.
 */
internal object StampRecords {
    private val pending = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()

    /** Daemon threads, as [com.mezze.language.typechecker.module.CheckedModuleCache]'s writers are. */
    private val writers by lazy {
        MezzeExecutors.newPool("stamp-record-writer", maxOf(1, Runtime.getRuntime().availableProcessors() / 2), 0L)
    }

    /**
     * Every record the store held at the start of a check, read in ONE query: the
     * store is read once per check ([ModuleResolver.checkEpoch]), not once per
     * module — a check that restores a project's modules asks for all of them.
     * What this process saves meanwhile ([save]) replaces the row here.
     */
    private class Batch(val store: Lazy<MezzeStore>, val epoch: Long, rows: Map<String, ByteArray>?) {
        /** Every row the store held; null while they are read one at a time ([readOneByOne]) and not all have been asked for. */
        @Volatile var rows: Map<String, ByteArray>? = rows
        val decoded = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<StampRecord>>()
    }

    @Volatile
    private var batch: Batch? = null

    /** The check ([ModuleResolver.checkEpoch]) whose records are read one at a time; 0 for none. */
    @Volatile
    private var oneByOne: Long = 0

    /**
     * Read the records of the check [epoch] one at a time, each when first asked
     * for: a check that expects to ask for few of them ([com.mezze.language.typechecker.module.EditCheck]).
     * Asking for all of them ([paths]) reads the rest in the one query, as always.
     */
    fun readOneByOne(epoch: Long) { oneByOne = epoch }

    /** The records are read in one query again, when next all of them are wanted. */
    fun readTogether() { oneByOne = 0 }

    /** Whether this check's records are, for now, read one at a time. */
    val readingOneByOne: Boolean
        get() {
            val epoch = oneByOne
            if (epoch == 0L || epoch != ModuleResolver.checkEpoch(World.DEFAULT)) return false
            return batch.let { it == null || it.epoch != epoch || it.rows == null }
        }

    /** Every row of [b], read now if they were being read one at a time. */
    private fun all(b: Batch): Map<String, ByteArray> = b.rows ?: synchronized(b) {
        b.rows ?: PhaseTiming.phase("<records>", "record-read") { b.store.value.getStampRecords() }
            .also { ResolverStats.recordBatches.incrementAndGet(); b.rows = it }
    }

    private fun batchNow(): Batch? {
        val store = ModuleResolver.cacheStore ?: return null
        val epoch = ModuleResolver.checkEpoch(World.DEFAULT)
        batch?.takeIf { it.store === store && it.epoch == epoch }?.let { return it }
        synchronized(this) {
            batch?.takeIf { it.store === store && it.epoch == epoch }?.let { return it }
            if (oneByOne == epoch && !ModuleResolver.cacheStoreIsNew) return Batch(store, epoch, null).also { batch = it }
            // A store this run creates has no record from before it, and the first batch is read before the first is kept.
            val rows = if (ModuleResolver.cacheStoreIsNew && batch == null) emptyMap()
                else PhaseTiming.phase("<records>", "record-read") { store.value.getStampRecords() }
            ResolverStats.recordBatches.incrementAndGet()
            return Batch(store, epoch, rows).also { batch = it }
        }
    }

    /** The record kept for [modulePath], when this compiler wrote it; null for none, or a record that cannot be read. */
    fun load(modulePath: String): StampRecord? {
        val b = batchNow() ?: return null
        return b.decoded.getOrPut(modulePath) {
            val rows = b.rows
            val bytes = if (rows != null) rows[modulePath] else b.store.value.getStampRecord(modulePath)
            java.util.Optional.ofNullable(bytes?.let { StampRecord.decode(it, ModuleResolver.compilerTag, modulePath) })
        }.orElse(null)
    }

    /** The paths of the modules the store holds a record for. */
    fun paths(): Set<String> = batchNow()?.let { all(it).keys }.orEmpty()

    /** Whether the store holds any record — taken to, without asking it, while they are read one at a time. */
    fun any(): Boolean = batchNow()?.let { it.rows?.isNotEmpty() ?: true } ?: false

    /** The stamped tree kept under [key]. A record that was valid with no tree behind it is a broken store. */
    fun loadTree(modulePath: String, key: String): ParsedModule = PhaseTiming.phase(modulePath, "tree-read") {
        loadTreeNow(modulePath, key)
    }

    private fun loadTreeNow(modulePath: String, key: String): ParsedModule {
        val store = ModuleResolver.cacheStore?.value
        val bytes = store?.getStampedTree(modulePath, key)
            ?: error("the stamped tree of $modulePath is missing; delete .mez/store")
        return try {
            decodeTree(bytes)
        } catch (e: Exception) {
            error("the stamped tree of $modulePath is unreadable (${e.message}); delete .mez/store")
        }
    }

    /** The ability impls the module declares, kept under [key] — what a module importing it through others needs of it. */
    fun loadImpls(modulePath: String, key: String): Map<Hash, ParsedImplAbilityDecl> {
        val store = ModuleResolver.cacheStore?.value
        val bytes = store?.getStampedImpls(modulePath, key)
            ?: error("the stamped impls of $modulePath are missing; delete .mez/store")
        return try {
            decodeTree(bytes).decls.filterIsInstance<ParsedImplAbilityDecl>().associateBy { it.identity }
        } catch (e: Exception) {
            error("the stamped impls of $modulePath are unreadable (${e.message}); delete .mez/store")
        }
    }

    fun save(modulePath: String, record: StampRecord, tree: ParsedModule) {
        val store = ModuleResolver.cacheStore ?: return
        // What the store will hold: a later ask in this check gets the new record, as a read of the store would.
        batch?.decoded?.put(modulePath, java.util.Optional.of(record))
        pending.add(writers.submit {
            val bytes = record.bytes()
            val impls = ParsedModule(tree.path, tree.decls.filterIsInstance<ParsedImplAbilityDecl>())
            val (treeBytes, implBytes) = PhaseTiming.phase(modulePath, "record-encode") {
                encodeTree(tree) to encodeTree(impls)
            }
            pending.add(StorePuts.submit {
                // Apart from the put: on a first check the store is still being created while the first records are made.
                val opened = PhaseTiming.phase(modulePath, "record-wait") { store.value }
                PhaseTiming.phase(modulePath, "record-put") {
                    opened.putStampedModule(modulePath, record.treeKey, bytes, treeBytes, implBytes)
                    opened.putModuleClosure(modulePath, closureRow(record))
                }
                opened
            })
        })
    }

    /** What walking imports for impls needs of a module stamped as [record]: none for one stamped with others. */
    private fun closureRow(record: StampRecord): com.mezze.language.store.ModuleClosureRow? =
        if (record.groupSources.isNotEmpty()) null
        else com.mezze.language.store.ModuleClosureRow(
            record.compiler, record.filePath, record.sourceHash, record.treeKey, record.dependencies,
            record.implNames.entries.map { (k, n) -> k.hex to n },
        )

    /**
     * Every module's closure row, read in one query for the check [epoch] — the store as it was when first
     * asked, as [load]'s batch is.
     */
    fun closures(epoch: Long): Map<String, com.mezze.language.store.ModuleClosureRow> {
        closureBatch?.takeIf { it.first == epoch }?.let { return it.second }
        synchronized(this) {
            closureBatch?.takeIf { it.first == epoch }?.let { return it.second }
            val rows = ModuleResolver.cacheStore?.takeIf { !ModuleResolver.cacheStoreIsNew }?.value?.let { s ->
                PhaseTiming.phase("<records>", "closure-read") { s.getModuleClosures() }
            }.orEmpty()
            closureBatch = epoch to rows
            return rows
        }
    }

    @Volatile private var closureBatch: Pair<Long, Map<String, com.mezze.language.store.ModuleClosureRow>>? = null

    /** A stamped tree as kept ([com.mezze.language.ast.CompactBinary]); [StampRecord.FORMAT] covers it. */
    private fun encodeTree(tree: ParsedModule): ByteArray =
        TypeSharing.write { CompactBinary.encode(ParsedModule.serializer(), tree, rawHashes = true) }

    private fun decodeTree(bytes: ByteArray): ParsedModule =
        TypeSharing.read { CompactBinary.decode(ParsedModule.serializer(), bytes) }

    /** Wait until every [save] so far is kept; a failed one is rethrown. (A save's put is queued before the save is done.) */
    fun flush() {
        while (true) (pending.poll() ?: return).get()
    }
}

/**
 * The one thread that puts what is kept ([StampRecords], [com.mezze.language.typechecker.module.CheckedModuleCache])
 * into the store. The store takes one put at a time; encoding takes many cores. An encoder that waited
 * its turn to put held its module's trees meanwhile, and on a large project most of them waited — so the
 * encoders hand their bytes here and go on.
 */
internal object StorePuts {
    private val putter by lazy { MezzeExecutors.newPool("store-putter", 1, 0L) }
    private val queued = java.util.concurrent.atomic.AtomicInteger()

    /** Run [put] on the putter; it returns the store it wrote to, told when nothing more is queued ([MezzeStore.writesPaused]). */
    fun submit(put: () -> com.mezze.language.store.MezzeStore): java.util.concurrent.Future<*> {
        queued.incrementAndGet()
        return putter.submit {
            val store = try { put() } finally { queued.decrementAndGet() }
            if (queued.get() == 0) store.writesPaused()
        }
    }
}
