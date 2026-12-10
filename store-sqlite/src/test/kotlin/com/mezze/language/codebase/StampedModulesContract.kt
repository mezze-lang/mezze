package com.mezze.language.codebase

import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.store.MezzeStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A module as last stamped is kept as a record, a tree and the impls it declares,
 * the last two read apart under the key the record names; a newer one replaces
 * it, and a new compiler wipes it.
 */
abstract class StampedModulesContract {

    abstract fun open(): MezzeStore

    private lateinit var store: MezzeStore

    @BeforeEach fun setUp() { store = open() }
    @AfterEach fun tearDown() { store.close() }

    private val record = ByteArray(300) { (it % 7).toByte() }
    private val tree = ByteArray(5000) { (it % 13).toByte() }
    private val impls = ByteArray(40) { (it % 3).toByte() }

    @Test
    fun `the record is read by module, the tree and impls under their key`() {
        store.putStampedModule("app::lib", "k1", record, tree, impls)
        assertArrayEquals(record, store.getStampRecord("app::lib"))
        assertArrayEquals(tree, store.getStampedTree("app::lib", "k1"))
        assertArrayEquals(impls, store.getStampedImpls("app::lib", "k1"))
        assertNull(store.getStampedTree("app::lib", "k2"), "another key is another tree")
        assertNull(store.getStampedImpls("app::lib", "k2"))
        assertNull(store.getStampRecord("app::other"))
    }

    @Test
    fun `a newer state gives the module its record, and the last few trees stay under their keys`() {
        store.putStampedModule("app::lib", "k1", record, tree, impls)
        store.putStampedModule("app::lib", "k2", tree, record, impls)
        // Another process stamped k2: one still reading k1's tree finds it.
        assertArrayEquals(tree, store.getStampedTree("app::lib", "k1"))
        assertArrayEquals(tree, store.getStampRecord("app::lib"))
        assertArrayEquals(record, store.getStampedTree("app::lib", "k2"))
        val n = com.mezze.language.store.CHECKED_STATES
        for (i in 3..n + 2) store.putStampedModule("app::lib", "k$i", byteArrayOf(i.toByte()), tree, impls)
        assertNull(store.getStampedTree("app::lib", "k1"), "only the newest states are kept")
        assertNull(store.getStampedImpls("app::lib", "k2"))
        assertArrayEquals(byteArrayOf((n + 2).toByte()), store.getStampRecord("app::lib"))
        assertArrayEquals(byteArrayOf((n + 2).toByte()), store.getStampRecords().getValue("app::lib"))
    }

    @Test
    fun `every record is read in one call, as the record by module reads it`() {
        val a = ByteArray(300) { (it % 5).toByte() }
        store.putStampedModule("app::a", "k1", a, tree, impls)
        store.putStampedModule("app::b", "k2", record, tree, impls)
        store.putStampedModule("app::b", "k3", tree, record, impls)
        val all = store.getStampRecords()
        assertEquals(setOf("app::a", "app::b"), all.keys)
        assertArrayEquals(a, all.getValue("app::a"))
        assertArrayEquals(tree, all.getValue("app::b"), "the newer record replaced the older")
        for ((path, bytes) in all) assertArrayEquals(store.getStampRecord(path), bytes)
        assertEquals(emptyMap<String, ByteArray>(), InMemoryMezzeStore().getStampRecords())
    }

    @Test
    fun `a new compiler wipes them`() {
        store.putStampedModule("app::lib", "k1", record, tree, impls)
        store.wipeTypecheckCaches()
        assertEquals(emptyMap<String, ByteArray>(), store.getStampRecords())
        assertNull(store.getStampRecord("app::lib"))
        assertNull(store.getStampedTree("app::lib", "k1"))
    }
}

class SQLiteStampedModulesTest : StampedModulesContract() {
    override fun open(): MezzeStore = SQLiteMezzeStore.inMemory()
}

class InMemoryStampedModulesTest : StampedModulesContract() {
    override fun open(): MezzeStore = InMemoryMezzeStore()
}

/**
 * Records are kept as written (schema 26): a garbled row comes back as it is,
 * and reading the record out of it is what refuses it — one module's record, not
 * the project's (StampRecordsTest pins that).
 */
class SQLiteStampRecordBatchCorruptRowTest {
    @org.junit.jupiter.api.io.TempDir
    lateinit var root: java.io.File

    @Test
    fun `a garbled row comes back as it is, beside every other record`() {
        val good = ByteArray(200) { (it % 11).toByte() }
        SQLiteMezzeStore.forProject(root).use { s ->
            s.putStampedModule("app::good", "k", good, ByteArray(10), ByteArray(10))
            s.putStampedModule("app::bad", "k", ByteArray(50), ByteArray(10), ByteArray(10))
        }
        java.sql.DriverManager.getConnection("jdbc:sqlite:${SQLiteMezzeStore.resolveSrcFile(root).absolutePath}").use { c ->
            c.prepareStatement("UPDATE stamped_modules SET record = ? WHERE module_path = 'app::bad'").use {
                it.setBytes(1, byteArrayOf(1, 2, 3, 4, 5)); it.executeUpdate()
            }
        }
        SQLiteMezzeStore.forProject(root).use { s ->
            val all = s.getStampRecords()
            assertEquals(setOf("app::good", "app::bad"), all.keys)
            assertArrayEquals(good, all.getValue("app::good"))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), all.getValue("app::bad"))
        }
    }
}
