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

/** A failure at [t] that names the real mistake: fatal, so no other reading of the code replaces it. */
internal fun failAt(
    t: Token,
    message: String,
    code: com.mezze.language.parsedast.diagnostics.ErrorCode,
    hints: List<String> = emptyList(),
): ParseResult.Failure = ParseResult.Failure(message, t.position, t.line, t.column, isFatal = true, code = code, hints = hints)

/** The `=` of a `=>` at [at] (the two characters side by side), else null. */
internal fun fatArrowAt(at: TokenStream): Token? {
    val a = at.current() ?: return null
    val b = at.peek(1) ?: return null
    return if (a.type == TokenType.ASSIGN && b.type == TokenType.GT && b.line == a.line && b.column == a.column + 1) a else null
}

/**
 * Where a match arm wanted its `->`, at [at]: a `=>`, or a pattern that was the word `case`
 * (`case 1 -> 2`), says what was meant. Null when neither.
 */
internal fun armArrowMistake(at: TokenStream, source: String? = null): ParseResult.Failure? {
    // `Shipped(d) ->`: a constructor's fields matched by position, in parentheses.
    val paren = at.current()
    val ctor = if (at.position > 0) at.peek(-1) else null
    if (source != null && paren?.type == TokenType.LPAREN && ctor?.type == TokenType.IDENTIFIER &&
        ctor.text.first().isUpperCase() && ctor.line == paren.line) {
        HabitSource(at.buffer.array, source).parenPattern(at.position - 1, at.position)?.let { return it.toFailure(null) }
    }
    fatArrowAt(at)?.let {
        return failAt(
            it, "`=>` is not Mezze: an arm's pattern and its result are joined by `->`",
            com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            listOf("write `pattern -> result`"),
        )
    }
    val prev = if (at.position > 0) at.peek(-1) else null
    val cur = at.current()
    if (prev != null && cur != null && prev.type == TokenType.IDENTIFIER && prev.text == "case" && cur.line == prev.line) {
        return failAt(
            prev, "Mezze's match arms have no `case`: an arm starts with its pattern",
            com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            listOf("write `1 -> result`: each arm on its own line below `match x is`"),
        )
    }
    return null
}

/** Where an `if` wanted its `then`, at [at]: a `=` there is a comparison written with one `=`. */
internal fun ifConditionMistake(at: TokenStream, condition: String = "c", file: String? = null): ParseResult.Failure? {
    val t = at.current() ?: return null
    if (t.type == TokenType.COLON) {
        // `if c:` — Python's.
        return Habit(
            "Mezze's `if` takes `then`, not `:`",
            listOf("write `if $condition then … else …`; `else` is required, as an `if` is an expression"),
            t, fix = " then",
        ).toFailure(file)
    }
    if (t.type != TokenType.ASSIGN || fatArrowAt(at) != null) return null
    return failAt(
        t, "`=` does not compare: in a condition, equality is `==`",
        com.mezze.language.parsedast.diagnostics.ErrorCode.P0101_EXPECTED_TOKEN,
        listOf("write `if a == b then … else …`; `=` binds a name, in a `let`"),
    )
}

/** Where an `if` wanted its `else`, at [at] ([failure] says so): an `elif` is another language's; else what an `if` needs. */
internal fun elseMistake(at: TokenStream, failure: ParseResult.Failure): ParseResult.Failure {
    val t = at.current()
    if (t != null && t.type == TokenType.IDENTIFIER && t.text in setOf("elif", "elsif", "elseif")) {
        return failAt(
            t, "Mezze has no `${t.text}`: write `else if`",
            com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            listOf("`if a then x else if b then y else z`"),
        )
    }
    return ParseResult.Failure(
        failure.message, failure.position, failure.line, failure.column, failure.isFatal, failure.code,
        failure.hints + "an `if` is an expression, so it always has an `else`: `if c then a else b`",
    )
}

private const val OPERATORS = "`+ - * / % == != < <= > >= && || |>`"

/**
 * The message and hints of a lexer ERROR token with text [text]: a character Mezze has no use for
 * (named, with what Mezze writes instead when that is clear), or the lexer's own message.
 */
internal fun unexpectedCharacter(text: String): Pair<String, List<String>> {
    if (text.startsWith("Unterminated string")) return text to listOf("add a closing `\"` to terminate the string literal")
    if (text.length != 1) return text to emptyList()
    return when (val c = text[0]) {
        '$' -> "`$` is not a Mezze operator" to listOf(
            "`\$( … )` puts a value into a string, and only inside one: `\"total: \$(n)\"`",
            "Mezze's operators are $OPERATORS",
        )
        ';' -> "Mezze has no `;`: each statement goes on its own line" to listOf(
            "in a `do` block, write one statement per line, at the block's indentation",
        )
        '&' -> "`&` is not a Mezze operator" to listOf("logical and is `&&`")
        '^', '?' -> "`$c` is not a Mezze operator" to listOf("Mezze's operators are $OPERATORS")
        '\\' -> "`\\` belongs inside a string, as an escape (`\"\\n\"`)" to emptyList()
        '\'' -> "`'` does not start a string: Mezze's strings are in double quotes" to listOf(
            "write `\"…\"`; `'a` (a quote before a name) is a type variable",
        )
        else -> "Unexpected character '$c'" to emptyList()
    }
}

/**
 * What `return` returns, from the stream [at] at its first token: the rest of the line (to a
 * trailing `;`), as written. Null when that is nothing, or not one whole expression (it opens
 * a bracket it does not close).
 */
internal fun returnedText(at: TokenStream, source: String?): String? {
    if (source == null) return null
    val src = HabitSource(at.buffer.array, source)
    val i = at.position
    val t = src.tokens.getOrNull(i) ?: return null
    if (src.isEnd(i) || t.type == TokenType.NEWLINE || t.type == TokenType.COMMENT) return null
    var e = src.lineEnd(i)
    while (e > i && src.isStray(e)) e--
    var depth = 0
    for (k in i..e) when (src.tokens[k].type) {
        TokenType.LPAREN, TokenType.LBRACE, TokenType.LBRACKET -> depth++
        TokenType.RPAREN, TokenType.RBRACE, TokenType.RBRACKET -> { depth--; if (depth < 0) return null }
        else -> {}
    }
    return if (depth == 0) src.text(i, e) else null
}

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
            com.mezze.language.parsedast.diagnostics.ForeignSyntax.RETURN_MESSAGE,
            com.mezze.language.parsedast.diagnostics.ForeignSyntax.returnHint(returnedText(operand, source) ?: arg),
            nameLoc, operand, source, file,
        )
        "fn", "def" -> notMezzeSyntax(
            "Mezze has no `$name` keyword: a function is a lambda bound with `let`",
            "write `let f = { x: Int } -> x + 1`; it is called with named arguments, `f { x = 2 }`",
            nameLoc, operand, source, file,
        )
        "and", "or" -> notMezzeSyntax(
            "Mezze has no `$name` keyword: logical $name is `${if (name == "and") "&&" else "||"}`",
            "write `a ${if (name == "and") "&&" else "||"} b`",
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
    if (source != null) {
        // `(a, b) -> a + b`: a lambda's parameters in parentheses.
        val src = HabitSource(atComma.buffer.array, source)
        var open = atComma.position - 1
        var depth = 0
        while (open >= 0) {
            val ty = src.tokens[open].type
            if (ty == TokenType.RPAREN) depth++
            if (ty == TokenType.LPAREN) { if (depth == 0) break; depth-- }
            open--
        }
        val close = if (open >= 0) src.matching(open) else -1
        if (close > 0 && src.tokens[src.next(close)].type == TokenType.ARROW &&
            src.commaParts(open + 1, close).all { r -> r.first == r.last && src.tokens[r.first].type == TokenType.IDENTIFIER }) {
            val names = src.commaParts(open + 1, close).map { src.tokens[it.first].text }
            val params = names.joinToString(", ", "{ ", " }")
            return Habit(
                "A lambda's parameters go in braces, not parentheses: `$params -> …`",
                listOf("write `$params -> …`; a call then names them: `f { ${names.joinToString(", ") { "$it = …" }} }`"),
                src.tokens[open], src.tokens[close], fix = params,
            ).toException(source, file)
        }
    }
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
