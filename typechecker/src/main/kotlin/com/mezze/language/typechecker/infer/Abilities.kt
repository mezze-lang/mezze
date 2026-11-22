package com.mezze.language.typechecker.infer

import com.mezze.front.Front
import com.mezze.front.Identities
import com.mezze.front.TypeTable
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.infer.Terms.Companion.NONE
import com.mezze.language.typechecker.util.TypeAnnotationConverter

/**
 * Abilities as this core resolves them.
 *
 * Using an ability — an operator, an operation called as a method, a binding
 * whose scheme carries a constraint — makes an [Obligation]: the ability, a term
 * per parameter (class parameters, then the receiver), a term per associated
 * type. An obligation is resolved by the one impl whose argument patterns its
 * terms match; that impl's associated types are unified in and its own `where`
 * constraints become obligations. An obligation whose terms cannot yet decide
 * between impls waits on the variable in the way ([Terms.watch]) and is tried
 * again when that variable is bound. What is still waiting when its binding is
 * generalised, over the binding's own variables, becomes part of its scheme.
 *
 * Everything here is read from declarations: no ability, type or impl is known
 * by name.
 */
class Abilities(
    private val t: Terms,
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    private val config: TypeAnnotationConverter.ConversionConfig,
) {
    private val old = Front.old
    private val types = Front.types

    /**
     * An ability: its parameters (class parameters, then the receiver — the
     * order a constraint lists its arguments in), its associated types, and each
     * operation's type, settled with parameter `i` as generic `i` and associated
     * type `j` as generic `params.size + j`.
     */
    class Ability(
        val name: String,
        val identity: Int,
        val params: List<String>,
        val assoc: List<String>,
        val ops: Map<String, Int>,
    )

    /** An impl: a pattern per ability parameter and a type per associated type ([NONE] when unbound), over [vars] generics. */
    class Impl(val patterns: IntArray, val assoc: IntArray, val vars: Int, val where: List<Where>, val general: Boolean)

    /** One `where` constraint of an impl, over the impl's generics. */
    class Where(val ability: Ability, val args: IntArray, val assoc: IntArray)

    class Obligation(val ability: Ability, val args: IntArray, val assoc: IntArray) {
        var resolved = false
    }

    private val byName = HashMap<String, Ability?>()
    private val implsOf = HashMap<String, List<Impl>>()

    /** All obligations made in this module, by index; [Terms.watch] refers to them by index. */
    val obligations = ArrayList<Obligation>()

    fun ability(name: String): Ability? = byName.getOrPut(name) { build(name) }

    /** The ability an identity names, or null. */
    fun ability(identity: Int): Ability? {
        val ids = types.identities
        return ability(types.names.name(ids.name(identity)))?.takeIf { it.identity == identity || !ids.isDeclared(identity) }
    }

    private fun build(name: String): Ability? {
        val decl = registry.abilityDeclarations[name] ?: return null
        val params = decl.typeParams.let { ps ->
            val r = decl.receiverTypeParam
            if (r != null && r !in ps) ps + r else ps
        }
        val assoc = decl.associatedTypes
        val hash = decl.contentHash
        val identity = old.identityId(if (hash != null) TypeIdentity.Declared(hash, name) else TypeIdentity.Builtin(name))
        val ops = HashMap<String, Int>()
        for (op in decl.operations) {
            val cache = HashMap<String, TypeVar>()
            val vars = HashMap<Any, Int>()
            (params + assoc).forEachIndexed { i, p ->
                val tv = TypeVar.freshWithName(p)
                cache[p] = tv
                cache["'" + p.removePrefix("'")] = tv
                cache[p.removePrefix("'")] = tv
                vars[tv] = i
            }
            val fn = MezzeType.FunctionType(convert(op.paramType, cache), convert(op.returnType, cache))
            ops[op.name] = old.toTable(fn, vars)
        }
        return Ability(name, identity, params, assoc, ops)
    }

    private fun convert(a: ParsedTypeAnnotation, cache: MutableMap<String, TypeVar>): MezzeType =
        TypeAnnotationConverter.convertWith(a, config, cache)

    /** Every impl of [a] in scope, each converted once. */
    fun impls(a: Ability): List<Impl> = implsOf.getOrPut(a.name) {
        val declHash = types.identities.hash(a.identity)
        context.getAbilityImpls(a.name)
            .filter { declHash == null || it.abilityDeclHash == null || it.abilityDeclHash == declHash }
            .mapNotNull { info -> implOf(a, info) }
    }

    private fun implOf(a: Ability, info: TypingContext.AbilityImplInfo): Impl? {
        val anns = info.targetTypeAnnotations ?: return null
        if (anns.size != a.params.size) return null
        val cache = HashMap<String, TypeVar>()
        val vars = HashMap<Any, Int>()
        val patterns = IntArray(anns.size) { old.toTable(convert(anns[it], cache), vars) }
        val assoc = IntArray(a.assoc.size) { j ->
            val name = a.assoc[j]
            val ann = info.associatedTypeBindings[name] ?: info.associatedTypeBindings[name.removePrefix("'")]
                ?: info.associatedTypeBindings["'" + name.removePrefix("'")]
            if (ann == null) NONE else old.toTable(convert(ann, cache), vars)
        }
        val where = info.operationConstraints.mapNotNull { c ->
            val wa = ability(c.abilityName) ?: return@mapNotNull null
            val args = c.typeArgs.map { old.toTable(convert(it, cache), vars) }.toIntArray()
            if (args.size != wa.params.size) return@mapNotNull null
            Where(wa, args, IntArray(wa.assoc.size) { NONE })
        }
        val general = patterns.all { types.kind(it) == TypeTable.Kind.GENERIC }
        return Impl(patterns, assoc, vars.size, where, general)
    }

    // ---- obligations -----------------------------------------------------------

    /** A new obligation, tried at once. */
    fun require(a: Ability, args: IntArray, assoc: IntArray): Obligation {
        val o = Obligation(a, args, assoc)
        obligations += o
        tryResolve(obligations.size - 1)
        return o
    }

    /** Every obligation whose variable was bound since the last call, tried again — until none is. */
    fun solve() {
        while (true) {
            val i = t.nextWoken()
            if (i == NONE) return
            if (!obligations[i].resolved) tryResolve(i)
        }
    }

    private class Match(var outcome: Int, var waitOn: Int)

    private fun tryResolve(index: Int) {
        val o = obligations[index]
        if (o.resolved) return
        var chosen: Impl? = null
        var chosenGen: IntArray? = null
        var matches = 0
        var waitOn = NONE
        var specific: Impl? = null
        var specificGen: IntArray? = null
        var specificCount = 0
        for (impl in impls(o.ability)) {
            val gen = IntArray(impl.vars) { NONE }
            val m = Match(MATCH, NONE)
            for (i in o.args.indices) {
                match(impl.patterns[i], o.args[i], gen, m)
                if (m.outcome == NO) break
            }
            when (m.outcome) {
                MATCH -> {
                    matches++; chosen = impl; chosenGen = gen
                    if (!impl.general) { specificCount++; specific = impl; specificGen = gen }
                }
                WAIT -> if (waitOn == NONE) waitOn = m.waitOn
            }
        }
        // Something could still decide: wait for it rather than choose early.
        if (waitOn != NONE) { t.watch(waitOn, index); return }
        // A blanket impl yields to a specific one that also matches.
        if (matches > 1 && specificCount == 1) { chosen = specific; chosenGen = specificGen; matches = 1 }
        if (matches != 1) return
        apply(o, chosen!!, chosenGen!!)
    }

    private fun apply(o: Obligation, impl: Impl, gen: IntArray) {
        o.resolved = true
        for (i in o.args.indices) t.unify(o.args[i], t.load(impl.patterns[i], gen))
        for (j in o.assoc.indices) if (impl.assoc[j] != NONE) t.unify(o.assoc[j], t.load(impl.assoc[j], gen))
        for (w in impl.where) {
            require(w.ability, IntArray(w.args.size) { t.load(w.args[it], gen) }, IntArray(w.ability.assoc.size) { t.fresh() })
        }
    }

    /** Whether settled [p] (over [gen]) matches term [x]; generics bind to what they meet. */
    private fun match(p: Int, x0: Int, gen: IntArray, m: Match) {
        if (m.outcome == NO) return
        val x = t.find(x0)
        val tt = types
        if (tt.kind(p) == TypeTable.Kind.GENERIC) {
            val g = tt.a(p)
            if (gen[g] == NONE) { gen[g] = x; return }
            same(gen[g], x, m)
            return
        }
        if (t.kindOf(x) == Terms.VAR) { waitOn(m, x); return }
        when (tt.kind(p)) {
            TypeTable.Kind.PRIM -> if (t.kindOf(x) != Terms.PRIM || t.a(x) != tt.a(p)) m.outcome = NO
            TypeTable.Kind.APP, TypeTable.Kind.NEWTYPE -> {
                // A named type: the same declaration however the term carries it.
                val pName = if (tt.kind(p) == TypeTable.Kind.APP) tt.b(p) else tt.pool(p, 0)
                if (!sameIdentity(tt.a(p), t.a(x), pName == nameOf(x))) {
                    m.outcome = NO; return
                }
                val pArgs = if (tt.kind(p) == TypeTable.Kind.APP) (0 until tt.poolSize(p)).map { tt.pool(p, it) }
                    else (1 until tt.poolSize(p)).map { tt.pool(p, it) }
                val xArgs = argsOf(x) ?: run { m.outcome = NO; return }
                if (pArgs.size != xArgs.size) { if (pArgs.isNotEmpty()) m.outcome = NO; return }
                for (i in pArgs.indices) match(pArgs[i], xArgs[i], gen, m)
            }
            TypeTable.Kind.FUN -> {
                if (t.kindOf(x) != Terms.FUN) { m.outcome = NO; return }
                match(tt.a(p), t.a(x), gen, m); match(tt.b(p), t.b(x), gen, m)
            }
            TypeTable.Kind.RECORD -> {
                if (t.kindOf(x) != Terms.RECORD) { m.outcome = NO; return }
                val s = t.scratch(); val from = s.size
                val tail = t.fields(x, s)
                val n = (s.size - from) / 2
                if (tail != NONE || n * 2 != tt.poolSize(p)) { s.size = from; if (tail != NONE) waitOn(m, tail) else m.outcome = NO; return }
                val pairs = IntArray(s.size - from) { s.data[from + it] }
                s.size = from
                for (i in 0 until n) {
                    if (pairs[i * 2] != tt.pool(p, i * 2)) { m.outcome = NO; return }
                    match(tt.pool(p, i * 2 + 1), pairs[i * 2 + 1], gen, m)
                }
            }
            TypeTable.Kind.VARIANT -> {
                if (!sameIdentity(tt.a(p), if (t.kindOf(x) == Terms.VARIANT || t.kindOf(x) == Terms.APP) t.a(x) else -2, false)) {
                    m.outcome = NO; return
                }
                val xArgs = argsOf(x) ?: run { m.outcome = NO; return }
                val n = tt.pool(p, 0)
                if (n != xArgs.size) return
                for (i in 0 until n) match(tt.pool(p, 1 + i), xArgs[i], gen, m)
            }
            else -> m.outcome = NO
        }
    }

    /** The arguments a named type's term is applied to, whatever form it is in. */
    private fun argsOf(x: Int): List<Int>? = when (t.kindOf(x)) {
        Terms.APP -> (0 until t.poolSize(x)).map { t.pool(x, it) }
        Terms.NEWTYPE -> (1 until t.poolSize(x)).map { t.pool(x, it) }
        Terms.VARIANT -> (0 until t.variantArgs(x)).map { t.variantArg(x, it) }
        Terms.RECORD -> emptyList()
        else -> null
    }

    /** The name a named type's term goes by: its constructor, its newtype name, or its identity's. */
    private fun nameOf(x: Int): Int = when (t.kindOf(x)) {
        Terms.APP -> t.b(x)
        Terms.NEWTYPE -> t.pool(x, 0)
        Terms.VARIANT, Terms.RECORD -> types.identities.let { if (it.isAnonymous(t.a(x))) NONE else it.name(t.a(x)) }
        else -> NONE
    }

    /**
     * Two identities of one declaration: equal hashes when both are declared;
     * otherwise — one side has no hash to key on — the name is the only identity
     * there is, as in the current core.
     */
    private fun sameIdentity(a: Int, b: Int, sameName: Boolean): Boolean {
        if (b < 0) return false
        if (a == b) return true
        val ids = types.identities
        if (ids.isDeclared(a) && ids.isDeclared(b)) return ids.hash(a) == ids.hash(b)
        if (ids.isAnonymous(a) || ids.isAnonymous(b)) return sameName
        return ids.name(a) == ids.name(b) || sameName
    }

    /** Whether two terms are already the same type: decided, refuted, or waiting on a variable. */
    private fun same(a0: Int, b0: Int, m: Match) {
        val a = t.find(a0)
        val b = t.find(b0)
        if (a == b) return
        if (t.kindOf(a) == Terms.VAR) { waitOn(m, a); return }
        if (t.kindOf(b) == Terms.VAR) { waitOn(m, b); return }
        if (t.kindOf(a) != t.kindOf(b)) { m.outcome = NO; return }
        when (t.kindOf(a)) {
            Terms.PRIM -> if (t.a(a) != t.a(b)) m.outcome = NO
            Terms.FUN -> { same(t.a(a), t.a(b), m); same(t.b(a), t.b(b), m) }
            Terms.APP, Terms.NEWTYPE, Terms.VARIANT -> {
                if (!sameIdentity(t.a(a), t.a(b), nameOf(a) == nameOf(b) && nameOf(a) != NONE)) { m.outcome = NO; return }
                val xa = argsOf(a)!!; val xb = argsOf(b)!!
                if (xa.size != xb.size) { m.outcome = NO; return }
                for (i in xa.indices) same(xa[i], xb[i], m)
            }
            else -> {} // Records: equal shape is the impl's to check through its pattern.
        }
    }

    private fun waitOn(m: Match, v: Int) {
        if (m.outcome == MATCH) { m.outcome = WAIT; m.waitOn = v }
    }

    companion object {
        private const val MATCH = 0
        private const val NO = 1
        private const val WAIT = 2
    }
}
