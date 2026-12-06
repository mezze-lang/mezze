package com.mezze.language.cli.commands

import com.mezze.language.store.MezzeStore
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.CheckedModuleCache
import com.mezze.language.typechecker.module.ModuleWarnings
import java.io.File

/**
 * What `mez check` prints of the warnings of every project module but the program's own.
 *
 * They are kept as rows in the project store, by the check that made them ([CheckedModuleCache]);
 * a replay record keeps only where ([CheckReplay.Warned]). They are rendered against each module's
 * source only when printed: by module path, each module's in the order its check gave them.
 */
internal object ModuleWarningsOutput {
    /** One module's warnings, to print: [file] is its source. */
    class Module(val path: String, val file: String?, val warnings: List<TypeChecker.TypeCheckWarning>)

    /** The modules of [modules] with something to print: not the program's own ([appFile]), none without warnings. */
    fun of(modules: List<ModuleWarnings>, appFile: File): List<ModuleWarnings> {
        val app = appFile.absoluteFile.normalize()
        return modules.filter { m -> m.warnings.isNotEmpty() && m.file?.let { File(it).absoluteFile.normalize() } != app }
    }

    /** Where each of [modules] keeps its warnings, for a replay record; null when one has nowhere. */
    fun refs(modules: List<ModuleWarnings>): Map<String, CheckReplay.Warned>? =
        modules.associate { m -> m.path to CheckReplay.Warned(m.key ?: return null, m.warnings.size, m.file) }

    /**
     * The warnings [refs] point at, read from [store] in one query: null when any is not there as
     * recorded — other rows, or none — and the check must run.
     */
    fun read(store: MezzeStore, refs: Map<String, CheckReplay.Warned>): List<Module>? {
        if (refs.isEmpty()) return emptyList()
        val found = store.getCheckedWarnings(refs.keys)
        return refs.entries.map { (path, w) ->
            val kept = found[path]?.takeIf { it.key == w.key && it.rows.size == w.count } ?: return null
            Module(path, w.file, CheckedModuleCache.warningsOf(kept.rows, w.file))
        }
    }

    /** [modules] rendered, by module path: each module's source read and its warnings shown against it, many at once. */
    fun render(modules: Collection<Module>): String {
        val sorted = modules.filter { it.warnings.isNotEmpty() }.sortedBy { it.path }
        val texts = sorted.parallelStream().map { m ->
            // Its bytes, a line made only where a warning shows it.
            val lines = m.file?.let { f ->
                try {
                    com.mezze.language.typechecker.SourceContext.Lines.of(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(f)))
                } catch (_: java.io.IOException) {
                    null
                }
            }
            buildString {
                for (w in m.warnings) append(com.mezze.language.langservice.printing.ErrorFormatter.formatWarningIn(w, lines)).append("\n\n")
            }
        }.toList()
        return buildString(texts.sumOf { it.length }) { texts.forEach(::append) }
    }

    fun module(m: ModuleWarnings) = Module(m.path, m.file, m.warnings)
}
