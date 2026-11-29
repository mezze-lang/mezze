package com.mezze.interpreter

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A top-level value whose ability use nothing in the module determines keeps the
 * constraint (`'a with Convert 'a Int`), and no impl is picked for it. Lowering builds it as
 * a thunk taking the dictionaries, so the module still loads; one a later use
 * settles is that type and runs with that use's impl.
 */
class ConstrainedTopLevelValueTest {
    private val convert = """
        use std::int
        ability Convert 'b for 'a where { convert : {it: 'a} -> 'b }
        impl Convert Str for Int where { convert = {it} -> int::to_str {n = it} }
        impl Convert Float for Int where { convert = {it} -> 1.5 }
    """.trimIndent()

    private fun run(src: String): String = MezzeTestHelper.run("$convert\n${src.trimIndent()}").toString()

    @Test fun `a value nothing settles does not stop the module from loading`() {
        assertEquals("7", run("""
            let unused = 42.convert {}
            int::to_str { n = 7 }
        """))
    }

    @Test fun `a value a later use settles runs with that use's impl`() {
        assertEquals("42", run("""
            let r = 42.convert {}
            let s: Str = r
            s
        """))
    }

    @Test fun `a function over a value nothing settles does not stop the module from loading`() {
        assertEquals("7", run("""
            let unused = 42.convert {}
            let later = {} -> unused
            int::to_str { n = 7 }
        """))
    }
}

/** `{ x, y, ... } -> …` runs on a record with more fields than it names. */
class OpenParameterPatternRunTest {
    @Test fun `an open parameter pattern runs on a wider record`() {
        assertEquals(1L, MezzeTestHelper.run("let my_func = {x, y, ...} -> x + y\nmy_func {x = 1, y = 0, z = \"\"}"))
    }
}
