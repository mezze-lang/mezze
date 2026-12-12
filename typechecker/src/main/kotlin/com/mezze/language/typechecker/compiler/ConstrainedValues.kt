package com.mezze.language.typechecker.compiler

import com.mezze.language.ast.MezzeType
import com.mezze.language.typedast.BindingRef
import com.mezze.language.typedast.TypedCall
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLambda
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import com.mezze.language.typedast.TypedRecord
import com.mezze.language.typedast.TypedVar

/**
 * A top-level value whose type keeps a constraint (`r : 'a with Convert 'a Int`) needs the impl a use settles,
 * and only the use knows it. The tree says what the program means — a value; lowering alone builds it as a function
 * of no parameters taking the dictionaries, `{} with Convert 'a Int -> 'a`.
 */
object ConstrainedValues {
    fun isConstrainedValue(d: TypedLetDecl): Boolean =
        d.scheme.abilityConstraints.isNotEmpty() && !d.isLambda

    /** [d]'s type as a reader sees it: a constrained value's with the constraints its scheme keeps, named from [module], the standard library and the modules checked with it. */
    fun shown(d: TypedLetDecl, module: TypedModule): String {
        if (!isConstrainedValue(d)) return com.mezze.language.ast.prettyPrintType(d.scheme.type)
        val names = HashMap<com.mezze.language.typedast.Hash, String>()
        for (a in module.abilityDecls) names[a.hash] = a.name
        for (m in com.mezze.language.typechecker.PrecompiledStdlib.stdlibTypedModules.values) for (a in m.abilityDecls) names.putIfAbsent(a.hash, a.name)
        // An ability of a module this one imports from without naming the ability: its name from the checked modules.
        if (d.scheme.abilityConstraints.any { it.abilityHash !in names }) {
            for (a in com.mezze.language.typechecker.module.ModuleTypeChecker.cachedEffectsAndAbilities().second.values) a.contentHash?.let { names.putIfAbsent(it, a.name) }
        }
        val constraints = d.scheme.abilityConstraints.map { c -> MezzeType.FunctionAbilityConstraint(names[c.abilityHash] ?: c.abilityHash.hex.take(8), c.typeArgs, abilityHash = c.abilityHash) }
        return com.mezze.language.ast.prettyPrintScheme(d.scheme.type, constraints)
    }

    /**
     * A module precompiled once for every program — the standard library's — is lowered with no use in sight, so
     * nothing could choose the impl a constrained value of its runs with: such a value is refused there, by name.
     */
    fun refusePrecompiled(m: TypedModule, path: String) {
        val d = m.decls.firstOrNull { it is TypedLetDecl && isConstrainedValue(it) } as TypedLetDecl? ?: return
        throw IllegalStateException(
            "$path: `${d.name}` is a value whose type keeps a constraint (${shown(d, m)}), and a precompiled module " +
                "cannot hold one: nothing where it is lowered chooses the impl it runs with. Say its type " +
                "(`let ${d.name}: <Type> = …`), or make it a function (`let ${d.name} = {} -> …`)."
        )
    }

    /** Each constrained value of [modules], by its declaration's hash. */
    internal fun of(modules: Iterable<TypedModule>): Map<com.mezze.language.typedast.Hash, TypedLetDecl> {
        val out = HashMap<com.mezze.language.typedast.Hash, TypedLetDecl>()
        for (m in modules) for (d in m.decls) if (d is TypedLetDecl && isConstrainedValue(d)) out[d.hash] = d
        return out
    }

    /** [m] with each constrained value a thunk, and each use of one in [values] a call of it at the use's type. */
    internal fun lowered(
        m: TypedModule,
        values: Map<com.mezze.language.typedast.Hash, TypedLetDecl>,
        arrows: MutableMap<com.mezze.language.parsedast.Loc, MezzeType>,
    ): TypedModule {
        if (values.isEmpty()) return m
        return m.copy(decls = m.decls.map { d ->
            if (d !is TypedLetDecl) return@map d
            val used = d.copy(value = com.mezze.language.typechecker.mono.TypeSubstitution.mapVars(d.value) { v -> use(v, values, arrows) })
            when {
                isConstrainedValue(d) -> thunk(used)
                d.name == com.mezze.language.ast.MagicParams.ENTRY_FN -> used.copy(value = unbuilt(used.value, values))
                else -> used
            }
        })
    }

    /**
     * The module's own run of its declarations, without the constrained values: none is built where it is declared.
     * Each is built where it is used, with the impls that use settles — there, no use is in sight, and building one
     * would run its value with no dictionary at all.
     */
    private fun unbuilt(entry: TypedExpr, values: Map<com.mezze.language.typedast.Hash, TypedLetDecl>): TypedExpr {
        val block = entry as? com.mezze.language.typedast.TypedBlock ?: return entry
        return block.copy(statements = block.statements.filterNot { it is com.mezze.language.typedast.TypedStatement.Let && it.contentHash in values })
    }

    /** A use of a constrained value: a call of its thunk, its constraints at the types the use settled — the call's arrow, as a call site's. */
    private fun use(v: TypedVar, values: Map<com.mezze.language.typedast.Hash, TypedLetDecl>, arrows: MutableMap<com.mezze.language.parsedast.Loc, MezzeType>): TypedExpr? {
        val h = (v.binding as? BindingRef.ByHash)?.hash ?: return null
        val d = values[h] ?: return null
        val at = HashMap<com.mezze.language.ast.TypeVar, MezzeType>()
        bind(d.scheme.type, v.type, at)
        val sub = com.mezze.language.ast.solving.Substitution(at)
        val constraints = d.scheme.abilityConstraints.map { c -> MezzeType.FunctionAbilityConstraint("", c.typeArgs.map { sub.apply(it) }, abilityHash = c.abilityHash) }
        val arrow = MezzeType.FunctionType(MezzeType.RecordType(emptyMap()), v.type, null, constraints)
        arrows[v.loc] = arrow
        return TypedCall(v.copy(type = arrow), TypedRecord(emptyList(), MezzeType.RecordType(emptyMap()), v.loc), null, false, v.type, v.loc)
    }

    /** Each variable of [pattern] as [actual] has it, where the two have one shape. */
    private fun bind(pattern: MezzeType, actual: MezzeType, out: MutableMap<com.mezze.language.ast.TypeVar, MezzeType>) {
        when (pattern) {
            is MezzeType.VarType -> out.putIfAbsent(pattern.variable, actual)
            is MezzeType.FunctionType -> if (actual is MezzeType.FunctionType) {
                bind(pattern.paramType, actual.paramType, out); bind(pattern.returnType, actual.returnType, out)
                // A variable only a constraint names (`NumMul 'x Int` between two functions composed) is what the use's constraint has there.
                if (pattern.abilityConstraints.size == actual.abilityConstraints.size) for ((p, a) in pattern.abilityConstraints.zip(actual.abilityConstraints)) {
                    if (p.abilityHash != a.abilityHash || p.typeArgs.size != a.typeArgs.size) continue
                    for (i in p.typeArgs.indices) bind(p.typeArgs[i], a.typeArgs[i], out)
                    for ((k, t) in p.associatedTypeBindings) a.associatedTypeBindings[k]?.let { bind(t, it, out) }
                }
            }
            is MezzeType.RecordType -> if (actual is MezzeType.RecordType) for ((k, t) in pattern.fields) actual.fields[k]?.let { bind(t, it, out) }
            is MezzeType.TypeApplication -> if (actual is MezzeType.TypeApplication && actual.args.size == pattern.args.size) pattern.args.indices.forEach { bind(pattern.args[it], actual.args[it], out) }
            is MezzeType.VariantType -> if (actual is MezzeType.VariantType) {
                if (actual.typeArgs.size == pattern.typeArgs.size) pattern.typeArgs.indices.forEach { bind(pattern.typeArgs[it], actual.typeArgs[it], out) }
                for ((k, t) in pattern.constructors) { val a = actual.constructors[k]; if (t != null && a != null) bind(t, a, out) }
            }
            is MezzeType.NewtypeType -> if (actual is MezzeType.NewtypeType) bind(pattern.wrappedType, actual.wrappedType, out)
            else -> Unit
        }
    }

    private fun thunk(d: TypedLetDecl): TypedLetDecl {
        val constraints = d.scheme.abilityConstraints.map { c -> MezzeType.FunctionAbilityConstraint("", c.typeArgs, abilityHash = c.abilityHash) }
        val type = MezzeType.FunctionType(MezzeType.RecordType(emptyMap()), d.scheme.type, null, constraints)
        // Its scheme is the thunk's too: a use is specialised like any call of a constrained function.
        return d.copy(value = TypedLambda(emptyList(), d.value, emptyList(), type, d.value.loc), scheme = d.scheme.copy(type = type))
    }
}
