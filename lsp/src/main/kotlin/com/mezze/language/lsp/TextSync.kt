package com.mezze.language.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.TextDocumentContentChangeEvent

/**
 * [text] with [changes] applied in order, as incremental sync sends them: each replaces its range of the text as the
 * changes before it left it, and one without a range is the whole new text. A position counts lines by `\n`, `\r\n`
 * or `\r` and characters in UTF-16 code units — the units a Kotlin string indexes by — and one past the end of its
 * line (or of the text) means that end.
 */
internal fun applyContentChanges(text: String, changes: List<TextDocumentContentChangeEvent>): String {
    var out = text
    for (c in changes) {
        val r = c.range
        out = if (r == null) c.text else {
            val start = offsetOf(out, r.start)
            val end = offsetOf(out, r.end).coerceAtLeast(start)
            out.substring(0, start) + c.text + out.substring(end)
        }
    }
    return out
}

/** The index in [text] of an LSP [pos]. */
internal fun offsetOf(text: String, pos: Position): Int {
    var line = 0
    var i = 0
    while (line < pos.line && i < text.length) {
        val ch = text[i++]
        if (ch == '\n') line++
        else if (ch == '\r') { if (i < text.length && text[i] == '\n') i++; line++ }
    }
    if (line < pos.line) return text.length
    var end = i
    while (end < text.length && text[end] != '\n' && text[end] != '\r') end++
    return (i + pos.character.coerceAtLeast(0)).coerceAtMost(end)
}
