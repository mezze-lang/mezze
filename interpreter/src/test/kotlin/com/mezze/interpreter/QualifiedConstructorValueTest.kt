package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * `m::Tag` written as a value. A constructor belongs to no module (spec 7.2), so `json::JNull` is the tag `JNull`,
 * exactly as `json::JString { val = "x" }` is the tag `JString` with its payload. It used to be bound to a fresh type
 * variable — a value of ANY type — so passing it where an unrelated closed variant was expected type-checked and the
 * program died at run time with I0004 "Global hash not found". `m::Type` is a type, and is refused as a value.
 */
class QualifiedConstructorValueTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun errorFrom(src: String): String? =
        runCatching { MezzeTestHelper.run(src.trimIndent()) }.exceptionOrNull()?.message

    @Test
    fun `a qualified constructor passed where an unrelated closed variant is expected is refused`() {
        val e = errorFrom(
            """
            use std::codec::json
            type Answer = | Yes, No |
            let f: { j: Answer } -> Int = { j } ->
              match j is
                Yes -> 1
                No -> 0
            f { j = json::JNull }
            """,
        )
        assertTrue(e != null && "`j` must be Answer, but this is Json" in e, "expected a type error, not I0004 at run time; got: $e")
    }

    /**
     * The tag's group is the declaration that claims it, read by identity: converted by its NAME it became this
     * module's `Json`, the program type-checked, and the match died with "no variant tag matched".
     */
    @Test
    fun `a constructor of another module's type is not a value of a local type of the same name`() {
        val e = errorFrom(
            """
            use std::codec::json
            type Json = | Yes, No |
            let f: { j: Json } -> Int = { j } ->
              match j is
                Yes -> 1
                No -> 0
            f { j = json::JNull }
            """,
        )
        assertTrue(e != null && "but this is json::Json" in e, "expected a type error, not a stuck match; got: $e")
    }

    @Test
    fun `a qualified constructor is the constructor`() {
        assertEquals(
            "null",
            MezzeTestHelper.run(
                """
                use std::codec::json
                let v = json::JNull
                json::to_str { json = v }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `a qualified type is not a value`() {
        val e = errorFrom(
            """
            use std::codec::json
            let v = json::Json
            1
            """,
        )
        assertTrue(e?.contains("'json::Json' is a type, not a value") == true, "got: $e")
    }
}
