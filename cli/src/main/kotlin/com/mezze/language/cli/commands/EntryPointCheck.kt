package com.mezze.language.cli.commands

import com.mezze.language.langservice.diagnostics.EntryPointRule
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedMetadata
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedLetDecl

/**
 * The CLI's front door to [EntryPointRule]: the entry the manifest names (`[[app]] entry = "…"`, any name) must
 * exist, and be `{} -> {} <*>` handling every effect it performs. The rule itself is in langservice, so the
 * language server applies the same one; what is the CLI's own here is the MISSING entry, whose message names the
 * manifest line that asked for it (the validated config is the CLI's).
 *
 * One place, because there were three — `mez check`, `mez build` and the wire runner each found the decl, checked
 * it, and wrote their own message. They had drifted: build and the runner rejected a MISSING entry, `check` skipped
 * its whole entry block when the decl was absent. So a manifest naming an entry no module defines passed `mez check`
 * and then failed `mez build`, and the one command whose job is to tell you in advance stayed quiet.
 */
object EntryPointCheck {

    /** An entry error with its code, and where it is when that is known, so every front door can print it as any other coded error. */
    data class Diagnostic(val code: ErrorCode, val message: String, val error: TypeChecker.TypeCheckError? = null) {
        /** The CLI's text form, matching every other coded error: with its place and hints, against [source] when given. */
        fun render(source: String? = null): String =
            if (error != null) com.mezze.language.langservice.printing.ErrorFormatter.formatReported(error, source)
            else "error[${code.display()}]: $message"

        /** As `--json` lists it. */
        fun json(): com.mezze.language.langservice.diagnostics.DiagnosticJson =
            if (error != null) com.mezze.language.langservice.diagnostics.JsonDiagnosticFormatter.fromTypeCheckError(error)
            else com.mezze.language.langservice.diagnostics.DiagnosticJson(
                com.mezze.language.langservice.diagnostics.Severity.ERROR, code = code.display(), message = message)
    }

    /**
     * The whole entry rule for a module: find the entry the manifest names, then judge it. Null when the entry is
     * present and acceptable. [parsed] (or, failing it, [source]) places the error at the entry's name; [projectRoot]
     * is where the performers an unhandled effect could use are looked for.
     */
    fun entryDiagnostic(
        decls: List<TypedLetDecl>,
        entryName: String,
        metadataByHash: Map<Hash, ParsedMetadata>,
        allEffects: Map<String, ParsedEffectDecl> = emptyMap(),
        performerEffects: Map<String, Set<String>> = emptyMap(),
        parsed: ParsedModule? = null,
        source: String? = null,
        projectRoot: java.io.File? = null,
    ): Diagnostic? {
        if (decls.none { it.name == entryName }) {
            return Diagnostic(ErrorCode.V0512_ENTRY_SIGNATURE, missingEntryMessage(entryName, decls.map { it.name }))
        }
        // The decl is judged first; only an entry that fails is parsed for where its name is, or has performers looked up.
        if (EntryPointRule.check(decls.first { it.name == entryName }) == EntryPointRule.Result.Ok) return null
        val error = EntryPointRule.diagnose(
            decls, entryName, parsed ?: EntryPointRule.parse(source), metadataByHash, allEffects, performerEffects,
            com.mezze.language.typechecker.module.ModuleCatalog(projectRoot?.toPath()),
        ) ?: return null
        return Diagnostic(error.code, error.message, error)
    }

    /** [entryDiagnostic] as the CLI prints it, without the source's lines; null when the entry is acceptable. */
    fun entryError(
        decls: List<TypedLetDecl>,
        entryName: String,
        metadataByHash: Map<Hash, ParsedMetadata>,
        allEffects: Map<String, ParsedEffectDecl> = emptyMap(),
        performerEffects: Map<String, Set<String>> = emptyMap(),
    ): String? = entryDiagnostic(decls, entryName, metadataByHash, allEffects, performerEffects)?.render()

    /**
     * The entry Mezze.toml names is not defined. Says which key and line named it
     * (from the validated config), what the app file does define that is close,
     * and how to fix it — the same shape as every other configuration error.
     */
    fun missingEntryMessage(entryName: String, defined: Collection<String>): String {
        val app = com.mezze.language.cli.config.ActiveConfig.current?.apps?.find { it.entry.value == entryName }
        val where = app?.let { " (Mezze.toml `entry = \"$entryName\"` at ${it.entry.source.label}, [[app]] \"${it.name.value}\", path ${it.path.value})" }
            ?: " (the entry named by Mezze.toml's `entry = \"$entryName\"`)"
        val near = com.mezze.language.cli.config.Suggest.closest(entryName, defined.toSet())
        val fix = if (near != null) "did you mean `$near`? fix: entry = \"$near\""
            else "fix: define `let $entryName = {} -> …`, or point `entry` at an existing function"
        return "App must define a '$entryName' function with type `{} -> {} <*>`$where — $fix"
    }
}
