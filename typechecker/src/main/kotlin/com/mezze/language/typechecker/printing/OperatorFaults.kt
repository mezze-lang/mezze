package com.mezze.language.typechecker.printing

import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.ast.prettyPrintType
import com.mezze.language.ast.prettyPrintTypePair
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedBinaryOp
import com.mezze.language.parsedast.ParsedIdentifier
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.util.TypeAnnotationMatcher

/**
 * A binary operator whose two sides no impl of its ability takes, worded as the
 * operator the program wrote — never as the ability call it stands for.
 *
 * `x + y` is checked as `x.add { r = y }`: the left side is the impl's receiver,
 * the right side its `r`. Worded from that desugaring, a fault read "Field 'r'
 * type mismatch" (a field nobody wrote) or "Cannot use '+' with Str, Int" (the
 * ability's arguments in declaration order: `NumAdd 'r for 'l` lists the RIGHT
 * side first). Here the two sides are named as sides, the one at fault is the
 * one pointed at, and what is offered is the change a person would make — no
 * impl skeleton for a type the program does not own.
 *
 * Which side is at fault: the left one, when the operator has no impl for
 * anything of its type; else the right one, which the left side's impls do not
 * take. A fault where a side is a function or not known yet is not worded here.
 */
internal class OperatorFaults(
    private val registry: DeclarationRegistry,
    private val impls: (String) -> List<TypingContext.AbilityImplInfo>,
) {
    /** What is said of one operator: the message, where, its code and its hints. */
    class Worded(val message: String, val loc: Loc, val code: ErrorCode, val hints: List<String>)

    /**
     * [op] with [left] on its left and [right] (when known) on its right, which
     * the operator's ability [abilityName] has no impl for. [classParams] is how
     * many parameters the ability has before `for` — none for `==`, `<`, `&&`
     * (both sides one type), one for `+` and the other arithmetic operators.
     *
     * [leftLacks] is what the solver found, where it found it: true when no impl
     * is for the left side's type at all (an unmet use of a one-type ability),
     * false when the left side's type has one and the right side is not of it (a
     * one-type ability's `r` met another type). Null for an ability over two
     * types, where the impls written decide: those can only be written, never
     * derived, so reading them is the whole answer.
     */
    fun fault(op: ParsedBinaryOp, abilityName: String, classParams: Int, left: MezzeType, right: MezzeType?, leftLacks: Boolean? = null): Worded? {
        if (!known(left) || (right != null && !known(right))) return null
        val sym = op.op.symbol
        val all = impls(abilityName).filter { (it.targetTypeAnnotations?.size ?: -1) == classParams + 1 }
        val forLeft = all.filter { matches(left, it.targetTypeAnnotations!!.last(), it) }
        val l = prettyPrintType(left)
        // The types the operator has an impl for, by name: what it is said to work on. A one-type ability may be
        // derived for a type no impl names (`==` on a record), so for one of those only a single written type is the list.
        val works = all.mapNotNull { info -> receiverName(info) }.distinct().sorted()
            .takeIf { classParams > 0 || it.size == 1 && all.none { info -> receiverName(info) == null } }
        if (leftLacks ?: forLeft.isEmpty()) {
            val message = when {
                works == null || works.size > 6 -> "Cannot use '$sym' on $l: $l has no `$abilityName` impl, which `$sym` needs."
                works.isEmpty() -> "Cannot use '$sym' on $l: no type has `$sym` here."
                else -> "Cannot use '$sym' on $l: `$sym` works on ${list(works)}, and the left side is $l."
            }
            // The ability's author's own advice, where they wrote one (`#{ missing: "…" }`), for a type an impl may be
            // written for here: it is the substance of the fix (`Eq` and `Hash` are one decision), so it is said in full.
            val advice = registry.lookupAbility(abilityName)?.metadata?.missing?.takeIf { owned(left) }
            if (advice != null) return Worded("$message $advice", op.left.loc, ErrorCode.V0402_ABILITY_NOT_SATISFIED, emptyList())
            return Worded(message, op.left.loc, ErrorCode.V0402_ABILITY_NOT_SATISFIED, leftHints(op, abilityName, classParams, left, right))
        }
        if (right == null) return null
        val (ls, rs) = prettyPrintTypePair(left, right)
        if (classParams == 0) {
            if (ls == rs) return null
            // An operator of one type alone (`&&` is Bool's): the right side is not that type.
            if (works != null && works.size == 1) {
                return Worded("Cannot use '$sym' on $ls and $rs: `$sym` works on ${works[0]}, and the right side is $rs.",
                    op.right.loc, ErrorCode.T0201_TYPE_MISMATCH, emptyList())
            }
            return Worded("Cannot use '$sym' on $ls and $rs: both sides must be the same type, and the left side is $ls but the right side is $rs.",
                op.right.loc, ErrorCode.T0201_TYPE_MISMATCH, sameTypeHints(left, right))
        }
        val takes = forLeft.map { renderParsedAnnotation(it.targetTypeAnnotations!!.first()) }.distinct().sorted()
        val message = "Cannot use '$sym' on $ls and $rs: `$ls $sym …` takes ${list(takes, "or")} on the right, and the right side is $rs."
        return Worded(message, op.right.loc, ErrorCode.V0402_ABILITY_NOT_SATISFIED, textHints(op, left, right))
    }

    /** What to write instead when the two sides of a one-type operator (`==`, `<`) are two types. */
    private fun sameTypeHints(left: MezzeType, right: MezzeType): List<String> {
        val (side, t) = when {
            wrapped(left) != null && wrapped(right) == null -> "left" to left
            wrapped(right) != null && wrapped(left) == null -> "right" to right
            else -> null to null
        }
        if (side != null && t != null) {
            val (kind, ctor, field) = wrapped(t)!!
            return listOf("the $side side is $kind: compare it with $kind (`$ctor { $field = … }`), " +
                "or take the value out first with `match … is $ctor { $field } -> …`")
        }
        if (left == MezzeType.StringType || right == MezzeType.StringType) {
            return listOf("convert one side so both are the same type — `n.to_str {}` makes a Str of a number")
        }
        return listOf("convert one side so both are the same type")
    }

    /** What to write instead when the left side's type has no impl of the operator's ability at all. */
    private fun leftHints(op: ParsedBinaryOp, abilityName: String, classParams: Int, left: MezzeType, right: MezzeType?): List<String> {
        textHints(op, left, right).takeIf { it.isNotEmpty() }?.let { return it }
        // Arithmetic on a number written as text: read it first. The type it is read as is the right side's, where that is a number.
        if (left == MezzeType.StringType && op.op.resolved?.ability in ARITHMETIC) {
            val number = right?.let { com.mezze.language.ast.PrimitiveTypes.toName(it) }?.takeIf { it in setOf("Int", "Float", "Nat") } ?: "Int"
            Conversions.hint(com.mezze.language.ast.PrimitiveTypes.fromName(number) ?: MezzeType.IntType, left, op.left)?.let { return listOf(it) }
        }
        wrapped(left)?.let { (kind, ctor, field) ->
            val name = (op.left as? ParsedIdentifier)?.localName ?: "x"
            return listOf("the left side is $kind, not the value inside it: take the value out first — " +
                "`match $name is $ctor { $field } -> $field ${op.op.symbol} …, …`")
        }
        if (!owned(left)) return emptyList()
        val target = prettyPrintType(left)
        val classArgs = if (classParams == 0) "" else " ${right?.let { prettyPrintType(it) } ?: target}"
        val having = registry.lookupAbility(abilityName)?.associatedTypes.orEmpty().joinToString("") { " having $it = …" }
        return listOf("to give $target a `${op.op.symbol}`, write `impl $abilityName$classArgs for $target$having where { … }`")
    }

    private val ARITHMETIC = setOf(
        com.mezze.language.ast.OperatorMapping.OpAbility.NumSub, com.mezze.language.ast.OperatorMapping.OpAbility.NumMul,
        com.mezze.language.ast.OperatorMapping.OpAbility.NumDiv, com.mezze.language.ast.OperatorMapping.OpAbility.NumMod,
    )

    /** `+` on text: Mezze joins text by interpolation or `concat`, not by `+`. */
    private fun textHints(op: ParsedBinaryOp, left: MezzeType, right: MezzeType?): List<String> {
        if (op.op.resolved?.ability != com.mezze.language.ast.OperatorMapping.OpAbility.NumAdd) return emptyList()
        if (left != MezzeType.StringType && right != MezzeType.StringType) return emptyList()
        return listOf("`+` does not join text: interpolate, `\"\$(a)\$(b)\"` (a value that is not a Str needs `.to_str {}`), or call `a.concat { r = b }`")
    }

    /** An Option or a Result: the constructor that holds its value and that constructor's field. */
    private fun wrapped(t: MezzeType): Triple<String, String, String>? {
        val name = when (t) {
            is MezzeType.TypeApplication -> t.constructor
            is MezzeType.VariantType -> when {
                BuiltinTypes.getOptionValueType(t) != null -> BuiltinTypes.OPTION
                BuiltinTypes.getResultTypes(t) != null -> BuiltinTypes.RESULT
                else -> null
            }
            else -> null
        }
        return when (name) {
            BuiltinTypes.OPTION -> Triple("an Option", BuiltinTypes.SOME, "val")
            BuiltinTypes.RESULT -> Triple("a Result", BuiltinTypes.OK, "val")
            else -> null
        }
    }

    /** A type this module declares: the one place an impl for it may be written. */
    private fun owned(t: MezzeType): Boolean {
        val identity = when (t) {
            is MezzeType.RecordType -> t.identity
            is MezzeType.VariantType -> t.identity
            is MezzeType.TypeApplication -> t.identity
            is MezzeType.NewtypeType -> t.identity
            else -> null
        } as? com.mezze.language.ast.TypeIdentity.Declared ?: return false
        return registry.typeDeclarations[identity.displayName]?.contentHash == identity.hash
    }

    private fun known(t: MezzeType): Boolean = t !is MezzeType.FunctionType && !t.holdsTypeVar()

    private fun matches(t: MezzeType, a: com.mezze.language.parsedast.ParsedTypeAnnotation, info: TypingContext.AbilityImplInfo): Boolean =
        TypeAnnotationMatcher.typeMatchesAnnotation(t, a, registry.typeDeclarations, info.typeVars)

    /** The type an impl is for, as its head names it: `Int`, `Option`, … — none for an impl over every type. */
    private fun receiverName(info: TypingContext.AbilityImplInfo): String? {
        val a = info.targetTypeAnnotations?.lastOrNull() ?: return null
        val text = renderParsedAnnotation(a)
        return if (text.startsWith("'")) null else text.substringBefore(' ')
    }

    private fun list(xs: List<String>, last: String = "and"): String = when (xs.size) {
        0 -> ""
        1 -> xs[0]
        else -> xs.dropLast(1).joinToString(", ") + " $last " + xs.last()
    }
}
