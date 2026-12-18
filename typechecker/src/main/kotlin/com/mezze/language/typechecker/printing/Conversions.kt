package com.mezze.language.typechecker.printing

import com.mezze.language.ast.BuiltinTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedFloatLit
import com.mezze.language.parsedast.ParsedFunctionCall
import com.mezze.language.parsedast.ParsedIdentifier
import com.mezze.language.parsedast.ParsedIntLit
import com.mezze.language.parsedast.ParsedMemberAccess
import com.mezze.language.parsedast.ParsedStringLit
import com.mezze.language.parsedast.ParsedStringPart

/**
 * The fix for a value of one type given where another is asked, written as code to paste, where the stdlib has the
 * conversion: `int::from_str` for a number written as text, `.to_str {}` for a number where text is asked, a `match`
 * for an Option or a Result where the value inside it is, `{} -> …` for a call where a function is asked.
 */
internal object Conversions {
    /**
     * The fix for [given] where [asked] is, as an edit to [written] that leaves code that checks: the quotes off a number
     * written as text, quotes round a number where text is asked, `.to_str {}` after a name, `.0` on an Int where a Float
     * is, `{} -> ` before a call where a function is. Null where no edit of [written] alone is the fix — then [hint] says it.
     */
    fun fix(asked: MezzeType, given: MezzeType, written: ParsedExpr?): com.mezze.language.parsedast.diagnostics.FixHint.Suggestion? {
        val loc = written?.loc ?: return null
        val a = PrimitiveTypes.toName(asked)
        val g = PrimitiveTypes.toName(given)
        val literal = (written as? ParsedStringLit)?.parts?.singleOrNull() as? ParsedStringPart.Literal
        fun edit(text: String, message: String, at: com.mezze.language.parsedast.diagnostics.FixHint.Placement = com.mezze.language.parsedast.diagnostics.FixHint.Placement.REPLACE) =
            com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(loc, text, message, at)
        return when {
            g == "Str" && a in NUMBERS && literal != null && parses(literal.value, a!!) -> edit(literal.value.trim(), "write the number without quotes")
            a == "Str" && (written is ParsedIntLit || written is ParsedFloatLit) -> edit("\"${number(written)}\"", "write it as text")
            a == "Str" && g in TO_STR && (written is ParsedIdentifier || written is ParsedMemberAccess) ->
                edit(".to_str {}", "make a Str of it", com.mezze.language.parsedast.diagnostics.FixHint.Placement.AFTER)
            g == "Int" && a == "Float" && written is ParsedIntLit -> edit("${written.value}.0", "write it as a Float")
            asked is MezzeType.FunctionType && given !is MezzeType.FunctionType && written is ParsedFunctionCall -> {
                val params = (asked.paramType as? MezzeType.RecordType)?.fields?.keys.orEmpty()
                val takes = if (params.isEmpty()) "{}" else "{ ${params.joinToString(", ")} }"
                edit("$takes -> ", "pass a function that makes the call, so it runs later", com.mezze.language.parsedast.diagnostics.FixHint.Placement.BEFORE)
            }
            else -> null
        }
    }

    /** The hint for [given] where [asked] is, written with [written] — the expression given — where it is short. */
    fun hint(asked: MezzeType, given: MezzeType, written: ParsedExpr?): String? {
        val a = PrimitiveTypes.toName(asked)
        val g = PrimitiveTypes.toName(given)
        val text = short(written)
        val literal = (written as? ParsedStringLit)?.parts?.singleOrNull() as? ParsedStringPart.Literal
        return when {
            // A number written in quotes.
            g == "Str" && a in NUMBERS && literal != null && parses(literal.value, a!!) -> "`\"${literal.value}\"` is text; write the number without quotes: `${literal.value}`"
            g == "Str" && a in NUMBERS && literal == null -> "to read ${article(a!!)} from text, use `${a.lowercase()}::from_str { s = ${text ?: "…"} }` (with `use std::${a.lowercase()}`) — the result is an `Option $a`, so match the result: `match … is Some { val } -> val, None -> …`"
            a == "Str" && (written is ParsedIntLit || written is ParsedFloatLit) -> "write it as text: `\"${number(written)}\"`"
            a == "Str" && g in TO_STR -> "make a Str of the value: `${text?.let { if (written is ParsedIdentifier || written is ParsedMemberAccess) it else "($it)" } ?: "x"}.to_str {}`"
            g == "Int" && a == "Float" && written is ParsedIntLit -> "write it as a Float: `${written.value}.0`"
            wrapper(given) != null && !sameWrapper(asked, given) -> wrapper(given)!!.let { (kind, shape) ->
                "${text?.let { "`$it`" } ?: "this"} is $kind, not the value inside it: take the value out first — `match ${text ?: "x"} is $shape`"
            }
            asked is MezzeType.FunctionType && given !is MezzeType.FunctionType && written is ParsedFunctionCall -> {
                val params = (asked.paramType as? MezzeType.RecordType)?.fields?.keys.orEmpty()
                val takes = if (params.isEmpty()) "{}" else "{ ${params.joinToString(", ")} }"
                "pass a function that makes the call, so it runs later: `$takes -> ${text ?: "…"}`"
            }
            else -> null
        }
    }

    private val NUMBERS = setOf("Int", "Float", "Nat")
    private val TO_STR = setOf("Int", "Float", "Nat", "Bool", "Char")

    private fun article(t: String) = if (t == "Int") "an Int" else "a $t"

    private fun parses(s: String, t: String): Boolean = when (t) {
        "Int", "Nat" -> s.trim().toLongOrNull() != null
        else -> s.trim().toDoubleOrNull() != null
    }

    private fun number(e: ParsedExpr): String = when (e) {
        is ParsedIntLit -> e.value.toString()
        is ParsedFloatLit -> e.value.toString()
        else -> "…"
    }

    /** An Option or a Result, as what it is called and the `match` that takes the value out of it. */
    private fun wrapper(t: MezzeType): Pair<String, String>? {
        val ctor = when (t) {
            is MezzeType.TypeApplication -> t.constructor
            is MezzeType.VariantType -> when {
                BuiltinTypes.getOptionValueType(t) != null -> BuiltinTypes.OPTION
                BuiltinTypes.getResultTypes(t) != null -> BuiltinTypes.RESULT
                else -> null
            }
            else -> null
        }
        return when (ctor) {
            BuiltinTypes.OPTION -> "an Option" to "Some { val } -> val, None -> …"
            BuiltinTypes.RESULT -> "a Result" to "Ok { val } -> val, Err { error } -> …"
            else -> null
        }
    }

    private fun sameWrapper(a: MezzeType, b: MezzeType): Boolean = wrapper(a)?.first == wrapper(b)?.first

    /** [e] as written, where it is short enough to quote: a name, a field read, a literal, a call of a name. */
    fun short(e: ParsedExpr?): String? = when (e) {
        is ParsedIdentifier -> (e.qualifier?.let { q -> q.segments.joinToString("::") + "::" } ?: "") + e.localName
        is ParsedMemberAccess -> short(e.receiver)?.let { "$it.${e.member}" }
        is ParsedIntLit -> e.value.toString()
        is ParsedStringLit -> (e.parts.singleOrNull() as? ParsedStringPart.Literal)?.let { "\"${it.value}\"" }
        is ParsedFunctionCall -> short(e.function)?.let { "$it { … }" }
        else -> null
    }
}
