package com.mezze.language.parser.internal

import com.mezze.language.parsedast.*
import com.mezze.language.parsedast.Loc
import com.mezze.language.parser.ParseException
import com.mezze.language.parser.internal.lib.*

internal val RESERVED_WORDS = setOf(
    // Runtime-bound names inside performer bodies, reserved at BINDING sites so
    // nothing can shadow them: `scope` (what `initialize_scope` returned) and
    // `cont` (the continuation handle: `cont.resume`, `cont.abort`, `cont.park`).
    // `abort` and `resume` are NOT reserved — they are fields of `cont`, and
    // ordinary identifiers everywhere else.
    "scope",
    "cont"
)

/**
 * `it` names the receiver inside an ability or inherent impl, the way `cont` and
 * `scope` name runtime values inside a handler. Unlike those two it is DECLARED,
 * as a parameter: every ability op takes `{ it, … }`, so any function shaped like
 * an op (`hash: { it: 'a } -> Int`, the iterator API's `{ it = xs }`) names its
 * parameter `it` too. So `it` is legal only as a PARAMETER and reserved at every
 * other binding site — a `let it` or a pattern binding `it` would shadow the
 * receiver inside an impl body.
 */
internal const val PARAM_ONLY_NAME = "it"

internal fun checkReservedName(name: String, isParameter: Boolean = false): String? {
    if (name.startsWith("__native")) {
        return "Names starting with '__native' are reserved for Mezze internals"
    }
    if (name in RESERVED_WORDS) {
        return "'$name' is a reserved word"
    }
    if (name == PARAM_ONLY_NAME && !isParameter) {
        return "'it' is a reserved word: it names the receiver in an impl, and may only be bound as a parameter"
    }
    return null
}

internal fun tokenEndLine(token: Token): Int {
    val text = token.text
    if (text.indexOf('\n') < 0) return token.line
    var newlines = 0
    for (c in text) if (c == '\n') newlines++
    return token.line + newlines
}

internal fun tokenEndCol(token: Token): Int {
    val lastNewline = token.text.lastIndexOf('\n')
    return if (lastNewline == -1) {
        token.column + token.text.length - 1
    } else {
        token.text.length - lastNewline - 1
    }
}

internal fun tokenLoc(token: Token, file: String): Loc {
    return Loc(
        file = file,
        startLine = token.line,
        startCol = token.column,
        endLine = tokenEndLine(token),
        endCol = tokenEndCol(token)
    )
}

internal fun spanLoc(startToken: Token, endToken: Token, file: String): Loc {
    return Loc(
        file = file,
        startLine = startToken.line,
        startCol = startToken.column,
        endLine = tokenEndLine(endToken),
        endCol = tokenEndCol(endToken)
    )
}

internal fun spanLocTo(startToken: Token, stream: TokenStream, file: String): Loc {
    val endToken = if (stream.position > 0) {
        stream.tokens.getOrNull(stream.position - 1) ?: startToken
    } else {
        startToken
    }
    return spanLoc(startToken, endToken, file)
}

internal fun streamLoc(stream: TokenStream, file: String): Loc {
    val token = stream.current() ?: stream.tokens.lastOrNull()
    return if (token != null) tokenLoc(token, file) else Loc(file, 1, 1, 1, 1)
}

internal fun createParseException(
    message: String,
    stream: TokenStream,
    source: String?,
    file: String?,
    code: com.mezze.language.parsedast.diagnostics.ErrorCode =
        com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED,
    hints: List<String> = emptyList(),
): ParseException {
    return ParseException(
        message,
        stream.getSourcePosition(),
        stream.getSourceLine(),
        stream.getSourceColumn(),
        source,
        file,
        code = code,
        hints = hints,
    )
}

/**
 * Post-processing: convert ParsedPerformerDecl that reference abilities into ParsedImplAbilityDecl.
 *
 * Since ability impls and effect impls share the `impl X for Y where { ... }` syntax,
 * the parser tries the effect impl parser first (which produces ParsedPerformerDecl). This pass
 * checks which ones actually reference a declared ability (not an effect) and converts those to
 * ParsedImplAbilityDecl.
 */
internal fun resolveParsedImplDeclarations(module: ParsedModule): ParsedModule {
    val abilityNames = module.decls.filterIsInstance<ParsedAbilityDecl>().map { it.name }.toSet()
    val effectNames = module.decls.filterIsInstance<ParsedEffectDecl>().map { it.name }.toSet()

    if (abilityNames.isEmpty()) return module

    val resolvedDecls = module.decls.map { decl ->
        if (decl is ParsedPerformerDecl &&
            ImplClassifier.isAbilityImpl(decl.effect.localName, abilityNames, effectNames)) {
            ImplClassifier.performerToAbilityImpl(
                perfDecl = decl,
                // A generic impl's performer name IS a type var (`impl Somable for 'a`),
                // which is a forall introduction; preserve it exactly as the historic
                // collectTypeVarNames(targetTypes) did. (ContextBuilder passes
                // emptyList() because it re-derives forallVars downstream.) #303
                forallVars = collectTypeVarNames(listOf(ParsedNamedType(decl.performerName, decl.effect.loc))),
                stripEmptyRecordParams = false,
                targetLoc = decl.effect.loc,
            )
        } else {
            decl
        }
    }

    return module.copy(decls = resolvedDecls)
}
