package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * `mez build` reuses what it built before only when nothing it was built from
 * has changed — never a stale artifact.
 *
 * THE BUG: the IR cache looked only at the entry and the modules it imports
 * directly, so an edit two imports away — even into a type error — shipped the
 * old jar. And a build with nothing changed now skips the packing entirely
 * (BuildStamp), which must not outlive any change to its inputs or artifacts.
 */
class BuildStalenessTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun mez(vararg args: String, env: Map<String, String> = emptyMap()): Pair<Int, String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["MEZZE_HOME"] = project.resolve(".home").toString()
                it.environment()["MEZZE_TIMING"] = "1"
                it.environment().putAll(env)
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "mez did not finish" }
        return process.exitValue() to output
    }

    /**
     * A stand-in for `mezze-runtime.jar`, which the build clones into the app's
     * jar: what is under test is which IR the jar gets, not that it runs.
     */
    private fun runtimeJar() {
        val jar = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(Files.newOutputStream(jar)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt"))
            z.write("runtime".toByteArray())
            z.closeEntry()
        }
    }

    private fun threeModules() {
        runtimeJar()
        write("Mezze.toml", """
            [package]
            name = "stale"
            version = "0.1.0"

            [[app]]
            name = "stale"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/leaf.mz", """
            pub let base = { n: Int } -> n + 1
        """)
        write("src/mid.mz", """
            use leaf

            pub let twice = { n: Int } -> leaf::base { n = n } * 2
        """)
        write("src/app.mz", """
            use mid

            let main = {} -> do
              let x = mid::twice { n = 3 }
              {}
        """)
    }

    /** The app's IR as packed into its jar. */
    private fun packedIr(): ByteArray =
        ZipFile(project.resolve(".build/stale.jar").toFile()).use { z ->
            z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes()
        }

    private val upToDate = "build up to date"

    @Test
    fun `an edit two imports away is compiled, not served from the cache`() {
        threeModules()
        val (first, out1) = mez("build")
        assertEquals(0, first, out1)

        // `leaf` is imported only by `mid`: the entry never names it.
        write("src/leaf.mz", """
            pub let base = { n: Int } -> n + "one"
        """)
        val (second, out2) = mez("build")
        assertNotEquals(0, second, "a type error two imports away must fail the build, not ship the old jar: $out2")
    }

    @Test
    fun `a body edit two imports away changes the packed IR`() {
        threeModules()
        assertEquals(0, mez("build").first)
        val before = packedIr()

        write("src/leaf.mz", """
            pub let base = { n: Int } -> n + 2
        """)
        val (code, out) = mez("build")
        assertEquals(0, code, out)
        assertFalse(upToDate in out, "an edited source is not up to date: $out")
        assertFalse(before.contentEquals(packedIr()), "the jar must carry the edited function: $out")
    }

    @Test
    fun `nothing changed is nothing to do, and any change undoes that`() {
        threeModules()
        assertEquals(0, mez("build").first)

        val (code, out) = mez("build")
        assertEquals(0, code, out)
        assertTrue(upToDate in out, "a second build with nothing changed does nothing: $out")
        assertTrue("built" in out, "and still reports what it built: $out")

        // The artifact itself replaced: rebuilt.
        Files.write(project.resolve(".build/stale.jar"), "not a jar".toByteArray())
        val (c2, o2) = mez("build")
        assertEquals(0, c2, o2)
        assertFalse(upToDate in o2, "a jar that is not the one written is rebuilt: $o2")
        packedIr()

        // No class-data archive and no runtime copy: a build is the jar and its launchers.
        assertFalse(Files.exists(project.resolve(".build/stale.jsa")), "no CDS archive is written")
        assertFalse(Files.exists(project.resolve(".build/lib/mezze-runtime.jar")), "no runtime copy is written")
        assertFalse(Files.readString(project.resolve(".build/stale")).contains("SharedArchiveFile"), "the launcher names no archive")

        // The artifact deleted: rebuilt.
        Files.delete(project.resolve(".build/stale"))
        val (c3, o3) = mez("build")
        assertEquals(0, c3, o3)
        assertFalse(upToDate in o3, "a missing launcher is rebuilt: $o3")
        assertTrue(Files.isRegularFile(project.resolve(".build/stale")), o3)

        // A different lowering configuration: rebuilt.
        val (c4, o4) = mez("build", env = mapOf("MEZZE_DISABLE_INLINE" to "1"))
        assertEquals(0, c4, o4)
        assertFalse(upToDate in o4, "another lowering configuration is another build: $o4")

        // A new module, imported by nothing: still a different project.
        assertEquals(0, mez("build").first)
        write("src/extra.mz", """
            pub let unused = 1
        """)
        val (c5, o5) = mez("build")
        assertEquals(0, c5, o5)
        assertFalse(upToDate in o5, "a new .mz file can change what an import resolves to: $o5")

        // The manifest edited: rebuilt.
        assertTrue(upToDate in mez("build").second)
        Files.writeString(project.resolve("Mezze.toml"), Files.readString(project.resolve("Mezze.toml")) + "\n# edited\n")
        val (c6, o6) = mez("build")
        assertEquals(0, c6, o6)
        assertFalse(upToDate in o6, "an edited manifest is rebuilt: $o6")
    }
}
