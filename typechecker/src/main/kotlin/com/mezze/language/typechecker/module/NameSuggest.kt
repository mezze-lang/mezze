package com.mezze.language.typechecker.module

/**
 * The names closest to one that did not resolve, for an import diagnostic.
 *
 * Closer than [com.mezze.language.parsedast.diagnostics.LevenshteinSuggest] reads
 * a typo: case is ignored (`PrintLn` is `println`), a swap of two neighbours is one
 * edit (`Lgo` is `Log`), and a name that begins with, or contains, what was typed
 * is close however long it is (`println` for `printl`, `to_str` for `str`).
 */
object NameSuggest {

    /** Up to [n] of [candidates] closest to [typed], closest first; never [typed] itself. */
    fun closest(typed: String, candidates: Collection<String>, n: Int = 5): List<String> {
        if (typed.isEmpty()) return emptyList()
        val t = typed.lowercase()
        return candidates.asSequence()
            .filter { it != typed && it.isNotEmpty() }
            .distinct()
            .mapNotNull { c -> score(t, c.lowercase())?.let { c to it } }
            .sortedWith(compareBy<Pair<String, Int>>({ it.second }, { kotlin.math.abs(it.first.length - typed.length) }, { it.first }))
            .take(n)
            .map { it.first }
            .toList()
    }

    /** How far [c] is from [t] (both lower-cased), or null when too far to suggest. */
    private fun score(t: String, c: String): Int? {
        if (t == c) return 0
        val d = distance(t, c)
        val longer = maxOf(t.length, c.length)
        val allowed = when {
            longer <= 3 -> 1
            longer <= 6 -> 2
            else -> 3
        }
        // A name of one or two letters is near everything: an edit must leave some of it standing.
        if (d <= allowed && d < t.length) return d
        // A prefix or a part of a longer name: close, but behind any real typo fix.
        if (t.length >= 3 && c.startsWith(t)) return allowed + 1
        if (t.length >= 3 && c.contains(t)) return allowed + 2
        return null
    }

    /** Edit distance where a swap of two neighbouring characters is one edit (optimal string alignment). */
    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }

    /** How an export of [kind] named [name] reads in a diagnostic: `value`, `handler`, `type`, `ability`, `effect`. */
    fun kindLabel(kind: ExportedItemType, name: String): String = when (kind) {
        ExportedItemType.FUNCTION -> if (name.firstOrNull()?.isUpperCase() == true) "handler" else "value"
        ExportedItemType.TYPE, ExportedItemType.CONSTRUCTOR -> "type"
        ExportedItemType.ABILITY -> "ability"
        ExportedItemType.EFFECT -> "effect"
    }

    /** [items] as a reader scans them: `a`, `b` and `c` — or `a` or `b` with [or]. */
    fun list(items: List<String>, or: Boolean = false): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + (if (or) " or " else " and ") + items.last()
    }
}
