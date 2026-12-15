package com.mezze.language.cli.commands

import com.mezze.language.parsedast.diagnostics.display
import com.mezze.language.parser.MezzeParser
import com.mezze.language.typechecker.StdlibSnapshotData
import com.mezze.language.typechecker.TypeChecker
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * A program checked the way the typechecker's own tests check one — `TypeChecker().checkParsedModule`
 * of the parsed source, prelude on — in a JVM with no precompiled stdlib on its class path, as a
 * `:typechecker` test JVM has none. Started by [CheckScopeParityTest]; prints one JSON object: whether
 * a snapshot was read (it must not have been), and every diagnostic as `code`, `message`, `line`, `col`.
 */
object SourceModeCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val file = Path.of(args[0]).toAbsolutePath()
        val parsed = MezzeParser().parseParsedModule(file.readText(), file.fileName.toString())
        val r = TypeChecker().checkParsedModule(parsed, file.parent, enablePrelude = true)
        val (errors, warnings) = when (r) {
            is TypeChecker.TypeCheckResult.Failure -> r.errors to r.warnings
            is TypeChecker.TypeCheckResult.Success -> emptyList<TypeChecker.TypeCheckError>() to r.warnings
        }
        fun entry(code: String?, message: String, line: Int?, col: Int?) = JsonObject(mapOf(
            "code" to JsonPrimitive(code), "message" to JsonPrimitive(message),
            "line" to JsonPrimitive(line), "col" to JsonPrimitive(col),
        ))
        val diagnostics = errors.map { entry(it.code.display(), it.message, it.loc?.startLine, it.loc?.startCol) } +
            warnings.map { entry(it.code?.display(), it.message, it.loc?.startLine, it.loc?.startCol) }
        println(JsonObject(mapOf(
            "snapshot" to JsonPrimitive(StdlibSnapshotData.present),
            "diagnostics" to JsonArray(diagnostics),
        )))
        System.out.flush()
        kotlin.system.exitProcess(0)
    }
}
