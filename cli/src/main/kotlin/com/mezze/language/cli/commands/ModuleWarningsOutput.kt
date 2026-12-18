package com.mezze.language.cli.commands

import com.mezze.language.langservice.printing.ErrorFormatter
import com.mezze.language.store.MezzeStore
import com.mezze.language.store.WarningRows
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ModuleWarnings
import java.io.File

/**
 * What `mez check` prints of the warnings of every project module but the program's own.
 *
 * They are kept as rows in the project store, by the check that made them ([CheckedModuleCache]);
 * a replay record keeps only where ([CheckReplay.Warned]). They are rendered against each module's
 * source only when printed: by module path, each module's in the order its check gave them.
 */
internal object ModuleWarningsOutput {
    /** The modules of [modules] with something to print: not the program's own ([appFile]), none without warnings. */
    fun of(modules: List<ModuleWarnings>, appFile: File): List<ModuleWarnings> {
        val app = appFile.absoluteFile.normalize()
        return modules.filter { m -> m.warnings.isNotEmpty() && m.file?.let { File(it).absoluteFile.normalize() } != app }
    }

    /** Where each of [modules] keeps its warnings, for a replay record; null when one has nowhere. */
    fun refs(modules: List<ModuleWarnings>): Map<String, CheckReplay.Warned>? =
        modules.associate { m -> m.path to CheckReplay.Warned(m.key ?: return null, m.warnings.size, m.file) }

    /**
     * One module's warnings to print, as the store keeps them: [data] is [WarningRows]' encoding, [file] the
     * module's source (a warning with no file of its own is in it, and every one is shown against it).
     */
    class Kept(val path: String, val file: String?, val data: ByteArray)

    /** [m]'s warnings, as they are kept. */
    fun kept(m: ModuleWarnings): Kept = Kept(m.path, m.file, WarningRows.encode(CheckedModuleCache.rowsOf(m.warnings, m.file)))

    /**
     * The warnings [refs] point at, read from [store] in one query: null when any is not there as
     * recorded — other rows, or none — and the check must run.
     */
    fun read(store: MezzeStore, refs: Map<String, CheckReplay.Warned>): List<Kept>? {
        if (refs.isEmpty()) return emptyList()
        val found = store.getCheckedWarningBlobs(refs.keys)
        return refs.entries.map { (path, w) ->
            val kept = found[path]?.takeIf { it.key == w.key && it.count == w.count } ?: return null
            Kept(path, w.file, kept.data)
        }
    }

    /**
     * [modules] as printed, by module path: each module's source read and its warnings shown against it,
     * many at once, written as bytes straight from what is kept — as [ErrorFormatter.formatWarningIn]
     * writes each one, followed by a blank line. Nothing is made a warning, a location or a line's string
     * on the way, but a line that is not ASCII.
     */
    fun render(modules: Collection<Kept>): List<ByteArray> {
        val sorted = modules.filter { it.data.isNotEmpty() }.sortedBy { it.path }
        val head = Head(ErrorFormatter.warningHeadStart.toByteArray(), ErrorFormatter.warningHeadEnd.toByteArray())
        return sorted.parallelStream().map { m -> renderModule(m, head) }.toList()
    }

    /** One module's warnings as [render] prints them. */
    fun renderOne(m: Kept): ByteArray =
        if (m.data.isEmpty()) ByteArray(0)
        else renderModule(m, Head(ErrorFormatter.warningHeadStart.toByteArray(), ErrorFormatter.warningHeadEnd.toByteArray()))

    /** [m]'s warnings as a [CheckReport.Part] of the file they are in. */
    fun part(m: ModuleWarnings, base: File): CheckReport.Part =
        CheckReport.Part(CheckReport.key(m.file ?: m.path, base), warningCount = m.warnings.size) { renderOne(kept(m)) }

    /** Kept warnings, [count] of them, as a [CheckReport.Part] of the file they are in. */
    fun part(k: Kept, count: Int, base: File): CheckReport.Part =
        CheckReport.Part(CheckReport.key(k.file ?: k.path, base), warningCount = count) { renderOne(k) }

    private class Head(val start: ByteArray, val end: ByteArray)

    private val CODES: Map<String, ByteArray> =
        com.mezze.language.parsedast.diagnostics.WarningCode.entries.associate { it.name to "[${it.display()}]".toByteArray() }

    private fun renderModule(m: Kept, head: Head): ByteArray {
        val source = m.file?.let { f ->
            try {
                java.nio.file.Files.readAllBytes(java.nio.file.Path.of(f))
            } catch (_: java.io.IOException) {
                null
            }
        }
        val lines = source?.let(::lineBounds)
        val out = Bytes(m.data.size * 4 + 256)
        val ownFile = m.file.orEmpty().toByteArray()
        val c = WarningRows.Cursor(m.data)
        while (c.next()) {
            if (c.startLine == 0) {
                // No location: a headline alone, trimmed as the formatter trims it.
                val code = c.code()?.let { n -> com.mezze.language.parsedast.diagnostics.WarningCode.entries.firstOrNull { it.name == n } }
                val hints = com.mezze.language.typechecker.module.WarningExtras.decode(c.extra()).first
                out.add(ErrorFormatter.formatWarningIn(TypeChecker.TypeCheckWarning(c.message(), null, code, hints), null as com.mezze.language.typechecker.SourceContext.Lines?).toByteArray())
                out.add(NL); out.add(NL)
                continue
            }
            out.add(head.start)
            out.add(WARNING)
            if (c.codeLength >= 0) CODES[String(c.data, c.codeAt, c.codeLength, Charsets.UTF_8)]?.let(out::add)
            out.add(COLON_SPACE)
            out.add(c.data, c.messageAt, c.messageLength)
            out.add(head.end)
            out.add(NL)
            out.add(ARROW)
            when {
                c.fileLength > 0 -> out.add(c.data, c.fileAt, c.fileLength)
                c.fileLength == 0 || ownFile.isEmpty() -> out.add(INPUT)
                else -> out.add(ownFile)
            }
            out.add(':'.code); out.int(c.startLine); out.add(':'.code); out.int(c.startCol); out.add(NL)
            if (source != null && lines != null) snippet(out, source, lines, c)
            // Its hints, as the formatter writes them after the snippet.
            if (c.extraLength > 0) {
                val (hints, fixes) = com.mezze.language.typechecker.module.WarningExtras.decode(c.extra())
                for (hint in hints) {
                    out.add(HINT); out.add(hint.toByteArray(Charsets.UTF_8)); out.add(NL)
                }
                // Its fixes as code, as the formatter draws them: `help:` and the lines as the fix makes them.
                for (fix in fixes.filterIsInstance<com.mezze.language.parsedast.diagnostics.FixHint.Suggestion>()) {
                    val shown = source?.let { s ->
                        com.mezze.language.typechecker.SourceContext.formatSuggestion(
                            com.mezze.language.typechecker.SourceContext.Lines.of(s), fix.edits,
                        )
                    }.orEmpty()
                    if (shown.isEmpty()) {
                        out.add("help: ${fix.message}: `${fix.edits.first().newText}`".toByteArray(Charsets.UTF_8)); out.add(NL)
                    } else {
                        out.add("help: ${fix.message}".toByteArray(Charsets.UTF_8)); out.add(NL)
                        out.add(shown.toByteArray(Charsets.UTF_8))
                    }
                }
            }
            // The formatter's text ends at the snippet's last `|` (or the location's column), or its last hint.
            out.n--
            out.add(NL); out.add(NL)
        }
        return out.done()
    }

    /** [SourceContext.formatCodeSnippet], into [out]: two lines either side, the warning's underlined. */
    private fun snippet(out: Bytes, source: ByteArray, bounds: IntArray, c: WarningRows.Cursor) {
        val count = bounds.size / 2
        val errorLine = c.startLine
        if (errorLine < 1 || errorLine > count) return
        // The bytes below are the common case: a span on one ASCII line with no tab inside it. A span
        // over lines, or under a wide character or a tab, is underlined as the formatter underlines it.
        val lineFrom = bounds[2 * (errorLine - 1)]
        val lineTo = bounds[2 * (errorLine - 1) + 1]
        var simple = c.startLine == c.endLine
        if (simple) for (i in lineFrom until lineTo) if (source[i] < 0) { simple = false; break }
        if (simple) for (i in (lineFrom + c.startCol - 1).coerceAtLeast(lineFrom) until minOf(lineFrom + c.endCol, lineTo)) {
            if (source[i] == TAB) { simple = false; break }
        }
        if (!simple) {
            val loc = com.mezze.language.parsedast.Loc("", c.startLine, c.startCol, c.endLine, c.endCol)
            out.add(com.mezze.language.typechecker.SourceContext.formatCodeSnippet(
                com.mezze.language.typechecker.SourceContext.Lines.of(source), loc).toByteArray(Charsets.UTF_8))
            return
        }
        val first = maxOf(1, errorLine - 2)
        val last = minOf(count, errorLine + 2)
        val width = digits(last)
        out.spaces(width + 2); out.add('|'.code); out.add(NL)
        for (n in first..last) {
            val from = bounds[2 * (n - 1)]
            val to = bounds[2 * (n - 1) + 1]
            out.add(' '.code); out.spaces(width - digits(n)); out.int(n); out.add(GUTTER)
            var ascii = true
            for (i in from until to) if (source[i] < 0) { ascii = false; break }
            val visual: Int
            if (ascii) {
                val at = out.n
                for (i in from until to) {
                    val b = source[i]
                    if (b == TAB) out.spaces(4 - ((out.n - at) % 4)) else out.add(b.toInt())
                }
                var v = 1
                for (i in from until minOf(from + c.startCol - 1, to)) v += if (source[i] == TAB) 4 - ((v - 1) % 4) else 1
                visual = v
            } else {
                val text = String(source, from, to - from, Charsets.UTF_8)
                val expanded = StringBuilder()
                for (ch in text) if (ch == '\t') expanded.append(" ".repeat(4 - (expanded.length % 4))) else expanded.append(ch)
                out.add(expanded.toString().toByteArray(Charsets.UTF_8))
                var v = 1
                for (i in 0 until minOf(c.startCol - 1, text.length)) v += if (text[i] == '\t') 4 - ((v - 1) % 4) else 1
                visual = v
            }
            out.add(NL)
            if (n == errorLine) {
                val underline = if (c.startLine == c.endLine && c.endCol >= c.startCol) c.endCol - c.startCol + 1 else 1
                // Under the gutter, as SourceContext.formatFrame draws an underline: `   | ^^^`.
                out.spaces(width + 2); out.add('|'.code); out.add(' '.code)
                out.spaces(maxOf(0, visual - 1))
                repeat(maxOf(1, underline)) { out.add('^'.code) }
                out.add(NL)
            }
        }
        out.spaces(width + 2); out.add('|'.code); out.add(NL)
    }

    /** Each line's start and end in [bytes], split as [SourceContext.Lines] splits them: at `\r\n`, `\n` and `\r`. */
    private fun lineBounds(bytes: ByteArray): IntArray {
        var b = IntArray(256)
        var n = 0
        fun add(v: Int) { if (n == b.size) b = b.copyOf(n * 2); b[n++] = v }
        var at = 0
        var start = 0
        while (at < bytes.size) {
            val x = bytes[at]
            if (x == NLB || x == CR) {
                add(start); add(at)
                at += if (x == CR && at + 1 < bytes.size && bytes[at + 1] == NLB) 2 else 1
                start = at
            } else at++
        }
        add(start); add(bytes.size)
        return b.copyOf(n)
    }

    private fun digits(v: Int): Int { var d = 1; var x = v; while (x >= 10) { x /= 10; d++ }; return d }

    private class Bytes(size: Int) {
        var buf = ByteArray(size)
        var n = 0
        private fun room(k: Int) { if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k)) }
        fun add(b: Int) { room(1); buf[n++] = b.toByte() }
        fun add(b: ByteArray) = add(b, 0, b.size)
        fun add(b: ByteArray, off: Int, len: Int) { room(len); System.arraycopy(b, off, buf, n, len); n += len }
        fun spaces(k: Int) { if (k <= 0) return; room(k); java.util.Arrays.fill(buf, n, n + k, ' '.code.toByte()); n += k }
        fun int(v: Int) {
            if (v < 0) { add('-'.code); int(-v); return }
            val d = digits(v); room(d)
            var x = v
            for (i in d - 1 downTo 0) { buf[n + i] = ('0'.code + x % 10).toByte(); x /= 10 }
            n += d
        }
        fun done(): ByteArray = buf.copyOf(n)
    }

    private const val NL = '\n'.code
    private const val NLB = '\n'.code.toByte()
    private const val CR = '\r'.code.toByte()
    private const val TAB = '\t'.code.toByte()
    private val WARNING = "warning".toByteArray()
    private val COLON_SPACE = ": ".toByteArray()
    private val ARROW = "  --> ".toByteArray()
    private val HINT = "  = hint: ".toByteArray()
    private val INPUT = "<input>".toByteArray()
    private val GUTTER = " | ".toByteArray()
}
