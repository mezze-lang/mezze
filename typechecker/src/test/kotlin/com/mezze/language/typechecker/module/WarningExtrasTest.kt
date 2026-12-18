package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.FixHint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A warning kept in the store gives back the fixes it was checked with — a fix as code with all of its edits. */
class WarningExtrasTest {

    @Test
    fun `a suggestion is kept with each of its edits`() {
        val fix = FixHint.Suggestion(Loc("a.mz", 3, 5, 3, 8), "name", "pass it as `name`")
            .and(FixHint.Edit(Loc("a.mz", 1, 1, 1, 1), "use std::int\n", FixHint.Placement.BEFORE))
        val rename = FixHint.Rename(Loc("a.mz", 2, 1, 2, 2), listOf("_"))
        val (hints, fixes) = WarningExtras.decode(WarningExtras.encode(listOf("h"), listOf(fix, rename)))
        assertEquals(listOf("h"), hints)
        assertEquals(listOf(fix, rename), fixes)
    }
}
