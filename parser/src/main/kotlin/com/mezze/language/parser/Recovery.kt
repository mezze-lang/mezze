package com.mezze.language.parser

import com.mezze.language.ast.SyntaxMetadata
import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.ParsedComment
import com.mezze.language.parsedast.ParsedDecl
import com.mezze.language.parsedast.ParsedModule
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.internal.Habit
import com.mezze.language.parser.internal.HabitSource
import com.mezze.language.parser.internal.Lexer
import com.mezze.language.parser.internal.foreignCharacter
import com.mezze.language.parser.internal.habitAt
import com.mezze.language.parser.internal.Token
import com.mezze.language.parser.internal.TokenType
import com.mezze.language.parser.internal.doExpression
import com.mezze.language.parser.internal.expression
import com.mezze.language.parser.internal.lib.ParseResult
import com.mezze.language.parser.internal.lib.TokenBuffer
import com.mezze.language.parser.internal.lib.TokenStream
import com.mezze.language.parser.internal.resolveParsedImplDeclarations
import com.mezze.language.parser.internal.unexpectedCharacter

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
 * - A declaration that parses only because the parser passed over a character it has no use for
 *   (`let x = 2 $ 4`) is broken all the same: that character is its one error.
 * - After a broken line, the lines after it are read too, at every level of nesting it is in:
 *   the statements of each enclosing `do` block, the arms of each enclosing `match`, so two broken
 *   statements give two errors however deep they are (see [laterStatementErrors]).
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
        if ((brokenRanges.isEmpty() && errors.isEmpty()) || parsedRanges.size != decls.size || module.decls.size != decls.size) {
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
            val names = (a until b).filter { tokens[it].type == TokenType.IDENTIFIER }.mapTo(HashSet()) { tokens[it].text }
            // A string is one token: the names its interpolations (`"$(total { items })"`) use are in its text.
            for (i in a until b) if (tokens[i].type == TokenType.STRING && "$(" in tokens[i].text) interpolatedNames(tokens[i].text, names)
            names
        }
        val dependent = BooleanArray(decls.size)
        // A declaration kept with a syntax error inside it (recovery went on past the error, within it) is broken too: what
        // the checker says of what was kept of it, and of what names it, is that error again.
        // Each errored declaration's span, to where the next declaration starts: what recovery cut off its end is its too.
        val spans = HashMap<Int, Loc>()
        // Only one in the first column starts a declaration: a broken range starting mid-line (` { w, h -> …` after an arm
        // cut short at `Rect`) is the rest of the declaration before it.
        val starts = (parsedRanges + brokenRanges).map { it.first }.filter { it in tokens.indices && tokens[it].column == 1 }.sorted()
        for ((k, range) in parsedRanges.withIndex()) {
            val (a, b) = range
            if (a >= b) continue
            var last = (starts.firstOrNull { it >= b } ?: tokens.size) - 1
            while (last > b - 1 && (tokens[last].type == TokenType.NEWLINE || tokens[last].type == TokenType.EOF)) last--
            val from = tokens[a].position
            val to = tokens[last].position + tokens[last].text.length
            if (errors.none { it.position in from until to }) continue
            val d = decls[k].loc
            spans[k] = Loc(d.file, d.startLine, d.startCol, tokens[last].line, tokens[last].column + maxOf(tokens[last].text.length, 1) - 1)
            dependent[k] = true
            val names = declaredNames(tokens, a, b)
            broken.addAll(names)
            for (i in a until b) if (tokens[i].type == TokenType.IDENTIFIER) written.add(tokens[i].text)
            val error = errors.first { it.position in from until to }
            for (n in names) unavailable.putIfAbsent(n, MezzeParser.ParseResultWithRecovery.Unavailable(error))
        }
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
            dependsOnBroken = decls.indices.filter { dependent[it] }.map { spans[it] ?: decls[it].loc },
            brokenNames = written,
            unavailable = unavailable,
        )
    }

    fun finish(module: ParsedModule): MezzeParser.ParseResultWithRecovery {
        val all = (errors + lexErrors()).map(::categorized).sortedWith(compareBy({ it.line }, { it.column })).toMutableList()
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
            // A targeted error thrown from deep in a declaration (`f x` written for `f { x }`) is
            // that declaration's error, not the file's: the ones after it are still read. Only
            // the parser giving up (P0131, P0132) ends the file.
            val result = try {
                parsedTopLevelItem(stream)
            } catch (e: ParseException) {
                if (e.code == ErrorCode.P0131_NESTING_TOO_DEEP || e.code == ErrorCode.P0132_PARSER_LIMIT_EXCEEDED) throw e
                nestDepth = 0
                inMatchGuard = false
                ParseResult.Failure(e.errorMessage, e.position, e.line, e.column, isFatal = true, code = e.code, hints = e.hints,
                    length = if (e.length > 1) e.length else 0, fixHints = e.fixHints)
            }
            // A declaration that parsed only because the parser passed over a character it has no
            // use for (`let x = 2 $ 4`) is broken all the same: that character is its one error.
            val strayAt = if (result !is ParseResult.Success) -1 else {
                val extent = maxOf(syncPoint(tokens, start), result.remaining.position)
                (start until extent).firstOrNull { tokens[it].type == TokenType.ERROR }?.also { stray ->
                    brokenRanges.add(start to extent)
                    brokenErrorAt.add(tokens[stray].position)
                    for (i in stray + 1 until extent) if (tokens[i].type == TokenType.ERROR) silencedLexErrors.add(i)
                    stream = TokenStream(buffer, extent)
                } ?: -1
            }
            if (strayAt < 0) when (result) {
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
                    // Another language's habit at or before the failure is what went wrong there: said as that, and
                    // ahead of a stray character it led to (the `;` of `for (i = 0; …)`).
                    val habit = habitBefore(result, tokens, start, end, source)
                        ?.takeIf { h -> lexError == null || h.first.position <= tokens[lexError].position }
                    if (habit != null) {
                        if (lexError != null) for (i in lexError until end) if (tokens[i].type == TokenType.ERROR) silencedLexErrors.add(i)
                        val error = habit.toException(source, file)
                        brokenErrorAt.add(error.position)
                        errors.add(error)
                        errors.addAll(laterStatementErrors(error, tokens, start, end, source, file))
                    } else if (lexError != null) {
                        brokenErrorAt.add(tokens[lexError].position)
                        for (i in lexError + 1 until end) if (tokens[i].type == TokenType.ERROR) silencedLexErrors.add(i)
                    } else if (strayItem(result, tokens, start)) {
                        // Not a declaration: what is left of the one before it, or something else at the top.
                        val prev = parsedRanges.lastOrNull()
                        val follows = prev != null && decls.size == parsedRanges.size &&
                            (prev.second until start).all { isTrivia(tokens[it]) } &&
                            (tokens[start].column > 1 || tokens[start].line == tokens[lastCode(tokens, prev.first, prev.second)].line)
                        val error = if (follows) {
                            decls.removeAt(decls.size - 1)
                            parsedRanges.removeAt(parsedRanges.size - 1)
                            brokenRanges[brokenRanges.size - 1] = prev!!.first to end
                            leftOver(tokens, prev.first, start, end, source, file)
                        } else notADeclaration(tokens, start, source, file)
                        brokenErrorAt.add(error.position)
                        errors.add(error)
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
 * [e] with a code: every syntax error a user sees has one. The parser's generic "expected …, but
 * got …" failures carry none while it is still choosing between readings (a coded failure is a
 * committed one), so what is left uncoded when it reports is that: an expected token.
 */
internal fun categorized(e: ParseException): ParseException =
    if (e.code != ErrorCode.UNCATEGORIZED) e else ParseException(
        e.errorMessage, e.position, e.line, e.column, e.sourceCode, e.file, e.length,
        ErrorCode.P0101_EXPECTED_TOKEN, e.hints, e.labels, e.fixHints,
    )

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

/**
 * Whether [failure], of the top-level item at token [start], is that nothing there starts one:
 * no declaration word, and the parser's generic "expected" at that very token (which names
 * whichever kind of declaration it tried last, as in "Expected 'effect'").
 */
private fun strayItem(failure: ParseResult.Failure, tokens: Array<Token>, start: Int): Boolean {
    val t = tokens[start]
    return t.type !in DECLARATION_STARTS && failure.code == ErrorCode.UNCATEGORIZED &&
        failure.line == t.line && failure.column == t.column
}

/**
 * A habit of another language (see Habits.kt) in the declaration at tokens [start] until [end], on
 * a line at or before where [failure] is: the first, as that is where reading went wrong.
 */
private fun habitBefore(failure: ParseResult.Failure, tokens: Array<Token>, start: Int, end: Int, source: String): Habit? {
    var at = if (failure.line > 0) tokenAt(tokens, failure.line, failure.column) else -1
    if (at < 0 || at >= end) at = end - 1
    val src = HabitSource(tokens, source)
    var k = start
    while (k <= at && k < tokens.size) {
        if (!isTrivia(tokens[k]) && (k == start || tokens[k - 1].type == TokenType.NEWLINE)) {
            src.habitAt(k, minOf(src.lineEnd(k), at))?.let { return it }
        }
        k++
    }
    return null
}

/** The last token of tokens [from] until [to] that is not trivia. */
private fun lastCode(tokens: Array<Token>, from: Int, to: Int): Int {
    var k = to - 1
    while (k > from && isTrivia(tokens[k])) k--
    return k
}

/**
 * Token [at] (and what follows it, up to [end]) continues the declaration at [declStart], which
 * parsed complete without it: said at [at], with what the declaration's kind says was meant.
 */
private fun leftOver(tokens: Array<Token>, declStart: Int, at: Int, end: Int, source: String, file: String?): ParseException {
    val t = tokens[at]
    var k = declStart
    while (k < at && (isTrivia(tokens[k]) || tokens[k].type == TokenType.PUB)) k++
    val kind = tokens[k].type
    val (message, hint) = when {
        t.type == TokenType.ASSIGN && tokens.getOrNull(at + 1)?.let { it.type == TokenType.GT && it.line == t.line && it.column == t.column + 1 } == true -> {
            return Habit(
                "`=>` is not Mezze: a lambda's parameters and body are joined by `->`",
                listOf("write `${HabitSource(tokens, source).let { s ->
                    s.text(declStart, at - 1).trim() + " -> " + (if (at + 2 < tokens.size && tokens[at + 2].line == t.line) s.text(at + 2, s.lineEnd(at + 2)) else "…")
                }}`"),
                t, tokens[at + 1], fix = "->",
            ).toException(source, file)
        }
        t.type == TokenType.ARROW ->
            "Unexpected `->`: a lambda's parameters go in braces" to
                "write `{ x } -> …`, or with types `{ x: Int } -> …` (not `(x) -> …` or `x -> …`)"
        t.type == TokenType.PIPE && (kind == TokenType.TYPE || kind == TokenType.NEWTYPE) ->
            "A variant type lists its cases between two `|`, separated by commas" to
                "write `type C = |Red, Green|`; a case may carry fields: `|Circle { r: Float }, Square { side: Float }|`"
        t.type == TokenType.DOT && kind == TokenType.USE -> {
            // The path as written, each `.` between its names made `::`: `std.effects.log.{ a, b }`.
            val line = (k + 1 until end).filter { tokens[it].line == t.line && !isTrivia(tokens[it]) && tokens[it].type != TokenType.EOF }
            val path = line.joinToString("") { i ->
                val tok = tokens[i]
                when (tok.type) {
                    TokenType.DOT -> "::"
                    TokenType.COMMA -> ", "
                    TokenType.LBRACE -> "{ "
                    TokenType.RBRACE -> " }"
                    else -> tok.text
                }
            }
            val use = "use $path"
            return ParseException(
                "A module path is separated by `::`, not `.`", t.position, t.line, t.column, source, file,
                length = 1, code = ErrorCode.P0139_NOT_MEZZE_SYNTAX,
                fixHints = listOf(com.mezze.language.parsedast.diagnostics.FixHint.Suggestion(Loc(file ?: "<unknown>", tokens[k].line, tokens[k].column,
                    tokens[line.last()].line, tokens[line.last()].column + tokens[line.last()].text.length - 1), use, "write `$use`")),
            )
        }
        else -> "Unexpected ${tokenGotDescription(t)}: the declaration before it is complete without it" to
            "remove it, or put it where it belongs in that declaration"
    }
    return ParseException(
        message, t.position, t.line, t.column, source, file,
        length = lengthOnLine(t, source), code = ErrorCode.P0101_EXPECTED_TOKEN, hints = listOf(hint),
    )
}

/** Token [at] starts no declaration, at the top of the file or after a complete one. */
private fun notADeclaration(tokens: Array<Token>, at: Int, source: String, file: String?): ParseException {
    val t = tokens[at]
    val next = tokens.getOrNull(at + 1)
    val comment = t.type == TokenType.SLASH && next != null && next.line == t.line && next.column == t.column + 1 &&
        (next.type == TokenType.SLASH || next.type == TokenType.STAR)
    if (comment) {
        val style = if (next!!.type == TokenType.STAR) "/*" else "//"
        return Habit(
            "Mezze's comments start with `#`, not `$style`",
            listOf("write `# ${HabitSource(tokens, source).let { s -> if (at + 2 < tokens.size && tokens[at + 2].line == t.line) s.text(at + 2, s.lineEnd(at + 2)).removeSuffix("*/").trim() else "…" }}`; each line of a longer comment starts with its own `#`"),
            t, next, fix = if (style == "//") "#" else null,
        ).toException(source, file)
    }
    return ParseException(
        "Expected a declaration (`let`, `type`, `newtype`, `effect`, `ability`, `impl` or `use`), but got ${tokenGotDescription(t)}",
        t.position, t.line, t.column, source, file,
        length = lengthOnLine(t, source), code = ErrorCode.P0101_EXPECTED_TOKEN,
        hints = if (comment) listOf("a comment starts with `#`: `# like this`") else listOf("each declaration starts in column 1 with its word: `let x = 1`"),
    )
}

private fun lexError(t: Token,source: String, file: String?, runaway: Set<Int>): ParseException {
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
    if (!unterminated) foreignCharacter(t, source)?.let { return it.toException(source, file) }
    val (message, charHints) = unexpectedCharacter(t.text)
    return ParseException(
        message,
        t.position, t.line, t.column, source, file,
        code = if (unterminated) ErrorCode.P0001_UNTERMINATED_STRING else ErrorCode.P0002_UNEXPECTED_CHARACTER,
        hints = if (unterminated) hints else charHints,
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
        // A closer that starts its line closes a bracket opened on a line indented as far as it
        // is. One indented deeper than that, with such a bracket below it, is the one left open:
        // `f { a = 1,` in a block whose own `}` then reads as f's.
        var skipped = -1
        var skippedBy = -1
        fun indent(i: Int) = tokens[lineStart(tokens, i)].column
        for (i in start..last) {
            val ty = tokens[i].type
            if (closerOf(ty) != null) open.add(i)
            else if (open.isNotEmpty() && isCloser(ty)) {
                if (skipped < 0 && lineStart(tokens, i) == i) {
                    val c = tokens[i].column
                    val k = open.indexOfLast { closerOf(tokens[it].type) == ty && indent(it) <= c }
                    if (k in 0 until open.size - 1 && indent(open.last()) > c) {
                        skipped = open[k + 1]
                        skippedBy = i
                        while (open.size > k + 1) open.removeAt(open.size - 1)
                    }
                }
                if (closerOf(tokens[open.last()].type) == ty) open.removeAt(open.size - 1)
            }
        }
        if (skipped >= 0) open.add(skipped)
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
                hints = listOf(
                    if (open.last() == skipped) tokens[skippedBy].let { c ->
                        "the `${c.text}` at line ${c.line}, column ${c.column} lines up with an outer bracket, not with this one: add the `$closer` that closes it"
                    } else "it is still open when the declaration ends, $where: add the `$closer` that closes it"
                ),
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
    val length = if (failure.length > 0) failure.length
        else if (tok.line == failure.line && tok.column == failure.column) lengthOnLine(tok, source) else 1
    return ParseException(
        failure.message, failure.position, failure.line, failure.column, source, file,
        length = length, code = failure.code, hints = failure.hints,
        fixHints = failure.fixHints.map { fh ->
            // A failure does not know its file: its fixes are placed in this one.
            if (fh is com.mezze.language.parsedast.diagnostics.FixHint.Suggestion && file != null)
                fh.copy(edits = fh.edits.map { ed -> if (ed.loc.file == "<unknown>") ed.copy(loc = ed.loc.copy(file = file)) else ed })
            else fh
        },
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
 * The errors after [first] in the declaration's tokens [start] until [end], found by reading on
 * from the line after the broken one, at every nesting level that line is in:
 *
 * - a line that is a statement of a `do` block is read with the statements after it at its
 *   column, as a block of their own;
 * - a line that is an arm of a `match` has its body read as an expression;
 * - any other line is passed over.
 *
 * Each unit is read only up to a bracket it did not open, so a line closing what the broken
 * statement opened is not taken for a statement. After a unit, reading goes on from the line
 * after it: deeper, at its level, or out to the levels around it, so a broken statement inside a
 * `do` in a `match` arm, or in a lambda in a `do`, does not hide the statements after the nested
 * block. A unit whose only fault is the block's shape (it ends with a `let`) is not reported:
 * that is what the broken statement did to the block.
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
    var at = tokenAt(tokens, first.line, first.column)
    if (at !in start until end) return found
    // Lines deeper than this column, after [at], belong to the unit [at] is in.
    var column = tokens[lineStart(tokens, at)].column
    while (found.size < MAX_PARSE_ERRORS) {
        var next = nextLine(tokens, at, end)
        while (next < end && tokens[next].column > column) next = nextLine(tokens, next, end)
        if (next >= end || tokens[next].column <= 1) return found
        val head = tokens[next]
        // A line that closes a bracket opened above: part of the statement that opened it.
        if (isCloser(head.type)) {
            at = next
            column = head.column
            continue
        }
        val opener = blockOpener(tokens, next, start)
        val slice = ArrayList<Token>()
        val unitEnd: Int
        when (opener) {
            TokenType.DO -> {
                var blockEnd = next
                while (blockEnd < end && (blockEnd == next || tokens[blockEnd].column >= head.column)) blockEnd = nextLine(tokens, blockEnd, end)
                unitEnd = balancedEnd(tokens, next, blockEnd)
                slice.add(Token(TokenType.DO, "do", head.position, head.line, head.column))
                for (i in next until unitEnd) slice.add(tokens[i])
            }
            TokenType.IS -> {
                var armEnd = nextLine(tokens, next, end)
                while (armEnd < end && tokens[armEnd].column > head.column) armEnd = nextLine(tokens, armEnd, end)
                unitEnd = balancedEnd(tokens, next, armEnd)
                // The arm's body: what follows its first `->` outside brackets.
                var depth = 0
                var arrow = -1
                for (i in next until unitEnd) {
                    val ty = tokens[i].type
                    if (closerOf(ty) != null) depth++
                    else if (isCloser(ty)) depth--
                    else if (ty == TokenType.ARROW && depth == 0) { arrow = i; break }
                }
                if (arrow >= 0) for (i in arrow + 1 until unitEnd) slice.add(tokens[i])
            }
            else -> unitEnd = nextLine(tokens, next, end)
        }
        val unitLast = maxOf(next, unitEnd - 1)
        if (slice.all { isTrivia(it) || it.type == TokenType.DO }) {
            at = unitLast
            column = head.column
            continue
        }
        val eofAt = tokens[unitEnd.coerceAtMost(tokens.size - 1)]
        slice.add(Token(TokenType.EOF, "", eofAt.position, eofAt.line, eofAt.column))
        val sliceTokens = slice.toTypedArray()
        val firstCode = if (opener == TokenType.DO) 1 else 0
        val r = try {
            if (opener == TokenType.DO) doExpression(TokenStream(slice)) else expression(TokenStream(slice))
        } catch (e: ParseException) {
            if (e.code == ErrorCode.P0131_NESTING_TOO_DEEP || e.code == ErrorCode.P0132_PARSER_LIMIT_EXCEEDED) throw e
            nestDepth = 0
            inMatchGuard = false
            ParseResult.Failure(e.errorMessage, e.position, e.line, e.column, isFatal = true, code = e.code, hints = e.hints)
        }
        val failure = (r as? ParseResult.Failure)?.takeIf { f ->
            f.code !in BLOCK_SHAPE &&
                !(f.line > 0 && tokenAt(sliceTokens, f.line, f.column).let { it < firstCode || it >= sliceTokens.size - 1 })
        }
        if (failure == null) {
            at = unitLast
            column = head.column
            continue
        }
        val error = locate(failure, sliceTokens, firstCode, sliceTokens.size - 1, source, file)
        if (error.code == ErrorCode.P0140_UNCLOSED_DELIMITER) return found
        val errorAt = tokenAt(tokens, error.line, error.column)
        if (errorAt <= at || errorAt >= end) return found
        found.add(error)
        at = errorAt
        column = tokens[lineStart(tokens, at)].column
    }
    return found
}

private fun isCloser(type: TokenType) = type == TokenType.RPAREN || type == TokenType.RBRACKET || type == TokenType.RBRACE

/** Tokens [from] until [to], cut before a closing bracket that nothing in them opened. */
private fun balancedEnd(tokens: Array<Token>, from: Int, to: Int): Int {
    var depth = 0
    for (i in from until to) {
        val ty = tokens[i].type
        if (closerOf(ty) != null) depth++
        else if (isCloser(ty)) {
            if (depth == 0) return i
            depth--
        }
    }
    return to
}

/**
 * What the line starting at token [head] is inside: walking up over the lines at its column or
 * deeper, the last token of the line above them (`do` for a statement of a block, `is` for an arm
 * of a `match`); null when the declaration's first line is reached.
 */
private fun blockOpener(tokens: Array<Token>, head: Int, start: Int): TokenType? {
    val column = tokens[head].column
    var first = head
    while (true) {
        var prev = first - 1
        while (prev >= start && isTrivia(tokens[prev])) prev--
        if (prev < start) return null
        val prevHead = lineStart(tokens, prev)
        if (tokens[prevHead].column < column) return tokens[prev].type
        first = prevHead
    }
}

/** The names written inside the interpolations (`$( … )`) of a string token's [text], into [into]. */
private fun interpolatedNames(text: String, into: MutableSet<String>) {
    var i = text.indexOf("$(")
    while (i >= 0) {
        var depth = 0
        var j = i + 1
        while (j < text.length) {
            if (text[j] == '(') depth++ else if (text[j] == ')') { depth--; if (depth == 0) break }
            j++
        }
        IDENTIFIER_IN_TEXT.findAll(text.substring(i + 2, j.coerceAtMost(text.length))).forEach { into += it.value }
        i = text.indexOf("$(", j)
    }
}

private val IDENTIFIER_IN_TEXT = Regex("[A-Za-z_][A-Za-z0-9_]*")
