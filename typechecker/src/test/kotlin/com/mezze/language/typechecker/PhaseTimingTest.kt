package com.mezze.language.typechecker

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class PhaseTimingTest {
    /** Several phases call `begin`/`end` directly rather than through `phase`, so those check the flag too. */
    @Test
    fun `a direct begin and end print nothing when timing is off`() {
        assumeFalse(PhaseTiming.on, "MEZZE_TIMING is set")
        val captured = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(captured, true))
        try {
            PhaseTiming.end(null, "direct-call-probe", PhaseTiming.begin())
        } finally {
            System.setErr(original)
        }
        assertFalse("direct-call-probe" in captured.toString(), captured.toString())
    }
}
