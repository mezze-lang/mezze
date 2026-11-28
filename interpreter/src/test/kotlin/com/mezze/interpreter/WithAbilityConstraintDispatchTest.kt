package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit

/**
 * H4: a `with Ability 'a`-constrained function crashed at runtime with an uncached
 * CallIndirect (UnsupportedSpecializationException) when the ability had ≥2 impls —
 * even at a concrete, unambiguous call site — while working with a single impl.
 *
 * Root cause: a nominal record-type construction (`Ticket { n = 5 }`) passed into a
 * generic `{ x: 'a }` param left its result type an unsolved VarType (HasConstructor
 * only resolves variant/newtype constructors, never a record-type name). The argument
 * record's field type stayed a var, so monomorphization couldn't derive concrete
 * typeArgs, never resolved the `with Total 'a` constraint to an impl, and left
 * `x.total {}` as an indirect call. One impl was rescued by a sole-candidate fallback;
 * two impls were not.
 *
 * Fix: pin a record-type construction's result to its declared type at constraint
 * generation, so the concrete receiver type flows through and mono selects the right
 * impl by identity.
 *
 * `Ticket { n = 5 }` is a tag carrying a record now, not the record, so the receivers
 * here are written as the records themselves (`{ n = 5 }`, which is the `Ticket` shape).
 */
class WithAbilityConstraintDispatchTest {

    private val prelude = """
ability Total for 'a where { total: { it: 'a } -> Int }
type Ticket = { n: Int }
type Order = { m: Int }
impl Total for Ticket where { total = { it } -> it.n }
impl Total for Order where { total = { it } -> it.m }
let dispatch: { x: 'a } with Total 'a -> Int = { x } -> x.total {}
""".trimIndent()

    /** The two-impl case that used to crash: concrete Ticket receiver runs Ticket's impl. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun twoImplsConcreteTicketReceiver() {
        val src = prelude + "\n" +
            "let main = {} -> dispatch { x = { n = 5 } }\n" +
            "main {}\n"
        val r = MezzeTestHelper.run(src)
        assertEquals(5L, MezzeTestHelper.asLong(r))
    }

    /** Dispatch CORRECTNESS: the same `dispatch` on an Order runs Order's OWN impl. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun twoImplsConcreteOrderReceiver() {
        val src = prelude + "\n" +
            "let main = {} -> dispatch { x = { m = 42 } }\n" +
            "main {}\n"
        val r = MezzeTestHelper.run(src)
        assertEquals(42L, MezzeTestHelper.asLong(r))
    }

    /** A use only one impl answers today stays open in its function: the caller at `Str` decides, and it runs. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun anOpenUseIsDecidedByItsCaller() {
        val src = """
            use std::int
            ability Convert 'b for 'a where { convert: {it: 'a} -> 'b }
            impl Convert Str for Int where { convert = {it} -> int::to_str {n = it} }
            let r = {} -> 42.convert {}
            let main = {} -> do
              let s: Str = r {}
              s
            main {}
        """.trimIndent()
        assertEquals("42", MezzeTestHelper.run(src))
    }

}
