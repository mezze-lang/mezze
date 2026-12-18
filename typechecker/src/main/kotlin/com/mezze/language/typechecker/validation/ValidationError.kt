package com.mezze.language.typechecker.validation

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.Loc
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.LevenshteinSuggest
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.parsedast.*

sealed interface ValidationError {
    fun message(): String

    fun location(): Loc?

    val code: ErrorCode

    val hints: List<String>
        get() = emptyList()

    val fixHints: List<FixHint>
        get() = emptyList()

    /** Spans with what to say at each — see [com.mezze.language.parsedast.diagnostics.Label]. */
    val labels: List<com.mezze.language.parsedast.diagnostics.Label>
        get() = emptyList()

    /**
     * A cycle of pure type aliases: `type Loop = Loop`, or `type A = B` with
     * `type B = A`.
     *
     * [path] is the cycle, closed — `[A, B, A]` — so the message can show it as
     * a path rather than asserting that one exists.
     */
    data class CyclicTypeAlias(val path: List<String>, val loc: Loc? = null) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0709_CIRCULAR_TYPE_DEPENDENCY
        override val hints: List<String>
            get() = listOf(
                "recursion DOES work when it passes through a field, which gives it " +
                    "somewhere to stop: `type ${path.first()} = { next: Option ${path.first()} }`",
                "for a distinct nominal type: `newtype ${path.first()} = …`",
            )

        override fun message(): String {
            val shown = path.joinToString(" → ")
            val self = path.size == 2
            return "`${path.first()}` is a cycle of type aliases: $shown. " +
                (if (self) "It is defined as itself, so " else "Each one is defined as the next, so ") +
                "expanding it never ends — a `type` is a SPELLING, and using it substitutes " +
                "its definition, so there is nothing `${path.first()}` can stand for."
        }

        override fun location(): Loc? = loc
    }

    /**
     * A type that is recursive with no base case, so it has no values.
     *
     * [escape] is phrased for the declaration's own shape — a variant wants a
     * non-recursive arm, a record wants an optional or sequence field — because
     * a generic "add a base case" leaves the author to work out which.
     */
    data class UninhabitedType(
        val name: String,
        val escape: String,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0711_UNINHABITED_TYPE
        override val hints: List<String> get() = listOf(escape)

        override fun message(): String =
            "`$name` is recursive with no base case, so no value of it can be built: " +
                "every one would have to contain another `$name`, forever."

        override fun location(): Loc? = loc
    }

    /** A bare expression at the top level of a PROGRAM (flagged only in
     *  `strictTopLevel` mode; a REPL/eval evaluates a bare expression on purpose). */
    data class TopLevelExpression(
        val loc: Loc? = null,
        /** What cut this expression off from the declaration before it, when that is known. */
        val cause: StrandedExpression? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0710_TOP_LEVEL_EXPRESSION
        override val hints: List<String>
            // When the stray expression is INDENTED (not at the left margin), it is almost
            // always a line stranded by a dedent: an enclosing `do`/block opener sits less
            // indented than this line, so the block ended before reaching it. Point at that
            // likely cause. A genuine column-1 top-level expression gets only the plain advice.
            get() = if (cause != null) listOf(cause.hint) else listOfNotNull(
                "move it into `let main = {} -> ...` (or another function)",
                loc?.takeIf { it.startCol > 1 }?.let {
                    "this line is indented — if it was meant to be inside a `do` block above, " +
                        "that block ended before it because an earlier line dedented out; line them up"
                },
            )
        override fun message(): String = cause?.message ?:
            "A bare expression isn't valid at the top level of a program — the top level " +
                "takes declarations (`let`, `type`, `effect`, `ability`, `impl`, `use`). This " +
                "expression has nothing to run it and won't execute. Wrap it in a function and " +
                "use that as the entry point, e.g. `let main = {} -> ...`."
        override fun location(): Loc? = loc
    }

        data class AbilityNotSatisfied(
        val type: MezzeType,
        val abilityName: String,
        val requiredBy: String? = null,
        val availableAbilities: List<String> = emptyList(),
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0402_ABILITY_NOT_SATISFIED
        override val hints: List<String>
            get() = listOf("implement `impl $abilityName for ${prettyPrintType(type)} where { ... }`")

        override fun message(): String = buildString {
            val typeName = prettyPrintType(type)
            val friendlyAbility = friendlyAbilityName(abilityName)

            append("$typeName cannot be used here because it doesn't support $friendlyAbility")
            if (requiredBy != null) {
                append(" (needed for $requiredBy)")
            }
            append(". To enable this, implement: impl $abilityName for $typeName where { ... }")
        }

        override fun location() = loc

        override val fixHints: List<FixHint>
            get() {
                if (loc == null || availableAbilities.isEmpty()) return emptyList()
                val close = LevenshteinSuggest.closestN(abilityName, availableAbilities, 3)
                return if (close.isNotEmpty())
                    listOf(FixHint.Rename(loc, close))
                else emptyList()
            }

        private fun friendlyAbilityName(name: String): String = when (name) {
            "NumAdd" -> "addition (+)"
            "NumSub" -> "subtraction (-)"
            "NumMul" -> "multiplication (*)"
            "NumDiv" -> "division (/)"
            "NumMod" -> "modulo (%)"
            "Eq" -> "equality comparison (==)"
            "Ord" -> "ordering comparison (<, >)"
            "Show" -> "string conversion"
            "Hash" -> "hashing"
            "Default" -> "default values"
            else -> "the '$name' ability"
        }
    }

        data class NonExhaustiveMatch(
        val expression: Any? = null,
        val coveredConstructors: List<String>,
        val missingConstructors: List<String>,
        val loc: Loc? = null,
        /** Each missing constructor's arm pattern as it is written: `Blue`, `Shipped { ... }`. */
        val armPatterns: Map<String, String> = emptyMap(),
        /** The match's last arm: the missing arms go after it, at its indentation. */
        val lastArm: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0601_NON_EXHAUSTIVE_MATCH
        override val hints: List<String>
            get() {
                if (missingConstructors.isEmpty()) return emptyList()
                val real = missingConstructors.filter { !it.startsWith("_") && !it.contains("(") && !it.contains(" ") }
                if (real.size != missingConstructors.size) return listOf("add a case for: ${missingConstructors.joinToString(", ")}")
                val arms = real.map { "${armPatterns[it] ?: it} -> …" }
                return listOf(
                    (if (arms.size == 1) "add the missing arm: " else "add the missing arms: ") +
                        arms.joinToString(", ") { "`$it`" },
                )
            }

        // Only offer a "fill arms" fix when the missing entries are REAL
        // constructor names — the open-variant / wildcard-required cases stash a
        // descriptive placeholder (`_ (…)`) that isn't insertable as an arm.
        override val fixHints: List<FixHint>
            get() {
                val real = missingConstructors.filter { !it.startsWith("_") && !it.contains("(") }
                if (loc == null || real.isEmpty()) return emptyList()
                // The arms as code, after the last one: each crashes with a `todo` until it is written.
                if (lastArm != null && real.none { it.contains(" ") }) {
                    val pad = " ".repeat(maxOf(0, lastArm.startCol - 1))
                    val text = real.joinToString("") { c -> "\n$pad${armPatterns[c] ?: c} -> crash { msg = \"todo: $c\" }" }
                    return listOf(FixHint.Suggestion(lastArm, text,
                        if (real.size == 1) "add missing match arm for `${real[0]}`" else "add missing match arms", FixHint.Placement.AFTER))
                }
                return listOf(FixHint.FillMatchArms(loc, real))
            }

        override fun message(): String = buildString {
            append("This match expression doesn't handle all cases")
            if (missingConstructors.isNotEmpty()) {
                val cases = if (missingConstructors.size == 1) "case" else "cases"
                append(". Missing $cases: ${missingConstructors.joinToString(", ")}")
            }
            append(". Add the missing patterns or use `_ ->` as a catch-all.")
        }

        override fun location() = loc
    }

    /**
     * #218: a record-scrutinee match that isn't exhaustive but whose fix can't be
     * expressed as an insertable set of missing constructors — a non-enumerable
     * field with no catch-all, or a record with ≥2 variant fields (the product
     * case). Reads like any other non-exhaustive-match error (same headline +
     * location); the reason why lives in [detail] as a hint, and there is no
     * "fill arms" fix because nothing concrete is insertable.
     */
    data class NonExhaustiveRecordMatch(
        val detail: String,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0601_NON_EXHAUSTIVE_MATCH
        override val hints: List<String> get() = listOf(detail)
        override fun message(): String =
            "This match expression doesn't handle all cases. Add a `_ ->` catch-all."
        override fun location() = loc
    }

        data class UnreachablePattern(
        val pattern: Any? = null,
        val reason: String,
        val loc: Loc? = null,
        /**
         * When set, the *whole arm* occupies this span and can be deleted
         * outright — the "remove the dead arm" quick fix. Left null when
         * [loc] only covers the pattern/body (deleting that would leave a
         * malformed arm), so no removal fix is offered.
         */
        val removableArmLoc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0603_UNREACHABLE_PATTERN
        override val hints: List<String>
            get() = listOf("this pattern can never match because an earlier pattern already covers it")

        override val fixHints: List<FixHint>
            get() = removableArmLoc?.let { listOf(FixHint.RemoveRange(it, "Remove unreachable arm")) } ?: emptyList()

        override fun message(): String = buildString {
            append("Unreachable pattern")
            append(": $reason")
        }

        override fun location() = loc
    }

        data class NonExhaustiveRecordPattern(
        val missingFields: List<String>,
        val pattern: Any? = null,
        val recordType: MezzeType,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0602_NON_EXHAUSTIVE_RECORD_PATTERN
        override val hints: List<String>
            get() = if (missingFields.isNotEmpty()) {
                listOf("add the missing fields: ${missingFields.joinToString(", ")}")
            } else {
                emptyList()
            }

        override fun message(): String = buildString {
            append("Record pattern is missing fields")
            if (missingFields.isNotEmpty()) {
                val fields = if (missingFields.size == 1) "field" else "fields"
                append(": ${missingFields.joinToString(", ")}")
            }
            append(". Either add the missing fields or use `{..}` to ignore extra fields.")
        }

        override fun location() = loc
    }

        data class ConstructorNotFound(
        val variantType: MezzeType,
        val constructorName: String,
        val availableConstructors: List<String>,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0704_UNKNOWN_CONSTRUCTOR

        override fun message(): String = buildString {
            append("'$constructorName' is not a valid constructor for this type")
            if (availableConstructors.isNotEmpty()) {
                append(". ")
                append(StringDistance.suggestOrList(constructorName, availableConstructors, "constructors"))
            }
        }

        override fun location() = loc

        override val fixHints: List<FixHint>
            get() {
                if (loc == null || availableConstructors.isEmpty()) return emptyList()
                val close = LevenshteinSuggest.closestN(constructorName, availableConstructors, 3)
                return if (close.isNotEmpty())
                    listOf(FixHint.Rename(loc, close))
                else emptyList()
            }
    }

    /**
     * An uppercase name in a genuine TYPE position (a let annotation, a type-decl
     * body, an ability/effect op signature) that resolves to no declaration and is
     * not a builtin or a type variable — i.e. a dangling type reference such as
     * `type Box = | Wrap { val: Gadget } |` with no `type Gadget` in scope. The
     * registry is complete before this check runs, so a name that fails to resolve
     * is genuinely undeclared, not transiently-unresolved.
     */
    /**
     * A type/newtype naming a function type, with an effect row on it.
     *
     * Sound behind the name, but the alias names a SHAPE — what a given function
     * of that shape performs belongs on the signature that uses it, where a
     * reader can see it. See [AliasEffectRowValidator] for the scope and for why
     * an OPEN row is refused too.
     */
    data class EffectRowInTypeAlias(
        val typeName: String,
        val row: String,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.T0219_EFFECT_ROW_IN_TYPE_ALIAS

        // Context + direction, and no more: an alias names a shape, so say which
        // alias and which row, then what to do. The reasoning and the
        // record-field exception live in `mez explain T0219`, which is where a
        // reader goes for them — an inline diagnostic that recites them is one
        // nobody finishes reading.
        override fun message(): String =
            "'$typeName' names a function type carrying $row. An alias names a shape — " +
                "put the effects on the signature that uses '$typeName', write them after the name at a " +
                "binding (`let f : $typeName <Effect> = …`), or write the function type out there"

        override fun location() = loc
    }

    /**
     * Spec 8.3, inline half: an inline group holding a tag that a NAMED group in
     * scope already claims. The named group decided what the tag means in this
     * module, and an inline group may not overrule that decision.
     */
    /**
     * One name, one shape (spec 9.2). `Red { n: Int }` and `Red { s: Str }` are
     * the same tag written two ways, exactly as `False` and `False { val: Int }`
     * are — identity is the name, so a payload does not buy a second tag.
     */
    data class ConflictingTagShape(
        val constructorName: String,
        val firstShape: String,
        val secondShape: String,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0701_DUPLICATE_DECLARATION

        override fun message(): String =
            "'$constructorName' is written with two different payloads in this module: " +
                "$firstShape and $secondShape. A constructor's name is its identity, so " +
                "it carries one payload — give the second one a different name."

        override fun location(): Loc? = loc
    }

    data class ConflictingInlineGroup(
        val constructorName: String,
        val owningType: String,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0701_DUPLICATE_DECLARATION

        override fun message(): String =
            "'$constructorName' belongs to '$owningType' in this module, so it cannot also " +
                "be written into an inline variant group. Use '$owningType' as the type, or " +
                "choose a different constructor name."

        override fun location(): Loc? = loc
    }

    data class NotATypeName(
        val name: String,
        /** "ability" or "effect" — what the name actually declares. */
        val kind: String,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0712_NOT_A_TYPE_NAME

        override fun message(): String =
            "'$name' is an $kind, not a type, so it cannot be written where a type is " +
                "expected. " +
                when (kind) {
                    "ability" ->
                        "An ability names what a type can DO, and is written as a " +
                            "constraint — `{ it: 'a } with $name 'a -> Int` — leaving the type " +
                            "itself a variable."
                    else ->
                        "An effect names what a function PERFORMS, and is written in the " +
                            "effect row — `{} -> Int <$name>` — not as the type of a value."
                }

        override fun location(): Loc? = loc
    }

    /**
     * A `with <Ability> …` clause that does not name every parameter.
     *
     * USER RULE: all of them, or it is a type error. An ability's parameters are
     * positional — `ability Make 'b for 'a` declares `['b, 'a]`, class
     * parameters first and the RECEIVER LAST — so a partial list leaves the rest
     * to be guessed, and the guess was a copy of a neighbouring slot: `with Make
     * 'b` reported "Int, Int does not implement 'Make'" for a receiver that is
     * always `Src`. The arity is the error; the missing impl was its shadow.
     *
     * Says which parameters, by name, because "expects 3" does not tell an
     * author what to write and the declaration is the only place that does.
     */
    data class WithConstraintArityMismatch(
        val abilityName: String,
        /** The ability's parameters, IN ORDER and by name — class parameters
         *  first, the receiver last. A count alone does not tell an author what
         *  to write, and the declaration is the only place that does. */
        val declaredParams: List<String>,
        val actual: Int,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0705_TYPE_ARITY_MISMATCH

        private val expected: Int get() = declaredParams.size

        override val hints: List<String>
            get() = listOf(
                "an ability's parameters are positional, class parameters first and " +
                    "the RECEIVER LAST — `ability $abilityName ${declaredParams.joinToString(" ")}`" +
                    " is declared as `${declaredParams.dropLast(1).joinToString(" ")}" +
                    " for ${declaredParams.lastOrNull() ?: ""}`",
                "the receiver is a parameter like any other: naming it is what tells " +
                    "dispatch which impl the constraint is about",
            )

        override fun message(): String = buildString {
            append("`with $abilityName` ")
            append(
                when {
                    actual == 0 -> "names no type arguments"
                    actual < expected -> "names only $actual of $expected"
                    else -> "names $actual type arguments, more than the $expected"
                }
            )
            append(" — '$abilityName' takes ${declaredParams.joinToString(" ")}. ")
            append("Every parameter must be supplied: ")
            append("`with $abilityName ${declaredParams.joinToString(" ")}`.")
        }

        override fun location() = loc
    }

    data class TypeArityMismatch(
        val typeName: String,
        val declared: Int,
        val applied: Int,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0705_TYPE_ARITY_MISMATCH

        override fun message(): String = buildString {
            if (declared == 0) {
                // Worth a different sentence: there is no count to get right,
                // the whole application is the mistake. Rust splits this off as
                // E0109 for the same reason.
                append("'$typeName' takes no type arguments, but $applied ")
                append(if (applied == 1) "was given" else "were given")
                append(". Write `$typeName` on its own.")
            } else {
                append("'$typeName' takes $declared type ")
                append(if (declared == 1) "argument" else "arguments")
                append(", but $applied ")
                append(if (applied == 1) "was given" else "were given")
                append(".")
                if (applied < declared) {
                    append(" Every parameter must be supplied — an omitted one is not inferred, ")
                    append("it is left free to be a different type at every use site.")
                } else {
                    append(" A surplus argument is not ignored: it stays in the type, so ")
                    append("`$typeName` with $applied arguments unifies with nothing else.")
                }
            }
        }

        override fun location(): Loc? = loc
    }

    /**
     * A bare type name two imports bring in as different declarations, none of
     * them by writing the name (`use a` and `use d`, each declaring `Widget`).
     * Neither is picked: which one won used to depend on the order of the `use`
     * lines. The qualified spellings still resolve.
     */
    data class AmbiguousType(
        val typeName: String,
        val modules: List<String>,
        val loc: Loc? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.M0805_AMBIGUOUS_MODULE

        override fun message(): String =
            "'$typeName' is ambiguous here: ${modules.joinToString(" and ") { "'$it'" }} each declare a different " +
                "type of that name, and this module imports both without naming either"

        override fun location() = loc

        override val hints: List<String>
            get() = listOf(
                "write the one you mean qualified: " + modules.joinToString(" or ") { "`$it::$typeName`" },
                "or import it by name: `use ${modules.first()}::{ $typeName }`",
            )
    }

    data class UnknownType(
        val typeName: String,
        val availableTypes: List<String> = emptyList(),
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.T0213_UNKNOWN_TYPE

        /** What Mezze calls the type another language names [typeName] (`String` is `Str`), when it is one of those. */
        private val mezzeName: String? get() = ForeignNames.typeFor(typeName.substringAfterLast("::"))

        /** The types [typeName] reads as a misspelling of — only close ones, never a list of whatever is in scope. */
        private val meant: List<String>
            get() = mezzeName?.takeIf { it != "{}" }?.let { listOf(it) }
                ?: StringDistance.closeNames(typeName.substringAfterLast("::"), availableTypes, maxResults = 3)

        override fun message(): String = buildString {
            append("unknown type: '$typeName' — no declaration, import, or builtin defines it")
            val m = meant
            when {
                m.size == 1 -> append(". Did you mean '${m[0]}'?")
                m.size > 1 -> append(". Did you mean: ${m.joinToString(" or ") { "'$it'" }}?")
            }
        }

        override val hints: List<String>
            get() = listOfNotNull(ForeignNames.typeAdvice(typeName.substringAfterLast("::")))

        override fun location() = loc

        override val fixHints: List<FixHint>
            get() {
                if (loc == null) return emptyList()
                val close = meant
                return when {
                    close.size == 1 -> listOf(FixHint.Suggestion(loc, close[0], "did you mean `${close[0]}`?"))
                    close.isNotEmpty() -> listOf(FixHint.Rename(loc, close))
                    else -> emptyList()
                }
            }
    }

        data class AbilityUsedAsValue(
        val abilityName: String,
        val context: String? = null,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0409_ABILITY_USED_AS_VALUE

        override fun message(): String = buildString {
            append("Ability '$abilityName' cannot be used as a value")
            if (context != null) {
                append(" in $context")
            }
            append(". Did you mean to access a method like $abilityName.method_name?")
        }

        override fun location() = loc
    }

        data class AnnotationMismatch(
        val bindingName: String,
        val annotatedType: MezzeType,
        val inferredType: MezzeType,
        val loc: Loc? = null,
        /**
         * What differs, when the two sides PRINT THE SAME.
         *
         * The equality here is `alphaEquivalent`, which compares a function's
         * effects and its ability constraints as well as its parameter and
         * return types — and `prettyPrintType` shows neither constraint list.
         * So a genuine mismatch could render as
         *
         *     annotation says {} -> Int, but inferred {} -> Int
         *
         * which is the one message that cannot possibly help: it asserts a
         * difference and then shows none. The comparison lives in
         * `TypeValidator`, so the producer names the difference and passes it
         * here rather than this message trying to re-derive it.
         */
        val difference: String? = null,
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH

        override fun message(): String = buildString {
            val shownAnnotated = prettyPrintType(annotatedType)
            val shownInferred = prettyPrintType(inferredType)
            append("Type annotation for '$bindingName' doesn't match inferred type: ")
            if (shownAnnotated == shownInferred && difference != null) {
                // Printing the same type twice would be noise; the difference IS
                // the message.
                append("both read as $shownAnnotated, but $difference")
            } else {
                append("annotation says $shownAnnotated, ")
                append("but inferred $shownInferred")
                if (difference != null) append(" ($difference)")
            }
        }

        override fun location() = loc
    }

        data class MissingAbilityImplementation(
        val abilityName: String,
        val typeName: String,
        val context: String? = null,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0408_NO_IMPLEMENTATION
        override val hints: List<String>
            get() = listOf("define: `impl $abilityName for $typeName where { ... }`")

        override fun message(): String = buildString {
            append("No implementation found for ability '$abilityName' with type '$typeName'")
            if (context != null) {
                append(" in $context")
            }
            append(". You need to define: impl $abilityName for $typeName where { ... }")
        }

        override fun location() = loc
    }

        data class HandlerTypeMismatch(
        val handlerName: String,
        val effectName: String,
        val expectedType: MezzeType,
        val actualType: MezzeType,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0515_HANDLER_TYPE_MISMATCH

        override fun message(): String = buildString {
            append("Handler type mismatch for effect '$effectName':\n")
            append("  Handler '$handlerName' expects '${prettyPrintType(expectedType)}'\n")
            append("  But expression throws '${prettyPrintType(actualType)}'\n\n")
            append("Suggestion: Use a handler that expects ${prettyPrintType(actualType)}, or ensure all ")
            append("throw calls in the expression throw values of type ${prettyPrintType(expectedType)}")
        }

        override fun location() = loc
    }

        data class UnitVariantPayloadMismatch(
        val constructorName: String,
        val variantType: MezzeType,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0604_CONSTRUCTOR_NO_PAYLOAD

        override fun message(): String = buildString {
            append("Constructor '$constructorName' has no payload, but pattern attempts to destructure it")
        }

        override fun location() = loc
    }

        data class TopLevelPerformedEffects(
        val bindingName: String,
        val effectRow: MezzeType.EffectRow,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0502_TOP_LEVEL_PERFORM

        override fun message(): String = buildString {
            val effs = effectRow.allEffectNames.sorted().joinToString(", ")
            val what = if (effs.isNotEmpty()) "performs $effs" else "performs an effect"
            append("Top-level `$bindingName` $what at module-load time. ")
            append("The top level is for definitions. Effectful code must run inside a function. ")
            append("Move it into a function (e.g. your entry): `let $bindingName = {} -> …`")
        }

        override fun location() = loc
    }

        /**
     * @param code the specific defect, when there is one. Defaults to the generic
     *   structural code, which is the honest answer for a one-off check — but a
     *   defect that has its own code MUST pass it. Effect-impl conformance used to
     *   report every missing operation and every stray associated-type binding as
     *   V0901, while the IDENTICAL defect on an ability impl carried V0404 / V0405
     *   / V0413 / V0414. Same mistake, two vocabularies, so nothing downstream
     *   could treat them alike.
     */
    data class StructuralError(
        val reason: String,
        val loc: Loc? = null,
        override val code: ErrorCode = ErrorCode.V0901_STRUCTURAL_VALIDATION,
        override val hints: List<String> = emptyList(),
        override val fixHints: List<FixHint> = emptyList(),
    ) : ValidationError {

        override fun message(): String = reason

        override fun location() = loc
    }

        /**
         * #202: a hermetic effect (Mut) co-occurs with other effects in a
         * function's inferred effect row. Mut must be the only effect in scope to
         * prevent data races. The annotated-row form of this is thrown as a
         * TypeCheckError during annotation conversion; this variant reports the
         * INFERRED-row form (an unannotated fn that performs Mut inside a
         * spawned/joined callback), which the annotation path never sees.
         */
        data class HermeticEffectConflict(
        val bindingName: String,
        val hermeticEffect: String,
        val otherEffects: List<String>,
        val loc: Loc? = null
    ) : ValidationError {
        override val code: ErrorCode = ErrorCode.V0504_HERMETIC_EFFECT_CONFLICT

        override fun message(): String =
            "$hermeticEffect effect is hermetic: cannot coexist with other effects " +
                "(${otherEffects.joinToString(", ")}). $hermeticEffect must be the only effect in " +
                "scope to prevent data races. Either handle the other effects before entering the " +
                "$hermeticEffect scope, or restructure the code to separate $hermeticEffect from " +
                "other effectful operations."

        override fun location() = loc
    }

}

sealed class ValidationResult {
    data class Success(
        val warnings: List<String> = emptyList()
    ) : ValidationResult()

    data class Failure(
        val errors: List<ValidationError>
    ) : ValidationResult()

    val isSuccess: Boolean
        get() = this is Success

    val isFailure: Boolean
        get() = this is Failure
}

