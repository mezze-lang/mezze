package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.ParseException
import com.mezze.language.typechecker.SourceContext

/**
 * Rust-style formatter for parse errors.
 *
 * Mirrors the layout of [ErrorFormatter], its neighbour here, so parse + type
 * errors look the same in `mez check` / `mez build` / `mez dev`:
 *
 *   error: <one-line message>
 *     --> file:line:col
 *      |
 *    N | <source line>
 *      |       ^^^
 *      |
 *
 * A message that runs on past its first sentence is shown as that sentence;
 * the rest of its first line, the advice, is shown as a hint when the error
 * has none of its own (`Function calls must use {} syntax.` and then how).
 * Lines after the first (worked examples) are dropped.
 */
object ParseErrorFormatter {

    // Red headline when stderr is a terminal and NO_COLOR is unset — matches
    // ErrorFormatter so a parse error reads the same as a type error. Plain when
    // piped or under tests (no console), so asserted wording is unchanged.
    private val useColor: Boolean =
        System.getenv("NO_COLOR") == null &&
            System.getenv("TERM") != "dumb" &&
            System.console() != null
    private fun errorHead(s: String): String = if (useColor) "\u001b[1;31m$s\u001b[0m" else s

    fun format(error: ParseException): String = buildString {
        val message = trimToFirstSentence(error.errorMessage)
        val header = if (error.code != ErrorCode.UNCATEGORIZED) {
            "error[${error.code.display()}]: $message"
        } else {
            "error: $message"
        }
        appendLine(errorHead(header))

        if (error.line > 0) {
            val fileInfo = error.file ?: "<input>"
            appendLine("  --> $fileInfo:${error.line}:${error.column}")
        }

        val source = error.sourceCode
        if (source != null && error.line > 0) {
            val rawLines = source.lines()
            // If the parser pointed past the end of the file (common when an
            // unclosed brace causes the lexer to hit EOF), the target line
            // is either out-of-range or an empty trailing line. Walk back
            // to the last non-blank line and render `<eof>` as the caret
            // target so the user can see *where* the file ran out.
            val (renderLine, renderContent, atEof) = run {
                val idx = error.line - 1
                if (idx >= rawLines.size || rawLines[idx].isBlank()) {
                    var back = minOf(idx, rawLines.lastIndex)
                    while (back >= 0 && rawLines[back].isBlank()) back--
                    if (back >= 0) Triple(back + 1, rawLines[back], true)
                    else Triple(error.line, "", true)
                } else {
                    Triple(error.line, rawLines[idx], false)
                }
            }
            val lineNumStr = renderLine.toString()
            val padding = " ".repeat(lineNumStr.length)
            appendLine("$padding |")
            // Shown as a terminal shows it — tabs expanded, a wide character two
            // cells — and the caret placed under that, not under the raw column.
            appendLine("$lineNumStr | ${SourceContext.expandTabs(renderContent)}")
            val column = SourceContext.calculateVisualColumn(renderContent, if (atEof) renderContent.length + 1 else error.column)
            val pointer = " ".repeat(maxOf(0, column - 1)) +
                if (atEof) "^ unexpected end of file"
                else "^".repeat(maxOf(1, SourceContext.calculateVisualColumn(renderContent, error.column + maxOf(1, error.length)) - column))
            appendLine("$padding | $pointer")
            appendLine("$padding |")
        }

        val advice = adviceAfterFirstSentence(error.errorMessage)
        for (hint in error.hints.ifEmpty { listOfNotNull(advice) }) {
            appendLine("  = hint: $hint")
        }
    }.trimEnd()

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
