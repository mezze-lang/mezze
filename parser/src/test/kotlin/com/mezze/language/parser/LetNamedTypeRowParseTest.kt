package com.mezze.language.parser

import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedNamedType
import com.mezze.language.parsedast.ParsedTypeApp
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `let f : Handler <Db> = …`: the row after the name of a function type, written where the binding is. */
class LetNamedTypeRowParseTest {
    private fun annotationOf(src: String) =
        (MezzeParser().parseParsedModule(src.trimIndent(), "t.mz").decls.single() as ParsedLetDecl).typeAnnotation

    @Test
    fun `a name at a let's annotation may carry the row of the function it stands for`() {
        val named = annotationOf("let f : T <Db, Log> = {} -> 1") as ParsedNamedType
        assertEquals("T", named.name)
        assertEquals(listOf("Db", "Log"), named.effects?.effects)
    }

    @Test
    fun `an applied name carries it too, open or performed`() {
        val app = annotationOf("let f : Gen Str <Db, ...> = {} -> 1") as ParsedTypeApp
        assertEquals("Gen", app.constructor)
        assertEquals(true, app.effects?.isPolymorphic)
        assertEquals(listOf("Db"), app.effects?.effects)
    }

    @Test
    fun `a name with no row has none`() {
        assertNull((annotationOf("let f : T = {} -> 1") as ParsedNamedType).effects)
    }

    @Test
    fun `a written function type keeps its row on its arrow`() {
        val fn = annotationOf("let f : {} -> Int <Db> = {} -> 1")
        assertTrue(fn is com.mezze.language.parsedast.ParsedFunctionType)
        assertNotNull((fn as com.mezze.language.parsedast.ParsedFunctionType).effects)
    }

    @Test
    fun `a row after a name inside a do block binding parses the same`() {
        val decl = MezzeParser().parseParsedModule("""
            let main = {} -> do
              let g : T <Db> = {} -> 1
              g {}
        """.trimIndent(), "t.mz").decls.single().toString()
        assertTrue("effects=ParsedEffectRow(effects=[Db]" in decl, decl)
    }
}
