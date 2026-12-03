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

/** A construct inference does not handle: the module is reported as one it cannot check, saying [reason]. */
class Unsupported(val reason: String) : RuntimeException(reason, null, false, false)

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

/** What inference made of a module: its typed tree, or the faults it rejects it for. */
sealed class CoreResult {
    class Checked(val out: CoreOutput) : CoreResult()
    class Rejected(val rejection: Rejection) : CoreResult()
}

/** Runs inference over a module and words what it rejects. */
object CoreRun {
    /** The module walked again to report it: what it is rejected for. */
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
                    diagnosis.unhandled(e.reason)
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

    /** [input] checked: its typed tree, or the faults it is rejected for. */
    fun check(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput): CoreResult {
        return try {
            CoreResult.Checked(scope { Checker(input).check() })
        } catch (e: Unsupported) {
            CoreResult.Rejected(unhandled(input, e.reason))
        } catch (e: TypeError) {
            rejected(input, scope, e)
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            rejected(input, scope, e)
        }
    }

    /** A module with a construct inference does not handle: reported as one it cannot check, saying why. */
    private fun unhandled(input: CoreInput, reason: String): Rejection = Rejection(
        listOf(com.mezze.language.typechecker.TypeChecker.TypeCheckError(
            phase = "Type Checking", message = "The typechecker cannot check this module: $reason.", loc = input.module.decls.firstOrNull()?.loc,
            code = com.mezze.language.parsedast.diagnostics.ErrorCode.I0001_UNKNOWN_TYPECHECK_FAILURE,
        )),
        emptyList(), emptyList(), emptyList(), emptyList(),
    )

    private fun rejected(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput, first: Throwable): CoreResult {
        val rejection = diagnose(input, scope)
        if (rejection.typing.isNotEmpty() || rejection.solving.isNotEmpty() || rejection.undefined.isNotEmpty() || rejection.after.isNotEmpty()) return CoreResult.Rejected(rejection)
        // A fault only the first walk came to: reported as that walk found it.
        val found = when (first) {
            is com.mezze.language.typechecker.TypeCheckError -> first.all()
            is TypeError -> listOf(first.worded?.invoke() ?: com.mezze.language.typechecker.TypeCheckError(
                (first.message ?: first.kind).replaceFirstChar { it.uppercase() }, (first.node as? com.mezze.language.parsedast.ParsedExpr)?.loc ?: input.module.decls.firstOrNull()?.loc,
                code = first.code ?: com.mezze.language.parsedast.diagnostics.ErrorCode.T0201_TYPE_MISMATCH, hints = first.hints,
            ))
            else -> throw first
        }
        return CoreResult.Rejected(Rejection(found.map { e ->
            com.mezze.language.typechecker.TypeChecker.TypeCheckError(
                phase = "Type Checking", message = e.message, loc = e.loc, errorType = e.errorType, metadata = e.metadata, code = e.code, hints = e.hints, fixHints = e.fixHints,
            )
        }, emptyList(), emptyList(), emptyList(), emptyList(), rejection.partial, rejection.expectedTypeAt))
    }
}

/** How many unifications and node visits inference took over the module last checked on this thread: what a scaling test reads. */
object CoreSteps {
    private val taken = ThreadLocal<LongArray?>()

    internal fun counted(steps: Long) { taken.get()?.let { it[0] = steps } }

    /** [body] run, and the steps inference took over the last module it checked on this thread — the one [body] asked about, its imports coming first. */
    fun <T> counting(body: () -> T): Pair<T, Long> {
        val before = taken.get()
        val mine = LongArray(1)
        taken.set(mine)
        try { return body() to mine[0] } finally { taken.set(before) }
    }
}
