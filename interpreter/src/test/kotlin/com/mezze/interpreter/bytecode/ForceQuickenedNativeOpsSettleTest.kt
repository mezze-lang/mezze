package com.mezze.interpreter.bytecode

import org.junit.jupiter.api.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Every force-quickened typed native op must have a BOXED specialization that replaces the
 * primitive one.
 *
 * Without it, a boxed operand — a variant payload, a generic function's result such as
 * `option::get_or` — reaching the quickened primitive form fails its `expectLong`, invalidates,
 * and is quickened straight back into the same form: a deopt CYCLE ("Deopt taken too many
 * times"). Measured 2026-12-20 on a built app (the interpreter harness never compiles, so it
 * cannot show the cycle — this structural check is the guard):
 * `int::abs { n = option::get_or { opt = Some { val = x }, def = 0 } }` 249 ns -> 1.2 ns a call,
 * a `match` payload into `nat::to_int` 422 -> 15 ns. A new `CallNativeXX` with
 * `@ForceQuickening` and no `doBoxed` brings the cycle back for its shape.
 */
class ForceQuickenedNativeOpsSettleTest {

    @Test
    fun `every force-quickened typed native op has a replacing boxed specialization`() {
        // The DSL annotations are not retained at run time, so the criterion is the one that
        // matters: an op whose doInvoke takes ONLY primitive operands (the force-quickened shapes) needs
        // a doBoxed taking Objects (declared `@Specialization(replaces = "doInvoke")`).
        val ops = MezzeBytecodeRootNode::class.java.declaredClasses
            .filter { it.simpleName.startsWith("CallNative") }
            .filter { c -> c.declaredMethods.any { m -> m.name == "doInvoke" && m.parameterTypes.size > 1 && m.parameterTypes.drop(1).all { it.isPrimitive } } }
        assertTrue(ops.size >= 13, "found only ${ops.size} primitive-operand CallNative ops — did the scan break?")
        for (op in ops) {
            val boxed = op.declaredMethods.firstOrNull { it.name == "doBoxed" }
                ?: fail("${op.simpleName} takes a primitive operand but has no doBoxed specialization")
            assertTrue(boxed.parameterTypes.drop(1).all { it == Any::class.java },
                "${op.simpleName}.doBoxed must take boxed (Object) operands")
        }
    }
}
