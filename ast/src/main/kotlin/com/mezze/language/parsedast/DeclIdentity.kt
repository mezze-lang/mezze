package com.mezze.language.parsedast

import com.mezze.language.ast.isTypeVarName

import com.mezze.language.ast.hashing.HashTags
import com.mezze.language.ast.hashing.MezzeHashBuilder
import com.mezze.language.typedast.Hash

/** The namespaces a written name is looked up in. */
enum class RefKind { VALUE, TYPE, CONSTRUCTOR, ABILITY, EFFECT, PERFORMER }

/** What a name resolves to. */
sealed interface Referent {
    /** A declaration that already has its identity. */
    data class Known(val hash: Hash) : Referent
    /** A declaration being stamped in the same pass — [node] in its [IdentityGroup]. */
    data class Pending(val node: Int) : Referent
}

/**
 * What a module sees from OUTSIDE itself — its imports and the prelude — as what
 * each name resolves to.
 */
interface IdentityScope {
    /**
     * What [name] means, or null when it means no declaration: a builtin, a
     * native, or nothing at all (the typechecker reports that).
     */
    fun resolve(kind: RefKind, qualifier: List<String>?, name: String): Referent?

    /** Every outside declaration that can answer the member or effect operation [name]. */
    fun providers(name: String): Set<Referent>

    companion object {
        /** A module that imports nothing and has no prelude. */
        val NONE: IdentityScope = object : IdentityScope {
            override fun resolve(kind: RefKind, qualifier: List<String>?, name: String): Referent? = null
            override fun providers(name: String): Set<Referent> = emptySet()
        }
    }
}

/**
 * Modules stamped together, because they import each other.
 *
 * A declaration's identity includes the identities of what it uses, so modules
 * that import one another cannot be stamped one at a time — whichever went first
 * would have to hash the other's names unresolved, and a later restamp would
 * disagree with it. (The standard library's core is one such group: `std::int`,
 * `std::float`, `std::effects::random`, … import each other.) Their declarations
 * form one graph: each resolves names through its OWN module's scope, and a
 * reference to a declaration of another member is a node like any local one.
 *
 * Every declaration is node `offset(member) + index`.
 */
class IdentityGroup(val modules: List<ParsedModule>) {
    private val offsets = IntArray(modules.size).also { o ->
        var at = 0
        modules.forEachIndexed { m, mod -> o[m] = at; at += mod.decls.size }
    }
    private val size = modules.sumOf { it.decls.size }
    private val locals = modules.mapIndexed { m, mod -> LocalNames(mod.decls, offsets[m]) }

    /** The node of a member's own declaration named [name], if it has one. */
    fun node(member: Int, kind: RefKind, name: String): Int? = locals[member].byName[kind to name]

    /** The node of a member's declaration at [index] in its module. */
    fun node(member: Int, index: Int): Int = offsets[member] + index

    /**
     * What each declaration of the one member uses of the others, as its identity is computed from: by
     * index, the declarations it names ([named]: a value, a type, a constructor, an ability, an effect, a
     * performer), and those that provide an operation it calls by its bare name or as a method ([members]:
     * every ability, effect and impl declaring one of that name). Names that mean no declaration of the
     * module (an import, a builtin) are asked of [scope], given the index of the declaration that names them.
     */
    class References(val named: List<java.util.BitSet>, val members: List<java.util.BitSet>)

    fun references(modulePath: String, scope: (Int) -> IdentityScope = { IdentityScope.NONE }): References {
        require(modules.size == 1) { "references are read of one module" }
        val named = List(size) { java.util.BitSet() }
        val members = List(size) { java.util.BitSet() }
        val providers = MemberProviders()
        for (n in 0 until size) {
            Walker(
                MezzeHashBuilder(true), locals[0], scope(n), { j -> named[n].set(j); Ref.InGroup }, modulePath, providers,
                settled = false, memberRef = { j -> members[n].set(j); Ref.InGroup },
            ).decl(modules[0].decls[n])
        }
        return References(named, members)
    }

    /**
     * Stamp every declaration of every member. [scopes] and [modulePaths] are per
     * member; a module path salts NOMINAL types only — two modules that each
     * declare `newtype Id = Str` declare two types.
     */
    fun stamp(scopes: List<IdentityScope>, modulePaths: List<String>): List<ParsedModule> {
        require(scopes.size == modules.size && modulePaths.size == modules.size)
        val owner = IntArray(size)
        modules.forEachIndexed { m, mod -> for (i in mod.decls.indices) owner[offsets[m] + i] = m }
        fun declOf(node: Int): ParsedDecl = modules[owner[node]].decls[node - offsets[owner[node]]]
        val members = List(modules.size) { MemberProviders() }
        fun walkWith(node: Int, discard: Boolean, ref: (Int) -> Ref): MezzeHashBuilder {
            val m = owner[node]
            val b = MezzeHashBuilder(discard)
            Walker(b, locals[m], scopes[m], ref, modulePaths[m], members[m], settled = !discard).decl(declOf(node))
            return b
        }
        fun hash(node: Int, ref: (Int) -> Ref): Hash = walkWith(node, false, ref).buildHash()

        /** Identifies every declaration [identity] has none for, by the recursive groups they form. */
        fun identifyByGroups(identity: Array<Hash?>) {
            // Pass 1: which declarations of the group each declaration uses — a walk
            // for its references only, never digested.
            val uses = (0 until size).map { n ->
                // In ascending order, as a sorted set gave them; a declaration that uses a member name
                // with many providers uses every one of them.
                val found = java.util.BitSet()
                if (identity[n] == null) walkWith(n, true) { j -> found.set(j); Ref.InGroup }
                found
            }
            for (group in recursiveGroups(size, uses)) {
                // Identified already: a group of its own, using nothing still to identify.
                if (identity[group.first()] != null) continue
                val members = group.toSet()
                val partials = group.associateWith { n ->
                    hash(n) { j ->
                        if (j in members) Ref.InGroup
                        else Ref.Known(identity[j] ?: error("internal: declaration $j was used before it had an identity"))
                    }
                }
                for ((n, id) in memberIdentities(partials)) identity[n] = id
            }
        }

        val identity = arrayOfNulls<Hash>(size)
        // A declaration that uses only declarations already identified is a group of
        // its own, and the one walk that hashes it says so: it never meets one that
        // is not. Most are written after what they use, most of the rest before it —
        // so in the order written, then the reverse; what neither identifies
        // (recursion, a use in each direction) is grouped as all once were.
        fun alone(n: Int): Boolean {
            val partial = try {
                hash(n) { j -> Ref.Known(identity[j] ?: throw NotIdentified) }
            } catch (e: NotIdentified) {
                return false
            }
            identity[n] = memberIdentities(mapOf(n to partial)).getValue(n)
            return true
        }
        val rest = (0 until size).filterNot(::alone).asReversed().filterNot(::alone)
        if (rest.isNotEmpty()) identifyByGroups(identity)
        if (CHECKED) {
            // Identified again from nothing: no provider is settled yet.
            members.forEach { it.settled.clear() }
            val grouped = arrayOfNulls<Hash>(size).also(::identifyByGroups)
            check(identity.contentEquals(grouped)) { "internal: a declaration identified alone differs from the one identified by its group" }
        }

        // A type declaration's effect rows record what their names mean HERE, so
        // the declaration means the same thing wherever it is expanded.
        fun effectIn(m: Int, written: String): Hash? {
            val parts = written.split("::")
            val qualifier = parts.dropLast(1).takeIf { it.isNotEmpty() }
            val name = parts.last()
            val own = if (qualifier == null) locals[m].byName[RefKind.EFFECT to name] else null
            return when (val r = if (own != null) Referent.Pending(own) else scopes[m].resolve(RefKind.EFFECT, qualifier, name)) {
                is Referent.Known -> r.hash
                is Referent.Pending -> identity[r.node]
                null -> null
            }
        }
        fun stampRows(m: Int, t: ParsedTypeAnnotation): ParsedTypeAnnotation = t.transformDeep { node ->
            val row = (node as? ParsedFunctionType)?.effects ?: return@transformDeep node
            node.copy(effects = row.copy(resolved = row.allEffectNames.mapNotNull { n -> effectIn(m, n)?.let { n to it } }.toMap()))
        }

        // An impl's TARGET types, resolved the same way its effect rows are:
        // through the writing module's own scope. Without this the target
        // survives only as a spelling, and a `use … as` alias means nothing to
        // an importer.
        fun typeIn(m: Int, written: String): Hash? {
            val parts = written.split("::")
            val qualifier = parts.dropLast(1).takeIf { it.isNotEmpty() }
            val name = parts.last()
            if (name.startsWith("'")) return null
            val own = if (qualifier == null) locals[m].byName[RefKind.TYPE to name] else null
            return when (val r = if (own != null) Referent.Pending(own) else scopes[m].resolve(RefKind.TYPE, qualifier, name)) {
                is Referent.Known -> r.hash
                is Referent.Pending -> identity[r.node]
                null -> null
            }
        }
        fun targetHead(t: ParsedTypeAnnotation): String? = when (t) {
            is ParsedNamedType -> t.name
            is ParsedTypeApp -> t.constructor
            is ParsedQualifiedType -> (t.modulePath + t.typeName).joinToString("::")
            else -> null
        }

        // Every type NAME a declaration writes records the declaration it means HERE, as its
        // effect rows do: an importer converts the declaration's annotations, and there the
        // name may mean another type (a local declaration outranks what an import brought).
        fun stampTypes(m: Int, t: ParsedTypeAnnotation): ParsedTypeAnnotation = t.transformDeep { node ->
            when (node) {
                is ParsedNamedType -> if (node.resolved != null || node.name.isTypeVarName()) node
                    else typeIn(m, node.name)?.let { node.copy(resolved = it) } ?: node
                is ParsedTypeApp -> if (node.resolved != null) node
                    else typeIn(m, node.constructor)?.let { node.copy(resolved = it) } ?: node
                else -> node
            }
        }
        fun stamped(m: Int, t: ParsedTypeAnnotation) = stampTypes(m, stampRows(m, t))
        fun stampedConstraint(m: Int, c: ParsedFnAbilityConstraint) = c.copy(
            typeArgs = c.typeArgs.map { stampTypes(m, it) },
            associatedTypeBindings = c.associatedTypeBindings.mapValues { (_, a) -> stampTypes(m, a) },
        )

        return modules.mapIndexed { m, mod ->
            mod.copy(decls = mod.decls.mapIndexed { i, d ->
                val withRows = if (d is ParsedTypeDecl) d.copy(definition = when (val def = d.definition) {
                    is ParsedTypeAliasDef -> def.copy(aliasedType = stamped(m, def.aliasedType))
                    is ParsedNewtypeDef -> def.copy(wrappedType = stamped(m, def.wrappedType))
                    is ParsedRecordDef -> def.copy(fields = def.fields.map { it.copy(type = stamped(m, it.type)) })
                    is ParsedVariantDef -> def.copy(constructors = def.constructors.map { c -> c.copy(dataType = c.dataType?.let { stamped(m, it) }) })
                }) else if (d is ParsedImplAbilityDecl) {
                    val targets = if (d.isInherent) d.targetTypes else d.allTypeArgs
                    d.copy(
                        targetTypeHashes = targets.map { targetHead(it)?.let { h -> typeIn(m, h) } },
                        associatedTypeBindings = d.associatedTypeBindings.mapValues { (_, a) -> stampTypes(m, a) },
                    )
                } else if (d is ParsedAbilityDecl) d.copy(operations = d.operations.map { op ->
                    op.copy(
                        paramType = stampTypes(m, op.paramType), returnType = stampTypes(m, op.returnType),
                        abilityConstraints = op.abilityConstraints.map { stampedConstraint(m, it) },
                    )
                }) else if (d is ParsedEffectDecl) d.copy(operations = d.operations.map { op ->
                    op.copy(paramType = stampTypes(m, op.paramType), returnType = stampTypes(m, op.returnType))
                }) else d
                withIdentity(withRows, identity[offsets[m] + i])
            })
        }
    }

    private companion object {
        /** Thrown out of a walk that meets a declaration with no identity yet. */
        object NotIdentified : RuntimeException(null, null, false, false) {
            private fun readResolve(): Any = NotIdentified
        }

        /** Under `-Dmezze.invariants=true` every stamp is compared with the one grouping alone gives. */
        val CHECKED = java.lang.Boolean.getBoolean("mezze.invariants")

        /** The identity of each member of one recursive group, from its hash with the group's own members left out. */
        fun memberIdentities(partials: Map<Int, Hash>): Map<Int, Hash> {
            val groupHash = MezzeHashBuilder().apply {
                append(byteArrayOf(HashTags.RECURSIVE_GROUP))
                appendInt(partials.size)
                for (p in partials.values.map { it.hex }.sorted()) append(p)
            }.buildHash()
            return partials.mapValues { (_, partial) ->
                MezzeHashBuilder().apply {
                    append(byteArrayOf(HashTags.GROUP_MEMBER))
                    append(groupHash.hex)
                    append(partial.hex)
                }.buildHash()
            }
        }

        fun withIdentity(decl: ParsedDecl, id: Hash?): ParsedDecl = when (decl) {
            is ParsedLetDecl -> decl.copy(contentHash = id)
            is ParsedTypeDecl -> decl.copy(contentHash = id)
            is ParsedAbilityDecl -> decl.copy(contentHash = id)
            is ParsedEffectDecl -> decl.copy(contentHash = id)
            is ParsedPerformerDecl -> decl.copy(contentHash = id)
            is ParsedImplAbilityDecl -> decl.copy(contentHash = id)
            is ParsedTopLevelExpr -> decl.copy(contentHash = id)
            is ParsedUseDecl, is ParsedPubUseDecl -> decl
        }

        /** Strongly connected components, every group after the groups it uses.
         *  Tarjan, iterative, so a long chain cannot overflow the stack. */
        fun recursiveGroups(n: Int, uses: List<java.util.BitSet>): List<List<Int>> {
            val index = IntArray(n) { -1 }
            val low = IntArray(n)
            val onStack = BooleanArray(n)
            val stack = ArrayDeque<Int>()
            val groups = ArrayList<List<Int>>()
            var next = 0
            val succ = uses.map { it.stream().toArray() }

            for (root in 0 until n) {
                if (index[root] != -1) continue
                // Frames of (node, position in its successor list).
                val frames = ArrayDeque<IntArray>()
                fun enter(v: Int) {
                    index[v] = next; low[v] = next; next++
                    stack.addLast(v); onStack[v] = true
                    frames.addLast(intArrayOf(v, 0))
                }
                enter(root)
                while (frames.isNotEmpty()) {
                    val frame = frames.last()
                    val v = frame[0]
                    if (frame[1] < succ[v].size) {
                        val w = succ[v][frame[1]++]
                        if (index[w] == -1) enter(w)
                        else if (onStack[w]) low[v] = minOf(low[v], index[w])
                        continue
                    }
                    frames.removeLast()
                    frames.lastOrNull()?.let { parent -> low[parent[0]] = minOf(low[parent[0]], low[v]) }
                    if (low[v] == index[v]) {
                        val group = ArrayList<Int>()
                        do {
                            val w = stack.removeLast()
                            onStack[w] = false
                            group.add(w)
                        } while (w != v)
                        groups.add(group)
                    }
                }
            }
            return groups
        }
    }
}

/**
 * A declaration's identity: what it IS, not how it reads.
 *
 * Its structure, hashed with every free name replaced by the identity of the
 * declaration that name resolves to. So two declarations share an identity
 * exactly when they are the same text AND every name in them means the same
 * thing — and a change to anything a declaration uses changes the declaration.
 *
 * The identity used to be the text alone, a reference hashed as the name written.
 * `pub let caller = {} -> helper {}` then had ONE identity in every module that
 * wrote it, whatever `helper` meant there; compiled functions are keyed by
 * identity, so one module's `caller` ran another's code.
 *
 * Names stay hashed AS WRITTEN alongside their targets. Mezze is call-by-name
 * (`f { x = .. }`), so parameter, field and constructor names are part of a
 * declaration's interface, and renaming one must change the identity — the
 * opposite of Unison, where positional arguments make bound names scaffolding.
 * Bound locals and type variables are hashed as written too, though renaming
 * them is not an interface change: deciding which names matter is exactly what a
 * normalizer would have to get right every time, and getting it wrong silently
 * collides two declarations. The cost of including them is a cache miss on a
 * rename. (Decision: 2026-08-25.) Resolution is added on top; nothing removed.
 *
 * Mutually recursive declarations cannot each include the other's identity, so
 * a recursive group is hashed together: each member with references inside the
 * group marked rather than resolved, the group as the sorted member hashes, and
 * each member as its place in that group (Unison's scheme). Source order never
 * reaches a hash. The same holds across modules that import each other — see
 * [IdentityGroup].
 */
object DeclIdentity {

    /** Stamp one module that imports no module importing it back. */
    fun stamp(module: ParsedModule, scope: IdentityScope, modulePath: String): ParsedModule =
        IdentityGroup(listOf(module)).stamp(listOf(scope), listOf(modulePath)).single()

    /**
     * What a written value name resolves to in a STAMPED [module] seeing [scope] —
     * the answer its identity was computed from. The typechecker binds names on
     * its own; comparing the two is how a drift between them is caught instead of
     * silently leaving an identity that does not cover what a declaration calls.
     */
    class NameResolver(private val module: ParsedModule, private val scope: IdentityScope) {
        private val local = LocalNames(module.decls, 0)
        private val identities = module.decls.map { identityOfDecl(it) }

        /** The identity [name] means as a free identifier, or null when it means no declaration. */
        fun identifier(qualifier: List<String>?, name: String): Hash? {
            for (kind in LOOKUP_ORDER) {
                if (qualifier == null) local.byName[kind to name]?.let { node ->
                    return identities[node] ?: error("internal: ${module.path} is not stamped")
                }
                when (val r = scope.resolve(kind, qualifier, name)) {
                    is Referent.Known -> return r.hash
                    is Referent.Pending -> error("internal: a name resolver over a module that is still being stamped")
                    null -> {}
                }
            }
            return null
        }
    }

    /**
     * Stamp a declaration the COMPILER writes — a derived impl, a builtin type —
     * as if it stood alone in a module seeing [scope]. Its names resolve the way
     * the module that receives it would resolve them.
     */
    fun <D : ParsedDecl> stampSynthetic(decl: D, scope: IdentityScope, modulePath: String): D {
        val stamped = stamp(ParsedModule(modulePath, listOf(decl)), scope, modulePath).decls.single()
        @Suppress("UNCHECKED_CAST")
        return stamped as D
    }
}

// ----------------------------------------------------------------------------
// A module's own names
// ----------------------------------------------------------------------------

/** What each name means INSIDE a module, as nodes of its group. */
private class LocalNames(decls: List<ParsedDecl>, offset: Int) {
    val byName = HashMap<Pair<RefKind, String>, Int>()
    val providers = HashMap<String, MutableSet<Int>>()

    // First declaration wins; a duplicate is the typechecker's to report.
    private fun name(kind: RefKind, name: String, n: Int) { byName.putIfAbsent(kind to name, n) }
    private fun provide(member: String, n: Int) { providers.getOrPut(member) { sortedSetOf() }.add(n) }

    init {
        decls.forEachIndexed { i, d ->
            val n = offset + i
            when (d) {
                is ParsedLetDecl -> d.pattern.extractBindings().forEach { name(RefKind.VALUE, it, n) }
                is ParsedTypeDecl -> {
                    name(RefKind.TYPE, d.name, n)
                    when (val def = d.definition) {
                        is ParsedVariantDef -> def.constructors.forEach { name(RefKind.CONSTRUCTOR, it.name, n) }
                        is ParsedNewtypeDef -> name(RefKind.CONSTRUCTOR, def.constructor, n)
                        is ParsedRecordDef, is ParsedTypeAliasDef -> {}
                    }
                }
                is ParsedAbilityDecl -> {
                    name(RefKind.ABILITY, d.name, n)
                    d.operations.forEach { provide(it.name, n) }
                }
                is ParsedEffectDecl -> {
                    name(RefKind.EFFECT, d.name, n)
                    d.operations.forEach { provide(it.name, n) }
                }
                is ParsedPerformerDecl -> name(RefKind.PERFORMER, d.performerName, n)
                is ParsedImplAbilityDecl -> d.operations.forEach { provide(it.name, n) }
                is ParsedUseDecl, is ParsedPubUseDecl, is ParsedTopLevelExpr -> {}
            }
        }
    }
}

/** How a reference to a node of the group hashes, decided by the pass. */
private sealed interface Ref {
    data class Known(val hash: Hash) : Ref
    /** In the recursive group being hashed: its content is in the group hash instead. */
    data object InGroup : Ref
}

// ----------------------------------------------------------------------------
// Hashing one declaration
// ----------------------------------------------------------------------------

/**
 * What answers each member name in one module, kept across the walks of one stamp:
 * a name with many providers is asked about once per use, and every use hashes the
 * same list once each provider has its identity.
 */
private class MemberProviders {
    val targets = HashMap<String, Set<Referent>>()

    /** Per name, every provider's identity in order — there once all of them have one. */
    val settled = HashMap<String, List<String>>()
}

/**
 * The local names around the expression being walked: one table, each binder adding its names on the way in and
 * taking them off on the way out. (The names around a lambda copied, plus its own, for every lambda was the square
 * of the nesting: a thousand lambdas, one inside the next, copied half a million names — twice per declaration.)
 */
private class Scope(initial: Set<String>) : AbstractSet<String>() {
    private val count = HashMap<String, Int>()
    init { for (n in initial) add(n) }
    override val size: Int get() = count.size
    override fun iterator(): Iterator<String> = count.keys.iterator()
    override fun contains(element: String): Boolean = count.containsKey(element)
    fun add(n: String) { count.merge(n, 1, Int::plus) }
    fun remove(n: String) { count.compute(n) { _, c -> if (c == null || c <= 1) null else c - 1 } }
    inline fun with(names: Collection<String>, body: () -> Unit) {
        for (n in names) add(n)
        try { body() } finally { for (n in names) remove(n) }
    }
}

private class Walker(
    private val b: MezzeHashBuilder,
    private val local: LocalNames,
    private val scope: IdentityScope,
    private val nodeRef: (Int) -> Ref,
    private val modulePath: String,
    private val members: MemberProviders,
    /** Whether a name's providers, once all identified, are hashed from the list kept; a walk for references asks each. */
    private val settled: Boolean,
    /** How a provider of a member name of the group is referred to: as any other name, unless a walk for references tells the two apart. */
    private val memberRef: (Int) -> Ref = nodeRef,
) {
    /** Type-level names a declaration binds itself: parameters, associated types. */
    private var typeLocals: Set<String> = emptySet()

    fun decl(decl: ParsedDecl) {
        when (decl) {
            is ParsedLetDecl -> {
                b.append(byteArrayOf(HashTags.LET_BINDING))
                b.appendBoolean(decl.visibility == Visibility.PUBLIC)
                optional(decl.typeAnnotation) { type(it) }
                pattern(decl.pattern)
                expr(decl.value, emptySet())
            }
            is ParsedTypeDecl -> {
                b.append(byteArrayOf(HashTags.TYPE_DECLARATION))
                b.append(decl.name)
                names(decl.typeParams)
                typeLocals = decl.typeParams.toSet()
                typeDef(decl.definition)
            }
            is ParsedAbilityDecl -> {
                b.append(byteArrayOf(HashTags.ABILITY_DECLARATION))
                b.append(decl.name)
                names(decl.typeParams)
                optional(decl.receiverTypeParam) { b.append(it) }
                names(decl.associatedTypes)
                typeLocals = (decl.typeParams + listOfNotNull(decl.receiverTypeParam) + decl.associatedTypes).toSet()
                b.appendInt(decl.operations.size)
                for (op in decl.operations.sortedBy { it.name }) {
                    b.append(op.name)
                    type(op.paramType)
                    type(op.returnType)
                    optional(op.effects) { row(it) }
                    constraints(op.abilityConstraints)
                }
            }
            is ParsedEffectDecl -> {
                b.append(byteArrayOf(HashTags.EFFECT_DECLARATION))
                b.append(decl.name)
                names(decl.associatedTypes)
                typeLocals = decl.associatedTypes.toSet()
                b.appendInt(decl.operations.size)
                for (op in decl.operations.sortedBy { it.name }) {
                    b.append(op.name)
                    type(op.paramType)
                    type(op.returnType)
                    b.appendInt(op.effects.size)
                    for (e in op.effects.sorted()) qualifiedRef(RefKind.EFFECT, e)
                    constraints(op.abilityConstraints)
                }
            }
            is ParsedPerformerDecl -> {
                b.append(byteArrayOf(HashTags.IMPL_DECLARATION))
                // `impl Show for X` can parse in performer form; what it implements
                // is an effect or an ability, whichever the name means here.
                val target = decl.effect.qualifier?.segments
                val kind = listOf(RefKind.EFFECT, RefKind.ABILITY).firstOrNull { k ->
                    (target == null && local.byName.containsKey(k to decl.effect.localName)) ||
                        scope.resolve(k, target, decl.effect.localName) != null
                } ?: RefKind.EFFECT
                ref(kind, target, decl.effect.localName)
                b.append(decl.performerName)
                b.appendInt(decl.params.size)
                for (p in decl.params) { b.append(p.name); type(p.type) }
                bindings(decl.associatedTypeBindings)
                // A performer's parameters are in scope in its operations.
                val bound = decl.params.map { it.name }.toSet()
                b.appendInt(decl.operations.size)
                for (op in decl.operations.sortedBy { it.name }) {
                    b.append(op.name)
                    optional(op.paramType) { type(it) }
                    optional(op.returnType) { type(it) }
                    optional(op.effects) { row(it) }
                    constraints(op.abilityConstraints)
                    expr(op.implementation, bound)
                }
            }
            is ParsedImplAbilityDecl -> {
                b.append(byteArrayOf(HashTags.IMPL_ABILITY_DECLARATION))
                when (val target = decl.target) {
                    is ParsedImplTarget.Named -> {
                        b.appendBoolean(false)
                        ref(RefKind.ABILITY, target.ability.qualifier?.segments, target.ability.localName)
                    }
                    is ParsedImplTarget.Inherent -> b.appendBoolean(true)
                }
                names(decl.forallVars)
                typeLocals = decl.forallVars.toSet()
                b.appendInt(decl.abilityTypeArgs.size)
                decl.abilityTypeArgs.forEach { type(it) }
                b.appendInt(decl.targetTypes.size)
                decl.targetTypes.forEach { type(it) }
                bindings(decl.associatedTypeBindings)
                b.appendInt(decl.operations.size)
                for (op in decl.operations.sortedBy { it.name }) {
                    b.append(op.name)
                    optional(op.paramType) { type(it) }
                    optional(op.returnType) { type(it) }
                    constraints(op.abilityConstraints)
                    expr(op.implementation, emptySet())
                }
            }
            is ParsedTopLevelExpr -> {
                b.append(byteArrayOf(HashTags.TOP_LEVEL_EXPRESSION))
                expr(decl.expression, emptySet())
            }
            is ParsedUseDecl, is ParsedPubUseDecl -> b.append(byteArrayOf(0))
        }
    }

    // ---- references --------------------------------------------------------

    /** A written name and what it means. */
    private fun ref(kind: RefKind, qualifier: List<String>?, name: String) {
        b.append(byteArrayOf(HashTags.RESOLVED_REF))
        b.appendInt(kind.ordinal)
        b.append(name)
        optional(qualifier) { b.append(it.joinToString("::")) }
        val own = local.byName[kind to name]?.takeIf { qualifier == null }
        resolution(if (own != null) Referent.Pending(own) else scope.resolve(kind, qualifier, name))
    }

    /**
     * A declaration that already has its identity hashes as that identity —
     * whether it was stamped earlier or moments ago in this same pass, so the
     * answer never depends on which modules happened to be stamped together.
     */
    private fun resolution(target: Referent?) {
        val ref = when (target) {
            is Referent.Known -> Ref.Known(target.hash)
            is Referent.Pending -> nodeRef(target.node)
            // A builtin, a native, or an undefined name: only the name can say.
            null -> { b.append(byteArrayOf(0)); return }
        }
        when (ref) {
            is Ref.Known -> { b.append(byteArrayOf(1)); b.append(ref.hash.hex) }
            Ref.InGroup -> b.append(byteArrayOf(2))
        }
    }

    /** `a::b::Name` written as one string, as rows and constraints carry them. */
    private fun qualifiedRef(kind: RefKind, written: String) {
        val parts = written.split("::")
        ref(kind, parts.dropLast(1).takeIf { it.isNotEmpty() }, parts.last())
    }

    /**
     * An identifier that is not bound locally. Values first; a capitalised
     * name used as a receiver (`Ord.compare`, `Seq.empty`) is an ability, an
     * effect or a type, and is resolved in that order — whichever the module
     * has in scope.
     */
    private fun freeIdentifier(qualifier: List<String>?, name: String) {
        val kind = LOOKUP_ORDER.firstOrNull { k ->
            (qualifier == null && local.byName.containsKey(k to name)) || scope.resolve(k, qualifier, name) != null
        } ?: RefKind.VALUE
        ref(kind, qualifier, name)
    }

    /** `.name` / an unqualified effect operation: everything in scope that can answer it. */
    private fun member(name: String) {
        b.append(byteArrayOf(HashTags.MEMBER_PROVIDERS))
        b.append(name)
        if (settled) members.settled[name]?.let { all ->
            b.appendInt(all.size)
            all.forEach { b.append(it) }
            b.appendInt(0)
            return
        }
        val known = sortedSetOf<String>()
        var inGroup = 0
        val targets = members.targets.getOrPut(name) { (local.providers[name].orEmpty().map { Referent.Pending(it) } + scope.providers(name)).toSet() }
        for (t in targets) {
            val r = when (t) {
                is Referent.Known -> Ref.Known(t.hash)
                is Referent.Pending -> memberRef(t.node)
            }
            when (r) {
                is Ref.Known -> known.add(r.hash.hex)
                Ref.InGroup -> inGroup++
            }
        }
        if (settled && inGroup == 0) members.settled[name] = known.toList()
        b.appendInt(known.size)
        known.forEach { b.append(it) }
        b.appendInt(inGroup)
    }

    // ---- expressions -------------------------------------------------------

    private fun expr(expr: ParsedExpr, bound: Set<String>) {
        when (expr) {
            // A literal past 64 bits hashes its digits too: every such literal has the same placeholder `value`.
            is ParsedIntLit -> { b.append(byteArrayOf(HashTags.INTEGER_LITERAL)); b.appendLong(expr.value); expr.big?.let { b.append(it) } }
            is ParsedNatLit -> { b.append(byteArrayOf(0x01, HashTags.INTEGER_LITERAL)); b.appendLong(expr.value); expr.big?.let { b.append(it) } }
            is ParsedFloatLit -> { b.append(byteArrayOf(HashTags.FLOAT_LITERAL)); b.appendLong(java.lang.Double.doubleToLongBits(expr.value)) }
            is ParsedFracLit -> { b.append(byteArrayOf(0x02, HashTags.FLOAT_LITERAL)); b.appendLong(expr.numerator); b.appendLong(expr.denominator); expr.bigNum?.let { b.append(it) }; expr.bigDen?.let { b.append(it) } }
            is ParsedCharLit -> { b.append(byteArrayOf(0x03, HashTags.STRING_LITERAL)); b.appendInt(expr.value.code) }
            is ParsedStringLit -> {
                b.append(byteArrayOf(HashTags.STRING_LITERAL))
                b.appendInt(expr.parts.size)
                for (part in expr.parts) when (part) {
                    is ParsedStringPart.Literal -> { b.appendBoolean(false); b.append(part.value) }
                    is ParsedStringPart.Interpolation -> { b.appendBoolean(true); expr(part.expr, bound) }
                }
            }
            is ParsedIdentifier -> identifier(expr.qualifier?.segments, expr.localName, bound)
            // A quote IS the code that builds it, and a macro call IS what it
            // expanded to: identity is over what compiles.
            is ParsedQuote -> expr(expr.value, bound)
            is ParsedMacroCall -> when (val code = expr.expansion) {
                is ParsedCode.Expr -> expr(code.expr, bound)
                // A call that could not be expanded is identified as written: the
                // type checker reports why, and that needs the module identified.
                null -> {
                    check(expr.diagnostics.isNotEmpty()) {
                        "${expr.loc}: macro call `${expr.macro.localName}!( … )` reached identity unexpanded; " +
                            "macros are expanded before a module is identified"
                    }
                    b.append(byteArrayOf(HashTags.FUNCTION_CALL, 0x7f))
                    identifier(expr.macro.qualifier?.segments, expr.macro.localName, bound)
                    b.append(expr.input)
                }
                is ParsedCode.Decls -> throw IllegalStateException(
                    "${expr.loc}: macro call `${expr.macro.localName}!( … )` has declarations where an expression stands",
                )
            }
            is ParsedLambda -> {
                b.append(byteArrayOf(HashTags.LAMBDA))
                val params = when (val p = expr.params) {
                    is ParsedLambdaParams.Typed -> {
                        b.appendBoolean(true)
                        b.appendInt(p.fields.size)
                        for (f in p.fields) { b.append(f.name); type(f.type) }
                        p.fields.map { it.name }
                    }
                    is ParsedLambdaParams.Untyped -> {
                        b.appendBoolean(false)
                        names(p.names)
                        b.appendBoolean(p.isOpen)
                        p.names
                    }
                }
                val scope = bound as? Scope ?: Scope(bound)
                scope.with(params) { expr(expr.body, scope) }
            }
            is ParsedFunctionCall -> { b.append(byteArrayOf(HashTags.FUNCTION_CALL)); expr(expr.function, bound); expr(expr.arguments, bound) }
            is ParsedPipe -> { b.append(byteArrayOf(HashTags.PIPE)); expr(expr.left, bound); expr(expr.right, bound) }
            is ParsedPipePlaceholder -> b.append(byteArrayOf(HashTags.PIPE, 0x01))
            is ParsedRecordLit -> {
                b.append(byteArrayOf(HashTags.RECORD))
                b.appendInt(expr.entries.size)
                for (entry in expr.entries) when (entry) {
                    is ParsedRecordEntry.Field -> {
                        b.appendBoolean(false)
                        b.append(entry.name)
                        // `{ x }` is `{ x = x }`: the bare field names a variable.
                        val value = entry.value
                        if (value != null) { b.appendBoolean(true); expr(value, bound) }
                        else { b.appendBoolean(false); identifier(null, entry.name, bound) }
                    }
                    is ParsedRecordEntry.Spread -> { b.appendBoolean(true); expr(entry.expr, bound) }
                }
            }
            is ParsedMemberAccess -> {
                b.append(byteArrayOf(HashTags.FIELD_ACCESS))
                expr(expr.receiver, bound)
                member(expr.member)
            }
            is ParsedVariantConstruct -> {
                b.append(byteArrayOf(HashTags.VARIANT_CONSTRUCTOR))
                qualifiedRef(RefKind.CONSTRUCTOR, expr.constructor)
                optional(expr.value) { expr(it, bound) }
            }
            is ParsedNewtypeConstruct -> {
                b.append(byteArrayOf(HashTags.VARIANT_CONSTRUCTOR, 0x01))
                qualifiedRef(RefKind.TYPE, expr.typeName)
                expr(expr.value, bound)
            }
            is ParsedIf -> { b.append(byteArrayOf(HashTags.IF_ELSE)); expr(expr.condition, bound); expr(expr.thenBranch, bound); expr(expr.elseBranch, bound) }
            is ParsedMatch -> {
                b.append(byteArrayOf(HashTags.MATCH))
                expr(expr.scrutinee, bound)
                b.appendInt(expr.cases.size)
                val scope = bound as? Scope ?: Scope(bound)
                for (c in expr.cases) {
                    val caseNames = c.patterns.flatMap { it.extractBindings() } + c.ifLetBindings.flatMap { it.pattern.extractBindings() }
                    b.appendInt(c.patterns.size)
                    c.patterns.forEach { pattern(it) }
                    scope.with(caseNames) { optional(c.guard) { expr(it, scope) } }
                    // PER-ALTERNATIVE guards are part of the identity: they decide
                    // when an alternative matches, so two arms differing only here
                    // are different code and must not share a hash.
                    b.appendInt(c.altGuards.size)
                    c.altGuards.forEachIndexed { i, g ->
                        // Each guard sees ONLY its own alternative's bindings —
                        // `Red { n } if n > 0 | Pink { n } if n < 5` has two
                        // separate `n`s, so hashing both against the merged set
                        // would make those two guards look interchangeable.
                        scope.with(c.patterns.getOrNull(i)?.extractBindings() ?: emptyList()) { optional(g) { expr(it, scope) } }
                    }
                    b.appendInt(c.ifLetBindings.size)
                    scope.with(caseNames) {
                        for (ilb in c.ifLetBindings) { pattern(ilb.pattern); expr(ilb.expr, scope) }
                        expr(c.body, scope)
                    }
                }
            }
            is ParsedDo -> {
                b.append(byteArrayOf(HashTags.BLOCK))
                b.appendInt(expr.statements.size)
                // A `let` scopes over the statements after it, not over its own value.
                // One set for the block, grown as it goes — what was walked before a name
                // was added is done with the set. A copy per `let` made a long block quadratic.
                val scope = bound as? Scope ?: Scope(bound)
                val added = ArrayList<String>()
                try {
                    for (stmt in expr.statements) when (stmt) {
                        is ParsedStatement.Expr -> { b.appendBoolean(false); expr(stmt.expr, scope) }
                        is ParsedStatement.Let -> {
                            b.appendBoolean(true)
                            pattern(stmt.pattern)
                            optional(stmt.typeAnnotation) { type(it) }
                            expr(stmt.value, scope)
                            for (n in stmt.pattern.extractBindings()) { scope.add(n); added.add(n) }
                        }
                    }
                    expr(expr.result, scope)
                } finally { for (n in added) scope.remove(n) }
            }
            is ParsedSeqLit -> {
                b.append(byteArrayOf(HashTags.ARRAY))
                b.appendInt(expr.elements.size)
                for (elem in expr.elements) when (elem) {
                    is ParsedSeqElement.Regular -> { b.appendBoolean(false); expr(elem.expr, bound) }
                    is ParsedSeqElement.Spread -> { b.appendBoolean(true); expr(elem.expr, bound) }
                }
            }
            is ParsedPerform -> {
                b.append(byteArrayOf(HashTags.PERFORM))
                b.appendInt(expr.handlers.size)
                for (h in expr.handlers) {
                    ref(RefKind.PERFORMER, h.performer.qualifier?.segments, h.performer.localName)
                    optional(h.params) { expr(it, bound) }
                }
                expr(expr.body, bound)
            }
            is ParsedEffectCall -> {
                b.append(byteArrayOf(HashTags.PERFORM, 0x01))
                val q = expr.operation.qualifier?.segments
                if (q != null) {
                    // `Log::info` — the operation of a named effect.
                    ref(RefKind.EFFECT, q.dropLast(1).takeIf { it.isNotEmpty() }, q.last())
                    b.append(expr.operation.localName)
                } else {
                    member(expr.operation.localName)
                }
                expr(expr.arguments, bound)
            }
            is ParsedBinaryOp -> {
                b.append(byteArrayOf(HashTags.FUNCTION_CALL))
                b.append(expr.op.symbol)
                // …AND the providers of the ability method the operator calls, the
                // same way `.method` hashes its own (see `member`).
                //
                // `BinaryOp`'s doc said "the content hasher uses [symbol]
                // (hash-stable)". It IS stable, and it is stable by being wrong: an
                // operator is a call, so `let total = { a: Money, b: Money } -> a + b`
                // depends on `impl NumAdd for Money` exactly as a `.method` call
                // depends on its impl. MEASURED before this: `total` kept hash
                // f6aa0e… across three edits of that impl while its lowered IR blob
                // changed — the blob was REPLACED under the same hash by `mez build`
                // and left STALE by `mez index`, and `edges` grew one CALLS edge per
                // impl version. Local runs looked right because a build re-lowers
                // everything; what breaks is content addressing itself, which is the
                // one thing a hash is for: fetch-by-hash, store dedup, codebase
                // queries.
                //
                // The stability that is lost is the stability of a WRONG answer. The
                // cost is that editing an operator's impl now changes its callers'
                // identities, which is what it should always have done.
                com.mezze.language.ast.OperatorMapping.getBinaryOp(expr.op.symbol)
                    ?.method?.let { member(it) }
                expr(expr.left, bound)
                expr(expr.right, bound)
            }
            is ParsedParens -> expr(expr.expr, bound)
            is ParsedMatchCase -> b.append(byteArrayOf(HashTags.MATCH, 0x01))
            is ParsedIfLetGuard -> { b.append(byteArrayOf(HashTags.IF_ELSE, 0x01)); pattern(expr.pattern); expr(expr.expr, bound) }
            is ParsedTopLevelExpr -> expr(expr.expression, bound)
        }
    }

    private fun identifier(qualifier: List<String>?, name: String, bound: Set<String>) {
        if (qualifier == null && name in bound) {
            b.append(byteArrayOf(HashTags.LOCAL_REF))
            b.append(name)
        } else {
            freeIdentifier(qualifier, name)
        }
    }

    // ---- patterns ----------------------------------------------------------

    private fun pattern(pattern: ParsedPattern) {
        when (pattern) {
            is ParsedVariablePattern -> { b.append(byteArrayOf(HashTags.VARIABLE_PATTERN)); b.append(pattern.name) }
            is ParsedWildcardPattern -> b.append(byteArrayOf(HashTags.WILDCARD_PATTERN))
            is ParsedLiteralPattern -> {
                b.append(byteArrayOf(HashTags.LITERAL_PATTERN))
                when (val v = pattern.value) {
                    is ParsedLiteralValue.IntValue -> { b.append(byteArrayOf(HashTags.INTEGER_LITERAL)); b.appendLong(v.value) }
                    is ParsedLiteralValue.NatValue -> { b.append(byteArrayOf(0x01, HashTags.INTEGER_LITERAL)); b.appendLong(v.value) }
                    is ParsedLiteralValue.FloatValue -> { b.append(byteArrayOf(HashTags.FLOAT_LITERAL)); b.appendLong(java.lang.Double.doubleToLongBits(v.value)) }
                    is ParsedLiteralValue.StringValue -> { b.append(byteArrayOf(HashTags.STRING_LITERAL)); b.append(v.value) }
                    is ParsedLiteralValue.BoolValue -> { b.append(byteArrayOf(HashTags.BOOLEAN_LITERAL)); b.appendBoolean(v.value) }
                }
            }
            is ParsedConstructorPattern -> {
                b.append(byteArrayOf(HashTags.CONSTRUCTOR_PATTERN))
                qualifiedRef(RefKind.CONSTRUCTOR, pattern.constructor)
                optional(pattern.payload) { pattern(it) }
            }
            is ParsedNewtypePattern -> {
                b.append(byteArrayOf(HashTags.CONSTRUCTOR_PATTERN, 0x01))
                qualifiedRef(RefKind.TYPE, pattern.typeName)
                pattern(pattern.inner)
            }
            is ParsedRecordPattern -> {
                b.append(byteArrayOf(HashTags.RECORD_PATTERN))
                b.appendInt(pattern.entries.size)
                for (e in pattern.entries) { b.append(e.name); optional(e.pattern) { pattern(it) } }
                b.appendBoolean(pattern.isOpen)
            }
            is ParsedSeqPattern -> {
                b.append(byteArrayOf(HashTags.SEQ_PATTERN))
                b.appendInt(pattern.elements.size)
                pattern.elements.forEach { pattern(it) }
                optional(pattern.restPattern) { b.append(it) }
                b.appendInt(pattern.suffixCount)
            }
            is ParsedStringInterpPattern -> {
                b.append(byteArrayOf(HashTags.STRING_INTERPOLATION_PATTERN))
                b.appendInt(pattern.parts.size)
                for (part in pattern.parts) when (part) {
                    is ParsedStringPatternPart.Literal -> { b.appendBoolean(false); b.append(part.value) }
                    is ParsedStringPatternPart.Capture -> { b.appendBoolean(true); b.append(part.variableName) }
                }
            }
        }
    }

    // ---- types -------------------------------------------------------------

    private fun isTypeVariable(name: String) = name.startsWith("'") || name in typeLocals

    private fun type(ann: ParsedTypeAnnotation) {
        when (ann) {
            is ParsedNamedType ->
                if (isTypeVariable(ann.name)) { b.append(byteArrayOf(HashTags.TYPE_VAR)); b.append(ann.name) }
                else { b.append(byteArrayOf(HashTags.TYPE_CONSTRUCTOR)); ref(RefKind.TYPE, null, ann.name) }
            is ParsedQualifiedType -> {
                b.append(byteArrayOf(HashTags.TYPE_CONSTRUCTOR))
                ref(RefKind.TYPE, ann.modulePath, ann.typeName)
                b.appendInt(ann.args.size)
                ann.args.forEach { type(it) }
            }
            is ParsedTypeApp -> {
                b.append(byteArrayOf(HashTags.TYPE_CONSTRUCTOR, 0x01))
                if (isTypeVariable(ann.constructor)) b.append(ann.constructor)
                else ref(RefKind.TYPE, null, ann.constructor)
                b.appendInt(ann.args.size)
                ann.args.forEach { type(it) }
            }
            is ParsedRecordType -> {
                b.append(byteArrayOf(HashTags.RECORD_TYPE))
                b.appendInt(ann.entries.size)
                for (f in ann.entries) { b.append(f.name); type(f.type) }
                b.appendBoolean(ann.isOpen)
            }
            is ParsedVariantType -> {
                b.append(byteArrayOf(HashTags.VARIANT_TYPE))
                b.appendInt(ann.constructors.size)
                for (c in ann.constructors.sortedBy { it.name }) { b.append(c.name); optional(c.dataType) { type(it) } }
                b.appendBoolean(ann.isOpen)
            }
            is ParsedFunctionType -> {
                b.append(byteArrayOf(HashTags.FUNCTION_TYPE))
                type(ann.paramType)
                type(ann.returnType)
                optional(ann.effects) { row(it) }
                constraints(ann.abilityConstraints)
            }
            is ParsedSeqType -> { b.append(byteArrayOf(HashTags.SEQ_TYPE)); type(ann.elementType) }
            is ParsedEffectRow -> row(ann)
            is ParsedEffectAnnotation -> effectAnnotation(ann)
        }
    }

    private fun row(row: ParsedEffectRow) {
        b.append(byteArrayOf(HashTags.EFFECT_ROW))
        b.appendInt(row.effects.size)
        for (e in row.effects.sorted()) qualifiedRef(RefKind.EFFECT, e)
        b.appendInt(row.effectAnnotations.size)
        for (ea in row.effectAnnotations.sortedBy { it.name }) effectAnnotation(ea)
        b.appendBoolean(row.isPolymorphic)
        b.appendBoolean(row.isPerformed)
    }

    private fun effectAnnotation(ann: ParsedEffectAnnotation) {
        b.append(byteArrayOf(HashTags.PERFORM, 0x03))
        qualifiedRef(RefKind.EFFECT, ann.name)
        bindings(ann.associatedTypes)
    }

    private fun constraints(constraints: List<ParsedFnAbilityConstraint>) {
        b.appendInt(constraints.size)
        for (c in constraints) {
            b.append(byteArrayOf(HashTags.ABILITY_CONSTRAINT))
            qualifiedRef(RefKind.ABILITY, c.abilityName)
            b.appendInt(c.typeArgs.size)
            c.typeArgs.forEach { type(it) }
            bindings(c.associatedTypeBindings)
        }
    }

    private fun bindings(bindings: Map<String, ParsedTypeAnnotation>) {
        b.appendInt(bindings.size)
        for ((k, v) in bindings.toSortedMap()) { b.append(k); type(v) }
    }

    private fun typeDef(def: ParsedTypeDef) {
        when (def) {
            is ParsedRecordDef -> {
                b.append(byteArrayOf(HashTags.RECORD_TYPE, 0x01))
                b.appendInt(def.fields.size)
                for (f in def.fields) { b.append(f.name); type(f.type) }
                b.appendBoolean(def.isOpen)
            }
            is ParsedVariantDef -> {
                b.append(byteArrayOf(HashTags.VARIANT_TYPE, 0x01))
                b.appendInt(def.constructors.size)
                for (c in def.constructors.sortedBy { it.name }) { b.append(c.name); optional(c.dataType) { type(it) } }
                b.appendBoolean(def.isOpen)
            }
            is ParsedNewtypeDef -> {
                b.append(byteArrayOf(HashTags.NEWTYPE))
                b.append(def.constructor)
                type(def.wrappedType)
                // Nominal: the declaring module is part of what the type IS.
                b.append(modulePath)
            }
            is ParsedTypeAliasDef -> {
                b.append(byteArrayOf(HashTags.TYPE_ALIAS, 0x01))
                type(def.aliasedType)
            }
        }
    }

    // ---- small encoders ----------------------------------------------------

    private fun names(names: List<String>) {
        b.appendInt(names.size)
        names.forEach { b.append(it) }
    }

    private inline fun <T : Any> optional(value: T?, write: (T) -> Unit) {
        if (value == null) b.appendBoolean(false) else { b.appendBoolean(true); write(value) }
    }
}

private val LOOKUP_ORDER = listOf(
    RefKind.VALUE, RefKind.CONSTRUCTOR, RefKind.ABILITY, RefKind.EFFECT, RefKind.TYPE, RefKind.PERFORMER,
)

// ----------------------------------------------------------------------------
// Reading an identity. Every declaration is stamped before anything reads one;
// an unstamped declaration is a pipeline bug, and recomputing a hash from the
// text here is exactly the wrong answer this replaced — so it fails instead.
// ----------------------------------------------------------------------------

private fun unstamped(what: String, loc: Loc): Nothing =
    error("internal: $what at $loc has no identity — its module was never stamped by DeclIdentity")

val ParsedLetDecl.identity: Hash get() = contentHash ?: unstamped("let", loc)
val ParsedTypeDecl.identity: Hash get() = contentHash ?: unstamped("type '$name'", loc)
val ParsedAbilityDecl.identity: Hash get() = contentHash ?: unstamped("ability '$name'", loc)
val ParsedEffectDecl.identity: Hash get() = contentHash ?: unstamped("effect '$name'", loc)
val ParsedPerformerDecl.identity: Hash get() = contentHash ?: unstamped("performer '$performerName'", loc)
val ParsedImplAbilityDecl.identity: Hash get() = contentHash ?: unstamped("impl", loc)
val ParsedTopLevelExpr.identity: Hash get() = contentHash ?: unstamped("top-level expression", loc)

private fun identityOfDecl(d: ParsedDecl): Hash? = when (d) {
    is ParsedLetDecl -> d.contentHash
    is ParsedTypeDecl -> d.contentHash
    is ParsedAbilityDecl -> d.contentHash
    is ParsedEffectDecl -> d.contentHash
    is ParsedPerformerDecl -> d.contentHash
    is ParsedImplAbilityDecl -> d.contentHash
    is ParsedTopLevelExpr -> d.contentHash
    is ParsedUseDecl, is ParsedPubUseDecl -> null
}
