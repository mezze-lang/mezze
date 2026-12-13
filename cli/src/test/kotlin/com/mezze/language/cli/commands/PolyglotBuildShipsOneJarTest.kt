package com.mezze.language.cli.commands

import com.mezze.language.cli.`package`.GraalPyJars
import com.mezze.language.cli.`package`.JarSet
import com.mezze.language.cli.`package`.LockedMaven
import com.mezze.language.cli.`package`.LockedNode
import com.mezze.language.cli.`package`.MezzeLock
import com.mezze.language.cli.`package`.writeLockFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `mez build` of a polyglot python app ships ONE dependency jar — the merged
 * jar `mez dev` and `mez sync` use — at `lib/deps.jar`, named relative to the
 * launcher, and the app runs from wherever it is copied.
 *
 * It shipped the ~22 jars the python provider resolves to one by one, truffle-api
 * and polyglot among them (which the app jar already carries, being the runtime
 * jar plus the app), and bouncycastle's signed jars.
 *
 * Runs real GraalPy; skipped where its jars were never fetched ([GraalPyJars]).
 */
class PolyglotBuildShipsOneJarTest {

    @TempDir lateinit var tmp: Path

    private fun java() = GraalPyJars.java.absolutePath

    private fun run(dir: File, cmd: List<String>, env: Map<String, String>): Pair<Int, String> {
        val p = ProcessBuilder(cmd).directory(dir).redirectErrorStream(true)
            .also { it.environment().putAll(env) }.start()
        p.outputStream.close()
        val out = com.mezze.testing.ChildOutput.within(p, 5, TimeUnit.MINUTES, "did not finish: $cmd")
        return p.exitValue() to out
    }

    private class Setup(val root: File, val project: File, val home: File, val deps: File, val env: Map<String, String>)

    /** A python app, its lock, the cached jars and a home with the runtime jar: what `mez sync` leaves. */
    private fun setup(): Setup {
        val jars = GraalPyJars.assumeAvailable()
        val root = tmp.toFile()
        // A home holding the real runtime jar (the app jar is a copy of it), and a
        // dependency cache holding the python jars where the lock says they are.
        val home = File(root, ".home").apply { File(this, "lib").mkdirs() }
        Files.copy(GraalPyJars.runtimeJar!!.toPath(), File(home, "lib/mezze-runtime.jar").toPath())
        val deps = File(root, ".deps-cache")
        val locked = GraalPyJars.entries(jars).zip(GraalPyJars.PATHS).map { (e, rel) ->
            val at = File(deps, "maven/$rel").apply { parentFile.mkdirs() }
            Files.createSymbolicLink(at.toPath(), e.jarPath.toPath())
            LockedMaven(coord = rel.substringBeforeLast('/'), resolvedFilePath = rel, sha256 = e.sha256,
                transitiveFrom = "org.graalvm.python:python-language:25.0.3", declaredBy = "mezze-python")
        }

        val project = File(root, "app").apply { File(this, "src").mkdirs() }
        File(project, "Mezze.toml").writeText(
            """
            [package]
            name = "pyapp"
            version = "0.1.0"

            [[app]]
            name = "pyapp"
            path = "src/app.mz"
            entry = "main"

            [polyglot.python]
            """.trimIndent() + "\n",
        )
        File(project, "src/app.mz").writeText(
            """
            use std::effects::log::{ println, Console }
            use std::polyglot::core::{ Polyglot, Runtime }

            let main = {} -> perform Console in do
              let r = perform Runtime in Polyglot.as_str { on = Polyglot.eval_raw { lang = "python", source = "'py' + str(6 * 7)" } }
              match r is
                Ok { val = s } -> println { msg = s }
                Err { ... } -> println { msg = "guest error" }
            """.trimIndent() + "\n",
        )
        writeLockFile(File(project, "Mezze.lock"), MezzeLock(
            root = "pyapp",
            packages = listOf(LockedNode("pyapp", "0.1.0", source = "root", dependencies = emptyList())),
            maven = locked,
        ))
        // The python provider as `mez sync` leaves it: what tells the runtime
        // how GraalPy evaluates an expression (mez itself knows nothing of it).
        File(project, ".deps/mezze/mezze_python-0.8.0").mkdirs()
        File(project, ".deps/mezze/mezze_python-0.8.0/Mezze.toml").writeText(GraalPyJars.PROVIDER_TOML)
        // What an older build left: its jars one by one.
        File(project, ".build/lib/python-language-25.0.3.jar").apply { parentFile.mkdirs(); writeText("stale") }

        val env = mapOf("MEZZE_HOME" to home.absolutePath, "MEZZE_DEPS_DIR" to deps.absolutePath)
        return Setup(root, project, home, deps, env)
    }

    @Test
    fun `a python app's build ships one merged jar and runs`() {
        val s = setup()
        val root = s.root; val project = s.project; val home = s.home; val deps = s.deps; val env = s.env
        val (rc, out) = run(project, listOf(java(), "-cp", System.getProperty("java.class.path"),
            "com.mezze.language.cli.MainKt", "build"), env)
        assertEquals(0, rc, out)

        val build = File(project, ".build")
        assertEquals(listOf(JarSet.JAR_NAME), File(build, "lib").list()!!.sorted(), "one dependency jar, nothing else")
        assertTrue(File(build, "pyapp-polyglot/python/Mezze.toml").isFile, "the provider's contract ships beside the jar")
        val launcher = File(build, "pyapp").readText()
        assertTrue(launcher.contains("-cp \"\$JAR:\$DIR/lib/${JarSet.JAR_NAME}\""), launcher)
        assertTrue(!launcher.contains(deps.absolutePath) && !launcher.contains(home.absolutePath), "no store path in a shipped launcher")

        // Copied elsewhere and run from a third directory, with the caches gone from its view.
        val shipped = File(root, "shipped")
        build.copyRecursively(shipped)
        val elsewhere = File(root, "elsewhere").apply { mkdirs() }
        // (copyRecursively keeps no exec bit; the launcher is an sh script)
        val (rc2, out2) = run(elsewhere, listOf("sh", File(shipped, "pyapp").absolutePath),
            mapOf("MEZZE_JAVA" to java(), "MEZZE_HOME" to File(root, "no-home").absolutePath))
        assertEquals(0, rc2, out2)
        assertTrue(out2.lines().contains("py42"), out2)
    }

    /**
     * native-image gets the python jars as resolved, never the merged jar: a GraalVM
     * language's jars are Java modules native-image loads by their descriptors, which
     * one merged jar cannot carry. With deps.jar the real build failed:
     * "Module descriptor for the module com.oracle.truffle.truffle_nfi was not found
     * in class-path entry: …/deps.jar".
     */
    @Test
    fun `a native build compiles the jars as resolved, not the merged one`() {
        val s = setup()
        val fakeBin = File(s.root, "fakebin").apply { mkdirs() }
        val argsLog = File(s.root, "ni-args.txt")
        File(fakeBin, "native-image").apply {
            writeText(
                "#!/usr/bin/env bash\n" +
                    "if [ \"\$1\" = \"--version\" ]; then echo \"native-image 25.0.2\"; echo \"GraalVM Runtime Environment GraalVM CE 25.0.2\"; exit 0; fi\n" +
                    "printf '%s\\n' \"\$@\" > '${argsLog.absolutePath}'\n" +
                    "out=\"\"; prev=\"\"; for a in \"\$@\"; do [ \"\$prev\" = \"-o\" ] && out=\"\$a\"; prev=\"\$a\"; done\n" +
                    "printf 'FAKE' > \"\$out\"\n",
            )
            setExecutable(true)
        }
        val env = s.env + mapOf("PATH" to fakeBin.absolutePath + File.pathSeparator + (System.getenv("PATH") ?: ""))
        val (rc, out) = run(s.project, listOf(java(), "-cp", System.getProperty("java.class.path"),
            "com.mezze.language.cli.MainKt", "build", "--native=full"), env)
        assertEquals(0, rc, out)
        val args = argsLog.readLines()
        val cp = args.getOrNull(args.indexOf("-cp") + 1) ?: args.getOrNull(args.indexOf("--class-path") + 1)
            ?: error("no classpath on the native-image command line: $args")
        val entries = cp.split(File.pathSeparator).map { File(it).name }
        assertTrue(entries.any { it.startsWith("python-language") }, "the python language jar itself: $entries")
        assertTrue(JarSet.JAR_NAME !in entries, "never the merged jar: $entries")
    }
}

