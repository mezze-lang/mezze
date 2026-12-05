package com.mezze.language.codebase

import com.mezze.language.store.CodeHash
import com.mezze.language.typechecker.PrecompiledStdlib
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * A standard-library function's code hash is worked out over the function and
 * what it names, transitively — never the whole library, which a build hashed
 * whenever a function it lowered named one — and is what hashing the whole
 * library gives it.
 */
class StdlibCodeHashTest {
    @Test
    fun `a library function's code hash from its own closure is the whole library's`() {
        val stdlib = PrecompiledStdlib.preloweredFunctions
        val whole = CodeHash.of(stdlib.values)
        // Spread over the library, so some sample is deep, some shallow, some recursive.
        val sample = stdlib.keys.sortedBy { it.hex }.filterIndexed { i, _ -> i % 97 == 0 }
        org.junit.jupiter.api.Assertions.assertTrue(sample.size > 10, "the library is loaded")
        for (h in sample) assertEquals(whole[h], StorePopulator.stdlibCode(h), "the code hash of ${stdlib.getValue(h).name}")
        assertNull(StorePopulator.stdlibCode(com.mezze.language.typedast.Hash("0".repeat(128))), "a name that is no library function has none")
    }
}
