package com.mezze.language.ast

/**
 * What a walk over a type remembers of the parts it has been through — once it
 * has been through enough of them to need to.
 *
 * Inference builds a type as the graph it is: `x1 = { a = x0, b = x0 }` holds
 * `x0` once, and level after level the type is a chain of parts that, written
 * out, doubles at every level. A walk that recurses into every child visits the
 * written-out tree; one that remembers each part by object visits each part
 * once. Nearly every type is small, and a walk over it never reaches [LONG]
 * steps: it allocates nothing.
 */
class SharedWalk<V : Any> {
    private var steps = 0
    private var memo: java.util.IdentityHashMap<Any, V>? = null

    /** What the walk worked out for [part] before; null when it has not (or does not yet remember). */
    fun get(part: Any): V? {
        val m = memo
        if (m == null) {
            if (++steps > LONG) memo = java.util.IdentityHashMap()
            return null
        }
        return m[part]
    }

    /** [value] is what [part] gives: kept once the walk remembers, else dropped. Returns [value]. */
    fun put(part: Any, value: V): V {
        memo?.put(part, value)
        return value
    }

    /** True the first time the walk meets [part] (and every time, while it remembers nothing). */
    @Suppress("UNCHECKED_CAST")
    fun first(part: Any): Boolean {
        if (get(part) != null) return false
        put(part, Unit as V)
        return true
    }

    companion object {
        /** Steps before a walk starts to remember. */
        const val LONG = 256
    }
}

/**
 * Types by what they are: [intern] keeps the first of each, [find] answers the one kept that equals a type.
 * Equal as [MezzeType.equals] says, but remembering what it found equal: two equal types built as graphs share
 * their parts, and comparing them part by part without remembering compared each shared part once per place
 * it is held — doubling per level.
 */
class TypeInterner {
    private val byHash = HashMap<Int, Any>()
    private val equalTo = java.util.IdentityHashMap<MezzeType, MezzeType>()
    private val found = java.util.IdentityHashMap<MezzeType, MezzeType>()

    /** The type kept that equals [type]; null when none is. */
    fun find(type: MezzeType): MezzeType? {
        found[type]?.let { return it }
        val hit = when (val at = byHash[type.hashCode()]) {
            null -> null
            is MezzeType -> at.takeIf { same(type, it) }
            else -> @Suppress("UNCHECKED_CAST") (at as ArrayList<MezzeType>).firstOrNull { same(type, it) }
        }
        if (hit != null) found[type] = hit
        return hit
    }

    /** The type kept that equals [type], keeping [type] itself when none does. */
    fun intern(type: MezzeType): MezzeType {
        find(type)?.let { return it }
        val h = type.hashCode()
        when (val at = byHash[h]) {
            null -> byHash[h] = type
            is MezzeType -> byHash[h] = arrayListOf(at, type)
            else -> @Suppress("UNCHECKED_CAST") (at as ArrayList<MezzeType>).add(type)
        }
        found[type] = type
        return type
    }

    private fun same(a: MezzeType, b: MezzeType): Boolean {
        if (a === b) return true
        if (a.hashCode() != b.hashCode()) return false
        if (equalTo[a] === b) return true
        val eq = when {
            a is MezzeType.RecordType && b is MezzeType.RecordType ->
                a.rowVar == b.rowVar && a.identity == b.identity && a.fields.size == b.fields.size &&
                    a.fields.all { (k, v) -> b.fields[k]?.let { same(v, it) } == true }
            a is MezzeType.VariantType && b is MezzeType.VariantType ->
                a.rowVar == b.rowVar && a.identity == b.identity && a.ascriptionWall == b.ascriptionWall &&
                    a.constructors.size == b.constructors.size &&
                    a.constructors.all { (k, v) -> b.constructors.containsKey(k) && b.constructors[k].let { w -> if (v == null) w == null else w != null && same(v, w) } } &&
                    sameList(a.typeArgs, b.typeArgs)
            a is MezzeType.FunctionType && b is MezzeType.FunctionType ->
                same(a.paramType, b.paramType) && same(a.returnType, b.returnType) && a.effects == b.effects && a.abilityConstraints == b.abilityConstraints
            a is MezzeType.TypeApplication && b is MezzeType.TypeApplication ->
                a.constructor == b.constructor && a.identity == b.identity && sameList(a.args, b.args)
            a is MezzeType.NewtypeType && b is MezzeType.NewtypeType ->
                a.name == b.name && a.constructor == b.constructor && a.identity == b.identity && same(a.wrappedType, b.wrappedType)
            else -> a == b
        }
        if (eq) equalTo[a] = b
        return eq
    }

    private fun sameList(a: List<MezzeType>, b: List<MezzeType>): Boolean =
        a.size == b.size && a.indices.all { same(a[it], b[it]) }
}
