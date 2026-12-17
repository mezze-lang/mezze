package com.mezze.language.langservice.diagnostics

import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker

/**
 * What the checker says of a file with syntax errors, less what it says only because a broken
 * declaration is missing. The declarations that parsed are checked; those that name a broken one
 * ([MezzeParser.ParseResultWithRecovery.dependsOnBroken]) have their diagnostics dropped: "undefined
 * `f`" where `f` is the declaration that did not parse is the syntax error again, said worse. An
 * import is not "unused" when a broken declaration names it.
 *
 * One rule for `mez check` and the editor, so both show the same.
 */
object ParseCascades {

    fun errors(parsed: MezzeParser.ParseResultWithRecovery, errors: List<TypeChecker.TypeCheckError>): List<TypeChecker.TypeCheckError> =
        if (parsed.isSuccess) errors else errors.filter { e -> !parsed.isCascade(e.loc) && !missingBroken(e, parsed) }

    /**
     * What a broken declaration would have declared, missing where it is used: no impl of an ability it names
     * (`impl Area for Shape` did not parse), or a performer it names unknown. That declaration's absence, said again.
     */
    private fun missingBroken(e: TypeChecker.TypeCheckError, parsed: MezzeParser.ParseResultWithRecovery): Boolean {
        (e.metadata[com.mezze.language.typechecker.core.UNKNOWN_PERFORMER] as? String)?.let { return it in parsed.brokenNames }
        val m = e.metadata[com.mezze.language.typechecker.module.FailedDeclarations.MISSING_IMPL] as? com.mezze.language.typechecker.module.MissingImpl ?: return false
        return (m.ability ?: m.method)?.let { it in parsed.brokenNames } == true
    }

    fun warnings(
        parsed: MezzeParser.ParseResultWithRecovery,
        warnings: List<TypeChecker.TypeCheckWarning>,
        source: String,
    ): List<TypeChecker.TypeCheckWarning> {
        if (parsed.isSuccess) return warnings
        val lines by lazy { source.lines() }
        return warnings.filter { w ->
            if (parsed.isCascade(w.loc)) return@filter false
            val loc = w.loc
            if (w.code != WarningCode.W0102_UNUSED_IMPORT || loc == null || loc.startLine != loc.endLine) return@filter true
            val name = lines.getOrNull(loc.startLine - 1)?.let { l ->
                if (loc.startCol >= 1 && loc.endCol <= l.length && loc.startCol <= loc.endCol) l.substring(loc.startCol - 1, loc.endCol) else null
            }
            name == null || name !in parsed.brokenNames
        }
    }

    fun result(parsed: MezzeParser.ParseResultWithRecovery, result: TypeChecker.TypeCheckResult, source: String): TypeChecker.TypeCheckResult =
        if (parsed.isSuccess) result else when (result) {
            is TypeChecker.TypeCheckResult.Success -> result.copy(warnings = warnings(parsed, result.warnings, source))
            is TypeChecker.TypeCheckResult.Failure -> result.copy(errors = errors(parsed, result.errors), warnings = warnings(parsed, result.warnings, source))
        }
}
