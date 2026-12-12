package com.mezze.language.typechecker

import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * `let f : Handler <Log> = …`: a type alias may not carry an effect row (T0219), so the row goes after the name where
 * the binding is, and lands on the arrow the name stands for.
 */
class LetNamedTypeRowTest {
    private lateinit var parser: MezzeParser
    private lateinit var tc: TypeChecker

    @BeforeEach fun s() {
        ModuleResolver.clearCache(); TypeChecker.clearCache()
        parser = MezzeParser(); tc = TypeChecker()
    }

    private fun err(src: String): String? =
        try { tc.typeCheck(parser.parseParsedModule(src.trimIndent(), "t.mz"), Paths.get("."), enablePrelude = true); null }
        catch (e: TypeCheckError) { e.message }

    private val head = """
        use std::effects::log::{ Console, Log, println }
        type Greeter = {} -> Int
    """

    @Test
    fun `a function performing Log is a Greeter written with its row`() {
        assertNull(err(head + """
            let f : Greeter <Log> = {} -> do
              println { msg = "hi" }
              1
            let main = {} -> perform Console in f {}
        """))
    }

    @Test
    fun `the same body is refused where the name carries no row`() {
        val message = err(head + """
            let f : Greeter = {} -> do
              println { msg = "hi" }
              1
            let main = {} -> perform Console in f {}
        """)
        assertTrue(message != null && "Log" in message, message.toString())
    }

    @Test
    fun `the row is real, so a function claiming to perform nothing cannot call it`() {
        val message = err(head + """
            let f : Greeter <Log> = {} -> do
              println { msg = "hi" }
              1
            let pure : {} -> Int = {} -> f {}
            let main = {} -> perform Console in pure {}
        """)
        assertTrue(message != null && "Log" in message, message.toString())
    }

    @Test
    fun `a binding inside a do block takes it too`() {
        assertNull(err(head + """
            let main = {} -> perform Console in do
              let g : Greeter <Log> = {} -> do
                println { msg = "hi" }
                1
              g {}
        """))
    }

    @Test
    fun `a row on a name that is not a function type is refused, since a row needs an arrow`() {
        val record = err(head + """
            type Box = { n: Int }
            let b : Box <Log> = { n = 1 }
            let main = {} -> b.n
        """)
        assertTrue(record != null && "not a function type" in record, record.toString())
        val primitive = err("let x : Int <Log> = 1\nlet main = {} -> x")
        assertTrue(primitive != null && "not a function type" in primitive, primitive.toString())
    }
}
