package com.mezze.language.typechecker.types

/** Where two types were made equal, as far as the wording of a mismatch there needs to know. */
sealed class ErrorContext {
    data class Simple(val message: String) : ErrorContext()

    data class FunctionArgument(
        val functionName: String?,
        val argumentName: String?,
        val parameterIndex: Int = 0     // 0-indexed position
    ) : ErrorContext()

    data class TypeAnnotation(
        val bindingName: String,
        val isReturnType: Boolean = false
    ) : ErrorContext()

    data class FieldAccess(
        val fieldName: String,
        val recordExpression: String? = null
    ) : ErrorContext()

    data class PatternMatch(
        val patternDescription: String,
        val constructorName: String? = null
    ) : ErrorContext()

    data class BinaryOperation(
        val operator: String,
        val isLeftOperand: Boolean
    ) : ErrorContext()

    data class SeqElement(val elementIndex: Int) : ErrorContext()

    data class ReturnType(val functionName: String?) : ErrorContext()

    data class StringInterpolation(val expressionIndex: Int) : ErrorContext()

    /**
     * A branch of an `if` or an arm of a `match` against the others: [which] is how the branch is named (`this arm`,
     * the `else` branch), [others] what it is set against (`the arms before it`, the `then` branch, or what the place
     * the `if` or `match` is written in asks).
     */
    data class Branch(val which: String, val others: String, val hint: String) : ErrorContext()

    /** A field written over in a spread (`{ ...r, name = v }`): a spread updates, so [field] keeps its type. */
    data class SpreadField(val field: String) : ErrorContext()

    /** The record written after constructor [constructor], against the payload the constructor's declaration gives it. */
    data class Payload(val constructor: String) : ErrorContext()

    /** What an impl's operation [op] returns, against what ability [ability] declares it returns. */
    data class ImplOperationResult(val op: String, val ability: String) : ErrorContext()
}
