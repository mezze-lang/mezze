package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class CheckReplayWalkTest {
    private fun File.source(path: String) = File(this, path).apply { parentFile.mkdirs(); writeText("") }

    /**
     * A devenv project holds `.devenv/profile`, and a nix build leaves `result`: links into the
     * nix store. Following them made `mez check` walk the whole store and never answer.
     */
    @Test fun `the project's sources leave out hidden directories and links out of it`(@TempDir dir: File) {
        val root = File(dir, "project")
        val outside = File(dir, "store").apply { source("lib/outside.mz") }
        root.source("src/app.mz")
        root.source(".devenv/state/hidden.mz")
        Files.createSymbolicLink(File(root, "result").toPath(), outside.toPath())

        assertEquals(listOf("src/app.mz"), CheckReplay.sources(root).map { it.relativeTo(root).path })
        assertEquals(setOf(File(root, "src/app.mz").absolutePath), CheckReplay.scan(root).stats.keys)
        assertEquals(CheckReplay.listing(root), CheckReplay.scan(root).listing)
    }

    @Test fun `a directory linked into src is still part of the project`(@TempDir dir: File) {
        val root = File(dir, "project")
        val shared = File(dir, "shared").apply { source("util.mz") }
        root.source("src/app.mz")
        Files.createSymbolicLink(File(root, "src/shared").toPath(), shared.toPath())

        assertEquals(
            listOf("src/app.mz", "src/shared/util.mz"),
            CheckReplay.sources(root).map { it.relativeTo(root).path }.sorted(),
        )
    }
}
