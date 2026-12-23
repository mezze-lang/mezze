package com.mezze.language.parsedast

import com.mezze.language.ast.OperatorMapping

private const val CHUNK = 18
private const val TEN_18 = 1_000_000_000_000_000_000L

/**
 * A literal past 64 bits (its decimal [digits], `-` allowed) as exact arithmetic on 18-digit pieces — the
 * growing Int's one literal form. Used by the typechecker's BigLiteralDesugaring and by the comptime encoder.
 */
fun bigLiteralExpansion(digits: String, nat: Boolean, loc: Loc): ParsedExpr =
    expandDigits(digits, loc) { v -> if (nat) ParsedNatLit(v, loc) else ParsedIntLit(v, loc) }

/** A `num//den` literal with a part past 64 bits, as exact Frac arithmetic: (num as Frac) / (den as Frac). */
fun bigFracExpansion(num: String, den: String, loc: Loc): ParsedExpr {
    val fracPiece = { v: Long -> ParsedFracLit(v, 1L, loc) }
    return ParsedBinaryOp(OperatorMapping.parse("/"), expandDigits(num, loc, fracPiece), expandDigits(den, loc, fracPiece), loc)
}

private fun expandDigits(digits: String, loc: Loc, lit: (Long) -> ParsedExpr): ParsedExpr {
    val negative = digits.startsWith("-")
    val mag = digits.removePrefix("-").trimStart('0').ifEmpty { "0" }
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
