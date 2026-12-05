package com.mezze.language.parser.regress

import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.parsedast.Loc
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import org.junit.jupiter.api.Test
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The parallel entry gives exactly what the sequential one gives, errors included. */
class ParallelParseTest {
    private val pool = Executors.newFixedThreadPool(4)
    private val tasks = AtomicInteger()
    private val counting = Executor { r -> tasks.incrementAndGet(); pool.execute(r) }

    private fun operators(m: com.mezze.language.parsedast.ParsedModule): List<String> =
        Regex("""f\.mz:(\d+):(\d+)-(\d+):(\d+)""").findAll(m.toString()).map { r ->
            val (a, b, c, d) = r.destructured
            val loc = Loc("f.mz", a.toInt(), b.toInt(), c.toInt(), d.toInt())
            "$loc=${SyntaxMetadata.getOperatorSyntax(loc)}"
        }.distinct().toList()

    private fun render(f: () -> com.mezze.language.parsedast.ParsedModule): String = try {
        val m = f()
        m.toString() + operators(m)
    } catch (e: ParseException) {
        "ERR ${e.errorMessage} @${e.position} ${e.line}:${e.column} ${e.code} ${e.hints}"
    }

    private fun same(src: String): Int {
        val parser = MezzeParser()
        val seq = render { parser.parseParsedModule(src, "f.mz") }
        tasks.set(0)
        val par = render { parser.parseParsedModuleParallel(src, "f.mz", counting, 6, 0) }
        assertEquals(seq, par, src.take(80))
        return tasks.get()
    }

    private val decl = { i: Int ->
        "## doc $i\nlet f$i = { x: Int, y } -> if x > $i && y != 2 then x + y * $i else x - 1 # trailing $i\n"
    }

    @Test
    fun `a large valid file is parsed in several tasks and equals the sequential parse`() {
        val src = "## module doc\n\nuse std::effects::log::{ println }\n\n" + (0 until 300).joinToString("\n") { decl(it) } +
            "\n#{ meta }\npub let z = 1\n# orphan"
        assertTrue(same(src) > 1, "the parallel path was not taken")
    }

    @Test
    fun `comments, metadata, impls and top-level expressions between declarations`() {
        val parts = (0 until 40).map { i ->
            when (i % 5) {
                0 -> "# plain $i\n\n## doc $i\nlet a$i = $i\n"
                1 -> "type T$i = | A$i, B$i { n: Int } |\n"
                2 -> "effect E$i where {\n  op$i: { x: Int } -> Int\n}\n"
                3 -> "let b$i = do\n  let q = $i\n  q + 1\n"
                else -> "#{ m$i }\nlet c$i = [1, 2, $i]\n"
            }
        }
        same(parts.joinToString("\n"))
        same(parts.joinToString("\n") + "\nfoo { a = 1 }\n")
        same("foo { a = 1 }\n" + parts.joinToString("\n"))
    }

    @Test
    fun `a broken declaration, one that swallows the next, and lexer errors give the sequential error`() {
        val ok = (0 until 60).map { decl(it) }
        for (cut in listOf(5, 30, 59)) {
            val broken = ok.toMutableList()
            broken[cut] = broken[cut].replace("=", "").replace(" then", "")
            same(broken.joinToString("\n"))
            val swallowing = ok.toMutableList()
            swallowing[cut] = "let g = { x } ->\n"
            same(swallowing.joinToString("\n"))
            val unclosed = ok.toMutableList()
            unclosed[cut] = "let h = do\n  let k = (1 +\n"
            same(unclosed.joinToString("\n"))
            val lexer = ok.toMutableList()
            lexer[cut] = "let s = \"abc\n"
            same(lexer.joinToString("\n"))
        }
        same("")
        same("# only a comment\n")
        same("let a = 1")
    }

    @Test
    fun `declarations that together spend more than the file's budget fail as the sequential parse does`() {
        // Each takes a few million steps of backtracking, under the budget alone, over it together. The `()` at the
        // bottom is what sends each to the backtracking parser (the fast parser leaves `()` to it, and no longer
        // gives up on nesting this deep).
        val heavy = { k: Int -> "let x$k = " + "f {g = {a} -> ".repeat(142) + "()" + "}".repeat(142) }
        val src = (0 until 4).joinToString("\n\n") { heavy(it) } + "\n"
        // On the stack every frontend parses on (the CLI's, the LSP's, the parse pools'): the backtracking parser
        // goes as deep as the nesting, and on a test thread's default stack it would overflow before the budget trips.
        onBigStack {
            val seq = render { MezzeParser().parseParsedModule(src, "f.mz") }
            assertTrue("P0132" in seq, seq.take(200))
            same(src)
        }
    }

    private fun onBigStack(body: () -> Unit) {
        var failure: Throwable? = null
        val t = Thread(null, { try { body() } catch (e: Throwable) { failure = e } }, "parse", 1L shl 30)
        t.start(); t.join()
        failure?.let { throw it }
    }
}
