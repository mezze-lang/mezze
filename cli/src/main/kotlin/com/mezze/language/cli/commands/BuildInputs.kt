package com.mezze.language.cli.commands

import com.mezze.language.cli.commands.CheckReplay.Stat
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * What a `mez build` compiled from, so the next one can tell whether any of it
 * is different now.
 *
 * THE BUG THIS EXISTS FOR. The IR cache ([BuildCache]) decided "nothing changed"
 * from the store's `modules` table, and the build registers there only the entry
 * and the modules it imports DIRECTLY. A module two imports away was never
 * looked at: edit it — even into a type error — and `mez build` reused the old
 * IR and shipped a jar built from the old source, while `mez check` reported the
 * error. MEASURED on a 96-module project, on main and on the new core alike.
 *
 * The inputs are the compiler, the manifest, the lowering configuration, which
 * `.mz` files the project has at all (a new file can change what an import
 * resolves to), every dependency's precompiled store, and every source the
 * compile READ, by the hash of the text it read ([com.mezze.language.typechecker.ModuleResolver.loadedSources]).
 * The record also names the IR it produced ([irDigest]), so IR some other
 * command wrote into the store since is never taken for this build's.
 *
 * A file is compared by content without being read when its [Stat] is the one
 * recorded beside its hash and it was already so a while before the compile
 * began ([Stat.settled]) — the rule [CheckReplay] uses. A file that changed while
 * it was being compiled has a newer [Stat] than the compile's start, so it is
 * read and its text found to differ from the hash the compile recorded.
 */
internal object BuildInputs {
    private const val FORMAT = "build-inputs 1"

    /** Where [app]'s record is kept. A file, not the store: the no-op check reads it before any store is open. */
    fun file(root: File, app: String): File = File(File(File(root, ".mez"), "build"), "$app.inputs")

    /** A digest of the IR a compile produced: its functions' hashes and its performer records, in order. */
    fun irDigest(functionHashes: List<String>, performerRecords: List<Array<String>>): String {
        // Sorted: the store hands them back in its own order, not the one they were written in.
        val md = MessageDigest.getInstance("SHA-256")
        for (h in functionHashes.sorted()) { md.update(h.toByteArray()); md.update('\n'.code.toByte()) }
        md.update(0)
        for (r in performerRecords.map { it.joinToString("\u0001") }.sorted()) { md.update(r.toByteArray()); md.update('\n'.code.toByte()) }
        return hex(md.digest())
    }

    /** Everything but the sources: what the record must match line for line. */
    private fun header(root: File, manifest: String, env: (String) -> String?): List<String> = listOf(
        FORMAT,
        ProjectStore.binaryIdentity,
        sha256(manifest.toByteArray()),
        BuildCache.loweringConfigKey(env),
        CheckReplay.listing(root),
        depStores(root),
    )

    /**
     * Every dependency linked under `.deps/mezze`, by canonical path (content
     * addressed: a new version is a new path), with its precompiled store's
     * [Stat] — that store's IR is served instead of the dependency's source.
     */
    private fun depStores(root: File): String {
        val mezze = File(root, ".deps/mezze")
        val dirs = mezze.listFiles()?.filter { it.isDirectory }?.map { it.canonicalFile }?.sortedBy { it.path } ?: return "-"
        val text = dirs.joinToString("\n") { d ->
            val store = DepPrecompiler.compiledStoreFile(d)
            "${d.path}\t${Stat.of(store.toPath())?.encode() ?: "-"}"
        }
        return sha256(text.toByteArray())
    }

    /**
     * Record what a compile read. [began] is when it began, as [CheckReplay.now]
     * gives it; [sources] are the files it read with the hash of the text it read.
     * A source with no hash leaves no record — the next build compiles.
     */
    fun record(
        root: File, app: String, manifest: String, began: Long,
        sources: Collection<Pair<File, String?>>, irDigest: String,
        env: (String) -> String? = System::getenv,
    ): String? = commit(root, app, prepare(root, manifest, began, sources, irDigest, env))

    /** A record worked out ([prepare]) and not yet written ([commit]): its [text] and the digest [record] returns. */
    class Prepared(val text: String, val digest: String)

    /**
     * [record]'s record worked out without writing it: a build does this beside packing, and
     * writes it ([commit]) once the IR it names is in the store. Null where [record] would
     * write nothing (a source with no hash, a failure).
     */
    fun prepare(
        root: File, manifest: String, began: Long,
        sources: Collection<Pair<File, String?>>, irDigest: String,
        env: (String) -> String? = System::getenv,
    ): Prepared? = try {
        if (sources.any { it.second == null }) null else {
            val unique = sources.associate { (file, hash) -> CheckReplay.sourceKey(file) to (file to hash!!) }
            val head = header(root, manifest, env)
            val text = buildString {
                head.forEach { appendLine(it) }
                appendLine(began)
                appendLine(irDigest)
                for ((_, fh) in unique.toSortedMap()) {
                    val (file, hash) = fh
                    appendLine("$hash\t${Stat.of(file.toPath())?.encode() ?: "-"}\t${CheckReplay.name(root, file)}")
                }
            }
            Prepared(text, inputsDigest(text.lines(), head.size))
        }
    } catch (_: Exception) {
        null
    }

    /** Write [prepared] as [app]'s record, or forget the record when there is none: the digest written, or null. */
    fun commit(root: File, app: String, prepared: Prepared?): String? {
        val f = file(root, app)
        try {
            if (prepared == null) { f.delete(); return null }
            write(f, prepared.text)
            return prepared.digest
        } catch (_: Exception) {
            // No record means the next build compiles: the safe direction.
            f.delete()
            return null
        }
    }

    /** One digest of a record's content: everything but when it was begun and how its files were looked at. */
    private fun inputsDigest(lines: List<String>, headSize: Int): String =
        sha256(lines.filterIndexed { i, l -> i != headSize && l.isNotEmpty() }.joinToString("\n") { l ->
            val f = l.split('\t'); if (f.size == 3) "${f[0]}\t${f[2]}" else l
        }.toByteArray())

    /** Forget [app]'s record: the next build compiles. */
    fun forget(root: File, app: String) {
        file(root, app).delete()
    }

    /**
     * The recorded IR digest and a digest of the inputs, when every input of
     * [app]'s last compile is what it was; null when anything differs, or there
     * is no record.
     */
    fun unchanged(root: File, app: String, manifest: String, env: (String) -> String? = System::getenv): Unchanged? {
        val lines = try {
            file(root, app).takeIf { it.isFile }?.readLines() ?: return null
        } catch (_: Exception) {
            return null
        }
        val head = header(root, manifest, env)
        if (lines.size < head.size + 2) return null
        if (lines.subList(0, head.size) != head) return null
        val since = lines[head.size].toLongOrNull() ?: return null
        val irDigest = lines[head.size + 1]
        val entries = lines.drop(head.size + 2).filter { it.isNotEmpty() }.map { line ->
            val f = line.split('\t', limit = 3)
            if (f.size != 3) return null
            Triple(f[0], Stat.decode(f[1]), File(f[2]).let { if (it.isAbsolute) it else File(root, it.path) })
        }
        if (entries.isEmpty()) return null
        val same = entries.parallelStream().allMatch { (hash, stat, file) ->
            val path = file.toPath()
            val now = Stat.of(path) ?: return@allMatch false
            if (!CheckReplay.hashAll && now == stat && now.settled(since)) return@allMatch true
            try {
                sha256(Files.readAllBytes(path)) == hash
            } catch (_: java.io.IOException) {
                false
            }
        }
        if (!same) return null
        return Unchanged(irDigest, inputsDigest(lines, head.size))
    }

    /** [irDigest]: the IR the recorded compile produced. [inputs]: one digest of everything it read. */
    data class Unchanged(val irDigest: String, val inputs: String)

    internal fun write(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(b: ByteArray): String = java.util.HexFormat.of().formatHex(b)
}
