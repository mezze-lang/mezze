package com.mezze.front

import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.RowVar
import com.mezze.language.ast.TypeVar
import com.mezze.language.typechecker.StdlibSnapshotData
import com.mezze.language.typedast.TypedExpr
import com.mezze.language.typedast.TypedLetDecl
import com.mezze.language.typedast.forEachChild
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The converters' gate: every type the checked stdlib holds — each binding's
 * scheme and each expression's type — goes into the table and comes back as
 * the same type, and interning is exact: two of them share an id exactly when
 * they are the same type up to variable names.
 */
class OldTypesRoundTripTest {

    private val corpus: List<MezzeType> by lazy {
        val out = ArrayList<MezzeType>()
        fun walk(e: TypedExpr) { out += e.type; e.forEachChild(::walk) }
        for (m in StdlibSnapshotData.typedModules.values) for (d in m.decls) if (d is TypedLetDecl) {
            out += d.scheme.type
            walk(d.value)
        }
        out
    }

    @Test
    fun `the corpus is the stdlib, not a handful`() {
        assertTrue(corpus.size > 10_000, "only ${corpus.size} types")
    }

    @Test
    fun `every stdlib type comes back unchanged`() {
        val table = TypeTable(Interner())
        val convert = OldTypes(table)
        for (t in corpus) {
            val id = convert.toTable(t)
            val back = convert.fromTable(id)
            assertEquals(normal(t), normal(back), "round trip of $t")
            assertEquals(id, convert.toTable(back), "the type back interns to the same id: $t")
        }
    }

    @Test
    fun `two types share an id exactly when they are the same type`() {
        val table = TypeTable(Interner())
        val convert = OldTypes(table)
        val byId = HashMap<Int, MezzeType>()
        val byNormal = HashMap<MezzeType, Int>()
        for (t in corpus) {
            val id = convert.toTable(t)
            val n = normal(t)
            byId.putIfAbsent(id, n)?.let { assertEquals(it, n, "one id, two types") }
            byNormal.putIfAbsent(n, id)?.let { assertEquals(it, id, "one type, two ids: $t") }
        }
        assertTrue(byId.size > 100, "only ${byId.size} distinct types")
    }

    /**
     * [t] with variables renamed by first appearance, visiting fields,
     * constructors and effects in name order, and with the parts that say
     * nothing dropped: a hash for an effect the row does not mention, an effect
     * instance with no associated types.
     */
    private fun normal(t: MezzeType): MezzeType = Normal().type(t)

    private class Normal {
        val vars = HashMap<Any, Int>()
        fun tv(v: TypeVar) = TypeVar("v" + vars.getOrPut(v) { vars.size }, 0, vars.getOrPut(v) { vars.size })
        fun rv(r: RowVar) = RowVar("r" + vars.getOrPut(r) { vars.size })

        fun type(t: MezzeType): MezzeType = when (t) {
            is MezzeType.VarType -> MezzeType.VarType(tv(t.variable))
            is MezzeType.RecordType -> {
                val fields = t.fields.toSortedMap().mapValuesTo(LinkedHashMap()) { type(it.value) }
                MezzeType.RecordType(fields, t.rowVar?.let(::rv), t.identity)
            }
            is MezzeType.VariantType -> {
                val args = t.typeArgs.map(::type)
                val ctors = t.constructors.toSortedMap().mapValuesTo(LinkedHashMap()) { it.value?.let(::type) }
                MezzeType.VariantType(ctors, t.rowVar?.let(::rv), args, t.identity, t.ascriptionWall)
            }
            is MezzeType.FunctionType -> {
                val p = type(t.paramType)
                val r = type(t.returnType)
                val e = t.effects?.let(::row)
                MezzeType.FunctionType(p, r, e, t.abilityConstraints.map { c ->
                    c.copy(
                        typeArgs = c.typeArgs.map(::type),
                        associatedTypeBindings = c.associatedTypeBindings.toSortedMap().mapValuesTo(LinkedHashMap()) { type(it.value) },
                    )
                })
            }
            is MezzeType.TypeApplication -> MezzeType.TypeApplication(t.constructor, t.args.map(::type), t.identity)
            is MezzeType.NewtypeType -> t.copy(wrappedType = type(t.wrappedType))
            is MezzeType.EffectRow -> row(t)
            else -> t
        }

        fun row(r: MezzeType.EffectRow): MezzeType.EffectRow {
            val instances = r.effectInstances.filter { it.associatedTypes.isNotEmpty() }.sortedBy { it.name }.map { i ->
                MezzeType.EffectInstance(i.name, i.associatedTypes.toSortedMap().mapValuesTo(LinkedHashMap()) { type(it.value) })
            }.toSet()
            val mentioned = r.effects + r.caughtByAncestor
            return MezzeType.EffectRow(
                effects = r.effects,
                effectInstances = instances,
                effectHashes = r.effectHashes.filterKeys { it in mentioned },
                rowVar = r.rowVar?.let(::rv),
                performed = r.performed,
                caughtByAncestor = r.caughtByAncestor,
                declaredOnCallback = r.declaredOnCallback,
            )
        }
    }
}
