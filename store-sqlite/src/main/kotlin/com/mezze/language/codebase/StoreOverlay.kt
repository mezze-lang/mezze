package com.mezze.language.codebase

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.Statement

/**
 * A project store worked on in memory over its file, read as the run asks and
 * written back by the row.
 *
 * The connection's own database is in memory, with the project's file attached
 * as `disk`. Nothing is read in at open. A table is copied in from the file the
 * first time a statement names it — except the per-module tables
 * ([READ_THROUGH]), whose rows are looked up in the file one at a time and never
 * copied. Every row the run inserts, replaces or deletes is noted by key (temp
 * triggers); on close those rows, and only those, are written to the file in one
 * transaction. A virtual (text) table or one without a key is written whole, and
 * only if the run wrote to it.
 *
 * One transaction: a run killed while writing leaves the file as the run before
 * left it, and costs a recheck. Rows are keyed by content, so another process's
 * rows in between are only ever added to, never overwritten wholesale.
 */
internal class StoreOverlay(val raw: Connection) {

    private class Table(
        val name: String,
        val virtual: Boolean,
        val cols: List<String>,
        val pk: List<String>,
        val parents: List<String>,
    ) {
        val q = "\"$name\""
        val colList = cols.joinToString(", ") { "\"$it\"" }
        val pkList = pk.joinToString(", ") { "\"$it\"" }
        val chg = "temp.\"ovl_chg_$name\""
        /** The same, as a trigger body must name it: unqualified. */
        val chgInTrigger = "\"ovl_chg_$name\""
        val keyed get() = !virtual && pk.isNotEmpty()
    }

    private val tables = LinkedHashMap<String, Table>()

    /** Tables copied in from the file (or, for [READ_THROUGH], no longer read through). */
    private val loaded = HashSet<String>()

    /** Virtual tables a statement wrote to: written back whole. */
    private val dirtyWhole = HashSet<String>()

    @Volatile private var ready = false

    /** Whether [table] is still read through to the file row by row. */
    fun readsThrough(table: String): Boolean = table !in loaded

    /** The connection the store works through: [raw], with each statement's tables copied in first. */
    fun connection(): Connection = proxy(Connection::class.java, raw) { method, args ->
        when (method.name) {
            "prepareStatement", "prepareCall" -> (args?.firstOrNull() as? String)?.let { beforeSql(it) }
            "createStatement" -> return@proxy proxy(Statement::class.java, method.invoke(raw, *(args ?: emptyArray())) as Statement) { m, a ->
                if (m.name.startsWith("execute") || m.name == "addBatch") (a?.firstOrNull() as? String)?.let { beforeSql(it) }
                NEXT
            }
        }
        NEXT
    }

    /** Lay the change log over every table of the (empty, schema'd) in-memory database. Call once, with `disk` attached. */
    fun start() {
        val names = ArrayList<Pair<String, Boolean>>()
        raw.createStatement().use { s ->
            s.executeQuery("SELECT name, COALESCE(sql, '') FROM main.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").use { rs ->
                while (rs.next()) names += rs.getString(1) to rs.getString(2).startsWith("CREATE VIRTUAL TABLE")
            }
        }
        val virtuals = names.filter { it.second }.map { it.first }
        for ((name, virtual) in names) {
            if (virtuals.any { v -> name.startsWith("${v}_") }) continue // a text index's own storage
            val cols = ArrayList<String>(); val pk = ArrayList<Pair<Int, String>>(); val parents = ArrayList<String>()
            raw.createStatement().use { s ->
                s.executeQuery("PRAGMA main.table_info(\"$name\")").use { rs ->
                    while (rs.next()) { cols += rs.getString("name"); rs.getInt("pk").let { if (it > 0) pk += it to rs.getString("name") } }
                }
                if (!virtual) s.executeQuery("PRAGMA main.foreign_key_list(\"$name\")").use { rs ->
                    while (rs.next()) rs.getString("table").takeIf { it != name }?.let { parents += it }
                }
            }
            tables[name] = Table(name, virtual, cols, pk.sortedBy { it.first }.map { it.second }, parents.distinct())
        }
        raw.createStatement().use { s ->
            s.executeUpdate("CREATE TEMP TABLE ovl_on (v INTEGER NOT NULL)")
            s.executeUpdate("INSERT INTO temp.ovl_on VALUES (1)")
            for (t in tables.values) {
                if (t.virtual) continue
                val logCols = if (t.keyed) t.pkList else "\"d\""
                s.executeUpdate("CREATE TEMP TABLE \"ovl_chg_${t.name}\" ($logCols, PRIMARY KEY ($logCols))")
                fun row(ref: String) = if (t.keyed) t.pk.joinToString(", ") { "$ref.\"$it\"" } else "1"
                val on = "WHEN (SELECT v FROM temp.ovl_on)"
                s.executeUpdate("CREATE TEMP TRIGGER \"ovl_i_${t.name}\" AFTER INSERT ON main.${t.q} $on BEGIN INSERT OR IGNORE INTO ${t.chgInTrigger} VALUES (${row("NEW")}); END")
                s.executeUpdate("CREATE TEMP TRIGGER \"ovl_u_${t.name}\" AFTER UPDATE ON main.${t.q} $on BEGIN INSERT OR IGNORE INTO ${t.chgInTrigger} VALUES (${row("OLD")}); INSERT OR IGNORE INTO ${t.chgInTrigger} VALUES (${row("NEW")}); END")
                s.executeUpdate("CREATE TEMP TRIGGER \"ovl_d_${t.name}\" AFTER DELETE ON main.${t.q} $on BEGIN INSERT OR IGNORE INTO ${t.chgInTrigger} VALUES (${row("OLD")}); END")
            }
        }
        ready = true
    }

    /** Copy in every table a statement names (unqualified or `main.`) that is not in yet; note writes to virtual tables. */
    @Synchronized
    private fun beforeSql(sql: String) {
        if (!ready) return
        for (m in IDENT.findAll(sql)) {
            val schema = m.groupValues[1]
            if (schema.isNotEmpty() && !schema.equals("main", ignoreCase = true)) continue
            val name = m.groupValues[2]
            val t = tables[name] ?: continue
            load(name)
            if (t.virtual && WRITE.containsMatchIn(sql)) dirtyWhole += name
        }
    }

    /** Copy every table in: a statement is about to work on all of them (a wipe). */
    @Synchronized
    fun loadAll() {
        for (name in tables.keys) load(name)
    }

    private fun load(name: String) {
        if (!loaded.add(name)) return
        val t = tables[name] ?: return
        for (p in t.parents) load(p)
        raw.createStatement().use { s ->
            s.executeUpdate("UPDATE temp.ovl_on SET v = 0")
            try {
                // OR IGNORE: a row this run already wrote is newer than the file's. A text
                // index takes no conflict clause; nothing was written to it before this.
                val or = if (t.virtual) "" else "OR IGNORE "
                s.executeUpdate("INSERT ${or}INTO main.${t.q} (${t.colList}) SELECT ${t.colList} FROM disk.${t.q}")
            } finally {
                s.executeUpdate("UPDATE temp.ovl_on SET v = 1")
            }
        }
    }

    /** Whether the run changed anything the file does not have. */
    @Synchronized
    fun changed(): Boolean {
        if (dirtyWhole.isNotEmpty()) return true
        raw.createStatement().use { s ->
            for (t in tables.values) {
                if (t.virtual) continue
                if (s.executeQuery("SELECT EXISTS (SELECT 1 FROM ${t.chg})").use { it.next(); it.getInt(1) } == 1) return true
            }
        }
        return false
    }

    /**
     * Write what the run changed to the file, in one transaction: rows the run
     * deleted are deleted, rows it wrote are written; a table without a key, or
     * a virtual one, is written whole. Parents before children, so the file's
     * foreign keys hold throughout.
     */
    @Synchronized
    fun writeBack(beforeCommit: (() -> Unit)?) {
        if (!changed()) return
        val order = ArrayList<Table>()
        val seen = HashSet<String>()
        fun visit(t: Table) { if (!seen.add(t.name)) return; t.parents.mapNotNull { tables[it] }.forEach { visit(it) }; order += t }
        tables.values.forEach { visit(it) }

        raw.autoCommit = false
        try {
            raw.createStatement().use { s ->
                for (t in order.asReversed()) {
                    if (t.keyed) {
                        if (!hasChanges(s, t)) continue
                        s.executeUpdate(
                            "DELETE FROM disk.${t.q} WHERE (${t.pkList}) IN (SELECT ${t.pkList} FROM ${t.chg}) " +
                                "AND (${t.pkList}) NOT IN (SELECT ${t.pkList} FROM main.${t.q})"
                        )
                    } else if (wholeDirty(s, t)) {
                        s.executeUpdate("DELETE FROM disk.${t.q}")
                    }
                }
                for (t in order) {
                    if (t.keyed) {
                        if (!hasChanges(s, t)) continue
                        s.executeUpdate(
                            "INSERT OR REPLACE INTO disk.${t.q} (${t.colList}) SELECT ${t.colList} FROM main.${t.q} " +
                                "WHERE (${t.pkList}) IN (SELECT ${t.pkList} FROM ${t.chg})"
                        )
                    } else if (wholeDirty(s, t)) {
                        s.executeUpdate("INSERT INTO disk.${t.q} (${t.colList}) SELECT ${t.colList} FROM main.${t.q}")
                    }
                }
            }
            beforeCommit?.invoke()
            raw.commit()
        } catch (e: Exception) {
            runCatching { raw.rollback() }
            throw e
        } finally {
            runCatching { raw.autoCommit = true }
        }
    }

    private fun hasChanges(s: Statement, t: Table) =
        s.executeQuery("SELECT EXISTS (SELECT 1 FROM ${t.chg})").use { it.next(); it.getInt(1) == 1 }

    private fun wholeDirty(s: Statement, t: Table) = if (t.virtual) t.name in dirtyWhole else hasChanges(s, t)

    companion object {
        /** Per-module tables: looked up in the file row by row, never copied in (see the store's getters). */
        val READ_THROUGH = setOf("checked_modules", "stamped_modules")

        private val IDENT = Regex("""(?:"?(\w+)"?\s*\.\s*)?"?\b(\w+)\b"?""")
        private val WRITE = Regex("""(?i)\b(INSERT|UPDATE|DELETE|REPLACE)\b""")

        /** Marker: let the call through to the delegate. */
        private val NEXT = Any()

        @Suppress("UNCHECKED_CAST")
        private fun <T> proxy(type: Class<T>, target: T, before: (java.lang.reflect.Method, Array<Any?>?) -> Any?): T =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type), InvocationHandler { _, method, args ->
                val r = before(method, args)
                if (r !== NEXT) return@InvocationHandler r
                try {
                    method.invoke(target, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }) as T

    }
}
