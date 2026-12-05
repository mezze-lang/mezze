package com.mezze.language.typechecker.phase

import com.mezze.language.ast.BindingKey
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.solving.PersistentHashMap
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedImplAbilityDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.ParsedVariantCtorDef
import com.mezze.language.parsedast.ParsedVariantDef
import com.mezze.language.typechecker.abilities.BuiltInAbilities
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeferredMap
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.context.TypingContext.AbilityImplInfo
import com.mezze.language.typechecker.context.TypingContext.Binding
import com.mezze.language.typechecker.context.TypingContext.InherentMethodInfo
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typechecker.util.AbilityImplFactory
import com.mezze.language.typedast.Hash

/**
 * [baseContext] with a module's imports in scope, as [mergeImportContext] gives
 * it, without merging them: each import is read off [importContext] when it is
 * first looked up. A module looks up a small part of what it imports, and
 * merging all of it — converting every signature, binding every name — was the
 * largest single cost of checking one.
 */
internal fun deferImportContext(
    baseContext: TypingContext,
    importContext: ModuleImportContext,
    inScopeAliasNames: Set<String> = emptySet(),
): TypingContext = baseContext.deferring(DeferredImports(baseContext, importContext, inScopeAliasNames))

/**
 * What [mergeImportContext] would put in each map of the context, one key at a
 * time. The merge is a sequence of writes — the imported bindings, then each
 * imported effect and ability as a module of its own (which also binds the
 * built-in constructors and seeds the built-in abilities), then the imported
 * types' constructors, then the impls — and a key's answer here is the last
 * write to it.
 */
private class DeferredImports(
    private val base: TypingContext,
    private val imports: ModuleImportContext,
    private val inScopeAliasNames: Set<String>,
) : TypingContext.ImportSources {
    /** Guards everything below: the builders convert under mutable scope. */
    private val lock = Any()

    private val effects: List<ParsedEffectDecl> = imports.importedEffects.values.toList()
    private val abilities: List<ParsedAbilityDecl> = imports.importedAbilities.values.toList()

    /** Whether the merge would build any effect or ability: only then are the built-ins in the builder's scope. */
    private val anyBuilt = effects.isNotEmpty() || abilities.isNotEmpty()

    // Read now: it looks among the modules loaded so far, as the merge does when it runs.
    private val referenced: Map<String, ParsedEffectDecl> = effectsImportsReference(imports)

    /** Converts effects, abilities and constructors: one builder, as one merge has, so they share what it shares. */
    private val declarations = ContextBuilder()

    /** Converts impls, in the scope the merge leaves behind once every effect and ability is built. */
    private val impls = ContextBuilder().also { if (anyBuilt) scopeLast(it) }

    private fun scopeLast(b: ContextBuilder) =
        if (abilities.isNotEmpty()) b.scopeOfImported(null, abilities.last(), referenced)
        else b.scopeOfImported(effects.last(), null, referenced)

    private fun scopeFirst(b: ContextBuilder) =
        if (effects.isNotEmpty()) b.scopeOfImported(effects.first(), null, referenced)
        else b.scopeOfImported(null, abilities.first(), referenced)

    // ── bindings ──────────────────────────────────────────────────────────

    private val aliasRegistry by lazy { aliasRegistryOf(imports, inScopeAliasNames) }

    /** The last imported variant that declares each constructor. */
    private val constructors: Map<String, Pair<ParsedTypeDecl, ParsedVariantCtorDef>> by lazy {
        val out = HashMap<String, Pair<ParsedTypeDecl, ParsedVariantCtorDef>>()
        for (decl in imports.importedTypes.values) {
            val def = decl.definition as? ParsedVariantDef ?: continue
            for (c in def.constructors) out[c.name] = decl to c
        }
        out
    }

    /** The built-in variants' constructors, which every built effect or ability binds afresh. */
    private val builtinConstructors: Map<String, Pair<ParsedTypeDecl, ParsedVariantCtorDef>> by lazy {
        val out = HashMap<String, Pair<ParsedTypeDecl, ParsedVariantCtorDef>>()
        if (anyBuilt) for (decl in ContextBuilder.BUILTIN_TYPES_BY_NAME.values) {
            val def = decl.definition as? ParsedVariantDef ?: continue
            for (c in def.constructors) out[c.name] = decl to c
        }
        out
    }

    private val bindingMemo = HashMap<BindingKey, Binding>()

    private fun constructorBinding(key: BindingKey, of: Pair<ParsedTypeDecl, ParsedVariantCtorDef>): Binding =
        bindingMemo.getOrPut(key) {
            if (anyBuilt) scopeLast(declarations)
            Binding.Polymorphic(declarations.constructorScheme(of.first, of.second))
        }

    private fun importedBindingOf(key: BindingKey): Binding? {
        if (key.qualifier == null) {
            constructors[key.localName]?.let { return constructorBinding(key, it) }
            builtinConstructors[key.localName]?.let { return constructorBinding(key, it) }
        }
        val name = if (key.qualifier == null) key.localName else key.qualifier + "::" + key.localName
        val binding = imports.importedBindings[name] ?: return null
        if (BindingKey.parse(name) != key) return null
        return bindingMemo.getOrPut(key) { importedBinding(binding, inScopeAliasNames, aliasRegistry) }
    }

    override fun bindings(base: Map<BindingKey, Binding>) = object : DeferredMap.Source<BindingKey, Binding>() {
        override fun resolve(key: BindingKey): Binding? = synchronized(lock) { importedBindingOf(key) } ?: base[key]
        override fun all(): PersistentHashMap<BindingKey, Binding> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            val keys = imports.importedBindings.keys.map { BindingKey.parse(it) } +
                (builtinConstructors.keys + constructors.keys).map { BindingKey.unqualified(it) }
            for (key in keys) m = m.plus(key, importedBindingOf(key)!!)
            m
        }
    }

    // ── effects and abilities ─────────────────────────────────────────────

    private class Declared<D>(decls: List<D>, name: (D) -> String, hash: (D) -> Hash?) {
        /** The last declaration of each name, and of each identity. */
        val byName = HashMap<String, Int>()
        val byHash = HashMap<Hash, Int>()
        val operations = arrayOfNulls<MezzeType>(decls.size)
        init {
            decls.forEachIndexed { i, d -> byName[name(d)] = i; hash(d)?.let { byHash[it] = i } }
        }
    }

    private val effectIndex by lazy { Declared(effects, { it.name }, { it.contentHash }) }
    private val abilityIndex by lazy { Declared(abilities, { it.name }, { it.contentHash }) }

    private fun effectOperations(i: Int): MezzeType = effectIndex.operations[i] ?: run {
        declarations.scopeOfImported(effects[i], null, referenced)
        declarations.effectOperations(effects[i]).also { effectIndex.operations[i] = it }
    }

    private fun abilityOperations(i: Int): MezzeType = abilityIndex.operations[i] ?: run {
        declarations.scopeOfImported(null, abilities[i], referenced)
        declarations.abilityOperations(abilities[i]).also { abilityIndex.operations[i] = it }
    }

    /**
     * The built-in abilities the first effect or ability built seeds: those no
     * context above has, and that the first ability built is not itself.
     */
    private val seeded: Map<String, ParsedAbilityDecl> by lazy {
        val out = LinkedHashMap<String, ParsedAbilityDecl>()
        if (anyBuilt) {
            val first = if (effects.isEmpty()) abilities.first().name else null
            for (decl in BuiltInAbilities.getRawAbilityDeclarations().values) {
                if (decl.name != first && base.getAbilityOperationType(decl.name) == null) out[decl.name] = decl
            }
        }
        out
    }
    private val seededOperations = HashMap<String, MezzeType>()

    private fun seededOperations(name: String): MezzeType? {
        val decl = seeded[name] ?: return null
        return seededOperations.getOrPut(name) {
            scopeFirst(declarations)
            declarations.abilityOperations(decl)
        }
    }

    private fun <K> operationsSource(
        base: Map<K, MezzeType>,
        imported: (K) -> MezzeType?,
        keys: () -> Collection<K>,
    ) = object : DeferredMap.Source<K, MezzeType>() {
        override fun resolve(key: K): MezzeType? = synchronized(lock) { imported(key) } ?: base[key]
        override fun all(): PersistentHashMap<K, MezzeType> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for (key in keys()) m = m.plus(key, imported(key)!!)
            m
        }
    }

    override fun effectOperationTypes(base: Map<String, MezzeType>) =
        operationsSource(base, { effectIndex.byName[it]?.let(::effectOperations) }) { effectIndex.byName.keys }

    override fun effectOperationTypesByHash(base: Map<Hash, MezzeType>) =
        operationsSource(base, { effectIndex.byHash[it]?.let(::effectOperations) }) { effectIndex.byHash.keys }

    override fun abilityOperationTypes(base: Map<String, MezzeType>) =
        operationsSource(base, { abilityIndex.byName[it]?.let(::abilityOperations) ?: seededOperations(it) }) {
            seeded.keys + abilityIndex.byName.keys
        }

    private val seededByHash: Map<Hash, String> by lazy {
        val out = HashMap<Hash, String>()
        for (decl in seeded.values) decl.contentHash?.let { out[it] = decl.name }
        out
    }

    override fun abilityOperationTypesByHash(base: Map<Hash, MezzeType>) =
        operationsSource(base, { h -> abilityIndex.byHash[h]?.let(::abilityOperations) ?: seededByHash[h]?.let(::seededOperations) }) {
            seededByHash.keys + abilityIndex.byHash.keys
        }

    // ── impls ─────────────────────────────────────────────────────────────

    /** One impl the merge registers: [abilityHash] is the ability it is tagged with. */
    private class Registered(val key: Hash, val decl: ParsedImplAbilityDecl, val abilityHash: Hash?) {
        var info: AbilityImplInfo? = null
        var target: ContextBuilder.ImportedInherentTarget? = null
        var methods: Array<InherentMethodInfo?>? = null
    }

    private class Registry(val all: List<Registered>) {
        val last = HashMap<Hash, Registered>()
        val byName = HashMap<String?, ArrayList<Hash>>()
        val byAbility = HashMap<Hash, ArrayList<Hash>>()
        val inherent = ArrayList<Registered>()
        init {
            for (r in all) {
                last[r.key] = r
                byName.getOrPut(r.decl.abilityName) { ArrayList() }.add(r.key)
                if (r.abilityHash != null) byAbility.getOrPut(r.abilityHash) { ArrayList() }.add(r.key)
                if (r.decl.isInherent) inherent.add(r)
            }
        }

        /** Each inherent method, in the order the merge registers them, by its name. */
        val methodsNamed: Map<String, List<Pair<Registered, Int>>> by lazy {
            val out = HashMap<String, ArrayList<Pair<Registered, Int>>>()
            for (r in inherent) r.decl.operations.forEachIndexed { i, op -> out.getOrPut(op.name) { ArrayList() }.add(r to i) }
            out
        }
    }

    private val registry: Registry by lazy {
        val all = ArrayList<Registered>()
        // A built ability derives what a module declaring it would.
        for (ability in abilities) for (derived in derivedFor(ability)) {
            all += Registered(derived.contentHash!!, derived, if (derived.abilityName == ability.name) ability.contentHash else null)
        }
        for ((key, decl) in imports.importedAbilityImpls) {
            if (decl.isInherent) {
                // One that names no target is not registered at all.
                if (decl.targetTypes.isNotEmpty()) all += Registered(key, decl, null)
            } else {
                // The impl's own module first, then the importer's table: see mergeImportContext.
                val tag = imports.abilityDeclHashByImpl[key]
                    ?: decl.abilityName?.let { name -> imports.importedAbilities[name]?.contentHash }
                all += Registered(key, decl, tag)
            }
        }
        // The inherent impls past the imports are few, and every method lookup walks them: registered with the rest.
        imports.closureImpls?.named(null)?.forEach { (key, decl) ->
            if (decl.isInherent && decl.targetTypes.isNotEmpty() && key !in imports.importedAbilityImpls) all += Registered(key, decl, null)
        }
        Registry(all)
    }

    /**
     * The ability impls past the imports ([ModuleImportContext.closureImpls]), registered
     * as each is asked for: by identity, or every one of an ability. Each is tagged as the
     * merge tags an impl whose module is not imported: by the importer's ability of that name.
     */
    private val closure = imports.closureImpls
    private val closureRegistered = HashMap<Hash, Registered?>()
    private val closureNamed = HashMap<String?, List<Hash>>()

    private fun closureTag(key: Hash, decl: ParsedImplAbilityDecl): Hash? =
        imports.abilityDeclHashByImpl[key] ?: decl.abilityName?.let { name -> imports.importedAbilities[name]?.contentHash }

    /** The impl [key] as registered: the imports' own, else one past them. Under [lock]. */
    private fun registered(key: Hash): Registered? {
        registry.last[key]?.let { return it }
        val c = closure ?: return null
        return closureRegistered.getOrPut(key) {
            c[key]?.takeIf { !it.isInherent }?.let { Registered(key, it, closureTag(key, it)) }
        }
    }

    /** The identities of the impls of the ability [name] past the imports, the imports' own left out. Under [lock]. */
    private fun closureOfName(name: String?): List<Hash> {
        val c = closure ?: return emptyList()
        if (name == null) return emptyList()
        return closureNamed.getOrPut(name) {
            c.named(name).mapNotNull { (k, d) -> k.takeIf { !d.isInherent && k !in registry.last && registered(k) != null } }
        }
    }

    /** The impls past the imports tagged [hash]: those of each imported ability that has it. Under [lock]. */
    private fun closureOfAbility(hash: Hash): List<Hash> {
        if (closure == null) return emptyList()
        val out = ArrayList<Hash>()
        for ((name, decl) in imports.importedAbilities) if (decl.contentHash == hash) {
            for (k in closureOfName(name)) if (registered(k)?.abilityHash == hash) out.add(k)
        }
        return out
    }

    /** Every impl past the imports, registered. Under [lock]. */
    private fun closureAll(): List<Registered> {
        val c = closure ?: return emptyList()
        return c.all().keys.mapNotNull { k -> if (k in registry.last) null else registered(k) }
    }

    /**
     * What building [ability] derives. A function of the declaration alone, and
     * the same for every module that imports it: kept by the declaration's identity.
     */
    private fun derivedFor(ability: ParsedAbilityDecl): List<ParsedImplAbilityDecl> {
        val identity = ability.contentHash ?: return declarations.derivedForImported(ability)
        return derivedByAbility.getOrPut(identity) { declarations.derivedForImported(ability) }
    }

    private companion object {
        val derivedByAbility = java.util.concurrent.ConcurrentHashMap<Hash, List<ParsedImplAbilityDecl>>()
    }

    private fun info(r: Registered): AbilityImplInfo =
        r.info ?: AbilityImplFactory.build(r.decl, r.abilityHash).also { r.info = it }

    override fun abilityImpls(base: Map<Hash, AbilityImplInfo>) = object : DeferredMap.Source<Hash, AbilityImplInfo>() {
        override fun resolve(key: Hash): AbilityImplInfo? = synchronized(lock) { registered(key)?.let(::info) } ?: base[key]
        override fun all(): PersistentHashMap<Hash, AbilityImplInfo> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for (r in registry.last.values) m = m.plus(r.key, info(r))
            for (r in closureAll()) m = m.plus(r.key, info(r))
            m
        }
    }

    private fun <K> keysSource(
        base: Map<K, List<Hash>>,
        index: () -> Map<K, List<Hash>>,
        past: (K) -> List<Hash>,
        pastKey: (Registered) -> K?,
    ) = object : DeferredMap.Source<K, List<Hash>>() {
        override fun resolve(key: K): List<Hash>? {
            val (own, more) = synchronized(lock) { index()[key] to past(key) }
            if (own == null && more.isEmpty()) return base[key]
            return base[key].orEmpty() + own.orEmpty() + more
        }
        override fun all(): PersistentHashMap<K, List<Hash>> = synchronized(lock) {
            val added = LinkedHashMap<K, ArrayList<Hash>>()
            for ((key, own) in index()) added.getOrPut(key) { ArrayList() }.addAll(own)
            for (r in closureAll()) pastKey(r)?.let { added.getOrPut(it) { ArrayList() }.add(r.key) }
            var m = PersistentHashMap.of(base)
            for ((key, more) in added) m = m.plus(key, base[key].orEmpty() + more)
            m
        }
    }

    override fun abilityImplsByName(base: Map<String?, List<Hash>>) =
        keysSource(base, { registry.byName }, ::closureOfName) { it.decl.abilityName }

    override fun abilityImplsByAbilityHash(base: Map<Hash, List<Hash>>) =
        keysSource(base, { registry.byAbility }, ::closureOfAbility) { it.abilityHash }

    // ── inherent methods ──────────────────────────────────────────────────

    private fun method(r: Registered, i: Int): InherentMethodInfo {
        val methods = r.methods ?: arrayOfNulls<InherentMethodInfo>(r.decl.operations.size).also { r.methods = it }
        methods[i]?.let { return it }
        val target = r.target ?: this.impls.importedInherentTarget(r.decl, imports.inherentTargetHashByImpl[r.key])!!.also { r.target = it }
        return this.impls.importedInherentMethod(
            target, r.decl, r.key, r.decl.operations[i],
            opReturnTypes = imports.inherentImplOpReturnTypes[r.key].orEmpty(),
            opParamTypes = imports.inherentImplOpParamTypes[r.key].orEmpty(),
            opEffects = imports.inherentImplOpEffects[r.key].orEmpty(),
            opConstraints = imports.inherentImplOpConstraints[r.key].orEmpty(),
        ).also { methods[i] = it }
    }

    /** The method [name] of the impl [implHash], as the merge leaves it: its last operation of that name. */
    fun methodOf(implHash: Hash, name: String): InherentMethodInfo? = synchronized(lock) {
        val r = registry.last[implHash]?.takeIf { it.decl.isInherent } ?: return null
        val i = r.decl.operations.indexOfLast { it.name == name }
        if (i < 0) null else method(r, i)
    }

    private fun methodKey(r: Registered, name: String) = "${r.key.hex}::$name"

    /** The methods the context had before the imports, by impl and name. */
    private var methodsBefore: Map<String, InherentMethodInfo> = emptyMap()

    override fun inherentMethods(base: Map<String, InherentMethodInfo>) = object : DeferredMap.Source<String, InherentMethodInfo>() {
        init { methodsBefore = base }
        override fun resolve(key: String): InherentMethodInfo? {
            val at = key.indexOf("::")
            // A key is an impl's identity and a method's name; one that is not is no import's.
            val impl = if (at <= 0) null else key.substring(0, at).takeIf { hex -> hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '#' } }
            val found = impl?.let { methodOf(Hash(it), key.substring(at + 2)) }
            return found ?: base[key]
        }
        override fun all(): PersistentHashMap<String, InherentMethodInfo> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for (r in registry.inherent) r.decl.operations.forEachIndexed { i, op -> m = m.plus(methodKey(r, op.name), method(r, i)) }
            m
        }
    }

    override fun inherentMethodsByHash(base: Map<Hash, InherentMethodInfo>) = object : TypingContext.ImplMethodSource() {
        // An operation's key does not say whose it is: everything is computed to answer one.
        private val whole by lazy { all() }
        override fun resolve(key: Hash): InherentMethodInfo? = whole[key]
        override fun of(implHash: Hash, name: String, key: Hash): InherentMethodInfo? = methodOf(implHash, name) ?: base[key]
        override fun all(): PersistentHashMap<Hash, InherentMethodInfo> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for (r in registry.inherent) r.decl.operations.forEachIndexed { i, op -> m = m.plus(Hash.computeOpHash(r.key, op.name), method(r, i)) }
            m
        }
    }

    override fun inherentMethodsByType(base: Map<String, List<String>>) = object : DeferredMap.Source<String, List<String>>() {
        private val added: Map<String, List<String>> by lazy {
            val out = LinkedHashMap<String, ArrayList<String>>()
            for (r in registry.inherent) {
                val names = out.getOrPut(AbilityImplFactory.typeNameOf(r.decl.targetTypes.first())) { ArrayList() }
                for (op in r.decl.operations) names.add(op.name)
            }
            out
        }
        override fun resolve(key: String): List<String>? {
            val names = synchronized(lock) { added[key] } ?: return base[key]
            return base[key].orEmpty() + names
        }
        override fun all(): PersistentHashMap<String, List<String>> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for ((key, names) in added) m = m.plus(key, base[key].orEmpty() + names)
            m
        }
    }

    override fun inherentMethodsByName(base: Map<String, List<InherentMethodInfo>>) = object : DeferredMap.Source<String, List<InherentMethodInfo>>() {
        private val memo = HashMap<String, List<InherentMethodInfo>>()
        private fun named(name: String, ops: List<Pair<Registered, Int>>): List<InherentMethodInfo> = memo.getOrPut(name) {
            var list = base[name].orEmpty()
            val seen = HashMap<Hash, InherentMethodInfo>()
            for ((r, i) in ops) {
                // A method registered again replaces its entry.
                val replaced = seen[r.key] ?: methodsBefore[methodKey(r, name)]
                val m = method(r, i)
                list = list.filterNot { replaced === it } + m
                seen[r.key] = m
            }
            list
        }
        override fun resolve(key: String): List<InherentMethodInfo>? = synchronized(lock) {
            val ops = registry.methodsNamed[key] ?: return base[key]
            named(key, ops)
        }
        override fun all(): PersistentHashMap<String, List<InherentMethodInfo>> = synchronized(lock) {
            var m = PersistentHashMap.of(base)
            for ((name, ops) in registry.methodsNamed) m = m.plus(name, named(name, ops))
            m
        }
    }
}
