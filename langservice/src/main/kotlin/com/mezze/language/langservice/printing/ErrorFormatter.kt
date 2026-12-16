package com.mezze.language.langservice.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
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
    }.trim()

        fun format(
        error: TypeChecker.TypeCheckError,
        sourceCode: String? = null,
        colorize: Boolean = false
    ): String {
        return buildString {
            val migratedCode = error.code.takeIf {
                it != ErrorCode.UNCATEGORIZED
            }
            val bracket = if (migratedCode != null) {
                "[${migratedCode.display()}]"
            } else {
                "[${error.phase}]"
            }
            appendLine(errorHead("error$bracket: ${error.message}"))

            // Bind to a local: `loc` is a nullable public property on a type in
            // another module (:typechecker), so Kotlin won't smart-cast it after
            // the null check across the module boundary.
            val loc = error.loc
            if (loc != null) {
                val fileInfo = loc.file.ifEmpty { "<input>" }
                appendLine("  --> $fileInfo:${loc.startLine}:${loc.startCol}")
            }

            if (sourceCode != null && loc != null) {
                append(SourceContext.formatCodeSnippet(sourceCode, loc))
            }

            for (hint in error.hints) {
                appendLine("  = hint: $hint")
            }
        }.trim()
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
        return format(
            TypeCheckError(error.message, loc?.let { if (own) it else it.copy(file = displayPath(it.file)) }, error.errorType, error.metadata, error.code, error.hints),
            if (own || loc == null) sourceCode else read(loc.file),
            related = error.related.map { it.copy(file = displayPath(it.file)) to read(it.file) },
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

        fun format(
        error: TypeCheckError,
        sourceCode: String? = null,
        colorize: Boolean = false,
        /** Further places the diagnostic is about, each with its file's text when known. */
        related: List<Pair<Loc, String?>> = emptyList(),
    ): String {
        return buildString {
            val migratedCode = error.code.takeIf {
                it != ErrorCode.UNCATEGORIZED
            }
            val codeSlot = when {
                migratedCode != null -> "[${migratedCode.display()}]"
                error.errorType == ErrorType.GENERAL -> ""
                else -> {
                    val human = error.errorType.name.split('_').joinToString(" ") {
                        it.lowercase().replaceFirstChar { c -> c.uppercase() }
                    }
                    "[$human]"
                }
            }
            appendLine(errorHead("error$codeSlot: ${error.message}"))

            val location = error.loc
            if (location != null) {
                val fileInfo = location.file.ifEmpty { "<input>" }
                appendLine("  --> $fileInfo:${location.startLine}:${location.startCol}")
            }

            if (sourceCode != null && location != null) {
                append(SourceContext.formatCodeSnippet(sourceCode, location))
            }

            for ((at, text) in related) {
                appendLine("  --> ${at.file.ifEmpty { "<input>" }}:${at.startLine}:${at.startCol}")
                if (text != null) append(SourceContext.formatCodeSnippet(text, at))
            }

            for (hint in error.hints) {
                appendLine("  = hint: $hint")
            }
        }.trim()
    }

        fun formatDiagnostic(
        diag: com.mezze.language.parsedast.diagnostics.MezzeDiagnostic,
        sourceCode: String? = null,
    ): String = buildString {
        val codeStr = diag.code.display()
        appendLine(errorHead("error[$codeStr]: ${diag.message}"))

        val loc = diag.loc
        val fileInfo = loc.file.ifEmpty { "<input>" }
        appendLine("  --> $fileInfo:${loc.startLine}:${loc.startCol}")

        if (sourceCode != null) {
            append(SourceContext.formatCodeSnippet(sourceCode, loc))
        }

        if (diag.hints.isNotEmpty() || diag.notes.isNotEmpty()) {
            for (hint in diag.hints) {
                appendLine("  = hint: $hint")
            }
            for (note in diag.notes) {
                val sameFile = note.loc.file == loc.file
                val locStr = if (sameFile) {
                    ":${note.loc.startLine}:${note.loc.startCol}"
                } else {
                    "${note.loc.file}:${note.loc.startLine}:${note.loc.startCol}"
                }
                appendLine("  = note: ${note.message} ($locStr)")
            }
        }
    }.trimEnd()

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
            val fileInfo = loc.file.ifEmpty { "<input>" }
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
