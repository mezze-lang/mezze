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
    WrittenUnifier(registry).unify(a, b)

/**
 * [a] and [b] made one, as [writtenTypesUnify] decides it: what each variable that
 * had to stand for something stands for, or null when the two cannot be one type.
 * A variable is bound on the side it is met first, [a]'s before [b]'s.
 */
fun writtenTypesUnifier(a: MezzeType, b: MezzeType, registry: DeclarationRegistry = DeclarationRegistry.EMPTY): Map<TypeVar, MezzeType>? {
    val u = WrittenUnifier(registry)
    return if (u.unify(a, b)) u.bindings() else null
}

private class WrittenUnifier(private val registry: DeclarationRegistry) {
    private val bound = HashMap<TypeVar, MezzeType>()

    /** Each binding, read through the chain of variables it is bound to. */
    fun bindings(): Map<TypeVar, MezzeType> = bound.mapValues { (_, t) -> resolve(t) }

    private fun resolve(t: MezzeType): MezzeType {
        var x = t
        while (x is MezzeType.VarType) x = bound[x.variable] ?: return x
        return x
    }

    fun unify(a0: MezzeType, b0: MezzeType): Boolean {
        val a = resolve(a0)
        val b = resolve(b0)
        if (a == b) return true
        if (a is MezzeType.VarType) return bind(a.variable, b)
        if (b is MezzeType.VarType) return bind(b.variable, a)
        // A declared recursive type expands into itself without end: a pair met again while it is still being unified is that cycle,
        // and the cycle adds nothing to find. How deep the walk is never ends it early.
        if (a !is MezzeType.TypeApplication && b !is MezzeType.TypeApplication) return unifyOnce(a, b)
        val pair = a to b
        if (!meeting.add(pair)) return true
        try { return unifyOnce(a, b) } finally { meeting.remove(pair) }
    }

    private val meeting = HashSet<Pair<MezzeType, MezzeType>>()

    private fun unifyOnce(a: MezzeType, b: MezzeType): Boolean {
        return when {
            a is MezzeType.VariantType && b is MezzeType.TypeApplication ->
                expandTypeApplicationToVariant(b, registry)?.let { unify(a, it) } ?: false
            a is MezzeType.TypeApplication && b is MezzeType.VariantType ->
                expandTypeApplicationToVariant(a, registry)?.let { unify(it, b) } ?: false
            a is MezzeType.RecordType && b is MezzeType.TypeApplication -> recordAgainstApp(a, b)
            a is MezzeType.TypeApplication && b is MezzeType.RecordType -> recordAgainstApp(b, a)
            a is MezzeType.RecordType && b is MezzeType.VariantType -> recordAgainstVariant(a, b)
            a is MezzeType.VariantType && b is MezzeType.RecordType -> recordAgainstVariant(b, a)
            a is MezzeType.FunctionType && b is MezzeType.FunctionType ->
                unify(a.paramType, b.paramType) && unify(a.returnType, b.returnType) && rows(a.effects, b.effects)
            a is MezzeType.RecordType && b is MezzeType.RecordType -> records(a, b)
            a is MezzeType.VariantType && b is MezzeType.VariantType -> variants(a, b)
            a is MezzeType.TypeApplication && b is MezzeType.TypeApplication -> applications(a, b)
            a is MezzeType.EffectRow && b is MezzeType.EffectRow -> rows(a, b)
            a is MezzeType.NewtypeType && b is MezzeType.NewtypeType ->
                sameNominal(a.identity, a.name, b.identity, b.name) && unify(a.wrappedType, b.wrappedType)
            a is MezzeType.TypeApplication && b is MezzeType.NewtypeType -> sameNominal(a.identity, a.constructor, b.identity, b.name)
            a is MezzeType.NewtypeType && b is MezzeType.TypeApplication -> sameNominal(a.identity, a.name, b.identity, b.constructor)
            else -> false
        }
    }

    /** [v] stands for [t] from here on, unless [t] is made of [v]: no type is part of itself. */
    private fun bind(v: TypeVar, t: MezzeType): Boolean {
        if (occurs(v, t)) return false
        bound[v] = t
        return true
    }

    private fun occurs(v: TypeVar, t0: MezzeType): Boolean {
        val t = resolve(t0)
        if (t is MezzeType.VarType) return t.variable == v
        return t.anyChild { occurs(v, it) }
    }

    private fun sameNominal(x: com.mezze.language.ast.TypeIdentity, xn: String, y: com.mezze.language.ast.TypeIdentity, yn: String): Boolean =
        when (identityVerdict(x, y)) {
            IdentityVerdict.DISTINCT -> false
            else -> xn == yn || sameDeclaredIdentity(x, y)
        }

    private fun recordAgainstApp(r: MezzeType.RecordType, app: MezzeType.TypeApplication): Boolean =
        when (val e = expandTypeApplication(app, registry)) {
            is TypeExpansionResult.Record -> unify(r, e.recordType)
            is TypeExpansionResult.Newtype -> e.payloadType != null && e.variantType.rowVar == null && unify(r, e.payloadType)
            else -> false
        }

    private fun recordAgainstVariant(r: MezzeType.RecordType, v: MezzeType.VariantType): Boolean {
        if (v.constructors.size != 1 || v.rowVar != null || v.ascriptionWall) return false
        val payload = v.constructors.values.first() ?: return false
        return unify(r, payload)
    }

    private fun records(a: MezzeType.RecordType, b: MezzeType.RecordType): Boolean {
        val ka = a.fields.keys; val kb = b.fields.keys
        if (a.rowVar == null && !ka.containsAll(kb)) return false
        if (b.rowVar == null && !kb.containsAll(ka)) return false
        return ka.all { k -> b.fields[k]?.let { unify(a.fields.getValue(k), it) } ?: true }
    }

    private fun variants(a: MezzeType.VariantType, b: MezzeType.VariantType): Boolean {
        if (identityVerdict(a.identity, b.identity) == IdentityVerdict.DISTINCT) return false
        if (a.typeArgs.isNotEmpty() && b.typeArgs.isNotEmpty()) {
            if (a.typeArgs.size != b.typeArgs.size) return false
            if (!a.typeArgs.indices.all { unify(a.typeArgs[it], b.typeArgs[it]) }) return false
        }
        for ((k, pa) in a.constructors) {
            if (k !in b.constructors) continue
            val pb = b.constructors[k]
            if ((pa == null) != (pb == null)) return false
            if (pa != null && pb != null && !unify(pa, pb)) return false
        }
        return true
    }

    private fun applications(a: MezzeType.TypeApplication, b: MezzeType.TypeApplication): Boolean {
        if (a.constructor == b.constructor && identityVerdict(a.identity, b.identity) != IdentityVerdict.DISTINCT && a.args.size == b.args.size)
            return a.args.indices.all { unify(a.args[it], b.args[it]) }
        val x = expandOrNull(a); val y = expandOrNull(b)
        if (x == null && y == null) return false
        return unify(x ?: a, y ?: b)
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

