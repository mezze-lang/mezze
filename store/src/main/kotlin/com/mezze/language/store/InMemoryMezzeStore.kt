package com.mezze.language.store

import com.mezze.language.typedast.Hash

/**
 * HashMap-based MezzeStore implementation.
 *
 * Used for:
 * - Unit tests (fast, no disk)
 * - Script mode (mezze app.mz — in-memory, no artifacts)
 * - Future WASM target (no SQLite in browser)
 *
 * All data lives in memory and is lost when the store is closed.
 * Thread-safe for single-writer / multiple-reader (not concurrent writers).
 */
class InMemoryMezzeStore : MezzeStore {

    private val blobs = HashMap<String, BlobRow>()               // hash.hex → BlobRow
    private val names = HashMap<String, Hash>()                  // "module\0name" → hash
    private val modules = HashMap<String, ModuleRow>()           // path → ModuleRow
    private val edges = ArrayList<EdgeRow>()
    private val abilityImpls = ArrayList<AbilityImplRow>()
    private val effectPerformers = ArrayList<EffectPerformerRow>()
    private val usages = ArrayList<UsageRow>()
    private val metadata = HashMap<String, String>()
    private val apps = HashMap<String, AppRow>()
    private val appFunctionHashes = HashMap<String, List<Hash>>()
    private val appPerformerRecords = HashMap<String, List<Array<String>>>()
    private val imports = ArrayList<ImportRow>()
    private val decls = ArrayList<DeclRow>()
    private val parsedModules = HashMap<String, ByteArray>()     // "path\0hash" → blob
    private val typedModules = HashMap<String, ByteArray>()      // "path\0hash" → blob
    private val monoSpecializations = HashMap<String, MonoSpecializationRow>()  // specialized.hex → row

    private fun nameKey(module: String, name: String) = "$module\u0000$name"
    private fun moduleKey(path: String, hash: String) = "$path\u0000$hash"

    // ── BLOBS ──

    override fun putBlob(hash: Hash, kind: BlobKind, visibility: Visibility, typed: ByteArray?, ir: ByteArray?) {
        if (StoreVerification.enabled) blobs[hash.hex]?.let { held ->
            refuseDifferentContent(hash, "typed", held.typed, typed)
            refuseDifferentContent(hash, "lowered", held.ir, ir)
        }
        blobs[hash.hex] = BlobRow(hash, kind, visibility, typed, ir)
    }

    override fun getBlob(hash: Hash): BlobRow? = blobs[hash.hex]
    override fun blobExists(hash: Hash): Boolean = hash.hex in blobs
    override fun ownsBlob(hash: Hash): Boolean = hash.hex in blobs
    override fun blobsExist(hashes: Collection<Hash>): Set<Hash> = hashes.filterTo(HashSet()) { it.hex in blobs }
    override fun getIR(hash: Hash): ByteArray? = blobs[hash.hex]?.ir
    override fun getAllBlobHashes(): List<Hash> = blobs.values.map { it.hash }

    // ── NAMES ──

    override fun registerName(module: String, name: String, hash: Hash) {
        names[nameKey(module, name)] = hash
    }

    override fun resolveName(module: String, name: String): Hash? = names[nameKey(module, name)]

    override fun getNamesForHash(hash: Hash): List<NameRow> =
        names.entries.filter { it.value == hash }.map { (key, h) ->
            val parts = key.split('\u0000', limit = 2)
            NameRow(parts[0], parts[1], h)
        }

    override fun getModuleExports(module: String): List<NameRow> =
        names.entries.filter { it.key.startsWith("$module\u0000") }.map { (key, hash) ->
            val parts = key.split('\u0000', limit = 2)
            NameRow(parts[0], parts[1], hash)
        }

    override fun searchExportsByName(query: String): List<NameRow> =
        names.entries.filter { entry ->
            val name = entry.key.substringAfter('\u0000')
            name.startsWith(query, ignoreCase = true)
        }.map { (key, hash) ->
            val parts = key.split('\u0000', limit = 2)
            NameRow(parts[0], parts[1], hash)
        }

    // ── MODULES ──

    override fun putModule(path: String, filePath: String?, sourceHash: String) {
        modules[path] = ModuleRow(path, filePath, sourceHash)
    }

    override fun getModule(path: String): ModuleRow? = modules[path]

    // One tier: everything an in-memory store holds was put there by this project.
    override fun getModuleTier(path: String): StoreTier? = if (path in modules) StoreTier.PROJECT else null

    private val moduleDocs = HashMap<String, String>()
    override fun putModuleDoc(path: String, doc: String?) {
        if (doc == null) moduleDocs.remove(path) else moduleDocs[path] = doc
    }
    override fun getModuleDoc(path: String): String? = moduleDocs[path]

    override fun isFileStale(filePath: String, currentSourceHash: String): Boolean {
        val mod = modules.values.find { it.filePath == filePath } ?: return true
        return mod.sourceHash != currentSourceHash
    }

    override fun getAllModules(): List<ModuleRow> = modules.values.toList()

    // ── EDGES ──

    override fun addEdge(fromHash: Hash, toHash: Hash, kind: EdgeKind) {
        if (edges.none { it.fromHash == fromHash && it.toHash == toHash && it.kind == kind }) {
            edges.add(EdgeRow(fromHash, toHash, kind))
        }
    }

    override fun getEdgesFrom(hash: Hash): List<EdgeRow> = edges.filter { it.fromHash == hash }
    /**
     * Breadth-first, so the depth recorded is the SHORTEST one — matching the SQL
     * store, where a recursive CTE with UNION does the same. A visited set is what
     * makes mutual recursion terminate here, exactly as dedup does there.
     */
    private fun reachable(
        start: Hash,
        kinds: Set<EdgeKind>,
        maxDepth: Int?,
        step: (Hash) -> List<Hash>,
    ): List<ReachableRow> {
        val seen: MutableMap<Hash, Int> = mutableMapOf(start to 0)
        var frontier = listOf(start)
        var depth = 0
        while (frontier.isNotEmpty() && (maxDepth == null || depth < maxDepth)) {
            depth++
            val next = mutableListOf<Hash>()
            for (h in frontier) for (n in step(h)) if (seen.putIfAbsent(n, depth) == null) next.add(n)
            frontier = next
        }
        // The start is excluded even when a cycle makes it reachable from itself.
        return seen.filterKeys { it != start }.map { (h, d) -> ReachableRow(h, d) }.sortedBy { it.depth }
    }

    override fun transitiveEdgesFrom(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        reachable(hash, kinds, maxDepth) { h ->
            edges.filter { it.fromHash == h && it.kind in kinds }.map { it.toHash }
        }

    override fun transitiveEdgesTo(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        reachable(hash, kinds, maxDepth) { h ->
            edges.filter { it.toHash == h && it.kind in kinds }.map { it.fromHash }
        }

    // SOURCE usages, not lowered edges — an inlined helper has no call edge but is
    // plainly referenced. Self-references (written inside the decl itself) do not count.
    override fun findUnreferencedDecls(modulePath: String?): List<DeclRow> =
        decls.filter { row ->
            (modulePath == null || row.modulePath == modulePath) &&
                blobs[row.hash.hex]?.visibility != Visibility.PUBLIC &&
                usages.none { u -> u.targetHash == row.hash && u.fromHash != row.hash }
        }

    override fun getEdgesTo(hash: Hash): List<EdgeRow> = edges.filter { it.toHash == hash }

    override fun getAllEdges(kinds: Set<EdgeKind>): List<EdgeRow> = edges.filter { it.kind in kinds }

    override fun getTransitiveClosure(entryHash: Hash): Set<Hash> {
        val visited = mutableSetOf<Hash>()
        val queue = ArrayDeque<Hash>()
        queue.add(entryHash)
        while (queue.isNotEmpty()) {
            val h = queue.removeFirst()
            if (!visited.add(h)) continue
            for (edge in getEdgesFrom(h)) {
                queue.add(edge.toHash)
            }
        }
        return visited
    }

    // ── ABILITY / EFFECT INDEX ──

    /** Impl target hashes, in written order, keyed by impl hash. */
    private val implTargets = mutableMapOf<Hash, List<Hash>>()

    override fun putAbilityImpl(hash: Hash, abilityHash: Hash, targetTypeHashes: List<Hash>, module: String?) {
        abilityImpls.removeAll { it.hash == hash }
        abilityImpls.add(AbilityImplRow(hash, abilityHash, module))
        implTargets[hash] = targetTypeHashes
    }

    override fun getAbilityImpls(abilityHash: Hash): List<AbilityImplRow> =
        abilityImpls.filter { it.abilityHash == abilityHash }

    override fun getImplTargets(implHash: Hash): List<Hash> = implTargets[implHash].orEmpty()

    override fun getAbilityImplForType(abilityHash: Hash, targetTypeHash: Hash): Hash? =
        abilityImpls.find { row ->
            row.abilityHash == abilityHash && implTargets[row.hash]?.lastOrNull() == targetTypeHash
        }?.hash

    override fun getAllAbilityImpls(): List<AbilityImplRow> = abilityImpls.toList()

    override fun findImplsForType(targetTypeHash: Hash): List<AbilityImplRow> =
        abilityImpls.filter { implTargets[it.hash]?.lastOrNull() == targetTypeHash }

    override fun findAbilityImplsByName(abilityName: String): List<AbilityImplRow> =
        // Name -> DECLARATION -> impls. Two modules may each declare `Ord`; this
        // answers for the one actually declared, not for the spelling.
        decls.filter { it.declKind == DeclKind.ABILITY && it.declName == abilityName }
            .flatMap { getAbilityImpls(it.hash) }
            .distinct()

    override fun putEffectPerformer(hash: Hash, effectHash: Hash, performerName: String, module: String?) {
        effectPerformers.removeAll { it.hash == hash }
        effectPerformers.add(EffectPerformerRow(hash, effectHash, performerName, module))
    }

    override fun findEffectPerformersByName(effectName: String): List<EffectPerformerRow> =
        decls.filter { it.declKind == DeclKind.EFFECT && it.declName == effectName }
            .flatMap { getEffectPerformers(it.hash) }
            .distinct()

    override fun getEffectPerformers(effectHash: Hash): List<EffectPerformerRow> =
        effectPerformers.filter { it.effectHash == effectHash }

    // ── USAGES ──

    override fun putUsage(
        targetHash: Hash, filePath: String, startLine: Int, startCol: Int, endLine: Int, endCol: Int,
        fromHash: Hash, isCall: Boolean,
    ) {
        usages.add(UsageRow(targetHash, filePath, startLine, startCol, endLine, endCol, fromHash, isCall))
    }

    override fun getUsagesFrom(fromHash: Hash): List<UsageRow> = usages.filter { it.fromHash == fromHash }

    override fun getUsages(targetHash: Hash): List<UsageRow> =
        usages.filter { it.targetHash == targetHash }

    override fun clearUsagesForFile(filePath: String) {
        usages.removeAll { it.filePath == filePath }
    }

    // ── METADATA ──

    override fun getMetadata(key: String): String? = metadata[key]
    override fun setMetadata(key: String, value: String) { metadata[key] = value }
    override fun getMetadataByPrefix(prefix: String): Map<String, String> =
        metadata.filterKeys { it.startsWith(prefix) }

    // ── APPS ──

    override fun putApp(name: String, entryHash: Hash, entryName: String?, entryModule: String, sourceFile: String?) {
        apps[name] = AppRow(name, entryHash, entryName, entryModule, sourceFile)
    }

    override fun getApp(name: String): AppRow? = apps[name]

    override fun setAppFunctionHashes(name: String, hashes: List<Hash>) {
        // Dedupe to match the SQLite-backed store's set semantics (#225).
        // First-occurrence wins for ordering.
        val seen = HashSet<Hash>(hashes.size)
        val deduped = ArrayList<Hash>(hashes.size)
        for (h in hashes) if (seen.add(h)) deduped.add(h)
        appFunctionHashes[name] = deduped
    }

    override fun getAppFunctionHashes(name: String): List<Hash> =
        appFunctionHashes[name] ?: emptyList()

    override fun setAppPerformerRecords(name: String, records: List<Array<String>>) {
        appPerformerRecords[name] = records
    }

    override fun getAppPerformerRecords(name: String): List<Array<String>> =
        appPerformerRecords[name] ?: emptyList()

    // ── IMPORTS ──

    override fun putImport(
        modulePath: String, localName: String, targetModule: String, targetName: String,
        targetHash: Hash?, startLine: Int, startCol: Int, endLine: Int, endCol: Int
    ) {
        imports.removeAll { it.modulePath == modulePath && it.localName == localName }
        imports.add(ImportRow(modulePath, localName, targetModule, targetName, targetHash, startLine, startCol, endLine, endCol))
    }

    override fun clearImportsForModule(modulePath: String) {
        imports.removeAll { it.modulePath == modulePath }
    }

    override fun getImportsForModule(modulePath: String): List<ImportRow> =
        imports.filter { it.modulePath == modulePath }

    override fun getImportersOf(targetModule: String, targetName: String): List<ImportRow> =
        imports.filter { it.targetModule == targetModule && it.targetName == targetName }

    // ── DECLS ──

    override fun putDecl(
        modulePath: String, declName: String, declKind: DeclKind, sourceHash: String,
        hash: Hash, startLine: Int, startCol: Int, endLine: Int, endCol: Int,
        doc: String?, metadata: String?
    ) {
        decls.removeAll { it.modulePath == modulePath && it.declKind == declKind && it.declName == declName }
        decls.add(DeclRow(modulePath, declName, declKind, sourceHash, hash, startLine, startCol, endLine, endCol,
            doc, metadata))
    }

    override fun clearDeclsForModule(modulePath: String) {
        decls.removeAll { it.modulePath == modulePath }
    }

    private val declTypeBins = HashMap<Hash, ByteArray>()

    override fun replaceCheckedDecls(modulePath: String, decls: List<CheckedDecl>) {
        val oldRows = this.decls.filter { it.modulePath == modulePath }
        val old = oldRows.mapTo(HashSet()) { it.hash }
        // An edge into a declaration that moved (same kind and name, new identity) follows it.
        val byKey = oldRows.associate { (it.declKind to it.declName) to it.hash }
        val followed = HashMap<Hash, Hash>()
        for (d in decls) byKey[d.row.declKind to d.row.declName]?.let { o -> if (o != d.row.hash) followed[o] = d.row.hash }
        retarget(followed)
        edges.removeAll { it.kind == EdgeKind.DEPENDS && it.fromHash in old }
        declTypeBins.keys.removeAll(old)
        this.decls.removeAll { it.modulePath == modulePath }
        for (d in decls) {
            this.decls.add(d.row)
            d.typeBin?.let { declTypeBins[d.row.hash] = it }
            for (to in d.depends) addEdge(d.row.hash, to, EdgeKind.DEPENDS)
        }
    }

    private fun retarget(moved: Map<Hash, Hash>) {
        if (moved.isEmpty()) return
        val hit = edges.filter { it.kind == EdgeKind.DEPENDS && it.toHash in moved }
        edges.removeAll(hit.toSet())
        for (e in hit) addEdge(e.fromHash, moved.getValue(e.toHash), EdgeKind.DEPENDS)
    }

    override fun getDeclTypeBin(hash: Hash): ByteArray? = declTypeBins[hash]

    override fun findDeclsNamed(name: String): List<DeclRow> = decls.filter { it.declName == name }

    private val occurrences = HashMap<String, List<OccurrenceRow>>()   // module → its nodes

    override fun putOccurrences(modulePath: String, rows: List<OccurrenceRow>) {
        occurrences[modulePath] = rows
    }

    private val expansions = java.util.concurrent.ConcurrentHashMap<Pair<Hash, String>, ByteArray>()

    override fun putExpansion(macro: Hash, inputHash: String, output: ByteArray) {
        expansions[macro to inputHash] = output
    }

    override fun getExpansion(macro: Hash, inputHash: String): ByteArray? = expansions[macro to inputHash]

    private class Checked(val key: String, val interfaceBytes: ByteArray, val body: ByteArray)
    /** Each module's newest checked states, oldest first: the last [CHECKED_STATES] kept, as the SQLite store does. */
    private val checked = java.util.concurrent.ConcurrentHashMap<String, List<Checked>>()

    override fun putCheckedModule(modulePath: String, key: String, interfaceBytes: ByteArray, body: ByteArray) {
        checked.compute(modulePath) { _, was ->
            (was.orEmpty().filter { it.key != key } + Checked(key, interfaceBytes, body)).takeLast(CHECKED_STATES)
        }
    }

    /** The bytes kept of checked modules — interfaces and bodies, each module's newest state — for measuring what keeping a project costs. */
    fun checkedBytes(): Long = checked.values.sumOf { it.last().let { c -> c.interfaceBytes.size.toLong() + c.body.size } }

    /** The bytes kept of checked modules' interfaces alone (each module's newest state). */
    fun checkedInterfaceBytes(): Long = checked.values.sumOf { it.last().interfaceBytes.size.toLong() }

    override fun getCheckedInterface(modulePath: String, key: String): ByteArray? =
        checked[modulePath]?.lastOrNull { it.key == key }?.interfaceBytes

    override fun getCheckedBody(modulePath: String, key: String): ByteArray? =
        checked[modulePath]?.lastOrNull { it.key == key }?.body

    private val loweredUnits = java.util.concurrent.ConcurrentHashMap<Hash, Pair<Hash, ByteArray>>()
    override fun putLoweredUnit(unit: Hash, key: Hash, ir: ByteArray) { loweredUnits[unit] = key to ir }
    override fun getLoweredUnits(wanted: Map<Hash, Hash>): Map<Hash, ByteArray> =
        wanted.mapNotNull { (u, k) -> loweredUnits[u]?.takeIf { it.first == k }?.let { u to it.second } }.toMap()
    private val warned = java.util.concurrent.ConcurrentHashMap<String, WarningsBlob>()
    private val closures = java.util.concurrent.ConcurrentHashMap<String, ModuleClosureRow>()

    override fun putModuleClosure(modulePath: String, row: ModuleClosureRow?) {
        if (row == null) closures.remove(modulePath) else closures[modulePath] = row
    }

    override fun getModuleClosures(): Map<String, ModuleClosureRow> = HashMap(closures)

    override fun putCheckedWarnings(modulePath: String, key: String, rows: List<WarningRow>) {
        if (rows.isEmpty()) warned.remove(modulePath) else warned[modulePath] = WarningsBlob(key, rows.size, WarningRows.encode(rows))
    }

    override fun getCheckedWarningBlobs(modulePaths: Collection<String>): Map<String, WarningsBlob> =
        modulePaths.mapNotNull { p -> warned[p]?.let { p to it } }.toMap()

    private class Stamped(val key: String, val record: ByteArray, val tree: ByteArray, val impls: ByteArray)
    /** Each module's newest stamped states, oldest first (the last [CHECKED_STATES]). */
    private val stamped = java.util.concurrent.ConcurrentHashMap<String, List<Stamped>>()

    override fun putStampedModule(modulePath: String, key: String, record: ByteArray, tree: ByteArray, impls: ByteArray) {
        stamped.compute(modulePath) { _, was ->
            (was.orEmpty().filter { it.key != key } + Stamped(key, record, tree, impls)).takeLast(CHECKED_STATES)
        }
    }

    override fun getStampedImpls(modulePath: String, key: String): ByteArray? =
        stamped[modulePath]?.lastOrNull { it.key == key }?.impls

    override fun getStampRecord(modulePath: String): ByteArray? = stamped[modulePath]?.lastOrNull()?.record

    override fun getStampRecords(): Map<String, ByteArray> = stamped.mapValues { it.value.last().record }

    override fun getStampedTree(modulePath: String, key: String): ByteArray? =
        stamped[modulePath]?.lastOrNull { it.key == key }?.tree

    override fun findOccurrences(kind: String, symbol: String?): List<OccurrenceRow> =
        occurrences.values.flatten().filter { it.kind == kind && (symbol == null || it.symbol == symbol) }

    override fun clearNamesForModule(modulePath: String) {
        names.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    private val blobOwners = HashMap<String, Set<Hash>>()   // owner → hashes it produces

    private val codeHashes = LinkedHashMap<Hash, Hash>()

    override fun putCodeHash(hash: Hash, code: Hash) { codeHashes[hash] = code }
    override fun getCodeHash(hash: Hash): Hash? = codeHashes[hash]
    override fun getHashesForCode(code: Hash): List<Hash> = codeHashes.filterValues { it == code }.keys.toList()

    private class Kept(val digest: ByteArray)
    private val finalClosures = HashMap<String, java.util.TreeMap<String, Kept>>()
    private val irElements = HashMap<String, ByteArray>()
    private fun hexOf(d: ByteArray) = d.joinToString("") { "%02x".format(it) }

    @Synchronized
    override fun readFinalClosure(entry: String, withBytes: Boolean, each: (FinalElement) -> Unit): Boolean {
        val rows = finalClosures[entry] ?: return false
        if (rows.values.any { hexOf(it.digest) !in irElements }) return false
        for ((h, k) in rows) irElements.getValue(hexOf(k.digest)).let { b -> each(FinalElement(Hash(h), k.digest, if (withBytes) b else null, b.size)) }
        return true
    }

    @Synchronized
    override fun readIrElements(digests: List<ByteArray>, each: (ByteArray) -> Unit): Boolean {
        val parts = digests.map { irElements[hexOf(it)] ?: return false }
        for (p in parts) each(p)
        return true
    }

    private val finalIndexes = HashMap<String, HashMap<Hash, ByteArray>>()

    @Synchronized
    override fun readFinalIndex(entry: String, each: (Hash, ByteArray) -> Unit): Boolean {
        val rows = finalIndexes[entry] ?: return false
        for ((h, r) in rows) each(h, r)
        return true
    }

    @Synchronized
    override fun updateFinalIndex(entry: String, put: List<Pair<Hash, ByteArray>>, removed: Collection<Hash>, replace: Boolean) {
        val rows = finalIndexes.getOrPut(entry) { HashMap() }
        if (replace) rows.clear()
        for (h in removed) rows.remove(h)
        for ((h, r) in put) rows[h] = r
    }

    @Synchronized
    override fun updateFinalClosure(entry: String, put: List<FinalElement>, removed: Collection<Hash>) {
        val rows = finalClosures.getOrPut(entry) { java.util.TreeMap() }
        for (e in put) {
            e.bytes?.let { irElements.putIfAbsent(hexOf(e.digest), it) }
            rows[e.hash.hex] = Kept(e.digest)
        }
        for (h in removed) rows.remove(h.hex)
        val live = finalClosures.values.flatMapTo(HashSet()) { r -> r.values.map { hexOf(it.digest) } }
        irElements.keys.retainAll(live)
    }

    override fun replaceBlobOwnership(owner: String, hashes: Set<Hash>, before: Set<Hash>?) {
        val dropped = (blobOwners.put(owner, hashes.toSet()) ?: emptySet()) - hashes
        val garbage = dropped.filterTo(HashSet()) { h -> blobOwners.values.none { h in it } }
        if (garbage.isEmpty()) return
        val hex = garbage.mapTo(HashSet()) { it.hex }
        blobs.keys.removeAll(hex)
        // A checked declaration's DEPENDS edges go with its row (replaceCheckedDecls), not with a lowered blob.
        edges.removeAll { it.fromHash in garbage && it.kind != EdgeKind.DEPENDS }
        abilityImpls.removeAll { it.hash in garbage }
        implTargets.keys.removeAll(garbage)
        effectPerformers.removeAll { it.hash in garbage }
        monoSpecializations.keys.removeAll(hex)
        codeHashes.keys.removeAll(garbage)
        signatures.keys.removeAll(garbage)
        definitions.keys.removeAll(garbage)
        usages.removeAll { it.fromHash in garbage }
        occurrences.replaceAll { _, rows -> rows.filter { it.ownerHash !in garbage } }
    }

    override fun getDeclsForModule(modulePath: String): List<DeclRow> =
        decls.filter { it.modulePath == modulePath }

    override fun searchDeclsByName(query: String): List<DeclRow> =
        decls.filter { it.declName.startsWith(query, ignoreCase = true) }

    override fun getDeclsByKind(kind: DeclKind): List<DeclRow> =
        decls.filter { it.declKind == kind }

    override fun findDeclByHash(hash: Hash): DeclRow? =
        decls.find { it.hash == hash }

    /**
     * The in-memory twin of the SQLite JSON query, and it has to agree with it
     * on both questions: does this key exist, and does its value match.
     *
     * Metadata is written by StorePopulator.serializeMetadata as flat JSON —
     * `{"deprecated": true, "since": "0.5.0"}` — so a top-level key can be
     * found without a JSON parser, and the value is compared against BOTH its
     * JSON form (`true`, `"0.5.0"`) and its unquoted form (`0.5.0`), matching
     * what SQLite's `->` and `->>` return respectively.
     */
    /** Effect membership, matching the SQL's json_each test. */
    // ── SIGNATURES ──
    //
    // The equivalent of the SQL store's three tables: the rows as stored, keyed
    // by decl hash. The effect search was previously a hand-written JSON-array
    // split here, which is what storing a signature as text forces on every
    // reader; with rows there is nothing to parse.
    private val signatures = mutableMapOf<Hash, SignatureRows>()

    override fun putSignature(rows: SignatureRows) {
        putShared(rows)
        val ownerHash = rows.nodes.firstOrNull()?.ownerHash ?: return
        signatures[ownerHash] = rows.copy(shared = emptyMap())
    }

    /** The structures [rows] refer to, kept with the signatures, once each. */
    private fun putShared(rows: SignatureRows) {
        for ((key, structure) in rows.shared) signatures.putIfAbsent(key, structure)
    }

    override fun getSignature(ownerHash: Hash): SignatureRows =
        signatures[ownerHash] ?: SignatureRows.EMPTY

    private val definitions = mutableMapOf<Hash, SignatureRows>()

    override fun putDefinition(rows: SignatureRows) {
        putShared(rows)
        val ownerHash = rows.nodes.firstOrNull()?.ownerHash ?: return
        definitions[ownerHash] = rows.copy(shared = emptyMap())
    }

    override fun getDefinition(declHash: Hash): SignatureRows =
        definitions[declHash] ?: SignatureRows.EMPTY

    override fun findDefinitionOwnersByOp(opName: String): List<Hash> =
        definitions.values
            .filter { rows -> rows.nodes.any { it.slot == TypeSlot.OP && it.slotLabel == opName } }
            .mapNotNull { it.nodes.firstOrNull()?.ownerHash }
            .distinct()

    /** The node ids of [ownerHash]'s residual arrow — see [TypeNodeRow.isResidual]. */
    private fun residualNodeIds(ownerHash: Hash): Set<Int> =
        signatures[ownerHash]?.nodes?.filter { it.isResidual }?.map { it.nodeId }?.toSet().orEmpty()

    override fun findDeclsByEffect(effectName: String): List<DeclRow> =
        decls.filter { row ->
            val residual = residualNodeIds(row.hash)
            signatures[row.hash]?.effects?.any {
                it.nodeId in residual && it.effectName == effectName
            } == true
        }

    // Substring over name and doc, matching the SQL store's SEMANTICS. The index
    // is what differs (trigram FTS5 there, a scan here); the answer must not.
    override fun findDeclsByText(text: String): List<DeclRow> =
        decls.filter { row ->
            row.declName.contains(text, ignoreCase = true) ||
                row.doc?.contains(text, ignoreCase = true) == true
        }

    override fun getResidualEffectsFor(hashes: Collection<Hash>): Map<Hash, Set<String>> =
        hashes.mapNotNull { h ->
            val rows = signatures[h] ?: return@mapNotNull null
            val residual = rows.nodes.filter { it.isResidual }.map { it.nodeId }.toSet()
            h to rows.effects.filter { it.nodeId in residual }.map { it.effectName }.toSet()
        }.toMap()

    override fun findDeclsByConstraint(abilityName: String): List<DeclRow> =
        decls.filter { row ->
            val residual = residualNodeIds(row.hash)
            signatures[row.hash]?.constraints?.any {
                it.nodeId in residual && it.abilityName == abilityName
            } == true
        }

    override fun findDeclsPerforming(effectHash: Hash): List<DeclRow> =
        decls.filter { row ->
            val residual = residualNodeIds(row.hash)
            signatures[row.hash]?.effects?.any {
                it.nodeId in residual && it.effectHash == effectHash
            } == true
        }

    override fun findDeclsRequiring(abilityHash: Hash): List<DeclRow> =
        decls.filter { row ->
            val residual = residualNodeIds(row.hash)
            signatures[row.hash]?.constraints?.any {
                it.nodeId in residual && it.abilityHash == abilityHash
            } == true
        }

    override fun findDeclsMentioningType(typeHash: Hash): List<DeclRow> =
        decls.filter { row ->
            signatures[row.hash]?.nodes?.any { it.typeHash == typeHash } == true
        }

    override fun findDeclsByMetadata(key: String, value: String?): List<DeclRow> =
        decls.filter { row ->
            val raw = row.metadata ?: return@filter false
            val found = topLevelJsonValue(raw, key) ?: return@filter false
            value == null || found == value || found.removeSurrounding("\"") == value
        }

    /** The raw JSON text of a top-level key's value, or null if absent. */
    private fun topLevelJsonValue(json: String, key: String): String? {
        val marker = "\"$key\":"
        val at = json.indexOf(marker).takeIf { it >= 0 } ?: return null
        var i = at + marker.length
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length) return null
        // Scan one JSON value: a string honours escapes, a container balances,
        // anything else runs to the next delimiter at depth zero.
        val start = i
        if (json[i] == '"') {
            i++
            while (i < json.length) {
                if (json[i] == '\\') { i += 2; continue }
                if (json[i] == '"') { i++; break }
                i++
            }
            return json.substring(start, i)
        }
        var depth = 0
        while (i < json.length) {
            val c = json[i]
            if (c == '{' || c == '[') depth++
            else if (c == '}' || c == ']') { if (depth == 0) break; depth-- }
            else if (c == ',' && depth == 0) break
            i++
        }
        return json.substring(start, i).trim()
    }

    // ── PARSED MODULES ──

    override fun putParsedModule(modulePath: String, sourceHash: String, parsedBlob: ByteArray) {
        parsedModules[moduleKey(modulePath, sourceHash)] = parsedBlob
    }

    override fun getParsedModule(modulePath: String, sourceHash: String): ByteArray? =
        parsedModules[moduleKey(modulePath, sourceHash)]

    override fun clearParsedModulesForPath(modulePath: String) {
        parsedModules.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    // ── TYPED MODULES ──

    override fun putTypedModule(modulePath: String, sourceHash: String, typedBlob: ByteArray) {
        typedModules[moduleKey(modulePath, sourceHash)] = typedBlob
    }

    override fun getTypedModule(modulePath: String, sourceHash: String): ByteArray? =
        typedModules[moduleKey(modulePath, sourceHash)]

    override fun clearTypedModulesForPath(modulePath: String) {
        typedModules.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    // ── MONO SPECIALIZATIONS ──

    override fun putMonoSpecialization(specializedHash: Hash, genericHash: Hash, typeArgsCbor: ByteArray) {
        monoSpecializations[specializedHash.hex] = MonoSpecializationRow(specializedHash, genericHash, typeArgsCbor)
    }

    override fun getMonoSpecialization(specializedHash: Hash): MonoSpecializationRow? =
        monoSpecializations[specializedHash.hex]

    override fun getMonoSpecializationsForGeneric(genericHash: Hash): List<MonoSpecializationRow> =
        monoSpecializations.values.filter { it.genericHash == genericHash }

    // ── LIFECYCLE ──

    override fun <T> transaction(block: () -> T): T = block()

    /**
     * Wipe every typecheck-derived collection. Preserves `modules`,
     * `parsedModules`, `metadata` (mirrors the SQLite policy).
     */
    override fun wipeTypecheckCaches() {
        blobs.clear()
        names.clear()
        edges.clear()
        abilityImpls.clear()
        effectPerformers.clear()
        usages.clear()
        apps.clear()
        appFunctionHashes.clear()
        appPerformerRecords.clear()
        imports.clear()
        decls.clear()
        declTypeBins.clear()
        typedModules.clear()
        monoSpecializations.clear()
        checked.clear()
        warned.clear()
        closures.clear()
        stamped.clear()
        // Preserved: modules, parsedModules, metadata.
    }

    override fun close() {}
}
