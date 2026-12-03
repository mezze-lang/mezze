package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A program runs to the value its types say, and an unrelated declaration beside
 * it changes nothing: the typechecker's `CoreAgreementTest` holds a module to one
 * verdict and the same types with and without one, and this holds what is built
 * from those types to the same behaviour.
 */
class CoreAgreementRunTest {
    /** A declaration that has nothing to do with the program beside it. */
    private val beside = "let { beside_a, beside_b } = { beside_a = 1, beside_b = 2 }\n"

    private fun everyRoute(expected: Any?, src: String) {
        val code = src.trimIndent()
        assertEquals(expected, MezzeTestHelper.run(code), "the program alone")
        assertEquals(expected, MezzeTestHelper.run(beside + code), "beside an unrelated declaration")
    }

    @Test
    fun `a parameter read, bound and passed on carries its other fields`() = everyRoute(
        "h1",
        """
        let f = { r } -> do
          let a = r.port
          let b = r
          { got = b, port = a }
        let main = {} -> do
          let out = f { r = { port = 1, host = "h" } }
          "$(out.got.host)$(out.port.to_str {})"
        main {}
        """,
    )

    @Test
    fun `spreads through lets and through other functions keep the record whole`() = everyRoute(
        "h/6/True/5",
        """
        let promote = { r } -> { ...r, port = 5 }
        let later = { r } -> do
          let x = { ...r, port = r.port + 5 }
          let t = r.tls
          { x = x, t = t }
        let bump = { r } -> { ...r, v = r.v + 1 }
        let twice = { r } -> bump { r = bump { r = r } }
        let main = {} -> do
          let a = promote { r = { host = "h", port = 1 } }
          let b = later { r = { host = "h", port = 1, tls = True } }
          let c = twice { r = { v = 3, n = { v = 2 } } }
          "$(a.host)/$(b.x.port.to_str {})/$(b.t.to_str {})/$(c.v.to_str {})"
        main {}
        """,
    )

    @Test
    fun `an inherent operation that builds a variant and one that branches on its parameter`() = everyRoute(
        "large/1/False",
        """
        type Money = { cents: Int }
        type Kind = | Small, Large |
        impl Money where {
          kind = { it } -> if it.cents > 100 then Large else Small,
          pick = { it, r } -> if r then 1 else 2,
          implies = { it, r } -> if it.cents > 0 then r else True
        }
        let main = {} -> do
          let m: Money = { cents = 500 }
          let k = match m.kind {} is
            Large -> "large"
            Small -> "small"
          "$(k)/$((m.pick { r = True }).to_str {})/$((m.implies { r = False }).to_str {})"
        main {}
        """,
    )

    @Test
    fun `a generic inherent operation used at two types`() = everyRoute(
        "7/seven",
        """
        type Box 'a = | Box { val: 'a } |
        impl Box 'a where { get = { it } -> match it is Box { val = v } -> v }
        let main = {} -> do
          let n: Box Int = Box { val = 7 }
          let s: Box Str = Box { val = "seven" }
          "$((n.get {}).to_str {})/$(s.get {})"
        main {}
        """,
    )
}
