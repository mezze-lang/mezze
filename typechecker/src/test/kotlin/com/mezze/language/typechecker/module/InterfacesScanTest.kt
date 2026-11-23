package com.mezze.language.typechecker.module

import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * The scans the cutoff makes of a module's source and of its interface's bytes
 * give what the regular expressions they replaced gave.
 */
class InterfacesScanTest {
    private val random = Random(7)

    private fun hex(n: Int) = (1..n).map { "0123456789abcdef"[random.nextInt(16)] }.joinToString("")

    @Test
    fun `the words of a source are its identifiers`() {
        val texts = listOf(
            "", "x", "_", "9", "a9_b c", "use std::seq::{ map }\nlet f_1 = { x } -> x + 2_000 # é ü x2y\n",
            (1..2000).map { "ab_9 Z+é\n\t(){}:;'\"0123".random(random) }.joinToString(""),
        )
        val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
        for (t in texts) assertEquals(identifier.findAll(t).mapTo(HashSet()) { it.value }, Interfaces.words(t), t.take(40))
    }

    /** The scan as it was: every window of every run of 32+ hex digits, over the bytes read as Latin-1. */
    private fun reference(bytes: ByteArray, map: Map<String, String>): ByteArray {
        val text = String(bytes, Charsets.ISO_8859_1)
        val lengths = map.keys.map { it.length }.toSet().sortedDescending()
        val sb = StringBuilder(text)
        for (m in Regex("[0-9a-f]{32,}").findAll(text)) {
            var i = m.range.first
            val end = m.range.last + 1
            while (i < end) {
                val hit = lengths.firstOrNull { l -> i + l <= end && text.substring(i, i + l) in map }
                if (hit != null) { sb.replace(i, i + hit, map.getValue(text.substring(i, i + hit))); i += hit } else i++
            }
        }
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    @Test
    fun `identities are replaced wherever the scan they replaced found them`() {
        val length = com.mezze.language.ast.hashing.MezzeHashBuilder().buildHash().hex.length
        val known = (1..6).map { hex(length) }
        val map = known.associateWith { hex(length) } + (hex(40) to hex(40))
        repeat(200) {
            val parts = ArrayList<ByteArray>()
            repeat(random.nextInt(1, 30)) {
                parts += when (random.nextInt(6)) {
                    0 -> known.random(random).toByteArray()
                    1 -> map.keys.random(random).toByteArray()
                    2 -> hex(random.nextInt(1, 200)).toByteArray()
                    3 -> byteArrayOf(random.nextInt(256).toByte())
                    4 -> "0a".toByteArray()
                    else -> random.nextBytes(random.nextInt(0, 8))
                }
            }
            val bytes = parts.fold(ByteArray(0)) { a, b -> a + b }
            assertArrayEquals(reference(bytes, map), Interfaces.replace(bytes, map))
        }
    }

    @Test
    fun `repoints name each known identity the bytes hold, once`() {
        val length = com.mezze.language.ast.hashing.MezzeHashBuilder().buildHash().hex.length
        val a = hex(length); val b = hex(length); val c = hex(length)
        val n = Normalizer(listOf(Normalizer.part("lib", linkedMapOf("let:f" to Hash(a), "let:g" to Hash(b), "type:T" to Hash(c)))))
        val bytes = ("x" + a + "1" + c + b + a + "z").toByteArray()
        assertEquals(listOf(CheckTrace.Repoint(a, "lib", "let:f"), CheckTrace.Repoint(b, "lib", "let:g")), Interfaces.repoints(bytes, n))
    }
}
