package com.mezze.language.typechecker.constraints

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.constraints.ConstraintResult
import com.mezze.language.typechecker.types.ErrorContext

object ConstraintDumper {

    private val enabled: Boolean
        get() = System.getProperty("mezze.dump.constraints", "false") == "true"

    /** With `MEZZE_DUMP_IDS` set, types are printed with each variable's id and each row's name: two `'a` are then told apart. */
    private val ids: Boolean = System.getenv("MEZZE_DUMP_IDS") != null

    private fun show(t: com.mezze.language.ast.MezzeType): String =
        if (ids) com.mezze.language.typechecker.core.TypeText.of(t) else prettyPrintType(t)

    /** True when dumping is on, for callers that would otherwise do work for it. */
    val isEnabled: Boolean get() = enabled

    fun dumpGeneratedConstraints(
        constraintResults: Map<String, ConstraintResult>,
    ) {
        if (!enabled) return

        println("=== GENERATED CONSTRAINTS ===")
        for ((binding, result) in constraintResults) {
            println("  binding: $binding")
            println("    type: ${show(result.type)}")
            for (constraint in result.constraints) {
                println("    ${formatConstraint(constraint)}")
            }
            // Ability obligations are constraints too, and they were missing
            // here — so a dump could not answer "what did this binding demand?",
            // which is most of what one asks a dump.
            for (constraint in result.abilityConstraints) {
                println("    ${formatConstraint(constraint)}")
            }
            for (constraint in result.associatedTypeConstraints) {
                println("    ${formatConstraint(constraint)}")
            }
        }
        println("=== END GENERATED CONSTRAINTS ===")
    }

    /**
     * What ONE binding's own solve concluded, before anything is propagated.
     *
     * The global substitution ([dumpSolverResult]) is the merge of every
     * binding's answers, and a question like "did THIS binding's solve link the
     * annotation's variable to the body's?" cannot be read out of it. Answering
     * that meant hand-editing `ConstraintGenerator` to add a println, twice in
     * one session; this is that println, kept.
     */
    fun dumpPerBindingSolve(binding: String, substitution: Substitution) {
        if (!enabled) return
        println("=== PER-BINDING SOLVE: $binding (${substitution.mappings.size} mappings) ===")
        for ((typeVar, type) in substitution.mappings) {
            println("  ${typeVar.name}#${typeVar.id} → ${show(type)}")
        }
        if (ids) for ((row, ext) in substitution.recordRowMappings) println("  ${row.name} → ${show(ext)}")
    }

    fun dumpSolverInput(constraints: List<Constraint>) {
        if (!enabled) return

        println("=== SOLVER INPUT (${constraints.size} constraints) ===")
        for ((i, constraint) in constraints.withIndex()) {
            println("  [$i] ${formatConstraint(constraint)}")
        }
        println("=== END SOLVER INPUT ===")
    }

    fun dumpSolverResult(substitution: Substitution) {
        if (!enabled) return

        println("=== SOLVER RESULT (${substitution.mappings.size} mappings) ===")
        for ((typeVar, type) in substitution.mappings) {
            println("  $typeVar → ${show(type)}")
        }
        println("=== END SOLVER RESULT ===")
    }

    private fun formatLoc(constraint: Constraint): String =
        constraint.loc?.let { "${it.file}:${it.startLine}" } ?: "?"

    private fun formatConstraint(constraint: Constraint): String = when (constraint) {
        is Constraint.Equality -> {
            val ctx = formatErrorContext(constraint.errorContext)
            "Equality(${formatLoc(constraint)}): ${show(constraint.left)} ~ ${show(constraint.right)}$ctx"
        }
        is Constraint.HasField ->
            "HasField(${formatLoc(constraint)}): ${show(constraint.recordType)}.${constraint.fieldName} : ${show(constraint.fieldType)}"
        is Constraint.HasConstructor ->
            "HasConstructor(${formatLoc(constraint)}): ${constraint.constructorName} of ${show(constraint.variantType)}"
        is Constraint.Subsumes ->
            "Subsumes(${formatLoc(constraint)}): ${show(constraint.specific)} <: ${show(constraint.general)}"
        is Constraint.AbilityRequired ->
            "AbilityRequired(${formatLoc(constraint)}): ${constraint.typeVar} : ${constraint.abilityName}"
        is Constraint.AssociatedTypeResolution ->
            "AssociatedType(${formatLoc(constraint)}): ${constraint.abilityName} for ${constraint.primaryTypeVar} -> ${constraint.associatedTypeVars}"
        is Constraint.MustBeOpen ->
            "MustBeOpen(${formatLoc(constraint)}): ${show(constraint.type)}"
        is Constraint.RecordPatternExhaustive ->
            "RecordPatternExhaustive(${formatLoc(constraint)}): ${show(constraint.recordType)}"
        is Constraint.InherentMethodResolve ->
            "InherentMethodResolve(${formatLoc(constraint)}): ${show(constraint.receiverType)}.${constraint.methodName} -> ${show(constraint.resultType)} [${constraint.candidates.joinToString(", ") { it.targetTypeName }}]"
        is Constraint.DefaultAssociatedType ->
            "DefaultAssociatedType(${formatLoc(constraint)}): ${show(constraint.bindingType)} ?~ ${show(constraint.shape)}"
    }

    private fun formatErrorContext(ctx: ErrorContext?): String = when (ctx) {
        null -> ""
        is ErrorContext.Simple -> " [${ctx.message}]"
        is ErrorContext.FunctionArgument -> " [arg '${ctx.argumentName}' in ${ctx.functionName}]"
        is ErrorContext.TypeAnnotation -> " [annotation for '${ctx.bindingName}']"
        is ErrorContext.FieldAccess -> " [field '${ctx.fieldName}']"
        is ErrorContext.PatternMatch -> " [pattern: ${ctx.patternDescription}]"
        is ErrorContext.BinaryOperation -> " [${ctx.operator} ${if (ctx.isLeftOperand) "lhs" else "rhs"}]"
        is ErrorContext.SeqElement -> " [seq element ${ctx.elementIndex}]"
        is ErrorContext.ReturnType -> " [return of ${ctx.functionName}]"
        is ErrorContext.StringInterpolation -> " [interpolation ${ctx.expressionIndex}]"
    }
}
