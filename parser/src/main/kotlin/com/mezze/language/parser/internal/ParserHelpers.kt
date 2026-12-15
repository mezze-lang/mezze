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

/*
 * A token's END is the position of its LAST character, inclusive, as every [Loc]
 * end is. A token whose text runs over lines (a multi-line string) ends on a later
 * line; one whose last character is itself a newline (a NEWLINE token) ends AT
 * that newline, on the line it ends — not at "column 0" of the next line, which
 * is no column at all, and which reached every span that closed on a newline.
 */
internal fun tokenEndLine(token: Token): Int {
    val text = token.text
    if (text.indexOf('\n') < 0) return token.line
    var newlines = 0
    for (i in 0 until text.length - 1) if (text[i] == '\n') newlines++
    return token.line + newlines
}

internal fun tokenEndCol(token: Token): Int {
    val text = token.text
    if (text.isEmpty()) return token.column - 1
    val last = text.length - 1
    val newlineBefore = if (last == 0) -1 else text.lastIndexOf('\n', last - 1)
    return if (newlineBefore == -1) token.column + last else last - newlineBefore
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

/**
 * P0139: [at] is another language's spelling — `not x`, `return x`, a tuple, a
 * positional field. The error points at the foreign word itself (not the token
 * the parser happened to stop on) and its hint gives Mezze's own form.
 */
internal fun notMezzeSyntax(
    message: String,
    hint: String,
    at: Loc,
    stream: TokenStream,
    source: String?,
    file: String?,
): ParseException = ParseException(
    message,
    stream.getSourcePosition(),
    at.startLine,
    at.startCol,
    source,
    file,
    length = if (at.endLine == at.startLine) (at.endCol - at.startCol + 1).coerceAtLeast(1) else 1,
    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
    hints = listOf(hint),
)

/** What follows `not` / `return` in [stream], as source text for a hint: a name or a literal, else null. */
internal fun simpleOperandText(stream: TokenStream): String? {
    val t = stream.current() ?: return null
    return when (t.type) {
        TokenType.IDENTIFIER, TokenType.INTEGER, TokenType.FLOAT, TokenType.BOOLEAN -> t.text
        else -> null
    }
}

/**
 * `not x` / `return x` (or `not(x)`): the reader came from a language where these
 * are keywords. Mezze has neither — Bool negation is a method, and a body's value
 * is its result — so say that, rather than "function calls must use {}".
 * Null when [name] is neither.
 */
internal fun foreignKeywordCall(
    name: String,
    nameLoc: Loc,
    operand: TokenStream,
    source: String?,
    file: String?,
): ParseException? {
    val arg = simpleOperandText(operand)
    return when (name) {
        "not" -> notMezzeSyntax(
            "Mezze has no `not` operator: negate a Bool with its `.not {}` method",
            if (arg != null) "write `$arg.not {}`; for an expression, parenthesise it first: `(a == b).not {}`"
            else "write `b.not {}`; for an expression, parenthesise it first: `(a == b).not {}`",
            nameLoc, operand, source, file,
        )
        "return" -> notMezzeSyntax(
            "Mezze has no `return` keyword: a function's result is the value of its body",
            (if (arg != null) "write `$arg` on its own" else "write the value on its own") +
                " — in a `do` block, the last expression is the block's result. To leave early, " +
                "`std::effects::early_return` has a `return` function: `return { val = ${arg ?: "v"} }`, " +
                "run under `perform EarlyReturn in …`",
            nameLoc, operand, source, file,
        )
        else -> null
    }
}

/**
 * `t.0`: a tuple's positional field. [atDot] is the stream at the `.`; null unless
 * a number follows it directly. Without this the member access just ended there
 * and the error named whatever a top-level declaration expected next.
 */
internal fun positionalField(atDot: TokenStream, source: String?, file: String?): ParseException? {
    val dot = atDot.current() ?: return null
    val num = atDot.peek(1) ?: return null
    if (dot.type != TokenType.DOT || (num.type != TokenType.INTEGER && num.type != TokenType.FLOAT)) return null
    if (num.line != dot.line || num.column != dot.column + 1) return null
    val index = num.text.substringBefore('.')
    return notMezzeSyntax(
        "Mezze has no tuples, so there is no positional field `.${num.text}`",
        "group the values in a record and read a field by its name: `{ first = a, second = b }.first`; " +
            "for an element of a list, `xs.get { index = $index }`",
        Loc(file ?: "<unknown>", dot.line, dot.column, num.line, tokenEndCol(num)),
        atDot, source, file,
    )
}

/**
 * `(a, b)`: a tuple. [atComma] is the stream at the `,` after the first element of
 * a parenthesised expression — where the parser wanted the `)`.
 */
internal fun tupleLiteral(atComma: TokenStream, source: String?, file: String?): ParseException? {
    val comma = atComma.current() ?: return null
    if (comma.type != TokenType.COMMA) return null
    return notMezzeSyntax(
        "Mezze has no tuples: group values in a record instead",
        "name each value — `{ first = a, second = b }` — and read one back by its name, `r.first`",
        tokenLoc(comma, file ?: "<unknown>"),
        atComma, source, file,
    )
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
