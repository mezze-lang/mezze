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
    /** [VERSION], with every [Hash] written as its 32 bytes (see [encode]'s `rawHashes`). Read, no longer written. */
    private const val VERSION_RAW_HASHES: Byte = 3
    /**
     * [VERSION_RAW_HASHES], with every identity — a [Hash], and a string that is one (64 lowercase hex
     * digits, which is how many values hold an identity) — written once, as its 32 bytes, in a TABLE
     * after the value ([hashTable]), and by its number everywhere in it. Rewriting an entry of the table
     * re-points every use of that identity ([repoint]); nothing in the value has to be searched for it.
     */
    private const val VERSION_TABLES: Byte = 4

    /** A value's sub-value ([DeferredExpr]) format, as the byte before it says: text, raw inline, table. */
    internal const val SUB_TEXT = 0
    internal const val SUB_RAW = 1
    internal const val SUB_TABLES = 2

    /**
     * [value] as compact binary. With [rawHashes], each identity — a [Hash], or a string of 64 lowercase hex
     * digits — is written once, as its 32 raw bytes, in the value's table ([VERSION_TABLES]), and by number
     * everywhere else; read back as one object. A third of the size of its text, and re-pointed by
     * rewriting the table ([repoint]).
     */
    fun <T> encode(serializer: SerializationStrategy<T>, value: T, rawHashes: Boolean = false, preset: List<String> = emptyList()): ByteArray {
        // This thread's spare buffer when it is free (an encoding may encode another inside it): growing
        // a fresh one from small, a copy per doubling, was a sixth of what keeping checked modules allocated.
        val spare = SPARE.get()
        if (spare != null) SPARE.set(null)
        val out = Out(spare ?: ByteArray(4096))
        try {
            out.byte(MAGIC_0.toInt()); out.byte(MAGIC_1.toInt()); out.byte((if (rawHashes) VERSION_TABLES else VERSION).toInt())
            out.rawHashes = rawHashes
            // Strings both sides know already (a small value's case names): numbered, never written.
            for (p in preset) out.strings.putIfAbsent(p, out.strings.size)
            out.types = TypeSharing.writing.get()
            out.positions = Positions.writing.get() != null
            Writer(out).encodeSerializableValue(serializer, value)
            if (rawHashes) out.table()
            return out.bytes()
        } finally {
            if (out.buf.size <= MAX_SPARE && SPARE.get() == null) SPARE.set(out.buf)
        }
    }

    /**
     * The identities in [bytes]' table, each with where its 32 bytes are; null for a value written
     * without one (text hashes: [VERSION], or [VERSION_RAW_HASHES]).
     */
    fun hashTable(bytes: ByteArray): List<Pair<Int, String>>? {
        if (bytes.size < 11 || bytes[0] != MAGIC_0 || bytes[1] != MAGIC_1 || bytes[2] != VERSION_TABLES) return null
        val t = tableOf(bytes, 0, bytes.size)
        return List(t.count) { i -> t.at(i) to hexOf(bytes, t.at(i), t.width(i)) }
    }

    /**
     * [bytes] with each identity of its table that is a key of [map] (hex) rewritten to its value: every use
     * of it re-pointed. Null for a value without a table ([hashTable]).
     */
    fun repoint(bytes: ByteArray, map: Map<String, String>): ByteArray? {
        val table = hashTable(bytes) ?: return null
        val out = bytes.copyOf()
        for ((at, hex) in table) {
            val to = map[hex] ?: continue
            require(to.length == hex.length && isHexId(to)) { "internal: an identity re-pointed to one of another length" }
            for (i in 0 until to.length / 2) out[at + i] = ((Character.digit(to[2 * i], 16) shl 4) or Character.digit(to[2 * i + 1], 16)).toByte()
        }
        return out
    }

    /**
     * A value's table, in [buf] [from, to): its entries, each a width byte (in bytes) then the identity's
     * bytes; then the entries' byte length and their count, 4 bytes little-endian each.
     */
    private class Table(val start: Int, val count: Int, private val offsets: IntArray, private val widths: IntArray) {
        fun at(i: Int) = offsets[i]
        fun width(i: Int) = widths[i]
    }

    private fun int4(buf: ByteArray, at: Int): Int = (buf[at].toInt() and 0xff) or ((buf[at + 1].toInt() and 0xff) shl 8) or
        ((buf[at + 2].toInt() and 0xff) shl 16) or ((buf[at + 3].toInt() and 0xff) shl 24)

    private fun tableOf(buf: ByteArray, from: Int, to: Int): Table {
        if (to - from < 8) throw IllegalStateException("a compact binary value too short for its table")
        val length = int4(buf, to - 8)
        val count = int4(buf, to - 4)
        val start = to - 8L - length
        if (count < 0 || length < 0 || start < from) throw IllegalStateException("a compact binary table runs past the value")
        val offsets = IntArray(count); val widths = IntArray(count)
        var at = start.toInt()
        for (i in 0 until count) {
            val w = buf[at].toInt() and 0xff
            offsets[i] = at + 1; widths[i] = w
            at += 1 + w
        }
        if (at != to - 8) throw IllegalStateException("a compact binary table is not its length")
        return Table(start.toInt(), count, offsets, widths)
    }

    private fun hexOf(buf: ByteArray, at: Int, width: Int): String {
        val chars = CharArray(2 * width)
        for (i in 0 until width) {
            val b = buf[at + i].toInt() and 0xff
            chars[2 * i] = HEX[b ushr 4]; chars[2 * i + 1] = HEX[b and 0xf]
        }
        return String(chars)
    }

    /** Whether [s] is an identity, written raw: 64 or 128 lowercase hex digits (a scheme's SHA-256 or SHA-512). */
    private fun isHexId(s: String): Boolean {
        val n = s.length
        if (n != 64 && n != 128) return false
        for (i in 0 until n) { val c = s[i]; if (!(c in '0'..'9' || c in 'a'..'f')) return false }
        return true
    }

    private val SPARE = ThreadLocal<ByteArray?>()
    private const val MAX_SPARE = 2 shl 20

    fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray, preset: List<String> = emptyList()): T {
        require(bytes.size >= 3 && bytes[0] == MAGIC_0 && bytes[1] == MAGIC_1) { "not a compact binary value (${bytes.size} bytes)" }
        require(bytes[2] == VERSION || bytes[2] == VERSION_RAW_HASHES || bytes[2] == VERSION_TABLES) {
            "a compact binary value in version ${bytes[2]}; this build reads $VERSION, $VERSION_RAW_HASHES and $VERSION_TABLES"
        }
        val input = In(bytes, 3, bytes.size, TypeSharing.reading.get(), Positions.reading.get() != null)
        input.rawHashes = bytes[2] != VERSION
        input.strings.addAll(preset.distinct())
        if (bytes[2] == VERSION_TABLES) input.useTable()
        val value = Reader(input).decodeSerializableValue(deserializer)
        check(input.at == input.end) { "a compact binary value with ${input.end - input.at} bytes left over" }
        return value
    }

    /**
     * A deferred `let` value written in [Writer]: decoded alone, in type-sharing and
     * string scopes of its own, from [len] bytes of [buf] at [off].
     */
    internal fun decodeDeferred(buf: ByteArray, off: Int, len: Int, format: Int): com.mezze.language.typedast.TypedExpr {
        val outerPositions = Positions.reading.get()
        if (outerPositions != null) Positions.reading.set(null)
        try {
            return TypeSharing.read {
                val input = In(buf, off, off + len, TypeSharing.reading.get(), false)
                input.rawHashes = format != SUB_TEXT
                if (format == SUB_TABLES) input.useTable()
                val value = Reader(input).decodeSerializableValue(TYPED_EXPR)
                check(input.at == input.end) { "a deferred compact binary value with ${input.end - input.at} bytes left over" }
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
        /** Each identity's number in the table, in the order first written. */
        val hashes = HashMap<String, Int>()
        val table = ArrayList<String>()

        /** An identity's number in the table, entered when first met. */
        fun entry(hex: String): Int = hashes[hex] ?: table.size.also { hashes[hex] = it; table.add(hex) }

        /** A hash: its table number plus one; or 0 and its text, for one that is not 64 lowercase hex digits. */
        fun hash(hex: String) {
            if (isHexId(hex)) varint(entry(hex) + 1) else { byte(0); string(hex) }
        }

        /** The table: each identity's width and bytes, in number order, then the entries' length and count (4 bytes each). */
        fun table() {
            val start = n
            for (hex in table) {
                val w = hex.length / 2
                room(1 + w); buf[n++] = w.toByte()
                for (i in 0 until w) buf[n++] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
            }
            fixed((n - start).toLong(), 4)
            fixed(table.size.toLong(), 4)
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

        /**
         * A string: its number, plus one (plus two with a table), when written before; else 0, then its UTF-8 length
         * and bytes. With a table, one that is an identity is 1 and the identity's table number.
         */
        fun string(s: String) {
            if (rawHashes && isHexId(s)) { byte(1); varint(entry(s)); return }
            val known = strings[s]
            if (known != null) { varint(known + if (rawHashes) 2 else 1); return }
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

    private class In(val buf: ByteArray, var at: Int, var end: Int, val types: ArrayList<MezzeType>?, val positions: Boolean) {
        val strings = ArrayList<String>()
        var rawHashes = false
        val hashes = ArrayList<Hash>()
        /** With a table ([VERSION_TABLES]): where it starts, and each entry read once, as text and as a [Hash]. */
        var tableAt = -1
        private var table: Table? = null
        private var tableHex: Array<String?> = EMPTY_STRINGS
        private var tableHashes: Array<Hash?> = EMPTY_HASHES

        /** The value's table is after it: the value ends where the table starts. */
        fun useTable() {
            val t = tableOf(buf, at, end)
            table = t; tableAt = t.start; end = t.start
            tableHex = arrayOfNulls(t.count); tableHashes = arrayOfNulls(t.count)
        }

        fun entryHex(i: Int): String {
            if (i < 0 || i >= tableHex.size) throw IllegalStateException("a compact binary value names table entry $i of ${tableHex.size}")
            return tableHex[i] ?: table!!.let { hexOf(buf, it.at(i), it.width(i)) }.also { tableHex[i] = it }
        }

        fun hash(): Hash {
            val n = varint()
            if (tableAt >= 0) {
                if (n == 0) return Hash(string())
                return tableHashes[n - 1] ?: Hash(entryHex(n - 1)).also { tableHashes[n - 1] = it }
            }
            if (n >= 2) return hashes.getOrNull(n - 2) ?: throw IllegalStateException("a compact binary value names hash ${n - 2} before writing it")
            val h = if (n == 0) {
                if (at + 32 > end) throw IllegalStateException("a compact binary hash runs past the value")
                val v = Hash(hexOf(buf, at, 32))
                at += 32
                v
            } else Hash(string())
            hashes.add(h)
            return h
        }

        fun byte(): Int {
            if (at >= end) throw IllegalStateException("a compact binary value ends early")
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
            if (tableAt >= 0) {
                if (n == 1) return entryHex(varint())
                if (n > 1) return strings.getOrNull(n - 2) ?: throw IllegalStateException("a compact binary value names string ${n - 2} before writing it")
            } else if (n > 0) return strings.getOrNull(n - 1) ?: throw IllegalStateException("a compact binary value names string ${n - 1} before writing it")
            val len = varint()
            if (len < 0 || at + len > end) throw IllegalStateException("a compact binary string runs past the value")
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
                    if (raw != null && (out.rawHashes || d.format == SUB_TEXT)) {
                        if (out.rawHashes) out.byte(d.format)
                        out.varint(d.len); out.room(d.len)
                        System.arraycopy(raw, d.off, out.buf, out.n, d.len); out.n += d.len
                    } else {
                        if (out.rawHashes) out.byte(SUB_TABLES)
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
    private val EMPTY_STRINGS = arrayOfNulls<String>(0)
    private val EMPTY_HASHES = arrayOfNulls<Hash>(0)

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
            if (rawHashes) out.table()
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
                    val format = if (input.rawHashes) input.byte() else SUB_TEXT
                    val len = input.varint()
                    if (len < 0 || input.at + len > input.end) throw IllegalStateException("a compact binary deferred value runs past the value")
                    com.mezze.language.typedast.DeferredExpr.ofBytes(input.buf, input.at, len, params, format).also { input.at += len } as T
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
