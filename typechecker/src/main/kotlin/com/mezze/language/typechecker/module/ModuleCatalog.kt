package com.mezze.language.typechecker.module

import com.mezze.language.ast.ModulePathConventions
import com.mezze.language.parsedast.ParsedAbilityDecl
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.ParsedTypeDecl
import com.mezze.language.parsedast.Visibility
import com.mezze.language.typechecker.StdlibSnapshotData
import java.nio.file.Files
import java.nio.file.Path

/**
 * Which modules exist and what each one exports, by name and kind: what an import
 * diagnostic offers instead of a name or path that does not resolve.
 *
 * Read only on the error path, and fixed by the program alone — the stdlib as
 * this build carries it and the project's own source files — never by what an
 * earlier check in the same process happened to load.
 *
 * Exports here are what a module DECLARES public (its own `pub let`/`pub type`,
 * its effects, abilities and handlers, which are always exported). What it only
 * re-exports through `pub use` is not listed: that needs the module's imports
 * resolved, and a suggestion it misses costs a hint, not a wrong program.
 */
class ModuleCatalog(private val projectRoot: Path?) {

    /** One exported name of a module: the name and what it is. */
    data class Export(val name: String, val kind: ExportedItemType)

    /** Every module a `use` can name, as `a::b::c`. */
    val modules: Set<String> by lazy { stdlibModules + projectModules.keys }

    /** The project's own modules, by path, to the file each lives in. */
    private val projectModules: Map<String, Path> by lazy { projectRoot?.let { scanProject(it) } ?: emptyMap() }

    /** What [modulePath] exports, or null when there is no such module. */
    fun exportsOf(modulePath: String): List<Export>? {
        if (ModulePathConventions.isStdlib(modulePath)) return stdlibExports[modulePath]
        val file = projectModules[modulePath] ?: return null
        return projectExports(file)
    }

    /** Every module that exports [name], with what it is there: the stdlib's first, each set by path. */
    fun exportersOf(name: String): List<Pair<String, ExportedItemType>> {
        val out = mutableListOf<Pair<String, ExportedItemType>>()
        for (m in stdlibModules.sorted()) stdlibExports[m]?.firstOrNull { it.name == name }?.let { out += m to it.kind }
        for (m in projectModules.keys.sorted()) exportsOf(m)?.firstOrNull { it.name == name }?.let { out += m to it.kind }
        return out
    }

    /**
     * The names written one segment below [prefix] — the modules and folders a
     * `use` path may continue with. An empty [prefix] gives the top level: `std`
     * and the project's own top-level modules and folders.
     */
    fun childrenOf(prefix: List<String>): Set<String> {
        val out = sortedSetOf<String>()
        for (m in modules) {
            val segs = m.split("::")
            if (segs.size > prefix.size && segs.subList(0, prefix.size) == prefix) out += segs[prefix.size]
        }
        return out
    }

    /** Whether [path] is a module or a folder of modules. */
    fun isModuleOrFolder(path: List<String>): Boolean =
        path.joinToString("::") in modules || childrenOf(path).isNotEmpty()

    // ── the project ──────────────────────────────────────────────────────────

    private fun projectExports(file: Path): List<Export>? {
        val stamp = runCatching { Files.getLastModifiedTime(file).toMillis() to Files.size(file) }.getOrNull() ?: return null
        parsedExports[file]?.let { (s, e) -> if (s == stamp) return e }
        val parsed = runCatching {
            com.mezze.language.parser.MezzeParser().parseParsedModule(Files.readString(file), file.toString())
        }.getOrNull() ?: return null
        val exports = declaredExports(parsed)
        parsedExports[file] = stamp to exports
        return exports
    }

    companion object {
        /** A module whose file has not changed is not parsed again. */
        private val parsedExports = java.util.concurrent.ConcurrentHashMap<Path, Pair<Pair<Long, Long>, List<Export>>>()

        /** No project is read further than this many files: past it, a suggestion is not worth the walk. */
        private const val MAX_PROJECT_FILES = 2000

        /**
         * The modules a project's files are: `src/` and `lib/` at any depth, and the
         * `.mz` files beside `Mezze.toml` — the roots the resolver searches. A file
         * read by a frontend (`q.sql.mz`) is the module `q`.
         */
        private fun scanProject(root: Path): Map<String, Path> {
            val out = sortedMapOf<String, Path>()
            var budget = MAX_PROJECT_FILES
            fun add(base: Path, file: Path) {
                val rel = base.relativize(file).map { it.toString() }
                val segs = rel.dropLast(1) + rel.last().substringBefore('.')
                if (segs.any { it.isEmpty() || it.startsWith(".") || !it.first().isLetter() && it.first() != '_' }) return
                out.putIfAbsent(segs.joinToString("::"), file)
            }
            for (dir in listOf(root.resolve("src"), root.resolve("lib"))) {
                if (!Files.isDirectory(dir)) continue
                runCatching {
                    Files.walk(dir).use { s ->
                        s.filter { budget > 0 && Files.isRegularFile(it) && it.fileName.toString().endsWith(".mz") }
                            .forEach { budget--; add(dir, it) }
                    }
                }
            }
            runCatching {
                Files.list(root).use { s ->
                    s.filter { budget > 0 && Files.isRegularFile(it) && it.fileName.toString().endsWith(".mz") }
                        .forEach { budget--; add(root, it) }
                }
            }
            // Each dependency, as `<package>::…`: its library entry is the package itself.
            val deps = root.resolve(".deps/mezze")
            if (Files.isDirectory(deps)) runCatching {
                Files.list(deps).use { s -> s.filter { Files.isDirectory(it) }.toList() }.forEach { depDir ->
                    val pkg = Regex("""^(.+?)-\d""").find(depDir.fileName.toString())?.groupValues?.get(1) ?: return@forEach
                    com.mezze.language.typechecker.depLibEntryFile(depDir)?.takeIf { Files.isRegularFile(it) }?.let { out.putIfAbsent(pkg, it) }
                    val src = depDir.resolve("src").takeIf { Files.isDirectory(it) } ?: depDir
                    Files.walk(src).use { w ->
                        w.filter { budget > 0 && Files.isRegularFile(it) && it.fileName.toString().endsWith(".mz") && "/.deps/" !in src.relativize(it).toString() }
                            .toList()
                    }.forEach { f ->
                        budget--
                        val rel = src.relativize(f).map { it.toString() }
                        val segs = listOf(pkg) + rel.dropLast(1) + rel.last().substringBefore('.')
                        out.putIfAbsent(segs.joinToString("::"), f)
                    }
                }
            }
            return out
        }

        /** What [module] declares public, as the resolver exports it (ModuleResolver.extractExports). */
        fun declaredExports(module: ParsedModule): List<Export> = buildList {
            val seen = HashSet<String>()
            fun put(name: String, kind: ExportedItemType) { if (seen.add(name)) add(Export(name, kind)) }
            for (d in module.decls) when (d) {
                is ParsedLetDecl -> if (d.visibility == Visibility.PUBLIC && d.isSimpleBinding) put(d.variableName, ExportedItemType.FUNCTION)
                is ParsedTypeDecl -> if (d.visibility == Visibility.PUBLIC) put(d.name, ExportedItemType.TYPE)
                is ParsedEffectDecl -> put(d.name, ExportedItemType.EFFECT)
                is ParsedAbilityDecl -> put(d.name, ExportedItemType.ABILITY)
                is ParsedPerformerDecl -> put(d.performerName, ExportedItemType.FUNCTION)
                else -> {}
            }
        }

        // ── the stdlib ────────────────────────────────────────────────────────

        /** Every stdlib module: the snapshot's, or with none, the ones `std/MANIFEST.txt` lists. */
        val stdlibModules: Set<String> by lazy {
            if (StdlibSnapshotData.present) StdlibSnapshotData.exportKinds.keys
            else manifest().map { it.first }.toSet()
        }

        /** Each stdlib module's public exports. */
        val stdlibExports: Map<String, List<Export>> by lazy {
            if (StdlibSnapshotData.present) {
                StdlibSnapshotData.exportKinds.mapValues { (_, byName) -> byName.map { (n, k) -> Export(n, k) } }
            } else {
                val loader = ModuleCatalog::class.java.classLoader
                manifest().associate { (path, resource) ->
                    val text = loader.getResourceAsStream(resource)?.bufferedReader()?.use { it.readText() }
                    path to (text?.let {
                        runCatching { declaredExports(com.mezze.language.parser.MezzeParser().parseParsedModule(it, resource)) }.getOrNull()
                    } ?: emptyList())
                }
            }
        }

        /** The manifest's modules, as (module path, resource name); private `_` modules left out. */
        private fun manifest(): List<Pair<String, String>> {
            val loader = ModuleCatalog::class.java.classLoader
            val lines = loader.getResourceAsStream("std/MANIFEST.txt")?.bufferedReader()?.use { it.readLines() } ?: return emptyList()
            return lines.filter { it.isNotBlank() && !it.substringAfterLast('/').startsWith("_") }
                .map { it.removeSuffix(".mz").replace("/", "::") to it }
        }
    }
}
