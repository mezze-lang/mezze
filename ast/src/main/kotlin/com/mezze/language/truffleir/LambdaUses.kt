package com.mezze.language.truffleir

/**
 * Whether a `let` bound to a lambda needs its value STORED at all.
 *
 * A non-tail call through a local bound to a lambda — `let f = { x } -> x + i` then `f { x = 0 }` — is
 * devirtualized by the bytecode compiler into a direct call to the lambda's function with its captures
 * passed in front, so it never reads the local. When EVERY use of the binding is such a call (or there is
 * no use at all), building the closure stores a `MezzeFunction` nothing reads — per iteration, in a loop:
 * `bench/cases/mechsurface` k2 4 766 ps an iteration and k9 (built, never called) 4 349, against a 419 loop
 * and 426 for the same call to a TOP-LEVEL function (2026-12-21).
 *
 * CONSERVATIVE: anything else that names the slot — a read, a write, a capture by another lambda, a tail call
 * through it, a `CallLocal` or dictionary slot, or a rebinding by a `let`, a pattern or an if-let binding —
 * counts as a use, and the closure is stored as before.
 */
object LambdaUses {

    @JvmStatic
    fun onlyCalledDirectly(slot: Int, rest: List<StmtIR>, result: NodeIR): Boolean {
        val w = Walker(slot)
        for (s in rest) {
            when (s) {
                is StmtIR.Let -> { if (s.slot == slot) return false; w.visit(s.value) }
                is StmtIR.Expr -> w.visit(s.node)
            }
            if (!w.ok) return false
        }
        w.visit(result)
        return w.ok
    }

    private class Walker(val slot: Int) {
        var ok = true

        fun visit(n: NodeIR) {
            if (!ok) return
            when (n) {
                is CallIndirectScalarIR -> {
                    val fn = n.function
                    if (!n.isTailCall && fn is ReadLocalIR && fn.slot == slot) {
                        n.args.forEach(::visit)   // the devirtualized call: its callee is no read
                        return
                    }
                }
                is ReadLocalIR -> if (n.slot == slot) { ok = false; return }
                is WriteLocalIR -> if (n.slot == slot) { ok = false; return }
                is CallLocalIR -> if (n.slot == slot) { ok = false; return }
                is DictMethodCallIR -> if (n.dictSlot == slot) { ok = false; return }
                is MakeLambdaIR -> if (n.captures.any { it.slot == slot }) { ok = false; return }
                is BlockIR -> {
                    for (s in n.stmts) {
                        when (s) {
                            is StmtIR.Let -> { if (s.slot == slot) { ok = false; return }; visit(s.value) }
                            is StmtIR.Expr -> visit(s.node)
                        }
                        if (!ok) return
                    }
                    visit(n.result)
                    return
                }
                is MatchIR -> if (n.cases.any { binds(it) }) { ok = false; return }
                else -> {}
            }
            n.forEachChildIR { visit(it) }
        }

        private fun binds(c: CaseIR): Boolean =
            c.bindings.any { it.slot == slot } || patternBinds(c.pattern) ||
                c.ifLetBindings.any { it.fieldSlots.contains(slot) || patternBinds(it.pattern) }

        private fun patternBinds(p: PatternIR): Boolean = when (p) {
            is PatternIR.Variant -> p.fieldSlots.contains(slot)
            is PatternIR.Record -> p.fieldSlots.contains(slot)
            is PatternIR.Wildcard -> p.slot == slot
            is PatternIR.Seq -> p.elementSlots.contains(slot) || p.restSlot == slot
            is PatternIR.StringInterp -> p.captureSlots.contains(slot)
            is PatternIR.Literal -> false
        }
    }
}
