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
 * B-26: a stdlib function whose record parameter is only field-read — `http::is_success { resp }`
 * reads `resp.status` — was split into scalars by the closed-world ParamScalarizer (roots known in
 * `mez build` / `mez dev`), and a call passing a literal record was rewritten to pass the fields.
 * But the runtime runs the PRECOMPILED stdlib body for that hash, which still reads a record:
 * "Expected record for field 'status', got: Long". A user-written twin was fine — only a function
 * the runtime takes from the stdlib snapshot breaks. Found by the generated `bench/cases/httpops`
 * (13 of 47 kernels), 2026-12-21.
 */
class BuiltAppStdlibRecordParamTest {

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
    fun `stdlib functions taking a literal record argument run in a built app`() {
        write("Mezze.toml", """
            [package]
            name = "recp"
            version = "0.1.0"

            [[app]]
            name = "recp"
            path = "src/app.mz"
            entry = "main"
        """)
        write("src/app.mz", """
            use std::collections::map
            use std::collections::bytes
            use std::str
            use std::effects::http
            use std::effects::log::{ println, Console }

            let main = {} -> perform Console in do
              let ok = http::is_success { resp = { status = 200, headers = map::empty {}, body = bytes::empty {}, url = "u", chunks = None } }
              let nested = http::is_client_error { resp = http::response_status { code = 404, body = "x" } }
              let hdr = http::request_header { req = http::with_header { req = http::request { url = "/x" }, k = "A", v = "b" }, name = "a" }
              println { msg = str::concat { l = "ok=", r = if ok && nested then "yes" else "no" } }
              println { msg = str::concat { l = "hdr=", r = match hdr is
                Some { val } -> val
                None -> "none" } }
        """)
        val rt = project.resolve(".home/lib/mezze-runtime.jar").also { it.parent.createDirectories() }
        java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
        val cp = System.getProperty("java.class.path")
        val (rc, built) = run(listOf(java(), "-cp", cp, "com.mezze.language.cli.MainKt", "build"))
        assertEquals(0, rc, "the app did not build:\n$built")
        val jar = project.resolve(".build/recp.jar").toString()
        val (appRc, output) = run(listOf(java(), "-cp", jar + java.io.File.pathSeparator + cp, "com.mezze.interpreter.standalone.MezzeAppMain"))
        assertEquals(0, appRc, "the app did not run:\n$output")
        assertTrue("ok=yes" in output, output)
        assertTrue("hdr=b" in output, output)
    }
}
