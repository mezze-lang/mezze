package com.mezze.interpreter.runtime

import com.mezze.language.typedast.Hash
import com.mezze.language.truffleir.BlockIR
import com.mezze.language.truffleir.CallDirectIR
import com.mezze.language.truffleir.CallNativeIR
import com.mezze.language.truffleir.FieldIR
import com.mezze.language.truffleir.FunctionIR
import com.mezze.language.truffleir.FusedChainIR
import com.mezze.language.truffleir.LongLitIR
import com.mezze.language.truffleir.MakeRecordIR
import com.mezze.language.truffleir.NodeIR
import com.mezze.language.truffleir.StringLitIR
import com.mezze.language.truffleir.forEachChildIR
import com.mezze.language.truffleir.transformBottomUp

/**
 * Under [NativeContract.ENABLED], each native call of a function about to be
 * compiled becomes `__native_contract { value = <the call>, name, shape, site }`.
 *
 * Done to the IR before the compiler sees it, so every form the compiler gives
 * the call itself — dispatched, scalar, or one of its inlined fast paths — is
 * what produces `value`, and is held to the contract.
 *
 * A chain the build FUSED ([FusedChainIR]: `seq::sum { xs }`, `seq::first`, a
 * map-filter-fold) runs as one loop, and the natives it stands for never run.
 * It becomes `__native_contract_fused { value = <the chain>, name, shape, site,
 * replaced }`: its answer is held to the type of the call it replaced (the
 * chain's `fallback`), and every native the chain stands for is recorded as
 * REPLACED — the compiler did its work — not as called, so a native whose
 * handler no test runs stays visible. A chain merged with a stdlib wrapper's own
 * fused body (`seq::sum`'s body IS a chain) has that wrapper's call as its
 * fallback: the natives are read from the wrapper, through [lookup].
 */
object NativeContractRewrite {
    const val CHECK = "__native_contract"
    const val FUSED = "__native_contract_fused"

    private val done = java.util.Collections.synchronizedMap(java.util.IdentityHashMap<FunctionIR, FunctionIR>())

    @JvmStatic
    fun apply(ir: FunctionIR, lookup: ((Hash) -> FunctionIR?)?): FunctionIR {
        if (!NativeContract.ENABLED) return ir
        done[ir]?.let { return it }
        val body = ir.body.transformBottomUp { n ->
            when {
                n is CallNativeIR && n.name != CHECK && n.name != FUSED -> CallNativeIR(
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
                )
                n is FusedChainIR -> fused(n, ir.qualifiedName, lookup)
                else -> n
            }
        }
        val out = if (body === ir.body) ir else ir.copy(body = body)
        done[ir] = out
        done[out] = out
        return out
    }

    /** [chain] (its fallback already rewritten) held to the type of the call it replaced. */
    private fun fused(chain: FusedChainIR, site: String, lookup: ((Hash) -> FunctionIR?)?): NodeIR {
        val fallback = chain.fallback
        val names = sortedSetOf<String>()
        fallback?.let { collectNatives(it, names, lookup, 0) }
        // The fallback's own outermost native, if it is one, is the call the chain's answer stands for.
        val outer = (fallback as? CallNativeIR)?.takeIf { it.name == CHECK }?.arg as? MakeRecordIR
        var name = (outer?.fields?.firstOrNull { it.name == "name" }?.value as? StringLitIR)?.value ?: ""
        var shape: NodeIR = outer?.fields?.firstOrNull { it.name == "shape" }?.value ?: LongLitIR(-1, chain.src)
        if (outer == null) {
            // A wrapper's call: its own chain's native, held to the wrapper's declared type.
            val inner = fallback?.let { wrapperChain(it, lookup, 0) }?.fallback as? CallNativeIR
            if (inner != null) { name = inner.name; shape = LongLitIR(NativeContract.idOf(inner.contract), chain.src) }
        }
        return CallNativeIR(
            FUSED,
            MakeRecordIR(
                listOf(
                    FieldIR("value", chain),
                    FieldIR("name", StringLitIR(name, chain.src)),
                    FieldIR("shape", shape),
                    FieldIR("site", StringLitIR(site, chain.src)),
                    FieldIR("replaced", StringLitIR(names.joinToString(","), chain.src)),
                ),
                chain.src,
            ),
            chain.src,
            maySuspend = (fallback as? CallNativeIR)?.maySuspend ?: false,
        )
    }

    /**
     * The natives [n] calls — read off the `__native_contract` wrappers already
     * around them, or plain in a wrapper's body not yet rewritten — and those
     * of each wrapper it calls whose body is itself a fused chain.
     */
    private fun collectNatives(n: NodeIR, into: MutableSet<String>, lookup: ((Hash) -> FunctionIR?)?, depth: Int) {
        if (n is CallNativeIR && n.name == CHECK) {
            val rec = n.arg as? MakeRecordIR
            (rec?.fields?.firstOrNull { it.name == "name" }?.value as? StringLitIR)?.let { into += it.value }
        } else if (n is CallNativeIR && n.name != FUSED) {
            into += n.name
        }
        if (n is CallDirectIR && depth < 4) wrapperChain(n, lookup, depth)?.fallback?.let { collectNatives(it, into, lookup, depth + 1) }
        n.forEachChildIR { collectNatives(it, into, lookup, depth) }
    }

    /** The fused chain [n]'s callee's body is, when [n] calls a function whose body is one. */
    private fun wrapperChain(n: NodeIR, lookup: ((Hash) -> FunctionIR?)?, depth: Int): FusedChainIR? {
        if (n !is CallDirectIR || lookup == null || depth >= 4) return null
        var body = lookup(n.targetHash)?.body ?: return null
        while (body is BlockIR) body = body.result
        return when (body) {
            is FusedChainIR -> body
            is CallDirectIR -> wrapperChain(body, lookup, depth + 1)
            else -> null
        }
    }
}
