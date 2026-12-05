package com.mezze.language.typechecker.context

import com.mezze.language.parsedast.identity
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.typedast.Hash

class DeclarationRegistry(
    private val typesByName: Map<String, ParsedTypeDecl>,
    private val typesByHash: Map<Hash, ParsedTypeDecl>,
    private val abilitiesByName: Map<String, ParsedAbilityDecl>,
    private val abilitiesByHash: Map<Hash, ParsedAbilityDecl>,
    private val effectsByName: Map<String, ParsedEffectDecl>,
    private val effectsByHash: Map<Hash, ParsedEffectDecl>,
    // #91: name → contentHash for EVERY loaded type (import-scoped + transitive).
    // Used only to STAMP a hash onto a TypeApplication during conversion, never
    // to make a name resolvable — so import-scoping for name references is
    // unchanged, but a cross-module ability-op type can later resolve by hash.
    private val allTypeHashesByName: Map<String, Hash> = emptyMap(),
    /**
     * Bare type names that mean more than one declaration here and that nothing
     * in scope settles: the name → the modules declaring them. Never resolved by
     * name — see [ambiguousType].
     */
    private val ambiguousTypeNames: Map<String, Set<String>> = emptyMap(),
) {
    /** The modules a bare [name] could mean, when it means more than one and none is in scope; else null. */
    fun ambiguousType(name: String): Set<String>? = ambiguousTypeNames[name]

    init {
        // Remember every ability's declared arity while we can see it. A later
        // pass asks `lookupAbility` and gets null — measured — and the tuple
        // reconstruction then fabricates an argument. See [AbilityArityTable].
        AbilityArityTable.rememberAll(abilitiesByName.values)
        AbilityArityTable.rememberAll(abilitiesByHash.values)
    }

    /**
     * Every variant constructor by name, with the type declaring it — including
     * transitive and auto-imported types: a value's type identity flows with it
     * from the declaration, so `NoneFound` in a pattern must find `OptErr` even
     * where `OptErr` was never named. Import controls what can be NAMED, not
     * what values' types ARE.
     *
     * Kept here, built once per registry: it was built by every solver, and a
     * module's checking makes tens of thousands of them.
     */
    val variantConstructorIndex: Map<String, List<Pair<ParsedTypeDecl, com.mezze.language.parsedast.ParsedVariantDef>>> by lazy {
        val index = LinkedHashMap<String, MutableList<Pair<ParsedTypeDecl, com.mezze.language.parsedast.ParsedVariantDef>>>()
        for (typeDecl in allTypeDeclsIncludingTransitive) {
            val definition = typeDecl.definition
            if (definition is com.mezze.language.parsedast.ParsedVariantDef) {
                for (constructor in definition.constructors) {
                    index.getOrPut(constructor.name) { mutableListOf() }.add(typeDecl to definition)
                }
            }
        }
        index
    }

    /**
     * The single declaration-resolution rule: HASH-FIRST, name-only-as-fallback.
     *
     * A hash — when the caller has one — is authoritative identity and decides
     * outright. A NAME is consulted ONLY when no hash is supplied, i.e. at the
     * source-resolution boundary (a `use`d name being resolved to its decl for
     * the first time). This is the one legitimate place a name maps to a decl;
     * it is NOT a dispatch fallback. Every lookup* below delegates here so the
     * rule lives in exactly one spot and cannot drift per decl-kind.
     *
     * The implementation used to read `(hash?.let { byHash[it] }) ?: byName[name]`,
     * which is the rule above for a hash that HITS and its opposite for one that
     * misses: a caller who knew exactly which declaration it wanted, and whose
     * declaration this registry did not have, was handed a different one that
     * happened to share the name. A module declaring `type Option = | Yes, No |`
     * expanded the stdlib's `Option Int` with ITS constructors, the two unified,
     * the program type-checked, and the match died at runtime with "no variant tag
     * matched — typechecker exhaustiveness guarantee violated".
     *
     * A hash that misses means NOT HERE. That is an answer, and callers that can
     * look further afield must do so by hash too.
     */
    private fun <D> resolve(name: String, hash: Hash?, byHash: Map<Hash, D>, byName: Map<String, D>): D? =
        if (hash != null) byHash[hash] else byName[name]

    fun lookupType(name: String, hash: Hash? = null): ParsedTypeDecl? =
        resolve(name, hash, typesByHash, typesByName)

    /**
     * The declaration a type application names: by its identity when it carries one. Its constructor is only
     * what it is CALLED, and this module may declare another type of that name (`type Key = { n: Int }` beside an
     * imported `newtype Key`).
     */
    fun declOf(t: com.mezze.language.ast.MezzeType.TypeApplication): ParsedTypeDecl? =
        lookupType(t.constructor, (t.identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash)

    /**
     * [declOf] for a type named [name] with [identity], looking past this registry into the checker's module
     * cache — which is keyed by name, so its answer must agree with the identity, and with none it must be the
     * only declaration of that name here.
     */
    fun declOfWide(name: String, identity: com.mezze.language.ast.TypeIdentity): ParsedTypeDecl? {
        val hash = (identity as? com.mezze.language.ast.TypeIdentity.Declared)?.hash
        return lookupType(name, hash)
            ?: com.mezze.language.typechecker.ModuleResolver.lookupTypeDeclaration(name)?.takeIf { d ->
                if (hash == null) ambiguousType(name) == null else d.identity == hash
            }
    }

    /** The content hash for a type by name, consulting local + imported +
     *  transitive types. For hash-stamping only (see [allTypeHashesByName]). */
    fun typeHashFor(name: String): Hash? =
        typesByName[name]?.contentHash ?: allTypeHashesByName[name]

    fun lookupAbility(name: String, hash: Hash? = null): ParsedAbilityDecl? =
        resolve(name, hash, abilitiesByHash, abilitiesByName)

    fun lookupEffect(name: String, hash: Hash? = null): ParsedEffectDecl? =
        resolve(name, hash, effectsByHash, effectsByName)

    /** Content hash for an ability by name (check-time replacement for the
     *  generated WellKnownHashConstants.resolveAbilityHash). Same pure value:
     *  `decl.identity`. */
    fun resolveAbilityHash(name: String): Hash? =
        lookupAbility(name)?.let { it.identity }

    /** Content hash for an effect by name (check-time replacement for the
     *  generated WellKnownHashConstants.resolveEffectHash). */
    fun resolveEffectHash(name: String): Hash? =
        lookupEffect(name)?.let { it.identity }

    /**
     * Names as this module resolves them, for stamping an impl the compiler
     * generates here (a derived `Eq`, a codec): abilities, effects and types in
     * scope, by identity.
     */
    fun identityScope(): com.mezze.language.parsedast.IdentityScope = object : com.mezze.language.parsedast.IdentityScope {
        override fun resolve(
            kind: com.mezze.language.parsedast.RefKind, qualifier: List<String>?, name: String,
        ): com.mezze.language.parsedast.Referent? {
            if (qualifier != null) return null
            val id = when (kind) {
                com.mezze.language.parsedast.RefKind.ABILITY -> lookupAbility(name)?.identity
                com.mezze.language.parsedast.RefKind.EFFECT -> lookupEffect(name)?.identity
                com.mezze.language.parsedast.RefKind.TYPE -> lookupType(name)?.identity ?: typeHashFor(name)
                com.mezze.language.parsedast.RefKind.CONSTRUCTOR -> typesByName.values.firstOrNull { t ->
                    (t.definition as? com.mezze.language.parsedast.ParsedVariantDef)?.constructors?.any { it.name == name } == true
                }?.identity
                com.mezze.language.parsedast.RefKind.VALUE, com.mezze.language.parsedast.RefKind.PERFORMER -> null
            }
            return id?.let { com.mezze.language.parsedast.Referent.Known(it) }
        }
        override fun providers(name: String): Set<com.mezze.language.parsedast.Referent> = emptySet()
    }

    val typeNames: Set<String> get() = typesByName.keys
    val abilityNames: Set<String> get() = abilitiesByName.keys
    val effectNames: Set<String> get() = effectsByName.keys

    val allTypeDecls: Collection<ParsedTypeDecl> get() = typesByName.values
    val allAbilityDecls: Collection<ParsedAbilityDecl> get() = abilitiesByName.values
    val allEffectDecls: Collection<ParsedEffectDecl> get() = effectsByName.values

    /**
     * Every loaded type decl — import-scoped names PLUS transitive types
     * reachable via hash (auto-imported through a returned/parameter type
     * without an explicit `use`). Used when a constructor name in a pattern
     * needs to resolve to its declaring type even though the alias isn't
     * imported at this call site: the value's type identity flows with it,
     * so `NoneFound` in `match lookup{} is Some { val = NoneFound }` should
     * find `OptErr` even without `use opt_err::{OptErr}`.
     */
    val allTypeDeclsIncludingTransitive: Collection<ParsedTypeDecl> get() =
        (typesByName.values.asSequence() + typesByHash.values.asSequence())
            .distinctBy { it.contentHash ?: it.name }
            .toList()

    // Expose string-keyed maps for callers that still need them directly
    val typeDeclarations: Map<String, ParsedTypeDecl> get() = typesByName
    val abilityDeclarations: Map<String, ParsedAbilityDecl> get() = abilitiesByName
    val effectDeclarations: Map<String, ParsedEffectDecl> get() = effectsByName

    companion object {
        val EMPTY = DeclarationRegistry(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())

        fun from(
            typeDecls: Map<String, ParsedTypeDecl>,
            abilityDecls: Map<String, ParsedAbilityDecl>,
            effectDecls: Map<String, ParsedEffectDecl>,
            // #91: extra type decls folded into typesByHash ONLY (not
            // typesByName). Lets a hash-tagged TypeApplication for a
            // cross-module type resolve by hash without making that type's name
            // resolvable (keeps import-scoping + avoids name collisions).
            hashOnlyTypeDecls: Collection<ParsedTypeDecl> = emptyList(),
            // A type's hash under its MODULE-QUALIFIED spelling, `std::syntax::Expr`.
            // `let s: std::syntax::Expr = …` converted to a TypeApplication whose
            // constructor was that whole string and whose hash was null, because no
            // resolver knew a qualified name — so it unified only with itself and
            // every value of the type was rejected against it, while the same line
            // under `use std::syntax::{ Expr }` passed.
            //
            // Keyed by spelling rather than resolved to the bare name on purpose:
            // the bare name would discard the qualifier, which is the one thing the
            // author wrote to disambiguate, and `allTypeHashesByName` holds one
            // entry per bare name across every loaded module. With the hash
            // stamped, `lookupType` finds the declaration BY HASH and
            // `unifyTypeApplications` relates the two spellings through
            // `sameDeclaredIdentity` — the same mechanism that already makes a
            // renamed import unify with its declaration.
            qualifiedTypeHashes: Map<String, Hash> = emptyMap(),
            ambiguousTypeNames: Map<String, Set<String>> = emptyMap(),
            // Abilities and effects reachable by identity only: those of the loaded
            // modules whose bare name means more than one declaration.
            hashOnlyAbilityDecls: Collection<ParsedAbilityDecl> = emptyList(),
            hashOnlyEffectDecls: Collection<ParsedEffectDecl> = emptyList(),
        ): DeclarationRegistry {
            // Every type decl arrives stamped (DeclIdentity), so every MezzeType
            // built from a registry decl carries a real nominal identity (Declared).
            val typeDeclsStamped = typeDecls
            val byHash = LinkedHashMap<Hash, ParsedTypeDecl>()
            val hashByName = LinkedHashMap<String, Hash>()
            // A bare name stamps a hash only when it means ONE declaration: two
            // loaded modules may each declare `Widget`, and which of them a loop
            // over the loaded modules met last is not an answer.
            val transitiveNames = HashMap<String, Hash?>()
            for (d in hashOnlyTypeDecls) d.contentHash?.let { h ->
                byHash[h] = d
                transitiveNames.merge(d.name, h) { a, b -> if (a == b) a else null }
            }
            for ((name, h) in transitiveNames) if (h != null && name !in ambiguousTypeNames) hashByName[name] = h
            // Locally-declared / imported types win over transitive ones on hash
            // collision (same hash = same type, so order is immaterial, but keep
            // it deterministic).
            for (d in typeDeclsStamped.values) d.contentHash?.let { byHash[it] = d; hashByName[d.name] = it }
            // A qualified key contains "::" and so can never collide with a bare
            // name; added last, and only ever ADDING resolvable spellings.
            hashByName.putAll(qualifiedTypeHashes)
            return DeclarationRegistry(
                typesByName = typeDeclsStamped,
                typesByHash = byHash,
                abilitiesByName = abilityDecls,
                abilitiesByHash = (hashOnlyAbilityDecls.asSequence() + abilityDecls.values.asSequence()).mapNotNull { d -> d.contentHash?.let { h -> h to d } }.toMap(),
                effectsByName = effectDecls,
                effectsByHash = (hashOnlyEffectDecls.asSequence() + effectDecls.values.asSequence()).mapNotNull { d -> d.contentHash?.let { h -> h to d } }.toMap(),
                allTypeHashesByName = hashByName,
                ambiguousTypeNames = ambiguousTypeNames.filterKeys { it !in typeDeclsStamped },
            )
        }
    }
}
