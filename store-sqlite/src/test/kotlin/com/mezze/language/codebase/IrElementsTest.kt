package com.mezze.language.codebase

import com.mezze.language.store.FinalElement
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A function's encoding is kept once, by its digest, whoever names it: a lowered
 * unit (its functions as lowering left them) or a packed closure (its final IR).
 * An element is deleted only when neither names it any more.
 */
class IrElementsTest {
    private lateinit var store: SQLiteMezzeStore

    @BeforeEach fun setUp() { store = SQLiteMezzeStore.inMemory() }
    @AfterEach fun tearDown() { store.close() }

    private fun h(n: Int) = Hash("%0128x".format(n))
    private val bytes = byteArrayOf(1, 2, 3, 4)
    private val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    private val other = byteArrayOf(9, 9)
    private val otherDigest = java.security.MessageDigest.getInstance("SHA-256").digest(other)

    @Test
    fun `an element a unit still names outlives the closure that dropped it`() {
        store.putLoweredUnitElements(h(1), h(2), listOf(digest), listOf(bytes))
        store.updateFinalClosure("app", listOf(FinalElement(h(3), digest, bytes)), emptyList())
        store.updateFinalClosure("app", emptyList(), listOf(h(3)))
        assertArrayEquals(bytes, store.getLoweredUnitElements(h(1), h(2), listOf(digest)))
    }

    @Test
    fun `an element the closure still names outlives the unit that dropped it, and goes when neither names it`() {
        store.putLoweredUnitElements(h(1), h(2), listOf(digest), listOf(bytes))
        store.updateFinalClosure("app", listOf(FinalElement(h(3), digest, bytes)), emptyList())
        store.putLoweredUnitElements(h(1), h(2), listOf(otherDigest), listOf(other))
        val read = ArrayList<ByteArray>()
        store.readFinalClosure("app", withBytes = true) { read.add(it.bytes!!) }
        assertArrayEquals(bytes, read.single())
        store.updateFinalClosure("app", emptyList(), listOf(h(3)))
        assertNull(store.getLoweredUnitElements(h(9), h(2), listOf(digest)))
    }
}
