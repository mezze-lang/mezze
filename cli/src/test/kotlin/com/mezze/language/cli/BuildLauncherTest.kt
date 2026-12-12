package com.mezze.language.cli

import com.mezze.language.cli.commands.BuildCommand
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The generated launcher's `java` invocation (T8). With no polyglot/[jars], it
 * must keep the exact `-jar` form (unchanged common case). With extra language
 * jars it must switch to `-cp` (java forbids `-jar` + `-cp`) with the jar first
 * and the app main class named — otherwise polyglot jars never load in a built
 * app.
 */
class BuildLauncherTest {

    @Test fun `unix no extra jars uses -jar`() {
        val line = BuildCommand.unixLaunchLine(emptyList())
        assertTrue(line.contains("-jar \"\$JAR\""), "plain build keeps -jar: $line")
        assertFalse(line.contains("-cp"), "plain build must not use -cp")
    }

    @Test fun `unix with extra jars uses -cp jar-first and main class`() {
        val line = BuildCommand.unixLaunchLine(listOf("lib/graalpy.jar", "lib/graaljs.jar"))
        assertFalse(line.contains("-jar"), "polyglot build must not use -jar (incompatible with -cp)")
        assertTrue(line.contains("-cp \"\$JAR:\$DIR/lib/graalpy.jar:\$DIR/lib/graaljs.jar\""),
            "jar first, then each extra jar under \$DIR: $line")
        assertTrue(line.contains(BuildCommand.APP_MAIN_CLASS), "must name the app main class")
    }

    @Test fun `windows no extra jars uses -jar`() {
        val line = BuildCommand.windowsLaunchLine(emptyList())
        assertTrue(line.contains("-jar \"%JAR%\""), "plain build keeps -jar: $line")
        assertFalse(line.contains("-cp"))
    }

    @Test fun `windows with extra jars uses -cp with backslashes and semicolons`() {
        val line = BuildCommand.windowsLaunchLine(listOf("lib/graalpy.jar"))
        assertFalse(line.contains("-jar"))
        assertTrue(line.contains("-cp \"%JAR%;%DIR%lib\\graalpy.jar\""),
            "windows uses ; separator and \\ path sep: $line")
        assertTrue(line.contains(BuildCommand.APP_MAIN_CLASS))
    }
}

/**
 * No launcher writes a fixed heap size. A built app's default was `-Xmx4g`: a program whose data is larger than that
 * died of memory on a machine with plenty. The heap may grow to a share of the machine's memory, and
 * `MEZZE_JAVA_OPTS` still replaces the defaults.
 */
class LauncherHeapTest {
    private val fixedHeap = Regex("-Xmx|-Xms|MaxHeapSize")

    @org.junit.jupiter.api.io.TempDir lateinit var dir: java.io.File

    /** A stand-in `java` that prints the options it was started with. */
    private fun echoJava(): java.io.File = java.io.File(dir, "java").apply {
        writeText("#!/usr/bin/env sh\necho \"\$@\"\n")
        setExecutable(true)
    }

    private fun launch(env: Map<String, String>): String {
        val launcher = java.io.File(dir, "app")
        java.io.File(dir, "app.jar").writeText("")
        BuildCommand().writeUnixLauncher(launcher, "app.jar")
        val pb = ProcessBuilder(launcher.absolutePath, "arg").redirectErrorStream(true)
        pb.environment()["MEZZE_JAVA"] = echoJava().absolutePath
        pb.environment().remove("MEZZE_JAVA_OPTS")
        pb.environment().putAll(env)
        val p = pb.start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    @Test fun `a built app's heap is a share of the machine's memory, not a fixed size`() {
        val opts = launch(emptyMap())
        assertFalse(fixedHeap.containsMatchIn(opts), "no fixed heap size: $opts")
        assertTrue("-XX:MaxRAMPercentage=80" in opts, opts)
    }

    @Test fun `MEZZE_JAVA_OPTS replaces a built app's defaults`() {
        val opts = launch(mapOf("MEZZE_JAVA_OPTS" to "-Xmx123m"))
        assertTrue("-Xmx123m" in opts, opts)
        assertFalse("MaxRAMPercentage" in opts, opts)
    }

    @Test fun `the windows launcher writes no fixed heap size either`() {
        val launcher = java.io.File(dir, "app.bat")
        BuildCommand().writeWindowsLauncher(launcher, "app.jar")
        val defaults = launcher.readLines().single { "set \"MEZZE_JAVA_OPTS=" in it }
        assertFalse(fixedHeap.containsMatchIn(defaults), defaults)
        assertTrue("-XX:MaxRAMPercentage=80" in defaults, defaults)
        assertTrue("if \"%MEZZE_JAVA_OPTS%\"==\"\"" in defaults, "only when the variable is not set: $defaults")
    }

    @Test fun `the runtime a program is run in has no fixed heap size, and MEZZE_JAVA_OPTS has the last word`() {
        val plain = com.mezze.language.cli.commands.WireSession.jvmArgs { null }
        assertFalse(plain.any { fixedHeap.containsMatchIn(it) }, plain.toString())
        assertTrue("-XX:MaxRAMPercentage=80" in plain, plain.toString())
        val set = com.mezze.language.cli.commands.WireSession.jvmArgs { if (it == "MEZZE_JAVA_OPTS") "-Xmx2g  -XX:+UseZGC" else null }
        assertEquals(listOf("-Xmx2g", "-XX:+UseZGC"), set.takeLast(2))
        assertTrue(set.indexOf("-Xmx2g") > set.indexOf("-XX:MaxRAMPercentage=80"))
    }
}

/**
 * The JVM writes "WARNING: Using incubator modules: jdk.incubator.vector" itself, before any program code, and no flag turns
 * it off; SIMD needs the module. A built app's launcher drops that one line — and keeps `exec`, so the JVM, not the shell,
 * is the process Ctrl-C and `kill` reach.
 */
class LauncherIncubatorNoticeTest {
    @org.junit.jupiter.api.io.TempDir lateinit var dir: java.io.File

    private val notice = "WARNING: Using incubator modules: jdk.incubator.vector"

    /** A `java` that writes the notice and a real error to stderr, and its own process id to stdout. */
    private fun fakeJava(): java.io.File = java.io.File(dir, "java").apply {
        writeText("#!/usr/bin/env sh\necho '$notice' >&2\necho 'a real error' >&2\necho \"pid=\$\$\"\n")
        setExecutable(true)
    }

    private class Ran(val stdout: String, val stderr: String, val launcherPid: Long)

    private fun launch(env: Map<String, String> = emptyMap()): Ran {
        val launcher = java.io.File(dir, "app")
        java.io.File(dir, "app.jar").writeText("")
        BuildCommand().writeUnixLauncher(launcher, "app.jar")
        val err = java.io.File(dir, "stderr.txt")
        val tmp = java.io.File(dir, "tmp").apply { mkdirs() }
        val pb = ProcessBuilder(launcher.absolutePath).redirectError(err)
        pb.environment()["MEZZE_JAVA"] = fakeJava().absolutePath
        pb.environment()["TMPDIR"] = tmp.absolutePath
        pb.environment().remove("MEZZE_JAVA_OPTS")
        pb.environment().putAll(env)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        // the filter prints after java has gone
        val deadline = System.currentTimeMillis() + 5000
        while (!err.readText().contains("a real error") && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(emptyList<String>(), tmp.list()!!.toList(), "no fifo directory is left behind")
        return Ran(out, err.readText(), p.pid())
    }

    @Test fun `the incubator notice is not shown, and other stderr is`() {
        val ran = launch()
        assertFalse(notice in ran.stderr, ran.stderr)
        assertTrue("a real error" in ran.stderr, ran.stderr)
    }

    @Test fun `java still replaces the launcher, so signals reach it`() {
        val ran = launch()
        assertEquals("pid=${ran.launcherPid}", ran.stdout.trim())
    }

    @Test fun `MEZZE_SHOW_JVM_WARNINGS keeps the notice`() {
        val ran = launch(mapOf("MEZZE_SHOW_JVM_WARNINGS" to "1"))
        assertTrue(notice in ran.stderr, ran.stderr)
        assertEquals("pid=${ran.launcherPid}", ran.stdout.trim())
    }
}
