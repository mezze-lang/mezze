package com.mezze.language.parser.tools

import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import com.mezze.language.parser.internal.Lexer
import java.io.File
import java.security.MessageDigest
import java.util.Random

/**
 * Manual tools for parser performance work, run from a JVM main:
 *   bench  ROOT...            lexing and parsing speed over every .mz under the roots
 *   record OUT ROOT...        write one digest per input (and per mutation of it) to OUT
 *   check  GOLDEN ROOT...     parse the same inputs and report every digest that differs
 * A ROOT that is a file ending in .ndjson holds captured sources (MEZZE_CORPUS_CAPTURE).
 */
object ParserTools {
    class Input(val id: String, val source: String)

    @JvmStatic
    fun main(args: Array<String>) {
        var failure: Throwable? = null
        val t = Thread(null, {
            try { run(args) } catch (e: Throwable) { failure = e }
        }, "parser-tools", 256L * 1024 * 1024)
        t.start(); t.join()
        failure?.let { it.printStackTrace(); System.exit(2) }
    }

    private fun run(args: Array<String>) {
        when (args[0]) {
            "bench" -> bench(load(args.drop(1)), System.getProperty("passes", "30").toInt())
            "cold" -> cold(args.drop(1))
            "benchpar" -> benchPar(load(args.drop(1)))
            "checkpar" -> {
                // The parallel entry, forced on every input, must give the digest of the plain one.
                val golden = File(args[1]).readLines().filter { it.isNotEmpty() }.associate {
                    it.substringBefore('\t') to it.substringAfter('\t')
                }
                val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
                val par = System.getProperty("par", "16").toInt()
                val parser = MezzeParser()
                var bad = 0
                var n = 0
                for (inp in withMutations(load(args.drop(2)))) {
                    val d = try {
                        "OK " + parser.parseParsedModuleParallel(inp.source, "f.mz", pool, par, 0).toString() + operatorMetadata()
                    } catch (e: Throwable) { exn(e) }
                    n++
                    if (digestOf(d).substring(0, 24) != golden[inp.id]) { bad++; if (bad <= 20) println("DIFF ${inp.id}")
                        if (bad <= 3 && System.getProperty("show") != null) {
                            val seq = try { "OK " + parser.parseParsedModule(inp.source, "f.mz").toString() + operatorMetadata() } catch (e: Throwable) { exn(e) }
                            var i = 0
                            while (i < seq.length && i < d.length && seq[i] == d[i]) i++
                            println("  seq: " + seq.substring(maxOf(0, i - 80), minOf(seq.length, i + 200)))
                            println("  par: " + d.substring(maxOf(0, i - 80), minOf(d.length, i + 200)))
                        }
                    }
                }
                pool.shutdown()
                println("checked $n inputs in parallel mode, $bad differ")
                if (bad != 0) System.exit(1)
            }
            "record" -> {
                val out = File(args[1])
                val lines = digests(withMutations(load(args.drop(2))))
                out.writeText(lines.joinToString("\n", postfix = "\n"))
                println("recorded ${lines.size} digests $kinds")
            }
            "check" -> {
                val golden = File(args[1]).readLines().filter { it.isNotEmpty() }.associate {
                    it.substringBefore('\t') to it.substringAfter('\t')
                }
                val now = digests(withMutations(load(args.drop(2)))).associate {
                    it.substringBefore('\t') to it.substringAfter('\t')
                }
                var bad = 0
                for ((k, v) in golden) if (now[k] != v) { bad++; if (bad <= 20) println("DIFF $k") }
                for (k in now.keys) if (k !in golden) { bad++; if (bad <= 20) println("EXTRA $k") }
                if (com.mezze.language.parser.internal.FastStats.ON) println(com.mezze.language.parser.internal.FastStats.report().lines().joinToString("\n") { "FAST $it" })
                println("checked ${golden.size} digests, $bad differ $kinds")
                if (bad != 0) System.exit(1)
            }
            else -> error("unknown mode ${args[0]}")
        }
    }

    private fun load(roots: List<String>): List<Input> {
        val out = ArrayList<Input>()
        for (r in roots) {
            val f = File(r)
            if (f.isFile && f.name.endsWith(".ndjson")) {
                var i = 0
                for (line in f.readLines()) {
                    if (line.isBlank()) continue
                    out.add(Input("cap#${i++}", jsonString(line)))
                }
            } else {
                f.walkTopDown().filter { it.isFile && it.name.endsWith(".mz") && "/build/" !in it.path }.sortedBy { it.path }
                    .forEach { out.add(Input(it.path.removePrefix(f.path).ifEmpty { it.name } + "@" + f.name, it.readText())) }
            }
        }
        return out
    }

    /** The `source` field of one capture line `{"accepted":b,"source":"..."}`. */
    private fun jsonString(line: String): String {
        val start = line.indexOf("\"source\":\"") + 10
        val sb = StringBuilder()
        var i = start
        while (i < line.length - 2) {
            val c = line[i]
            if (c == '\\') {
                when (val n = line[i + 1]) {
                    'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                    'u' -> { sb.append(line.substring(i + 2, i + 6).toInt(16).toChar()); i += 4 }
                    else -> sb.append(n)
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private val junk = "()[]{}\"|>-=,.:_@~`#'\n"

    private fun withMutations(inputs: List<Input>): List<Input> {
        val out = ArrayList<Input>()
        for (inp in inputs) {
            out.add(inp)
            val s = inp.source
            if (s.isEmpty()) continue
            val rnd = Random(inp.id.hashCode().toLong())
            for (k in 1..4) {
                val cut = (s.length.toLong() * k / 5).toInt() + rnd.nextInt(7)
                out.add(Input("${inp.id}!cut$k", s.substring(0, minOf(cut, s.length))))
            }
            val words = Regex("\\S+").findAll(s).toList()
            if (words.isNotEmpty()) {
                val n = if (inp.id.startsWith("cap#")) 2 else 10
                for (k in 1..n) {
                    val w = words[rnd.nextInt(words.size)]
                    out.add(Input("${inp.id}!del$k", s.removeRange(w.range.first, w.range.last + 1)))
                }
                val m = if (inp.id.startsWith("cap#")) 2 else 6
                for (k in 1..m) {
                    val at = rnd.nextInt(s.length)
                    val c = junk[rnd.nextInt(junk.length)]
                    out.add(Input("${inp.id}!ins$k", s.substring(0, at) + c + s.substring(at)))
                }
            }
        }
        return out
    }

    private fun operatorMetadata(): String {
        val f = SyntaxMetadata::class.java.getDeclaredField("operatorMetadata")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val m = (f.get(SyntaxMetadata) as ThreadLocal<Map<Any, String>>).get()
        return m.entries.map { "${it.key}=${it.value}" }.sorted().joinToString(";")
    }

    private fun exn(e: Throwable): String =
        if (e is ParseException) {
            "ERR ${e.errorMessage}|${e.position}|${e.line}|${e.column}|${e.code}|${e.hints}|${e.length}|${e.file}|${e.message}"
        } else "THROW ${e.javaClass.name}|${e.message}"

    private val kinds = java.util.TreeMap<String, Int>()

    private fun digest(s: String): String {
        kinds.merge(s.substringBefore(' ').substringBefore('|'), 1, Int::plus)
        return digestOf(s)
    }

    private fun digestOf(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.substring(0, 24)

    private fun digests(inputs: List<Input>): List<String> {
        val parser = MezzeParser()
        val out = ArrayList<String>()
        for (inp in inputs) {
            val s = inp.source
            val module = try {
                "OK " + parser.parseParsedModule(s, "f.mz").toString() + operatorMetadata()
            } catch (e: Throwable) { exn(e) }
            out.add("${inp.id}\t${digest(module)}")
            val rec = try {
                val r = parser.parseWithRecovery(s, "f.mz")
                "REC ${r.module}|${r.errors.joinToString("\n") { exn(it) }}" + operatorMetadata()
            } catch (e: Throwable) { exn(e) }
            out.add("${inp.id}#rec\t${digest(rec)}")
            if (inp.id.startsWith("cap#")) {
                val ty = try { "OK " + parser.parseTypeAnnotation(s, "t") } catch (e: Throwable) { exn(e) }
                out.add("${inp.id}#ty\t${digest(ty)}")
                for (decls in listOf(false, true)) {
                    val c = try { "OK " + parser.parseCode(s, "c.mz", 3, 5, decls) + operatorMetadata() } catch (e: Throwable) { exn(e) }
                    out.add("${inp.id}#code$decls\t${digest(c)}")
                }
            }
        }
        return out
    }

    private fun benchPar(all: List<Input>) {
        val src = all.joinToString("\n") { it.source }
        val lines = src.count { it == '\n' } + 1L
        val parser = MezzeParser()
        val minTokens = System.getProperty("minTokens", "5000").toInt()
        val passes = System.getProperty("passes", "15").toInt()
        val which = System.getProperty("threads", "1,2,4,8").split(",").map { it.toInt() }
        for (th in which) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(th)
            val times = LongArray(passes)
            var first = 0L
            for (p in 0 until passes) {
                val t0 = System.nanoTime()
                val m = if (th == 1) parser.parseParsedModule(src, "big.mz") else parser.parseParsedModuleParallel(src, "big.mz", pool, th, minTokens)
                times[p] = System.nanoTime() - t0
                if (p == 0) first = times[p]
                if (m.decls.isEmpty()) println("empty")
            }
            pool.shutdown()
            println("threads=$th lines=$lines first ${first / 1_000_000} ms, warm median ${times.sorted()[passes / 2] / 1_000_000} ms, best ${times.min() / 1_000_000} ms")
        }
    }

    private fun bench(all: List<Input>, passes: Int) {
        val parser = MezzeParser()
        val ok = all.filter { try { parser.parseParsedModule(it.source, "f.mz"); true } catch (e: Throwable) { if (System.getProperty("why") != null) println("${it.id}: ${e.message?.take(300)}"); false } }
        // The probe parse above warms the parser, so cold timing is taken in a fresh JVM by `coldOnly`.
        val lines = ok.sumOf { it.source.count { c -> c == '\n' } + 1L }
        println("inputs ${all.size}, parsing ${ok.size}, $lines lines")
        val lexPass = LongArray(passes)
        val parsePass = LongArray(passes)
        for (p in 0 until passes) {
            var t = System.nanoTime()
            var n = 0
            for (i in ok) n += Lexer(i.source).tokenize().size
            lexPass[p] = System.nanoTime() - t
            t = System.nanoTime()
            for (i in ok) n += parser.parseParsedModule(i.source, "f.mz").decls.size
            parsePass[p] = System.nanoTime() - t
            if (n == -1) println()
        }
        fun rate(x: Long) = (lines * 1e9 / x).toLong()
        println("lex   first-after-probe ${rate(lexPass[0])} l/s  best ${rate(lexPass.min())} l/s  median ${rate(lexPass.sorted()[passes / 2])} l/s")
        println("parse first-after-probe ${rate(parsePass[0])} l/s  best ${rate(parsePass.min())} l/s  median ${rate(parsePass.sorted()[passes / 2])} l/s")
        println("parse passes ms: " + parsePass.joinToString(" ") { (it / 1_000_000).toString() })
    }

    /** HotSpot class loading, initialization and verification time in ms, when sun.management is exported. */
    private fun classLoadTimes(): LongArray? = try {
        val b = Class.forName("sun.management.ManagementFactoryHelper").getMethod("getHotspotClassLoadingMBean").invoke(null)
        val c = Class.forName("sun.management.HotspotClassLoadingMBean")
        longArrayOf(c.getMethod("getClassLoadingTime").invoke(b) as Long, c.getMethod("getClassInitializationTime").invoke(b) as Long,
            c.getMethod("getClassVerificationTime").invoke(b) as Long)
    } catch (_: Throwable) { null }

    /** Cold: one lex and one parse of each input in a fresh JVM, nothing warmed. */
    private fun cold(roots: List<String>) {
        val inputs = load(roots)
        val parser = MezzeParser()
        val lines = inputs.sumOf { it.source.count { c -> c == '\n' } + 1L }
        var n = 0
        if (System.getProperty("lexfirst") != null) {
            val tl = System.nanoTime()
            for (i in inputs) n += Lexer(i.source).tokenize().size
            println("cold lex: ${(System.nanoTime() - tl) / 1_000_000} ms ($n tokens)")
        }
        System.getProperty("warm")?.let { w -> for (i in load(listOf(w))) try { parser.parseParsedModule(i.source, "w.mz") } catch (_: Throwable) {} }
        val cl = java.lang.management.ManagementFactory.getClassLoadingMXBean()
        val k0 = cl.totalLoadedClassCount
        val clTimes = classLoadTimes()
        val mx = java.lang.management.ManagementFactory.getThreadMXBean()
        val c0 = mx.currentThreadCpuTime
        val t0 = System.nanoTime()
        var firstMs = 0L
        val curve = if (System.getProperty("curve") != null) LongArray(inputs.size) else null
        for ((k, i) in inputs.withIndex()) {
            n += parser.parseParsedModule(i.source, "f.mz").decls.size
            if (k == 0) firstMs = (System.nanoTime() - t0) / 1_000_000
            if (curve != null) curve[k] = System.nanoTime() - t0
        }
        if (curve != null) println("curve ms at files " + listOf(1, 2, 3, 5, 10, 20, 40, 60, 80, 101).filter { it <= curve.size }
            .joinToString(" ") { "$it:${curve[it - 1] / 100_000 / 10.0}" })
        val t1 = System.nanoTime()
        println("first file: $firstMs ms")
        val clAfter = classLoadTimes()
        println("classes loaded during parse: ${cl.totalLoadedClassCount - k0}" +
            (if (clTimes != null && clAfter != null) ", load ${(clAfter[0] - clTimes[0])} ms, init ${(clAfter[1] - clTimes[1])} ms, verify ${(clAfter[2] - clTimes[2])} ms" else ""))
        if (com.mezze.language.parser.internal.FastStats.ON) println(com.mezze.language.parser.internal.FastStats.report().lines().joinToString("\n") { "FAST $it" })
        println("cold parse: ${inputs.size} files, $lines lines, ${(t1 - t0) / 1_000_000} ms (thread cpu ${(mx.currentThreadCpuTime - c0) / 1_000_000} ms), ${(lines * 1e9 / (t1 - t0)).toLong()} l/s ($n decls)")
    }
}
