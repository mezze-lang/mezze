package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * After a `mez dev` compile, the file events that queued up while it ran are
 * either duplicates of the save it compiled — dropped — or saves made while it
 * ran, which must be compiled next. They used to be dropped alike: five saves
 * 150 ms apart on a 101-module program compiled the FIRST, and the app ran it
 * until the user saved again. What tells them apart is the file's content
 * against what the compile was given.
 */
class DevCompiledSourcesTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `a duplicate event of the compiled save is not a change`() {
        dir.resolve("a.mz").writeText("pub let v = {} -> 1\n")
        val compiled = WireRunner.CompiledSources()
        compiled.remember(listOf(dir), listOf("a.mz"))
        assertFalse(compiled.changedSince(listOf(dir), "a.mz"))
    }

    @Test
    fun `a save made while the compile ran is a change`() {
        dir.resolve("a.mz").writeText("pub let v = {} -> 1\n")
        val compiled = WireRunner.CompiledSources()
        compiled.remember(listOf(dir), listOf("a.mz"))
        dir.resolve("a.mz").writeText("pub let v = {} -> 2\n")
        assertTrue(compiled.changedSince(listOf(dir), "a.mz"))
    }

    @Test
    fun `a file first seen when its directory was watched is compared against that`() {
        dir.resolve("b.mz").writeText("pub let w = {} -> 1\n")
        val compiled = WireRunner.CompiledSources()
        compiled.rememberAll(listOf(dir))
        assertFalse(compiled.changedSince(listOf(dir), "b.mz"))
        dir.resolve("b.mz").writeText("pub let w = {} -> 3\n")
        assertTrue(compiled.changedSince(listOf(dir), "b.mz"))
    }

    @Test
    fun `a file never recorded counts as changed`() {
        val compiled = WireRunner.CompiledSources()
        dir.resolve("new.mz").writeText("pub let n = {} -> 0\n")
        assertTrue(compiled.changedSince(listOf(dir), "new.mz"))
    }
}
