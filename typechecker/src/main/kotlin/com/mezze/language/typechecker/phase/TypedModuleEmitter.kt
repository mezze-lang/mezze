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
import com.mezze.language.typechecker.tree.TypedAstBuilder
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

/**
 * What the current core's solver hands the build besides types: the codec and
 * derived impls it registered, and whether a format implements an ability.
 */
interface GeneratedCodecs {
    fun getGeneratedCodecImpls(): Collection<com.mezze.language.typechecker.derive.GeneratedCodecImpl>
    fun implementsAbility(abilityName: String, configType: com.mezze.language.ast.MezzeType): Boolean
}

internal fun emitTypedModuleAndLower(
    parsedModule: ParsedModule,
    module: ParsedModule, // original module (pre-resolution) for type decl scanning
    solved: SolvedModule,
    /** Each binding's inferred type, as the current core's build reads it. */
    constraintTypes: Map<String, com.mezze.language.ast.MezzeType>,
    context: TypingContext,
    buildResult: ContextBuilder.BuildResult,
    importContext: ModuleImportContext?,
    registry: DeclarationRegistry,
    solver: GeneratedCodecs?,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    isStdlibModule: Boolean,
    currentModulePath: String?,
    identityNames: com.mezze.language.parsedast.DeclIdentity.NameResolver,
    /** The new core's typed module: built already, so only what follows the build runs. */
    prebuilt: TypedModule? = null,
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

    if (prebuilt != null) {
        emittedTypedModule = markBuildTimeUnits(prebuilt, importContext)
    } else try {
        val builder = TypedAstBuilder(
            solved = solved,
            constraintTypes = constraintTypes,
            abilityImpls = context.getAllAbilityImpls(),
            registry = registry,
            performerToEffect = buildResult.performerToEffect,
            importContext = importContext,
            identifierContentHashes = context.getContentHashes(),
            implDeclarations = buildResult.implDeclarations,
            identityNames = identityNames,
        )
        val typed = builder.build(parsedModule)

        val codecImpls = solver!!.getGeneratedCodecImpls()
        // Pass the solver's impl-presence predicate so the generator can route a
        // scalar-element sequence through the bulk ScalarSequence fast path when the
        // format implements it, and fall back to the generic Sequence walk otherwise.
        val codecGen = CodecGenerator(registry, implementsAbility = { ability, config ->
            solver.implementsAbility(ability, config)
        })
        val extraImpls = mutableListOf<TypedAbilityImpl>()

        // New codec ability shape (docs/codec/redesign-2026-09.md):
        //   Encode 'config for 'a          — targetTypes = [config, data]
        //   Decode 'config 'a for 'in      — targetTypes = [config, data, in]
        // The primitive-seed pass the old codec used is gone: with the new
        // Tier-3 abilities every derivation is triggered at a concrete call
        // site, and the constraint solver registers all three positional
        // types for us to consume here.
        for (ci in codecImpls) {
            try {
                val abilityHash = registry.resolveAbilityHash(ci.abilityName)
                val parsedImpl = when {
                    WellKnownHashConstants.isEncodeFlavoredCodec(abilityHash) -> {
                        if (ci.targetTypes.size != 2) continue
                        codecGen.generateEncodeImpl(ci.targetTypes[0], ci.targetTypes[1])
                    }
                    WellKnownHashConstants.isDecodeFlavoredCodec(abilityHash) -> {
                        if (ci.targetTypes.size != 3) continue
                        codecGen.generateDecodeImpl(ci.targetTypes[0], ci.targetTypes[1], ci.targetTypes[2])
                    }
                    // Derived Eq for an anonymous record shape (AbilityChecker.registerDerivedShapeImpl).
                    WellKnownHashConstants.isEq(abilityHash) -> {
                        val shape = ci.targetTypes.singleOrNull() as? com.mezze.language.ast.MezzeType.RecordType ?: continue
                        com.mezze.language.typechecker.derive.DerivedImplGenerator.eqImplForShape(shape)
                    }
                    else -> continue
                }
                // Generated here, so stamped here: as the module would resolve its names.
                builder.buildCodecImpl(
                    com.mezze.language.parsedast.DeclIdentity.stampSynthetic(
                        parsedImpl, registry.identityScope(), currentModulePath ?: "",
                    ),
                    extraImpls,
                )
            } catch (e: com.mezze.language.typechecker.TypeCheckError) {
                // A diagnostic is never "this codec simply does not apply" — it is a
                // message written for the person compiling, at a location they can
                // act on. Swallowing one replaces it with silence and a failure much
                // further downstream. See the same split on the two handlers below.
                throw e
            } catch (e: Exception) {
                // "Does not apply to this target" is decided ABOVE, by the `continue`
                // branches — wrong arity, not a codec ability, not a record shape.
                // Anything that reaches here got past all of them and then crashed,
                // which is a compiler failure, not a shrug.
                recordInternalFailure("deriving the ${ci.abilityName} codec impl for ${ci.targetTypes}", e)
            }
        }

        val withImpls = if (extraImpls.isNotEmpty()) {
            typed.copy(abilityImpls = typed.abilityImpls + extraImpls)
        } else {
            typed
        }
        emittedTypedModule = markBuildTimeUnits(withImpls, importContext)
    } catch (e: com.mezze.language.typechecker.TypeCheckError) {
        // A TypeCheckError is a DIAGNOSTIC — a message written for the person
        // compiling, at a location they can act on. It propagates unchanged; the
        // handler below is for everything that is NOT one.
        throw e
    } catch (e: Exception) {
        recordInternalFailure("building the typed AST", e)
    }

    // #311: anonymous variant constructors must have a single shape per module.
    if (!isStdlibModule && emittedTypedModule != null) {
        validateAnonymousConstructorShapes(module, importContext, emittedTypedModule!!)
    }

    if (!isStdlibModule && emittedTypedModule != null && com.mezze.language.typechecker.Lowering.builds()) try {
        // Per-call-site decoder wiring: `from_json` keeps a bare-var target through
        // solving, so codegen can't tell two different-shape decodes apart. Recover
        // each call's concrete target structurally (from usage) and map it to the
        // matching derived decoder's op hash.
        // Entry-point ops (from_json etc.) are DERIVED from impls/lets carrying
        // decode-flavored ability-constraint hashes — those live in imports.
        // The stamped module is what the entry's lowering compiles, so a module
        // checked as an import is stamped too.
        val importedModulesForDecode = loadedModules.values.mapNotNull { it.typedModule }
        val decodeResult = com.mezze.language.typechecker.tree.DecodeTargetResolver
            .process(emittedTypedModule!!, importedModulesForDecode)
        emittedTypedModule = decodeResult.module
        if (com.mezze.language.typechecker.Lowering.wanted()) {
            // Cross-module from_json wrapper: also wire `from_json` calls that live in
            // IMPORTED module bodies (a generic wrapper compiled here as an additional
            // module) to THIS module's derived decoder. Keyed by the derived decode
            // impls on the emitted module; a no-op when nothing was derived.
            val derivedDecodeImpls = emittedTypedModule!!.abilityImpls
                .filter(com.mezze.language.typechecker.tree.DecodeTargetResolver::isCodecDecodeImpl)
            val importedForDecode = loadedModules.values.mapNotNull { it.typedModule }
            val importedDecodeOps = com.mezze.language.typechecker.tree.DecodeTargetResolver
                .processImportedCalls(importedForDecode, derivedDecodeImpls)
            val mergedDecodeOpBySite = if (importedDecodeOps.isEmpty()) decodeResult.decodeOpBySite
                else decodeResult.decodeOpBySite + importedDecodeOps
            val compileResult = compileModule(
                emittedTypedModule!!, loadedModules, substitution, mergedDecodeOpBySite,
                solved.callFunctionTypes,
            )
            loweredFns = compileResult.functions
            loweredPerformers = compileResult.performerRecords
        }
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
    val unthunked = EntryFunctionBuilder.wrapTopLevel(typedModule)

    val allAbilityImpls = mutableListOf<TypedAbilityImpl>()
    allAbilityImpls.addAll(unthunked.abilityImpls)
    allAbilityImpls.addAll(PrecompiledStdlib.stdlibAbilityImpls)
    for ((_, loaded) in loadedModules) {
        val stdlibModule = loaded.typedModule ?: continue
        allAbilityImpls.addAll(stdlibModule.abilityImpls)
    }
    for ((_, cached) in ModuleTypeChecker.getAllCachedModules()) {
        val stdlibModule = cached.typedModule ?: continue
        allAbilityImpls.addAll(stdlibModule.abilityImpls)
    }

    // Every visible ability's operation names, keyed by the ability's CONTENT HASH
    // — the ability decides what its ops are called, and two abilities sharing an
    // op name are still different abilities. Declarations, not impls: an ability
    // nobody has implemented in this step still has its operations.
    val abilityOpNames = buildMap {
        val decls = unthunked.abilityDecls.asSequence() +
            PrecompiledStdlib.stdlibTypedModules.values.asSequence().flatMap { it.abilityDecls } +
            loadedModules.values.asSequence().mapNotNull { it.typedModule }.flatMap { it.abilityDecls } +
            ModuleTypeChecker.getAllCachedModules().values.asSequence()
                .mapNotNull { it.typedModule }.flatMap { it.abilityDecls }
        for (decl in decls) put(decl.hash, decl.operations.mapTo(HashSet()) { it.name })
    }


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
    for ((_, loaded) in loadedModules) {
        val stdlibModule = loaded.typedModule ?: continue
        if (stdlibModule.hash in preludeModuleHashes) continue
        if (stdlibModule.hash in seenHashes) continue
        seenHashes.add(stdlibModule.hash)
        importedModules.add(stdlibModule)
        importedPerformers.addAll(stdlibModule.performerDecls)
    }
    for ((_, cached) in ModuleTypeChecker.getAllCachedModules()) {
        val stdlibModule = cached.typedModule ?: continue
        if (stdlibModule.hash in preludeModuleHashes) continue
        if (stdlibModule.hash in seenHashes) continue
        seenHashes.add(stdlibModule.hash)
        importedModules.add(stdlibModule)
        importedPerformers.addAll(stdlibModule.performerDecls)
    }

    // A constrained value is built as a function taking the dictionaries, and each use calls it: lowering's own form.
    val constrainedValues = com.mezze.language.typechecker.compiler.ConstrainedValues.of(listOf(unthunked) + importedModules + PrecompiledStdlib.stdlibTypedModules.values)
    val thunkArrows = HashMap<com.mezze.language.parsedast.Loc, com.mezze.language.ast.MezzeType>()
    val wrapped = com.mezze.language.typechecker.compiler.ConstrainedValues.lowered(unthunked, constrainedValues, thunkArrows)
    for (i in importedModules.indices) importedModules[i] = com.mezze.language.typechecker.compiler.ConstrainedValues.lowered(importedModules[i], constrainedValues, thunkArrows)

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
    // ONE decision about what counts as a usable per-site arrow, for both
    // consumers. Only a FULLY resolved arrow is kept: `holdsTypeVar` walks a
    // FunctionType's ability constraints too, so one whose constraint operand is
    // still open says no more than the scheme does.
    val resolvedCallSiteArrows: Map<com.mezze.language.parsedast.Loc, com.mezze.language.ast.MezzeType.FunctionType> =
        (if (thunkArrows.isEmpty()) callSiteArrows else callSiteArrows + thunkArrows).mapNotNull { (loc, ty) ->
            val applied = substitution.apply(ty)
            if (applied is com.mezze.language.ast.MezzeType.FunctionType &&
                !applied.holdsTypeVar()
            ) loc to applied else null
        }.toMap()
    val monoResult = PhaseTiming.phase(null, "lower-mono") { MonoDriver.run(
        entry = wrapped,
        imported = importedModules,
        resolutionOnly = stdlibModulesForMono,
        recordShapes = recordShapesForMono,
        callSiteArrows = resolvedCallSiteArrows,
        declShapes = declShapesForMono,
    ) }

    // Neither table is wrapped in a catch that substitutes an empty map: an empty
    // stdlib table does not degrade, it silently re-lowers the whole prelude and
    // loses the dict methods the prescan recorded. Measured at zero firings.
    val stdlibFns = PrecompiledStdlib.preloweredFunctions +
        PrecompiledDeps.preloweredFunctions   // #46: serve cached dep IR, don't re-lower
    val stdlibDictMethods = PrecompiledStdlib.preloweredDictMethods
    // Non-lambda stdlib lets (`pub let toggle_bool = toggle`) are prelowered as
    // thunks; the compiler must know them to keep their call sites off
    // CallDirect — see `TypedASTCompiler.preloweredThunkHashes`.
    val stdlibThunkHashes = PrecompiledStdlib.stdlibTypedModules.values.asSequence()
        .flatMap { it.decls.asSequence() }
        .filterIsInstance<TypedLetDecl>()
        .filter { it.value !is TypedLambda }
        .mapTo(HashSet()) { it.hash }
    val compiler = TypedASTCompiler(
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
    compiler.setDeclIndex(declIndex)

    // #394: declared type NAME → resolved underlying MezzeType, so the
    // PrintType builder can render a nominal `TypeApplication(name)` receiver
    // (newtypes/records/variants/aliases). Collected from the un-wrapped
    // modules (wrapTopLevel strips TypedTypeDecls from `wrapped`).
    // Local declarations first, so one shadows an imported type of the same name
    // rather than the reverse.
    val printTypes = com.mezze.language.typechecker.compiler.PrintTypeDefs.forModule(typedModule, importedModules)
    compiler.setPrintTypeDefs(printTypes.defs, printTypes.params)

    // Compile the decls the local-lambda pass produced, not the ones handed to
    // mono: a polymorphic local lambda is monomorphised in place, and the only
    // record of that is this list. See LocalLambdaSpecializer.
    val moduleToCompile = monoResult.entryDecls
        ?.let { wrapped.copy(decls = it) } ?: wrapped

    val result = PhaseTiming.phase(null, "lower-compile") { compiler.compile(
        module = moduleToCompile,
        additionalModules = importedModules,
        additionalPerformers = importedPerformers,
        monoSpecializations = monoResult.specializations.values.toList()
    ) }

    val performerRecords = result.performerRecords.map { pr ->
        val arr = mutableListOf(pr.performerHash, pr.effectHash)
        for (i in pr.operationHashes.indices) {
            arr.add(pr.operationHashes[i])
            arr.add(pr.operationNames.getOrElse(i) { "op_$i" })
        }
        arr.toTypedArray()
    }

    return CompileResult(result.functions, performerRecords)
}
