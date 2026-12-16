package com.mezze.language.langservice.hover

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A name reached through a module — `l::Log`, `l::println`, `<l::Log>`, `l::Info`, `std::collections::seq::map` —
 * hovers as its declaration, and the module (`l`, `seq`, a `use` path's segment) as the module it is, with the path an
 * alias stands for. They showed nothing: no typed expression is under a module's name, and the one around a
 * qualified name is not it.
 */
class HoverQualifiedNamesTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private val src = """
        use std::effects::log as l
        use std::collections::seq
        let shout: { msg: Str } -> {} <l::Log> = { msg } -> l::println { msg }
        let level: l::LogLevel = l::Info
        let main = {} -> perform l::Console in do
          l::Log.log { level = l::Warn, msg = "hi" }
          let xs = std::collections::seq::map { xs = [1, 2], f = { x } -> x + 1 }
          shout { msg = "$(seq::size { xs = xs }.to_str {})" }
    """.trimIndent()

    private val ctx: HoverInfo.Context by lazy {
        val module = MezzeParser().parseParsedModule(src, "t.mz")
        val tc = TypeChecker()
        val result = tc.typeCheck(module, Paths.get("."))
        assertNotNull(result.typedModule, "the sample typechecks")
        HoverInfo.Context(content = src, typeCheckResult = result, typeAliases = tc.getTypeAliases(), parsedModule = module)
    }

    private fun at(lineHas: String, needle: String, nth: Int = 0): String {
        val lines = src.lines()
        val line = lines.indexOfFirst { it.contains(lineHas) }
        var i = -1
        repeat(nth + 1) { i = lines[line].indexOf(needle, i + 1) }
        require(i >= 0) { "`$needle` on `${lines[line]}`" }
        return HoverInfo.at(ctx, line, i) ?: "<nothing>"
    }

    @Test
    fun `an effect reached through a module alias is its declaration, in a row and in a call`() {
        val row = at("let shout", "Log")
        assertTrue(row.contains("effect Log where") && row.contains("log:"), row)
        assertTrue(row.contains("*from* `std::effects::log`"), row)
        val call = at("l::Log.log", "Log")
        assertTrue(call.contains("effect Log where"), call)
    }

    @Test
    fun `a function reached through a module alias shows its type`() {
        assertTrue(at("let shout", "println").contains("println : { msg: Str } -> {} <Log>"), at("let shout", "println"))
    }

    @Test
    fun `a module alias is the module it stands for`() {
        for (h in listOf(at("let shout", "l::"), at("use std::effects::log as l", "l", nth = 1))) {
            assertTrue(h.startsWith("```mezze\nmodule std::effects::log\n```"), h)
            assertTrue(h.contains("`l` — alias of `std::effects::log`"), h)
            assertTrue(h.contains("exports `Console`, `ConsoleWith`"), "what it exports: $h")
        }
    }

    @Test
    fun `a type and a constructor reached through a module show their declarations`() {
        assertTrue(at("let level", "LogLevel").startsWith("```mezze\nLogLevel : | Error, Warn"), at("let level", "LogLevel"))
        assertTrue(at("let level", "Info").startsWith("```mezze\nInfo : LogLevel\n```"), at("let level", "Info"))
        assertTrue(at("l::Log.log", "Warn").startsWith("```mezze\nWarn : LogLevel\n```"), at("l::Log.log", "Warn"))
    }

    @Test
    fun `a fully qualified name's segments are the folders and module, and the name its function`() {
        assertTrue(at("let xs", "std").startsWith("```mezze\nfolder std\n```"), at("let xs", "std"))
        assertTrue(at("let xs", "collections").startsWith("```mezze\nfolder std::collections\n```"), at("let xs", "collections"))
        assertTrue(at("let xs", "seq").startsWith("```mezze\nmodule std::collections::seq\n```"), at("let xs", "seq"))
        assertTrue(at("let xs", "map").contains("map : { xs: [Int], f: { x: Int } -> Int } -> [Int]"), at("let xs", "map"))
        assertTrue(at("shout { msg", "seq").startsWith("```mezze\nmodule std::collections::seq\n```"), at("shout { msg", "seq"))
    }

    @Test
    fun `a use path's segments are the folder or module that far along it`() {
        assertTrue(at("use std::collections::seq", "collections").startsWith("```mezze\nfolder std::collections\n```"))
        assertTrue(at("use std::collections::seq", "seq").startsWith("```mezze\nmodule std::collections::seq\n```"))
    }

    @Test
    fun `an effect operation's arguments hover inside the call`() {
        assertEquals("```mezze\nlevel : LogLevel\n```", at("l::Log.log", "level"))
        assertEquals("```mezze\nStr\n```", at("l::Log.log", "hi"))
    }
}
