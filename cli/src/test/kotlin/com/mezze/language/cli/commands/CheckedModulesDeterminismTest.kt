package com.mezze.language.cli.commands

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.TimeUnit

/**
 * Checking the same sources twice keeps the same bytes: every `checked_modules`
 * row a cold `mez check` writes is byte-identical to the one the next cold check
 * of the same project writes, each in a JVM of its own.
 *
 * They were not: type variable ids and names come from counters, and the
 * check's counters were also advanced by work racing it — the warm-up check
 * (CheckWarmup) on another thread, and the stdlib's and the built-in abilities'
 * one-time set-up, which ran on whichever thread got there first. A module's
 * variables were numbered by how far that race had got.
 */
class CheckedModulesDeterminismTest {

    @TempDir lateinit var dir: File

    private fun project(): File {
        val root = File(dir, "p").apply { mkdirs() }
        File(root, "Mezze.toml").writeText(
            "[package]\nname = \"p\"\nversion = \"0.1.0\"\n\n[[app]]\nname = \"p\"\npath = \"src/app.mz\"\nentry = \"main\"\n",
        )
        File(root, "src").mkdirs()
        File(root, "src/shapes.mz").writeText(
            """
            |pub type Shape = | Circle { r: Int }, Rect { w: Int, h: Int } |
            |
            |pub let area = { s: Shape } -> match s is
            |  Circle { r } -> r * r * 3
            |  Rect { w, h } -> w * h
            |
            |pub let point = { x = 1, y = 2, label = "p" }
            |""".trimMargin(),
        )
        File(root, "src/app.mz").writeText(
            """
            |use std::effects::log::{ println, Console }
            |use std::int
            |use shapes::{ area, Shape, point }
            |
            |let main = {} -> perform Console in println { msg = "$(int::to_str { n = area { s = Circle { r = 2 } } }) $(point.label)" }
            |""".trimMargin(),
        )
        return root
    }

    private fun check(root: File) {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val pb = ProcessBuilder(listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "check"))
            .directory(root).redirectErrorStream(true)
        for (k in listOf("MEZZE_JAVA_OPTS", "MEZZE_STORE_DIR", "MEZZE_OUT_DIR", "MEZZE_DEPS_DIR", "MEZZE_CACHE_DIR")) pb.environment().remove(k)
        pb.environment()["MEZZE_HOME"] = File(dir, "home").path
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(5, TimeUnit.MINUTES), out)
        assertEquals(0, p.exitValue(), out)
    }

    /** Every checked_modules row: module path and key, to its interface and body bytes (hex, so a difference prints). */
    private fun rows(root: File): Map<String, Pair<String, String>> {
        Class.forName("org.sqlite.JDBC")
        val db = File(root, ".mez/store/src.sqlite")
        assertTrue(db.isFile, "no store at $db")
        return DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { c ->
            c.createStatement().executeQuery("SELECT module_path, key, interface, body FROM checked_modules ORDER BY module_path, key").use { rs ->
                buildMap {
                    while (rs.next()) put("${rs.getString(1)} ${rs.getString(2)}",
                        rs.getBytes(3).toHex() to rs.getBytes(4).toHex())
                }
            }
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    @Test
    fun `cold checks of the same project keep byte-identical checked modules`() {
        val root = project()
        // Measured before the fix: about one check in two lost the race. Five, all alike.
        var first: Map<String, Pair<String, String>>? = null
        repeat(5) { run ->
            File(root, ".mez").deleteRecursively()
            check(root)
            val now = rows(root)
            assertTrue(now.isNotEmpty(), "the check kept no modules")
            val want = first ?: now.also { first = it }
            assertEquals(want.keys, now.keys)
            for ((k, v) in want) {
                assertEquals(v.first, now.getValue(k).first, "check ${run + 1}: the interface kept for $k differs from the first check's")
                assertEquals(v.second, now.getValue(k).second, "check ${run + 1}: the body kept for $k differs from the first check's")
            }
        }
    }
}
