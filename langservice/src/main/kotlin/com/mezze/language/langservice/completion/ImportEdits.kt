package com.mezze.language.langservice.completion

import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedUseDecl
import com.mezze.language.parsedast.ParsedUsePath

/**
 * The edit that imports one name, as an editor applies it: into the `use` of its
 * module the file already has, or as a new `use` line after the last one. Shared
 * by auto-import completion and the "import it" quick fix, so both write the
 * same thing — and always a form that resolves: `use m::{ name }`, never
 * `use m::name`, which names a module `m::name` that does not exist.
 */
object ImportEdits {

    /**
     * The edit that brings [name] from [modulePath] into [module], or null when that
     * `use` already lists it. [formatUse] formats a new `use` line as `mez fmt` would.
     */
    fun addImport(
        module: ParsedModule,
        modulePath: String,
        name: String,
        formatUse: (String) -> String = { it },
    ): NeutralTextEdit? {
        val uses = module.decls.filterIsInstance<ParsedUseDecl>()

        // The file already imports names from this module: add this one to that list.
        val existing = uses.firstOrNull { d ->
            val p = d.path
            p is ParsedUsePath.Selective && p.modulePath.segments.joinToString("::") == modulePath && p.items.isNotEmpty()
        }?.path as? ParsedUsePath.Selective
        if (existing != null) {
            if (existing.items.any { (it.alias ?: it.name) == name }) return null
            val last = existing.items.last().loc
            // Loc columns are 1-based and inclusive: endCol is the 0-based column just past the item.
            return NeutralTextEdit(last.endLine - 1, last.endCol, last.endLine - 1, last.endCol, ", $name")
        }

        val formatted = formatUse("use $modulePath::{ $name }\n")
        val newLine = if (formatted.endsWith("\n")) formatted else formatted + "\n"
        if (uses.isNotEmpty()) {
            val insertLine = uses.maxOf { it.loc.endLine }  // 1-based last line = the next line, 0-based
            return NeutralTextEdit(insertLine, 0, insertLine, 0, newLine)
        }
        val firstDecl = module.decls.firstOrNull()
        if (firstDecl != null) {
            val insertLine = firstDecl.loc.startLine - 1
            return NeutralTextEdit(insertLine, 0, insertLine, 0, newLine + "\n")
        }
        return NeutralTextEdit(0, 0, 0, 0, newLine + "\n")
    }
}
