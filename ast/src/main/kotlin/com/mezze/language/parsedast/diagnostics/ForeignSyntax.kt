package com.mezze.language.parsedast.diagnostics

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedStringLit
import com.mezze.language.parsedast.ParsedStringPart
import com.mezze.language.parsedast.ParsedTopLevelExpr
import com.mezze.language.parsedast.forEachChild

/**
 * What Mezze says about another language's spellings that are not syntax errors, in one place:
 * the parser says P0139 of `return x`, the checker of a `return` written alone, where nothing
 * named `return` is in scope; and a string written with JavaScript's or Kotlin's `${x}`, which
 * parses (as plain text) and is a warning, W0304.
 */
object ForeignSyntax {
    const val RETURN_MESSAGE = "Mezze has no `return` keyword: a function's result is the value of its body"

    /**
     * The hint, for `return` followed by [arg] (what it returns, as written: `a + b`), or by
     * nothing that reads as a value.
     */
    fun returnHint(arg: String?): String =
        (if (arg != null) "write `$arg` on its own" else "write the value on its own") +
            " — in a `do` block, the last expression is the block's result. To leave early, " +
            "`std::effects::early_return` has a `return` function: `return { val = ${arg ?: "v"} }`, " +
            "run under `perform EarlyReturn in …`"

    /** One `${…}` written in a Mezze string: where, what to say, and the string as Mezze writes it. */
    data class ForeignInterpolation(val loc: Loc, val message: String, val hints: List<String>)

    /** `${name}`, `${a.b}`, `${n + 1}`: what another language interpolates and Mezze reads as text. */
    private val DOLLAR_BRACE = Regex("""\$\{\s*([A-Za-z_][A-Za-z0-9_.]*(?:\s*[-+*/%]\s*[A-Za-z0-9_.]+)*)\s*}""")

    /**
     * Every string literal of [module] with a `${…}` in its text: Mezze interpolates `$( … )`, so
     * `"hello ${name}"` prints `${name}` as it stands. Each is said at its `${…}` (the string, when
     * where it sits in the line cannot be told from the parsed text), with the string rewritten.
     */
    fun interpolationWarnings(module: ParsedModule): List<ForeignInterpolation> {
        val found = ArrayList<ForeignInterpolation>()
        fun walk(e: ParsedExpr) {
            if (e is ParsedStringLit) check(e, found)
            e.forEachChild { walk(it) }
        }
        for (decl in module.decls) declBody(decl)?.let { walk(it) }
        return found
    }

    private fun declBody(decl: ParsedDecl): ParsedExpr? = when (decl) {
        is ParsedLetDecl -> decl.value
        is ParsedTopLevelExpr -> decl.expression
        else -> null
    }

    private fun check(lit: ParsedStringLit, found: MutableList<ForeignInterpolation>) {
        val literals = lit.parts.filterIsInstance<ParsedStringPart.Literal>()
        val first = literals.firstNotNullOfOrNull { DOLLAR_BRACE.find(it.value) } ?: return
        // The string as Mezze writes it: each `${x}` made `$(x)`, the rest as it was.
        val rewritten = lit.parts.joinToString("", "\"", "\"") { part ->
            when (part) {
                is ParsedStringPart.Literal -> DOLLAR_BRACE.replace(escape(part.value)) { m -> "$(" + m.groupValues[1].trim() + ")" }
                is ParsedStringPart.Interpolation -> "$(…)"
            }
        }
        val written = first.value
        // Its column, when the text before it is the string's first part and has nothing escaped.
        val head = lit.parts.firstOrNull() as? ParsedStringPart.Literal
        val prefix = head?.value?.let { v -> if (DOLLAR_BRACE.find(v)?.range == first.range && literals.first() === head) v.substring(0, first.range.first) else null }
        val loc = if (prefix != null && lit.loc.startLine == lit.loc.endLine && prefix.none { it == '\\' || it == '"' || it == '\n' || it == '\t' || it == '$' }) {
            val col = lit.loc.startCol + 1 + prefix.length
            Loc(lit.loc.file, lit.loc.startLine, col, lit.loc.startLine, col + written.length - 1)
        } else lit.loc
        val name = first.groupValues[1].trim()
        found.add(ForeignInterpolation(
            loc,
            "`$written` is plain text in Mezze: a value goes into a string as `$($name)`",
            listOf("write `${if ("$(…)" in rewritten) "$($name)" else rewritten}`"),
        ))
    }

    private fun escape(s: String): String = buildString {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
}
