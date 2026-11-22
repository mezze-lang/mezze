package com.mezze.language.typechecker.emit

import com.mezze.language.typedast.*

/** Whether [expr] mentions the binding [name]: what makes a local `let` of a lambda recursive. */
internal fun refsName(expr: TypedExpr, name: String): Boolean {
    if (expr is TypedVar && expr.name == name) return true
    when (expr) {
        is TypedLambda -> if (refsName(expr.body, name)) return true
        is TypedCall -> {
            if (refsName(expr.function, name)) return true
            if (refsName(expr.arg, name)) return true
        }
        is TypedIf -> {
            if (refsName(expr.condition, name)) return true
            if (refsName(expr.thenBranch, name)) return true
            if (refsName(expr.elseBranch, name)) return true
        }
        is TypedRecord -> {
            for (entry in expr.entries) {
                when (entry) {
                    is TypedRecordEntry.Field -> if (refsName(entry.value, name)) return true
                    is TypedRecordEntry.Spread -> if (refsName(entry.expr, name)) return true
                }
            }
        }
        is TypedFieldAccess -> if (refsName(expr.record, name)) return true
        is TypedBlock -> {
            for (stmt in expr.statements) {
                when (stmt) {
                    is TypedStatement.Let -> if (refsName(stmt.value, name)) return true
                    is TypedStatement.Expr -> if (refsName(stmt.expr, name)) return true
                }
            }
            if (refsName(expr.result, name)) return true
        }
        is TypedMatch -> {
            if (refsName(expr.scrutinee, name)) return true
            for (case in expr.cases) {
                if (refsName(case.body, name)) return true
                val guard = case.guard
                if (guard != null && refsName(guard, name)) return true
            }
        }
        is TypedRecordUpdate -> {
            if (refsName(expr.record, name)) return true
            for (u in expr.updates) {
                when (u) {
                    is TypedRecordEntry.Field -> if (refsName(u.value, name)) return true
                    is TypedRecordEntry.Spread -> if (refsName(u.expr, name)) return true
                }
            }
        }
        else -> {}  // other types (literals, etc) — assume no recursion
    }
    return false
}
