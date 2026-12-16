package com.mezze.language.langservice.hover

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * An effect, performer or ability imported under another name (`use std::effects::log::{ Log as Logger }`) hovers,
 * wherever it is written, as its declaration and says what it is the alias of: rows and messages name the effect by
 * its declared name (`<Log>`), and nothing else on the page connects that to the `Logger` the reader wrote.
 *
 * Before: `Logger` in a row or in the `use` line hovered as `effect Logger : Logger`, and nothing anywhere said
 * `Logger`, `Out` or `Same` were other names for `Log`, `Console` and `Eq`.
 */
class HoverImportAliasTest {

    private val src = """
        use std::effects::log::{ Log as Logger, Console as Out }
        use std::abilities::compare::{ Eq as Same }

        let shout : { msg: Str } -> {} <Logger> = { msg } -> Logger.log { level = Info, msg }

        let same : { a: 'a, b: 'a } with Same 'a -> Bool = { a, b } -> Same.eq { it = a, r = b }

        let main = {} -> perform Out in shout { msg = "hi" }
    """.trimIndent()

    /** The hover on the [nth] `word` of the line starting with [line]. */
    private fun hover(line: String, word: String, nth: Int = 0): String {
        val module = MezzeParser().parseParsedModule(src, "t.mz")
        val tc = TypeChecker()
        val result = tc.typeCheck(module, Paths.get("."))
        val ctx = HoverInfo.Context(content = src, typeCheckResult = result, typeAliases = tc.getTypeAliases(), parsedModule = module)
        val lines = src.lines()
        val l = lines.indexOfFirst { it.startsWith(line) }
        var col = -1
        repeat(nth + 1) { col = lines[l].indexOf(word, col + 1) }
        val h = HoverInfo.at(ctx, l, col + 1)
        assertNotNull(h, "expected a hover on `$word` in `${lines[l]}`")
        return h!!
    }

    @Test
    fun `an aliased effect in an operation call is its declaration, and says so`() {
        val h = hover("let shout", "Logger", 1)
        assertTrue(h.contains("effect Log where") && h.contains("log:"), "the effect and its operations:\n$h")
        assertTrue(h.contains("`Logger` — alias of `std::effects::log::Log`"), h)
    }

    @Test
    fun `an aliased effect in an effect row is its declaration, and says so`() {
        val h = hover("let shout", "Logger", 0)
        assertTrue(h.contains("effect Log where") && h.contains("log:"), "the effect, not `effect Logger : Logger`:\n$h")
        assertTrue(h.contains("`Logger` — alias of `std::effects::log::Log`"), h)
    }

    @Test
    fun `the alias in the use line is its declaration, and says so`() {
        val h = hover("use std::effects::log", "Logger")
        assertTrue(h.contains("effect Log where"), h)
        assertTrue(h.contains("`Logger` — alias of `std::effects::log::Log`"), h)
    }

    @Test
    fun `an aliased performer says what it is`() {
        val h = hover("let main", "Out")
        assertTrue(h.contains("`Out` — alias of `std::effects::log::Console`"), h)
    }

    @Test
    fun `an aliased ability in a constraint says what it is`() {
        val h = hover("let same", "Same", 1)
        assertTrue(h.contains("ability Eq"), h)
        assertTrue(h.contains("`Same` — alias of `std::abilities::compare::Eq`"), h)
    }
}
