package com.mezze.language.parser.internal

import com.mezze.language.parsedast.*
import com.mezze.language.parser.*
import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.ast.OperatorMapping

import com.mezze.language.parser.internal.lib.*

private val PARSER_DEBUG = System.getProperty("parser.debug") == "true"

internal fun ParseSession.lookAheadForArrowAfterBrace(stream: TokenStream): Boolean {
    val pos = stream.position
    val tokens = stream.buffer.array

    if (pos >= tokens.size || tokens[pos].type != TokenType.LBRACE) return false
    val close = stream.buffer.closingBrace(pos)
    var after = if (close < 0) tokens.size else close + 1
    if (close >= 0) {
        while (after < tokens.size && tokens[after].type == TokenType.NEWLINE) after++
    }
    val result = close >= 0 && after < tokens.size && tokens[after].type == TokenType.ARROW
    if (PARSER_DEBUG) {
        println("[lookAheadForArrowAfterBrace] Looking at position ${stream.position}, found arrow: $result")
    }
    return result
}

/**
 * Expression parser specifically for if-let bindings in match guards.
 *
 * In the context `if let Pattern = Expression -> body`, the `->` after the expression
 * belongs to the match case, NOT to a lambda. This parser treats all `{...}` after
 * an identifier as function call arguments, never as lambda starts.
 *
 * This is necessary because normal expression parsing would see `getValue {x = n} -> v`
 * and think `{x = n} -> v` is a lambda (due to lookAheadForArrowAfterBrace).
 */
internal val ParseSession.ifLetBindingExpression: Parser<ParsedExpr>
    get() = { stream ->
        ifLetPostfixExpression(stream)
    }

internal val ParseSession.ifLetPostfixExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = primaryExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val token = currentStream.current()

            when (token?.type) {
                TokenType.LBRACE -> {
                    val args = recordLiteral(currentStream)
                    result = when (args) {
                        is ParseResult.Success -> {
                            val expr = result.value
                            when {
                                expr is ParsedVariantConstruct && expr.value == null -> {
                                    ParseResult.Success(
                                        ParsedVariantConstruct(
                                            constructor = expr.constructor,
                                            value = args.value,
                                            loc = expr.loc
                                        ),
                                        args.remaining
                                    )
                                }
                                expr is ParsedVariantConstruct -> {
                                    ParseResult.Success(
                                        expr.copy(value = args.value),
                                        args.remaining
                                    )
                                }
                                expr is ParsedIdentifier && expr.localName.firstOrNull()?.isUpperCase() == true -> {
                                    ParseResult.Success(
                                        ParsedVariantConstruct(
                                            constructor = expr.localName,
                                            value = args.value,
                                            loc = expr.loc.spanTo(args.value.loc)
                                        ),
                                        args.remaining
                                    )
                                }
                                else -> {
                                    ParseResult.Success(
                                        ParsedFunctionCall(
                                            result.value,
                                            args.value,
                                            loc = result.value.loc.spanTo(args.value.loc)
                                        ),
                                        args.remaining
                                    )
                                }
                            }
                        }
                        is ParseResult.Failure -> break
                    }
                }
                TokenType.DOT -> {
                    val dotStream = currentStream.advance()
                    // Newtype construction: Name.(expr)
                    if (dotStream.current()?.type == TokenType.LPAREN) {
                        val receiver = result.value
                        val typeName = when {
                            receiver is ParsedIdentifier -> receiver.localName
                            receiver is ParsedVariantConstruct && receiver.value == null -> receiver.constructor
                            else -> null
                        }
                        if (typeName != null) {
                            val afterLparen = skipNewlines(dotStream.advance())
                            val innerExpr = expression(afterLparen)
                            result = when (innerExpr) {
                                is ParseResult.Success -> {
                                    val rparen = tok(TokenType.RPAREN)(skipNewlines(innerExpr.remaining))
                                    when (rparen) {
                                        is ParseResult.Success -> {
                                            val file = currentFile ?: "<unknown>"
                                            ParseResult.Success(
                                                ParsedNewtypeConstruct(
                                                    typeName = typeName,
                                                    value = innerExpr.value,
                                                    loc = receiver.loc.spanTo(tokenLoc(rparen.value, file))
                                                ),
                                                rparen.remaining
                                            )
                                        }
                                        is ParseResult.Failure -> ParseResult.Failure(
                                            "Expected ')' to close newtype construction '$typeName.(...)'",
                                            rparen.position, rparen.line, rparen.column
                                        )
                                    }
                                }
                                is ParseResult.Failure -> ParseResult.Failure(
                                    "Expected expression inside newtype construction '$typeName.(...)'",
                                    innerExpr.position, innerExpr.line, innerExpr.column
                                )
                            }
                        } else {
                            result = ParseResult.Failure(
                                "Newtype construction '.(' requires a type name on the left, but got an expression. Did you mean to call a method? Use '.method_name {}' instead.",
                                currentStream.getSourcePosition(), currentStream.getSourceLine(), currentStream.getSourceColumn()
                            )
                        }
                    } else {
                        positionalField(currentStream, currentSource, currentFile)?.let { throw it }
                        val member = memberIdentifierParser(dotStream)
                        result = when (member) {
                            is ParseResult.Success -> {
                                val file = currentFile ?: "<unknown>"
                                val memberTokenLoc = tokenLoc(member.value, file)
                                ParseResult.Success(
                                    ParsedMemberAccess(
                                        result.value,
                                        member.value.text,
                                        loc = result.value.loc.spanTo(memberTokenLoc),
                                        memberLoc = memberTokenLoc
                                    ),
                                    member.remaining
                                )
                            }
                            is ParseResult.Failure -> break
                        }
                    }
                }
                else -> break
            }
        }

        result
    }

private val BRACE_BODY_OPERATORS = setOf(
    TokenType.PLUS, TokenType.MINUS, TokenType.STAR, TokenType.SLASH, TokenType.PERCENT,
    TokenType.EQ, TokenType.NEQ, TokenType.LT, TokenType.GT, TokenType.LTE, TokenType.GTE,
    TokenType.AND, TokenType.OR, TokenType.PIPE_OP,
)

internal val ParseSession.lambdaOrRecordExpression: Parser<ParsedExpr>
    get() = { stream ->
        if (stream.current()?.type != TokenType.LBRACE) {
            stream.gotFailure("Expected '{' to start a lambda or record literal, but got ")
        } else {
            val hasArrowAfterBrace = lookAheadForArrowAfterBrace(stream)

            if (hasArrowAfterBrace) {
                lambdaExpression(stream)
            } else {
                recordLiteral(stream)
            }
        }
    }

/**
 * `{ x: Int } x + 1` or `{ x: Int } => x + 1`, [atFirstField] at `x`: typed parameters, then on the
 * same line a body without the `->` between. Null when the braces are not followed that way (a
 * record literal written with `:` is P0129's).
 */
internal fun ParseSession.lambdaWithoutArrow(atFirstField: TokenStream): ParseResult.Failure? {
    val params = lambdaParameters(atFirstField) as? ParseResult.Success ?: return null
    if (params.value !is ParsedLambdaParams.Typed) return null
    val rbrace = tok(TokenType.RBRACE)(skipNewlines(params.remaining)) as? ParseResult.Success ?: return null
    val after = rbrace.remaining
    val next = after.current() ?: return null
    fatArrowAt(after)?.let {
        return failAt(
            it, "`=>` is not Mezze: a lambda's parameters and its body are joined by `->`",
            com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
            listOf("write `{ … } -> body`, e.g. `{ x: Int } -> x + 1`"),
        )
    }
    val ends = next.type in setOf(
        TokenType.EOF, TokenType.NEWLINE, TokenType.COMMENT, TokenType.COMMA,
        TokenType.RPAREN, TokenType.RBRACKET, TokenType.RBRACE,
    )
    if (ends || next.line != rbrace.value.line) return null
    return failAt(
        next, "Expected `->` after the lambda's parameters, but got ${tokenGotDescription(next)}",
        com.mezze.language.parsedast.diagnostics.ErrorCode.P0101_EXPECTED_TOKEN,
        listOf("a function is its parameters, `->`, then its body: `{ x: Int } -> x + 1`"),
    )
}


internal val ParseSession.lambdaExpression: Parser<ParsedExpr>
    get() = parser@{ stream ->

        when (val lbrace = tok(TokenType.LBRACE)(stream)) {
            is ParseResult.Failure -> return@parser lbrace
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val lbraceTok = lbrace.value
                val stream1 = skipNewlines(lbrace.remaining)

                when (val paramsResult = lambdaParameters(stream1)) {
                    is ParseResult.Failure -> return@parser paramsResult
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(paramsResult.remaining)
                        when (val rbrace = tok(TokenType.RBRACE)(stream2)) {
                            is ParseResult.Failure -> {
                                // `{ a b } -> …`, `{ a, b  -> …`: what may follow the parameters so far.
                                val tokens = stream2.buffer.array
                                var k = stream2.position - 1
                                while (k > 0 && (tokens[k].type == TokenType.NEWLINE || tokens[k].type == TokenType.COMMENT)) k--
                                val prev = tokens.getOrNull(k)
                                return@parser if (prev == null || prev.type == TokenType.LBRACE) stream2.gotFailure(
                                    "Expected a parameter name or `}` in the lambda's parameters, but got ",
                                    hints = listOf("a lambda is written `{ a, b } -> …`, or `{} -> …` with none"),
                                ) else {
                                    // `{ a = 1 } -> …`: a record, read as parameters for the `->` after it.
                                    val close = stream.buffer.closingBrace(stream.position)
                                    var arrowAt = close + 1
                                    while (close >= 0 && arrowAt < tokens.size && tokens[arrowAt].type == TokenType.NEWLINE) arrowAt++
                                    val arrow = tokens.getOrNull(arrowAt)?.takeIf { close >= 0 && it.type == TokenType.ARROW }
                                    val hints = if (stream2.current()?.type == TokenType.ASSIGN && arrow != null) listOf(
                                        "these braces are read as a lambda's parameters because of the `->` at line ${arrow.line}, column ${arrow.column}",
                                        "if they are a record, that `->` (or a `}` before it) does not belong",
                                    ) else listOf("parameters are separated by commas, and end with `}` before the `->`: `{ a, b } -> …`")
                                    habitSource(stream2).typeSyntax(stream2.position)?.toFailure(currentFile, fatal = false, depth = stream2.getSourcePosition()) ?: stream2.gotFailure(
                                        "Expected `,` or `}` after `${prev.text}` in the lambda's parameters, but got ",
                                        hints = hints,
                                    )
                                }
                            }
                            is ParseResult.Success -> {
                                val stream3 = skipNewlines(rbrace.remaining)
                                when (val arrow = tok(TokenType.ARROW)(stream3)) {
                                    is ParseResult.Failure -> return@parser arrow
                                    is ParseResult.Success -> {
                                        val stream4 = skipNewlines(arrow.remaining)

                                        // Targeted error: lambda body cannot be a `let`.
                                        // A lambda body is a single expression; `let` is
                                        // a statement and only legal inside a `do` block.
                                        // Catching this here gives the user the right
                                        // location (the arrow) and the right fix (`do`),
                                        // instead of the misleading "Do block must end
                                        // with a result expression" surfaced at the
                                        // enclosing let when the parser unwinds.
                                        val nextTok = stream4.current()
                                        if (nextTok?.type == TokenType.LET) {
                                            // Mark fatal so the enclosing do-block surfaces THIS
                                            // error verbatim instead of falling through to its
                                            // generic "Do block is empty / must end with result"
                                            // recovery message (cascade noise).
                                            return@parser ParseResult.Failure(
                                                "Lambda body cannot begin with `let` — `let` is a statement, " +
                                                    "and a lambda body is a single expression.",
                                                stream4.getSourcePosition(),
                                                nextTok.line,
                                                nextTok.column,
                                                isFatal = true,
                                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0121_LAMBDA_BODY_BARE_LET,
                                                hints = listOf(
                                                    "change `{ ... } ->` to `{ ... } -> do` and put the let-statements + final expression inside"
                                                )
                                            )
                                        }

                                        // Targeted error: `{params} -> Ret do body`.
                                        // Mezze lambdas don't take a return-type annotation
                                        // inline. Users who try this end up with the type as
                                        // the lambda body and a stray `do body` that silently
                                        // gets parsed as something else, hiding the param
                                        // bindings — the typechecker then says "n is undefined".
                                        // Catch the shape here.
                                        //
                                        // Heuristic: lookahead — capitalised identifier
                                        // (starts a type) immediately followed by `do`.
                                        // Conservative; doesn't trigger on lower-case body
                                        // expressions that happen to be a single identifier
                                        // (those legitimately can precede a `do` block as
                                        // separate statements in a do-block-wrapped lambda).
                                        if (nextTok != null && nextTok.type == TokenType.IDENTIFIER) {
                                            val firstChar = nextTok.text.firstOrNull()
                                            val isTypeName = firstChar != null && firstChar.isUpperCase()
                                            if (isTypeName) {
                                                // identifier args (e.g. `List Int`, `Result Int Str`).
                                                // Stop at newline, `do`, or anything that isn't an ident.
                                                var scan = stream4.advance()
                                                val typeTextParts = mutableListOf(nextTok.text)
                                                while (true) {
                                                    val t = scan.current() ?: break
                                                    if (t.type == TokenType.IDENTIFIER) {
                                                        typeTextParts.add(t.text)
                                                        scan = scan.advance()
                                                    } else break
                                                }
                                                val afterType = skipNewlines(scan)
                                                val maybeDo = afterType.current()
                                                if (maybeDo?.type == TokenType.DO) {
                                                    val typeText = typeTextParts.joinToString(" ")
                                                    return@parser ParseResult.Failure(
                                                        "Lambda return-type annotation isn't supported inline. " +
                                                            "Mezze infers return types — drop the `$typeText` and write `-> do body`. " +
                                                            "If you want to annotate the function's type, put it on the `let`: " +
                                                            "`let f: { ... } -> $typeText = { ... } -> do body`.",
                                                        stream4.getSourcePosition(),
                                                        nextTok.line,
                                                        nextTok.column,
                                                        isFatal = true,
                                                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0123_LAMBDA_INLINE_RETURN_TYPE,
                                                        hints = listOf(
                                                            "remove `$typeText` between `->` and `do` (return type is inferred)",
                                                            "or annotate the whole function: `let f: ... -> $typeText = { ... } -> do ...`"
                                                        )
                                                    )
                                                }
                                            }
                                        }

                                        when (val body = expression(stream4)) {
                                            is ParseResult.Failure -> return@parser body
                                            is ParseResult.Success -> {
                                                // Span from the opening brace through the body — covers
                                                // the whole `{ params } -> body` expression so the LSP
                                                // can find this lambda for any position inside.
                                                val lambdaLoc = spanLocTo(lbraceTok, body.remaining, file)
                                                ParseResult.Success(
                                                    ParsedLambda(paramsResult.value, body.value, returnType = null, abilityConstraints = emptyList(), loc = lambdaLoc),
                                                    body.remaining
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

internal val ParseSession.lambdaParameters: Parser<ParsedLambdaParams>
    get() = { stream ->
        val typedResult = typedLambdaParams(stream)
        when (typedResult) {
            is ParseResult.Success -> typedResult
            is ParseResult.Failure -> untypedLambdaParams(stream)
        }
    }

internal val ParseSession.lambdaParameterEntry: Parser<Pair<Token, ParsedTypeAnnotation?>>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val paramName = ident.value.text

                val reservedError = checkReservedName(paramName, isParameter = true)
                if (reservedError != null) {
                    // Use remaining position so this error "wins" over earlier failures,
                    // but report the token's line/column for better error pointing
                    ParseResult.Failure(
                        reservedError,
                        ident.remaining.getSourcePosition(),
                        ident.value.line,
                        ident.value.column
                    )
                } else {
                    val stream1 = ident.remaining

                    if (stream1.current()?.type == TokenType.COLON) {
                        val colon = tok(TokenType.COLON)(stream1)
                        when (colon) {
                            is ParseResult.Success -> {
                                val typeAnnotation = typeAnnotationParser(colon.remaining)
                                when (typeAnnotation) {
                                    is ParseResult.Success -> {
                                        ParseResult.Success(
                                            Pair(ident.value, typeAnnotation.value),
                                            typeAnnotation.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> typeAnnotation
                                }
                            }
                            is ParseResult.Failure -> colon
                        }
                    } else {
                        ParseResult.Success(Pair(ident.value, null), stream1)
                    }
                }
            }
            is ParseResult.Failure -> ident
        }
    }

internal val ParseSession.typedLambdaParams: Parser<ParsedLambdaParams>
    get() = { stream ->
        // {x: Int, y, z: String,} - allows mixed typed/untyped parameters with optional trailing comma
        // At least one parameter must have a type annotation for this to be considered typed
        val entries = Parsers.sepEndBy(lambdaParameterEntry, tok(TokenType.COMMA))(stream)
        when (entries) {
            is ParseResult.Success -> {
                val entryList = entries.value
                if (entryList.isEmpty()) {
                    stream.failure("Expected at least one parameter in lambda. Use {x} -> expr or {x: Type} -> expr")
                } else {
                    val hasTypedParam = entryList.any { it.second != null }
                    if (hasTypedParam) {
                        val file = currentFile ?: "<unknown>"
                        val recordEntries = entryList.map { (nameTok, typeAnnotation) ->
                            // Each parameter is where its NAME is written — what hover, highlight and rename point at.
                            val loc = tokenLoc(nameTok, file)
                            val finalType: ParsedTypeAnnotation = typeAnnotation ?: ParsedNamedType("'${nameTok.text}", loc)
                            ParsedRecordTypeEntry(nameTok.text, finalType, loc)
                        }
                        ParseResult.Success(ParsedLambdaParams.Typed(recordEntries), entries.remaining)
                    } else {
                        // All parameters are untyped, fail so we can try untyped parser
                        stream.failure("When using type annotations, at least one parameter must have a type. Use {x: Int} -> expr")
                    }
                }
            }
            is ParseResult.Failure -> entries
        }
    }

internal val ParseSession.untypedLambdaParams: Parser<ParsedLambdaParams>
    get() = parser@{ stream ->
        // {x, y,} or {x, y, ...,} or {} - allows optional trailing comma
        val params = Parsers.sepEndBy(identifierParser, tok(TokenType.COMMA))(stream)
        when (params) {
            is ParseResult.Success -> {
                val tokens = params.value

                for (token in tokens) {
                    val reservedError = checkReservedName(token.text, isParameter = true)
                    if (reservedError != null) {
                        return@parser ParseResult.Failure(
                            reservedError,
                            params.remaining.getSourcePosition(),
                            token.line,
                            token.column
                        )
                    }
                }

                val names = tokens.map { it.text }
                val file = currentFile ?: "<unknown>"
                val nameLocs = tokens.map { tokenLoc(it, file) }
                val stream1 = params.remaining

                val afterComma = if (stream1.current()?.type == TokenType.COMMA) {
                    skipNewlines(stream1.advance())
                } else {
                    stream1
                }

                val isOpen = afterComma.current()?.type == TokenType.ELLIPSIS

                val stream2 = if (isOpen) {
                    skipNewlines(afterComma.advance())  // Skip the ellipsis token
                } else {
                    afterComma
                }

                ParseResult.Success(ParsedLambdaParams.Untyped(names, isOpen, nameLocs), stream2)
            }
            is ParseResult.Failure -> params
        }
    }


internal val ParseSession.recordLiteral: Parser<ParsedExpr>
    get() = parser@{ stream ->
        // {x = 1, y = 2} or {x, y} (punning) or {...rest} or {x = 1, ...} (anonymous open record)
        val lbrace = tok(TokenType.LBRACE)(stream)
        when (lbrace) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val recordStartToken = lbrace.value

                // Explicit entry loop (instead of the shared sepEndBy combinator)
                // so comments between fields survive: collect an annotation block
                // before each entry and attach it. Bails to the combinator's
                // behaviour on the empty/spread/close cases.
                val collectedEntries = mutableListOf<ParsedRecordEntry>()
                var cur = skipNewlinesOnly(lbrace.remaining)
                var recordFailure: ParseResult.Failure? = null
                while (true) {
                    parseTick(cur)  // anti-hang: bounded work per record entry
                    val (afterAnn, ann) = skipNewlinesCollectAnnotations(cur)
                    cur = afterAnn
                    val here = cur.current()
                    // Stop at `}`. A trailing `...` with a `}` after it (possibly
                    // across newlines, for a multi-line record) is the open-record
                    // marker (handled below); a `...expr` spread is a real entry,
                    // so only bail on a bare `...` that closes the record.
                    if (here == null || here.type == TokenType.RBRACE) break
                    if (here.type == TokenType.ELLIPSIS &&
                        skipNewlinesOnly(cur.advance()).current()?.type == TokenType.RBRACE) break

                    val entryResult = recordLiteralEntryParser(cur)
                    if (entryResult !is ParseResult.Success) {
                        recordFailure = entryResult as? ParseResult.Failure
                        break
                    }
                    val entry = when (val e = entryResult.value) {
                        is ParsedRecordEntry.Field -> e.copy(
                            leadingComments = ann.regularComments + (if (ann.docComment != null)
                                listOf(com.mezze.language.parsedast.ParsedComment("## ${ann.docComment}", true, e.loc)) else emptyList())
                        )
                        is ParsedRecordEntry.Spread -> e.copy(leadingComments = ann.regularComments)
                    }
                    collectedEntries.add(entry)
                    cur = skipNewlinesOnly(entryResult.remaining)
                    // Optional trailing comma; skip it (and following newlines).
                    val comma = tok(TokenType.COMMA)(cur)
                    if (comma is ParseResult.Success) {
                        cur = skipNewlinesOnly(comma.remaining)
                    } else {
                        break
                    }
                }

                if (recordFailure != null) {
                    recordFailure
                } else {
                    // Trailing comments before `}` / `...` (skip; rare).
                    var stream2 = skipNewlines(cur)
                    val ellipsisCheck = tok(TokenType.ELLIPSIS)(stream2)
                    if (ellipsisCheck is ParseResult.Success) {
                        stream2 = skipNewlines(ellipsisCheck.remaining)
                    }
                    val rbrace = tok(TokenType.RBRACE)(stream2)
                    when (rbrace) {
                        is ParseResult.Success -> {
                            val loc = spanLoc(recordStartToken, rbrace.value, file)
                            ParseResult.Success(ParsedRecordLit(collectedEntries, loc), rbrace.remaining)
                        }
                        is ParseResult.Failure -> {
                            // `{ x + 1 }`: one punned field and then an operator — braces used to group an expression.
                            val op = stream2.current()
                            val single = collectedEntries.singleOrNull() as? ParsedRecordEntry.Field
                            if (op != null && single != null && op.type in BRACE_BODY_OPERATORS &&
                                (single.value == null || (single.value as? ParsedIdentifier)?.localName == single.name)) {
                                ParseResult.Failure(
                                    rbrace.message, rbrace.position, rbrace.line, rbrace.column, rbrace.isFatal, rbrace.code,
                                    rbrace.hints + listOf(
                                        "braces make a record (`{ ${single.name} = 1 }`) or a lambda's parameters, not a block",
                                        "to group an expression, use parentheses: `(${single.name} ${op.text} …)`; a lambda's body needs neither: `{ x: Int } -> x + 1`",
                                    ),
                                )
                            } else when (val last = collectedEntries.lastOrNull()) {
                                null -> rbrace
                                // `{ a  it }`, `{ a = 1  b = 2 }`: a field's `=` or the `,` after it is missing.
                                else -> {
                                    val after = when (last) {
                                        is ParsedRecordEntry.Field -> "the field `${last.name}`"
                                        is ParsedRecordEntry.Spread -> "the spread `...`"
                                    }
                                    val lastLoc = when (last) {
                                        is ParsedRecordEntry.Field -> last.loc
                                        is ParsedRecordEntry.Spread -> last.loc
                                    }
                                    val sameLine = op != null && op.type != TokenType.EOF && op.line == lastLoc.endLine
                                    if (op?.type == TokenType.ARROW && sameLine && last is ParsedRecordEntry.Field) {
                                        val value = last.value
                                        val body = stream2.peek(1)?.takeIf { it.line == op.line && it.type !in setOf(TokenType.COMMA, TokenType.RBRACE, TokenType.EOF) }
                                        if (value is ParsedIdentifier && !value.localName.contains("::") && body != null) {
                                            // `{ f = x -> x + 1 }`: a lambda's parameter without its braces.
                                            val src = habitSource(stream2)
                                            val p = src.indexAt(value.loc.startLine, value.loc.startCol)
                                            if (p >= 0) return@parser Habit(
                                                "A lambda's parameters go in braces: `{ ${value.localName} } -> …`",
                                                listOf("write `${last.name} = { ${value.localName} } -> …`; even one parameter is a record of one field"),
                                                src.tokens[p], fix = "{ ${value.localName} }",
                                            ).toFailure(currentFile, fatal = false, depth = op.position)
                                        }
                                        if (value == null && body != null) {
                                            // `{ a, b -> a + b`: the parameters' `}` is missing.
                                            return@parser Habit(
                                                "A lambda's parameters end with `}` before the `->`",
                                                listOf("write `{ ${collectedEntries.mapNotNull { (it as? ParsedRecordEntry.Field)?.name }.joinToString(", ")} } -> …`"),
                                                op, fix = "} ->",
                                            ).toFailure(currentFile, fatal = false, depth = op.position)
                                        }
                                    }
                                    val hints = if (last is ParsedRecordEntry.Field && last.value == null && sameLine)
                                        listOf("to give `${last.name}` a value write `${last.name} = …`; a field on its own takes the value of the name `${last.name}`",
                                            "fields are separated by commas: `{ a = 1, b }`")
                                    else listOf("fields are separated by commas, and the record ends with `}`: `{ a = 1, b = 2 }`")
                                    stream2.gotFailure("Expected `,` or `}` after $after, but got ", hints = hints)
                                }
                            }
                        }
                    }
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }

internal val ParseSession.recordLiteralEntryParser: Parser<ParsedRecordEntry>
    get() = { stream ->
        val current = stream.current()
        val file = currentFile ?: "<unknown>"

        if (current?.type == TokenType.ELLIPSIS) {
            val ellipsis = tok(TokenType.ELLIPSIS)(stream)
            when (ellipsis) {
                is ParseResult.Success -> {
                    val ellipsisToken = ellipsis.value
                    val expr = expression(ellipsis.remaining)
                    when (expr) {
                        is ParseResult.Success -> {
                            val loc = spanLocTo(ellipsisToken, expr.remaining, file)
                            ParseResult.Success(
                                ParsedRecordEntry.Spread(expr.value, loc),
                                expr.remaining
                            )
                        }
                        is ParseResult.Failure -> expr
                    }
                }
                is ParseResult.Failure -> ellipsis
            }
        } else {
            val ident = identifierParser(stream)
            when (ident) {
                is ParseResult.Success -> {
                    val stream1 = ident.remaining
                    val fieldToken = ident.value

                    // `{ a: ... }` in value position: a record LITERAL binds fields
                    // with `=`, not `:` (which annotates a TYPE, only in a type
                    // position). Catch it here — otherwise `a` puns as a field and
                    // the stray `:` surfaces later as a misleading "Expected '}'".
                    if (stream1.current()?.type == TokenType.COLON) {
                        // Typed parameters with a body after them: a lambda without its `->`.
                        lambdaWithoutArrow(stream) ?: stream1.failure(
                            "Record fields bind with `=`, not `:`: write `${ident.value.text} = " +
                                "${stream1.peek(1)?.takeIf { it.line == stream1.current()!!.line && it.type in setOf(TokenType.INTEGER, TokenType.FLOAT, TokenType.STRING, TokenType.BOOLEAN, TokenType.IDENTIFIER) }?.text ?: "…"}`",
                            code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0129_RECORD_FIELD_USES_EQUALS,
                            hints = listOf(
                                "write `${ident.value.text} = <value>`, or just `${ident.value.text}` to pun a same-named binding"
                            )
                        )
                    } else {
                    val assign = tok(TokenType.ASSIGN)(stream1)
                    when (assign) {
                        is ParseResult.Success -> {
                            val expr = expression(assign.remaining)
                            when (expr) {
                                is ParseResult.Success -> {
                                    val loc = spanLocTo(fieldToken, expr.remaining, file)
                                    ParseResult.Success(
                                        ParsedRecordEntry.Field(ident.value.text, expr.value, loc),
                                        expr.remaining
                                    )
                                }
                                is ParseResult.Failure -> expr
                            }
                        }
                        is ParseResult.Failure -> {
                            val loc = tokenLoc(fieldToken, file)
                            ParseResult.Success(
                                ParsedRecordEntry.Field(ident.value.text, null, loc),
                                stream1
                            )
                        }
                    }
                    }
                }
                // `{ -> x }`, `{ else a = 1 }`: no field starts here.
                is ParseResult.Failure -> recordEntryHabit(stream)?.toFailure(currentFile, fatal = false, depth = stream.getSourcePosition()) ?: stream.gotFailure(
                    "Expected a field name or `}` in the record, but got ",
                    hints = if (current?.type == TokenType.ARROW) listOf("a lambda with no parameters is written `{} -> …`")
                        else listOf("a record is written `{ name = value, other }`"),
                )
            }
        }
    }


internal val ParseSession.arrayLiteral: Parser<ParsedExpr>
    get() = { stream ->
        // Supports spread only at the start: [...xs, a, b, c]
        // NOT allowed: [a, ...xs] or [a, ...xs, b]
        val file = currentFile ?: "<unknown>"
        val lbracketToken = stream.current()
        // Fall back to the token-aware streamLoc helper (which picks up the
        // last token's position when the stream is exhausted) instead of a
        // hardcoded (1,1) — under EOF that gave misleading "error at start
        // of file" diagnostics for `[` at end of input. Audit #211.
        val seqLoc = lbracketToken?.let { tokenLoc(it, file) } ?: streamLoc(stream, file)
        val lbracket = tok(TokenType.LBRACKET)(stream)
        when (lbracket) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbracket.remaining)

                val rbracket = tok(TokenType.RBRACKET)(stream1)
                if (rbracket is ParseResult.Success) {
                    val loc = spanLoc(lbracket.value, rbracket.value, file)
                    ParseResult.Success(
                        ParsedSeqLit(emptyList(), loc),
                        rbracket.remaining
                    )
                } else {
                    val elements = sepEndByWithNewlines(
                        arrayElementParser,
                        tok(TokenType.COMMA)
                    )(stream1)

                    when (elements) {
                        is ParseResult.Success -> {
                            // Validate spread position: spreads must come before regular elements
                            validateSeqSpreadPosition(elements.value, seqLoc, currentSource, currentFile)

                            val stream2 = skipNewlines(elements.remaining)
                            val rbracket2 = tok(TokenType.RBRACKET)(stream2)

                            when (rbracket2) {
                                is ParseResult.Success -> {
                                    val loc = spanLoc(lbracket.value, rbracket2.value, file)
                                    ParseResult.Success(
                                        ParsedSeqLit(elements.value, loc),
                                        rbracket2.remaining
                                    )
                                }
                                is ParseResult.Failure -> {
                                    val token = stream2.current()
                                    stream2.failure("Expected ',' between seq elements or ']' to close seq, but got ${tokenGotDescription(token)}")
                                }
                            }
                        }
                        is ParseResult.Failure -> elements
                    }
                }
            }
            is ParseResult.Failure -> lbracket
        }
    }

private fun validateSeqSpreadPosition(elements: List<ParsedSeqElement>, loc: Loc, source: String?, file: String?) {
    var seenRegular = false
    for (element in elements) {
        when (element) {
            is ParsedSeqElement.Regular -> seenRegular = true
            is ParsedSeqElement.Spread -> {
                if (seenRegular) {
                    throw ParseException(
                        "Spread (...) must come before regular elements in seq literals. " +
                        "Use [...existing, new1, new2] to prepend elements to an existing seq.",
                        position = 0,
                        line = loc.startLine,
                        column = loc.startCol,
                        sourceCode = source,
                        file = file,
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0104_SPREAD_NOT_AT_START,
                    )
                }
            }
        }
    }
}

internal val ParseSession.arrayElementParser: Parser<ParsedSeqElement>
    get() = { stream ->
        val current = stream.current()
        val file = currentFile ?: "<unknown>"

        if (current?.type == TokenType.ELLIPSIS) {
            val ellipsis = tok(TokenType.ELLIPSIS)(stream)
            when (ellipsis) {
                is ParseResult.Success -> {
                    val ellipsisToken = ellipsis.value
                    val expr = expression(ellipsis.remaining)
                    when (expr) {
                        is ParseResult.Success -> {
                            val loc = spanLocTo(ellipsisToken, expr.remaining, file)
                            ParseResult.Success(
                                ParsedSeqElement.Spread(expr.value, loc),
                                expr.remaining
                            )
                        }
                        is ParseResult.Failure -> expr
                    }
                }
                is ParseResult.Failure -> ellipsis
            }
        } else {
            val expr = expression(stream)
            when (expr) {
                is ParseResult.Success -> ParseResult.Success(
                    ParsedSeqElement.Regular(expr.value),
                    expr.remaining
                )
                is ParseResult.Failure -> expr
            }
        }
    }


internal val ParseSession.primaryExpression: Parser<ParsedExpr>
    get() = { stream ->
        val current = stream.current()
        val next = stream.peek(1)

        when {
            current?.type == TokenType.LET -> {
                stream.failure(
                    "Cannot use 'let' here. To sequence multiple statements, wrap them in a 'do' block"
                )
            }
            current?.type == TokenType.LPAREN && next?.type == TokenType.RPAREN -> {
                val afterParen = stream.advance(2)
                val afterParenToken = afterParen.current()
                if (afterParenToken?.type == TokenType.ARROW) {
                    stream.failure(
                        "A lambda's parameters go in braces: `{} -> …`, not `() -> …`",
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0108_EMPTY_PARENTHESES,
                        hints = listOf("write `{} -> …` with no parameters, or `{ x, y } -> …` with them"),
                    )
                } else {
                    stream.failure(
                        "Mezze has no `()`: the empty value is the empty record, `{}`",
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0108_EMPTY_PARENTHESES,
                        hints = listOf("write `{}`; a function of no parameters is `{} -> …`"),
                    )
                }
            }
            else -> primaryTable.parse(stream)
        }
    }

/**
 * The alternatives of [primaryExpression], built once. Each alternative starts with one kind
 * of token and fails at once on any other, so the one a token starts is tried first; the
 * result is what the whole alternation would give: a success, a fatal failure, or the
 * deepest failure with the first alternative's winning a tie.
 */
internal class PrimaryTable(
    private val all: Parser<ParsedExpr>,
    private val first: Parser<ParsedExpr>,
    private val byToken: Array<Parser<ParsedExpr>?>,
) {
    fun parse(stream: TokenStream): ParseResult<ParsedExpr> {
        val type = stream.current()?.type ?: return all(stream)
        val chosen = byToken[type.ordinal] ?: return all(stream)
        val r = chosen(stream)
        if (r is ParseResult.Success || r.let { it is ParseResult.Failure && it.isFatal }) return r
        r as ParseResult.Failure
        val start = stream.getSourcePosition()
        if (r.position < start) return all(stream)
        if (r.position > start || chosen === first) return r
        val f = first(stream)
        return if (f is ParseResult.Failure && f.position <= r.position) f else all(stream)
    }
}

internal fun ParseSession.buildPrimaryTable(): PrimaryTable {
    val perform = performExpression
    val doExpr = doExpression
    val match = matchExpression
    val ifExpr = ifExpression
    val literal = literalExpression
    val atPlaceholder = atPlaceholderExpression
    val identifier = identifierExpression
    val array = arrayLiteral
    val lambdaOrRecord = lambdaOrRecordExpression
    val paren = parenExpression
    val quote = quoteExpression
    val byToken = arrayOfNulls<Parser<ParsedExpr>>(TokenType.entries.size)
    byToken[TokenType.PERFORM.ordinal] = perform
    byToken[TokenType.DO.ordinal] = doExpr
    byToken[TokenType.MATCH.ordinal] = match
    byToken[TokenType.IF.ordinal] = ifExpr
    byToken[TokenType.INTEGER.ordinal] = literal
    byToken[TokenType.NAT.ordinal] = literal
    byToken[TokenType.FLOAT.ordinal] = literal
    byToken[TokenType.FRACTION.ordinal] = literal
    byToken[TokenType.STRING.ordinal] = literal
    byToken[TokenType.AT.ordinal] = atPlaceholder
    byToken[TokenType.IDENTIFIER.ordinal] = identifier
    byToken[TokenType.LBRACKET.ordinal] = array
    byToken[TokenType.LBRACE.ordinal] = lambdaOrRecord
    byToken[TokenType.LPAREN.ordinal] = paren
    byToken[TokenType.BACKTICK.ordinal] = quote
    val all = Parsers.oneOf(
        perform, doExpr, match, ifExpr, literal, atPlaceholder, identifier, array, lambdaOrRecord, paren,
        // Last: it starts only at a backtick, and as the last alternative its "expected '`'"
        // never stands in for a better message about what was really expected.
        quote,
    )
    return PrimaryTable(all, perform, byToken)
}


internal val ParseSession.ifExpression: Parser<ParsedExpr>
    get() = parser@{ stream ->
        val file = currentFile ?: "<unknown>"

        when (val ifToken = tok(TokenType.IF)(stream)) {
            is ParseResult.Failure -> return@parser ifToken
            is ParseResult.Success -> {
                val ifTok = ifToken.value
                val stream1 = skipNewlines(ifToken.remaining)
                when (val condition = expression(stream1)) {
                    is ParseResult.Failure -> return@parser ifWithBraces(stream, stream1)?.toFailure(currentFile) ?: condition
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(condition.remaining)
                        when (val thenToken = tok(TokenType.THEN)(stream2)) {
                            is ParseResult.Failure -> return@parser ifWithBraces(stream, stream1)?.toFailure(currentFile)
                                ?: ifConditionMistake(stream2, exprText(condition.value, condition.remaining), currentFile)
                                ?: thenToken
                            is ParseResult.Success -> {
                                val stream3 = skipNewlines(thenToken.remaining)
                                when (val thenBranch = expression(stream3)) {
                                    is ParseResult.Failure -> return@parser thenBranch
                                    is ParseResult.Success -> {
                                        val stream4 = skipNewlines(thenBranch.remaining)
                                        when (val elseToken = tok(TokenType.ELSE)(stream4)) {
                                            is ParseResult.Failure -> return@parser elseMistake(stream4, elseToken)
                                            is ParseResult.Success -> {
                                                val stream5 = skipNewlines(elseToken.remaining)
                                                when (val elseBranch = expression(stream5)) {
                                                    is ParseResult.Failure -> return@parser elseBranch
                                                    is ParseResult.Success -> ParseResult.Success(
                                                        ParsedIf(
                                                            condition.value,
                                                            thenBranch.value,
                                                            elseBranch.value,
                                                            loc = spanLocTo(ifTok, elseBranch.remaining, file)
                                                        ),
                                                        elseBranch.remaining
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }



internal fun ParseSession.parseQualifiedRef(stream: TokenStream): ParseResult<ParsedQualifiedRef> {
    val file = currentFile ?: "<unknown>"
    val firstId = identifierParser(stream)
    return when (firstId) {
        is ParseResult.Success -> {
            val startToken = firstId.value
            val segments = mutableListOf(firstId.value.text)
            var currentStream = firstId.remaining

            while (true) {
                val doubleColon = tok(TokenType.DOUBLE_COLON)(currentStream)
                if (doubleColon is ParseResult.Success) {
                    val nextId = identifierParser(doubleColon.remaining)
                    when (nextId) {
                        is ParseResult.Success -> {
                            segments.add(nextId.value.text)
                            currentStream = nextId.remaining
                        }
                        is ParseResult.Failure -> break
                    }
                } else {
                    break
                }
            }

            // Last segment is the localName, previous segments form the qualifier
            val localName = segments.last()
            val qualifierSegments = segments.dropLast(1)
            val qualifier = if (qualifierSegments.isEmpty()) null else ParsedModulePath(qualifierSegments)
            val loc = spanLocTo(startToken, currentStream, file)

            val ref = ParsedQualifiedRef(
                localName = localName,
                qualifier = qualifier,
                loc = loc
            )
            ParseResult.Success(ref, currentStream)
        }
        is ParseResult.Failure -> firstId
    }
}

internal val ParseSession.performExpression: Parser<ParsedExpr>
    get() = { stream ->
        // 1. perform operation {args} - simple effect call
        // 2. perform Handler1, Handler2 in expression - perform with handlers
        val file = currentFile ?: "<unknown>"
        val performToken = tok(TokenType.PERFORM)(stream)
        when (performToken) {
            is ParseResult.Success -> {
                val performTok = performToken.value
                val stream1 = skipNewlines(performToken.remaining)

                val firstRef = parseQualifiedRef(stream1)
                when (firstRef) {
                    is ParseResult.Success -> {
                        val firstQualifiedRef = firstRef.value
                        val stream2 = skipNewlines(firstRef.remaining)

                        // Try to parse optional parameters for first handler
                        val firstParamsResult = recordLiteral(stream2)
                        val (firstParams, stream3) = when (firstParamsResult) {
                            is ParseResult.Success -> Pair(firstParamsResult.value as? ParsedRecordLit, firstParamsResult.remaining)
                            is ParseResult.Failure -> Pair(null, stream2)
                        }

                        val streamAfterParams = skipNewlines(stream3)
                        val nextToken = streamAfterParams.current()

                        if (nextToken?.type == TokenType.COMMA || nextToken?.type == TokenType.IN) {
                            // Form 2: perform Handler1, Handler2 in expression
                            val handlers = mutableListOf<ParsedPerformHandler>()
                            handlers.add(ParsedPerformHandler(firstQualifiedRef, firstParams))
                            var currentStream = streamAfterParams

                            var errorResult: ParseResult.Failure? = null
                            while (errorResult == null) {
                                val commaToken = tok(TokenType.COMMA)(currentStream)
                                when (commaToken) {
                                    is ParseResult.Success -> {
                                        val streamAfterComma = skipNewlines(commaToken.remaining)
                                        val handlerRefResult = parseQualifiedRef(streamAfterComma)
                                        when (handlerRefResult) {
                                            is ParseResult.Success -> {
                                                val handlerRef = handlerRefResult.value
                                                val stream4 = skipNewlines(handlerRefResult.remaining)

                                                val paramsResult = recordLiteral(stream4)
                                                val (params, stream5) = when (paramsResult) {
                                                    is ParseResult.Success -> Pair(paramsResult.value as? ParsedRecordLit, paramsResult.remaining)
                                                    is ParseResult.Failure -> Pair(null, stream4)
                                                }

                                                handlers.add(ParsedPerformHandler(handlerRef, params))
                                                currentStream = skipNewlines(stream5)
                                            }
                                            is ParseResult.Failure -> errorResult = handlerRefResult
                                        }
                                    }
                                    is ParseResult.Failure -> break
                                }
                            }

                            if (errorResult != null) {
                                errorResult
                            } else {
                                val inToken = tok(TokenType.IN)(currentStream)
                                when (inToken) {
                                    is ParseResult.Success -> {
                                        val stream6 = skipNewlines(inToken.remaining)
                                        val expr = expression(stream6)
                                        when (expr) {
                                            is ParseResult.Success -> ParseResult.Success(
                                                ParsedPerform(handlers, expr.value, loc = spanLocTo(performTok, expr.remaining, file)),
                                                expr.remaining
                                            )
                                            is ParseResult.Failure -> expr
                                        }
                                    }
                                    is ParseResult.Failure -> inToken
                                }
                            }
                        } else {
                            // Form 1: perform operation {args} - simple effect call
                            // The qualified ref is the operation (e.g., info or Log::info)
                            val argsResult = recordLiteral(stream2)
                            when (argsResult) {
                                is ParseResult.Success -> ParseResult.Success(
                                    ParsedEffectCall(
                                        operation = firstQualifiedRef,
                                        arguments = argsResult.value,
                                        loc = spanLocTo(performTok, argsResult.remaining, file)
                                    ),
                                    argsResult.remaining
                                )
                                // `perform Handler  expr`: neither the `in` of a performer nor an operation's `{ … }`.
                                is ParseResult.Failure -> if (argsResult.position != stream2.getSourcePosition()) argsResult
                                    else if (firstQualifiedRef.localName.firstOrNull()?.isUpperCase() == true) stream2.gotFailure(
                                        "Expected `in` after the performer `${firstQualifiedRef.localName}`, but got ",
                                        hints = listOf("write `perform ${firstQualifiedRef.localName} in …`; several performers are separated by commas"),
                                    ) else stream2.gotFailure(
                                        "Expected the arguments `{ … }` of the operation `${firstQualifiedRef.localName}`, but got ",
                                        hints = listOf("an operation is performed as `perform ${firstQualifiedRef.localName} { … }`; a performer is installed with `perform Name in …`"),
                                    )
                            }
                        }
                    }
                    is ParseResult.Failure -> firstRef
                }
            }
            is ParseResult.Failure -> performToken
        }
    }


internal val ParseSession.doExpression: Parser<ParsedExpr>
    get() = parser@{ stream ->
        val file = currentFile ?: "<unknown>"
        val doToken = tok(TokenType.DO)(stream)
        when (doToken) {
            is ParseResult.Success -> {
                val doTok = doToken.value
                // Skip newlines only (not comments) so a comment before the
                // first statement survives to the loop's annotation collector.
                val stream1 = skipNewlinesOnly(doToken.remaining)

                val statements = mutableListOf<ParsedStatement>()
                var currentStream = stream1
                var finalResult: Pair<ParsedExpr, TokenStream>? = null
                var finalResultComments: List<ParsedComment> = emptyList()
                var lastStatementWasLet = false
                var lastLetName: String? = null
                // Position of the `let` keyword of the last statement, so the
                // "Do block must end with a result expression" error can point
                // at the actual offending `let`, not the (much later) position
                // where the parser noticed the missing trailing expression.
                // Only valid when lastStatementWasLet is true.
                var lastLetLine = 0
                var lastLetCol = 0

                // Capture the deepest fatal failure encountered while trying to
                // parse a statement body. Fatal failures (`isFatal = true`)
                // come from parsers that have already committed to a path —
                // e.g. `additiveExpression` after consuming a left operand
                // and then seeing `++`. We surface those instead of the
                // generic "Do block is empty / must end with expression"
                // message which buried the real error.
                var fatalFailure: ParseResult.Failure? = null
                // A statement of this block that failed INSIDE itself — past its first
                // token: that failure is where the block is wrong. Without it the block
                // reported its shape instead ("must end with a result expression", at the
                // statement BEFORE), pointing a line above the mistake.
                var statementFailure: ParseResult.Failure? = null
                var statementStart = -1
                fun keepIfFatal(f: ParseResult.Failure) {
                    if (f.isFatal && (fatalFailure == null || f.position > fatalFailure!!.position)) {
                        fatalFailure = f
                    }
                    if (f.position > statementStart && statementStart >= 0) statementFailure = f
                }

                // Track the column of the first *code* token in the do block to
                // determine scope — skip past any leading comments (which the
                // loop's collector will pick up) so the column reflects the
                // first statement's indentation, not a comment's.
                val doBlockColumn = skipNewlines(stream1).current()?.column

                while (finalResult == null) {
                    parseTick(currentStream)  // anti-hang: bounded work per do-statement
                    // Collect any comments (`#`, `#{}`, `##`) sitting before the
                    // next statement so the formatter can round-trip them. They
                    // attach to whichever statement is parsed next.
                    val beforeAnnotations = currentStream
                    val (afterAnnotations, stmtAnnotations) = skipNewlinesCollectAnnotations(currentStream)
                    currentStream = afterAnnotations

                    val currentToken = currentStream.current()
                    if (currentToken != null && doBlockColumn != null && currentToken.column < doBlockColumn && currentToken.type != TokenType.EOF) {
                        // The next real token dedents out of the block. Any
                        // comments we just consumed belong to the FOLLOWING
                        // top-level decl (e.g. a `##` doc block above `let help`),
                        // not to a phantom statement in this block — rewind so the
                        // outer decl parser can attach them. Without this the doc
                        // comment is silently eaten and never reaches the decl.
                        currentStream = beforeAnnotations
                        break
                    }

                    statementStart = currentStream.getSourcePosition()
                    // Try to parse a let statement
                    val letToken = tok(TokenType.LET)(currentStream)
                    if (letToken is ParseResult.Success) {
                        val stream2 = skipNewlines(letToken.remaining)
                        val patternResult = letBindingPattern(stream2)

                        when (patternResult) {
                            is ParseResult.Success -> {
                                val pattern = patternResult.value
                                val stream3 = skipNewlines(patternResult.remaining)

                                // Validate that the pattern is irrefutable
                                if (!pattern.isIrrefutable()) {
                                    break
                                }

                                // Optional type annotation
                                val colonToken = tok(TokenType.COLON)(stream3)
                                val (typeAnnotation, streamAfterType) = when (colonToken) {
                                    is ParseResult.Success -> {
                                        val stream4 = skipNewlines(colonToken.remaining)
                                        val typeAnn = letTypeAnnotation(stream4)
                                        when (typeAnn) {
                                            is ParseResult.Success -> Pair(typeAnn.value, typeAnn.remaining)
                                            is ParseResult.Failure -> { keepIfFatal(typeAnn); break }
                                        }
                                    }
                                    is ParseResult.Failure -> Pair(null, stream3)
                                }

                                val stream5 = skipNewlines(streamAfterType)

                                // A `let` binding statement: `let pat = expr`.
                                // The leading `let` is REQUIRED (it makes every
                                // binding statement start with `let`,
                                // disambiguating it from a bare expression at
                                // token one — which keeps the grammar
                                // LL(1)-friendly and tooling-parseable).
                                val assign = tok(TokenType.ASSIGN)(stream5)

                                when (assign) {
                                    is ParseResult.Success -> {
                                        val stream6 = skipNewlines(assign.remaining)
                                        val expr = expression(stream6)

                                        when (expr) {
                                            is ParseResult.Success -> {
                                                // Span the entire statement: `let x = expr` covers
                                                // from `let` through the RHS so position lookup
                                                // can hit the binding from any column.
                                                val stmtLoc = spanLocTo(letToken.value, expr.remaining, file)
                                                statements.add(
                                                    ParsedStatement.Let(
                                                        pattern,
                                                        typeAnnotation,
                                                        expr.value,
                                                        stmtLoc,
                                                        leadingComments = stmtAnnotations.regularComments,
                                                        docComment = stmtAnnotations.docComment,
                                                        metadata = stmtAnnotations.metadata,
                                                    )
                                                )
                                                currentStream = skipNewlinesOnly(expr.remaining)
                                                lastStatementWasLet = true
                                                lastLetName = when (pattern) {
                                                    is ParsedVariablePattern -> pattern.name
                                                    else -> null
                                                }
                                                lastLetLine = letToken.value.line
                                                lastLetCol = letToken.value.column
                                            }
                                            is ParseResult.Failure -> { keepIfFatal(expr); break }
                                        }
                                    }
                                    is ParseResult.Failure -> { keepIfFatal(assign); break }
                                }
                            }
                            is ParseResult.Failure -> { keepIfFatal(patternResult); break }
                        }
                    } else {
                        // Not a let statement (`let pat = expr` is handled in the
                        // `let` branch above). Before falling back to expression
                        // parsing, detect a binding that FORGOT its leading
                        // `let` — `x = e` — and give a targeted "you forgot
                        // `let`" error instead of the cryptic downstream failure.
                        val missingLetPat = letBindingPattern(currentStream)
                        if (missingLetPat is ParseResult.Success) {
                            val afterPat = skipNewlines(missingLetPat.remaining)
                            when (afterPat.current()?.type) {
                                TokenType.ASSIGN -> {
                                    // `x = 2`: assigning to a name the block already bound is another
                                    // language's habit (Mezze's bindings never change); else the `let` is missing.
                                    val name = (missingLetPat.value as? ParsedVariablePattern)?.name
                                    val bound = name != null && statements.any {
                                        it is ParsedStatement.Let && (it.pattern as? ParsedVariablePattern)?.name == name
                                    }
                                    val src = habitSource(currentStream)
                                    val first = currentStream.position
                                    val end = src.lineEnd(first)
                                    val eq = afterPat.position
                                    val value = if (currentSource != null && eq < end) src.text(eq + 1, end) else "…"
                                    val nameTok = currentStream.current()!!
                                    fatalFailure = if (bound) Habit(
                                        "`$name` is already bound: a `let` binding never changes",
                                        listOf(
                                            "bind the new value to a new name: `let ${name}2 = $value`",
                                            "to change a value step by step, pass it on: `xs.fold { init = …, f = { acc, x } -> … }`, or a function that calls itself",
                                        ),
                                        nameTok, src.tokens[eq],
                                    ).toFailure(currentFile) else Habit(
                                        if (name != null) "A binding starts with `let`: write `let $name = …`" else "A binding starts with `let`",
                                        listOf("write `let ${src.text(first, end)}`"),
                                        nameTok, nameTok,
                                        fix = "let ${nameTok.text}",
                                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0101_EXPECTED_TOKEN,
                                    ).toFailure(currentFile)
                                    break
                                }
                                else -> { /* genuinely an expression statement; fall through */ }
                            }
                        }

                        // Try to parse the statement as an expression.
                        val expr = expression(currentStream)
                        when (expr) {
                            is ParseResult.Success -> {
                                val streamAfterExpr = skipNewlines(expr.remaining)

                                // If the next token is within the do block scope (higher column), it's a statement
                                // Otherwise, this expression is the final result
                                val nextToken = streamAfterExpr.current()

                                // Tokens that terminate a do block even if they're at the right indentation
                                // (e.g., comma in impl blocks, closing braces, etc.)
                                val isTerminatingToken = nextToken?.type in setOf(
                                    TokenType.COMMA,
                                    TokenType.RBRACE,
                                    TokenType.RPAREN,
                                    TokenType.RBRACKET
                                )

                                if (nextToken != null && nextToken.type != TokenType.EOF && doBlockColumn != null && nextToken.column >= doBlockColumn && !isTerminatingToken) {
                                    // Next token is still inside the do block, so current expression is a statement
                                    val stmtLoc = expr.value.loc
                                    statements.add(ParsedStatement.Expr(
                                        expr.value, stmtLoc,
                                        leadingComments = stmtAnnotations.regularComments,
                                        docComment = stmtAnnotations.docComment,
                                        metadata = stmtAnnotations.metadata,
                                    ))
                                    // Advance past newlines only (not comments) so a comment on
                                    // the following line is captured by the next iteration.
                                    currentStream = skipNewlinesOnly(expr.remaining)
                                    lastStatementWasLet = false
                                    lastLetName = null
                                } else {
                                    // Next token is outside the do block or at EOF, so this
                                    // expression is the block's final result. Return the stream
                                    // positioned RIGHT AFTER the result expression (no newline
                                    // or comment skipping), so the enclosing decl's span ends at
                                    // the result and every following comment — regular `#`,
                                    // metadata `#{}`, or doc `##` — is left for the next
                                    // top-level decl to attach as its leading block. Skipping
                                    // here bled the decl loc onto the next line's comment, which
                                    // the trailing-comment heuristic then mis-stole.
                                    finalResult = Pair(expr.value, expr.remaining)
                                    // The comments collected for THIS iteration belong to the
                                    // result expression. ParsedDo.result is a bare ParsedExpr
                                    // with no comment fields, so without carrying them here the
                                    // formatter has nothing to print and silently drops them.
                                    finalResultComments = stmtAnnotations.regularComments
                                }
                            }
                            is ParseResult.Failure -> {
                                // Can't parse an expression, we're done
                                keepIfFatal(expr)
                                break
                            }
                        }
                    }
                }

                // Use the final result expression we found
                if (finalResult != null) {
                    // Span the do block from `do` to the END OF THE RESULT
                    // EXPRESSION, not to the trailing stream position — which
                    // may sit on a following `##` doc block after a dedent.
                    // Using the stream position bled the loc onto that comment,
                    // making the top-level trailing-comment heuristic mis-attach
                    // the next decl's doc block to this one (comment then lost).
                    val resultLoc = finalResult.first.loc
                    val doLoc = Loc(
                        file = file,
                        startLine = doTok.line, startCol = doTok.column,
                        endLine = resultLoc.endLine, endCol = resultLoc.endCol,
                    )
                    // INDENTATION: every statement AND the result must start at the same
                    // column. Membership is decided by `column >= the first statement's`
                    // (see the loop above), so a MORE-indented statement is otherwise
                    // swallowed silently — e.g. a body that opens at the margin and then
                    // indents the next line. Reject a block whose statements don't line up,
                    // pointing at the first one that breaks the alignment.
                    val stmtLocs = statements.map { it.loc } + listOf(finalResult.first.loc)
                    val blockCol = stmtLocs.first().startCol
                    val misaligned = stmtLocs.drop(1).firstOrNull { it.startCol != blockCol }
                    if (misaligned != null) {
                        ParseResult.Failure(
                            "Every statement in a `do` block must start at the same column. " +
                                "This one starts at column ${misaligned.startCol}, but the block's first statement is at column $blockCol.",
                            currentStream.getSourcePosition(),
                            misaligned.startLine,
                            misaligned.startCol,
                            code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0135_DO_BLOCK_INCONSISTENT_INDENT,
                            hints = listOf("line up every statement in the `do` block at the same indentation"),
                        )
                    } else {
                        ParseResult.Success(
                            ParsedDo(statements, finalResult.first, loc = doLoc,
                                resultLeadingComments = finalResultComments),
                            finalResult.second
                        )
                    }
                } else if (fatalFailure != null) {
                    // A statement parser produced a targeted error that was
                    // explicitly marked fatal (e.g. "'++' is not a valid operator"
                    // detected after the LHS was already consumed). Surface that
                    // instead of the generic do-block-shape message.
                    fatalFailure!!
                } else if (statementFailure != null) {
                    statementFailure!!
                } else {
                    // Did a dedented line close the block (vs. running out of input)?
                    // If so the "ends with a let" error is most often a mis-indent — that
                    // next line was meant to stay inside the block — so add a hint pointing
                    // at it. When the block ended at EOF there is no such line; keep the
                    // plain "add a result expression" advice (the user really did forget it).
                    val dedentTok = currentStream.current()?.takeIf { it.type != TokenType.EOF }
                    // The block stopped in the middle of a line: at that token, not at a dedent.
                    val blockTokens = currentStream.buffer.array
                    var before = currentStream.position - 1
                    while (before > 0 && (blockTokens[before].type == TokenType.NEWLINE || blockTokens[before].type == TokenType.COMMENT)) before--
                    val stoppedMidLine = dedentTok != null && before >= 0 && blockTokens[before].line == dedentTok.line &&
                        dedentTok.type != TokenType.NEWLINE
                    if (stoppedMidLine && dedentTok!!.type == TokenType.DOT) {
                        // `xs. { f = g }`: a `.` with no name after it.
                        return@parser currentStream.advance().gotFailure("Expected a field or method name after `.`, but got ")
                    }
                    if (stoppedMidLine && lastStatementWasLet &&
                        (dedentTok!!.type == TokenType.RBRACE || dedentTok.type == TokenType.RPAREN || dedentTok.type == TokenType.RBRACKET)
                    ) {
                        // `let x = f { a = 1 } }`: a closer right after the `let` ends the block there.
                        return@parser currentStream.failure(
                            "Unexpected `${dedentTok.text}` after the `let ${lastLetName ?: "…"} = …` statement: it ends the `do` block, which then has no result",
                            code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0112_DO_BLOCK_LAST_STATEMENT_IS_LET,
                            hints = listOf(
                                "if the `${dedentTok.text}` is extra, remove it",
                                "otherwise the block needs its result after the `let`, on a line of its own",
                            ),
                        )
                    }
                    val letHints = listOfNotNull(
                        "add a final expression after the let; e.g. `return-value`",
                        dedentTok?.let {
                            "or line ${it.line} is indented less than the block — if it belongs inside the `do`, line it up with the other statements"
                        },
                    )
                    val (errorMsg, errorCode, errorHints) = if (lastStatementWasLet && lastLetName != null) {
                        Triple(
                            "Do block must end with a result expression, not the 'let $lastLetName = ...' statement",
                            com.mezze.language.parsedast.diagnostics.ErrorCode.P0112_DO_BLOCK_LAST_STATEMENT_IS_LET,
                            letHints
                        )
                    } else if (lastStatementWasLet) {
                        Triple(
                            "Do block must end with a result expression, not a 'let' statement",
                            com.mezze.language.parsedast.diagnostics.ErrorCode.P0113_DO_BLOCK_LAST_STATEMENT_NEEDS_EXPR,
                            letHints
                        )
                    } else if (statements.isEmpty()) {
                        Triple(
                            "Do block is empty; needs at least one expression",
                            com.mezze.language.parsedast.diagnostics.ErrorCode.P0114_DO_BLOCK_EMPTY,
                            listOf("add at least one expression inside the do block")
                        )
                    } else {
                        Triple(
                            "Do block must end with a result expression",
                            com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED,
                            emptyList<String>()
                        )
                    }
                    // For "ends with a let" errors, point at the offending
                    // `let` keyword rather than the post-statement position
                    // where the parser noticed the missing trailing expr.
                    if (lastStatementWasLet) {
                        ParseResult.Failure(
                            errorMsg,
                            currentStream.getSourcePosition(),
                            lastLetLine,
                            lastLetCol,
                            code = errorCode,
                            hints = errorHints
                        )
                    } else {
                        currentStream.failure(errorMsg, code = errorCode, hints = errorHints)
                    }
                }
            }
            is ParseResult.Failure -> {
                doToken
            }
        }
    }


/** Whether the braces opening at [at] hold an `->` of their own (not one nested in inner brackets). */
private fun bracesHoldArrow(at: TokenStream): Boolean {
    val tokens = at.buffer.array
    val close = at.buffer.closingBrace(at.position).let { if (it < 0) tokens.size else it }
    var depth = 0
    for (i in at.position + 1 until close) {
        when (tokens[i].type) {
            TokenType.LBRACE, TokenType.LPAREN, TokenType.LBRACKET -> depth++
            TokenType.RBRACE, TokenType.RPAREN, TokenType.RBRACKET -> depth--
            TokenType.ARROW -> if (depth == 0) return true
            else -> {}
        }
    }
    return false
}

internal val ParseSession.matchExpression: Parser<ParsedExpr>
    get() = parser@{ stream ->
        val file = currentFile ?: "<unknown>"
        val matchToken = tok(TokenType.MATCH)(stream)
        when (matchToken) {
            is ParseResult.Success -> {
                val matchTok = matchToken.value
                val stream1 = skipNewlines(matchToken.remaining)

                // Pre-scan for the Rust/Swift-style `match x case ...` shape.
                // Without this, the inner expression parser eats `x case` as a
                // juxtaposed function call and surfaces P0118 ("Function calls
                // must use {} syntax") pointing at `case`, which is misleading.
                // Only the `case` form is detected here — a bare `{` after the
                // scrutinee is too ambiguous with legitimate function-call
                // scrutinees like `match f { x = 1 } is …` and the existing
                // post-`is` P0122 hint catches the `match x { pattern -> ... }`
                // shape via the inner case parser failing.
                run {
                    val first = stream1.current()
                    if (first?.type == TokenType.IDENTIFIER) {
                        val streamAfter = stream1.advance()
                        val afterScrutinee = streamAfter.current()
                        val isCase = afterScrutinee?.type == TokenType.IDENTIFIER &&
                            afterScrutinee.text == "case"
                        if (isCase) {
                            throw createParseException(
                                "Mezze's `match` has no `case`: write `match x is`, then one arm per line",
                                streamAfter,
                                currentSource,
                                currentFile,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0122_MATCH_NEEDS_IS,
                                hints = listOf(
                                    "rewrite as: `match x is`",
                                    "  Pattern1 -> result1",
                                    "  Pattern2 -> result2",
                                ),
                            )
                        }
                    }
                }

                val expr = expression(stream1)

                when (expr) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(expr.remaining)
                        val isToken = tok(TokenType.IS)(stream2)

                        when (isToken) {
                            is ParseResult.Success -> {
                                // Skip newlines only so a comment before the first
                                // arm survives; collect it into the arm's fields.
                                val stream3 = skipNewlinesOnly(isToken.remaining)

                                // First-arm column = first *code* token (past comments).
                                val firstCaseColumn = skipNewlines(stream3).current()?.column

                                val (afterFirstAnn, firstAnn) = skipNewlinesCollectAnnotations(stream3)
                                val firstCase = matchCase(afterFirstAnn)

                                when (firstCase) {
                                    is ParseResult.Success -> {
                                        val cases = mutableListOf(firstCase.value.copy(
                                            leadingComments = firstAnn.regularComments,
                                            docComment = firstAnn.docComment,
                                            metadata = firstAnn.metadata,
                                        ))
                                        var currentStream = skipNewlinesOnly(firstCase.remaining)

                                        while (true) {
                                            parseTick(currentStream)  // anti-hang: bounded work per match arm
                                            // Comments before the next arm are only
                                            // THIS match's if a case actually follows.
                                            // Collect them on a SPECULATIVE stream and
                                            // commit that stream only when the arm parses;
                                            // otherwise rewind to before the comments so
                                            // the enclosing decl loop re-collects them as
                                            // the leading doc of the FOLLOWING declaration.
                                            // Consuming-then-discarding here silently ate
                                            // the next decl's `## doc` whenever an inline
                                            // `match … is` ended a top-level let.
                                            val preAnnStream = currentStream
                                            val (afterAnn, armAnn) = skipNewlinesCollectAnnotations(currentStream)
                                            val currentToken = afterAnn.current()

                                            // Stop if:
                                            // 1. We've reached EOF, or
                                            // 2. The token is dedented below the first case column
                                            if (currentToken == null ||
                                                currentToken.type == TokenType.EOF ||
                                                (firstCaseColumn != null && currentToken.column < firstCaseColumn)) {
                                                currentStream = preAnnStream
                                                break
                                            }

                                            // Try to parse another case
                                            val nextCase = matchCase(afterAnn)
                                            when (nextCase) {
                                                is ParseResult.Success -> {
                                                    cases.add(nextCase.value.copy(
                                                        leadingComments = armAnn.regularComments,
                                                        docComment = armAnn.docComment,
                                                        metadata = armAnn.metadata,
                                                    ))
                                                    currentStream = skipNewlinesOnly(nextCase.remaining)
                                                }
                                                is ParseResult.Failure -> {
                                                    leadingArmBar(afterAnn)?.let { return@parser it.toFailure(currentFile) }
                                                    // Can't parse another case, we're done —
                                                    // rewind so the comments we speculatively
                                                    // consumed lead the next declaration.
                                                    currentStream = preAnnStream
                                                    break
                                                }
                                            }
                                        }

                                        ParseResult.Success(
                                            ParsedMatch(
                                                expr.value,
                                                cases,
                                                loc = spanLocTo(matchTok, currentStream, file)
                                            ),
                                            currentStream
                                        )
                                    }
                                    is ParseResult.Failure -> leadingArmBar(afterFirstAnn)?.toFailure(currentFile) ?: firstCase
                                }
                            }
                            is ParseResult.Failure -> {
                                // Targeted hint for users coming from Rust/Swift/etc.
                                // `match x { case Foo -> ... }` is a common attempt;
                                // Mezze syntax is `match x is\n  Foo -> ...` (no `case`
                                // keyword, no braces, indented arms after `is`).
                                val tok = stream2.current()
                                // `match f { a  1 } is`: braces with no arm (`->`) in them are the
                                // call's arguments, and what is wrong is in them.
                                val argsFailure = if (tok?.type != TokenType.LBRACE || bracesHoldArrow(stream2)) null
                                    else (recordLiteral(stream2) as? ParseResult.Failure)?.takeIf { it.position > tok.position }
                                if (argsFailure != null) {
                                    argsFailure.copy(isFatal = true)
                                } else if (tok != null && (tok.type == TokenType.IDENTIFIER && tok.text == "case" ||
                                                    tok.type == TokenType.LBRACE)) {
                                    ParseResult.Failure(
                                        if (tok.text == "case")
                                            "Mezze's `match` has no `case`: write `match x is`, then one arm per line"
                                        else
                                            "Mezze's `match` has no braces: write `match x is`, then one arm per line",
                                        stream2.getSourcePosition(),
                                        tok.line,
                                        tok.column,
                                        isFatal = true,
                                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0122_MATCH_NEEDS_IS,
                                        hints = listOf(
                                            "rewrite as: `match x is`",
                                            "  Pattern1 -> result1",
                                            "  Pattern2 -> result2",
                                        )
                                    )
                                } else if (tok != null && tok.type == TokenType.WITH && tok.line == expr.value.loc.endLine) {
                                    // `match c with`: OCaml's and F#'s spelling.
                                    Habit(
                                        "Mezze's `match` is written with `is`, not `with`",
                                        listOf("write `match ${exprText(expr.value, expr.remaining)} is`, then each arm on its own line: `pattern -> result`"),
                                        tok, fix = "is",
                                    ).toFailure(currentFile)
                                } else if (tok != null && tok.line > expr.value.loc.endLine) {
                                    // `match x` and the arms below: the `is` that ends the line is missing.
                                    val end = expr.value.loc
                                    ParseResult.Failure(
                                        "Expected `is` after the match expression, at the end of its line",
                                        expr.remaining.getSourcePosition(),
                                        end.endLine,
                                        end.endCol + 1,
                                        isFatal = true,
                                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0122_MATCH_NEEDS_IS,
                                        hints = listOf("write `match x is`, then each arm on its own line: `pattern -> result`"),
                                    )
                                } else {
                                    isToken
                                }
                            }
                        }
                    }
                    is ParseResult.Failure -> expr
                }
            }
            is ParseResult.Failure -> matchToken
        }
    }

internal val ParseSession.matchCase: Parser<ParsedMatchCase>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val stream1 = skipNewlines(stream)
        val firstPattern = patternParser(stream1)

        when (firstPattern) {
            is ParseResult.Success -> {
                val patterns = mutableListOf(firstPattern.value)
                // One slot per alternative, filled as each `if` is consumed below.
                val altGuards = mutableListOf<ParsedExpr?>(null)
                var currentStream = skipNewlines(firstPattern.remaining)

                /**
                 * A guard belonging to the alternative just parsed.
                 *
                 * `|` SCOPES a guard: `Red { n } if n > 0 | Pink { n } if n < 5`
                 * is two alternatives with two guards and two separate `n`s, so
                 * the `if` is consumed here, next to its own pattern, rather than
                 * once for the whole arm.
                 *
                 * `if let` is NOT taken: it binds for the arm's body, not for one
                 * alternative, and the caller below owns it.
                 *
                 * The guard expression needs no terminator of its own. `expression`
                 * stops at `|` and at `->` because neither is an expression
                 * operator, which is why `Red if g | Pink` used to fail at the
                 * ARROW rather than swallowing the second alternative.
                 */
                fun takeAltGuard(from: TokenStream): Pair<ParsedExpr, TokenStream>? {
                    val ifTok = keyword("if", TokenType.IF)(from)
                    if (ifTok !is ParseResult.Success) return null
                    val afterIf = skipNewlines(ifTok.remaining)
                    if (tok(TokenType.LET)(afterIf) is ParseResult.Success) return null
                    val saved = inMatchGuard
                    inMatchGuard = true
                    val g = try { expression(afterIf) } finally { inMatchGuard = saved }
                    return if (g is ParseResult.Success) Pair(g.value, skipNewlines(g.remaining)) else null
                }

                takeAltGuard(currentStream)?.let { (g, rest) ->
                    altGuards[0] = g
                    currentStream = rest
                }

                // Keep parsing | pattern [if guard]
                while (currentStream.current()?.type == TokenType.PIPE) {
                    val afterPipe = skipNewlines(currentStream.advance())
                    val nextPattern = patternParser(afterPipe)

                    when (nextPattern) {
                        is ParseResult.Success -> {
                            patterns.add(nextPattern.value)
                            altGuards.add(null)
                            currentStream = skipNewlines(nextPattern.remaining)
                            takeAltGuard(currentStream)?.let { (g, rest) ->
                                altGuards[altGuards.size - 1] = g
                                currentStream = rest
                            }
                        }
                        is ParseResult.Failure -> {
                            // Stop parsing patterns, break out
                            break
                        }
                    }
                }

                val stream2 = currentStream

                // ONE alternative puts its guard in `guard`, the representation
                // every existing reader already handles; several alternatives use
                // `altGuards`. So nothing changes for the ordinary `x if x > 0`.
                val singleGuard = if (patterns.size == 1) altGuards[0] else null
                val perAltGuards =
                    if (patterns.size > 1 && altGuards.any { it != null }) altGuards.toList()
                    else emptyList()

                val ifToken = keyword("if", TokenType.IF)(stream2)

                when (ifToken) {
                    is ParseResult.Success -> {
                        val stream3 = skipNewlines(ifToken.remaining)

                        val letCheck = tok(TokenType.LET)(stream3)

                        when (letCheck) {
                            is ParseResult.Success -> {
                                parseIfLetBindingsAndBody(patterns, letCheck.remaining, letCheck.value, file)
                            }
                            is ParseResult.Failure -> {
                                // No 'let', parse as regular guard expression. The
                                // `->` that ends the guard is the match-arm arrow,
                                // not a lambda, so postfix `{…}` here must be read
                                // as call args (see [inMatchGuard]).
                                val savedInMatchGuard = inMatchGuard
                                inMatchGuard = true
                                val guardExp = try {
                                    expression(stream3)
                                } finally {
                                    inMatchGuard = savedInMatchGuard
                                }

                                when (guardExp) {
                                    is ParseResult.Success -> {
                                        // Have guard, now parse -> and result expression
                                        val streamBeforeArrow = skipNewlines(guardExp.remaining)
                                        val arrow = tok(TokenType.ARROW)(streamBeforeArrow)

                                        when (arrow) {
                                            is ParseResult.Success -> {
                                                val stream4 = skipNewlines(arrow.remaining)
                                                val expr = expression(stream4)

                                                when (expr) {
                                                    is ParseResult.Success -> {
                                                        val caseLoc = firstPattern.value.loc
                                                        ParseResult.Success(
                                                            ParsedMatchCase(
                                                                patterns,
                                                                guardExp.value,  // Guard expression
                                                                emptyList(),  // No if-let bindings
                                                                expr.value,
                                                                caseLoc,
                                                                altGuards = perAltGuards,
                                                            ),
                                                            expr.remaining
                                                        )
                                                    }
                                                    is ParseResult.Failure -> expr
                                                }
                                            }
                                            is ParseResult.Failure -> armArrowMistake(streamBeforeArrow, currentSource) ?: arrow
                                        }
                                    }
                                    is ParseResult.Failure -> guardExp
                                }
                            }
                        }
                    }
                    is ParseResult.Failure -> {
                        // No guard, parse directly -> result
                        val streamBeforeArrow = skipNewlines(stream2)
                        val arrow = tok(TokenType.ARROW)(streamBeforeArrow)

                        when (arrow) {
                            is ParseResult.Success -> {
                                val stream3 = skipNewlines(arrow.remaining)
                                val expr = expression(stream3)

                                when (expr) {
                                    is ParseResult.Success -> {
                                        val caseLoc = firstPattern.value.loc
                                        ParseResult.Success(
                                            ParsedMatchCase(
                                                patterns,
                                                // Already consumed per alternative above:
                                                // one alternative reports through `guard`,
                                                // several through `altGuards`.
                                                singleGuard,
                                                emptyList(),  // No if-let bindings
                                                expr.value,
                                                caseLoc,
                                                altGuards = perAltGuards,
                                            ),
                                            expr.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> expr
                                }
                            }
                            is ParseResult.Failure -> armArrowMistake(streamBeforeArrow, currentSource) ?: arrow
                        }
                    }
                }
            }
            is ParseResult.Failure -> firstPattern
        }
    }

private fun ParseSession.parseIfLetBinding(
    stream: TokenStream,
    letToken: Token,
    file: String
): ParseResult<Pair<ParsedIfLetGuard, TokenStream>> {
    val patternStream = skipNewlines(stream)
    val patternResult = patternParser(patternStream)

    return when (patternResult) {
        is ParseResult.Success -> {
            val afterPattern = skipNewlines(patternResult.remaining)
            val eqToken = tok(TokenType.ASSIGN)(afterPattern)

            when (eqToken) {
                is ParseResult.Success -> {
                    val afterEq = skipNewlines(eqToken.remaining)
                    val bindingExpr = ifLetBindingExpression(afterEq)

                    when (bindingExpr) {
                        is ParseResult.Success -> {
                            val guardLoc = tokenLoc(letToken, file)
                            val ifLetBinding = ParsedIfLetGuard(
                                pattern = patternResult.value,
                                expr = bindingExpr.value,
                                loc = guardLoc
                            )
                            ParseResult.Success(
                                Pair(ifLetBinding, bindingExpr.remaining),
                                bindingExpr.remaining
                            )
                        }
                        is ParseResult.Failure -> ParseResult.Failure(
                            bindingExpr.message,
                            bindingExpr.position,
                            bindingExpr.line,
                            bindingExpr.column
                        )
                    }
                }
                is ParseResult.Failure -> {
                    ParseResult.Failure(
                        "Expected '=' after pattern in 'if let' guard",
                        eqToken.position,
                        eqToken.line,
                        eqToken.column
                    )
                }
            }
        }
        is ParseResult.Failure -> {
            ParseResult.Failure(
                "Expected pattern after 'let' in 'if let' guard",
                patternResult.position,
                patternResult.line,
                patternResult.column
            )
        }
    }
}

private fun ParseSession.parseIfLetBindingsAndBody(
    patterns: List<ParsedPattern>,
    firstBindingStream: TokenStream,
    firstLetToken: Token,
    file: String
): ParseResult<ParsedMatchCase> {
    val ifLetBindings = mutableListOf<ParsedIfLetGuard>()

    val firstBindingResult = parseIfLetBinding(firstBindingStream, firstLetToken, file)
    when (firstBindingResult) {
        is ParseResult.Success -> {
            ifLetBindings.add(firstBindingResult.value.first)
            var currentStream = firstBindingResult.value.second

            while (true) {
                val nextStream = skipNewlines(currentStream)
                val andToken = tok(TokenType.AND)(nextStream)
                when (andToken) {
                    is ParseResult.Success -> {
                        val afterAnd = skipNewlines(andToken.remaining)
                        val nextLetToken = tok(TokenType.LET)(afterAnd)
                        when (nextLetToken) {
                            is ParseResult.Success -> {
                                val nextBindingResult = parseIfLetBinding(nextLetToken.remaining, nextLetToken.value, file)
                                when (nextBindingResult) {
                                    is ParseResult.Success -> {
                                        ifLetBindings.add(nextBindingResult.value.first)
                                        currentStream = nextBindingResult.value.second
                                    }
                                    is ParseResult.Failure -> {
                                        return ParseResult.Failure(
                                            nextBindingResult.message,
                                            nextBindingResult.position,
                                            nextBindingResult.line,
                                            nextBindingResult.column
                                        )
                                    }
                                }
                            }
                            is ParseResult.Failure -> {
                                // && without let - this is an error in this context
                                return ParseResult.Failure(
                                    "Expected 'let' after '&&' in if-let chain",
                                    nextLetToken.position,
                                    nextLetToken.line,
                                    nextLetToken.column
                                )
                            }
                        }
                    }
                    is ParseResult.Failure -> break  // No more &&, done with bindings
                }
            }

            // Now parse -> and result expression
            val streamBeforeArrow = skipNewlines(currentStream)

            val orCheck = tok(TokenType.OR)(streamBeforeArrow)
            if (orCheck is ParseResult.Success) {
                return ParseResult.Failure(
                    "Cannot use '||' to chain if-let bindings. Use '&&' instead. " +
                    "Example: if let Some {val = a} = expr1 && let Some {val = b} = expr2",
                    orCheck.value.position,
                    orCheck.value.line,
                    orCheck.value.column
                )
            }

            val arrow = tok(TokenType.ARROW)(streamBeforeArrow)

            return when (arrow) {
                is ParseResult.Success -> {
                    val stream4 = skipNewlines(arrow.remaining)
                    val expr = expression(stream4)

                    when (expr) {
                        is ParseResult.Success -> {
                            val caseLoc = patterns.firstOrNull()?.loc ?: tokenLoc(firstLetToken, file)
                            ParseResult.Success(
                                ParsedMatchCase(
                                    patterns,
                                    null,  // No additional guard expression
                                    ifLetBindings.toList(),
                                    expr.value,
                                    caseLoc
                                ),
                                expr.remaining
                            )
                        }
                        is ParseResult.Failure -> expr
                    }
                }
                is ParseResult.Failure -> armArrowMistake(streamBeforeArrow, currentSource) ?: arrow
            }
        }
        is ParseResult.Failure -> {
            return ParseResult.Failure(
                firstBindingResult.message,
                firstBindingResult.position,
                firstBindingResult.line,
                firstBindingResult.column
            )
        }
    }
}

    // Expression with operator precedence.
    //
    // Rewriting "Expected 'perform' ..." failures into a generic
    // "expected an expression" message:
    //   The expression alternation chain ends with `perform`, so when no
    //   alternative matches (most commonly: empty input, EOF where an
    //   expression should be, or starts-with-unexpected-keyword), the
    //   deepest failure ends up being from the perform-keyword parser.
    //   That bubbles out as "Expected 'perform' but got X" — which is
    //   incomprehensible to anyone who isn't reading the parser source.
    //   We catch that specific shape and replace it with a user-relevant
    //   message about the actual missing thing (an expression).
internal val ParseSession.expression: Parser<ParsedExpr>
    get() = { stream ->
        // Anti-hang backstop: every expression re-entry is one unit of work, so
        // a spin or exponential re-scan trips the step/time budget (P0132) here.
        parseTick(stream)
        // Depth guard: each nested `(expr)` / `[..]` / `{ f = expr }` re-enters
        // here, so deep nesting recurses the whole precedence chain and can blow
        // the stack. Fail cleanly past the limit instead of crashing (fuzz-found).
        if (nestDepth >= ParseSession.MAX_NEST_DEPTH) {
            stream.failure(
                "Expression is nested too deeply (over ${ParseSession.MAX_NEST_DEPTH} levels) — " +
                    "usually runaway or unbalanced brackets.",
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0131_NESTING_TOO_DEEP,
                hints = listOf("check for unbalanced `(`/`[`/`{`, or split into named `let` bindings")
            )
        } else {
            nestDepth++
            try {
                val r = logicalOrExpression(stream)
                if (r is ParseResult.Failure && r.message.startsWith("Expected 'perform'")) {
                    val got = tokenGotDescription(stream.current())
                    ParseResult.Failure(
                        "Expected an expression, but got $got",
                        r.position, r.line, r.column, r.isFatal,
                    )
                } else r
            } finally {
                nestDepth--
            }
        }
    }

    // Logical OR operator: ||
internal val ParseSession.logicalOrExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = logicalAndExpression(stream)

        // Stream-advancement guard: see postfixExpression for rationale.
        var lastOrPos = -1
        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val pos = currentStream.position
            if (pos == lastOrPos) {
                break
            }
            lastOrPos = pos
            val op = currentStream.current()

            if (op?.type == TokenType.OR) {
                // like `a ||\n  b` parse without breaking. Mirrors pipe and
                // dot-chain handling at the same precedence levels.
                val opStream = skipNewlines(currentStream.advance())
                val right = logicalAndExpression(opStream)
                result = when (right) {
                    is ParseResult.Success -> {
                        val loc = result.value.loc.spanTo(right.value.loc)
                        ParseResult.Success(
                            desugarBinaryOperatorParsed(
                                op.text,
                                result.value,
                                right.value,
                                loc
                            ),
                            right.remaining
                        )
                    }
                    is ParseResult.Failure -> right // RHS failed: propagate its terminating error instead of keeping the left and re-spinning on the unconsumed operator (fuzz: `a ||`/`a ==` etc. hung)
                }
            } else {
                break
            }
        }
        result
    }

    // Logical AND operator: &&
internal val ParseSession.logicalAndExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = pipeExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val op = currentStream.current()

            if (op?.type == TokenType.AND) {
                val opStream = skipNewlines(currentStream.advance())
                val right = pipeExpression(opStream)
                result = when (right) {
                    is ParseResult.Success -> {
                        val loc = result.value.loc.spanTo(right.value.loc)
                        ParseResult.Success(
                            desugarBinaryOperatorParsed(
                                op.text,
                                result.value,
                                right.value,
                                loc
                            ),
                            right.remaining
                        )
                    }
                    is ParseResult.Failure -> right // RHS failed: propagate its terminating error instead of keeping the left and re-spinning on the unconsumed operator (fuzz: `a ||`/`a ==` etc. hung)
                }
            } else {
                break
            }
        }
        result
    }

    // Count PipePlaceholder occurrences in an expression
internal fun countPipePlaceholders(expr: ParsedExpr): Int {
    return when (expr) {
        is ParsedPipePlaceholder -> 1
        is ParsedFunctionCall -> countPipePlaceholders(expr.function) + countPipePlaceholders(expr.arguments)
        is ParsedRecordLit -> expr.entries.sumOf { entry ->
            when (entry) {
                is ParsedRecordEntry.Field -> entry.value?.let { countPipePlaceholders(it) } ?: 0
                is ParsedRecordEntry.Spread -> countPipePlaceholders(entry.expr)
            }
        }
        is ParsedIf -> countPipePlaceholders(expr.condition) +
            countPipePlaceholders(expr.thenBranch) + countPipePlaceholders(expr.elseBranch)
        is ParsedLambda -> countPipePlaceholders(expr.body)
        is ParsedMatch -> countPipePlaceholders(expr.scrutinee) +
            expr.cases.sumOf { c ->
                countPipePlaceholders(c.body) + (c.guard?.let { countPipePlaceholders(it) } ?: 0)
            }
        is ParsedDo -> expr.statements.sumOf { stmt ->
            when (stmt) {
                is ParsedStatement.Let -> countPipePlaceholders(stmt.value)
                is ParsedStatement.Expr -> countPipePlaceholders(stmt.expr)
            }
        } + countPipePlaceholders(expr.result)
        is ParsedSeqLit -> expr.elements.sumOf { element ->
            when (element) {
                is ParsedSeqElement.Regular -> countPipePlaceholders(element.expr)
                is ParsedSeqElement.Spread -> countPipePlaceholders(element.expr)
            }
        }
        is ParsedPerform -> countPipePlaceholders(expr.body)
        is ParsedMemberAccess -> countPipePlaceholders(expr.receiver)
        is ParsedVariantConstruct -> expr.value?.let { countPipePlaceholders(it) } ?: 0
        is ParsedNewtypeConstruct -> countPipePlaceholders(expr.value)
        is ParsedParens -> countPipePlaceholders(expr.expr)
        is ParsedPipe -> countPipePlaceholders(expr.left) + countPipePlaceholders(expr.right)
        is ParsedBinaryOp -> countPipePlaceholders(expr.left) + countPipePlaceholders(expr.right)
        is ParsedEffectCall -> countPipePlaceholders(expr.arguments)
        is ParsedStringLit -> expr.parts.sumOf { part ->
            if (part is ParsedStringPart.Interpolation) countPipePlaceholders(part.expr) else 0
        }
        // Leaves carry no subexpression that could hold `@`. Listed explicitly
        // (no `else`) so the `when` is exhaustive: adding a ParsedExpr variant
        // that CAN contain `@` becomes a compile error instead of silently
        // returning 0 and mis-reporting "missing placeholder".
        is ParsedIntLit, is ParsedNatLit, is ParsedFloatLit, is ParsedFracLit,
        is ParsedCharLit, is ParsedIdentifier -> 0
        // A quote's `@` belongs to the code it quotes; only its splices run here.
        is ParsedQuote -> expr.splices.sumOf { countPipePlaceholders(it) }
        // A macro's input is text, and its expansion never sees the pipe it sits in.
        is ParsedMacroCall -> 0
    }
}

    // Find all PipePlaceholder locations in an expression
internal fun findPipePlaceholderLocations(expr: ParsedExpr): List<Loc> {
    return when (expr) {
        is ParsedPipePlaceholder -> listOf(expr.loc)
        is ParsedFunctionCall -> findPipePlaceholderLocations(expr.function) + findPipePlaceholderLocations(expr.arguments)
        is ParsedRecordLit -> expr.entries.flatMap { entry ->
            when (entry) {
                is ParsedRecordEntry.Field -> entry.value?.let { findPipePlaceholderLocations(it) } ?: emptyList()
                is ParsedRecordEntry.Spread -> findPipePlaceholderLocations(entry.expr)
            }
        }
        is ParsedIf -> findPipePlaceholderLocations(expr.condition) +
            findPipePlaceholderLocations(expr.thenBranch) + findPipePlaceholderLocations(expr.elseBranch)
        is ParsedLambda -> findPipePlaceholderLocations(expr.body)
        is ParsedMatch -> findPipePlaceholderLocations(expr.scrutinee) +
            expr.cases.flatMap { c ->
                findPipePlaceholderLocations(c.body) + (c.guard?.let { findPipePlaceholderLocations(it) } ?: emptyList())
            }
        is ParsedDo -> expr.statements.flatMap { stmt ->
            when (stmt) {
                is ParsedStatement.Let -> findPipePlaceholderLocations(stmt.value)
                is ParsedStatement.Expr -> findPipePlaceholderLocations(stmt.expr)
            }
        } + findPipePlaceholderLocations(expr.result)
        is ParsedSeqLit -> expr.elements.flatMap { element ->
            when (element) {
                is ParsedSeqElement.Regular -> findPipePlaceholderLocations(element.expr)
                is ParsedSeqElement.Spread -> findPipePlaceholderLocations(element.expr)
            }
        }
        is ParsedPerform -> findPipePlaceholderLocations(expr.body)
        is ParsedMemberAccess -> findPipePlaceholderLocations(expr.receiver)
        is ParsedVariantConstruct -> expr.value?.let { findPipePlaceholderLocations(it) } ?: emptyList()
        is ParsedNewtypeConstruct -> findPipePlaceholderLocations(expr.value)
        is ParsedParens -> findPipePlaceholderLocations(expr.expr)
        is ParsedPipe -> findPipePlaceholderLocations(expr.left) + findPipePlaceholderLocations(expr.right)
        is ParsedBinaryOp -> findPipePlaceholderLocations(expr.left) + findPipePlaceholderLocations(expr.right)
        is ParsedEffectCall -> findPipePlaceholderLocations(expr.arguments)
        is ParsedStringLit -> expr.parts.flatMap { part ->
            if (part is ParsedStringPart.Interpolation) findPipePlaceholderLocations(part.expr) else emptyList()
        }
        // Leaves — exhaustive, no `else` (see countPipePlaceholders).
        is ParsedIntLit, is ParsedNatLit, is ParsedFloatLit, is ParsedFracLit,
        is ParsedCharLit, is ParsedIdentifier -> emptyList()
        is ParsedQuote -> expr.splices.flatMap { findPipePlaceholderLocations(it) }
        is ParsedMacroCall -> emptyList()
    }
}

// Returns the Loc of a pipe placeholder `@` that sits directly in a member-access
// receiver position (`@.method`, `@.field`), or null if none. `@` may be an
// argument value (`f { x = @ }`, `f { x = @ + 1 }`) but not a method/field
// receiver — `x |> @.m {}` should be written `x.m {}` or `x |> f { arg = @ }`.
internal fun pipePlaceholderInReceiverPosition(expr: ParsedExpr): Loc? = when (expr) {
    is ParsedMemberAccess ->
        if (expr.receiver is ParsedPipePlaceholder) expr.receiver.loc
        else pipePlaceholderInReceiverPosition(expr.receiver)
    is ParsedFunctionCall ->
        pipePlaceholderInReceiverPosition(expr.function) ?: pipePlaceholderInReceiverPosition(expr.arguments)
    is ParsedRecordLit -> expr.entries.firstNotNullOfOrNull { entry ->
        when (entry) {
            is ParsedRecordEntry.Field -> entry.value?.let { pipePlaceholderInReceiverPosition(it) }
            is ParsedRecordEntry.Spread -> pipePlaceholderInReceiverPosition(entry.expr)
        }
    }
    is ParsedIf -> pipePlaceholderInReceiverPosition(expr.condition)
        ?: pipePlaceholderInReceiverPosition(expr.thenBranch)
        ?: pipePlaceholderInReceiverPosition(expr.elseBranch)
    is ParsedLambda -> pipePlaceholderInReceiverPosition(expr.body)
    is ParsedMatch -> pipePlaceholderInReceiverPosition(expr.scrutinee)
        ?: expr.cases.firstNotNullOfOrNull { c ->
            pipePlaceholderInReceiverPosition(c.body) ?: c.guard?.let { pipePlaceholderInReceiverPosition(it) }
        }
    is ParsedDo -> expr.statements.firstNotNullOfOrNull { stmt ->
        when (stmt) {
            is ParsedStatement.Let -> pipePlaceholderInReceiverPosition(stmt.value)
            is ParsedStatement.Expr -> pipePlaceholderInReceiverPosition(stmt.expr)
        }
    } ?: pipePlaceholderInReceiverPosition(expr.result)
    is ParsedSeqLit -> expr.elements.firstNotNullOfOrNull { element ->
        when (element) {
            is ParsedSeqElement.Regular -> pipePlaceholderInReceiverPosition(element.expr)
            is ParsedSeqElement.Spread -> pipePlaceholderInReceiverPosition(element.expr)
        }
    }
    is ParsedPerform -> pipePlaceholderInReceiverPosition(expr.body)
    is ParsedVariantConstruct -> expr.value?.let { pipePlaceholderInReceiverPosition(it) }
    is ParsedNewtypeConstruct -> pipePlaceholderInReceiverPosition(expr.value)
    is ParsedParens -> pipePlaceholderInReceiverPosition(expr.expr)
    is ParsedPipe -> pipePlaceholderInReceiverPosition(expr.left) ?: pipePlaceholderInReceiverPosition(expr.right)
    is ParsedBinaryOp -> pipePlaceholderInReceiverPosition(expr.left) ?: pipePlaceholderInReceiverPosition(expr.right)
    is ParsedEffectCall -> pipePlaceholderInReceiverPosition(expr.arguments)
    is ParsedStringLit -> expr.parts.firstNotNullOfOrNull { part ->
        if (part is ParsedStringPart.Interpolation) pipePlaceholderInReceiverPosition(part.expr) else null
    }
    // Leaves (including a bare `@`, which is a valid argument value, not a
    // receiver) — exhaustive, no `else`.
    is ParsedPipePlaceholder, is ParsedIntLit, is ParsedNatLit, is ParsedFloatLit,
    is ParsedFracLit, is ParsedCharLit, is ParsedIdentifier -> null
    is ParsedQuote -> expr.splices.firstNotNullOfOrNull { pipePlaceholderInReceiverPosition(it) }
    is ParsedMacroCall -> null
}

    // Pipe operator: |>
    // Low precedence, left-associative operator for function composition
    // Syntax: value |> function {param = @} where @ refers to the piped value
    // Creates ParsedPipe AST node (desugared later in typechecker)
internal val ParseSession.pipeExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = comparisonExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            // Multi-line pipe support: mirror dot-chain handling at
            // postfixExpression. After parsing the LHS, peek past
            // any newlines — if the next significant token is `|>`,
            // we keep going. Without this, a pipe like
            //
            //   [1, 2, 3]
            //     |> filter { p = @ }
            //     |> map { f = @ }
            //
            // would terminate the expression at the newline. The
            // continuation rule matches what dot chains already do
            // (see TokenType.NEWLINE branch in postfixExpression).
            val (probe, opAfterNewlines) = run {
                // Peek across the line break to the next stage. A stage may carry
                // an INLINE trailing comment — `|> f { x = @ }   # note` — so the
                // token after it is COMMENT, then NEWLINE, then `|>`. Skip both,
                // exactly as skipNewlines does; checking NEWLINE alone stopped the
                // chain at the comment, orphaning every stage after the first
                // commented one (and the enclosing do-block then mis-reported its
                // last `let` as the result). If no `|>` follows, nothing is
                // consumed — we return the original stream untouched, so a comment
                // that really belongs to the next statement is left for it.
                val cur = currentStream.current()?.type
                if (cur == TokenType.NEWLINE || cur == TokenType.COMMENT) {
                    var ahead = currentStream
                    while (ahead.current()?.type == TokenType.NEWLINE || ahead.current()?.type == TokenType.COMMENT) {
                        ahead = ahead.advance()
                    }
                    val a = ahead.current()
                    if (a?.type == TokenType.PIPE_OP) ahead to a else currentStream to currentStream.current()
                } else currentStream to currentStream.current()
            }

            // Any comments the peek stepped over sit between this stage and the
            // next `|>` — they trail the stage we just built (`result`). Collect
            // them so they can ride on that ParsedPipe rather than being dropped
            // (the peek only advances to find the operator; the tokens it skips
            // are otherwise lost). Harmless when the peek found no `|>`: probe ==
            // currentStream, so the range is empty.
            val op = opAfterNewlines
            val stageComments: List<ParsedComment> =
                if (op?.type == TokenType.PIPE_OP) collectCommentsBetween(currentStream, probe) else emptyList()

            if (op?.type == TokenType.PIPE_OP) {
                val opStream = probe.advance()
                // Allow newlines after `|>` too — same UX as a `.method`
                // chain where the receiver line ends and the next line
                // starts with the operator continuation.
                val rhsStream = skipNewlines(opStream)
                val right = comparisonExpression(rhsStream)
                result = when (right) {
                    is ParseResult.Success -> {
                        // Validate: exactly one @ in the right-hand side
                        val placeholderCount = countPipePlaceholders(right.value)

                        when {
                            placeholderCount == 0 -> {
                                val rightLoc = right.value.loc
                                ParseResult.Failure(
                                    "Pipe expression is missing '@' placeholder on the right-hand side",
                                    right.remaining.getSourcePosition(),
                                    rightLoc.startLine,
                                    rightLoc.startCol,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0115_PIPE_MISSING_PLACEHOLDER,
                                    hints = listOf("add `@` where the piped value should go: `x |> f { arg = @ }`")
                                )
                            }
                            placeholderCount > 1 -> {
                                val locations = findPipePlaceholderLocations(right.value)
                                ParseResult.Failure(
                                    "Pipe expression has $placeholderCount '@' placeholders (exactly one allowed)",
                                    right.remaining.getSourcePosition(),
                                    locations.firstOrNull()?.startLine ?: op.line,
                                    locations.firstOrNull()?.startCol ?: op.column,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0116_PIPE_MULTIPLE_PLACEHOLDERS,
                                    hints = listOf("each pipe should have exactly one `@`; bind the value first if you need it in multiple places")
                                )
                            }
                            pipePlaceholderInReceiverPosition(right.value) != null -> {
                                // `@` may be an argument value, not a method/field
                                // receiver: `x |> @.m {}` is rejected.
                                val recvLoc = pipePlaceholderInReceiverPosition(right.value)!!
                                ParseResult.Failure(
                                    "'@' cannot be used as a method or field receiver in a pipe",
                                    right.remaining.getSourcePosition(),
                                    recvLoc.startLine,
                                    recvLoc.startCol,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0124_PIPE_PLACEHOLDER_AS_RECEIVER,
                                    hints = listOf(
                                        "call the method directly: `x.method {}`",
                                        "or pipe into a function that takes the value: `x |> f { arg = @ }`"
                                    )
                                )
                            }
                            else -> {
                                // Valid: exactly one @, in an argument position.
                                // The comments skipped before THIS `|>` trail the
                                // PREVIOUS stage (`result`) — attach them there so
                                // they print on that stage's line, not the new one.
                                val left = if (stageComments.isNotEmpty() && result.value is ParsedPipe)
                                    (result.value as ParsedPipe).copy(
                                        trailingComments = (result.value as ParsedPipe).trailingComments + stageComments
                                    )
                                else result.value
                                ParseResult.Success(
                                    ParsedPipe(
                                        left = left,
                                        right = right.value,
                                        loc = left.loc.spanTo(right.value.loc)
                                    ),
                                    right.remaining
                                )
                            }
                        }
                    }
                    is ParseResult.Failure ->
                        // The RHS after `|>` didn't parse. The old code returned
                        // `result` (the left) here, leaving `|>` UNCONSUMED — so the
                        // `while (result is Success)` loop saw PIPE_OP again and spun
                        // forever (fuzz: `a |>` hung the parser). Fail and stop. If the
                        // RHS made progress (advanced past the op) or committed, its
                        // error is more specific — keep it; else give the targeted
                        // "pipe needs a right-hand side" message.
                        if (right.isFatal || right.position > rhsStream.getSourcePosition()) right
                        else ParseResult.Failure(
                            "The `|>` pipe needs an expression on its right, " +
                                "e.g. `x |> f { arg = @ }`",
                            rhsStream.getSourcePosition(),
                            op.line,
                            op.column,
                            code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0130_PIPE_MISSING_RHS,
                            hints = listOf("pipe into a function call with `@` for the value: `|> f { arg = @ }`")
                        )
                }
            } else {
                break
            }
        }
        result
    }

    // Comparison operators: ==, !=, <, >, <=, >=
internal val ParseSession.comparisonExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = additiveExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val op = currentStream.current()

            if (op?.type == TokenType.EQ || op?.type == TokenType.NEQ ||
                op?.type == TokenType.LT || op?.type == TokenType.GT ||
                op?.type == TokenType.LTE || op?.type == TokenType.GTE) {
                // `<>`: another language's not-equal.
                val gt = currentStream.peek(1)
                if (op.type == TokenType.LT && gt != null && gt.type == TokenType.GT && gt.line == op.line && gt.column == op.column + 1) {
                    result = failAt(
                        op, "`<>` is not Mezze: not-equal is `!=`",
                        com.mezze.language.parsedast.diagnostics.ErrorCode.P0139_NOT_MEZZE_SYNTAX,
                        listOf("write `a != b`"),
                    )
                    break
                }
                // `===` / `!==`: JavaScript's strict equality, read as `==` (or `!=`) and a stray `=`.
                val extra = currentStream.peek(1)
                if ((op.type == TokenType.EQ || op.type == TokenType.NEQ) && extra != null && extra.type == TokenType.ASSIGN &&
                    extra.line == op.line && extra.column == op.column + 2) {
                    val mezzeOp = if (op.type == TokenType.EQ) "==" else "!="
                    val left = exprText(result.value, currentStream)
                    val right = currentStream.peek(2)?.takeIf { it.line == op.line && it.type != TokenType.NEWLINE }?.text ?: "b"
                    result = Habit(
                        "Mezze has no `${op.text}=`: equality is `$mezzeOp`",
                        listOf("write `$left $mezzeOp $right`; `$mezzeOp` compares two values of the same type, never converting either"),
                        op, extra, fix = mezzeOp,
                    ).toFailure(currentFile)
                    break
                }
                val opStream = skipNewlines(currentStream.advance())
                val right = additiveExpression(opStream)
                result = when (right) {
                    is ParseResult.Success -> {
                        val loc = result.value.loc.spanTo(right.value.loc)
                        ParseResult.Success(
                            desugarBinaryOperatorParsed(
                                op.text,
                                result.value,
                                right.value,
                                loc
                            ),
                            right.remaining
                        )
                    }
                    is ParseResult.Failure -> right // RHS failed: propagate its terminating error instead of keeping the left and re-spinning on the unconsumed operator (fuzz: `a ||`/`a ==` etc. hung)
                }
            } else {
                break
            }
        }
        result
    }

    // Additive operators: +, -
internal val ParseSession.additiveExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = multiplicativeExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val op = currentStream.current()

            if (op?.type == TokenType.PLUS || op?.type == TokenType.MINUS) {
                val opStream = currentStream.advance()
                val nextToken = opStream.current()

                // `--`/`++` written adjacently (no gap: `x -- y`, `x ++ y`) is a
                // typo — reject it. But `x - -5` / `x + -5` with a SPACE is a
                // legit "subtract/add a negative operand": the second `-`/`+` is
                // the sign of the operand, folded by unaryExpression. Distinguish
                // by source adjacency, since the lexer discards the whitespace and
                // both forms produce the same MINUS MINUS token stream.
                val adjacent = nextToken != null &&
                    nextToken.line == op.line &&
                    nextToken.column == op.column + op.text.length

                if (nextToken?.type == op.type && adjacent) {
                    // We've already consumed a valid LHS; this error describes the actual problem
                    // (fatal: oneOf must not bury it under a shallower miss).
                    result = doubledOperator(result.value, currentStream, op, nextToken).toFailure(currentFile)
                    break
                }
                // `x += 1`: a compound assignment.
                compoundAssignment(result.value, currentStream, op)?.let { result = it.toFailure(currentFile); break }

                val rhsStream = skipNewlines(opStream)
                val right = multiplicativeExpression(rhsStream)
                when (right) {
                    is ParseResult.Success -> {
                        val loc = result.value.loc.spanTo(right.value.loc)
                        result = ParseResult.Success(
                            desugarBinaryOperatorParsed(
                                op.text,
                                result.value,
                                right.value,
                                loc
                            ),
                            right.remaining
                        )
                    }
                    is ParseResult.Failure -> {
                        // A right side that failed inside itself says where; one that
                        // could not start is "nothing after the operator", at the operator.
                        // (A failure's position is a SOURCE offset, never a token index:
                        // the alternations keep the deepest failure by comparing them.)
                        result = if (right.position > rhsStream.getSourcePosition()) right else ParseResult.Failure(
                            "Expected expression after '${op.text}' operator",
                            op.position,
                            op.line,
                            op.column
                        )
                        break
                    }
                }
            } else {
                break
            }
        }
        result
    }

/**
 * `//` where no fraction literal could be read. `//` is valid Mezze — it writes a
 * fraction between two integer literals (`1//2`, one token) — so the message says
 * where it goes rather than that it is invalid. [before] is the token before the
 * first slash, [after] the one after the second, [second] the second slash.
 */
internal fun fractionSlashesMessage(before: Token?, after: Token?, second: Token): String {
    fun isInt(t: Token?) = t != null && (t.type == TokenType.INTEGER || t.type == TokenType.NAT)
    val afterOnLine = after?.takeIf { it.line == second.line }
    if (isInt(before) && isInt(afterOnLine)) {
        return "A fraction literal is written with no spaces around `//`: `1//2`"
    }
    val base = "`//` goes only inside a fraction literal, between two integer literals: `1//2`"
    return if (!isInt(afterOnLine)) "$base. A comment starts with `#`: `# like this`"
    else "$base. To divide, use `/`"
}

    // Multiplicative operators: *, /, %
internal val ParseSession.multiplicativeExpression: Parser<ParsedExpr>
    get() = { stream ->
        var result: ParseResult<ParsedExpr> = unaryExpression(stream)

        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val op = currentStream.current()

            if (op?.type == TokenType.STAR || op?.type == TokenType.SLASH || op?.type == TokenType.PERCENT) {
                val opStream = currentStream.advance()
                val nextToken = opStream.current()

                // `x *= 2`: a compound assignment.
                compoundAssignment(result.value, currentStream, op)?.let { result = it.toFailure(currentFile); break }
                // `*` where a match arm's pattern goes: another language's catch-all.
                if (op.type == TokenType.STAR && nextToken?.type == TokenType.ARROW) {
                    result = Habit(
                        "Mezze's catch-all pattern is `_`, not `*`",
                        listOf("write `_ -> …` as the last arm"),
                        op, fix = "_",
                    ).toFailure(currentFile)
                    break
                }
                // `//` IS valid — inside a fraction literal (`1//2`), which the lexer
                // reads as one token. Reaching here means it is not between two
                // integer literals written together; never call it invalid.
                if (nextToken?.type == op.type) {
                    val doubleOp = op.text + nextToken.text
                    result = ParseResult.Failure(
                        if (doubleOp == "//") fractionSlashesMessage(currentStream.peek(-1), opStream.peek(1), nextToken)
                        else "'$doubleOp' is not a valid operator in Mezze" +
                            if (doubleOp == "**") ". For exponentiation, use a function like math::pow" else "",
                        nextToken.position,
                        nextToken.line,
                        nextToken.column
                    )
                    break
                }

                val rhsStream = skipNewlines(opStream)
                val right = unaryExpression(rhsStream)
                when (right) {
                    is ParseResult.Success -> {
                        val loc = result.value.loc.spanTo(right.value.loc)
                        result = ParseResult.Success(
                            desugarBinaryOperatorParsed(
                                op.text,
                                result.value,
                                right.value,
                                loc
                            ),
                            right.remaining
                        )
                    }
                    is ParseResult.Failure -> {
                        // A right side that failed inside itself says where; one that
                        // could not start is "nothing after the operator", at the operator.
                        // (A failure's position is a SOURCE offset, never a token index:
                        // the alternations keep the deepest failure by comparing them.)
                        result = if (right.position > rhsStream.getSourcePosition()) right else ParseResult.Failure(
                            "Expected expression after '${op.text}' operator",
                            op.position,
                            op.line,
                            op.column
                        )
                        break
                    }
                }
            } else {
                break
            }
        }
        result
    }

    // Unary operators: -, !
internal val ParseSession.unaryExpression: Parser<ParsedExpr>
    get() = { stream ->
        val token = stream.current()
        val file = currentFile ?: "<unknown>"

        if (token?.type == TokenType.MINUS) {
            val opLoc = tokenLoc(token, file)
            val streamAfterMinus = skipNewlines(stream.advance())
            val literalToken = streamAfterMinus.current()

            // `-` is not a prefix operator: `-5` folds into a negative literal;
            // `-x` on a non-literal must use `x.neg {}`.
            // Fold `-N` into a signed literal, then run the postfix continuation
            // so members attach: `-5.abs {}`, `-5.to_float {}`, etc. (B9).
            when (literalToken?.type) {
                TokenType.INTEGER -> continuePostfix(ParseResult.Success(
                    ParsedIntLit(-literalToken.text.toLong(), opLoc),
                    streamAfterMinus.advance()
                ))
                TokenType.FLOAT -> continuePostfix(ParseResult.Success(
                    ParsedFloatLit(-literalToken.text.toDouble(), opLoc),
                    streamAfterMinus.advance()
                ))
                TokenType.FRACTION -> {
                    val parts = literalToken.text.split("//")
                    if (parts.size == 2) {
                        continuePostfix(ParseResult.Success(
                            ParsedFracLit(-parts[0].toLong(), parts[1].toLong(), opLoc),
                            streamAfterMinus.advance()
                        ))
                    } else {
                        streamAfterMinus.failure("Invalid fraction literal '${literalToken.text}'. Expected format: numerator//denominator (e.g., 3//4)")
                    }
                }
                else -> unaryMinus(stream, token).toFailure(currentFile)
            }
        } else {
            postfixExpression(stream)
        }
    }

    // Handles: f {x = 1}, obj.field, f {x = 1}.field, etc.
internal val ParseSession.postfixExpression: Parser<ParsedExpr>
    get() = { stream -> continuePostfix(primaryExpression(stream)) }

    // Runs the postfix-continuation loop (`.field`, `.method {}`, call-args,
    // etc.) starting from an ALREADY-parsed seed expression. Extracted so a
    // signed numeric literal folded in unaryExpression (`-5`) can still grow
    // postfix members like `-5.abs {}` / `(-5).neg {}` instead of returning bare.
    internal fun ParseSession.continuePostfix(seed: ParseResult<ParsedExpr>): ParseResult<ParsedExpr> {
        var result: ParseResult<ParsedExpr> = seed

        // Stream-advancement guard: every iteration must move the stream
        // forward. Without this guard, certain expression shapes (notably
        // `f { ... } || g { ... }` inside a record-field lambda body) used
        // to non-terminate in subtle ways via the recursive descent. The
        // primary fix is the `skipNewlines` added after each binary operator
        // (see logicalOrExpression et al.); this guard is a cheap safety
        // net so future shapes can't accidentally regress to a hang.
        var lastPosition = -1
        while (result is ParseResult.Success) {
            val currentStream = result.remaining
            val pos = currentStream.position
            if (pos == lastPosition) {
                break
            }
            lastPosition = pos
            val token = currentStream.current()

            when (token?.type) {
                TokenType.LBRACE -> {
                    // In a match guard the trailing `->` is the arm arrow, so a
                    // `{…}` here is always call arguments, never a lambda start.
                    if (inMatchGuard || !lookAheadForArrowAfterBrace(currentStream)) {
                        val args = recordLiteral(currentStream)
                        result = when (args) {
                            is ParseResult.Success -> {
                                val expr = result.value
                                when {
                                    expr is ParsedIdentifier && expr.localName.firstOrNull()?.isUpperCase() == true -> {
                                        ParseResult.Success(
                                            ParsedVariantConstruct(
                                                constructor = expr.localName,
                                                value = args.value,
                                                loc = expr.loc.spanTo(args.value.loc)
                                            ),
                                            args.remaining
                                        )
                                    }
                                    expr is ParsedVariantConstruct -> {
                                        ParseResult.Success(
                                            expr.copy(value = args.value, loc = expr.loc.spanTo(args.value.loc)),
                                            args.remaining
                                        )
                                    }
                                    else -> {
                                        ParseResult.Success(
                                            ParsedFunctionCall(
                                                result.value,
                                                args.value,
                                                loc = result.value.loc.spanTo(args.value.loc)
                                            ),
                                            args.remaining
                                        )
                                    }
                                }
                            }
                            is ParseResult.Failure -> {
                                // Not a function call. If nothing reads the `{` some other way
                                // either, the arguments are where the mistake is.
                                passedOver(args)
                                break
                            }
                        }
                    } else {
                        break  // It's a lambda, not a function call
                    }
                }
                TokenType.DOT -> {
                    val dotStream = currentStream.advance()
                    if (dotStream.current()?.type == TokenType.LPAREN) {
                        val receiver = result.value
                        val typeName = when {
                            receiver is ParsedIdentifier -> receiver.localName
                            receiver is ParsedVariantConstruct && receiver.value == null -> receiver.constructor
                            else -> null
                        }
                        if (typeName != null) {
                            val afterLparen = skipNewlines(dotStream.advance())
                            val innerExpr = expression(afterLparen)
                            result = when (innerExpr) {
                                is ParseResult.Success -> {
                                    val rparen = tok(TokenType.RPAREN)(skipNewlines(innerExpr.remaining))
                                    when (rparen) {
                                        is ParseResult.Success -> {
                                            val file = currentFile ?: "<unknown>"
                                            ParseResult.Success(
                                                ParsedNewtypeConstruct(
                                                    typeName = typeName,
                                                    value = innerExpr.value,
                                                    loc = receiver.loc.spanTo(tokenLoc(rparen.value, file))
                                                ),
                                                rparen.remaining
                                            )
                                        }
                                        is ParseResult.Failure -> ParseResult.Failure(
                                            "Expected ')' to close newtype construction '$typeName.(...)'",
                                            rparen.position, rparen.line, rparen.column
                                        )
                                    }
                                }
                                is ParseResult.Failure -> ParseResult.Failure(
                                    "Expected expression inside newtype construction '$typeName.(...)'",
                                    innerExpr.position, innerExpr.line, innerExpr.column
                                )
                            }
                        } else {
                            result = ParseResult.Failure(
                                "Newtype construction '.(' requires a type name on the left, but got an expression. Did you mean to call a method? Use '.method_name {}' instead.",
                                currentStream.getSourcePosition(), currentStream.getSourceLine(), currentStream.getSourceColumn()
                            )
                        }
                    } else {
                        positionalField(currentStream, currentSource, currentFile)?.let { throw it }
                        val member = memberIdentifierParser(dotStream)
                        result = when (member) {
                            is ParseResult.Success -> {
                                val file = currentFile ?: "<unknown>"
                                val memberTokenLoc = tokenLoc(member.value, file)
                                ParseResult.Success(
                                    ParsedMemberAccess(
                                        result.value,
                                        member.value.text,
                                        loc = result.value.loc.spanTo(memberTokenLoc),
                                        memberLoc = memberTokenLoc
                                    ),
                                    member.remaining
                                )
                            }
                            is ParseResult.Failure -> break  // Not a member access
                        }
                    }
                }
                TokenType.NEWLINE, TokenType.COMMENT -> {
                    // Look past newlines AND COMMENTS for a continuation `.`
                    // (method chaining).
                    //
                    // Comments count for the same reason they do in the `|>` chain
                    // below, which already says it: checking NEWLINE alone stops the
                    // chain at the comment, so every link after the first commented
                    // one is orphaned and the enclosing do-block mis-reports its last
                    // `let` as the result. Both of these failed with
                    // "Do block must end with a result expression":
                    //
                    //     xs
                    //       # sum them
                    //       .fold { init = 0, f = { acc, x } -> acc + x }
                    //
                    //     xs.map { f = { x } -> x + 1 }   # bump each
                    //       .fold { init = 0, f = { acc, x } -> acc + x }
                    //
                    // The first has COMMENT after the newline, the second has it
                    // BEFORE — hence this branch accepts either token. Nothing is
                    // consumed unless a `.` actually follows, so a comment that
                    // belongs to the next statement is left for it.
                    var ahead = currentStream
                    while (ahead.current()?.type == TokenType.NEWLINE ||
                        ahead.current()?.type == TokenType.COMMENT
                    ) {
                        ahead = ahead.advance()
                    }
                    if (ahead.current()?.type == TokenType.DOT) {
                        // Continue parsing: the DOT on the next line continues this expression
                        val dotStream = ahead.advance()
                        val member = memberIdentifierParser(dotStream)
                        result = when (member) {
                            is ParseResult.Success -> {
                                val file = currentFile ?: "<unknown>"
                                val memberTokenLoc = tokenLoc(member.value, file)
                                ParseResult.Success(
                                    ParsedMemberAccess(
                                        result.value,
                                        member.value.text,
                                        loc = result.value.loc.spanTo(memberTokenLoc),
                                        memberLoc = memberTokenLoc
                                    ),
                                    member.remaining
                                )
                            }
                            is ParseResult.Failure -> break
                        }
                    } else {
                        break  // Not followed by DOT — end of expression
                    }
                }
                TokenType.LPAREN -> {
                    // Mezze calls take a record of named arguments, `f { x = 1 }`, never `f(1)`.
                    val funcExpr = result.value
                    if (funcExpr is ParsedIdentifier) {
                        foreignKeywordCall(funcExpr.localName, funcExpr.loc, currentStream.advance(), currentSource, currentFile)
                            ?.let { throw it }
                    }
                    throwCallHabit(funcExpr, currentStream, parens = true)
                }
                TokenType.IDENTIFIER -> {
                    // A name right after an expression, on its line: `f x` written for `f { x }`, or
                    // another language's statement (`class Point`, `var x = 1`, `new Point`).
                    // Only when the expression is a plain name or a constructor: after anything
                    // else (`@.show {}` then a newline and a name) the name starts a new statement.
                    val funcExpr = result.value
                    // `a and b`: the word another language writes for `&&` (or `||`), on the same line.
                    if ((token.text == "and" || token.text == "or") && token.line == funcExpr.loc.endLine &&
                        currentStream.peek(1)?.let { it.line == token.line && it.type != TokenType.NEWLINE && it.type != TokenType.EOF } == true) {
                        foreignKeywordCall(token.text, tokenLoc(token, currentFile ?: "<unknown>"), currentStream.advance(), currentSource, currentFile)
                            ?.let { throw it }
                    }
                    if (funcExpr is ParsedIdentifier) {
                        statementHabitAt(funcExpr, currentStream)?.let { throw it }
                        foreignKeywordCall(funcExpr.localName, funcExpr.loc, currentStream, currentSource, currentFile)
                            ?.let { throw it }
                        val funcName = funcExpr.localName
                        val argName = token.text
                        // `{ l = l r = r }`: `r =` starts the next field; the `,` before it is missing.
                        if (currentStream.peek(1)?.let { it.type == TokenType.ASSIGN && it.line == token.line } == true) {
                            throw createParseException(
                                "Missing `,` before `$argName = …`",
                                currentStream,
                                currentSource,
                                currentFile,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0101_EXPECTED_TOKEN,
                                hints = listOf("fields are separated by commas: `{ a = $funcName, $argName = … }`"),
                            )
                        }
                        throwCallHabit(funcExpr, currentStream, parens = false)
                    } else if (funcExpr is ParsedVariantConstruct) {
                        // `Left x` written for `Left { val = x }`.
                        throwCallHabit(funcExpr, currentStream, parens = false)
                    }
                    // For non-identifier expressions, treat following identifier as separate statement
                    break
                }
                TokenType.STRING, TokenType.INTEGER, TokenType.FLOAT, TokenType.FRACTION, TokenType.BOOLEAN -> {
                    // A literal right after a name: `println "hi"`, `Some 3`, `f"hello {x}"`.
                    val funcExpr = result.value
                    if (funcExpr is ParsedIdentifier) {
                        statementHabitAt(funcExpr, currentStream)?.let { throw it }
                        foreignKeywordCall(funcExpr.localName, funcExpr.loc, currentStream, currentSource, currentFile)
                            ?.let { throw it }
                    }
                    if (funcExpr is ParsedIdentifier || funcExpr is ParsedMemberAccess || funcExpr is ParsedVariantConstruct) {
                        throwCallHabit(funcExpr, currentStream, parens = false)
                    }
                    break
                }
                else -> break  // No more postfix operators
            }
        }

        return result
    }



/** The source text of [expr], which ends just before the stream [at]. */
internal fun ParseSession.exprText(expr: ParsedExpr, at: TokenStream): String {
    val src = habitSource(at)
    val first = src.indexAt(expr.loc.startLine, expr.loc.startCol)
    return if (first in 0 until at.position) src.text(first, at.position - 1) else "x"
}

/** `x++`, `x--`, `"a" ++ b`, `x -- comment`: [op] and [second] side by side after [left]. */
private fun ParseSession.doubledOperator(left: ParsedExpr, at: TokenStream, op: Token, second: Token): Habit {
    val src = habitSource(at)
    val leftText = exprText(left, at)
    val afterIdx = at.position + 2
    val rest = src.tokens.getOrNull(afterIdx)?.takeIf {
        it.line == second.line && it.type != TokenType.NEWLINE && it.type != TokenType.EOF && it.type != TokenType.RPAREN &&
            !(it.type == TokenType.ERROR && it.text == ";")
    }
    if (rest == null) {
        // `x++` / `x--`: increment in place.
        val sign = if (op.text == "+") "+" else "-"
        return Habit(
            "Mezze has no `${op.text}${op.text}`: a value never changes",
            listOf(
                "bind the next value to a new name: `let ${leftText}2 = $leftText $sign 1`",
                "to count through a loop, pass the next value on: `go { i = i $sign 1 }`",
            ),
            src.tokens[at.position - 1].takeIf { it.line == op.line } ?: op, second,
        )
    }
    if (op.text == "-") {
        // `-- like this`: SQL's, Haskell's and Lua's comment.
        return Habit(
            "`--` does not start a comment: Mezze's comments start with `#`",
            listOfNotNull(
                "write `# ${src.text(afterIdx, src.lineEnd(afterIdx))}`",
                if (src.lineEnd(afterIdx) == afterIdx && src.tokens[afterIdx].type in setOf(TokenType.INTEGER, TokenType.FLOAT, TokenType.IDENTIFIER))
                    "to subtract a negative number, put a space between the signs: `${src.text(at.position - 1, at.position - 1)} - -${src.text(afterIdx, afterIdx)}`"
                else null,
            ),
            op, second, fix = "#",
        )
    }
    // `"a" ++ b`: Haskell's and Elm's string concatenation.
    val rightEnd = src.lineEnd(afterIdx).let { e ->
        (afterIdx..e).firstOrNull { src.tokens[it].type in setOf(TokenType.THEN, TokenType.ELSE, TokenType.COMMA, TokenType.RBRACE) }?.minus(1) ?: e
    }
    val rightText = src.text(afterIdx, rightEnd)
    fun part(t: String) = if (t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") && "\"" !in t.substring(1, t.length - 1)) t.substring(1, t.length - 1) else "$($t)"
    return Habit(
        "Mezze has no `++`: build a string with `$( … )` inside it",
        listOf("write `\"${part(leftText)}${part(rightText)}\"`"),
        op, second,
    )
}

/** `x += 1` (or `-=`, `*=`, `/=`, `%=`): [op] at [at] with a `=` right after it, after [left]; else null. */
private fun ParseSession.compoundAssignment(left: ParsedExpr, at: TokenStream, op: Token): Habit? {
    val eq = at.peek(1) ?: return null
    if (eq.type != TokenType.ASSIGN || eq.line != op.line || eq.column != op.column + 1) return null
    val src = habitSource(at)
    val leftText = exprText(left, at)
    val valueAt = at.position + 2
    val value = if (src.tokens.getOrNull(valueAt)?.line == op.line) src.text(valueAt, src.lineEnd(valueAt)) else "1"
    return Habit(
        "Mezze has no `${op.text}=`: a `let` binding never changes",
        listOf(
            "bind the new value to a new name: `let ${leftText}2 = $leftText ${op.text} $value`",
            "to update a value step by step, pass it on: `xs.fold { init = …, f = { acc, x } -> … }`",
        ),
        op, eq,
    )
}

/** `-x` or `-- comment`: [minus] at [at], before something that is not a number. */
private fun ParseSession.unaryMinus(at: TokenStream, minus: Token): Habit {
    val src = habitSource(at)
    val i = at.position
    val next = src.tokens.getOrNull(i + 1)
    if (next != null && next.type == TokenType.MINUS && next.line == minus.line && next.column == minus.column + 1) {
        val restAt = i + 2
        val rest = if (src.tokens.getOrNull(restAt)?.line == minus.line && !src.isEnd(restAt) &&
            src.tokens[restAt].type != TokenType.NEWLINE) src.text(restAt, src.lineEnd(restAt)) else ""
        return Habit(
            "`--` does not start a comment: Mezze's comments start with `#`",
            listOf("write `# $rest`"),
            minus, next, fix = "#",
        )
    }
    val operand = if (next != null && next.line == minus.line && !src.isEnd(i + 1)) {
        val r = postfixExpression(at.advance())
        if (r is ParseResult.Success) {
            val t = src.text(i + 1, r.remaining.position - 1)
            if (' ' in t) "($t)" else t
        } else next.text
    } else "x"
    return Habit(
        "Mezze has no prefix `-` for a value: negate it with `.neg {}`",
        listOf("write `$operand.neg {}`; only a number literal takes a sign: `-5`"),
        minus, fix = null,
    )
}

/** `| Red -> 1`: an arm written with ML's, F#'s or Haskell's leading `|`, at [at]; else null. */
internal fun ParseSession.leadingArmBar(at: TokenStream): Habit? {
    val bar = at.current() ?: return null
    if (bar.type != TokenType.PIPE) return null
    val src = habitSource(at)
    val armAt = at.position + 1
    val arm = if (src.tokens.getOrNull(armAt)?.line == bar.line && !src.isEnd(armAt)) src.text(armAt, src.lineEnd(armAt)) else "pattern -> result"
    return Habit(
        "A match arm has no leading `|`: it starts with its pattern",
        listOf("write `$arm`; `|` only joins alternatives in one arm: `Red | Green -> …`"),
        bar, fix = "",
    )
}

/**
 * `if c { a } else { b }`: C's, Rust's and Go's braces around an `if`'s branches, the `if` at
 * [ifAt] and its condition starting at [condAt]. Null unless the line has a `{` and no `then`.
 */
internal fun ParseSession.ifWithBraces(ifAt: TokenStream, condAt: TokenStream): Habit? {
    if (currentSource == null) return null
    val src = habitSource(condAt)
    val t = src.tokens
    val ifIdx = ifAt.position
    val lineEnd = src.lineEnd(ifIdx)
    if ((ifIdx..lineEnd).any { t[it].type == TokenType.THEN }) return null
    // The branch's braces: a `{ … }` at the top of the line followed by `else` (or ending it) and
    // holding no field (`x = …`), which a call's argument braces would.
    var open = -1
    var close = -1
    var depth = 0
    var k = condAt.position
    while (k <= lineEnd) {
        when (t[k].type) {
            TokenType.LPAREN, TokenType.LBRACKET -> depth++
            TokenType.RPAREN, TokenType.RBRACKET -> depth--
            TokenType.LBRACE -> if (depth == 0 && k > condAt.position) {
                val c = src.matching(k)
                if (c < 0) return null
                val after = t.getOrNull(c + 1)
                val ends = after == null || after.type == TokenType.ELSE || after.type == TokenType.NEWLINE ||
                    after.type == TokenType.EOF || after.type == TokenType.COMMENT
                val fields = (k + 1 until c).any { t[it].type == TokenType.ASSIGN }
                if (ends && !fields && c > k + 1) { open = k; close = c; break }
                k = c
            }
            else -> {}
        }
        k++
    }
    if (open < 0) return null
    var cond = src.text(condAt.position, open - 1).trim()
    if (cond.startsWith("(") && cond.endsWith(")") && src.matching(condAt.position) == open - 1) cond = cond.substring(1, cond.length - 1).trim()
    fun body(o: Int, c: Int) = if (c > o + 1) src.text(src.next(o), (c - 1 downTo o + 1).first { !src.isTrivia(it) }) else "…"
    val thenText = body(open, close).takeIf { '\n' !in it } ?: "…"
    val elseAt = src.next(close)
    val elseText = if (t[elseAt].type == TokenType.ELSE && t[src.next(elseAt)].type == TokenType.LBRACE) {
        val o = src.next(elseAt)
        val c = src.matching(o)
        if (c > 0) body(o, c).takeIf { '\n' !in it } ?: "…" else "…"
    } else "…"
    return Habit(
        "An `if` takes no braces: write `if … then … else …`",
        listOf("write `if $cond then $thenText else $elseText`; both branches are expressions, and `else` is required"),
        t[open],
    )
}

/**
 * What another language put where a record wanted a field name, at [at]: a quoted key
 * (`{ "a": 1 }`, a dictionary), or a value with no name (`add { 1, 2 }`, `map { { x } -> … }`).
 */
internal fun ParseSession.recordEntryHabit(at: TokenStream): Habit? {
    if (currentSource == null) return null
    val src = habitSource(at)
    val t = src.tokens
    val i = at.position
    val cur = t.getOrNull(i) ?: return null
    // The `{` this entry is in.
    var depth = 0
    var open = -1
    for (k in i - 1 downTo 0) {
        when (t[k].type) {
            TokenType.RBRACE, TokenType.RPAREN, TokenType.RBRACKET -> depth++
            TokenType.LBRACE, TokenType.LPAREN, TokenType.LBRACKET -> if (depth == 0) { open = k; break } else depth--
            else -> {}
        }
    }
    if (open < 0 || t[open].type != TokenType.LBRACE) return null
    val close = src.matching(open)
    if (close < 0) return null
    val parts = src.commaParts(open + 1, close)
    if (cur.type == TokenType.STRING && t.getOrNull(src.next(i))?.type.let { it == TokenType.COLON || it == TokenType.ASSIGN }) {
        // `{ "a": 1, "b": 2 }`: a dictionary.
        val pairs = parts.mapNotNull { r ->
            val sep = r.firstOrNull { t[it].type == TokenType.COLON || t[it].type == TokenType.ASSIGN } ?: return@mapNotNull null
            if (sep == r.first || sep == r.last) null else src.text(r.first, sep - 1).trim() to src.text(sep + 1, r.last).trim()
        }
        val entries = pairs.joinToString(", ") { (k, v) -> "{ k = $k, v = $v }" }
        val record = pairs.joinToString(", ", "{ ", " }") { (k, v) -> "${k.trim('"')} = $v" }
        return Habit(
            "A record's field names are not quoted: `${pairs.firstOrNull()?.first?.trim('"') ?: "a"} = …`",
            listOf(
                "for a record, write `$record`",
                "for a map from keys to values, `map::of { of = [$entries] }` (`use std::collections::map`)",
            ),
            cur,
        )
    }
    // Only a value where a name goes: `{ 1, 2 }`, `{ { x } -> … }`, `{ [1] }` — not a name left out (`{ = x }`, `{ , }`).
    if (cur.type !in setOf(TokenType.INTEGER, TokenType.NAT, TokenType.FLOAT, TokenType.FRACTION, TokenType.STRING,
            TokenType.BOOLEAN, TokenType.LBRACE, TokenType.LBRACKET)) return null
    // `add { 1, 2 }`, `xs.map { { x } -> x + 1 }`: values with no names.
    val calleeEnd = (open - 1).takeIf { it >= 0 && t[it].line == t[open].line && t[it].type == TokenType.IDENTIFIER } ?: return null
    var calleeStart = calleeEnd
    while (calleeStart >= 2 && t[calleeStart - 1].type == TokenType.DOT) calleeStart = (calleeStart - 2).let { k ->
        if (t[k].type == TokenType.RBRACKET || t[k].type == TokenType.RPAREN || t[k].type == TokenType.RBRACE) {
            var d = 0; var m = k
            while (m >= 0) { if (t[m].type in setOf(TokenType.RBRACKET, TokenType.RPAREN, TokenType.RBRACE)) d++ else if (t[m].type in setOf(TokenType.LBRACKET, TokenType.LPAREN, TokenType.LBRACE)) { d--; if (d == 0) break }; m-- }
            maxOf(m, 0)
        } else k
    }
    val callee = src.text(calleeStart, calleeEnd)
    val args = parts.map { src.partText(it) }
    val names = if (calleeStart == calleeEnd) src.paramsOf(callee) else null
    val call = "$callee ${namedArgs(args, names)}"
    return Habit(
        "Each argument is passed by name: `$callee { name = value }`",
        listOfNotNull(
            "write `$call`",
            if ("<name>" in call) "`<name>` stands for the name `${t[calleeEnd].text}` gives ${if (args.size > 1) "each parameter" else "its parameter"}" else null,
        ),
        cur, fix = if ("<name>" in call) null else namedArgs(args, names),
        fixFirst = t[open], fixLast = t[close],
        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0118_NAMED_ARGS_REQUIRED,
    )
}

/** The tokens and source of the stream [at], to read habits from. */
internal fun ParseSession.habitSource(at: TokenStream) = HabitSource(at.buffer.array, currentSource ?: "")

/**
 * Another language's statement or expression on the line of [funcExpr], up to the stream [at]
 * (`class Point {`, `var x = 1`, `throw new Error(…)`, `f"…"`): the error to throw, or null.
 */
internal fun ParseSession.statementHabitAt(funcExpr: ParsedExpr, at: TokenStream): ParseException? {
    if (currentSource == null) return null
    val src = habitSource(at)
    val here = at.position
    val first = src.indexAt(funcExpr.loc.startLine, funcExpr.loc.startCol).takeIf { it in 0 until here } ?: return null
    return src.habitAt(src.lineStart(first), here)?.toException(currentSource, currentFile)
}

/**
 * [funcExpr] called another language's way, the stream [at] at its `(` ([parens]) or at the first
 * of its arguments written after it (`f 1 2`): thrown as the call Mezze writes.
 */
internal fun ParseSession.throwCallHabit(funcExpr: ParsedExpr, at: TokenStream, parens: Boolean): Nothing {
    statementHabitAt(funcExpr, at)?.let { throw it }
    val src = habitSource(at)
    val tokens = src.tokens
    val here = at.position
    val first = src.indexAt(funcExpr.loc.startLine, funcExpr.loc.startCol).takeIf { it in 0 until here } ?: (here - 1).coerceAtLeast(0)
    val callee = if (currentSource != null) src.text(first, here - 1) else when (funcExpr) {
        is ParsedIdentifier -> funcExpr.localName
        is ParsedVariantConstruct -> funcExpr.constructor
        else -> "f"
    }
    val args: List<String>
    val last: Int
    if (parens) {
        val close = src.matching(here)
        last = if (close > 0) close else here
        args = if (close > 0 && currentSource != null) src.commaParts(here + 1, close).map { src.partText(it) } else emptyList()
    } else {
        // The values written one after another on the line: `add 1 2`, `println "hi"`.
        var k = here
        val simple = setOf(TokenType.IDENTIFIER, TokenType.INTEGER, TokenType.NAT, TokenType.FLOAT, TokenType.FRACTION,
            TokenType.STRING, TokenType.BOOLEAN)
        while (k + 1 < tokens.size && tokens[k + 1].type in simple && tokens[k + 1].line == tokens[here].line) k++
        last = k
        args = (here..k).map { if (currentSource != null) src.text(it, it) else tokens[it].text }
    }
    throw src.callHabit(callee, args, tokens[here], tokens[last], tokens[first], parens).toException(currentSource, currentFile)
}

    // @ placeholder for pipe operator - creates ParsedPipePlaceholder AST node
internal val ParseSession.atPlaceholderExpression: Parser<ParsedExpr>
    get() = { stream ->
        val atToken = stream.current()
        val file = currentFile ?: "<unknown>"
        val token = tok(TokenType.AT)(stream)
        when (token) {
            is ParseResult.Success -> {
                val loc = atToken?.let { tokenLoc(it, file) } ?: tokenLoc(token.value, file)
                ParseResult.Success(
                    ParsedPipePlaceholder(loc = loc),
                    token.remaining
                )
            }
            is ParseResult.Failure -> token
        }
    }

internal val ParseSession.identifierExpression: Parser<ParsedExpr>
    get() = { stream ->
        val first = identifierParser(stream)
        when (first) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val startToken = first.value
                val segments = mutableListOf(first.value.text)
                var currentStream = first.remaining
                var failed: ParseResult.Failure? = null

                while (failed == null) {
                    val doubleColon = tok(TokenType.DOUBLE_COLON)(currentStream)
                    if (doubleColon is ParseResult.Success) {
                        val next = identifierParser(doubleColon.remaining)
                        when (next) {
                            is ParseResult.Success -> {
                                segments.add(next.value.text)
                                currentStream = next.remaining
                            }
                            is ParseResult.Failure -> failed = next
                        }
                    } else {
                        break
                    }
                }

                if (failed != null) {
                    failed
                } else {
                    val localName = segments.last()
                    val isQualified = segments.size > 1

                    // Only for simple names (not qualified names with ::)
                    if (!isQualified && localName.firstOrNull()?.isUpperCase() == true) {
                        val loc = tokenLoc(startToken, file)
                        ParseResult.Success(
                            ParsedVariantConstruct(constructor = localName, value = null, loc = loc),
                            currentStream
                        )
                    } else {
                        val qualifier = if (isQualified) {
                            ParsedModulePath(segments.dropLast(1))
                        } else {
                            null
                        }
                        val lastToken = if (segments.size > 1) {
                            // The last identifier token in the stream (already consumed)
                            stream.tokens.getOrNull(currentStream.position - 1) ?: startToken
                        } else {
                            startToken
                        }
                        val loc = if (isQualified) spanLoc(startToken, lastToken, file) else tokenLoc(startToken, file)
                        val name = ParsedIdentifier(localName = localName, qualifier = qualifier, loc = loc)
                        macroCallAfter(name, currentStream) ?: ParseResult.Success(name, currentStream)
                    }
                }
            }
            is ParseResult.Failure -> first
        }
    }

internal val ParseSession.literalExpression: Parser<ParsedExpr>
    get() = { stream ->
        val token = stream.current()
        val file = currentFile ?: "<unknown>"
        when (token?.type) {
            TokenType.INTEGER -> {
                val loc = tokenLoc(token, file)
                val value = token.text.toLongOrNull()
                if (value == null) {
                    // Fatal: the token IS an integer, it's just out of range — no
                    // other alternative would parse it, so short-circuit the
                    // alternation with this targeted message instead of letting a
                    // shallower "Expected an expression" win.
                    ParseResult.Failure(
                        "Integer literal '${token.text}' is out of range for a 64-bit integer (max 9223372036854775807).",
                        stream.getSourcePosition(), stream.getSourceLine(), stream.getSourceColumn(),
                        isFatal = true,
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0125_INTEGER_LITERAL_OUT_OF_RANGE,
                    )
                } else {
                    ParseResult.Success(ParsedIntLit(value, loc), stream.advance())
                }
            }
            TokenType.NAT -> {
                val loc = tokenLoc(token, file)
                val value = token.text.toLongOrNull()
                if (value == null) {
                    ParseResult.Failure(
                        "Natural-number literal '${token.text}n' is out of range for a 64-bit integer (max 9223372036854775807).",
                        stream.getSourcePosition(), stream.getSourceLine(), stream.getSourceColumn(),
                        isFatal = true,
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0125_INTEGER_LITERAL_OUT_OF_RANGE,
                    )
                } else {
                    ParseResult.Success(ParsedNatLit(value, loc), stream.advance())
                }
            }
            TokenType.FLOAT -> {
                val loc = tokenLoc(token, file)
                ParseResult.Success(
                    ParsedFloatLit(token.text.toDouble(), loc),
                    stream.advance()
                )
            }
            TokenType.FRACTION -> {
                val parts = token.text.split("//")
                if (parts.size == 2) {
                    val loc = tokenLoc(token, file)
                    ParseResult.Success(
                        ParsedFracLit(parts[0].toLong(), parts[1].toLong(), loc),
                        stream.advance()
                    )
                } else {
                    stream.failure("Invalid fraction literal '${token.text}'. Expected format: numerator//denominator (e.g., 3//4)")
                }
            }
            TokenType.STRING -> {
                val stringContent = token.text.removeSurrounding("\"")
                val loc = tokenLoc(token, file)

                if (hasUnescapedInterpolation(stringContent)) {
                    parseParsedInterpolatedString(stringContent, stream.advance(), loc, token.position + 1)
                } else {
                    val processedContent = processEscapeSequences(stringContent)
                    ParseResult.Success(
                        ParsedStringLit(listOf(ParsedStringPart.Literal(processedContent)), loc),
                        stream.advance()
                    )
                }
            }
            else -> stream.gotFailure("Expected a literal (number, string, or boolean), but got ")
        }
    }

internal val ParseSession.parenExpression: Parser<ParsedExpr>
    get() = { stream ->
        val current = stream.current()
        val next = stream.peek(1)
        if (current?.type == TokenType.LPAREN && next?.type == TokenType.RPAREN) {
            // User wrote () - this is a common mistake from other languages
            val afterParen = stream.advance(2)
            val afterArrow = afterParen.current()
            if (afterArrow?.type == TokenType.ARROW) {
                // User wrote () -> ... which looks like a lambda
                stream.failure(
                    "A lambda's parameters go in braces: `{} -> …`, not `() -> …`",
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0108_EMPTY_PARENTHESES,
                    hints = listOf("write `{} -> …` with no parameters, or `{ x, y } -> …` with them"),
                )
            } else {
                stream.failure(
                    "Mezze has no `()`: the empty value is the empty record, `{}`",
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0108_EMPTY_PARENTHESES,
                    hints = listOf("write `{}`; a function of no parameters is `{} -> …`"),
                )
            }
        } else {
            when (val lparen = tok(TokenType.LPAREN)(stream)) {
                is ParseResult.Failure -> lparen
                is ParseResult.Success -> {
                    val file = currentFile ?: "<unknown>"
                    when (val innerResult = expression(lparen.remaining)) {
                        is ParseResult.Failure -> innerResult
                        is ParseResult.Success -> {
                            when (val rparen = tok(TokenType.RPAREN)(innerResult.remaining)) {
                                is ParseResult.Failure ->
                                    tupleLiteral(innerResult.remaining, currentSource, currentFile)?.let { throw it } ?: rparen
                                is ParseResult.Success -> {
                                    val loc = spanLoc(lparen.value, rparen.value, file)
                                    ParseResult.Success(
                                        ParsedParens(
                                            expr = innerResult.value,
                                            loc = loc
                                        ),
                                        rparen.remaining
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }


internal fun ParseSession.desugarBinaryOperatorParsed(
    operator: String,
    left: ParsedExpr,
    right: ParsedExpr,
    loc: Loc
): ParsedExpr {
    return ParsedBinaryOp(OperatorMapping.parse(operator), left, right, loc)
}

internal fun ParseSession.parseParsedInterpolatedString(
    content: String,
    remaining: TokenStream,
    loc: Loc,
    /** Where [content]'s first character is in the file: what an error inside an interpolation is placed by. */
    contentStart: Int = -1,
): ParseResult<ParsedExpr> {
    val parts = mutableListOf<ParsedStringPart>()
    var i = 0
    val sb = StringBuilder()

    // Track the source coordinates of content[i] as we walk. `loc` points at
    // the opening `"` of the string literal in the file; content[0] is one
    // character after the opening quote, so contentLine/Col start at
    // (loc.startLine, loc.startCol + 1). When we cross a literal newline in
    // `content` we increment the line and reset the column. This lets us
    // hand interpolated sub-expressions the right (line, column) so their
    // tokens (and downstream errors) report file-coordinates instead of
    // `1:1` relative to the slice. Fixes the "wrong location" half of #206.
    var contentLine = loc.startLine
    var contentCol = loc.startCol + 1

    while (i < content.length) {
        if (i + 1 < content.length && content[i] == '$' && content[i + 1] == '(') {
            if (sb.isNotEmpty()) {
                parts.add(ParsedStringPart.Literal(processEscapeSequences(sb.toString())))
                sb.clear()
            }
            var depth = 1
            var j = i + 2
            while (j < content.length && depth > 0) {
                if (content[j] == '(') depth++
                if (content[j] == ')') depth--
                j++
            }
            val exprText = content.substring(i + 2, j - 1)
            // letting the empty token stream hit some random "expected X"
            // deep in the expression parser (which surfaces confusing
            // messages like "Expected 'perform' but got end of file").
            if (exprText.isBlank()) {
                // At the `$(`, in the string, as any error inside an interpolation is.
                return ParseResult.Failure(
                    "Empty interpolation \$(): nothing between the parens. " +
                    "Did you mean to put an expression there, or write \\\$() to escape the dollar sign?",
                    if (contentStart >= 0) contentStart + i else remaining.getSourcePosition(),
                    contentLine,
                    contentCol,
                    isFatal = true,
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0110_EMPTY_INTERPOLATION
                )
            }
            // The expression text starts at content[i + 2] (after `$(`), so
            // its source-position is (contentLine, contentCol + 2).
            val exprStartLine = contentLine
            val exprStartCol = contentCol + 2
            // Parse the expression inside $(...). Narrowly catch only the
            // exceptions the inner Lexer/parser can actually raise; broader
            // catches mask real bugs (NPE etc.) as parser errors (#209).
            // Tokens at their place in the file, so an error inside points there, not at the string.
            val base = if (contentStart >= 0) contentStart + i + 2 else -1
            val exprResult: ParseResult<ParsedExpr> = try {
                val lexed = Lexer(exprText, startLine = exprStartLine, startColumn = exprStartCol).tokenize()
                val tokens = if (base < 0) lexed else lexed.map { it.copy(position = it.position + base) }
                val bad = tokens.firstOrNull { it.type == TokenType.ERROR }
                if (bad != null) {
                    // A string escape written inside `$( … )`: that is code, where `\n` means nothing.
                    val (message, hints) = if (bad.text.startsWith("\\")) {
                        "`\\` is a string escape, and `\$( … )` holds code, where it means nothing" to listOf(
                            "put the escape outside the interpolation: `\"\$(a)\\n\"`; the expression inside `\$( … )` follows the rules of `( … )` in code",
                        )
                    } else unexpectedCharacter(bad.text)
                    ParseResult.Failure(
                        message = message,
                        position = if (base < 0) remaining.getSourcePosition() else bad.position,
                        line = bad.line,
                        column = bad.column,
                        isFatal = true,
                        code = if (bad.text.startsWith("Unterminated string")) com.mezze.language.parsedast.diagnostics.ErrorCode.P0001_UNTERMINATED_STRING
                            else com.mezze.language.parsedast.diagnostics.ErrorCode.P0002_UNEXPECTED_CHARACTER,
                        hints = hints,
                    )
                } else expression(TokenStream(tokens))
            } catch (e: com.mezze.language.parser.internal.LexerException) {
                // Lexer error inside the slice — surface the real reason and
                // point at the start of the interpolation in the file.
                ParseResult.Failure(
                    message = "in string interpolation: ${e.message ?: "lexer error"}",
                    position = if (base < 0) remaining.getSourcePosition() else base,
                    line = exprStartLine,
                    column = exprStartCol,
                    isFatal = true,
                )
            }
            when (exprResult) {
                is ParseResult.Success -> {
                    // An interpolation holds ONE expression. Tokens after it were silently dropped — `$(1 2)`
                    // read as `$(1)` — so code the reader can see did nothing.
                    var k = 0
                    while (exprResult.remaining.peek(k)?.type == TokenType.NEWLINE) k++
                    val extra = exprResult.remaining.peek(k)
                    if (extra != null && extra.type != TokenType.EOF) {
                        return ParseResult.Failure(
                            message = "in string interpolation: unexpected `${extra.text}` after the expression — `\$( … )` holds one expression",
                            position = extra.position,
                            line = extra.line,
                            column = extra.column,
                            isFatal = true,
                            hints = listOf("to show two values, write two interpolations: `\$(a) \$(b)`"),
                        )
                    }
                    parts.add(ParsedStringPart.Interpolation(exprResult.value))
                }
                is ParseResult.Failure -> {
                    // The failure inside, where it is: its tokens carry file coordinates. Fatal, so
                    // no other reading of the code around the string replaces it (#209).
                    return ParseResult.Failure(
                        message = if ("string interpolation" in exprResult.message) exprResult.message
                            else "in string interpolation: ${exprResult.message}",
                        position = exprResult.position,
                        line = exprResult.line,
                        column = exprResult.column,
                        isFatal = true,
                        code = exprResult.code,
                        hints = exprResult.hints,
                    )
                }
            }
            for (k in i until j) {
                if (content[k] == '\n') { contentLine++; contentCol = 1 } else contentCol++
            }
            i = j
        } else if (content[i] == '\\' && i + 1 < content.length && content[i + 1] == '$') {
            sb.append('$')
            contentCol += 2
            i += 2
        } else {
            val ch = content[i]
            sb.append(ch)
            if (ch == '\n') { contentLine++; contentCol = 1 } else contentCol++
            i++
        }
    }
    if (sb.isNotEmpty()) {
        parts.add(ParsedStringPart.Literal(processEscapeSequences(sb.toString())))
    }

    return ParseResult.Success(ParsedStringLit(parts, loc), remaining)
}

// Helper function for keyword parsing
internal fun ParseSession.keyword(word: String, type: TokenType): Parser<Token> =
    Parsers.token({ it.type == type && it.text == word }, word)
