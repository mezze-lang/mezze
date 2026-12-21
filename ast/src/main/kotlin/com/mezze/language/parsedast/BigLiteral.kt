package com.mezze.language.parsedast

import com.mezze.language.ast.OperatorMapping

private const val CHUNK = 18
private const val TEN_18 = 1_000_000_000_000_000_000L

/**
 * A literal past 64 bits (its decimal [digits], `-` allowed) as exact arithmetic on 18-digit pieces — the
 * growing Int's one literal form. Used by the typechecker's BigLiteralDesugaring and by the comptime encoder.
 */
fun bigLiteralExpansion(digits: String, nat: Boolean, loc: Loc): ParsedExpr {
    val negative = digits.startsWith("-")
    val mag = digits.removePrefix("-").trimStart('0').ifEmpty { "0" }
    fun lit(v: Long): ParsedExpr = if (nat) ParsedNatLit(v, loc) else ParsedIntLit(v, loc)
    fun bin(op: String, l: ParsedExpr, r: ParsedExpr) = ParsedBinaryOp(OperatorMapping.parse(op), l, r, loc)

    val head = mag.length % CHUNK
    val pieces = buildList {
        if (head > 0) add(mag.substring(0, head))
        var i = head
        while (i < mag.length) { add(mag.substring(i, i + CHUNK)); i += CHUNK }
    }
    var acc: ParsedExpr = lit(pieces.first().toLong())
    for (p in pieces.drop(1)) acc = bin("+", bin("*", acc, lit(TEN_18)), lit(p.toLong()))
    return if (negative) bin("-", lit(0L), acc) else acc
}
