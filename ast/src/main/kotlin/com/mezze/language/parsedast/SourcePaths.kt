package com.mezze.language.parsedast

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The name a source file goes by in everything a build keeps — [Loc.file], a
 * function's `sourceFile`, the store's blobs, the app's IR — and the file a name
 * stands for.
 *
 * A name is RELATIVE TO THE PROJECT (the directory holding `Mezze.toml`), never
 * where the project happens to be on disk: the same project built in two places
 * keeps the same bytes, and a module two apps of one project share is the same
 * bytes in both.
 *  - a project file: its path from the project root, `src/util/parse.mz`;
 *  - a dependency's file: `<package>@<version>/` and its path in the package,
 *    `json@0.5.1/src/parse.mz` — never the `.deps` directory it is unpacked in;
 *  - a standard library file: `std/` and its path in the library, `std/collections/list.mz` —
 *    never the directory it was unpacked into ([stdlibDir]);
 *  - anything else (no project around it): as given.
 *
 * Whoever needs the FILE (a snippet, a debugger's source, a watch) resolves the
 * name against the project root at run time ([resolve]).
 */
object SourcePaths {
    /** Where a project's dependencies are unpacked, each in `<package>-<version>`. */
    private const val DEPS = ".deps"

    /** Project roots this process has worked in, for a reader that has a name but no root ([resolve] without one). */
    private val roots = java.util.concurrent.ConcurrentHashMap.newKeySet<Path>()

    /** Remember [root] as a project this process works in. */
    fun register(root: Path) {
        roots.add(root.toAbsolutePath().normalize())
    }

    /**
     * Where the standard library's sources are unpacked for this process, a file per module at its
     * resource path (`<this>/std/int.mz`). Asked each time, never kept: a native image would keep
     * the temporary directory of the machine that built it.
     */
    fun stdlibDir(): Path = Paths.get(System.getProperty("java.io.tmpdir"), "mezze-stdlib-cache", "stdlib").toAbsolutePath().normalize()

    /** The name of [file] in the project rooted at [root] (see the class comment); null [root]: outside any project. */
    fun name(file: Path, root: Path?): String {
        val abs = file.toAbsolutePath().normalize()
        dependencyName(abs)?.let { return it }
        stdlibName(abs)?.let { return it }
        val r = root?.toAbsolutePath()?.normalize() ?: return abs.toString()
        return if (abs.startsWith(r) && abs != r) r.relativize(abs).joinToString("/") else abs.toString()
    }

    /** [name] of a path given as a string; a string that is not a path is kept. */
    fun name(file: String, root: Path): String = try {
        if (file.isEmpty() || file.startsWith("<")) file else name(Paths.get(file), root)
    } catch (_: Exception) {
        file
    }

    /**
     * [name] of a path as something recorded it: an absolute path is named; one that is a name
     * already (relative, `<…>`, empty) is kept as it is — never resolved against the working directory.
     */
    fun nameOf(file: String, root: Path?): String {
        if (file.isEmpty() || file.startsWith("<")) return file
        val p = try { Paths.get(file) } catch (_: Exception) { return file }
        return if (p.isAbsolute) name(p, root) else file
    }

    /** `pkg@ver/rest` for a file under a `.deps/<registry>/<pkg>-<ver>/` directory; null otherwise. */
    private fun dependencyName(abs: Path): String? {
        val parts = abs.map { it.toString() }
        val at = parts.lastIndexOf(DEPS)
        if (at < 0 || at + 3 >= parts.size) return null
        val dir = parts[at + 2]
        val dash = (1 until dir.length).firstOrNull { dir[it - 1] == '-' && dir[it].isDigit() }?.minus(1) ?: return null
        return dir.substring(0, dash) + "@" + dir.substring(dash + 1) + "/" + parts.drop(at + 3).joinToString("/")
    }

    /** `std/rest` for a file under [stdlibDir]; null otherwise. */
    private fun stdlibName(abs: Path): String? {
        val dir = stdlibDir()
        if (!abs.startsWith(dir) || abs == dir) return null
        val rel = dir.relativize(abs).joinToString("/")
        return if (rel.startsWith(STD)) rel else null
    }

    private const val STD = "std/"

    private val DEP_NAME = Regex("""^([^/@]+)@([^/]+)/(.+)$""")

    /**
     * The file [name] stands for in the project rooted at [root]: an absolute name
     * as it is; a dependency's under the project's `.deps`; a project file under
     * [root]. Null [root]: the first project this process registered where the
     * file exists, else the working directory.
     */
    fun resolve(name: String, root: Path?): Path {
        val p = try { Paths.get(name) } catch (_: Exception) { return Paths.get(name.replace('\u0000', '_')) }
        if (p.isAbsolute) return p
        if (name.startsWith(STD)) stdlibDir().resolve(p).normalize().takeIf { Files.isRegularFile(it) }?.let { return it }
        if (root != null) return under(name, p, root.toAbsolutePath().normalize())
        for (r in roots) under(name, p, r).takeIf { Files.isRegularFile(it) }?.let { return it }
        return p.toAbsolutePath()
    }

    private fun under(name: String, p: Path, root: Path): Path {
        DEP_NAME.matchEntire(name)?.let { m ->
            val registries = try { Files.list(root.resolve(DEPS)).use { s -> s.toList() } } catch (_: Exception) { emptyList() }
            for (reg in registries) {
                val f = reg.resolve("${m.groupValues[1]}-${m.groupValues[2]}").resolve(m.groupValues[3])
                if (Files.isRegularFile(f)) return f
            }
        }
        return root.resolve(p).normalize()
    }

    /**
     * The project root of [file]: the nearest directory above it holding a
     * `Mezze.toml` — outside any `.deps` (a dependency's names are the
     * project's) — or null when there is none.
     */
    fun projectRootOf(file: Path): Path? {
        var dir: Path? = file.toAbsolutePath().normalize().parent
        val outside = dir?.let { d -> d.map { it.toString() }.indexOf(DEPS).takeIf { it > 0 }?.let { i -> d.root.resolve(d.subpath(0, i)) } }
        if (outside != null) dir = outside
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("Mezze.toml"))) return dir
            dir = dir.parent
        }
        return null
    }
}
