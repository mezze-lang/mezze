package com.mezze.language.typechecker.infer

import com.mezze.front.Identities
import com.mezze.front.TypeTable

/** Two types that cannot be made equal. */
class UnifyError(message: String) : RuntimeException(message, null, false, false)

/** Something this core does not handle yet; the binding is left to the current one. */
class Unsupported(what: String) : RuntimeException(what, null, false, false)

/**
 * The terms inference works on, as ints in parallel arrays: an arena, reused
 * from one declaration group to the next ([reset]), so inference allocates
 * nothing per expression once the arrays have grown to fit.
 *
 * A term is an index. A variable is a term whose [a] links to what it was
 * unified with ([NONE] while free) and whose [b] is its let-level; reading
 * through links is [find], which compresses the path. Records and variants
 * keep their entries sorted by symbol in the [pool], so unifying two rows is
 * one merge of two sorted lists.
 *
 * Settled types live in the [types] table; [load] brings one in (its generics
 * as the variables given) and [settle] takes one out (its free variables as
 * generics). Names are the [types]' interner symbols, identities its
 * [Identities] ids.
 *
 * One arena per thread: nothing here is shared.
 */
class Terms(val types: TypeTable) {

    private var kind = ByteArray(INITIAL)
    private var a = IntArray(INITIAL)
    private var b = IntArray(INITIAL)
    private var c = IntArray(INITIAL)
    private var poolAt = IntArray(INITIAL)
    private var poolLen = IntArray(INITIAL)
    private var pool = IntArray(INITIAL * 4)
    private var poolSize = 0

    /** How many terms there are. */
    var size = 0
        private set

    /** The let-level new variables are made at; deeper levels are generalisable. */
    var level = 0
        private set

    /** Declared types as what they declare, for unifying a name with a structure. */
    var expand: (Int) -> Int = { NONE }

    private val scratch = Scratch()
    private var occursIn = NONE

    /**
     * Rows a field read made, and only those: they are closed when their binding
     * is finished. A row unified with any other — an annotation's, a parameter's
     * — is not, so the flag is kept only while every row it merged with had it.
     */
    private var closable = BooleanArray(INITIAL)

    fun markClosable(v: Int) { closable[v] = true }

    // Wake-ups: what waits on a variable, as a linked list per variable; binding
    // the variable to a structure moves its list to [woken], binding it to another
    // variable appends it to that one's.
    private var watchHead = IntArray(INITIAL) { NONE }
    private var watchTail = IntArray(INITIAL) { NONE }
    private var watchNext = IntArray(256)
    private var watchWhat = IntArray(256)
    private var watches = 0
    private var woken = IntArray(64)
    private var wokenSize = 0

    /** [what] — an obligation's index — is tried again when [v] is bound. */
    fun watch(v: Int, what: Int) {
        if (watches == watchNext.size) { watchNext = watchNext.copyOf(watches * 2); watchWhat = watchWhat.copyOf(watches * 2) }
        val n = watches++
        watchWhat[n] = what
        watchNext[n] = NONE
        if (watchHead[v] == NONE) watchHead[v] = n else watchNext[watchTail[v]] = n
        watchTail[v] = n
    }

    /** The next woken watcher, or [NONE]. */
    fun nextWoken(): Int = if (wokenSize == 0) NONE else woken[--wokenSize]

    private fun wake(v: Int) {
        var n = watchHead[v]
        while (n != NONE) {
            if (wokenSize == woken.size) woken = woken.copyOf(wokenSize * 2)
            woken[wokenSize++] = watchWhat[n]
            n = watchNext[n]
        }
        watchHead[v] = NONE; watchTail[v] = NONE
    }

    /** [from]'s watchers moved onto [to]: they now wait on the variable [from] became. */
    private fun moveWatches(from: Int, to: Int) {
        if (watchHead[from] == NONE) return
        if (watchHead[to] == NONE) watchHead[to] = watchHead[from] else watchNext[watchTail[to]] = watchHead[from]
        watchTail[to] = watchTail[from]
        watchHead[from] = NONE; watchTail[from] = NONE
    }
    fun isClosable(v: Int): Boolean = closable[v]

    /** Empty, for the next declaration group. Every term from before is gone. */
    fun reset() {
        java.util.Arrays.fill(watchHead, 0, size, NONE)
        java.util.Arrays.fill(watchTail, 0, size, NONE)
        watches = 0
        wokenSize = 0
        size = 0
        poolSize = 0
        level = 0
        stamp++
    }

    // ---- building --------------------------------------------------------------

    fun fresh(): Int = add(VAR, NONE, level, 0, 0, 0)

    fun prim(p: TypeTable.Prim): Int = add(PRIM, p.ordinal, NONE, NONE, 0, 0)

    /** A function; [row] is its effect row (a ROW term or a variable standing for one), [NONE] when pure. */
    fun function(param: Int, result: Int, row: Int = NONE): Int = add(FUN, param, result, row, 0, 0)

    /** One effect in a row: [identity] and its associated types as the (symbol, term) pairs at the top of [s] — consumed. */
    fun effect(identity: Int, s: Scratch, from: Int): Int {
        sortPairs(s.data, from, s.size)
        val at = appendPool(s.data, from, s.size - from)
        val e = add(EFFECT, identity, NONE, NONE, at, s.size - from)
        s.size = from
        return e
    }

    /**
     * An effect row of [nEffects] EFFECT terms, then [nCaught] caught identities,
     * then bound EFFECT terms, all at the top of [s] (consumed); [tail] when open.
     * The pool keeps the effects and bound entries sorted by identity.
     */
    fun row(s: Scratch, from: Int, nEffects: Int, nCaught: Int, tail: Int, flags: Int = 0): Int {
        sortByIdentity(s.data, from, from + nEffects)
        sortByIdentity(s.data, from + nEffects + nCaught, s.size)
        val at = poolSize
        ensurePool(2 + s.size - from)
        pool[poolSize++] = nEffects
        System.arraycopy(s.data, from, pool, poolSize, nEffects); poolSize += nEffects
        pool[poolSize++] = nCaught
        System.arraycopy(s.data, from + nEffects, pool, poolSize, s.size - from - nEffects); poolSize += s.size - from - nEffects
        val r = add(ROW, tail, NONE, flags, at, 2 + s.size - from)
        s.size = from
        return r
    }

    /** An empty row: closed when [tail] is [NONE]. */
    fun emptyRow(tail: Int = NONE): Int = row(scratch, scratch.size, 0, 0, tail)

    private fun sortByIdentity(d: IntArray, from: Int, to: Int) {
        for (i in from + 1 until to) {
            val v = d[i]; val k = a[find(v)]
            var j = i - 1
            while (j >= from && a[find(d[j])] > k) { d[j + 1] = d[j]; j-- }
            d[j + 1] = v
        }
    }

    // A row's parts: the effects it has, the identities it catches, the effects bound through its tail.
    fun rowEffects(r: Int): Int = pool[poolAt[r]]
    fun rowEffect(r: Int, i: Int): Int = pool[poolAt[r] + 1 + i]
    fun rowCaught(r: Int): Int = pool[poolAt[r] + 1 + pool[poolAt[r]]]
    fun rowCaughtAt(r: Int, i: Int): Int = pool[poolAt[r] + 2 + pool[poolAt[r]] + i]
    fun rowBound(r: Int): Int = poolLen[r] - 2 - pool[poolAt[r]] - rowCaught(r)
    fun rowBoundAt(r: Int, i: Int): Int = pool[poolAt[r] + 2 + pool[poolAt[r]] + rowCaught(r) + i]

    /**
     * [r]'s effects — its own and those its tail was bound to — pushed onto [s];
     * returns the tail still open, or [NONE]. An effect met twice is pushed once.
     */
    fun effects(r0: Int, s: Scratch): Int {
        val from = s.size
        var x = find(r0)
        while (true) {
            if (kind[x] == VAR) return x
            if (kind[x] != ROW) throw UnifyError("An effect row bound to a ${KIND_NAMES[kind[x].toInt()]}")
            for (i in 0 until rowEffects(x)) {
                val e = find(rowEffect(x, i))
                var dup = false
                for (j in from until s.size) if (sameEffect(a[find(s.data[j])], a[e])) dup = true
                if (!dup) s.push(e)
            }
            if (a[x] == NONE) return NONE
            x = find(a[x])
        }
    }

    /** The bound entries of every row along [r]'s chain, pushed onto [s]. */
    private fun bounds(r0: Int, s: Scratch) {
        var x = find(r0)
        while (kind[x] == ROW) {
            for (i in 0 until rowBound(x)) s.push(rowBoundAt(x, i))
            if (a[x] == NONE) return
            x = find(a[x])
        }
    }

    /**
     * A record of [n] (symbol, term) pairs at the top of [s] — consumed — with
     * row [tail] ([NONE] when closed).
     */
    fun record(identity: Int, s: Scratch, from: Int, tail: Int): Int {
        sortPairs(s.data, from, s.size)
        val at = appendPool(s.data, from, s.size - from)
        val t = add(RECORD, identity, tail, NONE, at, s.size - from)
        s.size = from
        return t
    }

    /** A variant: [nArgs] argument terms, then (symbol, payload or [NONE]) pairs, at the top of [s] — consumed. */
    fun variant(identity: Int, s: Scratch, from: Int, nArgs: Int, tail: Int, flags: Int = 0): Int {
        sortPairs(s.data, from + nArgs, s.size)
        // Pool: argument count, arguments, then the pairs.
        val at = poolSize
        ensurePool(1 + s.size - from)
        pool[poolSize++] = nArgs
        System.arraycopy(s.data, from, pool, poolSize, s.size - from)
        poolSize += s.size - from
        val t = add(VARIANT, identity, tail, flags, at, 1 + s.size - from)
        s.size = from
        return t
    }

    /** A declared or builtin type by name, applied to the argument terms at the top of [s] — consumed. */
    fun app(identity: Int, constructor: Int, s: Scratch, from: Int): Int {
        val at = appendPool(s.data, from, s.size - from)
        val t = add(APP, identity, constructor, NONE, at, s.size - from)
        s.size = from
        return t
    }

    /** A newtype wrapping [wrapped], applied to the argument terms `s[from until s.size]` — consumed. */
    fun newtype(identity: Int, name: Int, constructor: Int, wrapped: Int, s: Scratch = scratch, from: Int = s.size): Int {
        val n = s.size - from
        val at = poolSize
        ensurePool(1 + n)
        pool[poolSize++] = name
        System.arraycopy(s.data, from, pool, poolSize, n)
        poolSize += n
        s.size = from
        return add(NEWTYPE, identity, wrapped, constructor, at, 1 + n)
    }

    /** A scratch stack for building a term's parts; [Scratch.size] marks where a part list starts. */
    fun scratch(): Scratch = scratch

    // ---- reading ---------------------------------------------------------------

    /** [t] with every bound variable at its top followed — compressing the path. */
    fun find(t: Int): Int {
        var x = t
        while (kind[x] == VAR && a[x] != NONE) x = a[x]
        var y = t
        while (y != x) {
            val next = a[y]
            a[y] = x
            y = next
        }
        return x
    }

    fun kindOf(t: Int): Byte = kind[t]
    fun a(t: Int): Int = a[t]
    fun b(t: Int): Int = b[t]
    fun c(t: Int): Int = c[t]
    fun poolSize(t: Int): Int = poolLen[t]
    fun pool(t: Int, i: Int): Int = pool[poolAt[t] + i]

    /** Whether [t], read through, is a free variable. */
    fun isFree(t: Int): Boolean = kind[find(t)] == VAR

    /**
     * [r]'s fields — its own and those its row was bound to — pushed onto [s] as
     * sorted (symbol, term) pairs; returns the row still open, or [NONE].
     */
    fun fields(r: Int, s: Scratch): Int {
        val from = s.size
        var x = find(r)
        var tail = NONE
        while (true) {
            for (i in 0 until poolLen[x]) s.push(pool[poolAt[x] + i])
            val t = b[x]
            if (t == NONE) break
            val e = find(t)
            if (kind[e] == VAR) { tail = e; break }
            if (kind[e] != kind[x]) throw UnifyError("A record's row bound to a ${KIND_NAMES[kind[e].toInt()]}")
            x = e
        }
        sortPairs(s.data, from, s.size)
        return tail
    }

    /** As [fields], for a variant's constructors; the arguments are not pushed. */
    fun constructors(v: Int, s: Scratch): Int {
        val from = s.size
        var x = find(v)
        var tail = NONE
        while (true) {
            val nArgs = pool[poolAt[x]]
            for (i in 1 + nArgs until poolLen[x]) s.push(pool[poolAt[x] + i])
            val t = b[x]
            if (t == NONE) break
            val e = find(t)
            if (kind[e] == VAR) { tail = e; break }
            if (kind[e] != VARIANT) throw UnifyError("A variant's row bound to a ${KIND_NAMES[kind[e].toInt()]}")
            x = e
        }
        sortPairs(s.data, from, s.size)
        return tail
    }

    fun variantArgs(v: Int): Int = pool[poolAt[v]]
    fun variantArg(v: Int, i: Int): Int = pool[poolAt[v] + 1 + i]

    // ---- unification -----------------------------------------------------------

    fun unify(x0: Int, y0: Int) {
        val x = bare(find(x0))
        val y = bare(find(y0))
        if (x == y) return
        val kx = kind[x]
        val ky = kind[y]
        when {
            kx == VAR -> bind(x, y)
            ky == VAR -> bind(y, x)
            kx == APP && ky == APP && b[x] == b[y] && poolLen[x] == poolLen[y] && a[x] == a[y] ->
                for (i in 0 until poolLen[x]) unify(pool[poolAt[x] + i], pool[poolAt[y] + i])
            kx == APP || ky == APP -> {
                // A declared type meets a structure, or another name: as declared.
                val ex = if (kx == APP) expand(x) else x
                val ey = if (ky == APP) expand(y) else y
                if (ex == NONE || ey == NONE || (ex == x && ey == y)) mismatch(x, y)
                unify(ex, ey)
            }
            kx != ky -> mismatch(x, y)
            kx == PRIM -> if (a[x] != a[y]) mismatch(x, y)
            kx == FUN -> {
                unify(a[x], a[y]); unify(b[x], b[y])
                // A pure function's row is the empty closed row.
                val rx = if (c[x] == NONE) emptyRow() else c[x]
                val ry = if (c[y] == NONE) emptyRow() else c[y]
                if (c[x] != NONE || c[y] != NONE) unify(rx, ry)
            }
            kx == ROW -> unifyEffectRows(x, y)
            kx == EFFECT -> {
                if (!sameEffect(a[x], a[y])) mismatch(x, y)
                unifyAssoc(x, y)
            }
            kx == RECORD -> { sameIdentity(x, y); unifyRows(x, y, record = true) }
            kx == VARIANT -> {
                sameIdentity(x, y)
                val n = pool[poolAt[x]]
                if (n == pool[poolAt[y]]) for (i in 1..n) unify(pool[poolAt[x] + i], pool[poolAt[y] + i])
                unifyRows(x, y, record = false)
            }
            kx == NEWTYPE -> {
                // Nominal: the same declaration — by hash when both have one (two
                // modules' same-named newtypes are distinct), else by name.
                sameIdentity(x, y)
                val ids = types.identities
                val sameDecl = ids.isDeclared(a[x]) && ids.isDeclared(a[y]) && ids.hash(a[x]) == ids.hash(a[y])
                if (!sameDecl && pool[poolAt[x]] != pool[poolAt[y]]) mismatch(x, y)
                // Arguments too: a phantom parameter is in them and nowhere in the wrapped type.
                if (poolLen[x] == poolLen[y]) for (i in 1 until poolLen[x]) unify(pool[poolAt[x] + i], pool[poolAt[y] + i])
                unify(b[x], b[y])
            }
            else -> mismatch(x, y)
        }
    }

    /**
     * A row with nothing in it but an open tail IS that tail: `<...t>` and `t`
     * are one row. Without this, a function annotated `-> T <...>` whose body's
     * row joined the same tail would read as containing itself.
     */
    private fun bare(x: Int): Int {
        var r = x
        // Flags (written on a callback, performed here) say how a row was written,
        // not what is in it: an empty open row is its tail whatever they say.
        while (kind[r] == ROW && a[r] != NONE && rowEffects(r) == 0 && rowBound(r) == 0 && rowCaught(r) == 0) {
            r = find(a[r])
        }
        return r
    }

    /**
     * Two identities of one effect. By NAME, as the current core keys a row's
     * effects (`EffectRow.effects` is a set of names): the hash an annotation's
     * row carries and the one an operation's row carries for the same effect
     * are not reliably the same today. Keying effects on their declaration
     * belongs with the identity rework (step 7), for every row at once.
     */
    fun sameEffect(x: Int, y: Int): Boolean {
        if (x == y) return true
        val ids = types.identities
        val nx = types.names.name(ids.name(x)).substringAfterLast("::")
        val ny = types.names.name(ids.name(y)).substringAfterLast("::")
        return nx == ny
    }

    /** Two entries of one effect: their associated types, where both name one, made equal. */
    private fun unifyAssoc(x: Int, y: Int) {
        var i = 0
        var j = 0
        while (i < poolLen[x] && j < poolLen[y]) {
            val kx = pool[poolAt[x] + i]
            val ky = pool[poolAt[y] + j]
            when {
                kx == ky -> { unify(pool[poolAt[x] + i + 1], pool[poolAt[y] + j + 1]); i += 2; j += 2 }
                kx < ky -> i += 2
                else -> j += 2
            }
        }
    }

    /**
     * Two effect rows made equal, as records' rows are: shared effects' associated
     * types unified, each open tail bound to what only the other has. An effect
     * arriving through a tail meets what that row bound for it.
     */
    private fun unifyEffectRows(x: Int, y: Int) {
        val s = scratch
        val mark = s.size
        val fx = s.size
        val tx = effects(x, s)
        val fy = s.size
        val ty = effects(y, s)
        val end = s.size
        for (i in fx until fy) for (j in fy until end) {
            if (sameEffect(a[find(s.data[i])], a[find(s.data[j])])) unify(s.data[i], s.data[j])
        }
        val onlyX = s.size
        for (i in fx until fy) if ((fy until end).none { sameEffect(a[find(s.data[it])], a[find(s.data[i])]) }) s.push(s.data[i])
        val onlyY = s.size
        for (j in fy until end) if ((fx until fy).none { sameEffect(a[find(s.data[it])], a[find(s.data[j])]) }) s.push(s.data[j])
        val nx = onlyY - onlyX
        val ny = s.size - onlyY
        // What arrives through a tail meets the other side's bound entries.
        val bFrom = s.size
        bounds(x, s); val bMid = s.size; bounds(y, s); val bEnd = s.size
        for (i in onlyY until bFrom) for (k in bFrom until bMid) if (sameEffect(a[find(s.data[k])], a[find(s.data[i])])) unifyAssoc(find(s.data[i]), find(s.data[k]))
        for (i in onlyX until onlyY) for (k in bMid until bEnd) if (sameEffect(a[find(s.data[k])], a[find(s.data[i])])) unifyAssoc(find(s.data[i]), find(s.data[k]))
        s.size = bFrom
        fun names(from: Int, to: Int) = (from until to).map { types.names.name(types.identities.name(a[find(s.data[it])])) }.sorted()
        fun differ(): Nothing = throw UnifyError("Effects differ: ${names(onlyX, onlyY)} on one side, ${names(onlyY, onlyY + ny)} on the other")
        when {
            tx == NONE && ty == NONE -> if (nx > 0 || ny > 0) differ()
            tx == NONE -> { if (ny > 0) differ(); bindEffects(ty, s, onlyX, onlyY, NONE) }
            ty == NONE -> { if (nx > 0) differ(); bindEffects(tx, s, onlyY, onlyY + ny, NONE) }
            tx == ty -> if (nx > 0 || ny > 0) differ()
            else -> {
                val tail = fresh()
                b[tail] = minOf(b[tx], b[ty])
                bindEffects(tx, s, onlyY, onlyY + ny, tail)
                bindEffects(ty, s, onlyX, onlyY, tail)
            }
        }
        s.size = mark
    }

    private fun bindEffects(rowVar: Int, s: Scratch, from: Int, to: Int, tail: Int) {
        val start = s.size
        for (i in from until to) s.push(s.data[i])
        bind(rowVar, row(s, start, to - from, 0, tail))
    }

    private fun bind(v: Int, t: Int) {
        if (kind[t] == VAR) {
            // One variable: the deeper points at the shallower, so the shallower
            // level — the one generalisation must respect — wins.
            val both = closable[t] && closable[v]
            closable[t] = both; closable[v] = both
            if (b[t] > b[v]) { a[t] = v; moveWatches(t, v) } else { a[v] = t; moveWatches(v, t) }
            return
        }
        occursIn = t
        adjust(t, v, b[v])
        a[v] = t
        wake(v)
    }

    /** Occurs check, lowering every variable in [t] to [level] as it goes. */
    private fun adjust(t0: Int, v: Int, level: Int) {
        val t = find(t0)
        when (kind[t]) {
            VAR -> {
                if (t == v) throw UnifyError("Infinite type: a type variable occurs in its own solution" +
                    (if (System.getenv("MEZZE_INFER_TRACE") != null) " (${kind[occursIn]} ${show(occursIn)}) at " +
                        Throwable().stackTrace.drop(1).take(14).joinToString(" < ") { "${it.methodName}:${it.lineNumber}" } else ""))
                if (b[t] > level) b[t] = level
            }
            PRIM -> {}
            FUN -> { adjust(a[t], v, level); adjust(b[t], v, level); if (c[t] != NONE) adjust(c[t], v, level) }
            ROW -> { for (i in 1 until poolLen[t]) if (i != 1 + pool[poolAt[t]]) adjustPart(t, i, v, level); if (a[t] != NONE) adjust(a[t], v, level) }
            EFFECT -> for (i in 1 until poolLen[t] step 2) adjust(pool[poolAt[t] + i], v, level)
            RECORD -> {
                for (i in 0 until poolLen[t] step 2) adjust(pool[poolAt[t] + i + 1], v, level)
                if (b[t] != NONE) adjust(b[t], v, level)
            }
            VARIANT -> {
                val n = pool[poolAt[t]]
                for (i in 1..n) adjust(pool[poolAt[t] + i], v, level)
                for (i in 1 + n until poolLen[t] step 2) pool[poolAt[t] + i + 1].let { if (it != NONE) adjust(it, v, level) }
                if (b[t] != NONE) adjust(b[t], v, level)
            }
            APP -> for (i in 0 until poolLen[t]) adjust(pool[poolAt[t] + i], v, level)
            NEWTYPE -> { adjust(b[t], v, level); for (i in 1 until poolLen[t]) adjust(pool[poolAt[t] + i], v, level) }
        }
    }

    /** A row's pool slot [i] — an effect or bound entry, or a caught identity (left alone). */
    private fun adjustPart(r: Int, i: Int, v: Int, level: Int) {
        val nEff = pool[poolAt[r]]
        val caughtAt = 1 + nEff
        val nCaught = pool[poolAt[r] + caughtAt]
        if (i > caughtAt && i <= caughtAt + nCaught) return
        adjust(pool[poolAt[r] + i], v, level)
    }

    /**
     * Two records' (or variants') rows made equal: shared entries unified, and
     * each side's open row bound to what only the other has. One merge of two
     * sorted lists.
     */
    private fun unifyRows(x: Int, y: Int, record: Boolean) {
        val s = scratch
        val mark = s.size
        val fx = s.size
        val tx = if (record) fields(x, s) else constructors(x, s)
        val fy = s.size
        val ty = if (record) fields(y, s) else constructors(y, s)
        val end = s.size
        // Pass 1: shared entries. A nested unify pushes and pops above [end].
        var i = fx
        var j = fy
        while (i < fy && j < end) {
            val ki = s.data[i]
            val kj = s.data[j]
            when {
                ki == kj -> {
                    val pi = s.data[i + 1]
                    val pj = s.data[j + 1]
                    when {
                        pi == NONE && pj == NONE -> {}
                        pi != NONE && pj != NONE -> unify(pi, pj)
                        else -> throw UnifyError("Constructor '${types.names.name(ki)}' carries a payload in one type and none in the other")
                    }
                    i += 2; j += 2
                }
                ki < kj -> i += 2
                else -> j += 2
            }
        }
        // Pass 2 and 3: what each side has alone.
        val onlyX = s.size
        pushOnly(s, fx, fy, fy, end)
        val onlyY = s.size
        pushOnly(s, fy, end, fx, fy)
        val nx = onlyY - onlyX
        val ny = s.size - onlyY
        when {
            tx == NONE && ty == NONE -> if (nx > 0 || ny > 0) differ(s, onlyX, onlyY, record)
            tx == NONE -> {
                if (ny > 0) differ(s, onlyX, onlyY, record)
                bindRow(ty, s, onlyX, onlyY, NONE, record)
            }
            ty == NONE -> {
                if (nx > 0) differ(s, onlyX, onlyY, record)
                bindRow(tx, s, onlyY, s.size, NONE, record)
            }
            tx == ty -> if (nx > 0 || ny > 0) differ(s, onlyX, onlyY, record)
            else -> {
                val tail = fresh()
                b[tail] = minOf(b[tx], b[ty])
                closable[tail] = closable[tx] && closable[ty]
                bindRow(tx, s, onlyY, s.size, tail, record)
                bindRow(ty, s, onlyX, onlyY, tail, record)
            }
        }
        s.size = mark
    }

    /** Pairs in `s[from until to]` whose symbol is not in the sorted `s[otherFrom until otherTo]`. */
    private fun pushOnly(s: Scratch, from: Int, to: Int, otherFrom: Int, otherTo: Int) {
        var j = otherFrom
        var i = from
        while (i < to) {
            val k = s.data[i]
            while (j < otherTo && s.data[j] < k) j += 2
            if (j >= otherTo || s.data[j] != k) { s.push(k); s.push(s.data[i + 1]) }
            i += 2
        }
    }

    /** Row variable [row] bound to the pairs in `s[from until to]`, then [tail]. */
    private fun bindRow(row: Int, s: Scratch, from: Int, to: Int, tail: Int, record: Boolean) {
        val start = s.size
        for (i in from until to) s.push(s.data[i])
        val ext = if (record) record(Identities.ANONYMOUS, s, start, tail)
            else variant(Identities.ANONYMOUS, s, start, 0, tail)
        bind(row, ext)
    }

    private fun differ(s: Scratch, onlyX: Int, onlyY: Int, record: Boolean): Nothing {
        fun names(from: Int, to: Int) = (from until to step 2).map { types.names.name(s.data[it]) }.sorted()
        val what = if (record) "Record fields" else "Variant constructors"
        throw UnifyError("$what differ: ${names(onlyX, onlyY)} on one side, ${names(onlyY, s.size)} on the other")
    }

    private fun sameIdentity(x: Int, y: Int) {
        val ix = a[x]
        val iy = a[y]
        if (ix == iy) return
        val ids = types.identities
        if (ids.isDeclared(ix) && ids.isDeclared(iy) && ids.hash(ix) != ids.hash(iy)) mismatch(x, y)
    }

    private fun mismatch(x: Int, y: Int): Nothing = throw UnifyError("Type mismatch: ${show(x)} vs ${show(y)}")

    // ---- generalisation --------------------------------------------------------

    /** Run [body] one let-level deeper: what it creates and leaves free is generalisable. */
    inline fun <T> deeper(body: () -> T): T {
        enter()
        try { return body() } finally { leave() }
    }

    fun enter() { level++ }
    fun leave() { level-- }

    /** Every free variable in [t] deeper than the current level becomes generic. */
    fun generalize(t0: Int) {
        val t = find(t0)
        when (kind[t]) {
            VAR -> if (b[t] > level && b[t] != GENERIC) b[t] = GENERIC
            PRIM -> {}
            FUN -> { generalize(a[t]); generalize(b[t]); if (c[t] != NONE) generalize(c[t]) }
            ROW -> {
                for (i in 0 until rowEffects(t)) generalize(rowEffect(t, i))
                for (i in 0 until rowBound(t)) generalize(rowBoundAt(t, i))
                if (a[t] != NONE) generalize(a[t])
            }
            EFFECT -> for (i in 1 until poolLen[t] step 2) generalize(pool[poolAt[t] + i])
            RECORD -> {
                for (i in 0 until poolLen[t] step 2) generalize(pool[poolAt[t] + i + 1])
                if (b[t] != NONE) generalize(b[t])
            }
            VARIANT -> {
                val n = pool[poolAt[t]]
                for (i in 1..n) generalize(pool[poolAt[t] + i])
                for (i in 1 + n until poolLen[t] step 2) pool[poolAt[t] + i + 1].let { if (it != NONE) generalize(it) }
                if (b[t] != NONE) generalize(b[t])
            }
            APP -> for (i in 0 until poolLen[t]) generalize(pool[poolAt[t] + i])
            NEWTYPE -> { generalize(b[t]); for (i in 1 until poolLen[t]) generalize(pool[poolAt[t] + i]) }
        }
    }

    /** Whether [t] has a generic variable in it. */
    fun mentionsGeneric(t0: Int): Boolean {
        val t = find(t0)
        return when (kind[t]) {
            VAR -> b[t] == GENERIC
            PRIM -> false
            FUN -> mentionsGeneric(a[t]) || mentionsGeneric(b[t]) || (c[t] != NONE && mentionsGeneric(c[t]))
            ROW -> (0 until rowEffects(t)).any { mentionsGeneric(rowEffect(t, it)) } || (a[t] != NONE && mentionsGeneric(a[t]))
            EFFECT -> (1 until poolLen[t] step 2).any { mentionsGeneric(pool[poolAt[t] + it]) }
            RECORD -> (0 until poolLen[t] step 2).any { mentionsGeneric(pool[poolAt[t] + it + 1]) } || (b[t] != NONE && mentionsGeneric(b[t]))
            VARIANT -> {
                val n = pool[poolAt[t]]
                (1..n).any { mentionsGeneric(pool[poolAt[t] + it]) } ||
                    (1 + n until poolLen[t] step 2).any { pool[poolAt[t] + it + 1].let { p -> p != NONE && mentionsGeneric(p) } } ||
                    (b[t] != NONE && mentionsGeneric(b[t]))
            }
            APP -> (0 until poolLen[t]).any { mentionsGeneric(pool[poolAt[t] + it]) }
            NEWTYPE -> mentionsGeneric(b[t]) || (1 until poolLen[t]).any { mentionsGeneric(pool[poolAt[t] + it]) }
            else -> false
        }
    }

    /** [t] with each generic variable replaced by a fresh one — one per variable. */
    fun instantiate(t: Int): Int {
        stamp++
        return copy(t)
    }

    private var stamp = 1
    private var copyStamp = IntArray(INITIAL)
    private var copyTo = IntArray(INITIAL)

    private fun copy(t0: Int): Int {
        val t = find(t0)
        when (kind[t]) {
            VAR -> {
                if (b[t] != GENERIC) return t
                if (copyStamp[t] == stamp) return copyTo[t]
                val v = fresh()
                copyStamp[t] = stamp
                copyTo[t] = v
                return v
            }
            PRIM -> return t
            FUN -> {
                val p = copy(a[t]); val r = copy(b[t])
                val rw = if (c[t] == NONE) NONE else copy(c[t])
                return if (p == a[t] && r == b[t] && rw == c[t]) t else function(p, r, rw)
            }
            ROW -> {
                val s = scratch
                val from = s.size
                val n = rowEffects(t)
                for (i in 0 until n) s.push(copy(rowEffect(t, i)))
                val k = rowCaught(t)
                for (i in 0 until k) s.push(rowCaughtAt(t, i))
                for (i in 0 until rowBound(t)) s.push(copy(rowBoundAt(t, i)))
                return row(s, from, n, k, if (a[t] == NONE) NONE else copy(a[t]), c[t])
            }
            EFFECT -> {
                val s = scratch
                val from = s.size
                for (i in 0 until poolLen[t] step 2) { s.push(pool[poolAt[t] + i]); s.push(copy(pool[poolAt[t] + i + 1])) }
                return effect(a[t], s, from)
            }
            RECORD -> {
                val s = scratch
                val from = s.size
                val tail = fields(t, s)
                for (i in from until s.size step 2) s.data[i + 1] = copy(s.data[i + 1])
                return record(a[t], s, from, if (tail == NONE) NONE else copy(tail))
            }
            VARIANT -> {
                val s = scratch
                val from = s.size
                val n = pool[poolAt[t]]
                for (i in 1..n) s.push(copy(pool[poolAt[t] + i]))
                val tail = constructors(t, s)
                for (i in from + n until s.size step 2) s.data[i + 1].let { if (it != NONE) s.data[i + 1] = copy(it) }
                return variant(a[t], s, from, n, if (tail == NONE) NONE else copy(tail), c[t])
            }
            APP -> {
                val s = scratch
                val from = s.size
                for (i in 0 until poolLen[t]) s.push(copy(pool[poolAt[t] + i]))
                return app(a[t], b[t], s, from)
            }
            NEWTYPE -> {
                val s = scratch
                val from = s.size
                for (i in 1 until poolLen[t]) s.push(copy(pool[poolAt[t] + i]))
                val w = copy(b[t])
                return newtype(a[t], pool[poolAt[t]], c[t], w, s, from)
            }
        }
        error("unreachable")
    }

    // ---- the settled table -----------------------------------------------------

    private val genericCounts = HashMap<Int, Int>()

    /** How many generics settled [typeId] has: the size of the array [load] needs. */
    fun genericsOf(typeId: Int): Int = genericCounts[typeId] ?: run {
        val tt = types
        var n = 0
        fun walk(t: Int) {
            if (t == TypeTable.NONE) return
            when (tt.kind(t)) {
                TypeTable.Kind.GENERIC -> n = maxOf(n, tt.a(t) + 1)
                TypeTable.Kind.PRIM -> {}
                TypeTable.Kind.FUN -> { walk(tt.a(t)); walk(tt.b(t)); walk(tt.c(t)); for (i in 0 until tt.poolSize(t)) walk(tt.pool(t, i)) }
                TypeTable.Kind.RECORD, TypeTable.Kind.EFFECT -> { walk(tt.b(t)); for (i in 1 until tt.poolSize(t) step 2) walk(tt.pool(t, i)) }
                TypeTable.Kind.VARIANT -> {
                    walk(tt.b(t))
                    val k = tt.pool(t, 0)
                    for (i in 1..k) walk(tt.pool(t, i))
                    for (i in 2 + k until tt.poolSize(t) step 2) walk(tt.pool(t, i))
                }
                TypeTable.Kind.APP -> for (i in 0 until tt.poolSize(t)) walk(tt.pool(t, i))
                TypeTable.Kind.NEWTYPE -> { walk(tt.b(t)); for (i in 1 until tt.poolSize(t)) walk(tt.pool(t, i)) }
                TypeTable.Kind.ROW -> {
                    walk(tt.a(t))
                    val e = tt.pool(t, 0)
                    for (i in 1..e) walk(tt.pool(t, i))
                    val k = tt.pool(t, e + 1)
                    for (i in e + 2 + k until tt.poolSize(t)) walk(tt.pool(t, i))
                }
                TypeTable.Kind.CONSTRAINT -> {
                    val k = tt.pool(t, 0)
                    for (i in 1..k) walk(tt.pool(t, i))
                    for (i in 2 + k until tt.poolSize(t) step 2) walk(tt.pool(t, i))
                }
            }
        }
        walk(typeId)
        genericCounts[typeId] = n
        n
    }

    /** Settled [typeId] instantiated: every generic a fresh variable. */
    fun instantiateSettled(typeId: Int): Int = load(typeId, IntArray(genericsOf(typeId)) { NONE })

    /**
     * Settled [typeId] as terms: generic `i` as `generics[i]`, made fresh where
     * it is [NONE] (and written back, so one generic is one variable).
     */
    fun load(typeId: Int, generics: IntArray): Int {
        val tt = types
        return when (tt.kind(typeId)) {
            TypeTable.Kind.PRIM -> prim(tt.prim(typeId)!!)
            TypeTable.Kind.GENERIC -> {
                val i = tt.a(typeId)
                if (i >= generics.size) throw Unsupported("a generic beyond those given")
                if (generics[i] == NONE) generics[i] = fresh()
                generics[i]
            }
            // A function's constraints are its scheme's, made obligations by the caller (Infer.instantiateScheme).
            TypeTable.Kind.FUN -> {
                val p = load(tt.a(typeId), generics)
                val r = load(tt.b(typeId), generics)
                function(p, r, if (tt.c(typeId) == TypeTable.NONE) NONE else load(tt.c(typeId), generics))
            }
            TypeTable.Kind.RECORD -> {
                val s = scratch
                val from = s.size
                for (i in 0 until tt.poolSize(typeId) step 2) { s.push(tt.pool(typeId, i)); s.push(load(tt.pool(typeId, i + 1), generics)) }
                val tail = tt.b(typeId).let { if (it == TypeTable.NONE) NONE else load(it, generics) }
                record(tt.a(typeId), s, from, tail)
            }
            TypeTable.Kind.VARIANT -> {
                val s = scratch
                val from = s.size
                val n = tt.pool(typeId, 0)
                for (i in 1..n) s.push(load(tt.pool(typeId, i), generics))
                for (i in 1 + n until tt.poolSize(typeId) step 2) {
                    s.push(tt.pool(typeId, i))
                    s.push(tt.pool(typeId, i + 1).let { if (it == TypeTable.NONE) NONE else load(it, generics) })
                }
                val tail = tt.b(typeId).let { if (it == TypeTable.NONE) NONE else load(it, generics) }
                variant(tt.a(typeId), s, from, n, tail, tt.c(typeId))
            }
            TypeTable.Kind.APP -> {
                val s = scratch
                val from = s.size
                for (i in 0 until tt.poolSize(typeId)) s.push(load(tt.pool(typeId, i), generics))
                app(tt.a(typeId), tt.b(typeId), s, from)
            }
            TypeTable.Kind.NEWTYPE -> {
                val s = scratch
                val from = s.size
                for (i in 1 until tt.poolSize(typeId)) s.push(load(tt.pool(typeId, i), generics))
                val w = load(tt.b(typeId), generics)
                newtype(tt.a(typeId), tt.pool(typeId, 0), tt.c(typeId), w, s, from)
            }
            TypeTable.Kind.ROW -> {
                // The old form keeps an effect written with `having` among its row's
                // instances, not its effects (`<E having 'x = T>`): it is performed
                // all the same. Here every one of them is an effect of the row.
                val s = scratch
                val from = s.size
                val n = tt.pool(typeId, 0)
                for (i in 1..n) s.push(load(tt.pool(typeId, i), generics))
                val k = tt.pool(typeId, n + 1)
                val boundFrom = n + 2 + k
                for (i in boundFrom until tt.poolSize(typeId)) s.push(load(tt.pool(typeId, i), generics))
                val effects = s.size - from
                for (i in n + 2 until n + 2 + k) s.push(tt.pool(typeId, i))
                val tail = tt.a(typeId).let { if (it == TypeTable.NONE) NONE else load(it, generics) }
                row(s, from, effects, k, tail, tt.c(typeId))
            }
            TypeTable.Kind.EFFECT -> {
                val s = scratch
                val from = s.size
                for (i in 0 until tt.poolSize(typeId) step 2) { s.push(tt.pool(typeId, i)); s.push(load(tt.pool(typeId, i + 1), generics)) }
                effect(tt.a(typeId), s, from)
            }
            TypeTable.Kind.CONSTRAINT -> throw Unsupported("a constraint as a type")
        }
    }

    /**
     * [t] as a settled type: each free variable a generic, numbered by first
     * appearance (one numbering for value and row variables). [generics] maps
     * variables already numbered — pass one per scheme.
     */
    fun settle(t0: Int, generics: MutableMap<Int, Int> = HashMap()): Int {
        val tt = types
        val t = find(t0)
        return when (kind[t]) {
            VAR -> tt.generic(generics.getOrPut(t) { generics.size })
            PRIM -> tt.prim(PRIMS[a[t]])
            FUN -> {
                val p = settle(a[t], generics)
                val r = settle(b[t], generics)
                // A row still a variable settles as the empty row open on it: a
                // settled function's effects are always a row.
                val rw = when {
                    c[t] == NONE -> TypeTable.NONE
                    kind[find(c[t])] == VAR -> tt.row(IntArray(0), settle(c[t], generics))
                    else -> settle(c[t], generics)
                }
                tt.function(p, r, rw)
            }
            ROW -> {
                val s = scratch
                val from = s.size
                val tail = effects(t, s)
                val effs = IntArray(s.size - from) { s.data[from + it] }
                s.size = from
                val caught = IntArray(rowCaught(t)) { rowCaughtAt(t, it) }
                val bound = IntArray(rowBound(t)) { rowBoundAt(t, it) }
                tt.row(
                    IntArray(effs.size) { settle(effs[it], generics) },
                    if (tail == NONE) TypeTable.NONE else settle(tail, generics),
                    caught, c[t],
                    IntArray(bound.size) { settle(bound[it], generics) },
                )
            }
            EFFECT -> tt.effect(a[t], IntArray(poolLen[t]) { i -> if (i % 2 == 0) pool[poolAt[t] + i] else settle(pool[poolAt[t] + i], generics) })
            RECORD -> {
                val s = scratch
                val from = s.size
                val tail = fields(t, s)
                val pairs = IntArray(s.size - from)
                for (i in from until s.size step 2) {
                    pairs[i - from] = s.data[i]
                    pairs[i - from + 1] = s.data[i + 1]
                }
                s.size = from
                for (i in pairs.indices step 2) pairs[i + 1] = settle(pairs[i + 1], generics)
                tt.record(a[t], pairs, if (tail == NONE) TypeTable.NONE else settle(tail, generics))
            }
            VARIANT -> {
                val s = scratch
                val from = s.size
                val n = pool[poolAt[t]]
                val args = IntArray(n) { pool[poolAt[t] + 1 + it] }
                val tail = constructors(t, s)
                val pairs = IntArray(s.size - from) { s.data[from + it] }
                s.size = from
                for (i in args.indices) args[i] = settle(args[i], generics)
                for (i in pairs.indices step 2) if (pairs[i + 1] != NONE) pairs[i + 1] = settle(pairs[i + 1], generics)
                    else pairs[i + 1] = TypeTable.NONE
                tt.variant(a[t], pairs, args, if (tail == NONE) TypeTable.NONE else settle(tail, generics), c[t])
            }
            APP -> tt.app(a[t], b[t], IntArray(poolLen[t]) { settle(pool[poolAt[t] + it], generics) })
            NEWTYPE -> {
                val args = IntArray(poolLen[t] - 1) { pool[poolAt[t] + 1 + it] }
                val w = settle(b[t], generics)
                for (i in args.indices) args[i] = settle(args[i], generics)
                tt.newtype(a[t], pool[poolAt[t]], c[t], w, args)
            }
            else -> error("A term of kind ${kind[t]}")
        }
    }

    /** For messages: [t] as the old printer shows a settled type. */
    fun show(t: Int): String = try {
        com.mezze.front.OldTypes(types).fromTable(settle(t)).toString()
    } catch (e: Exception) {
        "<term $t>"
    }

    // ---- storage ---------------------------------------------------------------

    private fun add(k: Byte, av: Int, bv: Int, cv: Int, at: Int, len: Int): Int {
        if (size == kind.size) grow()
        val t = size++
        kind[t] = k; a[t] = av; b[t] = bv; c[t] = cv; poolAt[t] = at; poolLen[t] = len
        closable[t] = false
        return t
    }

    private fun grow() {
        val n = kind.size * 2
        kind = kind.copyOf(n); a = a.copyOf(n); b = b.copyOf(n); c = c.copyOf(n)
        poolAt = poolAt.copyOf(n); poolLen = poolLen.copyOf(n)
        copyStamp = copyStamp.copyOf(n); copyTo = copyTo.copyOf(n)
        closable = closable.copyOf(n)
        watchHead = watchHead.copyOf(n).also { java.util.Arrays.fill(it, n / 2, n, NONE) }
        watchTail = watchTail.copyOf(n).also { java.util.Arrays.fill(it, n / 2, n, NONE) }
    }

    private fun ensurePool(n: Int) {
        if (poolSize + n > pool.size) pool = pool.copyOf(maxOf(pool.size * 2, poolSize + n))
    }

    private fun appendPool(src: IntArray, from: Int, len: Int): Int {
        ensurePool(len)
        val at = poolSize
        System.arraycopy(src, from, pool, at, len)
        poolSize += len
        return at
    }

    /** Insertion sort of the (symbol, value) pairs in `d[from until to]` by symbol — rows are short. */
    private fun sortPairs(d: IntArray, from: Int, to: Int) {
        var i = from + 2
        while (i < to) {
            val k = d[i]
            val v = d[i + 1]
            var j = i - 2
            while (j >= from && d[j] > k) { d[j + 2] = d[j]; d[j + 3] = d[j + 1]; j -= 2 }
            d[j + 2] = k
            d[j + 3] = v
            i += 2
        }
    }

    /** A growable int stack. A part list starts at a [size] mark and is consumed back to it. */
    class Scratch {
        var data = IntArray(256)
        var size = 0
        fun push(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
    }

    companion object {
        const val NONE = -1
        const val GENERIC = Int.MAX_VALUE
        private const val INITIAL = 1024

        const val VAR: Byte = 0
        const val PRIM: Byte = 1
        const val FUN: Byte = 2
        const val RECORD: Byte = 3
        const val VARIANT: Byte = 4
        const val APP: Byte = 5
        const val NEWTYPE: Byte = 6
        const val ROW: Byte = 7
        const val EFFECT: Byte = 8
        private val KIND_NAMES = arrayOf("variable", "primitive", "function", "record", "variant", "named type", "newtype", "effect row", "effect")
        private val PRIMS = TypeTable.Prim.entries.toTypedArray()
    }
}
