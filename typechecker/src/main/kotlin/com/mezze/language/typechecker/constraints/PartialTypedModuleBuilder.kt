package com.mezze.language.typechecker.constraints

import com.mezze.language.typechecker.tree.SolvedModule
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.typechecker.constraints.ConstraintResult
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.*
import com.mezze.language.typedast.*
import com.mezze.language.typechecker.tree.TypedAstBuilder

/**
 * Emit a best-effort partial TypedModule when global constraint solving
 * failed but per-binding solving had already resolved most decls.
 *
 * Decls whose own constraints solved cleanly (recorded in
 * `perBindingSubstitution` / `constraintResults`) get their real types.
 * Decls whose body failed end up with `VarType("unknown")` placeholders
 * inside the resulting TypedAST -- `TypedAstBuilder.build` handles this
 * gracefully and emits a TypedLetDecl regardless. The LSP uses the
 * partial module for hover/completion on unrelated surviving decls
 * (see #149).
 *
 * Wrapped in a single try/catch -- if the partial pass itself blows up
 * (e.g. an unrelated invariant the builder enforces), we just return
 * null and the caller falls back to the LSP's last-successful cache.
 */
internal fun buildPartialTypedModule(
    parsedModule: ParsedModule,
    substitution: Substitution,
    constraintResults: Map<String, ConstraintResult>,
    context: TypingContext,
    buildResult: ContextBuilder.BuildResult,
    importContext: ModuleImportContext?,
    registry: DeclarationRegistry,
): TypedModule? {
    return try {
        val resolvedResults = constraintResults.mapValues { (_, r) ->
            r.copy(type = substitution.apply(r.type))
        }
        val methodCallResolutions = constraintResults.values
            .fold(emptyMap<Pair<Loc, String>, com.mezze.language.typechecker.tree.MethodCallInfo>()) { acc, r ->
                acc + r.methodCallResolutions
            }
        val callReturnTypes = constraintResults.values
            .fold(emptyMap<Loc, MezzeType>()) { acc, r ->
                acc + r.callReturnTypes
            }
        val callFunctionTypes = constraintResults.values
            .fold(emptyMap<Loc, MezzeType>()) { acc, r ->
                acc + r.callFunctionTypes
            }
        val matchCaseBindings = constraintResults.values
            .fold(emptyMap<Loc, Map<String, MezzeType>>()) { acc, r ->
                acc + r.matchCaseBindings.mapValues { (_, bindings) ->
                    bindings.mapValues { (_, ty) -> substitution.apply(ty) }
                }
            }
        val matchScrutineeTypes = constraintResults.values
            .fold(emptyMap<Loc, MezzeType>()) { acc, r ->
                acc + r.matchScrutineeTypes.mapValues { (_, ty) -> substitution.apply(ty) }
            }
        val doBindingSolvedTypes = constraintResults.values
            .fold(emptyMap<Loc, MezzeType>()) { acc, r ->
                acc + r.doBindingSolvedTypes.mapValues { (_, ty) -> substitution.apply(ty) }
            }
        // Effect-model migration (S2): per-perform fully-discharged flags.
        val performFullyDischarged = constraintResults.values
            .fold(emptyMap<Loc, Boolean>()) { acc, r -> acc + r.performFullyDischarged }
        val performBodyFnRow = constraintResults.values
            .fold(emptyMap<Loc, Set<String>>()) { acc, r -> acc + r.performBodyFnRow }
        val tailCallLocations = constraintResults.values
            .flatMap { it.tailCalls }
            .filterNotNull()
            .toSet()
        val solved = SolvedModule(
            substitution = substitution,
            dispatchResolutions = emptyMap(),
            tailCallLocations = tailCallLocations,
            mustBeOpenRowVars = emptySet(),
            methodCallResolutions = methodCallResolutions,
            callReturnTypes = callReturnTypes,
            callFunctionTypes = callFunctionTypes,
            matchCaseBindings = matchCaseBindings,
            matchScrutineeTypes = matchScrutineeTypes,
            doBindingSolvedTypes = doBindingSolvedTypes,
            performFullyDischarged = performFullyDischarged,
            performBodyFnRow = performBodyFnRow,
        )
        val builder = TypedAstBuilder(
            solved = solved,
            constraintTypes = resolvedResults.mapValues { it.value.type },
            abilityImpls = context.getAllAbilityImpls(),
            registry = registry,
            performerToEffect = buildResult.performerToEffect,
            importContext = importContext,
            identifierContentHashes = context.getContentHashes(),
            implDeclarations = buildResult.implDeclarations,
        )
        builder.build(parsedModule)
    } catch (e: Exception) {
        DebugLogger.debug(DebugLogger.Category.TypeChecker) {
            "[partial-builder] ${e.javaClass.simpleName}: ${e.message}\n${e.stackTraceToString()}"
        }
        null
    }
}
