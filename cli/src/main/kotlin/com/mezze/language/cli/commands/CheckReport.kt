package com.mezze.language.cli.commands

import java.io.File

/**
 * How `mez check` lays out what it found, for a person (`--json` lists everything, unfiltered):
 *
 *  - diagnostics are grouped by file, files in path order;
 *  - while there are errors, every error is printed under its file, with that file's warnings beside
 *    them (often the clue: an unused import `parse` next to an undefined `pars`); a file without
 *    errors has its warnings counted, not printed;
 *  - with no errors, every warning is printed;
 *  - the output always ends with one summary line ([summary]).
 *
 * A cold check, an edit check and a replay print the same: each builds its [File]s from what it has
 * (rendered rows, or text kept by the last check) and this lays them out.
 */
internal object CheckReport {

    /** One source file's share of the output: its errors' text (each one block) and its warnings, rendered. */
    class Part(
        /** Where it sorts: the file's absolute normalized path ([key]). */
        val key: String,
        val errors: List<String> = emptyList(),
        val warningCount: Int = 0,
        /** Its warnings as printed: each block followed by a blank line. Made only when it is printed. */
        val warnings: () -> ByteArray = { ByteArray(0) },
    )

    /** [file] as parts are sorted and matched by: absolute and normalized; a relative name is taken from [base]. */
    fun key(file: String, base: File): String {
        val f = File(file)
        return (if (f.isAbsolute) f else File(base, file)).absoluteFile.normalize().path
    }

    /** [parts] merged by file: the errors and warnings two parts give one file are one part. */
    fun merge(parts: List<Part>): List<Part> = parts.groupBy { it.key }.map { (key, same) ->
        if (same.size == 1) same[0]
        else Part(key, same.flatMap { it.errors }, same.sumOf { it.warningCount }) {
            val out = java.io.ByteArrayOutputStream()
            for (p in same) out.write(p.warnings())
            out.toByteArray()
        }
    }.sortedBy { it.key }

    /**
     * What is printed of [parts] before the closing lines: with errors, each file that has any — its errors,
     * then its warnings; with none, every file's warnings.
     */
    fun body(parts: List<Part>): List<ByteArray> {
        val merged = merge(parts)
        val failing = merged.any { it.errors.isNotEmpty() }
        val shown = if (failing) merged.filter { it.errors.isNotEmpty() } else merged
        // Rendered many files at once: a project's warnings can be megabytes.
        return shown.parallelStream().map { p ->
            val out = java.io.ByteArrayOutputStream()
            for (e in p.errors) { out.write(e.toByteArray(Charsets.UTF_8)); out.write(BLANK) }
            out.write(p.warnings())
            out.toByteArray()
        }.toList()
    }

    /** The counts [summary] reports for [parts]. */
    class Counts(val errors: Int, val warnings: Int, val shownWarnings: Int)

    fun counts(parts: List<Part>): Counts {
        val merged = merge(parts)
        val errors = merged.sumOf { it.errors.size }
        val warnings = merged.sumOf { it.warningCount }
        val shown = if (errors > 0) merged.filter { it.errors.isNotEmpty() }.sumOf { it.warningCount } else warnings
        return Counts(errors, warnings, shown)
    }

    /**
     * The line every check ends with:
     * `Checked 3 modules: 2 errors, 1 warning shown (4 more warnings in other files)`, or, clean,
     * `Checked 3 modules: 0 errors, 5 warnings`.
     */
    fun summary(modules: Int, c: Counts): String = buildString {
        append("Checked ").append(plural(modules, "module")).append(": ")
        append(plural(c.errors, "error").let { if (c.errors > 0) Paint.red(it) else it }).append(", ")
        if (c.errors == 0) {
            append(plural(c.warnings, "warning").let { if (c.warnings > 0) Paint.yellow(it) else it })
        } else {
            append(plural(c.shownWarnings, "warning").let { if (c.shownWarnings > 0) Paint.yellow(it) else it }).append(" shown")
            val more = c.warnings - c.shownWarnings
            if (more > 0) append(" (").append(more).append(" more ").append(if (more == 1) "warning" else "warnings").append(" in other files)")
        }
    }

    fun plural(n: Int, word: String): String = "$n ${if (n == 1) word else word + "s"}"

    /** `✓ Check passed: <what> (<ms>ms)`, green: the line a check that found no error ends on. */
    fun passed(what: String, ms: String): String = Paint.green("${Glyphs.CHECK} Check passed: $what (${ms}ms)")

    /**
     * Colour for what `mez check` prints, on the terms the diagnostics use (ErrorFormatter): only to a real
     * terminal, and never with NO_COLOR set or TERM=dumb — piped output, CI logs and tests stay plain text.
     */
    object Paint {
        private val on: Boolean =
            System.getenv("NO_COLOR") == null && System.getenv("TERM") != "dumb" && System.console() != null
        private fun paint(code: String, s: String) = if (on) "\u001b[${code}m$s\u001b[0m" else s
        fun green(s: String) = paint("1;32", s)
        fun red(s: String) = paint("1;31", s)
        fun yellow(s: String) = paint("33", s)
    }

    /**
     * How many modules a check read: the project's source files among [files] — the program's own and
     * every module it loaded, not a dependency package's (under `.deps/`) nor the stdlib's.
     */
    fun moduleCount(files: Collection<File>): Int =
        files.asSequence()
            .map { it.absoluteFile.normalize() }
            .filter { it.name.endsWith(".mz") && "/.deps/" !in it.path.replace('\\', '/') }
            .map { it.path }
            .distinct()
            .count()

    private val BLANK = "\n\n".toByteArray()
}
