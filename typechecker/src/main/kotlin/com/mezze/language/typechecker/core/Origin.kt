package com.mezze.language.typechecker.core

import com.mezze.language.parsedast.ParsedBinaryOp
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedFunctionCall
import com.mezze.language.parsedast.ParsedIdentifier
import com.mezze.language.parsedast.ParsedMemberAccess
import com.mezze.language.parsedast.ParsedRecordEntry
import com.mezze.language.parsedast.ParsedRecordLit

/**
 * What a call the checker types stands for in the program as written, where that is not the call's own shape: the one
 * thing a diagnostic asks to word a call as the program wrote it — never a field's name, a receiver's spelling or
 * the call's identity in some other set.
 */
internal sealed class Origin {
    /**
     * `a op b`, typed as the call `a.method { right = b }` of the operator's standard ability: [right] is the parameter
     * its right side is passed as, a name no program wrote. Its faults are the operator's, worded at its sides.
     */
    class Operator(val op: ParsedBinaryOp, val right: String) : Origin()

    /**
     * `Owner.op { … }` (or `perform Owner::op { … }`): an operation called through [owner], a name the checker resolved to
     * an effect, an ability or a type ([through]) — no value. Named `Owner.op`, as written; a value's method is named
     * by the method alone.
     */
    class Operation(val owner: String, val member: String, val through: Through) : Origin()

    enum class Through { EFFECT, ABILITY, TYPE }
}

/** The [Origin] of each call the checker made or resolved so, by identity: kept in this one place, asked by every diagnostic. */
internal class Origins {
    private val of = java.util.IdentityHashMap<ParsedExpr, Origin>()

    operator fun get(call: ParsedFunctionCall): Origin? = of[call]

    /** `a op b` as the call it stands for: `a.method { right = b }`, its origin the operator. */
    fun operator(e: ParsedBinaryOp, method: String, right: String): Pair<ParsedFunctionCall, ParsedMemberAccess> {
        val access = ParsedMemberAccess(e.left, method, e.loc)
        val call = ParsedFunctionCall(access, ParsedRecordLit(listOf(ParsedRecordEntry.Field(right, e.right, e.loc)), e.loc), e.loc)
        of[call] = Origin.Operator(e, right)
        return call to access
    }

    /** [call] calls operation [member] through [owner], resolved to be what [through] says. */
    fun operation(call: ParsedFunctionCall, owner: String, member: String, through: Origin.Through) {
        of[call] = Origin.Operation(owner, member, through)
    }

    /**
     * How [call]'s function is named in a diagnostic: `f` for a function, `map` for a value's method, `Log.log` for an
     * operation called through its effect, ability or type, the symbol for an operator; null for any other expression.
     */
    fun name(call: ParsedFunctionCall): String? = when (val o = of[call]) {
        is Origin.Operator -> o.op.op.symbol
        is Origin.Operation -> "${o.owner}.${o.member}"
        null -> when (val f = call.function) {
            is ParsedIdentifier -> f.localName
            is ParsedMemberAccess -> f.member
            else -> null
        }
    }
}
