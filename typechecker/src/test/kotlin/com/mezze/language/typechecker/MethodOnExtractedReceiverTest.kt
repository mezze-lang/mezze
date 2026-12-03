package com.mezze.language.typechecker

import com.mezze.language.ast.prettyPrintType
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A method call on a receiver that was EXTRACTED from a record — by field
 * access (`r.n.m {}`), a destructuring `let`, a record-pattern match, or a
 * variant-payload pattern — must carry the same "receiver has this method"
 * requirement onto the extracted field as it does for a directly-bound
 * parameter (`{ y } -> y.m {}` infers `{ y: { m: {} -> 'a } }`).
 *
 * The bug this guards (2026-09-06): the requirement was DROPPED specifically for
 * a KNOWN/resolvable method name (`to_str`, which has real per-type stdlib
 * functions + InspectIR auto-derivation) when the receiver was extracted —
 * `r.n.to_str {}` inferred `{ r: { n: 'a } } -> Str`, leaving `n` unconstrained.
 * A value with no `to_str` (a function) was then accepted and CRASHED at runtime
 * (NativeTypeMismatchException). An UNKNOWN method name (`say_name`) kept the
 * refinement correctly in the same positions, which is the reference behavior.
 *
 * Key discovery captured by these tests: the bug is NOT about extraction in
 * general (say_name extracts fine) and NOT about the specific name `to_str`
 * conceptually — it is the CONCRETE/InspectIR resolution path (taken for a
 * method name that has real candidates) failing to constrain an extracted
 * receiver. So the matrix below is method-name × receiver-position.
 */
class MethodOnExtractedReceiverTest {
    private lateinit var parser: MezzeParser
    private lateinit var tc: TypeChecker

    @BeforeEach fun s() {
        ModuleResolver.clearCache(); TypeChecker.clearCache()
        parser = MezzeParser(); tc = TypeChecker()
    }

    private fun typeOf(name: String, src: String): String? {
        val r = tc.typeCheck(parser.parseParsedModule(src.trimIndent(), "t.mz"), Paths.get("."), enablePrelude = true)
        return r.getVariableType(name)?.let { prettyPrintType(it) }
    }
    private fun err(src: String): String? =
        try { tc.typeCheck(parser.parseParsedModule(src.trimIndent(), "t.mz"), Paths.get("."), enablePrelude = true); null }
        catch (e: TypeCheckError) { e.message }

    // ── reference behavior: a top-level param is constrained (both names) ──────

    @Test fun `to_str on a top-level param constrains it`() {
        val t = typeOf("x", "let x = { y } -> y.to_str {}")
        assertNotNull(t)
        assertTrue(t!!.contains("to_str"),
            "top-level receiver must require to_str; got: $t")
    }

    @Test fun `unknown method on a top-level param constrains it`() {
        val t = typeOf("x", "let x = { y } -> y.say_name {}")
        assertNotNull(t)
        assertTrue(t!!.contains("say_name"),
            "top-level receiver must require say_name; got: $t")
    }

    // ── the core matrix: extracted receiver must be constrained for to_str too ─

    @Test fun `to_str on a field-accessed receiver constrains the field`() {
        val t = typeOf("x", "let x = { r } -> r.n.to_str {}")
        assertNotNull(t)
        // `n` must require to_str — NOT be a bare var. The reference is say_name,
        // which produces `{ r: { n: { say_name: {} -> 'a } } }`.
        assertTrue(t!!.contains("to_str"),
            "extracted field receiver must require to_str, not be unconstrained; got: $t")
    }

    @Test fun `to_str on a let-destructured receiver constrains the field`() {
        val t = typeOf("x", """
            let x = { r } -> do
              let { n } = r
              n.to_str {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("to_str"),
            "let-destructured receiver must require to_str; got: $t")
    }

    @Test fun `to_str on a record-pattern-matched receiver constrains the field`() {
        val t = typeOf("x", """
            let x = { r } -> match r is
              { n } -> n.to_str {}
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("to_str"),
            "record-pattern receiver must require to_str; got: $t")
    }

    @Test fun `to_str on a variant-payload receiver constrains the payload field`() {
        val t = typeOf("show", """
            let show = { qty } -> match qty is
              Grams { n } -> n.to_str {}
              other -> "u"
        """)
        assertNotNull(t)
        assertTrue(t!!.contains("to_str"),
            "variant-payload receiver must require to_str; got: $t")
    }

    // ── soundness: a receiver with no to_str is REJECTED in every position ─────

    @Test fun `a function passed as a field-accessed to_str receiver is rejected`() {
        val e = err("""
            let x = { r } -> r.n.to_str {}
            let bad = x { r = { n = ({} -> {}) } }
        """)
        assertNotNull(e, "a function has no to_str — must be a compile error, not a runtime crash")
    }

    @Test fun `a function passed to a let-destructured to_str receiver is rejected`() {
        val e = err("""
            let x = { r } -> do
              let { n } = r
              n.to_str {}
            let bad = x { r = { n = ({} -> {}) } }
        """)
        assertNotNull(e, "function receiver via let-destructure must be rejected")
    }

    @Test fun `a function passed to a record-pattern to_str receiver is rejected`() {
        val e = err("""
            let x = { r } -> match r is
              { n } -> n.to_str {}
            let bad = x { r = { n = ({} -> {}) } }
        """)
        assertNotNull(e, "function receiver via record pattern must be rejected")
    }

    @Test fun `a function passed to a variant-payload to_str receiver is rejected`() {
        val e = err("""
            let show = { qty } -> match qty is
              Grams { n } -> n.to_str {}
              other -> "u"
            let bad = show { qty = Grams { n = ({} -> {}) } }
        """)
        assertNotNull(e, "function receiver via variant payload must be rejected")
    }

    // ── a method on a receiver nothing in the function determines is resolved at the call ──
    //
    // `.to_str {}` on a receiver whose type the function does not know asks for "something
    // with a `to_str`", and the call says what: an Int has `to_str`, so the call is typed
    // with Int's — whether the receiver is a parameter, a field of one, or bound by a
    // pattern, and whether the call is the module's expression or under a `let`. No
    // annotation is needed. A value with no such method (a function) is still refused,
    // above. This is the new core's rule; the current core refused the Int under `let`
    // and accepted it as the module's expression.

    private fun underNew(src: String): String? = com.mezze.language.typechecker.core.CoreSwitch.watching(com.mezze.language.typechecker.core.CoreSwitch.Mode.NEW, {}) { err(src) }

    @Test fun `an Int is accepted for a to_str receiver that is a parameter or a field of one`() {
        assertNull(underNew("let x = { y } -> y.to_str {}\nlet r = x { y = 5 }"), "Int has to_str: resolved at the call")
        assertNull(underNew("""
            let x = { r } -> r.n.to_str {}
            let ok = x { r = { n = 400 } }
        """), "the same through a field")
    }

    @Test fun `an Int payload is accepted for a pattern-bound to_str receiver, under let and as the module's expression`() {
        val show = """
            let show = { qty } -> match qty is
              Grams { n } -> n.to_str {}
              other -> "u"
        """.trimIndent()
        assertNull(underNew(show + "\nlet ok = show { qty = Grams { n = 400 } }"), "under a let")
        assertNull(underNew(show + "\nshow { qty = Grams { n = 400 } }"), "as the module's expression")
        assertNull(underNew("""
            let x = { r } -> do
              let { n } = r
              n.to_str {}
            let ok = x { r = { n = 400 } }
        """), "let-destructured")
    }

    @Test fun `a method the passed type does not have is refused at the call`() {
        assertNotNull(underNew("let x = { y } -> y.to_upper {}\nlet r = x { y = 5 }"), "Int has no to_upper")
        // A method other than the derived `to_str`/`to_dbg` is still refused at the call even where the passed type has
        // it: the compiled call cannot find it on the value (#216). Lifting this needs the call compiled per caller.
        assertNotNull(underNew("let x = { y } -> y.abs {}\nlet r = x { y = 5 }"), "abs is not found on the value at runtime")
    }

    // ── the explicit int::to_str form is how you stringify a concrete Int ─────

    @Test fun `int to_str free function on a payload field is accepted`() {
        assertNull(err("""
            use std::int
            let show = { qty } -> match qty is
              Grams { n } -> int::to_str { n = n }
              other -> "u"
            let ok = show { qty = Grams { n = 400 } }
        """), "int::to_str { n = n } is the explicit, correct way to stringify an Int payload")
    }

    // ── the unknown-name reference cases keep working in extracted positions ──

    @Test fun `unknown method on a field-accessed receiver constrains the field`() {
        val t = typeOf("x", "let x = { r } -> r.n.say_name {}")
        assertNotNull(t)
        assertTrue(t!!.contains("say_name"),
            "reference: unknown method already refines the extracted field; got: $t")
    }
}
