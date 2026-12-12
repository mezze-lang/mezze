package com.mezze.language.cli.commands

import com.mezze.language.cli.BuildInfo
import com.mezze.language.cli.`package`.PolyglotResolver
import com.mezze.language.store.StoreSerialization
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `mez build --native`, both builds, end to end as a separate process, with
 * no real native-image run:
 *
 *  - quick copies the TOOLCHAIN's shell (a stand-in file placed where the
 *    toolchain keeps it, under the configured home) and appends the app; an
 *    unchanged build leaves the binary alone, an edit rewrites it;
 *  - full runs a stand-in `native-image` that records its arguments, so the
 *    test sees `native.options` on the command line and sees an unchanged build
 *    skip native-image.
 *
 * PATH holds the stand-in native-image first and GRAALVM_HOME is removed, so a
 * regression that reaches for native-image never starts a real build here.
 */
class NativeBuildsTest {

    @TempDir lateinit var dir: File

    private val home by lazy {
        File(dir, "home").also { h ->
            File(h, "lib").mkdirs()
            ZipOutputStream(File(h, "lib/mezze-runtime.jar").outputStream()).use { z ->
                z.putNextEntry(ZipEntry("placeholder.txt")); z.write("x".toByteArray()); z.closeEntry()
            }
        }
    }

    private val shellBytes = ByteArray(4096) { (it * 31 + 7).toByte() }

    /** A stand-in shell where this (not installed) toolchain keeps its shells. */
    private fun installShell(): File {
        val shell = File(NativeBuildPath.ToolchainShell.dir(home, BuildInfo.VERSION),
            NativeBuildPath.ToolchainShell.fileName(PolyglotResolver.Resolved.NONE, emptyList()))
        shell.parentFile.mkdirs()
        shell.writeBytes(shellBytes)
        return shell
    }

    private val fakeBin by lazy { File(dir, "fakebin").apply { mkdirs() } }
    private val niLog by lazy { File(dir, "ni-args.txt") }
    private val niRuns by lazy { File(dir, "ni-runs.txt") }

    /** A `native-image` that says it is GraalVM CE, logs its arguments and writes `-o`. */
    private fun fakeNativeImage() {
        val f = File(fakeBin, "native-image")
        f.writeText("""
            #!/usr/bin/env bash
            if [ "${'$'}1" = "--version" ]; then echo "native-image 25.0.2"; echo "GraalVM Runtime Environment GraalVM CE 25.0.2"; exit 0; fi
            printf '%s\n' "${'$'}@" > "${niLog.absolutePath}"
            echo run >> "${niRuns.absolutePath}"
            out=""; prev=""; for a in "${'$'}@"; do [ "${'$'}prev" = "-o" ] && out="${'$'}a"; prev="${'$'}a"; done
            printf 'FAKE-NATIVE-BINARY' > "${'$'}out"
        """.trimIndent() + "\n")
        f.setExecutable(true)
    }

    /** A main whose IR changes with [msg]: an edit the app's closure sees. */
    private fun say(msg: String) =
        "use std::effects::log::{println, Console}\n\nlet main = {} -> perform Console in println { msg = \"$msg\" }\n"

    private fun runs(): Int = if (niRuns.isFile) niRuns.readLines().count { it == "run" } else 0

    private fun project(appKeys: String = "", main: String = "let main = {} -> {}\n"): File {
        val root = File(dir, "proj").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/app.mz").writeText(main)
        File(root, "Mezze.toml").writeText(
            "[package]\nname = \"demo\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"demo\"\npath = \"src/app.mz\"\nentry = \"main\"\n$appKeys\n",
        )
        return root
    }

    private data class Run(val code: Int, val out: String)

    private fun mez(root: File, vararg args: String, env: Map<String, String> = emptyMap()): Run {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val pb = ProcessBuilder(listOf(java, "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
            .directory(root)
            .redirectErrorStream(true)
        for (k in listOf("MEZZE_JAVA_OPTS", "MEZZE_NATIVE_OPTS", "MEZZE_NATIVE_BUILD", "MEZZE_ENGINE_OPTS", "MEZZE_STORE_DIR",
                "MEZZE_OUT_DIR", "MEZZE_DEPS_DIR", "MEZZE_CACHE_DIR", "MEZZE_SHELL_BIN", "GRAALVM_HOME",
                "MEZZE_TIMING", "MEZZE_NATIVE_VERBOSE")) pb.environment().remove(k)
        pb.environment()["MEZZE_HOME"] = home.path
        pb.environment()["PATH"] = fakeBin.absolutePath + File.pathSeparator + (System.getenv("PATH") ?: "")
        pb.environment().putAll(env)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), "mez ${args.joinToString(" ")} did not finish:\n$out")
        return Run(p.exitValue(), out)
    }

    /** The `[fn][meta][fn len][meta len]"MEZZBIN "` footer, or null. */
    private fun footer(f: File): Pair<ByteArray, ByteArray>? {
        val b = f.readBytes()
        if (b.size < 24 || String(b, b.size - 8, 8, Charsets.US_ASCII) != "MEZZBIN ") return null
        fun u64(at: Int) = (0 until 8).fold(0L) { acc, i -> acc or ((b[at + i].toLong() and 0xff) shl (8 * i)) }
        val fnLen = u64(b.size - 24).toInt()
        val metaLen = u64(b.size - 16).toInt()
        val start = b.size - 24 - metaLen - fnLen
        return b.copyOfRange(start, start + fnLen) to b.copyOfRange(start + fnLen, start + fnLen + metaLen)
    }

    // ─── quick ───────────────────────────────────────────────────────────

    @Test fun `quick copies the toolchain's shell from the home and appends the app`() {
        installShell()
        val root = project()
        // What an older mez left in the project: a per-project shell and a binary cache.
        File(root, ".mez/shell").mkdirs(); File(root, ".mez/shell/mez-shell-0123").writeText("old")
        File(root, ".mez/native-cache").mkdirs()
        val r = mez(root, "build", "--native")
        assertEquals(0, r.code, r.out)
        val bin = File(root, ".build/demo-native")
        assertTrue(bin.isFile, r.out)
        val bytes = bin.readBytes()
        assertArrayEquals(shellBytes, bytes.copyOfRange(0, shellBytes.size), "the binary starts with the toolchain's shell")
        val tail = footer(bin)
        assertNotNull(tail, "the app is appended as a MEZZBIN footer")
        val (fn, meta) = tail!!
        assertEquals("demo", StoreSerialization.deserializeEmbeddedAppMeta(meta).appName)
        assertTrue(StoreSerialization.deserializeFunctionIRList(fn).any { it.name == "main" })
        assertFalse(File(root, ".mez/shell").exists(), "the per-project shell dir is removed")
        assertFalse(File(root, ".mez/native-cache").exists(), "the per-project binary cache is removed")
        assertEquals(0, runs(), "quick never runs native-image when the toolchain has its shell")
    }

    @Test fun `an unchanged quick build leaves the binary alone and an edit rewrites it`() {
        installShell()
        val root = project()
        assertEquals(0, mez(root, "build", "--native").code)
        val bin = File(root, ".build/demo-native")
        val first = bin.readBytes()
        val stamp = File(root, ".build/.demo-native.stamp")
        assertTrue(stamp.isFile)
        val mtime = bin.lastModified()
        Thread.sleep(1100)

        assertEquals(0, mez(root, "build", "--native").code)
        assertEquals(mtime, bin.lastModified(), "nothing changed, so the binary was not rewritten")

        File(root, "src/app.mz").writeText(say("edited"))
        val r = mez(root, "build", "--native")
        assertEquals(0, r.code, r.out)
        assertNotEquals(mtime, bin.lastModified(), "an edit rewrites the binary")
        assertFalse(first.contentEquals(bin.readBytes()), "with the new app appended")
        assertArrayEquals(shellBytes, bin.readBytes().copyOfRange(0, shellBytes.size), "on the same shell")
    }

    @Test fun `the app carries the user code its entry reaches, not every module`() {
        installShell()
        val root = project(main = """
            use std::effects::log::{println, Console}
            use lib

            let main = {} -> perform Console in do
                let a = lib::used { n = 3 }
                println { msg = "v=$(a.to_str{})" }
        """.trimIndent() + "\n")
        File(root, "src/lib.mz").writeText("""
            pub let used = { n } -> if n < 1 then 0 else used { n = n - 1 } + 1
            pub let unused = { n } -> if n < 1 then 7 else unused { n = n - 1 } * 2
        """.trimIndent() + "\n")
        val r = mez(root, "build", "--native")
        assertEquals(0, r.code, r.out)
        val names = StoreSerialization.deserializeFunctionIRList(footer(File(root, ".build/demo-native"))!!.first).map { it.name }
        assertTrue(names.containsAll(listOf("main", "used")), names.toString())
        assertFalse("unused" in names, "a function in another module nothing reaches is left out: $names")
        // The entry module's wrapper, which binds its globals before main runs;
        // without it the runtime ran main twice.
        assertTrue("__entry__" in names, names.toString())
    }

    @Test fun `a global named only in a performer's arguments is carried`() {
        // native-server-smoke runs `perform HelidonHttpServerWith { config = any_port } in …`:
        // `any_port` is reached through the performer's ARGUMENTS and nowhere
        // else. The trimmed closure once left it out, and the binary died with
        // "Global hash not found".
        installShell()
        val root = File(dir, "server").apply { mkdirs() }
        File("../fixtures/native-server-smoke").copyRecursively(root)
        val r = mez(root, "build", "--native")
        assertEquals(0, r.code, r.out)
        val names = StoreSerialization.deserializeFunctionIRList(footer(File(root, ".build/server_smoke-native"))!!.first).map { it.name }
        assertTrue("any_port" in names, names.toString())
    }

    @Test fun `a missing shell with no native-image says what is needed instead of building`() {
        // No shell under the home, and PATH's native-image is the stand-in only
        // once created — here there is none at all.
        val root = project()
        val r = mez(root, "build", "--native", env = mapOf("PATH" to "/usr/bin:/bin", "MEZZE_GRAALVM_HOME" to File(dir, "no-graal").path))
        assertNotEquals(0, r.code, r.out)
        assertFalse(File(root, ".build/demo-native").exists())
    }

    // ─── full ───────────────────────────────────────────────────────────

    @Test fun `full puts native options last on the native-image command line`() {
        fakeNativeImage()
        val root = project("native = { build = \"full\", options = [\"-H:+GenerateBuildArtifactsFile\"] }")
        val r = mez(root, "build", "--native", "--native-opt=-H:+ReportUnsupportedElementsAtRuntime",
            env = mapOf("MEZZE_NATIVE_OPTS" to "-H:+PrintClassInitialization"))
        assertEquals(0, r.code, r.out)
        assertEquals(1, runs(), r.out)
        val args = niLog.readLines()
        val i = args.indexOf("-H:+GenerateBuildArtifactsFile")
        assertTrue(i > 0, "the Mezze.toml option is on the command line: $args")
        assertEquals(listOf("-H:+GenerateBuildArtifactsFile", "-H:+PrintClassInitialization", "-H:+ReportUnsupportedElementsAtRuntime"),
            args.takeLast(3), "toml, then env, then flag — after every flag mez sets")
        assertTrue(args.indexOf("-o") < i && args.indexOf("--no-fallback") < i)
        assertEquals("FAKE-NATIVE-BINARY", File(root, ".build/demo-native").readText())
    }

    @Test fun `an unchanged full build does not run native-image again`() {
        fakeNativeImage()
        val root = project("native = { build = \"full\" }")
        assertEquals(0, mez(root, "build", "--native").code)
        assertEquals(1, runs())
        val r = mez(root, "build", "--native")
        assertEquals(0, r.code, r.out)
        assertEquals(1, runs(), "same IR, options and toolchain: up to date\n${r.out}")
        assertTrue(r.out.contains("up to date"), r.out)

        // A different option is a different binary.
        assertEquals(0, mez(root, "build", "--native", "--native-opt=-H:+PrintClassInitialization").code)
        assertEquals(2, runs())
        // So is a different app.
        File(root, "src/app.mz").writeText(say("edited"))
        assertEquals(0, mez(root, "build", "--native", "--native-opt=-H:+PrintClassInitialization").code)
        assertEquals(3, runs())
        // And a binary replaced behind mez's back is rebuilt.
        File(root, ".build/demo-native").writeText("tampered")
        assertEquals(0, mez(root, "build", "--native", "--native-opt=-H:+PrintClassInitialization").code)
        assertEquals(4, runs())
    }

    @Test fun `--native=full and MEZZE_NATIVE_BUILD select the full build, --native=quick overrides the app`() {
        fakeNativeImage()
        installShell()
        val root = project()
        val r = mez(root, "build", "--native=full")
        assertEquals(0, r.code, r.out)
        assertEquals(1, runs(), "the flag asked for a full build: ${r.out}")
        assertEquals("FAKE-NATIVE-BINARY", File(root, ".build/demo-native").readText())
        File(root, "src/app.mz").writeText(say("by env"))
        assertEquals(0, mez(root, "build", "--native", env = mapOf("MEZZE_NATIVE_BUILD" to "full")).code)
        assertEquals(2, runs(), "the env var asked for a full build")

        val full = project("native = { build = \"full\" }")
        val q = mez(full, "build", "--native=quick")
        assertEquals(0, q.code, q.out)
        assertEquals(2, runs(), "the flag beats the app's build = \"full\"")
        assertArrayEquals(shellBytes, File(full, ".build/demo-native").readBytes().copyOfRange(0, shellBytes.size))
    }

    @Test fun `the removed level spellings are errors, not aliases`() {
        fakeNativeImage()
        installShell()
        val flag = mez(project(), "build", "--native", "-O2")
        assertNotEquals(0, flag.code, flag.out)
        assertTrue(flag.out.contains("--native=full"), flag.out)
        val toml = mez(project("native = { level = 2 }"), "build", "--native")
        assertNotEquals(0, toml.code, toml.out)
        assertTrue(toml.out.contains("native.level") && toml.out.contains("build"), toml.out)
        assertEquals(0, runs(), "native-image never started")
    }

    @Test fun `G1 with a GraalVM CE native-image is refused before native-image runs`() {
        fakeNativeImage()
        val root = project("native = { build = \"full\", options = [\"--gc=G1\"] }")
        val r = mez(root, "build", "--native")
        assertNotEquals(0, r.code, r.out)
        assertTrue(r.out.contains("Oracle GraalVM"), r.out)
        assertEquals(0, runs(), "native-image never started")
    }

    // ─── unit ──────────────────────────────────────────────────────────────

    @Test fun `an installed toolchain keeps its shells in its own lib, a dev build under shells`() {
        val h = File(dir, "h")
        assertEquals(File(h, "shells/v1"), NativeBuildPath.ToolchainShell.dir(h, "v1"))
        File(h, "toolchains/v1/bin").mkdirs()
        assertEquals(File(h, "toolchains/v1/lib/shells"), NativeBuildPath.ToolchainShell.dir(h, "v1"))
    }

    @Test fun `the shell name is the platform, plus a key only for a language set`() {
        val pure = NativeBuildPath.ToolchainShell.fileName(PolyglotResolver.Resolved.NONE, emptyList())
        assertEquals("mez-shell-${NativeBuildPath.ToolchainShell.platform()}", pure.removeSuffix(".exe"))
        val py = PolyglotResolver.Resolved.NONE.copy(enablePython = true)
        val a = NativeBuildPath.ToolchainShell.fileName(py, listOf(File("/deps/python-language-25.0.3.jar")))
        val b = NativeBuildPath.ToolchainShell.fileName(py, listOf(File("/deps/python-language-25.0.4.jar")))
        assertTrue(a.startsWith(pure.removeSuffix(".exe") + "-"))
        assertNotEquals(a, b, "a different language version is a different shell")
        assertEquals(a, NativeBuildPath.ToolchainShell.fileName(py, listOf(File("/deps/python-language-25.0.3.jar"))))
    }

    @Test fun `up to date means same key and the binary as it was recorded`() {
        val out = File(dir, "bin").apply { writeText("x") }
        val k1 = NativeBuildPath.UpToDate.key { text("a"); bytes(byteArrayOf(1, 2)) }
        val k2 = NativeBuildPath.UpToDate.key { text("a"); bytes(byteArrayOf(1, 3)) }
        assertNotEquals(k1, k2)
        assertFalse(NativeBuildPath.UpToDate.isCurrent(out, k1))
        NativeBuildPath.UpToDate.record(out, k1)
        assertTrue(NativeBuildPath.UpToDate.isCurrent(out, k1))
        assertFalse(NativeBuildPath.UpToDate.isCurrent(out, k2))
        out.appendText("y")
        assertFalse(NativeBuildPath.UpToDate.isCurrent(out, k1), "a changed binary is not current")
        NativeBuildPath.UpToDate.record(out, k1)
        NativeBuildPath.UpToDate.forget(out)
        assertFalse(NativeBuildPath.UpToDate.isCurrent(out, k1))
    }

    @Test fun `on macOS the appended binary is re-signed ad hoc, and nothing strips it`() {
        val bin = File(dir, "app").apply { writeBytes(shellBytes) }
        val mac = NativeBuildPath.AfterAppend.commands(bin, "Mac OS X")
        assertEquals(listOf(listOf("codesign", "--force", "-s", "-", bin.absolutePath)), mac)
        assertTrue(NativeBuildPath.AfterAppend.commands(bin, "Linux").isEmpty(), "Linux needs no signature")
        assertTrue(NativeBuildPath.AfterAppend.commands(bin, "Windows 11").isEmpty())
        assertFalse((mac.flatten()).any { "strip" in it }, "nothing rewrites the binary after the append: $mac")

        // The darwin step is really issued: here, with no codesign on PATH, it fails
        // loudly instead of leaving a binary macOS would kill at launch.
        org.junit.jupiter.api.Assumptions.assumeTrue(
            System.getenv("PATH").orEmpty().split(File.pathSeparator).none { File(it, "codesign").canExecute() },
            "a real codesign is on PATH",
        )
        val e = org.junit.jupiter.api.assertThrows<com.mezze.language.cli.MezzeCliError> {
            NativeBuildPath.AfterAppend.apply(bin, "Mac OS X")
        }
        assertTrue("codesign" in e.message, e.message)
        NativeBuildPath.AfterAppend.apply(bin, "Linux")   // a no-op
        assertArrayEquals(shellBytes, bin.readBytes(), "untouched off macOS")
    }
}
