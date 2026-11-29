package com.mezze.language.typechecker

import java.nio.file.Paths
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.core.CoreSwitch
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import com.mezze.language.parsedast.diagnostics.ErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An ability's operation is not a value, built-in or written: `Eq.eq`, `Inspect.to_dbg`,
 * `NumAdd.add` are refused (T0209) as `Show.show` is. It is called on a value
 * (`x.eq { r = y }`), through the ability with `it` (`Eq.eq { it = x, r = y }`), or
 * wrapped in a lambda.
 *
 * The current core accepted the built-in ones and built a field read off a tag that
 * nothing can run: `let e = Eq.eq` then `e {it = 1, r = 2}` failed at runtime with
 * "Expected record for field 'eq', got: MezzeVariant". These are the new core's answer.
 */
class AbilityMethodAccessTest {
    private lateinit var parser: MezzeParser

    @BeforeEach
    fun setUp() {
        parser = MezzeParser()
    }

    private fun parseAndTypeCheck(code: String) = CoreSwitch.watching(CoreSwitch.Mode.NEW, {}) {
        TypeChecker().typeCheck(parser.parseParsedModule(code, "test.mz"), Paths.get("."))
    }

    private fun refused(code: String, access: String) {
        val e = runCatching { parseAndTypeCheck(code) }.exceptionOrNull() as? TypeCheckError
            ?: error("expected `$access` refused")
        assertEquals(ErrorCode.T0209_ABILITY_AS_VALUE, e.code)
        assertTrue(e.message!!.contains("Direct ability access '$access'"), e.message)
    }

    @Test fun `Inspect to_dbg is not a value`() = refused("let x = Inspect.to_dbg", "Inspect.to_dbg")
    @Test fun `Inspect to_dbg stored and called is refused where it is read`() = refused("let stringify = Inspect.to_dbg\nlet result = stringify {it = 42}", "Inspect.to_dbg")
    @Test fun `Eq eq is not a value`() = refused("let my_eq = Eq.eq", "Eq.eq")
    @Test fun `Eq eq stored and called is refused where it is read`() = refused("let equals = Eq.eq\nlet result = equals {it = 1, r = 2}", "Eq.eq")
    @Test fun `NumAdd add is not a value`() = refused("let my_add = NumAdd.add", "NumAdd.add")
    @Test fun `NumSub sub is not a value`() = refused("let my_sub = NumSub.sub", "NumSub.sub")
    @Test fun `NumMul mul is not a value`() = refused("let my_mul = NumMul.mul", "NumMul.mul")
    @Test fun `NumDiv div is not a value`() = refused("let my_div = NumDiv.div", "NumDiv.div")

    @Test
    fun `a lambda over the operator is the value`() {
        assertDoesNotThrow {
            parseAndTypeCheck("let adder = {it, r} -> it + r\nlet result = adder {it = 1, r = 2}")
        }
    }
}
