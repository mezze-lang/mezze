package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A shape that holds a newtype is compared by an impl generated for the whole shape. Where part of the shape is a
 * variable the function's annotation writes, the annotation's `with Eq 'a` is what the shape's impl asks of it:
 * `{ n: Tens, t: 'a }` is compared by `Tens`'s equality at `n` and by the caller's `Eq 'a` at `t`. It was refused
 * (V0402) whatever the annotation declared.
 *
 * `Tens` is equal by its ten: 11 and 12 are equal, and a comparison by representation calls them different.
 */
class AnnotatedShapeEqualityTest {
    private val tens = """
        use std::abilities::compare::{ Eq, Hash }
        use std::collections::set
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
    fun `a record over the annotation's variable is compared by the newtype's equality and the caller's`() = assertEquals(
        "[true, true, true, true]",
        run("""
            let f: { x: 'a } with Eq 'a -> Bool = { x } -> { n = Tens.(11), t = x } == { n = Tens.(12), t = x }
            [f { x = 1 }, f { x = "s" }, f { x = Tens.(5) }, f { x = Some { val = 2 } }]
        """),
    )

    /** The variable's own equality is the caller's type's: `Tens.(31)` and `Tens.(32)` are equal, 1 and 2 are not. */
    @Test
    fun `the variable's field is compared by the type each call gives it`() {
        assertEquals("[true, false, true]", run("""
            let f: { x: 'a, y: 'a } with Eq 'a -> Bool = { x, y } -> { n = Tens.(11), t = x } == { n = Tens.(12), t = y }
            [f { x = 1, y = 1 }, f { x = 1, y = 2 }, f { x = Tens.(31), y = Tens.(32) }]
        """))
        assertEquals("[false, true]", run("""
            let f: { x: 'a, y: 'a } with Eq 'a -> Bool = { x, y } -> { n = Tens.(11), t = x } != { n = Tens.(12), t = y }
            let g = { h, x, y } -> h { x = x, y = y }
            [g { h = f, x = Tens.(31), y = Tens.(32) }, g { h = f, x = 1, y = 2 }]
        """))
    }

    @Test
    fun `a record over the annotation's variable is hashed by the newtype's hash and the caller's`() = assertEquals(
        "[true, true, false]",
        run("""
            let f: { x: 'a } with Hash 'a -> Int = { x } -> { n = Tens.(11), t = x }.hash {}
            let g: { x: 'a } with Hash 'a -> Int = { x } -> { n = Tens.(12), t = x }.hash {}
            [f { x = 1 } == g { x = 1 }, f { x = Tens.(41) } == g { x = Tens.(42) }, f { x = 1 } == g { x = 2 }]
        """),
    )

    @Test
    fun `a set of such records holds one of two that are equal`() = assertEquals("[1, 1]", run("""
        let f: { x: 'a } with Eq 'a, Hash 'a -> Int = { x } ->
          set::size { s = set::from_seq { xs = [{ n = Tens.(11), t = x }, { n = Tens.(12), t = x }] } }
        [f { x = 1 }, f { x = Tens.(5) }]
    """))

    @Test
    fun `an undeclared constructor over the annotation's variable is compared and hashed the same way`() {
        assertEquals("[true, true, true]", run("""
            let f: { x: 'a } with Eq 'a -> Bool = { x } -> Foo { n = Tens.(11), t = x } == Foo { n = Tens.(12), t = x }
            [f { x = 1 }, f { x = Tens.(5) }, f { x = "s" }]
        """))
        assertEquals("[false, true]", run("""
            let f: { x: 'a, y: 'a } with Eq 'a -> Bool = { x, y } -> Foo { n = Tens.(11), t = x } == Foo { n = Tens.(12), t = y }
            [f { x = 1, y = 2 }, f { x = Tens.(51), y = Tens.(52) }]
        """))
        assertEquals("[true, true, false]", run("""
            let f: { x: 'a } with Hash 'a -> Int = { x } -> Foo { n = Tens.(11), t = x }.hash {}
            let g: { x: 'a } with Hash 'a -> Int = { x } -> Foo { n = Tens.(12), t = x }.hash {}
            [f { x = 1 } == g { x = 1 }, f { x = Tens.(41) } == g { x = Tens.(42) }, f { x = 1 } == g { x = 2 }]
        """))
    }

    /** Nothing declares `Eq 'a`: the shape's equality has nothing to ask of `'a`, and its structure would pass `Tens`'s by. */
    @Test
    fun `without the ability declared for the variable it is refused`() {
        val message = refused("""
            let f: { x: 'a } -> Bool = { x } -> { n = Tens.(11), t = x } == { n = Tens.(12), t = x }
            f { x = 1 }
        """)
        assertTrue("no `Eq` declared for it" in message, message)
    }

    /** Each variable asks its own dictionary, and a shape inside the shape asks its impl in its turn. They were refused. */
    @Test
    fun `a shape over two variables, or with the variable inside a shape of its own, is compared by each part's own`() {
        assertEquals("[true, false]", run("""
            let f: { x: 'a, y: 'b, z: 'b } with Eq 'a, Eq 'b -> Bool = { x, y, z } -> { n = Tens.(11), t = x, s = y } == { n = Tens.(12), t = x, s = z }
            [f { x = 1, y = Tens.(21), z = Tens.(22) }, f { x = 1, y = 21, z = 22 }]
        """))
        assertEquals("[true, false]", run("""
            let f: { x: 'a, y: 'a } with Eq 'a -> Bool = { x, y } -> { n = Tens.(11), u = { v = x } } == { n = Tens.(12), u = { v = y } }
            [f { x = Tens.(31), y = Tens.(32) }, f { x = 31, y = 32 }]
        """))
    }
}
