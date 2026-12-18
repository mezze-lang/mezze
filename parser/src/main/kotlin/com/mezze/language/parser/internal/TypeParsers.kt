package com.mezze.language.parser.internal

import com.mezze.language.parsedast.*
import com.mezze.language.parser.*

import com.mezze.language.parser.internal.lib.*
// Helper data class for effect row parsing result
private data class EffectRowParseResult(
    val effects: List<String>,
    val effectAnnotations: List<ParsedEffectAnnotation>,
    val isPolymorphic: Boolean,
    val isPerformed: Boolean,
    val stream: TokenStream
)

/**
 * Error message for `{it: 'm 'a}` — the user is applying a type variable to
 * another type. The lexer marks `'a` as IDENTIFIER, so the record parser
 * mistakes it for a missing-annotation case; surfacing this explicitly
 * points at the real problem.
 */
private fun typeVarJuxtaposedMessage(fieldName: String): String =
    "Type variable '$fieldName' cannot be applied to another type. " +
    "Type variables in Mezze can only stand alone — they cannot act as type constructors. " +
    "If you want to parameterize over a wrapper type, declare the relationship in the impl head: " +
    "`impl Foo for Result 'a 'e where { ... }` not `{it: 'm 'a}`."

/**
 * Build a fix-it hint for `{p} -> Ret <Eff> with C` rewriting the user's
 * own signature to the canonical `{p} with C -> Ret <Eff>` form. Returns a
 * list of hint lines suitable for `ParseResult.Failure.hints`.
 *
 * Slices the source between the relevant tokens; falls back to a generic
 * example if the source isn't available (e.g. tests that construct
 * TokenStreams directly).
 */
private fun buildWithAfterArrowFix(
    source: String?,
    paramStart: Token,
    arrowToken: Token,
    withToken: Token,
    tokensAfterWith: TokenStream,
): List<String> {
    // Generic fallback when we can't slice the original source.
    val generic = listOf(
        "move the 'with' clause to before the '->', e.g.:",
        "    { x: 'a, y: 'a } with NumAdd 'a -> 'a <Log>",
        "not:",
        "    { x: 'a, y: 'a } -> 'a <Log> with NumAdd 'a",
    )
    if (source == null) return generic

    // Slurp tokens for the with-clause: from `with` until we hit a terminator
    // (`=` for let-assignment, EOF, `,` at top level, `}`/`)` for nested
    // contexts). End offset = the start of the terminator token, or end of
    // source if no terminator found.
    var idx = tokensAfterWith.position
    val tokens = tokensAfterWith.tokens
    var endOffset = source.length
    while (idx < tokens.size) {
        val t = tokens[idx]
        when (t.type) {
            TokenType.ASSIGN, TokenType.RBRACE, TokenType.RPAREN, TokenType.COMMA -> {
                endOffset = t.position
                break
            }
            else -> idx++
        }
    }

    // Slice the original source. Bail to generic if any offsets are odd.
    return try {
        val paramSlice = source.substring(paramStart.position, arrowToken.position).trimEnd()
        val returnSlice = source.substring(arrowToken.position + 2, withToken.position).trim() // +2 to skip "->"
        val withSlice = source.substring(withToken.position, endOffset).trim()
        listOf(
            "rewrite as:",
            "    $paramSlice $withSlice -> $returnSlice",
        )
    } catch (_: StringIndexOutOfBoundsException) {
        generic
    }
}

// Record type entry parser (helper for record type annotations)
internal val ParseSession.recordTypeEntryParser: Parser<ParsedRecordTypeEntry>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val colon = tok(TokenType.COLON)((ident as ParseResult.Success).remaining)
                when (colon) {
                    is ParseResult.Success -> {
                        val typeAnnotation = typeAnnotationParser((colon as ParseResult.Success).remaining)
                        when (typeAnnotation) {
                            is ParseResult.Success -> {
                                val file = currentFile ?: "<unknown>"
                                val loc = spanLocTo(ident.value, typeAnnotation.remaining, file)
                                ParseResult.Success(
                                    ParsedRecordTypeEntry(ident.value.text, (typeAnnotation as ParseResult.Success).value, loc),
                                    typeAnnotation.remaining
                                )
                            }
                            is ParseResult.Failure -> typeAnnotation
                        }
                    }
                    is ParseResult.Failure -> {
                        val fieldName = ident.value.text
                        val nextToken = ident.remaining.current()
                        if (fieldName.startsWith("'")) {
                            ident.remaining.failure(
                                typeVarJuxtaposedMessage(fieldName),
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED
                            )
                        } else {
                            val message = when (nextToken?.type) {
                                TokenType.IDENTIFIER -> "Record type field '$fieldName' is missing a type annotation.\n" +
                                        "Expected format: { $fieldName: Type }"
                                TokenType.COMMA ->
                                    "Record type field '$fieldName' is missing a type annotation.\n" +
                                            "Expected format: { $fieldName: Type, ... }"
                                // `{ x = Int }`: a value's `=` where a type's `:` goes.
                                TokenType.ASSIGN ->
                                    "Record type field '$fieldName' is written `$fieldName: Type`: in a type, a field takes `:`, not `=` " +
                                            "(`=` gives a field its value in a record literal)"
                                else ->
                                    "Record type field '$fieldName' is missing a type annotation. " +
                                            "Expected ':' followed by a type, but got ${tokenGotDescription(nextToken)}"
                            }
                            ident.remaining.failure(
                                message,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0117_RECORD_FIELD_MISSING_TYPE
                            )
                        }
                    }
                }
            }
            is ParseResult.Failure -> ident
        }
    }

// Type annotation parser (main entry point)
internal val ParseSession.typeAnnotationParser: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        // Anti-hang backstop: one unit of work per type re-entry (P0132).
        parseTick(stream)
        // Depth guard (shared with expressions): nested `[[[…]]]` / `Map K V` /
        // function types re-enter here, so deep nesting can blow the stack. Fail
        // cleanly past the limit instead of crashing (fuzz-found).
        if (nestDepth >= ParseSession.MAX_NEST_DEPTH) {
            stream.failure(
                "Type is nested too deeply (over ${ParseSession.MAX_NEST_DEPTH} levels) — " +
                    "usually runaway or unbalanced brackets.",
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0131_NESTING_TOO_DEEP,
                hints = listOf("check for unbalanced `[`/`{`/`(`, or introduce a `type` alias")
            )
        } else {
            nestDepth++
            try { functionTypeAnnotation(stream) } finally { nestDepth-- }
        }
    }

// Function type annotation parser
internal val ParseSession.functionTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        var result: ParseResult<ParsedTypeAnnotation> = primaryTypeAnnotation(stream)

        while (result is ParseResult.Success) {
            parseTick(result.remaining)  // anti-hang: bounded work per iteration
            val startToken = stream.current() ?: break
            var currentStream = result.remaining

            val abilityConstraints = mutableListOf<ParsedFnAbilityConstraint>()
            val streamBeforeWith = skipNewlines(currentStream)
            if (streamBeforeWith.current()?.type == TokenType.WITH) {
                var abilityStream = skipNewlines(streamBeforeWith.advance())

                while (true) {
                    val abilityNameResult = parseQualifiedName(abilityStream)
                    if (abilityNameResult !is ParseResult.Success) break
                    val abilityName = abilityNameResult.value
                    val constraintStart = abilityStream.current() ?: break
                    abilityStream = skipNewlines(abilityNameResult.remaining)

                    val typeArgs = mutableListOf<ParsedTypeAnnotation>()
                    while (true) {
                        parseTick(abilityStream)  // anti-hang: bounded work per iteration
                        val typeResult = atomicTypeAnnotation(abilityStream)
                        when (typeResult) {
                            is ParseResult.Success -> {
                                typeArgs.add(typeResult.value)
                                abilityStream = skipNewlines(typeResult.remaining)
                                val nextToken = abilityStream.current()
                                if (nextToken?.type == TokenType.ARROW ||
                                    nextToken?.type == TokenType.COMMA ||
                                    nextToken?.type == TokenType.WITH ||
                                    nextToken?.type == TokenType.HAVING ||
                                    nextToken == null) {
                                    break
                                }
                            }
                            is ParseResult.Failure -> break
                        }
                    }

                    val associatedTypeBindings = mutableMapOf<String, ParsedTypeAnnotation>()
                    var havingError: ParseResult.Failure? = null
                    if (abilityStream.current()?.type == TokenType.HAVING) {
                        val havingToken = abilityStream.current()!!
                        abilityStream = skipNewlines(abilityStream.advance())
                        while (true) {
                            val typeVarResult = identifierParser(abilityStream)
                            if (typeVarResult !is ParseResult.Success) break
                            val typeVarName = typeVarResult.value.text
                            if (!typeVarName.startsWith("'")) {
                                val tok = typeVarResult.value
                                havingError = ParseResult.Failure(
                                    message = "'having' expects a type variable binding, not a concrete type.\n" +
                                        "Write: having 'elem = $typeVarName",
                                    position = tok.position,
                                    line = tok.line,
                                    column = tok.column,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0127_HAVING_NEEDS_BINDING,
                                    isFatal = true,
                                )
                                break
                            }
                            abilityStream = skipNewlines(typeVarResult.remaining)
                            if (abilityStream.current()?.type != TokenType.ASSIGN) {
                                val nextTok = abilityStream.current() ?: havingToken
                                havingError = ParseResult.Failure(
                                    message = "'having' requires a type binding: having $typeVarName = Type",
                                    position = nextTok.position,
                                    line = nextTok.line,
                                    column = nextTok.column,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0127_HAVING_NEEDS_BINDING,
                                    isFatal = true,
                                )
                                break
                            }
                            abilityStream = skipNewlines(abilityStream.advance())
                            val typeResult = atomicTypeAnnotation(abilityStream)
                            if (typeResult !is ParseResult.Success) break
                            associatedTypeBindings[typeVarName] = typeResult.value
                            abilityStream = skipNewlines(typeResult.remaining)
                            if (abilityStream.current()?.type == TokenType.COMMA) {
                                val afterComma = skipNewlines(abilityStream.advance())
                                val nextToken = afterComma.current()
                                if (nextToken?.type == TokenType.IDENTIFIER && nextToken.text.startsWith("'")) {
                                    abilityStream = afterComma
                                    continue
                                } else {
                                    break
                                }
                            } else {
                                break
                            }
                        }
                    }
                    if (havingError != null) {
                        result = havingError as ParseResult<ParsedTypeAnnotation>
                        break
                    }

                    val constraintLoc = spanLocTo(constraintStart, abilityStream, file)
                    abilityConstraints.add(ParsedFnAbilityConstraint(abilityName, typeArgs, associatedTypeBindings, constraintLoc))

                    if (abilityStream.current()?.type == TokenType.COMMA) {
                        abilityStream = skipNewlines(abilityStream.advance())
                    } else {
                        break
                    }
                }

                currentStream = abilityStream
            }

            if (result is ParseResult.Failure) break

            // Allow the return-arrow to sit on a following line: a wrapped
            // signature (`… : { … }\n  -> Ret`, #78) is newline-insensitive
            // between the parameter type, `->`, effect row, and return type.
            // A `->` on the next line unambiguously continues the function
            // type — nothing else legitimately follows a type across a bare
            // newline in this position.
            val streamBeforeArrow = skipNewlines(currentStream)
            val arrow = streamBeforeArrow.current()

            if (arrow?.type == TokenType.ARROW) {
                val arrowStream = streamBeforeArrow.advance()
                // Route the return-type recursion through the depth-guarded entry
                // (not functionTypeAnnotation directly) so a curried `{}->{}->…->T`
                // is bounded by MAX_NEST_DEPTH instead of recursing unguarded.
                val returnType = typeAnnotationParser(arrowStream)

                val paramType = (result as ParseResult.Success).value
                result = when (returnType) {
                    is ParseResult.Success -> {
                        val streamAfterReturn = skipNewlines(returnType.remaining)
                        val ltToken = streamAfterReturn.current()

                        // A function type has ONE trailing row. `{} -> {} -> Int <A> <B>`
                        // used to parse: the inner arrow took `<A>`, this one silently took
                        // `<B>` — an associativity the reader cannot see and the printer then
                        // emitted back as-is, unparenthesised and unreadable. When the return
                        // type is a function that already carries its own row, a second row
                        // here is only legal if that function was PARENTHESISED.
                        val returnedFn = returnType.value as? ParsedFunctionType
                        val lastOfReturn = returnType.remaining.peek(-1)
                        if (ltToken?.type == TokenType.LT && returnedFn?.effects != null &&
                            lastOfReturn?.type != TokenType.RPAREN
                        ) {
                            result = ParseResult.Failure(
                                message = "A function type has one effect row; this is a second one with " +
                                    "no arrow of its own. Parenthesise the returned function: " +
                                    "`-> (… -> T <A>) <B>`.",
                                position = ltToken.position,
                                line = ltToken.line,
                                column = ltToken.column,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0133_TWO_EFFECT_ROWS,
                                isFatal = true,
                            )
                            break
                        }
                        val written = effectRowAt(streamAfterReturn, returnType.remaining)
                        written.failure?.let { result = it }
                        val effectRowResult = written.row

                        if (result is ParseResult.Failure) {
                            result
                        } else {

                        // `with` after the return type is rejected — constraints must
                        // come BEFORE the arrow. Catching this here gives a precise
                        // loc pointing at the misplaced `with` and a fix-it that
                        // rewrites the user's actual signature. Pre-arrow form is the
                        // canonical position; see #35.
                        val streamAfterWith = effectRowResult.stream
                        val streamBeforeWithAfter = skipNewlines(effectRowResult.stream)
                        val postArrowWithToken =
                            if (streamBeforeWithAfter.current()?.type == TokenType.WITH) {
                                streamBeforeWithAfter.current()
                            } else null

                        if (postArrowWithToken != null) {
                            val hint = buildWithAfterArrowFix(
                                source = currentSource,
                                paramStart = startToken,
                                arrowToken = arrow,
                                withToken = postArrowWithToken,
                                tokensAfterWith = streamBeforeWithAfter,
                            )
                            ParseResult.Failure(
                                message = "'with' clause must come BEFORE the arrow, not after the return type.",
                                position = postArrowWithToken.position,
                                line = postArrowWithToken.line,
                                column = postArrowWithToken.column,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0120_WITH_AFTER_ARROW,
                                isFatal = true,
                                hints = hint,
                            )
                        } else {
                            val effectRow = if (effectRowResult.effects.isNotEmpty() || effectRowResult.effectAnnotations.isNotEmpty() || effectRowResult.isPolymorphic || effectRowResult.isPerformed) {
                                ParsedEffectRow(
                                    effects = effectRowResult.effects,
                                    effectAnnotations = effectRowResult.effectAnnotations,
                                    isPolymorphic = effectRowResult.isPolymorphic,
                                    isPerformed = effectRowResult.isPerformed,
                                    loc = spanLocTo(startToken, streamAfterWith, file)
                                )
                            } else null

                            val fnLoc = spanLocTo(startToken, streamAfterWith, file)
                            ParseResult.Success(
                                ParsedFunctionType(paramType, returnType.value, effectRow, abilityConstraints, fnLoc),
                                streamAfterWith
                            )
                        }
                    } // else (result is not Failure)
                    }
                    is ParseResult.Failure -> {
                        // Normally a return-type parse failure means the `->` wasn't
                        // ours (it belongs to an enclosing lambda/match) — swallow it
                        // and keep the param type. But a DEFINITIVE limit failure
                        // (nesting too deep / work budget) must propagate: otherwise a
                        // runaway `{}->{}->…->T` gets silently truncated with no error
                        // and a huge type flows on to the typechecker.
                        if (returnType.code == com.mezze.language.parsedast.diagnostics.ErrorCode.P0131_NESTING_TOO_DEEP ||
                            returnType.code == com.mezze.language.parsedast.diagnostics.ErrorCode.P0132_PARSER_LIMIT_EXCEEDED) {
                            result = returnType
                        }
                        break
                    }
                }
            } else {
                break
            }
        }

        result
    }

// Seq type annotation parser
internal val ParseSession.seqTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val lbracket = tok(TokenType.LBRACKET)(stream)
        when (lbracket) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbracket.remaining)
                val elementType = typeAnnotationParser(stream1)
                when (elementType) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(elementType.remaining)
                        val rbracket = tok(TokenType.RBRACKET)(stream2)
                        when (rbracket) {
                            is ParseResult.Success -> {
                                val loc = spanLoc(lbracket.value, rbracket.value, file)
                                ParseResult.Success(ParsedSeqType(elementType.value, loc), rbracket.remaining)
                            }
                            is ParseResult.Failure -> rbracket
                        }
                    }
                    is ParseResult.Failure -> elementType
                }
            }
            is ParseResult.Failure -> lbracket
        }
    }

/**
 * The kinds of type, tried in turn. When none starts at the token, that is said as such: the
 * alternation's own failure names the first kind it tried ("Expected '['"), which is one way a
 * type can start, not what was expected.
 */
private fun typeAlternatives(vararg kinds: Parser<ParsedTypeAnnotation>): Parser<ParsedTypeAnnotation> {
    val alternatives = Parsers.oneOf(*kinds)
    return { stream ->
        when (val r = alternatives(stream)) {
            is ParseResult.Failure ->
                if (!r.isFatal && r.code == com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED &&
                    r.position == stream.getSourcePosition()
                ) fieldValueForType(stream) ?: stream.gotFailure("Expected a type, but got ") else r
            else -> r
        }
    }
}

/**
 * `{ a: 1 }` where a type was wanted, the stream [at] at the `1`: a record LITERAL's field written
 * with `:` (a call's arguments, `add { a: 1 }`, read as a lambda's typed parameters). Said at the
 * `:`, as deep as the `1` so it outranks the readings that failed sooner.
 */
private fun fieldValueForType(at: TokenStream): ParseResult.Failure? {
    val v = at.current() ?: return null
    if (v.type !in setOf(TokenType.INTEGER, TokenType.NAT, TokenType.FLOAT, TokenType.FRACTION, TokenType.STRING, TokenType.BOOLEAN)) return null
    val colon = at.peek(-1)?.takeIf { it.type == TokenType.COLON } ?: return null
    val name = at.peek(-2)?.takeIf { it.type == TokenType.IDENTIFIER } ?: return null
    return ParseResult.Failure(
        "Record fields bind with `=`, not `:`: write `${name.text} = ${v.text}`",
        v.position, colon.line, colon.column,
        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0129_RECORD_FIELD_USES_EQUALS,
        hints = listOf("`${name.text}: Int` gives a type, in a type; a value is given with `=`: `{ ${name.text} = ${v.text} }`"),
        fixHints = listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(
            com.mezze.language.parsedast.Loc("<unknown>", colon.line, colon.column, colon.line, colon.column), " =",
            "write `${name.text} = ${v.text}`")),
    )
}

// Primary type annotation parser
internal val ParseSession.primaryTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        memo(0) {
            typeAlternatives(
                seqTypeAnnotation,
                parenTypeAnnotation,
                recordTypeAnnotationParser,
                variantTypeAnnotationParser,
                typeApplicationAnnotation,
                identifierTypeAnnotation
            )
        }(stream)
    }

internal val ParseSession.atomicTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        memo(1) {
            typeAlternatives(
                seqTypeAnnotation,
                parenTypeAnnotation,
                recordTypeAnnotationParser,
                identifierTypeAnnotation
            )
        }(stream)
    }

// Parenthesized type annotation parser
internal val ParseSession.parenTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val lparen = tok(TokenType.LPAREN)(stream)
        when (lparen) {
            is ParseResult.Success -> {
                val typeAnn = typeAnnotationParser(lparen.remaining)
                when (typeAnn) {
                    is ParseResult.Success -> {
                        val rparen = tok(TokenType.RPAREN)(typeAnn.remaining)
                        when (rparen) {
                            is ParseResult.Success -> ParseResult.Success(typeAnn.value, rparen.remaining)
                            is ParseResult.Failure -> rparen
                        }
                    }
                    is ParseResult.Failure -> typeAnn
                }
            }
            is ParseResult.Failure -> lparen
        }
    }

// Record type annotation parser
internal val ParseSession.recordTypeAnnotationParser: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val lbrace = tok(TokenType.LBRACE)(stream)
        when (lbrace) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbrace.remaining)
                val entries = sepEndByWithNewlines(
                    recordTypeEntryParser,
                    tok(TokenType.COMMA)
                )(stream1)

                when (entries) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(entries.remaining)

                        if (entries.value.isEmpty() && stream2.current()?.type == TokenType.IDENTIFIER) {
                            // `sepEndBy` tolerates matching nothing, so a field whose TYPE failed
                            // to parse arrives here indistinguishable from a field with no type at
                            // all — the stream is still sitting on the field name either way, and
                            // the entry parser's honest failure has been discarded.
                            //
                            // A following `:` settles it: the field does have an annotation, so
                            // "missing a type annotation" is simply false. Re-run the entry parser
                            // to recover the real reason, which it already reports correctly (see
                            // its `is ParseResult.Failure -> typeAnnotation` arm).
                            //
                            // `{ h: { run: Thunk <Tick> } }` used to blame the OUTER field `h` for
                            // lacking an annotation it plainly has; the cause is `<Tick>` in a
                            // field with no arrow to own the row, which the same construct reports
                            // honestly when the record is written as a named alias.
                            val hasColon = stream2.advance().current()?.type == TokenType.COLON
                            // `{ x = Int }`: the entry parser says why (a value's `=` where a type's `:` goes).
                            val hasAssign = stream2.advance().current()?.type == TokenType.ASSIGN
                            val innerFailure = if (hasColon || hasAssign) {
                                recordTypeEntryParser(stream2) as? ParseResult.Failure
                            } else {
                                null
                            }
                            innerFailure ?: run {
                                val fieldName = stream2.current()?.text ?: "field"
                                val message = "Record type field '$fieldName' is missing a type annotation.\n" +
                                        "Expected format: { $fieldName: Type }"
                                stream2.failure(
                                    message,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0117_RECORD_FIELD_MISSING_TYPE
                                )
                            }
                        } else {
                            val afterComma = if (stream2.current()?.type == TokenType.COMMA) {
                                skipNewlines(stream2.advance())
                            } else {
                                stream2
                            }

                            val isOpen = afterComma.current()?.type == TokenType.ELLIPSIS

                            val afterEllipsis = if (isOpen) afterComma.advance() else afterComma
                            // `...'r`: the other fields are a row with a name, the same row wherever the signature writes it.
                            val named = afterEllipsis.current()?.takeIf { isOpen && it.type == TokenType.IDENTIFIER && it.text.startsWith("'") }?.text
                            val stream3 = when {
                                named != null -> skipNewlines(afterEllipsis.advance())
                                isOpen -> skipNewlines(afterEllipsis)
                                else -> afterComma
                            }

                            val rbrace = tok(TokenType.RBRACE)(stream3)

                            when (rbrace) {
                                is ParseResult.Success -> {
                                    val loc = spanLoc(lbrace.value, rbrace.value, file)
                                    ParseResult.Success(ParsedRecordType(entries.value, isOpen, loc, named), rbrace.remaining)
                                }
                                is ParseResult.Failure -> {
                                    val currentToken = stream3.current()
                                    when (currentToken?.type) {
                                        TokenType.IDENTIFIER -> {
                                            val fieldName = currentToken.text
                                            if (fieldName.startsWith("'")) {
                                                stream3.failure(
                                                    typeVarJuxtaposedMessage(fieldName),
                                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED
                                                )
                                            } else {
                                                stream3.failure(
                                                    "Record type field '$fieldName' is missing a type annotation (expected `$fieldName: Type`)",
                                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0117_RECORD_FIELD_MISSING_TYPE
                                                )
                                            }
                                        }
                                        TokenType.COMMA -> stream3.failure("Unexpected comma in record type. Record type fields must have format: { field: Type }")
                                        // `{ x: Int y: Int }`: the type before took `y` as its argument; the `,` is missing.
                                        TokenType.COLON -> stream3.peek(-1)?.takeIf { it.type == TokenType.IDENTIFIER && !it.text.first().isUpperCase() && !it.text.startsWith("'") }?.let { field ->
                                            failAt(
                                                field, "Missing `,` before record type field '${field.text}'",
                                                com.mezze.language.parsedast.diagnostics.ErrorCode.P0101_EXPECTED_TOKEN,
                                                listOf("separate the fields with commas: `{ a: Int, ${field.text}: Int }`"),
                                            )
                                        } ?: recordTypeNotClosed(stream3, lbrace.value, entries.value)
                                        else -> recordTypeNotClosed(stream3, lbrace.value, entries.value)
                                    }
                                }
                            }
                        }
                    }
                    is ParseResult.Failure -> entries
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }

/**
 * A record type, opened at [open], that does not go on or end at [at] after its [entries]: what
 * could come next, after which field, and where the record started (a `}` left out further back
 * makes the record run on until something cannot be a field's type).
 */
private fun ParseSession.recordTypeNotClosed(at: TokenStream, open: Token, entries: List<ParsedRecordTypeEntry>): ParseResult.Failure {
    if (currentSource != null) habitSource(at).typeSyntax(at.position)?.let { return it.toFailure(currentFile) }
    val last = entries.lastOrNull()
    return if (last == null) at.gotFailure(
        "Expected a field (`name: Type`) or `}` in the record type, but got ",
        hints = listOf("a record type is written `{ name: Type, other: Type }`"),
    ) else at.gotFailure(
        "Expected `,` or `}` after the record type field `${last.name}`, but got ",
        hints = listOf(
            "fields are separated by commas: `{ ${last.name}: Type, other: Type }`",
            "the record type's `{` is at line ${open.line}, column ${open.column}",
        ),
    )
}

// Variant type annotation parser
internal val ParseSession.variantTypeAnnotationParser: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val pipe1 = tok(TokenType.PIPE)(stream)
        when (pipe1) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(pipe1.remaining)

                val constructors = mutableListOf<ParsedVariantTypeCtor>()
                var currentStream = stream1
                var error: ParseResult.Failure? = null

                while (currentStream.current()?.type == TokenType.IDENTIFIER && error == null) {
                    val constructorName = identifierParser(currentStream)
                    when (constructorName) {
                        is ParseResult.Success -> {
                            val stream2 = skipNewlines(constructorName.remaining)

                            if (stream2.current()?.type == TokenType.LBRACE) {
                                val recordType = recordTypeAnnotationParser(stream2)
                                when (recordType) {
                                    is ParseResult.Success -> {
                                        val ctorLoc = spanLocTo(constructorName.value, recordType.remaining, file)
                                        constructors.add(ParsedVariantTypeCtor(constructorName.value.text, recordType.value, ctorLoc))
                                        currentStream = skipNewlines(recordType.remaining)
                                    }
                                    is ParseResult.Failure -> {
                                        error = recordType
                                    }
                                }
                            } else {
                                val ctorLoc = tokenLoc(constructorName.value, file)
                                constructors.add(ParsedVariantTypeCtor(constructorName.value.text, null, ctorLoc))
                                currentStream = skipNewlines(stream2)
                            }

                            if (error == null) {
                                if (currentStream.current()?.type == TokenType.COMMA) {
                                    currentStream = skipNewlines(currentStream.advance())
                                } else {
                                    break
                                }
                            }
                        }
                        is ParseResult.Failure -> {
                            error = constructorName
                        }
                    }
                }

                if (error != null) {
                    error
                } else {
                    val isOpen = if (currentStream.current()?.type == TokenType.ELLIPSIS) {
                        currentStream = skipNewlines(currentStream.advance())
                        true
                    } else {
                        false
                    }

                    val pipe2 = tok(TokenType.PIPE)(currentStream)
                    when (pipe2) {
                        is ParseResult.Success -> {
                            val loc = spanLoc(pipe1.value, pipe2.value, file)
                            ParseResult.Success(ParsedVariantType(constructors, isOpen, loc), pipe2.remaining)
                        }
                        is ParseResult.Failure -> pipe2
                    }
                }
            }
            is ParseResult.Failure -> pipe1
        }
    }

internal val ParseSession.simpleTypeArgument: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        memo(2) {
            typeAlternatives(
                variantTypeAnnotationParser,
                seqTypeAnnotation,
                parenTypeAnnotation,
                recordTypeAnnotationParser,
                identifierTypeAnnotation
            )
        }(stream)
    }

// Type application annotation parser
internal val ParseSession.typeApplicationAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                var currentStream = ident.remaining
                val pathSegments = mutableListOf(ident.value.text)
                var lastToken = ident.value

                while (true) {
                    val doubleColon = tok(TokenType.DOUBLE_COLON)(currentStream)
                    if (doubleColon is ParseResult.Success) {
                        val nextIdent = identifierParser(doubleColon.remaining)
                        if (nextIdent is ParseResult.Success) {
                            pathSegments.add(nextIdent.value.text)
                            lastToken = nextIdent.value
                            currentStream = nextIdent.remaining
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }

                val isQualified = pathSegments.size > 1
                val typeName = pathSegments.last()
                val modulePath = if (isQualified) pathSegments.dropLast(1) else emptyList()

                if (typeName[0].isUpperCase()) {
                    val args = mutableListOf<ParsedTypeAnnotation>()

                    while (true) {
                        parseTick(currentStream)  // anti-hang: bounded work per iteration
                        val argResult = simpleTypeArgument(currentStream)
                        when (argResult) {
                            is ParseResult.Success -> {
                                args.add(argResult.value)
                                currentStream = argResult.remaining
                            }
                            is ParseResult.Failure -> break
                        }
                    }

                    val loc = spanLocTo(ident.value, currentStream, file)
                    if (isQualified) {
                        ParseResult.Success(ParsedQualifiedType(modulePath, typeName, args, loc), currentStream)
                    } else if (args.isNotEmpty()) {
                        ParseResult.Success(ParsedTypeApp(typeName, args, loc), currentStream)
                    } else {
                        ParseResult.Success(ParsedNamedType(typeName, tokenLoc(ident.value, file)), currentStream)
                    }
                } else {
                    ParseResult.Success(ParsedNamedType(typeName, tokenLoc(ident.value, file)), currentStream)
                }
            }
            is ParseResult.Failure -> ident
        }
    }

// Identifier type annotation parser
internal val ParseSession.identifierTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> ParseResult.Success(
                ParsedNamedType(ident.value.text, tokenLoc(ident.value, file)),
                ident.remaining
            )
            is ParseResult.Failure -> ident
        }
    }

/** The row written after a type, and the fault that writing is, if it is one. */
private class EffectRowAt(val row: EffectRowParseResult, val failure: ParseResult.Failure?)

/**
 * The effect row written at [streamAfterType] (`<Db, Log>`, `<...>`, `<*>`), or none: then the row is empty and the
 * stream stays at [fallback]. Read after a function type's return type, and after a name at a `let`'s annotation
 * (`let f : Handler <Db> = …`).
 */
private fun ParseSession.effectRowAt(streamAfterType: TokenStream, fallback: TokenStream): EffectRowAt {
    val file = currentFile ?: "<unknown>"
    var failure: ParseResult.Failure? = null
    val ltToken = streamAfterType.current()
    val row = if (ltToken?.type == TokenType.LT) {
        val afterLt = streamAfterType.advance()
        val gtToken = afterLt.current()

        if (gtToken?.type == TokenType.GT) {
            EffectRowParseResult(emptyList(), emptyList(), false, false, afterLt.advance())
        } else {
            val firstToken = skipNewlines(afterLt).current()
            if (firstToken?.type == TokenType.ELLIPSIS) {
                val afterEllipsis = skipNewlines(afterLt.advance())
                if (afterEllipsis.current()?.type == TokenType.GT) {
                    EffectRowParseResult(emptyList(), emptyList(), true, false, afterEllipsis.advance())
                } else if (afterEllipsis.current()?.type == TokenType.COMMA) {
                    // `<..., *>` — an open tail AND the handled-here marker,
                    // with no named effect between them. This is what the
                    // printer emits for a fully-handled body that still
                    // carries a row variable, so refusing it made an
                    // inferred type unwritable (BUG 34).
                    val afterComma = skipNewlines(afterEllipsis.advance())
                    val afterStar2 = skipNewlines(afterComma.advance())
                    if (afterComma.current()?.type == TokenType.STAR &&
                        afterStar2.current()?.type == TokenType.GT
                    ) {
                        EffectRowParseResult(emptyList(), emptyList(), true, true, afterStar2.advance())
                    } else {
                        EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
                    }
                } else {
                    EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
                }
            } else if (firstToken?.type == TokenType.STAR) {
                val afterStar = skipNewlines(afterLt.advance())
                if (afterStar.current()?.type == TokenType.GT) {
                    EffectRowParseResult(emptyList(), emptyList(), false, true, afterStar.advance())
                } else if (afterStar.current()?.type == TokenType.COMMA) {
                    // `<*, ...>` — the same row written backwards. `*` is
                    // always LAST, which is the order the printer uses.
                    val starTok = skipNewlines(afterLt).current()
                    failure = ParseResult.Failure(
                        message = "The `*` marker comes last in an effect row, after the " +
                            "names and after `...`. Write `<..., *>`.",
                        position = starTok?.position ?: 0,
                        line = starTok?.line ?: 0,
                        column = starTok?.column ?: 0,
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0137_EFFECT_ROW_MARKER_ORDER,
                        isFatal = true,
                    )
                    EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
                } else {
                    EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
                }
            } else {
                val simpleEffectNames = mutableListOf<String>()
                val effectAnnotations = mutableListOf<ParsedEffectAnnotation>()
                var current = skipNewlines(afterLt)
                var foundEllipsis = false
                var foundPerformed = false
                var effectHavingError: ParseResult.Failure? = null

                while (true) {
                    val effectNameResult = parseQualifiedName(current)
                    if (effectNameResult !is ParseResult.Success) break
                    val effectName = effectNameResult.value
                    val effectStart = current.current()
                    current = skipNewlines(effectNameResult.remaining)

                    if (current.current()?.type == TokenType.HAVING) {
                        val havingTok = current.current()!!
                        current = skipNewlines(current.advance())
                        val associatedTypes = mutableMapOf<String, ParsedTypeAnnotation>()

                        while (true) {
                            val typeVarResult = identifierParser(current)
                            if (typeVarResult !is ParseResult.Success) break
                            val typeVarName = typeVarResult.value.text
                            if (!typeVarName.startsWith("'")) {
                                val tok = typeVarResult.value
                                effectHavingError = ParseResult.Failure(
                                    message = "'having' expects a type variable binding, not a concrete type.\n" +
                                        "Write: having 'elem = $typeVarName",
                                    position = tok.position,
                                    line = tok.line,
                                    column = tok.column,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0127_HAVING_NEEDS_BINDING,
                                    isFatal = true,
                                )
                                break
                            }
                            current = skipNewlines(typeVarResult.remaining)
                            if (current.current()?.type != TokenType.ASSIGN) {
                                val nextTok = current.current() ?: havingTok
                                effectHavingError = ParseResult.Failure(
                                    message = "'having' requires a type binding: having $typeVarName = Type",
                                    position = nextTok.position,
                                    line = nextTok.line,
                                    column = nextTok.column,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0127_HAVING_NEEDS_BINDING,
                                    isFatal = true,
                                )
                                break
                            }
                            current = skipNewlines(current.advance())
                            // A full type APPLICATION, not a single atom.
                            // Inside `< … >` a binding is delimited by `,` or
                            // `>`, so `having 'error = Map Str Int` is
                            // unambiguous — but `atomicTypeAnnotation` stopped
                            // after `Map`, the row then failed to close on `>`,
                            // and the whole row was silently backtracked. The
                            // user got "Expected '=' but got '<'", pointing at
                            // the `<` of a row the parser had abandoned.
                            // Ordered choice, application first: `Map Str Int`
                            // must not be read as just `Map`. The atom parser
                            // is still needed for the forms an application
                            // cannot start on — a parenthesised type, a record,
                            // a seq, a bare type variable.
                            val typeResult = when (val app = typeApplicationAnnotation(current)) {
                                is ParseResult.Success -> app
                                is ParseResult.Failure -> atomicTypeAnnotation(current)
                            }
                            if (typeResult !is ParseResult.Success) break
                            associatedTypes[typeVarName] = typeResult.value
                            current = skipNewlines(typeResult.remaining)
                            if (current.current()?.type == TokenType.COMMA) {
                                val afterComma = skipNewlines(current.advance())
                                val nextToken = afterComma.current()
                                if (nextToken?.type == TokenType.IDENTIFIER && nextToken.text.startsWith("'")) {
                                    current = afterComma
                                    continue
                                } else {
                                    break
                                }
                            } else {
                                break
                            }
                        }

                        if (effectHavingError != null) break
                        val annLoc = if (effectStart != null) spanLocTo(effectStart, current, file) else streamLoc(current, file)
                        effectAnnotations.add(ParsedEffectAnnotation(effectName, associatedTypes, annLoc))
                    } else {
                        simpleEffectNames.add(effectName)
                    }

                    if (effectHavingError != null) break
                    if (current.current()?.type == TokenType.COMMA) {
                        current = skipNewlines(current.advance())
                        if (current.current()?.type == TokenType.ELLIPSIS) {
                            foundEllipsis = true
                            current = skipNewlines(current.advance())
                            // `<Tick, ..., *>`: the tail may be followed by
                            // the handled-here marker. Same order as the
                            // nameless `<..., *>` above.
                            if (current.current()?.type == TokenType.COMMA) {
                                val afterComma = skipNewlines(current.advance())
                                if (afterComma.current()?.type == TokenType.STAR) {
                                    foundPerformed = true
                                    current = skipNewlines(afterComma.advance())
                                }
                            }
                            break
                        }
                        if (current.current()?.type == TokenType.STAR) {
                            foundPerformed = true
                            val starTok = current.current()
                            current = skipNewlines(current.advance())
                            // `<Tick, *, ...>` — backwards, same as the
                            // nameless case. `*` is always last.
                            if (current.current()?.type == TokenType.COMMA) {
                                effectHavingError = ParseResult.Failure(
                                    message = "The `*` marker comes last in an effect row, after " +
                                        "the names and after `...`. Write `<…, ..., *>`.",
                                    position = starTok?.position ?: 0,
                                    line = starTok?.line ?: 0,
                                    column = starTok?.column ?: 0,
                                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0137_EFFECT_ROW_MARKER_ORDER,
                                    isFatal = true,
                                )
                            }
                            break
                        }
                    } else {
                        break
                    }
                }

                if (effectHavingError != null) {
                    failure = effectHavingError
                }
                if (current.current()?.type == TokenType.GT) {
                    EffectRowParseResult(simpleEffectNames, effectAnnotations, foundEllipsis, foundPerformed, current.advance())
                } else {
                    EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
                }
            }
        }
    } else {
        EffectRowParseResult(emptyList(), emptyList(), false, false, fallback)
    }
    return EffectRowAt(row, failure)
}

/**
 * A `let`'s annotation. A name that stands for a function type may carry that function's row after it —
 * `let f : Handler <Db> = …` — since the arrow is the alias's and an alias may not write the row itself (T0219).
 * What the name stands for is not known here: the typechecker refuses a row on a name that is no function type.
 */
internal fun ParseSession.letTypeAnnotation(stream: TokenStream): ParseResult<ParsedTypeAnnotation> {
    val type = typeAnnotationParser(stream)
    if (type !is ParseResult.Success) return type
    val written = type.value
    if (written !is ParsedNamedType && written !is ParsedTypeApp) return type
    val lt = type.remaining.current()
    if (lt?.type != TokenType.LT) return type
    val at = effectRowAt(type.remaining, type.remaining)
    at.failure?.let { return it }
    val r = at.row
    if (r.stream === type.remaining) return type
    val file = currentFile ?: "<unknown>"
    val row = if (r.effects.isNotEmpty() || r.effectAnnotations.isNotEmpty() || r.isPolymorphic || r.isPerformed) {
        ParsedEffectRow(
            effects = r.effects,
            effectAnnotations = r.effectAnnotations,
            isPolymorphic = r.isPolymorphic,
            isPerformed = r.isPerformed,
            loc = spanLocTo(lt, r.stream, file),
        )
    } else null
    val typed = when (written) {
        is ParsedNamedType -> written.copy(effects = row)
        is ParsedTypeApp -> written.copy(effects = row)
        else -> return type
    }
    return ParseResult.Success(typed, r.stream)
}
