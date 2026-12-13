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
        val output = com.mezze.testing.ChildOutput.within(process, 5, TimeUnit.MINUTES, "did not finish: $cmd")
        return process.exitValue() to output
    }

    private fun mezBuild(dir: Path, vararg args: String) {
        mez(dir, "build", *args)
    }

    /** `mez <args>` in [dir], which must succeed; its output. */
    private fun mez(dir: Path, vararg args: String): String {
        val (rc, out) = run(dir, listOf(java(), "-cp", System.getProperty("java.class.path"), "com.mezze.language.cli.MainKt") + args)
        assertEquals(0, rc, out)
        return out
    }

    /** Every TEXT or BLOB value of every table of each store under [dir]'s `.mez` holding one of [needles], as `store/table.column`. */
    private fun valuesNaming(dir: Path, vararg needles: String): List<String> {
        val out = ArrayList<String>()
        val stores = Files.walk(dir.resolve(".mez")).use { s -> s.filter { it.toString().endsWith(".sqlite") }.toList() }
        for (db in stores) java.sql.DriverManager.getConnection("jdbc:sqlite:${db.toAbsolutePath()}").use { c ->
            val tables = c.createStatement().use { st -> st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
            for (t in tables) {
                val cols = c.createStatement().use { st -> st.executeQuery("PRAGMA table_info('$t')").use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } } }
                for (col in cols) runCatching {
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT \"$col\" FROM \"$t\" WHERE typeof(\"$col\") IN ('text', 'blob')").use { rs ->
                            while (rs.next()) {
                                val v = String(rs.getBytes(1) ?: continue, Charsets.ISO_8859_1)
                                needles.firstOrNull { it in v }?.let { out.add("${db.fileName}/$t.$col names $it: ${v.take(120)}") }
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    /** The rows of the project store's index tables that name a source file, sorted. */
    private fun indexRows(dir: Path): List<String> =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${dir.resolve(".mez/store/src.sqlite").toAbsolutePath()}").use { c ->
            buildList {
                for (q in listOf(
                    "SELECT path, file_path, source_hash FROM modules",
                    "SELECT target_hash, file_path, start_line, start_col, from_hash FROM usages",
                    "SELECT name, entry_module, source_file FROM apps",
                    "SELECT module_path, file_path, source_hash FROM module_closures",
                    "SELECT module_path, kind, symbol, file_path, start_line, start_col FROM syntax_occurrences",
                )) c.createStatement().use { st ->
                    st.executeQuery(q).use { rs -> while (rs.next()) add((1..rs.metaData.columnCount).joinToString("|") { rs.getString(it) ?: "null" }) }
                }
            }.sorted()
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

    private val appUsingLib = """
        use std::effects::log::{ Console, println }
        use lib

        pub let main = {} -> perform Console in println { msg = (lib::scale { n = 4 }).to_str {} }
    """

    /**
     * The store's index tables (modules, usages, apps, module closures, occurrences) and what it keeps
     * of a check (stamp records, checked interfaces) name files as the blobs do: no value of any store
     * names where the project is or where the standard library was unpacked, and the same project
     * checked, indexed and built in two directories records the same index rows.
     */
    @Test
    fun `no store row names where the project is on disk`() {
        runtimeJar()
        val a = tmp.resolve("one/place").also { Files.createDirectories(it) }
        val b = tmp.resolve("another/place/entirely").also { Files.createDirectories(it) }
        for (d in listOf(a, b)) {
            Files.writeString(d.resolve("Mezze.toml"), manifest("rel" to "src/app.mz"))
            write(d, mapOf("src/lib.mz" to lib, "src/app.mz" to appUsingLib))
            mez(d, "check")
            mez(d, "index")
            mezBuild(d)
        }
        val named = valuesNaming(a, a.toString(), "mezze-stdlib-cache")
        assertTrue(named.isEmpty(), "store values naming where the project or the library is on disk:\n${named.take(10).joinToString("\n")}")
        val rowsA = indexRows(a)
        assertTrue(rowsA.any { "src/app.mz" in it } && rowsA.any { "src/lib.mz" in it }, "the index names no project file: $rowsA")
        assertEquals(rowsA, indexRows(b), "the same project in two directories recorded different index rows")
    }

    /**
     * A project copied to another directory keeps a store whose rows name ITS files: what the
     * editor opens (a module's file) and what `mez search --json` gives an agent to open are the
     * copy's, never the original's.
     */
    @Test
    fun `a copied project's store names the copy's files`() {
        runtimeJar()
        val first = tmp.resolve("original").also { Files.createDirectories(it) }
        Files.writeString(first.resolve("Mezze.toml"), manifest("rel" to "src/app.mz"))
        write(first, mapOf("src/lib.mz" to lib, "src/app.mz" to appUsingLib))
        mezBuild(first)
        val copy = tmp.resolve("moved/copy")
        first.toFile().copyRecursively(copy.toFile())
        mez(copy, "check")

        com.mezze.language.codebase.SQLiteMezzeStore.openProject(copy.toFile(), parseCache = false).use { store ->
            for ((module, file) in listOf("lib" to "src/lib.mz", "rel" to "src/app.mz")) {
                val name = store.getModule(module)?.filePath ?: error("no module row for $module in the copy's store")
                assertEquals(copy.resolve(file).toFile().canonicalFile, store.fileOf(name).canonicalFile, "$module's row names a file outside the copy")
            }
        }
        val search = mez(copy, "search", "--json", "scale")
        assertTrue(copy.resolve("src/lib.mz").toString() in search, "search names no file of the copy:\n$search")
        val refs = mez(copy, "search", "--refs", "--json", "scale")
        assertTrue(copy.resolve("src/app.mz").toString() in refs, "--refs names no file of the copy:\n$refs")
        for (out in listOf(search, refs)) assertFalse(first.toString() + "/" in out, "search names the original project's files:\n$out")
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
