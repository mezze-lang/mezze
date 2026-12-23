package com.mezze.interpreter.nodes.builtin.io

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `bytes::from_base64` answers None for two input shapes without calling the decoder (2026-12-23; the
 * exception the decoder throws cost ~1.3 us a call). The precheck must only ever reject what the decoder
 * rejects: every string below, random over an alphabet with the edge characters weighted up, is decoded both
 * ways and must agree.
 */
class BytesBase64PrecheckTest {

    private fun reference(s: String): ByteArray? =
        try { java.util.Base64.getDecoder().decode(s) } catch (e: IllegalArgumentException) { null }

    @Test
    fun `the precheck rejects only what the decoder rejects`() {
        val alphabet = "ABCXYZabcxyz0189+/=====  -_\n."
        val rnd = Random(20261223)
        var rejected = 0
        repeat(200_000) {
            val len = rnd.nextInt(0, 14)
            val s = String(CharArray(len) { alphabet[rnd.nextInt(alphabet.length)] })
            val ref = reference(s)
            if (BytesNatives.certainlyInvalidBase64(s)) {
                assertEquals(null, ref, "precheck rejected `$s`, which the decoder accepts")
                rejected++
            }
        }
        assertTrue(rejected > 50_000, "the precheck should fire on most invalid inputs, fired $rejected times")
    }

    @Test
    fun `decimal strings, as the bench feeds it`() {
        for (x in 0 until 100_000) {
            val s = x.toString()
            val ref = reference(s)
            val pre = BytesNatives.certainlyInvalidBase64(s)
            if (pre) assertEquals(null, ref, s)
        }
    }
}
