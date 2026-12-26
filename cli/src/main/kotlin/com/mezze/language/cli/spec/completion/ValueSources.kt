package com.mezze.language.cli.spec.completion

import com.mezze.language.cli.commands.ExplainDocs
import com.mezze.language.cli.commands.ProjectRoot
import com.mezze.language.cli.config.ConfigCommand
import com.mezze.language.cli.config.ManifestScan
import com.mezze.language.cli.spec.Value
import com.mezze.language.cli.spec.ValueKind
import com.mezze.language.cli.toolchain.ToolchainPaths
import java.io.File

/** Where the candidates for each [ValueKind] come from: the project, the toolchain home, mez itself. */
object ValueSources {

    fun of(value: Value, cwd: File): Answer =
        if (value.kind == ValueKind.CHOICE) Answer.Candidates(value.choices.map { Candidate(it) }) else of(value.kind, cwd)

    fun of(kind: ValueKind, cwd: File): Answer = when (kind) {
        ValueKind.APP -> apps(cwd)
        ValueKind.MZ_FILE -> Answer.Files(mzOnly = true)
        ValueKind.PATH -> Answer.Files(mzOnly = false)
        ValueKind.DIR -> Answer.Directories
        ValueKind.ERROR_CODE -> errorCodes()
        ValueKind.TOOLCHAIN -> toolchains()
        ValueKind.CONFIG_KEY -> configKeys()
        ValueKind.CHOICE, ValueKind.TEXT, ValueKind.NUMBER -> Answer.NONE
    }

    /** The `[[app]]` names of the project [cwd] is in, each with its path. */
    private fun apps(cwd: File): Answer {
        val root = ProjectRoot.discover(cwd) ?: return Answer.NONE
        val text = File(root, "Mezze.toml").readText()
        return Answer.Candidates(ManifestScan.scan(text).apps.mapNotNull { app ->
            val name = (app.keys["name"] as? ManifestScan.Raw.Str)?.value ?: return@mapNotNull null
            Candidate(name, (app.keys["path"] as? ManifestScan.Raw.Str)?.value ?: "")
        })
    }

    /** Every error code with long-form docs, with the title they give it. */
    fun errorCodes(): Answer = Answer.Candidates(ExplainDocs.titles().map { (code, title) -> Candidate(code, title) })

    private fun toolchains(): Answer = Answer.Candidates(ToolchainPaths.resolve().installed().map { Candidate(it) })

    private fun configKeys(): Answer =
        Answer.Candidates(ConfigCommand.KEYS.distinctBy { it.key }.map { Candidate(it.key, it.where) })
}
