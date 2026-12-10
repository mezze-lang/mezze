package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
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
 * against what the compile was given — kept as an id (its hash), not its text.
 */
class DevCompiledSourcesTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `a duplicate event of the compiled save is not a change`() {
        val a = dir.resolve("a.mz").also { it.writeText("pub let v = {} -> 1\n") }
        val compiled = SourceIds()
        compiled.snapshot(listOf(a))
        assertFalse(compiled.changedSince(a))
    }

    @Test
    fun `a save made while the compile ran is a change`() {
        val a = dir.resolve("a.mz").also { it.writeText("pub let v = {} -> 1\n") }
        val compiled = SourceIds()
        compiled.snapshot(listOf(a))
        a.writeText("pub let v = {} -> 2\n")
        assertTrue(compiled.changedSince(a))
    }

    @Test
    fun `a file first seen when its directory was watched is compared against that`() {
        val b = dir.resolve("b.mz").also { it.writeText("pub let w = {} -> 1\n") }
        val compiled = SourceIds()
        compiled.rememberAll(listOf(dir))
        assertFalse(compiled.changedSince(b))
        b.writeText("pub let w = {} -> 3\n")
        assertTrue(compiled.changedSince(b))
    }

    @Test
    fun `a file never recorded counts as changed`() {
        val compiled = SourceIds()
        val n = dir.resolve("new.mz").also { it.writeText("pub let n = {} -> 0\n") }
        assertTrue(compiled.changedSince(n))
    }

    @Test
    fun `a compile's snapshot holds the changed file's text as read and every other file by id`() {
        val a = dir.resolve("a.mz").also { it.writeText("pub let v = {} -> 1\n") }
        val b = dir.resolve("b.mz").also { it.writeText("pub let w = {} -> 1\n") }
        val compiled = SourceIds()
        compiled.rememberAll(listOf(dir))
        a.writeText("pub let v = {} -> 2\n")
        val snap = compiled.snapshot(listOf(a))
        // Written after the snapshot was taken: the compile still reads what it was given.
        a.writeText("pub let v = {} -> 3\n")
        assertEquals("pub let v = {} -> 2\n", snap.getValue(a.toAbsolutePath().normalize().toString()).text)
        assertFalse(snap.getValue(b.toAbsolutePath().normalize().toString()).isRead)
        // And a file other than its id says, read late, is refused rather than mixed in.
        b.writeText("pub let w = {} -> 9\n")
        val refused = runCatching { snap.getValue(b.toAbsolutePath().normalize().toString()).text }
        assertTrue(refused.isFailure)
    }
}
