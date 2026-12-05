package com.mezze.language.typechecker.core

import com.mezze.language.ast.PrimitiveTypes
import com.mezze.language.ast.MezzeType
import com.mezze.language.ast.MezzeType.*
import com.mezze.language.ast.TypeIdentity
import com.mezze.language.ast.TypeVar
import com.mezze.language.typedast.Hash
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.mono.unify as monoUnify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Task F asked for ONE unifier. Measured, that is the wrong merge: the two are
 * different operations that share a name.
 *
 * `MonoTypeOps.unify(pattern, value, bindings)` matches a PATTERN against a
 * CONCRETE value and records bindings. `Unification.unify(a, b, registry)` is
 * symmetric unification returning a substitution. (Ported 2026-12-05 from the deleted old-core gate: the solver side is now the inference core's Store, via StoreUnification.) Driven over a 19-type matrix —
 * 361 ordered pairs — they agree on **351** and differ on **10**, and every
 * difference runs the same way: mono says no where the solver says yes.
 *
 * All ten are cases where the solver binds or relates a TYPE VARIABLE (or relates
 * two variants by subset) and mono refuses. Mono refuses ON PURPOSE: its callers
 * feed the bindings into specialization, which needs CONCRETE type arguments —
 * `MonoDriver` guards every seed with `args.all { isConcrete(it) }`. A unifier
 * that happily bound `'a` to `'b` would hand mono non-concrete arguments it must
 * then reject anyway, one layer later and with less context.
 *
 * So the two stay separate, and this gate pins the boundary instead of the
 * merge. If either side changes such that the disagreement set moves, this fails
 * with the exact pairs — which is the signal to re-ask whether the split is still
 * justified, rather than discovering it through a dispatch bug.
 *
 * The identity-veto invariant they DO share is enforced by
 * [StructuralMatcherDifferentialGateTest]; this is the complementary half,
 * measuring where they legitimately part company.
 */
class UnifierDifferentialGateTest {

    private fun h(c: Char) = Hash(c.toString().repeat(64))
    private fun dv(n: String, c: Char, ctors: List<String>) =
        VariantType(ctors.associateWith { null }, identity = TypeIdentity.Declared(h(c), n))
    /** An APPLIED variant whose payload does NOT mention the arg — a phantom
     *  parameter, where `typeArgs` is the only thing carrying the difference
     *  (BUG 33). */
    private fun dvApplied(n: String, c: Char, args: List<MezzeType>) =
        VariantType(
            constructors = mapOf("Tg" to RecordType(fields = mapOf("n" to IntType))),
            typeArgs = args,
            identity = TypeIdentity.Declared(h(c), n),
        )
    private fun dr(n: String, c: Char, f: Map<String, MezzeType>) =
        RecordType(fields = f, identity = TypeIdentity.Declared(h(c), n))
    private fun v(n: String) = VarType(TypeVar.freshWithName(n))

    private val matrix: List<Pair<String, MezzeType>> = listOf(
        "Int" to IntType,
        "Str" to StringType,
        "Bool" to PrimitiveTypes.BOOL_TYPE,
        "'a" to v("a"),
        "'b" to v("b"),
        "[Int]" to TypeApplication("Seq", listOf(IntType)),
        "[Str]" to TypeApplication("Seq", listOf(StringType)),
        "['a]" to TypeApplication("Seq", listOf(v("a"))),
        "List Int" to TypeApplication("List", listOf(IntType)),
        "Map Str Int" to TypeApplication("Map", listOf(StringType, IntType)),
        "App(P,[Int])" to TypeApplication("P", listOf(IntType), TypeIdentity.Declared(h('1'), "P")),
        "App(P,['a])" to TypeApplication("P", listOf(v("a")), TypeIdentity.Declared(h('1'), "P")),
        "App(Q,[Int])" to TypeApplication("Q", listOf(IntType), TypeIdentity.Declared(h('2'), "Q")),
        "rec A{x:Int}" to dr("A", '3', mapOf("x" to IntType)),
        "rec A'{x:Int}" to dr("A", '4', mapOf("x" to IntType)),
        "var V{X,Y}" to dv("V", '5', listOf("X", "Y")),
        "var V{X}" to dv("V", '5', listOf("X")),
        "fn Int->Str" to FunctionType(IntType, StringType),
        "fn 'a->'a" to FunctionType(v("a"), v("a")),
        // BUG 33: an applied variant whose parameter is PHANTOM — no payload
        // mentions it, so `typeArgs` is the only carrier of the difference. The
        // matrix had no applied variant at all, which is why the solver gaining
        // a typeArgs check registered here as nothing.
        "var T[Int]" to dvApplied("T", '6', listOf(IntType)),
        "var T[Str]" to dvApplied("T", '6', listOf(StringType)),
        "var T['a]" to dvApplied("T", '6', listOf(v("a"))),
    )

    /**
     * Every pair where the two disagree — all of them mono refusing what the Store accepts, because mono
     * will not bind a type variable (it seeds specializations, which need concrete arguments) and will
     * not relate two variant rows by subset.
     *
     * MEASURED on the Store, 11 pairs. The old solver's set was 31: its other 20 related a builtin
     * variant (`Bool`, `List Int`) to a DIFFERENT declared variant (`V{…}`, `T[…]`), which the Store
     * refuses as mono does — two declarations are two types — so those pairs now agree.
     */
    private val expectedDisagreements = setOf(
        "'a vs 'a", "'a vs 'b", "'b vs 'a", "'b vs 'b",
        "['a] vs ['a]", "App(P,['a]) vs App(P,['a])",
        "fn 'a->'a vs fn 'a->'a", "fn 'a->'a vs fn Int->Str",
        "var T['a] vs var T['a]",
        "var V{X,Y} vs var V{X}", "var V{X} vs var V{X,Y}",
    )

    @Test
    fun `the two unifiers differ only where mono deliberately demands concreteness`() {
        val actual = mutableSetOf<String>()
        val monoAcceptedSolverRejected = mutableListOf<String>()

        for ((an, a) in matrix) {
            for ((bn, b) in matrix) {
                val mono = monoUnify(a, b, mutableMapOf())
                val solver = unify(a, b, DeclarationRegistry.EMPTY) is UnificationResult.Success
                if (mono != solver) {
                    actual.add("$an vs $bn")
                    if (mono && !solver) monoAcceptedSolverRejected.add("$an vs $bn")
                }
            }
        }

        assertEquals(
            emptyList(), monoAcceptedSolverRejected,
            "MonoTypeOps.unify accepted a pair the solver REJECTS. Mono may be " +
                "stricter than the type system (it needs concrete bindings), never " +
                "looser — looser means mono specializes a call the types say does " +
                "not relate.",
        )
        assertEquals(
            expectedDisagreements, actual,
            "The boundary between the two unifiers moved. They are deliberately " +
                "different operations (see this class's doc), so a change here is " +
                "not necessarily wrong — but it means one side's contract shifted, " +
                "and the split should be re-justified rather than silently widened.",
        )
    }
}
