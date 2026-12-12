package com.mezze.language.cli

import com.mezze.language.cli.commands.SampleCommand
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** `mez sample f --count=40` that silently returns 9 rows reads as "this is everything f does". */
class SampleFewerRowsNoteTest {
    @Test fun `fewer rows than asked is said, with how to get more`() {
        val note = SampleCommand().fewerRowsNote(asked = 40, shown = 9, pinned = 0, size = 5)
        assertNotNull(note)
        assertTrue("asked for 40 rows, 9 distinct at size 5" in note!!, note)
        assertTrue("--size" in note, note)
    }

    @Test fun `at stress size it says only how many were distinct`() {
        val note = SampleCommand().fewerRowsNote(asked = 40, shown = 31, pinned = 0, size = 50)
        assertNotNull(note)
        assertTrue("--size" !in note!!, note)
    }

    @Test fun `all the rows asked for is nothing to say`() {
        assertNull(SampleCommand().fewerRowsNote(asked = 6, shown = 6, pinned = 0, size = 5))
    }

    @Test fun `branch rows that explain the count are not said twice`() {
        assertNull(SampleCommand().fewerRowsNote(asked = 6, shown = 3, pinned = 8, size = 5))
    }
}
