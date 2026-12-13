package com.mezze.language.codebase

import com.mezze.language.store.ModuleClosureRow
import com.mezze.language.store.OccurrenceRow
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/**
 * Every path a project store's rows record names the file as a build's blobs do
 * ([com.mezze.language.parsedast.SourcePaths]): `src/app.mz` from the project, a
 * dependency's `pkg@ver/…` — never where the project is on disk. A project copied
 * to another directory keeps a store whose rows name ITS files, resolved
 * ([com.mezze.language.store.MezzeStore.fileOf]) only where something opens one.
 */
class StorePathNamesTest {

    private val h1 = Hash("a".repeat(64))
    private val h2 = Hash("b".repeat(64))

    private fun project(dir: File): File = dir.also {
        File(it, "src").mkdirs()
        File(it, "Mezze.toml").writeText("[package]\nname = \"t\"\nversion = \"0.1.0\"\n")
        File(it, "src/app.mz").writeText("pub let main = {} -> 1\n")
    }

    /** Every TEXT value of every table in [db], as `table.column = value`. */
    private fun textValues(db: File): List<String> =
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { c ->
            val tables = c.createStatement().use { s ->
                s.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND sql NOT LIKE 'CREATE VIRTUAL%'")
                    .use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
            buildList {
                for (t in tables) {
                    val cols = c.createStatement().use { s ->
                        s.executeQuery("PRAGMA table_info('$t')").use { rs -> buildList { while (rs.next()) add(rs.getString("name")) } }
                    }
                    for (col in cols) c.createStatement().use { s ->
                        runCatching {
                            s.executeQuery("SELECT \"$col\" FROM \"$t\" WHERE typeof(\"$col\") = 'text'").use { rs ->
                                while (rs.next()) add("$t.$col = ${rs.getString(1)}")
                            }
                        }
                    }
                }
            }
        }

    /** One row in each table that records a source file, each given the file where the project is now. */
    private fun record(store: SQLiteMezzeStore, root: File) {
        val app = File(root, "src/app.mz").absolutePath
        val dep = File(root, ".deps/registry/json-0.5.1/src/parse.mz").absolutePath
        store.putModule("app", app, "sh-app")
        store.putModule("json::parse", dep, "sh-dep")
        store.putUsage(h1, app, 1, 1, 1, 5, h2, isCall = true)
        store.putApp("t", h1, "main", "app", app)
        store.putModuleClosure("app", ModuleClosureRow("c", app, "sh-app", "k", emptyList(), emptyList()))
        store.putOccurrences("app", listOf(OccurrenceRow(h1, "call", "f", app, 1, 1, 1, 2)))
    }

    @Test
    fun `no row of a project store names where the project is on disk`(@TempDir tmp: Path) {
        val root = project(tmp.resolve("first/place").toFile())
        SQLiteMezzeStore.openProject(root).use { store ->
            record(store, root)
            assertEquals("src/app.mz", store.getModule("app")?.filePath)
            assertEquals("json@0.5.1/src/parse.mz", store.getModule("json::parse")?.filePath)
            assertEquals(listOf("src/app.mz"), store.getUsages(h1).map { it.filePath })
            assertEquals("src/app.mz", store.getApp("t")?.sourceFile)
            assertEquals("src/app.mz", store.getModuleClosures()["app"]?.filePath)
            assertEquals(listOf("src/app.mz"), store.findOccurrences("call", "f").map { it.filePath })
            // Asked by the file it reads, as a caller that has it in hand does: the same row.
            assertFalse(store.isFileStale(File(root, "src/app.mz").absolutePath, "sh-app"))
            store.clearUsagesForFile(File(root, "src/app.mz").absolutePath)
            assertTrue(store.getUsages(h1).isEmpty(), "clearing a file's usages by its path missed its rows")
            store.putUsage(h1, File(root, "src/app.mz").absolutePath, 1, 1, 1, 5, h2, isCall = true)
        }
        val rows = textValues(SQLiteMezzeStore.resolveSrcFile(root))
        val absolute = rows.filter { root.absolutePath in it }
        assertTrue(absolute.isEmpty(), "rows naming where the project is on disk: $absolute")
    }

    @Test
    fun `a copied project's store names the copy's files`(@TempDir tmp: Path) {
        val first = project(tmp.resolve("first").toFile())
        SQLiteMezzeStore.openProject(first).use { record(it, first) }
        val copy = tmp.resolve("elsewhere/copy").toFile()
        first.copyRecursively(copy)
        SQLiteMezzeStore.openProject(copy).use { store ->
            val name = store.getModule("app")?.filePath ?: error("the copy's store lost the module row")
            assertEquals(File(copy, "src/app.mz").canonicalFile, store.fileOf(name).canonicalFile,
                "the copy's store names a file outside the copy")
            val usage = store.getUsages(h1).single()
            assertEquals(File(copy, "src/app.mz").canonicalFile, store.fileOf(usage.filePath).canonicalFile)
            // A dependency's file resolves under the copy's own `.deps`.
            val depFile = File(copy, ".deps/registry/json-0.5.1/src/parse.mz").also { it.parentFile.mkdirs(); it.writeText("pub let x = 1\n") }
            assertEquals(depFile.canonicalFile, store.fileOf(store.getModule("json::parse")!!.filePath!!).canonicalFile)
            // The copy's file is the one it checks against: unchanged, not stale.
            assertFalse(store.isFileStale(File(copy, "src/app.mz").absolutePath, "sh-app"))
        }
    }

    @Test
    fun `two directories record the same rows`(@TempDir tmp: Path) {
        val a = project(tmp.resolve("a").toFile())
        val b = project(tmp.resolve("b/deeper").toFile())
        for (d in listOf(a, b)) SQLiteMezzeStore.openProject(d).use { record(it, d) }
        fun rows(d: File) = textValues(SQLiteMezzeStore.resolveSrcFile(d)).filter { it.substringBefore('.') in setOf("modules", "usages", "apps", "module_closures", "syntax_occurrences") }.sorted()
        assertTrue(rows(a).isNotEmpty())
        assertEquals(rows(a), rows(b))
    }

    /**
     * A store written before rows named files (schema 33: each row held where the project
     * was) is of another schema: opened, it is laid down again — nothing of the old rows,
     * and so no pointer into wherever the project was, survives; the next check records them.
     */
    @Test
    fun `a store whose rows hold absolute paths is laid down again on open`(@TempDir tmp: Path) {
        val root = project(tmp.resolve("old").toFile())
        val elsewhere = "/somewhere/the/project/was/src/app.mz"
        SQLiteMezzeStore.openProject(root).use { it.putModule("app", "src/app.mz", "sh-app") }
        val db = SQLiteMezzeStore.resolveSrcFile(root)
        java.sql.DriverManager.getConnection("jdbc:sqlite:${db.absolutePath}").use { c ->
            c.createStatement().use { s ->
                s.executeUpdate("UPDATE modules SET file_path = '$elsewhere'")
                s.executeUpdate("INSERT INTO usages (target_hash, file_path, start_line, start_col, end_line, end_col, from_hash, is_call) VALUES ('${h1.hex}', '$elsewhere', 1, 1, 1, 2, '${h2.hex}', 0)")
                s.executeUpdate("UPDATE metadata SET value = '33' WHERE key = 'schema_version'")
            }
        }
        SQLiteMezzeStore.openProject(root).use { store ->
            assertNull(store.getModule("app"), "a row from before survived the open")
            assertTrue(store.getUsages(h1).isEmpty(), "a usage row from before survived the open")
            assertEquals(SQLiteMezzeStore.SCHEMA_VERSION.toString(), store.getMetadata("schema_version"))
            record(store, root)
        }
        val stale = textValues(db).filter { elsewhere in it || root.absolutePath in it }
        assertTrue(stale.isEmpty(), "rows naming a file by where it was: $stale")
    }
}
