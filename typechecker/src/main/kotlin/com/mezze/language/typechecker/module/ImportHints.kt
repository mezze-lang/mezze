package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.TypeCheckError

/**
 * What to say of an ability or effect named where none of that name is in scope:
 * the in-scope one it is closest to, and the stdlib modules that export it.
 */
object ImportHints {

    /** The stdlib modules that export [name] as an [kind]. */
    fun stdlibExporters(name: String, kind: ExportedItemType): List<String> = runCatching {
        ModuleCatalog.stdlibExports.entries
            .filter { (_, exports) -> exports.any { it.name == name && it.kind == kind } }
            .map { it.key }.sorted()
    }.getOrDefault(emptyList())

    /** Every stdlib export of [kind], by name. */
    private fun stdlibNames(kind: ExportedItemType): Set<String> = runCatching {
        ModuleCatalog.stdlibExports.values.flatten().filter { it.kind == kind }.map { it.name }.toSet()
    }.getOrDefault(emptySet())

    /** A `with` constraint naming [name], an ability nothing in scope declares; [inScope] are the ones that are. */
    fun abilityNotDefined(name: String, loc: Loc?, inScope: Collection<String>): TypeCheckError {
        val exporters = stdlibExporters(name, ExportedItemType.ABILITY)
        val close = NameSuggest.closest(name, inScope + stdlibNames(ExportedItemType.ABILITY), 3)
        val message = "Ability '$name' referenced in 'with' constraint is not defined or not imported. " + when {
            exporters.isNotEmpty() -> "It is exported by ${exporters.first()}: add `use ${exporters.first()}::{ $name }`"
            close.isNotEmpty() -> "Did you mean ${NameSuggest.list(close.map { "'$it'" }, or = true)}?"
            else -> "Did you forget to import it with 'use'?"
        }
        return TypeCheckError(
            message, loc,
            code = ErrorCode.V0401_ABILITY_NOT_DEFINED,
            hints = exporters.take(3).map { "import it: `use $it::{ $name }`" },
            fixHints = buildList {
                if (loc != null && exporters.isEmpty() && close.isNotEmpty() && spans(loc, name)) add(FixHint.Rename(loc, close))
                if (loc != null && exporters.isNotEmpty()) add(FixHint.Import(loc, name, exporters))
            },
        )
    }

    /**
     * [error], an unknown performer's (`perform Console in …` with no `Console` imported), led by the exact `use`
     * that brings it in when a module exports a performer of that name — added to the module's existing `use` of
     * that module when it has one. Only when nothing exports the name does it still say to declare one. Any other
     * error is returned as it is.
     */
    fun withPerformerImport(error: com.mezze.language.typechecker.TypeChecker.TypeCheckError, module: com.mezze.language.parsedast.ParsedModule?, catalog: ModuleCatalog?): com.mezze.language.typechecker.TypeChecker.TypeCheckError {
        val name = error.metadata[com.mezze.language.typechecker.core.UNKNOWN_PERFORMER] as? String ?: return error
        // A near spelling in scope (`Consol` for `Console`) is the error's own answer.
        if (error.message.contains("did you mean")) return error
        val exporters = runCatching {
            (catalog?.exportersOf(name) ?: ModuleCatalog.stdlibExports.entries.sortedBy { it.key }
                .mapNotNull { (m, ex) -> ex.firstOrNull { it.name == name }?.let { m to it.kind } })
                .filter { it.second == ExportedItemType.FUNCTION }.map { it.first }
        }.getOrDefault(emptyList())
        if (exporters.isEmpty()) return error
        val from = exporters.first()
        val line = useLine(from, name, module)
        return error.copy(
            message = "Unknown performer '$name': it is not imported here — $from exports it",
            hints = listOf("add the import: `$line`") + exporters.drop(1).take(2).map { "or from `$it`" },
            fixHints = error.loc?.let { at -> listOf(FixHint.Suggestion("import it from $from", listOf(importEdit(from, name, module, at.file)))) } ?: emptyList(),
        )
    }

    /**
     * The edit that brings [name] in from [modulePath]: the module's existing selective `use` of it rewritten with
     * [name] added, else a new `use` after the last one, else a new first line of [file].
     */
    fun importEdit(modulePath: String, name: String, module: com.mezze.language.parsedast.ParsedModule?, file: String): FixHint.Edit {
        val uses = module?.decls?.filterIsInstance<com.mezze.language.parsedast.ParsedUseDecl>().orEmpty()
        val line = useLine(modulePath, name, module)
        uses.firstOrNull { d ->
            (d.path as? com.mezze.language.parsedast.ParsedUsePath.Selective)?.modulePath?.segments?.joinToString("::") == modulePath
        }?.let { return FixHint.Edit(it.loc, line) }
        uses.lastOrNull()?.let { return FixHint.Edit(it.loc, "\n$line", FixHint.Placement.AFTER) }
        return FixHint.Edit(Loc(file, 1, 1, 1, 1), "$line\n", FixHint.Placement.BEFORE)
    }

    /** The `use` line that brings [name] in from [modulePath]: the module's existing selective `use` of it, extended, or a new one. */
    fun useLine(modulePath: String, name: String, module: com.mezze.language.parsedast.ParsedModule?): String {
        val existing = module?.decls?.filterIsInstance<com.mezze.language.parsedast.ParsedUseDecl>()?.firstNotNullOfOrNull { d ->
            (d.path as? com.mezze.language.parsedast.ParsedUsePath.Selective)?.takeIf { it.modulePath.segments.joinToString("::") == modulePath }
        }
        val items = existing?.items?.map { it.alias?.let { a -> "${it.name} as $a" } ?: it.name }.orEmpty()
        return "use $modulePath::{ ${(listOf(name) + items).distinct().joinToString(", ")} }"
    }

    /**
     * What removing the item at [item] from a `use … { … }` of [items] (each item's span, as written) deletes: the
     * item and the `, ` beside it — or the whole `use` at [useLoc] when it is the only item.
     */
    fun itemRemoval(useLoc: Loc, items: List<Loc>, item: Loc): Loc {
        if (items.size <= 1) return useLoc
        val sorted = items.sortedWith(compareBy({ it.startLine }, { it.startCol }))
        val i = sorted.indexOf(item).takeIf { it >= 0 } ?: return item
        return if (i < sorted.size - 1) {
            val next = sorted[i + 1]
            if (next.startCol > 1) Loc(item.file, item.startLine, item.startCol, next.startLine, next.startCol - 1) else item
        } else {
            val prev = sorted[i - 1]
            Loc(item.file, prev.endLine, prev.endCol + 1, item.endLine, item.endCol)
        }
    }

    /** Whether [loc] covers exactly [name] on one line: a rename may replace it. */
    fun spans(loc: Loc, name: String): Boolean = loc.startLine == loc.endLine && loc.endCol - loc.startCol + 1 == name.length
}
