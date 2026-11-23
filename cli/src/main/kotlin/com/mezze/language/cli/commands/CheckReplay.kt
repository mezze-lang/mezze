package com.mezze.language.cli.commands

import com.mezze.language.store.MezzeStore
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * A check none of whose inputs changed since the last one that passed: its
 * output again, without checking anything.
 *
 * The inputs are the compiler, the manifest, every source file the check read
 * — by content — and which `.mz` files the project has at all, since a new file
 * can change what an import resolves to. A passing check records them with
 * what it printed, in the project store; the next check compares them first.
 * Anything different and the check runs as always.
 */
internal object CheckReplay {
    private const val KEY = "check-replay:"
    private const val OUTPUT = "\u0000output"
    private const val PROJECT = "\u0000project"

    /**
     * What the last passing check of this project left, held against the files
     * as they are now: the same compiler, manifest and set of `.mz` files, and
     * each source it read either as it was or in [changed].
     */
    class Last(
        /** What that check printed. */
        val output: String,
        /** Every source it read, by the name it was recorded under ([name]). */
        val files: Map<String, File>,
        /** The names of those whose file is now other text, or cannot be read. */
        val changed: Set<String>,
        /** Each of those files as read just now, by absolute normalized path: its text, and the text's hash. */
        val sources: Map<String, Pair<String, String>>,
        /** What the check kept of the project's modules for checking an edit ([record]'s `project`), if anything. */
        val project: String?,
    )

    /** What a passing check printed, if nothing it read has changed since; null otherwise. */
    fun replay(store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String): String? =
        last(store, root, app, quiet, manifest)?.takeIf { it.changed.isEmpty() }?.output

    /** The last passing check, when the compiler, the manifest and the project's set of files are what they were; null otherwise. */
    fun last(store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String): Last? {
        val record = store.getMetadata(key(app, quiet)) ?: return null
        val split = record.indexOf("\n$OUTPUT\n")
        if (split < 0) return null
        val projectAt = record.lastIndexOf("\n$PROJECT\n", split)
        val lines = record.substring(0, if (projectAt < 0) split else projectAt).lines()
        if (lines.size < 3) return null
        if (lines[0] != ProjectStore.binaryIdentity) return null
        if (lines[1] != sha256(manifest)) return null
        if (lines[2] != listing(root)) return null
        val recorded = lines.drop(3).map { line ->
            val tab = line.indexOf('\t')
            if (tab < 0) return null
            line.substring(0, tab) to line.substring(tab + 1)
        }
        // Every file read and hashed at once: a project is many small files, and one after another they were most of the replay.
        val read = recorded.parallelStream().map { (_, name) ->
            val file = File(name).let { if (it.isAbsolute) it else File(root, it.path) }
            try {
                if (file.isFile) Files.readString(file.toPath()).let { it to sha256(it) } else null
            } catch (_: java.io.IOException) {
                null   // unreadable now: the check runs, and says why
            }
        }.toList()
        val files = LinkedHashMap<String, File>()
        val changed = LinkedHashSet<String>()
        val sources = HashMap<String, Pair<String, String>>()
        recorded.forEachIndexed { i, (hash, name) ->
            val file = File(name).let { if (it.isAbsolute) it else File(root, it.path) }
            files[name] = file
            val now = read[i]
            if (now == null || now.second != hash) changed += name
            if (now != null) sources[sourceKey(file)] = now
        }
        val project = if (projectAt < 0) null else record.substring(projectAt + PROJECT.length + 2, split)
        return Last(record.substring(split + OUTPUT.length + 2), files, changed, sources, project)
    }

    /** What a source file read for a check is kept under in [Last.sources]. */
    fun sourceKey(file: File): String = file.toPath().toAbsolutePath().normalize().toString()

    /** What [file] is recorded as: its path from [root], or — outside it — its absolute path. */
    fun name(root: File, file: File): String {
        val rootAbs = root.absoluteFile
        val f = file.absoluteFile
        return if (f.startsWith(rootAbs)) f.relativeTo(rootAbs).path else f.path
    }

    /** Record a passing check: [files] are the sources it read, [output] what it printed.
     *
     *  A project file is recorded RELATIVE to [root]. The record travels with
     *  `.mez` — copy or move the project and it comes along — and an absolute path
     *  would make the replay re-verify the ORIGINAL directory's files, which still
     *  match themselves: a copied project then replayed the original's result for
     *  sources that said something else. MEASURED: a copied project whose
     *  `src/app.mz` had gained a V0406 error still printed "Check passed" until
     *  `.mez` was deleted. A file outside the root (none today) keeps its
     *  absolute path, since no relative form names it.
     *
     *  [sources] are files already read for this check ([Last.sources]): one of
     *  them is recorded as the text the check read, not read again. [project] is
     *  kept as it is, for [Last.project]. */
    fun record(
        store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String, files: Collection<File>, output: String,
        project: String? = null, sources: Map<String, Pair<String, String>>? = null,
    ) {
        val text = buildString {
            appendLine(ProjectStore.binaryIdentity)
            appendLine(sha256(manifest))
            appendLine(listing(root))
            // Hashed at once, as a replay compares them.
            val sorted = files.map { it.absoluteFile }.distinct().sortedBy { it.path }
            val hashes = sorted.parallelStream().map { sources?.get(sourceKey(it))?.second ?: sha256(Files.readString(it.toPath())) }.toList()
            for ((f, hash) in sorted.zip(hashes)) appendLine("$hash\t${name(root, f)}")
            if (project != null) append(PROJECT).append('\n').append(project).append('\n')
            append(OUTPUT).append('\n').append(output)
        }
        store.setMetadata(key(app, quiet), text)
    }

    /** Whether a manifest or source file of the project was written after [since] (a time in epoch milliseconds). */
    fun touchedSince(root: File, since: Long): Boolean = walk(root).any { it.lastModified() > since }

    private fun key(app: String, quiet: Boolean) = "$KEY$app:${if (quiet) "quiet" else "text"}"

    /** Every `.mz` file the project has, as one hash. */
    private fun listing(root: File): String {
        val names = walk(root)
            .filter { it.name.endsWith(".mz") }
            .map { it.relativeTo(root).path }
            .sorted()
            .joinToString("\n")
        return sha256(names)
    }

    /** The project's `.mz` files and manifest. */
    private fun walk(root: File): Sequence<File> {
        val skip = setOf(".mez", ".git", "build", "node_modules", "target")
        return root.walkTopDown()
            .onEnter { it == root || it.name !in skip }
            .filter { it.isFile && (it.name.endsWith(".mz") || it.name == "Mezze.toml") }
    }

    private fun sha256(text: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
}
