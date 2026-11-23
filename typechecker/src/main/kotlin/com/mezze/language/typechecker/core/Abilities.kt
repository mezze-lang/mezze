package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.ast.holdsTypeVar
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.solving.substituteTypeVars
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typedast.Hash

/**
 * An ability as inference uses it: its parameters (class parameters, then the
 * receiver — the order a constraint lists its arguments in), its associated
 * types, and each operation's type over those variables.
 */
class AbilityDef(
    val decl: ParsedAbilityDecl,
    val hash: Hash?,
    val params: List<TypeVar>,
    val assoc: List<Pair<String, TypeVar>>,
    val ops: Map<String, FunctionType>,
) {
    val name: String get() = decl.name
}

/** An impl: a pattern per ability parameter, its associated types, and what it requires, over its own variables. */
class ImplDef(
    val info: TypingContext.AbilityImplInfo,
    val patterns: List<MezzeType>,
    val assoc: Map<String, MezzeType>,
    val where: List<Pair<AbilityDef, List<MezzeType>>>,
    val general: Boolean,
)

/**
 * A use of an ability: resolved by the one impl its arguments match, which then
 * decides its associated types. While its arguments cannot yet decide between
 * impls it waits on the variable in the way.
 */
class Obligation(val ability: AbilityDef, val args: List<MezzeType>, val assoc: Map<String, MezzeType>) {
    var resolved = false

    /** No impl fits what is known of the arguments, and one of them is not known yet. */
    var unmatched = false

    /** It has waited so at least once. */
    var waited = false
    var site: com.mezze.language.parsedast.Loc? = null
}

class Abilities(
    private val s: Store,
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    private val config: TypeAnnotationConverter.ConversionConfig,
    /** Which ability each imported impl is of, by the impl's hash. */
    private val implAbility: Map<Hash, Hash>,
) {
    private val byDecl = java.util.IdentityHashMap<ParsedAbilityDecl, AbilityDef>()
    private val implsOf = java.util.IdentityHashMap<AbilityDef, List<ImplDef>>()

    /** Every obligation not yet resolved or made part of a scheme. */
    val open = ArrayList<Obligation>()

    /** The constraints of the annotated declaration being checked: an obligation on its rigid variables is one of them. */
    var givens: List<FunctionAbilityConstraint> = emptyList()

    /** The ability a hash identifies; by name only where no hash was given. */
    fun named(name: String, hash: Hash? = null): AbilityDef? {
        val decl = registry.lookupAbility(name, hash) ?: return null
        if (hash != null && decl.contentHash != hash) return null
        return byDecl.getOrPut(decl) { build(decl) }
    }

    fun of(decl: ParsedAbilityDecl): AbilityDef = byDecl.getOrPut(decl) { build(decl) }

    private fun key(n: String) = n.removePrefix("'")

    private fun build(decl: ParsedAbilityDecl): AbilityDef {
        val names = decl.typeParams.let { ps -> val r = decl.receiverTypeParam; if (r != null && r !in ps) ps + r else ps }
        val cache = HashMap<String, TypeVar>()
        fun variable(n: String): TypeVar {
            val v = TypeVar.freshWithName("'" + key(n))
            cache[n] = v; cache["'" + key(n)] = v; cache[key(n)] = v
            return v
        }
        val params = names.map(::variable)
        val assoc = decl.associatedTypes.map { key(it) to variable(it) }
        val ops = HashMap<String, FunctionType>()
        for (op in decl.operations) {
            if (op.effects != null || op.abilityConstraints.isNotEmpty()) continue
            ops[op.name] = FunctionType(convert(op.paramType, cache), convert(op.returnType, cache))
        }
        return AbilityDef(decl, decl.contentHash, params, assoc, ops)
    }

    private fun convert(a: ParsedTypeAnnotation, cache: MutableMap<String, TypeVar>): MezzeType =
        TypeAnnotationConverter.convertWith(a, config, cache)

    fun impls(a: AbilityDef): List<ImplDef> = implsOf.getOrPut(a) {
        context.getAbilityImpls(a.name)
            .filter { info ->
                // By the ability's identity wherever the impl records one; an impl that records none is known by name only.
                val of = info.abilityDeclHash ?: implAbility[info.contentHash]
                a.hash == null || of == null || of == a.hash
            }
            .mapNotNull { implOf(a, it) }
    }

    private fun implOf(a: AbilityDef, info: TypingContext.AbilityImplInfo): ImplDef? {
        val anns = info.targetTypeAnnotations ?: return null
        if (anns.size != a.params.size) return null
        val cache = HashMap<String, TypeVar>()
        val patterns = anns.map { convert(it, cache) }
        val assoc = HashMap<String, MezzeType>()
        for ((k, ann) in info.associatedTypeBindings) assoc[key(k)] = bound(ann, cache)
        val where = info.operationConstraints.mapNotNull { c ->
            val wa = named(c.abilityName) ?: throw Unsupported("an impl that requires an ability not in scope")
            val args = c.typeArgs.map { convert(it, cache) }
            if (args.size != wa.params.size) throw Unsupported("an impl's requirement that does not fill its ability's parameters")
            wa to args
        }
        return ImplDef(info, patterns, assoc, where, patterns.all { it is VarType })
    }

    /**
     * What an impl binds an associated type to, over the impl's variables in [cache]:
     * a declared type stays the name it was written as, as the current core's solver reads it.
     */
    private fun bound(a: ParsedTypeAnnotation, cache: MutableMap<String, TypeVar>): MezzeType {
        val own = HashMap<String, TypeVar>()
        val t = TypeAnnotationConverter.convertWith(a, TypeAnnotationConverter.registryConfig(registry), own)
        if (own.isEmpty()) return t
        val map = HashMap<TypeVar, MezzeType>()
        for ((n, v) in own) {
            val shared = cache[n] ?: cache[key(n)] ?: cache["'" + key(n)] ?: TypeVar.freshWithName("'" + key(n)).also { cache[n] = it }
            map[v] = VarType(shared)
        }
        return substituteTypeVars(t, map)
    }

    /** [a]'s operation [op] with fresh variables for the ability's parameters and associated types, and the obligation that brings. */
    fun operation(a: AbilityDef, op: String): Pair<FunctionType, Obligation>? {
        val type = a.ops[op] ?: return null
        val map = HashMap<TypeVar, MezzeType>()
        val args = a.params.map { p -> s.fresh().also { map[p] = it } }
        val assoc = LinkedHashMap<String, MezzeType>()
        for ((n, v) in a.assoc) assoc[n] = s.fresh().also { map[v] = it }
        val fn = substituteTypeVars(type, map) as FunctionType
        return fn to require(a, args, assoc)
    }

    /** A new obligation, tried at once. */
    fun require(a: AbilityDef, args: List<MezzeType>, assoc: Map<String, MezzeType>): Obligation {
        val full = if (assoc.size == a.assoc.size) assoc else LinkedHashMap(assoc).also { m -> for ((n, _) in a.assoc) m.getOrPut(n) { s.fresh() } }
        val o = Obligation(a, args, full)
        o.site = site
        open += o
        attempt(o)
        return o
    }

    /** A scheme's constraint, its variables already those of the use: the obligation it brings. */
    fun require(c: FunctionAbilityConstraint): Obligation {
        val a = named(c.abilityName, c.abilityHash) ?: throw Unsupported("a constraint on an ability not in scope")
        if (c.typeArgs.size != a.params.size) throw Unsupported("a constraint whose arguments do not fill its ability's parameters")
        return require(a, c.typeArgs, c.associatedTypeBindings.mapKeys { key(it.key) })
    }

    /** An impl's operation is being typed: an ability asked of one of its variables must be one its signature writes. */
    var strict = false

    /** Where the expression being typed is: an obligation is recorded as arising there. */
    var site: com.mezze.language.parsedast.Loc? = null

    /** While [strict]: each use of a written requirement on one of the impl's variables — ability, variable, place. */
    val used = ArrayList<Triple<String, String, com.mezze.language.parsedast.Loc?>>()

    private inner class Retry(val o: Obligation) : Waiter {
        override fun retry() { if (!o.resolved) attempt(o) }
    }

    private var waitOn: VarType? = null

    private fun attempt(o: Obligation) {
        if (o.resolved) return
        o.unmatched = false
        for (g in givens) {
            val ga = named(g.abilityName, g.abilityHash) ?: continue
            if (ga !== o.ability || g.typeArgs.size != o.args.size) continue
            if (g.typeArgs.indices.all { s.prune(o.args[it]) == g.typeArgs[it] }) {
                // The current core writes what such a use decides about an associated type back onto the declaration.
                if (o.waited && g.associatedTypeBindings.size < o.ability.assoc.size) throw Unsupported("an ability use no written impl matches (${o.ability.name})")
                for ((k, v) in g.associatedTypeBindings) o.assoc[key(k)]?.let { s.unify(it, v) }
                if (strict) {
                    val only = o.args.singleOrNull()?.let { s.prune(it) } as? VarType
                        ?: throw Unsupported("an impl operation's requirement with several arguments")
                    used += Triple(o.ability.name, only.variable.name, o.site)
                }
                done(o); return
            }
        }
        if (strict && o.args.any { val p = s.prune(it); p is VarType && !s.isUnbound(p) }) {
            throw Unsupported("an impl operation that needs an ability its signature does not ask for")
        }
        var chosen: ImplDef? = null
        var chosenMap: HashMap<TypeVar, MezzeType>? = null
        var matches = 0
        var specific: ImplDef? = null
        var specificMap: HashMap<TypeVar, MezzeType>? = null
        var specifics = 0
        var wait: VarType? = null
        var waiting = 0
        var waitingImpl: ImplDef? = null
        var waitingMap: HashMap<TypeVar, MezzeType>? = null
        val heads = arrayOfNulls<MezzeType>(o.args.size)
        for (i in o.args.indices) heads[i] = s.prune(o.args[i])
        for (impl in impls(o.ability)) {
            // A primitive against a different primitive never matches: most impls of an operator are told apart here.
            var ok = true
            for (i in heads.indices) { val p = impl.patterns[i]; val h = heads[i]!!; if (p !== h && p.isGround && p !is TypeApplication && h.isPrimitive()) { ok = false; break } }
            if (!ok) continue
            val map = HashMap<TypeVar, MezzeType>()
            waitOn = null
            for (i in o.args.indices) if (!match(impl.patterns[i], o.args[i], map)) { ok = false; break }
            if (!ok) continue
            if (waitOn != null) { if (wait == null) wait = waitOn; waiting++; waitingImpl = impl; waitingMap = map; continue }
            matches++; chosen = impl; chosenMap = map
            if (!impl.general) { specifics++; specific = impl; specificMap = map }
        }
        // One impl alone fits what is known of the arguments, and something is known: the rest are that impl's.
        if (wait != null && waiting == 1 && matches == 0 && !strict && o.args.size > 1 &&
            o.args.any { !s.isUnbound(s.prune(it)) } && o.args.all { val p = s.prune(it); s.isUnbound(p) || !s.mentionsMeta(p) }
        ) { chosen = waitingImpl; chosenMap = waitingMap; matches = 1; wait = null }
        if (wait != null) { s.watch(wait, Retry(o)); return }
        if (matches > 1 && specifics == 1) { chosen = specific; chosenMap = specificMap; matches = 1 }
        if (matches == 0 && o.args.any { s.prune(it) is FunctionType }) throw Unsupported("an ability asked of a function")
        if (matches == 0 && o.args.size == 1 && derives(o.ability.name, s.resolve(o.args[0]), o.ability.hash, HashSet())) {
            done(o); return
        }
        // Nothing is known of the argument yet: what it turns out to be may have the ability by its structure.
        if (matches == 0) for (x in o.args) (s.prune(x) as? VarType)?.takeIf { s.isUnbound(it) }?.let { o.unmatched = true; o.waited = true; s.watch(it, Retry(o)); return }
        if (matches == 0) {
            // Rigid variables only a given could have answered, or types no impl is for.
            // No impl written for these types — one may be derived for them, which is not handled yet.
            if (System.getenv("MEZZE_CORE_VERBOSE") != null) System.err.println("CORE no impl of ${o.ability.name} for ${o.args.joinToString { TypeText.of(s.resolve(it)) }}")
            throw Unsupported("an ability use no written impl matches (${o.ability.name})")
        }
        if (matches != 1) throw Unsupported("an ability use several impls match")
        val impl = chosen!!
        val map = chosenMap!!
        done(o)
        fun inst(t: MezzeType): MezzeType = substituteTypeVars(t, map.also { m -> freeVars(t) { v -> m.getOrPut(v) { s.fresh() } } })
        for (i in o.args.indices) s.unify(o.args[i], inst(impl.patterns[i]))
        for ((k, v) in o.assoc) impl.assoc[k]?.let { s.unify(v, inst(it)) }
        for ((wa, args) in impl.where) require(wa, args.map(::inst), emptyMap())
    }

    /** Whether [type] has [ability] by its structure alone, with no impl written: the rule the current core derives by. */
    private fun derives(ability: String, type: MezzeType, hash: Hash?, seen: MutableSet<Any>): Boolean {
        val can = com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(ability, type, hash, registry, seen) { n, c, h, on ->
            derives(n, c, h, on) || named(n, h)?.let { a -> a.params.size == 1 && impls(a).any { match(it.patterns[0], c, HashMap()) } } == true
        }
        // The current core writes an impl of its own for such a shape, which this core does not.
        if (can && com.mezze.language.typechecker.WellKnownHashConstants.isEq(hash) && type is RecordType &&
            type.identity == TypeIdentity.Anonymous && type.rowVar == null && !type.holdsTypeVar() && declaredLeaf(type, HashSet())
        ) throw Unsupported("an Eq derived for a record shape that holds a newtype")
        return can
    }

    private fun declaredLeaf(type: MezzeType, seen: MutableSet<String>): Boolean {
        if (type is NewtypeType) return true
        if (type is TypeApplication) {
            if (registry.lookupType(type.constructor)?.definition is com.mezze.language.parsedast.ParsedNewtypeDef) return true
            if (!seen.add(type.constructor)) return false
            val expanded = com.mezze.language.typechecker.solving.expandTypeApplicationToRecord(type, registry)
                ?: com.mezze.language.typechecker.solving.expandTypeApplicationToVariant(type, registry)
            if (expanded != null) return declaredLeaf(expanded, seen)
        }
        return type.anyChild { declaredLeaf(it, seen) }
    }

    private fun done(o: Obligation) { o.resolved = true; open.remove(o) }

    private fun freeVars(t: MezzeType, f: (TypeVar) -> Unit) {
        if (t is VarType) f(t.variable) else t.anyChild { freeVars(it, f); false }
    }

    /** Whether impl pattern [p] matches [x0]; its variables bind in [map]. Sets [waitOn] when an unbound variable is in the way. */
    private fun match(p: MezzeType, x0: MezzeType, map: HashMap<TypeVar, MezzeType>): Boolean {
        val x = s.prune(x0)
        if (p is VarType) {
            val had = map[p.variable]
            if (had == null) { map[p.variable] = x; return true }
            return same(had, x)
        }
        if (s.isUnbound(x)) { if (waitOn == null) waitOn = x as VarType; return true }
        return when (p) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> p === x
            is VarType -> true
            is TypeApplication -> when (x) {
                is TypeApplication -> sameNominal(p.identity, p.constructor, x.identity, x.constructor) && matchAll(p.args, x.args, map)
                is RecordType -> sameNominal(p.identity, p.constructor, x.identity, x.identity.displayNameOrNull()) && matchAll(p.args, x.typeArgs, map)
                is VariantType -> sameNominal(p.identity, p.constructor, x.identity, x.identity.displayNameOrNull()) && matchAll(p.args, x.typeArgs, map)
                is NewtypeType -> sameNominal(p.identity, p.constructor, x.identity, x.name) && p.args.isEmpty()
                else -> false
            }
            is NewtypeType -> when (x) {
                is NewtypeType -> sameNominal(p.identity, p.name, x.identity, x.name)
                is TypeApplication -> sameNominal(p.identity, p.name, x.identity, x.constructor)
                else -> false
            }
            is RecordType -> when {
                p.identity != TypeIdentity.Anonymous -> when (x) {
                    is RecordType -> p.identity == x.identity
                    is TypeApplication -> sameNominal(p.identity, p.identity.displayNameOrNull(), x.identity, x.constructor)
                    else -> false
                }
                x is RecordType -> {
                    val r = s.record(x)
                    r.rowVar == null && r.fields.keys == p.fields.keys && p.fields.all { (k, v) -> match(v, r.fields.getValue(k), map) }
                }
                else -> false
            }
            is VariantType -> when (x) {
                is VariantType -> p.identity != TypeIdentity.Anonymous && p.identity == x.identity && matchAll(p.typeArgs, x.typeArgs, map)
                is TypeApplication -> sameNominal(p.identity, p.identity.displayNameOrNull(), x.identity, x.constructor) && matchAll(p.typeArgs, x.args, map)
                else -> false
            }
            is FunctionType -> x is FunctionType && match(p.paramType, x.paramType, map) && match(p.returnType, x.returnType, map)
            is EffectRow -> false
        }
    }

    private fun matchAll(ps: List<MezzeType>, xs: List<MezzeType>, map: HashMap<TypeVar, MezzeType>): Boolean {
        if (ps.size != xs.size) return ps.isEmpty() || xs.isEmpty()
        for (i in ps.indices) if (!match(ps[i], xs[i], map)) return false
        return true
    }

    /** One declaration: equal hashes when both carry one; else the name is all there is. */
    private fun sameNominal(a: TypeIdentity, an: String?, b: TypeIdentity, bn: String?): Boolean {
        if (a is TypeIdentity.Declared && b is TypeIdentity.Declared) return a.hash == b.hash
        return an != null && an == bn
    }

    /** Whether two types are already the same; an unbound variable between them sets [waitOn]. */
    private fun same(a0: MezzeType, b0: MezzeType): Boolean {
        val a = s.prune(a0)
        val b = s.prune(b0)
        if (a === b) return true
        if (s.isUnbound(a)) { if (b is VarType && b.variable.id == (a as VarType).variable.id) return true; if (waitOn == null) waitOn = a as VarType; return true }
        if (s.isUnbound(b)) { if (waitOn == null) waitOn = b as VarType; return true }
        return when (a) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> false
            is VarType -> b is VarType && a.variable.id == b.variable.id
            is TypeApplication -> b is TypeApplication && sameNominal(a.identity, a.constructor, b.identity, b.constructor) &&
                a.args.size == b.args.size && a.args.indices.all { same(a.args[it], b.args[it]) }
            is NewtypeType -> b is NewtypeType && sameNominal(a.identity, a.name, b.identity, b.name)
            is RecordType -> b is RecordType && s.record(a).let { x -> s.record(b).let { y ->
                x.fields.keys == y.fields.keys && x.fields.all { (k, v) -> same(v, y.fields.getValue(k)) } } }
            is VariantType -> b is VariantType && a.identity == b.identity && a.typeArgs.size == b.typeArgs.size &&
                a.typeArgs.indices.all { same(a.typeArgs[it], b.typeArgs[it]) }
            is FunctionType -> b is FunctionType && same(a.paramType, b.paramType) && same(a.returnType, b.returnType)
            is EffectRow -> false
        }
    }
}

private fun MezzeType.isPrimitive(): Boolean = when (this) {
    IntType, FloatType, StringType, FracType, CharType, BytesType -> true
    is VarType, is RecordType, is VariantType, is NewtypeType, is TypeApplication, is FunctionType, is EffectRow -> false
}
