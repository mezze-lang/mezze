package com.mezze.language.typedast

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A `let`'s value, decoded from its bytes when first read.
 *
 * A checked module read back from the store is read for its declarations' heads
 * — name, scheme, location, identity — far more often than for their bodies:
 * lowering an edit reads the bodies only of what it lowers again. In the compact
 * binary form ([com.mezze.language.ast.CompactBinary]) a value is written as a
 * value of its own, its bytes kept as read (a slice of the module's bytes, no
 * copy) until something asks for it. Everywhere else it is the value itself.
 *
 * Its head — whether it is a lambda and, if so, its parameters' names — is known
 * without decoding: it is written beside the bytes.
 */
class DeferredExpr private constructor(
    @Volatile private var value: TypedExpr?,
    internal val buf: ByteArray?,
    internal val off: Int,
    internal val len: Int,
    /** A lambda's parameter names; null for any other value. */
    val paramNames: List<String>?,
    /** Whether [buf]'s hashes are written raw (CompactBinary's raw-hash form). */
    internal val rawHashes: Boolean,
) {
    constructor(value: TypedExpr) : this(value, null, 0, 0, (value as? TypedLambda)?.params?.map { it.name }, false)

    val isLambda: Boolean get() = paramNames != null

    /** The value: decoded from its bytes the first time it is asked for. */
    fun get(): TypedExpr {
        value?.let { return it }
        val v = com.mezze.language.ast.CompactBinary.decodeDeferred(buf!!, off, len, rawHashes)
        observer?.invoke()
        value = v
        return v
    }

    /** Whether the value is in memory: made so, or decoded. */
    val decoded: Boolean get() = value != null

    internal companion object {
        fun ofBytes(buf: ByteArray, off: Int, len: Int, paramNames: List<String>?, rawHashes: Boolean) = DeferredExpr(null, buf, off, len, paramNames, rawHashes)

        /** Called after each decode: for tests and measurement only. */
        @Volatile var observer: (() -> Unit)? = null
    }
}

/** Measuring what decodes a deferred value. Never set outside tests and measurement. */
object DeferredExprs {
    fun observe(f: (() -> Unit)?) { DeferredExpr.observer = f }
}

/** Writes a [DeferredExpr] as its value; the compact binary form special-cases it. */
object DeferredExprSerializer : KSerializer<DeferredExpr> {
    private val inner: KSerializer<TypedExpr> get() = TypedExpr.serializer()
    override val descriptor: SerialDescriptor get() = inner.descriptor
    override fun serialize(encoder: Encoder, value: DeferredExpr) = encoder.encodeSerializableValue(inner, value.get())
    override fun deserialize(decoder: Decoder): DeferredExpr = DeferredExpr(decoder.decodeSerializableValue(inner))
}
