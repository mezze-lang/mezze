package com.mezze.language.codebase

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * A run works on the project store's file itself: what it keeps reaches the
 * file, an open and close that change nothing write nothing, another process's
 * rows are never overwritten, and a run killed while writing leaves a store
 * that opens with everything committed before it.
 */
class ProjectStoreFileTest {

    @TempDir
    lateinit var root: File

    private val iface = ByteArray(64) { it.toByte() }
    private val body = ByteArray(512) { (it * 3).toByte() }

    private fun open() = SQLiteMezzeStore.openProject(root, parseCache = false)

    @Test
    fun `a run that defers checkpoints keeps its rows in the log until close, and they reach the file`() {
        val big = ByteArray(1 shl 20) { (it % 251).toByte() }
        val wal = File(SQLiteMezzeStore.resolveSrcFile(root).path + "-wal")
        fun write(defer: Boolean, prefix: String): Long = open().use { s ->
            if (defer) s.deferCheckpoints()
            repeat(16) { s.putCheckedModule("$prefix$it", "k", iface, big) }
            wal.length()
        }
        val usual = write(defer = false, prefix = "app::u")
        val deferred = write(defer = true, prefix = "app::d")
        assertTrue(usual < (8 shl 20), "checkpointed every 4 MB, the log is reused: $usual")
        assertTrue(deferred > (12 shl 20), "deferred, the log holds every row written: $deferred")
        open().use { s -> repeat(16) { assertArrayEquals(big, s.getCheckedBody("app::d$it", "k"), "row $it reached the file") } }
    }

    @Test
    fun `when a deferring run's writes pause, what it wrote is checkpointed and the log is reused`() {
        val big = ByteArray(1 shl 20) { (it % 251).toByte() }
        val wal = File(SQLiteMezzeStore.resolveSrcFile(root).path + "-wal")
        fun grows(pause: Boolean, prefix: String): Pair<Long, Long> = open().use { s ->
            s.deferCheckpoints()
            repeat(20) { s.putCheckedModule("${prefix}a$it", "k", iface, big) }
            val first = wal.length()
            if (pause) s.writesPaused()
            repeat(20) { s.putCheckedModule("${prefix}b$it", "k", iface, big) }
            first to wal.length()
        }
        val (kept1, kept2) = grows(pause = false, prefix = "app::k")
        assertTrue(kept2 > kept1 * 3 / 2, "no pause, no checkpoint: the log grows ($kept1 -> $kept2)")
        val (paused1, paused2) = grows(pause = true, prefix = "app::p")
        assertTrue(paused2 < paused1 * 5 / 4, "checkpointed at the pause, the log is written again from its start ($paused1 -> $paused2)")
        open().use { s -> repeat(20) { assertArrayEquals(big, s.getCheckedBody("app::pb$it", "k")) } }
    }

    @Test
    fun `what a run keeps is in the file after close`() {
        open().use { it.putCheckedModule("app::a", "k1", iface, body) }
        SQLiteMezzeStore.openProject(root).use { assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1")) }
    }

    @Test
    fun `a later run's rows land beside the earlier ones`() {
        open().use { it.putCheckedModule("app::a", "k1", iface, body) }
        open().use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"), "read from the file")
            it.putCheckedModule("app::b", "k2", body, iface)
            it.setMetadata("check-replay:x", "recorded")
            it.putExpansion(com.mezze.language.typedast.Hash("ab".repeat(64)), "in", byteArrayOf(1, 2))
        }
        open().use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1"), "the earlier row survives")
            assertArrayEquals(body, it.getCheckedInterface("app::b", "k2"))
            assertEquals("recorded", it.getMetadata("check-replay:x"))
            assertArrayEquals(byteArrayOf(1, 2), it.getExpansion(com.mezze.language.typedast.Hash("ab".repeat(64)), "in"))
        }
    }

    @Test
    fun `stamped modules land, and earlier ones survive`() {
        open().use { it.putStampedModule("app::a", "k1", iface, body, iface) }
        open().use {
            assertArrayEquals(iface, it.getStampRecord("app::a"), "read from the file")
            it.putStampedModule("app::b", "k2", body, iface, body)
        }
        open().use {
            assertArrayEquals(iface, it.getStampRecord("app::a"), "the earlier row survives")
            assertArrayEquals(body, it.getStampRecord("app::b"))
            assertArrayEquals(iface, it.getStampedTree("app::b", "k2"))
            assertArrayEquals(body, it.getStampedImpls("app::b", "k2"))
        }
    }

    @Test
    fun `a change to any table reaches the file`() {
        open().use { it.putCheckedModule("app::a", "k1", iface, body) }
        open().use {
            it.putModule("app::m", "src/m.mz", "h")
            it.putCheckedModule("app::b", "k2", body, iface)
        }
        open().use {
            assertNotNull(it.getModule("app::m"))
            assertArrayEquals(body, it.getCheckedInterface("app::b", "k2"))
        }
    }

    @Test
    fun `an open and close that change nothing write nothing`() {
        open().use { it.putCheckedModule("app::a", "k1", iface, body); it.setMetadata("k", "v") }
        val dir = File(root, ".mez/store")
        val past = System.currentTimeMillis() - 60_000
        dir.listFiles()!!.forEach { it.setLastModified(past) }
        val before = snapshot(dir)

        // Another process holds the write lock of every file meanwhile: any write
        // this open or close made would wait for it and fail.
        val holders = listOf("src.sqlite", "stdlib.sqlite", "deps.sqlite").map { name ->
            java.sql.DriverManager.getConnection("jdbc:sqlite:${File(dir, name).absolutePath}").also { c ->
                c.createStatement().use { it.execute("PRAGMA busy_timeout=0"); it.execute("BEGIN IMMEDIATE") }
            }
        }
        try {
            open().use { assertArrayEquals(iface, it.getCheckedInterface("app::a", "k1")); assertEquals("v", it.getMetadata("k")) }
            SQLiteMezzeStore.openProject(root).use { it.getModule("app::none") }
        } finally {
            holders.forEach { c -> runCatching { c.createStatement().use { it.execute("ROLLBACK") } }; c.close() }
        }

        assertEquals(before, snapshot(dir))
    }

    @Test
    fun `two processes keeping rows in one store lose neither's`() {
        open().use { it.putCheckedModule("app::seed", "k0", iface, body) }
        val a = open()
        val b = open()
        a.putCheckedModule("app::a", "ka", iface, body)
        b.putModule("app::m", "src/m.mz", "h")
        b.putCheckedModule("app::b", "kb", body, iface)
        a.close()
        b.close()
        open().use {
            assertArrayEquals(iface, it.getCheckedInterface("app::a", "ka"), "the first closer's row survives the second close")
            assertArrayEquals(body, it.getCheckedInterface("app::b", "kb"))
            assertNotNull(it.getModule("app::m"))
            assertArrayEquals(iface, it.getCheckedInterface("app::seed", "k0"))
        }
    }

    @Test
    fun `a run keeps its rows beside a process that holds the store open and writing`() {
        open().use { it.putCheckedModule("app::seed", "k0", iface, body) }
        SQLiteMezzeStore.openProject(root).use { dev ->
            open().use { run ->
                dev.putModule("app::dev", "src/dev.mz", "h")
                // The other process is mid-write when this run writes: the run waits for it, briefly.
                val held = java.util.concurrent.CountDownLatch(1)
                val writer = Thread {
                    dev.transaction { dev.setMetadata("dev", "busy"); held.countDown(); Thread.sleep(500) }
                }.also { it.start() }
                held.await()
                run.putCheckedModule("app::run", "kr", iface, body)
                writer.join()
                assertArrayEquals(iface, run.getCheckedInterface("app::seed", "k0"))
            }
            assertArrayEquals(iface, dev.getCheckedInterface("app::run", "kr"), "the other process sees the run's rows")
            assertEquals("busy", dev.getMetadata("dev"))
        }
    }

    @Test
    fun `a run killed while writing leaves a store that opens with what it committed`() {
        open().use { it.putCheckedModule("app::before", "k", iface, body) }
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val child = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            KeepWritingChild::class.java.name, root.absolutePath)
            .redirectErrorStream(true).start()
        try {
            val out = child.inputStream.bufferedReader()
            val seen = generateSequence { out.readLine() }.firstOrNull { it == "writing" }
            assertEquals("writing", seen, "the child must have started writing")
            Thread.sleep(300)
        } finally {
            child.destroyForcibly()
            child.waitFor(10, TimeUnit.SECONDS)
        }
        open().use { store ->
            val check = store.executeRaw { c -> c.createStatement().use { s -> s.executeQuery("PRAGMA integrity_check").use { it.next(); it.getString(1) } } }
            assertEquals("ok", check)
            assertArrayEquals(iface, store.getCheckedInterface("app::before", "k"))
            assertNotNull(store.getCheckedInterface("app::w0", "k"), "a row the killed run committed is kept")
        }
    }

    /**
     * `mez dev` keeps a compile's final IR in one transaction that reads what the store's
     * closure names and then writes over it, while agents' `mez check`s write the same
     * store. Begun deferred, it held no lock until its first write; a check that committed
     * in between made SQLite refuse that write at once, with no busy wait ("SQLITE_BUSY:
     * the database file is locked"), and dev's keep was lost. A transaction holds the
     * write lock from its start: the other writer waits for it, and both are kept.
     */
    @Test
    fun `a transaction that reads and then writes is not lost to another process writing between`() {
        open().use { it.setMetadata("closure", "named") }
        val dev = open()
        val check = open()
        val checkStarted = java.util.concurrent.CountDownLatch(1)
        val checkDone = java.util.concurrent.CountDownLatch(1)
        var checkFailed: Throwable? = null
        try {
            dev.transaction {
                // What the store holds now: the read the write below is decided by.
                assertEquals("named", dev.getMetadata("closure"))
                Thread {
                    checkStarted.countDown()
                    try { check.putCheckedModule("app::checked", "kc", body, iface) } catch (e: Throwable) { checkFailed = e }
                    checkDone.countDown()
                }.start()
                checkStarted.await()
                // The other process writes now, or waits: given the time to do either.
                checkDone.await(1500, TimeUnit.MILLISECONDS)
                dev.putCheckedModule("app::kept", "kd", iface, body)
            }
            assertTrue(checkDone.await(10, TimeUnit.SECONDS), "the other writer finished")
            assertEquals(null, checkFailed, "the other writer waited for the transaction, and then wrote")
        } finally {
            dev.close()
            check.close()
        }
        open().use {
            assertArrayEquals(iface, it.getCheckedInterface("app::kept", "kd"), "the transaction's write is kept")
            assertArrayEquals(body, it.getCheckedInterface("app::checked", "kc"), "the other process's write is kept")
        }
    }

    private fun snapshot(dir: File): Map<String, Pair<Long, String>> =
        dir.listFiles()!!.associate { f ->
            f.name to (f.lastModified() to MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) })
        }

    @Test
    fun `a build's bulk reads see what is committed, and do not wait for a write transaction another thread holds`() {
        fun h(n: Int) = com.mezze.language.typedast.Hash("%064x".format(n))
        val a = byteArrayOf(1, 2, 3); val b = byteArrayOf(4, 5)
        val da = MessageDigest.getInstance("SHA-256").digest(a); val db = MessageDigest.getInstance("SHA-256").digest(b)
        open().use { s ->
            s.putLoweredUnitElements(h(1), h(2), listOf(da), listOf(a))
            val inside = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val writer = Thread {
                s.transaction {
                    s.putLoweredUnitElements(h(3), h(2), listOf(db), listOf(b))
                    inside.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }.apply { start() }
            try {
                assertTrue(inside.await(10, TimeUnit.SECONDS))
                // Read on another thread while the writer holds the store: it must not wait for the commit.
                val read = java.util.concurrent.CompletableFuture.supplyAsync {
                    val got = ArrayList<ByteArray>()
                    val ok = s.readIrElements(listOf(da)) { got.add(it) }
                    val uncommitted = s.readIrElements(listOf(db)) { }
                    Triple(ok, got, uncommitted)
                }
                val (ok, got, uncommitted) = read.get(5, TimeUnit.SECONDS)
                assertTrue(ok)
                assertArrayEquals(a, got.single())
                // What the open transaction wrote is not there for the reader until it commits.
                assertTrue(!uncommitted, "a read saw an element of a transaction not yet committed")
            } finally {
                release.countDown()
                writer.join()
            }
            assertTrue(s.readIrElements(listOf(db)) { }, "a committed element is read")
        }
    }
}

/** Keeps a row per loop until killed: the child of the partial-write test. */
object KeepWritingChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val store = SQLiteMezzeStore.openProject(File(args[0]), parseCache = false)
        val big = ByteArray(256 * 1024).also { java.util.Random(1).nextBytes(it) }
        var i = 0
        while (true) {
            store.putCheckedModule("app::w$i", "k", big, big)
            if (i == 0) { println("writing"); System.out.flush() }
            i++
        }
    }
}
