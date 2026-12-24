package com.mezze.interpreter.nodes.builtin.io

import com.mezze.datastructures.seq.MezzeSeq
import com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `__native_bytes_split_all` (net's `delimited` / `lines`, 2026-12-24): every complete frame and the rest, in
 * one pass. Checked against a straightforward split on the edge shapes, including a delimiter whose first byte
 * repeats and a partial delimiter at the end.
 */
class BytesSplitAllTest {

    private fun b(s: String) = MezzeBytes(s.toByteArray())

    private fun split(s: String, p: String): Pair<List<String>, String> {
        val r = BytesNatives.splitAll(b(s), b(p))
        @Suppress("UNCHECKED_CAST")
        val frames = (r.getField("frames") as MezzeSeq<Any>).toArray().map { String((it as MezzeBytes).data) }
        return frames to String((r.getField("rest") as MezzeBytes).data)
    }

    private fun reference(s: String, p: String): Pair<List<String>, String> {
        if (p.isEmpty()) return emptyList<String>() to s
        val out = mutableListOf<String>()
        var rest = s
        while (true) {
            val i = rest.indexOf(p)
            if (i < 0) return out to rest
            out.add(rest.substring(0, i)); rest = rest.substring(i + p.length)
        }
    }

    @Test
    fun `matches a plain split on every edge shape`() {
        val cases = listOf(
            "a\nb\nc" to "\n", "a\nb\n" to "\n", "\n\n\n" to "\n", "" to "\n", "abc" to "\n",
            "a::bb::ccc" to "::", "a::b:" to "::", "x:::y" to "::", "aaab" to "aab", "aabaab" to "aab",
            "abc" to "", "\r\n\r\nx" to "\r\n",
        )
        for ((s, p) in cases) assertEquals(reference(s, p), split(s, p), "split(\"$s\", \"$p\")")
    }

    @Test
    fun `many frames in one buffer`() {
        val s = "line\n".repeat(50_000) + "tail"
        val (frames, rest) = split(s, "\n")
        assertEquals(50_000, frames.size)
        assertEquals("line", frames[12_345])
        assertEquals("tail", rest)
    }

    private fun framed(vararg parts: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (p in parts) { val b = p.toByteArray(); out.write(java.nio.ByteBuffer.allocate(4).putInt(b.size).array()); out.write(b) }
        return out.toByteArray()
    }

    @Test
    fun `length-prefixed frames, a partial last frame and a partial header stay as the rest`() {
        val whole = framed("alpha", "", "beta")
        val cut = whole + framed("gamma").copyOf(6)       // header + 2 of gamma's bytes
        val half = whole + byteArrayOf(0, 0)              // half a header
        for ((input, want, restLen) in listOf(Triple(whole, listOf("alpha", "", "beta"), 0),
                Triple(cut, listOf("alpha", "", "beta"), 6), Triple(half, listOf("alpha", "", "beta"), 2),
                Triple(ByteArray(0), emptyList<String>(), 0))) {
            val r = BytesNatives.splitPrefixed(MezzeBytes(input))
            @Suppress("UNCHECKED_CAST")
            val frames = (r.getField("frames") as MezzeSeq<Any>).toArray().map { String((it as MezzeBytes).data) }
            assertEquals(want, frames)
            assertEquals(restLen, (r.getField("rest") as MezzeBytes).length())
        }
    }
}
