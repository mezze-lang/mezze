package com.mezze.language.formatter

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

/**
 * Blank lines between top-level declarations.
 *
 * The formatter is deliberately opinionated in exactly one place: it always
 * separates the `use` block from the code below it, whether or not the author
 * left a blank line there. Every file in the stdlib is formatted that way.
 * Everywhere else the author's grouping is preserved — runs of blank lines
 * collapse to one, but a separation is never invented.
 */
class BlankLineTest {
    private val formatter = Formatter()

    @Test
    fun `the use block is always separated from the code below it`() {
        val input = """
            use std::effects::log::{ Console, println }
            let main = {} -> perform Console in println { msg = "x" }
        """.trimIndent()
        val output = formatter.format(input)
        assertEquals(
            "use std::effects::log::{ Console, println }\n" +
            "\n" +
            "let main = {} -> perform Console in println { msg = \"x\" }\n",
            output,
        )
    }

    @Test
    fun `consecutive use lines are not separated from each other`() {
        val input = """
            use std::effects::log::{ Console }
            use std::effects::http::{ HttpClient }
            let x = 1
        """.trimIndent()
        val output = formatter.format(input)
        assertEquals(
            "use std::effects::log::{ Console }\n" +
            "use std::effects::http::{ HttpClient }\n" +
            "\n" +
            "let x = 1\n",
            output,
        )
    }

    @Test
    fun `an author's single blank line between decls is preserved`() {
        val input = """
            let a = 1

            let b = 2
        """.trimIndent()
        val output = formatter.format(input)
        assertEquals("let a = 1\n\nlet b = 2\n", output)
    }

    @Test
    fun `adjacent one-line decls stay adjacent`() {
        val input = """
            let a = 1
            let b = 2
        """.trimIndent()
        val output = formatter.format(input)
        assertEquals("let a = 1\nlet b = 2\n", output)
    }

    @Test
    fun `runs of blank lines collapse to one`() {
        val input = "let a = 1\n\n\n\nlet b = 2"
        val output = formatter.format(input)
        assertEquals("let a = 1\n\nlet b = 2\n", output)
    }

    /**
     * An impl (or performer) of ONE operation whose body ends in a block — a match, a do — closed with a blank line
     * before its `}` and two before the next declaration: the body's own last newline was kept and another added.
     */
    @Test
    fun `an impl or performer of one operation ending in a match closes on the next line, one blank line before the next decl`() {
        val formatted = """
            use std::int

            ability Describe for 'a where {
              describe: { it: 'a } -> Str
            }

            pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int } |

            impl Describe for Shape where {
              describe = { it } -> match it is
                Circle { r } -> "circle"
                Rect { w, h } -> "rect"
            }

            pub let area = { s: Shape } -> match s is
              Circle { r } -> 3 * r * r
              Rect { w, h } -> w * h

            effect Ask where {
              ask: { q: Str } -> Str
            }

            impl Ask for Canned where {
              ask = { q } -> match q is
                "a" -> "yes"
                _ -> "no"
            }

            pub let label: { x: 'a } with Describe 'a -> Str = { x } -> x.describe {}
        """.trimIndent() + "\n"
        val once = formatter.format(formatted)
        assertEquals(formatted, once)
        assertEquals(once, formatter.format(once))
    }
}
