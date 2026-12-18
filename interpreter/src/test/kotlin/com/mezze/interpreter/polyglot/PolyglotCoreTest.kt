package com.mezze.interpreter.polyglot

import com.mezze.interpreter.MezzeTestHelper
import com.mezze.interpreter.values.MezzeForeign
import com.mezze.interpreter.values.MezzeVariant
import com.mezze.language.typechecker.TypeCheckError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Integration tests for std::polyglot::core + std::polyglot::jvm under the
 * ERROR-CARRYING-FOREIGN model.
 *
 * A `JvmForeign` is a "try": either a live guest handle or a carried
 * `InteropError`. Value verbs (`get`/`new`/`method`/`at`/…) return a
 * `JvmForeign` and short-circuit an errored one, so chains flow with no `Result`
 * between steps. A `Result` appears only at a CROSSING — a coercion
 * (`int`/`float`/`str`/`bool`), `is_null`, `type_name`, `len` (Int), `to_seq`
 * (seq), `has` (Bool). So:
 *   - to check a value, cross it and match the `Result`;
 *   - to check an intermediate foreign is live/errored, use assertLive/assertErrored.
 *
 * MezzeTestHelper builds a Context with allowAllAccess(true), so JVM host class
 * lookup is enabled out of the box.
 */
class PolyglotCoreTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
    }

    private fun eval(source: String): Any = MezzeTestHelper.run(source)

    private fun assertOk(result: Any): MezzeVariant {
        assertTrue(result is MezzeVariant, "Expected MezzeVariant, got $result (${result.javaClass})")
        val v = result as MezzeVariant
        assertTrue(v.isOk, "Expected Ok variant, got tag=${v.tag}")
        return v
    }

    private fun assertErr(result: Any): MezzeVariant {
        assertTrue(result is MezzeVariant, "Expected MezzeVariant, got $result (${result.javaClass})")
        val v = result as MezzeVariant
        assertTrue(v.isErr, "Expected Err variant, got tag=${v.tag}")
        return v
    }

    /** A live (non-errored) foreign — the value verbs' success shape. */
    private fun assertLive(result: Any): MezzeForeign {
        assertTrue(result is MezzeForeign, "Expected MezzeForeign, got $result (${result.javaClass})")
        val f = result as MezzeForeign
        assertFalse(f.isErrored(), "Expected a LIVE foreign, but it carries an error: ${f.carriedError}")
        return f
    }

    /** An errored foreign — a value verb that failed but hasn't been crossed yet. */
    private fun assertErrored(result: Any): MezzeForeign {
        assertTrue(result is MezzeForeign, "Expected MezzeForeign, got $result (${result.javaClass})")
        val f = result as MezzeForeign
        assertTrue(f.isErrored(), "Expected an ERRORED foreign, but it is live: ${f.delegate}")
        return f
    }

    // ==================== Primitive round-trips (constructors pure; coercions cross) ====================

    @Test
    fun `JvmForeign from_int round-trips through int`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            let f = from_int { val = 42 }
            f.int{}
            """.trimIndent()
        )
        assertEquals(42L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `JvmForeign from_float round-trips through float`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_float }
            let f = from_float { val = 3.14 }
            f.float{}
            """.trimIndent()
        )
        assertEquals(3.14, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `JvmForeign from_str round-trips through str`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_str }
            let f = from_str { val = "hello" }
            f.str{}
            """.trimIndent()
        )
        assertEquals("hello", assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `JvmForeign from_bool round-trips through bool`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_bool }
            let f = from_bool { val = True }
            f.bool{}
            """.trimIndent()
        )
        assertEquals(true, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `null_val is_null crosses to Ok True`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ null_val }
            let f = null_val {}
            f.is_null{}
            """.trimIndent()
        )
        assertEquals(true, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `non-null JvmForeign is_null crosses to Ok False`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            let f = from_int { val = 7 }
            f.is_null{}
            """.trimIndent()
        )
        assertEquals(false, assertOk(result).getPayloadFieldByName("val"))
    }

    // ==================== Errors: carried in the foreign, surfaced at the crossing ====================

    @Test
    fun `int on a string foreign crosses to Err`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_str }
            from_str { val = "not-a-number" }.int{}
            """.trimIndent()
        )
        assertErr(result)
    }

    @Test
    fun `get of a missing member yields an errored foreign`() {
        // `.get{}` yields a JvmForeign that CARRIES the error — no Result yet.
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            from_int { val = 5 }.get { name = "does_not_exist" }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `an errored foreign short-circuits the next verb and surfaces at the coercion`() {
        // get(missing) -> errored foreign; .method{} passes it through untouched;
        // .int{} finally crosses it to Err. Proves short-circuit + deferred surface.
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            from_int { val = 5 }
              .get { name = "does_not_exist" }
              .method { name = "toString", args = [] }
              .int {}
            """.trimIndent()
        )
        assertErr(result)
    }

    // ==================== eval_helper (error paths; no guest language on this classpath) ====================
    //
    // The CACHING half needs a real guest and is checked against GraalPy by
    // bench/cases/polyglot_python row 7 (python `is` on two eval_helper results, and on
    // two eval_in results as the control). What can be pinned here is that eval_helper
    // fails exactly as eval_in does, so switching a provider between them cannot change
    // which programs error.

    @Test
    fun `eval_helper on a foreign with no inner context is an errored foreign, as eval_in is`() {
        val helper = eval(
            """
            use std::polyglot::jvm::{ from_int }
            use std::polyglot::core::{ Polyglot, Runtime }
            perform Runtime in Polyglot.eval_helper { ctx = from_int { val = 5 }, source = "1" }
            """.trimIndent()
        )
        val plain = eval(
            """
            use std::polyglot::jvm::{ from_int }
            use std::polyglot::core::{ Polyglot, Runtime }
            perform Runtime in Polyglot.eval_in { ctx = from_int { val = 5 }, source = "1" }
            """.trimIndent()
        )
        assertErrored(helper)
        assertErrored(plain)
    }

    @Test
    fun `eval_helper passes an errored receiver through untouched`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            use std::polyglot::core::{ Polyglot, Runtime }
            perform Runtime in Polyglot.eval_helper {
              ctx = from_int { val = 5 }.get { name = "does_not_exist" },
              source = "1",
            }
            """.trimIndent()
        )
        assertErrored(result)
    }

    // ==================== packed scalar seqs ====================

    @Test
    fun `box_packed_ints is 8 little-endian bytes per element, one char each`() {
        // 1, 256, -1 -> 01 00.. | 00 01 00.. | ff x8. A guest reads this with
        // frombuffer(dtype='<i8'); the layout is the whole contract, so it is pinned.
        val f = assertLive(eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime }
            perform Runtime in Polyglot.box_packed_ints { vals = [1, 256, 0 - 1], lang = "python" }
            """.trimIndent()
        ))
        val s = f.delegate as String
        val want = intArrayOf(1,0,0,0,0,0,0,0,  0,1,0,0,0,0,0,0,  255,255,255,255,255,255,255,255)
        assertEquals(want.toList(), s.map { it.code })
    }

    @Test
    fun `box_packed_floats carries the IEEE-754 bits, little-endian`() {
        val f = assertLive(eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime }
            perform Runtime in Polyglot.box_packed_floats { vals = [1.0, 0.0 - 2.5], lang = "python" }
            """.trimIndent()
        ))
        val s = f.delegate as String
        fun bytes(d: Double) = (0 until 8).map { ((java.lang.Double.doubleToRawLongBits(d) ushr (8 * it)) and 0xff).toInt() }
        assertEquals(bytes(1.0) + bytes(-2.5), s.map { it.code })
    }

    @Test
    fun `an empty seq packs to an empty string`() {
        val f = assertLive(eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime }
            let none: [Int] = []
            perform Runtime in Polyglot.box_packed_ints { vals = none, lang = "python" }
            """.trimIndent()
        ))
        assertEquals("", f.delegate as String)
    }

    // ==================== JVM host access ====================

    @Test
    fun `jvm class lookup for ArrayList yields a live foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }
            """.trimIndent()
        )
        assertLive(result)
    }

    @Test
    fun `jvm class lookup for a nonexistent class yields an errored foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "com.does.not.Exist_XYZ" }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `jvm ArrayList new yields a live instance foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }.new { args = [] }
            """.trimIndent()
        )
        assertLive(result)
    }

    @Test
    fun `jvm ArrayList empty size crosses to 0`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }
              .new { args = [] }
              .method { name = "size", args = [] }
              .int {}
            """.trimIndent()
        )
        assertEquals(0L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm ArrayList add then size crosses to 1`() {
        // Same-object state (add then size on ONE list) → a function body, where
        // effectful lets are fine (only MODULE-top-level effectful lets are rejected).
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_int }
            let main = {} -> do
              let list = jvm::class { name = "java.util.ArrayList" }.new { args = [] }
              list.method { name = "add", args = [from_int { val = 100 }] }
              list.method { name = "size", args = [] }.int {}
            main {}
            """.trimIndent()
        )
        assertEquals(1L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm StringBuilder append chain flows with no Result between steps`() {
        // StringBuilder.append is fluent (returns the builder), so the whole thing
        // is one JvmForeign chain ending in the `.str{}` crossing.
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_str }
            jvm::class { name = "java.lang.StringBuilder" }
              .new { args = [from_str { val = "a" }] }
              .method { name = "append", args = [from_str { val = "b" }] }
              .method { name = "append", args = [from_str { val = "c" }] }
              .method { name = "toString", args = [] }
              .str {}
            """.trimIndent()
        )
        assertEquals("abc", assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm ArrayList add then read back element crosses to the value`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_int }
            let main = {} -> do
              let list = jvm::class { name = "java.util.ArrayList" }.new { args = [] }
              list.method { name = "add", args = [from_int { val = 42 }] }
              list.at { index = 0 }.int {}
            main {}
            """.trimIndent()
        )
        assertEquals(42L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm ArrayList len crosses to Ok 0 for empty list`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }.new { args = [] }.len{}
            """.trimIndent()
        )
        assertEquals(0L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm invoke of an unknown member yields an errored foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }
              .new { args = [] }
              .method { name = "no_such_method_xyz", args = [] }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `jvm StringBuilder length crosses to 3`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_str }
            jvm::class { name = "java.lang.StringBuilder" }
              .new { args = [from_str { val = "abc" }] }
              .method { name = "length", args = [] }
              .int {}
            """.trimIndent()
        )
        assertEquals(3L, assertOk(result).getPayloadFieldByName("val"))
    }

    // ==================== has (crossing → Result Bool) ====================

    @Test
    fun `has for a known JVM instance method crosses to Ok True`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }.new { args = [] }.has { name = "size" }
            """.trimIndent()
        )
        assertEquals(true, assertOk(result).getPayloadFieldByName("val"))
    }

    // ==================== Jvm effect handler ====================

    @Test
    fun `Jvm effect handler routes class lookup to a live foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ Jvm, JvmHost }
            perform JvmHost in Jvm.class { name = "java.util.ArrayList" }
            """.trimIndent()
        )
        assertLive(result)
    }

    // ==================== type_name (crossing → Result Str) ====================

    @Test
    fun `type_name crosses to a non-empty string`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int }
            from_int { val = 5 }.type_name{}
            """.trimIndent()
        )
        val s = assertOk(result).getPayloadFieldByName("val")
        assertTrue(s is String && s.isNotEmpty(), "Expected a non-empty String, got $s")
    }

    @Test
    fun `class_of on an ArrayList instance yields a live Class foreign`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.ArrayList" }
              .new { args = [] }
              .method { name = "getClass", args = [] }
            """.trimIndent()
        )
        assertLive(result)
    }

    // ==================== JVM end-to-end: HashMap put/get ====================

    @Test
    fun `jvm HashMap put and get with a Mezze string works end-to-end`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_str, from_int }
            let main = {} -> do
              let map = jvm::class { name = "java.util.HashMap" }.new { args = [] }
              map.method { name = "put", args = [from_str { val = "k" }, from_int { val = 99 }] }
              map.method { name = "get", args = [from_str { val = "k" }] }.int {}
            main {}
            """.trimIndent()
        )
        assertEquals(99L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `a long UUID chain flows and crosses to a 36-char string`() {
        // randomUUID() -> toString() is a pure JvmForeign chain; .str{} crosses it.
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.util.UUID" }
              .method { name = "randomUUID", args = [] }
              .method { name = "toString", args = [] }
              .str {}
            """.trimIndent()
        )
        val s = assertOk(result).getPayloadFieldByName("val") as String
        assertEquals(36, s.length, "UUID string should be 36 chars, got '$s'")
    }

    // ==================== Guest containers ====================

    @Test
    fun `jvm_list len crosses to the element count`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int, jvm_list }
            jvm_list { elems = [from_int { val = 7 }, from_int { val = 9 }] }.len {}
            """.trimIndent()
        )
        assertEquals(2L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm_list elements come back in order`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int, jvm_list }
            jvm_list { elems = [from_int { val = 7 }, from_int { val = 9 }] }.at { index = 1 }.int {}
            """.trimIndent()
        )
        assertEquals(9L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `an empty jvm_list is a valid guest list, len crosses to 0`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ jvm_list }
            jvm_list { elems = [] }.len {}
            """.trimIndent()
        )
        assertEquals(0L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `reading past the end yields an errored foreign, not a crash`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_int, jvm_list }
            jvm_list { elems = [from_int { val = 7 }] }.at { index = 5 }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `a built list is accepted as a Java method argument`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ JvmHost, Jvm, from_str, jvm_list }
            let main = {} -> perform JvmHost in do
              let xs = jvm_list { elems = [from_str { val = "a" }, from_str { val = "b" }] }
              Jvm.class { name = "java.util.Arrays" }
                .method { name = "asList", args = [xs] }
                .method { name = "size", args = [] }
                .int {}
            main {}
            """.trimIndent()
        )
        assertEquals(2L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `jvm_dict type_name crosses to a string`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_str, from_int, jvm_dict }
            jvm_dict {
              keys = [from_str { val = "a" }],
              vals = [from_int { val = 1 }],
            }.type_name {}
            """.trimIndent()
        )
        assertOk(result)
    }

    // ==================== size / to_seq ====================

    @Test
    fun `len unifies array length`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_int }
            let main = {} -> do
              let list = jvm::class { name = "java.util.ArrayList" }.new { args = [] }
              list.method { name = "add", args = [from_int { val = 7 }] }
              list.method { name = "add", args = [from_int { val = 8 }] }
              list.len {}
            main {}
            """.trimIndent()
        )
        assertEquals(2L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `len unifies hash length`() {
        val result = eval(
            """
            use std::polyglot::jvm::{ from_str, from_int, jvm_dict }
            jvm_dict {
              keys = [from_str { val = "a" }, from_str { val = "b" }, from_str { val = "c" }],
              vals = [from_int { val = 1 }, from_int { val = 2 }, from_int { val = 3 }],
            }.len {}
            """.trimIndent()
        )
        assertEquals(3L, assertOk(result).getPayloadFieldByName("val"))
    }

    @Test
    fun `to_seq drains a non-array iterable through the iterator protocol`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            use std::polyglot::jvm::{ from_int }
            use std::collections::seq
            let main = {} -> do
              let set = jvm::class { name = "java.util.HashSet" }.new { args = [] }
              set.method { name = "add", args = [from_int { val = 10 }] }
              set.method { name = "add", args = [from_int { val = 20 }] }
              set.method { name = "add", args = [from_int { val = 30 }] }
              match set.to_seq {} is
                Ok  { val = xs }  -> seq::size { xs = xs }
                Err { ... } -> -1
            main {}
            """.trimIndent()
        )
        assertEquals(3L, result)
    }

    // ==================== provider entry pattern + verb routing ====================

    @Test
    fun `language-effect entry pattern - handler buries Runtime around eval_raw, yields an errored foreign`() {
        // The shape every out-of-tree provider uses for its entry: a per-language
        // effect whose handler buries `perform Runtime in Polyglot.eval_raw`. In the
        // error-carrying model the op YIELDS A FOREIGN, so a missing guest language
        // yields an ERRORED foreign (not a crash) — the error surfaces when crossed.
        val result = eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime, Foreign }
            newtype XForeign = Foreign
            effect X where { run: { source: Str } -> XForeign <X> }
            impl X for XHost where {
              run = { source } ->
                perform Runtime in Polyglot.eval_raw { lang = "nonexistent_lang_xyz", source = source }
            }
            perform XHost in X.run { source = "1 + 1" }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `lift turns a live producer foreign into an Ok that pattern-matches`() {
        // REGRESSION: a provider entry point (Js.eval / Python.import / Wasm.load_module)
        // declares `Result XForeign InteropError`, but the producer op underneath
        // (`eval_raw` / `instantiate` / a class lookup) YIELDS A BARE FOREIGN. Returning
        // that foreign directly under a Result signature laundered a non-variant into a
        // Result — and a caller's `match ... is Ok/Err` crashed at runtime with
        // "no variant tag matched". `lift` is the one crossing that materializes a REAL
        // Result from the error-carrying foreign, so the match destructures correctly.
        // Without a correct `lift` the in-guest `match` below would not reach the Ok arm.
        val result = eval(
            """
            use std::polyglot::core::{ Runtime, lift }
            use std::polyglot::jvm as jvm
            match perform Runtime in lift { on = jvm::class { name = "java.util.ArrayList" } } is
              Ok  { ... }   -> "matched-ok"
              Err { ... } -> "matched-err"
            """.trimIndent()
        )
        assertEquals("matched-ok", result)
    }

    @Test
    fun `lift turns an errored producer foreign into an Err that pattern-matches`() {
        // The error half of the same crossing: a producer that failed (here a missing
        // class) comes back as an ERRORED foreign; `lift` surfaces it as `Err`, which
        // the in-guest `match` destructures — no crash, the carried InteropError flows.
        val result = eval(
            """
            use std::polyglot::core::{ Runtime, lift }
            use std::polyglot::jvm as jvm
            match perform Runtime in lift { on = jvm::class { name = "com.does.not.Exist_XYZ" } } is
              Ok  { ... }   -> "matched-ok"
              Err { ... } -> "matched-err"
            """.trimIndent()
        )
        assertEquals("matched-err", result)
    }

    @Test
    fun `a provider entry declared Result cannot launder a bare producer foreign`() {
        // #22 foreign-kind gate: `eval_raw` yields a BARE error-carrying foreign.
        // An entry point that DECLARES `Result XForeign InteropError` but returns that
        // foreign directly used to typecheck — the foreign var laundered into the
        // Result — then crash a caller's `match … is Ok/Err` at runtime with
        // "no variant tag matched". It is now REJECTED at compile time: a foreign
        // handle may not be bound to a structural `Result`. (Fix is `lift`, below.)
        assertThrows(TypeCheckError::class.java) {
            MezzeTestHelper.typeCheck(
                """
                use std::polyglot::core::{ Polyglot, Runtime, Foreign, InteropError }
                newtype XForeign = Foreign
                effect X where { run: { source: Str } -> Result XForeign InteropError <X> }
                impl X for XHost where {
                  run = { source } -> perform Runtime in Polyglot.eval_raw { lang = "js", source = source }
                }
                perform XHost in X.run { source = "1 + 1" }
                """.trimIndent()
            )
        }
    }

    @Test
    fun `the same entry typechecks and runs once it lifts the foreign into a Result`() {
        // The correct form: `lift` crosses the error-carrying foreign to a real
        // `Result`, so the declared return is honest and the caller's match works.
        // (jvm has no source eval, so eval_raw errors → Err — either arm is a valid
        // Str; the point is it TYPECHECKS and the match destructures at runtime.)
        val result = eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime, Foreign, InteropError, lift }
            newtype XForeign = Foreign
            effect X where { run: { source: Str } -> Result XForeign InteropError <X> }
            impl X for XHost where {
              run = { source } ->
                perform Runtime in lift { on = Polyglot.eval_raw { lang = "jvm", source = source } }
            }
            match perform XHost in X.run { source = "1 + 1" } is
              Ok  { ... }   -> "matched-ok"
              Err { ... } -> "matched-err"
            """.trimIndent()
        )
        assertTrue(result == "matched-ok" || result == "matched-err",
            "lifted entry must produce a matchable Result; got $result")
    }

    @Test
    fun `bulk numeric round-trip - jvm_ints boxes a whole seq, to_ints drains it in one crossing`() {
        // #11: box a whole [Int] into a guest array (ONE crossing, no per-element
        // from_int) and drain it back to [Int] (ONE crossing, loop host-side).
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            match jvm::jvm_ints { vals = [10, 20, 30] }.to_ints {} is
              Ok { val = xs } -> match xs is
                [a, b, c] -> a + b + c
                _         -> 0
              Err { ... } -> 0 - 1
            """.trimIndent()
        )
        assertEquals(60L, MezzeTestHelper.asLong(result))
    }

    @Test
    fun `bulk numeric round-trip - jvm_floats boxes and to_floats drains a whole seq`() {
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            match jvm::jvm_floats { vals = [1.5, 2.5] }.to_floats {} is
              Ok { val = xs } -> match xs is
                [a, b] -> a + b
                _      -> 0.0
              Err { ... } -> 0.0 - 1.0
            """.trimIndent()
        )
        assertEquals(4.0, MezzeTestHelper.asDouble(result))
    }

    @Test
    fun `bulk scalar round-trip - jvm_strs boxes and to_strs drains a whole seq`() {
        // #11 extended to Str: the same generic drain (asString host-side) + box.
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            match jvm::jvm_strs { vals = ["x", "y"] }.to_strs {} is
              Ok { val = xs } -> match xs is
                [a, b] -> "$(a)-$(b)"
                _      -> "?"
              Err { ... } -> "err"
            """.trimIndent()
        )
        assertEquals("x-y", result)
    }

    @Test
    fun `bulk scalar round-trip - jvm_bools boxes and to_bools drains a whole seq`() {
        // #11 extended to Bool (asBoolean). Encode both elements as an Int so a
        // mis-ordered / wrong-valued round-trip yields a different number: [True,False] = 2.
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            match jvm::jvm_bools { vals = [True, False] }.to_bools {} is
              Ok { val = xs } -> match xs is
                [a, b] -> (if a then 2 else 0) + (if b then 1 else 0)
                _      -> 0 - 1
              Err { ... } -> 0 - 2
            """.trimIndent()
        )
        assertEquals(2L, MezzeTestHelper.asLong(result))
    }

    @Test
    fun `open_context on an unavailable language yields an errored foreign`() {
        // Guest-language sandbox ENFORCEMENT (allow_io=false blocking IO) is proven
        // via the CLI + a real provider — no guest language is on the unit-test
        // classpath. What's unit-testable here: open_context on a missing language
        // short-circuits to an errored foreign rather than crashing.
        val result = eval(
            """
            use std::polyglot::core::{ Polyglot, Runtime }
            let cfg = { allow_io = True, allow_native = True, allow_create_thread = True,
                        allow_create_process = True, allow_host_class_loading = True,
                        allow_host_lookup = True, allow_polyglot_access = True }
            perform Runtime in Polyglot.open_context { lang = "nonexistent_lang_xyz", config = cfg }
            """.trimIndent()
        )
        assertErrored(result)
    }

    @Test
    fun `verbs route through the Polyglot effect with NO enclosing perform`() {
        // Each JvmForeign verb buries its own `perform Runtime in Polyglot.<op>`, so
        // a whole chain runs with no enclosing perform. Math.PI read via `.get{}`
        // then crossed via `.float{}` — user writes neither `Polyglot.*` nor a `lang`.
        val result = eval(
            """
            use std::polyglot::jvm as jvm
            jvm::class { name = "java.lang.Math" }
              .get { name = "PI" }
              .float {}
            """.trimIndent()
        )
        assertEquals(Math.PI, assertOk(result).getPayloadFieldByName("val"))
    }
}
