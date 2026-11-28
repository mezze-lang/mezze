package com.mezze.interpreter

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * The `std::effects::mutation` operations no other test ran, each with its
 * answer checked — `:interpreter:nativeContract` listed their natives as never
 * called (`native-uncalled.txt`).
 */
class MutationNativeCoverageTest {
    @BeforeEach
    fun setUp() { com.mezze.language.typechecker.ModuleResolver.clearCache() }

    private fun eval(handler: String, body: String): Any? = MezzeTestHelper.run(
        "use std::effects::mutation::{ $handler, Mut }\nuse std::effects::mutation\nuse std::collections::seq\nuse std::collections::map\n" +
            "use std::collections::set\nuse std::collections::deque\nuse std::collections::bytes\n" +
            "let main = {} -> perform $handler in do\n" + body.trimIndent().prependIndent("  ") + "\nmain {}")

    @Test fun `each container comes back out of its mutable form unchanged`() {
        assertEquals(true, eval("LocalMut", """
            let m = mutation::map_to_immut { map = mutation::map_to_mut { map = map::insert { m = map::empty {}, k = 1, v = 2 } } }
            let s = mutation::set_to_immut { set = mutation::set_to_mut { set = set::from_seq { xs = [1, 2] } } }
            let d = mutation::deque_to_immut { deque = mutation::deque_to_mut { deque = deque::from_seq { xs = [3, 4] } } }
            let f = mutation::float_to_immut { n = mutation::float_to_mut { n = 2.5 } }
            let b = mutation::bytes_to_immut { bytes = mutation::bytes_to_mut { bytes = bytes::from_seq { arr = [1, 2, 3] } } }
            let ok = map::get { m = m, k = 1 } == Some { val = 2 } && set::size { s = s } == 2 && deque::to_seq { d = d } == [3, 4]
            ok && f == 2.5 && bytes::to_seq { b = b } == [1, 2, 3]
        """))
    }

    /** Both answered the bare `byte[]`, which no bytes operation reads; the native contract caught it. */
    @Test fun `a mutable byte buffer slices into bytes`() {
        assertEquals(true, eval("LocalMut", """
            let b = mutation::bytes_to_mut { bytes = bytes::from_seq { arr = [5, 6, 7, 8] } }
            bytes::to_seq { b = mutation::bytes_slice { bytes = b, start = 1, end = 3 } } == [6, 7]
        """))
    }

    @Test fun `sort_by sorts a mutable seq in place by its comparator`() {
        assertEquals(true, eval("LocalMut", """
            let m = mutation::seq_to_mut { seq = [3, 1, 2] }
            mutation::sort_by { seq = m, cmp = { a, b } -> a > b }
            mutation::seq_to_immut { seq = m } == [3, 2, 1]
        """))
    }

    @Test fun `the debug handler runs mutations and loops like the local one`() {
        assertEquals(true, eval("DebugLocalMut", """
            let n = mutation::int_to_mut { n = 0 }
            Mut.loop { cond = {} -> mutation::int_to_immut { n = n } < 3, body = {} -> mutation::incr { n = n, delta = 1 } }
            mutation::int_to_immut { n = n } == 3
        """))
    }
}
