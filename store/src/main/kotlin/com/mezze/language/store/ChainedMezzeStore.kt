package com.mezze.language.store

import com.mezze.language.typedast.Hash

/**
 * Read-through chain of [MezzeStore]s. Tries each store in order on every
 * read; returns the first hit. Writes always go to the first (primary)
 * store — the rest are read-only.
 *
 * Designed as the seam for hash-based remote fetching:
 *
 * ```
 * val store = ChainedMezzeStore(
 *     primary = SQLiteMezzeStore.readOnly(localBlobs),
 *     fallbacks = listOf(RemoteHttpMezzeStore(registry)),
 * )
 * ```
 *
 * Standalone JAR cold-start: just `[local]`. Future remote mode:
 * `[local, remote]` — a hash miss in `local` transparently fetches
 * from `remote` and caches into `local` on the next write cycle. The
 * typechecker / runtime calling `store.getIR(hash)` doesn't care which
 * tier answered.
 *
 */
class ChainedMezzeStore(
    val primary: MezzeStore,
    val fallbacks: List<MezzeStore> = emptyList(),
) : MezzeStore {

    override val projectRoot: java.nio.file.Path? get() = primary.projectRoot

    private val all: List<MezzeStore> = buildList {
        add(primary)
        addAll(fallbacks)
    }

    // ── Blobs ─────────────────────────────────────────────────────────────

    override fun putBlob(hash: Hash, kind: BlobKind, visibility: Visibility, typed: ByteArray?, ir: ByteArray?) {
        primary.putBlob(hash, kind, visibility, typed, ir)
    }

    override fun putBlobs(rows: List<BlobRow>) = primary.putBlobs(rows)
    override fun putIRs(irs: Map<Hash, ByteArray>) = primary.putIRs(irs)

    override fun getBlob(hash: Hash): BlobRow? = firstNonNull { it.getBlob(hash) }
    override fun getIR(hash: Hash): ByteArray? = firstNonNull { it.getIR(hash) }
    override fun blobExists(hash: Hash): Boolean = all.any { it.blobExists(hash) }
    override fun ownsBlob(hash: Hash): Boolean = primary.ownsBlob(hash)
    override fun blobsExist(hashes: Collection<Hash>): Set<Hash> {
        val acc = mutableSetOf<Hash>()
        for (s in all) acc.addAll(s.blobsExist(hashes - acc))
        return acc
    }

    override fun getAllBlobHashes(): List<Hash> {
        val seen = LinkedHashSet<Hash>()
        for (s in all) seen.addAll(s.getAllBlobHashes())
        return seen.toList()
    }

    // ── Names ─────────────────────────────────────────────────────────────

    override fun registerName(module: String, name: String, hash: Hash) {
        primary.registerName(module, name, hash)
    }

    override fun resolveName(module: String, name: String): Hash? =
        firstNonNull { it.resolveName(module, name) }

    override fun getNamesForHash(hash: Hash): List<NameRow> =
        all.flatMap { it.getNamesForHash(hash) }.distinct()

    override fun getModuleExports(module: String): List<NameRow> =
        all.flatMap { it.getModuleExports(module) }.distinct()

    override fun searchExportsByName(query: String): List<NameRow> =
        all.flatMap { it.searchExportsByName(query) }.distinct()

    // ── Modules ───────────────────────────────────────────────────────────

    override fun putModule(path: String, filePath: String?, sourceHash: String) {
        primary.putModule(path, filePath, sourceHash)
    }

    override fun getModule(path: String): ModuleRow? = firstNonNull { it.getModule(path) }
    override fun getModuleTier(path: String): StoreTier? = firstNonNull { it.getModuleTier(path) }
    override fun putModuleDoc(path: String, doc: String?) = primary.putModuleDoc(path, doc)
    override fun getModuleDoc(path: String): String? = firstNonNull { it.getModuleDoc(path) }

    override fun isFileStale(filePath: String, currentSourceHash: String): Boolean =
        primary.isFileStale(filePath, currentSourceHash)

    override fun getAllModules(): List<ModuleRow> =
        all.flatMap { it.getAllModules() }.distinctBy { it.path }

    // ── Edges ─────────────────────────────────────────────────────────────

    override fun addEdge(fromHash: Hash, toHash: Hash, kind: EdgeKind) {
        primary.addEdge(fromHash, toHash, kind)
    }

    override fun addEdges(edges: Collection<EdgeRow>) = primary.addEdges(edges)

    override fun getEdgesFrom(hash: Hash): List<EdgeRow> =
        all.flatMap { it.getEdgesFrom(hash) }.distinct()

    // Reachability spans the chain: a project function calling into the stdlib is
    // one edge, and stopping at the tier boundary would report a closure that is
    // simply wrong. Shallowest depth wins when tiers disagree.
    override fun transitiveEdgesFrom(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        all.flatMap { it.transitiveEdgesFrom(hash, kinds, maxDepth) }
            .groupBy { it.hash }.map { (h, rows) -> ReachableRow(h, rows.minOf { it.depth }) }
            .sortedBy { it.depth }

    override fun transitiveEdgesTo(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        all.flatMap { it.transitiveEdgesTo(hash, kinds, maxDepth) }
            .groupBy { it.hash }.map { (h, rows) -> ReachableRow(h, rows.minOf { it.depth }) }
            .sortedBy { it.depth }

    override fun findUnreferencedDecls(modulePath: String?): List<DeclRow> =
        all.flatMap { it.findUnreferencedDecls(modulePath) }.distinct()

    override fun getAllEdges(kinds: Set<EdgeKind>): List<EdgeRow> =
        all.flatMap { it.getAllEdges(kinds) }.distinct()

    override fun getEdgesTo(hash: Hash): List<EdgeRow> =
        all.flatMap { it.getEdgesTo(hash) }.distinct()

    override fun getTransitiveClosure(entryHash: Hash): Set<Hash> {
        // Walk edges across all tiers — a remote tier may know edges that
        // local doesn't yet.
        val visited = mutableSetOf<Hash>()
        val queue = ArrayDeque<Hash>()
        queue.add(entryHash)
        while (queue.isNotEmpty()) {
            val h = queue.removeFirst()
            if (!visited.add(h)) continue
            for (s in all) {
                for (e in s.getEdgesFrom(h)) {
                    if (e.toHash !in visited) queue.add(e.toHash)
                }
            }
        }
        return visited
    }

    // ── Ability impls / Performers ────────────────────────────────────────

    override fun putAbilityImpl(hash: Hash, abilityHash: Hash, targetTypeHashes: List<Hash>, module: String?) {
        primary.putAbilityImpl(hash, abilityHash, targetTypeHashes, module)
    }

    override fun getAbilityImpls(abilityHash: Hash): List<AbilityImplRow> =
        all.flatMap { it.getAbilityImpls(abilityHash) }.distinct()

    override fun getImplTargets(implHash: Hash): List<Hash> =
        all.asSequence().map { it.getImplTargets(implHash) }.firstOrNull { it.isNotEmpty() }.orEmpty()

    override fun findAbilityImplsByName(abilityName: String): List<AbilityImplRow> =
        all.flatMap { it.findAbilityImplsByName(abilityName) }.distinct()

    override fun getAbilityImplForType(abilityHash: Hash, targetTypeHash: Hash): Hash? =
        firstNonNull { it.getAbilityImplForType(abilityHash, targetTypeHash) }

    override fun getAllAbilityImpls(): List<AbilityImplRow> =
        all.flatMap { it.getAllAbilityImpls() }.distinct()

    override fun findImplsForType(targetTypeHash: Hash): List<AbilityImplRow> =
        all.flatMap { it.findImplsForType(targetTypeHash) }.distinct()

    override fun putEffectPerformer(hash: Hash, effectHash: Hash, performerName: String, module: String?) {
        primary.putEffectPerformer(hash, effectHash, performerName, module)
    }

    override fun findEffectPerformersByName(effectName: String): List<EffectPerformerRow> =
        all.flatMap { it.findEffectPerformersByName(effectName) }.distinct()

    override fun getEffectPerformers(effectHash: Hash): List<EffectPerformerRow> =
        all.flatMap { it.getEffectPerformers(effectHash) }.distinct()

    // ── Usages (LSP) ──────────────────────────────────────────────────────

    override fun putUsage(
        targetHash: Hash, filePath: String, startLine: Int, startCol: Int, endLine: Int, endCol: Int,
        fromHash: Hash, isCall: Boolean,
    ) {
        primary.putUsage(targetHash, filePath, startLine, startCol, endLine, endCol, fromHash, isCall)
    }

    override fun getUsages(targetHash: Hash): List<UsageRow> =
        all.flatMap { it.getUsages(targetHash) }.distinct()

    override fun getUsagesFrom(fromHash: Hash): List<UsageRow> =
        all.flatMap { it.getUsagesFrom(fromHash) }.distinct()

    override fun clearUsagesForFile(filePath: String) {
        primary.clearUsagesForFile(filePath)
    }

    // ── Metadata ──────────────────────────────────────────────────────────

    override fun getMetadata(key: String): String? = firstNonNull { it.getMetadata(key) }

    override fun setMetadata(key: String, value: String) {
        primary.setMetadata(key, value)
    }

    override fun getMetadataByPrefix(prefix: String): Map<String, String> {
        val merged = mutableMapOf<String, String>()
        // Reverse so primary wins on key collision.
        for (s in all.reversed()) merged.putAll(s.getMetadataByPrefix(prefix))
        return merged
    }

    // ── Apps (write to primary only) ──────────────────────────────────────

    override fun putApp(name: String, entryHash: Hash, entryName: String?, entryModule: String, sourceFile: String?) {
        primary.putApp(name, entryHash, entryName, entryModule, sourceFile)
    }
    override fun getApp(name: String): AppRow? = firstNonNull { it.getApp(name) }
    override fun setAppFunctionHashes(name: String, hashes: List<Hash>) {
        primary.setAppFunctionHashes(name, hashes)
    }
    override fun getAppFunctionHashes(name: String): List<Hash> {
        for (s in all) {
            val r = s.getAppFunctionHashes(name)
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }
    override fun setAppPerformerRecords(name: String, records: List<Array<String>>) {
        primary.setAppPerformerRecords(name, records)
    }
    override fun getAppPerformerRecords(name: String): List<Array<String>> {
        for (s in all) {
            val r = s.getAppPerformerRecords(name)
            if (r.isNotEmpty()) return r
        }
        return emptyList()
    }

    // ── Imports / Decls / Parsed+Typed modules / Mono specs ───────────────
    //
    // For now these write to the primary and read from the chain. They're
    // tooling-level indexes (LSP, debugger), not execution hot paths — so
    // simple semantics are fine.

    override fun putImport(
        modulePath: String, localName: String, targetModule: String, targetName: String,
        targetHash: Hash?, startLine: Int, startCol: Int, endLine: Int, endCol: Int
    ) = primary.putImport(modulePath, localName, targetModule, targetName, targetHash, startLine, startCol, endLine, endCol)
    override fun clearImportsForModule(modulePath: String) = primary.clearImportsForModule(modulePath)
    override fun getImportsForModule(modulePath: String): List<ImportRow> =
        all.flatMap { it.getImportsForModule(modulePath) }.distinct()
    override fun getImportersOf(targetModule: String, targetName: String): List<ImportRow> =
        all.flatMap { it.getImportersOf(targetModule, targetName) }.distinct()

    override fun putDecl(
        modulePath: String, declName: String, declKind: DeclKind, sourceHash: String,
        hash: Hash, startLine: Int, startCol: Int, endLine: Int, endCol: Int, doc: String?, metadata: String?
    ) = primary.putDecl(modulePath, declName, declKind, sourceHash, hash, startLine, startCol, endLine, endCol,
        doc, metadata)
    override fun clearDeclsForModule(modulePath: String) = primary.clearDeclsForModule(modulePath)
    override fun replaceCheckedDecls(modulePath: String, decls: List<CheckedDecl>) = primary.replaceCheckedDecls(modulePath, decls)
    override fun replaceCheckedDecls(modules: Map<String, List<CheckedDecl>>) = primary.replaceCheckedDecls(modules)
    override fun repointCheckedDecls(modulePath: String, identities: Map<String, Hash>, moved: Map<String, String>) =
        primary.repointCheckedDecls(modulePath, identities, moved)
    override fun getDeclTypeBin(hash: Hash): ByteArray? = all.firstNotNullOfOrNull { it.getDeclTypeBin(hash) }
    override fun findDeclsNamed(name: String): List<DeclRow> = all.flatMap { it.findDeclsNamed(name) }.distinct()
    override fun clearNamesForModule(modulePath: String) = primary.clearNamesForModule(modulePath)
    override fun putOccurrences(modulePath: String, rows: List<OccurrenceRow>) = primary.putOccurrences(modulePath, rows)
    override fun putExpansion(macro: Hash, inputHash: String, output: ByteArray) = primary.putExpansion(macro, inputHash, output)
    override fun getExpansion(macro: Hash, inputHash: String): ByteArray? =
        all.firstNotNullOfOrNull { it.getExpansion(macro, inputHash) }
    override fun putCheckedModule(modulePath: String, key: String, interfaceBytes: ByteArray, body: ByteArray) =
        primary.putCheckedModule(modulePath, key, interfaceBytes, body)
    override fun getCheckedInterface(modulePath: String, key: String): ByteArray? =
        all.firstNotNullOfOrNull { it.getCheckedInterface(modulePath, key) }
    override fun getCheckedBody(modulePath: String, key: String): ByteArray? =
        all.firstNotNullOfOrNull { it.getCheckedBody(modulePath, key) }
    override fun putLoweredUnit(unit: Hash, key: Hash, ir: ByteArray) = primary.putLoweredUnit(unit, key, ir)
    override fun getLoweredUnits(wanted: Map<Hash, Hash>): Map<Hash, ByteArray> = primary.getLoweredUnits(wanted)
    override fun getLoweredUnit(unit: Hash, key: Hash): ByteArray? = primary.getLoweredUnit(unit, key)
    override fun putLoweredUnitBody(unit: Hash, key: Hash, body: ByteArray) = primary.putLoweredUnitBody(unit, key, body)
    override fun getLoweredUnitBody(unit: Hash, key: Hash): ByteArray? = primary.getLoweredUnitBody(unit, key)
    override fun putLoweredUnitElements(unit: Hash, key: Hash, digests: List<ByteArray>, elements: List<ByteArray>) = primary.putLoweredUnitElements(unit, key, digests, elements)
    override fun putLoweredUnitElementsAll(units: List<UnitElements>) = primary.putLoweredUnitElementsAll(units)
    override fun getLoweredUnitElements(unit: Hash, key: Hash, digests: List<ByteArray>): ByteArray? = primary.getLoweredUnitElements(unit, key, digests)
    override fun putModuleClosure(modulePath: String, row: ModuleClosureRow?) = primary.putModuleClosure(modulePath, row)
    override fun getModuleClosures(): Map<String, ModuleClosureRow> = primary.getModuleClosures()
    override fun putCheckedWarnings(modulePath: String, key: String, rows: List<WarningRow>) =
        primary.putCheckedWarnings(modulePath, key, rows)
    override fun getCheckedWarnings(modulePaths: Collection<String>): Map<String, CheckedWarnings> =
        primary.getCheckedWarnings(modulePaths)
    override fun getCheckedWarningBlobs(modulePaths: Collection<String>): Map<String, WarningsBlob> =
        primary.getCheckedWarningBlobs(modulePaths)
    override fun putStampedModule(modulePath: String, key: String, record: ByteArray, tree: ByteArray, impls: ByteArray) =
        primary.putStampedModule(modulePath, key, record, tree, impls)
    override fun writesPaused() = primary.writesPaused()
    override fun getStampedImpls(modulePath: String, key: String): ByteArray? =
        primary.getStampedImpls(modulePath, key)
    override fun getStampRecord(modulePath: String): ByteArray? =
        primary.getStampRecord(modulePath)
    override fun getStampRecords(): Map<String, ByteArray> =
        primary.getStampRecords()
    override fun getStampedTree(modulePath: String, key: String): ByteArray? =
        primary.getStampedTree(modulePath, key)
    override fun findOccurrences(kind: String, symbol: String?): List<OccurrenceRow> =
        all.flatMap { it.findOccurrences(kind, symbol) }.distinct()
    override fun replaceBlobOwnership(owner: String, hashes: Set<Hash>, before: Set<Hash>?) =
        primary.replaceBlobOwnership(owner, hashes, before)
    override fun readFinalClosure(entry: String, withBytes: Boolean, each: (FinalElement) -> Unit): Boolean = primary.readFinalClosure(entry, withBytes, each)
    override fun updateFinalClosure(entry: String, put: List<FinalElement>, removed: Collection<Hash>) = primary.updateFinalClosure(entry, put, removed)
    override fun readIrElements(digests: List<ByteArray>, each: (ByteArray) -> Unit): Boolean = primary.readIrElements(digests, each)
    override fun readFinalIndex(entry: String, each: (Hash, ByteArray) -> Unit): Boolean = primary.readFinalIndex(entry, each)
    override fun updateFinalIndex(entry: String, put: List<Pair<Hash, ByteArray>>, removed: Collection<Hash>, replace: Boolean) =
        primary.updateFinalIndex(entry, put, removed, replace)
    override fun putFunctionStubs(hashes: Collection<Hash>) = primary.putFunctionStubs(hashes)
    override fun updateAppFunctionHashes(name: String, was: Set<Hash>, now: Collection<Hash>) = primary.updateAppFunctionHashes(name, was, now)
    override fun getDeclsForModule(modulePath: String): List<DeclRow> =
        all.flatMap { it.getDeclsForModule(modulePath) }.distinct()
    override fun searchDeclsByName(query: String): List<DeclRow> =
        all.flatMap { it.searchDeclsByName(query) }.distinct()
    override fun getDeclsByKind(kind: DeclKind): List<DeclRow> =
        all.flatMap { it.getDeclsByKind(kind) }.distinct()
    override fun findDeclByHash(hash: Hash): DeclRow? = firstNonNull { it.findDeclByHash(hash) }
    override fun findDeclsByMetadata(key: String, value: String?): List<DeclRow> =
        all.flatMap { it.findDeclsByMetadata(key, value) }.distinct()
    override fun findDeclsByEffect(effectName: String): List<DeclRow> =
        all.flatMap { it.findDeclsByEffect(effectName) }.distinct()
    override fun findDeclsByText(text: String): List<DeclRow> =
        all.flatMap { it.findDeclsByText(text) }.distinct()
    override fun getResidualEffectsFor(hashes: Collection<Hash>): Map<Hash, Set<String>> =
        // Merged across tiers, unioning rather than first-wins: the same hash resolving
        // in two tiers is the same declaration, and dropping one tier's row would
        // under-report effects — the direction that makes a program look safe.
        all.flatMap { it.getResidualEffectsFor(hashes).entries }
            .groupBy { it.key }
            .mapValues { (_, entries) -> entries.flatMap { it.value }.toSet() }

    override fun findDeclsByConstraint(abilityName: String): List<DeclRow> =
        all.flatMap { it.findDeclsByConstraint(abilityName) }.distinct()
    override fun findDeclsPerforming(effectHash: Hash): List<DeclRow> =
        all.flatMap { it.findDeclsPerforming(effectHash) }.distinct()
    override fun findDeclsRequiring(abilityHash: Hash): List<DeclRow> =
        all.flatMap { it.findDeclsRequiring(abilityHash) }.distinct()
    override fun findDeclsMentioningType(typeHash: Hash): List<DeclRow> =
        all.flatMap { it.findDeclsMentioningType(typeHash) }.distinct()

    // Writes go to the primary; reads span the chain, so a signature indexed in
    // the stdlib tier is visible to a query made from a project store.
    override fun putSignature(rows: SignatureRows) = primary.putSignature(rows)
    override fun getSignature(ownerHash: Hash): SignatureRows =
        all.asSequence().map { it.getSignature(ownerHash) }.firstOrNull { !it.isEmpty }
            ?: SignatureRows.EMPTY
    override fun putDefinition(rows: SignatureRows) = primary.putDefinition(rows)
    override fun getDefinition(declHash: Hash): SignatureRows =
        all.asSequence().map { it.getDefinition(declHash) }.firstOrNull { !it.isEmpty }
            ?: SignatureRows.EMPTY

    override fun findDefinitionOwnersByOp(opName: String): List<Hash> =
        all.flatMap { it.findDefinitionOwnersByOp(opName) }.distinct()

    override fun putParsedModule(modulePath: String, sourceHash: String, parsedBlob: ByteArray) =
        primary.putParsedModule(modulePath, sourceHash, parsedBlob)
    override fun getParsedModule(modulePath: String, sourceHash: String): ByteArray? =
        firstNonNull { it.getParsedModule(modulePath, sourceHash) }
    override fun clearParsedModulesForPath(modulePath: String) =
        primary.clearParsedModulesForPath(modulePath)

    override fun putTypedModule(modulePath: String, sourceHash: String, typedBlob: ByteArray) =
        primary.putTypedModule(modulePath, sourceHash, typedBlob)
    override fun getTypedModule(modulePath: String, sourceHash: String): ByteArray? =
        firstNonNull { it.getTypedModule(modulePath, sourceHash) }
    override fun clearTypedModulesForPath(modulePath: String) =
        primary.clearTypedModulesForPath(modulePath)

    override fun putMonoSpecialization(specializedHash: Hash, genericHash: Hash, typeArgsCbor: ByteArray) =
        primary.putMonoSpecialization(specializedHash, genericHash, typeArgsCbor)
    override fun getMonoSpecialization(specializedHash: Hash): MonoSpecializationRow? =
        firstNonNull { it.getMonoSpecialization(specializedHash) }
    override fun putCodeHash(hash: Hash, code: Hash) = primary.putCodeHash(hash, code)
    override fun putCodeHashes(codes: Map<Hash, Hash>) = primary.putCodeHashes(codes)
    override fun getCodeHash(hash: Hash): Hash? = firstNonNull { it.getCodeHash(hash) }
    override fun getHashesForCode(code: Hash): List<Hash> = all.flatMap { it.getHashesForCode(code) }.distinct()

    override fun getMonoSpecializationsForGeneric(genericHash: Hash): List<MonoSpecializationRow> =
        all.flatMap { it.getMonoSpecializationsForGeneric(genericHash) }.distinct()

    // ── Lifecycle ─────────────────────────────────────────────────────────

    override fun <T> transaction(block: () -> T): T = primary.transaction(block)

    /** Wipe primary only — fallbacks are typically read-only mirrors. */
    override fun wipeTypecheckCaches() = primary.wipeTypecheckCaches()

    override fun close() {
        var firstError: Exception? = null
        for (s in all) {
            try { s.close() } catch (e: Exception) { if (firstError == null) firstError = e }
        }
        firstError?.let { throw it }
    }

    private inline fun <T : Any> firstNonNull(get: (MezzeStore) -> T?): T? {
        for (s in all) {
            val v = get(s)
            if (v != null) return v
        }
        return null
    }
}
