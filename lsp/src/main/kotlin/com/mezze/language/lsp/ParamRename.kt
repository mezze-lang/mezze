package com.mezze.language.lsp

import com.mezze.language.parsedast.*
import com.mezze.language.typedast.*
import org.eclipse.lsp4j.Range

/**
 * What renaming a function's PARAMETER needs to know about one module. A function takes one record and its
 * parameters are that record's fields: `greet { name = "Sam" }` passes `name`. So the parameter's name is written at
 * its binder, at its uses in the body, and as a field at every call — and, where the function's type is written out
 * (`let greet : { name: Str } -> Str = …`), in that annotation.
 */
internal object ParamFunctions {

    /** How the lambda holding a parameter is reached — what decides where its callers are. */
    sealed interface Owner {
        val lambda: TypedLambda
        /** The value of a top-level `let`: called by its hash from any module. */
        data class Top(val decl: TypedLetDecl, override val lambda: TypedLambda) : Owner
        /** The value of a `let` in a block: called by that binding, in this module. */
        data class Local(val name: String, val binder: Range, override val lambda: TypedLambda) : Owner
        /** The handler of operation [op] in a performer of an effect. */
        data class Performer(val perf: TypedPerformerDecl, val op: String, override val lambda: TypedLambda) : Owner
        /** The implementation of operation [op] in an ability impl. */
        data class Impl(val impl: TypedAbilityImpl, val op: String, override val lambda: TypedLambda) : Owner
        /** A lambda no binding names: passed, stored or returned as it is written. */
        data class Unbound(override val lambda: TypedLambda) : Owner
    }

    /** Where parameter [p] of [lambda] is named — the same place [Occurrences] binds it. */
    fun paramRange(lines: List<String>, lambda: TypedLambda, p: TypedParam): Range? =
        Occurrences.nameIn(lines, p.loc, p.name, last = false) ?: Occurrences.nameIn(lines, lambda.loc, p.name, last = false)

    private fun holds(lines: List<String>, lambda: TypedLambda, def: Range): Boolean =
        lambda.params.any { !it.name.startsWith("__") && paramRange(lines, lambda, it) == def }

    /** The lambda whose parameter is named at [def], and how it is bound. */
    fun ownerOf(typed: TypedModule, lines: List<String>, def: Range): Owner? {
        var found: Owner? = null
        fun visit(e: TypedExpr) {
            if (found != null) return
            if (e is TypedBlock) for (s in e.statements) {
                if (s is TypedStatement.Let && s.value is TypedLambda && holds(lines, s.value as TypedLambda, def)) {
                    val binder = Occurrences.nameIn(lines, s.loc, s.name, last = false)
                    found = if (binder != null) Owner.Local(s.name, binder, s.value as TypedLambda) else Owner.Unbound(s.value as TypedLambda)
                    return
                }
            }
            if (e is TypedLambda && holds(lines, e, def)) { found = Owner.Unbound(e); return }
            e.forEachChild { visit(it) }
        }
        for (d in typed.decls) {
            if (d !is TypedLetDecl) continue
            val v = d.value
            if (v is TypedLambda && holds(lines, v, def)) return Owner.Top(d, v)
            visit(v)
            found?.let { return it }
        }
        for (impl in typed.abilityImpls) for ((op, body) in impl.operations) {
            if (body is TypedLambda && holds(lines, body, def)) return Owner.Impl(impl, op, body)
            visit(body)
            found?.let { return it }
        }
        for (perf in typed.performerDecls) for ((op, body) in perf.operations) {
            if (body is TypedLambda && holds(lines, body, def)) return Owner.Performer(perf, op, body)
            visit(body)
            found?.let { return it }
        }
        return null
    }

    /** A call of a function named by a variable: [callee] is where that name is written, [arg] the record passed. */
    class Call(val callee: Range, val arg: TypedExpr, val loc: Loc)

    /** A call of an effect's operation (`Repo.find { … }`). */
    class OpCall(val effect: Hash, val op: String, val arg: TypedExpr, val loc: Loc)

    /** Every call of a named function in the module, by where its name is written; and every operation performed. */
    fun calls(typed: TypedModule, lines: List<String>): Pair<Map<Range, Call>, List<OpCall>> {
        val out = HashMap<Range, Call>()
        val ops = mutableListOf<OpCall>()
        fun visit(e: TypedExpr) {
            if (e is TypedCall) {
                val f = e.function
                if (f is TypedVar && f.binding !is BindingRef.Native && f.binding !is BindingRef.AbilityOp) {
                    Occurrences.nameIn(lines, f.loc, f.name.substringAfterLast("::"), last = true)?.let { out[it] = Call(it, e.arg, e.loc) }
                }
            }
            if (e is TypedPerformOp) ops += OpCall(e.effectHash, e.operationName, e.arg, e.loc)
            e.forEachChild { visit(it) }
        }
        for (d in typed.decls) if (d is TypedLetDecl) visit(d.value)
        for (impl in typed.abilityImpls) for (body in impl.operations.values) visit(body)
        for (perf in typed.performerDecls) for (body in perf.operations.values) visit(body)
        return out to ops
    }

    /** The `let` statement of a block that binds [name] at [binder], anywhere in [parsed]. */
    fun localLet(parsed: ParsedModule, lines: List<String>, name: String, binder: Range): ParsedStatement.Let? {
        var found: ParsedStatement.Let? = null
        fun visit(e: ParsedExpr) {
            if (found != null) return
            if (e is ParsedDo) for (s in e.statements) {
                if (s is ParsedStatement.Let && (s.pattern as? ParsedVariablePattern)?.name == name &&
                    Occurrences.nameIn(lines, s.pattern.loc, name, last = false) == binder) { found = s; return }
            }
            e.children().forEach(::visit)
        }
        for (d in parsed.decls) {
            when (d) {
                is ParsedLetDecl -> visit(d.value)
                is ParsedImplAbilityDecl -> d.operations.forEach { visit(it.implementation) }
                is ParsedPerformerDecl -> d.operations.forEach { visit(it.implementation) }
                else -> {}
            }
            found?.let { return it }
        }
        return found
    }

    /**
     * Where the function type written in [annotation] names parameter [name] (`{ name: Str } -> Str`), or why it
     * cannot be renamed there: [annotation] null is no annotation, so nothing to rename.
     */
    fun annotationField(lines: List<String>, annotation: ParsedTypeAnnotation?, name: String): Pair<Range?, String?> {
        if (annotation == null) return null to null
        val fn = annotation as? ParsedFunctionType
        val rec = fn?.paramType as? ParsedRecordType
        val entry = rec?.entries?.firstOrNull { it.name == name }
            ?: return null to "its type is written as `${annotationText(lines, annotation)}`, which does not list `$name` as a field to rename with it"
        val r = Occurrences.nameIn(lines, entry.loc, name, last = false)
            ?: return null to "the `$name` of its written type could not be found in the source"
        return r to null
    }

    private fun annotationText(lines: List<String>, t: ParsedTypeAnnotation): String {
        val l = t.loc
        if (l.startLine != l.endLine || l.startLine < 1 || l.startLine > lines.size) return "…"
        val text = lines[l.startLine - 1]
        return text.substring((l.startCol - 1).coerceIn(0, text.length), l.endCol.coerceIn(0, text.length)).ifBlank { "…" }
    }
}
