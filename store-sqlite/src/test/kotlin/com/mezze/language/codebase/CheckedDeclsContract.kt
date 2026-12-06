package com.mezze.language.codebase

import com.mezze.language.store.CheckedDecl
import com.mezze.language.store.DeclKind
import com.mezze.language.store.DeclRow
import com.mezze.language.store.EdgeKind
import com.mezze.language.store.InMemoryMezzeStore
import com.mezze.language.store.MezzeStore
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * A checked module's declarations as rows ([MezzeStore.replaceCheckedDecls]): every fact checking adds —
 * offsets, printed type, the large-type mark, exported, the binary type, DEPENDS edges — comes back as
 * put; a module checked again replaces its rows and edges and nobody else's; re-pointing moves each
 * row and edge to the identity it has now; lowering's garbage collection leaves them alone.
 */
abstract class CheckedDeclsContract {

    abstract fun open(): MezzeStore

    private lateinit var store: MezzeStore

    @BeforeEach fun setUp() { store = open() }
    @AfterEach fun tearDown() { store.close() }

    private fun h(c: Char) = Hash(c.toString().repeat(64))

    private fun row(module: String, name: String, hash: Hash, kind: DeclKind = DeclKind.LET, type: String? = "Int -> Int", large: Boolean = false, exported: Boolean = true) =
        DeclRow(module, name, kind, "src-$name", hash, 3, 1, 4, 9, "## $name", null,
            startOffset = 20, endOffset = 41, type = type, typeTooLarge = large, exported = exported)

    private fun depends(of: Hash) = store.getEdgesFrom(of).filter { it.kind == EdgeKind.DEPENDS }.map { it.toHash }.toSet()

    @Test
    fun `every fact comes back as put`() {
        val bin = byteArrayOf(1, 2, 3)
        store.replaceCheckedDecls("app::lib", listOf(
            CheckedDecl(row("app::lib", "f", h('a')), bin, listOf(h('b'), h('c'))),
            CheckedDecl(row("app::lib", "big", h('b'), type = null, large = true, exported = false), byteArrayOf(9), emptyList()),
            CheckedDecl(row("app::lib", "T", h('c'), kind = DeclKind.TYPE, type = null), null, emptyList()),
        ))
        val got = store.getDeclsForModule("app::lib").associateBy { it.declName }
        assertEquals(row("app::lib", "f", h('a')), got["f"])
        assertEquals(row("app::lib", "big", h('b'), type = null, large = true, exported = false), got["big"])
        assertEquals(row("app::lib", "T", h('c'), kind = DeclKind.TYPE, type = null), got["T"])
        assertArrayEquals(bin, store.getDeclTypeBin(h('a')))
        assertNull(store.getDeclTypeBin(h('c')), "no type, no binary type")
        assertEquals(setOf(h('b'), h('c')), depends(h('a')))
        assertEquals(row("app::lib", "f", h('a')), store.findDeclByHash(h('a')))
        assertEquals(listOf(row("app::lib", "f", h('a'))), store.findDeclsNamed("f"))
        assertEquals(emptyList<DeclRow>(), store.findDeclsNamed("fo"), "exactly the name")
    }

    @Test
    fun `a module checked again replaces its rows and edges, and only its own`() {
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f", h('a')), byteArrayOf(1), listOf(h('d')))))
        store.replaceCheckedDecls("app::other", listOf(CheckedDecl(row("app::other", "g", h('d')), null, listOf(h('a')))))
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f2", h('b')), null, listOf(h('d')))))
        assertEquals(listOf("f2"), store.getDeclsForModule("app::lib").map { it.declName })
        assertEquals(emptySet<Hash>(), depends(h('a')), "the old row's edges went with it")
        assertNull(store.getDeclTypeBin(h('a')))
        assertEquals(setOf(h('d')), depends(h('b')))
        assertEquals(listOf("g"), store.getDeclsForModule("app::other").map { it.declName })
        assertEquals(setOf(h('a')), depends(h('d')), "another module's edges are its own")
    }

    @Test
    fun `an edge into a declaration follows it when its module is checked again`() {
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f", h('a')), null, emptyList())))
        store.replaceCheckedDecls("app::user", listOf(CheckedDecl(row("app::user", "g", h('d')), null, listOf(h('a')))))
        // f's body changed: same declaration, new identity.
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f", h('b')), null, emptyList())))
        assertEquals(setOf(h('b')), depends(h('d')))
    }

    @Test
    fun `re-pointing moves rows and edges to the identities they have now`() {
        store.replaceCheckedDecls("app::lib", listOf(
            CheckedDecl(row("app::lib", "f", h('a')), byteArrayOf(7), listOf(h('b'), h('e'))),
            CheckedDecl(row("app::lib", "g", h('b')), null, emptyList()),
            CheckedDecl(row("app::lib", "impl_${h('c').hex.take(12)}", h('c'), kind = DeclKind.IMPL, type = null), null, listOf(h('a'))),
        ))
        // f moved by its symbol, the impl by the moved map, and the imported e by the moved map.
        store.repointCheckedDecls("app::lib", mapOf("let:f" to h('1'), "let:g" to h('b')), mapOf(h('c').hex to h('2').hex, h('e').hex to h('3').hex))
        val got = store.getDeclsForModule("app::lib").associateBy { it.declKind to it.hash }
        assertEquals("f", got[DeclKind.LET to h('1')]?.declName)
        assertEquals("g", got[DeclKind.LET to h('b')]?.declName)
        assertEquals("impl_${h('2').hex.take(12)}", got[DeclKind.IMPL to h('2')]?.declName)
        assertEquals(3, got.size)
        assertArrayEquals(byteArrayOf(7), store.getDeclTypeBin(h('1')))
        assertEquals(setOf(h('b'), h('3')), depends(h('1')))
        assertEquals(setOf(h('1')), depends(h('2')))
        assertTrue(depends(h('a')).isEmpty() && depends(h('c')).isEmpty(), "nothing is left under the old identities")
    }

    @Test
    fun `lowering's garbage leaves a checked declaration's edges alone`() {
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f", h('a')), null, listOf(h('b')))))
        store.addEdge(h('a'), h('c'), EdgeKind.CALLS)
        store.replaceBlobOwnership("lowered:app::lib", setOf(h('a')))
        store.replaceBlobOwnership("lowered:app::lib", emptySet())
        assertEquals(setOf(h('b')), depends(h('a')))
        assertTrue(store.getEdgesFrom(h('a')).none { it.kind == EdgeKind.CALLS }, "the lowered edge went with its blob")
    }

    @Test
    fun `a new compiler wipes them`() {
        store.replaceCheckedDecls("app::lib", listOf(CheckedDecl(row("app::lib", "f", h('a')), byteArrayOf(1), listOf(h('b')))))
        store.wipeTypecheckCaches()
        assertEquals(emptyList<DeclRow>(), store.getDeclsForModule("app::lib"))
        assertNull(store.getDeclTypeBin(h('a')))
        assertTrue(depends(h('a')).isEmpty())
    }
}

class SQLiteCheckedDeclsTest : CheckedDeclsContract() {
    override fun open(): MezzeStore = SQLiteMezzeStore.inMemory()
}

class InMemoryCheckedDeclsTest : CheckedDeclsContract() {
    override fun open(): MezzeStore = InMemoryMezzeStore()
}
