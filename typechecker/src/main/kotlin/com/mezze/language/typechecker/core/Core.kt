package com.mezze.language.typechecker.core

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.DeclIdentity
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.typechecker.context.ContextBuilder
import com.mezze.language.typechecker.context.DeclarationRegistry
import com.mezze.language.typechecker.context.TypingContext
import com.mezze.language.typechecker.module.ModuleImportContext
import com.mezze.language.typedast.TypedModule

/** What a module's inference reads: its syntax and the declarations in scope. */
class CoreInput(
    val module: ParsedModule,
    val context: TypingContext,
    val registry: DeclarationRegistry,
    val build: ContextBuilder.BuildResult,
    val imports: ModuleImportContext?,
    val identityNames: DeclIdentity.NameResolver,
    val path: String?,
    /** What each performer in scope adds to a `perform` that installs it, by the performer's name. */
    val performerAdded: Map<String, Set<String>> = emptyMap(),
)

/** A checked module: its typed tree, each top-level binding's type, and each call site's instantiated callee arrow. */
class CoreOutput(
    val typed: TypedModule,
    val types: Map<String, MezzeType>,
    val callArrows: Map<Loc, MezzeType>,
    /** Names bound and never used, each where it was bound. */
    val unused: List<Unused>,
) {
    /** What each top-level binding's value performs as the module loads, for those that perform anything. */
    var loads: Map<String, Loads> = emptyMap()

    /** What the module's patterns warn of, as the current core words it. */
    var patternWarnings: List<String> = emptyList()

    /** Each handler of a `perform` whose effect nothing in its body performs, beside handlers that do fire. */
    var deadHandlers: List<DeadHandler> = emptyList()
}

/** A [performer] in a `perform` list at [loc] whose [effect] nothing in the body performs. */
data class DeadHandler(val performer: String, val effect: String, val loc: com.mezze.language.parsedast.Loc?)

/**
 * A name bound and never used, where it was bound. What bound it decides how the
 * warning says to write it instead: a parameter is removed, a `let` is removed (its
 * expression kept as a statement if it must run), and a pattern's name is written by
 * its slot in [patterns] — a field left out, a position as `_`, a list's tail as `...`.
 */
class Unused(val name: String, val loc: Loc, val kind: Kind, val patterns: List<com.mezze.language.parsedast.ParsedPattern> = emptyList()) {
    enum class Kind { PARAMETER, PATTERN, LET }
}

/** What evaluating a top-level value performs: the effects left unhandled, and whether a `perform` discharged any. */
class Loads(val effects: Set<String>, val instances: Set<MezzeType.EffectInstance>, val performed: Boolean)

/** What the new core made of a module: its typed tree, or the faults it rejects it for. */
sealed class CoreResult {
    class Checked(val out: CoreOutput) : CoreResult()
    class Rejected(val rejection: Rejection) : CoreResult()
}

/** Runs the new core beside or instead of the current one, as [CoreSwitch] says. */
object CoreRun {
    /** The module walked again to report it: what the new core rejects it for. */
    private fun diagnose(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput): Rejection {
        var found: Rejection? = null
        try {
            scope {
                val checker = Checker(input)
                val diagnosis = Diagnosis(checker)
                checker.diag = diagnosis
                try {
                    checker.check()
                } catch (e: Diagnosed) {
                } catch (e: TypeError) {
                    diagnosis.outside(e)
                } catch (e: Unsupported) {
                    diagnosis.unworded("in a rejected program, ${e.reason}")
                } catch (e: com.mezze.language.typechecker.TypeCheckError) {
                    diagnosis.thrown(e)
                }
                found = diagnosis.rejection()
                throw Diagnosed
            }
        } catch (e: Diagnosed) {
        }
        return found!!
    }

    /** The new core's result for [input], or null when the module is the current core's: counted either way. */
    fun tryNew(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput): CoreResult? {
        val t0 = System.nanoTime()
        return try {
            CoreResult.Checked(scope { Checker(input).check() }).also { CoreSwitch.coreNanos.addAndGet(System.nanoTime() - t0) }
        } catch (e: Unsupported) {
            CoreSwitch.unsupportedNanos.addAndGet(System.nanoTime() - t0)
            if (CoreSwitch.only && CoreSwitch.mode == CoreSwitch.Mode.NEW) return CoreResult.Rejected(unhandled(input, e.reason))
            CoreSwitch.fellBack(input.path, e.reason)
            null
        } catch (e: TypeError) {
            rejected(input, scope, t0, e.kind, e)
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            rejected(input, scope, t0, "a diagnostic of the shared front end", e)
        }
    }

    /** A module the core has no diagnostic for: reported as one it cannot check, saying why. */
    private fun unhandled(input: CoreInput, reason: String): Rejection {
        if (System.getenv("MEZZE_CORE_VERBOSE") != null) System.err.println("CORE only-unhandled ${input.path}: $reason")
        return Rejection(
            listOf(com.mezze.language.typechecker.TypeChecker.TypeCheckError(
                phase = "Type Checking", message = "The typechecker cannot check this module: $reason.", loc = input.module.decls.firstOrNull()?.loc,
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE,
            )),
            emptyList(), emptyList(), emptyList(), emptyList(), null,
        )
    }

    private fun rejected(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput, t0: Long, kind: String, first: Throwable): CoreResult? {
        val rejection = diagnose(input, scope)
        CoreSwitch.rejectedNanos.addAndGet(System.nanoTime() - t0)
        if (rejection.unworded == null) return CoreResult.Rejected(rejection)
        if (CoreSwitch.only && CoreSwitch.mode == CoreSwitch.Mode.NEW) {
            if (System.getenv("MEZZE_CORE_VERBOSE") != null) System.err.println("CORE only-unworded ${input.path}: $kind: ${rejection.unworded}")
            if (rejection.typing.isNotEmpty() || rejection.solving.isNotEmpty() || rejection.undefined.isNotEmpty() || rejection.after.isNotEmpty()) return CoreResult.Rejected(rejection)
            // A fault only the first walk came to: reported as that walk found it.
            val found = when (first) {
                is com.mezze.language.typechecker.TypeCheckError -> first.all()
                is TypeError -> listOf(first.worded?.invoke() ?: com.mezze.language.typechecker.TypeCheckError(
                    (first.message ?: first.kind).replaceFirstChar { it.uppercase() }, (first.node as? com.mezze.language.parsedast.ParsedExpr)?.loc ?: input.module.decls.firstOrNull()?.loc,
                    code = first.code ?: com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, hints = first.hints,
                ))
                else -> return CoreResult.Rejected(unhandled(input, "a rejected program ($kind): ${rejection.unworded}"))
            }
            return CoreResult.Rejected(Rejection(found.map { e ->
                com.mezze.language.typechecker.TypeChecker.TypeCheckError(
                    phase = "Type Checking", message = e.message, loc = e.loc, errorType = e.errorType, metadata = e.metadata, code = e.code, hints = e.hints, fixHints = e.fixHints,
                )
            }, emptyList(), emptyList(), emptyList(), emptyList(), null, rejection.partial, rejection.expectedTypeAt))
        }
        // A fault this core does not word yet: the current core reports the module.
        CoreSwitch.fellBack(input.path, "a rejected program ($kind)")
        return null
    }

    /** Both cores' trees for a module the current core accepted, compared. Nothing the new core does breaks the check. */
    fun diff(input: CoreInput, old: TypedModule?, norm: (MezzeType) -> MezzeType, scope: (() -> CoreOutput) -> CoreOutput) {
        if (old == null) return
        val t0 = System.nanoTime()
        val out = try {
            scope { Checker(input).check() }
        } catch (e: Unsupported) {
            CoreSwitch.dump(input.path, "old", old, norm)
            CoreSwitch.fellBack(input.path, e.reason); return
        } catch (e: TypeError) {
            CoreSwitch.dump(input.path, "old", old, norm)
            // Where the new core would report it: what to look at when the rejection is the new core's mistake.
            val where = if (System.getenv("MEZZE_CORE_ORIGIN") == null) "" else try {
                val r = diagnose(input, scope)
                val first = (r.typing + r.solving).firstOrNull()
                " — reported as ${first?.let { "${it.code} @${it.loc?.startLine}:${it.loc?.startCol} ${it.message.take(160)}" } ?: r.undefined.firstOrNull()?.let { "undefined ${it.name} @${it.loc?.startLine}" }}; unworded: ${r.unworded}"
            } catch (x: Throwable) { " — not diagnosed: $x" }
            CoreSwitch.rejectedByNew(input.path, e.kind, (e.message ?: "") + where); return
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            CoreSwitch.rejectedByNew(input.path, "diagnostic", e.message ?: ""); return
        } catch (e: Throwable) {
            CoreSwitch.dump(input.path, "old", old, norm)
            CoreSwitch.crash(input.path, e); return
        }
        CoreSwitch.coreNanos.addAndGet(System.nanoTime() - t0)
        try {
            CoreSwitch.compared(input.path, old, out.typed, norm)
        } catch (e: Throwable) {
            CoreSwitch.crash(input.path, e)
        }
    }

    /**
     * A module the current core rejected with [old]: the new core must reject it
     * too — by its inference, or by what [finish] runs after it — and with the
     * same diagnostics, which [worded] makes of what its inference found.
     */
    fun diffRejected(
        input: CoreInput, old: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>, scope: (() -> CoreOutput) -> CoreOutput,
        worded: (Rejection) -> List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>,
        finish: (CoreOutput) -> List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>?,
    ) {
        val first = old.firstOrNull()
        val why = "${first?.code}: ${first?.message?.take(160)} @${first?.loc?.startLine}"
        var new: List<com.mezze.language.typechecker.TypeChecker.TypeCheckError>? = null
        var outcome: String
        try {
            new = finish(scope { Checker(input).check() })
            outcome = if (new == null) "accepted" else "finish"
        } catch (e: Unsupported) {
            outcome = "unsupported\t${e.reason}"
        } catch (e: TypeError) {
            val rejection = try { diagnose(input, scope) } catch (x: Throwable) { CoreSwitch.crash(input.path, x); return }
            if (rejection.unworded == null) { new = worded(rejection); outcome = "diagnosed\t${e.kind}\t${rejection.families.joinToString(",")}" }
            else outcome = "unworded\t${e.kind}\t${rejection.unworded}\t${e.message}"
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            val rejection = try { diagnose(input, scope) } catch (x: Throwable) { CoreSwitch.crash(input.path, x); return }
            if (rejection.unworded == null) { new = worded(rejection); outcome = "diagnosed\tthrown\t${rejection.families.joinToString(",")}" }
            else outcome = "unworded\tthrown\t${rejection.unworded}\t${e.message}"
        } catch (e: Throwable) {
            CoreSwitch.crash(input.path, e); return
        }
        CoreSwitch.rejectedByOld(input.path, outcome == "accepted", why)
        CoreSwitch.diagnostics(input.path, old, new, outcome)
    }
}
