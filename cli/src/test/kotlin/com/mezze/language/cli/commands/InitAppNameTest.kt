package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/** `mez init` names the app after the package, so it refuses a name Mezze.toml would — before making anything. */
class InitAppNameTest {

    @TempDir
    lateinit var dir: File

    private fun init(vararg args: String): String {
        val out = ByteArrayOutputStream()
        val was = System.out
        System.setOut(PrintStream(out, true))
        try { InitCommand().execute(args.toList(), dir) } finally { System.setOut(was) }
        return out.toString()
    }

    @Test
    fun `a name the app rule refuses is said, with one that works, and leaves no folder`() {
        val out = init("web_")
        assertTrue("Error: 'web_' can't name the app: it must end with a letter or digit" in out, out)
        assertTrue("Try: mez init web" in out, out)
        assertFalse(File(dir, "web_").exists(), "no folder is left behind")
    }

    @Test
    fun `an invalid package name leaves no folder either`() {
        val out = init("2fa")
        assertTrue("Error: invalid package name '2fa'" in out, out)
        assertFalse(File(dir, "2fa").exists(), "no folder is left behind")
    }

    @Test
    fun `a valid name makes the project, and its Mezze toml passes the app rule`() {
        init("web-api")
        val toml = File(dir, "web-api/Mezze.toml")
        assertTrue(toml.isFile)
        assertTrue("name = \"web_api\"" in toml.readText(), toml.readText())
    }
}
