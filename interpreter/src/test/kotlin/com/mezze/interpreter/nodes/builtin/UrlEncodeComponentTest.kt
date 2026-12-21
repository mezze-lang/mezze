package com.mezze.interpreter.nodes.builtin

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * The single-pass RFC 3986 encoder must answer exactly what the URLEncoder composition it
 * replaced answered (form-encode, then `+` -> `%20`, `%7E` -> `~`, `*` -> `%2A`).
 */
class UrlEncodeComponentTest {

    private fun reference(s: String): String =
        java.net.URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20").replace("%7E", "~").replace("*", "%2A")

    @Test
    fun `fixed cases`() {
        for (s in listOf("", "abc", "a b", "a+b", "~*'()!", "ü/ß?&=#%", "https://example.com/a%20b/7?q=1&r=two#frag", "日本", "😀"))
            assertEquals(reference(s), NativeDispatch.urlEncodeComponent(s), s)
    }

    @Test
    fun `random strings over ascii, latin-1 and astral code points agree`() {
        val rnd = Random(42)
        val pool = (0x20..0x7E).map { it } + listOf(0xA0, 0xE9, 0xFC, 0x3B1, 0x65E5, 0x1F600)
        repeat(5000) {
            val sb = StringBuilder()
            repeat(rnd.nextInt(0, 24)) { sb.appendCodePoint(pool[rnd.nextInt(pool.size)]) }
            val s = sb.toString()
            assertEquals(reference(s), NativeDispatch.urlEncodeComponent(s), s)
        }
    }
}
