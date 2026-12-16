package com.mezze.language.typechecker

import com.mezze.language.typechecker.module.ModuleIdentity

import com.mezze.language.ast.*
import com.mezze.language.ast.hashing.MezzeHash
import java.security.MessageDigest
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParsedModuleCacheHolder
import com.mezze.language.parser.ParseException
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility as ParsedVisibility
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.LevenshteinSuggest
import com.mezze.language.store.MezzeStore
import com.mezze.language.store.StoreSerialization
import com.mezze.language.typedast.Hash
import com.mezze.language.typechecker.debug.DebugLogger
import com.mezze.language.typechecker.debug.DebugLogger.Category
import com.mezze.language.typechecker.hashing.ContentHashComputer
import com.mezze.language.typechecker.util.StringDistance
import com.mezze.language.typechecker.util.TypeAnnotationConverter
import com.mezze.language.typechecker.util.parsedUsePathToCore
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

// Every ability / effect name declared ANYWHERE in the stdlib. The stdlib is a
// closed set, so an impl in one module of an ability imported from another is
// recognised against this union — which is what lets `fromSnapshot` reclassify
// imported-ability-impl performers it can't otherwise see (#3b). The snapshot
// carries both sets, so no module has to be read to answer.
private val allStdlibAbilityNames: Set<String> get() = StdlibSnapshotData.abilityNames
private val allStdlibEffectNames: Set<String> get() = StdlibSnapshotData.effectNames

data class ProgramIndex(
    val typeDeclarations: Map<String, ParsedTypeDecl>,
    val abilityDeclarations: Map<String, ParsedAbilityDecl>,
    val effectDeclarations: Map<String, ParsedEffectDecl>,
    val performersByName: Map<String, ParsedPerformerDecl>,
    val performersByEffect: Map<String, List<ParsedPerformerDecl>>,
    val abilityImplsByAbility: Map<String, List<ParsedImplAbilityDecl>>,
    val abilityImplsByHash: Map<Hash, ParsedImplAbilityDecl>,
    val letBindings: Map<String, ParsedLetDecl>,
    val useDeclarations: List<ParsedUseDecl>,
    val pubUseDeclarations: List<ParsedPubUseDecl>
) {
    companion object {
        fun build(module: ParsedModule): ProgramIndex {
            val decls = module.decls

            val typeDecls = decls.filterIsInstance<ParsedTypeDecl>()
                .associateBy { it.name }
            val abilityDecls = decls.filterIsInstance<ParsedAbilityDecl>()
                .associateBy { it.name }
            val effectDecls = decls.filterIsInstance<ParsedEffectDecl>()
                .associateBy { it.name }

            val performerDecls = decls.filterIsInstance<ParsedPerformerDecl>()
            val abilityImplDecls = decls.filterIsInstance<ParsedImplAbilityDecl>()
            val letDecls = decls.filterIsInstance<ParsedLetDecl>()

            // Declarations arrive stamped (DeclIdentity): an index is built only
            // from a module whose names have been resolved.
            return ProgramIndex(
                typeDeclarations = typeDecls,
                abilityDeclarations = abilityDecls,
                effectDeclarations = effectDecls,
                performersByName = performerDecls.associateBy { it.performerName },
                performersByEffect = performerDecls.groupBy { it.effect.localName },
                abilityImplsByAbility = abilityImplDecls
                    .filter { !it.isInherent }
                    .groupBy { it.abilityName!! },
                abilityImplsByHash = abilityImplDecls.associateBy { it.identity },
                letBindings = letDecls
                    .filter { it.isSimpleBinding }
                    .associateBy { it.variableName },
                useDeclarations = decls.filterIsInstance<ParsedUseDecl>(),
                pubUseDeclarations = decls.filterIsInstance<ParsedPubUseDecl>()
            )
        }

                val EMPTY = ProgramIndex(
            typeDeclarations = emptyMap(),
            abilityDeclarations = emptyMap(),
            effectDeclarations = emptyMap(),
            performersByName = emptyMap(),
            performersByEffect = emptyMap(),
            abilityImplsByAbility = emptyMap(),
            abilityImplsByHash = emptyMap(),
            letBindings = emptyMap(),
            useDeclarations = emptyList(),
            pubUseDeclarations = emptyList()
        )
    }
}

data class Module(
    val path: ModulePath,
    val filePath: String,
    val exports: Map<String, ExportedItem>,
    val dependencies: List<ModuleDependency>,
    val sourceHash: Hash? = null,
    val index: ProgramIndex = ProgramIndex.EMPTY,
    val parsedModule: ParsedModule? = null,
    /** Fingerprint of every identity this module declares. */
    val identity: Hash? = null,
    /**
     * The modules its identities were computed against — each import, and the
     * prelude — with the fingerprint each had then (null: it would not load).
     * Unchanged source is not enough to reuse a module: a declaration's identity
     * includes what its names resolve to, so a changed dependency changes it.
     */
    val stampedAgainst: Map<String, Hash?> = emptyMap(),
    /**
     * The module as stamped, before the typechecker transforms it — what a
     * restamp and an importer's scope read. [parsedModule] is replaced by the
     * typechecked module once it has been checked.
     */
    val source: ParsedModule? = null,
    /** Modules stamped together with this one (they import each other), with their source hashes. */
    val groupSources: Map<String, Hash> = emptyMap(),
    /** What a module that imports this one is stamped with; null for the stdlib's, which no record covers. */
    val stamp: StampInfo? = null,
    /**
     * Set on a module restored from a [StampRecord]: its tree is not read, and
     * [exports], [index], [parsedModule] and [source] are empty until it is. Only
     * the resolver holds one — what it hands out has been read ([ModuleResolver.getFromCache]).
     */
    val deferred: DeferredTree? = null,
    /**
     * Its declarations by symbol, with their identities ([com.mezze.language.typechecker.module.DeclSymbols]):
     * what a checked result's identities are re-pointed through. Null for the stdlib's.
     */
    val declTable: Map<String, Hash>? = null,
    /**
     * Whether a check of it may be reused by interface ([com.mezze.language.typechecker.module.CheckTrace]):
     * stamped alone, from its own text — not in an import cycle, not expanded by a
     * macro, not a frontend's file. Otherwise only while its identity is unchanged.
     */
    val keyable: Boolean = false,
    /**
     * Set once the module is checked and kept in the store, and the resolver let its trees go
     * ([ModuleResolver.release]): [deferred] then reads the stamped tree back from the store each time
     * it is asked, and keeps nothing. Its [exports] and [dependencies] stay, as checked.
     */
    val released: ReleasedTree? = null,
    /**
     * Set for a module whose file has syntax errors: it is what parsed, less what depends on what
     * did not ([SyntaxErrors]). Such a module is never recorded or kept as checked: only its text
     * read again says what it is.
     */
    val syntaxErrors: SyntaxErrors? = null,
) {
    val name: String get() = path.fullPath

    /** Whether it was stamped (or restored as stamped), as against a built-in placeholder. */
    val isStamped: Boolean get() = source != null || deferred != null

    /** What a module that imports this one sees of its tree; one per module, so what it works out is kept. */
    internal val visible: ModuleIdentity.Visible? by lazy { source?.let { ModuleIdentity.Visible(it, null) } }

    /** Its exports as a module importing it loads them: made once a module, not once an import. */
    internal val loadedExports: Map<String, com.mezze.language.typechecker.module.ExportedItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        com.mezze.language.typechecker.module.ModuleLoader.exportsOf(exports)
    }
}

/**
 * A module's syntax errors: [error] is the first, carrying the rest ([ModuleError.ParseError.more]);
 * [unavailable] the names its file would declare but does not, each with why.
 */
class SyntaxErrors(val error: ModuleError.ParseError, val unavailable: Map<String, com.mezze.language.typechecker.module.Unparsed>)

/** See [Module.stamp]. */
class StampInfo internal constructor(private val surfaceOf: Lazy<ModuleIdentity.Surface>, val token: String) {
    internal constructor(surface: ModuleIdentity.Surface, token: String) : this(lazyOf(surface), token)

    /** Read when first asked for: a module restored only to be walked past is never asked. */
    internal val surface: ModuleIdentity.Surface get() = surfaceOf.value
}

/**
 * A module's declaration table as its record keeps it, read when first asked anything — and, for an interface's
 * normalizer, its unstable declarations' names read without the table ([Normalizer.part]).
 */
internal class RecordDecls(private val record: StampRecord) : LazyMap<String, Hash>(lazy { record.decls }) {
    fun unstableNames(path: String): Map<String, String> = record.unstableNames(path)
}

/** A map read when first asked anything: what a record holds beside what restoring a module needs ([StampRecord]). */
internal open class LazyMap<K, V>(private val of: Lazy<Map<K, V>>) : Map<K, V> {
    override val entries: Set<Map.Entry<K, V>> get() = of.value.entries
    override val keys: Set<K> get() = of.value.keys
    override val size: Int get() = of.value.size
    override val values: Collection<V> get() = of.value.values
    override fun containsKey(key: K): Boolean = of.value.containsKey(key)
    override fun containsValue(value: V): Boolean = of.value.containsValue(value)
    override fun get(key: K): V? = of.value[key]
    override fun isEmpty(): Boolean = of.value.isEmpty()
    override fun equals(other: Any?): Boolean = of.value == other
    override fun hashCode(): Int = of.value.hashCode()
    override fun toString(): String = of.value.toString()
}

/** See [Module.deferred]. */
class DeferredTree internal constructor(internal val tree: Lazy<ParsedModule>, internal val closure: Lazy<ClosureInfo>)

/**
 * A module's tree as the resolver holds it once let go ([ModuleResolver.release]): read back from the
 * store by [tree] whenever asked — every caller decodes its own copy and drops it — with what an
 * importer asks of it without the tree.
 */
class ReleasedTree internal constructor(
    /** Reads the stamped tree back from the store. */
    val tree: () -> ParsedModule,
    /** Whether it re-exports anything (`pub use`). */
    val reexports: Boolean,
    /**
     * What importing it reads of its declarations, without their bodies: its types, abilities,
     * effects, performers and impls whole, and each `let` with its value left out (an importer
     * reads a binding's name, visibility and metadata, never its body).
     */
    val index: ProgramIndex,
) {
    companion object {
        /** [m]'s index without its `let` bodies, as [ReleasedTree.index] keeps it. */
        internal fun slimIndex(m: ParsedModule): ProgramIndex = ProgramIndex.build(ParsedModule(m.path, m.decls.mapNotNull { d ->
            when (d) {
                is ParsedLetDecl -> d.copy(value = com.mezze.language.parsedast.ParsedIntLit(0, d.value.loc), leadingComments = emptyList(), trailingComment = null, docComment = null)
                is ParsedUseDecl -> null
                else -> d
            }
        }))
    }
}

/** A [Lazy] that reads anew on every ask and keeps nothing: what a released module's [DeferredTree] holds. */
private class Unkept<T>(private val read: () -> T) : Lazy<T> {
    override val value: T get() = read()
    override fun isInitialized(): Boolean = false
}

/**
 * What walking a module's imports for the ability impls they bring needs of it:
 * the impls it declares, by identity, and the modules it imports. A module
 * restored from its record answers without its tree being read.
 */
class ClosureInfo(
    /**
     * Each of the module's ability impls, by identity, with the name of the ability it implements (null for
     * none): what walking a closure for impls asks of every module — known without reading the impls.
     */
    val implNames: Map<Hash, String?>,
    private val implsOf: Lazy<Map<Hash, ParsedImplAbilityDecl>>,
    val dependencies: List<com.mezze.language.ast.ModulePath>,
) {
    constructor(impls: Map<Hash, ParsedImplAbilityDecl>, dependencies: List<com.mezze.language.ast.ModulePath>) :
        this(impls.mapValues { it.value.abilityName }, lazyOf(impls), dependencies)

    /** The impls themselves: read (for a restored module, from the store) when first asked for. */
    val impls: Map<Hash, ParsedImplAbilityDecl> get() = implsOf.value

    /** Whether [impls] has been read. */
    val implsRead: Boolean get() = implsOf.isInitialized()
}

data class ExportedItem(
    val name: String,
    val type: ExportedItemType,
    val mezzeType: MezzeType,
    val originalName: String,
    val visibility: ParsedVisibility = ParsedVisibility.PUBLIC,
    val contentHash: Hash  // Content hash for content-addressed lookup (REQUIRED)
)

enum class ExportedItemType {
    FUNCTION,
    TYPE,
    CONSTRUCTOR,
    ABILITY,
    EFFECT
}

data class ModuleDependency(
    val modulePath: String,
    val usePath: UsePath,
    val alias: String? = null
)

sealed class ModuleError(message: String) : Exception(message) {
    open val code: ErrorCode =
        ErrorCode.UNCATEGORIZED

    open val errorLoc: Loc? = null

    open val fixHints: List<FixHint> = emptyList()

    data class ModuleNotFound(
        val modulePath: String,
        val searchPaths: List<String>,
        val suggestion: String? = null,
    ) :
        ModuleError(
            "Module not found: $modulePath." +
                (if (suggestion != null) " Did you mean '$suggestion'?" else "") +
                " Searched in: ${searchPaths.joinToString(", ")}"
        ) {
        override val code = ErrorCode.M0801_MODULE_NOT_FOUND
    }

    data class CircularDependency(val cycle: List<String>) :
        ModuleError("Circular dependency detected: ${cycle.joinToString(" -> ")}") {
        override val code = ErrorCode.M0802_CIRCULAR_DEPENDENCY
    }

    /**
     * Where the parser said what ([loc], [detail], [parseCode], [parseHints]), when it did; [more]
     * are the module's other syntax errors, each as the parser said it.
     */
    data class ParseError(
        val modulePath: String,
        val error: String,
        val loc: Loc? = null,
        val detail: String? = null,
        val parseCode: ErrorCode = ErrorCode.UNCATEGORIZED,
        val parseHints: List<String> = emptyList(),
        val more: List<ParseError> = emptyList(),
    ) :
        ModuleError("Failed to parse module $modulePath: ${error.removePrefix("Parse error: ")}") {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
    }

    data class AmbiguousModule(val modulePath: String, val locations: List<String>) :
        ModuleError("Module '$modulePath' is ambiguous — it resolves to ${locations.size} sources: ${locations.joinToString("; ")}") {
        override val code = ErrorCode.M0805_AMBIGUOUS_MODULE
    }

    data class InternalModuleAccess(
        val fromModule: String,
        val toModule: String,
        val loc: Loc? = null
    ) : ModuleError(
        if (fromModule.isEmpty())
            "Cannot access internal module '$toModule' from outside its package"
        else
            "Module '$fromModule' cannot access internal module '$toModule'"
    ) {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        override val errorLoc get() = loc
    }

    data class ExportNotFound(
        val modulePath: String,
        val exportName: String,
        val loc: Loc? = null,
        val availableExports: List<String> = emptyList()
    ) : ModuleError(buildString {
        append("Export '$exportName' not found in module '$modulePath'")
        if (availableExports.isNotEmpty()) {
            append(". ")
            append(StringDistance.suggestOrList(exportName, availableExports, "exports"))
        }
    }) {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        override val errorLoc get() = loc
        // Did-you-mean: emit a Rename FixHint when an export close to
        // `exportName` exists — turns the typo into a one-click fix.
        override val fixHints
            get(): List<FixHint> {
                if (loc == null || availableExports.isEmpty()) return emptyList()
                val close = LevenshteinSuggest.closestN(exportName, availableExports, 3)
                return if (close.isNotEmpty())
                    listOf(FixHint.Rename(loc, close))
                else emptyList()
            }
    }

        data class PrivateExport(
        val modulePath: String,
        val exportName: String,
        val loc: Loc? = null
    ) : ModuleError("'$exportName' exists in module '$modulePath' but is not public. Add 'pub' to export it.") {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        override val errorLoc get() = loc
        // Surface an AddPub fix so the lightbulb can offer one-click cross-
        // module visibility change once we have a real cross-file edit.
        override val fixHints
            get(): List<FixHint> =
                if (loc != null)
                    listOf(FixHint.AddPub(loc, modulePath, exportName))
                else emptyList()
    }

    data class DeprecatedCoreModule(val modulePath: String, val suggestion: String) :
        ModuleError("Deprecated core module: $modulePath. $suggestion") {
        override val code = ErrorCode.M0801_MODULE_NOT_FOUND
    }
}

/**
 * A dependency's library entry file, from `[lib] path = "…"` in its `Mezze.toml`
 * — so `use <pkg>` maps to the package's public library module rather than
 * requiring the internal file name. Dependency-free line scan (callers in
 * :typechecker and :lsp can't see :cli's MezzeToml). Null if there is no `[lib]`
 * section. Shared by the resolver and the LSP's go-to-definition.
 */
fun depLibEntryFile(depDir: Path): Path? {
    val toml = depDir.resolve("Mezze.toml")
    if (!Files.exists(toml) || !Files.isRegularFile(toml)) return null
    var inLib = false
    for (raw in runCatching { Files.readAllLines(toml) }.getOrDefault(emptyList())) {
        val line = raw.trim()
        if (line.startsWith("[")) { inLib = line == "[lib]"; continue }
        if (inLib) {
            Regex("""^path\s*=\s*"([^"]+)"\s*$""").find(line)?.let {
                return depDir.resolve(it.groupValues[1])
            }
        }
    }
    return null
}

private fun findProjectRoot(startPath: Path = Paths.get(".")): Path {
    var current = startPath.toAbsolutePath()

    DebugLogger.debug(Category.ModuleResolver) { "Finding project root, starting from: $current" }

    for (i in 0..10) {
        val mezzeToml = current.resolve("Mezze.toml")
        if (Files.exists(mezzeToml) && Files.isRegularFile(mezzeToml)) {
            DebugLogger.debug(Category.ModuleResolver) { "Found project root (Mezze.toml): $current" }
            return current
        }

        val parent = current.parent
        if (parent == null || parent == current) break
        current = parent
    }

    DebugLogger.debug(Category.ModuleResolver) { "No Mezze.toml found, using fallback project root: ${startPath.toAbsolutePath()}" }
    return startPath.toAbsolutePath()
}

/**
 * The prefetch parse pool, in its own leaf holder.
 *
 * A shared, warm, bounded pool is the performant shape — the LSP runs many
 * checks and reuses these threads rather than paying for a cold pool each time.
 * But it must be created at RUN TIME, not at native-image build time: the wasm
 * image build passes `--initialize-at-build-time=com.mezze`, so an eagerly
 * initialised `val` here would run its initializer during image generation and
 * capture the live threads in the image heap ("Detected a started Thread…"),
 * which native-image refuses. `by lazy` builds the pool on first use (runtime);
 * the matching `--initialize-at-run-time` for THIS leaf (see wasm-build) defers
 * even its class init, so the guarantee doesn't rest on "nothing touched it".
 * Daemon threads with deep stacks: the recursive-descent parser needs the room.
 * The pool comes from [MezzeExecutors], so in the single-threaded WASM web image
 * (where a platform thread cannot be started) it is a same-thread executor and
 * every submitted parse runs inline.
 */
internal object ModuleParsePool {
    val executor: java.util.concurrent.ExecutorService by lazy {
        MezzeExecutors.newPool("module-parser", Runtime.getRuntime().availableProcessors(), 1L shl 28)
    }
}

/**
 * The pieces of ONE large file, parsed side by side. A pool of its own: a file is
 * parsed on a [ModuleParsePool] thread, and a piece handed to that same pool
 * would wait behind the files its threads are already parsing.
 */
internal object FilePiecePool {
    val executor: java.util.concurrent.ExecutorService by lazy {
        MezzeExecutors.newPool("file-piece-parser", Runtime.getRuntime().availableProcessors(), 1L shl 28)
    }

    /** One when the check was asked to use one thread, or there are no threads to start. */
    val parallelism: Int
        get() = if (!MezzeExecutors.platformThreadsAvailable || com.mezze.language.typechecker.module.ParallelModuleChecker.threads <= 1) 1
        else Runtime.getRuntime().availableProcessors()
}

class ModuleResolver(
    currentPath: Path = Paths.get("."),
    /**
     * Which view of the codebase this resolver reads and writes.
     *
     * Defaults to [World.DEFAULT] so a caller with no opinion keeps the
     * single-world behaviour the caches had before they were separable.
     *
     * Readable so a collaborator can verify it shares this resolver's world —
     * see ModuleTypeChecker's init block.
     */
    internal val world: World = World.DEFAULT,
) {
    private val projectRoot: Path = findProjectRoot(currentPath).also { com.mezze.language.parsedast.SourcePaths.register(it) }

    /** [file]'s name in what a build keeps ([sourceName]). */
    private fun nameOf(file: String): String = sourceName(file)

    /** The modules this resolver's project can import and what each exports: what an import diagnostic suggests from. */
    val catalog: com.mezze.language.typechecker.module.ModuleCatalog by lazy {
        com.mezze.language.typechecker.module.ModuleCatalog(projectRoot)
    }

    /** This project's file frontends (`[frontends]` in its `Mezze.toml`). */
    private val frontends by lazy { com.mezze.language.typechecker.macro.Frontends.of(projectRoot) }

    companion object {
        /** Each directory's project root (the nearest `Mezze.toml` above it, outside `.deps`), or none. */
        private val rootOfDir = java.util.concurrent.ConcurrentHashMap<Path, java.util.Optional<Path>>()

        /**
         * The name the file at [filePath] goes by in everything a build keeps
         * ([com.mezze.language.parsedast.SourcePaths]): relative to its project, a
         * dependency's as `package@version/…`; as given outside any project. A
         * [Module]'s `filePath` is where it is on disk; this is what its Locs say.
         */
        fun sourceName(filePath: String): String {
            if (filePath.isEmpty() || filePath.startsWith("<") || filePath == "built-in") return filePath
            val path = try { Paths.get(filePath).toAbsolutePath().normalize() } catch (_: Exception) { return filePath }
            val dir = path.parent ?: return filePath
            val root = rootOfDir.computeIfAbsent(dir) { java.util.Optional.ofNullable(com.mezze.language.parsedast.SourcePaths.projectRootOf(path)) }
            return com.mezze.language.parsedast.SourcePaths.name(path, root.orElse(null))
        }

        /** See [stdlibResourceFile]: each stdlib resource path's file, or none, for the life of the process. */
        private val stdlibResourceFiles = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Path>>()

        /**
         * Every `stdlib/std/…` resource the class path has, as its manifest lists them; null where it has no
         * manifest (and each path is probed). A miss probed the class path once for every project module.
         */
        private val stdlibResourceNames: Set<String>? by lazy {
            try {
                ModuleResolver::class.java.classLoader.getResourceAsStream("stdlib/MANIFEST.txt")?.bufferedReader()?.use { r ->
                    r.readLines().mapNotNullTo(HashSet()) { line ->
                        val at = line.indexOf("std/")
                        if (at < 0 || line.isBlank()) null else "stdlib/" + line.substring(at).trim()
                    }
                }?.takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        /**
         * One world's caches — the `(world, module)` key that replaced a bare path.
         *
         * Separable, not merely thread-safe: the maps were already synchronised, but
         * two views of a codebase that both contain `app::handler` collided on one
         * entry, so a speculative version had nowhere to live.
         */
        private class Caches {
            val modules = mutableMapOf<String, Module>()
            /**
             * The parse and type context each module's exports were last derived
             * from, by identity: a module is handed back the same pair by every
             * importer that finds it checked, and re-deriving its exports each time
             * converted every annotation in it once per import.
             */
            val exportsDerivedFrom = HashMap<String, Pair<ParsedModule, Map<String, MezzeType>?>>()
            /** Held for a whole stamping pass, which may stamp many modules at once. */
            val stampLock = Any()
            /**
             * The cached modules that are what stamping gives them in this check, for
             * good: stamped or restored in it, or found current by a question that ran
             * to its end. Unlike [current] it holds no answer still being worked out,
             * so a module in it is read without [stampLock] — by a module being
             * checked while others are still being stamped. Forgotten with [current].
             */
            val settled: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
            /** Held while a stdlib module is built from the snapshot and cached: one thread builds each. Taken inside [stampLock], never around it. */
            val snapshotLock = Any()
            /**
             * Which cached modules are known current, for the rest of this check.
             * Sources are read once per check, not once per import resolution;
             * anything that can change one (a new check, an invalidation, an
             * overlay) forgets this.
             */
            val current: MutableMap<String, Boolean> = java.util.concurrent.ConcurrentHashMap()
            /**
             * Each module's source as read in this check, by the root that resolved
             * it and its path. Sources are taken not to change while a check runs —
             * as [current] takes them — and every module was found, read and hashed
             * again by each importer's currency question.
             */
            val sources = java.util.concurrent.ConcurrentHashMap<Pair<Path, String>, java.util.Optional<Any>>()
            val lock = Any()
            /** Modules being restored from a record right now — held under [stampLock]; a restore reaching one again is a cycle. */
            val restoring = HashSet<String>()
            /** Modules found, in this check, to have no record that can be restored — forgotten with [current]. */
            val restoreFailed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
            /** The [epoch] whose records have been read and whose sources read ahead ([warmRecords]); 0 for none. */
            @Volatile var warmedEpoch: Long = 0
            /** Which view of the sources this is: a new one wherever [current] is forgotten. */
            @Volatile var epoch: Long = epochs.incrementAndGet()
            /** How many modules have been put in [modules] — held under [lock]; see [stampView]. */
            var puts: Long = 0
            /** The modules walked for impls, and each one's import closure, as of [closureEpoch]. */
            var implUniverse = com.mezze.language.typechecker.module.ImplUniverse()
            var closureEpoch: Long = 0
            /**
             * Project modules known, as of [trustedEpoch], to have the sources and records the last passing
             * check left, with every module they import ([trustUnchanged]): restored as recorded, not verified again.
             */
            @Volatile var trusted: Set<String> = emptySet()
            @Volatile var trustedEpoch: Long = -1
            /** Each trusted module's deep interface shape as that check left it, where it is known: see [trustedDeepShape]. */
            @Volatile var trustedDeep: Map<String, String> = emptyMap()
            /**
             * Whether trusted modules' closures are read from their rows: only while an edit check runs. The
             * program's check that may continue it plans what it checks from the modules restored, and a module
             * never restored is never checked there — nor are its warnings reported.
             */
            @Volatile var closuresByRow = false
            /** Trusted modules' closures, read from their rows rather than restored, in the [trustedEpoch] check. */
            val trustedClosures = java.util.concurrent.ConcurrentHashMap<String, ClosureInfo>()

            /**
             * Module source this world should read INSTEAD of the file on disk.
             *
             * The overlay that makes a speculative change possible: a world holding
             * `app::handler` here type-checks against that text while the file on
             * disk is untouched, and a world without it reads the file as always.
             * Entries may name a module with NO file yet — a changeset that adds one.
             */
            val sourceOverlay = mutableMapOf<String, String>()
        }

        /** Unique across worlds and clears, so an answer kept for one view of the sources never matches another.
         *  Declared before [defaultCaches]: a Caches takes its first epoch from it. */
        private val epochs = java.util.concurrent.atomic.AtomicLong()

        private val worlds = java.util.concurrent.ConcurrentHashMap<World, Caches>()

        // The default world's entry, held where asking for it does not box a
        // World for the map: almost every resolution asks for it, several times.
        // It is never forgotten (forgetWorld refuses), so it is the map's entry.
        private val defaultCaches: Caches = worlds.computeIfAbsent(World.DEFAULT) { Caches() }

        private fun caches(world: World): Caches =
            if (world == World.DEFAULT) defaultCaches else worlds.computeIfAbsent(world) { Caches() }

                @Volatile
        private var store: MezzeStore? = null

        @JvmStatic
        fun setStore(store: MezzeStore) {
            this.store = store
        }

        /** The store macro expansions are kept in across compiles, when there is one. */
        internal fun expansionStore(): MezzeStore? = store ?: cacheStore?.value

        /**
         * The store a command that reads nothing else from one keeps what it
         * derives across runs in — macro expansions, checked modules — opened
         * the first time one is read or kept. `mez check` sets it: opening a
         * store costs more than checking a small module, so a check that keeps
         * nothing never opens it.
         */
        @Volatile
        var cacheStore: Lazy<MezzeStore>? = null

        /**
         * The [cacheStore] this run creates, when it does: it held nothing when the run began, so a question
         * about what an earlier run kept is answered without waiting for it to open.
         */
        @Volatile
        var createdStore: Lazy<MezzeStore>? = null

        /**
         * Source files a command already knows for this check, by absolute
         * normalized path: each one's hash, and its text — read, or read when first
         * asked for ([KnownSource]). A module whose file is here is not read and
         * hashed again — `mez check` knows every file the last check read, to see
         * whether anything changed. Null for none.
         */
        @Volatile
        var preRead: Map<String, KnownSource>? = null

        /** Who is told, on this thread, of each module a stamping pass caches — see [stampEntry]. */
        private val stampedEarly = ThreadLocal<((String) -> Unit)?>()

        /** What a module importing [m] is stamped with ([StampRecord.token]); null for a module with no identity. */
        internal fun stampToken(m: Module): String? = m.stamp?.token ?: m.identity?.let { StampRecord.token(it) }

        /** Whether [cacheStore] is one this run creates. */
        internal val cacheStoreIsNew: Boolean get() = cacheStore.let { it != null && it === createdStore }

        /**
         * Which compiler wrote a [StampRecord]: one written under another tag is
         * not read. The CLI sets its binary's identity; a store is also wiped when
         * a different binary opens it, so this is the second guard, not the only one.
         */
        @Volatile
        @JvmStatic
        var compilerTag: String = ""

        /**
         * SHA-256 hex of source text — MUST match the scheme StorePopulator /
         * StoreParsedModuleCache.sha256Hex use to WRITE the parsed_modules /
         * typed_modules `source_hash` column. Previously this side computed a
         * '#'-prefixed, 16-byte-truncated SHA3-512 (MezzeHash.toString()), so the
         * persisted parse cache could NEVER be read back (every getParsedModule
         * lookup missed → cold starts always re-parsed). #317 sweep. Kept a private
         * mirror rather than importing store-sqlite's copy — typechecker depends on
         * the :store interface, not the :store-sqlite impl.
         */
        private fun sha256Hex(source: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            return java.util.HexFormat.of().formatHex(md.digest(source.toByteArray()))
        }

                private fun tryLoadParsedFromStore(modulePath: String, sourceHash: Hash): ParsedModule? {
            val s = store ?: return null
            return try {
                // SQLite is the wire boundary — unwrap Hash to hex String here.
                val blob = s.getParsedModule(modulePath, sourceHash.hex) ?: return null
                StoreSerialization.deserializeParsedModule(blob)
            } catch (e: Exception) {
                // A store another compiler wrote is wiped when this one opens it: a blob this build
                // cannot read is a fault. Parsed afresh, and said. (#308)
                InternalFailure.report("decoding the parsed module kept for $modulePath@${sourceHash.hex.take(8)}", e)
                null
            }
        }

                @JvmStatic
        fun readStdlibFile(path: String): String? {
            return try {
                val resourceStream = ModuleResolver::class.java.classLoader.getResourceAsStream(path)
                resourceStream?.bufferedReader()?.use { it.readText() }
            } catch (e: Exception) {
                // IOException reading from JAR resource — extremely rare, but
                // worth noting. Caller has fallback paths so don't throw. (#308)
                DebugLogger.debug(DebugLogger.Category.ModuleResolver) {
                    "[ModuleResolver] readStdlibFile($path) failed: " +
                    "${e.javaClass.simpleName}: ${e.message}"
                }
                null
            }
        }

                @JvmStatic
        @JvmOverloads
        fun clearCache(world: World = World.DEFAULT) {
            val c = caches(world)
            synchronized(c.lock) {
                // The stdlib stays. Its source cannot change while a process runs
                // (the same premise as `isCurrent` and `fromSnapshot`), so a clear
                // that dropped it only bought re-reading, re-parsing and re-stamping
                // every stdlib module the next check imports: measured at a third of
                // every test, which clears before each one (1087 call sites). A world
                // that overlays any stdlib module clears everything, as before.
                val keepStdlib = c.sourceOverlay.keys.none { ModulePathConventions.isStdlib(it) }
                fun drop(path: String) = !(keepStdlib && ModulePathConventions.isStdlib(path))
                c.modules.keys.removeIf(::drop)
                c.exportsDerivedFrom.keys.removeIf(::drop)
                c.current.keys.removeIf(::drop)
                c.settled.removeIf(::drop)
                c.restoreFailed.clear(); c.epoch = epochs.incrementAndGet()
                c.sources.keys.removeIf { drop(it.second) }
            }
        }

        /** True when [world] reads its own text for some stdlib module: its stdlib is not THE stdlib. */
        @JvmStatic
        fun hasStdlibOverlay(world: World): Boolean {
            val c = caches(world)
            synchronized(c.lock) { return c.sourceOverlay.keys.any { ModulePathConventions.isStdlib(it) } }
        }

        /**
         * The view of [world]'s sources the current check reads: it changes with
         * every new check, invalidation and overlay. An answer about a module that
         * holds only while the sources do is kept with it ([ModuleTypeChecker]'s
         * verdicts).
         */
        internal fun checkEpoch(world: World): Long = caches(world).epoch

        /**
         * For this check of [world]: [paths] are project modules whose sources are the ones the last passing
         * check read, and none of which imports, transitively, a module that changed since — what an edit check
         * knows of every module outside the upward closure of the edit. Each is restored from its record as
         * that check left it, and found current by its own source alone: the modules it was stamped against
         * are among them, unchanged, so verifying them again would only read the whole import closure.
         */
        internal fun trustUnchanged(world: World, paths: Set<String>, deep: Map<String, String> = emptyMap()) {
            val c = caches(world)
            c.trusted = paths
            c.trustedDeep = deep
            c.trustedClosures.clear()
            c.trustedEpoch = c.epoch
        }

        /** While [on], trusted modules' closures are read from their rows ([trustedClosure]): set for the length of an edit check. */
        internal fun closuresByRow(world: World, on: Boolean) {
            val c = caches(world)
            c.closuresByRow = on
            // What was walked by rows is not what the program's check, continuing this one, walks: it restores.
            if (!on) synchronized(c) { c.closureEpoch = 0 }
        }

        /** Whether [path] is settled in this check of [world]: stamped, restored or found current, and stamped again by nothing. */
        internal fun isSettled(world: World, path: String): Boolean = path in caches(world).settled

        /** Whether [path] is trusted in this check of [world]: see [trustUnchanged]. */
        internal fun isTrusted(world: World, path: String): Boolean {
            val c = caches(world)
            return c.trustedEpoch == c.epoch && path in c.trusted
        }

        /**
         * The deep interface shape of the trusted module [path] — its interface shape and those of everything
         * it imports, transitively, as one digest — as the last passing check found it; null when it is not
         * trusted or that is not known. Nothing it covers has changed since, so it is what working it out would
         * give, without the interface of every module of its import closure.
         */
        internal fun trustedDeepShape(world: World, path: String): String? {
            val c = caches(world)
            return if (c.trustedEpoch == c.epoch && path in c.trusted) c.trustedDeep[path] else null
        }

        /**
         * What [world]'s cached modules are as of now, as a value equal to an
         * earlier one exactly when no module has been put in or taken out since: an
         * answer worked out from their records (what each was stamped against) holds
         * while it is equal. Reading a restored module's tree does not change it.
         */
        internal fun stampView(world: World): Any {
            val c = caches(world)
            synchronized(c.lock) { return c.epoch to c.puts }
        }

        /**
         * A new top-level check starts: files may have changed since the last one,
         * so every module's currency is re-read once.
         */
        @JvmStatic
        @JvmOverloads
        fun beginCheck(world: World = World.DEFAULT) {
            val c = caches(world)
            synchronized(c.lock) { c.current.clear(); c.settled.clear(); c.sources.clear(); c.restoreFailed.clear(); c.epoch = epochs.incrementAndGet() }
        }

        /**
         * Make [world] read [source] for [modulePath] instead of the file on disk.
         *
         * Invalidates any cached module for that path in this world, because the
         * cache was built from different text. The default world accepts an overlay
         * too — nothing prevents it — but a caller wanting a change it can throw
         * away should use `World.fresh(...)`, which is the whole point.
         */
        @JvmStatic
        fun overlaySource(world: World, modulePath: String, source: String) {
            val c = caches(world)
            synchronized(c.lock) {
                c.sourceOverlay[modulePath] = source
                c.modules.remove(modulePath)
                c.exportsDerivedFrom.remove(modulePath)
                c.current.clear(); c.settled.clear(); c.sources.clear(); c.restoreFailed.clear(); c.epoch = epochs.incrementAndGet()
            }
        }

        /** What [world] reads for [modulePath], or null to read the file. */
        private fun overlayFor(world: World, modulePath: String): String? {
            val c = caches(world)
            synchronized(c.lock) { return c.sourceOverlay[modulePath] }
        }

        /** Remove every overlay in [world], so it reads the files again. */
        @JvmStatic
        fun clearOverlay(world: World) {
            val c = caches(world)
            synchronized(c.lock) {
                for (path in c.sourceOverlay.keys) {
                    c.modules.remove(path)
                    c.exportsDerivedFrom.remove(path)
                }
                c.sourceOverlay.clear()
                c.current.clear(); c.settled.clear(); c.sources.clear(); c.restoreFailed.clear(); c.epoch = epochs.incrementAndGet()
            }
        }

        /** The module paths [world] currently overlays. */
        @JvmStatic
        fun overlaidPaths(world: World): Set<String> {
            val c = caches(world)
            synchronized(c.lock) { return c.sourceOverlay.keys.toSet() }
        }

        /** Drop [world]'s caches entirely, so nothing is retained for it. */
        @JvmStatic
        fun forgetWorld(world: World) {
            require(world != World.DEFAULT) {
                "the default world cannot be forgotten — use clearCache() to empty it"
            }
            worlds.remove(world)
        }

                @JvmStatic
        @JvmOverloads
        fun invalidateModulePaths(modulePaths: Collection<String>, world: World = World.DEFAULT) {
            val c = caches(world)
            synchronized(c.lock) {
                for (path in modulePaths) {
                    c.modules.remove(path)
                    c.exportsDerivedFrom.remove(path)
                }
                c.current.clear(); c.settled.clear(); c.sources.clear(); c.restoreFailed.clear(); c.epoch = epochs.incrementAndGet()
            }
        }

                private fun stampLock(world: World): Any = caches(world).stampLock

                /** This check's currency answers — held under [stampLock]. */
                private fun currency(world: World): MutableMap<String, Boolean> = caches(world).current

        /** [modulePath] as cached, its tree read if it was restored from a record without one. */
        internal fun getFromCache(world: World, modulePath: String): Module? {
            val raw = peekFromCache(world, modulePath) ?: return null
            return if (raw.deferred == null) raw else materialize(world, modulePath, raw)
        }

        /** [modulePath] as cached, a restored module's tree left unread: for what only its record answers. */
        /** Whether [modulePath], as this process last read it, has syntax errors ([Module.syntaxErrors]). */
        @JvmStatic
        @JvmOverloads
        fun hasSyntaxErrors(modulePath: String, world: World = World.DEFAULT): Boolean =
            peekFromCache(world, modulePath)?.syntaxErrors != null

        internal fun peekFromCache(world: World, modulePath: String): Module? {
            val c = caches(world)
            synchronized(c.lock) { return c.modules[modulePath] }
        }

        /** Every cached module, restored ones read. */
        private fun materializedModules(world: World): List<Pair<String, Module>> {
            val c = caches(world)
            val raw = synchronized(c.lock) { c.modules.toMap() }
            return raw.map { (path, m) -> path to if (m.deferred == null) m else materialize(world, path, m) }
        }

        /**
         * Read the tree of a module restored from a record, once: the module as
         * stamping would have built it. Read outside the cache's lock — decoding
         * takes a while — and put back only if nothing replaced it meanwhile.
         */
        private fun materialize(world: World, modulePath: String, raw: Module): Module {
            val tree = raw.deferred!!.tree.value
            if (!ModulePathConventions.isStdlib(modulePath)) ResolverStats.treesRead.add(modulePath)
            val full = raw.copy(
                exports = extractExportsFromParsedModule(tree, modulePath),
                dependencies = extractDependenciesFromParsedModule(tree),
                index = ProgramIndex.build(tree),
                parsedModule = tree,
                source = tree,
                deferred = null,
            )
            // A module let go after its check is read for this caller alone: holding its tree again is what letting it go undid.
            if (raw.released != null) return full.copy(exports = raw.exports, dependencies = raw.dependencies)
            val c = caches(world)
            synchronized(c.lock) {
                val now = c.modules[modulePath]
                if (now === raw) c.modules[modulePath] = full else if (now != null && now.deferred == null) return now
            }
            return full
        }

        /**
         * Let go of [modulePath]'s trees, source and index: it is checked, and what it was stamped as
         * is in the store ([StampRecords]), from which [tree] reads it back if anything asks. Its
         * exports and dependencies stay as they are. What imports it from now on is handed the module
         * without a tree ([ModuleLoader]); a caller that wants the tree decodes its own copy.
         * Not for a module in an import cycle, one that re-exports, or one with no stamp: those keep theirs.
         */
        /**
         * [modulePath]'s declarations as a module importing it is stamped against them: its parsed
         * module — or, for one let go after its check, the declarations its slim index keeps (its
         * types, abilities, effects, performers and impls; its lets without bodies), its tree unread.
         */
        internal fun declarationsOf(world: World, modulePath: String): ParsedModule? {
            val raw = peekFromCache(world, modulePath) ?: return null
            val released = raw.released ?: return getFromCache(world, modulePath)?.parsedModule
            val ix = released.index
            return ParsedModule(modulePath, ix.typeDeclarations.values + ix.abilityDeclarations.values + ix.effectDeclarations.values +
                ix.performersByName.values + ix.abilityImplsByHash.values + ix.letBindings.values)
        }

        /** [release] [modulePath], its tree read back from its stamp record if anything asks; nothing when it has none. */
        internal fun releaseKept(world: World, modulePath: String) {
            val rec = StampRecords.load(modulePath) ?: return
            // Only the record this module was stamped as: one from before would read back another tree.
            if (peekFromCache(world, modulePath)?.sourceHash?.hex != rec.sourceHash) return
            val key = rec.treeKey
            release(world, modulePath) { StampRecords.loadTree(modulePath, key) }
        }

        internal fun release(world: World, modulePath: String, tree: () -> ParsedModule) {
            val c = caches(world)
            synchronized(c.lock) {
                val m = c.modules[modulePath] ?: return
                if (m.released != null || m.deferred != null || m.stamp == null || m.groupSources.isNotEmpty()) return
                val source = m.source ?: return
                if (source.decls.any { it is com.mezze.language.parsedast.ParsedPubUseDecl }) return
                val closure = ClosureInfo(m.index.abilityImplsByHash, m.dependencies.map { ModulePath.parse(it.modulePath) })
                c.modules[modulePath] = m.copy(
                    index = ProgramIndex.EMPTY, parsedModule = null, source = null,
                    deferred = DeferredTree(Unkept(tree), lazyOf(closure)),
                    released = ReleasedTree(tree, reexports = false, index = ReleasedTree.slimIndex(m.parsedModule ?: source)),
                )
                c.exportsDerivedFrom.remove(modulePath)
            }
            ResolverStats.released.add(modulePath)
        }

                @JvmStatic
        @JvmOverloads
        fun snapshot(world: World = World.DEFAULT): Map<String, Module> = materializedModules(world).toMap()

        /**
         * Every cached module without reading any tree: what only a module's own
         * fields answer (its file, what it was stamped against) is there; its
         * exports, index and trees may not be.
         */
        internal fun snapshotUnread(world: World): Map<String, Module> {
            val c = caches(world)
            return synchronized(c.lock) { c.modules.toMap() }
        }

        /**
         * Each project module [world] has loaded, by module path: its file, and the
         * modules it was stamped against (what it imports) — no tree read. What a
         * watcher asks (which module a saved file is, what imports it), answered
         * without bringing every module's tree into the heap as [snapshot] does.
         */
        @JvmStatic
        @JvmOverloads
        fun projectModuleFiles(world: World = World.DEFAULT): Map<String, Pair<String, Set<String>>> =
            snapshotUnread(world).filterKeys { !ModulePathConventions.isStdlib(it) }
                .mapValues { (_, m) -> m.filePath to m.stampedAgainst.keys.filterTo(HashSet()) { !ModulePathConventions.isStdlib(it) } }

        /** The files of every project module [world] has loaded — read from the record or not. */
        @JvmStatic
        @JvmOverloads
        fun loadedFiles(world: World = World.DEFAULT): List<String> =
            snapshotUnread(world).filterKeys { !ModulePathConventions.isStdlib(it) }.values.map { it.filePath }

        /**
         * The file of every project module [world] has loaded, with the SHA-256 hex of the text it was
         * loaded from (null where the module carries none). What `mez build` records to tell, next time,
         * whether any source it compiled is different now.
         */
        @JvmStatic
        @JvmOverloads
        fun loadedSources(world: World = World.DEFAULT): List<Pair<String, String?>> =
            snapshotUnread(world).filterKeys { !ModulePathConventions.isStdlib(it) }.values.map { it.filePath to it.sourceHash?.hex }

                internal fun putInCache(world: World, modulePath: String, module: Module) {
            val c = caches(world)
            synchronized(c.lock) {
                c.puts++
                c.modules[modulePath] = module
            }
        }

                        @JvmStatic
        @JvmOverloads
        /** Every cached module as STAMPED ([Module.source]), with its file and source hash. */
        fun getAllStampedSources(world: World = World.DEFAULT): List<StampedModule> {
            return materializedModules(world).mapNotNull { (key, m) ->
                m.source?.let { StampedModule(key, m.filePath, m.sourceHash, it) }
            }
        }

        /** [modulePath]'s parsed module, its tree read back if it was let go; no other module's is read. */
        @JvmStatic
        @JvmOverloads
        fun parsedModuleOf(modulePath: String, world: World = World.DEFAULT): ParsedModule? = getFromCache(world, modulePath)?.parsedModule

        fun getAllParsedModules(world: World = World.DEFAULT): Map<String, ParsedModule> {
            return materializedModules(world).mapNotNull { (key, module) ->
                module.parsedModule?.let { key to it }
            }.toMap()
        }

                @JvmStatic
        @JvmOverloads
        fun isModuleStale(modulePath: String, sourceContent: String, world: World = World.DEFAULT): Boolean {
            val cachedModule = peekFromCache(world, modulePath) ?: return true  // Not cached = stale
            val cachedHash = cachedModule.sourceHash ?: return true     // No hash = stale
            val currentHash = Hash(sha256Hex(sourceContent))
            return cachedHash != currentHash
        }

                        @JvmStatic
        @JvmOverloads
        fun lookupTypeDeclaration(typeName: String, world: World = World.DEFAULT): ParsedTypeDecl? {
            // In cache order, reading a restored module's tree only when the search reaches it.
            for ((path, raw) in snapshotUnread(world)) {
                // A restored module whose declarations name no such type has none in
                // its tree either: it is passed over without reading the tree.
                if (raw.deferred != null && raw.declTable?.containsKey("type:$typeName") == false) continue
                val module = if (raw.deferred == null) raw else materialize(world, path, raw)
                val typeDecl = module.index.typeDeclarations[typeName]
                if (typeDecl != null) {
                    return typeDecl
                }
            }
            return null
        }

                @JvmStatic
        fun create(): ModuleResolver {
            return ModuleResolver()
        }

    private fun extractExportsFromParsedModule(
        module: ParsedModule,
        modulePath: String? = null,
        typeContext: Map<String, MezzeType>? = null
    ): Map<String, ExportedItem> {
        val exports = mutableMapOf<String, ExportedItem>()
        val file = module.path

        for (decl in module.decls) {
            when (decl) {

                is ParsedLetDecl -> {
                    if (decl.visibility != Visibility.PUBLIC) continue
                    if (!decl.isSimpleBinding) continue
                    val name = decl.variableName

                    val fromContext = typeContext?.get(name)
                    val fromAnnotation = decl.typeAnnotation
                        ?.let { TypeAnnotationConverter.convert(it) }
                    // #213: the solver-inferred `fromContext` type does NOT carry the
                    // written `with Ord 'a` ability constraints, so exporting it drops
                    // them — importers then see a constraint-free scheme and accept
                    // `SortedSet Color` (no `Ord Color` obligation) → runtime crash.
                    // When the annotation declares ability constraints, that annotation
                    // is the authoritative signature (its type-vars are self-consistent),
                    // so export the annotation-derived type instead of the inferred one.
                    val annotationHasAbilityConstraints =
                        (fromAnnotation as? MezzeType.FunctionType)
                            ?.abilityConstraints?.isNotEmpty() == true
                    val mezzeType: MezzeType =
                        if (annotationHasAbilityConstraints) fromAnnotation!!
                        else fromContext
                            ?: fromAnnotation
                            ?: MezzeType.VarType(TypeVar.fresh())
                    val contentHash = decl.identity

                    exports[name] = ExportedItem(
                        name = name,
                        type = ExportedItemType.FUNCTION,
                        mezzeType = mezzeType,
                        originalName = name,
                        contentHash = contentHash
                    )
                }

                is ParsedTypeDecl -> {
                    if (decl.visibility != Visibility.PUBLIC) continue
                    val contentHash = decl.identity
                    val fromContext = typeContext?.get(decl.name)
                    val typeMezzeType = fromContext ?: MezzeType.VarType(TypeVar.fresh())

                    exports[decl.name] = ExportedItem(
                        name = decl.name,
                        type = ExportedItemType.TYPE,
                        mezzeType = typeMezzeType,
                        originalName = decl.name,
                        contentHash = contentHash
                    )

                    if (decl.definition is ParsedVariantDef) {
                        for (ctor in (decl.definition as ParsedVariantDef).constructors) {
                            exports[ctor.name] = ExportedItem(
                                name = ctor.name,
                                type = ExportedItemType.CONSTRUCTOR,
                                mezzeType = MezzeType.VarType(TypeVar.fresh()),
                                originalName = ctor.name,
                                contentHash = contentHash
                            )
                        }
                    }
                }

                is ParsedEffectDecl -> {
                    val contentHash = decl.identity
                    val fromContext = typeContext?.get(decl.name)
                    val mezzeType = fromContext ?: MezzeType.VarType(TypeVar.fresh())

                    exports[decl.name] = ExportedItem(
                        name = decl.name,
                        type = ExportedItemType.EFFECT,
                        mezzeType = mezzeType,
                        originalName = decl.name,
                        contentHash = contentHash
                    )

                    // Effect operations are NOT exported as standalone functions.
                    // They are only callable through their effect: `Environment.process_args {}`.
                    // Importing `process_args` standalone was a footgun — the call
                    // didn't go through ability-method dispatch and crashed at runtime.
                }

                is ParsedAbilityDecl -> {
                    val contentHash = decl.identity
                    val fromContext = typeContext?.get(decl.name)
                    val abilityMezzeType = fromContext ?: MezzeType.VarType(TypeVar.fresh())

                    exports[decl.name] = ExportedItem(
                        name = decl.name,
                        type = ExportedItemType.ABILITY,
                        mezzeType = abilityMezzeType,
                        originalName = decl.name,
                        contentHash = contentHash
                    )
                }

                is ParsedPerformerDecl -> {
                    val contentHash = decl.identity
                    val existingExport = exports[decl.performerName]
                    // Don't overwrite a TYPE export with a HANDLER export
                    if (existingExport?.type != ExportedItemType.TYPE) {
                        val fromContext = typeContext?.get(decl.performerName)
                        val performerMezzeType = fromContext ?: MezzeType.VarType(TypeVar.fresh())

                        exports[decl.performerName] = ExportedItem(
                            name = decl.performerName,
                            type = ExportedItemType.FUNCTION, // handlers are treated as values
                            mezzeType = performerMezzeType,
                            originalName = decl.performerName,
                            contentHash = contentHash
                        )
                    }
                }

                // Ability impls imported via ProgramIndex.abilityImplsByHash, not exports map
                is ParsedImplAbilityDecl -> {}

                is ParsedPubUseDecl -> {
                    // Re-exported items are not surfaced into this exports map, so a
                    // glob `use mid` can't see what `mid` re-exports. The consumer-side
                    // resolver (ImportResolver.resolvePubUseReexport) handles only
                    // selective imports of re-exported *functions*; types/abilities/
                    // effects/impls stay invisible downstream. Tracked as task #275.
                }

                else -> {}
            }
        }

        return exports
    }

    private fun extractDependenciesFromParsedModule(module: ParsedModule): List<ModuleDependency> =
        buildList {
            for (decl in module.decls) {
                val (path, alias) = when (decl) {
                    is ParsedUseDecl -> decl.path to decl.alias
                    is ParsedPubUseDecl -> decl.path to decl.alias
                    else -> continue
                }
                val corePath = parsedUsePathToCore(path)
                add(ModuleDependency(
                    modulePath = pathToString(corePath),
                    usePath = corePath,
                    alias = alias
                ))
            }
        }

    private fun pathToString(path: UsePath): String = when (path) {
        is ModulePath -> path.fullPath
        is SelectivePath -> ModulePath(path.module).fullPath
    }

        /** The modules every non-stdlib module sees implicitly, from `_prelude.mz`. */
        private val PRELUDE_MODULES: List<List<String>> by lazy {
            val source = readStdlibFile("stdlib/std/_prelude.mz") ?: readStdlibFile("std/_prelude.mz")
                ?: error("Compiler internal error: stdlib/std/_prelude.mz not found on the classpath")
            MezzeParser().parseParsedModule(source, file = "<prelude>").decls
                .filterIsInstance<ParsedUseDecl>()
                .map { ModuleIdentity.segments(it.path) }
        }

        /**
         * The module path of the module read from [file] (`src/price.mz` → `price`), in any world, or null when no
         * module loaded from it: what a diagnostic names a declaration's module by, its file being only where it is.
         */
        fun modulePathOfFile(file: String): String? {
            val f = file.replace('\\', '/')
            if (f.isEmpty() || f.startsWith("<")) return null
            for (c in worlds.values) {
                val raw = synchronized(c.lock) { c.modules.toMap() }
                for ((path, m) in raw) {
                    val p = m.filePath.replace('\\', '/')
                    if (p.isEmpty()) continue
                    if (p == f || p.endsWith("/$f") || f.endsWith("/$p")) return path
                }
            }
            return null
        }

        /** Whether [modulePath] (`std::abilities::compare`) is one the prelude brings into every module. */
        internal fun isPreludeModule(modulePath: String): Boolean = PRELUDE_MODULES.any { it.joinToString("::") == modulePath }
    }

    
    // Only skip modules where ALL functionality is built-in and there's no stdlib wrapper.
    // Collection modules with stdlib wrappers (map.mz, set.mz) are NOT skipped.
    

        private fun checkForDeprecatedCoreModule(modulePath: String) {
        
        deprecatedModules[modulePath]?.let { suggestion ->
            // Reviewed in #380 and intentionally retained: `mezze.migration.strict`
            // still gates a live behaviour — turning an import of a now-built-in core
            // module into a hard DeprecatedCoreModule error (off by default; warn-only
            // otherwise). The dead empty `mezze.migration.warnings` branch was removed.
            if (System.getProperty("mezze.migration.strict", "false") == "true") {
                throw ModuleError.DeprecatedCoreModule(modulePath, suggestion)
            }
        }
    }

        fun resolveModule(path: ModulePath, fromModule: ModulePath? = null): Module {
        return resolveModuleInternal(path.fullPath, fromModule?.fullPath)
    }

        fun resolveModule(modulePath: String, fromModule: String? = null): Module {
        return resolveModuleInternal(modulePath, fromModule)
    }

    /** The modules this view of the sources has walked for impls: see [com.mezze.language.typechecker.module.ImplClosure]. */
    internal fun implUniverse(): com.mezze.language.typechecker.module.ImplUniverse {
        val c = caches(world)
        val epoch = c.epoch
        synchronized(c) {
            if (c.closureEpoch != epoch) { c.implUniverse = com.mezze.language.typechecker.module.ImplUniverse(); c.closureEpoch = epoch }
            return c.implUniverse
        }
    }

    /**
     * What a walk over [modulePath]'s imports needs of it — see [ClosureInfo] — or
     * null for a module that cannot be loaded. Reads no tree of a restored module.
     */
    fun closureInfo(modulePath: String): ClosureInfo? {
        if (caches(world).closuresByRow && trusted(modulePath) && peekFromCache(world, modulePath) == null) trustedClosure(modulePath)?.let { return it }
        val m = try { resolveUnread(modulePath) } catch (_: ModuleError) { return null }
        m.deferred?.let { return it.closure.value }
        return ClosureInfo(m.index.abilityImplsByHash, m.dependencies.map { ModulePath.parse(it.modulePath) })
    }

    /**
     * A trusted module's ([trustUnchanged]) closure, from its row ([StampRecords.closures]) — read with every
     * other module's in one query — rather than by restoring it: what it imports and its impls' abilities are
     * what the last passing check stamped, when the row is of the source it has now. Null where the row cannot
     * say: the module is restored, as any other.
     */
    private fun trustedClosure(modulePath: String): ClosureInfo? {
        val c = caches(world)
        c.trustedClosures[modulePath]?.let { return it }
        if (!recordsOn() || overlayFor(world, modulePath) != null) return null
        val row = StampRecords.closures(c.epoch)[modulePath] ?: return null
        if (row.compiler != compilerTag) return null
        val src = readSource(modulePath) ?: return null
        if (row.sourceHash != src.hash.hex || row.filePath != nameOf(src.filePath)) return null
        val info = ClosureInfo(row.impls.associate { (k, n) -> Hash(k) to n }, lazy {
            ResolverStats.implsRead.add(modulePath)
            StampRecords.loadImpls(modulePath, row.treeKey)
        }, row.dependencies.map { ModulePath.parse(it) })
        return c.trustedClosures.putIfAbsent(modulePath, info) ?: info
    }

    /** [modulePath] stamped or restored, and current, its tree unread if it was restored — see [resolveUnread]. */
    internal fun resolveStamped(modulePath: String): Module = resolveUnread(modulePath)

    /** Start decoding, beside this thread, each of the stdlib modules [paths] that the snapshot holds and nothing has read. */
    internal fun decodeAhead(paths: Collection<String>) {
        val decodes = SnapshotReadAhead()
        for (p in paths) decodes.start(p)
    }

    /**
     * Start reading and decoding, beside this thread, the records of [paths]: a
     * caller that knows which modules it is about to ask for, where the records
     * are read one at a time ([StampRecords.readOneByOne]). Only what asking for
     * each would read is read; nothing waits for it.
     */
    internal fun recordsAhead(paths: Collection<String>) {
        if (!recordsOn() || !MezzeExecutors.platformThreadsAvailable) return
        for (p in paths) if (overlayFor(world, p) == null) ModuleParsePool.executor.execute {
            // Whatever goes wrong goes wrong again where the module is asked for, and is reported there.
            // (Its impls are not: a walk for impls reads their names from the record, and few of the impls.)
            try { StampRecords.load(p)?.token } catch (_: Throwable) { }
        }
    }

    /**
     * The modules [modulePath]'s source names as imports now, with those every
     * module is given — what stamping it would ask about — read from its source
     * and nothing else: no module is loaded or stamped. Null when it has no
     * source here. Its parse is kept for the stamping pass that asks for it.
     */
    /** Whether [modulePath] names a module with a source, here: false for none (an imported item's name, say). A path that cannot be decided is taken as one. */
    internal fun hasSource(modulePath: String): Boolean = try {
        readSource(modulePath) != null
    } catch (_: Exception) {
        true
    }

    internal fun importsNow(modulePath: String): List<String>? {
        val src = readSource(modulePath) ?: return null
        if (resolverFor(src.filePath) !== this) return null
        val parsed = prefetched[modulePath]?.parsed
            ?: PhaseTiming.phase(modulePath, "parse") { parse(src) }.also { prefetched.putIfAbsent(modulePath, Raw(src, it, this)) }
        return dependencyPaths(parsed, modulePath)
    }

    private fun resolveModuleInternal(modulePath: String, fromModule: String? = null): Module =
            resolveUnread(modulePath, fromModule).let { if (it.deferred == null || it.released != null) it else getFromCache(world, modulePath) ?: it }

    /**
     * [modulePath], stamped or restored and current — without reading the tree of
     * one that was restored: for a caller that needs only what its record holds.
     */
    private fun resolveUnread(modulePath: String, fromModule: String? = null): Module {
        if (modulePath in coreTypeModules) {
            return createEmptyModule(modulePath, "Core module skipped - types are now built-in")
        }
        checkForDeprecatedCoreModule(modulePath)

        // A module this check has stamped, restored or found current for good is read as it
        // is cached: no pass will stamp it again, and one running now is not waited for —
        // modules are checked while others are still being stamped.
        val c = caches(world)
        if (modulePath in c.settled) peekFromCache(world, modulePath)?.let { return it }
        fromSnapshot(modulePath)?.let { return it }
        // Nothing to read is no module, whatever is being stamped.
        if (c.current[modulePath] != true && readSource(modulePath) == null) throw notFound(modulePath)

        // One stamping pass at a time per world: a pass stamps whole groups of
        // modules, so per-module locks could not keep two passes apart.
        synchronized(stampLock(world)) {
            // Already found current in this check: no file to read again. Every
            // import of every module comes through here, and reading and hashing
            // the source each time made checking modules in parallel wait on it.
            if (currency(world)[modulePath] == true) peekFromCache(world, modulePath)?.let { c.settled.add(modulePath); return it }
            readSource(modulePath) ?: throw notFound(modulePath)
            (peekFromCache(world, modulePath) ?: restore(modulePath, currency(world)))?.let { cached ->
                if (isCurrent(modulePath, currency(world))) { c.settled.add(modulePath); return cached }
                DebugLogger.debug(Category.ModuleResolver) {
                    "$modulePath or something it was stamped against changed; re-stamping"
                }
            }
            stampFrom(modulePath)
            return peekFromCache(world, modulePath)
                ?: error("internal: stamping $modulePath did not cache it")
        }
    }

    private fun notFound(modulePath: String) = ModuleError.ModuleNotFound(
        modulePath,
        getSearchPaths(modulePath),
        suggestion = suggestModulePath(modulePath),
    )

    /**
     * A stdlib module as the precompiled snapshot carries it, stamped, put in the
     * cache — or null when it is not stdlib, is overlaid, or is not in the
     * snapshot. Stdlib source cannot change while a process runs, and these are
     * the stamps the precompiled checked modules were checked against, so the
     * checker finds them current and checked.
     */
    private fun fromSnapshot(modulePath: String): Module? {
        if (!ModulePathConventions.isStdlib(modulePath) || overlayFor(world, modulePath) != null) return null
        // Precompiling the stdlib reads its source: the snapshot on the class
        // path then is the PREVIOUS build's, and stamps from it would be stale.
        if (System.getProperty("mezze.stdlib.force-recompile") == "1") return null
        peekFromCache(world, modulePath)?.let { return it }
        // Asked for by a stamping pass and by modules being checked beside it: one of them builds it.
        synchronized(caches(world).snapshotLock) {
            peekFromCache(world, modulePath)?.let { return it }
            val s = PhaseTiming.phase(modulePath, "snapshot-decode") { StdlibSnapshotData.stamped }[modulePath] ?: return null
            // #3b: the snapshot stores each stdlib module as RE-PARSED FROM SOURCE, so
            // an impl of an IMPORTED ability is still a performer (the parser post-pass
            // reclassifies only LOCAL abilities). Reclassify them here — exactly as
            // ContextBuilder does once imports are known — using the whole stdlib's
            // ability/effect names, so `std::codec::query`'s `impl EncodeRecord for
            // QueryC` (and its 12 siblings) land in the ability-impl index and
            // `Encode QueryC` derives through `with_query`. contentHash is preserved,
            // so the module's identity/fingerprint is unchanged.
            val module = ImplClassifier.reclassifyImportedAbilityImpls(
                s.module, allStdlibAbilityNames, allStdlibEffectNames,
            )
            StdlibIdentities.register(module)
            return PhaseTiming.phase(modulePath, "snapshot-module") { Module(
                path = ModulePath.parse(modulePath),
                filePath = s.filePath,
                exports = extractExportsFromParsedModule(module, modulePath),
                dependencies = extractDependenciesFromParsedModule(module),
                sourceHash = s.sourceHash,
                index = ProgramIndex.build(module),
                parsedModule = module,
                source = module,
                identity = ModuleIdentity.fingerprint(module),
            ) }.also { putInCache(world, modulePath, it) }
        }
    }

    /** [modulePath]'s text as this check reads it — the file, or this world's overlay; null when there is none. */
    internal fun sourceTextOf(modulePath: String): String? = readSource(modulePath)?.text

    /** A module's text, wherever it comes from. */
    private class Source(val modulePath: String, val filePath: String, private val read: () -> String, val hash: Hash) {
        constructor(modulePath: String, filePath: String, text: String, hash: Hash) : this(modulePath, filePath, { text }, hash)

        /** The text: for a file known ahead ([preRead]), read only when asked for. */
        val text: String get() = read()
    }

    /** Read [modulePath] without loading anything, or null when there is nothing to read. */
    private fun readSource(modulePath: String): Source? {
        val sources = caches(world).sources
        val key = projectRoot to modulePath
        sources[key]?.let { return it.orElse(null) as Source? }
        // Read outside the map: not computeIfAbsent, whose lock on the entry would
        // be held while reading takes the world's lock — which a new check holds
        // while it clears this map. Two checks in one world deadlocked on that.
        val read: java.util.Optional<Any> = java.util.Optional.ofNullable(readSourceNow(modulePath))
        return (sources.putIfAbsent(key, read) ?: read).orElse(null) as Source?
    }

    private fun readSourceNow(modulePath: String): Source? {
        // The overlay is consulted BEFORE the file is resolved, not after it is
        // read: a changeset that ADDS a module has no file to find.
        val overlaid = overlayFor(world, modulePath)
        // Real resolution is STRICT: a path that resolves to more than one source
        // is an ambiguity error, never a silent first-match (probing elsewhere
        // stays lenient). An overlaid module is an in-memory changeset edit, not a
        // filesystem lookup, so it is exempt.
        val resolvedFile = resolveModuleFile(modulePath, strict = overlaid == null)
        if (resolvedFile == null && overlaid == null) return null
        // An overlaid module with no file still needs a path: it names where the
        // module WOULD live, so diagnostics and FunctionIR.sourceFile point
        // somewhere a reader recognises rather than at a synthetic blank.
        val filePath = resolvedFile
            ?: Paths.get(projectRoot.toString(), "src", modulePath.replace("::", "/") + ".mz")
        if (overlaid == null) preRead?.get(filePath.toAbsolutePath().normalize().toString())?.let { known ->
            return Source(modulePath, filePath.toString(), { known.text }, Hash(known.hash))
        }
        val text = overlaid ?: Files.readString(filePath)
        return Source(modulePath, filePath.toString(), text, Hash(sha256Hex(text)))
    }

    private fun parse(src: Source): ParsedModule = try {
        if (!ModulePathConventions.isStdlib(src.modulePath)) ResolverStats.parsed.add(src.modulePath)
        // A file a frontend reads is one call to it; the expander does the rest.
        frontends.forFile(src.filePath)?.let { com.mezze.language.typechecker.macro.Frontends.module(nameOf(src.filePath), src.text, it) }
            // Never the stdlib: what the store holds for it is the type checker's
            // RESOLVED module (impls of imported abilities already converted), and
            // stamping that gives a different identity from stamping the source —
            // so every precompiled stdlib module missed the checker's cache and
            // was checked again, in every process.
            ?: (if (ModulePathConventions.isStdlib(src.modulePath)) null else tryLoadParsedFromStore(src.modulePath, src.hash))
            // The parse cache is the store too (StoreParsedModuleCache): same rule.
            ?: (if (ModulePathConventions.isStdlib(src.modulePath)) null else ParsedModuleCacheHolder.get(src.filePath, src.hash.hex))
            // A large file is split at its declarations and the pieces parsed at once;
            // the result, and every error, is the sequential parse's.
            ?: MezzeParser().parseParsedModuleParallel(src.text, file = nameOf(src.filePath), executor = FilePiecePool.executor, parallelism = FilePiecePool.parallelism)
    } catch (e: ParseException) {
        fun locOf(e: ParseException) =
            Loc(nameOf(src.filePath), e.line, e.column, e.line, e.column + maxOf(1, e.length) - 1).takeIf { e.line > 0 }
        fun of(e: ParseException) = ModuleError.ParseError(
            src.modulePath, e.message ?: "Unknown parse error",
            loc = locOf(e),
            detail = e.errorMessage, parseCode = e.code, parseHints = e.hints,
        )
        // A file that does not parse is read again, recovering, for every one of its syntax errors:
        // the throwing parse stops at the first. Only a file that failed pays for it.
        val recovered = runCatching { MezzeParser().parseWithRecovery(src.text, file = nameOf(src.filePath)) }.getOrNull()
            ?.takeIf { it.errors.isNotEmpty() }
        val all = recovered?.errors ?: listOf(e)
        val error = of(all.first()).copy(more = all.drop(1).map { of(it) })
        if (recovered == null || frontends.forFile(src.filePath) != null) throw error
        // The module is what parsed, less what names what did not: an importer gets the rest, and
        // is told of these errors where it imports it ([Module.syntaxErrors]).
        val dropped = recovered.dependsOnBroken.toHashSet()
        val unavailable = recovered.unavailable.mapValues { (_, u) ->
            com.mezze.language.typechecker.module.Unparsed(locOf(u.error), u.dependsOn)
        }
        brokenParses[src.filePath] = src.hash to SyntaxErrors(error, unavailable)
        val module = recovered.module
        if (dropped.isEmpty()) module else module.copy(decls = module.decls.filter { it.loc !in dropped })
    } catch (e: Exception) {
        throw ModuleError.ParseError(
            src.modulePath,
            "Could not parse this module: " + (e.message ?: e::class.simpleName
                ?: "a failure that carried neither a message nor a type") +
                ". Re-run with --verbose for the full stack trace.",
        )
    }

    /**
     * [path] as already known — cached, in the stdlib snapshot, or restored from
     * its [StampRecord] — whether or not it is current.
     */
    private fun known(path: String, memo: MutableMap<String, Boolean>): Module? =
        peekFromCache(world, path) ?: fromSnapshot(path) ?: restore(path, memo)

    /** What a [StampRecord] names a module by: its fingerprint, and what importers are stamped with. */
    private fun tokenOf(m: Module): String? = stampToken(m)

    /** Whether this world reads and writes stamp records at all. */
    private fun recordsOn(): Boolean = world == World.DEFAULT && cacheStore != null

    /**
     * Put the module [modulePath] — and the modules stamped with it — in the cache
     * from their records, when stamping them now would read what those were
     * stamped from: the same source, the same sources for the rest of the group,
     * and every module stamped against still having the token it had. A module
     * stamped against that is itself changed is stamped here, bottom-up, so one
     * whose changed import came out the same is still restored. Null when it
     * cannot be: the caller stamps it as before.
     */
    private fun restore(modulePath: String, memo: MutableMap<String, Boolean>): Module? {
        val c = caches(world)
        if (modulePath in c.restoreFailed) return null
        val restored = PhaseTiming.phase(modulePath, "restore") { restoreNow(modulePath, memo) }
        // Asked again within a check, it would answer the same — unless it was only
        // being restored already (a cycle), which says nothing about the module.
        if (restored == null && modulePath !in c.restoring) c.restoreFailed.add(modulePath)
        return restored
    }

    /**
     * Once per check: read every record in one query, and — beside it, in parallel —
     * decode each, and read and hash the source of its module. Restoring a module
     * then asks only the maps. The sources read are the ones [readSource] would read
     * for the same question later in this check, kept as it keeps them; a module
     * that cannot be read now is left for that later question to answer, and to fail.
     */
    private fun warmRecords() {
        val c = caches(world)
        val epoch = c.epoch
        if (c.warmedEpoch == epoch) return
        c.warmedEpoch = epoch
        PhaseTiming.phase("<records>", "record-warm") {
            val paths = StampRecords.paths().filter { p -> !ModulePathConventions.isStdlib(p) && overlayFor(world, p) == null }
            val pool = ModuleParsePool.executor
            // The stdlib modules they import are read from the snapshot beside it: the restore asks for each in turn.
            val readSnapshot = System.getProperty("mezze.stdlib.force-recompile") != "1" &&
                com.mezze.language.stdlib.StdlibSnapshotFile.bundled
            val stdlib = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val tasks = java.util.concurrent.ConcurrentLinkedQueue<java.util.concurrent.Future<*>>()
            for (p in paths) tasks.add(pool.submit {
                val record = StampRecords.load(p)
                // The token an importer is stamped against is a hash of the surface: worked out here, once.
                record?.token
                if (readSnapshot) record?.against?.keys?.forEach { dep ->
                    if (ModulePathConventions.isStdlib(dep) && stdlib.add(dep))
                        tasks.add(pool.submit { try { StdlibSnapshotData.stamped[dep] } catch (_: Throwable) { } })
                }
                // Whatever goes wrong reading or parsing here goes wrong again where the module is wanted, and is reported there.
                val src = try { readSource(p) } catch (_: Exception) { null }
                // A module whose source is not the one its record was stamped from will be parsed and stamped: parse it now.
                // (Only one of this project's: a dependency's file is read by its own project's resolver.)
                // (Nor one already found current in this check: it is stamped, and nothing will ask for its parse.)
                if (src != null && record != null && record.sourceHash != src.hash.hex && resolverFor(src.filePath) === this && c.current[p] != true) {
                    val module = try { parse(src) } catch (_: Exception) { null }
                    if (module != null) prefetched.putIfAbsent(p, Raw(src, module, this))
                }
            })
            while (true) (tasks.poll() ?: break).get()
        }
    }

    /** Whether [modulePath] is one this check knows unchanged with everything it imports: see [trustUnchanged]. */
    private fun trusted(modulePath: String): Boolean {
        val c = caches(world)
        return c.trustedEpoch == c.epoch && modulePath in c.trusted
    }

    private fun restoreNow(modulePath: String, memo: MutableMap<String, Boolean>): Module? {
        if (!recordsOn() || overlayFor(world, modulePath) != null) return null
        // A check that asks for few records reads each as it is asked for, and warms nothing.
        if (!StampRecords.readingOneByOne) warmRecords()
        val c = caches(world)
        if (!c.restoring.add(modulePath)) return null    // a cycle back to a restore in progress
        val held = mutableListOf(modulePath)
        try {
            val src = readSource(modulePath) ?: return null
            val rec = StampRecords.load(modulePath) ?: return null
            // A record names its file ([nameOf]), as everything the store keeps does; the file is the source read now.
            if (rec.sourceHash != src.hash.hex || rec.filePath != nameOf(src.filePath)) return null
            val own = resolverFor(src.filePath)
            val fileOf = hashMapOf(modulePath to src.filePath)

            val members = LinkedHashMap<String, StampRecord>().apply { put(modulePath, rec) }
            for ((mate, hash) in rec.groupSources) {
                if (overlayFor(world, mate) != null || !c.restoring.add(mate)) return null
                held += mate
                val mateSource = own.readSource(mate) ?: return null
                val mateRec = StampRecords.load(mate) ?: return null
                if (mateSource.hash.hex != hash || mateRec.sourceHash != hash || mateRec.filePath != nameOf(mateSource.filePath)) return null
                members[mate] = mateRec
                fileOf[mate] = mateSource.filePath
            }
            // Every member names the same group, and each other's sources as they are.
            for ((m, r) in members) {
                if (r.groupSources.keys != members.keys - m) return null
                for ((other, hash) in r.groupSources) if (members.getValue(other).sourceHash != hash) return null
            }

            val answered = HashMap<String, Map<String, Hash?>>()
            for ((m, r) in members) {
                // Stamped against modules this check knows unchanged: what it was stamped against is what is there.
                if (members.size == 1 && trusted(m)) continue
                val via = resolverFor(fileOf.getValue(m))
                var same = true
                for ((dep, was) in r.against) {
                    if (dep in members) return null
                    if (was == null) {
                        // A module that would not load: it must still be absent.
                        if (dep !in coreTypeModules && via.readSource(dep) != null) same = false
                        continue
                    }
                    val depModule = via.current(dep, memo)
                    // Stamping the dependency may have stamped this group (an import cycle formed).
                    peekFromCache(world, modulePath)?.let { return it }
                    if (depModule == null || tokenOf(depModule) != was) same = false
                }
                if (!same) {
                    // Something it was stamped against changed. Stamping reads only what the
                    // module's names mean, so it is valid still when each answer is the same.
                    // Only a module stamped alone remembers its questions.
                    if (members.size != 1) return null
                    answered[m] = via.replay(m, r, memo) ?: return null
                    peekFromCache(world, modulePath)?.let { return it }
                }
            }

            for ((m, r) in members) {
                val tree = lazy { StampRecords.loadTree(m, r.treeKey) }
                // What a walk for impls needs of it is in its record; the impls are read only if one of them is asked for.
                val closure = lazyOf(ClosureInfo(r.implNames, lazy {
                    ResolverStats.implsRead.add(m)
                    StampRecords.loadImpls(m, r.treeKey)
                }, r.dependencies.map { ModulePath.parse(it) }))
                putInCache(world, m, Module(
                    path = ModulePath.parse(m),
                    filePath = fileOf.getValue(m),
                    exports = emptyMap(),
                    dependencies = emptyList(),
                    sourceHash = Hash(r.sourceHash),
                    identity = r.identity,
                    stampedAgainst = answered[m] ?: LazyMap(lazy { r.against.mapValues { (_, t) -> t?.substringBefore(':')?.let { Hash(it) } } }),
                    groupSources = r.groupSources.mapValues { Hash(it.value) },
                    stamp = StampInfo(lazy { r.surface }, r.token),
                    deferred = DeferredTree(tree, closure),
                    declTable = RecordDecls(r),
                    keyable = r.groupSources.isEmpty() && r.hasLookups,
                ))
                memo[m] = true
                c.settled.add(m)
                ResolverStats.recordHits.add(m)
            }
            return peekFromCache(world, modulePath)
        } finally {
            c.restoring.removeAll(held.toSet())
        }
    }

    /**
     * Whether stamping [path] now would ask its imports the questions [r] records
     * and be answered as it was: the module's scope rebuilt from what its imports
     * offer now. What it was then stamped against, as it is now; null when any
     * answer differs.
     */
    private fun replay(path: String, r: StampRecord, memo: MutableMap<String, Boolean>): Map<String, Hash?>? {
        val lookups = r.lookups ?: return null
        val uses = try {
            StoreSerialization.deserializeParsedModule(r.uses ?: return null)
        } catch (e: Exception) {
            InternalFailure.report("decoding the imports kept in $path's stamp record", e)
            return null
        }
        val seen = LinkedHashMap<String, Hash?>()
        val loader = ModuleIdentity.Loader { segments ->
            val dep = segments.joinToString("::")
            val module = if (dep in coreTypeModules) null else current(dep, memo)
            seen[dep] = module?.identity
            module?.let(::visibleOf)
        }
        val prelude = if (ModulePathConventions.isStdlib(path)) emptyList() else PRELUDE_MODULES.mapNotNull { loader.load(it) }
        return if (lookups.hold(ModuleIdentity.scope(uses, loader, prelude, null))) seen else null
    }

    /**
     * What a module that imports [m] sees of it: the surface it was stamped with, whether it was
     * stamped in this run or restored from its record — one answer, however the module is held now.
     * Its tree is not it: a tree read back from the store is the module as the checker reads it (an
     * impl of an imported ability no longer a performer), and a surface worked out from that one
     * offered more than the record does — so every importer of a module whose tree had been read
     * was found changed, and re-stamped, and so were theirs.
     */
    private fun visibleOf(m: Module): ModuleIdentity.Visible? =
        m.stamp?.let { ModuleIdentity.Visible.recorded(it.surface) } ?: m.visible

    /** [path], current: known and unchanged, or stamped now. Null when it cannot be loaded. */
    private fun current(path: String, memo: MutableMap<String, Boolean>): Module? {
        known(path, memo)?.let { m -> if (isCurrent(path, memo)) return m }
        if (readSource(path) == null) return null
        try { stampFrom(path) } catch (_: ModuleError) { return null }
        return peekFromCache(world, path)?.takeIf { memo[path] == true }
    }

    /**
     * Whether the cached [modulePath] still has the identities it would get now:
     * its source and its group-mates' are unchanged, and so is everything it was
     * stamped against. Reads, never loads — so checking cannot start a stamping
     * pass inside another.
     */
    private fun isCurrent(modulePath: String, memo: MutableMap<String, Boolean>): Boolean {
        memo[modulePath]?.let { return it }
        if (trusted(modulePath)) {
            val cached = peekFromCache(world, modulePath)
            val current = cached?.isStamped == true && cached.groupSources.isEmpty() &&
                resolverFor(cached.filePath).readSource(modulePath)?.hash == cached.sourceHash
            memo[modulePath] = current
            return current
        }
        // A stamped stdlib module is current: its sources cannot change while a
        // process runs, unless this world overlays it.
        if (ModulePathConventions.isStdlib(modulePath) && overlayFor(world, modulePath) == null &&
            peekFromCache(world, modulePath)?.isStamped == true) {
            memo[modulePath] = true
            return true
        }
        memo[modulePath] = true   // a group-mate checking back; the group is judged as a whole below
        val cached = peekFromCache(world, modulePath)
        val current = cached?.isStamped == true && run {
            val via = resolverFor(cached.filePath)
            via.readSource(modulePath)?.hash == cached.sourceHash &&
                cached.groupSources.all { (mate, hash) -> via.readSource(mate)?.hash == hash } &&
                cached.stampedAgainst.all { (dep, was) ->
                    if (was == null) via.readSource(dep) == null      // still absent
                    else peekFromCache(world, dep)?.identity == was && via.isCurrent(dep, memo)
                }
        }
        memo[modulePath] = current
        return current
    }

    /**
     * Modules parsed ahead of the stamping pass that will need them (see
     * [prefetch]), taken by the first pass that loads each.
     */
    private val prefetched = java.util.concurrent.ConcurrentHashMap<String, Raw>()

    /** The syntax errors of each file this resolver parsed that has some, with the text's hash. */
    private val brokenParses = java.util.concurrent.ConcurrentHashMap<String, Pair<Hash, SyntaxErrors>>()

    /** [src]'s syntax errors, when its text, as read, has some. */
    private fun syntaxErrorsOf(src: Source): SyntaxErrors? =
        brokenParses[src.filePath]?.takeIf { it.first == src.hash }?.second

    /** What a stamping pass works on: a module's source, parsed, and who resolves its imports. */
    private class Raw(val source: Source, val parsed: ParsedModule, val resolver: ModuleResolver)

    private fun dependencyPaths(raw: Raw): List<String> = dependencyPaths(raw.parsed, raw.source.modulePath)

    private fun dependencyPaths(parsed: ParsedModule, modulePath: String): List<String> {
        val imports = ModuleIdentity.dependencies(parsed)
        val prelude = if (ModulePathConventions.isStdlib(modulePath)) emptyList() else PRELUDE_MODULES
        return (imports + prelude).map { it.joinToString("::") }.filter { it !in coreTypeModules }.distinct()
    }

    /**
     * Stamp [root] and everything it depends on that is not current.
     *
     * Modules that import each other are stamped together ([IdentityGroup]), so
     * this finds them: Tarjan over the modules that need stamping, every group
     * stamped after the groups it imports. A current module is a leaf — its
     * identities are already final. A dependency that cannot be loaded is no
     * module at all; the typechecker reports it when it processes the import.
     */
    private fun stampFrom(root: String) {
        val memo = currency(world)
        val raws = java.util.concurrent.ConcurrentHashMap<String, Raw>()
        val stampedNow: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        fun load(path: String, via: ModuleResolver, isRoot: Boolean): Raw? {
            raws[path]?.let { return it }
            prefetched.remove(path)?.let { raws[path] = it; return it }
            val src = PhaseTiming.phase(path, "read-source") { via.readSource(path) } ?: return null
            val parsed = try { PhaseTiming.phase(path, "parse") { via.parse(src) } } catch (e: ModuleError.ParseError) { if (isRoot) throw e else return null }
            return Raw(src, parsed, via.resolverFor(src.filePath)).also { raws[path] = it }
        }
        fun needsStamp(path: String, via: ModuleResolver): Boolean =
            PhaseTiming.phase(path, "needs-stamp") { via.known(path, memo) == null || !via.isCurrent(path, memo) }

        load(root, this, isRoot = true)?.let { prefetch(listOf(Triple(it.parsed, root, it.resolver)), raws, memo) }
        fun succ(path: String): List<String> {
            val raw = raws.getValue(path)
            return dependencyPaths(raw).filter { dep -> needsStamp(dep, raw.resolver) && load(dep, raw.resolver, false) != null }
        }

        // Where nothing this pass asks depends on what it has stamped so far, its groups are
        // stamped many at a time, each once the groups it imports are. Found by walking it
        // without stamping; a question whose answer would depend on the order sends the pass
        // back to stamping each group as the walk meets it.
        if (MezzeExecutors.platformThreadsAvailable) {
            val successors = HashMap<String, List<String>>()
            val groups = ArrayList<List<String>>()
            val walked = try {
                components(root, { path ->
                    successors.getOrPut(path) {
                        val raw = raws.getValue(path)
                        if (dependencyPaths(raw).any { dep -> answerDependsOnOrder(dep, memo) }) throw OrderMatters
                        succ(path)
                    }
                }) { groups.add(it.sorted()) }
                true
            } catch (_: OrderMatters) {
                false
            }
            if (walked && groups.all { g -> g.all { stampsAlone(raws.getValue(it)) } }) {
                // Such a pass reads nothing but trees and what is stamped: each module is told of as
                // it is cached, to whoever checks modules while the rest are stamped ([stampEntry]).
                val announce = stampedEarly.get()
                if (groups.size == 1) stampGroup(groups.single(), raws, memo, stampedNow, announce)
                else stampConcurrently(groups, successors, raws, memo, stampedNow, announce)
                return
            }
        }
        val successors = HashMap<String, List<String>>()
        components(root, { path -> successors.getOrPut(path) { succ(path) } }) { group ->
            stampGroup(group.sorted(), raws, memo, stampedNow)
        }
    }

    /**
     * The modules that import each other, reached from [root] through [succ]: Tarjan,
     * each group handed to [emit] after every group it imports.
     */
    private fun components(root: String, succ: (String) -> List<String>, emit: (List<String>) -> Unit) {
        val index = HashMap<String, Int>()
        val low = HashMap<String, Int>()
        val onStack = HashSet<String>()
        val stack = ArrayDeque<String>()

        // Iterative, so a deep import chain cannot overflow the stack.
        val frames = ArrayDeque<Pair<String, Int>>()
        fun enter(v: String) {
            index[v] = index.size; low[v] = index.getValue(v)
            stack.addLast(v); onStack.add(v)
            frames.addLast(v to 0)
        }
        enter(root)
        while (frames.isNotEmpty()) {
            val (v, at) = frames.removeLast()
            val next = succ(v)
            if (at < next.size) {
                frames.addLast(v to at + 1)
                val w = next[at]
                if (w !in index) enter(w)
                else if (w in onStack) low[v] = minOf(low.getValue(v), index.getValue(w))
                continue
            }
            frames.lastOrNull()?.let { (parent, _) -> low[parent] = minOf(low.getValue(parent), low.getValue(v)) }
            if (low[v] == index[v]) {
                val group = ArrayList<String>()
                do {
                    val w = stack.removeLast()
                    onStack.remove(w)
                    group.add(w)
                } while (w != v)
                emit(group)
            }
        }
    }

    /** Thrown out of a walk that found its answers would depend on the order it stamps in. */
    private object OrderMatters : RuntimeException(null, null, false, false) {
        private fun readResolve(): Any = OrderMatters
    }

    /**
     * Whether asking if [dep] needs stamping could be answered differently once some of
     * this pass is stamped: a module found current, or one with nothing cached and no
     * record, is answered the same either way. One cached or recorded is judged against
     * what it was stamped against — which this pass may be about to stamp.
     */
    private fun answerDependsOnOrder(dep: String, memo: Map<String, Boolean>): Boolean {
        if (memo[dep] == true) return false
        return peekFromCache(world, dep) != null ||
            (recordsOn() && overlayFor(world, dep) == null && StampRecords.load(dep) != null)
    }

    /**
     * Whether stamping [raw] reads nothing but its tree and what is already stamped: no
     * macro to expand (which may resolve modules), no frontend, and not the stdlib's.
     */
    private fun stampsAlone(raw: Raw): Boolean =
        !ModulePathConventions.isStdlib(raw.source.modulePath) &&
            raw.resolver.frontends.forFile(raw.source.filePath) == null &&
            "!(" !in raw.source.text && '`' !in raw.source.text

    /**
     * Stamp [groups] — in an order where each comes after those it imports, by
     * [successors] — their trees on the parse pool, each once every group it imports
     * is stamped, and cache them here, in that order: what caching a module does
     * (its exports name type variables, its record is kept) happens as it would
     * stamping one group after another. A failure is thrown where that would have
     * met it, once the groups already started have finished.
     */
    private fun stampConcurrently(
        groups: List<List<String>>,
        successors: Map<String, List<String>>,
        raws: MutableMap<String, Raw>,
        memo: MutableMap<String, Boolean>,
        stampedNow: MutableSet<String>,
        announce: ((String) -> Unit)?,
    ) {
        val groupOf = HashMap<String, Int>()
        groups.forEachIndexed { i, g -> g.forEach { groupOf[it] = i } }
        val waiting = IntArray(groups.size)
        val importers = Array(groups.size) { ArrayList<Int>() }
        groups.forEachIndexed { i, g ->
            val imports = g.flatMapTo(HashSet()) { successors.getValue(it).map(groupOf::getValue) } - i
            waiting[i] = imports.size
            for (d in imports) importers[d].add(i)
        }
        val peers = java.util.concurrent.ConcurrentHashMap<String, Peer>()
        /** Each module stamped in this pass, as its record has it: what an importer's record reads of it before it is put. */
        val builtParsed = java.util.concurrent.ConcurrentHashMap<String, ParsedModule>()
        val trees = Array(groups.size) { java.util.concurrent.CompletableFuture<StampedGroup>() }
        val lock = Object()
        var inFlight = 0
        var stopped = false
        fun start(i: Int) {
            inFlight++
            ModuleParsePool.executor.execute {
                val done = try { stampTrees(groups[i], raws, memo, stampedNow, peers) } catch (t: Throwable) { trees[i].completeExceptionally(t); null }
                done?.let {
                    it.peers(peers)
                    // Its records are built here, beside the other groups being stamped: the thread that puts
                    // them in order then only puts them. (A stdlib module's identities are registered as its
                    // record is built, on that thread.)
                    if (it.members.none(ModulePathConventions::isStdlib)) {
                        it.built = buildModules(it, raws) { dep -> builtParsed[dep] ?: declarationsOf(world, dep) }
                        it.built!!.forEachIndexed { k, m -> builtParsed[it.members[k]] = m.parsedModule!! }
                    }
                    trees[i].complete(it)
                }
                synchronized(lock) {
                    inFlight--
                    if (done != null && !stopped) for (d in importers[i]) if (--waiting[d] == 0) start(d)
                    lock.notifyAll()
                }
            }
        }
        try {
            synchronized(lock) { for (i in groups.indices) if (waiting[i] == 0) start(i) }
            for (i in groups.indices) {
                val group = try { trees[i].get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                cacheGroup(group, raws, memo, stampedNow, announce)
            }
        } finally {
            synchronized(lock) {
                stopped = true
                while (inFlight > 0) lock.wait()
            }
        }
    }

    /**
     * Parse what this pass will stamp before it starts, many files at a time:
     * level by level from [root] through the imports that need stamping. The
     * pass below then finds each one parsed. Parsing was half of stamping a
     * project, one file after another. Only reading and parsing run on other
     * threads — what needs stamping is decided here, as the pass decides it.
     */
    private fun prefetch(
        roots: List<Triple<ParsedModule, String, ModuleResolver>>,
        raws: MutableMap<String, Raw>,
        memo: MutableMap<String, Boolean>,
    ) {
        val decodes = SnapshotReadAhead()
        for ((parsed, path, _) in roots) for (dep in dependencyPaths(parsed, path)) if (dep !in raws) decodes.start(dep)
        val ahead = readAhead(roots, raws, decodes)
        var frontier = roots
        val seen = HashSet<String>().apply { roots.forEach { add(it.second) } }
        while (frontier.isNotEmpty()) {
            val wanted = frontier.flatMap { (parsed, path, resolver) ->
                dependencyPaths(parsed, path)
                    .filter { dep -> dep !in raws && seen.add(dep) }
                    .filter { dep -> resolver.known(dep, memo) == null || !resolver.isCurrent(dep, memo) }
                    .map { dep -> dep to resolver }
            }
            if (wanted.isEmpty()) return
            // A module that does not parse is reported where the pass meets it.
            fun parseOne(dep: String, via: ModuleResolver): Raw? {
                // Already parsed by an earlier prefetch (the entry's, which this
                // pass then repeated for every module it had reached).
                prefetched.remove(dep)?.let { return it }
                val src = via.readSource(dep) ?: return null
                val module = try { PhaseTiming.phase(dep, "parse") { via.parse(src) } } catch (_: ModuleError.ParseError) { return null }
                return Raw(src, module, via.resolverFor(src.filePath))
            }
            val parsed = wanted.map { (dep, via) ->
                ahead?.take(dep, via) ?: ModuleParsePool.executor.submit<Raw?> { parseOne(dep, via) }
            }
                .mapNotNull {
                    // `Future.get` wraps anything parseOne throws in an
                    // ExecutionException, whose message is the cause's `toString`.
                    // Unwrap it so a real ModuleError (e.g. an ambiguous module
                    // path from strict resolution) reaches the CLI/LSP catch and
                    // renders as `error[M08xx]`, not a raw `ExecutionException`.
                    try {
                        it.get()
                    } catch (e: java.util.concurrent.ExecutionException) {
                        throw (e.cause ?: e)
                    }
                }
            for (raw in parsed) raws.putIfAbsent(raw.source.modulePath, raw)
            frontier = parsed.map { Triple(it.parsed, it.source.modulePath, it.resolver) }
        }
    }

    /**
     * Parses started before [prefetch] asks for them: each module, once parsed, starts
     * the parse of every module it imports, so the whole project is being parsed while
     * the pass works out, level by level, what it wants. Only where every module the
     * pass can ask for is wanted — nothing of the project cached, no record kept — and
     * so parsed exactly once either way; null otherwise. Only this project's modules,
     * read as this resolver reads them.
     */
    /**
     * Decodes, on the parse pool, of the stdlib modules a prefetch will read from the
     * snapshot: each one it asks about that is not cached, which it would decode one
     * after another as it met them.
     */
    private inner class SnapshotReadAhead {
        private val on = MezzeExecutors.platformThreadsAvailable &&
            System.getProperty("mezze.stdlib.force-recompile") != "1" && com.mezze.language.stdlib.StdlibSnapshotFile.bundled
        private val started = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun start(path: String) {
            if (!on || !ModulePathConventions.isStdlib(path) || path in coreTypeModules) return
            if (overlayFor(world, path) != null || peekFromCache(world, path) != null || !started.add(path)) return
            // Whatever goes wrong goes wrong again where the module is read, and is reported there.
            ModuleParsePool.executor.execute { try { StdlibSnapshotData.stamped[path] } catch (_: Throwable) { } }
        }
    }

    private inner class ReadAhead(private val have: Set<String>, private val decodes: SnapshotReadAhead) {
        private val started = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<Any?>>()

        /** Claim [path] and start parsing it, unless something already has. */
        fun start(path: String) {
            if (ModulePathConventions.isStdlib(path)) return decodes.start(path)
            if (path in have || started.containsKey(path)) return
            val task = java.util.concurrent.FutureTask<Any?> {
                try {
                    val src = readSource(path) ?: return@FutureTask null
                    if (resolverFor(src.filePath) !== this@ModuleResolver) return@FutureTask Unread
                    val module = try { PhaseTiming.phase(path, "parse") { parse(src) } } catch (_: ModuleError.ParseError) { return@FutureTask null }
                    for (dep in dependencyPaths(module, path)) start(dep)
                    Raw(src, module, this@ModuleResolver)
                } catch (_: Throwable) {
                    // Whatever went wrong goes wrong again where the pass reads it, and is reported there.
                    Unread
                }
            }
            if (started.putIfAbsent(path, task) == null) ModuleParsePool.executor.execute(task)
        }

        /** What [prefetch] would parse of [path] through [via], if it was started here and read as [via] reads. */
        fun take(path: String, via: ModuleResolver): java.util.concurrent.Future<Raw?>? {
            if (via !== this@ModuleResolver) return null
            // Left claimed: a module parsed later that imports [path] must not start it again.
            val task = started[path] ?: return null
            val got = try { task.get() } catch (_: java.util.concurrent.ExecutionException) { Unread }
            if (got === Unread) return null
            return java.util.concurrent.CompletableFuture.completedFuture(got as Raw?)
        }
    }

    /** A read-ahead that left a module for the pass to read itself. */
    private object Unread

    private fun readAhead(
        roots: List<Triple<ParsedModule, String, ModuleResolver>>,
        raws: Map<String, Raw>,
        decodes: SnapshotReadAhead,
    ): ReadAhead? {
        if (!MezzeExecutors.platformThreadsAvailable) return null
        if (recordsOn() && StampRecords.any()) return null
        if (snapshotUnread(world).keys.any { !ModulePathConventions.isStdlib(it) }) return null
        if (prefetched.isNotEmpty()) return null
        // Never the modules this pass starts from or has: the pass does not ask for those.
        val ahead = ReadAhead(raws.keys + roots.map { it.second }, decodes)
        for ((parsed, path, resolver) in roots) if (resolver === this) {
            for (dep in dependencyPaths(parsed, path)) ahead.start(dep)
        }
        return ahead
    }

    /** Stamp modules that import each other, as one group, and cache each. */
    private fun stampGroup(
        members: List<String>,
        raws: MutableMap<String, Raw>,
        memo: MutableMap<String, Boolean>,
        stampedNow: MutableSet<String>,
        announce: ((String) -> Unit)? = null,
    ) = cacheGroup(stampTrees(members, raws, memo, stampedNow, null), raws, memo, stampedNow, announce)

    /** What a module that imports a group's member sees of it, once the group is stamped and before it is cached. */
    private class Peer(val identity: Hash, val token: String, val visible: ModuleIdentity.Visible)

    /** A group whose trees are stamped: what [cacheGroup] caches. */
    private class StampedGroup(
        val members: List<String>,
        val trees: List<ParsedModule>,
        val surfaces: List<ModuleIdentity.Surface>,
        val against: Map<String, Hash?>,
        val againstTokens: Map<String, String?>,
        val expandedHere: Set<String>,
        val recorder: RecordingScope?,
    ) {
        private val identities = arrayOfNulls<Hash>(members.size)

        /** The fingerprint of member [i]'s stamped tree, taken once. */
        fun identity(i: Int): Hash = identities[i] ?: ModuleIdentity.fingerprint(trees[i]).also { identities[i] = it }

        /** Its members' cache records, where the thread that stamped it built them ([buildModules]). */
        @Volatile
        var built: List<Module>? = null

        fun peers(into: MutableMap<String, Peer>) = members.forEachIndexed { i, path ->
            val identity = identity(i)
            into[path] = Peer(identity, StampRecord.token(identity, surfaces[i]), ModuleIdentity.Visible(trees[i], null))
        }
    }

    /**
     * Stamp the trees of modules that import each other. A module outside the group is
     * one stamped earlier in this pass — in [peers] where the pass stamps many groups at
     * once — or found current.
     */
    private fun stampTrees(
        members: List<String>,
        raws: MutableMap<String, Raw>,
        memo: MutableMap<String, Boolean>,
        stampedNow: MutableSet<String>,
        peers: Map<String, Peer>?,
    ): StampedGroup {
        // Macros first: identities are taken of what the code compiles to. Every
        // module outside the group is stamped by now, so a macro from one can run.
        val expandedHere = HashSet<String>()
        for (path in members) {
            val raw = raws.getValue(path)
            // A `.mz` file holds a macro call only where its text has `!(`, and a
            // quote only where it has a backtick: one without either is left as
            // it is, without walking it. A frontend's file has no such marks.
            val text = raw.source.text
            if (raw.resolver.frontends.forFile(raw.source.filePath) == null && "!(" !in text && '`' !in text) continue
            val expanded = PhaseTiming.phase(path, "expand") {
                com.mezze.language.typechecker.macro.MacroExpander(raw.resolver, members.toSet()).expand(raw.parsed, path)
            }
            if (expanded !== raw.parsed) { raws[path] = Raw(raw.source, expanded, raw.resolver); expandedHere.add(path) }
        }
        val group = IdentityGroup(members.map { raws.getValue(it).parsed })
        val memberIndex = members.withIndex().associate { it.value to it.index }
        val against = LinkedHashMap<String, Hash?>()
        val againstTokens = LinkedHashMap<String, String?>()
        val loader = ModuleIdentity.Loader { segments ->
            val path = segments.joinToString("::")
            memberIndex[path]?.let { return@Loader ModuleIdentity.Visible(raws.getValue(path).parsed, it) }
            peers?.get(path)?.let { peer ->
                against[path] = peer.identity
                againstTokens[path] = peer.token
                return@Loader peer.visible
            }
            // Outside the group: stamped earlier in this pass, or found current.
            val module = peekFromCache(world, path)
                ?.takeIf { path in stampedNow || memo[path] == true }
                ?.takeIf { path !in coreTypeModules }
            against[path] = module?.identity
            againstTokens[path] = module?.let(::tokenOf)
            // A module restored from its record offers what the record holds: its tree is not read.
            module?.let(::visibleOf)
        }
        var recorder: RecordingScope? = null
        val scopes = PhaseTiming.phase(members.first(), "scopes") { members.map { path ->
            val prelude = if (ModulePathConventions.isStdlib(path)) emptyList()
                else PRELUDE_MODULES.mapNotNull { loader.load(it) }
            val real = ModuleIdentity.scope(raws.getValue(path).parsed, loader, prelude, group)
            // A module stamped alone is stamped from its source and the answers its scope gave:
            // remembered, a changed import that still answers the same leaves it valid.
            if (members.size == 1) RecordingScope(real).also { recorder = it } else real
        } }
        for (path in members) if (!ModulePathConventions.isStdlib(path)) {
            ResolverStats.stamped.add(path)
            ResolverStats.stampedDecls.addAndGet(raws.getValue(path).parsed.decls.size)
        }
        val stamped = PhaseTiming.phase(members.first(), "stamp") { group.stamp(scopes, members) }

        // What a module that imports each member is stamped with: its surface, as stamped.
        val stampedByPath = members.withIndex().associate { it.value to stamped[it.index] }
        val afterLoader = ModuleIdentity.Loader { segments ->
            stampedByPath[segments.joinToString("::")]?.let { ModuleIdentity.Visible(it, null) } ?: loader.load(segments)
        }
        val surfaces = members.mapIndexed { i, _ ->
            ModuleIdentity.surface(ModuleIdentity.Visible(stamped[i], null), afterLoader, null)
        }
        return StampedGroup(members, stamped, surfaces, against, againstTokens, expandedHere, recorder)
    }

    /**
     * The cache records of [g]'s members, as [cacheGroup] puts them — built apart from putting them, so a
     * pass that stamps many groups at once builds each on the thread that stamped it, not one after
     * another on the thread that puts them in order. [moduleOf] answers a module outside the group, stamped
     * before it, as its record has it.
     */
    private fun buildModules(g: StampedGroup, raws: Map<String, Raw>, moduleOf: (String) -> ParsedModule?): List<Module> {
        val members = g.members
        val stamped = g.trees
        val surfaces = g.surfaces
        val against = g.against
        val expandedHere = g.expandedHere
        val sources = members.associateWith { raws.getValue(it).source.hash }
        return members.mapIndexed { i, path ->
            val stampedModule = stamped[i]
            // An impl of an IMPORTED ability parses as a performer: the parser can only
            // recognise abilities declared in the same file. The checker reclassifies it
            // once imports are known (ContextBuilder), and `updateModuleExports` then
            // rebuilds this record's index — but only for a module that is CHECKED. A
            // module whose typed result comes from the store (StoreHydrator) is never
            // re-checked, so its index kept the raw parse: `mezze_js::codec`'s 15
            // `impl EncodeScalar for JsC`-style impls were invisible and `.to_js {}`
            // failed with "format lacks EncodeScalar" on every warm `mez dev`. Reclassify
            // here, by the same rule, from the names this module's own `use`s bring in.
            // Content hashes are kept, so identity is unchanged.
            val module = reclassifyByImports(stampedModule) { dep ->
                (if (dep in members) raws.getValue(dep).parsed else null) ?: moduleOf(dep)
            }
            if (ModulePathConventions.isStdlib(path)) com.mezze.language.typechecker.StdlibIdentities.register(module)
            PhaseTiming.phase(path, "module-record") { Module(
                path = ModulePath.parse(path),
                filePath = raws.getValue(path).source.filePath,
                exports = extractExportsFromParsedModule(module, path),
                dependencies = extractDependenciesFromParsedModule(module),
                sourceHash = raws.getValue(path).source.hash,
                index = ProgramIndex.build(module),
                parsedModule = module,
                // `source` feeds the identities importers compute against this
                // module: it stays the stamped module, so the reclassification
                // above changes what is INDEXED, never what anything hashes to.
                source = stampedModule,
                identity = g.identity(i),
                stampedAgainst = against.toMap(),
                groupSources = sources - path,
                stamp = StampInfo(surfaces[i], StampRecord.token(if (module === stampedModule) g.identity(i) else ModuleIdentity.fingerprint(module), surfaces[i])),
                declTable = com.mezze.language.typechecker.module.DeclSymbols.of(module),
                keyable = members.size == 1 && path !in expandedHere &&
                    raws.getValue(path).resolver.frontends.forFile(raws.getValue(path).source.filePath) == null,
                syntaxErrors = raws.getValue(path).resolver.syntaxErrorsOf(raws.getValue(path).source),
            ) }
        }
    }

    /** Make modules of a stamped group, cache them, and keep their records. */
    private fun cacheGroup(
        g: StampedGroup,
        raws: MutableMap<String, Raw>,
        memo: MutableMap<String, Boolean>,
        stampedNow: MutableSet<String>,
        announce: ((String) -> Unit)? = null,
    ) {
        val members = g.members
        val stamped = g.trees
        val surfaces = g.surfaces
        val against = g.against
        val againstTokens = g.againstTokens
        val expandedHere = g.expandedHere
        val recorder = g.recorder
        val sources = members.associateWith { raws.getValue(it).source.hash }
        // A macro's output depends on modules this does not follow, and a frontend's file on its tool:
        // such a module is stamped each time, never recorded.
        val builtModules = g.built ?: buildModules(g, raws) { dep -> declarationsOf(world, dep) }
        // A module with syntax errors is never recorded: a record says its text is what its tree is,
        // and the next run would take what parsed for the whole of it.
        val recordable = recordsOn() && overlaidPaths(world).isEmpty() &&
            members.none { it in expandedHere || raws.getValue(it).resolver.frontends.forFile(raws.getValue(it).source.filePath) != null } &&
            builtModules.none { it.syntaxErrors != null }
        members.forEachIndexed { i, path ->
            val built = builtModules[i]
            val module = built.parsedModule!!
            putInCache(world, path, built)
            stampedNow.add(path)
            memo[path] = true
            caches(world).settled.add(path)
            announce?.invoke(path)
            if (recordable) StampRecords.save(path, StampRecord(
                compiler = compilerTag,
                filePath = nameOf(built.filePath),
                sourceHash = built.sourceHash!!.hex,
                groupSources = (sources - path).mapValues { it.value.hex },
                against = againstTokens.toMap(),
                dependencies = built.dependencies.map { it.modulePath },
                identity = built.identity!!,
                surface = surfaces[i],
                uses = recorder?.lookups()?.let {
                    StoreSerialization.serializeParsedModule(ParsedModule(path, module.decls.filter { d -> d is ParsedUseDecl || d is ParsedPubUseDecl }))
                },
                lookups = recorder?.lookups(),
                decls = built.declTable!!,
                implNames = module.decls.filterIsInstance<ParsedImplAbilityDecl>().associate { it.identity to it.abilityName },
            ), module)
        }
    }

    /**
     * [parsed] with every performer that names an ability in scope read as the
     * ability impl it is — ContextBuilder's rule (`allAbilityNames`/`allEffectNames`),
     * an effect name always winning. In scope: the module's own declarations, every
     * ability/effect of a module it imports whole (`use m`, reached as `m::X`), and
     * the selected items (and their aliases) of a selective `use m::{ … }`.
     * [moduleOf] answers a dependency's parsed module, or null when it is unknown —
     * an unknown module contributes no names, so nothing is reclassified wrongly.
     */
    private fun reclassifyByImports(parsed: ParsedModule, moduleOf: (String) -> ParsedModule?): ParsedModule {
        if (parsed.decls.none { it is ParsedPerformerDecl }) return parsed
        val abilities = HashSet<String>(); val effects = HashSet<String>()
        // An imported effect spelled another way here — renamed (`{ Log as Journal }`) or qualified (`l::Log`) — by
        // that spelling, to its declared name.
        val declaredAs = HashMap<String, String>()
        fun addDecls(m: ParsedModule) {
            m.decls.forEach { d -> if (d is ParsedAbilityDecl) abilities += d.name else if (d is ParsedEffectDecl) effects += d.name }
        }
        addDecls(parsed)
        for (use in parsed.decls.filterIsInstance<ParsedUseDecl>()) when (val p = use.path) {
            is ParsedUsePath.Module -> moduleOf(p.path.toString())?.let { m ->
                addDecls(m)
                val local = use.alias ?: p.path.shortName
                m.decls.forEach { d -> if (d is ParsedEffectDecl) declaredAs["$local::${d.name}"] = d.name }
            }
            is ParsedUsePath.Selective -> moduleOf(p.modulePath.toString())?.let { m ->
                val ab = m.decls.filterIsInstance<ParsedAbilityDecl>().mapTo(HashSet()) { it.name }
                val ef = m.decls.filterIsInstance<ParsedEffectDecl>().mapTo(HashSet()) { it.name }
                for (item in p.items) {
                    if (item.name in ab) { abilities += item.name; item.alias?.let { abilities += it } }
                    if (item.name in ef) { effects += item.name; item.alias?.let { effects += it; declaredAs[it] = item.name } }
                }
            }
        }
        return byDeclaredEffectNames(ImplClassifier.reclassifyImportedAbilityImpls(parsed, abilities, effects), declaredAs)
    }

    /**
     * [parsed] with each performer of an effect this module spells another way (see [reclassifyByImports]) naming the
     * effect by its declared name. This is what importers of the performer read: `impl Journal for Loud`, under
     * `{ Log as Journal }`, handles `Log` in every module, none of which can resolve `Journal`. Identity is unchanged:
     * the performer was stamped against what the name meant here.
     */
    private fun byDeclaredEffectNames(parsed: ParsedModule, declaredAs: Map<String, String>): ParsedModule {
        if (declaredAs.isEmpty()) return parsed
        var changed = false
        val decls = parsed.decls.map { d ->
            if (d !is ParsedPerformerDecl) return@map d
            val spelled = d.effect.toString()
            val name = declaredAs[spelled] ?: return@map d
            // The module's own effect of the spelled name wins, as it does when the module is checked.
            if (d.effect.qualifier == null && parsed.decls.any { it is ParsedEffectDecl && it.name == spelled }) return@map d
            changed = true
            d.copy(effect = ParsedQualifiedRef(name, null, d.effect.loc))
        }
        return if (changed) parsed.copy(decls = decls) else parsed
    }

    /**
     * Stamp an ENTRY module — one handed to the typechecker directly rather than
     * loaded through an import. A module that arrives stamped came through this
     * resolver, stamped together with any module it imports back, and is kept.
     * [modulePath] salts its nominal types; an entry with none is the program.
     *
     * [stamped] is told, on this thread, of each module cached by a pass that
     * stamps from trees alone, as it is cached and before the next is: stamped,
     * current, and — with everything it imports — readable without waiting for
     * the pass ([Caches.settled]). It must not wait for anything itself.
     */
    @JvmOverloads
    fun stampEntry(parsed: ParsedModule, modulePath: String?, stamped: ((String) -> Unit)? = null): ParsedModule {
        if (ModuleIdentity.isStamped(parsed)) return parsed
        // Everything the entry reaches, parsed at once before its imports are
        // stamped one by one as its scope asks for them.
        synchronized(stampLock(world)) {
            val found = HashMap<String, Raw>()
            PhaseTiming.phase(modulePath, "prefetch") { prefetch(listOf(Triple(parsed, modulePath ?: "", this)), found, currency(world)) }
            prefetched.putAll(found)
        }
        val expanded = PhaseTiming.phase(modulePath, "macro-expand") {
            com.mezze.language.typechecker.macro.MacroExpander(this, setOfNotNull(modulePath)).expand(parsed, modulePath)
        }
        // An entry with no macro stamps its imports from their trees alone: each is told of as it
        // is cached. One with macros has run code to be stamped, and its imports are told of later.
        val tell = stamped.takeIf { expanded === parsed }
        val scope = PhaseTiming.phase(modulePath, "entry-scope") {
            if (tell == null) scopeOf(expanded, modulePath)
            else {
                stampedEarly.set(tell)
                try { scopeOf(expanded, modulePath) } finally { stampedEarly.remove() }
            }
        }
        return PhaseTiming.phase(modulePath, "entry-stamp") { DeclIdentity.stamp(expanded, scope, modulePath ?: "") }
    }

    /** What each written name in a STAMPED module resolves to — see [DeclIdentity.NameResolver]. */
    fun nameResolver(stamped: ParsedModule, modulePath: String?): DeclIdentity.NameResolver =
        DeclIdentity.NameResolver(stamped, scopeOf(stamped, modulePath))

    /** The scope a module sees once everything it imports is stamped and cached. */
    private fun scopeOf(parsed: ParsedModule, modulePath: String?): IdentityScope {
        val loader = ModuleIdentity.Loader { segments ->
            // A module that will not load contributes no names; the typechecker
            // reports it when it processes the import.
            val module = try { resolveUnread(segments.joinToString("::")) } catch (_: ModuleError) { null }
            module?.let(::visibleOf)
        }
        val prelude = if (ModulePathConventions.isStdlib(modulePath)) emptyList()
            else PRELUDE_MODULES.mapNotNull { loader.load(it) }
        return ModuleIdentity.scope(parsed, loader, prelude, null)
    }

    /** The resolver a module's own imports go through: rooted at its own project. */
    private fun resolverFor(filePath: String): ModuleResolver {
        val dir = Paths.get(filePath).toAbsolutePath().parent ?: return this
        return if (findProjectRoot(dir) == projectRoot) this else ModuleResolver(dir, world)
    }

    private fun createEmptyModule(modulePath: String, reason: String): Module {
        return Module(
            path = ModulePath.parse(modulePath),
            filePath = "built-in",
            exports = emptyMap(),
            dependencies = emptyList(),
            sourceHash = null,
            index = ProgramIndex.EMPTY
        )
    }
    
    /**
     * The stdlib resource [relativeFilePath] as a file ([materializeStdlibTempFile]), or null when the
     * class path has none. Asked once per path per process: the resources cannot change while it runs,
     * and every single-segment project module asked for its source probed the class path for a stdlib
     * module of that name, and every stdlib module asked read its temporary file back to compare it.
     */
    private fun stdlibResourceFile(relativeFilePath: String): Path? =
        if (stdlibResourceNames?.let { relativeFilePath !in it } == true) null
        else stdlibResourceFiles.getOrPut(relativeFilePath) {
            java.util.Optional.ofNullable(loadStdlibFromResource(relativeFilePath)?.let { materializeStdlibTempFile(relativeFilePath, it) })
        }.orElse(null)

        private fun loadStdlibFromResource(relativeFilePath: String): String? {
        return try {
            val resourceStream = javaClass.classLoader.getResourceAsStream(relativeFilePath)
            resourceStream?.bufferedReader()?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Write stdlib source to a STABLE temp-file path (derived from the
     * resource path, not random). The rest of the pipeline reads source
     * via `Files.readString(filePath)` and FunctionIR carries the path
     * as metadata — using `Files.createTempFile("mezze-stdlib-", ".mz")`
     * embeds a fresh random suffix into the IR every compile, which
     * blocks any content-addressed caching downstream (#224).
     *
     * Layout: `<tmpdir>/mezze-stdlib-cache/<resource-path>` (directory structure
     * PRESERVED, not flattened). Same resource → same path on every compile, every
     * JVM, every host. Idempotent: skip write if file already exists with matching bytes.
     */
    private fun materializeStdlibTempFile(relativeFilePath: String, content: String): Path {
        val normalized = relativeFilePath.replace('\\', '/').removePrefix("stdlib/")
        // Under the directory whose files go by `std/…` ([com.mezze.language.parsedast.SourcePaths]):
        // where the library was unpacked is no part of what a build keeps.
        val target = com.mezze.language.parsedast.SourcePaths.stdlibDir().resolve(normalized).normalize()
        Files.createDirectories(target.parent)
        // Only write if missing or stale. Avoids racing concurrent JVMs
        // and keeps the file mtime stable across runs.
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (!Files.exists(target) || Files.size(target) != bytes.size.toLong() ||
            !Files.readAllBytes(target).contentEquals(bytes)) {
            Files.write(target, bytes)
        }
        return target
    }

        private fun resolveModuleFile(modulePath: String, strict: Boolean = false): Path? {
        return resolveModuleFile(ModulePath.parse(modulePath), strict)
    }

    /** The stdlib grouping directories a leaf module may live under. Probed when a
     *  bare `std::<leaf>` path fails, so `std::list` suggests `std::collections::list`. */
    private val stdlibCategories = listOf("collections", "effects", "abilities", "codec", "math")

    /**
     * Best-effort "did you mean" for an unresolved module path. Grounded — every
     * candidate is verified with [resolveModuleFile], so we never suggest a path
     * that doesn't exist. Handles the common mistake of omitting the grouping
     * directory (`std::list` → `std::collections::list`).
     */
    private fun suggestModulePath(modulePath: String): String? {
        val segments = ModulePath.parse(modulePath).segments
        // Only bare `std::<leaf>` (exactly two segments) is a category-omission
        // candidate; deeper paths are the user's own layout, not stdlib grouping.
        if (segments.size == 2 && segments[0] == "std") {
            val leaf = segments[1]
            for (category in stdlibCategories) {
                val candidate = "std::$category::$leaf"
                if (resolveModuleFile(candidate) != null) return candidate
            }
        }
        return null
    }

        private fun resolveModuleFile(path: ModulePath, strict: Boolean = false): Path? {
        val segments = path.segments

        // `std::…` is a RESERVED namespace — always the compiler-provided stdlib,
        // never a local file or a dependency. Resolved alone, so it can neither be
        // shadowed by nor collide with user/dep modules.
        if (segments.isNotEmpty() && segments[0] == "std") {
            val stdSegments = segments.drop(1)
            val relativeFilePath = "stdlib/std/" + stdSegments.joinToString("/") + ".mz"

            stdlibResourceFile(relativeFilePath)?.let { return it }

            // The build's own root first when it is known (`mezze.project.root`, as
            // PrecompiledStdlib reads it): the roots after it are guesses from the
            // working directory, and a resolver started somewhere else found NO
            // stdlib through them — its modules then resolved nothing they import,
            // and every identity computed from them came out different.
            val possibleRoots = listOfNotNull(
                projectRoot,
                System.getProperty("mezze.project.root")?.let { Paths.get(it) },
                Paths.get("."),
                Paths.get(".."),
                Paths.get(".").toAbsolutePath().parent ?: Paths.get(".")
            )

            for (root in possibleRoots) {
                val stdlibPath = root.resolve(relativeFilePath)
                if (Files.exists(stdlibPath) && Files.isRegularFile(stdlibPath)) {
                    return stdlibPath
                }
            }

            return null
        }

        // Gleam's rule for every non-`std::` path: collect EVERY candidate across
        // the search roots and require exactly one. More than one distinct source
        // is an AMBIGUITY error (`strict`), not a silent first-match — so a local
        // file can't quietly shadow a dependency, a bare name can't quietly shadow
        // a flat stdlib module, and two deps/roots can't nondeterministically win.
        // Deduped by real path (the same file reached via overlapping roots is not
        // a false tie); each dependency contributes at most one candidate (its own
        // src/-vs-root layout fallbacks are the same module). The insertion order
        // is the historical precedence (flat-stdlib, local, deps), so a NON-strict
        // probe (`suggestModulePath`) still gets the first match.
        val candidates = LinkedHashMap<Path, Path>()   // realpath -> path
        val sources = LinkedHashMap<Path, String>()     // realpath -> human label
        fun offer(p: Path, label: String) {
            if (!Files.exists(p) || !Files.isRegularFile(p)) return
            val key = try { p.toRealPath() } catch (_: Exception) { p.toAbsolutePath().normalize() }
            if (!candidates.containsKey(key)) {
                candidates[key] = p
                sources[key] = label
            }
        }

        if (segments.size == 1) {
            val relativeFilePath = "stdlib/std/${segments[0]}.mz"
            val resourceFile = stdlibResourceFile(relativeFilePath)
            if (resourceFile != null) offer(resourceFile, "stdlib $relativeFilePath")
            else offer(projectRoot.resolve(relativeFilePath), "stdlib $relativeFilePath")
        }

        for (root in listOf(projectRoot.resolve("src"), projectRoot.resolve("lib"), projectRoot)) {
            // `.mz`, then each suffix a frontend reads (`*.sql.mz`).
            for (suffix in listOf(".mz") + frontends.suffixes) {
                val filePath = root.resolve(segments.joinToString("/") + suffix)
                offer(filePath, "local $filePath")
            }
        }

        if (segments.isNotEmpty()) {
            val packageName = segments[0]
            val restOfPath = if (segments.size > 1) segments.drop(1).joinToString("/") + ".mz" else "$packageName.mz"

            // FLAT deps: every dep (direct + transitive) lives in the TOP
            // project's single `.deps/mezze`. When resolving from inside a dep
            // (this module's path contains `/.deps/`), the nearest project root is
            // the dep itself, whose `.deps` no longer exists — so search the
            // TOP-LEVEL project's `.deps` (walk up past the `.deps` segment). Also
            // try the nearest `projectRoot`'s `.deps` for backward-compat with any
            // not-yet-resynced tree.
            val depsDirs = buildList {
                add(projectRoot.resolve(".deps/mezze"))
                topProjectDepsDir()?.let { if (it != projectRoot.resolve(".deps/mezze")) add(it) }
            }

            for (depsDir in depsDirs) {
              if (Files.exists(depsDir) && Files.isDirectory(depsDir)) {
                // Find directories matching {packageName}-* (e.g., json-1.2.0)
                Files.list(depsDir).use { stream ->
                    val matchingDirs = stream
                        .filter { Files.isDirectory(it) }
                        .filter { it.fileName.toString().startsWith("$packageName-") }
                        .toList()

                    for (depDir in matchingDirs) {
                        val searchPaths = buildList {
                            // A bare `use <pkg>` (no submodule) resolves to the
                            // dependency's [lib] entry from its Mezze.toml, so a
                            // consumer writes `use greet::{example}` rather than
                            // needing the internal file name `use greet::lib::{…}`.
                            if (segments.size == 1) depLibEntryFile(depDir)?.let { add(it) }
                            add(depDir.resolve("src").resolve(restOfPath))
                            add(depDir.resolve(restOfPath))
                        }
                        // The first layout that exists IS this package's module;
                        // one candidate per dep dir (so src/-vs-root is not a tie,
                        // but two dep dirs — e.g. two versions — are).
                        searchPaths.firstOrNull { Files.exists(it) && Files.isRegularFile(it) }
                            ?.let { offer(it, "dependency ${depDir.fileName}") }
                    }
                }
              }
            }
        }

        if (candidates.isEmpty()) return null
        if (strict && candidates.size > 1) {
            throw ModuleError.AmbiguousModule(path.fullPath, sources.values.toList())
        }
        return candidates.values.first()
    }

    /**
     * For a module being resolved from INSIDE a dep (its path contains a
     * `.deps` segment), the top-level project's `.deps/mezze` — i.e. walk up
     * past the outermost `.deps` to the enclosing project. Null when this module
     * is not inside any `.deps` tree (then projectRoot's own `.deps` is enough).
     */
    private fun topProjectDepsDir(): Path? {
        val cur = try { projectRoot.toAbsolutePath() } catch (_: Exception) { return null }
        val parts = (0 until cur.nameCount).map { cur.getName(it).toString() }
        val depsIdx = parts.indexOf(".deps")
        if (depsIdx <= 0) return null
        // The dir just above the outermost `.deps` is the top project root.
        var top = cur.root ?: return null
        for (i in 0 until depsIdx) top = top.resolve(parts[i])
        return top.resolve(".deps").resolve("mezze")
    }

        private fun getSearchPaths(modulePath: String): List<String> {
        return getSearchPaths(ModulePath.parse(modulePath))
    }

        private fun getSearchPaths(path: ModulePath): List<String> {
        val segments = path.segments
        
        if (segments.isNotEmpty() && segments[0] == "std") {
            val stdSegments = segments.drop(1)
            return listOf(
                "stdlib/std/${stdSegments.joinToString("/")}.mz"
            )
        }
        
        if (segments.size == 1) {
            return listOf(
                "stdlib/${segments[0]}.mz",
                "src/${segments.joinToString("/")}.mz",
                "lib/${segments.joinToString("/")}.mz",
                "${segments.joinToString("/")}.mz"
            )
        }
        
        val packageName = segments[0]
        return listOf(
            "src/${segments.joinToString("/")}.mz",
            "lib/${segments.joinToString("/")}.mz",
            "${segments.joinToString("/")}.mz",
            ".deps/mezze/$packageName-*/src/...",
            ".deps/mezze/$packageName-*/..."
        )
    }
    
    
    
        fun canAccessInternal(fromModule: String, toModule: String): Boolean {
        val from = if (fromModule.isEmpty()) null else ModulePath.parse(fromModule)
        val to = ModulePath.parse(toModule)
        return canAccessInternal(from, to)
    }

        fun canAccessInternal(fromModule: ModulePath?, toModule: ModulePath): Boolean {
        val toSegments = toModule.segments
        val internalMarkers = setOf("internal", "private")

        // Find the first internal/private segment in the path
        val markerIndex = toSegments.indexOfFirst { it in internalMarkers }

        // Check if the module path STARTS with internal/ or private/
        // This handles top-level internal modules
        if (toSegments.isNotEmpty() && toSegments[0] in internalMarkers) {
            // Top-level internal modules cannot be accessed from outside
            return false
        }

        if (markerIndex < 0) {
            return true // Not an internal module, access allowed
        }

        // Extract the parent module path (everything before the internal/private marker)
        val parentSegments = toSegments.take(markerIndex)

        // Null fromModule means a top-level script, which CANNOT access internal modules
        if (fromModule == null) {
            return false
        }

        val fromSegments = fromModule.segments

        // Allow access if the fromModule is within the same parent hierarchy
        // e.g., "math/ops" can access "math/internal/helpers"
        // e.g., "math/internal/other" can access "math/internal/helpers"
        return fromSegments.take(parentSegments.size) == parentSegments
    }
    
        fun updateModuleExports(
        modulePath: String,
        parsedModule: ParsedModule,
        typeContext: Map<String, MezzeType>? = null
    ) {
        if (parsedModule.decls.isEmpty()) return
        DebugLogger.debug(Category.ModuleResolver) {
            "updateModuleExports: modulePath=$modulePath, ${parsedModule.decls.size} decls"
        }

        // A module whose trees live in the store keeps them there: its exports, as checked, and its
        // slim index are worked out from the checked tree, which is not kept.
        run {
            val c = caches(world)
            synchronized(c.lock) {
                val raw = c.modules[modulePath] ?: return@run
                val released = raw.released ?: return@run
                c.modules[modulePath] = raw.copy(
                    exports = extractExportsFromParsedModule(parsedModule, modulePath, typeContext),
                    released = ReleasedTree(released.tree, released.reexports, ReleasedTree.slimIndex(parsedModule)),
                )
            }
            return
        }

        val module = getFromCache(world, modulePath)
        val c = caches(world)
        synchronized(c.lock) {
            val last = c.exportsDerivedFrom[modulePath]
            if (module != null && last != null && last.first === parsedModule && last.second === typeContext &&
                module.parsedModule === parsedModule) return
        }

        if (module != null) {
            // Re-derived, not patched: the module handed back is the one the
            // typechecker resolved, and its exports carry its identities.
            val updatedExports = extractExportsFromParsedModule(parsedModule, modulePath, typeContext)

            val updatedIndex = ProgramIndex.build(parsedModule)

            val updatedModule = module.copy(
                exports = updatedExports,
                parsedModule = parsedModule,
                index = updatedIndex
            )
            putInCache(world, modulePath, updatedModule)
            synchronized(c.lock) { c.exportsDerivedFrom[modulePath] = parsedModule to typeContext }

            DebugLogger.debug(Category.ModuleResolver) {
                "Cached module (updated types+index) with ${updatedModule.exports.size} exports"
            }
        } else {
            val updatedExports = extractExportsFromParsedModule(parsedModule, modulePath, typeContext)
            val updatedIndex = ProgramIndex.build(parsedModule)

            val newModule = Module(
                path = ModulePath.parse(modulePath),
                filePath = "",
                exports = updatedExports,
                dependencies = emptyList(),
                sourceHash = null,
                index = updatedIndex,
                parsedModule = parsedModule
            )
            putInCache(world, modulePath, newModule)

            DebugLogger.debug(Category.ModuleResolver) {
                "Cached module (new) with ${newModule.exports.size} exports"
            }
        }
    }

}

/** Made once: it was a new map at every module resolved, in a resolver made for each module. */
private val deprecatedModules: Map<String, String> = mapOf(
            "std/core/abilities" to "Abilities are now built-in. Remove this import - Eq, Ord, Inspect, etc. are always available.",
            "std/core/operators" to "Operators are now built-in. Remove this import - +, -, *, /, ==, <, etc. work automatically.",
            "std/core/primitives" to "Primitive types are now built-in. Remove this import - Int, Float, String, Boolean are always available.",
            "std/core/option" to "Option type is now built-in. For utility functions, use: import std/core/option",
            "std/core/result" to "Result type is now built-in. For utility functions, use: import std/core/result",
            "std/types/int" to "Int type is now built-in. For utility functions, use: import std/types/int",
            "std/types/float" to "Float type is now built-in. For utility functions, use: import std/types/float",
            "std/types/string" to "String type is now built-in. For utility functions, use: import std/types/string",
            "std/types/boolean" to "Boolean type is now built-in. For utility functions, use: import std/types/boolean",
            "std/types/nat" to "Nat type is now built-in. For utility functions, use: import std/types/nat"
        )

/** Made once, not in each resolver (one is made for each module checked). */
private val coreTypeModules = setOf(
        "std::core::primitives",
        "std::core::abilities",
        "std::core::operators",
        "std::core::option",
        "std::core::result",
        "std::types::int",
        "std::types::float",
        "std::types::string",
        "std::types::boolean",
        "std::types::nat",
        "std::types::frac"
    )
