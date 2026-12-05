@file:OptIn(kotlinx.serialization.InternalSerializationApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package com.mezze.language.ast

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SealedClassSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.builtins.serializer

/**
 * Types written once, however often they occur.
 *
 * A checked module carries a type on every expression, and declared types are
 * carried expanded, so the same large types recur thousands of times: a checked
 * 500-line module was 2.5 MB, `std::syntax`'s 188 MB, and reading them back was
 * most of a cached run. Inside [write], the first occurrence of a type is written
 * in full and numbered, and every later EQUAL one as its number; inside [read],
 * numbers are resolved to the one object they name. Outside both, types are
 * written as they always were — JSON and every other caller are unaffected.
 *
 * Numbering is post-order on both sides — a type is numbered once its parts
 * are — so the writer and the reader agree without writing a table.
 */
object TypeSharing {
    internal val writing = ThreadLocal<Table?>()

    /**
     * Written types by number: by OBJECT first — the same object recurs far more
     * often than an equal copy, and comparing two large equal types is a walk of
     * both — then by equality, which finds the copies.
     */
    internal class Table {
        private val byObject = java.util.IdentityHashMap<MezzeType, Int>()
        private val byValue = HashMap<Int, Any>()
        private var next = 0

        /** Pairs of objects found equal: two equal types built as graphs share their parts, and comparing them part by part
         *  without remembering compared each shared part once per place it is held — doubling per level. */
        private val equalTo = java.util.IdentityHashMap<MezzeType, MezzeType>()

        operator fun get(type: MezzeType): Int? =
            byObject[type] ?: equal(type)?.let { byObject[it] }?.also { byObject[type] = it }

        fun add(type: MezzeType) {
            val n = next++
            byObject[type] = n
            if (equal(type) != null) return
            val h = type.hashCode()
            when (val at = byValue[h]) {
                null -> byValue[h] = type
                is MezzeType -> byValue[h] = arrayListOf(at, type)
                else -> @Suppress("UNCHECKED_CAST") (at as ArrayList<MezzeType>).add(type)
            }
        }

        /** The type written before that equals [type], if one was. */
        private fun equal(type: MezzeType): MezzeType? = when (val at = byValue[type.hashCode()]) {
            null -> null
            is MezzeType -> at.takeIf { same(type, it) }
            else -> @Suppress("UNCHECKED_CAST") (at as ArrayList<MezzeType>).firstOrNull { same(type, it) }
        }

        /** [MezzeType.equals], remembering what it found equal (see [equalTo]). */
        private fun same(a: MezzeType, b: MezzeType): Boolean {
            if (a === b) return true
            if (a.hashCode() != b.hashCode()) return false
            if (equalTo[a] === b) return true
            val eq = when {
                a is MezzeType.RecordType && b is MezzeType.RecordType ->
                    a.rowVar == b.rowVar && a.identity == b.identity && a.fields.size == b.fields.size &&
                        a.fields.all { (k, v) -> b.fields[k]?.let { same(v, it) } == true }
                a is MezzeType.VariantType && b is MezzeType.VariantType ->
                    a.rowVar == b.rowVar && a.identity == b.identity && a.ascriptionWall == b.ascriptionWall &&
                        a.constructors.size == b.constructors.size &&
                        a.constructors.all { (k, v) -> b.constructors.containsKey(k) && b.constructors[k].let { w -> if (v == null) w == null else w != null && same(v, w) } } &&
                        sameList(a.typeArgs, b.typeArgs)
                a is MezzeType.FunctionType && b is MezzeType.FunctionType ->
                    same(a.paramType, b.paramType) && same(a.returnType, b.returnType) && a.effects == b.effects && a.abilityConstraints == b.abilityConstraints
                a is MezzeType.TypeApplication && b is MezzeType.TypeApplication ->
                    a.constructor == b.constructor && a.identity == b.identity && sameList(a.args, b.args)
                a is MezzeType.NewtypeType && b is MezzeType.NewtypeType ->
                    a.name == b.name && a.constructor == b.constructor && a.identity == b.identity && same(a.wrappedType, b.wrappedType)
                else -> a == b
            }
            if (eq) equalTo[a] = b
            return eq
        }

        private fun sameList(a: List<MezzeType>, b: List<MezzeType>): Boolean =
            a.size == b.size && a.indices.all { same(a[it], b[it]) }
    }
    internal val reading = ThreadLocal<ArrayList<MezzeType>?>()

    /**
     * The file of the location last written, or read, in this scope. A location
     * in the same file writes no file at all ([Loc]'s serializer): every node of
     * a module carries one, and its file's full path was a fifth of the bytes a
     * checked module was written as.
     */
    internal val lastFile = ThreadLocal<Array<String?>?>()

    /** Run [body] writing types shared; the bytes must be read inside [read]. */
    fun <T> write(body: () -> T): T {
        val outer = writing.get()
        val outerFile = lastFile.get()
        writing.set(Table())
        lastFile.set(arrayOfNulls(1))
        try { return body() } finally { writing.set(outer); lastFile.set(outerFile) }
    }

    /** Run [body] reading types written inside [write]. */
    fun <T> read(body: () -> T): T {
        val outer = reading.get()
        val outerFile = lastFile.get()
        reading.set(ArrayList())
        lastFile.set(arrayOfNulls(1))
        try { return body() } finally { reading.set(outer); lastFile.set(outerFile) }
    }
}

/** [MezzeType]'s serializer: the sealed one, writing shared inside [TypeSharing]. */
object MezzeTypeSerializer : KSerializer<MezzeType> {
    // Nothing encodes a MezzeType as JSON (diagnostics print it), so the
    // `typeKind` discriminator the interface declares never applies.
    internal val plain: KSerializer<MezzeType> = SealedClassSerializer(
        "com.mezze.language.ast.MezzeType",
        MezzeType::class,
        arrayOf(
            MezzeType.IntType::class, MezzeType.FloatType::class, MezzeType.StringType::class,
            MezzeType.FracType::class, MezzeType.CharType::class, MezzeType.BytesType::class,
            MezzeType.VarType::class, MezzeType.RecordType::class, MezzeType.VariantType::class,
            MezzeType.NewtypeType::class, MezzeType.TypeApplication::class, MezzeType.FunctionType::class,
            MezzeType.EffectRow::class,
        ),
        arrayOf(
            MezzeType.IntType.serializer(), MezzeType.FloatType.serializer(), MezzeType.StringType.serializer(),
            MezzeType.FracType.serializer(), MezzeType.CharType.serializer(), MezzeType.BytesType.serializer(),
            MezzeType.VarType.serializer(), MezzeType.RecordType.serializer(), MezzeType.VariantType.serializer(),
            MezzeType.NewtypeType.serializer(), MezzeType.TypeApplication.serializer(), MezzeType.FunctionType.serializer(),
            MezzeType.EffectRow.serializer(),
        ),
    )

    override val descriptor: SerialDescriptor = plain.descriptor

    /** A shared type: `r`, the number of one written before, or -1 and `t`, the type in full. */
    private val shared: SerialDescriptor = buildClassSerialDescriptor("com.mezze.language.ast.SharedMezzeType") {
        element("r", Int.serializer().descriptor)
        element("t", plain.descriptor, isOptional = true)
    }

    override fun serialize(encoder: Encoder, value: MezzeType) {
        val table = TypeSharing.writing.get() ?: return plain.serialize(encoder, value)
        val number = table[value]
        encoder.encodeStructure(shared) {
            if (number != null) {
                encodeIntElement(shared, 0, number)
            } else {
                encodeIntElement(shared, 0, -1)
                encodeSerializableElement(shared, 1, plain, value)
                table.add(value)
            }
        }
    }

    override fun deserialize(decoder: Decoder): MezzeType {
        val table = TypeSharing.reading.get() ?: return plain.deserialize(decoder)
        return decoder.decodeStructure(shared) {
            var number = -1
            var type: MezzeType? = null
            while (true) {
                when (val i = decodeElementIndex(shared)) {
                    0 -> number = decodeIntElement(shared, 0)
                    1 -> type = decodeSerializableElement(shared, 1, plain)
                    CompositeDecoder.DECODE_DONE -> break
                    else -> error("unexpected element $i in a shared type")
                }
            }
            if (number >= 0) table[number] else (type ?: error("a shared type with neither a number nor a type")).also { table.add(it) }
        }
    }
}
