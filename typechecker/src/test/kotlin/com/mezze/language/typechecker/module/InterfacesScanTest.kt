package com.mezze.language.typechecker.module

import com.mezze.language.typedast.Hash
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

    @kotlinx.serialization.Serializable
    data class Held(val own: Hash, val texts: List<String>, val refs: List<Hash>)

    private val ser = kotlinx.serialization.builtins.ListSerializer(Held.serializer())

    private fun encode(v: List<Held>) = com.mezze.language.ast.TypeSharing.write { com.mezze.language.ast.CompactBinary.encode(ser, v, rawHashes = true) }

    // What the byte scan guarded, held by its replacement (the identities' table): every identity an
    // interface holds — as a Hash or as text — is re-pointed wherever it is, and nothing else changes.
    @Test
    fun `identities are replaced wherever the value holds them`() {
        val length = com.mezze.language.ast.hashing.MezzeHashBuilder().buildHash().hex.length
        val known = (1..6).map { hex(length) }
        val map = known.associateWith { hex(length) }
        repeat(200) {
            val v = List(random.nextInt(1, 8)) {
                Held(Hash(known.random(random)),
                    List(random.nextInt(0, 6)) { if (random.nextBoolean()) known.random(random) else hex(random.nextInt(1, 200)) },
                    List(random.nextInt(0, 6)) { Hash(if (random.nextBoolean()) known.random(random) else hex(length)) })
            }
            fun m(s: String) = map[s] ?: s
            val expected = v.map { h -> Held(Hash(m(h.own.hex)), h.texts.map(::m), h.refs.map { Hash(m(it.hex)) }) }
            val back = com.mezze.language.ast.TypeSharing.read { com.mezze.language.ast.CompactBinary.decode(ser, Interfaces.replace(encode(v), map)) }
            assertEquals(expected, back)
        }
    }

    @Test
    fun `repoints name each known identity the value holds, once`() {
        val length = com.mezze.language.ast.hashing.MezzeHashBuilder().buildHash().hex.length
        val a = hex(length); val b = hex(length); val c = hex(length)
        val n = Normalizer(listOf(Normalizer.part("lib", linkedMapOf("let:f" to Hash(a), "let:g" to Hash(b), "type:T" to Hash(c)))))
        val bytes = encode(listOf(Held(Hash(a), listOf("x", c, b), listOf(Hash(a), Hash(hex(length))))))
        assertEquals(listOf(CheckTrace.Repoint(a, "lib", "let:f"), CheckTrace.Repoint(b, "lib", "let:g")), Interfaces.repoints(bytes, n))
    }
}
