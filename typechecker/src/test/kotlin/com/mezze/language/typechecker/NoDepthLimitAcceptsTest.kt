package com.mezze.language.typechecker

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeVar
import com.mezze.language.truffleir.*
import com.mezze.language.typechecker.compiler.bodyMaySuspend
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.core.Store
import com.mezze.language.typechecker.core.TypeError
import com.mezze.language.typechecker.types.writtenTypesUnify
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How deep a type or a function body is must never decide whether a check runs: a check a depth cap skips is a program accepted
 * unexamined. Each of these sits well past the caps that used to skip the check.
 */
class NoDepthLimitAcceptsTest {
    private val deep = 100

    /** `{ x: { x: … leaf } }`, [levels] records down. */
    private fun nested(levels: Int, leaf: MezzeType, openInnermost: Boolean = false): MezzeType {
        var t = leaf
        repeat(levels) { i -> t = MezzeType.RecordType(mapOf("x" to t), if (openInnermost && i == 0) RowVar.userOpen() else null) }
        return t
    }

    @Test
    fun `two written types that differ at the bottom of a deep record are two types`() {
        assertFalse(writtenTypesUnify(nested(deep, MezzeType.IntType), nested(deep, MezzeType.StringType)))
        assertTrue(writtenTypesUnify(nested(deep, MezzeType.IntType), nested(deep, MezzeType.IntType)))
    }

    @Test
    fun `a variable cannot stand for a type made of itself however deep it hides`() {
        val a = MezzeType.VarType(TypeVar("a", 0, 1))
        assertFalse(writtenTypesUnify(a, nested(deep, a)))
    }

    @Test
    fun `compatible sees a difference at the bottom of a deep record`() {
        val s = Store(DeclarationRegistry.EMPTY)
        assertFalse(s.compatible(nested(deep, MezzeType.IntType), nested(deep, MezzeType.StringType)))
        assertTrue(s.compatible(nested(deep, MezzeType.IntType), nested(deep, MezzeType.IntType)))
    }

    @Test
    fun `a position taking exactly its fields refuses a written-open value however deep the fields sit`() {
        val s = Store(DeclarationRegistry.EMPTY)
        // the innermost record is the one written open in the value and closed where it is demanded
        val value = nested(deep, MezzeType.RecordType(mapOf("y" to MezzeType.IntType), RowVar.userOpen()))
        val demand = nested(deep, MezzeType.RecordType(mapOf("y" to MezzeType.IntType), null))
        assertFailsWith<TypeError> { s.into(demand, value) }
    }

    private val src = SourceInfo(0, 0, 0, 0, 0)

    private fun lambdaFunction(h: Hash, suspends: Boolean) = FunctionIR(
        hash = h, name = "f", qualifiedName = "f", paramSlots = emptyList(), paramNames = emptyList(), localSlots = emptyList(),
        localNames = emptyList(), captureSlots = emptyList(), captureNames = emptyList(), body = UnitLitIR(src),
        sourceFile = "t.mz", sourceSection = src, maySuspend = suspends,
    )

    @Test
    fun `a lambda that suspends makes the body that makes it suspend however deep the lambda sits`() {
        val h = Hash("ab12")
        var body: NodeIR = MakeLambdaIR(h, emptyList(), src)
        repeat(deep) { body = CallIndirectIR(body, UnitLitIR(src), false, src) }
        assertTrue(bodyMaySuspend(body) { if (it == h) lambdaFunction(h, true) else null })
        assertEquals(false, bodyMaySuspend(body) { if (it == h) lambdaFunction(h, false) else null })
    }
}
