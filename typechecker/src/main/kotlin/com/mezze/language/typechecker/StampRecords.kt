package com.mezze.language.typechecker

import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.identity
import com.mezze.language.typedast.Hash
import com.mezze.language.store.StoreSerialization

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

    /** The record kept for [modulePath], when this compiler wrote it; null for none, or a record that cannot be read. */
    fun load(modulePath: String): StampRecord? = PhaseTiming.phase(modulePath, "record-read") {
        val store = ModuleResolver.cacheStore?.value
        val bytes = store?.getStampRecord(modulePath)
        if (bytes == null) null else StampRecord.decode(bytes, ModuleResolver.compilerTag)
    }

    /** The stamped tree kept under [key]. A record that was valid with no tree behind it is a broken store. */
    fun loadTree(modulePath: String, key: String): ParsedModule = PhaseTiming.phase(modulePath, "tree-read") {
        loadTreeNow(modulePath, key)
    }

    private fun loadTreeNow(modulePath: String, key: String): ParsedModule {
        val store = ModuleResolver.cacheStore?.value
        val bytes = store?.getStampedTree(modulePath, key)
            ?: error("the stamped tree of $modulePath is missing; delete .mez/store")
        return try {
            StoreSerialization.deserializeParsedModule(bytes)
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
            StoreSerialization.deserializeParsedModule(bytes).decls.filterIsInstance<ParsedImplAbilityDecl>().associateBy { it.identity }
        } catch (e: Exception) {
            error("the stamped impls of $modulePath are unreadable (${e.message}); delete .mez/store")
        }
    }

    fun save(modulePath: String, record: StampRecord, tree: ParsedModule) {
        val store = ModuleResolver.cacheStore ?: return
        pending.add(writers.submit {
            val bytes = record.bytes()
            val impls = ParsedModule(tree.path, tree.decls.filterIsInstance<ParsedImplAbilityDecl>())
            val (treeBytes, implBytes) = PhaseTiming.phase(modulePath, "record-encode") {
                StoreSerialization.serializeParsedModule(tree) to StoreSerialization.serializeParsedModule(impls)
            }
            PhaseTiming.phase(modulePath, "record-put") { store.value.putStampedModule(modulePath, record.treeKey, bytes, treeBytes, implBytes) }
        })
    }

    /** Wait until every [save] so far is kept; a failed one is rethrown. */
    fun flush() {
        while (true) (pending.poll() ?: return).get()
    }
}
