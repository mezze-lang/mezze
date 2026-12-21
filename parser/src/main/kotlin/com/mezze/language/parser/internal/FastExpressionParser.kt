package com.mezze.language.parser.internal

import com.mezze.language.ast.OperatorMapping
import com.mezze.language.parsedast.*
import com.mezze.language.parser.*
import com.mezze.language.parser.internal.TokenType.*
import com.mezze.language.parser.internal.lib.*

/** Thrown when [FastExpressionParser] meets input it does not read exactly as the combinators do. */
internal object FastBail : RuntimeException(null, null, false, false) {
    private fun readResolve(): Any = FastBail
}

/**
 * The expression grammar of [expression], hand-written over the token array.
 *
 * Every success is the combinators' success: same node, same end, same steps. Wherever the
 * combinators would fail, throw, or succeed only by backtracking over a failure this parser
 * cannot reproduce, it throws [FastBail] and [expressionFast] parses the expression again with
 * the combinators. Patterns and types are read by the combinator parsers.
 */
internal class FastExpressionParser(private val s: ParseSession, private val buf: TokenBuffer) {
    private val t: Array<Token> = buf.array
    private val n = t.size
    private val file = s.currentFile ?: "<unknown>"

    /** The token index just past the last thing parsed. */
    var pos = 0

    private fun type(i: Int): TokenType? = if (i < n) t[i].type else null

    private fun bail(): Nothing {
        if (FastStats.ON) FastStats.bail(Throwable().stackTrace[1].let { "${it.methodName}:${it.lineNumber}" })
        throw FastBail
    }

    private fun skipNl(from: Int): Int {
        var i = from
        while (i < n) {
            val ty = t[i].type
            if (ty == NEWLINE || ty == COMMENT || ty == ERROR) i++ else break
        }
        return i
    }

    private fun skipNlOnly(from: Int): Int {
        var i = from
        while (i < n) {
            val ty = t[i].type
            if (ty == NEWLINE || ty == ERROR) i++ else break
        }
        return i
    }

    private fun stream(i: Int) = TokenStream(buf, i)

    /** [spanLocTo] from [start] to the stream at [end]. */
    private fun spanTo(start: Token, end: Int): Loc =
        spanLoc(start, if (end > 0 && end - 1 < n) t[end - 1] else start, file)

    /** [streamLoc] at [i]. */
    private fun locAt(i: Int): Loc {
        val tk = if (i < n) t[i] else t.lastOrNull()
        return if (tk != null) tokenLoc(tk, file) else Loc(file, 1, 1, 1, 1)
    }

    private fun upper(name: String): Boolean {
        if (name.isEmpty()) return false
        val c = name[0]
        return if (c < '\u0080') c in 'A'..'Z' else Character.isUpperCase(c)
    }

    /** [tokenLoc] of a token whose text has no line break. */
    private fun loc1(tk: Token): Loc = Loc(file, tk.line, tk.column, tk.line, tk.column + tk.text.length - 1)

    private fun arrowAfterBrace(i: Int): Boolean {
        if (type(i) != LBRACE) return false
        val close = buf.closingBrace(i)
        if (close < 0) return false
        var after = close + 1
        while (after < n && t[after].type == NEWLINE) after++
        return after < n && t[after].type == ARROW
    }

    fun expr(i: Int): ParsedExpr {
        s.parseTickAt(buf, i)
        if (s.nestDepth >= ParseSession.MAX_NEST_DEPTH) bail()
        s.nestDepth++
        try {
            return binaryFrom(i, 1)
        } finally {
            s.nestDepth--
        }
    }

    private fun binary(op: Token, left: ParsedExpr, right: ParsedExpr): ParsedExpr =
        ParsedBinaryOp(OperatorMapping.parse(op.text), left, right, left.loc.spanTo(right.loc))

    /** The binding level of a binary operator, from `||` (1) to `*` (6); 0 for anything else. */
    private fun level(ty: TokenType?): Int = when (ty) {
        OR -> 1
        AND -> 2
        PIPE_OP -> 3
        EQ, NEQ, LT, GT, LTE, GTE -> 4
        PLUS, MINUS -> 5
        STAR, SLASH, PERCENT -> 6
        else -> 0
    }

    /**
     * The operators at [min] and above, by precedence climbing: the same trees as the chain
     * logicalOr → … → multiplicative, each level a left-associative loop over the next.
     */
    private fun binaryFrom(i: Int, min: Int): ParsedExpr {
        var left = unary(i)
        while (true) {
            val p = pos
            var ty = type(p)
            var at = p
            if ((ty == NEWLINE || ty == COMMENT) && min <= 3) {
                var a = p
                while (type(a) == NEWLINE || type(a) == COMMENT) a++
                if (type(a) == PIPE_OP) {
                    at = a
                    ty = PIPE_OP
                }
            }
            val lv = level(ty)
            if (lv == 0 || lv < min) break
            val op = t[at]
            when (lv) {
                3 -> {
                    for (k in p until at) if (t[k].type == COMMENT) bail()
                    val right = binaryFrom(skipNl(at + 1), 4)
                    if (countPipePlaceholders(right) != 1) bail()
                    if (pipePlaceholderInReceiverPosition(right) != null) bail()
                    left = ParsedPipe(left, right, left.loc.spanTo(right.loc))
                }
                5 -> {
                    if (at + 1 < n) {
                        val nx = t[at + 1]
                        if (nx.type == ty && nx.line == op.line && nx.column == op.column + op.text.length) bail()
                    }
                    left = binary(op, left, binaryFrom(skipNl(at + 1), 6))
                }
                6 -> {
                    if (type(at + 1) == ty) bail()
                    left = binary(op, left, unary(skipNl(at + 1)))
                }
                else -> left = binary(op, left, binaryFrom(skipNl(at + 1), lv + 1))
            }
        }
        return left
    }

    private fun unary(i: Int): ParsedExpr {
        if (type(i) != MINUS) return postfix(primary(i))
        val opLoc = loc1(t[i])
        val j = skipNl(i + 1)
        if (j >= n) bail()
        val lit = t[j]
        val seed: ParsedExpr = try {
            when (lit.type) {
                INTEGER -> ("-" + lit.text).toLongOrNull()?.let { ParsedIntLit(it, opLoc) }
                    ?: ParsedIntLit(0L, opLoc, big = "-" + lit.text)
                FLOAT -> ParsedFloatLit(-lit.text.toDouble(), opLoc)
                FRACTION -> {
                    val parts = lit.text.split("//")
                    if (parts.size != 2) bail()
                    ParsedFracLit(-parts[0].toLong(), parts[1].toLong(), opLoc)
                }
                else -> bail()
            }
        } catch (e: NumberFormatException) {
            bail()
        }
        pos = j + 1
        return postfix(seed)
    }

    /** The postfix loop of [continuePostfix] from [seed], which ends at [pos]. */
    private fun postfix(seed: ParsedExpr): ParsedExpr {
        var r = seed
        while (true) {
            val p = pos
            when (type(p)) {
                LBRACE -> {
                    if (!s.inMatchGuard && arrowAfterBrace(p)) break
                    val args = recordLiteral(p)
                    r = when {
                        r is ParsedIdentifier && upper(r.localName) ->
                            ParsedVariantConstruct(r.localName, args, r.loc.spanTo(args.loc))
                        r is ParsedVariantConstruct -> r.copy(value = args, loc = r.loc.spanTo(args.loc))
                        else -> ParsedFunctionCall(r, args, r.loc.spanTo(args.loc))
                    }
                }
                DOT -> {
                    if (type(p + 1) == LPAREN) {
                        val typeName = when {
                            r is ParsedIdentifier -> r.localName
                            r is ParsedVariantConstruct && r.value == null -> r.constructor
                            else -> bail()
                        }
                        val inner = expr(skipNl(p + 2))
                        val rp = skipNl(pos)
                        if (type(rp) != RPAREN) bail()
                        r = ParsedNewtypeConstruct(typeName, inner, r.loc.spanTo(loc1(t[rp])))
                        pos = rp + 1
                    } else {
                        val m = p + 1
                        val mt = type(m)
                        // `t.0`: the full parser says what a positional field is in Mezze.
                        if (mt == INTEGER || mt == FLOAT) bail()
                        if (mt != IDENTIFIER && mt != FOR) break
                        val ml = loc1(t[m])
                        r = ParsedMemberAccess(r, t[m].text, r.loc.spanTo(ml), ml)
                        pos = m + 1
                    }
                }
                NEWLINE, COMMENT -> {
                    var a = p
                    while (type(a) == NEWLINE || type(a) == COMMENT) a++
                    if (type(a) != DOT) break
                    val m = a + 1
                    val mt = type(m)
                    if (mt != IDENTIFIER && mt != FOR) break
                    val ml = loc1(t[m])
                    r = ParsedMemberAccess(r, t[m].text, r.loc.spanTo(ml), ml)
                    pos = m + 1
                }
                LPAREN -> bail()
                IDENTIFIER -> {
                    if (r is ParsedIdentifier || r is ParsedVariantConstruct) bail()
                    break
                }
                STRING, INTEGER, FLOAT, FRACTION, BOOLEAN -> {
                    if (r is ParsedIdentifier || r is ParsedMemberAccess || r is ParsedVariantConstruct) bail()
                    break
                }
                else -> break
            }
        }
        return r
    }

    private fun primary(i: Int): ParsedExpr = when (type(i)) {
        LPAREN -> if (type(i + 1) == RPAREN) bail() else paren(i)
        PERFORM -> perform(i)
        DO -> doBlock(i)
        MATCH -> match(i)
        IF -> ifExpr(i)
        INTEGER, NAT, FLOAT, FRACTION, STRING -> literal(i)
        AT -> {
            pos = i + 1
            ParsedPipePlaceholder(loc1(t[i]))
        }
        IDENTIFIER -> identifier(i)
        LBRACKET -> seqLiteral(i)
        LBRACE -> if (arrowAfterBrace(i)) lambda(i) else recordLiteral(i)
        else -> bail()
    }

    private fun literal(i: Int): ParsedExpr {
        val tk = t[i]
        val loc = if (tk.type == STRING) tokenLoc(tk, file) else loc1(tk)
        pos = i + 1
        return when (tk.type) {
            INTEGER -> tk.text.toLongOrNull()?.let { ParsedIntLit(it, loc) } ?: ParsedIntLit(0L, loc, big = tk.text)
            NAT -> tk.text.toLongOrNull()?.let { ParsedNatLit(it, loc) } ?: ParsedNatLit(0L, loc, big = tk.text)
            FLOAT -> ParsedFloatLit(try { tk.text.toDouble() } catch (e: NumberFormatException) { bail() }, loc)
            FRACTION -> {
                val parts = tk.text.split("//")
                if (parts.size != 2) bail()
                try {
                    ParsedFracLit(parts[0].toLong(), parts[1].toLong(), loc)
                } catch (e: NumberFormatException) {
                    bail()
                }
            }
            else -> {
                val content = tk.text.removeSurrounding("\"")
                if (s.hasUnescapedInterpolation(content)) interpolated(content, loc)
                else ParsedStringLit(listOf(ParsedStringPart.Literal(s.processEscapeSequences(content))), loc)
            }
        }
    }

    /** [parseParsedInterpolatedString], each `$( … )` read by a parser over its own tokens. */
    private fun interpolated(content: String, loc: Loc): ParsedExpr {
        val parts = ArrayList<ParsedStringPart>()
        var i = 0
        val sb = StringBuilder()
        var line = loc.startLine
        var col = loc.startCol + 1
        while (i < content.length) {
            if (i + 1 < content.length && content[i] == '$' && content[i + 1] == '(') {
                if (sb.isNotEmpty()) {
                    parts.add(ParsedStringPart.Literal(s.processEscapeSequences(sb.toString())))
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
                if (exprText.isBlank()) bail()
                val tokens = try {
                    Lexer(exprText, startLine = line, startColumn = col + 2).tokenize()
                } catch (e: LexerException) {
                    bail()
                }
                val inner = FastExpressionParser(s, TokenBuffer(tokens))
                val e = inner.expr(0)
                // One expression only: anything after it is the full parser's to report (`$(1 2)` dropped the `2`).
                var k = inner.pos
                while (k < tokens.size && (tokens[k].type == NEWLINE || tokens[k].type == COMMENT)) k++
                if (k < tokens.size && tokens[k].type != EOF) bail()
                parts.add(ParsedStringPart.Interpolation(e))
                for (k in i until j) {
                    if (content[k] == '\n') { line++; col = 1 } else col++
                }
                i = j
            } else if (content[i] == '\\' && i + 1 < content.length && content[i + 1] == '$') {
                sb.append('$')
                col += 2
                i += 2
            } else {
                val ch = content[i]
                sb.append(ch)
                if (ch == '\n') { line++; col = 1 } else col++
                i++
            }
        }
        if (sb.isNotEmpty()) parts.add(ParsedStringPart.Literal(s.processEscapeSequences(sb.toString())))
        return ParsedStringLit(parts, loc)
    }

    private fun identifier(i: Int): ParsedExpr {
        val start = t[i]
        var p = i + 1
        var segments: ArrayList<String>? = null
        while (type(p) == DOUBLE_COLON) {
            if (type(p + 1) != IDENTIFIER) bail()
            val sg = segments ?: arrayListOf(start.text).also { segments = it }
            sg.add(t[p + 1].text)
            p += 2
        }
        val name: ParsedIdentifier
        if (segments == null) {
            if (upper(start.text)) {
                pos = p
                return ParsedVariantConstruct(start.text, null, loc1(start))
            }
            name = ParsedIdentifier(start.text, null, loc1(start))
        } else {
            val sg = segments!!
            name = ParsedIdentifier(sg.last(), ParsedModulePath(sg.dropLast(1)), spanLoc(start, t[p - 1], file))
        }
        if (type(p) == MACRO_INPUT) {
            val call = s.macroCallAfter(name, stream(p)) ?: bail()
            pos = call.remaining.position
            return call.value
        }
        pos = p
        return name
    }

    private fun paren(i: Int): ParsedExpr {
        val inner = expr(i + 1)
        if (type(pos) != RPAREN) bail()
        val loc = spanLoc(t[i], t[pos], file)
        pos++
        return ParsedParens(inner, loc)
    }

    private fun seqLiteral(i: Int): ParsedExpr {
        val lb = t[i]
        var p = skipNl(i + 1)
        if (type(p) == RBRACKET) {
            pos = p + 1
            return ParsedSeqLit(emptyList(), spanLoc(lb, t[p], file))
        }
        val elements = ArrayList<ParsedSeqElement>()
        elements.add(seqElement(p))
        p = pos
        while (type(p) == COMMA) {
            val a = skipNl(p + 1)
            if (type(a) == RBRACKET) {
                // The combinators try an element at the `]` and spend its step before failing.
                s.parseTickAt(buf, a)
                p = a
                break
            }
            elements.add(seqElement(a))
            p = pos
        }
        var regular = false
        for (e in elements) {
            if (e is ParsedSeqElement.Regular) regular = true else if (regular) bail()
        }
        val q = skipNl(p)
        if (type(q) != RBRACKET) bail()
        pos = q + 1
        return ParsedSeqLit(elements, spanLoc(lb, t[q], file))
    }

    private fun seqElement(p: Int): ParsedSeqElement {
        if (type(p) != ELLIPSIS) return ParsedSeqElement.Regular(expr(p))
        val e = expr(p + 1)
        return ParsedSeqElement.Spread(e, spanTo(t[p], pos))
    }

    private var annEnd = 0

    /** The comments [skipNewlinesCollectAnnotations] collects at [i], null when there are none; ends at [annEnd]. */
    private fun annotations(i: Int): ParseSession.AnnotationBlock? {
        var k = i
        while (type(k) == NEWLINE) k++
        if (type(k) != COMMENT) {
            annEnd = k
            return null
        }
        val (rest, block) = s.skipNewlinesCollectAnnotations(stream(i))
        annEnd = rest.position
        return block
    }

    private fun recordLiteral(i: Int): ParsedRecordLit {
        if (type(i) != LBRACE) bail()
        val lb = t[i]
        val entries = ArrayList<ParsedRecordEntry>()
        var cur = skipNlOnly(i + 1)
        while (true) {
            s.parseTickAt(buf, cur)
            val ann = annotations(cur)
            cur = annEnd
            val ty = type(cur)
            if (ty == null || ty == RBRACE) break
            if (ty == ELLIPSIS && type(skipNlOnly(cur + 1)) == RBRACE) break
            entries.add(recordEntry(cur, ann))
            cur = skipNlOnly(pos)
            if (type(cur) == COMMA) cur = skipNlOnly(cur + 1) else break
        }
        var q = skipNl(cur)
        if (type(q) == ELLIPSIS) q = skipNl(q + 1)
        if (type(q) != RBRACE) bail()
        pos = q + 1
        return ParsedRecordLit(entries, spanLoc(lb, t[q], file))
    }

    private fun recordEntry(p: Int, ann: ParseSession.AnnotationBlock?): ParsedRecordEntry {
        if (type(p) == ELLIPSIS) {
            val e = expr(p + 1)
            return ParsedRecordEntry.Spread(e, spanTo(t[p], pos), ann?.regularComments ?: emptyList())
        }
        if (type(p) != IDENTIFIER) bail()
        val field = t[p]
        val value: ParsedExpr?
        val loc: Loc
        when (type(p + 1)) {
            COLON -> bail()
            ASSIGN -> {
                value = expr(p + 2)
                loc = spanTo(field, pos)
            }
            else -> {
                value = null
                loc = loc1(field)
                pos = p + 1
            }
        }
        val leading = if (ann == null) emptyList() else ann.regularComments + (
            if (ann.docComment != null) listOf(ParsedComment("## ${ann.docComment}", true, loc)) else emptyList())
        return ParsedRecordEntry.Field(field.text, value, loc, leading)
    }

    private fun lambda(i: Int): ParsedExpr {
        val lb = t[i]
        val params = lambdaParams(skipNl(i + 1))
        val close = skipNl(pos)
        if (type(close) != RBRACE) bail()
        val arrow = skipNl(close + 1)
        if (type(arrow) != ARROW) bail()
        val b = skipNl(arrow + 1)
        if (b < n) {
            val nt = t[b]
            if (nt.type == LET) bail()
            if (nt.type == IDENTIFIER && upper(nt.text)) {
                var sc = b + 1
                while (type(sc) == IDENTIFIER) sc++
                if (type(skipNl(sc)) == DO) bail()
            }
        }
        val body = expr(b)
        return ParsedLambda(params, body, null, emptyList(), spanTo(lb, pos))
    }

    private var entryEnd = 0

    /** One [lambdaParameterEntry] at [q], added to [names] and [types] when it parses. */
    private fun paramEntry(q: Int, names: ArrayList<Token>, types: ArrayList<ParsedTypeAnnotation?>): Boolean {
        if (type(q) != IDENTIFIER) return false
        val tk = t[q]
        if (checkReservedName(tk.text, isParameter = true) != null) return false
        if (type(q + 1) == COLON) {
            val r = timed("types", q + 2) { s.typeAnnotationParser(stream(q + 2)) }
            if (r !is ParseResult.Success) return false
            names.add(tk)
            types.add(r.value)
            entryEnd = r.remaining.position
        } else {
            names.add(tk)
            types.add(null)
            entryEnd = q + 1
        }
        return true
    }

    private fun lambdaParams(p: Int): ParsedLambdaParams {
        val names = ArrayList<Token>()
        val types = ArrayList<ParsedTypeAnnotation?>()
        if (paramEntry(p, names, types)) {
            var q = entryEnd
            while (type(q) == COMMA && paramEntry(q + 1, names, types)) q = entryEnd
            if (type(q) == COMMA) q++
            if (types.any { it != null }) {
                // Each parameter is where its NAME is written — what hover, highlight and rename point at.
                val fields = names.indices.map { k ->
                    val ty = types[k] ?: ParsedNamedType("'${names[k].text}", loc1(names[k]))
                    ParsedRecordTypeEntry(names[k].text, ty, loc1(names[k]))
                }
                pos = q
                return ParsedLambdaParams.Typed(fields)
            }
        }
        val toks = ArrayList<Token>()
        var q = p
        if (type(q) == IDENTIFIER) {
            toks.add(t[q])
            q++
            while (type(q) == COMMA && type(q + 1) == IDENTIFIER) {
                toks.add(t[q + 1])
                q += 2
            }
            if (type(q) == COMMA) q++
        }
        for (tk in toks) if (checkReservedName(tk.text, isParameter = true) != null) bail()
        val afterComma = if (type(q) == COMMA) skipNl(q + 1) else q
        val open = type(afterComma) == ELLIPSIS
        pos = if (open) skipNl(afterComma + 1) else afterComma
        return ParsedLambdaParams.Untyped(toks.map { it.text }, open, toks.map { loc1(it) })
    }

    private fun ifExpr(i: Int): ParsedExpr {
        val ifTok = t[i]
        val cond = expr(skipNl(i + 1))
        val th = skipNl(pos)
        if (type(th) != THEN) bail()
        val thenBranch = expr(skipNl(th + 1))
        val el = skipNl(pos)
        if (type(el) != ELSE) bail()
        val elseBranch = expr(skipNl(el + 1))
        return ParsedIf(cond, thenBranch, elseBranch, spanTo(ifTok, pos))
    }

    /** [parseQualifiedRef] at [p]; null when [p] is not an identifier. */
    private fun qualifiedRef(p: Int): ParsedQualifiedRef? {
        if (type(p) != IDENTIFIER) return null
        val start = t[p]
        val segments = arrayListOf(start.text)
        var q = p + 1
        while (type(q) == DOUBLE_COLON && type(q + 1) == IDENTIFIER) {
            segments.add(t[q + 1].text)
            q += 2
        }
        val qualifier = if (segments.size == 1) null else ParsedModulePath(segments.dropLast(1))
        pos = q
        return ParsedQualifiedRef(segments.last(), qualifier, spanTo(start, q))
    }

    private fun perform(i: Int): ParsedExpr {
        val pt = t[i]
        val ref = qualifiedRef(skipNl(i + 1)) ?: bail()
        val s2 = skipNl(pos)
        val firstParams = if (type(s2) == LBRACE) recordLiteral(s2) else null
        val s3 = if (firstParams != null) pos else s2
        val sa = skipNl(s3)
        val nt = type(sa)
        if (nt != COMMA && nt != IN) {
            if (type(s2) != LBRACE) bail()
            val args = recordLiteral(s2)
            return ParsedEffectCall(ref, args, spanTo(pt, pos))
        }
        val handlers = arrayListOf(ParsedPerformHandler(ref, firstParams))
        var cur = sa
        while (type(cur) == COMMA) {
            val r = qualifiedRef(skipNl(cur + 1)) ?: bail()
            val s4 = skipNl(pos)
            val params = if (type(s4) == LBRACE) recordLiteral(s4) else null
            handlers.add(ParsedPerformHandler(r, params))
            cur = skipNl(if (params != null) pos else s4)
        }
        if (type(cur) != IN) bail()
        val body = expr(skipNl(cur + 1))
        return ParsedPerform(handlers, body, spanTo(pt, pos))
    }

    private var patEnd = 0

    /** [letBindingPattern] at [p], null when it fails; ends at [patEnd]. */
    private fun letPattern(p: Int): ParsedPattern? = when (type(p)) {
        PLACEHOLDER -> {
            patEnd = p + 1
            ParsedWildcardPattern(loc1(t[p]))
        }
        IDENTIFIER -> {
            val name = t[p].text
            if (checkReservedName(name) != null || name.first().isUpperCase()) null
            else {
                patEnd = p + 1
                ParsedVariablePattern(name, loc1(t[p]))
            }
        }
        LBRACE -> when (val r = s.letBindingPattern(stream(p))) {
            is ParseResult.Success -> {
                patEnd = r.remaining.position
                r.value
            }
            is ParseResult.Failure -> null
        }
        else -> null
    }

    private fun doBlock(i: Int): ParsedExpr {
        val doTok = t[i]
        val s1 = skipNlOnly(i + 1)
        val statements = ArrayList<ParsedStatement>()
        var cur = s1
        val first = skipNl(s1)
        val blockColumn = if (first < n) t[first].column else bail()
        var result: ParsedExpr? = null
        var resultEnd = 0
        var resultComments: List<ParsedComment> = emptyList()
        while (result == null) {
            s.parseTickAt(buf, cur)
            val ann = annotations(cur)
            cur = annEnd
            if (cur >= n) bail()
            val tk = t[cur]
            if (tk.column < blockColumn && tk.type != EOF) bail()
            if (tk.type == LET) {
                // `let _ = …` is an error: the combinator parser words it.
                if (type(skipNl(cur + 1)) == PLACEHOLDER) bail()
                val pattern = letPattern(skipNl(cur + 1)) ?: bail()
                if (!pattern.isIrrefutable()) bail()
                val s3 = skipNl(patEnd)
                var typeAnnotation: ParsedTypeAnnotation? = null
                var afterType = s3
                if (type(s3) == COLON) {
                    val r = s.typeAnnotationParser(stream(skipNl(s3 + 1)))
                    if (r !is ParseResult.Success) bail()
                    typeAnnotation = r.value
                    afterType = r.remaining.position
                }
                val assign = skipNl(afterType)
                if (type(assign) != ASSIGN) bail()
                val value = expr(skipNl(assign + 1))
                statements.add(
                    ParsedStatement.Let(
                        pattern, typeAnnotation, value, spanTo(tk, pos),
                        leadingComments = ann?.regularComments ?: emptyList(),
                        docComment = ann?.docComment,
                        metadata = ann?.metadata,
                    )
                )
                cur = skipNlOnly(pos)
            } else {
                if (letPattern(cur) != null && type(skipNl(patEnd)) == ASSIGN) bail()
                val e = expr(cur)
                val end = pos
                val next = skipNl(end)
                val nt = if (next < n) t[next] else null
                val terminating = nt != null &&
                    (nt.type == COMMA || nt.type == RBRACE || nt.type == RPAREN || nt.type == RBRACKET)
                if (nt != null && nt.type != EOF && nt.column >= blockColumn && !terminating) {
                    statements.add(
                        ParsedStatement.Expr(
                            e, e.loc,
                            leadingComments = ann?.regularComments ?: emptyList(),
                            docComment = ann?.docComment,
                            metadata = ann?.metadata,
                        )
                    )
                    cur = skipNlOnly(end)
                } else {
                    result = e
                    resultEnd = end
                    resultComments = ann?.regularComments ?: emptyList()
                }
            }
        }
        val res = result!!
        val blockCol = if (statements.isEmpty()) res.loc.startCol else statements[0].loc.startCol
        for (st in statements) if (st.loc.startCol != blockCol) bail()
        if (res.loc.startCol != blockCol) bail()
        pos = resultEnd
        val loc = Loc(file, doTok.line, doTok.column, res.loc.endLine, res.loc.endCol)
        return ParsedDo(statements, res, loc, resultLeadingComments = resultComments)
    }

    private fun guarded(p: Int): ParsedExpr {
        val saved = s.inMatchGuard
        s.inMatchGuard = true
        try {
            return expr(p)
        } finally {
            s.inMatchGuard = saved
        }
    }

    private fun pattern(p: Int): ParseResult<ParsedPattern> = timed("patterns", p) { s.patternParser(stream(p)) }

    private inline fun <T> timed(what: String, at: Int, f: () -> ParseResult<T>): ParseResult<T> {
        if (!FastStats.ON) return f()
        val t0 = System.nanoTime()
        val r = f()
        FastStats.add("delegate.$what.ns", System.nanoTime() - t0)
        if (r is ParseResult.Success) FastStats.add("delegate.$what.tokens", (r.remaining.position - at).toLong())
        return r
    }

    private fun match(i: Int): ParsedExpr {
        val matchTok = t[i]
        val s1 = skipNl(i + 1)
        if (type(s1) == IDENTIFIER && type(s1 + 1) == IDENTIFIER && t[s1 + 1].text == "case") bail()
        val scrutinee = expr(s1)
        val isAt = skipNl(pos)
        if (type(isAt) != IS) bail()
        val s3 = skipNlOnly(isAt + 1)
        val firstArm = skipNl(s3)
        val firstColumn = if (firstArm < n) t[firstArm].column else bail()
        val firstAnn = annotations(s3)
        val cases = ArrayList<ParsedMatchCase>()
        cases.add(matchCase(annEnd, firstAnn) ?: bail())
        var cur = skipNlOnly(pos)
        while (true) {
            s.parseTickAt(buf, cur)
            val ann = annotations(cur)
            val at = annEnd
            if (at >= n) break
            val tk = t[at]
            if (tk.type == EOF || tk.column < firstColumn) break
            cases.add(matchCase(at, ann) ?: break)
            cur = skipNlOnly(pos)
        }
        pos = cur
        return ParsedMatch(scrutinee, cases, spanTo(matchTok, cur))
    }

    /** [matchCase] at [p]; null when the combinators fail there, which ends the arms. */
    private fun matchCase(p: Int, ann: ParseSession.AnnotationBlock?): ParsedMatchCase? {
        val firstPattern = pattern(skipNl(p)) as? ParseResult.Success ?: return null
        val patterns = arrayListOf(firstPattern.value)
        val altGuards = arrayListOf<ParsedExpr?>(null)
        var cur = skipNl(firstPattern.remaining.position)
        cur = altGuard(cur, altGuards)
        while (type(cur) == PIPE) {
            val next = pattern(skipNl(cur + 1)) as? ParseResult.Success ?: break
            patterns.add(next.value)
            altGuards.add(null)
            cur = altGuard(skipNl(next.remaining.position), altGuards)
        }
        val perAlt = if (patterns.size > 1 && altGuards.any { it != null }) altGuards.toList() else emptyList()
        val guard: ParsedExpr?
        val arrow: Int
        if (type(cur) == IF) {
            val g = skipNl(cur + 1)
            if (type(g) == LET) bail()
            guard = guarded(g)
            arrow = skipNl(pos)
        } else {
            guard = if (patterns.size == 1) altGuards[0] else null
            arrow = skipNl(cur)
        }
        if (type(arrow) != ARROW) return null
        val body = expr(skipNl(arrow + 1))
        return ParsedMatchCase(
            patterns, guard, emptyList(), body, firstPattern.value.loc,
            leadingComments = ann?.regularComments ?: emptyList(),
            docComment = ann?.docComment,
            metadata = ann?.metadata,
            altGuards = perAlt,
        )
    }

    /** The `if` guard of the alternative just parsed, put in the last slot of [altGuards]; returns where the arm goes on. */
    private fun altGuard(cur: Int, altGuards: ArrayList<ParsedExpr?>): Int {
        if (type(cur) != IF) return cur
        val g = skipNl(cur + 1)
        if (type(g) == LET) return cur
        altGuards[altGuards.size - 1] = guarded(g)
        return skipNl(pos)
    }
}

/** Counts for measuring the hand-written path, kept only when `mezze.parser.fastStats` is set. */
internal object FastStats {
    @JvmField val ON = System.getProperty("mezze.parser.fastStats") != null
    private val counts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>()

    fun add(key: String, v: Long) = counts.computeIfAbsent(key) { java.util.concurrent.atomic.LongAdder() }.add(v)
    fun bail(where: String) = add("bail@$where", 1)
    fun reset() = counts.clear()
    fun report(): String = counts.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}\t${it.value.sum()}" }
}

/**
 * Whether declaration bodies are read by [FastExpressionParser]. On unless `mezze.parser.fast=0`
 * or `MEZZE_PARSER_FAST=0`; a test may set it.
 */
internal object FastSwitch {
    @JvmField var on: Boolean = System.getProperty("mezze.parser.fast") != "0" && System.getenv("MEZZE_PARSER_FAST") != "0"
}

private val FAST_VERIFY = System.getProperty("mezze.parser.fastVerify") != null

/** [expression] at [stream], read by [FastExpressionParser] when it is switched on ([FastSwitch]) and can. */
internal fun ParseSession.expressionFast(stream: TokenStream): ParseResult<ParsedExpr> {
    if (!FastStats.ON) return expressionFastImpl(stream)
    val t0 = System.nanoTime()
    val r = expressionFastImpl(stream)
    FastStats.add("body.ns", System.nanoTime() - t0)
    if (r is ParseResult.Success) FastStats.add("body.tokens", (r.remaining.position - stream.position).toLong())
    return r
}

private fun ParseSession.expressionFastImpl(stream: TokenStream): ParseResult<ParsedExpr> {
    if (!FastSwitch.on) return expression(stream)
    val steps = stepsSpent
    val depth = nestDepth
    val guard = inMatchGuard
    val start = stream.position
    var e: ParsedExpr? = null
    var end = start
    try {
        val p = FastExpressionParser(this, stream.buffer)
        e = p.expr(start)
        end = p.pos
        if (FastStats.ON) {
            FastStats.add("fast.exprs", 1)
            FastStats.add("fast.tokens", (end - start).toLong())
        }
    } catch (x: FastBail) {
    } catch (x: Exception) {
        if (FastStats.ON) FastStats.add("bail.exception.${x.javaClass.simpleName}", 1)
    } catch (x: StackOverflowError) {
        if (FastStats.ON) FastStats.add("bail.stackoverflow", 1)
    }
    if (e == null) {
        stepsSpent = steps
        nestDepth = depth
        inMatchGuard = guard
        val r = expression(stream)
        if (FastStats.ON) {
            FastStats.add("slow.exprs", 1)
            if (r is ParseResult.Success) FastStats.add("slow.tokens", (r.remaining.position - start).toLong())
        }
        return r
    }
    if (FAST_VERIFY) {
        val fastSteps = stepsSpent
        stepsSpent = steps
        val slow = try {
            expression(stream)
        } catch (x: Throwable) {
            verifyMismatch(stream, "end $end, the combinators threw $x", e, x)
            throw x
        }
        if (slow !is ParseResult.Success || slow.value != e || slow.remaining.position != end || stepsSpent != fastSteps) {
            verifyMismatch(stream, "end $end vs ${(slow as? ParseResult.Success)?.remaining?.position} steps $fastSteps vs $stepsSpent",
                e, (slow as? ParseResult.Success)?.value ?: slow)
        }
        return slow
    }
    return ParseResult.Success(e, TokenStream(stream.buffer, end))
}

private fun verifyMismatch(stream: TokenStream, what: String, fast: ParsedExpr, slow: Any) {
    FastStats.add("verify.mismatch", 1)
    System.err.println("FAST MISMATCH at ${stream.current()?.line}:${stream.current()?.column} $what\n  fast: $fast\n  slow: $slow")
}
