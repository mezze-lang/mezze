package com.mezze.language.typechecker.module

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.World

/**
 * Checks a program's project modules before its entry does, many at a time.
 *
 * A module is checked once every project module it imports is: the modules
 * that do not import each other run in parallel. Each is checked exactly as an
 * import would check it, into the world's module cache — so when the entry
 * then resolves its imports one by one, it finds them checked.
 *
 * Only what can be checked ahead safely is: a module that fails, or is part of
 * an import cycle, is left — with everything that imports it — to the entry's
 * own pass, which checks it in order and reports what is wrong exactly as it
 * always has.
 *
 * Off unless a command sets [threads]: `mez check` does.
 */
object ParallelModuleChecker {
    /** How many modules to check at once; 1 or less is off. */
    @Volatile
    var threads: Int = 0

    /** How many modules the last [checkAhead] checked. */
    @Volatile
    var lastCheckedAhead: Int = 0
        private set

    /** Each worker's stack: checking recurses once per level of an expression. */
    private const val STACK_BYTES = 1L shl 30

    internal fun checkAhead(entry: ParsedModule, world: World, loader: ModuleLoader, checker: () -> ModuleTypeChecker) {
        val n = threads
        lastCheckedAhead = 0
        if (n <= 1) return
        // Only each module's own fields are read, so no restored tree need be.
        val modules = ModuleResolver.snapshotUnread(world)

        // The project modules the entry reaches, each with the project modules it
        // imports. The stdlib is precompiled, and a dependency package resolves
        // through its own root — both are left to the import path.
        fun isProject(path: String): Boolean {
            val m = modules[path] ?: return false
            // A member of an import cycle is an error the entry's pass reports.
            return !ModulePathConventions.isStdlib(path) && "/.deps/" !in m.filePath.replace('\\', '/') &&
                m.groupSources.isEmpty()
        }
        val imports = LinkedHashMap<String, Set<String>>()
        val entryImports = ModuleIdentity.dependencies(entry).map { it.joinToString("::") }.filter(::isProject)
        val queue = ArrayDeque(entryImports)
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            if (path in imports) continue
            val module = modules.getValue(path)
            val deps = module.stampedAgainst.keys.filter(::isProject).toSet()
            imports[path] = deps
            queue.addAll(deps)
        }
        if (imports.size < 2) return
        // Every module looks itself up in the cache store first: open it now,
        // beside the work, rather than with every worker waiting on it.
        ModuleResolver.cacheStore?.let { store ->
            if (com.mezze.language.typechecker.MezzeExecutors.platformThreadsAvailable)
                Thread { store.value }.apply { isDaemon = true }.start()
            else store.value
        }

        val reads = lazy {
            // The entry's pass loads each module it imports, tree and all: read those
            // trees meanwhile, many at a time — after an edit the workers have little
            // to do, and reading them one after another grew with the entry's imports.
            entryImports.map { path ->
                com.mezze.language.typechecker.ModuleParsePool.executor.submit {
                    try { ModuleResolver.getFromCache(world, path) } catch (_: Exception) { /* the entry's pass meets it, and says */ }
                }
            }
        }
        lastCheckedAhead = inOrder(imports, n, { reads.value }) { path -> checkOne(path, loader, checker) }
        for (r in reads.value) try { r.get() } catch (_: Exception) { }
    }

    /**
     * Check exactly [paths] — project modules, stamped and current — each once
     * those of them it imports are: [threads] at a time, or one after another on
     * this thread. Whether every one of them checks; one that does not holds back
     * what imports it, and is left unreported.
     */
    internal fun checkThese(paths: Set<String>, world: World, loader: ModuleLoader, checker: () -> ModuleTypeChecker): Boolean {
        val modules = ModuleResolver.snapshotUnread(world)
        val imports = LinkedHashMap<String, Set<String>>()
        for (p in paths) imports[p] = (modules[p] ?: return false).stampedAgainst.keys.filterTo(LinkedHashSet()) { it in paths && it != p }
        val n = threads
        if (n > 1 && imports.size > 1 && com.mezze.language.typechecker.MezzeExecutors.platformThreadsAvailable)
            return inOrder(imports, n, {}) { path -> checkOne(path, loader, checker) } == imports.size
        // One after another, each after what it imports.
        val done = HashSet<String>()
        val entered = HashSet<String>()
        fun visit(p: String): Boolean {
            if (p in done) return true
            if (!entered.add(p)) return false   // they import each other
            for (d in imports.getValue(p)) if (!visit(d)) return false
            val ok = try { checkOne(p, loader, checker) } catch (e: Throwable) { false }
            if (ok) done.add(p)
            return ok
        }
        return imports.keys.all(::visit)
    }

    /**
     * Run [check] for every key of [imports], each once every module it [imports]
     * has passed, [n] at a time; [started] runs on this thread once the first are
     * under way. How many passed: one that fails, or throws, holds back everything
     * importing it, as modules importing each other hold each other back.
     */
    private fun inOrder(imports: Map<String, Set<String>>, n: Int, started: () -> Unit, check: (String) -> Boolean): Int {
        val waitingOn = HashMap<String, Int>()
        val importers = HashMap<String, MutableList<String>>()
        for ((path, deps) in imports) {
            waitingOn[path] = deps.size
            for (d in deps) importers.getOrPut(d) { ArrayList() } += path
        }

        val pool = com.mezze.language.typechecker.MezzeExecutors.newPool("module-checker", n, STACK_BYTES)
        val lock = Object()
        var inFlight = 0
        var passed = 0
        fun start(path: String) {
            inFlight++
            pool.execute {
                val ok = try {
                    check(path)
                } catch (e: Throwable) {
                    // Left to the entry's pass, which reports it where it belongs.
                    false
                }
                synchronized(lock) {
                    // A module that failed holds back everything importing it.
                    if (ok) passed++
                    if (ok) for (importer in importers[path].orEmpty()) {
                        val left = waitingOn.getValue(importer) - 1
                        waitingOn[importer] = left
                        if (left == 0) start(importer)
                    }
                    inFlight--
                    lock.notifyAll()
                }
            }
        }
        try {
            synchronized(lock) {
                // Modules in an import cycle never reach zero: they wait for each
                // other, and stay with the entry's pass.
                for ((path, count) in waitingOn) if (count == 0) start(path)
            }
            started()
            synchronized(lock) {
                while (inFlight > 0) lock.wait()
                return passed
            }
        } finally {
            pool.shutdown()
        }
    }

    private fun checkOne(path: String, loader: ModuleLoader, checker: () -> ModuleTypeChecker): Boolean =
        TypeChecker.asPartOfCheck {
            // A module checked before needs neither a check nor its tree: its cache entry answers by its
            // identity and source. Loading it would read the tree of every module of the project, and
            // checking it as an import would read its interface: only what something imports needs that.
            val world = loader.getResolver().world
            ModuleResolver.peekFromCache(world, path)?.takeIf { it.identity != null }?.let { raw ->
                val stub = LoadedModule(
                    path = com.mezze.language.ast.ModulePath.parse(path), filePath = raw.filePath,
                    exports = emptyMap(), dependencies = emptyList(),
                    sourceHash = raw.sourceHash, identity = raw.identity,
                )
                if (checker().alreadyChecked(stub)) return@asPartOfCheck true
            }
            val loaded = (loader.loadModule(path) as? ModuleLoadResult.Success)?.module ?: return@asPartOfCheck false
            checker().typeCheckModule(loaded) is ModuleTypeCheckResult.Success
        }
}
