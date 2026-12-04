package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * USER RULING 2026-12-04: an ability's operation is a value, by the rule an effect's operation follows — a function in a
 * record. `let same = Eq.eq` is the function `{ it, r } -> Eq.eq { it, r }`; each call of it chooses the impl by its own
 * arguments' types, and called with some of its arguments it is the function of the rest. It was refused (T0209).
 */
class AbilityOperationAsValueTest {
    private val pre = """
        use std::abilities::compare::{ Eq, Hash }
        use std::collections::seq
        ability Shape for 'a where { area: { it: 'a, scale: Int } -> Int }
        type Sq = { side: Int }
        type Rect = { w: Int, h: Int }
        impl Shape for Sq where { area = { it, scale } -> it.side * it.side * scale }
        impl Shape for Rect where { area = { it, scale } -> it.w * it.h * scale }
        ability Blank for 'a where { blank: {} -> 'a }
        impl Blank for Int where { blank = {} -> 0 }
        impl Blank for Str where { blank = {} -> "-" }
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

    private fun run(body: String): String = MezzeTestHelper.run(pre + "\n" + body.trimIndent()).toString()

    @Test
    fun `an operation kept in a let is called at several types, each by its own impl`() {
        assertEquals("[4, 60]", run("""
            let area = Shape.area
            [area { it = { side = 2 }, scale = 1 }, area { it = { w = 2, h = 3 }, scale = 10 }]
        """))
        assertEquals("[true, false, true]", run("""
            let same = Eq.eq
            [same { it = 1, r = 1 }, same { it = "a", r = "b" }, same { it = Tens.(11), r = Tens.(12) }]
        """))
    }

    @Test
    fun `an operation passed to a function is called there by the impl its arguments choose`() = assertEquals(
        "[16, 5]",
        run("""
            let ap = { f, x } -> f { it = x, scale = 1 }
            [ap { f = Shape.area, x = { side = 4 } }, ap { f = Shape.area, x = { w = 1, h = 5 } }]
        """),
    )

    @Test
    fun `called with some of its arguments an operation is the function of the rest`() {
        assertEquals("[18, 8]", run("""
            let double = Shape.area { scale = 2 }
            [double { it = { side = 3 } }, double { it = { w = 2, h = 2 } }]
        """))
        assertEquals("[true, false]", run("""
            let isTen = Eq.eq { it = Tens.(10) }
            seq::map { xs = [Tens.(11), Tens.(25)], f = { x } -> isTen { r = x } }
        """))
    }

    /** A built-in ability's operation too: the value runs Float's `NumMul` impl, and Int's at an Int call. */
    @Test
    fun `a built-in operator's operation is a value run by each operand type's impl`() = assertEquals(
        "[3.0, 6]",
        run("""
            let times = NumMul.mul
            let f: Float = times { it = 1.5, r = 2.0 }
            let i: Int = times { it = 2, r = 3 }
            [f.to_str {}, i.to_str {}]
        """),
    )

    @Test
    fun `a receiver-less operation as a value is built by the type each call is used at`() = assertEquals(
        "[0, -]",
        run("""
            let z = Blank.blank
            let a: Int = z {}
            let b: Str = z {}
            [a.to_str {}, b]
        """),
    )
}
