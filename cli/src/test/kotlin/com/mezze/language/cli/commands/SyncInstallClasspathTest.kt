package com.mezze.language.cli.commands

import com.mezze.language.cli.`package`.LockedNode
import com.mezze.language.cli.`package`.MezzeLock
import com.mezze.language.cli.`package`.writeLockFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An install template's `{graalpy}` runs with the jars of the graph THIS sync
 * resolved, not of the Mezze.lock on disk.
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

    @Test
    fun `the install classpath comes from the resolved lock, with no Mezze lock on disk`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val store = File(root, "store")
        val content = "python-language".toByteArray()
        val sha = hex(MessageDigest.getInstance("SHA-256").digest(content))
        val jar = File(store, "jars/$sha/python-language.jar").apply { parentFile.mkdirs(); writeBytes(content) }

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
        assertEquals(jar.absolutePath, SyncCommand().installClasspath(app, store, resolved))
    }

    @Test
    fun `a stale Mezze lock on disk does not decide the install classpath`(@TempDir tmp: Path) {
        val root = tmp.toFile()
        val store = File(root, "store")
        val content = "new-provider".toByteArray()
        val sha = hex(MessageDigest.getInstance("SHA-256").digest(content))
        val jar = File(store, "jars/$sha/new.jar").apply { parentFile.mkdirs(); writeBytes(content) }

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
        assertEquals(jar.absolutePath, SyncCommand().installClasspath(app, store, resolved))
    }
}
