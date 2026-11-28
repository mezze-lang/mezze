package com.mezze.language.typechecker.mono

import com.mezze.language.parser.MezzeParser
import com.mezze.language.truffleir.CallNativeIR
import com.mezze.language.truffleir.NodeIR
import com.mezze.language.truffleir.PrintType
import com.mezze.language.truffleir.forEachChildIR
import com.mezze.language.typechecker.TypeChecker
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * A specialization is cut at the types its call site actually has.
 *
 * Both were found by the native contract (`:interpreter:nativeContract`): a
 * native inside a specialization carries the specialization's types, and the
 * answer did not fit them. Both answers were right only because the natives
 * never looked at the element type.
 */
class MonoSpecializationTypeArgsTest {

    private fun nativeCalls(src: String, name: String): List<CallNativeIR> {
        val r = TypeChecker().typeCheck(
            MezzeParser().parseParsedModule(src.trimIndent(), "p.mz"), Paths.get("."), true, null,
        )
        val out = ArrayList<CallNativeIR>()
        fun walk(n: NodeIR) { if (n is CallNativeIR && n.name == name) out += n; n.forEachChildIR(::walk) }
        r.loweredFunctions.forEach { walk(it.body) }
        return out
    }

    private fun PrintType.mentionsInt(): Boolean = toString().contains("kind=Int")

    /**
     * `Iterable for Map 'k 'v`'s `to_iter` is typed `{it: 'it} -> Iter {k: 'k, v: 'v}`:
     * its parameter names neither of the impl's variables, so the argument bound
     * only `'it` and `'k`/`'v` read as phantom — filled with `Int`. The map is a
     * `Map Str Int`: the key is a Str.
     */
    @Test
    fun `an impl op's variables come from its target, not a placeholder`() {
        val calls = nativeCalls("""
            use std::collections::iter
            use std::collections::map
            use std::abilities::iter::{ Iterable }
            let main = {} -> do
              let m = map::insert { m = map::empty {}, k = "a", v = 1 }
              m.to_iter{}.count{}
        """, "__native_map_to_seq")
        assertTrue(calls.isNotEmpty(), "the program calls map::to_seq")
        for (c in calls) {
            val shape = c.contract.toString()
            assertFalse(shape.contains("Field(name=k, type=Scalar(kind=Int))"), "map::to_seq specialized with an Int key for a Map Str Int: $shape")
        }
    }

    /**
     * A method call's instantiation carries the ABILITY's arguments — the
     * receiver, `[Int]` — and `concat`'s impl op over `['t]` has one parameter
     * too, so it was read as `'t = [Int]` and `seq::concat` was cut at `[[Int]]`.
     */
    @Test
    fun `a method call's receiver is not its op's type argument`() {
        val calls = nativeCalls("""
            use std::codec::json::{ FromJson, parse_str }
            use std::collections::list
            let g = { body } -> body.from_json {}.map { f = { val } -> [].concat { ys = val.nums }.sum {} }.get_or { def = -1 }
            let main = {} -> g { body = "{\"nums\":[1,2,3]}" }
        """, "__native_seq_concat")
        assertTrue(calls.isNotEmpty(), "the program calls seq::concat")
        for (c in calls) {
            val inner = (c.contract as? PrintType.MzSeq)?.inner
            assertFalse(inner is PrintType.MzSeq, "seq::concat specialized at a seq of seqs for an [Int]: ${c.contract}")
        }
    }
}
