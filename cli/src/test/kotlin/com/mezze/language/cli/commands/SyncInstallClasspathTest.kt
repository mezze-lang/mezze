package com.mezze.language.cli.commands

import com.mezze.language.cli.`package`.LauncherSpec
import com.mezze.language.cli.`package`.LockedNode
import com.mezze.language.cli.`package`.MezzeLock
import com.mezze.language.cli.`package`.writeLockFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An install template's `{launcher.<name>}` runs with the jars of the graph THIS sync
 * resolved, not of the Mezze.lock on disk — and is ONE launcher file over the
 * merged jar of those jars, not a `java -cp …` command line.
 *
 * The provider installs run before sync writes Mezze.lock, and the classpath
 * was read from that file. On a fresh project (a clone of
 * `examples/polyglot_numpy`) there was no file yet, so the classpath held only
 * the runtime jar and the first `mez sync` failed with
 *
 *     Error: Could not find or load main class com.oracle.graal.python.shell.GraalPythonMain
 *
 * while a second `mez sync` worked. A re-pinned provider read the OLD lock's
 * jars the same way.
 */
class SyncInstallClasspathTest {

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun zip(entries: Map<String, String>): ByteArray = ByteArrayOutputStream().also { bos ->
        ZipOutputStream(bos).use { z ->
            for ((n, body) in entries) { z.putNextEntry(ZipEntry(n)); z.write(body.toByteArray()); z.closeEntry() }
        }
    }.toByteArray()

    /** A store jar `<store>/jars/<sha>/<name>` holding [entries]; its sha. */
    private fun storeJar(store: File, name: String, entries: Map<String, String>): String {
        val content = zip(entries)
        val sha = hex(MessageDigest.getInstance("SHA-256").digest(content))
        File(store, "jars/$sha/$name").apply { parentFile.mkdirs(); writeBytes(content) }
        return sha
    }

    private fun runtimeJar(root: File) = File(root, "mezze-runtime.jar").apply { writeBytes(zip(mapOf("Runtime.class" to "rt"))) }
    private fun java(root: File) = File(root, "jdk/bin/java").apply { parentFile.mkdirs(); writeText("") }
    private fun names(jar: File) = ZipFile(jar).use { z -> z.entries().asSequence().map { it.name }.toSet() }

    @Test
    fun `the install classpath comes from the resolved lock, with no Mezze lock on disk`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val store = File(root, "store")
        val sha = storeJar(store, "python-language.jar", mapOf(
            "com/oracle/graal/python/shell/GraalPythonMain.class" to "main",
            "com/oracle/graal/python/PythonLanguage.class" to "lang",
        ))

        val provider = File(root, "mezze-python").apply { mkdirs() }
        File(provider, "Mezze.toml").writeText(
            """
            [package]
            name = "mezze-python"
            version = "1.0.0"

            [jars]
            python_language = "https://example.com/python-language.jar#sha256:$sha"
            """.trimIndent(),
        )
        val app = File(root, "app").apply { mkdirs() }
        File(app, "Mezze.toml").writeText("[package]\nname = \"app\"\nversion = \"0.1.0\"\n")

        val resolved = MezzeLock(
            root = "app",
            packages = listOf(
                LockedNode("app", "0.1.0", source = "root", dependencies = listOf("mezze-python")),
                LockedNode("mezze-python", "1.0.0", source = "path", path = provider.canonicalPath, dependencies = emptyList()),
            ),
        )

        assertTrue(!File(app, "Mezze.lock").exists(), "a fresh project has no Mezze.lock yet")
        val bundle = assertNotNull(SyncCommand().installJarSet(app, store, resolved,
            mapOf("graalpy" to LauncherSpec(main = "com.oracle.graal.python.shell.GraalPythonMain", self = "--python.Executable={self}")),
            runtimeJar(root), java(root)))
        assertTrue("com/oracle/graal/python/PythonLanguage.class" in names(bundle.jar), "the provider's jar is in the merged jar")
        // {launcher.graalpy} is one file: the launcher over that jar, naming itself as the executable.
        val python = assertNotNull(bundle.launchers["graalpy"])
        assertEquals(File(bundle.dir, "bin/graalpy"), python)
        assertTrue(python.readText().contains("--python.Executable=${python.absolutePath}"))
        assertTrue(python.readText().contains(bundle.jar.absolutePath))
    }

    @Test
    fun `a stale Mezze lock on disk does not decide the install classpath`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val store = File(root, "store")
        val sha = storeJar(store, "new.jar", mapOf("com/example/New.class" to "new"))

        val provider = File(root, "provider").apply { mkdirs() }
        File(provider, "Mezze.toml").writeText(
            "[package]\nname = \"provider\"\nversion = \"2.0.0\"\n\n[jars]\nnew_jar = \"https://example.com/new.jar#sha256:$sha\"\n",
        )
        val app = File(root, "app").apply { mkdirs() }
        File(app, "Mezze.toml").writeText("[package]\nname = \"app\"\nversion = \"0.1.0\"\n")
        // The lock an earlier sync wrote, before the provider was added.
        writeLockFile(File(app, "Mezze.lock"), MezzeLock(
            root = "app",
            packages = listOf(LockedNode("app", "0.1.0", source = "root", dependencies = emptyList())),
        ))

        val resolved = MezzeLock(
            root = "app",
            packages = listOf(
                LockedNode("app", "0.1.0", source = "root", dependencies = listOf("provider")),
                LockedNode("provider", "2.0.0", source = "path", path = provider.canonicalPath, dependencies = emptyList()),
            ),
        )
        val bundle = assertNotNull(SyncCommand().installJarSet(app, store, resolved, emptyMap(), runtimeJar(root), java(root)))
        assertTrue("com/example/New.class" in names(bundle.jar))
    }
}
