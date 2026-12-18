package com.mezze.language.typechecker.printing

import com.mezze.language.parsedast.diagnostics.DiagnosticHints
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.types.ErrorContext
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.store.DeclKind

/**
 * A fault found where types are solved for, as far as its diagnostic needs to
 * know: both inference cores hand theirs over as one of these, so the code,
 * the hints and the fixes offered are decided once.
 */
internal class SolveFault(
    val message: String,
    val loc: Loc?,
    val code: ErrorCode,
    val hints: List<String> = emptyList(),
    val fixHints: List<FixHint> = emptyList(),
    /** The two types that were to be one, and where — when that is the fault. */
    val left: MezzeType? = null,
    val right: MezzeType? = null,
    val errorContext: ErrorContext? = null,
    /** The field asked for, when the fault is a field read. */
    val fieldName: String? = null,
    /** The code of a fault whose site gave none: what the kind of thing asked says. */
    val fallbackCode: ErrorCode = ErrorCode.UNCATEGORIZED,
    /** What the fault is about, for a reader of diagnostics rather than of their text ([TypeChecker.TypeCheckError.metadata]). */
    val metadata: Map<String, Any> = emptyMap(),
    /** Spans with what to say at each ([TypeChecker.TypeCheckError.labels]). */
    val labels: List<com.mezze.language.parsedast.diagnostics.Label> = emptyList(),
)

internal fun classifyFault(
    error: SolveFault
): TypeChecker.TypeCheckError {
    val ctx = error.errorContext

    val annotationHint = listOf(
        DiagnosticHints.ANNOTATION_VS_BODY
    )

    // T0211 detection runs FIRST — it inspects the constraint's types
    // directly so it fires regardless of ErrorContext. The T0201-favouring
    // branches below never see the callback-mismatch shape once this
    // catches it. #58.
    val t0211 = detectCallbackParamMismatch(error)
    val (code, hints) = t0211 ?: when (ctx) {
        is ErrorContext.TypeAnnotation ->
            ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH to annotationHint
        is ErrorContext.ReturnType ->
            ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH to annotationHint
        is ErrorContext.FunctionArgument ->
            ErrorCode.T0201_TYPE_MISMATCH to emptyList()
        is ErrorContext.BinaryOperation ->
            ErrorCode.T0201_TYPE_MISMATCH to listOf(
                "the operator expects both operands to have the same type"
            )
        is ErrorContext.FieldAccess ->
            ErrorCode.T0205_FIELD_NOT_FOUND to emptyList()
        is ErrorContext.PatternMatch ->
            ErrorCode.T0201_TYPE_MISMATCH to listOf(
                "the pattern's type must match the scrutinee's type"
            )
        is ErrorContext.SeqElement ->
            ErrorCode.T0201_TYPE_MISMATCH to listOf(
                "every element of a list is one type, set by the elements before it or by the list's annotation"
            )
        is ErrorContext.Payload -> ErrorCode.T0201_TYPE_MISMATCH to emptyList()
        is ErrorContext.StringInterpolation ->
            ErrorCode.T0201_TYPE_MISMATCH to listOf(
                // `.to_dbg {}` FIRST, and it is not a style choice. Inspect is
                // derived for every non-newtype, so `.to_dbg {}` is available on
                // whatever was interpolated. `.to_str {}` is an inherent impl on
                // the scalars only, so following it on a user variant or a record
                // lands somewhere worse than the error being explained — on a
                // record, a second error; on a user variant, a compiler crash
                // (see the no-unresolved-dispatch-var task). Offer the one that
                // always works, and name the other as the scalar case it is.
                "interpolated expressions must produce a `Str` — use `.to_dbg {}` " +
                    "(available on any type), or `.to_str {}` on a scalar"
            )
        // A branch or a spread's field keeps the code the unifier found (a variant merge's V0704), else T0201; what an
        // impl's operation returns is a mismatch against its ability's declaration, whatever the two types are.
        is ErrorContext.Branch, is ErrorContext.SpreadField, is ErrorContext.ImplOperationResult ->
            (if (ctx is ErrorContext.ImplOperationResult) ErrorCode.T0201_TYPE_MISMATCH
                else error.code.takeIf { it != ErrorCode.UNCATEGORIZED } ?: ErrorCode.T0201_TYPE_MISMATCH) to (if (error.left != null && error.right != null) ErrorMessageBuilder.hintsFor(ctx, error.left, error.right) else emptyList())
        is ErrorContext.Simple,
        null -> classifyByCode(error.fallbackCode, error.code)
    }

    val solverFixHints: List<FixHint> = buildList {
        if (ctx is ErrorContext.TypeAnnotation || ctx is ErrorContext.ReturnType) {
            val loc = error.loc
            if (loc != null) {
                effectRowExtraEffects(error).forEach { effect ->
                    add(FixHint.AddEffectToAnnotation(loc, effect))
                }
            }
        }
        // Wrap-in-Ok/Some: the value's type matches the INNER type of an
        // expected Result/Option — lift it into the wrapper. Offered on any
        // mismatch context (annotation, return, argument), keyed off the
        // Equality's two sides.
        wrapConstructorHint(error)?.let { add(it) }

        // String interpolation needs a `Str` — offer to append `.to_str {}` /
        // `.to_dbg {}` to the interpolated expression. The diagnostic's own
        // hint text already says this; this makes it a one-click fix.
        if (ctx is ErrorContext.StringInterpolation) {
            val loc = error.loc
            if (loc != null) {
                // Order is the offer order, so the one that always works leads.
                add(FixHint.WrapInMethodCall(loc, listOf("to_dbg", "to_str")))
            }
        }
    }

    // B-9: a `.method {}` that failed because its receiver is not a record may
    // really be an ability op whose ability is not imported (`6.to_jvm {}`
    // without `use std::polyglot::jvm::{ ToJvm }`). This is the single choke point
    // every constraint error passes through, so the hint is attached here rather
    // than at one of the solver's several field-failure sites.
    val (abilityHintLines, abilityFixHints) = abilityImportHints(error, code)

    // The failing SITE's own advice leads: it knew a fact this classifier
    // cannot re-derive — which module holds the impl, say — so its hint is
    // more specific than anything keyed off the error's shape.
    return TypeChecker.TypeCheckError(
        phase = "Constraint Solving",
        message = error.message,
        loc = error.loc,
        code = code,
        hints = error.hints + hints + abilityHintLines,
        fixHints = error.fixHints + solverFixHints + abilityFixHints,
        metadata = error.metadata,
        labels = error.labels,
    )
}

/**
 * When a `.method {}` fails because its receiver is not a record (T0205 on a
 * `HasField`), the method name may be an op of an ability that is simply not
 * imported. Returns one `= hint:` line and one `FixHint.Import` per candidate
 * ability so an editor can offer "Import `X` from `Y`" (B-9). Empty unless the
 * name actually names an ability op somewhere.
 */
private fun abilityImportHints(
    error: SolveFault,
    code: ErrorCode,
): Pair<List<String>, List<FixHint>> {
    if (code != ErrorCode.T0205_FIELD_NOT_FOUND) return emptyList<String>() to emptyList()
    // Only the non-record case (a method on a scalar/opaque value); a real
    // record-field typo is not an unimported-ability situation.
    if (!error.message.contains("non-record type")) return emptyList<String>() to emptyList()
    val fieldName = error.fieldName ?: return emptyList<String>() to emptyList()
    val loc = error.loc ?: return emptyList<String>() to emptyList()
    val providers = abilitiesProvidingOp(fieldName)
    if (providers.isEmpty()) return emptyList<String>() to emptyList()
    val hints = providers.map { (ability, modulePath) ->
        "`${fieldName}` is a method of ability `$ability`; " +
            "import it with `use $modulePath::{ $ability }`"
    }
    val fixes = providers.map { (ability, modulePath) -> FixHint.Import(loc, ability, listOf(modulePath)) }
    return hints to fixes
}

/**
 * Abilities that declare an op named [opName], as `(abilityName, modulePath)`,
 * deduplicated. Unions two sources: the store's op index
 * ([com.mezze.language.store.MezzeStore.findDefinitionOwnersByOp], covering
 * stdlib + deps + a populated project, restricted to ability owners since an
 * effect may share an op name but is not imported for a method call), and the
 * current project's own parsed ability decls (not necessarily populated into the
 * store during `mez check`). The store is PrecompiledStdlib's (set by `mez dev`
 * and the LSP) or `mez check`'s lazily-opened SQLite cache; both attach stdlib +
 * deps. Only reached on a field-access failure, so the scan is off the hot path.
 */
private fun abilitiesProvidingOp(opName: String): List<Pair<String, String>> {
    if (opName.isEmpty()) return emptyList()
    val out = LinkedHashSet<Pair<String, String>>()
    (PrecompiledStdlib.getStore() ?: ModuleResolver.cacheStore?.value)?.let { store ->
        val owners = store.findDefinitionOwnersByOp(opName)
        if (owners.isNotEmpty()) {
            val abilityHashes = store.getDeclsByKind(DeclKind.ABILITY).mapTo(HashSet()) { it.hash }
            for (ownerHash in owners) {
                if (ownerHash !in abilityHashes) continue
                for (nameRow in store.getNamesForHash(ownerHash)) out.add(nameRow.name to nameRow.module)
            }
        }
    }
    for ((modulePath, module) in ModuleResolver.getAllParsedModules()) {
        for (decl in module.decls) {
            if (decl is ParsedAbilityDecl && decl.operations.any { it.name == opName }) {
                out.add(decl.name to modulePath)
            }
        }
    }
    return out.toList()
}

/**
 * What KIND of error this is, when no [ErrorContext] told us.
 *
 * This used to answer by matching the rendered message — "does not have field",
 * "payload type mismatch", "does not take a payload", `startsWith("Infinite type: ")`
 * and six more. Every one of those strings is a diagnostic the compiler writes for
 * a human, so rewording a message silently reclassified the error it described, and
 * a translated or reworded diagnostic would have fallen through to UNCATEGORIZED.
 * The solver site that produced the failure always knew which kind it was; it just
 * threw that away and left the text as the only surviving evidence.
 *
 * Now [ConstraintResult.Failure.code] carries it, so the answer is read, not
 * re-derived. The constraint-SHAPE fallback below stays for the few failures that
 * do not originate at a classifying site.
 */
private fun classifyByCode(
    fallback: ErrorCode,
    code: ErrorCode
): Pair<ErrorCode, List<String>> {
    if (code != ErrorCode.UNCATEGORIZED) return code to hintsFor(code)
    return fallback to emptyList()
}

/** Advice that belongs to a code itself rather than to the site that raised it. */
private fun hintsFor(code: ErrorCode): List<String> = when (code) {
    ErrorCode.T0207_INFINITE_TYPE -> listOf(
        DiagnosticHints.INFINITE_TYPE_NEEDS_ANNOTATION
    )
    else -> emptyList()
}

/**
 * When a mismatch is "value of type T vs. expected Result T E / Option T",
 * offer to wrap the value in the matching constructor. We test both
 * orientations of the Equality (either side may be the expected wrapper) and
 * require the other side to structurally equal the wrapper's inner value type.
 * Returns null when neither side is an Option/Result wrapper around the other.
 */
private fun wrapConstructorHint(eq: SolveFault): FixHint? {
    val left = eq.left ?: return null
    val right = eq.right ?: return null
    val loc = eq.loc ?: return null

    // The wrapper's (constructor, innerValueType). Handles both shapes Mezze
    // uses for Result/Option: an annotated `TypeApplication("Result", [v, e])`
    // and an inferred `VariantType` with Ok/Err (or Some/None) constructors.
    fun wrapperOf(t: MezzeType): Pair<String, MezzeType>? = when (t) {
        is MezzeType.TypeApplication -> when (t.constructor) {
            BuiltinTypes.RESULT -> t.args.getOrNull(0)?.let { BuiltinTypes.OK to it }
            BuiltinTypes.OPTION -> t.args.getOrNull(0)?.let { BuiltinTypes.SOME to it }
            else -> null
        }
        is MezzeType.VariantType -> {
            BuiltinTypes.getResultTypes(t)?.let { (v, _) -> BuiltinTypes.OK to v }
                ?: BuiltinTypes.getOptionValueType(t)?.let { BuiltinTypes.SOME to it }
        }
        else -> null
    }

    fun tryWrap(wrapper: MezzeType, inner: MezzeType): FixHint? {
        val (ctor, valueType) = wrapperOf(wrapper) ?: return null
        return if (valueType == inner) FixHint.WrapInConstructor(loc, ctor) else null
    }

    return tryWrap(right, left) ?: tryWrap(left, right)
}

private fun effectRowExtraEffects(
    eq: SolveFault
): List<String> {
    val actual = eq.left as? MezzeType.FunctionType ?: return emptyList()
    val expected = eq.right as? MezzeType.FunctionType ?: return emptyList()
    if (actual.paramType != expected.paramType) return emptyList()
    if (actual.returnType != expected.returnType) return emptyList()
    val actualEffects = actual.effects?.effects ?: emptySet()
    val expectedEffects = expected.effects?.effects ?: emptySet()
    return (actualEffects - expectedEffects).sorted()
}

/**
 * Detect the "callback lambda has wrong param names" shape anywhere in
 * the constraint's types: descends into nested records and function
 * types until it finds a FunctionType whose paramType is a record whose
 * field-name set doesn't match the expected side.
 *
 * <p>Example: fold's arg is {@code { xs: ['a], init: 'b, f: { acc: 'b, x: 'a } -> 'b }}.
 * User wrote {@code f = { acc, i } -> ...}, so actual arg is
 * {@code { xs: [Int], init: Int, f: { acc: ?, i: ? } -> ? }}. Top-level
 * constraint compares the two arg records; both have the same outer
 * field names ({xs, init, f}). We descend into `f`, see two functions
 * whose param records have field sets {acc, i} vs {acc, x}, and flag
 * T0211 pointing at the callback rather than the misleading downstream
 * `xs` field mismatch T0201.
 */
private fun detectCallbackParamMismatch(
    eq: SolveFault
): Pair<ErrorCode, List<String>>? {
    val mismatch = findNestedCallbackMismatch(eq.left ?: return null, eq.right ?: return null) ?: return null
    val expectedList = mismatch.expected.joinToString(", ")
    val actualList = mismatch.actual.joinToString(", ")
    return ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH to listOf(
        "the callback expects parameters `{ $expectedList }` " +
            "but the lambda destructures `{ $actualList }`",
        "Mezze lambda params ARE record destructuring — the names must match " +
            "the field names the caller passes. Rename to `{ $expectedList } -> ...`."
    )
}

private data class NestedCallbackMismatch(
    val expected: List<String>,
    val actual: List<String>,
)

private fun findNestedCallbackMismatch(
    actual: MezzeType,
    expected: MezzeType,
): NestedCallbackMismatch? {
    if (actual is MezzeType.VarType || expected is MezzeType.VarType) return null

    if (actual is MezzeType.FunctionType && expected is MezzeType.FunctionType) {
        val aParam = actual.paramType
        val eParam = expected.paramType
        if (aParam is MezzeType.RecordType && eParam is MezzeType.RecordType &&
            aParam.rowVar == null && eParam.rowVar == null &&
            aParam.fields.keys != eParam.fields.keys
        ) {
            return NestedCallbackMismatch(
                expected = eParam.fields.keys.sorted(),
                actual = aParam.fields.keys.sorted(),
            )
        }
        findNestedCallbackMismatch(aParam, eParam)?.let { return it }
        findNestedCallbackMismatch(actual.returnType, expected.returnType)?.let { return it }
        return null
    }
    if (actual is MezzeType.RecordType && expected is MezzeType.RecordType) {
        val shared = actual.fields.keys intersect expected.fields.keys
        for (fieldName in shared) {
            findNestedCallbackMismatch(
                actual.fields[fieldName]!!,
                expected.fields[fieldName]!!,
            )?.let { return it }
        }
    }
    return null
}
