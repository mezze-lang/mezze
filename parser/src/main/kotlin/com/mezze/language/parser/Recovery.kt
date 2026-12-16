package com.mezze.language.parser

import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedComment
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.internal.Lexer
import com.mezze.language.parser.internal.Token
import com.mezze.language.parser.internal.TokenType
import com.mezze.language.parser.internal.doExpression
import com.mezze.language.parser.internal.lib.ParseResult
import com.mezze.language.parser.internal.lib.TokenBuffer
import com.mezze.language.parser.internal.lib.TokenStream
import com.mezze.language.parser.internal.resolveParsedImplDeclarations

/*
 * Error recovery: every independent syntax error of a file in one pass, and the declarations
 * that parsed, so a checker and an editor still have the rest of the file.
 *
 * The unit is the top-level declaration. One that fails is reported once and skipped to the next
 * line that starts a declaration in column 1 (with the comments just above it, which are that
 * declaration's); the declarations around it parse as if it were not there. What makes this
 * report each mistake once, where it is:
 *
 * - A lexer error (a stray character, an unterminated string) inside a declaration that fails is
 *   the cause; what the parser made of the tokens after it is not reported.
 * - A declaration that runs into the next one (or the end of the file) with a bracket still open
 *   is reported at that bracket, not at the next declaration's first word.
 * - Anything else that fails at the next declaration or the end of the file points just past the
 *   last token of its own declaration, where something is missing.
 * - A string left open runs on, a string being allowed to span lines, to the next quote however
 *   far down. When a failure is inside such a string's declaration and the string swallowed a
 *   line that starts a declaration, the file is read again with that string ended there.
 * - Inside a `do` block, the statements after a broken one are read too, each from its own line
 *   at the block's column, so two broken statements give two errors. A statement read that way
 *   whose only fault is the block's shape (it ends with a `let`) is not reported: that is what
 *   the broken statement did to the block.
 *
 * At most [MAX_PARSE_ERRORS] are reported; then one P0141 says the rest was not read.
 */

internal const val MAX_PARSE_ERRORS = 50

private val DECLARATION_STARTS = setOf(
    TokenType.LET, TokenType.TYPE, TokenType.NEWTYPE, TokenType.EFFECT,
    TokenType.ABILITY, TokenType.IMPL, TokenType.USE, TokenType.PUB,
)

private fun isTrivia(t: Token) = t.type == TokenType.NEWLINE || t.type == TokenType.COMMENT

/** Whether the token at [i] starts a top-level declaration: a declaration word in column 1. */
private fun startsDeclaration(tokens: Array<Token>, i: Int): Boolean =
    tokens[i].column == 1 && tokens[i].type in DECLARATION_STARTS

internal fun ParseSession.recoverModule(source: String, file: String?): MezzeParser.ParseResultWithRecovery {
    val first = recoverFrom(source, file, Lexer(source).tokenize(), emptySet())
    if (first.errors.isEmpty()) return first
    val tokens = Lexer(source).tokenize()
    val runaway = runawayStrings(source, tokens, first.errors)
    if (runaway.isEmpty()) return first
    return recoverFrom(source, file, Lexer(source, breakStringsAt = runaway).tokenize(), runaway)
}

/**
 * The opening quotes of strings that ran on through a line starting a declaration, in a
 * declaration where an error was found. A string may span lines, so only an error in the same
 * declaration says the string was meant to end sooner.
 */
private fun runawayStrings(source: String, tokens: List<Token>, errors: List<ParseException>): Set<Int> {
    val arr = tokens.toTypedArray()
    val found = HashSet<Int>()
    for ((i, t) in arr.withIndex()) {
        val extent = when {
            t.type == TokenType.STRING -> t.position until t.position + t.text.length
            t.type == TokenType.ERROR && t.text.startsWith("Unterminated string") -> t.position until source.length
            else -> continue
        }
        var swallowed = false
        var k = source.indexOf('\n', extent.first)
        while (k in extent && k >= 0) {
            if (Lexer.startsDeclarationLine(source, k + 1)) { swallowed = true; break }
            k = source.indexOf('\n', k + 1)
        }
        if (!swallowed) continue
        var j = i + 1
        while (j < arr.size && arr[j].type != TokenType.EOF && !startsDeclaration(arr, j)) j++
        val regionEnd = if (j < arr.size) arr[j].position else source.length
        if (errors.any { it.position >= t.position && (it.position < regionEnd || arr[j].type == TokenType.EOF) }) found.add(t.position)
    }
    return found
}

private fun ParseSession.recoverFrom(
    source: String,
    file: String?,
    tokenList: List<Token>,
    runaway: Set<Int>,
): MezzeParser.ParseResultWithRecovery {
    currentSource = source
    currentFile = file
    SyntaxMetadata.clear()
    val errors = ArrayList<ParseException>()
    val decls = ArrayList<ParsedDecl>()
    val orphanComments = ArrayList<ParsedComment>()
    val buffer = TokenBuffer(tokenList)
    val tokens = buffer.array
    // Lexer errors that are the cause of a failed declaration's own error are reported; the
    // other lexer errors in that declaration are what the first made of the rest.
    val silencedLexErrors = HashSet<Int>()
    // Token ranges: of each declaration that parsed (in step with decls), and of each that did not.
    val parsedRanges = ArrayList<Pair<Int, Int>>()
    val brokenRanges = ArrayList<Pair<Int, Int>>()
    // Where the syntax error of each broken declaration is, in step with brokenRanges.
    val brokenErrorAt = ArrayList<Int>()
    var leadingBlock: ParseSession.AnnotationBlock? = null
    var stoppedAt: Token? = null

    fun lexErrors(): List<ParseException> = tokens.indices
        .filter { tokens[it].type == TokenType.ERROR && it !in silencedLexErrors && (stoppedAt == null || tokens[it].position < stoppedAt!!.position) }
        .map { lexError(tokens[it], source, file, runaway) }

    fun withDependencies(module: ParsedModule, errors: List<ParseException>): MezzeParser.ParseResultWithRecovery {
        if (brokenRanges.isEmpty() || parsedRanges.size != decls.size || module.decls.size != decls.size) {
            return MezzeParser.ParseResultWithRecovery(module, errors)
        }
        val broken = HashSet<String>()
        val written = HashSet<String>()
        val unavailable = LinkedHashMap<String, MezzeParser.ParseResultWithRecovery.Unavailable>()
        val errorAt = errors.associateBy { it.position }
        for ((k, range) in brokenRanges.withIndex()) {
            val (a, b) = range
            val names = declaredNames(tokens, a, b)
            broken.addAll(names)
            for (i in a until b) if (tokens[i].type == TokenType.IDENTIFIER) written.add(tokens[i].text)
            // Its own error; one past the limit was not reported, and the last reported stands for it.
            val at = brokenErrorAt.getOrNull(k) ?: tokens[a].position
            val error = errorAt[at] ?: errors.lastOrNull { it.position <= at } ?: errors.firstOrNull() ?: continue
            for (n in names) unavailable.putIfAbsent(n, MezzeParser.ParseResultWithRecovery.Unavailable(error))
        }
        val uses = parsedRanges.map { (a, b) ->
            (a until b).filter { tokens[it].type == TokenType.IDENTIFIER }.mapTo(HashSet()) { tokens[it].text }
        }
        val dependent = BooleanArray(decls.size)
        var changed = true
        while (changed) {
            changed = false
            for (k in decls.indices) {
                if (dependent[k]) continue
                val on = uses[k].firstOrNull { it in broken } ?: continue
                dependent[k] = true
                changed = true
                val names = declaredNames(tokens, parsedRanges[k].first, parsedRanges[k].second)
                broken.addAll(names)
                // Named after the broken declaration at the root, with its error.
                val root = unavailable[on]?.let { u -> MezzeParser.ParseResultWithRecovery.Unavailable(u.error, u.dependsOn ?: on) }
                if (root != null) for (n in names) unavailable.putIfAbsent(n, root)
            }
        }
        return MezzeParser.ParseResultWithRecovery(
            module, errors,
            dependsOnBroken = decls.indices.filter { dependent[it] }.map { decls[it].loc },
            brokenNames = written,
            unavailable = unavailable,
        )
    }

    fun finish(module: ParsedModule): MezzeParser.ParseResultWithRecovery {
        val all = (errors + lexErrors()).sortedWith(compareBy({ it.line }, { it.column })).toMutableList()
        if (all.size > MAX_PARSE_ERRORS || stoppedAt != null) {
            val at = if (all.size > MAX_PARSE_ERRORS) all[MAX_PARSE_ERRORS] else null
            val kept = all.take(MAX_PARSE_ERRORS).toMutableList()
            val line = at?.line ?: stoppedAt!!.line
            val column = at?.column ?: stoppedAt!!.column
            kept.add(ParseException(
                "Too many syntax errors: stopped after $MAX_PARSE_ERRORS; the rest of the file was not checked",
                at?.position ?: stoppedAt!!.position, line, column, source, file,
                code = ErrorCode.P0141_TOO_MANY_PARSE_ERRORS,
                hints = listOf("fix these and check again to see the rest"),
            ))
            return withDependencies(module, kept)
        }
        return withDependencies(module, all)
    }

    try {
        initParseBudget(tokens.size)
        val (startStream, leading) = skipNewlinesCollectAnnotations(TokenStream(buffer, 0))
        leadingBlock = leading
        var stream = startStream
        var pendingBlock = leading

        while (stream.current()?.type != TokenType.EOF) {
            if (errors.size >= MAX_PARSE_ERRORS) { stoppedAt = stream.current(); break }
            val start = stream.position
            when (val result = parsedTopLevelItem(stream)) {
                is ParseResult.Success -> {
                    val decl = attachAnnotationsToDecl(result.value, pendingBlock)
                    decls.add(decl)
                    parsedRanges.add(start to result.remaining.position)
                    val afterDecl = result.remaining
                    val nextToken = afterDecl.current()
                    // A same-line `#` comment after the code trails it; a `##` doc block always
                    // leads the FOLLOWING declaration (see parsedModuleParser).
                    stream = if (nextToken?.type == TokenType.COMMENT &&
                        nextToken.line == getLastDeclLine(decl) && followsCode(afterDecl) &&
                        !nextToken.text.startsWith("##")) {
                        val text = nextToken.text
                        val loc = Loc(file ?: "<unknown>", nextToken.line, nextToken.column, nextToken.line, nextToken.column + text.length - 1)
                        decls[decls.size - 1] = attachTrailingComment(decls.last(), ParsedComment(text, false, loc))
                        afterDecl.advance()
                    } else afterDecl
                }
                is ParseResult.Failure -> {
                    val end = syncPoint(tokens, start)
                    brokenRanges.add(start to end)
                    val lexError = (start until end).firstOrNull { tokens[it].type == TokenType.ERROR }
                    if (lexError != null) {
                        brokenErrorAt.add(tokens[lexError].position)
                        for (i in lexError + 1 until end) if (tokens[i].type == TokenType.ERROR) silencedLexErrors.add(i)
                    } else {
                        val located = locate(result, tokens, start, end, source, file)
                        brokenErrorAt.add(located.position)
                        errors.add(located)
                        errors.addAll(laterStatementErrors(located, tokens, start, end, source, file))
                    }
                    stream = TokenStream(buffer, end)
                }
            }
            val (next, between) = skipNewlinesCollectAnnotations(stream)
            pendingBlock = between
            stream = next
        }
        orphanComments.addAll(pendingBlock.regularComments)
        return finish(resolveParsedImplDeclarations(
            ParsedModule(file ?: "<unknown>", decls, orphanComments, moduleDocOf(leading, decls.firstOrNull()))
        ))
    } catch (e: ParseException) {
        // The anti-hang backstop (P0132), or any other hard abort, never escapes: the frontends
        // reuse a parser and expect a list. What parsed before it is kept.
        errors.add(e)
        return finish(resolveParsedImplDeclarations(ParsedModule(file ?: "<unknown>", decls, orphanComments,
            leadingBlock?.let { moduleDocOf(it, decls.firstOrNull()) })))
    } catch (e: StackOverflowError) {
        errors.add(ParseException(
            "Input is nested too deeply for the parser to process safely.",
            0, 1, 1, source, file,
            code = ErrorCode.P0131_NESTING_TOO_DEEP,
            hints = listOf("check for runaway or unbalanced `(`/`[`/`{`/`->` nesting"),
        ))
        return finish(ParsedModule(file ?: "<unknown>", emptyList(), emptyList()))
    } finally {
        currentSource = null
        currentFile = null
    }
}

/**
 * Where the declaration starting at token [start] is taken to end: the next declaration word in
 * column 1, or the comments just above it in column 1 (which lead that declaration), or the end.
 */
private fun syncPoint(tokens: Array<Token>, start: Int): Int {
    var i = start + 1
    while (i < tokens.size && tokens[i].type != TokenType.EOF && !startsDeclaration(tokens, i)) i++
    if (i >= tokens.size) return tokens.size - 1
    if (tokens[i].type == TokenType.EOF) return i
    var j = i
    while (j - 1 > start && (tokens[j - 1].type == TokenType.NEWLINE ||
            (tokens[j - 1].type == TokenType.COMMENT && tokens[j - 1].column == 1))) j--
    // Start the comments' run at a comment, not at the newline ending the broken code.
    while (j < i && tokens[j].type == TokenType.NEWLINE) j++
    return j
}

private fun lexError(t: Token, source: String, file: String?, runaway: Set<Int>): ParseException {
    val unterminated = t.text.startsWith("Unterminated string")
    val hints = if (!unterminated) emptyList() else if (t.position in runaway) {
        val nl = source.indexOf('\n', t.position)
        val line = t.line + 1 + (if (nl < 0) 0 else source.substring(nl + 1).let { rest ->
            // The first line below that starts a declaration: where the string was cut.
            var n = 0
            var at = 0
            while (!Lexer.startsDeclarationLine(rest, at)) {
                val k = rest.indexOf('\n', at)
                if (k < 0) break
                at = k + 1
                n++
            }
            n
        })
        listOf(
            "add a closing `\"` to terminate the string literal",
            "a string may span lines: this one ran on into the declaration at line $line",
        )
    } else listOf("add a closing `\"` to terminate the string literal")
    return ParseException(
        if (t.text.length == 1) "Unexpected character '${t.text}'" else t.text,
        t.position, t.line, t.column, source, file,
        code = if (unterminated) ErrorCode.P0001_UNTERMINATED_STRING else ErrorCode.P0002_UNEXPECTED_CHARACTER,
        hints = hints,
    )
}

/**
 * The names the declaration in tokens [start] until [end] declares, read off its tokens (it may
 * not have parsed): a `let`'s bound names, a type's name and its variants' constructors, an
 * effect's or ability's operations, a `use`'s names.
 */
private fun declaredNames(tokens: Array<Token>, start: Int, end: Int): Set<String> {
    val names = HashSet<String>()
    var i = start
    while (i < end && (isTrivia(tokens[i]) || tokens[i].type == TokenType.PUB)) i++
    if (i >= end) return names
    val kind = tokens[i].type
    fun code(k: Int) = (k until end).firstOrNull { !isTrivia(tokens[it]) }
    when (kind) {
        TokenType.LET -> {
            var k = i + 1
            while (k < end && tokens[k].type != TokenType.ASSIGN && tokens[k].type != TokenType.COLON) {
                if (tokens[k].type == TokenType.IDENTIFIER) names.add(tokens[k].text)
                k++
            }
        }
        TokenType.TYPE, TokenType.NEWTYPE, TokenType.EFFECT, TokenType.ABILITY -> {
            code(i + 1)?.let { if (tokens[it].type == TokenType.IDENTIFIER) names.add(tokens[it].text) }
            for (k in i + 1 until end) {
                val t = tokens[k]
                if (t.type != TokenType.IDENTIFIER) continue
                val before = (k - 1 downTo i).firstOrNull { !isTrivia(tokens[it]) }?.let { tokens[it].type }
                val after = code(k + 1)?.let { tokens[it].type }
                val constructor = t.text.first().isUpperCase() &&
                    (before == TokenType.PIPE || before == TokenType.COMMA || before == TokenType.ASSIGN)
                val operation = (kind == TokenType.EFFECT || kind == TokenType.ABILITY) && after == TokenType.COLON
                if (constructor || operation) names.add(t.text)
            }
        }
        TokenType.USE -> for (k in i + 1 until end) if (tokens[k].type == TokenType.IDENTIFIER) names.add(tokens[k].text)
        else -> {}
    }
    return names
}

/** The index of the token at [line]:[column], or the first after it; -1 when there is none. */
private fun tokenAt(tokens: Array<Token>, line: Int, column: Int): Int {
    for (i in tokens.indices) {
        val t = tokens[i]
        if (t.line > line || (t.line == line && t.column >= column)) return i
    }
    return -1
}

/** How many characters of [t]'s first line it covers in [source]. */
private fun lengthOnLine(t: Token, source: String): Int {
    if (t.type == TokenType.EOF || t.type == TokenType.ERROR || t.type == TokenType.NEWLINE) return 1
    var end = if (source.startsWith(t.text, t.position)) t.position + t.text.length else {
        var k = t.position
        while (k < source.length && (source[k].isLetterOrDigit() || source[k] == '_' || source[k] == '.' || source[k] == '/')) k++
        k
    }
    val nl = source.indexOf('\n', t.position)
    if (nl in 0 until end) end = nl
    if (end > t.position && source[end - 1] == '\r') end--
    return maxOf(1, end - t.position)
}

private fun closerOf(type: TokenType): TokenType? = when (type) {
    TokenType.LPAREN -> TokenType.RPAREN
    TokenType.LBRACKET -> TokenType.RBRACKET
    TokenType.LBRACE -> TokenType.RBRACE
    else -> null
}

/**
 * [failure] of the declaration in tokens [start] until [end], placed where the mistake is (see
 * the file comment) and spanning the token it is at.
 */
private fun locate(
    failure: ParseResult.Failure,
    tokens: Array<Token>,
    start: Int,
    end: Int,
    source: String,
    file: String?,
): ParseException {
    var at = if (failure.line > 0) tokenAt(tokens, failure.line, failure.column) else -1
    if (at < 0) at = tokens.indexOfFirst { it.position >= failure.position }.takeIf { it >= 0 } ?: (tokens.size - 1)
    var last = end - 1
    while (last > start && (isTrivia(tokens[last]) || tokens[last].type == TokenType.EOF)) last--
    var boundary = end
    while (boundary < tokens.size - 1 && isTrivia(tokens[boundary])) boundary++
    if (at > last) {
        // The declaration ran out before it was complete. A bracket still open is why.
        val open = ArrayList<Int>()
        for (i in start..last) {
            val ty = tokens[i].type
            if (closerOf(ty) != null) open.add(i)
            else if (open.isNotEmpty() && (ty == TokenType.RPAREN || ty == TokenType.RBRACKET || ty == TokenType.RBRACE) &&
                closerOf(tokens[open.last()].type) == ty) open.removeAt(open.size - 1)
        }
        val endTok = tokens[boundary]
        val where = if (endTok.type == TokenType.EOF) "at the end of the file"
            else "at line ${endTok.line}, where the next declaration starts"
        if (open.isNotEmpty()) {
            val o = tokens[open.last()]
            val closer = when (o.type) { TokenType.LPAREN -> ")"; TokenType.LBRACKET -> "]"; else -> "}" }
            return ParseException(
                "This `${o.text}` is never closed",
                o.position, o.line, o.column, source, file, length = 1,
                code = ErrorCode.P0140_UNCLOSED_DELIMITER,
                hints = listOf("it is still open when the declaration ends, $where: add the `$closer` that closes it"),
            )
        }
        // Something is missing at the end of the declaration: say so just past its last token.
        if (at == boundary || tokens[at].type == TokenType.EOF) {
            val lastTok = tokens[last]
            val lastLen = lengthOnLine(lastTok, source)
            val message = if (endTok.type == TokenType.EOF) failure.message
                else failure.message.replace("got ${tokenGotDescription(endTok)}", "the declaration ended")
            return ParseException(
                message, lastTok.position + lastLen, lastTok.line, lastTok.column + lastLen, source, file,
                length = 1, code = failure.code,
                hints = failure.hints + if (endTok.type == TokenType.EOF) emptyList()
                    else listOf("line ${endTok.line} starts a new declaration, in column 1"),
            )
        }
    }
    val tok = tokens[at]
    val length = if (tok.line == failure.line && tok.column == failure.column) lengthOnLine(tok, source) else 1
    return ParseException(
        failure.message, failure.position, failure.line, failure.column, source, file,
        length = length, code = failure.code, hints = failure.hints,
    )
}

private val BLOCK_SHAPE = setOf(
    ErrorCode.P0112_DO_BLOCK_LAST_STATEMENT_IS_LET,
    ErrorCode.P0113_DO_BLOCK_LAST_STATEMENT_NEEDS_EXPR,
    ErrorCode.P0114_DO_BLOCK_EMPTY,
)

/** The index of the first token on the line of token [i]. */
private fun lineStart(tokens: Array<Token>, i: Int): Int {
    var k = i
    while (k > 0 && tokens[k - 1].type != TokenType.NEWLINE) k--
    return k
}

/** The index of the first token of the line after token [i]'s, skipping blank and comment-only lines; or [limit]. */
private fun nextLine(tokens: Array<Token>, i: Int, limit: Int): Int {
    var k = i
    while (k < limit && tokens[k].type != TokenType.NEWLINE) k++
    while (k < limit && isTrivia(tokens[k])) k++
    return k
}

/**
 * The errors of the statements after the one [first] is in, when that one is a statement of a
 * `do` block: each later statement line at the block's column is read as a block of its own,
 * up to the line that leaves the block. Only within the declaration's tokens [start] until [end].
 */
private fun ParseSession.laterStatementErrors(
    first: ParseException,
    tokens: Array<Token>,
    start: Int,
    end: Int,
    source: String,
    file: String?,
): List<ParseException> {
    val found = ArrayList<ParseException>()
    var error = first
    while (found.size < MAX_PARSE_ERRORS) {
        val at = tokenAt(tokens, error.line, error.column)
        if (at !in start until end) return found
        val lineHead = lineStart(tokens, at)
        val column = tokens[lineHead].column
        if (column <= 1 || !inDoBlock(tokens, lineHead, start)) return found
        // The next line at the block's column, past the broken statement's own continuation lines.
        var next = nextLine(tokens, at, end)
        while (next < end && tokens[next].column > column) next = nextLine(tokens, next, end)
        if (next >= end || tokens[next].column < column) return found
        var blockEnd = next
        while (blockEnd < end && (blockEnd == next || tokens[blockEnd].column >= column)) blockEnd = nextLine(tokens, blockEnd, end)
        val eofAt = tokens[blockEnd.coerceAtMost(tokens.size - 1)]
        val slice = ArrayList<Token>(blockEnd - next + 2)
        slice.add(Token(TokenType.DO, "do", tokens[next].position, tokens[next].line, tokens[next].column))
        for (i in next until blockEnd) slice.add(tokens[i])
        slice.add(Token(TokenType.EOF, "", eofAt.position, eofAt.line, eofAt.column))
        val r = doExpression(TokenStream(slice))
        if (r !is ParseResult.Failure || r.code in BLOCK_SHAPE) return found
        val sliceTokens = slice.toTypedArray()
        if (r.line > 0 && tokenAt(sliceTokens, r.line, r.column).let { it < 1 || it >= sliceTokens.size - 1 }) return found
        error = locate(r, sliceTokens, 1, sliceTokens.size - 1, source, file)
        if (error.code == ErrorCode.P0140_UNCLOSED_DELIMITER) return found
        found.add(error)
    }
    return found
}

/**
 * Whether the line starting at token [head] is a statement of a `do` block: walking up over the
 * lines at its column or deeper, the line above the block's first statement ends in `do`.
 */
private fun inDoBlock(tokens: Array<Token>, head: Int, start: Int): Boolean {
    val column = tokens[head].column
    var first = head
    while (true) {
        var prev = first - 1
        while (prev >= start && isTrivia(tokens[prev])) prev--
        if (prev < start) return false
        val prevHead = lineStart(tokens, prev)
        if (tokens[prevHead].column < column) return tokens[prev].type == TokenType.DO
        first = prevHead
    }
}
