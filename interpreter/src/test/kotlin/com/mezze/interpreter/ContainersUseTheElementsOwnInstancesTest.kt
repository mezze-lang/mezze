package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A container asks its element's own `Hash`, `Eq` and `Ord` — a newtype's written ones — wherever it is built.
 *
 * `Tens` is equal, and hashes, by its ten. `set::from_list`, `map::from_list`, `map::from_iter`, `map::from_keys` and
 * `set::insert_all` asked `Eq` alone and bucketed by representation: 11 and 12 were kept as two. A `SortedSet` hashed
 * by its structure, so two sets its own `==` calls equal hashed apart. `Rev` orders its Ints backwards; an option, a
 * sequence or a list of them is ordered by that.
 */
class ContainersUseTheElementsOwnInstancesTest {
    private val pre = """
        use std::abilities::compare::{ Eq, Hash, Ord }
        use std::collections::set
        use std::collections::map
        use std::collections::seq
        use std::collections::list
        use std::collections::iter
        use std::collections::sorted_set
        newtype Tens = Int
        impl Hash for Tens where { hash = {it} -> match it is
          Tens.(a) -> a / 10 }
        impl Eq for Tens where {
          eq = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 == b / 10,
          neq = {it, r} -> it.eq {r = r}.not {}
        }
        impl Ord for Tens where {
          lt = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 < b / 10,
          le = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 <= b / 10,
          gt = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 > b / 10,
          ge = {it, r} -> match it is
            Tens.(a) -> match r is
              Tens.(b) -> a / 10 >= b / 10
        }
        newtype Rev = Int
        impl Hash for Rev where { hash = {it} -> match it is
          Rev.(a) -> a }
        impl Eq for Rev where {
          eq = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a == b,
          neq = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a != b
        }
        impl Ord for Rev where {
          lt = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a > b,
          le = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a >= b,
          gt = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a < b,
          ge = {it, r} -> match it is
            Rev.(a) -> match r is
              Rev.(b) -> a <= b
        }
        let ts: {} -> [Tens] = {} -> [Tens.(11), Tens.(12), Tens.(25)]
        let tl: {} -> List Tens = {} -> list::from_seq { xs = ts {} }
    """.trimIndent()

    private fun run(body: String): String = MezzeTestHelper.run(pre + "\n" + body.trimIndent()).toString()

    @Test fun `a set from a list holds one of two equal elements`() =
        assertEquals("2", run("set::size { s = set::from_list { xs = tl {} } }"))

    @Test fun `a map from a list has one entry for two equal keys`() = assertEquals("1", run(
        "map::size { m = map::from_list { xs = list::from_seq { xs = [{ k = Tens.(11), v = 1 }, { k = Tens.(12), v = 2 }] } } }"))

    @Test fun `a map from an iterator has one entry for two equal keys`() = assertEquals("1", run(
        "map::size { m = map::from_iter { it = iter::from_seq { xs = [{ k = Tens.(11), v = 1 }, { k = Tens.(12), v = 2 }] } } }"))

    @Test fun `a map from keys has one entry for two equal keys, found by an equal key`() = assertEquals("[2, Some { val = 7 }]", run("""
        let m = map::from_keys { ks = tl {}, f = { val } -> 7 }
        [map::size { m = m }.to_dbg {}, map::get { m = m, k = Tens.(19) }.to_dbg {}]
    """).replace("\"", ""))

    @Test fun `elements added to a set meet it by their own equality`() = assertEquals("[2, 2]", run("""
        [set::size { s = set::insert_all { s = set::empty {}, xs = ts {} } },
         set::size { s = set::insert_all { s = set::from_seq { xs = [Tens.(11)] }, xs = [Tens.(12), Tens.(25)] } }]
    """))

    @Test fun `two sorted sets that are equal hash alike, and a set holds one of them`() = assertEquals("[True, True, 1]", run("""
        let a = sorted_set::from_list { xs = list::from_seq { xs = [Tens.(11)] } }
        let b = sorted_set::from_list { xs = list::from_seq { xs = [Tens.(12)] } }
        [(a == b).to_str {}, (a.hash {} == b.hash {}).to_str {}, set::size { s = set::from_seq { xs = [a, b] } }.to_str {}]
    """).replace("\"", ""))

    @Test fun `sorted sets of plain elements hash by their elements`() = assertEquals("[true, true, false]", run("""
        let a = sorted_set::from_list { xs = list::from_seq { xs = [1, 2] } }
        let b = sorted_set::from_list { xs = list::from_seq { xs = [2, 1] } }
        let c = sorted_set::from_list { xs = list::from_seq { xs = [2, 3] } }
        [a == b, a.hash {} == b.hash {}, a.hash {} == c.hash {}]
    """))

    @Test fun `an option, a sequence and a list of a newtype are ordered by the newtype's own order`() {
        assertEquals("[false, true, true, true]", run(
            "[Some { val = Rev.(1) } < Some { val = Rev.(2) }, Some { val = Rev.(2) } < Some { val = Rev.(1) }, Some { val = Rev.(2) } <= Some { val = Rev.(1) }, Some { val = Rev.(1) } > Some { val = Rev.(2) }]"))
        assertEquals("[false, true, false]", run("[[Rev.(1)] < [Rev.(2)], [Rev.(2)] < [Rev.(1)], [Rev.(2), Rev.(1)] < [Rev.(2), Rev.(5)]]"))
        assertEquals("[false, true]", run(
            "[list::from_seq { xs = [Rev.(1)] } < list::from_seq { xs = [Rev.(2)] }, list::from_seq { xs = [Rev.(2)] } < list::from_seq { xs = [Rev.(1)] }]"))
        assertEquals("[false, true, true]", run("""
            let f = { a, b } -> Some { val = a } < Some { val = b }
            [f { a = Rev.(1), b = Rev.(2) }, f { a = Rev.(2), b = Rev.(1) }, f { a = 1, b = 2 }]
        """))
    }

    @Test fun `sorting options and sequences of a newtype follows the newtype's own order`() {
        assertEquals("[None, Some({val = 3}), Some({val = 2}), Some({val = 1})]",
            run("seq::sort { xs = [Some { val = Rev.(1) }, Some { val = Rev.(3) }, None, Some { val = Rev.(2) }] }"))
        assertEquals("[[3], [2], [1]]", run("seq::sort { xs = [[Rev.(1)], [Rev.(3)], [Rev.(2)]] }"))
        assertEquals("[3, 2, 1]", run("seq::sort_by_key { xs = [1, 3, 2], f = { x } -> Some { val = Rev.(x) } }"))
        assertEquals("List(Some({val = 3}), Some({val = 2}), Some({val = 1}))", run(
            "sorted_set::to_list { s = sorted_set::from_list { xs = list::from_seq { xs = [Some { val = Rev.(1) }, Some { val = Rev.(3) }, Some { val = Rev.(2) }] } } }"))
    }
}
