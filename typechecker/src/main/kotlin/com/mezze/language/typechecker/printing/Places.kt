package com.mezze.language.typechecker.printing

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedExpr
import com.mezze.language.parsedast.ParsedParens
import com.mezze.language.parsedast.ParsedRecordEntry
import com.mezze.language.parsedast.ParsedRecordLit
import com.mezze.language.parsedast.ParsedVariantConstruct

/**
 * Where in the code a [Mismatch] found inside two types is written: the field of a record literal, or of a constructor's
 * payload, that holds the value the two differ at — so the report is at `"2.0"` in `Circle { r = "2.0" }`, not over the
 * whole constructor.
 */
internal object Places {
    /** The value written at [m]'s place inside [e]; null where [e] does not write it (a name, a call's result, a spread). */
    fun of(e: ParsedExpr?, m: Mismatch): Loc? {
        if (e == null || m.place.isEmpty() && m.missing.isEmpty() && m.extra.isEmpty()) return null
        var x: ParsedExpr = unwrap(e)
        if (x is ParsedVariantConstruct) {
            if (m.constructor != null && x.constructor != m.constructor) return null
            x = unwrap(x.value ?: return null)
        }
        for (k in m.place) {
            val lit = x as? ParsedRecordLit ?: return null
            val f = lit.entries.firstOrNull { it is ParsedRecordEntry.Field && it.name == k } as? ParsedRecordEntry.Field ?: return null
            x = f.value?.let(::unwrap) ?: return f.loc
        }
        // A field the record has and should not: at that field.
        if (m.extra.size == 1) {
            val lit = x as? ParsedRecordLit ?: return null
            return (lit.entries.firstOrNull { it is ParsedRecordEntry.Field && it.name == m.extra[0] } as? ParsedRecordEntry.Field)?.loc
        }
        return if (m.place.isEmpty()) null else x.loc
    }

    /** [message], said of [m] where the report now points at the value itself: "but it is" that value becomes "but this is". */
    fun here(message: String, m: Mismatch): String {
        val a = m.actual ?: return message
        val shown = Shown.type(a)
        return if (message.endsWith(", but it is $shown")) message.removeSuffix(", but it is $shown") + ", but this is $shown" else message
    }

    private fun unwrap(e: ParsedExpr): ParsedExpr = if (e is ParsedParens) unwrap(e.expr) else e
}
