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

    /** What a passing check printed, if nothing it read has changed since; null otherwise. */
    fun replay(store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String): String? {
        val record = store.getMetadata(key(app, quiet)) ?: return null
        val split = record.indexOf("\n$OUTPUT\n")
        if (split < 0) return null
        val lines = record.substring(0, split).lines()
        if (lines.size < 3) return null
        if (lines[0] != ProjectStore.binaryIdentity) return null
        if (lines[1] != sha256(manifest)) return null
        if (lines[2] != listing(root)) return null
        // Every file read and hashed at once: a project is many small files, and one after another they were most of the replay.
        val unchanged = lines.drop(3).parallelStream().allMatch { line ->
            val tab = line.indexOf('\t')
            if (tab < 0) return@allMatch false
            val file = File(line.substring(tab + 1)).let { if (it.isAbsolute) it else File(root, it.path) }
            try {
                file.isFile && sha256(Files.readString(file.toPath())) == line.substring(0, tab)
            } catch (_: java.io.IOException) {
                false   // unreadable now: the check runs, and says why
            }
        }
        if (!unchanged) return null
        return record.substring(split + OUTPUT.length + 2)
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
     *  absolute path, since no relative form names it. */
    fun record(store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String, files: Collection<File>, output: String) {
        val rootAbs = root.absoluteFile
        val text = buildString {
            appendLine(ProjectStore.binaryIdentity)
            appendLine(sha256(manifest))
            appendLine(listing(root))
            // Hashed at once, as a replay compares them.
            val sorted = files.map { it.absoluteFile }.distinct().sortedBy { it.path }
            val hashes = sorted.parallelStream().map { sha256(Files.readString(it.toPath())) }.toList()
            for ((f, hash) in sorted.zip(hashes)) {
                val recorded = if (f.startsWith(rootAbs)) f.relativeTo(rootAbs).path else f.path
                appendLine("$hash\t$recorded")
            }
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
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
