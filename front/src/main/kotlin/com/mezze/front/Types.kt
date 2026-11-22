package com.mezze.front

import com.mezze.language.typedast.Hash
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Settled types, interned: each distinct type is one `Int` [TypeId], so two
 * types are equal exactly when their ids are, and a type is compared, hashed
 * and stored as an int.
 *
 * Inference works on its own mutable terms; a binding's type comes here once it
 * is generalised, and only from here is it read afterwards (by dependents, by
 * lowering, by the store).
 *
 * Each type is a [Kind] with up to three int operands and a slice of an int
 * pool for its variable-length parts. Operands are other type ids, [Identity]
 * ids, symbols from the [Interner], or small codes — which, per kind, is fixed
 * and spelled out on [Kind].
 *
 * Shared by every thread, add-only; a lookup takes no lock (see [Interner] for
 * how publication works — the same scheme).
 */
class TypeTable(val names: Interner, initialCapacity: Int = 4096) {

    /**
     * What each kind's operands are. `none` is [NONE]; a "list" is a slice of
     * the pool; record fields and variant constructors are kept sorted by
     * symbol, so equal rows are equal slices.
     */
    enum class Kind {
        /** a = [Prim] ordinal. */
        PRIM,
        /** a = the variable's index among its scheme's quantified ones. */
        GENERIC,
        /** a = param, b = result, c = effect row or none; pool = constraints. */
        FUN,
        /** a = identity, b = row tail (a GENERIC) or none; pool = (field symbol, type)*. */
        RECORD,
        /** a = identity, b = row tail or none, c = flags ([WALL]); pool = arg count, args, (constructor symbol, payload or none)*. */
        VARIANT,
        /** a = identity, b = constructor symbol; pool = args. */
        APP,
        /** a = identity, b = wrapped, c = constructor symbol; pool = name symbol, then the arguments it is applied to. */
        NEWTYPE,
        /**
         * a = row tail or none, c = flags ([PERFORMED], [ON_CALLBACK]); pool =
         * effect count, effects (EFFECT ids), caught count, caught (identity ids),
         * bound (EFFECT ids): what an effect's associated types must be if it
         * arrives through the open tail — `<..., Exception having 'error = E>`
         * names no effect yet still says what an `Exception` here carries.
         */
        ROW,
        /** One effect in a row. a = identity; pool = (associated-type symbol, type)*. */
        EFFECT,
        /** One ability constraint. a = identity; pool = arg count, args, (associated-type symbol, type)*. */
        CONSTRAINT,
    }

    enum class Prim { INT, FLOAT, STR, FRAC, CHAR, BYTES }

    private class Table(val slots: AtomicIntegerArray) {
        val mask = slots.length() - 1
    }

    @Volatile private var table = Table(AtomicIntegerArray(Integer.highestOneBit(maxOf(16, initialCapacity * 2) - 1) shl 1))
    @Volatile private var nodes: Array<IntArray> = arrayOf(IntArray(PAGE * FIELDS))
    @Volatile private var pool: Array<IntArray> = arrayOf(IntArray(POOL_PAGE))
    private var poolPage = 0
    private var poolUsed = 0
    private val lock = Any()

    @Volatile var size = 0
        private set

    /** Declarations a type names, by hash; and the identities built from them. */
    val identities = Identities(names)

    // ---- reading -------------------------------------------------------------

    fun kind(t: Int): Kind = KINDS[field(t, KIND)]
    fun a(t: Int): Int = field(t, A)
    fun b(t: Int): Int = field(t, B)
    fun c(t: Int): Int = field(t, C)

    /** How many ints of pool [t] has. */
    fun poolSize(t: Int): Int = field(t, POOL_LEN)

    /** The [i]th int of [t]'s pool. */
    fun pool(t: Int, i: Int): Int {
        val len = field(t, POOL_LEN)
        if (i < 0 || i >= len) throw IndexOutOfBoundsException("Pool index $i of type $t (${len} ints)")
        val at = field(t, POOL_AT)
        return pool[at ushr POOL_SHIFT][(at and POOL_MASK) + i]
    }

    fun prim(t: Int): Prim? = if (kind(t) == Kind.PRIM) PRIMS[a(t)] else null

    // ---- building -------------------------------------------------------------

    fun prim(p: Prim): Int = intern(Kind.PRIM, p.ordinal, NONE, NONE, EMPTY)
    fun generic(index: Int): Int = intern(Kind.GENERIC, index, NONE, NONE, EMPTY)

    fun function(param: Int, result: Int, effects: Int = NONE, constraints: IntArray = EMPTY): Int =
        intern(Kind.FUN, param, result, effects, constraints)

    /** [fields] as (symbol, type) pairs in any order. */
    fun record(identity: Int, fields: IntArray, tail: Int = NONE): Int =
        intern(Kind.RECORD, identity, tail, NONE, sortedPairs(fields))

    /** [constructors] as (symbol, payload or [NONE]) pairs in any order. */
    fun variant(identity: Int, constructors: IntArray, args: IntArray = EMPTY, tail: Int = NONE, flags: Int = 0): Int =
        intern(Kind.VARIANT, identity, tail, flags, intArrayOf(args.size) + args + sortedPairs(constructors))

    fun app(identity: Int, constructor: Int, args: IntArray): Int = intern(Kind.APP, identity, constructor, NONE, args)

    fun newtype(identity: Int, name: Int, constructor: Int, wrapped: Int, args: IntArray = EMPTY): Int =
        intern(Kind.NEWTYPE, identity, wrapped, constructor, intArrayOf(name) + args)

    /** [effects] and [bound] as EFFECT ids, [caught] as identity ids, all in any order. */
    fun row(effects: IntArray, tail: Int = NONE, caught: IntArray = EMPTY, flags: Int = 0, bound: IntArray = EMPTY): Int {
        val e = effects.copyOf().also { it.sort() }
        val k = caught.copyOf().also { it.sort() }
        val w = bound.copyOf().also { it.sort() }
        return intern(Kind.ROW, tail, NONE, flags, intArrayOf(e.size) + e + intArrayOf(k.size) + k + w)
    }

    /** [associated] as (symbol, type) pairs in any order. */
    fun effect(identity: Int, associated: IntArray = EMPTY): Int =
        intern(Kind.EFFECT, identity, NONE, NONE, sortedPairs(associated))

    fun constraint(identity: Int, args: IntArray, associated: IntArray = EMPTY): Int =
        intern(Kind.CONSTRAINT, identity, NONE, NONE, intArrayOf(args.size) + args + sortedPairs(associated))

    // ---- interning ------------------------------------------------------------

    private fun intern(kind: Kind, a: Int, b: Int, c: Int, extra: IntArray): Int {
        val h = hash(kind.ordinal, a, b, c, extra)
        val found = find(table, h, kind.ordinal, a, b, c, extra)
        if (found >= 0) return found
        synchronized(lock) {
            val again = find(table, h, kind.ordinal, a, b, c, extra)
            if (again >= 0) return again
            val id = size
            if (id ushr SHIFT == nodes.size) nodes = nodes.copyOf(nodes.size + 1).also { it[it.size - 1] = IntArray(PAGE * FIELDS) }.requireNoNulls()
            val at = if (extra.isEmpty()) 0 else append(extra)
            val page = nodes[id ushr SHIFT]
            val base = (id and MASK) * FIELDS
            page[base + KIND] = kind.ordinal
            page[base + A] = a
            page[base + B] = b
            page[base + C] = c
            page[base + POOL_AT] = at
            page[base + POOL_LEN] = extra.size
            page[base + HASH] = h
            size = id + 1
            var t = table
            if ((id + 1) * 2 > t.slots.length()) t = grow(t, id + 1)
            put(t, id, h)
            table = t
            return id
        }
    }

    private fun find(t: Table, h: Int, kind: Int, a: Int, b: Int, c: Int, extra: IntArray): Int {
        var i = h and t.mask
        while (true) {
            val v = t.slots.get(i)
            if (v == 0) return -1
            val id = v - 1
            if (field(id, HASH) == h && field(id, KIND) == kind && field(id, A) == a && field(id, B) == b &&
                field(id, C) == c && poolEquals(id, extra)) return id
            i = (i + 1) and t.mask
        }
    }

    private fun poolEquals(id: Int, extra: IntArray): Boolean {
        if (field(id, POOL_LEN) != extra.size) return false
        if (extra.isEmpty()) return true
        val at = field(id, POOL_AT)
        val p = pool[at ushr POOL_SHIFT]
        val from = at and POOL_MASK
        return java.util.Arrays.equals(p, from, from + extra.size, extra, 0, extra.size)
    }

    /** A slice of the pool holding [extra]; one page always holds a slice whole. Under the lock. */
    private fun append(extra: IntArray): Int {
        if (extra.size > POOL_PAGE) {
            // Too big for a page: a page of its own, sized to it.
            val big = extra.copyOf()
            pool = pool.copyOf(pool.size + 1).also { it[it.size - 1] = big }.requireNoNulls()
            return (pool.size - 1) shl POOL_SHIFT
        }
        if (poolUsed + extra.size > POOL_PAGE) {
            pool = pool.copyOf(pool.size + 1).also { it[it.size - 1] = IntArray(POOL_PAGE) }.requireNoNulls()
            poolPage = pool.size - 1
            poolUsed = 0
        }
        System.arraycopy(extra, 0, pool[poolPage], poolUsed, extra.size)
        val at = (poolPage shl POOL_SHIFT) or poolUsed
        poolUsed += extra.size
        return at
    }

    private fun put(t: Table, id: Int, h: Int) {
        var i = h and t.mask
        while (t.slots.get(i) != 0) i = (i + 1) and t.mask
        t.slots.set(i, id + 1)
    }

    private fun grow(old: Table, count: Int): Table {
        val t = Table(AtomicIntegerArray(old.slots.length() * 2))
        for (id in 0 until count - 1) put(t, id, field(id, HASH))
        return t
    }

    private fun field(t: Int, f: Int): Int {
        if (t < 0 || t >= size) throw IndexOutOfBoundsException("No type $t ($size interned)")
        return nodes[t ushr SHIFT][(t and MASK) * FIELDS + f]
    }

    /** (symbol, value) pairs sorted by symbol; a symbol twice is refused, not merged. */
    private fun sortedPairs(pairs: IntArray): IntArray {
        require(pairs.size % 2 == 0) { "Pairs come in twos, got ${pairs.size} ints" }
        val n = pairs.size / 2
        if (n <= 1) return pairs.copyOf()
        val order = (0 until n).sortedBy { pairs[it * 2] }
        val out = IntArray(pairs.size)
        for ((k, i) in order.withIndex()) {
            out[k * 2] = pairs[i * 2]
            out[k * 2 + 1] = pairs[i * 2 + 1]
            if (k > 0) require(out[k * 2] != out[k * 2 - 2]) { "'${names.name(out[k * 2])}' twice in one row" }
        }
        return out
    }

    companion object {
        /** No type, no identity, no tail: an operand that is absent. */
        const val NONE = -1

        /** VARIANT flag: an ascribed closed variant, which foreign constructors never join. */
        const val WALL = 1
        /** ROW flag: the effects are performed here (`*`). */
        const val PERFORMED = 1
        /** ROW flag: written on a callback, where a named effect before `...` is mandatory. */
        const val ON_CALLBACK = 2

        private val KINDS = Kind.entries.toTypedArray()
        private val PRIMS = Prim.entries.toTypedArray()
        private val EMPTY = IntArray(0)

        private const val KIND = 0
        private const val A = 1
        private const val B = 2
        private const val C = 3
        private const val POOL_AT = 4
        private const val POOL_LEN = 5
        private const val HASH = 6
        private const val FIELDS = 7

        private const val SHIFT = 12
        private const val PAGE = 1 shl SHIFT
        private const val MASK = PAGE - 1
        private const val POOL_SHIFT = 16
        private const val POOL_PAGE = 1 shl POOL_SHIFT
        private const val POOL_MASK = POOL_PAGE - 1

        private fun hash(kind: Int, a: Int, b: Int, c: Int, extra: IntArray): Int {
            var h = kind * 0x01000193
            h = (h xor a) * -0x61c88647
            h = (h xor b) * -0x61c88647
            h = (h xor c) * -0x61c88647
            for (x in extra) h = (h xor x) * -0x61c88647
            return h xor (h ushr 15)
        }
    }
}

/**
 * Who a type is: the declaration it was declared by (its hash), a builtin by
 * its reserved name, or nobody (an inline `{x: Int}`). One `Int` each; equal
 * identities are one id. [ANONYMOUS] is always 0.
 *
 * A declared identity carries its display name too — for printing only; the
 * hash alone decides equality between declarations, as before.
 */
class Identities(private val names: Interner) {
    private val ids = ConcurrentHashMap<Key, Int>()
    // Written under the lock before the id is put in [ids]; a reader got its id
    // from [ids] (or from a type built after it), so it sees the key.
    @Volatile private var keys: Array<Key?> = arrayOfNulls<Key>(64).also { it[ANONYMOUS] = Key(ANON, null, -1) }
    @Volatile private var count = 1
    private val lock = Any()

    private data class Key(val kind: Int, val hash: Hash?, val name: Int)

    fun declared(hash: Hash, displayName: Int): Int = idOf(Key(DECLARED, hash, displayName))
    fun builtin(name: Int): Int = idOf(Key(BUILTIN, null, name))

    fun isAnonymous(id: Int) = id == ANONYMOUS
    fun isDeclared(id: Int) = key(id).kind == DECLARED
    fun isBuiltin(id: Int) = key(id).kind == BUILTIN

    /** The declaration's hash, or null for a builtin or anonymous identity. */
    fun hash(id: Int): Hash? = key(id).hash

    /** The display or builtin name's symbol, or -1 when anonymous. */
    fun name(id: Int): Int = key(id).name

    private fun idOf(k: Key): Int = ids[k] ?: synchronized(lock) {
        ids[k] ?: count.also { id ->
            if (id == keys.size) keys = keys.copyOf(id * 2)
            keys[id] = k
            count = id + 1
            ids[k] = id
        }
    }

    private fun key(id: Int): Key {
        if (id < 0 || id >= count) throw IndexOutOfBoundsException("No identity $id ($count made)")
        return keys[id]!!
    }

    companion object {
        const val ANONYMOUS = 0
        private const val ANON = 0
        private const val DECLARED = 1
        private const val BUILTIN = 2
    }
}
