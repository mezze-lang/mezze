package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.effects.RandomNatives
import com.mezze.interpreter.nodes.builtin.effects.ScriptNatives
import com.mezze.language.truffleir.SlotKind

/**
 * The three seeded-random DRAWS in DSL form. See FloatOps for the pattern.
 *
 * WHY THIS FILE EXISTS AT ALL — it is a prerequisite, not a preference.
 * Registering a typed handler beside a `NativeDispatch.reg(..)` call compiles,
 * runs, returns correct answers and does NOTHING: `NativeDispatch` registers
 * from a `static { }` block, so its maps are empty until the class is first
 * touched, and lowering runs in the TYPECHECKER, which never touches it. The
 * compiler's `lookupLLLL` then reads an empty map at emit time and falls back to
 * the record ABI. `NativeBootstrap.ensureLoadedFor` cannot rescue that either:
 * its index is built only from the files in `NativeBootstrap.FILES`. Two
 * attempts measured as a 1.8% and a 0% "no-op" before a liveness print showed
 * the handler was never called.
 *
 * So an op reaches the typed scalar ABI only by being DECLARED here.
 *
 * MEASURED, `bench/cases/random_cost` on the JVM: a draw cost 26 459 ps before
 * this branch and 16 081 after the generator, layout and context-state caches,
 * against Java's 2 311 for the same `java.util.Random` draw (`bench/java` k8).
 * What is left is the route.
 *
 * EXCLUDED, deliberately: `__native_update_seed` and
 * `__native_reset_seeded_random` return `{}` rather than a scalar, and the
 * covering-draw ops carry per-row state. They stay on the record path, which is
 * right for ops called once per scope rather than once per draw.
 *
 * TYPED HANDLERS ARE REGISTERED BY METHOD REFERENCE. A Kotlin function type
 * boxes on every call — `(Any) -> Long` is `Function1<Object, java.lang.Long>` —
 * and routing these through a convenience wrapper measured 13-22x WORSE than the
 * boundary it removed (`seq::size` 3 926 -> 51 492 ps). See MutOps' init block.
 */
object RandomOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    private val SEEDED_FLOAT = NativeOp("__native_seeded_random_float",
        listOf(Param("seed", SlotKind.LONG)), SlotKind.DOUBLE,
    ) { args -> RandomNatives.seededFloat(args.long(0)) }

    private val SEEDED_INT = NativeOp("__native_seeded_random_int",
        listOf(Param("seed", SlotKind.LONG), Param("min", SlotKind.LONG), Param("max", SlotKind.LONG)),
        SlotKind.LONG,
    ) { args -> RandomNatives.seededInt(args.long(0), args.long(1), args.long(2)) }

    private val SEEDED_NAT = NativeOp("__native_seeded_random_nat",
        listOf(Param("seed", SlotKind.LONG), Param("max", SlotKind.LONG)), SlotKind.LONG,
    ) { args -> RandomNatives.seededNat(args.long(0), args.long(1)) }

    // SAMPLE-5's scripted performer: 52 ns a call on the record ABI (agentops census, 2026-12-21).
    private val SCRIPTED_NEXT = NativeOp("__native_scripted_next",
        listOf(Param("values", SlotKind.OBJECT), Param("key", SlotKind.LONG), Param("op", SlotKind.LONG)),
        SlotKind.OBJECT,
    ) { args -> ScriptNatives.nextT(args.obj(0), args.long(1), args.long(2)) }

    init {
        if (System.getenv("MEZZE_NO_TYPED_SCRIPTED") == null)
            TypedNativeHandlers.registerOLLO("__native_scripted_next", ScriptNatives::nextT)
        TypedNativeHandlers.registerLD("__native_seeded_random_float", RandomNatives::seededFloat)
        TypedNativeHandlers.registerLLLL("__native_seeded_random_int", RandomNatives::seededInt)
        TypedNativeHandlers.registerLLL("__native_seeded_random_nat", RandomNatives::seededNat)
    }
}
