package com.mezze.language.typechecker.solving

import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.ast.*
import com.mezze.language.typechecker.codec.Tier2Shape
import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.codec.CodecGenerator
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.typechecker.util.TypeAnnotationMatcher
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.typedast.Hash
import com.mezze.language.typechecker.types.UnificationResult
import com.mezze.language.typechecker.types.unify
import com.mezze.language.typechecker.types.expandTypeApplicationToRecord
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant

class AbilityChecker internal constructor(
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    /**
     * Impl-body validation mode (see ConstraintSolver.deferExistingAbilityImpls).
     * When true, an AbilityRequired whose impl exists somewhere but doesn't match
     * the strict check here is DEFERRED (success) rather than failed, so an
     * operator body using a type whose impl isn't import-visible at this site
     * isn't spuriously rejected. A truly-absent impl still fails.
     */
    private val deferExistingAbilityImpls: Boolean = false,
    /**
     * Optional caller-owned codec-impl registry shared with sibling solvers in
     * the same module typecheck (see the field-level note on
     * [generatedCodecImpls]). `null` uses a private per-instance map.
     */
    private val sharedGeneratedCodecImpls: MutableMap<Hash, GeneratedCodecImpl>? = null,
) {
    private val codecGenerator = CodecGenerator()

    data class GeneratedCodecImpl(
        val abilityName: String,
        val targetTypes: List<MezzeType>,
        val contentHash: Hash
    )

    private data class TrackedAbilityConstraint(
        val abilityName: String,
        val abilityHash: Hash?,
        val typeArgs: List<MezzeType>,
        val loc: Loc?,
        val fromAnnotation: Boolean = false
    )

    // Codec-impl derivation is a SIDE EFFECT of ability-constraint checking that
    // must OUTLIVE a single AbilityChecker instance. During a module typecheck the
    // constraint generator creates transient per-binding [ConstraintSolver]s (each
    // with its own AbilityChecker) so it can incrementally solve one binding at a
    // time; the impls a per-binding solver auto-derives (e.g. `Encode JsonC Bool`
    // for a bare `True.encode {…}`) would be dropped when that solver is thrown
    // away, and the outer module-level solver often can't rederive them because
    // the equality that pinned the receiver's type var lives INSIDE the discarded
    // per-binding substitution. Publishing every fresh impl to
    // [sharedGeneratedCodecImpls] — a mutable map the module typecheck owns and
    // hands to both per-binding and module-level solvers — makes the derivations
    // visible to [TypedModuleEmitter] regardless of which solver instance
    // synthesized them. Falls back to a private map when no shared map is
    // installed (single-solver callers).
    private val generatedCodecImpls: MutableMap<Hash, GeneratedCodecImpl> =
        sharedGeneratedCodecImpls ?: mutableMapOf()
    private val typeVarAbilityConstraints = mutableMapOf<TypeVar, MutableList<TrackedAbilityConstraint>>()
    private val deferredInference = mutableMapOf<TypeVar, MezzeType>()
    private val associatedTypeResolutionConstraints = mutableMapOf<TypeVar, MutableList<Constraint.AssociatedTypeResolution>>()

    /**
     * Forget the obligations of the previous solve. One solver checks every
     * top-level binding of a module, one solve each; without this every solve
     * re-validated and re-resolved the obligations of every binding before it —
     * checking a module was quadratic in its bindings.
     */
    fun beginSolve(callerDeterminable: Set<TypeVar> = emptySet(), bindingKnown: Boolean = false) {
        determinableVars = callerDeterminable
        this.bindingKnown = bindingKnown
        improvementPhase = false

        typeVarAbilityConstraints.clear()
        deferredInference.clear()
        associatedTypeResolutionConstraints.clear()
    }

    fun getGeneratedCodecImpls(): Collection<GeneratedCodecImpl> = generatedCodecImpls.values
    fun getDeferredInference(): Map<TypeVar, MezzeType> = deferredInference
    fun getAssociatedTypeResolutionConstraints(): Map<TypeVar, MutableList<Constraint.AssociatedTypeResolution>> = associatedTypeResolutionConstraints

    /**
     * One ability obligation that could not be met, with the advice that goes
     * with it.
     *
     * Was a `Pair<String, Loc?>`, which had room for the message and nowhere to
     * put the hint — so the deferred re-check, the path most ability failures
     * actually come out of, reported the message and silently dropped the fix.
     */
    internal data class AbilityFailure(
        val message: String,
        val loc: Loc?,
        val hints: List<String> = emptyList(),
        val fixHints: List<FixHint> = emptyList(),
    )

    private fun abilityFailure(abilityName: String, typeArgs: List<MezzeType>, loc: Loc?): AbilityFailure {
        val (hints, fixes) = abilityImportAdvice(abilityName, typeArgs, loc)
        return AbilityFailure(generateAbilityErrorMessage(abilityName, typeArgs, loc), loc, hints, fixes)
    }

    internal fun validateAbilityConstraints(substitution: Substitution): AbilityFailure? {
        // Every type variable this declaration's own ANNOTATION quantifies.
        //
        // These may not be pinned by impl-uniqueness below. The variable is the
        // right granularity, not the constraint: `pub let p: { x: 'a } with Make
        // Int 'a -> Int = { x } -> x.make {}` raises the obligation TWICE — once
        // from the annotation and once from the body's `x.make {}` — on the SAME
        // `'a`. Skipping just the annotation-sourced copy leaves the body's copy
        // to pin it, which is measured and is what made the first attempt here
        // fail.
        val annotationVars: Set<TypeVar> = typeVarAbilityConstraints.values
            .asSequence()
            .flatten()
            .filter { it.fromAnnotation }
            .flatMap { tracked ->
                tracked.typeArgs.asSequence().flatMap {
                    com.mezze.language.ast.solving.collectFreeTypeVars(it).asSequence()
                }
            }
            .toSet()
        // ...and each one's REPRESENTATIVE under the current substitution.
        //
        // The variable an inference would pin is rarely the annotation's own. A
        // method call mints a FRESH variable for the op's `it` and unifies the
        // receiver with it (`solveEquality: 'a = 'e4 (Method call receiver binds
        // it)`), so the obligation that reaches the inference below is about
        // `'e4` while the author wrote `'a`. Pinning `'e4` pins `'a` through the
        // substitution. Comparing against the written variables alone therefore
        // catches nothing — measured, and it is why the first two attempts at
        // this did not move the test.
        val writtenVars: Set<TypeVar> = annotationVars +
            annotationVars.mapNotNull { w ->
                (substitution.apply(MezzeType.VarType(w)) as? MezzeType.VarType)?.variable
            }

        for ((typeVar, abilityConstraints) in typeVarAbilityConstraints) {
            val varType = MezzeType.VarType(typeVar)
            val boundType = substitution.apply(varType)

            if (boundType !is MezzeType.VarType) {
                for (tracked in abilityConstraints) {
                    val abilityName = tracked.abilityName
                    val typeArgs = tracked.typeArgs
                    val errorLoc = tracked.loc
                    val trackedResolvedHash = tracked.abilityHash ?: registry.resolveAbilityHash(abilityName)
                    if (WellKnownHashConstants.isInspect(trackedResolvedHash)) continue
                    val concreteTypeArgs: List<MezzeType> = typeArgs.map { typeArg ->
                        if (typeArg is MezzeType.VarType &&
                            (typeArg.variable.id == typeVar.id ||
                             typeArg.variable.name.removePrefix("'") == typeVar.name.removePrefix("'"))) {
                            boundType
                        } else {
                            substitution.apply(typeArg)
                        }
                    }

                    // Close open records/variants BEFORE the concreteness test. An open
                    // record `{a: Int, ...}` is not `isConcrete` (its rowVar is a hole),
                    // so without this it defers as "not yet concrete" and the obligation
                    // is silently dropped (HOLE C). Extra hidden fields can never SUPPLY a
                    // structural-ability impl the closed shape lacks (impls match on the
                    // written shape), so validating against the closed shape is sound: a
                    // record with `Ord`-lacking visible fields is rejected, and one whose
                    // visible fields all derive (e.g. Eq) still passes. This generalizes
                    // the codec-only closing that already existed.
                    val closedTypeArgs = concreteTypeArgs.map { closeOpenRecords(it) }

                    // Hard-reject a function operand even when a SIBLING position is
                    // still an unresolved var. A concrete FunctionType is monotonic —
                    // no later substitution turns it into something else — and no impl
                    // targets a function at a concrete slot, so its unimplementability
                    // is decidable now, independent of the other operands. Without this,
                    // `(10 + 20) * f` (whose `(10+20)` co-operand is a not-yet-resolved
                    // class-param `having 'out` var) slips through the all-or-nothing
                    // `allConcrete` gate below into the defer/absorb branch and the
                    // obligation evaporates unchecked (the class-param fn-operand hole).
                    if (functionOperandHasNoImpl(abilityName, closedTypeArgs, tracked.abilityHash)) {
                        return abilityFailure(abilityName, closedTypeArgs, errorLoc)
                    }

                    val allConcrete = closedTypeArgs.all { isConcrete(it) }

                    if (allConcrete) {
                        val hasImpl = checkAbilityImplementation(
                            abilityName, closedTypeArgs, tracked.abilityHash, errorLoc,
                            preCloseArgs = concreteTypeArgs,
                        )
                        if (!hasImpl) {
                            if (deferExistingAbilityImpls && abilityImplExistsForType(abilityName, closedTypeArgs)) {
                                continue
                            }
                            return abilityFailure(abilityName, closedTypeArgs, errorLoc)
                        }
                    } else {
                        val inferredSubst = tryBidirectionalInference(abilityName, closedTypeArgs, tracked.abilityHash)
                        if (inferredSubst != null) {
                            deferredInference.putAll(
                                inferredSubst.mappings.filterKeys { it !in writtenVars }
                            )
                        }
                    }
                    // ... and NOT for a constraint the author WROTE.
                    //
                    // `tryBidirectionalInference` asks "is there exactly one impl
                    // concrete enough to PIN a variable" and then reads the answer
                    // out of that impl. For an obligation INFERRED from a body that
                    // is inference doing its job. For one written in an annotation
                    // it overrules the declaration: the author quantified `'a`, and
                    // a unique impl is a fact about what happens to be IN SCOPE, not
                    // about the signature.
                    //
                    // MEASURED, two programs differing only in an unrelated impl:
                    //
                    //   impl Make Int for Src
                    //   pub let p: { x: 'a } with Make Int 'a -> Int = …
                    //   ## -> pub p : { x: Src } -> Int        the written 'a GONE
                    //
                    //   impl Make Int for Src ; impl Make Int for Other
                    //   ## -> pub p : { x: 'a } with Make Int 'a -> Int   as written
                    //
                    // So adding an impl for a type the declaration never mentions
                    // WIDENED a published signature — and a published signature is
                    // content-addressed, so its hash moved with it. Within one
                    // module the pin is unobservable (with one impl there is no
                    // other type to call it at), which is why it went unnoticed; the
                    // consequence is across modules, where the narrowed type is what
                    // callers see.
                }
            }
        }
        return null
    }

    internal fun solveAbilityRequired(constraint: Constraint.AbilityRequired): ConstraintSolver.ConstraintResult {
        val abilityName = constraint.abilityName
        val typeArgs = constraint.typeArgs

        val resolvedHash = constraint.abilityHash ?: registry.resolveAbilityHash(abilityName)
        if (WellKnownHashConstants.isInspect(resolvedHash)) {
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }

        // Build the full class-arg tuple `[receiver, class-args…]` that
        // `checkAbilityImplementation` matches positionally against an impl's
        // targetTypeAnnotations. The receiver (`constraint.typeVar`, the `for 'l`
        // position) usually leads and the class-args (`typeArgs`, the `'r…`
        // positions) follow — the method-call path emits `typeArgs =
        // abilityTypeVars.drop(1)`, receiver kept OUT, so `[receiver] + typeArgs`
        // is the right tuple (this is what makes the class-param same-var case
        // `NumAdd 'a 'a` from `{x}->x+x` produce `[Int, Int]` instead of a
        // name-deduped 1-arg `[Int]` that no 2-arg impl matches).
        //
        // BUT some sites (annotation-sourced `with Ord 'a` constraints) already put
        // the receiver INTO `typeArgs`. Blindly prepending there duplicates it —
        // `Ord Float` becomes `[Float, Float]`, which no single-param `Ord for
        // Float` impl matches, wrongly rejecting valid single-param ability uses.
        // Gate on the ability's declared arity: prepend only when `typeArgs` is
        // short of it. When `typeArgs` already fills the arity, the receiver is
        // present — use it as-is.
        val trackingArgs = com.mezze.language.typechecker.constraints.abilityClassArgs(
            primary = MezzeType.VarType(constraint.typeVar),
            typeArgs = typeArgs,
            // Same fallback as the sibling call in ConstraintGenerator — see
            // [AbilityArityTable] for why a lookup here cannot be trusted.
            arity = registry.lookupAbility(abilityName)?.typeParams?.size
                ?: com.mezze.language.typechecker.context.AbilityArityTable
                    .of(abilityName, constraint.abilityHash),
            primaryIndex = constraint.primaryIndex,
        )
        val fromAnnotation = constraint.context?.startsWith("Type annotation on ") == true
        val trackedEntry = TrackedAbilityConstraint(abilityName, constraint.abilityHash, trackingArgs, constraint.loc, fromAnnotation)
        typeVarAbilityConstraints.getOrPut(constraint.typeVar) { mutableListOf() }
            .add(trackedEntry)

        for (typeArg in typeArgs) {
            if (typeArg is MezzeType.VarType && typeArg.variable != constraint.typeVar) {
                val constraints = typeVarAbilityConstraints.getOrPut(typeArg.variable) { mutableListOf() }
                constraints.add(trackedEntry)
            }
        }

        val allConcrete = trackingArgs.all { isConcrete(it) }

        if (allConcrete) {
            val hasImpl = checkAbilityImplementation(abilityName, trackingArgs, constraint.abilityHash, constraint.loc)

            if (!hasImpl) {
                // Impl-body validation: when the impl EXISTS somewhere (just not
                // matchable/import-visible in this isolated solve), defer to the
                // use-site/top-level solve instead of rejecting. A genuinely-absent
                // impl still fails, so an operator body with no applicable impl for
                // its operand type leaves `'out` unresolved and the return check
                // rejects it (the soundness case).
                if (deferExistingAbilityImpls && abilityImplExistsForType(abilityName, trackingArgs)) {
                    return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
                }
                val errorMessage = generateAbilityErrorMessage(abilityName, trackingArgs, constraint.loc)
                val (hints, fixes) = abilityImportAdvice(abilityName, trackingArgs, constraint.loc)
                return ConstraintSolver.ConstraintResult.Failure(
                    errorMessage,
                    code = ErrorCode.V0408_NO_IMPLEMENTATION,
                    hints = hints,
                    fixHints = fixes,
                )
            }

            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        } else {
            // Even with a sibling still unresolved, a concrete function operand that no
            // impl accepts at its slot is already unsatisfiable — reject eagerly rather
            // than deferring into the finalize absorb path (the class-param fn-operand
            // hole). See functionOperandHasNoImpl.
            if (functionOperandHasNoImpl(abilityName, trackingArgs, constraint.abilityHash)) {
                val (hints, fixes) = abilityImportAdvice(abilityName, trackingArgs, constraint.loc)
                return ConstraintSolver.ConstraintResult.Failure(
                    generateAbilityErrorMessage(abilityName, trackingArgs, constraint.loc),
                    code = ErrorCode.V0408_NO_IMPLEMENTATION,
                    hints = hints,
                    fixHints = fixes,
                )
            }
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }
    }

    /**
     * IMPROVEMENT BY UNIQUENESS: a known associated OUTPUT determines the operands,
     * when exactly one impl can produce it.
     *
     * This is the opposite direction to the rest of this function, which reads an
     * impl's `having 'out` off a resolved operand tuple. Here the tuple is open and
     * the OUTPUT is already pinned — by a literal, a comparison, or whatever the
     * result flowed into — and the question is which operands could have produced
     * it. When exactly one impl of the ability answers that, the operand types are
     * not a guess: no other impl could have yielded this output from these known
     * positions, so any program that type-checks at all has those operands.
     *
     * WHY IT MATTERS, measured. `escape_poly` in `bench/cases/mandelannot` is the
     * mandelbrot escape loop written without annotations:
     *
     *     let zr2 = zr * zr                   NumMul 's 's   having out = 'k
     *     let zi2 = zi * zi                   NumMul 'v 'v   having out = 'l
     *     if zr2 + zi2 > 4.0 then i           NumAdd 'l 'k   having out = Float
     *
     * The third line's output is Float — the comparison against `4.0` pins it — and
     * exactly one `NumAdd` impl produces Float, so `'l` and `'k` are Float, so the
     * two multiplies are Float, so every operand of the loop is Float. Without this
     * the function generalises over NINE type parameters that no caller can ever
     * determine (they appear nowhere in its surface type `{cr,ci,zr,zi,i} -> Int`),
     * every arithmetic operation takes a dictionary, and the same loop runs 2 833
     * ns/px against Scala's 18.1 — 122x, on a function whose types are forced.
     *
     * It is NOT the mirror of the B1 hazard below. That one froze an `out` off a
     * HALF-known tuple, picking `NumAdd Int for Int` for `{x} -> x + 0` and baking
     * `out := Int` into a scheme that `f {x = 5.0}` then violated. The guard here is
     * uniqueness over the WHOLE candidate set: a second candidate, or one whose
     * target at an open position is itself a type variable, or an output the impl
     * declares as a variable (it can produce anything, so it rules nothing out) all
     * return null and leave the constraint exactly as it was.
     *
     * Returns the bindings for the open positions, or null when the output is not
     * yet known, nothing is open, or the answer is not unique.
     */
    /**
     * Pick one answer out of the candidates [improveClassArgsFromKnownOutput]
     * found, or none.
     *
     * One candidate is not a choice at all — nothing else could have produced that
     * output, so the operands are determined.
     *
     * SEVERAL is where a decision has to be made, and arithmetic is why. Five
     * `NumAdd` impls yield `Float`: `Float for Float`, `Int for Float`, `Nat for
     * Float`, `Float for Int` and `Float for Nat`. So `zr2 + zi2`, known only to
     * produce a Float, could be any of five operand pairs, and `zr2`/`zi2` are
     * genuinely ambiguous type variables — not determined here, and NOT
     * determinable by a caller either, because they are the types of two `let`
     * bindings inside the function body and appear nowhere in its signature. Today
     * they are GENERALISED: `escape_poly` ends up with nine type parameters, five of
     * which no call site can ever instantiate, and every operation in the loop takes
     * a dictionary for evidence that is never going to arrive. That is the 122x.
     *
     * The default is HOMOGENEOUS: among several candidates, prefer the one whose
     * operands are all the same type. It is what the five impls are there for — a
     * mixed-mode add is the exception you write down, `Float + Float` is the one you
     * don't — and it is the rule every other language on the mandelbrot benchmark
     * applies to the same expression.
     *
     * A WRONG default is a diagnostic, not a miscompile, and that is what makes
     * defaulting safe to do here rather than at the end. All this returns is a
     * binding for a type variable; every other occurrence of that variable is still
     * checked by ordinary unification. If the program really did mean `Int + Float`,
     * the Int side fails to unify with Float at the place that says so, and the
     * author gets a type error naming it. Nothing reaches codegen on a guess.
     *
     * Still nothing when the homogeneous answer is not unique either — two
     * all-equal candidates mean the output does not even pin the width.
     */
    private fun chooseDeterminedTuple(
        candidates: List<Pair<List<MezzeType>, Map<TypeVar, MezzeType>>>,
        openVars: List<TypeVar>,
        currentSubst: Substitution,
        anchored: Boolean,
    ): Pair<List<MezzeType>, Map<TypeVar, MezzeType>>? {
        candidates.singleOrNull()?.let { return it }
        if (candidates.isEmpty()) return null
        // Several candidates. Whether a DEFAULT may break the tie depends on who
        // owns the variable, which is the whole of the rule: a variable the caller
        // can still choose is not ours to pick.
        if (!anchored) return null
        val determinable = callerDeterminableVars()
        if (openVars.any { it in determinable }) return null
        // THE SAME QUESTION, THROUGH THE SUBSTITUTION. An ability constraint names
        // the operation's own freshly instantiated variables, and those are unified
        // with the caller's — but which one ends up as the class REPRESENTATIVE is
        // whichever way the unifier happened to orient the binding. So `x + 10` in
        // `add_ten = { x } -> x + 10` can reach here as the op's variable with `'x`
        // mapped onto it, and an identity test then says "not a parameter" about
        // the parameter itself. That froze `add_ten` to `{ x: Int } -> Int` and made
        // `f { x = 5.0 }` a type error in `HavingOutGeneralizationSoundnessTest`.
        // Asking in both directions tests the CLASS, which is what the rule is about.
        if (determinable.any { d ->
                val r = currentSubst.apply(MezzeType.VarType(d))
                r is MezzeType.VarType && r.variable in openVars
            }) return null
        // Homogeneity is a property of the OPERANDS; what an impl then calls its
        // output is its own business.
        return candidates.filter { (tuple, _) -> tuple.all { it == tuple[0] } }.singleOrNull()
    }

    /**
     * The type variables SOMEBODY ELSE gets to choose: those in a parameter or
     * result position of some function in this solve.
     *
     * This is the line between improvement and overreach, and these are the tests
     * that drew it:
     *
     *     let tf = { xs } -> list::fold_left { xs = xs, init = 10, f = {a,x} -> a + x }
     *     let scaled = { xs } -> iter::map { it = xs, f = { x } -> x * factor }
     *     pub let sc2 = { x, y } -> x.scale { by = y }
     *
     * In each the open variable is a function's PARAMETER — `tf`'s element type,
     * the inner lambda's `x`, `sc2`'s two arguments. A caller picks it, and the
     * impls that make a different choice work are real: `NumAdd Nat for Int` is why
     * `ListFoldElementKindFusionTest` folds a Nat list through `tf`, and a `Cents`
     * list through it as well. Defaulting there is not inference filling a hole, it
     * is inference taking a choice away. Note `scaled`: it is a LOCAL let, so
     * "parameter" cannot mean the enclosing declaration's parameters — asking only
     * about the top-level signature narrowed all three of these.
     *
     * The mandelbrot variables are the opposite case. `let zr2 = zr * zr` inside
     * `escape_poly` names an intermediate value: it is nobody's parameter and
     * nobody's result, it appears NOWHERE in `{cr,ci,zr,zi,i} -> Int`, and so no
     * call site can ever say what it is. Generalising it hands out a type parameter
     * that cannot be instantiated and an obligation whose dictionary cannot arrive.
     * Those are the ones a default belongs to.
     */
    private fun callerDeterminableVars(): Set<TypeVar> = determinableVars

    /**
     * Every type variable that sits in some function's PARAMETER or RESULT position
     * anywhere in this solve — handed in by [beginSolve], computed by
     * [ConstraintSolver.functionPositionVars].
     */
    private var determinableVars: Set<TypeVar> = emptySet()

    /**
     * True once every ordinary equality has been solved, which is the only point
     * where [callerDeterminableVars] can answer.
     *
     * `solveAbilityConstraints` runs BEFORE `solveMainWorklist`, so during the first
     * pass a binding's surface type is still as written — `tf`'s is `{ xs: 'xs } ->
     * 'ret` and the element variable is nowhere in it, because the equation that
     * makes `'xs` a `List 'x` has not been solved yet. Improving then reads every
     * variable as un-determinable and narrows functions that are genuinely
     * polymorphic: it made `tf` an Int fold, and `ListFoldElementKindFusionTest`'s
     * `Cents` list then reached the long pipeline and threw on the first cell.
     *
     * The deferred re-passes in `finalizeDeferredAbilities` are the right place, and
     * they already revisit exactly these constraints — a tuple that stayed open is
     * queued on its open variables. So improvement is a LATE rule by construction:
     * everything that could be determined without it already has been.
     */
    private var improvementPhase = false

    /**
     * True when this solve is for ONE binding, which is the only situation where a
     * parameter can be told from an intermediate.
     *
     * The module-wide solve gets every binding's constraints merged, and a top-level
     * `let add_ten = { x } -> x + 10` contributes no function type of its own to them
     * — the lambda's type is the generator's RESULT, not a constraint. So there `'x`
     * is indistinguishable from the type of a `let` inside a body, and improving it
     * froze `add_ten` to `{ x: Int } -> Int`, which is the exact unsoundness
     * `HavingOutGeneralizationSoundnessTest` exists to catch (`f { x = 5.0 }` must
     * type-check). It loses nothing: the per-binding solves run first and have both
     * halves of the question, so whatever can be improved already has been.
     */
    private var bindingKnown = false

    /** Called by the solver once the main worklist is done; see [improvementPhase]. */
    internal fun beginImprovementPhase() {
        improvementPhase = true
    }

    private fun improveClassArgsFromKnownOutput(
        constraint: Constraint.AssociatedTypeResolution,
        currentSubst: Substitution,
    ): Map<TypeVar, MezzeType>? {
        if (!improvementPhase || !bindingKnown) return null
        val tuple = constraint.classArgTypes
        // A single-param ability has no operand to determine: its one class arg IS
        // the receiver, and a receiver is what the CALLER chooses.
        if (tuple.size < 2) return null
        val resolved = tuple.map { currentSubst.apply(it) }
        val open = resolved.indices.filter { resolved[it] is MezzeType.VarType }
        if (open.isEmpty()) return null

        // A CONCRETE output narrows the impl set. An OPEN one is one more thing to
        // determine — and the reason this is not restricted to known outputs is that
        // the mandelbrot chain is all outputs:
        //
        //     NumDiv ['span, Float] having out = 'a        a = px * 3.0 / span
        //     NumSub [Float, 'a]    having out = 'r        r = that - 2.0
        //
        // `'a` and `'r` are the types of two intermediate values in `pixel_poly`, so
        // neither is in its signature and neither output is known from anywhere. Ask
        // only for a known output and the chain stays open forever; the function
        // generalises over both, every caller is handed type parameters it cannot
        // instantiate, and the arithmetic keeps its dictionaries. The group is
        // ambiguous AS A GROUP, and that is the licence to default it.
        val requiredOuts = HashMap<String, MezzeType>(constraint.associatedTypeVars.size)
        val openOuts = HashMap<String, TypeVar>(constraint.associatedTypeVars.size)
        for ((assocName, outVar) in constraint.associatedTypeVars) {
            val out = currentSubst.apply(MezzeType.VarType(outVar))
            if (out is MezzeType.VarType) openOuts[assocName] = out.variable
            else requiredOuts[assocName] = out
        }

        // SOMETHING in this constraint has to be known. With every operand and every
        // output still open there is no evidence in the program at all, and the only
        // thing left to go on would be the impl table — so `sc2 = { x, y } ->
        // x.scale { by = y }`, against a lone `impl Scale Int for Int`, would come
        // out as `{ x: Int, y: Int } -> Int` on the grounds that nothing else is
        // implemented YET. `AbilityAssociatedTypeTest` names that case: "multi-param
        // ability constraint is kept when nothing pins the args". Resolution follows
        // evidence; it does not supply it.
        if (open.size == resolved.size && requiredOuts.isEmpty()) return null

        val candidates = ArrayList<Pair<List<MezzeType>, Map<TypeVar, MezzeType>>>(2)
        for (impl in abilityImpls(abilityName = constraint.abilityName)) {
            val annotations = impl.targetTypeAnnotations ?: continue
            if (annotations.size != resolved.size) continue
            val bindings = mutableMapOf<String, MezzeType>()
            var ok = true
            // The positions we already know must match …
            for (i in resolved.indices) {
                if (i in open) continue
                if (!TypeAnnotationMatcher.typeMatchesAnnotation(
                        resolved[i], annotations[i], registry.typeDeclarations, impl.typeVars, bindings)) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            // … and the impl must produce exactly the outputs already pinned.
            for ((assocName, want) in requiredOuts) {
                val ann = implAssociatedAnnotation(impl, assocName)
                if (ann == null) {
                    ok = false
                    break
                }
                if (!TypeAnnotationMatcher.typeMatchesAnnotation(
                        want, ann, registry.typeDeclarations, impl.typeVars, bindings)) {
                    ok = false
                    break
                }
            }
            if (!ok) continue
            // Each open position must be CONCRETE in this impl's target list. An
            // impl generic at that position determines nothing.
            val determined = ArrayList<MezzeType>(resolved.size)
            // ONE answer per variable. `zr * zr` is `NumMul 's 's` — the SAME
            // variable in both positions — so `NumMul Float for Int` would have to
            // make `'s` Float and Int at once and is not a candidate at all. Without
            // this check it was counted as one, and a repeated operand looked
            // ambiguous when it is the most determined shape there is.
            val perVar = HashMap<TypeVar, MezzeType>(open.size)
            for (i in resolved.indices) {
                if (i !in open) {
                    determined.add(resolved[i])
                    continue
                }
                val t = typeAnnotationToMezzeType(annotations[i])
                if (t is MezzeType.VarType) {
                    ok = false
                    break
                }
                val v = (resolved[i] as MezzeType.VarType).variable
                val prior = perVar.put(v, t)
                if (prior != null && prior != t) {
                    ok = false
                    break
                }
                determined.add(t)
            }
            if (!ok) continue
            // What this impl would pin the still-open outputs to. A declared output
            // that is itself a variable pins nothing and is simply left alone.
            val outBindings = HashMap<TypeVar, MezzeType>(openOuts.size)
            for ((assocName, outVar) in openOuts) {
                val ann = implAssociatedAnnotation(impl, assocName) ?: continue
                val t = typeAnnotationToMezzeType(ann)
                if (t !is MezzeType.VarType) outBindings[outVar] = t
            }
            val answer = determined to (outBindings as Map<TypeVar, MezzeType>)
            if (candidates.none { it == answer }) candidates.add(answer)
        }
        val openVars = open.map { (resolved[it] as MezzeType.VarType).variable } + openOuts.values
        val (answerTuple, answerOuts) =
            chooseDeterminedTuple(candidates, openVars, currentSubst, anchored = requiredOuts.isNotEmpty())
                ?: return null
        val out = HashMap<TypeVar, MezzeType>(open.size + answerOuts.size)
        for (i in open) out[(resolved[i] as MezzeType.VarType).variable] = answerTuple[i]
        out.putAll(answerOuts)
        return if (out.isEmpty()) null else out
    }

    /** The impl's annotation for one associated name, under the three spellings the
     *  two sides use (`out`, `'out`). */
    private fun implAssociatedAnnotation(
        impl: TypingContext.AbilityImplInfo,
        assocName: String,
    ): ParsedTypeAnnotation? =
        impl.associatedTypeBindings[assocName]
            ?: impl.associatedTypeBindings["'" + assocName.removePrefix("'")]
            ?: impl.associatedTypeBindings[assocName.removePrefix("'")]

    internal fun solveAssociatedTypeResolution(
        constraint: Constraint.AssociatedTypeResolution,
        currentSubst: Substitution
    ): ConstraintSolver.ConstraintResult {
        val abilityName = constraint.abilityName
        val primaryType = currentSubst.apply(MezzeType.VarType(constraint.primaryTypeVar))
        // Operands determined by an already-known output, before anything below
        // gets to defer on them. Re-enters with the improved substitution rather
        // than short-circuiting, so the normal resolution still runs and records
        // what it records; `open` is empty on the way back in, so this is one level
        // deep.
        improveClassArgsFromKnownOutput(constraint, currentSubst)?.let { improvement ->
            val improvedSubst = Substitution(improvement).compose(currentSubst)
            val rest = solveAssociatedTypeResolution(constraint, improvedSubst)
            return if (rest is ConstraintSolver.ConstraintResult.Success) {
                ConstraintSolver.ConstraintResult.Success(
                    rest.substitution.compose(Substitution(improvement)), rest.warnings)
            } else rest
        }

        DebugLogger.debug(Category.ConstraintSolver) {
            "solveAssociatedTypeResolution: ability=$abilityName, primaryTypeVar=${constraint.primaryTypeVar}, resolved=$primaryType"
        }

        if (primaryType is MezzeType.VarType) {
            DebugLogger.debug(Category.ConstraintSolver) {
                "  Deferring - primary type still a variable: ${primaryType.variable}"
            }
            // Dedup the deferral: finalizeDeferredAbilities re-invokes this on the
            // already-deferred constraints, and an unresolved primary re-adds the
            // SAME constraint to the SAME list every pass — unbounded growth that
            // OOMs on effect-heavy modules (TVar/Promise/Semaphore pull in many
            // deferred `+`/ability constraints). Only enqueue a constraint once per
            // var; a constraint still unresolved at finalize simply stays
            // unresolved (harmless — the AbilityRequired check enforces soundness).
            val queue = associatedTypeResolutionConstraints.getOrPut(primaryType.variable) { mutableListOf() }
            if (constraint !in queue) queue.add(constraint)
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }

        // Resolve the full class-arg tuple (e.g. [ 'r, 'l ] for NumAdd) so we can
        // disambiguate impls that share a receiver type (see classArgTypes).
        val resolvedTupleArgs = constraint.classArgTypes
            .map { currentSubst.apply(it) }
        val tupleFullyConcrete = resolvedTupleArgs.isNotEmpty() &&
            resolvedTupleArgs.none { it is MezzeType.VarType }

        // B1 (soundness): for a MULTI-parameter class ability, receiver-only matching
        // freezes `having 'out` off the wrong operand while the receiver is still a
        // var. In `pub let f = {x} -> x + 0` the class-arg tuple is [ 'r=Int, 'l=? ];
        // matching by the co-operand `'r=Int` alone picks `NumAdd Int for Int` and
        // bakes `out := Int` into f's generalized scheme — but `f {x=5.0}` RUNS as
        // Float. We only freeze `out` from a FULLY-concrete tuple; otherwise we DEFER
        // (keyed on the still-open tuple vars), leaving `out` a var linked to the
        // receiver so it re-resolves at each call site once the receiver is pinned
        // (ExprFunctionConstraints re-emits the AssociatedTypeResolution there).
        // Single-param abilities have no co-operand to disambiguate, so receiver-only
        // matching (`primaryType` IS the receiver) stays correct for them.
        val isMultiParam = constraint.classArgTypes.size > 1
        if (isMultiParam && !tupleFullyConcrete) {
            // B1 containment (case B): the tuple isn't concrete, so we normally defer.
            // But if the `out` var has been pinned to a CONCRETE type EXTERNALLY (e.g.
            // `perform ExceptionToResult in (a / b)` unifies the body's `out` with
            // `Result …`), we must verify some impl of this ability can actually
            // PRODUCE that output type. No NumDiv impl yields `Result`, so a raw
            // numeric result laundering into the Result wrapper is a real error —
            // reject it here instead of deferring it away. Only fires when `out` is
            // already concrete; a still-var `out` defers as before (genuine poly).
            for ((_, outVar) in constraint.associatedTypeVars) {
                val resolvedOut = currentSubst.apply(MezzeType.VarType(outVar))
                if (resolvedOut !is MezzeType.VarType &&
                    !abilityCanProduceOutput(abilityName, resolvedOut)
                ) {
                    return ConstraintSolver.ConstraintResult.Failure(
                        "No implementation of ability '$abilityName' produces the required result type " +
                            "'${prettyPrintType(resolvedOut)}'. The result was forced to that type externally " +
                            "(e.g. by a `perform … in` handler expecting a wrapped value), but the operation " +
                            "yields a different associated result — wrap it (e.g. with `Ok`/`Some`) or adjust the types.",
                        code = ErrorCode.V0408_NO_IMPLEMENTATION,
                    )
                }
            }
            for (arg in resolvedTupleArgs) {
                if (arg is MezzeType.VarType) {
                    val queue = associatedTypeResolutionConstraints.getOrPut(arg.variable) { mutableListOf() }
                    if (constraint !in queue) queue.add(constraint)
                }
            }
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }

        val matchingImplPair = if (tupleFullyConcrete) {
            // For a MULTI-parameter ability the full tuple is the only thing that
            // can choose: `NumAdd Float for Float` and `NumAdd Int for Float`
            // share a receiver and differ only in the operand. If no impl matches
            // the whole concrete tuple then no impl applies, and matching one
            // position instead does not find a weaker answer — it finds a
            // DIFFERENT operation. That is how a `Float + Int` ended up holding
            // Float's homogeneous `add` and handing it a Long:
            //
            //     UnsupportedSpecializationException … CallNativeDDD
            //         [FloatOps$$Lambda, 0.0, 21]      ← Double, Double, Long
            //
            // A missing impl is reported by the unchanged AbilityRequired check,
            // which is the honest outcome; this constraint only RESOLVES.
            findMatchingAbilityImplByArgs(abilityName, resolvedTupleArgs)
                ?: if (isMultiParam) null else findMatchingAbilityImpl(abilityName, primaryType)
        } else {
            findMatchingAbilityImpl(abilityName, primaryType)
        }
        DebugLogger.debug(Category.ConstraintSolver) {
            "  matchingImpl: ${matchingImplPair?.first?.abilityName} with bindings ${matchingImplPair?.first?.associatedTypeBindings}, " +
                "implTypeVarBindings: ${matchingImplPair?.second}"
        }

        if (matchingImplPair == null) {
            // No impl for this type yet — nothing to resolve. Not an error here;
            // a missing impl surfaces via the AbilityRequired check instead.
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }

        val matchingImpl = matchingImplPair.first
        val implTypeVarBindings = matchingImplPair.second

        val associatedBindings = matchingImpl.associatedTypeBindings
        if (associatedBindings.isEmpty()) {
            // Impl declares no `having` bindings — nothing to resolve.
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }

        var resultSubst = Substitution.empty

        for ((assocTypeName, typeVar) in constraint.associatedTypeVars) {
            val binding = associatedBindings[assocTypeName]
                ?: associatedBindings["'$assocTypeName"]

            if (binding != null) {
                val concreteType = substituteAnnotationWithImplBindings(binding, implTypeVarBindings)

                val resolvedTypeVar = currentSubst.apply(MezzeType.VarType(typeVar))

                // L-03: thread the class registry (was defaulting to
                // DeclarationRegistry.EMPTY) so alias/type-decl expansion happens
                // here the SAME as in VariantSolver's unify calls. Without it, a
                // nominal-alias/TypeApplication concreteType fails to expand and
                // `having 'out` silently mis-resolves — the same associated-type
                // question answered differently with vs without the registry.
                val unifyResult = unify(resolvedTypeVar, concreteType, registry)
                when (unifyResult) {
                    is UnificationResult.Success -> {
                        resultSubst = unifyResult.substitution.compose(resultSubst)
                    }
                    is UnificationResult.Failure -> {
                        return ConstraintSolver.ConstraintResult.Failure(
                            com.mezze.language.typechecker.printing.Faults.associatedType(assocTypeName, concreteType, resolvedTypeVar),
                            code = unifyResult.code,
                        )
                    }
                }
            }
        }

        return ConstraintSolver.ConstraintResult.Success(resultSubst)
    }

    /** Resolve an impl's `having 'out = <annotation>` to a concrete type, substituting
     *  the impl's type-var bindings at EVERY named position — including nested ones under
     *  a constructor (`having 'out = Map Str 'a` must substitute the inner `'a`). This
     *  mirrors the body-side substitution in ImplValidator; without the recursion a nested
     *  type param falls through to `typeAnnotationToMezzeType`, which turns `'a` into a
     *  bogus `TypeApplication(constructor = "'a")` rather than the binding (#269). */
    private fun substituteAnnotationWithImplBindings(
        annotation: ParsedTypeAnnotation,
        implTypeVarBindings: Map<String, MezzeType>,
    ): MezzeType {
        // This WAS a fifth copy of the annotation walk, whose only distinctive
        // behaviour — look a name up in `implTypeVarBindings` before treating it as
        // a free variable — is precisely `typeParamSubst`, which the shared
        // converter already consults by bare AND ticked name (the `'`-ambiguity
        // this function used to handle itself: assoc names are stored with `'` in
        // decls, constraint keys without).
        //
        // Registering both spellings of every key preserves the old `boundFor`
        // tolerance exactly, and going through the shared walker means this path
        // now also keeps record/variant openness, effect rows and ability
        // constraints, all three of which the copy dropped.
        val bindings = implTypeVarBindings.flatMap { (k, v) ->
            listOf(k to v, k.removePrefix("'") to v, "'" + k.removePrefix("'") to v)
        }.toMap()
        return com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(
            annotation,
            config = com.mezze.language.typechecker.util.TypeAnnotationConverter
                .registryConfig(registry, typeParamSubst = bindings),
        )
    }

    // B1 containment (case B): can ANY impl of [abilityName] produce a `having 'out`
    // whose type could equal [required]? An impl whose declared output is a type
    // PARAMETER (e.g. `having 'out = 'r`) can produce any type, so it's permissive;
    // an impl with a concrete output (`having 'out = Int`) only matches that exact
    // head. If no impl can produce [required], the result was forced to a type this
    // ability never yields (e.g. a numeric op forced to `Result`), which is an error.
    private fun abilityCanProduceOutput(abilityName: String, required: MezzeType): Boolean {
        val impls = abilityImpls(abilityName)
        if (impls.isEmpty()) return true  // unknown ability surface — don't over-reject
        val requiredHead = typeHeadName(required)
        for (impl in impls) {
            for ((_, outAnnotation) in impl.associatedTypeBindings) {
                // A type-parameter output (name maps to one of the impl's type vars, or
                // starts with `'`) can produce anything.
                if (outAnnotation is ParsedNamedType) {
                    val n = outAnnotation.name
                    if (n.startsWith("'") || n.removePrefix("'") in impl.typeVars) return true
                }
                val outType = typeAnnotationToMezzeType(outAnnotation)
                if (outType is MezzeType.VarType) return true
                if (typeHeadName(outType) == requiredHead) return true
            }
            // An impl with no `having` bindings imposes no output constraint.
            if (impl.associatedTypeBindings.isEmpty()) return true
        }
        return false
    }

    // Head constructor name for a coarse "same shape" comparison (e.g. Result 'a 'b
    // vs Result Int Exception both have head "Result"). Precise arg agreement is
    // enforced later by unification; here we only rule out "no impl yields this shape".
    // THE head-name answer. This was a hand-written list that named Int, Float,
    // Str and Bool and fell through to `type::class.simpleName` for the rest —
    // so a diagnostic about a `Frac`, `Char` or `Bytes` said `FracType`.
    private fun typeHeadName(type: MezzeType): String = TypeNames.head(type)

    private fun findMatchingAbilityImpl(
        abilityName: String,
        primaryType: MezzeType
    ): Pair<TypingContext.AbilityImplInfo, Map<String, MezzeType>>? {
        val allImpls = abilityImpls(abilityName)

        // Which annotation is the RECEIVER? For a single-param ability it's the
        // only one; for a multi-param ability (`Scale 'by for 'a`) the impl's
        // `targetTypeAnnotations` maps positionally to the ability's type params
        // (`AbilityImplFactory` builds it as concreteArgs + targetTypes, "extra
        // params first, self last"), so the receiver sits at the ability's
        // `receiverTypeParam` index. We match `primaryType` (the receiver) against
        // that annotation only — the non-receiver args are pinned separately by
        // the ability-required constraint, and matching the receiver is what
        // disambiguates which impl supplies the `having` bindings.
        val abilityDecl = registry.lookupAbility(abilityName)
        val receiverIdx = abilityDecl?.let { decl ->
            decl.receiverTypeParam?.let { rp -> decl.typeParams.indexOf(rp) }
        }?.takeIf { it >= 0 }

        for (impl in allImpls) {
            val annotations = impl.targetTypeAnnotations ?: continue
            // Pick the receiver annotation: the ability-declared receiver index
            // when it's in range, else fall back to the last annotation (the
            // `for X` target is always last in the positional tuple).
            val receiverAnnotation = when {
                annotations.size == 1 -> annotations.first()
                receiverIdx != null && receiverIdx < annotations.size -> annotations[receiverIdx]
                else -> annotations.last()
            }
            val typeVarBindings = mutableMapOf<String, MezzeType>()
            val matched = TypeAnnotationMatcher.typeMatchesAnnotation(
                primaryType, receiverAnnotation, registry.typeDeclarations, impl.typeVars, typeVarBindings
            )
            if (matched) return impl to typeVarBindings
        }
        return null
    }

    /**
     * Find the impl whose FULL class-arg tuple matches [classArgs] (in the same
     * positional order the impl stores them: `AbilityImplFactory` builds
     * `targetTypeAnnotations` as the ability's class-args followed by the `for`
     * target). Unlike [findMatchingAbilityImpl] (receiver-only), this disambiguates
     * impls that share a receiver — e.g. `NumAdd Float for Float` vs
     * `NumAdd Int for Float`, which differ only in the non-receiver class arg —
     * so the RIGHT impl's `having` bindings are used for `'out` resolution.
     */
    private fun findMatchingAbilityImplByArgs(
        abilityName: String,
        classArgs: List<MezzeType>
    ): Pair<TypingContext.AbilityImplInfo, Map<String, MezzeType>>? {
        for (impl in abilityImpls(abilityName)) {
            val annotations = impl.targetTypeAnnotations ?: continue
            if (annotations.size != classArgs.size) continue
            val typeVarBindings = mutableMapOf<String, MezzeType>()
            val matched = classArgs.zip(annotations).all { (actualType, annotation) ->
                TypeAnnotationMatcher.typeMatchesAnnotation(
                    actualType, annotation, registry.typeDeclarations, impl.typeVars, typeVarBindings
                )
            }
            if (matched) return impl to typeVarBindings
        }
        return null
    }

    /**
     * A LOCAL conversion, and deliberately still local — see the note below.
     *
     * It is lossy next to [TypeAnnotationConverter]: a record's and a variant's
     * OPENNESS never becomes a row var, and a function type's EFFECTS and
     * ABILITY CONSTRAINTS are simply unset.
     *
     * MEASURED attempt to delegate to the shared converter, both halves recorded
     * because the failures are the useful part:
     *  - `convert(annotation, resolveTypeHash = …, resolveAbilityHash = …)` broke
     *    FIVE tests. Stamping a content hash turns a name-matched
     *    `TypeApplication` into a `Declared` one, and `identityVerdict` then calls
     *    a hashed side and a hashless side DISTINCT where they used to match by
     *    name — so codec impls stopped being found
     *    ("`{ code: Str }` does not implement 'FromJson'").
     *  - `convert(annotation)` with no hash resolvers recovered three of the five.
     *    `CrossModuleFromJsonWrapperTest.one-level wrapper, multi-field target`
     *    and `StoredConstraintResolutionTest.an inferred binding does not carry
     *    variables absent from its signature` still fail, so at least one more
     *    conversion flag is load-bearing for ability matching.
     *
     * Those two tests are the signal for whoever finishes the merge. Until then
     * this stays, because a converter that is lossy in a KNOWN way beats one that
     * is faithful in an unvalidated one.
     */
    /**
     * Delegates to the one converter, with FRESH type variables.
     *
     * Fresh is deliberate and load-bearing (#312): this converts an ability
     * signature for use against a particular call site, so a written `'a` must
     * become a variable that unifies with whatever the caller has. A shared or
     * rigid variable would clash with the caller's concrete type.
     */
    private fun typeAnnotationToMezzeType(annotation: ParsedTypeAnnotation): MezzeType =
        com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(
            annotation,
            config = com.mezze.language.typechecker.util.TypeAnnotationConverter.registryConfig(registry),
            // A FRESH cache per call: this instantiates a signature for ONE use,
            // so its variables must unify with the caller's types rather than
            // persisting across unrelated conversions.
        )

    /**
     * Ability-impl lookup, hash-aware. Returns the UNION of the ability's
     * hash-keyed impls (resolved from [abilityName] via the registry — the same
     * pure fn the well-known table's generator uses) and its name-keyed impls,
     * deduped by content hash.
     *
     * The two populations are NOT interchangeable: USER impls carry the ability's
     * decl content hash and land in the by-hash index, while BUILT-IN impls
     * (`Ord for Int`, `Eq for Int`, …) are hashless and live only in the name
     * index. Returning just one silently drops the other — e.g. a user `Ord for
     * Str` would hide the builtin `Ord for Int`. Merging keeps the hash channel
     * (which disambiguates two same-named abilities from different modules) while
     * still surfacing the hashless builtins the name index holds.
     */
    private fun abilityImpls(abilityName: String, abilityHash: Hash? = null): List<TypingContext.AbilityImplInfo> {
        val hash = abilityHash ?: registry.resolveAbilityHash(abilityName)
        val byName = context.getAbilityImpls(abilityName)
        if (hash == null) return byName
        val byHash = context.getAbilityImplsByDeclHash(hash)
        // The name channel stays — impls whose module merely IMPORTED the ability
        // are untagged and it is the only key they have — but it may not supply an
        // impl that says it is for a DIFFERENT ability. That is the impl's own
        // testimony, so excluding it cannot lose a real answer, and admitting it is
        // how `show_b::Show`'s impl discharged a demand for `show_a::Show`.
        //
        // Narrowing this further was tried and reverted twice: dropping the name
        // channel entirely, and admitting only untagged impls while ignoring byHash
        // when non-empty. Both broke `Default.default` at Int and at Bool.
        val nameAdmissible = byName.filter { it.abilityDeclHash == null || it.abilityDeclHash == hash }
        if (byHash.isEmpty()) return nameAdmissible
        val seen = HashSet<Hash>()
        return (byHash + nameAdmissible).filter { seen.add(it.contentHash) }
    }

    /**
      * @param loc where the obligation was written, threaded purely so the
      *   auto-derivation failure below can be squiggled. An error the editor
      *   cannot place is an error the user has to go looking for.
      */
    /**
     * (ability, ground type arguments) already proved implemented. Impls are only
     * ever added while a checker lives, so a "yes" stays true; asking again
     * re-matched the type against every impl of the ability — one more per
     * module checked, so the cost of `==` grew with the size of the project.
     */
    private val provedImplemented = HashSet<List<Any?>>()

    internal fun checkAbilityImplementation(
        abilityName: String,
        typeArgs: List<MezzeType>,
        abilityHash: Hash? = null,
        loc: com.mezze.language.parsedast.Loc? = null,
        /** Types already on the derivation path — see [canDeriveOrHasImpl]. */
        seen: MutableSet<Any> = mutableSetOf(),
        /**
         * The same arguments BEFORE [closeOpenRecords] ran, when the caller
         * closed them.
         *
         * Impl matching wants the CLOSED shape: an open record unifies by
         * absorbing fields into its tail, so `{ x: Int, ... }` would match an
         * impl written for `{ x: Int, y: Str }`. DERIVATION wants the open one,
         * because whether a record is complete is the whole question for a
         * structural ability — see [DerivabilityRules.isOpenShape]. Closing
         * served both and could only answer one.
         */
        preCloseArgs: List<MezzeType>? = null,
    ): Boolean {
        val effectiveHash = abilityHash ?: registry.resolveAbilityHash(abilityName)
        val deriveArgs = preCloseArgs ?: typeArgs
        // Only ground arguments: a type variable may yet be bound to anything.
        //
        // The key carries the DERIVE args, not the closed ones. `{ x: Int }` and
        // `{ x: Int, ... }` close to the same shape, so a shared key would let
        // the closed record's `true` answer be replayed for the open one — the
        // cache would reintroduce exactly what this parameter exists to stop.
        val key = if (typeArgs.all { it.isGround } && deriveArgs.all { it.isGround }) {
            listOf(abilityName, effectiveHash, typeArgs, deriveArgs)
        } else null
        if (key != null && key in provedImplemented) return true
        val implemented = checkAbilityImplementationUncached(
            abilityName, typeArgs, effectiveHash, abilityHash, loc, seen, deriveArgs,
        )
        if (implemented && key != null) provedImplemented += key
        return implemented
    }

    private fun checkAbilityImplementationUncached(
        abilityName: String,
        typeArgs: List<MezzeType>,
        effectiveHash: Hash?,
        abilityHash: Hash?,
        loc: com.mezze.language.parsedast.Loc?,
        seen: MutableSet<Any>,
        deriveArgs: List<MezzeType> = typeArgs,
    ): Boolean {
        if (typeArgs.size == 1) {
            // Derivation is asked of the PRE-CLOSE argument, so an open record
            // is still open when the structural rule looks at it. The DERIVED
            // shape impl is registered against the closed one, which is what
            // runtime dispatch matches on.
            if (canDeriveAbility(abilityName, deriveArgs.first(), effectiveHash, seen)) {
                registerDerivedShapeImpl(effectiveHash, typeArgs.first())
                return true
            }
        }

        if (isCodecAbility(abilityName, abilityHash)) {
            // New codec ability shape (`docs/codec/redesign-2026-09.md`):
            //   Encode 'config for 'a          — 2 positional slots [config, data]
            //   Decode 'config 'a for 'in      — 3 positional slots [config, data, in]
            //   Format for 'config having 'out — 1 positional slot  [config]
            // We only auto-derive the Encode / Decode pair; Format impls come
            // from format modules and never need synthesis.
            if (effectiveHash == WellKnownHashConstants.ABILITY_ENCODE && typeArgs.size == 2) {
                val formatType = typeArgs[0]
                val dataType = typeArgs[1]
                if (checkCodecAbilityImplementation(abilityName, listOf(formatType, dataType), dataType, loc)) {
                    return true
                }
            } else if (effectiveHash == WellKnownHashConstants.ABILITY_DECODE && typeArgs.size == 3) {
                val formatType = typeArgs[0]
                val dataType = typeArgs[1]
                val inType = typeArgs[2]
                if (checkCodecAbilityImplementation(abilityName, listOf(formatType, dataType, inType), dataType, loc)) {
                    return true
                }
            }
        }

        // One lookup, not a second copy of it. This was an inline duplicate of
        // `abilityImpls` that had drifted: it consulted the hash index and then fell
        // back to the NAME with no check that the impls it got back were impls of
        // THIS ability. That is the path a cross-module same-name collision took —
        // `show_b`'s impl for `B` discharged a demand for `show_a::Show`, because the
        // fix applied to `abilityImpls` never ran here.
        val impls = abilityImpls(abilityName, effectiveHash)

        val unwrappedTypeArgs = typeArgs

        val hasImpl = impls.any { implInfo ->
            val annotations = implInfo.targetTypeAnnotations ?: return@any false

            if (annotations.size != unwrappedTypeArgs.size) return@any false

            val typeVarBindings = mutableMapOf<String, MezzeType>()

            // IDENTITY first, because the annotation path cannot answer this one.
            // It matches the impl's SOURCE SPELLING against `registry.typeDeclarations`
            // — the CONSUMER's — and a `use … as` alias lives only in the module that
            // WROTE the impl. So `impl Describe for Widget` looked up "Widget" in a
            // registry that only knows "Thing", found nothing, and fell to comparing
            // display names: "Thing" != "Widget".
            //
            //     "Thing does not implement 'Describe'.
            //      Available impls: impl Describe for Widget"
            //
            // naming the very impl it refused. `targetTypeHashes` was resolved at
            // REGISTRATION, in the module where that spelling means something, so it
            // travels. One declaration, one content hash, any number of local names.
            val identityMatches = run {
                val hashes = implInfo.targetTypeHashes
                if (hashes.size != unwrappedTypeArgs.size || hashes.any { it == null }) return@run false
                // BARE nominals only. A declaration hash names the DECLARATION,
                // not the application: `Wrap 'a` and `Wrap Color` are both the
                // `Wrap` declaration, so matching on it alone let an impl for
                // `Wrap 'a with Ord 'a` serve `Wrap Color` with no `Ord Color`
                // anywhere — OrdDerivationSoundness and DerivedEqRequiresFieldEq
                // stopped rejecting. Anything applied to arguments, on either
                // side, is left to the annotation matcher, which compares them.
                if (annotations.any { it !is ParsedNamedType }) return@run false
                if (unwrappedTypeArgs.any { appliedArgsOf(it).isNotEmpty() }) return@run false
                val wanted = unwrappedTypeArgs.map { declaredHashOf(it) }
                wanted.none { it == null } && wanted == hashes
            }

            // B-13: the impl's TARGET is a type the impl's OWN module declares, but
            // the consumer may not have imported it. `registry.typeDeclarations` is
            // the consumer's, so a target like `StatusBody` is absent and the
            // annotation cannot resolve — an anonymous `{ status, body }` then fails
            // to match `impl IntoResponse for StatusBody` purely for lack of an
            // import. Records are transparent: a bare record and a transparent record
            // alias are the same shape, so the match must not hinge on whether the
            // alias name is in scope. Resolve any unresolved target name GLOBALLY (it
            // is declared SOMEWHERE — in the impl's module) and hand that augmented
            // map to the matcher. `typeMatchesDeclaration` already keeps the
            // distinction: a record decl matches a record by its fields (structural),
            // while a newtype/variant decl matches only by hash/name (nominal), so a
            // bare record still never satisfies a nominal target.
            val matchDecls = run {
                val unresolved = annotations
                    .filterIsInstance<ParsedNamedType>()
                    .map { it.name }
                    .filter { it !in registry.typeDeclarations }
                    .distinct()
                if (unresolved.isEmpty()) {
                    registry.typeDeclarations
                } else {
                    val augmented = registry.typeDeclarations.toMutableMap()
                    for (name in unresolved) {
                        ModuleResolver.lookupTypeDeclaration(name)?.let { augmented[name] = it }
                    }
                    augmented
                }
            }

            val matches = identityMatches || unwrappedTypeArgs.zip(annotations).all { (actualType, annotation) ->
                TypeAnnotationMatcher.typeMatchesAnnotation(actualType, annotation, matchDecls, implInfo.typeVars, typeVarBindings)
            }

            if (!matches) return@any false

            if (typeVarBindings.isNotEmpty() && implInfo.operationConstraints.isNotEmpty()) {
                implInfo.operationConstraints.all { constraint ->
                    val resolvedTypeArgs = constraint.typeArgs.map { typeArg ->
                        when (typeArg) {
                            is ParsedNamedType -> {
                                val bound = typeVarBindings[typeArg.name]
                                if (bound != null) bound
                                else typeAnnotationToMezzeType(typeArg)
                            }
                            else -> typeAnnotationToMezzeType(typeArg)
                        }
                    }
                    // #86 sub-gap 2: when the with-clause has fewer args than the
                    // constrained ability's arity (e.g. `with Decode JsonC 'a`
                    // supplies 2 of Decode's 3 typeParams — 'config/'a but not
                    // 'in), the missing tail-slots correspond positionally to the
                    // OUTER impl's own receiver-type ('in). For an outer impl
                    // `FromJson 'a for Json`, the outer targets end with `Json`
                    // — that's the same `'in` the op body's `it` binds. Pad
                    // resolvedTypeArgs with the outer impl's trailing target
                    // types so the recursive check gets a full class-arg tuple.
                    // Without this, `Decode JsonC 'a` recursed with only
                    // [JsonC, Point] (2 args) and missed the codec-derive path
                    // which requires size 3 [config, data, in] — auto-derived
                    // decode was never triggered by `Type.from_json`.
                    val depAbility = registry.lookupAbility(constraint.abilityName)
                    val depArity = depAbility?.typeParams?.size ?: resolvedTypeArgs.size
                    val paddedTypeArgs = if (resolvedTypeArgs.size < depArity && annotations.size >= depArity - resolvedTypeArgs.size) {
                        val padCount = depArity - resolvedTypeArgs.size
                        val trailing = annotations.takeLast(padCount).map { ann ->
                            when (ann) {
                                is ParsedNamedType -> {
                                    val bound = typeVarBindings[ann.name]
                                    bound ?: typeAnnotationToMezzeType(ann)
                                }
                                else -> typeAnnotationToMezzeType(ann)
                            }
                        }
                        resolvedTypeArgs + trailing
                    } else {
                        resolvedTypeArgs
                    }
                    // A PARSED constraint: it carries a name and nothing else, so the
                    // registry is the only thing that can turn it into an identity.
                    checkAbilityImplementation(constraint.abilityName, paddedTypeArgs, registry.resolveAbilityHash(constraint.abilityName))
                }
            } else {
                true
            }
        }

        return hasImpl
    }

    private fun isCodecAbility(abilityName: String, abilityHash: Hash? = null): Boolean =
        WellKnownHashConstants.isCodecAbility(abilityHash ?: registry.resolveAbilityHash(abilityName))

    /**
     * Register an auto-derived codec impl. [allTypes] is the full positional
     * type tuple of the ability at the constraint site (Encode → [config,
     * data], Decode → [config, data, in]); [dataType] is the value shape the
     * emitter walks when it synthesizes the impl body.
     *
     * DP-10 (docs/codec/redesign-2026-09.md §Design principles): a missing
     * Tier-2 capability for the target format is a **compile-time error at
     * the offending field path**, never a runtime "field 'encode_variant'
     * not found". Before registering, walk the value shape and verify every
     * Tier-2 impl the emit would call is available for this config. If any
     * are missing, THROW with the path — the ability system's usual
     * "no impl" error surfaces the encode/decode site rather than a
     * cryptic runtime crash inside the auto-derived body.
     */
    private fun checkCodecAbilityImplementation(
        abilityName: String,
        allTypes: List<MezzeType>,
        dataType: MezzeType,
        loc: com.mezze.language.parsedast.Loc? = null,
    ): Boolean {
        if (!codecGenerator.isSerializable(dataType)) {
            return false
        }

        if (allTypes.any { containsVarType(it) }) {
            return false
        }

        val effectiveHash = registry.resolveAbilityHash(abilityName)
        val isEncode = effectiveHash == WellKnownHashConstants.ABILITY_ENCODE
        val isDecode = effectiveHash == WellKnownHashConstants.ABILITY_DECODE
        if (isEncode || isDecode) {
            val configType = allTypes[0]
            val missing = walkTier2Capabilities(dataType, configType, isEncode, path = emptyList())
            if (missing != null) {
                throw com.mezze.language.typechecker.TypeCheckError(
                    message = "Cannot auto-derive ${if (isEncode) "Encode" else "Decode"} " +
                        "${typeHeadName(configType)} for ${typeHeadName(dataType)}: " +
                        "format lacks ${missing.abilityName} " +
                        (if (missing.path.isEmpty()) "(at root)"
                         else "at field path .${missing.path.joinToString(".")}"),
                    loc = loc,
                    errorType = com.mezze.language.typechecker.ErrorType.ABILITY_ERROR,
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0408_NO_IMPLEMENTATION,
                )
            }
        }

        val hashBuilder = MezzeHashBuilder()
        hashBuilder.append("codec_impl")
        hashBuilder.append(abilityName)
        // #317: canonical MezzeTypeHasher, not lossy mezzeTypeToString (see the
        // single-param codec site above for why the field-name-only string collides).
        for (t in allTypes) com.mezze.language.ast.hashing.appendType(hashBuilder, t)
        val implKey = Hash(hashBuilder.build().toFullHexString())

        if (generatedCodecImpls.containsKey(implKey)) {
            return true
        }

        generatedCodecImpls[implKey] = GeneratedCodecImpl(
            abilityName = abilityName,
            targetTypes = allTypes,
            contentHash = implKey
        )
        return true
    }

    /**
     * Derived `Eq` for an ANONYMOUS record shape. Declared records / variants get
     * their derived instance generated once, in their declaring module
     * (ContextBuilder.deriveAbilityImpls); an anonymous `{ p: P }` has no declaring
     * module, so — like a codec impl — the module that compares it synthesizes the
     * instance (TypedModuleEmitter → DerivedImplGenerator). Only shapes holding a
     * DECLARED-impl leaf (a newtype somewhere inside) need one: for an all-structural
     * shape the runtime's structural equality is already the derived instance, and
     * generating an impl per record literal would only slow that path down.
     */
    private fun registerDerivedShapeImpl(abilityHash: Hash?, type: MezzeType) {
        if (!WellKnownHashConstants.isEq(abilityHash)) return
        if (type !is MezzeType.RecordType || type.identity !is TypeIdentity.Anonymous || type.isOpen) return
        if (containsVarType(type) || !hasDeclaredImplLeaf(type)) return
        val hashBuilder = MezzeHashBuilder()
        hashBuilder.append("derived_eq_shape")
        com.mezze.language.ast.hashing.appendType(hashBuilder, type)
        val implKey = Hash(hashBuilder.build().toFullHexString())
        if (generatedCodecImpls.containsKey(implKey)) return
        generatedCodecImpls[implKey] = GeneratedCodecImpl(
            abilityName = "Eq",
            targetTypes = listOf(type),
            contentHash = implKey,
        )
    }

    /** Does [type] contain, at any depth, a component whose `Eq` is a DECLARED
     *  impl rather than structural — i.e. a newtype? Declared records / variants
     *  are opened through the registry; a recursive type is cut at its back-edge. */
    private fun hasDeclaredImplLeaf(type: MezzeType, seen: MutableSet<String> = mutableSetOf()): Boolean {
        if (type is MezzeType.NewtypeType) return true
        if (type is MezzeType.TypeApplication) {
            val decl = registry.lookupType(type.constructor) ?: ModuleResolver.lookupTypeDeclaration(type.constructor)
            if (decl?.definition is ParsedNewtypeDef) return true
            if (!seen.add(type.constructor)) return false
            val expanded = expandTypeApplicationToRecord(type, registry) ?: expandTypeApplicationToVariant(type, registry)
            if (expanded != null) return hasDeclaredImplLeaf(expanded, seen)
        }
        return type.anyChild { hasDeclaredImplLeaf(it, seen) }
    }

    /** Missing-Tier-2 report used by [walkTier2Capabilities]. */
    private data class MissingTier2(val abilityName: String, val path: List<String>)

    /**
     * Walk the value shape and, for each shape that requires a Tier-2 impl
     * from the format, verify the impl exists. Returns the first missing
     * requirement (with field path) or null if every shape is covered.
     *
     * Mirrors [CodecGenerator]'s emit walk so the check is exactly what
     * gets called at runtime — no false positives (asking for an impl the
     * emitter wouldn't call) or false negatives (letting emit reach an
     * unregistered `.encode_*` method).
     */
    private fun walkTier2Capabilities(
        dataType: MezzeType,
        configType: MezzeType,
        isEncode: Boolean,
        path: List<String>,
    ): MissingTier2? {
        val prefix = if (isEncode) "Encode" else "Decode"

        fun require(abilityName: String): MissingTier2? {
            // Tier-2 codec abilities (EncodeScalar, EncodeRecord, …) are stdlib
            // (std::codec::core). Resolve them by IDENTITY, not by the name in the
            // consumer's scope: a project using `x.to_js {}` need not import
            // std::codec::core, so resolveAbilityHash(name) can be null — and a
            // null hash drops abilityImpls' by-hash channel, so a dependency
            // package's `impl EncodeScalar for JsC` (tagged by that very hash) is
            // never found and the derivation wrongly reports "format lacks
            // EncodeScalar" (B-10). The identity is available whether or not the
            // name is in scope.
            val hash = com.mezze.language.typechecker.StdlibIdentities.ability(abilityName)
                ?: registry.resolveAbilityHash(abilityName)
            val impls = abilityImpls(abilityName, hash)
            val hit = impls.any { impl ->
                val ann = impl.targetTypeAnnotations?.firstOrNull() ?: return@any false
                val bindings = mutableMapOf<String, MezzeType>()
                TypeAnnotationMatcher.typeMatchesAnnotation(configType, ann, registry.typeDeclarations, impl.typeVars, bindings)
            }
            return if (hit) null else MissingTier2(abilityName, path)
        }

        // The top-level shape → Tier-2 family decision is the ONE place that
        // must agree with CodecGenerator's emit; it lives in Tier2Classifier
        // (see Tier2Shape.kt). A null family is a type with no Tier-2 call at
        // this level — VarType / FunctionType / EffectRow / a non-Nat newtype
        // (not auto-derivable; the missing user impl surfaces as a normal
        // unresolved-ability error) / a user Declared app expanded elsewhere.
        val shape = com.mezze.language.typechecker.codec.Tier2Classifier.of(dataType)
            ?: return null

        return when (shape) {
            Tier2Shape.SCALAR -> require("${prefix}Scalar")

            Tier2Shape.OPTION -> require("${prefix}Option") ?: run {
                // Inner element: structural `| Some { val }, None |` reads it off
                // the Some payload; the `Option 'a` type-application off its arg.
                val inner = when (dataType) {
                    is MezzeType.VariantType -> dataType.typeArgs.firstOrNull()
                        ?: (dataType.constructors[BuiltinTypes.SOME] as? MezzeType.RecordType)
                            ?.fields?.get(BuiltinTypes.VAL_FIELD)
                    is MezzeType.TypeApplication -> dataType.args.firstOrNull()
                    else -> null
                } ?: return@run null
                walkTier2Capabilities(inner, configType, isEncode, path + "?")
            }

            Tier2Shape.RECORD -> require("${prefix}Record") ?: run {
                val rec = dataType as? MezzeType.RecordType ?: return@run null
                for ((fieldName, fieldType) in rec.fields) {
                    val nested = walkTier2Capabilities(fieldType, configType, isEncode, path + fieldName)
                    if (nested != null) return nested
                }
                null
            }

            Tier2Shape.VARIANT -> require("${prefix}Variant") ?: run {
                val v = dataType as? MezzeType.VariantType ?: return@run null
                for ((ctorName, payload) in v.constructors) {
                    if (payload != null) {
                        val nested = walkTier2Capabilities(payload, configType, isEncode, path + ctorName)
                        if (nested != null) return nested
                    }
                }
                null
            }

            Tier2Shape.SEQUENCE -> require("${prefix}Sequence") ?: run {
                val app = dataType as? MezzeType.TypeApplication ?: return@run null
                // Set/SortedSet use the `{}` path label; List/Seq use `[]`.
                val label = if (app.constructor == BuiltinTypes.SET ||
                    app.constructor == BuiltinTypes.SORTED_SET) "{}" else "[]"
                app.args.firstOrNull()?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + label)
                }
            }

            Tier2Shape.MAPPING -> require("${prefix}Mapping") ?: run {
                val app = dataType as? MezzeType.TypeApplication ?: return@run null
                val k = app.args.getOrNull(0)?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + "key")
                }
                if (k != null) return k
                app.args.getOrNull(1)?.let {
                    walkTier2Capabilities(it, configType, isEncode, path + "value")
                }
            }
        }
    }

    internal fun containsVarType(type: MezzeType): Boolean {
        return type is MezzeType.VarType || type.anyChild { containsVarType(it) }
    }

    /**
     * Strip open-row holes (`rowVar`) from records/variants recursively, yielding the
     * closed shape written by the programmer. Used both by codec (which serializes the
     * closed shape) and by [validateAbilityConstraints] (which must test a structural
     * ability against the closed shape rather than defer on the open row — HOLE C).
     */
    internal fun closeOpenRecords(type: MezzeType): MezzeType {
        return when (type) {
            is MezzeType.RecordType -> {
                val needsClosing = type.rowVar != null || type.fields.values.any { needsRowClosing(it) }
                if (!needsClosing) {
                    return type
                }
                val closedFields = type.fields.mapValues { (_, fieldType) ->
                    closeOpenRecords(fieldType)
                }
                MezzeType.RecordType(
                    fields = closedFields,
                    rowVar = null,
                    identity = type.identity,
                    // Carried: these are how a generic alias was instantiated and
                    // are what makes the type print `Box Int` rather than `Box`.
                    // A positional rebuild that omits them silently un-prints it.
                    typeArgs = type.typeArgs.map { closeOpenRecords(it) },
                )
            }
            is MezzeType.TypeApplication -> {
                if (type.args.none { needsRowClosing(it) }) {
                    return type
                }
                val closedArgs = type.args.map { closeOpenRecords(it) }
                WellKnownTypeApp.of(type.constructor, closedArgs, (type.identity as? TypeIdentity.Declared)?.hash)
            }
            is MezzeType.VariantType -> {
                val needsClosing = type.rowVar != null || type.constructors.values.any { it != null && needsRowClosing(it) }
                if (!needsClosing) {
                    return type
                }
                val closedConstructors = type.constructors.mapValues { (_, payload) ->
                    payload?.let { closeOpenRecords(it) }
                }
                MezzeType.VariantType(closedConstructors, rowVar = null, identity = type.identity)
            }
            is MezzeType.FunctionType -> {
                if (!needsRowClosing(type.paramType) && !needsRowClosing(type.returnType)) return type
                MezzeType.FunctionType(
                    paramType = closeOpenRecords(type.paramType),
                    returnType = closeOpenRecords(type.returnType),
                    effects = type.effects,
                    abilityConstraints = type.abilityConstraints
                )
            }
            is MezzeType.VarType -> type
            is MezzeType.EffectRow -> type
            is MezzeType.IntType,
            is MezzeType.FloatType,
            is MezzeType.StringType,
            is MezzeType.FracType,
            is MezzeType.CharType,
            is MezzeType.BytesType,
            is MezzeType.NewtypeType -> type
        }
    }

    private fun needsRowClosing(type: MezzeType): Boolean {
        return when (type) {
            is MezzeType.RecordType -> type.rowVar != null
            is MezzeType.VariantType -> type.rowVar != null
            else -> false
        } || type.anyChild { needsRowClosing(it) }
    }

    /** Structural derivability ONLY — never consults a declared impl for [type]
     *  itself (fields/constructors recurse through [canDeriveOrHasImpl]). Internal so
     *  ImplValidator can reject a hand-written impl on a type the compiler already
     *  derives the ability for (coherence: one instance per type). */
    internal fun canDeriveAbility(
        abilityName: String,
        type: MezzeType,
        abilityHash: Hash? = null,
        seen: MutableSet<Any> = mutableSetOf(),
    ): Boolean = com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(
        abilityName, type, abilityHash, registry, seen,
    ) { name, componentType, hash, seenSoFar -> canDeriveOrHasImpl(name, componentType, hash, seenSoFar) }

    private fun canDeriveOrHasImpl(
        abilityName: String,
        type: MezzeType,
        abilityHash: Hash? = null,
        seen: MutableSet<Any> = mutableSetOf(),
    ): Boolean {
        // The ANCESTORS of this type, before the attempt below adds its own visits.
        val onPath = HashSet(seen)
        if (canDeriveAbility(abilityName, type, abilityHash, seen)) return true
        // The retry WITHOUT the hash is load-bearing and must stay until the demand
        // side is fixed. Making the hash answer final was tried and reverted: it
        // broke `Default.default` at Int and at Bool (StaticAbilityOpTest), because
        // the hash a demand arrives with is not always the one its ability is
        // registered under, and the by-name retry is what currently repairs that.
        // The hash is only trustworthy once `DeclarationRegistry` stops keying
        // abilities by name — see AbilityIdentityCrossModuleTest.
        // The fallback continues the SAME path. Restarting it with an empty set forgot
        // which types were already being derived: a recursive variant whose payload
        // holds a component with no instance (`Node { left: Tree, age: Age }`) failed,
        // fell back, re-entered `Tree` as if new, reached the same payload, and
        // recursed until the stack overflowed — T0214 on plain
        // `Node { left = Leaf, age = Age.(3), right = Leaf }`.
        //
        // The ancestors only — not what the failed attempt added. `seen` is a visit
        // set that is never unwound, so after trying `Age` it contains `Age`, and
        // handing THAT to the fallback answered "already on the path, so derivable"
        // for the very type that just failed.
        if (abilityHash != null && checkAbilityImplementation(abilityName, listOf(type), abilityHash, seen = HashSet(onPath))) return true
        return checkAbilityImplementation(abilityName, listOf(type), seen = HashSet(onPath))
    }

    /**
     * Render the `impl … where { ... }` skeleton suggested in an ability error,
     * keyed on the ability's DECLARED SHAPE (never on hard-coded names):
     *
     *  - Non-class-param ability (no params before `for`, no `having`) →
     *    `impl <Ability> for <receiver> where { ... }` (Ord, Eq, Show, …).
     *  - Class-param / having ability (e.g. `NumMul 'r for 'l having 'out`) →
     *    `impl <Ability> <class-args…> for <receiver> having <assoc> = ... where { ... }`,
     *    with `...` as the placeholder for each associated type's value. Class
     *    args are omitted from the head when there are none; the `having` clause
     *    is omitted when the ability declares no associated types.
     *
     * [receiverRendered] is the `for` target; [classArgsRendered] are the
     * ability's class-args (the params before `for`), already pretty-printed and
     * in declared order. [withBody] appends the ` where { ... }` tail (used for
     * the actionable "implement:" suggestion; the terser "Available impls" list
     * omits it).
     */
    private fun renderImplSkeleton(
        abilityName: String,
        receiverRendered: String,
        classArgsRendered: List<String>,
        withBody: Boolean = true,
    ): String {
        val decl = registry.lookupAbility(abilityName)
        // typeParams = class-args + receiver (receiver last); associatedTypes = the
        // `having` names as written (e.g. "'out"). A missing decl falls back to the
        // observed args so a class-param impl still renders its class-args + having.
        val declaredClassArgCount = decl?.let { it.typeParams.size - 1 }?.takeIf { it >= 0 }
        val assocTypes = decl?.associatedTypes ?: emptyList()

        val classArgs = if (declaredClassArgCount != null) {
            classArgsRendered.take(declaredClassArgCount)
        } else {
            classArgsRendered
        }

        val body = if (withBody) " where { ... }" else ""

        val isClassParam = classArgs.isNotEmpty() || assocTypes.isNotEmpty()
        if (!isClassParam) {
            return "impl $abilityName for $receiverRendered$body"
        }

        val head = if (classArgs.isEmpty()) {
            "impl $abilityName for $receiverRendered"
        } else {
            "impl $abilityName ${classArgs.joinToString(" ")} for $receiverRendered"
        }
        val having = if (assocTypes.isEmpty()) "" else " having " + assocTypes.joinToString(", ") { "$it = ..." }
        return "$head$having$body"
    }

    /** Where a blanket impl lives, and what it targets — for an import hint. */
    private data class AbilityHome(val modulePath: String, val implTarget: String)

    /**
     * The module holding a BLANKET impl of [abilityName] — `impl X for 'a`, which
     * covers every type — when nothing here implements it.
     *
     * A blanket impl is matched where the constraint is DISCHARGED: the call site,
     * not where the function carrying the constraint was written. So a caller of
     * `with_query`, which is constrained on `ToQuery`, was told "`{ q: Str }` does
     * not implement 'ToQuery'. To enable this, implement: impl ToQuery for
     * { q: Str }". Every word true, and the advice points the wrong way — the impl
     * exists, it is simply not imported, and writing a second one is the last
     * thing anybody should do.
     *
     * Only a BLANKET impl earns this message. For `Ord`, where impls are written
     * per type, a type with no impl really does need one, and saying "import
     * std::abilities::compare" would send the reader somewhere useless. The
     * blanket case is the only one where "your type is already covered" is
     * provable, and it is exactly the case the old message got wrong.
     *
     * Read off the resolver's parsed modules, keyed by module path, because the
     * answer has to come from OUTSIDE the visible context by definition of the
     * problem — and because that map is the only complete one:
     * `PrecompiledStdlib.stdlibAbilityImpls` holds the 203 impls derivation needs
     * and no codec Tier-4 sugar at all, and `stdlibTypedModules` has 27 of the 75.
     */
    private fun blanketImplHome(abilityName: String): AbilityHome? {
        for ((modulePath, module) in ModuleResolver.getAllParsedModules()) {
            for (decl in module.decls) {
                if (decl !is ParsedImplAbilityDecl || decl.derived) continue
                val target = decl.target
                if (target !is ParsedImplTarget.Named || target.ability.localName != abilityName) continue
                val receiver = decl.targetTypes.lastOrNull() ?: continue
                if (receiver !is ParsedNamedType || !receiver.name.startsWith("'")) continue
                return AbilityHome(modulePath, renderAnnotation(receiver))
            }
        }
        return null
    }

    /**
     * BUG 49a: the module holding a CONCRETE impl of [abilityName] whose target
     * [receiver] provably IS — the case [blanketImplHome]'s rationale does not
     * cover. "Provably" is kept strict: a record receiver must have exactly the
     * target record's field names and field types, or a nominal receiver must
     * print as the target's name. Anything looser stays the skeleton, because
     * telling someone their type is covered when it is not is the worse error.
     */
    private fun concreteImplHome(abilityName: String, receiver: MezzeType?): AbilityHome? {
        if (receiver == null || receiver is MezzeType.VarType) return null
        val shown = prettyPrintType(receiver)
        for ((modulePath, module) in ModuleResolver.getAllParsedModules() + unloadedProjectModules()) {
            for (decl in module.decls) {
                // A module nothing loaded is a RAW parse, where `impl Bump for Box`
                // is still a performer-shaped decl — only resolution converts it.
                val targetName: String = when {
                    decl is ParsedImplAbilityDecl && !decl.derived -> {
                        val target = decl.target
                        if (target !is ParsedImplTarget.Named || target.ability.localName != abilityName) continue
                        (decl.targetTypes.lastOrNull() as? ParsedNamedType)?.name ?: continue
                    }
                    decl is ParsedPerformerDecl && decl.effect.localName == abilityName && decl.params.isEmpty() ->
                        decl.performerName
                    else -> continue
                }
                val named = ParsedNamedType(targetName, decl.loc)
                if (named.name.startsWith("'")) continue
                if (shown == named.name) return AbilityHome(modulePath, named.name)
                val rec = receiver as? MezzeType.RecordType ?: continue
                val def = module.decls.filterIsInstance<ParsedTypeDecl>()
                    .firstOrNull { it.name == named.name && it.typeParams.isEmpty() }
                    ?.definition as? ParsedRecordDef ?: continue
                if (def.isOpen || rec.rowVar != null) continue
                if (def.fields.map { it.name }.toSet() != rec.fields.keys) continue
                val same = def.fields.all { f ->
                    rec.fields[f.name]?.let { prettyPrintType(it) } == renderAnnotation(f.type)
                }
                if (same) return AbilityHome(modulePath, named.name)
            }
        }
        return null
    }

    /**
     * BUG 49a: the project modules nothing has loaded — by definition where an
     * UNIMPORTED impl lives. The root is recovered from a loaded project module:
     * module `a::b` at `<root>/a/b.mz`. Error path only, and capped.
     */
    private fun unloadedProjectModules(): Map<String, com.mezze.language.parsedast.ParsedModule> {
        val loaded = ModuleResolver.getAllStampedSources()
        val known = loaded.map { it.modulePath }.toSet()
        val roots = loaded.filterNot { com.mezze.language.ast.ModulePathConventions.isStdlib(it.modulePath) }
            .mapNotNullTo(LinkedHashSet()) { m ->
                val rel = m.modulePath.replace("::", "/") + ".mz"
                m.filePath.takeIf { it.endsWith(rel) }?.removeSuffix(rel)
            }
        val out = LinkedHashMap<String, com.mezze.language.parsedast.ParsedModule>()
        for (root in roots) {
            val base = java.nio.file.Paths.get(root.ifEmpty { "." })
            if (!java.nio.file.Files.isDirectory(base)) continue
            java.nio.file.Files.walk(base, 4).use { paths ->
                for (f in paths.filter { it.toString().endsWith(".mz") }.limit(200)) {
                    val mp = base.relativize(f).toString().removeSuffix(".mz").replace(java.io.File.separatorChar.toString(), "::")
                    if (mp in known || mp in out || mp.startsWith(".")) continue
                    runCatching {
                        com.mezze.language.parser.MezzeParser().parseParsedModule(java.nio.file.Files.readString(f), file = f.toString())
                    }.getOrNull()?.let { out[mp] = it }
                }
            }
        }
        return out
    }

    /**
     * The advice that goes with [generateAbilityErrorMessage] when the ability is
     * only missing an import: a `= hint:` line each, plus an `Import` fix hint so
     * an editor can offer one click.
     *
     * Separate from the message on purpose. A message says what went wrong, in one
     * line, in the reader's own terms; a hint says what to do about it. Merging the
     * two gave a sentence nobody could read to the end of.
     */
    internal fun abilityImportAdvice(
        abilityName: String,
        typeArgs: List<MezzeType>,
        loc: Loc?,
    ): Pair<List<String>, List<FixHint>> {
        if (abilityImpls(abilityName).isNotEmpty()) return emptyList<String>() to emptyList()
        val home = blanketImplHome(abilityName) ?: return emptyList<String>() to emptyList()
        val typeNames = typeArgs.map { prettyPrintType(it) }.joinToString(", ")
        val hints = listOf(
            "`${home.modulePath}` implements `$abilityName` for every type, " +
                "so `$typeNames` needs no impl of its own",
            "add `use ${home.modulePath}::{ $abilityName }` at the top of this file",
        )
        val fixes = if (loc == null) emptyList()
            else listOf(FixHint.Import(loc, abilityName, listOf(home.modulePath)))
        return hints to fixes
    }

    internal fun generateAbilityErrorMessage(abilityName: String, typeArgs: List<MezzeType>, loc: Loc? = null): String {
        val hasFunctionType = typeArgs.any { it is MezzeType.FunctionType }
        val typeNames = typeArgs.map { prettyPrintType(it) }.joinToString(", ")
        val primaryType = typeArgs.firstOrNull()?.let { prettyPrintType(it) } ?: typeNames

        val operator = loc?.let { SyntaxMetadata.getOperatorSyntax(it) }

        if (hasFunctionType) {
            return if (operator != null) {
                "Cannot use '$operator' with a function. Functions cannot implement $abilityName."
            } else {
                "Functions cannot implement '$abilityName'."
            }
        }

        if (operator != null) {
            val implExistsForType = abilityImplExistsForType(abilityName, typeArgs)
            return if (implExistsForType) {
                "Cannot use '$operator' with $typeNames. An `impl $abilityName for $primaryType` exists but is not " +
                    "visible at this call site — most likely the operator's stdlib helper isn't imported. " +
                    "Try adding `use std::${stdModuleForType(primaryType)}::{ * }` (or import the specific symbol used)." +
                    formatAbilityCandidates(abilityName)
            } else {
                // typeArgs here is `[receiver, class-args…]` (see solveAbilityRequired's
                // `[receiver] + typeArgs`), so the receiver leads and the class-args follow.
                val classArgsRendered = typeArgs.drop(1).map { prettyPrintType(it) }
                val skeleton = renderImplSkeleton(abilityName, primaryType, classArgsRendered)
                val advice = registry.lookupAbility(abilityName)?.metadata?.missing
                    ?: "To enable this, implement: $skeleton"
                "Cannot use '$operator' with $typeNames. $advice${formatAbilityCandidates(abilityName)}"
            }
        }

        // The fact is the compiler's; the advice is the ability author's when they
        // wrote one (`#{ missing: "…" }` on the declaration), else a skeleton impl.
        fun notImplemented(): String {
            val classArgsRendered = typeArgs.drop(1).map { prettyPrintType(it) }
            val skeleton = renderImplSkeleton(abilityName, primaryType, classArgsRendered)
            // Nothing visible implements it: before saying "write an impl",
            // check whether one already exists and is merely unimported.
            val home = if (abilityImpls(abilityName).isEmpty()) blanketImplHome(abilityName) else null
            if (home != null) return "`$abilityName` isn't imported here, so `$typeNames` can't use it"
            // BUG 49a: an impl for exactly this type exists, in a module nothing
            // here imports. Writing the suggested skeleton would be V0407 or V0406.
            concreteImplHome(abilityName, typeArgs.firstOrNull())?.let { h ->
                return "$typeNames does not implement '$abilityName' here: `${h.modulePath}` has " +
                    "`impl $abilityName for ${h.implTarget}`, and `$typeNames` is `${h.implTarget}`, but " +
                    "nothing in this module imports `${h.modulePath}`. Add " +
                    "`use ${h.modulePath}::{ ${h.implTarget} }` — do not write a second impl."
            }
            val candidates = formatAbilityCandidates(abilityName)
            // A candidate that asks for something is the likely fix, and the
            // skeleton is the likely MISTAKE: writing `impl Show for W U`
            // alongside a generic `impl Show for W 'a` is V0407 "Overlapping
            // ability impls", so the advice as written costs a compile cycle
            // and lands on a second error. `formatAbilityCandidates` has
            // already worked out which candidates carry requirements.
            val someCandidateRequires = candidates.contains("(requires ")
            val advice = registry.lookupAbility(abilityName)?.metadata?.missing
                ?: if (someCandidateRequires) {
                    "An impl below applies to this shape but requires more — implement what it " +
                        "asks for on the type argument. Only if none applies, write: $skeleton"
                } else {
                    "To enable this, implement: $skeleton"
                }
            return "$typeNames does not implement '$abilityName'. $advice$candidates"
        }

        return when (abilityName) {
            // Codec Tier 3 (docs/codec/redesign-2026-09.md): `Decode 'config 'a for 'in`.
            // Positional args are [config, data, in]; data is the target type,
            // often driven by a LHS type annotation or inherent-method syntax
            // (`Type.from_json { it = raw }`).
            "Decode" -> {
                val dataType = typeArgs.getOrNull(1)
                if (dataType is MezzeType.VarType) {
                    """Cannot infer decode target type. Add a type annotation:
  let result: MyType = it.decode { config = config }
  # or use inherent-method syntax:
  MyType.from_json { it = raw }"""
                } else notImplemented()
            }
            // Codec Tier 3: `Encode 'config for 'a`. Positional args are [config, data].
            "Encode" -> {
                val dataType = typeArgs.getOrNull(1)
                if (dataType is MezzeType.VarType) {
                    "Cannot infer encode source type. Add a type annotation to the value being encoded."
                } else notImplemented()
            }
            else -> notImplemented()
        }
    }

    /**
     * Does an impl of [abilityName] TARGET this type — setting aside whether the
     * impl's own `with` constraints can be discharged from HERE?
     *
     * That last clause is the entire purpose. [checkAbilityImplementation] answers
     * the strict question, and for a generic impl it also recurses into the impl's
     * `operationConstraints`: `impl Eq for List 'a … with Eq 'a` binds `'a = N` and
     * then demands `Eq N`, which an ISOLATED impl-body solve may simply not have in
     * scope. Deferring THAT to the top-level solve, where the imports are, is what
     * [deferExistingAbilityImpls] exists for. A type with no impl at all still
     * fails, because no target matches it.
     *
     * It used to be answered by rendering both sides to STRINGS and comparing them,
     * with a fallback comparing only the first space-separated word. It asks the
     * real question now, with the same matcher the strict check uses: bind the
     * target's type variables and compare the arguments positionally.
     *
     * MEASURED, because the reason to change it was a rule and not a failing case,
     * and the difference between those two matters here:
     *  - the exact string compare decided NOTHING — 0 firings across both suites;
     *  - the first-word fallback decided 5, every one a generic impl target against
     *    a concrete instantiation (`List 'a` vs `List N`, `Opt 'a` vs `Opt Color`),
     *    which it got right by accident;
     *  - it could not see through brackets — `['a]` vs `[N]` reads as `"['a]"` vs
     *    `"[N]"` — so it answered NO 4 times where a generic seq impl does cover
     *    the concrete query. Those 4 are the only divergences on `:typechecker:test`
     *    and there are none on `:interpreter:test`; both suites are green under
     *    either answer.
     *
     * NOT a fix for a reachable wrong answer, and the note that claimed otherwise
     * was wrong: the first-word hack cannot confuse `Seq Int` with `Seq Str`,
     * because the surface syntax cannot express an impl for a concretely-applied
     * type at all — `impl Show for Box Int` parses as TWO target slots and is
     * rejected on arity, and the stdlib has zero such impls. The justification is
     * the standing rule instead: a resolution path does not compare rendered type
     * names (see the `prettyPrintType`-is-lossy rule), and this predicate should
     * agree with its strict sibling rather than approximate it.
     */
    /** Public predicate for the codec emitter (via [ConstraintSolver]): does [configType]
     *  implement [abilityName]? Used only to pick the optional bulk ScalarSequence
     *  fast path — a "no" just means the generic Sequence walk is emitted instead. */
    internal fun implementsAbility(abilityName: String, configType: MezzeType): Boolean =
        abilityImplExistsForType(abilityName, listOf(configType))

    private fun abilityImplExistsForType(abilityName: String, typeArgs: List<MezzeType>): Boolean {
        if (typeArgs.isEmpty()) return false
        return abilityImpls(abilityName).any { info ->
            val annotations = info.targetTypeAnnotations ?: return@any false
            if (annotations.size != typeArgs.size) return@any false
            val typeVarBindings = mutableMapOf<String, MezzeType>()
            typeArgs.zip(annotations).all { (actualType, annotation) ->
                TypeAnnotationMatcher.typeMatchesAnnotation(
                    actualType, annotation, registry.typeDeclarations, info.typeVars, typeVarBindings,
                )
            }
        }
    }

    private fun stdModuleForType(primaryType: String): String = when {
        primaryType.startsWith("Int") -> "int"
        primaryType.startsWith("Float") -> "float"
        primaryType.startsWith("Nat") -> "nat"
        primaryType.startsWith("Bool") -> "bool"
        primaryType.startsWith("Str") -> "str"
        primaryType.startsWith("Char") -> "char"
        primaryType.startsWith("Frac") -> "frac"
        primaryType.startsWith("List") -> "collections::list"
        primaryType.startsWith("Map") -> "collections::map"
        primaryType.startsWith("Set") -> "collections::set"
        primaryType.startsWith("Seq") -> "collections::seq"
        primaryType.startsWith("Bytes") -> "collections::bytes"
        primaryType.startsWith("Option") -> "option"
        primaryType.startsWith("Result") -> "result"
        else -> "<unknown>"
    }

    private fun formatAbilityCandidates(abilityName: String): String {
        val impls = abilityImpls(abilityName)
        if (impls.isEmpty()) return ""
        // Each impl's own `with` constraints, kept beside its rendered target.
        // An impl may DEMAND something the ability never declares — the stdlib
        // relies on it (`impl Eq for List 'a` requires `Eq 'a`) — and a reader
        // told only "Available impls: impl Show for W 'a" cannot see why that
        // impl was declined. Worse, the accompanying advice says to write
        // `impl Show for W U`, which is V0407 "Overlapping ability impls"
        // against the generic one: the suggestion costs a compile cycle and
        // lands on a second error.
        val constraintsByTarget = mutableMapOf<String, List<String>>()
        val rendered = impls.mapNotNull { info ->
            val targets = info.targetTypeAnnotations
            val tuple = when {
                targets != null && targets.isNotEmpty() ->
                    targets.joinToString(", ") { renderAnnotation(it) }
                info.targetTypes.isNotEmpty() ->
                    info.targetTypes.joinToString(", ")
                else -> null
            }
            if (tuple != null) {
                val cons = info.operationConstraints
                    .map { c ->
                        val args = c.typeArgs.joinToString(" ") { renderAnnotation(it) }
                        if (args.isEmpty()) c.abilityName else "${c.abilityName} $args"
                    }
                    .distinct()
                // Several impls can render the same target tuple; the one that
                // asks for something is the informative one, so it wins.
                if (cons.isNotEmpty() || tuple !in constraintsByTarget) {
                    constraintsByTarget[tuple] = cons
                }
            }
            tuple
        }.distinct()
            // Sort before taking: the impl set's iteration order is not stable
            // (it now includes transitively-carried impls), so a fixed order
            // keeps the "Available impls" list — and its snapshots — deterministic.
            .sorted()
        if (rendered.isEmpty()) return ""
        val shown = rendered.take(5)
        val suffix = if (rendered.size > shown.size) ", … (${rendered.size - shown.size} more)" else ""
        // Each entry is the impl's rendered target tuple = `[class-args…, receiver]`
        // (`allTypeArgs = abilityTypeArgs + targetTypes`, receiver LAST). Split it
        // back into class-args + receiver so the impl form renders correctly for
        // class-param abilities (`impl NumMul Int for Int having 'out = ...`) while
        // single-target abilities stay `impl Ord for Int`. Split by the ability's
        // declared class-arg count (leading N slots = class-args, remainder =
        // receiver) so a receiver that itself contains a comma stays intact.
        val classArgCount = registry.lookupAbility(abilityName)
            ?.let { it.typeParams.size - 1 }?.takeIf { it >= 0 } ?: 0
        val implList = shown.joinToString("; ") { targetTuple ->
            val parts = targetTuple.split(", ")
            val n = classArgCount.coerceAtMost((parts.size - 1).coerceAtLeast(0))
            val classArgs = parts.take(n)
            val receiver = parts.drop(n).joinToString(", ")
            val skeleton = renderImplSkeleton(abilityName, receiver, classArgs, withBody = false)
            val requires = constraintsByTarget[targetTuple].orEmpty()
            if (requires.isEmpty()) skeleton
            else skeleton + " (requires " + requires.joinToString(", ") { "`$it`" } + ")"
        }
        return "\n  Available impls: $implList$suffix"
    }

    /** @see renderParsedAnnotation — kept as a member so the nine call sites
     *  in this class read unchanged. */
    private fun renderAnnotation(a: ParsedTypeAnnotation): String =
        renderParsedAnnotation(a)

    internal fun isConcrete(type: MezzeType): Boolean {
        return when (type) {
            is MezzeType.VarType, is MezzeType.EffectRow -> false
            is MezzeType.RecordType -> type.rowVar == null && !type.anyChild { !isConcrete(it) }
            is MezzeType.VariantType -> type.rowVar == null && !type.anyChild { !isConcrete(it) }
            else -> !type.anyChild { !isConcrete(it) }
        }
    }

    internal fun tryBidirectionalInference(abilityName: String, typeArgs: List<MezzeType>, abilityHash: Hash? = null): Substitution? {
        val resolvedHash = abilityHash ?: registry.resolveAbilityHash(abilityName)
        // New codec Tier 3: `Decode 'config 'a for 'in` — positional [config, data, in].
        // When only 'a is unbound and there's exactly one derived Decode impl
        // matching the concrete [config, in] pair, infer 'a from it.
        if (resolvedHash == WellKnownHashConstants.ABILITY_DECODE && typeArgs.size == 3) {
            val formatType = typeArgs[0]
            val dataType = typeArgs[1]
            val inType = typeArgs[2]

            if (formatType !is MezzeType.VarType && inType !is MezzeType.VarType && dataType is MezzeType.VarType) {
                val matchingImpls = generatedCodecImpls.values.filter { impl ->
                    registry.resolveAbilityHash(impl.abilityName) == WellKnownHashConstants.ABILITY_DECODE &&
                    impl.targetTypes.size >= 3 &&
                    typeMatchesMezzeType(formatType, impl.targetTypes[0]) &&
                    typeMatchesMezzeType(inType, impl.targetTypes[2])
                }

                if (matchingImpls.size == 1) {
                    val impl = matchingImpls.first()
                    val inferredType = impl.targetTypes[1]
                    return Substitution.single(dataType.variable, inferredType)
                }
            }
        }

        val allImpls = abilityImpls(abilityName)

        if (allImpls.isEmpty()) {
            return null
        }

        val matchingImpls = mutableListOf<List<ParsedTypeAnnotation>>()

        for (impl in allImpls) {
            val annotations = impl.targetTypeAnnotations
            if (annotations == null || annotations.size != typeArgs.size) {
                continue
            }

            var matches = true
            for (i in typeArgs.indices) {
                val constraintType = typeArgs[i]

                if (constraintType !is MezzeType.VarType) {
                    // NOTE the missing `impl.typeVars` argument. It is deliberate,
                    // and it is the only call in this file that omits it — the five
                    // siblings all pass it, so this reads like an oversight and is
                    // not one.
                    //
                    // Passing it would admit GENERIC impls (`impl Eq for ['a]`,
                    // `impl Eq for Result 'a 'e`), which do genuinely apply. But
                    // this loop is not asking "does this impl apply"; it is asking
                    // "is there exactly one impl concrete enough to PIN a variable",
                    // and the answer is then read straight out of the impl's
                    // annotation below. A generic slot yields `'a`, so pinning a
                    // variable to it substitutes one variable for another: no
                    // inference, and a fresh var where the caller expects a type.
                    //
                    // MEASURED: passing `impl.typeVars` flips 270 decisions in the
                    // typechecker suite, all false→true, overwhelmingly
                    // `impl Eq for ['a]` (174) and `impl Eq for Result 'a 'e` (58).
                    // Every one of those would enter `matchingImpls` and either
                    // trip the ambiguity guard below or pin a variable to a
                    // variable.
                    val matchesConcretely = TypeAnnotationMatcher.typeMatchesAnnotation(
                        constraintType, annotations[i], registry.typeDeclarations)
                    if (!matchesConcretely) {
                        matches = false
                        break
                    }
                }
            }

            if (matches) {
                matchingImpls.add(annotations)
            }
        }

        if (matchingImpls.isEmpty()) {
            return null
        }

        if (matchingImpls.size > 1) {
            return null
        }

        val implAnnotations = matchingImpls.first()
        val substitutionMap = mutableMapOf<TypeVar, MezzeType>()

        for (i in typeArgs.indices) {
            val constraintType = typeArgs[i]
            if (constraintType is MezzeType.VarType) {
                val inferredType = convertAnnotationToType(implAnnotations[i])
                if (inferredType != null) {
                    substitutionMap[constraintType.variable] = inferredType
                }
            }
        }

        return if (substitutionMap.isNotEmpty()) {
            Substitution(substitutionMap)
        } else {
            null
        }
    }

    /**
     * True when some position of [typeArgs] holds a concrete [MezzeType.FunctionType]
     * that no impl of [abilityName] can accept at THAT index — i.e. the obligation is
     * already unsatisfiable regardless of how the other (possibly still-var) positions
     * resolve. A function value is monotonic and can never implement an ability whose
     * impls target concrete named types, so this verdict is stable.
     *
     * Positionally exact: an impl with a generic type-var slot at the function's index
     * (`impl A for 'a`) MATCHES (TypeAnnotationMatcher returns true for a var slot), so
     * this correctly does NOT fire — a function passed where a fully-generic slot is
     * declared is legal. Var positions in [typeArgs] are skipped, mirroring
     * [tryBidirectionalInference]. Returns false if there is no function operand.
     */
    private fun functionOperandHasNoImpl(abilityName: String, typeArgs: List<MezzeType>, abilityHash: Hash? = null): Boolean {
        val fnIndices = typeArgs.indices.filter { typeArgs[it] is MezzeType.FunctionType }
        if (fnIndices.isEmpty()) return false

        val impls = if (abilityHash != null) {
            val byHash = context.getAbilityImplsByDeclHash(abilityHash)
            if (byHash.isNotEmpty()) byHash else context.getAbilityImpls(abilityName)
        } else {
            context.getAbilityImpls(abilityName)
        }

        // Reject if EVERY function position fails to match EVERY arity-compatible impl at
        // its own index. (A single function operand that matches no impl at its slot is
        // enough to make the whole obligation unsatisfiable.)
        return fnIndices.any { i ->
            impls.none { implInfo ->
                val annotations = implInfo.targetTypeAnnotations ?: return@none false
                if (annotations.size != typeArgs.size) return@none false
                TypeAnnotationMatcher.typeMatchesAnnotation(
                    typeArgs[i], annotations[i], registry.typeDeclarations, implInfo.typeVars
                )
            }
        }
    }

    /**
     * The nullable form, for callers that treat an unconvertible annotation as
     * "no answer" rather than an error.
     *
     * Previously this returned null for a qualified type (`a::b::T`) and for any
     * annotation containing one. The shared converter handles qualified types, so
     * those now convert rather than silently yielding null — a case that used to
     * abandon ability resolution. Kept nullable because the callers still branch
     * on it, and because a future unconvertible shape should not become an
     * exception at these sites.
     */
    private fun convertAnnotationToType(annotation: ParsedTypeAnnotation): MezzeType? =
        com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(
            annotation,
            config = com.mezze.language.typechecker.util.TypeAnnotationConverter.registryConfig(registry),
            // A FRESH cache per call: this instantiates a signature for ONE use,
            // so its variables must unify with the caller's types rather than
            // persisting across unrelated conversions.
        )

    /** The type arguments a nominal type was applied to, empty when none. */
    private fun appliedArgsOf(type: MezzeType): List<MezzeType> = when (type) {
        is MezzeType.TypeApplication -> type.args
        is MezzeType.VariantType -> type.typeArgs
        else -> emptyList()
    }

    /** A type's declaration hash, for the nominal shapes that carry one. */
    private fun declaredHashOf(type: MezzeType): Hash? {
        val identity = when (type) {
            is MezzeType.RecordType -> type.identity
            is MezzeType.VariantType -> type.identity
            is MezzeType.TypeApplication -> type.identity
            is MezzeType.NewtypeType -> type.identity
            else -> null
        }
        return (identity as? TypeIdentity.Declared)?.hash
    }

    private fun typeMatchesMezzeType(expected: MezzeType, actual: MezzeType): Boolean {
        if (expected == actual) return true
        if (expected is MezzeType.TypeApplication && actual is MezzeType.TypeApplication) {
            // Hash is authoritative: when both carry a content hash and they DIFFER,
            // these are distinct declarations and do NOT match, even by name. Mirrors
            // the unifyTypeApplications hash-veto (Stage 0 proved recursion-stable).
            val eh = (expected.identity as? TypeIdentity.Declared)?.hash
            val ah = (actual.identity as? TypeIdentity.Declared)?.hash
            if (eh != null && ah != null && eh != ah) return false
            // Name match OR equal-hash match (rename-safe alias); the hash clause
            // only ADDS matches — the hash-inequality reject above handled distinctness.
            return expected.constructor == actual.constructor ||
                (eh != null && ah != null && eh == ah)
        }
        return false
    }
}

/**
 * A parsed type annotation, rendered as the SOURCE a reader would write.
 *
 * Lifted out of [AbilityChecker] so a diagnostic anywhere can name a type the
 * way the author spelled it. The alternative was a second renderer, and the one
 * that existed was already correct about the awkward cases — a record's
 * openness, a variant's arms, a function's arrow.
 */
internal fun renderParsedAnnotation(a: ParsedTypeAnnotation): String = when (a) {
    is ParsedNamedType -> a.name
    is ParsedQualifiedType -> {
        val prefix = a.modulePath.joinToString("::")
        val head = if (prefix.isEmpty()) a.typeName else "$prefix::${a.typeName}"
        if (a.args.isEmpty()) head else "$head ${a.args.joinToString(" ") { renderParsedAnnotation(it) }}"
    }
    is ParsedTypeApp ->
        if (a.args.isEmpty()) a.constructor else "${a.constructor} ${a.args.joinToString(" ") { renderParsedAnnotation(it) }}"
    is ParsedRecordType -> {
        val fields = a.entries.joinToString(", ") { "${it.name}: ${renderParsedAnnotation(it.type)}" }
        if (a.isOpen) "{ $fields, ... }" else "{ $fields }"
    }
    is ParsedVariantType -> {
        val ctors = a.constructors.joinToString(", ") { c ->
            val dt = c.dataType
            if (dt == null) c.name else "${c.name} ${renderParsedAnnotation(dt)}"
        }
        "| $ctors |"
    }
    is ParsedFunctionType ->
        "${renderParsedAnnotation(a.paramType)} -> ${renderParsedAnnotation(a.returnType)}"
    is ParsedSeqType -> "[${renderParsedAnnotation(a.elementType)}]"
    else -> a::class.simpleName?.removePrefix("Parsed")?.removeSuffix("Type") ?: "?"
}
