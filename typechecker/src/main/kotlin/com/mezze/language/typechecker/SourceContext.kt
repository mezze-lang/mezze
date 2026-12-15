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

    /**
     * [location]'s lines with [contextLines] either side, its span underlined. A
     * span on one line is underlined from its first character to its last; a span
     * over several lines from its start to the end of its first line, and on its
     * last line from the first non-blank character to its end — the lines between
     * shown as they are, the middle of a long span elided. Columns count UTF-16
     * code units, as a [Loc]'s do; the underline goes under what a terminal shows,
     * a tab as far as its stop and a wide character two cells.
     */
    fun formatCodeSnippet(
        lines: Lines,
        location: Loc,
        contextLines: Int = 2
    ): String {
        val first = location.startLine
        if (first < 1 || first > lines.size) return ""
        // An end at "column 0" of a line (no column at all) is the end of the line before.
        val endsBeforeLine = location.endLine > first && location.endCol < 1
        val last = (if (endsBeforeLine) location.endLine - 1 else location.endLine).coerceIn(first, lines.size)
        val endCol = if (endsBeforeLine || location.endLine > lines.size) lines[last - 1].length else location.endCol

        val startLine = maxOf(1, first - contextLines)
        val endLine = minOf(lines.size, last + contextLines)
        val lineNumberWidth = endLine.toString().length
        val gutterLine = " ".repeat(lineNumberWidth + 2) + "|"
        val pointerPadding = " ".repeat(lineNumberWidth + 4)
        // A long span shows its first two lines and its last two.
        val elided = if (last - first + 1 > MAX_SPAN_LINES) (first + 2)..(last - 2) else IntRange.EMPTY

        fun underline(from: Int, to: Int) = " ".repeat(maxOf(0, from - 1)) + "^".repeat(maxOf(1, to - from))

        return buildString {
            appendLine(gutterLine)
            for (lineNum in startLine..endLine) {
                if (lineNum in elided) {
                    if (lineNum == elided.first) appendLine(" ".repeat(lineNumberWidth + 2) + "...")
                    continue
                }
                val lineContent = lines[lineNum - 1]
                val lineNumStr = lineNum.toString().padStart(lineNumberWidth)
                appendLine(" $lineNumStr | ${expandTabs(lineContent)}")
                // Visual columns: [from, to) on the line as displayed.
                val marked: Pair<Int, Int>? = when {
                    first == last && lineNum == first -> {
                        val from = calculateVisualColumn(lineContent, location.startCol)
                        val to = if (location.endCol >= location.startCol)
                            calculateVisualColumn(lineContent, location.endCol + 1) else from + 1
                        from to to
                    }
                    lineNum == first -> {
                        val from = calculateVisualColumn(lineContent, location.startCol)
                        from to calculateVisualColumn(lineContent, lineContent.trimEnd().length + 1)
                    }
                    lineNum == last -> {
                        val indent = lineContent.length - lineContent.trimStart().length
                        // A span that closes on the line's newline is underlined to its last character.
                        calculateVisualColumn(lineContent, indent + 1) to
                            calculateVisualColumn(lineContent, minOf(endCol, lineContent.trimEnd().length) + 1)
                    }
                    else -> null
                }
                if (marked != null) appendLine(pointerPadding + underline(marked.first, marked.second))
            }
            appendLine(gutterLine)
        }
    }

    /** A span over more lines than this shows its first two and last two. */
    private const val MAX_SPAN_LINES = 6

    /** [line] as a terminal shows it: each tab expanded to its stop. */
    fun expandTabs(line: String, tabWidth: Int = 4): String = buildString {
        for (char in line) {
            if (char == '\t') append(" ".repeat(tabWidth - (length % tabWidth)))
            else append(char)
        }
    }

    /**
     * The 1-based column a terminal shows [line]'s UTF-16 [column] at: a tab
     * advances to the next stop of [tabWidth], a wide (East Asian or emoji)
     * character takes two cells, a combining mark none. A column past the line's
     * end continues one cell per column.
     */
    fun calculateVisualColumn(line: String, column: Int, tabWidth: Int = 4): Int {
        var visualCol = 1
        var i = 0
        val upTo = column - 1
        while (i < upTo) {
            if (i >= line.length) { visualCol++; i++; continue }
            val c = line[i]
            if (c == '\t') {
                visualCol += tabWidth - ((visualCol - 1) % tabWidth)
                i++
                continue
            }
            val cp = line.codePointAt(i)
            val units = Character.charCount(cp)
            visualCol += cellWidth(cp)
            i += units
        }
        return visualCol
    }

    /** Terminal cells a code point takes: 0 for a combining mark, 2 for a wide character, 1 otherwise. */
    private fun cellWidth(cp: Int): Int {
        val type = Character.getType(cp)
        if (type == Character.NON_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
            cp == 0x200D || cp in 0xFE00..0xFE0F) return 0
        return if (isWide(cp)) 2 else 1
    }

    private fun isWide(cp: Int): Boolean =
        cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF || cp in 0x3400..0x4DBF ||
            cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF || cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF ||
            cp in 0xFE30..0xFE4F || cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 ||
            cp in 0x1F300..0x1F64F || cp in 0x1F900..0x1F9FF || cp in 0x1F680..0x1F6FF ||
            cp in 0x1FA70..0x1FAFF || cp in 0x20000..0x3FFFD

}
