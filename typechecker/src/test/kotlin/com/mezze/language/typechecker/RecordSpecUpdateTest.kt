package com.mezze.language.typechecker

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Record specification, §11.8–11.9: what a spread produces, and when it is not
 * allowed at all.
 *
 * The rule (USER, 2026-12-12): a spread's result is its SOURCE'S OWN TYPE. It
 * never adds a field (T0203) and never changes one's type (T0201); the fields it
 * does not name are the source's row, carried — learned from use or written
 * (`...`, `...'r`) — so a caller's record comes back whole. Two rows a signature
 * writes are two rows: a spread of one is not the other.
 *
 * And a spread of a NAMED record keeps the name, because the spread names its
 * source and the identity is right there. Without that, named records would be
 * unusable: a spread is the only way to produce a modified one, and an anonymous
 * result reaches no impl.
 */
class RecordSpecUpdateTest : VariantSpecBase() {

    // =============================================== 11.8 spread keeps the name

    /** 11.8 — the result of a spread is still the source's named type. */
    @Test fun `a spread keeps its source's name`() {
        val t = printedType(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let p: Point2 = { x = 1, y = 2 }
            pub let moved = {} -> { ...p, x = 10 }
            $MAIN
            """,
            "moved",
        )
        assertTrue(
            t.contains("Point2"),
            "A spread of a point that moves `x` to another Int is still a point. Acceptance " +
                "alone would not show this — an anonymous result is ALSO accepted by a " +
                "Point2 position, via adoption — so the printed type is the only witness, " +
                "and the difference shows up as which impl the result reaches; got $t",
        )
    }

    /** 11.8 — and it satisfies a position demanding that name. */
    @Test fun `a spread result fits its source's named position`() {
        accepts(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let p: Point2 = { x = 1, y = 2 }
            pub let takes_point = { q: Point2 } -> q.x
            pub let u = {} -> takes_point { q = { ...p, x = 10 } }
            $MAIN
            """,
            "The ordinary use. Pairs with the printed-type test above: this one would pass " +
                "even if the name were lost, which is exactly why both are here.",
        )
    }

    /** 11.8 — a spread may not add a field, which is settled behaviour. */
    @Test fun `a spread may not add a field`() {
        rejects(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let p: Point2 = { x = 1, y = 2 }
            pub let bad = {} -> { ...p, z = 3 }
            $MAIN
            """,
            "T0203",
            "Spread is type-preserving: it updates, it does not extend. Adding `z` would " +
                "produce a record of a different shape, which by 11.8 would then claim to " +
                "be a Point2.",
        )
    }

    // ============================================== 11.9 an open row is carried

    /**
     * 11.9 — A ROW IS CARRIED (USER, 2026-12-12; this section said "not carried",
     * V0714, until then).
     *
     * The hazard the old rule answered was real: a row on a RESULT that answers
     * for fields nobody wrote — `(bump { r = { x = 1, y = 2 } }).zzz` read `'a`.
     * That came from a row pinned open and then left unbound. Carried, the result's
     * row IS the parameter's, so a caller's closed literal binds it and the result
     * is exactly that literal's type: `zzz` is refused, `y` comes back (the test
     * after the next).
     */
    @Test fun `a spread of an inferred source is the source's own type`() {
        val t = printedType(
            """
            use std::int
            pub let bump = { r } -> { ...r, x = r.x + 1 }
            $MAIN
            """,
            "bump",
        )
        // USER RULE 2026-12-12: an unannotated `r` is ANY record with `x`, and the result is exactly `r`'s type —
        // one row, the parameter's, on both sides. (The row is what a caller's record binds: see the next test.)
        assertEquals("{ r: { x: 'a, ...'r } } with NumAdd Int 'a having 'out = 'a -> { x: 'a, ...'r }", t)
    }

    /**
     * The hazard the old closing rule guarded against: a row on a RESULT that answers for any field at all
     * (`(bump { r = { x = 1, y = 2 } }).zzz` read `'a`). The row is the PARAMETER's, so a caller's closed literal
     * binds it, and the result is that literal's type: `zzz` is not a field of it.
     */
    @Test fun `the result of an inferred spread answers only for the caller's fields`() {
        rejects(
            """
            use std::int
            pub let bump = { r } -> { ...r, x = r.x + 1 }
            pub let z = (bump { r = { x = 1, y = 2 } }).zzz
            $MAIN
            """,
            "T0201",
            "the result is `{ x: Int, y: Int }`, closed: reading `zzz` of it is an error",
        )
        accepts(
            """
            use std::int
            pub let bump = { r } -> { ...r, x = r.x + 1 }
            pub let y = (bump { r = { x = 1, y = 2 } }).y
            $MAIN
            """,
            "the caller's other field `y` comes back with the result",
        )
    }

    /** 11.9 — and the loop shape, which is what makes the rule liveable. */
    @Test fun `a spread of a parameter learned from use is open`() {
        val t = printedType(
            """
            use std::int
            let go = { st } -> if st.i <= 0 then st.acc else go { st = { ...st, i = st.i - 1 } }
            pub let run = {} -> go { st = { i = 4, acc = 0 } }
            $MAIN
            """,
            "go",
        )
        // THE CASE THE RULE HAS TO KEEP: `st` is unresolved where `...st` is written, so the spread is legal (an
        // earlier V0714 refused it for being unresolved AT THE SPREAD). `go` is any record with `i` and `acc`: its
        // fields are learned from use, so it is open (USER RULE 2026-12-12), whatever one caller passes.
        assertEquals("{ st: { i: Int, acc: 'a, ... } } -> 'a", t)
    }

    /** 11.9 — a DECLARED-open source is the shape with no honest answer. */
    @Test fun `spreading a declared-open record is its own type`() {
        // USER 2026-12-12: a row written open is carried by a spread — the result is the source's type, here the
        // declared `Loose` it was given as (11.8 keeps the name). Closing it would drop fields the value still has.
        // USER 2026-12-13: the row is carried to the result, so the name is written out with that row named: `Loose`'s
        // own `...` is fields no one sees, which these are not.
        val t = printedType(
            """
            use std::int
            type Loose = { x: Int, ... }
            pub let bump2 = { r: Loose } -> { ...r, x = r.x + 1 }
            $MAIN
            """,
            "bump2",
        )
        assertEquals("{ r: { x: Int, ...'r } } -> { x: Int, ...'r }", t)
    }

    /** 11.9 — a written row is carried, named or bare; into another written row it is not. */
    @Test fun `a written row is carried by a spread, and two written rows are two rows`() {
        assertEquals(
            "{ r: { name: Str, ...'r } } -> { name: Str, ...'r }",
            printedType("pub let f = { r: { name: Str, ... } } -> { ...r, name = \"x\" }\n$MAIN", "f"),
        )
        assertEquals(
            "{ r: { name: Str, ...'p } } -> { name: Str, ...'p }",
            printedType("pub let f: { r: { name: Str, ...'p } } -> { name: Str, ...'p } = { r } -> { ...r, name = \"x\" }\n$MAIN", "f"),
        )
        // USER 2026-12-13: a bare `...` in the result is fields the caller cannot see: the parameter's row goes there.
        assertEquals(
            "{ r: { name: Str, ... } } -> { name: Str, ... }",
            printedType("pub let f: { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> { ...r, name = \"x\" }\n$MAIN", "f"),
        )
        rejects(
            "pub let f: { r: { name: Str, ... } } -> { name: Str, ... } = { r } -> { ...r, name = \"x\" }\npub let y = (f { r = { name = \"a\", age = 1 } }).age\n$MAIN",
            "T0201",
            "the result's `...` is fields the caller cannot see: `age` is not one it may read",
        )
        rejects(
            "pub let f: { a: { name: Str, ...'p }, b: { name: Str, ...'q } } -> { name: Str, ...'p } = { a, b } -> { ...b, name = \"x\" }\n$MAIN",
            "T0210",
            "a named row is the caller's: a spread of another parameter's row is not it",
        )
    }

    /** 11.8 — two spreads are refused outright, whatever their shapes. */
    @Test fun `two spreads are refused`() {
        rejects(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let p: Point2 = { x = 1, y = 2 }
            pub let q: Point2 = { x = 3, y = 4 }
            pub let bad = {} -> { ...p, ...q }
            $MAIN
            """,
            "T0220",
            "One source, one name to carry. Two would have to pick, and a union of their " +
                "fields adds fields to each -- which a spread may not do. `{ ...p }` alone " +
                "is fine and is the identity.",
        )
    }

    /** 11.8 — a single spread with no overrides is the identity. */
    @Test fun `a spread with no overrides is the identity`() {
        accepts(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let p: Point2 = { x = 1, y = 2 }
            pub let takes_point = { q: Point2 } -> q.x
            pub let u = {} -> takes_point { q = { ...p } }
            $MAIN
            """,
            "The control for the rejection above: one spread is always fine, so that rule " +
                "is about the SECOND spread and not about spreading.",
        )
    }

    /** 11.9, the mirror — annotating the parameter makes it legal. */
    @Test fun `annotating the parameter makes the spread legal`() {
        accepts(
            """
            use std::int
            type Point2 = { x: Int, y: Int }
            pub let bump = { r: Point2 } -> { ...r, x = r.x + 1 }
            $MAIN
            """,
            "The fix the diagnostic should suggest: say what `r` is, and the field set is " +
                "known. Without this acceptance the rule above would read as \"spread is " +
                "broken\" rather than \"spread needs a known shape\".",
        )
    }

    /** 11.9 — and reading an unknown record stays fine, which is the other half. */
    @Test fun `reading an open record is still fine`() {
        accepts(
            """
            use std::int
            pub let get_x = { r } -> r.x
            pub let u = {} -> get_x { r = { x = 1, y = 2 } }
            $MAIN
            """,
            "This is what makes 11.9 a statement about CONSTRUCTION rather than about open " +
                "records being useless. An open record type is fine to have and to read; it " +
                "is illegitimate only as the type of something you build.",
        )
    }
}
