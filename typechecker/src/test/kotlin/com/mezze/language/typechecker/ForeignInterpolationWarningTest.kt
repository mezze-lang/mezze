package com.mezze.language.typechecker

import com.mezze.language.parsedast.diagnostics.WarningCode
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W0304: `"hello ${name}"` is JavaScript's and Kotlin's interpolation. Mezze reads it as text and
 * prints `${name}` as it stands, so the checker says so at the `${…}`, with the string as Mezze
 * writes it. Before, the only word about it was that `name` went unused.
 */
class ForeignInterpolationWarningTest {
    private fun warnings(src: String): List<TypeCheckWarning> =
        TypeChecker().typeCheck(MezzeParser().parseParsedModule(src, "test.mz"), Paths.get(".")).warnings
            .filter { it.code == WarningCode.W0304_FOREIGN_INTERPOLATION }

    @Test
    fun `a dollar-brace in a string is said at the dollar-brace, with the Mezze string`() {
        val w = warnings("let greet = { name: Str } -> \"hello \${name}!\"\n").single()
        assertEquals("`\${name}` is plain text in Mezze: a value goes into a string as `$(name)`", w.message)
        assertEquals(listOf(1, 37, 1, 43), listOf(w.loc!!.startLine, w.loc!!.startCol, w.loc!!.endLine, w.loc!!.endCol))
        assertEquals(listOf("write `\"hello $(name)!\"`"), w.hints)
    }

    @Test
    fun `a field path inside it is kept`() {
        val w = warnings("let f = { p: { x: Int } } -> \"x is \${p.x}\"\n").single()
        assertEquals(listOf("write `\"x is $(p.x)\"`"), w.hints)
    }

    @Test
    fun `Mezze's own interpolation and a lone dollar are not warned about`() {
        assertTrue(warnings("let greet = { name: Str } -> \"hello $(name), costs \$5 {not code}\"\n").isEmpty())
    }
}
