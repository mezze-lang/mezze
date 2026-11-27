package com.mezze.language.typechecker.validation

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.DiagnosticHints
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.context.DeclarationRegistry

/**
 * What an annotation says against the expression it annotates, read off the two
 * as written: a record literal's fields against a record annotation, a lambda's
 * parameter count against a function annotation.
 */
internal class AnnotationAsWritten(
    private val registry: DeclarationRegistry,
) {
    fun validateAnnotationAgainstExpression(
        binding: ParsedLetDecl,
        annotatedType: MezzeType,
        annotation: ParsedTypeAnnotation,
        expression: ParsedExpr,
        inferredType: MezzeType
    ) {
        if (expression is ParsedRecordLit) {
            val resolvedRecordInfo = resolveToRecordType(annotatedType)
            if (resolvedRecordInfo != null) {
                val (annotatedFields, isOpen) = resolvedRecordInfo
                val literalFields = mutableSetOf<String>()

                for (entry in expression.entries) {
                    when (entry) {
                        is ParsedRecordEntry.Field -> literalFields.add(entry.name)
                        is ParsedRecordEntry.Spread -> {
                            return
                        }
                    }
                }

                if (!isOpen) {
                    val extraFields = literalFields - annotatedFields
                    if (extraFields.isNotEmpty()) {
                        throw TypeCheckError(
                            "Type annotation mismatch: record has extra field(s) ${extraFields.sorted().joinToString(", ")} " +
                            "not present in closed record type annotation { ${annotatedFields.sorted().joinToString(", ") { "$it: ..." }} }",
                            expression.loc,
                            code = ErrorCode.T0203_RECORD_EXTRA_FIELDS,
                        )
                    }
                }

                val missingFields = annotatedFields - literalFields
                if (missingFields.isNotEmpty()) {
                    throw TypeCheckError(
                        "Type annotation mismatch: record is missing field(s) ${missingFields.sorted().joinToString(", ")} " +
                        "required by ${if (isOpen) "open" else "closed"} record type { ${annotatedFields.sorted().joinToString(", ") { "$it: ..." }}${if (isOpen) ", ..." else ""} }",
                        expression.loc,
                        code = ErrorCode.T0202_RECORD_MISSING_FIELDS,
                    )
                }
            }
        }

        if (annotatedType is MezzeType.FunctionType && expression is ParsedLambda) {
            val annotatedParamType = annotatedType.paramType

            val expectedParamCount = when (annotatedParamType) {
                is MezzeType.RecordType -> annotatedParamType.fields.size
                else -> 1
            }

            val actualParamCount = when (val params = expression.params) {
                is ParsedLambdaParams.Untyped -> params.names.size
                is ParsedLambdaParams.Typed -> params.fields.size
            }

            if (expectedParamCount != actualParamCount) {
                throw TypeCheckError(
                    "Type annotation mismatch: function expects $expectedParamCount parameter(s) " +
                    "but lambda has $actualParamCount parameter(s)",
                    expression.loc,
                    code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                    hints = listOf(DiagnosticHints.ANNOTATION_VS_BODY),
                )
            }
        }
    }

    private fun resolveToRecordType(type: MezzeType): Pair<Set<String>, Boolean>? {
        when (type) {
            is MezzeType.RecordType -> {
                return Pair(type.fields.keys, type.rowVar != null)
            }
            is MezzeType.TypeApplication -> {
                val typeDecl = registry.typeDeclarations[type.constructor] ?: return null
                val definition = typeDecl.definition
                if (definition is ParsedRecordDef) {
                    val fieldNames = definition.fields.map { it.name }.toSet()
                    return Pair(fieldNames, definition.isOpen)
                }
                return null
            }
            else -> return null
        }
    }
}
