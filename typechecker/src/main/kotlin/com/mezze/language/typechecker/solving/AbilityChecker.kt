package com.mezze.language.typechecker.solving

import com.mezze.language.typechecker.types.compose
import com.mezze.language.typechecker.tree.Resolution
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.ast.*
import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.abilities.BuiltInAbilities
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
import com.mezze.language.typechecker.derive.GeneratedCodecImpl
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

    /** Whether a use has an impl — written, derived, or generated into [generatedCodecImpls]: the rule both cores ask. */
    private val derivation = com.mezze.language.typechecker.derive.ImplDerivation(context, registry, generatedCodecImpls)

    /** @see com.mezze.language.typechecker.derive.ImplDerivation.checkAbilityImplementation */
    internal fun checkAbilityImplementation(
        abilityName: String,
        typeArgs: List<MezzeType>,
        abilityHash: Hash? = null,
        loc: Loc? = null,
        seen: MutableSet<Any> = mutableSetOf(),
        preCloseArgs: List<MezzeType>? = null,
    ): Boolean = derivation.checkAbilityImplementation(abilityName, typeArgs, abilityHash, loc, seen, preCloseArgs)

    /** @see com.mezze.language.typechecker.derive.ImplDerivation.canDeriveAbility */
    internal fun canDeriveAbility(abilityName: String, type: MezzeType, abilityHash: Hash? = null): Boolean =
        derivation.canDeriveAbility(abilityName, type, abilityHash)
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
                    com.mezze.language.typechecker.types.collectFreeTypeVars(it).asSequence()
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
    private fun abilityImpls(abilityName: String, abilityHash: Hash? = null): List<TypingContext.AbilityImplInfo> =
        com.mezze.language.typechecker.printing.abilityImplsFor(context, registry, abilityName, abilityHash)


    internal fun containsVarType(type: MezzeType): Boolean = com.mezze.language.typechecker.derive.containsVarType(type)

    internal fun closeOpenRecords(type: MezzeType): MezzeType = com.mezze.language.typechecker.printing.closeOpenRecords(type)



    private val faults = com.mezze.language.typechecker.printing.AbilityFaults(registry) { abilityImpls(it) }

    /** @see com.mezze.language.typechecker.printing.AbilityFaults.abilityImportAdvice */
    internal fun abilityImportAdvice(abilityName: String, typeArgs: List<MezzeType>, loc: Loc?): Pair<List<String>, List<FixHint>> =
        faults.abilityImportAdvice(abilityName, typeArgs, loc)

    /** @see com.mezze.language.typechecker.printing.AbilityFaults.generateAbilityErrorMessage */
    internal fun generateAbilityErrorMessage(abilityName: String, typeArgs: List<MezzeType>, loc: Loc? = null): String =
        faults.generateAbilityErrorMessage(abilityName, typeArgs, loc)

    /** Public predicate for the codec emitter (via [ConstraintSolver]): does [configType]
     *  implement [abilityName]? Used only to pick the optional bulk ScalarSequence
     *  fast path — a "no" just means the generic Sequence walk is emitted instead. */
    internal fun implementsAbility(abilityName: String, configType: MezzeType): Boolean =
        abilityImplExistsForType(abilityName, listOf(configType))

    /** @see com.mezze.language.typechecker.printing.AbilityFaults.abilityImplExistsForType */
    private fun abilityImplExistsForType(abilityName: String, typeArgs: List<MezzeType>): Boolean =
        faults.abilityImplExistsForType(abilityName, typeArgs)

    internal fun isConcrete(type: MezzeType): Boolean = com.mezze.language.typechecker.printing.isConcreteType(type)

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

    private fun functionOperandHasNoImpl(abilityName: String, typeArgs: List<MezzeType>, abilityHash: Hash? = null): Boolean =
        com.mezze.language.typechecker.printing.functionOperandHasNoImpl(context, registry, abilityName, typeArgs, abilityHash)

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
