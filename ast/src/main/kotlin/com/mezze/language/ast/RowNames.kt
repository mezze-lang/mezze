package com.mezze.language.ast

/**
 * The names an open record's row is printed with: `...` alone where the row is
 * written out once in the printed type, `...'name` where it is written out more
 * than once — the same fields, whatever they are, in each place.
 *
 *     { r: { name: 'a, ... } } -> 'a
 *     { person: { name: 'a, ...'person }, new_name: 'a } -> { name: 'a, ...'person }
 *
 * A shared row is named after the parameter it is first written under, in
 * reading order — for a record nested in a parameter, the field that holds it
 * (USER, 2026-12-12). A name another variable or row already prints as takes a
 * number (`'person2`). A shared row no parameter holds is `'r`, `'s`, … in
 * reading order. The names are the printer's alone: a row variable's own name
 * is never shown, never hashed, and renaming a parameter changes nothing but
 * this text.
 */
internal object RowNames {
    private val current = ThreadLocal<Map<RowVar, String>?>()

    /** The printed name of [row]'s `...`, or null where it is written once. */
    fun of(row: RowVar): String? = current.get()?.get(row)

    /**
     * [body] printing [roots] with each shared row named, avoiding [taken] (the
     * type variables' printed names). A print inside another — an alias's
     * arguments, a pair's second type — uses the outermost one's names.
     */
    fun <R> naming(roots: List<MezzeType>, taken: Collection<String>, body: () -> R): R {
        if (current.get() != null) return body()
        val names = rowNamesFor(roots, taken)
        if (names.isEmpty()) return body()
        current.set(names)
        try { return body() } finally { current.set(null) }
    }
}

/** The name each record row written out more than once in [roots] prints as. */
internal fun rowNamesFor(roots: List<MezzeType>, taken: Collection<String>): Map<RowVar, String> {
    val shared = sharedRows(roots)
    val written = writtenRows(roots)
    if (shared.isEmpty() && written.isEmpty()) return emptyMap()
    val used = HashSet<String>(taken)
    val names = LinkedHashMap<RowVar, String>()
    fun claim(row: RowVar, base: String) {
        if (row in names) return
        var n = "'$base"
        var i = 2
        while (n in used) n = "'$base${i++}"
        used += n
        names[row] = n
    }
    // A row the program wrote a name for keeps it (`...'person`), written once or more.
    for (row in written) claim(row, row.writtenName!!)
    // Shared rows under a parameter, in reading order, take that parameter's (or the holding field's) name.
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
    fun walk(t: MezzeType, field: String?) {
        // A part met again was named the first time: a type is a graph, and this ends the walk over it.
        if (t !is MezzeType.VarType && !seen.add(t)) return
        when (t) {
            is MezzeType.FunctionType -> {
                val p = t.paramType
                if (p is MezzeType.RecordType && writtenOut(p, shared)) {
                    for ((k, v) in p.fields) walk(v, k)
                    p.rowVar?.let { if (it in shared && field != null) claim(it, field) }
                } else walk(p, field)
                walk(t.returnType, null)
                for (c in printedConstraints(t)) { c.typeArgs.forEach { walk(it, null) }; c.associatedTypeBindings.values.forEach { walk(it, null) } }
            }
            is MezzeType.RecordType -> {
                if (!writtenOut(t, shared)) { t.typeArgs.forEach { walk(it, field) }; return }
                for ((k, v) in t.fields) walk(v, if (field != null) k else null)
                t.rowVar?.let { if (it in shared && field != null) claim(it, field.removePrefix("'")) }
            }
            else -> printedChildren(t) { walk(it, field) }
        }
    }
    roots.forEach { walk(it, null) }
    // The rest, wherever they are first written, in reading order: 'r, 's, … and on.
    val order = LinkedHashSet<RowVar>()
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
    fun inOrder(t: MezzeType) {
        if (!visited.add(t)) return
        when (t) {
            is MezzeType.RecordType -> {
                if (!writtenOut(t, shared)) { t.typeArgs.forEach(::inOrder); return }
                t.fields.values.forEach(::inOrder)
                t.rowVar?.let { if (it in shared) order += it }
            }
            else -> printedChildren(t, ::inOrder)
        }
    }
    roots.forEach(::inOrder)
    var next = 0
    for (row in order) if (row !in names) {
        while (true) {
            val base = fallbackRowName(next++)
            if ("'$base" !in used) { claim(row, base); break }
        }
    }
    return names
}

/** The record rows in [roots] the program wrote a name for, in reading order. */
private fun writtenRows(roots: List<MezzeType>): Set<RowVar> {
    val out = LinkedHashSet<RowVar>()
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
    fun walk(t: MezzeType) {
        if (!visited.add(t)) return
        if (t is MezzeType.RecordType) {
            if (t.identity.displayNameOrNull() != null && !t.outgrown) { t.typeArgs.forEach(::walk); return }
            t.fields.values.forEach(::walk)
            t.rowVar?.let { if (it.writtenName != null) out += it }
        } else printedChildren(t, ::walk)
    }
    roots.forEach(::walk)
    return out
}

/**
 * Whether the printer writes [t]'s fields out: an anonymous record, or a named one whose open row is written out more
 * than once ([shared]) — `{ r: Named } -> { ...r, name = "x" }` prints `{ r: { name: Str, ...'r } } -> { name: Str, ...'r }`.
 */
private fun writtenOut(t: MezzeType.RecordType, shared: Set<RowVar>): Boolean =
    t.identity.displayNameOrNull() == null || t.outgrown || (t.rowVar != null && t.rowVar in shared)

/** 'r, 's, … 'z, then 'r1, 's1, … */
private fun fallbackRowName(i: Int): String {
    val letters = "rstuvwxyz"
    return letters[i % letters.length].toString() + (if (i >= letters.length) (i / letters.length).toString() else "")
}

/** The record rows written out more than once in [roots], as the printer writes them out. */
private fun sharedRows(roots: List<MezzeType>): Set<RowVar> {
    val count = HashMap<RowVar, Int>()
    // Each part's rows, once: a part met again (a type is a graph) writes all of them out again.
    val under = java.util.IdentityHashMap<MezzeType, Set<RowVar>>()
    fun walk(t: MezzeType): Set<RowVar> {
        under[t]?.let { rs -> for (r in rs) count[r] = 2; return rs }
        val rs = LinkedHashSet<RowVar>()
        if (t is MezzeType.RecordType) {
            if (t.identity.displayNameOrNull() != null && !t.outgrown) {
                // A named type's own open row counts too: written out more than once, the name is written out with it ([writtenOut]).
                t.rowVar?.let { rs += it; count.merge(it, 1, Int::plus) }
                t.typeArgs.forEach { rs += walk(it) }
            } else {
                t.rowVar?.let { rs += it; count.merge(it, 1, Int::plus) }
                t.fields.values.forEach { rs += walk(it) }
            }
        } else printedChildren(t) { rs += walk(it) }
        under[t] = rs
        return rs
    }
    roots.forEach { walk(it) }
    return count.filterValues { it > 1 }.keys
}

/** The constraints a function type is printed with: those over a variable. */
private fun printedConstraints(t: MezzeType.FunctionType) = t.abilityConstraints.filter { c -> c.typeArgs.any { it is MezzeType.VarType } }

/** The parts of [t] the printer writes out, a record's fields aside. */
private fun printedChildren(t: MezzeType, each: (MezzeType) -> Unit) {
    when (t) {
        is MezzeType.FunctionType -> {
            each(t.paramType); each(t.returnType)
            for (c in printedConstraints(t)) { c.typeArgs.forEach(each); c.associatedTypeBindings.values.forEach(each) }
            t.effects?.let { e -> e.effectInstances.forEach { i -> i.associatedTypes.values.forEach(each) } }
        }
        is MezzeType.RecordType -> t.fields.values.forEach(each)
        is MezzeType.VariantType -> if (t.identity.displayNameOrNull() != null) t.typeArgs.forEach(each) else t.constructors.values.forEach { if (it != null) each(it) }
        is MezzeType.TypeApplication -> t.args.forEach(each)
        is MezzeType.NewtypeType -> Unit
        is MezzeType.EffectRow -> t.effectInstances.forEach { i -> i.associatedTypes.values.forEach(each) }
        else -> Unit
    }
}
