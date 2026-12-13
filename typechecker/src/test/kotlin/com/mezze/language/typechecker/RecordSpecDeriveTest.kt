package com.mezze.language.typechecker

import org.junit.jupiter.api.Test

/**
 * Record specification, §11.19: what a record derives, and what it does not.
 *
 * A record is a PRODUCT, so the question "does it derive X" reduces to "do all
 * its fields", and that is how the rule is written: a record satisfies an
 * ability structurally when every field does. Nothing is keyed on the record's
 * NAME here, which is the one place the name does NOT carry identity -- an
 * anonymous literal derives exactly what the same fields derive under a name.
 *
 * Two shapes get nothing, for different reasons:
 *
 *   - `Ord` for ANY composite, because the runtime comparison nodes specialise
 *     long/double/String/Frac and THROW on anything else. Deriving it would
 *     typecheck a program that crashes at `a < b`, which is worse than
 *     refusing it.
 *   - A `newtype`, which derives only `Inspect` and `Hash` -- it is a distinct
 *     type from what it wraps, and is erased to its payload at runtime, so a
 *     derived comparison would silently be the WRAPPED type's.
 *
 * `Hash` and `Inspect` are universal: both are total for every shape, so
 * neither can typecheck something that then fails.
 */
class RecordSpecDeriveTest : VariantSpecBase() {

    // ================================= 11.19 Eq is structural, field by field

    /** 11.19 -- a closed named record compares with `==`. */
    @Test fun `a named record derives Eq from its fields`() {
        accepts(
            """
            use std::int
            pub type Point2 = { x: Int, y: Int }
            pub let same: { a: Point2, b: Point2 } -> Bool = { a, b } -> a == b
            $MAIN
            """,
            "Every field is an Int and Int has Eq, so the product does. Nothing was " +
                "written to say so -- the rule asks the FIELDS, which is what makes a " +
                "record's equality mean the same thing wherever it is declared.",
        )
    }

    /**
     * 11.19 -- and an ANONYMOUS record compares too.
     *
     * The one place a record's name does not matter. Eq is decided on the TYPE's
     * fields, so an unnamed `{ x: Int, y: Int }` parameter has it on exactly the
     * same terms as `Point2`. If this needed a name, every structural position
     * (11.1's inferred parameter) would silently lose equality.
     */
    @Test fun `an anonymous record derives Eq from its fields`() {
        accepts(
            """
            use std::int
            pub let same: { a: { x: Int, y: Int }, b: { x: Int, y: Int } } -> Bool =
              { a, b } -> a == b
            $MAIN
            """,
            "Structural, so an anonymous record is not second-class for equality.",
        )
    }

    /** 11.19 -- a field WITHOUT Eq takes the record's Eq with it. */
    @Test fun `a record with a function field does not derive Eq`() {
        rejects(
            """
            use std::int
            pub type Handler = { id: Int, run: { n: Int } -> Int }
            pub let same: { a: Handler, b: Handler } -> Bool = { a, b } -> a == b
            $MAIN
            """,
            "V0402",
            "A function has no equality, so the product that contains one has none " +
                "either. The alternative -- comparing the fields that CAN be compared -- " +
                "would make `==` mean something different per record, and silently: two " +
                "handlers with different behaviour would read as equal.",
        )
    }

    /**
     * 11.19 -- `Ord` is NOT derived for a record, and this is deliberate.
     *
     * Unlike Eq, whose comparison node has an `Objects.equals` fallback that
     * reaches a record, the runtime `Direct{LessThan,...}Node` only specialise
     * long/double/String/Frac. A derived Ord would typecheck a program that
     * throws at `a < b` -- so the refusal is the honest answer, and the author
     * writes the impl when it wants one.
     */
    @Test fun `a record does not derive Ord`() {
        rejects(
            """
            use std::int
            pub type Point2 = { x: Int, y: Int }
            pub let before: { a: Point2, b: Point2 } -> Bool = { a, b } -> a < b
            $MAIN
            """,
            "V0402",
            "There is no field order to pick anyway: `{ x, y }` could sort by x then y " +
                "or by y then x, and a derived answer would be a guess that compiles.",
        )
    }

    /** 11.19 -- `Hash` IS derived, so a record is a usable key with no boilerplate. */
    @Test fun `a record derives Hash`() {
        accepts(
            """
            use std::int
            pub type Point2 = { x: Int, y: Int }
            pub let key: { p: Point2 } -> Int = { p } -> p.hash {}
            $MAIN
            """,
            "A structural hash is TOTAL -- it is already what every hash container " +
                "computes for its keys -- so unlike Ord there is no shape it cannot " +
                "answer for, and a record is a usable `Map` key with no boilerplate. " +
                "Safe only because Eq is structural too: the derived hash agrees with " +
                "the derived equality by construction.",
        )
    }

    // ================================= 11.19 openness and derivation

    /**
     * 11.19 -- an OPEN record does not derive Eq.
     *
     * The tail is the whole reason. Two values of `{ x: Int, ... }` may carry
     * different extra fields, and a comparison has only two options: ignore the
     * tail, which makes `==` lie about values that genuinely differ, or compare
     * it, which is not a function of the declared type at all. Refusing is the
     * only answer that does not depend on what a caller happened to pass.
     *
     * This is 11.9's rule reaching derivation: openness is CARRIED, so what is
     * unknown stays unknown rather than being closed over.
     */
    // Since 2026-12-13 an open record's ability is the caller's to supply, as for `'a` (1c9d5abaf), and two rows of one
    // signature are two rows its callers each choose: `a == b` over `{ a: Loose, b: Loose }` makes them one, and is refused as
    // that (T0201) whether or not the signature writes `with Eq`. Before, with `with Eq` written it was accepted and compared two
    // records of different fields at run time; without it, the refusal was T0210, "the body needs `with Eq`".
    @Test fun `an open record does not derive Eq`() {
        for (sig in listOf("{ a: Loose, b: Loose } -> Bool", "{ a: Loose, b: Loose } with Eq Loose -> Bool")) rejectsSaying(
            """
            use std::int
            pub type Loose = { x: Int, ... }
            pub let same: $sig = { a, b } -> a == b
            $MAIN
            """,
            "T0201", "`a` and `b` may hold different fields",
            "PROBE as much as a rule: the derivability test asks RecordType.fields " +
                "without consulting rowVar, while the impl GENERATOR refuses an open " +
                "record outright. If those two disagree the constraint is satisfied with " +
                "no impl to satisfy it, which surfaces as a missing dictionary rather " +
                "than as this rule. Each use of `Loose` is a row of its own, so `a` and `b` " +
                "are two records a caller chooses apart.",
        )
    }

    /**
     * 11.19 -- an ANONYMOUS open record does not derive Eq either, and this is
     * the case that needed the fix at the SEAM rather than in the rule.
     *
     * MEASURED, before: derivability was asked of a type whose row had already
     * been dropped, so it could not tell the two spellings apart.
     *
     *     named      fields=[x] row=null name=Loose  -> open=true
     *     anonymous  fields=[x] row=null name=null   -> open=false
     *
     * The named case was caught by the DECLARATION lookup; an anonymous shape
     * has no declaration, so nothing was left to ask. `AbilityChecker`'s
     * `closeOpenRecords` nulls the row UNCONDITIONALLY -- user-written rows
     * included -- before validating a deferred ability obligation, and that
     * close is load-bearing for IMPL MATCHING: an open record unifies by
     * absorbing fields into its tail, so `{ x: Int, ... }` would match an impl
     * written for `{ x: Int, y: Str }`.
     *
     * So both shapes are now carried. Impl matching keeps the closed argument;
     * DERIVATION is asked of the pre-close one, because whether a record is
     * complete is the entire question for a structural ability. One argument
     * served both purposes and could only answer one.
     */
    @Test fun `an anonymous open record does not derive Eq`() {
        for (sig in listOf(
            "{ a: { x: Int, ... }, b: { x: Int, ... } } -> Bool",
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b } } -> Bool",
            "{ a: { x: Int, ...'a }, b: { x: Int, ...'b } } with Eq { x: Int, ...'a } -> Bool",
        )) rejectsSaying(
            """
            use std::int
            pub let same: $sig =
              { a, b } -> a == b
            $MAIN
            """,
            "T0201", "`a` and `b` may hold different fields",
            "Same reason as the named case: the hidden tail is not observable at the " +
                "type, so an equality that reads it answers from information the type " +
                "does not expose. Verified red before the seam fix -- it was accepted, " +
                "and recorded as a measured gap until it was not. With `with Eq` written " +
                "it was accepted again, until two rows of one signature were refused as one.",
        )
    }

    /** 11.19 -- one row written in both: one record type, which a caller with Eq for it compares. */
    @Test fun `an open record of one row derives Eq from its caller`() {
        accepts(
            """
            use std::int
            pub let same: { a: { x: Int, ...'r }, b: { x: Int, ...'r } } with Eq { x: Int, ...'r } -> Bool =
              { a, b } -> a == b
            pub let inferred = { a, b } -> do
              let n = a.x
              a == b
            $MAIN
            """,
            "`...'r` written twice is one row: whatever record the caller passes as `a`, `b` is one of " +
                "the same type, and the caller's record chooses the Eq. Unannotated, one row is inferred.",
        )
    }

    /** A refusal with [code] whose message says [says]: T0201 is many faults, and this names which. */
    private fun rejectsSaying(src: String, code: String, says: String, why: String) {
        rejects(src, code, why)
        val m = check(src).exceptionOrNull()?.message.orEmpty()
        org.junit.jupiter.api.Assertions.assertTrue(says in m, "$why\n\nrefused with $code, but not saying `$says`:\n$m")
    }

    /** 11.19 -- an open record still derives the TOTAL abilities. */
    @Test fun `an open record still derives Inspect`() {
        accepts(
            """
            use std::int
            pub type Loose = { x: Int, ... }
            pub let show: { r: Loose } -> Str = { r } -> r.to_dbg {}
            $MAIN
            """,
            "Inspect is total for every shape, extra fields included -- it renders what " +
                "is there rather than deciding anything about it. So openness costs a " +
                "record its Eq and nothing else.",
        )
    }
}
