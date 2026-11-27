package com.mezze.language.typechecker.validation

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.Loc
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

    /**
     * A function annotation's bare `<...>` with nothing to carry from: no parameter is
     * a function with an open row, so the row would drop what the body performs.
     * The fault as the module's diagnostic, or null when the annotation is fine.
     */
    fun nothingToCarryFrom(annotationType: MezzeType, inferredType: MezzeType, varName: String, sourceLoc: Loc?): TypeCheckError? {
        if (annotationType !is MezzeType.FunctionType || inferredType !is MezzeType.FunctionType) return null
        // A bare `<...>` means "the effects of this function's callbacks, carried
        // through". With no parameter that is a function with an open row there is
        // nothing to carry FROM, and the row degrades to a wildcard: the body's
        // effects are dropped at the declaration (`let g: {} -> Int <...> = {} ->
        // Tick.tick {}` emitted `g : {} -> Int`, so a pure caller got through).
        // The same wildcard hides in a RETURNED type whose field carries `<...>` —
        // a record alias like `{ run: {} -> 'a <...> }` built inside a `perform`
        // and pulled after it. Refuse the spelling; the fix is always to write
        // the effects or drop the row.
        val ownRow = annotationType.effects
        val ownBare = ownRow != null && ownRow.isOpen && ownRow.allEffectNames.isEmpty()
        val carrierInParams = containsRow(annotationType.paramType) { it.isOpen }
        if (!carrierInParams) {
            val performed = inferredType.effects?.allEffectNames ?: emptySet()
            val dropped = if (ownBare) performed
                else droppedByBareRow(annotationType.returnType, inferredType.returnType) ?: emptySet()
            if (ownBare || dropped.isNotEmpty()) {
                val where = if (ownBare) "" else " inside the returned type"
                return TypeCheckError(
                    "Type annotation for '$varName' has a `<...>`$where with nothing to carry from. " +
                        "`<...>` means \"the effects of this function's callbacks\", and no parameter here is " +
                        "a function with an open row, so the row would drop" +
                        (if (dropped.isNotEmpty()) " ${dropped.joinToString(", ")}, which the body performs." else " whatever the body performs."),
                    sourceLoc,
                    code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                    hints = listOf(
                        if (dropped.isNotEmpty()) "write the effects: `<${dropped.joinToString(", ")}>`"
                        else "drop the row if the body performs nothing",
                        "a callback whose effects should flow out is declared on the PARAMETER: `{ f: {} -> 'a <...> } -> 'a <...>`",
                    ),
                )
            }
        }
        return null
    }

    /**
     * Does [type] contain a function whose own effect row satisfies [pred]?
     *
     * Unlike [hasBareOpenRow] this EXPANDS record aliases through the registry,
     * so a field such as `SelectBranch`'s `{} -> 'a <...>` is seen. Aliases are
     * walked once each ([seen]) so a recursive type terminates.
     */
    private fun containsRow(
        type: MezzeType,
        seen: MutableSet<String> = HashSet(),
        pred: (MezzeType.EffectRow) -> Boolean,
    ): Boolean = when (type) {
        is MezzeType.FunctionType -> {
            val row = type.effects
            (row != null && pred(row)) ||
                containsRow(type.paramType, seen, pred) || containsRow(type.returnType, seen, pred)
        }
        is MezzeType.RecordType -> type.fields.values.any { containsRow(it, seen, pred) }
        is MezzeType.VariantType -> type.constructors.values.filterNotNull().any { containsRow(it, seen, pred) }
        is MezzeType.TypeApplication -> type.args.any { containsRow(it, seen, pred) } || aliasFieldsContainRow(type, seen, pred)
        else -> false
    }

    private fun aliasFieldsContainRow(
        type: MezzeType.TypeApplication,
        seen: MutableSet<String>,
        pred: (MezzeType.EffectRow) -> Boolean,
    ): Boolean {
        if (!seen.add(type.constructor)) return false
        return declaredParts(type.constructor).any { ann ->
            val t = runCatching { toType(ann) }.getOrNull()
            t != null && containsRow(t, seen, pred)
        }
    }

    /** The type annotations a declared type is made of: record fields, a newtype's wrapped type, variant payloads. */
    private fun declaredParts(constructor: String): List<ParsedTypeAnnotation> =
        when (val def = registry.typeDeclarations[constructor]?.definition) {
            is ParsedRecordDef -> def.fields.map { it.type }
            is ParsedNewtypeDef -> listOf(def.wrappedType)
            is ParsedVariantDef -> def.constructors.mapNotNull { it.dataType }
            else -> emptyList()
        }

    /**
     * Walk an annotated type and the inferred type side by side and report the
     * first function whose annotated row is a BARE `<...>` while the inferred
     * one performs named effects: that `<...>` would DROP them. Returns the
     * dropped names, or null.
     *
     * Only shapes that can be paired are compared; anything else is left alone,
     * so this never refuses a program over a shape it cannot see.
     */
    private fun droppedByBareRow(ann: MezzeType, inf: MezzeType, seen: MutableSet<String> = HashSet()): Set<String>? {
        val inferred = inf
        return when {
            ann is MezzeType.FunctionType && inferred is MezzeType.FunctionType -> {
                val row = ann.effects
                val performed = inferred.effects?.allEffectNames ?: emptySet()
                if (row != null && row.isOpen && row.allEffectNames.isEmpty() && performed.isNotEmpty()) performed
                else droppedByBareRow(ann.paramType, inferred.paramType, seen)
                    ?: droppedByBareRow(ann.returnType, inferred.returnType, seen)
            }
            ann is MezzeType.RecordType && inferred is MezzeType.RecordType ->
                ann.fields.entries.firstNotNullOfOrNull { (name, t) ->
                    inferred.fields[name]?.let { droppedByBareRow(t, it, seen) }
                }
            ann is MezzeType.TypeApplication && inferred is MezzeType.RecordType -> {
                if (!seen.add(ann.constructor)) null
                else {
                    val def = registry.typeDeclarations[ann.constructor]?.definition as? ParsedRecordDef
                    def?.fields?.firstNotNullOfOrNull { f ->
                        val annField = runCatching { toType(f.type) }.getOrNull()
                        val infField = inferred.fields[f.name]
                        if (annField != null && infField != null) droppedByBareRow(annField, infField, seen) else null
                    }
                }
            }
            ann is MezzeType.TypeApplication && inferred is MezzeType.TypeApplication && ann.constructor == inferred.constructor ->
                ann.args.zip(inferred.args).firstNotNullOfOrNull { (a, i) -> droppedByBareRow(a, i, seen) }
            else -> null
        }
    }

    private fun toType(annotation: ParsedTypeAnnotation): MezzeType =
        com.mezze.language.typechecker.util.TypeAnnotationConverter.convertWith(annotation, com.mezze.language.typechecker.util.TypeAnnotationConverter.ConversionConfig())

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
