package com.mezze.language.typechecker.util

object StringDistance {
        fun levenshteinDistance(s1: String, s2: String): Int {
        val len1 = s1.length
        val len2 = s2.length

        if (len1 == 0) return len2
        if (len2 == 0) return len1

        val dp = Array(len1 + 1) { IntArray(len2 + 1) }

        for (i in 0..len1) dp[i][0] = i
        for (j in 0..len2) dp[0][j] = j

        for (i in 1..len1) {
            for (j in 1..len2) {
                dp[i][j] = if (s1[i - 1] == s2[j - 1]) {
                    dp[i - 1][j - 1]
                } else {
                    1 + minOf(
                        dp[i - 1][j],
                        dp[i][j - 1],
                        dp[i - 1][j - 1]
                    )
                }
            }
        }

        return dp[len1][len2]
    }

    /** Edit distance where a swap of two neighbouring characters is one edit (optimal string alignment). */
    fun typoDistance(a: String, b: String): Int {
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

    /**
     * How many edits a name of [length] characters may be from what was meant and still read as a typo of it:
     * one for a short name (`totl`/`total`, `Gren`/`Green`), two up to eight letters, three beyond.
     */
    fun typoBudget(length: Int): Int = when {
        length <= 5 -> 1
        length <= 8 -> 2
        else -> 3
    }

    /**
     * The names among [candidates] that [typed] reads as a misspelling of, closest first, at most [maxResults].
     *
     * Tight on purpose — a suggestion that is not what was meant is worse than none:
     *  - the KIND must agree: a lowercase name (a value) is never answered with a capitalised one (a constructor,
     *    a performer, a type), nor the other way round, unless only case differs (`Println` is `println`);
     *  - the distance allowed grows with the length ([typoBudget]), swapping two neighbours is one edit, and an
     *    edit must leave some of the name standing;
     *  - a name with letters left out (`prnt` for `println`) is close: same first letter, every letter typed in
     *    order, at most three missing — after every real typo fix;
     *  - compiler-internal names (`__x`) are never offered.
     */
    fun closeNames(typed: String, candidates: Collection<String>, maxResults: Int = 3): List<String> {
        if (typed.isEmpty()) return emptyList()
        val t = typed.lowercase()
        val typedUpper = typed.first().isUpperCase()
        return candidates.asSequence()
            .filter { it != typed && it.isNotEmpty() && !it.startsWith("__") }
            .distinct()
            .mapNotNull { c ->
                val cl = c.lowercase()
                if (cl == t) return@mapNotNull c to 0
                if (c.first().isUpperCase() != typedUpper) return@mapNotNull null
                val d = typoDistance(t, cl)
                val budget = typoBudget(maxOf(t.length, cl.length))
                when {
                    d <= budget && d < t.length -> c to d
                    t.length >= 4 && cl[0] == t[0] && cl.length - t.length in 1..3 && isSubsequence(t, cl) -> c to budget + 1
                    else -> null
                }
            }
            .sortedWith(compareBy<Pair<String, Int>>({ it.second }, { kotlin.math.abs(it.first.length - typed.length) }, { it.first }))
            .take(maxResults)
            .map { it.first }
            .toList()
    }

    private fun isSubsequence(small: String, big: String): Boolean {
        var i = 0
        for (ch in big) if (i < small.length && small[i] == ch) i++
        return i == small.length
    }

        fun findSimilar(
        target: String,
        candidates: List<String>,
        maxDistance: Int = 3,
        maxResults: Int = 3
    ): List<String> {
        if (candidates.isEmpty()) return emptyList()

        return candidates
            .map { it to levenshteinDistance(target, it) }
            .filter { (_, distance) -> distance <= maxDistance }
            .sortedBy { (_, distance) -> distance }
            .take(maxResults)
            .map { (name, _) -> name }
    }

        fun suggestDidYouMean(
        target: String,
        candidates: List<String>,
        maxSuggestions: Int = 3
    ): String? {
        val similar = findSimilar(target, candidates, maxDistance = 3, maxResults = maxSuggestions)
        return when {
            similar.isEmpty() -> null
            similar.size == 1 -> "Did you mean '${similar[0]}'?"
            else -> "Did you mean: ${similar.joinToString(" or ") { "'$it'" }}?"
        }
    }

        fun suggestOrList(
        target: String,
        candidates: List<String>,
        itemName: String = "options",
        maxShow: Int = 5
    ): String {
        val suggestion = suggestDidYouMean(target, candidates)
        if (suggestion != null) return suggestion

        return when {
            candidates.isEmpty() -> "No $itemName available"
            candidates.size <= maxShow -> "Available $itemName: ${candidates.joinToString(", ") { "'$it'" }}"
            else -> "Available $itemName: ${candidates.take(maxShow).joinToString(", ") { "'$it'" }}, ..."
        }
    }
}
