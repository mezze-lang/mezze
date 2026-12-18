package com.mezze.language.typechecker

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.Label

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
     *
     * The one-span case of [formatFrame].
     */
    fun formatCodeSnippet(
        lines: Lines,
        location: Loc,
        contextLines: Int = 2
    ): String = formatFrame(lines, listOf(Label.primary(location)), contextLines)

    /** How a frame is coloured: plain, or with ANSI colours as rustc colours its frames. */
    class Style private constructor(private val on: Boolean, private val primaryCode: String) {
        fun gutter(s: String) = paint(s, "1;34")
        fun primary(s: String) = paint(s, primaryCode)
        fun secondary(s: String) = paint(s, "1;34")
        fun help(s: String) = paint(s, "1;32")
        private fun paint(s: String, code: String) = if (on && s.isNotEmpty()) "\u001b[${code}m$s\u001b[0m" else s

        companion object {
            val PLAIN = Style(false, "")
            /** Coloured, the primary span red: an error's. */
            val ERROR = Style(true, "1;31")
            /** Coloured, the primary span yellow: a warning's. */
            val WARNING = Style(true, "1;33")
        }
    }

    /**
     * One file's code frame, Rust-style: every line a [Label] of [labels] is on,
     * in order, under a `|` gutter; [contextLines] either side of each primary
     * label; one unlabelled line between two shown lines shown, a longer gap
     * elided (`...`). A primary label is underlined `^^^`, a secondary one `---`,
     * each followed by its message:
     *
     *        |
     *      5 |   let n = "4"
     *        |           --- `n` is Str here
     *      6 |   let total = price { qty = n }
     *        |                             ^ `price` needs `qty` to be Int
     *        |
     *
     * Two labels on one line share its underline row; the rightmost says its
     * message there and the others hang below it on `|`s, right to left. A label
     * over several lines is marked from its start to the end of its first line,
     * and on its last line from the first non-blank character to its end (its
     * message there), its middle elided when long. A label whose line is not in
     * [lines] is left out; with none left the frame is empty. All of [labels] are
     * taken to be in the file [lines] are of.
     */
    fun formatFrame(
        lines: Lines,
        labels: List<Label>,
        contextLines: Int = 2,
        style: Style = Style.PLAIN,
    ): String {
        val spans = labels.mapNotNull { span(lines, it) }
        if (spans.isEmpty()) return ""
        val shown = java.util.TreeSet<Int>()
        for (sp in spans) {
            // A long span shows its first two lines and its last two.
            if (sp.last - sp.first + 1 > MAX_SPAN_LINES) shown.addAll(listOf(sp.first, sp.first + 1, sp.last - 1, sp.last))
            else shown.addAll(sp.first..sp.last)
            if (sp.label.primary) {
                shown.addAll(maxOf(1, sp.first - contextLines) until sp.first)
                shown.addAll(sp.last + 1..minOf(lines.size, sp.last + contextLines))
            }
        }
        // One unshown line between two shown ones costs no more than the `...` that would stand for it.
        for ((a, b) in shown.toList().zipWithNext()) if (b - a == 2) shown.add(a + 1)
        val width = shown.last().toString().length
        val pad = " ".repeat(width + 2)
        val bar = style.gutter("$pad|")
        return buildString {
            appendLine(bar)
            var previous = -1
            for (n in shown) {
                if (previous != -1 && n > previous + 1) appendLine(style.gutter("$pad..."))
                previous = n
                val content = lines[n - 1]
                appendLine(style.gutter(" ${n.toString().padStart(width)} |") + " " + expandTabs(content))
                for (row in annotationRows(spans.mapNotNull { it.markOn(n, content) }, style)) appendLine("$bar $row")
            }
            appendLine(bar)
        }
    }

    /** A label's lines: [first] to [last], its end at column [endCol] of [last]. */
    private class Span(val label: Label, val first: Int, val last: Int, val endCol: Int) {
        /** What is drawn under line [n] (its text [content]) of this span, if anything. */
        fun markOn(n: Int, content: String): Mark? {
            val loc = label.loc
            return when {
                first == last && n == first -> {
                    val from = calculateVisualColumn(content, loc.startCol)
                    val to = if (endCol >= loc.startCol) calculateVisualColumn(content, endCol + 1) else from + 1
                    Mark(from, to, label, said = true)
                }
                n == first -> {
                    val from = calculateVisualColumn(content, loc.startCol)
                    Mark(from, calculateVisualColumn(content, content.trimEnd().length + 1), label, said = false)
                }
                n == last -> {
                    val indent = content.length - content.trimStart().length
                    // A span that closes on the line's newline is underlined to its last character.
                    Mark(
                        calculateVisualColumn(content, indent + 1),
                        calculateVisualColumn(content, minOf(endCol, content.trimEnd().length) + 1), label, said = true,
                    )
                }
                else -> null
            }
        }
    }

    /** An underline from visual column [from] (1-based) up to [to] (exclusive, at least one cell); [said] when its message goes here. */
    private class Mark(val from: Int, to: Int, val label: Label, said: Boolean) {
        val to = maxOf(to, from + 1)
        val message = if (said) label.message else ""
    }

    private fun span(lines: Lines, label: Label): Span? {
        val location = label.loc
        val first = location.startLine
        if (first < 1 || first > lines.size) return null
        // An end at "column 0" of a line (no column at all) is the end of the line before.
        val endsBeforeLine = location.endLine > first && location.endCol < 1
        val last = (if (endsBeforeLine) location.endLine - 1 else location.endLine).coerceIn(first, lines.size)
        val endCol = if (endsBeforeLine || location.endLine > lines.size) lines[last - 1].length else location.endCol
        return Span(label, first, last, endCol)
    }

    /**
     * The rows under one source line: its underlines (a primary one over a
     * secondary where they overlap), the rightmost message beside them, and each
     * other message hanging below on a `|` at its underline's start, rightmost first.
     */
    private fun annotationRows(marks: List<Mark>, style: Style): List<String> {
        if (marks.isEmpty()) return emptyList()
        val sorted = marks.sortedWith(compareBy({ it.from }, { it.to }))
        val cells = sorted.maxOf { it.to } - 1
        val chars = CharArray(cells) { ' ' }
        // Each cell's label kind: a primary's (true), a secondary's (false), none (null).
        val kinds = arrayOfNulls<Boolean>(cells)
        for (m in sorted.sortedBy { it.label.primary }) for (c in m.from until m.to) {
            chars[c - 1] = if (m.label.primary) '^' else '-'
            kinds[c - 1] = m.label.primary
        }
        fun paint(text: String, primary: Boolean?) = when (primary) {
            true -> style.primary(text)
            false -> style.secondary(text)
            null -> text
        }
        val underline = StringBuilder()
        var i = 0
        while (i < cells) {
            var j = i
            while (j < cells && kinds[j] == kinds[i]) j++
            underline.append(paint(String(chars, i, j - i), kinds[i]))
            i = j
        }
        val talking = sorted.filter { it.message.isNotBlank() }
        // The message of the label that starts last goes beside the underlines; it hangs too when another ends past it.
        val inline = talking.lastOrNull()?.takeIf { t -> sorted.none { it !== t && it.from > t.from } && sorted.none { it !== t && it.to > t.to } }
        if (inline != null) underline.append(" ").append(paint(inline.message, inline.label.primary))
        val rows = arrayListOf(underline.toString())
        val hanging = talking.filter { it !== inline }
        if (hanging.isEmpty()) return rows
        fun row(bars: List<Mark>, then: Mark?): String = buildString {
            var col = 1
            for (m in bars) {
                if (m.from < col) continue
                append(" ".repeat(m.from - col)).append(paint("|", m.label.primary))
                col = m.from + 1
            }
            if (then != null) append(" ".repeat(maxOf(0, then.from - col))).append(paint(then.message, then.label.primary))
        }
        rows.add(row(hanging, null))
        for (k in hanging.indices.reversed()) rows.add(row(hanging.subList(0, k), hanging[k]))
        return rows
    }

    /**
     * A fix as Rust shows a suggestion: the lines each of [edits] touches, as they
     * read with it made, under the gutter — the new text marked `~` where it
     * replaces and `+` where it is inserted; a deletion shows the lines as they
     * are, what goes marked `-`. Edits are shown in the order they are in the
     * file, `...` between two apart, each numbered as the lines will be once the
     * edits before it are made. All of [edits] are taken to be in the file
     * [lines] are of; one outside it is left out, and with none left the
     * suggestion is empty.
     */
    fun formatSuggestion(lines: Lines, edits: List<FixHint.Edit>, style: Style = Style.PLAIN): String {
        class Shown(val rows: List<Pair<Int, String>>, val marks: Map<Int, String>, val first: Int, val last: Int)
        var shift = 0
        val shown = ArrayList<Shown>()
        for (edit in edits.sortedWith(compareBy({ it.loc.startLine }, { it.loc.startCol }))) {
            val sp = span(lines, Label(edit.loc)) ?: continue
            val old = (sp.first..sp.last).joinToString("\n") { lines[it - 1] }
            // Offsets into [old]: where the span starts, and just past its end.
            val start = (edit.loc.startCol - 1).coerceIn(0, lines[sp.first - 1].length)
            val end = (old.length - lines[sp.last - 1].length + sp.endCol).coerceIn(start, old.length)
            val deletion = edit.newText.isEmpty() && edit.at == FixHint.Placement.REPLACE
            val at = when (edit.at) {
                FixHint.Placement.REPLACE, FixHint.Placement.BEFORE -> start
                FixHint.Placement.AFTER -> end
            }
            val text = when {
                deletion -> old
                edit.at == FixHint.Placement.REPLACE -> old.substring(0, start) + edit.newText + old.substring(end)
                else -> old.substring(0, at) + edit.newText + old.substring(at)
            }
            val (markFrom, markTo) = if (deletion) start to end else at to at + edit.newText.length
            val mark = when {
                deletion -> '-'
                edit.at == FixHint.Placement.REPLACE -> '~'
                else -> '+'
            }
            val rows = ArrayList<Pair<Int, String>>()
            val marks = HashMap<Int, String>()
            var offset = 0
            for ((k, line) in text.split("\n").withIndex()) {
                val n = sp.first + shift + k
                rows.add(n to line)
                // The part of the new (or deleted) text on this line, marked.
                val from = maxOf(markFrom, offset) - offset
                val to = minOf(markTo, offset + line.length) - offset
                if (to > from) {
                    val a = calculateVisualColumn(line, from + 1)
                    val b = calculateVisualColumn(line, to + 1)
                    val marked = mark.toString().repeat(maxOf(1, b - a))
                    marks[n] = " ".repeat(a - 1) + if (deletion) style.secondary(marked) else style.help(marked)
                }
                offset += line.length + 1
            }
            shown.add(Shown(rows, marks, rows.first().first, rows.last().first))
            if (!deletion) shift += edit.newText.count { it == '\n' } - (sp.last - sp.first).let { if (edit.at == FixHint.Placement.REPLACE) it else 0 }
        }
        if (shown.isEmpty()) return ""
        val width = shown.maxOf { it.last }.toString().length
        val pad = " ".repeat(width + 2)
        val bar = style.gutter("$pad|")
        return buildString {
            appendLine(bar)
            var previous = -1
            for (s in shown) {
                if (previous != -1 && s.first > previous + 1) appendLine(style.gutter("$pad..."))
                previous = s.last
                for ((n, line) in s.rows) {
                    appendLine(style.gutter(" ${n.toString().padStart(width)} |") + " " + expandTabs(line))
                    s.marks[n]?.let { appendLine("$bar $it") }
                }
            }
        }
    }

    /** One edit as [formatSuggestion] shows it: [newText] at [location], per [placement]. */
    fun formatSuggestion(
        lines: Lines,
        location: Loc,
        newText: String,
        placement: FixHint.Placement = FixHint.Placement.REPLACE,
        style: Style = Style.PLAIN,
    ): String = formatSuggestion(lines, listOf(FixHint.Edit(location, newText, placement)), style)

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
