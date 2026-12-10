package com.mezze.language.codebase

import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.store.MezzeStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A module as last checked is kept in two parts, read apart, under the key of
 * what it was checked from; a newer one replaces it, and a new compiler wipes it.
 */
abstract class CheckedModulesContract {

    abstract fun open(): MezzeStore

    private lateinit var store: MezzeStore

    @BeforeEach fun setUp() { store = open() }
    @AfterEach fun tearDown() { store.close() }

    private val iface = ByteArray(300) { (it % 7).toByte() }
    private val body = ByteArray(5000) { (it % 13).toByte() }

    @Test
    fun `interface and body are read back apart, under their key`() {
        store.putCheckedModule("app::lib", "k1", iface, body)
        assertArrayEquals(iface, store.getCheckedInterface("app::lib", "k1"))
        assertArrayEquals(body, store.getCheckedBody("app::lib", "k1"))
        assertNull(store.getCheckedInterface("app::lib", "k2"), "another key is another module state")
        assertNull(store.getCheckedBody("app::other", "k1"))
    }

    @Test
    fun `a newer state is read under its key, beside the last few older ones`() {
        store.putCheckedModule("app::lib", "k1", iface, body)
        store.putCheckedModule("app::lib", "k2", body, iface)
        // Another process kept k2; one that read k1's interface still reads k1's body.
        assertArrayEquals(body, store.getCheckedBody("app::lib", "k1"))
        assertArrayEquals(body, store.getCheckedInterface("app::lib", "k2"))
        assertArrayEquals(iface, store.getCheckedBody("app::lib", "k2"))
    }

    @Test
    fun `only the newest states of a module are kept`() {
        val n = com.mezze.language.store.CHECKED_STATES
        for (i in 0..n) store.putCheckedModule("app::lib", "k$i", iface, byteArrayOf(i.toByte()))
        assertNull(store.getCheckedInterface("app::lib", "k0"), "the oldest state went")
        assertNull(store.getCheckedBody("app::lib", "k0"))
        for (i in 1..n) assertArrayEquals(byteArrayOf(i.toByte()), store.getCheckedBody("app::lib", "k$i"))
        // Keeping an older key again makes it the newest: the next one drops k2, not it.
        store.putCheckedModule("app::lib", "k1", iface, byteArrayOf(9))
        store.putCheckedModule("app::lib", "k$n" + "x", iface, byteArrayOf(8))
        assertArrayEquals(byteArrayOf(9), store.getCheckedBody("app::lib", "k1"))
        assertNull(store.getCheckedBody("app::lib", "k2"))
        assertNull(store.getCheckedBody("app::other", "k1"))
    }

    @Test
    fun `a new compiler wipes them`() {
        store.putCheckedModule("app::lib", "k1", iface, body)
        store.wipeTypecheckCaches()
        assertNull(store.getCheckedInterface("app::lib", "k1"))
    }
}

class SQLiteCheckedModulesTest : CheckedModulesContract() {
    override fun open(): MezzeStore = SQLiteMezzeStore.inMemory()
}

class InMemoryCheckedModulesTest : CheckedModulesContract() {
    override fun open(): MezzeStore = InMemoryMezzeStore()
}
