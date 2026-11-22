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
    val unused: List<Pair<String, Loc>>,
)

/** Runs the new core beside or instead of the current one, as [CoreSwitch] says. */
object CoreRun {
    /** The new core's result for [input], or null when the module is the current core's: counted either way. */
    fun tryNew(input: CoreInput, scope: (() -> CoreOutput) -> CoreOutput): CoreOutput? {
        val t0 = System.nanoTime()
        return try {
            scope { Checker(input).check() }.also { CoreSwitch.coreNanos.addAndGet(System.nanoTime() - t0) }
        } catch (e: Unsupported) {
            CoreSwitch.unsupportedNanos.addAndGet(System.nanoTime() - t0)
            CoreSwitch.fellBack(input.path, e.reason)
            null
        } catch (e: TypeError) {
            // The program is at fault: the current core words the diagnostic.
            CoreSwitch.rejectedNanos.addAndGet(System.nanoTime() - t0)
            CoreSwitch.fellBack(input.path, "a rejected program (${e.kind})")
            null
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            CoreSwitch.rejectedNanos.addAndGet(System.nanoTime() - t0)
            CoreSwitch.fellBack(input.path, "a rejected program (a diagnostic of the shared front end)")
            null
        }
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
            CoreSwitch.rejectedByNew(input.path, e.kind, e.message ?: ""); return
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
     * A module the current core rejected with [why]: the new core must not accept
     * it — neither its inference nor what [finish] runs after it.
     */
    fun diffRejected(input: CoreInput, why: String, scope: (() -> CoreOutput) -> CoreOutput, finish: (CoreOutput) -> Boolean) {
        val accepted = try {
            finish(scope { Checker(input).check() })
        } catch (e: Unsupported) {
            false
        } catch (e: TypeError) {
            false
        } catch (e: com.mezze.language.typechecker.TypeCheckError) {
            false
        } catch (e: Throwable) {
            CoreSwitch.crash(input.path, e); return
        }
        CoreSwitch.rejectedByOld(input.path, accepted, why)
    }
}
