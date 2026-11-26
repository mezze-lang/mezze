package com.mezze.language.parser.tools

import com.mezze.language.parser.ParseException
import com.mezze.language.parser.ParseSession
import com.mezze.language.parser.internal.FastSwitch
import com.mezze.language.parser.internal.Lexer
import com.mezze.language.parser.internal.Token
import com.mezze.language.parser.internal.TokenType
import java.io.File
import java.util.Random

/**
 * Every entry point that reaches a `let` body, run with the hand-written expression parser
 * on and off: the module, each error (message, code, position, line, column, length, hints),
 * the steps spent from the parse budget. [differences] lists the inputs whose two runs differ.
 */
object FastDiff {
    class Input(val id: String, val source: String)

    /** Inputs the strict parse accepts and the recovering one reads without errors: whether the two modules agree. */
    @JvmField var recoverySame = 0
    @JvmField var recoveryDiffers = 0

    /** What one entry point gives for [src], as text, with the budget it spent. */
    fun outcome(src: String, fast: Boolean, pool: java.util.concurrent.ExecutorService? = null): String {
        val was = FastSwitch.on
        FastSwitch.on = fast
        try {
            val sb = StringBuilder()
            val a = ParseSession()
            var strict: Any? = null
            sb.append(attempt { "OK " + a.parseParsedModule(src, "f.mz").also { strict = it } }).append("\nsteps ").append(a.stepsSpent)
            val b = ParseSession()
            sb.append("\n").append(attempt {
                val r = b.parseWithRecovery(src, "f.mz")
                if (strict != null && r.errors.isEmpty()) {
                    if (r.module == strict) recoverySame++ else { recoveryDiffers++; if (recoveryDiffers <= 3) System.err.println("RECOVERY MODULE DIFFERS: ${src.take(200)}") }
                }
                "REC ${r.module}\n" + r.errors.joinToString("\n") { exn(it) }
            }).append("\nsteps ").append(b.stepsSpent)
            val c = ParseSession()
            sb.append("\n").append(attempt { "CODE " + c.parseCode(src, "c.mz", 3, 5, true) }).append("\nsteps ").append(c.stepsSpent)
            val d = ParseSession()
            sb.append("\n").append(attempt { "EXPR " + d.parseCode(src, "c.mz", 1, 1, false) }).append("\nsteps ").append(d.stepsSpent)
            if (pool != null) {
                sb.append("\n").append(attempt { "PAR " + ParseSession().parseParsedModuleParallel(src, "f.mz", pool, 6, 0) })
            }
            return sb.toString()
        } finally {
            FastSwitch.on = was
        }
    }

    private inline fun attempt(f: () -> String): String = try { f() } catch (e: Throwable) { exn(e) }

    fun exn(e: Throwable): String =
        if (e is ParseException) {
            "ERR ${e.errorMessage}|${e.position}|${e.line}|${e.column}|${e.code}|${e.hints}|${e.length}|${e.file}|${e.message}"
        } else "THROW ${e.javaClass.name}|${e.message}"

    /** The inputs whose outcomes differ with the hand-written parser on and off, at most [keep] of them. */
    fun differences(inputs: Sequence<Input>, keep: Int = 50, pool: java.util.concurrent.ExecutorService? = null,
                    progress: ((Int) -> Unit)? = null): Pair<Int, List<Triple<Input, String, String>>> {
        val out = ArrayList<Triple<Input, String, String>>()
        var n = 0
        for (inp in inputs) {
            val slow = outcome(inp.source, false, pool)
            val fast = outcome(inp.source, true, pool)
            if (slow != fast && out.size < keep) out.add(Triple(inp, slow, fast))
            n++
            if (progress != null && n % 10000 == 0) progress(n)
        }
        return n to out
    }

    /** `.mz` files under [root], or the snippets of a `# === N` corpus, or the sources of a capture `.ndjson`. */
    fun load(root: File): List<Input> {
        val out = ArrayList<Input>()
        if (root.isFile && root.name.endsWith(".ndjson")) {
            val seen = HashSet<String>()
            root.forEachLine { line -> if (line.isNotBlank()) { val s = jsonString(line); if (seen.add(s)) out.add(Input("${root.name}#${out.size}", s)) } }
            return out
        }
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".mz") && "/build/" !in it.path && "/node_modules/" !in it.path }
            .sortedBy { it.path }.forEach { f ->
                val text = f.readText()
                val pieces = text.split(Regex("\n# === [0-9]+\n"))
                if (pieces.size > 1) pieces.drop(1).forEachIndexed { k, s -> out.add(Input("${f.path}#$k", s)) }
                else out.add(Input(f.path, text))
            }
        return out
    }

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

    private val stray = listOf(
        "(", ")", "[", "]", "{", "}", "->", "=", ",", "|", "|>", "@", "...", ".", "::", ":", "+", "-", "*", "//",
        "||", "&&", "==", "<", "let", "if", "then", "else", "match", "is", "do", "perform", "in", "\n", "\n  ",
        "x", "X", "1", "1.5", "\"s\"", "\"$(", "#", "##", "_", "'a", "`", "!", "~", "++", "--", "<-", "=>",
    )
    private val brackets = "()[]{}"

    /** [n] deterministic mutations of [inp]: token-wise cuts, deletions, duplications, swaps, stray insertions. */
    fun mutations(inp: Input, n: Int, seed: Long): List<Input> {
        val s = inp.source
        val all: List<Token> = try { Lexer(s).tokenize() } catch (e: Throwable) { return emptyList() }
        val toks = all.filter { it.type != TokenType.EOF && it.position >= 0 && it.position + it.text.length <= s.length &&
                s.regionMatches(it.position, it.text, 0, it.text.length) }
        if (toks.isEmpty()) return emptyList()
        val rnd = Random(seed xor inp.id.hashCode().toLong())
        val out = ArrayList<Input>(n)
        fun end(t: Token) = t.position + t.text.length
        fun tok() = toks[rnd.nextInt(toks.size)]
        val cuts = maxOf(1, n / 4)
        val step = maxOf(1, toks.size / cuts)
        var k = 0
        var c = step
        while (c < toks.size && out.size < cuts) {
            out.add(Input("${inp.id}!cut$c", s.substring(0, toks[c].position))); c += step
        }
        while (out.size < n) {
            k++
            val m = when (rnd.nextInt(7)) {
                0 -> { val t = tok(); "del" to s.removeRange(t.position, end(t)) }
                1 -> { val t = tok(); "dup" to s.substring(0, end(t)) + " " + t.text + s.substring(end(t)) }
                2 -> {
                    val bs = toks.filter { it.text.length == 1 && it.text[0] in brackets }
                    if (bs.isEmpty()) continue
                    val t = bs[rnd.nextInt(bs.size)]
                    val r = brackets.filter { it != t.text[0] }[rnd.nextInt(5)]
                    "swapbr" to s.substring(0, t.position) + r + s.substring(end(t))
                }
                3, 4 -> {
                    val t = tok()
                    val at = if (rnd.nextBoolean()) t.position else end(t)
                    "ins" to s.substring(0, at) + " " + stray[rnd.nextInt(stray.size)] + " " + s.substring(at)
                }
                5 -> { val t = tok(); "repl" to s.substring(0, t.position) + stray[rnd.nextInt(stray.size)] + s.substring(end(t)) }
                else -> {
                    val i = rnd.nextInt(toks.size)
                    if (i + 1 >= toks.size) continue
                    val a = toks[i]; val b = toks[i + 1]
                    "swap" to s.substring(0, a.position) + b.text + s.substring(end(a), b.position) + a.text + s.substring(end(b))
                }
            }
            out.add(Input("${inp.id}!${m.first}$k", m.second))
        }
        return out
    }
}

/**
 * Runs [FastDiff] by hand:
 *   diff MUTATIONS ROOT...   every input under the roots and MUTATIONS mutations of each
 *   deep                     nesting of every construct at depths up to 400, chains of 10k terms
 */
object FastDiffMain {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "diff" -> diff(args[1].toInt(), args.drop(2))
            "deep" -> deep(System.getProperty("stack", "1024").toLong() * 1024)
            "cover" -> cover(args.drop(1))
            else -> error("unknown mode ${args[0]}")
        }
    }

    private fun diff(m: Int, roots: List<String>) {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        var total = 0; var mutated = 0; var bad = 0
        val t0 = System.nanoTime()
        for (r in roots) {
            val inputs = FastDiff.load(File(r))
            var nr = 0; var badR = 0
            val seq = sequence {
                for (inp in inputs) {
                    yield(inp)
                    val ms = if (m > 0) FastDiff.mutations(inp, m, 29L) else emptyList()
                    mutated += ms.size
                    yieldAll(ms)
                }
            }
            val (n, diffs) = FastDiff.differences(seq, 30, if (System.getProperty("par") != null) pool else null)
            nr = n; badR = diffs.size
            for ((inp, slow, fast) in diffs) {
                bad++
                if (bad <= 40) {
                    var i = 0
                    while (i < slow.length && i < fast.length && slow[i] == fast[i]) i++
                    println("DIFF ${inp.id}\n  src: ${inp.source.take(300).replace("\n", "\\n")}\n" +
                        "  slow: ${slow.substring(maxOf(0, i - 200), minOf(slow.length, i + 300)).replace("\n", "\\n")}\n" +
                        "  fast: ${fast.substring(maxOf(0, i - 200), minOf(fast.length, i + 300)).replace("\n", "\\n")}")
                }
            }
            total += nr
            println("ROOT $r: ${inputs.size} inputs, $nr compared, $badR differ (first 30 kept)")
        }
        pool.shutdown()
        println("TOTAL compared $total (mutated $mutated), differing $bad, ${(System.nanoTime() - t0) / 1_000_000} ms; " +
            "strict-vs-recovery modules on clean inputs: ${FastDiff.recoverySame} same, ${FastDiff.recoveryDiffers} differ")
        if (com.mezze.language.parser.internal.FastStats.ON) println(com.mezze.language.parser.internal.FastStats.report())
    }

    /** With `-Dmezze.parser.fastStats=1`: what share of let bodies and tokens the hand-written parser reads, per root. */
    private fun cover(roots: List<String>) {
        FastSwitch.on = true
        for (r in roots) {
            val inputs = FastDiff.load(File(r))
            com.mezze.language.parser.internal.FastStats.reset()
            var tokens = 0L
            for (inp in inputs) {
                tokens += try { Lexer(inp.source).tokenize().size } catch (e: Throwable) { 0 }
                try { ParseSession().parseParsedModule(inp.source, "f.mz") } catch (e: Throwable) {}
            }
            val st = com.mezze.language.parser.internal.FastStats.report().lines().associate { it.substringBefore('\t') to it.substringAfter('\t').toLong() }
            val fe = st["fast.exprs"] ?: 0; val se = st["slow.exprs"] ?: 0
            val ft = st["fast.tokens"] ?: 0; val bt = st["body.tokens"] ?: 0
            println("COVER $r: ${inputs.size} files, $tokens tokens; let bodies ${fe + se}, fast ${fe} (${pct(fe, fe + se)}); " +
                "tokens in let bodies $bt (${pct(bt, tokens)} of all), fast $ft (${pct(ft, bt)} of let-body tokens, ${pct(ft, tokens)} of all)")
            st.entries.filter { it.key.startsWith("bail") }.sortedByDescending { it.value }.take(15).forEach { println("  ${it.key}\t${it.value}") }
        }
    }

    private fun pct(a: Long, b: Long) = if (b == 0L) "-" else "%.1f%%".format(100.0 * a / b)

    /** Programs nested [d] deep, by construct. */
    val shapes: Map<String, (Int) -> String> = mapOf(
        "call" to { d -> "let x = " + "f {a = ".repeat(d) + "1" + "}".repeat(d) },
        "callarg" to { d -> "let x = " + "f {".repeat(d) + "y" + "}".repeat(d) },
        "paren" to { d -> "let x = " + "(".repeat(d) + "1" + ")".repeat(d) },
        "seq" to { d -> "let x = " + "[".repeat(d) + "1" + "]".repeat(d) },
        "record" to { d -> "let x = " + "{a = ".repeat(d) + "1" + "}".repeat(d) },
        "lambda" to { d -> "let x = " + "{a} -> ".repeat(d) + "a" },
        "lambdabr" to { d -> "let x = " + "f {g = {a} -> ".repeat(d) + "a" + "}".repeat(d) },
        "if" to { d -> "let x = " + "if c then ".repeat(d) + "1" + " else 2".repeat(d) },
        "ifelse" to { d -> "let x = " + "if c then 1 else ".repeat(d) + "2" },
        "match" to { d -> "let x =\n" + (0 until d).joinToString("") { k -> "  ".repeat(k + 1) + "match y is\n" + "  ".repeat(k + 2) + "_ ->\n" } + "  ".repeat(d + 2) + "1" },
        "do" to { d -> "let x =\n" + (0 until d).joinToString("") { k -> "  ".repeat(k + 1) + "do\n" + "  ".repeat(k + 2) + "let a = 1\n" } + "  ".repeat(d + 1) + "a" },
        "neg" to { d -> "let x = " + "-(".repeat(d) + "1" + ")".repeat(d) },
        "perform" to { d -> "let x = " + "perform E in ".repeat(d) + "1" },
        "member" to { d -> "let x = " + "(".repeat(d) + "a" + ").b".repeat(d) },
        "interp" to { d -> "let x = " + "\"$(".repeat(d) + "1" + ")\"".repeat(d) },
        "pipe" to { d -> "let x = " + "(".repeat(d) + "a" + " |> f {x = @})".repeat(d) },
        "mixed" to { d -> "let x = " + (0 until d).joinToString("") { k -> listOf("(", "f {a = ", "[", "{b} -> ", "if c then ")[k % 5] } + "1" +
            (d - 1 downTo 0).joinToString("") { k -> listOf(")", "}", "]", "", " else 0")[k % 5] } },
        "unclosed" to { d -> "let x = " + "f {a = (".repeat(d) + "1" },
    )

    val chains: Map<String, (Int) -> String> = mapOf(
        "plus" to { n -> "let x = " + (1..n).joinToString(" + ") { "a" } },
        "mixedops" to { n -> "let x = " + (1..n).joinToString("") { k -> "a" + listOf(" + ", " * ", " - ", " == ", " && ", " || ", " / ", " < ")[k % 8] } + "a" },
        "pipe" to { n -> "let x = a" + " |> f {x = @}".repeat(n) },
        "pipenl" to { n -> "let x = a" + "\n  |> f {x = @}".repeat(n) },
        "member" to { n -> "let x = a" + ".b".repeat(n) },
        "membernl" to { n -> "let x = a" + "\n  .b".repeat(n) },
        "seq" to { n -> "let x = [" + (1..n).joinToString(", ") { "$it" } + "]" },
        "record" to { n -> "let x = {" + (1..n).joinToString(", ") { "a$it = $it" } + "}" },
        "call" to { n -> "let x = f" + " {a = 1}".repeat(n) },
        "do" to { n -> "let x =\n  do\n" + (1..n).joinToString("") { "    let a$it = $it\n" } + "    a" },
        "match" to { n -> "let x =\n  match y is\n" + (1..n).joinToString("") { "    $it -> $it\n" } + "    _ -> 0" },
        "plusbad" to { n -> "let x = " + (1..n).joinToString(" + ") { "a" } + " +" },
        "minusminus" to { n -> "let x = " + (1..n).joinToString(" - ") { "-1" } },
    )

    private fun deep(stack: Long) {
        var bad = 0; var n = 0
        val cases = ArrayList<Pair<String, String>>()
        val only = System.getProperty("only")?.split(",")?.toSet()
        for ((name, f) in shapes) if (only == null || name in only) for (d in ((1..40) + (41..400 step 3) + (240..270)).toSortedSet()) cases.add("$name@$d" to f(d))
        if (only == null) for ((name, f) in chains) for (k in listOf(10, 100, 1000, 10000)) cases.add("chain-$name@$k" to f(k))
        val summary = java.util.TreeMap<String, String>()
        for ((id, src) in cases) {
            var slow = ""; var fast = ""; var ts = 0L; var tf = 0L
            val t = Thread(null, {
                val a = System.nanoTime(); slow = FastDiff.outcome(src, false); ts = System.nanoTime() - a
                val b = System.nanoTime(); fast = FastDiff.outcome(src, System.getProperty("ab") != "slow"); tf = System.nanoTime() - b
            }, "deep", stack)
            t.start(); t.join(120_000)
            if (t.isAlive) { println("HANG $id"); bad++; continue }
            n++
            val shape = id.substringBefore('@')
            val first = slow.lineSequence().first().let { if (it.startsWith("OK ")) "OK" else it.substringBefore("|f.mz|").take(110) }
            val key = "$shape: $first"
            summary.merge(key, id.substringAfter('@')) { a, b -> if (a.contains("..")) a.substringBefore("..") + ".." + b else "$a..$b" }
            if (slow != fast) {
                bad++
                if (bad <= 30) {
                    var i = 0
                    while (i < slow.length && i < fast.length && slow[i] == fast[i]) i++
                    println("DIFF $id\n  slow: ${slow.substring(maxOf(0, i - 150), minOf(slow.length, i + 250)).replace("\n", "\\n")}\n  fast: ${fast.substring(maxOf(0, i - 150), minOf(fast.length, i + 250)).replace("\n", "\\n")}")
                }
            }
            if (ts > 2_000_000_000 || tf > 2_000_000_000) println("SLOW $id slow ${ts / 1_000_000} ms fast ${tf / 1_000_000} ms")
        }
        for ((k, v) in summary) println("OUTCOME $k  @ $v")
        println("DEEP compared $n, differing $bad, stack ${stack / 1024} KB")
    }
}
