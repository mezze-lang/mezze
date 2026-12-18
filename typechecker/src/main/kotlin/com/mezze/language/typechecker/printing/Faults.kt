package com.mezze.language.typechecker.printing

import com.mezze.language.ast.Keywords
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.DiagnosticHints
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
    /** A call passing [extra], which its function does not take: it takes [expected], and the call passes [given]. */
    fun extraCallFields(call: ParsedFunctionCall, name: String?, extra: Collection<String>, expected: Collection<String>, given: Collection<String>): TypeCheckError =
        ArgumentFaults.notTaken(name, extra.toList(), expected, given, call.arguments, call.loc)

    /**
     * A constructor pattern [p] whose record pattern [sub] names [extra], which the constructor's payload does not have:
     * it has [fields], of which [left] the pattern does not name. One name for one is a misspelling, and is worded so.
     */
    fun constructorPatternFields(p: ParsedConstructorPattern, sub: ParsedRecordPattern, extra: List<String>, left: List<String>, fields: Collection<String>): TypeCheckError {
        val c = p.constructor
        val has = fields.joinToString(", ") { "`$it`" }
        val (message, hint) = if (extra.size == 1 && left.size == 1) {
            val bound = sub.entries.first { it.name == extra[0] }.pattern == null
            "`$c` has field `${left[0]}`, not `${extra[0]}`" to
                (if (bound) "write `$c { ${left[0]} }`, or `$c { ${left[0]} = ${extra[0]} }` to name it `${extra[0]}`" else "write `${left[0]}` in place of `${extra[0]}`")
        } else {
            "`$c` has no field${if (extra.size == 1) "" else "s"} ${extra.joinToString(", ") { "`$it`" }}" to
                (if (fields.isEmpty()) "`$c`'s payload has no fields" else "`$c` has $has")
        }
        return TypeCheckError(message, p.loc, errorType = ErrorType.TYPE_MISMATCH, code = ErrorCode.T0205_FIELD_NOT_FOUND, hints = listOf(hint))
    }

    /** A method call that does not pass [missing] of the method's arguments [params]. */
    fun methodMissingArguments(call: ParsedFunctionCall, name: String?, missing: List<String>, params: Collection<String>): TypeCheckError {
        val who = name?.let { "`$it`" } ?: "the method"
        return TypeCheckError(
            "$who needs ${missing.joinToString(", ") { "`$it`" }}, which this call does not give",
            call.arguments.loc, errorType = ErrorType.TYPE_MISMATCH, code = ErrorCode.T0202_RECORD_MISSING_FIELDS,
            hints = listOf("$who takes ${params.joinToString(", ") { "`$it`" }}: pass ${missing.joinToString(", ") { "`$it = …`" }}"),
        )
    }

    /**
     * `Ability.op { … }` passing [extra], which the operation does not take: it takes [params], the call passes [given].
     * Worded as any call's; where the call gives no receiver (`it`), no other name is guessed to be it, and the
     * operation's two forms are named.
     */
    fun staticOperationExtra(call: ParsedFunctionCall, name: String?, extra: Collection<String>, params: Collection<String>, given: Collection<String>): TypeCheckError {
        if (Keywords.IT !in params || Keywords.IT in given) return extraCallFields(call, name, extra, params, given)
        val op = (call.function as? ParsedMemberAccess)?.member ?: return extraCallFields(call, name, extra, params, given)
        val fault = ArgumentFaults.notTaken(name, extra.toList(), params.filter { it != Keywords.IT }, given, call.arguments, call.loc)
        return TypeCheckError(fault.message, fault.loc, errorType = fault.errorType, code = fault.code, hints = fault.hints + receiverHint(name, op, params))
    }

    /** `Ability.op { … }` not passing [missing] of the operation's arguments [params]: the receiver `it` first, it is what the operation works on. */
    fun staticOperationMissing(call: ParsedFunctionCall, name: String?, op: String, missing: List<String>, params: Collection<String>): TypeCheckError {
        if (Keywords.IT !in missing) return methodMissingArguments(call, name, missing, params)
        val who = name?.let { "`$it`" } ?: "the operation"
        return TypeCheckError(
            "$who needs the value it works on, given as `it`, which this call does not give",
            call.arguments.loc, errorType = ErrorType.TYPE_MISMATCH, code = ErrorCode.T0202_RECORD_MISSING_FIELDS,
            hints = listOf(receiverHint(name, op, params)),
        )
    }

    private fun receiverHint(name: String?, op: String, params: Collection<String>): String {
        val rest = params.filter { it != Keywords.IT }.joinToString(", ") { "$it = …" }
        val args = if (rest.isEmpty()) "{}" else "{ $rest }"
        val through = name?.let { "`${it.substringBeforeLast('.')}.$op { it = value${if (rest.isEmpty()) "" else ", $rest"} }`" } ?: "`{ it = value, … }`"
        return "pass the value as `it` ($through), or call the operation on it: `value.$op $args`"
    }

    /**
     * [call] calls a value of type [type], which is no function: named as the call writes it — [name], or the result of
     * another call (`f { … } { … }`) whose function is named [inner] — at the value called.
     */
    fun notAFunction(call: ParsedFunctionCall, name: String?, inner: String?, type: String): TypeCheckError {
        val f = call.function
        val message = when {
            f is ParsedFunctionCall -> "the result of ${inner?.let { "`$it { … }`" } ?: "this call"} is $type, not a function: it cannot be called with another `{ … }`"
            name != null -> "`$name` is $type, not a function: it cannot be called"
            else -> "this is $type, not a function: it cannot be called"
        }
        val hint = if (f is ParsedFunctionCall) "${inner?.let { "`$it`" } ?: "the function"} returns $type; to pass more arguments, give them all in one `{ … }`"
            else "only a function is called with `{ … }`; a value of type $type is used as it is"
        return TypeCheckError(message, f.loc, errorType = ErrorType.TYPE_MISMATCH, code = ErrorCode.T0201_TYPE_MISMATCH, hints = listOf(hint))
    }

    /** An impl gives an associated type as [expected], where its use has already made it [got]. */
    fun associatedType(name: String, expected: MezzeType, got: MezzeType): String {
        val (e, g) = Shown.pair(expected, got)
        return "`$name` must be $e here, but the impl makes it $g"
    }

    /** An impl written for every [name] whose operation only works when it is [fixed]. */
    fun implFixesVariable(opName: String, implLabel: String, name: String, fixed: MezzeType, opLoc: Loc?): TypeCheckError = TypeCheckError(
        "Operation '$opName' in $implLabel only works when '$name is " +
            "${prettyPrintType(fixed)}, but the impl is written for every '$name. " +
            "Its operations must work for all of them.",
        opLoc,
        code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
        hints = listOf(
            "write the impl for the type the body needs, or change the body so it " +
                "does not depend on what '$name is",
        ),
    )

    /** An impl written for every [other] and [name] whose operation only works when the two are one type. */
    fun implJoinsVariables(opName: String, implLabel: String, other: String, name: String, opLoc: Loc?): TypeCheckError = TypeCheckError(
        "Operation '$opName' in $implLabel only works when '$other and '$name are " +
            "the same type, but the impl is written for every '$other and '$name.",
        opLoc,
        code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
        hints = listOf("use one variable in the impl's header if the two must agree"),
    )

    /** A fault in an ability impl's operation [opName]: the body is typed alone and its first fault reported so. */
    fun inAbilityOperation(ability: String, opName: String, message: String, opLoc: Loc?): TypeCheckError = TypeCheckError(
        "in `$opName` of the `$ability` impl: $message",
        opLoc,
        code = ErrorCode.T0201_TYPE_MISMATCH,
    )

    /** A fault in performer [performer]'s operation [opName], at [loc]: its own code and hints kept. */
    fun inPerformerOperation(performer: String, opName: String, message: String, loc: Loc?, code: ErrorCode, hints: List<String>): TypeCheckError = TypeCheckError(
        "in `$opName` of `$performer`: $message",
        loc,
        code = code,
        hints = hints,
    )

    /** A name nothing defines, in [label]'s operation [opName]: an operation's body is typed alone and the name reported so. */
    fun undefinedInOperation(label: String, opName: String, name: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "in `$opName` of ${label.replace(Regex("'([^']+)'"), "`$1`")}: nothing named `$name` is defined here",
        loc,
        code = ErrorCode.V0702_UNDEFINED_VARIABLE,
    )

    /** `receiver.member` where nothing defines [receiver]: an ability or an effect misspelled, as like as not. */
    fun undefinedReceiver(expr: ParsedMemberAccess, receiver: String, abilityNames: Set<String>, effectNames: Set<String>): TypeCheckError {
        fun closest(c: Set<String>) = if (c.isEmpty()) null else com.mezze.language.typechecker.util.StringDistance.findSimilar(receiver, c.toList(), 3, maxResults = 1).firstOrNull()
        val similarAbility = closest(abilityNames)
        val similarEffect = closest(effectNames)
        val similarBuiltIn = closest(com.mezze.language.typechecker.abilities.BuiltInAbilities.getAllAbilityNames())
        // The candidate NAME, kept apart from the sentence about it — the sentence is for a reader and the name is what a tool applies.
        val candidate = similarAbility ?: similarEffect ?: similarBuiltIn
        val suggestion = when {
            similarAbility != null -> " Did you mean ability '$similarAbility'?"
            similarEffect != null -> " Did you mean effect '$similarEffect'?"
            similarBuiltIn != null -> " Did you mean built-in ability '$similarBuiltIn'?"
            else -> ""
        }
        return TypeCheckError(
            message = "'$receiver' is not defined. Cannot access method '${expr.member}' on undefined ability or effect.$suggestion",
            loc = expr.loc,
            errorType = ErrorType.UNDEFINED_VARIABLE,
            code = ErrorCode.V0702_UNDEFINED_VARIABLE,
            // The RECEIVER's span, not the whole expression's: the name to replace is `Foo` in `Foo.bar`.
            fixHints = candidate?.let { listOf(FixHint.Rename(expr.receiver.loc, listOf(it))) }.orEmpty(),
        )
    }

    /** A closed record pattern over a record with more fields than it names. */
    fun nonExhaustiveRecordPatternMessage(uncovered: Collection<String>, named: Collection<String>): String {
        val left = uncovered.sorted()
        // The pattern as it would be written to ignore them: what it names, then `...`.
        val open = (named + "...").joinToString(", ")
        val all = (named + left).joinToString(", ")
        return "Non-exhaustive record pattern: missing field${if (left.size > 1) "s" else ""} ${left.joinToString(", ") { "`$it`" }}. " +
            "Name ${if (left.size > 1) "them" else "it"} (`{ $all }`), or write `{ $open }` to ignore the fields left out."
    }

    /**
     * Constructor [constructor] built with [given] fields where its payload has exactly [expected]; [value] is the record
     * written after it, where the field to remove is.
     */
    fun variantConstructorArity(constructor: String, expected: Set<String>, given: Set<String>, loc: Loc?, value: ParsedRecordLit? = null): TypeCheckError? {
        val takes = "`$constructor` takes ${expected.sorted().joinToString(", ") { "`$it`" }.ifEmpty { "no fields" }}"
        val extra = given - expected
        if (extra.isNotEmpty()) {
            val first = extra.sorted().first()
            val at = (value?.entries?.firstOrNull { it is ParsedRecordEntry.Field && it.name in extra } as? ParsedRecordEntry.Field)?.loc
            val missing = expected - given
            val near = if (extra.size == 1 && missing.size == 1) missing.single() else null
            return TypeCheckError(
                message = if (near != null) "`$constructor` has field `$near`, not `$first`"
                    else "`$constructor` has no field${if (extra.size == 1) "" else "s"} ${extra.sorted().joinToString(", ") { "`$it`" }}",
                loc = at ?: loc,
                errorType = ErrorType.TYPE_MISMATCH,
                code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
                hints = listOf(if (near != null) "write `$near` in place of `$first`" else "$takes: remove ${extra.sorted().joinToString(", ") { "`$it`" }}"),
            )
        }
        val missing = expected - given
        if (missing.isNotEmpty()) return TypeCheckError(
            message = "`$constructor` needs ${missing.sorted().joinToString(", ") { "`$it`" }}, which this does not give",
            loc = loc,
            errorType = ErrorType.MISSING_FIELD,
            code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
            hints = listOf("$takes: add ${missing.sorted().joinToString(", ") { "`$it = …`" }}"),
        )
        return null
    }

    /** An inherent operation's body names the receiver `it` without taking it. */
    fun undeclaredReceiver(opName: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$opName` uses `it`, the value it is called on, but does not take it as a parameter",
        loc,
        code = ErrorCode.V0702_UNDEFINED_VARIABLE,
        hints = listOf("`it` is the value a method is called on, and is named among its parameters: write `$opName = { it } -> …` in place of `$opName = {} -> …`"),
    )

    /** `scope` named in a performer's operation [opName] where no scope is: why depends on where. */
    fun scopeUnavailable(opName: String, initializing: Boolean, scoped: Boolean, loc: Loc?): TypeCheckError = TypeCheckError(
        when {
            initializing -> "The 'scope' variable is not available in initialize_scope. " +
                "The scope is being created here and will only be available in operations and finalize_scope."
            !scoped -> "The 'scope' variable is not available because this impl does not define initialize_scope. " +
                "Add 'initialize_scope = {} -> { ... }' to create a scope."
            else -> "Undefined variable 'scope' in operation '$opName'."
        },
        loc,
        code = ErrorCode.V0702_UNDEFINED_VARIABLE,
    )

    /** [binding]'s annotation writes [variable] where its body needs [fixed]: the body works for that type only. */
    fun annotationVariableFixed(binding: String, variable: String, fixed: MezzeType, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$binding`'s annotation says `$variable` (any type), but its body only works for ${Shown.type(fixed)}",
        loc,
        code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
        hints = listOf("write ${Shown.type(fixed)} in place of `$variable` in the annotation, or change the body so it works for every type"),
    )

    /** [binding]'s annotation writes [first] and [second] where its body needs one type for both. */
    fun annotationVariablesJoined(binding: String, first: String, second: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$binding`'s annotation lets `$first` and `$second` be different types, but its body needs them to be one",
        loc,
        code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
        hints = listOf("give the two positions the same variable in the annotation if they must match, or change the body so they stay independent"),
    )

    /** Constructor [constructor] used on [type], which is no variant. */
    fun conditionNotBool(type: MezzeType): String =
        "The `if` condition must be Bool, but this is ${prettyPrintType(type)}."

    fun constructorOnNonVariant(constructor: String, type: MezzeType): String =
        "`$constructor` is not a case of ${Shown.type(type)}, which is not a variant"

    fun duplicateField(entry: ParsedRecordEntry.Field): TypeCheckError = TypeCheckError(
        message = "`${entry.name}` is given twice in this record",
        loc = entry.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0304_DUPLICATE_RECORD_FIELD,
        fixHints = listOf(FixHint.RemoveRange(entry.loc, "Remove duplicate field `${entry.name}`")),
    )

    /** A field read off a record known not to have it; [fieldNames] are the ones it has, or — when [isOpen] — the ones it writes. */
    fun fieldNotFound(
        expr: ParsedMemberAccess,
        fieldNames: Set<String>,
        isOpen: Boolean,
        /** The type it was read off, when known: a method of its that an impl failed to give it is why. */
        receiver: MezzeType? = null,
    ): TypeCheckError {
        val suggestion = Methods.meant(expr.member, fieldNames)
        val didYouMean = if (suggestion != null) " — did you mean `$suggestion`?" else ""
        val has = fieldNames.joinToString(", ") { "`$it`" }.ifEmpty { "no fields" }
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
            "availableFields" to fieldNames.toList(),
            com.mezze.language.typechecker.module.FailedDeclarations.MISSING_IMPL to
                com.mezze.language.typechecker.module.MissingImpl.of(null, receiver, method = expr.member),
        )
        return if (!isOpen) TypeCheckError(
            message = "this record has no field `${expr.member}`$didYouMean",
            loc = expr.loc,
            hints = listOf("its fields are $has"),
            errorType = ErrorType.MISSING_FIELD,
            metadata = metadata,
            code = ErrorCode.T0205_FIELD_NOT_FOUND,
            fixHints = renameHints,
        ) else TypeCheckError(
            message = "this record is not known to have a field `${expr.member}`$didYouMean",
            loc = expr.loc,
            hints = listOf("its type only says it has $has"),
            errorType = ErrorType.MISSING_FIELD,
            metadata = metadata,
            code = ErrorCode.T0303_OPEN_RECORD_FIELD_MISSING,
            fixHints = renameHints,
        )
    }

    /** A callback naming [extra], fields its open parameter type does not guarantee ([guaranteed] are all it does). */
    fun callbackNeedsUnguaranteed(lambda: ParsedLambda, extra: List<String>, guaranteed: Set<String>): TypeCheckError {
        val shown = guaranteed.sorted().joinToString(", ")
        return TypeCheckError(
            message = "This callback needs ${extra.joinToString(", ") { "`$it`" }}, but its type only guarantees " +
                "${guaranteed.sorted().joinToString(", ") { "`$it`" }.ifEmpty { "no fields" }}: the caller may pass just those. " +
                "Use only the guaranteed fields and end with `...`: `{ ${if (shown.isEmpty()) "" else "$shown, "}... }`.",
            loc = lambda.loc,
            errorType = ErrorType.TYPE_MISMATCH,
            code = ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH,
        )
    }

    /** A callback handed to a call whose parameter type is open, its closed pattern naming [names]: it must say "maybe more". */
    fun callbackClosedAgainstOpen(lambda: ParsedLambda, names: List<String>, guaranteed: Set<String>): TypeCheckError {
        val shown = guaranteed.sorted().joinToString(", ")
        return TypeCheckError(
            message = "This callback may receive more fields than it names — its type is open " +
                "(`{ ${if (shown.isEmpty()) "" else "$shown, "}... }`). Say so with `...`: " +
                "`{ ${names.joinToString(", ").let { if (it.isEmpty()) "" else "$it, " }}... }`.",
            loc = lambda.loc,
            errorType = ErrorType.TYPE_MISMATCH,
            code = ErrorCode.T0211_CALLBACK_PARAM_NAMES_MISMATCH,
        )
    }

    /** A `let` binding [name] where this function's parameter or an earlier `let` of the same block already binds it. */
    fun shadowedInScope(name: String, loc: com.mezze.language.parsedast.Loc): TypeCheckError = TypeCheckError(
        message = "'$name' is already bound in this scope. This `let` " +
            "silently overwrites the earlier binding (a parameter or an " +
            "earlier `let` in the same block). Rename one of them.",
        loc = loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0306_SHADOWED_BINDING_IN_SCOPE,
    )

    /** A case's pattern binding each of [dupes] more than once. */
    fun nonLinearPattern(dupes: Collection<String>, loc: com.mezze.language.parsedast.Loc): TypeCheckError = TypeCheckError(
        "Pattern binds the same variable more than once: ${dupes.joinToString(", ")}. " +
            "Each binding in a pattern must use a distinct name (use `_` to ignore a value).",
        loc,
        code = ErrorCode.V0606_NON_LINEAR_PATTERN,
        hints = listOf("rename one of the duplicate bindings, or use `_` for the one you don't need"),
    )

    /** [ability] needed, in the function bound as [name], at a type one of its operations produces and the function's own type does not mention. */
    fun abilityAtUnmentionedType(ability: String, name: String, loc: com.mezze.language.parsedast.Loc?): TypeCheckError = TypeCheckError(
        "`$name` uses `$ability` at a type its own type never mentions, so nothing can choose which `$ability` impl it means",
        loc,
        code = ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE,
        hints = listOf(
            "use the value at a known type (`let x: Int = …`), or return it so the caller's use fixes its type",
        ),
    )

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
        message = "a spread can only change the fields its record has, and it has no `${entry.name}`" +
            (Methods.meant(entry.name, available)?.let { " — did you mean `$it`?" } ?: ""),
        loc = entry.loc,
        hints = listOf("its fields are ${available.joinToString(", ") { "`$it`" }}; to add a field, build a new record without the spread"),
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0203_RECORD_EXTRA_FIELDS,
        fixHints = listOf(
            FixHint.RemoveRange(entry.loc, "Remove field `${entry.name}`")
        ),
    )

    /** An impl of [ability] whose operation [op] binds `it` where the ability's declaration of it has no `it`. */
    fun implBindsUndeclaredReceiver(ability: String, op: String, loc: com.mezze.language.parsedast.Loc?): TypeCheckError = TypeCheckError(
        message = "`$op` binds `it`, which the ability does not declare: '$ability.$op' takes no receiver, " +
            "so there is no value for `it` to be when it is called.",
        loc = loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0201_TYPE_MISMATCH,
        hints = listOf(
            "remove `it` from the operation's parameters",
            "or declare the receiver in the ability: `$op: { it: 'a, … } -> …`",
        ),
    )

    fun spreadOfNonRecord(entry: ParsedRecordEntry.Spread, type: MezzeType): TypeCheckError = TypeCheckError(
        message = "only a record can be spread, but this is ${Shown.type(type)}",
        loc = entry.expr.loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.V0708_SPREAD_ONLY_RECORD_FORBIDDEN,
    )

    /** A callback handed to [functionName] performs [escaping], which neither its slot's row nor the function's closed row — [calleeNames] — names. */
    fun callbackEscapes(call: ParsedFunctionCall, escaping: Collection<String>, calleeNames: Collection<String>): TypeCheckError {
        val shown = escaping.sorted().joinToString(", ")
        val functionName = (call.function as? ParsedIdentifier)?.localName
        return TypeCheckError(
            "This callback performs <$shown>, and ${functionName?.let { "`$it`" } ?: "the function"} " +
                "calls it without carrying those effects: its row is " +
                "<${calleeNames.sorted().joinToString(", ")}>, which is closed. The callback's " +
                "`...` has to go somewhere — a caller would perform <$shown> through a type that " +
                "never mentions it.",
            call.loc,
            code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
            hints = listOf(
                "let the row flow out: declare the result `<${(calleeNames.sorted() + "...").joinToString(", ")}>`",
                "or name the effect there: `<${(calleeNames + escaping).sorted().joinToString(", ")}>`",
                "or, if that function handles it, say so with `*`",
            ),
        )
    }

    /** A newtype's constructor used where the module that declares it does not export it. */
    fun newtypeConstructorPrivate(typeName: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "Cannot construct newtype '$typeName' — its constructor is private to the defining module. " +
            "Use the module's public API instead.",
        loc = loc,
        errorType = ErrorType.MISSING_FIELD,
        code = ErrorCode.M0803_NOT_EXPORTED,
        hints = listOf(DiagnosticHints.NEWTYPE_CONSTRUCTOR_NOT_EXPORTED),
    )

    /** A newtype taken apart where the module that declares it does not export its constructor. */
    fun newtypeDestructurePrivate(typeName: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "Cannot destructure newtype '$typeName' — its constructor is private to the defining module. " +
            "Use the module's public API to unwrap (or check whether one exists).",
        loc = loc,
        errorType = ErrorType.MISSING_FIELD,
        code = ErrorCode.M0803_NOT_EXPORTED,
        hints = listOf(DiagnosticHints.NEWTYPE_CONSTRUCTOR_NOT_EXPORTED),
    )

    /** A newtype built with a record after its name, as a variant's constructor is. */
    /** A native call whose type no declaration fixes: [shown] is what its use made of it. */
    fun untypedNative(native: String, shown: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "The native `$native` has no declared type (its use gives it `$shown`); give it a typed wrapper " +
            "`let f: { … } -> T = { … } -> $native { … }`, or call it from an operation whose signature declares it.",
        loc,
        code = ErrorCode.T0218_UNTYPED_NATIVE,
    )

    /** `recv.m {}` where [method] is an inherent method of other types only. */
    /**
     * `Performer.op { … }`: a performer is no value whose operations can be called. Its operations run when the effect
     * it handles is performed, through the effect's name, under `perform Performer in …`.
     */
    fun operationThroughPerformer(access: ParsedMemberAccess, performer: String, effect: String, args: ParsedExpr?): TypeCheckError {
        fun shown(e: ParsedExpr?): String = when (e) {
            is ParsedStringLit -> if (e.parts.all { it is ParsedStringPart.Literal }) "\"" + e.parts.joinToString("") { (it as ParsedStringPart.Literal).value } + "\"" else "…"
            is ParsedIntLit -> e.value.toString()
            is ParsedIdentifier -> if (e.qualifier == null) e.localName else "…"
            else -> "…"
        }
        val written = when (args) {
            is ParsedRecordLit -> if (args.entries.isEmpty()) "{}" else args.entries.joinToString(", ", "{ ", " }") { en ->
                when (en) {
                    is ParsedRecordEntry.Field -> if (en.value == null) en.name else "${en.name} = ${shown(en.value)}"
                    else -> "…"
                }
            }
            else -> "{ … }"
        }
        val call = "$effect.${access.member} $written"
        return TypeCheckError(
            message = "'$performer' is a performer, not a value: its operations cannot be called. " +
                "An effect's operation is performed through the effect's name — `$call` — and '$performer' " +
                "handles it where the call runs under `perform $performer in …`.",
            loc = access.loc,
            errorType = ErrorType.GENERAL,
            code = ErrorCode.T0209_ABILITY_AS_VALUE,
            hints = listOf("write `$call`, and handle it with `perform $performer in …`"),
            fixHints = listOf(FixHint.Rename(access.receiver.loc, listOf(effect))),
        )
    }

    /**
     * `Point { … }.method {}` where `impl Point` is for the record alias `Point`: the value is a variant, the tag `Point`
     * carrying a record, and the alias's methods are for the record shape, not for the tag.
     */
    fun aliasMethodOnTag(method: String, tag: String, shown: String, fields: List<String>, loc: Loc?): TypeCheckError {
        val names = fields.joinToString(", ")
        val record = if (fields.isEmpty()) "{ … }" else fields.joinToString(", ", "{ ", " }") { "$it = …" }
        return TypeCheckError(
            message = "'$method' is a method of `impl $tag`, for the record type `$tag`, and this value is the variant `$shown`: " +
                "the tag `$tag` carrying a record, not the record. A tag's payload is reached by matching it.",
            loc = loc,
            code = ErrorCode.T0201_TYPE_MISMATCH,
            hints = listOf(
                "match on the tag to reach the record: `match x is $tag { ${if (fields.isEmpty()) "…" else names} } -> …`",
                "or build the record without the tag: `$record`",
            ),
        )
    }

    /**
     * An ability needed at [shown], a type nothing determines and no caller can supply: T0215. [opName] is a receiver-less
     * operation's, whose implementation the type the call produces would have chosen.
     */
    fun ambiguousAbilityType(abilityName: String, opName: String?, shown: String, loc: Loc?): TypeCheckError {
        // The wording the compiler's own refusal (`abilityOpDictSlot`) and the
        // static-op emit path already use, so one situation reads one way.
        val message = opName?.let {
            "nothing here says what type `$abilityName.$it` produces, so no `$abilityName` impl can be chosen for it"
        } ?: "nothing here says what type `$abilityName` is used at, so no impl of it can be chosen"
        return TypeCheckError(
            message = message,
            loc = loc,
            errorType = ErrorType.CONSTRAINT_VIOLATION,
            code = ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE,
            hints = listOfNotNull(
                "it is used at `$shown`, which neither this function's parameters nor its result mention, so no caller can say either",
                opName?.let { "`$abilityName.$it` takes no receiver: the type the call produces chooses the impl — say it (`let x: <Type> = …`), or give the operation an `it` parameter" }
                    ?: "say the type where the value is used (`let x: <Type> = …`)",
                "or put the type in the function's own type and declare `with $abilityName 'a`, so the caller chooses it",
            ),
        )
    }

    /**
     * The module's expression is a value of [shown], whose use of [abilityName] nothing determines: no impl may be
     * picked for it, and running it needs one. T0215. [opName]: the receiver-less operation the use is, if it is one.
     */
    fun undeterminedValue(abilityName: String, shown: String, loc: Loc?, opName: String? = null): TypeCheckError {
        val base = ambiguousAbilityType(abilityName, opName, shown, loc)
        return TypeCheckError(
            message = base.message,
            loc = loc,
            errorType = ErrorType.CONSTRAINT_VIOLATION,
            code = ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE,
            hints = listOf("use it at a type, so that type chooses the implementation: `let s: Str = <the value>`") + base.hints,
        )
    }

    /** A float literal pattern: equality on floats may not hold where it reads as if it should. */
    fun floatPatternWarning(value: Any, loc: Loc?): String {
        val locationInfo = loc?.let { " at line ${it.startLine}" } ?: ""
        return "Float literal pattern '$value'$locationInfo may not match due to " +
            "floating-point precision issues. Consider using a range check or rounding instead."
    }

    private fun member(message: String, hints: List<String>, fixes: List<FixHint> = emptyList(), called: Boolean = false): TypeCheckError =
        TypeCheckError(message, null, code = if (called) ErrorCode.T0206_METHOD_NOT_FOUND else ErrorCode.T0205_FIELD_NOT_FOUND, hints = hints, fixHints = fixes)

    /** The member [access] names, replaced by [meant] — written `.meant {}` where [call] (a field read that is a method). */
    private fun rename(access: ParsedMemberAccess?, meant: String?, call: Boolean = false): List<FixHint> {
        if (access == null || meant == null) return emptyList()
        val l = access.loc
        val name = Loc(l.file, l.endLine, (l.endCol - access.member.length + 1).coerceAtLeast(1), l.endLine, l.endCol)
        return listOf(FixHint.Suggestion(name, if (call) "$meant {}" else meant, "call `$meant`"))
    }

    /** `.field` on an opaque newtype: the message names the newtype and the unwrap. */
    fun fieldOnNewtype(field: String, newtype: String): TypeCheckError = member(
        "`$newtype` is a newtype, which hides its value: it has no field `$field`",
        listOf("take the value out first: `match x is $newtype.(v) -> v.$field`"),
    )

    /**
     * `.field` (or `.field {}`, [called]) on a variant [shown]: a variant has no fields of its own, its cases' payloads do.
     * [variant] is it with its cases, where known; [methods] the methods it has, for a misspelled one.
     */
    fun fieldOnVariant(field: String, shown: String, variant: com.mezze.language.ast.MezzeType.VariantType?, called: Boolean = false, methods: List<String> = emptyList(), access: ParsedMemberAccess? = null): TypeCheckError {
        val owner = variant?.identity?.displayNameOrNull() ?: shown
        val cases = variant?.constructors.orEmpty()
        // The cases whose payload has the field: the match takes the field out of them.
        val holding = cases.filter { (_, p) -> (p as? com.mezze.language.ast.MezzeType.RecordType)?.fields?.containsKey(field) == true }.keys.sorted()
        val arms = cases.entries.sortedBy { it.key }.joinToString(" ") { (k, p) ->
            val fs = (p as? com.mezze.language.ast.MezzeType.RecordType)?.fields?.keys
            (if (p == null) k else if (fs.isNullOrEmpty()) "$k { … }" else "$k { ${fs.joinToString(", ")} }") + " -> …"
        }
        val shape = if (arms.isEmpty()) "`match x is Case { $field } -> …`" else "`match x is $arms`"
        val meant = if (called || holding.isEmpty()) Methods.meant(field, methods) else null
        val message = when {
            called -> "`$owner` has no method `$field`" + (meant?.let { " — did you mean `$it`?" } ?: "")
            meant != null -> "`$owner` has no field `$field` — did you mean `.$meant {}`?"
            else -> "`$owner` is a variant, so it has no field `$field`"
        }
        val hints = buildList {
            if (holding.isNotEmpty()) add("`$field` is in the payload of ${holding.joinToString(", ") { "`$it`" }}: take it out with a `match`: $shape")
            else add("a variant's values are in its cases: take one out with a `match`: $shape")
            if (called && methods.isNotEmpty()) add("`$owner`'s methods: ${Methods.listed(field, methods)}")
        }
        return member(message, hints, rename(access, meant, !called), called)
    }

    /**
     * `.field` (or `.field {}`, [called]) on a value of [type], no record, variant or newtype: what it is, the method
     * meant where one is near, and its methods. [method]: [field] IS one of its methods, read without being called.
     */
    fun fieldOnNonRecord(field: String, type: com.mezze.language.ast.MezzeType, method: Boolean = false, called: Boolean = false, methods: List<String> = emptyList(), access: ParsedMemberAccess? = null): TypeCheckError {
        val owner = Methods.owner(type)
        val primitive = PrimitiveTypes.toName(type) != null
        if (method) return member("`$field` is a method of `$owner`, not a field: call it `.$field {}`", emptyList(),
            access?.let { listOf(FixHint.Suggestion(it.loc, " {}", "call it", FixHint.Placement.AFTER)) }.orEmpty())
        if (type is com.mezze.language.ast.MezzeType.FunctionType) return member(
            "this is a function, so it has no field `$field`",
            listOf("call it first, then read the field off the result: `f { … }.$field`"),
        )
        val meant = Methods.meant(field, methods)
        val message = "`$owner` has no ${if (called) "method" else "field"} `$field`" +
            (meant?.let { if (called) " — did you mean `$it`?" else " — did you mean `.$it {}`?" } ?: "")
        val hints = buildList {
            if (!called && primitive) add("`$owner` is a primitive type: it has no fields, only methods")
            if (methods.isNotEmpty()) add("`$owner`'s methods: ${Methods.listed(field, methods)}")
        }
        return member(message, hints, rename(access, meant, !called), called)
    }

    /** An inherent method called on a receiver whose type nothing determined: no impl can be chosen. */
    fun undeterminedReceiver(method: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "nothing here says what type the value `.$method {}` is called on is, so its `$method` cannot be chosen",
        loc,
        code = ErrorCode.T0206_METHOD_NOT_FOUND,
        hints = listOf("annotate the value, e.g. `{ xs: [Int] } -> xs.$method { … }`, or call `$method` on a value whose type is known"),
        metadata = mapOf(com.mezze.language.typechecker.TypeChecker.TypeCheckError.SUBJECT_TYPE_UNKNOWN to true),
    )

    /** Whether a type as printed is a function's: `->` after its parameter record, not inside it. */
    private fun isFunction(shown: String): Boolean {
        val t = shown.trim()
        if (!t.startsWith("{")) return false
        var depth = 0
        for ((i, c) in t.withIndex()) {
            if (c == '{') depth++
            if (c == '}' && --depth == 0) return t.substring(i + 1).trimStart().let { it.startsWith("->") || it.startsWith("with ") }
        }
        return false
    }

    fun noInherentMethod(method: String, receiver: String, targets: List<String>, loc: Loc?): TypeCheckError = TypeCheckError(
        when {
            // A type the solver holds with variables in it is named by what it is.
            isFunction(receiver) -> "this function has no method `$method`"
            receiver.trimStart().startsWith("{") -> "this record has no method `$method`"
            else -> "`$receiver` has no method `$method`"
        },
        loc,
        code = ErrorCode.T0206_METHOD_NOT_FOUND,
        hints = listOf("`$method` is a method of ${targets.distinct().joinToString(", ") { "`$it`" }}"),
    )

    /** `perform H in body` where the body performs no effect at all: the handler for [effect] can never fire. */
    /** A `perform` of a scoped performer that yields a function: the function would carry handlers whose scope is torn down. */
    fun scopedHandlerEscapes(performerName: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "This `perform $performerName` yields a function, and " +
            "`$performerName` is scoped — it declares `initialize_scope`, so " +
            "`finalize_scope` tears its `scope` down when the block exits.\n" +
            "The returned function carries these handlers, so calling it later " +
            "runs `$performerName`'s operations against a finalized scope.\n" +
            "Call it inside the block, or return its RESULT rather than the " +
            "function itself.",
        loc = loc,
        code = ErrorCode.V0511_SCOPED_HANDLER_ESCAPES,
    )

    fun handlerUnnecessary(handlerName: String, effectName: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "Handler '$handlerName' handles '$effectName', but the `perform` " +
            "body performs no effect — so the handler can never fire.",
        loc = loc,
        errorType = ErrorType.CONSTRAINT_VIOLATION,
        code = ErrorCode.V0510_HANDLER_UNNECESSARY,
        // Three hints, not four. The rule comes first because every other line is an instance of it; then the ONE
        // shape that surprises people (a call bound to a variable has already left the body); then the deferral idiom
        // for when the call genuinely cannot move. A hint to handle a different effect cannot help: this fires only
        // when the body performs NO effect at all, so no handler would fire, whichever effect it named.
        hints = listOf(
            "`perform` handles effects performed INSIDE its body, and nothing else — " +
                "put the call that performs '$effectName' in it: " +
                "`perform $handlerName in <that call>`.",
            "a call bound to a variable has already left the body: after " +
                "`let x = <call>`, the effect rose to the enclosing function and the " +
                "`perform` never sees it. Move the call in, or widen the body: " +
                "`perform $handlerName in do …`.",
            "if the call cannot move, defer it — `let x = {} -> <call>`, then " +
                "`perform $handlerName in x {}` performs it inside the body.",
        ),
    )

    /** W0401: a handler beside others whose effect nothing in the `perform` body performs. */
    fun unusedHandler(performerName: String, effectName: String): String =
        "Handler '$performerName' handles '$effectName', but nothing in " +
            "the `perform` body performs a '$effectName' operation — the handler never fires. " +
            "Remove '$performerName' from the `perform` list."

    fun newtypeBuiltAsVariant(constructor: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "Newtype '$constructor' is not a record. Construct with '$constructor.(...)' — e.g., $constructor.(<value>). Field-record construction was replaced with the .() syntax.",
        loc = loc,
        errorType = ErrorType.TYPE_MISMATCH,
        code = ErrorCode.T0212_NOT_A_NEWTYPE,
    )

    /** `X.(v)` where [typeName] names no newtype: what it does name says what was meant. */
    fun notANewtype(typeName: String, isAbility: Boolean, isEffect: Boolean, definition: ParsedTypeDef?, loc: Loc?): TypeCheckError {
        val variantDecl = definition as? ParsedVariantDef
        val recordDecl = definition as? ParsedRecordDef
        val aliasDecl = definition as? ParsedTypeAliasDef
        val message = when {
            isAbility ->
                "'${typeName}' is an ability, not a newtype. Did you mean an ability method like '${typeName}.<method> { ... }' or a constraint like 'with ${typeName} 'a'?"
            isEffect ->
                "'${typeName}' is an effect, not a newtype. Did you mean 'perform ${typeName} in do { ... }' or an effect op call like '${typeName}.<op> { ... }'?"
            variantDecl != null ->
                "`$typeName` is a variant type, not a newtype: build one of its cases, " +
                    variantDecl.constructors.joinToString(", ") { "`${it.name}`" } + ", not `$typeName.(…)`"
            recordDecl != null ->
                "`$typeName` is a record type, not a newtype: build it as a record, `{ " +
                    recordDecl.fields.joinToString(", ") { "${it.name} = …" } + " }`, not `$typeName.(…)`"
            aliasDecl != null ->
                "'${typeName}' is a transparent type alias, not a newtype. Just construct the aliased type directly — the value is interchangeable. If you want a distinct nominal type, declare `newtype ${typeName} = ...` instead of `type`."
            typeName in PrimitiveTypes.allNames ->
                "'${typeName}' is a primitive type, not a newtype. Only newtypes can be constructed with '.(...)'. If you meant a module function, use '${typeName.lowercase()}::<function> { ... }'."
            typeName.firstOrNull()?.isLowerCase() == true ->
                "'${typeName}' starts with a lowercase letter, so it's a value or module — not a type. " +
                "`X.(y)` is newtype construction and only works when X is an uppercase type name. " +
                "Did you mean a module call `${typeName}::<function> { ... }` or an inherent method call `${typeName}.<method> { ... }`?"
            else -> "Unknown type '${typeName}'. Did you forget to import it?"
        }
        return TypeCheckError(
            message = message,
            loc = loc,
            errorType = ErrorType.UNDEFINED_VARIABLE,
            code = ErrorCode.T0212_NOT_A_NEWTYPE,
        )
    }

    /** A performer for an effect nothing in scope declares. */
    fun effectNotDefined(key: String, name: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$key` is not defined here: no effect or ability of that name is declared or imported",
        loc, code = ErrorCode.V0505_EFFECT_NOT_DEFINED,
        hints = listOf("declare `effect $name { ... }` or import it with `use module::$name`"),
    )

    /** A performer with one of the two scope hooks: the one it has says which is missing. */
    fun scopeHookAlone(initialize: ParsedPerformerOp?, finalize: ParsedPerformerOp?): TypeCheckError = TypeCheckError(
        if (initialize != null) "initialize_scope requires finalize_scope for resource safety. " +
            "Add 'finalize_scope = {} -> {}' to clean up resources when the perform block exits."
        else "finalize_scope requires initialize_scope. Add initialize_scope to create the scope that finalize_scope cleans up.",
        (initialize ?: finalize)?.loc, code = ErrorCode.V0506_SCOPED_EFFECT_INIT_FINALIZE_REQUIRED,
        hints = listOf("scoped effects need both `initialize_scope` and `finalize_scope` operations"),
    )

    /** A performer's operation binding other parameters than its effect declares. */
    fun performerOpParams(performer: String, op: String, effect: String, declared: Set<String>, bound: Set<String>, loc: Loc?): TypeCheckError {
        val missing = (declared - bound).sorted()
        val unexpected = (bound - declared).sorted()
        val detail = buildList {
            if (missing.isNotEmpty()) add("does not bind " + missing.joinToString(", ") { "`$it`" })
            if (unexpected.isNotEmpty()) add("binds " + unexpected.joinToString(", ") { "`$it`" } + ", which the operation does not declare")
        }.joinToString("; ")
        return TypeCheckError(
            "Effect impl '$performer' operation '$op' destructures the wrong parameters: it $detail.\n" +
                "The operation declares " + declared.sorted().joinToString(", ") { "`$it`" } + " (from effect '$effect'). " +
                "Parameter names and types must match exactly.",
            loc, code = ErrorCode.T0201_TYPE_MISMATCH,
        )
    }

    /** A performer's operation writing a closed group of constructors that is not its declaration's, at the top or in a field. */
    fun performerOpConstructors(performer: String, op: String, effect: String, mine: MezzeType, theirs: MezzeType, what: String, loc: Loc?): TypeCheckError? {
        fun disagree(a: MezzeType, b: MezzeType): Pair<Set<String>, Set<String>>? {
            if (a is MezzeType.VariantType && b is MezzeType.VariantType && a.rowVar == null && b.rowVar == null && a.constructors.keys != b.constructors.keys) {
                return a.constructors.keys to b.constructors.keys
            }
            if (a is MezzeType.RecordType && b is MezzeType.RecordType) for ((n, x) in a.fields) disagree(x, b.fields[n] ?: continue)?.let { return it }
            return null
        }
        val (has, declares) = disagree(mine, theirs) ?: return null
        return TypeCheckError(
            "Effect impl '$performer' operation '$op' declares a $what with a different constructor set than the operation: " +
                "impl has " + has.sorted().joinToString(", ") { "`$it`" } + ", the operation declares " +
                declares.sorted().joinToString(", ") { "`$it`" } + " (from effect '$effect').\n" +
                "An operation's data types must match exactly — a caller only ever sees the operation's declaration.",
            loc, code = ErrorCode.T0201_TYPE_MISMATCH,
        )
    }

    /** A performer's operation writing a parameter or result type that is not its declaration's. */
    fun performerOpSignature(performer: String, op: String, effect: String, expected: String, written: String, result: Boolean, loc: Loc?): TypeCheckError =
        if (result) TypeCheckError(
            "Effect impl '$performer' operation '$op' has wrong return type: expected $expected (from effect '$effect'), but impl declares $written.",
            loc, code = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH,
            hints = listOf(com.mezze.language.parsedast.diagnostics.DiagnosticHints.ANNOTATION_VS_BODY),
        ) else TypeCheckError(
            "Effect impl '$performer' operation '$op' has wrong parameter type: expected $expected (from effect '$effect'), " +
                "but impl declares $written. Parameter names and types must match exactly.",
            loc, code = ErrorCode.T0201_TYPE_MISMATCH,
        )

    /** A performer's operation whose written row names the effect the performer handles. */
    fun performerRequiresOwnEffect(performer: String, op: String, effect: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "Effect impl '$performer' operation '$op' cannot require the same effect '$effect' it is implementing. " +
            "The impl should handle the effect, not propagate it. " +
            "Either remove '$effect' from the effect annotation or transform it to a different effect.",
        loc, code = ErrorCode.V0504_HERMETIC_EFFECT_CONFLICT,
    )

    /** An operation [access] names that its effect or ability does not declare. */
    fun operationNotFound(access: ParsedMemberAccess, what: String, owner: String, plural: String, available: Collection<String>): TypeCheckError {
        val suggestion = Methods.meant(access.member, available)
        val didYouMean = if (suggestion != null) " — did you mean `$suggestion`?" else ""
        return TypeCheckError(
            message = "${owner.replace(Regex("'([^']+)'"), "`$1`")} has no ${what.lowercase()} `${access.member}`$didYouMean",
            loc = access.loc, errorType = ErrorType.MISSING_FIELD, code = ErrorCode.T0206_METHOD_NOT_FOUND,
            hints = listOf("its $plural are ${available.joinToString(", ") { "`$it`" }}"),
            fixHints = suggestion?.let { listOf(FixHint.Rename(access.loc, listOf(it))) }.orEmpty(),
        )
    }

    /** A handler whose `perform` wraps another `perform` that takes the same effect, with nothing between the two. */
    fun handlerBackToBack(outer: String, inner: String, effect: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "Handler '$outer' handles '$effect', but the `perform` it wraps installs '$inner' for the same effect with nothing in between — " +
            "the inner one takes every operation, so '$outer' can never fire.",
        loc = loc, errorType = ErrorType.CONSTRAINT_VIOLATION, code = ErrorCode.V0507_HANDLER_DUPLICATE,
        hints = listOf(
            "keep whichever of '$outer' / '$inner' you meant, and delete the other.",
            "to let both matter, put the code they each handle between them: `perform $outer in do … perform $inner in …`.",
        ),
    )

    /** A performer that declares parameters, installed with none. */
    fun performerNeedsParams(performer: String, fields: Collection<String>, loc: Loc?): TypeCheckError = TypeCheckError(
        "Performer '$performer' needs " + fields.sorted().joinToString(", ") { "'$it'" } + ", but this `perform` supplies none.\n" +
            "Give them at the handler: `perform $performer { ${fields.sorted().joinToString(", ") { "$it = …" }} } in …`",
        loc, code = ErrorCode.T0201_TYPE_MISMATCH,
    )

    /** An impl of an ability nothing in scope declares. */
    fun abilityNotDefined(name: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "no ability named `$name` is declared or imported here", loc, code = ErrorCode.V0401_ABILITY_NOT_DEFINED,
        hints = listOf("declare `ability $name for 'a where { … }`, or import it with `use <module>::{ $name }`"),
    )

    /**
     * An impl operation's body against the row its ability declares for it: [declared] null for one declared pure,
     * [open] for a row written `<E, ...>` — then [names] are the effects it must perform and does not, else those it
     * performs beyond what is declared.
     */
    fun implOpEffects(op: String, ability: String, declared: Set<String>?, open: Boolean, names: Set<String>, loc: Loc?): TypeCheckError = TypeCheckError(
        when {
            declared == null -> "Operation '$op' in ability '$ability' is declared pure (no effect annotation), " +
                "but the impl body uses effects: ${names.sorted().joinToString(", ")}. " +
                "Either remove the effectful calls from the impl body, or add an effect annotation to the ability operation."
            open -> "Operation '$op' in ability '$ability' declares effects <${declared.sorted().joinToString(", ")}, ...>, " +
                "but the impl body is missing: ${names.sorted().joinToString(", ")}. The impl must at least use the declared effects."
            else -> "Operation '$op' in ability '$ability' declares effects <${declared.sorted().joinToString(", ")}>, " +
                "but the impl body also uses: ${names.sorted().joinToString(", ")}. " +
                "Either add the extra effects to the ability operation's annotation, or handle them within the impl body."
        },
        loc, code = ErrorCode.V0421_IMPL_EFFECT_MISMATCH,
    )

    /** A written impl of an ability the compiler derives for [receiver]; [itself] false for a `Hash` beside a derived `Eq`. */
    fun implOfDerived(ability: String, receiver: String, itself: Boolean, loc: Loc?): TypeCheckError = TypeCheckError(
        if (itself) "Duplicate ability impl: `$ability` is derived by the compiler for `$receiver`, so it is " +
            "already implemented — a hand-written impl is a second instance for the same type."
        else "`Hash` cannot be hand-written for `$receiver`: its `Eq` is the compiler-derived structural one, and a custom hash paired " +
            "with a structural equality breaks the invariant every hash container relies on — two values that compare equal would " +
            "hash apart and both be kept. Write `Eq` and `Hash` together, or neither.",
        loc, code = ErrorCode.V0407_OVERLAPPING_INSTANCE,
    )

    /** A written `Eq` for a type with no written `Hash` beside it. */
    fun eqWithoutHash(shown: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$shown` writes its own `Eq` but not a `Hash`. They are one decision: a hash container buckets by `hash` and compares by `eq`, " +
            "so a custom equality left with the derived structural hash means two values that ARE equal hash apart, never meet, " +
            "and are both kept. Add an `impl Hash for $shown` whose `hash` agrees with this `Eq`.",
        loc, code = ErrorCode.V0425_EQ_WITHOUT_HASH,
    )

    /**
     * A constructor used with a payload where it has none, or without where it has one ([has]): built so ([pattern]
     * false) or matched so. [owner] is the type that declares it and [fields] its payload's, where known.
     */
    fun constructorPayload(constructor: String, owner: String?, has: Boolean, fields: List<String>?, pattern: Boolean, loc: Loc?): TypeCheckError = when {
        pattern && has -> TypeCheckError(
            "Constructor '$constructor' has a payload that must be destructured. Use '$constructor { ... }' to match the payload.",
            loc, code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
        )
        pattern -> TypeCheckError(
            "Constructor '$constructor' does not have a payload. Remove the pattern '{ ... }' after '$constructor' since it's a unit variant.",
            loc, code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
        )
        has -> TypeCheckError(
            "Constructor '$constructor'${owner?.let { " from type '$it'" } ?: ""} requires a payload. " +
                "Use '$constructor { ${fields?.joinToString(", ") ?: "..."} }' instead of bare '$constructor'.",
            loc, code = ErrorCode.T0204_VARIANT_CONSTRUCTOR_ARITY,
        )
        else -> TypeCheckError(
            "Constructor '$constructor'${owner?.let { " from type '$it'" } ?: ""} does not take a payload. Use '$constructor' without '{ ... }'.",
            loc, code = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD,
        )
    }

    /** A record literal with more than one spread. */
    fun twoSpreads(count: Int, loc: Loc?): TypeCheckError = TypeCheckError(
        "A record may spread at most one source, but this one spreads $count. A spread carries its source's name and its open " +
            "tail, so two sources have no single answer for either.",
        loc, code = ErrorCode.T0220_RECORD_MULTIPLE_SPREADS,
    )

    /** An operation its ability declares with no `it`, called on a value with a dot. */
    fun receiverlessAsMethod(method: String, ability: String, loc: Loc?): TypeCheckError = TypeCheckError(
        message = "`$method` on '$ability' declares no `it` parameter, so it takes no receiver and cannot be called with method syntax.\n" +
            "The value before the dot would only choose the implementation and then be discarded — nothing in the operation can read it.\n" +
            "Call it as `$ability.$method { … }` and let the type the call produces choose the impl, or declare the receiver: " +
            "`$method: { it: … , … } -> …`.",
        loc = loc, code = ErrorCode.V0424_RECEIVERLESS_OP_METHOD_CALL,
    )

    /**
     * A use whose result is known, where no impl of its ability gives that result. [operands] are the types the use is
     * at, in the ability's order (the receiver last): an operator's (`+` is `NumAdd`) are its two sides, named as such.
     */
    fun noImplProduces(ability: String, result: String, loc: Loc?, operands: List<String> = emptyList()): TypeCheckError {
        val sym = com.mezze.language.ast.OperatorMapping.BINARY_OPERATORS.values.firstOrNull { it.ability.name == ability }?.symbol
        // A side still a variable says nothing a reader wrote: the operator alone is named then.
        val sides = operands.reversed().takeIf { o -> o.none { it.startsWith("'") || it.contains(" '") } }.orEmpty()
        val what = when {
            sym != null && sides.size == 2 -> "`$sym` on ${sides[0]} and ${sides[1]}"
            sym != null -> "this `$sym`"
            sides.isNotEmpty() -> "`$ability` on ${sides.joinToString(" and ")}"
            else -> "`$ability` here"
        }
        return TypeCheckError(
            "$what does not give $result, but $result is needed here",
            loc, code = ErrorCode.V0408_NO_IMPLEMENTATION,
            hints = listOf(
                "something around it makes this $result — another arm of the same `match`, the other branch of an `if`, an annotation, or a " +
                    "`perform` whose handler wraps the value (then wrap the value, e.g. with `Ok` or `Some`); make the two agree",
            ),
        )
    }

    /** A performer that aborts with one type where its `perform` block is used as another. */
    fun abortPayload(performer: String, payload: MezzeType, used: MezzeType, loc: Loc?): TypeCheckError = TypeCheckError(
        "Performer '$performer' aborts with ${prettyPrintType(payload)}, but this `perform` block is used as ${prettyPrintType(used)}.\n" +
            "`cont.abort { val = … }` decides what the whole block yields, so the payload and the block's type are the same thing.",
        loc, code = ErrorCode.T0201_TYPE_MISMATCH,
    )

    /** An effect's operation performed with some of the arguments it declares left out. */
    fun operationMissingArguments(effect: String, op: String, missing: List<String>, loc: Loc?): TypeCheckError = TypeCheckError(
        "`$effect.$op` needs ${missing.joinToString(", ") { "`$it`" }}, which this call does not give. " +
            "An effect's operation is performed with every argument it declares — it cannot be applied in part.",
        loc, code = ErrorCode.T0202_RECORD_MISSING_FIELDS,
        hints = listOf("pass ${missing.joinToString(", ") { "`$it = …`" }}, or wrap the call in a function that takes ${if (missing.size == 1) "it" else "them"}: `{ ${missing.joinToString(", ")} } -> $effect.$op { … }`"),
    )

    /** `Type.op { … }` where no `it` is given, or no ability declares `op`: a type's name has no operations of its own. */
    fun operationThroughType(access: ParsedMemberAccess, type: String, loc: Loc?): TypeCheckError = TypeCheckError(
        "'$type' is a type, not a value: it has no operation '${access.member}' to call. " +
            "`$type.${access.member} { it = value, … }` asks an ability's operation for a `$type` made from `value` — it needs the `it`, " +
            "and an ability in scope that declares `${access.member}`.",
        loc, code = ErrorCode.T0206_METHOD_NOT_FOUND,
        hints = listOf("call the operation on a value (`value.${access.member} { … }`), or import the ability that declares `${access.member}`"),
    )
}
