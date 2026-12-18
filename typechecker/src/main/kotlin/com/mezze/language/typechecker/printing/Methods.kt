package com.mezze.language.typechecker.printing

import com.mezze.language.ast.MezzeType
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.util.receiverTypeNames

/**
 * The methods a value has, as a diagnostic lists them when a member read or called off it is none of them: the inherent
 * methods of its type and the operations of every ability with an impl for it, as the program's scope has them.
 */
internal object Methods {
    /** The methods a value of type [t] has here, sorted; empty where its type names none. */
    fun of(t: MezzeType, context: TypingContext, registry: DeclarationRegistry): List<String> {
        val names = receiverTypeNames(t)
        if (names.isEmpty()) return emptyList()
        val out = java.util.TreeSet(context.inherentMethodNames(names))
        for ((ability, ops) in context.abilityOperationNames()) {
            // An operator's ability (`==` is `Eq.eq`, `+` is `NumAdd.add`) is used through the operator, not as a method.
            if (ability in OPERATOR_ABILITIES) continue
            if (abilityImplsFor(context, registry, ability).any { it.targetTypes.lastOrNull() in names }) out += ops
        }
        return out.filterNot { it.startsWith("_") }
    }

    /**
     * The method [member] was meant as, of [methods]: the name another language gives it (`length`, `toString`), else a
     * spelling one or two letters off. Null where none is near.
     */
    fun meant(member: String, methods: Collection<String>): String? {
        HABITS[member.lowercase()]?.firstOrNull { it in methods }?.let { return it }
        return methods.filter { it != member }
            .map { it to distance(member, it) }
            .filter { (n, d) -> d <= (if (minOf(n.length, member.length) <= 4) 1 else 2) }
            .minWithOrNull(compareBy<Pair<String, Int>> { it.second }.thenBy { it.first })?.first
    }

    private val OPERATOR_ABILITIES: Set<String> =
        com.mezze.language.ast.OperatorMapping.OpAbility.entries.mapTo(HashSet()) { it.name } + setOf("Hash", "NumZero", "NumOne")

    /** Edits from [a] to [b], a swap of two letters side by side counted as one: `aera` is one from `area`. */
    fun distance(a: String, b: String): Int {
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

    /** The name a method has in other languages, and what Mezze calls it. */
    private val HABITS: Map<String, List<String>> = mapOf(
        "length" to listOf("size"), "len" to listOf("size"), "count" to listOf("size"),
        "tostring" to listOf("to_str"), "to_string" to listOf("to_str"), "str" to listOf("to_str"), "tostr" to listOf("to_str"),
        "isempty" to listOf("is_empty"), "empty" to listOf("is_empty"),
    )

    /** [methods] as a hint lists them: all where few, else those nearest [member] first. */
    fun listed(member: String, methods: List<String>, max: Int = 12): String {
        val shown = if (methods.size <= max) methods
            else methods.sortedBy { distance(member, it) }.take(max).sorted()
        return shown.joinToString(", ") { "`$it`" } + if (methods.size > shown.size) ", …" else ""
    }

    /** The name a type goes by in a sentence about its methods: `Seq` for `[Int]`, `Result` for `Result Int Str`. */
    fun owner(t: MezzeType): String = when (t) {
        is MezzeType.TypeApplication -> t.constructor
        is MezzeType.VariantType -> t.identity.displayNameOrNull() ?: Shown.type(t)
        is MezzeType.RecordType -> t.identity.displayNameOrNull() ?: Shown.type(t)
        else -> Shown.type(t)
    }
}
