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
        val (entryImports, imports) = projectImports(entry, world)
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
                    // (Not one whose trees live in the store: the entry's pass reads none of its tree.)
                    try { if (ModuleResolver.peekFromCache(world, path)?.released == null) ModuleResolver.getFromCache(world, path) } catch (_: Exception) { /* the entry's pass meets it, and says */ }
                }
            }
        }
        lastCheckedAhead = inOrder(imports, n, { reads.value }) { path -> checkOne(path, loader, checker) }
        for (r in reads.value) try { r.get() } catch (_: Exception) { }
    }

    /**
     * The project modules [entry] reaches, each with the project modules it imports, and those it imports
     * itself. Worked out apart from the check: the snapshot of the world it reads holds every module as it
     * was then, trees and all, and kept for the check it held each one long after the world let it go
     * (MEASURED, 16x cold, JVM: 147 MB of a 724 MB live heap).
     */
    private fun projectImports(entry: ParsedModule, world: World): Pair<List<String>, LinkedHashMap<String, Set<String>>> {
        // Only each module's own fields are read, so no restored tree need be.
        val modules = ModuleResolver.snapshotUnread(world)

        // The project modules the entry reaches, each with the project modules it
        // imports. The stdlib is precompiled, and a dependency package resolves
        // through its own root — both are left to the import path.
        fun isProject(path: String): Boolean {
            val m = modules[path] ?: return false
            // A member of an import cycle is an error the entry's pass reports.
            return eligible(path, m)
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
        return entryImports to imports
    }

    /** Each of [paths] with those of them it imports; null when one is not in [world]. */
    private fun importsAmong(paths: Set<String>, world: World): LinkedHashMap<String, Set<String>>? {
        val modules = ModuleResolver.snapshotUnread(world)
        val imports = LinkedHashMap<String, Set<String>>()
        for (p in paths) imports[p] = (modules[p] ?: return null).stampedAgainst.keys.filterTo(LinkedHashSet()) { it in paths && it != p }
        return imports
    }

    /**
     * Check exactly [paths] — project modules, stamped and current — each once
     * those of them it imports are: [threads] at a time, or one after another on
     * this thread. Whether every one of them checks; one that does not holds back
     * what imports it, and is left unreported.
     */
    internal fun checkThese(paths: Set<String>, world: World, loader: ModuleLoader, checker: () -> ModuleTypeChecker): Boolean {
        // Worked out apart, so the world's snapshot is not held through the check (see [projectImports]).
        val imports = importsAmong(paths, world) ?: return false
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

    /**
     * Checks project modules while the rest of the program is still being
     * stamped: told of each module as it is stamped ([stamped]), it checks one
     * once every project module that one imports has passed here. What it has
     * not checked by [finish] — a module that failed and what imports it, one
     * not told of, one in an import cycle — is left to [checkAhead], which finds
     * the rest checked.
     *
     * [lock] guards everything below it; nothing is waited for under it but by
     * [finish], which the stamping thread calls only once stamping is over, and
     * holding no lock of the resolver's.
     */
    internal class Early(private val world: World, private val n: Int, private val loader: ModuleLoader, private val checker: () -> ModuleTypeChecker) {
        private val pool by lazy { com.mezze.language.typechecker.MezzeExecutors.newPool("module-checker", n, STACK_BYTES) }
        private val lock = Object()
        private val told = HashSet<String>()
        private val passed = HashSet<String>()
        /** Told of, not started: the project modules each still waits for. */
        private val waiting = HashMap<String, MutableSet<String>>()
        private val importers = HashMap<String, MutableList<String>>()
        private var inFlight = 0
        private var started = 0
        private var finished = false

        /** [path] is stamped, cached and current, as is every module it imports. Never waits. */
        fun stamped(path: String) {
            val module = ModuleResolver.peekFromCache(world, path) ?: return
            if (!eligible(path, module)) return
            val imports = module.stampedAgainst.filter { (dep, was) -> was != null && dep != path && !ModulePathConventions.isStdlib(dep) }.keys
            synchronized(lock) {
                if (finished || !told.add(path)) return
                val left = imports.filterTo(HashSet()) { it !in passed }
                if (left.isEmpty()) return start(path)
                waiting[path] = left
                for (d in left) importers.getOrPut(d) { ArrayList() } += path
            }
        }

        private fun start(path: String) {
            inFlight++
            started++
            pool.execute {
                val ok = try {
                    checkOne(path, loader, checker)
                } catch (e: Throwable) {
                    // Left to the entry's pass, which reports it where it belongs.
                    false
                }
                synchronized(lock) {
                    if (ok) {
                        passed.add(path)
                        for (importer in importers.remove(path).orEmpty()) {
                            val left = waiting[importer] ?: continue
                            left.remove(path)
                            if (left.isEmpty()) {
                                waiting.remove(importer)
                                if (!finished) start(importer)
                            }
                        }
                    }
                    inFlight--
                    lock.notifyAll()
                }
            }
        }

        /** Start nothing more, and wait for what is being checked. Safe to call again. */
        fun finish() {
            synchronized(lock) {
                if (!finished) lastStartedEarly = started
                finished = true
                while (inFlight > 0) lock.wait()
                if (started > 0) pool.shutdown()
            }
        }
    }

    /** How many modules the last [Early] started checking before the program's stamping was over. */
    @Volatile
    var lastStartedEarly: Int = 0
        private set

    /** An [Early] for a program checked on [threads] threads; null where modules are checked one at a time. */
    internal fun early(world: World, loader: () -> ModuleLoader, checker: (ModuleLoader) -> ModuleTypeChecker): Early? {
        val n = threads
        if (n <= 1 || !com.mezze.language.typechecker.MezzeExecutors.platformThreadsAvailable) return null
        // Only where the stdlib is read from the snapshot: stamped from source, a stdlib module a check
        // asks for is stamped by a pass, and the check would wait for the one under way.
        if (System.getProperty("mezze.stdlib.force-recompile") == "1" || !com.mezze.language.stdlib.StdlibSnapshotFile.bundled) return null
        val l = loader()
        return Early(world, n, l) { checker(l) }
    }

    /** A project module that is checked ahead of the entry: not the stdlib's, a dependency package's, or one of an import cycle. */
    private fun eligible(path: String, m: com.mezze.language.typechecker.Module): Boolean =
        !ModulePathConventions.isStdlib(path) && "/.deps/" !in m.filePath.replace('\\', '/') && m.groupSources.isEmpty()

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
