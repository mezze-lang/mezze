package com.mezze.language.typechecker.types

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.typechecker.context.DeclarationRegistry

/**
 * Whether two types as declarations write them can be one type: a variable
 * stands for any type, the same variable for the same one on both sides, an
 * open row takes what the other side has more, and a declared name is what it
 * declares. Asked of written signatures — an impl's operation against its
 * ability's, two impl targets, two shapes of one constructor — never of
 * anything inference is still solving.
 */
fun writtenTypesUnify(a: MezzeType, b: MezzeType, registry: DeclarationRegistry = DeclarationRegistry.EMPTY): Boolean =
    WrittenUnifier(registry).unify(a, b, 0)

/**
 * [a] and [b] made one, as [writtenTypesUnify] decides it: what each variable that
 * had to stand for something stands for, or null when the two cannot be one type.
 * A variable is bound on the side it is met first, [a]'s before [b]'s.
 */
fun writtenTypesUnifier(a: MezzeType, b: MezzeType, registry: DeclarationRegistry = DeclarationRegistry.EMPTY): Map<TypeVar, MezzeType>? {
    val u = WrittenUnifier(registry)
    return if (u.unify(a, b, 0)) u.bindings() else null
}

private class WrittenUnifier(private val registry: DeclarationRegistry) {
    private val bound = HashMap<TypeVar, MezzeType>()

    /** Each binding, read through the chain of variables it is bound to. */
    fun bindings(): Map<TypeVar, MezzeType> = bound.mapValues { (_, t) -> resolve(t) }

    private fun resolve(t: MezzeType): MezzeType {
        var x = t
        var hops = 0
        while (x is MezzeType.VarType && hops++ < 64) x = bound[x.variable] ?: return x
        return x
    }

    fun unify(a0: MezzeType, b0: MezzeType, depth: Int): Boolean {
        if (depth > 64) return true
        val a = resolve(a0)
        val b = resolve(b0)
        if (a == b) return true
        if (a is MezzeType.VarType) return bind(a.variable, b)
        if (b is MezzeType.VarType) return bind(b.variable, a)
        val d = depth + 1
        return when {
            a is MezzeType.VariantType && b is MezzeType.TypeApplication ->
                expandTypeApplicationToVariant(b, registry)?.let { unify(a, it, d) } ?: false
            a is MezzeType.TypeApplication && b is MezzeType.VariantType ->
                expandTypeApplicationToVariant(a, registry)?.let { unify(it, b, d) } ?: false
            a is MezzeType.RecordType && b is MezzeType.TypeApplication -> recordAgainstApp(a, b, d)
            a is MezzeType.TypeApplication && b is MezzeType.RecordType -> recordAgainstApp(b, a, d)
            a is MezzeType.RecordType && b is MezzeType.VariantType -> recordAgainstVariant(a, b, d)
            a is MezzeType.VariantType && b is MezzeType.RecordType -> recordAgainstVariant(b, a, d)
            a is MezzeType.FunctionType && b is MezzeType.FunctionType ->
                unify(a.paramType, b.paramType, d) && unify(a.returnType, b.returnType, d) && rows(a.effects, b.effects)
            a is MezzeType.RecordType && b is MezzeType.RecordType -> records(a, b, d)
            a is MezzeType.VariantType && b is MezzeType.VariantType -> variants(a, b, d)
            a is MezzeType.TypeApplication && b is MezzeType.TypeApplication -> applications(a, b, d)
            a is MezzeType.EffectRow && b is MezzeType.EffectRow -> rows(a, b)
            a is MezzeType.NewtypeType && b is MezzeType.NewtypeType ->
                sameNominal(a.identity, a.name, b.identity, b.name) && unify(a.wrappedType, b.wrappedType, d)
            a is MezzeType.TypeApplication && b is MezzeType.NewtypeType -> sameNominal(a.identity, a.constructor, b.identity, b.name)
            a is MezzeType.NewtypeType && b is MezzeType.TypeApplication -> sameNominal(a.identity, a.name, b.identity, b.constructor)
            else -> false
        }
    }

    /** [v] stands for [t] from here on, unless [t] is made of [v]: no type is part of itself. */
    private fun bind(v: TypeVar, t: MezzeType): Boolean {
        if (occurs(v, t, 0)) return false
        bound[v] = t
        return true
    }

    private fun occurs(v: TypeVar, t0: MezzeType, depth: Int): Boolean {
        if (depth > 64) return false
        val t = resolve(t0)
        if (t is MezzeType.VarType) return t.variable == v
        return t.anyChild { occurs(v, it, depth + 1) }
    }

    private fun sameNominal(x: com.mezze.language.ast.TypeIdentity, xn: String, y: com.mezze.language.ast.TypeIdentity, yn: String): Boolean =
        when (identityVerdict(x, y)) {
            IdentityVerdict.DISTINCT -> false
            else -> xn == yn || sameDeclaredIdentity(x, y)
        }

    private fun recordAgainstApp(r: MezzeType.RecordType, app: MezzeType.TypeApplication, d: Int): Boolean =
        when (val e = expandTypeApplication(app, registry)) {
            is TypeExpansionResult.Record -> unify(r, e.recordType, d)
            is TypeExpansionResult.Newtype -> e.payloadType != null && e.variantType.rowVar == null && unify(r, e.payloadType, d)
            else -> false
        }

    private fun recordAgainstVariant(r: MezzeType.RecordType, v: MezzeType.VariantType, d: Int): Boolean {
        if (v.constructors.size != 1 || v.rowVar != null || v.ascriptionWall) return false
        val payload = v.constructors.values.first() ?: return false
        return unify(r, payload, d)
    }

    private fun records(a: MezzeType.RecordType, b: MezzeType.RecordType, d: Int): Boolean {
        val ka = a.fields.keys; val kb = b.fields.keys
        if (a.rowVar == null && !ka.containsAll(kb)) return false
        if (b.rowVar == null && !kb.containsAll(ka)) return false
        return ka.all { k -> b.fields[k]?.let { unify(a.fields.getValue(k), it, d) } ?: true }
    }

    private fun variants(a: MezzeType.VariantType, b: MezzeType.VariantType, d: Int): Boolean {
        if (identityVerdict(a.identity, b.identity) == IdentityVerdict.DISTINCT) return false
        if (a.typeArgs.isNotEmpty() && b.typeArgs.isNotEmpty()) {
            if (a.typeArgs.size != b.typeArgs.size) return false
            if (!a.typeArgs.indices.all { unify(a.typeArgs[it], b.typeArgs[it], d) }) return false
        }
        for ((k, pa) in a.constructors) {
            if (k !in b.constructors) continue
            val pb = b.constructors[k]
            if ((pa == null) != (pb == null)) return false
            if (pa != null && pb != null && !unify(pa, pb, d)) return false
        }
        return true
    }

    private fun applications(a: MezzeType.TypeApplication, b: MezzeType.TypeApplication, d: Int): Boolean {
        if (a.constructor == b.constructor && identityVerdict(a.identity, b.identity) != IdentityVerdict.DISTINCT && a.args.size == b.args.size)
            return a.args.indices.all { unify(a.args[it], b.args[it], d) }
        val x = expandOrNull(a); val y = expandOrNull(b)
        if (x == null && y == null) return false
        return unify(x ?: a, y ?: b, d)
    }

    private fun expandOrNull(app: MezzeType.TypeApplication): MezzeType? = when (val e = expandTypeApplication(app, registry)) {
        is TypeExpansionResult.Record -> e.recordType
        is TypeExpansionResult.Variant -> e.variantType
        else -> null
    }

    private fun rows(a: MezzeType.EffectRow?, b: MezzeType.EffectRow?): Boolean {
        val na = a?.allEffectNames.orEmpty(); val nb = b?.allEffectNames.orEmpty()
        val openA = a?.rowVar != null; val openB = b?.rowVar != null
        if (!openA && !nb.minus(na).isEmpty()) return false
        if (!openB && !na.minus(nb).isEmpty()) return false
        return true
    }
}

