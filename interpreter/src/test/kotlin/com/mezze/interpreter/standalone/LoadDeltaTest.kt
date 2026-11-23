package com.mezze.interpreter.standalone

import com.mezze.language.store.StoreSerialization
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.SourceInfo
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A delta LOAD rebuilds, on the runtime's side, exactly the closure the parent
 * would have sent whole: the base, minus what it drops, plus what it ships, in
 * hash order — which is the order a whole closure arrives in.
 */
class LoadDeltaTest {

    private val src = SourceInfo(0, 1, 1, 1, 1)

    private fun fn(hashByte: String, value: Long) = FunctionIR(
        hash = Hash(hashByte.repeat(32)),
        name = "f$hashByte", qualifiedName = "f$hashByte",
        paramSlots = emptyList(), paramNames = emptyList(),
        localSlots = emptyList(), localNames = emptyList(),
        captureSlots = emptyList(), captureNames = emptyList(),
        body = LongLitIR(value, src),
        sourceFile = "app.mz", sourceSection = src,
    )

    @Test
    fun `a delta applied to its base is the whole closure, in hash order`() {
        val base = listOf(fn("aa", 1), fn("bb", 2), fn("dd", 4)).associateBy { it.hash }
        val whole = listOf(fn("aa", 1), fn("cc", 3), fn("dd", 40))
        val rebuilt = RuntimeServer.applyDelta(
            base,
            drop = listOf("bb".repeat(32)),
            shipped = listOf(fn("dd", 40), fn("cc", 3)),
        )
        assertEquals(whole, rebuilt)
    }

    @Test
    fun `a delta survives the trip through the fns file`() {
        // What crosses the process boundary is the CBOR list; decoding it must give
        // back the functions that were shipped, so the merge sees what was sent.
        val shipped = listOf(fn("cc", 3))
        val back = StoreSerialization.deserializeFunctionIRList(StoreSerialization.serializeFunctionIRList(shipped))
        assertEquals(listOf(fn("aa", 1), fn("cc", 3)), RuntimeServer.applyDelta(mapOf(fn("aa", 1).let { it.hash to it }), emptyList(), back))
    }
}
