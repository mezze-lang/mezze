package com.mezze.language.typechecker.validation

import com.mezze.language.parsedast.diagnostics.DiagnosticHints
import com.mezze.language.ast.*
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.util.WellKnownTypeApp
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.WellKnownHashConstants
import com.mezze.language.parsedast.diagnostics.ErrorCode

/** What an annotation's effect row promises against what its value performs. */
internal class AnnotationEffects(
    private val registry: DeclarationRegistry,
) {
    /**
     * Does [type] contain a function whose own effect row is a BARE `<...>` — open
     * with no named effects, i.e. "any effects at all"?
     *
     * Used only to improve a diagnostic (see [validateEffectsNotOverpromised]).
     * Structural, so no diagnostic's wording can change which programs compile —
     * the mistake this file's sibling checks were burned by twice.
     *
     * The case set mirrors `TypePrinter.collectFreeTypeVars` deliberately rather
     * than inventing another partial walker: same five shapes, same `else -> false`.
     */
    /** A callback field carrying a row OBJECT that is empty and closed: a written `<...>` that nothing could carry. */
    private fun hasWrittenEmptyClosedRow(type: MezzeType): Boolean = when (type) {
        is MezzeType.FunctionType -> {
            val row = type.effects
            (row != null && row.isClosed && row.allEffectNames.isEmpty() && !row.performed) ||
                hasWrittenEmptyClosedRow(type.paramType)
        }
        is MezzeType.RecordType -> type.fields.values.any { hasWrittenEmptyClosedRow(it) }
        else -> false
    }

    private fun hasBareOpenRow(type: MezzeType): Boolean = when (type) {
        is MezzeType.FunctionType -> {
            val row = type.effects
            (row != null && row.isOpen && row.allEffectNames.isEmpty()) ||
                hasBareOpenRow(type.paramType) || hasBareOpenRow(type.returnType)
        }
        is MezzeType.RecordType -> type.fields.values.any { hasBareOpenRow(it) }
        is MezzeType.VariantType -> type.constructors.values.filterNotNull().any { hasBareOpenRow(it) }
        is MezzeType.TypeApplication -> type.args.any { hasBareOpenRow(it) }
        else -> false
    }

    fun validateEffectsNotOverpromised(
        annotationType: MezzeType,
        inferredType: MezzeType,
        varName: String,
        sourceLoc: Loc? = null
    ) {
        if (annotationType is MezzeType.FunctionType && inferredType is MezzeType.FunctionType) {
            com.mezze.language.typechecker.validation.AnnotationAsWritten(registry).nothingToCarryFrom(annotationType, inferredType, varName, sourceLoc)?.let { throw it }

            val annotatedEffects = annotationType.effects?.allEffectNames ?: emptySet()
            val inferredEffects = inferredType.effects?.allEffectNames ?: emptySet()

            val isPolymorphic = annotationType.effects?.isOpen == true
            val overpromisedEffects = annotatedEffects - inferredEffects
            if (overpromisedEffects.isNotEmpty() && !isPolymorphic) {
                // A parameter whose own row was written as a BARE `<...>` is the
                // common cause, and "not used in the implementation" is the wrong
                // story for it. Under this CLOSED result nothing carries that tail,
                // so the conversion closed it to `<>` (BUG 66,
                // `closeUncarriedCallbackTails`): the callback is pure here, a body
                // that only calls it performs nothing, and the declaration is a lie.
                // The rejection is right; what the author needs is which spelling to
                // use instead. Both honest forms are measured working: name the
                // effect on the parameter (`{} -> 'a <E, ...>`), which guarantees it
                // is performed; or let the row flow out to the result (`-> 'r <...>`),
                // which promises only what the callee promises.
                //
                // The closed tail is recognisable: a WRITTEN row object that is empty
                // and closed. A parameter written without a row has no row object.
                val bareOpenRowParam = hasBareOpenRow(annotationType.paramType) ||
                    hasWrittenEmptyClosedRow(annotationType.paramType)
                throw TypeCheckError(
                    "Type annotation mismatch for '$varName': Annotation declares effects ${overpromisedEffects.joinToString(", ")} " +
                    "which are not used in the implementation." +
                    if (bareOpenRowParam) {
                        " A parameter's `<...>` under this closed result can only be `<>` — nothing carries its " +
                        "tail — so the callback is pure here and calling it does not establish " +
                        "${overpromisedEffects.joinToString(", ")}."
                    } else "",
                    sourceLoc,
                    code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                    hints = if (bareOpenRowParam) {
                        listOf(
                            "name the effect on the parameter's own row — `<${overpromisedEffects.joinToString(", ")}, ...>` — " +
                                "which says the callee DOES perform it",
                            "or let the row flow through instead of naming it here: declare the result `<...>`, " +
                                "promising only what the callee promises",
                        )
                    } else listOf(DiagnosticHints.ANNOTATION_VS_BODY),
                )
            }

            // #274-B: Under-promise — closed annotation missing effects
            // the body actually performs. `<...>` (open) absorbs extras
            // via row-var propagation, so this only fires for CLOSED
            // annotations.
            if (!isPolymorphic) {
                val underpromised = inferredEffects - annotatedEffects
                if (underpromised.isNotEmpty()) {
                    throw TypeCheckError(
                        "Type annotation for '$varName' doesn't match inferred type: " +
                        "annotation is missing effects ${underpromised.joinToString(", ")} " +
                        "performed by the body.",
                        sourceLoc,
                        code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                        hints = listOf(
                            "add the missing effects to the annotation, or use `<...>` to allow the body to perform additional effects",
                            "e.g. `<${(annotatedEffects + underpromised).joinToString(", ")}>`"
                        )
                    )
                }
            }

            // Under-promised `<*>`. A body that PERFORMED effects and handled
            // them itself is not the same as a body that performed none, and an
            // annotation must not be able to claim otherwise.
            //
            // The name-based checks above cannot see this: `performed` is a flag
            // BESIDE the effects set, not a member of it, so both sides compare
            // as the empty set and agree. `{} -> Int` written over a body that
            // discharged `Console` therefore passed silently — erasing the one
            // marker that says work happened in here, which is the marker a
            // caller has to read to know a dependency is doing something it is
            // handling out of sight.
            //
            // `*` is a MEMBER of the row, not a mode, so it composes with named
            // effects: `<Log, *>` reads "Log escapes, and something else was
            // handled in here". The check is therefore the same whether the
            // annotation names effects or not — an annotation that lists what
            // escapes but drops the `*` is hiding exactly as much as a pure one.
            if (!isPolymorphic &&
                inferredType.effects?.performed == true &&
                annotationType.effects?.performed != true
            ) {
                val suggested = (annotatedEffects.sorted() + "*").joinToString(", ")
                throw TypeCheckError(
                    "Type annotation for '$varName' is missing `*`: the body performs " +
                    "effects and handles them itself, and the annotation hides that. " +
                    "A caller cannot then tell it apart from a body that handled nothing.",
                    sourceLoc,
                    code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
                    hints = listOf(
                        "add `*` to the annotation's effect row: `<$suggested>`",
                        "or drop the `perform` from the body if it genuinely handles nothing",
                    ),
                )
            }
        }
    }

}
