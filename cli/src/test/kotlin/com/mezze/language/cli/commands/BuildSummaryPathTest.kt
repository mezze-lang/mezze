package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The build summary names each artifact the way the user would type it. */
class BuildSummaryPathTest {
    @Test fun `an artifact inside the project is relative to its root`(@TempDir root: File) {
        assertEquals("./build/app", BuildCommand().summaryPath(root, File(root, "build/app")))
    }

    @Test fun `an out dir outside the project prints absolute, not a dot-dot path`(@TempDir root: File, @TempDir out: File) {
        val file = File(out, "app")
        assertEquals(file.toPath().toAbsolutePath().normalize().toString(), BuildCommand().summaryPath(File(root, "proj"), file))
    }
}
