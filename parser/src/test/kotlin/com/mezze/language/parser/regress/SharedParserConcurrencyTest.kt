package com.mezze.language.parser.regress

import com.mezze.language.parser.MezzeParser
import com.mezze.language.parser.ParseException
import org.junit.jupiter.api.Test
import java.util.Random
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** One parser used by many threads on different sources gives each source its single-threaded result. */
class SharedParserConcurrencyTest {
    companion object {
        private fun render(parser: MezzeParser, src: String): String {
            val sb = StringBuilder()
            try { sb.append(parser.parseParsedModule(src, "t.mz")) } catch (e: ParseException) {
                sb.append("ERR ${e.errorMessage} @${e.position} ${e.line}:${e.column} ${e.code} ${e.hints}")
            }
            val r = parser.parseWithRecovery(src, "t.mz")
            sb.append('|').append(r.module).append('|')
            r.errors.forEach { sb.append("${it.errorMessage}@${it.position};") }
            return sb.toString()
        }

        /** Sources of different shapes and sizes, valid and broken. */
        fun sources(): List<String> {
            val out = ArrayList<String>()
            for (c in Cases.all) if (c.kind != "tok") out.add(c.src)
            for (n in listOf(1, 5, 20, 60)) {
                out.add((0 until n).joinToString("\n") { i ->
                    "let f$i = { x: Int, y } -> match y is\n  Some { v } if v > $i -> x + v * $i\n  _ -> [x, $i]\n"
                })
            }
            val rnd = Random(7)
            val base = out.last()
            for (k in 1..30) {
                val at = rnd.nextInt(base.length)
                out.add(base.removeRange(at, minOf(base.length, at + 1 + rnd.nextInt(3))))
            }
            return out
        }

        @JvmStatic
        fun run(shared: MezzeParser, threads: Int, rounds: Int): List<String> {
            val srcs = sources()
            val expected = srcs.map { render(MezzeParser(), it) }
            val pool = Executors.newFixedThreadPool(threads)
            val barrier = CyclicBarrier(threads)
            val bad = java.util.concurrent.ConcurrentLinkedQueue<String>()
            try {
                val fs = (0 until threads).map { t ->
                    pool.submit {
                        val rnd = Random(t.toLong())
                        barrier.await()
                        repeat(rounds) {
                            val i = rnd.nextInt(srcs.size)
                            val got = try { render(shared, srcs[i]) } catch (e: Throwable) { "THROW $e" }
                            if (got != expected[i]) bad.add("source #$i: ${srcs[i].take(50).replace("\n", "\\n")}")
                        }
                    }
                }
                fs.forEach { it.get(120, TimeUnit.SECONDS) }
            } finally { pool.shutdownNow() }
            return bad.toList()
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val bad = run(MezzeParser(), 8, 400)
            println("mismatches: ${bad.size} ${bad.take(5)}")
        }
    }

    @Test
    fun `different sources through one shared parser match their single-threaded results`() {
        val bad = run(MezzeParser(), 8, 400)
        assertEquals(emptyList<String>(), bad)
    }
}
