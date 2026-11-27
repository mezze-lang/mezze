package com.mezze.language.typechecker.constraints

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.constraints.Constraint
import com.mezze.language.typechecker.printing.SolveFault
import com.mezze.language.typechecker.printing.classifyFault
import com.mezze.language.typechecker.solving.ConstraintSolver

/** A constraint the solver could not meet, as its diagnostic: classified as every fault of solving is. */
internal fun classifyConstraintError(
    error: ConstraintSolver.ConstraintError
): TypeChecker.TypeCheckError {
    val constraint = error.constraint
    val eq = constraint as? Constraint.Equality
    return classifyFault(SolveFault(
        message = error.message,
        loc = constraint.loc,
        code = error.code,
        hints = error.hints,
        fixHints = error.fixHints,
        left = eq?.left,
        right = eq?.right,
        errorContext = eq?.errorContext,
        fieldName = (constraint as? Constraint.HasField)?.fieldName,
        fallbackCode = when (constraint) {
            is Constraint.AbilityRequired -> ErrorCode.V0408_NO_IMPLEMENTATION
            is Constraint.RecordPatternExhaustive -> ErrorCode.V0602_NON_EXHAUSTIVE_RECORD_PATTERN
            is Constraint.Subsumes -> ErrorCode.T0201_TYPE_MISMATCH
            // #160: inherent method dispatch couldn't resolve (no matching candidate for
            // the solved receiver type, or the receiver never became concrete).
            is Constraint.InherentMethodResolve -> ErrorCode.T0206_METHOD_NOT_FOUND
            else -> ErrorCode.UNCATEGORIZED
        },
    ))
}
