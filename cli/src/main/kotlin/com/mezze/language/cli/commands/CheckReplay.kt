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
 *
 * A file is compared by content without being read when its [Stat] — size,
 * modification and change times, which file it is — is what was recorded
 * beside its hash, and was already so a while before the record was begun
 * ([settled]): a file written within the times' granularity of being read may
 * be written again without its times moving, so such a file is read and hashed
 * until a later record finds it settled. `MEZZE_CHECK_HASH=full` reads and
 * hashes every file ([hashAll]).
 */
internal object CheckReplay {
    private const val KEY = "check-replay:"
    private const val FORMAT = "check-replay 6"
    private const val OUTPUT = "\u0000output"
    private const val PROJECT = "\u0000project"
    private const val WARNED = "\u0000warned"

    /** How long before a record was begun a file must have last been written for its [Stat] to vouch for it: a filesystem's times can be as coarse as 2 s. */
    private const val SETTLE_NANOS = 2_000_000_000L

    /** Whether every file is read and hashed, whatever its [Stat] says: `MEZZE_CHECK_HASH=full`. */
    val hashAll: Boolean get() = System.getenv("MEZZE_CHECK_HASH") == "full"

    /**
     * What a file is, short of its content: size, modification and status-change
     * times in nanoseconds, and which file it is (device and inode where the
     * filesystem says). A file written, moved over, or given other times is
     * another [Stat] — save for a write within the times' granularity, which
     * [settled] answers for.
     */
    data class Stat(val size: Long, val modified: Long, val changed: Long, val key: String) {
        /** Whether the file was last written at least [SETTLE_NANOS] before [since]: only then does an equal [Stat] say it is unchanged. */
        fun settled(since: Long): Boolean = maxOf(modified, changed) < since - SETTLE_NANOS

        fun encode(): String = "$size,$modified,$changed,$key"

        companion object {
            fun decode(text: String): Stat? {
                val f = text.split(',', limit = 4)
                if (f.size != 4) return null
                return Stat(f[0].toLongOrNull() ?: return null, f[1].toLongOrNull() ?: return null, f[2].toLongOrNull() ?: return null, f[3])
            }

            /** [path]'s [Stat] (following a link to its target), or null for no regular file there. */
            fun of(path: java.nio.file.Path): Stat? = try {
                val a = Files.readAttributes(path, "unix:size,lastModifiedTime,ctime,dev,ino,isRegularFile")
                if (a["isRegularFile"] != true) null
                else Stat(a["size"] as Long, nanos(a["lastModifiedTime"]), nanos(a["ctime"]), "${a["dev"]}:${a["ino"]}")
            } catch (_: UnsupportedOperationException) {
                basic(path)
            } catch (_: IllegalArgumentException) {
                basic(path)
            } catch (_: java.io.IOException) {
                null
            }

            /** Where there is no unix view: no change time, and the key the filesystem gives, if any. */
            private fun basic(path: java.nio.file.Path): Stat? = try {
                val a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
                if (!a.isRegularFile) null
                else nanos(a.lastModifiedTime()).let { Stat(a.size(), it, it, a.fileKey()?.toString().orEmpty().replace('\t', ' ').replace('\n', ' ')) }
            } catch (_: java.io.IOException) {
                null
            }

            private fun nanos(time: Any?): Long = (time as java.nio.file.attribute.FileTime).to(java.util.concurrent.TimeUnit.NANOSECONDS)
        }
    }

    /** Now, as a record is begun: in nanoseconds since the epoch, as [Stat] times are. */
    fun now(): Long = java.time.Instant.now().let { it.epochSecond * 1_000_000_000L + it.nano }

    /**
     * What the last passing check of this project left, held against the files
     * as they are now: the same compiler, manifest and set of `.mz` files, and
     * each source it read either as it was or in [changed].
     */
    class Last(
        /** What that check printed of the program itself: its warnings and its summary. */
        val own: String,
        /** Where each other project module's warnings it printed are kept, by module path: one with none is not listed. */
        val warned: Map<String, Warned>,
        /** Every source it read, by the name it was recorded under ([name]). */
        val files: Map<String, File>,
        /** The names of those whose file is now other text, or cannot be read. */
        val changed: Set<String>,
        /** Each of those files that is there, by absolute normalized path: its hash, and its text — read only if its [Stat] did not vouch for it. */
        val sources: Map<String, com.mezze.language.typechecker.KnownSource>,
        /** Each of those files' [Stat], taken before it was read, by absolute normalized path. */
        val stats: Map<String, Stat>,
        /** What the check kept of the project's modules for checking an edit ([record]'s `project`), if anything. */
        val project: String?,
    )

    /**
     * A project module's warnings as a record keeps them: not their text, but where the store keeps their
     * rows — the [key] they were put under, and how many there are — and the module's [file], which a
     * row's location stands for when it has none of its own.
     */
    class Warned(val key: String, val count: Int, val file: String?)

    /** Where a record is kept: a key's text, or null for none. */
    interface Records {
        fun get(key: String): String?
        fun set(key: String, text: String)
    }

    /** Records kept as the project store's metadata. */
    class StoreRecords(private val store: MezzeStore) : Records {
        override fun get(key: String): String? = store.getMetadata(key)
        override fun set(key: String, text: String) = store.setMetadata(key, text)
    }

    /**
     * Records kept as plain files beside the project store, one per key: a check whose inputs are what they
     * were reads its record without opening the store (SQLite, its native library, its schema checks), which
     * cost more than everything else a replay does. A record is written whole and moved into place.
     */
    class FileRecords(root: File) : Records {
        private val dir = File(com.mezze.language.store.ProjectLayout.storeDir(root), "check-replay")

        fun file(key: String): File = File(dir, sha256(key).take(24))

        override fun get(key: String): String? = try {
            file(key).takeIf { it.isFile }?.readText()
        } catch (_: java.io.IOException) {
            null
        }

        override fun set(key: String, text: String) {
            val target = file(key)
            if (text.isEmpty()) {
                target.delete()
                return
            }
            dir.mkdirs()
            val tmp = File.createTempFile("record", ".tmp", dir)
            try {
                tmp.writeText(text)
                Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
        }
    }

    /** When [app]'s record was last written, in epoch milliseconds; 0 for none. */
    fun recordedAt(records: FileRecords, app: String, quiet: Boolean): Long = records.file(key(app, quiet)).lastModified()

    fun last(store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String, full: Boolean = hashAll, scan: Scan? = null): Last? =
        last(StoreRecords(store), root, app, quiet, manifest, full, scan)

    fun record(
        store: MezzeStore, root: File, app: String, quiet: Boolean, manifest: String, files: Collection<File>, output: String,
        since: Long, project: String? = null, sources: Map<String, com.mezze.language.typechecker.KnownSource>? = null,
        stats: Map<String, Stat>? = null,
    ) = record(StoreRecords(store), root, app, quiet, manifest, files, output, since, project, sources, stats)

    fun forget(store: MezzeStore, app: String, quiet: Boolean) = forget(StoreRecords(store), app, quiet)

    /**
     * The last passing check, when the compiler, the manifest and the project's
     * set of files are what they were; null otherwise. A file whose [Stat] is the
     * one recorded, and [Stat.settled] before that record was begun, is taken to
     * be unchanged without being read — unless [full].
     */
    fun last(
        records: Records, root: File, app: String, quiet: Boolean, manifest: String, full: Boolean = hashAll, scan: Scan? = null,
        /** The record's text, where it was read already ([text]). */
        recordText: String? = null,
        /** Told, before the files are compared, that the record names modules' warnings: the store will be read for them. */
        warns: () -> Unit = {},
    ): Last? {
        val record = recordText ?: records.get(key(app, quiet)) ?: return null
        val split = record.indexOf("\n$OUTPUT\n")
        if (split < 0) return null
        val warnedAt = record.lastIndexOf("\n$WARNED\n", split)
        if (warnedAt < 0) return null
        val projectAt = record.lastIndexOf("\n$PROJECT\n", warnedAt)
        val lines = record.substring(0, if (projectAt < 0) warnedAt else projectAt).lines()
        if (lines.size < 5) return null
        if (lines[0] != FORMAT) return null
        if (lines[1] != ProjectStore.binaryIdentity) return null
        if (lines[2] != sha256(manifest)) return null
        val since = lines[3].toLongOrNull() ?: return null
        val warned = HashMap<String, Warned>()
        // A line each: the module's path, its rows' key and count, and its file ("-" for none).
        if (warnedAt + WARNED.length + 2 < split) for (line in record.substring(warnedAt + WARNED.length + 2, split).split('\n')) {
            val f = line.split('\t')
            if (f.size != 4) return null
            warned[f[0]] = Warned(f[1], f[2].toIntOrNull() ?: return null, f[3].takeIf { it != "-" })
        }
        if (warned.isNotEmpty()) warns()
        val found = scan ?: scan(root)
        if (lines[4] != found.listing) return null
        class Entry(val hash: String, val stat: Stat?, val name: String, val file: File)
        val recorded = lines.drop(5).map { line ->
            val f = line.split('\t', limit = 3)
            if (f.size != 3) return null
            Entry(f[0], Stat.decode(f[1]), f[2], File(f[2]).let { if (it.isAbsolute) it else File(root, it.path) })
        }
        class Seen(val stat: Stat?, val source: com.mezze.language.typechecker.KnownSource?)
        // Every file at once: a project is many small files, and one after another they were most of the replay.
        // Each is looked at before it is read, so a write between the two is a [Stat] the next record will not vouch for.
        val seen = recorded.parallelStream().map { e ->
            val path = e.file.toPath()
            val stat = (found.stats[sourceKey(e.file)] ?: Stat.of(path)) ?: return@map Seen(null, null)   // gone, or no file now: the check runs, and says why
            if (!full && stat == e.stat && stat.settled(since)) return@map Seen(stat, com.mezze.language.typechecker.KnownSource.unread(path, e.hash))
            try {
                val text = Files.readString(path)
                Seen(stat, com.mezze.language.typechecker.KnownSource.read(text, sha256(text)))
            } catch (_: java.io.IOException) {
                Seen(null, null)   // unreadable now: the check runs, and says why
            }
        }.toList()
        val files = LinkedHashMap<String, File>()
        val changed = LinkedHashSet<String>()
        val sources = HashMap<String, com.mezze.language.typechecker.KnownSource>()
        val stats = HashMap<String, Stat>()
        recorded.forEachIndexed { i, e ->
            files[e.name] = e.file
            val now = seen[i]
            if (now.source == null || now.source.hash != e.hash) changed += e.name
            if (now.source != null) sources[sourceKey(e.file)] = now.source
            if (now.source != null && now.stat != null) stats[sourceKey(e.file)] = now.stat
        }
        val project = if (projectAt < 0) null else record.substring(projectAt + PROJECT.length + 2, warnedAt)
        return Last(record.substring(split + OUTPUT.length + 2), warned, files, changed, sources, stats, project)
    }

    /** [app]'s record as it is kept, unread: null for none. */
    fun text(records: Records, app: String, quiet: Boolean): String? = records.get(key(app, quiet))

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
     *  [sources] are files already known to this check ([Last.sources]): one of
     *  them is recorded by the hash it is known by, not read again, with its [Stat]
     *  from [stats] — taken before it was read; without one, it has none, and the
     *  next replay reads it. Any other file is looked at, then read. [since] is when
     *  this check began looking at its files: a [Stat] vouches for a file next time
     *  only if it was settled by then. [project] is kept as it is, for [Last.project]. */
    fun record(
        records: Records, root: File, app: String, quiet: Boolean, manifest: String, files: Collection<File>, output: String,
        since: Long, project: String? = null, sources: Map<String, com.mezze.language.typechecker.KnownSource>? = null,
        stats: Map<String, Stat>? = null,
        /** The project's [listing] as a [Scan] took it before the check read anything: not walked again. */
        listed: String? = null,
        /** Where each other project module's warnings are kept, by module path ([Last.warned]). */
        warned: Map<String, Warned> = emptyMap(),
    ) {
        // A file found other than it was known to be during this check: no record, and none left from before to vouch for it.
        if (com.mezze.language.typechecker.KnownSource.contradicted.isNotEmpty()) return forget(records, app, quiet)
        val text = buildString {
            appendLine(FORMAT)
            appendLine(ProjectStore.binaryIdentity)
            appendLine(sha256(manifest))
            appendLine(since)
            appendLine(listed ?: listing(root))
            // Hashed at once, as a replay compares them.
            val sorted = files.map { it.absoluteFile }.distinct().sortedBy { it.path }
            val entries = sorted.parallelStream().map { f ->
                val key = sourceKey(f)
                sources?.get(key)?.let { known -> return@map known.hash to stats?.get(key) }
                val stat = Stat.of(f.toPath())
                sha256(Files.readString(f.toPath())) to stat
            }.toList()
            for ((f, e) in sorted.zip(entries)) appendLine("${e.first}\t${e.second?.encode() ?: "-"}\t${name(root, f)}")
            if (project != null) append(PROJECT).append('\n').append(project).append('\n')
            append(WARNED)
            for ((path, w) in warned.toSortedMap()) if (w.count > 0) {
                // Nothing in a name may break its line.
                if (path.any { it == '\t' || it == '\n' } || w.file?.any { it == '\t' || it == '\n' } == true) return forget(records, app, quiet)
                append('\n').append(path).append('\t').append(w.key).append('\t').append(w.count).append('\t').append(w.file ?: "-")
            }
            append('\n').append(OUTPUT).append('\n').append(output)
        }
        records.set(key(app, quiet), text)
    }

    /** No record for this app: the next check runs. */
    fun forget(records: Records, app: String, quiet: Boolean) {
        if (records.get(key(app, quiet)) != null) records.set(key(app, quiet), "")
    }

    /**
     * The project's `.mz` files and manifest as they are now, short of their content: which `.mz` files there
     * are ([listing]), and each one's [Stat] by absolute normalized path — one look at each, walking the project
     * once. Taken before any of them is read for the check.
     */
    class Scan(val listing: String, val stats: Map<String, Stat>) {
        /** Whether any of them was written after [since] (a time in epoch milliseconds). */
        fun touchedSince(since: Long): Boolean = stats.values.any { it.modified / 1_000_000 > since }
    }

    /** [root] as a [Scan] sees it. */
    fun scan(root: File): Scan {
        val base = root.toPath()
        val names = ArrayList<String>()
        val stats = HashMap<String, Stat>()
        fun visit(dir: java.nio.file.Path) {
            val entries = try {
                Files.newDirectoryStream(dir).use { it.toList() }
            } catch (_: java.io.IOException) {
                return   // unreadable: as a walk that cannot list it, nothing under it
            }
            for (entry in entries) {
                val name = entry.fileName.toString()
                val mz = name.endsWith(".mz")
                if (Files.isDirectory(entry)) {
                    if (!skipped(base, entry)) visit(entry)
                } else if (mz || name == "Mezze.toml") {
                    val stat = Stat.of(entry) ?: continue
                    stats[entry.toAbsolutePath().normalize().toString()] = stat
                    if (mz) names += base.relativize(entry).toString()
                }
            }
        }
        visit(base)
        names.sort()
        return Scan(sha256(names.joinToString("\n")), stats)
    }

    private val SKIP = setOf("build", "node_modules", "target")

    /**
     * Whether the project's files leave out [dir] and all under it. Hidden directories are tools' own
     * (`.mez`, `.git`, `.devenv`), and a link outside `src/` can lead anywhere — into the whole nix
     * store. A link under `src/` is the project's.
     */
    private fun skipped(root: java.nio.file.Path, dir: java.nio.file.Path): Boolean {
        val name = dir.fileName.toString()
        return name in SKIP || name.startsWith(".") ||
            (Files.isSymbolicLink(dir) && !root.relativize(dir).startsWith("src"))
    }

    private fun key(app: String, quiet: Boolean) = "$KEY$app:${if (quiet) "quiet" else "text"}"

    /** Every `.mz` file the project has, as one hash. */
    internal fun listing(root: File): String {
        val names = walk(root)
            .filter { it.name.endsWith(".mz") }
            .map { it.relativeTo(root).path }
            .sorted()
            .joinToString("\n")
        return sha256(names)
    }

    /** The project's `.mz` files. */
    internal fun sources(root: File): List<File> = walk(root).filter { it.name.endsWith(".mz") }.toList()

    /** The project's `.mz` files and manifest. */
    private fun walk(root: File): Sequence<File> {
        // The project store may be configured to a name the skip rules do not know.
        val store = com.mezze.language.store.ProjectLayout.projectDir(root).name
        return root.walkTopDown()
            .onEnter { it == root || (it.name != store && !skipped(root.toPath(), it.toPath())) }
            .filter { it.isFile && (it.name.endsWith(".mz") || it.name == "Mezze.toml") }
    }

    private fun sha256(text: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
}
