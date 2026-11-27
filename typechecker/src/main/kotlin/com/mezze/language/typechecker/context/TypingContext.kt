package com.mezze.language.typechecker.context

import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeVar
import com.mezze.language.parsedast.ParsedFnAbilityConstraint
import com.mezze.language.parsedast.ParsedNamedType
import com.mezze.language.parsedast.ParsedTypeAnnotation
import com.mezze.language.typedast.Hash

data class TypingContext(
    private val bindings: Map<BindingKey, Binding>,
    private val abilityImpls: Map<Hash, AbilityImplInfo> = emptyMap(),
    private val abilityImplsByName: Map<String?, List<Hash>> = emptyMap(),
    private val abilityImplsByAbilityHash: Map<Hash, List<Hash>> = emptyMap(),
    private val abilityOperationTypes: Map<String, MezzeType> = emptyMap(),  // abilityName -> RecordType of operations
    private val abilityOperationTypesByHash: Map<Hash, MezzeType> = emptyMap(),  // abilityDeclHash -> RecordType of operations
    private val effectOperationTypes: Map<String, MezzeType> = emptyMap(),   // effectName -> RecordType of operations
    private val effectOperationTypesByHash: Map<Hash, MezzeType> = emptyMap(),   // effectDeclHash -> RecordType of operations
    private val performerAssociatedTypes: Map<Hash, PerformerTypeInfo> = emptyMap(),  // contentHash -> associated types
    private val performerAssociatedTypesByName: Map<String, List<Hash>> = emptyMap(),  // performerName -> [contentHash] index
    private val anonymousImplMethods: Map<String, InherentMethodInfo> = emptyMap(),
    private val anonymousImplMethodsByType: Map<String, List<String>> = emptyMap(),
    private val anonymousImplMethodsByHash: Map<Hash, InherentMethodInfo> = emptyMap(),
    /**
     * [anonymousImplMethods] by method name, kept up to date as methods are
     * added: scanning every method of every import on each method call cost a
     * tenth of all checking.
     */
    private val anonymousImplMethodsByName: Map<String, List<InherentMethodInfo>> = emptyMap(),
    val parent: TypingContext? = null,
    /**
     * The bindings of [bindings] that have free type variables, with them —
     * kept as bindings are added, because generalization asks for the
     * context's free variables at every `let`, and almost no binding has any:
     * collecting them from every binding, imports included, made checking a
     * module quadratic in its size. An entry counts only while it is still what
     * its key looks up to (a later binding of the key may have no free vars).
     */
    private val openBindings: Map<BindingKey, OpenBinding> = openOf(bindings),
) {
    /** A binding with free type variables, and those variables. */
    data class OpenBinding(val binding: Binding, val freeVars: Set<TypeVar>)

    /**
     * The type variables free in this context: in any binding a lookup finds,
     * minus a polymorphic binding's quantified ones — skipping [exclude].
     */
    fun freeTypeVars(exclude: Set<BindingKey> = emptySet()): Set<TypeVar> {
        val out = HashSet<TypeVar>()
        var level: TypingContext? = this
        while (level != null) {
            for ((key, open) in level.openBindings) {
                if (key in exclude) continue
                if ((lookup(key) as? LookupResult.Found)?.binding !== open.binding) continue
                out.addAll(open.freeVars)
            }
            level = level.parent
        }
        return out
    }

    sealed class LookupResult {
        data class Found(val binding: Binding) : LookupResult()
        data class NotFound(val key: BindingKey) : LookupResult() {
            val displayName: String get() = if (key.qualifier != null) "${key.qualifier}.${key.localName}" else key.localName
        }
    }

    sealed class Binding {
        data class Monomorphic(
            val type: MezzeType,
            val sourceModule: String? = null,
            val contentHash: Hash? = null,
            /** Record rows of [type] that are the enclosing function's: a reference shares them, where it copies any other. */
            val enclosingRows: Set<com.mezze.language.ast.RowVar> = emptySet(),
        ) : Binding()

        data class Polymorphic(
            val scheme: TypeScheme,
            val sourceModule: String? = null,
            val contentHash: Hash? = null
        ) : Binding()
    }

    data class AbilityImplInfo(
        val abilityName: String?,  // null for inherent impls — for error messages and fallback
        val abilityDeclHash: Hash? = null,
        val targetTypes: List<String>,
        // The same targets by IDENTITY, resolved in the module that wrote the
        // impl and carried on the declaration. `targetTypes` is the SPELLING,
        // and a `use … as` alias means nothing to an importer — see
        // ParsedImplAbilityDecl.targetTypeHashes.
        val targetTypeHashes: List<Hash?> = emptyList(),
        val targetTypeAnnotations: List<ParsedTypeAnnotation>? = null,
        val associatedTypeBindings: Map<String, ParsedTypeAnnotation> = emptyMap(),
        val sourceModule: String? = null,
        val contentHash: Hash,
        val typeVars: Set<String> = emptySet(),
        val operationConstraints: List<ParsedFnAbilityConstraint> = emptyList(),
        /**
         * True when the COMPILER wrote this instance, false when the author did.
         *
         * Carried because downstream has to answer "whose instance is this" and
         * cannot re-derive it: a hash container's structural bucketing already IS
         * the derived equality, so the element's own `hash`/`eq` need threading to
         * it only when the author wrote them.
         */
        val derived: Boolean = false
    )

    data class PerformerTypeInfo(
        val performerName: String,
        val effectName: String,
        val associatedTypes: MezzeType,
        val performerFields: MezzeType? = null,
        val suspensionType: MezzeType? = null,
        val contentHash: Hash? = null,
        /**
         * The performer declares `initialize_scope`, so its ops read a `scope`
         * that `finalize_scope` tears down when the perform block exits.
         *
         * Carried here because a `perform` site has to know it: a handler-bound
         * function that escapes such a block can still run its ops afterwards,
         * against a finalized scope — measured as a use-after-close, see C7.
         */
        val isScoped: Boolean = false
    )

    data class InherentMethodInfo(
        val targetTypeName: String,     // e.g., "Int" — for error messages and fallback
        val methodName: String,         // e.g., "to_float"
        val methodType: MezzeType,
        val implContentHash: Hash,
        val sourceModule: String? = null,
        val targetTypeHash: Hash? = null,
        /** The impl's target as a type — what a receiver's constructor is compared
         *  against. Null only for a target that does not convert. */
        val targetType: MezzeType? = null,
        val implStartLine: Int = 0,
        val implStartCol: Int = 0,
        val implSourceFile: String = "",
        val isImported: Boolean = false,
        /** This module's own operation whose body has been solved: [methodType] is its finished type, and each use takes a copy of it. */
        val generalized: Boolean = false,
    )

    /** The inherent methods by their operation's identity, which does not say whose it is: also answered by impl and name. */
    internal abstract class ImplMethodSource : DeferredMap.Source<Hash, InherentMethodInfo>() {
        /** What the merged map holds for [key], the identity of the operation [name] of the impl [implHash]. */
        abstract fun of(implHash: Hash, name: String, key: Hash): InherentMethodInfo?
    }

    /** The maps of this level that a module's imports are merged into, each seen through [DeferredMap.Source]s. */
    internal interface ImportSources {
        fun bindings(base: Map<BindingKey, Binding>): DeferredMap.Source<BindingKey, Binding>
        fun abilityImpls(base: Map<Hash, AbilityImplInfo>): DeferredMap.Source<Hash, AbilityImplInfo>
        fun abilityImplsByName(base: Map<String?, List<Hash>>): DeferredMap.Source<String?, List<Hash>>
        fun abilityImplsByAbilityHash(base: Map<Hash, List<Hash>>): DeferredMap.Source<Hash, List<Hash>>
        fun abilityOperationTypes(base: Map<String, MezzeType>): DeferredMap.Source<String, MezzeType>
        fun abilityOperationTypesByHash(base: Map<Hash, MezzeType>): DeferredMap.Source<Hash, MezzeType>
        fun effectOperationTypes(base: Map<String, MezzeType>): DeferredMap.Source<String, MezzeType>
        fun effectOperationTypesByHash(base: Map<Hash, MezzeType>): DeferredMap.Source<Hash, MezzeType>
        fun inherentMethods(base: Map<String, InherentMethodInfo>): DeferredMap.Source<String, InherentMethodInfo>
        fun inherentMethodsByType(base: Map<String, List<String>>): DeferredMap.Source<String, List<String>>
        fun inherentMethodsByHash(base: Map<Hash, InherentMethodInfo>): ImplMethodSource
        fun inherentMethodsByName(base: Map<String, List<InherentMethodInfo>>): DeferredMap.Source<String, List<InherentMethodInfo>>
    }

    /**
     * This context with a module's imports merged in, none computed until asked
     * for: what merging them one by one gives, read through [sources].
     */
    internal fun deferring(sources: ImportSources): TypingContext = copy(
        bindings = DeferredMap(sources.bindings(bindings)),
        abilityImpls = DeferredMap(sources.abilityImpls(abilityImpls)),
        abilityImplsByName = DeferredMap(sources.abilityImplsByName(abilityImplsByName)),
        abilityImplsByAbilityHash = DeferredMap(sources.abilityImplsByAbilityHash(abilityImplsByAbilityHash)),
        abilityOperationTypes = DeferredMap(sources.abilityOperationTypes(abilityOperationTypes)),
        abilityOperationTypesByHash = DeferredMap(sources.abilityOperationTypesByHash(abilityOperationTypesByHash)),
        effectOperationTypes = DeferredMap(sources.effectOperationTypes(effectOperationTypes)),
        effectOperationTypesByHash = DeferredMap(sources.effectOperationTypesByHash(effectOperationTypesByHash)),
        anonymousImplMethods = DeferredMap(sources.inherentMethods(anonymousImplMethods)),
        anonymousImplMethodsByType = DeferredMap(sources.inherentMethodsByType(anonymousImplMethodsByType)),
        anonymousImplMethodsByHash = DeferredMap(sources.inherentMethodsByHash(anonymousImplMethodsByHash)),
        anonymousImplMethodsByName = DeferredMap(sources.inherentMethodsByName(anonymousImplMethodsByName)),
    )

    /** This level's maps, by name: for comparing two contexts. */
    internal fun levelMaps(): List<Pair<String, Map<*, *>>> = listOf(
        "bindings" to bindings, "abilityImpls" to abilityImpls, "abilityImplsByName" to abilityImplsByName,
        "abilityImplsByAbilityHash" to abilityImplsByAbilityHash, "abilityOperationTypes" to abilityOperationTypes,
        "abilityOperationTypesByHash" to abilityOperationTypesByHash, "effectOperationTypes" to effectOperationTypes,
        "effectOperationTypesByHash" to effectOperationTypesByHash,
        "performerAssociatedTypes" to performerAssociatedTypes, "performerAssociatedTypesByName" to performerAssociatedTypesByName,
        "anonymousImplMethods" to anonymousImplMethods, "anonymousImplMethodsByType" to anonymousImplMethodsByType,
        "anonymousImplMethodsByHash" to anonymousImplMethodsByHash, "anonymousImplMethodsByName" to anonymousImplMethodsByName,
        "openBindings" to openBindings,
    )

    fun lookup(key: BindingKey): LookupResult {
        val localBinding = bindings[key]
        return when {
            localBinding != null -> LookupResult.Found(localBinding)
            parent != null -> parent.lookup(key)
            else -> LookupResult.NotFound(key)
        }
    }

    fun lookup(name: String): LookupResult = lookup(BindingKey.unqualified(name))

    fun extend(key: BindingKey, binding: Binding): TypingContext {
        val open = openBinding(binding)
        return copy(
            bindings = bindings.with(key, binding),
            openBindings = if (open != null) openBindings.with(key, open) else openBindings,
        )
    }

    fun extend(name: String, binding: Binding): TypingContext {
        return extend(BindingKey.unqualified(name), binding)
    }

    fun extendMono(key: BindingKey, type: MezzeType, sourceModule: String? = null, contentHash: Hash? = null): TypingContext {
        return extend(key, Binding.Monomorphic(type, sourceModule, contentHash))
    }

    fun extendMono(name: String, type: MezzeType, sourceModule: String? = null, contentHash: Hash? = null): TypingContext {
        return extendMono(BindingKey.unqualified(name), type, sourceModule, contentHash)
    }

    fun extendPoly(key: BindingKey, scheme: TypeScheme, sourceModule: String? = null, contentHash: Hash? = null): TypingContext {
        return extend(key, Binding.Polymorphic(scheme, sourceModule, contentHash))
    }

    fun extendPoly(name: String, scheme: TypeScheme, sourceModule: String? = null, contentHash: Hash? = null): TypingContext {
        return extendPoly(BindingKey.unqualified(name), scheme, sourceModule, contentHash)
    }

    fun extendAll(newBindings: Map<BindingKey, Binding>): TypingContext {
        var open = openBindings
        for ((key, binding) in newBindings) openBinding(binding)?.let { open = open.with(key, it) }
        var all = bindings
        if (all is DeferredMap) for ((key, binding) in newBindings) all = all.with(key, binding)
        else all = com.mezze.language.ast.solving.PersistentHashMap.of(bindings).plusAll(newBindings)
        return copy(bindings = all, openBindings = open)
    }

    /**
     * #224/asymmetry: union extra operation constraints into an already-registered
     * ability impl, keyed by its content hash. Used to fold body-inferred
     * preconditions (`impl Ord 'a for Wrap 'a where { lt = {…} -> it.v < r.v }`
     * infers `with Ord 'a`) into the impl AFTER the context was frozen in
     * ContextBuilder — an impl operation is just a function, so its body's
     * residual ability obligations on the impl's type params must become
     * preconditions of the impl, exactly as a top-level fn records them in its
     * signature. Only the `AbilityImplInfo` value is replaced; the name/hash
     * indices are untouched (the key already exists), so this can't duplicate
     * the impl. A no-op when `extra` is empty or the impl isn't local.
     */
    fun withUpdatedImplConstraints(key: Hash, extra: List<ParsedFnAbilityConstraint>): TypingContext {
        if (extra.isEmpty()) return this
        val existing = abilityImpls[key] ?: return this
        val merged = mergeOperationConstraints(existing.operationConstraints, extra)
        if (merged.size == existing.operationConstraints.size) return this
        return copy(abilityImpls = abilityImpls.with(key, existing.copy(operationConstraints = merged)))
    }

    private fun mergeOperationConstraints(
        explicit: List<ParsedFnAbilityConstraint>,
        inferred: List<ParsedFnAbilityConstraint>
    ): List<ParsedFnAbilityConstraint> {
        // Key by (abilityName, tick-normalized type-arg names). Inference only ADDS
        // requirements; an explicit `with` is never dropped, and an inferred one
        // equal to an explicit one is deduped (the recursive check is idempotent
        // anyway, so a missed dedup is at worst redundant, never unsound).
        fun key(c: ParsedFnAbilityConstraint): String {
            val args = c.typeArgs.joinToString(",") { arg ->
                (arg as? ParsedNamedType)?.name?.removePrefix("'") ?: arg.toString()
            }
            return "${c.abilityName}(${args})"
        }
        val seen = explicit.map { key(it) }.toMutableSet()
        val result = explicit.toMutableList()
        for (c in inferred) {
            if (seen.add(key(c))) result.add(c)
        }
        return result
    }

    fun extendWithImpl(key: Hash, implInfo: AbilityImplInfo): TypingContext {
        val existingHashes = abilityImplsByName[implInfo.abilityName] ?: emptyList()
        val newImplsByName = abilityImplsByName.with(implInfo.abilityName, (existingHashes + key))

        val newImplsByAbilityHash = if (implInfo.abilityDeclHash != null) {
            val existingByHash = abilityImplsByAbilityHash[implInfo.abilityDeclHash] ?: emptyList()
            abilityImplsByAbilityHash.with(implInfo.abilityDeclHash, (existingByHash + key))
        } else {
            abilityImplsByAbilityHash
        }

        return copy(
            abilityImpls = abilityImpls.with(key, implInfo),
            abilityImplsByName = newImplsByName,
            abilityImplsByAbilityHash = newImplsByAbilityHash
        )
    }

    fun getAbilityImpl(contentHash: Hash): AbilityImplInfo? {
        return abilityImpls[contentHash] ?: parent?.getAbilityImpl(contentHash)
    }

    fun getAbilityImpls(abilityName: String): List<AbilityImplInfo> {
        val localHashes = abilityImplsByName[abilityName] ?: emptyList()
        val localImpls = localHashes.mapNotNull { abilityImpls[it] }
        val parentImpls = parent?.getAbilityImpls(abilityName) ?: emptyList()
        return localImpls + parentImpls
    }

    fun getAbilityImplsByDeclHash(abilityDeclHash: Hash): List<AbilityImplInfo> {
        val localHashes = abilityImplsByAbilityHash[abilityDeclHash] ?: emptyList()
        val localImpls = localHashes.mapNotNull { abilityImpls[it] }
        val parentImpls = parent?.getAbilityImplsByDeclHash(abilityDeclHash) ?: emptyList()
        return localImpls + parentImpls
    }

    fun getAllAbilityImpls(): Map<Hash, AbilityImplInfo> {
        if (abilityImpls is DeferredMap) return ImplsInScope()
        val parentImpls = parent?.getAllAbilityImpls() ?: emptyMap()
        return parentImpls + abilityImpls
    }

    /** [getAllAbilityImpls] over deferred imports: one impl is looked up, and only walking them computes them all. */
    private inner class ImplsInScope : AbstractMap<Hash, AbilityImplInfo>() {
        private val whole: Map<Hash, AbilityImplInfo> by lazy { (parent?.getAllAbilityImpls() ?: emptyMap()) + abilityImpls }
        override fun get(key: Hash): AbilityImplInfo? = getAbilityImpl(key)
        override fun containsKey(key: Hash): Boolean = getAbilityImpl(key) != null
        override val size: Int get() = whole.size
        override val entries: Set<Map.Entry<Hash, AbilityImplInfo>> get() = whole.entries
    }

    fun getAbilityOperationType(abilityName: String): MezzeType? =
        abilityOperationTypes[abilityName] ?: parent?.getAbilityOperationType(abilityName)

    fun getAbilityOperationTypeByHash(abilityDeclHash: Hash): MezzeType? =
        abilityOperationTypesByHash[abilityDeclHash] ?: parent?.getAbilityOperationTypeByHash(abilityDeclHash)

    fun getEffectOperationType(effectName: String): MezzeType? =
        effectOperationTypes[effectName] ?: parent?.getEffectOperationType(effectName)

    fun extendWithAbilityOperationType(abilityName: String, operationType: MezzeType, abilityDeclHash: Hash? = null): TypingContext {
        val newHashIndex = if (abilityDeclHash != null) {
            abilityOperationTypesByHash.with(abilityDeclHash, operationType)
        } else {
            abilityOperationTypesByHash
        }
        return copy(
            abilityOperationTypes = abilityOperationTypes.with(abilityName, operationType),
            abilityOperationTypesByHash = newHashIndex
        )
    }

    fun findAbilitiesByMethodName(methodName: String): List<Pair<String, MezzeType>> {
        val results = mutableListOf<Pair<String, MezzeType>>()
        for ((abilityName, operationType) in abilityOperationTypes) {
            if (operationType is MezzeType.RecordType) {
                val methodType = operationType.fields[methodName]
                if (methodType != null) {
                    results.add(abilityName to methodType)
                }
            }
        }
        parent?.findAbilitiesByMethodName(methodName)?.let { results.addAll(it) }
        return results.distinctBy { it.first }
    }

    fun extendWithEffectOperationType(effectName: String, operationType: MezzeType, effectDeclHash: Hash? = null): TypingContext {
        val newHashIndex = if (effectDeclHash != null) {
            effectOperationTypesByHash.with(effectDeclHash, operationType)
        } else {
            effectOperationTypesByHash
        }
        return copy(
            effectOperationTypes = effectOperationTypes.with(effectName, operationType),
            effectOperationTypesByHash = newHashIndex
        )
    }

    fun findAnonymousMethod(typeName: String, methodName: String): InherentMethodInfo? {
        // Direct plain-name key (builtins / hashless), then fall back to a by-name
        // scan — entries whose target type has a content hash are stored under a
        // hash-qualified key (see extendWithAnonymousMethod), so the plain key
        // misses them. The scan matches on the info's targetTypeName + methodName.
        anonymousImplMethods["$typeName::$methodName"]?.let { return it }
        anonymousImplMethods.values.firstOrNull {
            it.targetTypeName == typeName && it.methodName == methodName
        }?.let { return it }
        return parent?.findAnonymousMethod(typeName, methodName)
    }

    /** The method [methodName] of the impl [implHash] itself — an impl's OWN
     *  signature, by the impl's identity. Keyed by the target type instead, two
     *  impls of one constructor (`impl Box Int`, `impl Box Str`; two providers'
     *  `impl Result <Lang> IErr`) shared a key and one impl was checked against
     *  the other's signature. */
    fun findMethodOfImpl(implHash: Hash, methodName: String): InherentMethodInfo? {
        val key = Hash.computeOpHash(implHash, methodName)
        val own = anonymousImplMethodsByHash
        val found = if (own is DeferredMap) own.added[key] ?: (own.imports as ImplMethodSource).of(implHash, methodName, key) else own[key]
        return found ?: parent?.findMethodOfImpl(implHash, methodName)
    }

    fun findAnonymousMethodsByName(methodName: String): List<InherentMethodInfo> {
        val own = anonymousImplMethodsByName[methodName].orEmpty()
        val inherited = parent?.findAnonymousMethodsByName(methodName).orEmpty()
        return if (inherited.isEmpty()) own else own + inherited
    }

    fun extendWithAnonymousMethod(info: InherentMethodInfo): TypingContext {
        // Hash-qualify the registry key when the target type has a content hash, so
        // two same-named types from different modules keep DISTINCT entries instead
        // of one overwriting the other (last-writer-wins → silent mis-dispatch).
        // Builtins with no decl hash keep the plain-name key. Readers: by-name scans
        // (findAnonymousMethodsByName / findAnonymousMethod fallback) match on the
        // info's fields regardless of key. See project_classparam_runtime_dispatch_tuple.
        //
        // BUG 1: this key used to carry the mangled `targetTypeName` alongside the
        // hash, because for a TYPE-APPLICATION target the hash was the
        // CONSTRUCTOR's — identical across `impl Result PyForeign` and
        // `impl Result JsForeign`, so hash-alone collided and dropped one impl
        // (two polyglot providers in one module → a pure-Py chain lost its
        // `as_float` candidate). The target hash is now the APPLIED hash
        // (`appliedHashOf`: constructor ⊕ argument identities), which is distinct
        // per full type application on its own — so the name is gone from the key
        // and dispatch is keyed on structure end to end.
        // Keyed by the IMPL, which is what is unique: two impls of one
        // constructor share a target hash (`impl Box Int`, `impl Box Str` — a
        // record alias's applied target expands to the record), and the second
        // overwrote the first. Lookups by target scan the infos' own fields.
        val key = "${info.implContentHash.hex}::${info.methodName}"
        val existingMethods = anonymousImplMethodsByType[info.targetTypeName] ?: emptyList()
        val newHashIndex =
            anonymousImplMethodsByHash.with(Hash.computeOpHash(info.implContentHash, info.methodName), info)
        return copy(
            anonymousImplMethods = anonymousImplMethods.with(key, info),
            anonymousImplMethodsByName = anonymousImplMethodsByName.with(
                info.methodName,
                // A method re-added under the same key replaces its earlier entry.
                anonymousImplMethodsByName[info.methodName].orEmpty().filterNot { anonymousImplMethods[key] === it } + info,
            ),
            anonymousImplMethodsByType = anonymousImplMethodsByType.with(info.targetTypeName, (existingMethods + info.methodName)),
            anonymousImplMethodsByHash = newHashIndex
        )
    }

    fun getPerformerTypeInfosByName(performerName: String): List<PerformerTypeInfo> {
        val localHashes = performerAssociatedTypesByName[performerName] ?: emptyList()
        val localInfos = localHashes.mapNotNull { performerAssociatedTypes[it] }
        val parentInfos = parent?.getPerformerTypeInfosByName(performerName) ?: emptyList()
        return localInfos + parentInfos
    }

    fun extendWithPerformerTypeInfo(contentHash: Hash, info: PerformerTypeInfo): TypingContext {
        val existingHashes = performerAssociatedTypesByName[info.performerName] ?: emptyList()
        return copy(
            performerAssociatedTypes = performerAssociatedTypes.with(contentHash, info),
            performerAssociatedTypesByName = performerAssociatedTypesByName.with(info.performerName, (existingHashes + contentHash))
        )
    }

    fun enterScope(): TypingContext {
        return TypingContext(
            bindings = emptyMap(),
            abilityImpls = emptyMap(),
            abilityImplsByName = emptyMap(),
            abilityImplsByAbilityHash = emptyMap(),
            abilityOperationTypes = emptyMap(),
            abilityOperationTypesByHash = emptyMap(),
            effectOperationTypes = emptyMap(),
            effectOperationTypesByHash = emptyMap(),
            performerAssociatedTypes = emptyMap(),
            performerAssociatedTypesByName = emptyMap(),
            anonymousImplMethodsByHash = emptyMap(),
            parent = this
        )
    }

    fun hasLocal(key: BindingKey): Boolean = bindings.containsKey(key)

    fun hasLocal(name: String): Boolean = hasLocal(BindingKey.unqualified(name))

    fun allKeys(): Set<BindingKey> = bindings.keys + (parent?.allKeys() ?: emptySet())

    fun getAllBindings(): Map<BindingKey, Binding> =
        (parent?.getAllBindings() ?: emptyMap()) + bindings

    fun getContentHashes(): Map<BindingKey, Hash> = buildMap {
        for ((key, binding) in getAllBindings()) {
            val hash = when (binding) {
                is Binding.Monomorphic -> binding.contentHash
                is Binding.Polymorphic -> binding.contentHash
            }
            if (hash != null) put(key, hash)
        }
    }

    companion object {
        val empty = TypingContext(
            bindings = emptyMap(),
            abilityImpls = emptyMap(),
            abilityImplsByName = emptyMap(),
            abilityImplsByAbilityHash = emptyMap(),
            abilityOperationTypes = emptyMap(),
            effectOperationTypes = emptyMap(),
            performerAssociatedTypes = emptyMap(),
            performerAssociatedTypesByName = emptyMap(),
            parent = null
        )

        fun from(bindings: Map<String, MezzeType>) = TypingContext(
            bindings = bindings.map { (name, type) ->
                BindingKey.unqualified(name) to Binding.Monomorphic(type)
            }.toMap()
        )
    }
}

/**
 * [this] with [key] bound to [value], sharing the rest instead of copying it:
 * a context is extended once per binding, and copying every map each time made
 * building one quadratic in its size.
 */
private fun <K, V> Map<K, V>.with(key: K, value: V): Map<K, V> =
    if (this is DeferredMap) plus(key, value) else com.mezze.language.ast.solving.PersistentHashMap.of(this).plus(key, value)

/** [binding] with its free type variables, or null when it has none. */
private fun openBinding(binding: TypingContext.Binding): TypingContext.OpenBinding? {
    val free = when (binding) {
        is TypingContext.Binding.Monomorphic ->
            if (binding.type.isGround) return null else com.mezze.language.typechecker.types.collectFreeTypeVars(binding.type)
        is TypingContext.Binding.Polymorphic ->
            if (binding.scheme.type.isGround) return null
            else com.mezze.language.typechecker.types.collectFreeTypeVars(binding.scheme.type) - binding.scheme.quantifiedVars.toSet()
    }
    return if (free.isEmpty()) null else TypingContext.OpenBinding(binding, free)
}

private fun openOf(bindings: Map<BindingKey, TypingContext.Binding>): Map<BindingKey, TypingContext.OpenBinding> =
    bindings.mapNotNull { (key, binding) -> openBinding(binding)?.let { key to it } }.toMap()
