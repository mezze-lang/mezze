package com.mezze.language.parser.regress

import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import com.mezze.language.parser.internal.Lexer

/** One-line renderings of what the parser and lexer make of a source, for exact-value tests. */
object Describe {
    private fun err(e: ParseException) =
        "${e.errorMessage} @${e.position} ${e.line}:${e.column} ${e.code} ${e.hints}"

    fun parse(src: String): String = try {
        val m = MezzeParser().parseParsedModule(src, "t.mz")
        "OK " + m.decls.joinToString(" ") { d ->
            if (d is ParsedLetDecl) "${d.value.javaClass.simpleName}@${d.value.loc}" else d.javaClass.simpleName
        }
    } catch (e: ParseException) { "ERR " + err(e) }

    fun recovery(src: String): String {
        val r = MezzeParser().parseWithRecovery(src, "t.mz")
        return "decls=" + r.module.decls.joinToString(",") { d ->
            if (d is ParsedLetDecl) "${d.value.javaClass.simpleName}@${d.value.loc}" else d.javaClass.simpleName
        } + " errors=" + r.errors.joinToString(" ; ") { err(it) }
    }

    fun tokens(src: String): String = Lexer(src).tokenize().joinToString(" ") {
        "${it.type}'${it.text.replace("\n", "\\n").replace("\r", "\\r")}'@${it.position}/${it.line}:${it.column}"
    }
}

object Probe {
    private fun lit(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '\\' -> sb.append("\\\\")
            c == '"' -> sb.append("\\\"")
            c == '$' -> sb.append("\\$")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c.code < 32 || c.code > 126 -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    fun run(c: Case): String = when (c.kind) {
        "parse" -> Describe.parse(c.src)
        "rec" -> Describe.recovery(c.src)
        else -> Describe.tokens(c.src)
    }

    /** Prints the rows of Expected.kt for the current parser: `Probe > Expected.kt` regenerates it. */
    @JvmStatic
    fun main(args: Array<String>) {
        println("package com.mezze.language.parser.regress\n")
        println("object Expected {")
        println("    val rows: List<Pair<Case, String>> = listOf(")
        for (c in Cases.all) {
            println("        Case(${lit(c.group)}, ${lit(c.kind)}, ${lit(c.src)}) to")
            println("            ${lit(run(c))},")
        }
        println("    )")
        println("}")
    }
}

class Case(val group: String, val kind: String, val src: String)

object Cases {
    private val a = "\u0661" // Arabic-Indic digit one
    val all: List<Case> = listOf(
        // A: dispatch tie and fallback
        Case("A", "parse", "let x = )"),
        Case("A", "parse", "let x = \"a \$(1 +) b\""),
        Case("A", "parse", "let x = if 1 then"),
        Case("A", "parse", "let x = 99999999999999999999"),
        Case("A", "parse", "let x = 99999999999999999999n"),
        Case("A", "parse", "let x = `"),
        Case("A", "parse", "let x = `a"),
        Case("A", "parse", "let x = perform"),
        Case("A", "parse", "let x = (1 *)"),
        Case("A", "parse", "let x = (1 +)"),
        Case("A", "parse", "let x = (1 -)"),
        Case("A", "parse", "let x = {a = 1 +}"),
        Case("A", "parse", "let y = f { a = \"a \$(1 +)\" }"),
        Case("A", "parse", "let y = [1, \"a \$(1 +)\"]"),
        Case("A", "parse", "let y = 1 + \"a \$(1 +)\""),
        Case("A", "rec", "let y = (1 *)\nlet z = 2"),
        Case("A", "parse", "let x = ()"),
        Case("A", "parse", "let x = () -> 1"),
        Case("A", "parse", "let x = let"),
        Case("A", "parse", "let x = 3."),
        // B: lazy messages
        Case("B", "parse", "let = 1"),
        Case("B", "parse", "let 5 = 1"),
        Case("B", "parse", "let \"s\" = 1"),
        Case("B", "parse", "let\n= 1"),
        Case("B", "parse", "let"),
        Case("B", "parse", "let x ="),
        Case("B", "parse", "let x = [1 2]"),
        Case("B", "parse", "let x = [1, \"a\" \"b\"]"),
        Case("B", "parse", "type T = | "),
        Case("B", "parse", "type T = | A,"),
        Case("B", "parse", "type"),
        Case("B", "parse", "let x: = 1"),
        Case("B", "parse", "let x: { a: Int = 1"),
        Case("B", "parse", "let f = { a: Int, } ->"),
        Case("B", "parse", "let x = match 1 is\n  5 -> 1\n  foo bar"),
        Case("B", "parse", "let x = match 1 is\n  3.5x -> 1"),
        Case("B", "parse", "let x = match 1 is\n  [1 2] -> 1"),
        Case("B", "parse", "let x = do\n  x = 1\n  x"),
        Case("B", "rec", "let x = do\n  x = 1\n  x"),
        Case("B", "rec", "let a = 1\nlet = 2\nlet b = 3"),
        // C: brace table
        Case("C", "parse", "let f = {x} -> x"),
        Case("C", "parse", "let f = {x}\n\n-> x"),
        Case("C", "parse", "let r = {a = {b = 1}}"),
        Case("C", "parse", "let f = {a = {b}} -> a"),
        Case("C", "parse", "let r = {a = 1"),
        Case("C", "parse", "let f = {x"),
        Case("C", "parse", "let f = {x} ->"),
        Case("C", "parse", "let g = h {x = {y}} -> 1"),
        Case("C", "rec", "let a = }\nlet f = {x} -> x"),
        Case("C", "rec", "let s = \"}\"\nlet f = {x} -> x\nlet r = {x = 1}"),
        Case("C", "rec", "let a = {x = 1}}\nlet f = {x} -> x"),
        // D: non-ASCII and lexer locations
        Case("D", "parse", "let café = 1"),
        Case("D", "parse", "let 変数 = 2"),
        Case("D", "tok", "let café = 1"),
        Case("D", "tok", "let 変数 = 2"),
        Case("D", "tok", "let x$a = 1"),
        Case("D", "tok", "let ${a}x = 1"),
        Case("D", "tok", "$a"),
        Case("D", "tok", "let x = '\u03b1"),
        Case("D", "tok", "'\u03b1 'b"),
        Case("D", "tok", "let \uD835\uDC31 = 1"),
        Case("D", "tok", "x\uD835\uDC31y"),
        Case("D", "tok", "\uFEFFlet x = 1"),
        Case("D", "parse", "\uFEFFlet x = 1"),
        Case("D", "tok", "let a = 1\r\nlet b = 2\r\n"),
        Case("D", "tok", "let a = 1\n\tlet b = 2\n\t\tx"),
        Case("D", "parse", "let a = 1\r\nlet = 2"),
        Case("D", "tok", "1_000.5_0 3//4 1_0 2n 7//8"),
        Case("D", "tok", "let x = \"abc"),
        Case("D", "tok", "let x = \"a\nb\" 1"),
        Case("D", "tok", "let x = 1 #x"),
        Case("D", "tok", "#x"),
        Case("D", "tok", "## ok\n# ok\n#"),
        Case("D", "tok", "#{ a }\n#{ a"),
        Case("D", "tok", "a !( b ) f!(g(\")\") h)"),
        Case("D", "tok", "True False Some None Ok Err Trues Somex Nonee Truee"),
        Case("D", "tok", "performs abilityx lets let_ _ __ a1 A1"),
    )
}
