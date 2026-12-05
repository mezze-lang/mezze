package com.mezze.language.cli.commands

import com.mezze.language.store.StoreSerialization
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A built app's closure is serialized element by element on every core; the
 * bytes must be the ones encoding the whole list gives — the app's CBOR is a
 * cache key (the native-image cache) and what the runtime decodes.
 */
class FunctionIRListEncodingTest {

    @Test
    fun `the parallel encoding of a closure is the whole-list encoding`() {
        // The standard library's lowered functions: thousands, of every shape the
        // lowering emits.
        val fns = com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions.values
            .sortedBy { it.hash.hex }
        check(fns.size > 1000) { "expected the stdlib's lowered functions, got ${fns.size}" }
        val whole = StoreSerialization.serializeFunctionIRListSequential(fns)
        val parallel = StoreSerialization.serializeFunctionIRList(fns)
        assertArrayEquals(whole, parallel)
        assertEquals(fns.map { it.hash }, StoreSerialization.deserializeFunctionIRList(parallel).map { it.hash })
    }

    @Test
    fun `a short list and an empty one encode as before`() {
        val fns = com.mezze.language.typechecker.PrecompiledStdlib.preloweredFunctions.values.take(3)
        assertArrayEquals(StoreSerialization.serializeFunctionIRListSequential(fns), StoreSerialization.serializeFunctionIRList(fns))
        assertArrayEquals(StoreSerialization.serializeFunctionIRListSequential(emptyList()), StoreSerialization.serializeFunctionIRList(emptyList()))
    }
}
