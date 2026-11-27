package com.mezze.language.typechecker.solving

import com.mezze.language.typechecker.tree.Resolution
import com.mezze.language.ast.*
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.typechecker.types.UnificationResult
import com.mezze.language.typechecker.types.unify
import com.mezze.language.typechecker.types.namedHereTypeNamesOrNull
import com.mezze.language.typechecker.types.inScopeAliasNamesForSolverOrNull
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant

internal class VariantSolver(
    private val registry: DeclarationRegistry,
    private val patternBasedRowVars: MutableSet<RowVar>,
    private val mustBeOpenRowVars: MutableSet<RowVar>,
) {

    private val constructorIndex: Map<String, List<Pair<ParsedTypeDecl, ParsedVariantDef>>>
        get() = registry.variantConstructorIndex

    private sealed class VariantInferenceResult {
        data class Success(
            val variantType: MezzeType,
            val payloadConstraints: List<Constraint.Equality> = emptyList()
        ) : VariantInferenceResult()
        /**
         * [code] rides along so the diagnostic keeps its identity out of this
         * channel. It used to be message-only, so everything reported from
         * variant inference rendered as E0000 UNCATEGORIZED — unassertable and
         * not `--explain`able, which is how a correct refusal ("Green is not in
         * T") looked like an uncategorised internal failure.
         */
        data class Failure(
            val errorMessage: String,
            val code: ErrorCode = ErrorCode.T0201_TYPE_MISMATCH,
        ) : VariantInferenceResult()
    }

    fun inferVariantTypes(
        constraints: List<Constraint>,
    ): Pair<List<Constraint.Equality>, List<Pair<String, ErrorCode>>> {
        val constructorsByType = mutableMapOf<MezzeType, MutableMap<String, MezzeType?>>()
        val firstLocByType = mutableMapOf<MezzeType, Loc?>()

        for (constraint in constraints) {
            if (constraint is Constraint.HasConstructor) {
                val variantType = constraint.variantType
                if (variantType is MezzeType.VarType) {
                    constructorsByType
                        .getOrPut(variantType) { mutableMapOf() }[constraint.constructorName] = constraint.payloadType
                    if (variantType !in firstLocByType) firstLocByType[variantType] = constraint.loc
                }
            }
        }

        val inferredEqualities = mutableListOf<Constraint.Equality>()
        val errors = mutableListOf<Pair<String, ErrorCode>>()

        for ((typeVar, constructorsWithPayloads) in constructorsByType) {
            val constructorNames = constructorsWithPayloads.keys
            val result = findVariantWithConstructors(
                constructorNames,
                constructorsWithPayloads,
                loc = firstLocByType[typeVar],
            )

            when {
                result is VariantInferenceResult.Success -> {
                    inferredEqualities.add(
                        Constraint.Equality(
                            left = typeVar,
                            right = result.variantType,
                            context = "Inferred from constructors: ${constructorNames.joinToString()}",
                            loc = firstLocByType[typeVar],
                        )
                    )
                    inferredEqualities.addAll(result.payloadConstraints)
                }
                result is VariantInferenceResult.Failure -> {
                    errors.add(result.errorMessage to result.code)
                }
                result == null -> {
                    // No matching variant found - anonymous/structural variant
                }
            }
        }

        return Pair(inferredEqualities, errors)
    }

    private fun findVariantWithConstructors(
        constructors: Set<String>,
        constructorPayloads: Map<String, MezzeType?> = emptyMap(),
        loc: Loc? = null,
    ): VariantInferenceResult? {
        val rawCandidates = mutableSetOf<Pair<ParsedTypeDecl, ParsedVariantDef>>()
        for (constructorName in constructors) {
            constructorIndex[constructorName]?.let { variants ->
                rawCandidates.addAll(variants)
            }
        }

        val inScope = inScopeAliasNamesForSolverOrNull()
        val candidateVariants = if (inScope != null) {
            rawCandidates.filterTo(mutableSetOf()) { (typeDecl, _) ->
                typeDecl.name in inScope
            }
        } else rawCandidates

        if (candidateVariants.isEmpty()) {
            return null
        }

        // #263: a closed candidate that only PARTIALLY covers the constructor set
        // must not abort the scan — a later candidate may fully cover it (two
        // imported variants can share a constructor name). Remember the first
        // partial-cover failure and only return it once every candidate is
        // exhausted with no full match, so acceptance no longer depends on
        // candidate/import order. See project_tc_audit_2026-08 (#12).
        var deferredFailure: VariantInferenceResult.Failure? = null

        // ...and #263's other half: when SEVERAL candidates fully cover the set,
        // returning the first is the same order-dependence one step later.
        // `{ Timeout }` is covered by both `HttpError` and `CancelReason`, and
        // `candidateVariants` is a hash set, so which one a construction inferred
        // came down to iteration order. Collect every full cover and let the
        // PAYLOADS choose between them below.
        val fullCover = mutableListOf<Pair<ParsedTypeDecl, ParsedVariantDef>>()

        for ((typeDecl, definition) in candidateVariants) {
            val typeName = typeDecl.name
            val declaredConstructors = definition.constructors.map { it.name }.toSet()

            val matchingConstructors = constructors.intersect(declaredConstructors)

            if (matchingConstructors.isEmpty()) {
                continue
            }

            if (!definition.isOpen) {
                val invalidConstructors = constructors - declaredConstructors
                if (invalidConstructors.isNotEmpty()) {
                    // Partial cover — defer the failure and try the next candidate.
                    if (deferredFailure == null) {
                        val suggestions = invalidConstructors.map { invalid ->
                            val suggestion = StringDistance.suggestDidYouMean(
                                invalid,
                                declaredConstructors.toList()
                            )
                            if (suggestion != null) "'$invalid' ($suggestion)" else "'$invalid'"
                        }
                        val errorMsg = "Constructor(s) ${suggestions.joinToString()} not found in closed variant '$typeName'. " +
                                      "Available constructors: ${declaredConstructors.joinToString()}"
                        deferredFailure = VariantInferenceResult.Failure(
                            errorMsg,
                            ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
                        )
                    }
                    continue
                }
            }

            fullCover.add(typeDecl to definition)
        }

        // No candidate fully covered the constructor set: surface the deferred
        // partial-cover failure if we saw one, else fall through (null = unresolved).
        if (fullCover.isEmpty()) return deferredFailure

        val chosen = if (fullCover.size == 1) {
            fullCover.first()
        } else {
            // The constructor NAMES no longer discriminate, so the payload field
            // names have to. Exactly one fit is an answer; anything else is not,
            // and inferring nothing is the honest outcome — the `HasConstructor`
            // constraint survives, and an annotation or the surrounding
            // unification decides it where the evidence actually is.
            val fitting = fullCover.filter { (_, definition) ->
                constructors.all { name ->
                    val ctor = definition.constructors.firstOrNull { it.name == name }
                    ctor == null || payloadFits(ctor.dataType, constructorPayloads[name])
                }
            }
            fitting.singleOrNull() ?: return null
        }

        run {
            val (typeDecl, definition) = chosen
            val typeName = typeDecl.name
            val typeParams = typeDecl.typeParams
            val freshArgs = typeParams.map { MezzeType.VarType(TypeVar.fresh()) }
            val typeParamSubst = typeParams.zip(freshArgs).toMap()

            val payloadConstraints = mutableListOf<Constraint.Equality>()
            for (constructorDef in definition.constructors) {
                val actualPayload = constructorPayloads[constructorDef.name]
                val declaredPayload = constructorDef.dataType?.let { convertTypeAnnotation(it, typeParamSubst) }

                if (actualPayload != null && declaredPayload != null) {
                    payloadConstraints.add(
                        Constraint.Equality(
                            left = actualPayload,
                            right = declaredPayload,
                            context = "Constructor '${constructorDef.name}' payload type",
                            loc = loc,
                        )
                    )
                }
            }

            val variantType = if (freshArgs.isNotEmpty()) {
                WellKnownTypeApp.of(typeName, freshArgs, typeHash = typeDecl.contentHash)
            } else {
                WellKnownTypeApp.of(typeName, emptyList(), typeHash = typeDecl.contentHash)
            }
            return VariantInferenceResult.Success(variantType, payloadConstraints)
        }
    }

    fun solveHasConstructor(
        constraint: Constraint.HasConstructor,
        currentSubst: Substitution = Substitution.empty,
        originalConstraint: Constraint.HasConstructor? = null
    ): ConstraintSolver.ConstraintResult {
        val variantType = constraint.variantType
        val constructorName = constraint.constructorName
        val expectedPayloadType = constraint.payloadType

        if (variantType is MezzeType.TypeApplication) {
            val expanded = expandTypeApplicationToVariant(variantType, registry)
            if (expanded != null) {
                return solveHasConstructor(
                    constraint.copy(variantType = expanded),
                    currentSubst, originalConstraint ?: constraint
                )
            } else {
                return ConstraintSolver.ConstraintResult.Failure(
                    "Cannot resolve type '${variantType.constructor}' to check for constructor '$constructorName'",
                    code = ErrorCode.T0213_UNKNOWN_TYPE,
                )
            }
        }

        return when (variantType) {
            is MezzeType.VarType -> solveConstructorOnVar(
                variantType, constructorName, expectedPayloadType,
                constraint.isPatternContext, currentSubst
            )
            is MezzeType.VariantType -> solveConstructorOnVariant(
                variantType, constructorName, expectedPayloadType,
                currentSubst, originalConstraint
            )
            else -> ConstraintSolver.ConstraintResult.Failure(
                "Cannot use constructor '$constructorName' on non-variant type: ${prettyPrintType(variantType)}. " +
                    "`Ctor { … }` matches a VARIANT constructor; a record destructures as `{ field, … }` " +
                    "and a newtype opens as `Name.(inner)`.",
                code = ErrorCode.T0201_TYPE_MISMATCH,
            )
        }
    }

    // `solveBoolConstructor` stood here to answer `True`/`False` against a Bool
    // SCRUTINEE, because Bool used to arrive as a primitive `BoolType` with no
    // constructor map to consult. Bool is a variant now, so `True` against it is
    // an ordinary constructor lookup and `solveConstructorOnVariant` answers it —
    // including the unknown-constructor and unexpected-payload rejections this
    // used to duplicate. Only the on-a-VARIABLE case below is still special: there
    // is no variant yet to look anything up in.

    private fun solveBoolConstructorOnVar(
        constructorName: String,
        expectedPayloadType: MezzeType?,
        typeVar: TypeVar
    ): ConstraintSolver.ConstraintResult {
        if (expectedPayloadType != null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' does not take a payload. " +
                "Use '$constructorName' instead of '$constructorName { ... }'.",
                code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
            )
        }
        val boolType = MezzeType.VariantType(
            constructors = mapOf(BuiltinTypes.TRUE to null, BuiltinTypes.FALSE to null),
            rowVar = null, identity = TypeIdentity.Builtin("Bool")
        )
        return ConstraintSolver.ConstraintResult.Success(
            Substitution.single(typeVar, boolType)
        )
    }

    private fun solveConsNilOnVar(
        constructorName: String,
        expectedPayloadType: MezzeType?,
        typeVar: TypeVar,
        context: String
    ): ConstraintSolver.ConstraintResult {
        val elemTypeVar = MezzeType.VarType(TypeVar.fresh())
        val listType = BuiltinTypes.listApp(elemTypeVar)
        var resultSubst = Substitution.single(typeVar, listType)

        if (constructorName == BuiltinTypes.CONS && expectedPayloadType != null) {
            val expectedConsPayload = BuiltinTypes.consPayload(elemTypeVar)
            val unifyResult = unify(expectedPayloadType, expectedConsPayload, registry)
            when (unifyResult) {
                is UnificationResult.Success -> resultSubst = resultSubst.compose(unifyResult.substitution)
                is UnificationResult.Failure -> return ConstraintSolver.ConstraintResult.Failure(
                    "Cons $context payload type mismatch: ${unifyResult.message}",
                    code = unifyResult.code,
                )
            }
        }
        return ConstraintSolver.ConstraintResult.Success(resultSubst)
    }

    private fun isBuiltinOptionOrResultDecl(decl: ParsedTypeDecl): Boolean {
        if (decl.name != BuiltinTypes.OPTION && decl.name != BuiltinTypes.RESULT) return false
        val def = decl.definition as? ParsedVariantDef ?: return false
        val ctors = def.constructors.map { it.name }.toSet()
        return ctors == setOf(BuiltinTypes.SOME, BuiltinTypes.NONE) ||
            ctors == setOf(BuiltinTypes.OK, BuiltinTypes.ERR)
    }

    private fun solveOptionResultOnVar(
        constructorName: String,
        expectedPayloadType: MezzeType?,
        typeVar: TypeVar,
        context: String,
    ): ConstraintSolver.ConstraintResult {
        val isOption = constructorName == BuiltinTypes.SOME || constructorName == BuiltinTypes.NONE
        val valueVar = MezzeType.VarType(TypeVar.fresh())
        val errorVar = MezzeType.VarType(TypeVar.fresh())
        val applied: MezzeType =
            if (isOption) WellKnownTypeApp.option(valueVar)
            else WellKnownTypeApp.result(valueVar, errorVar)
        var resultSubst = Substitution.single(typeVar, applied)

        val expectedPayload: MezzeType? = when (constructorName) {
            BuiltinTypes.SOME -> MezzeType.RecordType(mapOf(BuiltinTypes.VAL_FIELD to valueVar))
            BuiltinTypes.OK -> MezzeType.RecordType(mapOf(BuiltinTypes.VAL_FIELD to valueVar))
            BuiltinTypes.ERR -> MezzeType.RecordType(mapOf(BuiltinTypes.ERROR_FIELD to errorVar))
            else -> null
        }

        // Whether a constructor CARRIES a payload is part of what it is, and this
        // path has to say so itself: it answers before the declaration lookup that
        // used to enforce it. A payload on `None`, or none on `Some`/`Ok`/`Err`, is
        // the mistake `OpenVariantUnificationTest` pins.
        if (expectedPayload == null && expectedPayloadType != null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' does not take a payload. " +
                    "Use '$constructorName' instead of '$constructorName { ... }'.",
                code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
            )
        }
        if (expectedPayload != null && expectedPayloadType == null) {
            val field = if (constructorName == BuiltinTypes.ERR) BuiltinTypes.ERROR_FIELD else BuiltinTypes.VAL_FIELD
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' requires a payload. " +
                    "Use '$constructorName { $field = ... }' instead of bare '$constructorName'.",
                code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
                terminal = true,
            )
        }

        if (expectedPayload != null && expectedPayloadType != null) {
            when (val u = unify(expectedPayloadType, expectedPayload, registry)) {
                is UnificationResult.Success -> resultSubst = resultSubst.compose(u.substitution)
                is UnificationResult.Failure -> return ConstraintSolver.ConstraintResult.Failure(
                    "$constructorName $context payload type mismatch: ${u.message}",
                    code = u.code,
                )
            }
        }
        return ConstraintSolver.ConstraintResult.Success(resultSubst)
    }

    private fun solveConstructorOnVar(
        variantType: MezzeType.VarType,
        constructorName: String,
        expectedPayloadType: MezzeType?,
        isPatternContext: Boolean,
        currentSubst: Substitution
    ): ConstraintSolver.ConstraintResult {
        if (constructorName == BuiltinTypes.TRUE || constructorName == BuiltinTypes.FALSE) {
            return solveBoolConstructorOnVar(constructorName, expectedPayloadType, variantType.variable)
        }

        if (constructorName in BuiltinTypes.OPTION_RESULT_CONSTRUCTORS) {
            val declared = lookupConstructorDecl(constructorName, expectedPayloadType, isPatternContext) as? CtorLookup.Resolved
            if (declared != null && !isBuiltinOptionOrResultDecl(declared.typeDecl)) {
                return if (isPatternContext) {
                    resolveConstructorAgainstDecl(declared.typeDecl, constructorName, expectedPayloadType, variantType.variable)
                } else {
                    solveConstructorFromDecl(declared.typeDecl, constructorName, expectedPayloadType, variantType.variable)
                }
            }
            val ctx = if (isPatternContext) "pattern" else "constructor"
            return solveOptionResultOnVar(constructorName, expectedPayloadType, variantType.variable, ctx)
        }

        if (isPatternContext) {
            when (val found = lookupConstructorDecl(constructorName, expectedPayloadType, isPatternContext)) {
                is CtorLookup.Resolved ->
                    return resolveConstructorAgainstDecl(
                        found.typeDecl, constructorName, expectedPayloadType, variantType.variable,
                        openEvidence = !adoptableHere(found.typeDecl),
                    )
                is CtorLookup.NoneFit ->
                    return resolveConstructorAgainstDecl(
                        found.nearest, constructorName, expectedPayloadType, variantType.variable,
                        openEvidence = !adoptableHere(found.nearest),
                    )
                is CtorLookup.Ambiguous -> return ambiguousConstructor(constructorName, found)
                CtorLookup.Undeclared -> {}
            }
        }

        if (constructorName == BuiltinTypes.CONS || constructorName == BuiltinTypes.NIL) {
            if (!isPatternContext) {
                // A DECLARED `Cons`/`Nil` wins over the builtin list when one is in
                // scope; when the name is ambiguous or undeclared the builtin is the
                // answer, not a deferral, so this branch never asks to wait.
                val declaringTypeExpr = lookupConstructorDecl(constructorName, expectedPayloadType, isPatternContext) as? CtorLookup.Resolved
                if (declaringTypeExpr != null) {
                    return resolveConstructorAgainstDecl(declaringTypeExpr.typeDecl, constructorName, expectedPayloadType, variantType.variable)
                }
            }
            val context = if (isPatternContext) "pattern" else "constructor"
            return solveConsNilOnVar(constructorName, expectedPayloadType, variantType.variable, context)
        }

        if (!isPatternContext) {
            when (val found = lookupConstructorDecl(constructorName, expectedPayloadType, isPatternContext)) {
                is CtorLookup.Resolved ->
                    return solveConstructorFromDecl(found.typeDecl, constructorName, expectedPayloadType, variantType.variable)
                is CtorLookup.NoneFit ->
                    return solveConstructorFromDecl(found.nearest, constructorName, expectedPayloadType, variantType.variable)
                is CtorLookup.Ambiguous -> return ambiguousConstructor(constructorName, found)
                CtorLookup.Undeclared -> {}
            }
        }

        if (isPatternContext) {
            // An undeclared constructor on a scrutinee that is still an unsolved var
            // gets an OPEN variant invented for it. That is row polymorphism, not a
            // hole: `OpenVariantUnificationTest` and the inferred-variant rules
            // depend on it, and the scrutinee's real type constrains it later.
            // Constructor patterns on a KNOWN scrutinee are checked against that
            // type — see the `else` arm of `solveHasConstructor` and the newtype-form
            // check in `PatternConstraints.generateConstructor`.
            val newRowVar = RowVar.fresh()
            val newVariant = MezzeType.VariantType(
                constructors = mapOf(constructorName to expectedPayloadType),
                rowVar = newRowVar
            )
            patternBasedRowVars.add(newRowVar)
            return ConstraintSolver.ConstraintResult.Success(
                Substitution.single(variantType.variable, newVariant)
            )
        } else {
            val newVariant = MezzeType.VariantType(
                constructors = mapOf(constructorName to expectedPayloadType),
                rowVar = null
            )
            return ConstraintSolver.ConstraintResult.Success(
                Substitution.single(variantType.variable, newVariant)
            )
        }
    }

    private fun solveConstructorFromDecl(
        typeDecl: ParsedTypeDecl,
        constructorName: String,
        expectedPayloadType: MezzeType?,
        typeVar: TypeVar
    ): ConstraintSolver.ConstraintResult {
        val variantDef = typeDecl.definition as ParsedVariantDef
        val constructorDef = variantDef.constructors.find { it.name == constructorName }
            ?: return resolveConstructorAgainstDecl(typeDecl, constructorName, expectedPayloadType, typeVar)

        val declaredPayload = constructorDef.dataType

        if (declaredPayload != null && expectedPayloadType == null) {
            val fieldNames = when (declaredPayload) {
                is ParsedRecordType -> declaredPayload.entries.map { it.name }
                else -> listOf("...")
            }
            val fieldList = fieldNames.joinToString(", ")
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' from type '${typeDecl.name}' requires a payload. " +
                "Use '$constructorName { $fieldList }' instead of bare '$constructorName'.",
                code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
                terminal = true
            )
        }

        if (declaredPayload == null && expectedPayloadType != null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' from type '${typeDecl.name}' does not take a payload. " +
                "Use '$constructorName' without '{ ... }'.",
                code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
                terminal = true
            )
        }

        if (declaredPayload != null && expectedPayloadType != null) {
            val typeParamMapping = typeDecl.typeParams.associate { param ->
                param to MezzeType.VarType(TypeVar.fresh())
            }
            val declaredPayloadType = convertTypeAnnotation(declaredPayload, typeParamMapping)

            if (declaredPayloadType is MezzeType.RecordType && expectedPayloadType is MezzeType.RecordType) {
                val missingFields = declaredPayloadType.fields.keys - expectedPayloadType.fields.keys
                if (missingFields.isNotEmpty()) {
                    return ConstraintSolver.ConstraintResult.Failure(
                        "Constructor '$constructorName' payload is missing required fields: ${missingFields.joinToString(", ")}",
                        code = ErrorCode.T0202_RECORD_MISSING_FIELDS,
                        terminal = true
                    )
                }
            }
        }

        return resolveConstructorAgainstDecl(typeDecl, constructorName, expectedPayloadType, typeVar)
    }

    private fun findTypeVarForVariant(
        variantType: MezzeType.VariantType,
        currentSubst: Substitution
    ): TypeVar? {
        var directTypeVar: TypeVar? = null
        var chainedTypeVar: TypeVar? = null
        for ((typeVar, mappedType) in currentSubst.mappings) {
            if (mappedType == variantType) {
                directTypeVar = typeVar
                break
            }
            val resolvedMappedType = currentSubst.apply(mappedType)
            if (resolvedMappedType == variantType && chainedTypeVar == null) {
                chainedTypeVar = typeVar
            }
        }
        return directTypeVar ?: chainedTypeVar
    }

    private fun solveConstructorOnVariant(
        variantType: MezzeType.VariantType,
        constructorName: String,
        expectedPayloadType: MezzeType?,
        currentSubst: Substitution,
        originalConstraint: Constraint.HasConstructor?
    ): ConstraintSolver.ConstraintResult {
        val actualPayloadType = variantType.constructors[constructorName]

        if (!variantType.constructors.containsKey(constructorName)) {
            if (variantType.rowVar != null) {
                val extendedVariant = MezzeType.VariantType(
                    constructors = variantType.constructors + (constructorName to expectedPayloadType),
                    rowVar = variantType.rowVar, identity = variantType.identity
                )
                val targetTypeVar = findTypeVarForVariant(variantType, currentSubst)
                return if (targetTypeVar != null) {
                    ConstraintSolver.ConstraintResult.Success(Substitution.single(targetTypeVar, extendedVariant))
                } else {
                    ConstraintSolver.ConstraintResult.Success(Substitution.empty)
                }
            }

            // MATCHING never widens. Widening happens where a value flows OUT:
            // an `if`/`match` unions its ARMS' RESULTS, and an unannotated
            // PARAMETER takes its group from its arms through
            // solveConstructorOnVar, whose scrutinee is still a type variable.
            //
            // So an arm naming a tag a RESOLVED CLOSED group does not hold is an
            // extra arm:
            //
            //   let v = Red
            //   match v is
            //     Red -> 1
            //     Pink -> 2      # v is | Red |; extra arm, not a widening
            //
            // DEFER rather than fail, because the group may still widen. A
            // scrutinee can be pinned by its call site before the `if` that
            // produced it has merged its branches, and the arm is then checked
            // against the FIRST branch's group alone -- measured: `v` came out as
            // | NotFound, BadRequest | while the merge later produced all four
            // tags. Deferring lets the worklist reach its fixpoint and ask again;
            // a deferral that never resolves still ends as an error.
            //
            // This replaces an extend-and-anonymize escape hatch that admitted
            // the extra arm outright AND destroyed the identity coverage depends
            // on. With it, `describe`'s arms were extending the first branch's
            // group one tag at a time and the real merge never ran.
            val inScope = inScopeAliasNamesForSolverOrNull()
            val declName = variantType.identity.displayNameOrNull()
            val nameInScope = variantType.ascriptionWall ||
                (declName != null && (inScope == null || declName in inScope))
            if (!nameInScope && originalConstraint?.isPatternContext != true) {
                // CONSTRUCTION into a group nothing claims. This is a value
                // flowing OUT -- two branches of an `if`, two elements of a
                // list -- and alternatives reaching one place join (spec 5.9),
                // so the group grows to hold both. Anonymous, because the
                // union is nobody's declared group.
                //
                // This is the only direction that may widen. It is also what
                // makes the real merge reachable: `mergeVariantConstructors`
                // runs only on constraint SUCCESS, so a Failure or a Deferred
                // here means the union never gets a chance to form.
                val extendedVariant = MezzeType.VariantType(
                    constructors = variantType.constructors + (constructorName to expectedPayloadType),
                    rowVar = null, identity = TypeIdentity.Anonymous
                )
                val targetTypeVar = findTypeVarForVariant(variantType, currentSubst)
                return if (targetTypeVar != null) {
                    ConstraintSolver.ConstraintResult.Success(Substitution.single(targetTypeVar, extendedVariant))
                } else {
                    ConstraintSolver.ConstraintResult.Success(Substitution.empty)
                }
            }
            if (!nameInScope) {
                // PATTERN against a group nothing claims. MATCHING NEVER WIDENS
                // (spec 5.9): the arms READ a value whose group is already
                // fixed, so a tag the group does not hold is an extra arm.
                //
                // Extending here was the bug: it let `describe`'s arms grow the
                // first branch's group one tag at a time, which both admitted
                // the extra arm AND pre-empted the merge that should have
                // formed the union.
                return ConstraintSolver.ConstraintResult.Deferred(
                    "'$constructorName' is not in this group (${variantType.constructors.keys.sorted().joinToString(", ")}); " +
                        "waiting in case the group widens"
                )
            }
            val availableConstructors = variantType.constructors.keys.toList()
            val suggestion = StringDistance.suggestOrList(constructorName, availableConstructors, "constructors")
            return ConstraintSolver.ConstraintResult.Failure(
                "Variant type does not have constructor '$constructorName'. $suggestion",
                code = ErrorCode.V0704_UNKNOWN_CONSTRUCTOR,
            )
        }

        if (expectedPayloadType != null && actualPayloadType != null) {
            // The variant reaching us was resolved BEFORE the solver ran — its
            // tyvars are the ones its enclosing scope minted (a scheme instance
            // fresh-instantiated at its call site, or the impl's own forall 'a
            // for an inline transparent alias like `type Wrap 'a = |Wrap{v:'a}|`
            // used as an impl target). Do not re-mint them here: fresh vars at
            // pattern-match time would sever the payload from the tyvars every
            // downstream constraint refers to (breaks impl-body residual harvest,
            // e.g. `l < rv` residual `Ord 'a` needs to land on impl's own 'a).
            val result = unify(actualPayloadType, expectedPayloadType, registry)
            return when (result) {
                is UnificationResult.Success -> ConstraintSolver.ConstraintResult.Success(result.substitution)
                is UnificationResult.Failure -> ConstraintSolver.ConstraintResult.Failure(
                    "Constructor '$constructorName' payload type mismatch: ${result.message}",
                    code = result.code,
                )
            }
        } else if (expectedPayloadType == null && actualPayloadType != null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' has a payload that must be destructured. " +
                "Use '$constructorName { ... }' to match the payload.",
                code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
            )
        } else if (expectedPayloadType != null && actualPayloadType == null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' does not have a payload. " +
                "Remove the pattern '{ ... }' after '$constructorName' since it's a unit variant.",
                code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
            )
        } else {
            return ConstraintSolver.ConstraintResult.Success(Substitution.empty)
        }
    }

    fun closePatternBasedVariants(substitution: Substitution): Substitution {
        if (patternBasedRowVars.isEmpty()) return substitution

        val rowVarsToKeepOpen = mustBeOpenRowVars.toSet()
        val rowVarsToClose = patternBasedRowVars - rowVarsToKeepOpen

        if (rowVarsToClose.isEmpty()) return substitution

        val updatedMappings = substitution.mappings.mapValues { (_, type) ->
            closeRowVarsInType(type, rowVarsToClose)
        }

        return Substitution(updatedMappings, substitution.rowVarMappings)
    }

    private fun closeRowVarsInType(type: MezzeType, rowVarsToClose: Set<RowVar>): MezzeType {
        return when (type) {
            is MezzeType.VariantType -> {
                val shouldClose = type.rowVar != null && type.rowVar in rowVarsToClose
                // Pinning an inferred anonymous open variant to closed shape
                // makes it act as a wall for downstream match/ascription
                // constraints — set ascriptionWall=true. Do NOT invent a synthetic
                // typeName: it's still anonymous, printed by its arm set.
                val pinningInferred = shouldClose && type.identity.displayNameOrNull() == null
                MezzeType.VariantType(
                    constructors = type.constructors.mapValues { (_, payloadType) ->
                        payloadType?.let { closeRowVarsInType(it, rowVarsToClose) }
                    },
                    rowVar = if (shouldClose) null else type.rowVar,
                    identity = type.identity,   // preserve nominal identity on row-close rebuild
                    ascriptionWall = type.ascriptionWall || pinningInferred
                )
            }
            is MezzeType.RecordType -> {
                MezzeType.RecordType(
                    fields = type.fields.mapValues { (_, fieldType) ->
                        closeRowVarsInType(fieldType, rowVarsToClose)
                    },
                    rowVar = type.rowVar
                )
            }
            is MezzeType.FunctionType -> {
                MezzeType.FunctionType(
                    paramType = closeRowVarsInType(type.paramType, rowVarsToClose),
                    returnType = closeRowVarsInType(type.returnType, rowVarsToClose),
                    effects = type.effects,
                    abilityConstraints = type.abilityConstraints
                )
            }
            is MezzeType.TypeApplication -> {
                WellKnownTypeApp.of(
                    constructor = type.constructor,
                    args = type.args.map { closeRowVarsInType(it, rowVarsToClose) },
                    typeHash = (type.identity as? TypeIdentity.Declared)?.hash
                )
            }
            is MezzeType.NewtypeType -> type.copy(
                wrappedType = closeRowVarsInType(type.wrappedType, rowVarsToClose)
            )
            is MezzeType.VarType,
            is MezzeType.IntType,
            is MezzeType.FloatType,
            is MezzeType.StringType,
            is MezzeType.FracType,
            is MezzeType.BytesType,
            is MezzeType.CharType,
            is MezzeType.EffectRow -> type
        }
    }

    /**
     * Which declaration a constructor NAME refers to.
     *
     * The name alone does not decide it. `std::effects::http` declares
     * `HttpError.Timeout { url, ms }` and `std::effects::async` declares
     * `CancelReason.Timeout { deadline_ms }`, so every module that makes a
     * retrying HTTP call has two declarations under one name. The PAYLOAD decides
     * — the same way [findVariantWithConstructors] already decides the
     * multi-constructor case from the constructor set (#263). Taking the first
     * entry of the index instead made the answer a function of map order, and
     * `Timeout { url = "x", ms = 100 }` was solved against `CancelReason`.
     */
    private sealed class CtorLookup {
        /** Exactly one declaration in scope declares this name with a fitting payload. */
        data class Resolved(val typeDecl: ParsedTypeDecl) : CtorLookup()

        /** Nothing in scope declares it; the caller builds a structural variant. */
        object Undeclared : CtorLookup()

        /**
         * Something declares it, nothing FITS. Resolution has already failed; the
         * declaration carried here only decides which one the error names, so the
         * existing per-declaration diagnostics stay exact ("missing required
         * fields: ms" rather than a generic "no such constructor").
         */
        data class NoneFit(val nearest: ParsedTypeDecl) : CtorLookup()

        /**
         * Several fit. [decidable] is false while the payload still holds unsolved
         * type vars — more information is coming, so the caller waits for it; true
         * when a CONCRETE payload still does not single one out, which is a real
         * ambiguity only the program can resolve.
         */
        data class Ambiguous(val typeNames: List<String>, val decidable: Boolean) : CtorLookup()
    }

    /**
     * May a pattern arm bind a still-unsolved scrutinee to [decl]'s WHOLE group?
     *
     * Only if the group is named here. Adoption (spec 1.1) is a bare tag taking
     * the in-scope named group that claims it, and a group reachable only
     * transitively claims nothing in this module.
     *
     * [lookupConstructorDecl] deliberately does not scope a pattern's candidates,
     * on the grounds that a pattern already HAS the scrutinee's group and is only
     * selecting within it -- true of `match lookup { … } is Some { val = NoneFound }`,
     * where `OptErr` arrived through a signature. It is not true when the
     * scrutinee is an unsolved var: an unannotated parameter has no group yet and
     * its arms are the only evidence (spec 5.9), so the arm is DECIDING the group,
     * which is the question construction asks and takes the same answer.
     *
     * Without this, `{ v } -> match v is NotFound -> … | Cancelled -> …` had its
     * first arm pin `v` to the entire imported `HttpError`, and every arm from the
     * other group was then an extra arm -- while the same program checked WITH its
     * call site passed, because the call pinned `v` to the union first. One
     * program, two answers, decided by solve order.
     */
    private fun adoptableHere(decl: ParsedTypeDecl): Boolean =
        namedHereTypeNamesOrNull()?.contains(decl.name) != false

    private fun lookupConstructorDecl(
        constructorName: String,
        expectedPayloadType: MezzeType?,
        isPatternContext: Boolean,
    ): CtorLookup {
        // CONSTRUCTING a bare tag asks which group claims it, and only a group
        // NAMED here can. `constructorIndex` is global — every group loaded
        // anywhere — so without this filter `Timeout` resolved against both
        // `DbErr` and `HtErr` in a module that imported neither name, and could
        // not be written at all.
        //
        // A PATTERN is the opposite case and must not be scoped: it already has
        // the scrutinee's group. `match lookup { … } is Some { val = NoneFound }`
        // is selecting within `Option OptErr` that arrived through `lookup`'s
        // signature — `OptErr` is not named here and does not need to be.
        // Scoping both paths together refused that.
        //
        // An empty result is Undeclared, not a global fallback: an unclaimed tag
        // is its own one-element group (spec 1.2).
        val allCandidates = constructorIndex[constructorName].orEmpty()
        val namedHere = namedHereTypeNamesOrNull()
        val candidates = if (isPatternContext || namedHere == null) {
            allCandidates
        } else {
            allCandidates.filter { it.first.name in namedHere }
        }
        if (candidates.isEmpty()) return CtorLookup.Undeclared
        if (candidates.size == 1) return CtorLookup.Resolved(candidates.first().first)

        val fitting = candidates.filter { (_, definition) ->
            payloadFits(
                definition.constructors.first { it.name == constructorName }.dataType,
                expectedPayloadType,
            )
        }
        fitting.singleOrNull()?.let { return CtorLookup.Resolved(it.first) }

        if (fitting.isEmpty()) {
            // Name the candidate closest to what was written, tie-broken by type
            // name so the message never depends on index order.
            val nearest = candidates.minWithOrNull(
                compareBy({ payloadDistance(it.second, constructorName, expectedPayloadType) }, { it.first.name })
            )!!.first
            return CtorLookup.NoneFit(nearest)
        }

        return CtorLookup.Ambiguous(
            typeNames = fitting.map { it.first.name }.sorted(),
            decidable = expectedPayloadType?.holdsTypeVar() != true,
        )
    }

    /**
     * Could a construction or pattern carrying [expected] be THIS declared payload?
     *
     * Field NAMES are what discriminate here, and only one direction of the subset
     * holds in general: a pattern names a subset of the fields it matches, while an
     * open declaration requires a superset. Anything a record's field names cannot
     * discriminate (a bare constructor, a non-record payload, a payload not yet
     * solved to a record) is left as a fit, so the decision falls to
     * [CtorLookup.Ambiguous] rather than being made here on no evidence.
     */
    private fun payloadFits(declared: ParsedTypeAnnotation?, expected: MezzeType?): Boolean = when {
        declared == null -> expected == null
        expected == null -> false
        declared !is ParsedRecordType -> true
        expected !is MezzeType.RecordType -> true
        declared.isOpen -> declared.entries.all { it.name in expected.fields }
        else -> expected.fields.keys.all { name -> declared.entries.any { it.name == name } }
    }

    /** Field-name distance. Used only to choose which declaration an ERROR names. */
    private fun payloadDistance(
        definition: ParsedVariantDef,
        constructorName: String,
        expected: MezzeType?,
    ): Int {
        val declared = definition.constructors.first { it.name == constructorName }.dataType
        val declaredFields = (declared as? ParsedRecordType)?.entries?.map { it.name }?.toSet() ?: emptySet()
        val expectedFields = (expected as? MezzeType.RecordType)?.fields?.keys ?: emptySet()
        return (declaredFields - expectedFields).size + (expectedFields - declaredFields).size
    }

    /**
     * Two declarations fit and nothing here can choose between them. Which of the
     * two answers this is depends on whether waiting could still help.
     */
    private fun ambiguousConstructor(
        constructorName: String,
        found: CtorLookup.Ambiguous,
    ): ConstraintSolver.ConstraintResult {
        val names = found.typeNames.joinToString(" and ")
        return if (found.decidable) {
            ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' is declared by $names, and this payload fits both. " +
                    "Annotate the value with the type you mean.",
                code = ErrorCode.T0216_AMBIGUOUS_DISPATCH,
                terminal = true,
            )
        } else {
            ConstraintSolver.ConstraintResult.Deferred(
                "constructor '$constructorName' is declared by $names; waiting for the payload to be pinned"
            )
        }
    }

    private fun resolveConstructorAgainstDecl(
        typeDecl: ParsedTypeDecl,
        constructorName: String,
        expectedPayloadType: MezzeType?,
        bindTo: TypeVar?,
        /**
         * Take the decl's arms as EVIDENCE rather than as a commitment.
         *
         * Set when the group is not named here (see [adoptableHere]). The arms
         * and their payload shapes are still what the declaration says -- that
         * is how `BadRequest { msg }` gets `msg: Str` and how a nested `val`
         * learns its group -- but the result is OPEN and ANONYMOUS, so arms
         * belonging to another group can extend it and the two groups can join.
         *
         * Adopting the group CLOSED was what made one program check two ways:
         * `{ v } -> match v is NotFound -> … | Cancelled -> …` had its first arm
         * commit `v` to the whole imported `HttpError`, leaving every arm of the
         * other group extra -- while the same code checked alongside its call
         * site passed, because the call pinned `v` to the union first.
         *
         * The row var is registered pattern-based, so `closePatternBasedVariants`
         * closes it once every arm has been seen.
         */
        openEvidence: Boolean = false,
    ): ConstraintSolver.ConstraintResult {
        val variantDef = typeDecl.definition as ParsedVariantDef

        val typeParamMapping = typeDecl.typeParams.associate { param ->
            param to MezzeType.VarType(TypeVar.fresh())
        }

        val constructors = variantDef.constructors.associate { ctor ->
            val payloadType = ctor.dataType?.let { convertTypeAnnotation(it, typeParamMapping) }
            ctor.name to payloadType
        }

        val evidenceRowVar = if (openEvidence) RowVar.fresh().also { patternBasedRowVars.add(it) } else null
        val declaredVariant = MezzeType.VariantType(
            constructors = constructors,
            // A `...` written in the DECLARATION is user-specified, exactly as it
            // is for a record (`{ a: Int, ... }` already mints `userOpen`). Minting
            // a plain row here let pattern-based closing reach it: the arms' own
            // open variant unified with this one, the declaration's tail came back
            // as the pattern's row, and `closePatternBasedVariants` closed it.
            //
            // A closed `LogLevel` is a different type from the declared one. It
            // made the required `_` arm look unreachable, while removing that arm
            // produced "wildcard required for open variant" from the open instance
            // of the same type -- the match could not be written either way.
            //
            // evidenceRowVar still wins and still closes: that one is inferred
            // from the arms (see [resolveConstructorAgainstDecl]'s openEvidence).
            rowVar = evidenceRowVar ?: if (variantDef.isOpen) RowVar.userOpen() else null,
            typeArgs = typeParamMapping.values.toList(),
            // A declared variant always has a content hash (pure fn of the decl).
            // S3.1: via THE canonical factory.
            identity = if (openEvidence) TypeIdentity.Anonymous else TypeIdentity.declared(
                typeDecl.name,
                typeDecl.identity
            )
        )

        var resultSubst = if (bindTo != null) Substitution.single(bindTo, declaredVariant) else Substitution.empty
        val declaredPayload = constructors[constructorName]

        if (expectedPayloadType != null && declaredPayload != null) {
            val unifyResult = unify(expectedPayloadType, declaredPayload, registry)
            when (unifyResult) {
                is UnificationResult.Success -> resultSubst = resultSubst.compose(unifyResult.substitution)
                is UnificationResult.Failure -> return ConstraintSolver.ConstraintResult.Failure(
                    "Constructor '$constructorName' payload type mismatch: ${unifyResult.message}",
                    code = unifyResult.code,
                )
            }
        } else if (expectedPayloadType == null && declaredPayload != null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' has a payload that must be destructured. " +
                "Use '$constructorName { ... }' to match the payload.",
                code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
            )
        } else if (expectedPayloadType != null && declaredPayload == null) {
            return ConstraintSolver.ConstraintResult.Failure(
                "Constructor '$constructorName' has no payload, but pattern tries to destructure it. " +
                "Use '$constructorName' without '{ ... }'.",
                code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
            )
        }

        return ConstraintSolver.ConstraintResult.Success(resultSubst)
    }

    private fun convertTypeAnnotation(
        annotation: ParsedTypeAnnotation,
        typeParamSubst: Map<String, MezzeType>
    ): MezzeType {
        val config = TypeAnnotationConverter.ConversionConfig(
            // Resolve declared-type hashes from the registry so converted
            // TypeApplications carry real nominal identity (Declared), never Named.
            resolveTypeHash = { name -> registry.lookupType(name)?.let { d -> d.identity } },
            validateEffects = { ContextBuilder.validateHermeticEffects(it.allEffectNames) },
            honorOpenRowVars = true,
            typeParamSubst = typeParamSubst,
            )
        return TypeAnnotationConverter.convertWith(annotation, config)
    }

    private fun instantiateWithFreshVars(type: MezzeType): MezzeType {
        val typeVars = collectTypeVars(type)
        val mapping = typeVars.associateWith { MezzeType.VarType(TypeVar.fresh()) as MezzeType }
        return Substitution(mapping).apply(type)
    }

    private fun collectTypeVars(type: MezzeType): Set<TypeVar> {
        val result = mutableSetOf<TypeVar>()
        collectTypeVariables(type, result)
        return result
    }

}
