package com.mezze.language.cli.commands

import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.typechecker.KnownSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * A replay takes a file as unchanged without reading it only where its size,
 * times and identity are what was recorded, and were settled before the record
 * was begun; any other file is read and hashed. Times are set explicitly: no
 * test here waits on a clock, so none depends on how coarse a filesystem's are.
 */
class CheckReplayStatTest {

    @TempDir
    lateinit var dir: Path

    private val root: File get() = dir.toFile()
    private val store = InMemoryMezzeStore()
    private val manifest = "[package]\nname = \"t\"\n"
    private val hour = TimeUnit.HOURS.toNanos(1)

    @AfterEach
    fun clear() = KnownSource.contradicted.clear()

    private fun write(path: String, text: String): Path =
        dir.resolve(path).also { it.parent.createDirectories() }.also { it.writeText(text) }

    private fun setModified(path: Path, nanos: Long) = Files.setLastModifiedTime(path, FileTime.from(nanos, TimeUnit.NANOSECONDS))

    private fun modified(path: Path) = Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS)

    /** Two sources written an hour ago, and a passing check of them recorded as begun at [since]. */
    private fun project(since: Long = CheckReplay.now()): List<Path> {
        write("Mezze.toml", manifest)
        val files = listOf(write("src/a.mz", "pub let a = 1\n"), write("src/b.mz", "pub let b = 2\n"))
        for (f in files) setModified(f, CheckReplay.now() - hour)
        record(files, since)
        return files
    }

    private fun record(files: List<Path>, since: Long, sources: Map<String, KnownSource>? = null, stats: Map<String, CheckReplay.Stat>? = null) =
        CheckReplay.record(store, root, "t", false, manifest, files.map { it.toFile() }, "printed\n", since, null, sources, stats)

    private fun last(full: Boolean = false) = CheckReplay.last(store, root, "t", false, manifest, full)

    private fun known(last: CheckReplay.Last, file: Path) = last.sources.getValue(CheckReplay.sourceKey(file.toFile()))

    @Test
    fun `a file whose stat is the one recorded, settled before the record, is not read`() {
        // The record is taken as begun a while after the files' change times: they are settled.
        val (a, b) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val last = last()!!
        assertTrue(last.changed.isEmpty())
        assertFalse(known(last, a).isRead, "a settled file with its recorded stat is not read")
        assertFalse(known(last, b).isRead)
        assertEquals("pub let a = 1\n", known(last, a).text, "and is read, by the hash it is known by, when asked for")
    }

    @Test
    fun `a file written within two seconds of the record being begun is read, until a later record finds it settled`() {
        // Begun one second after the files were last changed (their ctime is now): not settled.
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(1))
        val last = last()!!
        assertTrue(known(last, a).isRead, "a file changed within the timestamps' granularity of the record is read")
        assertTrue(last.changed.isEmpty())
        // Recorded again by a check begun well after: now it vouches.
        record(listOf(a), CheckReplay.now() + TimeUnit.SECONDS.toNanos(3), last.sources, last.stats)
        assertFalse(known(last()!!, a).isRead)
    }

    @Test
    fun `a modification time in the future is never settled`() {
        write("Mezze.toml", manifest)
        val a = write("src/a.mz", "pub let a = 1\n")
        setModified(a, CheckReplay.now() + hour)
        record(listOf(a), CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        assertTrue(known(last()!!, a).isRead)
    }

    @Test
    fun `any other size or modification time is read and hashed, older or newer, and the same text is unchanged`() {
        val (a, b) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        // Backwards: restored from a backup, or checked out.
        setModified(a, modified(a) - hour)
        // Same size, other text, same time as before.
        val was = modified(b)
        b.writeText("pub let b = 3\n")
        setModified(b, was - 1)
        val last = last()!!
        assertTrue(known(last, a).isRead, "an older mtime is not taken as unchanged")
        assertFalse("src/a.mz" in last.changed, "the same text is unchanged")
        assertTrue(known(last, b).isRead)
        assertTrue("src/b.mz" in last.changed)
    }

    @Test
    fun `a size that differs is read, though the time is the one recorded`() {
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val was = modified(a)
        a.writeText("pub let a = 10\n")
        setModified(a, was)
        assertTrue("src/a.mz" in last()!!.changed)
    }

    @Test
    fun `another file moved over one, same size and time, is read`() {
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val other = write("other.txt", "pub let a = 7\n")
        setModified(other, modified(a))
        Files.move(other, a, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertTrue("src/a.mz" in last()!!.changed, "another file (inode) at the path is not the recorded one")
    }

    @Test
    fun `text rewritten with its size and time put back is read where the change time moved`() {
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val ctime = { Files.getAttribute(a, "unix:ctime") as FileTime }
        val before = try { ctime() } catch (_: UnsupportedOperationException) { null }
        assumeTrue(before != null, "no unix view: a forged size and time are the accepted risk; MEZZE_CHECK_HASH=full reads every file")
        val was = modified(a)
        a.writeText("pub let a = 9\n")
        setModified(a, was)
        assumeTrue(ctime() != before, "the filesystem's change time did not move")
        assertTrue("src/a.mz" in last()!!.changed)
    }

    @Test
    fun `full reads every file`() {
        val (a, b) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val last = last(full = true)!!
        assertTrue(known(last, a).isRead && known(last, b).isRead)
    }

    @Test
    fun `a file known by hash but recorded without a stat is read next time`() {
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val last = last()!!
        record(listOf(a), CheckReplay.now() + TimeUnit.SECONDS.toNanos(3), last.sources, stats = emptyMap())
        assertTrue(known(last()!!, a).isRead)
    }

    @Test
    fun `one scan of the project lists what the record's walk lists, and is what the replay compares`() {
        val (a, _) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        write("src/deep/c.mz", "pub let c = 3\n")
        write("build/skipped.mz", "x\n")
        write(".mez/skipped.mz", "x\n")
        write("src/notes.txt", "x\n")
        val scan = CheckReplay.scan(root)
        assertEquals(CheckReplay.listing(root), scan.listing)
        assertEquals(setOf("Mezze.toml", "src/a.mz", "src/b.mz", "src/deep/c.mz"),
            scan.stats.keys.map { dir.relativize(Path.of(it)).toString() }.toSet())
        assertNull(CheckReplay.last(store, root, "t", false, manifest, scan = scan), "a file added since the record: the listing differs")
        Files.delete(dir.resolve("src/deep/c.mz"))
        val again = CheckReplay.scan(root)
        assertFalse(known(CheckReplay.last(store, root, "t", false, manifest, scan = again)!!, a).isRead)
        assertTrue(again.touchedSince(0) && !again.touchedSince(System.currentTimeMillis() + 60_000))
    }

    @Test
    fun `a record of the earlier format is not replayed`() {
        project()
        val key = store.getMetadataByPrefix("check-replay:").keys.single()
        store.setMetadata(key, store.getMetadata(key)!!.lines().drop(1).let { listOf(it[0], it[1]) + it.drop(3) }.joinToString("\n"))
        assertNull(last())
    }

    @Test
    fun `text read late that is not what its hash says is refused, and the record is dropped`() {
        val (a, b) = project(since = CheckReplay.now() + TimeUnit.SECONDS.toNanos(3))
        val last = last()!!
        val known = known(last, a)
        assertFalse(known.isRead)
        // Written while the check runs, after it was found unchanged.
        a.writeText("pub let a = 5\n")
        assertThrows(java.io.IOException::class.java) { known.text }
        assertTrue(KnownSource.contradicted.isNotEmpty())
        record(listOf(a, b), CheckReplay.now(), last.sources, last.stats)
        assertNull(last(), "no record vouches for anything after a contradiction")
    }
}
