package com.mezze.language.ast

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CompactBinaryTest {
    @Serializable
    sealed interface Node

    @Serializable
    data class Leaf(val name: String, val n: Int = 7, val note: String? = null) : Node

    @Serializable
    data class Branch(val kids: List<Node>, val tags: Map<String, String?>, val kind: Kind, val weight: Double, val big: Long, val flag: Boolean, val c: Char) : Node

    @Serializable
    data object Empty : Node

    @Serializable
    enum class Kind { A, B, C }

    @Serializable
    @JvmInline
    value class Id(val hex: String)

    @Serializable
    data class Holder(val id: Id, val ids: List<Id>, val nested: List<List<Int>>, val maybe: Node?, val f: Float, val s: Short, val b: Byte)

    private val tree: Node = Branch(
        kids = listOf(Leaf("x"), Leaf("x", n = -3, note = "ünïcödé ✓"), Empty, Branch(emptyList(), mapOf("k" to null, "" to ""), Kind.C, -0.5, Long.MIN_VALUE, false, '∂')),
        tags = mapOf("a" to "x", "b" to null),
        kind = Kind.B,
        weight = 3.25,
        big = Long.MAX_VALUE,
        flag = true,
        c = 'q',
    )

    @Test
    fun `values read back equal`() {
        val bytes = CompactBinary.encode(Node.serializer(), tree)
        assertEquals(tree, CompactBinary.decode(Node.serializer(), bytes))
        val h = Holder(Id("ab".repeat(20)), listOf(Id("x"), Id("ab".repeat(20))), listOf(listOf(1, -2), emptyList(), listOf(Int.MIN_VALUE, Int.MAX_VALUE)), null, 1.5f, (-12).toShort(), (-128).toByte())
        assertEquals(h, CompactBinary.decode(Holder.serializer(), CompactBinary.encode(Holder.serializer(), h)))
        val h2 = h.copy(maybe = tree)
        assertEquals(h2, CompactBinary.decode(Holder.serializer(), CompactBinary.encode(Holder.serializer(), h2)))
    }

    @Serializable
    data class Hashed(val own: com.mezze.language.typedast.Hash, val refs: List<com.mezze.language.typedast.Hash>, val name: String)

    @Test
    fun `with raw hashes, each hash is its 32 bytes once, and reads back as itself`() {
        val a = com.mezze.language.typedast.Hash("0123456789abcdef".repeat(4))
        val b = com.mezze.language.typedast.Hash("fedcba9876543210".repeat(4))
        val odd = com.mezze.language.typedast.Hash("ABC#12")    // not 64 lowercase hex digits: kept as its text
        val v = listOf(Hashed(a, listOf(b, a, odd, b), "a"), Hashed(b, listOf(odd), "x"))
        val ser = ListSerializer(Hashed.serializer())
        val plain = CompactBinary.encode(ser, v)
        val raw = CompactBinary.encode(ser, v, rawHashes = true)
        val back = CompactBinary.decode(ser, raw)
        assertEquals(v, back)
        assertEquals(v, CompactBinary.decode(ser, plain), "a value written without them reads as before")
        assertSame(back[0].own, back[0].refs[1], "a hash met again is the one read before")
        val text = String(raw, Charsets.ISO_8859_1)
        assertTrue(Regex(a.hex).findAll(text).none() && Regex(b.hex).findAll(text).none(), "the hashes are bytes")
        assertTrue("ABC#12" in text, "one that is not 64 lowercase hex digits keeps its text")
        assertTrue(raw.size + 2 * 32 - 16 <= plain.size, "${raw.size} vs ${plain.size}")
    }

    @Serializable
    data class Mixed(val own: com.mezze.language.typedast.Hash, val asText: List<String>, val name: String)

    @Test
    fun `with tables, an identity held as text is its 32 bytes once too, shared with the same Hash`() {
        val a = "0123456789abcdef".repeat(4)
        val b = "fedcba9876543210".repeat(4)
        val v = listOf(Mixed(com.mezze.language.typedast.Hash(a), listOf(a, b, "not-an-identity", a.uppercase(), b), "n"))
        val ser = ListSerializer(Mixed.serializer())
        val raw = CompactBinary.encode(ser, v, rawHashes = true)
        val plain = CompactBinary.encode(ser, v)
        assertEquals(v, CompactBinary.decode(ser, raw))
        val text = String(raw, Charsets.ISO_8859_1)
        assertTrue(a !in text && b !in text, "identities held as text are bytes")
        assertTrue(a.uppercase() in text, "a string that is not 64 lowercase hex digits keeps its text")
        assertEquals(listOf(a, b), CompactBinary.hashTable(raw)!!.map { it.second }, "each identity once, as a Hash or as text")
        assertTrue(raw.size + 32 <= plain.size, "${raw.size} vs ${plain.size}")
    }

    @Test
    fun `re-pointing rewrites the table, and with it every use`() {
        val a = "0123456789abcdef".repeat(4)
        val b = "fedcba9876543210".repeat(4)
        val c = "00112233445566778899aabbccddeeff".repeat(2)
        val v = listOf(Mixed(com.mezze.language.typedast.Hash(a), listOf(a, b, a), "n"), Mixed(com.mezze.language.typedast.Hash(b), emptyList(), a))
        val ser = ListSerializer(Mixed.serializer())
        val raw = CompactBinary.encode(ser, v, rawHashes = true)
        val moved = CompactBinary.repoint(raw, mapOf(a to c))!!
        assertEquals(raw.size, moved.size)
        assertEquals(listOf(Mixed(com.mezze.language.typedast.Hash(c), listOf(c, b, c), "n"), Mixed(com.mezze.language.typedast.Hash(b), emptyList(), c)), CompactBinary.decode(ser, moved))
        assertEquals(v, CompactBinary.decode(ser, raw), "the original is left as it was")
        assertEquals(null, CompactBinary.repoint(CompactBinary.encode(ser, v), mapOf(a to c)), "a value without a table has none to rewrite")
    }

    @Test
    fun `every string is written once, and smaller than CBOR`() {
        val many = (1..200).map { Leaf("the same rather long name", it) }
        val ser = ListSerializer(Node.serializer())
        val bytes = CompactBinary.encode(ser, many)
        val text = String(bytes, Charsets.ISO_8859_1)
        assertEquals(1, Regex("the same rather long name").findAll(text).count())
        assertEquals(1, Regex("Leaf").findAll(text).count(), "a case's name is written once")
        assertTrue(bytes.size * 5 < Cbor.encodeToByteArray(ser, many).size, "${bytes.size} vs CBOR ${Cbor.encodeToByteArray(ser, many).size}")
        assertEquals(many, CompactBinary.decode(ser, bytes))
    }

    @Test
    fun `an identity rewritten in place rewrites every use of it`() {
        val a = "0123456789abcdef".repeat(8)
        val b = "fedcba9876543210".repeat(8)
        val v = Holder(Id(a), listOf(Id(a), Id("other"), Id(a)), emptyList(), Leaf(a), 0f, 0, 0)
        val bytes = CompactBinary.encode(Holder.serializer(), v)
        val text = String(bytes, Charsets.ISO_8859_1)
        assertEquals(1, Regex(a).findAll(text).count())
        val back = CompactBinary.decode(Holder.serializer(), text.replace(a, b).toByteArray(Charsets.ISO_8859_1))
        assertEquals(Holder(Id(b), listOf(Id(b), Id("other"), Id(b)), emptyList(), Leaf(b), 0f, 0, 0), back)
    }

    @Test
    fun `types written shared through it read back equal and shared`() {
        val point = MezzeType.RecordType(mapOf("x" to MezzeType.IntType, "y" to MezzeType.IntType))
        val t = MezzeType.FunctionType(MezzeType.RecordType((1..8).associate { "f$it" to point }), MezzeType.TypeApplication("Seq", listOf(point)))
        val bytes = TypeSharing.write { CompactBinary.encode(MezzeTypeSerializer, t) }
        val back = TypeSharing.read { CompactBinary.decode(MezzeTypeSerializer, bytes) } as MezzeType.FunctionType
        assertEquals(t, back)
        val fields = (back.paramType as MezzeType.RecordType).fields
        assertSame(fields["f1"], fields["f2"])
    }

    @Serializable
    data class Located(val loc: com.mezze.language.parsedast.Loc, val at: com.mezze.language.parsedast.Loc?, val id: com.mezze.language.typedast.Hash, val of: com.mezze.language.typedast.Hash?, val types: List<MezzeType>, val node: Node)

    @Test
    fun `what every node carries reads back equal, and is written in a few bytes`() {
        val h = com.mezze.language.typedast.Hash("ab".repeat(64))
        val point = MezzeType.RecordType(mapOf("x" to MezzeType.IntType))
        val values = (0 until 500).map { i ->
            Located(com.mezze.language.parsedast.Loc("src/a.mz", i, 2, i + 1, -1), if (i % 2 == 0) null else com.mezze.language.parsedast.Loc("", 0, 0, 0, 0),
                h, if (i % 3 == 0) null else h, listOf(point, MezzeType.TypeApplication("Seq", listOf(point))), if (i % 2 == 0) Leaf("x$i") else Empty)
        }
        val ser = ListSerializer(Located.serializer())
        val bytes = TypeSharing.write { CompactBinary.encode(ser, values) }
        assertEquals(values, TypeSharing.read { CompactBinary.decode(ser, bytes) })
        assertTrue(bytes.size < 500 * 36, "${bytes.size} bytes for 500 nodes")
    }

    /** Writes three elements and reads only the first two, never asking for the end. */
    private object Partial : KSerializer<Triple<Int, Int, Int>> {
        override val descriptor: SerialDescriptor = buildClassSerialDescriptor("Partial") {
            element("a", Int.serializer().descriptor); element("b", Int.serializer().descriptor); element("c", Int.serializer().descriptor)
        }
        override fun serialize(encoder: Encoder, value: Triple<Int, Int, Int>) = encoder.encodeStructure(descriptor) {
            encodeIntElement(descriptor, 0, value.first); encodeIntElement(descriptor, 1, value.second); encodeIntElement(descriptor, 2, value.third)
        }
        override fun deserialize(decoder: Decoder): Triple<Int, Int, Int> = decoder.decodeStructure(descriptor) {
            decodeElementIndex(descriptor); val a = decodeIntElement(descriptor, 0)
            decodeElementIndex(descriptor); val b = decodeIntElement(descriptor, 1)
            Triple(a, b, 0)
        }
    }

    @Test
    fun `a reader that leaves elements unread is an error, not a misread`() {
        val bytes = CompactBinary.encode(Partial, Triple(1, 2, 3))
        assertThrows(IllegalStateException::class.java) { CompactBinary.decode(Partial, bytes) }
    }

    @Test
    fun `bytes of another format are refused`() {
        assertThrows(IllegalArgumentException::class.java) { CompactBinary.decode(Node.serializer(), Cbor.encodeToByteArray(Node.serializer(), tree)) }
        val bytes = CompactBinary.encode(Node.serializer(), tree)
        assertThrows(Exception::class.java) { CompactBinary.decode(Node.serializer(), bytes.copyOf(bytes.size - 2)) }
        assertNotEquals(0, bytes.size)
    }
}
