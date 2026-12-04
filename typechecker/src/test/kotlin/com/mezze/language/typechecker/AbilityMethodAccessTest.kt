package com.mezze.language.typechecker

import java.nio.file.Paths
import com.mezze.language.parser.MezzeParser
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import com.mezze.language.parsedast.diagnostics.ErrorCode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * USER RULING 2026-12-04: an ability's operation is a value, built-in or written, as an effect's is — a function in a
 * record. `Eq.eq`, `Inspect.to_dbg`, `NumAdd.add` are the functions of their arguments, each call choosing its impl
 * (AbilityOperationAsValueTest runs them). They were refused (T0209).
 */
class AbilityMethodAccessTest {
    private lateinit var parser: MezzeParser

    @BeforeEach
    fun setUp() {
        parser = MezzeParser()
    }

    private fun parseAndTypeCheck(code: String) = run {
        TypeChecker().typeCheck(parser.parseParsedModule(code, "test.mz"), Paths.get("."))
    }

    private fun value(code: String, name: String) {
        val m = parseAndTypeCheck(code).typedModule!!
        val d = m.decls.filterIsInstance<com.mezze.language.typedast.TypedLetDecl>().first { it.name == name }
        assertTrue(d.scheme.type is com.mezze.language.ast.MezzeType.FunctionType, com.mezze.language.ast.prettyPrintType(d.scheme.type))
    }

    @Test fun `Inspect to_dbg is a value`() = value("let x = Inspect.to_dbg", "x")
    @Test fun `Inspect to_dbg stored is called as the operation`() = value("let stringify = Inspect.to_dbg\nlet result = stringify {it = 42}", "stringify")
    @Test fun `Eq eq is a value`() = value("let my_eq = Eq.eq", "my_eq")
    @Test fun `Eq eq stored is called as the operation`() = value("let equals = Eq.eq\nlet result = equals {it = 1, r = 2}", "equals")
    @Test fun `NumAdd add is a value`() = value("let my_add = NumAdd.add", "my_add")
    @Test fun `NumSub sub is a value`() = value("let my_sub = NumSub.sub", "my_sub")
    @Test fun `NumMul mul is a value`() = value("let my_mul = NumMul.mul", "my_mul")
    @Test fun `NumDiv div is a value`() = value("let my_div = NumDiv.div", "my_div")

    @Test
    fun `a lambda over the operator is the value`() {
        assertDoesNotThrow {
            parseAndTypeCheck("let adder = {it, r} -> it + r\nlet result = adder {it = 1, r = 2}")
        }
    }
}
