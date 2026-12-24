package com.mezze.language.typechecker.phase

import com.mezze.language.typechecker.tree.SolvedModule
import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.ast.*
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typechecker.ErrorType
import com.mezze.language.typechecker.PrecompiledDeps
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.codec.CodecGenerator
import com.mezze.language.typechecker.compiler.TypedASTCompiler
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.tree.EntryFunctionBuilder
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typechecker.module.ModuleTypeChecker
import com.mezze.language.typechecker.module.TypedModuleResult
import com.mezze.language.typechecker.mono.MonoDriver
import com.mezze.language.typechecker.validation.AnonymousConstructorShapeValidator
import com.mezze.language.typedast.*
import com.mezze.language.typedast.TypedModule

internal data class EmitResult(
    val typedModule: TypedModule?,
    val loweredFunctions: List<FunctionIR>?,
    val loweredPerformers: List<Array<String>>,
    /**
     * Emit or lowering crashed on something that is NOT a diagnostic about the
     * program — a compiler bug. It is REPORTED by the caller, and only when the
     * module is otherwise well-typed: emit reads what the solver produced, so a
     * module that already failed to type-check can crash it in a hundred ways
     * that are all downstream of an error we have a precise message for. The
     * decision is the caller's because only the caller knows the complete error
     * list; the post-emit validator has not run yet when this is set.
     *
     * Non-null therefore means: "if nothing else was wrong with this program,
     * this is the bug." First one wins — later crashes are consequences.
     */
    val internalFailure: com.mezze.language.typechecker.TypeCheckError? = null,
)

internal fun emitTypedModuleAndLower(
    parsedModule: ParsedModule,
    module: ParsedModule, // original module (pre-resolution) for type decl scanning
    solved: SolvedModule,
    context: TypingContext,
    buildResult: ContextBuilder.BuildResult,
    importContext: ModuleImportContext?,
    registry: DeclarationRegistry,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    isStdlibModule: Boolean,
    currentModulePath: String?,
    identityNames: com.mezze.language.parsedast.DeclIdentity.NameResolver,
    /** The module's typed tree, as inference built it. */
    typed: TypedModule,
): EmitResult {
    val substitution = solved.substitution
    var emittedTypedModule: TypedModule? = null
    var loweredFns: List<FunctionIR>? = null
    var loweredPerformers: List<Array<String>> = emptyList()
    var internalFailure: com.mezze.language.typechecker.TypeCheckError? = null
    fun recordInternalFailure(phase: String, cause: Exception) {
        if (internalFailure == null) {
            internalFailure = internalEmitFailure("$phase in ${currentModulePath ?: "this module"}", cause)
        }
    }

    emittedTypedModule = markBuildTimeUnits(typed, importContext)

    // #311: anonymous variant constructors must have a single shape per module.
    if (!isStdlibModule && emittedTypedModule != null) {
        validateAnonymousConstructorShapes(module, importContext, emittedTypedModule!!)
    }

    // The typed module is what checking found, and nothing else: what is kept for it is the same whether
    // or not the program is then lowered — one entry, under one key, written by the check. Lowering adds
    // what only it reads (each `from_json` call's decoder) to the copy it lowers.
    if (!isStdlibModule && emittedTypedModule != null && com.mezze.language.typechecker.Lowering.wanted()) try {
        // Per-call-site decoder wiring: `from_json` keeps a bare-var target through
        // solving, so codegen can't tell two different-shape decodes apart. Recover
        // each call's concrete target structurally (from usage) and map it to the
        // matching derived decoder's op hash.
        // Entry-point ops (from_json etc.) are DERIVED from impls/lets carrying
        // decode-flavored ability-constraint hashes — those live in imports.
        val importedModulesForDecode = loadedModules.values.mapNotNull { it.typedModule }
        val decodeResult = com.mezze.language.typechecker.tree.DecodeTargetResolver
            .process(emittedTypedModule!!, importedModulesForDecode)
        val toLower = decodeResult.module
        // Cross-module from_json wrapper: also wire `from_json` calls that live in
        // IMPORTED module bodies (a generic wrapper compiled here as an additional
        // module) to THIS module's derived decoder. Keyed by the derived decode
        // impls on the emitted module; a no-op when nothing was derived.
        val derivedDecodeImpls = toLower.abilityImpls
            .filter(com.mezze.language.typechecker.tree.DecodeTargetResolver::isCodecDecodeImpl)
        val importedDecodeOps = com.mezze.language.typechecker.tree.DecodeTargetResolver
            .processImportedCalls(importedModulesForDecode, derivedDecodeImpls)
        val mergedDecodeOpBySite = if (importedDecodeOps.isEmpty()) decodeResult.decodeOpBySite
            else decodeResult.decodeOpBySite + importedDecodeOps
        val compileResult = compileModule(
            toLower, loadedModules, substitution, mergedDecodeOpBySite,
            solved.callFunctionTypes,
        )
        loweredFns = compileResult.functions
        loweredPerformers = compileResult.performerRecords
    } catch (e: com.mezze.language.typechecker.TypeCheckError) {
        // As above: a diagnostic propagates unchanged.
        throw e
    } catch (e: Exception) {
        recordInternalFailure("lowering to IR", e)
    }

    return EmitResult(emittedTypedModule, loweredFns, loweredPerformers, internalFailure)
}

/**
 * Mark what runs during the build: every question whose `Comptime` is answered
 * by `ComptimeEval` ([com.mezze.language.typechecker.comptime.BuildTimeUnits]).
 * Handlers and asking functions in reach are the imported ones plus this
 * module's own.
 */
private fun markBuildTimeUnits(module: TypedModule, importContext: ModuleImportContext?): TypedModule {
    val known = com.mezze.language.typechecker.comptime.CompileTimePerformers.Found(
        importContext?.compileTimePerformers.orEmpty(),
        importContext?.comptimeLeavingPerformers.orEmpty(),
    )
    val local = com.mezze.language.typechecker.comptime.CompileTimePerformers.of(module, known)
    val handlers = com.mezze.language.typechecker.comptime.BuildTimeUnits.Handlers(
        known.compileTime + local.compileTime,
        known.leavesComptime + local.leavesComptime,
    )
    val importedAsking = importContext?.askingFunctions.orEmpty()
    val asking = importedAsking + com.mezze.language.typechecker.comptime.BuildTimeUnits.askingFunctions(
        module.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>(), handlers, importedAsking,
    )
    return com.mezze.language.typechecker.comptime.BuildTimeUnits.mark(module, handlers, asking)
}

/**
 * Build the diagnostic for a failure in emit or lowering that is NOT about the
 * program — a COMPILER BUG. It names the phase and the cause, both of which are
 * still known here and nowhere further downstream.
 *
 * All three call sites used to swallow every non-`TypeCheckError` exception and
 * carry on with a null module. The program then died at the runtime with
 * "TruffleIR not produced by typechecker. typedModule is null" — no location, no
 * cause, and nothing anyone can act on. The detail was printed only under
 * `MEZZE_DEBUG` / `MEZZE_COMPILER_DBG`, which are off for everyone who actually
 * hits the failure, so in practice it was printed nowhere.
 *
 * The cause rides along on the diagnostic so `--verbose` can show the real
 * stack; without `--verbose` the CLI renders the message alone.
 */
private fun internalEmitFailure(phase: String, cause: Exception): com.mezze.language.typechecker.TypeCheckError =
    com.mezze.language.typechecker.TypeCheckError(
        "Internal compiler error while $phase: " +
            "${cause.javaClass.simpleName}: ${cause.message ?: "(no message)"}. " +
            "This is a bug in the compiler, not an error in your program — please " +
            "report it. Re-run with --verbose for the full stack trace.",
        errorType = ErrorType.INTERNAL_ERROR,
        code = ErrorCode.I0003_INTERNAL_EMIT_FAILURE,
        cause = cause,
    )

private fun validateAnonymousConstructorShapes(
    module: ParsedModule,
    importContext: ModuleImportContext?,
    typedModule: TypedModule,
) {
    val declaredCtors = mutableSetOf<String>()
    declaredCtors.addAll(BuiltinTypes.coreVariantConstructors)
    fun collectFromTypeDecl(decl: ParsedTypeDecl) {
        when (val def = decl.definition) {
            is ParsedVariantDef ->
                def.constructors.forEach { declaredCtors.add(it.name) }
            is ParsedNewtypeDef ->
                declaredCtors.add(def.constructor)
            else -> {}
        }
    }
    for (decl in module.decls) {
        if (decl is ParsedTypeDecl) collectFromTypeDecl(decl)
    }
    importContext?.importedTypes?.values?.forEach { collectFromTypeDecl(it) }
    declaredCtors.addAll(PrecompiledStdlib.stdlibConstructorNames)
    AnonymousConstructorShapeValidator
        .validate(typedModule, declaredCtors)
}

private data class CompileResult(
    val functions: List<FunctionIR>,
    val performerRecords: List<Array<String>>,
)

private fun compileModule(
    typedModule: TypedModule,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    substitution: com.mezze.language.typechecker.tree.TypeApply,
    decodeOpBySite: Map<com.mezze.language.parsedast.Loc, com.mezze.language.typedast.Hash> = emptyMap(),
    /** Per-call-site instantiated callee arrows — see `TypedASTCompiler.callSiteArrows`. */
    callSiteArrows: Map<com.mezze.language.parsedast.Loc, com.mezze.language.ast.MezzeType> = emptyMap(),
): CompileResult {
    // Wrapped once OpenRecordConstraints has lowered its declarations (below): the entry function holds their values again.
    var unthunked = typedModule
    DeferredTrace.start()
    // One table of hashes for this lowering and what packs it: each hash its kept rows name is made once.
    com.mezze.language.typedast.HashIntern.open()

    // Every module the program sees, ONCE and in ONE order — by path, never by whether
    // it was checked in this run or read back: lowering reads them first-wins in
    // several places, so the order is part of what it produces, and an edit build
    // must produce what a cold build of the same source does.
    val cachedResults = ModuleTypeChecker.getAllCachedModules()
    // Lowering reads every module's body; a module read back from the store decodes
    // its body when first asked — on every core here, not one at a time below.
    PhaseTiming.phase(null, "bodies") {
        val all = (loadedModules.values + cachedResults.values).filter { !it.bodyRead }
        if (all.size > 1 && com.mezze.language.typechecker.MezzeExecutors.platformThreadsAvailable) all.parallelStream().forEach { it.typedModule }
    }
    val seenModules = PhaseTiming.phase(null, "emit-seen") { (loadedModules.values.asSequence() + cachedResults.values.asSequence()).mapNotNull { it.typedModule }.distinctBy { it.hash }
        // The module being lowered is lowered as itself: an earlier check of it, kept
        // from a previous run, is not one of its imports.
        .filter { it.path != typedModule.path }
        .sortedWith(compareBy({ it.path }, { it.hash.hex })).toList() }

    val allAbilityImpls = mutableListOf<TypedAbilityImpl>()
    allAbilityImpls.addAll(unthunked.abilityImpls)
    allAbilityImpls.addAll(PrecompiledStdlib.stdlibAbilityImpls)
    for (m in seenModules) allAbilityImpls.addAll(m.abilityImpls)

    // Every visible ability's operation names, keyed by the ability's CONTENT HASH
    // — the ability decides what its ops are called, and two abilities sharing an
    // op name are still different abilities. Declarations, not impls: an ability
    // nobody has implemented in this step still has its operations.
    val abilityOpNames = PhaseTiming.phase(null, "emit-opnames") { buildMap {
        val decls = unthunked.abilityDecls.asSequence() +
            PrecompiledStdlib.stdlibTypedModules.values.asSequence().flatMap { it.abilityDecls } +
            seenModules.asSequence().flatMap { it.abilityDecls }
        for (decl in decls) put(decl.hash, decl.operations.mapTo(HashSet()) { it.name })
    } }


    val preludeHashes = mutableSetOf<Hash>()
    preludeHashes.addAll(PrecompiledStdlib.preloweredFunctions.keys)
    preludeHashes.addAll(PrecompiledStdlib.stdlibDeclHashes)
    // #46 read-side: a dependency already compiled into its shared store is a
    // leaf here, exactly like stdlib — its hash in the leaf-set means the loop
    // below (and TypedASTCompiler) serves its IR instead of re-lowering it.
    // Empty unless the CLI populated PrecompiledDeps from the dep stores.
    preludeHashes.addAll(PrecompiledDeps.declHashes)

    val preludeModuleHashes = PrecompiledStdlib.stdlibModuleHashes
    val importedModules = mutableListOf<TypedModule>()
    val importedPerformers = mutableListOf<TypedPerformerDecl>()
    val seenHashes = mutableSetOf<Hash>()
    for (stdlibModule in seenModules) {
        if (stdlibModule.hash in preludeModuleHashes) continue
        if (stdlibModule.hash in seenHashes) continue
        seenHashes.add(stdlibModule.hash)
        importedModules.add(stdlibModule)
        importedPerformers.addAll(stdlibModule.performerDecls)
    }

    // Each imported module is kept as checked; its own `from_json` calls are wired to its own derived
    // decoders here, as it is lowered — what checking it as a build once wrote into its typed module.
    for (i in importedModules.indices) {
        val m = importedModules[i]
        if (m.abilityImpls.none(com.mezze.language.typechecker.tree.DecodeTargetResolver::isCodecDecodeImpl)) continue
        importedModules[i] = com.mezze.language.typechecker.tree.DecodeTargetResolver.process(m, importedModules.filter { it !== m }).module
    }

    // A constraint over the record a parameter is dispatches as one over a variable does: lowering's own form.
    val openRecordCalls = HashSet<com.mezze.language.parsedast.Loc>()
    com.mezze.language.typechecker.compiler.OpenRecordConstraints.lowered(listOf(unthunked) + importedModules, openRecordCalls).let { all ->
        unthunked = EntryFunctionBuilder.wrapTopLevel(all[0])
        for (i in importedModules.indices) importedModules[i] = all[i + 1]
    }
    // A constrained value is built as a function taking the dictionaries, and each use calls it: lowering's own form.
    val constrainedValues = PhaseTiming.phase(null, "emit-cv") { com.mezze.language.typechecker.compiler.ConstrainedValues.of(listOf(unthunked) + importedModules + PrecompiledStdlib.stdlibTypedModules.values) }
    val thunkArrows = HashMap<com.mezze.language.parsedast.Loc, com.mezze.language.ast.MezzeType>()
    val wrapped = com.mezze.language.typechecker.compiler.ConstrainedValues.lowered(unthunked, constrainedValues, thunkArrows)
    PhaseTiming.phase(null, "emit-cv-lower") { for (i in importedModules.indices) importedModules[i] = com.mezze.language.typechecker.compiler.ConstrainedValues.lowered(importedModules[i], constrainedValues, thunkArrows) }

    val declIndex = mutableMapOf<Hash, TypedLetDecl>()
    for (d in wrapped.decls) {
        if (d is TypedLetDecl) declIndex[d.hash] = d
    }
    // An imported constrained value is specialised at each use like a local function: its impl is the use's type's.
    for (m in importedModules) for (d in m.decls) if (d is TypedLetDecl && d.hash in constrainedValues) declIndex.putIfAbsent(d.hash, d)
    val stdlibModulesForMono = PrecompiledStdlib.stdlibTypedModules.values.toList()
    // BUG B / #333: collect declared record-type field shapes from the UN-wrapped
    // modules (wrapTopLevel strips TypedTypeDecls from `wrapped`) so mono can
    // structurally recover an identity-less record receiver's nominal impl.
    val emitShapes = PhaseTiming.begin()
    val recordShapesForMono = HashMap<com.mezze.language.typedast.Hash, Map<String, com.mezze.language.ast.MezzeType>>()
    for (m in (listOf(typedModule) + importedModules + stdlibModulesForMono)) {
        for (d in m.decls) {
            if (d is com.mezze.language.typedast.TypedTypeDecl) {
                val def = d.definition
                if (def is com.mezze.language.typedast.TypedRecordDef) {
                    recordShapesForMono.putIfAbsent(d.hash, def.fields)
                }
            }
        }
    }
    // Declared GENERIC shapes by name — `Box 'a` → (['a], {v: 'a}) — so mono can
    // open an impl target like `Box 'a` against a receiver that arrived expanded
    // (`RecordType{v: P}`) and bind `'a = P` through the instance head.
    val declShapesForMono = HashMap<String, Pair<List<String>, com.mezze.language.ast.MezzeType>>()
    for (m in (listOf(typedModule) + importedModules + stdlibModulesForMono)) {
        for (d in m.decls) {
            if (d is com.mezze.language.typedast.TypedTypeDecl) {
                val params = d.typeParams.map { it.name }
                val identity = com.mezze.language.ast.TypeIdentity.declared(d.name, d.hash)
                when (val def = d.definition) {
                    is com.mezze.language.typedast.TypedRecordDef ->
                        declShapesForMono.putIfAbsent(d.name, params to com.mezze.language.ast.MezzeType.RecordType(def.fields, identity = identity))
                    is com.mezze.language.typedast.TypedVariantDef ->
                        declShapesForMono.putIfAbsent(d.name, params to com.mezze.language.ast.MezzeType.VariantType(def.constructors, identity = identity))
                    is com.mezze.language.typedast.TypedNewtypeDef, is com.mezze.language.typedast.TypedAliasDef -> Unit
                }
            }
        }
    }
    PhaseTiming.end(null, "emit-shapes", emitShapes)
    // ONE decision about what counts as a usable per-site arrow, for both
    // consumers. Only a FULLY resolved arrow is kept: `holdsTypeVar` walks a
    // FunctionType's ability constraints too, so one whose constraint operand is
    // still open says no more than the scheme does.
    val resolvedCallSiteArrows: Map<com.mezze.language.parsedast.Loc, com.mezze.language.ast.MezzeType.FunctionType> = PhaseTiming.phase(null, "emit-arrows") {
        (if (thunkArrows.isEmpty()) callSiteArrows else callSiteArrows + thunkArrows).mapNotNull { (loc, ty) ->
            // A call of a function over an open record with an ability: its own types say what the record is (OpenRecordConstraints).
            if (loc in openRecordCalls) return@mapNotNull null
            val applied = substitution.apply(ty)
            if (applied is com.mezze.language.ast.MezzeType.FunctionType &&
                !applied.holdsTypeVar()
            ) loc to applied else null
        }.toMap() }
    // What mono's seed walk and the dictionary prescan work out of each imported module,
    // kept in the project store: read back for a module the edit did not reach.
    val store = com.mezze.language.typechecker.ModuleResolver.cacheStore?.value
    val sourceOfFile: (String) -> Pair<Hash, Collection<String>>? = run {
        val known = com.mezze.language.typechecker.ModuleResolver.snapshotUnread(com.mezze.language.typechecker.World.DEFAULT)
            .filterKeys { !com.mezze.language.ast.ModulePathConventions.isStdlib(it) }
        // By the name a module's Locs give its file (ModuleResolver.sourceName), not where it is on disk.
        val byFile = known.values.associateBy { com.mezze.language.typechecker.ModuleResolver.sourceName(it.filePath) }
        val fileOfPath = known.mapValues { com.mezze.language.typechecker.ModuleResolver.sourceName(it.value.filePath) };
        { file: String ->
            byFile[file]?.let { m ->
                val src = m.sourceHash ?: return@let null
                src to (m.dependencies.map { it.modulePath } + m.stampedAgainst.keys).mapNotNull(fileOfPath::get)
            }
        }
    }
    val facts = if (store == null) null else PhaseTiming.phase(null, "facts-open") {
        com.mezze.language.typechecker.compiler.LoweringFacts.open(
            store,
            com.mezze.language.typechecker.compiler.LoweringFacts.World(
                entry = wrapped,
                allModules = listOf(typedModule) + importedModules,
                abilityImpls = typedModule.abilityImpls + importedModules.flatMap { it.abilityImpls },
                constrainedValues = constrainedValues.keys,
                depDeclHashes = PrecompiledDeps.declHashes,
            ),
            importedModules,
            moduleOf = { file -> sourceOfFile(file)?.first },
            siteTables = listOf(decodeOpBySite, resolvedCallSiteArrows),
            // A module wired to derived decoders is lowered as the program around it decides.
            skip = { m -> m.abilityImpls.any(com.mezze.language.typechecker.tree.DecodeTargetResolver::isCodecDecodeImpl) },
        )
    }
    val monoResult = PhaseTiming.phase(null, "lower-mono") { MonoDriver.run(
        entry = wrapped,
        imported = importedModules,
        resolutionOnly = stdlibModulesForMono,
        recordShapes = recordShapesForMono,
        callSiteArrows = resolvedCallSiteArrows,
        declShapes = declShapesForMono,
        seedsOf = facts?.let { f -> { m, compute -> f.seeds(m, compute) } },
    ) }

    // Neither table is wrapped in a catch that substitutes an empty map: an empty
    // stdlib table does not degrade, it silently re-lowers the whole prelude and
    // loses the dict methods the prescan recorded. Measured at zero firings.
    // Not copied when there is no dependency IR: the standard library's map decodes a
    // function when it is read, and a copy reads (decodes) all of them — 116 MB.
    val stdlibFns = if (PrecompiledDeps.preloweredFunctions.isEmpty()) PrecompiledStdlib.preloweredFunctions
        else PrecompiledStdlib.preloweredFunctions + PrecompiledDeps.preloweredFunctions  // #46: serve cached dep IR, don't re-lower
    val stdlibDictMethods = PrecompiledStdlib.preloweredDictMethods
    // Non-lambda stdlib lets (`pub let toggle_bool = toggle`) are prelowered as
    // thunks; the compiler must know them to keep their call sites off
    // CallDirect — see `TypedASTCompiler.preloweredThunkHashes`.
    val stdlibThunkHashes = PhaseTiming.phase(null, "emit-thunks") { PrecompiledStdlib.stdlibTypedModules.values.asSequence()
        .flatMap { it.decls.asSequence() }
        .filterIsInstance<TypedLetDecl>()
        .filter { !it.isLambda }
        .mapTo(HashSet()) { it.hash } }
    fun newCompiler() = TypedASTCompiler(
        abilityImpls = allAbilityImpls,
        stdlibHashes = preludeHashes,
        monoCallSiteRewrites = monoResult.bySiteLoc,
        monoStripBySiteLoc = monoResult.stripBySiteLoc,
        preloweredFunctions = stdlibFns,
        preloweredDictMethods = stdlibDictMethods,
        preloweredThunkHashes = stdlibThunkHashes,
        substitution = substitution,
        callSiteArrows = resolvedCallSiteArrows,
        decodeOpBySite = decodeOpBySite,
        abilityOpNames = abilityOpNames,
    )

    // #394: declared type NAME → resolved underlying MezzeType, so the
    // PrintType builder can render a nominal `TypeApplication(name)` receiver
    // (newtypes/records/variants/aliases). Collected from the un-wrapped
    // modules (wrapTopLevel strips TypedTypeDecls from `wrapped`).
    // Local declarations first, so one shadows an imported type of the same name
    // rather than the reverse.
    val printTypes = PhaseTiming.phase(null, "emit-printtypes") { com.mezze.language.typechecker.compiler.PrintTypeDefs.forModule(typedModule, importedModules) }
    val fileOrder = (sequenceOf(wrapped) + importedModules.asSequence())
        .flatMap { m -> m.decls.asSequence().filterIsInstance<TypedLetDecl>().map { it.loc.file } }.distinct().toList()
    fun configured(c: TypedASTCompiler) = c.apply {
        setDeclIndex(declIndex)
        // EVERY top-level lambda's hash, imported and stdlib modules too (2026-12-24). `declIndex` holds this
        // module's declarations only, yet imported modules' bodies are lowered here as well: inside one, a
        // reference to a zero-argument function of its own module (`pub let alias = mk`, `mk = {} -> 5`) found no
        // decl, so it was read with the AUTO-EVALUATING form — and a zero-argument function is indistinguishable
        // from a value thunk at run time (its unit parameter is erased), so `alias` held 5 and `alias {}` crashed
        // (`CallIndirect ... [5, ...]`). The stdlib's own `async::new = token` broke the same way.
        setLambdaHashes((listOf(wrapped) + importedModules + stdlibModulesForMono)
            .flatMap { m -> m.decls.filterIsInstance<TypedLetDecl>().filter { it.isLambda }.map { it.hash } }.toSet())
        setPrintTypeDefs(printTypes.defs, printTypes.params, printTypes.byIdentity)
        this.fileOrder = fileOrder
    }
    val compiler = PhaseTiming.phase(null, "emit-compiler") { configured(newCompiler()) }

    // Compile the decls the local-lambda pass produced, not the ones handed to
    // mono: a polymorphic local lambda is monomorphised in place, and the only
    // record of that is this list. See LocalLambdaSpecializer.
    val moduleToCompile = monoResult.entryDecls
        ?.let { wrapped.copy(decls = it) } ?: wrapped

    val specializations = monoResult.specializations.values.toList()
    // Lowering kept in the project store: what this build would lower the same way
    // is read back (see LoweredUnits for what the key covers).
    compiler.loweringFacts = facts
    compiler.units = if (store == null) null else PhaseTiming.phase(null, "units-keys") {
        val keys = PhaseTiming.phase(null, "units-keyall") { com.mezze.language.typechecker.compiler.LoweredUnits.keys(
            com.mezze.language.typechecker.compiler.LoweredUnits.Program(
                imported = importedModules,
                moduleOf = sourceOfFile,
                entry = wrapped,
                // The project's own: the standard library is fixed for this compiler, and
                // which of its modules a run happens to have loaded is not a property of the program.
                abilityImpls = typedModule.abilityImpls + importedModules.flatMap { it.abilityImpls },
                allModules = listOf(typedModule) + importedModules,
                specializations = specializations,
                constrainedValues = constrainedValues.keys,
                siteTables = listOf(monoResult.bySiteLoc, monoResult.stripBySiteLoc, decodeOpBySite, resolvedCallSiteArrows),
                depDeclHashes = PrecompiledDeps.declHashes,
            ),
        ) { h, n -> Hash.computeOpHash(h, n) } }
        PhaseTiming.phase(null, "units-open") { com.mezze.language.typechecker.compiler.LoweredUnits.open(store, keys, stdlibFns) }
    }
    // Final IR kept by the last build of this app: only a build that packs one asks.
    if (store != null && com.mezze.language.typechecker.compiler.FinalPrograms.wanted) {
        compiler.finalPrograms = com.mezze.language.typechecker.compiler.FinalPrograms.open(store, wrapped.path)
    }
    fun lower(c: TypedASTCompiler) = c.compile(
        module = moduleToCompile,
        additionalModules = importedModules,
        additionalPerformers = importedPerformers,
        monoSpecializations = specializations,
    )
    val result = PhaseTiming.phase(null, "lower-compile") { lower(compiler) }
    facts?.let { f ->
        f.keep()
        if (PhaseTiming.on) System.err.println("[facts] reused=${f.hits} computed=${f.misses}")
    }
    compiler.units?.let { units ->
        units.keep()
        if (PhaseTiming.on) System.err.println("[units] reused=${units.hits} keyed=${units.keys.size} kept=${units.found} stale=${units.stale}")
        if (com.mezze.language.typechecker.compiler.LoweredUnits.verifying && units.hits > 0) {
            com.mezze.language.typechecker.compiler.LoweredUnits.verify(result.functions) { lower(configured(newCompiler())).functions }
        }
    }

    val performerRecords = result.performerRecords.map { pr ->
        val arr = mutableListOf(pr.performerHash, pr.effectHash)
        for (i in pr.operationHashes.indices) {
            arr.add(pr.operationHashes[i])
            arr.add(pr.operationNames.getOrElse(i) { "op_$i" })
        }
        arr.toTypedArray()
    }

    DeferredTrace.stop()
    return CompileResult(result.functions, performerRecords)
}

/** `MEZZE_DEFERRED_TRACE=1`: which code decodes a deferred `let` value while lowering, by call path. Measurement only. */
private object DeferredTrace {
    private val on = System.getenv("MEZZE_DEFERRED_TRACE") != null
    private val paths = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    fun start() {
        if (!on) return
        com.mezze.language.typedast.DeferredExprs.observe {
            val frames = Throwable().stackTrace.asSequence()
                .dropWhile { !it.className.endsWith("TypedLetDecl") }.drop(1)
                .filter { it.className.startsWith("com.mezze") }.take(6)
                .joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }
            paths.computeIfAbsent(frames) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        }
    }
    fun stop() {
        if (!on) return
        com.mezze.language.typedast.DeferredExprs.observe(null)
        System.err.println("[deferred] decoded ${paths.values.sumOf { it.get() }}")
        for ((k, v) in paths.entries.sortedByDescending { it.value.get() }.take(25)) System.err.println("[deferred] ${v.get()} $k")
        paths.clear()
    }
}
