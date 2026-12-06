package com.mezze.language.typechecker.module

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * An interface's lines digested as they are written are the digest of the same lines joined: what a module
 * kept before is still found by the hash it was kept under.
 */
class CanonDigestTest {
    private val n = Normalizer(emptyList())
    private val texts = ListSerializer(String.serializer())

    @Test
    fun `lines digested one at a time are the joined lines' digest`() {
        val values = listOf(
            listOf("plain", "ascii"),
            listOf("ünïcödé — ✓", "😀"),
            listOf("a lone surrogate \uD800 here"),
            List(4000) { "long-$it" },
        )
        val d = Canon.Digest()
        val lines = ArrayList<String>()
        d += "first"; lines += "first"
        for (v in values) {
            d.of(texts, v, n); lines += Canon.of(texts, v, n)
            d.of(texts, v, n, "header "); lines += "header " + Canon.of(texts, v, n)
        }
        d += "last ö"; lines += "last ö"
        val got = d.hex()
        assertEquals(Canon.sha256(lines), got)
        assertEquals(Canon.sha256(lines.joinToString("\n")), got)
    }

    @Test
    fun `no lines is the digest of nothing`() {
        assertEquals(Canon.sha256(emptyList<String>()), Canon.Digest().hex())
    }
}
