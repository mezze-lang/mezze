package com.mezze.language.codebase

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A project store worked on in memory over its file: it reads what the run asks
 * for, reaches the file on close with the rows the run changed and nothing else,
 * writes nothing when nothing changed, never overwrites another process's rows,
 * and a run killed while writing back leaves the file as it was.
 */
class InMemoryProjectStoreTest {

    @TempDir
    lateinit var root: File

    private val iface = ByteArray(64) { it.toByte() }
    private val body = ByteArray(512) { (it * 3).toByte() }

    @Test
    fun `what is kept in memory is in the file after close`() {
        SQLiteMezzeStore.openProjectInMemory(root).use { it.putCheckedModule("app::a", "k1", iface, body) }
        SQLiteMezzeStore.openProject(root).use { assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1")) }
    }

    @Test
    fun `a later run writes back only its rows, and they land`() {
        SQLiteMezzeStore.openProjectInMemory(root).use { it.putCheckedModule("app::a", "k1", iface, body) }
        SQLiteMezzeStore.openProjectInMemory(root).use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"), "read in from the file")
            it.putCheckedModule("app::b", "k2", body, iface)
            it.setMetadata("check-replay:x", "recorded")
            it.putExpansion(com.mezze.language.typedast.Hash("ab".repeat(64)), "in", byteArrayOf(1, 2))
        }
        SQLiteMezzeStore.openProject(root).use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"), "the earlier row survives")
            assertArrayEquals(body, it.getCheckedInterface("app::b", "k2"))
            assertEquals("recorded", it.getMetadata("check-replay:x"))
            assertArrayEquals(byteArrayOf(1, 2), it.getExpansion(com.mezze.language.typedast.Hash("ab".repeat(64)), "in"))
        }
    }

    @Test
    fun `stamped modules are written back one row at a time, and land`() {
        SQLiteMezzeStore.openProjectInMemory(root).use { it.putStampedModule("app::a", "k1", iface, body, iface) }
        SQLiteMezzeStore.openProjectInMemory(root).use {
            assertArrayEquals(iface, it.getStampRecord("app::a"), "read in from the file")
            it.putStampedModule("app::b", "k2", body, iface, body)
        }
        SQLiteMezzeStore.openProject(root).use {
            assertArrayEquals(iface, it.getStampRecord("app::a"), "the earlier row survives")
            assertArrayEquals(body, it.getStampRecord("app::b"))
            assertArrayEquals(iface, it.getStampedTree("app::b", "k2"))
            assertArrayEquals(body, it.getStampedImpls("app::b", "k2"))
        }
    }

    @Test
    fun `a change to any other table reaches the file`() {
        SQLiteMezzeStore.openProjectInMemory(root).use { it.putCheckedModule("app::a", "k1", iface, body) }
        SQLiteMezzeStore.openProjectInMemory(root).use {
            it.putModule("app::m", "src/m.mz", "h")
            it.putCheckedModule("app::b", "k2", body, iface)
        }
        SQLiteMezzeStore.openProject(root).use {
            assertNotNull(it.getModule("app::m"), "an untracked table's write is not lost")
            assertArrayEquals(body, it.getCheckedInterface("app::b", "k2"))
        }
    }

    private fun inMem() = SQLiteMezzeStore.openProjectInMemory(root)

    @Test
    fun `nothing is read in at open, and a module's row is read from the file alone`() {
        SQLiteMezzeStore.openProject(root).use { s ->
            for (i in 0 until 20) s.putCheckedModule("app::m$i", "k", iface, body)
            s.putModule("app::m0", "src/m0.mz", "h")
        }
        inMem().use { s ->
            assertEquals(0, s.rowsInMemory("checked_modules"), "nothing copied in at open")
            assertArrayEquals(iface, s.getCheckedInterface("app::m3", "k"))
            assertArrayEquals(body, s.getCheckedBody("app::m3", "k"))
            assertEquals(null, s.getCheckedInterface("app::m3", "other-key"))
            assertEquals(0, s.rowsInMemory("checked_modules"), "a module's row is read, not copied")
            assertEquals(0, s.rowsInMemory("modules"), "a table no statement named stays in the file")
            assertNotNull(s.getModule("app::m0"))
            s.putCheckedModule("app::m3", "k2", body, iface)
            assertEquals(null, s.getCheckedInterface("app::m3", "k"), "this run's row for a module hides the file's")
            assertArrayEquals(body, s.getCheckedInterface("app::m3", "k2"))
        }
        SQLiteMezzeStore.openProject(root).use { s ->
            assertArrayEquals(body, s.getCheckedInterface("app::m3", "k2"))
            assertArrayEquals(iface, s.getCheckedInterface("app::m4", "k"))
        }
    }

    @Test
    fun `an open and close that change nothing write nothing`() {
        inMem().use { it.putCheckedModule("app::a", "k1", iface, body); it.putStampedModule("app::a", "k1", iface, body, iface); it.setMetadata("k", "v") }
        val dir = File(root, ".mez/store")
        // Another process holds the write lock of every file meanwhile: a write by
        // this open or close would wait for it and fail.
        val holders = listOf("src.sqlite", "stdlib.sqlite", "deps.sqlite").map { name ->
            java.sql.DriverManager.getConnection("jdbc:sqlite:${File(dir, name).absolutePath}").also { c ->
                c.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            }
        }
        try {
            inMem().use {
                assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"))
                assertArrayEquals(iface, it.getStampRecords()["app::a"])
                assertEquals("v", it.getMetadata("k"))
                assertEquals(0, it.rowsInMemory("checked_modules"))
            }
        } finally {
            holders.forEach { c -> runCatching { c.createStatement().use { it.execute("ROLLBACK") } }; c.close() }
        }
        inMem().use { assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"), "the store must not have been rebuilt") }
    }

    @Test
    fun `two runs keeping rows in one store at once lose neither's`() {
        inMem().use { it.putCheckedModule("app::seed", "k0", iface, body) }
        val a = inMem()
        val b = inMem()
        a.putCheckedModule("app::a", "ka", iface, body)
        b.putModule("app::m", "src/m.mz", "h")
        b.putCheckedModule("app::b", "kb", body, iface)
        a.close()
        b.close()
        SQLiteMezzeStore.openProject(root).use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "ka"), "the first run's row survives the second one's close")
            assertArrayEquals(body, it.getCheckedInterface("app::b", "kb"))
            assertNotNull(it.getModule("app::m"))
            assertArrayEquals(iface, it.getCheckedInterface("app::seed", "k0"))
        }
    }

    @Test
    fun `a run writes back beside a process that holds the store open and writing`() {
        inMem().use { it.putCheckedModule("app::seed", "k0", iface, body) }
        SQLiteMezzeStore.openProject(root).use { dev ->
            val run = inMem()
            dev.putModule("app::dev", "src/dev.mz", "h")
            run.putCheckedModule("app::run", "kr", iface, body)
            // The other process is mid-write when this run closes: the write-back waits for it.
            val held = java.util.concurrent.CountDownLatch(1)
            val writer = Thread {
                dev.transaction { dev.setMetadata("dev", "busy"); held.countDown(); Thread.sleep(500) }
            }.also { it.start() }
            held.await()
            run.close()
            writer.join()
            assertArrayEquals(iface, dev.getCheckedInterface("app::run", "kr"), "the other process sees the run's rows")
            assertEquals("busy", dev.getMetadata("dev"))
        }
    }

    @Test
    fun `a wipe reaches the file row by row`() {
        SQLiteMezzeStore.openProject(root).use { it.putModule("app::m", "src/m.mz", "h"); it.putCheckedModule("app::a", "k", iface, body) }
        inMem().use { it.wipeTypecheckCaches() }
        SQLiteMezzeStore.openProject(root).use {
            assertEquals(null, it.getCheckedInterface("app::a", "k"))
            assertNotNull(it.getModule("app::m"), "the wipe keeps modules")
        }
    }

    @Test
    fun `a run killed while writing back leaves the store as the run before left it`() {
        inMem().use { it.putCheckedModule("app::before", "k", iface, body) }
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val child = ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
            KilledWriteBackChild::class.java.name, root.absolutePath)
            .redirectErrorStream(true).start()
        try {
            val seen = child.inputStream.bufferedReader().let { r -> generateSequence { r.readLine() }.firstOrNull { it == "mid-write-back" } }
            assertEquals("mid-write-back", seen, "the child must reach its write-back")
        } finally {
            child.destroyForcibly()
            child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        inMem().use { store ->
            assertEquals("ok", store.executeRaw { c -> c.createStatement().use { s -> s.executeQuery("PRAGMA disk.integrity_check").use { it.next(); it.getString(1) } } })
            assertArrayEquals(iface, store.getCheckedInterface("app::before", "k"))
            assertEquals(null, store.getCheckedInterface("app::w0", "k"), "nothing of the killed write-back is kept")
            assertEquals(null, store.getMetadata("killed"))
        }
    }
}

/** Writes rows, then stops inside its write-back transaction until killed: the child of the killed-write test. */
object KilledWriteBackChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val store = SQLiteMezzeStore.openProjectInMemory(File(args[0]))
        val big = ByteArray(256 * 1024).also { java.util.Random(1).nextBytes(it) }
        for (i in 0 until 40) store.putCheckedModule("app::w$i", "k", big, big)
        store.setMetadata("killed", "yes")
        SQLiteMezzeStore.beforeWriteBackCommit = {
            println("mid-write-back"); System.out.flush()
            Thread.sleep(60_000)
        }
        store.close()
    }
}
