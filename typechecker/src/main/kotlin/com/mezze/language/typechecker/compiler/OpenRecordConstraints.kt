package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypeKind
import com.mezze.language.typedast.TypeParam
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedVar

/**
 * A function whose constraint is over a record its parameter is — `{ r: { name: Str, ...'r } } with Label { name: Str,
 * ...'r } -> Str` — takes the impl for the record its caller passes, as one over `'a` does (USER 2026-12-13). Lowering
 * passes dictionaries by type variable: the function's slot, its body's dispatch, a specialisation's type arguments and
 * each caller's choice of impl are all keyed by one. So lowering alone gives each such record a variable of its own
 * wherever the function's types hold it, the tree as it was otherwise: the body's `r.label {}` dispatches through the
 * slot, a call binds the variable to the whole record it passes and chooses the impl for that record, and a caller that
 * is general itself forwards its own. Field reads and spreads are by name and do not change.
 *
 * The record's variable takes the place of the scheme's variables only the record held (`{ name: 'a, ...'r }`'s `'a`),
 * so a call's instantiation, listed in the scheme's old order, is dropped: the call's types say what each is.
 */
object OpenRecordConstraints {

    /** [modules], lowered together: a call in one of them may be of a function another declares. */
    fun lowered(modules: List<TypedModule>): List<TypedModule> {
        val retyped = HashSet<Hash>()
        for (m in modules) for (d in m.decls) if (d is TypedLetDecl && rowsOf(d).isNotEmpty()) retyped += d.hash
        if (retyped.isEmpty()) return modules
        val keeps: (TypedCall) -> Boolean = { c -> ((c.function as? TypedVar)?.binding as? BindingRef.ByHash)?.hash !in retyped }
        return modules.map { m ->
            m.copy(decls = m.decls.map { d ->
                when {
                    d !is TypedLetDecl -> d
                    d.hash in retyped -> lowered(d, keeps)
                    else -> d.copy(value = com.mezze.language.typechecker.mono.TypeSubstitution.mapTypes(d.value, keeps) { it })
                }
            })
        }
    }

    private fun lowered(d: TypedLetDecl, keeps: (TypedCall) -> Boolean): TypedLetDecl {
        val vars = LinkedHashMap<String, MezzeType.VarType>()
        for (r in rowsOf(d)) vars[r] = MezzeType.VarType(TypeVar("'open_${r.filter { it.isLetterOrDigit() }}_${vars.size}", 0, 0))
        fun retype(t: MezzeType): MezzeType {
            if (t is MezzeType.RecordType) t.rowVar?.let { r -> vars[r.name]?.let { return it } }
            if (t.isGround) return t
            return t.transformChildren(::retype)
        }
        val type = retype(d.scheme.type)
        val left = HashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(type, it) }.mapTo(HashSet()) { it.name }
        val own = vars.values.map { TypeParam(it.variable.name, TypeKind.Star) }
        val scheme = d.scheme.copy(
            typeParams = d.scheme.typeParams.filter { it.name in left } + own,
            abilityConstraints = d.scheme.abilityConstraints.map { c -> c.copy(typeArgs = c.typeArgs.map(::retype)) },
            type = type,
        )
        // The declaration's own list is the one specialisation reads. The record's variable is not in it: a call's types
        // bind it to the record as the call site sees it, which may be the record with the rows the call's own
        // inference left open closed — `{ name: Str }` for `{ name, age }`, the wrong impl. The call passes the dictionary
        // its own record chooses instead. A variable only the record held is gone from it too, so no specialisation
        // binds that one and leaves the record's unbound.
        return d.copy(
            typeParams = d.typeParams.filter { it.name in left },
            value = com.mezze.language.typechecker.mono.TypeSubstitution.mapTypes(d.value, keeps, ::retype),
            scheme = scheme,
        )
    }

    /** The rows of the records [d]'s own constraints are over: each the record a parameter is. */
    private fun rowsOf(d: TypedLetDecl): List<String> {
        val fn = d.scheme.type as? MezzeType.FunctionType ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (c in fn.abilityConstraints) for (a in c.typeArgs) (a as? MezzeType.RecordType)?.rowVar?.let { out += it.name }
        return out.toList()
    }
}
