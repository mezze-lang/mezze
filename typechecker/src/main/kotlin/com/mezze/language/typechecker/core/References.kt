package com.mezze.language.typechecker.core

import com.mezze.language.parsedast.*

// The names an expression uses: what orders a module's declarations into groups (Checker), and what
// says which declarations use one that failed to check (FailedDeclarations).

/** Each unqualified name [e] uses that no binder around it shadows. */
internal fun references(e: ParsedExpr, bound: Set<String>, use: (String) -> Unit) {
    val scope = Bound()
    for (n in bound) scope.add(n)
    references(e, scope, use)
}

/**
 * The names bound around the expression being walked: one table, each binder adding its names on the way in and
 * taking them off on the way out. (A new set per binder — the names around it, copied, plus its own — was the square
 * of the nesting: a thousand lambdas, one inside the next, copied half a million names.)
 */
internal class Bound {
    private val count = HashMap<String, Int>()
    operator fun contains(n: String): Boolean = count.containsKey(n)
    fun add(n: String) { count.merge(n, 1, Int::plus) }
    fun remove(n: String) { count.compute(n) { _, c -> if (c == null || c <= 1) null else c - 1 } }
    inline fun <T> with(names: Collection<String>, body: () -> T): T {
        for (n in names) add(n)
        try { return body() } finally { for (n in names) remove(n) }
    }
}

internal fun references(e: ParsedExpr, bound: Bound, use: (String) -> Unit) {
    when (e) {
        is ParsedIdentifier -> if (e.qualifier == null && e.localName !in bound) use(e.localName)
        is ParsedMacroCall -> references(e.compiled(), bound, use)
        is ParsedLambda -> {
            val params = when (val p = e.params) {
                is ParsedLambdaParams.Untyped -> p.names
                is ParsedLambdaParams.Typed -> p.fields.map { it.name }
            }
            bound.with(params) { references(e.body, bound, use) }
        }
        is ParsedDo -> {
            // Each `let` adds its names for what follows it in the block.
            val added = ArrayList<String>()
            try {
                for (st in e.statements) when (st) {
                    is ParsedStatement.Let -> {
                        references(st.value, bound, use)
                        for (n in st.pattern.extractBindings()) { bound.add(n); added.add(n) }
                    }
                    is ParsedStatement.Expr -> references(st.expr, bound, use)
                }
                references(e.result, bound, use)
            } finally { for (n in added) bound.remove(n) }
        }
        is ParsedMatch -> {
            references(e.scrutinee, bound, use)
            for (case in e.cases) {
                val added = ArrayList<String>()
                try {
                    for (n in case.patterns.flatMap { it.extractBindings() }) { bound.add(n); added.add(n) }
                    case.guard?.let { references(it, bound, use) }
                    for (g in case.altGuards) g?.let { references(it, bound, use) }
                    for (g in case.ifLetBindings) { references(g.expr, bound, use); for (n in g.pattern.extractBindings()) { bound.add(n); added.add(n) } }
                    references(case.body, bound, use)
                } finally { for (n in added) bound.remove(n) }
            }
        }
        is ParsedRecordLit -> for (en in e.entries) when (en) {
            is ParsedRecordEntry.Field -> en.value?.let { references(it, bound, use) } ?: run { if (en.name !in bound) use(en.name) }
            is ParsedRecordEntry.Spread -> references(en.expr, bound, use)
        }
        else -> e.forEachChild { references(it, bound, use) }
    }
}
