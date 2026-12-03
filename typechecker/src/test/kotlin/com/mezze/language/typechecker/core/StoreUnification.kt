package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.collectTypeVariables
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.types.substituteTypeVars

/** What making two types one came to: the type each of their variables stands for, or why they cannot be one. */
sealed class UnificationResult {
    class Success(val substitution: Substitution) : UnificationResult()
    class Failure(val message: String) : UnificationResult()
}

/**
 * [a] and [b] made one type by the inference core's [Store], for tests of what unification holds: every variable the
 * two write stands for any type here, as a variable inference made does.
 */
fun unify(a: MezzeType, b: MezzeType, registry: DeclarationRegistry = DeclarationRegistry.EMPTY): UnificationResult {
    val s = Store(registry)
    val vars = LinkedHashSet<TypeVar>()
    collectTypeVariables(a, vars)
    collectTypeVariables(b, vars)
    val metas = LinkedHashMap<TypeVar, MezzeType>()
    for (v in vars) metas[v] = s.fresh()
    try {
        s.unify(substituteTypeVars(a, metas), substituteTypeVars(b, metas))
        s.drain()
    } catch (e: TypeError) {
        return UnificationResult.Failure(e.message ?: e.kind)
    } catch (e: Unsupported) {
        return UnificationResult.Failure(e.reason)
    }
    // Each variable as what it came to; one still open is the first of the two's variables that came to it.
    val back = HashMap<TypeVar, MezzeType>()
    for ((v, m) in metas) (s.resolve(m) as? MezzeType.VarType)?.let { back.putIfAbsent(it.variable, MezzeType.VarType(v)) }
    val bindings = LinkedHashMap<TypeVar, MezzeType>()
    for ((v, m) in metas) {
        val resolved = s.resolve(m).let { if (back.isEmpty()) it else substituteTypeVars(it, back) }
        if (resolved != MezzeType.VarType(v)) bindings[v] = resolved
    }
    return UnificationResult.Success(Substitution(bindings))
}
