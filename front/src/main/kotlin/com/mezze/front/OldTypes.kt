package com.mezze.front

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.front.TypeTable.Companion.NONE

/**
 * The old pipeline's [MezzeType] to and from the [TypeTable], for as long as the
 * two run side by side; deleted with [MezzeType].
 *
 * Type and row variables become GENERICs numbered by first appearance, one
 * numbering for both — a scheme's quantified variables, which is all a settled
 * type has. Every other part of a [MezzeType] is kept, so converting there and
 * back gives the same type with its variables renamed.
 */
class OldTypes(private val table: TypeTable) {
    private val names = table.names
    private val identities = table.identities

    /** [t] as an interned type. [vars] numbers the variables; pass one map for several types of one scheme. */
    fun toTable(t: MezzeType, vars: MutableMap<Any, Int> = HashMap()): Int = To(vars).type(t)

    /** An interned type back as a [MezzeType], each GENERIC as a fresh variable — one per index. */
    fun fromTable(t: Int): MezzeType = From().type(t)

    /**
     * Visits every part in an order that does not depend on how the old type
     * happened to order its maps — fields, constructors and associated types by
     * symbol, effects by identity — so the same type always numbers its
     * variables the same way, and so interns to one id.
     */
    private inner class To(private val vars: MutableMap<Any, Int>) {
        fun type(t: MezzeType): Int = when (t) {
            MezzeType.IntType -> table.prim(TypeTable.Prim.INT)
            MezzeType.FloatType -> table.prim(TypeTable.Prim.FLOAT)
            MezzeType.StringType -> table.prim(TypeTable.Prim.STR)
            MezzeType.FracType -> table.prim(TypeTable.Prim.FRAC)
            MezzeType.CharType -> table.prim(TypeTable.Prim.CHAR)
            MezzeType.BytesType -> table.prim(TypeTable.Prim.BYTES)
            is MezzeType.VarType -> generic(t.variable)
            is MezzeType.RecordType -> {
                val fields = pairs(bySymbol(t.fields)) { type(it) }
                table.record(identity(t.identity), fields, t.rowVar?.let(::generic) ?: NONE)
            }
            is MezzeType.VariantType -> {
                val args = t.typeArgs.map(::type).toIntArray()
                val ctors = pairs(bySymbol(t.constructors)) { it?.let(::type) ?: NONE }
                table.variant(identity(t.identity), ctors, args, t.rowVar?.let(::generic) ?: NONE,
                    if (t.ascriptionWall) TypeTable.WALL else 0)
            }
            is MezzeType.FunctionType -> {
                val param = type(t.paramType)
                val result = type(t.returnType)
                val effects = t.effects?.let(::row) ?: NONE
                val constraints = t.abilityConstraints.map { c ->
                    val args = c.typeArgs.map(::type).toIntArray()
                    table.constraint(effectLike(c.abilityName, c.abilityHash), args,
                        pairs(bySymbol(c.associatedTypeBindings)) { type(it) })
                }.toIntArray()
                table.function(param, result, effects, constraints)
            }
            is MezzeType.TypeApplication -> table.app(identity(t.identity), names.intern(t.constructor), t.args.map(::type).toIntArray())
            is MezzeType.NewtypeType -> table.newtype(identity(t.identity), names.intern(t.name), names.intern(t.constructor), type(t.wrappedType))
            is MezzeType.EffectRow -> row(t)
        }

        private fun row(r: MezzeType.EffectRow): Int {
            val instances = r.effectInstances.associateBy { it.name }
            fun entries(effectNames: Collection<String>) = effectNames
                .map { name -> name to effectLike(name, r.effectHashes[name]) }
                .sortedBy { it.second }
                .map { (name, identity) ->
                    table.effect(identity, pairs(bySymbol(instances[name]?.associatedTypes.orEmpty())) { type(it) })
                }.toIntArray()
            val effects = entries(r.effects)
            val bound = entries(instances.keys - r.effects)
            val caught = r.caughtByAncestor.map { effectLike(it, r.effectHashes[it]) }.toIntArray()
            val flags = (if (r.performed) TypeTable.PERFORMED else 0) or (if (r.declaredOnCallback) TypeTable.ON_CALLBACK else 0)
            return table.row(effects, r.rowVar?.let(::generic) ?: NONE, caught, flags, bound)
        }

        private fun generic(v: Any): Int = table.generic(vars.getOrPut(v) { vars.size })

        /** [m]'s entries as (symbol, value) pairs sorted by symbol, converting each value in that order. */
        private fun <V> bySymbol(m: Map<String, V>): List<Pair<Int, V>> =
            m.entries.map { names.intern(it.key) to it.value }.sortedBy { it.first }

        private inline fun <V> pairs(ps: List<Pair<Int, V>>, value: (V) -> Int): IntArray {
            val out = IntArray(ps.size * 2)
            ps.forEachIndexed { i, (k, v) -> out[i * 2] = k; out[i * 2 + 1] = value(v) }
            return out
        }
    }

    /** An effect or ability: by its declaration when its hash is known, else by name. */
    private fun effectLike(name: String, hash: com.mezze.language.typedast.Hash?): Int =
        if (hash != null) identities.declared(hash, names.intern(name)) else identities.builtin(names.intern(name))

    /** An identity id as the old [TypeIdentity]. */
    fun typeIdentity(id: Int): TypeIdentity = when {
        identities.isAnonymous(id) -> TypeIdentity.Anonymous
        identities.isBuiltin(id) -> TypeIdentity.Builtin(names.name(identities.name(id)))
        else -> TypeIdentity.Declared(identities.hash(id)!!, names.name(identities.name(id)))
    }

    /** The old [TypeIdentity] as an identity id. */
    fun identityId(i: TypeIdentity): Int = identity(i)

    private fun identity(i: TypeIdentity): Int = when (i) {
        is TypeIdentity.Declared -> identities.declared(i.hash, names.intern(i.displayName))
        is TypeIdentity.Builtin -> identities.builtin(names.intern(i.name))
        TypeIdentity.Anonymous -> Identities.ANONYMOUS
    }

    private inner class From {
        private val typeVars = HashMap<Int, TypeVar>()
        private val rowVars = HashMap<Int, RowVar>()

        fun type(t: Int): MezzeType = when (table.kind(t)) {
            TypeTable.Kind.PRIM -> when (table.prim(t)!!) {
                TypeTable.Prim.INT -> MezzeType.IntType
                TypeTable.Prim.FLOAT -> MezzeType.FloatType
                TypeTable.Prim.STR -> MezzeType.StringType
                TypeTable.Prim.FRAC -> MezzeType.FracType
                TypeTable.Prim.CHAR -> MezzeType.CharType
                TypeTable.Prim.BYTES -> MezzeType.BytesType
            }
            TypeTable.Kind.GENERIC -> MezzeType.VarType(typeVars.getOrPut(table.a(t)) { TypeVar.fresh() })
            TypeTable.Kind.RECORD -> MezzeType.RecordType(
                pairs(t, 0).associate { (k, v) -> names.name(k) to type(v) },
                tail(table.b(t)),
                identity(table.a(t)),
            )
            TypeTable.Kind.VARIANT -> {
                val n = table.pool(t, 0)
                MezzeType.VariantType(
                    pairs(t, 1 + n).associate { (k, v) -> names.name(k) to (if (v == NONE) null else type(v)) },
                    tail(table.b(t)),
                    (1..n).map { type(table.pool(t, it)) },
                    identity(table.a(t)),
                    ascriptionWall = table.c(t) and TypeTable.WALL != 0,
                )
            }
            TypeTable.Kind.FUN -> MezzeType.FunctionType(
                type(table.a(t)),
                type(table.b(t)),
                table.c(t).takeIf { it != NONE }?.let(::row),
                (0 until table.poolSize(t)).map { constraint(table.pool(t, it)) },
            )
            TypeTable.Kind.APP -> MezzeType.TypeApplication(
                names.name(table.b(t)),
                (0 until table.poolSize(t)).map { type(table.pool(t, it)) },
                identity(table.a(t)),
            )
            // The old form has no arguments on a newtype — it keeps an applied one
            // as its name applied to them — so that is what one with arguments is.
            TypeTable.Kind.NEWTYPE -> if (table.poolSize(t) > 1) MezzeType.TypeApplication(
                names.name(table.pool(t, 0)), (1 until table.poolSize(t)).map { type(table.pool(t, it)) }, identity(table.a(t)),
            ) else MezzeType.NewtypeType(
                names.name(table.pool(t, 0)), names.name(table.c(t)), type(table.b(t)), identity(table.a(t)),
            )
            TypeTable.Kind.ROW -> row(t)
            TypeTable.Kind.EFFECT, TypeTable.Kind.CONSTRAINT ->
                error("A ${table.kind(t)} is part of a row or a function, never a type on its own")
        }

        private fun row(r: Int): MezzeType.EffectRow {
            val n = table.pool(r, 0)
            val effects = (1..n).map { table.pool(r, it) }
            val k = table.pool(r, n + 1)
            val caught = (n + 2 until n + 2 + k).map { table.pool(r, it) }
            val bound = (n + 2 + k until table.poolSize(r)).map { table.pool(r, it) }
            val hashes = HashMap<String, com.mezze.language.typedast.Hash>()
            fun nameOf(identity: Int): String {
                val name = names.name(identities.name(identity))
                identities.hash(identity)?.let { hashes[name] = it }
                return name
            }
            val effectNames = LinkedHashSet<String>()
            val instances = LinkedHashSet<MezzeType.EffectInstance>()
            for (e in effects + bound) {
                val name = nameOf(table.a(e))
                if (e in effects) effectNames += name
                val assoc = pairs(e, 0)
                if (assoc.isNotEmpty()) instances += MezzeType.EffectInstance(name, assoc.associate { (k, v) -> names.name(k) to type(v) })
            }
            val caughtNames = caught.mapTo(LinkedHashSet()) { nameOf(it) }
            return MezzeType.EffectRow(
                effects = effectNames,
                effectInstances = instances,
                effectHashes = hashes,
                rowVar = tail(table.a(r)),
                performed = table.c(r) and TypeTable.PERFORMED != 0,
                caughtByAncestor = caughtNames,
                declaredOnCallback = table.c(r) and TypeTable.ON_CALLBACK != 0,
            )
        }

        private fun constraint(c: Int): MezzeType.FunctionAbilityConstraint {
            val n = table.pool(c, 0)
            return MezzeType.FunctionAbilityConstraint(
                abilityName = names.name(identities.name(table.a(c))),
                typeArgs = (1..n).map { type(table.pool(c, it)) },
                associatedTypeBindings = pairs(c, 1 + n).associate { (k, v) -> names.name(k) to type(v) },
                abilityHash = identities.hash(table.a(c)),
            )
        }

        private fun tail(t: Int): RowVar? =
            if (t == NONE) null else rowVars.getOrPut(table.a(t)) { RowVar.fresh() }

        /** [t]'s pool from [from] on, as pairs. */
        private fun pairs(t: Int, from: Int): List<Pair<Int, Int>> =
            (from until table.poolSize(t) step 2).map { table.pool(t, it) to table.pool(t, it + 1) }

        private fun identity(id: Int): TypeIdentity = typeIdentity(id)
    }
}
