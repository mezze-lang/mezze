@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlinx.serialization.InternalSerializationApi::class)

package com.mezze.language.ast

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.LocSerializer
import com.mezze.language.typedast.Hash
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SealedClassSerializer
import kotlinx.serialization.findPolymorphicSerializer
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule

/**
 * A compact binary form of any serializable value, for what the compiler keeps
 * for itself between runs (checked modules, stamped trees).
 *
 * CBOR names every field and every polymorphic case in full at every node, so a
 * checked module was mostly the same few hundred strings repeated, and writing
 * them was most of what keeping a check cost. Here a field is its index, a
 * collection its size, and every string — a case's class name, a file, an
 * identity — is written once and then by number. Elements left at their
 * default are not written, as CBOR did not write them.
 *
 * Every string is written in full the first time it occurs, as UTF-8, so a
 * hex identity in the value appears in the bytes as itself; rewriting it in
 * place to another of the same length rewrites every use of it.
 *
 * What every node carries is written directly rather than as a structure: a
 * [Loc] as its file and four numbers, a [Hash] as its text, a type inside
 * [TypeSharing] as its number (plus one), or 0 and the type, and a sealed
 * case as its name and value, its serializer found once per class.
 */
object CompactBinary {
    private const val MAGIC_0: Byte = 0x4D // 'M'
    private const val MAGIC_1: Byte = 0x42 // 'B'
    private const val VERSION: Byte = 2
    /** [VERSION], with every [Hash] written as its 32 bytes (see [encode]'s `rawHashes`). */
    private const val VERSION_RAW_HASHES: Byte = 3

    /**
     * [value] as compact binary. With [rawHashes], each [Hash] is written once as its 32 raw bytes (one that is
     * not 64 lowercase hex digits, as its text) and then by number, and read back as one object: half the size
     * of its text. Not for bytes rewritten in place by an identity's hex (a checked interface re-pointed by
     * its identities' text): there a hash must appear as its text.
     */
    fun <T> encode(serializer: SerializationStrategy<T>, value: T, rawHashes: Boolean = false): ByteArray {
        // This thread's spare buffer when it is free (an encoding may encode another inside it): growing
        // a fresh one from small, a copy per doubling, was a sixth of what keeping checked modules allocated.
        val spare = SPARE.get()
        if (spare != null) SPARE.set(null)
        val out = Out(spare ?: ByteArray(4096))
        try {
            out.byte(MAGIC_0.toInt()); out.byte(MAGIC_1.toInt()); out.byte((if (rawHashes) VERSION_RAW_HASHES else VERSION).toInt())
            out.rawHashes = rawHashes
            out.types = TypeSharing.writing.get()
            out.positions = Positions.writing.get() != null
            Writer(out).encodeSerializableValue(serializer, value)
            return out.bytes()
        } finally {
            if (out.buf.size <= MAX_SPARE && SPARE.get() == null) SPARE.set(out.buf)
        }
    }

    private val SPARE = ThreadLocal<ByteArray?>()
    private const val MAX_SPARE = 2 shl 20

    fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T {
        require(bytes.size >= 3 && bytes[0] == MAGIC_0 && bytes[1] == MAGIC_1) { "not a compact binary value (${bytes.size} bytes)" }
        require(bytes[2] == VERSION || bytes[2] == VERSION_RAW_HASHES) { "a compact binary value in version ${bytes[2]}; this build reads $VERSION and $VERSION_RAW_HASHES" }
        val input = In(bytes, 3, TypeSharing.reading.get(), Positions.reading.get() != null)
        input.rawHashes = bytes[2] == VERSION_RAW_HASHES
        val value = Reader(input).decodeSerializableValue(deserializer)
        check(input.at == bytes.size) { "a compact binary value with ${bytes.size - input.at} bytes left over" }
        return value
    }

    /**
     * A deferred `let` value written in [Writer]: decoded alone, in type-sharing and
     * string scopes of its own, from [len] bytes of [buf] at [off].
     */
    internal fun decodeDeferred(buf: ByteArray, off: Int, len: Int, rawHashes: Boolean): com.mezze.language.typedast.TypedExpr {
        val outerPositions = Positions.reading.get()
        if (outerPositions != null) Positions.reading.set(null)
        try {
            return TypeSharing.read {
                val input = In(buf, off, TypeSharing.reading.get(), false)
                input.rawHashes = rawHashes
                val value = Reader(input).decodeSerializableValue(TYPED_EXPR)
                check(input.at == off + len) { "a deferred compact binary value with ${off + len - input.at} bytes left over" }
                value
            }
        } finally {
            if (outerPositions != null) Positions.reading.set(outerPositions)
        }
    }

    private class Out(var buf: ByteArray) {
        var n = 0
        val strings = HashMap<String, Int>()
        var types: TypeSharing.Table? = null
        var positions = false
        var rawHashes = false
        val hashes = HashMap<String, Int>()

        /** A hash: its number, plus two, when written before; else 0 and its 32 bytes, or 1 and its text. */
        fun hash(hex: String) {
            val known = hashes[hex]
            if (known != null) { varint(known + 2); return }
            hashes[hex] = hashes.size
            if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                byte(0); room(32)
                for (i in 0 until 32) buf[n++] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
            } else {
                byte(1); string(hex)
            }
        }

        fun room(k: Int) {
            if (n + k > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + k))
        }

        fun byte(b: Int) { room(1); buf[n++] = b.toByte() }

        fun varint(value: Int) {
            room(5)
            var v = value
            while (v and 0x7f.inv() != 0) { buf[n++] = ((v and 0x7f) or 0x80).toByte(); v = v ushr 7 }
            buf[n++] = v.toByte()
        }

        fun varlong(value: Long) {
            room(10)
            var v = value
            while (v and 0x7fL.inv() != 0L) { buf[n++] = ((v and 0x7f) or 0x80).toByte(); v = v ushr 7 }
            buf[n++] = v.toByte()
        }

        fun fixed(value: Long, bytes: Int) {
            room(bytes)
            for (i in 0 until bytes) buf[n++] = (value ushr (8 * i)).toByte()
        }

        /** A string: its number, plus one, when written before; else 0, then its UTF-8 length and bytes. */
        fun string(s: String) {
            val known = strings[s]
            if (known != null) { varint(known + 1); return }
            strings[s] = strings.size
            byte(0)
            // An ASCII string is its own UTF-8: written in place, no array made for it.
            val len = s.length
            var ascii = true
            for (i in 0 until len) if (s[i].code >= 0x80) { ascii = false; break }
            if (ascii) {
                varint(len); room(len)
                for (i in 0 until len) buf[n++] = s[i].code.toByte()
                return
            }
            val b = s.toByteArray(Charsets.UTF_8)
            varint(b.size); room(b.size)
            System.arraycopy(b, 0, buf, n, b.size)
            n += b.size
        }

        fun bytes(): ByteArray = buf.copyOf(n)
    }

    private class In(val buf: ByteArray, var at: Int, val types: ArrayList<MezzeType>?, val positions: Boolean) {
        val strings = ArrayList<String>()
        var rawHashes = false
        val hashes = ArrayList<Hash>()

        fun hash(): Hash {
            val n = varint()
            if (n >= 2) return hashes.getOrNull(n - 2) ?: throw IllegalStateException("a compact binary value names hash ${n - 2} before writing it")
            val h = if (n == 0) {
                if (at + 32 > buf.size) throw IllegalStateException("a compact binary hash runs past the value")
                val chars = CharArray(64)
                for (i in 0 until 32) {
                    val b = buf[at + i].toInt() and 0xff
                    chars[2 * i] = HEX[b ushr 4]; chars[2 * i + 1] = HEX[b and 0xf]
                }
                at += 32
                Hash(String(chars))
            } else Hash(string())
            hashes.add(h)
            return h
        }

        fun byte(): Int {
            if (at >= buf.size) throw IllegalStateException("a compact binary value ends early")
            return buf[at++].toInt() and 0xff
        }

        fun varint(): Int {
            var v = 0
            var shift = 0
            while (true) {
                val b = byte()
                v = v or ((b and 0x7f) shl shift)
                if (b and 0x80 == 0) return v
                shift += 7
            }
        }

        fun varlong(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                val b = byte()
                v = v or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return v
                shift += 7
            }
        }

        fun fixed(bytes: Int): Long {
            var v = 0L
            for (i in 0 until bytes) v = v or (byte().toLong() shl (8 * i))
            return v
        }

        fun string(): String {
            val n = varint()
            if (n > 0) return strings.getOrNull(n - 1) ?: throw IllegalStateException("a compact binary value names string ${n - 1} before writing it")
            val len = varint()
            if (len < 0 || at + len > buf.size) throw IllegalStateException("a compact binary string runs past the value")
            return String(buf, at, len, Charsets.UTF_8).also { at += len; strings.add(it) }
        }
    }

    private fun zigzag(v: Int): Int = (v shl 1) xor (v shr 31)
    private fun unzigzag(v: Int): Int = (v ushr 1) xor -(v and 1)
    private fun zigzag(v: Long): Long = (v shl 1) xor (v shr 63)
    private fun unzigzag(v: Long): Long = (v ushr 1) xor -(v and 1L)

    private fun isCollection(d: SerialDescriptor) = d.kind == StructureKind.LIST || d.kind == StructureKind.MAP

    /**
     * Writes a structure's elements as (index + 1, value) ending in 0 when
     * [indexed], a collection's as its size then its elements when not; each
     * has the other as its peer, sharing [out].
     */
    private class Writer(private val out: Out, private val indexed: Boolean = true, peer: Writer? = null) : AbstractEncoder() {
        private val other: Writer = peer ?: Writer(out, !indexed, this)
        private val struct: Writer get() = if (indexed) this else other
        private val list: Writer get() = if (indexed) other else this

        override val serializersModule: SerializersModule = EmptySerializersModule()

        override fun encodeElement(descriptor: SerialDescriptor, index: Int): Boolean {
            if (indexed) out.varint(index + 1)
            return true
        }

        override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
            check(!isCollection(descriptor)) { "a collection begun without its size: ${descriptor.serialName}" }
            return struct
        }

        override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder {
            out.varint(collectionSize)
            return list
        }

        override fun endStructure(descriptor: SerialDescriptor) {
            if (indexed) out.byte(0)
        }

        override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) {
            when {
                serializer === LocSerializer && !out.positions -> {
                    val l = value as Loc
                    out.string(l.file)
                    out.varint(zigzag(l.startLine)); out.varint(zigzag(l.startCol))
                    out.varint(zigzag(l.endLine)); out.varint(zigzag(l.endCol))
                }
                serializer === HASH -> if (out.rawHashes) out.hash((value as Hash).hex) else out.string((value as Hash).hex)
                serializer === com.mezze.language.typedast.DeferredExprSerializer && !out.positions -> {
                    // A value of its own: its bytes as read when it has them, else written alone. Inside a
                    // raw-hash value a byte says whether the sub-value's own hashes are raw; a text-hash value
                    // holds only text-hash sub-values (the version 2 layout, unchanged).
                    val d = value as com.mezze.language.typedast.DeferredExpr
                    val params = d.paramNames
                    if (params == null) out.varint(0) else { out.varint(params.size + 1); for (n in params) out.string(n) }
                    val raw = d.buf
                    if (raw != null && (out.rawHashes || !d.rawHashes)) {
                        if (out.rawHashes) out.byte(if (d.rawHashes) 1 else 0)
                        out.varint(d.len); out.room(d.len)
                        System.arraycopy(raw, d.off, out.buf, out.n, d.len); out.n += d.len
                    } else {
                        if (out.rawHashes) out.byte(1)
                        val alone = deferredBytes(d.get(), out.rawHashes)
                        out.varint(alone.size); out.room(alone.size)
                        System.arraycopy(alone, 0, out.buf, out.n, alone.size); out.n += alone.size
                    }
                }
                serializer === MezzeTypeSerializer && out.types != null -> {
                    val table = out.types!!
                    val t = value as MezzeType
                    val number = table[t]
                    if (number != null) out.varint(number + 1)
                    else {
                        out.byte(0)
                        encodeSerializableValue(MezzeTypeSerializer.plain, t)
                        table.add(t)
                    }
                }
                serializer is SealedClassSerializer<*> -> {
                    val case = caseOf(serializer, value!!)
                    out.varint(1); out.string(case.name); out.varint(2)
                    @Suppress("UNCHECKED_CAST")
                    struct.encodeSerializableValue(case.serializer as SerializationStrategy<T>, value)
                    out.byte(0)
                }
                else -> serializer.serialize(this, value)
            }
        }

        override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int): Boolean = false

        override fun encodeNull() = out.byte(0)
        override fun encodeNotNullMark() = out.byte(1)
        override fun encodeBoolean(value: Boolean) = out.byte(if (value) 1 else 0)
        override fun encodeByte(value: Byte) = out.byte(value.toInt())
        override fun encodeShort(value: Short) = out.varint(zigzag(value.toInt()))
        override fun encodeInt(value: Int) = out.varint(zigzag(value))
        override fun encodeLong(value: Long) = out.varlong(zigzag(value))
        override fun encodeFloat(value: Float) = out.fixed(value.toRawBits().toLong(), 4)
        override fun encodeDouble(value: Double) = out.fixed(value.toRawBits(), 8)
        override fun encodeChar(value: Char) = out.varint(value.code)
        override fun encodeString(value: String) = out.string(value)
        override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) = out.varint(index)
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
    }

    private val HASH: KSerializer<Hash> = Hash.serializer()

    /** Made once: a sealed interface's `serializer()` builds a new serializer at every call. */
    private val TYPED_EXPR: KSerializer<com.mezze.language.typedast.TypedExpr> = com.mezze.language.typedast.TypedExpr.serializer()
    private val HEX = "0123456789abcdef".toCharArray()

    /** [value] written alone, as [decodeDeferred] reads it: no magic, its own string and type scopes. */
    private fun deferredBytes(value: com.mezze.language.typedast.TypedExpr, rawHashes: Boolean): ByteArray {
        val outerTypes = TypeSharing.writing.get()
        val outerFile = TypeSharing.lastFile.get()
        TypeSharing.writing.set(TypeSharing.Table())
        TypeSharing.lastFile.set(arrayOfNulls(1))
        val out = Out(ByteArray(1024))
        try {
            out.types = TypeSharing.writing.get()
            out.positions = false
            out.rawHashes = rawHashes
            Writer(out).encodeSerializableValue(TYPED_EXPR, value)
            return out.bytes()
        } finally {
            TypeSharing.writing.set(outerTypes); TypeSharing.lastFile.set(outerFile)
        }
    }

    private class Case(val base: SealedClassSerializer<*>, val serializer: SerializationStrategy<*>, val name: String)

    /**
     * Each concrete class's serializer, by the sealed hierarchy it is written through (a class may be a case of several).
     * Keyed by the hierarchy's class, not the serializer object: `serializer()` of a sealed interface is a new object
     * at every call, and keying by it kept one table per call for the life of the process.
     */
    private val cases = java.util.concurrent.ConcurrentHashMap<Class<*>, java.util.concurrent.ConcurrentHashMap<Class<*>, Case>>()

    private fun caseOf(base: SealedClassSerializer<*>, value: Any): Case {
        val key = base.baseClass.java
        val byClass = cases[key] ?: cases.computeIfAbsent(key) { java.util.concurrent.ConcurrentHashMap() }
        byClass[value.javaClass]?.let { return it }
        @Suppress("UNCHECKED_CAST")
        val actual = (base as SealedClassSerializer<Any>).findPolymorphicSerializer(NoEncoder, value)
        return Case(base, actual, actual.descriptor.serialName).also { byClass[value.javaClass] = it }
    }

    /** What finding a sealed case's serializer is given: a sealed serializer never asks it anything. */
    private object NoEncoder : AbstractEncoder() {
        override val serializersModule: SerializersModule = EmptySerializersModule()
    }

    /** Reads what [Writer] wrote: primitives, and structures by index. */
    private open class Reader(protected val input: In) : AbstractDecoder() {
        override val serializersModule: SerializersModule = EmptySerializersModule()

        override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
            val v = input.varint()
            return if (v == 0) CompositeDecoder.DECODE_DONE else v - 1
        }

        override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder = when (descriptor.kind) {
            StructureKind.LIST -> input.varint().let { Collection(input, it, it) }
            StructureKind.MAP -> input.varint().let { Collection(input, it, it * 2) }
            else -> Struct(input)
        }

        override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T {
            @Suppress("UNCHECKED_CAST")
            return when {
                deserializer === LocSerializer && !input.positions ->
                    Loc(input.string(), unzigzag(input.varint()), unzigzag(input.varint()), unzigzag(input.varint()), unzigzag(input.varint())) as T
                deserializer === HASH -> (if (input.rawHashes) input.hash() else Hash(input.string())) as T
                deserializer === com.mezze.language.typedast.DeferredExprSerializer && !input.positions -> {
                    val count = input.varint()
                    val params = if (count == 0) null else List(count - 1) { input.string() }
                    val subRaw = if (input.rawHashes) input.byte() == 1 else false
                    val len = input.varint()
                    if (len < 0 || input.at + len > input.buf.size) throw IllegalStateException("a compact binary deferred value runs past the value")
                    com.mezze.language.typedast.DeferredExpr.ofBytes(input.buf, input.at, len, params, subRaw).also { input.at += len } as T
                }
                deserializer === MezzeTypeSerializer && input.types != null -> {
                    val types = input.types
                    val number = input.varint()
                    if (number > 0) (types.getOrNull(number - 1) ?: throw IllegalStateException("a compact binary value names type ${number - 1} before writing it")) as T
                    else decodeSerializableValue(MezzeTypeSerializer.plain).also { types.add(it) } as T
                }
                deserializer is SealedClassSerializer<*> -> {
                    check(input.varint() == 1) { "a compact binary ${deserializer.descriptor.serialName} without its case" }
                    val name = input.string()
                    check(input.varint() == 2) { "a compact binary ${deserializer.descriptor.serialName} without its value" }
                    val actual = deserializer.findPolymorphicSerializer(this, name)
                    val value = decodeSerializableValue(actual)
                    check(input.varint() == 0) { "a compact binary ${deserializer.descriptor.serialName} with more than its case and value" }
                    value as T
                }
                else -> deserializer.deserialize(this)
            }
        }

        override fun decodeNotNullMark(): Boolean = input.byte() != 0
        override fun decodeNull(): Nothing? = null
        override fun decodeBoolean(): Boolean = input.byte() != 0
        override fun decodeByte(): Byte = input.byte().toByte()
        override fun decodeShort(): Short = unzigzag(input.varint()).toShort()
        override fun decodeInt(): Int = unzigzag(input.varint())
        override fun decodeLong(): Long = unzigzag(input.varlong())
        override fun decodeFloat(): Float = Float.fromBits(input.fixed(4).toInt())
        override fun decodeDouble(): Double = Double.fromBits(input.fixed(8))
        override fun decodeChar(): Char = input.varint().toChar()
        override fun decodeString(): String = input.string()
        override fun decodeEnum(enumDescriptor: SerialDescriptor): Int = input.varint()
        override fun decodeInline(descriptor: SerialDescriptor): Decoder = this
    }

    /** A structure: elements until 0. One that stops reading early still has its end read. */
    private class Struct(input: In) : Reader(input) {
        private var done = false

        override fun decodeElementIndex(descriptor: SerialDescriptor): Int =
            super.decodeElementIndex(descriptor).also { if (it == CompositeDecoder.DECODE_DONE) done = true }

        override fun endStructure(descriptor: SerialDescriptor) {
            if (!done) check(input.varint() == 0) { "a compact binary ${descriptor.serialName} has elements its reader left unread" }
        }
    }

    /** A collection of [size] entries ([count] elements: a map's are keys and values). */
    private class Collection(input: In, private val size: Int, private val count: Int) : Reader(input) {
        private var next = 0
        override fun decodeSequentially(): Boolean = true
        override fun decodeCollectionSize(descriptor: SerialDescriptor): Int = size
        override fun decodeElementIndex(descriptor: SerialDescriptor): Int =
            if (next < count) next++ else CompositeDecoder.DECODE_DONE
    }
}
