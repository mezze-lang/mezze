package com.mezze.language.langservice.diagnostics

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.ParseException
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleError
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.TypedModule
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON output for `mez check --json`.
 *
 * Stable schema for tooling/CI consumers: one outer [CheckResultJson]
 * envelope, a flat list of [DiagnosticJson] entries that cover parse
 * errors, type errors, module errors, and warnings — all in the same
 * shape with optional fields for source-specific data.
 *
 * Field-level translation:
 *   - `ParseException` → `code`, `message`, `location` from `line/col/length`,
 *     `hints`, no `fixHints`/`metadata`.
 *   - `TypeCheckError` → all fields. `metadata: Map<String, Any>` is coerced
 *     to `JsonElement` per known value type (String, List<String>, Number,
 *     MezzeType, Set<String>). Unknown types fall through to `toString()`.
 *   - `ModuleError` → `code`, `message`, `hints`, `fixHints`. `loc` only on
 *     subclasses that carry one (`ExportNotFound`, `PrivateExport`); others
 *     get `location = null`.
 *   - `TypeChecker.TypeCheckWarning` → `severity = WARNING`, its code, hints, `fixHints` and `fixes`.
 *
 * Positions: see [POSITIONS], which every output carries as `positions`.
 * A `location` is 1-based and INCLUSIVE at both ends, as [Loc] is; a fix's
 * edits are half-open (end exclusive), so an insertion can be written.
 *
 * Exit codes preserved: 0 on OK, non-zero on errors. The JSON only
 * affects stdout formatting.
 */
object JsonDiagnosticFormatter {

    /** What every position in the output means — written into it, so a consumer need not guess. */
    const val POSITIONS: String =
        "line and col count from 1; col counts UTF-16 code units (a tab is 1). " +
            "A location's endLine:endCol is INCLUSIVE (its last character). " +
            "A fix edit replaces start..end with newText, end EXCLUSIVE; start == end inserts."

    private val json = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false   // omit nulls — consumers can default
    }

    fun render(result: CheckResultJson): String =
        json.encodeToString(CheckResultJson.serializer(), result)

    // ====================================================================
    // Conversion helpers — each error source → DiagnosticJson
    // ====================================================================

    fun fromParseException(e: ParseException): DiagnosticJson = DiagnosticJson(
        severity = Severity.ERROR,
        kind = ErrorKind.SYNTAX,
        code = e.code.takeIf { it != ErrorCode.UNCATEGORIZED }?.display(),
        message = e.errorMessage,
        location = SourceLocationJson(
            file = e.file,
            startLine = e.line,
            startCol = e.column,
            endLine = e.line,
            // Inclusive, like every other location: the error's last character.
            endCol = e.column + e.length.coerceAtLeast(1) - 1,
        ),
        hints = e.hints,
        fixHints = e.fixHints.map { it.toJson() },
        metadata = null,
        labels = labelsOf(e.labels),
        fixes = fixesOf(e.fixHints),
    )

    fun fromTypeCheckError(e: TypeCheckError): DiagnosticJson = DiagnosticJson(
        severity = Severity.ERROR,
        code = e.code.takeIf { it != ErrorCode.UNCATEGORIZED }?.display(),
        message = e.message,
        location = e.loc?.toJson(),
        hints = e.hints,
        fixHints = e.fixHints.map { it.toJson() },
        metadata = if (e.metadata.isEmpty()) null else coerceMetadata(e.metadata),
        fixes = fixesOf(e.fixHints),
        labels = labelsOf(e.labels),
    )

    /**
     * `TypeChecker.TypeCheckResult.Failure.errors` carries the result-style
     * inner class (`TypeChecker.TypeCheckError`), NOT the standalone
     * exception. Same field shapes, different declared type. Separate
     * converter avoids ambiguity at call sites.
     */
    fun fromTypeCheckError(e: TypeChecker.TypeCheckError): DiagnosticJson = DiagnosticJson(
        severity = Severity.ERROR,
        kind = ErrorKind.of(e),
        code = e.code.takeIf { it != ErrorCode.UNCATEGORIZED }?.display(),
        message = e.message,
        location = e.loc?.toJson(),
        hints = e.hints,
        fixHints = e.fixHints.map { it.toJson() },
        metadata = if (e.metadata.isEmpty()) null else coerceMetadata(e.metadata),
        related = e.related.takeIf { it.isNotEmpty() }?.map { it.toJson() },
        fixes = fixesOf(e.fixHints),
        labels = labelsOf(e.labels),
    )

    fun fromModuleError(e: ModuleError): DiagnosticJson = DiagnosticJson(
        severity = Severity.ERROR,
        kind = ErrorKind.IMPORT,
        code = e.code.takeIf { it != ErrorCode.UNCATEGORIZED }?.display(),
        message = e.message ?: e.javaClass.simpleName,
        location = extractModuleErrorLoc(e)?.toJson(),
        hints = e.hints,
        fixHints = e.fixHints.map { it.toJson() },
        metadata = null,
        fixes = fixesOf(e.fixHints),
    )

    fun fromWarning(w: TypeChecker.TypeCheckWarning): DiagnosticJson = DiagnosticJson(
        severity = Severity.WARNING,
        code = w.code?.display(),
        message = w.message,
        location = w.loc?.toJson(),
        hints = w.hints,
        fixHints = w.fixHints.map { it.toJson() },
        metadata = null,
        fixes = fixesOf(w.fixHints),
    )

    /**
     * Extract a [Loc] from a [ModuleError] subclass that carries one. Most
     * subclasses don't — ModuleNotFound, CircularDependency, etc. are
     * file-level by nature.
     */
    private fun extractModuleErrorLoc(e: ModuleError): Loc? = when (e) {
        is ModuleError.ExportNotFound -> e.loc
        is ModuleError.PrivateExport -> e.loc
        is ModuleError.BuiltinImport -> e.loc
        // Set when the importer could tell which segment of the path is wrong.
        is ModuleError.ModuleNotFound -> e.loc
        else -> null
    }

    // ====================================================================
    // Top-level builders — wrap a list of diagnostics in a CheckResultJson
    // ====================================================================

    fun ok(file: String?, app: String?, typedModule: TypedModule?, warnings: List<TypeChecker.TypeCheckWarning>): CheckResultJson {
        val bindings = typedModule?.decls?.filterIsInstance<TypedLetDecl>()?.map { it.toBindingJson() }
            ?: emptyList()
        val warningDiags = warnings.map { fromWarning(it) }
        return CheckResultJson(
            // Warnings do not fail a check — the same rule `errors` applies.
            status = Status.OK,
            file = file,
            app = app,
            summary = SummaryJson(errors = 0, syntaxErrors = 0, importErrors = 0, typeErrors = 0, warnings = warningDiags.size),
            diagnostics = warningDiags,
            bindings = bindings,
        )
    }

    fun errors(file: String?, app: String?, diagnostics: List<DiagnosticJson>): CheckResultJson {
        val errorCount = diagnostics.count { it.severity == Severity.ERROR }
        val warningCount = diagnostics.count { it.severity == Severity.WARNING }
        val kinds = diagnostics.filter { it.severity == Severity.ERROR }.groupingBy { it.kind ?: ErrorKind.of(it.code) }.eachCount()
        return CheckResultJson(
            status = if (errorCount == 0) Status.OK else Status.ERRORS,
            file = file,
            app = app,
            summary = SummaryJson(
                errors = errorCount,
                syntaxErrors = kinds[ErrorKind.SYNTAX] ?: 0,
                importErrors = kinds[ErrorKind.IMPORT] ?: 0,
                typeErrors = kinds[ErrorKind.TYPE] ?: 0,
                warnings = warningCount,
            ),
            diagnostics = diagnostics,
            bindings = emptyList(),
        )
    }

    // ====================================================================
    // Loc / FixHint / metadata → JSON
    // ====================================================================

    private fun Loc.toJson(): SourceLocationJson = SourceLocationJson(
        file = file,
        startLine = startLine,
        startCol = startCol,
        endLine = endLine,
        endCol = endCol,
    )

    /** [this] edit as a text edit: its span replaced, or its text put just before or after it. */
    private fun FixHint.Edit.toJson(): TextEditJson = when (at) {
        FixHint.Placement.REPLACE -> loc.replaceWith(newText)
        FixHint.Placement.BEFORE -> loc.insertBefore(newText)
        FixHint.Placement.AFTER -> loc.insertAfter(newText)
    }

    /** Just after [this] span: the exclusive end an edit of it is written with. */
    private fun Loc.after(): PositionJson = PositionJson(endLine, endCol + 1)
    private fun Loc.start(): PositionJson = PositionJson(startLine, startCol)
    private fun Loc.replaceWith(text: String) = TextEditJson(file, start(), after(), text)
    private fun Loc.insertBefore(text: String) = TextEditJson(file, start(), start(), text)
    private fun Loc.insertAfter(text: String) = TextEditJson(file, after(), after(), text)

    /**
     * The fixes [hints] spell out exactly, each as the edits that make it — what
     * an editor's quick fix applies, so a tool can apply it the same way. A hint
     * whose edit needs more than its span (an import's place among the `use`s, a
     * handler to wrap the code in, a declaration in another file) has none; its
     * data is still in [DiagnosticJson.fixHints].
     */
    fun fixesOf(hints: List<FixHint>): List<FixJson> = hints.flatMap { h ->
        when (h) {
            is FixHint.Rename -> h.candidates.map { c -> FixJson("Replace with `$c`", listOf(h.loc.replaceWith(c))) }
            is FixHint.RemoveRange -> listOf(FixJson(h.label, listOf(h.loc.replaceWith(""))))
            is FixHint.WrapInConstructor -> listOf(
                FixJson("Wrap in `${h.constructor}`", listOf(h.loc.insertBefore("${h.constructor} { "), h.loc.insertAfter(" }"))),
            )
            is FixHint.WrapInMethodCall -> h.methods.map { m -> FixJson("Append `.$m {}`", listOf(h.loc.insertAfter(".$m {}"))) }
            is FixHint.Suggestion -> listOf(FixJson(h.message, h.edits.map { it.toJson() }))
            is FixHint.Import, is FixHint.WrapInPerform, is FixHint.AddEffectToAnnotation,
            is FixHint.AddPub, is FixHint.FillMatchArms -> emptyList()
        }
    }

    private fun FixHint.toJson(): FixHintJson = when (this) {
        is FixHint.Rename -> FixHintJson.Rename(loc.toJson(), candidates)
        is FixHint.Import -> FixHintJson.Import(loc.toJson(), name, candidateModules)
        is FixHint.WrapInPerform -> FixHintJson.WrapInPerform(loc.toJson(), effectName, candidatePerformers)
        is FixHint.AddEffectToAnnotation -> FixHintJson.AddEffectToAnnotation(loc.toJson(), effectName)
        is FixHint.AddPub -> FixHintJson.AddPub(loc.toJson(), declModulePath, declName)
        is FixHint.FillMatchArms -> FixHintJson.FillMatchArms(loc.toJson(), missingConstructors)
        is FixHint.RemoveRange -> FixHintJson.RemoveRange(loc.toJson(), label)
        is FixHint.WrapInConstructor -> FixHintJson.WrapInConstructor(loc.toJson(), constructor)
        is FixHint.WrapInMethodCall -> FixHintJson.WrapInMethodCall(loc.toJson(), methods)
        is FixHint.Suggestion -> FixHintJson.Suggestion(loc.toJson(), message, edits.map { it.toJson() })
    }

    /** [labels] as written: each span (inclusive, as a `location`), what it says, and whether it is the primary one. */
    fun labelsOf(labels: List<com.mezze.language.parsedast.diagnostics.Label>): List<LabelJson>? =
        labels.takeIf { it.isNotEmpty() }?.map { LabelJson(it.loc.toJson(), it.message, it.primary) }

    /**
     * Coerce `TypeCheckError.metadata: Map<String, Any>` values to
     * [JsonElement] based on observed shapes (String, Int, Boolean,
     * List<String>, Map keyed by String, MezzeType). Unknown types are
     * stringified via `toString()` rather than dropped — better to leak
     * a stringified value than to silently lose information.
     */
    private fun coerceMetadata(metadata: Map<String, Any>): Map<String, JsonElement> =
        metadata.mapValues { (_, v) -> coerceValue(v) }

    private fun coerceValue(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is String -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is com.mezze.language.ast.MezzeType -> JsonPrimitive(prettyPrintType(v))
        is List<*> -> JsonArray(v.map { coerceValue(it) })
        is Set<*> -> JsonArray(v.map { coerceValue(it) })
        is Map<*, *> -> kotlinx.serialization.json.JsonObject(
            v.entries.associate { (k, vv) -> k.toString() to coerceValue(vv) }
        )
        else -> JsonPrimitive(v.toString())
    }

    private fun TypedLetDecl.toBindingJson(): BindingJson = BindingJson(
        name = name,
        type = prettyPrintType(scheme.type),
        isPublic = isPublic,
        location = loc.toJson(),
    )
}

// ============================================================================
// DATA MODELS — the JSON schema for `mez check --json`
// ============================================================================

@Serializable
enum class Status { @SerialName("ok") OK, @SerialName("errors") ERRORS }

@Serializable
enum class Severity { @SerialName("error") ERROR, @SerialName("warning") WARNING }

@Serializable
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
data class CheckResultJson(
    val status: Status,
    /** Set in single-file mode (`mez check file.mz`). */
    val file: String? = null,
    /** Set in project mode (`mez check` or `mez check --app NAME`). */
    val app: String? = null,
    val summary: SummaryJson,
    val diagnostics: List<DiagnosticJson>,
    /** Inferred top-level let bindings — only populated on success. */
    val bindings: List<BindingJson> = emptyList(),
    /** What a line, a column and an end mean in this output: [JsonDiagnosticFormatter.POSITIONS]. Always written. */
    @kotlinx.serialization.EncodeDefault
    val positions: String = JsonDiagnosticFormatter.POSITIONS,
)

/**
 * The counts of a check. [errors] is every error; [syntaxErrors], [importErrors] and [typeErrors]
 * split it by [ErrorKind], an imported module's syntax errors among the syntax errors.
 */
@Serializable
data class SummaryJson(
    val errors: Int,
    val syntaxErrors: Int,
    val importErrors: Int,
    val typeErrors: Int,
    val warnings: Int,
)

/** What kind of mistake an error is, as a check's summary counts it. */
enum class ErrorKind(val label: String) {
    /** The code does not parse: in the file checked or in a module it imports. */
    SYNTAX("syntax"),
    /** A `use` that cannot be satisfied: a module not found, a name it does not export, one that did not parse there. */
    IMPORT("import"),
    /** Everything else the checker finds. */
    TYPE("type");

    companion object {
        /** A checker error's kind: a syntax error it carries from a module (phase `Parse`) or a `P` code is syntax; an `M` code, import. */
        fun of(e: TypeChecker.TypeCheckError): ErrorKind =
            if (e.phase == "Parse") SYNTAX else of(e.code.takeIf { it != ErrorCode.UNCATEGORIZED }?.display())

        /** The kind a displayed code ([ErrorCode.display]) names; an error without one is a type error. */
        fun of(code: String?): ErrorKind = when (code?.firstOrNull()) {
            'P' -> SYNTAX
            'M' -> IMPORT
            else -> TYPE
        }

        /** `1 syntax + 2 type`: each kind of [errors] there is, in this order. */
        fun breakdown(counts: Map<ErrorKind, Int>): String =
            entries.mapNotNull { k -> counts[k]?.takeIf { it > 0 }?.let { "$it ${k.label}" } }.joinToString(" + ")
    }
}

@Serializable
data class DiagnosticJson(
    val severity: Severity,
    /** What [JsonDiagnosticFormatter.errors] counts this error as; not written (the summary carries it). */
    @kotlinx.serialization.Transient
    val kind: ErrorKind? = null,
    /** Stable error code (e.g. "T0201", "M0801"). Null for warnings and
     *  for errors that haven't yet been migrated off `UNCATEGORIZED`. */
    val code: String? = null,
    val message: String,
    val location: SourceLocationJson? = null,
    val hints: List<String> = emptyList(),
    val fixHints: List<FixHintJson> = emptyList(),
    /** Source-specific structured data (e.g. `field`, `availableFields`).
     *  Only populated for `TypeCheckError`s that attach metadata. */
    val metadata: Map<String, JsonElement>? = null,
    /** Further places the diagnostic is about, after [location] — an import
     *  cycle's other `use`s. Omitted when there are none. */
    val related: List<SourceLocationJson>? = null,
    /** Ready-to-apply fixes: each a title and the exact edits that make it.
     *  Omitted when there are none. See [JsonDiagnosticFormatter.fixesOf]. */
    val fixes: List<FixJson> = emptyList(),
    /** Spans with what the diagnostic says at each (`"`n` is Str here"`), the
     *  primary one marked. Omitted when there are none. */
    val labels: List<LabelJson>? = null,
)

/** One labelled span of a diagnostic: where (inclusive, as a location), what it says there, and whether it is the span that is wrong. */
@Serializable
data class LabelJson(
    val location: SourceLocationJson,
    val message: String,
    val primary: Boolean,
)

/** A place to edit at: 1-based line and column, the column in UTF-16 code units. */
@Serializable
data class PositionJson(val line: Int, val col: Int)

/** Replace [start] up to (not including) [end] with [newText]; [start] == [end] inserts. */
@Serializable
data class TextEditJson(
    val file: String? = null,
    val start: PositionJson,
    val end: PositionJson,
    val newText: String,
)

/** One fix of a diagnostic: what an editor would title it, and its edits, applied together. */
@Serializable
data class FixJson(val title: String, val edits: List<TextEditJson>)

/** A span: 1-based, INCLUSIVE at both ends (endCol is the span's last character). */
@Serializable
data class SourceLocationJson(
    /** Absolute or project-relative path; may be null when the parser had
     *  no file context (rare). */
    val file: String? = null,
    val startLine: Int,
    val startCol: Int,
    val endLine: Int,
    val endCol: Int,
)

/**
 * Polymorphic fix-hint shape. Each variant carries the data needed to
 * apply the fix without re-deriving it from the message. `kind`
 * discriminator on the wire so consumers dispatch by string.
 */
@Serializable
sealed class FixHintJson {
    abstract val loc: SourceLocationJson

    @Serializable
    @SerialName("Rename")
    data class Rename(
        override val loc: SourceLocationJson,
        val candidates: List<String>,
    ) : FixHintJson()

    @Serializable
    @SerialName("Import")
    data class Import(
        override val loc: SourceLocationJson,
        val name: String,
        val candidateModules: List<String>,
    ) : FixHintJson()

    @Serializable
    @SerialName("WrapInPerform")
    data class WrapInPerform(
        override val loc: SourceLocationJson,
        val effectName: String,
        val candidatePerformers: List<String>,
    ) : FixHintJson()

    @Serializable
    @SerialName("AddEffectToAnnotation")
    data class AddEffectToAnnotation(
        override val loc: SourceLocationJson,
        val effectName: String,
    ) : FixHintJson()

    @Serializable
    @SerialName("AddPub")
    data class AddPub(
        override val loc: SourceLocationJson,
        val declModulePath: String,
        val declName: String,
    ) : FixHintJson()

    @Serializable
    @SerialName("FillMatchArms")
    data class FillMatchArms(
        override val loc: SourceLocationJson,
        val missingConstructors: List<String>,
    ) : FixHintJson()

    @Serializable
    @SerialName("RemoveRange")
    data class RemoveRange(
        override val loc: SourceLocationJson,
        val label: String,
    ) : FixHintJson()

    @Serializable
    @SerialName("WrapInConstructor")
    data class WrapInConstructor(
        override val loc: SourceLocationJson,
        val constructor: String,
    ) : FixHintJson()

    @Serializable
    @SerialName("WrapInMethodCall")
    data class WrapInMethodCall(
        override val loc: SourceLocationJson,
        val methods: List<String>,
    ) : FixHintJson()

    /** A fix as code: what it does, and its exact [edits] (as in `fixes`), made together. [loc] is the first edit's span. */
    @Serializable
    @SerialName("Suggestion")
    data class Suggestion(
        override val loc: SourceLocationJson,
        val message: String,
        val edits: List<TextEditJson>,
    ) : FixHintJson()
}

@Serializable
data class BindingJson(
    val name: String,
    val type: String,
    val isPublic: Boolean,
    val location: SourceLocationJson,
)
