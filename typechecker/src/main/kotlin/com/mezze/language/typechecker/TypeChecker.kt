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
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypeScheme
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.typechecker.debug.InvariantChecker
import com.mezze.language.typechecker.hashing.ContentHashComputer
import com.mezze.language.typechecker.module.*
import com.mezze.language.typechecker.phase.*
import com.mezze.language.typechecker.types.withInScopeAliasNames
import com.mezze.language.typechecker.core.CoreInput
import com.mezze.language.typechecker.core.CoreOutput
import com.mezze.language.typechecker.core.CoreRun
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

    /**
     * Set when this checks a module again without its declarations that failed ([priorFailed], of
     * [priorModule], the whole of it): what fails now is put down to those, or the module fails as a whole.
     */
    internal var priorFailed: com.mezze.language.typechecker.module.FailedDeclarations? = null
    internal var priorModule: ParsedModule? = null

    /** Which of [parsedModule]'s declarations failed, by its [own] errors and what it imports that is missing ([imported]). */
    private fun failedOf(
        parsedModule: ParsedModule,
        own: List<TypeCheckError>,
        imported: Map<String, com.mezze.language.typechecker.module.Unparsed>,
    ): com.mezze.language.typechecker.module.FailedDeclarations? {
        val prior = priorFailed ?: return com.mezze.language.typechecker.module.FailedDeclarations.of(parsedModule, own, imported)
        return prior.and(priorModule ?: parsedModule, own, imported)
    }

    internal fun loadPreludeModulesPublic(importResolver: ImportResolver): ModuleImportContext {
        return loadPreludeModulesInternal(importResolver, ModuleImportContext.empty())
    }

    internal fun getCachedPreludeLoadedModules(): Map<ModulePath, TypedModuleResult>? {
        return cachedPreludeLoadedModules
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
    internal fun collapseInherentMethodErrors(errors: List<TypeCheckError>): List<TypeCheckError> {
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
            /**
             * What the module's text shows without its types, found though it failed: unused imports, dead
             * code. `mez check` prints them beside the errors — an unused `parse` is the clue to an undefined `pars`.
             */
            val warnings: List<TypeCheckWarning> = emptyList(),
            /**
             * The module's own check, which passed: it fails only because a module it imports has
             * syntax errors ([errors] are those). What parsed there is what this was checked against.
             */
            val checked: Success? = null,
            /**
             * The module's own declarations that failed to check (and those that use one that did), when its
             * errors are theirs alone: without them, the rest of it checks as written. Null when it failed as a
             * whole — an error in a type, an impl, an import, or one this cannot place.
             */
            val failed: com.mezze.language.typechecker.module.FailedDeclarations? = null,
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
         *
         * A fault raised as a [com.mezze.language.typechecker.TypeCheckError] says so in its metadata under
         * [SUBJECT_TYPE_UNKNOWN], which every conversion to this class carries over.
         */
        val subjectTypeUnknown: Boolean = metadata[SUBJECT_TYPE_UNKNOWN] == true,
        /**
         * Where this diagnostic was first reported (see [com.mezze.language.typechecker.module.ErrorOrigin]):
         * null for the checked module's own, set for one an import reported.
         */
        val origin: com.mezze.language.typechecker.module.ErrorOrigin? = null,
        /** The other places it is about, after [loc]: an import cycle's further `use`s. Rendered as unlabelled secondary spans. */
        val related: List<Loc> = emptyList(),
        /** Spans with what to say at each — see [com.mezze.language.parsedast.diagnostics.Label]. */
        val labels: List<com.mezze.language.parsedast.diagnostics.Label> = emptyList(),
    ) {
        /** [labels], and each [related] place as a secondary label without words: everything the frame shows beside [loc]. */
        fun allLabels(): List<com.mezze.language.parsedast.diagnostics.Label> =
            labels + related.map { com.mezze.language.parsedast.diagnostics.Label(it) }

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
        companion object {
            /** The metadata key a fault sets to `true` when it cannot name the type it is about: see [subjectTypeUnknown]. */
            const val SUBJECT_TYPE_UNKNOWN = "subjectTypeUnknown"
        }

        fun toException(additional: List<com.mezze.language.typechecker.TypeCheckError> = emptyList()): com.mezze.language.typechecker.TypeCheckError =
            com.mezze.language.typechecker.TypeCheckError(
                message = message,
                loc = loc,
                errorType = errorType,
                metadata = metadata,
                code = code,
                hints = hints,
                fixHints = fixHints,
                additional = additional,
                labels = labels,
            )
    }

        @kotlinx.serialization.Serializable
    data class TypeCheckWarning(
        val message: String,
        val loc: Loc? = null,
        val code: com.mezze.language.parsedast.diagnostics.WarningCode? = null,
        /** What to do next, printed as an error's hints are (`= hint: …`). */
        val hints: List<String> = emptyList(),
        /** The edits that act on it: an editor's quick fixes, `mez check --json`'s `fixes`. Kept with the warning's row. */
        @kotlinx.serialization.Transient val fixHints: List<com.mezze.language.parsedast.diagnostics.FixHint> = emptyList(),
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
     * Inference looks a small part of a module's imports up, so the first pass
     * leaves them unmerged ([deferImportContext]). A fault met before inference
     * on that pass is worded by a second pass with the imports merged, which is
     * what the phases before inference read.
     */
    internal class ImportsPass(val defer: Boolean) {
        /** The imports were left unmerged. */
        var deferred = false
        /** Inference was reached. */
        var ranCore = false
        /** The module with its identities, once it has them: a second pass starts from it. */
        var stamped: ParsedModule? = null
    }

    private fun checkParsedModuleInner(
        module: ParsedModule,
        currentPath: Path = Paths.get("."),
        currentModulePath: String? = null,
        enablePrelude: Boolean = false
    ): TypeCheckResult {
        val first = ImportsPass(defer = true)
        val result = try {
            checkModulePass(module, currentPath, currentModulePath, first)
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            // A diagnostic met before inference is worded by a pass with the imports merged, which is what
            // the phases before inference have always read. One past inference is reported as it was.
            if (!first.deferred || first.ranCore) throw e
            null
        }
        if (result != null) return result
        return checkModulePass(first.stamped ?: module, currentPath, currentModulePath, ImportsPass(defer = false))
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
        val module = PhaseTiming.phase(currentModulePath, "desugar-pipes") {
            desugarBigLiteralsInParsedModule(desugarPipesInParsedModule(stamped))
        }

        if (!TypeCheckCache.hasPersistence()) {
            TypeCheckCache.initializeInMemory()
        }

        var importContext: ModuleImportContext? = null
        var loadedModules: Map<ModulePath, TypedModuleResult> = emptyMap()
        // Import-resolution errors from a module whose imports only partially
        // resolved. Folded into `collectedErrors` once it exists, so they are
        // reported alongside any body errors and force a Failure result — the
        // module is still checked for everything else (see the import Failure
        // branch below).
        val importFailureErrors = mutableListOf<TypeCheckError>()
        // An imported module with syntax errors: said once, at its `use`, as a warning (its errors are
        // reported where they are). The names it would declare but does not, as this module imports
        // them: a use of one is not "undefined" — the import says why it is missing.
        val importWarnings = mutableListOf<TypeCheckWarning>()
        // By the name it is imported as: why it is missing, as a name of this module that uses it would be.
        val unparsedImported = HashMap<String, com.mezze.language.typechecker.module.Unparsed>()
        val unparsedQualified = HashMap<String, Pair<String, Map<String, com.mezze.language.typechecker.module.Unparsed>>>()
        // What a `use` in an import cycle, or of a module that failed as a whole, names: missing, and the cycle or the
        // `use` says why (by local name, and by qualifier).
        val cycleNames = HashSet<String>()
        // What every `use` that failed names: its failure is reported at the `use`, and a performer it names is not "unknown" too.
        val failedUseNames = HashSet<String>()
        val cycleQualifiers = HashSet<String>()
        // The impls that failed to check in the modules it imports, each with the module it is in.
        val failedImpls = ArrayList<Pair<String, com.mezze.language.typechecker.module.FailedImpl>>()
        // Whether every import that failed failed only for being incomplete.
        var onlyIncompleteImports = true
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
                // A module whose imports did not all resolve reads them merged: what did resolve is all there is to look up.
                if (pass.defer && complete) {
                    pass.deferred = true
                    return PhaseTiming.phase(currentModulePath, "defer-imports") { deferImportContext(parentContext, importContext!!, inScopeNames) }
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
                    failed.forEach { e ->
                        if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed) { importFailureErrors.addAll(e.diagnostics); onlyIncompleteImports = false }
                        if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleIncomplete) importFailureErrors.addAll(e.diagnostics)
                    }
                    val toldIncomplete = HashSet<String>()
                    val file = module.decls.firstOrNull()?.loc?.file
                    // The import cycles the failed imports report, each by its modules.
                    val cycles = failed.flatMap { e ->
                        when (e) {
                            is com.mezze.language.typechecker.module.ModuleError.CircularDependency -> listOf(e.cycle.dropLast(1))
                            is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed ->
                                e.diagnostics.mapNotNull { d -> (d.metadata[IMPORT_CYCLE] as? List<*>)?.map { it.toString() } }
                            else -> emptyList()
                        }
                    }
                    failed.forEachIndexed { i, e ->
                        // A `use` that closes an import cycle, or of a module that fails by one this module is in: the
                        // cycle is said once, and what this `use` names is not "undefined" at each use of it.
                        val cycle = e is com.mezze.language.typechecker.module.ModuleError.CircularDependency ||
                            (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed &&
                                e.diagnostics.any { d -> inOneCycle(d, currentModulePath, e.modulePath, file) })
                        // So with a module that failed as a whole: its `use` says why, and nothing of it is here.
                        if (cycle || e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed)
                            importResult.at.getOrNull(i)?.let { at -> namesOfUseAt(module, at, cycleNames, cycleQualifiers) }
                        if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed && cycle) return@forEachIndexed
                        if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleIncomplete) {
                            e.qualifier?.let { q -> unparsedQualified[q] = e.modulePath to e.unparsed }
                            for (f in e.failedImpls) if (failedImpls.none { it.second.at == f.at }) failedImpls += e.modulePath to f
                            if (toldIncomplete.add(e.modulePath)) importWarnings.add(TypeCheckWarning(
                                message = e.message ?: "Module '${e.modulePath}' has syntax errors",
                                loc = importResult.at.getOrNull(i),
                                code = com.mezze.language.parsedast.diagnostics.WarningCode.W0601_IMPORTED_MODULE_INCOMPLETE,
                                hints = incompleteHints(e),
                            ))
                            return@forEachIndexed
                        }
                        // A name the module does not have, as it is: what uses it here is missing in turn, and the rest checks.
                        if (e is com.mezze.language.typechecker.module.ModuleError.UnparsedImport) unparsedImported[e.localName] = e.unparsed.reachedAs("${e.modulePath}::${e.itemName}", e.modulePath)
                        else onlyIncompleteImports = false
                        // A module of a cycle another import reports, failed with nothing of its own to say: the cycle is why.
                        val said = if (e is com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed &&
                            e.diagnostics.none { it.metadata.containsKey(IMPORT_CYCLE) }) {
                            cycles.firstOrNull { e.modulePath in it }?.let { e.copy(inCycle = it) } ?: e
                        } else e
                        importFailureErrors.add(said.toImportTypeCheckError(importResult.at.getOrNull(i)))
                        importResult.at.getOrNull(i)?.let { at -> namesOfUseAt(module, at, failedUseNames, HashSet(), within = true) }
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
            // A pass that left its imports unmerged is checked again with them merged, which words the fault as it is.
            if (importFailureErrors.isEmpty() && pass.deferred) throw e
            // Otherwise the declarations' fault is the module's diagnostic, returned as every other one is —
            // not thrown past the callers that read a result.
            // Each problem the check found at once (an impl missing one method and carrying another), not the first alone.
            val own = (listOf(e) + e.additional).map { d ->
                TypeCheckError(
                    phase = "Context", message = d.message, loc = d.loc,
                    code = d.code, hints = d.hints, fixHints = d.fixHints, metadata = d.metadata, labels = d.labels,
                )
            }
            return TypeCheckResult.Failure(
                errors = importFailureErrors + own,
                importContext = importContext,
                warnings = importWarnings,
                // Which of its declarations failed, when it failed only by its own.
                failed = if (onlyIncompleteImports) failedOf(module, own, unparsedImported) else null,
            )
        }
        val context = buildResult.context
        val parsedModule = buildResult.resolvedModule ?: module

        // Cross-module generic-impl coherence: orphan rule (V0406) covers
        // "foreign ability + foreign type" but not "foreign generic +
        // local newtype". Per project_generic_impls_permanent, once a
        // generic impl exists in the dep tree, no concrete specialization
        // is allowed anywhere.
        importContext?.let { ic ->
            val localImpls = parsedModule.decls.filterIsInstance<ParsedImplAbilityDecl>()
            // Only the abilities this module implements are asked about: their impls past the imports, not every one.
            val imported = ic.closureImpls?.let { closure ->
                val out = LinkedHashMap(ic.importedAbilityImpls)
                for (name in localImpls.mapNotNullTo(HashSet()) { it.abilityName }) for ((k, d) in closure.named(name)) out.putIfAbsent(k, d)
                out
            } ?: ic.importedAbilityImpls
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
        val registry = PhaseTiming.phase(currentModulePath, "registry") { buildFullRegistry(loadedModules, buildResult, importContext, module.decls.filterIsInstance<ParsedTypeDecl>().mapTo(HashSet()) { it.name }) }

        // Install the registry-backed hash resolver for the whole module check so
        // WellKnownTypeApp.of resolves a USER/LOCAL declared type's content hash in
        // ONE place — no call site needs to thread it. (Stdlib hashes come from the
        // well-known table; the registry supplies the rest; the hash is a pure fn of
        // the decl and always computable.) See WellKnownTypeApp.withHashResolver.
        // The module each declared type in reach is written in, to tell two same-named types apart in a message.
        val moduleOfType = HashMap<Hash, String>()
        for ((modulePath, mod) in loadedModules) for (d in mod.declarationHeaders) {
            if (d is ParsedTypeDecl) d.contentHash?.let { moduleOfType.putIfAbsent(it, modulePath.fullPath) }
        }
        val here = currentModulePath ?: parsedModule.decls.firstOrNull()?.loc?.file?.let { java.io.File(it).nameWithoutExtension }
        if (here != null) for (d in parsedModule.decls) if (d is ParsedTypeDecl) d.contentHash?.let { moduleOfType[it] = here }
        com.mezze.language.ast.TypeNameQualifier.with({ h -> moduleOfType[h]?.substringAfterLast("::") }) {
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
        // A type named in a `use` group beside a type this module declares under the same name: two
        // declarations the module asked for by one name. (A whole-module import merely brings its names
        // along, and a local declaration outranks those.)
        run {
            val local = parsedModule.decls.filterIsInstance<ParsedTypeDecl>().associateBy { it.name }
            val importedTypeNames = importContext?.explicitlyImportedTypeNames ?: emptySet()
            val clashes = parsedModule.decls.flatMap { d ->
                val path = (d as? com.mezze.language.parsedast.ParsedUseDecl)?.path ?: (d as? com.mezze.language.parsedast.ParsedPubUseDecl)?.path
                ((path as? com.mezze.language.parsedast.ParsedUsePath.Selective)?.items ?: emptyList()).map { path!! to it }
            }.mapNotNull { (path, item) ->
                val name = item.alias ?: item.name
                val decl = local[name] ?: return@mapNotNull null
                if (name !in importedTypeNames) return@mapNotNull null
                TypeCheckError(
                    phase = "Validation",
                    message = "'$name' is imported by name from '${(path as com.mezze.language.parsedast.ParsedUsePath.Selective).modulePath}' and also declared in this module: " +
                        "one name cannot mean both types here.",
                    loc = item.loc,
                    code = ErrorCode.V0701_DUPLICATE_DECLARATION,
                    hints = listOf(
                        "rename the import (`use ${path.modulePath}::{ ${item.name} as Other${item.name} }`), or drop it and write `${path.modulePath.shortName}::${item.name}` through `use ${path.modulePath}`",
                        "or rename this module's type, declared at line ${decl.loc.startLine}",
                    ),
                )
            }
            if (clashes.isNotEmpty()) return TypeCheckResult.Failure(
                errors = importFailureErrors + clashes, importContext = importContext, warnings = importWarnings,
                failed = if (onlyIncompleteImports) failedOf(parsedModule, clashes, unparsedImported) else null,
            )
        }
        run {
            val asWritten = PhaseTiming.phase(currentModulePath, "validate-as-written") { TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
                .validateAsWritten(parsedModule) }
            // A type a module it imports would declare but does not: the import says why, once; a use of it is not
            // "unknown" — what uses it is missing in turn. Named through the module (`lib::Box`), it is said where it is.
            val own = asWritten.mapNotNull { error ->
                val unknown = (error as? com.mezze.language.typechecker.validation.ValidationError.UnknownType)?.typeName
                if (unknown != null && "::" !in unknown && (unknown in unparsedImported || unknown in cycleNames)) return@mapNotNull null
                if (unknown != null && "::" in unknown && unknown.substringBeforeLast("::") in cycleQualifiers) return@mapNotNull null
                if (unknown != null && "::" in unknown) {
                    val (modulePath, names) = unparsedQualified[unknown.substringBeforeLast("::")] ?: (null to null)
                    val why = names?.get(unknown.substringAfterLast("::"))
                    if (why != null) return@mapNotNull TypeCheckError(
                        phase = "ImportResolution", message = why.describe(unknown.substringAfterLast("::"), modulePath!!),
                        loc = error.location(), code = ErrorCode.M0804_MODULE_HAS_ERRORS,
                        metadata = mapOf(com.mezze.language.typechecker.module.FailedDeclarations.UNAVAILABLE to why.reachedAs(unknown, modulePath)),
                    )
                }
                TypeCheckError(
                    phase = "Validation", message = error.message(), loc = error.location(),
                    code = error.code, hints = error.hints, fixHints = error.fixHints, labels = error.labels,
                )
            }
            if (own.isNotEmpty()) {
                return TypeCheckResult.Failure(
                    // A failed import first: it is usually WHY a check here fails (a type
                    // from a module that did not parse is "not a declared type"), and
                    // dropping it reported only the consequence.
                    errors = importFailureErrors + own,
                    importContext = importContext,
                    warnings = importWarnings,
                    failed = if (onlyIncompleteImports) failedOf(parsedModule, own, unparsedImported) else null,
                )
            }
        }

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
        val coreInput = CoreInput(
            parsedModule, context, registry, buildResult, importContext, identityNames, currentModulePath,
            importsPerformerEffects.byName + buildResult.performerAddedEffects,
        )
        val coreScope: (() -> CoreOutput) -> CoreOutput = { body ->
            withInScopeAliasNames(inScopeAliasNames, namedHereTypeNames) { body() }
        }
        // What inference found, as the module's diagnostics, in the order they are listed.
        val coreWorded: (Rejection) -> List<TypeCheckError> = { r ->
            val found = (
                // A performer the failed `use` names is not "unknown" too: that `use`'s error says why.
                r.typing.filterNot { (it.metadata[com.mezze.language.typechecker.core.UNKNOWN_PERFORMER] as? String)?.let(failedUseNames::contains) == true }
                    .map { com.mezze.language.typechecker.module.ImportHints.withPerformerImport(it, parsedModule, identityResolver.catalog) } + r.solving + unparsedUses(r.undefined, unparsedQualified) + checkUndefinedVariables(
                    undefinedVars = r.undefined.filter { u ->
                        !(u.qualifier == null && (u.name in unparsedImported.keys || u.name in cycleNames || u.name in failedUseNames)) && unparsedAt(u, unparsedQualified) == null &&
                            u.qualifier?.fullPath?.let { it in cycleQualifiers } != true
                    },
                    peerBindingNames = r.peers, context = context, registry = registry,
                    implDeclarations = buildResult.implDeclarations, loadedModules = loadedModules, importContext = importContext,
                    parsedModule = parsedModule, catalog = identityResolver.catalog,
                ) + r.after
            ).toMutableList()
            // With every type solved for, the validators still look at what was typed.
            val partial = r.partial
            if (r.solving.isEmpty() && partial != null) try {
                val results = partial.types.mapValues { (_, t) -> com.mezze.language.typechecker.validation.BindingFacts(t) }
                val validator = TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
                collectValidationResult(validator.validate(parsedModule, results, Substitution.empty, partial.typed), found, mutableListOf())
            } catch (e: Exception) {
                // A tree with a fault in it may be one a validator cannot read: the faults found stand.
            }
            distinctDiagnostics(blameFailedImpls(
                com.mezze.language.typechecker.module.ImportCascade.withoutCascades(
                    com.mezze.language.typechecker.module.ImplTargetHints.reword(
                        found, parsedModule, registry.abilityDeclarations.keys, registry.effectDeclarations.keys,
                    ),
                    parsedModule, unparsedImported.keys,
                ),
                failedImpls,
            ))
        }
        pass.ranCore = true
        // Import failures are reported first: they are the root of whatever else the body's check turns up.
        return when (val core = PhaseTiming.phase(currentModulePath, "core") { CoreRun.check(coreInput, coreScope) }) {
            is CoreResult.Checked -> {
                val done = PhaseTiming.phase(currentModulePath, "core-finish") {
                    finishCore(
                        core.out, parsedModule, module, context, buildResult, importContext, registry, loadedModules,
                        currentModulePath, identityNames, importsBuildTime, importsPerformerEffects,
                    )
                }
                // Which of its declarations failed, when it failed only by its own.
                val failed = (done as? TypeCheckResult.Failure)?.takeIf { onlyIncompleteImports }
                    ?.let { failedOf(parsedModule, it.errors, unparsedImported) }
                if (importFailureErrors.isEmpty() && importWarnings.isEmpty()) {
                    if (failed == null) done else (done as TypeCheckResult.Failure).copy(failed = failed)
                } else TypeCheckResult.Failure(
                    errors = distinctDiagnostics(importFailureErrors + ((done as? TypeCheckResult.Failure)?.errors ?: emptyList())),
                    typedModule = (done as? TypeCheckResult.Failure)?.typedModule ?: (done as? TypeCheckResult.Success)?.typedModule, importContext = importContext,
                    warnings = importWarnings + withoutFailedImportWarnings(
                        (done as? TypeCheckResult.Failure)?.warnings ?: (done as? TypeCheckResult.Success)?.warnings ?: emptyList(),
                        importFailureErrors, parsedModule,
                    ),
                    checked = (done as? TypeCheckResult.Success)?.takeIf { onlyIncompleteImports && importWarnings.isNotEmpty() },
                    failed = failed,
                )
            }
            is CoreResult.Rejected -> {
                val own = coreWorded(core.rejection)
                TypeCheckResult.Failure(
                    errors = distinctDiagnostics(importFailureErrors + own), typedModule = core.rejection.partial?.typed,
                    expectedTypeAt = core.rejection.expectedTypeAt, importContext = importContext,
                    warnings = importWarnings + withoutSuggestedImportWarnings(
                        withoutTagWarningsAtErrors(
                            withoutFailedImportWarnings(textWarnings(parsedModule, importContext, loadedModules, prelude = !ModulePathConventions.isStdlib(currentModulePath)), importFailureErrors, parsedModule),
                            own,
                        ),
                        own,
                    ),
                    // Which of its declarations failed, when it failed only by its own.
                    failed = if (onlyIncompleteImports) failedOf(parsedModule, own, unparsedImported) else null,
                )
            }
        }
        } // end withHashResolver
        } // end TypeNameQualifier.with
    }

    /**
     * The module and the reason [u], a qualified name (`lib::two`), names something a module imported
     * whole would declare but does not ([unparsed]: by qualifier, the module and its unparsed names).
     */
    private fun unparsedAt(
        u: com.mezze.language.typechecker.types.UndefinedVariable,
        unparsed: Map<String, Pair<String, Map<String, com.mezze.language.typechecker.module.Unparsed>>>,
    ): Pair<String, com.mezze.language.typechecker.module.Unparsed>? {
        if (unparsed.isEmpty()) return null
        val q = u.qualifier?.fullPath ?: return null
        val (modulePath, names) = unparsed[q] ?: return null
        val name = u.name.substringAfterLast("::")
        return names[name]?.let { modulePath to it }
    }

    /** Each use of a name a module imported whole would declare but does not: why it is missing, where it is used. */
    private fun unparsedUses(
        undefined: List<com.mezze.language.typechecker.types.UndefinedVariable>,
        unparsed: Map<String, Pair<String, Map<String, com.mezze.language.typechecker.module.Unparsed>>>,
    ): List<TypeCheckError> = if (unparsed.isEmpty()) emptyList() else undefined.mapNotNull { u ->
        val (modulePath, why) = unparsedAt(u, unparsed) ?: return@mapNotNull null
        TypeCheckError(
            phase = "ImportResolution",
            message = why.describe(u.name.substringAfterLast("::"), modulePath),
            loc = u.loc,
            code = ErrorCode.M0804_MODULE_HAS_ERRORS,
            // Why a declaration of this module that uses it is missing in turn (FailedDeclarations).
            metadata = mapOf(com.mezze.language.typechecker.module.FailedDeclarations.UNAVAILABLE to why.reachedAs(u.name, modulePath)),
        )
    }

    /**
     * [errors], each that says no impl fits where one of [failed] (an imported module's impl that failed to
     * check) would: said as that impl's fault, where to fix it — not as an impl to write.
     */
    private fun blameFailedImpls(
        errors: List<TypeCheckError>,
        failed: List<Pair<String, com.mezze.language.typechecker.module.FailedImpl>>,
    ): List<TypeCheckError> = if (failed.isEmpty()) errors else errors.map { e ->
        val m = e.metadata[com.mezze.language.typechecker.module.FailedDeclarations.MISSING_IMPL] as? com.mezze.language.typechecker.module.MissingImpl
            ?: return@map e
        val (modulePath, f) = failed.firstOrNull { it.second.answers(m) } ?: return@map e
        val why = f.why.copy(dependsOn = f.why.dependsOn ?: f.label)
        TypeCheckError(
            phase = "ImportResolution",
            message = f.why.describe(f.label, modulePath),
            loc = e.loc,
            code = ErrorCode.M0804_MODULE_HAS_ERRORS,
            hints = listOf(
                if (m.ability != null) "'${m.receiver ?: "the type"}' implements '${m.ability}' in $modulePath once that impl checks"
                else "'${m.receiver ?: "the type"}' has '${m.method}' from $modulePath once that impl checks"
            ),
            metadata = mapOf(com.mezze.language.typechecker.module.FailedDeclarations.UNAVAILABLE to why.reachedAs(f.label, modulePath)),
        )
    }

    /** A module's diagnostics as they are listed: one per place and message, and one per unresolved method call. */
    internal fun distinctDiagnostics(errors: List<TypeCheckError>): List<TypeCheckError> {
        val seen = mutableSetOf<Pair<Loc?, String>>()
        return collapseInherentMethodErrors(errors).filter { e -> seen.add(e.loc to e.message) }
    }

    /** Each declaration that performs an effect its type does not say, as the diagnostic its author reads. */
    internal fun effectConservationErrors(typed: TypedAstModule): List<TypeCheckError> =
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
     * [warnings] less each W0102 on a name whose import failed: the failure's own
     * error already points at that name (or at its whole `use`), and "unused" is
     * noise beside "not found" — removing the name is not the fix it suggests.
     */
    internal fun withoutFailedImportWarnings(
        warnings: List<TypeCheckWarning>,
        importFailures: List<TypeCheckError>,
        parsedModule: ParsedModule? = null,
    ): List<TypeCheckWarning> {
        if (importFailures.isEmpty()) return warnings
        fun Loc.covers(l: Loc): Boolean =
            file == l.file &&
                (startLine < l.startLine || (startLine == l.startLine && startCol <= l.startCol)) &&
                (endLine > l.endLine || (endLine == l.endLine && endCol >= l.endCol))
        // A module that is not found fails every name its `use` lists, though its error points only at the path segment
        // that is wrong: the whole `use` is what failed.
        val uses = parsedModule?.decls?.filterIsInstance<com.mezze.language.parsedast.ParsedUseDecl>().orEmpty()
        val failedAt = importFailures.mapNotNull { e ->
            val at = e.loc ?: return@mapNotNull null
            if (e.code == ErrorCode.M0801_MODULE_NOT_FOUND) uses.firstOrNull { it.loc.covers(at) }?.loc ?: at else at
        }
        return warnings.filterNot { w ->
            val at = w.loc
            w.code == com.mezze.language.parsedast.diagnostics.WarningCode.W0102_UNUSED_IMPORT &&
                at != null && failedAt.any { it.covers(at) }
        }
    }

    /**
     * [warnings] less each "unused import" of a name an error suggests (`prnt` → did you mean `println`): the import
     * is unused only because of the misspelling, and removing it, as the warning says, would undo the fix.
     */
    private fun withoutSuggestedImportWarnings(warnings: List<TypeCheckWarning>, errors: List<TypeCheckError>): List<TypeCheckWarning> {
        val suggested = errors.flatMap { e ->
            e.fixHints.flatMap { f ->
                when (f) {
                    is com.mezze.language.parsedast.diagnostics.FixHint.Rename -> f.candidates
                    is com.mezze.language.parsedast.diagnostics.FixHint.Suggestion -> f.edits.map { it.newText }
                    else -> emptyList()
                }
            }
        }.toSet()
        if (suggested.isEmpty()) return warnings
        return warnings.filterNot { w ->
            w.code == com.mezze.language.parsedast.diagnostics.WarningCode.W0102_UNUSED_IMPORT &&
                suggested.any { w.message.startsWith("Unused import: '$it'") }
        }
    }

    /** [warnings] less each misspelt-tag warning (W0701) where an error starts: the error (V0704) already says it. */
    private fun withoutTagWarningsAtErrors(warnings: List<TypeCheckWarning>, errors: List<TypeCheckError>): List<TypeCheckWarning> {
        val starts = errors.mapNotNull { it.loc?.let { l -> Triple(l.file, l.startLine, l.startCol) } }.toSet()
        if (starts.isEmpty()) return warnings
        return warnings.filterNot { w ->
            w.code == com.mezze.language.parsedast.diagnostics.WarningCode.W0701_LIKELY_MISSPELLED_TAG &&
                w.loc?.let { Triple(it.file, it.startLine, it.startCol) } in starts
        }
    }

    /** The warnings [parsedModule]'s text gives, its types aside: dead code, then unused imports. */
    private fun textWarnings(
        parsedModule: ParsedModule,
        importContext: ModuleImportContext?,
        loadedModules: Map<ModulePath, TypedModuleResult>,
        /** Whether the module has the prelude: then importing one of its abilities is needless. */
        prelude: Boolean,
        /** Each effect a top-level function here performs and leaves unhandled, to that function: known only when inference succeeded. */
        unhandledEffects: Map<String, String> = emptyMap(),
    ): List<TypeCheckWarning> {
        val warnings = ArrayList<TypeCheckWarning>()
        DeadCodeLinter.lint(parsedModule).mapTo(warnings) { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        com.mezze.language.parsedast.diagnostics.ForeignSyntax.interpolationWarnings(parsedModule).mapTo(warnings) {
            TypeCheckWarning(message = it.message, loc = it.loc, code = com.mezze.language.parsedast.diagnostics.WarningCode.W0304_FOREIGN_INTERPOLATION, hints = it.hints)
        }
        val abilityOps: Map<String, Set<String>> =
            ((importContext?.importedAbilities ?: emptyMap()).values + parsedModule.decls.filterIsInstance<ParsedAbilityDecl>())
                .associate { decl -> decl.name to decl.operations.map { it.name }.toSet() }
        UnusedImportLinter.lint(
            parsedModule, abilityOps, implementedAbilitiesOf(parsedModule, importContext, loadedModules), prelude,
            performerEffects = importContext?.importedImpls?.mapValues { it.value.effect.localName }.orEmpty(),
            unhandledEffects = unhandledEffects,
        )
            .mapTo(warnings) { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code, fixHints = it.fixHints) }
        com.mezze.language.typechecker.validation.MisspellingLinter.lint(
            parsedModule, importContext?.importedTypes?.values.orEmpty(), importedLocalNames(importContext),
        ).mapTo(warnings) { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code, fixHints = it.fixHints) }
        return warnings
    }

    /** Every capitalised name [importContext] brings in that is not a tag: performers, effects, abilities, types. */
    private fun importedLocalNames(importContext: ModuleImportContext?): Set<String> {
        if (importContext == null) return emptySet()
        return (importContext.importedBindings.keys.map { it.substringAfterLast("::") } +
            importContext.importedAbilities.keys + importContext.importedEffects.keys + importContext.importedImpls.keys +
            importContext.importedTypes.keys).map { it.substringAfterLast("::") }.toSet()
    }

    /**
     * What follows inference for a module it checked: the lints, validators and
     * lowering its tree goes through. A fault one of them finds is the module's
     * diagnostic.
     */
    private fun finishCore(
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
    ): TypeCheckResult {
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
                parsedModule = parsedModule, module = module, solved = solved,
                context = context, buildResult = buildResult, importContext = importContext, registry = registry,
                loadedModules = loadedModules,
                isStdlibModule = ModulePathConventions.isStdlib(currentModulePath),
                currentModulePath = currentModulePath, identityNames = identityNames, typed = out.typed,
            )
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            // Inference found nothing wrong, so this is the module's diagnostic.
            throw e
        }
        emitResult.internalFailure?.let { throw it }
        val typed = emitResult.typedModule ?: return TypeCheckResult.Failure(errors = listOf(TypeCheckError(
            phase = "Type Checking", message = "The typechecker produced no typed module.", loc = null, code = ErrorCode.I0002_PIPELINE_NO_TYPED_MODULE,
        )), typedModule = null, importContext = importContext)
        InvariantChecker.checkEffectConservation(typed)
        val errors = mutableListOf<TypeCheckError>()
        errors.addAll(effectConservationErrors(typed))
        val validationWarnings = mutableListOf<TypeCheckWarning>()
        val validator = TypeValidator(context, registry, buildResult.implDeclarations, strictTopLevel)
        collectValidationResult(validator.validate(parsedModule, results, substitution, typed), errors, validationWarnings)
        if (errors.isNotEmpty()) {
            return TypeCheckResult.Failure(
                errors = distinctDiagnostics(errors), typedModule = typed, importContext = importContext,
                warnings = withoutTagWarningsAtErrors(textWarnings(parsedModule, importContext, loadedModules, prelude = !ModulePathConventions.isStdlib(currentModulePath)), errors),
            )
        }

        val warnings = out.unused.mapTo(mutableListOf()) { u ->
            unusedWarning(
                u.name, u.loc, u.kind,
                slot = if (u.kind != com.mezze.language.typechecker.core.Unused.Kind.PATTERN) null
                    else com.mezze.language.typechecker.validation.patternSlotOf(u.patterns, u.name)
                        ?: com.mezze.language.typechecker.validation.PatternSlot.POSITION,
                binding = u.binding,
            )
        }
        out.patternWarnings.mapTo(warnings) { TypeCheckWarning(message = it, loc = null) }
        warnings += out.lints
        out.deadHandlers.mapTo(warnings) { d ->
            TypeCheckWarning(
                message = com.mezze.language.typechecker.printing.Faults.unusedHandler(d.performer, d.effect),
                loc = d.loc, code = com.mezze.language.parsedast.diagnostics.WarningCode.W0401_UNUSED_HANDLER,
            )
        }
        warnings += textWarnings(
            parsedModule, importContext, loadedModules, prelude = !ModulePathConventions.isStdlib(currentModulePath),
            unhandledEffects = buildMap {
                for ((name, t) in out.types) (t as? com.mezze.language.ast.MezzeType.FunctionType)?.effects?.effects?.forEach { putIfAbsent(it, name) }
            },
        )
        val deprecationWarnings = com.mezze.language.typechecker.validation.DeprecationLinter.lint(
            typed, parsedModule, importContext?.metadataByHash ?: emptyMap(),
            effectName = { h ->
                importContext?.effectsByHash?.get(h)?.name
                    ?: parsedModule.decls.filterIsInstance<ParsedEffectDecl>().firstOrNull { it.contentHash == h }?.name
            },
        ).map { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        val mustUseWarnings = com.mezze.language.typechecker.validation.MustUseLinter.lint(
            typed, parsedModule, importContext?.metadataByHash ?: emptyMap(),
        ).map { TypeCheckWarning(message = it.message, loc = it.loc, code = it.code) }
        return TypeCheckResult.Success(
            substitution = substitution, importContext = importContext,
            warnings = warnings + validationWarnings + deprecationWarnings + mustUseWarnings,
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

    private fun buildFullRegistry(
        loadedModules: Map<ModulePath, TypedModuleResult>,
        buildResult: ContextBuilder.BuildResult,
        importContext: ModuleImportContext?,
        localTypeNames: Set<String>,
    ): DeclarationRegistry {
        val (cachedEffects, cachedAbilities) = ModuleTypeChecker.cachedEffectsAndAbilities()
        val (transitiveEffects, loadedEffects) = byUniqueName(
            loadedModules.values.flatMap { it.declarationHeaders.filterIsInstance<ParsedEffectDecl>() }, cachedEffects,
        ) { it.contentHash }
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
        // Keyed by HASH: two loaded modules may each declare `Widget`, and keyed
        // by name the later one erased the other from the hash index, so a value
        // of the first could no longer be expanded.
        val transitiveTypesByHash = LinkedHashMap<Hash, ParsedTypeDecl>()
        val transitiveModules = HashMap<String, MutableMap<Hash, String>>()
        // …and the same declarations under their qualified spelling, so
        // `std::syntax::Expr` in an annotation resolves to the same declaration
        // `use std::syntax::{ Expr }` would reach. The module path was being
        // discarded here, which is why no resolver knew a qualified name.
        val qualifiedTypeHashes = mutableMapOf<String, Hash>()
        for ((modulePath, mod) in loadedModules) {
            mod.declarationHeaders.filterIsInstance<ParsedTypeDecl>().forEach {
                val h = it.contentHash ?: return@forEach
                transitiveTypesByHash[h] = it
                transitiveModules.getOrPut(it.name) { LinkedHashMap() }.putIfAbsent(h, modulePath.fullPath)
                qualifiedTypeHashes["${modulePath.fullPath}::${it.name}"] = h
            }
        }
        // A type this module DECLARES is what its bare name means here, whatever
        // an import brought along under the same name.
        val allTypeDeclarations = buildResult.registry.typeDeclarations +
            (importContext?.importedTypes ?: emptyMap()).filterKeys { it !in localTypeNames }
        // A bare name that means two declarations and that nothing in scope
        // settles: refused where it is written, never picked.
        val ambiguousTypeNames = HashMap<String, Set<String>>(importContext?.ambiguousTypes ?: emptyMap())
        for ((name, byHash) in transitiveModules) {
            if (byHash.size > 1 && name !in allTypeDeclarations) ambiguousTypeNames.merge(name, byHash.values.toSet()) { a, b -> a + b }
        }

        val importedAbilities = importContext?.importedAbilities ?: emptyMap()
        val (transitiveAbilities, loadedAbilities) = byUniqueName(
            loadedModules.values.flatMap { it.declarationHeaders.filterIsInstance<ParsedAbilityDecl>() }, cachedAbilities,
        ) { it.contentHash }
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
            ambiguousTypeNames = ambiguousTypeNames,
            hashOnlyAbilityDecls = loadedAbilities,
            hashOnlyEffectDecls = loadedEffects,
        )
    }

    /**
     * Declarations of one kind that the loaded modules (and the checker's cache of
     * headers, [cached]) declare: by bare name only where the name means ONE of
     * them, and all of them for the index by identity. Two loaded modules may each
     * declare `Tick`; keyed by name, the module a loop met last decided what a bare
     * `Tick` meant here, and the other one vanished from the hash index too. A name
     * this module imports or declares is settled by that, above these.
     */
    private fun <D : ParsedDecl> byUniqueName(
        loaded: List<D>, cached: Map<String, D>, hashOf: (D) -> Hash?,
    ): Pair<Map<String, D>, List<D>> {
        fun nameOf(d: D): String = when (d) {
            is ParsedEffectDecl -> d.name
            is ParsedAbilityDecl -> d.name
            else -> error("byUniqueName: ${d::class.simpleName}")
        }
        val byName = LinkedHashMap<String, D>()
        val clashing = HashSet<String>()
        for (d in loaded) {
            val n = nameOf(d)
            val held = byName[n]
            if (held == null) { if (n !in clashing) byName[n] = d }
            else if (held !== d && hashOf(held) != hashOf(d)) { byName.remove(n); clashing += n }
        }
        for ((n, d) in cached) {
            if (n in clashing) continue
            val held = byName[n]
            if (held == null) byName[n] = d
            else if (held !== d && hashOf(held) != hashOf(d)) { byName.remove(n); clashing += n }
        }
        return byName to (loaded + cached.values.filter { nameOf(it) in clashing })
    }

    /** An unused binding's warning: what to write instead, by what bound it. */
    /** An unused binding's warning: each kind has its own fix, and a pattern's depends on its [slot]. */
    internal fun unusedWarning(
        name: String, loc: Loc?, kind: com.mezze.language.typechecker.core.Unused.Kind,
        slot: com.mezze.language.typechecker.validation.PatternSlot?,
        /** A `let`'s `let name = `, on the line its value starts: what removing the binding deletes. */
        binding: Loc? = null,
    ): TypeCheckWarning =
        unusedWarningText(name, loc, kind, slot).copy(fixHints = unusedFixes(name, loc, kind, slot, binding))

    /**
     * The edit an unused binding's warning offers: a `let`'s `let name = ` removed (its expression stays, a statement
     * that still runs), a positional pattern's name replaced by `_`, a list tail's name removed (`...rest` → `...`).
     * A parameter has none — its name is the field its callers pass — nor has a record pattern's field.
     */
    private fun unusedFixes(
        name: String, loc: Loc?, kind: com.mezze.language.typechecker.core.Unused.Kind,
        slot: com.mezze.language.typechecker.validation.PatternSlot?, binding: Loc?,
    ): List<com.mezze.language.parsedast.diagnostics.FixHint> {
        val exact = loc?.takeIf { com.mezze.language.typechecker.module.ImportHints.spans(it, name) }
        return when (kind) {
            com.mezze.language.typechecker.core.Unused.Kind.LET -> listOfNotNull(binding?.let {
                com.mezze.language.parsedast.diagnostics.FixHint.RemoveRange(it, "Remove the binding `$name`, keeping its expression as a statement")
            })
            com.mezze.language.typechecker.core.Unused.Kind.PATTERN -> when (slot) {
                com.mezze.language.typechecker.validation.PatternSlot.FIELD -> emptyList()
                com.mezze.language.typechecker.validation.PatternSlot.REST -> listOfNotNull(exact?.let {
                    com.mezze.language.parsedast.diagnostics.FixHint.RemoveRange(it, "Write `...` without a name")
                })
                else -> listOfNotNull(exact?.let { com.mezze.language.parsedast.diagnostics.FixHint.Rename(it, listOf("_")) })
            }
            com.mezze.language.typechecker.core.Unused.Kind.PARAMETER -> emptyList()
        }
    }

    /** What the W0601 at a `use` of [e] adds: where its errors are, to fix them. */
    private fun incompleteHints(e: com.mezze.language.typechecker.module.ModuleError.ImportedModuleIncomplete): List<String> {
        val first = e.diagnostics.firstOrNull { it.origin == null || it.origin.modulePath == e.modulePath } ?: e.diagnostics.firstOrNull()
        val at = first?.loc?.let { " — the first at ${it.file}:${it.startLine}:${it.startCol}" }.orEmpty()
        val n = e.diagnostics.size
        return listOf("its ${if (n == 1) "error is" else "$n errors are"} reported in `${e.modulePath}`'s own file$at; fix ${if (n == 1) "it" else "them"} there and all of `${e.modulePath}` is imported")
    }

    private fun unusedWarningText(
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

    internal fun collectValidationResult(
        result: ValidationResult,
        errors: MutableList<TypeCheckError>,
        warnings: MutableList<TypeCheckWarning>,
    ) {
        when (result) {
            is ValidationResult.Failure -> {
                errors.addAll(result.errors.map { error ->
                    TypeCheckError(
                        phase = "Validation", message = error.message(), loc = error.location(),
                        code = error.code, hints = error.hints, fixHints = error.fixHints, labels = error.labels,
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
            is com.mezze.language.typechecker.module.ModuleError.UnparsedImport -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.PrivateExport -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.BuiltinImport -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.InternalModuleAccess -> this.loc
            // The segment of the path that is wrong, when the importer could tell which.
            is com.mezze.language.typechecker.module.ModuleError.ModuleNotFound -> this.loc
            is com.mezze.language.typechecker.module.ModuleError.CircularDependency -> uses.firstOrNull()
            else -> null
        } ?: at
        val cycle = this as? com.mezze.language.typechecker.module.ModuleError.CircularDependency
        // A module that fails by an import cycle: its importers' importers are told of that cycle too.
        val failedBy = (this as? com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed)?.diagnostics
            ?.firstNotNullOfOrNull { it.metadata[IMPORT_CYCLE] } ?: (this as? com.mezze.language.typechecker.module.ModuleError.ImportedModuleFailed)?.inCycle
        return TypeCheckError(
            phase = "ImportResolution",
            message = message ?: "import failed",
            loc = loc,
            errorType = if (cycle != null) ErrorType.MODULE_ERROR else ErrorType.GENERAL,
            metadata = if (cycle != null) mapOf(IMPORT_CYCLE to cycle.cycle.dropLast(1)) else if (failedBy != null) mapOf(IMPORT_CYCLE to failedBy) else emptyMap(),
            code = code,
            hints = hints,
            fixHints = fixHints,
            // One cycle is one diagnostic, whichever of its modules meets it.
            origin = cycle?.let { com.mezze.language.typechecker.module.ErrorOrigin.cycle(it.message) },
            related = cycle?.uses?.drop(1).orEmpty(),
        )
    }

    /**
     * Whether [d] is an import cycle that both [a] and [b] are in — [a] the module being checked, known by its
     * path or, when it is checked as a file ([a] null), by one of the cycle's `use`s being in its [file].
     */
    private fun inOneCycle(d: TypeCheckError, a: String?, b: String, file: String? = null): Boolean {
        val members = d.metadata[IMPORT_CYCLE] as? List<*> ?: return false
        if (b !in members) return false
        return if (a != null) a in members else file != null && (listOfNotNull(d.loc) + d.related).any { it.file == file }
    }

    /** What the `use` at [at] in [module] names, as this module uses them: each item by name, a whole module by its qualifier. */
    private fun namesOfUseAt(module: ParsedModule, at: Loc, names: MutableSet<String>, qualifiers: MutableSet<String>, within: Boolean = false) {
        for (d in module.decls) {
            val (path, alias) = when (d) {
                is com.mezze.language.parsedast.ParsedUseDecl -> d.path to d.alias
                is com.mezze.language.parsedast.ParsedPubUseDecl -> d.path to d.alias
                else -> continue
            }
            // [within]: [at] may be any part of the `use` (the segment found wrong), not the `use` itself.
            if (d.loc != at && path.loc != at && !(within && contains(d.loc, at))) continue
            when (path) {
                is com.mezze.language.parsedast.ParsedUsePath.Selective -> path.items.forEach { names += it.alias ?: it.name }
                is com.mezze.language.parsedast.ParsedUsePath.Module -> { qualifiers += alias ?: path.path.shortName; qualifiers += path.path.toString() }
            }
        }
    }

    private fun contains(outer: Loc, inner: Loc): Boolean =
        outer.file == inner.file &&
            (outer.startLine < inner.startLine || (outer.startLine == inner.startLine && outer.startCol <= inner.startCol)) &&
            (outer.endLine > inner.endLine || (outer.endLine == inner.endLine && outer.endCol >= inner.endCol))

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
                    importedAbilityImpls = c.allAbilityImpls(),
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
                    OutputTypeCheckWarning(warning.message, warning.loc, warning.code, warning.hints, warning.fixHints)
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
                // The rest of what the check found rides along, for the reporters that read it ([TypeCheckError.additional]).
                throw error.toException(additional = result.errors.drop(1).map { it.toException() })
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
                // The rest of what the check found rides along, for the reporters that read it ([TypeCheckError.additional]).
                throw error.toException(additional = result.errors.drop(1).map { it.toException() })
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
    internal fun implementedAbilitiesOf(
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

}
