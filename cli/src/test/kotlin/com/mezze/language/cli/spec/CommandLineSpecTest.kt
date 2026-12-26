package com.mezze.language.cli.spec

import com.mezze.language.cli.spec.completion.Answer
import com.mezze.language.cli.spec.completion.Completer
import com.mezze.language.cli.spec.completion.Shell
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CommandLineSpecTest {

    @TempDir
    lateinit var dir: File

    private fun read(vararg words: String): CommandLine = CommandLine.read(Commands.find(words.first())!!, words.drop(1))

    private fun problems(vararg words: String) = OptionCheck.problems(read(*words))

    // ── reading ────────────────────────────────────────────────────────────────────────────────────

    @Test fun `a subcommand is named, an option takes the value after it, the rest are arguments`() {
        val line = read("config", "--app", "web", "explain", "jvm")
        assertEquals(listOf("config", "explain"), line.path.map { it.name })
        assertEquals("web", line.options.single().value)
        assertEquals(listOf("jvm"), line.arguments.map { it.text })
    }

    @Test fun `nothing after -- is read`() {
        val line = read("exec", "--app", "cli", "--", "--verbose", "--nope")
        assertTrue(line.words.last() is CommandLine.Word.ProgramArgs)
        assertTrue(problems("exec", "--", "--nope").isEmpty())
    }

    @Test fun `code is not taken for options - a negative number, an arrow, a -x in eval`() {
        assertTrue(problems("eval", "-1").isEmpty())
        assertTrue(problems("eval", "-x").isEmpty())
        assertTrue(problems("search", "{", "x:", "Int", "}", "->", "Int").isEmpty())
    }

    // ── checking ───────────────────────────────────────────────────────────────────────────────────

    @Test fun `an option a command does not have is refused, with the one it nearly was`() {
        val p = problems("check", "--tpyes").single()
        assertEquals("`mez check` has no option `--tpyes`", p.message)
        assertEquals("did you mean `--types`?", p.fix)
        assertEquals("`mez check` has no option `-q`", problems("check", "-q").single().message)
    }

    @Test fun `a subcommand's options are its own`() {
        assertTrue(problems("toolchain", "shell", "--rebuild").isEmpty())
        assertEquals("`mez toolchain list` has no option `--rebuild`", problems("toolchain", "list", "--rebuild").single().message)
    }

    @Test fun `the configuration flags are every project command's, and not init's`() {
        assertTrue(problems("dev", "--jvm-opt", "-Xmx2g", "--store-dir", "x", "--native=full").isEmpty())
        assertEquals(1, problems("fmt", "--jvm-opt", "-Xmx2g").size)
    }

    @Test fun `a value is given as the option takes it`() {
        assertEquals("write `--count=<N>`", problems("sample", "total", "--count", "5").first().fix)
        assertTrue(problems("sample", "total", "--count=5").isEmpty())
        assertEquals("`--types` takes no value", problems("check", "--types=yes").single().message)
    }

    @Test fun `an editor's own options for lsp are let through`() {
        assertTrue(problems("lsp", "--stdio", "--clientProcessId=42").isEmpty())
    }

    @Test fun `a command that is not one names the nearest`() {
        assertEquals("did you mean `mez check`?", OptionCheck.unknownCommand("chek").fix)
    }

    // ── help ───────────────────────────────────────────────────────────────────────────────────────

    @Test fun `every command and subcommand has help, listing each of its shown options`() {
        fun visit(path: List<Command>) {
            val text = Help.command(path)
            for (o in path.last().options.filter { !it.hidden }) assertTrue(o.name in text, "${path.map { it.name }}: ${o.name}")
            assertTrue(path.last().options.filter { it.hidden }.none { Regex("\\s${Regex.escape(it.name)}\\b").containsMatchIn(text) })
            path.last().subcommands.forEach { visit(path + it) }
        }
        Commands.ALL.forEach { visit(listOf(it)) }
        val top = Help.top("v")
        assertTrue(Commands.ALL.filter { !it.hidden }.all { "  ${it.name} " in top })
        assertTrue("sync" !in top, "hidden commands are not listed")
    }

    // ── completion ─────────────────────────────────────────────────────────────────────────────────

    private fun project() {
        File(dir, "Mezze.toml").writeText("""
            [package]
            name = "p"
            version = "0.1.0"

            [[app]]
            name = "web"
            path = "src/web.mz"
            entry = "main"

            [[app]]
            name = "worker"
            path = "src/worker.mz"
            entry = "main"
        """.trimIndent())
    }

    private fun answer(vararg words: String): Answer = Completer.complete(words.toList(), words.size - 1, dir)

    private fun complete(vararg words: String): List<String> = answer(*words).candidates.map { it.value }

    @Test fun `commands, then a command's own options, less those given`() {
        assertEquals(listOf("check"), complete("ch"))
        assertTrue("sync" !in complete(""), "hidden commands are not offered")
        val opts = complete("check", "--types", "--")
        assertTrue("--app" in opts && "--json" in opts && "--types" !in opts, "$opts")
        assertTrue("--deps-dir" !in opts, "only the flags the command lists: $opts")
    }

    @Test fun `an app's name, after --app or --app=`() {
        project()
        assertEquals(listOf("web", "worker"), complete("check", "--app", ""))
        assertEquals(listOf("--app=web"), complete("build", "--app=we"))
    }

    @Test fun `subcommands, then their arguments`() {
        assertEquals(listOf("pin"), complete("toolchain", "pi"))
        assertTrue("jvm" in complete("config", "explain", ""))
        assertEquals(Answer.NONE, answer("exec", "--", ""))
    }

    @Test fun `an empty word after a command is its options and what it takes next - not files alone`() {
        val check = answer("check", "")
        assertEquals(Answer.Files.MZ, check.files)
        assertTrue(listOf("--types", "--app", "--app-all", "--json").all { o -> check.candidates.any { it.value == o } }, "$check")
        // A command that takes no argument still offers its options.
        assertTrue(complete("build", "").containsAll(listOf("--native", "--out-dir")), "${complete("build", "")}")
        // A word begun is what it begins: a file name, or an option.
        assertEquals(Answer(files = Answer.Files.MZ), answer("check", "sr"))
        assertEquals(null, answer("check", "--").files)
    }

    @Test fun `a joined value is offered as --opt= so the value follows`() {
        assertEquals(listOf("--count="), complete("sample", "total", "--cou"))
    }

    @Test fun `error codes, with their titles`() {
        val codes = answer("--explain", "T020").candidates
        assertTrue(codes.any { it.value == "T0201" && it.help.isNotEmpty() }, "$codes")
    }

    @Test fun `bash's split --opt = value is joined back, and answered for the value alone`() {
        project()
        val request = Shell.BASH.request(listOf("check", "--app", "=", "we"), 3)
        assertEquals(Shell.Request(listOf("check", "--app=we"), 1, afterEquals = true), request)
        val answer = Completer.complete(request.words, request.index, dir)
        assertEquals(listOf("web"), Shell.BASH.lines(answer, request))
        assertNull(Shell.named("tcsh"))
    }
}
