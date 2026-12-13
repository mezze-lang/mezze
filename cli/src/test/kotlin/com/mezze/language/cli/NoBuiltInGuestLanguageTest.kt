package com.mezze.language.cli

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * mez has NOTHING language-specific built in (user rule). Every guest
 * language — its launcher, its context options, how it evaluates an
 * expression, where its packages go — is declared by its PROVIDER package's
 * `[polyglot.provider]`, and a project names languages only by the id of its
 * `[polyglot.<id>]` table.
 *
 * This scans the main sources of every module that makes up `mez` (cli,
 * interpreter, typechecker, stdlib, lsp, langservice) and fails on CODE that
 * names a guest language: a GraalVM language id as a string literal, a
 * language implementation's package, a launcher's main class, a language's
 * own option name, or the retired `{graalpy}` token. Comments are not
 * scanned — naming a language as an example in prose is fine; behaviour
 * keyed on one is not.
 *
 * `MEZZE_LANGUAGE_SCAN_ROOT=<dir>` (or `-Dmezze.languageScan.root`) scans another checkout (how the scan was
 * shown to fail on the tree before providers declared everything).
 */
class NoBuiltInGuestLanguageTest {

    private val modules = listOf(
        "cli/src/main", "interpreter/src/main", "typechecker/src/main",
        "stdlib/src/main", "stdlib/std", "lsp/src/main", "langservice/src/main",
    )

    /** What may not appear in code. Each is a (what, regex) pair. */
    private val forbidden: List<Pair<String, Regex>> = listOf(
        "a GraalVM language id as a string literal" to
            Regex(""""(python|js|javascript|wasm|ruby|llvm|R|java\.(?:python|js))"""" ),
        "a guest language implementation's package" to
            Regex("""(com[./]oracle[./]graal[./]python|com[./]oracle[./]truffle[./]js|org[./]graalvm[./]wasm|com[./]oracle[./]truffle[./]llvm|org[./]truffleruby|org[./]graalvm[./]python|org[./]graalvm[./]js)\b"""),
        "a guest launcher's main class" to Regex("""\bGraalPythonMain\b|\bJSLauncher\b"""),
        "a guest language's own option" to
            Regex("""\b(PythonPath|PosixModuleBackend|commonjs-require(?:-cwd)?|ecmascript-version)\b"""),
        "the retired {graalpy} token" to Regex("""\{graalpy\}"""),
    )

    private fun repoRoot(): File {
        (System.getProperty("mezze.languageScan.root") ?: System.getenv("MEZZE_LANGUAGE_SCAN_ROOT"))?.let { return File(it) }
        var d: File? = File(System.getProperty("user.dir")).absoluteFile
        while (d != null && !File(d, "settings.gradle.kts").isFile) d = d.parentFile
        return d ?: error("no settings.gradle.kts above ${System.getProperty("user.dir")}")
    }

    @Test
    fun `no main source of mez names a guest language`() {
        val root = repoRoot()
        val hits = mutableListOf<String>()
        var scanned = 0
        for (m in modules) {
            val dir = File(root, m)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java", "mz") }.forEach { f ->
                scanned++
                val code = if (f.extension == "mz") stripHashComments(f.readText()) else stripCComments(f.readText())
                code.lines().forEachIndexed { i, line ->
                    for ((what, re) in forbidden) {
                        re.find(line)?.let { hits += "${f.relativeTo(root)}:${i + 1}: $what — `${it.value}`: ${line.trim().take(140)}" }
                    }
                }
            }
        }
        assertTrue(scanned > 500, "scanned only $scanned files under $root — wrong root?")
        if (hits.isNotEmpty()) fail(
            "mez must know no guest language — move this into the provider's [polyglot.provider] " +
                "(${hits.size} site${if (hits.size == 1) "" else "s"}):\n" + hits.joinToString("\n"),
        )
    }

    /** The scan itself: a literal in code is found, the same words in a comment are not. */
    @Test
    fun `the scan sees code and skips comments`() {
        val src = """
            // "python" in a line comment
            /* "js" in a block comment, com.oracle.truffle.js too */
            /** KDoc naming {graalpy} */
            val url = "https://example.com" // "wasm"
            val id = "python"
        """.trimIndent()
        val code = stripCComments(src)
        assertTrue(code.contains("\"python\""), code)
        assertTrue(!code.contains("\"js\"") && !code.contains("{graalpy}") && !code.contains("\"wasm\""), code)
        assertTrue(code.contains("https://example.com"), "a // inside a string is not a comment: $code")
        val mz = stripHashComments("# \"python\"\nlet x = \"js\" # \"wasm\"\nlet u = \"a#b\"")
        assertTrue(mz.contains("\"js\"") && !mz.contains("\"python\"") && !mz.contains("\"wasm\"") && mz.contains("a#b"), mz)
    }

    /** Kotlin/Java source with `//` and `/* */` comments blanked; strings, chars and text blocks kept. */
    private fun stripCComments(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                s.startsWith("\"\"\"", i) -> {
                    val end = s.indexOf("\"\"\"", i + 3).let { if (it < 0) s.length else it + 3 }
                    out.append(s, i, end); i = end
                }
                c == '"' || c == '\'' -> {
                    var j = i + 1
                    while (j < s.length && s[j] != c && s[j] != '\n') { if (s[j] == '\\') j++; j++ }
                    val end = minOf(j + 1, s.length)
                    out.append(s, i, end); i = end
                }
                s.startsWith("//", i) -> {
                    val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                    i = end
                }
                s.startsWith("/*", i) -> {
                    val end = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }
                    // Keep the line count, so hits name the right line.
                    out.append("\n".repeat(s.substring(i, end).count { it == '\n' })); i = end
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** Mezze source with `#` comments blanked; strings kept. */
    private fun stripHashComments(s: String): String = s.lines().joinToString("\n") { line ->
        var inStr = false
        var cut = line.length
        var k = 0
        while (k < line.length) {
            val ch = line[k]
            if (ch == '\\' && inStr) { k += 2; continue }
            if (ch == '"') inStr = !inStr
            if (ch == '#' && !inStr) { cut = k; break }
            k++
        }
        line.substring(0, cut)
    }
}
