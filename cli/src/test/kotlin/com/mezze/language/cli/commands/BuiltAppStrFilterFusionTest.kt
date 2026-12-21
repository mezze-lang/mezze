package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * B-25: `seq::size { xs = http::segments { … } }` died in every BUILT app with
 * `UnsupportedSpecializationException: FusedLongPipeline … [String …]`. The precompiled stdlib
 * lowers `segments`' `{ x } -> x != ""` to an inline NEQ against a Str literal; the predicate
 * classifier took that comparison as an Int one and FusedLongPipeline got `""` for its long
 * `filterCmpRhs`. Only the precompiled stdlib lowers it that way — the interpreter harness compiles
 * the stdlib from source, where the predicate is a native call, so NonLongPredicateFusionTest
 * passes with or without the fix. Hence a built app, run from its jar (as BuiltAppDerivedArbitraryTest).
 * Found by the generated `bench/cases/httpops`, 2026-12-21.
 */
class BuiltAppStrFilterFusionTest {

    @TempDir
    lateinit var project: Path

    private fun write(path: String, text: String) {
        project.resolve(path).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n")
    }

    private fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(cmd: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(cmd)
            .directory(project.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = project.resolve(".home").toString() }
            .start()
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "did not finish: $cmd")
        return process.exitValue() to output
    }

    @Test
    fun `http segments inside a caller's chain counts right in a built app`() {
        write("Mezze.toml", """
            [package]
            name = "segs"
            version = "0.1.0"

            [[app]]
            name = "segs"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/app.mz", """
            use std::collections::seq
            use std::str
            use std::effects::http
            use std::effects::log::{ println, Console }

            let main = {} -> perform Console in
              println { msg = str::concat { l = "segments=", r = (seq::size { xs = http::segments { path = "/users/7/posts" } }).to_str {} } }
        """)
        val rt = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
        val cp = System.getProperty("java.class.path")
        val (rc, built) = run(listOf(java(), "-cp", cp, "com.mezze.language.cli.MainKt", "build"))
        assertEquals(0, rc, "the app did not build:\n$built")
        val jar = project.resolve(".build/segs.jar").toString()
        val (appRc, output) = run(listOf(java(), "-cp", jar + java.io.File.pathSeparator + cp, "com.mezze.interpreter.standalone.MezzeAppMain"))
        assertEquals(0, appRc, "the app did not run:\n$output")
        assertTrue("segments=3" in output, output)
    }
}
