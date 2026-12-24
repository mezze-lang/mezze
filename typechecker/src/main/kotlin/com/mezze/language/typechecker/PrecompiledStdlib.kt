package com.mezze.language.typechecker

import com.mezze.language.ast.ModulePath
import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.stdlib.StdlibRuntimeData
import com.mezze.language.store.MezzeStore
import com.mezze.language.store.MezzeStoreOpener
import com.mezze.language.truffleir.*
import com.mezze.language.typechecker.compiler.TypedASTCompiler
import com.mezze.language.typechecker.module.*
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedAbilityImpl
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule as TypedAstModule
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import java.nio.file.Paths
import com.mezze.language.typechecker.module.ModuleLoadResult
import com.mezze.language.typechecker.module.ModuleTypeCheckResult
import com.mezze.language.truffleir.shapeKey

/**
 * A module as a store keeps it. The store writes one with its types shared
 * ([com.mezze.language.ast.TypeSharing]), so it is read back the same way: read
 * as plain CBOR, every module failed to decode, and the loaders below went on
 * with no stdlib modules at all.
 */
internal fun readStoredTypedModule(bytes: ByteArray): TypedAstModule =
    com.mezze.language.store.StoreSerialization.deserializeTypedModule(bytes)

object PrecompiledStdlib {

    /**
     * The set-up below numbers its type variables apart from every check's: it runs once, on whichever
     * thread first touches this (a check, or the warm-up racing it), and numbered from the check's
     * counter it shifted every id that check minted by however much of it ran there.
     */
    private val numberingBefore = com.mezze.language.ast.TypeVar.enterNumbering(com.mezze.language.ast.TypeVar.STDLIB_SETUP)

    private const val STDLIB_MODULES_RESOURCE = "mezze-stdlib-modules.cbor"
    private const val STDLIB_SQLITE_RESOURCE = "stdlib.sqlite"

        @Volatile
    private var store: MezzeStore? = null

    @JvmStatic
    fun setStore(store: MezzeStore) {
        this.store = store
    }

        @JvmStatic
    fun getStore(): MezzeStore? = store

    @OptIn(ExperimentalSerializationApi::class)
    private val cbor = Cbor {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    val compiledPrelude: CompiledModuleInterface
    val preludeImportContext: ModuleImportContext

    var loadedModules: Map<ModulePath, TypedModuleResult>
        private set

    var stdlibTypedModules: Map<Hash, TypedAstModule>
        private set

    var stdlibAbilityImpls: List<TypedAbilityImpl> = emptyList()
        private set

    var stdlibDeclHashes: Set<Hash> = emptySet()
        private set

    /**
     * Every constructor of a stdlib variant or newtype — what an anonymous
     * constructor is checked against. From the snapshot's core; computed from the
     * typed modules where there is no snapshot.
     */
    val stdlibConstructorNames: Set<String> by lazy {
        if (snapshotBacked) StdlibSnapshotData.constructorNames
        else {
            val names = HashSet<String>()
            for ((_, m) in stdlibTypedModules) for (d in m.decls) {
                if (d is com.mezze.language.typedast.TypedTypeDecl) when (val def = d.definition) {
                    is com.mezze.language.typedast.TypedVariantDef -> names.addAll(def.constructors.keys)
                    is com.mezze.language.typedast.TypedNewtypeDef -> names.add(def.constructor)
                    else -> {}
                }
            }
            names
        }
    }
    private var snapshotBacked = false

    var stdlibModuleHashes: Set<Hash> = emptySet()
        private set

    /**
     * Each name a stdlib module exports as a value, with the paths of the modules that export it:
     * the stdlib's own, the same in every run — not whatever this process happened to check before.
     * Read the first time an "is exported from" hint asks: from the snapshot's module exports, or,
     * with no snapshot (a build that has not made one yet), from the `pub let` lines of the stdlib's
     * own source files.
     */
    val valueExporters: Map<String, List<String>> by lazy {
        if (StdlibSnapshotData.present) return@lazy StdlibSnapshotData.valueExporters
        val byName = HashMap<String, MutableList<String>>()
        val loader = PrecompiledStdlib::class.java.classLoader
        val manifest = loader.getResourceAsStream("std/MANIFEST.txt")?.bufferedReader()?.use { it.readLines() } ?: emptyList()
        val pubLet = Regex("""^pub let ([a-z_][A-Za-z0-9_]*)""", RegexOption.MULTILINE)
        for (file in manifest) {
            if (file.isBlank() || file.substringAfterLast('/').startsWith("_")) continue
            val text = loader.getResourceAsStream("std/$file".replace("std/std/", "std/"))?.bufferedReader()?.use { it.readText() } ?: continue
            val path = file.removeSuffix(".mz").replace("/", "::")
            for (m in pubLet.findAll(text)) byName.getOrPut(m.groupValues[1]) { ArrayList(2) }.add(path)
        }
        byName
    }

    var preloweredFunctions: Map<Hash, FunctionIR>
        private set

    /** Dict method requirements discovered during stdlib pre-compilation.
     *  Keys are function hashes, values are sets of method names (e.g. "lt", "le").
     *  Passed to the user-code TypedASTCompiler so call sites can inject dicts
     *  for pre-compiled stdlib functions. */
    var preloweredDictMethods: Map<Hash, Set<String>> = emptyMap()
    /** Wall time of each from-source phase, in ms, for the build to print — so a
     *  slow stdlib compile names its phase instead of its total. Empty on a
     *  snapshot load. */
    var phaseTimings: Map<String, Long> = emptyMap()
        private set

    var stdlibDependencyGraph: Map<Hash, Set<Hash>> = emptyMap()
        private set

    private fun buildDependencyGraph() {
        val graph = mutableMapOf<Hash, Set<Hash>>()
        for ((hash, fn) in preloweredFunctions) {
            val refs = mutableSetOf<Hash>()
            collectHashRefs(fn.body, refs)
            if (refs.isNotEmpty()) {
                graph[hash] = refs
            }
        }
        stdlibDependencyGraph = graph
    }

    private fun collectHashRefs(node: NodeIR, refs: MutableSet<Hash>) {
        when (node) {
            is CallDirectIR -> { refs.add(node.targetHash); node.args.forEach { collectHashRefs(it, refs) } }
            is PartialApplyDirectIR -> { refs.add(node.targetHash); node.partialFields.forEach { collectHashRefs(it.value, refs) } }
            is MakeLambdaIR -> refs.add(node.functionHash)
            is HandleIR -> {
                collectHashRefs(node.body, refs)
                for (h in node.handlers) { refs.add(h.handlerHash); refs.add(h.effectHash) }
            }
            is PerformOpIR -> { refs.add(node.effectHash); collectHashRefs(node.arg, refs) }
            is BlockIR -> {
                for (s in node.stmts) when (s) {
                    is StmtIR.Let -> collectHashRefs(s.value, refs)
                    is StmtIR.Expr -> collectHashRefs(s.node, refs)
                }
                collectHashRefs(node.result, refs)
            }
            is CallLocalIR -> collectHashRefs(node.arg, refs)
            is CallNativeIR -> {
                collectHashRefs(node.arg, refs)
                node.args.forEach { collectHashRefs(it, refs) }
            }
            is CallIndirectIR -> { collectHashRefs(node.function, refs); collectHashRefs(node.arg, refs) }
            is CallIndirectScalarIR -> { collectHashRefs(node.function, refs); node.args.forEach { collectHashRefs(it, refs) } }
            is MakeRecordIR -> node.fields.forEach { collectHashRefs(it.value, refs) }
            is ReadFieldIR -> collectHashRefs(node.record, refs)
            is RecordUpdateIR -> { collectHashRefs(node.record, refs); node.updates.forEach { collectHashRefs(it.value, refs) } }
            is MakeVariantIR -> node.payload?.let { collectHashRefs(it, refs) }
            is MatchIR -> {
                collectHashRefs(node.scrutinee, refs)
                for (c in node.cases) { collectHashRefs(c.body, refs); c.guard?.let { collectHashRefs(it, refs) } }
            }
            is IfIR -> { collectHashRefs(node.cond, refs); collectHashRefs(node.thenBr, refs); collectHashRefs(node.elseBr, refs) }
            is WriteLocalIR -> collectHashRefs(node.value, refs)
            is InlineBinaryOpIR -> { collectHashRefs(node.left, refs); collectHashRefs(node.right, refs) }
            is SpecializedCallIR -> { node.args.forEach { collectHashRefs(it, refs) } }
            is InterpolatedStringIR -> {
                for (p in node.parts) if (p is StringPartIR.Expr) collectHashRefs(p.node, refs)
            }
            is MakeSeqIR -> {
                for (e in node.elements) when (e) {
                    is SeqElementIR.Regular -> collectHashRefs(e.node, refs)
                    is SeqElementIR.Spread -> collectHashRefs(e.node, refs)
                }
            }
            is SeqGetIR -> { collectHashRefs(node.seq, refs); collectHashRefs(node.index, refs) }
            is DictMethodCallIR -> collectHashRefs(node.arg, refs)
            // ReadGlobalByHash{,Fn}IR carry a Hash directly — feed it into the
            // dep graph. EffectBindingIR is a runtime-injected effect-handler
            // binding (`scope`/`resume`/`abort`); not a global, so no hash ref.
            is ReadGlobalByHashIR -> refs.add(node.hash)
            is ReadGlobalFnByHashIR -> refs.add(node.hash)
            is EffectBindingIR -> {}
            else -> {} // leaf nodes
        }
    }

    val preloweredPerformerRecords: List<Array<String>>
    val moduleLoader: ModuleLoader
    val importResolver: ImportResolver

    init {
        val initStart = System.nanoTime()
        val projectRoot = Paths.get(System.getProperty("mezze.project.root", "."))

        // StdlibPrecompiler sets -Dmezze.stdlib.force-recompile=1 to
        // keep stdlibTypedModules/loadedModules for writing seed file rows.
        val forceRecompile = System.getProperty("mezze.stdlib.force-recompile") == "1"
        val fullCache = if (forceRecompile) null
            else tryLoadFromSnapshot() ?: tryLoadFullFromStore() ?: tryLoadFullFromSqlite()

        if (fullCache != null) {
            preludeImportContext = fullCache.importContext
            compiledPrelude = CompiledModuleInterface.fromImportContext(preludeImportContext)
            preloweredFunctions = fullCache.functions
            preloweredPerformerRecords = fullCache.performers
            stdlibDependencyGraph = fullCache.dependencyGraph
            stdlibAbilityImpls = fullCache.abilityImpls
            stdlibDeclHashes = fullCache.declHashes
            stdlibModuleHashes = fullCache.moduleHashes
            // #415: honor the snapshot's typedModules so mono can see
            // stdlib decls in the fast-load path. Old snapshots default
            // to an empty map, preserving the pre-#415 behavior.
            stdlibTypedModules = fullCache.typedModules
            snapshotBacked = fullCache.typedModules === StdlibSnapshotData.typedModules
            loadedModules = emptyMap()
            // Every stdlib module, checked: an import of one is a cache hit
            // (its identity still has to match) rather than a check from source.
            for (m in fullCache.modules) {
                val typed = stdlibTypedModules[m.typedModule] ?: continue
                ModuleTypeChecker.preloadIntoGlobalCache(m.modulePath, m.toResult(typed))
            }
            // The snapshot's modules are known by path and read when an import asks
            // for one — not all of them at start, which was most of a check's start-up.
            for (e in fullCache.snapshotModules) {
                ModuleTypeChecker.preloadLazily(e.path) { StdlibSnapshotData.moduleResult(e) }
            }
            ModuleTypeChecker.preloadLazyHeaders(fullCache.snapshotHeaders)
            // Re-derive dict methods where the source does not store them; read on first use.
            val dictSource = fullCache.dictMethods
            preloweredDictMethods = DeferredMap(lazy { dictSource.ifEmpty { prescanDictMethodsFromModules(stdlibTypedModules) } })

            moduleLoader = ModuleLoader.fromPath(projectRoot.toString())
            val tc = TypeChecker()
            val mtc = ModuleTypeChecker.withContextAndResolver(tc.parentContext, moduleLoader.getResolver())
            importResolver = ImportResolver(moduleLoader, mtc)

            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                val ms = (System.nanoTime() - initStart) / 1_000_000
                "[PrecompiledStdlib] Loaded from stdlib.sqlite: ${fullCache.functions.size} functions, ${fullCache.abilityImpls.size} ability impls (${ms}ms)"
            }
        } else {
            val tc = TypeChecker()
            moduleLoader = ModuleLoader.fromPath(projectRoot.toString())
            val moduleTypeChecker = ModuleTypeChecker.withContextAndResolver(
                tc.parentContext,
                moduleLoader.getResolver()
            )
            importResolver = ImportResolver(moduleLoader, moduleTypeChecker)

            preludeImportContext = tc.loadPreludeModulesPublic(importResolver)
            loadedModules = tc.getCachedPreludeLoadedModules() ?: emptyMap()
            // Every stdlib module's effects and abilities, known by name as the snapshot's headers make
            // them known (see the branch above): read from source, nothing checked. Without them a
            // JVM with no snapshot — every :typechecker test — knew only those of the modules something
            // had happened to check, and the same program read otherwise than under `mez check`:
            // `return { val = a }` was not offered `Return`'s operation, and `Return.return` with no
            // import was an undefined variable rather than an effect not imported.
            ModuleTypeChecker.preloadLazyHeaders(sourceHeaders(moduleLoader.getResolver()))
            compiledPrelude = CompiledModuleInterface.fromImportContext(preludeImportContext)

            val cached = tryLoadTypedModulesFromResource()
            if (cached != null) {
                stdlibTypedModules = cached
            } else {
                val byHash = mutableMapOf<Hash, TypedAstModule>()
                for ((_, wrapper) in loadedModules) {
                    val typedMod = wrapper.typedModule
                    if (typedMod != null) byHash[typedMod.hash] = typedMod
                }
                stdlibTypedModules = byHash
            }

            val preloaded = tryLoadPreloweredFromStore() ?: tryLoadPreloweredFromSqlite()
            if (preloaded != null) {
                preloweredFunctions = preloaded.functions
                preloweredPerformerRecords = preloaded.performers
                stdlibDependencyGraph = preloaded.dependencyGraph
                // Re-derive dict methods from typed modules when loading from cache.
                // The cache format doesn't store dict methods, so we prescan here.
                preloweredDictMethods = prescanDictMethodsFromModules(stdlibTypedModules)
            } else {
                // The WHOLE stdlib is lowered into the snapshot, not only what the
                // prelude reaches. Until 2026-11-17 that reachable set was ~20 of 79
                // modules: `codec/query`, `codec/json`, `db`, `polyglot/jvm` and the
                // rest were lowered inside each USER program instead, so a lowering
                // that misbehaved only in stdlib mode (`from_query`'s `.decode`
                // falling to a field read with no derived decoder in scope) had
                // never once run here. Typecheck everything first; the lowering
                // loop below then sees every module.
                val timings = LinkedHashMap<String, Long>()
                var phaseStart = System.nanoTime()
                fun phase(name: String) {
                    val now = System.nanoTime(); timings[name] = (now - phaseStart) / 1_000_000; phaseStart = now
                }
                timings["prelude"] = (phaseStart - initStart) / 1_000_000
                // Only when BUILDING the snapshot (StdlibPrecompiler sets
                // force-recompile). A dev or test JVM that compiles the stdlib from
                // source keeps the prelude-reachable set: the whole stdlib cost it
                // ~4 s per JVM start (3.2 s -> 7.3 s, measured), which the LSP suite
                // paid once per class and timed out on. What ships is the snapshot.
                if (forceRecompile) typeCheckEveryStdlibModule(moduleLoader, moduleTypeChecker)
                phase("typecheck-all")
                val allModulesForPrelower = HashMap<Hash, TypedAstModule>(stdlibTypedModules)
                for ((_, cachedMod) in ModuleTypeChecker.getAllCachedModules()) {
                    val stdlibModule = cachedMod.typedModule
                    if (stdlibModule != null && stdlibModule.hash !in allModulesForPrelower) {
                        allModulesForPrelower[stdlibModule.hash] = stdlibModule
                    }
                }
                // The shipped typed-module set IS the lowered set, so the derived
                // tables below (`stdlibAbilityImpls`, `stdlibDeclHashes`,
                // `stdlibModuleHashes`) describe the same modules the snapshot
                // carries IR for — the fast-load path already had it this way.
                if (forceRecompile) stdlibTypedModules = allModulesForPrelower

                val preFunctions = mutableMapOf<Hash, FunctionIR>()
                val prePerformers = mutableListOf<Array<String>>()
                // ONE dictionary-requirement table, complete before any body is
                // lowered, shared read-only by every per-module compiler. A
                // function's parameters are `params + sorted dict params`, and a
                // scalar-ABI call site in module A names module B's callee
                // parameters from A's own table — so every compiler must hold the
                // same answer for the same hash, which only a table computed to a
                // fixpoint over ALL modules guarantees. The old loop grew the table
                // as it went, so the answer depended on module order (S-17).
                val preDictMethods = prescanDictMethodsToFixpoint(allModulesForPrelower)
                phase("dict-prescan-fixpoint")
                val allAbilityImpls = allModulesForPrelower.values.flatMap { it.abilityImpls }
                val allAbilityOpNames = abilityOpNamesOf(allModulesForPrelower.values)
                // Requirements the compile itself discovers (constrained local
                // lambdas), on top of the seed — what user-code compilation reads.
                val discoveredDictMethods = preDictMethods.toMutableMap()
                val loweredBy = HashMap<Hash, String>()
                val collisions = mutableListOf<String>()
                val dictDrift = mutableListOf<String>()
                // A constrained value is lowered where its uses are; this lowering has none to ask.
                for ((_, typedMod) in allModulesForPrelower) com.mezze.language.typechecker.compiler.ConstrainedValues.refusePrecompiled(typedMod, typedMod.path)
                // Every stdlib lambda's hash, so a reference to a zero-argument function is read as the function,
                // not auto-evaluated as if it were a value thunk (TypedModuleEmitter.setLambdaHashes says why;
                // `async::new = token` handed back a token and `new {}` crashed).
                val stdlibLambdaHashes = allModulesForPrelower.values.flatMap { m ->
                    m.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>().filter { it.isLambda }.map { it.hash }
                }.toSet()
                for ((modHash, typedMod) in allModulesForPrelower) {
                    try {
                        val compiler = TypedASTCompiler(
                            abilityImpls = allAbilityImpls,
                            abilityOpNames = allAbilityOpNames,
                            preloweredDictMethods = preDictMethods,
                        )
                        compiler.setLambdaHashes(stdlibLambdaHashes)
                        // Each impl op is lowered ONCE, by the module that declares
                        // the impl, in that module's context. `abilityImpls` is still
                        // every module's impls — that is the resolution index — but
                        // only the owner compiles its ops. Before this every module's
                        // compiler lowered EVERY impl op and `putIfAbsent` kept the
                        // first one in: 1152 same-hash/different-IR pairs measured on
                        // main (record-ABI calls into other modules' helpers, no
                        // native inlining, and the stdlib-mode `from_query` above).
                        val result = compiler.compile(
                            typedMod,
                            isStdlibCompilation = true,
                            implOpsOwnedBy = typedMod.abilityImpls.mapTo(HashSet()) { it.hash },
                        )
                        for (pr in result.performerRecords) {
                            val arr = mutableListOf(pr.performerHash, pr.effectHash)
                            for (i in pr.operationHashes.indices) {
                                arr.add(pr.operationHashes[i])
                                arr.add(pr.operationNames.getOrElse(i) { "op_$i" })
                            }
                            prePerformers.add(arr.toTypedArray())
                        }
                        val compiledDicts = compiler.getDictMethodsForHash()
                        for (fn in result.functions) {
                            val prev = preFunctions.put(fn.hash, fn)
                            if (prev != null && prev.shapeKey() != fn.shapeKey()) {
                                collisions.add(
                                    "${fn.hash.hex.take(10)} ${fn.qualifiedName}: " +
                                        "${loweredBy[fn.hash]} vs ${typedMod.path}"
                                )
                            }
                            loweredBy[fn.hash] = typedMod.path
                            // A body lowered against more (or fewer) dictionaries than
                            // the shared table says is a parameter list no caller
                            // agrees with — the arg-shift shape.
                            val seeded = preDictMethods[fn.hash]
                            if (seeded != null && seeded != compiledDicts[fn.hash].orEmpty()) {
                                dictDrift.add(
                                    "${fn.hash.hex.take(10)} ${fn.qualifiedName}@${typedMod.path}: " +
                                        "seeded=$seeded compiled=${compiledDicts[fn.hash].orEmpty()}"
                                )
                            }
                        }
                        for ((h, methods) in compiledDicts) {
                            discoveredDictMethods.merge(h, methods) { a, b -> a + b }
                        }
                    } catch (e: Exception) {
                        // Stdlib lowering failures are not "best-effort": they mean a
                        // stdlib function won't be available at runtime, manifesting
                        // as bizarre missing-binding errors in user code. Emit a loud
                        // diagnostic. Don't throw — the prelude init must still
                        // produce *some* state for downstream consumers (#308).
                        System.err.println(
                            "[PrecompiledStdlib] WARNING: failed to lower stdlib module " +
                            "${modHash.hex.take(8)} (${typedMod.path}): " +
                            "${e.javaClass.simpleName}: ${e.message}"
                        )
                    }
                }
                // Both lists are expected EMPTY. Each is a snapshot that would run
                // different code depending on which module was lowered first.
                if (collisions.isNotEmpty()) {
                    System.err.println(
                        "[PrecompiledStdlib] WARNING: ${collisions.size} hash(es) lowered to " +
                            "different IR by two modules:\n  " + collisions.joinToString("\n  ")
                    )
                }
                if (dictDrift.isNotEmpty()) {
                    System.err.println(
                        "[PrecompiledStdlib] WARNING: ${dictDrift.size} function(s) lowered against " +
                            "dictionaries other than the shared table's:\n  " + dictDrift.joinToString("\n  ")
                    )
                }
                phase("lower")
                preloweredFunctions = preFunctions
                preloweredPerformerRecords = prePerformers
                preloweredDictMethods = discoveredDictMethods
                buildDependencyGraph()
                phase("dep-graph")
                phaseTimings = timings
            }

            stdlibAbilityImpls = stdlibTypedModules.values.flatMap { it.abilityImpls }
            val declHashes = mutableSetOf<Hash>()
            for ((_, stdlibModule) in stdlibTypedModules) {
                for (d in stdlibModule.decls) {
                    if (d is TypedLetDecl) declHashes.add(d.hash)
                }
            }
            stdlibDeclHashes = declHashes
            stdlibModuleHashes = stdlibTypedModules.keys.toSet()

            // Keep BOTH shapes around so
            // build-time tooling (StdlibPrecompiler / slice C seeding) can
            // walk decls and emit proper v7 rows (filePath + sourceHash live
            // on the v1 wrapper). Runtime memory cost is bounded by stdlib
            // size (~8 MB); cheaper than re-parsing + re-typechecking.

            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                val ms = (System.nanoTime() - initStart) / 1_000_000
                "[PrecompiledStdlib] Compiled from source: ${preloweredFunctions.size} functions (${ms}ms)"
            }
        }

        // Publish the runtime-only view so :interpreter can read it
        // without depending on this object. Covers all populating
        // branches (snapshot fast-path, store/sqlite preloaded, full
        // compile). StdlibRuntimeData may already have loaded the same
        // data from its own snapshot resource — install() overwrites
        // either way, last-writer-wins; the data is the same.
        StdlibRuntimeData.install(
            preloweredFunctions = preloweredFunctions,
            preloweredPerformerRecords = preloweredPerformerRecords,
            dependencyGraph = stdlibDependencyGraph,
        )
        com.mezze.language.ast.TypeVar.leaveNumbering(numberingBefore)
    }

    /**
     * Lightweight prescan of stdlib typed modules to discover which functions
     * need dictionary params (e.g. `__dict_lt`). Runs the TypedASTCompiler's
     * prescan for each module, collecting the hash → methods map. Does NOT
     * compile function bodies — only the prescan step runs.
     */
    /** Every ability declared across [modules], keyed by content hash, mapped to
     *  its operation names. The declarations are the authority on what an ability's
     *  operations are — impls only cover the abilities someone implemented. */
    private fun abilityOpNamesOf(modules: Collection<TypedAstModule>): Map<Hash, Set<String>> =
        buildMap {
            for (m in modules) {
                for (decl in m.abilityDecls) put(decl.hash, decl.operations.mapTo(HashSet()) { it.name })
            }
        }

    private fun prescanDictMethodsFromModules(
        modules: Map<Hash, TypedAstModule>,
        seed: Map<Hash, Set<String>> = emptyMap(),
    ): Map<Hash, Set<String>> {
        if (modules.isEmpty()) return emptyMap()
        val allAbilityImpls = modules.values.flatMap { it.abilityImpls }
        val allAbilityOpNames = abilityOpNamesOf(modules.values)
        val result = mutableMapOf<Hash, Set<String>>()
        // NOT wrapped in a "best-effort — non-fatal" catch. A prescan that crashes
        // for one module silently leaves that module's functions with no dictionary
        // methods recorded, which is a WRONG answer downstream (a dict param that
        // should exist does not), not a missing one. Measured at zero firings.
        for ((_, typedMod) in modules) {
            val compiler = TypedASTCompiler(
                abilityImpls = allAbilityImpls,
                abilityOpNames = allAbilityOpNames,
                preloweredDictMethods = seed,
            )
            compiler.prescanOnly(typedMod)
            // UNION, not last-writer: two modules' prescans may each know a
            // different part of one hash's requirement (the owner's body scan,
            // a caller's transitive propagation), and dropping either is the
            // dict-param mismatch this table exists to prevent.
            for ((h, methods) in compiler.getDictMethodsForHash()) {
                result.merge(h, methods) { a, b -> a + b }
            }
        }
        return result
    }

    /** [prescanDictMethodsFromModules] re-seeded with its own answer until it
     *  stops changing. The table only grows (bounded by functions × operation
     *  names), so this terminates; the cap is the anti-hang guard that turns a
     *  violated invariant into a loud failure instead of a hang. */
    private fun prescanDictMethodsToFixpoint(modules: Map<Hash, TypedAstModule>): Map<Hash, Set<String>> {
        var seed: Map<Hash, Set<String>> = emptyMap()
        repeat(16) {
            val next = prescanDictMethodsFromModules(modules, seed)
            if (next == seed) return next
            seed = next
        }
        error("Compiler internal error: stdlib dictionary prescan did not converge in 16 rounds")
    }

    /**
     * Typecheck every module `std/MANIFEST.txt` lists — the same list
     * [StdlibIdentities] stamps from — so the lowering that follows sees the
     * whole stdlib and not only what the prelude happens to reach. `_`-prefixed
     * files are the prelude's own and already loaded.
     *
     * A module that fails to LOAD is a broken stdlib file: it fails again at
     * every user import, or worse hands ability resolution a malformed AST
     * (#512). It is never "best effort" — fail here, loudly.
     */
    /** Every stdlib module's typed form, typechecking the ones not yet loaded —
     *  for checks that must see the whole stdlib in a JVM that did not build it. */
    fun everyStdlibTypedModule(): Collection<TypedAstModule> {
        typeCheckEveryStdlibModule(moduleLoader, ModuleTypeChecker.withContextAndResolver(TypeChecker().parentContext, moduleLoader.getResolver()))
        val all = HashMap<Hash, TypedAstModule>(stdlibTypedModules)
        for ((_, m) in ModuleTypeChecker.getAllCachedModules()) m.typedModule?.let { all.putIfAbsent(it.hash, it) }
        return all.values
    }

    /**
     * The effect and ability declarations of every stdlib module, stamped, as read from its source:
     * what the snapshot carries as its headers ([StdlibSnapshotData.headers]), for a process that has
     * no snapshot. Resolving a module parses and stamps it; nothing is typechecked.
     */
    private fun sourceHeaders(resolver: ModuleResolver): List<com.mezze.language.parsedast.ParsedDecl> {
        val manifest = PrecompiledStdlib::class.java.classLoader.getResourceAsStream("std/MANIFEST.txt")
            ?.bufferedReader()?.use { it.readLines() }
            ?: error("Compiler internal error: std/MANIFEST.txt is not on the classpath — rebuild :stdlib")
        return manifest.filter { it.isNotBlank() && !it.substringAfterLast('/').startsWith("_") }.flatMap { file ->
            val path = ModulePath(file.removeSuffix(".mz").split('/'))
            resolver.resolveModule(path).parsedModule?.decls.orEmpty().filter {
                it is com.mezze.language.parsedast.ParsedEffectDecl || it is com.mezze.language.parsedast.ParsedAbilityDecl
            }
        }
    }

    private fun typeCheckEveryStdlibModule(loader: ModuleLoader, checker: ModuleTypeChecker) {
        val manifest = PrecompiledStdlib::class.java.classLoader.getResourceAsStream("std/MANIFEST.txt")
            ?.bufferedReader()?.use { it.readLines() }
            ?: error("Compiler internal error: std/MANIFEST.txt is not on the classpath — rebuild :stdlib")
        for (file in manifest) {
            if (file.isBlank() || file.substringAfterLast('/').startsWith("_")) continue
            val path = com.mezze.language.ast.ModulePath(file.removeSuffix(".mz").split('/'))
            val loaded = loader.loadModuleWithDependencies(path)
            if (loaded is ModuleLoadResult.Success) {
                // A module that fails to TYPECHECK must fail the build the same
                // way: lowering skips what did not check, so the snapshot ships
                // without it and the first user import pays. MEASURED: an
                // `http_client` with six type errors "compiled" to a snapshot of
                // 3806 functions instead of 3879, with no word said.
                val checked = checker.typeCheckModule(loaded.module)
                if (checked is ModuleTypeCheckResult.Failure) {
                    val msg = checked.errors.joinToString("\n  ") { "${it.modulePath}: ${it.message}" }
                    error("Stdlib module '$path' does not typecheck:\n  $msg")
                }
            } else if (loaded is ModuleLoadResult.Failure) {
                val msg = loaded.errors.joinToString("; ") { it.message ?: it.javaClass.simpleName }
                error("Stdlib module '$path' failed to load: $msg")
            }
        }
    }

        @OptIn(ExperimentalSerializationApi::class)
    private fun tryLoadTypedModulesFromResource(): Map<Hash, TypedAstModule>? {
        return try {
            val stream = PrecompiledStdlib::class.java.classLoader
                .getResourceAsStream(STDLIB_MODULES_RESOURCE) ?: return null
            val bytes = stream.readAllBytes()
            val moduleList: List<TypedAstModule> = cbor.decodeFromByteArray(bytes)
            moduleList.associateBy { it.hash }
        } catch (e: Exception) {
            // Resource is present but couldn't be deserialized. Almost always
            // means a serialized-shape mismatch between the build that
            // produced stdlib.cbor and the build now running — surface it
            // under MEZZE_DEBUG to expedite diagnosis. Falling through to
            // slow path is the right runtime behavior; the warning is
            // forensic. (#308)
            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] $STDLIB_MODULES_RESOURCE present but failed to deserialize: " +
                "${e.javaClass.simpleName}: ${e.message}. Falling back to slow path."
            }
            null
        }
    }

            private fun loadDepGraphFromStore(
        s: MezzeStore,
        functions: Map<Hash, FunctionIR>
    ): Map<Hash, Set<Hash>> {
        val graph = mutableMapOf<Hash, Set<Hash>>()

        // From the EDGES table. This used to read `metadata` keys of the form
        // `deps:<hash>` whose values were `;`-joined hashes — the call graph as
        // delimited strings in a key-value table, while the purpose-built `edges`
        // table held only IMPLEMENTS rows. Same fact, one place now.
        val callEdges = s.getAllEdges(setOf(com.mezze.language.store.EdgeKind.CALLS))
        if (callEdges.isNotEmpty()) {
            for ((from, to) in callEdges.groupBy { it.fromHash }) {
                graph[from] = to.map { it.toHash }.toSet()
            }
            return graph
        }
        // No edges recorded — recompute from the IR bodies. A real fallback: a store
        // written before edges were populated still has to load.
        for ((hash, fn) in functions) {
            val refs = mutableSetOf<Hash>()
            collectHashRefs(fn.body, refs)
            if (refs.isNotEmpty()) graph[hash] = refs
        }
        return graph
    }

        private fun tryLoadFromSnapshot(): FullCacheData? {
        if (!StdlibSnapshotData.present) return null
        val ic = StdlibSnapshotData.importContext ?: return null
        // Every stdlib identity, complete — before anything below asks for one.
        // The native binary ships no stdlib sources to stamp them from.
        StdlibSnapshotData.identities?.let { StdlibIdentities.restore(it) }
        DebugLogger.debug(DebugLogger.Category.Stdlib) {
            "[PrecompiledStdlib] Loaded from StdlibSnapshotData (image heap): " +
            "${StdlibSnapshotData.functions.size} functions"
        }
        return FullCacheData(
            importContext = ic,
            functions = StdlibSnapshotData.functions,
            performers = StdlibSnapshotData.performers,
            dependencyGraph = StdlibSnapshotData.dependencyGraph,
            abilityImpls = StdlibSnapshotData.abilityImpls,
            declHashes = StdlibSnapshotData.declHashes,
            moduleHashes = StdlibSnapshotData.moduleHashes,
            typedModules = StdlibSnapshotData.typedModules,
            dictMethods = StdlibSnapshotData.dictMethods,
            snapshotModules = StdlibSnapshotData.modules,
            snapshotHeaders = StdlibSnapshotData.headers,
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun tryLoadFullFromStore(): FullCacheData? {
        val s = store ?: return null
        return try {
            val version = s.getMetadata("stdlib_version") ?: return null
            if (version != "2") return null

            val preludeB64 = s.getMetadata("prelude_import_context") ?: return null
            val preludeBytes = java.util.Base64.getDecoder().decode(preludeB64)
            val importContext: ModuleImportContext = cbor.decodeFromByteArray(preludeBytes)

            val implB64 = s.getMetadata("stdlib_ability_impls")
            val abilityImpls: List<TypedAbilityImpl> = if (implB64 != null) {
                cbor.decodeFromByteArray(java.util.Base64.getDecoder().decode(implB64))
            } else emptyList()

            val declHashStr = s.getMetadata("stdlib_decl_hashes") ?: ""
            val declHashes: Set<Hash> = if (declHashStr.isNotEmpty()) {
                declHashStr.split(";").map { Hash(it) }.toSet()
            } else emptySet()

            val modHashStr = s.getMetadata("stdlib_module_hashes") ?: ""
            val moduleHashes = if (modHashStr.isNotEmpty()) modHashStr.split(";").map { Hash(it) }.toSet() else emptySet()

            // Load ALL blobs, not just declHashes — internal lambdas/performers/
            // synthetics have no decl but crash at runtime if missing.
            val functions = mutableMapOf<Hash, FunctionIR>()
            val decodeFailures = mutableListOf<Pair<Hash, String>>()
            val allHashes = s.getAllBlobHashes().ifEmpty { (declHashes + moduleHashes).toList() }
            for (h in allHashes) {
                try {
                    val irBytes = s.getIR(h) ?: continue
                    functions[h] = com.mezze.language.store.StoreSerialization.deserializeFunctionIR(irBytes)
                } catch (e: Exception) {
                    decodeFailures.add(h to "${e.javaClass.simpleName}: ${e.message}")
                }
            }

            if (decodeFailures.isNotEmpty()) DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] ${decodeFailures.size} FunctionIR blob(s) failed to decode " +
                "from stdlib store. Examples: " +
                decodeFailures.take(3).joinToString(", ") { (h, msg) -> "${h.hex.take(8)} ($msg)" }
            }

            val performerStr = s.getMetadata("performer_records") ?: ""
            val performers = if (performerStr.isNotEmpty()) {
                performerStr.split(";").map { it.split(",").toTypedArray() }
            } else emptyList()

            val depGraph = loadDepGraphFromStore(s, functions)

            // #440 Day 7 (Mono Gap A): read stdlib TypedModules from the
            // store so mono can see stdlib decls. Without this, the sqlite
            // fast path silently seeded mono with an empty map, blocking
            // HOF specialization across stdlib calls (fold, map, filter).
            // Walk the same shape as tryLoadPreloweredFromStore.
            val typedModules = mutableMapOf<Hash, TypedAstModule>()
            var typedModDecodeFailures = 0
            var typedModLastError: String? = null
            for (mod in s.getAllModules()) {
                if (!ModulePathConventions.isStdlib(mod.path)) continue
                val typedBlob = s.getTypedModule(mod.path, mod.sourceHash) ?: continue
                try {
                    val typedModule: TypedAstModule = readStoredTypedModule(typedBlob)
                    typedModules[typedModule.hash] = typedModule
                } catch (e: Exception) {
                    typedModDecodeFailures++
                    typedModLastError = "${mod.path}: ${e.javaClass.simpleName}"
                }
            }
            if (typedModDecodeFailures > 0) DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] tryLoadFullFromStore: $typedModDecodeFailures typed module(s) " +
                "failed to decode. Last: $typedModLastError"
            }

            if (functions.isNotEmpty()) {
                FullCacheData(importContext, functions, performers, depGraph, abilityImpls, declHashes, moduleHashes, typedModules)
            } else null
        } catch (e: Exception) {
            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] Failed to load from store: ${e.message}"
            }
            null
        }
    }

        @OptIn(ExperimentalSerializationApi::class)
    private fun tryLoadPreloweredFromStore(): PreloweredData? {
        val s = store ?: return null
        return try {
            val functions = mutableMapOf<Hash, FunctionIR>()
            var modDecodeFailures = 0
            var irDecodeFailures = 0
            var lastError: String? = null

            for (mod in s.getAllModules()) {
                if (!ModulePathConventions.isStdlib(mod.path)) continue
                val typedBlob = s.getTypedModule(mod.path, mod.sourceHash) ?: continue
                try {
                    val typedModule: TypedAstModule = readStoredTypedModule(typedBlob)
                    for (decl in typedModule.decls) {
                        if (decl is TypedLetDecl) {
                            val irBytes = s.getIR(decl.hash) ?: continue
                            try {
                                functions[decl.hash] = com.mezze.language.store.StoreSerialization.deserializeFunctionIR(irBytes)
                            } catch (e: Exception) {
                                irDecodeFailures++
                                lastError = "IR ${decl.hash.hex.take(8)}: ${e.javaClass.simpleName}"
                            }
                        }
                    }
                } catch (e: Exception) {
                    modDecodeFailures++
                    lastError = "module ${mod.path}: ${e.javaClass.simpleName}"
                }
            }

            if (modDecodeFailures > 0 || irDecodeFailures > 0) DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] tryLoadPreloweredFromStore: " +
                "$modDecodeFailures module(s) and $irDecodeFailures IR(s) failed to decode. " +
                "Last: $lastError"
            }

            val performerStr = s.getMetadata("performer_records") ?: ""
            val performers = if (performerStr.isNotEmpty()) {
                performerStr.split(";").map { it.split(",").toTypedArray() }
            } else emptyList()

            val depGraph = loadDepGraphFromStore(s, functions)

            if (functions.isNotEmpty()) PreloweredData(functions, performers, depGraph) else null
        } catch (e: Exception) {
            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] tryLoadPreloweredFromStore failed: " +
                "${e.javaClass.simpleName}: ${e.message}"
            }
            null
        }
    }

    // Uses MezzeStoreOpener SPI (#168: reflection broke native-image)
    private fun openStdlibResourceAsStore(): MezzeStore? {
        val opener = MezzeStoreOpener.current() ?: return null
        return try {
            val stream = PrecompiledStdlib::class.java.classLoader
                .getResourceAsStream(STDLIB_SQLITE_RESOURCE) ?: return null
            val tempFile = java.io.File.createTempFile("mezze-stdlib", ".sqlite")
            tempFile.deleteOnExit()
            tempFile.writeBytes(stream.readAllBytes())
            opener.openReadOnly(tempFile)
        } catch (e: Exception) {
            DebugLogger.debug(DebugLogger.Category.Stdlib) {
                "[PrecompiledStdlib] Failed to open stdlib.sqlite resource as store: " +
                "${e.javaClass.simpleName}: ${e.message}"
            }
            null
        }
    }

        private fun tryLoadFullFromSqlite(): FullCacheData? {
        val s = openStdlibResourceAsStore() ?: return null
        return try {
            val previous = store
            store = s
            try {
                tryLoadFullFromStore()
            } finally {
                store = previous
            }
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

        private fun tryLoadPreloweredFromSqlite(): PreloweredData? {
        val s = openStdlibResourceAsStore() ?: return null
        return try {
            val previous = store
            store = s
            try {
                tryLoadPreloweredFromStore()
            } finally {
                store = previous
            }
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private data class FullCacheData(
        val importContext: ModuleImportContext,
        val functions: Map<Hash, FunctionIR>,
        val performers: List<Array<String>>,
        val dependencyGraph: Map<Hash, Set<Hash>>,
        val abilityImpls: List<TypedAbilityImpl>,
        val declHashes: Set<Hash>,
        val moduleHashes: Set<Hash>,
        // #415: TypedModules for mono. Empty on old snapshots (loader-side
        // default) — mono then behaves as before (skips stdlib specialization).
        val typedModules: Map<Hash, TypedAstModule> = emptyMap(),
        /** Every stdlib module as importers read it; empty where the source does not carry them. */
        val modules: List<com.mezze.language.typechecker.module.CachedModule> = emptyList(),
        /** Precomputed dictionary methods; empty where the source does not carry them. */
        val dictMethods: Map<Hash, Set<String>> = emptyMap(),
        /** The snapshot's modules, read when first imported (see [ModuleTypeChecker.preloadLazily]). */
        val snapshotModules: List<SnapshotModuleEntry> = emptyList(),
        val snapshotHeaders: List<com.mezze.language.parsedast.ParsedDecl> = emptyList(),
    )

    private data class PreloweredData(
        val functions: Map<Hash, FunctionIR>,
        val performers: List<Array<String>>,
        val dependencyGraph: Map<Hash, Set<Hash>>
    )
}
