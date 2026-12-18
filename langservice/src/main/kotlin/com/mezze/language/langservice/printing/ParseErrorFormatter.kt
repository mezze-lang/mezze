package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.Label
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.ParseException
import com.mezze.language.typechecker.SourceContext

/**
 * Rust-style formatter for parse errors.
 *
 * Drawn by [ErrorFormatter]'s one renderer, so parse and type errors look the
 * same in `mez check` / `mez build` / `mez dev` — the same gutter, context
 * lines, labels ([ParseException.labels]) and `help:` fixes
 * ([ParseException.fixHints]):
 *
 *     error[P0101]: <one-line message>
 *       --> file:line:col
 *        |
 *      N | <source line>
 *        |       ^^^
 *        |
 *
 * A message that runs on past its first sentence is shown as that sentence;
 * the rest of its first line, the advice, is shown as a hint when the error
 * has none of its own (`Function calls must use {} syntax.` and then how).
 * Lines after the first (worked examples) are dropped.
 */
object ParseErrorFormatter {

    /** [error] as `mez check` prints it; coloured as a type error is, when stderr is a terminal. */
    fun format(error: ParseException): String {
        val message = trimToFirstSentence(error.errorMessage)
        val header = if (error.code != ErrorCode.UNCATEGORIZED) {
            "error[${error.code.display()}]: $message"
        } else {
            "error: $message"
        }
        val file = error.file ?: ""
        val at = if (error.line > 0) Loc(file, error.line, error.column, error.line, error.column + maxOf(1, error.length) - 1) else null
        val source = error.sourceCode
        // If the parser pointed past the end of the file (common when an
        // unclosed brace causes the lexer to hit EOF), the target line is
        // either out-of-range or an empty trailing line. Walk back to the last
        // non-blank line and point just past its end, "unexpected end of file",
        // so the user can see *where* the file ran out.
        val eof = if (source != null && at != null) {
            val rawLines = SourceContext.linesOf(source)
            val idx = error.line - 1
            if (idx >= rawLines.size || rawLines[idx].isBlank()) {
                var back = minOf(idx, rawLines.lastIndex)
                while (back >= 0 && rawLines[back].isBlank()) back--
                if (back >= 0) {
                    val end = rawLines[back].length + 1
                    Label.primary(Loc(file, back + 1, end, back + 1, end), "unexpected end of file")
                } else null
            } else null
        } else null
        val advice = adviceAfterFirstSentence(error.errorMessage)
        return ErrorFormatter.render(
            header, eof?.loc ?: at, listOfNotNull(eof) + error.labels, error.hints.ifEmpty { listOfNotNull(advice) }, error.fixHints,
            source, { null }, { it }, ErrorFormatter.style(false), arrow = at,
        )
    }

    /**
     * Some parser errors carry multi-paragraph fix advice in the message
     * itself (`"Do block must end...\n\nFix: ...\n  do\n    let x = ..."`).
     * For Rust-style output we want a single-line headline. Keep just the
     * first sentence (up to the first `\n` or `.`-followed-by-space).
     */
    /** The rest of [raw]'s first line after the sentence [trimToFirstSentence] keeps; null when there is none. */
    private fun adviceAfterFirstSentence(raw: String): String? {
        val firstLine = raw.substringBefore('\n').trim()
        val dotIdx = firstLine.indexOf(". ")
        return if (dotIdx > 0) firstLine.substring(dotIdx + 2).trim().takeIf { it.isNotEmpty() } else null
    }

    private fun trimToFirstSentence(raw: String): String {
        val firstLine = raw.substringBefore('\n').trim()
        // If the first line is itself a multi-sentence blob, keep just sentence 1.
        val dotIdx = firstLine.indexOf(". ")
        return if (dotIdx > 0) firstLine.substring(0, dotIdx + 1) else firstLine
    }

    /**
     * Format every parse error as a single Rust-style block, blank-line
     * separated. Footer mirrors `formatErrors` from `TypeCheckRunner`.
     */
    fun formatAll(errors: List<ParseException>): String = buildString {
        for ((idx, err) in errors.withIndex()) {
            if (idx > 0) append("\n\n")
            append(format(err))
        }
        if (errors.isNotEmpty()) {
            val n = errors.size
            append("\n\nerror: aborting due to $n ")
            append(if (n == 1) "previous parse error" else "previous parse errors")
        }
    }
}
