package com.mezze.language.typechecker.macro

import com.mezze.language.parsedast.MacroDiagnostic
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedMacroCall
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.forEachChild
import com.mezze.language.parsedast.forEachExpr

/** Every problem expanding the macro calls in a module, in written order. */
internal object MacroDiagnostics {
    fun of(module: ParsedModule): List<MacroDiagnostic> {
        val found = mutableListOf<MacroDiagnostic>()
        // Every node of every module is visited: no list of children, no declaration copied.
        fun walk(e: ParsedExpr) {
            if (e is ParsedMacroCall) found += e.diagnostics
            e.forEachChild(::walk)
        }
        for (d in module.decls) d.forEachExpr(::walk)
        return found
    }
}
