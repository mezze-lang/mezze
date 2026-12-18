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
import com.mezze.language.typechecker.types.substituteTypeVars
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

    /** What the function it arose in declares of its own variables: a use that waits is answered later, when another function's are current. */
    var givens: List<FunctionAbilityConstraint> = emptyList()

    /** No impl fits what is known of the arguments, and one of them is not known yet. */
    var unmatched = false

    /** It has waited so at least once. */
    var waited = false

    /** The receiver-less operation it is the use of (`Ability.op { … }`): only the type it is used at chooses its impl. */
    var static: String? = null

    /** No impl fits what is known of the arguments, one of them a record whose fields are still being found. */
    var grew = false

    /** Asked of a variable the declaration being typed wrote in its own parameters: whoever uses the declaration answers it. */
    var asked = false

    /** It arose under a written signature: what that signature does not ask for, the body may not need of its caller. */
    var annotated = false

    /** Brought by the impl that answered another use: what that impl requires. */
    var required = false

    /** Arose in an operation of a performer typed in a ring with the functions that install it: their bodies may yet settle it. */
    var inRing = false

    /** Brought by a use of a value that keeps a constraint: the use's type chooses its impl, as at the operation the value is made by — not one impl alone fitting what is known. */
    var ofValue = false

    /** Its place among the uses of its module, in the order they arose. */
    var seq = 0
    var site: com.mezze.language.parsedast.Loc? = null

    /** The use whose impl asked for this one: what a fault in it is reported as. */
    var parent: Obligation? = null

    /** Waiting, the one impl that fits taking any type where an argument is not known: what chooses its argument may yet have an impl of its own. */
    var blanket = false

    /** Asked by a constraint a signature writes with every argument a type: checked where it is written. */
    var written = false
}

class Abilities(
    private val s: Store,
    private val context: TypingContext,
    private val registry: DeclarationRegistry,
    private val config: TypeAnnotationConverter.ConversionConfig,
    /** Which ability each imported impl is of, by the impl's hash. */
    private val implAbility: Map<Hash, Hash>,
    /** Abilities the module's imports are declared over that it does not itself name, by identity. */
    private val unnamed: Map<Hash, ParsedAbilityDecl> = emptyMap(),
) {
    private val byDecl = java.util.IdentityHashMap<ParsedAbilityDecl, AbilityDef>()
    /**
     * One ability, one [AbilityDef]: two trees of a module can hold two copies of one
     * declaration (the registry's and the one an operator's import resolves to), and a
     * `with Ord 'a` written on a function must be the Ord its body's `>` needs — the
     * same identity, so the same def. Keyed by identity; [byDecl] for a declaration
     * not yet stamped.
     */
    private val byIdentity = HashMap<Hash, AbilityDef>()

    private fun defOf(decl: ParsedAbilityDecl): AbilityDef =
        decl.contentHash?.let { h -> byIdentity.getOrPut(h) { build(decl) } }
            ?: byDecl.getOrPut(decl) { build(decl) }
    private val implsOf = java.util.IdentityHashMap<AbilityDef, List<ImplDef>>()

    /** Every obligation not yet resolved or made part of a scheme. */
    val open = ArrayList<Obligation>()

    /**
     * What has an ability with no impl written for it: by its structure, or — a format's `Encode` and `Decode`, and
     * the `Eq` of a record shape holding a newtype — by an impl generated for the use. One rule, the one the
     * generated impls are built by.
     */
    private var deriver: com.mezze.language.typechecker.derive.ImplDerivation? = null
    private fun deriving() = deriver ?: com.mezze.language.typechecker.derive.ImplDerivation(context, registry).also { deriver = it }

    /** Each impl a use in this module had generated for it, in the order the uses arose. */
    fun generated(): Collection<com.mezze.language.typechecker.derive.GeneratedCodecImpl> = deriver?.generated() ?: emptyList()

    private val faults by lazy {
        com.mezze.language.typechecker.printing.AbilityFaults(registry) { com.mezze.language.typechecker.printing.abilityImplsFor(context, registry, it, null) }
    }

    /** Whether the format [config] has an impl of [ability]: the generator asks, to choose between two ways of writing a sequence. */
    fun formatHas(ability: String, config: MezzeType): Boolean = faults.abilityImplExistsForType(ability, listOf(config))

    /** The constraints of the annotated declaration being checked: an obligation on its rigid variables is one of them. */
    var givens: List<FunctionAbilityConstraint> = emptyList()

    /** The declaration being typed has an annotation, which writes these variables: what its body asks of one of them, the annotation must ask. */
    var annotated: Set<TypeVar>? = null

    /** While a declaration with no annotation is typed: whether a variable is one its own parameters write. */
    var writtenHere: ((TypeVar) -> Boolean)? = null

    /** The ability a hash identifies; by name only where no hash was given. */
    fun named(name: String, hash: Hash? = null): AbilityDef? {
        val decl = registry.lookupAbility(name, hash)?.takeIf { hash == null || it.contentHash == hash } ?: hash?.let { unnamed[it] } ?: return null
        return defOf(decl)
    }

    /** Whether every operation of [a] takes a value of its [i]th parameter's type among its arguments. */
    fun takenByEveryOp(a: AbilityDef, i: Int): Boolean {
        val v = a.params.getOrNull(i) ?: return false
        fun mentions(t: MezzeType): Boolean = (t is VarType && t.variable == v) || t.anyChild { mentions(it) }
        return a.ops.values.all { mentions(it.paramType) }
    }

    /** Whether some operation of [a] gives back a value of its [i]th parameter's type and takes none: the type a use produces. */
    fun producedBySomeOp(a: AbilityDef, i: Int): Boolean {
        val v = a.params.getOrNull(i) ?: return false
        fun mentions(t: MezzeType): Boolean = (t is VarType && t.variable == v) || t.anyChild { mentions(it) }
        return a.ops.values.any { mentions(it.returnType) && !mentions(it.paramType) }
    }

    fun of(decl: ParsedAbilityDecl): AbilityDef = defOf(decl)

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
            ops[op.name] = if (op.effects == null && op.abilityConstraints.isEmpty()) FunctionType(convert(op.paramType, cache), convert(op.returnType, cache))
                // A row naming an effect this module does not import cannot be written here: the operation is read as its own module converted it.
                else try { convert(com.mezze.language.parsedast.ParsedFunctionType(op.paramType, op.returnType, op.effects, op.abilityConstraints, op.loc), cache) as FunctionType }
                    catch (e: com.mezze.language.typechecker.TypeCheckError) {
                        // Its row names an effect this module does not import: the operation as its own module converted it, over this ability's variables.
                        val theirs = ((decl.contentHash?.let(context::getAbilityOperationTypeByHash) ?: context.getAbilityOperationType(decl.name)) as? RecordType)
                            ?.fields?.get(op.name) as? FunctionType ?: continue
                        val vars = HashSet<TypeVar>()
                        com.mezze.language.ast.collectTypeVariables(theirs, vars)
                        val mine = HashMap<TypeVar, MezzeType>()
                        for (v in vars) cache[v.name]?.let { mine[v] = VarType(it) }
                        (if (mine.isEmpty()) theirs else substituteTypeVars(theirs, mine)) as FunctionType
                    }
        }
        return AbilityDef(decl, decl.contentHash, params, assoc, ops)
    }

    private fun convert(a: ParsedTypeAnnotation, cache: MutableMap<String, TypeVar>): MezzeType =
        TypeAnnotationConverter.convertWith(a, config, cache)

    fun impls(a: AbilityDef): List<ImplDef> = implsOf.getOrPut(a) {
        context.getAbilityImpls(a.name)
            // One impl reaching the module along two imports is one impl.
            .distinctBy { it.contentHash }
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
        // Each target as the module that wrote the impl resolved it: a name means nothing to another module, its identity does.
        val hashes = info.targetTypeHashes
        val patterns = anns.mapIndexed { i, ann -> tagged(convert(ann, cache), hashes.getOrNull(i - (anns.size - hashes.size))) }
        val assoc = HashMap<String, MezzeType>()
        for ((k, ann) in info.associatedTypeBindings) assoc[key(k)] = bound(ann, cache)
        val own = cache.values.toHashSet()
        val where = info.operationConstraints.mapNotNull { c ->
            val wa = named(c.abilityName) ?: throw com.mezze.language.typechecker.printing.Faults.abilityNotDefined(c.abilityName, site)
            val args = c.typeArgs.map { convert(it, cache) }
            // One over a variable an operation writes for itself is asked of each use of that operation, not of whoever picks the impl.
            val vars = HashSet<TypeVar>()
            for (x in args) com.mezze.language.ast.collectTypeVariables(x, vars)
            if (vars.any { it !in own }) return@mapNotNull null
            check(args.size == wa.params.size) { "a constraint fills its ability's parameters where it is written (V0705)" }
            wa to args
        }
        return ImplDef(info, patterns, assoc, where, patterns.all { it is VarType })
    }

    /** [p] known by the identity [h] its impl's module gave it. */
    private fun tagged(p: MezzeType, h: Hash?): MezzeType {
        if (h == null) return p
        return when (p) {
            is TypeApplication -> if ((p.identity as? TypeIdentity.Declared)?.hash == h) p else TypeApplication(p.constructor, p.args, TypeIdentity.Declared(h, p.constructor))
            is NewtypeType -> if ((p.identity as? TypeIdentity.Declared)?.hash == h) p else p.copy(identity = TypeIdentity.Declared(h, p.name))
            else -> p
        }
    }

    /**
     * What an impl binds an associated type to, over the impl's variables in [cache]:
     * a declared type stays the name it was written as.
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
        var fn = substituteTypeVars(type, map) as FunctionType
        // A row the operation writes open is this use's own — one row wherever the operation writes it, on its result and on its callbacks.
        if (fn.effects?.rowVar != null || fn.abilityConstraints.isNotEmpty()) fn = s.instantiate(fn, true) as FunctionType
        val ob = require(a, args, assoc)
        // What the operation itself asks of its types is asked of each use, as a function's constraint is.
        if (fn.abilityConstraints.isNotEmpty()) {
            for (c in fn.abilityConstraints) require(c)
            fn = fn.copy(abilityConstraints = emptyList())
        }
        return fn to ob
    }

    /** A new obligation, tried at once. */
    fun require(a: AbilityDef, args: List<MezzeType>, assoc: Map<String, MezzeType>, required: Boolean = false, written: Boolean = false, parent: Obligation? = null, ofValue: Boolean = false): Obligation {
        val full = if (assoc.size == a.assoc.size) assoc else LinkedHashMap(assoc).also { m -> for ((n, _) in a.assoc) m.getOrPut(n) { s.fresh() } }
        val o = Obligation(a, args, full)
        o.ofValue = ofValue
        o.required = required
        o.seq = uses++
        // What an impl requires arises where the use it answers did, whenever that impl is chosen.
        o.site = parent?.site ?: site
        o.givens = parent?.givens ?: givens
        o.annotated = parent?.annotated ?: (annotated != null)
        o.written = written
        o.parent = parent
        open += o
        attempt(o)
        return o
    }

    /** A scheme's constraint, its variables already those of the use: the obligation it brings. */
    fun require(c: FunctionAbilityConstraint, written: Boolean = false, ofValue: Boolean = false): Obligation {
        val a = named(c.abilityName, c.abilityHash) ?: run {
            // Another ability of that name is in scope: its impls are not impls of the one asked for.
            if (registry.lookupAbility(c.abilityName) != null) throw TypeError("no-impl",
                "This use's argument does not implement '${c.abilityName}': the `${c.abilityName}` it asks for is a different declaration than the `${c.abilityName}` in scope here. " +
                    "Two abilities that share a name are two abilities — an impl of one does not satisfy the other.",
            ).coded(com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED).at(site)
            throw com.mezze.language.typechecker.printing.Faults.abilityNotDefined(c.abilityName, site)
        }
        check(c.typeArgs.size == a.params.size) { "a constraint fills its ability's parameters where it is written (V0705)" }
        return require(a, c.typeArgs, c.associatedTypeBindings.mapKeys { key(it.key) }, written = written, ofValue = ofValue)
    }

    /** Set by a diagnosis. [decided]: an impl gives an associated type — the diagnosis makes it so, and remembers where the type came from. */
    var decided: ((Obligation, String, MezzeType, MezzeType) -> Unit)? = null

    /** [unmet]: no impl fits a use. True when the diagnosis has reported it, and the use is to be taken as met. */
    var unmet: ((Obligation) -> Boolean)? = null

    /** Set by a diagnosis: the misspelling behind a type nothing determines (a tag, a method, a lowercase type name), reported instead of T0215. */
    var realCause: ((MezzeType, String) -> com.mezze.language.typechecker.TypeCheckError?)? = null

    /** Set by the checker: the one misspelling written within a span, the real cause of a T0215 over it ([Blame.within]). */
    var realWithin: ((com.mezze.language.parsedast.Loc?) -> com.mezze.language.typechecker.TypeCheckError?)? = null

    /** An impl's operation is being typed: an ability asked of one of its variables is a requirement of the operation. */
    var strict = false

    /** While [strict]: the impl's own variables, named without their tick. */
    var implVars: Set<String> = emptySet()

    /** Each of [inherentNeeds] with when the use that brought it arose: they are written in that order. */
    val needOrder = java.util.IdentityHashMap<FunctionAbilityConstraint, Int>()
    private var uses = 0

    /** How many uses have arisen so far: the next one's [Obligation.seq]. */
    val useCount: Int get() = uses

    /** While an inherent operation is typed: what its body needs of the impl's variables, as its type will say, in the order it arose. */
    var inherentNeeds: ArrayList<FunctionAbilityConstraint>? = null

    /** While [strict]: the body needed an ability of one of the impl's variables that its signature does not write. */
    var unwritten = false

    /** Each impl an obligation was answered by, by its hash. */
    val answeredBy = HashSet<Hash>()

    /** Each use an impl answered outside an impl's own operations, with what the impl's variables were for it, by the impl's hash. */
    val answers = HashMap<Hash, ArrayList<Pair<Map<TypeVar, MezzeType>, Obligation>>>()

    /** [ability] asked of [arg] for the impl that answered [by]: what that impl's bodies need. */
    fun requireOf(ability: String, arg: MezzeType, by: Obligation) {
        val a = named(ability) ?: throw com.mezze.language.typechecker.printing.Faults.abilityNotDefined(ability, by.site)
        site = by.site
        require(a, listOf(arg), emptyMap(), required = true, parent = by)
    }

    /** Where the expression being typed is: an obligation is recorded as arising there. */
    var site: com.mezze.language.parsedast.Loc? = null

    /** While [strict]: each use of a written requirement on one of the impl's variables — ability, variable, place. */
    val used = ArrayList<Triple<String, String, com.mezze.language.parsedast.Loc?>>()

    private inner class Retry(val o: Obligation) : Waiter {
        override fun retry() { if (!o.resolved) attempt(o) }
    }

    private var waitOn: VarType? = null

    /** While [settle] runs: an impl taking any type may answer a use whose argument nothing chose. */
    private var settling = false

    /** Each use left waiting on an impl that takes any type, its argument chosen by nothing: that impl answers it. */
    fun settle(which: (Obligation) -> Boolean = { true }) {
        val waiting = open.filter { it.blanket && !it.resolved && which(it) }
        if (waiting.isEmpty()) return
        settling = true
        try { for (o in waiting) attempt(o) } finally { settling = false }
    }

    /**
     * A function typed to its end: each use of `Eq` or `Hash` at a group of constructors no type declares, still being built
     * and not reaching [ty], the function's type, is the constructors it has — nothing outside the function can add to it —
     * and is answered as at the end of the module: by the impl generated for it over its variables ([overItsVariables]).
     */
    fun localGroupsClosed(ty: MezzeType) {
        val rows = HashSet<String>().also { rowsIn(s.resolve(ty), it) }
        val local = open.filter { o ->
            !o.resolved && o.args.size == 1 && shaped(o.ability.hash) && s.mentionsDeeper(o.args[0]) &&
                s.resolve(o.args[0]).let { a -> a is VariantType && building(a) && !declaredLeaf(a, HashSet()) && HashSet<String>().also { rowsIn(a, it) }.none { it in rows } }
        }
        if (local.isNotEmpty()) close(local)
    }

    private fun rowsIn(t: MezzeType, out: MutableSet<String>) {
        if (t is VariantType) t.rowVar?.let { out += it.name }
        t.anyChild { rowsIn(it, out); false }
    }

    /** Each use left open over a record still being found, whose fields are all found now: answered by an impl for it, or the program's fault. */
    fun regrown() {
        val waiting = open.filter { it.grew && !it.resolved }
        // Each asked with what its own function's signature gives: another function's may be current by now.
        for (o in waiting) if (o.args.none { growing(it) }) {
            o.grew = false
            val current = givens
            givens = o.givens
            try { attempt(o) } finally { givens = current }
        }
    }

    /** While [close] runs. */
    private var closing = false

    /**
     * Once every declaration is typed: a use with something known of each argument that exactly one impl can still be for
     * is that impl's — the value's own structure chose it, and the impl says what the value left unsaid (`None`'s type).
     * A use with an argument nothing is known of is not chosen for: no value decides among its impls.
     */
    fun close(only: Collection<Obligation>? = null, unsettled: ((Int) -> Boolean)? = null) {
        val waiting = (only ?: open).filter { o -> !o.resolved && o.args.none { s.isUnbound(s.prune(it)) } }
        if (waiting.isEmpty()) return
        closing = true
        closable = unsettled
        try { for (o in waiting) attempt(o) } finally { closing = false; closable = null }
    }

    /** While [close] runs: whether nothing can settle the variable of this id any more — no caller, no later use, no importer. */
    private var closable: ((Int) -> Boolean)? = null

    /**
     * Whether [type] is compared by an impl generated for a shape somewhere in it — a record that holds a newtype, which has
     * an equality of its own — with part of it not known yet. Its equality by structure alone would pass that newtype's by.
     */
    private fun shapeUnsettled(hash: Hash?, type: MezzeType): Boolean =
        shaped(hash) && (type is RecordType || type is VariantType) && (s.mentionsMeta(type) || type.holdsTypeVar()) &&
            (declaredLeaf(type, HashSet()) || anonymousClosed(type))

    /**
     * A use of `Eq` or `Hash` at a shape no type declares and nothing in it declares an impl for, part of whose type is still
     * to be inferred (`{ k = a } == { k = b }` with `a` unknown): it asks the ability of each unknown part, as the shape's
     * equality is each part's own, and is answered by the impl generated for the shape over variables standing where those
     * parts are. The function then declares `Eq 'a` for its caller, who chooses the type and with it the equality — a
     * newtype's own included. By structure alone it passed a newtype's own by, whatever the caller chose.
     * A group of constructors still being built waits until nothing more can be said of it.
     */
    private fun overItsVariables(o: Obligation, shape0: MezzeType): Boolean {
        if (declaredLeaf(shape0, HashSet())) return false
        if (building(shape0)) { if (!closing) return false; s.closeInferred(o.args[0]) }
        val shape = s.resolve(o.args[0])
        if (!anonymousClosed(shape) || building(shape) || holdsFunction(shape)) return false
        val all = LinkedHashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(shape, it) }
        // Variables the program wrote are asked of the annotation, by the route above; here only the inferred ones.
        if (all.isEmpty() || all.any { it.id >= 0 }) return false
        val standIns = all.withIndex().associate { (i, v) -> v to (VarType(TypeVar("'s$i", 0, 0)) as MezzeType) }
        val skeleton = com.mezze.language.typechecker.types.substituteTypeVars(shape, standIns)
        if (!deriving().registerShapeOverVariables(o.ability.hash, skeleton)) return false
        done(o)
        for (v in all) require(o.ability, listOf(VarType(v)), emptyMap(), required = true, parent = o)
        return true
    }

    /** A record or a group of constructors no type declares, with nothing more to come or only what is being inferred: its impl is generated for it. */
    private fun anonymousClosed(type: MezzeType): Boolean =
        (type is RecordType && type.identity == TypeIdentity.Anonymous && type.rowVar == null) ||
            (type is VariantType && type.identity == TypeIdentity.Anonymous && (type.rowVar == null || s.rowIsInferred(type.rowVar)) && type.constructors.isNotEmpty() &&
                !com.mezze.language.typechecker.abilities.BuiltInAbilities.isBoolVariant(type))

    /** Whether [hash] is an ability generated for a whole shape that holds a newtype: `Eq`, and the `Hash` that agrees with it. */
    private fun shaped(hash: Hash?): Boolean =
        com.mezze.language.typechecker.WellKnownHashConstants.isEq(hash) || com.mezze.language.typechecker.WellKnownHashConstants.isHash(hash)

    private fun attempt(o: Obligation) {
        if (o.resolved) return
        o.unmatched = false
        // A written requirement of several arguments that fits what is known so far, with an argument still to come: it is waited for.
        var later: VarType? = null
        for (g in givens) {
            val ga = named(g.abilityName, g.abilityHash) ?: continue
            if (ga !== o.ability || g.typeArgs.size != o.args.size) continue
            if (o.args.size > 1) {
                var fits = 0
                var unknown: VarType? = null
                for (i in o.args.indices) {
                    val p = s.prune(o.args[i])
                    if (written(p, g.typeArgs[i])) fits++ else if (s.isUnbound(p)) { if (unknown == null) unknown = p as VarType } else { fits = -1; break }
                }
                if (fits > 0 && unknown != null && later == null) later = unknown
            }
            // A record a callee's row met is the signature's record once read through (`{ name: Str, ...'r }`).
            if (g.typeArgs.indices.all { val p = s.prune(o.args[it]); written(p, g.typeArgs[it]) || (p is RecordType && s.resolve(p) == g.typeArgs[it]) }) {
                // A written constraint that leaves an associated type unnamed has it decided by its body's uses as they are met;
                // one found to fit only after waiting came too late to decide it.
                if (o.waited && !strict && g.associatedTypeBindings.size < o.ability.assoc.size) throw com.mezze.language.typechecker.TypeCheckError(
                    "The constraint `with ${o.ability.name}` written on this function leaves ${o.ability.assoc.filter { it.first !in g.associatedTypeBindings.keys.map(::key) }.joinToString(", ") { "'" + it.first }} unnamed, " +
                        "and this use needs it settled before anything else in the body says what it is.",
                    o.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0215_AMBIGUOUS_ABILITY_TYPE,
                    hints = listOf("name it in the constraint: `with ${o.ability.name} … having '${o.ability.assoc.first().first} = <Type>`"),
                )
                for ((k, v) in g.associatedTypeBindings) o.assoc[key(k)]?.let { s.unify(it, v) }
                if (strict) {
                    // Recorded by the requirement's receiver, when that is one of the impl's variables.
                    if (o.args.size == 1) {
                        (s.prune(o.args[0]) as? VarType)?.let { only -> used += Triple(o.ability.name, only.variable.name, o.site) }
                    }
                }
                done(o); return
            }
        }
        if (later != null) { s.watch(later, Retry(o)); return }
        if (strict && o.args.any { val p = s.prune(it); p is VarType && !s.isUnbound(p) }) {
            // What a body needs of one of its impl's own variables is a requirement of the operation, written or not.
            val only = o.args.singleOrNull()?.let { s.prune(it) } as? VarType
            if (only != null && o.ability.assoc.isEmpty() && only.variable.name.removePrefix("'") in implVars) {
                val needs = inherentNeeds
                if (needs == null) { used += Triple(o.ability.name, only.variable.name, o.site); unwritten = true }
                else if (needs.none { it.abilityName == o.ability.name && it.abilityHash == o.ability.hash && it.typeArgs[0] == only }) {
                    needs += FunctionAbilityConstraint(o.ability.name, listOf(only), emptyMap(), o.ability.hash).also { needOrder[it] = o.seq }
                }
                done(o); return
            }
            throw com.mezze.language.typechecker.TypeCheckError(
                "This operation's body requires `${o.ability.name} ${o.args.joinToString(" ") { com.mezze.language.ast.prettyPrintType(s.resolve(it)) }}`, " +
                    "which neither the impl nor the operation's signature declares.",
                o.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                hints = listOf("declare it where the operation is written: `op: { … } with ${o.ability.name} … -> … = …`"),
            )
        }
        var chosen: ImplDef? = null
        var chosenMap: HashMap<TypeVar, MezzeType>? = null
        var matches = 0
        var specific: ImplDef? = null
        var specificMap: HashMap<TypeVar, MezzeType>? = null
        var specifics = 0
        var own: ImplDef? = null
        var ownMap: HashMap<TypeVar, MezzeType>? = null
        var owns = 0
        var wait: VarType? = null
        var waiting = 0
        var waitingImpl: ImplDef? = null
        var waitingMap: HashMap<TypeVar, MezzeType>? = null
        val heads = arrayOfNulls<MezzeType>(o.args.size)
        for (i in o.args.indices) heads[i] = s.prune(o.args[i])
        val index = indexOf(o.ability)
        // Nothing is known of any argument: which of them the impls wait on is the same every time.
        val blind = index.all.size >= INDEXED && blind(heads)
        if (blind && index.blind >= 0) { s.watch(heads[index.blind] as VarType, Retry(o)); return }
        for (impl in if (blind) index.all else candidates(index, heads)) {
            s.step()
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
            if (impl.info.abilityDeclHash != null && impl.info.abilityDeclHash == o.ability.hash) { owns++; own = impl; ownMap = map }
        }
        // An impl written for this very ability is its impl; one for another ability of the same name is not.
        if (matches > 1 && owns == 1) { chosen = own; chosenMap = ownMap; matches = 1; if (specific !== own) { specifics = 0; specific = null } }
        // One impl alone fits what is known of the arguments, and something is known: the rest are that impl's.
        if (wait != null && waiting == 1 && matches == 0 && !strict && !o.ofValue && o.args.size > 1 &&
            o.args.any { !s.isUnbound(s.prune(it)) } && o.args.all { val p = s.prune(it); s.isUnbound(p) || !s.mentionsMeta(p) }
        ) { chosen = waitingImpl; chosenMap = waitingMap; matches = 1; wait = null }
        if (closing && wait != null && waiting == 1 && matches == 0 && !strict) { chosen = waitingImpl; chosenMap = waitingMap; matches = 1; wait = null }
        if (blind && index.blind == Index.UNASKED) index.blind = if (wait == null) Index.UNSETTLED else heads.indexOfFirst { it === wait }
        if (wait != null) { s.watch(wait, Retry(o)); return }
        if (matches > 1 && specifics == 1) { chosen = specific; chosenMap = specificMap; matches = 1 }
        // An impl that fits any type where an argument is not known yet, and requires something of it, answers the use only once
        // nothing else can: a variable the binding makes generic keeps the ability as its constraint, not what the impl requires.
        if (matches == 1 && !settling && (!strict || inherentNeeds != null) && chosen!!.where.isNotEmpty()) {
            val impl = chosen!!
            val unknown = heads.indices.firstOrNull { val h = heads[it]; impl.patterns[it] is VarType && h is VarType && s.isUnbound(h) }
            if (unknown != null) { o.blanket = true; s.watch(heads[unknown] as VarType, Retry(o)); return }
        }
        if (matches == 0 && o.args.any { s.prune(it) is FunctionType }) {
            // Every value can be inspected, a function among them: the value says how at run time.
            if (o.args.size == 1 && com.mezze.language.typechecker.WellKnownHashConstants.isInspect(o.ability.hash ?: registry.resolveAbilityHash(o.ability.name))) { done(o); return }
            if (unmet?.invoke(o) == true) { done(o); return }
            // No impl is for a function: the program's fault, worded by the walk that reports it.
            if (unmet == null) throw TypeError("no-impl", "no impl of ${o.ability.name} is for a function")
            throw com.mezze.language.typechecker.TypeCheckError(
                "Functions cannot implement '${o.ability.name}'.", o.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                hints = listOf("pass the function's result, or a value built from it, where '${o.ability.name}' is needed"),
            )
        }
        // A variable the program wrote, with no requirement on it and no impl for every type: whether anything determines it is decided below.
        if (matches == 0 && !strict && o.args.any { val p = s.prune(it); p is VarType && !s.isUnbound(p) }) {
            if (o.required) {
                // Under an annotation, what an impl requires of a variable the annotation writes is not asked again.
                if (annotated != null && o.args.all { val p = s.prune(it); p !is VarType || p.variable in annotated!! }) { done(o); return }
                throw TypeError("ambiguous", "'${o.ability.name}' is needed at a type nothing determines").also { it.use = o }.worded {
                    var root = o
                    while (true) root = root.parent ?: break
                    val shown = root.args.map { s.resolve(it) }.firstOrNull { it.holdsTypeVar() || s.mentionsMeta(it) } ?: s.resolve(root.args.last())
                    root.args.firstNotNullOfOrNull { a -> realCause?.invoke(a, root.ability.name) } ?: realWithin?.invoke(root.site)
                        ?: com.mezze.language.typechecker.printing.Faults.ambiguousAbilityType(root.ability.name, root.static, com.mezze.language.ast.prettyPrintType(shown), root.site)
                }
            }
            val here = writtenHere
            if (here != null && o.args.all { val p = s.prune(it); p is VarType && (s.isUnbound(p) || here(p.variable)) }) {
                // A variable the function's own parameters write: the ability is asked of whoever uses the function.
                o.asked = true
                for (x in o.args) (s.prune(x) as? VarType)?.takeIf { s.isUnbound(it) }?.let { s.watch(it, Retry(o)) }
                return
            }
            if (annotated != null && o.args.all { val p = s.prune(it); p is VarType && p.variable in annotated!! }) {
                // Every type can be inspected: the value says how at run time, so no annotation has to ask for it.
                if (com.mezze.language.typechecker.WellKnownHashConstants.isInspect(o.ability.hash ?: registry.resolveAbilityHash(o.ability.name))) { done(o); return }
                if (unmet?.invoke(o) == true) { done(o); return }
                throw TypeError("unasked-ability", "the body requires `${o.ability.name} ${o.args.joinToString(" ") { com.mezze.language.ast.prettyPrintType(s.resolve(it)) }}`, but the annotation does not declare that constraint.")
                    .coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, com.mezze.language.parsedast.diagnostics.DiagnosticHints.ANNOTATION_VS_BODY).also { it.use = o }
            }
            // With concrete types beside it too: no impl is for a variable the annotation writes, whatever the rest are.
            if (annotated != null && o.args.any { val p = s.prune(it); p is VarType && p.variable in annotated!! }) {
                // Every type can be inspected: the value says how at run time, so no annotation has to ask for it.
                if (com.mezze.language.typechecker.WellKnownHashConstants.isInspect(o.ability.hash ?: registry.resolveAbilityHash(o.ability.name))) { done(o); return }
                if (unmet?.invoke(o) == true) { done(o); return }
                throw TypeError("unasked-ability", "the body requires `${o.ability.name} ${o.args.joinToString(" ") { com.mezze.language.ast.prettyPrintType(s.resolve(it)) }}`, but the annotation does not declare that constraint.")
                    .coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, com.mezze.language.parsedast.diagnostics.DiagnosticHints.ANNOTATION_VS_BODY).also { it.use = o }
            }
            throw TypeError("ambiguous", "'${o.ability.name}' is needed at a type nothing determines").also { it.use = o }.worded {
                    var root = o
                    while (true) root = root.parent ?: break
                    val shown = root.args.map { s.resolve(it) }.firstOrNull { it.holdsTypeVar() || s.mentionsMeta(it) } ?: s.resolve(root.args.last())
                    root.args.firstNotNullOfOrNull { a -> realCause?.invoke(a, root.ability.name) } ?: realWithin?.invoke(root.site)
                        ?: com.mezze.language.typechecker.printing.Faults.ambiguousAbilityType(root.ability.name, root.static, com.mezze.language.ast.prettyPrintType(shown), root.site)
                }
        }
        if (matches == 0) {
            var known = o.args.map { s.resolve(it) }
            // Once nothing more can be said of a use's types, a group in them still being built is the constructors it has, and
            // no others; and a variable nothing ever settled, in a shape whose equality is generated for the whole of it, is
            // settled as the empty record — no value of it is ever made, so nothing is compared at it.
            if (closing && o.args.size == 1) {
                var closed = false
                if (building(known[0])) { s.closeInferred(o.args[0]); closed = true }
                val may = closable
                if (may != null && shapeUnsettled(o.ability.hash, s.resolve(o.args[0])) && s.closeUnsettled(o.args[0], may)) closed = true
                if (closed) known = o.args.map { s.resolve(it) }
            }
            // An ability with associated types is answered by an impl that says what they are — written, or a format's generated one — or not at all.
            if ((o.ability.assoc.isEmpty() || com.mezze.language.typechecker.WellKnownHashConstants.isCodecAbility(o.ability.hash)) && known.none { s.mentionsMeta(it) }) {
                // A shape over a variable the program wrote: its equality by structure would pass by whatever type a caller
                // chooses for the variable, a newtype with an equality of its own included. The shape's impl is generated over
                // its variables and asks of each what the annotation gives; with the ability not declared for one, it is refused.
                if (o.args.size == 1 && shapeUnsettled(o.ability.hash, known[0])) {
                    // A group in it still being built is closed first, once nothing more can be said of it.
                    if (!closing && building(known[0])) { o.unmatched = true; o.waited = true; return }
                    val vars = LinkedHashSet<TypeVar>().also { com.mezze.language.ast.collectTypeVariables(known[0], it) }
                    val given = vars.all { v -> o.givens.any { g -> g.typeArgs.size == 1 && (g.typeArgs[0] as? VarType)?.variable == v && (g.abilityHash ?: named(g.abilityName, null)?.hash) == o.ability.hash } }
                    if (!given || !deriving().registerShapeOverVariables(o.ability.hash, known[0])) throw shapeNotWhole(known[0], o.site, o.ability.name, vars)
                    done(o)
                    val current = givens
                    givens = o.givens
                    try { for (v in vars) require(o.ability, listOf(VarType(v)), emptyMap(), required = true, parent = o) } finally { givens = current }
                    return
                }
                // A group still being built that holds a newtype: its hash is generated for the whole group, as its equality is,
                // so the use waits for the group to be closed — by structure it would pass the newtype's own hash by.
                if (!closing && o.args.size == 1 && shaped(o.ability.hash) && building(known[0]) && declaredLeaf(known[0], HashSet())) {
                    o.unmatched = true; o.waited = true; return
                }
                // Everything about the use is known and nothing written fits: it has the ability by its structure, or by an impl generated for it.
                // A record whose other fields are still to be found is not yet the shape an impl is written for: an impl for
                // `{ name: Str }` is not one for a record that has a `name` and may have more.
                if (deriving().checkAbilityImplementation(o.ability.name, known, o.ability.hash, o.site, byImpl = o.args.none { s.holdsOpenRecord(it) })) { done(o); return }
                // With a group in it still being built, the use waits: such a group may yet be given the constructors that decide it.
                if (!closing && o.args.size == 1 && !growingHead(known[0]) && building(known[0])) { o.unmatched = true; o.waited = true; return }
            } else if (o.args.size == 1 && shapeUnsettled(o.ability.hash, known[0])) {
                if (overItsVariables(o, known[0])) return
                // Part of a shape that holds a newtype is not known yet: its equality is generated for the whole of it, so the use
                // waits for the rest — asked of the function's caller where a parameter decides it.
                o.unmatched = true; o.waited = true
                s.someMeta(o.args[0])?.let { s.watch(it, Retry(o)) }
                return
            } else if (o.args.size == 1 && derives(o.ability.name, known[0], o.ability.hash, HashSet())) {
                // A bare variable is not yet a type anything is derived for: whoever chooses it is asked.
                val v = s.prune(o.args[0])
                if (v is VarType && s.isUnbound(v)) { o.waited = true; s.watch(v, Retry(o)); return }
                done(o); return
            }
        }
        // Nothing is known of the argument yet: what it turns out to be may have the ability by its structure.
        if (matches == 0) for (x in o.args) (s.prune(x) as? VarType)?.takeIf { s.isUnbound(it) }?.let { o.unmatched = true; o.waited = true; s.watch(it, Retry(o)); return }
        // A format's use over a type part of which is not known yet: the impl is generated for the whole of it, once it is.
        if (matches == 0 && com.mezze.language.typechecker.WellKnownHashConstants.isCodecAbility(o.ability.hash)) {
            for (x in o.args) s.someMeta(x)?.let { o.unmatched = true; o.waited = true; s.watch(it, Retry(o)); return }
        }
        if (matches == 0) {
            // Rigid variables only a given could have answered, or types no impl is for.
            // No impl written for these types — one may be derived for them, which is not handled yet.
            // A record whose fields are still being found may yet be the shape an impl is for: not a fault yet.
            // It stays open: its function's to ask of whoever calls it, as a use over a variable is.
            if (o.args.any { growing(it) }) { o.unmatched = true; o.waited = true; o.grew = true; return }
            // Over types not all known yet, none a function, the use is not judged here: it waits for the rest, and is asked of
            // its function's caller where a parameter decides it.
            val shown = o.args.map { s.resolve(it) }
            // A record whose row the function's own parameter writes (`{ r: { name: Str, ... } }`): fields the function cannot
            // see and its caller's record has. Under no annotation of the whole function it is asked of whoever calls it, as a
            // parameter written `'a` is; under one, the annotation must ask for it, as it must for `'a` (USER 2026-12-13).
            if (shown.none { holdsFunction(it) } && o.args.any { s.holdsCallerWrittenRow(it) }) {
                if (!o.annotated) { o.asked = true; return }
                if (!strict && unmet?.invoke(o) != true) {
                    throw TypeError("unasked-ability", "the body requires `${o.ability.name} ${shown.joinToString(" ") { com.mezze.language.ast.prettyPrintType(it) }}`, but the annotation does not declare that constraint.")
                        .coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, com.mezze.language.parsedast.diagnostics.DiagnosticHints.ANNOTATION_VS_BODY).also { it.use = o }
                }
            }
            // A function inside is one whatever the rest turns out to be: nothing later makes an impl fit it.
            if (!closing && shown.none { holdsFunction(it) } && shown.any { s.mentionsMeta(it) }) {
                o.unmatched = true; o.waited = true
                for (x in o.args) s.someMeta(x)?.let { s.watch(it, Retry(o)); return }
            }
            // Nothing more will be known of them, and no impl is for what is: the use is at a type nothing determines.
            if (closing && shown.none { holdsFunction(it) } && shown.any { s.mentionsMeta(it) }) {
                throw TypeError("ambiguous", "'${o.ability.name}' is needed at a type nothing determines").also { it.use = o }.worded {
                    var root = o
                    while (true) root = root.parent ?: break
                    val at = root.args.map { s.resolve(it) }.firstOrNull { it.holdsTypeVar() || s.mentionsMeta(it) } ?: s.resolve(root.args.last())
                    root.args.firstNotNullOfOrNull { a -> realCause?.invoke(a, root.ability.name) } ?: realWithin?.invoke(root.site)
                        ?: com.mezze.language.typechecker.printing.Faults.ambiguousAbilityType(root.ability.name, root.static, com.mezze.language.ast.prettyPrintType(at), root.site)
                }
            }
            // Over a variable the annotation writes: no impl is for it whatever a caller chooses, and the annotation asks for none.
            if (annotated != null && !strict && shown.none { it is FunctionType } && shown.any { it.holdsTypeVar() } && unmet?.invoke(o) != true) {
                throw TypeError("unasked-ability", "the body requires `${o.ability.name} ${shown.joinToString(" ") { com.mezze.language.ast.prettyPrintType(it) }}`, but the annotation does not declare that constraint.")
                    .coded(com.mezze.language.parsedast.diagnostics.ErrorCode.T0210_ANNOTATION_VS_BODY_MISMATCH, com.mezze.language.parsedast.diagnostics.DiagnosticHints.ANNOTATION_VS_BODY).also { it.use = o }
            }
            // A record with fields its holder cannot see: no impl is chosen for the listed fields alone, and none for what is hidden.
            if (shown.none { holdsFunction(it) }) for (a in o.args) s.hiddenRecord(a)?.let { hidden -> throw hiddenFields(o, hidden) }
            val u = unmet ?: throw TypeError("no-impl", "no impl of ${o.ability.name} is for these types")
            if (u(o)) { done(o); return }
            if (shown.none { it is FunctionType } && shown.any { it.holdsTypeVar() }) { done(o); return }
            throw com.mezze.language.typechecker.TypeCheckError(
                "No impl of '${o.ability.name}' is for ${shown.joinToString(", ") { "`" + com.mezze.language.ast.prettyPrintType(it) + "`" }}, and none can be derived for it.",
                o.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
                hints = listOf("write `impl ${o.ability.name} for …` for the type, or import the module that has it"),
            )
        }
        if (matches != 1) throw com.mezze.language.typechecker.TypeCheckError(
            "Several impls of '${o.ability.name}' fit ${o.args.joinToString(", ") { "`" + com.mezze.language.ast.prettyPrintType(s.resolve(it)) + "`" }}: nothing says which one this use means.",
            o.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.T0216_AMBIGUOUS_DISPATCH,
            hints = listOf("import only the module whose impl is meant: two impls of one ability for one type cannot both be in scope"),
        )
        val impl = chosen!!
        val map = chosenMap!!
        answeredBy += impl.info.contentHash
        answers.getOrPut(impl.info.contentHash) { ArrayList() } += map to o
        done(o)
        fun inst(t: MezzeType): MezzeType = substituteTypeVars(t, map.also { m -> freeVars(t) { v -> m.getOrPut(v) { s.fresh() } } })
        for (i in o.args.indices) s.unify(o.args[i], inst(impl.patterns[i]))
        for ((k, v) in o.assoc) impl.assoc[k]?.let { bound ->
            val t = inst(bound)
            if (t is TypeApplication && s.isUnbound(s.prune(v)) && registry.declOf(t)?.definition is com.mezze.language.parsedast.ParsedNewtypeDef) s.namedByImpl[t] = true
            val d = decided
            if (d == null) s.unify(v, t) else d(o, k, v, t)
        }
        for ((wa, args) in impl.where) require(wa, args.map(::inst), emptyMap(), required = true, parent = o)
    }

    /**
     * An ability's impls by what a type must be for each pattern to fit it: an obligation
     * with an argument known is tried against the few impls that argument could match,
     * not against every impl of the ability.
     */
    private class Index(val all: List<ImplDef>, params: Int) {
        /** Per parameter: the impls whose pattern there fits any type, and the others under each key of the types they fit. */
        val any = Array(params) { ArrayList<Int>() }
        val by = Array(params) { HashMap<Any, ArrayList<Int>>() }

        /** With no argument known: the argument waited on, or that this has not been asked, or is not settled by waiting. */
        var blind = UNASKED

        companion object {
            const val UNASKED = -2
            const val UNSETTLED = -1
            val RECORD = Any()
            val VARIANT = Any()
            val FUNCTION = Any()
        }
    }

    private val indexes = java.util.IdentityHashMap<AbilityDef, Index>()

    private fun indexOf(a: AbilityDef): Index = indexes.getOrPut(a) {
        val all = impls(a)
        Index(all, a.params.size).also { ix ->
            if (all.size >= INDEXED) for ((n, impl) in all.withIndex()) for (i in impl.patterns.indices) {
                var keyed = false
                patternKeys(impl.patterns[i]) { k -> keyed = true; ix.by[i].getOrPut(k) { ArrayList() }.add(n) }
                if (!keyed) ix.any[i].add(n)
            }
        }
    }

    /** Each key a type [p] fits has, as [match] decides fitting; none when [p] may fit a type of any key. */
    private inline fun patternKeys(p: MezzeType, key: (Any) -> Unit) {
        when (p) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> key(p)
            // A declared record or variant fits the shape written out, too.
            is TypeApplication -> { key(p.constructor); (p.identity as? TypeIdentity.Declared)?.let { key(it.hash) }; key(Index.RECORD); key(Index.VARIANT) }
            is NewtypeType -> { key(p.name); (p.identity as? TypeIdentity.Declared)?.let { key(it.hash) } }
            is RecordType -> { key(Index.RECORD); if (p.identity != TypeIdentity.Anonymous) nominalKeys(p.identity, key) }
            is VariantType -> { key(Index.VARIANT); if (p.identity != TypeIdentity.Anonymous) nominalKeys(p.identity, key) }
            is FunctionType -> key(Index.FUNCTION)
            is VarType, is EffectRow -> Unit
        }
    }

    private inline fun nominalKeys(identity: TypeIdentity, key: (Any) -> Unit) {
        identity.displayNameOrNull()?.let { key(it) }
        if (identity is TypeIdentity.Declared) key(identity.hash)
    }

    /** Each key the known type [x] has: an impl's pattern fits it only if the pattern has one of them, or fits any type. */
    private inline fun typeKeys(x: MezzeType, key: (Any) -> Unit) {
        when (x) {
            IntType, FloatType, StringType, FracType, CharType, BytesType -> key(x)
            is TypeApplication -> { key(x.constructor); (x.identity as? TypeIdentity.Declared)?.let { key(it.hash) } }
            is NewtypeType -> { key(x.name); (x.identity as? TypeIdentity.Declared)?.let { key(it.hash) } }
            is RecordType -> { key(Index.RECORD); nominalKeys(x.identity, key) }
            is VariantType -> if (x.identity == TypeIdentity.Anonymous) key(Index.VARIANT) else nominalKeys(x.identity, key)
            is FunctionType -> key(Index.FUNCTION)
            is VarType, is EffectRow -> Unit
        }
    }

    private fun blind(heads: Array<MezzeType?>): Boolean {
        for (i in heads.indices) {
            val h = heads[i]!!
            if (!s.isUnbound(h)) return false
            for (j in 0 until i) if ((heads[j] as VarType).variable.id == (h as VarType).variable.id) return false
        }
        return true
    }

    /** The impls that could match [heads], in the order all of them are tried in: every impl left out fails on the argument chosen. */
    private fun candidates(index: Index, heads: Array<MezzeType?>): List<ImplDef> {
        if (index.all.size < INDEXED) return index.all
        var best = -1
        var least = index.all.size
        for (i in heads.indices) {
            val h = heads[i]!!
            if (s.isUnbound(h)) continue
            var n = index.any[i].size
            typeKeys(h) { k -> n += index.by[i][k]?.size ?: 0 }
            if (n < least) { least = n; best = i }
        }
        if (best < 0) return index.all
        val picked = java.util.TreeSet<Int>(index.any[best])
        typeKeys(heads[best]!!) { k -> index.by[best][k]?.let(picked::addAll) }
        return picked.map { index.all[it] }
    }

    /** Whether a group in [t] is still being built: its tail an inferred row. */
    private fun building(t: MezzeType): Boolean = when (t) {
        is VariantType -> s.rowIsInferred(t.rowVar) || t.constructors.values.any { it != null && building(it) }
        is RecordType -> t.fields.values.any { building(it) }
        is TypeApplication -> t.args.any { building(it) }
        else -> false
    }

    /** Whether [type] is a record shape holding a newtype, for which equality is an impl generated for the whole of it. */
    private fun wholeShape(hash: Hash?, type: MezzeType): Boolean =
        shaped(hash) && ((type is RecordType && type.identity == TypeIdentity.Anonymous && type.rowVar == null) ||
            (type is VariantType && type.identity == TypeIdentity.Anonymous && type.rowVar == null && type.constructors.isNotEmpty())) &&
            !type.holdsTypeVar() && declaredLeaf(type, HashSet())

    /** Whether [type] has [ability] by its structure alone, with no impl written. */
    private fun derives(ability: String, type: MezzeType, hash: Hash?, seen: MutableSet<Any>): Boolean {
        val can = com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(ability, type, hash, registry, seen) { n, c, h, on ->
            derives(n, c, h, on) || named(n, h)?.let { a -> a.params.size == 1 && impls(a).any { match(it.patterns[0], c, HashMap()) } } == true
        }
        // Equality for a shape that holds a newtype is an impl generated for the whole shape, which takes the whole of it known.
        if (can && wholeShape(hash, type)) throw shapeNotWhole(type, site)
        return can
    }

    private fun holdsFunction(t: MezzeType): Boolean = holdsFunction(t, com.mezze.language.ast.SharedWalk())

    /** A part met again held none the first time (a `true` ends the walk). */
    private fun holdsFunction(t: MezzeType, walk: com.mezze.language.ast.SharedWalk<Unit>): Boolean =
        t is FunctionType || (walk.first(t) && t.anyChild { holdsFunction(it, walk) })

    private fun shapeNotWhole(type: MezzeType, at: com.mezze.language.parsedast.Loc?, ability: String = "Eq", vars: Collection<TypeVar> = emptyList()) = com.mezze.language.typechecker.TypeCheckError(
        "This ${if (ability == "Hash") "hashes" else "compares"} values of the shape `${com.mezze.language.ast.prettyPrintType(type)}`, whose ${if (ability == "Hash") "hash" else "equality"} is each part's own, " +
            "and part of it is a type variable with no `$ability` declared for it: a caller may choose a type with ${if (ability == "Hash") "a hash" else "an equality"} of its own.",
        at, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
        hints = listOfNotNull(
            vars.takeIf { it.isNotEmpty() }?.let { vs -> "declare it for the variable the annotation writes: `with ${vs.joinToString(", ") { "$ability ${if (it.name.startsWith("'")) it.name else "'" + it.name}" }}`" },
            "compare the fields themselves, or compare the values where their type is settled — after they are built, or inside a function that takes that type",
        ),
    )

    /**
     * Whether the compiler derives [ability] for [type] by its structure — what a written impl of it for
     * [type] would be a second instance of. Each component has the ability by its structure or by an impl
     * whose own requirements it meets.
     */
    fun derivable(ability: AbilityDef, type: MezzeType): Boolean =
        com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(ability.name, type, ability.hash, registry, HashSet(), ::holds)

    private fun holds(name: String, type: MezzeType, hash: Hash?, seen: MutableSet<Any>): Boolean {
        // The ancestors of this type, before the attempt adds its own visits.
        val onPath = HashSet(seen)
        if (com.mezze.language.typechecker.derive.canDeriveAbilityStructurally(name, type, hash, registry, seen, ::holds)) return true
        val a = (if (hash != null) named(name, hash) else null) ?: named(name) ?: return false
        if (a.params.size != 1) return false
        return impls(a).any { impl ->
            val map = HashMap<TypeVar, MezzeType>()
            match(impl.patterns[0], type, map) && impl.where.all { (wa, args) ->
                val arg = args.singleOrNull() ?: return@all false
                holds(wa.name, substituteTypeVars(arg, map), wa.hash, HashSet(onPath))
            }
        }
    }

    /** Whether [t] holds a record or variant whose row inference has not closed. */
    /** Whether [t] is itself a record or a group of constructors still being found: what it holds says nothing of which impl is for it. */
    /** [o] asked of [hidden], a record whose row its maker hides: the program's fault, said so. V0402. */
    private fun hiddenFields(o: Obligation, hidden: RecordType): com.mezze.language.typechecker.TypeCheckError {
        var root = o
        while (true) root = root.parent ?: break
        val shown = com.mezze.language.ast.prettyPrintType(s.resolve(hidden))
        val listed = hidden.fields.keys.joinToString(", ") { "`$it`" }.ifEmpty { "none" }
        return com.mezze.language.typechecker.TypeCheckError(
            "'${root.ability.name}' is needed at `$shown`, a record whose other fields are hidden from here: what made it lists " +
                "only $listed and keeps the rest to itself (`...`), and an impl is chosen by the whole record, so none can be chosen for this one.",
            root.site, code = com.mezze.language.parsedast.diagnostics.ErrorCode.V0402_ABILITY_NOT_SATISFIED,
            hints = listOf(
                "have what makes the record say all its fields (`-> { name: Str, age: Int }` rather than `-> { name: Str, ... }`)",
                "or use '${root.ability.name}' where the whole record is known: inside what makes it",
            ),
        )
    }

    /**
     * Whether [t] is, or holds, a record whose fields beyond those listed are still open to whoever supplies it: an unbound
     * row, inferred or a parameter's written `...`. Which impl is for it is the record's whole shape's to say.
     */
    private fun growing(t: MezzeType): Boolean = growingHead(s.resolve(t)) || s.holdsUnboundRecordRow(t)

    private fun growingHead(t: MezzeType): Boolean = when (t) {
        is RecordType -> s.rowIsInferred(t.rowVar)
        is VariantType -> s.rowIsInferred(t.rowVar)
        else -> false
    }

    private fun declaredLeaf(type: MezzeType, seen: MutableSet<String>): Boolean {
        if (type is NewtypeType) return true
        if (type is TypeApplication) {
            if (registry.declOf(type)?.definition is com.mezze.language.parsedast.ParsedNewtypeDef) return true
            if (!seen.add(type.constructor)) return false
            val expanded = com.mezze.language.typechecker.types.expandTypeApplicationToRecord(type, registry)
                ?: com.mezze.language.typechecker.types.expandTypeApplicationToVariant(type, registry)
            if (expanded != null) return declaredLeaf(expanded, seen)
        }
        return type.anyChild { declaredLeaf(it, seen) }
    }

    /**
     * The operands a use must have had for its result to be what it is known to be: the one impl that could have
     * produced it — or, of several, the one whose operands are all one type, where no caller could choose them
     * ([chosenElsewhere]). Null when nothing is known of the use, or nothing decides it.
     */
    /** Whether some impl could answer [o] with the associated types already known of it, whatever its unknown arguments turn out to be. */
    fun couldGive(o: Obligation): Boolean {
        if (com.mezze.language.typechecker.WellKnownHashConstants.isCodecAbility(o.ability.hash)) return true
        for (impl in impls(o.ability)) {
            val map = HashMap<TypeVar, MezzeType>()
            waitOn = null
            var ok = true
            for (i in o.args.indices) { val h = s.prune(o.args[i]); if (!s.isUnbound(h) && !match(impl.patterns[i], h, map)) { ok = false; break } }
            if (ok) for ((k, v) in o.assoc) {
                val want = s.prune(v)
                if (s.isUnbound(want)) continue
                val gives = impl.assoc[k] ?: continue
                if (!match(gives, want, map)) { ok = false; break }
            }
            if (ok || waitOn != null) return true
        }
        return false
    }

    fun determined(o: Obligation, chosenElsewhere: (VarType) -> Boolean): Pair<List<MezzeType?>, Map<String, MezzeType>>? {
        if (o.args.size < 2 || o.ability.assoc.isEmpty()) return null
        val heads = arrayOfNulls<MezzeType>(o.args.size)
        var unknown = 0
        for (i in o.args.indices) { heads[i] = s.prune(o.args[i]); if (s.isUnbound(heads[i]!!)) unknown++ }
        if (unknown == 0) return null
        var required = 0
        for (v in o.assoc.values) if (!s.isUnbound(s.prune(v))) required++
        if (unknown == heads.size && required == 0) return null
        val found = ArrayList<Pair<List<MezzeType?>, Map<String, MezzeType>>>(2)
        for (impl in candidates(indexOf(o.ability), heads)) {
            s.step()
            val map = HashMap<TypeVar, MezzeType>()
            waitOn = null
            var ok = true
            for (i in heads.indices) if (!s.isUnbound(heads[i]!!) && !match(impl.patterns[i], heads[i]!!, map)) { ok = false; break }
            if (ok) for ((k, v) in o.assoc) {
                val want = s.prune(v)
                if (s.isUnbound(want)) continue
                val gives = impl.assoc[k]
                if (gives == null || !match(gives, want, map)) { ok = false; break }
            }
            if (!ok) continue
            // An impl that may or may not fit, by something still unknown inside a known operand: nothing is decided yet.
            if (waitOn != null) return null
            // Each operand not yet known must be one type in this impl, and the same variable the same type.
            val tuple = ArrayList<MezzeType?>(heads.size)
            val perVar = HashMap<Int, MezzeType>()
            for (i in heads.indices) {
                val h = heads[i]!!
                if (!s.isUnbound(h)) { tuple += null; continue }
                val p = impl.patterns[i]
                if (!p.isGround) { ok = false; break }
                val prior = perVar.put((h as VarType).variable.id, p)
                if (prior != null && prior != p) { ok = false; break }
                tuple += p
            }
            if (!ok) continue
            val outs = HashMap<String, MezzeType>()
            for ((k, v) in o.assoc) if (s.isUnbound(s.prune(v))) impl.assoc[k]?.let { if (it.isGround) outs[k] = it }
            val answer = tuple to outs
            if (found.none { it == answer }) found += answer
        }
        found.singleOrNull()?.let { return it }
        if (found.isEmpty() || required == 0) return null
        for (h in heads) if (s.isUnbound(h!!) && chosenElsewhere(h as VarType)) return null
        for (v in o.assoc.values) { val p = s.prune(v); if (s.isUnbound(p) && chosenElsewhere(p as VarType)) return null }
        // Of several, the one whose operands are all one type.
        return found.filter { (tuple, _) ->
            var first: MezzeType? = null
            var same = true
            for (i in heads.indices) { val t = tuple[i] ?: heads[i]!!; if (first == null) first = t else if (first != t) same = false }
            same
        }.singleOrNull()
    }

    /** Whether [x] is the type a requirement writes as [g]: the same type, or the same declaration at the same arguments however each spells it. */
    private fun written(x: MezzeType, g: MezzeType): Boolean {
        if (x == g) return true
        val a = declared(x) ?: return false
        val b = declared(g) ?: return false
        if (a.hash != b.hash) return false
        val xs = argsOf(x)
        val gs = argsOf(g)
        if (xs.size != gs.size) return xs.isEmpty() || gs.isEmpty()
        return xs.indices.all { written(s.prune(xs[it]), gs[it]) }
    }

    private fun declared(t: MezzeType): TypeIdentity.Declared? = when (t) {
        is TypeApplication -> t.identity
        is RecordType -> t.identity
        is VariantType -> t.identity
        is NewtypeType -> t.identity
        else -> null
    } as? TypeIdentity.Declared

    private fun argsOf(t: MezzeType): List<MezzeType> = when (t) {
        is TypeApplication -> t.args
        is RecordType -> t.typeArgs
        is VariantType -> t.typeArgs
        else -> emptyList()
    }

    internal fun done(o: Obligation) { o.resolved = true; open.remove(o) }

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
                is RecordType -> if (x.identity == TypeIdentity.Anonymous) com.mezze.language.typechecker.types.expandTypeApplicationToRecord(p, registry)?.let { shape(it, x, map) } ?: false
                    else sameNominal(p.identity, p.constructor, x.identity, x.identity.displayNameOrNull()) && matchAll(p.args, x.typeArgs, map)
                is VariantType -> if (x.identity == TypeIdentity.Anonymous) com.mezze.language.typechecker.types.expandTypeApplicationToVariant(p, registry)?.let { cases(it, x, map) } ?: false
                    else sameNominal(p.identity, p.constructor, x.identity, x.identity.displayNameOrNull()) && matchAll(p.args, x.typeArgs, map)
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
                    // A record written out where a declared one is asked for: the declared one, if it has those fields.
                    is RecordType -> p.identity == x.identity || (x.identity == TypeIdentity.Anonymous && shape(p, x, map))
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
                is VariantType -> p.identity != TypeIdentity.Anonymous && (if (x.identity == TypeIdentity.Anonymous) cases(p, x, map)
                    else p.identity == x.identity && matchAll(p.typeArgs, x.typeArgs, map))
                is TypeApplication -> sameNominal(p.identity, p.identity.displayNameOrNull(), x.identity, x.constructor) && matchAll(p.typeArgs, x.args, map)
                else -> false
            }
            is FunctionType -> x is FunctionType && match(p.paramType, x.paramType, map) && match(p.returnType, x.returnType, map)
            is EffectRow -> false
        }
    }

    /** A closed record [x] with exactly [p]'s fields, each matching. */
    private fun shape(p: RecordType, x: RecordType, map: HashMap<TypeVar, MezzeType>): Boolean {
        val r = s.record(x)
        return r.rowVar == null && r.fields.keys == p.fields.keys && p.fields.all { (k, v) -> match(v, r.fields.getValue(k), map) }
    }

    /** A closed variant [x] whose cases are [p]'s, each payload matching. */
    private fun cases(p: VariantType, x: VariantType, map: HashMap<TypeVar, MezzeType>): Boolean {
        if (x.rowVar != null || x.constructors.keys != p.constructors.keys) return false
        for ((k, pv) in p.constructors) {
            val xv = x.constructors[k]
            if ((pv == null) != (xv == null)) return false
            if (pv != null && !match(pv, xv!!, map)) return false
        }
        return true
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

/** The impls from which an ability's are looked up by their patterns' heads rather than tried in turn. */
private const val INDEXED = 8

private fun MezzeType.isPrimitive(): Boolean = when (this) {
    IntType, FloatType, StringType, FracType, CharType, BytesType -> true
    is VarType, is RecordType, is VariantType, is NewtypeType, is TypeApplication, is FunctionType, is EffectRow -> false
}
