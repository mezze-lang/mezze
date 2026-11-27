package com.mezze.language.typechecker.types

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.typedast.Hash
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Whether two written types can be one: what an impl's signature, two impl targets and two shapes of a constructor are compared by. */
class WrittenTypesTest {
    private val a = MezzeType.VarType(TypeVar("a", 0, 1))
    private fun rec(vararg fields: Pair<String, MezzeType>, open: Boolean = false) =
        MezzeType.RecordType(fields.toMap(), if (open) RowVar.userOpen() else null)

    @Test
    fun `a variable stands for one type on both sides`() {
        assertTrue(writtenTypesUnify(rec("x" to a, "y" to a), rec("x" to MezzeType.IntType, "y" to MezzeType.IntType)))
        assertFalse(writtenTypesUnify(rec("x" to a, "y" to a), rec("x" to MezzeType.IntType, "y" to MezzeType.StringType)))
    }

    @Test
    fun `a closed record has its fields and no others, an open one takes more`() {
        assertFalse(writtenTypesUnify(rec("x" to MezzeType.IntType), rec("x" to MezzeType.IntType, "y" to MezzeType.IntType)))
        assertTrue(writtenTypesUnify(rec("x" to MezzeType.IntType, open = true), rec("x" to MezzeType.IntType, "y" to MezzeType.IntType)))
    }

    @Test
    fun `two declared variants are two types`() {
        fun v(h: String) = MezzeType.VariantType(mapOf("A" to null), null, identity = TypeIdentity.Declared(Hash(if (h == "One") "a1" else "b2"), h))
        assertTrue(writtenTypesUnify(v("One"), v("One")))
        assertFalse(writtenTypesUnify(v("One"), v("Two")))
    }

    @Test
    fun `a function's parameter, result and closed row are compared`() {
        val pure = MezzeType.FunctionType(MezzeType.IntType, MezzeType.IntType, MezzeType.EffectRow(emptySet()))
        val ticks = MezzeType.FunctionType(MezzeType.IntType, MezzeType.IntType, MezzeType.EffectRow(setOf("Tick")))
        assertFalse(writtenTypesUnify(pure, ticks))
        assertTrue(writtenTypesUnify(ticks, MezzeType.FunctionType(a, a, MezzeType.EffectRow(setOf("Tick")))))
    }

    @Test
    fun `no type is part of itself`() {
        val b = MezzeType.VarType(TypeVar("b", 0, 2))
        val wrap = { t: MezzeType -> MezzeType.TypeApplication("Deque", listOf(t)) }
        assertTrue(writtenTypesUnifier(MezzeType.FunctionType(a, wrap(a)), MezzeType.FunctionType(b, wrap(b))) != null)
        assertTrue(writtenTypesUnifier(MezzeType.FunctionType(a, wrap(a)), MezzeType.FunctionType(b, b)) == null)
    }
}
