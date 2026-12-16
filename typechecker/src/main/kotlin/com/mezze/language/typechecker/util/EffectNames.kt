package com.mezze.language.typechecker.util

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeCheckError
import com.mezze.language.typedast.Hash

/**
 * What an effect is CALLED inside the checker: the name its declaration gives it.
 *
 * An import may rename an effect (`use std::effects::log::{ Log as Logger }`) and a whole-module import
 * reaches one qualified (`use std::effects::log as l` then `l::Log`). Both spellings resolve to the
 * declaration through the module's scope, but an effect row is a set of NAMES, and every operation of the
 * effect — `info`, `println`, the declaration's own signatures — performs it under its declared name. So a
 * spelling is turned into that name where it is resolved; its identity (the hash) never depended on it.
 *
 * One name cannot then stand for two effects: a renamed effect whose declared name is also a DIFFERENT
 * effect here (`effect Log` declared beside `use std::effects::log::{ Log as StdLog }`) is refused where it
 * is written, rather than having the two merge into one row entry.
 */
internal object EffectNames {
    /**
     * The declared name of the effect [written] means, looked up with [lookup] (name, hash?) → declaration.
     * [stamped] is the hash the name was given where it was written, when it was. A name that resolves to
     * nothing is returned as written: saying it is unknown is the validator's job.
     */
    fun declared(written: String, stamped: Hash?, at: Loc?, lookup: (String, Hash?) -> ParsedEffectDecl?): String {
        val decl = (if (stamped != null) lookup(written, stamped) else null) ?: lookup(written, null) ?: return written
        val name = decl.name
        if (name == written) return written
        val held = lookup(name, null)
        if (held != null && held.contentHash != null && decl.contentHash != null && held.contentHash != decl.contentHash) {
            throw clash(written, name, at)
        }
        return name
    }

    /** [written] is another spelling of the effect declared as [name], and [name] here is a different effect. */
    fun clash(written: String, name: String, at: Loc?): TypeCheckError = TypeCheckError(
        "'$written' is the effect declared as '$name', and '$name' in this module is a different effect. " +
            "Effects are told apart in an effect row by their declared names, so one module cannot use two different effects both declared '$name'.",
        at, code = ErrorCode.V0701_DUPLICATE_DECLARATION,
        hints = listOf(
            "rename this module's own '$name' effect, or",
            "use the other '$name' from a separate module that does not need this one",
        ),
    )
}
