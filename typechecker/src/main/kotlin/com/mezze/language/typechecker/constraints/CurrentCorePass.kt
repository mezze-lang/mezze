package com.mezze.language.typechecker.constraints

import com.mezze.language.typechecker.types.compose
import com.mezze.language.typechecker.tree.Resolution
import com.mezze.language.ast.*
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.types.collectFreeTypeVars
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.typechecker.cache.TypeCheckCache
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.constraints.ConstraintGenerator
import com.mezze.language.typechecker.constraints.ConstraintResult
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypeScheme
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.constraints.ConstraintDumper
import com.mezze.language.typechecker.constraints.classifyConstraintError
import com.mezze.language.typechecker.constraints.buildPartialTypedModule
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.typechecker.debug.InvariantChecker
import com.mezze.language.typechecker.hashing.ContentHashComputer
import com.mezze.language.typechecker.module.*
import com.mezze.language.typechecker.phase.*
import com.mezze.language.typechecker.solving.ConstraintSolver
import com.mezze.language.typechecker.types.clearUnificationCache
import com.mezze.language.typechecker.types.withInScopeAliasNames
import com.mezze.language.typechecker.core.CoreInput
import com.mezze.language.typechecker.core.CoreOutput
import com.mezze.language.typechecker.core.CoreRun
import com.mezze.language.typechecker.core.CoreSwitch
import com.mezze.language.typechecker.core.CoreResult
import com.mezze.language.typechecker.core.Rejection
import com.mezze.language.typechecker.validation.TypeValidator
import com.mezze.language.typechecker.validation.ValidationResult
import com.mezze.language.typechecker.validation.DeadCodeLinter
import com.mezze.language.typechecker.validation.UnusedImportLinter
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedModule as TypedAstModule
import java.nio.file.Path
import java.nio.file.Paths
import com.mezze.language.typechecker.TypeCheckResult as OutputTypeCheckResult
import com.mezze.language.typechecker.TypeCheckWarning as OutputTypeCheckWarning
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.TypeChecker.TypeCheckResult
import com.mezze.language.typechecker.TypeChecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker.TypeCheckWarning
import com.mezze.language.typechecker.*

/*
 * The current core's check of a module: constraints generated and solved,
 * the typed tree built from the solution, and what follows it. Run when the
 * new core is not asked for, or leaves the module to it.
 */

internal fun TypeChecker.checkWithCurrentCore(
    module: ParsedModule,
    parsedModule: ParsedModule,
    context: TypingContext,
    buildResult: ContextBuilder.BuildResult,
    importContext: ModuleImportContext?,
    registry: DeclarationRegistry,
    loadedModules: Map<ModulePath, TypedModuleResult>,
    currentModulePath: String?,
    identityNames: com.mezze.language.parsedast.DeclIdentity.NameResolver,
    importsBuildTime: com.mezze.language.typechecker.comptime.BuildTimeSummary,
    importsPerformerEffects: com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary,
    importFailureErrors: List<TypeCheckError>,
    inScopeAliasNames: Set<String>,
    namedHereTypeNames: Set<String>,
    abilityNames: Set<String>,
    effectNames: Set<String>,
    coreInput: CoreInput?,
    coreScope: (() -> CoreOutput) -> CoreOutput,
    coreRejected: (List<TypeCheckError>) -> Unit,
    pass: TypeChecker.ImportsPass,
): TypeChecker.TypeCheckResult {
    // The current core's unifier remembers its answers per thread: a module's own.
    com.mezze.language.typechecker.types.clearUnificationCache()
    // Shared codec-impl registry threaded through both the per-binding solvers
    // (spawned inside ConstraintGenerator) and the module-level solver below.
    // Codec impls the constraint solver auto-derives (e.g. `Encode JsonC Bool`
    // for a bare `True.encode{…}`) are a side effect of ability checking; they
    // must survive across the constraint generator's transient per-binding
    // solvers so `TypedModuleEmitter` can synthesize them into `abilityImpls`.
    // See AbilityChecker.generatedCodecImpls for the full rationale.
    val sharedGeneratedCodecImpls =
        mutableMapOf<com.mezze.language.typedast.Hash, com.mezze.language.typechecker.derive.GeneratedCodecImpl>()

    val constraintGenerator = PhaseTiming.phase(currentModulePath, "generator-init") { ConstraintGenerator.create(
        registry = registry,
        performerToEffect = buildResult.performerToEffect,
        // Imported performers' added effects, read off their typed bodies (an
        // imported performer has no body validated here); this module's own
        // performers come from validating their bodies, and win.
        performerAddedEffects = importsPerformerEffects.byName + buildResult.performerAddedEffects,
        scopedPerformers = buildResult.scopedPerformers,
        abilityNames = abilityNames,
        effectNames = effectNames,
        // `isStdlibModule` here doubles as the "may reference `__native_*`
        // intrinsics" gate. Widened to include `mezze_<lang>` external
        // polyglot-provider packages — same trust boundary, both flavours
        // ship their `__native_*` calls through the same review process.
        isStdlibModule = ModulePathConventions.isNativeCapable(currentModulePath),
        sharedGeneratedCodecImpls = sharedGeneratedCodecImpls,
    ) }
    val programConstraintResult = PhaseTiming.phase(currentModulePath, "constraints") { withInScopeAliasNames(inScopeAliasNames, namedHereTypeNames) {
        constraintGenerator.generateProgram(parsedModule, context)
    } }
    val constraintResults = programConstraintResult.constraintResults
    val perBindingMustBeOpenRowVars = programConstraintResult.perBindingMustBeOpenRowVars
    val perBindingSolveErrors = programConstraintResult.perBindingSolveErrors
    val perBindingSubstitution = programConstraintResult.perBindingSubstitution
    val collectedTypeCheckErrors = programConstraintResult.collectedTypeCheckErrors

    val collectedErrors = mutableListOf<TypeCheckError>()
    // Import failures reported first: they are the root of whatever else the
    // body check turns up, and they force this module to a Failure result.
    collectedErrors.addAll(importFailureErrors)

    if (collectedTypeCheckErrors.isNotEmpty()) {
        collectedErrors.addAll(collectedTypeCheckErrors.map { e ->
            TypeCheckError(
                phase = "Type Checking",
                message = e.message ?: "Type checking failed",
                loc = e.loc, errorType = e.errorType, metadata = e.metadata,
                code = e.code, hints = e.hints, fixHints = e.fixHints,
            )
        })
    }

    if (perBindingSolveErrors.isNotEmpty()) {
        collectedErrors.addAll(perBindingSolveErrors.map { error ->
            classifyConstraintError(error)
        })
    }

    val undefinedVarErrors = PhaseTiming.phase(currentModulePath, "undefined-vars") { checkUndefinedVariables(
        undefinedVars = constraintResults.values.flatMap { it.undefinedVariables },
        peerBindingNames = constraintResults.keys.filterNot { it.startsWith("_") },
        context = context,
        registry = registry,
        implDeclarations = buildResult.implDeclarations,
        loadedModules = loadedModules,
        importContext = importContext,
    ) }
    collectedErrors.addAll(undefinedVarErrors)

    val duplicateBindings = constraintResults.values.flatMap { it.duplicateBindings }
    if (duplicateBindings.isNotEmpty()) {
        collectedErrors.addAll(duplicateBindings.map { duplicate ->
            TypeCheckError(
                phase = "Validation",
                message = "Duplicate binding: '${duplicate.name}' is already defined in this scope",
                loc = duplicate.loc,
                code = ErrorCode.V0701_DUPLICATE_DECLARATION,
            )
        })
    }

    val constraintWarnings = PhaseTiming.phase(currentModulePath, "collect-constraints") { collectConstraintWarnings(constraintResults) }
    val allConstraints = PhaseTiming.phase(currentModulePath, "collect-constraints") { collectGlobalConstraints(constraintResults) }

    ConstraintDumper.dumpGeneratedConstraints(constraintResults)
    ConstraintDumper.dumpSolverInput(allConstraints)

    // asymmetry fix: fold ability preconditions inferred from impl-op bodies
    // into the frozen context's AbilityImplInfo.operationConstraints, so the
    // final use-site solve rejects a generic impl applied to a type that
    // doesn't satisfy what its body needs (e.g. `impl Ord 'a for Wrap 'a`
    // whose body does `it.v < r.v` requires `Ord 'a`). An impl op is a
    // function; its body's residual is a precondition, like a fn's `with`.
    var solveContext = context
    for ((implHash, extra) in programConstraintResult.inferredImplConstraints) {
        solveContext = solveContext.withUpdatedImplConstraints(implHash, extra)
    }

    val solver = PhaseTiming.phase(currentModulePath, "solver-init") { ConstraintSolver(solveContext, registry, sharedGeneratedCodecImpls = sharedGeneratedCodecImpls) }
    val solveResult = PhaseTiming.phase(currentModulePath, "solve") { withInScopeAliasNames(inScopeAliasNames, namedHereTypeNames) {
        solver.solve(allConstraints)
    } }

    when (solveResult) {
        is ConstraintSolver.SolveResult.Failure -> {
            collectedErrors.addAll(solveResult.errors.map { classifyConstraintError(it) })
            val seen = mutableSetOf<Pair<Loc?, String>>()
            val deduped = collapseInherentMethodErrors(collectedErrors)
                .filter { e -> seen.add(e.loc to e.message) }
            val partialTyped = buildPartialTypedModule(
                parsedModule = parsedModule, substitution = perBindingSubstitution,
                constraintResults = constraintResults, context = context,
                buildResult = buildResult, importContext = importContext,
                registry = registry,
            )
            if (CoreSwitch.mode == CoreSwitch.Mode.DIFF) coreRejected(collectedErrors)
            val partialExpectedTypeAt = constraintResults.values
                .fold(emptyMap<Loc, MezzeType>()) { acc, r ->
                    acc + r.expectedTypeAt
                }
                .mapValues { (_, type) -> perBindingSubstitution.apply(type) }
            return TypeCheckResult.Failure(
                errors = deduped, typedModule = partialTyped,
                expectedTypeAt = partialExpectedTypeAt,
                importContext = importContext,
            )
        }
        is ConstraintSolver.SolveResult.Success -> {
            // S0.4/#373 — SATURATE the composed post-solve substitution so it is
            // IDEMPOTENT (apply(apply(t)) == apply(t)). The solver's step-wise
            // `compose` is a non-saturating union: it keeps each NEW binding
            // resolved against prior work but never re-resolves an OLD RHS when a
            // later binding pins a var that RHS still mentions, leaving entries
            // like `'d -> Fn(_ -> 'e)` beside `'e -> Str`. `apply` already yields
            // the fixpoint (it recurses), so saturating the stored RHSs changes no
            // resolved type — it only collapses the fixpoint into one stored step,
            // which is what makes the idempotence invariant below hold. This runs
            // once at the boundary; downstream `substitution.apply(...)` is
            // unchanged in result, just guaranteed idempotent.
            // A.1: fold in the impl-op body solves ImplValidator used to discard.
            // Each was a full, independent solve whose TypeVars carry globally
            // unique ids, so composing them cannot rebind another declaration's
            // variables — it only ADDS the bindings for variables nothing else
            // mentions. `compose` keeps the receiver's mappings on any overlap,
            // so the module solve stays authoritative wherever the two meet.
            val substitution = PhaseTiming.phase(currentModulePath, "compose-substitution") {
                val implOpSubstitution = if (ElaborationFlags.carryImplOpSolves) {
                    programConstraintResult.implOpSolutions
                        .fold(Substitution.empty) { acc, sol -> acc.compose(sol.substitution) }
                } else Substitution.empty
                solveResult.substitution
                    .compose(perBindingSubstitution)
                    .compose(implOpSubstitution)
                    .saturate()
            }
            com.mezze.language.typechecker.constraints.SolveInvariants.checkSubstitution(substitution, "post-solve")
            PhaseTiming.phase(currentModulePath, "payload-checks") {
            collectedErrors.addAll(
                withInScopeAliasNames(inScopeAliasNames, namedHereTypeNames) {
                    checkConstructorPayloads(constraintResults, substitution, registry)
                }
            )
            collectedErrors.addAll(
                checkAbortPayloads(
                    constraintResults,
                    programConstraintResult.abortPayloadVars,
                    substitution,
                )
            )
            }
            // S0.4/#373 — POST-SOLVE SUBSTITUTION IDEMPOTENCE, now that
            // saturate() above establishes it. `apply(apply(t)) == apply(t)`: no
            // stored RHS still mentions a var the same substitution rewrites.
            //
            // ROOT CAUSE (traced): the non-idempotence is NOT the two-solve seam.
            // Every offending mapping lives entirely in the GLOBAL solve
            // (solveResult.substitution) — none straddles the per-binding/global
            // boundary — so it is the solver's own step-wise non-saturating
            // `compose` (result.compose(substitution) at every ConstraintSolver
            // step), which keeps NEW bindings resolved against prior work but
            // never re-resolves an OLD RHS when a later binding pins a var that
            // RHS still contains. The concrete repro was `'d -> Fn({n:Float} ->
            // 'e)` beside `'e -> Str` (a plain numeric record, NOT associated-type
            // specific — the assoc-type family just surfaced it first via the
            // prelude typecheck cached in a static initializer, hence the S0.1
            // ExceptionInInitializerError cascade).
            //
            // saturate() is semantically transparent: `apply` already yields the
            // fixpoint in one recursive pass, so re-storing each RHS as its own
            // fixpoint changes no resolved type — the full tc+interp suites stay
            // green with this invariant ON. Promoted from the disabled NOTE to a
            // real gate: a regression that reopens the non-idempotence (a
            // downstream result depending on how many times apply() runs) trips
            // here under -Dmezze.invariants=true instead of surfacing as an
            // order-dependent inference bug. This also discharges the S5.2/#365
            // two-solve composition clause: each side is itself made idempotent by
            // saturate() and their union is saturated too, so the two solves
            // compose without any further pass.
            com.mezze.language.typechecker.constraints.SolveInvariants.checkSubstitutionIdempotence(substitution, "post-solve")
            ConstraintDumper.dumpSolverResult(substitution)


            val warnings = solveResult.warnings.map { msg ->
                TypeCheckWarning(message = msg, loc = null)
            }.toMutableList()
            warnings.addAll(constraintWarnings)
            // #84 linter: purely-syntactic dead/redundant code warnings
            // (discarded value, constant condition, redundant boolean).
            PhaseTiming.phase(currentModulePath, "lint") { warnings.addAll(DeadCodeLinter.lint(parsedModule).map {
                TypeCheckWarning(message = it.message, loc = it.loc, code = it.code)
            }) }
            // #84 linter: unused imports (never-referenced `use` names).
            // Pass ability name → method names so an ability imported only
            // to make its methods callable (`x.from_json {}`) is not
            // mis-reported as unused. Both imported and locally-declared
            // abilities, since either can be imported/used this way.
            val abilityOps: Map<String, Set<String>> =
                ((importContext?.importedAbilities ?: emptyMap()).values +
                    parsedModule.decls.filterIsInstance<ParsedAbilityDecl>())
                    .associate { decl -> decl.name to decl.operations.map { it.name }.toSet() }
            PhaseTiming.phase(currentModulePath, "lint") { warnings.addAll(UnusedImportLinter.lint(
                parsedModule, abilityOps, implementedAbilitiesOf(parsedModule, importContext, loadedModules),
            ).map {
                TypeCheckWarning(message = it.message, loc = it.loc, code = it.code)
            }) }

            val mustBeOpenRowVars = solveResult.mustBeOpenRowVars + perBindingMustBeOpenRowVars

            val globallyResolvedConstraintResults = PhaseTiming.phase(currentModulePath, "resolve-results") {
            val tempGenerator = ConstraintGenerator.create(DeclarationRegistry.from(buildResult.registry.typeDeclarations, emptyMap(), emptyMap()))
            constraintResults.mapValues { (_, result) ->
                val resolvedType = substitution.apply(result.type)
                val typeWithAbilities = tempGenerator.addAbilityConstraintsToFunctionType(resolvedType, result.abilityConstraints, substitution)
                result.copy(type = typeWithAbilities)
            }
            }

            com.mezze.language.typechecker.constraints.SolveInvariants.checkConstraintResultsConsistent(globallyResolvedConstraintResults, "post-resolve")

            // A.1: the impl-op solves join the same aggregation as every other
            // declaration's, under synthetic keys so they cannot displace one.
            // Their side tables are keyed by their bodies' own source locations,
            // which no other node shares (LocKeyCollisionMeasurementTest), so the
            // fold below merges rather than overwrites.
            val resultsForAggregation = if (ElaborationFlags.carryImplOpSolves) {
                constraintResults + programConstraintResult.implOpSolutions
                    .mapIndexed { index, sol ->
                        // A.3: `matchCaseBindings` used to be EXCLUDED here. It
                        // was the one table whose merge broke the codec decode
                        // bodies — supplying a binding's real type where the
                        // structural read had nothing made them fail with a
                        // CallIndirect on a record.
                        //
                        // The note here predicted its own removal, and had the
                        // mechanism wrong: it said the dependency goes away once
                        // codec impls are generated into the resolved module.
                        // Generation never had to move. The decode bodies did not
                        // depend on their bindings being fresh VARIABLES; the dict
                        // PRESCAN decided a call needed evidence by asking whether
                        // its RECEIVER was a variable, and `decode` dispatches on
                        // the decode TARGET. A typed binder made the receiver
                        // concrete and the prescan skipped the call. Fixed in
                        // DictEvidence.scanExprForVarTypeMethods, so this table
                        // now merges like every other one.
                        "__impl_op_$index" to sol.result
                    }
            } else constraintResults
            val aggregated = PhaseTiming.phase(currentModulePath, "aggregate") { aggregateConstraintResults(resultsForAggregation, substitution) }

            // S2.2/S2.3 (#357/#358): the SINGLE post-solve dispatch resolution
            // pass. For each recorded MethodResolveBucket it resolves the SOLVED
            // receiver's identity and applies ONE hash-keyed rule to pick the
            // winning op, producing a Resolution keyed by call-site Loc. S2.3:
            // emit READS these — for an inherent call site with a Resolution,
            // TypedAstBuilder takes `resolution.opHash` and performs NO impl
            // selection of its own (dispatch decided once). Sites the resolver
            // DEFERS (VarType-open receivers, ability/builtin collisions it
            // leaves to the ability path) have no Resolution and keep emit's
            // legacy per-site fallback — those are genuine deferrals, not a
            // second selection heuristic. Under -Dmezze.invariants=true a
            // Parity/Ambiguity divergence rethrows (the suite is the oracle);
            // in a normal gate it is swallowed to emptyMap so behaviour stays
            // byte-identical (emit falls back to legacy everywhere).
            val dispatchResolutions: Map<Loc, com.mezze.language.typechecker.tree.Resolution> =
                try {
                    PhaseTiming.phase(currentModulePath, "dispatch") { com.mezze.language.typechecker.solving.DispatchResolver.resolveDispatch(
                        buckets = constraintGenerator.expressionGenerator.resolutionBuckets,
                        substitution = substitution,
                        methodCallResolutions = aggregated.methodCallResolutions,
                        typingContext = context,
                    ) }
                } catch (e: com.mezze.language.typechecker.solving.DispatchResolver.DispatchAmbiguityException) {
                    // Two same-priority impls apply and the receiver does not say
                    // which. That is the AUTHOR's ambiguity, and the exception
                    // already carries a message naming the method, the receiver and
                    // both impls, plus the call's loc — everything a diagnostic
                    // needs. It used to be answered with `emptyMap()` unless
                    // `mezze.invariants` was set, which records no resolution and
                    // sends emit to its `firstOrNull`: one of the two impls is then
                    // picked by map order, silently.
                    //
                    // The parity catch that sat beside this one is gone. Parity is
                    // only CHECKED under `-Dmezze.invariants=true` (see
                    // DispatchResolver.resolveAll), so outside invariants its
                    // exception cannot be thrown and the handler was unreachable;
                    // under invariants it rethrew, which is what not catching it
                    // does. Measured at zero firings across both suites, as was
                    // this one — so no program in the corpus changes.
                    throw TypeCheckError(
                        message = e.message ?: "Ambiguous dispatch",
                        loc = e.loc,
                        errorType = ErrorType.GENERAL,
                        code = ErrorCode.T0216_AMBIGUOUS_DISPATCH,
                    )
                }

            // S0.2 (#351): NO-UNRESOLVED-DISPATCH-VAR invariant. The DEFERRED
            // inherent-method resolutions (solveResult.unresolvedInherentMethods)
            // are the dispatch positions carrying the REAL solved receiver; the
            // emitted decl schemes' free vars are exactly the legitimately-
            // generalized params. A receiver that solves (via subst + the
            // per-call-site callReturnTypes, like emit) to a bare VarType which
            // is NOT one of those quantified params is an orphan receiver leak
            // (the "defaults to Bytes" mis-dispatch class) — throw under
            // mezze.invariants=true. Generalized-param receivers (dispatch on a
            // polymorphic `'a` inside `id`/`pair`/`add`) are a genuine deferral
            // and are NOT flagged; ability/builtin ops with a computed var
            // receiver are legitimately deferred elsewhere and never reach this
            // inherent-only list.
            val generalizedVarIds: Set<Int> = PhaseTiming.phase(currentModulePath, "dispatch-checks") { globallyResolvedConstraintResults.values
                .flatMap { com.mezze.language.typechecker.types.collectFreeTypeVars(it.type) }
                .map { it.id }
                .toSet() }
            // #160: inherent-method dispatch the solver left unresolved. A
            // receiver still not concrete — checked BOTH via the flat
            // substitution AND the per-call-site callReturnTypes (which emit
            // dispatches on; it can pin forward-ref / effect-context receivers
            // the flat subst misses) — is genuinely undispatchable (no runtime
            // impl), e.g. `{a} -> (id {v=a}).abs`. Report it as T0206.
            //
            // Collected BEFORE the invariant runs, and the invariant then skips
            // what this reports. Both read the same receiver the same way, so
            // they always agreed about which dispatches are unresolved — but
            // the invariant THREW first, and the diagnostic sitting right here
            // never got to speak. `(Red).to_str {}` on a user variant died with
            // `[no-unresolved-dispatch-var] Inherent dispatch of 'to_str' …`
            // instead of "Cannot resolve inherent method 'to_str'". The
            // invariant exists to catch a SILENT wrong answer (the
            // "defaults to Bytes" mis-dispatch class); a program we are
            // rejecting with a precise error is not silent.
            val undispatchable = PhaseTiming.phase(currentModulePath, "dispatch-checks") { undispatchableInherentMethodErrors(
                solveResult.unresolvedInherentMethods, substitution, aggregated.callReturnTypes
            ) }
            collectedErrors.addAll(undispatchable)

            val reportedDispatchLocs = undispatchable.mapNotNull { it.loc }.toSet()
            com.mezze.language.typechecker.constraints.SolveInvariants.checkNoUnresolvedDispatchVar(
                unresolvedInherentMethods = solveResult.unresolvedInherentMethods
                    .filterNot { it.loc in reportedDispatchLocs },
                substitution = substitution,
                callReturnTypes = aggregated.callReturnTypes,
                generalizedVarIds = generalizedVarIds,
            )

            val validator = TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
            val constraintValidator = com.mezze.language.typechecker.constraints.ConstraintValidator(context, registry)
            PhaseTiming.phase(currentModulePath, "validate-constraints") {
                val constraintValidation = constraintValidator.validateConstraints(allConstraints, substitution)
                collectValidationResult(constraintValidation, collectedErrors, warnings)
            }

            val isStdlibModule = ModulePathConventions.isStdlib(currentModulePath)
            // S5.2 (#365): freeze the solver→emit hand-off into ONE immutable
            // value here, at the boundary where the global solve finished and
            // the side-tables were aggregated. Emit consumes this read-only —
            // it can no longer reach behind it into mutable solver state.
            val solvedModule = com.mezze.language.typechecker.tree.SolvedModule(
                substitution = substitution,
                dispatchResolutions = dispatchResolutions,
                tailCallLocations = aggregated.tailCallLocations,
                mustBeOpenRowVars = mustBeOpenRowVars,
                methodCallResolutions = aggregated.methodCallResolutions,
                callReturnTypes = aggregated.callReturnTypes,
                callFunctionTypes = aggregated.callFunctionTypes,
                matchCaseBindings = aggregated.matchCaseBindings,
                matchScrutineeTypes = aggregated.matchScrutineeTypes,
                doBindingSolvedTypes = aggregated.doBindingSolvedTypes,
                lambdaParamTypes = aggregated.lambdaParamTypes,
                lambdaRowInstances = aggregated.lambdaRowInstances,
                performFullyDischarged = aggregated.performFullyDischarged,
                performBodyFnRow = aggregated.performBodyFnRow,
            )
            val emitResult = try {
                PhaseTiming.phase(currentModulePath, "emit") { emitTypedModuleAndLower(
                    parsedModule = withInferredImplOpConstraints(
                        parsedModule, programConstraintResult.inferredImplOpConstraints,
                    ),
                    module = module,
                    solved = solvedModule,
                    constraintTypes = globallyResolvedConstraintResults.mapValues { it.value.type },
                    context = context, buildResult = buildResult,
                    importContext = importContext, registry = registry,
                    solver = solver, loadedModules = loadedModules,
                    isStdlibModule = isStdlibModule,
                    currentModulePath = currentModulePath,
                    identityNames = identityNames,
                ) }
            } catch (e: com.mezze.language.typechecker.TypeCheckError) {
                // An emit DIAGNOSTIC on a module the solver already rejected is
                // downstream of those errors — the same reasoning as the
                // `internalFailure` decision below, applied to a diagnostic. A
                // failed `use_a {x = MkB}` (B implements a different, same-named
                // `Show`) leaves `go` with an unanchored `with Show 'a`; emit's
                // T0215 then threw first and replaced "does not implement" — the
                // cause — with a consequence of it.
                if (collectedErrors.isEmpty()) throw e
                if (CoreSwitch.mode == CoreSwitch.Mode.DIFF) coreRejected(collectedErrors)
                val seen = mutableSetOf<Pair<Loc?, String>>()
                return TypeCheckResult.Failure(
                    errors = collapseInherentMethodErrors(collectedErrors)
                        .filter { err -> seen.add(err.loc to err.message) },
                    typedModule = null,
                    expectedTypeAt = aggregated.expectedTypeAt,
                    importContext = importContext,
                )
            }

            // S4.2 (#362): effect-conservation invariant — the emitted
            // function-type effect row must be ⊇ the effects the body
            // actually performs (not-discharged). Runs on the just-emitted
            // TypedModule; gated by mezze.invariants=true, so a normal gate
            // is unaffected. A trip = a laundering hole (or an over-strict
            // invariant), never silent.
            emitResult.typedModule?.let { InvariantChecker.checkEffectConservation(it) }

            // CENSUS (own flag, prints only): which ability constraints do not
            // fill their ability's parameters. The oracle for the class-param
            // family — see InvariantChecker.censusConstraintArity.
            emitResult.typedModule?.let { tm ->
                InvariantChecker.censusConstraintArity(tm) { name, hash ->
                    registry.lookupAbility(name, hash)?.typeParams?.size
                }
            }

            // The same analysis, reported to the AUTHOR rather than only to
            // CI. A bare `<...>` on a decl erases the row — `pub let g: {} ->
            // Int <...> = {} -> Tick.tick {}` prints `pub g : {} -> Int` — so
            // Tick leaves the signature and a pure caller of `g` cannot be
            // stopped. The type side already refuses the analogue (`let f: {}
            // -> 'a = {} -> 5` is T0210, "implementation forces it to concrete
            // type 'Int'"), so this was the row side missing a rule the type
            // side has.
            //
            // Safe to surface: both gates run with invariants ENABLED and are
            // green, so across the stdlib and both suites this never fires on
            // legitimate code. Handler-discharged effects are excluded by the
            // walk, which is what keeps `reader.mz`'s `with_reader` legal.
            emitResult.typedModule?.let { collectedErrors.addAll(effectConservationErrors(it)) }

            val validationResult = PhaseTiming.phase(currentModulePath, "validate") { validator.validate(
                parsedModule,
                globallyResolvedConstraintResults.mapValues { (_, cr) ->
                    com.mezze.language.typechecker.validation.BindingFacts(cr.type, cr.effects, cr.effectInstances, cr.performed)
                },
                substitution, emitResult.typedModule,
                perBinding = { name, finalType ->
                    constraintValidator.validateAbilityConstraints(
                        globallyResolvedConstraintResults.getValue(name).abilityConstraints, finalType, name, substitution,
                    )
                },
            ) }
            val validationWarnings = mutableListOf<TypeCheckWarning>()
            collectValidationResult(validationResult, collectedErrors, validationWarnings)

            val typeContext = PhaseTiming.phase(currentModulePath, "type-context") { globallyResolvedConstraintResults.mapValues { (_, cr) ->
                substitution.apply(cr.type)
            } }

            if (collectedErrors.isNotEmpty()) {
                if (CoreSwitch.mode == CoreSwitch.Mode.DIFF) coreRejected(collectedErrors)
                val seen = mutableSetOf<Pair<Loc?, String>>()
                val deduped = collapseInherentMethodErrors(collectedErrors)
                    .filter { e -> seen.add(e.loc to e.message) }
                return TypeCheckResult.Failure(
                    errors = deduped, typedModule = emitResult.typedModule,
                    expectedTypeAt = aggregated.expectedTypeAt,
                    importContext = importContext,
                )
            }

            // Emit reads what the solver produced, so it crashes in a hundred
            // ways on a module that did not type-check — every one of them
            // downstream of an error we just reported above with a location and
            // a sentence the author can act on. That is why the decision is
            // HERE and not at the crash: only this point knows the complete
            // list, the post-emit validator included.
            //
            // Nothing was wrong with the program, so the crash is the news. It
            // used to be swallowed into a null module, and the program died at
            // the runtime with "TruffleIR not produced by typechecker" — no
            // location, no cause. Now it says which phase failed and why.
            emitResult.internalFailure?.let { throw it }
            // Uses of deprecated declarations, by identity: needs the typed tree,
            // so it runs after emit.
            val deprecationWarnings = PhaseTiming.phase(currentModulePath, "deprecation-lint") { emitResult.typedModule?.let { typed ->
                com.mezze.language.typechecker.validation.DeprecationLinter.lint(
                    typed, parsedModule, importContext?.metadataByHash ?: emptyMap(),
                    effectName = { h ->
                        importContext?.effectsByHash?.get(h)?.name
                            ?: parsedModule.decls.filterIsInstance<ParsedEffectDecl>().firstOrNull { it.contentHash == h }?.name
                    },
                ).map { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
            }.orEmpty() }
            val summaries = PhaseTiming.phase(currentModulePath, "summaries") {
                Pair(
                    emitResult.typedModule?.let {
                        com.mezze.language.typechecker.comptime.BuildTimeSummary.of(it, importsBuildTime)
                    },
                    emitResult.typedModule?.let {
                        com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary.of(it, importsPerformerEffects)
                    },
                )
            }
            if (CoreSwitch.mode == CoreSwitch.Mode.DIFF && emitResult.internalFailure == null) {
                pass.compared = true
                CoreRun.diff(coreInput!!, emitResult.typedModule, substitution::apply, coreScope)
            }
            return TypeCheckResult.Success(
                substitution = substitution, importContext = importContext,
                warnings = warnings + validationWarnings + deprecationWarnings,
                loadedModules = loadedModules,
                abilityImpls = context.getAllAbilityImpls(),
                typedModule = emitResult.typedModule,
                loweredFunctions = emitResult.loweredFunctions,
                loweredPerformers = emitResult.loweredPerformers,
                buildTimeSummary = summaries.first,
                performerEffects = summaries.second,
                typeContext = typeContext,
                resolvedParsedModule = parsedModule,
                expectedTypeAt = aggregated.expectedTypeAt,
            )
        }
    }
}

/**
 * #160: an InherentMethodResolve whose receiver never became concrete can't
 * dispatch — there's no impl to pick. We consider it dispatchable if the
 * receiver resolves via EITHER the flat substitution OR the per-call-site
 * callReturnTypes (what emit dispatches on; it pins forward-ref / effect-
 * context receivers the flat subst can miss). Only when BOTH leave it a bare
 * tyvar is it genuinely undispatchable (e.g. `{a} -> (id {v=a}).abs`) → T0206.
 * A receiver that resolved to a NON-candidate type is already reported by the
 * solver, so we don't duplicate that here.
 */
private fun TypeChecker.undispatchableInherentMethodErrors(
    unresolved: List<com.mezze.language.typechecker.constraints.Constraint.InherentMethodResolve>,
    substitution: Substitution,
    callReturnTypes: Map<Loc, MezzeType>,
): List<TypeCheckError> = unresolved.mapNotNull { c ->
    val fromSubst = substitution.apply(c.receiverType)
    val fromCallSite = c.receiverLoc?.let { callReturnTypes[it] }?.let { substitution.apply(it) }
    val resolved = when {
        fromSubst !is MezzeType.VarType -> fromSubst
        fromCallSite != null && fromCallSite !is MezzeType.VarType -> fromCallSite
        else -> fromSubst
    }
    if (resolved is MezzeType.VarType) {
        TypeCheckError(
            phase = "Constraint Solving",
            message = "Cannot resolve inherent method '${c.methodName}': the receiver's " +
                "type could not be determined. Annotate the receiver or call the method " +
                "on a value of a known type.",
            loc = c.loc,
            code = ErrorCode.T0206_METHOD_NOT_FOUND,
            subjectTypeUnknown = true,
        )
    } else null
}

private class AggregatedConstraintResults(
    val tailCallLocations: Set<Loc>,
    val methodCallResolutions: Map<Pair<Loc, String>, com.mezze.language.typechecker.tree.MethodCallInfo>,
    val callReturnTypes: Map<Loc, MezzeType>,
    val callFunctionTypes: Map<Loc, MezzeType>,
    val matchCaseBindings: Map<Loc, Map<String, MezzeType>>,
    val matchScrutineeTypes: Map<Loc, MezzeType>,
    val expectedTypeAt: Map<Loc, MezzeType>,
    val doBindingSolvedTypes: Map<Loc, MezzeType>,
    val performFullyDischarged: Map<Loc, Boolean>,
    val performBodyFnRow: Map<Loc, Set<String>>,
    val lambdaParamTypes: Map<Loc, Map<String, MezzeType>>,
    val lambdaRowInstances: Map<Loc, Set<MezzeType.EffectInstance>>,
)

/** Every result's entries of [field], later results over earlier — one map, not a copy per result. */
private inline fun <K, V> Collection<ConstraintResult>.overlayAll(field: (ConstraintResult) -> Map<K, V>): Map<K, V> {
    val out = LinkedHashMap<K, V>()
    for (r in this) out.putAll(field(r))
    return out
}

private fun aggregateConstraintResults(
    constraintResults: Map<String, ConstraintResult>,
    substitution: Substitution,
): AggregatedConstraintResults {
    val tailCallLocations = constraintResults.values.flatMap { it.tailCalls }.filterNotNull().toSet()
    val methodCallResolutions = constraintResults.values
        .overlayAll { it.methodCallResolutions }
    // Deliberately NOT substitution-applied here, unlike every sibling table
    // below. Emit applies the module substitution to these itself, and adding
    // it here as well was MEASURED to change nothing at all — the elaboration
    // row counts are identical with and without. It was tried on the theory
    // that a per-binding solve's bindings were being lost; they are not.
    val callReturnTypes = constraintResults.values
        .overlayAll { it.callReturnTypes }
    val callFunctionTypes = constraintResults.values
        .overlayAll { it.callFunctionTypes }
    val matchCaseBindings = constraintResults.values
        .overlayAll { it.matchCaseBindings }
        .mapValues { (_, bindings) -> bindings.mapValues { (_, ty) -> substitution.apply(ty) } }
    val matchScrutineeTypes = constraintResults.values
        .overlayAll { it.matchScrutineeTypes }
        .mapValues { (_, type) -> substitution.apply(type) }
    val expectedTypeAt = constraintResults.values
        .overlayAll { it.expectedTypeAt }
        .mapValues { (_, type) -> substitution.apply(type) }
    // #396: solved do-block let RHS value types, keyed by loc. bindLet already
    // substitution-applied these; re-applying the final module substitution is
    // idempotent and pins any var the local incremental solve left open.
    val doBindingSolvedTypes = constraintResults.values
        .overlayAll { it.doBindingSolvedTypes }
        .mapValues { (_, type) -> substitution.apply(type) }
    // Effect-model migration (S2): per-perform fully-discharged flags (Boolean,
    // no substitution needed).
    val performFullyDischarged = constraintResults.values
        .overlayAll { it.performFullyDischarged }
    val performBodyFnRow = constraintResults.values
        .overlayAll { it.performBodyFnRow }
    // Per-lambda solved param types. Substitution-applied here for the same
    // reason doBindingSolvedTypes is: the local incremental solve may have left
    // a variable open that the module solve pinned.
    val lambdaParamTypes = constraintResults.values
        .overlayAll { it.lambdaParamTypes }
        .mapValues { (_, fields) -> fields.mapValues { (_, t) -> substitution.apply(t) } }
    // Per-lambda row instances, substitution-applied for the same reason: the
    // body determined the associated type, and only the module solve knows
    // what the variable it determined it through became.
    val lambdaRowInstances = constraintResults.values
        .fold(emptyMap<Loc, Set<MezzeType.EffectInstance>>()) { acc, r -> acc + r.lambdaRowInstances }
        .mapValues { (_, instances) ->
            instances.mapTo(mutableSetOf()) { inst ->
                inst.copy(associatedTypes = inst.associatedTypes.mapValues { (_, t) -> substitution.apply(t) })
            }
        }
    return AggregatedConstraintResults(
        tailCallLocations = tailCallLocations,
        methodCallResolutions = methodCallResolutions,
        callReturnTypes = callReturnTypes,
        callFunctionTypes = callFunctionTypes,
        matchCaseBindings = matchCaseBindings,
        matchScrutineeTypes = matchScrutineeTypes,
        expectedTypeAt = expectedTypeAt,
        doBindingSolvedTypes = doBindingSolvedTypes,
        performFullyDischarged = performFullyDischarged,
        performBodyFnRow = performBodyFnRow,
        lambdaParamTypes = lambdaParamTypes,
        lambdaRowInstances = lambdaRowInstances,
    )
}

/**
 * The payload check that [collectGlobalConstraints] strips out, run once the
 * solve has finished and against its final substitution.
 *
 * A constructor whose variant is still a type VARIABLE defers in the
 * per-binding solve, and the stripped constraint meant nothing ever came back
 * to it. In ARGUMENT position that is always the case — the parameter's
 * declared type arrives through the application's own equality, after the
 * constructor has already deferred — so the payload went unchecked:
 *
 *     let want = { r: Result Search Str } -> 0
 *     want { r = Ok { val = 5 } }          // accepted; an Int reached Search
 *
 * The same constructor under an annotated binding WAS rejected, which is what
 * made this look like a variant-unification problem rather than a missing
 * pass. It also hid a second thing: a `match` arm's requirement on its binding
 * refines the scrutinee correctly, and only the call site failed to check it.
 *
 * Deliberately NARROW, because the solve is finished and must not be reopened:
 * it checks a constructor that is PRESENT on an ALREADY-CONCRETE variant and
 * whose payload is given on both sides, and it publishes no substitution. An
 * absent constructor is left alone (an open variant legitimately grows one —
 * see VariantStructuralAliasExtTest), and arity is reported elsewhere in its
 * own words.
 */
/**
 * A performer's `cont.abort { val = … }` decides what the whole `perform` block
 * yields, so it must agree with what the site does with that block.
 *
 * `ContextBuilder.extractSuspensionType` already compares them, but it types
 * the payload by walking PARSED expressions — fine for a literal, impossible
 * for a call, where it falls back to a fresh variable that unifies with
 * anything and makes the comparison vacuous. MEASURED before this check:
 *
 *     impl Ex for AbortComputed having 'error = Str where {
 *       throw = { error } -> cont.abort { val = make_str {} }   # make_str : {} -> Str
 *     }
 *     pub let run: {} -> Int <*> = {} -> perform AbortComputed in divide { a = 10, b = 0 }
 *
 * checked clean, and the Str reached an Int-typed site.
 *
 * Why POST-SOLVE rather than fed forward: the op-body solve that computes the
 * payload's real type runs during constraint generation, and a `perform` site
 * may precede the impl in the file. `ImplValidator` therefore keeps the
 * payload VARIABLE and this resolves it once everything is solved — the same
 * reason `checkConstructorPayloads` above exists.
 *
 * Conservative on purpose: only a pair that both resolve to CONCRETE and
 * DIFFERENT types is reported. An unresolved variable means the program did
 * not pin it, and three checks earlier in this sweep were reverted for
 * firing on shapes their authors had not surveyed.
 */
private fun TypeChecker.checkAbortPayloads(
    constraintResults: Map<String, ConstraintResult>,
    abortPayloadVars: Map<String, MezzeType>,
    substitution: Substitution,
): List<TypeChecker.TypeCheckError> {
    val errors = mutableListOf<TypeChecker.TypeCheckError>()
    for (result in constraintResults.values) {
        for ((loc, handled) in result.performSiteExpectation) {
            for (site in handled) {
                val performerName = site.performerName
                val blockType = site.blockType
                // C7: a handler-bound function escaping a SCOPED perform.
                // Decided here because a bare lambda's type is still a
                // VARIABLE during constraint generation — the attempt there
                // never fired for exactly that reason.
                if (site.performerIsScoped &&
                    substitution.apply(blockType) is MezzeType.FunctionType
                ) {
                    errors.add(
                        TypeChecker.TypeCheckError(
                            phase = "ScopedHandlerEscape",
                            message = "This `perform $performerName` yields a function, and " +
                                "`$performerName` is scoped — it declares `initialize_scope`, so " +
                                "`finalize_scope` tears its `scope` down when the block exits.\n" +
                                "The returned function carries these handlers, so calling it later " +
                                "runs `$performerName`'s operations against a finalized scope.\n" +
                                "Call it inside the block, or return its RESULT rather than the " +
                                "function itself.",
                            loc = loc,
                            code = ErrorCode.V0511_SCOPED_HANDLER_ESCAPES,
                        )
                    )
                    continue
                }
                val payloadVar = abortPayloadVars[performerName] ?: continue
                val payload = substitution.apply(payloadVar)
                val expected = substitution.apply(blockType)
                if (payload.holdsTypeVar() || expected.holdsTypeVar()) continue
                if (payload == expected) continue
                errors.add(
                    TypeChecker.TypeCheckError(
                        phase = "AbortPayload",
                        message = "Performer '$performerName' aborts with " +
                            "${prettyPrintType(payload)}, but this `perform` block is used " +
                            "as ${prettyPrintType(expected)}.\n" +
                            "`cont.abort { val = … }` decides what the whole block yields, so the " +
                            "payload and the block's type are the same thing.",
                        loc = loc,
                        code = ErrorCode.T0201_TYPE_MISMATCH,
                    )
                )
            }
        }
    }
    return errors
}

private fun TypeChecker.checkConstructorPayloads(
    constraintResults: Map<String, ConstraintResult>,
    substitution: Substitution,
    registry: com.mezze.language.typechecker.context.DeclarationRegistry,
): List<TypeChecker.TypeCheckError> {
    val errors = mutableListOf<TypeChecker.TypeCheckError>()
    // Receivers a method call may have GROWN into a record of its own
    // operation: `x.to_str {}` on a genuinely polymorphic receiver becomes
    // `{ to_str: {} -> 'a }` so the call can be typed, and the runtime
    // dispatches on the value instead. That shape is not a record the program
    // has, so a payload must never be compared against it — it reads as
    // "expected Int, got { to_str: {} -> 'a }"
    // (InspectPolymorphicReceiverTest). `HasField.methodCallee` marks exactly
    // those receivers. Reading them from the CONSTRAINTS rather than from
    // `ConstraintSolver.methodGrownReceiverVars` is deliberate: the grow can
    // happen in a PER-BINDING solve, whose solver instance is gone by the time
    // this runs, so that field is empty here for the case that needs it.
    // A receiver GROWN for a method call is not a record the program has.
    // `x.to_str {}` on a genuinely polymorphic receiver becomes
    // `{ to_str: {} -> 'a }` so the call can be typed, and the runtime
    // dispatches on the value instead; comparing a payload against that shape
    // reads as "expected Int, got { to_str: {} -> 'a }"
    // (InspectPolymorphicReceiverTest).
    //
    // Recognised by its SHAPE, and that is the only thing that works here.
    // Tracking the variable does not: the grow happens in a PER-BINDING solve
    // and is deliberately withheld from the shared substitution — measured,
    // the receiver resolves to `'a`, itself — while the record still reaches
    // the enclosing type, so `let show = { a } -> match a is Grams { n } ->
    // n.to_str {}` infers `{ a: | Grams { n: { to_str: {} -> 'a } } | }` with
    // no variable left anywhere to flag.
    //
    // The shape is a non-empty record whose every field is a FUNCTION named
    // after an operation this module actually calls as a method
    // (`HasField.methodCallee` marks those). Erring here can only mean
    // skipping a check, never inventing a rejection.
    val methodCalleeFieldNames: Set<String> = constraintResults.values
        .flatMap { it.constraints }
        .filterIsInstance<Constraint.HasField>()
        .filter { it.methodCallee }
        .map { it.fieldName }
        .toSet()

    fun isGrownReceiverShape(t: MezzeType): Boolean =
        t is MezzeType.RecordType && t.fields.isNotEmpty() &&
            t.fields.all { (name, type) ->
                type is MezzeType.FunctionType && name in methodCalleeFieldNames
            }

    fun mentionsGrownShape(t: MezzeType): Boolean =
        isGrownReceiverShape(t) || t.anyChild { mentionsGrownShape(it) }
    for (result in constraintResults.values) {
        for (constraint in result.constraints) {
            if (constraint !is Constraint.HasConstructor) continue
            // A PATTERN's payload is a partial VIEW of the value, not a
            // construction of it: `Range { min }` names one field of a
            // two-field payload on purpose, and `PatternConstraints` says so
            // in as many words. Unifying it strictly reads as "missing
            // 'max'". Only a CONSTRUCTOR EXPRESSION claims to build the whole
            // payload, and that is the case this pass is for.
            if (constraint.isPatternContext) continue
            val expected = constraint.payloadType ?: continue
            val applied = substitution.apply(constraint.variantType)
            if (methodCalleeFieldNames.isNotEmpty() && mentionsGrownShape(applied)) continue
            val concrete = when (applied) {
                is MezzeType.VariantType -> applied
                is MezzeType.TypeApplication ->
                    com.mezze.language.typechecker.types.expandTypeApplicationToVariant(applied, registry)
                else -> null
            } ?: continue
            if (!concrete.constructors.containsKey(constraint.constructorName)) continue
            val actual = concrete.constructors[constraint.constructorName] ?: continue
            val unified = com.mezze.language.typechecker.types.unify(
                substitution.apply(actual), substitution.apply(expected), registry,
            )
            if (unified is com.mezze.language.typechecker.types.UnificationResult.Failure) {
                errors.add(
                    TypeChecker.TypeCheckError(
                        phase = "ConstructorPayload",
                        message = "'${constraint.constructorName}' payload does not match " +
                            "${com.mezze.language.ast.prettyPrintType(applied)}: ${unified.message}",
                        loc = constraint.loc,
                        code = ErrorCode.T0201_TYPE_MISMATCH,
                    )
                )
            }
        }
    }
    return errors
}

private fun TypeChecker.collectConstraintWarnings(
    constraintResults: Map<String, ConstraintResult>,
): List<TypeCheckWarning> {
    val unusedVarWarnings = constraintResults.values.flatMap { it.unusedVariables }.map(::unusedWarning)
    val patternWarnings = constraintResults.values.flatMap { it.patternWarnings }.map { warningMsg ->
        TypeCheckWarning(message = warningMsg, loc = null)
    }
    // BUG 3: a handler installed for an effect the body never performs. Dedup
    // by (performer, effect, loc) — the same perform can be reached through
    // more than one accumulated result.
    val unusedHandlerWarnings = constraintResults.values.flatMap { it.unusedHandlers }.distinct().map { dead ->
        TypeCheckWarning(
            message = "Handler '${dead.performerName}' handles '${dead.effectName}', but nothing in " +
                "the `perform` body performs a '${dead.effectName}' operation — the handler never fires. " +
                "Remove '${dead.performerName}' from the `perform` list.",
            loc = dead.loc,
            code = com.mezze.language.parsedast.diagnostics.WarningCode.W0401_UNUSED_HANDLER
        )
    }
    return unusedVarWarnings + patternWarnings + unusedHandlerWarnings
}

private fun TypeChecker.collectGlobalConstraints(
    constraintResults: Map<String, ConstraintResult>,
): List<Constraint> {
    return constraintResults.values.flatMap { it.constraints }
        // HasConstructor is kept OUT of the global solve, and deliberately.
        // Letting it in perturbs the solve rather than completing it: the
        // fixpoint partitions the other constraints around it, a constructor
        // on a still-open variant DEFERS forever, and expanding a nominal
        // type to its variant shape puts a second `Bool` into circulation —
        // measured as 25 regressions, among them "Bool does not implement
        // 'Show'" printed beside "Available impls: impl Show for Bool".
        // The payload check these constraints carry runs AFTER the solve
        // instead, in `checkConstructorPayloads`, where it publishes nothing.
        .filter { constraint ->
            constraint !is Constraint.HasConstructor
        }
        .map { constraint ->
            // HasField reaches the global solve, but STRICTLY.
            //
            // It used to be stripped entirely, alongside HasConstructor. A
            // field read whose receiver is still a variable DEFERS in the
            // per-binding solve — and with the constraint stripped here,
            // nothing ever finished it. That is why `enumerate`'s accumulator
            // kept an open `index`: `acc.i` deferred while `acc` was a
            // variable, `acc` was pinned later by `init`, and the read was
            // never revisited.
            //
            // In COMPLETION mode. Re-running normally grows an open row by
            // inventing the field, which kept a record open that had settled
            // closed (a `from_json` target then failed its FromJson
            // obligation). Re-running STRICTLY rejects a field a spread
            // legitimately provides. Completion mode does neither: it finishes
            // a read whose receiver is now a concrete record, and defers
            // otherwise.
            if (constraint is Constraint.HasField) constraint.copy(completionOnly = true)
            else constraint
        } + constraintResults.values.flatMap { it.abilityConstraints } +
          constraintResults.values.flatMap { it.associatedTypeConstraints }
}

/**
 * BUG 57: an impl op's body-inferred obligations, written onto the op as if
 * the author had (`desc = { it } -> …it.inner.desc {}…` reads as
 * `with Desc 'a`). Emit's LAYER 1 turns a written `with` into the op's
 * dictionary parameter; an inferred one reached only the use-site solve, so a
 * nested `Wrap (Wrap Int)` ran Wrap's `desc` on the inner Int at run time.
 */
private fun TypeChecker.withInferredImplOpConstraints(
    parsedModule: ParsedModule,
    inferred: Map<Hash, Map<String, List<ParsedFnAbilityConstraint>>>,
): ParsedModule {
    if (inferred.isEmpty()) return parsedModule
    var changed = false
    val decls = parsedModule.decls.map { decl ->
        val perOp = (decl as? ParsedImplAbilityDecl)?.contentHash?.let { inferred[it] } ?: return@map decl
        decl.copy(operations = decl.operations.map { op ->
            val extra = perOp[op.name].orEmpty().filter { c ->
                op.abilityConstraints.none { it.abilityName == c.abilityName && it.typeArgs == c.typeArgs }
            }.distinct()
            if (extra.isEmpty()) op else {
                changed = true
                op.copy(abilityConstraints = op.abilityConstraints + extra)
            }
        })
    }
    return if (changed) parsedModule.copy(decls = decls) else parsedModule
}

private fun TypeChecker.unusedWarning(unused: ConstraintResult.UnusedVariable): TypeCheckWarning =
    unusedWarning(
        unused.name, unused.loc,
        when (unused.kind) {
            ConstraintResult.BindingKind.PARAMETER -> com.mezze.language.typechecker.core.Unused.Kind.PARAMETER
            ConstraintResult.BindingKind.PATTERN -> com.mezze.language.typechecker.core.Unused.Kind.PATTERN
            ConstraintResult.BindingKind.LET -> com.mezze.language.typechecker.core.Unused.Kind.LET
        },
        unused.slot,
    )
