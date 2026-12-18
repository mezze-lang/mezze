package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker

/**
 * A name imported from a module where it failed to check is missing here, and that is reported once, at its
 * import (M0804). What USES it has no type to go on — `calc` calls the missing `twice`, so `calc { … }.to_str {}`
 * has a receiver of no known type — and the "could not be determined" errors that follow are that same mistake
 * again, in a file where nothing is wrong. This drops them: errors whose subject type is unknown (T0206, and any
 * flagged [TypeChecker.TypeCheckError.subjectTypeUnknown]) inside a declaration that reaches a missing name,
 * directly or through other declarations of the module.
 */
object ImportCascade {

    fun withoutCascades(
        errors: List<TypeChecker.TypeCheckError>,
        module: ParsedModule,
        missing: Set<String>,
    ): List<TypeChecker.TypeCheckError> {
        if (missing.isEmpty() || errors.isEmpty()) return errors
        val tainted = taintedDecls(module, missing)
        if (tainted.isEmpty()) return errors
        return errors.filterNot { e ->
            val at = e.loc ?: return@filterNot false
            (e.code == ErrorCode.T0206_METHOD_NOT_FOUND && e.message.contains("could not be determined") || e.subjectTypeUnknown) &&
                tainted.any { it.loc.file == at.file && it.loc.holds(at) }
        }
    }

    /** The module's declarations that use one of [missing], or a declaration of the module that does, and so on. */
    private fun taintedDecls(module: ParsedModule, missing: Set<String>): List<ParsedDecl> {
        val refs = module.decls.associateWith { d ->
            HashSet<String>().also { into -> d.forEachExpr { collect(it, into) } }
        }
        val names = HashSet(missing)
        val tainted = LinkedHashSet<ParsedDecl>()
        var grew = true
        while (grew) {
            grew = false
            for ((d, r) in refs) {
                if (d in tainted || r.none { it in names }) continue
                tainted += d
                grew = true
                (d as? ParsedLetDecl)?.takeIf { it.isSimpleBinding }?.let { names += it.variableName }
            }
        }
        return tainted.toList()
    }

    private fun collect(e: ParsedExpr, into: MutableSet<String>) {
        if (e is ParsedIdentifier && !e.isQualified) into += e.localName
        e.forEachChild { collect(it, into) }
    }

    private fun Loc.holds(l: Loc): Boolean =
        (startLine < l.startLine || (startLine == l.startLine && startCol <= l.startCol)) &&
            (endLine > l.endLine || (endLine == l.endLine && endCol >= l.endCol))
}
