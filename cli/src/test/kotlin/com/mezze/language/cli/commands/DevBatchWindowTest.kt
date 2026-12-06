package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** When `mez dev` compiles the saves it has seen: after a quiet window, or a longest wait. */
class DevBatchWindowTest {
    private val ms = 1_000_000L

    @Test
    fun `saves inside the quiet window are one batch, due once they stop`() {
        val w = BatchWindow(30 * ms, 400 * ms)
        assertEquals(Long.MAX_VALUE, w.dueIn(0))
        // Ten saves 20 ms apart: none of them is due while the next keeps coming.
        for (i in 0 until 10) {
            w.saw(i * 20 * ms)
            assertTrue(w.dueIn(i * 20 * ms) > 0)
        }
        assertTrue(w.dueIn(180 * ms + 29 * ms) > 0)
        assertTrue(w.dueIn(180 * ms + 30 * ms) <= 0)
        w.taken()
        assertFalse(w.waiting)
    }

    @Test
    fun `a stream of saves that never pauses is compiled at the longest wait`() {
        val w = BatchWindow(30 * ms, 400 * ms)
        var t = 0L
        while (t < 400 * ms) { w.saw(t); t += 10 * ms }
        assertTrue(w.dueIn(t) <= 0, "due at the longest wait though saves keep coming")
    }

    @Test
    fun `the window is set from the environment`() {
        val w = BatchWindow.fromEnv { if (it == "MEZZE_DEV_BATCH_MS") "50" else null }
        assertEquals(50 * ms, w.quietNanos)
        assertEquals(400 * ms, w.maxWaitNanos)
    }
}
