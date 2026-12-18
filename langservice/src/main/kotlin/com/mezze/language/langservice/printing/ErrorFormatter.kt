package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parsedast.diagnostics.Label
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.typechecker.*
import com.mezze.language.typechecker.module.ModuleError

object ErrorFormatter {
    // Colour the diagnostic HEADLINE (error red, warning yellow), the way rustc
    // and clang do, so a failure reads at a glance in check/dev/build. On only
    // when stderr is a real terminal and NO_COLOR is unset — so piped output,
    // CI logs, and the unit tests (no console under gradle) stay plain text and
    // assert on the wording unchanged.
    private val useColor: Boolean =
        System.getenv("NO_COLOR") == null &&
            System.getenv("TERM") != "dumb" &&
            System.console() != null
    private const val ESC = "\u001b"
    private fun errorHead(s: String): String = if (useColor) "$ESC[1;31m$s$ESC[0m" else s
    private fun warnHead(s: String): String = if (useColor) "$ESC[1;33m$s$ESC[0m" else s

    /** What a warning's headline is put between, as [formatWarningIn] writes it: a colour and its reset, or nothing. */
    val warningHeadStart: String get() = if (useColor) "$ESC[1;33m" else ""
    val warningHeadEnd: String get() = if (useColor) "$ESC[0m" else ""

    /**
     * A warning, in the same shape as an error: `warning[W0501]: …`, where it
     * is, and the line. Without this the CLI only ever counted warnings.
     */
    fun formatWarning(warning: TypeChecker.TypeCheckWarning, sourceCode: String? = null): String =
        formatWarningIn(warning, sourceCode?.let(SourceContext::linesOf))

    /** [formatWarning] against a source already split into [lines]: what the warnings of one module share. */
    fun formatWarningIn(warning: TypeChecker.TypeCheckWarning, lines: List<String>?): String =
        formatWarningIn(warning, lines?.let { SourceContext.Lines.of(it) })

    /** [formatWarning] against a source's [lines], each made when asked for. */
    fun formatWarningIn(warning: TypeChecker.TypeCheckWarning, lines: SourceContext.Lines?): String = buildString {
        val code = warning.code?.let { "[${it.display()}]" } ?: ""
        appendLine(warnHead("warning$code: ${warning.message}"))
        val loc = warning.loc
        if (loc != null) {
            appendLine("  --> ${loc.file.ifEmpty { "<input>" }}:${loc.startLine}:${loc.startCol}")
            if (lines != null) append(SourceContext.formatCodeSnippet(lines, loc))
        }
        for (hint in warning.hints) appendLine("  = hint: $hint")
        // A warning's fix as code, drawn as an error's is: `help:` and the lines as the fix makes them.
        for (fix in warning.fixHints.filterIsInstance<FixHint.Suggestion>()) {
            val here = fix.edits.filter { it.loc.file == fix.loc.file || it.loc.file.isEmpty() }
            val shown = lines?.let { SourceContext.formatSuggestion(it, here) }.orEmpty()
            if (shown.isEmpty()) appendLine("help: ${fix.message}: `${fix.edits.first().newText}`")
            else {
                appendLine("help: ${fix.message}")
                append(shown)
            }
        }
    }.trim()

    /**
     * A check result's diagnostic against [sourceCode] (the text of the file its
     * `loc` is in): headline, where, the code frame with its labels, hints, fixes.
     * A label in another file is shown from that file when [sourceOf] can read it.
     */
    fun format(
        error: TypeChecker.TypeCheckError,
        sourceCode: String? = null,
        colorize: Boolean = false,
        sourceOf: (String) -> String? = { null },
    ): String {
        val migratedCode = error.code.takeIf { it != ErrorCode.UNCATEGORIZED }
        val bracket = if (migratedCode != null) "[${migratedCode.display()}]" else "[${error.phase}]"
        return render(
            "error$bracket: ${error.message}", error.loc, error.allLabels(), error.hints, error.fixHints,
            sourceCode, sourceOf, { it }, style(colorize),
        )
    }

    /**
     * A diagnostic of a check's result, as the CLI prints it. The checked module's
     * own is shown against [sourceCode]; one an import reported, against its own
     * file — read here, once per file through [files] — and named from the working
     * directory. An import cycle's further `use`s follow its first.
     */
    fun formatReported(
        error: TypeChecker.TypeCheckError,
        sourceCode: String?,
        files: MutableMap<String, String?> = HashMap(),
    ): String {
        fun read(file: String): String? = files.getOrPut(file) {
            try { com.mezze.language.parsedast.SourcePaths.resolve(file, null).toFile().takeIf { it.isFile }?.readText() } catch (_: Exception) { null }
        }
        val own = error.origin == null
        val loc = error.loc
        val migratedCode = error.code.takeIf { it != ErrorCode.UNCATEGORIZED }
        return render(
            "error${migratedCode?.let { "[${it.display()}]" } ?: codeSlot(error.errorType)}: ${error.message}",
            loc, error.allLabels(), error.hints, error.fixHints,
            if (own || loc == null) sourceCode else read(loc.file),
            ::read,
            { file -> if (own && file == loc?.file) file else displayPath(file) },
            style(false),
        )
    }

    /** [file] from the working directory, where it is under it; as given otherwise. */
    fun displayPath(file: String): String = try {
        val path = java.nio.file.Paths.get(file)
        val cwd = java.nio.file.Paths.get("").toAbsolutePath()
        if (path.isAbsolute && path.startsWith(cwd)) cwd.relativize(path).toString() else file
    } catch (_: Exception) {
        file
    }

    /**
     * A diagnostic thrown as a [TypeCheckError] against [sourceCode] (the text of
     * the file its `loc` is in): headline, where, the code frame with its labels,
     * hints, fixes. [related] are further unlabelled places, each with its file's
     * text when known; a label in another file is read through [sourceOf].
     */
    fun format(
        error: TypeCheckError,
        sourceCode: String? = null,
        colorize: Boolean = false,
        /** Further places the diagnostic is about, each with its file's text when known. */
        related: List<Pair<Loc, String?>> = emptyList(),
        sourceOf: (String) -> String? = { null },
    ): String {
        val migratedCode = error.code.takeIf { it != ErrorCode.UNCATEGORIZED }
        val texts = related.associate { (at, text) -> at.file to text }
        return render(
            "error${migratedCode?.let { "[${it.display()}]" } ?: codeSlot(error.errorType)}: ${error.message}",
            error.loc, error.labels + related.map { Label(it.first) }, error.hints, error.fixHints,
            sourceCode, { texts[it] ?: sourceOf(it) }, { it }, style(colorize),
        )
    }

    /** The bracket after `error` of a diagnostic without a code: its kind, unless that is GENERAL. */
    private fun codeSlot(errorType: ErrorType): String = if (errorType == ErrorType.GENERAL) "" else
        "[" + errorType.name.split('_').joinToString(" ") { it.lowercase().replaceFirstChar { c -> c.uppercase() } } + "]"

    internal fun style(colorize: Boolean) = if (colorize || useColor) SourceContext.Style.ERROR else SourceContext.Style.PLAIN

    /**
     * The one layout of every diagnostic with a place, Rust's:
     *
     *     error[T0201]: <headline>
     *       --> file:line:col
     *        |
     *      5 |   let n = "4"
     *        |           --- secondary label
     *      6 |   f { x = n }
     *        |           ^ primary label
     *        |
     *       --> other.mz:3:3          (a label in another file: a frame of its own)
     *        |
     *        ...
     *       = hint: <prose hint>
     *     help: <a fix's message>
     *        |
     *      6 |   f { x = int::from_str { s = n } }
     *        |           ~~~~~~~~~~~~~~~~~~~~~~~
     *
     * [loc] is the primary span, underlined `^` whether or not a primary label
     * says something at it. A frame needs its file's text: [source] for [loc]'s
     * file, [sourceOf] for any other; without it the `-->` line stands alone.
     * [display] is how a file is named in a `-->` line. Only a
     * [FixHint.Suggestion] is printed; the other fixes are an editor's.
     */
    internal fun render(
        headline: String,
        loc: Loc?,
        labels: List<Label>,
        hints: List<String>,
        fixHints: List<FixHint>,
        source: String?,
        sourceOf: (String) -> String?,
        display: (String) -> String,
        style: SourceContext.Style,
        /** The place the `-->` line names, when not [loc]: a parse error's own, beside its "end of file" span. */
        arrow: Loc? = loc,
    ): String = buildString {
        appendLine(errorHead(headline))
        val home = loc?.file
        fun inHome(at: Loc) = home == null || at.file == home || at.file.isEmpty()
        fun textOf(file: String): String? = if (home != null && file == home) source else sourceOf(file)
        fun lines(text: String) = SourceContext.Lines.of(SourceContext.linesOf(text))
        // A file under the working directory is named from it, whoever reported it: parse, type and import errors alike.
        fun where(at: Loc) = "  --> ${displayPath(display(at.file)).ifEmpty { "<input>" }}:${at.startLine}:${at.startCol}"
        if (loc != null) {
            appendLine(where(arrow ?: loc))
            if (source != null) {
                val own = labels.filter { inHome(it.loc) }
                val primary = if (own.any { it.primary && it.loc == loc }) emptyList() else listOf(Label.primary(loc))
                append(SourceContext.formatFrame(lines(source), primary + own, style = style))
            }
        }
        // Each other file's labels: a frame of their own, in the order they are first met.
        for ((file, theirs) in labels.filterNot { loc != null && inHome(it.loc) }.groupBy { it.loc.file }) {
            appendLine(where(theirs.first().loc))
            val text = textOf(file) ?: continue
            append(SourceContext.formatFrame(lines(text), theirs, contextLines = 0, style = style))
        }
        for (hint in hints) appendLine("  = hint: $hint")
        for (fix in fixHints.filterIsInstance<FixHint.Suggestion>()) {
            val text = if (loc != null && inHome(fix.loc)) source else textOf(fix.loc.file)
            // The edits in the fix's own file; an edit elsewhere is an editor's to make.
            val here = fix.edits.filter { it.loc.file == fix.loc.file || it.loc.file.isEmpty() }
            val shown = text?.let { SourceContext.formatSuggestion(lines(it), here, style) }.orEmpty()
            if (shown.isEmpty()) appendLine("${style.help("help")}: ${fix.message}: `${fix.edits.first().newText}`")
            else {
                appendLine("${style.help("help")}: ${fix.message}")
                append(shown)
            }
        }
    }.trim()

    /**
     * A [com.mezze.language.parsedast.diagnostics.MezzeDiagnostic], in the layout
     * of [render]: its labels in the frame, and each note as a secondary label at
     * its place (in its own file's frame when [sourceOf] can read that file).
     */
    fun formatDiagnostic(
        diag: com.mezze.language.parsedast.diagnostics.MezzeDiagnostic,
        sourceCode: String? = null,
        sourceOf: (String) -> String? = { null },
    ): String = render(
        "error[${diag.code.display()}]: ${diag.message}", diag.loc,
        diag.labels + diag.notes.map { Label.secondary(it.loc, it.message) }, diag.hints, diag.fixHints,
        sourceCode, sourceOf, { it }, style(false),
    )

        fun formatModuleError(error: ModuleError): String {
        return when (error) {
            is ModuleError.ModuleNotFound -> formatModuleNotFoundError(error)
            is ModuleError.CircularDependency -> formatModuleCircularDependencyError(error)
            is ModuleError.ParseError -> formatModuleParseError(error)
            is ModuleError.AmbiguousModule -> renderModuleError(error)
            // Two imports binding DIFFERENT declarations to one name. Its own
            // message already names both modules and the hint says what to do,
            // so the shared renderer carries it.
            is ModuleError.AmbiguousImportedName -> renderModuleError(error)
            is ModuleError.ImportError -> formatModuleImportError(error)
            is ModuleError.ImportedModuleFailed -> renderModuleError(error)
            is ModuleError.ImportedModuleIncomplete -> renderModuleError(error)
            is ModuleError.UnparsedImport -> renderModuleError(error, error.loc)
            is ModuleError.ExportNotFound -> formatModuleExportNotFoundError(error)
            is ModuleError.PrivateExport -> formatModulePrivateExportError(error)
            is ModuleError.BuiltinImport -> renderModuleError(error, error.loc)
            is ModuleError.InternalModuleAccess -> formatModuleInternalModuleAccessError(error)
        }
    }
        private fun renderModuleError(
        error: ModuleError,
        loc: Loc? = null,
    ): String = buildString {
        appendLine(errorHead("error[${error.code.display()}]: ${error.message}"))

        if (loc != null) {
            val fileInfo = displayPath(loc.file).ifEmpty { "<input>" }
            appendLine("  --> $fileInfo:${loc.startLine}:${loc.startCol}")

            if (loc.file.isNotEmpty()) {
                try {
                    // A project-relative name: the file under the project it names.
                    val file = com.mezze.language.parsedast.SourcePaths.resolve(loc.file, null).toFile()
                    if (file.exists()) {
                        val src = file.readText()
                        append(SourceContext.formatCodeSnippet(src, loc))
                    }
                } catch (_: Exception) {
                }
            }
        }

        for (hint in error.hints) {
            appendLine("  = hint: $hint")
        }
    }.trimEnd()

    private fun formatModuleNotFoundError(error: ModuleError.ModuleNotFound): String =
        renderModuleError(error, error.loc)

    private fun formatModuleCircularDependencyError(error: ModuleError.CircularDependency): String =
        renderModuleError(error, error.uses.firstOrNull())

    private fun formatModuleParseError(error: ModuleError.ParseError): String =
        renderModuleError(error)

    private fun formatModuleImportError(error: ModuleError.ImportError): String =
        renderModuleError(error)

    private fun formatModuleExportNotFoundError(error: ModuleError.ExportNotFound): String =
        renderModuleError(error, error.loc)

    private fun formatModulePrivateExportError(error: ModuleError.PrivateExport): String =
        renderModuleError(error, error.loc)

    private fun formatModuleInternalModuleAccessError(error: ModuleError.InternalModuleAccess): String =
        renderModuleError(error, error.loc)
}
