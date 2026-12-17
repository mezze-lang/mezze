package com.mezze.language.parser.tools

import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import java.io.File
import java.util.Random

/**
 * Manual tool for the quality of parser error messages, run from a JVM main:
 *
 *   ErrorMutationHarness [-Dper=N] [-Dseed=S] [-Dshow=K] [-Dtsv=OUT] ROOT...
 *
 * Every ROOT is a directory of `.mz` files or a `.ts` file whose `code: \`…\`` template
 * literals are Mezze programs. Each input that parses cleanly is broken in small ways
 * (delete, duplicate or swap a token, drop a closer, an `->`/`=`/`is`/`then`/`else`/`in`/`,`/`do`,
 * re-indent a line, insert a stray keyword) and parsed with recovery. Every rejection is
 * graded on where it points, how it is worded, how many errors one mistake makes, whether
 * the declarations after it survive, and whether the parser crashed. The summary prints the
 * distribution and the worst message templates, by frequency times badness.
 */
object ErrorMutationHarness {
    private class Input(val id: String, val source: String)
    private class Tok(val kind: String, val text: String, val start: Int, val end: Int, val line: Int)
    /** [openerStart]: for a dropped closer, where its opener is; an error there is located too. */
    private class Mutation(val kind: String, val source: String, val siteStart: Int, val siteEnd: Int, val what: String, val openerStart: Int = -1)

    private val CLOSERS = setOf("}", ")", "]", "|")
    private val DROPPABLE = setOf("->", "=", "is", "then", "else", "in", ",", "do")
    private val STRAY = listOf("let", "match", "then", "type", "else", "is", "do", "in", "->", "=", ")", "}")

    /** Grammar-ish names a reader should never see. */
    private val INTERNAL = Regex(
        "\\b(IDENTIFIER|NEWLINE|EOF|LBRACE|RBRACE|LPAREN|RPAREN|LBRACKET|RBRACKET|ARROW|ASSIGN|COMMA|COLON|" +
            "DOUBLE_COLON|PIPE_OP|PIPE|ELLIPSIS|PLACEHOLDER|INTEGER|STRING|BOOLEAN|MACRO_INPUT|TokenType|" +
            "No alternatives|alternatives matched|Exception|null|parser combinator|fast path|kotlin\\.|java\\.)\\b"
    )

    @JvmStatic
    fun main(args: Array<String>) {
        var failure: Throwable? = null
        val t = Thread(null, { try { run(args.toList()) } catch (e: Throwable) { failure = e } }, "harness", 512L * 1024 * 1024)
        t.start(); t.join()
        failure?.let { it.printStackTrace(); System.exit(2) }
    }

    private class Graded(
        val mutation: Mutation,
        val input: String,
        val errors: List<ParseException>,
        val crash: Throwable?,
        val tokDist: Int,
        val lineDist: Int,
        val lostDecls: Int,
    )

    private fun run(roots: List<String>) {
        if (roots.firstOrNull() == "probe") {
            // probe FILE: snippets separated by lines of `----`; prints every error of each.
            val parser = MezzeParser()
            for (snippet in File(roots[1]).readText().split(Regex("\n----\n"))) {
                println("=== " + snippet.trim().replace("\n", "⏎ ").take(150))
                val res = try { parser.parseWithRecovery(snippet, "f.mz") } catch (e: Throwable) { println("  CRASH $e"); continue }
                if (res.errors.isEmpty()) println("  (parses)")
                for (e in res.errors) {
                    println("  ${e.line}:${e.column} len=${e.length} [${e.code.name}] ${e.errorMessage}")
                    e.hints.forEach { println("     hint: $it") }
                }
            }
            return
        }
        val per = System.getProperty("per", "12").toInt()
        val rnd = Random(System.getProperty("seed", "7").toLong())
        val parser = MezzeParser()
        val inputs = load(roots).filter { i ->
            runCatching { parser.parseWithRecovery(i.source, "f.mz").errors.isEmpty() }.getOrDefault(false)
        }
        println("inputs that parse cleanly: ${inputs.size}")
        val graded = ArrayList<Graded>()
        var accepted = 0
        for (inp in inputs) {
            val toks = tokens(parser, inp.source)
            if (toks.size < 4) continue
            val origDecls = parser.parseWithRecovery(inp.source, "f.mz").module.decls.size
            for (m in mutations(inp.source, toks, per, rnd)) {
                var crash: Throwable? = null
                val res = try { parser.parseWithRecovery(m.source, "f.mz") } catch (e: Throwable) { crash = e; null }
                if (res != null && res.errors.isEmpty()) { accepted++; continue }
                val errs = res?.errors ?: emptyList()
                val mt = tokens(parser, m.source)
                val lineStarts = lineStarts(m.source)
                val siteLine = lineOf(lineStarts, m.siteStart)
                var tokDist = Int.MAX_VALUE; var lineDist = Int.MAX_VALUE
                errs.firstOrNull()?.let { e ->
                    val off = if (e.line > 0) lineStarts.getOrElse(e.line - 1) { m.source.length } + (e.column - 1).coerceAtLeast(0) else e.position
                    tokDist = tokenDistance(mt, off, m.siteStart, m.siteEnd)
                    if (m.openerStart >= 0) tokDist = minOf(tokDist, tokenDistance(mt, off, m.openerStart, m.openerStart + 1))
                    lineDist = kotlin.math.abs(e.line - siteLine)
                }
                val lost = if (res == null) 0 else (origDecls - res.module.decls.size - 1).coerceAtLeast(0)
                graded.add(Graded(m, inp.id, errs, crash, tokDist, lineDist, lost))
            }
        }
        report(graded, accepted)
    }

    private fun report(gs: List<Graded>, accepted: Int) {
        val n = gs.size
        fun pct(k: Int) = if (n == 0) "0" else "%.1f%%".format(100.0 * k / n)
        val crashes = gs.count { it.crash != null }
        val firsts = gs.mapNotNull { it.errors.firstOrNull() }
        val within1 = gs.count { it.tokDist <= 1 }
        val within3 = gs.count { it.tokDist <= 3 }
        val sameLine = gs.count { it.lineDist == 0 }
        val internal = firsts.count { INTERNAL.containsMatchIn(it.errorMessage) }
        val uncategorized = firsts.count { it.code.name == "UNCATEGORIZED" }
        val cascades = gs.count { it.errors.size > 1 }
        val lost = gs.count { it.lostDecls > 0 }
        val allErrs = gs.sumOf { it.errors.size }
        val allInternal = gs.sumOf { g -> g.errors.count { INTERNAL.containsMatchIn(it.errorMessage) } }
        println("mutations rejected: $n   (still accepted: $accepted)")
        println("crashes:                         $crashes (${pct(crashes)})")
        println("first error within 1 token:      $within1 (${pct(within1)})")
        println("first error within 3 tokens:     $within3 (${pct(within3)})")
        println("first error on the mutated line: $sameLine (${pct(sameLine)})")
        println("first error has internal names:  $internal (${pct(internal)})")
        println("any error has internal names:    $allInternal of $allErrs errors")
        println("first error UNCATEGORIZED:       $uncategorized (${pct(uncategorized)})")
        println("more than one error (cascade):   $cascades (${pct(cascades)})")
        println("later declarations lost:         $lost (${pct(lost)})")
        println()
        println("by mutation kind: kind n within1 sameLine cascade lost")
        for ((k, v) in gs.groupBy { it.mutation.kind }.toSortedMap()) {
            println("  %-10s %5d %5.1f%% %5.1f%% %5.1f%% %5.1f%%".format(k, v.size,
                100.0 * v.count { it.tokDist <= 1 } / v.size, 100.0 * v.count { it.lineDist == 0 } / v.size,
                100.0 * v.count { it.errors.size > 1 } / v.size, 100.0 * v.count { it.lostDecls > 0 } / v.size))
        }
        // Templates, by frequency × badness.
        class Agg(val template: String) { var count = 0; var bad = 0.0; var far = 0; var casc = 0; val examples = ArrayList<Graded>() }
        val aggs = HashMap<String, Agg>()
        for (g in gs) {
            val e = g.errors.firstOrNull()
            val tpl = if (g.crash != null) "CRASH " + g.crash.javaClass.simpleName + ": " + template(g.crash.message ?: "") else template(e!!.errorMessage)
            val a = aggs.getOrPut(tpl) { Agg(tpl) }
            a.count++
            var b = 0.0
            if (g.crash != null) b += 10
            if (e != null && INTERNAL.containsMatchIn(e.errorMessage)) b += 3
            if (g.tokDist > 3) b += 2 else if (g.tokDist > 1) b += 1
            if (g.lineDist > 2) b += 1
            if (g.errors.size > 1) { b += 1; a.casc++ }
            if (g.lostDecls > 0) b += 1
            if (e != null && e.hints.isEmpty() && e.code.name == "UNCATEGORIZED") b += 0.5
            if (g.tokDist > 3) a.far++
            a.bad += b
            if (a.examples.size < 40) a.examples.add(g)
        }
        val show = System.getProperty("show", "25").toInt()
        println()
        println("worst templates (score = total badness):")
        for (a in aggs.values.sortedByDescending { it.bad }.take(show)) {
            println("== score %.0f  n=%d  far=%d  cascade=%d  :: %s".format(a.bad, a.count, a.far, a.casc, a.template.take(160)))
            val ex = a.examples.sortedBy { it.mutation.source.length }.take(2)
            for (g in ex) {
                println("   [${g.mutation.kind}] ${g.mutation.what} in ${g.input}  tokDist=${if (g.tokDist == Int.MAX_VALUE) "-" else g.tokDist} lineDist=${g.lineDist} errs=${g.errors.size}")
                val ctx = context(g.mutation.source, g.mutation.siteStart)
                println("     site: $ctx")
                g.errors.take(3).forEach { e -> println("     -> ${e.line}:${e.column} [${e.code.name}] ${e.errorMessage.replace("\n", " / ").take(220)}") }
                g.crash?.let { println("     CRASH ${it.javaClass.name}: ${it.message?.take(200)}") }
            }
        }
        System.getProperty("tsv")?.let { out ->
            File(out).printWriter().use { w ->
                for (g in gs) {
                    val e = g.errors.firstOrNull()
                    w.println(listOf(g.mutation.kind, g.input, g.mutation.what, g.tokDist, g.lineDist, g.errors.size, g.lostDecls,
                        e?.code?.name ?: "", e?.let { "${it.line}:${it.column}" } ?: "", context(g.mutation.source, g.mutation.siteStart).replace("\t", " "), (e?.errorMessage ?: ("CRASH " + g.crash)).replace("\n", " / ").replace("\t", " ")).joinToString("\t"))
                }
            }
        }
    }

    private fun context(src: String, at: Int): String {
        val ls = src.lastIndexOf('\n', (at - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
        val le = src.indexOf('\n', at).let { if (it < 0) src.length else it }
        return src.substring(ls, le).trim().take(140)
    }

    fun template(msg: String): String = msg.lineSequence().first()
        .replace(Regex("'[^']*'"), "'_'")
        .replace(Regex("`[^`]*`"), "`_`")
        .replace(Regex("\"[^\"]*\""), "\"_\"")
        .replace(Regex("\\b\\d+\\b"), "N")

    private fun tokenDistance(toks: List<Tok>, off: Int, siteStart: Int, siteEnd: Int): Int {
        fun idx(o: Int): Int { var i = toks.indexOfFirst { it.end > o }; if (i < 0) i = toks.size; return i }
        val e = idx(off)
        val a = idx(siteStart)
        val b = idx((siteEnd - 1).coerceAtLeast(siteStart))
        return if (e in a..b) 0 else minOf(kotlin.math.abs(e - a), kotlin.math.abs(e - b))
    }

    private fun lineStarts(s: String): IntArray {
        val out = ArrayList<Int>(); out.add(0)
        for (i in s.indices) if (s[i] == '\n') out.add(i + 1)
        return out.toIntArray()
    }

    private fun lineOf(starts: IntArray, off: Int): Int {
        var lo = 0; var hi = starts.size - 1
        while (lo < hi) { val mid = (lo + hi + 1) / 2; if (starts[mid] <= off) lo = mid else hi = mid - 1 }
        return lo + 1
    }

    private fun tokens(parser: MezzeParser, src: String): List<Tok> {
        val ls = lineStarts(src)
        return parser.lex(src, 1, 1).filter { it.kind != "newline" && it.kind != "comment" }.map { t ->
            val s = ls[t.line - 1] + t.column - 1
            val e = ls.getOrElse(t.endLine - 1) { src.length } + t.endColumn
            Tok(t.kind, t.text, s, e.coerceAtMost(src.length).coerceAtLeast(s + 1), t.line)
        }
    }

    private fun mutations(src: String, toks: List<Tok>, per: Int, rnd: Random): List<Mutation> {
        val out = ArrayList<Mutation>()
        fun pick(n: Int) = rnd.nextInt(n)
        fun splice(a: Int, b: Int, with: String) = src.substring(0, a) + with + src.substring(b)
        fun opener(i: Int): Int {
            val open = mapOf("}" to "{", ")" to "(", "]" to "[")[toks[i].text] ?: return -1
            var depth = 0
            for (j in i - 1 downTo 0) {
                val x = toks[j].text
                if (x == toks[i].text) depth++
                else if (x == open) { if (depth == 0) return toks[j].start; depth-- }
            }
            return -1
        }
        repeat(per) {
            val i = pick(toks.size); val t = toks[i]
            out.add(Mutation("delete", splice(t.start, t.end, ""), t.start, t.start + 1, "delete '${t.text.take(20)}'", opener(i)))
        }
        repeat(per) {
            val i = pick(toks.size); val t = toks[i]
            out.add(Mutation("duplicate", splice(t.end, t.end, " " + t.text), t.end, t.end + 1 + t.text.length, "duplicate '${t.text.take(20)}'"))
        }
        repeat(per) {
            val i = pick(toks.size - 1); val a = toks[i]; val b = toks[i + 1]
            if (a.line == b.line && a.text != b.text) {
                val between = src.substring(a.end, b.start)
                out.add(Mutation("swap", src.substring(0, a.start) + b.text + between + a.text + src.substring(b.end), a.start, b.end, "swap '${a.text.take(12)}' '${b.text.take(12)}'"))
            }
        }
        val closers = toks.indices.filter { toks[it].text in CLOSERS }
        repeat(minOf(per, closers.size)) {
            val i = closers[pick(closers.size)]; val t = toks[i]
            out.add(Mutation("dropclose", splice(t.start, t.end, ""), t.start, t.start + 1, "drop '${t.text}'", opener(i)))
        }
        val drops = toks.filter { it.text in DROPPABLE }
        repeat(minOf(per, drops.size)) {
            val t = drops[pick(drops.size)]
            out.add(Mutation("dropkw", splice(t.start, t.end, ""), t.start, t.start + 1, "drop '${t.text}'"))
        }
        val lines = src.split('\n')
        val starts = lineStarts(src)
        repeat(per) {
            val li = pick(lines.size)
            val l = lines[li]
            if (l.isNotBlank() && !l.trimStart().startsWith("#")) {
                val ind = l.length - l.trimStart().length
                val delta = if (ind >= 2 && rnd.nextBoolean()) -2 else if (rnd.nextBoolean()) 2 else 1
                val newInd = (ind + delta).coerceAtLeast(0)
                val a = starts[li]
                out.add(Mutation("reindent", splice(a, a + ind, " ".repeat(newInd)), a + newInd, a + newInd + 1, "indent line ${li + 1} $ind->$newInd"))
            }
        }
        repeat(per) {
            val i = pick(toks.size); val t = toks[i]; val kw = STRAY[pick(STRAY.size)]
            out.add(Mutation("insert", splice(t.start, t.start, "$kw "), t.start, t.start + kw.length, "insert '$kw' before '${t.text.take(12)}'"))
        }
        return out
    }

    private fun load(roots: List<String>): List<Input> {
        val out = ArrayList<Input>()
        for (r in roots) {
            val f = File(r)
            if (f.isFile && f.name.endsWith(".ts")) {
                val text = f.readText()
                var i = 0
                for (m in Regex("code:\\s*`((?:[^`\\\\]|\\\\.)*)`").findAll(text)) {
                    val src = m.groupValues[1].replace("\\`", "`").replace("\\$", "$").replace("\\\\", "\\")
                    out.add(Input("${f.name}#${i++}", src))
                }
            } else {
                f.walkTopDown().filter { it.isFile && it.name.endsWith(".mz") && "/build/" !in it.path }.sortedBy { it.path }
                    .forEach { out.add(Input(it.path, it.readText())) }
            }
        }
        return out
    }
}
