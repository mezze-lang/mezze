package com.mezze.language.typechecker.printing

import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.ast.prettyPrintTypePair
import com.mezze.language.typechecker.types.closeGeneratedVariantRowVars
import com.mezze.language.typechecker.types.ErrorContext

object ErrorMessageBuilder {

    /**
     * What is said of [left] and [right] not being one type: [context] and
     * [errorContext] name the place they were made equal at, [failure] is what
     * about them differs.
     */
    fun generateBetterErrorMessage(
        left: MezzeType,
        right: MezzeType,
        context: String?,
        errorContext: ErrorContext?,
        failure: Mismatch
    ): String = withDifference(worded(left, right, context, errorContext, failure), left, right, failure)

    /**
     * [said], and when the two types print alike (`has type Routes but seq expects Routes`) what about them differs: they
     * are not one type, so a row, a field or a declaration differs somewhere inside the names, and [failure] found where.
     */
    private fun withDifference(said: String, left: MezzeType, right: MezzeType, failure: Mismatch): String {
        val (expected, actual) = prettyPrintTypePair(closeGeneratedVariantRowVars(right), closeGeneratedVariantRowVars(left))
        if (expected != actual) return said
        // Where the two differ as they are held, below the names that print alike.
        // What surely differs is looked for first: a row's effects, a record's fields. Then two declarations of one name, which the
        // unifier may still take as one; last, rows open on two variables, which nothing may have bound yet.
        (0..2).firstNotNullOfOrNull { level -> difference(left, right, "", java.util.IdentityHashMap(), level) }?.let { return "$said — $it" }
        val inner = failure.message
        // The place found is itself worded as the two names: no difference to add by that route.
        if (inner.isBlank() || inner in said || inner == MismatchText.expectedButGot(right, left)) return said
        return "$said — $inner"
    }

    /**
     * The first place [given] and [asked] differ below what their printed names show — an effect row, an open or closed
     * record, a declaration — worded with the way to it from the top ([path]); null where nothing is found to differ.
     */
    private fun difference(given: MezzeType, asked: MezzeType, path: String, seen: java.util.IdentityHashMap<MezzeType, MutableSet<MezzeType>>, level: Int): String? {
        if (given === asked) return null
        if (!seen.getOrPut(given) { java.util.Collections.newSetFromMap(java.util.IdentityHashMap()) }.add(asked)) return null
        val at = if (path.isEmpty()) "" else "at `$path`, "
        fun under(step: String) = if (path.isEmpty()) step else "$path.$step"
        return when {
            given is MezzeType.RecordType && asked is MezzeType.RecordType -> {
                if (level >= 1 && !sameDeclaration(given.identity, asked.identity)) return "${at}the two are different declarations of the same name"
                if (given.fields.keys != asked.fields.keys) return "${at}the fields differ: {${given.fields.keys.joinToString(", ")}} given, {${asked.fields.keys.joinToString(", ")}} expected"
                if ((given.rowVar == null) != (asked.rowVar == null)) return "${at}the record given is ${if (given.rowVar == null) "closed" else "open"} and the one expected ${if (asked.rowVar == null) "closed" else "open"}"
                given.fields.entries.firstNotNullOfOrNull { (k, x) -> difference(x, asked.fields.getValue(k), under(k), seen, level) }
            }
            given is MezzeType.FunctionType && asked is MezzeType.FunctionType ->
                difference(given.paramType, asked.paramType, under("param"), seen, level)
                    ?: difference(given.returnType, asked.returnType, under("result"), seen, level)
                    ?: rows(given.effects ?: MezzeType.EffectRow(emptySet()), asked.effects ?: MezzeType.EffectRow(emptySet()), at, level)
            given is MezzeType.EffectRow && asked is MezzeType.EffectRow -> rows(given, asked, at, level)
            given is MezzeType.TypeApplication && asked is MezzeType.TypeApplication && given.args.size == asked.args.size -> {
                if (level >= 1 && !sameDeclaration(given.identity, asked.identity)) return "${at}the two are different declarations of the same name"
                given.args.indices.firstNotNullOfOrNull { i -> difference(given.args[i], asked.args[i], under(if (given.constructor == "Seq" || given.constructor == "List") "[]" else "${given.constructor}#$i"), seen, level) }
            }
            given is MezzeType.VariantType && asked is MezzeType.VariantType -> {
                if (level >= 1 && !sameDeclaration(given.identity, asked.identity)) return "${at}the two are different declarations of the same name"
                given.constructors.entries.firstNotNullOfOrNull { (k, x) -> val y = asked.constructors[k]; if (x != null && y != null) difference(x, y, under(k), seen, level) else null }
                    ?: given.typeArgs.zip(asked.typeArgs).withIndex().firstNotNullOfOrNull { (i, p) -> difference(p.first, p.second, under("#$i"), seen, level) }
            }
            given is MezzeType.NewtypeType && asked is MezzeType.NewtypeType -> difference(given.wrappedType, asked.wrappedType, path, seen, level)
            else -> null
        }
    }

    private fun sameDeclaration(x: com.mezze.language.ast.TypeIdentity, y: com.mezze.language.ast.TypeIdentity): Boolean =
        x == y || x is com.mezze.language.ast.TypeIdentity.Declared && y is com.mezze.language.ast.TypeIdentity.Declared && x.hash == y.hash

    /** Two rows that print alike or not: what each performs, and whether it is open to more. */
    private fun rows(given: MezzeType.EffectRow, asked: MezzeType.EffectRow, at: String, level: Int): String? {
        fun shown(r: MezzeType.EffectRow): String {
            val names = r.allEffectNames.sorted()
            return "<" + (names + listOfNotNull(r.rowVar?.let { "..." })).joinToString(", ") + ">"
        }
        if (given.allEffectNames != asked.allEffectNames) return "${at}the row given is ${shown(given)} and the one expected ${shown(asked)}"
        val a = given.rowVar
        val b = asked.rowVar
        if ((a == null) != (b == null)) return "${at}the row given is ${shown(given)} (${if (a == null) "closed" else "open"}) and the one expected ${shown(asked)} (${if (b == null) "closed" else "open"})"
        if (level >= 2 && a != null && b != null && a != b) return "${at}the rows are open on two different row variables (${a.name} given, ${b.name} expected): each is a row of its own, not one row"
        return null
    }

    private fun worded(
        left: MezzeType,
        right: MezzeType,
        context: String?,
        errorContext: ErrorContext?,
        failure: Mismatch
    ): String {
        // An open record prints open here as everywhere: a record whose fields were learned from use is any
        // record with at least those fields (USER, 2026-12-12). Only inferred VARIANT tails close for display.
        val type1 = closeGeneratedVariantRowVars(left)
        val type2 = closeGeneratedVariantRowVars(right)
        val stringContext = context ?: ""

        when (errorContext) {
            is ErrorContext.FunctionArgument -> {
                val argName = errorContext.argumentName
                val funcName = errorContext.functionName

                // T0211: prefer the callback-param-names mismatch over the
                // generic field-type walk — the walk blames the wrong field
                // (usually `xs`) because it stops at the record whose key
                // set diverges (see findFieldTypeMismatch line 153). Users
                // need to see "your lambda's params are wrong", not
                // "field xs expects 'a but got Int". #58.
                findCallbackFieldNameMismatch(type1, type2)?.let { m ->
                    val callSite = if (funcName != null) " in call to `$funcName`" else ""
                    val pathStr = if (m.path.isEmpty()) "" else " at `${m.path}`"
                    val missing = (m.expectedFields - m.actualFields.toSet())
                        .map { "'$it'" }
                    val unexpected = (m.actualFields - m.expectedFields.toSet())
                        .map { "'$it'" }
                    val parts = mutableListOf<String>()
                    if (missing.isNotEmpty()) parts.add("missing ${missing.joinToString(", ")}")
                    if (unexpected.isNotEmpty()) parts.add("unexpected ${unexpected.joinToString(", ")}")
                    val diff = if (parts.isNotEmpty()) " — ${parts.joinToString("; ")}" else ""
                    return "Callback param names don't match$pathStr$callSite: " +
                        "expected `{ ${m.expectedFields.joinToString(", ")} }` " +
                        "but lambda destructures `{ ${m.actualFields.joinToString(", ")} }`$diff"
                }

                // `<*>` — a slot asking the body to perform its effects and handle
                // them, given a body that performs nothing. Worth naming, because
                // the generic header is genuinely hard to read here: BOTH residual
                // rows are empty, so the only visible difference is a `<*>` that is
                // easy to miss inside two whole printed types.
                findPerformedMismatch(type1, type2)?.let { field ->
                    val callSite = if (funcName != null) " in call to `$funcName`" else ""
                    return "`$field`$callSite is declared `<*>`: the body must perform " +
                        "effects and handle them itself, but this body performs none. " +
                        "Perform what the computation needs, or call `noop {}` " +
                        "(`std::effects::noop`) to say that it needs nothing."
                }

                val fieldMismatch = findFieldTypeMismatch(type1, type2)
                if (fieldMismatch != null) {
                    val (path, actualLeaf, expectedLeaf) = fieldMismatch
                    val (expectedStr, actualStr) = prettyPrintTypePair(expectedLeaf, actualLeaf)
                    val callSite = when {
                        funcName != null -> " in call to `$funcName`"
                        else -> ""
                    }
                    return "Field `$path` expects $expectedStr but got $actualStr$callSite"
                }

                val (expected, actual) = prettyPrintTypePair(type2, type1)

                val header = if (argName != null && funcName != null) {
                    "Type mismatch for argument '$argName' in call to '$funcName': expected $expected but got $actual"
                } else if (argName != null) {
                    "Type mismatch for argument '$argName': expected $expected but got $actual"
                } else if (funcName != null) {
                    "Type mismatch in call to '$funcName': expected $expected but got $actual"
                } else {
                    "Function argument type mismatch: expected $expected but got $actual"
                }
                return appendStructuredReason(header, failure)
            }
            is ErrorContext.TypeAnnotation -> {
                val bindingName = errorContext.bindingName

                describeEffectRowDifference(type1, type2)?.let { reason ->
                    return "Type annotation mismatch for '$bindingName': $reason"
                }

                val (expected, actual) = prettyPrintTypePair(type2, type1)

                val collectionHint = seqListMismatchHint(expected = type2, actual = type1)
                return if (errorContext.isReturnType) {
                    "Return type mismatch in '$bindingName': declared as $expected but returns $actual$collectionHint"
                } else {
                    "Type annotation mismatch for '$bindingName': declared as $expected but expression has type $actual$collectionHint"
                }
            }
            is ErrorContext.FieldAccess -> {
                val fieldName = errorContext.fieldName
                val (expected, actual) = prettyPrintTypePair(type2, type1)

                return "Field '$fieldName' has type $actual but expected $expected"
            }
            is ErrorContext.PatternMatch -> {
                return generatePatternMatchError(type1, type2, errorContext, stringContext)
            }
            is ErrorContext.BinaryOperation -> {
                val op = errorContext.operator
                val side = if (errorContext.isLeftOperand) "left" else "right"
                val (expected, actual) = prettyPrintTypePair(type2, type1)

                return "Type mismatch in '$op' operator ($side operand): expected $expected but got $actual"
            }
            is ErrorContext.SeqElement -> {
                val (expected, actual) = prettyPrintTypePair(type2, type1)

                return "Seq element at index ${errorContext.elementIndex} has type $actual but seq expects $expected"
            }
            is ErrorContext.ReturnType -> {
                val funcName = errorContext.functionName
                val (expected, actual) = prettyPrintTypePair(type2, type1)

                return if (funcName != null) {
                    "Return type mismatch in function '$funcName': expected $expected but got $actual"
                } else {
                    "Return type mismatch: expected $expected but got $actual"
                }
            }
            is ErrorContext.StringInterpolation -> {
                val actual = prettyPrintType(type1)
                return "String interpolation requires String type, but expression has type $actual"
            }
            is ErrorContext.Branch -> {
                val (expected, actual) = prettyPrintTypePair(type2, type1)
                return "${errorContext.which} is $actual, but ${errorContext.others} $expected"
            }
            is ErrorContext.SpreadField -> {
                val (expected, actual) = prettyPrintTypePair(type2, type1)
                return "`${errorContext.field}` must be $expected, as in the record spread, but this is $actual"
            }
            is ErrorContext.ImplOperationResult -> {
                val (expected, actual) = prettyPrintTypePair(type2, type1)
                return "`${errorContext.op}` must return $expected (ability `${errorContext.ability}` declares it), but this returns $actual"
            }
            is ErrorContext.Simple -> {
            }
            null -> {
            }
        }

        return generateErrorFromStringContext(type1, type2, stringContext, failure)
    }

    /** What to do about a mismatch at a place [errorContext] names, where the place says more than the two types do. */
    fun hintsFor(errorContext: ErrorContext?, left: MezzeType, right: MezzeType): List<String> {
        val (expected, _) = prettyPrintTypePair(closeGeneratedVariantRowVars(right), closeGeneratedVariantRowVars(left))
        return when (errorContext) {
            is ErrorContext.Branch -> listOf(errorContext.hint)
            is ErrorContext.SpreadField -> listOf(
                "a spread updates a record and keeps its type: `${errorContext.field}` stays $expected; to give it another type, build the record without the spread",
            )
            is ErrorContext.ImplOperationResult -> listOf(
                "an impl's operation returns what its ability declares, at the impl's types",
            )
            else -> emptyList()
        }
    }

    private fun appendStructuredReason(header: String, failure: Mismatch): String {
        val t1 = failure.type1 ?: return header
        val t2 = failure.type2 ?: return header

        findFieldTypeMismatch(t1, t2)?.let { (path, actualLeaf, expectedLeaf) ->
            val (expectedStr, actualStr) = prettyPrintTypePair(expectedLeaf, actualLeaf)
            return "$header — field `$path` expects $expectedStr but got $actualStr"
        }
        val mismatch = findClosedRecordMismatch(t1, t2) ?: return header
        val (expected, actual) = mismatch
        val missing = (expected.fields.keys - actual.fields.keys).map { "'$it'" }
        val extra = (actual.fields.keys - expected.fields.keys).map { "'$it'" }
        val parts = mutableListOf<String>()
        if (missing.isNotEmpty()) parts.add("missing ${missing.joinToString(", ")}")
        if (extra.isNotEmpty()) parts.add("unexpected ${extra.joinToString(", ")}")
        return if (parts.isEmpty()) header else "$header — ${parts.joinToString("; ")}"
    }

    /**
     * Descends into a nested type looking for a {@code FunctionType} where
     * both sides' parameter types are records with different field-name
     * sets. Returns the first such site plus its path. When found, this
     * indicates the user-supplied lambda destructures record fields that
     * don't match the caller's record shape — Mezze lambda params ARE
     * record destructuring by field name.
     *
     * <p>Example: fold's arg type is
     * {@code { xs: [Int], init: Int, f: { acc: Int, i: Int } -> Int }}
     * (from the user's lambda), vs expected
     * {@code { xs: ['a], init: 'b, f: { acc: 'b, x: 'a } -> 'b }}
     * (from fold's signature). Walker descends into the outer record,
     * then into the `f` field (both are FunctionTypes), then into their
     * paramType records — sees {@code {acc, i}} vs {@code {acc, x}},
     * returns the mismatch. Path is {@code "f"}.
     */
    private data class CallbackFieldNameMismatch(
        val path: String,
        val expectedFields: List<String>,
        val actualFields: List<String>,
    )

    private fun findCallbackFieldNameMismatch(
        actual: MezzeType,
        expected: MezzeType,
        path: String = "",
    ): CallbackFieldNameMismatch? {
        if (actual is MezzeType.VarType || expected is MezzeType.VarType) return null

        if (actual is MezzeType.FunctionType && expected is MezzeType.FunctionType) {
            // Both sides are functions — inspect their param types. If both
            // are closed records with different fields, that's the mismatch.
            val aParam = actual.paramType
            val eParam = expected.paramType
            if (aParam is MezzeType.RecordType && eParam is MezzeType.RecordType &&
                aParam.rowVar == null && eParam.rowVar == null &&
                aParam.fields.keys != eParam.fields.keys
            ) {
                return CallbackFieldNameMismatch(
                    path = path,
                    expectedFields = eParam.fields.keys.sorted(),
                    actualFields = aParam.fields.keys.sorted(),
                )
            }
            // Otherwise recurse into param and return types looking for a
            // nested callback with a name mismatch.
            findCallbackFieldNameMismatch(aParam, eParam, path)?.let { return it }
            findCallbackFieldNameMismatch(actual.returnType, expected.returnType, path)?.let { return it }
            return null
        }
        if (actual is MezzeType.RecordType && expected is MezzeType.RecordType) {
            // Only descend into shared fields; a mismatch on non-shared
            // fields at THIS level is not a callback mismatch (that's a
            // record-shape mismatch handled elsewhere).
            val sharedFields = actual.fields.keys intersect expected.fields.keys
            for (fieldName in sharedFields) {
                val childPath = if (path.isEmpty()) fieldName else "$path.$fieldName"
                findCallbackFieldNameMismatch(
                    actual.fields[fieldName]!!,
                    expected.fields[fieldName]!!,
                    childPath
                )?.let { return it }
            }
        }
        return null
    }

    /**
 * The parameter field whose DECLARED arrow is `<*>` while the actual one is not.
 *
 * Both sides arrive as whole FUNCTION types — the callee's signature and the
 * shape the call site produced — so the argument records are their parameter
 * types. Walking those in parallel names the field that disagrees, which matters
 * more here than for most mismatches: an empty residual row prints identically
 * whether the body performed and handled, or never performed at all.
 */
private fun findPerformedMismatch(actual: MezzeType, expected: MezzeType): String? {
    val a = (actual as? MezzeType.FunctionType)?.paramType as? MezzeType.RecordType ?: return null
    val e = (expected as? MezzeType.FunctionType)?.paramType as? MezzeType.RecordType ?: return null
    for ((name, expectedField) in e.fields) {
        val ef = expectedField as? MezzeType.FunctionType ?: continue
        if (ef.effects?.performed != true) continue
        val af = a.fields[name] as? MezzeType.FunctionType ?: continue
        if (af.effects?.performed == true) continue
        // Only when the body performs NOTHING. A body that performs something and
        // lets it escape is the more specific failure and has its own message —
        // reporting `<*>` there would name the wrong problem, since the fix is to
        // handle the effect, not to add a `noop`.
        val actualRow = af.effects
        val escapes = actualRow != null &&
            (actualRow.effects.isNotEmpty() || actualRow.effectInstances.isNotEmpty())
        if (!escapes) return name
    }
    return null
}

private fun findFieldTypeMismatch(
        actual: MezzeType,
        expected: MezzeType,
        path: String = "",
    ): Triple<String, MezzeType, MezzeType>? {
        if (actual is MezzeType.VarType || expected is MezzeType.VarType) return null

        if (actual is MezzeType.FunctionType && expected is MezzeType.FunctionType) {
            findFieldTypeMismatch(actual.paramType, expected.paramType, path)?.let { return it }
            findFieldTypeMismatch(actual.returnType, expected.returnType, path)?.let { return it }
            return null
        }
        if (actual is MezzeType.RecordType && expected is MezzeType.RecordType) {
            if (actual.fields.keys != expected.fields.keys) return null  // field-set diff handled elsewhere
            for (fieldName in actual.fields.keys) {
                val childPath = if (path.isEmpty()) fieldName else "$path.$fieldName"
                val a = actual.fields[fieldName]!!
                val e = expected.fields[fieldName]!!
                findFieldTypeMismatch(a, e, childPath)?.let { return it }
                if (a !is MezzeType.RecordType && a !is MezzeType.FunctionType &&
                    e !is MezzeType.RecordType && e !is MezzeType.FunctionType &&
                    a !is MezzeType.VarType && e !is MezzeType.VarType &&
                    a != e
                ) {
                    return Triple(childPath, a, e)
                }
            }
        }
        return null
    }

    // `sameTypeDifferentRepresentation` used to guard the `a != e` above. Bool
    // existed both as a primitive `BoolType` and as `VariantType({True, False})`,
    // unequal as data and identical as types, so the field walk blamed the first
    // Bool field it met — `f = { c: Bool, b } -> …` called with
    // `{ c = True, b = { x, y } }` reported "Field `c` expects Bool but got Bool"
    // and STOPPED, never reaching b's unexpected `y`. That was the
    // diagnostic-visible face of the dual representation, and it went away with it.

    private fun findClosedRecordMismatch(
        actual: MezzeType,
        expected: MezzeType,
    ): Pair<MezzeType.RecordType, MezzeType.RecordType>? {
        if (actual is MezzeType.RecordType && expected is MezzeType.RecordType) {
            if (actual.rowVar == null && expected.rowVar == null && actual.fields.keys != expected.fields.keys) {
                return expected to actual
            }
            if (actual.fields.keys == expected.fields.keys) {
                for (fieldName in actual.fields.keys) {
                    val nested = findClosedRecordMismatch(actual.fields[fieldName]!!, expected.fields[fieldName]!!)
                    if (nested != null) return nested
                }
            }
            return null
        }
        if (actual is MezzeType.FunctionType && expected is MezzeType.FunctionType) {
            findClosedRecordMismatch(actual.paramType, expected.paramType)?.let { return it }
            findClosedRecordMismatch(actual.returnType, expected.returnType)?.let { return it }
            return null
        }
        return null
    }

    // `Seq` (written `['a]`, produced by the `[...]` literal) and `List 'a` are
    // distinct data structures — an array-like sequence vs a cons-list — with no
    // implicit coercion. Mixing them is a common mistake because `[...]` looks
    // list-shaped, so when the mismatch is exactly Seq-vs-List we append a hint
    // pointing at the explicit conversion.
    private fun seqListMismatchHint(expected: MezzeType, actual: MezzeType): String {
        fun isSeq(t: MezzeType) = t is MezzeType.TypeApplication && t.constructor == BuiltinTypes.SEQ
        fun isList(t: MezzeType) = t is MezzeType.TypeApplication && t.constructor == BuiltinTypes.LIST
        return when {
            // wrote a `[...]` sequence where a List was expected
            isList(expected) && isSeq(actual) ->
                "\n  hint: `[...]` builds a Seq (`['a]`), not a List. " +
                "Convert with `list::from_seq { xs = [...] }`, or annotate the type as `['a]`."
            // expected a sequence but produced a List
            isSeq(expected) && isList(actual) ->
                "\n  hint: this is a List, not a Seq (`['a]`). " +
                "Convert with `list::to_seq { xs = ... }`, or annotate the type as `List 'a`."
            else -> ""
        }
    }

    private fun anchoredConstraints(fn: MezzeType.FunctionType): List<MezzeType.FunctionAbilityConstraint> {
        val sig = com.mezze.language.typechecker.types.collectFreeTypeVars(
            MezzeType.FunctionType(fn.paramType, fn.returnType),
        ).map { it.id }.toSet()
        return fn.abilityConstraints.filter { c ->
            c.typeArgs.any { a -> com.mezze.language.typechecker.types.collectFreeTypeVars(a).any { it.id in sig } } ||
                c.typeArgs.none { a -> com.mezze.language.typechecker.types.collectFreeTypeVars(a).isNotEmpty() }
        }
    }

    private fun describeEffectRowDifference(actual: MezzeType, expected: MezzeType): String? {
        if (actual !is MezzeType.FunctionType || expected !is MezzeType.FunctionType) return null

        if (actual.paramType != expected.paramType) return null
        if (actual.returnType != expected.returnType) return null
        // An obligation on a variable in neither the params nor the result is the
        // RECEIVER of a call the solve already discharged (`b.noise {}` with
        // `b: Bx` leaves `with Noisy 'a` here). It cannot be why the annotation
        // differs, and comparing it hid the real cause — the row — behind a type
        // printing `{} with Noisy 'a -> Int <Tick>`.
        if (anchoredConstraints(actual) != anchoredConstraints(expected)) return null

        val actualEffects = actual.effects?.effects ?: emptySet()
        val expectedEffects = expected.effects?.effects ?: emptySet()
        if (actualEffects == expectedEffects) return null  // identical rows; some other field differs

        val extra = (actualEffects - expectedEffects).sorted()    // body performs, annotation missed
        val missing = (expectedEffects - actualEffects).sorted()  // annotation promises, body doesn't deliver

        return when {
            extra.isNotEmpty() && missing.isEmpty() -> {
                val names = extra.joinToString(", ") { "<$it>" }
                if (extra.size == 1) {
                    "the body performs effect $names but the annotation doesn't allow it. " +
                    "Either add it to the annotation (`... -> ${prettyPrintType(actual.returnType)} $names`), " +
                    "or handle it inside the body with `perform <Performer> in …`."
                } else {
                    "the body performs effects $names but the annotation doesn't allow them. " +
                    "Either declare them on the return type, or install handlers."
                }
            }
            missing.isNotEmpty() && extra.isEmpty() -> {
                val names = missing.joinToString(", ") { "<$it>" }
                "the annotation promises effects $names but the body never performs them. " +
                "Drop the unused effects from the annotation."
            }
            else -> {
                val extraTxt = if (extra.isNotEmpty()) "body performs ${extra.joinToString(", ") { "<$it>" }}" else null
                val missingTxt = if (missing.isNotEmpty()) "annotation expects ${missing.joinToString(", ") { "<$it>" }}" else null
                "effect rows don't match — ${listOfNotNull(missingTxt, extraTxt).joinToString("; ")}."
            }
        }
    }

    private fun generateErrorFromStringContext(
        type1: MezzeType,
        type2: MezzeType,
        stringContext: String,
        failure: Mismatch
    ): String {
        if (stringContext.contains("Literal pattern")) {
            val variantType = when {
                type1 is MezzeType.VariantType -> type1
                type2 is MezzeType.VariantType -> type2
                else -> null
            }

            if (variantType != null) {
                val firstConstructor = variantType.constructors.keys.firstOrNull() ?: "ConstructorName"
                val sortedConstructors = variantType.constructors.keys.sorted()
                return "Cannot match variant type [${sortedConstructors.joinToString(", ")}] with a literal pattern. " +
                    "Use a constructor pattern like '$firstConstructor' instead."
            }

            val typeApp = when {
                type1 is MezzeType.TypeApplication -> type1
                type2 is MezzeType.TypeApplication -> type2
                else -> null
            }

            if (typeApp != null) {
                return "Cannot match type '${typeApp.constructor}' with a literal pattern. " +
                    "Use a constructor pattern instead."
            }
        }

        if (stringContext.contains("Seq pattern")) {
            // `List` reaches here as a TypeApplication now (B.1), so the check
            // is on the constructor rather than on a dedicated node.
            if (listOf(type1, type2).any {
                    it is MezzeType.TypeApplication && it.constructor == BuiltinTypes.LIST
                }
            ) {
                return "Cannot use seq pattern syntax [a, b, ...] with List type. " +
                    "Use constructor patterns 'Cons { head, tail }' and 'Nil' instead."
            }
        }

        if (stringContext.isNotEmpty()) {
            val (expected, actual) = prettyPrintTypePair(type2, type1)

            return when {
                stringContext.contains("Function application argument") -> {
                    "Function argument type mismatch: expected $expected but got $actual"
                }
                stringContext.contains("Type annotation on") -> {
                    val bindingName = extractBindingName(stringContext)
                    if (bindingName != null) {
                        "Type annotation mismatch for '$bindingName': declared as $expected but expression has type $actual"
                    } else {
                        failure.message
                    }
                }
                stringContext.contains("Field access") -> {
                    val fieldName = extractFieldName(stringContext)
                    if (fieldName != null) {
                        "Field '$fieldName' type mismatch: expected $expected but got $actual"
                    } else {
                        failure.message
                    }
                }
                // A `perform` whose performer binds an associated type to one
                // type while the body it handles requires another. Without this
                // branch the user reads a bare "Type mismatch: expected Int, but
                // got Str" with nothing naming the performer, the effect, or the
                // binding — and the previous check this replaced DID name all
                // three. Losing that would have been a quiet regression in
                // exchange for closing a soundness hole.
                stringContext.startsWith(HANDLER_BINDING_CONTEXT) -> {
                    val (performer, assoc) = extractHandlerBinding(stringContext)
                    if (performer != null && assoc != null) {
                        // `expected`/`actual` come from prettyPrintTypePair(type2,
                        // type1) — the pair is swapped relative to the
                        // constraint's (left = the performer's binding, right =
                        // what the body requires), so `actual` is the PERFORMER's
                        // side here. Measured: naming them the other way printed
                        // "StrStore binds `having val` to Int" for a performer
                        // whose binding is Str.
                        "Handler type mismatch: performer '$performer' binds " +
                            "`having $assoc` to $actual, but the body it handles " +
                            "requires $expected.\n" +
                            "Use a performer that binds `$assoc` to $expected, or " +
                            "change the body to work at $actual."
                    } else {
                        failure.message
                    }
                }
                else -> failure.message
            }
        }

        return failure.message
    }

    private fun generatePatternMatchError(
        type1: MezzeType,
        type2: MezzeType,
        context: ErrorContext.PatternMatch,
        stringContext: String
    ): String {
        val (expected, actual) = prettyPrintTypePair(type2, type1)

        val variantType = when {
            type1 is MezzeType.VariantType -> type1
            type2 is MezzeType.VariantType -> type2
            else -> null
        }

        if (variantType != null && context.constructorName != null) {
            return "Pattern '${context.constructorName}' expects $expected but scrutinee has type $actual"
        }

        return "Pattern match type mismatch: expected $expected but got $actual"
    }

    private fun extractBindingName(context: String): String? {
        val prefix = "Type annotation on "
        return if (context.startsWith(prefix)) {
            context.removePrefix(prefix).trim()
        } else null
    }

    private fun extractFieldName(context: String): String? {
        val prefix = "Field access "
        return if (context.startsWith(prefix)) {
            context.removePrefix(prefix).trim()
        } else null
    }

    /**
     * The marker `ExprPerformConstraints` puts on a handler-binding equality so
     * the message can name what failed. Encoded in the context STRING because
     * that is how the branches above already carry a name (`extractBindingName`,
     * `extractFieldName`); a new `ErrorContext` case would have to be threaded
     * through `ConstraintErrorClassifier` as well, for the same result.
     */
    const val HANDLER_BINDING_CONTEXT = "Handler binding "

    /** `Handler binding <performer> <assocType>` -> the two names. */
    private fun extractHandlerBinding(context: String): Pair<String?, String?> {
        val parts = context.removePrefix(HANDLER_BINDING_CONTEXT).trim().split(' ', limit = 2)
        if (parts.size < 2) return null to null
        val performer = parts[0].takeIf { it.isNotBlank() }
        // Either side may carry the leading `'` — an effect instance's keys do,
        // a performer's record fields do not. The user wrote `having 'val`, so
        // that is what the message says, whichever spelling arrived.
        val assoc = parts[1].trim().takeIf { it.isNotBlank() }
            ?.let { if (it.startsWith("'")) it else "'$it" }
        return performer to assoc
    }
}
