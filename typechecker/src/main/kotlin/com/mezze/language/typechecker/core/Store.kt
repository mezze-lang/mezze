package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.identity
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typedast.Hash
import com.mezze.language.typechecker.printing.MismatchStep
import com.mezze.language.typechecker.types.TypeExpansionResult
import com.mezze.language.typechecker.types.expandTypeApplication
import com.mezze.language.typechecker.types.expandTypeApplicationToVariant

/** Two types that cannot be made equal, or another fault in the program: a diagnosis words it. */
class TypeError(val kind: String, message: String) : RuntimeException(message, null, false, false) {
    /** The syntax it is about: what the raise site names, else the innermost expression being typed. Only a diagnosis reads it. */
    var node: Any? = null
    fun at(node: Any?): TypeError { this.node = node; return this }

    /** The fault as the diagnostic its raise site knows the wording of: built only when a diagnosis asks. */
    /** The two types that would not meet, where that is the fault. */
    var left: MezzeType? = null
    var right: MezzeType? = null

    /** The way from the two types first made equal to [left] and [right]: noted only while a diagnosis asks ([Store.explaining]). */
    val path = ArrayList<MismatchStep>(0)

    /** The code and hints the fault is reported with, where the raise site knows them and words nothing more. */
    var code: com.mezze.language.parsedast.diagnostics.ErrorCode? = null

    /** The use of an ability the fault is about, where it is about one. */
    var use: Obligation? = null

    /** Whether the raise site worded [message] for a reader, where the unifier's own is a log's. */
    val said: Boolean get() = code != null && message?.let { it.startsWith("Type mismatch: ") || it.startsWith("Record fields differ: ") || it.startsWith("Effect rows differ: ") } != true
    var hints: List<String> = emptyList()
    fun coded(code: com.mezze.language.parsedast.diagnostics.ErrorCode, vararg hints: String): TypeError { this.code = code; this.hints = hints.toList(); return this }

    var worded: (() -> com.mezze.language.typechecker.TypeCheckError)? = null
    fun worded(by: () -> com.mezze.language.typechecker.TypeCheckError): TypeError { worded = by; return this }
}

/** Something waiting on a variable: tried again when the variable is bound to a type. */
interface Waiter { fun retry() }

/**
 * The types inference works on are [MezzeType]s. A variable inference made (a
 * META variable: a [TypeVar] with a negative id, or a [RowVar] named `?n`) is
 * bound here, destructively; every other variable is one the program or an
 * imported scheme wrote, and inside the declaration that wrote it it is rigid:
 * equal to itself only.
 *
 * Each meta variable has a let-level; one deeper than the level a binding was
 * made at is that binding's to generalise ([generalize] marks it), and
 * [instantiate] gives a generalised type fresh variables.
 */
class Store(private val registry: DeclarationRegistry) {
    private var bound = arrayOfNulls<MezzeType>(1024)
    private var levels = IntArray(1024)
    private var watchers = arrayOfNulls<ArrayList<Waiter>>(1024)

    /** Each variable that stands for a polyglot foreign handle: another variable or an opaque handle type, never a structure. */
    private var foreign = BooleanArray(1024)
    private var vars = 0

    private var rowBound = arrayOfNulls<MezzeType>(256)
    private var rowLevels = IntArray(256)
    private var rowKinds = ByteArray(256)
    private var rowWritten = BooleanArray(256)

    /** Each row that is a tail the program wrote (`{ a: Int, ... }`), or a copy of one, or bound to end in one. */
    private var rowUser = BooleanArray(256)
    private var rowKept = BooleanArray(256)
    private var rowCopied = BooleanArray(256)
    private var rowOrigin = arrayOfNulls<RowVar>(256)
    private var rowOrder = arrayOfNulls<Collection<String>>(256)
    private var rows = 0

    var level = 0
    private val woken = ArrayList<Waiter>()

    // ---- variables -------------------------------------------------------------

    fun fresh(name: String = "t"): VarType {
        if (vars == bound.size) {
            bound = bound.copyOf(vars * 2); levels = levels.copyOf(vars * 2); watchers = watchers.copyOf(vars * 2); foreign = foreign.copyOf(vars * 2)
        }
        val k = vars++
        levels[k] = level
        return VarType(TypeVar(name, 0, -(k + 1)))
    }

    /** A fresh variable as one made at [lvl]: it is generalised by the binding that level belongs to, not a deeper one. */
    fun freshAt(lvl: Int): VarType {
        val at = level
        level = minOf(at, lvl)
        try { return fresh() } finally { level = at }
    }

    /** [v], an unbound variable inference made, stands for a polyglot foreign handle from here on. */
    fun foreignHandle(v: VarType): VarType { foreign[-v.variable.id - 1] = true; return v }

    /**
     * Whether a foreign handle would become [t], a type with a structure a raw guest handle does not have: a type
     * applied to arguments, a variant with constructors, a record, a function, a primitive. By structure, never by name.
     */
    private fun structured(t: MezzeType): Boolean = when (t) {
        is TypeApplication -> t.args.isNotEmpty()
        is VariantType -> t.constructors.isNotEmpty()
        is RecordType, is FunctionType, is EffectRow, IntType, FloatType, StringType, FracType, CharType, BytesType -> true
        is VarType, is NewtypeType -> false
    }

    fun freshRow(kind: Byte = RECORD): RowVar {
        if (rows == rowBound.size) {
            rowBound = rowBound.copyOf(rows * 2); rowLevels = rowLevels.copyOf(rows * 2)
            rowKinds = rowKinds.copyOf(rows * 2); rowWritten = rowWritten.copyOf(rows * 2); rowUser = rowUser.copyOf(rows * 2); rowOrigin = rowOrigin.copyOf(rows * 2)
            rowKept = rowKept.copyOf(rows * 2); rowCopied = rowCopied.copyOf(rows * 2); rowOrder = rowOrder.copyOf(rows * 2)
        }
        val k = rows++
        rowLevels[k] = level
        rowKinds[k] = kind
        return RowVar("?$k")
    }

    /** A row for one read of a value whose type is already a record: it names no order of its own. */
    fun readRow(of: MezzeType): RowVar = freshRow().also { if (!isUnbound(prune(of))) rowCopied[index(it)] = true }

    fun isMeta(v: TypeVar): Boolean = v.id < 0
    fun isMeta(r: RowVar): Boolean = r.name[0] == '?'
    private fun index(r: RowVar): Int = r.name.substring(1).toInt()

    /** [t] with the variables at its head read through. */
    fun prune(t: MezzeType): MezzeType {
        var x = t
        while (x is VarType && x.variable.id < 0) x = bound[-x.variable.id - 1] ?: return x
        return x
    }

    fun isUnbound(t: MezzeType): Boolean = t is VarType && t.variable.id < 0

    /** [w] is retried when [v], an unbound meta variable, is bound to a type. */
    fun watch(v: VarType, w: Waiter) {
        val k = -v.variable.id - 1
        (watchers[k] ?: ArrayList<Waiter>().also { watchers[k] = it }).add(w)
    }

    private val met = HashSet<TypeVar>()

    /** Off while a declaration's signature is laid over its typed body: what that binds is not the body's doing. */
    var recording = true

    /** Whether a variable inference made was bound to the written variable [v]. */
    fun absorbed(v: TypeVar): Boolean = v in met

    /** Everything a binding woke, retried until nothing more wakes. */
    fun drain() {
        while (woken.isNotEmpty()) woken.removeAt(woken.size - 1).retry()
    }

    /** Set by a diagnosis: each binding made is noted in it, so that a unification that fails part-way can be taken back. */
    private var trail: ArrayList<Any?>? = null

    /** Where the bindings noted so far end: [rollback] takes back the ones made after. */
    fun mark(): Int = (trail ?: ArrayList<Any?>().also { trail = it }).size

    fun rollback(to: Int, wokenTo: Int) {
        val made = trail ?: return
        while (made.size > to) {
            val ws = made.removeAt(made.size - 1)
            when (val k = made.removeAt(made.size - 1)) {
                is RowVar -> { rowBound[index(k)] = null; rowOrder[index(k)] = null }
                is Int -> {
                    val t = bound[k]?.let(::prune)
                    bound[k] = null
                    @Suppress("UNCHECKED_CAST") val mine = ws as ArrayList<Waiter>?
                    watchers[k] = mine
                    // The waiters went to the variable it was bound to: they come back.
                    if (mine != null && t is VarType && t.variable.id < 0) {
                        val j = -t.variable.id - 1
                        val theirs = watchers[j]
                        if (theirs === mine) watchers[j] = null else if (theirs != null) repeat(mine.size) { theirs.removeAt(theirs.size - 1) }
                    }
                }
            }
        }
        while (woken.size > wokenTo) woken.removeAt(woken.size - 1)
        unified.clear()
    }

    /** How many waiters stand woken and not yet retried. */
    val wokenCount: Int get() = woken.size

    /** While a diagnosis runs: [t0], a variable already bound, so that one bound to what it stands for is bound to it — and where a type came from can be read back. */
    private fun via(t0: MezzeType): MezzeType? = if (trail != null && t0 is VarType && t0.variable.id < 0 && bound[-t0.variable.id - 1] != null) t0 else null

    /** Set by a diagnosis: told of each meta variable bound, by its index, so it can note where in the program that was ([Diagnosis.origin]). */
    var onBind: ((Int) -> Unit)? = null

    /** The index [onBind] is told for the meta variable [v]; -1 for a variable the program wrote. */
    fun indexOf(v: VarType): Int = if (v.variable.id < 0) -v.variable.id - 1 else -1

    /** What the meta variable [v] is bound to, itself perhaps a bound variable; null when it is unbound. */
    fun link(v: VarType): MezzeType? = if (v.variable.id < 0) bound[-v.variable.id - 1] else null

    private fun bind(v: VarType, t: MezzeType, through: MezzeType? = null) {
        val k = -v.variable.id - 1
        if (foreign[k]) {
            // The kind goes with the handle: a plain variable it meets is a handle too.
            if (t is VarType) { if (t.variable.id < 0) foreign[-t.variable.id - 1] = true }
            else if (structured(t)) throw TypeError("foreign-handle", "A polyglot foreign handle cannot be a ${TypeText.of(t)}").also { it.left = v; it.right = t }
        }
        // A variable met with a type that contains it: the two sides are what the diagnosis names.
        try { adjust(t, v, levels[k]) } catch (x: TypeError) {
            if (x.kind == "infinite" && x.left == null) { x.left = v; x.right = t }
            throw x
        }
        trail?.let { it.add(k); it.add(watchers[k]) }
        bound[k] = through ?: t
        onBind?.invoke(k)
        if (recording && t is VarType && t.variable.id >= 0) met += t.variable
        val ws = watchers[k] ?: return
        watchers[k] = null
        if (t is VarType && t.variable.id < 0) {
            val j = -t.variable.id - 1
            watchers[j]?.addAll(ws) ?: run { watchers[j] = ws }
        } else woken.addAll(ws)
    }

    /**
     * One walk over a type. A type is a graph — a variable bound once is reached from
     * every place it is written — and a tree only when written out, so a walk that has
     * proved long remembers each node it finishes, by identity, and does not walk it again.
     */
    private class Walk {
        var visits = 0
        var done: java.util.IdentityHashMap<MezzeType, Any>? = null

        /** Inside a function's ability constraints: what [zonk] reaches there and nowhere else no caller can say. */
        var inConstraint = false

        /** The row being bound, while [adjust] walks what it is bound to: met again there, it would contain itself. */
        var row: RowVar? = null

        fun keep(x: MezzeType, result: Any) {
            if (visits > LONG) (done ?: java.util.IdentityHashMap<MezzeType, Any>().also { done = it })[x] = result
        }
    }

    private var spare: Walk? = null

    /** The nodes walks have visited, and unifications begun: what a test of how inference scales counts. */
    var steps = 0L
        private set

    /** One more thing tried on inference's behalf, outside a walk: an impl against an obligation. */
    fun step() { steps++ }

    private inline fun <T> walking(body: (Walk) -> T): T {
        val w = spare ?: Walk()
        spare = null
        try { return body(w) } finally { steps += w.visits; w.visits = 0; w.done = null; w.row = null; spare = w }
    }

    /** Every variable in [t] brought up to the current level: a binding of this level holds it, and no deeper one generalises it. */
    fun lower(t: MezzeType) = adjust(t, null, level)

    /** The occurs check, and every variable in [t0] brought up to [lvl]: it is now reachable from a variable of that level. */
    private fun adjust(t0: MezzeType, v: VarType?, lvl: Int) {
        val t = prune(t0)
        if (t is VarType) adjustVar(t, v, lvl) else if (!t.isGround) walking { adjust(t, v, lvl, it) }
    }

    private fun adjustVar(t: VarType, v: VarType?, lvl: Int) {
        if (t === v || (v != null && t.variable.id == v.variable.id)) throw TypeError("infinite", "an infinite type")
        if (t.variable.id < 0) { val k = -t.variable.id - 1; if (levels[k] > lvl && levels[k] != GENERIC) levels[k] = lvl }
    }

    private fun adjust(t0: MezzeType, v: VarType?, lvl: Int, w: Walk) {
        val t = prune(t0)
        if (t is VarType) { adjustVar(t, v, lvl); return }
        // A ground type holds no variable of either kind.
        if (t.isGround || w.done?.containsKey(t) == true) return
        w.visits++
        when (t) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> Unit
            is RecordType -> { for (x in t.fields.values) adjust(x, v, lvl, w); adjustRow(t.rowVar, v, lvl, w) }
            is VariantType -> {
                for (x in t.constructors.values) if (x != null) adjust(x, v, lvl, w)
                for (x in t.typeArgs) adjust(x, v, lvl, w)
                adjustRow(t.rowVar, v, lvl, w)
            }
            is NewtypeType -> adjust(t.wrappedType, v, lvl, w)
            is TypeApplication -> for (x in t.args) adjust(x, v, lvl, w)
            is FunctionType -> {
                adjust(t.paramType, v, lvl, w); adjust(t.returnType, v, lvl, w)
                t.effects?.let { adjust(it, v, lvl, w) }
            }
            is EffectRow -> {
                for (i in t.effectInstances) for (x in i.associatedTypes.values) adjust(x, v, lvl, w)
                adjustRow(t.rowVar, v, lvl, w)
            }
        }
        w.keep(t, t)
    }

    private fun adjustRow(r: RowVar?, v: VarType?, lvl: Int, w: Walk) {
        if (r == null || !isMeta(r)) return
        // A row bound to a type that holds that row, in a field or a constructor's payload: a type made of itself, which every
        // later walk over it would follow without end (`insert` building `Node { left = insert { … } }` with no type declared).
        if (r == w.row) throw TypeError("infinite", "A record, variant or effect row would have to contain itself.")
        val k = index(r)
        val b = rowBound[k]
        if (b != null) adjust(b, v, lvl, w) else if (rowLevels[k] > lvl && rowLevels[k] != GENERIC) rowLevels[k] = lvl
    }

    // ---- rows ------------------------------------------------------------------

    /** [t] with every bound row variable at its tail read through: its fields, then what the row was bound to. */
    fun record(t: RecordType): RecordType {
        var r = t.rowVar ?: return t
        if (!isMeta(r) || rowBound[index(r)] == null) return t
        var fields = LinkedHashMap(t.fields)
        var tail: RowVar? = r
        var order: Collection<String>? = null
        while (tail != null && isMeta(tail)) {
            val ext = rowBound[index(tail)] as RecordType? ?: break
            for ((k, x) in ext.fields) fields.putIfAbsent(k, x)
            rowOrder[index(tail)]?.let { order = it }
            tail = ext.rowVar
        }
        // Read by its fields before it met the record that says them all: the fields stand in that record's order.
        order?.let { keys ->
            val sorted = LinkedHashMap<String, MezzeType>(fields.size * 2)
            for (k in keys) fields[k]?.let { sorted[k] = it }
            if (sorted.size != fields.size) for ((k, x) in fields) sorted.putIfAbsent(k, x)
            fields = sorted
        }
        // A named open type's row a use found to hold more fields: it prints as those fields ([RecordType.outgrown]).
        val outgrown = t.outgrown || (t.identity is TypeIdentity.Declared && fields.size > t.fields.size)
        return RecordType(fields, tail, t.identity, t.typeArgs, outgrown)
    }

    fun variant(t: VariantType): VariantType {
        val r = t.rowVar ?: return t
        if (!isMeta(r) || rowBound[index(r)] == null) return t
        val ctors = LinkedHashMap(t.constructors)
        var tail: RowVar? = r
        var identity = t.identity
        var args = t.typeArgs
        // A variant met by one a written type closed is that written one, wall and all.
        var wall = t.ascriptionWall
        while (tail != null && isMeta(tail)) {
            val ext = rowBound[index(tail)] as VariantType? ?: break
            for ((k, x) in ext.constructors) ctors.putIfAbsent(k, x)
            if (identity == TypeIdentity.Anonymous) { identity = ext.identity; args = ext.typeArgs }
            if (ext.ascriptionWall) wall = true
            tail = ext.rowVar
        }
        return VariantType(ctors, tail, args, identity, wall)
    }

    fun effects(t: EffectRow): EffectRow {
        val r = t.rowVar ?: return t
        if (!isMeta(r) || rowBound[index(r)] == null) return t
        val names = LinkedHashSet(t.effects)
        val hashes = HashMap(t.effectHashes)
        val instances = LinkedHashSet(t.effectInstances)
        var tail: RowVar? = r
        while (tail != null && isMeta(tail)) {
            val ext = rowBound[index(tail)] as EffectRow? ?: break
            names.addAll(ext.effects); hashes.putAll(ext.effectHashes); instances.addAll(ext.effectInstances)
            tail = ext.rowVar
        }
        return t.copy(effects = names, effectInstances = instances, effectHashes = hashes, rowVar = tail)
    }

    fun rowIsUnbound(r: RowVar?): Boolean = r != null && isMeta(r) && rowBound[index(r)] == null

    /** Whether [r] is an unbound row inference made for itself, not a use's copy of a row the program wrote. */
    fun rowIsInferred(r: RowVar?): Boolean = r != null && isMeta(r) && rowBound[index(r)] == null && !rowWritten[index(r)]

    /** Two effect row tails made one: what either stands for, both do. */
    fun joinTails(a: RowVar, b: RowVar) {
        if (a == b) return
        when {
            isMeta(a) -> bindRow(a, EffectRow(emptySet(), rowVar = b))
            isMeta(b) -> bindRow(b, EffectRow(emptySet(), rowVar = a))
            else -> throw TypeError("effects", "This function performs what two different open rows (`<...>`) stand for. Each belongs to another function's " +
                "signature, to be chosen by that function's caller, so no one row carries both.").coded(
                com.mezze.language.parsedast.diagnostics.ErrorCode.V0714_OPEN_ROW_NOT_CARRIED,
                "leave the inner function unannotated so its row is inferred, or pass the outer callback to it as an argument",
            )
        }
    }

    /** An effect row that stands beside [vars] and [rows]: no deeper than the shallowest of them, so it is made generic only when they are. */
    fun rowBeside(vars: List<VarType>, rows: List<RowVar> = emptyList()): RowVar = freshRow(EFFECT).also { r ->
        var lvl = level
        for (v in vars) if (v.variable.id < 0) { val l = levels[-v.variable.id - 1]; if (l != GENERIC && l < lvl) lvl = l }
        for (x in rows) if (isMeta(x)) { val l = rowLevels[index(x)]; if (l != GENERIC && l < lvl) lvl = l }
        rowLevels[index(r)] = lvl
    }

    /** The unbound effect row [r] said to be [ext]. */
    fun bindEffects(r: RowVar, ext: EffectRow) = bindRow(r, ext)

    private fun bindRow(r: RowVar, ext: MezzeType) {
        val k = index(r)
        // A row is never bound to a row that ends in itself.
        var tail = when (ext) { is RecordType -> ext.rowVar; is VariantType -> ext.rowVar; is EffectRow -> ext.rowVar; else -> null }
        while (tail != null && isMeta(tail)) {
            if (tail == r) throw TypeError("infinite", "A record, variant or effect row would have to contain itself.").coded(
                com.mezze.language.parsedast.diagnostics.ErrorCode.T0207_INFINITE_TYPE, "a value is being used as a part of itself; check what is passed back into what made it",
            )
            tail = when (val b = rowBound[index(tail)]) { is RecordType -> b.rowVar; is VariantType -> b.rowVar; is EffectRow -> b.rowVar; else -> null }
        }
        // The occurs check for the row: it is in no field of what it is bound to, at any depth.
        walking { w -> w.row = r; adjust(ext, null, rowLevels[k], w) }
        trail?.let { it.add(r); it.add(null) }
        rowBound[k] = ext
        // A written open tail stays one through what it is bound to.
        if (rowUser[k]) {
            var end = when (ext) { is RecordType -> ext.rowVar; is VariantType -> ext.rowVar; is EffectRow -> ext.rowVar; else -> null }
            while (end != null && isMeta(end)) end = when (val b = rowBound[index(end)]) { is RecordType -> b.rowVar; is VariantType -> b.rowVar; is EffectRow -> b.rowVar; null -> break; else -> null }
            if (end != null && isMeta(end)) rowUser[index(end)] = true
        }
    }

    /** A record tail the program writes open where it writes no type (`{ a, ... } -> …`): it takes what it is passed, as `...` says. */
    fun freshUserRow(): RowVar = freshRow(RECORD).also { rowUser[index(it)] = true; patternOpen += index(it) }

    /** The rows [freshUserRow] made: left unbound, each reads as the `...` it was written as. */
    private val patternOpen = HashSet<Int>()

    /** Whether [r] is a tail the program wrote open (`{ a: Int, ... }`): what is passed there is the callee's choice, at least the fields named. */
    fun userOpen(r: RowVar?): Boolean = r != null && (r.isUserSpecified() || (isMeta(r) && rowUser[index(r)]))


    // ---- unification -----------------------------------------------------------

    fun unify(a0: MezzeType, b0: MezzeType) {
        steps++
        val a = prune(a0)
        val b = prune(b0)
        if (a === b) return
        if (a is VarType && a.variable.id < 0) {
            if (b is VarType && b.variable.id == a.variable.id) return
            bind(a, b, via(b0)); return
        }
        if (b is VarType && b.variable.id < 0) { bind(b, a, via(a0)); return }
        when (a) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> mismatch(a, b)
            is VarType -> if (b !is VarType || b.variable.id != a.variable.id) mismatch(a, b)
            is FunctionType -> {
                if (b !is FunctionType) mismatch(a, b)
                try { unify(a.paramType, b.paramType) } catch (e: TypeError) { throw on(e, PARAM) }
                try { unify(a.returnType, b.returnType) } catch (e: TypeError) { throw on(e, RETURN) }
                try { unifyEffects(a.effects, b.effects) } catch (e: TypeError) { throw on(e, EFFECTS) }
            }
            is RecordType -> when (b) {
                is RecordType -> unifyRecords(a, b)
                is TypeApplication -> unify(a, expand(b) ?: mismatch(a, b))
                else -> mismatch(a, b)
            }
            is VariantType -> when (b) {
                is VariantType -> unifyVariants(a, b)
                is TypeApplication -> unify(a, expand(b) ?: mismatch(a, b))
                else -> mismatch(a, b)
            }
            is NewtypeType -> when (b) {
                is NewtypeType -> {
                    if (a.name != b.name || !sameIdentity(a.identity, b.identity)) mismatch(a, b)
                    unify(a.wrappedType, b.wrappedType)
                }
                // A newtype by its name and by its declaration: one type when one declaration, with nothing more to make equal.
                is TypeApplication -> if (!sameNominal(a.identity, a.name, b.identity, b.constructor)) mismatch(a, b) else byName(b)
                else -> mismatch(a, b)
            }
            is TypeApplication -> when (b) {
                is TypeApplication -> {
                    // One declaration, under one name or — an import may rename it — two.
                    if (((a.constructor == b.constructor && sameIdentity(a.identity, b.identity)) || sameDeclaration(a.identity, b.identity)) && a.args.size == b.args.size) {
                        for (i in a.args.indices) try { unify(a.args[i], b.args[i]); sameGroups(a.args[i], b.args[i]) } catch (e: TypeError) { throw on(e, MismatchStep(MismatchStep.Kind.ARG, index = i)) }
                    } else {
                        val x = expand(a); val y = expand(b)
                        if (x == null && y == null) mismatch(a, b)
                        unify(x ?: a, y ?: b)
                    }
                }
                is NewtypeType -> if (!sameNominal(b.identity, b.name, a.identity, a.constructor)) mismatch(a, b) else byName(a)
                else -> unify(expand(a) ?: mismatch(a, b), b)
            }
            is EffectRow -> { if (b !is EffectRow) mismatch(a, b); unifyEffects(a, b) }
        }
    }

    /** Whether [a0] and [b0] have the same shape wherever both have one: a variable on either side fits anything. Binds nothing. */
    fun compatible(a0: MezzeType, b0: MezzeType): Boolean = compatible(a0, b0, java.util.ArrayList())

    /**
     * [meeting] holds the pairs being compared right now. A pair met again while it is still being compared is a cycle in a
     * shared type graph: nothing new to find on that path, so it holds. How deep the check is never cuts it short.
     */
    private fun compatible(a0: MezzeType, b0: MezzeType, meeting: java.util.ArrayList<Pair<MezzeType, MezzeType>>): Boolean {
        val a = prune(a0)
        val b = prune(b0)
        if (a === b || a is VarType || b is VarType) return a === b || isUnbound(a) || isUnbound(b) ||
            (a is VarType && b is VarType && a.variable.id == b.variable.id)
        if (meeting.any { it.first === a && it.second === b }) return true
        meeting.add(a to b)
        try { return compatibleOnce(a, b, meeting) } finally { meeting.removeAt(meeting.size - 1) }
    }

    private fun compatibleOnce(a: MezzeType, b: MezzeType, meeting: java.util.ArrayList<Pair<MezzeType, MezzeType>>): Boolean {
        return when (a) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> false
            is VarType -> false
            is TypeApplication -> b is TypeApplication && a.constructor == b.constructor && sameIdentity(a.identity, b.identity) &&
                a.args.size == b.args.size && a.args.indices.all { compatible(a.args[it], b.args[it], meeting) }
            is RecordType -> b is RecordType && record(a).let { x -> record(b).let { y ->
                x.fields.keys == y.fields.keys && x.fields.all { (k, v) -> compatible(v, y.fields.getValue(k), meeting) } } }
            is VariantType -> b is VariantType && a.identity == b.identity
            is NewtypeType -> b is NewtypeType && a.name == b.name && sameIdentity(a.identity, b.identity)
            is FunctionType -> b is FunctionType && compatible(a.paramType, b.paramType, meeting) && compatible(a.returnType, b.returnType, meeting)
            is EffectRow -> false
        }
    }

    /** While set, a fault notes the way to the types that differ: a diagnosis words it from there. */
    var explaining = false

    private fun on(e: TypeError, step: MismatchStep): TypeError { if (explaining) e.path.add(0, step); return e }

    private fun mismatch(a: MezzeType, b: MezzeType): Nothing {
        rigid?.let { if (a is VarType || b is VarType) throw TypeError("pinned-variable", it) }
        throw TypeError("mismatch", "Type mismatch: ${TypeText.of(a)} vs ${TypeText.of(b)}").also { it.left = a; it.right = b }
    }

    /** While set: a written variable that would have to be a type — or one with another — is the program's fault, as this. */
    var rigid: String? = null

    /** Each newtype's name as an impl's associated type wrote it: met by the newtype itself, which of the two is written follows the order they are met in. */
    val namedByImpl = java.util.IdentityHashMap<TypeApplication, Boolean>()

    private fun byName(app: TypeApplication) {
    }

    private fun sameIdentity(a: TypeIdentity, b: TypeIdentity): Boolean =
        a == b || a == TypeIdentity.Anonymous || b == TypeIdentity.Anonymous || sameDeclaration(a, b)

    /** One declaration: equal hashes when both carry one; else the name is all there is. */
    private fun sameNominal(a: TypeIdentity, an: String, b: TypeIdentity, bn: String): Boolean =
        if (a is TypeIdentity.Declared && b is TypeIdentity.Declared) a.hash == b.hash else an == bn

    /** One declaration under two names: an import may rename it. */
    private fun sameDeclaration(a: TypeIdentity, b: TypeIdentity): Boolean =
        a is TypeIdentity.Declared && b is TypeIdentity.Declared && a.hash == b.hash

    /** A declared type's name as what it declares, its arguments in place of its parameters; null when it declares no structure. */
    fun expand(app: TypeApplication): MezzeType? = when (val r = expandTypeApplication(app, registry)) {
        is TypeExpansionResult.Record -> r.recordType
        is TypeExpansionResult.Variant -> r.variantType
        // A newtype is its own type, not the structure it wraps: by its name it declares nothing another type can be.
        is TypeExpansionResult.Newtype -> null
        TypeExpansionResult.NotFound -> expandTypeApplicationToVariant(app, registry)
    }?.let { declared(it, app.args) }

    /**
     * What a declaration writes `<...>` for on a function it holds, in one use of it: a row of that use's own, open to what the use
     * meets. Each conversion of a declaration names its written rows afresh, so two uses — or the constructor's payload
     * and the type it builds — would otherwise be two rigid rows that never meet. Rows the arguments [args] bring are the
     * use's and stay as they are. A declared record's or variant's own `...` is the type's openness, and stays the declaration's.
     */
    fun declared(t: MezzeType, args: List<MezzeType> = emptyList()): MezzeType {
        val keep = HashSet<String>()
        for (a in args) rowNames(a, keep)
        return freshRows(t, keep, HashMap())
    }

    /**
     * [t], an annotation, with each row it writes `<...>` on a function it holds open to [fill]: a value met against it takes
     * those rows, so what the value performs is in the type it is bound at. A row the value left alone is the row the
     * annotation wrote again — a table holding no handler yet is still open to any, and one that holds one performs its effects.
     */
    fun filledBy(t: MezzeType, fill: (MezzeType) -> Unit): MezzeType {
        val made = HashMap<String, RowVar>()
        val open = freshRows(t, emptySet(), made)
        fill(open)
        val written = HashMap<String, RowVar>()
        writtenRows(t, written)
        for ((name, row) in made) {
            val was = written[name] ?: continue
            if (rowIsUnbound(row)) bindEffects(row, EffectRow(emptySet(), rowVar = was))
        }
        return open
    }

    private fun writtenRows(t: MezzeType, into: HashMap<String, RowVar>) {
        when (t) {
            is RecordType -> for (x in t.fields.values) writtenRows(x, into)
            is VariantType -> for (x in t.constructors.values) if (x != null) writtenRows(x, into)
            is FunctionType -> { writtenRows(t.paramType, into); writtenRows(t.returnType, into); t.effects?.rowVar?.let { if (!isMeta(it)) into[it.name] = it } }
            is TypeApplication -> for (x in t.args) writtenRows(x, into)
            is NewtypeType -> writtenRows(t.wrappedType, into)
            else -> Unit
        }
    }

    private fun rowNames(t: MezzeType, into: HashSet<String>) {
        when (t) {
            is RecordType -> { t.rowVar?.let { into += it.name }; for (x in t.fields.values) rowNames(x, into); for (x in t.typeArgs) rowNames(x, into) }
            is VariantType -> { t.rowVar?.let { into += it.name }; for (x in t.constructors.values) if (x != null) rowNames(x, into); for (x in t.typeArgs) rowNames(x, into) }
            is FunctionType -> { rowNames(t.paramType, into); rowNames(t.returnType, into); t.effects?.rowVar?.let { into += it.name } }
            is EffectRow -> t.rowVar?.let { into += it.name }
            is TypeApplication -> for (x in t.args) rowNames(x, into)
            is NewtypeType -> rowNames(t.wrappedType, into)
            else -> Unit
        }
    }

    private fun freshRows(t: MezzeType, keep: Set<String>, map: HashMap<String, RowVar>): MezzeType {
        fun row(r: RowVar?, kind: Byte): RowVar? = if (r == null || isMeta(r) || r.name in keep) r else map.getOrPut(r.name) { freshRow(kind) }
        return when (t) {
            is RecordType -> {
                val r = t.rowVar
                val f = t.fields.mapValues { freshRows(it.value, keep, map) }
                if (r === t.rowVar && f.all { (k, v) -> v === t.fields[k] }) t else t.copy(fields = LinkedHashMap(f), rowVar = r)
            }
            is VariantType -> {
                val r = t.rowVar
                val c = LinkedHashMap<String, MezzeType?>()
                for ((k, v) in t.constructors) c[k] = v?.let { freshRows(it, keep, map) }
                if (r === t.rowVar && c.all { (k, v) -> v === t.constructors[k] }) t else t.copy(constructors = c, rowVar = r)
            }
            is FunctionType -> {
                val p = freshRows(t.paramType, keep, map)
                val ret = freshRows(t.returnType, keep, map)
                val e = t.effects?.let { it.copy(rowVar = row(it.rowVar, EFFECT)) }
                if (p === t.paramType && ret === t.returnType && e?.rowVar == t.effects?.rowVar) t else t.copy(paramType = p, returnType = ret, effects = e)
            }
            is TypeApplication -> {
                val a = t.args.map { freshRows(it, keep, map) }
                if (a.indices.all { a[it] === t.args[it] }) t else t.copy(args = a)
            }
            else -> t
        }
    }

    private fun unifyRecords(a0: RecordType, b0: RecordType) {
        val a = record(a0)
        val b = record(b0)
        // A declared record's name is its identity: two names are two types, whatever their fields.
        if (!sameIdentity(a.identity, b.identity)) mismatch(a, b)
        var onlyA: LinkedHashMap<String, MezzeType>? = null
        var onlyB: LinkedHashMap<String, MezzeType>? = null
        for ((k, x) in a.fields) {
            val y = b.fields[k]
            if (y != null) { try { unify(x, y) } catch (e: TypeError) { throw on(e, MismatchStep(MismatchStep.Kind.FIELD, k)) } } else (onlyA ?: LinkedHashMap<String, MezzeType>().also { onlyA = it })[k] = x
        }
        if (b.fields.size != a.fields.size - (onlyA?.size ?: 0)) {
            for ((k, y) in b.fields) if (k !in a.fields) (onlyB ?: LinkedHashMap<String, MezzeType>().also { onlyB = it })[k] = y
        }
        val ta = a.rowVar
        val tb = b.rowVar
        val metaA = ta != null && isMeta(ta)
        val metaB = tb != null && isMeta(tb)
        fun differ(): Nothing = throw TypeError("record-fields", "Record fields differ: ${TypeText.of(a)} vs ${TypeText.of(b)}").also { it.left = a; it.right = b }
        when {
            metaA && metaB -> {
                if (ta == tb) { if (onlyA != null || onlyB != null) differ(); return }
                if (onlyA == null && onlyB == null) { bindRow(ta!!, RecordType(emptyMap(), tb)); return }
                if ((onlyB != null && rowWritten[index(ta!!)]) || (onlyA != null && rowWritten[index(tb!!)])) {
                    throw TypeError("record-fields", "a field asked of an open record whose annotation does not list it").also { it.left = a; it.right = b }
                }
                val tail = freshRowAt(minOf(rowLevels[index(ta!!)], rowLevels[index(tb!!)]), RECORD)
                bindRow(ta, RecordType(onlyB ?: emptyMap(), tail))
                bindRow(tb, RecordType(onlyA ?: emptyMap(), tail))
            }
            metaA -> { if (onlyA != null) differ(); bindRow(ta!!, RecordType(onlyB ?: emptyMap(), tb)); ordered(a, b, ta) }
            metaB -> { if (onlyB != null) differ(); bindRow(tb!!, RecordType(onlyA ?: emptyMap(), ta)); ordered(b, a, tb) }
            else -> if (onlyA != null || onlyB != null || ta != tb) {
                // Two rows one signature's callers supply: each caller chooses the fields of each, so the two records are never one type.
                if (ta != null && tb != null) callerRow[ta]?.let { x -> callerRow[tb]?.let { y -> if (x.signature == y.signature) twoCallerRows(a, b, x, y) } }
                // Two records each written open over the same fields: a written `...` names no row, so neither says more than the other.
                if (onlyA == null && onlyB == null && ta != null && tb != null && ta.isUserSpecified() && tb.isUserSpecified()) return
                // Two written open, one listing more: the other's row a bare `...` no caller supplies — fields no one sees, which
                // the further ones may be. Which of the two is passed to which is asked where a value is passed ([into], [returned]).
                if (ta != null && tb != null && ta.isUserSpecified() && tb.isUserSpecified() &&
                    ((onlyA == null && onlyB != null && hidden(ta)) || (onlyB == null && onlyA != null && hidden(tb)))) return
                // The same fields, one side's row written open: the closed record is one the open type may be — what it holds is all there is.
                // With more fields than the open type names, too: its `...` is where they go. Which of the two is passed to which
                // is asked where a value is passed ([into]).
                if ((ta == null) != (tb == null) && (ta ?: tb)!!.isUserSpecified()) {
                    if ((if (ta != null) onlyA else onlyB) == null) return
                    differ()
                }
                differ()
            }
        }
    }

    /**
     * [a0] and [b0] made one type, their rows [x0] and [y0] two rows one signature's callers supply (`{ a: { x: Int, ...'a },
     * b: { x: Int, ...'b } }`, or two bare `...`): a caller may pass `{ x, y }` as one and `{ x, z }` as the other, so nothing
     * may take one for the other.
     */
    private fun twoCallerRows(a0: RecordType, b0: RecordType, x0: CallerRow, y0: CallerRow): Nothing {
        // Named in the order the signature writes them.
        val flip = y0.order < x0.order
        val (a, b) = if (flip) b0 to a0 else a0 to b0
        val (x, y) = if (flip) y0 to x0 else x0 to y0
        val (sa, sb) = if (x.param != null && y.param != null && x.param != y.param) "`${x.param}`" to "`${y.param}`" else "`${TypeText.of(a)}`" to "`${TypeText.of(b)}`"
        val wa = x.row.writtenName
        val wb = y.row.writtenName
        val rows = if (wa == null && wb == null) "its two `...` are two rows" else "`...${wa?.let { "'$it" }.orEmpty()}` and `...${wb?.let { "'$it" }.orEmpty()}` are two rows"
        throw TypeError(TWO_CALLER_ROWS, "$sa and $sb may hold different fields: $rows of the signature, and each caller chooses what each holds, " +
            "so a record of one is not a record of the other.")
            .coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH,
                "if they are records of one type, write the same row in both (`...'${wa ?: wb ?: "r"}`)")
            .also { it.left = a; it.right = b }
    }

    /**
     * [read] is a record only its uses have named the fields of, met by [whole], which says them all: its fields
     * stand in [whole]'s order from here on, whatever order they were read in.
     */
    private fun ordered(read: RecordType, whole: RecordType, tail: RowVar) {
        if (rowWritten[index(tail)] || rowCopied[index(tail)] || read.fields.size < 1 || whole.fields.size < 2) return
        val theirs = whole.fields.keys.iterator()
        for (k in read.fields.keys) if (!theirs.hasNext() || theirs.next() != k) { rowOrder[index(tail)] = whole.fields.keys; return }
    }

    /** Each pair of wide declared variants already unified, by identity. */
    private val unified = java.util.IdentityHashMap<VariantType, java.util.IdentityHashMap<VariantType, Boolean>>()

    private fun met(a: VariantType, b: VariantType): Boolean = unified[a]?.containsKey(b) == true

    private fun freshRowAt(lvl: Int, kind: Byte): RowVar = freshRow(kind).also { rowLevels[index(it)] = lvl }

    /** Inside two uses of one declared variant: an open row its payload writes is the declaration's one row, however each conversion named it. */
    private var oneDeclaration = false

    /** Per declaration: whether everything its definition writes is one of its parameters or a closed type — no row, no function, no variable of its own. */
    private val closedDeclarations = HashMap<Hash, Boolean>()

    private fun saidByArguments(identity: TypeIdentity): Boolean {
        val d = identity as? TypeIdentity.Declared ?: return false
        return closedDeclaration(registry.lookupType(d.displayName, d.hash) ?: return false, d.hash)
    }

    private fun closedDeclaration(decl: com.mezze.language.parsedast.ParsedTypeDecl, hash: Hash): Boolean {
        closedDeclarations[hash]?.let { return it }
        // A declaration met again on its own way is closed if the rest of it is.
        closedDeclarations[hash] = true
        val params = decl.typeParams.mapTo(HashSet()) { it.removePrefix("'") }
        fun closed(a: com.mezze.language.parsedast.ParsedTypeAnnotation): Boolean = when (a) { 
            is com.mezze.language.parsedast.ParsedNamedType ->
                if (a.name.startsWith("'")) a.name.removePrefix("'") in params
                else com.mezze.language.ast.PrimitiveTypes.fromName(a.name) != null || a.name in params ||
                    registry.lookupType(a.name)?.let { t -> t.typeParams.isEmpty() && closedDeclaration(t, t.identity) } == true
            is com.mezze.language.parsedast.ParsedTypeApp -> a.args.all(::closed) &&
                (com.mezze.language.ast.BuiltinTypes.isReservedTypeName(a.constructor) || registry.lookupType(a.constructor)?.let { t -> closedDeclaration(t, t.identity) } == true)
            is com.mezze.language.parsedast.ParsedSeqType -> closed(a.elementType)
            is com.mezze.language.parsedast.ParsedRecordType -> !a.isOpen && a.entries.all { closed(it.type) }
            else -> false
        }
        val all = when (val def = decl.definition) {
            is com.mezze.language.parsedast.ParsedVariantDef -> !def.isOpen && def.constructors.all { c -> c.dataType?.let(::closed) ?: true }
            is com.mezze.language.parsedast.ParsedRecordDef -> !def.isOpen && def.fields.all { closed(it.type) }
            is com.mezze.language.parsedast.ParsedNewtypeDef -> true
            else -> false
        }
        closedDeclarations[hash] = all
        return all
    }

    private fun unifyVariants(a0: VariantType, b0: VariantType) {
        val a = variant(a0)
        val b = variant(b0)
        if (a.identity != TypeIdentity.Anonymous && b.identity != TypeIdentity.Anonymous) {
            if (a.identity != b.identity && !sameDeclaration(a.identity, b.identity)) mismatch(a, b)
            // Two types made equal stay equal: a wide declaration met again by the same two types has nothing left to do.
            val wide = a.constructors.size >= WIDE
            if (wide && met(a0, b0)) return
            if (a.typeArgs.size == b.typeArgs.size) for (i in a.typeArgs.indices) try { unify(a.typeArgs[i], b.typeArgs[i]); sameGroups(a.typeArgs[i], b.typeArgs[i]) } catch (e: TypeError) { throw on(e, MismatchStep(MismatchStep.Kind.VARIANT_ARG, index = i)) }
            // A wide declaration whose payloads write nothing but its parameters and closed types: with the arguments equal,
            // the constructors are. A generated equality matches its second argument once per constructor, and unifying
            // every constructor for each of those matches cost the square of their number.
            if (wide && a.typeArgs.size == b.typeArgs.size && saidByArguments(a.identity)) { unified.getOrPut(a0) { java.util.IdentityHashMap() }[b0] = true; return }
            // One declaration: its constructors are the same, whichever written row each side carries.
            val within = oneDeclaration
            oneDeclaration = true
            try {
                for ((k, x) in a.constructors) { val y = b.constructors[k]; if (x != null && y != null) try { unify(x, y) } catch (e: TypeError) { throw on(e, MismatchStep(MismatchStep.Kind.CONSTRUCTOR, k)) } }
            } finally { oneDeclaration = within }
            if (wide) unified.getOrPut(a0) { java.util.IdentityHashMap() }[b0] = true
            return
        }
        var onlyA: LinkedHashMap<String, MezzeType?>? = null
        var onlyB: LinkedHashMap<String, MezzeType?>? = null
        for ((k, x) in a.constructors) {
            if (k in b.constructors) {
                val y = b.constructors[k]
                if (x != null && y != null) { try { unify(x, y) } catch (e: TypeError) { throw on(e, MismatchStep(MismatchStep.Kind.CONSTRUCTOR, k)) } }
                else if (x != y) throw TypeError("payload", "Constructor '$k' payload mismatch").also { it.left = a; it.right = b }
            } else (onlyA ?: LinkedHashMap<String, MezzeType?>().also { onlyA = it })[k] = x
        }
        for ((k, y) in b.constructors) if (k !in a.constructors) (onlyB ?: LinkedHashMap<String, MezzeType?>().also { onlyB = it })[k] = y
        val ta = a.rowVar
        val tb = b.rowVar
        val metaA = ta != null && isMeta(ta)
        val metaB = tb != null && isMeta(tb)
        // A written open group met by another it does not fit.
        fun differ(): Nothing = mismatch(a, b)
        // A closed group holds no constructor it does not list: the program's fault, whether a declaration, a match, a
        // binding or an annotation fixed it.
        fun fixed(closed: VariantType): Nothing = if (closed.rowVar == null) mismatch(a, b) else differ()
        // An open anonymous variant met by a declared one becomes the declared one.
        fun ext(only: Map<String, MezzeType?>?, tail: RowVar?, from: VariantType) =
            VariantType(only ?: emptyMap(), tail, from.typeArgs, from.identity)
        when {
            metaA && metaB -> {
                if (ta == tb) { if (onlyA != null || onlyB != null) differ(); return }
                if (onlyA == null && onlyB == null) { bindRow(ta!!, ext(null, tb, b)); return }
                // Two declarations' groups another module produced combine when their tags are disjoint, or one holds the
                // other; sharing a tag otherwise, the one name would stand for two groups' members.
                val fromA = index(ta!!) in projected
                val fromB = index(tb!!) in projected
                if (fromA && fromB && onlyA != null && onlyB != null && a.constructors.keys.any { it in b.constructors }) {
                    val shared = a.constructors.keys.filter { it in b.constructors }.sorted().joinToString(", ")
                    throw TypeError("mismatch", "Constructor(s) '$shared' belong to both ${com.mezze.language.typechecker.printing.MismatchText.describeVariant(a)} and " +
                        "${com.mezze.language.typechecker.printing.MismatchText.describeVariant(b)}, so these groups cannot combine: the shared name would have to mean both at once. " +
                        "Groups with no tag in common combine freely").coded(com.mezze.language.parsedast.diagnostics.ErrorCode.V0704_UNKNOWN_CONSTRUCTOR)
                }
                val tail = freshRowAt(minOf(rowLevels[index(ta)], rowLevels[index(tb)]), VARIANT)
                if (fromA || fromB) projected += index(tail)
                // Two groups each left open: what both take beyond their constructors, the one they make takes too.
                if (rowKept[index(ta)] && rowKept[index(tb)]) rowKept[index(tail)] = true
                bindRow(ta, ext(onlyB, tail, b))
                bindRow(tb, ext(onlyA, tail, a))
            }
            // A group still being made meets one with constructors it lacks: it takes them, and what it has beyond them is in
            // the other's written `...` ([admits]) — a closed group has no room for it.
            // A value's closed group within an open one still being made is within it, as a value meets the position it is passed to:
            // the open group keeps the tags it has, and [directed] checks which side was the value.
            metaA -> { if (directing && onlyB == null && b.rowVar == null) return; if (onlyA != null && !admits(b)) fixed(b); bindRow(ta!!, ext(onlyB, tb, b)) }
            metaB -> { if (directing && onlyA == null && a.rowVar == null) return; if (onlyB != null && !admits(a)) fixed(a); bindRow(tb!!, ext(onlyA, ta, a)) }
            else -> {
                if (ta != tb) {
                    if (onlyA == null && onlyB == null) return
                    // A value whose closed group lists only tags a written-open group holds is within it, as a value meets the
                    // position it is passed to: which side is the value is checked where the direction is known ([into], [directed]),
                    // and a position written open takes any value of the tags it lists.
                    if ((directing || annotating) && ((ta == null && onlyA == null && writtenOpen(b)) || (tb == null && onlyB == null && writtenOpen(a)))) return
                    // A closed group missing a constructor the other has.
                    if ((ta == null && onlyB != null) || (tb == null && onlyA != null)) mismatch(a, b)
                    // Each side written open (`...`): what one lists the other's `...` may hold.
                    if (ta == null || tb == null || (writtenOpen(a) && writtenOpen(b))) return
                    differ()
                }
                if (onlyA == null && onlyB == null) return
                // Two closed groups: one within the other meets it, as a value meets the position it is passed to — which
                // way it may go is checked where the direction is known ([into]). Neither within the other, or a declared
                // group met by one with tags it does not list: the program's fault.
                if (onlyA != null && onlyB != null) mismatch(a, b)
                val (narrow, wide) = if (onlyA == null) a to b else b to a
                if (!directing && wide.identity == TypeIdentity.Anonymous && (narrow.identity != TypeIdentity.Anonymous || narrow.ascriptionWall)) mismatch(a, b)
            }
        }
    }

    /** A value is being checked against the annotation it is bound under: it is passed where the annotation's type is asked. */
    var annotating = false

    /**
     * [t], another module's scheme, for this module's uses: a closed group of constructors a function produces, that no
     * declaration in scope names and nothing walled, is the group a local function producing it would be — each use's
     * own, and an inferred join (`if c then Pink else calc {}`) adds to it. A pattern still only reads it.
     */
    fun produced(t: MezzeType): MezzeType = when (t) {
        is FunctionType -> { val r = producedGroup(t.returnType, com.mezze.language.ast.SharedWalk()); if (r === t.returnType) t else t.copy(returnType = r) }
        else -> t
    }

    private fun namedHere(id: TypeIdentity): Boolean {
        val here = com.mezze.language.typechecker.types.namedHereTypeNamesOrNull() ?: return true
        if (id is TypeIdentity.Builtin) return true
        return id.displayNameOrNull()?.let { it in here } ?: true
    }

    /** The rows [produced] gave another module's groups, and each use's copy of them. */
    private val projected = HashSet<Int>()

    /**
     * [producedGroupOnce], remembering the parts it gave back unchanged: an imported type built as a graph holds
     * a part at many places, and a part with no group to project is the same wherever it is (one that has one
     * is projected again at each place — each its own row).
     */
    private fun producedGroup(t: MezzeType, walk: com.mezze.language.ast.SharedWalk<Unit>): MezzeType {
        if (walk.get(t) != null) return t
        val out = producedGroupOnce(t, walk)
        if (out === t) walk.put(t, Unit)
        return out
    }

    private fun producedGroupOnce(t: MezzeType, walk: com.mezze.language.ast.SharedWalk<Unit>): MezzeType = when (t) {
        is VariantType -> {
            // A declared group this module does not name is its constructors alone here (rule 4).
            val unnamed = t.identity != TypeIdentity.Anonymous && !namedHere(t.identity)
            if (t.rowVar == null && !t.ascriptionWall && (t.identity == TypeIdentity.Anonymous || unnamed) && t.constructors.isNotEmpty())
                VariantType(t.constructors, freshRowAt(GENERIC, VARIANT).also { projected += index(it) }, if (unnamed) emptyList() else t.typeArgs, TypeIdentity.Anonymous, false)
            else t
        }
        is FunctionType -> produced(t)
        is TypeApplication -> if (t.identity is TypeIdentity.Declared && !namedHere(t.identity)) (expand(t) as? VariantType)?.let { producedGroup(it, walk) } ?: t else t
        is RecordType -> {
            val fields = t.fields.mapValues { producedGroup(it.value, walk) }
            if (fields.entries.all { (k, v) -> v === t.fields[k] }) t else RecordType(fields, t.rowVar, t.identity, t.typeArgs, t.outgrown)
        }
        else -> t
    }

    /** A group whose row was written open (`...`): its row is the writing's, not a variable anything binds. */
    private fun writtenOpen(v: VariantType): Boolean = v.rowVar.let { it != null && !isMeta(it) }

    /**
     * Constructors [open] does not list, met by a group still being made: a written `...` (`let y: | Red, Blue, ... | =
     * Green`, a declared `type Color = | Red, Blue, Green, ... |`) holds them. Whether a match may name one is the
     * match validator's to say: a declared open type may hold it, an annotation's own `...` is reached by `_` (5.8).
     */
    private fun admits(open: VariantType): Boolean = writtenOpen(open)

    /** Two type arguments: a group of constructors there may not differ from the other by a subset, as the container may be written as well as read. */
    private fun sameGroups(x0: MezzeType, y0: MezzeType) {
        val x = prune(x0) as? VariantType ?: return
        val y = prune(y0) as? VariantType ?: return
        val vx = variant(x); val vy = variant(y)
        // A value passed where the container is asked may hold fewer tags in its elements than the position takes ([into] holds it to that).
        if (!directing && vx.rowVar == null && vy.rowVar == null && vx.constructors.keys != vy.constructors.keys) mismatch(x, y)
    }

    /**
     * [value] passed where [demand] is asked: the two made equal, then each group of constructors the value carries held
     * to the position's — a value may carry fewer tags than the position takes, never more. Through a function's
     * parameter the direction turns: the function receives what the caller sends it.
     */
    fun into(demand: MezzeType, value: MezzeType) {
        val was = directing
        directing = true
        try { unify(demand, value) } finally { directing = was }
        directed(value, demand, ArrayList(), false, ArrayList())
    }

    /**
     * Set by the checker: a row written `<...>` on the parameters of a function still being typed, with no annotation on its
     * binding, is `<>` if nothing of the function turns out to carry it — whether a function of that row may go where one
     * performing nothing is asked is then the checker's to say once the function is typed. True when it takes the question.
     */
    var deferOpenIntoPure: ((RowVar, MezzeType) -> Boolean)? = null

    private fun openIntoPure(tail: RowVar, demand: MezzeType): Boolean = deferOpenIntoPure?.invoke(tail, demand) == true

    fun openIntoPureSays(demand: MezzeType): String =
        "A function whose effects are left open (`<...>`) is passed where one that performs nothing is asked (`${TypeText.of(demand)}`): " +
            "what it performs is chosen by the caller of the function it is a parameter of, and whoever calls it from this position would perform that unseen."

    /** Inside [into]: which way a value goes is checked there, so a written group may meet a wider one. */
    private var directing = false

    private fun directed(value0: MezzeType, demand0: MezzeType, path: ArrayList<MismatchStep>, flipped: Boolean, meeting: ArrayList<Triple<MezzeType, MezzeType, Boolean>>) {
        val value = prune(value0)
        val demand = prune(demand0)
        if (value === demand) return
        // A pair met again while it is still being checked, the same way round, is a cycle in a shared type graph: depth never cuts the check short.
        if (meeting.any { it.first === value && it.second === demand && it.third == flipped }) return
        meeting.add(Triple(value, demand, flipped))
        try { directedOnce(value, demand, path, flipped, meeting) } finally { meeting.removeAt(meeting.size - 1) }
    }

    private fun directedOnce(value: MezzeType, demand: MezzeType, path: ArrayList<MismatchStep>, flipped: Boolean, meeting: ArrayList<Triple<MezzeType, MezzeType, Boolean>>) {
        when {
            value is VariantType && demand is VariantType -> {
                if (rowsOnly) return
                val v = variant(value); val d = variant(demand)
                if (d.rowVar != null) return
                // Any value with a tag the closed demand does not list: a value whose own group is still open has the tag too, and
                // [unify] lets a closed group within an open one meet it without saying which was the value.
                val extra = v.constructors.keys.any { it !in d.constructors }
                val open = v.rowVar != null && !isMeta(v.rowVar!!) && v.rowVar!!.isUserSpecified()
                if (extra || open) throw TypeError("mismatch", "Type mismatch: ${TypeText.of(value)} vs ${TypeText.of(demand)}").also {
                    if (flipped) { it.left = v; it.right = d } else { it.left = d; it.right = v }
                    it.path.addAll(path)
                }
            }
            value is RecordType && demand is RecordType -> {
                val v = record(value); val d = record(demand)
                // A value whose type is written open has the fields it names and no others anyone can count on: a position that
                // takes exactly its fields asks for one of them it may not have.
                // With the very fields the position takes, too: written open, it may hold more, and the position takes no more.
                if (d.rowVar == null && v.rowVar != null && !isMeta(v.rowVar!!) && v.rowVar!!.isUserSpecified() && d.fields.keys.none { it !in v.fields }) {
                    val names = d.fields.keys.joinToString(", ")
                    throw TypeError("record-fields", "A value whose type is written open (`{ $names, ... }`) may hold more fields than it names, and this position takes exactly `{ $names }`. " +
                        "Pass a record of exactly those fields, or let the position take more by writing its type open: `{ $names, ... }`.",
                    ).coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, "build the record the position asks for from the value's fields: `{ ${d.fields.keys.joinToString(", ") { "$it = v.$it" }} }`").also {
                        if (flipped) { it.left = v; it.right = d } else { it.left = d; it.right = v }
                        it.path.addAll(path)
                    }
                }
                // A value written open lacking a field the position lists, whatever the position's row: its `...` is not that field.
                if (v.rowVar != null && !isMeta(v.rowVar!!) && v.rowVar!!.isUserSpecified() && d.fields.keys.any { it !in v.fields }) {
                    throw TypeError("record-fields", "Record fields differ: ${TypeText.of(value)} vs ${TypeText.of(demand)}").also {
                        if (flipped) { it.left = v; it.right = d } else { it.left = d; it.right = v }
                        it.path.addAll(path)
                    }
                }
                // A record the caller's row is asked of (`...'r`, written where the caller passes a record too): the caller gets
                // back the other fields it passed, which a record of another row, or a closed one, does not have.
                val dr = d.rowVar
                if (dr != null && !isMeta(dr) && dr in callerRows && v.rowVar != dr) {
                    val shown = dr.writtenName?.let { "...'$it" } ?: "..."
                    throw TypeError("record-fields", "This record goes where `{ ${d.fields.keys.joinToString(", ")}, $shown }` is asked, whose other fields are the ones " +
                        "the caller passed as `$shown`, and it does not have those: whoever passes a record with more fields expects them back.",
                    ).coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, "build it from the record the caller passed, with a spread: `{ ...that, field = value }`").also {
                        if (flipped) { it.left = v; it.right = d } else { it.left = d; it.right = v }
                        it.path.addAll(path)
                    }
                }
                for ((k, t) in d.fields) v.fields[k]?.let { path.add(MismatchStep(MismatchStep.Kind.FIELD, k)); directed(it, t, path, flipped, meeting); path.removeAt(path.size - 1) }
            }
            value is TypeApplication && demand is TypeApplication -> if (value.args.size == demand.args.size) for (i in value.args.indices) {
                path.add(MismatchStep(MismatchStep.Kind.ARG, null, i)); directed(value.args[i], demand.args[i], path, flipped, meeting); path.removeAt(path.size - 1)
            }
            value is FunctionType && demand is FunctionType -> {
                path.add(MismatchStep(MismatchStep.Kind.PARAM)); directed(demand.paramType, value.paramType, path, !flipped, meeting); path.removeAt(path.size - 1)
                path.add(MismatchStep(MismatchStep.Kind.RETURN)); directed(value.returnType, demand.returnType, path, flipped, meeting); path.removeAt(path.size - 1)
                if (rowsOnly) return
                // A position written `<*>` asks for a function that performs: one whose row is closed and performs nothing is not one.
                val asked = demand.effects?.let(::effects)
                val given = value.effects?.let(::effects)
                // A function whose row an annotation leaves open (`<...>`) performs what its caller's caller chooses: a position
                // that asks for one performing nothing would hide that from whoever calls it there.
                val tail = given?.rowVar
                // A position whose own type writes a row for its callback (an operation's `<...>` slot, met at this call's row) carries it.
                if (tail != null && !isMeta(tail) && demand.effects?.rowVar == null && (asked == null || asked.rowVar == null) && !openIntoPure(tail, demand)) {
                    throw TypeError("open-into-pure", openIntoPureSays(demand)).coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, OPEN_INTO_PURE_HINT).also {
                        if (flipped) { it.left = value; it.right = demand } else { it.left = demand; it.right = value }
                        it.path.addAll(path); it.path.add(MismatchStep(MismatchStep.Kind.EFFECTS))
                    }
                }
                if (asked?.performed == true && (given == null || (given.rowVar == null && !given.performed))) {
                    throw TypeError("mismatch", "Type mismatch: ${TypeText.of(value)} vs ${TypeText.of(demand)}").also {
                        if (flipped) { it.left = value; it.right = demand } else { it.left = demand; it.right = value }
                        it.path.addAll(path); it.path.add(MismatchStep(MismatchStep.Kind.EFFECTS))
                    }
                }
            }
        }
    }

    /** Two function rows made equal; an absent row is the closed empty one. An effect's associated types are one set per row. */
    fun unifyEffects(a0: EffectRow?, b0: EffectRow?) {
        if (a0 === b0) return
        val a = a0?.let(::effects)
        val b = b0?.let(::effects)
        val ea = a?.allEffectNames ?: emptySet()
        val eb = b?.allEffectNames ?: emptySet()
        if (a != null && b != null && a.effectInstances.isNotEmpty() && b.effectInstances.isNotEmpty()) {
            for (x in a.effectInstances) for (y in b.effectInstances) if (x.name == y.name) unifyInstances(x, y)
        }
        val ta = a?.rowVar
        val tb = b?.rowVar
        val onlyA = if (eb.containsAll(ea)) emptySet() else ea - eb
        val onlyB = if (ea.containsAll(eb)) emptySet() else eb - ea
        val metaA = ta != null && isMeta(ta)
        val metaB = tb != null && isMeta(tb)
        fun ext(only: Set<String>, from: EffectRow?, tail: RowVar?): EffectRow {
            val instances = from?.effectInstances?.filterTo(LinkedHashSet()) { it.name in only } ?: emptySet()
            return EffectRow(only.filterTo(LinkedHashSet()) { n -> from == null || n in from.effects }, instances,
                from?.effectHashes?.filterKeys { it in only } ?: emptyMap(), tail)
        }
        fun differ(): Nothing = throw TypeError("effects", "Effect rows differ: ${a?.let(TypeText::of) ?: "<>"} vs ${b?.let(TypeText::of) ?: "<>"}").also { it.left = a ?: EffectRow(emptySet()); it.right = b ?: EffectRow(emptySet()) }
        when {
            metaA && metaB -> {
                if (ta == tb) { if (onlyA.isNotEmpty() || onlyB.isNotEmpty()) differ(); return }
                if (onlyA.isEmpty() && onlyB.isEmpty()) { bindRow(ta!!, ext(emptySet(), null, tb)); return }
                val tail = freshRowAt(minOf(rowLevels[index(ta!!)], rowLevels[index(tb!!)]), EFFECT)
                bindRow(ta, ext(onlyB, b, tail))
                bindRow(tb, ext(onlyA, a, tail))
            }
            metaA -> { if (onlyA.isNotEmpty()) differ(); bindRow(ta!!, ext(onlyB, b, tb)) }
            metaB -> { if (onlyB.isNotEmpty()) differ(); bindRow(tb!!, ext(onlyA, a, ta)) }
            else -> if (onlyA.isNotEmpty() || onlyB.isNotEmpty() || ta != tb) {
                // A row with no tail where the other's annotation leaves its row open, and names nothing more.
                // A row written `<...>` and nothing more stands for whatever its function performs: a function that names all it performs is one such.
                if ((ta == null && tb != null && eb.isEmpty()) || (tb == null && ta != null && ea.isEmpty())) return
                differ()
            }
        }
    }

    /** One effect in two rows: its associated types are the same types, whether a row spells a name `'error` (as an annotation does) or `error`. */
    fun unifyInstances(x: EffectInstance, y: EffectInstance) {
        for ((k, v) in x.associatedTypes) (y.associatedTypes[k] ?: y.associatedTypes[if (k.startsWith("'")) k.substring(1) else "'$k"])?.let {
            try { unify(v, it) } catch (e: TypeError) { if (explaining) e.path.addAll(0, listOf(MismatchStep(MismatchStep.Kind.ASSOCIATED, x.name), MismatchStep(MismatchStep.Kind.ASSOCIATED, k))); throw e }
        }
    }

    // ---- generalisation --------------------------------------------------------

    /** Every unbound meta variable in [t0] deeper than the current level becomes generic. */
    fun generalize(t0: MezzeType) { walking { generalize(t0, it) } }

    private fun generalize(t0: MezzeType, w: Walk) {
        val t = prune(t0)
        if (t is VarType) {
            if (t.variable.id < 0) { val k = -t.variable.id - 1; if (levels[k] > level) levels[k] = GENERIC }
            return
        }
        if (t.isGround || w.done?.containsKey(t) == true) return
        w.visits++
        when (t) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> Unit
            is RecordType -> { for (x in t.fields.values) generalize(x, w); generalizeRow(t.rowVar, w) }
            is VariantType -> {
                for (x in t.constructors.values) if (x != null) generalize(x, w)
                for (x in t.typeArgs) generalize(x, w)
                generalizeRow(t.rowVar, w)
            }
            is NewtypeType -> generalize(t.wrappedType, w)
            is TypeApplication -> for (x in t.args) generalize(x, w)
            is FunctionType -> { generalize(t.paramType, w); generalize(t.returnType, w); t.effects?.let { generalize(it, w) } }
            is EffectRow -> {
                for (i in t.effectInstances) for (x in i.associatedTypes.values) generalize(x, w)
                generalizeRow(t.rowVar, w)
            }
        }
        w.keep(t, t)
    }

    private fun generalizeRow(r: RowVar?, w: Walk) {
        if (r == null || !isMeta(r)) return
        val k = index(r)
        val b = rowBound[k]
        if (b != null) generalize(b, w) else if (rowLevels[k] > level) rowLevels[k] = GENERIC
    }

    fun isGeneric(t: MezzeType): Boolean = t is VarType && t.variable.id < 0 && levels[-t.variable.id - 1] == GENERIC

    /** Whether [t0] mentions a variable that [generalize] made generic. */
    fun mentionsGeneric(t0: MezzeType): Boolean = mentions(t0, IS_GENERIC)

    /** Whether [t0] mentions a variable [generalize] would make generic, or has. */
    fun mentionsDeeper(t0: MezzeType): Boolean = mentions(t0, IS_DEEPER)

    /** Whether [t0] mentions any unbound meta variable. */
    fun mentionsMeta(t0: MezzeType): Boolean = mentions(t0, IS_META)

    private fun mentions(t0: MezzeType, which: Int): Boolean {
        val t = prune(t0)
        if (t is VarType) return asked(t, which)
        if (t.isGround) return false
        return walking { mentions(t, which, it) }
    }

    private fun asked(t: VarType, which: Int): Boolean = when (which) {
        IS_GENERIC -> isGeneric(t)
        IS_DEEPER -> t.variable.id < 0 && levels[-t.variable.id - 1] > level
        IS_WRITTEN -> t.variable.id >= 0
        else -> t.variable.id < 0
    }

    private fun mentions(t0: MezzeType, which: Int, w: Walk): Boolean {
        val t = prune(t0)
        if (t is VarType) return asked(t, which)
        // Only a subterm that mentions none is finished and remembered: one that does ends the walk.
        if (t.isGround || w.done?.containsKey(t) == true) return false
        w.visits++
        if (resolveShallow(t).anyChild { mentions(it, which, w) }) return true
        w.keep(t, t)
        return false
    }

    /** Each variable inference made that [t] passes through to what it stands for, bound or not, by id. */
    fun metasAlong(t: MezzeType, into: MutableSet<Int>, seen: MutableSet<MezzeType> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())) {
        var x = t
        while (x is VarType && x.variable.id < 0) { into += x.variable.id; x = bound[-x.variable.id - 1] ?: return }
        if (x is VarType || x.isGround || !seen.add(x)) return
        resolveShallow(x).anyChild { metasAlong(it, into, seen); false }
    }

    /** Each unbound variable inference made that [t0] mentions, by id. */
    fun metas(t0: MezzeType, into: MutableSet<Int>) {
        val t = prune(t0)
        if (t is VarType) { if (t.variable.id < 0) into += t.variable.id; return }
        if (t.isGround) return
        walking { metas(t, into, it) }
    }

    private fun metas(t0: MezzeType, into: MutableSet<Int>, w: Walk) {
        val t = prune(t0)
        if (t is VarType) { if (t.variable.id < 0) into += t.variable.id; return }
        if (t.isGround || w.done?.containsKey(t) == true) return
        w.visits++
        resolveShallow(t).anyChild { metas(it, into, w); false }
        w.keep(t, t)
    }

    /**
     * Each unbound record row inference made that [t0] mentions, by its index (never negative, so it never meets an id
     * [metas] gives): the fields a record a function reads may have beyond the ones it reads. [metas] does not see them.
     */
    fun recordRows(t0: MezzeType, into: MutableSet<Int>) {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
        fun walk(x0: MezzeType) {
            val x = prune(x0)
            if (x is VarType || x.isGround || !seen.add(x)) return
            if (x is RecordType) {
                val r = record(x)
                r.rowVar?.let { if (isMeta(it) && rowBound[index(it)] == null) into += index(it) }
                r.fields.values.forEach(::walk); r.typeArgs.forEach(::walk)
                return
            }
            resolveShallow(x).anyChild { walk(it); false }
        }
        walk(t0)
    }

    /** Whether a record in [t0] is open: it has fields beyond those it lists, still to be found or not seen. */
    fun holdsOpenRecord(t0: MezzeType): Boolean {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
        fun walk(x0: MezzeType): Boolean {
            val x = prune(x0)
            if (x is VarType || x.isGround || !seen.add(x)) return false
            if (x is RecordType) { val r = record(x); return r.rowVar != null || r.fields.values.any(::walk) }
            return resolveShallow(x).anyChild(::walk)
        }
        return walk(t0)
    }

    /** Whether a record in [t0] has fields its supplier decides: an unbound row, inferred or a copy of a written one. */
    fun holdsUnboundRecordRow(t0: MezzeType): Boolean = HashSet<Int>().also { recordRows(t0, it) }.isNotEmpty()

    /** Whether [t0] mentions an unbound record row [generalize] would make generic, or has: one deeper than the current level. */
    fun mentionsDeeperRow(t0: MezzeType): Boolean = HashSet<Int>().also { recordRows(t0, it) }.any { rowLevels[it] > level }

    /** Each record row of [t0] [generalize] made generic, by index. */
    fun genericRecordRows(t0: MezzeType): Set<Int> = HashSet<Int>().also { recordRows(t0, it) }.filterTo(HashSet()) { rowLevels[it] == GENERIC }

    /** A variable inside [t0] that nothing has bound yet, if there is one. */
    fun someMeta(t0: MezzeType): VarType? {
        val ids = HashSet<Int>()
        metas(t0, ids)
        return ids.firstOrNull()?.let { VarType(TypeVar("t", 0, it)) }
    }

    private fun resolveShallow(t: MezzeType): MezzeType = when (t) {
        is RecordType -> record(t)
        is VariantType -> variant(t)
        else -> t
    }

    /**
     * [t] with fresh variables for its generic ones — and, when [all], for every
     * variable the program wrote in it: a finished declaration's or an import's
     * type, used from outside.
     */
    fun instantiate(t: MezzeType, all: Boolean, map: HashMap<Any, Any> = HashMap()): MezzeType {
        val outer = supplied
        supplied = if (all) suppliedRows(t) else null
        try { return walking { instantiate(t, all, map, it) } } finally { supplied = outer }
    }

    /**
     * The written record rows a caller supplies to a function being typed (its parameters' `...'r`, its callbacks' results):
     * a record its body hands back under one of these must be one with that row — the caller's other fields, which the caller
     * expects back. A row written once, or only where the function hands a record out, is no caller's: any record with the
     * fields it lists goes there.
     */
    private val callerRows = HashSet<RowVar>()

    /** A row written bare (`...`) that no caller supplies: fields that exist and no one sees. */
    private fun hidden(r: RowVar): Boolean = r.writtenName == null && r !in callerRows

    /**
     * A record in [t0] whose row is [hidden] — its maker's `...`, fields that exist and that the code holding it cannot
     * see — if there is one: nothing here knows the whole record, so nothing here can choose an impl by it.
     */
    fun hiddenRecord(t0: MezzeType): RecordType? {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
        fun walk(x0: MezzeType): RecordType? {
            val x = prune(x0)
            if (x is VarType || !seen.add(x)) return null
            if (x is RecordType) {
                val r = record(x)
                val row = r.rowVar
                if (row != null && !isMeta(row) && hidden(row)) return r
                for (f in r.fields.values) walk(f)?.let { return it }
                return null
            }
            var found: RecordType? = null
            resolveShallow(x).anyChild { walk(it)?.also { r -> found = r } != null }
            return found
        }
        return walk(t0)
    }

    /**
     * Each record row in [t0] the program wrote where a caller supplies the record — a parameter's `...` or `...'r` — into
     * [into]: fields the function cannot see and its caller's record has. Which impl is for such a record is the caller's
     * to say, as for a parameter written `'a`.
     */
    fun callerWrittenRows(t0: MezzeType, into: MutableSet<RowVar>) {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MezzeType, Boolean>())
        fun walk(x0: MezzeType) {
            val x = prune(x0)
            if (x is VarType || x.isGround || !seen.add(x)) return
            if (x is RecordType) {
                val r = record(x)
                r.rowVar?.let { if (!isMeta(it) && it in callerRows) into += it }
                r.fields.values.forEach(::walk); r.typeArgs.forEach(::walk)
                return
            }
            resolveShallow(x).anyChild { walk(it); false }
        }
        walk(t0)
    }

    /** Whether [t0] holds a record whose row a caller supplies and the program wrote ([callerWrittenRows]). */
    fun holdsCallerWrittenRow(t0: MezzeType): Boolean = HashSet<RowVar>().also { callerWrittenRows(t0, it) }.isNotEmpty()

    /** [t] is the annotation of a function about to be typed: the rows its callers supply are theirs ([callerRows]). */
    fun suppliedByCaller(t: MezzeType) {
        if (t !is FunctionType) return
        val rows = suppliedRows(t)
        callerRows += rows
        // Each row by the signature that writes it and the parameter that brings it: two of one signature are never one row.
        val signature = signatures++
        var order = 0
        (prune(t.paramType) as? RecordType)?.let { p ->
            for ((k, v) in record(p).fields) for (r in suppliedRows(FunctionType(RecordType(linkedMapOf(k to v)), RecordType(emptyMap())))) {
                if (r in rows && r !in callerRow) callerRow[r] = CallerRow(r, signature, k, order++)
            }
        }
        for (r in rows) if (r !in callerRow) callerRow[r] = CallerRow(r, signature, null, order++)
    }

    /** [a] and [b], where both are records whose rows are two rows one signature's callers supply: never one type. */
    fun ofTwoCallerRows(a: MezzeType, b: MezzeType): Pair<RecordType, RecordType>? {
        val x = (prune(a) as? RecordType)?.let(::record) ?: return null
        val y = (prune(b) as? RecordType)?.let(::record) ?: return null
        val ra = x.rowVar ?: return null
        val rb = y.rowVar ?: return null
        if (ra == rb) return null
        val p = callerRow[ra] ?: return null
        val q = callerRow[rb] ?: return null
        return if (p.signature == q.signature) x to y else null
    }

    /** A row of [callerRows]: the signature that wrote it, the parameter its caller passes it in, and where it stands. */
    private class CallerRow(val row: RowVar, val signature: Int, val param: String?, val order: Int)

    private val callerRow = HashMap<RowVar, CallerRow>()
    private var signatures = 0

    /**
     * [value] is what a body gives back where [demand], its annotation, says: a value whose record row is written open goes
     * only where its other fields may, and a record the caller's row is asked of only with that row. [unify] met them already
     * and does not say which way the value went.
     */
    fun returned(demand: MezzeType, value: MezzeType) {
        val was = rowsOnly
        rowsOnly = true
        try { directed(value, demand, ArrayList(), false, ArrayList()) } finally { rowsOnly = was }
    }

    /** Inside [returned]: only what a record's row says is asked. */
    private var rowsOnly = false

    /** In the type [instantiate] is copying for a use: the record rows a caller supplies. */
    private var supplied: Set<RowVar>? = null

    /** In the type [copyingRows] is copying for a use: the record rows that use has its own of. */
    private var copying: Set<RowVar>? = null

    /** How many signatures have written caller rows so far: a local function's own are the ones written after. */
    val signatureCount: Int get() = signatures

    /**
     * The record rows [t] has its callers supply ([suppliedRows]) that a signature written since [since] wrote: a local function's
     * own `...` and `...'r`, not an enclosing function's. Each use of the function has its own, as each use of a top-level one has.
     */
    fun ownCallerRows(t: MezzeType, since: Int): Set<RowVar> =
        suppliedRows(resolve(t)).filterTo(HashSet()) { (callerRow[it]?.signature ?: -1) >= since }

    /** [t], a use of a local function, with each of [rows] ([ownCallerRows]) a row of this use's own. */
    fun copyingRows(t: MezzeType, rows: Set<RowVar>): MezzeType {
        val outer = copying
        copying = rows
        try { return walking { instantiate(t, false, HashMap(), it) } } finally { copying = outer }
    }

    /**
     * The record rows [t] writes where its user supplies the value — a function's parameter, or a callback's result —
     * not only where the type hands one out. Such a row is the user's choice, as a generic row is: whatever record the
     * user passes, with whatever more it has. A row only handed out (`let p: { x: Int, ... }`, a result alone) is the
     * maker's: a user reads the fields it lists and no others.
     */
    private fun suppliedRows(t: MezzeType): Set<RowVar> {
        val out = HashSet<RowVar>()
        val seen = HashSet<Pair<MezzeType, Boolean>>()
        fun walk(x0: MezzeType, given: Boolean) {
            val x = if (x0 is VarType) return else x0
            if (x.isGround || !seen.add(x to given)) return
            when (x) {
                is RecordType -> { if (given) x.rowVar?.let { if (!isMeta(it)) out += it }; for (f in x.fields.values) walk(f, given) }
                is FunctionType -> { walk(x.paramType, !given); walk(x.returnType, given) }
                is VariantType -> { for (p in x.constructors.values) if (p != null) walk(p, given); for (a in x.typeArgs) walk(a, given) }
                is TypeApplication -> for (a in x.args) walk(a, given)
                else -> Unit
            }
        }
        walk(t, false)
        return out
    }

    private fun instantiate(t: MezzeType, all: Boolean, map: HashMap<Any, Any>, w: Walk): MezzeType {
        val x = prune(t)
        when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> return x
            is VarType -> return when {
                x.variable.id < 0 -> if (levels[-x.variable.id - 1] == GENERIC) map.getOrPut(x.variable.id) { fresh() } as MezzeType else x
                // A polyglot foreign handle may be another handle and never a structure.
                all -> map.getOrPut(x.variable.id) { if (x.variable.isForeignKinded) foreignHandle(fresh()) else fresh() } as MezzeType
                else -> x
            }
            is FunctionType -> if (x.isGround && x.abilityConstraints.isEmpty()) return x
            is EffectRow -> Unit
            is RecordType, is VariantType, is NewtypeType, is TypeApplication -> if (x.isGround) return x
        }
        w.done?.get(x)?.let { return it as MezzeType }
        w.visits++
        val copy: MezzeType = when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> x
            is RecordType -> {
                val r = record(x)
                RecordType(r.fields.mapValues { (_, v) -> instantiate(v, all, map, w) }, instRow(r.rowVar, all, map, RECORD), r.identity, r.typeArgs.map { instantiate(it, all, map, w) }, r.outgrown)
            }
            is VariantType -> {
                val r = variant(x)
                VariantType(r.constructors.mapValues { (_, v) -> v?.let { instantiate(it, all, map, w) } }, instRow(r.rowVar, all, map, VARIANT),
                    r.typeArgs.map { instantiate(it, all, map, w) }, r.identity, r.ascriptionWall)
            }
            is NewtypeType -> x.copy(wrappedType = instantiate(x.wrappedType, all, map, w))
            is TypeApplication -> TypeApplication(x.constructor, x.args.map { instantiate(it, all, map, w) }, x.identity)
            is FunctionType -> {
                FunctionType(instantiate(x.paramType, all, map, w), instantiate(x.returnType, all, map, w),
                    x.effects?.let { instantiate(it, all, map, w) as EffectRow },
                    x.abilityConstraints.map { c ->
                        c.copy(typeArgs = c.typeArgs.map { instantiate(it, all, map, w) },
                            associatedTypeBindings = c.associatedTypeBindings.mapValues { (_, v) -> instantiate(v, all, map, w) })
                    })
            }
            is EffectRow -> {
                val r = effects(x)
                if (r.rowVar == null && r.effectInstances.isEmpty()) r
                else r.copy(rowVar = instRow(r.rowVar, all, map, EFFECT),
                    effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> instantiate(v, all, map, w) }) })
            }
        }
        w.keep(x, copy)
        return copy
    }

    /** A copy, for one use, of an effect row a local function's annotation wrote (`<...>`): as a use of a top-level function has. */
    fun writtenRowCopy(r: RowVar): RowVar = freshRow(EFFECT).also { rowWritten[index(it)] = true; rowUser[index(it)] = r.isUserSpecified(); rowOrigin[index(it)] = r }

    private fun instRow(r: RowVar?, all: Boolean, map: HashMap<Any, Any>, kind: Byte): RowVar? = when {
        r == null -> null
        isMeta(r) -> if (rowLevels[index(r)] == GENERIC) map.getOrPut(r) { freshRow(kind).also { rowCopied[index(it)] = true; rowUser[index(it)] = rowUser[index(r)]; rowKept[index(it)] = rowKept[index(r)]; if (index(r) in projected) projected += index(it) } } as RowVar else r
        // A record row the user supplies — one a scheme generalised, or one its annotation wrote (`...`, `...'r`) — for this
        // use: as a generic row is copied for a use in its own module. A signature written as the inferred one is used as
        // the inferred one is.
        all && kind == RECORD && supplied?.contains(r) == true ->
            map.getOrPut(r) { freshRow(kind).also { rowCopied[index(it)] = true; rowUser[index(it)] = r.isUserSpecified() } } as RowVar
        // A record row the type only hands out (a result's `...`, a value annotation's): fields the maker has and its user cannot
        // see. Rigid for every use, as for its maker's own body: a user reads the fields it lists, passes it where a record with
        // more fields may go, and nothing it does says the row is empty.
        all && kind == RECORD -> r
        // A row the program wrote (`...`), for this use: it takes what a value has, not what a reader asks for.
        // A row a local function's own signature writes where its caller supplies the record ([copyingRows]): this use's own.
        kind == RECORD && copying?.contains(r) == true ->
            map.getOrPut(r) { freshRow(kind).also { rowCopied[index(it)] = true; rowUser[index(it)] = r.isUserSpecified() } } as RowVar
        all -> map.getOrPut(r) { freshRow(kind).also { rowWritten[index(it)] = true; rowUser[index(it)] = r.isUserSpecified(); if (kind == EFFECT) rowOrigin[index(it)] = r } } as RowVar
        else -> r
    }

    // ---- sharing ---------------------------------------------------------------

    /** Each type [shared] has built, by what it is made of. */
    private val built = HashMap<Shape, MezzeType>()

    /**
     * [t] with every bound variable read through and each subterm built once: two
     * subterms made of the same parts are one object. A generalised type is kept so —
     * two copies of a scheme that unification made equal again would otherwise double
     * whatever they are put into, at every binding that does it. A type whose tree is
     * small is left as it is.
     */
    fun shared(t: MezzeType): MezzeType {
        val x = prune(t)
        if (x is VarType || x.isGround || weigh(x, LONG) >= 0) return t
        return walking { w -> w.visits = LONG + 1; share(x, w).also { w.visits -= LONG + 1 } }
    }

    /** What is left of [budget] once [t0] is walked as a tree: negative when the tree is larger. */
    private fun weigh(t0: MezzeType, budget: Int): Int {
        val t = prune(t0)
        if (t is VarType || t.isGround) return budget
        var left = budget - 1
        fun child(x: MezzeType) { if (left >= 0) left = weigh(x, left) }
        fun row(r: RowVar?) { if (r != null && isMeta(r)) rowBound[index(r)]?.let(::child) }
        when (t) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> Unit
            is RecordType -> { t.fields.values.forEach(::child); t.typeArgs.forEach(::child); row(t.rowVar) }
            is VariantType -> { for (x in t.constructors.values) if (x != null) child(x); t.typeArgs.forEach(::child); row(t.rowVar) }
            is NewtypeType -> child(t.wrappedType)
            is TypeApplication -> t.args.forEach(::child)
            is FunctionType -> {
                child(t.paramType); child(t.returnType); t.effects?.let(::child)
                for (c in t.abilityConstraints) { c.typeArgs.forEach(::child); c.associatedTypeBindings.values.forEach(::child) }
            }
            is EffectRow -> { for (i in t.effectInstances) i.associatedTypes.values.forEach(::child); row(t.rowVar) }
        }
        return left
    }

    private fun share(t: MezzeType, w: Walk): MezzeType {
        val x = prune(t)
        if (x is VarType || x.isGround) return x
        w.done?.get(x)?.let { return it as MezzeType }
        w.visits++
        val made: MezzeType = when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> x
            is RecordType -> record(x).let { r -> RecordType(r.fields.mapValues { (_, v) -> share(v, w) }, r.rowVar, r.identity, r.typeArgs.map { share(it, w) }, r.outgrown) }
            is VariantType -> variant(x).let { r ->
                VariantType(r.constructors.mapValues { (_, v) -> v?.let { share(it, w) } }, r.rowVar, r.typeArgs.map { share(it, w) }, r.identity, r.ascriptionWall) }
            is NewtypeType -> x.copy(wrappedType = share(x.wrappedType, w))
            is TypeApplication -> TypeApplication(x.constructor, x.args.map { share(it, w) }, x.identity)
            is FunctionType -> FunctionType(share(x.paramType, w), share(x.returnType, w), x.effects?.let { share(it, w) as EffectRow }, x.abilityConstraints)
            is EffectRow -> effects(x).let { r ->
                if (r.effectInstances.isEmpty()) r
                else r.copy(effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> share(v, w) }) })
            }
        }
        // A row is told apart by more than its parts' order: it is kept as it was built.
        val one = if (made is EffectRow) made else built.getOrPut(Shape(made)) { made }
        w.keep(x, one)
        return one
    }

    /**
     * A type by what it is made of, exactly: its own names in their order, and its parts —
     * each the same object, or the same variable. Stricter than the type's own equality,
     * which leaves out the order of fields and how a record's alias was applied.
     */
    private class Shape(val type: MezzeType) {
        private val hash = shallowHash(type)
        override fun hashCode(): Int = hash
        override fun equals(other: Any?): Boolean = other is Shape && hash == other.hash && shallowSame(type, other.type)

        private companion object {
            fun part(t: MezzeType?): Int = when (t) {
                null -> 0
                is VarType -> t.variable.hashCode()
                else -> System.identityHashCode(t)
            }

            fun same(a: MezzeType?, b: MezzeType?): Boolean = a === b || (a is VarType && b is VarType && a.variable == b.variable)

            fun same(a: List<MezzeType>, b: List<MezzeType>): Boolean {
                if (a.size != b.size) return false
                for (i in a.indices) if (!same(a[i], b[i])) return false
                return true
            }

            fun same(a: Map<String, MezzeType?>, b: Map<String, MezzeType?>): Boolean {
                if (a.size != b.size) return false
                val x = a.entries.iterator()
                val y = b.entries.iterator()
                while (x.hasNext()) {
                    val p = x.next(); val q = y.next()
                    if (p.key != q.key || !same(p.value, q.value)) return false
                }
                return true
            }

            fun sameRow(a: EffectRow?, b: EffectRow?): Boolean =
                a === b || (a != null && b != null && a.effectInstances.isEmpty() && b.effectInstances.isEmpty() && a == b && a.effects.toList() == b.effects.toList())

            fun shallowHash(t: MezzeType): Int {
                var h = t.javaClass.hashCode()
                fun add(x: Int) { h = h * 31 + x }
                when (t) {
                    is RecordType -> { for ((k, v) in t.fields) { add(k.hashCode()); add(part(v)) }; add(t.rowVar.hashCode()); add(t.identity.hashCode()); for (a in t.typeArgs) add(part(a)) }
                    is VariantType -> { for ((k, v) in t.constructors) { add(k.hashCode()); add(part(v)) }; add(t.rowVar.hashCode()); add(t.identity.hashCode()); for (a in t.typeArgs) add(part(a)) }
                    is NewtypeType -> { add(t.name.hashCode()); add(part(t.wrappedType)) }
                    is TypeApplication -> { add(t.constructor.hashCode()); for (a in t.args) add(part(a)) }
                    is FunctionType -> { add(part(t.paramType)); add(part(t.returnType)); add(t.effects?.effects?.size ?: -1) }
                    else -> Unit
                }
                return h
            }

            fun shallowSame(a: MezzeType, b: MezzeType): Boolean = when (a) {
                is RecordType -> b is RecordType && a.rowVar == b.rowVar && a.identity == b.identity && same(a.fields, b.fields) && same(a.typeArgs, b.typeArgs)
                is VariantType -> b is VariantType && a.rowVar == b.rowVar && a.identity == b.identity && a.ascriptionWall == b.ascriptionWall &&
                    same(a.constructors, b.constructors) && same(a.typeArgs, b.typeArgs)
                is NewtypeType -> b is NewtypeType && a.name == b.name && a.constructor == b.constructor && a.identity == b.identity && same(a.wrappedType, b.wrappedType)
                is TypeApplication -> b is TypeApplication && a.constructor == b.constructor && a.identity == b.identity && same(a.args, b.args)
                // Constraints are a scheme's own: two functions that carry any are two functions.
                is FunctionType -> b is FunctionType && same(a.paramType, b.paramType) && same(a.returnType, b.returnType) && sameRow(a.effects, b.effects) &&
                    a.abilityConstraints.isEmpty() && b.abilityConstraints.isEmpty()
                else -> a === b
            }
        }
    }

    // ---- reading out -----------------------------------------------------------

    private val named = HashMap<Int, VarType>()

    /** The variable a still-unbound meta variable is written as in the typed tree. */
    private fun nameOf(v: VarType): VarType = named.getOrPut(v.variable.id) {
        var fresh = TypeVar.fresh()
        while (fresh.name in written || fresh.name.removePrefix("'") in written) fresh = TypeVar.fresh()
        VarType(fresh).also { names += it.variable }
    }

    private val written = HashSet<String>()

    /** [name] is a variable the program wrote: no variable inference leaves unbound is written under it. */
    fun reserve(name: String) { written += name }

    private val names = HashSet<TypeVar>()

    /** Whether [v] is the written form of a variable inference left unbound. */
    fun named(v: TypeVar): Boolean = v in names

    /** [t] with every bound variable read through, the unbound ones left as they are. */
    fun resolve(t: MezzeType): MezzeType {
        val x = prune(t)
        return if (x is VarType || x.isGround) x else walking { resolve(x, it) }
    }

    private fun resolve(t: MezzeType, w: Walk): MezzeType {
        val x = prune(t)
        if (x is VarType || (x.isGround && x !is EffectRow)) return x
        w.done?.get(x)?.let { return it as MezzeType }
        w.visits++
        val out: MezzeType = when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> x
            is RecordType -> record(x).let { r -> RecordType(r.fields.mapValues { (_, v) -> resolve(v, w) }, r.rowVar, r.identity, r.typeArgs.map { resolve(it, w) }, r.outgrown) }
            is VariantType -> variant(x).let { r ->
                VariantType(r.constructors.mapValues { (_, v) -> v?.let { resolve(it, w) } }, r.rowVar, r.typeArgs.map { resolve(it, w) }, r.identity, r.ascriptionWall) }
            is NewtypeType -> x.copy(wrappedType = resolve(x.wrappedType, w))
            is TypeApplication -> TypeApplication(x.constructor, x.args.map { resolve(it, w) }, x.identity)
            is FunctionType -> FunctionType(resolve(x.paramType, w), resolve(x.returnType, w), x.effects?.let { resolve(it, w) as EffectRow }, x.abilityConstraints)
            is EffectRow -> effects(x).let { r ->
                if (r.effectInstances.isEmpty()) r
                else r.copy(effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> resolve(v, w) }) })
            }
        }
        w.keep(x, out)
        return out
    }

    /** [t] as it stands when inference is done: every bound variable replaced, every unbound one named, inferred rows closed. */
    fun zonk(t: MezzeType): MezzeType = walking { zonk(t, it) }

    private fun zonk(t: MezzeType, w: Walk): MezzeType {
        val x = prune(t)
        when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> return x
            is VarType -> return if (x.variable.id < 0) nameOf(x) else { written += x.variable.name; x }
            is EffectRow -> Unit
            is RecordType, is VariantType, is NewtypeType, is TypeApplication, is FunctionType -> if (x.isGround) return x
        }
        w.done?.get(x)?.let { return it as MezzeType }
        w.visits++
        val out: MezzeType = when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> x
            is RecordType -> {
                val r = record(x)
                var same = r === x
                val fields = LinkedHashMap<String, MezzeType>(r.fields.size * 2)
                for ((k, v) in r.fields) { val z = zonk(v, w); if (z !== v) same = false; fields[k] = z }
                val tail = zonkRow(r.rowVar, w)
                if (same && tail == r.rowVar && r.outgrown == x.outgrown) x else RecordType(fields, tail, r.identity, r.typeArgs.map { zonk(it, w) }, r.outgrown)
            }
            is VariantType -> {
                val r = variant(x)
                VariantType(r.constructors.mapValues { (_, v) -> v?.let { zonk(it, w) } }, zonkRow(r.rowVar), r.typeArgs.map { zonk(it, w) }, r.identity, r.ascriptionWall)
            }
            is NewtypeType -> x.copy(wrappedType = zonk(x.wrappedType, w))
            is TypeApplication -> TypeApplication(x.constructor, x.args.map { zonk(it, w) }, x.identity)
            is FunctionType -> {
                val p = zonk(x.paramType, w)
                val ret = zonk(x.returnType, w)
                val eff = x.effects?.let { zonkEffects(it, w) }
                val was = w.inConstraint
                w.inConstraint = true
                try {
                    FunctionType(p, ret, eff,
                        x.abilityConstraints.map { c ->
                            c.copy(typeArgs = c.typeArgs.map { zonk(it, w) }, associatedTypeBindings = c.associatedTypeBindings.mapValues { (_, v) -> zonk(v, w) })
                        })
                } finally { w.inConstraint = was }
            }
            is EffectRow -> zonkEffects(x, w) ?: EffectRow(emptySet())
        }
        w.keep(x, out)
        return out
    }

    /** A function's row read out: null when it is closed and empty and nothing marks it. */
    fun zonkEffects(e: EffectRow): EffectRow? = walking { zonkEffects(e, it) }

    private fun zonkEffects(e: EffectRow, w: Walk): EffectRow? {
        val r0 = effects(e)
        val r = if (r0.effectInstances.isEmpty()) r0
            else r0.copy(effectInstances = r0.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> zonk(v, w) }) })
        val tail = r.rowVar
        // A use's copy of a declaration's written row that nothing bound is written as that row.
        if (tail != null && isMeta(tail)) return r.copy(rowVar = namedRows.getOrPut(tail) { rowOrigin[index(tail)] ?: RowVar.userOpen() })
        if (r === e) return e
        val nothing = r.effects.isEmpty() && r.effectInstances.isEmpty() && tail == null
        // A declared callback's row that a pure callback met is still written open.
        val written = e.rowVar
        if (nothing && written != null && isMeta(written)) {
            if (e.declaredOnCallback) return e.copy(rowVar = namedRows.getOrPut(written) { rowOrigin[index(written)] ?: RowVar.userOpen() })
            // A use's copy of a written row that only pure functions met: it is written as the row it copied.
            if (!r.performed) rowOrigin[index(written)]?.let { origin -> return e.copy(rowVar = namedRows.getOrPut(written) { origin }) }
        }
        if (nothing && !r.performed && !e.declaredOnCallback) return null
        return r
    }

    /** The row variable a still-unbound effect row is written as. */
    private val namedRows = HashMap<RowVar, RowVar>()

    private fun zonkRow(r: RowVar?, w: Walk? = null): RowVar? = when {
        r == null || !isMeta(r) -> r
        // A use's copy of a group a scheme left open (`{ x: | A, ... | } -> Int`) is open for this binding's users too.
        rowKept[index(r)] || (rowKinds[index(r)] == VARIANT && rowWritten[index(r)]) -> keptRows.getOrPut(r) { RowVar.fresh().also { keptNames += it } }
        index(r) in patternOpen -> keptRows.getOrPut(r) { RowVar.userOpen() }
        // A record's other fields that its binding generalised: they are a variable of the scheme like any other, so every
        // user — in this module or another — passes a record with more fields, and gets them back where the row comes back.
        rowKinds[index(r)] == RECORD && rowLevels[index(r)] == GENERIC -> when {
            r in keptRows -> keptRows.getValue(r)
            // Not a row only a constraint holds — a decode target's other fields: no caller's value meets it, so nothing
            // could say them, and a decoder reads exactly the fields named. Closed there, it is closed wherever else it is written.
            r in constraintOnly -> null
            w?.inConstraint == true -> { constraintOnly += r; null }
            else -> keptRows.getOrPut(r) { RowVar.fresh().also { keptNames += it } }
        }
        else -> null
    }

    /** The generic record rows first met in a function's ability constraints, and so closed. */
    private val constraintOnly = HashSet<RowVar>()

    private val keptRows = HashMap<RowVar, RowVar>()
    private val keptNames = HashSet<RowVar>()

    /** The rows written open because a pattern only views part of its value: what closes generated rows leaves these. */
    val kept: Set<RowVar> get() = keptNames

    /** [t] is a value a pattern views part of: the fields or constructors nothing names stay unsaid, in its type as written and for whoever uses it. */
    fun keepOpen(t: MezzeType) {
        val tail = when (val x = prune(t)) {
            is RecordType -> record(x).rowVar
            is VariantType -> variant(x).rowVar
            else -> null
        } ?: return
        if (isMeta(tail) && rowBound[index(tail)] == null && !rowWritten[index(tail)]) rowKept[index(tail)] = true
    }

    /**
     * [t] is a value a match took apart by constructors no type declares, with no case for anything else: it is those
     * constructors and no others. Closed so, it is a wall — a group the program fixed, as one it wrote.
     */
    fun closeMatched(t: MezzeType) {
        val x = prune(t) as? VariantType ?: return
        close(variant(x), wall = true)
    }

    /** The group [v] is, its tail an inferred row nothing has kept open: those constructors alone, under the wall when [wall]. */
    private fun close(v: VariantType, wall: Boolean): Boolean {
        val tail = v.rowVar ?: return false
        if (!isMeta(tail) || rowBound[index(tail)] != null || rowWritten[index(tail)] || rowKept[index(tail)]) return false
        bindRow(tail, VariantType(emptyMap(), null, emptyList(), TypeIdentity.Anonymous, wall && v.identity == TypeIdentity.Anonymous))
        return true
    }

    /**
     * [t] is a value a `let` binds: each group in it that a constructor no type declares built, and that still ends in
     * the row it was built with ([built]), is fixed at the binding — those constructors alone. A function's are its own.
     */
    fun closeBuilt(t: MezzeType, built: Set<RowVar>) {
        when (val x = prune(t)) {
            is VariantType -> {
                val v = variant(x)
                if (v.rowVar in built) close(v, wall = false)
                for (p in v.constructors.values) if (p != null) closeBuilt(p, built)
            }
            is RecordType -> for (f in record(x).fields.values) closeBuilt(f, built)
            is TypeApplication -> for (a in x.args) closeBuilt(a, built)
            else -> Unit
        }
    }

    /**
     * Each variable in [t] nothing has bound, and that [may] says nothing can bind any more, is the empty record: no value
     * of that type is ever made — nothing said what it is — so any type stands for it, and this one every ability is known of.
     * Whether any was.
     */
    fun closeUnsettled(t: MezzeType, may: (Int) -> Boolean): Boolean {
        val ids = HashSet<Int>()
        metas(t, ids)
        var any = false
        for (id in ids) {
            if (levels[-id - 1] == GENERIC || foreign[-id - 1] || !may(id)) continue
            unify(VarType(TypeVar("t", 0, id)), RecordType(emptyMap()))
            any = true
        }
        return any
    }

    /** Whether the variable of [id] was made deeper than the level typing is at now: the binding being finished made it. */
    fun deeper(id: Int): Boolean = levels[-id - 1] != GENERIC && levels[-id - 1] > level


    fun closeInferred(t: MezzeType) {
        when (val x = prune(t)) {
            is VariantType -> { val v = variant(x); close(v, wall = false); for (p in v.constructors.values) if (p != null) closeInferred(p) }
            is RecordType -> for (f in record(x).fields.values) closeInferred(f)
            is TypeApplication -> for (a in x.args) closeInferred(a)
            else -> Unit
        }
    }

    companion object {
        /** The kind of the fault two rows one signature's callers supply made one row: a declaration's fault, as two of its written variables made one are. */
        const val TWO_CALLER_ROWS = "two-caller-rows"
        const val OPEN_INTO_PURE_HINT = "let the position carry the effects — write `<...>` on the function type it asks for and on whatever calls or returns it — or call the function here and pass its result"
        const val GENERIC = Int.MAX_VALUE
        const val RECORD: Byte = 0
        const val VARIANT: Byte = 1
        const val EFFECT: Byte = 2

        /** The constructor count from which a pair of declared variants is remembered once unified. */
        const val WIDE = 16

        /** The visits after which a walk remembers the nodes it finishes. */
        const val LONG = 48

        private const val IS_GENERIC = 0
        private const val IS_DEEPER = 1
        private const val IS_WRITTEN = 2
        private const val IS_META = 3
    }
}

private val PARAM = MismatchStep(MismatchStep.Kind.PARAM)
private val RETURN = MismatchStep(MismatchStep.Kind.RETURN)
private val EFFECTS = MismatchStep(MismatchStep.Kind.EFFECTS)
