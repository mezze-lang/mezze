package com.mezze.language.typechecker.phase

import com.mezze.language.parsedast.*

/**
 * THE GROWING Int (2026-12-21): an Int or Nat literal past 64 bits — until then parse error P0125 — becomes
 * exact arithmetic on 18-digit pieces: `123456789012345678901234567890` is
 * `(123456 * 10^18 + 789012345678901234) * 10^18 + 567890`, with `0 - …` for a negative one. The arithmetic
 * grows like any other, so no stage after this one needs a second literal form; the parsed tree keeps the
 * literal as written (its `big` digits), which is what the formatter and the diagnostics print.
 */
internal fun desugarBigLiteralsInParsedModule(module: ParsedModule): ParsedModule {
    fun hasBig(e: ParsedExpr): Boolean =
        (e is ParsedIntLit && e.big != null) || (e is ParsedNatLit && e.big != null) || (e is ParsedFracLit && e.isBig) ||
            e.children().any(::hasBig)

    var any = false
    module.decls.forEach { d -> d.forEachExpr { if (!any && hasBig(it)) any = true } }
    if (!any) return module

    fun rewrite(e: ParsedExpr): ParsedExpr = when {
        e is ParsedIntLit && e.big != null -> bigLiteralExpansion(e.big!!, nat = false, loc = e.loc)
        e is ParsedNatLit && e.big != null -> bigLiteralExpansion(e.big!!, nat = true, loc = e.loc)
        e is ParsedFracLit && e.isBig -> bigFracExpansion(e.numDigits(), e.denDigits(), e.loc)
        else -> e.mapChildren(::rewrite)
    }
    return module.copy(decls = module.decls.map { it.mapExprs(::rewrite) })
}
