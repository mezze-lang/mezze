package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A record, or constructors no type declares, built over a value whose type the caller chooses is compared and hashed
 * by each part's own instance: `{ k = a } == { k = b }` asks `Eq` of `a`'s type, and a caller giving a newtype with an
 * equality of its own gets that equality. They were compared by representation whatever the caller chose, so two
 * values the newtype calls equal were different, and a set held both. The function's type says so: `with Eq 'a`.
 *
 * `Tens` is equal by its ten: 11 and 12 are equal, and a comparison by representation calls them different.
 */
class GenericShapeEqualityTest {
    private val tens = """
        use std::abilities::compare::{ Eq, Hash }
        use std::collections::set
        use std::collections::map
        use std::collections::list
        use std::collections::seq
        newtype Tens = Int
        impl Hash for Tens where { hash = {it} -> match it is
          Tens.(a) -> a / 10 }
        impl Eq for Tens where {
          eq = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 == b / 10,
          neq = {it, r} -> it.eq {r = r}.not {}
        }
    """.trimIndent()

    private fun run(body: String): String = MezzeTestHelper.run(tens + "\n" + body.trimIndent()).toString()
    private fun refused(body: String): String = runCatching { run(body) }.exceptionOrNull()?.message ?: "it ran"

    @Test
    fun `a record over an unannotated parameter is compared by the caller's type's equality`() = assertEquals(
        "[true, false, false]",
        run("""
            let g = { a, b } -> { k = a } == { k = b }
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }, g { a = "x", b = "y" }]
        """),
    )

    @Test
    fun `a record over the annotation's variable is compared by the caller's type's equality`() = assertEquals(
        "[true, false]",
        run("""
            let g: { a: 'a, b: 'a } with Eq 'a -> Bool = { a, b } -> { k = a } == { k = b }
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }]
        """),
    )

    @Test
    fun `nested shapes, sequences in shapes and two variables each ask their part's own equality`() {
        assertEquals("[true, false]", run("""
            let g = { a, b } -> { k = { j = a } } == { k = { j = b } }
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }]
        """))
        assertEquals("[true, false]", run("""
            let g: { a: 'a, b: 'a } with Eq 'a -> Bool = { a, b } -> { k = [a] } == { k = [b] }
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }]
        """))
        assertEquals("[true, true, false]", run("""
            let g: { a: 'a, b: 'b, c: 'a, d: 'b } with Eq 'a, Eq 'b -> Bool = { a, b, c, d } -> { k = a, l = b } == { k = c, l = d }
            [g { a = Tens.(11), b = 1, c = Tens.(12), d = 1 }, g { a = 1, b = Tens.(21), c = 1, d = Tens.(22) }, g { a = 1, b = Tens.(21), c = 2, d = Tens.(22) }]
        """))
    }

    /** Constructors no type declares: `Foo { v: Int }` and `Foo { v: Tens }` are two groups, each with its own equality. */
    @Test
    fun `constructors no type declares over a parameter are compared by the caller's type's equality`() {
        assertEquals("[false, true]", run("""
            let g = { a, b } -> Foo { v = a } == Foo { v = b }
            [g { a = 11, b = 12 }, g { a = Tens.(11), b = Tens.(12) }]
        """))
        assertEquals("[true, false]", run("""
            let g: { a: 'a, b: 'a } with Eq 'a -> Bool = { a, b } -> Foo { v = a } == Foo { v = b }
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }]
        """))
    }

    /** Inside a sequence or an option the group's equality is handed on as a dictionary; it was the sequence's own. */
    @Test
    fun `constructors no type declares inside a sequence or an option are compared by their payload's equality`() {
        assertEquals("[false, true]", run("""
            let g = { a, b } -> [Foo { v = a }, Bar] == [Foo { v = b }, Bar]
            [g { a = 11, b = 12 }, g { a = 1, b = 1 }]
        """))
        assertEquals("[false, true]", run("""
            let g = { a, b } -> Some { val = Foo { v = a } } == Some { val = Foo { v = b } }
            [g { a = 11, b = 12 }, g { a = Tens.(11), b = Tens.(12) }]
        """))
    }

    @Test
    fun `hash containers over records of the caller's type hold one of two equal elements`() {
        assertEquals("[2, 3]", run("""
            let g: { xs: ['a] } with Eq 'a, Hash 'a -> Int = { xs } -> set::size { s = set::from_seq { xs = seq::map { xs = xs, f = { x } -> { k = x } } } }
            [g { xs = [Tens.(11), Tens.(12), Tens.(25)] }, g { xs = [11, 12, 25] }]
        """))
        assertEquals("[2, 3]", run("""
            let g = { xs } -> set::size { s = set::from_seq { xs = seq::map { xs = xs, f = { x } -> { k = x } } } }
            [g { xs = [Tens.(11), Tens.(12), Tens.(25)] }, g { xs = [11, 12, 25] }]
        """))
        assertEquals("[2, 3]", run("""
            let g: { xs: ['a] } with Eq 'a, Hash 'a -> Int = { xs } -> map::size { m = map::from_list { xs = list::from_seq { xs = seq::map { xs = xs, f = { x } -> { k = Foo { v = x }, v = 1 } } } } }
            [g { xs = [Tens.(11), Tens.(12), Tens.(25)] }, g { xs = [11, 12, 25] }]
        """))
        assertEquals("[true, false]", run("""
            let g = { a, b } -> { k = a }.hash {} == { k = b }.hash {}
            [g { a = Tens.(11), b = Tens.(12) }, g { a = 11, b = 12 }]
        """))
    }

    /** As `a == b` is, under an annotation that declares no `Eq 'a`. */
    @Test
    fun `a shape over the annotation's variable with no Eq declared for it is refused`() {
        val m = refused("""
            let g: { a: 'a, b: 'a } -> Bool = { a, b } -> { k = a } == { k = b }
            g { a = 1, b = 2 }
        """)
        assertTrue("`{ k: 'a }`" in m && "no `Eq` declared for it" in m, m)
    }
}
