package com.mezze.language.parser.internal

import com.mezze.language.parsedast.*
import com.mezze.language.parser.*

import com.mezze.language.parser.internal.lib.*
// Let binding pattern parser (for irrefutable patterns in let bindings)
internal val ParseSession.letBindingPattern: Parser<ParsedPattern>
    get() = parser@{ stream ->
        // `let _ = expr` binds nothing. `_` is a PATTERN wildcard for one positional value (`[_, b]`,
        // `_ -> …`; `let { a, ... } = r` ignores the rest of a record); a whole `let` of it is either an
        // expression statement wearing a binding (in a `do`, write the expression on
        // its own: its effects run and its value is dropped) or, at the top level,
        // nothing at all (the top level is for definitions and performs no effects).
        if (stream.current()?.type == TokenType.PLACEHOLDER) {
            return@parser ParseResult.Failure(
                "`let _ = …` binds nothing. Inside a `do`, write the expression on its own line: " +
                    "it still runs, and its value is dropped. At the top level there is nothing to " +
                    "run, so remove it. `_` is for patterns: `[_, b]`, `_ -> …`.",
                stream.getSourcePosition(),
                stream.getSourceLine(),
                stream.getSourceColumn(),
                isFatal = true,
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0128_INVALID_LET_BINDING_TARGET,
            )
        }
        when (val r = memo(4) {
            Parsers.oneOf(
                standaloneRecordPattern,
                variablePatternForLet
            )
        }(stream)) {
            is ParseResult.Success -> r
            is ParseResult.Failure ->
                // `oneOf` surfaces ONE alternative's low-level failure here —
                // usually the wildcard's "Expected '_'", which misdiagnoses
                // `let 3 = x` (the real problem isn't a missing `_`). Replace it
                // with what a let can actually bind + what was there — but ONLY
                // when no alternative made progress past the first token. A
                // deeper failure (r.position advanced) means an alternative
                // committed and produced a SPECIFIC error — e.g. `let scope = …`
                // parsed the name then hit the reserved-name check, or a record
                // pattern failed mid-way — and that error is the right one to keep.
                if (r.isFatal || r.position > stream.getSourcePosition()) r
                else stream.failure(
                    "A `let` binds a name or a `{ … }` destructuring " +
                        "pattern, but got ${com.mezze.language.parser.tokenGotDescription(stream.current())}",
                    code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0128_INVALID_LET_BINDING_TARGET,
                    hints = listOf("name the binding, e.g. `let x = ...`")
                )
        }
    }

// Variable pattern for let bindings - simple identifier becomes ParsedVariablePattern
internal val ParseSession.variablePatternForLet: Parser<ParsedPattern>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val name = ident.value.text
                val reservedError = checkReservedName(name)
                if (reservedError != null) {
                    // Fatal for `it`: a `let it` inside a `do` would otherwise
                    // backtrack and surface as "Do block is empty".
                    ParseResult.Failure(
                        reservedError,
                        ident.remaining.getSourcePosition(),
                        ident.value.line,
                        ident.value.column,
                        isFatal = name == PARAM_ONLY_NAME,
                    )
                } else if (name.first().isUpperCase()) {
                    // An uppercase name is a CONSTRUCTOR everywhere else in the
                    // language, so a use site reads it as one: `let MAX = 100` was
                    // accepted here, and `n > MAX` then failed with "expected Int, got
                    // | MAX |" — the binding silently unreachable, the error pointing
                    // at the use instead of the cause. Refuse it where it is defined.
                    // Covers top-level and do-block lets alike: both bind through here.
                    val lower = name.replaceFirstChar { it.lowercaseChar() }
                    val suggestion = if (name.all { !it.isLetter() || it.isUpperCase() }) name.lowercase() else lower
                    ParseResult.Failure(
                        message = "`let $name` — a name starting with an uppercase letter is a " +
                            "constructor, so every use of it would be read as a variant. " +
                            "Name the binding in lowercase: `let $suggestion`.",
                        position = ident.value.position,
                        line = ident.value.line,
                        column = ident.value.column,
                        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0134_LET_NAME_UPPERCASE,
                        isFatal = true,
                    )
                } else {
                    val file = currentFile ?: "<unknown>"
                    ParseResult.Success(
                        ParsedVariablePattern(
                            name,
                            tokenLoc(ident.value, file)
                        ),
                        ident.remaining
                    )
                }
            }
            is ParseResult.Failure -> ident
        }
    }

// Array pattern parser.
//
//   []                 empty            [a, b]           exactly 2
//   [first, ...]       1 or more        [first, ...rest] 1 or more, `rest` = the tail
//   [first, ..., last] 2 or more        [..., last]      1 or more
//
// `_` is one positional element; `...` is "the rest": at most once, anywhere, and
// unnamed unless it is last (only a tail is a list worth binding).
internal val ParseSession.seqPattern: Parser<ParsedPattern>
    get() = parser@{ stream ->
        val lbracket = tok(TokenType.LBRACKET)(stream)
        if (lbracket !is ParseResult.Success) return@parser lbracket as ParseResult.Failure
        val file = currentFile ?: "<unknown>"
        fun fatal(at: TokenStream, msg: String): ParseResult.Failure =
            ParseResult.Failure(msg, at.getSourcePosition(), at.getSourceLine(), at.getSourceColumn(), isFatal = true)

        val elements = mutableListOf<ParsedPattern>()
        var restName: String? = null
        var restIndex = -1
        var s = skipNewlines(lbracket.remaining)
        while (s.current()?.type != TokenType.RBRACKET) {
            if (s.current()?.type == TokenType.ELLIPSIS) {
                if (restName != null) return@parser fatal(s,
                    "A list pattern can have only one `...`: with two, which elements each one takes would be ambiguous.")
                val afterDots = s.advance()
                when (afterDots.current()?.type) {
                    TokenType.PLACEHOLDER -> return@parser fatal(afterDots,
                        "Write `...` on its own to ignore the rest: `..._` is not a thing (`_` is one element, `...` is the rest).")
                    TokenType.IDENTIFIER -> {
                        val ident = identifierParser(afterDots) as? ParseResult.Success
                            ?: return@parser fatal(afterDots, "Expected a name after `...`")
                        val name = ident.value.text
                        checkReservedName(name)?.let { return@parser fatal(afterDots, it) }
                        var next = skipNewlines(ident.remaining)
                        if (next.current()?.type == TokenType.COMMA) next = skipNewlines(next.advance())
                        if (next.current()?.type != TokenType.RBRACKET) return@parser fatal(next,
                            "A named rest (`...$name`) must be the last element: it binds the tail of the list. " +
                                "To skip elements in the middle, write `...` without a name: `[first, ..., last]`.")
                        restName = name; restIndex = elements.size
                        s = next
                        continue
                    }
                    else -> {
                        restName = ParsedSeqPattern.IGNORED_REST; restIndex = elements.size
                        s = skipNewlines(afterDots)
                    }
                }
            } else {
                val pattern = patternParser(s)
                if (pattern !is ParseResult.Success) return@parser pattern as ParseResult.Failure
                elements += pattern.value
                s = skipNewlines(pattern.remaining)
            }
            when (s.current()?.type) {
                TokenType.COMMA -> s = skipNewlines(s.advance())
                TokenType.RBRACKET -> {}
                else -> return@parser s.failure(
                    "Expected ',' to continue the list pattern or ']' to end it, but got ${tokenGotDescription(s.current())}"
                )
            }
        }
        val rbracket = s.current()!!
        val suffix = if (restName == null) 0 else elements.size - restIndex
        ParseResult.Success(
            ParsedSeqPattern(elements.toList(), restName, spanLoc(lbracket.value, rbracket, file), suffixCount = suffix),
            s.advance(),
        )
    }

// Pattern parser (main entry point)
internal val ParseSession.patternParser: Parser<ParsedPattern>
    get() = { stream ->
        // Anti-hang backstop + depth guard: nested patterns (`[[[[…]]]]`,
        // `Name.(Name.(…))`, record patterns) re-enter here, so deep nesting can
        // blow the stack. Tick the work budget and fail cleanly past the depth
        // limit instead of crashing (fuzz-found gap: patterns were unguarded).
        parseTick(stream)
        if (nestDepth >= ParseSession.MAX_NEST_DEPTH) {
            stream.failure(
                "Pattern is nested too deeply (over ${ParseSession.MAX_NEST_DEPTH} levels) — " +
                    "usually runaway or unbalanced brackets.",
                code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0131_NESTING_TOO_DEEP,
                hints = listOf("check for unbalanced `[`/`{`/`(` in the pattern")
            )
        } else {
            nestDepth++
            try {
                memo(3) {
                    Parsers.oneOf(
                        wildcardPattern,
                        literalPattern,
                        seqPattern,
                        standaloneRecordPattern,
                        constructorPattern,
                        variablePattern
                    )
                }(stream)
            } finally {
                nestDepth--
            }
        }
    }

// Standalone record pattern for matching on records directly (not wrapped in a constructor)
// Example: { name, age } -> ...
internal val ParseSession.standaloneRecordPattern: Parser<ParsedPattern>
    get() = parser@{ stream ->
        val lbrace = tok(TokenType.LBRACE)(stream)
        when (lbrace) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbrace.remaining)
                val file = currentFile ?: "<unknown>"

                val firstToken = stream1.current()
                if (firstToken?.type == TokenType.IDENTIFIER) {
                    // A LABEL here: `it` is checked by recordPatternEntryParser,
                    // which knows whether the field is punned (`{ it }`) or not.
                    val reservedError = checkReservedName(firstToken.text, isParameter = true)
                    if (reservedError != null) {
                        return@parser ParseResult.Failure(
                            reservedError,
                            stream1.getSourcePosition(),
                            stream1.getSourceLine(),
                            stream1.getSourceColumn()
                        )
                    }
                }

                val entries = sepEndByWithNewlines(
                    recordPatternEntryParser,
                    tok(TokenType.COMMA)
                )(stream1)

                when (entries) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(entries.remaining)

                        val afterComma = if (stream2.current()?.type == TokenType.COMMA) {
                            skipNewlines(stream2.advance())
                        } else {
                            stream2
                        }

                        val isOpen = afterComma.current()?.type == TokenType.ELLIPSIS

                        val stream3 = if (isOpen) {
                            skipNewlines(afterComma.advance())
                        } else {
                            afterComma
                        }

                        val nestedOr = (if (isOpen) recordRestMisuse(stream3) else null)
                            ?: nestedOrPatternError(stream3)
                        val rbrace = nestedOr ?: tok(TokenType.RBRACE)(stream3)

                        when (rbrace) {
                            is ParseResult.Success -> {
                                val loc = spanLoc(lbrace.value, rbrace.value, file)
                                ParseResult.Success(
                                    ParsedRecordPattern(entries.value, isOpen, loc),
                                    rbrace.remaining
                                )
                            }
                            is ParseResult.Failure -> rbrace
                        }
                    }
                    is ParseResult.Failure -> entries
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }


/**
 * What may follow a record pattern's `...`: only `}`. A record pattern names the fields
 * it needs and ends with `...` to ignore the rest — records are not sliced, so there is
 * no `...rest`, and `...` is always last (fields have no order, one spelling).
 */
internal fun recordRestMisuse(afterDots: TokenStream): ParseResult.Failure? {
    fun fatal(msg: String) = ParseResult.Failure(
        msg, afterDots.getSourcePosition(), afterDots.getSourceLine(), afterDots.getSourceColumn(), isFatal = true)
    return when (afterDots.current()?.type) {
        TokenType.IDENTIFIER -> fatal(
            "A record pattern cannot bind its remaining fields: `...${afterDots.current()!!.text}` is not a thing. " +
                "Name the fields you need and end with `...`: `{ a, ... }`.")
        TokenType.PLACEHOLDER -> fatal("Write `...` on its own to ignore the remaining fields: `..._` is not a thing.")
        TokenType.COMMA -> fatal("`...` always comes last in a record pattern: write `{ a, b, ... }`.")
        else -> null
    }
}

// Wildcard pattern parser
internal val ParseSession.wildcardPattern: Parser<ParsedPattern>
    get() = { stream ->
        val placeholder = tok(TokenType.PLACEHOLDER)(stream)
        when (placeholder) {
            is ParseResult.Success -> {
                val file = currentFile ?: "<unknown>"
                ParseResult.Success(
                    ParsedWildcardPattern(tokenLoc(placeholder.value, file)),
                    placeholder.remaining
                )
            }
            is ParseResult.Failure -> placeholder
        }
    }

// Literal pattern parser
internal val ParseSession.literalPattern: Parser<ParsedPattern>
    get() = { stream ->
        val token = stream.current()
        val file = currentFile ?: "<unknown>"
        when (token?.type) {
            TokenType.INTEGER -> {
                val value = token.text.toLongOrNull()
                if (value != null) {
                    ParseResult.Success(
                        ParsedLiteralPattern(ParsedLiteralValue.IntValue(value), tokenLoc(token, file)),
                        stream.advance()
                    )
                } else {
                    stream.failure("Invalid integer literal '${token.text}'. Integer must be a valid number (e.g., 42, -10, 1_000)")
                }
            }
            TokenType.NAT -> {
                val value = token.text.toLongOrNull()
                if (value != null) {
                    ParseResult.Success(
                        ParsedLiteralPattern(ParsedLiteralValue.NatValue(value), tokenLoc(token, file)),
                        stream.advance()
                    )
                } else {
                    stream.failure("Invalid nat literal '${token.text}'. Natural numbers must be non-negative (e.g., 0n, 42n)")
                }
            }
            TokenType.STRING -> {
                val text = token.text
                val value = if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
                    text.substring(1, text.length - 1)
                } else {
                    text
                }
                val loc = tokenLoc(token, file)

                if (hasUnescapedInterpolation(value)) {
                    parseStringInterpolationPattern(value, stream.advance(), loc)
                } else {
                    val processedValue = processEscapeSequences(value)
                    ParseResult.Success(
                        ParsedLiteralPattern(ParsedLiteralValue.StringValue(processedValue), loc),
                        stream.advance()
                    )
                }
            }
            TokenType.BOOLEAN -> {
                val value = token.text == "true"
                ParseResult.Success(
                    ParsedLiteralPattern(ParsedLiteralValue.BoolValue(value), tokenLoc(token, file)),
                    stream.advance()
                )
            }
            TokenType.FLOAT -> {
                val value = token.text.toDoubleOrNull()
                if (value != null) {
                    ParseResult.Success(
                        ParsedLiteralPattern(ParsedLiteralValue.FloatValue(value), tokenLoc(token, file)),
                        stream.advance()
                    )
                } else {
                    stream.failure("Invalid float literal '${token.text}'. Float must be a valid decimal (e.g., 3.14, 1.0e-5)")
                }
            }
            else -> stream.gotFailure("Expected a literal pattern (number, string, or boolean), but got ")
        }
    }

// Variable pattern parser
internal val ParseSession.variablePattern: Parser<ParsedPattern>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val next = ident.remaining.current()
                if (next?.type == TokenType.LBRACE) {
                    val suggestion = if (ident.value.text.firstOrNull()?.isLowerCase() == true) {
                        " Constructor names must start with uppercase (e.g., Some, None)"
                    } else ""
                    stream.failure("'${ident.value.text} {...}' is a constructor pattern, not a variable pattern.$suggestion")
                } else {
                    val name = ident.value.text
                    val reservedError = checkReservedName(name)
                    if (reservedError != null) {
                        // Fatal for `it`: a pattern alternative would otherwise
                        // backtrack and report an unrelated "Expected '}'".
                        ParseResult.Failure(
                            reservedError,
                            ident.remaining.getSourcePosition(),
                            ident.value.line,
                            ident.value.column,
                            isFatal = name == PARAM_ONLY_NAME,
                        )
                    } else {
                        val file = currentFile ?: "<unknown>"
                        ParseResult.Success(
                            ParsedVariablePattern(
                                name,
                                tokenLoc(ident.value, file)
                            ),
                            ident.remaining
                        )
                    }
                }
            }
            is ParseResult.Failure -> ident
        }
    }

// Constructor pattern parser
internal val ParseSession.constructorPattern: Parser<ParsedPattern>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val isConstructor = ident.value.text.firstOrNull()?.isUpperCase() == true
                val file = currentFile ?: "<unknown>"

                if (!isConstructor) {
                    stream.failure("Expected constructor name starting with uppercase letter, but got '${ident.value.text}'. Constructors must start with uppercase (e.g., Some, None, Ok, Err)")
                } else {
                    val stream1 = ident.remaining
                    val next = stream1.current()

                    when {
                        // Newtype pattern: Name.(inner_pattern)
                        next?.type == TokenType.DOT && stream1.advance().current()?.type == TokenType.LPAREN -> {
                            val afterDotLparen = stream1.advance().advance()
                            val innerPat = patternParser(afterDotLparen)
                            when (innerPat) {
                                is ParseResult.Success -> {
                                    val rparen = tok(TokenType.RPAREN)(skipNewlines(innerPat.remaining))
                                    when (rparen) {
                                        is ParseResult.Success -> {
                                            val loc = spanLoc(ident.value, rparen.value, file)
                                            ParseResult.Success(
                                                ParsedNewtypePattern(ident.value.text, innerPat.value, loc),
                                                rparen.remaining
                                            )
                                        }
                                        is ParseResult.Failure -> ParseResult.Failure(
                                            "Expected ')' to close newtype pattern '${ident.value.text}.(...)'",
                                            rparen.position, rparen.line, rparen.column
                                        )
                                    }
                                }
                                is ParseResult.Failure -> ParseResult.Failure(
                                    "Expected pattern inside newtype destructuring '${ident.value.text}.(...)'",
                                    innerPat.position, innerPat.line, innerPat.column
                                )
                            }
                        }
                        next?.type == TokenType.LBRACE -> {
                            // Has record pattern: Some {value = x}
                            val recordPat = recordPatternParser(stream1)
                            when (recordPat) {
                                is ParseResult.Success -> {
                                    val loc = spanLoc(ident.value, stream1.tokens.getOrNull(recordPat.remaining.position - 1) ?: ident.value, file)
                                    ParseResult.Success(
                                        ParsedConstructorPattern(ident.value.text, recordPat.value, loc),
                                        recordPat.remaining
                                    )
                                }
                                is ParseResult.Failure -> recordPat
                            }
                        }
                        next?.type == TokenType.IDENTIFIER -> {
                            // `Some x` is not a pattern: a variant's payload is always a tagged
                            // record, so it is matched as one.
                            val name = ident.value.text
                            val v = stream1.current()!!.text
                            ParseResult.Failure(
                                "`$name $v` is not a pattern: a variant's payload is a record, matched as one — " +
                                    "`$name { field = $v }`, `$name { field }` when the names match, or `$name { ... }` to ignore it.",
                                stream1.getSourcePosition(), stream1.getSourceLine(), stream1.getSourceColumn(),
                                isFatal = true,
                            )
                        }
                        else -> {
                            ParseResult.Success(
                                ParsedConstructorPattern(ident.value.text, null, tokenLoc(ident.value, file)),
                                stream1
                            )
                        }
                    }
                }
            }
            is ParseResult.Failure -> ident
        }
    }

/**
 * `|` where a record pattern wants `}` — an or-pattern written INSIDE a payload.
 *
 *     Some { val = Red | Pink }          # refused here
 *     Some { val = Red } | Some { val = Pink }   # the form that means it
 *
 * `|` separates the alternatives of an ARM, so it belongs between whole
 * patterns. That is not a restriction to apologise for: each alternative is a
 * pattern in its own right, which is what lets it carry its own guard and bind
 * its own variables (`Some { val = Red } if n > 0 | …`). A `|` nested inside a
 * payload could do neither, and would read as part of the field's value rather
 * than as a choice of arm.
 *
 * Without this the parser said `Expected '}' but got '|'`, which is true and
 * tells the author nothing about what to write instead.
 */
private fun ParseSession.nestedOrPatternError(stream: TokenStream): ParseResult.Failure? {
    if (stream.current()?.type != TokenType.PIPE) return null
    return ParseResult.Failure(
        "`|` cannot appear inside a pattern's payload. It separates the " +
            "alternatives of a match ARM, so it goes between whole patterns.",
        stream.getSourcePosition(),
        stream.getSourceLine(),
        stream.getSourceColumn(),
        // FATAL: the pattern has been consumed and this names the real problem,
        // so `oneOf` must not hide it behind a competing alternative's shallower
        // "Expected '}' but got '|'".
        isFatal = true,
        code = com.mezze.language.parsedast.diagnostics.ErrorCode.P0138_OR_PATTERN_NESTED,
        hints = listOf(
            "write the alternatives as whole patterns: " +
                "`Some { val = Red } | Some { val = Pink } -> …`",
            "each alternative can then carry its own guard and its own bindings",
        ),
    )
}

internal val ParseSession.recordPatternParser: Parser<ParsedRecordPattern>
    get() = { stream ->
        val lbrace = tok(TokenType.LBRACE)(stream)
        when (lbrace) {
            is ParseResult.Success -> {
                val stream1 = skipNewlines(lbrace.remaining)
                val file = currentFile ?: "<unknown>"
                val entries = sepEndByWithNewlines(
                    recordPatternEntryParser,
                    tok(TokenType.COMMA)
                )(stream1)

                when (entries) {
                    is ParseResult.Success -> {
                        val stream2 = skipNewlines(entries.remaining)

                        val afterComma = if (stream2.current()?.type == TokenType.COMMA) {
                            skipNewlines(stream2.advance())
                        } else {
                            stream2
                        }

                        val isOpen = afterComma.current()?.type == TokenType.ELLIPSIS

                        val stream3 = if (isOpen) {
                            skipNewlines(afterComma.advance())
                        } else {
                            afterComma
                        }

                        val nestedOr = (if (isOpen) recordRestMisuse(stream3) else null)
                            ?: nestedOrPatternError(stream3)
                        val rbrace = nestedOr ?: tok(TokenType.RBRACE)(stream3)

                        when (rbrace) {
                            is ParseResult.Success -> {
                                val loc = spanLoc(lbrace.value, rbrace.value, file)
                                ParseResult.Success(
                                    ParsedRecordPattern(entries.value, isOpen, loc),
                                    rbrace.remaining
                                )
                            }
                            is ParseResult.Failure -> rbrace
                        }
                    }
                    is ParseResult.Failure -> entries
                }
            }
            is ParseResult.Failure -> lbrace
        }
    }

internal val ParseSession.recordPatternEntryParser: Parser<ParsedRecordPatternEntry>
    get() = { stream ->
        val ident = identifierParser(stream)
        when (ident) {
            is ParseResult.Success -> {
                val fieldName = ident.value.text
                // `it` is a fine field LABEL (`{ it = x }` binds x); only the
                // punned form binds it — checked in the punning branch below.
                val reservedError = checkReservedName(fieldName, isParameter = true)
                if (reservedError != null) {
                    ParseResult.Failure(
                        reservedError,
                        ident.remaining.getSourcePosition(),
                        ident.value.line,
                        ident.value.column
                    )
                } else {
                    val stream1 = ident.remaining
                    val assign = tok(TokenType.ASSIGN)(stream1)
                    val file = currentFile ?: "<unknown>"
                    val fieldLoc = tokenLoc(ident.value, file)

                    when (assign) {
                        is ParseResult.Success -> {
                            // field = pattern
                            val pattern = patternParser(assign.remaining)
                            when (pattern) {
                                is ParseResult.Success ->
                                    // A record field is named, so it is ignored by leaving it out
                                    // and ending with `...` — `_` is one POSITIONAL value.
                                    if (pattern.value is ParsedWildcardPattern) ParseResult.Failure(
                                        "`$fieldName = _` is not a thing: to ignore a field, leave it out and end the " +
                                            "pattern with `...` (e.g. `Err { ... }`, `{ a, ... }`).",
                                        assign.remaining.getSourcePosition(),
                                        assign.remaining.getSourceLine(),
                                        assign.remaining.getSourceColumn(),
                                        isFatal = true,
                                    )
                                    else ParseResult.Success(
                                        ParsedRecordPatternEntry(fieldName, pattern.value, fieldLoc),
                                        pattern.remaining
                                    )
                                is ParseResult.Failure -> pattern
                            }
                        }
                        is ParseResult.Failure -> {
                            // A record PATTERN binds a field to a sub-pattern with `=`
                            // (`{ product = { name } }`), like `Ok { val = x }` — `:`
                            // is for type annotations. Catch the common `field:` slip
                            // with a clear, fatal error instead of falling through to
                            // punning and leaving the `:` to derail downstream into a
                            // cryptic "Do block is empty".
                            if (stream1.current()?.type == TokenType.COLON) {
                                ParseResult.Failure(
                                    "Record patterns bind a field with `=`, not `:` — " +
                                        "write `{ " + fieldName + " = <pattern> }` (`:` is for " +
                                        "type annotations). Shorthand `{ " + fieldName + " }` also works.",
                                    stream1.getSourcePosition(),
                                    stream1.getSourceLine(),
                                    stream1.getSourceColumn(),
                                    isFatal = true,
                                )
                            } else if (fieldName == PARAM_ONLY_NAME) {
                                ParseResult.Failure(
                                    checkReservedName(fieldName)!! +
                                        ". Bind the field to another name: `{ it = x }`.",
                                    ident.remaining.getSourcePosition(),
                                    ident.value.line,
                                    ident.value.column
                                )
                            } else {
                                // Punning: field
                                ParseResult.Success(
                                    ParsedRecordPatternEntry(fieldName, null, fieldLoc),
                                    stream1
                                )
                            }
                        }
                    }
                }
            }
            is ParseResult.Failure -> ident
        }
    }
