package com.mezze.language.typechecker.validation

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedMetadata
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedBlock
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedStatement
import com.mezze.language.typedast.forEachChild

/**
 * [WarningCode.W0307_DROPPED_MUST_USE]: a value whose type's declaration carries
 * `#{ must_use: "…" }` is dropped as a bare `do` statement.
 *
 * The case it exists for is a task's `Promise`: `Async.spawn { … }` written as a
 * statement throws away the only handle on how the task ended, so a failure in it
 * is never seen. The stdlib marks `Promise`; any type can be marked the same way,
 * and the type is recognised by its declaration's hash, never its name.
 *
 * Only a statement whose value is thrown away is reported: a `let` binding, the
 * block's result, an argument are all uses.
 */
object MustUseLinter {

    data class Finding(val message: String, val loc: Loc, val code: WarningCode)

    fun lint(typed: TypedModule, parsed: ParsedModule, imported: Map<Hash, ParsedMetadata>): List<Finding> {
        val advice: Map<Hash, String> = (imported + DeprecationLinter.localMetadata(parsed))
            .mapNotNull { (h, m) -> m.mustUse?.let { h to it } }.toMap()
        if (advice.isEmpty()) return emptyList()

        val findings = mutableListOf<Finding>()
        fun walk(e: TypedExpr) {
            if (e is TypedBlock) {
                for (stmt in e.statements) {
                    if (stmt !is TypedStatement.Expr) continue
                    val (hash, name) = declared(stmt.expr.type) ?: continue
                    val say = advice[hash] ?: continue
                    findings += Finding("This `$name` is dropped: $say", stmt.loc, WarningCode.W0307_DROPPED_MUST_USE)
                }
            }
            e.forEachChild { walk(it) }
        }

        for (decl in typed.decls) if (decl is TypedLetDecl) walk(decl.value)
        for (impl in typed.abilityImpls) impl.operations.values.forEach { walk(it) }
        for (performer in typed.performerDecls) performer.operations.values.forEach { walk(it) }
        return findings
    }

    /** The declaration a type names, with its display name: a newtype or an applied declared type. */
    private fun declared(t: MezzeType): Pair<Hash, String>? = when (t) {
        is MezzeType.NewtypeType -> (t.identity as? TypeIdentity.Declared)?.let { it.hash to t.name }
        is MezzeType.TypeApplication -> (t.identity as? TypeIdentity.Declared)?.let { it.hash to t.constructor }
        is MezzeType.VariantType -> (t.identity as? TypeIdentity.Declared)?.let { it.hash to it.displayName }
        is MezzeType.RecordType -> (t.identity as? TypeIdentity.Declared)?.let { it.hash to it.displayName }
        else -> null
    }
}
