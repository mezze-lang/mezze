package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The CDS archive is trained once per runtime and JVM, not once per build — and
 * never kept past a change to either, or to the archive itself.
 *
 * Training runs a JVM; here a stand-in `java` writes the archive and counts
 * its runs, so what is under test is when [CdsArchive.ensure] trains.
 */
class CdsArchiveTest {

    @TempDir
    lateinit var dir: File

    private val root get() = File(dir, "project").apply { mkdirs() }
    private val jsa get() = File(root, ".build/app.jsa")
    private val runs get() = File(root, ".build/runs")

    /** A stand-in `java`: writes the file `-XX:ArchiveClassesAtExit=` names, and one line per run. */
    private fun fakeJava(name: String = "java"): File = File(File(dir, "jdk-$name/bin").apply { mkdirs() }, "java").apply {
        writeText(
            """
            #!/usr/bin/env sh
            for a in "${'$'}@"; do
              case "${'$'}a" in -XX:ArchiveClassesAtExit=*) out="${'$'}{a#-XX:ArchiveClassesAtExit=}";; esac
            done
            [ -n "${'$'}{MEZZE_APP_CBOR:-}" ] && [ -f "${'$'}MEZZE_APP_CBOR" ] || exit 3
            echo archive > "${'$'}out"
            echo run >> "${'$'}(dirname "${'$'}out")/runs"
            """.trimIndent() + "\n"
        )
        setExecutable(true)
    }

    private fun runtime(text: String = "runtime-1"): File =
        File(root, ".build/lib/mezze-runtime.jar").apply { parentFile.mkdirs(); writeText(text) }

    private fun ensure(java: File, runtime: File): Boolean = CdsArchive.ensure(
        root, "app", runtime, jsa, "cbor".toByteArray(), "meta".toByteArray(), false, { 0L },
        env = { name -> if (name == "MEZZE_JAVA") java.absolutePath else System.getenv(name) },
    )

    private fun runCount() = if (runs.isFile) runs.readLines().size else 0

    @Test
    fun `an archive is trained once, then reused while nothing it depends on changes`() {
        val java = fakeJava()
        val rt = runtime()
        assertTrue(ensure(java, rt))
        assertEquals(1, runCount(), "the first build trains")
        assertTrue(ensure(java, rt))
        assertTrue(ensure(java, rt))
        assertEquals(1, runCount(), "later builds with the same runtime and JVM reuse the archive")
    }

    @Test
    fun `a changed runtime, JVM or archive trains again`() {
        val java = fakeJava()
        val rt = runtime()
        assertTrue(ensure(java, rt))
        assertEquals(1, runCount())

        // Another runtime jar: another size (and time).
        val rt2 = runtime("runtime-2, longer")
        assertTrue(ensure(java, rt2))
        assertEquals(2, runCount(), "a different runtime jar needs its own archive")

        // Another JVM.
        assertTrue(ensure(fakeJava("other"), rt2))
        assertEquals(3, runCount(), "an archive is only valid for the JVM that wrote it")

        // The archive itself replaced or removed.
        jsa.writeText("something else entirely")
        assertTrue(ensure(fakeJava("other"), rt2))
        assertEquals(4, runCount(), "an archive that is not the one written is trained again")
        jsa.delete()
        assertTrue(ensure(fakeJava("other"), rt2))
        assertEquals(5, runCount(), "a missing archive is trained again")
        assertTrue(jsa.isFile)
    }

    @Test
    fun `the runtime copy is refreshed only when the runtime jar is different`() {
        val src = File(dir, "toolchain/lib/mezze-runtime.jar").apply { parentFile.mkdirs(); writeText("v1") }
        val dest = File(root, ".build/lib/mezze-runtime.jar")
        CdsArchive.stageRuntime(src, dest)
        assertEquals("v1", dest.readText())
        // A copy is written beside and moved over: another file. Same file = not copied.
        val stat = CheckReplay.Stat.of(dest.toPath())
        CdsArchive.stageRuntime(src, dest)
        assertEquals(stat, CheckReplay.Stat.of(dest.toPath()), "an unchanged runtime is not copied again")

        src.writeText("v2, a new toolchain")
        CdsArchive.stageRuntime(src, dest)
        assertEquals("v2, a new toolchain", dest.readText(), "a new runtime replaces the copy")
    }

    @Test
    fun `the launcher puts the runtime copy first, then the app jar`() {
        val line = BuildCommand.unixLaunchLine(emptyList(), CdsArchive.RUNTIME_PATH)
        assertTrue(line.contains("-cp \"\$DIR/lib/mezze-runtime.jar:\$JAR\""), line)
        assertTrue(line.contains(BuildCommand.APP_MAIN_CLASS), line)
        val win = BuildCommand.windowsLaunchLine(emptyList(), CdsArchive.RUNTIME_PATH)
        assertTrue(win.contains("-cp \"%DIR%lib\\mezze-runtime.jar;%JAR%\""), win)
        // Without an archive the plain form stays.
        assertTrue(BuildCommand.unixLaunchLine(emptyList(), null).contains("-jar \"\$JAR\""))
    }
}
