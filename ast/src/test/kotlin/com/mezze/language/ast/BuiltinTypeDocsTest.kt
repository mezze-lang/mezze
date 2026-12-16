package com.mezze.language.ast

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Every type name the compiler reserves says what it is: hover and the reserved-name diagnostic both read it. */
class BuiltinTypeDocsTest {
    @Test
    fun `every reserved type name has a doc`() {
        val missing = BuiltinTypes.reservedTypeNames.filter { BuiltinTypeDocs.of(it) == null }
        assertTrue(missing.isEmpty(), "built-in types with nothing to say: $missing")
    }

    @Test
    fun `a doc's shape is the type as a declaration reads`() {
        assertTrue(BuiltinTypeDocs.of("Option")!!.shape == "Option 'a : | Some { val: 'a }, None |")
        assertTrue(BuiltinTypeDocs.of("Map")!!.shape == "Map 'k 'v")
        assertTrue(BuiltinTypeDocs.of("Int")!!.shape == "Int")
    }
}
