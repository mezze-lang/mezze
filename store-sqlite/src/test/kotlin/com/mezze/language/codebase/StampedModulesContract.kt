package com.mezze.language.codebase

import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.store.MezzeStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
    fun `keeping a newer one replaces the older`() {
        store.putStampedModule("app::lib", "k1", record, tree, impls)
        store.putStampedModule("app::lib", "k2", tree, record, impls)
        assertNull(store.getStampedTree("app::lib", "k1"))
        assertArrayEquals(tree, store.getStampRecord("app::lib"))
        assertArrayEquals(record, store.getStampedTree("app::lib", "k2"))
    }

    @Test
    fun `a new compiler wipes them`() {
        store.putStampedModule("app::lib", "k1", record, tree, impls)
        store.wipeTypecheckCaches()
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
