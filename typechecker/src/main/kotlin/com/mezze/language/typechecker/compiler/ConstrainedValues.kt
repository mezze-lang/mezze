package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.MezzeType
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule

/**
 * A top-level value whose type keeps a constraint (`r : 'a with Convert 'a Int`) needs the impl a use settles,
 * and only the use knows it. The tree says what the program means — a value; lowering alone builds it as a function
 * of no parameters taking the dictionaries, `{} with Convert 'a Int -> 'a`.
 */
object ConstrainedValues {
    fun isConstrainedValue(d: TypedLetDecl): Boolean =
        d.scheme.abilityConstraints.isNotEmpty() && d.scheme.type !is MezzeType.FunctionType && d.value !is TypedLambda

    /** [d]'s type as a reader sees it: a constrained value's with the constraints its scheme keeps, named from [module] and the standard library. */
    fun shown(d: TypedLetDecl, module: TypedModule): String {
        if (!isConstrainedValue(d)) return com.mezze.language.ast.prettyPrintType(d.scheme.type)
        val names = HashMap<com.mezze.language.typedast.Hash, String>()
        for (a in module.abilityDecls) names[a.hash] = a.name
        for (m in com.mezze.language.typechecker.PrecompiledStdlib.stdlibTypedModules.values) for (a in m.abilityDecls) names.putIfAbsent(a.hash, a.name)
        val constraints = d.scheme.abilityConstraints.map { c -> MezzeType.FunctionAbilityConstraint(names[c.abilityHash] ?: c.abilityHash.hex.take(8), c.typeArgs, abilityHash = c.abilityHash) }
        return com.mezze.language.ast.prettyPrintScheme(d.scheme.type, constraints)
    }

    internal fun lowered(m: TypedModule): TypedModule {
        if (m.decls.none { it is TypedLetDecl && isConstrainedValue(it) }) return m
        return m.copy(decls = m.decls.map { d -> if (d is TypedLetDecl && isConstrainedValue(d)) thunk(d) else d })
    }

    private fun thunk(d: TypedLetDecl): TypedLetDecl {
        val constraints = d.scheme.abilityConstraints.map { c -> MezzeType.FunctionAbilityConstraint("", c.typeArgs, abilityHash = c.abilityHash) }
        val type = MezzeType.FunctionType(MezzeType.RecordType(emptyMap()), d.scheme.type, null, constraints)
        return d.copy(value = TypedLambda(emptyList(), d.value, emptyList(), type, d.value.loc))
    }
}
