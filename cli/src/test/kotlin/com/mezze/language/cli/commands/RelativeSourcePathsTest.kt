package com.mezze.language.cli.commands

import com.mezze.language.store.StoreSerialization
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * What a build keeps names source files relative to the project
 * ([com.mezze.language.parsedast.SourcePaths]), never where the project is on
 * disk: the same project built in two directories keeps the same bytes, a module
 * two apps share is the same bytes in both, and a runtime error names its file
 * as `src/….mz`.
 */
class RelativeSourcePathsTest {

    @TempDir
    lateinit var tmp: Path

    private fun java() = Path.of(System.getProperty("java.home"), "bin", "java").toString()

    private fun run(dir: Path, cmd: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(cmd)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also { it.environment()["MEZZE_HOME"] = tmp.resolve(".home").toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(5, TimeUnit.MINUTES)) { "did not finish: $cmd" }
        return process.exitValue() to output
    }

    private fun mezBuild(dir: Path, vararg args: String) {
        val (rc, out) = run(dir, listOf(java(), "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt", "build") + args)
        assertEquals(0, rc, out)
    }

    /** A stand-in for `mezze-runtime.jar`: the app's runtime is the test's class path, behind the built jar. */
    private fun runtimeJar() {
        val rt = tmp.resolve(".home/lib/mezze-runtime.jar")
        if (Files.exists(rt)) return
        Files.createDirectories(rt.parent)
        java.util.zip.ZipOutputStream(Files.newOutputStream(rt)).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("placeholder.txt")); z.write("runtime".toByteArray()); z.closeEntry()
        }
    }

    private fun write(dir: Path, files: Map<String, String>) {
        for ((name, text) in files) {
            val f = dir.resolve(name)
            Files.createDirectories(f.parent)
            Files.writeString(f, text.trimIndent() + "\n")
        }
    }

    private fun manifest(vararg apps: Pair<String, String>) = buildString {
        append("[package]\nname = \"rel\"\nversion = \"0.1.0\"\n")
        for ((name, path) in apps) append("\n[[app]]\nname = \"$name\"\npath = \"$path\"\nentry = \"main\"\n")
    }

    private fun ir(jar: File): ByteArray = ZipFile(jar).use { z -> z.getInputStream(z.getEntry("META-INF/mezze/embedded-app.cbor")).readBytes() }

    private val lib = """
        pub let scale = { n: Int } -> n * 3 + 1
        pub let div = { a: Int, b: Int } -> a / b
    """

    /** Every `blobs` row and AST cache row of each store under [dir]'s `.mez`, by store and key. */
    private fun storeRows(dir: Path): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        val stores = Files.walk(dir.resolve(".mez")).use { s -> s.filter { it.toString().endsWith(".sqlite") }.toList() }
        for (db in stores) {
            val tag = dir.resolve(".mez").relativize(db).toString()
            java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { c ->
                val tables = c.createStatement().use { st -> st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } } }
                fun rows(table: String, key: String, cols: List<String>) {
                    if (table !in tables) return
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT $key, ${cols.joinToString()} FROM $table").use { rs ->
                            while (rs.next()) for ((i, col) in cols.withIndex()) rs.getBytes(i + 2)?.let { out["$tag/$table/$col/${rs.getString(1)}"] = it }
                        }
                    }
                }
                rows("blobs", "hash", listOf("typed", "ir"))
                rows("parsed_modules", "module_path || '@' || source_hash", listOf("parsed_blob"))
                rows("typed_modules", "module_path || '@' || source_hash", listOf("typed_blob"))
                rows("ir_elements", "hex(digest)", listOf("bytes"))
            }
        }
        return out
    }

    @Test
    fun `the same project built in two directories keeps the same bytes`() {
        runtimeJar()
        val sources = mapOf(
            "src/lib.mz" to lib,
            "src/app.mz" to """
                use std::effects::log::{ Console, println }
                use lib

                pub let main = {} -> perform Console in println { msg = (lib::scale { n = 4 }).to_str {} }
            """,
        )
        val a = tmp.resolve("first/place").also { Files.createDirectories(it) }
        val b = tmp.resolve("elsewhere/entirely/other").also { Files.createDirectories(it) }
        for (d in listOf(a, b)) {
            Files.writeString(d.resolve("Mezze.toml"), manifest("rel" to "src/app.mz"))
            write(d, sources)
            mezBuild(d)
        }
        val irA = ir(a.resolve(".build/rel.jar").toFile())
        val irB = ir(b.resolve(".build/rel.jar").toFile())
        val text = String(irA, Charsets.ISO_8859_1)
        assertFalse(a.toString() in text, "the app's IR names where the project is on disk")
        assertTrue("src/lib.mz" in text && "src/app.mz" in text, "the app's IR does not name its files relative to the project")
        assertTrue(irA.contentEquals(irB), "the same project built in two directories packed different IR")

        val rowsA = storeRows(a)
        val rowsB = storeRows(b)
        assertTrue(rowsA.isNotEmpty(), "no store rows found under ${a.resolve(".mez")}")
        val shared = rowsA.keys intersect rowsB.keys
        assertTrue(shared.any { "/blobs/" in it }, "the two stores share no blobs: ${rowsA.keys.take(5)} / ${rowsB.keys.take(5)}")
        val differ = shared.filter { !rowsA.getValue(it).contentEquals(rowsB.getValue(it)) }
        assertTrue(differ.isEmpty(), "rows for the same key differ between the two directories: ${differ.take(10)}")
        for ((k, v) in rowsA) assertFalse(a.toString() in String(v, Charsets.ISO_8859_1), "store row $k names where the project is on disk")
    }

    /**
     * The standard library's functions in an app are named `std/…`, as a project's are named from
     * the project: never the temporary directory the library was unpacked into on the machine that
     * built the compiler (`/tmp/mezze-stdlib-cache/stdlib/std/int.mz`).
     */
    @Test
    fun `a standard library function in an app is named from the library`() {
        runtimeJar()
        val d = tmp.resolve("std").also { Files.createDirectories(it) }
        Files.writeString(d.resolve("Mezze.toml"), manifest("rel" to "src/app.mz"))
        write(d, mapOf("src/app.mz" to """
            use std::effects::log::{ Console, println }

            pub let main = {} -> perform Console in println { msg = [3, 1, 2].to_dbg {} }
        """))
        mezBuild(d)
        val jar = d.resolve(".build/rel.jar").toFile()
        val files = StoreSerialization.deserializeFunctionIRList(ir(jar)).map { it.sourceFile }.toSet()
        val std = files.filter { it.endsWith(".mz") && it != "src/app.mz" }
        assertTrue(std.isNotEmpty(), "the app holds no standard library function: $files")
        val wrong = std.filter { !it.startsWith("std/") }
        assertTrue(wrong.isEmpty(), "standard library functions not named std/…: ${wrong.take(5)}")
        assertFalse("mezze-stdlib-cache" in String(ir(jar), Charsets.ISO_8859_1), "the app's IR names where the library was unpacked")
    }

    @Test
    fun `a module two apps of one project share is the same bytes in both`() {
        runtimeJar()
        val d = tmp.resolve("two").also { Files.createDirectories(it) }
        Files.writeString(d.resolve("Mezze.toml"), manifest("one" to "src/one.mz", "two" to "src/two.mz"))
        write(d, mapOf(
            "src/lib.mz" to lib,
            "src/one.mz" to """
                use std::effects::log::{ Console, println }
                use lib

                pub let main = {} -> perform Console in println { msg = (lib::scale { n = 1 }).to_str {} }
            """,
            "src/two.mz" to """
                use std::effects::log::{ Console, println }
                use lib

                pub let main = {} -> perform Console in println { msg = (lib::scale { n = 2 }).to_str {} }
            """,
        ))
        // One store, two builds: each app packs the module the store holds.
        mezBuild(d, "--app", "one")
        mezBuild(d, "--app", "two")
        fun shared(app: String) = StoreSerialization.deserializeFunctionIRList(ir(d.resolve(".build/$app/$app.jar").toFile()))
            .filter { it.sourceFile == "src/lib.mz" }
            .associate { it.hash to StoreSerialization.serializeFunctionIRElement(it) }
        val one = shared("one")
        val two = shared("two")
        assertTrue(one.isNotEmpty() && two.isNotEmpty(), "the shared module is not named src/lib.mz in both apps")
        val common = one.keys intersect two.keys
        assertTrue(common.isNotEmpty())
        for (h in common) assertTrue(one.getValue(h).contentEquals(two.getValue(h)), "the shared function $h is different bytes in the two apps")
    }

    @Test
    fun `a runtime error names its file relative to the project`() {
        runtimeJar()
        val d = tmp.resolve("fails").also { Files.createDirectories(it) }
        Files.writeString(d.resolve("Mezze.toml"), manifest("fails" to "src/app.mz"))
        write(d, mapOf(
            "src/lib.mz" to lib,
            "src/app.mz" to """
                use std::effects::log::{ Console, println }
                use lib

                pub let main = {} -> perform Console in println { msg = (lib::div { a = 10, b = 0 }).to_str {} }
            """,
        ))
        mezBuild(d)
        val jar = d.resolve(".build/rel.jar").toFile()
        val (rc, out) = run(d, listOf(java(), "-cp", jar.path + File.pathSeparator + System.getProperty("java.class.path"), "com.mezze.interpreter.standalone.MezzeAppMain"))
        assertEquals(1, rc, out)
        assertTrue("Division by zero" in out, out)
        // `div` may be inlined into `main` by the whole-program passes: either file, named from the project.
        assertTrue(Regex("""--> src/(lib|app)\.mz:\d+:\d+""").containsMatchIn(out), "the error does not name its file as src/….mz:\n$out")
        assertFalse(d.toString() in out, "the error names where the project is on disk:\n$out")
    }
}
