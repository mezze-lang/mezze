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
 * The variable is one of the function's type parameters, so a call whose record is known is specialised for it, as a
 * call of an `'a` function is for its type: the callee's type at each call says the variable is the whole record the
 * call's argument is ([atCall]). It runs before the entry function is built from the module's declarations, so that
 * function's copies of their bodies are lowered too.
 *
 * The record's variable takes the place of the scheme's variables only the record held (`{ name: 'a, ...'r }`'s `'a`),
 * so a call's instantiation, listed in the scheme's old order, is dropped: the call's types say what each is.
 */
object OpenRecordConstraints {

    /**
     * [modules], lowered together: a call in one of them may be of a function another declares. Each call of a function
     * retyped here goes into [sites]: the solver's arrow for it holds the record with the call's open rows closed, and is
     * not to be read for it (see [atCall]).
     */
    fun lowered(modules: List<TypedModule>, sites: MutableSet<com.mezze.language.parsedast.Loc>? = null): List<TypedModule> {
        val retyped = HashMap<Hash, Retyped>()
        for (m in modules) for (d in m.decls) if (d is TypedLetDecl && rowsOf(d).isNotEmpty()) retyped[d.hash] = retyped(d)
        if (retyped.isEmpty()) return modules
        fun callee(c: TypedCall) = ((c.function as? TypedVar)?.binding as? BindingRef.ByHash)?.hash?.let(retyped::get)
        val keeps: (TypedCall) -> Boolean = { c -> callee(c) == null }
        val call: (TypedCall) -> TypedCall = { c -> callee(c)?.let { r -> sites?.add(c.loc); atCall(r, c) } ?: c }
        return modules.map { m ->
            m.copy(decls = m.decls.map { d ->
                when {
                    d !is TypedLetDecl -> d
                    else -> retyped[d.hash]?.let { r -> lowered(d, r, keeps, call) }
                        ?: d.copy(value = com.mezze.language.typechecker.mono.TypeSubstitution.mapTypes(d.value, keeps, call) { it })
                }
            })
        }
    }

    /** A function's types with each record its constraints are over a variable of its own ([vars], by the record's row). */
    private class Retyped(val vars: Map<String, MezzeType.VarType>, val type: MezzeType, val retype: (MezzeType) -> MezzeType)

    private fun retyped(d: TypedLetDecl): Retyped {
        val vars = LinkedHashMap<String, MezzeType.VarType>()
        // Named for the declaration too: a specialisation substitutes by name, and a caller's body holds its callee's types.
        val tag = d.hash.hex.take(10)
        for (r in rowsOf(d)) vars[r] = MezzeType.VarType(TypeVar("'open_${tag}_${r.filter { it.isLetterOrDigit() }}_${vars.size}", 0, 0))
        fun retype(t: MezzeType): MezzeType {
            if (t is MezzeType.RecordType) t.rowVar?.let { r -> vars[r.name]?.let { return it } }
            if (t.isGround) return t
            return t.transformChildren(::retype)
        }
        return Retyped(vars, retype(d.scheme.type), ::retype)
    }

    private fun lowered(d: TypedLetDecl, r: Retyped, keeps: (TypedCall) -> Boolean, call: (TypedCall) -> TypedCall): TypedLetDecl {
        val type = r.type
        val left = HashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(type, it) }.mapTo(HashSet()) { it.name }
        val own = r.vars.values.map { TypeParam(it.variable.name, TypeKind.Star) }
        val scheme = d.scheme.copy(
            typeParams = d.scheme.typeParams.filter { it.name in left } + own,
            abilityConstraints = d.scheme.abilityConstraints.map { c -> c.copy(typeArgs = c.typeArgs.map(r.retype)) },
            type = type,
        )
        // The declaration's own list is the one specialisation reads, and each record's variable is in it: a call is
        // specialised for the whole record it passes ([atCall]), as a call of an `'a` function is for its type.
        return d.copy(
            typeParams = d.typeParams.filter { it.name in left } + own,
            value = com.mezze.language.typechecker.mono.TypeSubstitution.mapTypes(d.value, keeps, call, r.retype),
            scheme = scheme,
        )
    }

    /**
     * [c], a call of a function [r] retyped, with the callee's type at it saying what each record's variable is: the whole
     * record the call passes, read off its argument. What the call's own types say of the record is not it: the rows the
     * call's inference left open are closed there (`{ name: Str }` for `{ name, age }`), and that record chooses the wrong
     * impl. Each other variable is what the call's types say.
     */
    private fun atCall(r: Retyped, c: TypedCall): TypedCall {
        val fn = c.function as TypedVar
        val retyped = r.type as? MezzeType.FunctionType ?: return c
        val bound = HashMap<TypeVar, MezzeType>()
        val own = r.vars.values.mapTo(HashSet()) { it.variable }
        bind(retyped.paramType, c.arg.type, bound)
        bound.keys.retainAll(own)
        if (bound.size != own.size) return c
        bind(retyped, fn.type, bound)
        val at = com.mezze.language.ast.solving.Substitution(bound).apply(retyped)
        return c.copy(function = fn.copy(type = at))
    }

    /** What each variable of [pattern] is where [actual] has the same shape. */
    private fun bind(pattern: MezzeType, actual: MezzeType, into: MutableMap<TypeVar, MezzeType>) {
        when {
            pattern is MezzeType.VarType -> if (actual !is MezzeType.VarType || actual.variable != pattern.variable) into.putIfAbsent(pattern.variable, actual)
            pattern is MezzeType.FunctionType && actual is MezzeType.FunctionType -> {
                bind(pattern.paramType, actual.paramType, into); bind(pattern.returnType, actual.returnType, into)
            }
            pattern is MezzeType.RecordType && actual is MezzeType.RecordType -> {
                for ((k, v) in pattern.fields) actual.fields[k]?.let { bind(v, it, into) }
                if (pattern.typeArgs.size == actual.typeArgs.size) pattern.typeArgs.zip(actual.typeArgs).forEach { (p, a) -> bind(p, a, into) }
            }
            pattern is MezzeType.TypeApplication && actual is MezzeType.TypeApplication && pattern.args.size == actual.args.size ->
                pattern.args.zip(actual.args).forEach { (p, a) -> bind(p, a, into) }
            pattern is MezzeType.VariantType && actual is MezzeType.VariantType -> {
                for ((k, v) in pattern.constructors) { val a = actual.constructors[k]; if (v != null && a != null) bind(v, a, into) }
                if (pattern.typeArgs.size == actual.typeArgs.size) pattern.typeArgs.zip(actual.typeArgs).forEach { (p, a) -> bind(p, a, into) }
            }
            else -> Unit
        }
    }

    /** The rows of the records [d]'s own constraints are over: each the record a parameter is. */
    private fun rowsOf(d: TypedLetDecl): List<String> {
        val fn = d.scheme.type as? MezzeType.FunctionType ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (c in fn.abilityConstraints) for (a in c.typeArgs) (a as? MezzeType.RecordType)?.rowVar?.let { out += it.name }
        return out.toList()
    }
}
