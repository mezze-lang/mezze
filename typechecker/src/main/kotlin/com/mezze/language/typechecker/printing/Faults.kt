package com.mezze.language.typechecker.printing

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.ErrorType
import com.mezze.language.typechecker.TypeCheckError

/**
 * Faults that both inference cores find by looking at the program rather than
 * by solving for types: each worded here, once, so the two cannot come to say
 * different things about the same mistake.
 */
internal object Faults {
    fun extraCallFields(call: ParsedFunctionCall, extra: Collection<String>, expected: Collection<String>): TypeCheckError {
        val functionName = (call.function as? ParsedIdentifier)?.localName ?: "function"
        return TypeCheckError(
            message = "Extra field(s) '${extra.joinToString(", ")}' in call to '$functionName'. " +
                "Function expects fields: ${expected.sorted().joinToString(", ")}",
            loc = call.loc,
            errorType = ErrorType.TYPE_MISMATCH,
            code = ErrorCode.T0203_RECORD_EXTRA_FIELDS,
        )
    }

    /** An impl gives an associated type as [expected], where its use has already made it [got]. */
    fun associatedType(name: String, expected: MezzeType, got: MezzeType): String =
        "Type mismatch for associated type '$name': expected ${prettyPrintType(expected)} but got ${prettyPrintType(got)}"

    fun duplicateField(entry: ParsedRecordEntry.Field): TypeCheckError = TypeCheckError(
        message = "Duplicate field '${entry.name}' in record literal. Each field may appear at most once.",
        loc = entry.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0304_DUPLICATE_RECORD_FIELD,
        fixHints = listOf(FixHint.RemoveRange(entry.loc, "Remove duplicate field `${entry.name}`")),
    )

    /** A field read off a record known not to have it; [fieldNames] are the ones it has, or — when [isOpen] — the ones it writes. */
    fun fieldNotFound(expr: ParsedMemberAccess, fieldNames: Set<String>, isOpen: Boolean): TypeCheckError {
        val suggestion = com.mezze.language.typechecker.util.StringDistance.findSimilar(expr.member, fieldNames.toList(), 3, maxResults = 1).firstOrNull()
        val didYouMean = if (suggestion != null) " Did you mean '$suggestion'?" else ""
        val len = expr.member.length
        val memberLoc = Loc(
            file = expr.loc.file,
            startLine = expr.loc.endLine,
            startCol = (expr.loc.endCol - len + 1).coerceAtLeast(1),
            endLine = expr.loc.endLine,
            endCol = expr.loc.endCol,
        )
        val renameHints: List<FixHint> =
            if (suggestion != null) listOf(
                FixHint.Rename(memberLoc, listOf(suggestion))
            ) else emptyList()
        val metadata = mapOf(
            "field" to expr.member,
            "availableFields" to fieldNames.toList()
        )
        return if (!isOpen) TypeCheckError(
            message = "Field '${expr.member}' not found in record.$didYouMean Available fields: ${fieldNames.joinToString()}",
            loc = expr.loc,
            errorType = ErrorType.MISSING_FIELD,
            metadata = metadata,
            code = ErrorCode.T0205_FIELD_NOT_FOUND,
            fixHints = renameHints,
        ) else TypeCheckError(
            message = "Field '${expr.member}' not found in open record.$didYouMean Explicitly declared fields: ${fieldNames.joinToString()}",
            loc = expr.loc,
            errorType = ErrorType.MISSING_FIELD,
            metadata = metadata,
            code = ErrorCode.T0303_OPEN_RECORD_FIELD_MISSING,
            fixHints = renameHints,
        )
    }

    fun duplicateParam(lambda: ParsedLambda, name: String): TypeCheckError = TypeCheckError(
        message = "Duplicate parameter '$name' in lambda. Each parameter must have a distinct name.",
        loc = lambda.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0305_DUPLICATE_LAMBDA_PARAM,
    )

    /** [first] is what the case's first alternative binds, [other] what a later one does. */
    fun orPatternBindings(match: ParsedMatch, first: Set<String>, other: Set<String>): TypeCheckError {
        val missingInOr = first - other
        val extraInOr = other - first
        val errorParts = mutableListOf<String>()
        if (missingInOr.isNotEmpty()) {
            errorParts.add("missing bindings: ${missingInOr.joinToString()}")
        }
        if (extraInOr.isNotEmpty()) {
            errorParts.add("extra bindings: ${extraInOr.joinToString()}")
        }
        return TypeCheckError(
            "Or-pattern alternatives must bind the same variables. ${errorParts.joinToString("; ")}",
            match.loc,
            code = ErrorCode.V0605_OR_PATTERN_BINDS_DIFFERENT_VARS,
            hints = listOf("all alternatives in an or-pattern must bind the same variables"),
        )
    }

    /** A record update that names a field its source does not have; [available] are the source's fields. */
    fun fieldAddedBySpread(entry: ParsedRecordEntry.Field, available: List<String>): TypeCheckError = TypeCheckError(
        message = "Cannot add new field '${entry.name}' to record type. " +
            "Only existing fields can be overridden. " +
            "Available fields: ${available.joinToString(", ")}",
        loc = entry.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0203_RECORD_EXTRA_FIELDS,
        fixHints = listOf(
            FixHint.RemoveRange(entry.loc, "Remove field `${entry.name}`")
        ),
    )

    fun spreadOfNonRecord(entry: ParsedRecordEntry.Spread, type: MezzeType): TypeCheckError = TypeCheckError(
        message = "Cannot spread non-record value of type ${prettyPrintType(type)}",
        loc = entry.expr.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.V0708_SPREAD_ONLY_RECORD_FORBIDDEN,
    )
}
