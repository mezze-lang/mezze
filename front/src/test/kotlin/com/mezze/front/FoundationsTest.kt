package com.mezze.front

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class FoundationsTest {

    @Test
    fun `a name is one symbol however it is interned`() {
        val names = Interner()
        val src = "let total = total + other".encodeToByteArray()
        val a = names.intern(src, 4, 5)
        val b = names.intern(src, 12, 5)
        val c = names.intern("total")
        assertEquals(a, b)
        assertEquals(a, c)
        assertNotEquals(a, names.intern(src, 20, 5))
        assertEquals("total", names.name(a))
        assertEquals(-1, names.find("missing"))
    }

    @Test
    fun `non-ASCII names round-trip`() {
        val names = Interner()
        val s = names.intern("größe")
        assertEquals("größe", names.name(s))
        assertEquals(s, names.intern("größe".encodeToByteArray(), 0, "größe".encodeToByteArray().size))
    }

    @Test
    fun `interning grows past its first table and pages`() {
        val names = Interner(initialCapacity = 4)
        val ids = (0 until 20_000).map { names.intern("n$it") }
        assertEquals((0 until 20_000).toList(), ids)
        for (i in 0 until 20_000) assertEquals(i, names.intern("n$i"))
        assertEquals("n12345", names.name(12345))
    }

    @Test
    fun `threads interning the same names agree on every symbol`() {
        val names = Interner(initialCapacity = 4)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll((0 until 8).map { t ->
                Callable { (0 until 5_000).map { i -> "s${(i * 7 + t) % 5_000}" to names.intern("s${(i * 7 + t) % 5_000}") } }
            }).flatMap { it.get() }
            val bySymbol = results.groupBy({ it.first }, { it.second })
            for ((name, symbols) in bySymbol) {
                assertEquals(1, symbols.toSet().size, "$name got ${symbols.toSet()}")
                assertEquals(name, names.name(symbols[0]))
            }
            assertEquals(5_000, names.size)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `a span is its two offsets`() {
        val s = Span.of(7, 19)
        assertEquals(7, Span.start(s))
        assertEquals(19, Span.end(s))
        assertEquals(12, Span.length(s))
        assertEquals(Span.of(7, 40), Span.cover(s, Span.of(30, 40)))
        assertThrows(IllegalArgumentException::class.java) { Span.of(5, 4) }
    }

    @Test
    fun `lines and columns are worked out from offsets`() {
        val text = "let a = 1\nlet ä = \"x\"\n\nlast"
        val f = Sources().add("t.mz", text.encodeToByteArray())
        assertEquals(1, f.line(0))
        assertEquals(1, f.column(0))
        val second = text.encodeToByteArray().indexOf('\n'.code.toByte()) + 1
        assertEquals(2, f.line(second))
        assertEquals(1, f.column(second))
        // `ä` is two UTF-8 bytes and one UTF-16 unit: the `=` after it is column 7.
        val eq = second + "let ä ".encodeToByteArray().size
        assertEquals(7, f.column(eq))
        val last = text.encodeToByteArray().size - 4
        assertEquals(4, f.line(last))
        assertEquals(1, f.column(last))
    }

    @Test
    fun `a source's hash is SHA-512 of its bytes`() {
        val bytes = "x".encodeToByteArray()
        val f = Sources().add("x.mz", bytes)
        assertEquals(com.mezze.language.typedast.Hash.of("x"), f.hash)
    }

    @Test
    fun `equal types are one id, different ones are not`() {
        val names = Interner()
        val types = TypeTable(names)
        val int = types.prim(TypeTable.Prim.INT)
        val str = types.prim(TypeTable.Prim.STR)
        val x = names.intern("x")
        val y = names.intern("y")
        val r1 = types.record(Identities.ANONYMOUS, intArrayOf(x, int, y, str))
        val r2 = types.record(Identities.ANONYMOUS, intArrayOf(y, str, x, int))
        assertEquals(r1, r2, "field order does not make a different record")
        assertNotEquals(r1, types.record(Identities.ANONYMOUS, intArrayOf(x, str, y, int)))
        assertNotEquals(r1, types.record(Identities.ANONYMOUS, intArrayOf(x, int, y, str), tail = types.generic(0)))
        assertEquals(types.function(int, r1), types.function(int, r2))
        assertThrows(IllegalArgumentException::class.java) { types.record(Identities.ANONYMOUS, intArrayOf(x, int, x, str)) }
    }

    @Test
    fun `declared identities are equal by hash, not by name`() {
        val names = Interner()
        val types = TypeTable(names)
        val h1 = com.mezze.language.typedast.Hash.of("a")
        val h2 = com.mezze.language.typedast.Hash.of("b")
        val token = names.intern("Token")
        val a = types.identities.declared(h1, token)
        assertEquals(a, types.identities.declared(h1, token))
        assertNotEquals(a, types.identities.declared(h2, token))
        assertEquals(h1, types.identities.hash(a))
    }

    @Test
    fun `threads interning the same types agree on every id`() {
        val names = Interner()
        val types = TypeTable(names, initialCapacity = 4)
        val f = (0 until 64).map { names.intern("f$it") }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = pool.invokeAll((0 until 8).map { t ->
                Callable {
                    (0 until 2_000).map { i ->
                        val k = (i * 13 + t) % 2_000
                        val int = types.prim(TypeTable.Prim.INT)
                        k to types.record(Identities.ANONYMOUS, intArrayOf(f[k % 64], types.generic(k), f[(k + 1) % 64], int))
                    }
                }
            }).flatMap { it.get() }
            for ((k, ids) in results.groupBy({ it.first }, { it.second })) assertEquals(1, ids.toSet().size, "type $k")
        } finally {
            pool.shutdown()
        }
    }
}
