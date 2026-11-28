package com.mezze.interpreter.runtime

import com.mezze.language.truffleir.CallNativeIR
import com.mezze.language.truffleir.FieldIR
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.MakeRecordIR
import com.mezze.language.truffleir.StringLitIR
import com.mezze.language.truffleir.transformBottomUp

/**
 * Under [NativeContract.ENABLED], each native call of a function about to be
 * compiled becomes `__native_contract { value = <the call>, name, shape }`.
 *
 * Done to the IR before the compiler sees it, so every form the compiler gives
 * the call itself — dispatched, scalar, or one of its inlined fast paths — is
 * what produces `value`, and is held to the contract. What the compiler would
 * have FUSED the native into from outside (a fold over it, a match on its
 * answer) is not done: a fused native has no answer of its own to hold.
 */
object NativeContractRewrite {
    const val CHECK = "__native_contract"

    private val done = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<FunctionIR, FunctionIR>())

    @JvmStatic
    fun apply(ir: FunctionIR): FunctionIR {
        if (!NativeContract.ENABLED) return ir
        done[ir]?.let { return it }
        val body = ir.body.transformBottomUp { n ->
            if (n is CallNativeIR && n.name != CHECK) CallNativeIR(
                CHECK,
                MakeRecordIR(
                    listOf(
                        FieldIR("value", n),
                        FieldIR("name", StringLitIR(n.name, n.src)),
                        FieldIR("shape", LongLitIR(NativeContract.idOf(n.contract), n.src)),
                        FieldIR("site", StringLitIR(ir.qualifiedName, n.src)),
                    ),
                    n.src,
                ),
                n.src,
                maySuspend = n.maySuspend,
            ) else n
        }
        val out = if (body === ir.body) ir else ir.copy(body = body)
        done[ir] = out
        done[out] = out
        return out
    }
}
