package com.mezze.language.typechecker.validation

import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.codec.CodecGenerator
import com.mezze.language.typechecker.hashing.ContentHashComputer
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.TypeAnnotationMatcher
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedMatch
import com.mezze.language.typedast.forEachChild

class TypeValidator(
    private val context: TypingContext,
    private val registry: DeclarationRegistry = DeclarationRegistry.EMPTY,
    private val implDeclarations: Map<String, ParsedPerformerDecl> = emptyMap(),
    private val strictTopLevel: Boolean = false,
) {
    private val typeDeclarations: Map<String, ParsedTypeDecl> get() = registry.typeDeclarations
    private val effectDeclarations: Map<String, ParsedEffectDecl> get() = registry.effectDeclarations
    private val effectValidator = EffectValidator(context)
    private val matchValidator = MatchValidator(typeDeclarations, registry)
    private val performValidator = PerformValidator(typeDeclarations, implDeclarations)
    private val unknownTypeValidator = UnknownTypeValidator(registry)
    private val recursiveTypeValidator = RecursiveTypeValidator()
    private val aliasEffectRowValidator = AliasEffectRowValidator()
    // Imported abilities come from the registry; locally-declared ones the
    // validator reads off the module itself, so a module that declares its own
    // ability is checked even when the registry cannot see it.
    private val withConstraintArityValidator =
        WithConstraintArityValidator { name -> registry.lookupAbility(name)?.typeParams }

    /**
     * What is wrong with the module AS WRITTEN — asked before anything is solved.
     *
     * These three read the parsed module and the declaration registry and nothing
     * else: no substitution, no constraint results, no typed tree. They answer
     * whether a name resolves, whether a type constructor got the right number of
     * arguments, whether a type can be built at all, and whether an alias's
     * effect row is well formed. None of that depends on inference.
     *
     * They used to run at the END, beside the validators that DO need the solve,
     * and ordering decided which diagnostic a user saw: only the FIRST collected
     * error is reported, so a program whose annotation named an unimported type
     * was told `Cannot use '+' with Int, PubId. To enable this, implement: impl
     * NumAdd PubId` — a suggestion to write an impl for a type that does not
     * exist. The solver had faithfully reasoned about a nonexistent type and
     * reported what it found, and the real error was sitting further down the
     * list.
     *
     * Rust reports E0412 "cannot find type" and does not then complain about the
     * operator. Running these first means the same: a module that is not
     * well-formed as written never reaches the solver, so it cannot produce
     * advice about types it does not have.
     */
    fun validateAsWritten(module: ParsedModule): List<ValidationError> =
        unknownTypeValidator.validate(module) +
            recursiveTypeValidator.validate(module) +
            aliasEffectRowValidator.validate(module) +
            withConstraintArityValidator.validate(module)

    fun validate(
        module: ParsedModule,
        constraintResults: Map<String, BindingFacts>,
        substitution: Substitution,
        typedModule: TypedModule? = null,
        /** What is checked of each binding besides: its ability requirements. */
        perBinding: ((name: String, finalType: MezzeType) -> List<ValidationError>)? = null,
    ): ValidationResult {
        val errors = mutableListOf<ValidationError>()
        val warnings = mutableListOf<String>()

        // S5.1 (#364): exhaustiveness reads the DECIDED TypedMatch nodes off the
        // just-emitted TypedModule. Each TypedMatch carries its UNERASED
        // scrutineeSourceType (#376), keyed here by the match node's Loc (which
        // equals the ParsedMatch's Loc — emit stamps `loc = expr.loc`). The
        // MatchValidator looks the decided type up by Loc instead of re-inferring
        // it from the constraint-time side-table.
        val decidedScrutineeTypes: Map<Loc, MezzeType> =
            typedModule?.let { buildDecidedScrutineeTypes(it) } ?: emptyMap()
        // A `comptime` thunk that captures a run-time value (V0802): decided on the typed tree, so `mez check`
        // says it where `mez build` would, not only when the program is built.
        typedModule?.let { errors.addAll(openComptimeThunks(it)) }


        // Where each binding was written, so an error about one can be squiggled
        // rather than reported against the file at large.
        // Every name a decl BINDS, not just `variableName` — that accessor casts
        // the pattern to ParsedVariablePattern and throws on `let { x, y } = …`.
        val bindingLocs: Map<String, Loc> = buildMap {
            for (decl in module.decls.filterIsInstance<ParsedLetDecl>()) {
                for (name in decl.pattern.extractBindings()) putIfAbsent(name, decl.loc)
            }
        }

        for ((bindingName, result) in constraintResults) {
            val finalType = substitution.apply(result.type)

            val abilityValueErrors =
                validateBuiltInAbilityUsage(finalType, bindingName, bindingLocs[bindingName])
            errors.addAll(abilityValueErrors)

            perBinding?.let { errors.addAll(it(bindingName, finalType)) }
        }

        for (decl in module.decls) {
            when (decl) {
                is ParsedLetDecl -> {
                    errors.addAll(validateParsedAnnotation(decl, substitution, constraintResults))
                    errors.addAll(validateParsedTopLevelEffects(decl, substitution, constraintResults))
                    errors.addAll(validateHermeticInferredEffects(decl, substitution, constraintResults))
                    val scrutineeType = if (decl.isSimpleBinding) {
                        constraintResults[decl.variableName]?.type?.let { substitution.apply(it) }
                    } else null
                    if (scrutineeType != null) errors.addAll(validateLetPattern(decl.pattern, scrutineeType))
                    errors.addAll(validatePatternsInExpression(decl.value, substitution, decidedScrutineeTypes))
                }
                is ParsedTopLevelExpr -> {
                    // A bare expression at the top level parses (it's the REPL/eval
                    // affordance — a single expression IS the program), but in a
                    // real program file it has nothing to run it and silently never
                    // executes. In strict (program) mode, flag it. `strictTopLevel`
                    // is false for the eval/REPL/interpreter paths, so this only
                    // fires for `mez check`/`dev`/`build` and any frontend that opts
                    // into program mode.
                    if (strictTopLevel) {
                        val before = module.decls.getOrNull(module.decls.indexOf(decl) - 1)
                        errors.add(ValidationError.TopLevelExpression(decl.loc, StrandedExpression.cause(decl.expression, before)))
                    }
                    errors.addAll(validatePatternsInExpression(decl.expression, substitution, decidedScrutineeTypes))
                }
                is ParsedImplAbilityDecl -> {
                    // An impl operation's body is a body like any other, and was
                    // not walked at all — so a `match` inside one was never
                    // checked for coverage. `it` has exactly the impl's target
                    // group, so section 5 applies with nothing added: a closed
                    // target needs every arm, and a missing one reached the
                    // interpreter as `no variant tag matched`.
                    for (op in decl.operations) {
                        errors.addAll(
                            validatePatternsInExpression(
                                op.implementation, substitution, decidedScrutineeTypes,
                            ),
                        )
                    }
                }
                is ParsedEffectDecl -> errors.addAll(effectValidator.validateEffectDeclaration(decl))
                is ParsedPerformerDecl -> {
                    val effectDecl = effectDeclarations[decl.effect.localName]
                    if (effectDecl != null) errors.addAll(effectValidator.validateEffectImpl(decl, effectDecl))
                    // The same omission the ability branch above records, left on
                    // the performer side: a performer's op body is a body like any
                    // other, and was not walked, so a `match` inside one was never
                    // checked for coverage. The symptom is the one that comment
                    // names — measured here as, verbatim,
                    //
                    //   error[I0004]: Non-exhaustive match: no variant tag matched
                    //                 — typechecker exhaustiveness guarantee violated
                    //
                    // for `op: { n: Three } -> Int` implemented with two of three
                    // arms, while the IDENTICAL body in a plain `pub let` is
                    // V0601. The op's params are already bound at the declared
                    // types by `ImplValidator.validateImplOperationBody`, so the
                    // walk has the scrutinee type it needs.
                    for (op in decl.operations) {
                        errors.addAll(
                            validatePatternsInExpression(
                                op.implementation, substitution, decidedScrutineeTypes,
                            ),
                        )
                    }
                }
                else -> {}
            }
        }

        val parsedFunctionDefs = buildMap {
            for (decl in module.decls) {
                if (decl is ParsedLetDecl && decl.isSimpleBinding) {
                    (decl.value as? ParsedLambda)?.let { put(decl.variableName, it) }
                }
            }
        }
        for (decl in module.decls) {
            val (expr, currentDeclName) = when (decl) {
                is ParsedLetDecl -> {
                    val name = if (decl.isSimpleBinding) decl.variableName else null
                    decl.value to name
                }
                is ParsedTopLevelExpr -> decl.expression to null
                else -> null to null
            }
            if (expr == null) continue
            errors.addAll(performValidator.validatePerformExpressionsInExpression(expr, implDeclarations, effectDeclarations, parsedFunctionDefs))
            errors.addAll(matchValidator.validateParsedMatchesInExpr(expr, decidedScrutineeTypes))
        }

        return if (errors.isEmpty()) {
            ValidationResult.Success(warnings)
        } else {
            ValidationResult.Failure(errors)
        }
    }

    /**
     * S5.1 (#364): collect every emitted TypedMatch's UNERASED scrutineeSourceType,
     * keyed by the match node's Loc, across all decl / ability-impl / performer
     * bodies. This is the exhaustiveness oracle the MatchValidator reads — the
     * decided node, not a constraint-time re-inference. A Bool match emits a
     * TypedIf (not a TypedMatch), so it's absent here; that's fine — the Bool /
     * constructor-pattern exhaustiveness path is handled separately from the
     * source AST.
     */
    /** Each `Comptime.comptime { eval = … }` whose thunk closes over a run-time value, as the compiler refuses it. */
    private fun openComptimeThunks(typedModule: TypedModule): List<ValidationError> {
        val out = mutableListOf<ValidationError>()
        fun walk(expr: TypedExpr) {
            if (expr is com.mezze.language.typedast.TypedPerformOp &&
                com.mezze.language.typechecker.WellKnownHashConstants.isComptime(expr.effectHash, expr.operationName)) {
                val thunk = (expr.arg as? com.mezze.language.typedast.TypedRecord)?.entries
                    ?.filterIsInstance<com.mezze.language.typedast.TypedRecordEntry.Field>()
                    ?.firstOrNull { it.name == "eval" }?.value as? com.mezze.language.typedast.TypedLambda
                if (thunk != null && thunk.captures.isNotEmpty()) {
                    try {
                        com.mezze.language.typechecker.comptime.ComptimeRules.checkThunkIsClosed(thunk.captures.map { it.name }, thunk.loc)
                    } catch (e: com.mezze.language.typechecker.TypeCheckError) {
                        out.add(ValidationError.StructuralError(e.message ?: "", e.loc, e.code, e.hints, e.fixHints))
                    }
                }
            }
            expr.forEachChild(::walk)
        }
        for (decl in typedModule.decls) if (decl is com.mezze.language.typedast.TypedLetDecl) walk(decl.value)
        for (impl in typedModule.abilityImpls) impl.operations.values.forEach(::walk)
        for (performer in typedModule.performerDecls) performer.operations.values.forEach(::walk)
        return out
    }

    private fun buildDecidedScrutineeTypes(typedModule: TypedModule): Map<Loc, MezzeType> {
        val out = mutableMapOf<Loc, MezzeType>()
        fun walk(expr: TypedExpr) {
            if (expr is TypedMatch) out[expr.loc] = expr.scrutineeSourceType
            expr.forEachChild(::walk)
        }
        for (decl in typedModule.decls) {
            if (decl is com.mezze.language.typedast.TypedLetDecl) walk(decl.value)
        }
        for (impl in typedModule.abilityImpls) impl.operations.values.forEach(::walk)
        for (performer in typedModule.performerDecls) performer.operations.values.forEach(::walk)
        return out
    }

    private fun validateParsedAnnotation(
        decl: ParsedLetDecl,
        substitution: Substitution,
        constraintResults: Map<String, BindingFacts>
    ): List<ValidationError> {
        val parsedAnnotation = decl.typeAnnotation ?: return emptyList()
        if (!decl.isSimpleBinding) return emptyList()
        val inferredType = constraintResults[decl.variableName]?.type ?: return emptyList()
        // Not wrapped in a catch that returns emptyList(). Failing to read the
        // annotation would silently SKIP the annotation-vs-inferred check, which is
        // the one thing this function exists to do. Measured at zero firings.
        val annotatedType =
            TypeAnnotationConverter.convert(
                parsedAnnotation,
                resolveTypeHash = { name -> registry.lookupType(name)?.let { d -> d.identity } },
                // THIS module's abilities, so a local `ability Ord` shadows the
                // prelude's as it does everywhere else. Without it the annotation
                // was stamped from the generated stdlib table and compared against
                // an inferred side carrying the local declaration.
                resolveAbilityHash = { name -> registry.resolveAbilityHash(name) },
                // `<Logger>` under `{ Log as Logger }` is the row the body performs, `<Log>`.
                effectName = { name, stamped, at ->
                    com.mezze.language.typechecker.util.EffectNames.declared(name, stamped, at, registry::lookupEffect)
                },
                resolveTypeAlias = { name ->
                    registry.lookupType(name)?.let { d ->
                        com.mezze.language.typechecker.context.ContextBuilder
                            .aliasedAnnotationForTypeDecl(d)?.let { ann -> ann to d.typeParams }
                    }
                }
            )
        val finalType = substitution.apply(inferredType)
        if (!alphaEquivalent(annotatedType, finalType, mutableMapOf())) {
            return listOf(ValidationError.AnnotationMismatch(
                bindingName = decl.variableName, annotatedType = annotatedType,
                inferredType = finalType, loc = decl.loc,
                difference = describeDifference(annotatedType, finalType),
            ))
        }
        return emptyList()
    }

    /**
     * Which of [alphaEquivalent]'s tests failed, in words — for the cases the
     * PRINTER DOES NOT SHOW.
     *
     * `prettyPrintType` renders a function's parameter and return types, so a
     * difference there speaks for itself. It does not render the ability
     * constraint list, which `abilityNamesMatch` compares, so a mismatch in it
     * printed as "annotation says {} -> Int, but inferred {} -> Int" — a message
     * asserting a difference while showing none. Reached from a body whose own
     * error left an unresolved constraint behind, which is exactly when a reader
     * is least able to guess.
     *
     * Null when the difference is already visible in the printed types; the
     * message then keeps its original wording. Only the OUTERMOST arrow is
     * examined, because that is where an invisible difference can arise without
     * the printed forms diverging — a nested one changes what is printed.
     */
    private fun describeDifference(annotated: MezzeType, inferred: MezzeType): String? {
        if (annotated !is MezzeType.FunctionType || inferred !is MezzeType.FunctionType) return null

        fun constraintNames(c: List<MezzeType.FunctionAbilityConstraint>) =
            c.filter { it.abilityName != "Inspect" }.map { it.abilityName }.distinct().sorted()

        if (!abilityNamesMatch(annotated.abilityConstraints, inferred.abilityConstraints)) {
            val want = constraintNames(annotated.abilityConstraints)
            val got = constraintNames(inferred.abilityConstraints)
            val extra = got - want.toSet()
            val missing = want - got.toSet()
            return when {
                // The common shape: the body needs an ability the signature never
                // promised the caller would supply.
                extra.isNotEmpty() && missing.isEmpty() ->
                    "the body needs `with ${extra.joinToString(", ")}`, which the annotation " +
                        "does not declare"
                missing.isNotEmpty() && extra.isEmpty() ->
                    "the annotation declares `with ${missing.joinToString(", ")}`, which the " +
                        "body does not need"
                else ->
                    "they demand different abilities — annotation ${want.ifEmpty { listOf("none") }}, " +
                        "body ${got.ifEmpty { listOf("none") }}"
            }
        }
        if (!effectsMatch(annotated.effects, inferred.effects)) {
            fun row(e: MezzeType.EffectRow?) = if (e == null) "no effects" else prettyPrintType(e)
            return "their effect rows differ — annotation ${row(annotated.effects)}, " +
                "body ${row(inferred.effects)}"
        }
        return null
    }

    private fun validateParsedTopLevelEffects(
        decl: ParsedLetDecl,
        substitution: Substitution,
        constraintResults: Map<String, BindingFacts>,
    ): List<ValidationError> {
        if (!decl.isSimpleBinding) return emptyList()
        val result = constraintResults[decl.variableName] ?: return emptyList()
        val finalType = substitution.apply(result.type)
        // Effect-model migration (S4): value types are bare now — read the INCURRED
        // effects off the ConstraintResult. A FUNCTION binding's effects are LATENT on
        // its arrow (it performs nothing until called), so it is never a stranded
        // top-level effect; only non-function bindings are.
        if (finalType is MezzeType.FunctionType) return emptyList()

        // A top-level non-function `let` whose RHS incurs an effect is suspect: the RHS
        // is an effectful computation and the module top level runs no handler. Whether
        // to reject depends on mode:
        //  - strict (mez build / mez run — real entry paths): reject ANY incurred effect.
        //  - permissive (mez test, REPL): reject only the "would execute at module load"
        //    case — performed with no residual named effect — so tests/REPL can still
        //    introspect an intermediate suspended value with a residual row.
        val hasNamedEffect = result.effects.isNotEmpty() || result.effectInstances.isNotEmpty()
        val incursEffect = hasNamedEffect || result.performed
        if (!incursEffect) return emptyList()
        val performedAndEmpty = result.performed && !hasNamedEffect

        val shouldReject = if (strictTopLevel) true else performedAndEmpty
        if (shouldReject) {
            val row = MezzeType.EffectRow(
                effects = result.effects,
                effectInstances = result.effectInstances,
                rowVar = null,
                performed = result.performed
            )
            return listOf(ValidationError.TopLevelPerformedEffects(
                bindingName = decl.variableName, effectRow = row, loc = decl.loc
            ))
        }
        return emptyList()
    }


    /**
     * #202: enforce the hermetic rule (Mut must be the only effect in scope) on a
     * binding's INFERRED effect row. The annotated form is rejected during
     * annotation conversion (V0504 thrown as a TypeCheckError), but an unannotated
     * fn that performs Mut inside a spawned/joined callback gets an inferred
     * {Mut, Async}/{Mut, Parallel} row that never passes through the annotation
     * converter — so it slipped through. We run the same check here on the solved
     * type. A DISCHARGED Mut is already absent from this row, so a
     * `perform LocalMut in …` then another effect is NOT rejected.
     *
     * Reported as a ValidationError (not thrown) so it surfaces as a normal
     * diagnostic; the emit phase swallows thrown exceptions, so throwing here
     * would be lost.
     */
    private fun validateHermeticInferredEffects(
        decl: ParsedLetDecl,
        substitution: Substitution,
        constraintResults: Map<String, BindingFacts>
    ): List<ValidationError> {
        if (!decl.isSimpleBinding) return emptyList()
        val finalType = substitution.apply(constraintResults[decl.variableName]?.type ?: return emptyList())
        val row = when (finalType) {
            is MezzeType.FunctionType -> finalType.effects
            else -> null
        } ?: return emptyList()

        fun resolveHash(name: String) = row.effectHashes[name] ?: registry.resolveEffectHash(name)
        val names = row.allEffectNames
        val hermetic = names.firstOrNull { WellKnownHashConstants.isMut(resolveHash(it)) } ?: return emptyList()
        if (names.size <= 1) return emptyList()
        val others = names.filter { !WellKnownHashConstants.isMut(resolveHash(it)) }
        return listOf(ValidationError.HermeticEffectConflict(
            bindingName = decl.variableName, hermeticEffect = hermetic, otherEffects = others.sorted(), loc = decl.loc
        ))
    }

    internal fun alphaEquivalent(type1: MezzeType, type2: MezzeType, mapping: MutableMap<TypeVar, TypeVar>): Boolean = when {
        type1 == type2 -> true
        type1 is MezzeType.VarType && type2 is MezzeType.VarType -> {
            val mapped = mapping[type1.variable]
            if (mapped != null) mapped == type2.variable else { mapping[type1.variable] = type2.variable; true }
        }
        type1 is MezzeType.VarType || type2 is MezzeType.VarType -> true
        type1 is MezzeType.FunctionType && type2 is MezzeType.FunctionType ->
            alphaEquivalent(type1.paramType, type2.paramType, mapping) &&
            alphaEquivalent(type1.returnType, type2.returnType, mapping) &&
            effectsMatch(type1.effects, type2.effects) &&
            abilityNamesMatch(type1.abilityConstraints, type2.abilityConstraints)
        type1 is MezzeType.RecordType && type2 is MezzeType.RecordType ->
            type1.fields.keys == type2.fields.keys &&
            type1.fields.all { (k, v) -> alphaEquivalent(v, type2.fields[k]!!, mapping) }
        // Variant subtyping: the annotated variant (type1) may declare MORE
        // arms than the inferred body (type2) uses — the body just happens to
        // return a narrow subset. Every arm the body USES must exist in the
        // annotation with an alphaEquivalent payload. This is Mezze's Bool
        // model: `let x : Bool = True` — True (one arm) satisfies Bool (two).
        type1 is MezzeType.VariantType && type2 is MezzeType.VariantType ->
            type2.constructors.keys.all { k -> k in type1.constructors.keys } &&
            type2.constructors.all { (k, v) ->
                val v1 = type1.constructors[k]
                (v == null && v1 == null) || (v != null && v1 != null && alphaEquivalent(v1, v, mapping))
            }
        type1 is MezzeType.TypeApplication && type2 is MezzeType.TypeApplication ->
            type1.constructor == type2.constructor && type1.args.size == type2.args.size &&
            type1.args.zip(type2.args).all { (a, b) -> alphaEquivalent(a, b, mapping) }
        else -> false
    }

    private fun effectsMatch(e1: MezzeType.EffectRow?, e2: MezzeType.EffectRow?): Boolean = when {
        e1 == null && e2 == null -> true
        e1 != null && e2 != null -> {
            // #274-B: With `<...>` (row var) either row is open — an open
            // annotation is compatible with any superset of its declared
            // effects that the body actually performs.
            val bothClosed = e1.rowVar == null && e2.rowVar == null
            if (bothClosed) e1.effects == e2.effects
            else {
                // Open side must be a subset of the other's effects.
                val (open, other) = if (e1.rowVar != null) e1 to e2 else e2 to e1
                open.effects.all { it in other.effects }
            }
        }
        // The annotation wrote `<...>` and nothing more, and what it was bound to performs nothing: no row at all.
        // An open row that names nothing is what a function performing nothing satisfies too.
        e1 != null -> e1.rowVar != null && e1.allEffectNames.isEmpty()
        else -> false
    }

    /**
     * The two constraint lists demand the same abilities — by DECLARATION, not by
     * spelling.
     *
     * Keyed on the declaration hash when both sides carry one, on the name only
     * when either does not. Matching is PAIRWISE and not via a single key: a
     * constraint carrying a hash and its counterpart without one would produce
     * different keys (`hash` vs `name`) for the same ability.
     *
     * Hash-keying this failed for a long time, and the failure was real. Two
     * separate defects had to be fixed first:
     *   - BUG 24: identity was dropped at generalization and re-resolved by
     *     spelling at the call site;
     *   - the annotated side was converted with the GENERATED stdlib name->hash
     *     table, which cannot see a local declaration, so a module declaring its
     *     own `ability Ord` had its annotation stamped with the STDLIB's Ord while
     *     the inferred side carried the local one. `TypeValidator` now passes the
     *     module's registry as the converter's ability resolver.
     *
     * `Inspect` is excluded on both sides: it is derived for everything, so its
     * presence says nothing about whether the two lists demand the same abilities.
     */
    private fun abilityNamesMatch(
        c1: List<MezzeType.FunctionAbilityConstraint>,
        c2: List<MezzeType.FunctionAbilityConstraint>
    ): Boolean {
        fun same(a: MezzeType.FunctionAbilityConstraint, b: MezzeType.FunctionAbilityConstraint): Boolean {
            val ah = a.abilityHash
            val bh = b.abilityHash
            return if (ah != null && bh != null) ah == bh else a.abilityName == b.abilityName
        }
        val l1 = c1.filter { it.abilityName != "Inspect" }
        val l2 = c2.filter { it.abilityName != "Inspect" }
        return l1.all { a -> l2.any { b -> same(a, b) } } && l2.all { b -> l1.any { a -> same(a, b) } }
    }

    private fun validateBuiltInAbilityUsage(
        type: MezzeType,
        context: String,
        loc: Loc?,
    ): List<ValidationError> {
        if (type !is MezzeType.VariantType) return emptyList()
        return type.constructors.keys
            .filter { BuiltInAbilities.isBuiltInAbility(it) }
            .map { ValidationError.AbilityUsedAsValue(abilityName = it, context = context, loc = loc) }
    }

    fun validateParsedExhaustiveness(
        matchExpr: ParsedMatch,
        scrutineeType: MezzeType,
        canReportUnreachableWildcard: Boolean = true,
    ): ValidationResult = matchValidator.validateParsedExhaustiveness(
        matchExpr, scrutineeType, canReportUnreachableWildcard,
    )

    internal fun findSimilarNames(target: String, candidates: List<String>, maxDistance: Int = 3): List<String> =
        StringDistance.findSimilar(target, candidates, maxDistance, maxResults = 3)

    private fun validateLetPattern(pattern: ParsedPattern, scrutineeType: MezzeType): List<ValidationError> = when (pattern) {
        is ParsedRecordPattern -> validateRecordPattern(pattern, scrutineeType)
        is ParsedNewtypePattern -> validateLetPattern(pattern.inner, scrutineeType)
        else -> emptyList()
    }

    private fun validateRecordPattern(pattern: ParsedRecordPattern, scrutineeType: MezzeType): List<ValidationError> {
        if (pattern.isOpen) return emptyList()
        val recordType = scrutineeType as? MezzeType.RecordType ?: return emptyList()
        val missing = recordType.fields.keys - pattern.entries.map { it.name }.toSet()
        return if (missing.isNotEmpty()) listOf(ValidationError.NonExhaustiveRecordPattern(
            missingFields = missing.sorted(), pattern = pattern, recordType = recordType, loc = pattern.loc
        )) else emptyList()
    }

    private fun validatePatternsInExpression(
        expr: ParsedExpr,
        substitution: Substitution,
        decidedScrutineeTypes: Map<Loc, MezzeType> = emptyMap(),
    ): List<ValidationError> = buildList { patternErrorsInto(this, expr, substitution, decidedScrutineeTypes) }

    /** [validatePatternsInExpression]'s errors, added to [out] as the walk meets them: one list for the whole expression. */
    private fun patternErrorsInto(
        out: MutableList<ValidationError>,
        expr: ParsedExpr,
        substitution: Substitution,
        decidedScrutineeTypes: Map<Loc, MezzeType>,
    ): Unit = with(out) {
        fun recurse(e: ParsedExpr) = patternErrorsInto(out, e, substitution, decidedScrutineeTypes)
        when (expr) {
            is ParsedDo -> {
                for (stmt in expr.statements) when (stmt) {
                    is ParsedStatement.Let -> recurse(stmt.value)
                    is ParsedStatement.Expr -> recurse(stmt.expr)
                }
                recurse(expr.result)
            }
            is ParsedLambda -> recurse(expr.body)
            is ParsedIf -> { recurse(expr.condition); recurse(expr.thenBranch); recurse(expr.elseBranch) }
            is ParsedFunctionCall -> { recurse(expr.function); recurse(expr.arguments) }
            is ParsedRecordLit -> expr.entries.forEach { entry ->
                when (entry) {
                    is ParsedRecordEntry.Field -> entry.value?.let { recurse(it) }
                    is ParsedRecordEntry.Spread -> recurse(entry.expr)
                }
            }
            is ParsedMatch -> {
                recurse(expr.scrutinee)
                // Coverage is judged against the group the scrutinee SOLVED to,
                // not against a group reconstructed from the arms.
                //
                // `inferParsedScrutineeTypeFromPatterns` builds a variant out of
                // the patterns present, so the arms cover it by construction and
                // a missing arm can never be reported. It is the right fallback
                // when nothing decided a type — a scrutinee whose group is still
                // open — but it must not be the first choice, or whether a match
                // is checked depends on whether its group happens to carry a
                // declared NAME. That was measurable: the same group, the same
                // single arm, accepted inline and correctly refused behind a
                // `type` alias.
                // Both sources are consulted, and either may report. Neither is
                // reliably the better one: the DECIDED type can come back erased
                // or closed for an unannotated parameter, where the pattern walk
                // still sees the declaration's open tail; and the pattern walk
                // builds its group OUT OF the arms, so on its own it can never
                // report a missing arm. Taking the first failure of the two is
                // sound in the direction that matters — it can only add errors,
                // never hide one — and it is what lets a group be checked whether
                // or not it carries a declared name.
                // Pair each candidate with whether it may judge a wildcard arm
                // unreachable: the reconstructed group is built OUT OF the arms,
                // so it is always closed and always fully covered, and that
                // verdict from it means nothing (see the parameter's comment).
                val candidates = listOfNotNull(
                    decidedScrutineeTypes[expr.loc]?.let { it to true },
                    matchValidator.inferParsedScrutineeTypeFromPatterns(expr)?.let { it to false },
                )
                for ((scrutineeType, mayJudgeWildcard) in candidates) {
                    val result = validateParsedExhaustiveness(
                        expr, substitution.apply(scrutineeType), mayJudgeWildcard,
                    )
                    if (result is ValidationResult.Failure) { addAll(result.errors); break }
                }
                (matchValidator.validateParsedUnreachablePatterns(expr) as? ValidationResult.Failure)?.let { addAll(it.errors) }
                for (case in expr.cases) { recurse(case.body); case.guard?.let { recurse(it) } }
            }
            is ParsedVariantConstruct -> expr.value?.let { recurse(it) }
            is ParsedNewtypeConstruct -> recurse(expr.value)
            is ParsedMemberAccess -> recurse(expr.receiver)
            is ParsedSeqLit -> expr.elements.forEach { when (it) {
                is ParsedSeqElement.Regular -> recurse(it.expr)
                is ParsedSeqElement.Spread -> recurse(it.expr)
            }}
            is ParsedStringLit -> expr.parts.forEach { if (it is ParsedStringPart.Interpolation) recurse(it.expr) }
            is ParsedPerform -> {
                recurse(expr.body)
                expr.handlers.forEach { it.params?.let { p -> recurse(p) } }
            }
            is ParsedPipe -> { recurse(expr.left); recurse(expr.right) }
            is ParsedParens -> recurse(expr.expr)
            is ParsedQuote -> recurse(expr.value)
            is ParsedMacroCall -> recurse(expr.compiled())
            is ParsedBinaryOp -> { recurse(expr.left); recurse(expr.right) }
            is ParsedIdentifier, is ParsedIntLit, is ParsedNatLit,
            is ParsedFloatLit, is ParsedFracLit,
            is ParsedCharLit, is ParsedPipePlaceholder,
            is ParsedEffectCall -> {}
        }
    }
}

/** What the validators read of a binding: its inferred type, and the effects evaluating it incurs. */
data class BindingFacts(
    val type: MezzeType,
    val effects: Set<String> = emptySet(),
    val effectInstances: Set<MezzeType.EffectInstance> = emptySet(),
    val performed: Boolean = false,
)
