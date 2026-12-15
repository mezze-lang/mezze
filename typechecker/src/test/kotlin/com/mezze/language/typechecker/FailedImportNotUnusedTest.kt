package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A name whose import FAILED is not also "unused": the failure's own error points
 * at it, and W0102's advice — remove it — is not the fix. Before, both
 * `use std::nope::{ thing }` (no such module) and
 * `use std::collections::seq::{ mapp }` (no such export) printed the error AND
 * "Unused import: 'thing' is never referenced in this module" on the same name.
 * An import that resolved and is unused still warns.
 */
class FailedImportNotUnusedTest {

    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private fun check(src: String): TypeChecker.TypeCheckResult =
        TypeChecker().checkParsedModule(MezzeParser().parseParsedModule(src, "t.mz"), Paths.get("."), enablePrelude = true)

    private fun TypeChecker.TypeCheckResult.unusedImports(): List<String> =
        when (this) {
            is TypeChecker.TypeCheckResult.Success -> warnings
            is TypeChecker.TypeCheckResult.Failure -> warnings
        }.filter { it.code == WarningCode.W0102_UNUSED_IMPORT }.map { "${it.loc?.startLine}:${it.loc?.startCol} ${it.message}" }

    @Test
    fun `a name from a module that does not exist is not reported unused`() {
        val r = check("use std::nope::{ thing }\nuse std::collections::seq::{ filter }\nlet a = 1\n")
        assertEquals(listOf("M0801"), (r as TypeChecker.TypeCheckResult.Failure).errors.map { it.code.name.take(5) })
        assertEquals(
            listOf("2:30 Unused import: 'filter' is never referenced in this module. Remove it from the `use` clause."),
            r.unusedImports(),
        )
    }

    @Test
    fun `a name a module does not export is not reported unused`() {
        val r = check("use std::collections::seq::{ mapp, filter }\nlet a = 1\n")
        assertEquals(listOf("M0803"), (r as TypeChecker.TypeCheckResult.Failure).errors.map { it.code.name.take(5) })
        assertEquals(
            listOf("1:36 Unused import: 'filter' is never referenced in this module. Remove it from the `use` clause."),
            r.unusedImports(),
        )
    }
}
