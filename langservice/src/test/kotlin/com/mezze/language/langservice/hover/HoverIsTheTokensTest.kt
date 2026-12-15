package com.mezze.language.langservice.hover

import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.ModuleResolver
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Hover shows the TOKEN under the cursor — a name, a constructor, a field, a keyword, a literal, an operator, a type —
 * and never the type of an expression around it. Where the lookup found only an enclosing node it used to show that
 * node's type: `perform`, `Ok` in a pattern, a handler's configuration, a `let` keyword, a field's name in a record
 * all read as the `{}` or the record around them.
 */
class HoverIsTheTokensTest {
    @BeforeEach
    fun setup() {
        ModuleResolver.clearCache()
        TypeChecker.clearCache()
    }

    private val src = """
        use std::effects::log::{ Console, println }
        type Shape = | Circle { r: Int }, Square { side: Int } |
        let area = { s: Shape } -> match s is
          Circle { r } -> r * r * 3
          Square { side } -> side * side
        let describe = { n: Int } -> if n > 10 then "big" else "small"
        let main = {} -> perform Console in do
          let shapes = [Circle { r = 2 }, Square { side = 3 }]
          let first = match shapes is
            [s, ...] -> area { s }
            _ -> 0
          let total = area { s = Circle { r = 1 } } + first
          let p = { name = "pt", at = { x = 1, y = 2 } }
          match { pair = Some { val = total }, label = p.name } is
            { pair = Some { val }, label } if val > 3 -> println { msg = describe { n = val } }
            _ -> println { msg = "$(p.name) and more" }
    """.trimIndent()

    private val ctx: HoverInfo.Context by lazy {
        val module = MezzeParser().parseParsedModule(src, "t.mz")
        val tc = TypeChecker()
        val result = tc.typeCheck(module, Paths.get("."))
        assertNotNull(result.typedModule, "the sample typechecks")
        HoverInfo.Context(content = src, typeCheckResult = result, typeAliases = tc.getTypeAliases(), parsedModule = module)
    }

    private val lines = src.lines()

    /** Hover at the first [nth] occurrence of [needle] on the line holding [lineHas], [offset] characters into it. */
    private fun at(lineHas: String, needle: String, offset: Int = 0, nth: Int = 0): String? {
        val line = lines.indexOfFirst { it.contains(lineHas) }
        var i = -1
        repeat(nth + 1) { i = lines[line].indexOf(needle, i + 1) }
        require(i >= 0) { "`$needle` on `${lines[line]}`" }
        return HoverInfo.at(ctx, line, i + offset)
    }

    private fun code(hover: String?): String? = hover?.substringAfter("```mezze\n")?.substringBefore("\n```")

    @Test
    fun `no position shows a bare type unless its token is a literal or a constructor`() {
        val bare = Regex("^```mezze\n([^\n]*)\n```$")
        val wrong = ArrayList<String>()
        for ((l, text) in lines.withIndex()) {
            for (c in text.indices) {
                val hover = HoverInfo.at(ctx, l, c) ?: continue
                val shown = bare.matchEntire(hover)?.groupValues?.get(1) ?: continue
                if (" : " in shown || shown.startsWith("effect ") || shown.startsWith("type ")) continue
                val word = HoverInfo.extractWordAt(text, c)
                val literal = word != null && (word[0].isDigit() || HoverInfo.isInsideString(text, c))
                val constructor = word != null && word[0].isUpperCase()
                if (!literal && !constructor) wrong += "${l + 1}:${c + 1} `${word ?: text[c]}` shows `$shown`"
            }
        }
        assertTrue(wrong.isEmpty(), "a bare type is a literal's or a constructed value's, never an enclosing expression's:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun `punctuation and declaration keywords show nothing`() {
        assertNull(at("let area", "{"), "a brace")
        assertNull(at("let area", "->", 0), "an arrow")
        assertNull(at("let area", "->", 1), "an arrow's second character")
        assertNull(at("let area", "="), "the `=` of a let")
        assertNull(at("let shapes", "["), "a bracket")
        assertNull(at("let shapes", ","), "a comma")
        assertNull(at("let area", "let"), "`let`, not the declaration's type")
        assertNull(at("type Shape", "type"), "`type`")
        assertNull(at("let shapes", "let"), "a local `let`, not the block's type")
    }

    @Test
    fun `an operator shows the ability operation it calls, at its operands' types`() {
        val plus = code(at("let total", "+"))
        assertTrue((plus ?: "<none>").startsWith("NumAdd.add : "), "`+`: $plus")
        assertTrue("Int" in plus.orEmpty() && "'" !in plus.orEmpty(), "at its operands' Int: $plus")
        val times = code(at("Circle { r } ->", "*"))
        assertTrue((times ?: "<none>").startsWith("NumMul.mul"), "`*`: $times")
        val gt = code(at("let describe", " > ", 1))
        assertTrue((gt ?: "<none>").startsWith("Ord.gt"), "`>`: $gt")
    }

    @Test
    fun `a field's name where a record is written shows the field`() {
        assertEquals("name : Str", code(at("let p", "name")))
        assertEquals("x : Int", code(at("let p", "x =")))
    }

    @Test
    fun `a constructor in a pattern, nested, and in its declaration shows itself and its type`() {
        assertEquals("Circle { r: Int } : Shape", code(at("Circle { r } ->", "Circle")))
        assertEquals("Some { val: Int } : Option Int", code(at("{ pair = Some { val }", "Some")))
        assertEquals("Circle { r: Int } : Shape", code(at("type Shape", "Circle")))
    }

    @Test
    fun `a pattern's record field and binder show their own types`() {
        val label = code(at("{ pair = Some { val }", "label"))
        assertTrue((label ?: "<none>").endsWith("label : Str"), "the binder: $label")
    }
}
