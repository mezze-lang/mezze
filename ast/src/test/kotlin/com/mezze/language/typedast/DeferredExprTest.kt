package com.mezze.language.typedast

import com.mezze.language.ast.CompactBinary
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.TypeSharing
import com.mezze.language.parsedast.Loc
import kotlinx.serialization.cbor.Cbor
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A `let`'s value read back in the compact binary form is decoded when first
 * asked for, and its head — lambda or not, and a lambda's parameter names — is
 * known before that. What decodes it is the value written.
 */
class DeferredExprTest {
    private val loc = Loc("m.mz", 1, 1, 1, 9)
    private val int = MezzeType.IntType
    private val arrow = MezzeType.FunctionType(MezzeType.RecordType(mapOf("x" to int, "y" to int)), int, null, emptyList())

    private fun lambda() = TypedLambda(
        listOf(TypedParam("x", int, loc), TypedParam("y", int, loc)),
        TypedVar("x", BindingRef.Local(0, 0), int, loc), emptyList(), arrow, loc,
    )

    private fun let(name: String, hex: Char, value: TypedExpr) =
        TypedLetDecl(Hash(hex.toString().repeat(64)), name, emptyList(), value, TypeScheme(emptyList(), emptyList(), value.type), true, loc)

    private fun module() = TypedModule(
        path = "m", hash = Hash("e".repeat(64)), imports = emptyList(), exports = emptyMap(),
        decls = listOf(let("f", 'a', lambda()), let("k", 'b', TypedIntLit(42, int, loc))),
        abilityDecls = emptyList(), abilityImpls = emptyList(), effectDecls = emptyList(), performerDecls = emptyList(), dependencies = emptyList(),
    )

    private fun write(m: TypedModule) = TypeSharing.write { CompactBinary.encode(TypedModule.serializer(), m) }
    private fun read(b: ByteArray) = TypeSharing.read { CompactBinary.decode(TypedModule.serializer(), b) }

    @Test
    fun `a module read back decodes no value until one is asked for, and knows each one's head`() {
        val back = read(write(module()))
        val (f, k) = back.decls.map { it as TypedLetDecl }
        assertFalse(f.valueDecoded); assertFalse(k.valueDecoded)
        assertTrue(f.isLambda); assertEquals(listOf("x", "y"), f.lambdaParamNames)
        assertFalse(k.isLambda); assertNull(k.lambdaParamNames)
        assertEquals("f", f.name); assertEquals(loc, f.loc)
        assertFalse(f.valueDecoded, "reading a head decodes nothing")
        assertEquals(lambda(), f.value)
        assertTrue(f.valueDecoded); assertFalse(k.valueDecoded, "a value is decoded alone")
        assertEquals(module(), back)
    }

    @Test
    fun `a module read back and written again without decoding is the same bytes`() {
        val bytes = write(module())
        val again = write(read(bytes))
        assertArrayEquals(bytes, again)
        val copied = read(bytes).let { m -> m.copy(decls = m.decls.map { (it as TypedLetDecl).copy(name = it.name) }) }
        assertTrue(copied.decls.none { (it as TypedLetDecl).valueDecoded }, "a copy keeps the value as read")
        assertArrayEquals(bytes, write(copied))
    }

    @Test
    fun `another format writes the value itself`() {
        val cbor = Cbor { }
        val m = module()
        assertEquals(m, cbor.decodeFromByteArray(TypedModule.serializer(), cbor.encodeToByteArray(TypedModule.serializer(), m)))
        val viaCompact = read(write(m))
        assertEquals(m, cbor.decodeFromByteArray(TypedModule.serializer(), cbor.encodeToByteArray(TypedModule.serializer(), viaCompact)))
    }

    @Test
    fun `writing many modules keeps one table of sealed cases, not one per value written`() {
        // The table of each sealed hierarchy's cases was keyed by the serializer object, and a sealed
        // interface's `serializer()` is a new object at every call: one table, with its serializer, was
        // kept for the life of the process for every deferred value written — most of what a cold check's
        // heap grew by.
        val cases = CompactBinary::class.java.getDeclaredField("cases").apply { isAccessible = true }.get(CompactBinary) as Map<*, *>
        repeat(3) { write(module()) }
        val settled = cases.size
        repeat(200) { write(module()) }
        assertEquals(settled, cases.size)
    }

    private fun rawModule() = module().let { m ->
        m.copy(decls = m.decls + let("g", 'c', TypedVar("f", BindingRef.ByHash(Hash("a".repeat(64))), arrow, loc)))
    }
    private fun writeRaw(m: TypedModule) = TypeSharing.write { CompactBinary.encode(TypedModule.serializer(), m, rawHashes = true) }

    @Test
    fun `a value inside a raw-hash module keeps its hashes raw, and reads back under either outer form`() {
        val m = rawModule()
        val raw = writeRaw(m)
        val back = read(raw)
        assertTrue(back.decls.none { (it as TypedLetDecl).valueDecoded })
        assertEquals(m, back)
        // Kept as read, written again raw: the same bytes; written as text: the value is re-encoded, still readable.
        assertArrayEquals(raw, writeRaw(read(raw)))
        val text = write(read(raw))
        assertEquals(m, read(text))
        assertArrayEquals(write(m), text)
        // And a text-hash value carried into a raw-hash module unchanged reads back too.
        assertEquals(m, read(writeRaw(read(write(m)))))
        assertTrue(raw.size < write(m).size, "raw hashes are smaller than their text")
    }
}
