package com.mezze.language.cli.commands

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * `mez dev` (watch mode, a real runtime child) under many saves at once — several
 * agents, or one saving many files:
 *
 *  - a burst of saves is ONE compile of their union, not one per save;
 *  - a save made while a compile runs drops that compile: what it read is never
 *    run, and what runs is what a cold run of the final sources prints;
 *  - `mez check` run beside it, on the same project store, never fails and
 *    leaves the store sound.
 *
 * The program prints `V <a> <b> <c>` from three modules, so its output says
 * which sources it was compiled from.
 */
class DevWatchTest {

    @TempDir
    lateinit var project: Path

    private val started = ArrayList<Process>()

    @AfterEach
    fun stop() {
        for (p in started) { p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() }
    }

    private fun write(path: String, text: String) {
        val p = project.resolve(path).also { it.parent.createDirectories() }
        // As an editor or an agent saves: written beside, renamed over.
        val tmp = p.resolveSibling(p.fileName.toString() + ".tmp")
        tmp.writeText(text)
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun module(name: String, v: Int) = write("src/$name.mz", "pub let v = {} -> $v\n")

    private fun program(a: Int = 1, b: Int = 1, c: Int = 1, dir: Path = project) {
        val was = project
        project = dir
        write("Mezze.toml", """
            [package]
            name = "w"
            version = "0.1.0"

            [[app]]
            name = "w"
            path = "src/app.mz"
            entry = "main"
        """.trimIndent() + "\n")
        module("a", a); module("b", b); module("c", c)
        write("src/app.mz", """
            use std::effects::log::{ Console, println }
            use a
            use b
            use c

            let main = {} -> perform Console in println { msg = "V $(a::v {}.to_str {}) $(b::v {}.to_str {}) $(c::v {}.to_str {})" }
        """.trimIndent() + "\n")
        project = was
    }

    /**
     * [dir]'s toolchain home, with the runtime jar: copied once, never over a jar a running
     * runtime has open (three checkers starting at once rewrote it under dev's runtime child).
     */
    @Synchronized
    private fun home(dir: Path): Path {
        val jar = File(System.getProperty("mezze.test.runtimeJar") ?: "")
        assumeTrue(jar.isFile, "the runtime jar is built by :interpreter:runtimeShadowJar")
        val target = dir.resolve(".home/lib").createDirectories().resolve("mezze-runtime.jar")
        if (!Files.exists(target)) Files.copy(jar.toPath(), target)
        return dir.resolve(".home")
    }

    private fun command(dir: Path, env: Map<String, String>, vararg args: String): ProcessBuilder {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        return ProcessBuilder(listOf(java, "-Xss64m", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(dir.toFile())
            .also {
                it.environment()["MEZZE_HOME"] = home(dir).toString()
                it.environment()["MEZZE_TIMING"] = "1"
                it.environment().putAll(env)
            }
    }

    /** A running `mez dev`: its `V …` lines and its compiles (each prints `[…ms] parsed`), as they come. */
    private inner class Dev(env: Map<String, String>) {
        val lines: MutableList<String> = Collections.synchronizedList(ArrayList())
        /** Everything else dev printed on stdout (diagnostics of a compile shown instead of a run): for a failure's message. */
        val other: MutableList<String> = Collections.synchronizedList(ArrayList())
        val errs: MutableList<String> = Collections.synchronizedList(ArrayList())
        val process: Process = command(project, env, "dev").start().also { started += it }

        init {
            Thread { process.inputStream.bufferedReader().forEachLine { if (it.startsWith("V ")) lines += it else other += it } }.apply { isDaemon = true }.start()
            Thread { process.errorStream.bufferedReader().forEachLine { errs += it } }.apply { isDaemon = true }.start()
        }

        val compiles: Int get() = synchronized(errs) { errs.count { Regex("""^\[\d+ms] parsed$""").matches(it) } }

        fun awaitLine(want: String, seconds: Long = 120) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (System.nanoTime() < end) {
                if (synchronized(lines) { want in lines }) return
                check(process.isAlive) { "mez dev ended:\n${errs.joinToString("\n")}" }
                Thread.sleep(20)
            }
            error("mez dev never printed `$want`; printed ${lines.toList()}\nstdout besides:\n${synchronized(other) { other.takeLast(60).joinToString("\n") }}\nstderr:\n" +
                synchronized(errs) { errs.filter { !it.startsWith("[timing]") && !it.contains("PipelineRunner") }.takeLast(400) }.joinToString("\n") +
                "\nits threads:\n" + threads())
        }

        /** What mez dev's own threads are doing now: for a failure's message, when it waits on something. */
        private fun threads(): String = try {
            val jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd").toString()
            val p = ProcessBuilder(jcmd, process.pid().toString(), "Thread.print").redirectErrorStream(true).start()
            val out = com.mezze.testing.ChildOutput.within(p, 30, TimeUnit.SECONDS, "jcmd Thread.print did not finish")
            out.split("\n\n").filter { t -> listOf("\"main\"", "\"mez-", "\"final-keep", "\"store-putter").any { it in t } }.joinToString("\n\n")
        } catch (e: Exception) {
            "(none: $e)"
        }

        /** Waits until [n] compiles have begun, however long the file watcher took to notice the save that started the last one. */
        fun awaitCompiles(n: Int, seconds: Long = 120) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (System.nanoTime() < end) {
                if (compiles >= n) return
                check(process.isAlive) { "mez dev ended:\n${errs.joinToString("\n")}" }
                Thread.sleep(20)
            }
            error("mez dev never started compile $n (it started $compiles):\n${synchronized(errs) { errs.takeLast(60) }.joinToString("\n")}")
        }

        /** Nothing more for [ms]: no compile starts and no line is printed. */
        fun settle(ms: Long = 2500) {
            var seen = compiles to lines.size
            var quietSince = System.nanoTime()
            while (System.nanoTime() - quietSince < ms * 1_000_000) {
                Thread.sleep(50)
                val now = compiles to lines.size
                if (now != seen) { seen = now; quietSince = System.nanoTime() }
            }
        }
    }

    /**
     * A program that does not compile when `mez dev` starts runs nothing, and dev says so: the start used to print
     * `running · ^C to stop` above the error as if it ran. It waits for a fix, then runs the fixed program.
     */
    @Test
    @Timeout(value = 6, unit = TimeUnit.MINUTES)
    fun `a program that does not compile at the start waits for a fix and never says running`() {
        program()
        write("src/a.mz", "pub let v = {} -> 1 + \"x\"\n")
        val dev = Dev(emptyMap())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        while (System.nanoTime() < end && synchronized(dev.errs) { dev.errs.none { "waiting for a fix" in it } }) {
            check(dev.process.isAlive) { "mez dev ended:\n${dev.errs.joinToString("\n")}" }
            Thread.sleep(50)
        }
        val shown = synchronized(dev.errs) { dev.errs.toList() }
        assertTrue(shown.any { "waiting for a fix" in it }, "says it waits for a fix:\n${shown.joinToString("\n")}")
        assertTrue(shown.none { "running · ^C to stop" in it }, "never says running before anything runs:\n${shown.joinToString("\n")}")
        module("a", 4)
        dev.awaitLine("V 4 1 1")
    }

    @Test
    fun `a burst of saves is one compile of their union`() {
        program()
        // A wide window, so a loaded test machine still writes the whole burst inside it.
        val dev = Dev(mapOf("MEZZE_DEV_BATCH_MS" to "300"))
        dev.awaitLine("V 1 1 1")
        dev.settle()
        val before = dev.compiles
        // Ten saves of one file 20 ms apart, then the two others at once.
        for (v in 2..11) { module("a", v); Thread.sleep(20) }
        module("b", 7); module("c", 8)
        dev.awaitLine("V 11 7 8")
        dev.settle()
        assertEquals(1, dev.compiles - before, "a burst of 12 saves compiled ${dev.compiles - before} times:\n${dev.errs.joinToString("\n")}")
        assertEquals("V 11 7 8", dev.lines.last())
    }

    @Test
    @Timeout(value = 6, unit = TimeUnit.MINUTES)
    fun `a save while a compile runs drops that compile, and what runs is the final sources' program`() {
        program()
        // Every compile waits 3 s after checking: long enough to save again while one runs.
        val dev = Dev(mapOf("MEZZE_DEV_TEST_HOLD_MS" to "3000", "MEZZE_DEV_BATCH_MS" to "30"))
        dev.awaitLine("V 1 1 1", seconds = 180)
        dev.settle()
        val first = dev.compiles
        module("a", 2)
        // The compile of `a = 2` is held for 3 s once it has checked. Wait for it to BEGIN, not for a fixed time: a file watcher that polls
        // (macOS) notices the save up to ~2 s late, and a save made before the compile began joins its batch, so nothing would go stale.
        dev.awaitCompiles(first + 1)
        Thread.sleep(300)
        module("a", 3); module("b", 4)
        dev.awaitLine("V 3 4 1", seconds = 180)
        dev.settle(4000)
        assertFalse(dev.lines.any { it == "V 2 1 1" }, "the stale compile of the first save was run: ${dev.lines}")
        assertEquals("V 3 4 1", dev.lines.last(), "${dev.lines}")
        assertTrue(dev.errs.any { "dropped a stale compile" in it }, dev.errs.joinToString("\n"))

        // What a cold run of the same sources prints: a fresh copy, nothing kept.
        val cold = Files.createTempDirectory(project.parent, "cold")
        program(3, 4, 1, dir = cold)
        val p = command(cold, emptyMap(), "dev", "--no-watch").redirectErrorStream(false).start().also { started += it }
        val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "the process did not finish")
        assertEquals(out.lines().filter { it.startsWith("V ") }, listOf(dev.lines.last()))
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)  // four JVMs on one machine, beside the rest of the suite
    fun `mez check beside mez dev on one store never fails and leaves the store sound`() {
        program()
        val dev = Dev(mapOf("MEZZE_DEV_BATCH_MS" to "30"))
        dev.awaitLine("V 1 1 1", seconds = 180)
        val failures = Collections.synchronizedList(ArrayList<String>())
        // Three agents, each checking again and again while dev reloads: four processes on one store.
        val checkers = List(3) {
            Thread {
                try { repeat(4) {
                    val p = command(project, emptyMap(), "check").redirectErrorStream(true).start()
                    val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "mez check did not finish")
                    if (p.exitValue() != 0 || "Check passed" !in out) failures += "exit ${p.exitValue()}:\n$out"
                } } catch (e: Exception) { failures += "checker: $e" }
            }.apply { start() }
        }
        for (v in 2..7) {
            module("a", v); module("b", v * 10)
            dev.awaitLine("V $v ${v * 10} 1", seconds = 180)
        }
        checkers.forEach { it.join(TimeUnit.MINUTES.toMillis(10)) }
        dev.settle()
        assertEquals(emptyList<String>(), failures.toList())
        val storeTrouble = Regex("store was not updated|SQLITE_BUSY|SQLITE_LOCKED|database is locked|SQLException|corrupt", RegexOption.IGNORE_CASE)
        assertEquals(emptyList<String>(), dev.errs.filter { storeTrouble.containsMatchIn(it) })
        assertEquals("V 7 70 1", dev.lines.last())
        dev.process.destroy()
        dev.process.waitFor(30, TimeUnit.SECONDS)
        // The store as both left it: sound.
        val db = com.mezze.language.store.ProjectLayout.srcFile(project.toFile())
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { c ->
            c.createStatement().executeQuery("PRAGMA integrity_check").use { r -> r.next(); assertEquals("ok", r.getString(1)) }
        }
        val again = command(project, emptyMap(), "check").redirectErrorStream(true).start()
        val out = com.mezze.testing.ChildOutput.within(again, 5, TimeUnit.MINUTES, "mez check did not finish")
        assertEquals(0, again.exitValue(), out)
    }
}
