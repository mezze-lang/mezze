package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * `mez check` on fixtures/native-server-smoke, the program `just native-server-test` builds: it must type-check before a
 * native build is worth starting. It mixes a router's table holding a WebSocket handler with plain routes in one list,
 * which fe1691fd8 (handlers stored in a record carry their effects) refused as `Routes but seq expects Routes`.
 */
class NativeServerSmokeCheckTest {

    @TempDir
    lateinit var project: Path

    /** The fixture, found from wherever the test runs: the repository is above it. */
    private fun fixture(): Path {
        var dir: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (dir != null) {
            val f = dir.resolve("fixtures/native-server-smoke")
            if (Files.isRegularFile(f.resolve("Mezze.toml"))) return f
            dir = dir.parent
        }
        error("fixtures/native-server-smoke not found above ${System.getProperty("user.dir")}")
    }

    @Test
    fun `the native server smoke fixture type-checks`() {
        // A copy: a check writes its store beside the project, and the fixture stays as it is in the repository.
        val from = fixture()
        Files.walk(from).use { paths ->
            paths.filter { Files.isRegularFile(it) && !from.relativize(it).startsWith(".mez") }.forEach { p ->
                val to = project.resolve(from.relativize(p).toString())
                Files.createDirectories(to.parent)
                Files.copy(p, to)
            }
        }
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check"))
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        assertFalse("error[" in output, output)
        assertEquals(0, process.exitValue(), output)
    }
}
