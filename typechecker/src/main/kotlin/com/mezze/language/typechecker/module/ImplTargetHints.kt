package com.mezze.language.typechecker.module

import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.ParsedPerformerDecl
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.util.StringDistance

/**
 * `impl Sumary for Post where { … }` with no `Sumary` in scope.
 *
 * `impl X for Y` names an ability (Y gets X's methods) or an effect (Y is a performer of X); with X neither, the
 * declaration was read as a performer, and reported as "Effect 'Sumary' is not defined" — though `Summary` the
 * ability is right there — and every call of a `Summary` method on a `Post` then failed again (V0402). This
 * rewords that one error to say what `Sumary` is not and what it is close to, at the name, and drops the
 * follow-on V0402s for the ability it was meant as on that type: one mistake, one error.
 */
object ImplTargetHints {

    fun reword(
        errors: List<TypeChecker.TypeCheckError>,
        module: ParsedModule?,
        abilities: Collection<String>,
        effects: Collection<String>,
    ): List<TypeChecker.TypeCheckError> {
        if (module == null || errors.none { it.code == ErrorCode.V0505_EFFECT_NOT_DEFINED }) return errors
        val performers = module.decls.filterIsInstance<ParsedPerformerDecl>()
        val dropped = HashSet<Pair<String, String>>()
        val out = errors.map { e ->
            if (e.code != ErrorCode.V0505_EFFECT_NOT_DEFINED) return@map e
            val d = performers.firstOrNull { it.loc == e.loc && !it.effect.isQualified } ?: return@map e
            val written = d.effect.localName
            val ability = StringDistance.closeNames(written, abilities.filter { it != written }, 1).firstOrNull()
            val effect = StringDistance.closeNames(written, effects.filter { it != written }, 1).firstOrNull()
            val meant = ability ?: effect
            if (meant == null) {
                // `impl Nothing for Post` where `Post` is a declared type: an ability was meant, not a performer.
                val forType = module.decls.any { it is com.mezze.language.parsedast.ParsedTypeDecl && it.name == d.performerName }
                return@map if (!forType) e else e.copy(
                    message = "There is no ability or effect named '$written'",
                    loc = d.effect.loc,
                    hints = listOf(
                        "`impl $written for ${d.performerName}` gives `${d.performerName}` the methods of an ability: declare it " +
                            "(`ability $written for 'a where { … }`) or import it with `use`",
                    ),
                )
            }
            val kind = if (ability != null) "ability" else "effect"
            if (ability != null) dropped += ability to d.performerName
            val at = d.effect.loc
            e.copy(
                message = "There is no ability or effect named '$written' — did you mean the $kind '$meant'?",
                loc = at,
                fixHints = listOf(FixHint.Suggestion(at, meant, "did you mean the $kind `$meant`?")),
            )
        }
        if (dropped.isEmpty()) return out
        // The calls that needed the impl the misspelling was meant to be: the same mistake, said again.
        return out.filterNot { e ->
            e.code == ErrorCode.V0402_ABILITY_NOT_SATISFIED &&
                dropped.any { (ability, type) -> e.message.contains("'$ability'") && e.message.startsWith("$type ") }
        }
    }
}
