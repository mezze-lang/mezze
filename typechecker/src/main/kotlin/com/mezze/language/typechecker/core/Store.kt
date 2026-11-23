package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.solving.TypeExpansionResult
import com.mezze.language.typechecker.solving.expandTypeApplication
import com.mezze.language.typechecker.solving.expandTypeApplicationToVariant

/** Two types that cannot be made equal, or another fault in the program: the current core words the diagnostic. */
class TypeError(val kind: String, message: String) : RuntimeException(message, null, false, false)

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
    private var vars = 0

    private var rowBound = arrayOfNulls<MezzeType>(256)
    private var rowLevels = IntArray(256)
    private var rowKinds = ByteArray(256)
    private var rowWritten = BooleanArray(256)
    private var rowOrigin = arrayOfNulls<RowVar>(256)
    private var rows = 0

    var level = 0
    private val woken = ArrayList<Waiter>()

    // ---- variables -------------------------------------------------------------

    fun fresh(name: String = "t"): VarType {
        if (vars == bound.size) {
            bound = bound.copyOf(vars * 2); levels = levels.copyOf(vars * 2); watchers = watchers.copyOf(vars * 2)
        }
        val k = vars++
        levels[k] = level
        return VarType(TypeVar(name, 0, -(k + 1)))
    }

    fun freshRow(kind: Byte = RECORD): RowVar {
        if (rows == rowBound.size) {
            rowBound = rowBound.copyOf(rows * 2); rowLevels = rowLevels.copyOf(rows * 2)
            rowKinds = rowKinds.copyOf(rows * 2); rowWritten = rowWritten.copyOf(rows * 2); rowOrigin = rowOrigin.copyOf(rows * 2)
        }
        val k = rows++
        rowLevels[k] = level
        rowKinds[k] = kind
        return RowVar("?$k")
    }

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

    private fun bind(v: VarType, t: MezzeType) {
        val k = -v.variable.id - 1
        adjust(t, v, levels[k])
        bound[k] = t
        if (recording && t is VarType && t.variable.id >= 0) met += t.variable
        val ws = watchers[k] ?: return
        watchers[k] = null
        if (t is VarType && t.variable.id < 0) {
            val j = -t.variable.id - 1
            watchers[j]?.addAll(ws) ?: run { watchers[j] = ws }
        } else woken.addAll(ws)
    }

    /** The occurs check, and every variable in [t0] brought up to [lvl]: it is now reachable from a variable of that level. */
    private fun adjust(t0: MezzeType, v: VarType?, lvl: Int) {
        val t = prune(t0)
        when (t) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> Unit
            is VarType -> {
                if (t === v || (v != null && t.variable.id == v.variable.id)) throw TypeError("infinite", "an infinite type")
                if (t.variable.id < 0) { val k = -t.variable.id - 1; if (levels[k] > lvl && levels[k] != GENERIC) levels[k] = lvl }
            }
            is RecordType -> { t.fields.values.forEach { adjust(it, v, lvl) }; adjustRow(t.rowVar, v, lvl) }
            is VariantType -> {
                t.constructors.values.forEach { if (it != null) adjust(it, v, lvl) }
                t.typeArgs.forEach { adjust(it, v, lvl) }
                adjustRow(t.rowVar, v, lvl)
            }
            is NewtypeType -> adjust(t.wrappedType, v, lvl)
            is TypeApplication -> t.args.forEach { adjust(it, v, lvl) }
            is FunctionType -> {
                adjust(t.paramType, v, lvl); adjust(t.returnType, v, lvl)
                t.effects?.let { adjust(it, v, lvl) }
            }
            is EffectRow -> {
                t.effectInstances.forEach { i -> i.associatedTypes.values.forEach { adjust(it, v, lvl) } }
                adjustRow(t.rowVar, v, lvl)
            }
        }
    }

    private fun adjustRow(r: RowVar?, v: VarType?, lvl: Int) {
        if (r == null || !isMeta(r)) return
        val k = index(r)
        val b = rowBound[k]
        if (b != null) adjust(b, v, lvl) else if (rowLevels[k] > lvl && rowLevels[k] != GENERIC) rowLevels[k] = lvl
    }

    // ---- rows ------------------------------------------------------------------

    /** [t] with every bound row variable at its tail read through: its fields, then what the row was bound to. */
    fun record(t: RecordType): RecordType {
        var r = t.rowVar ?: return t
        if (!isMeta(r) || rowBound[index(r)] == null) return t
        val fields = LinkedHashMap(t.fields)
        var tail: RowVar? = r
        while (tail != null && isMeta(tail)) {
            val ext = rowBound[index(tail)] as RecordType? ?: break
            for ((k, x) in ext.fields) fields.putIfAbsent(k, x)
            tail = ext.rowVar
        }
        return RecordType(fields, tail, t.identity, t.typeArgs)
    }

    fun variant(t: VariantType): VariantType {
        val r = t.rowVar ?: return t
        if (!isMeta(r) || rowBound[index(r)] == null) return t
        val ctors = LinkedHashMap(t.constructors)
        var tail: RowVar? = r
        var identity = t.identity
        var args = t.typeArgs
        while (tail != null && isMeta(tail)) {
            val ext = rowBound[index(tail)] as VariantType? ?: break
            for ((k, x) in ext.constructors) ctors.putIfAbsent(k, x)
            if (identity == TypeIdentity.Anonymous) { identity = ext.identity; args = ext.typeArgs }
            tail = ext.rowVar
        }
        return VariantType(ctors, tail, args, identity, t.ascriptionWall)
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

    /** Two effect row tails made one: what either stands for, both do. */
    fun joinTails(a: RowVar, b: RowVar) {
        if (a == b) return
        when {
            isMeta(a) -> bindRow(a, EffectRow(emptySet(), rowVar = b))
            isMeta(b) -> bindRow(b, EffectRow(emptySet(), rowVar = a))
            else -> throw Unsupported("two written effect row variables in one function")
        }
    }

    private fun bindRow(r: RowVar, ext: MezzeType) {
        val k = index(r)
        // A row is never bound to a row that ends in itself.
        var tail = when (ext) { is RecordType -> ext.rowVar; is VariantType -> ext.rowVar; is EffectRow -> ext.rowVar; else -> null }
        while (tail != null && isMeta(tail)) {
            if (tail == r) throw Unsupported("a row that contains itself")
            tail = when (val b = rowBound[index(tail)]) { is RecordType -> b.rowVar; is VariantType -> b.rowVar; is EffectRow -> b.rowVar; else -> null }
        }
        adjust(ext, null, rowLevels[k])
        rowBound[k] = ext
    }


    // ---- unification -----------------------------------------------------------

    fun unify(a0: MezzeType, b0: MezzeType) {
        val a = prune(a0)
        val b = prune(b0)
        if (a === b) return
        if (a is VarType && a.variable.id < 0) {
            if (b is VarType && b.variable.id == a.variable.id) return
            bind(a, b); return
        }
        if (b is VarType && b.variable.id < 0) { bind(b, a); return }
        when (a) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> mismatch(a, b)
            is VarType -> if (b !is VarType || b.variable.id != a.variable.id) mismatch(a, b)
            is FunctionType -> {
                if (b !is FunctionType) mismatch(a, b)
                unify(a.paramType, b.paramType)
                unify(a.returnType, b.returnType)
                unifyEffects(a.effects, b.effects)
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
                is TypeApplication -> unify(a, expand(b) ?: mismatch(a, b))
                else -> mismatch(a, b)
            }
            is TypeApplication -> when (b) {
                is TypeApplication -> {
                    if (a.constructor == b.constructor && sameIdentity(a.identity, b.identity) && a.args.size == b.args.size) {
                        for (i in a.args.indices) unify(a.args[i], b.args[i])
                    } else {
                        val x = expand(a); val y = expand(b)
                        if (x == null && y == null) mismatch(a, b)
                        unify(x ?: a, y ?: b)
                    }
                }
                else -> unify(expand(a) ?: mismatch(a, b), b)
            }
            is EffectRow -> { if (b !is EffectRow) mismatch(a, b); unifyEffects(a, b) }
        }
    }

    /** Whether [a0] and [b0] have the same shape wherever both have one: a variable on either side fits anything. Binds nothing. */
    fun compatible(a0: MezzeType, b0: MezzeType, depth: Int = 0): Boolean {
        val a = prune(a0)
        val b = prune(b0)
        if (a === b || a is VarType || b is VarType || depth > 16) return a === b || isUnbound(a) || isUnbound(b) || depth > 16 ||
            (a is VarType && b is VarType && a.variable.id == b.variable.id)
        return when (a) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> false
            is VarType -> false
            is TypeApplication -> b is TypeApplication && a.constructor == b.constructor && sameIdentity(a.identity, b.identity) &&
                a.args.size == b.args.size && a.args.indices.all { compatible(a.args[it], b.args[it], depth + 1) }
            is RecordType -> b is RecordType && record(a).let { x -> record(b).let { y ->
                x.fields.keys == y.fields.keys && x.fields.all { (k, v) -> compatible(v, y.fields.getValue(k), depth + 1) } } }
            is VariantType -> b is VariantType && a.identity == b.identity
            is NewtypeType -> b is NewtypeType && a.name == b.name && sameIdentity(a.identity, b.identity)
            is FunctionType -> b is FunctionType && compatible(a.paramType, b.paramType, depth + 1) && compatible(a.returnType, b.returnType, depth + 1)
            is EffectRow -> false
        }
    }

    private fun mismatch(a: MezzeType, b: MezzeType): Nothing = throw TypeError("mismatch", "Type mismatch: ${TypeText.of(a)} vs ${TypeText.of(b)}")

    private fun sameIdentity(a: TypeIdentity, b: TypeIdentity): Boolean =
        a == b || a == TypeIdentity.Anonymous || b == TypeIdentity.Anonymous || sameDeclaration(a, b)

    /** One declaration under two names: an import may rename it. */
    private fun sameDeclaration(a: TypeIdentity, b: TypeIdentity): Boolean =
        a is TypeIdentity.Declared && b is TypeIdentity.Declared && a.hash == b.hash

    /** A declared type's name as what it declares, its arguments in place of its parameters; null when it declares no structure. */
    fun expand(app: TypeApplication): MezzeType? = when (val r = expandTypeApplication(app, registry)) {
        is TypeExpansionResult.Record -> r.recordType
        is TypeExpansionResult.Variant -> r.variantType
        is TypeExpansionResult.Newtype -> throw Unsupported("a newtype met by its name")
        TypeExpansionResult.NotFound -> expandTypeApplicationToVariant(app, registry)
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
            if (y != null) unify(x, y) else (onlyA ?: LinkedHashMap<String, MezzeType>().also { onlyA = it })[k] = x
        }
        if (b.fields.size != a.fields.size - (onlyA?.size ?: 0)) {
            for ((k, y) in b.fields) if (k !in a.fields) (onlyB ?: LinkedHashMap<String, MezzeType>().also { onlyB = it })[k] = y
        }
        val ta = a.rowVar
        val tb = b.rowVar
        val metaA = ta != null && isMeta(ta)
        val metaB = tb != null && isMeta(tb)
        fun differ(): Nothing = throw TypeError("record-fields", "Record fields differ: ${TypeText.of(a)} vs ${TypeText.of(b)}")
        when {
            metaA && metaB -> {
                if (ta == tb) { if (onlyA != null || onlyB != null) differ(); return }
                if (onlyA == null && onlyB == null) { bindRow(ta!!, RecordType(emptyMap(), tb)); return }
                if ((onlyB != null && rowWritten[index(ta!!)]) || (onlyA != null && rowWritten[index(tb!!)])) {
                    throw Unsupported("a field asked of an open record whose annotation does not list it")
                }
                val tail = freshRowAt(minOf(rowLevels[index(ta!!)], rowLevels[index(tb!!)]), RECORD)
                bindRow(ta, RecordType(onlyB ?: emptyMap(), tail))
                bindRow(tb, RecordType(onlyA ?: emptyMap(), tail))
            }
            metaA -> { if (onlyA != null) differ(); bindRow(ta!!, RecordType(onlyB ?: emptyMap(), tb)) }
            metaB -> { if (onlyB != null) differ(); bindRow(tb!!, RecordType(onlyA ?: emptyMap(), ta)) }
            else -> if (onlyA != null || onlyB != null || ta != tb) {
                // A record with no row where the other's annotation leaves its row open: the current core lets one stand for
                // the other where it is the value, or the pattern, which this core cannot tell from here.
                if ((ta == null) != (tb == null)) throw Unsupported("a closed record met by a record whose annotation leaves it open")
                differ()
            }
        }
    }

    private fun freshRowAt(lvl: Int, kind: Byte): RowVar = freshRow(kind).also { rowLevels[index(it)] = lvl }

    private fun unifyVariants(a0: VariantType, b0: VariantType) {
        val a = variant(a0)
        val b = variant(b0)
        if (a.identity != TypeIdentity.Anonymous && b.identity != TypeIdentity.Anonymous) {
            if (a.identity != b.identity && !sameDeclaration(a.identity, b.identity)) mismatch(a, b)
            if (a.typeArgs.size == b.typeArgs.size) for (i in a.typeArgs.indices) unify(a.typeArgs[i], b.typeArgs[i])
            // One declaration: its constructors are the same, whichever written row each side carries.
            for ((k, x) in a.constructors) { val y = b.constructors[k]; if (x != null && y != null) unify(x, y) }
            return
        }
        var onlyA: LinkedHashMap<String, MezzeType?>? = null
        var onlyB: LinkedHashMap<String, MezzeType?>? = null
        for ((k, x) in a.constructors) {
            if (k in b.constructors) {
                val y = b.constructors[k]
                if (x != null && y != null) unify(x, y) else if (x != y) throw TypeError("payload", "Constructor '$k' payload mismatch")
            } else (onlyA ?: LinkedHashMap<String, MezzeType?>().also { onlyA = it })[k] = x
        }
        for ((k, y) in b.constructors) if (k !in a.constructors) (onlyB ?: LinkedHashMap<String, MezzeType?>().also { onlyB = it })[k] = y
        val ta = a.rowVar
        val tb = b.rowVar
        val metaA = ta != null && isMeta(ta)
        val metaB = tb != null && isMeta(tb)
        // Two written groups of constructors: the current core lets the narrower one stand where the wider is asked for, which this core does not do.
        fun differ(): Nothing = throw Unsupported("a group of constructors met by another group")
        // An open anonymous variant met by a declared one becomes the declared one.
        fun ext(only: Map<String, MezzeType?>?, tail: RowVar?, from: VariantType) =
            VariantType(only ?: emptyMap(), tail, from.typeArgs, from.identity)
        when {
            metaA && metaB -> {
                if (ta == tb) { if (onlyA != null || onlyB != null) differ(); return }
                if (onlyA == null && onlyB == null) { bindRow(ta!!, ext(null, tb, b)); return }
                val tail = freshRowAt(minOf(rowLevels[index(ta!!)], rowLevels[index(tb!!)]), VARIANT)
                bindRow(ta, ext(onlyB, tail, b))
                bindRow(tb, ext(onlyA, tail, a))
            }
            metaA -> { if (onlyA != null) differ(); bindRow(ta!!, ext(onlyB, tb, b)) }
            metaB -> { if (onlyB != null) differ(); bindRow(tb!!, ext(onlyA, ta, a)) }
            else -> if (onlyA != null || onlyB != null || ta != tb) differ()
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
        fun differ(): Nothing = throw TypeError("effects", "Effect rows differ: ${a?.let(TypeText::of) ?: "<>"} vs ${b?.let(TypeText::of) ?: "<>"}")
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
                if ((ta == null && tb != null && onlyB.isEmpty()) || (tb == null && ta != null && onlyA.isEmpty())) throw Unsupported("a closed row met by a row whose annotation leaves it open")
                differ()
            }
        }
    }

    /** One effect in two rows: its associated types are the same types. */
    fun unifyInstances(x: EffectInstance, y: EffectInstance) {
        for ((k, v) in x.associatedTypes) y.associatedTypes[k]?.let { unify(v, it) }
    }

    // ---- generalisation --------------------------------------------------------

    /** Every unbound meta variable in [t0] deeper than the current level becomes generic. */
    fun generalize(t0: MezzeType) {
        val t = prune(t0)
        when (t) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> Unit
            is VarType -> if (t.variable.id < 0) { val k = -t.variable.id - 1; if (levels[k] > level) levels[k] = GENERIC }
            is RecordType -> { t.fields.values.forEach(::generalize); generalizeRow(t.rowVar) }
            is VariantType -> {
                t.constructors.values.forEach { if (it != null) generalize(it) }
                t.typeArgs.forEach(::generalize); generalizeRow(t.rowVar)
            }
            is NewtypeType -> generalize(t.wrappedType)
            is TypeApplication -> t.args.forEach(::generalize)
            is FunctionType -> { generalize(t.paramType); generalize(t.returnType); t.effects?.let(::generalize) }
            is EffectRow -> {
                t.effectInstances.forEach { i -> i.associatedTypes.values.forEach(::generalize) }
                generalizeRow(t.rowVar)
            }
        }
    }

    private fun generalizeRow(r: RowVar?) {
        if (r == null || !isMeta(r)) return
        val k = index(r)
        val b = rowBound[k]
        if (b != null) generalize(b) else if (rowLevels[k] > level) rowLevels[k] = GENERIC
    }

    fun isGeneric(t: MezzeType): Boolean = t is VarType && t.variable.id < 0 && levels[-t.variable.id - 1] == GENERIC

    /** Whether [t0] mentions a variable that [generalize] made generic. */
    fun mentionsGeneric(t0: MezzeType): Boolean {
        val t = prune(t0)
        if (t is VarType) return isGeneric(t)
        if (t.isGround) return false
        return resolveShallow(t).anyChild { mentionsGeneric(it) }
    }

    /** Whether [t0] mentions a variable [generalize] would make generic, or has. */
    fun mentionsDeeper(t0: MezzeType): Boolean {
        val t = prune(t0)
        if (t is VarType) return t.variable.id < 0 && levels[-t.variable.id - 1] > level
        if (t.isGround) return false
        return resolveShallow(t).anyChild { mentionsDeeper(it) }
    }

    /** Whether [t0] mentions a variable the program wrote. */
    fun mentionsWritten(t0: MezzeType): Boolean {
        val t = prune(t0)
        if (t is VarType) return t.variable.id >= 0
        if (t.isGround) return false
        return resolveShallow(t).anyChild { mentionsWritten(it) }
    }

    /** Whether [t0] mentions any unbound meta variable. */
    fun mentionsMeta(t0: MezzeType): Boolean {
        val t = prune(t0)
        if (t is VarType) return t.variable.id < 0
        if (t.isGround) return false
        return resolveShallow(t).anyChild { mentionsMeta(it) }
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
        val x = prune(t)
        return when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> x
            is VarType -> when {
                x.variable.id < 0 -> if (levels[-x.variable.id - 1] == GENERIC) map.getOrPut(x.variable.id) { fresh() } as MezzeType else x
                all -> map.getOrPut(x.variable.id) { fresh() } as MezzeType
                else -> x
            }
            is RecordType -> {
                if (x.isGround) return x
                val r = record(x)
                RecordType(r.fields.mapValues { (_, v) -> instantiate(v, all, map) }, instRow(r.rowVar, all, map, RECORD), r.identity, r.typeArgs.map { instantiate(it, all, map) })
            }
            is VariantType -> {
                if (x.isGround) return x
                val r = variant(x)
                VariantType(r.constructors.mapValues { (_, v) -> v?.let { instantiate(it, all, map) } }, instRow(r.rowVar, all, map, VARIANT),
                    r.typeArgs.map { instantiate(it, all, map) }, r.identity, r.ascriptionWall)
            }
            is NewtypeType -> if (x.isGround) x else x.copy(wrappedType = instantiate(x.wrappedType, all, map))
            is TypeApplication -> if (x.isGround) x else TypeApplication(x.constructor, x.args.map { instantiate(it, all, map) }, x.identity)
            is FunctionType -> {
                if (x.isGround && x.abilityConstraints.isEmpty()) return x
                FunctionType(instantiate(x.paramType, all, map), instantiate(x.returnType, all, map),
                    x.effects?.let { instantiate(it, all, map) as EffectRow },
                    x.abilityConstraints.map { c ->
                        c.copy(typeArgs = c.typeArgs.map { instantiate(it, all, map) },
                            associatedTypeBindings = c.associatedTypeBindings.mapValues { (_, v) -> instantiate(v, all, map) })
                    })
            }
            is EffectRow -> {
                val r = effects(x)
                if (r.rowVar == null && r.effectInstances.isEmpty()) return r
                r.copy(rowVar = instRow(r.rowVar, all, map, EFFECT),
                    effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> instantiate(v, all, map) }) })
            }
        }
    }

    private fun instRow(r: RowVar?, all: Boolean, map: HashMap<Any, Any>, kind: Byte): RowVar? = when {
        r == null -> null
        isMeta(r) -> if (rowLevels[index(r)] == GENERIC) map.getOrPut(r) { freshRow(kind) } as RowVar else r
        // A row the program wrote (`...`), for this use: it takes what a value has, not what a reader asks for.
        all -> map.getOrPut(r) { freshRow(kind).also { rowWritten[index(it)] = true; if (kind == EFFECT) rowOrigin[index(it)] = r } } as RowVar
        else -> r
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
        return when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType, is VarType -> x
            is RecordType -> if (x.isGround) x else record(x).let { r -> RecordType(r.fields.mapValues { (_, v) -> resolve(v) }, r.rowVar, r.identity, r.typeArgs.map(::resolve)) }
            is VariantType -> if (x.isGround) x else variant(x).let { r ->
                VariantType(r.constructors.mapValues { (_, v) -> v?.let(::resolve) }, r.rowVar, r.typeArgs.map(::resolve), r.identity, r.ascriptionWall) }
            is NewtypeType -> if (x.isGround) x else x.copy(wrappedType = resolve(x.wrappedType))
            is TypeApplication -> if (x.isGround) x else TypeApplication(x.constructor, x.args.map(::resolve), x.identity)
            is FunctionType -> if (x.isGround) x else FunctionType(resolve(x.paramType), resolve(x.returnType), x.effects?.let { resolve(it) as EffectRow }, x.abilityConstraints)
            is EffectRow -> effects(x).let { r ->
                if (r.effectInstances.isEmpty()) r
                else r.copy(effectInstances = r.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> resolve(v) }) })
            }
        }
    }

    /** [t] as it stands when inference is done: every bound variable replaced, every unbound one named, inferred rows closed. */
    fun zonk(t: MezzeType): MezzeType {
        val x = prune(t)
        return when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> x
            is VarType -> if (x.variable.id < 0) nameOf(x) else { written += x.variable.name; x }
            is RecordType -> {
                if (x.isGround) return x
                val r = record(x)
                var same = r === x
                val fields = LinkedHashMap<String, MezzeType>(r.fields.size * 2)
                for ((k, v) in r.fields) { val z = zonk(v); if (z !== v) same = false; fields[k] = z }
                val tail = zonkRow(r.rowVar)
                if (same && tail == r.rowVar) x else RecordType(fields, tail, r.identity, r.typeArgs.map(::zonk))
            }
            is VariantType -> {
                if (x.isGround) return x
                val r = variant(x)
                VariantType(r.constructors.mapValues { (_, v) -> v?.let(::zonk) }, zonkRow(r.rowVar), r.typeArgs.map(::zonk), r.identity, r.ascriptionWall)
            }
            is NewtypeType -> if (x.isGround) x else x.copy(wrappedType = zonk(x.wrappedType))
            is TypeApplication -> if (x.isGround) x else TypeApplication(x.constructor, x.args.map(::zonk), x.identity)
            is FunctionType -> {
                if (x.isGround) return x
                FunctionType(zonk(x.paramType), zonk(x.returnType), x.effects?.let { zonkEffects(it) },
                    x.abilityConstraints.map { c ->
                        c.copy(typeArgs = c.typeArgs.map(::zonk), associatedTypeBindings = c.associatedTypeBindings.mapValues { (_, v) -> zonk(v) })
                    })
            }
            is EffectRow -> zonkEffects(x) ?: EffectRow(emptySet())
        }
    }

    /** A function's row read out: null when it is closed and empty and nothing marks it. */
    fun zonkEffects(e: EffectRow): EffectRow? {
        val r0 = effects(e)
        val r = if (r0.effectInstances.isEmpty()) r0
            else r0.copy(effectInstances = r0.effectInstances.mapTo(LinkedHashSet()) { i -> i.copy(associatedTypes = i.associatedTypes.mapValues { (_, v) -> zonk(v) }) })
        val tail = r.rowVar
        // A use's copy of a declaration's written row that nothing bound is written as that row: the current core does not copy it.
        if (tail != null && isMeta(tail)) return r.copy(rowVar = namedRows.getOrPut(tail) { rowOrigin[index(tail)] ?: RowVar.userOpen() })
        if (r === e) return e
        val nothing = r.effects.isEmpty() && r.effectInstances.isEmpty() && tail == null
        // A declared callback's row that a pure callback met is still written open, as the current core leaves it.
        val written = e.rowVar
        if (nothing && written != null && isMeta(written)) {
            if (e.declaredOnCallback) return e.copy(rowVar = namedRows.getOrPut(written) { rowOrigin[index(written)] ?: RowVar.userOpen() })
            // A use's copy of a written row that only pure functions met: the current core never binds it, and writes the row it copied.
            if (!r.performed) rowOrigin[index(written)]?.let { origin -> return e.copy(rowVar = namedRows.getOrPut(written) { origin }) }
        }
        if (nothing && !r.performed && !e.declaredOnCallback) return null
        return r
    }

    /** The row variable a still-unbound effect row is written as. */
    private val namedRows = HashMap<RowVar, RowVar>()

    private fun zonkRow(r: RowVar?): RowVar? = if (r != null && isMeta(r)) null else r

    companion object {
        const val GENERIC = Int.MAX_VALUE
        const val RECORD: Byte = 0
        const val VARIANT: Byte = 1
        const val EFFECT: Byte = 2
    }
}
