package com.mezze.language.codebase

import com.mezze.language.typechecker.PhaseTiming
import com.mezze.language.store.*

import com.mezze.language.typedast.Hash
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * SQLite-backed implementation of [MezzeStore].
 *
 * Used for:
 * - Project mode: `.mez/store/src.sqlite` (read-write, full schema)
 * - Dependencies: `.mez/store/deps.sqlite` (read-only)
 * - JAR embedded: `blobs.sqlite` (read-only, IR-only)
 * - Tests: `:memory:`
 *
 * Thread safety: every public override (and `executeRaw`) is `@Synchronized`
 * on the instance. A single JDBC connection (and its cached PreparedStatements)
 * is not thread-safe by spec, and concurrent LSP requests would otherwise hit
 * "ResultSet already requested" from sqlite-jdbc when two threads share the
 * same statement object. WAL mode helps for inter-process concurrency, not
 * within a single connection.
 */
class SQLiteMezzeStore private constructor(
    private val conn: Connection,
    private val readOnly: Boolean = false,
) : MezzeStore {

    /** Whether opening laid a new schema down (a new store, or one of another schema). */
    private var schemaRebuilt = false

    /**
     * The project this store's rows name files against ([MezzeStore.projectRoot]): set by
     * [openProject] / [forProject]; null for a store of no project ([forFile], [inMemory]),
     * whose rows still name a standard library file `std/…` and a dependency's `pkg@ver/…`.
     */
    override var projectRoot: java.nio.file.Path? = null
        private set

    /** [path] as this store records it: its name ([com.mezze.language.parsedast.SourcePaths.nameOf]). */
    private fun named(path: String): String = com.mezze.language.parsedast.SourcePaths.nameOf(path, projectRoot)

    /**
     * The project file a second, read-only connection opens ([reading]); null for a store
     * that is not one file of its own (in memory, a test's), whose reads share [conn].
     */
    private var readerFile: File? = null
    private val readerLock = Any()
    private var reader: Connection? = null
    private var readerClosed = false

    /**
     * [block] on the read-only connection, under its own lock and not the store's: a build's
     * bulk reads of what earlier runs COMMITTED — the packed closure's elements as the jar is
     * written, the final-IR index, kept units — no longer wait behind this run's own writes,
     * which hold the store's lock for whole transactions on other threads. WAL keeps the reader
     * on the last commit: it never sees a write half done. Without a file, on [conn].
     */
    private inline fun <T> reading(block: (Connection) -> T): T {
        val f = readerFile
        // Never the store's lock while holding the reader's: [close] takes them the other way round.
        if (f != null) synchronized(readerLock) {
            if (!readerClosed) {
                val c = reader ?: DriverManager.getConnection("jdbc:sqlite:file:${f.absolutePath}?mode=ro").also { c ->
                    // A small page cache: what it reads (a closure's elements, an index) is read once a run,
                    // and a large one only held those pages in memory beside the arrays they were read into.
                    c.createStatement().use { st -> st.execute("PRAGMA busy_timeout=5000"); st.execute("PRAGMA cache_size=-2048") }
                    reader = c
                }
                return block(c)
            }
        }
        return synchronized(this) { block(conn) }
    }

    // ====================================================================
    // L1 IN-MEMORY CACHES — sit in front of every SQLite read.
    // Populated on first access; writes go to both L1 and SQLite.
    // ====================================================================
    private val l1Blobs = HashMap<String, BlobRow>(256)            // hash.hex → BlobRow
    private val l1IR = HashMap<String, ByteArray?>(256)            // hash.hex → IR bytes
    private val l1Names = HashMap<String, Hash?>(512)              // "mod\0name" → Hash
    private val l1Modules = HashMap<String, ModuleRow?>(64)        // path → ModuleRow
    private val l1ParsedModules = HashMap<String, ByteArray?>(64)  // "path\0hash" → blob
    private val l1TypedModules = HashMap<String, ByteArray?>(64)   // "path\0hash" → blob

    private fun nameKey(module: String, name: String) = "$module\u0000$name"
    private fun cacheKey(path: String, hash: String) = "$path\u0000$hash"

    /**
     * Run a block with the underlying JDBC connection. Internal seam used
     * by `StdlibSeed.copyFrom` to issue ATTACH DATABASE / multi-table
     * INSERT-SELECT batches that don't fit the typed API. Public callers
     * should always go through the typed methods.
     */
    @Synchronized
    internal fun <T> executeRaw(block: (Connection) -> T): T = block(conn)

    /**
     * Build a UNION ALL across all three attached databases for a single
     * select template. The placeholder `<DB>` is substituted with each of
     * `main`, `stdlib`, `deps` in turn.
     *
     * Example:
     *   unionAll("SELECT * FROM <DB>.modules WHERE path = ?")
     * yields:
     *   SELECT * FROM main.modules WHERE path = ?
     *   UNION ALL
     *   SELECT * FROM stdlib.modules WHERE path = ?
     *   UNION ALL
     *   SELECT * FROM deps.modules WHERE path = ?
     *
     * Caller is responsible for binding `paramCount * 3` parameters.
     */
    private fun unionAll(template: String): String =
        listOf("main", DB_STDLIB, DB_DEPS).joinToString(" UNION ALL ") {
            template.replace("<DB>", it)
        }

    /**
     * Escape LIKE-special characters (`%`, `_`, `\`) in user input. The
     * matching SQL must use `LIKE ... ESCAPE '\\'`. Without this, a user
     * query containing `_` in an identifier matches any char in that
     * position, returning extra rows.
     */
    private fun escapeLikePattern(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    companion object {
        init {
            PhaseTiming.phase("app", "sqlite-library") { SqliteNativeLibrary.prepare() }
        }

        /** What [writesPaused] lets build up in the WAL before it checkpoints. */
        private const val PAUSE_CHECKPOINT_BYTES = 8L shl 20

        /**
         * Schema version. We've reset to baseline alongside the three-file
         * split — pre-1.0, the v0..v7 migration ladder doesn't carry users
         * forward; old caches get detected as version-mismatched, dropped,
         * and regenerated from source. See
         * `docs/architecture/17-three-file-cache.md`.
         */
        // v5: hash-driven TypeIdentity (Stage D) — MezzeTypeHasher now encodes a
        // nominal type's identity via a discriminant-tagged appendIdentity(), which
        // shifts the content-hash bytes for every nominal type. Old caches are
        // dropped and regenerated.
        //
        // #312 (5→6): TypeApplication no longer hashes its `constructor` string for
        // Declared/Builtin identities — the name is already in appendIdentity, and
        // constructor is enforced to mirror it (Type.kt init{}). Only Anonymous
        // still hashes constructor (its sole name signal). Content-hash bytes shift
        // for every named TypeApplication; old caches dropped and regenerated.
        // v8 (D1/D2): apps table gains `entry_hash TEXT NOT NULL` — the app
        // entry-point identity is now the entry function's content hash, not a
        // name. `entry_name` demoted to nullable display metadata. A version
        // mismatch drops/rebuilds the cache (harmless; embedded apps are
        // rebuilt by `mez build`).
        // 9: TypedPerform gains `fullyDischarges` (effect-model migration S0/S1) —
        //    force fresh typedast blobs so the field is populated, not defaulted.
        // 10: MezzeType.SuspendType removed (effect-model migration S3) — the
        //    @Serializable variant is gone, changing the serialized type shape; drop
        //    stale blobs that may still encode a SuspendType.
        // 11: two CONTENT-HASH changes, so every derived hash moves and stale rows
        //    would be keyed on the old ones. (a) Bool collapsed to the builtin
        //    variant, so `MezzeType.BoolType`'s tag 0x04 is gone and any type
        //    mentioning Bool hashes through the variant arm. (b) a function type
        //    now hashes its EFFECTS and ABILITY CONSTRAINTS, which it did not
        //    before — `{x: Int} -> Int` and `{x: Int} -> Int <IO>` used to share
        //    one hash, as did `{x: 'a} -> 'a` and `{x: 'a} -> 'a with Show 'a`.
        // 16: codebase queries (introspection §9). Effect and constraint rows
        //    are indexed by HASH as well as by name, so a query by declaration
        //    never merges two same-named effects; `def_nodes` (+ junctions)
        //    store what type, ability and effect declarations define; and each
        //    usage records the declaration it is written in and whether it is
        //    a call — the SOURCE call graph; and `module_docs`.
        // 19: a declared record or variant inside a type is a REF node whose
        //    structure is stored ONCE in type_nodes, under a key that is its
        //    content (`ref_owner`); it was copied whole into every signature.
        // 20: macro_expansions — what a macro produced from an input, keyed by
        //    the macro's identity, so an unchanged call never runs it again.
        // 21: checked_modules — a module as last checked (interface + body), so
        //    an unchanged module is read back instead of checked again.
        // 22: a blob is its declaration and THEN where it was written
        //    (`StoreSerialization.contentOf`) — files and line numbers no
        //    longer run through the bytes stored under a content hash.
        // 23: every key is a hash of scheme 2 (`HashScheme`); a store keyed by
        //    another scheme's hashes holds nothing this build would ask for.
        // 24: code_hashes — what each stored function is as code (`CodeHash`).
        // 25: stamped_modules — a module as last stamped (record + stamped tree),
        //    so an unchanged module is neither parsed nor stamped again.
        // 26: checked_modules and stamped_modules hold their bytes as written,
        //    not deflated: they are compact already, and deflating them was a
        //    third of what keeping a check cost.
        // 27: lowered_units — a declaration as lowering left it, under the key
        //    of everything its lowering read, so an unchanged one is not lowered again.
        // 28: a program's final IR is kept ONCE, by the digest of its bytes
        //    (`ir_elements`), and each entry's packed closure as its functions'
        //    digests (`final_closure`); lowered functions no longer carry their IR
        //    in `blobs` (it could go stale: one identity, two final forms).
        // 29: checked_warnings — what checking each module warned of, as rows
        //    (code, span, message), rendered against the source only when printed.
        //    and module_closures — each module's imports and impls' abilities, one
        //    small row beside its stamp record: an edit check walks them in one read.
        // 30: module_warnings replaces checked_warnings — a module's warnings one compact
        //    row, read whole and printed without being made into rows.
        // 31: final_index — a program's final-IR index a row a user function (its
        //    lowered digest and what it names), so an edit's build rewrites only its own rows.
        // 32: decls as checking leaves them (replaceCheckedDecls): raw identity, offsets,
        //    printed type, compact binary type, exported; DEPENDS edges, no FK on edges.
        // 33: source files named relative to the project (SourcePaths) in every Loc and
        //    function kept; a store from before names them where the project was on disk.
        //    (33 = 32's decl rows together with the relative paths: both sides' tables.)
        //    checked_modules keeps a module's last few states (module_path, key), not one:
        //    a process keeping one state no longer takes away the body another still reads.
        //    stamped_modules likewise (module_path, key); a module's record is its newest row's.
        // 34: the index tables name files as the blobs do (SourcePaths, [projectRoot]): modules,
        //    usages, apps, module_closures, syntax_occurrences hold `src/app.mz`, `std/…`,
        //    `pkg@ver/…`, and the stamp records and checked interfaces likewise. A store from
        //    before held where the project was on disk — a copied project's store named the
        //    original's files — and is rebuilt, as any store of another schema is.
        const val SCHEMA_VERSION = 34

        /** Metadata values at least this long are stored deflated. */
        private const val LARGE_METADATA = 4096

        private const val USAGE_COLUMNS =
            "target_hash, file_path, start_line, start_col, end_line, end_col, from_hash, is_call"

        // Paths and env override are owned by [com.mezze.language.store.ProjectLayout].
        // SQLiteMezzeStore exposes only thin pass-throughs so the rest of
        // the SQLite code can stay self-contained, and so any tooling
        // that grabbed the constants off this object historically keeps
        // working. New callers should depend on ProjectLayout directly.
        const val SRC_FILE = com.mezze.language.store.ProjectLayout.SRC_FILE
        const val STDLIB_FILE = com.mezze.language.store.ProjectLayout.STDLIB_FILE
        const val DEPS_FILE = com.mezze.language.store.ProjectLayout.DEPS_FILE

        /** SQLite ATTACH aliases. `main` is src; stdlib + deps attach over it. */
        const val DB_STDLIB = "stdlib"
        const val DB_DEPS = "deps"

        /** The `metadata` key set while a database's text index lags its `decls`. */
        private const val TEXT_STALE = "decl_text_stale"

        fun resolveSrcFile(projectRoot: File): File =
            com.mezze.language.store.ProjectLayout.srcFile(projectRoot)

        fun resolveStdlibFile(projectRoot: File): File =
            com.mezze.language.store.ProjectLayout.stdlibFile(projectRoot)

        fun resolveDepsFile(projectRoot: File): File =
            com.mezze.language.store.ProjectLayout.depsFile(projectRoot)

        /**
         * Wipe all three sqlite files (and their `-wal`/`-shm` siblings)
         * for a project. Caller must have closed any open store first.
         *
         * Used by `mezze.clearCache` in the LSP and as the user-facing
         * escape hatch when a cache file is corrupted. Next `openProject`
         * recreates everything from scratch (and re-seeds stdlib).
         */
        fun wipeProjectFiles(projectRoot: File) {
            val dir = com.mezze.language.store.ProjectLayout.storeDir(projectRoot)
            if (!dir.isDirectory) return
            for (base in listOf(SRC_FILE, STDLIB_FILE, DEPS_FILE)) {
                for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                    File(dir, base + suffix).delete()
                }
            }
        }

        /**
         * Open or create project cache. Note: this does NOT attach
         * stdlib / deps. For the full three-file flow use [openProject].
         * `forProject` is only used by tooling that needs raw access to
         * a single sqlite (StdlibPrecompiler writes to one isolated
         * file, the bundled JAR target stores its data in another).
         */
        fun forProject(projectRoot: File): SQLiteMezzeStore {
            val dbFile = resolveSrcFile(projectRoot)
            dbFile.parentFile?.mkdirs()
            val conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
            return SQLiteMezzeStore(conn, readOnly = false).also {
                it.projectRoot = projectRoot.toPath().toAbsolutePath().normalize()
                it.configurePragmas()
                it.initSchema()
                it.attachInMemoryAux()
            }
        }

        /**
         * Single canonical entry point for opening a project store.
         *
         * Three-file design (see docs/architecture/17-three-file-cache.md):
         *  1. Ensure the `.mez/store/` directory exists.
         *  2. Materialise stdlib.sqlite by copying the bundled JAR resource
         *     if missing or version-mismatched. Read-only after.
         *  3. Materialise an empty deps.sqlite if missing (`mez sync` is
         *     the only writer; until then it's a placeholder so ATTACH
         *     and UNION ALL never fail).
         *  4. Open src.sqlite as the primary connection, apply baseline
         *     schema if missing.
         *  5. ATTACH stdlib.sqlite AS stdlib, deps.sqlite AS deps.
         *  6. Install the parser-cache hook so ModuleResolver consults
         *     parsed_modules before invoking the parser (slice A).
         */
        fun openProject(projectRoot: File, parseCache: Boolean = true): SQLiteMezzeStore =
            try {
                openProjectOnce(projectRoot, parseCache)
            } catch (e: java.sql.SQLException) {
                // A cache file is corrupt/malformed ("database disk image is
                // malformed", "file is not a database", truncated -wal, …). `.mez/`
                // is pure derived cache, so the safe, self-healing recovery is to
                // wipe it and rebuild from source on this run — not crash.
                System.err.println(
                    "mez: cache at ${com.mezze.language.store.ProjectLayout.storeDir(projectRoot)} " +
                        "was unreadable (${e.message?.take(80)}); rebuilding it from source.",
                )
                wipeProjectFiles(projectRoot)
                openProjectOnce(projectRoot, parseCache) // if THIS fails it's a real problem — let it surface
            }

        private fun openProjectOnce(projectRoot: File, parseCache: Boolean): SQLiteMezzeStore {
            val srcFile = resolveSrcFile(projectRoot)
            val stdlibFile = resolveStdlibFile(projectRoot)
            val depsFile = resolveDepsFile(projectRoot)

            srcFile.parentFile?.mkdirs()
            PhaseTiming.phase("app", "store-files") {
                // One that is there is checked as it is attached, on the store's own connection
                // (store-attach) — not by a connection opened for each file on every run.
                if (!stdlibFile.exists()) ensureStdlibFile(stdlibFile)
                if (!depsFile.exists()) ensureDepsFile(depsFile)
            }

            val conn = PhaseTiming.phase("app", "store-connect") { DriverManager.getConnection("jdbc:sqlite:${srcFile.absolutePath}") }
            return try {
                val store = SQLiteMezzeStore(conn, readOnly = false)
                store.readerFile = srcFile
                store.projectRoot = projectRoot.toPath().toAbsolutePath().normalize()
                PhaseTiming.phase("app", "store-pragmas") { store.configurePragmas() }
                PhaseTiming.phase("app", "store-schema") { store.initSchema() }
                // Both attached files were created in advance by ensureStdlib /
                // ensureDeps, with every table laid down; a file of another schema
                // (stale or partially written) has them laid down again here.
                PhaseTiming.phase("app", "store-attach") {
                    store.attachCurrent(DB_STDLIB, stdlibFile) { ensureStdlibFile(stdlibFile) }
                    store.attachCurrent(DB_DEPS, depsFile) { ensureDepsFile(depsFile) }
                }

                if (parseCache) com.mezze.language.parser.ParsedModuleCacheHolder.set(
                    StoreParsedModuleCache(store)
                )
                store
            } catch (e: Throwable) {
                // Release the file handle before the caller wipes + retries.
                runCatching { conn.close() }
                throw e
            }
        }

        /**
         * Copy the bundled stdlib seed into the project's `.mez/store/`
         * directory if the file is missing. The bundle is shipped as a
         * JAR classpath resource; we extract it once per project.
         *
         * Replaces today's INSERT-SELECT seed copy. The bundled file IS
         * the project's stdlib.sqlite from second one — same schema,
         * same blobs, same metadata.
         */
        private fun ensureStdlibFile(stdlibFile: File) {
            // The version check the doc above has always claimed. It used to be
            // `if (exists()) return`, so a stdlib.sqlite written by an OLDER schema
            // survived every upgrade — and the failure was silent: the attach path
            // creates missing tables EMPTY, so a new index (signatures, text) simply
            // returned nothing for the entire stdlib, with no error to notice. The
            // project's own store is version-checked and rebuilt; the two databases
            // a user CANNOT rebuild themselves were the ones going unchecked.
            if (stdlibFile.exists()) {
                if (schemaVersionOf(stdlibFile) == SCHEMA_VERSION) return
                stdlibFile.delete()
            }
            stdlibFile.parentFile?.mkdirs()
            val stream = SQLiteMezzeStore::class.java.classLoader
                .getResourceAsStream(STDLIB_FILE)
            if (stream == null) {
                // No bundled seed — create an empty stdlib.sqlite with
                // the schema applied so ATTACH + UNION ALL still work.
                // Happens in dev builds before the stdlib precompile has
                // run; PrecompiledStdlib's runtime path covers the gap.
                createEmptyDb(stdlibFile)
                return
            }
            stream.use { input -> stdlibFile.outputStream().use { input.copyTo(it) } }
            layAttachSchema(stdlibFile)

            // If the BUNDLED copy is also behind, nothing here can fix it — the file
            // ships with the binary. Say so rather than letting every stdlib query
            // quietly answer "nothing found": a wrong answer that looks like a
            // correct one is the worst outcome available.
            val materialised = schemaVersionOf(stdlibFile)
            if (materialised != SCHEMA_VERSION) {
                System.err.println(
                    "[mezze] WARNING: the bundled stdlib index is schema $materialised, " +
                        "but this build expects $SCHEMA_VERSION. Stdlib results will be " +
                        "incomplete until the stdlib is recompiled."
                )
            }
        }

        /** The schema version recorded in [file], or 0 if it has none / cannot be read. */
        private fun schemaVersionOf(file: File): Int =
            try {
                DriverManager.getConnection("jdbc:sqlite:file:${file.absolutePath}?mode=ro").use { conn ->
                    conn.createStatement().use { s ->
                        s.executeQuery("SELECT value FROM metadata WHERE key = 'schema_version'")
                            .use { rs -> if (rs.next()) rs.getString(1)?.toIntOrNull() ?: 0 else 0 }
                    }
                }
            } catch (_: Exception) {
                // Unreadable or table-less means "not a usable store of this version",
                // which is exactly what 0 says. The caller replaces it either way.
                0
            }

        /**
         * Ensure `deps.sqlite` exists so ATTACH and UNION ALL queries
         * work even when the project has no external dependencies.
         * `mez sync` is the only writer; until then this stays as an
         * empty schema'd file.
         */
        private fun ensureDepsFile(depsFile: File) {
            if (depsFile.exists()) {
                if (schemaVersionOf(depsFile) == SCHEMA_VERSION) return
                // Written by another mez: its tables are another schema's, and laying this one's over
                // them (CREATE … IF NOT EXISTS) kept the old `decls`, so every query across the three
                // stores failed ("no such column: start_off") — a project built by an older mez could
                // not be built at all. Its rows are unreadable here anyway: `mez sync` writes them again.
                depsFile.delete()
                File(depsFile.path + "-wal").delete()
                File(depsFile.path + "-shm").delete()
            }
            depsFile.parentFile?.mkdirs()
            createEmptyDb(depsFile)
        }

        /** Materialise an empty SQLite file with our baseline schema. */
        private fun createEmptyDb(file: File) {
            val conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
            try {
                val store = SQLiteMezzeStore(conn, readOnly = false)
                store.configurePragmas()
                store.initSchema()
                store.applyBaselineSchemaTo("main")
            } finally {
                conn.close()
            }
        }

        /** Lay every table an attached database is queried for into [file], once, as it is made. */
        private fun layAttachSchema(file: File) {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
                SQLiteMezzeStore(conn, readOnly = false).applyBaselineSchemaTo("main")
            }
        }

        /**
         * Open read-write store at a specific file path. Used by tooling
         * (StdlibPrecompiler) that writes a self-contained sqlite. We
         * attach in-memory empty stdlib + deps so that the UNION ALL
         * read paths still work — they just hit empty aux tables.
         */
        fun forFile(path: File): SQLiteMezzeStore {
            path.parentFile?.mkdirs()
            val conn = DriverManager.getConnection("jdbc:sqlite:${path.absolutePath}")
            return SQLiteMezzeStore(conn, readOnly = false).also {
                it.configurePragmas()
                it.initSchema()
                it.attachInMemoryAux()
                it.textIndexAtClose = true
            }
        }

        /**
         * Open read-only store (for deps.sqlite, JAR blobs.sqlite, bundled
         * stdlib.sqlite).
         *
         * Attaches in-memory empty stdlib + deps aux dbs because every read
         * path UNION-ALLs across `main`, `stdlib`, `deps`. Without the aux
         * attaches, queries against a single-file store fail with
         * `no such table: stdlib.blobs` / `no such table: deps.blobs`.
         * The aux dbs stay empty — the data lives in `main` — but the
         * schema needs to exist so the UNION ALL parses and runs.
         */
        fun readOnly(path: File): SQLiteMezzeStore {
            // A writable store of another schema is wiped and rebuilt on open; a
            // read-only one cannot be, and reading it anyway meant every blob in it
            // failing to decode, one at a time, each swallowed by whoever asked.
            val found = schemaVersionOf(path)
            check(found == SCHEMA_VERSION) {
                "the store at ${path.absolutePath} is schema $found and this mez reads schema $SCHEMA_VERSION — " +
                    "it was written by another mez; rebuild it with this one"
            }
            val conn = DriverManager.getConnection("jdbc:sqlite:file:${path.absolutePath}?mode=ro")
            return SQLiteMezzeStore(conn, readOnly = true).also {
                it.attachInMemoryAux()
            }
        }

        /**
         * Create in-memory store (for tests). Always attaches in-memory
         * stdlib + deps databases too, so UNION ALL queries against the
         * three scopes don't fail with "no such table." Tests that need
         * stdlib data can write into `stdlib.tablename` directly via
         * the typed API (writes still default to `main`).
         */
        fun inMemory(): SQLiteMezzeStore {
            val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
            return SQLiteMezzeStore(conn, readOnly = false).also {
                it.configurePragmas()
                it.initSchema()
                it.attachInMemoryAux()
            }
        }

        /** Check if project has an existing src store (location resolved via [resolveSrcFile]). */
        fun hasCache(projectRoot: File): Boolean =
            resolveSrcFile(projectRoot).exists()

        /** Find project root by walking up from a path looking for Mezze.toml. */
        fun findProjectRoot(startPath: File): File? {
            var current = if (startPath.isFile) startPath.parentFile else startPath
            while (current != null) {
                if (File(current, "Mezze.toml").exists()) return current
                current = current.parentFile
            }
            return null
        }
    }

    // ====================================================================
    // SCHEMA
    // ====================================================================

    private fun configurePragmas() {
        conn.createStatement().use { s ->
            // (The log's checkpoint interval is set below by bytes, whatever the page size.)
            // A new file's pages are 16 KB, not 4: a build writes tens of MB of IR elements a few KB
            // each, and with 4 KB pages each spilled onto overflow pages — writing them, and copying
            // them from the WAL into the file at checkpoint, took about twice as long (MEASURED,
            // 29 MB of a bench build's elements: insert 104 -> 52 ms, checkpoint 194 -> 82 ms).
            // Only a file with no tables yet takes it (and only before WAL is on): an existing one
            // keeps its size. MEZZE_SQLITE_PAGE_SIZE says otherwise, for measuring.
            val pageSize = System.getenv("MEZZE_SQLITE_PAGE_SIZE")?.toIntOrNull() ?: 16384
            s.execute("PRAGMA page_size=$pageSize")
            s.executeUpdate("PRAGMA journal_mode=WAL")
            s.executeUpdate("PRAGMA synchronous=NORMAL")
            // Checkpoint every 4 MB of log, as SQLite's default of 1000 pages does at 4 KB pages.
            walPageBytes = s.executeQuery("PRAGMA page_size").use { rs -> if (rs.next()) rs.getInt(1) else 4096 }.coerceAtLeast(512)
            s.execute("PRAGMA wal_autocheckpoint=${(4 shl 20) / walPageBytes}")
            s.executeUpdate("PRAGMA temp_store=MEMORY")
            // Page cache 64 MB and no memory map, unless MEZZE_SQLITE_CACHE_KB /
            // MEZZE_SQLITE_MMAP_BYTES say otherwise (for measuring what each costs and buys).
            // MEASURED (bench, native): a 256 MB map cost ~100 MB of resident memory per
            // build for the same wall time.
            val cacheKb = (System.getenv("MEZZE_SQLITE_CACHE_KB") ?: System.getenv("MEZZE_SQLITE_CACHE_KIB"))?.toLongOrNull() ?: 64000L
            val mmap = (System.getenv("MEZZE_SQLITE_MMAP_BYTES") ?: System.getenv("MEZZE_SQLITE_MMAP"))?.toLongOrNull() ?: 0L
            s.executeUpdate("PRAGMA cache_size=-$cacheKb")
            s.executeUpdate("PRAGMA mmap_size=$mmap")
            // FKs ON (v7+): every hash-pointing column has REFERENCES
            // declared. Orphan rows can't sneak in; ON DELETE CASCADE
            // does natural cleanup when modules / apps are dropped.
            s.executeUpdate("PRAGMA foreign_keys=ON")
            // Wait up to 5s for a contended write lock instead of failing
            // immediately with SQLITE_BUSY. Required when LSP and `mez dev`
            // write to the same cache.sqlite concurrently.
            s.executeUpdate("PRAGMA busy_timeout=5000")
        }
    }

    /**
     * [block]'s statements as one transaction, when none is open: laying a schema down is dozens of
     * CREATEs, and each committed on its own was a write of the log apiece (a new project's first
     * build laid three files' schemas down).
     */
    private inline fun <T> ddl(block: () -> T): T {
        if (!conn.autoCommit) return block()
        conn.autoCommit = false
        try {
            val r = block()
            conn.commit()
            return r
        } catch (e: Throwable) {
            runCatching { conn.rollback() }
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    private fun initSchema() {
        // The metadata table holds schema_version; we have to ensure it
        // exists before we can read the current version. (CREATE TABLE
        // IF NOT EXISTS is idempotent; safe to run on every open.)
        conn.createStatement().use { s ->
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS metadata (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
        }

        val currentVersion = readSchemaVersion()
        schemaRebuilt = currentVersion != SCHEMA_VERSION
        when {
            currentVersion == 0 -> ddl { applyBaselineSchema() }
            currentVersion != SCHEMA_VERSION -> {
                // Any mismatch — older OR newer — is a wipe-and-rebuild.
                // Caches are downstream of source; the next mez dev
                // re-typechecks. No migration ladder.
                // (The drop outside a transaction: it turns foreign keys off, which a transaction ignores.)
                dropAllTables()
                ddl { applyBaselineSchema() }
            }
            // currentVersion == SCHEMA_VERSION: schema is current.
        }
        // Only when it changed: an open of a current store writes nothing.
        if (schemaRebuilt) writeSchemaVersion(SCHEMA_VERSION)
    }

    /**
     * Attach [file] as [alias] when it is of this schema; when it is not (another mez wrote it, or
     * it is no store at all) detach it, let [replace] lay it down again, and attach that.
     */
    private fun attachCurrent(alias: String, file: File, replace: () -> Unit) {
        val current = try {
            val safePath = file.absolutePath.replace("'", "''")
            conn.createStatement().use { s -> s.executeUpdate("ATTACH DATABASE '$safePath' AS $alias") }
            if (schemaVersionOf(alias) == SCHEMA_VERSION) true
            else { conn.createStatement().use { s -> s.executeUpdate("DETACH DATABASE $alias") }; false }
        } catch (_: java.sql.SQLException) {
            runCatching { conn.createStatement().use { s -> s.executeUpdate("DETACH DATABASE $alias") } }
            false
        }
        if (current) return
        replace()
        attachAuxDb(alias, file)
    }

    /**
     * ATTACH an auxiliary SQLite database (stdlib or deps) over the open
     * cache connection. Once attached, `<alias>.tablename` lets us read
     * across files via UNION ALL queries.
     */
    private fun attachAuxDb(alias: String, file: File) {
        val safePath = file.absolutePath.replace("'", "''")
        conn.createStatement().use { s ->
            s.executeUpdate("ATTACH DATABASE '$safePath' AS $alias")
        }
        // Laying the tables over a current file still writes it (the text index's
        // settings), and an open that only reads must write nothing.
        if (schemaVersionOf(alias) != SCHEMA_VERSION) applyBaselineSchemaTo(alias)
    }

    private fun schemaVersionOf(alias: String): Int = try {
        conn.createStatement().use { s ->
            s.executeQuery("SELECT value FROM $alias.metadata WHERE key = 'schema_version'")
                .use { rs -> if (rs.next()) rs.getString(1)?.toIntOrNull() ?: 0 else 0 }
        }
    } catch (_: java.sql.SQLException) {
        0
    }

    /**
     * Attach in-memory empty stdlib + deps databases. Used by tests
     * (`inMemory()`) and any caller that opens a project store
     * without the full three-file setup. Each gets its own schema
     * applied so UNION ALL across `main`, `stdlib`, `deps` always
     * resolves cleanly even when the auxiliary DBs are empty.
     */
    private fun attachInMemoryAux() {
        for (alias in listOf(DB_STDLIB, DB_DEPS)) {
            conn.createStatement().use { s ->
                s.executeUpdate("ATTACH DATABASE ':memory:' AS $alias")
            }
            applyBaselineSchemaTo(alias)
        }
    }

    /**
     * Apply baseline schema to an attached database (other than the
     * primary `main`). Mirrors [applyBaselineSchema] but writes every
     * table with the `<alias>.` prefix.
     */
    private fun applyBaselineSchemaTo(alias: String) = ddl { applyBaselineSchemaTo0(alias) }

    private fun applyBaselineSchemaTo0(alias: String) {
        conn.createStatement().use { s ->
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.metadata (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
            // Modules. Cache validity is purely sha256-based; if the file's
            // current sha256 matches source_hash, the cache is valid.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.modules (
                    path TEXT PRIMARY KEY,
                    file_path TEXT,
                    source_hash TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
            // Blobs
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.blobs (
                    hash TEXT PRIMARY KEY,
                    kind TEXT NOT NULL,
                    visibility TEXT NOT NULL,
                    typed BLOB,
                    ir BLOB,
                    created_at INTEGER NOT NULL DEFAULT 0
                ) WITHOUT ROWID
            """.trimIndent())
            // Names — no FKs across attached DBs.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.names (
                    module TEXT NOT NULL,
                    name TEXT NOT NULL,
                    hash TEXT NOT NULL,
                    PRIMARY KEY (module, name)
                ) WITHOUT ROWID
            """.trimIndent())
            // Decls
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.decls (
                    module_path TEXT NOT NULL,
                    decl_name TEXT NOT NULL,
                    decl_kind TEXT NOT NULL,
                    source_hash TEXT NOT NULL,
                    hash TEXT NOT NULL,
                    start_line INTEGER NOT NULL,
                    start_col INTEGER NOT NULL,
                    end_line INTEGER NOT NULL,
                    end_col INTEGER NOT NULL,
                    doc TEXT,
                    metadata TEXT,
                    id BLOB,
                    start_off INTEGER NOT NULL DEFAULT -1,
                    end_off INTEGER NOT NULL DEFAULT -1,
                    type TEXT,
                    type_large INTEGER NOT NULL DEFAULT 0,
                    type_bin BLOB,
                    exported INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (module_path, decl_kind, decl_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX IF NOT EXISTS $alias.idx_decls_name ON decls(decl_name)")
            // usages / apps / app_* completed the template: these four tables existed
            // in the primary schema and NOT here, so any query unioning one across
            // the three databases died with `no such table: deps.usages`. The point
            // of applying the schema to an attached database is that a UNION ALL
            // always resolves even when that database is empty — a table missing
            // from the template silently breaks that, and only for cross-database
            // queries, which is the hardest place to notice.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.usages (
                    target_hash TEXT NOT NULL,
                    file_path   TEXT NOT NULL,
                    start_line  INTEGER NOT NULL,
                    start_col   INTEGER NOT NULL,
                    end_line    INTEGER NOT NULL,
                    end_col     INTEGER NOT NULL,
                    from_hash   TEXT NOT NULL,
                    is_call     INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.apps (
                    name         TEXT PRIMARY KEY,
                    entry_hash   TEXT NOT NULL,
                    entry_name   TEXT,
                    entry_module TEXT NOT NULL,
                    source_file  TEXT
                )
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.app_functions (
                    app_name TEXT NOT NULL,
                    hash     TEXT NOT NULL,
                    ord      INTEGER NOT NULL,
                    PRIMARY KEY (app_name, hash)
                )
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.app_performers (
                    app_name   TEXT NOT NULL,
                    record_idx INTEGER NOT NULL,
                    position   INTEGER NOT NULL,
                    hash       TEXT NOT NULL,
                    PRIMARY KEY (app_name, record_idx, position)
                )
            """.trimIndent())

            // Full-text index over names and doc comments. Mirrors the primary
            // schema below.
            s.executeUpdate("""
                CREATE VIRTUAL TABLE IF NOT EXISTS $alias.decl_text USING fts5(
                    module_path UNINDEXED,
                    decl_kind   UNINDEXED,
                    decl_name,
                    doc,
                    tokenize='trigram'
                )
            """.trimIndent())
            s.executeUpdate(
                "INSERT INTO $alias.decl_text(decl_text, rank) " +
                    "VALUES('rank', 'bm25(0.0, 0.0, 10.0, 1.0)')"
            )
            // Signatures: the decl's type as a tree, one row per node, plus the
            // effect and constraint junctions. Mirrors the primary schema below;
            // see there for what each column means.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.type_nodes (
                    owner_hash  TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    parent_id   INTEGER,
                    slot        TEXT NOT NULL,
                    ordinal     INTEGER NOT NULL,
                    slot_label  TEXT,
                    kind        TEXT NOT NULL,
                    label       TEXT,
                    type_hash   TEXT,
                    is_open     INTEGER NOT NULL DEFAULT 0,
                    performed   INTEGER NOT NULL DEFAULT 0,
                    is_residual INTEGER NOT NULL DEFAULT 0,
                    ref_owner   TEXT,
                    PRIMARY KEY (owner_hash, node_id)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.type_node_effects (
                    owner_hash   TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    effect_name TEXT NOT NULL,
                    effect_hash TEXT,
                    PRIMARY KEY (owner_hash, node_id, effect_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.type_node_constraints (
                    owner_hash    TEXT NOT NULL,
                    node_id      INTEGER NOT NULL,
                    ability_name TEXT NOT NULL,
                    ability_hash TEXT,
                    ordinal      INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (owner_hash, node_id, ability_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE TABLE IF NOT EXISTS $alias.module_docs (path TEXT PRIMARY KEY, doc TEXT NOT NULL) WITHOUT ROWID")
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.syntax_occurrences (
                    module_path TEXT NOT NULL, owner_hash TEXT NOT NULL, kind TEXT NOT NULL, symbol TEXT,
                    file_path TEXT, start_line INTEGER NOT NULL, start_col INTEGER NOT NULL,
                    end_line INTEGER NOT NULL, end_col INTEGER NOT NULL
                )
            """.trimIndent())
            // Definitions: what a type, ability or effect declares. Mirrors the
            // primary schema below.
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.def_nodes (
                    owner_hash  TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    parent_id   INTEGER,
                    slot        TEXT NOT NULL,
                    ordinal     INTEGER NOT NULL,
                    slot_label  TEXT,
                    kind        TEXT NOT NULL,
                    label       TEXT,
                    type_hash   TEXT,
                    is_open     INTEGER NOT NULL DEFAULT 0,
                    performed   INTEGER NOT NULL DEFAULT 0,
                    is_residual INTEGER NOT NULL DEFAULT 0,
                    ref_owner   TEXT,
                    PRIMARY KEY (owner_hash, node_id)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.def_node_effects (
                    owner_hash   TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    effect_name TEXT NOT NULL,
                    effect_hash TEXT,
                    PRIMARY KEY (owner_hash, node_id, effect_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.def_node_constraints (
                    owner_hash    TEXT NOT NULL,
                    node_id      INTEGER NOT NULL,
                    ability_name TEXT NOT NULL,
                    ability_hash TEXT,
                    ordinal      INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (owner_hash, node_id, ability_name)
                ) WITHOUT ROWID
            """.trimIndent())
            // Imports
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.imports (
                    module_path TEXT NOT NULL,
                    local_name TEXT NOT NULL,
                    target_module TEXT NOT NULL,
                    target_name TEXT NOT NULL,
                    target_hash TEXT,
                    start_line INTEGER NOT NULL,
                    start_col INTEGER NOT NULL,
                    end_line INTEGER NOT NULL,
                    end_col INTEGER NOT NULL,
                    PRIMARY KEY (module_path, local_name)
                ) WITHOUT ROWID
            """.trimIndent())
            // typed_modules + parsed_modules
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.typed_modules (
                    module_path TEXT NOT NULL,
                    source_hash TEXT NOT NULL,
                    typed_blob BLOB NOT NULL,
                    typed_at INTEGER NOT NULL,
                    PRIMARY KEY (module_path, source_hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.parsed_modules (
                    module_path TEXT NOT NULL,
                    source_hash TEXT NOT NULL,
                    parsed_blob BLOB NOT NULL,
                    parsed_at INTEGER NOT NULL,
                    PRIMARY KEY (module_path, source_hash)
                ) WITHOUT ROWID
            """.trimIndent())
            // edges + ability_impls + effect_performers
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.edges (
                    from_hash TEXT NOT NULL,
                    to_hash TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    PRIMARY KEY (from_hash, to_hash, kind)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.ability_impls (
                    hash TEXT PRIMARY KEY,
                    ability_hash TEXT NOT NULL,
                    module TEXT
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.ability_impl_targets (
                    impl_hash TEXT NOT NULL,
                    ordinal   INTEGER NOT NULL,
                    type_hash TEXT NOT NULL,
                    PRIMARY KEY (impl_hash, ordinal)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.effect_performers (
                    hash TEXT PRIMARY KEY,
                    effect_hash TEXT NOT NULL,
                    performer_name TEXT NOT NULL,
                    module TEXT
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE IF NOT EXISTS $alias.mono_specializations (
                    specialized_hash TEXT PRIMARY KEY,
                    generic_hash     TEXT NOT NULL,
                    type_args_cbor   BLOB NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE TABLE IF NOT EXISTS $alias.code_hashes (hash TEXT PRIMARY KEY, code_hash TEXT NOT NULL) WITHOUT ROWID")
            s.executeUpdate("CREATE INDEX IF NOT EXISTS $alias.idx_code_hashes_code ON code_hashes(code_hash)")
        }
    }

    private fun readSchemaVersion(): Int = try {
        conn.createStatement().use { s ->
            s.executeQuery("SELECT value FROM metadata WHERE key = 'schema_version'").use { rs ->
                if (rs.next()) rs.getString(1).toIntOrNull() ?: 0 else 0
            }
        }
    } catch (_: Exception) { 0 }

    private fun writeSchemaVersion(version: Int) {
        conn.createStatement().use { s ->
            s.executeUpdate("INSERT OR REPLACE INTO metadata (key, value) VALUES ('schema_version', '$version')")
        }
    }

    /**
     * Drop every non-metadata table. Called when the schema_version
     * doesn't match the current baseline. Caches are downstream of
     * source files; mez dev rebuilds them on next run.
     *
     * FKs disabled during the drop because the v7 schema declared
     * REFERENCES; turning them off lets us drop in arbitrary order.
     * The catch-all list below covers every table we've ever created
     * — older legacy names included so v6/v7 caches both go away.
     */
    private fun dropAllTables() {
        // Enumerated from the database, not from a hand-written list. A list has to
        // be edited every time a table is added, and the failure when someone
        // forgets is not a missing drop — it is the NEXT version failing to open an
        // existing cache at all, because the surviving table collides with its own
        // CREATE. Asking sqlite_master cannot fall behind, and it also clears the
        // legacy names the list was carrying for v6/v7 caches.
        //
        // `metadata` is kept: the schema_version write follows this. `sqlite_%`
        // tables belong to SQLite itself and are not ours to drop.
        fun tablesWhere(predicate: String) = conn.createStatement().use { s ->
            s.executeQuery(
                """
                SELECT name FROM sqlite_master
                WHERE type = 'table'
                  AND name <> 'metadata'
                  AND name NOT LIKE 'sqlite_%'
                  AND $predicate
                """.trimIndent()
            ).use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } }
        }

        conn.createStatement().use { s ->
            s.executeUpdate("PRAGMA foreign_keys=OFF")
            // VIRTUAL tables first. An FTS5 table owns a family of shadow tables
            // (`_data`, `_idx`, `_content`, `_docsize`, `_config`) which are real
            // rows in sqlite_master but CANNOT be dropped directly — SQLite raises
            // "may not be dropped" — and which disappear with their parent. Dropping
            // the virtual table first makes them gone before the second pass looks.
            for (table in tablesWhere("sql LIKE 'CREATE VIRTUAL TABLE%'")) {
                s.executeUpdate("DROP TABLE IF EXISTS \"$table\"")
            }
            for (table in tablesWhere("sql NOT LIKE 'CREATE VIRTUAL TABLE%'")) {
                s.executeUpdate("DROP TABLE IF EXISTS \"$table\"")
            }
            s.executeUpdate("PRAGMA foreign_keys=ON")
        }
    }

    /**
     * Create the full schema from scratch. Same DDL applied to all three
     * files (cache, stdlib, deps); each owns its own scope, so there's
     * no `category` column — the file you're querying IS the scope.
     *
     * Highlights:
     *  - foreign_keys=ON; every hash-pointing column has REFERENCES declared
     *  - CHECK constraints on every enum-like column
     *  - ON DELETE CASCADE on natural-cleanup paths
     */
    private fun applyBaselineSchema() {
        conn.createStatement().use { s ->
            // ----------------------------------------------------------------
            // FILES & MODULES
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- modules: every Mezze source file this DB knows about.
                -- Keyed by namespaced module path (not raw filename).
                -- Cache validity: sha256(current file bytes) == source_hash.
                CREATE TABLE modules (
                    path        TEXT PRIMARY KEY,
                    file_path   TEXT,
                    source_hash TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())

            // ----------------------------------------------------------------
            // BLOBS — content-addressed storage for typed AST and lowered IR
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- blobs: two cells share one row — `typed` holds the per-decl
                -- TypedDecl, `ir` holds the lowered FunctionIR. The hash is
                -- the same identity across both forms.
                CREATE TABLE blobs (
                    hash       TEXT PRIMARY KEY,
                    kind       TEXT NOT NULL CHECK (kind IN ('FUNCTION','TYPE','ABILITY','ABILITY_IMPL','EFFECT','PERFORMER')),
                    visibility TEXT NOT NULL CHECK (visibility IN ('PUBLIC','PRIVATE')),
                    typed      BLOB,
                    ir         BLOB,
                    created_at INTEGER NOT NULL DEFAULT 0
                ) WITHOUT ROWID
            """.trimIndent())

            // ----------------------------------------------------------------
            // AST CACHES — parsed_modules, typed_modules
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- parsed_modules: cached ParsedAST per file. The CBOR blob
                -- includes ALL comments — leading, trailing, orphan, both
                -- regular # and doc ##. LSP and mez fmt skip parse on cold
                -- cache.
                CREATE TABLE parsed_modules (
                    module_path TEXT NOT NULL REFERENCES modules(path) ON DELETE CASCADE,
                    source_hash TEXT NOT NULL,
                    parsed_blob BLOB NOT NULL,
                    parsed_at   INTEGER NOT NULL,
                    PRIMARY KEY (module_path, source_hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_parsed_modules_path ON parsed_modules(module_path)")

            s.executeUpdate("""
                -- typed_modules: cached TypedAST per file. Skips whole-module
                -- typecheck on cold start when source hasn't changed.
                CREATE TABLE typed_modules (
                    module_path TEXT NOT NULL REFERENCES modules(path) ON DELETE CASCADE,
                    source_hash TEXT NOT NULL,
                    typed_blob  BLOB NOT NULL,
                    typed_at    INTEGER NOT NULL,
                    PRIMARY KEY (module_path, source_hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_typed_modules_path ON typed_modules(module_path)")

            // ----------------------------------------------------------------
            // DECLS — per-declaration index; the keystone for incremental
            // typecheck and the symbol index for LSP.
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- decls: per-decl source ranges + content hash. source_hash is
                -- the SHA-256 of THIS decl's source-text range (distinct from
                -- the file-level source_hash). `hash` matches blobs.hash —
                -- joins read naturally as `decls JOIN blobs USING (hash)`.
                -- hash not FK'd; the decl row may be registered before the
                -- blob is fully written (typed first, then IR).
                -- module_path is not FK'd to modules: checking writes a module's decls and
                -- no `modules` row (indexing writes that, with INSERT OR REPLACE).
                CREATE TABLE decls (
                    module_path TEXT NOT NULL,
                    decl_name   TEXT NOT NULL,
                    decl_kind   TEXT NOT NULL CHECK (decl_kind IN ('let','type','ability','effect','performer','impl')),
                    source_hash TEXT NOT NULL,
                    hash        TEXT NOT NULL,
                    start_line  INTEGER NOT NULL,
                    start_col   INTEGER NOT NULL,
                    end_line    INTEGER NOT NULL,
                    end_col     INTEGER NOT NULL,
                    doc         TEXT,
                    metadata    TEXT,
                    -- What checking adds (replaceCheckedDecls, its one writer): the identity as its
                    -- 32 raw bytes; where it is as character offsets; its type as printed (NULL when
                    -- written out it would be huge: type_large = 1, read type_bin); its type in the
                    -- checker's compact binary form, never parsed back from `type`; whether it is pub.
                    -- `hash` stays as text beside `id`: every other table joins on text identities.
                    id          BLOB,
                    start_off   INTEGER NOT NULL DEFAULT -1,
                    end_off     INTEGER NOT NULL DEFAULT -1,
                    type        TEXT,
                    type_large  INTEGER NOT NULL DEFAULT 0,
                    type_bin    BLOB,
                    exported    INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (module_path, decl_kind, decl_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_decls_name ON decls(decl_name)")
            // No index on source_hash: nothing looks a declaration up by its text.
            s.executeUpdate("CREATE INDEX idx_decls_hash ON decls(hash)")
            s.executeUpdate("CREATE INDEX idx_decls_kind_name ON decls(decl_kind, decl_name)")

            // ----------------------------------------------------------------
            // SIGNATURES
            //
            // A decl's type, stored as the tree it is. The previous shape was
            // three TEXT columns on `decls` -- the signature rendered to a
            // string, its effects and its constraints as JSON arrays -- which
            // made every question string surgery and made the central one
            // impossible: a rendered signature cannot be turned back into a type
            // to unify against, so it could only be displayed or substring
            // matched. Rows can be joined, and SignatureIndex.rebuild turns them
            // back into a MezzeType.
            //
            // owner_hash is not FK'd to decls: it is not always a decl hash, and a
            // signature may be written in the
            // same transaction as its decl and FK enforcement runs per-statement,
            // the same reason `names.hash` is not FK'd.
            // ----------------------------------------------------------------
            s.executeUpdate("""
                CREATE TABLE type_nodes (
                    -- WHOSE type this is: a declaration's hash for a signature, or a
                    -- TYPE's own structural hash for a standalone type (an ability
                    -- impl's target). Named owner_hash, not decl_hash, because
                    -- reading it as a decl hash sends a query joining to `decls` and
                    -- finding nothing.
                    owner_hash  TEXT NOT NULL,
                    -- Pre-order, root = 0. Stable for a given type, so a node's
                    -- id means the same thing on every re-index of that type.
                    node_id     INTEGER NOT NULL,
                    parent_id   INTEGER,           -- NULL for the root only
                    slot        TEXT NOT NULL,     -- root|param|return|field|ctor|arg|wrapped
                    ordinal     INTEGER NOT NULL,  -- position within a repeating slot
                    slot_label  TEXT,              -- field / constructor name under the parent
                    kind        TEXT NOT NULL,     -- fn|record|variant|app|var|newtype|int|...
                    label       TEXT,              -- the node's OWN name
                    type_hash   TEXT,              -- nominal identity, by hash not name
                    is_open     INTEGER NOT NULL DEFAULT 0,
                    performed   INTEGER NOT NULL DEFAULT 0,
                    is_residual INTEGER NOT NULL DEFAULT 0,
                    ref_owner   TEXT,
                    PRIMARY KEY (owner_hash, node_id)
                ) WITHOUT ROWID
            """.trimIndent())
            // Answers "which decls mention THIS type", which is the query a doc
            // browser and an agent both want, and which no rendered string could
            // serve without matching names instead of declarations.
            s.executeUpdate("CREATE INDEX idx_type_nodes_type_hash ON type_nodes(type_hash)")
            s.executeUpdate("CREATE INDEX idx_type_nodes_residual ON type_nodes(owner_hash, is_residual)")

            s.executeUpdate("""
                CREATE TABLE type_node_effects (
                    owner_hash   TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    effect_name TEXT NOT NULL,
                    effect_hash TEXT,
                    PRIMARY KEY (owner_hash, node_id, effect_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_type_node_effects_name ON type_node_effects(effect_name)")
            s.executeUpdate("CREATE INDEX idx_type_node_effects_hash ON type_node_effects(effect_hash)")

            s.executeUpdate("""
                CREATE TABLE type_node_constraints (
                    owner_hash    TEXT NOT NULL,
                    node_id      INTEGER NOT NULL,
                    ability_name TEXT NOT NULL,
                    ability_hash TEXT,
                    ordinal      INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (owner_hash, node_id, ability_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_type_node_constraints_name ON type_node_constraints(ability_name)")
            s.executeUpdate("CREATE INDEX idx_type_node_constraints_hash ON type_node_constraints(ability_hash)")

            // A module's own documentation: its leading `##` block.
            s.executeUpdate("CREATE TABLE module_docs (path TEXT PRIMARY KEY, doc TEXT NOT NULL) WITHOUT ROWID")

            // ----------------------------------------------------------------
            // DEFINITIONS
            //
            // What a type, ability or effect declaration DEFINES — fields,
            // constructors, operations — as trees shaped like signatures and
            // written by the same walker (`DefinitionIndex`). Separate tables,
            // because an owner hash may also own a signature here.
            // ----------------------------------------------------------------
            s.executeUpdate("""
                CREATE TABLE def_nodes (
                    owner_hash  TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    parent_id   INTEGER,
                    slot        TEXT NOT NULL,
                    ordinal     INTEGER NOT NULL,
                    slot_label  TEXT,
                    kind        TEXT NOT NULL,
                    label       TEXT,
                    type_hash   TEXT,
                    is_open     INTEGER NOT NULL DEFAULT 0,
                    performed   INTEGER NOT NULL DEFAULT 0,
                    is_residual INTEGER NOT NULL DEFAULT 0,
                    ref_owner   TEXT,
                    PRIMARY KEY (owner_hash, node_id)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE def_node_effects (
                    owner_hash   TEXT NOT NULL,
                    node_id     INTEGER NOT NULL,
                    effect_name TEXT NOT NULL,
                    effect_hash TEXT,
                    PRIMARY KEY (owner_hash, node_id, effect_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE def_node_constraints (
                    owner_hash    TEXT NOT NULL,
                    node_id      INTEGER NOT NULL,
                    ability_name TEXT NOT NULL,
                    ability_hash TEXT,
                    ordinal      INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (owner_hash, node_id, ability_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_def_nodes_type_hash ON def_nodes(type_hash)")
            s.executeUpdate("CREATE INDEX idx_def_nodes_slot_label ON def_nodes(slot, slot_label)")

            // ----------------------------------------------------------------
            // TEXT
            //
            // Names and doc comments, searchable by SUBSTRING. `decls` already
            // holds both, but only exactly: finding `binary_search_insert_point`
            // meant knowing how it starts, because a prefix `LIKE` is all a plain
            // column supports and `LIKE '%sea%'` cannot use an index at all.
            //
            // tokenize='trigram' is the point. The default tokenizer matches whole
            // words, so `sea` finds nothing in `binary_search_insert_point`;
            // trigram indexing makes any three-or-more-character infix findable,
            // which is what someone half-remembering a name actually types.
            // SqliteCapabilitiesTest pins that the bundled driver has it.
            //
            // The identifying columns are UNINDEXED: they are how a hit joins back
            // to `decls`, not something to search.
            // ----------------------------------------------------------------
            s.executeUpdate("""
                CREATE VIRTUAL TABLE decl_text USING fts5(
                    module_path UNINDEXED,
                    decl_kind   UNINDEXED,
                    decl_name,
                    doc,
                    tokenize='trigram'
                )
            """.trimIndent())
            // Rank weights live ON THE TABLE, not in the query. `bm25(...)` can only
            // be called with an UNQUALIFIED, unaliased table reference — probed
            // directly — and every decl query here is qualified (`stdlib.decls`)
            // because three databases are attached. Persisting the weights lets the
            // query order by the bare `rank` column, which does accept a qualified
            // FROM. One weight per column, unindexed ones included positionally:
            // a name hit outranks a doc-comment hit 10:1.
            s.executeUpdate(
                "INSERT INTO decl_text(decl_text, rank) VALUES('rank', 'bm25(0.0, 0.0, 10.0, 1.0)')"
            )

            // ----------------------------------------------------------------
            // LOOKUPS & CROSS-REFS
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- names: module-qualified name -> blob hash.
                -- hash not FK'd: a name registration may precede the blob
                -- write within the same transaction (StorePopulator orders
                -- this way for typed-only-then-IR), and FK enforcement runs
                -- per-statement.
                CREATE TABLE names (
                    module TEXT NOT NULL REFERENCES modules(path) ON DELETE CASCADE,
                    name   TEXT NOT NULL,
                    hash   TEXT NOT NULL,
                    PRIMARY KEY (module, name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_names_hash ON names(hash)")

            s.executeUpdate("""
                -- blob_owners: which blobs each owner (a module's declarations, an
                -- entry point's lowered functions) produces NOW. Re-indexing an owner
                -- replaces its rows; a blob no owner claims any more is deleted. No
                -- FK on hash: an owner may claim a blob written later in the same
                -- transaction, and a deleted blob takes its rows with it explicitly.
                CREATE TABLE blob_owners (
                    owner TEXT NOT NULL,
                    hash  TEXT NOT NULL,
                    PRIMARY KEY (owner, hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_blob_owners_hash ON blob_owners(hash)")

            s.executeUpdate("""
                -- edges: dependency graph between decls. Used for invalidation
                -- propagation and `mez build` reachability.
                -- edges: dependency graph between decls. Used for invalidation
                -- propagation and `mez build` reachability.
                --
                -- FK on from_hash but NOT on to_hash. Reason: edges may reference
                -- a target blob that hasn't been written yet (e.g., user code calls
                -- a stdlib function before stdlib is fully scattered, or two files
                -- compile in parallel). Dangling to_hash values are tolerated and
                -- "snap" into validity when the target eventually appears.
                --
                -- No FK on from_hash either: a DEPENDS edge is written by checking, from a
                -- declaration that has no blob (check writes none). A lowered edge goes with
                -- its blob in replaceBlobOwnership; a DEPENDS edge with its decl row.
                CREATE TABLE edges (
                    from_hash TEXT NOT NULL,
                    to_hash   TEXT NOT NULL,
                    kind      TEXT NOT NULL CHECK (kind IN ('CALLS','REFERENCES','IMPLEMENTS','DEPENDS')),
                    PRIMARY KEY (from_hash, to_hash, kind)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_edges_to ON edges(to_hash)")

            s.executeUpdate("""
                -- imports: every `use` declaration across the project.
                -- target_hash is NOT a FK (imported decl may live in another
                -- file not yet scattered) and is NULL when unresolved.
                CREATE TABLE imports (
                    module_path   TEXT NOT NULL REFERENCES modules(path) ON DELETE CASCADE,
                    local_name    TEXT NOT NULL,
                    target_module TEXT NOT NULL,
                    target_name   TEXT NOT NULL,
                    target_hash   TEXT,
                    start_line    INTEGER NOT NULL,
                    start_col     INTEGER NOT NULL,
                    end_line      INTEGER NOT NULL,
                    end_col       INTEGER NOT NULL,
                    PRIMARY KEY (module_path, local_name)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_imports_target ON imports(target_module, target_name)")

            s.executeUpdate("""
                -- usages: every place a hash is referenced from another decl.
                -- Powers LSP textDocument/references in O(1). target_hash is
                -- NOT a FK because the target may be cross-module / not yet
                -- in the cache. clearUsagesForFile handles cleanup.
                -- from_hash is the declaration the reference is written IN, and
                -- is_call marks the function position of a call: together, the
                -- SOURCE call graph. `edges` is built from lowered code, where an
                -- inlined helper has no inbound call at all.
                CREATE TABLE usages (
                    target_hash TEXT NOT NULL,
                    file_path   TEXT NOT NULL,
                    start_line  INTEGER NOT NULL,
                    start_col   INTEGER NOT NULL,
                    end_line    INTEGER NOT NULL,
                    end_col     INTEGER NOT NULL,
                    from_hash   TEXT NOT NULL,
                    is_call     INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_usages_target ON usages(target_hash)")
            s.executeUpdate("CREATE INDEX idx_usages_from ON usages(from_hash)")
            s.executeUpdate("CREATE INDEX idx_usages_file ON usages(file_path)")
            s.executeUpdate("""
                -- syntax_occurrences: every written expression node, by its
                -- std::syntax kind and what it spells, in the declaration it is
                -- in. A module's rows are replaced when it is re-indexed.
                CREATE TABLE syntax_occurrences (
                    module_path TEXT NOT NULL,
                    owner_hash  TEXT NOT NULL,
                    kind        TEXT NOT NULL,
                    symbol      TEXT,
                    file_path   TEXT,
                    start_line  INTEGER NOT NULL,
                    start_col   INTEGER NOT NULL,
                    end_line    INTEGER NOT NULL,
                    end_col     INTEGER NOT NULL
                )
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_occurrences_kind ON syntax_occurrences(kind, symbol)")

            // What a macro produced from an input. A macro is pure and its
            // identity covers everything it calls, so a row is true for as long
            // as the macro exists; an expansion is found here before the
            // macro's module is even type checked.
            s.executeUpdate("""
                CREATE TABLE macro_expansions (
                    macro_hash TEXT NOT NULL,
                    input_hash TEXT NOT NULL,
                    output     BLOB NOT NULL,
                    PRIMARY KEY (macro_hash, input_hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_occurrences_module ON syntax_occurrences(module_path)")

            // A module as recently checked: its interface, and its body, read only
            // when asked for. A row per module and `key` (what it was checked from),
            // the last CHECKED_STATES of a module kept: several processes share the
            // store (`mez dev` beside agents' `mez check`s), and one keeping another
            // state of a module must not take away the body a second one still reads
            // under its own key. Compiler-derived, so a new `mez` wipes it with the rest.
            s.executeUpdate("""
                CREATE TABLE checked_modules (
                    module_path TEXT NOT NULL,
                    key         TEXT NOT NULL,
                    interface   BLOB NOT NULL,
                    body        BLOB NOT NULL,
                    PRIMARY KEY (module_path, key)
                )
            """.trimIndent())

            // A declaration as lowering left it (its function and what lowering it
            // extracted), under the key of everything that lowering read. One row
            // per unit. Compiler-derived, wiped with the rest by a new `mez`.
            s.executeUpdate("""
                CREATE TABLE lowered_units (
                    unit TEXT PRIMARY KEY,
                    key  TEXT NOT NULL,
                    ir   BLOB NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())

            // A program's final IR, once: each function's element (the bytes a jar
            // carries) under the digest of those bytes, written if absent. Which
            // elements an entry's packed closure is made of: one row a function, in
            // hash order — the order it is packed in. An edit rewrites the rows of
            // the functions it changed; an element no closure names is deleted.
            // Which elements a unit's functions are (in order in its header; here so an
            // element some unit still names is never deleted). The encodings themselves are
            // in `ir_elements`, each once, shared with the packed closures that name them.
            s.executeUpdate("""
                CREATE TABLE unit_elements (
                    unit   TEXT NOT NULL,
                    digest BLOB NOT NULL,
                    PRIMARY KEY (unit, digest)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_unit_elements_digest ON unit_elements(digest)")
            s.executeUpdate("""
                CREATE TABLE ir_elements (
                    digest BLOB PRIMARY KEY,
                    bytes  BLOB NOT NULL
                )
            """.trimIndent())
            s.executeUpdate("""
                CREATE TABLE final_closure (
                    entry  TEXT NOT NULL,
                    hash   TEXT NOT NULL,
                    digest BLOB NOT NULL,
                    size   INTEGER NOT NULL,
                    PRIMARY KEY (entry, hash)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_final_closure_digest ON final_closure(digest)")
            // A program's final-IR index (FinalPrograms): a row a user function — its lowered
            // digest and what it names — so an edit's build rewrites only the rows it computed.
            s.executeUpdate("""
                CREATE TABLE final_index (
                    entry TEXT NOT NULL,
                    hash  TEXT NOT NULL,
                    row   BLOB NOT NULL,
                    PRIMARY KEY (entry, hash)
                ) WITHOUT ROWID
            """.trimIndent())

            // What checking a module warned of: one row a module, its warnings in the order given as
            // one compact value (`WarningRows`), replaced whenever the module is checked again. A
            // warning's file is null for the module's own. Compiler-derived, wiped with the rest by a new `mez`.
            s.executeUpdate("""
                CREATE TABLE module_warnings (
                    module_path TEXT PRIMARY KEY,
                    key         TEXT NOT NULL,
                    count       INTEGER NOT NULL,
                    data        BLOB NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())

            // What walking imports for impls needs of a module as last stamped: one small
            // row (imports and impls one per line), read for every module at once.
            s.executeUpdate("""
                CREATE TABLE module_closures (
                    module_path TEXT PRIMARY KEY,
                    compiler    TEXT NOT NULL,
                    file_path   TEXT NOT NULL,
                    source_hash TEXT NOT NULL,
                    tree_key    TEXT NOT NULL,
                    deps        TEXT NOT NULL,
                    impls       TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())

            // A module as recently stamped: the record of what it was stamped from
            // and what its importers need of it, and the stamped tree, read only
            // when asked for. A row per module and key, the last CHECKED_STATES kept
            // (as checked_modules): the newest row's record is the module's. Compiler-
            // derived, wiped with the rest by a new `mez`.
            s.executeUpdate("""
                CREATE TABLE stamped_modules (
                    module_path TEXT NOT NULL,
                    key         TEXT NOT NULL,
                    record      BLOB NOT NULL,
                    tree        BLOB NOT NULL,
                    impls       BLOB NOT NULL,
                    PRIMARY KEY (module_path, key)
                )
            """.trimIndent())

            // ----------------------------------------------------------------
            // DISPATCH REGISTRIES — ability impls, effect performers
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- ability_impls: ability impl registry for runtime dispatch.
                -- ability_hash is NOT a FK because the ability decl may live in
                -- another file/module not yet scattered. Same pattern as edges.
                CREATE TABLE ability_impls (
                    hash         TEXT PRIMARY KEY REFERENCES blobs(hash) ON DELETE CASCADE,
                    ability_hash TEXT NOT NULL,
                    module       TEXT
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_ability_impls_ability ON ability_impls(ability_hash)")

            s.executeUpdate("""
                -- ability_impl_targets: which types an impl is FOR, one row each.
                --
                -- This was a single `target_type` column on ability_impls holding the
                -- targets comma-joined, because an impl can have several: 80 of the
                -- stdlib's 310 do (class-param abilities like `NumAdd 'r for 'l`).
                -- Every reader therefore had to split a string, and none could join.
                --
                -- type_hash is the target type's STRUCTURAL hash, which is also the
                -- key its type tree is stored under in type_nodes — so a target can
                -- be rendered and unified against, not merely counted. It is
                -- deliberately NOT a decl hash: `Int` has no declaration.
                CREATE TABLE ability_impl_targets (
                    impl_hash TEXT NOT NULL REFERENCES ability_impls(hash) ON DELETE CASCADE,
                    ordinal   INTEGER NOT NULL,
                    type_hash TEXT NOT NULL,
                    PRIMARY KEY (impl_hash, ordinal)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_impl_targets_type ON ability_impl_targets(type_hash)")

            s.executeUpdate("""
                -- effect_performers: performer registry per effect.
                -- effect_hash is NOT a FK; same reasoning as edges.
                CREATE TABLE effect_performers (
                    hash           TEXT PRIMARY KEY REFERENCES blobs(hash) ON DELETE CASCADE,
                    effect_hash    TEXT NOT NULL,
                    performer_name TEXT NOT NULL,
                    module         TEXT
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_effect_performers_effect ON effect_performers(effect_hash)")

            // ----------------------------------------------------------------
            // MONO SPECIALIZATIONS — provenance for monomorphizer outputs.
            // Read by tools (debugger frame labels, LSP go-to-def) to map
            // a specialized blob back to the generic decl it specializes.
            // Never on the execution hot path. specialized_hash FK'd so
            // dropping a blob naturally cleans up its provenance row.
            // ----------------------------------------------------------------
            s.executeUpdate("""
                CREATE TABLE mono_specializations (
                    specialized_hash TEXT PRIMARY KEY REFERENCES blobs(hash) ON DELETE CASCADE,
                    generic_hash     TEXT NOT NULL,
                    type_args_cbor   BLOB NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_mono_specializations_generic ON mono_specializations(generic_hash)")

            // What each stored function is as CODE (`CodeHash`): several declarations
            // can share one. Goes with its blob.
            s.executeUpdate("""
                CREATE TABLE code_hashes (
                    hash      TEXT PRIMARY KEY REFERENCES blobs(hash) ON DELETE CASCADE,
                    code_hash TEXT NOT NULL
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_code_hashes_code ON code_hashes(code_hash)")

            // ----------------------------------------------------------------
            // APP MANIFESTS — entry points for `mez build`
            // ----------------------------------------------------------------
            s.executeUpdate("""
                -- apps: declared entry points from Mezze.toml.
                -- entry_module not FK'd; the module may be registered later.
                -- entry_hash is the entry function's content hash — the SOLE
                -- entry-point identity (== entry FunctionIR.hash). entry_name
                -- is display-only and NEVER a selection key.
                CREATE TABLE apps (
                    name         TEXT PRIMARY KEY,
                    entry_hash   TEXT NOT NULL,
                    entry_name   TEXT,
                    entry_module TEXT NOT NULL,
                    source_file  TEXT
                ) WITHOUT ROWID
            """.trimIndent())

            s.executeUpdate("""
                -- app_functions: ordered list of reachable function hashes
                -- per app. UNIQUE(app_name, ord) ensures no two functions
                -- share the same position in the manifest.
                -- hash not FK'd; populated by `mez build` from a transitive
                -- closure that may include hashes not yet in blobs.
                CREATE TABLE app_functions (
                    app_name TEXT NOT NULL REFERENCES apps(name) ON DELETE CASCADE,
                    hash     TEXT NOT NULL,
                    ord      INTEGER NOT NULL,
                    PRIMARY KEY (app_name, hash),
                    UNIQUE (app_name, ord)
                ) WITHOUT ROWID
            """.trimIndent())
            s.executeUpdate("CREATE INDEX idx_app_functions_app_ord ON app_functions(app_name, ord)")

            s.executeUpdate("""
                -- app_performers: performer records per app for dispatch.
                -- hash not FK'd; same reasoning as app_functions.
                CREATE TABLE app_performers (
                    app_name   TEXT NOT NULL REFERENCES apps(name) ON DELETE CASCADE,
                    record_idx INTEGER NOT NULL,
                    position   INTEGER NOT NULL,
                    hash       TEXT NOT NULL,
                    PRIMARY KEY (app_name, record_idx, position)
                ) WITHOUT ROWID
            """.trimIndent())
        }
    }


    // ====================================================================
    // BLOBS
    // ====================================================================

    private val putBlobStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO blobs (hash, kind, visibility, typed, ir)
            VALUES (?, ?, ?, ?, ?)
        """.trimIndent())
    }

    /**
     * Compressed on every core, then written in order on the connection: a cold
     * build's ~9,000 functions were ~20 MB deflated on the one writing thread.
     */
    override fun putBlobs(rows: List<BlobRow>) {
        if (rows.size < 64) { for (r in rows) putBlob(r.hash, r.kind, r.visibility, r.typed, r.ir); return }
        val packed = rows.parallelStream().map { StoredBytes.pack(it.typed) to StoredBytes.pack(it.ir) }.toList()
        synchronized(this) {
            for (i in rows.indices) {
                val r = rows[i]
                if (StoreVerification.enabled) getBlob(r.hash)?.let { held ->
                    refuseDifferentContent(r.hash, "typed", held.typed, r.typed)
                    refuseDifferentContent(r.hash, "lowered", held.ir, r.ir)
                }
                putBlobStmt.apply {
                    setString(1, r.hash.hex)
                    setString(2, r.kind.name)
                    setString(3, r.visibility.name)
                    setBytes(4, packed[i].first)
                    setBytes(5, packed[i].second)
                    executeUpdate()
                }
                l1Blobs[r.hash.hex] = r
                if (r.ir != null) l1IR[r.hash.hex] = r.ir
            }
        }
    }

    private val putIRStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT INTO blobs (hash, kind, visibility, typed, ir) VALUES (?, 'FUNCTION', 'PRIVATE', NULL, ?)
            ON CONFLICT(hash) DO UPDATE SET ir = excluded.ir
        """.trimIndent())
    }

    /**
     * One statement a function, nothing read back: an existing row keeps its typed
     * form, kind and visibility (an UPDATE, not the REPLACE that deletes the row and
     * every edge hanging off it). Compressed on every core first, as [putBlobs].
     */
    override fun putIRs(irs: Map<Hash, ByteArray>) {
        if (irs.isEmpty()) return
        val rows = irs.entries.toList()
        val packed = rows.parallelStream().map { StoredBytes.pack(it.value) }.toList()
        synchronized(this) {
            for (i in rows.indices) {
                val (h, ir) = rows[i]
                if (StoreVerification.enabled) getBlob(h)?.let { held -> refuseDifferentContent(h, "lowered", held.ir, ir) }
                putIRStmt.setString(1, h.hex)
                putIRStmt.setBytes(2, packed[i])
                putIRStmt.addBatch()
                // The row as it now is, if it is cached: its IR is this.
                l1Blobs[h.hex]?.let { l1Blobs[h.hex] = it.copy(ir = ir) }
                l1IR[h.hex] = ir
            }
            putIRStmt.executeBatch()
        }
    }

    @Synchronized
    override fun putBlob(hash: Hash, kind: BlobKind, visibility: Visibility, typed: ByteArray?, ir: ByteArray?) {
        // Across every tier: the stdlib's or a dependency's declaration under
        // this hash is as much a claim on it as this store's own.
        if (StoreVerification.enabled) getBlob(hash)?.let { held ->
            refuseDifferentContent(hash, "typed", held.typed, typed)
            refuseDifferentContent(hash, "lowered", held.ir, ir)
        }
        putBlobStmt.apply {
            setString(1, hash.hex)
            setString(2, kind.name)
            setString(3, visibility.name)
            setBytes(4, StoredBytes.pack(typed))
            setBytes(5, StoredBytes.pack(ir))
            executeUpdate()
        }
        l1Blobs[hash.hex] = BlobRow(hash, kind, visibility, typed, ir)
        if (ir != null) l1IR[hash.hex] = ir
    }

    private val getBlobStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            unionAll("SELECT hash, kind, visibility, typed, ir FROM <DB>.blobs WHERE hash = ?") + " LIMIT 1"
        )
    }

    @Synchronized
    override fun getBlob(hash: Hash): BlobRow? {
        l1Blobs[hash.hex]?.let { return it }
        for (i in 0..2) getBlobStmt.setString(i + 1, hash.hex)
        return getBlobStmt.executeQuery().use { rs ->
            if (rs.next()) rs.toBlobRow().also { l1Blobs[hash.hex] = it } else null
        }
    }

    private val blobExistsStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            unionAll("SELECT 1 FROM <DB>.blobs WHERE hash = ?") + " LIMIT 1"
        )
    }

    @Synchronized
    override fun blobExists(hash: Hash): Boolean {
        for (i in 0..2) blobExistsStmt.setString(i + 1, hash.hex)
        return blobExistsStmt.executeQuery().use { it.next() }
    }

    private val ownsBlobStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT 1 FROM main.blobs WHERE hash = ? LIMIT 1")
    }

    @Synchronized
    override fun ownsBlob(hash: Hash): Boolean {
        ownsBlobStmt.setString(1, hash.hex)
        return ownsBlobStmt.executeQuery().use { it.next() }
    }

    @Synchronized
    override fun blobsExist(hashes: Collection<Hash>): Set<Hash> {
        if (hashes.isEmpty()) return emptySet()
        val present = HashSet<Hash>(hashes.size)
        // Stay safe with a chunk size of 500. Three UNIONed clauses each
        // bind `chunk.size` placeholders, so total params per query is
        // `3 * chunk.size` — well under the SQLite limit.
        for (chunk in hashes.chunked(500)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = unionAll("SELECT hash FROM <DB>.blobs WHERE hash IN ($placeholders)")
            conn.prepareStatement(sql).use { stmt ->
                for (db in 0..2) {
                    chunk.forEachIndexed { i, h ->
                        stmt.setString(db * chunk.size + i + 1, h.hex)
                    }
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) present.add(Hash(rs.getString(1)))
                }
            }
        }
        return present
    }

    /**
     * The hashes among [hashes] a query answers with, asked in chunks: [template]
     * selects one hash column, `<IN>` is the placeholder list and `<DB>` the tier
     * (every tier, UNION ALL, or only `main`).
     */
    private fun selectHashes(hashes: Collection<Hash>, allTiers: Boolean, template: String): Set<Hash> {
        if (hashes.isEmpty()) return emptySet()
        val found = HashSet<Hash>()
        for (chunk in hashes.distinct().chunked(300)) {
            val one = template.replace("<IN>", chunk.joinToString(",", "(", ")") { "?" })
            val sql = if (allTiers) unionAll(one) else one.replace("<DB>", "main")
            conn.prepareStatement(sql).use { stmt ->
                for (tier in 0 until (if (allTiers) 3 else 1)) {
                    chunk.forEachIndexed { i, h -> stmt.setString(tier * chunk.size + i + 1, h.hex) }
                }
                stmt.executeQuery().use { rs -> while (rs.next()) found.add(Hash(rs.getString(1))) }
            }
        }
        return found
    }

    @Synchronized
    override fun blobsWithIR(hashes: Collection<Hash>): Set<Hash> =
        selectHashes(hashes, allTiers = true, "SELECT hash FROM <DB>.blobs WHERE ir IS NOT NULL AND hash IN <IN>")

    @Synchronized
    override fun ownedBlobs(hashes: Collection<Hash>): Set<Hash> =
        selectHashes(hashes, allTiers = false, "SELECT hash FROM <DB>.blobs WHERE hash IN <IN>")

    @Synchronized
    override fun edgeSources(hashes: Collection<Hash>): Set<Hash> =
        selectHashes(hashes, allTiers = true, "SELECT DISTINCT from_hash FROM <DB>.edges WHERE from_hash IN <IN>")

    private val getIRStmt: PreparedStatement by lazy {
        // Filter `ir IS NOT NULL` PER-TIER (inside each branch of UNION ALL)
        // rather than wrapping the union. Otherwise `LIMIT 1` picks `main`'s
        // null-ir row over a later tier's real bytes, and we miss the IR.
        // Scope-disjoint invariant means at most one tier has a real row;
        // this just defends against an IR-less placeholder shadowing it.
        conn.prepareStatement(
            unionAll("SELECT ir FROM <DB>.blobs WHERE hash = ? AND ir IS NOT NULL") + " LIMIT 1"
        )
    }

    @Synchronized
    override fun getIR(hash: Hash): ByteArray? {
        if (hash.hex in l1IR) return l1IR[hash.hex]
        for (i in 0..2) getIRStmt.setString(i + 1, hash.hex)
        return getIRStmt.executeQuery().use { rs ->
            val ir = if (rs.next()) StoredBytes.unpack(rs.getBytes("ir")) else null
            l1IR[hash.hex] = ir
            ir
        }
    }

    /**
     * Get every blob hash visible to this store — main + stdlib + deps. Used
     * by bulk-load paths (e.g. `PrecompiledStdlib`) that need to materialise
     * the entire IR set up front.
     *
     * Was `main`-only despite the name; now UNION-ALLs across all three
     * tiers so a project-mode store (`openProject`) sees its stdlib + deps
     * blobs too. De-duplicates: a hash present in multiple tiers (impossible
     * under the scope-disjoint invariant, but defensible) appears once.
     */
    override fun getAllBlobHashes(): List<Hash> {
        val result = LinkedHashSet<Hash>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(unionAll("SELECT hash FROM <DB>.blobs")).use { rs ->
                while (rs.next()) {
                    result.add(Hash(rs.getString("hash")))
                }
            }
        }
        return result.toList()
    }

    // ====================================================================
    // NAMES
    // ====================================================================

    private val registerNameStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO names (module, name, hash) VALUES (?, ?, ?)")
    }

    @Synchronized
    override fun registerName(module: String, name: String, hash: Hash) {
        registerNameStmt.apply {
            setString(1, module)
            setString(2, name)
            setString(3, hash.hex)
            executeUpdate()
        }
        l1Names[nameKey(module, name)] = hash
    }

    private val resolveNameStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            unionAll("SELECT hash FROM <DB>.names WHERE module = ? AND name = ?") + " LIMIT 1"
        )
    }

    @Synchronized
    override fun resolveName(module: String, name: String): Hash? {
        val key = nameKey(module, name)
        if (key in l1Names) return l1Names[key]
        for (i in 0..2) {
            resolveNameStmt.setString(i * 2 + 1, module)
            resolveNameStmt.setString(i * 2 + 2, name)
        }
        return resolveNameStmt.executeQuery().use { rs ->
            val hash = if (rs.next()) Hash(rs.getString(1)) else null
            l1Names[key] = hash
            hash
        }
    }

    private val getNamesForHashStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT module, name, hash FROM <DB>.names WHERE hash = ?"))
    }

    @Synchronized
    override fun getNamesForHash(hash: Hash): List<NameRow> {
        for (i in 0..2) getNamesForHashStmt.setString(i + 1, hash.hex)
        return getNamesForHashStmt.executeQuery().use { rs -> rs.collectNameRows() }
    }

    private val getModuleExportsStmt: PreparedStatement by lazy {
        // JOIN blobs needs to look in the same DB as names, since blobs
        // and names of stdlib live in stdlib.sqlite (not main.blobs).
        conn.prepareStatement(unionAll("""
            SELECT n.module, n.name, n.hash FROM <DB>.names n
            JOIN <DB>.blobs b ON n.hash = b.hash
            WHERE n.module = ? AND b.visibility = 'PUBLIC'
        """.trimIndent()))
    }

    @Synchronized
    override fun getModuleExports(module: String): List<NameRow> {
        for (i in 0..2) getModuleExportsStmt.setString(i + 1, module)
        return getModuleExportsStmt.executeQuery().use { rs -> rs.collectNameRows() }
    }

    private val searchExportsStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT n.module, n.name, n.hash FROM <DB>.names n
            JOIN <DB>.blobs b ON n.hash = b.hash
            WHERE n.name LIKE ? ESCAPE '\' AND b.visibility = 'PUBLIC'
        """.trimIndent()) + " LIMIT 50")
    }

    @Synchronized
    override fun searchExportsByName(query: String): List<NameRow> {
        val pattern = "${escapeLikePattern(query)}%"
        for (i in 0..2) searchExportsStmt.setString(i + 1, pattern)
        return searchExportsStmt.executeQuery().use { rs -> rs.collectNameRows() }
    }

    // ====================================================================
    // MODULES
    // ====================================================================

    private val putModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO modules (path, file_path, source_hash) VALUES (?, ?, ?)")
    }

    @Synchronized
    override fun putModule(path: String, filePath: String?, sourceHash: String) {
        val name = filePath?.let(::named)
        putModuleStmt.apply {
            setString(1, path)
            setString(2, name)
            setString(3, sourceHash)
            executeUpdate()
        }
        l1Modules[path] = ModuleRow(path, name, sourceHash)
    }

    private val getModuleStmt: PreparedStatement by lazy {
        // UNION across all three attached DBs. Module paths don't
        // overlap (std::* in stdlib, dep prefixes in deps, else cache),
        // so the result is at most one row.
        conn.prepareStatement("""
            SELECT path, file_path, source_hash FROM main.modules WHERE path = ?
            UNION ALL
            SELECT path, file_path, source_hash FROM stdlib.modules WHERE path = ?
            UNION ALL
            SELECT path, file_path, source_hash FROM deps.modules WHERE path = ?
            LIMIT 1
        """.trimIndent())
    }

    // A module's documentation, in a table of its own: `putModule` REPLACES the
    // module row, which would drop a column stored on it.
    private val putModuleDocStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO module_docs (path, doc) VALUES (?, ?)")
    }
    private val deleteModuleDocStmt: PreparedStatement by lazy {
        conn.prepareStatement("DELETE FROM module_docs WHERE path = ?")
    }
    private val getModuleDocStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT doc FROM <DB>.module_docs WHERE path = ?"))
    }

    @Synchronized
    override fun putModuleDoc(path: String, doc: String?) {
        if (doc == null) {
            deleteModuleDocStmt.setString(1, path); deleteModuleDocStmt.executeUpdate()
        } else {
            putModuleDocStmt.setString(1, path); putModuleDocStmt.setString(2, doc); putModuleDocStmt.executeUpdate()
        }
    }

    @Synchronized
    override fun getModuleDoc(path: String): String? {
        for (i in 1..3) getModuleDocStmt.setString(i, path)
        return getModuleDocStmt.executeQuery().use { rs -> if (rs.next()) rs.getString("doc") else null }
    }

    // The tier IS the attached database a module row lives in.
    private val getModuleTierStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "SELECT 'main' AS tier FROM main.modules WHERE path = ? " +
                "UNION ALL SELECT 'stdlib' FROM stdlib.modules WHERE path = ? " +
                "UNION ALL SELECT 'deps' FROM deps.modules WHERE path = ?"
        )
    }

    @Synchronized
    override fun getModuleTier(path: String): StoreTier? {
        for (i in 1..3) getModuleTierStmt.setString(i, path)
        return getModuleTierStmt.executeQuery().use { rs ->
            if (!rs.next()) null else when (rs.getString("tier")) {
                "main" -> StoreTier.PROJECT
                "stdlib" -> StoreTier.STDLIB
                "deps" -> StoreTier.DEPENDENCY
                else -> error("unknown store tier")
            }
        }
    }

    @Synchronized
    override fun getModule(path: String): ModuleRow? {
        if (path in l1Modules) return l1Modules[path]
        getModuleStmt.setString(1, path)
        getModuleStmt.setString(2, path)
        getModuleStmt.setString(3, path)
        return getModuleStmt.executeQuery().use { rs ->
            val row = if (rs.next()) ModuleRow(
                path = rs.getString("path"),
                filePath = rs.getString("file_path"),
                sourceHash = rs.getString("source_hash"),
            ) else null
            l1Modules[path] = row
            row
        }
    }

    private val isFileStaleStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT 1 FROM modules WHERE file_path = ? AND source_hash = ? LIMIT 1")
    }

    @Synchronized
    override fun isFileStale(filePath: String, currentSourceHash: String): Boolean {
        isFileStaleStmt.setString(1, named(filePath))
        isFileStaleStmt.setString(2, currentSourceHash)
        return !isFileStaleStmt.executeQuery().use { it.next() }
    }

    /**
     * Walk every module across cache + stdlib + deps. UNION ALL works
     * because module paths don't overlap across DBs (std::* lives in
     * stdlib, dep prefixes in deps, everything else in cache).
     */
    @Synchronized
    override fun getAllModules(): List<ModuleRow> {
        val sql = """
            SELECT path, file_path, source_hash FROM main.modules
            UNION ALL
            SELECT path, file_path, source_hash FROM stdlib.modules
            UNION ALL
            SELECT path, file_path, source_hash FROM deps.modules
        """.trimIndent()
        return conn.createStatement().use { s ->
            s.executeQuery(sql).use { rs ->
                val list = mutableListOf<ModuleRow>()
                while (rs.next()) {
                    list.add(ModuleRow(
                        path = rs.getString("path"),
                        filePath = rs.getString("file_path"),
                        sourceHash = rs.getString("source_hash"),
                    ))
                }
                list
            }
        }
    }


    // ====================================================================
    // EDGES
    // ====================================================================

    private val addEdgeStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR IGNORE INTO edges (from_hash, to_hash, kind) VALUES (?, ?, ?)")
    }

    @Synchronized
    override fun addEdges(edges: Collection<EdgeRow>) {
        if (edges.isEmpty()) return
        addEdgeStmt.apply {
            for (e in edges) { setString(1, e.fromHash.hex); setString(2, e.toHash.hex); setString(3, e.kind.name); addBatch() }
            executeBatch()
        }
    }

    @Synchronized
    override fun addEdge(fromHash: Hash, toHash: Hash, kind: EdgeKind) {
        addEdgeStmt.apply {
            setString(1, fromHash.hex)
            setString(2, toHash.hex)
            setString(3, kind.name)
            executeUpdate()
        }
    }

    private val getEdgesFromStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT from_hash, to_hash, kind FROM <DB>.edges WHERE from_hash = ?"))
    }

    @Synchronized
    override fun getEdgesFrom(hash: Hash): List<EdgeRow> {
        for (i in 0..2) getEdgesFromStmt.setString(i + 1, hash.hex)
        return getEdgesFromStmt.executeQuery().use { rs -> rs.collectEdgeRows() }
    }

    private val getEdgesToStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT from_hash, to_hash, kind FROM <DB>.edges WHERE to_hash = ?"))
    }

    @Synchronized
    override fun getEdgesTo(hash: Hash): List<EdgeRow> {
        for (i in 0..2) getEdgesToStmt.setString(i + 1, hash.hex)
        return getEdgesToStmt.executeQuery().use { rs -> rs.collectEdgeRows() }
    }

    /**
     * Transitive reachability, as a breadth-first expansion — one indexed query per
     * LEVEL, not one per node and not one recursive query.
     *
     * A `WITH RECURSIVE … UNION` CTE is the obvious way to write this and it HANGS.
     * `UNION` dedups whole rows, so carrying a `depth` column makes `(a,0)`,
     * `(a,1)`, `(a,2)` … all distinct and a cycle generates rows forever: on a
     * direct self-call (`a` calls `a`) the query never returns. An earlier probe of
     * mine appeared to prove cycles were safe only because it carried a
     * `depth < 20` guard, and removing that guard removed the termination. A
     * store query must never hang, the same invariant the parser holds.
     *
     * Dropping `depth` would make the CTE terminate, but depth is what lets a caller
     * say "direct callers first" or bound a neighbourhood. BFS keeps it and cannot
     * loop: the visited set only grows, and the graph is finite.
     *
     * Levels are usually few — a call graph's diameter, not its size.
     */
    private fun traverse(
        hash: Hash,
        kinds: Set<EdgeKind>,
        maxDepth: Int?,
        followTo: Boolean,
    ): List<ReachableRow> {
        if (kinds.isEmpty()) return emptyList()
        val fromCol = if (followTo) "from_hash" else "to_hash"
        val toCol = if (followTo) "to_hash" else "from_hash"
        val kindList = kinds.joinToString(", ") { "'${it.name}'" }

        val seen = mutableMapOf(hash.hex to 0)
        var frontier = listOf(hash.hex)
        var depth = 0
        while (frontier.isNotEmpty() && (maxDepth == null || depth < maxDepth)) {
            depth++
            val placeholders = frontier.joinToString(", ") { "?" }
            // Every attached database, because a project function calling into the
            // stdlib is one edge and stopping at the tier boundary would report a
            // closure that is simply wrong.
            val sql = """
                SELECT DISTINCT $toCol AS next FROM main.edges
                    WHERE $fromCol IN ($placeholders) AND kind IN ($kindList)
                UNION
                SELECT DISTINCT $toCol AS next FROM stdlib.edges
                    WHERE $fromCol IN ($placeholders) AND kind IN ($kindList)
                UNION
                SELECT DISTINCT $toCol AS next FROM deps.edges
                    WHERE $fromCol IN ($placeholders) AND kind IN ($kindList)
            """.trimIndent()
            val next = conn.prepareStatement(sql).use { stmt ->
                for (db in 0..2) frontier.forEachIndexed { i, h ->
                    stmt.setString(db * frontier.size + i + 1, h)
                }
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString("next")) }
                }
            }
            frontier = next.filter { seen.putIfAbsent(it, depth) == null }
        }
        // The start is excluded even when a cycle makes it reachable from itself.
        return seen.filterKeys { it != hash.hex }
            .map { (h, d) -> ReachableRow(Hash(h), d) }
            .sortedWith(compareBy({ it.depth }, { it.hash.hex }))
    }

    @Synchronized
    override fun transitiveEdgesFrom(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        traverse(hash, kinds, maxDepth, followTo = true)

    @Synchronized
    override fun transitiveEdgesTo(hash: Hash, kinds: Set<EdgeKind>, maxDepth: Int?): List<ReachableRow> =
        traverse(hash, kinds, maxDepth, followTo = false)

    /**
     * Private, and referenced from nowhere OUTSIDE its own body.
     *
     * Based on `usages` — SOURCE references — and deliberately NOT on `edges`. The
     * edge graph is built from LOWERED code, so a small helper inlined into its
     * callers has no inbound call edge while being plainly referenced in the source.
     * Using edges made this report wrong rather than conservative: it named
     * `json_to_bytes`, which has eight source references two lines below its own
     * definition, along with 17 others.
     *
     * Self-references do not count. A private function that only calls itself is
     * unreachable, so a usage written inside the declaration itself (`from_hash`)
     * is excluded — otherwise every recursive helper would look used. This used
     * to be guessed from the declaration's line span.
     */
    @Synchronized
    override fun findUnreferencedDecls(modulePath: String?): List<DeclRow> {
        val moduleFilter = if (modulePath == null) "" else "AND d.module_path = ?"
        val sql = "SELECT * FROM (" + unionAll("""
            SELECT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.blobs b ON b.hash = d.hash AND b.visibility <> 'PUBLIC'
            WHERE NOT EXISTS (
                SELECT 1 FROM main.usages u
                WHERE u.target_hash = d.hash AND u.from_hash <> d.hash
                UNION ALL
                SELECT 1 FROM stdlib.usages u
                WHERE u.target_hash = d.hash AND u.from_hash <> d.hash
                UNION ALL
                SELECT 1 FROM deps.usages u
                WHERE u.target_hash = d.hash AND u.from_hash <> d.hash
            )
            $moduleFilter
        """.trimIndent()) + ") ORDER BY module_path, decl_name"
        return conn.prepareStatement(sql).use { stmt ->
            if (modulePath != null) for (db in 0..2) stmt.setString(db + 1, modulePath)
            stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDeclRow()) } }
        }
    }

    @Synchronized
    override fun getAllEdges(kinds: Set<EdgeKind>): List<EdgeRow> {
        if (kinds.isEmpty()) return emptyList()
        val kindList = kinds.joinToString(", ") { "'${it.name}'" }
        return conn.prepareStatement(
            unionAll("SELECT from_hash, to_hash, kind FROM <DB>.edges WHERE kind IN ($kindList)")
        ).use { stmt -> stmt.executeQuery().use { rs -> rs.collectEdgeRows() } }
    }

    @Synchronized
    override fun getTransitiveClosure(entryHash: Hash): Set<Hash> {
        val visited = mutableSetOf<Hash>()
        val queue = ArrayDeque<Hash>()
        queue.add(entryHash)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            for (edge in getEdgesFrom(current)) {
                if (edge.toHash !in visited) {
                    queue.add(edge.toHash)
                }
            }
        }
        return visited
    }

    // ====================================================================
    // ABILITY / EFFECT INDEX
    // ====================================================================

    private val putAbilityImplStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO ability_impls (hash, ability_hash, module) VALUES (?, ?, ?)")
    }

    private val putImplTargetStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "INSERT OR REPLACE INTO ability_impl_targets (impl_hash, ordinal, type_hash) VALUES (?, ?, ?)"
        )
    }

    private val deleteImplTargetsStmt: PreparedStatement by lazy {
        conn.prepareStatement("DELETE FROM ability_impl_targets WHERE impl_hash = ?")
    }

    @Synchronized
    override fun putAbilityImpl(hash: Hash, abilityHash: Hash, targetTypeHashes: List<Hash>, module: String?) {
        putAbilityImplStmt.apply {
            setString(1, hash.hex)
            setString(2, abilityHash.hex)
            setString(3, module)
            executeUpdate()
        }
        // The targets are one VALUE — replace them wholesale, or an impl re-indexed
        // with fewer targets keeps the old tail, the same trap as a signature.
        deleteImplTargetsStmt.apply { setString(1, hash.hex); executeUpdate() }
        targetTypeHashes.forEachIndexed { i, target ->
            putImplTargetStmt.apply {
                setString(1, hash.hex)
                setInt(2, i)
                setString(3, target.hex)
                executeUpdate()
            }
        }
    }

    private val getAbilityImplsStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll(
            "SELECT hash, ability_hash, module FROM <DB>.ability_impls WHERE ability_hash = ?"
        ))
    }

    private fun ResultSet.toAbilityImplRow() = AbilityImplRow(
        hash = Hash(getString("hash")),
        abilityHash = Hash(getString("ability_hash")),
        module = getString("module"),
    )

    @Synchronized
    override fun getAbilityImpls(abilityHash: Hash): List<AbilityImplRow> {
        for (i in 0..2) getAbilityImplsStmt.setString(i + 1, abilityHash.hex)
        return getAbilityImplsStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toAbilityImplRow()) }
        }
    }

    private val getImplTargetsStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "SELECT * FROM (" + unionAll(
                "SELECT ordinal, type_hash FROM <DB>.ability_impl_targets WHERE impl_hash = ?"
            ) + ") ORDER BY ordinal"
        )
    }

    @Synchronized
    override fun getImplTargets(implHash: Hash): List<Hash> {
        for (i in 0..2) getImplTargetsStmt.setString(i + 1, implHash.hex)
        return getImplTargetsStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(Hash(rs.getString("type_hash"))) }
        }
    }

    // Name -> DECLARATION -> impls, in one query. Resolving through the decl is the
    // point: two modules may each declare `Ord`, and impls of one say nothing about
    // the other. A query keyed on the name alone would merge them.
    private val findAbilityImplsByNameStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT i.hash, i.ability_hash, i.module
            FROM <DB>.decls d
            JOIN <DB>.ability_impls i ON i.ability_hash = d.hash
            WHERE d.decl_kind = 'ability' AND d.decl_name = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun findAbilityImplsByName(abilityName: String): List<AbilityImplRow> {
        for (i in 0..2) findAbilityImplsByNameStmt.setString(i + 1, abilityName)
        return findAbilityImplsByNameStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toAbilityImplRow()) }
        }.distinct()
    }

    private val getAbilityImplForTypeStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            unionAll(
                // The RECEIVER, which is the LAST target: an ability writes class
                // parameters before `for` and the receiver after
                // (`impl FromJson 'a for Json`). Keying on ordinal 0 would match the
                // class parameter — usually a bare type variable, so it would match
                // every impl of the ability.
                "SELECT i.hash FROM <DB>.ability_impls i " +
                    "JOIN <DB>.ability_impl_targets t ON t.impl_hash = i.hash " +
                    "AND t.ordinal = (SELECT MAX(ordinal) FROM <DB>.ability_impl_targets " +
                    "                 WHERE impl_hash = i.hash) " +
                    "WHERE i.ability_hash = ? AND t.type_hash = ?"
            ) + " LIMIT 1"
        )
    }

    private val getAllAbilityImplsStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT hash, ability_hash, module FROM <DB>.ability_impls"))
    }

    @Synchronized
    override fun getAllAbilityImpls(): List<AbilityImplRow> =
        getAllAbilityImplsStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toAbilityImplRow()) }
        }.distinct()

    // The receiver is the LAST target, as in getAbilityImplForType above.
    private val findImplsForTypeStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "SELECT DISTINCT * FROM (" + unionAll(
                "SELECT i.hash, i.ability_hash, i.module FROM <DB>.ability_impls i " +
                    "JOIN <DB>.ability_impl_targets t ON t.impl_hash = i.hash " +
                    "AND t.ordinal = (SELECT MAX(ordinal) FROM <DB>.ability_impl_targets " +
                    "                 WHERE impl_hash = i.hash) " +
                    "WHERE t.type_hash = ?"
            ) + ") ORDER BY ability_hash, hash"
        )
    }

    @Synchronized
    override fun findImplsForType(targetTypeHash: Hash): List<AbilityImplRow> {
        for (i in 0..2) findImplsForTypeStmt.setString(i + 1, targetTypeHash.hex)
        return findImplsForTypeStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toAbilityImplRow()) }
        }
    }

    @Synchronized
    override fun getAbilityImplForType(abilityHash: Hash, targetTypeHash: Hash): Hash? {
        for (i in 0..2) {
            getAbilityImplForTypeStmt.setString(i * 2 + 1, abilityHash.hex)
            getAbilityImplForTypeStmt.setString(i * 2 + 2, targetTypeHash.hex)
        }
        return getAbilityImplForTypeStmt.executeQuery().use { rs ->
            if (rs.next()) Hash(rs.getString("hash")) else null
        }
    }

    private val putEffectPerformerStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO effect_performers (hash, effect_hash, performer_name, module) VALUES (?, ?, ?, ?)")
    }

    @Synchronized
    override fun putEffectPerformer(hash: Hash, effectHash: Hash, performerName: String, module: String?) {
        putEffectPerformerStmt.apply {
            setString(1, hash.hex)
            setString(2, effectHash.hex)
            setString(3, performerName)
            setString(4, module)
            executeUpdate()
        }
    }

    private val getEffectPerformersStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll(
            "SELECT hash, effect_hash, performer_name, module FROM <DB>.effect_performers WHERE effect_hash = ?"
        ))
    }

    @Synchronized
    override fun getEffectPerformers(effectHash: Hash): List<EffectPerformerRow> {
        for (i in 0..2) getEffectPerformersStmt.setString(i + 1, effectHash.hex)
        return getEffectPerformersStmt.executeQuery().use { rs ->
            val list = mutableListOf<EffectPerformerRow>()
            while (rs.next()) {
                list.add(EffectPerformerRow(
                    hash = Hash(rs.getString("hash")),
                    effectHash = Hash(rs.getString("effect_hash")),
                    performerName = rs.getString("performer_name"),
                    module = rs.getString("module")
                ))
            }
            list
        }
    }

    // ====================================================================
    // USAGES (LSP cross-file find-references)
    // ====================================================================

    private val putUsageStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT INTO usages (target_hash, file_path, start_line, start_col, end_line, end_col, from_hash, is_call)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun putUsage(
        targetHash: Hash, filePath: String, startLine: Int, startCol: Int, endLine: Int, endCol: Int,
        fromHash: Hash, isCall: Boolean,
    ) {
        putUsageStmt.apply {
            setString(1, targetHash.hex)
            setString(2, named(filePath))
            setInt(3, startLine)
            setInt(4, startCol)
            setInt(5, endLine)
            setInt(6, endCol)
            setString(7, fromHash.hex)
            setInt(8, if (isCall) 1 else 0)
            executeUpdate()
        }
    }

    // Spans every attached database, like every other lookup. It used to read `main`
    // only, so "find all references" reported NOTHING for any stdlib declaration —
    // 2,429 of the stdlib's 2,539 usage rows were unreachable, and the answer came
    // back as a confident zero.
    private val getUsagesStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll(
            "SELECT $USAGE_COLUMNS FROM <DB>.usages WHERE target_hash = ?"
        ))
    }

    private val getUsagesFromStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll(
            "SELECT $USAGE_COLUMNS FROM <DB>.usages WHERE from_hash = ?"
        ))
    }

    private fun readUsages(stmt: PreparedStatement, hash: Hash): List<UsageRow> {
        for (db in 0..2) stmt.setString(db + 1, hash.hex)
        return stmt.executeQuery().use { rs ->
            val list = mutableListOf<UsageRow>()
            while (rs.next()) {
                list.add(UsageRow(
                    targetHash = Hash(rs.getString("target_hash")),
                    filePath = rs.getString("file_path"),
                    startLine = rs.getInt("start_line"),
                    startCol = rs.getInt("start_col"),
                    endLine = rs.getInt("end_line"),
                    endCol = rs.getInt("end_col"),
                    fromHash = Hash(rs.getString("from_hash")),
                    isCall = rs.getInt("is_call") != 0,
                ))
            }
            list
        }
    }

    @Synchronized
    override fun getUsages(targetHash: Hash): List<UsageRow> = readUsages(getUsagesStmt, targetHash)

    @Synchronized
    override fun getUsagesFrom(fromHash: Hash): List<UsageRow> = readUsages(getUsagesFromStmt, fromHash)

    private val clearUsagesStmt: PreparedStatement by lazy {
        conn.prepareStatement("DELETE FROM usages WHERE file_path = ?")
    }

    @Synchronized
    override fun clearUsagesForFile(filePath: String) {
        clearUsagesStmt.setString(1, named(filePath))
        clearUsagesStmt.executeUpdate()
    }

    private val putExpansionStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO macro_expansions (macro_hash, input_hash, output) VALUES (?, ?, ?)")
    }

    @Synchronized
    override fun putExpansion(macro: Hash, inputHash: String, output: ByteArray) {
        putExpansionStmt.setString(1, macro.hex)
        putExpansionStmt.setString(2, inputHash)
        putExpansionStmt.setBytes(3, StoredBytes.pack(output))
        putExpansionStmt.executeUpdate()
    }

    private val getExpansionStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT output FROM macro_expansions WHERE macro_hash = ? AND input_hash = ?")
    }

    @Synchronized
    override fun getExpansion(macro: Hash, inputHash: String): ByteArray? {
        getExpansionStmt.setString(1, macro.hex)
        getExpansionStmt.setString(2, inputHash)
        return getExpansionStmt.executeQuery().use { rs -> if (rs.next()) StoredBytes.unpack(rs.getBytes(1)) else null }
    }

    /**
     * For a run that writes much and reads little of what it writes (a cold `mez check` keeps every
     * module it checks): checkpoint the WAL when the writes pause ([writesPaused]) and every 128 MB
     * of pages, rather than every 4 MB. Each checkpoint syncs the file; one every 4 MB made writing a
     * large project's rows slower than checking its modules, and what waited to be written was held
     * meanwhile. Left all to [close], the checkpoint was paid when the run ended.
     */
    @Synchronized
    fun deferCheckpoints() {
        // Every 128 MB of log, whatever the page size.
        conn.createStatement().use { it.execute("PRAGMA wal_autocheckpoint=${(128 shl 20) / walPageBytes}") }
        checkpointsDeferred = true
    }

    private var checkpointsDeferred = false

    /** The file's page size, as [configurePragmas] found it: checkpoint intervals are set in pages. */
    private var walPageBytes = 4096

    /** Bytes of rows put since the last checkpoint this store asked for — held under its lock. */
    private var putSinceCheckpoint = 0L

    @Synchronized
    override fun writesPaused() {
        if (!checkpointsDeferred || putSinceCheckpoint < PAUSE_CHECKPOINT_BYTES) return
        if (checkpointsInBackground) { checkpointSoon(); return }
        conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }
        putSinceCheckpoint = 0
    }

    /**
     * Whether [writesPaused] checkpoints on its own connection and thread ([checkpointSoon]) rather
     * than on the writer's, holding the store: for a build, whose next write (its store write after
     * the units it kept) would otherwise wait for the copy. Set by the run that wants it.
     */
    @Volatile var checkpointsInBackground = false

    /**
     * Copy what is committed from the log into the file now, beside whatever runs next — for a
     * run that has written what it will (a build's store write ends beside its jar): the close
     * that ends the run then finds little left to copy.
     */
    @Synchronized
    fun checkpointSoon() {
        putSinceCheckpoint = 0
        // On a connection of its own, on a thread of its own: copying the log into the file does not
        // hold this store (and whoever writes it next) meanwhile. PASSIVE: it takes what is committed
        // and never waits for a writer or a reader.
        val f = readerFile
        if (f == null) { conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") }; return }
        synchronized(readerLock) {
            if (readerClosed) return
            (checkpointer ?: Checkpointer(f).also { checkpointer = it }).poke()
        }
    }

    /** The background checkpoint of [writesPaused] (a file store's), stopped before the store closes. */
    private var checkpointer: Checkpointer? = null

    private class Checkpointer(private val file: File) {
        private val wake = java.util.concurrent.Semaphore(0)
        @Volatile private var stopping = false
        private val thread = Thread({ run() }, "mez-store-checkpoint").apply { isDaemon = true; start() }

        fun poke() { if (wake.availablePermits() == 0) wake.release() }

        private fun run() {
            var c: Connection? = null
            try {
                while (true) {
                    wake.acquire()
                    if (stopping) break
                    val conn = c ?: DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").also { n ->
                        n.createStatement().use { it.execute("PRAGMA busy_timeout=5000"); it.execute("PRAGMA cache_size=-1024") }
                        c = n
                    }
                    PhaseTiming.phase(null, "store-checkpoint") { conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(PASSIVE)") } }
                }
            } catch (_: Throwable) {
                // A checkpoint is an optimisation: the last close makes one whatever happened here.
            } finally {
                runCatching { c?.close() }
            }
        }

        /** Let the checkpoint under way finish, and close its connection. */
        fun stop() {
            stopping = true
            wake.release()
            thread.join()
        }
    }

    private val putCheckedStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO checked_modules (module_path, key, interface, body) VALUES (?, ?, ?, ?)")
    }

    private val pruneCheckedStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "DELETE FROM checked_modules WHERE module_path = ? AND rowid NOT IN " +
                "(SELECT rowid FROM checked_modules WHERE module_path = ? ORDER BY rowid DESC LIMIT ?)"
        )
    }

    // Kept as written, not deflated (schema 26): what is put here is compact
    // already (CompactBinary), and deflating it cost more than encoding it.
    override fun putCheckedModule(modulePath: String, key: String, interfaceBytes: ByteArray, body: ByteArray) {
        val packedInterface = interfaceBytes
        val packedBody = body
        synchronized(this) {
            putCheckedStmt.setString(1, modulePath)
            putCheckedStmt.setString(2, key)
            putCheckedStmt.setBytes(3, packedInterface)
            putCheckedStmt.setBytes(4, packedBody)
            putCheckedStmt.executeUpdate()
            // The newest states stay (a replaced row is re-inserted, so newest by rowid); older ones go.
            pruneCheckedStmt.setString(1, modulePath)
            pruneCheckedStmt.setString(2, modulePath)
            pruneCheckedStmt.setInt(3, com.mezze.language.store.CHECKED_STATES)
            pruneCheckedStmt.executeUpdate()
            putSinceCheckpoint += packedInterface.size + packedBody.size
        }
    }

    private val getCheckedInterfaceStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT interface FROM checked_modules WHERE module_path = ? AND key = ?")
    }

    override fun getCheckedInterface(modulePath: String, key: String): ByteArray? {
        val packed = synchronized(this) {
            getCheckedInterfaceStmt.setString(1, modulePath)
            getCheckedInterfaceStmt.setString(2, key)
            getCheckedInterfaceStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
        return packed
    }

    private val getCheckedBodyStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT body FROM checked_modules WHERE module_path = ? AND key = ?")
    }

    override fun getCheckedBody(modulePath: String, key: String): ByteArray? {
        val packed = synchronized(this) {
            getCheckedBodyStmt.setString(1, modulePath)
            getCheckedBodyStmt.setString(2, key)
            getCheckedBodyStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
        return packed
    }

    private val putLoweredUnitStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO lowered_units (unit, key, ir) VALUES (?, ?, ?)")
    }

    override fun putLoweredUnit(unit: Hash, key: Hash, ir: ByteArray) {
        synchronized(this) {
            putLoweredUnitStmt.setString(1, unit.hex)
            putLoweredUnitStmt.setString(2, key.hex)
            putLoweredUnitStmt.setBytes(3, ir)
            putLoweredUnitStmt.executeUpdate()
            putSinceCheckpoint += ir.size
        }
    }

    // One query, not one a unit: by the primary key, 500 to a statement.
    override fun getLoweredUnits(wanted: Map<Hash, Hash>): Map<Hash, ByteArray> {
        if (wanted.isEmpty()) return emptyMap()
        val byHex = HashMap<String, Pair<Hash, String>>(wanted.size * 2)
        for ((u, k) in wanted) byHex[u.hex] = u to k.hex
        val out = HashMap<Hash, ByteArray>(wanted.size * 2)
        reading { conn ->
            for (chunk in byHex.keys.chunked(500)) {
                conn.prepareStatement("SELECT unit, key, ir FROM lowered_units WHERE unit IN (${chunk.joinToString(",") { "?" }})").use { st ->
                    chunk.forEachIndexed { i, u -> st.setString(i + 1, u) }
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            val (unit, key) = byHex[rs.getString(1)] ?: continue
                            if (rs.getString(2) == key) out[unit] = rs.getBytes(3)
                        }
                    }
                }
            }
        }
        return out
    }

    private val putClosureStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO module_closures (module_path, compiler, file_path, source_hash, tree_key, deps, impls) VALUES (?, ?, ?, ?, ?, ?, ?)")
    }

    private val dropClosureStmt: PreparedStatement by lazy {
        conn.prepareStatement("DELETE FROM module_closures WHERE module_path = ?")
    }

    override fun putModuleClosure(modulePath: String, row: ModuleClosureRow?) {
        synchronized(this) {
            if (row == null) {
                dropClosureStmt.setString(1, modulePath)
                dropClosureStmt.executeUpdate()
                return
            }
            putClosureStmt.setString(1, modulePath)
            putClosureStmt.setString(2, row.compiler)
            putClosureStmt.setString(3, named(row.filePath))
            putClosureStmt.setString(4, row.sourceHash)
            putClosureStmt.setString(5, row.treeKey)
            putClosureStmt.setString(6, row.dependencies.joinToString("\n"))
            putClosureStmt.setString(7, row.impls.joinToString("\n") { (k, n) -> if (n == null) k else "$k\t$n" })
            putClosureStmt.executeUpdate()
        }
    }

    private val allClosuresStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT module_path, compiler, file_path, source_hash, tree_key, deps, impls FROM module_closures")
    }

    override fun getModuleClosures(): Map<String, ModuleClosureRow> {
        val out = HashMap<String, ModuleClosureRow>()
        synchronized(this) {
            allClosuresStmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val deps = rs.getString(6).let { if (it.isEmpty()) emptyList() else it.split('\n') }
                    val impls = rs.getString(7).let { t ->
                        if (t.isEmpty()) emptyList() else t.split('\n').map { l -> l.indexOf('\t').let { i -> if (i < 0) l to null else l.substring(0, i) to l.substring(i + 1) } }
                    }
                    out[rs.getString(1)] = ModuleClosureRow(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), deps, impls)
                }
            }
        }
        return out
    }

    private val getLoweredUnitStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT ir FROM lowered_units WHERE unit = ? AND key = ?")
    }

    override fun getLoweredUnit(unit: Hash, key: Hash): ByteArray? = synchronized(this) {
        getLoweredUnitStmt.setString(1, unit.hex); getLoweredUnitStmt.setString(2, key.hex)
        getLoweredUnitStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
    }

    // ── a program's final IR, once (schema 28) ──────────────────────────────

    // By the first hex digit of the hash, a statement each, the store held only for one at a
    // time: read beside lowering, a scan of the whole closure held up every other reader.
    override fun readFinalClosure(entry: String, withBytes: Boolean, each: (com.mezze.language.store.FinalElement) -> Unit): Boolean {
        val sql = if (withBytes) "SELECT c.hash, c.digest, e.bytes FROM final_closure c LEFT JOIN ir_elements e ON e.digest = c.digest WHERE c.entry = ? AND c.hash >= ? AND c.hash < ? ORDER BY c.hash"
            // The element's length kept beside its digest: a scan of the closure's rows, no lookup of each element.
            else "SELECT hash, digest, size FROM final_closure WHERE entry = ? AND hash >= ? AND hash < ? ORDER BY hash"
        var any = false
        val digits = "0123456789abcdef"
        for (i in digits.indices) {
            val rows = ArrayList<com.mezze.language.store.FinalElement>()
            reading { conn ->
                conn.prepareStatement(sql).use { st ->
                    st.setString(1, entry); st.setString(2, digits[i].toString()); st.setString(3, if (i == 15) "g" else digits[i + 1].toString())
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            val bytes = if (withBytes) rs.getBytes(3) ?: return false else null
                            val size = bytes?.size ?: rs.getInt(3).also { if (rs.wasNull()) return false }
                            rows.add(com.mezze.language.store.FinalElement(com.mezze.language.typedast.HashIntern.of(rs.getString(1)), rs.getBytes(2), bytes, size))
                        }
                    }
                }
            }
            for (r in rows) each(r)
            if (rows.isNotEmpty()) any = true
        }
        return any
    }

    @Synchronized
    override fun updateFinalClosure(entry: String, put: List<com.mezze.language.store.FinalElement>, removed: Collection<Hash>) {
        if (put.isEmpty() && removed.isEmpty()) return
        // The digests rows named before: one no row names after is garbage.
        val replaced = ArrayList<ByteArray>()
        conn.prepareStatement("SELECT digest FROM final_closure WHERE entry = ? AND hash = ?").use { st ->
            for (h in put.map { it.hash } + removed) {
                st.setString(1, entry); st.setString(2, h.hex)
                st.executeQuery().use { rs -> if (rs.next()) replaced.add(rs.getBytes(1)) }
            }
        }
        conn.prepareStatement("INSERT OR IGNORE INTO ir_elements (digest, bytes) VALUES (?, ?)").use { st ->
            for (e in put) {
                val b = e.bytes ?: continue
                st.setBytes(1, e.digest); st.setBytes(2, b); st.addBatch()
                putSinceCheckpoint += b.size
            }
            st.executeBatch()
        }
        conn.prepareStatement("INSERT OR REPLACE INTO final_closure (entry, hash, digest, size) VALUES (?, ?, ?, ?)").use { st ->
            for (e in put) {
                val size = e.bytes?.size ?: e.size
                require(size >= 0) { "a packed closure's element is kept with its length" }
                st.setString(1, entry); st.setString(2, e.hash.hex); st.setBytes(3, e.digest); st.setInt(4, size); st.addBatch()
            }
            st.executeBatch()
        }
        conn.prepareStatement("DELETE FROM final_closure WHERE entry = ? AND hash = ?").use { st ->
            for (h in removed) { st.setString(1, entry); st.setString(2, h.hex); st.addBatch() }
            st.executeBatch()
        }
        deleteUnnamedElements(replaced)
    }

    override fun readFinalIndex(entry: String, each: (Hash, ByteArray) -> Unit): Boolean {
        val rows = ArrayList<Pair<Hash, ByteArray>>(10_000)
        reading { conn ->
            conn.prepareStatement("SELECT hash, row FROM final_index WHERE entry = ?").use { st ->
                st.setString(1, entry)
                st.executeQuery().use { rs -> while (rs.next()) rows.add(com.mezze.language.typedast.HashIntern.of(rs.getString(1)) to rs.getBytes(2)) }
            }
        }
        for ((h, r) in rows) each(h, r)
        return rows.isNotEmpty()
    }

    @Synchronized
    override fun updateFinalIndex(entry: String, put: List<Pair<Hash, ByteArray>>, removed: Collection<Hash>, replace: Boolean) {
        if (replace) conn.prepareStatement("DELETE FROM final_index WHERE entry = ?").use { st -> st.setString(1, entry); st.executeUpdate() }
        else if (removed.isNotEmpty()) conn.prepareStatement("DELETE FROM final_index WHERE entry = ? AND hash = ?").use { st ->
            for (h in removed) { st.setString(1, entry); st.setString(2, h.hex); st.addBatch() }
            st.executeBatch()
        }
        if (put.isEmpty()) return
        conn.prepareStatement("INSERT OR REPLACE INTO final_index (entry, hash, row) VALUES (?, ?, ?)").use { st ->
            for ((h, r) in put) { st.setString(1, entry); st.setString(2, h.hex); st.setBytes(3, r); st.addBatch(); putSinceCheckpoint += r.size }
            st.executeBatch()
        }
    }

    @Synchronized
    override fun putFunctionStubs(hashes: Collection<Hash>) {
        if (hashes.isEmpty()) return
        conn.prepareStatement("INSERT OR IGNORE INTO blobs (hash, kind, visibility, typed, ir) VALUES (?, 'FUNCTION', 'PRIVATE', NULL, NULL)").use { st ->
            for (h in hashes) { st.setString(1, h.hex); st.addBatch() }
            st.executeBatch()
        }
    }

    @Synchronized
    override fun putLoweredUnitElements(unit: Hash, key: Hash, digests: List<ByteArray>, elements: List<ByteArray>) {
        val before = conn.prepareStatement("SELECT digest FROM unit_elements WHERE unit = ?").use { st ->
            st.setString(1, unit.hex); st.executeQuery().use { rs -> ArrayList<ByteArray>().also { while (rs.next()) it.add(rs.getBytes(1)) } }
        }
        conn.prepareStatement("DELETE FROM unit_elements WHERE unit = ?").use { st -> st.setString(1, unit.hex); st.executeUpdate() }
        conn.prepareStatement("INSERT OR IGNORE INTO unit_elements (unit, digest) VALUES (?, ?)").use { st ->
            for (d in digests) { st.setString(1, unit.hex); st.setBytes(2, d); st.addBatch() }
            st.executeBatch()
        }
        conn.prepareStatement("INSERT OR IGNORE INTO ir_elements (digest, bytes) VALUES (?, ?)").use { st ->
            for (i in digests.indices) { st.setBytes(1, digests[i]); st.setBytes(2, elements[i]); st.addBatch(); putSinceCheckpoint += elements[i].size }
            st.executeBatch()
        }
        val now = digests.mapTo(HashSet()) { java.nio.ByteBuffer.wrap(it) }
        deleteUnnamedElements(before.filter { java.nio.ByteBuffer.wrap(it) !in now })
    }

    /**
     * Every unit's elements with one statement of each kind, prepared once: a first build keeps
     * thousands of units, and preparing four statements for each was most of writing them.
     * A unit that named no elements before (every unit of a first build) is asked nothing more.
     */
    @Synchronized
    override fun putLoweredUnitElementsAll(units: List<com.mezze.language.store.UnitElements>) {
        if (units.isEmpty()) return
        val gone = ArrayList<ByteArray>()
        conn.prepareStatement("SELECT digest FROM unit_elements WHERE unit = ?").use { select ->
        conn.prepareStatement("DELETE FROM unit_elements WHERE unit = ?").use { delete ->
        conn.prepareStatement("INSERT OR IGNORE INTO unit_elements (unit, digest) VALUES (?, ?)").use { named ->
        conn.prepareStatement("INSERT OR IGNORE INTO ir_elements (digest, bytes) VALUES (?, ?)").use { element ->
            for (u in units) {
                val hex = u.unit.hex
                select.setString(1, hex)
                val before = select.executeQuery().use { rs -> ArrayList<ByteArray>().also { while (rs.next()) it.add(rs.getBytes(1)) } }
                if (before.isNotEmpty()) {
                    delete.setString(1, hex); delete.executeUpdate()
                    val now = u.digests.mapTo(HashSet()) { java.nio.ByteBuffer.wrap(it) }
                    for (d in before) if (java.nio.ByteBuffer.wrap(d) !in now) gone.add(d)
                }
                for (d in u.digests) { named.setString(1, hex); named.setBytes(2, d); named.addBatch() }
                for (i in u.digests.indices) { element.setBytes(1, u.digests[i]); element.setBytes(2, u.elements[i]); element.addBatch(); putSinceCheckpoint += u.elements[i].size }
            }
            named.executeBatch()
            element.executeBatch()
        } } } }
        // Once every unit names what it names now: an element one unit dropped and another took is kept.
        deleteUnnamedElements(gone)
    }

    /** Each of [digests] that neither a unit nor a packed closure names any more, deleted. */
    private fun deleteUnnamedElements(digests: Collection<ByteArray>) {
        if (digests.isEmpty()) return
        conn.prepareStatement("DELETE FROM ir_elements WHERE digest = ? AND NOT EXISTS (SELECT 1 FROM final_closure WHERE digest = ?) AND NOT EXISTS (SELECT 1 FROM unit_elements WHERE digest = ?)").use { st ->
            for (d in digests) { st.setBytes(1, d); st.setBytes(2, d); st.setBytes(3, d); st.addBatch() }
            st.executeBatch()
        }
    }

    override fun readIrElements(digests: List<ByteArray>, each: (ByteArray) -> Unit): Boolean {
        // Each element's bytes as the driver gives them, handed on in order: never joined here.
        val found = HashMap<java.nio.ByteBuffer, ByteArray>(digests.size * 2)
        PhaseTiming.acc("ir-query") { reading { conn ->
            for (chunk in digests.distinctBy { java.nio.ByteBuffer.wrap(it) }.chunked(500)) {
                conn.prepareStatement("SELECT digest, bytes FROM ir_elements WHERE digest IN (${chunk.joinToString(",") { "?" }})").use { st ->
                    chunk.forEachIndexed { i, d -> st.setBytes(i + 1, d) }
                    st.executeQuery().use { rs -> while (rs.next()) found[java.nio.ByteBuffer.wrap(rs.getBytes(1))] = rs.getBytes(2) }
                }
            }
        } }
        for (d in digests) if (java.nio.ByteBuffer.wrap(d) !in found) return false
        for (d in digests) each(found.getValue(java.nio.ByteBuffer.wrap(d)))
        return true
    }

    override fun getLoweredUnitElements(unit: Hash, key: Hash, digests: List<ByteArray>): ByteArray? {
        val found = HashMap<java.nio.ByteBuffer, ByteArray>(digests.size * 2)
        for (chunk in digests.distinctBy { java.nio.ByteBuffer.wrap(it) }.chunked(500)) {
            conn.prepareStatement("SELECT digest, bytes FROM ir_elements WHERE digest IN (${chunk.joinToString(",") { "?" }})").use { st ->
                chunk.forEachIndexed { i, d -> st.setBytes(i + 1, d) }
                st.executeQuery().use { rs -> while (rs.next()) found[java.nio.ByteBuffer.wrap(rs.getBytes(1))] = rs.getBytes(2) }
            }
        }
        val parts = digests.map { found[java.nio.ByteBuffer.wrap(it)] ?: return null }
        val out = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) { System.arraycopy(p, 0, out, at, p.size); at += p.size }
        return out
    }

    private val clearWarningsStmt: PreparedStatement by lazy {
        conn.prepareStatement("DELETE FROM module_warnings WHERE module_path = ?")
    }

    private val putWarningsStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO module_warnings (module_path, key, count, data) VALUES (?, ?, ?, ?)")
    }

    override fun putCheckedWarnings(modulePath: String, key: String, rows: List<WarningRow>) {
        // Encoded outside the lock: one row a module, whatever it holds.
        val data = if (rows.isEmpty()) null else WarningRows.encode(rows)
        synchronized(this) {
            if (data == null) {
                clearWarningsStmt.setString(1, modulePath)
                clearWarningsStmt.executeUpdate()
            } else {
                putWarningsStmt.setString(1, modulePath)
                putWarningsStmt.setString(2, key)
                putWarningsStmt.setInt(3, rows.size)
                putWarningsStmt.setBytes(4, data)
                putWarningsStmt.executeUpdate()
            }
        }
    }

    private val allWarningsStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT module_path, key, count, data FROM module_warnings")
    }

    private val warningsOfStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT module_path, key, count, data FROM module_warnings WHERE module_path = ?")
    }

    override fun getCheckedWarningBlobs(modulePaths: Collection<String>): Map<String, WarningsBlob> {
        if (modulePaths.isEmpty()) return emptyMap()
        val wanted = modulePaths as? Set<String> ?: modulePaths.toHashSet()
        val found = HashMap<String, WarningsBlob>(wanted.size * 2)
        fun read(rs: java.sql.ResultSet) {
            while (rs.next()) {
                val path = rs.getString(1)
                if (path !in wanted) continue
                found[path] = WarningsBlob(rs.getString(2), rs.getInt(3), rs.getBytes(4))
            }
        }
        synchronized(this) {
            // A few modules are looked up each; many, in one pass over the table.
            if (wanted.size <= 8) for (p in wanted) {
                warningsOfStmt.setString(1, p)
                warningsOfStmt.executeQuery().use(::read)
            } else allWarningsStmt.executeQuery().use(::read)
        }
        return found
    }

    private val putStampedStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO stamped_modules (module_path, key, record, tree, impls) VALUES (?, ?, ?, ?, ?)")
    }

    private val pruneStampedStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "DELETE FROM stamped_modules WHERE module_path = ? AND rowid NOT IN " +
                "(SELECT rowid FROM stamped_modules WHERE module_path = ? ORDER BY rowid DESC LIMIT ?)"
        )
    }

    // Kept as written, as putCheckedModule keeps its bytes.
    override fun putStampedModule(modulePath: String, key: String, record: ByteArray, tree: ByteArray, impls: ByteArray) {
        val packedRecord = record
        val packedTree = tree
        val packedImpls = impls
        synchronized(this) {
            putStampedStmt.setString(1, modulePath)
            putStampedStmt.setString(2, key)
            putStampedStmt.setBytes(3, packedRecord)
            putStampedStmt.setBytes(4, packedTree)
            putStampedStmt.setBytes(5, packedImpls)
            putStampedStmt.executeUpdate()
            pruneStampedStmt.setString(1, modulePath)
            pruneStampedStmt.setString(2, modulePath)
            pruneStampedStmt.setInt(3, com.mezze.language.store.CHECKED_STATES)
            pruneStampedStmt.executeUpdate()
            putSinceCheckpoint += packedRecord.size + packedTree.size + packedImpls.size
        }
    }

    private val getStampRecordStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT record FROM stamped_modules WHERE module_path = ? ORDER BY rowid DESC LIMIT 1")
    }

    override fun getStampRecord(modulePath: String): ByteArray? {
        val packed = synchronized(this) {
            getStampRecordStmt.setString(1, modulePath)
            getStampRecordStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
        return packed
    }

    private val getStampRecordsStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT module_path, record FROM stamped_modules ORDER BY rowid")
    }

    override fun getStampRecords(): Map<String, ByteArray> {
        val packed = synchronized(this) {
            val rows = ArrayList<Pair<String, ByteArray>>()
            getStampRecordsStmt.executeQuery().use { rs -> while (rs.next()) rows += rs.getString(1) to rs.getBytes(2) }
            rows
        }
        val out = LinkedHashMap<String, ByteArray>(packed.size * 2)
        for ((path, bytes) in packed) out[path] = bytes
        return out
    }

    private val getStampedTreeStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT tree FROM stamped_modules WHERE module_path = ? AND key = ?")
    }

    private val getStampedImplsStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT impls FROM stamped_modules WHERE module_path = ? AND key = ?")
    }

    override fun getStampedImpls(modulePath: String, key: String): ByteArray? {
        val packed = synchronized(this) {
            getStampedImplsStmt.setString(1, modulePath)
            getStampedImplsStmt.setString(2, key)
            getStampedImplsStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
        return packed
    }

    override fun getStampedTree(modulePath: String, key: String): ByteArray? {
        val packed = synchronized(this) {
            getStampedTreeStmt.setString(1, modulePath)
            getStampedTreeStmt.setString(2, key)
            getStampedTreeStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
        }
        return packed
    }

    @Synchronized
    override fun putOccurrences(modulePath: String, rows: List<OccurrenceRow>) {
        conn.prepareStatement("DELETE FROM syntax_occurrences WHERE module_path = ?").use { st ->
            st.setString(1, modulePath)
            st.executeUpdate()
        }
        conn.prepareStatement("""
            INSERT INTO syntax_occurrences
                (module_path, owner_hash, kind, symbol, file_path, start_line, start_col, end_line, end_col)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()).use { st ->
            for (r in rows) {
                st.setString(1, modulePath)
                st.setString(2, r.ownerHash.hex)
                st.setString(3, r.kind)
                st.setString(4, r.symbol)
                st.setString(5, r.filePath?.let(::named))
                st.setInt(6, r.startLine)
                st.setInt(7, r.startCol)
                st.setInt(8, r.endLine)
                st.setInt(9, r.endCol)
                st.addBatch()
            }
            st.executeBatch()
        }
    }

    // Every tier, like every other lookup: the stdlib's and the dependencies'
    // code is searchable as written too.
    private val findOccurrencesStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll(
            "SELECT owner_hash, kind, symbol, file_path, start_line, start_col, end_line, end_col " +
                "FROM <DB>.syntax_occurrences WHERE kind = ? AND (? IS NULL OR symbol = ?)"
        ))
    }

    @Synchronized
    override fun findOccurrences(kind: String, symbol: String?): List<OccurrenceRow> {
        for (db in 0..2) {
            findOccurrencesStmt.setString(db * 3 + 1, kind)
            findOccurrencesStmt.setString(db * 3 + 2, symbol)
            findOccurrencesStmt.setString(db * 3 + 3, symbol)
        }
        return findOccurrencesStmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(OccurrenceRow(
                    ownerHash = Hash(rs.getString(1)),
                    kind = rs.getString(2),
                    symbol = rs.getString(3),
                    filePath = rs.getString(4),
                    startLine = rs.getInt(5),
                    startCol = rs.getInt(6),
                    endLine = rs.getInt(7),
                    endCol = rs.getInt(8),
                ))
            }
        }
    }

    // ====================================================================
    // METADATA
    // ====================================================================

    private val getMetadataStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT value FROM metadata WHERE key = ?")
    }

    @Synchronized
    override fun getMetadata(key: String): String? {
        getMetadataStmt.setString(1, key)
        return getMetadataStmt.executeQuery().use { rs ->
            if (rs.next()) rs.metadataValue(1) else null
        }
    }

    // A large value (the stdlib's impl table and prelude context run to
    // megabytes of base64) is kept deflated, as a BLOB; a small one stays TEXT,
    // readable as it always was. The stored TYPE says which, so a read never
    // guesses.
    private fun ResultSet.metadataValue(column: Int): String? = when (val v = getObject(column)) {
        null -> null
        is ByteArray -> String(StoredBytes.unpack(v)!!, Charsets.UTF_8)
        else -> v.toString()
    }

    private val setMetadataStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO metadata (key, value) VALUES (?, ?)")
    }

    @Synchronized
    override fun setMetadata(key: String, value: String) {
        setMetadataStmt.apply {
            setString(1, key)
            if (value.length >= LARGE_METADATA) setBytes(2, StoredBytes.pack(value.toByteArray(Charsets.UTF_8)))
            else setString(2, value)
            executeUpdate()
        }
    }

    private val getMetadataByPrefixStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT key, value FROM metadata WHERE key LIKE ? ESCAPE '\\'")
    }

    @Synchronized
    override fun getMetadataByPrefix(prefix: String): Map<String, String> {
        getMetadataByPrefixStmt.setString(1, "${escapeLikePattern(prefix)}%")
        return getMetadataByPrefixStmt.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) put(rs.getString(1), rs.metadataValue(2)!!)
            }
        }
    }

    // ====================================================================
    // APPS
    // ====================================================================

    // An upsert, not a REPLACE: a REPLACE deletes the row, and with it (ON DELETE
    // CASCADE) the app's function list and performer records.
    private val putAppStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT INTO apps (name, entry_hash, entry_name, entry_module, source_file)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(name) DO UPDATE SET entry_hash = excluded.entry_hash, entry_name = excluded.entry_name,
                entry_module = excluded.entry_module, source_file = excluded.source_file
        """.trimIndent())
    }

    @Synchronized
    override fun putApp(name: String, entryHash: Hash, entryName: String?, entryModule: String, sourceFile: String?) {
        putAppStmt.apply {
            setString(1, name)
            setString(2, entryHash.hex)
            if (entryName != null) setString(3, entryName) else setNull(3, java.sql.Types.VARCHAR)
            setString(4, entryModule)
            if (sourceFile != null) setString(5, named(sourceFile)) else setNull(5, java.sql.Types.VARCHAR)
            executeUpdate()
        }
    }

    private val getAppStmt: PreparedStatement by lazy {
        conn.prepareStatement("SELECT name, entry_hash, entry_name, entry_module, source_file FROM apps WHERE name = ?")
    }

    @Synchronized
    override fun getApp(name: String): AppRow? {
        getAppStmt.setString(1, name)
        return getAppStmt.executeQuery().use { rs ->
            if (rs.next()) AppRow(
                name = rs.getString(1),
                entryHash = Hash(rs.getString(2)),
                entryName = rs.getString(3),
                entryModule = rs.getString(4),
                sourceFile = rs.getString(5)
            ) else null
        }
    }

    @Synchronized
    override fun setAppFunctionHashes(name: String, hashes: List<Hash>) {
        // Defense-in-depth dedupe. The interface contract says hashes is
        // semantically a set; the upstream pipeline (TypedASTCompiler)
        // already dedupes its output. We dedupe here too so a future
        // caller can never trigger the schema's UNIQUE constraint —
        // SQLite errors must never reach a mezze user (#225).
        //
        // First-occurrence wins for ordinal stability; downstream
        // consumers that read with ORDER BY ord see hashes in the same
        // sequence the caller provided minus repeats.
        val seen = HashSet<Hash>(hashes.size)
        val deduped = ArrayList<Hash>(hashes.size)
        for (h in hashes) if (seen.add(h)) deduped.add(h)

        try {
            // A delta: an edit changes a few of thousands of rows, and rewriting them all
            // was most of the write a rebuild makes after its jar. The rows that differ
            // by position are deleted first, then written, so a hash moving between
            // positions never meets itself under the UNIQUE constraint.
            val old = conn.prepareStatement("SELECT hash FROM app_functions WHERE app_name = ? ORDER BY ord").use { stmt ->
                stmt.setString(1, name)
                stmt.executeQuery().use { rs -> ArrayList<String>().also { while (rs.next()) it.add(rs.getString(1)) } }
            }
            val differ = (0 until maxOf(old.size, deduped.size)).filter { i -> i >= old.size || i >= deduped.size || old[i] != deduped[i].hex }
            if (old.isNotEmpty() && differ.size * 2 < deduped.size) {
                conn.prepareStatement("DELETE FROM app_functions WHERE app_name = ? AND ord = ?").use { stmt ->
                    for (i in differ) if (i < old.size) { stmt.setString(1, name); stmt.setInt(2, i); stmt.addBatch() }
                    stmt.executeBatch()
                }
                conn.prepareStatement("INSERT INTO app_functions (app_name, hash, ord) VALUES (?, ?, ?)").use { stmt ->
                    for (i in differ) if (i < deduped.size) { stmt.setString(1, name); stmt.setString(2, deduped[i].hex); stmt.setInt(3, i); stmt.addBatch() }
                    stmt.executeBatch()
                }
                return
            }
            conn.prepareStatement("DELETE FROM app_functions WHERE app_name = ?").use { stmt ->
                stmt.setString(1, name)
                stmt.executeUpdate()
            }
            if (deduped.isEmpty()) return
            conn.prepareStatement("INSERT INTO app_functions (app_name, hash, ord) VALUES (?, ?, ?)").use { stmt ->
                deduped.forEachIndexed { i, h ->
                    stmt.setString(1, name)
                    stmt.setString(2, h.hex)
                    stmt.setInt(3, i)
                    stmt.addBatch()
                }
                stmt.executeBatch()
            }
        } catch (e: java.sql.SQLException) {
            // Should be unreachable after the dedupe above. If we ever
            // see this, it's a mezze internal bug — surface as such, not
            // as a raw SQLite jargon string to the user.
            throw IllegalStateException(
                "internal: mezze store failed to register app function hashes for '$name' " +
                "(count=${deduped.size}, distinct=${seen.size}): ${e.message}", e
            )
        }
    }

    /**
     * The difference only: an edit changes a few of thousands of rows. A row added
     * takes the next free position (positions say nothing but that two rows differ;
     * every reader sorts by hash).
     */
    @Synchronized
    override fun updateAppFunctionHashes(name: String, was: Set<Hash>, now: Collection<Hash>) {
        val nowSet = now.toHashSet()
        val gone = was.filter { it !in nowSet }
        val added = nowSet.filter { it !in was }
        if (gone.isEmpty() && added.isEmpty()) return
        conn.prepareStatement("DELETE FROM app_functions WHERE app_name = ? AND hash = ?").use { st ->
            for (h in gone) { st.setString(1, name); st.setString(2, h.hex); st.addBatch() }
            st.executeBatch()
        }
        if (added.isEmpty()) return
        var next = conn.prepareStatement("SELECT COALESCE(MAX(ord), -1) + 1 FROM app_functions WHERE app_name = ?").use { st ->
            st.setString(1, name); st.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
        conn.prepareStatement("INSERT OR IGNORE INTO app_functions (app_name, hash, ord) VALUES (?, ?, ?)").use { st ->
            for (h in added.sortedBy { it.hex }) { st.setString(1, name); st.setString(2, h.hex); st.setInt(3, next++); st.addBatch() }
            st.executeBatch()
        }
    }

    @Synchronized
    override fun getAppFunctionHashes(name: String): List<Hash> {
        conn.prepareStatement("SELECT hash FROM app_functions WHERE app_name = ? ORDER BY ord").use { stmt ->
            stmt.setString(1, name)
            stmt.executeQuery().use { rs ->
                val out = mutableListOf<Hash>()
                while (rs.next()) out.add(Hash(rs.getString(1)))
                return out
            }
        }
    }

    @Synchronized
    override fun setAppPerformerRecords(name: String, records: List<Array<String>>) {
        conn.prepareStatement("DELETE FROM app_performers WHERE app_name = ?").use { stmt ->
            stmt.setString(1, name)
            stmt.executeUpdate()
        }
        if (records.isEmpty()) return
        conn.prepareStatement("INSERT INTO app_performers (app_name, record_idx, position, hash) VALUES (?, ?, ?, ?)").use { stmt ->
            records.forEachIndexed { recordIdx, record ->
                record.forEachIndexed { pos, hash ->
                    stmt.setString(1, name)
                    stmt.setInt(2, recordIdx)
                    stmt.setInt(3, pos)
                    stmt.setString(4, hash)
                    stmt.addBatch()
                }
            }
            stmt.executeBatch()
        }
    }

    @Synchronized
    override fun getAppPerformerRecords(name: String): List<Array<String>> {
        conn.prepareStatement(
            "SELECT record_idx, position, hash FROM app_performers WHERE app_name = ? ORDER BY record_idx, position"
        ).use { stmt ->
            stmt.setString(1, name)
            stmt.executeQuery().use { rs ->
                val byRecord = mutableMapOf<Int, MutableList<String>>()
                while (rs.next()) {
                    val recordIdx = rs.getInt(1)
                    val hash = rs.getString(3)
                    byRecord.getOrPut(recordIdx) { mutableListOf() }.add(hash)
                }
                return byRecord.toSortedMap().values.map { it.toTypedArray() }
            }
        }
    }

    // ====================================================================
    // IMPORTS
    // ====================================================================

    private val putImportStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO imports
                (module_path, local_name, target_module, target_name, target_hash,
                 start_line, start_col, end_line, end_col)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun putImport(
        modulePath: String,
        localName: String,
        targetModule: String,
        targetName: String,
        targetHash: Hash?,
        startLine: Int,
        startCol: Int,
        endLine: Int,
        endCol: Int
    ) {
        putImportStmt.apply {
            setString(1, modulePath)
            setString(2, localName)
            setString(3, targetModule)
            setString(4, targetName)
            // target_hash is nullable; pass NULL (not "") when unresolved so
            // direct SQL queries see a real NULL.
            if (targetHash != null) setString(5, targetHash.hex)
            else setNull(5, java.sql.Types.VARCHAR)
            setInt(6, startLine)
            setInt(7, startCol)
            setInt(8, endLine)
            setInt(9, endCol)
            executeUpdate()
        }
    }

    @Synchronized
    override fun clearImportsForModule(modulePath: String) {
        conn.prepareStatement("DELETE FROM imports WHERE module_path = ?").use { stmt ->
            stmt.setString(1, modulePath)
            stmt.executeUpdate()
        }
    }

    private fun ResultSet.toImportRow(): ImportRow {
        val rawHash = getString("target_hash")
        return ImportRow(
            modulePath = getString("module_path"),
            localName = getString("local_name"),
            targetModule = getString("target_module"),
            targetName = getString("target_name"),
            targetHash = if (rawHash.isNullOrEmpty()) null else Hash(rawHash),
            startLine = getInt("start_line"),
            startCol = getInt("start_col"),
            endLine = getInt("end_line"),
            endCol = getInt("end_col")
        )
    }

    private val getImportsForModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT module_path, local_name, target_module, target_name, target_hash,
                   start_line, start_col, end_line, end_col
            FROM <DB>.imports
            WHERE module_path = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun getImportsForModule(modulePath: String): List<ImportRow> {
        for (i in 0..2) getImportsForModuleStmt.setString(i + 1, modulePath)
        return getImportsForModuleStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toImportRow()) }
        }
    }

    private val getImportersOfStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT module_path, local_name, target_module, target_name, target_hash,
                   start_line, start_col, end_line, end_col
            FROM <DB>.imports
            WHERE target_module = ? AND target_name = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun getImportersOf(targetModule: String, targetName: String): List<ImportRow> {
        for (i in 0..2) {
            getImportersOfStmt.setString(i * 2 + 1, targetModule)
            getImportersOfStmt.setString(i * 2 + 2, targetName)
        }
        return getImportersOfStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toImportRow()) }
        }
    }

    // ====================================================================
    // DECLS
    // ====================================================================

    /**
     * The columns of a [DeclRow], in [ResultSet.toDeclRow] order.
     *
     * Named once because eight queries select exactly this list, and a
     * per-query copy is how three of them came to still name columns that had
     * been dropped.
     */
    private val DECL_COLUMNS = "module_path, decl_name, decl_kind, source_hash, hash, " +
        "start_line, start_col, end_line, end_col, doc, metadata, start_off, end_off, type, type_large, exported"

    /** What [putDecl] writes: [DECL_COLUMNS]' first eleven, and the raw identity. */
    private val PUT_DECL_COLUMNS = "module_path, decl_name, decl_kind, source_hash, hash, " +
        "start_line, start_col, end_line, end_col, doc, metadata, id"

    /** The same list qualified for the queries that join `decls d` to a signature table. */
    private val DECL_QUALIFIED_COLUMNS =
        DECL_COLUMNS.split(", ").joinToString(", ") { "d.$it" }

    private val putDeclStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO decls
                ($PUT_DECL_COLUMNS)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun putDecl(
        modulePath: String,
        declName: String,
        declKind: DeclKind,
        sourceHash: String,
        hash: Hash,
        startLine: Int,
        startCol: Int,
        endLine: Int,
        endCol: Int,
        doc: String?,
        metadata: String?
    ) {
        putDeclStmt.apply {
            setString(1, modulePath)
            setString(2, declName)
            setString(3, declKind.dbValue)
            setString(4, sourceHash)
            setString(5, hash.hex)
            setInt(6, startLine)
            setInt(7, startCol)
            setInt(8, endLine)
            setInt(9, endCol)
            setString(10, doc)
            setString(11, metadata)
            setBytes(12, rawIdentity(hash))
            executeUpdate()
        }
        // The text index is not written here: it is made from `decls` when first
        // searched ([ensureTextIndex]), so it cannot drift from them, and a build that
        // nobody searches never pays for it — FTS5 rows were most of a cold build's
        // decl writes. Here it is only marked stale.
        markTextStale()
    }

    /** Whether this transaction (or, outside one, this connection) has marked the text index stale. */
    private var textMarked = false

    private fun markTextStale() {
        if (textMarked && !conn.autoCommit) return
        markTextStaleStmt.executeUpdate()
        textMarked = true
    }

    private val markTextStaleStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO metadata (key, value) VALUES ('$TEXT_STALE', '1')")
    }

    /** Set when a store's text index must be made before it is closed: a file another store attaches. */
    private var textIndexAtClose = false

    /**
     * Make the text index of each database whose `decls` changed since it was last
     * made: all of its rows again, from `decls`. A read-only database is searched as is.
     */
    private fun ensureTextIndex(aliases: List<String> = listOf("main", DB_STDLIB, DB_DEPS)) {
        for (alias in aliases) {
            val stale = runCatching {
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT 1 FROM $alias.metadata WHERE key = '$TEXT_STALE'").use { it.next() }
                }
            }.getOrDefault(false)
            if (!stale || readOnly) continue
            val outer = conn.autoCommit
            if (outer) beginWrite()
            try {
                conn.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM $alias.decl_text")
                    st.executeUpdate(
                        "INSERT INTO $alias.decl_text (module_path, decl_kind, decl_name, doc) " +
                            "SELECT module_path, decl_kind, decl_name, COALESCE(doc, '') FROM $alias.decls"
                    )
                    st.executeUpdate("DELETE FROM $alias.metadata WHERE key = '$TEXT_STALE'")
                }
                if (outer) conn.commit()
            } catch (e: Exception) {
                if (outer) conn.rollback()
                throw e
            } finally {
                if (outer) conn.autoCommit = true
            }
            if (alias == "main") textMarked = false
        }
    }

    // Joined back to `decls` on the three identifying columns rather than on a
    // hash: content-addressing means two modules sharing identical content share a
    // hash, and a text hit is about one declaration in one place.
    //
    // `ORDER BY rank` is FTS5's bm25 relevance. A name hit should outrank a
    // doc-comment hit, which is what weighting the columns does — a name is what
    // you are looking for, a doc comment is where it happened to be mentioned.
    private val findDeclsByTextStmt: PreparedStatement by lazy {
        // Relevance is SELECTED per branch and sorted once, after the union:
        // `ORDER BY` inside a UNION ALL branch is a SQLite syntax error. The score
        // comes from the bare `rank` column rather than a `bm25(...)` call, because
        // bm25 rejects a qualified or aliased table and every query here is
        // qualified across three attached databases. The weights are persisted on
        // the table (see the schema) so `rank` already means "name beats doc".
        // Negative is better, so a plain ascending sort is right.
        // No alias on the FTS table, and MATCH names it bare. Both are forced, and
        // both were probed against SQLite rather than guessed: `t MATCH ?` and
        // `t.decl_text MATCH ?` are errors, and a qualified `<DB>.decl_text MATCH`
        // is too — the table must be referenced by its bare name in MATCH and in
        // column positions, even though FROM qualifies it.
        //
        // The union is WRAPPED in an outer select because ORDER BY across a compound
        // SELECT cannot resolve these column names.
        conn.prepareStatement(
            "SELECT * FROM (" + unionAll("""
                SELECT $DECL_QUALIFIED_COLUMNS, decl_text.rank AS relevance
                FROM <DB>.decl_text
                JOIN <DB>.decls d
                  ON d.module_path = decl_text.module_path
                 AND d.decl_kind   = decl_text.decl_kind
                 AND d.decl_name   = decl_text.decl_name
                WHERE decl_text MATCH ?
            """.trimIndent()) + ") ORDER BY relevance, module_path, decl_name"
        )
    }

    // A trigram index cannot answer a query shorter than a trigram, so a one- or
    // two-character term goes through LIKE instead. This is not a fallback for
    // failure: it is the only index that can serve that input, and the alternative
    // is a search that silently finds NOTHING for `x` — which reads as "no such
    // declaration" rather than "ask differently". Unindexed and therefore a scan,
    // which is acceptable for a term this short precisely because nobody types one
    // expecting a small result set.
    private val findDeclsByShortTextStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            "SELECT * FROM (" + unionAll("""
                SELECT $DECL_QUALIFIED_COLUMNS
                FROM <DB>.decls d
                WHERE d.decl_name LIKE ? ESCAPE '\'
                   OR d.doc LIKE ? ESCAPE '\'
            """.trimIndent()) + ") ORDER BY module_path, decl_name"
        )
    }

    @Synchronized
    override fun findDeclsByText(text: String): List<DeclRow> {
        if (text.isEmpty()) return emptyList()
        ensureTextIndex()

        if (text.length < 3) {
            val pattern = "%${escapeLikePattern(text)}%"
            for (db in 0..2) {
                findDeclsByShortTextStmt.setString(db * 2 + 1, pattern)
                findDeclsByShortTextStmt.setString(db * 2 + 2, pattern)
            }
            return findDeclsByShortTextStmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toDeclRow()) }
            }
        }

        // FTS5 treats bare punctuation and bare words like OR/NOT as QUERY SYNTAX. A
        // user searching `sort_by` or `a OR b` means those characters, so the term is
        // quoted — otherwise the search is a syntax error rather than a search.
        val quoted = "\"" + text.replace("\"", "\"\"") + "\""
        for (db in 0..2) findDeclsByTextStmt.setString(db + 1, quoted)
        return findDeclsByTextStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }


    @Synchronized
    override fun clearDeclsForModule(modulePath: String) {
        conn.prepareStatement("DELETE FROM decls WHERE module_path = ?").use { stmt ->
            stmt.setString(1, modulePath)
            stmt.executeUpdate()
        }
        markTextStale()
    }

    @Synchronized
    override fun clearNamesForModule(modulePath: String) {
        conn.prepareStatement("DELETE FROM names WHERE module = ?").use { stmt ->
            stmt.setString(1, modulePath)
            stmt.executeUpdate()
        }
        l1Names.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    // Not its own transaction: a nested one commits the caller's early. The
    // populate that computes [hashes] already runs in one.
    @Synchronized
    override fun replaceBlobOwnership(owner: String, hashes: Set<Hash>, before: Set<Hash>?) = com.mezze.language.typechecker.PhaseTiming.phase(null, "own-rows") {
        // What the owner claimed: as the caller knows it (the list it keeps beside it), or read.
        val before = before?.mapTo(HashSet()) { it.hex } ?: conn.prepareStatement("SELECT hash FROM blob_owners WHERE owner = ?").use { st ->
            st.setString(1, owner)
            st.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
        val now = hashes.mapTo(HashSet()) { it.hex }
        conn.prepareStatement("DELETE FROM blob_owners WHERE owner = ? AND hash = ?").use { st ->
            for (h in before - now) { st.setString(1, owner); st.setString(2, h); st.addBatch() }
            st.executeBatch()
        }
        conn.prepareStatement("INSERT OR IGNORE INTO blob_owners (owner, hash) VALUES (?, ?)").use { st ->
            for (h in now - before) { st.setString(1, owner); st.setString(2, h); st.addBatch() }
            st.executeBatch()
        }
        val garbage = conn.prepareStatement("SELECT 1 FROM blob_owners WHERE hash = ? LIMIT 1").use { st ->
            (before - now).filter { h ->
                st.setString(1, h)
                st.executeQuery().use { rs -> !rs.next() }
            }
        }
        if (garbage.isEmpty()) return@phase
        // `blobs` cascades to edges, ability_impls (and their targets),
        // effect_performers and mono_specializations. The rest is keyed on the
        // hash without a foreign key, and goes here.
        // One statement a table for all of them: most of these columns have no index,
        // and a statement a hash scanned the table once per hash (an edit's 25 ms).
        val keyed = listOf(
            "usages" to "from_hash",
            "syntax_occurrences" to "owner_hash",
            "type_nodes" to "owner_hash",
            "type_node_effects" to "owner_hash",
            "type_node_constraints" to "owner_hash",
            "def_nodes" to "owner_hash",
            "def_node_effects" to "owner_hash",
            "def_node_constraints" to "owner_hash",
            "blobs" to "hash",
        )
        // A lowered blob's edges go with it; a checked declaration's DEPENDS edges with its decl row.
        com.mezze.language.typechecker.PhaseTiming.phase(null, "own-garbage") { for (chunk in garbage.chunked(500)) {
            conn.prepareStatement("DELETE FROM edges WHERE kind <> 'DEPENDS' AND from_hash IN (${chunk.joinToString(",") { "?" }})").use { st ->
                chunk.forEachIndexed { i, h -> st.setString(i + 1, h) }
                st.executeUpdate()
            }
        } }
        com.mezze.language.typechecker.PhaseTiming.phase(null, "own-garbage") { for (chunk in garbage.chunked(500)) {
            val marks = chunk.joinToString(",") { "?" }
            for ((table, column) in keyed) conn.prepareStatement("DELETE FROM $table WHERE $column IN ($marks)").use { st ->
                chunk.forEachIndexed { i, h -> st.setString(i + 1, h) }
                st.executeUpdate()
            }
        } }
        for (h in garbage) { l1Blobs.remove(h); l1IR.remove(h) }
    }

    private fun ResultSet.toDeclRow(): DeclRow = DeclRow(
        modulePath = getString("module_path"),
        declName = getString("decl_name"),
        declKind = DeclKind.fromDb(getString("decl_kind")),
        sourceHash = getString("source_hash"),
        hash = Hash(getString("hash")),
        startLine = getInt("start_line"),
        startCol = getInt("start_col"),
        endLine = getInt("end_line"),
        endCol = getInt("end_col"),
        doc = getString("doc"),
        metadata = getString("metadata"),
        startOffset = getInt("start_off"),
        endOffset = getInt("end_off"),
        type = getString("type"),
        typeTooLarge = getInt("type_large") != 0,
        exported = getInt("exported") != 0,
    )

    /** [hash] as its raw bytes (32 or 64); null for an identity that is not hex of an even length. */
    private fun rawIdentity(hash: Hash): ByteArray? {
        val hex = hash.hex
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[2 * i], 16); val lo = Character.digit(hex[2 * i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private val putCheckedDeclStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO decls
                ($PUT_DECL_COLUMNS, start_off, end_off, type, type_large, type_bin, exported)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun replaceCheckedDecls(modulePath: String, decls: List<CheckedDecl>) {
        // In the caller's transaction when there is one: a nested one would commit it early.
        // Its own: these rows touch no L1 cache, so no snapshot of them is taken (transaction does).
        if (!conn.autoCommit) writeCheckedDecls(modulePath, decls) else rowsTransaction { writeCheckedDecls(modulePath, decls) }
    }

    @Synchronized
    override fun replaceCheckedDecls(modules: Map<String, List<CheckedDecl>>) {
        if (modules.isEmpty()) return
        val body = { for ((path, decls) in modules) writeCheckedDecls(path, decls) }
        if (!conn.autoCommit) body() else rowsTransaction(body)
    }

    /** A transaction of row writes alone: rolled back on failure, nothing else to restore. */
    private fun rowsTransaction(body: () -> Unit) {
        beginWrite()
        try {
            body()
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            textMarked = false
            conn.autoCommit = true
        }
    }

    private fun writeCheckedDecls(modulePath: String, decls: List<CheckedDecl>) {
        run {
            // What its declarations were, by (kind, name): an edge into one that moved follows it.
            val before = conn.prepareStatement("SELECT decl_kind, decl_name, hash FROM decls WHERE module_path = ?").use { st ->
                st.setString(1, modulePath)
                st.executeQuery().use { rs -> buildMap { while (rs.next()) put(rs.getString(1) + ":" + rs.getString(2), rs.getString(3)) } }
            }
            val followed = HashMap<String, String>()
            for (d in decls) {
                val old = before[d.row.declKind.dbValue + ":" + d.row.declName] ?: continue
                if (old != d.row.hash.hex) followed[old] = d.row.hash.hex
            }
            retarget(followed)
            // Its DEPENDS edges first: they are found through the rows being replaced.
            conn.prepareStatement(
                "DELETE FROM edges WHERE kind = 'DEPENDS' AND from_hash IN (SELECT hash FROM decls WHERE module_path = ?)"
            ).use { it.setString(1, modulePath); it.executeUpdate() }
            conn.prepareStatement("DELETE FROM decls WHERE module_path = ?").use { it.setString(1, modulePath); it.executeUpdate() }
            val edges = ArrayList<EdgeRow>()
            putCheckedDeclStmt.apply {
                for (d in decls) {
                    val r = d.row
                    setString(1, modulePath); setString(2, r.declName); setString(3, r.declKind.dbValue)
                    setString(4, r.sourceHash); setString(5, r.hash.hex)
                    setInt(6, r.startLine); setInt(7, r.startCol); setInt(8, r.endLine); setInt(9, r.endCol)
                    setString(10, r.doc); setString(11, r.metadata); setBytes(12, rawIdentity(r.hash))
                    setInt(13, r.startOffset); setInt(14, r.endOffset)
                    setString(15, r.type); setInt(16, if (r.typeTooLarge) 1 else 0)
                    setBytes(17, d.typeBin); setInt(18, if (r.exported) 1 else 0)
                    addBatch()
                    for (to in d.depends) edges += EdgeRow(r.hash, to, EdgeKind.DEPENDS)
                }
                executeBatch()
            }
            addEdges(edges)
            markTextStale()
        }
    }

    @Synchronized
    override fun repointCheckedDecls(modulePath: String, identities: Map<String, Hash>, moved: Map<String, String>) {
        // Its rows' identities as they are: one read, then only what moved is written.
        val rows = conn.prepareStatement("SELECT $DECL_COLUMNS FROM decls WHERE module_path = ?").use { st ->
            st.setString(1, modulePath)
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDeclRow()) } }
        }
        val map = repointMap(rows, identities, moved)
        val all = HashMap<String, String>(moved)
        for ((a, b) in map) all[a.hex] = b.hex
        if (all.isEmpty()) return
        val body = {
            // Its edges first: they are found through its rows' identities as they were. Any edge into an
            // identity that moved follows it, whichever module it is from.
            retarget(all)
            conn.prepareStatement(
                "UPDATE OR REPLACE edges SET from_hash = ? WHERE kind = 'DEPENDS' AND from_hash = ? " +
                    "AND from_hash IN (SELECT hash FROM decls WHERE module_path = ?)"
            ).use { st ->
                for ((a, b) in map) { st.setString(1, b.hex); st.setString(2, a.hex); st.setString(3, modulePath); st.addBatch() }
                st.executeBatch()
            }
            conn.prepareStatement("UPDATE decls SET hash = ?, id = ?, decl_name = CASE WHEN decl_kind = 'impl' THEN ? ELSE decl_name END WHERE module_path = ? AND hash = ?").use { st ->
                for ((a, b) in map) {
                    st.setString(1, b.hex); st.setBytes(2, rawIdentity(b)); st.setString(3, "impl_${b.hex.take(12)}")
                    st.setString(4, modulePath); st.setString(5, a.hex); st.addBatch()
                }
                st.executeBatch()
            }
        }
        if (!conn.autoCommit) body() else rowsTransaction { body() }
    }

    /** Every DEPENDS edge into an identity of [moved] (old hex -> new), from any module, re-targeted. */
    private fun retarget(moved: Map<String, String>) {
        if (moved.isEmpty()) return
        conn.prepareStatement("UPDATE OR REPLACE edges SET to_hash = ? WHERE kind = 'DEPENDS' AND to_hash = ?").use { st ->
            for ((a, b) in moved) { st.setString(1, b); st.setString(2, a); st.addBatch() }
            st.executeBatch()
        }
    }

    private val getDeclTypeBinStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT type_bin FROM <DB>.decls WHERE hash = ? AND type_bin IS NOT NULL") + " LIMIT 1")
    }

    @Synchronized
    override fun getDeclTypeBin(hash: Hash): ByteArray? {
        for (i in 0..2) getDeclTypeBinStmt.setString(i + 1, hash.hex)
        return getDeclTypeBinStmt.executeQuery().use { rs -> if (rs.next()) rs.getBytes(1) else null }
    }

    private val findDeclsNamedStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT $DECL_COLUMNS FROM <DB>.decls WHERE decl_name = ?"))
    }

    @Synchronized
    override fun findDeclsNamed(name: String): List<DeclRow> {
        for (i in 0..2) findDeclsNamedStmt.setString(i + 1, name)
        return findDeclsNamedStmt.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.toDeclRow()) } }
    }

    private val getDeclsForModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE module_path = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun getDeclsForModule(modulePath: String): List<DeclRow> {
        for (i in 0..2) getDeclsForModuleStmt.setString(i + 1, modulePath)
        return getDeclsForModuleStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    private val searchDeclsByNameStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE decl_name LIKE ? ESCAPE '\'
        """.trimIndent()) + " ORDER BY decl_name LIMIT 200")
    }

    @Synchronized
    override fun searchDeclsByName(query: String): List<DeclRow> {
        val pattern = "${escapeLikePattern(query)}%"
        for (i in 0..2) searchDeclsByNameStmt.setString(i + 1, pattern)
        return searchDeclsByNameStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    // Matching the VALUE needs both arrow operators, because `json_extract`
    // loses type: on `{"deprecated": true}` it returns 1, not `true`. Probed
    // against SQLite directly:
    //
    //   json_extract(m, '$.deprecated')  ->  1
    //   m ->  '$.deprecated'             ->  true      (JSON form)
    //   m ->> '$.since'                  ->  0.5.0     (SQL text, unquoted)
    //   m ->  '$.since'                  ->  "0.5.0"   (JSON form, quoted)
    //
    // `->` alone would force the caller to quote every string; `->>` alone would
    // make booleans unmatchable. Accepting either lets the value be written
    // exactly as it appears in the source — `deprecated true`, `since 0.5.0` —
    // which is the only spelling a person would guess.
    //
    // json_valid guards the extract: metadata is written by serializeMetadata
    // and should always be valid JSON, but one malformed row must not error the
    // query for every other declaration.
    private val findDeclsByMetadataValueStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE metadata IS NOT NULL AND json_valid(metadata)
              AND (    metadata ->  ('${'$'}.' || ?) = ?
                    OR metadata ->> ('${'$'}.' || ?) = ? )
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    // Presence only. json_type gives the type name for a present key and NULL
    // for an absent one, which is the right test for a bare flag
    // (`#{ deprecated }`); `json_extract(...) IS NOT NULL` would additionally
    // miss a key whose value is JSON null.
    private val findDeclsByMetadataKeyStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE metadata IS NOT NULL AND json_valid(metadata)
              AND json_type(metadata, '${'$'}.' || ?) IS NOT NULL
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsByMetadata(key: String, value: String?): List<DeclRow> {
        // unionAll templates the statement once per attached database, so the
        // placeholders repeat: one param per DB for the key-only form, four for
        // the value form (key, value, key, value — a pair per arrow operator).
        val stmt: PreparedStatement
        if (value == null) {
            stmt = findDeclsByMetadataKeyStmt
            for (db in 0..2) stmt.setString(db + 1, key)
        } else {
            stmt = findDeclsByMetadataValueStmt
            for (db in 0..2) {
                val base = db * 4
                stmt.setString(base + 1, key)
                stmt.setString(base + 2, value)
                stmt.setString(base + 3, key)
                stmt.setString(base + 4, value)
            }
        }
        return stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    // An equality join, which is why there is nothing here about `LIKE '%Log%'`
    // also matching `Logger`: the previous form stored effects as a JSON array and
    // tested membership with json_each to avoid exactly that. Joining on a column
    // cannot over-match.
    //
    // is_residual picks the arrow a caller is left holding once every argument is
    // applied. For `{a} -> {b} -> Int <Log>` that is the INNER arrow, so reading
    // the root's row would report the decl as pure.
    private val findDeclsByEffectStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.type_nodes n
              ON n.owner_hash = d.hash AND n.is_residual = 1
            JOIN <DB>.type_node_effects e
              ON e.owner_hash = n.owner_hash AND e.node_id = n.node_id
            WHERE e.effect_name = ?
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsByEffect(effectName: String): List<DeclRow> {
        for (db in 0..2) findDeclsByEffectStmt.setString(db + 1, effectName)
        return findDeclsByEffectStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    private val findDeclsByConstraintStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.type_nodes n
              ON n.owner_hash = d.hash AND n.is_residual = 1
            JOIN <DB>.type_node_constraints c
              ON c.owner_hash = n.owner_hash AND c.node_id = n.node_id
            WHERE c.ability_name = ?
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsByConstraint(abilityName: String): List<DeclRow> {
        for (db in 0..2) findDeclsByConstraintStmt.setString(db + 1, abilityName)
        return findDeclsByConstraintStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    // The identity forms of the two searches above: joined on the declaration's
    // hash, so `Db` from one package never answers for `Db` from another.
    private val findDeclsPerformingStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.type_nodes n
              ON n.owner_hash = d.hash AND n.is_residual = 1
            JOIN <DB>.type_node_effects e
              ON e.owner_hash = n.owner_hash AND e.node_id = n.node_id
            WHERE e.effect_hash = ?
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsPerforming(effectHash: Hash): List<DeclRow> {
        for (db in 0..2) findDeclsPerformingStmt.setString(db + 1, effectHash.hex)
        return findDeclsPerformingStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    private val findDeclsRequiringStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.type_nodes n
              ON n.owner_hash = d.hash AND n.is_residual = 1
            JOIN <DB>.type_node_constraints c
              ON c.owner_hash = n.owner_hash AND c.node_id = n.node_id
            WHERE c.ability_hash = ?
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsRequiring(abilityHash: Hash): List<DeclRow> {
        for (db in 0..2) findDeclsRequiringStmt.setString(db + 1, abilityHash.hex)
        return findDeclsRequiringStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    // DISTINCT because a signature may mention the same type in several
    // positions, and `Map Color Color` should return its decl once.
    private val findDeclsMentioningTypeStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT DISTINCT $DECL_QUALIFIED_COLUMNS
            FROM <DB>.decls d
            JOIN <DB>.type_nodes n ON n.owner_hash = d.hash
            WHERE n.type_hash = ?
        """.trimIndent()) + " ORDER BY module_path, decl_name")
    }

    @Synchronized
    override fun findDeclsMentioningType(typeHash: Hash): List<DeclRow> {
        for (db in 0..2) findDeclsMentioningTypeStmt.setString(db + 1, typeHash.hex)
        return findDeclsMentioningTypeStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    // ====================================================================
    // SIGNATURES
    // ====================================================================

    /**
     * One kind of type tree on disk: a node table and its effect and constraint
     * junctions. Signatures and definitions are stored the same way, in separate
     * tables (`DefinitionIndex` says why), so the SQL is written once.
     */
    private inner class TreeTables(
        private val nodesTable: String,
        private val effectsTable: String,
        private val constraintsTable: String,
    ) {
        private val putTypeNodeStmt: PreparedStatement by lazy {
            conn.prepareStatement("""
                INSERT OR REPLACE INTO $nodesTable
                    (owner_hash, node_id, parent_id, slot, ordinal, slot_label,
                     kind, label, type_hash, is_open, performed, is_residual, ref_owner)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent())
        }

        private val putTypeNodeEffectStmt: PreparedStatement by lazy {
            conn.prepareStatement("""
                INSERT OR REPLACE INTO $effectsTable
                    (owner_hash, node_id, effect_name, effect_hash)
                VALUES (?, ?, ?, ?)
            """.trimIndent())
        }

        private val putTypeNodeConstraintStmt: PreparedStatement by lazy {
            conn.prepareStatement("""
                INSERT OR REPLACE INTO $constraintsTable
                    (owner_hash, node_id, ability_name, ability_hash, ordinal)
                VALUES (?, ?, ?, ?, ?)
            """.trimIndent())
        }

        fun put(rows: SignatureRows) {
            // The structures it refers to go to the signature tables, where every
            // reference is resolved, and only once: a key IS its content.
            for ((key, structure) in rows.shared) {
                if (!signatureTables.has(key)) signatureTables.put(structure)
            }
            val ownerHash = rows.nodes.firstOrNull()?.ownerHash ?: return

            // DELETE first, not INSERT OR REPLACE alone: a re-indexed decl whose type
            // grew simpler has FEWER nodes, and replacing row-by-row would leave the
            // old tail behind. A signature is one value, so it is written as one.
            for (table in listOf(nodesTable, effectsTable, constraintsTable)) {
                conn.prepareStatement("DELETE FROM $table WHERE owner_hash = ?").use { st ->
                    st.setString(1, ownerHash.hex)
                    st.executeUpdate()
                }
            }

            for (n in rows.nodes) putTypeNodeStmt.apply {
                setString(1, n.ownerHash.hex)
                setInt(2, n.nodeId)
                val parent = n.parentId
                if (parent == null) setNull(3, java.sql.Types.INTEGER) else setInt(3, parent)
                setString(4, n.slot.dbValue)
                setInt(5, n.ordinal)
                setString(6, n.slotLabel)
                setString(7, n.kind.dbValue)
                setString(8, n.label)
                setString(9, n.typeHash?.hex)
                setInt(10, if (n.isOpen) 1 else 0)
                setInt(11, if (n.performed) 1 else 0)
                setInt(12, if (n.isResidual) 1 else 0)
                setString(13, n.refOwner?.hex)
                executeUpdate()
            }
            for (e in rows.effects) putTypeNodeEffectStmt.apply {
                setString(1, e.ownerHash.hex)
                setInt(2, e.nodeId)
                setString(3, e.effectName)
                setString(4, e.effectHash?.hex)
                executeUpdate()
            }
            for (c in rows.constraints) putTypeNodeConstraintStmt.apply {
                setString(1, c.ownerHash.hex)
                setInt(2, c.nodeId)
                setString(3, c.abilityName)
                setString(4, c.abilityHash?.hex)
                setInt(5, c.ordinal)
                executeUpdate()
            }
        }

        private val hasStmt: PreparedStatement by lazy {
            conn.prepareStatement("SELECT 1 FROM $nodesTable WHERE owner_hash = ? LIMIT 1")
        }

        /** Whether this database already holds rows owned by [ownerHash]. */
        fun has(ownerHash: Hash): Boolean {
            hasStmt.setString(1, ownerHash.hex)
            return hasStmt.executeQuery().use { it.next() }
        }

        private val getTypeNodesStmt: PreparedStatement by lazy {
            conn.prepareStatement(unionAll("""
                SELECT owner_hash, node_id, parent_id, slot, ordinal, slot_label,
                       kind, label, type_hash, is_open, performed, is_residual, ref_owner
                FROM <DB>.$nodesTable
                WHERE owner_hash = ?
            """.trimIndent()) + " ORDER BY node_id")
        }

        private val getTypeNodeEffectsStmt: PreparedStatement by lazy {
            conn.prepareStatement(unionAll("""
                SELECT owner_hash, node_id, effect_name, effect_hash
                FROM <DB>.$effectsTable
                WHERE owner_hash = ?
            """.trimIndent()) + " ORDER BY node_id, effect_name")
        }

        private val getTypeNodeConstraintsStmt: PreparedStatement by lazy {
            conn.prepareStatement(unionAll("""
                SELECT owner_hash, node_id, ability_name, ability_hash, ordinal
                FROM <DB>.$constraintsTable
                WHERE owner_hash = ?
            """.trimIndent()) + " ORDER BY node_id, ordinal")
        }

        fun get(ownerHash: Hash): SignatureRows {
            fun bind(stmt: PreparedStatement): PreparedStatement {
                for (db in 0..2) stmt.setString(db + 1, ownerHash.hex)
                return stmt
            }

            val nodes = bind(getTypeNodesStmt).executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        TypeNodeRow(
                            ownerHash = Hash(rs.getString("owner_hash")),
                            nodeId = rs.getInt("node_id"),
                            // getInt yields 0 for SQL NULL, and 0 is the ROOT's id —
                            // so the null must be read explicitly or every root
                            // would come back parented to itself.
                            parentId = rs.getInt("parent_id").takeIf { !rs.wasNull() },
                            slot = TypeSlot.fromDb(rs.getString("slot")),
                            ordinal = rs.getInt("ordinal"),
                            slotLabel = rs.getString("slot_label"),
                            kind = TypeNodeKind.fromDb(rs.getString("kind")),
                            label = rs.getString("label"),
                            typeHash = rs.getString("type_hash")?.let { Hash(it) },
                            isOpen = rs.getInt("is_open") != 0,
                            performed = rs.getInt("performed") != 0,
                            isResidual = rs.getInt("is_residual") != 0,
                            refOwner = rs.getString("ref_owner")?.let { Hash(it) },
                        )
                    )
                }
            }
            if (nodes.isEmpty()) return SignatureRows.EMPTY

            val effects = bind(getTypeNodeEffectsStmt).executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        TypeNodeEffectRow(
                            ownerHash = Hash(rs.getString("owner_hash")),
                            nodeId = rs.getInt("node_id"),
                            effectName = rs.getString("effect_name"),
                            effectHash = rs.getString("effect_hash")?.let { Hash(it) },
                        )
                    )
                }
            }
            val constraints = bind(getTypeNodeConstraintsStmt).executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(
                        TypeNodeConstraintRow(
                            ownerHash = Hash(rs.getString("owner_hash")),
                            nodeId = rs.getInt("node_id"),
                            abilityName = rs.getString("ability_name"),
                            abilityHash = rs.getString("ability_hash")?.let { Hash(it) },
                            ordinal = rs.getInt("ordinal"),
                        )
                    )
                }
            }
            return SignatureRows(nodes, effects, constraints)
        }

        private val ownersByOpLabelStmt: PreparedStatement by lazy {
            conn.prepareStatement(unionAll("""
                SELECT DISTINCT owner_hash FROM <DB>.$nodesTable
                WHERE slot = '${TypeSlot.OP.dbValue}' AND slot_label = ?
            """.trimIndent()))
        }

        /** Owner hashes of definitions (across main + stdlib + deps) with an op
         *  named [opName]. Uses the `(slot, slot_label)` index. */
        fun ownersByOpLabel(opName: String): List<Hash> {
            for (db in 0..2) ownersByOpLabelStmt.setString(db + 1, opName)
            return ownersByOpLabelStmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(Hash(rs.getString("owner_hash"))) }
            }
        }
    }

    private val signatureTables = TreeTables("type_nodes", "type_node_effects", "type_node_constraints")
    private val definitionTables = TreeTables("def_nodes", "def_node_effects", "def_node_constraints")

    @Synchronized
    override fun putSignature(rows: SignatureRows) = signatureTables.put(rows)

    @Synchronized
    override fun getSignature(ownerHash: Hash): SignatureRows = signatureTables.get(ownerHash)

    @Synchronized
    override fun putDefinition(rows: SignatureRows) = definitionTables.put(rows)

    @Synchronized
    override fun getDefinition(declHash: Hash): SignatureRows = definitionTables.get(declHash)

    @Synchronized
    override fun findDefinitionOwnersByOp(opName: String): List<Hash> =
        definitionTables.ownersByOpLabel(opName)

    /**
     * One query for many hashes, chunked so a large call-graph closure cannot exceed
     * SQLite's parameter limit.
     *
     * `is_residual` picks the arrow a caller is actually left holding: for
     * `{a} -> {b} -> Int <Log>` the effects are on the INNER arrow, so reading the
     * root would report the declaration as pure.
     */
    @Synchronized
    override fun getResidualEffectsFor(hashes: Collection<Hash>): Map<Hash, Set<String>> {
        if (hashes.isEmpty()) return emptyMap()
        val result = mutableMapOf<Hash, MutableSet<String>>()
        for (chunk in hashes.map { it.hex }.distinct().chunked(400)) {
            val placeholders = chunk.joinToString(", ") { "?" }
            val sql = unionAll("""
                SELECT n.owner_hash AS owner, e.effect_name AS effect
                FROM <DB>.type_nodes n
                JOIN <DB>.type_node_effects e
                  ON e.owner_hash = n.owner_hash AND e.node_id = n.node_id
                WHERE n.is_residual = 1 AND n.owner_hash IN ($placeholders)
            """.trimIndent())
            conn.prepareStatement(sql).use { stmt ->
                for (db in 0..2) chunk.forEachIndexed { i, h ->
                    stmt.setString(db * chunk.size + i + 1, h)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.getOrPut(Hash(rs.getString("owner"))) { mutableSetOf() }
                            .add(rs.getString("effect"))
                    }
                }
            }
            // A hash WITH a signature but no effects must appear as an empty set —
            // "pure" is an answer, and absence would be read as "unknown".
            val withSignature = conn.prepareStatement(
                unionAll("SELECT DISTINCT owner_hash FROM <DB>.type_nodes WHERE owner_hash IN ($placeholders)")
            ).use { stmt ->
                for (db in 0..2) chunk.forEachIndexed { i, h ->
                    stmt.setString(db * chunk.size + i + 1, h)
                }
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString("owner_hash")) }
                }
            }
            for (h in withSignature) result.getOrPut(Hash(h)) { mutableSetOf() }
        }
        return result
    }

    // Name -> DECLARATION -> performers, mirroring findAbilityImplsByName. Keying on
    // the name alone would merge two modules' same-named effects.
    private val findEffectPerformersByNameStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT p.hash, p.effect_hash, p.performer_name, p.module
            FROM <DB>.decls d
            JOIN <DB>.effect_performers p ON p.effect_hash = d.hash
            WHERE d.decl_kind = 'effect' AND d.decl_name = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun findEffectPerformersByName(effectName: String): List<EffectPerformerRow> {
        for (db in 0..2) findEffectPerformersByNameStmt.setString(db + 1, effectName)
        return findEffectPerformersByNameStmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(
                    EffectPerformerRow(
                        hash = Hash(rs.getString("hash")),
                        effectHash = Hash(rs.getString("effect_hash")),
                        performerName = rs.getString("performer_name"),
                        module = rs.getString("module"),
                    )
                )
            }
        }.distinct()
    }

    private val getDeclsByKindStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE decl_kind = ?
        """.trimIndent()))
    }

    @Synchronized
    override fun getDeclsByKind(kind: DeclKind): List<DeclRow> {
        for (i in 0..2) getDeclsByKindStmt.setString(i + 1, kind.dbValue)
        return getDeclsByKindStmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(rs.toDeclRow()) }
        }
    }

    private val findDeclByHashStmt: PreparedStatement by lazy {
        // Hits idx_decls_hash. UNION ALL across all three so hashes
        // resolve regardless of which file owns the decl.
        conn.prepareStatement(unionAll("""
            SELECT $DECL_COLUMNS
            FROM <DB>.decls
            WHERE hash = ?
        """.trimIndent()) + " LIMIT 1")
    }

    @Synchronized
    override fun findDeclByHash(hash: Hash): DeclRow? {
        for (i in 0..2) findDeclByHashStmt.setString(i + 1, hash.hex)
        return findDeclByHashStmt.executeQuery().use { rs ->
            if (rs.next()) rs.toDeclRow() else null
        }
    }

    // ====================================================================
    // PARSED MODULES
    // ====================================================================

    private val putParsedModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO parsed_modules (module_path, source_hash, parsed_blob, parsed_at)
            VALUES (?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun putParsedModule(modulePath: String, sourceHash: String, parsedBlob: ByteArray) {
        putParsedModuleStmt.apply {
            setString(1, modulePath)
            setString(2, sourceHash)
            setBytes(3, StoredBytes.pack(parsedBlob))
            setLong(4, System.currentTimeMillis())
            executeUpdate()
        }
        l1ParsedModules[cacheKey(modulePath, sourceHash)] = parsedBlob
    }

    private val getParsedModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement(
            unionAll("SELECT parsed_blob FROM <DB>.parsed_modules WHERE module_path = ? AND source_hash = ?") + " LIMIT 1"
        )
    }

    @Synchronized
    override fun getParsedModule(modulePath: String, sourceHash: String): ByteArray? {
        val key = cacheKey(modulePath, sourceHash)
        if (key in l1ParsedModules) return l1ParsedModules[key]
        for (i in 0..2) {
            getParsedModuleStmt.setString(i * 2 + 1, modulePath)
            getParsedModuleStmt.setString(i * 2 + 2, sourceHash)
        }
        return getParsedModuleStmt.executeQuery().use { rs ->
            val blob = if (rs.next()) StoredBytes.unpack(rs.getBytes(1)) else null
            l1ParsedModules[key] = blob
            blob
        }
    }

    @Synchronized
    override fun clearParsedModulesForPath(modulePath: String) {
        conn.prepareStatement("DELETE FROM parsed_modules WHERE module_path = ?").use { stmt ->
            stmt.setString(1, modulePath)
            stmt.executeUpdate()
        }
        l1ParsedModules.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    // ====================================================================
    // TYPED MODULES
    // ====================================================================

    private val putTypedModuleStmt: PreparedStatement by lazy {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO typed_modules (module_path, source_hash, typed_blob, typed_at)
            VALUES (?, ?, ?, ?)
        """.trimIndent())
    }

    @Synchronized
    override fun putTypedModule(modulePath: String, sourceHash: String, typedBlob: ByteArray) {
        putTypedModuleStmt.apply {
            setString(1, modulePath)
            setString(2, sourceHash)
            setBytes(3, StoredBytes.pack(typedBlob))
            setLong(4, System.currentTimeMillis())
            executeUpdate()
        }
        l1TypedModules[cacheKey(modulePath, sourceHash)] = typedBlob
    }

    private val getTypedModuleStmt: PreparedStatement by lazy {
        // UNION across cache + stdlib + deps. Module paths are scope-
        // unique so at most one hit; LIMIT 1 short-circuits the scan.
        conn.prepareStatement("""
            SELECT typed_blob FROM main.typed_modules   WHERE module_path = ? AND source_hash = ?
            UNION ALL
            SELECT typed_blob FROM stdlib.typed_modules WHERE module_path = ? AND source_hash = ?
            UNION ALL
            SELECT typed_blob FROM deps.typed_modules   WHERE module_path = ? AND source_hash = ?
            LIMIT 1
        """.trimIndent())
    }

    @Synchronized
    override fun getTypedModule(modulePath: String, sourceHash: String): ByteArray? {
        val key = cacheKey(modulePath, sourceHash)
        if (key in l1TypedModules) return l1TypedModules[key]
        for (i in 0..2) {
            getTypedModuleStmt.setString(i * 2 + 1, modulePath)
            getTypedModuleStmt.setString(i * 2 + 2, sourceHash)
        }
        return getTypedModuleStmt.executeQuery().use { rs ->
            val blob = if (rs.next()) StoredBytes.unpack(rs.getBytes(1)) else null
            l1TypedModules[key] = blob
            blob
        }
    }

    @Synchronized
    override fun clearTypedModulesForPath(modulePath: String) {
        conn.prepareStatement("DELETE FROM typed_modules WHERE module_path = ?").use { stmt ->
            stmt.setString(1, modulePath)
            stmt.executeUpdate()
        }
        l1TypedModules.keys.removeAll { it.startsWith("$modulePath\u0000") }
    }

    // ====================================================================
    // MONO SPECIALIZATIONS
    // ====================================================================

    @Synchronized
    override fun putCodeHashes(codes: Map<Hash, Hash>) {
        if (codes.isEmpty()) return
        putCodeHashStmt.apply {
            for ((h, c) in codes) { setString(1, h.hex); setString(2, c.hex); addBatch() }
            executeBatch()
        }
    }

    @Synchronized
    override fun putCodeHash(hash: Hash, code: Hash) {
        // Prepared once: a build records one per function it lowered.
        putCodeHashStmt.apply { setString(1, hash.hex); setString(2, code.hex); executeUpdate() }
    }

    private val putCodeHashStmt: PreparedStatement by lazy {
        conn.prepareStatement("INSERT OR REPLACE INTO code_hashes (hash, code_hash) VALUES (?, ?)")
    }

    private val getCodeHashStmt: PreparedStatement by lazy {
        conn.prepareStatement(unionAll("SELECT code_hash FROM <DB>.code_hashes WHERE hash = ?") + " LIMIT 1")
    }

    @Synchronized
    override fun getCodeHash(hash: Hash): Hash? {
        for (i in 1..3) getCodeHashStmt.setString(i, hash.hex)
        return getCodeHashStmt.executeQuery().use { rs -> if (rs.next()) Hash(rs.getString(1)) else null }
    }

    @Synchronized
    override fun codeHashesOf(hashes: Collection<Hash>): Map<Hash, Hash> {
        if (hashes.isEmpty()) return emptyMap()
        val found = HashMap<Hash, Hash>()
        for (chunk in hashes.distinct().chunked(300)) {
            val ph = chunk.joinToString(",", "(", ")") { "?" }
            conn.prepareStatement(unionAll("SELECT hash, code_hash FROM <DB>.code_hashes WHERE hash IN $ph")).use { stmt ->
                for (tier in 0 until 3) chunk.forEachIndexed { i, h -> stmt.setString(tier * chunk.size + i + 1, h.hex) }
                // Tiers in order, the first answer kept: as [getCodeHash]'s LIMIT 1.
                stmt.executeQuery().use { rs -> while (rs.next()) found.putIfAbsent(Hash(rs.getString(1)), Hash(rs.getString(2))) }
            }
        }
        return found
    }

    @Synchronized
    override fun getHashesForCode(code: Hash): List<Hash> =
        conn.prepareStatement(unionAll("SELECT hash FROM <DB>.code_hashes WHERE code_hash = ?")).use { ps ->
            for (i in 1..3) ps.setString(i, code.hex)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(Hash(rs.getString(1))) } }.distinct()
        }

    @Synchronized
    override fun putMonoSpecialization(specializedHash: Hash, genericHash: Hash, typeArgsCbor: ByteArray) {
        conn.prepareStatement("""
            INSERT OR REPLACE INTO mono_specializations (specialized_hash, generic_hash, type_args_cbor)
            VALUES (?, ?, ?)
        """.trimIndent()).use { ps ->
            ps.setString(1, specializedHash.hex)
            ps.setString(2, genericHash.hex)
            ps.setBytes(3, typeArgsCbor)
            ps.executeUpdate()
        }
    }

    @Synchronized
    override fun getMonoSpecialization(specializedHash: Hash): MonoSpecializationRow? {
        conn.prepareStatement(
            "SELECT generic_hash, type_args_cbor FROM mono_specializations WHERE specialized_hash = ?"
        ).use { ps ->
            ps.setString(1, specializedHash.hex)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val genericHash = Hash(rs.getString(1))
                val cbor = rs.getBytes(2)
                return MonoSpecializationRow(specializedHash, genericHash, cbor)
            }
        }
    }

    @Synchronized
    override fun getMonoSpecializationsForGeneric(genericHash: Hash): List<MonoSpecializationRow> {
        val out = ArrayList<MonoSpecializationRow>()
        conn.prepareStatement(
            "SELECT specialized_hash, type_args_cbor FROM mono_specializations WHERE generic_hash = ?"
        ).use { ps ->
            ps.setString(1, genericHash.hex)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out.add(MonoSpecializationRow(
                        specializedHash = Hash(rs.getString(1)),
                        genericHash = genericHash,
                        typeArgsCbor = rs.getBytes(2)
                    ))
                }
            }
        }
        return out
    }

    // ====================================================================
    // LIFECYCLE
    // ====================================================================

    /**
     * Begin a transaction that writes: BEGIN IMMEDIATE, holding the store's write
     * lock from its first statement, not from its first write.
     *
     * Several processes write one store (`mez dev` beside agents' `mez check`s). A
     * deferred transaction takes the write lock only at its first write — after it has
     * read, which every writer here does first (what a closure named, what a module's
     * rows were). If another process wrote in between, SQLite refuses that upgrade AT
     * ONCE, without the busy timeout: SQLITE_BUSY ("the database file is locked") or
     * SQLITE_BUSY_SNAPSHOT, and the transaction is lost — `mez dev` kept no final IR,
     * `mez check` none of its rows. Taken first, the lock is waited for (busy_timeout),
     * and the transaction reads what it then writes over.
     *
     * Only the BEGIN is immediate: the driver opens its next transaction after a
     * commit or rollback with the connection's mode, and that one — ended by setting
     * auto-commit back — must not take the lock again. A read-only store has no lock
     * to take.
     */
    private fun beginWrite() {
        val config = if (readOnly) null else runCatching { conn.unwrap(org.sqlite.SQLiteConnection::class.java).connectionConfig }.getOrNull()
        if (config == null) { conn.autoCommit = false; return }
        val was = config.transactionMode
        config.transactionMode = org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE
        try {
            conn.autoCommit = false
        } catch (e: java.sql.SQLException) {
            // Not begun (the lock was not had within the busy timeout): the driver marked the connection
            // as in a transaction before it asked, and every later statement would run in one never begun.
            config.isAutoCommit = true
            throw e
        } finally {
            config.transactionMode = was
        }
    }

    @Synchronized
    override fun <T> transaction(block: () -> T): T {
        val wasAutoCommit = conn.autoCommit
        if (wasAutoCommit) beginWrite()
        // Snapshot the L1 maps so we can restore them on rollback. Without
        // this, a failed transaction leaves L1 holding writes that SQLite
        // never committed — subsequent reads see ghost data. Cheap because
        // L1 only holds hot entries (~hundreds, not all of cache).
        val savedBlobs = HashMap(l1Blobs)
        val savedIR = HashMap(l1IR)
        val savedNames = HashMap(l1Names)
        val savedModules = HashMap(l1Modules)
        val savedParsedModules = HashMap(l1ParsedModules)
        val savedTypedModules = HashMap(l1TypedModules)
        return try {
            val result = block()
            conn.commit()
            textMarked = false
            result
        } catch (e: Exception) {
            conn.rollback()
            textMarked = false
            // Restore L1 to its pre-transaction state.
            l1Blobs.clear(); l1Blobs.putAll(savedBlobs)
            l1IR.clear(); l1IR.putAll(savedIR)
            l1Names.clear(); l1Names.putAll(savedNames)
            l1Modules.clear(); l1Modules.putAll(savedModules)
            l1ParsedModules.clear(); l1ParsedModules.putAll(savedParsedModules)
            l1TypedModules.clear(); l1TypedModules.putAll(savedTypedModules)
            throw e
        } finally {
            conn.autoCommit = wasAutoCommit
        }
    }

    /**
     * Truncate every typecheck-derived table in `main`. Preserves `modules`,
     * `parsed_modules`, `metadata`, plus SQLite internals (`schema_version`,
     * `sqlite_sequence`). Discovered dynamically from `sqlite_master`, so a
     * future table added to the schema is wiped automatically.
     *
     * Wraps itself in a transaction so the L1 caches get restored on any
     * failure mid-wipe. Also invalidates L1 entries that the wipe orphans.
     */
    @Synchronized
    override fun wipeTypecheckCaches() {
        val preserved = setOf("modules", "parsed_modules", "metadata", "schema_version", "sqlite_sequence")
        transaction {
            // What a module was last indexed from goes with what it was indexed into.
            conn.prepareStatement("DELETE FROM metadata WHERE key LIKE ?").use { it.setString(1, StorePopulator.INDEXED + "%"); it.executeUpdate() }
            // Virtual tables and their SHADOW tables have to be told apart here.
            //
            // An FTS5 table owns `<name>_data`, `_idx`, `_content`, `_docsize` and
            // `_config`, all of which are ordinary rows in sqlite_master. Deleting
            // from one directly destroys the index's structure record, and the next
            // MATCH fails with "invalid fts5 file format (found 0, expected 4 or 5)"
            // — a CORRUPT table, not an empty one. The virtual table must be emptied
            // through itself, which makes SQLite update the shadows correctly.
            //
            // This wipe predates any virtual table in the schema, so it deleted from
            // whatever sqlite_master listed. Adding the text index made that a
            // data-corruption bug, reached by the ordinary path of upgrading `mez`
            // and running a query.
            val virtualTables = mutableListOf<String>()
            val plainTables = mutableListOf<String>()
            conn.createStatement().use { s ->
                s.executeQuery(
                    "SELECT name, COALESCE(sql, '') FROM main.sqlite_master WHERE type='table'"
                ).use { rs ->
                    while (rs.next()) {
                        val name = rs.getString(1)
                        if (rs.getString(2).startsWith("CREATE VIRTUAL TABLE")) virtualTables.add(name)
                        else plainTables.add(name)
                    }
                }
            }
            val shadows = plainTables.filter { t -> virtualTables.any { t.startsWith("${it}_") } }.toSet()

            conn.createStatement().use { s ->
                for (t in virtualTables) {
                    if (t in preserved) continue
                    s.executeUpdate("DELETE FROM main.\"$t\"")
                }
                for (t in plainTables) {
                    if (t in preserved || t in shadows) continue
                    s.executeUpdate("DELETE FROM main.\"$t\"")
                }
            }
        }
        // L1 entries for blobs/IR/names/typed_modules are now stale; clear.
        // parsed_modules + modules survive both in SQLite and in L1.
        l1Blobs.clear()
        l1IR.clear()
        l1Names.clear()
        l1TypedModules.clear()
    }

    @Synchronized
    override fun close() {
        // A file another store attaches is searched through that store, which cannot
        // write it: its index is made now.
        if (textIndexAtClose && !readOnly) runCatching { ensureTextIndex(listOf("main")) }
        // The reader first: the last connection to close checkpoints the WAL.
        synchronized(readerLock) {
            readerClosed = true
            checkpointer?.stop(); checkpointer = null
            runCatching { reader?.close() }; reader = null
        }
        conn.close()
    }

    // ====================================================================
    // HELPERS
    // ====================================================================

    private fun ResultSet.toBlobRow(): BlobRow = BlobRow(
        hash = Hash(getString("hash")),
        kind = BlobKind.valueOf(getString("kind")),
        visibility = Visibility.valueOf(getString("visibility")),
        typed = StoredBytes.unpack(getBytes("typed")),
        ir = StoredBytes.unpack(getBytes("ir"))
    )

    private fun ResultSet.collectNameRows(): List<NameRow> {
        val list = mutableListOf<NameRow>()
        while (next()) {
            list.add(NameRow(getString("module"), getString("name"), Hash(getString("hash"))))
        }
        return list
    }

    private fun ResultSet.collectEdgeRows(): List<EdgeRow> {
        val list = mutableListOf<EdgeRow>()
        while (next()) {
            list.add(EdgeRow(Hash(getString("from_hash")), Hash(getString("to_hash")), EdgeKind.valueOf(getString("kind"))))
        }
        return list
    }
}
