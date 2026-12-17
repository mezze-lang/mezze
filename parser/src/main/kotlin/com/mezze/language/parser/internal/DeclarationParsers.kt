package com.mezze.language.parser.internal

import com.mezze.language.parsedast.*
import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.parser.*
import com.mezze.language.parser.internal.lib.*


/**
 * Guard: a declaration keyword (`let`, `type`, `effect`, …) must be followed by
 * the name it introduces ON THE SAME LINE. `keywordRemaining` is the stream
 * right after the keyword token — if it begins with a NEWLINE, the name has been
 * pushed to a later line, which is almost always a typo (a stray keyword silently
 * absorbing the next line). Returns a Failure to reject; null if it's fine.
 *
 * The rest of Mezze's newline-insensitivity (wrapping expressions, `=` on the
 * next line) is untouched — this only forbids the keyword↔name gap.
 */
internal fun ParseSession.declNameOnNewLineFailure(
    keyword: String,
    keywordRemaining: TokenStream,
): ParseResult.Failure? {
    if (keywordRemaining.current()?.type != TokenType.NEWLINE) return null
    return keywordRemaining.failure(
        "The name must be on the same line as `$keyword`.",
        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0126_DECL_NAME_ON_NEW_LINE,
        hints = listOf("write the declaration on one line, e.g. `$keyword name …`"),
    )
}

/**
 * An operation's type that is not a function type: [type], read from [at] up to [after]. Braces
 * with nothing after them are the parameters with the `->` and the return type missing, so that
 * is said where the `->` goes; any other type is said where it starts. [shape] is how the
 * operation is written, e.g. `name: { params } -> ReturnType`.
 */
internal fun operationNotAFunction(
    what: String,
    type: ParsedTypeAnnotation,
    at: TokenStream,
    after: TokenStream,
    shape: String,
): ParseResult.Failure =
    if (type is ParsedRecordType) after.gotFailure(
        "Expected `->` and the return type after the parameters of $what, but got ",
        hints = listOf("write `$shape`"),
    ) else at.failure(
        "${what.replaceFirstChar { it.uppercase() }} must have a function type: `$shape`",
        hints = listOf("its parameters go in braces, even when there are none: `{} -> ReturnType`"),
    )

internal fun <T> ParseSession.parseCommaSeparatedOps(
    stream: TokenStream,
    opParser: Parser<T>,
    missingCommaMessage: String,
    // What one op is called, and how one is written: for "Expected `,` or `}` after the
    // operation" and "Expected an operation (`name: …`) or `}`".
    what: String,
    opShape: String,
    // Attach a leading `## doc` block (collected just above the operation) to
    // the parsed op. Without this, member doc comments in ability/effect/impl/
    // performer blocks were silently discarded by the comment-skipping
    // `skipNewlines` at each op boundary — reformatting an .mz file dropped
    // every per-operation doc. Ops that carry no doc field pass `null` through.
    attachDoc: (T, String?) -> T = { op, _ -> op }
): ParseResult<Pair<List<T>, TokenStream>> {
    val operations = mutableListOf<T>()
    var currentStream = stream

    // A doc comment may lead the very first op too (the caller has already
    // skipped the `{` and its trailing newlines with plain `skipNewlines`,
    // but a `##` right after that survives here for the first op only if the
    // caller didn't eat it — so collect defensively before the first parse).
    val (afterFirstAnn, firstAnn) = skipNewlinesCollectAnnotations(currentStream)
    currentStream = afterFirstAnn

    when (val firstOp = opParser(currentStream)) {
        is ParseResult.Success -> {
            operations.add(attachDoc(firstOp.value, firstAnn.docComment))
            currentStream = skipNewlines(firstOp.remaining)

            while (true) {
                when (val comma = tok(TokenType.COMMA)(currentStream)) {
                    is ParseResult.Success -> {
                        // Collect a leading doc block for the NEXT op instead of
                        // discarding it. `skipNewlines` would swallow the `##`.
                        val (afterAnn, ann) = skipNewlinesCollectAnnotations(comma.remaining)
                        currentStream = afterAnn
                        if (currentStream.current()?.type == TokenType.RBRACE) {
                            break
                        }
                        when (val op = opParser(currentStream)) {
                            is ParseResult.Success -> {
                                operations.add(attachDoc(op.value, ann.docComment))
                                currentStream = skipNewlines(op.remaining)
                            }
                            is ParseResult.Failure -> {
                                // Nothing of an op at all: say what one is, not the name parser's "identifier".
                                if (!op.isFatal && op.position == currentStream.getSourcePosition() &&
                                    op.code == com.mezze.language.parsedast.diagnostics.ErrorCode.UNCATEGORIZED
                                ) return currentStream.gotFailure("Expected $opShape or `}`, but got ")
                                return op
                            }
                        }
                    }
                    is ParseResult.Failure -> {
                        // The caller expects the `}` next: anything else is said here, after the op.
                        val next = currentStream.current()
                        if (next?.type == TokenType.IDENTIFIER) {
                            return currentStream.failure(missingCommaMessage, hints = arrowAfterBracesHint(currentStream))
                        }
                        if (next != null && next.type != TokenType.RBRACE && next.type != TokenType.EOF) {
                            return currentStream.gotFailure(
                                "Expected `,` or `}` after the $what, but got ",
                                hints = arrowAfterBracesHint(currentStream) + "${what}s are separated by commas, and the block ends with `}`",
                            )
                        }
                        break
                    }
                }
            }
        }
        // No first op: an empty block (the caller then expects `}`). But a FATAL failure is a
        // committed, targeted error in that op (e.g. `val = _` in a pattern) — discarding it
        // surfaced as a baffling "Expected '}' but got 'op'" instead.
        // A failure inside the first op, past its first token, is where the mistake is when the
        // block does not parse as empty either.
        is ParseResult.Failure -> {
            if (firstOp.isFatal) return firstOp
            if (firstOp.position > currentStream.getSourcePosition()) passedOver(firstOp)
            val at = skipNewlines(currentStream)
            val next = at.current()
            if (next != null && next.type != TokenType.RBRACE && next.type != TokenType.EOF) {
                return at.gotFailure("Expected $opShape or `}`, but got ")
            }
        }
    }
    return ParseResult.Success(Pair(operations, currentStream), currentStream)
}

/**
 * When the code before [at] is `{ … }` on [at]'s line: those braces may be a lambda's parameters
 * whose `->` is missing (`f = { x }  x + 1`), which reads as a record and then something after it.
 */
private fun arrowAfterBracesHint(at: TokenStream): List<String> {
    val next = at.current() ?: return emptyList()
    var k = at.position - 1
    val tokens = at.buffer.array
    while (k >= 0 && (tokens[k].type == TokenType.NEWLINE || tokens[k].type == TokenType.COMMENT)) k--
    return if (k >= 0 && tokens[k].type == TokenType.RBRACE && tokens[k].line == next.line)
        listOf("if the `{ … }` before it are a lambda's parameters, the `->` is missing: `{ x } -> …`")
    else emptyList()
}

internal fun ParseSession.parseLetBinding(stream: TokenStream): ParseResult<ParsedDecl> {
    return parseLetBindingWithVisibility(stream, Visibility.PRIVATE)
}


internal fun ParseSession.parseLetBindingWithVisibility(stream: TokenStream, visibility: Visibility): ParseResult<ParsedDecl> {
        //    or: let <pattern> = <expression>
        // Where <pattern> can be:
        //   - identifier (simple binding): let x = ...
        //   - record pattern (destructuring): let { x, y } = ...
        //   (`let _ = …` is rejected by letBindingPattern: it binds nothing)
        val letToken = tok(TokenType.LET)(stream)
        return when (letToken) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                declNameOnNewLineFailure("let", letToken.remaining)?.let { return it }
                val stream1 = skipNewlines(letToken.remaining)

                val patternResult = letBindingPattern(stream1)

                when (patternResult) {
                    is ParseResult.Success -> {
                        val pattern = patternResult.value
                        val stream2 = skipNewlines(patternResult.remaining)

                        // Validate that the pattern is irrefutable
                        if (!pattern.isIrrefutable()) {
                            return ParseResult.Failure(
                                "Let bindings only support irrefutable patterns. " +
                                "${pattern.kindDescription()} can fail to match. " +
                                "Use 'match' expression for refutable patterns.",
                                stream1.getSourcePosition(),
                                stream1.getSourceLine(),
                                stream1.getSourceColumn()
                            )
                        }

                        val colonToken = tok(TokenType.COLON)(stream2)
                        val (typeAnnotation, streamAfterType) = when (colonToken) {
                            is ParseResult.Success -> {
                                // Has type annotation
                                val stream3 = skipNewlines(colonToken.remaining)
                                val typeAnn = letTypeAnnotation(stream3)
                                when (typeAnn) {
                                    is ParseResult.Success -> Pair(typeAnn.value, typeAnn.remaining)
                                    is ParseResult.Failure -> return typeAnn  // Type annotation parse failed
                                }
                            }
                            is ParseResult.Failure -> {
                                Pair(null, stream2)
                            }
                        }

                        val stream4 = skipNewlines(streamAfterType)
                        val assign = tok(TokenType.ASSIGN)(stream4)

                        when (assign) {
                            is ParseResult.Success -> {
                                val stream5 = skipNewlines(assign.remaining)
                                val expr = expressionFast(stream5)

                                when (expr) {
                                    is ParseResult.Success -> {
                                        // Span the entire decl: `let name = expr` covers from `let`
                                        // through the RHS so workspace-symbol clicks land on the
                                        // whole binding, and hover/find-decl can scope-walk inside.
                                        val loc = spanLocTo(letToken.value, expr.remaining, file)
                                        ParseResult.Success(
                                            ParsedLetDecl(
                                                pattern = pattern,
                                                typeAnnotation = typeAnnotation,
                                                value = expr.value,
                                                visibility = visibility,
                                                loc = loc
                                            ),
                                            expr.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> expr
                                }
                            }
                            // `let f  {} -> 1`, `let f: { x: Int } Int = …`: what the `=` follows.
                            is ParseResult.Failure -> if (typeAnnotation == null) stream4.gotFailure(
                                "Expected `=` (or `: Type`) after the name the `let` binds, but got ",
                                hints = listOf("a binding is written `let name = value`"),
                            ) else stream4.gotFailure(
                                "Expected `=` after the type annotation, but got ",
                                hints = if (typeAnnotation is ParsedRecordType && stream4.current()?.line == stream4.peek(-1)?.line)
                                    listOf("if `{ … }` are a function's parameters, its `->` and return type are missing: `{ x: Int } -> Int`")
                                else listOf("a binding with a type is written `let name: Type = value`"),
                            )
                        }
                    }
                    is ParseResult.Failure -> patternResult
                }
            }
            is ParseResult.Failure -> letToken
        }
    }

    // Parser for irrefutable patterns in let bindings
    // Supports: variable, wildcard, record pattern (with nested irrefutable patterns)

internal fun ParseSession.parseConstrainedLambda(stream: TokenStream): ParseResult<ParsedDecl> {
        // Only try if we see a { (record type parameter)
        if (stream.current()?.type != TokenType.LBRACE) {
            return stream.failure("Not a constrained lambda")
        }

        val typeAnn = functionTypeAnnotation(stream)
        if (typeAnn !is ParseResult.Success) {
            return stream.failure("Expected function type annotation")
        }

        val stream1 = skipNewlines(typeAnn.remaining)
        val typeAnnotation = typeAnn.value

        if (typeAnnotation !is ParsedFunctionType) {
            return stream.failure("Expected function type annotation")
        }

        // The functionTypeAnnotation parser already parsed these
        if (typeAnnotation.abilityConstraints.isEmpty()) {
            return stream.failure("No ability constraints")
        }

        // Expect '='
        val assignToken = tok(TokenType.ASSIGN)(stream1)
        when (assignToken) {
            is ParseResult.Failure -> return assignToken
            is ParseResult.Success -> {
                val stream2 = skipNewlines(assignToken.remaining)

                val lambda = expressionFast(stream2)
                when (lambda) {
                    is ParseResult.Failure -> return lambda
                    is ParseResult.Success -> {
                        // Check that it's actually a lambda
                        val lambdaExpr = lambda.value
                        if (lambdaExpr !is ParsedLambda) {
                            return stream2.failure("Expected lambda expression like {x} -> x + 1 after '='")
                        }

                        val constrainedLambda = lambdaExpr.copy(
                            returnType = typeAnnotation.returnType,
                            abilityConstraints = typeAnnotation.abilityConstraints
                        )

                        val file = currentFile ?: "<unknown>"
                        val loc = spanLocTo(assignToken.value, lambda.remaining, file)
                        return ParseResult.Success(
                            ParsedTopLevelExpr(constrainedLambda, loc = loc),
                            lambda.remaining
                        )
                    }
                }
            }
        }
    }


internal fun ParseSession.parseEffectDeclaration(stream: TokenStream): ParseResult<ParsedDecl> {
        val effectToken = tok(TokenType.EFFECT)(stream)
        return when (effectToken) {
            is ParseResult.Success -> {
                declNameOnNewLineFailure("effect", effectToken.remaining)?.let { return it }
                val stream1 = skipNewlines(effectToken.remaining)
                val name = identifierParser(stream1)

                when (name) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(name.remaining)

                        val associatedTypes = mutableListOf<String>()
                        val streamAfterHaving = when (val havingToken = tok(TokenType.HAVING)(stream2)) {
                            is ParseResult.Success -> {
                                val stream2a = skipNewlines(havingToken.remaining)
                                var currentStream = stream2a

                                when (val typeVar = identifierParser(currentStream)) {
                                    is ParseResult.Success -> {
                                        // Validate it's a type variable (starts with ')
                                        if (!typeVar.value.text.startsWith("'")) {
                                            return ParseResult.Failure(
                                                "Type variable must start with ' (e.g., 'a, 'state). Got: ${typeVar.value.text}",
                                                typeVar.value.position,
                                                typeVar.value.line,
                                                typeVar.value.column
                                            )
                                        }
                                        associatedTypes.add(typeVar.value.text)
                                        currentStream = skipNewlines(typeVar.remaining)

                                        while (true) {
                                            when (val comma = tok(TokenType.COMMA)(currentStream)) {
                                                is ParseResult.Success -> {
                                                    val streamAfterComma = skipNewlines(comma.remaining)
                                                    when (val nextTypeVar = identifierParser(streamAfterComma)) {
                                                        is ParseResult.Success -> {
                                                            if (!nextTypeVar.value.text.startsWith("'")) {
                                                                return ParseResult.Failure(
                                                                    "Type variable must start with ' (e.g., 'a, 'state). Got: ${nextTypeVar.value.text}",
                                                                    nextTypeVar.value.position,
                                                                    nextTypeVar.value.line,
                                                                    nextTypeVar.value.column
                                                                )
                                                            }
                                                            associatedTypes.add(nextTypeVar.value.text)
                                                            currentStream = skipNewlines(nextTypeVar.remaining)
                                                        }
                                                        is ParseResult.Failure -> {
                                                            return streamAfterComma.failure(
                                                                "Expected type variable after ',' in having clause. " +
                                                                "Example: effect ${name.value.text} having 'state, 'error where { ... }"
                                                            )
                                                        }
                                                    }
                                                }
                                                is ParseResult.Failure -> break
                                            }
                                        }
                                        currentStream
                                    }
                                    is ParseResult.Failure -> {
                                        return stream2a.failure(
                                            "Expected type variable after 'having' keyword in effect declaration. " +
                                            "Example: effect ${name.value.text} having 'state where { ... }"
                                        )
                                    }
                                }
                            }
                            is ParseResult.Failure -> stream2
                        }

                        val whereToken = tok(TokenType.WHERE)(streamAfterHaving)
                        when (whereToken) {
                            is ParseResult.Success -> {
                                val stream3 = skipNewlines(whereToken.remaining)
                                val lbrace = tok(TokenType.LBRACE)(stream3)

                                when (lbrace) {
                                    is ParseResult.Success -> {
                                        // skipNewlinesOnly so a `## doc` leading the
                                        // FIRST op survives to parseCommaSeparatedOps.
                                        val stream4 = skipNewlinesOnly(lbrace.remaining)
                                        val opsResult = parseCommaSeparatedOps(
                                            stream4, effectOperationParser,
                                            "Missing ',' between effect operations. Effect operations must be comma-separated.",
                                            "operation", "an operation (`name: { params } -> ReturnType <Effect>`)",
                                            attachDoc = { op, doc -> if (doc != null) op.copy(doc = doc) else op }
                                        )
                                        when (opsResult) {
                                            is ParseResult.Failure -> return opsResult
                                            is ParseResult.Success -> {}
                                        }
                                        val (operations, opsStream) = (opsResult as ParseResult.Success).value

                                        val stream5 = skipNewlines(opsStream)
                                        val rbrace = tok(TokenType.RBRACE)(stream5)

                                        when (rbrace) {
                                            is ParseResult.Success -> {
                                                val file = currentFile ?: "<unknown>"
                                                val loc = spanLoc(effectToken.value, rbrace.value, file)
                                                ParseResult.Success(
                                                    ParsedEffectDecl(
                                                        name = name.value.text,
                                                        operations = operations,
                                                        associatedTypes = associatedTypes,
                                                        loc = loc
                                                    ),
                                                    rbrace.remaining
                                                )
                                            }
                                            is ParseResult.Failure -> stream5.failure(
                                                "Expected '}' to close effect declaration '${name.value.text}'. " +
                                                "Make sure all effect operations are properly formatted: operationName: { params } -> ReturnType <${name.value.text}>"
                                            )
                                        }
                                    }
                                    is ParseResult.Failure -> stream3.failure(
                                        "Expected '{' after 'where' in effect declaration '${name.value.text}'. " +
                                        "Syntax: effect ${name.value.text} where { operations }"
                                    )
                                }
                            }
                            is ParseResult.Failure -> streamAfterHaving.failure(
                                "Effect declarations require 'where' keyword. " +
                                "Expected: effect ${name.value.text} where { operations }. " +
                                "Each operation must declare the effect in its type signature: operationName: { params } -> ReturnType <${name.value.text}>"
                            )
                        }
                    }
                    is ParseResult.Failure -> stream1.gotFailure("Expected the effect's name after `effect`, but got ", hints = listOf("an effect is written `effect Name where { … }`"))
                }
            }
            is ParseResult.Failure -> effectToken
        }
    }

internal val ParseSession.effectOperationParser: Parser<ParsedEffectOp> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(name.remaining)
                val colon = tok(TokenType.COLON)(stream1)

                when (colon) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(colon.remaining)
                        val functionType = functionTypeAnnotation(stream2)

                        when (functionType) {
                            is ParseResult.Success -> {
                                val funcType = functionType.value as? ParsedFunctionType
                                if (funcType != null) {
                                    val effectList = funcType.effects?.effects ?: emptyList()
                                    val file = currentFile ?: "<unknown>"
                                    val loc = spanLoc(name.value, colon.value, file)
                                    ParseResult.Success(
                                        ParsedEffectOp(
                                            name.value.text,
                                            funcType.paramType,
                                            funcType.returnType,
                                            effectList,
                                            funcType.abilityConstraints,
                                            null,
                                            loc
                                        ),
                                        functionType.remaining
                                    )
                                } else {
                                    operationNotAFunction(
                                        "effect operation '${name.value.text}'", functionType.value, stream2, functionType.remaining,
                                        "${name.value.text}: { params } -> ReturnType <EffectName>",
                                    )
                                }
                            }
                            is ParseResult.Failure -> ParseResult.Failure(
                                "Invalid type annotation for effect operation '${name.value.text}'. " +
                                "Expected format: ${name.value.text}: { params } -> ReturnType <EffectName>. " +
                                "Error: ${functionType.message}",
                                functionType.position,
                                functionType.line,
                                functionType.column
                            )
                        }
                    }
                    is ParseResult.Failure -> stream1.failure(
                        "Expected ':' after effect operation name '${name.value.text}'. " +
                        "Effect operations must have the format: ${name.value.text}: { params } -> ReturnType <EffectName>"
                    )
                }
            }
            is ParseResult.Failure -> name
        }
    }


internal fun ParseSession.parseTypeDeclaration(stream: TokenStream, visibility: Visibility): ParseResult<ParsedDecl> {
        val typeToken = tok(TokenType.TYPE)(stream)
        return when (typeToken) {
            is ParseResult.Success -> {
                declNameOnNewLineFailure("type", typeToken.remaining)?.let { return it }
                val stream1 = skipNewlines(typeToken.remaining)
                val name = identifierParser(stream1)

                when (name) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(name.remaining)

                        val typeParams = mutableListOf<String>()
                        var currentStream = stream2
                        while (true) {
                            val typeVar = currentStream.current()
                            if (typeVar?.type == TokenType.IDENTIFIER && typeVar.text.startsWith("'")) {
                                typeParams.add(typeVar.text)
                                currentStream = currentStream.advance()
                                currentStream = skipNewlines(currentStream)
                            } else {
                                break
                            }
                        }

                        val stream3 = skipNewlines(currentStream)
                        val assign = tok(TokenType.ASSIGN)(stream3)

                        when (assign) {
                            is ParseResult.Success -> {
                                val stream4 = skipNewlines(assign.remaining)
                                val typeDef = typeDefinitionParser(stream4)

                                when (typeDef) {
                                    is ParseResult.Success -> {
                                        val file = currentFile ?: "<unknown>"
                                        val loc = spanLocTo(typeToken.value, typeDef.remaining, file)
                                        ParseResult.Success(
                                            ParsedTypeDecl(
                                                name = name.value.text,
                                                visibility = visibility,
                                                typeParams = typeParams,
                                                definition = typeDef.value,
                                                loc = loc
                                            ),
                                            typeDef.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> typeDef
                                }
                            }
                            is ParseResult.Failure -> assign
                        }
                    }
                    is ParseResult.Failure -> stream1.gotFailure("Expected the type's name after `type`, but got ", hints = listOf("a type is written `type Name = …`"))
                }
            }
            is ParseResult.Failure -> typeToken
        }
    }

internal fun ParseSession.parseNewtypeDeclaration(stream: TokenStream, visibility: Visibility): ParseResult<ParsedDecl> {
        val newtypeToken = tok(TokenType.NEWTYPE)(stream)
        return when (newtypeToken) {
            is ParseResult.Success -> {
                declNameOnNewLineFailure("newtype", newtypeToken.remaining)?.let { return it }
                val stream1 = skipNewlines(newtypeToken.remaining)
                val typeName = identifierParser(stream1)

                when (typeName) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(typeName.remaining)

                        val typeParams = mutableListOf<String>()
                        var currentStream = stream2
                        while (true) {
                            val typeVar = currentStream.current()
                            if (typeVar?.type == TokenType.IDENTIFIER && typeVar.text.startsWith("'")) {
                                typeParams.add(typeVar.text)
                                currentStream = currentStream.advance()
                                currentStream = skipNewlines(currentStream)
                            } else {
                                break
                            }
                        }

                        val stream3 = skipNewlines(currentStream)
                        val assign = tok(TokenType.ASSIGN)(stream3)

                        when (assign) {
                            is ParseResult.Success -> {
                                val stream4 = skipNewlines(assign.remaining)
                                val wrappedType = typeAnnotationParser(stream4)

                                when (wrappedType) {
                                    is ParseResult.Success -> {
                                        // Reject the OLD redundant-constructor form
                                        // `newtype UserId = UserId Int` — the leading
                                        // name is the newtype's own name repeated,
                                        // which is a legacy syntax we no longer accept.
                                        // Modern form is `newtype UserId = Int`.
                                        //
                                        // Only the APPLIED spelling is that form. A bare
                                        // `newtype T = T` repeats the name with nothing
                                        // after it, which is not old syntax — there is no
                                        // payload for the dropped constructor to have
                                        // wrapped — it is a type that wraps itself. Saying
                                        // "drop the leading `T`" there leaves `newtype T =`
                                        // and advises nothing; the honest answer is that no
                                        // value of it can ever be built, which the
                                        // uninhabited check already gives (V0711), the same
                                        // answer `type T = T` gets and the same one Rust
                                        // gives as E0072. So let it through to the
                                        // validator rather than misdiagnosing it here.
                                        val declName = typeName.value.text
                                        val innerName: String? = when (val w = wrappedType.value) {
                                            is ParsedTypeApp -> if (w.constructor == declName) declName else null
                                            else -> null
                                        }
                                        if (innerName != null) {
                                            stream4.failure(
                                                "Old-syntax `newtype $declName = $declName …` is no longer accepted — " +
                                                    "the constructor name is now inferred from the declaration name. " +
                                                    "Rewrite as `newtype $declName = <wrapped-type>` (drop the leading `$declName`)."
                                            )
                                        } else {
                                            val file = currentFile ?: "<unknown>"
                                            val loc = spanLocTo(newtypeToken.value, wrappedType.remaining, file)
                                            val defLoc = spanLocTo(assign.value, wrappedType.remaining, file)
                                            ParseResult.Success(
                                                ParsedTypeDecl(
                                                    name = declName,
                                                    visibility = visibility,
                                                    typeParams = typeParams,
                                                    definition = ParsedNewtypeDef(
                                                        constructor = declName,
                                                        wrappedType = wrappedType.value,
                                                        loc = defLoc
                                                    ),
                                                    loc = loc
                                                ),
                                                wrappedType.remaining
                                            )
                                        }
                                    }
                                    is ParseResult.Failure -> wrappedType
                                }
                            }
                            is ParseResult.Failure -> assign
                        }
                    }
                    is ParseResult.Failure -> stream1.gotFailure("Expected the type's name after `newtype`, but got ", hints = listOf("a newtype is written `newtype Name = Type`"))
                }
            }
            is ParseResult.Failure -> newtypeToken
        }
    }

internal val ParseSession.typeDefinitionParser: Parser<ParsedTypeDef> get() = { stream ->
        val variantResult = variantTypeParser(stream)
        when (variantResult) {
            is ParseResult.Success -> variantResult
            is ParseResult.Failure -> {
                // If the error indicates invalid variant syntax, don't try record parsing
                // This catches cases like: | Constructor1 | Constructor2 (missing commas)
                if (variantResult.message.startsWith("Invalid variant syntax:")) {
                    variantResult
                } else {
                    val recordResult = recordTypeParser(stream)
                    // If record parsing succeeded but the next token is `->`,
                    // this was really the parameter of a function-typed alias
                    // (`type Producer 'a = {} -> 'a`). Discard the record
                    // parse and fall through to the alias annotation parser.
                    val recordConsumedByFuncArrow = recordResult is ParseResult.Success &&
                        recordResult.remaining.current()?.type == TokenType.ARROW
                    if (recordResult is ParseResult.Success && !recordConsumedByFuncArrow) {
                        recordResult
                    } else {
                        // Fall through to a TRUE type alias: `type MyInt = Int`,
                        // `type Ids = Seq Int`, `type Producer 'a = {} -> 'a`.
                        val firstTok = stream.current()
                        if (firstTok == null) recordResult
                        else {
                            val aliasResult = typeAnnotationParser(stream)
                            when (aliasResult) {
                                is ParseResult.Success -> {
                                    val file = currentFile ?: "<unknown>"
                                    val loc = spanLocTo(firstTok, aliasResult.remaining, file)
                                    ParseResult.Success(
                                        ParsedTypeAliasDef(aliasResult.value, loc),
                                        aliasResult.remaining
                                    )
                                }
                                // A definitive limit failure (nesting too deep / work
                                // budget) must propagate, not be masked by the earlier
                                // record attempt's shallower error.
                                is ParseResult.Failure ->
                                    if (aliasResult.code == com.mezze.language.parsedast.diagnostics.ErrorCode.P0131_NESTING_TOO_DEEP ||
                                        aliasResult.code == com.mezze.language.parsedast.diagnostics.ErrorCode.P0132_PARSER_LIMIT_EXCEEDED)
                                        aliasResult
                                    else recordResult
                            }
                        }
                    }
                }
            }
        }
    }

internal val ParseSession.variantTypeParser: Parser<ParsedTypeDef> get() = { stream ->
        val pipe1 = tok(TokenType.PIPE)(stream)
        when (pipe1) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(pipe1.remaining)
                val file = currentFile ?: "<unknown>"

                val pipe2Check = tok(TokenType.PIPE)(stream1)
                if (pipe2Check is ParseResult.Success) {
                    val loc = spanLoc(pipe1.value, pipe2Check.value, file)
                    ParseResult.Success(
                        ParsedVariantDef(emptyList(), false, loc),
                        pipe2Check.remaining
                    )
                } else {
                    // Non-empty variant: parse constructors (with optional trailing comma)
                    val constructors = sepEndByWithNewlines(
                        variantConstructorParser,
                        tok(TokenType.COMMA)
                    )(stream1)

                    when (constructors) {
                        is ParseResult.Success -> {
                            val stream2 = skipNewlines(constructors.remaining)

                            // Note: sepEndByWithNewlines already consumed the comma before ..., so we check for ... directly
                            var isOpen = false
                            var streamAfterEllipsis = stream2

                            val ellipsisCheck = tok(TokenType.ELLIPSIS)(stream2)
                            if (ellipsisCheck is ParseResult.Success) {
                                isOpen = true
                                streamAfterEllipsis = skipNewlines(ellipsisCheck.remaining)
                            }

                            val pipe2 = tok(TokenType.PIPE)(streamAfterEllipsis)

                            when (pipe2) {
                                is ParseResult.Success -> {
                                    // This happens when user forgets comma between constructors
                                    // and writes each on its own line with |
                                    // We only flag this as invalid if the identifier appears on the SAME line
                                    // (i.e., no newlines between closing | and the identifier)
                                    // If there are newlines, it's likely a valid separate expression
                                    val afterPipe = pipe2.remaining
                                    val nextToken = afterPipe.current()
                                    if (nextToken != null &&
                                        nextToken.type == TokenType.IDENTIFIER &&
                                        nextToken.text.first().isUpperCase()) {
                                        // There's a constructor name immediately after the closing |
                                        // This is invalid - they probably meant to use comma separation
                                        afterPipe.failure(
                                            "Invalid variant syntax: found '${nextToken.text}' after closing '|'. " +
                                            "Variant constructors must be comma-separated within | ... |. " +
                                            "Example: type Option 'a = | Some { val: 'a }, None |",
                                            code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0111_INVALID_VARIANT_SYNTAX,
                                            hints = listOf("comma-separate constructors inside | ... |")
                                        )
                                    } else {
                                        val loc = spanLoc(pipe1.value, pipe2.value, file)
                                        ParseResult.Success(
                                            ParsedVariantDef(constructors.value, isOpen, loc),
                                            pipe2.remaining
                                        )
                                    }
                                }
                                is ParseResult.Failure -> pipe2
                            }
                        }
                        is ParseResult.Failure -> constructors
                    }
                }
            }
            is ParseResult.Failure -> pipe1
        }
    }

internal val ParseSession.variantConstructorParser: Parser<ParsedVariantCtorDef> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val stream1 = skipNewlines(name.remaining)
                // Try record type first (for backwards compatibility), then any type annotation
                val dataType = Parsers.oneOf(
                    recordTypeAnnotationParser,
                    identifierTypeAnnotation  // Allows bare type variables like 'a
                )(stream1)

                when (dataType) {
                    is ParseResult.Success -> {
                        val loc = spanLocTo(name.value, dataType.remaining, file)
                        ParseResult.Success(
                            ParsedVariantCtorDef(name.value.text, dataType.value, loc = loc),
                            dataType.remaining
                        )
                    }
                    is ParseResult.Failure -> {
                        val loc = tokenLoc(name.value, file)
                        ParseResult.Success(
                            ParsedVariantCtorDef(name.value.text, null, loc = loc),
                            stream1
                        )
                    }
                }
            }
            is ParseResult.Failure -> name
        }
    }

internal val ParseSession.recordTypeParser: Parser<ParsedTypeDef> get() = { stream ->
        val file = currentFile ?: "<unknown>"
        val recordType = recordTypeAnnotationParser(stream)
        when (recordType) {
            is ParseResult.Success -> {
                val value = recordType.value
                if (value is ParsedRecordType) {
                    val fields = value.entries.map { entry ->
                        ParsedRecordFieldDef(entry.name, entry.type, loc = entry.loc)
                    }
                    ParseResult.Success(
                        ParsedRecordDef(fields, value.isOpen, value.loc),
                        recordType.remaining
                    )
                } else {
                    stream.failure("Expected record type like { field: Type }")
                }
            }
            is ParseResult.Failure -> recordType
        }
    }


internal fun ParseSession.parseImplDeclaration(stream: TokenStream): ParseResult<ParsedDecl> {
        val implToken = tok(TokenType.IMPL)(stream)
        return when (implToken) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(implToken.remaining)

                val effectRefResult = parseQualifiedRef(stream1)

                when (effectRefResult) {
                    is ParseResult.Success -> {
                        val effectRef = effectRefResult.value
                        val currentStream = effectRefResult.remaining
                        val stream2 = skipNewlines(currentStream)
                        val forToken = tok(TokenType.FOR)(stream2)

                        when (forToken) {
                            is ParseResult.Success -> {
                                val stream3 = skipNewlines(forToken.remaining)
                                val performerName = identifierParser(stream3)

                                when (performerName) {
                                    is ParseResult.Success -> {
                                        val stream4 = skipNewlines(performerName.remaining)

                                        val performerParamsResult = performerParamsParser(stream4)
                                        val (performerParams, streamAfterParams) = when (performerParamsResult) {
                                            is ParseResult.Success -> Pair(performerParamsResult.value, performerParamsResult.remaining)
                                            is ParseResult.Failure -> Pair(emptyList(), stream4)
                                        }

                                        val stream5 = skipNewlines(streamAfterParams)

                                        val effectNameForErrors = if (effectRef.isQualified) {
                                            "${effectRef.qualifier!!}::${effectRef.localName}"
                                        } else {
                                            effectRef.localName
                                        }
                                        val bindingsResult = parseAssociatedTypeBindings(stream5, effectNameForErrors, "impl")
                                        val (associatedTypeBindings, streamAfterHaving) = when (bindingsResult) {
                                            is ParseResult.Success -> Pair(bindingsResult.value.bindings, bindingsResult.value.stream)
                                            is ParseResult.Failure -> return bindingsResult
                                        }

                                        val stream5d = skipNewlines(streamAfterHaving)
                                        val whereToken = tok(TokenType.WHERE)(stream5d)

                                        when (whereToken) {
                                            is ParseResult.Success -> {
                                                val stream6 = skipNewlines(whereToken.remaining)
                                                val lbrace = tok(TokenType.LBRACE)(stream6)

                                                when (lbrace) {
                                                    is ParseResult.Success -> {
                                                        // skipNewlinesOnly so a `## doc` above the FIRST op survives.
                                                        val stream7 = skipNewlinesOnly(lbrace.remaining)
                                                        val perfOpsResult = parseCommaSeparatedOps(
                                                            stream7, performerOperationParser,
                                                            "Missing ',' between effect impl operations. Operations must be comma-separated.",
                                                            "operation", "an operation (`name = { params } -> …`)",
                                                            attachDoc = { op, doc -> if (doc != null) op.copy(doc = doc) else op }
                                                        )
                                                        when (perfOpsResult) {
                                                            is ParseResult.Failure -> return perfOpsResult
                                                            is ParseResult.Success -> {}
                                                        }
                                                        val (operations, perfOpsStream) = (perfOpsResult as ParseResult.Success).value

                                                        val stream8 = skipNewlines(perfOpsStream)
                                                        val rbrace = tok(TokenType.RBRACE)(stream8)

                                                        when (rbrace) {
                                                            is ParseResult.Success -> {
                                                                val file = currentFile ?: "<unknown>"
                                                                val loc = spanLoc(implToken.value, rbrace.value, file)
                                                                ParseResult.Success(
                                                                    ParsedPerformerDecl(
                                                                        effect = effectRef,
                                                                        performerName = performerName.value.text,
                                                                        params = performerParams,
                                                                        associatedTypeBindings = associatedTypeBindings,
                                                                        operations = operations,
                                                                        loc = loc
                                                                    ),
                                                                    rbrace.remaining
                                                                )
                                                            }
                                                            is ParseResult.Failure -> rbrace
                                                        }
                                                    }
                                                    is ParseResult.Failure -> lbrace
                                                }
                                            }
                                            is ParseResult.Failure -> whereToken
                                        }
                                    }
                                    is ParseResult.Failure -> performerName
                                }
                            }
                            is ParseResult.Failure -> forToken
                        }
                    }
                    is ParseResult.Failure -> effectRefResult
                }
            }
            is ParseResult.Failure -> implToken
        }
    }

internal val ParseSession.performerParamsParser: Parser<List<ParsedPerformerParam>> get() = { stream ->
        val lbrace = tok(TokenType.LBRACE)(stream)
        when (lbrace) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbrace.remaining)
                // sepEndBy (not sepBy): a TRAILING COMMA before `}` is allowed, so a
                // handler's inline field list `impl E for H { a: Int, b: Int, }` matches
                // record literals/types (which already permit the trailing comma).
                val params = sepEndByWithNewlines(
                    performerParamParser,
                    tok(TokenType.COMMA)
                )(stream1)

                when (params) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(params.remaining)
                        val rbrace = tok(TokenType.RBRACE)(stream2)

                        when (rbrace) {
                            is ParseResult.Success -> ParseResult.Success(
                                params.value,
                                rbrace.remaining
                            )
                            is ParseResult.Failure -> rbrace
                        }
                    }
                    is ParseResult.Failure -> params
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }

internal val ParseSession.performerParamParser: Parser<ParsedPerformerParam> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(name.remaining)
                val colon = tok(TokenType.COLON)(stream1)

                when (colon) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(colon.remaining)
                        val typeAnn = typeAnnotationParser(stream2)

                        when (typeAnn) {
                            is ParseResult.Success -> {
                                val file = currentFile ?: "<unknown>"
                                val loc = spanLocTo(name.value, typeAnn.remaining, file)
                                ParseResult.Success(
                                    ParsedPerformerParam(name.value.text, typeAnn.value, loc),
                                    typeAnn.remaining
                                )
                            }
                            is ParseResult.Failure -> typeAnn
                        }
                    }
                    is ParseResult.Failure -> colon
                }
            }
            is ParseResult.Failure -> name
        }
    }

/** Local destructuring helper for [performerOperationParser]. Kotlin's built-in
 *  destructuring only supports up to 5 elements via componentN; a small typed
 *  holder keeps the assignment self-documenting.
 */
private data class PerfOpTypeParts(
    val paramType: ParsedTypeAnnotation,
    val returnType: ParsedTypeAnnotation,
    val effects: ParsedEffectRow?,
    val abilityConstraints: List<ParsedFnAbilityConstraint>,
)

internal val ParseSession.performerOperationParser: Parser<ParsedPerformerOp> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(name.remaining)
                val colon = tok(TokenType.COLON)(stream1)

                when (colon) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(colon.remaining)
                        val functionType = typeAnnotationParser(stream2)

                        when (functionType) {
                            is ParseResult.Success -> {
                                // Bug B (#86): capture `with <Ability>` constraints so
                                // ability-impl operations reclassified from performers
                                // (`impl ToJson for 'a where { json: … with Encode … -> Json = … }`)
                                // don't lose their method-level `with` clauses.
                                val (paramType, returnType, effects, abilityConstraints) = when (val ft = functionType.value) {
                                    is ParsedFunctionType -> PerfOpTypeParts(ft.paramType, ft.returnType, ft.effects, ft.abilityConstraints)
                                    else -> {
                                        // If it's not a function type, treat it as param type with Unit return
                                        val file = currentFile ?: "<unknown>"
                                        val unitLoc = tokenLoc(name.value, file)
                                        PerfOpTypeParts(ft, ParsedNamedType("Unit", unitLoc), null, emptyList())
                                    }
                                }

                                val stream3 = skipNewlines(functionType.remaining)
                                // Note: Effect rows for performers are inferred from the effect declaration
                                // If explicit effect annotation is needed, it would be part of the function type
                                val assign = tok(TokenType.ASSIGN)(stream3)

                                when (assign) {
                                    is ParseResult.Success -> {
                                        val stream4 = skipNewlines(assign.remaining)
                                        val impl = expressionFast(stream4)

                                        when (impl) {
                                            is ParseResult.Success -> {
                                                val file = currentFile ?: "<unknown>"
                                                val loc = spanLocTo(name.value, impl.remaining, file)
                                                ParseResult.Success(
                                                    ParsedPerformerOp(
                                                        name = name.value.text,
                                                        paramType = paramType,
                                                        returnType = returnType,
                                                        implementation = impl.value,
                                                        effects = effects,  // Now preserving effect annotations
                                                        abilityConstraints = abilityConstraints,
                                                        loc = loc
                                                    ),
                                                    impl.remaining
                                                )
                                            }
                                            is ParseResult.Failure -> impl
                                        }
                                    }
                                    is ParseResult.Failure -> assign
                                }
                            }
                            is ParseResult.Failure -> functionType
                        }
                    }
                    is ParseResult.Failure -> {
                        val assign = tok(TokenType.ASSIGN)(stream1)
                        when (assign) {
                            is ParseResult.Success -> {
                                val stream2 = skipNewlines(assign.remaining)
                                val impl = expressionFast(stream2)

                                when (impl) {
                                    is ParseResult.Success -> {
                                        val file = currentFile ?: "<unknown>"
                                        val loc = spanLocTo(name.value, impl.remaining, file)
                                        ParseResult.Success(
                                            ParsedPerformerOp(
                                                name = name.value.text,
                                                paramType = null,
                                                returnType = null,
                                                implementation = impl.value,
                                                effects = null,
                                                loc = loc
                                            ),
                                            impl.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> impl
                                }
                            }
                            is ParseResult.Failure -> colon // Return the original colon failure
                        }
                    }
                }
            }
            is ParseResult.Failure -> name
        }
    }


internal fun ParseSession.parseAbilityDeclaration(stream: TokenStream): ParseResult<ParsedDecl> {
        val abilityToken = tok(TokenType.ABILITY)(stream)
        return when (abilityToken) {
            is ParseResult.Success -> {
                declNameOnNewLineFailure("ability", abilityToken.remaining)?.let { return it }
                val stream1 = skipNewlines(abilityToken.remaining)
                val name = identifierParser(stream1)

                when (name) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(name.remaining)

                        val genericParams = mutableListOf<String>()
                        var preForStream = stream2
                        while (true) {
                            val typeVar = preForStream.current()
                            if (typeVar?.type == TokenType.IDENTIFIER && typeVar.text.startsWith("'")) {
                                genericParams.add(typeVar.text)
                                preForStream = preForStream.advance()
                                preForStream = skipNewlines(preForStream)
                            } else {
                                break
                            }
                        }

                        // Require 'for' keyword before receiver type parameter
                        val forToken = tok(TokenType.FOR)(preForStream)
                        if (forToken is ParseResult.Failure) {
                            return preForStream.failure(
                                "Expected 'for' keyword in ability declaration. " +
                                "Syntax: ability ${name.value.text} for 'a where { ... }"
                            )
                        }
                        forToken as ParseResult.Success
                        val streamAfterFor = skipNewlines(forToken.remaining)

                        val receiverVar = streamAfterFor.current()
                        if (receiverVar?.type != TokenType.IDENTIFIER || !receiverVar.text.startsWith("'")) {
                            return streamAfterFor.failure(
                                "Expected type variable after 'for' keyword (e.g., 'a). " +
                                "Syntax: ability ${name.value.text} for 'a where { ... }"
                            )
                        }
                        val receiverTypeParam = receiverVar.text
                        var currentStream = skipNewlines(streamAfterFor.advance())

                        // Combine: all type params = generics + receiver (receiver last for backward compat)
                        val typeParams = genericParams + listOf(receiverTypeParam)

                        val associatedTypes = mutableListOf<String>()
                        val streamAfterHaving = when (val havingToken = tok(TokenType.HAVING)(currentStream)) {
                            is ParseResult.Success -> {
                                val streamH = skipNewlines(havingToken.remaining)
                                var havingStream = streamH

                                when (val typeVar = identifierParser(havingStream)) {
                                    is ParseResult.Success -> {
                                        // Validate it's a type variable (starts with ')
                                        if (!typeVar.value.text.startsWith("'")) {
                                            return ParseResult.Failure(
                                                "Type variable must start with ' (e.g., 'a, 'item). Got: ${typeVar.value.text}",
                                                typeVar.value.position,
                                                typeVar.value.line,
                                                typeVar.value.column
                                            )
                                        }
                                        associatedTypes.add(typeVar.value.text)
                                        havingStream = skipNewlines(typeVar.remaining)

                                        while (true) {
                                            when (val comma = tok(TokenType.COMMA)(havingStream)) {
                                                is ParseResult.Success -> {
                                                    val streamAfterComma = skipNewlines(comma.remaining)
                                                    when (val nextTypeVar = identifierParser(streamAfterComma)) {
                                                        is ParseResult.Success -> {
                                                            if (!nextTypeVar.value.text.startsWith("'")) {
                                                                return ParseResult.Failure(
                                                                    "Type variable must start with ' (e.g., 'a, 'item). Got: ${nextTypeVar.value.text}",
                                                                    nextTypeVar.value.position,
                                                                    nextTypeVar.value.line,
                                                                    nextTypeVar.value.column
                                                                )
                                                            }
                                                            associatedTypes.add(nextTypeVar.value.text)
                                                            havingStream = skipNewlines(nextTypeVar.remaining)
                                                        }
                                                        is ParseResult.Failure -> {
                                                            return streamAfterComma.failure(
                                                                "Expected type variable after ',' in having clause. " +
                                                                "Example: ability ${name.value.text} 'iter having 'item, 'iter where { ... }"
                                                            )
                                                        }
                                                    }
                                                }
                                                is ParseResult.Failure -> break
                                            }
                                        }
                                        havingStream
                                    }
                                    is ParseResult.Failure -> {
                                        return streamH.failure(
                                            "Expected type variable after 'having' keyword in ability declaration. " +
                                            "Example: ability ${name.value.text} 'iter having 'item where { ... }"
                                        )
                                    }
                                }
                            }
                            is ParseResult.Failure -> currentStream
                        }

                        // Ability-level constraints aren't supported. The two surface
                        // forms users can mistakenly write here are:
                        //
                        //   1. `ability A for 'a with B 'a where { ... }`  — old "deps" form
                        //   2. `ability A for 'a where 'a: B where { ... }` — Rust/Haskell style
                        //
                        // Both used to parse and then get rejected later by the
                        // typechecker (V0410). Catch them at parse time so the error
                        // surfaces with a precise loc and a worked example of the
                        // canonical per-method `with` form. Audit task #212.
                        val stream3 = skipNewlines(streamAfterHaving)
                        val withToken = stream3.current()
                        if (withToken?.type == TokenType.WITH) {
                            return ParseResult.Failure(
                                message = "Ability '${name.value.text}' has an ability-level 'with' constraint, " +
                                    "but constraints belong on individual operations, not on the ability.",
                                position = withToken.position,
                                line = withToken.line,
                                column = withToken.column,
                                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0119_ABILITY_LEVEL_CONSTRAINT,
                                isFatal = true,
                                hints = listOf(
                                    "move the constraint onto the operation(s) that need it, e.g.:",
                                    "    ability ${name.value.text} for $receiverTypeParam where {",
                                    "        operation_name: { it: $receiverTypeParam, ... } with <Ability> $receiverTypeParam -> ...",
                                    "    }",
                                ),
                            )
                        }

                        val streamBeforeWhere = stream3
                        val whereToken = tok(TokenType.WHERE)(streamBeforeWhere)

                        // Rust/Haskell-style bound: `ability A for 'a where 'a: B`.
                        // After 'where', if the next token is a type variable
                        // followed by ':', it's the wrong-syntax form (the
                        // canonical 'where' immediately precedes a '{' opening
                        // the operations block).
                        if (whereToken is ParseResult.Success) {
                            val afterWhere = skipNewlines(whereToken.remaining)
                            val maybeTypeVar = afterWhere.current()
                            if (maybeTypeVar?.type == TokenType.IDENTIFIER && maybeTypeVar.text.startsWith("'")) {
                                val afterTypeVar = skipNewlines(afterWhere.advance())
                                if (afterTypeVar.current()?.type == TokenType.COLON) {
                                    return ParseResult.Failure(
                                        message = "Ability '${name.value.text}' uses a `where ${maybeTypeVar.text}: …` bound, " +
                                            "but Mezze places constraints on individual operations via `with`, not at the ability level.",
                                        position = maybeTypeVar.position,
                                        line = maybeTypeVar.line,
                                        column = maybeTypeVar.column,
                                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0119_ABILITY_LEVEL_CONSTRAINT,
                                        isFatal = true,
                                        hints = listOf(
                                            "move the constraint onto the operation(s) that need it, e.g.:",
                                            "    ability ${name.value.text} for $receiverTypeParam where {",
                                            "        operation_name: { it: $receiverTypeParam, ... } with <Ability> $receiverTypeParam -> ...",
                                            "    }",
                                        ),
                                    )
                                }
                            }
                        }

                        when (whereToken) {
                            is ParseResult.Success -> {
                                val stream4 = skipNewlines(whereToken.remaining)
                                val lbrace = tok(TokenType.LBRACE)(stream4)

                                when (lbrace) {
                                    is ParseResult.Success -> {
                                        // skipNewlinesOnly so a `## doc` above the FIRST op survives.
                                        val stream5 = skipNewlinesOnly(lbrace.remaining)
                                        val abilityOpsResult = parseCommaSeparatedOps(
                                            stream5, abilityOperationParser,
                                            "Missing ',' between ability methods. Ability methods must be comma-separated.",
                                            "method", "a method (`name: { param: Type } -> ReturnType`)",
                                            attachDoc = { op, doc -> if (doc != null) op.copy(doc = doc) else op }
                                        )
                                        when (abilityOpsResult) {
                                            is ParseResult.Failure -> return abilityOpsResult
                                            is ParseResult.Success -> {}
                                        }
                                        val (operations, abilityOpsStream) = (abilityOpsResult as ParseResult.Success).value

                                        val stream6 = skipNewlines(abilityOpsStream)
                                        val rbrace = tok(TokenType.RBRACE)(stream6)

                                        when (rbrace) {
                                            is ParseResult.Success -> {
                                                val file = currentFile ?: "<unknown>"
                                                val loc = spanLoc(abilityToken.value, rbrace.value, file)
                                                ParseResult.Success(
                                                    ParsedAbilityDecl(
                                                        name = name.value.text,
                                                        typeParams = typeParams,
                                                        receiverTypeParam = receiverTypeParam,
                                                        // Associated types from `having` clause.
                                                        associatedTypes = associatedTypes,
                                                        operations = operations,
                                                        loc = loc
                                                    ),
                                                    rbrace.remaining
                                                )
                                            }
                                            is ParseResult.Failure -> {
                                                // If we parsed no operations and see an identifier, try parsing an operation to get a better error
                                                if (operations.isEmpty() && stream6.current()?.type == TokenType.IDENTIFIER) {
                                                    when (val opError = abilityOperationParser(stream6)) {
                                                        is ParseResult.Failure -> opError  // Return the more specific operation parsing error
                                                        is ParseResult.Success -> rbrace  // Shouldn't happen, but return generic error
                                                    }
                                                } else {
                                                    rbrace
                                                }
                                            }
                                        }
                                    }
                                    is ParseResult.Failure -> lbrace
                                }
                            }
                            is ParseResult.Failure -> whereToken
                        }
                    }
                    is ParseResult.Failure -> stream1.gotFailure("Expected the ability's name after `ability`, but got ", hints = listOf("an ability is written `ability Name for 'a where { … }`"))
                }
            }
            is ParseResult.Failure -> abilityToken
        }
    }

internal val ParseSession.abilityOperationParser: Parser<ParsedAbilityOp> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(name.remaining)
                val colon = tok(TokenType.COLON)(stream1)

                when (colon) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(colon.remaining)
                        val functionType = functionTypeAnnotation(stream2)

                        when (functionType) {
                            is ParseResult.Success -> {
                                val funcType = functionType.value as? ParsedFunctionType
                                if (funcType != null) {
                                    val file = currentFile ?: "<unknown>"
                                    val loc = spanLocTo(name.value, functionType.remaining, file)
                                    // Validation of effects (no <...> or <*>) is done in typechecker
                                    ParseResult.Success(
                                        ParsedAbilityOp(
                                            name.value.text,
                                            funcType.paramType,
                                            funcType.returnType,
                                            funcType.effects,
                                            funcType.abilityConstraints,
                                            null,
                                            loc
                                        ),
                                        functionType.remaining
                                    )
                                } else {
                                    operationNotAFunction(
                                        "ability operation '${name.value.text}'", functionType.value, stream2, functionType.remaining,
                                        "${name.value.text}: { param: Type } -> ReturnType",
                                    )
                                }
                            }
                            is ParseResult.Failure -> functionType
                        }
                    }
                    is ParseResult.Failure -> colon
                }
            }
            is ParseResult.Failure -> name
        }
    }


internal fun ParseSession.parseImplAbilityDeclaration(stream: TokenStream): ParseResult<ParsedDecl> {
        // Also supports qualified: impl module::Encode for Int where { operations }
        val implToken = tok(TokenType.IMPL)(stream)
        return when (implToken) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(implToken.remaining)

                // Anonymous inherent impl on a structural receiver:
                //   impl [T] where { ... }
                // The parseQualifiedRef path below requires an identifier
                // at the receiver, so [T] must dispatch here first. Once
                // implTargetTypeAnnotation consumes the [T], we expect
                // `where` and thread through the same operations-block
                // parser as the identifier form. #impl-list-inherent.
                if (stream1.current()?.type == TokenType.LBRACKET) {
                    val typeResult = implTargetTypeAnnotation(stream1)
                    when (typeResult) {
                        is ParseResult.Success -> {
                            val afterType = skipNewlines(typeResult.remaining)
                            val whereForList = tok(TokenType.WHERE)(afterType)
                            return when (whereForList) {
                                is ParseResult.Success -> {
                                    parseImplAbilityOperationsBlock(
                                        implToken, null,
                                        listOf(typeResult.value),
                                        emptyMap(), whereForList
                                    )
                                }
                                is ParseResult.Failure -> whereForList
                            }
                        }
                        is ParseResult.Failure -> return typeResult
                    }
                }

                val firstRefResult = parseQualifiedRef(stream1)

                when (firstRefResult) {
                    is ParseResult.Success -> {
                        val firstRef = firstRefResult.value
                        val stream2 = skipNewlines(firstRefResult.remaining)

                        val forToken = tok(TokenType.FOR)(stream2)

                        when (forToken) {
                            is ParseResult.Success -> {
                                // Named impl: impl AbilityName for TargetType where { ... }
                                val abilityRef = firstRef
                                val streamAfterFor = skipNewlines(forToken.remaining)

                                parseImplAbilityBody(implToken, abilityRef, streamAfterFor)
                            }
                            is ParseResult.Failure -> {
                                val nextToken = stream2.current()
                                if (nextToken?.type == TokenType.WHERE) {
                                    // Anonymous impl: impl Type where { ... }
                                    val file = currentFile ?: "<unknown>"
                                    val targetType = ParsedNamedType(firstRef.localName, firstRef.loc)
                                    val targetTypes = listOf(targetType)

                                    val whereToken = tok(TokenType.WHERE)(stream2)
                                    when (whereToken) {
                                        is ParseResult.Success -> {
                                            parseImplAbilityOperationsBlock(implToken, null, targetTypes, emptyMap(), whereToken)
                                        }
                                        is ParseResult.Failure -> whereToken
                                    }
                                } else {
                                    // Could be ability impl with type args:
                                    //   impl Eq 'a for ['a] where { ... }                           (type variable)
                                    //   impl Into Str for Int where { ... }                          (concrete type)
                                    //   impl TryInto Int |ConversionError {msg: Str}| for Str where  (variant type)
                                    //   impl TryInto Int {msg: Str} for Str where                    (record type)
                                    // Any type annotation is allowed between the ability name and 'for'.
                                    var argStream = stream2
                                    val abilityTypeArgs = mutableListOf<ParsedTypeAnnotation>()
                                    while (true) {
                                        parseTick(argStream)  // anti-hang: bounded work per iteration
                                        // Stop if we see 'for' — that ends the type args
                                        val nextTok = argStream.current()
                                        if (nextTok?.type == TokenType.FOR) break

                                        // FLAT here, unlike the target after `for`:
                                        // these arguments fill the ability's parameter
                                        // SLOTS one atom each, mirroring the ability
                                        // declaration's own `for 'k 'v` list. See
                                        // implAbilityArgTypeAnnotation.
                                        val typeResult = implAbilityArgTypeAnnotation(argStream)
                                        when (typeResult) {
                                            is ParseResult.Success -> {
                                                abilityTypeArgs.add(typeResult.value)
                                                argStream = skipNewlines(typeResult.remaining)
                                            }
                                            is ParseResult.Failure -> break
                                        }
                                    }
                                    if (abilityTypeArgs.isNotEmpty()) {
                                        val forToken2 = tok(TokenType.FOR)(argStream)
                                        when (forToken2) {
                                            is ParseResult.Success -> {
                                                // Generic ability impl with type args
                                                val abilityRef = firstRef
                                                val streamAfterFor = skipNewlines(forToken2.remaining)
                                                parseImplAbilityBody(implToken, abilityRef, streamAfterFor, abilityTypeArgs)
                                            }
                                            is ParseResult.Failure -> {
                                                // e.g., impl Option 'a where { ... }
                                                val whereToken2 = tok(TokenType.WHERE)(argStream)
                                                when (whereToken2) {
                                                    is ParseResult.Success -> {
                                                        val file = currentFile ?: "<unknown>"
                                                        val loc = spanLocTo(firstRef.loc.let {
                                                            argStream.tokens.getOrNull(0) ?: argStream.tokens.last()
                                                        }, argStream, file)
                                                        val targetType = ParsedTypeApp(
                                                            firstRef.localName,
                                                            abilityTypeArgs,
                                                            loc
                                                        )
                                                        parseImplAbilityOperationsBlock(implToken, null, listOf(targetType), emptyMap(), whereToken2)
                                                    }
                                                    is ParseResult.Failure -> forToken2
                                                }
                                            }
                                        }
                                    } else {
                                        // Not 'for', not 'where', no type args — fail so effect impl parser can try
                                        forToken
                                    }
                                }
                            }
                        }
                    }
                    is ParseResult.Failure -> firstRefResult
                }
            }
            is ParseResult.Failure -> implToken
        }
    }

    private fun ParseSession.parseImplAbilityBody(
        implToken: ParseResult.Success<Token>,
        abilityRef: ParsedQualifiedRef,
        streamAfterFor: TokenStream,
        abilityTypeArgs: List<ParsedTypeAnnotation> = emptyList()
    ): ParseResult<ParsedDecl> {
        // A capitalized type name followed by type variables ('a, 'b) or structural types
        // ([T], {fields}) is parsed as a type application (e.g., Option 'a → ParsedTypeApp).
        // A capitalized type name followed by another capitalized type name means separate target types
        // (e.g., String Int for multi-parameter abilities).
        val targetTypes = mutableListOf<ParsedTypeAnnotation>()
        var currentStream = streamAfterFor

        val firstType = implTargetTypeAnnotation(currentStream)
        return when (firstType) {
            is ParseResult.Success -> {
                targetTypes.add(firstType.value)
                currentStream = skipNewlines(firstType.remaining)

                while (true) {
                    parseTick(currentStream)  // anti-hang: bounded work per iteration
                    val nextToken = currentStream.current()
                    if (nextToken?.type == TokenType.WHERE || nextToken?.type == TokenType.HAVING) {
                        break
                    }
                    val nextType = implTargetTypeAnnotation(currentStream)
                    when (nextType) {
                        is ParseResult.Success -> {
                            targetTypes.add(nextType.value)
                            currentStream = skipNewlines(nextType.remaining)
                        }
                        is ParseResult.Failure -> break
                    }
                }

                val stream3 = skipNewlines(currentStream)

                val bindingsResult = parseAssociatedTypeBindings(stream3, abilityRef.localName, "impl")
                val (associatedTypeBindings, streamAfterHaving) = when (bindingsResult) {
                    is ParseResult.Success -> Pair(bindingsResult.value.bindings, bindingsResult.value.stream)
                    is ParseResult.Failure -> return bindingsResult
                }

                val stream3d = skipNewlines(streamAfterHaving)
                val whereToken = tok(TokenType.WHERE)(stream3d)

                when (whereToken) {
                    is ParseResult.Success -> {
                        parseImplAbilityOperationsBlock(implToken, abilityRef, targetTypes, associatedTypeBindings, whereToken, abilityTypeArgs)
                    }
                    is ParseResult.Failure -> whereToken
                }
            }
            is ParseResult.Failure -> firstType
        }
    }

    private fun ParseSession.parseImplAbilityOperationsBlock(
        implToken: ParseResult.Success<Token>,
        abilityRef: ParsedQualifiedRef?,
        targetTypes: List<ParsedTypeAnnotation>,
        associatedTypeBindings: Map<String, ParsedTypeAnnotation>,
        whereToken: ParseResult.Success<Token>,
        abilityTypeArgs: List<ParsedTypeAnnotation> = emptyList()
    ): ParseResult<ParsedDecl> {
        val stream4 = skipNewlines(whereToken.remaining)
        val lbrace = tok(TokenType.LBRACE)(stream4)

        return when (lbrace) {
            is ParseResult.Success -> {
                // skipNewlinesOnly so a `## doc` above the FIRST op survives.
                val stream5 = skipNewlinesOnly(lbrace.remaining)

                val implOpsResult = parseCommaSeparatedOps(
                    stream5, implAbilityOperationParser,
                    "Missing ',' between ability impl methods. Methods must be comma-separated.",
                    "method", "a method (`name = { param } -> …`)",
                    attachDoc = { op, doc -> if (doc != null) op.copy(doc = doc) else op }
                )
                when (implOpsResult) {
                    is ParseResult.Failure -> return implOpsResult
                    is ParseResult.Success -> {}
                }
                val (operations, implOpsStream) = (implOpsResult as ParseResult.Success).value

                val stream6 = skipNewlines(implOpsStream)
                val rbrace = tok(TokenType.RBRACE)(stream6)

                when (rbrace) {
                    is ParseResult.Success -> {
                        val implTarget = if (abilityRef != null) {
                            ParsedImplTarget.Named(abilityRef)
                        } else {
                            ParsedImplTarget.Inherent
                        }
                        val file = currentFile ?: "<unknown>"
                        val loc = spanLoc(implToken.value, rbrace.value, file)
                        // (`'a`, `'b`, …) that appears in abilityTypeArgs or
                        // targetTypes is an implicit quantifier of the impl.
                        // E.g., `impl Eq 'a for Option 'a` → forallVars = ["'a"].
                        val implicitForallVars = collectTypeVarNames(abilityTypeArgs + targetTypes)
                        ParseResult.Success(
                            ParsedImplAbilityDecl(
                                target = implTarget,
                                targetTypes = targetTypes,
                                abilityTypeArgs = abilityTypeArgs,
                                forallVars = implicitForallVars,
                                associatedTypeBindings = associatedTypeBindings,
                                operations = operations,
                                loc = loc
                            ),
                            rbrace.remaining
                        )
                    }
                    is ParseResult.Failure -> rbrace
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }

/**
 * Parse the TARGET of an impl -- what comes after `for`.
 *
 * JUXTAPOSITION IS APPLICATION here, as in every other type position: after a
 * capitalised constructor, a type variable (`'a`), a seq type (`[T]`) and a
 * capitalised name are all consumed as arguments, so `impl Norm for Box Int` is
 * one applied target and reads the way `Box Int` reads everywhere else.
 *
 * The two positions in an impl header are DIFFERENT, and deliberately:
 *
 *   impl Convert Int for Box Str
 *        ^^^^^^^^^^^     ^^^^^^^
 *        a flat LIST     ONE type
 *
 * Before `for` the arguments fill the ability's parameter slots, one atom each,
 * mirroring the ability declaration's own `ability Convert for 'a 'b` -- see
 * [implAbilityArgTypeAnnotation]. After `for` there is a single receiver type,
 * so nothing competes with application and the ordinary reading applies.
 *
 * That split is what makes `impl Norm for Box Int` writable. One position
 * cannot do both: a grammar that reads `Box Int` as an application cannot also
 * read `Int Str` as two targets. A multi-parameter ability therefore fills its
 * other slots before the `for` (`impl Convert Int for Str`), which is not a new
 * spelling -- every consumer builds the tuple `abilityTypeArgs + targetTypes`
 * with the receiver LAST (AbilityChecker, ImplValidator, TypedAstBuilder and the
 * coherence check all spell it out), so the two forms were always one tuple.
 *
 * Several targets still parse when separated by a NEWLINE, which the caller's
 * loop skips -- that is how the multiline signature form keeps working.
 */
/**
 * Parse ONE of the ability type arguments that precede `for`.
 *
 * FLAT: a capitalised name is NOT consumed as an argument, because each atom
 * here fills a separate ability parameter slot. `impl TryInto Int for Str` fills
 * `ability TryInto 'to for 'from`; `impl Result Response HttpError where` (an
 * inherent impl, stdlib std::effects::http) fills two slots of `Result`.
 *
 * An APPLIED argument in this position is parenthesised, the way an argument
 * that is itself an application has to be in any curried position.
 *
 * The mirror of [implTargetTypeAnnotation], whose doc comment has the diagram.
 */
internal val ParseSession.implAbilityArgTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val first = simpleTypeArgument(stream)
        when (first) {
            is ParseResult.Success -> {
                val firstAnnotation = first.value
                if (firstAnnotation is ParsedNamedType && firstAnnotation.name[0].isUpperCase()) {
                    val args = mutableListOf<ParsedTypeAnnotation>()
                    var currentStream = first.remaining
                    while (true) {
                        parseTick(currentStream)  // anti-hang: bounded work per iteration
                        val nextTok = currentStream.current()
                        if (nextTok != null && nextTok.type == TokenType.IDENTIFIER &&
                            nextTok.text.startsWith("'")
                        ) {
                            val argResult = simpleTypeArgument(currentStream)
                            when (argResult) {
                                is ParseResult.Success -> {
                                    args.add(argResult.value)
                                    currentStream = argResult.remaining
                                }
                                is ParseResult.Failure -> break
                            }
                        } else if (nextTok != null && nextTok.type == TokenType.LBRACKET) {
                            val argResult = seqTypeAnnotation(currentStream)
                            when (argResult) {
                                is ParseResult.Success -> {
                                    args.add(argResult.value)
                                    currentStream = argResult.remaining
                                }
                                is ParseResult.Failure -> break
                            }
                        } else {
                            break
                        }
                    }
                    if (args.isNotEmpty()) {
                        val file = currentFile ?: "<unknown>"
                        val loc = spanLocTo(stream.current()!!, currentStream, file)
                        ParseResult.Success(ParsedTypeApp(firstAnnotation.name, args, loc), currentStream)
                    } else {
                        first
                    }
                } else {
                    first
                }
            }
            is ParseResult.Failure -> first
        }
    }

internal val ParseSession.implTargetTypeAnnotation: Parser<ParsedTypeAnnotation>
    get() = { stream ->
        val first = simpleTypeArgument(stream)
        when (first) {
            is ParseResult.Success -> {
                val firstAnnotation = first.value
                // Only try to collect type variable args for capitalized type constructors
                if (firstAnnotation is ParsedNamedType && firstAnnotation.name[0].isUpperCase()) {
                    val args = mutableListOf<ParsedTypeAnnotation>()
                    var currentStream = first.remaining
                    while (true) {
                        parseTick(currentStream)  // anti-hang: bounded work per iteration
                        val nextTok = currentStream.current()
                        // A type variable ('a), a capitalised name (Int), a seq type
                        // ([T]) or a record type ({fields}) are all ARGUMENTS -- see
                        // the function's doc comment for why the capitalised case
                        // cannot be the multi-target reading as well.
                        if (nextTok != null && nextTok.type == TokenType.IDENTIFIER &&
                            (nextTok.text.startsWith("'") || nextTok.text[0].isUpperCase())
                        ) {
                            val argResult = simpleTypeArgument(currentStream)
                            when (argResult) {
                                is ParseResult.Success -> {
                                    args.add(argResult.value)
                                    currentStream = argResult.remaining
                                }
                                is ParseResult.Failure -> break
                            }
                        } else if (nextTok != null && nextTok.type == TokenType.LBRACKET) {
                            // Seq type like ['a]
                            val argResult = seqTypeAnnotation(currentStream)
                            when (argResult) {
                                is ParseResult.Success -> {
                                    args.add(argResult.value)
                                    currentStream = argResult.remaining
                                }
                                is ParseResult.Failure -> break
                            }
                        } else {
                            break
                        }
                    }
                    if (args.isNotEmpty()) {
                        val file = currentFile ?: "<unknown>"
                        val loc = spanLocTo(stream.current()!!, currentStream, file)
                        ParseResult.Success(ParsedTypeApp(firstAnnotation.name, args, loc), currentStream)
                    } else {
                        first // No args, return as simple identifier
                    }
                } else {
                    first // Not a capitalized identifier — return as-is (seq type, record, etc.)
                }
            }
            is ParseResult.Failure -> first
        }
    }

internal val ParseSession.implAbilityOperationParser: Parser<ParsedImplOp> get() = { stream ->
        //   or:  operationName = implementation (type inferred from ability declaration)
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(name.remaining)
                val colon = tok(TokenType.COLON)(stream1)

                when (colon) {
                    is ParseResult.Success -> {
                        // With explicit type annotation
                        val stream2 = skipNewlines(colon.remaining)
                        val functionType = functionTypeAnnotation(stream2)

                        when (functionType) {
                            is ParseResult.Success -> {
                                val funcType = functionType.value as? ParsedFunctionType
                                if (funcType != null) {
                                    val stream3 = skipNewlines(functionType.remaining)
                                    val assign = tok(TokenType.ASSIGN)(stream3)

                                    when (assign) {
                                        is ParseResult.Success -> {
                                            val stream4 = skipNewlines(assign.remaining)
                                            val impl = expressionFast(stream4)

                                            when (impl) {
                                                is ParseResult.Success -> {
                                                    val file = currentFile ?: "<unknown>"
                                                    val loc = spanLocTo(name.value, impl.remaining, file)
                                                    ParseResult.Success(
                                                        ParsedImplOp(
                                                            name.value.text,
                                                            funcType.paramType,
                                                            funcType.returnType,
                                                            impl.value,
                                                            funcType.abilityConstraints,
                                                            loc = loc
                                                        ),
                                                        impl.remaining
                                                    )
                                                }
                                                is ParseResult.Failure -> impl
                                            }
                                        }
                                        is ParseResult.Failure -> assign
                                    }
                                } else {
                                    operationNotAFunction(
                                        "impl operation '${name.value.text}'", functionType.value, stream2, functionType.remaining,
                                        "${name.value.text}: { param: Type } -> ReturnType = { param } -> …",
                                    )
                                }
                            }
                            is ParseResult.Failure -> functionType
                        }
                    }
                    is ParseResult.Failure -> {
                        val assign = tok(TokenType.ASSIGN)(stream1)
                        when (assign) {
                            is ParseResult.Success -> {
                                val stream2 = skipNewlines(assign.remaining)
                                val impl = expressionFast(stream2)

                                when (impl) {
                                    is ParseResult.Success -> {
                                        val file = currentFile ?: "<unknown>"
                                        val loc = spanLocTo(name.value, impl.remaining, file)
                                        ParseResult.Success(
                                            ParsedImplOp(
                                                name.value.text,
                                                null,  // Type will be inferred by typechecker
                                                null,  // Type will be inferred by typechecker
                                                impl.value,
                                                emptyList(),
                                                loc = loc
                                            ),
                                            impl.remaining
                                        )
                                    }
                                    is ParseResult.Failure -> impl
                                }
                            }
                            is ParseResult.Failure -> assign
                        }
                    }
                }
            }
            is ParseResult.Failure -> name
        }
    }


internal fun ParseSession.parseUseDeclaration(stream: TokenStream, visibility: Visibility): ParseResult<ParsedDecl> {
        //   or:  use std::math::{trig, random}
        //   or:  use std::math::basic as m
        val useToken = tok(TokenType.USE)(stream)
        return when (useToken) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val stream1 = skipNewlines(useToken.remaining)

                val pathSegments = mutableListOf<String>()
                // Where each segment is written: an import error points at the one that is wrong.
                val segmentLocs = mutableListOf<Loc>()
                var currentStream = stream1

                val firstSegment = identifierParser(currentStream)
                when (firstSegment) {
                    is ParseResult.Success -> {
                        pathSegments.add(firstSegment.value.text)
                        segmentLocs.add(tokenLoc(firstSegment.value, file))
                        currentStream = firstSegment.remaining

                        @Suppress("ControlFlowWithEmptyBody")
                        while (true) {
                            val doubleColon = tok(TokenType.DOUBLE_COLON)(currentStream)
                            when (doubleColon) {
                                is ParseResult.Success -> {
                                    val nextStream = skipNewlines(doubleColon.remaining)

                                    val lbrace = tok(TokenType.LBRACE)(nextStream)
                                    if (lbrace is ParseResult.Success) {
                                        // Selective import: parse {item1, item2, ...}
                                        val stream2 = skipNewlines(lbrace.remaining)
                                        val items = sepByWithNewlines(
                                            importItemParser,
                                            tok(TokenType.COMMA)
                                        )(stream2)

                                        return when (items) {
                                            is ParseResult.Success -> {
                                                val stream3 = skipNewlines(items.remaining)
                                                val rbrace = tok(TokenType.RBRACE)(stream3)

                                                when (rbrace) {
                                                    is ParseResult.Success -> {
                                                        val modulePath = ParsedModulePath(pathSegments)
                                                        val loc = spanLoc(useToken.value, rbrace.value, file)
                                                        val path = ParsedUsePath.Selective(modulePath, items.value, loc, segmentLocs.toList())
                                                        ParseResult.Success(
                                                            if (visibility == Visibility.PUBLIC) {
                                                                ParsedPubUseDecl(path, null, loc = loc)
                                                            } else {
                                                                ParsedUseDecl(path, null, loc = loc)
                                                            },
                                                            rbrace.remaining
                                                        )
                                                    }
                                                    is ParseResult.Failure -> {
                                                        val last = items.value.lastOrNull()
                                                        // `use m::{ a b }`, `use m::{ {`, `use m::{ a,`: an item list's own words.
                                                        if (stream3.current()?.type == TokenType.EOF) rbrace
                                                        else if (last == null) stream3.gotFailure(
                                                            "Expected a name to import or `}`, but got ",
                                                            hints = listOf("a list of imports is written `use std::str::{ size, trim }`"),
                                                        ) else stream3.gotFailure(
                                                            "Expected `,` or `}` after `${last.alias ?: last.name}` in the list of imports, but got ",
                                                            hints = listOf("names are separated by commas: `use std::str::{ size, trim }`"),
                                                        )
                                                    }
                                                }
                                            }
                                            is ParseResult.Failure -> items
                                        }
                                    }

                                    // Not selective import, parse next segment
                                    val nextSegment = identifierParser(nextStream)
                                    when (nextSegment) {
                                        is ParseResult.Success -> {
                                            pathSegments.add(nextSegment.value.text)
                                            segmentLocs.add(tokenLoc(nextSegment.value, file))
                                            currentStream = nextSegment.remaining
                                            // Continue loop
                                        }
                                        is ParseResult.Failure -> {
                                            val currentToken = nextStream.current()
                                            val keywords = listOf(
                                                TokenType.EFFECT, TokenType.TYPE, TokenType.ABILITY,
                                                TokenType.IMPL, TokenType.LET, TokenType.MATCH,
                                                TokenType.IF, TokenType.DO, TokenType.PERFORM
                                            )
                                            if (currentToken != null && currentToken.type in keywords) {
                                                return nextStream.failure(
                                                    "'${currentToken.text}' is a reserved keyword and cannot be used in module paths.\n" +
                                                    "   The module is likely named differently. Try:\n" +
                                                    "   • 'std::effects::...' instead of 'std::effect::...'\n" +
                                                    "   • Check the module documentation for the correct path"
                                                )
                                            }
                                            return nextStream.gotFailure(
                                                "Expected a module name or `{ … }` after `::`, but got ",
                                                hints = listOf("a path is written `use std::str` or `use std::str::{ size, trim }`"),
                                            )
                                        }
                                    }
                                }
                                is ParseResult.Failure -> {
                                    val streamAfterPath = skipNewlines(currentStream)
                                    val asKeyword = keyword("as", TokenType.IDENTIFIER)(streamAfterPath)

                                    val alias = when (asKeyword) {
                                        is ParseResult.Success -> {
                                            val stream2 = skipNewlines(asKeyword.remaining)
                                            val aliasName = identifierParser(stream2)
                                            when (aliasName) {
                                                is ParseResult.Success -> {
                                                    currentStream = aliasName.remaining
                                                    aliasName.value.text
                                                }
                                                is ParseResult.Failure -> return aliasName
                                            }
                                        }
                                        is ParseResult.Failure -> null
                                    }

                                    val modulePath = ParsedModulePath(pathSegments)
                                    val loc = spanLocTo(useToken.value, currentStream, file)
                                    val path = ParsedUsePath.Module(modulePath, loc, segmentLocs.toList())
                                    return ParseResult.Success(
                                        if (visibility == Visibility.PUBLIC) {
                                            ParsedPubUseDecl(path, alias, loc = loc)
                                        } else {
                                            ParsedUseDecl(path, alias, loc = loc)
                                        },
                                        currentStream
                                    )
                                }
                            }
                        }

                        @Suppress("UNREACHABLE_CODE")
                        stream.failure("Unexpected error in use declaration")
                    }
                    is ParseResult.Failure -> currentStream.gotFailure(
                        "Expected a module path after `use`, but got ",
                        hints = listOf("a path is written `use std::str` or `use std::str::{ size, trim }`"),
                    )
                }
            }
            is ParseResult.Failure -> useToken
        }
    }

internal val ParseSession.importItemParser: Parser<ParsedImportItem> get() = { stream ->
        val name = identifierParser(stream)
        when (name) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                val stream1 = skipNewlines(name.remaining)
                val asKeyword = keyword("as", TokenType.IDENTIFIER)(stream1)

                when (asKeyword) {
                    is ParseResult.Success -> {
                        // Has alias
                        val stream2 = skipNewlines(asKeyword.remaining)
                        val aliasName = identifierParser(stream2)

                        when (aliasName) {
                            is ParseResult.Success -> {
                                val loc = spanLoc(name.value, aliasName.value, file)
                                ParseResult.Success(
                                    ParsedImportItem(name.value.text, aliasName.value.text, loc),
                                    aliasName.remaining
                                )
                            }
                            is ParseResult.Failure -> aliasName
                        }
                    }
                    is ParseResult.Failure -> {
                        val loc = tokenLoc(name.value, file)
                        ParseResult.Success(
                            ParsedImportItem(name.value.text, null, loc),
                            stream1
                        )
                    }
                }
            }
            is ParseResult.Failure -> name
        }
    }

/**
 * Collect every type variable name (`'a`, `'b`, …) that appears anywhere
 * in the given type annotations. Preserves first-occurrence order, no
 * duplicates. Used to derive implicit `forallVars` on `impl` decls — the
 * surface syntax doesn't list quantifiers explicitly; whatever type vars
 * appear in the abilityTypeArgs / targetTypes ARE the quantifiers.
 */
internal fun collectTypeVarNames(annotations: List<ParsedTypeAnnotation>): List<String> {
    val seen = LinkedHashSet<String>()
    for (ann in annotations) collectTypeVarNamesInto(ann, seen)
    return seen.toList()
}

internal fun collectTypeVarNamesInto(ann: ParsedTypeAnnotation, out: MutableSet<String>) {
    when (ann) {
        is ParsedNamedType -> if (ann.name.startsWith("'")) out.add(ann.name)
        is ParsedQualifiedType -> Unit
        is ParsedTypeApp -> for (a in ann.args) collectTypeVarNamesInto(a, out)
        is ParsedFunctionType -> {
            collectTypeVarNamesInto(ann.paramType, out)
            collectTypeVarNamesInto(ann.returnType, out)
        }
        is ParsedRecordType -> for (e in ann.entries) collectTypeVarNamesInto(e.type, out)
        is ParsedVariantType -> for (c in ann.constructors) c.dataType?.let { collectTypeVarNamesInto(it, out) }
        is ParsedSeqType -> collectTypeVarNamesInto(ann.elementType, out)
        is ParsedEffectRow, is ParsedEffectAnnotation -> Unit
    }
}
