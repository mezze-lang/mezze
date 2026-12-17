package com.mezze.language.langservice.diagnostics

import com.mezze.language.ast.MezzeType
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedEffectDecl
import com.mezze.language.parsedast.ParsedLetDecl
import com.mezze.language.parsedast.ParsedMetadata
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.typechecker.TypeChecker
import com.mezze.language.typechecker.module.ModuleCatalog
import com.mezze.language.typedast.Hash
import com.mezze.language.typedast.TypedLetDecl

/**
 * The rule for an app's DECLARED entry point — the binding Mezze.toml's `[[app]] entry = "…"` names. `main` is
 * not special: whatever name the manifest gives is the entry, and nothing else is.
 *
 * The entry must have type `{} -> {} <*>` from the user's perspective, ignoring compiler-injected dictionary
 * params:
 *   - its param record has no user-visible fields and is closed (`{}`)
 *   - its return record has no user-visible fields and is closed (`{}`)        (both V0512)
 *   - its residual effect row carries NO concrete effect and is CLOSED — only the `*` performed-marker. The entry
 *     is the top of the program: nothing calls it, so nothing can handle what it leaves. A concrete effect left on
 *     the row leaks a suspended value at run time, and an open row (`<...>`, or a row variable inferred on it)
 *     leaves "whatever flows through" to a caller there is none of.                                  (V0514)
 *
 * The typechecker does not special-case the entry (the entry name comes from the manifest), so the rule is applied
 * by every front door that knows the manifest — `mez check`, `mez build`, `mez dev` and the language server —
 * through this one object, so that they cannot drift.
 */
object EntryPointRule {

    sealed class Result {
        object Ok : Result()
        data class NotAFunction(val actualType: MezzeType) : Result()
        data class WrongParamShape(val actualParamType: MezzeType, val visibleFieldNames: List<String>) : Result()
        data class WrongReturnShape(val actualReturnType: MezzeType) : Result()
        /**
         * Each unhandled effect by name, with its identity when the row carries one; [open] when the row is also
         * open (a row variable on it), which leaves more than these to a caller there is none of.
         */
        data class UnhandledEffects(val effects: List<Pair<String, Hash?>>, val open: Boolean = false) : Result()
    }

    fun check(decl: TypedLetDecl): Result {
        val type = decl.scheme.type
        if (type !is MezzeType.FunctionType) return Result.NotAFunction(type)

        val visibleParams = userVisibleFields(type.paramType)
            ?: return Result.WrongParamShape(type.paramType, emptyList())
        if (visibleParams.isNotEmpty()) {
            return Result.WrongParamShape(type.paramType, visibleParams.keys.toList())
        }

        if (!isEmptyClosedRecord(type.returnType)) {
            return Result.WrongReturnShape(type.returnType)
        }

        // `*` (performed) is not a concrete effect (absent from allEffectNames), so `{} -> {} <*>` is fine. A
        // concrete effect, or an open tail, is not: there is no host auto-discharge for "ambient" effects (a bare
        // `println` entry prints nothing).
        val residual = type.residualEffects
        val unhandled = residual?.allEffectNames?.sorted().orEmpty()
        val open = residual?.rowVar != null
        if (unhandled.isNotEmpty() || open) {
            return Result.UnhandledEffects(unhandled.map { it to residual?.effectHashes?.get(it) }, open)
        }

        return Result.Ok
    }

    /** The code a [Result] is reported under. */
    fun code(result: Result): ErrorCode =
        if (result is Result.UnhandledEffects) ErrorCode.V0514_ENTRY_EFFECT_UNHANDLED else ErrorCode.V0512_ENTRY_SIGNATURE

    /**
     * Where the entry is: the name in its `let`, from [parsed] (the module the entry is declared in) — else the
     * declaration's own span, else nothing.
     */
    fun nameLoc(parsed: ParsedModule?, decl: TypedLetDecl?, entryName: String): Loc? =
        parsed?.decls?.firstOrNull { it is ParsedLetDecl && it.isSimpleBinding && it.variableName == entryName }
            ?.let { (it as ParsedLetDecl).pattern.loc }
            // Named as the checked declaration names its file: the parse may have named it otherwise.
            ?.let { l -> decl?.loc?.file?.let { l.copy(file = it) } ?: l }
            ?: decl?.loc

    /** [source] parsed for [nameLoc], when the caller has its text but not its tree; null if it does not parse. */
    fun parse(source: String?): ParsedModule? = source?.let {
        runCatching { com.mezze.language.parser.MezzeParser().parseWithRecovery(it, file = "").module }.getOrNull()
    }

    /**
     * The entry [entryName] in [decls], judged: null when it is acceptable, or when it is not there (a MISSING
     * entry is the caller's to say — the CLI names the manifest line that asked for it).
     *
     * [catalog] is read for the performers each unhandled effect has, on this error path only; null leaves them out.
     */
    fun diagnose(
        decls: List<TypedLetDecl>,
        entryName: String,
        parsed: ParsedModule?,
        metadataByHash: Map<Hash, ParsedMetadata> = emptyMap(),
        allEffects: Map<String, ParsedEffectDecl> = emptyMap(),
        performerEffects: Map<String, Set<String>> = emptyMap(),
        catalog: ModuleCatalog? = null,
    ): TypeChecker.TypeCheckError? {
        val decl = decls.find { it.name == entryName } ?: return null
        val result = check(decl)
        if (result == Result.Ok) return null
        val message = errorMessage(result, entryName) ?: return null
        val hints = if (result is Result.UnhandledEffects) hints(result, metadataByHash, allEffects, performerEffects, catalog) else emptyList()
        return TypeChecker.TypeCheckError(
            phase = "entry",
            message = message,
            loc = nameLoc(parsed, decl, entryName),
            code = code(result),
            hints = hints,
        )
    }

    /** A [Result] as its one-line message, or null if Ok. The advice for an unhandled effect is in [hints]. */
    fun errorMessage(result: Result, entryName: String): String? = when (result) {
        Result.Ok -> null
        is Result.NotAFunction ->
            "Entry '$entryName' must be a function `{} -> {} <*>`, got: ${render(result.actualType)}"
        is Result.WrongParamShape -> {
            val extras = result.visibleFieldNames.takeIf { it.isNotEmpty() }?.joinToString(", ") { "`$it`" }
            val detail = if (extras != null) " — got fields: $extras" else " — got: ${render(result.actualParamType)}"
            "Entry '$entryName' must take no parameters (`{}`)$detail"
        }
        is Result.WrongReturnShape ->
            "Entry '$entryName' must return `{}`, got: ${render(result.actualReturnType)}"
        is Result.UnhandledEffects -> {
            val names = result.effects.map { it.first }
            val what = when {
                names.isEmpty() -> "has an open effect row, which leaves whatever flows through it to its caller"
                result.open -> "leaves ${list(names)} unhandled, and has an open effect row that leaves whatever else flows through it to its caller"
                else -> "leaves ${list(names)} unhandled"
            }
            "Entry '$entryName' $what — the entry is the top of the program, so no caller can handle " +
                "${if (names.size + (if (result.open) 1 else 0) > 1) "them" else "it"}, and it would leak at run time as a suspended value instead of a result. " +
                "Handle every effect inside the entry: wrap its body in `perform <Performer> in …`"
        }
    }

    /**
     * How to handle each effect [result] leaves: wrap the body in a performer, which performers there are for it,
     * who brought it (a performer the user installed whose op bodies perform it — `CoopAsync` performs `Time` for
     * its deadlines; the user never wrote `Time`), and its author's advice (`#{ unhandled: "…" }` on the effect),
     * looked up by hash, and by NAME when the effect arrived through a performer the module imported without the
     * effect itself.
     */
    fun hints(
        result: Result.UnhandledEffects,
        metadataByHash: Map<Hash, ParsedMetadata>,
        allEffects: Map<String, ParsedEffectDecl>,
        performerEffects: Map<String, Set<String>>,
        catalog: ModuleCatalog?,
    ): List<String> = buildList {
        for ((name, hash) in result.effects) {
            val parts = ArrayList<String>()
            val carriers = performerEffects.filterValues { name in it }.keys.sorted()
            when (carriers.size) {
                0 -> {}
                1 -> parts += "brought by `${carriers[0]}`, whose op bodies perform it, so a `$name` performer belongs beside it."
                else -> parts += "brought by ${carriers.joinToString(", ") { "`$it`" }}, whose op bodies perform it, so a `$name` performer belongs beside them."
            }
            (hash?.let { metadataByHash[it]?.unhandled } ?: allEffects[name]?.metadata?.unhandled)?.let { parts += it }
            val known = performersOf(name, allEffects[name], catalog)
            if (known != null) parts += if (known.isEmpty()) {
                "No performer for it is declared: write one, `impl $name for MyPerformer where { … }`, and `perform MyPerformer in …`."
            } else {
                val byModule = known.groupBy({ it.module }, { "`${it.name}`" })
                "Performers for it: " + byModule.entries.joinToString("; ") { (m, ps) -> "${ps.joinToString(", ")} (from `$m`)" } + "."
            }
            if (parts.isNotEmpty()) add("$name: ${parts.joinToString(" ")}")
        }
        if (result.open) {
            add("close the entry's row: write its type as `{} -> {} <*>` (or leave it unannotated) and handle every effect inside it")
        }
    }

    /**
     * The performers [catalog] knows for [effect]: the stdlib's when the effect is a stdlib one, and the project's
     * own in any case (a project may perform a stdlib effect its own way). Null without a catalog.
     */
    private fun performersOf(effect: String, decl: ParsedEffectDecl?, catalog: ModuleCatalog?): List<ModuleCatalog.Performer>? {
        catalog ?: return null
        return runCatching {
            val stdlib = decl?.loc?.file?.let { isStdlibFile(it) } ?: false
            ((if (stdlib) catalog.performersOf(effect, inStdlib = true) else emptyList()) +
                catalog.performersOf(effect, inStdlib = false)).distinct()
        }.getOrNull()
    }

    private fun isStdlibFile(file: String): Boolean =
        file.startsWith("std/") || file.startsWith("std::") || "/std/" in file.replace('\\', '/')

    private fun list(names: List<String>): String = when (names.size) {
        1 -> names[0]
        2 -> "${names[0]} and ${names[1]}"
        else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
    }

    /** Return user-visible fields, or null if not a closed record. */
    private fun userVisibleFields(type: MezzeType): Map<String, MezzeType>? {
        if (type !is MezzeType.RecordType) return null
        if (type.isOpen) return null
        return type.fields.filterKeys { !com.mezze.language.ast.MagicParams.isMagic(it) }
    }

    private fun isEmptyClosedRecord(type: MezzeType): Boolean =
        userVisibleFields(type)?.isEmpty() ?: false

    /**
     * Compact rendering for diagnostic messages. Strips dict params from
     * records. Falls back to type.toString() for shapes not special-cased.
     */
    private fun render(type: MezzeType): String = when (type) {
        is MezzeType.IntType -> "Int"
        is MezzeType.FloatType -> "Float"
        is MezzeType.StringType -> "Str"
        is MezzeType.RecordType -> {
            val visible = type.fields.filterKeys { !com.mezze.language.ast.MagicParams.isMagic(it) }
            if (visible.isEmpty() && type.isClosed) "{}"
            else if (visible.isEmpty()) "{ ... }"
            else {
                val body = visible.entries.joinToString(", ") { (k, v) -> "$k: ${render(v)}" }
                if (type.isOpen) "{ $body, ... }" else "{ $body }"
            }
        }
        is MezzeType.FunctionType -> {
            val params = render(type.paramType)
            val returns = render(type.returnType)
            val effects = if (type.effects != null) " <*>" else ""
            "$params -> $returns$effects"
        }
        is MezzeType.VarType -> "'${type.variable.name}"
        // A named variant — Bool among them, since it is a builtin variant rather
        // than a primitive — renders as its name, not as a Kotlin toString.
        is MezzeType.VariantType -> type.identity.displayNameOrNull() ?: type.toString()
        else -> type.toString()
    }
}
