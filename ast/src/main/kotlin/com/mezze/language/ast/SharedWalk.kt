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
