package com.mezze.language.typechecker

import com.mezze.language.parsedast.Loc

object SourceContext {

    /** The source last asked about, split once: every diagnostic of a module shows lines of the same text. */
    @Volatile private var split: Pair<String, List<String>>? = null

    /** [sourceCode]'s lines, split once for the text last asked about. */
    fun linesOf(sourceCode: String): List<String> {
        split?.let { (source, lines) -> if (source === sourceCode) return lines }
        return sourceCode.lines().also { split = sourceCode to it }
    }

    fun formatCodeSnippet(
        sourceCode: String,
        location: Loc,
        contextLines: Int = 2
    ): String = formatCodeSnippet(linesOf(sourceCode), location, contextLines)

    /** As above, of a source already split into [lines]: what many diagnostics of one file share. */
    fun formatCodeSnippet(
        lines: List<String>,
        location: Loc,
        contextLines: Int = 2
    ): String = formatCodeSnippet(Lines.of(lines), location, contextLines)

    /** A source's lines, each made when asked for: a diagnostic shows five of a file's hundreds. */
    interface Lines {
        val size: Int
        operator fun get(i: Int): String

        companion object {
            fun of(list: List<String>): Lines = object : Lines {
                override val size get() = list.size
                override fun get(i: Int) = list[i]
            }

            /**
             * [bytes] (UTF-8) split as [String.lines] splits its text — at `\r\n`, `\n` and `\r` — a line decoded
             * only when asked for.
             */
            fun of(bytes: ByteArray): Lines {
                val bounds = IntArrayList()
                var at = 0
                var start = 0
                while (at < bytes.size) {
                    val b = bytes[at]
                    if (b == NL || b == CR) {
                        bounds.add(start); bounds.add(at)
                        at += if (b == CR && at + 1 < bytes.size && bytes[at + 1] == NL) 2 else 1
                        start = at
                    } else at++
                }
                bounds.add(start); bounds.add(bytes.size)
                return object : Lines {
                    override val size get() = bounds.size / 2
                    override fun get(i: Int) = String(bytes, bounds[2 * i], bounds[2 * i + 1] - bounds[2 * i], Charsets.UTF_8)
                }
            }

            private const val NL = '\n'.code.toByte()
            private const val CR = '\r'.code.toByte()
        }
    }

    private class IntArrayList {
        private var a = IntArray(256)
        var size = 0
        fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        operator fun get(i: Int) = a[i]
    }

    fun formatCodeSnippet(
        lines: Lines,
        location: Loc,
        contextLines: Int = 2
    ): String {
        val errorLine = location.startLine
        val errorColumn = location.startCol

        if (errorLine < 1 || errorLine > lines.size) return ""

        val startLine = maxOf(1, errorLine - contextLines)
        val endLine = minOf(lines.size, errorLine + contextLines)
        val lineNumberWidth = endLine.toString().length
        val gutterLine = " ".repeat(lineNumberWidth + 2) + "|"

        return buildString {
            appendLine(gutterLine)
            for (lineNum in startLine..endLine) {
                val lineContent = lines[lineNum - 1]
                val displayContent = expandTabs(lineContent)
                val lineNumStr = lineNum.toString().padStart(lineNumberWidth)
                appendLine(" $lineNumStr | $displayContent")
                if (lineNum == errorLine) {
                    val pointerPadding = " ".repeat(lineNumberWidth + 4)
                    val visualColumn = calculateVisualColumn(lineContent, errorColumn)
                    val underlineLength = if (location.startLine == location.endLine && location.endCol >= location.startCol)
                        location.endCol - location.startCol + 1
                    else 1
                    val pointer = " ".repeat(maxOf(0, visualColumn - 1)) + "^".repeat(maxOf(1, underlineLength))
                    appendLine("$pointerPadding$pointer")
                }
            }
            appendLine(gutterLine)
        }
    }

    private fun expandTabs(line: String, tabWidth: Int = 4): String = buildString {
        for (char in line) {
            if (char == '\t') append(" ".repeat(tabWidth - (length % tabWidth)))
            else append(char)
        }
    }

        private fun calculateVisualColumn(line: String, column: Int, tabWidth: Int = 4): Int {
        var visualCol = 1
        for (i in 0 until minOf(column - 1, line.length)) {
            if (line[i] == '\t') {
                visualCol += tabWidth - ((visualCol - 1) % tabWidth)
            } else {
                visualCol++
            }
        }
        return visualCol
    }

}
