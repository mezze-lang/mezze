package com.mezze.language.typechecker.solving

import com.mezze.language.ast.*
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.types.collectFreeTypeVars
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.printing.ErrorMessageBuilder
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.receiverTypeName
import com.mezze.language.typechecker.types.IdentityVerdict
import com.mezze.language.typechecker.types.identityVerdict
import com.mezze.language.typechecker.types.UnificationResult
import com.mezze.language.typechecker.types.unify
import com.mezze.language.typechecker.types.unifyVariants
import com.mezze.language.typechecker.types.TypeExpansionResult
import com.mezze.language.typechecker.types.expandTypeApplication

class ConstraintSolver(
    private val context: TypingContext,
    private val registry: DeclarationRegistry = DeclarationRegistry.EMPTY,
    /**
     * Impl-body validation mode. When an operator body (`+`, `<`, …) is solved
     * in isolation to resolve its associated-type `'out` before the return-type
     * check, an [Constraint.AbilityRequired] whose impl EXISTS somewhere but is
     * not import-visible at this site must NOT fail — that obligation is properly
     * checked at the use-site/top-level solve. A genuinely-ABSENT impl still
     * fails, which is what lets the `'out` var stay unresolved and the return
     * check reject (soundness). Only [ImplValidator] sets this.
     */
    private val deferExistingAbilityImpls: Boolean = false,
    /**
     * Optional caller-owned codec-impl registry shared across sibling solvers of
     * a single module typecheck. See the field-level note on
     * [AbilityChecker.generatedCodecImpls] for why this must outlive one solver
     * instance. Null means "use a private per-instance map" (safe for isolated
     * solvers whose derivations don't need to reach the emit stage).
     */
    private val sharedGeneratedCodecImpls: MutableMap<com.mezze.language.typedast.Hash, com.mezze.language.typechecker.derive.GeneratedCodecImpl>? = null,
) {
    private fun constraintPriority(c: Constraint): Int = when (c) {
        is Constraint.Equality -> 0
        is Constraint.HasField -> 1
        is Constraint.HasConstructor -> 2
        is Constraint.AbilityRequired,
        is Constraint.AssociatedTypeResolution,
        is Constraint.Subsumes,
        is Constraint.MustBeOpen,
        is Constraint.RecordPatternExhaustive -> 3
        // #160: dispatch by SOLVED receiver type, so run after Equality/HasField
        // have had a chance to pin the receiver tyvar. Deferred until it is
        // concrete (see solveInherentMethodResolve).
        is Constraint.InherentMethodResolve -> 4
        // Applied post-solve only (applyErrorChannelDefaults); never in the
        // priority-sorted worklist. Ordered last as a harmless backstop.
        is Constraint.DefaultAssociatedType -> 5
    }

    // The "subject" type vars a constraint's failure is really about — the
    // receiver whose wrong type triggers the error — read from the RAW
    // (pre-substitution) constraint so the var survives resolution. A HasField
    // failure is about the *record* var, not the fresh var invented for the
    // field's type; keying on the subject lets repeated failures on the same
    // wrongly-resolved receiver (n.foo, n.bar, ...) collapse to one root cause,
    // while incidental result vars (which differ per access) don't defeat it.
    private fun constraintOriginVars(constraint: Constraint): Set<TypeVar> {
        val vars = LinkedHashSet<TypeVar>()
        fun addVarsOf(type: MezzeType) = vars.addAll(collectFreeTypeVars(type))
        when (constraint) {
            // The record/variant being probed is the subject; the field/payload
            // type is a fresh var per access and must NOT gate cascade detection.
            is Constraint.HasField -> addVarsOf(constraint.recordType)
            is Constraint.HasConstructor -> addVarsOf(constraint.variantType)
            is Constraint.MustBeOpen -> addVarsOf(constraint.type)
            is Constraint.RecordPatternExhaustive -> addVarsOf(constraint.recordType)
            // Both sides of an equality/subsumption are equally the subject.
            is Constraint.Equality -> { addVarsOf(constraint.left); addVarsOf(constraint.right) }
            is Constraint.Subsumes -> { addVarsOf(constraint.general); addVarsOf(constraint.specific) }
            is Constraint.AbilityRequired -> vars.add(constraint.typeVar)
            is Constraint.AssociatedTypeResolution -> {
                vars.add(constraint.primaryTypeVar)
                vars.addAll(constraint.associatedTypeVars.values)
            }
            // #160: the receiver is the subject whose wrong/absent type triggers
            // "no <method> for type <T>"; result/args vars are per-call incidentals.
            is Constraint.InherentMethodResolve -> addVarsOf(constraint.receiverType)
            // Never solved in the worklist nor a source of failures, so it has no
            // cascade subject; the binding var is the closest thing.
            is Constraint.DefaultAssociatedType -> addVarsOf(constraint.bindingType)
        }
        return vars
    }

    // A failed constraint whose every origin var is already poisoned reports the
    // same underlying error as the failure that poisoned those vars, so it is a
    // cascade we suppress. A failure that mentions at least one non-poisoned var
    // is (potentially) a fresh, independent error and is kept. Pass the ORIGINAL
    // (pre-substitution) constraint so origin vars survive substitution.
    private fun isCascade(constraint: Constraint): Boolean {
        val vars = constraintOriginVars(constraint)
        return vars.isNotEmpty() && vars.all { it in poisonedVars }
    }

    // Record a just-reported failure's origin vars as poisoned so any downstream
    // constraint depending solely on them is recognised as a cascade. Pass the
    // ORIGINAL (pre-substitution) constraint.
    private fun poison(constraint: Constraint) {
        poisonedVars.addAll(constraintOriginVars(constraint))
    }

    /**
     * Run [round] until a pass reports no progress — the one loop control every
     * deferred-constraint pass in this file uses.
     *
     * Five passes here need this shape, and before it existed each was written out
     * by hand with its own bound (50, 100, `size + 2`, `size + 2`) and no recorded
     * reason for the differences. The fifth was written WITHOUT a loop at all:
     * `finalizeDeferredAbilities` made a single pass over a snapshot, so a chained
     * `having 'out` whose outer resolution needed the inner one to land first was
     * never retried, and `5 |> add_ten {…} |> square {…}` inferred `'a` instead of
     * `Int`. A missing fixpoint is invisible at the call site; a missing call to
     * this function is not.
     *
     * Exhausting [maxRounds] is a hard error, not a truncation. A pass that still
     * reports progress after its budget is two solvers undoing each other's work,
     * and silently returning the half-solved substitution turns that into a wrong
     * inferred type somewhere far away.
     *
     * @param round performs one full pass; returns whether it made progress.
     */
    private inline fun runToFixpoint(maxRounds: Int, what: String, round: () -> Boolean) {
        var rounds = 0
        while (rounds < maxRounds) {
            rounds++
            if (!round()) return
        }
        error(
            "Constraint solving did not converge: $what was still making progress after " +
                "$maxRounds rounds. Each round composes a substitution onto the last, so a " +
                "pass that never reaches a fixpoint means two solvers are undoing each " +
                "other's work. This is a compiler bug rather than a problem with the " +
                "program — please report the source that triggered it."
        )
    }

    private val abilityChecker = AbilityChecker(context, registry, deferExistingAbilityImpls, sharedGeneratedCodecImpls)

    internal fun getGeneratedCodecImpls(): Collection<com.mezze.language.typechecker.derive.GeneratedCodecImpl> = abilityChecker.getGeneratedCodecImpls()

    /** Does format [configType] implement [abilityName]? Lets the codec emitter pick
     *  the optional bulk ScalarSequence fast path (see CodecGenerator). */
    internal fun implementsAbility(abilityName: String, configType: MezzeType): Boolean =
        abilityChecker.implementsAbility(abilityName, configType)

    /**
     * What solving concluded about one ability constraint's arguments. The three
     * answers are genuinely different and a caller must not collapse them:
     * DISCHARGED carries no obligation to anyone, UNSATISFIED is an error, and
     * UNDECIDED is neither — it is the ordinary polymorphic case.
     *
     * They WERE collapsed, into a single "is it discharged" boolean, and the two
     * false answers read alike. Whoever wanted to report the failure could not:
     * `Tryable (Result Int HttpError)` answers false because the variant's row is
     * still open, not because Result has no `Tryable`.
     */
    internal enum class AbilityDischarge { DISCHARGED, UNSATISFIED, UNDECIDED }

    /**
     * DISCHARGED when every one of [typeArgs] is concrete AND an impl of
     * [abilityName] exists for that tuple — such a constraint imposes nothing on a
     * caller, so a finalized function type should not keep it as a residual.
     * UNSATISFIED when the args are concrete and no impl matches. UNDECIDED while
     * any argument is still open, including an open ROW inside a variant: nothing
     * can be concluded until the solve pins it.
     * (Structural builtins like Inspect are always satisfied for a concrete type;
     * user abilities require a matching impl.)
     */
    internal fun abilityConstraintDischarge(
        abilityName: String,
        typeArgs: List<MezzeType>,
        abilityHash: com.mezze.language.typedast.Hash?,
    ): AbilityDischarge {
        if (typeArgs.isEmpty()) return AbilityDischarge.UNDECIDED
        if (!typeArgs.all { abilityChecker.isConcrete(it) }) return AbilityDischarge.UNDECIDED
        return if (abilityChecker.checkAbilityImplementation(abilityName, typeArgs, abilityHash))
            AbilityDischarge.DISCHARGED else AbilityDischarge.UNSATISFIED
    }

    /**
     * The same sentence the discharge path produces, so a constraint found
     * unsatisfiable while generalizing reads identically to one found at a call
     * site — including the "to enable this, implement …" skeleton.
     */
    internal fun describeMissingAbility(abilityName: String, typeArgs: List<MezzeType>): String =
        abilityChecker.generateAbilityErrorMessage(abilityName, typeArgs)

    private val mustBeOpenTypes = mutableSetOf<TypeVar>()
    private val mustBeOpenRowVars = mutableSetOf<RowVar>()
    private val mustBeOpenBindings = mutableSetOf<String>()
    private val patternBasedRowVars = mutableSetOf<RowVar>()

    // #403 payload carve-out: payload vars of CLOSED record patterns on a fresh
    // scrutinee (anonymous variant payload inferred purely from the pattern). Such
    // a payload's field-access tail is an inference artifact, NOT a promise of
    // row-polymorphism — it must CLOSE to the pattern's fields unless a genuinely
    // wider value flowed in. Tracked so solveMustBeOpen / resolveMustBeOpenRowVars
    // can DECLINE to exempt the tail from closing (the exact inverse of the normal
    // MustBeOpen behaviour, which exempts it). See solveMustBeOpen.
    private val closeablePatternInferredTypes = mutableSetOf<TypeVar>()

    // #61 error-recovery: type vars left unresolved by an already-reported
    // failure. A later constraint that fails but depends only on poisoned vars
    // is a cascade of the same root cause, so we suppress its (duplicate) error
    // instead of drowning the real one. This is the "ErrorType sentinel" idea
    // realised as a poisoned-TypeVar set — no new MezzeType variant, so it costs
    // nothing in the exhaustive `when (type)` blocks across the codebase.
    private val poisonedVars = mutableSetOf<TypeVar>()

    // #160: InherentMethodResolve constraints whose receiver hadn't resolved by
    // the end of the main worklist. They may still resolve during later phases
    // (deferred ability inference), so we re-check them after the substitution is
    // complete (see the tail of solve()). Cleared per solve().
    private val deferredInherentLeftovers = mutableListOf<Constraint.InherentMethodResolve>()

    private val variantSolver = VariantSolver(registry, patternBasedRowVars, mustBeOpenRowVars)

    fun getMustBeOpenRowVars(): Set<RowVar> = mustBeOpenRowVars.toSet()

    sealed class SolveResult {
        data class Success(
            val substitution: Substitution,
            val warnings: List<String> = emptyList(),
            val mustBeOpenTypes: Set<TypeVar> = emptySet(),
            val mustBeOpenRowVars: Set<RowVar> = emptySet(),
            val mustBeOpenBindings: Set<String> = emptySet(),
            val patternBasedRowVars: Set<RowVar> = emptySet(),
            // #160: InherentMethodResolve constraints whose receiver never became
            // concrete in THIS solve. The global solve's substitution can lack the
            // per-binding resolution that emit later composes in, so the receiver
            // may still resolve. TypeChecker re-checks these against the COMPOSED
            // (global ∘ per-binding) substitution — only then is a still-tyvar
            // receiver genuinely undispatchable.
            val unresolvedInherentMethods: List<Constraint.InherentMethodResolve> = emptyList(),
            // Ability associated-type bindings resolved this solve, keyed by
            // (abilityName, primary type-var id) → (assocName → resolved type).
            // Populates the inferred function's FunctionAbilityConstraint so
            // ability `having` shows + unifies, mirroring effect associated types.
            val resolvedAssociatedBindings: Map<Pair<String, Int>, Map<String, MezzeType>> = emptyMap()
        ) : SolveResult()

        data class Failure(
            val errors: List<ConstraintError>
        ) : SolveResult()
    }

    /**
     * @param code carried from the [ConstraintResult.Failure] that produced this,
     *   so the classifier can ask what KIND of failure it was instead of matching
     *   the rendered [message]. REQUIRED — a site that drops it silently
     *   downgrades the error to [ErrorCode.UNCATEGORIZED].
     */
    data class ConstraintError(
        val message: String,
        val constraint: Constraint,
        val code: ErrorCode,
        val context: String? = null,
        val hints: List<String> = emptyList(),
        val fixHints: List<FixHint> = emptyList(),
    )

    /**
     * Every type variable in a PARAMETER or RESULT position of some function type in
     * [constraints] — the variables a call site gets to choose, as opposed to the
     * ones that only ever name an intermediate value.
     *
     * A function type's own `abilityConstraints` are deliberately NOT walked: a
     * variable that occurs only there is exactly the ambiguous kind, and walking
     * them would put every one of them back out of reach. See
     * [AbilityChecker.callerDeterminableVars] for what the distinction buys.
     */
    /** The variables in the binding's own parameter and result positions; see the
     *  `surfaceType` parameter of [solve]. */
    private fun surfaceVars(surfaceType: MezzeType?): Set<TypeVar> {
        if (surfaceType == null) return emptySet()
        val acc = LinkedHashSet<Any>()
        if (surfaceType is MezzeType.FunctionType) {
            com.mezze.language.typechecker.constraints.collectVariables(surfaceType.paramType, acc)
            com.mezze.language.typechecker.constraints.collectVariables(surfaceType.returnType, acc)
        } else {
            com.mezze.language.typechecker.constraints.collectVariables(surfaceType, acc)
        }
        return acc.filterIsInstanceTo(LinkedHashSet<TypeVar>())
    }

    private fun functionPositionVars(constraints: List<Constraint>): Set<TypeVar> {
        val out = LinkedHashSet<TypeVar>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
        fun walk(t: MezzeType) {
            if (t.isGround || !seen.add(t)) return
            if (t is MezzeType.FunctionType) {
                val acc = LinkedHashSet<Any>()
                com.mezze.language.typechecker.constraints.collectVariables(t.paramType, acc)
                com.mezze.language.typechecker.constraints.collectVariables(t.returnType, acc)
                acc.filterIsInstanceTo(out)
            }
            t.anyChild { walk(it); false }
        }
        for (c in constraints) c.mapTypes { t -> walk(t); t }
        return out
    }

    /**
     * @param surfaceType the type of the binding these constraints come from, when
     *   the caller knows it. It is NOT redundant with [functionPositionVars]: a
     *   top-level `let add_ten = { x } -> x + 10` puts no function type in its own
     *   constraints at all — the lambda's type is the generator's RESULT, and only
     *   the body's constraints are solved — so without this `'x` looks like an
     *   intermediate and gets defaulted, which froze `add_ten` to `{ x: Int } -> Int`
     *   and made `HavingOutGeneralizationSoundnessTest`'s `f { x = 5.0 }` a type
     *   error. The two sources cover different halves: this one the binding's own
     *   parameters, the walk every lambda and callee underneath them.
     */
    fun solve(rawConstraints: List<Constraint>, surfaceType: MezzeType? = null): SolveResult {
        // Pre-solve simplification: drop reflexive equalities and exact
        // duplicates so the worklist below has fewer constraints to iterate.
        // Provably meaning-preserving — same solution set (see ConstraintSimplifier).
        val constraints = ConstraintSimplifier.simplify(rawConstraints)

        // #61: poison is scoped to a single solve() so a failure in one binding
        // can't suppress an unrelated failure in the next (the solver instance is
        // reused across per-binding solves).
        poisonedVars.clear()
        deferredInherentLeftovers.clear()
        abilityChecker.beginSolve(
            functionPositionVars(constraints) + surfaceVars(surfaceType),
            bindingKnown = surfaceType != null,
        )
        var substitution = Substitution.empty
        val errors = mutableListOf<ConstraintError>()
        val warnings = mutableListOf<String>()

        // Best-effort error-channel DEFAULTS from discharging performs are held out
        // of the main solve entirely; applyErrorChannelDefaults runs them last, once
        // every binding's type is ground. They never constrain the main solution.
        val (defaultAssocConstraints, solvableConstraints) =
            constraints.partition { it is Constraint.DefaultAssociatedType }

        val (inferredEqualities, inferenceErrors) = variantSolver.inferVariantTypes(solvableConstraints)
        collectInferenceErrors(inferenceErrors, constraints, errors)

        val allConstraints = solvableConstraints + inferredEqualities
        val (mustBeOpenConstraints, constraintsAfterOpen) = allConstraints.partition { it is Constraint.MustBeOpen }
        for (constraint in mustBeOpenConstraints) {
            solveConstraint(constraint, substitution)
        }

        val (abilityConstraints, nonAbilityConstraints) = constraintsAfterOpen.partition {
            it is Constraint.AbilityRequired || it is Constraint.AssociatedTypeResolution
        }

        substitution = solveAbilityConstraints(abilityConstraints, substitution, warnings, errors)

        val hcResult = solveHasConstructorFixpoint(nonAbilityConstraints, substitution, warnings, errors)
        substitution = hcResult.substitution
        val remainingHasConstructors = hcResult.remaining
        val otherConstraints = hcResult.other

        resolveMustBeOpenRowVars(substitution)
        DebugLogger.debugSection(Category.ConstraintSolver, "Row Variables") {
            listOf(
                "patternBasedRowVars = $patternBasedRowVars",
                "mustBeOpenRowVars = $mustBeOpenRowVars"
            )
        }
        substitution = variantSolver.closePatternBasedVariants(substitution)

        substitution = solveMainWorklist(remainingHasConstructors + otherConstraints, substitution, warnings, errors)
        // Every equality is solved, so a binding's surface type now says what it
        // really is — the precondition for improving an operand off a known output
        // (see AbilityChecker.improvementPhase).
        abilityChecker.beginImprovementPhase()
        substitution = finalizeDeferredAbilities(substitution, errors)
        // #160: now the substitution is complete (incl. deferred ability
        // inference that pins e.g. `help`'s `'a` to Int). Re-check the inherent
        // methods that couldn't dispatch earlier — most now resolve; only a
        // receiver that STILL isn't concrete is genuinely undispatchable.
        substitution = resolveDeferredInherentMethods(substitution, errors)
        resolveMustBeOpenRowVars(substitution)

        // Best-effort error-channel defaults from discharging performs — run LAST,
        // only if the main solve succeeded, so every binding type is ground. Never
        // produces an error (a shape mismatch is simply skipped).
        if (errors.isEmpty() && defaultAssocConstraints.isNotEmpty()) {
            substitution = applyErrorChannelDefaults(defaultAssocConstraints, substitution)
        }

        return if (errors.isEmpty()) {
            // For each ability associated-type resolution this solve saw, record
            // what each associated var resolved to under the FINAL substitution —
            // concrete (from a matched impl) or still a var (generic fn, prints as
            // `having 'out = 'a`, like effects). Keyed by (abilityName, primary id).
            val resolvedAssociatedBindings = mutableMapOf<Pair<String, Int>, MutableMap<String, MezzeType>>()
            for (c in rawConstraints) {
                if (c !is Constraint.AssociatedTypeResolution) continue
                val bucket = resolvedAssociatedBindings.getOrPut(c.abilityName to c.primaryTypeVar.id) { mutableMapOf() }
                for ((name, tv) in c.associatedTypeVars) {
                    bucket[name.removePrefix("'")] = substitution.apply(MezzeType.VarType(tv))
                }
            }
            SolveResult.Success(
                substitution = substitution,
                warnings = warnings,
                mustBeOpenTypes = mustBeOpenTypes.toSet(),
                mustBeOpenRowVars = mustBeOpenRowVars.toSet(),
                mustBeOpenBindings = mustBeOpenBindings.toSet(),
                patternBasedRowVars = patternBasedRowVars.toSet(),
                unresolvedInherentMethods = deferredInherentLeftovers.toList(),
                resolvedAssociatedBindings = resolvedAssociatedBindings
            )
        } else {
            SolveResult.Failure(errors)
        }
    }

    private fun collectInferenceErrors(
        inferenceErrors: List<Pair<String, ErrorCode>>,
        constraints: List<Constraint>,
        errors: MutableList<ConstraintError>
    ) {
        if (inferenceErrors.isNotEmpty() && constraints.isNotEmpty()) {
            val contextConstraint = constraints.first()
            for ((errorMsg, code) in inferenceErrors) {
                errors.add(ConstraintError(
                    message = errorMsg,
                    constraint = contextConstraint,
                    // Carried from the reporting site. These used to be
                    // UNCATEGORIZED on the grounds that variant inference is not a
                    // solver Failure — but a diagnostic without a code cannot be
                    // asserted on or `--explain`ed, and "Green is not in T" is a
                    // perfectly ordinary V0704.
                    code = code,
                    context = "Variant type inference"
                ))
            }
        }
    }

    private fun solveAbilityConstraints(
        abilityConstraints: List<Constraint>,
        inputSubst: Substitution,
        warnings: MutableList<String>,
        errors: MutableList<ConstraintError>,
    ): Substitution {
        var substitution = inputSubst
        for (constraint in abilityConstraints) {
            val appliedConstraint = applySubstitutionToConstraint(constraint, substitution)
            val result = solveConstraint(appliedConstraint, substitution)

            when (result) {
                is ConstraintResult.Success -> {
                    substitution = result.substitution.compose(substitution)
                    warnings.addAll(result.warnings)
                }
                is ConstraintResult.Failure -> {
                    if (!isCascade(constraint)) {
                        errors.add(ConstraintError(
                            message = result.message,
                            constraint = appliedConstraint,
                            code = result.code,
                            context = appliedConstraint.context,
                            hints = result.hints,
                            fixHints = result.fixHints,
                        ))
                        // Poison so later HasField/worklist constraints on the
                        // same unresolved var don't re-report the same failure.
                        poison(constraint)
                    }
                }
                is ConstraintResult.Deferred -> {}
            }
        }
        return substitution
    }

    private class HasConstructorResult(
        val substitution: Substitution,
        val remaining: List<Constraint.HasConstructor>,
        val other: List<Constraint>
    )

    private fun solveHasConstructorFixpoint(
        nonAbilityConstraints: List<Constraint>,
        inputSubst: Substitution,
        warnings: MutableList<String>,
        errors: MutableList<ConstraintError>
    ): HasConstructorResult {
        val hasConstructorConstraints = nonAbilityConstraints.filterIsInstance<Constraint.HasConstructor>()
        val otherConstraints = nonAbilityConstraints.filter { it !is Constraint.HasConstructor }

        var substitution = inputSubst
        val worklist = hasConstructorConstraints.toMutableList()

        // Each round either removes a constraint or composes a substitution, so
        // one round per constraint plus a confirming no-op pass is the ceiling.
        runToFixpoint(worklist.size + 2, "HasConstructor resolution") {
            var madeProgress = false
            val iterator = worklist.iterator()
            while (iterator.hasNext()) {
                val constraint = iterator.next()
                val appliedConstraint = applySubstitutionToConstraint(constraint, substitution) as Constraint.HasConstructor
                val result = variantSolver.solveHasConstructor(appliedConstraint, substitution, constraint)

                when (result) {
                    is ConstraintResult.Success -> {
                        val newSubst = result.substitution
                        // A SUBSTITUTION CARRYING ONLY A RECORD-ROW BINDING IS STILL PROGRESS.
                        // `recordRowMappings` was left out of this test, so a Success
                        // whose entire content was "this row is now these fields" was
                        // DISCARDED — and pinning an inferred row against a known
                        // record produces exactly that when the row closes to {}.
                        if (newSubst.mappings.isNotEmpty() || newSubst.rowVarMappings.isNotEmpty() ||
                            newSubst.recordRowMappings.isNotEmpty()) {
                            substitution = newSubst.compose(substitution)
                            madeProgress = true
                        }
                        warnings.addAll(result.warnings)
                        iterator.remove()
                    }
                    is ConstraintResult.Failure -> {
                        val constraintType = appliedConstraint.variantType
                        if (constraintType is MezzeType.VarType && !result.terminal) {
                        } else {
                            if (!isCascade(constraint)) {
                                errors.add(ConstraintError(
                                    message = result.message,
                                    constraint = appliedConstraint,
                                    // A constructor that resolves to nothing is its
                                    // own kind of failure, and callers have to be able
                                    // to tell it from an equality mismatch WITHOUT
                                    // matching on the message text — the top-level-expr
                                    // filter in ConstraintGenerator keeps errors by
                                    // typed code, and without one this failure was
                                    // dropped there and the program ran.
                                    code = ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
                                    context = appliedConstraint.context,
                                    hints = result.hints,
                                    fixHints = result.fixHints,
                                ))
                                poison(constraint)
                            }
                            iterator.remove()
                        }
                    }
                    is ConstraintResult.Deferred -> {}
                }
            }
            madeProgress
        }

        return HasConstructorResult(substitution, worklist, otherConstraints)
    }

    private fun resolveMustBeOpenRowVars(substitution: Substitution) {
        for (typeVar in mustBeOpenTypes) {
            val resolved = substitution.apply(MezzeType.VarType(typeVar))
            DebugLogger.debug(Category.ConstraintSolver) { "MustBeOpen typeVar=$typeVar resolved to $resolved" }
            if (resolved is MezzeType.VariantType) {
                resolved.rowVar?.let { mustBeOpenRowVars.add(it) }
                DebugLogger.debug(Category.ConstraintSolver) { "Added rowVar=${resolved.rowVar} to mustBeOpenRowVars" }
            }
            // #403: mirror the record case (open `{ f, ... }` pattern) at the
            // final post-solve pass, so the resolved tail is captured even when the
            // row var was only pinned by later substitution.
            if (resolved is MezzeType.RecordType) {
                resolved.rowVar?.let { mustBeOpenRowVars.add(it) }
                DebugLogger.debug(Category.ConstraintSolver) { "Added record rowVar=${resolved.rowVar} to mustBeOpenRowVars" }
            }
        }
    }

    private fun mergeVariantConstructors(
        originalConstraint: Constraint.Equality,
        appliedEq: Constraint.Equality,
        leftType: MezzeType.VariantType,
        rightType: MezzeType.VariantType,
        substitution: Substitution
    ): Substitution? {
        val isMatchContext = originalConstraint.isMatchCaseContext ||
            originalConstraint.isAlternativesJoin
        val bothOpen = leftType.rowVar != null && rightType.rowVar != null
        val eitherPatternBased = (leftType.rowVar != null && patternBasedRowVars.contains(leftType.rowVar)) ||
                                 (rightType.rowVar != null && patternBasedRowVars.contains(rightType.rowVar))

        if (!isMatchContext && !(bothOpen && !eitherPatternBased)) return null

        return mergeVariantPair(
            leftType,
            rightType,
            substitution,
            attachTo = listOf(originalConstraint.left, originalConstraint.right),
        )
    }

    /**
     * Union two variant groups, and point every variable that named either one
     * at the result.
     *
     * The POLICY half of [mergeVariantConstructors], split out so a NESTED
     * payload gets the same answer as a top-level scrutinee. Arms union at the
     * top because the solver's `Equality` path reaches the caller; a payload is
     * reconciled by `solveHasField`, which unifies the field types directly, so
     * before this was shared `Some { val = Red }` and `Some { val = Pink }` met
     * as a plain mismatch and 5.9 stopped one level down.
     *
     * Every refusal here is shared too, which is the point of sharing rather
     * than duplicating: the identity veto that stops a foreign module's variant
     * being laundered into another's row, and the disjointness rule, now guard
     * the nested path as well.
     *
     * [attachTo] are the types whose variables should receive the union --
     * usually the two sides of whatever constraint brought the groups together.
     * Variables already bound to either group are also found by scanning the
     * substitution, which is how the union reaches a group that arrived through
     * a field type rather than directly.
     */
    private fun mergeVariantPair(
        leftType: MezzeType.VariantType,
        rightType: MezzeType.VariantType,
        substitution: Substitution,
        attachTo: List<MezzeType>,
    ): Substitution? {
        val leftCtors = leftType.constructors.keys
        val rightCtors = rightType.constructors.keys
        if (leftCtors == rightCtors) return null

        // L-01: never merge two provably-DISTINCT declared variants (different
        // content hash). unifyVariants already VETOes this pair; without the same
        // guard here, match-arm inference would union a foreign module's variant
        // into another's row var and launder a foreign constructor. Anonymous /
        // UNDETERMINED identities (genuine row-poly) still merge below.
        if (identityVerdict(leftType.identity, rightType.identity) == IdentityVerdict.DISTINCT) return null

        // Two groups combine when their tags are DISJOINT, and may not when they
        // share one.
        //
        //   | NotFound, BadRequest | + | Cancelled, TimedOut |   combines: every
        //       tag names exactly one side, the union is unambiguous, and a match
        //       over it can be exhaustive. This is what lets two modules' error
        //       types meet in an `if` without either name being imported.
        //   | Timeout, BadRequest | + | Timeout, Cancelled |     does not:
        //       identity is the NAME (9.2), so one name cannot stand for two
        //       groups' members at once. Merging them silently kept the left.
        //
        // A SUBSET pair is not a combine and stays allowed — that is ordinary
        // widening, where the shared tags ARE the same tags.
        val sharedCtors = leftCtors intersect rightCtors
        val nestedCtors = leftCtors.containsAll(rightCtors) || rightCtors.containsAll(leftCtors)
        if (sharedCtors.isNotEmpty() && !nestedCtors) return null

        val mergedConstructors = leftType.constructors.toMutableMap()
        for ((name, dataType) in rightType.constructors) {
            if (name !in mergedConstructors) {
                mergedConstructors[name] = dataType
            }
        }

        val mergedVariant = MezzeType.VariantType(
            constructors = mergedConstructors,
            rowVar = leftType.rowVar ?: rightType.rowVar,
            identity = if (leftType.identity != TypeIdentity.Anonymous) leftType.identity else rightType.identity,
            // CARRIED, and a positional rebuild dropped it. `ascriptionWall` is the
            // only surviving mark that an anonymous group was INVENTED BY A PATTERN
            // once its row has been pinned closed, so a merge that loses it breaks
            // the chain: arms one and two union, the union no longer looks
            // arm-invented, and a THIRD arm cannot join what it should extend
            // (measured: "Constructor(s) 'Pink, Red' not found in | Blue |").
            //
            // A wall is also the restrictive setting, so preserving it when either
            // side had it cannot make a later unification more permissive than it
            // was. Same lesson as the `copy`-not-rebuild note below: a type that
            // gains a channel loses it quietly at every positional construction.
            ascriptionWall = leftType.ascriptionWall || rightType.ascriptionWall,
        )

        val updatedMappings = mutableMapOf<TypeVar, MezzeType>()
        for (side in attachTo) {
            if (side is MezzeType.VarType) {
                updatedMappings[side.variable] = mergedVariant
            }
        }
        for ((typeVar, mappedType) in substitution.mappings) {
            if (mappedType == leftType || mappedType == rightType) {
                updatedMappings[typeVar] = mergedVariant
            }
        }

        // `copy`, not a positional rebuild. This read
        //   Substitution(substitution.mappings + updatedMappings, substitution.rowVarMappings)
        // which names two of the three channels, so every record row extension
        // accumulated so far was DISCARDED whenever a variant merge happened —
        // an open record that had grown a field silently lost it, in a function
        // about variants. Positional construction of a type that gains channels
        // is how that happens quietly.
        return if (updatedMappings.isNotEmpty()) {
            substitution.copy(mappings = substitution.mappings + updatedMappings)
        } else {
            // The merge was computed and there was no variable to attach it to,
            // so it is dropped here. That is the fragile shape `recordRowMappings`
            // was introduced to replace for records — hunting for THE type
            // variable whose binding compares equal to this type, and losing the
            // extension when none matches. Variants still do the hunt.
            null
        }
    }

    private fun solveMainWorklist(
        remainingConstraints: List<Constraint>,
        inputSubst: Substitution,
        warnings: MutableList<String>,
        errors: MutableList<ConstraintError>
    ): Substitution {
        var substitution = inputSubst
        val sortedConstraints = remainingConstraints.sortedBy { constraintPriority(it) }
        val constraintWorklist = sortedConstraints.toMutableList()

        runToFixpoint(constraintWorklist.size + 2, "the main constraint worklist") {
            var madeProgress = false

            DebugLogger.debug(Category.ConstraintSolver) {
                "Worklist iteration, ${constraintWorklist.size} constraints remaining"
            }

            val iterator = constraintWorklist.iterator()
            while (iterator.hasNext()) {
                val constraint = iterator.next()
                val appliedConstraint = applySubstitutionToConstraint(constraint, substitution)

                val result = when (constraint) {
                    is Constraint.HasConstructor -> variantSolver.solveHasConstructor(appliedConstraint as Constraint.HasConstructor, substitution, constraint)
                    else -> solveConstraint(appliedConstraint, substitution)
                }

                when (result) {
                    is ConstraintResult.Success -> {
                        val newSubst = result.substitution
                        if (newSubst.mappings.isNotEmpty() || newSubst.rowVarMappings.isNotEmpty() ||
                            newSubst.recordRowMappings.isNotEmpty()) {
                            substitution = newSubst.compose(substitution)
                            madeProgress = true
                        }
                        warnings.addAll(result.warnings)

                        if (constraint is Constraint.Equality) {
                            val appliedEq = appliedConstraint as Constraint.Equality
                            val leftType = substitution.apply(appliedEq.left)
                            val rightType = substitution.apply(appliedEq.right)

                            if (leftType is MezzeType.VariantType && rightType is MezzeType.VariantType) {
                                val merged = mergeVariantConstructors(constraint, appliedEq, leftType, rightType, substitution)
                                if (merged != null) {
                                    substitution = merged
                                    madeProgress = true
                                }
                            }
                        }

                        iterator.remove()
                    }
                    is ConstraintResult.Failure -> {
                        val constraintType = when (appliedConstraint) {
                            is Constraint.HasField -> appliedConstraint.recordType
                            is Constraint.HasConstructor -> appliedConstraint.variantType
                            else -> null
                        }

                        if (constraintType is MezzeType.VarType) {
                        } else {
                            // #61: suppress cascades — only the root failure (one
                            // whose origin vars aren't all poisoned yet) is
                            // reported; reporting a failure poisons its origin
                            // vars so dependents are recognised as follow-on noise.
                            if (!isCascade(constraint)) {
                                errors.add(ConstraintError(
                                    message = result.message,
                                    constraint = appliedConstraint,
                                    code = result.code,
                                    context = appliedConstraint.context
                                ))
                                poison(constraint)
                            }
                            iterator.remove()
                        }
                    }
                    is ConstraintResult.Deferred -> {}
                }
            }
            madeProgress
        }

        // #160: a chain of deferred InherentMethodResolve constraints (e.g.
        // `x.abs {}.to_str {}` — to_str's receiver is abs's result tyvar) may
        // need SEVERAL passes: to_str only becomes concrete after abs resolves.
        // The main loop above can bail once no *other* constraint makes progress,
        // leaving these Deferred. Re-run the leftovers to a fixpoint, composing
        // each Success so the pinned result/return types reach emit. Success and
        // Failure both remove the constraint (so it's reported at most once);
        // only genuinely-stuck Deferred constraints survive to the sweep below.
        // Nothing else can make progress, so row growth is permitted from here —
        // see [rowGrowthAllowed]. The sweep re-applies the substitution before
        // re-solving, so a row something DID pin is seen as pinned.
        rowGrowthAllowed = true

        runToFixpoint(constraintWorklist.size + 2, "the deferred-constraint sweep") {
            var finalProgress = false
            val it = constraintWorklist.iterator()
            while (it.hasNext()) {
                val constraint = it.next()
                val appliedConstraint = applySubstitutionToConstraint(constraint, substitution)
                val result = when (constraint) {
                    is Constraint.HasConstructor -> variantSolver.solveHasConstructor(appliedConstraint as Constraint.HasConstructor, substitution, constraint)
                    else -> solveConstraint(appliedConstraint, substitution)
                }
                when (result) {
                    is ConstraintResult.Success -> {
                        if (result.substitution.mappings.isNotEmpty() || result.substitution.rowVarMappings.isNotEmpty() ||
                            result.substitution.recordRowMappings.isNotEmpty()) {
                            substitution = result.substitution.compose(substitution)
                        }
                        finalProgress = true
                        it.remove()
                    }
                    is ConstraintResult.Failure -> {
                        if (!isCascade(constraint)) {
                            errors.add(ConstraintError(
                                message = result.message,
                                constraint = appliedConstraint,
                                code = result.code,
                                context = appliedConstraint.context,
                                hints = result.hints,
                                fixHints = result.fixHints,
                            ))
                            poison(constraint)
                        }
                        finalProgress = true
                        it.remove()
                    }
                    is ConstraintResult.Deferred -> { /* wait for another pass */ }
                }
            }
            finalProgress
        }

        // Terminal sweep: whatever is STILL unresolved is a genuine failure.
        // EXCEPTION: a still-Deferred InherentMethodResolve isn't necessarily a
        // failure yet — its receiver may resolve during LATER phases (deferred
        // ability inference pins e.g. help's `'a` to Int only in
        // finalizeDeferredAbilities, AFTER this worklist). Stash those leftovers
        // so solve() can re-check them once the substitution is complete.
        for (constraint in constraintWorklist) {
            val appliedConstraint = applySubstitutionToConstraint(constraint, substitution)
            val result = when (constraint) {
                is Constraint.HasConstructor -> variantSolver.solveHasConstructor(appliedConstraint as Constraint.HasConstructor, substitution, constraint)
                else -> solveConstraint(appliedConstraint, substitution)
            }
            if (result is ConstraintResult.Failure && !isCascade(constraint)) {
                errors.add(ConstraintError(
                    message = result.message,
                    constraint = appliedConstraint,
                    // Stamp a typed code on ability failures so callers can
                    // discriminate them without matching the free-text message
                    // or context (see ConstraintGenerator's top-level-expr filter).
                    code = if (appliedConstraint is Constraint.AbilityRequired)
                        ErrorCode.V0402_ABILITY_NOT_SATISFIED else ErrorCode.UNCATEGORIZED,
                    context = appliedConstraint.context,
                    hints = result.hints,
                    fixHints = result.fixHints,
                ))
                poison(constraint)
            } else if (result is ConstraintResult.Deferred &&
                       constraint is Constraint.InherentMethodResolve) {
                deferredInherentLeftovers.add(constraint)
            } else if (result is ConstraintResult.Deferred &&
                       constraint is Constraint.HasConstructor &&
                       !isCascade(constraint)) {
                // A constructor constraint that is STILL deferred at the terminal
                // sweep had its whole chance: nothing is going to widen the group
                // now. It defers rather than failing in the worklist because a
                // scrutinee can be pinned by its call site before the `if` that
                // produced it has merged its branches, and the arm would then be
                // judged against the first branch's group alone. Reaching here
                // means no merge arrived, so the tag genuinely is not a member.
                //
                // Without this, a deferral that never resolved was dropped in
                // silence and the arm was accepted — the same silent acceptance
                // the escape hatch used to give, by a different route.
                errors.add(ConstraintError(
                    message = result.reason,
                    constraint = appliedConstraint,
                    code = ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
                    context = appliedConstraint.context,
                ))
                poison(constraint)
            }
        }

        return substitution
    }

    /**
     * #160: final re-check of inherent-method dispatch that couldn't resolve
     * during the main worklist. Runs AFTER deferred ability inference, so this
     * solve's substitution is complete. Each leftover is re-solved once:
     *   - Success → compose (pins the call's result/return type for emit).
     *   - Failure → report (a receiver that solved to a non-candidate type).
     *   - Deferred (receiver STILL a tyvar HERE) → not necessarily an error: the
     *     receiver may resolve once the CALLER composes the per-binding
     *     substitution, so it's left in deferredInherentLeftovers for the
     *     TypeChecker's final undispatchability check against the composed subst.
     * Iterated to a fixpoint so method CHAINS (abs then to_str) settle.
     */
    private fun resolveDeferredInherentMethods(
        inputSubst: Substitution,
        errors: MutableList<ConstraintError>
    ): Substitution {
        if (deferredInherentLeftovers.isEmpty()) return inputSubst
        var substitution = inputSubst
        val worklist = deferredInherentLeftovers.toMutableList()

        runToFixpoint(worklist.size + 2, "deferred inherent-method resolution") {
            var progress = false
            val it = worklist.iterator()
            while (it.hasNext()) {
                val constraint = it.next()
                val applied = applySubstitutionToConstraint(constraint, substitution) as Constraint.InherentMethodResolve
                when (val result = solveInherentMethodResolve(applied, substitution)) {
                    is ConstraintResult.Success -> {
                        if (result.substitution.mappings.isNotEmpty() || result.substitution.rowVarMappings.isNotEmpty() ||
                            result.substitution.recordRowMappings.isNotEmpty()) {
                            substitution = result.substitution.compose(substitution)
                        }
                        progress = true
                        it.remove()
                    }
                    is ConstraintResult.Failure -> {
                        if (!isCascade(constraint)) {
                            errors.add(ConstraintError(
                                message = result.message,
                                constraint = applied,
                                context = applied.context,
                                code = ErrorCode.T0206_METHOD_NOT_FOUND,
                            ))
                            poison(constraint)
                        }
                        progress = true
                        it.remove()
                    }
                    is ConstraintResult.Deferred -> { /* still unresolved — see below */ }
                }
            }
            progress
        }

        // Anything STILL Deferred here has a receiver that didn't become
        // concrete in THIS solve's substitution. Don't error yet: the receiver
        // may resolve once the caller composes the per-binding substitution.
        // Keep them in deferredInherentLeftovers for TypeChecker's final check.
        deferredInherentLeftovers.clear()
        deferredInherentLeftovers.addAll(worklist)
        return substitution
    }

    /**
     * Best-effort error-channel DEFAULTS from a discharging `perform`. For each
     * [Constraint.DefaultAssociatedType], resolve both sides under the final
     * substitution; if the solved binding is a [MezzeType.TypeApplication] with
     * the SAME constructor and arity as the handler's suspension shape, unify the
     * two so any still-free var in the binding's argument positions (the error
     * channel) takes the concrete type the shape fixes there.
     *
     * SOUND & NARROW: a unify FAILURE is silently ignored (never an error) and the
     * pass only runs when constructors match, so it can only bind free vars — it
     * never coerces a plain `Int` binding to a Result, never reshapes a
     * non-matching type, and never overrides an already-concrete slot. The shape's
     * own vars were freshened at emit time, so binding them is inert.
     */
    private fun applyErrorChannelDefaults(
        defaults: List<Constraint>,
        inputSubst: Substitution
    ): Substitution {
        var substitution = inputSubst
        for (constraint in defaults) {
            if (constraint !is Constraint.DefaultAssociatedType) continue
            val solvedBinding = substitution.apply(constraint.bindingType)
            val solvedShape = substitution.apply(constraint.shape)
            if (solvedBinding !is MezzeType.TypeApplication || solvedShape !is MezzeType.TypeApplication) continue
            if (solvedBinding.constructor != solvedShape.constructor) continue
            if (solvedBinding.args.size != solvedShape.args.size) continue
            when (val r = unify(solvedBinding, solvedShape, registry)) {
                is UnificationResult.Success -> substitution = r.substitution.compose(substitution)
                is UnificationResult.Failure -> { /* shape mismatch — leave the binding untouched */ }
            }
        }
        return substitution
    }

    private fun finalizeDeferredAbilities(
        inputSubst: Substitution,
        errors: MutableList<ConstraintError>
    ): Substitution {
        var substitution = inputSubst

        val validationResult = abilityChecker.validateAbilityConstraints(substitution)
        if (validationResult != null) {
            errors.add(ConstraintError(
                message = validationResult.message,
                // The deferred re-check has no single AbilityRequired constraint to
                // attach (it validates the accumulated set), so it carries a
                // placeholder Equality. The typed code — NOT the constraint shape or
                // context string — is what callers discriminate on.
                constraint = Constraint.Equality(
                    MezzeType.IntType, MezzeType.IntType, loc = validationResult.loc,
                ),
                code = ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                context = "ability constraint validation",
                hints = validationResult.hints,
                fixHints = validationResult.fixHints,
            ))
        }

        val deferredInference = abilityChecker.getDeferredInference()
        if (deferredInference.isNotEmpty()) {
            val deferredSubst = Substitution(deferredInference.toMap())
            substitution = deferredSubst.compose(substitution)
        }

        // Chained associated types need SEVERAL passes. The OUTER resolution's
        // class-arg tuple IS the inner call's `'out`, which only becomes concrete once
        // the inner one resolves — so `square { x = add_ten { x = 5 } }` needs the
        // inner NumAdd settled before the outer NumMul can match an impl.
        //
        // This used to be a SINGLE pass over a snapshot, which resolved whichever
        // constraint the map happened to yield first and left the other deferred
        // forever; the nested call inferred `'a` instead of Int (and, being map-order
        // dependent, some programs got the right answer by luck). The sibling loop
        // below, resolveDeferredInherentMethods, already iterates for exactly this
        // reason — "to_str only becomes concrete after abs resolves" — and this path
        // never got the same treatment.
        //
        // TWO details make the snapshot wrong, not just slow:
        //  1. solveAssociatedTypeResolution RE-ENQUEUES a constraint it defers, so
        //     work can appear mid-pass that a snapshot taken up front cannot see.
        //     We therefore re-read the map each round. The enqueue dedups per var
        //     (`if (constraint !in queue)`), so the map cannot grow without bound.
        //  2. A DEFERRAL is reported as Success(empty), NOT as ConstraintResult
        //     .Deferred — so the Deferred arm never fires on this path and "made no
        //     progress" is the only usable signal. Progress therefore means the
        //     substitution gained mappings.
        //
        // Convergence: once a constraint resolves, its `'out` var is already mapped,
        // so the next round unifies a concrete type with itself and yields an empty
        // substitution. The round cap is a backstop, matching the sibling's
        // `worklist.size + 2` convention.
        val deferredCount = abilityChecker.getAssociatedTypeResolutionConstraints()
            .values.sumOf { it.size }
        // A Failure is reported at most once even though the constraint is revisited.
        val reportedFailures = mutableSetOf<Constraint.AssociatedTypeResolution>()
        runToFixpoint(deferredCount + 2, "associated-type resolution") {
            var assocProgress = false
            val deferredEntries = abilityChecker.getAssociatedTypeResolutionConstraints().toList()
            DebugLogger.debug(Category.ConstraintSolver) {
                "Associated-type round: ${deferredEntries.size} deferred entries"
            }
            for ((typeVar, deferredConstraints) in deferredEntries) {
                DebugLogger.debug(Category.ConstraintSolver) {
                    "  TypeVar: $typeVar, ${deferredConstraints.size} constraints"
                }
                for (constraint in deferredConstraints.toList()) {
                    val result = abilityChecker.solveAssociatedTypeResolution(constraint, substitution)
                    DebugLogger.debug(Category.ConstraintSolver) {
                        "  Result: $result"
                    }
                    when (result) {
                        is ConstraintResult.Success -> {
                            if (result.substitution.mappings.isNotEmpty() ||
                                result.substitution.recordRowMappings.isNotEmpty()) {
                                DebugLogger.debug(Category.ConstraintSolver) {
                                    "  Composing substitution: ${result.substitution.mappings}"
                                }
                                substitution = result.substitution.compose(substitution)
                                assocProgress = true
                            }
                        }
                        is ConstraintResult.Failure -> {
                            if (reportedFailures.add(constraint) && !isCascade(constraint)) {
                                errors.add(ConstraintError(
                                    message = result.message,
                                    constraint = constraint,
                                    code = result.code,
                                    context = constraint.context
                                ))
                                poison(constraint)
                            }
                        }
                        is ConstraintResult.Deferred -> {}
                    }
                }
            }
            assocProgress
        }

        // A SECOND validation pass, now that deferred inference is composed and the
        // associated-type rounds above have converged. This is BUG 25's fix.
        //
        // Validation SKIPS a constraint whose type is not yet resolved, and
        // resolving is exactly what the work above does. `xs.to_json {}` whose
        // element came from `{ x } -> x * 2` reached the first pass as
        // `ToJson (Seq 'w49)` — outer concrete, element still a variable, because
        // `'w49` is `NumMul`'s associated `'out` and only the rounds above settle
        // it. Skipped there, `checkAbilityImplementation` never ran, so its SIDE
        // EFFECT — synthesising the auto-derived codec impl — never happened. The
        // compiler then saw a fully concrete `Seq Int`, asked for an `Encode`
        // dictionary nobody had generated, and emitted a name-based field read: the
        // program compiled and then died with "Expected record for field 'encode',
        // got: MezzeSeq". Written as `let rows = …` it worked, only because the let
        // settled the element early enough for the first pass to see it.
        //
        // The first pass CANNOT simply be moved here: it also INFERS, and the
        // rounds above consume what it infers (moving it broke
        // `AbilityMethodCallTest` and `AbilityCombinationMatrixTest`, which then
        // saw a `VarType` where a concrete type belonged). So this is additive, and
        // reports only when the first pass found nothing — one failure must not be
        // reported twice.
        val lateValidation = abilityChecker.validateAbilityConstraints(substitution)
        if (lateValidation != null && validationResult == null) {
            errors.add(ConstraintError(
                message = lateValidation.message,
                constraint = Constraint.Equality(
                    MezzeType.IntType, MezzeType.IntType, loc = lateValidation.loc,
                ),
                code = ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                context = "ability constraint validation",
                hints = lateValidation.hints,
                fixHints = lateValidation.fixHints,
            ))
        }
        val lateInference = abilityChecker.getDeferredInference()
        if (lateInference.isNotEmpty()) {
            substitution = Substitution(lateInference.toMap()).compose(substitution)
        }

        return substitution
    }

    internal sealed class ConstraintResult {
        data class Success(
            val substitution: Substitution,
            val warnings: List<String> = emptyList()
        ) : ConstraintResult()

        /**
         * @param code WHICH failure this is, decided by the site that knows.
         *
         * REQUIRED — deliberately has no default. Downstream used to recover the
         * kind by matching the rendered [message] ("does not have field",
         * "payload type mismatch", …), so rewording a diagnostic silently
         * reclassified the error it described. Every site here already knows what
         * it found; the code is that knowledge, written down.
         *
         * [ErrorCode.UNCATEGORIZED] is a real answer, not a blank: it means "this
         * failure is not yet final". A `HasField` failure comes in two kinds that
         * must be treated oppositely — the field is ABSENT (the receiver is a
         * scalar, an opaque newtype, or a record without it), which can never
         * become valid later and must be reported; or the field's TYPE has not
         * been reconciled yet, which the global solver owns and which must stay
         * deferred. The top-level-expression filter in ConstraintGenerator keeps
         * errors by typed code, so only the first may carry one.
         */
        data class Failure(
            val message: String,
            val code: ErrorCode,
            val terminal: Boolean = false,
            /**
             * "What to do next", from the site that knows. The message says what
             * went wrong; a hint says how to fix it, and only the solver site has
             * the facts — which module holds the impl, which performer handles the
             * effect. Rendered as `= hint:` lines under the snippet.
             */
            val hints: List<String> = emptyList(),
            /** The same advice, machine-actionable, for an editor quick fix. */
            val fixHints: List<FixHint> = emptyList(),
        ) : ConstraintResult()

        data class Deferred(val reason: String) : ConstraintResult()
    }

    private fun solveConstraint(constraint: Constraint, currentSubst: Substitution): ConstraintResult {
        return when (constraint) {
            is Constraint.Equality -> solveEquality(constraint)
            is Constraint.AbilityRequired -> abilityChecker.solveAbilityRequired(constraint)
            is Constraint.AssociatedTypeResolution -> abilityChecker.solveAssociatedTypeResolution(constraint, currentSubst)
            is Constraint.Subsumes -> solveSubsumes(constraint)
            is Constraint.HasField -> solveHasField(constraint, currentSubst)
            is Constraint.HasConstructor -> variantSolver.solveHasConstructor(constraint, currentSubst)
            is Constraint.MustBeOpen -> solveMustBeOpen(constraint, currentSubst)
            is Constraint.RecordPatternExhaustive -> solveRecordPatternExhaustive(constraint, currentSubst)
            is Constraint.InherentMethodResolve -> solveInherentMethodResolve(constraint, currentSubst)
            // Applied in a dedicated post-solve pass (applyErrorChannelDefaults),
            // never in the main worklist — a no-op here is a defensive backstop.
            is Constraint.DefaultAssociatedType -> ConstraintResult.Success(Substitution.empty)
        }
    }

    /**
     * #160: pick an inherent-method impl by the SOLVED receiver type, then unify
     * the call's args/return against that impl's signature. Deferred until the
     * receiver is concrete; a receiver that resolves to a type with no matching
     * candidate is a real error (dispatch would have no runtime impl).
     */
    private fun solveInherentMethodResolve(
        constraint: Constraint.InherentMethodResolve,
        currentSubst: Substitution
    ): ConstraintResult {
        val receiver = currentSubst.apply(constraint.receiverType)
        if (receiver is MezzeType.VarType) {
            return ConstraintResult.Deferred("Waiting for receiver type of .${constraint.methodName} to resolve")
        }

        // #280/F2: prefer the SOLVED receiver's declaration hash (rename-safe,
        // module-distinct) so two same-named inherent-method candidates from
        // different modules pick correctly instead of by first-name-match. Name
        // only when the receiver has no hash (builtins).
        val receiverHash = ((receiver as? MezzeType.VariantType)?.identity as? TypeIdentity.Declared)?.hash
            ?: ((receiver as? MezzeType.TypeApplication)?.identity as? TypeIdentity.Declared)?.hash
        val typeName = receiverTypeName(receiver)
        // BUG 1: most-specific hash first (applied before constructor), so an
        // `impl Result PyForeign IErr` outranks a generic `impl Result 'a 'e`
        // structurally instead of via the mangled-name ladder below.
        val picked = com.mezze.language.typechecker.util
            .pickByReceiverHash(receiver, constraint.candidates, { it.targetType }) { it.targetTypeHash }
            ?: run {
                // Specificity ladder: mangled name first (`Result_A_B` for a
                // concrete-arg TypeApplication), constructor-only fallback second
                // (`Result` matches the generic `impl Result 'a 'e`). Keeps the
                // deferred solver in sync with legacyInherentImplHash /
                // DispatchResolver — all three ladders must agree.
                var found: Constraint.InherentMethodCandidate? = null
                for (name in com.mezze.language.typechecker.util.receiverTypeNames(receiver)) {
                    found = constraint.candidates.firstOrNull { it.targetTypeName == name }
                    if (found != null) break
                }
                found
            }
        if (picked == null) {
            val shown = typeName ?: prettyPrintType(receiver)
            val known = constraint.candidates.map { it.targetTypeName }.distinct().joinToString(", ")
            return ConstraintResult.Failure(
                "No inherent method '${constraint.methodName}' for type '$shown' (candidates: $known)",
                code = ErrorCode.T0206_METHOD_NOT_FOUND,
                terminal = true
            )
        }

        val fn = picked.methodType as? MezzeType.FunctionType
            ?: return ConstraintResult.Failure(
                "Inherent method '${constraint.methodName}' on '${picked.targetTypeName}' is not a function",
                code = ErrorCode.T0206_METHOD_NOT_FOUND,
                terminal = true
            )
        val fullParams = (fn.paramType as? MezzeType.RecordType)?.fields ?: emptyMap()
        val strippedParamType = MezzeType.RecordType(
            fields = fullParams.filterKeys { it != Keywords.IT },
            rowVar = null
        )

        var subst = Substitution.empty
        // args must match the picked impl's non-`it` params …
        when (val r = unify(subst.apply(constraint.argsType), subst.apply(strippedParamType), registry)) {
            is UnificationResult.Success -> subst = r.substitution.compose(subst)
            is UnificationResult.Failure -> return ConstraintResult.Failure(
                "Arguments to '${constraint.methodName}' don't match impl for '${picked.targetTypeName}': ${r.message}",
                code = r.code,
            )
        }
        // … and the call's result type is the picked impl's return type.
        when (val r = unify(subst.apply(constraint.resultType), subst.apply(fn.returnType), registry)) {
            is UnificationResult.Success -> subst = r.substitution.compose(subst)
            is UnificationResult.Failure -> return ConstraintResult.Failure(
                "Return type of '${constraint.methodName}' for '${picked.targetTypeName}' mismatch: ${r.message}",
                code = r.code,
            )
        }
        return ConstraintResult.Success(subst)
    }

    private fun solveEquality(constraint: Constraint.Equality): ConstraintResult {
        // Effects are tracked separately (on arrows, threaded through the
        // ConstraintResult collector), never on the value types an Equality
        // relates — so unification here concerns only the value shapes. Effect
        // -> pure laundering is caught by arrow unification (#215).
        val left = constraint.left
        val right = constraint.right

        DebugLogger.debug(Category.ConstraintSolver) {
            "solveEquality: $left = $right (${constraint.context})"
        }

        val result = unify(left, right, registry)

        DebugLogger.debug(Category.ConstraintSolver) { "  result: $result" }

        return when (result) {
            is UnificationResult.Success -> {
                ConstraintResult.Success(result.substitution)
            }
            is UnificationResult.Failure -> {
                val betterMessage = ErrorMessageBuilder.generateBetterErrorMessage(constraint.left, constraint.right, constraint.context, constraint.errorContext, com.mezze.language.typechecker.printing.Mismatch(result.message, result.type1, result.type2, result.code))
                ConstraintResult.Failure(betterMessage, code = result.code)
            }
        }
    }

    private fun solveSubsumes(constraint: Constraint.Subsumes): ConstraintResult {
        val result = unify(constraint.general, constraint.specific, registry)

        return when (result) {
            is UnificationResult.Success -> ConstraintResult.Success(result.substitution)
            is UnificationResult.Failure -> ConstraintResult.Failure(
                "Type ${prettyPrintType(constraint.specific)} is not compatible with ${prettyPrintType(constraint.general)}: ${result.message}",
                code = result.code,
            )
        }
    }

    private fun solveMustBeOpen(constraint: Constraint.MustBeOpen, currentSubst: Substitution): ConstraintResult {
        val type = constraint.type

        constraint.bindingName?.let { mustBeOpenBindings.add(it) }

        if (type is MezzeType.VarType) {
            // #403 payload carve-out: a CLOSED record pattern on a fresh scrutinee
            // does NOT keep its payload row open — the tail is a pattern-inference
            // artifact, closed by closeGeneratedRowVars like any other generated
            // record tail (declining to exempt it below IS the close). Record the
            // var so the post-solve pass agrees, and skip the exemption. A wider
            // value that genuinely flows in unifies the payload with a RECORD
            // carrying the extra fields; that record's OWN row var (if any) governs
            // openness independently, so the wider-value case is unaffected.
            if (constraint.closeableIfPatternInferred) {
                closeablePatternInferredTypes.add(type.variable)
                return ConstraintResult.Success(Substitution.empty)
            }

            mustBeOpenTypes.add(type.variable)

            val resolved = currentSubst.apply(type)
            if (resolved is MezzeType.VariantType) {
                resolved.rowVar?.let { mustBeOpenRowVars.add(it) }
            }
            // #403: an OPEN record pattern (`{ f, ... }`) is the user's explicit
            // request to keep the destructured record's row open, so its
            // field-access-derived tail must NOT be closed. Same treatment as an
            // open variant scrutinee above.
            if (resolved is MezzeType.RecordType) {
                resolved.rowVar?.let { mustBeOpenRowVars.add(it) }
            }
        }

        return ConstraintResult.Success(Substitution.empty)
    }

    private fun solveRecordPatternExhaustive(
        constraint: Constraint.RecordPatternExhaustive,
        currentSubst: Substitution
    ): ConstraintResult {
        val resolvedType = currentSubst.apply(constraint.recordType)

        if (resolvedType is MezzeType.VarType) {
            return ConstraintResult.Success(Substitution.empty)
        }

        val recordType = when (resolvedType) {
            is MezzeType.RecordType -> resolvedType
            is MezzeType.TypeApplication -> {
                when (val expansion = expandTypeApplication(resolvedType, registry)) {
                    is TypeExpansionResult.Record -> expansion.recordType
                    is TypeExpansionResult.Newtype -> {
                        expansion.payloadType as? MezzeType.RecordType
                            ?: return ConstraintResult.Success(Substitution.empty)
                    }
                    else -> {
                        return ConstraintResult.Success(Substitution.empty)
                    }
                }
            }
            else -> {
                return ConstraintResult.Success(Substitution.empty)
            }
        }

        val recordFieldNames = recordType.fields.keys
        val uncoveredFields = recordFieldNames - constraint.patternFields

        if (uncoveredFields.isNotEmpty()) {
            val fieldList = uncoveredFields.sorted().joinToString(", ")
            return ConstraintResult.Failure(
                "Non-exhaustive record pattern: missing field${if (uncoveredFields.size > 1) "s" else ""} $fieldList. " +
                "Use { ${constraint.patternFields.joinToString(", ")}, ... } to ignore extra fields.",
                code = ErrorCode.V0602_NON_EXHAUSTIVE_RECORD_PATTERN,
            )
        }

        return ConstraintResult.Success(Substitution.empty)
    }

    /**
     * Receivers a METHOD call grew a row on — see [Constraint.HasField.methodCallee].
     * The per-binding propagation leaves these alone: the shape types the call,
     * but it is not a record the program has.
     */
    /**
     * GROWING AN OPEN ROW IS A LAST RESORT. False for the main worklist, true
     * once the deferred sweep runs — i.e. once nothing else can make progress.
     *
     * Inventing a field on an inferred open record is how `{ r } -> r.x` types at
     * all, so it has to happen. But done EAGERLY it happens before anything can
     * pin the row, and then it is indistinguishable from reading a field nobody
     * has:
     *
     *     pub let pass = { r } -> if r.x > 0 then r else r
     *     pub let a = {} -> (pass { r = { x = 1 } }).zzz          ## read `'a`
     *     pub let b: { x: Int, q: Str } = pass { r = { x = 1 } }  ## ACCEPTED
     *
     * `b` is the sharp one: the annotation was absorbed, so `b.q` is a `Str` the
     * value does not have. Both are accepted INLINE and both are already refused
     * when the call is written as its own binding — the same program, differing
     * only in what the solver happens to reach first. So the defect was never
     * about openness; it was about growing before looking.
     *
     * The deferred sweep re-applies the substitution to each constraint before
     * re-solving it, so by the time growth is permitted the argument has pinned
     * the row and the field is either genuinely there or genuinely absent.
     */
    private var rowGrowthAllowed = false

    internal val methodGrownReceiverVars = mutableSetOf<TypeVar>()

    private fun solveHasField(constraint: Constraint.HasField, currentSubst: Substitution = Substitution.empty): ConstraintResult {
        if (constraint.methodCallee) {
            methodGrownReceiverVars.addAll(collectFreeTypeVars(constraint.recordType))
            methodGrownReceiverVars.addAll(collectFreeTypeVars(currentSubst.apply(constraint.recordType)))
        }
        if (constraint.completionOnly) {
            // Only a receiver that is ALREADY a concrete record with this field
            // can be completed here. Anything else is left alone: the per-binding
            // solve has had its go, and this pass exists to finish what became
            // knowable since, not to infer or to re-judge.
            val recv = currentSubst.apply(constraint.recordType)
            val present = (recv as? MezzeType.RecordType)?.fields?.get(constraint.fieldName)
                ?: return ConstraintResult.Deferred("completion pass: receiver is not a concrete record with this field")
            return when (val r = unify(present, currentSubst.apply(constraint.fieldType), registry)) {
                is UnificationResult.Success -> ConstraintResult.Success(r.substitution)
                is UnificationResult.Failure -> ConstraintResult.Deferred("completion pass: ${r.message}")
            }
        }
        // THE RECEIVER IS SUBSTITUTED, as the completion branch above already
        // does. Taken raw, this path cannot see a row that something else has
        // already bound — so it read the ORIGINAL open record and grew it again:
        //
        //     pub let pass = { r } -> if r.x > 0 then r else r
        //     pub let p = {} -> (pass { r = { x = 1, y = 2 } }).y
        //
        // `.y` read `'a` and not `Int`, for a field THE ARGUMENT SUPPLIED. The
        // call had bound the row to `{ y: Int }`; this solve never looked, minted
        // a fresh field type and extended the row a second time. The absent-field
        // case is the same defect wearing a worse hat — `.zzz` type-checked at
        // ANY type (the two-holes entry, and known-bugs BUG 45's "NOT this bug").
        //
        // A named field was always checked (`.x` as Str is T0201) because its type
        // is a concrete entry in the record rather than something the row invents,
        // which is exactly why this looked like a rule about openness.
        val recordType = currentSubst.apply(constraint.recordType)
        val fieldName = constraint.fieldName
        val expectedFieldType = constraint.fieldType

        if (recordType is MezzeType.TypeApplication) {
            when (val expansion = expandTypeApplication(recordType, registry)) {
                is TypeExpansionResult.Record -> {
                    return solveHasField(
                        constraint.copy(recordType = expansion.recordType),
                        currentSubst
                    )
                }
                is TypeExpansionResult.Variant -> {
                    return solveHasField(
                        constraint.copy(recordType = expansion.variantType),
                        currentSubst
                    )
                }
                is TypeExpansionResult.Newtype -> {
                    // ABSOLUTE OPACITY (#401): a newtype is opaque. Field access
                    // must NEVER punch through the wrapper — regardless of the
                    // inner shape (record / variant / primitive / type-var) and
                    // regardless of module (even the defining one). The ONLY way
                    // to the underlying value is an unwrap `match x is Name.(v)`.
                    // Do NOT recurse into the wrapped payload here.
                    return ConstraintResult.Failure(
                        "Field access '.$fieldName' on an opaque newtype '${recordType.constructor}': " +
                        "a newtype hides its underlying value. Unwrap it first with " +
                        "`match x is ${recordType.constructor}.(v) -> ...`, then access the field on `v`.",
                        code = ErrorCode.T0205_FIELD_NOT_FOUND,
                    )
                }
                is TypeExpansionResult.NotFound -> {
                    return ConstraintResult.Failure(
                        "Cannot resolve type '${recordType.constructor}' to check for field '$fieldName'",
                        code = ErrorCode.T0213_UNKNOWN_TYPE,
                    )
                }
            }
        }

        if (recordType is MezzeType.VarType) {
            if (constraint.strictFieldCheck) {
                return ConstraintResult.Deferred("Waiting for record type to be resolved for strict field check")
            }
            if (!rowGrowthAllowed) {
                // GROWING A BARE VARIABLE INTO A RECORD IS GROWTH TOO, and this is
                // the path a CALL RESULT takes: the receiver is the instantiated
                // return variable, so `(pass { r = { x = 1 } }).zzz` invented
                // `{ zzz: 'a, ... }` and bound the return to it before the argument
                // had pinned anything. Held back with the record case — see
                // [rowGrowthAllowed].
                return ConstraintResult.Deferred(
                    "growing a type variable into a record carrying '$fieldName' is a " +
                        "last resort; waiting for something to pin the receiver"
                )
            }

            val recordWithField = MezzeType.RecordType(
                fields = mapOf(fieldName to expectedFieldType),
                rowVar = RowVar.fresh()
            )
            val result = unify(recordType, recordWithField, registry)
            return when (result) {
                is UnificationResult.Success -> ConstraintResult.Success(result.substitution)
                is UnificationResult.Failure -> ConstraintResult.Failure(result.message, code = result.code)
            }
        }

        if (recordType is MezzeType.VariantType) {
            if (recordType.constructors.size == 1 && recordType.rowVar == null) {
                val (_, payloadType) = recordType.constructors.entries.first()
                if (payloadType != null) {
                    return solveHasField(
                        constraint.copy(recordType = payloadType),
                        currentSubst
                    )
                }
            }
            // Same reasoning as the catch-all below: name the shape and the way in.
            // A variant's fields live on a CONSTRUCTOR'S PAYLOAD, so the step the
            // reader is missing is the match, not a different field name. The
            // single-constructor case already recursed into the payload above, so
            // anything arriving here really does need to choose a constructor.
            val variantShown = prettyPrintType(recordType)
            return ConstraintResult.Failure(
                "Field access '.$fieldName' on the variant `$variantShown`: a variant has no " +
                    "fields of its own — only a constructor's PAYLOAD does. Match a " +
                    "constructor first: `match x is Ctor { $fieldName } -> ...`.",
                code = ErrorCode.T0205_FIELD_NOT_FOUND,
            )
        }

        if (recordType is MezzeType.RecordType) {
            val actualFieldType = recordType.fields[fieldName]
            if (actualFieldType == null) {
                // Growing an open row by INVENTING the missing field is only sound
                // when the row is solver-inferred (an unannotated param whose shape
                // is still being discovered). A USER-WRITTEN open record
                // (`{ a: Int, ... }`, a `userOpen_` row) is different: the `...`
                // means "the caller may pass extra fields I don't know about" — it
                // does NOT license reading an arbitrary unlisted field here. So for
                // a user-specified open row, a missing field is an error, not an
                // invitation to invent (which let `r.zzz` read a nonexistent field).
                val isUserOpenRow = recordType.rowVar?.isUserSpecified() == true
                if (recordType.rowVar != null && !constraint.strictFieldCheck && !isUserOpenRow &&
                    !rowGrowthAllowed
                ) {
                    // GROWTH IS A LAST RESORT — see [rowGrowthAllowed]. Held back
                    // until nothing else can progress, so a row the argument is
                    // about to pin is not invented over first.
                    return ConstraintResult.Deferred(
                        "growing an open row to supply '$fieldName' is a last resort; " +
                            "waiting for something to pin the row"
                    )
                }
                if (recordType.rowVar != null && !constraint.strictFieldCheck && !isUserOpenRow) {
                    // Record the growth AS A ROW BINDING: the row var maps to an
                    // extension carrying the new field and a fresh tail, and
                    // Substitution.apply splices it into every record holding
                    // this row — however that record is reached.
                    //
                    // The var-rebind loop below predates the row channel and is
                    // kept for callers that read a variable's stored binding
                    // directly instead of applying the substitution. On its own
                    // it was the bug: it rebinds the FIRST variable whose binding
                    // compares equal to this record, and when several variables
                    // chain to the same record — or the record is reached through
                    // a constraint rather than a binding — the extension landed
                    // nowhere and the fall-through returned an EMPTY
                    // substitution. The second field accessed on an inferred
                    // record typechecked and then vanished: a decoder derived
                    // from the type carried only the first field, and the
                    // program died at runtime with `Field not found`.
                    val rowBinding = mapOf(
                        recordType.rowVar!! to MezzeType.RecordType(
                            fields = mapOf(fieldName to expectedFieldType),
                            rowVar = RowVar.fresh()
                        )
                    )
                    val extendedFields = recordType.fields + (fieldName to expectedFieldType)
                    val extendedRecord = MezzeType.RecordType(
                        fields = extendedFields,
                        rowVar = recordType.rowVar
                    )

                    for ((typeVar, mappedType) in currentSubst.mappings) {
                        val resolvedMappedType = currentSubst.apply(mappedType)
                        if (resolvedMappedType == recordType) {
                            return ConstraintResult.Success(
                                Substitution(
                                    mappings = mapOf(typeVar to extendedRecord),
                                    recordRowMappings = rowBinding
                                )
                            )
                        }
                    }

                    return ConstraintResult.Success(Substitution(recordRowMappings = rowBinding))
                } else {
                    val availableFields = recordType.fields.keys.toList()
                    val suggestion = StringDistance.suggestOrList(
                        fieldName,
                        availableFields,
                        "fields"
                    )
                    return ConstraintResult.Failure(
                        "Record type does not have field '$fieldName'. $suggestion",
                        code = ErrorCode.T0205_FIELD_NOT_FOUND,
                    )
                }
            }

            val result = unify(actualFieldType, expectedFieldType, registry)
            if (result is UnificationResult.Failure && constraint.isPatternContext) {
                // Two match ARMS meeting at one payload field. The scrutinee's own
                // groups union (mergeVariantConstructors, via isMatchCaseContext);
                // a payload field is reconciled here, so the same union has to be
                // available or the arms-define-the-group rule would hold at the top
                // level and not one level down.
                val l = currentSubst.apply(actualFieldType)
                val r = currentSubst.apply(expectedFieldType)
                // BOTH groups must be ARM-INVENTED, which is what keeps this to the
                // inferred case. A `let`-bound scrutinee's payload group came from a
                // VALUE -- `let v = Some { val = Red }` builds a closed `| Red |` --
                // and 4.1 fixes a bound value's group at its binding, so an arm
                // naming another tag is an EXTRA arm, not a widening (5.5). Without
                // this test the fix for the inferred case silently widened that one
                // too and the two rules contradict.
                //
                // Asked TWO ways, because the answer depends on when this runs.
                // While the row is still open, `patternBasedRowVars` knows. But this
                // HasField is usually DEFERRED past the end of a solve, and
                // `closePatternBasedVariants` has by then closed the row AND set
                // `ascriptionWall` on it -- erasing the evidence the first test needs.
                //
                // That pinning is the ONLY producer of `ascriptionWall`, so on an
                // ANONYMOUS variant the flag means exactly "a pattern-invented group
                // pinned closed". A value-derived group is anonymous and NOT walled,
                // which is precisely the let-bound case (measured: inferred arms give
                // wall=true on both sides, the binding gives wall=false on one).
                fun armInvented(t: MezzeType.VariantType) =
                    (t.rowVar != null && patternBasedRowVars.contains(t.rowVar)) ||
                        (t.rowVar == null && t.ascriptionWall &&
                            t.identity.displayNameOrNull() == null)
                if (l is MezzeType.VariantType && r is MezzeType.VariantType &&
                    armInvented(l) && armInvented(r)
                ) {
                    val merged = mergeVariantPair(
                        l, r, currentSubst,
                        attachTo = listOf(actualFieldType, expectedFieldType),
                    )
                    if (merged != null) return ConstraintResult.Success(merged)
                }
            }
            return when (result) {
                is UnificationResult.Success -> ConstraintResult.Success(result.substitution)
                // NOT the absent-field failure: the field is THERE and its type has
                // not been reconciled yet. T0201 says what it is; the top-level filter
                // in ConstraintGenerator keeps an allow-list that excludes T0201, so
                // this still stays deferred to the global solver.
                is UnificationResult.Failure -> ConstraintResult.Failure(
                    "Field '$fieldName' type mismatch: ${result.message}",
                    code = ErrorCode.T0201_TYPE_MISMATCH,
                )
            }
        }

        // NAME WHAT THE RECEIVER IS, not what it is not. "non-record type: Frac"
        // answered with a negative, and for the one shape a reader is most likely
        // to hit — a primitive like `Frac`, whose parts really do exist but are
        // reached by other means — it read as if the field were merely missing.
        // The newtype branch above is the model: say what the value is, why the
        // field cannot resolve, and what to do instead.
        //
        // Safe to reword: `ImplValidator`'s swallow of this diagnostic was moved
        // off the message text onto the constraint's shape precisely so that this
        // could change (its comment says so), and no test asserts the old string.
        val shown = prettyPrintType(recordType)
        val primitiveName = PrimitiveTypes.toName(recordType)
        return ConstraintResult.Failure(
            when {
                primitiveName != null ->
                    "Field access '.$fieldName' on '$primitiveName': a primitive type has no " +
                        "fields. Its operations are functions and ability methods, not fields " +
                        "— e.g. `x.to_str {}`, or a function from the module that defines them."
                recordType is MezzeType.FunctionType ->
                    "Field access '.$fieldName' on a function, `$shown`: a function has no " +
                        "fields. Call it first, then read the field off the result " +
                        "— `f { … }.$fieldName`."
                else ->
                    "Field access '.$fieldName' on `$shown`, which is not a record and has no " +
                        "fields."
            },
            code = ErrorCode.T0205_FIELD_NOT_FOUND,
        )
    }

    private fun applySubstitutionToConstraint(constraint: Constraint, substitution: Substitution): Constraint {
        return constraint.mapTypes { substitution.apply(it) }
    }

}
