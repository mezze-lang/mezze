package com.mezze.language.typechecker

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
import com.mezze.language.typechecker.debug.ConstraintDumper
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

class TypeChecker(
    internal val parentContext: TypingContext = createInitialContext(),
    internal val strictTopLevel: Boolean = false,
    /**
     * Which view of the codebase this check reads and writes.
     *
     * Two checks in DIFFERENT worlds can run concurrently; two in the same world
     * cannot, because they would share a cycle-detection set and report each other
     * as an import cycle. Defaults to [World.DEFAULT], so every existing caller
     * keeps the single-world behaviour it had.
     */
    internal val world: World = World.DEFAULT,
) {
    /**
     * Java/WASM-friendly constructor: default context, explicit program-mode flag.
     * WASM (MezzeWeb.java) can't use Kotlin named args / defaults, so it calls
     * `new TypeChecker(true)` to run the same strict PROGRAM rules the CLI does —
     * e.g. rejecting a bare top-level expression (V0710).
     */
    constructor(strictTopLevel: Boolean) : this(createInitialContext(), strictTopLevel)

    /**
     * Explicit no-arg constructor, for Java callers.
     *
     * Kotlin normally synthesises one when every parameter has a default — which is
     * how `new TypeChecker()` worked before. Adding [world] removed it, because
     * `World` is a VALUE class and a value-class parameter suppresses that synthetic
     * constructor. Nothing in the Kotlin modules noticed; the interpreter's Java
     * tests stopped compiling. Written out so the interop does not depend on a
     * subtlety of how the primary constructor's types happen to be declared.
     */
    constructor() : this(createInitialContext(), false, World.DEFAULT)

    internal fun loadPreludeModulesPublic(importResolver: ImportResolver): ModuleImportContext {
        return loadPreludeModulesInternal(importResolver, ModuleImportContext.empty())
    }

    internal fun getCachedPreludeLoadedModules(): Map<ModulePath, TypedModuleResult>? {
        return cachedPreludeLoadedModules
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
    private fun undispatchableInherentMethodErrors(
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

    /**
     * #160: when inherent-method dispatch can't resolve, the per-binding solve
     * (which fully instantiates the receiver) and the global solve (where the
     * receiver may stay a polymorphic-scheme tyvar) can each emit a T0206 at the
     * same site — one naming the concrete type ("no `abs` for type `Bool`") and
     * one generic ("could not be determined"). They're the same error; keep the
     * most informative (the concrete-type one) per (loc). No-op unless two T0206s
     * share a loc.
     */
    private fun collapseInherentMethodErrors(errors: List<TypeCheckError>): List<TypeCheckError> {
        val t0206ByLoc = errors
            .withIndex()
            .filter { it.value.code == ErrorCode.T0206_METHOD_NOT_FOUND && it.value.loc != null }
            .groupBy { it.value.loc }
        if (t0206ByLoc.none { it.value.size > 1 }) return errors
        // For each loc with duplicates, keep the one that NAMES a concrete type.
        // The producer says so via `subjectTypeUnknown`; this used to be recovered
        // by testing the message for "could not be determined".
        val dropIndices = mutableSetOf<Int>()
        for ((_, group) in t0206ByLoc) {
            if (group.size <= 1) continue
            // Length is only a tie-break BETWEEN two equally specific diagnostics,
            // never the classification itself.
            val keep = group.sortedWith(
                compareBy<IndexedValue<TypeCheckError>> {
                    if (it.value.subjectTypeUnknown) 1 else 0
                }.thenByDescending { it.value.message.length }
            ).first()
            group.forEach { if (it.index != keep.index) dropIndices.add(it.index) }
        }
        return errors.filterIndexed { i, _ -> i !in dropIndices }
    }

        sealed class TypeCheckResult {
                data class Success(
            val substitution: Substitution,
            val importContext: ModuleImportContext? = null,
            val warnings: List<TypeCheckWarning> = emptyList(),
            val loadedModules: Map<ModulePath, TypedModuleResult> = emptyMap(),
            val abilityImpls: Map<Hash, TypingContext.AbilityImplInfo> = emptyMap(),
            val typedModule: TypedAstModule? = null,
            val loweredFunctions: List<FunctionIR>? = null,
            val loweredPerformers: List<Array<String>> = emptyList(),
            /** This module's build-time facts, with its imports' — see BuildTimeSummary. */
            val buildTimeSummary: com.mezze.language.typechecker.comptime.BuildTimeSummary? = null,
            /** What this module's performers, with its imports', add — see ImportedPerformerEffects.Summary. */
            val performerEffects: com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary? = null,
            val typeContext: Map<String, MezzeType> = emptyMap(),
            val resolvedParsedModule: ParsedModule? = null,
            val expectedTypeAt: Map<Loc, MezzeType> = emptyMap(),
        ) : TypeCheckResult()

                data class Failure(
            val errors: List<TypeCheckError>,
            val typedModule: TypedAstModule? = null,
            val expectedTypeAt: Map<Loc, MezzeType> = emptyMap(),
            // #159: carry the import context on the failure path too, so the LSP
            // can populate imported abilities/effects/impls for completion and
            // hover even when the module as a whole didn't typecheck (mid-edit).
            // Without it, `x.` completion loses ability methods on first open of
            // a file that has an error (no prior successful result to fall back on).
            val importContext: ModuleImportContext? = null,
        ) : TypeCheckResult()
    }

        data class TypeCheckError(
        val phase: String,
        val message: String,
        val loc: Loc? = null,
        val errorType: ErrorType = ErrorType.GENERAL,
        val metadata: Map<String, Any> = emptyMap(),
        val code: ErrorCode =
            ErrorCode.UNCATEGORIZED,
        val hints: List<String> = emptyList(),
        val fixHints: List<FixHint> = emptyList(),
        /**
         * True when this diagnostic could NOT name the type it is about, because
         * the subject was still an unsolved type variable.
         *
         * Two errors sharing a loc and a code are the same error seen twice, and
         * the one that names a concrete type is the useful one. That choice used
         * to be made by testing the message for "could not be determined", so
         * rewording the generic diagnostic would have silently started discarding
         * the informative one instead.
         */
        val subjectTypeUnknown: Boolean = false,
        /**
         * Where this diagnostic was first reported (see [com.mezze.language.typechecker.module.ErrorOrigin]):
         * null for the checked module's own, set for one an import reported.
         */
        val origin: com.mezze.language.typechecker.module.ErrorOrigin? = null,
        /** The other places it is about, after [loc]: an import cycle's further `use`s. */
        val related: List<Loc> = emptyList(),
    ) {
        /**
         * The same diagnostic as the exception the compiler throws.
         *
         * ONE place that enumerates the fields. The hand-written copy this replaced
         * omitted `fixHints`, and it sat at `typeCheck`'s only failure exit — so
         * every structured fix the checker computed was discarded before any caller
         * could see it. The LSP's quick-fixes and `mez check --json`'s `fixHints`
         * array were always empty on that path while the machinery producing them
         * worked correctly one call inside.
         *
         * A field added to either type now has exactly one conversion to update,
         * rather than a copy that silently drops whatever it has not heard of.
         */
        fun toException(): com.mezze.language.typechecker.TypeCheckError =
            com.mezze.language.typechecker.TypeCheckError(
                message = message,
                loc = loc,
                errorType = errorType,
                metadata = metadata,
                code = code,
                hints = hints,
                fixHints = fixHints,
            )
    }

        data class TypeCheckWarning(
        val message: String,
        val loc: Loc? = null,
        val code: com.mezze.language.parsedast.diagnostics.WarningCode? = null
    )


        fun checkParsedModule(
        module: ParsedModule,
        currentPath: Path = Paths.get("."),
        currentModulePath: String? = null,
        enablePrelude: Boolean = false
    ): TypeCheckResult = try {
        // The outermost check on this thread starts a new view of the sources;
        // the checks it runs for its imports share it.
        // — unless one was begun on this thread for it to continue ([beginContinued]).
        if (checkDepth.get() == 0) {
            if (continued.get() == world) continued.remove() else ModuleResolver.beginCheck(world)
        }
        checkDepth.set(checkDepth.get() + 1)
        try {
            when (val r = PhaseTiming.phase(currentModulePath, "check-module") { checkParsedModuleInner(module, currentPath, currentModulePath, enablePrelude) }) {
                // Names the compiler hid (see QuoteTypes.readable) are shown as written.
                is TypeCheckResult.Failure -> r.copy(errors = r.errors.map { e ->
                    e.copy(
                        message = com.mezze.language.parsedast.QuoteTypes.readable(e.message),
                        hints = e.hints.map(com.mezze.language.parsedast.QuoteTypes::readable),
                    )
                })
                is TypeCheckResult.Success -> r
            }
        } finally {
            checkDepth.set(checkDepth.get() - 1)
        }
    } catch (e: StackOverflowError) {
        // Ultimate anti-crash backstop: a pathological/malformed program can drive
        // the checker's recursive descent (type-annotation conversion, unification,
        // pattern validation, ability derivation, pretty-printing) into a stack
        // overflow. Convert it to a clean located T0214 rather than crashing the
        // compiler/LSP/playground. The parser already caps syntactic nesting, so
        // this only fires on shapes that slip past that (inference-built or
        // recursive/mutually-referential types).
        TypeCheckResult.Failure(listOf(TypeCheckError(
            phase = "typecheck",
            message = "This program is too complex or too deeply/recursively nested for the " +
                "typechecker to process safely.",
            code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0214_TYPECHECK_LIMIT_EXCEEDED,
            hints = listOf("simplify the type, split it into named aliases, or check for an unintended recursive definition")
        )))
    }

    /**
     * How one pass over a module reads its imports, and how far it got.
     *
     * The new core looks a small part of a module's imports up, so a pass for it
     * leaves them unmerged ([deferImportContext]). That pass answers only with a
     * module the new core checked: anything else — a module it leaves to the
     * current core, a fault found on the way there — is checked again by a pass
     * with the imports merged, which is what the current core has always read.
     */
    private class ImportsPass(val defer: Boolean, val newCore: Boolean = true) {
        /** The imports were left unmerged. */
        var deferred = false
        /** The new core was run. */
        var ranNewCore = false
        /** The new core's result is this pass's answer. */
        var byNewCore = false
        /** The module with its identities, once it has them: a second pass starts from it. */
        var stamped: ParsedModule? = null
        /** Under `diff`: hands the new core a module the current core rejected, once inference is reached; and whether it was. */
        var rejected: ((List<TypeCheckError>) -> Unit)? = null
        var compared = false
    }

    /** Thrown out of a pass that left the imports unmerged, once the module turns out to be the current core's. */
    private object NeedsMergedImports : RuntimeException(null, null, false, false) {
        private fun readResolve(): Any = NeedsMergedImports
    }

    private fun checkParsedModuleInner(
        module: ParsedModule,
        currentPath: Path = Paths.get("."),
        currentModulePath: String? = null,
        enablePrelude: Boolean = false
    ): TypeCheckResult {
        if (CoreSwitch.mode == CoreSwitch.Mode.DIFF) {
            val pass = ImportsPass(defer = false)
            try {
                return checkModulePass(module, currentPath, currentModulePath, pass)
            } catch (e: com.mezze.language.typechecker.TypeCheckError) {
                // A diagnostic the current core threw rather than collected: the new core must reject the module too.
                val thrown = e.all().map { TypeCheckError(phase = "Thrown", message = it.message, loc = it.loc, code = it.code, hints = it.hints, fixHints = it.fixHints) }
                val rejected = pass.rejected
                if (rejected != null && !pass.compared) rejected(thrown)
                throw e
            }
        }
        if (CoreSwitch.mode != CoreSwitch.Mode.NEW) {
            return checkModulePass(module, currentPath, currentModulePath, ImportsPass(defer = false))
        }
        val first = ImportsPass(defer = true)
        val result = try {
            checkModulePass(module, currentPath, currentModulePath, first)
        } catch (e: NeedsMergedImports) {
            null
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            // A diagnostic met before inference is worded by the pass the current core
            // has always run. One of the new core's own, past inference, is reported as it was.
            if (!first.deferred || first.ranNewCore) throw e
            null
        }
        if (result != null && (!first.deferred || first.byNewCore)) return result
        return checkModulePass(first.stamped ?: module, currentPath, currentModulePath, ImportsPass(defer = false, newCore = !first.ranNewCore))
    }

    private fun checkModulePass(
        module: ParsedModule,
        currentPath: Path,
        currentModulePath: String?,
        pass: ImportsPass,
    ): TypeCheckResult {
        // The program's own check, on many threads: its project modules are checked as they
        // are stamped, beside the stamping of the rest, and not only once all of them are.
        val early = if (checkDepth.get() == 1 && !com.mezze.language.typechecker.module.ModuleIdentity.isStamped(module)) {
            com.mezze.language.typechecker.module.ParallelModuleChecker.early(world, { ModuleLoader.fromPath(currentPath.toString(), world) }) { loader ->
                ModuleTypeChecker.withContextAndResolver(parentContext, loader.getResolver(), world)
            }
        } else null
        // The precompiled stdlib is read here, as this thread reads it once the program is stamped —
        // not first by a module's check while this thread, stamping, may come to need it.
        if (early != null) PhaseTiming.phase(currentModulePath, "stdlib-init") { PrecompiledStdlib }
        try {
            return checkModulePass(module, currentPath, currentModulePath, pass, early)
        } finally {
            // Whatever the pass came to, nothing is left being checked behind it.
            early?.finish()
        }
    }

    private fun checkModulePass(
        module: ParsedModule,
        currentPath: Path,
        currentModulePath: String?,
        pass: ImportsPass,
        early: com.mezze.language.typechecker.module.ParallelModuleChecker.Early?,
    ): TypeCheckResult {
        // Identities first: everything below keys declarations by them. A module
        // imported through the resolver arrives stamped; stamping again from the
        // same resolver gives the same answer, and an entry module arrives bare.
        val identityResolver = ModuleResolver(currentPath, world)
        val stamped = PhaseTiming.phase(currentModulePath, "stamp+expand") { identityResolver.stampEntry(module, currentModulePath, early?.let { it::stamped }) }
        // What each name was resolved to when the identities were computed; emit
        // checks its own bindings against it.
        // A macro that could not be expanded, or that reported mistakes in its
        // input, stops the check here: what the rest would report is about code
        // that is missing or known to be wrong. Every macro problem is reported
        // at once, each where it points.
        com.mezze.language.typechecker.macro.MacroDiagnostics.of(stamped).takeIf { it.isNotEmpty() }?.let { found ->
            return TypeCheckResult.Failure(found.map { d ->
                TypeCheckError(phase = "macro", message = d.message, loc = d.loc, code = d.code, hints = d.hints)
            })
        }
        pass.stamped = stamped
        val identityNames = PhaseTiming.phase(currentModulePath, "identity-names") { identityResolver.nameResolver(stamped, currentModulePath) }
        @Suppress("NAME_SHADOWING")
        val module = PhaseTiming.phase(currentModulePath, "desugar-pipes") { desugarPipesInParsedModule(stamped) }

        clearUnificationCache()
        if (!TypeCheckCache.hasPersistence()) {
            TypeCheckCache.initializeInMemory()
        }

        var importContext: ModuleImportContext? = null
        // Under `MEZZE_CORE=diff`, the context the new core is given: the imports unmerged, as when it runs alone.
        var deferredImports: TypingContext? = null
        var loadedModules: Map<ModulePath, TypedModuleResult> = emptyMap()
        // Import-resolution errors from a module whose imports only partially
        // resolved. Folded into `collectedErrors` once it exists, so they are
        // reported alongside any body errors and force a Failure result — the
        // module is still checked for everything else (see the import Failure
        // branch below).
        val importFailureErrors = mutableListOf<TypeCheckError>()
        val shouldInjectPrelude = !ModulePathConventions.isStdlib(currentModulePath)
        val hasUserImports = hasImportsParsed(module)
        // Not wrapped in `try { … } catch (_: Exception) { null }`. Touching the
        // object either yields the precompiled stdlib or fails to initialise it,
        // and "no prelude" is not a usable degradation — every program then fails
        // on names the prelude provides, blaming the program. Measured at zero
        // firings across all four suites.
        val precompiled = PhaseTiming.phase(currentModulePath, "stdlib-init") { PrecompiledStdlib }

        val enhancedContext = if (!hasUserImports && shouldInjectPrelude) {
            importContext = precompiled.preludeImportContext
            if (cachedPreludeLoadedModules == null) {
                cachedPreludeLoadedModules = precompiled.loadedModules
            }
            PhaseTiming.phase(currentModulePath, "prelude-merge") { precompiled.compiledPrelude.mergeInto(parentContext) }
        } else if (hasUserImports || shouldInjectPrelude) {
            // User imports (`use <dep>::…`) MUST resolve against the module's own
            // directory — its `.deps/mezze`, `src/`, `lib/` — so we always build a
            // resolver rooted at `currentPath`. It still resolves `use std::…`
            // (stdlib is loaded from embedded resources, not from any project root)
            // and still shares the warm precompiled `parentContext`, so there's no
            // stdlib/perf loss.
            //
            // The old code reused a single GLOBAL resolver (`precompiled.importResolver`,
            // rooted at `mezze.project.root` — which is the STDLIB/compiler-install
            // root, not the user's project) whenever `currentPath.startsWith` that
            // sysprop. For a user project nested INSIDE the mezze repo tree that test
            // wrongly fired, so `.deps` was searched in the repo root instead of the
            // project → spurious "module not found". Rooting at `currentPath`
            // unconditionally is correct for the top project AND for a dependency
            // module (…/.deps/mezze/<pkg>/…), which must resolve its own `.deps`.
            val moduleLoader = PhaseTiming.phase(currentModulePath, "import-setup") { ModuleLoader.fromPath(currentPath.toString(), world) }
            val moduleTypeChecker = PhaseTiming.phase(currentModulePath, "import-setup") { ModuleTypeChecker.withContextAndResolver(
                parentContext,
                moduleLoader.getResolver(),
                world,
            ) }
            val importResolver = ImportResolver(moduleLoader, moduleTypeChecker)

            val importResult = if (hasUserImports) {
                // The program's own check: its project modules first, in parallel.
                if (checkDepth.get() == 1) PhaseTiming.phase(currentModulePath, "check-ahead") {
                    early?.finish()
                    com.mezze.language.typechecker.module.ParallelModuleChecker.checkAhead(module, world, moduleLoader) {
                        ModuleTypeChecker.withContextAndResolver(parentContext, moduleLoader.getResolver(), world)
                    }
                }
                PhaseTiming.phase(currentModulePath, "imports") { importResolver.resolveImports(module) }
            } else {
                ImportResolutionResult.Success(ModuleImportContext.empty(), emptyMap())
            }

            // Apply a resolved import context: fold in the prelude + codec impls
            // and merge into the parent scope. Shared by both branches so the body
            // is built the same way whether every import resolved or only some did.
            fun applyResolvedImports(resolved: ModuleImportContext, complete: Boolean): TypingContext {
                importContext = resolved
                val localTypeNames = module.decls
                    .filterIsInstance<ParsedTypeDecl>()
                    .map { it.name }
                    .toSet()
                val builtinNames = BuiltinTypes.allBuiltinTypeNames
                if (shouldInjectPrelude) {
                    val preludeContext = PhaseTiming.phase(currentModulePath, "prelude") { loadPreludeModulesInternal(importResolver, importContext!!) }
                    importContext = importContext!!.merge(preludeContext)
                }
                // Cross-module `from_json`/`to_json` wrapper hole: a wrapper such
                // as `decw : … with FromJson 'a Str -> …` compiles in its own
                // module, but a module that only imports the WRAPPER (not the
                // codec module) can't discharge the wrapper's `FromJson`/`Decode`
                // constraint — the impls never travel with the import, so the
                // ability check reports "does not implement FromJson". Make the
                // codec blanket IMPLS visible for constraint solving here (never
                // the ability decls — see loadCodecImplContext), but ONLY when
                // this module does NOT
                // already have codec in scope (an explicit `use std::codec::*`
                // already brings them, and re-injecting a second copy perturbs
                // the codec-derivation path). Scoped to a user-module typecheck —
                // never the precompiled prelude/stdlib — so derivation ordering
                // for codec-importing code is untouched.
                if (shouldInjectPrelude && !hasCodecInScope(importContext!!)) {
                    PhaseTiming.phase(currentModulePath, "codec-context") { loadCodecImplContext(importResolver) }?.let {
                        importContext = importContext!!.merge(it)
                    }
                }
                val inScopeNames = localTypeNames + importContext!!.explicitlyImportedTypeNames + builtinNames
                // A module whose imports did not all resolve is not the new core's.
                if (pass.defer && complete) {
                    pass.deferred = true
                    return PhaseTiming.phase(currentModulePath, "defer-imports") { deferImportContext(parentContext, importContext!!, inScopeNames) }
                }
                if (complete && CoreSwitch.mode == CoreSwitch.Mode.DIFF) {
                    deferredImports = deferImportContext(parentContext, importContext!!, inScopeNames)
                }
                return PhaseTiming.phase(currentModulePath, "merge-imports") { mergeImportContext(parentContext, importContext!!, inScopeNames) }
            }

            when (importResult) {
                is ImportResolutionResult.Success -> {
                    loadedModules = importResult.loadedModules
                    applyResolvedImports(importResult.importContext, complete = true)
                }
                is ImportResolutionResult.Failure -> {
                    // A module's imports did not fully resolve. Record the import
                    // errors — they flow into `collectedErrors` below, so they are
                    // reported and force a Failure result — but keep going: build
                    // the body from the imports that DID resolve, so declarations
                    // that don't reference the missing symbol still typecheck. A
                    // bad `use` now behaves like any other error in the module (the
                    // rest is still checked) rather than aborting it whole, which
                    // is what makes `mez check`/`dev`/the LSP report per-declaration
                    // diagnostics instead of going dark on one bad import.
                    loadedModules = importResult.loadedModules
                    // What the failed imports reported, each once and as said where
                    // it is; then one line at each failed `use` — except a `use` that
                    // is part of a cycle already reported there.
                    val failed = importResult.errors
                    failed.forEach { e -> if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed) importFailureErrors.addAll(e.diagnostics) }
                    failed.forEachIndexed { i, e ->
                        if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed &&
                            e.diagnostics.any { d -> inOneCycle(d, currentModulePath, e.modulePath) }) return@forEachIndexed
                        importFailureErrors.add(e.toImportTypeCheckError(importResult.at.getOrNull(i)))
                    }
                    applyResolvedImports(importResult.partialContext, complete = false)
                }
            }
        } else {
            parentContext
        }

        val contextBuilder = ContextBuilder()
        val buildResult = try { PhaseTiming.phase(currentModulePath, "context") { contextBuilder.build(
            module = module,
            parentContext = enhancedContext,
            importedImpls = importContext?.importedImpls ?: emptyMap(),
            importedAbilities = importContext?.importedAbilities ?: emptyMap(),
            importedTypes = importContext?.importedTypes ?: emptyMap(),
            // Fold in by-hash effects (effectsByHash): an effect that was
            // not imported by name but IS needed for machinery — e.g. the
            // effect of an imported performer, registered so its
            // PerformerTypeInfo builds and `perform X { … }` config is checked.
            importedEffects = (importContext?.importedEffects ?: emptyMap()) +
                (importContext?.effectsByHash?.values?.associateBy { it.name } ?: emptyMap()),
            currentModulePath = currentModulePath
        ) } } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            // Same reason as below: a failed import is the cause, the thrown error its consequence.
            if (importFailureErrors.isEmpty()) throw e
            return TypeCheckResult.Failure(
                errors = importFailureErrors + TypeCheckError(
                    phase = "Context", message = e.message, loc = e.loc,
                    code = e.code, hints = e.hints, fixHints = e.fixHints,
                ),
                importContext = importContext,
            )
        }
        val context = buildResult.context
        val parsedModule = buildResult.resolvedModule ?: module

        // Cross-module generic-impl coherence: orphan rule (V0406) covers
        // "foreign ability + foreign type" but not "foreign generic +
        // local newtype". Per project_generic_impls_permanent, once a
        // generic impl exists in the dep tree, no concrete specialization
        // is allowed anywhere.
        importContext?.importedAbilityImpls?.let { imported ->
            val localImpls = parsedModule.decls.filterIsInstance<ParsedImplAbilityDecl>()
            com.mezze.language.typechecker.validation.DuplicateDeclarationValidator
                .validateGenericAgainstImportedImpls(localImpls, imported)
        }

        cachedTypeAliases = PhaseTiming.phase(currentModulePath, "type-aliases") { buildTypeAliasesFromParsedModule(parsedModule, contextBuilder, importContext) }

        val abilityNames = buildResult.registry.abilityNames +
            (importContext?.importedAbilities?.keys ?: emptySet())
        val effectNames = buildResult.registry.effectNames +
            (importContext?.importedEffects?.keys ?: emptySet())

        DebugLogger.debugSection(Category.TypeChecker, "Abilities and Effects") {
            listOf("abilityNames = $abilityNames", "effectNames = $effectNames")
        }

        // Which imported handlers answer at compile time, over every loaded module
        // at once: a handler may wrap one declared in a module it imports.
        // Each import carries its summary (transitive, computed when it was
        // checked); one without — the stdlib, a module from an older cache — is
        // summarised from its typed module here.
        val importsBuildTime = PhaseTiming.phase(currentModulePath, "comptime-performers") {
            com.mezze.language.typechecker.comptime.BuildTimeSummary.union(loadedModules.values.mapNotNull { m ->
                m.buildTimeSummary ?: m.typedModule?.let {
                    com.mezze.language.typechecker.comptime.BuildTimeSummary.of(it, com.mezze.language.typechecker.comptime.BuildTimeSummary.EMPTY)
                }
            })
        }
        importContext = importContext?.let { ctx ->
            ctx.copy(
                compileTimePerformers = importsBuildTime.compileTime,
                comptimeLeavingPerformers = importsBuildTime.leaves,
                askingFunctions = importsBuildTime.asking,
            )
        }
        // What imported performers add. Each import carries its summary
        // (transitive, computed when it was checked); those without — the stdlib,
        // a module from an older cache — are summarised here from their typed
        // modules, together, since their performers may install each other's.
        val importsPerformerEffects = PhaseTiming.phase(currentModulePath, "performer-effects") { loadedModules.values.partition { it.performerEffects != null }.let { (summarised, bare) ->
            com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary.of(
                bare.mapNotNull { it.typedModule },
                com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary.union(summarised.map { it.performerEffects!! }),
            )
        } }
        val registry = PhaseTiming.phase(currentModulePath, "registry") { buildFullRegistry(loadedModules, buildResult, importContext) }

        // Install the registry-backed hash resolver for the whole module check so
        // WellKnownTypeApp.of resolves a USER/LOCAL declared type's content hash in
        // ONE place — no call site needs to thread it. (Stdlib hashes come from the
        // well-known table; the registry supplies the rest; the hash is a pure fn of
        // the decl and always computable.) See WellKnownTypeApp.withHashResolver.
        WellKnownTypeApp.withHashResolver({ name ->
            // Resolve as broadly as ImplValidator.stampTypeHashes does (#312): a
            // cross-module ability-op type like `Config` isn't a DIRECT decl in
            // this module (lookupType misses it), but typeHashFor consults local +
            // imported + transitive types. Using it here means such a type is born
            // Declared(hash) at construction instead of Anonymous-with-a-name that
            // stampTypeHashes has to repair by reading `.constructor` — the deferred
            // case that blocked constructor from deriving purely from identity.
            registry.lookupType(name)?.let { d -> d.identity }
                ?: registry.typeHashFor(name)
        }) {

        // Is the module well formed AS WRITTEN? Asked here, BEFORE the solver
        // runs, because the answer needs only the parsed module and the registry
        // — and because a module that fails it cannot produce a sensible second
        // opinion. These checks used to run at the end beside the ones that need
        // a substitution, and since only the FIRST collected error is reported,
        // an annotation naming an unimported type was answered with `Cannot use
        // '+' with Int, PubId. To enable this, implement: impl NumAdd PubId` —
        // advice to write an impl for a type that does not exist. The solver had
        // reasoned faithfully about a nonexistent type; the real diagnostic was
        // further down the list. Returning here keeps the solver from being
        // asked about types the module never declared.
        run {
            val asWritten = PhaseTiming.phase(currentModulePath, "validate-as-written") { TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
                .validateAsWritten(parsedModule) }
            if (asWritten.isNotEmpty()) {
                return TypeCheckResult.Failure(
                    // A failed import first: it is usually WHY a check here fails (a type
                    // from a module that did not parse is "not a declared type"), and
                    // dropping it reported only the consequence.
                    errors = importFailureErrors + asWritten.map { error ->
                        TypeCheckError(
                            phase = "Validation", message = error.message(), loc = error.location(),
                            code = error.code, hints = error.hints, fixHints = error.fixHints,
                        )
                    },
                    importContext = importContext,
                )
            }
        }

        // Shared codec-impl registry threaded through both the per-binding solvers
        // (spawned inside ConstraintGenerator) and the module-level solver below.
        // Codec impls the constraint solver auto-derives (e.g. `Encode JsonC Bool`
        // for a bare `True.encode{…}`) are a side effect of ability checking; they
        // must survive across the constraint generator's transient per-binding
        // solvers so `TypedModuleEmitter` can synthesize them into `abilityImpls`.
        // See AbilityChecker.generatedCodecImpls for the full rationale.
        val sharedGeneratedCodecImpls =
            mutableMapOf<com.mezze.language.typedast.Hash, com.mezze.language.typechecker.derive.GeneratedCodecImpl>()

        // Built only when the current core runs: the new core uses nothing of it.
        val constraintGenerator by lazy { PhaseTiming.phase(currentModulePath, "generator-init") { ConstraintGenerator.create(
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
        ) } }

        val inScopeAliasNames = buildResult.registry.typeNames +
            (importContext?.explicitlyImportedTypeNames ?: emptySet()) +
            BuiltinTypes.allBuiltinTypeNames
        // What this module NAMES, as against what is merely loaded. See
        // withInScopeAliasNames for why both are needed.
        val namedHereTypeNames = parsedModule.decls
            .filterIsInstance<com.mezze.language.parsedast.ParsedTypeDecl>()
            .map { it.name }
            .toSet() +
            (importContext?.explicitlyImportedTypeNames ?: emptySet()) +
            BuiltinTypes.allBuiltinTypeNames
        // The new core's context: under `diff` this module's declarations over the unmerged imports, as when it runs alone.
        val coreContext = deferredImports?.let { unmerged ->
            try {
                ContextBuilder().build(
                    module = module, parentContext = unmerged,
                    importedImpls = importContext?.importedImpls ?: emptyMap(),
                    importedAbilities = importContext?.importedAbilities ?: emptyMap(),
                    importedTypes = importContext?.importedTypes ?: emptyMap(),
                    importedEffects = (importContext?.importedEffects ?: emptyMap()) +
                        (importContext?.effectsByHash?.values?.associateBy { it.name } ?: emptyMap()),
                    currentModulePath = currentModulePath,
                ).context
            } catch (e: Exception) {
                CoreSwitch.crash(currentModulePath, e)
                null
            }
        } ?: context
        val coreInput = if (CoreSwitch.mode == CoreSwitch.Mode.OLD) null else CoreInput(
            parsedModule, coreContext, registry, buildResult, importContext, identityNames, currentModulePath,
            importsPerformerEffects.byName + buildResult.performerAddedEffects,
        )
        val coreScope: (() -> CoreOutput) -> CoreOutput = { body ->
            withInScopeAliasNames(inScopeAliasNames, namedHereTypeNames) { body() }
        }
        // What the new core's inference found, as the module's diagnostics: in the order the current core lists its own.
        val coreWorded: (Rejection) -> List<TypeCheckError> = { r ->
            val found = (
                r.typing + r.solving + checkUndefinedVariables(
                    undefinedVars = r.undefined, peerBindingNames = r.peers, context = context, registry = registry,
                    implDeclarations = buildResult.implDeclarations, loadedModules = loadedModules, importContext = importContext,
                ) + r.after
            ).toMutableList()
            // With every type solved for, the validators still look at what was typed — as they do after the current core's solve.
            val partial = r.partial
            if (r.solving.isEmpty() && partial != null) try {
                val results = partial.types.mapValues { (_, t) -> com.mezze.language.typechecker.validation.BindingFacts(t) }
                val validator = TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
                collectValidationResult(validator.validate(parsedModule, results, Substitution.empty, partial.typed), found, mutableListOf())
            } catch (e: Exception) {
                // A tree with a fault in it may be one a validator cannot read: the faults found stand.
            }
            distinctDiagnostics(found)
        }
        val coreRejected: (List<TypeCheckError>) -> Unit = { errors ->
            pass.compared = true
            // A module whose imports did not all resolve is never the new core's (see the pass
            // that runs it): what it would make of the rest says nothing about the two cores.
            if (importFailureErrors.isEmpty()) CoreRun.diffRejected(coreInput!!, distinctDiagnostics(errors), coreScope, coreWorded) { out ->
                val done = finishNewCore(
                    out, parsedModule, module, coreContext, buildResult, importContext, registry, loadedModules,
                    currentModulePath, identityNames, importsBuildTime, importsPerformerEffects,
                )
                (done as? TypeCheckResult.Failure)?.errors
            }
        }
        if (coreInput != null && CoreSwitch.mode == CoreSwitch.Mode.DIFF) pass.rejected = coreRejected
        // A dump of the current core's constraints is asked for: only that core has them.
        if (coreInput != null && CoreSwitch.mode == CoreSwitch.Mode.NEW && importFailureErrors.isEmpty() && !ConstraintDumper.isEnabled && pass.newCore) {
            pass.ranNewCore = true
            when (val core = PhaseTiming.phase(currentModulePath, "core") { CoreRun.tryNew(coreInput, coreScope) }) {
                is CoreResult.Checked -> {
                    val done = PhaseTiming.phase(currentModulePath, "core-finish") {
                        finishNewCore(
                            core.out, parsedModule, module, context, buildResult, importContext, registry, loadedModules,
                            currentModulePath, identityNames, importsBuildTime, importsPerformerEffects,
                        )
                    }
                    if (done is TypeCheckResult.Failure) CoreSwitch.rejectedNew(currentModulePath)
                    if (done is TypeCheckResult.Success) CoreSwitch.handledNew(currentModulePath)
                    if (done != null) { pass.byNewCore = true; return done }
                    CoreSwitch.fellBack(currentModulePath, "a fault found after inference (the current core reports it)")
                }
                is CoreResult.Rejected -> {
                    CoreSwitch.rejectedNew(currentModulePath)
                    pass.byNewCore = true
                    return TypeCheckResult.Failure(
                        errors = coreWorded(core.rejection), typedModule = core.rejection.partial?.typed,
                        expectedTypeAt = core.rejection.expectedTypeAt, importContext = importContext,
                    )
                }
                null -> Unit
            }
        }
        // The current core reads its imports merged.
        if (pass.deferred) throw NeedsMergedImports
        CoreSwitch.currentCoreRan(currentModulePath)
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
        } // end withHashResolver
    }

    /** A module's diagnostics as they are listed: one per place and message, and one per unresolved method call. */
    private fun distinctDiagnostics(errors: List<TypeCheckError>): List<TypeCheckError> {
        val seen = mutableSetOf<Pair<Loc?, String>>()
        return collapseInherentMethodErrors(errors).filter { e -> seen.add(e.loc to e.message) }
    }

    /** Each declaration that performs an effect its type does not say, as the diagnostic its author reads. */
    private fun effectConservationErrors(typed: TypedAstModule): List<TypeCheckError> =
        InvariantChecker.findEffectConservationViolations(typed).map { v ->
            TypeCheckError(
                phase = "EffectConservation",
                message = "'${v.declName}' performs " +
                    v.missing.joinToString(", ") { "`$it`" } +
                    " but its type does not say so" +
                    (if (v.emitted.isEmpty()) " — the declared row is empty"
                     else " — the declared row is only " +
                         v.emitted.joinToString(", ") { "`$it`" }) +
                    ".\nA bare `<...>` is a row VARIABLE standing for what a " +
                    "CALLER's callbacks bring; it cannot stand for an effect this " +
                    "body performs itself.\nName it: `<" +
                    (v.emitted + v.missing).joinToString(", ") +
                    ">`, or `<" + (v.emitted + v.missing).joinToString(", ") +
                    ", ...>` to stay open to a caller's.",
                loc = v.loc,
                code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
            )
        }

    /**
     * What follows inference for a module the new core checked: the same lints,
     * validators and lowering the current core's tree goes through. A fault one of
     * them finds is the module's diagnostic, as it is the current core's. Null when
     * lowering gave no tree.
     */
    private fun finishNewCore(
        out: CoreOutput,
        parsedModule: ParsedModule,
        module: ParsedModule,
        context: TypingContext,
        buildResult: ContextBuilder.BuildResult,
        importContext: ModuleImportContext?,
        registry: DeclarationRegistry,
        loadedModules: Map<ModulePath, TypedModuleResult>,
        currentModulePath: String?,
        identityNames: com.mezze.language.parsedast.DeclIdentity.NameResolver,
        importsBuildTime: com.mezze.language.typechecker.comptime.BuildTimeSummary,
        importsPerformerEffects: com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary,
    ): TypeCheckResult? {
        val substitution = Substitution.empty
        val results = out.types.mapValues { (name, t) ->
            val loads = out.loads[name] ?: return@mapValues com.mezze.language.typechecker.validation.BindingFacts(t)
            com.mezze.language.typechecker.validation.BindingFacts(t, loads.effects, loads.instances, loads.performed)
        }
        val solved = com.mezze.language.typechecker.tree.SolvedModule(
            substitution, emptyMap(), emptySet(), emptySet(), emptyMap(), emptyMap(), out.callArrows, emptyMap(), emptyMap(),
        )
        val emitResult = try {
            emitTypedModuleAndLower(
                parsedModule = parsedModule, module = module, solved = solved, constraintTypes = out.types,
                context = context, buildResult = buildResult, importContext = importContext, registry = registry,
                solver = null, loadedModules = loadedModules,
                isStdlibModule = ModulePathConventions.isStdlib(currentModulePath),
                currentModulePath = currentModulePath, identityNames = identityNames, prebuilt = out.typed,
            )
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            // Inference found nothing wrong, so this is the module's diagnostic: thrown, as the current core throws it.
            throw e
        }
        emitResult.internalFailure?.let { throw it }
        val typed = emitResult.typedModule ?: return null
        InvariantChecker.checkEffectConservation(typed)
        val errors = mutableListOf<TypeCheckError>()
        errors.addAll(effectConservationErrors(typed))
        val validationWarnings = mutableListOf<TypeCheckWarning>()
        val validator = TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
        collectValidationResult(validator.validate(parsedModule, results, substitution, typed), errors, validationWarnings)
        if (errors.isNotEmpty()) {
            return TypeCheckResult.Failure(errors = distinctDiagnostics(errors), typedModule = typed, importContext = importContext)
        }

        val warnings = out.unused.mapTo(mutableListOf()) { u ->
            unusedWarning(
                u.name, u.loc, u.kind,
                slot = if (u.kind != com.mezze.language.typechecker.core.Unused.Kind.PATTERN) null
                    else com.mezze.language.typechecker.validation.patternSlotOf(u.patterns, u.name)
                        ?: com.mezze.language.typechecker.validation.PatternSlot.POSITION,
            )
        }
        DeadCodeLinter.lint(parsedModule).mapTo(warnings) { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        val abilityOps: Map<String, Set<String>> =
            ((importContext?.importedAbilities ?: emptyMap()).values + parsedModule.decls.filterIsInstance<ParsedAbilityDecl>())
                .associate { decl -> decl.name to decl.operations.map { it.name }.toSet() }
        UnusedImportLinter.lint(parsedModule, abilityOps, implementedAbilitiesOf(parsedModule, importContext, loadedModules))
            .mapTo(warnings) { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        val deprecationWarnings = com.mezze.language.typechecker.validation.DeprecationLinter.lint(
            typed, parsedModule, importContext?.metadataByHash ?: emptyMap(),
            effectName = { h ->
                importContext?.effectsByHash?.get(h)?.name
                    ?: parsedModule.decls.filterIsInstance<ParsedEffectDecl>().firstOrNull { it.contentHash == h }?.name
            },
        ).map { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        return TypeCheckResult.Success(
            substitution = substitution, importContext = importContext,
            warnings = warnings + validationWarnings + deprecationWarnings,
            loadedModules = loadedModules,
            abilityImpls = context.getAllAbilityImpls(),
            typedModule = typed,
            loweredFunctions = emitResult.loweredFunctions,
            loweredPerformers = emitResult.loweredPerformers,
            buildTimeSummary = com.mezze.language.typechecker.comptime.BuildTimeSummary.of(typed, importsBuildTime),
            performerEffects = com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary.of(typed, importsPerformerEffects),
            typeContext = out.types,
            resolvedParsedModule = parsedModule,
        )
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

    private fun buildFullRegistry(
        loadedModules: Map<ModulePath, TypedModuleResult>,
        buildResult: ContextBuilder.BuildResult,
        importContext: ModuleImportContext?,
    ): DeclarationRegistry {
        val (cachedEffects, cachedAbilities) = ModuleTypeChecker.cachedEffectsAndAbilities()
        val transitiveEffects = mutableMapOf<String, ParsedEffectDecl>()
        for ((_, mod) in loadedModules) {
            mod.declarationHeaders.filterIsInstance<ParsedEffectDecl>().forEach {
                transitiveEffects[it.name] = it
            }
        }
        transitiveEffects.putAll(cachedEffects)
        val allEffectDeclarations = transitiveEffects +
            buildResult.registry.effectDeclarations +
            (importContext?.importedEffects ?: emptyMap())

        // Types reachable BY NAME stay import-scoped (local + imported), so a
        // user-written type reference still requires its import and name
        // collisions across modules don't leak. But types from every loaded /
        // cached module are also gathered for the registry's HASH map only
        // (#91): an ability-op's declared param type (e.g. `config: Config`
        // from another module) flows into an impl body as a hash-tagged
        // TypeApplication, and expandTypeApplication resolves it by hash there
        // — so the impl doesn't need `Config` imported by name just to check a
        // field access on an un-annotated param.
        // Restricted to modules actually loaded for THIS typecheck (not the
        // shared getAllCachedModules() set), so unrelated modules can't leak in
        // and shadow a same-named type/ability across independent typechecks.
        val transitiveTypesByHash = mutableMapOf<String, ParsedTypeDecl>()
        // …and the same declarations under their qualified spelling, so
        // `std::syntax::Expr` in an annotation resolves to the same declaration
        // `use std::syntax::{ Expr }` would reach. The module path was being
        // discarded here, which is why no resolver knew a qualified name.
        val qualifiedTypeHashes = mutableMapOf<String, Hash>()
        for ((modulePath, mod) in loadedModules) {
            mod.declarationHeaders.filterIsInstance<ParsedTypeDecl>().forEach {
                transitiveTypesByHash[it.name] = it
                it.contentHash?.let { h -> qualifiedTypeHashes["${modulePath.fullPath}::${it.name}"] = h }
            }
        }
        val allTypeDeclarations = buildResult.registry.typeDeclarations +
            (importContext?.importedTypes ?: emptyMap())

        val importedAbilities = importContext?.importedAbilities ?: emptyMap()
        val transitiveAbilities = mutableMapOf<String, ParsedAbilityDecl>()
        for ((_, mod) in loadedModules) {
            mod.declarationHeaders.filterIsInstance<ParsedAbilityDecl>().forEach {
                transitiveAbilities[it.name] = it
            }
        }
        transitiveAbilities.putAll(cachedAbilities)
        // Built-in ability decls (NumAdd, Ord, Eq, …) go in at LOWEST precedence so
        // `2 + 3` resolves `.add` through the class-param-aware ability path even
        // with no `use`. Map-`+` is right-biased: any real decl of the same name on
        // the right wins, and DeclarationRegistry.from dedups the hash index (a
        // built-in and an imported NumAdd share the same contentHash). See #231.
        val allAbilityDeclarations = BuiltInAbilities.getRawAbilityDeclarations() +
            transitiveAbilities + buildResult.registry.abilityDeclarations + importedAbilities

        return DeclarationRegistry.from(
            allTypeDeclarations, allAbilityDeclarations, allEffectDeclarations,
            hashOnlyTypeDecls = transitiveTypesByHash.values,
            qualifiedTypeHashes = qualifiedTypeHashes,
        )
    }

    /** An unused binding's warning: what to write instead, by what bound it. One wording for both cores. */
    private fun unusedWarning(unused: ConstraintResult.UnusedVariable): TypeCheckWarning =
        unusedWarning(
            unused.name, unused.loc,
            when (unused.kind) {
                ConstraintResult.BindingKind.PARAMETER -> com.mezze.language.typechecker.core.Unused.Kind.PARAMETER
                ConstraintResult.BindingKind.PATTERN -> com.mezze.language.typechecker.core.Unused.Kind.PATTERN
                ConstraintResult.BindingKind.LET -> com.mezze.language.typechecker.core.Unused.Kind.LET
            },
            unused.slot,
        )

    /** An unused binding's warning: each kind has its own fix, and a pattern's depends on its [slot]. */
    private fun unusedWarning(
        name: String, loc: Loc?, kind: com.mezze.language.typechecker.core.Unused.Kind,
        slot: com.mezze.language.typechecker.validation.PatternSlot?,
    ): TypeCheckWarning =
        when (kind) {
            com.mezze.language.typechecker.core.Unused.Kind.PARAMETER -> TypeCheckWarning(
                message = "`${name}` is never used. Remove the parameter: its name is the field " +
                    "callers pass, so renaming it would change what they must pass.",
                loc = loc,
                code = com.mezze.language.parsedast.diagnostics.WarningCode.W0103_UNUSED_PARAMETER
            )
            com.mezze.language.typechecker.core.Unused.Kind.PATTERN -> TypeCheckWarning(
                message = when (slot) {
                    com.mezze.language.typechecker.validation.PatternSlot.FIELD ->
                        "`${name}` is never used. Leave the field out and end the pattern with `...` " +
                            "(e.g. `Ok { ... }`, `{ a, ... }`)."
                    com.mezze.language.typechecker.validation.PatternSlot.REST ->
                        "`${name}` is never used. Write `...` without a name."
                    else -> "`${name}` is never used. Write `_` in its place."
                },
                loc = loc,
                code = com.mezze.language.parsedast.diagnostics.WarningCode.W0104_UNUSED_PATTERN_BINDING
            )
            com.mezze.language.typechecker.core.Unused.Kind.LET -> TypeCheckWarning(
                message = "`${name}` is never used. Remove the binding; if the expression must " +
                    "still run for its effect, keep it on its own as a statement.",
                loc = loc,
                code = com.mezze.language.parsedast.diagnostics.WarningCode.W0101_UNUSED_VARIABLE
            )
        }

    private fun collectConstraintWarnings(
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
    private fun checkAbortPayloads(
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

    private fun checkConstructorPayloads(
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

    private fun collectGlobalConstraints(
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

    private fun collectValidationResult(
        result: ValidationResult,
        errors: MutableList<TypeCheckError>,
        warnings: MutableList<TypeCheckWarning>,
    ) {
        when (result) {
            is ValidationResult.Failure -> {
                errors.addAll(result.errors.map { error ->
                    TypeCheckError(
                        phase = "Validation", message = error.message(), loc = error.location(),
                        code = error.code, hints = error.hints, fixHints = error.fixHints,
                    )
                })
            }
            is ValidationResult.Success -> {
                result.warnings.forEach { msg ->
                    warnings.add(TypeCheckWarning(message = msg, loc = null))
                }
            }
        }
    }

    private fun hasImportsParsed(module: ParsedModule): Boolean {
        return module.decls.any { decl ->
            decl is ParsedUseDecl || decl is ParsedPubUseDecl
        }
    }

    /** Codec ability names whose blanket impls a from_json/to_json wrapper needs.
     *  If ANY is already visible, the module imports codec explicitly and we must
     *  NOT re-inject (a duplicate copy perturbs codec derivation). */
    private val codecAbilityNames = setOf(
        "FromJson", "ToJson", "ToJsonUtf8", "Encode", "Decode",
        "EncodeScalar", "DecodeScalar", "EncodeRecord", "DecodeRecord",
    )

    private fun hasCodecInScope(ctx: ModuleImportContext): Boolean =
        ctx.importedAbilities.keys.any { it in codecAbilityNames }

    /**
     * An import-resolution [ModuleError] as a [TypeCheckError], so a failed import
     * joins the module's own diagnostics (with its code, hints and span intact)
     * instead of aborting the check. Only the subtypes that carry a [Loc] anchor
     * the caret; the rest point at the module as a whole.
     */
    private fun com.mezze.language.typechecker.module.ModuleError.toImportTypeCheckError(at: Loc?): TypeCheckError {
        val loc = when (this) {
            is com.mezze.language.typechecker.module.ModuleError.ExportNotFound -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.PrivateExport -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.InternalModuleAccess -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.CircularDependency -> uses.firstOrNull()
            else -> null
        } ?: at
        val cycle = this as? com.mezze.language.typechecker.module.ModuleError.CircularDependency
        return TypeCheckError(
            phase = "ImportResolution",
            message = message ?: "import failed",
            loc = loc,
            errorType = if (cycle != null) ErrorType.MODULE_ERROR else ErrorType.GENERAL,
            metadata = if (cycle != null) mapOf(IMPORT_CYCLE to cycle.cycle.dropLast(1)) else emptyMap(),
            code = code,
            hints = hints,
            fixHints = fixHints,
            // One cycle is one diagnostic, whichever of its modules meets it.
            origin = cycle?.let { com.mezze.language.typechecker.module.ErrorOrigin.cycle(it.message) },
            related = cycle?.uses?.drop(1).orEmpty(),
        )
    }

    /** Whether [d] is an import cycle that both [a] and [b] are in. */
    private fun inOneCycle(d: TypeCheckError, a: String?, b: String): Boolean {
        val members = d.metadata[IMPORT_CYCLE] as? List<*> ?: return false
        return a != null && a in members && b in members
    }

    private var cachedCodecImplContext: ModuleImportContext? = null

    /**
     * Resolve the codec modules and keep ONLY their ability impls + ability decls
     * (plus inherent-impl op metadata) — never their bindings or types, so the
     * opt-in `std::codec::*` NAME surface is unchanged. Cached per TypeChecker.
     * Returns null if the codec modules can't be resolved.
     */
    private fun loadCodecImplContext(importResolver: ImportResolver): ModuleImportContext? {
        cachedCodecImplContext?.let { return it }
        val shareable = !ModuleResolver.hasStdlibOverlay(world)
        if (shareable) codecImplContexts[world]?.let { cachedCodecImplContext = it; return it }
        val src = "use std::codec::core\nuse std::codec::json\n"
        val synthetic = com.mezze.language.parser.MezzeParser().parseParsedModule(src, file = "<codec-impls>")
        val resolved = when (val r = importResolver.resolveImports(synthetic)) {
            is ImportResolutionResult.Success -> {
                val c = r.importContext
                // NOTE: deliberately drop `importedAbilities` — registering the codec
                // ability DECLS (`Format`, `Encode`, `Decode`, …) would shadow a
                // user ability of the same name (a user `ability Format for 'a` +
                // `42.format {}` must NOT resolve to the codec `Format`). We only
                // need the codec IMPLS visible for constraint solving; the ability
                // hashes come from `abilitiesByHash` / the registry. This keeps the
                // injection a pure impl-visibility fallback that cannot collide with
                // user names.
                ModuleImportContext(
                    importedBindings = emptyMap(),
                    importedTypes = emptyMap(),
                    importedAbilities = emptyMap(),
                    importedEffects = emptyMap(),
                    importedImpls = emptyMap(),
                    importedAbilityImpls = c.importedAbilityImpls,
                    abilitiesByHash = c.abilitiesByHash,
                    inherentImplOpReturnTypes = c.inherentImplOpReturnTypes,
                    inherentImplOpParamTypes = c.inherentImplOpParamTypes,
                    inherentImplOpEffects = c.inherentImplOpEffects,
                )
            }
            is ImportResolutionResult.Failure -> null
        }
        cachedCodecImplContext = resolved
        // Built only from `std::codec::core`/`json`: identical for every checker in a
        // world whose stdlib is not overlaid, and it was rebuilt by each new one.
        if (shareable && resolved != null) codecImplContexts[world] = resolved
        return resolved
    }

    private fun loadPreludeModulesInternal(
        importResolver: ImportResolver,
        userImportContext: ModuleImportContext
    ): ModuleImportContext {
        val result = loadPreludeModules(
            importResolver = importResolver,
            userImportContext = userImportContext,
            cachedPreludeContext = cachedPreludeContext,
            onPreludeLoaded = { _, loadedMods ->
                cachedPreludeLoadedModules = loadedMods
            },
        )
        cachedPreludeContext = result
        return result
    }

    private var cachedTypeAliases: Map<String, TypeAliasInfo> = emptyMap()

    fun getTypeAliases(): Map<String, TypeAliasInfo> {
        return cachedTypeAliases
    }

        @JvmOverloads
    fun typeCheck(module: ParsedModule, currentPath: Path, enablePrelude: Boolean = false, modulePath: String? = null): OutputTypeCheckResult {
        TypeVar.resetCounter()
        val result = checkParsedModule(module, currentPath, currentModulePath = modulePath, enablePrelude = enablePrelude)

        return when (result) {
            is TypeCheckResult.Success -> {
                val resolvedImports = buildResolvedImports(result.importContext)
                val structuredWarnings = result.warnings.map { warning ->
                    OutputTypeCheckWarning(warning.message, warning.loc, warning.code)
                }
                OutputTypeCheckResult(
                    resolvedImports = resolvedImports,
                    warnings = structuredWarnings,
                    importedAbilities = result.importContext?.importedAbilities ?: emptyMap(),
                    importedEffects = result.importContext?.importedEffects ?: emptyMap(),
                    importedImpls = result.importContext?.importedImpls ?: emptyMap(),
                    allEffects = result.allEffectsInReach(),
                    performerEffects = result.performerEffects?.byName ?: emptyMap(),
                    loweredFunctions = result.loweredFunctions ?: emptyList(),
                    typedModule = result.typedModule,
                    metadataByHash = result.metadataInReach(),
                    performerRecords = result.loweredPerformers,
                    loadedModules = result.loadedModules.mapValues { (_, m) -> m.typedModule }.filterValues { it != null }.mapValues { (_, v) -> v!! },
                    loadedModuleSources = result.loadedModules
                        .mapNotNull { (path, m) ->
                            val fp = m.filePath ?: return@mapNotNull null
                            val sh = m.sourceHash ?: return@mapNotNull null
                            path to LoadedModuleSource(fp, sh)
                        }.toMap(),
                    expectedTypeAt = result.expectedTypeAt,
                )
            }
            is TypeCheckResult.Failure -> {
                val error = result.errors.firstOrNull()
                    ?: throw TypeCheckError(
                        // Not "unknown": the fault is precisely that a Failure
                        // result carries no diagnostic, which is the compiler
                        // contradicting itself rather than anything about the
                        // program being checked.
                        "Internal compiler error: the typechecker reported failure but " +
                            "recorded no diagnostic, so there is nothing to report about " +
                            "it. This is a bug in the compiler, not an error in your " +
                            "program — please report it. Re-run with --verbose for the " +
                            "full stack trace.",
                        errorType = ErrorType.INTERNAL_ERROR,
                        code = ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE,
                    )
                // EVERY field, `fixHints` above all. This conversion dropped them,
                // and it is `typeCheck`'s only failure exit — so every structured fix
                // the checker computed died here, at the public boundary. The LSP's
                // quick-fixes and `mez check --json`'s `fixHints` array were
                // therefore always empty on this path, while the machinery that
                // produced them worked perfectly one call inside.
                //
                // A copy that enumerates fields silently loses whatever is added
                // later; `toException()` keeps the enumeration in ONE place so the
                // next field cannot go missing the same way.
                throw error.toException()
            }
        }
    }

    data class ParsedModuleCheckResult(
        val module: TypedAstModule,
        val loadedModules: Map<ModulePath, TypedModuleResult>
    )

    fun checkParsedModuleToTyped(
        module: ParsedModule,
        currentPath: Path = Paths.get("."),
        enablePrelude: Boolean = false
    ): TypedAstModule {
        return checkParsedModuleWithDeps(module, currentPath, enablePrelude).module
    }

    fun checkParsedModuleWithDeps(
        module: ParsedModule,
        currentPath: Path = Paths.get("."),
        enablePrelude: Boolean = false
    ): ParsedModuleCheckResult {
        val result = checkParsedModule(module, currentPath, currentModulePath = null, enablePrelude = enablePrelude)
        return when (result) {
            is TypeCheckResult.Success -> {
                val typedModule = result.typedModule
                    ?: throw TypeCheckError(
                        "Internal compiler error: the typecheck pipeline succeeded but " +
                            "emitted no typed module, so there is nothing to hand back. " +
                            "This is a bug in the compiler, not an error in your program — " +
                            "please report it. Re-run with --verbose for the full stack " +
                            "trace.",
                        errorType = ErrorType.INTERNAL_ERROR,
                        code = ErrorCode.I0002_PIPELINE_NO_TYPED_MODULE,
                    )
                ParsedModuleCheckResult(typedModule, result.loadedModules)
            }
            is TypeCheckResult.Failure -> {
                val error = result.errors.firstOrNull()
                    ?: throw TypeCheckError(
                        // Not "unknown": the fault is precisely that a Failure
                        // result carries no diagnostic, which is the compiler
                        // contradicting itself rather than anything about the
                        // program being checked.
                        "Internal compiler error: the typechecker reported failure but " +
                            "recorded no diagnostic, so there is nothing to report about " +
                            "it. This is a bug in the compiler, not an error in your " +
                            "program — please report it. Re-run with --verbose for the " +
                            "full stack trace.",
                        errorType = ErrorType.INTERNAL_ERROR,
                        code = ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE,
                    )
                // EVERY field, `fixHints` above all. This conversion dropped them,
                // and it is `typeCheck`'s only failure exit — so every structured fix
                // the checker computed died here, at the public boundary. The LSP's
                // quick-fixes and `mez check --json`'s `fixHints` array were
                // therefore always empty on this path, while the machinery that
                // produced them worked perfectly one call inside.
                //
                // A copy that enumerates fields silently loses whatever is added
                // later; `toException()` keeps the enumeration in ONE place so the
                // next field cannot go missing the same way.
                throw error.toException()
            }
        }
    }

    companion object {
        /** An import cycle diagnostic's metadata: its modules, from the least, each importing the next. */
        const val IMPORT_CYCLE = "importCycle"

        /** How many checks are running on this thread — imports are checked inside their importer's check. */
        private val checkDepth: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

        /**
         * Run [body] on this thread as part of a check already under way on
         * another: it shares that check's view of the sources rather than
         * starting a new one, which would clear what the other is reading.
         */
        internal fun <T> asPartOfCheck(body: () -> T): T {
            checkDepth.set(checkDepth.get() + 1)
            try {
                return body()
            } finally {
                checkDepth.set(checkDepth.get() - 1)
            }
        }

        /** The world whose check, begun on this thread by [beginContinued], the next outermost check here continues. */
        private val continued = ThreadLocal<World?>()

        /**
         * Start a new view of [world]'s sources that the next outermost
         * [checkParsedModule] on this thread continues instead of starting its own:
         * what was found current, read or checked in between — [asPartOfCheck] —
         * is that check's too. [endContinued] gives the continuation up.
         */
        internal fun beginContinued(world: World) {
            ModuleResolver.beginCheck(world)
            continued.set(world)
        }

        /** No check on this thread continues the one [beginContinued] began. */
        internal fun endContinued() = continued.remove()

        @Volatile
        private var cachedPreludeContext: ModuleImportContext? = null

        @Volatile
        @JvmStatic
        var cachedPreludeLoadedModules: Map<ModulePath, TypedModuleResult>? = null

        internal fun createInitialContext(): TypingContext {
            val crashType = MezzeType.FunctionType(
                MezzeType.RecordType(mapOf("msg" to MezzeType.StringType)),
                MezzeType.VarType(TypeVar.fresh())
            )
            val freeVars = collectFreeTypeVars(crashType)
            val scheme = TypeScheme(
                quantifiedVars = freeVars.toList(),
                constraints = emptyList(),
                type = crashType
            )
            return TypingContext.empty.extendPoly(BindingKey.parse("crash"), scheme)
        }

        fun create(): TypeChecker = TypeChecker()
        fun withContext(context: TypingContext): TypeChecker = TypeChecker(context)
        fun withContext(context: TypingContext, strictTopLevel: Boolean): TypeChecker =
            TypeChecker(context, strictTopLevel)

        /** [loadCodecImplContext] per world — see there. Stdlib-only, so never cleared. */
        private val codecImplContexts = java.util.concurrent.ConcurrentHashMap<World, ModuleImportContext>()

        @JvmStatic
        /**
         * Reset EVERY process-global cache a fresh typecheck should not inherit.
         *
         * This used to clear two of the three, and 285 test files call it as
         * their isolation step while only 10 knew to also clear
         * [ModuleTypeChecker]'s global module cache. The result was a suite that
         * passed in its usual order and failed under a randomised one — a
         * measured example being `AbilityOrphanRulesTest.ability impl is visible
         * when ability is imported`, whose answer depended on which modules an
         * earlier test had left typechecked.
         *
         * One incantation, and it is complete. A new global cache belongs here
         * the day it is added, not the day a shuffled run finds it.
         */
        fun clearCache() {
            ModuleResolver.clearCache()
            TypeCheckCache.clearAll()
            com.mezze.language.typechecker.module.ModuleTypeChecker.clearCache()
        }

        @JvmStatic
        @Deprecated("Use ModuleResolver.getFromCache(world, modulePath)?.parsedModule instead")
        fun getTypedModule(modulePath: String): ParsedModule? {
            // Reads the DEFAULT world: this signature has nowhere to name another,
            // which is part of why it is deprecated.
            return ModuleResolver.getFromCache(World.DEFAULT, modulePath)?.parsedModule
        }
    }

    /**
     * BUG 49b: the LOCAL names of the abilities a selective `use`'s module
     * implements, resolved by identity (the typed impl's ability hash). Asked only for a
     * `use` none of whose items is named, so the body read stays rare.
     */
    private fun implementedAbilitiesOf(
        parsedModule: ParsedModule,
        importContext: ModuleImportContext?,
        loadedModules: Map<ModulePath, TypedModuleResult>,
    ): (ParsedUseDecl) -> Set<String> {
        val ctx = importContext ?: return { emptySet() }
        val localAbilityName by lazy {
            HashMap<Hash, String>().also { m ->
                ctx.abilitiesByHash.forEach { (h, d) -> m[h] = d.name }
                parsedModule.decls.filterIsInstance<ParsedAbilityDecl>().forEach { d -> d.contentHash?.let { m[it] = d.name } }
            }
        }
        return { decl ->
            val path = decl.path as? ParsedUsePath.Selective
            val loaded = path?.let { loadedModules[ModulePath(it.modulePath.segments)] }
            loaded?.typedShell?.abilityImpls.orEmpty().filterNot { it.derived }
                .mapNotNullTo(HashSet()) { impl -> localAbilityName[impl.abilityHash] }
        }
    }


    /**
     * BUG 57: an impl op's body-inferred obligations, written onto the op as if
     * the author had (`desc = { it } -> …it.inner.desc {}…` reads as
     * `with Desc 'a`). Emit's LAYER 1 turns a written `with` into the op's
     * dictionary parameter; an inferred one reached only the use-site solve, so a
     * nested `Wrap (Wrap Int)` ran Wrap's `desc` on the inner Int at run time.
     */
    private fun withInferredImplOpConstraints(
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

}
