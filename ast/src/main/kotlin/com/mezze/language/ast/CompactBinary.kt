@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.mezze.language.ast

import kotlinx.serialization.DeserializationStrategy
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
 */
object CompactBinary {
    private const val MAGIC_0: Byte = 0x4D // 'M'
    private const val MAGIC_1: Byte = 0x42 // 'B'
    private const val VERSION: Byte = 1

    fun <T> encode(serializer: SerializationStrategy<T>, value: T): ByteArray {
        val out = Out(4096)
        out.byte(MAGIC_0.toInt()); out.byte(MAGIC_1.toInt()); out.byte(VERSION.toInt())
        Writer(out).encodeSerializableValue(serializer, value)
        return out.bytes()
    }

    fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T {
        require(bytes.size >= 3 && bytes[0] == MAGIC_0 && bytes[1] == MAGIC_1) { "not a compact binary value (${bytes.size} bytes)" }
        require(bytes[2] == VERSION) { "a compact binary value in version ${bytes[2]}; this build reads $VERSION" }
        val input = In(bytes, 3)
        val value = Reader(input).decodeSerializableValue(deserializer)
        check(input.at == bytes.size) { "a compact binary value with ${bytes.size - input.at} bytes left over" }
        return value
    }

    private class Out(size: Int) {
        var buf = ByteArray(size)
        var n = 0
        val strings = HashMap<String, Int>()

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
            val len = s.length
            var ascii = true
            for (i in 0 until len) if (s[i].code >= 0x80) { ascii = false; break }
            if (ascii) {
                varint(len); room(len)
                for (i in 0 until len) buf[n + i] = s[i].code.toByte()
                n += len
            } else {
                val b = s.toByteArray(Charsets.UTF_8)
                varint(b.size); room(b.size)
                System.arraycopy(b, 0, buf, n, b.size)
                n += b.size
            }
        }

        fun bytes(): ByteArray = buf.copyOf(n)
    }

    private class In(val buf: ByteArray, var at: Int) {
        val strings = ArrayList<String>()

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
            if (!isCollection(descriptor)) out.byte(0)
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
