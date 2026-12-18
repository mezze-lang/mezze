package com.mezze.language.typechecker.module

import com.mezze.language.ast.*
import com.mezze.language.ast.hashing.MezzeHash
import com.mezze.language.ast.solving.Substitution
import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Visibility
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.LevenshteinSuggest
import com.mezze.language.typechecker.ProgramIndex
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.dependencies.DependencyGraph
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedModule

sealed class ModuleLoadResult {
    data class Success(
        val module: LoadedModule
    ) : ModuleLoadResult()

    data class Failure(
        val errors: List<ModuleError>
    ) : ModuleLoadResult()
}

data class LoadedModule(
    val path: ModulePath,
    val filePath: String,
    val exports: Map<String, ExportedItem>,
    val dependencies: List<ModulePath>,
    private val givenIndex: ProgramIndex = ProgramIndex.EMPTY,
    val sourceHash: Hash? = null,
    private val givenParsed: ParsedModule? = null,
    /** The resolver's fingerprint of this module's identities when it was loaded. */
    val identity: Hash? = null,
    /**
     * Set for a module checked already in this run whose tree the resolver let go ([ModuleResolver.release]):
     * its tree and index are read back from the store if something asks for them — an importer asks
     * only for its exports and its checked result, so normally nothing does.
     */
    private val released: com.mezze.language.typechecker.ReleasedTree? = null,
    /**
     * Set when its file has syntax errors: the first, carrying the rest ([ModuleError.ParseError.more]).
     * The module is then what parsed, less what depends on what did not; [unparsed] are the names it
     * would declare but does not.
     */
    val syntaxErrors: ModuleError.ParseError? = null,
    val unparsed: Map<String, Unparsed> = emptyMap(),
) {
    val modulePath: String get() = path.fullPath

    /** Whether its tree was let go after its check ([released]). */
    val isReleased: Boolean get() = released != null

    private val readBack: ParsedModule? by lazy { released?.tree?.invoke() }

    val parsedModule: ParsedModule? get() = if (released != null) readBack else givenParsed
    val index: ProgramIndex get() = released?.index ?: givenIndex

    /** Whether it re-exports (`pub use`) anything: known without its tree. */
    val reexports: Boolean get() = released?.reexports ?: givenIndex.pubUseDeclarations.isNotEmpty()
}

/**
 * A name a module's file would declare but does not, its declaration having a syntax error at [at] -
 * or, with [dependsOn], using that broken name, whose syntax error is at [at]. With [typeError], the
 * declaration parsed but failed to check, and [at] is where its (first) type error is.
 */
data class Unparsed(val at: Loc?, val dependsOn: String? = null, val typeError: Boolean = false) {
    /** Where its error is, as a reader finds it: `src/lib.mz:3:12`. */
    val where: String? get() = at?.let { "${it.file}:${it.startLine}:${it.startCol}" }

    /** What is wrong with it: a syntax error, or a type error. */
    val fault: String get() = if (typeError) "a type error" else "a syntax error"

    /**
     * As a module that imports it from [modulePath] (as [qualified], `lib::two`) is missing what uses it: named
     * after the declaration at the root, which [at] is the error of.
     */
    fun reachedAs(qualified: String, modulePath: String): Unparsed = copy(dependsOn = when {
        dependsOn == null -> qualified
        // Qualified already, or an impl (`impl Measure for Box`), which no module path names.
        "::" in dependsOn || dependsOn.startsWith("impl ") -> dependsOn
        else -> "$modulePath::$dependsOn"
    })

    /** What is wrong with [name] in [modulePath], and where to fix it. */
    fun describe(name: String, modulePath: String): String {
        val place = where?.let { " ($it)" }.orEmpty()
        return if (dependsOn == null) "'$name' in module '$modulePath' has $fault$place — fix it there"
        else "'$name' in module '$modulePath' uses '$dependsOn', which has $fault$place — fix it there"
    }
}

data class ExportedItem(
    val name: String,
    val type: ExportedItemType,
    val mezzeType: MezzeType,
    val originalName: String,
    val visibility: Visibility = Visibility.PUBLIC,
    val contentHash: Hash,
    /** A value whose type keeps a constraint (`'a with Convert 'a Int`): its scheme's constraints, which each use settles. */
    val valueConstraints: List<com.mezze.language.typedast.TypedAbilityConstraint> = emptyList(),
)

enum class ExportedItemType {
    FUNCTION, TYPE, CONSTRUCTOR, ABILITY, EFFECT
}

sealed class ModuleError(override val message: String) : Exception(message) {
    open val code: ErrorCode = ErrorCode.UNCATEGORIZED
    open val hints: List<String> = emptyList()
    open val fixHints: List<FixHint> = emptyList()

    /**
     * No module at [modulePath]. When the importer knows its `use` line, [missing]
     * says which segment is wrong and what is there instead, and [loc] is that
     * segment as written.
     */
    data class ModuleNotFound(
        val modulePath: String,
        val searchPaths: List<String>,
        val suggestion: String? = null,
        val missing: MissingSegment? = null,
        val loc: Loc? = null,
    ) : ModuleError(moduleNotFoundMessage(modulePath, searchPaths, suggestion, missing)) {
        override val code = ErrorCode.M0801_MODULE_NOT_FOUND
        override val hints: List<String> = buildList {
            val m = missing
            if (m?.item != null) {
                add("import it from its module: `use ${m.parentPath}::{ ${m.item.first} }`")
            } else {
                (suggestion ?: m?.correctedPath)?.let { add("did you mean `$it`?") }
                if (m != null && m.siblings.isNotEmpty()) {
                    val where = if (m.parentPath.isEmpty()) "the top level has" else "`${m.parentPath}` contains"
                    val shown = m.siblings.take(MAX_LISTED)
                    add("$where: ${shown.joinToString(", ")}" + (if (m.siblings.size > shown.size) ", … (${m.siblings.size} in all)" else ""))
                }
                if (m == null) add("check the module path spelling and ensure the file exists")
                if (m != null && searchPaths.isNotEmpty()) add("searched: ${searchPaths.joinToString(", ")}")
            }
        }
        override val fixHints: List<FixHint>
            get() {
                val m = missing ?: return emptyList()
                val rewritten = m.rewrittenUse
                return when {
                    m.item != null && m.useLoc != null && rewritten != null -> listOf(FixHint.Rename(m.useLoc, listOf(rewritten)))
                    loc != null && m.closest.isNotEmpty() -> listOf(FixHint.Rename(loc, m.closest))
                    else -> emptyList()
                }
            }
    }

    /**
     * The segment of a `use` path that does not resolve: the [index]th, [segment],
     * under [parentPath] (empty at the top level), whose modules and folders are
     * [siblings], [closest] first among them; [correctedPath] the whole path with
     * the closest spelling, when that resolves. [item] is set when [segment] is not
     * a module at all but a name [parentPath] exports — `use std::option::Option`
     * names a type, not a module — with [rewrittenUse] the `use` that imports it
     * and [useLoc] the `use` as written.
     */
    data class MissingSegment(
        val index: Int,
        val segment: String,
        val parentPath: String,
        val siblings: List<String>,
        val closest: List<String>,
        val correctedPath: String? = null,
        val item: Pair<String, ExportedItemType>? = null,
        val rewrittenUse: String? = null,
        val useLoc: Loc? = null,
        /** The whole path is a folder of modules, not a module: [siblings] are its modules. */
        val folder: Boolean = false,
    )

    /**
     * Modules that import each other: [cycle] names each once and ends where it
     * began, and [uses] is each module's `use` of the next, in that order.
     */
    data class CircularDependency(
        val cycle: List<String>,
        val uses: List<Loc> = emptyList(),
    ) : ModuleError("Circular dependency detected: ${cycle.joinToString(" -> ")}") {
        override val code = ErrorCode.M0802_CIRCULAR_DEPENDENCY
        override val hints: List<String> = listOf(
            "break the cycle by removing one of the imports or extracting shared code to a third module"
        )
    }

    /** [modulePath] did not parse; where it is known, [loc] says where, [detail] what the parser said, with [parseCode] and [parseHints]. */
    data class ParseError(
        val modulePath: String,
        val error: String,
        val loc: Loc? = null,
        val detail: String? = null,
        val parseCode: ErrorCode = ErrorCode.UNCATEGORIZED,
        val parseHints: List<String> = emptyList(),
        /** The module's other syntax errors, each as the parser said it. */
        val more: List<ParseError> = emptyList(),
    ) : ModuleError("Failed to parse module $modulePath: ${error.removePrefix("Parse error: ")}") {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
        override val hints: List<String> = listOf(
            "fix the parse errors in $modulePath first"
        )
    }

    data class AmbiguousModule(
        val modulePath: String,
        val locations: List<String>
    ) : ModuleError("Module '$modulePath' is ambiguous — it resolves to ${locations.size} sources: ${locations.joinToString("; ")}") {
        override val code = ErrorCode.M0805_AMBIGUOUS_MODULE
        override val hints: List<String> = listOf(
            "a module path must name exactly one module — rename one of them, or disambiguate with `use … as`"
        )
    }

    /**
     * Two `use` statements brought DIFFERENT declarations into scope under the
     * same name.
     *
     * Effects and abilities take no `pub` — the parser's reason is that they
     * "must be usable in type signatures across modules" — so identity is keyed
     * by name and two modules may each declare `Tick`. Declaring them is fine;
     * importing both here is not, because nothing at a use site can say which
     * one is meant.
     *
     * Keyed on the declaration's CONTENT HASH, not its name: a `pub use`
     * re-export carries ONE declaration through several paths, and that must
     * stay legal.
     */
    data class AmbiguousImportedName(
        val kind: String,
        val name: String,
        val firstModule: String,
        val secondModule: String,
    ) : ModuleError(
        "Both '$firstModule' and '$secondModule' export ${if (kind[0] in "aeiou") "an" else "a"} $kind named '$name', and they are " +
            "different declarations. Importing both leaves no way to say which one a use site " +
            "means."
    ) {
        override val code = ErrorCode.M0805_AMBIGUOUS_MODULE
        override val hints: List<String> = listOf(
            if (kind == "type" || kind == "value")
                "import only one of them by name, or rename one where it is imported (`use m::{ $name as ${if (kind == "type") "Other$name" else "other_$name"} }`), " +
                    "or reach it qualified through `use m` and `m::$name`"
            else
                "import only one of them, or rename one at its declaration — " +
                    "an $kind cannot be disambiguated at a use site"
        )
    }

    data class ImportError(
        val modulePath: String,
        val itemName: String,
        val reason: String,
    ) : ModuleError("Cannot import '$itemName' from '$modulePath': $reason") {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
        override val hints: List<String> = listOf(
            "fix the underlying error in $modulePath, then re-import"
        )
    }

    /**
     * The imported module [modulePath] failed: what it reported is [diagnostics],
     * each as that module said it and where. The importer reports those once, and
     * this — one line at its `use` — for itself.
     */
    data class ImportedModuleFailed(
        val modulePath: String,
        val diagnostics: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>,
        /**
         * The import cycle it is in, when the importer knows it and [diagnostics] do not say it: a module of a cycle
         * checked while the cycle is, which fails with nothing of its own to say.
         */
        val inCycle: List<String>? = null,
    ) : ModuleError(
        inCycle?.let { "Module '$modulePath' is in an import cycle (${(it + it.first()).joinToString(" -> ")}): nothing of it is imported until the cycle is broken" }
            ?: failedMessage(modulePath, diagnostics)
    ) {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
        override val hints: List<String> = listOf(
            if (inCycle != null || diagnostics.any { it.metadata.containsKey(com.mezze.language.typechecker.TypeChecker.IMPORT_CYCLE) }) "break the cycle: move what its modules share into a module none of them imports"
            else "fix the errors reported in $modulePath first"
        )
    }

    /**
     * The imported module [modulePath] has syntax or type errors ([diagnostics], each where it is):
     * what parsed and checked is imported, and the importer is told, once, at its `use`, that the
     * module is incomplete. [unparsed] are the names it would declare but does not (or whose
     * declarations failed to check); [qualifier] is what a whole-module `use` reaches them through.
     */
    data class ImportedModuleIncomplete(
        val modulePath: String,
        val diagnostics: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>,
        val unparsed: Map<String, Unparsed>,
        val qualifier: String? = null,
        /** What it says: of all its syntax errors, those another `use` reports included. */
        val summary: String = incompleteMessage(modulePath, diagnostics),
        /** Its impls that failed to check: a use that needs one is told where it fails, not that there is none. */
        val failedImpls: List<FailedImpl> = emptyList(),
    ) : ModuleError(summary) {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
        override val hints: List<String> = listOf(
            if (diagnostics.all { it.phase == "Parse" }) "what parsed is imported; fix the syntax errors in $modulePath for the rest"
            else "what checked is imported; fix the errors in $modulePath for the rest"
        )
    }

    /**
     * `use m::{ name }` of an [itemName] that [modulePath] would declare but does not: its
     * declaration has a syntax or type error, or uses one that has ([unparsed]). [loc] is the name in the `use`.
     */
    data class UnparsedImport(
        val modulePath: String,
        val itemName: String,
        val unparsed: Unparsed,
        val loc: Loc? = null,
        /** The name it is imported as. */
        val localName: String = itemName,
    ) : ModuleError(unparsed.describe(itemName, modulePath)) {
        override val code = ErrorCode.M0804_MODULE_HAS_ERRORS
        override val hints: List<String> = listOf(
            "'${unparsed.dependsOn ?: itemName}' is missing from $modulePath until its declaration ${if (unparsed.typeError) "checks" else "parses"}"
        )
    }

    /**
     * A `use m::{ name }` whose [exportName] [modulePath] does not export. With what
     * the importer knows: [availableExports] are the module's exports, [exportKinds]
     * what each is, and [elsewhere] the other modules that export [exportName].
     */
    data class ExportNotFound(
        val modulePath: String,
        val exportName: String,
        val loc: Loc? = null,
        val availableExports: List<String> = emptyList(),
        val exportKinds: Map<String, ExportedItemType> = emptyMap(),
        val elsewhere: List<Pair<String, ExportedItemType>> = emptyList(),
    ) : ModuleError(exportNotFoundMessage(modulePath, exportName, availableExports, elsewhere)) {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        private fun labelled(name: String) = exportKinds[name]?.let { "`$name` (${NameSuggest.kindLabel(it, name)})" } ?: "`$name`"
        override val hints: List<String>
            get() = buildList {
                val close = NameSuggest.closest(exportName, availableExports)
                if (close.isNotEmpty()) add("closest names $modulePath exports: ${close.joinToString(", ") { labelled(it) }}")
                for ((other, kind) in elsewhere.take(3)) {
                    add("`$exportName` is ${article(NameSuggest.kindLabel(kind, exportName))} exported by $other: `use $other::{ $exportName }`")
                }
                if (close.isEmpty() && elsewhere.isEmpty()) {
                    if (availableExports.isEmpty()) add("$modulePath exports nothing")
                    else {
                        val shown = availableExports.sorted().take(MAX_LISTED)
                        add("$modulePath exports: ${shown.joinToString(", ") { labelled(it) }}" +
                            if (availableExports.size > shown.size) ", … (${availableExports.size} in all)" else "")
                    }
                }
            }
        override val fixHints: List<FixHint>
            get() {
                if (loc == null || availableExports.isEmpty()) return emptyList()
                val close = NameSuggest.closest(exportName, availableExports)
                return if (close.isNotEmpty())
                    listOf(FixHint.Rename(loc, close))
                else emptyList()
            }
    }

    /**
     * A `use` of a built-in type or constructor ([name]: `Option`, `Int`, `Some`, …): no module declares it, and it
     * is in scope everywhere. [loc] is the name as the `use` writes it; [removal] what removing the import deletes.
     */
    data class BuiltinImport(
        val modulePath: String,
        val name: String,
        val loc: Loc? = null,
        val removal: Loc? = null,
    ) : ModuleError(
        "`$name` is built in and always in scope; no import is needed" +
            (com.mezze.language.ast.BuiltinTypeDocs.constructors[name]?.let { " (a constructor of the built-in `$it`)" }
                ?: " (a built-in type, part of the language: no module declares it)")
    ) {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        override val hints: List<String> = listOfNotNull(
            "remove it from the `use`; write `$name` anywhere without importing it",
            (com.mezze.language.ast.BuiltinTypeDocs.of(com.mezze.language.ast.BuiltinTypeDocs.constructors[name] ?: name)?.module)
                ?.takeIf { it != modulePath }?.let { "its functions are in `$it`" },
        )
        override val fixHints: List<FixHint>
            get() = listOfNotNull(removal?.let { FixHint.RemoveRange(it, "Remove the import of `$name`") })
    }

    /**
     * A `use m::{ name }` of a declaration [modulePath] has but does not make public.
     * [declaredAt] is where it is declared, and [kind] its keyword (`let`, `type`).
     */
    data class PrivateExport(
        val modulePath: String,
        val exportName: String,
        val loc: Loc? = null,
        val declaredAt: Loc? = null,
        val kind: String? = null,
    ) : ModuleError(
        "'$exportName' exists in module '$modulePath' but is not public" +
            (declaredAt?.let { " (declared at ${it.file}:${it.startLine})" } ?: "") +
            ". Add 'pub' to export it."
    ) {
        override val code = ErrorCode.M0803_NOT_EXPORTED
        override val hints: List<String> = listOf(
            if (kind != null && declaredAt != null) "write `pub $kind $exportName` at ${declaredAt.file}:${declaredAt.startLine} to export it"
            else "add `pub` before the declaration in the source module"
        )
        override val fixHints: List<FixHint>
            get() = if (loc != null)
                listOf(FixHint.AddPub(loc, modulePath, exportName))
            else emptyList()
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
        override val hints: List<String> = listOf(
            "internal modules can only be used by sibling modules inside the same package"
        )
    }
}
sealed class ModuleTypeCheckResult {
    data class Success(
        val module: TypedModuleResult
    ) : ModuleTypeCheckResult()

    data class Failure(
        val errors: List<TypeCheckError>,
        /**
         * The module as checked, when it fails only because a module it imports has syntax errors
         * ([errors] are those): an importer imports it, as checked against what parsed there.
         */
        val partial: TypedModuleResult? = null,
        /**
         * With [partial], when the module's own declarations failed to check: those that did (or use
         * one that did), each with where its type error is. [partial] is the module without them.
         */
        val unavailable: Map<String, Unparsed> = emptyMap(),
        /** With [unavailable]: the module's impls that failed, which an importer that needs one is told of. */
        val failedImpls: List<FailedImpl> = emptyList(),
        /** With [unavailable]: the module as an importer reads it — its index and exports without what failed. */
        val checkedPart: LoadedModule? = null,
    ) : ModuleTypeCheckResult()

    data class TypeCheckError(
        val modulePath: String,
        val phase: String,
        val message: String,
        val loc: Loc? = null,
        /**
         * The inner error's code, carried across the boundary.
         *
         * It used to stop here: an error inside an imported module had a code,
         * this shape had no field for one, and the diagnostic the user saw was
         * an import failure with the message embedded and the code gone. A
         * diagnostic that cannot be `--explain`ed is a worse diagnostic, and
         * nothing about crossing a module boundary changes what went wrong.
         */
        val code: ErrorCode = ErrorCode.UNCATEGORIZED,
        /** Where this diagnostic was first reported: this module, or the import it came through. */
        val origin: ErrorOrigin? = null,
        /** The diagnostic itself, whole: what an importer reports of it. */
        val diagnostic: com.mezze.language.typechecker.TypeChecker.TypeCheckError? = null,
    )
}

/**
 * One diagnostic of a failed module: the [index]th error of [modulePath]'s failure
 * — or, with [index] -1, the import cycle [modulePath] names.
 *
 * An importer reports what its failed imports report, so one error low in a
 * project reaches the top once per import PATH to it — exponential in the depth
 * of a diamond-shaped project. Carried with every copy, it lets each importer
 * keep one copy of each diagnostic, the first it reaches.
 */
data class ErrorOrigin(val modulePath: String, val index: Int) {
    companion object {
        /** An import cycle's: one per cycle, however many of its modules meet it. */
        fun cycle(text: String) = ErrorOrigin(text, -1)
    }
}

class TypedModuleResult(
    val modulePath: String,
    exports: Map<String, ExportedItem>? = null,
    val context: TypingContext,
    val substitution: Substitution,
    val dependencyGraph: DependencyGraph = DependencyGraph.EMPTY,
    typedModule: TypedModule? = null,
    parsedModule: ParsedModule? = null,
    typeContext: Map<String, MezzeType>? = null,
    val filePath: String? = null,
    val sourceHash: Hash? = null,
    /**
     * The resolver fingerprint this result was checked against. A module's
     * identities include what its names resolve to, so unchanged source does not
     * mean an unchanged module: when a dependency changes, the fingerprint does.
     */
    val identity: Hash? = null,
    /**
     * The module lowered: its functions and everything of the program's they
     * reach, as `TypeCheckResult.Success.loweredFunctions` has them. Empty for a
     * stdlib module, whose IR is precompiled. What a macro from this module runs.
     */
    loweredFunctions: List<com.mezze.language.truffleir.FunctionIR>? = null,
    loweredPerformers: List<Array<String>>? = null,
    /**
     * The module's body — its typed and parsed modules — read when first asked
     * for. A module read back from the cache is mostly needed for its interface
     * (exports and their types); decoding every body was most of a cached run.
     */
    body: Lazy<Pair<TypedModule?, ParsedModule?>>? = null,
    /** Its inherent impls' ops as importers read them, when kept; else harvested from [typedModule]. */
    inherentOps: InherentImplOps? = null,
    /** Its build-time facts with its imports' (see BuildTimeSummary), when known. */
    buildTimeSummary: com.mezze.language.typechecker.comptime.BuildTimeSummary? = null,
    /** What its performers, with its imports', add (see ImportedPerformerEffects.Summary), when known. */
    performerEffects: com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary? = null,
    /** Its type, ability and effect declarations, when kept apart from its body. */
    headers: List<com.mezze.language.parsedast.ParsedDecl>? = null,
    /**
     * Its interface and check trace ([Cutoff]), worked out when first asked for:
     * what decides whether a later check may reuse this one, and what a module
     * importing it is reused by. Null where there is none (the stdlib, a module
     * installed from a store).
     */
    val cutoff: Lazy<Cutoff?>? = null,
    /**
     * Taken by its trace although its identity changed ([Cutoff]): its body is
     * checked again when something asks for it, and lowering checks it anew.
     */
    val reusedByInterface: Boolean = false,
    /**
     * A module read back from a store, whose interface is decoded when first asked
     * for: [exports], [typeContext], the lowered code, [inherentOps], the summaries and
     * the declaration headers are then read from it, and what is passed for them is
     * not used. Most modules read back are never imported by anything checked in that run.
     */
    private val kept: Lazy<CachedModule>? = null,
    /** With [kept]: its effect and ability declarations, known without decoding it. */
    private val keptHeaders: List<com.mezze.language.parsedast.ParsedDecl>? = null,
    /** What checking its source warned of, where it was checked in this run. */
    warnings: List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning> = emptyList(),
    /**
     * Its parsed module, read when first asked for apart from [body]'s typed one —
     * kept apart so that reading one never decodes the other. Null: [body] has both.
     */
    parsed: Lazy<ParsedModule?>? = null,
    /**
     * Where its typed and parsed modules are read from — the store — when they are
     * not held: what [forgetBody] lets them go to. Null for a result made in memory.
     */
    private val source: Pair<() -> Pair<TypedModule?, ParsedModule?>, () -> ParsedModule?>? = null,
    /**
     * Where it was read back instead: what checking it warned of then, kept beside its entry, so a module
     * read back reports what checking it again would — read when asked for.
     */
    val keptWarnings: CheckedModuleCache.KeptWarnings? = null,
) {
    private val givenWarnings = warnings

    /** What checking it warned of: as it was checked in this run, or as it was kept ([keptWarnings]). */
    val warnings: List<com.mezze.language.typechecker.TypeChecker.TypeCheckWarning>
        get() = keptWarnings?.value ?: givenWarnings

    private fun <T> pick(given: T?, default: T, ofKept: (CachedModule) -> T): T =
        if (kept != null) ofKept(kept.value) else given ?: default

    val exports: Map<String, ExportedItem> by lazy {
        pick(exports, emptyMap()) { c -> c.exports.associate { e -> e.key to ExportedItem(e.name, e.type, e.mezzeType, e.originalName, e.visibility, e.contentHash, e.valueConstraints) } }
    }
    val typeContext: Map<String, MezzeType> by lazy { pick(typeContext, emptyMap()) { it.typeContext } }
    val loweredFunctions: List<com.mezze.language.truffleir.FunctionIR> by lazy { pick(loweredFunctions, emptyList()) { it.loweredFunctions } }
    val loweredPerformers: List<Array<String>> by lazy { pick(loweredPerformers, emptyList()) { c -> c.loweredPerformers.map { it.toTypedArray() } } }
    val inherentOps: InherentImplOps? by lazy { pick(inherentOps, null) { it.inherentOps } }
    val buildTimeSummary: com.mezze.language.typechecker.comptime.BuildTimeSummary? by lazy { pick(buildTimeSummary, null) { it.buildTimeSummary } }
    val performerEffects: com.mezze.language.typechecker.context.ImportedPerformerEffects.Summary? by lazy { pick(performerEffects, null) { it.performerEffects } }

    /** Whether the interface has been read from the store (true for a module that was never kept there) — for measuring what forces it. */
    val interfaceRead: Boolean get() = kept?.isInitialized() ?: true

    /**
     * Its type, ability and effect declarations: what another module's registry
     * reads of it. Kept apart from the body for a cached module, so reading them
     * never reads the body.
     */
    val declarationHeaders: List<com.mezze.language.parsedast.ParsedDecl> by lazy {
        // `this.`: in an initializer a bare `parsedModule` is the constructor
        // parameter, which a cached module leaves null.
        pick(headers, null) { it.headers } ?: this.parsedModule?.decls?.filter { it.isHeader() }.orEmpty()
    }

    /**
     * Its effect and ability declarations: what a world's registry of them is built from the moment a
     * module is cached — so for a module read back, without decoding its interface.
     */
    val effectAndAbilityHeaders: List<com.mezze.language.parsedast.ParsedDecl> by lazy {
        keptHeaders ?: declarationHeaders.filter { it is com.mezze.language.parsedast.ParsedEffectDecl || it is com.mezze.language.parsedast.ParsedAbilityDecl }
    }

    /**
     * The body as held: in memory, or — once [releaseBody] let the typed half go — read back
     * from where it was kept when something asks for it. One field, so a reader sees one or
     * the other whole.
     */
    private class Held(
        val body: Lazy<Pair<TypedModule?, ParsedModule?>>,
        val released: Boolean,
        val parsed: ParsedModule? = null,
        /** The parsed module, when it is read apart from [body] (whose second is then not read). */
        val parsedApart: Lazy<ParsedModule?>? = null,
        /** For a released body: how it is read back, and its parsed module — so one read back can be let go again. */
        val reload: (() -> Pair<TypedModule?, ParsedModule?>?)? = null,
        val reloadParsed: (() -> ParsedModule?)? = null,
    )

    @Volatile
    private var held = Held(body ?: lazyOf(typedModule to parsedModule), released = false, parsedApart = parsed)

    /**
     * What importers read of the typed module without its declarations' bodies: its ability
     * declarations and impls (inherent ones too), effects, performers and exports. Kept when
     * the body is released, so importing the module never reads the body back.
     */
    @Volatile
    private var shell: TypedModule? = null

    /**
     * What `use` of this module whole gives, by the view of the sources it was
     * worked out in ([com.mezze.language.typechecker.ModuleResolver.checkEpoch])
     * and the qualifier it is imported under: the same for every importer, so
     * worked out once ([ImportResolver]).
     */
    internal val importedWhole = java.util.concurrent.ConcurrentHashMap<Pair<Long, String?>, ModuleImportContext>()

    val typedModule: TypedModule? get() = held.body.value.first
    /**
     * Its parsed module: as checked, read apart from the typed one, or — for a body read back from the
     * store, which keeps the typed module alone — the resolver's tree of it, kept with its stamp record.
     */
    val parsedModule: ParsedModule? get() = held.let { h -> if (h.parsedApart != null) h.parsedApart.value else h.body.value.second }
        ?: com.mezze.language.typechecker.ModuleResolver.getFromCache(com.mezze.language.typechecker.World.DEFAULT, modulePath)?.parsedModule

    /** Whether the parsed module is in memory now (asking for it would not read it back). */
    val parsedRead: Boolean get() = held.let { h -> !h.released && (h.parsedApart?.isInitialized() ?: h.body.isInitialized()) }

    /**
     * [typedModule] as importing reads it — its ability declarations and impls, effects,
     * performers and exports, the same as the whole module's — without reading back a
     * released body. Not for anything that reads declarations or the import list.
     */
    internal val typedShell: TypedModule? get() = shell ?: typedModule

    /** Whether the body has been read — for measuring what forces it. False again once released. */
    val bodyRead: Boolean get() = held.let { !it.released && it.body.isInitialized() }

    /**
     * Let go of the typed body held in memory: from now on [typedModule] reads it back with
     * [reload] — what it was kept as — the first time something asks. The parsed module stays:
     * the resolver holds the same tree. A body released already is released again with the
     * new [reload] (kept somewhere cheaper to hold), whether or not it was read back meanwhile.
     * Called by one thread at a time for a module: the one keeping it.
     */
    internal fun releaseBody(reload: () -> Pair<TypedModule?, ParsedModule?>?, reloadParsed: (() -> ParsedModule?)? = null) {
        val h = held
        if (!h.released) {
            if (!h.body.isInitialized()) return
            val (typed, _) = h.body.value
            typed ?: return
            shell = typed.copy(imports = emptyList(), decls = emptyList())
            // Worked out from the parsed module: kept, so letting it go never reads it back for them.
            declarationHeaders; effectAndAbilityHeaders
        }
        // The parsed module goes too: the resolver lets go of the same tree ([ModuleResolver.release]),
        // and a reader of either reads it back from where it was kept.
        held = Held(lazy { reload() ?: (null to null) }, released = true, parsed = null, parsedApart = reloadParsed?.let { lazy(it) },
            reload = reload, reloadParsed = reloadParsed)
    }

    /**
     * Let go of its typed and parsed modules if they were read from the store: they
     * are read from it again when next asked for. Between the compiles of a `mez dev`
     * session nothing of a program's bodies stays in the heap. What importing it
     * reads ([typedShell]) is kept. Nothing for a result made in memory, or released.
     */
    fun forgetBody() {
        val h = held
        if (h.released) {
            // Released, and read back since (a compile lowered it): let go again, read back the same way when next asked.
            val reload = h.reload ?: return
            if (!h.body.isInitialized() && h.parsedApart?.isInitialized() != true) return
            held = Held(lazy { reload() ?: (null to null) }, released = true, parsed = null, parsedApart = h.reloadParsed?.let { lazy(it) },
                reload = reload, reloadParsed = h.reloadParsed)
            return
        }
        val src = source ?: return
        val typedRead = h.body.isInitialized()
        if (!typedRead && h.parsedApart?.isInitialized() != true) return
        if (typedRead && shell == null) h.body.value.first?.let { shell = it.copy(imports = emptyList(), decls = emptyList()) }
        held = Held(lazy(src.first), released = false, parsedApart = lazy(src.second))
    }

    /** Whether [releaseBody] has let the typed body go. */
    val bodyReleased: Boolean get() = held.released
}
/** A type, ability or effect declaration: what [TypedModuleResult.declarationHeaders] keeps. */
internal fun com.mezze.language.parsedast.ParsedDecl.isHeader(): Boolean =
    this is com.mezze.language.parsedast.ParsedTypeDecl ||
        this is com.mezze.language.parsedast.ParsedAbilityDecl ||
        this is com.mezze.language.parsedast.ParsedEffectDecl

sealed class ImportResolutionResult {
    data class Success(
        val importContext: ModuleImportContext,
        val loadedModules: Map<ModulePath, TypedModuleResult>
    ) : ImportResolutionResult()

    data class Failure(
        val errors: List<ModuleError>,
        // The imports that DID resolve, and the modules loaded so far. Carried so
        // the typechecker can still build the body from what resolved — a bad
        // import no longer blanks the whole module (see TypeChecker's import
        // Failure branch); the declarations that don't need the missing symbol
        // still check, like a plain type error elsewhere in the module.
        val partialContext: ModuleImportContext = ModuleImportContext.empty(),
        val loadedModules: Map<ModulePath, TypedModuleResult> = emptyMap(),
        /** The `use` each of [errors] was met at, in the same order: null where none was. */
        val at: List<Loc?> = emptyList(),
    ) : ImportResolutionResult()
}

@kotlinx.serialization.Serializable
data class ModuleImportContext(
    val importedBindings: Map<String, ImportedBinding>,
    val importedTypes: Map<String, ParsedTypeDecl>,
    // #148: only names from explicit `use foo::{TypeName}` — alias acts as nominal wall
    // only if explicitly imported or locally declared; auto-imported types don't gate unification.
    val explicitlyImportedTypeNames: Set<String> = emptySet(),
    val importedAbilities: Map<String, ParsedAbilityDecl>,
    val importedEffects: Map<String, ParsedEffectDecl>,
    val importedImpls: Map<String, ParsedPerformerDecl>,
    val importedAbilityImpls: Map<Hash, ParsedImplAbilityDecl>,
    /**
     * The impls reachable past the imported modules, through their own imports: kept
     * as the modules that hold them, and asked by identity or ability ([ImplClosure]),
     * not copied in. Not part of what is stored: [allAbilityImpls] for a context kept.
     */
    @kotlinx.serialization.Transient val closureImpls: ImplClosure? = null,
    val effectsByHash: Map<Hash, ParsedEffectDecl> = emptyMap(),
    val abilitiesByHash: Map<Hash, ParsedAbilityDecl> = emptyMap(),
    /** Every ability an imported module declares, by identity: what an imported value's constraint is on, named here or not. */
    val moduleAbilitiesByHash: Map<Hash, ParsedAbilityDecl> = emptyMap(),
    val inherentImplOpReturnTypes: Map<Hash, Map<String, MezzeType>> = emptyMap(),
    // #230: without pre-inferred param types, imported impl ops get fresh TypeVars
    // instead of solver-discovered record types, causing spurious type matches.
    val inherentImplOpParamTypes: Map<Hash, Map<String, MezzeType>> = emptyMap(),
    // #181: without pre-inferred effect rows, imported impl methods that perform
    // effects appear pure across module boundaries.
    val inherentImplOpEffects: Map<Hash, Map<String, MezzeType.EffectRow>> = emptyMap(),
    // Cross-module `.decode {}` (target-directed codec): an imported inherent
    // impl op whose inferred type carries a `with FromJson 'a Str` (etc.)
    // constraint must re-surface that constraint at the call site, or the
    // concrete decode target never pins 'a and the codec derivation never fires.
    val inherentImplOpConstraints: Map<Hash, Map<String, List<MezzeType.FunctionAbilityConstraint>>> = emptyMap(),
    // Which ability each imported impl implements, keyed by the impl's own content
    // hash and resolved in the impl's OWN module, where the ability name is
    // unambiguous. By the time a consumer sees these, every module's impls have
    // been merged into one flat map and two modules may each declare `Show`.
    // Absent means "that module did not declare the ability it implements" (it
    // imported it); such an impl stays untagged and reachable by name, exactly as
    // before. See BUG 24.
    val abilityDeclHashByImpl: Map<Hash, Hash> = emptyMap(),
    // The declared identity of each imported INHERENT impl's target type, resolved
    // in the impl's OWN module. Read in the importer, a bare target name means
    // whichever same-named type the importer sees, so two modules' `impl Widget`
    // collided on one hash (or none) and dispatch fell back to the name.
    val inherentTargetHashByImpl: Map<Hash, Hash> = emptyMap(),
    // Performers that answer at COMPILE time (they raise `Comptime`): a `perform`
    // of one is folded during the build. Decided in the performer's own module,
    // from its typed bodies; see CompileTimePerformers.
    val compileTimePerformers: Set<Hash> = emptySet(),
    // The subset of those that leave `Comptime` to an outer handler
    // (`EvalCodebase`), as opposed to answering it themselves (`ComptimeEvalCodebase`).
    val comptimeLeavingPerformers: Set<Hash> = emptySet(),
    // Imported functions that ask the compiler a question and leave `<Comptime>`
    // to their caller: a call to one, under `ComptimeEval`, is answered at build.
    val askingFunctions: Set<Hash> = emptySet(),
    // The `#{ … }` metadata of every declaration an imported module exports, by
    // the declaration's identity. A use site names a declaration by hash, so this
    // is how `#{deprecated}` and the other author-written messages reach the
    // module that uses it. Metadata never affects a hash; it only travels here.
    val metadataByHash: Map<Hash, com.mezze.language.parsedast.ParsedMetadata> = emptyMap(),
    /**
     * The type names an import brings in by WRITING them: `use m::{ Widget }`, or
     * a re-export of one. A whole-module `use m` also puts `m`'s types into
     * [importedTypes] under their bare names (so `Widget` alone resolves after
     * `use m`), and so does a type an imported signature mentions — neither was
     * asked for by name. A written name outranks those: `use a` beside
     * `use f::{ Widget }` means f's Widget whichever line comes first.
     */
    val selectedTypeNames: Set<String> = emptySet(),
    /** The module each entry of [importedTypes] came from, to name the candidates of an ambiguity. */
    val typeOrigins: Map<String, String> = emptyMap(),
    /**
     * Bare type names that two imports bring in as DIFFERENT declarations, neither
     * by writing the name: the name → the modules declaring them. Such a name is
     * not in [importedTypes] — spelling it bare is an error that names both, and
     * the qualified spellings still resolve. Picking one would make the program's
     * meaning depend on the order of its `use` lines.
     */
    val ambiguousTypes: Map<String, Set<String>> = emptyMap(),
) {
    /**
     * [importedTypes] of `this` and [other] together, by the precedence of
     * [selectedTypeNames]: a written name outranks one that merely arrived; two
     * written names for different declarations are the resolver's import error
     * (the later is kept so checking can go on); two that merely arrived are
     * [ambiguousTypes]. One declaration reached twice is not a conflict.
     */
    private fun mergedTypes(other: ModuleImportContext): Triple<Map<String, ParsedTypeDecl>, Map<String, String>, Map<String, Set<String>>> {
        if (other.importedTypes.isEmpty() && other.ambiguousTypes.isEmpty()) return Triple(importedTypes, typeOrigins, ambiguousTypes)
        val types = LinkedHashMap(importedTypes)
        val origins = HashMap(typeOrigins)
        val ambiguous = HashMap<String, Set<String>>(ambiguousTypes)
        fun same(a: ParsedTypeDecl, b: ParsedTypeDecl) = a === b || a.contentHash != null && a.contentHash == b.contentHash
        fun originOf(ctx: ModuleImportContext, name: String, decl: ParsedTypeDecl) = ctx.typeOrigins[name] ?: decl.loc.file
        for ((name, decl) in other.importedTypes) {
            val written = name in other.selectedTypeNames
            val held = types[name]
            if (held == null) {
                val tied = ambiguous[name]
                if (tied != null && !written) { ambiguous[name] = tied + originOf(other, name, decl); continue }
                types[name] = decl; origins[name] = originOf(other, name, decl)
                if (written) ambiguous.remove(name)
                continue
            }
            if (same(held, decl)) continue
            val heldWritten = name in selectedTypeNames
            when {
                heldWritten && !written -> {}
                written && !heldWritten -> { types[name] = decl; origins[name] = originOf(other, name, decl) }
                written -> { types[name] = decl; origins[name] = originOf(other, name, decl) }
                else -> {
                    ambiguous[name] = setOf(origins[name] ?: held.loc.file, originOf(other, name, decl))
                    types.remove(name); origins.remove(name)
                }
            }
        }
        for ((name, modules) in other.ambiguousTypes) {
            if (name in selectedTypeNames) continue
            val held = types.remove(name)
            ambiguous[name] = (ambiguous[name] ?: emptySet()) + modules + listOfNotNull(held?.let { origins.remove(name) ?: it.loc.file })
        }
        return Triple(types, origins, ambiguous)
    }

    /**
     * This map with [other]'s entries over it, as `+` gives it — the same entries in the same order — without a
     * copy when either side is empty: a module's imports are merged one at a time, and most of what each brings
     * leaves most of these maps empty, so every import copied every map merged so far.
     */
    private fun <K, V> Map<K, V>.and(other: Map<K, V>): Map<K, V> = when {
        other.isEmpty() -> this
        isEmpty() -> other
        else -> this + other
    }

    private fun <T> Set<T>.and(other: Set<T>): Set<T> = when {
        other.isEmpty() -> this
        isEmpty() -> other
        else -> this + other
    }

    companion object {
        fun empty() = ModuleImportContext(
            importedBindings = emptyMap(),
            importedTypes = emptyMap(),
            importedAbilities = emptyMap(),
            importedEffects = emptyMap(),
            importedImpls = emptyMap(),
            importedAbilityImpls = emptyMap(),
        )
    }

    /** Every impl this context sees: the imported modules' own, then those past them. */
    fun allAbilityImpls(): Map<Hash, ParsedImplAbilityDecl> {
        val closure = closureImpls ?: return importedAbilityImpls
        val out = LinkedHashMap(importedAbilityImpls)
        for ((k, d) in closure.all()) out.putIfAbsent(k, d)
        return out
    }

    fun merge(other: ModuleImportContext): ModuleImportContext {
        if (other === this) return this
        val (types, origins, ambiguous) = mergedTypes(other)
        return ModuleImportContext(
            importedBindings = importedBindings.and(other.importedBindings),
            importedTypes = types,
            selectedTypeNames = selectedTypeNames.and(other.selectedTypeNames),
            typeOrigins = origins,
            ambiguousTypes = ambiguous,
            explicitlyImportedTypeNames = explicitlyImportedTypeNames.and(other.explicitlyImportedTypeNames),
            importedAbilities = importedAbilities.and(other.importedAbilities),
            importedEffects = importedEffects.and(other.importedEffects),
            importedImpls = importedImpls.and(other.importedImpls),
            importedAbilityImpls = importedAbilityImpls.and(other.importedAbilityImpls),
            closureImpls = closureImpls?.union(other.closureImpls) ?: other.closureImpls,
            effectsByHash = effectsByHash.and(other.effectsByHash),
            abilitiesByHash = abilitiesByHash.and(other.abilitiesByHash),
            moduleAbilitiesByHash = moduleAbilitiesByHash.and(other.moduleAbilitiesByHash),
            inherentImplOpReturnTypes = inherentImplOpReturnTypes.and(other.inherentImplOpReturnTypes),
            inherentImplOpParamTypes = inherentImplOpParamTypes.and(other.inherentImplOpParamTypes),
            inherentImplOpEffects = inherentImplOpEffects.and(other.inherentImplOpEffects),
            abilityDeclHashByImpl = abilityDeclHashByImpl.and(other.abilityDeclHashByImpl),
            inherentTargetHashByImpl = inherentTargetHashByImpl.and(other.inherentTargetHashByImpl),
            inherentImplOpConstraints = inherentImplOpConstraints.and(other.inherentImplOpConstraints),
            compileTimePerformers = compileTimePerformers.and(other.compileTimePerformers),
            comptimeLeavingPerformers = comptimeLeavingPerformers.and(other.comptimeLeavingPerformers),
            askingFunctions = askingFunctions.and(other.askingFunctions),
            metadataByHash = metadataByHash.and(other.metadataByHash),
        )
    }

}

@kotlinx.serialization.Serializable
data class ImportedBinding(
    val name: String,
    val originalName: String,
    val modulePath: String,
    val type: MezzeType,
    val isQualified: Boolean = false,
    val loc: Loc? = null,
    val contentHash: Hash,
    /** A value whose type keeps a constraint (`'a with Convert 'a Int`): its scheme's constraints, which each use settles. */
    val valueConstraints: List<com.mezze.language.typedast.TypedAbilityConstraint> = emptyList(),
)



/** How many modules or names a diagnostic lists before it says how many there are. */
internal const val MAX_LISTED = 12

private fun article(word: String) = if (word.firstOrNull() in setOf('a', 'e', 'i', 'o', 'u')) "an $word" else "a $word"

/** The import cycle [modulePath] is in, as [diagnostics] report it (`a -> b -> a`), if it is in one. */
private fun cycleOf(modulePath: String, diagnostics: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>): String? =
    diagnostics.firstNotNullOfOrNull { d ->
        val members = (d.metadata[com.mezze.language.typechecker.TypeChecker.IMPORT_CYCLE] as? List<*>)?.map { it.toString() }
        members?.takeIf { modulePath in it }?.let { (it + it.first()).joinToString(" -> ") }
    }

/**
 * [modulePath] failed as a whole, with [diagnostics] — nothing of it is imported: why, and where to look. An import
 * cycle it is in; or errors of its own no one declaration of it is the place of (one in a `use`, one with no place in
 * its file, or one that what failed with it cannot account for); or a module it imports, which failed so.
 */
private fun failedMessage(modulePath: String, diagnostics: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>): String {
    cycleOf(modulePath, diagnostics)?.let { return "Module '$modulePath' is in an import cycle ($it): nothing of it is imported until the cycle is broken" }
    // Its own errors, less its imports' failing: those are said where they are.
    val own = diagnostics.filter {
        (it.origin == null || it.origin.modulePath == modulePath) &&
            it.code != ErrorCode.M0804_MODULE_HAS_ERRORS && it.code != ErrorCode.M0802_CIRCULAR_DEPENDENCY
    }
    if (own.isEmpty()) {
        diagnostics.firstNotNullOfOrNull { d ->
            (d.metadata[com.mezze.language.typechecker.TypeChecker.IMPORT_CYCLE] as? List<*>)?.map { it.toString() }?.let { (it + it.first()).joinToString(" -> ") }
        }?.let { return "Module '$modulePath' imports a module in an import cycle ($it): nothing of it is imported until the cycle is broken" }
        val broken = diagnostics.mapNotNull { it.origin?.modulePath }.filter { it != modulePath }.distinct()
        return when (broken.size) {
            0 -> if (diagnostics.isEmpty()) "Module '$modulePath' failed to check: nothing of it is imported until it checks"
                else "Module '$modulePath' fails with the modules it imports: nothing of it is imported until they are fixed"
            1 -> "Module '$modulePath' fails with '${broken.single()}', which it imports: nothing of it is imported until that is fixed"
            else -> "Module '$modulePath' fails with the modules it imports (${broken.joinToString(", ") { "'$it'" }}): nothing of it is imported until they are fixed"
        }
    }
    val n = own.size
    val placed = own.firstOrNull { it.loc != null }?.loc
    val where = if (placed == null) "with no place in its file" else "(${placed.file}:${placed.startLine}:${placed.startCol}${if (n > 1) ", and more" else ""})"
    return "Module '$modulePath' has $n error${if (n == 1) "" else "s"} $where that no one declaration of it can be left out for: " +
        "nothing of it is imported until ${if (n == 1) "it is" else "they are"} fixed"
}

/** [modulePath] is incomplete: it, or modules it imports, have the syntax or type errors [all]. */
private fun incompleteMessage(modulePath: String, all: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>): String {
    // Its own errors, when it has any: what is missing of it is theirs. Else those of the modules it imports.
    val own = all.filter { it.origin == null || it.origin.modulePath == modulePath }
    val diagnostics = own.ifEmpty { all }
    val n = diagnostics.size
    val syntax = diagnostics.count { it.phase == "Parse" }
    fun count(k: Int, what: String) = "$k $what error${if (k == 1) "" else "s"}"
    val counted = when (syntax) {
        n -> count(n, "syntax")
        0 -> count(n, "type")
        else -> "${count(syntax, "syntax")} and ${count(n - syntax, "type")}"
    }
    val errors = counted +
        diagnostics.firstOrNull()?.loc?.let { " (${it.file}:${it.startLine}:${it.startCol}${if (n > 1) ", and more" else ""})" }.orEmpty()
    val broken = if (own.isNotEmpty()) emptyList() else diagnostics.mapNotNull { it.origin?.modulePath }.distinct()
    // What an importer is missing of it, and what it was checked against.
    val (missing, against) = when (syntax) {
        n -> "what does not parse there is missing from it until it is fixed" to "what parsed there"
        0 -> "its declarations that failed to check are missing until it is fixed" to "what checked there"
        else -> "what does not parse or check there is missing from it until it is fixed" to "what parsed and checked there"
    }
    return when {
        broken.isEmpty() || broken == listOf(modulePath) -> "Module '$modulePath' has $errors: $missing"
        broken.size == 1 -> "Module '$modulePath' imports '${broken.single()}', which has $errors: it was checked against $against"
        else -> "Module '$modulePath' imports modules with $errors (${broken.joinToString(", ") { "'$it'" }}): it was checked against $against"
    }
}

internal fun moduleNotFoundMessage(
    modulePath: String,
    searchPaths: List<String>,
    suggestion: String?,
    missing: ModuleError.MissingSegment?,
): String {
    if (missing == null) {
        return "Module not found: $modulePath." +
            (if (suggestion != null) " Did you mean '$suggestion'?" else "") +
            " Searched in: ${searchPaths.joinToString(", ")}"
    }
    missing.item?.let { (name, kind) ->
        // Not "Module not found": the path names something real, imported with the wrong form.
        return "'$name' is ${article(NameSuggest.kindLabel(kind, name))} in module '${missing.parentPath}', not a module: " +
            "import it with `use ${missing.parentPath}::{ $name }`"
    }
    if (missing.folder) {
        return "Module not found: $modulePath — it is a folder of modules, not a module. Import one of its modules, " +
            "e.g. `use $modulePath::${missing.siblings.firstOrNull() ?: "<module>"}`"
    }
    val where = if (missing.parentPath.isEmpty()) "there is no top-level module or folder '${missing.segment}'"
        else "'${missing.parentPath}' has no module or folder '${missing.segment}'"
    val fix = suggestion ?: missing.correctedPath
    return "Module not found: $modulePath — $where." +
        when {
            fix != null -> " Did you mean '$fix'?"
            missing.closest.isNotEmpty() -> " Did you mean ${NameSuggest.list(missing.closest.map { "'$it'" }, or = true)}?"
            else -> ""
        }
}

internal fun exportNotFoundMessage(
    modulePath: String,
    exportName: String,
    availableExports: List<String>,
    elsewhere: List<Pair<String, ExportedItemType>>,
): String {
    val close = NameSuggest.closest(exportName, availableExports, 3)
    return "'$exportName' is not found in module '$modulePath'" + when {
        close.isNotEmpty() -> ". Did you mean ${NameSuggest.list(close.map { "'$it'" }, or = true)}?" +
            (if (elsewhere.isNotEmpty()) " ('$exportName' itself is exported by '${elsewhere.first().first}')" else "")
        elsewhere.isNotEmpty() -> ". It is exported by ${NameSuggest.list(elsewhere.take(3).map { "'${it.first}'" }, or = true)}"
        else -> ""
    }
}
