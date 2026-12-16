package com.mezze.language.typechecker.module

import com.mezze.language.ast.ModulePathConventions

import com.mezze.language.ast.BindingKey
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.World
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.context.TypeScheme
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.typechecker.types.collectFreeTypeVars
import com.mezze.language.typechecker.ModuleError
import com.mezze.language.parsedast.*
import com.mezze.language.typechecker.PrecompiledStdlib
import com.mezze.language.typedast.TypedModule

class ModuleTypeChecker(
    private val baseContext: TypingContext = TypingContext.empty,
    private val moduleResolver: ModuleResolver? = null,
    private val strictTopLevel: Boolean = false,
    /**
     * Which view of the codebase this checker reads and writes.
     *
     * Defaults to [World.DEFAULT] so a caller with no opinion keeps the
     * single-world behaviour the caches had before they were separable.
     */
    private val world: World = World.DEFAULT,
) {
    init {
        // A checker in one world holding a resolver in another would split its
        // caches: typed modules land in `world` while the parsed modules they were
        // built from land somewhere else. Nothing would fail — the two halves would
        // just disagree about what the codebase contains, which is the kind of bug
        // that surfaces as an inexplicable stale result much later.
        val resolverWorld = moduleResolver?.world
        require(resolverWorld == null || resolverWorld == world) {
            "ModuleTypeChecker is in $world but its ModuleResolver is in $resolverWorld — " +
                "both halves of the cache must share one world"
        }
    }

    companion object {
        /**
         * One world's caches. Keyed by module path WITHIN a world, which together
         * make the `(world, module)` key that replaced the bare path.
         */
        private class Caches {
            val modules = mutableMapOf<String, TypedModuleResult>()
            val modulesLock = Any()

            /**
             * Every effect and ability declared by a cached module, by name, kept
             * as modules are added: a registry needs them all, and collecting
             * them by walking every cached module on every check made checking
             * a project quadratic in its number of modules. Rebuilt from
             * [modules] after a removal ([headersStale]).
             */
            val effects = HashMap<String, com.mezze.language.parsedast.ParsedEffectDecl>()
            val abilities = HashMap<String, com.mezze.language.parsedast.ParsedAbilityDecl>()
            var headersStale = false

            /** [cachedEffectsAndAbilities]'s answer, with the [headerVersion] it was worked out at. */
            @Volatile
            var mergedHeaders: Pair<Long, Pair<Map<String, com.mezze.language.parsedast.ParsedEffectDecl>, Map<String, com.mezze.language.parsedast.ParsedAbilityDecl>>>? = null

            /**
             * The modules THIS THREAD is checking in this world, innermost last:
             * the chain of imports it is inside, which is what an import cycle is.
             *
             * Per thread, because modules are checked in parallel: a module another
             * thread is checking is not a cycle. Shared, it reported two concurrent
             * checks that both reach a module as each other's import cycle.
             */
            val checking: ThreadLocal<LinkedHashSet<String>> = ThreadLocal.withInitial { LinkedHashSet() }

            /**
             * What this view of the sources ([ModuleResolver.checkEpoch]) found of
             * each module: whether it, and every project module it imports, checks;
             * and how it failed, if it did. Kept with its epoch, so an answer from
             * an earlier check is never read as this one's.
             */
            val verdicts = java.util.concurrent.ConcurrentHashMap<String, Verdict>()

            /** The modules THIS THREAD is confirming, innermost last — revisiting one is an import cycle. */
            val confirming: ThreadLocal<HashSet<String>> = ThreadLocal.withInitial { HashSet() }

            /** Each module's import closure ([closureOf]), with the resolver's [ModuleResolver.stampView] it was worked out in. */
            val closures = java.util.concurrent.ConcurrentHashMap<String, Pair<Any, Set<String>>>()

            /** Each checked module's [deepShape], with the check (epoch) and the result it was worked out for. */
            val deepShapes = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, TypedModuleResult, String>>()

            /** What each module that failed its last check here warned of, beside its errors ([failedWarningsOf]). */
            val failedWarnings = java.util.concurrent.ConcurrentHashMap<String, ModuleWarnings>()

            /**
             * How each module with syntax errors checked, as what parsed, in a view of the sources (epoch) and
             * under an identity: such a module is in no other cache, and each of its importers asks.
             */
            val incomplete = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, com.mezze.language.typedast.Hash?, ModuleTypeCheckResult>>()
        }

        /** See [Caches.verdicts]. [failure] is how it failed — null when it checks. */
        private class Verdict(
            val epoch: Long,
            val identity: com.mezze.language.typedast.Hash?,
            val failure: ModuleTypeCheckResult.Failure?,
        )

        private val worlds = java.util.concurrent.ConcurrentHashMap<World, Caches>()

        private fun caches(world: World): Caches = worlds.computeIfAbsent(world) { Caches() }

        /**
         * Modules shared by every world: the precompiled standard library.
         *
         * Separate from the per-world caches deliberately. Stdlib typed modules are
         * immutable and identical in every world, and there are a great many of
         * them — a copy per world would multiply the largest thing in memory by the
         * number of worlds for no gain, and would make creating a world expensive
         * enough to discourage using one.
         *
         * Only ever written by [preloadIntoGlobalCache], and never invalidated:
         * nothing a world does can change the stdlib.
         */
        private val sharedBase = mutableMapOf<String, TypedModuleResult>()
        private val sharedBaseLock = Any()

        /**
         * Stdlib modules of the precompiled snapshot that are known but not yet
         * read: each is built the first time something asks for its path, so a run
         * that imports ten of the stdlib's modules reads ten and not all of them
         * (see [preloadLazily]). Consulted after [sharedBase].
         */
        private val sharedLazy = LinkedHashMap<String, Lazy<TypedModuleResult>>()
        /** The effects and abilities of those modules, by name, that a header index needs without reading any of them. */
        private val lazyEffects = LinkedHashMap<String, com.mezze.language.parsedast.ParsedEffectDecl>()
        private val lazyAbilities = LinkedHashMap<String, com.mezze.language.parsedast.ParsedAbilityDecl>()

        /**
         * Forget everything [world] has checked.
         *
         * The shared base is left alone — it holds the stdlib, which a clear was
         * never meant to discard. Before worlds existed this method cleared the one
         * cache and then re-preloaded the stdlib into it, so the observable
         * behaviour is unchanged; the re-preload is now just unnecessary.
         */
        @JvmStatic
        @JvmOverloads
        fun clearCache(world: World = World.DEFAULT) {
            val c = caches(world)
            synchronized(c.modulesLock) { c.modules.clear(); c.effects.clear(); c.abilities.clear(); c.headersStale = false; headerVersion.incrementAndGet() }
            c.failedWarnings.clear()
            c.verdicts.clear()
            // Each holds the result it was worked out for: a cleared cache keeps none of them alive.
            c.deepShapes.clear()
            c.mergedHeaders = null
            // The catch here read "PrecompiledStdlib not initialized yet". It is an
            // object: touching it initialises it. Swallowing the failure left the
            // global cache empty after a clear, so the next check re-typechecked the
            // stdlib instead of reusing it. Measured at zero firings.
            val stdlib = PrecompiledStdlib
            for ((modulePath, module) in stdlib.loadedModules) {
                preloadIntoGlobalCache(modulePath.fullPath, module)
            }
        }

        /** Drop [world]'s caches entirely, so nothing is retained for it. */
        @JvmStatic
        fun forgetWorld(world: World) {
            require(world != World.DEFAULT) {
                "the default world cannot be forgotten — use clearCache() to empty it"
            }
            worlds.remove(world)
        }

        /**
         * A module as [world] sees it: its own first, then the shared base.
         *
         * The order is what makes a world an OVERLAY — a world that has checked its
         * own `std::…` variant sees that, and one that has not falls through to the
         * shared stdlib.
         */
        private fun getFromGlobalCache(world: World, modulePath: String): TypedModuleResult? {
            val c = caches(world)
            synchronized(c.modulesLock) { c.modules[modulePath] }?.let { return it }
            val lazy = synchronized(sharedBaseLock) {
                sharedBase[modulePath]?.let { return it }
                sharedLazy[modulePath]
            }
            // Outside the lock: building the module reads the snapshot, and two threads
            // asking for the same one share the Lazy's single build.
            return lazy?.value
        }

        private fun putInGlobalCache(world: World, modulePath: String, module: TypedModuleResult) {
            val c = caches(world)
            synchronized(c.modulesLock) {
                if (c.modules.put(modulePath, module) != null) c.headersStale = true
                else addHeaders(c, module)
                headerVersion.incrementAndGet()
            }
        }

        private fun addHeaders(c: Caches, module: TypedModuleResult) {
            for (d in module.effectAndAbilityHeaders) when (d) {
                is com.mezze.language.parsedast.ParsedEffectDecl -> c.effects[d.name] = d
                is com.mezze.language.parsedast.ParsedAbilityDecl -> c.abilities[d.name] = d
                else -> {}
            }
        }

        /** Every effect and ability declared by a module cached in [world] or the shared base, by name. */
        @JvmStatic
        @JvmOverloads
        fun cachedEffectsAndAbilities(world: World = World.DEFAULT):
            Pair<Map<String, com.mezze.language.parsedast.ParsedEffectDecl>, Map<String, com.mezze.language.parsedast.ParsedAbilityDecl>> {
            // Asked by every module checked, and for each effect name an import merges: worked out once
            // for every change to what is cached, not copied and merged whole under two locks per ask.
            val c0 = caches(world)
            val version = headerVersion.get()
            c0.mergedHeaders?.takeIf { it.first == version }?.let { return it.second }
            return mergedHeadersNow(world).also { c0.mergedHeaders = version to it }
        }

        /** Bumped by every change to a world's or the base's effect and ability declarations. */
        private val headerVersion = java.util.concurrent.atomic.AtomicLong()

        private fun mergedHeadersNow(world: World):
            Pair<Map<String, com.mezze.language.parsedast.ParsedEffectDecl>, Map<String, com.mezze.language.parsedast.ParsedAbilityDecl>> {
            val base = synchronized(sharedBaseLock) { baseHeaders().let { HashMap(it.effects) to HashMap(it.abilities) } }
            val c = caches(world)
            val own = synchronized(c.modulesLock) {
                if (c.headersStale) {
                    c.effects.clear(); c.abilities.clear()
                    c.modules.values.forEach { addHeaders(c, it) }
                    c.headersStale = false
                }
                HashMap(c.effects) to HashMap(c.abilities)
            }
            return (base.first + own.first) to (base.second + own.second)
        }

        private val sharedHeaders = Caches()
        private fun baseHeaders(): Caches {
            if (sharedHeaders.headersStale) {
                sharedHeaders.effects.clear(); sharedHeaders.abilities.clear()
                sharedHeaders.effects.putAll(lazyEffects); sharedHeaders.abilities.putAll(lazyAbilities)
                sharedBase.values.forEach { addHeaders(sharedHeaders, it) }
                sharedHeaders.headersStale = false
            }
            return sharedHeaders
        }

        /** Everything [world] can see, with its own entries shadowing the base. */
        @JvmStatic
        @JvmOverloads
        /**
         * Let go of every cached module's typed and parsed modules that were read from
         * the store ([TypedModuleResult.forgetBody]): what a long-running session does
         * after each compile, so that only what identifies the modules stays in the heap.
         */
        fun forgetBodies(world: World = World.DEFAULT) {
            val c = caches(world)
            val own = synchronized(c.modulesLock) { c.modules.values.toList() }
            for (m in own) m.forgetBody()
        }

        fun getAllCachedModules(world: World = World.DEFAULT): Map<String, TypedModuleResult> {
            val c = caches(world)
            val (base, lazies) = synchronized(sharedBaseLock) { sharedBase.toMap() to sharedLazy.toMap() }
            val own = synchronized(c.modulesLock) { c.modules.toMap() }
            // Every module, so every lazy one is built: the caller asked for all of them.
            return lazies.mapValues { it.value.value } + base + own
        }

        /**
         * Install a WORLD-INDEPENDENT precompiled module into the shared base.
         *
         * For artifacts that are the same in every world — the standard library.
         * Project code belongs in a world; use [hydrateFromV2Module], which takes
         * one.
         */
        @JvmStatic
        fun preloadIntoGlobalCache(modulePath: String, module: TypedModuleResult) {
            synchronized(sharedBaseLock) {
                if (sharedBase.put(modulePath, module) != null) sharedHeaders.headersStale = true
                else addHeaders(sharedHeaders, module)
                headerVersion.incrementAndGet()
            }
        }

/**
         * As [preloadIntoGlobalCache], for a module read when first asked for: [build]
         * runs once, on the first [modulePath] lookup, however many threads ask.
         * [headers] are its effect and ability declarations, which the header index
         * reads without building it.
         */
        @JvmStatic
        fun preloadLazily(modulePath: String, build: () -> TypedModuleResult) {
            synchronized(sharedBaseLock) {
                sharedLazy[modulePath] = lazy(LazyThreadSafetyMode.SYNCHRONIZED, build)
            }
        }

        /** The effect and ability declarations of the modules given to [preloadLazily], in module order. */
        @JvmStatic
        fun preloadLazyHeaders(headers: List<com.mezze.language.parsedast.ParsedDecl>) {
            synchronized(sharedBaseLock) {
                for (d in headers) when (d) {
                    is com.mezze.language.parsedast.ParsedEffectDecl -> lazyEffects[d.name] = d
                    is com.mezze.language.parsedast.ParsedAbilityDecl -> lazyAbilities[d.name] = d
                    else -> {}
                }
                sharedHeaders.headersStale = true
                headerVersion.incrementAndGet()
            }
        }

/**
         * Install an already-typed module into [world]'s cache.
         *
         * World-local, unlike [preloadIntoGlobalCache]: this is PROJECT code read
         * back from the store, and a speculative world wants its own version of it.
         */
        @JvmStatic
        @JvmOverloads
        fun cacheTypedModule(
            modulePath: String,
            typedModule: TypedModule,
            world: World = World.DEFAULT,
        ) {
            val typeContext = mutableMapOf<String, MezzeType>()
            for ((name, export) in typedModule.exports) {
                typeContext[name] = export.type
            }
            val wrapper = TypedModuleResult(
                modulePath = modulePath,
                identity = typedModule.sourceIdentity,
                // The checker-side ExportedItem is a different shape from the typed
                // AST's ExportEntry, so exports cannot be carried across here.
                exports = emptyMap(),
                context = TypingContext.empty,
                substitution = Substitution.empty,
                typedModule = typedModule,
                parsedModule = null,
                typeContext = typeContext
            )
            putInGlobalCache(world, modulePath, wrapper)
        }

        @JvmStatic
        @JvmOverloads
        fun clearTypeCheckingStack(world: World = World.DEFAULT) {
            caches(world).checking.get().clear()
        }

        /**
         * Forget [modulePaths] in [world].
         *
         * The shared base is untouched: it holds the stdlib, and a file-watcher
         * event about project code has no business evicting it.
         */
        @JvmStatic
        @JvmOverloads
        fun invalidateModulePaths(modulePaths: Collection<String>, world: World = World.DEFAULT) {
            val c = caches(world)
            synchronized(c.modulesLock) {
                for (path in modulePaths) c.modules.remove(path)
                c.headersStale = true
                headerVersion.incrementAndGet()
            }
            // What imports them was confirmed against what they were.
            c.verdicts.clear()
            c.deepShapes.clear()
            c.checking.get().removeAll(modulePaths.toSet())
        }

        private fun isTypeChecking(world: World, modulePath: String): Boolean {
            val c = caches(world)
            return modulePath in c.checking.get()
        }

        private fun startTypeChecking(world: World, modulePath: String) {
            val c = caches(world)
            c.checking.get().add(modulePath)
        }

        private fun finishTypeChecking(world: World, modulePath: String) {
            val c = caches(world)
            c.checking.get().remove(modulePath)
        }

        private fun getTypeCheckingStack(world: World): List<String> {
            val c = caches(world)
            return c.checking.get().toList()
        }

        /** The interface [path] has, checked in [world] under the identity stamping gives it now; null when it has none. */
        internal fun interfaceOf(world: World, path: String): ModuleIface? {
            val c = caches(world)
            val r = synchronized(c.modulesLock) { c.modules[path] } ?: return null
            // Only a result for the module as stamping has it now speaks for it.
            if (r.identity == null || r.identity != ModuleResolver.peekFromCache(world, path)?.identity) return null
            return r.cutoff?.value?.iface
        }

        /**
         * What checking each of [paths] warned of in [world] — or, for null, each project module checked or
         * read back there: not the stdlib's, nor a dependency package's, whose warnings are their authors'.
         * Sorted by module path; a module with none is listed with none.
         */
        @JvmStatic
        fun warningsOf(world: World = World.DEFAULT, paths: Collection<String>? = null): List<ModuleWarnings> {
            val c = caches(world)
            val own = synchronized(c.modulesLock) { c.modules.toMap() }
            val results = (paths ?: own.keys).asSequence()
                .filter { !ModulePathConventions.isStdlib(it) }
                .mapNotNull { p -> own[p] }
                .filter { r -> r.filePath == null || "/.deps/" !in r.filePath.replace('\\', '/') }
                .sortedBy { it.modulePath }
                .toList()
            // Those read back have their warnings in the store: read together, not one module at a time.
            CheckedModuleCache.KeptWarnings.load(results.mapNotNull { it.keptWarnings })
            return results.map { r ->
                ModuleWarnings(r.modulePath, r.filePath, r.keptWarnings?.key ?: CheckedModuleCache.keyFor(r.sourceHash), r.warnings)
            }
        }

        /**
         * What each project module whose check failed in [world] warned of — the warnings its text gives
         * ([TypeChecker.TypeCheckResult.Failure.warnings]); not the stdlib's, nor a dependency package's.
         * Sorted by module path. Kept nowhere: a failed check leaves no record to replay.
         */
        @JvmStatic
        fun failedWarningsOf(world: World = World.DEFAULT): List<ModuleWarnings> =
            caches(world).failedWarnings.values
                .filter { !ModulePathConventions.isStdlib(it.path) && (it.file == null || "/.deps/" !in it.file.replace('\\', '/')) }
                .filter { m -> caches(world).let { c -> synchronized(c.modulesLock) { m.path !in c.modules } } }
                .sortedBy { it.path }

        /** [path]'s deep interface shape in [world] (see [deepShape]); null when a module of its closure is not checked there. */
        internal fun deepShapeOf(world: World, path: String): String? = ModuleTypeChecker(world = world).deepShape(path)

        fun create() = ModuleTypeChecker()
        fun withContext(context: TypingContext) = ModuleTypeChecker(context)
        @JvmOverloads
        fun withContextAndResolver(
            context: TypingContext,
            resolver: ModuleResolver,
            world: World = World.DEFAULT,
        ) = ModuleTypeChecker(context, resolver, world = world)
    }

    /**
     * Whether [module] is already checked — in this world, or kept from an earlier
     * run — and so needs no check; if so it is in the world's cache now. Asks of
     * the module only what keys the caches (its path, identity and source), so a
     * [module] with no tree and no exports serves: nothing here reads either.
     * The cache-hit half of [typeCheckModule], without its exports update.
     */
    fun alreadyChecked(module: LoadedModule): Boolean = checkedBefore(module) != null

    /**
     * [module] as checked before — in this world, or in an earlier run — when that
     * answer still holds; null when it must be checked. In the world's cache once
     * this returns it.
     *
     * A cached result is keyed by the module's identity, which covers what its
     * declarations REFERENCE, not everything it imports: an import that no longer
     * checks — broken in a declaration this module never names — leaves it
     * unchanged. Checked cold, the module reports that import's errors. So a
     * result is taken only when every project module it imports is itself
     * confirmed to check in this run ([importsCheck]); otherwise the module is
     * checked, and the broken import reports through the import path as it does
     * cold.
     */
    private fun checkedBefore(module: LoadedModule): TypedModuleResult? {
        getFromGlobalCache(world, module.modulePath)?.let { cached ->
            val same = if (cached.identity != null) cached.identity == module.identity
                // No fingerprint: only the precompiled stdlib, which never changes.
                else ModulePathConventions.isStdlib(module.modulePath)
            // Reused by its interface, its body never read: where the program is lowered
            // it is checked anew — lowering reads bodies, and lowered code is keyed by identity.
            val bodiless = cached.reusedByInterface && !cached.bodyRead && com.mezze.language.typechecker.Lowering.builds()
            if (same && !bodiless) return cached.takeIf { importsCheck(module) }
            // Checked in this process under other identities: taken while its trace holds.
            if (!same) cached.cutoff?.value?.let { cutoff ->
                byInterface(module, cutoff, identityUnchanged = false, lowered = false, cached.keptWarnings, cached.warnings) { null }?.let {
                    putInGlobalCache(world, module.modulePath, it)
                    return it
                }
            }
        }
        // Checked in an earlier run: read back, not checked, while what it was
        // checked against holds. Only the default world — a speculative one (the
        // editor's unsaved text) is never what was checked before.
        if (world == World.DEFAULT) CheckedModuleCache.read(module)?.let { stored ->
            val identityUnchanged = stored.identity == module.identity
            val result = if (stored.cutoff.trace == null) {
                // Its trace cannot speak for it: taken while its identity is unchanged. What a
                // check keeps is what a build reads — one typed module, whoever checked it —
                // and where its IR is wanted (a macro's module, about to run) only one that carries it.
                stored.takeIf { identityUnchanged }
                    ?.takeIf { !com.mezze.language.typechecker.Lowering.isForced() || it.lowered }
                    ?.takeIf { importsCheck(module) }
                    ?.result()
            } else {
                byInterface(module, stored.cutoff, identityUnchanged, stored.lowered, stored.warnings) { stored.result() }
            }
            result?.let {
                putInGlobalCache(world, module.modulePath, it)
                return it
            }
        }
        return null
    }

    /**
     * [module]'s result kept in [cutoff], when its trace holds: its source is
     * unchanged, and every project module it imports, transitively, is checked
     * in this run and offers the interface it offered then. Its identities are
     * then re-pointed to what stamping gives them now; when none moved, [asKept]
     * is taken as it is. Null when it must be checked.
     *
     * Lowered code is keyed by identity: where the program is lowered, only a
     * result whose identity is unchanged — and that carries IR ([lowered]) where
     * that is wanted — and needs no re-pointing is taken. Whether `check` or a
     * build kept it does not matter: both keep the same typed module.
     */
    private fun byInterface(
        module: LoadedModule,
        cutoff: Cutoff,
        identityUnchanged: Boolean,
        lowered: Boolean,
        /** What checking it warned of: its source is unchanged, and what it reads of its imports is too — kept, or [given]. */
        warnings: CheckedModuleCache.KeptWarnings?,
        given: List<TypeChecker.TypeCheckWarning> = emptyList(),
        asKept: () -> TypedModuleResult?,
    ): TypedModuleResult? {
        val trace = cutoff.trace ?: return null
        val lowering = com.mezze.language.typechecker.Lowering.builds()
        if (lowering && !identityUnchanged) return null
        if (com.mezze.language.typechecker.Lowering.isForced() && !lowered) return null
        if (!traceHolds(trace, module, importsChecked = false)) return null
        // A module the edit cannot reach checks, with everything it imports, as the last passing check found:
        // its trace held then, and nothing it covers has changed since.
        if (!ModuleResolver.isTrusted(world, module.modulePath)) {
            if (!importsCheck(module)) return null
            if (!traceHolds(trace, module, importsChecked = true)) return null
        }
        val moved = repointing(trace) ?: return null
        if (moved.isEmpty() && identityUnchanged) asKept()?.let { return it }
        if (lowering) return null
        // Nothing here reads the interface: its identities are re-pointed, and the result decodes it when
        // something reads its exports.
        val bytes = lazy { Interfaces.replace(cutoff.cached, moved) }
        // Its declaration rows name what its result names.
        if (world == World.DEFAULT) CheckedModuleCache.repointDecls(module.modulePath, ModuleResolver.peekFromCache(world, module.modulePath)?.declTable, moved)
        // The effect and ability declarations are what the world's registry takes at once: re-pointed as the interface is.
        val headers = CheckedModuleCache.repointed(cutoff.headers, moved)
        val trace2 = trace.copy(repoint = trace.repoint.map { r -> moved[r.hex]?.let { r.copy(hex = it) } ?: r })
        val path = module.modulePath
        com.mezze.language.typechecker.ResolverStats.reusedByInterface.add(path)
        val interfaceOf = lazy {
            com.mezze.language.typechecker.ResolverStats.interfacesDecoded.add(path)
            val cached = CheckedModuleCache.decodeInterface(bytes.value)
                ?: error("the re-pointed interface of $path is unreadable; delete .mez/store")
            // Its body names the identities it was checked under, and some of what is
            // derived from them: it is not re-pointed but checked again, if anything asks.
            cached.copy(identity = module.identity, loweredFunctions = emptyList(), loweredPerformers = emptyList())
        }
        return CachedModule.lazyResult(
            path, module.filePath, module.sourceHash, module.identity, interfaceOf, headers, BodyCheckedAgain(path),
            lazyOf(Cutoff(cutoff.iface, trace2, bytes, headers)), warnings, reused = true, given = given,
        )
    }

    /**
     * Whether [trace] holds now: written by this compiler, of this source, and
     * every module of the import closure checked in this run with the interface
     * it had — its shape, and the types of the values the module's source names.
     * The closure is checked first (by [importsCheck]) for the latter half; a
     * module that is not yet checked here does not hold.
     */
    private fun traceHolds(trace: CheckTrace, module: LoadedModule, importsChecked: Boolean): Boolean {
        if (!Interfaces.compilerMatches(trace, ModuleResolver.compilerTag)) return false
        if (trace.sourceHash != module.sourceHash?.hex) return false
        val raw = ModuleResolver.peekFromCache(world, module.modulePath) ?: return false
        if (!raw.keyable || raw.identity != module.identity) return false
        val direct = directImports(module.modulePath) ?: return false
        if (direct != trace.deps.map { it.path }) return false
        if (!importsChecked) return true
        for (dep in trace.deps) {
            val r = getFromGlobalCacheIfChecked(dep.path) ?: return false
            val iface = r.cutoff?.value?.iface ?: return false
            if (deepShape(dep.path) != dep.shape) return false
            for (l in dep.lets) if (iface.lets[l.name] != l.hash) return false
        }
        return true
    }

    /**
     * The project modules [path] imports itself, sorted — as stamping resolved them, no tree read.
     * Null when it is not known to the resolver.
     */
    private fun directImports(path: String): List<String>? {
        val against = ModuleResolver.peekFromCache(world, path)?.stampedAgainst ?: return null
        val out = ArrayList<String>()
        for ((dep, was) in against) if (was != null && dep != path && !ModulePathConventions.isStdlib(dep)) out.add(dep)
        out.sort()
        return out
    }

    /**
     * [path]'s interface shape together with those of everything it imports, transitively, as one digest:
     * its own shape and, for each module it imports itself, that module's deep shape. Equal exactly when
     * every shape of the import closure, and the closure itself, is — what a trace compared module by
     * module, one entry per module of the closure, in every importer's trace (a trace grew with the depth
     * of the import graph, and keeping a project with the square of it). Kept per module, so each is
     * worked out once. Null when a module of the closure is not checked here, or has no interface.
     */
    private fun deepShape(path: String, visiting: HashSet<String> = HashSet()): String? {
        ModuleResolver.trustedDeepShape(world, path)?.let { return it }
        val r = getFromGlobalCacheIfChecked(path) ?: return null
        val c = caches(world)
        // Kept for this check only: a module's identity can stay what it was while a module it imports
        // offers another interface (an impl removed two imports away), so it is no key for its imports'.
        val epoch = ModuleResolver.checkEpoch(world)
        c.deepShapes[path]?.takeIf { it.first == epoch && it.second === r }?.let { return it.third }
        val shape = r.cutoff?.value?.iface?.shape ?: return null
        val imports = directImports(path) ?: return null
        if (!visiting.add(path)) return null
        val text = StringBuilder(shape)
        for (d in imports) text.append('\n').append(d).append(' ').append(deepShape(d, visiting) ?: return null)
        visiting.remove(path)
        // 128 bits: every importer's trace, and the project an edit check keeps, holds one per module it imports.
        val digest = Canon.sha256(text.toString()).substring(0, 32)
        c.deepShapes[path] = Triple(epoch, r, digest)
        return digest
    }

    /** [path] as checked in this world, under the identity stamping gives it now; null when it is not. */
    private fun getFromGlobalCacheIfChecked(path: String): TypedModuleResult? {
        val r = synchronized(caches(world).modulesLock) { caches(world).modules[path] } ?: return null
        val raw = ModuleResolver.peekFromCache(world, path) ?: return null
        return r.takeIf { it.identity != null && it.identity == raw.identity }
    }

    /** Each identity [trace] re-points that stamping now gives another one: old hex -> new hex. Null when one is gone. */
    private fun repointing(trace: CheckTrace): Map<String, String>? {
        val moved = HashMap<String, String>()
        for (r in trace.repoint) {
            // A trusted module is restored when first asked for: nothing else may have asked for it.
            val held = ModuleResolver.peekFromCache(world, r.module)
                ?: if (ModuleResolver.isTrusted(world, r.module)) moduleResolver?.let { res -> try { res.resolveStamped(r.module) } catch (_: ModuleError) { null } } else null
            val now = held?.declTable?.get(r.symbol) ?: return null
            if (now.hex != r.hex) {
                if (now.hex.length != r.hex.length) return null
                moved[r.hex] = now.hex
            }
        }
        return moved
    }

    /**
     * The project modules [path] imports, transitively, sorted — as stamping
     * resolved them ([com.mezze.language.typechecker.Module.stampedAgainst]), no
     * tree read. Null when one is not known to the resolver.
     */
    private fun closureOf(path: String): List<String>? = closureSet(path)?.sorted()

    /**
     * [closureOf], unsorted. Kept for the rest of the check once every module of it is settled (stamped again by
     * nothing in this check); otherwise while no module is stamped anew. A module met that has one kept adds it
     * whole instead of being walked again: worked out for each module of a cold check, walking every closure
     * from the start was quadratic in the project's depth.
     */
    private fun closureSet(path: String): Set<String>? {
        val c = caches(world)
        val epoch = ModuleResolver.checkEpoch(world)
        val view = ModuleResolver.stampView(world)
        c.closures[path]?.takeIf { it.first == epoch || it.first == view }?.let { return it.second }
        val seen = HashSet<String>()
        val queue = ArrayDeque<String>()
        var settled = ModuleResolver.isSettled(world, path)
        // What [p] was stamped against, onto the queue — read in place: a filtered copy of each module's map,
        // made for every module of every closure, was most of what working closures out cost.
        fun imports(p: String): Boolean {
            val against = ModuleResolver.peekFromCache(world, p)?.stampedAgainst ?: return false
            for ((dep, was) in against) if (was != null) queue.addLast(dep)
            return true
        }
        if (!imports(path)) return null
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            if (p == path || ModulePathConventions.isStdlib(p) || !seen.add(p)) continue
            val kept = c.closures[p]?.takeIf { it.first == epoch }?.second
            if (kept != null) { for (q in kept) if (q != path) seen.add(q); continue }
            if (!ModuleResolver.isSettled(world, p)) settled = false
            if (!imports(p)) return null
        }
        c.closures[path] = (if (settled) epoch else view) to seen
        return seen
    }

    /**
     * A reused module's body, checked again when first asked for ([checkAgainForBody]).
     * Asked for while that module is being checked on this thread — lowering it
     * reads every cached module's body, its own stale one among them — it is
     * nothing, and kept as nothing by no one: the check in progress is the body.
     */
    private inner class BodyCheckedAgain(private val path: String) : Lazy<Pair<TypedModule?, ParsedModule?>> {
        @Volatile private var body: Pair<TypedModule?, ParsedModule?>? = null
        override val value: Pair<TypedModule?, ParsedModule?>
            get() {
                body?.let { return it }
                if (isTypeChecking(world, path)) return null to null
                synchronized(this) {
                    body?.let { return it }
                    return checkAgainForBody(path).also { body = it }
                }
            }
        override fun isInitialized(): Boolean = body != null
    }

    /**
     * The typed and parsed module of [path], for a result reused by its interface
     * whose body something asks for: checked again, now, under the identities it
     * has now — what a fresh check would give.
     */
    private fun checkAgainForBody(path: String): Pair<TypedModule?, ParsedModule?> {
        val resolver = moduleResolver
            ?: error("internal: $path was reused by its interface with no resolver to check its body again")
        val loaded = (ModuleLoader(resolver).loadModule(path) as? ModuleLoadResult.Success)?.module
            ?: error("internal: $path was reused by its interface but no longer loads")
        return when (val r = checkNow(loaded, ModuleImportContext.empty()).first) {
            is TypeChecker.TypeCheckResult.Success ->
                r.typedModule?.copy(sourceIdentity = loaded.identity) to (r.resolvedParsedModule ?: loaded.parsedModule)
            is TypeChecker.TypeCheckResult.Failure ->
                error("internal: $path was reused by its interface but no longer checks: " + r.errors.joinToString { it.message ?: "" })
        }
    }

    /**
     * Its interface and trace, for a result just checked: what it was checked
     * against is captured now — the results and declaration tables of its import
     * closure, its source text — and worked out when first asked for.
     */
    private fun cutoffOf(module: LoadedModule, result: () -> TypedModuleResult, tree: ParsedModule): Lazy<Cutoff?> {
        val path = module.modulePath
        val raw = ModuleResolver.peekFromCache(world, path)
        val closure = closureOf(path)
        val tables = ArrayList<Pair<String, Map<String, com.mezze.language.typedast.Hash>>>()
        raw?.declTable?.let { tables += path to it }
        for (p in closure.orEmpty()) ModuleResolver.peekFromCache(world, p)?.declTable?.let { tables += p to it }
        val direct = directImports(path)
        val text = moduleResolver?.sourceTextOf(path)
        val compiler = ModuleResolver.compilerTag
        val keyable = raw != null && raw.keyable && raw.identity == module.identity && closure != null && module.sourceHash != null
        return lazy {
            try {
                val r = result()
                // Each module's names, read from its record where it was restored: many at once, beside this thread.
                val n = Normalizer(if (tables.size < 64) tables.map { (p, t) -> Normalizer.part(p, t) }
                    else tables.parallelStream().map { (p, t) -> Normalizer.part(p, t) }.toList())
                val ops = r.inherentOps ?: r.typedModule?.let { harvestInherentImplOps(it, r.exports) }
                val iface = com.mezze.language.typechecker.PhaseTiming.phase(path, "cutoff-iface") { Interfaces.of(r, tree, n, ops) }
                val cached = com.mezze.language.typechecker.PhaseTiming.phase(path, "cutoff-encode") { CheckedModuleCache.encodeInterface(r, ops) } ?: return@lazy null
                val trace = if (!keyable || direct == null) null else run {
                    val words = text?.let(Interfaces::words)
                    val traced = direct.map { p ->
                        val di = getFromGlobalCacheIfChecked(p)?.cutoff?.value?.iface ?: return@run null
                        val deep = deepShape(p) ?: return@run null
                        CheckTrace.Dep(p, deep, if (words == null) di.sortedLets else di.sortedLets.filter { it.name in words })
                    }
                    CheckTrace(CheckTrace.FORMAT, compiler, com.mezze.language.ast.hashing.HashScheme.VERSION,
                        module.sourceHash!!.hex, traced, com.mezze.language.typechecker.PhaseTiming.phase(path, "cutoff-repoints") { Interfaces.repoints(cached, n) })
                }
                Cutoff(iface, trace, cached)
            } catch (e: Exception) {
                // Kept with none, it is checked next time rather than read back: a bug all the same.
                com.mezze.language.typechecker.InternalFailure.report("working out the interface of $path", e)
                null
            }
        }
    }

    /**
     * Whether every project module [module] imports checks, in this view of the
     * sources — each found so from its own cache entry under the same rule, or by
     * checking it. Read from the resolver's record of what the module was stamped
     * against, so no tree is read; each answer is kept for the rest of the check.
     */
    private fun importsCheck(module: LoadedModule): Boolean {
        val path = module.modulePath
        // The stdlib imports nothing of a project's, and never changes.
        if (ModulePathConventions.isStdlib(path)) return true
        // Nor does a module the edit cannot reach, nor anything it imports: they check as they did.
        if (ModuleResolver.isTrusted(world, path)) return true
        val c = caches(world)
        val epoch = ModuleResolver.checkEpoch(world)
        c.verdicts[path]?.takeIf { it.epoch == epoch && it.identity == module.identity }?.let { return it.failure == null }
        val imports = ModuleResolver.peekFromCache(world, path)?.takeIf { it.identity == module.identity }?.stampedAgainst?.keys
            ?: module.dependencies.map { it.fullPath }
        val confirming = c.confirming.get()
        if (!confirming.add(path)) return false
        try {
            for (dep in imports) {
                if (dep == path || ModulePathConventions.isStdlib(dep)) continue
                if (!checks(dep, epoch)) return false
            }
        } finally {
            confirming.remove(path)
        }
        c.verdicts[path] = Verdict(epoch, module.identity, null)
        return true
    }

    /** Whether the project module at [path] checks in this view of the sources ([epoch]). */
    private fun checks(path: String, epoch: Long): Boolean {
        val c = caches(world)
        // Answered in this check — by a check of it, or an earlier question.
        c.verdicts[path]?.takeIf { it.epoch == epoch }?.let { v ->
            val identity = ModuleResolver.peekFromCache(world, path)?.identity
            if (v.identity == identity) return v.failure == null
        }
        if (path in c.confirming.get() || isTypeChecking(world, path)) return false
        // Its cache entry, if that holds — answered from its record, its tree unread. One not yet asked for
        // (an edit check restores a module it knows unchanged only when something asks) is restored, unread.
        val held = ModuleResolver.peekFromCache(world, path)
            ?: moduleResolver?.let { r -> try { r.resolveStamped(path) } catch (_: ModuleError) { null } }
        // A module with syntax errors does not check, whatever what parsed of it does.
        if (held?.syntaxErrors != null) return false
        held?.takeIf { it.identity != null }?.let { raw ->
            val stub = LoadedModule(
                path = com.mezze.language.ast.ModulePath.parse(path), filePath = raw.filePath,
                exports = emptyMap(), dependencies = emptyList(),
                sourceHash = raw.sourceHash, identity = raw.identity,
            )
            if (checkedBefore(stub) != null) return true
        }
        // Checked now, as an import checks it: its errors are then this check's
        // answer for it, and its importers report them when they import it.
        val resolver = moduleResolver ?: return false
        val loaded = (ModuleLoader(resolver).loadModule(path) as? ModuleLoadResult.Success)?.module ?: return false
        if (loaded.syntaxErrors != null) return false
        return try {
            typeCheckModule(loaded) is ModuleTypeCheckResult.Success
        } catch (e: ModuleError) {
            false
        }
    }

    /**
     * The import cycle a `use` of [modulePath] would close on this thread: the
     * modules from it to the one importing it, each importing the next — or null,
     * when [modulePath] is not being checked here.
     */
    fun cycleThrough(modulePath: String): List<String>? {
        val stack = getTypeCheckingStack(world)
        val i = stack.indexOf(modulePath)
        return if (i < 0) null else stack.subList(i, stack.size)
    }

    fun typeCheckModule(
        module: LoadedModule,
        importContext: ModuleImportContext = ModuleImportContext.empty()
    ): ModuleTypeCheckResult {
        val c = caches(world)
        val epoch = ModuleResolver.checkEpoch(world)
        // Checked in this view of the sources already, and failed: it fails the same
        // way again. Checking it once per importer re-checked a module once per
        // import PATH to it — exponential in the depth of a broken project.
        val asImported = importContext.importedBindings.isEmpty()
        // A module with syntax errors is checked as what parsed, and that check is kept nowhere but
        // here, for this view of the sources: not as checked (a later run, or a module whose trace
        // names it, would take what parsed for the module), and not as a verdict (it does not check).
        val incomplete = module.syntaxErrors != null
        if (incomplete) {
            if (asImported) c.incomplete[module.modulePath]?.takeIf { it.first == epoch && it.second == module.identity }?.let { return it.third }
            return checkUncached(module, importContext, c, epoch, incomplete = true).also {
                if (asImported) c.incomplete[module.modulePath] = Triple(epoch, module.identity, it)
            }
        }
        if (asImported) c.verdicts[module.modulePath]
            ?.takeIf { it.epoch == epoch && it.identity == module.identity }
            ?.failure?.let { return it }

        // Reused only while it was checked against what the module is NOW: a
        // dependency's change re-stamps this module without touching its source.
        // The precompiled stdlib carries no fingerprint and never changes.
        checkedBefore(module)?.let { cached ->
            // A result read back from the checked-module cache keeps its body
            // unread: the parse the resolver already has serves — reading the kept
            // one would read the whole body for the exports' sake.
            // A module whose trees were let go after its check has its exports as checked already.
            if (module.isReleased) return ModuleTypeCheckResult.Success(cached)
            val cachedParsedModule = (if (cached.parsedRead) cached.parsedModule else null) ?: module.parsedModule
            if (cachedParsedModule != null) {
                moduleResolver?.updateModuleExports(cached.modulePath, cachedParsedModule, cached.typeContext)
            }
            return ModuleTypeCheckResult.Success(cached)
        }
        return checkUncached(module, importContext, c, epoch, incomplete = false)
    }

    /** [module] checked now; kept as checked, and as a verdict, unless it is [incomplete]. */
    private fun checkUncached(
        module: LoadedModule,
        importContext: ModuleImportContext,
        c: Caches,
        epoch: Long,
        incomplete: Boolean,
    ): ModuleTypeCheckResult {
        val asImported = importContext.importedBindings.isEmpty()
        var (checkedNow, moduleContext) = checkNow(module, importContext)
        val parsedModule = module.parsedModule!!
        // Failed by declarations of its own, each placed: the rest of it, checked again without them, is what
        // its importers get — never a declaration whose type is not known. Kept nowhere, as below.
        // Checked again without them, what fails then fails for want of them (an impl a `let` needs): it goes too,
        // and the rest is checked again — until it checks, or what fails cannot be put down to what was left out.
        var failed = (checkedNow as? TypeChecker.TypeCheckResult.Failure)?.takeIf { it.checked == null }?.failed
        var withoutFailed: TypeChecker.TypeCheckResult.Success? = null
        while (failed != null) {
            val (again, context) = checkNow(module, importContext, failed.without(parsedModule), prior = failed)
            withoutFailed = ((again as? TypeChecker.TypeCheckResult.Failure)?.checked ?: again as? TypeChecker.TypeCheckResult.Success)
            if (withoutFailed != null) { moduleContext = context; break }
            // Each round leaves out more, or it is over.
            val more = (again as? TypeChecker.TypeCheckResult.Failure)?.takeIf { it.checked == null }?.failed
            failed = more?.takeIf { it.at.size > failed!!.at.size }
        }
        run {
            // Failed only because a module it imports has syntax errors: the module as checked, for its
            // importers, and kept nowhere — what it was checked against is not the whole of that module.
            // Or failed by its own declarations: the rest of it, as checked.
            val dependsOnIncomplete = (checkedNow as? TypeChecker.TypeCheckResult.Failure)?.checked ?: withoutFailed
            return when (val result = dependsOnIncomplete ?: checkedNow) {
                is TypeChecker.TypeCheckResult.Success -> {
                    val typeContext = result.typeContext
                    // What failed to check is not exported: its type is not known.
                    val exports = if (withoutFailed == null || failed == null) module.exports
                        else module.exports.filter { (name, e) -> name !in failed.names && e.originalName !in failed.names }
                    val updatedExports = if (typeContext.isNotEmpty()) {
                        exports.mapValues { (_, export) ->
                            val inferredType = typeContext[export.originalName]
                            if (inferredType != null) export.copy(mezzeType = inferredType) else export
                        }
                    } else exports
                    // A value whose type keeps a constraint: an importer settles it at each use.
                    val kept = result.typedModule?.decls?.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>()
                        ?.filter { com.mezze.language.typechecker.compiler.ConstrainedValues.isConstrainedValue(it) }?.associateBy { it.name }.orEmpty()
                    val exportsOut = if (kept.isEmpty()) updatedExports else updatedExports.mapValues { (_, e) ->
                        kept[e.originalName]?.let { d -> e.copy(mezzeType = d.scheme.type, valueConstraints = d.scheme.abilityConstraints) } ?: e
                    }

                    val resolvedModule = result.resolvedParsedModule ?: parsedModule

                    var made: TypedModuleResult? = null
                    val typedModule = TypedModuleResult(
                        cutoff = cutoffOf(module, { made!! }, resolvedModule),
                        modulePath = module.modulePath,
                        exports = exportsOut,
                        // What an importer reads of a checked module is its exports and types, as of a kept one
                        // (CachedModule.toResult); a run that will not lower holds neither its typing context nor its
                        // substitution past its check (MEASURED, 16x cold: most of what the checked-module cache held).
                        context = if (CheckedModuleCache.releaseBodies) com.mezze.language.typechecker.context.TypingContext.empty else moduleContext,
                        substitution = if (CheckedModuleCache.releaseBodies) com.mezze.language.ast.solving.Substitution.empty else result.substitution,
                        typedModule = result.typedModule?.copy(sourceIdentity = module.identity),
                        parsedModule = resolvedModule,
                        typeContext = typeContext,
                        filePath = module.filePath,
                        sourceHash = module.sourceHash,
                        identity = module.identity,
                        loweredFunctions = result.loweredFunctions.orEmpty(),
                        loweredPerformers = result.loweredPerformers,
                        buildTimeSummary = result.buildTimeSummary,
                        performerEffects = result.performerEffects,
                        warnings = result.warnings,
                    )
                    made = typedModule

                    if (dependsOnIncomplete != null) {
                        val failure = checkedNow as TypeChecker.TypeCheckResult.Failure
                        c.failedWarnings[module.modulePath] = ModuleWarnings(module.modulePath, module.filePath, null, failure.warnings)
                        // Its tree, less what failed, is not what the resolver holds of it.
                        if (withoutFailed == null) moduleResolver?.updateModuleExports(module.modulePath, resolvedModule, typeContext)
                        return ModuleTypeCheckResult.Failure(
                            // With what checking it again without what failed found of its own.
                            moduleErrors(module, failure.errors + (if (withoutFailed == null) null else failed?.foundAgain).orEmpty()), partial = typedModule,
                            unavailable = if (withoutFailed == null || failed == null) emptyMap() else failed.names,
                            failedImpls = if (withoutFailed == null || failed == null) emptyList() else failed.impls,
                            // What an importer reads of it is what checked: its index, without what failed.
                            checkedPart = if (withoutFailed == null || failed == null) null else module.copy(
                                exports = exportsOut,
                                givenIndex = com.mezze.language.typechecker.ProgramIndex.build(resolvedModule),
                                givenParsed = resolvedModule,
                            ),
                        ).also {
                            if (asImported && !incomplete) c.verdicts[module.modulePath] = Verdict(epoch, module.identity, it)
                        }
                    }
                    c.failedWarnings.remove(module.modulePath)
                    if (!incomplete) {
                        putInGlobalCache(world, module.modulePath, typedModule)
                        // Its imports checked, or it would not have.
                        if (asImported) c.verdicts[module.modulePath] = Verdict(epoch, module.identity, null)
                        if (world == World.DEFAULT) CheckedModuleCache.save(module, typedModule, moduleResolver?.sourceTextOf(module.modulePath), resolvedModule)
                    }

                    moduleResolver?.updateModuleExports(module.modulePath, resolvedModule, typeContext)

                    ModuleTypeCheckResult.Success(typedModule)
                }
                is TypeChecker.TypeCheckResult.Failure -> {
                    val errors = moduleErrors(module, result.errors)
                    c.failedWarnings[module.modulePath] = ModuleWarnings(module.modulePath, module.filePath, null, result.warnings)
                    ModuleTypeCheckResult.Failure(errors).also {
                        if (asImported && !incomplete) c.verdicts[module.modulePath] = Verdict(epoch, module.identity, it)
                    }
                }
            }
        }
    }

    /** [errors], [module]'s check's, as its importers get them: each with where it came from. */
    private fun moduleErrors(module: LoadedModule, errors: List<TypeChecker.TypeCheckError>) = errors.mapIndexed { i, error ->
        val origin = error.origin ?: ErrorOrigin(module.modulePath, i)
        ModuleTypeCheckResult.TypeCheckError(
            modulePath = module.modulePath,
            phase = error.phase,
            message = error.message,
            loc = error.loc,
            code = error.code,
            origin = origin,
            diagnostic = if (error.origin == null) error.copy(origin = origin) else error,
        )
    }

    /** Check [module] — no cache read or written — with [importContext]: the result, and the context it started from. */
    private fun checkNow(
        module: LoadedModule,
        importContext: ModuleImportContext,
        /** Its tree less what failed to check, when it is checked again without that ([TypeChecker.TypeCheckResult.Failure.failed]). */
        without: com.mezze.language.parsedast.ParsedModule? = null,
        /** With [without]: what failed, which a fault of this check is put down to. */
        prior: FailedDeclarations? = null,
    ): Pair<TypeChecker.TypeCheckResult, TypingContext> {
        if (isTypeChecking(world, module.modulePath)) {
            val cycle = getTypeCheckingStack(world) + module.modulePath
            throw ModuleError.CircularDependency(cycle)
        }
        startTypeChecking(world, module.modulePath)
        if (without == null && !ModulePathConventions.isStdlib(module.modulePath)) com.mezze.language.typechecker.ResolverStats.checked.add(module.modulePath)
        try {
            val moduleContext = buildModuleContext(importContext)
            val typeChecker = TypeChecker.withContext(moduleContext, strictTopLevel)
            if (prior != null) { typeChecker.priorFailed = prior; typeChecker.priorModule = module.parsedModule }
            val modulePath = java.nio.file.Paths.get(module.filePath).parent ?: java.nio.file.Paths.get(".")
            val parsedModule = without ?: module.parsedModule
                ?: throw IllegalStateException("LoadedModule for '${module.modulePath}' has no parsedModule")
            return com.mezze.language.typechecker.Lowering.asImport {
                typeChecker.checkParsedModule(parsedModule, modulePath, module.modulePath)
            } to moduleContext
        } finally {
            finishTypeChecking(world, module.modulePath)
        }
    }

    private fun buildModuleContext(
        importContext: ModuleImportContext
    ): TypingContext {
        var context = baseContext
        for ((name, binding) in importContext.importedBindings) {
            val bindingKey = BindingKey.parse(name)
            val freeVars = collectFreeTypeVars(binding.type)
            if (freeVars.isEmpty()) {
                context = context.extendMono(bindingKey, binding.type, binding.modulePath, binding.contentHash)
            } else {
                val scheme = TypeScheme(
                    quantifiedVars = freeVars.toList(),
                    constraints = emptyList(),
                    type = binding.type
                )
                context = context.extendPoly(bindingKey, scheme, binding.modulePath, binding.contentHash)
            }
        }

        return context
    }

}

/**
 * What checking one project module warned of: [file] is its source, and [key] what its warnings are kept
 * under in the store ([CheckedModuleCache.keyFor]), where they are.
 */
class ModuleWarnings(val path: String, val file: String?, val key: String?, val warnings: List<TypeChecker.TypeCheckWarning>)
