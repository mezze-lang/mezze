package com.mezze.language.truffleir

/**
 * Whether a function IS Int's natural three-way comparison — the comparator the stdlib's sorted
 * containers build from `Ord`:
 *
 *     { a, b } -> if a < b then 0 - 1 else if b < a then 1 else 0
 *
 * specialised for Int, where both `<` are inline long comparisons of the two parameters.
 *
 * WHY: a sorted map or set stores its comparator and calls it from Java for every comparison — a
 * boundary call into the guest, ~17 ns, about 14 of them per lookup and per element of a sort
 * (`sorted_map::get` 14 ns on a small map, `from_map` 458 ns an entry, perf/areas/maps.md). When the
 * comparator is exactly this function its answer is `Long.compare` (or the BigInteger compare for a
 * grown Int), so the runtime may compare natively. The decision is STRUCTURAL — the body, the operator
 * and the slot kinds — never a name: a newtype over Int with its own `Ord` builds a different body
 * and is not recognised.
 */
object NaturalIntOrder {

    @JvmStatic
    fun isIntCompare(fn: FunctionIR): Boolean {
        if (fn.captureSlots.isNotEmpty()) return false
        if (fn.paramSlots != listOf(SlotKind.LONG, SlotKind.LONG)) return false
        val outer = fn.body as? IfIR ?: return false
        if (!isLt(outer.cond, 0, 1) || !isMinusOne(outer.thenBr)) return false
        val inner = outer.elseBr as? IfIR ?: return false
        return isLt(inner.cond, 1, 0) && isLong(inner.thenBr, 1L) && isLong(inner.elseBr, 0L)
    }

    private fun isLt(n: NodeIR, l: Int, r: Int): Boolean =
        n is InlineBinaryOpIR && n.op == InlineOp.LT && isParam(n.left, l) && isParam(n.right, r)

    private fun isParam(n: NodeIR, slot: Int): Boolean =
        (n is ReadLocalIR && n.slot == slot && n.kind == SlotKind.LONG) ||
            (n is ReadArgIR && n.index == slot && n.kind == SlotKind.LONG)

    private fun isLong(n: NodeIR, v: Long): Boolean = n is LongLitIR && n.value == v

    private fun isMinusOne(n: NodeIR): Boolean =
        isLong(n, -1L) ||
            (n is InlineBinaryOpIR && n.op == InlineOp.SUB && isLong(n.left, 0L) && isLong(n.right, 1L))
}
