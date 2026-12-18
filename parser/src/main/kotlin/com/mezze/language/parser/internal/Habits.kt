package com.mezze.language.parser.internal

import com.mezze.language.parsedast.Loc
import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.ParseException
import com.mezze.language.parsedast.diagnostics.FixHint
import com.mezze.language.parser.internal.lib.ParseResult

/*
 * Habits from other languages: code a reader of Python, JavaScript, Java, Kotlin, Rust, Go, C or
 * Haskell writes without thinking, which Mezze spells differently. Each is recognised from the
 * tokens around a syntax error, and said as the habit it is ("Mezze has no `class`") with the
 * Mezze way written out from the user's own names, ready to paste, instead of the parser's
 * generic "expected …, but got …".
 *
 * Nothing here changes what parses: a habit is looked for only where the parser has already
 * failed, and only says why.
 */

/**
 * One habit found in the source: the [message] (a short headline), [hints], the tokens it spans
 * ([first] to [last], inclusive), and, when the Mezze form is known exactly, the [fix]: the text
 * that replaces tokens [fixFirst] to [fixLast].
 */
internal class Habit(
    val message: String,
    val hints: List<String>,
    val first: Token,
    val last: Token = first,
    val fix: String? = null,
    val fixFirst: Token = first,
    val fixLast: Token = last,
    val code: ErrorCode = ErrorCode.P0139_NOT_MEZZE_SYNTAX,
) {
    private fun length(): Int =
        // A lexer error's text is its message, not what was written: it covers one character.
        if (first.type == TokenType.ERROR && first === last) 1
        else if (tokenEndLine(last) == first.line && last.line == first.line) maxOf(1, tokenEndCol(last) - first.column + 1)
        else maxOf(1, first.text.substringBefore('\n').length)

    /**
     * The fix as code: [fix] in place of [fixFirst]..[fixLast], said with the first hint (which
     * writes the Mezze form out: `write \`let x = 1\``), so that hint is not said twice.
     */
    private fun fixHints(file: String?): List<FixHint> = if (fix == null) emptyList() else listOf(
        FixHint.Suggestion(
            Loc(file ?: "<unknown>", fixFirst.line, fixFirst.column, tokenEndLine(fixLast), tokenEndCol(fixLast)),
            fix, hints.firstOrNull() ?: "write it as Mezze does",
        )
    )

    /** The hints the fix does not already say. */
    private fun shownHints(): List<String> = if (fix == null) hints else hints.drop(1)

    fun toException(source: String?, file: String?): ParseException = ParseException(
        message, first.position, first.line, first.column, source, file,
        length = length(), code = code, hints = shownHints(), fixHints = fixHints(file),
    )

    /**
     * Fatal by default: a habit is what was wrong, so no other reading of the code may replace it.
     * A habit said in place of a parser's own guess ([fatal] false) keeps that guess's [depth] (its
     * source offset), so the readings around it rank it as they ranked the guess.
     */
    fun toFailure(file: String?, fatal: Boolean = true, depth: Int? = null): ParseResult.Failure = ParseResult.Failure(
        message, depth ?: first.position, first.line, first.column, isFatal = fatal, code = code, hints = shownHints(),
        length = length(), fixHints = fixHints(file),
    )
}

/** What another language calls a type, as Mezze writes it; null when Mezze's name is the same or unknown. */
private val TYPE_WORDS = mapOf(
    "int" to "Int", "Integer" to "Int", "integer" to "Int", "long" to "Int", "Long" to "Int", "short" to "Int",
    "i8" to "Int", "i16" to "Int", "i32" to "Int", "i64" to "Int", "isize" to "Int", "usize" to "Int",
    "u8" to "Int", "u16" to "Int", "u32" to "Int", "u64" to "Int", "int32" to "Int", "int64" to "Int",
    "string" to "Str", "String" to "Str", "str" to "Str", "&str" to "Str",
    "bool" to "Bool", "boolean" to "Bool", "Boolean" to "Bool",
    "float" to "Float", "double" to "Float", "Double" to "Float", "f32" to "Float", "f64" to "Float",
    "float32" to "Float", "float64" to "Float", "number" to "Float",
    "char" to "Char", "Character" to "Char",
    "void" to "{}", "Unit" to "{}", "None" to "{}",
    "Optional" to "Option",
    "HashMap" to "Map", "dict" to "Map", "Dict" to "Map", "TreeMap" to "SortedMap", "HashSet" to "Set",
)

/** Sequence types of other languages, which Mezze writes `[T]`. */
private val SEQ_WORDS = setOf("Vec", "Array", "ArrayList", "list", "array", "Seq", "seq", "Sequence", "Iterable")

/** Words that only decorate a field or parameter in other languages (`val x: Int`, `pub x: i32`). */
private val MODIFIERS = setOf(
    "val", "var", "let", "const", "pub", "public", "private", "protected", "internal", "readonly", "final",
    "static", "mut", "override", "open", "abstract", "def", "fn", "func", "fun", "function",
)

internal fun mezzeTypeWord(word: String): String = TYPE_WORDS[word] ?: word

/** The tokens of one file and its source, read for habits. */
internal class HabitSource(val tokens: Array<Token>, val source: String) {
    fun isTrivia(i: Int) = tokens[i].type == TokenType.NEWLINE || tokens[i].type == TokenType.COMMENT
    fun isEnd(i: Int) = i >= tokens.size || tokens[i].type == TokenType.EOF

    /** The index of the next token after [i] that is not a newline or comment, or the EOF's. */
    fun next(i: Int): Int {
        var k = i + 1
        while (k < tokens.size && isTrivia(k)) k++
        return minOf(k, tokens.size - 1)
    }

    /** Like [next], but stops at the end of [i]'s line: -1 when nothing follows on it. */
    fun nextOnLine(i: Int): Int {
        val k = i + 1
        if (k >= tokens.size || isEnd(k) || tokens[k].type == TokenType.NEWLINE || tokens[k].type == TokenType.COMMENT) return -1
        return k
    }

    /** The index of the first token on [i]'s line. */
    fun lineStart(i: Int): Int {
        var k = i
        while (k > 0 && tokens[k - 1].type != TokenType.NEWLINE) k--
        return k
    }

    /** The index of the last code token on [i]'s line (before its comment and newline). */
    fun lineEnd(i: Int): Int {
        var k = i
        while (k + 1 < tokens.size && !isEnd(k + 1) && tokens[k + 1].type != TokenType.NEWLINE &&
            tokens[k + 1].type != TokenType.COMMENT) k++
        return k
    }

    /** The index of the token starting at [line]:[col], or -1. */
    fun indexAt(line: Int, col: Int): Int = tokens.indexOfFirst { it.line == line && it.column == col }

    fun isLineStart(i: Int): Boolean = lineStart(i) == i || (lineStart(i) until i).all { tokens[it].type == TokenType.PUB }

    /** The source text of tokens [a] to [b], inclusive. */
    fun text(a: Int, b: Int): String {
        if (b < a) return ""
        val end = tokens[b].position + tokens[b].text.length
        if (end > source.length) return (a..b).filter { !isTrivia(it) }.joinToString(" ") { tokens[it].text }
        return source.substring(tokens[a].position, end)
    }

    /** The index of the closer matching the opener at [open], or -1. */
    fun matching(open: Int): Int {
        val o = tokens[open].type
        val c = when (o) {
            TokenType.LPAREN -> TokenType.RPAREN
            TokenType.LBRACE -> TokenType.RBRACE
            TokenType.LBRACKET -> TokenType.RBRACKET
            TokenType.LT -> TokenType.GT
            else -> return -1
        }
        var depth = 0
        for (k in open until tokens.size) {
            val t = tokens[k].type
            if (t == TokenType.EOF) return -1
            if (t == o) depth++
            else if (t == c) { depth--; if (depth == 0) return k }
        }
        return -1
    }

    /** Tokens [a] until [b] split at their top-level commas, each part as an index range. */
    fun commaParts(a: Int, b: Int): List<IntRange> {
        val parts = ArrayList<IntRange>()
        var depth = 0
        var start = a
        for (k in a until b) {
            when (tokens[k].type) {
                TokenType.LPAREN, TokenType.LBRACE, TokenType.LBRACKET -> depth++
                TokenType.RPAREN, TokenType.RBRACE, TokenType.RBRACKET -> depth--
                TokenType.COMMA -> if (depth == 0) { parts.add(start until k); start = k + 1 }
                else -> {}
            }
        }
        parts.add(start until b)
        return parts.map { r -> trimRange(r) }.filter { !it.isEmpty() }
    }

    private fun trimRange(r: IntRange): IntRange {
        var a = r.first
        var b = r.last
        while (a <= b && (isTrivia(a) || isStray(a))) a++
        while (b >= a && (isTrivia(b) || isStray(b))) b--
        return a..b
    }

    /** A `;` or another character Mezze has no use for: what a line of another language ends with. */
    fun isStray(i: Int) = tokens[i].type == TokenType.ERROR && tokens[i].text == ";"

    fun partText(r: IntRange): String = text(r.first, r.last)

    /** A type written in another language, tokens [a] to [b], as Mezze writes it. */
    fun mezzeType(a: Int, b: Int): String = TypeReader(this, a, b).read() ?: text(a, b)

    /**
     * The parameters of the function `let [name] = { … } ->` declared in this file, in order:
     * the names a call of it passes. Null when the file declares no such function.
     */
    fun paramsOf(name: String): List<String>? {
        for (i in tokens.indices) {
            if (tokens[i].type != TokenType.LET) continue
            val n = next(i)
            if (tokens[n].type != TokenType.IDENTIFIER || tokens[n].text != name) continue
            // The `= {` that starts the lambda, past any annotation.
            var k = n + 1
            while (!isEnd(k) && tokens[k].type != TokenType.ASSIGN && tokens[k].type != TokenType.LET) k++
            if (isEnd(k) || tokens[k].type != TokenType.ASSIGN) continue
            val open = next(k)
            if (tokens[open].type != TokenType.LBRACE) continue
            val close = matching(open)
            if (close < 0 || tokens[next(close)].type != TokenType.ARROW) continue
            return fieldNames(open, close)
        }
        return null
    }

    /**
     * The fields of the variant case or record type [name] declared in this file: `| Name { a: T }`
     * or `type Name = { a: T }`. Null when the file declares neither; empty for a case with none.
     */
    fun fieldsOf(name: String): List<String>? {
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t.type != TokenType.IDENTIFIER || t.text != name) continue
            val before = (i - 1 downTo 0).firstOrNull { !isTrivia(it) }?.let { tokens[it] } ?: continue
            val after = next(i)
            if (before.type == TokenType.PIPE || before.type == TokenType.COMMA) {
                if (!inTypeDeclaration(i)) continue
                if (tokens[after].type != TokenType.LBRACE) return emptyList()
                val close = matching(after)
                return if (close < 0) null else fieldNames(after, close)
            }
            if (before.type == TokenType.TYPE && tokens[after].type == TokenType.ASSIGN) {
                val open = next(after)
                if (tokens[open].type != TokenType.LBRACE) continue
                val close = matching(open)
                return if (close < 0) null else fieldNames(open, close)
            }
        }
        return null
    }

    /** Whether the token at [i] is in a `type` (or `newtype`) declaration. */
    private fun inTypeDeclaration(i: Int): Boolean {
        var k = i
        while (k > 0) {
            k--
            val t = tokens[k]
            if (t.column == 1 && t.type != TokenType.NEWLINE && t.type != TokenType.COMMENT) {
                return t.type == TokenType.TYPE || t.type == TokenType.NEWTYPE ||
                    (t.type == TokenType.PUB && tokens[next(k)].type.let { it == TokenType.TYPE || it == TokenType.NEWTYPE })
            }
        }
        return false
    }

    /** The names at the top level of the braces [open] to [close]: `{ a, b: Int, c = 1 }` → a, b, c. */
    private fun fieldNames(open: Int, close: Int): List<String> = commaParts(open + 1, close).mapNotNull { r ->
        tokens[r.first].takeIf { it.type == TokenType.IDENTIFIER }?.text
    }
}

/** Reads a type of another language (`List<Int>`, `int[]`, `Vec<String>`, `&str`) as Mezze writes it. */
private class TypeReader(val src: HabitSource, var at: Int, val end: Int) {
    val t = src.tokens

    fun read(): String? {
        val r = type() ?: return null
        return if (at > end) r else null
    }

    private fun atomic(s: String) = if (' ' in s && !s.startsWith("[") && !s.startsWith("{")) "($s)" else s

    private fun type(): String? {
        if (at > end) return null
        val tok = t[at]
        var base: String = when {
            tok.type == TokenType.LBRACKET -> {
                at++
                val inner = type() ?: return null
                if (at > end || t[at].type != TokenType.RBRACKET) return null
                at++
                "[$inner]"
            }
            tok.type == TokenType.IDENTIFIER -> {
                at++
                val name = tok.text
                val args = ArrayList<String>()
                // `List<Int>`, `Map<K, V>`; Python's `list[int]`.
                val opener = if (at <= end) t[at].type else null
                if (opener == TokenType.LT || (opener == TokenType.LBRACKET && at + 1 <= end && t[at + 1].type != TokenType.RBRACKET)) {
                    val close = if (opener == TokenType.LT) TokenType.GT else TokenType.RBRACKET
                    at++
                    while (true) {
                        args.add(type() ?: return null)
                        if (at > end) return null
                        if (t[at].type == TokenType.COMMA) { at++; continue }
                        if (t[at].type == close) { at++; break }
                        return null
                    }
                }
                when {
                    name in SEQ_WORDS && args.size == 1 -> "[${args[0]}]"
                    args.isEmpty() -> mezzeTypeWord(name)
                    else -> (listOf(mezzeTypeWord(name)) + args.map(::atomic)).joinToString(" ")
                }
            }
            else -> return null
        }
        // `int[]`, `int[][]`.
        while (at + 1 <= end && t[at].type == TokenType.LBRACKET && t[at + 1].type == TokenType.RBRACKET) {
            at += 2
            base = "[$base]"
        }
        return base
    }
}

/** A parameter of another language's function header: its name, and its type when one is written. */
private data class Param(val name: String, val type: String?)

/**
 * The parameters between the parentheses [open] and [close] of a function header, in any of the
 * usual spellings: `a`, `a: int`, `int a`, `a int`, `val a: Int`, `a = 1`. `self`/`this` are dropped.
 */
private fun HabitSource.params(open: Int, close: Int): List<Param>? {
    val out = ArrayList<Param>()
    for (r in commaParts(open + 1, close)) out.add(param(r) ?: return null)
    return out.filter { it.name != "self" }
}

private fun HabitSource.param(r: IntRange): Param? {
    var idx = r.toList().filter { tokens[it].type != TokenType.ERROR || tokens[it].text == "&" }
    // Strip modifiers and defaults.
    while (idx.isNotEmpty() && tokens[idx[0]].text in MODIFIERS) idx = idx.drop(1)
    val eq = idx.indexOfFirst { tokens[it].type == TokenType.ASSIGN }
    if (eq >= 0) idx = idx.take(eq)
    if (idx.isEmpty()) return null
    val first = tokens[idx[0]]
    return if (first.text == "self" || first.text == "this" || (first.text == "&" && idx.size > 1 && tokens[idx[1]].text == "self")) {
        Param("self", null)
    } else {
        val colon = idx.indexOfFirst { tokens[it].type == TokenType.COLON }
        when {
            colon == 1 && first.type == TokenType.IDENTIFIER ->
                Param(first.text, if (idx.size > 2) mezzeType(idx[2], idx.last()) else null)
            idx.size == 1 && first.type == TokenType.IDENTIFIER -> Param(first.text, null)
            // `int a` (C, Java) or `a int` (Go): the type is the word another language calls a type.
            idx.size >= 2 && tokens[idx.last()].type == TokenType.IDENTIFIER && first.type == TokenType.IDENTIFIER ->
                if (TYPE_WORDS.containsKey(tokens[idx.last()].text) && !TYPE_WORDS.containsKey(first.text) && idx.size == 2)
                    Param(first.text, mezzeTypeWord(tokens[idx.last()].text))
                else Param(tokens[idx.last()].text, mezzeType(idx[0], idx[idx.size - 2]))
            else -> return null
        }
    }
}

/** `{ a, b }`, or `{ a: Int, b: Int }` when every parameter has a type (Mezze takes all or none). */
private fun paramRecord(params: List<Param>): String = when {
    params.isEmpty() -> "{}"
    params.all { it.type != null } -> params.joinToString(", ", "{ ", " }") { "${it.name}: ${it.type}" }
    else -> params.joinToString(", ", "{ ", " }") { it.name }
}

/** What can follow another language's keyword (`while x`, `throw new E()`), and never a name that is a value. */
private val STATEMENT_OPERAND = setOf(
    TokenType.IDENTIFIER, TokenType.LPAREN, TokenType.BOOLEAN, TokenType.INTEGER, TokenType.FLOAT, TokenType.STRING,
)

/**
 * Whether the line from [i] reads as an import: `import a.b.c`, `import { a } from "x"`,
 * `require "x"` — not a call of something named `import` (`import { x = 1 }`).
 */
private fun HabitSource.looksLikeImport(i: Int): Boolean {
    val end = lineEnd(i)
    if ((i..end).any { tokens[it].text == "from" }) return true
    return (i + 1..end).all {
        val ty = tokens[it].type
        ty == TokenType.IDENTIFIER || ty == TokenType.DOT || ty == TokenType.STAR || ty == TokenType.STRING ||
            ty == TokenType.COMMA || isStray(it)
    }
}

private fun word(t: Token) = t.type == TokenType.IDENTIFIER || t.type == TokenType.FOR

/**
 * The habit of the statement whose first token is at [i] (`class Point {`, `for x in xs`,
 * `import x from "y"`, `var x = 1`…), or null when that line is not another language's statement.
 */
internal fun HabitSource.statementHabit(i: Int): Habit? {
    val t = tokens[i]
    if (!word(t) && t.type != TokenType.LET) return null
    val n = next(i)
    val nt = tokens[n]
    return when {
        t.type == TokenType.LET && nt.type == TokenType.IDENTIFIER && nt.text == "mut" && nt.line == t.line ->
            letMut(i, n)
        t.type == TokenType.LET && nt.type == TokenType.IDENTIFIER && nt.line == t.line -> letFunction(i, n)
        t.type == TokenType.LET -> null
        t.text in setOf("class", "struct", "record", "object") && nt.type == TokenType.IDENTIFIER && nt.line == t.line ->
            recordClass(i, n)
        t.text == "data" && nt.text == "class" -> tokens[next(n)].takeIf { it.type == TokenType.IDENTIFIER }?.let { recordClass(n, next(n)) }
        t.text == "enum" && nt.type == TokenType.IDENTIFIER && nt.line == t.line -> enumType(i, n)
        t.text in setOf("interface", "trait", "protocol") && nt.type == TokenType.IDENTIFIER && nt.line == t.line -> interfaceType(i, n)
        t.text in setOf("function", "func", "fun", "fn", "def", "sub", "proc") && nt.type == TokenType.IDENTIFIER && nt.line == t.line ->
            functionDecl(i, n)
        t.text in setOf("var", "val", "const", "mut", "auto", "my") && nt.type == TokenType.IDENTIFIER && nt.line == t.line ->
            varDecl(i, n)
        t.text == "while" && nt.line == t.line && nt.type in STATEMENT_OPERAND -> whileLoop(i)
        (t.type == TokenType.FOR || t.text == "foreach") && nt.line == t.line &&
            (nt.type == TokenType.LPAREN || (i..lineEnd(i)).any { tokens[it].type == TokenType.IN || tokens[it].text == "of" || tokens[it].text == "range" }) ->
            forLoop(i)
        t.text == "try" && (nt.type == TokenType.LBRACE || nt.type == TokenType.COLON) && hasCatch(n) -> tryCatch(i)
        t.text in setOf("import", "require") && nt.line == t.line && looksLikeImport(i) -> importStatement(i)
        t.text == "from" && nt.type == TokenType.IDENTIFIER && nt.line == t.line &&
            (i..lineEnd(i)).any { tokens[it].text == "import" } -> importStatement(i)
        else -> null
    }
}

/**
 * A habit in the middle of a line, among tokens [from] to [to]: `throw x`, `new Point(…)`,
 * `f"…{x}"`. Null when there is none.
 */
internal fun HabitSource.inlineHabit(from: Int, to: Int): Habit? {
    for (k in from..minOf(to, tokens.size - 1)) {
        val t = tokens[k]
        if (t.type != TokenType.IDENTIFIER) continue
        val n = nextOnLine(k)
        if (n < 0) continue
        val nt = tokens[n]
        when {
            (t.text == "throw" || t.text == "raise") && nt.type in STATEMENT_OPERAND && nt.type != TokenType.LPAREN -> return throwStatement(k, n)
            t.text == "new" && nt.type == TokenType.IDENTIFIER && nt.text.first().isUpperCase() -> return newObject(k, n)
            t.text in setOf("f", "F", "s") && nt.type == TokenType.STRING && nt.line == t.line &&
                nt.column == t.column + t.text.length -> return fString(k, n)
        }
    }
    return null
}

/** A habit at the statement starting at [lineFirst], or in the line from there to [upTo]. */
internal fun HabitSource.habitAt(lineFirst: Int, upTo: Int): Habit? =
    statementHabit(lineFirst) ?: inlineHabit(lineFirst, upTo)

private fun HabitSource.letMut(let: Int, mut: Int): Habit {
    val name = next(mut)
    val end = lineEnd(mut)
    val rest = if (tokens[name].type == TokenType.IDENTIFIER) text(name, end).trimEnd(';', ' ') else "x = …"
    return Habit(
        "`let` bindings never change, so Mezze has no `let mut`",
        listOf(
            "write `let $rest`",
            "for a changed value, bind a new name: `let ${tokens[name].text}2 = …`",
        ),
        tokens[let], tokens[mut], fix = "let", fixFirst = tokens[let], fixLast = tokens[mut],
    )
}

/** `let add a b = a + b` (Haskell, OCaml) or `let add(a, b) = a + b`: a function's parameters before its `=`. */
private fun HabitSource.letFunction(let: Int, name: Int): Habit? {
    val end = lineEnd(let)
    val assign = (name..end).firstOrNull { tokens[it].type == TokenType.ASSIGN } ?: return null
    if (assign == name + 1) return null
    val params: List<String> = when {
        tokens[name + 1].type == TokenType.LPAREN && matching(name + 1) == assign - 1 ->
            params(name + 1, assign - 1)?.let { ps -> ps.map { p -> if (p.type != null && ps.all { it.type != null }) "${p.name}: ${p.type}" else p.name } }
                ?: return null
        (name + 1 until assign).all { tokens[it].type == TokenType.IDENTIFIER } -> (name + 1 until assign).map { tokens[it].text }
        else -> return null
    }
    val body = if (assign < end) text(assign + 1, end) else "…"
    val lambda = "let ${tokens[name].text} = ${if (params.isEmpty()) "{}" else params.joinToString(", ", "{ ", " }")} -> $body"
    return Habit(
        "A function's parameters go after the `=`, in a lambda",
        listOf("write `$lambda`"),
        tokens[name + 1], tokens[assign - 1],
        fix = lambda, fixFirst = tokens[let], fixLast = tokens[end],
    )
}

private fun HabitSource.varDecl(kw: Int, name: Int): Habit? {
    val end = lineEnd(kw)
    // `var x = 1`, `const x: int = 1`, `val x: Int = 1`; something else is not a binding.
    val assign = (name..end).firstOrNull { tokens[it].type == TokenType.ASSIGN } ?: return null
    if (assign != name + 1 && tokens[name + 1].type != TokenType.COLON) return null
    val annotation = if (assign > name + 2) ": " + mezzeType(name + 2, assign - 1) else ""
    var valueEnd = end
    while (valueEnd > assign && isStray(valueEnd)) valueEnd--
    val value = if (valueEnd > assign) text(assign + 1, valueEnd) else "…"
    val k = tokens[kw].text
    return Habit(
        "Mezze has no `$k`: a name is bound with `let`, and never changes",
        listOf(
            "write `let ${tokens[name].text}$annotation = $value`",
            "for a changed value, bind a new name: `let ${tokens[name].text}2 = …`",
        ),
        tokens[kw], fix = "let",
    )
}

/** The fields of a class or struct body starting at [after] (the token after its name), as `x: Int` pairs. */
private fun HabitSource.classFields(after: Int, kw: Int): Pair<List<String>, Int>? {
    val fields = ArrayList<String>()
    var a = after
    // Kotlin/Scala's primary constructor: `class P(val x: Int, val y: Int)`.
    if (tokens[a].type == TokenType.LPAREN) {
        val close = matching(a)
        if (close < 0) return null
        if ((a until close).any { tokens[it].type == TokenType.COLON }) {
            params(a, close)?.forEach { p -> fields.add("${p.name}: ${p.type ?: "…"}") }
        }
        a = next(close)
    }
    val bodyEnd: Int
    if (tokens[a].type == TokenType.LBRACE) {
        val close = matching(a)
        if (close < 0) return if (fields.isEmpty()) null else fields to a
        bodyEnd = close
        // A member per line, or per comma/semicolon: `x: Int`, `int x;`, `pub x: i32,`, `var x: Int`.
        var k = a + 1
        while (k < close) {
            if (isTrivia(k) || isStray(k) || tokens[k].type == TokenType.COMMA) { k++; continue }
            var e = k
            var depth = 0
            while (e < close) {
                val ty = tokens[e].type
                if (ty == TokenType.LPAREN || ty == TokenType.LBRACE || ty == TokenType.LBRACKET) depth++
                if (ty == TokenType.RPAREN || ty == TokenType.RBRACE || ty == TokenType.RBRACKET) depth--
                if (depth == 0 && (ty == TokenType.NEWLINE || ty == TokenType.COMMA || isStray(e))) break
                e++
            }
            field(k, e - 1)?.let { fields.add(it) } ?: return fields.takeIf { it.isNotEmpty() }?.let { it to -1 }
            k = e
        }
    } else if (tokens[a].type == TokenType.COLON) {
        // Python: `class P:` and the fields indented below it.
        val col = tokens[kw].column
        var k = next(a)
        bodyEnd = -1
        while (!isEnd(k) && tokens[k].column > col) {
            val e = lineEnd(k)
            field(k, e)?.let { fields.add(it) }
            k = next(e)
        }
        return fields to bodyEnd
    } else bodyEnd = a - 1
    return fields to bodyEnd
}

/** One field declaration, tokens [a] to [b]: `x: Int` → "x: Int"; null when it is not a plain field. */
private fun HabitSource.field(a0: Int, b: Int): String? {
    var a = a0
    while (a <= b && tokens[a].text in MODIFIERS) a++
    if (a > b) return null
    if (a + 1 <= b && tokens[a].type == TokenType.IDENTIFIER && tokens[a + 1].type == TokenType.COLON && a + 2 <= b) {
        val eq = (a + 2..b).firstOrNull { tokens[it].type == TokenType.ASSIGN } ?: (b + 1)
        return "${tokens[a].text}: ${mezzeType(a + 2, eq - 1)}"
    }
    // C, Java, Go: `int x`, `x int`.
    if (b == a + 1 && tokens[a].type == TokenType.IDENTIFIER && tokens[b].type == TokenType.IDENTIFIER) {
        return if (TYPE_WORDS.containsKey(tokens[b].text) && !TYPE_WORDS.containsKey(tokens[a].text)) "${tokens[a].text}: ${mezzeTypeWord(tokens[b].text)}"
        else "${tokens[b].text}: ${mezzeTypeWord(tokens[a].text)}"
    }
    return null
}

private fun HabitSource.recordClass(kw: Int, name: Int): Habit {
    val k = if (tokens[kw].text == "class" && kw > 0 && tokens[kw - 1].text == "data") "data class" else tokens[kw].text
    val typeName = tokens[name].text
    val read = classFields(next(name), kw)
    val fields = read?.first.orEmpty()
    val body = if (fields.isEmpty()) "{ name: Type }" else fields.joinToString(", ", "{ ", " }")
    val decl = "type $typeName = $body"
    val fixEnd = read?.second ?: -1
    return Habit(
        "Mezze has no `$k`: a record type is declared with `type`",
        listOfNotNull(
            "write `$decl`",
            if (fields.isEmpty()) null
            else "a value of it is a record: `${fields.joinToString(", ", "{ ", " }") { it.substringBefore(':') + " = …" }}`",
            "functions on it take it as a field: `let describe = { p: $typeName } -> …`",
        ),
        tokens[if (k == "data class") kw - 1 else kw], tokens[name],
        fix = if (fields.isNotEmpty() && fixEnd > name) decl else null,
        fixFirst = tokens[if (k == "data class") kw - 1 else kw],
        fixLast = tokens[maxOf(fixEnd, name)],
    )
}

private fun HabitSource.enumType(kw: Int, name: Int): Habit {
    val typeName = tokens[name].text
    val open = next(name)
    val cases = ArrayList<String>()
    var payload = false
    var close = -1
    if (tokens[open].type == TokenType.LBRACE) {
        close = matching(open)
        if (close > 0) {
            var k = open + 1
            var expectCase = true
            while (k < close) {
                val t = tokens[k]
                when {
                    isTrivia(k) || isStray(k) || t.type == TokenType.COMMA -> expectCase = true
                    t.text == "case" -> expectCase = true
                    expectCase && t.type == TokenType.IDENTIFIER -> {
                        val name0 = t.text.lowercase().split('_').joinToString("") { s -> s.replaceFirstChar { it.uppercase() } }
                        val after = k + 1
                        if (after < close && (tokens[after].type == TokenType.LPAREN || tokens[after].type == TokenType.LBRACE)) {
                            payload = true
                            val c = matching(after)
                            val fields = if (tokens[after].type == TokenType.LBRACE && c > 0)
                                commaParts(after + 1, c).mapNotNull { r -> field(r.first, r.last) } else emptyList()
                            cases.add(if (fields.isEmpty()) "$name0 { … }" else "$name0 ${fields.joinToString(", ", "{ ", " }")}")
                            k = if (c > 0) c else k
                        } else cases.add(if (t.text.all { it.isUpperCase() || it == '_' || it.isDigit() }) name0 else t.text.replaceFirstChar { it.uppercase() })
                        expectCase = false
                    }
                    else -> expectCase = false
                }
                k++
            }
        }
    }
    val decl = "type $typeName = | ${if (cases.isEmpty()) "First, Second" else cases.joinToString(", ")} |"
    return Habit(
        "Mezze has no `enum`: a variant type is declared with `type`",
        listOfNotNull(
            "write `$decl`",
            if (payload) "a case carries named fields: `Circle { r: Float }`" else null,
        ),
        tokens[kw], tokens[name],
        fix = if (cases.isNotEmpty() && cases.none { "…" in it } && close > 0) decl else null,
        fixLast = tokens[maxOf(close, name)],
    )
}

private fun HabitSource.interfaceType(kw: Int, name: Int): Habit {
    val typeName = tokens[name].text
    val ops = ArrayList<String>()
    val open = (name..minOf(name + 6, tokens.size - 1)).firstOrNull { tokens[it].type == TokenType.LBRACE || tokens[it].type == TokenType.COLON }
    if (open != null) {
        val close = if (tokens[open].type == TokenType.LBRACE) matching(open) else tokens.size - 1
        var k = next(open)
        while (k in 0 until close && !isEnd(k)) {
            if (tokens[open].type == TokenType.COLON && tokens[k].column <= tokens[kw].column) break
            var m = k
            while (m < close && tokens[m].text in MODIFIERS) m++
            if (tokens[m].type == TokenType.IDENTIFIER && tokens.getOrNull(m + 1)?.type == TokenType.LPAREN) {
                val pc = matching(m + 1)
                if (pc > 0) {
                    val ps = params(m + 1, pc).orEmpty()
                    val e = lineEnd(pc)
                    var r = pc + 1
                    if (r <= e && (tokens[r].type == TokenType.COLON || tokens[r].type == TokenType.ARROW)) r++
                    var re = e
                    while (re >= r && (isStray(re) || tokens[re].type == TokenType.LBRACE || tokens[re].type == TokenType.COLON)) re--
                    val ret = if (r <= re) mezzeType(r, re) else "{}"
                    val fields = (listOf("it: 'a") + ps.map { "${it.name}: ${it.type ?: "…"}" }).joinToString(", ", "{ ", " }")
                    ops.add("${tokens[m].text}: $fields -> $ret")
                }
            }
            k = next(lineEnd(k))
        }
    }
    val body = if (ops.isEmpty()) "{ describe: { it: 'a } -> Str }" else ops.joinToString(", ", "{ ", " }")
    return Habit(
        "Mezze has no `${tokens[kw].text}`: shared behaviour is an `ability`",
        listOf(
            "write `ability $typeName for 'a where $body`",
            "a type takes it on with `impl $typeName for Point where { … }`",
        ),
        tokens[kw], tokens[name],
    )
}

private fun HabitSource.functionDecl(kw: Int, name: Int): Habit {
    val fname = tokens[name].text
    val open = next(name)
    var ps: List<Param>? = null
    var bodyText: String? = null
    if (tokens[open].type == TokenType.LPAREN) {
        val close = matching(open)
        if (close > 0) {
            ps = params(open, close)
            bodyText = singleReturn(close)
        }
    }
    val params = ps?.let { paramRecord(it) } ?: "{ x }"
    val lambda = "let $fname = $params -> ${bodyText ?: "…"}"
    val call = ps?.takeIf { it.isNotEmpty() }?.joinToString(", ", "$fname { ", " }") { "${it.name} = …" } ?: "$fname { x = … }"
    return Habit(
        "Mezze has no `${tokens[kw].text}` keyword: a function is a lambda bound with `let`",
        listOf("write `$lambda`; call it with named arguments: `$call`"),
        tokens[kw],
    )
}

/**
 * The one expression the body after a function header (ending at [headerEnd]) returns, when the
 * body is just that: `{ return a + b }`, `:` and an indented `return a + b`, `= a + b`.
 */
private fun HabitSource.singleReturn(headerEnd: Int): String? {
    var k = next(headerEnd)
    // A return type: `-> Int`, `: int`.
    if (tokens[k].type == TokenType.ARROW || (tokens[k].type == TokenType.COLON && tokens[next(k)].line == tokens[k].line &&
            tokens[next(k)].type == TokenType.IDENTIFIER && tokens[next(next(k))].let { it.type == TokenType.LBRACE || it.type == TokenType.COLON })) {
        while (!isEnd(k) && tokens[k].type != TokenType.LBRACE && !(tokens[k].type == TokenType.COLON && k != next(headerEnd))) {
            if (tokens[k].type == TokenType.NEWLINE) return null
            k++
        }
    }
    val opener = tokens[k]
    val first = next(k)
    if (isEnd(first)) return null
    val stmtStart = if (tokens[first].text == "return") nextOnLine(first) else first
    if (stmtStart < 0) return null
    var e = lineEnd(stmtStart)
    while (e > stmtStart && (isStray(e) || tokens[e].type == TokenType.RBRACE && opener.type == TokenType.LBRACE && matching(k) == e)) e--
    val after = next(lineEnd(stmtStart))
    val single = when (opener.type) {
        TokenType.LBRACE -> matching(k).let { c -> c == after || c in stmtStart..lineEnd(stmtStart) }
        TokenType.COLON -> isEnd(after) || tokens[after].column <= tokens[lineStart(k)].column
        TokenType.ASSIGN -> true
        else -> false
    }
    if (!single || e < stmtStart) return null
    return text(stmtStart, e)
}

private fun HabitSource.whileLoop(kw: Int): Habit {
    val end = lineEnd(kw)
    var condEnd = end
    while (condEnd > kw && (tokens[condEnd].type == TokenType.DO || tokens[condEnd].type == TokenType.LBRACE ||
            tokens[condEnd].type == TokenType.COLON || isStray(condEnd))) condEnd--
    var condStart = kw + 1
    if (tokens[condStart].type == TokenType.LPAREN && matching(condStart) == condEnd) { condStart++; condEnd-- }
    val cond = if (condStart <= condEnd) text(condStart, condEnd) else null
    val v = (condStart..condEnd).firstOrNull { tokens[it].type == TokenType.IDENTIFIER }?.let { tokens[it].text }
    val example = if (cond != null && v != null)
        "let go = { $v } -> if $cond then go { $v = $v + 1 } else {}"
    else "let go = { i } -> if i < 3 then go { i = i + 1 } else {}"
    return Habit(
        "Mezze has no `${tokens[kw].text}` loop: repeat with a function that calls itself",
        listOf(
            "e.g. `$example`, doing the work in the `then` branch",
            "to do something for each item of a list: `xs.for_each { f = { x } -> … }`",
        ),
        tokens[kw],
    )
}

private fun HabitSource.forLoop(kw: Int): Habit {
    val end = lineEnd(kw)
    var a = kw + 1
    var b = end
    while (b > a && (tokens[b].type == TokenType.DO || tokens[b].type == TokenType.LBRACE || tokens[b].type == TokenType.COLON || isStray(b))) b--
    if (tokens[a].type == TokenType.LPAREN && matching(a) == b) { a++; b-- }
    val body = loopBody(end)
    // `for_each` hands its callback the item as the field `x`, and a lambda's parameters are that record's field names —
    // so the loop's own variable is renamed to `x` in the body, not kept as the parameter (`{ i } -> …` would not check).
    fun f(v: String) = "{ f = { x } -> ${body?.let { if (v == "x") it else Regex("\\b${Regex.escape(v)}\\b").replace(it, "x") } ?: "…"} }"
    val inAt = (a..b).firstOrNull { tokens[it].type == TokenType.IN || tokens[it].text == "of" || tokens[it].text == "range" }
    val semicolons = (a..b).filter { isStray(it) }
    val suggestion: String? = when {
        inAt != null -> {
            // `for x in xs`, `for (x of xs)`, `for _, x := range xs`.
            val v = (a until inAt).lastOrNull { tokens[it].type == TokenType.IDENTIFIER && tokens[it].text != "range" }?.let { tokens[it].text }
            val collStart = if (tokens[inAt].text == "range") inAt + 1 else inAt + 1
            if (v == null || collStart > b) null else {
                val coll = rangeCall(collStart, b) ?: text(collStart, b).let { if (' ' in it && !it.startsWith("[")) "($it)" else it }
                "$coll.for_each ${f(v)}"
            }
        }
        semicolons.size == 2 -> {
            // `for (int i = 0; i < 10; i++)`.
            val init = a until semicolons[0]
            val v = init.lastOrNull { tokens[it].type == TokenType.IDENTIFIER && (it + 1 < tokens.size && tokens[it + 1].type == TokenType.ASSIGN) }
            val start = init.firstOrNull { tokens[it].type == TokenType.ASSIGN }?.let { eq -> if (eq + 1 < semicolons[0]) text(eq + 1, semicolons[0] - 1) else null }
            val lt = (semicolons[0] + 1 until semicolons[1]).firstOrNull { tokens[it].type == TokenType.LT || tokens[it].type == TokenType.LTE }
            val bound = lt?.let { if (it + 1 < semicolons[1]) text(it + 1, semicolons[1] - 1) else null }
            if (v == null || start == null || bound == null) null else {
                val endValue = if (tokens[lt].type == TokenType.LTE) "$bound + 1" else bound
                "seq::range { start = $start, end = $endValue }.for_each ${f(tokens[v].text)}"
            }
        }
        else -> null
    }
    return Habit(
        "Mezze has no `for` loop: call `for_each` on the list (or `fold` it)",
        listOfNotNull(
            "write `${suggestion ?: "xs.for_each { f = { x } -> … }"}`",
            if (suggestion != null && suggestion.startsWith("seq::")) "`seq::range` needs `use std::collections::seq`" else null,
            "to build a value from every item, `xs.fold { init = 0, f = { acc, x } -> acc + x }`",
        ),
        tokens[kw],
    )
}

/** `range(0, 10)`, `0..10`, `0 until 10` in tokens [a] to [b], as Mezze's `seq::range` call. */
private fun HabitSource.rangeCall(a: Int, b: Int): String? {
    if (tokens[a].text == "range" && a + 1 <= b && tokens[a + 1].type == TokenType.LPAREN && matching(a + 1) == b) {
        val parts = commaParts(a + 2, b)
        return when (parts.size) {
            1 -> "seq::range { start = 0, end = ${partText(parts[0])} }"
            2 -> "seq::range { start = ${partText(parts[0])}, end = ${partText(parts[1])} }"
            else -> null
        }
    }
    val until = (a..b).firstOrNull { tokens[it].text == "until" || tokens[it].type == TokenType.ELLIPSIS ||
        (tokens[it].type == TokenType.DOT && it + 1 <= b && tokens[it + 1].type == TokenType.DOT) }
    if (until != null && until > a) {
        val after = if (tokens[until].type == TokenType.DOT) until + 2 else until + 1
        if (after > b) return null
        return "seq::range { start = ${text(a, until - 1)}, end = ${text(after, b)} }"
    }
    return null
}

/** The body of a loop whose header line ends at [headerEnd], when it is one line: its text. */
private fun HabitSource.loopBody(headerEnd: Int): String? {
    val first = next(headerEnd)
    if (isEnd(first) || tokens[first].line == tokens[headerEnd].line) return null
    val header = tokens[lineStart(headerEnd)]
    if (tokens[first].column <= header.column) return null
    var e = lineEnd(first)
    while (e > first && isStray(e)) e--
    val after = next(lineEnd(first))
    val ends = isEnd(after) || tokens[after].column <= header.column ||
        (tokens[after].type == TokenType.RBRACE && tokens[after].column <= header.column + 1)
    return if (ends) text(first, e) else null
}

private fun HabitSource.hasCatch(open: Int): Boolean {
    var k = open
    var lines = 0
    while (!isEnd(k) && lines < 200) {
        val t = tokens[k]
        if (t.type == TokenType.IDENTIFIER && t.text in setOf("catch", "except", "rescue", "finally")) return true
        if (t.type == TokenType.NEWLINE) lines++
        k++
    }
    return false
}

private fun HabitSource.tryCatch(kw: Int): Habit = Habit(
    "Mezze has no `try`/`catch`: a failure is a `Result` value you `match`",
    listOf(
        "match on what the call returns: `match f {} is`, with arms `Ok { val } -> …` and `Err { error } -> …`",
        "a thrown `Exception` (`std::effects::exception`) is caught by running the code under `perform ExceptionToResult in …`",
    ),
    tokens[kw],
)

private fun HabitSource.throwStatement(kw: Int, n: Int): Habit {
    // `throw new Error("neg")`, `raise ValueError("neg")`, `throw "neg"`.
    var a = n
    if (tokens[a].text == "new") a = nextOnLine(a).takeIf { it >= 0 } ?: a
    var arg: String? = null
    if (tokens[a].type == TokenType.IDENTIFIER && tokens.getOrNull(a + 1)?.type == TokenType.LPAREN) {
        val close = matching(a + 1)
        if (close > a + 2) arg = text(a + 2, close - 1)
    }
    if (arg == null) {
        var e = a
        // Up to the end of the expression: the line, or an `else` after it.
        while (nextOnLine(e) >= 0 && tokens[nextOnLine(e)].type != TokenType.ELSE && !isStray(nextOnLine(e))) e = nextOnLine(e)
        arg = text(a, e)
    }
    return Habit(
        "Mezze has no `${tokens[kw].text}` statement: return an `Err`, or call `throw { error }`",
        listOf(
            "where the function returns a `Result`, write `Err { error = $arg }`",
            "or `throw { error = $arg }` (`use std::effects::exception::throw`), run under `perform ExceptionToResult in …`",
        ),
        tokens[kw],
    )
}

private fun HabitSource.newObject(kw: Int, name: Int): Habit {
    val typeName = tokens[name].text
    val after = name + 1
    val fields = fieldsOf(typeName)
    val record = fields != null && tokens.indices.any { i ->
        tokens[i].type == TokenType.TYPE && tokens[next(i)].text == typeName && tokens[next(next(i))].type == TokenType.ASSIGN &&
            tokens[next(next(next(i)))].type == TokenType.LBRACE
    }
    var last = name
    val value: String = when (tokens.getOrNull(after)?.type) {
        TokenType.LBRACE -> {
            val close = matching(after)
            last = if (close > 0) close else name
            val braces = if (close > 0) text(after, close) else "{ … }"
            if (record) braces else "$typeName $braces"
        }
        TokenType.LPAREN -> {
            val close = matching(after)
            last = if (close > 0) close else name
            val args = if (close > 0) commaParts(after + 1, close).map { partText(it) } else emptyList()
            val named = namedArgs(args, fields)
            if (record) named else "$typeName $named"
        }
        else -> typeName
    }
    return Habit(
        "Mezze has no `new`: a value is written as it is",
        listOf("write `$value`"),
        tokens[kw], tokens[name],
        fix = if ("<" in value) null else value, fixLast = tokens[last],
    )
}

/** `{ a = 1, b = 2 }` for the arguments [args], named by [names] where known, else `<name>`. */
internal fun namedArgs(args: List<String>, names: List<String>?): String = when {
    args.isEmpty() -> "{}"
    names != null && names.size == args.size ->
        args.zip(names).joinToString(", ", "{ ", " }") { (a, n) -> if (a == n) n else "$n = $a" }
    else -> args.joinToString(", ", "{ ", " }") { "<name> = $it" }
}

private fun HabitSource.fString(prefix: Int, str: Int): Habit {
    val raw = tokens[str].text
    // `{name}` → `$(name)`; `{{` and `}}` are literal braces in an f-string.
    val sb = StringBuilder()
    var k = 0
    while (k < raw.length) {
        val c = raw[k]
        when {
            c == '{' && k + 1 < raw.length && raw[k + 1] == '{' -> { sb.append('{'); k += 2 }
            c == '}' && k + 1 < raw.length && raw[k + 1] == '}' -> { sb.append('}'); k += 2 }
            c == '{' -> {
                val close = raw.indexOf('}', k)
                if (close < 0) { sb.append(raw.substring(k)); k = raw.length } else {
                    sb.append("$(").append(raw.substring(k + 1, close).substringBefore(':').substringBefore('!')).append(')')
                    k = close + 1
                }
            }
            else -> { sb.append(c); k++ }
        }
    }
    val fixed = sb.toString().let { if (it.startsWith("'") && it.endsWith("'")) "\"" + it.substring(1, it.length - 1) + "\"" else it }
    return Habit(
        "Mezze has no `${tokens[prefix].text}\"…\"` strings: any string interpolates with `$( … )`",
        listOf("write `$fixed`"),
        tokens[prefix], tokens[str], fix = fixed,
    )
}

/** `use` for an `import` (or `from … import`, `require`) line starting at [kw]. */
private fun HabitSource.importStatement(kw: Int): Habit {
    val end = lineEnd(kw)
    fun path(s: String): String = s.trim().removeSurrounding("\"").removeSurrounding("'")
        .removePrefix("./").replace("../", "").removeSuffix(".mz").removeSuffix(".js").removeSuffix(".ts")
        .replace("/", "::").replace(".", "::")
    val tokensOnLine = (kw..end).toList()
    var module: String? = null
    var names: List<String> = emptyList()
    when (tokens[kw].text) {
        "from" -> {
            val imp = tokensOnLine.first { tokens[it].text == "import" }
            module = path(text(kw + 1, imp - 1))
            names = commaParts(imp + 1, end + 1).map { partText(it).substringBefore(" as ") }.filter { it != "*" }
        }
        else -> {
            val from = tokensOnLine.firstOrNull { tokens[it].text == "from" }
            if (from != null) {
                // JavaScript: `import { a, b } from "x/y"`, `import a from "x"`, `import * as m from "x"`.
                module = path(text(from + 1, end))
                val spec = kw + 1 until from
                names = if (tokens[kw + 1].type == TokenType.LBRACE) {
                    val close = matching(kw + 1)
                    if (close in spec) commaParts(kw + 2, close).map { partText(it).substringBefore(" as ") } else emptyList()
                } else spec.filter { tokens[it].type == TokenType.IDENTIFIER && tokens[it].text != "as" }
                    .map { tokens[it].text }.take(1).filter { tokens[kw + 1].type != TokenType.STAR }
            } else {
                // `import x.y.z`, `import x.y.Name`, `require "x"`, `import x.y.*`.
                var e = end
                while (e > kw && isStray(e)) e--
                val p = path(text(kw + 1, e)).substringBefore(" as ").removeSuffix("::*")
                module = p
            }
        }
    }
    val use = when {
        module.isNullOrBlank() -> "use std::effects::log::println"
        names.isEmpty() -> "use $module"
        names.size == 1 -> "use $module::${names[0]}"
        else -> "use $module::${names.joinToString(", ", "{ ", " }")}"
    }
    val what = if (tokens[kw].text == "from") "`from … import`" else "`${tokens[kw].text}`"
    return Habit(
        "Mezze imports with `use`, not $what",
        listOf("write `$use`"),
        tokens[kw], fix = use, fixLast = tokens[end],
    )
}

/**
 * A call written another language's way, `f(1, 2)` or `f 1 2`: the arguments [args] (their
 * source text) of [callee] (a name, `x.method`, or a constructor), as Mezze calls it.
 */
/** `{ n } -> n * 2` as `for_each` calls it: the item is the field `x`, so the one parameter is renamed to `x` in the body too. */
private fun itemNamedX(lambda: String): String {
    val m = Regex("""^\{\s*([a-z_][A-Za-z0-9_]*)\s*\}\s*->\s*(.*)$""", RegexOption.DOT_MATCHES_ALL).find(lambda) ?: return lambda
    val (v, body) = m.destructured
    return if (v == "x") lambda else "{ x } -> " + Regex("\\b${Regex.escape(v)}\\b").replace(body, "x")
}

internal fun HabitSource.callHabit(callee: String, args0: List<String>, at: Token, last: Token, fixFrom: Token, parens: Boolean): Habit {
    val args = args0.map(::lambdaText)
    val method = callee.substringAfterLast('.', "")
    val receiver = callee.substringBeforeLast('.', "")
    // `len(xs)`, `str(x)`, `xs.length()`, `x.toString()`: the habit is the name as well as the parentheses.
    val renamed = when {
        receiver.isEmpty() && callee in setOf("len", "length", "size", "count") && args.size == 1 -> "${args[0]}.size {}"
        receiver.isEmpty() && callee in setOf("str", "toString", "String") && args.size == 1 -> "${args[0]}.to_str {}"
        receiver.isNotEmpty() && args.isEmpty() && method in setOf("length", "len", "size", "count") -> "$receiver.size {}"
        receiver.isNotEmpty() && args.isEmpty() && method in setOf("toString", "to_string", "str", "toStr") -> "$receiver.to_str {}"
        else -> null
    }
    val mezzeCallee = if (method == "forEach" || method == "each") "$receiver.for_each" else callee
    val ctor = callee.firstOrNull()?.isUpperCase() == true && receiver.isEmpty()
    val names = if (ctor) fieldsOf(callee) ?: PRELUDE_FIELDS[callee] else if (receiver.isEmpty()) paramsOf(callee) else null
    val call = renamed ?: if (ctor && names != null && names.isEmpty() && args.isEmpty()) callee
        else if (mezzeCallee != callee && args.size == 1) "$mezzeCallee { f = ${itemNamedX(args[0])} }"
        else "$mezzeCallee ${namedArgs(args, names)}"
    val unknown = "<name>" in call
    val message = when {
        ctor && names != null && names.isEmpty() -> "`$callee` has no fields: write it on its own, `$callee`"
        ctor -> "A constructor's fields go in braces, by name: `$callee { … }`"
        parens -> "A call's arguments go in braces, by name, not in `( )`"
        else -> "A call's arguments go in braces, by name: `$callee { … }`"
    }
    return Habit(
        message,
        listOfNotNull(
            "write `$call`",
            if (unknown) "`<name>` stands for the name `${callee}` gives ${if (args.size > 1) "each parameter" else "its parameter"}" else null,
        ),
        at, last, fix = if (unknown) null else call, fixFirst = fixFrom, fixLast = last,
        code = ErrorCode.P0118_NAMED_ARGS_REQUIRED,
    )
}

private val ARROW_LAMBDA = Regex("""^\(?\s*([A-Za-z_][A-Za-z0-9_]*(?:\s*,\s*[A-Za-z_][A-Za-z0-9_]*)*)?\s*\)?\s*=>\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
private val PY_LAMBDA = Regex("""^lambda\s+([A-Za-z_][A-Za-z0-9_, ]*):\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)

/** Another language's lambda, `x => e`, `(a, b) => e`, `lambda x: e`, as Mezze writes it; else [arg] unchanged. */
internal fun lambdaText(arg: String): String {
    val m = ARROW_LAMBDA.find(arg.trim()) ?: PY_LAMBDA.find(arg.trim()) ?: return arg
    val ps = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return "${if (ps.isEmpty()) "{}" else ps.joinToString(", ", "{ ", " }")} -> ${m.groupValues[2].trim()}"
}

/** The fields of the prelude's own constructors, which a file never declares. */
private val PRELUDE_FIELDS = mapOf("Some" to listOf("val"), "Ok" to listOf("val"), "Err" to listOf("error"), "None" to emptyList())

/**
 * A pattern written with parentheses, `Shipped(d)`, at the constructor token [ctor] whose `(` is at
 * [open]: Mezze's pattern names the fields in braces.
 */
internal fun HabitSource.parenPattern(ctor: Int, open: Int): Habit? {
    val close = matching(open)
    if (close < 0) return null
    val name = tokens[ctor].text
    val args = commaParts(open + 1, close).map { partText(it) }
    val fields = fieldsOf(name) ?: PRELUDE_FIELDS[name]
    val pattern = if (args.isEmpty()) name else "$name ${namedArgs(args, fields)}"
    return Habit(
        "A pattern names a case's fields in braces: `$name { … }`, not `$name( … )`",
        listOfNotNull(
            "write `$pattern`",
            if ("<name>" in pattern) "`<name>` stands for the name `$name` gives each field" else null,
        ),
        tokens[ctor], tokens[close], fix = if ("<name>" in pattern) null else pattern,
    )
}

/**
 * A type written another language's way where the parser stopped at token [i]: `List<Int>` (at
 * the `<`), `int[]` (at the `[`), `int x` (at `x`, a C parameter). Null when it is none of them.
 */
internal fun HabitSource.typeSyntax(i: Int): Habit? {
    val cur = tokens.getOrNull(i) ?: return null
    val p = i - 1
    if (p < 0) return null
    val prev = tokens[p]
    if (prev.type != TokenType.IDENTIFIER || prev.line != cur.line) return null
    when (cur.type) {
        TokenType.LT -> {
            val close = matching(i)
            if (close < 0 || tokens[close].line != cur.line) return null
            if ((i + 1 until close).any { tokens[it].type !in TYPE_TOKENS }) return null
            val mezze = mezzeType(p, close)
            return Habit(
                "Mezze writes a type's arguments after its name, without `< >`",
                listOf("write `$mezze`"),
                cur, tokens[close], fix = mezze, fixFirst = prev, fixLast = tokens[close],
            )
        }
        TokenType.LBRACKET -> {
            if (tokens.getOrNull(i + 1)?.type != TokenType.RBRACKET) return null
            var e = i + 1
            while (tokens.getOrNull(e + 1)?.type == TokenType.LBRACKET && tokens.getOrNull(e + 2)?.type == TokenType.RBRACKET) e += 2
            val mezze = mezzeType(p, e)
            return Habit(
                "A list type is written with the brackets around it: `$mezze`",
                listOf("write `$mezze`"),
                cur, tokens[e], fix = mezze, fixFirst = prev, fixLast = tokens[e],
            )
        }
        TokenType.IDENTIFIER -> {
            // `{ int x }`: C's and Java's parameter, the type before the name.
            val before = tokens.getOrNull(p - 1)?.type
            if (before != TokenType.LBRACE && before != TokenType.COMMA) return null
            if (!TYPE_WORDS.containsKey(prev.text) && !prev.text.first().isUpperCase()) return null
            val decl = "${cur.text}: ${mezzeTypeWord(prev.text)}"
            return Habit(
                "A parameter's name comes first, then its type: `$decl`",
                listOf("write `{ $decl }`"),
                prev, cur, fix = decl,
            )
        }
        else -> return null
    }
}

private val TYPE_TOKENS = setOf(TokenType.IDENTIFIER, TokenType.COMMA, TokenType.LT, TokenType.GT, TokenType.LBRACKET, TokenType.RBRACKET)

/**
 * A character Mezze has no use for, [t] (a lexer ERROR token), read with the source around it:
 * `\\x -> …` (Haskell's lambda), `${x}` (JavaScript's interpolation), `c ? a : b`. Null when the
 * character alone says enough.
 */
internal fun foreignCharacter(t: Token, source: String): Habit? {
    val at = t.position
    val c = source.getOrNull(at) ?: return null
    if (t.text.length != 1 && c != '!') return null
    val lineEnd = source.indexOf('\n', at).let { if (it < 0) source.length else it }
    val rest = source.substring(at + 1, lineEnd)
    return when (c) {
        '!' -> {
            // `!b`, `!(a == b)`: C's and JavaScript's negation.
            val operand = Regex("""^([A-Za-z_][A-Za-z0-9_.]*|\([^()]*\))""").find(rest)?.value
            Habit(
                "Mezze has no `!`: negate a Bool with its `.not {}` method",
                listOf("write `${operand ?: "b"}.not {}`; `!=` is not-equal"),
                t,
            )
        }
        '\\' -> {
            val m = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*(?:\s+[A-Za-z_][A-Za-z0-9_]*)*)\s*->""").find(rest) ?: return null
            val ps = m.groupValues[1].trim().split(Regex("\\s+"))
            Habit(
                "Mezze's lambdas have no `\\`: the parameters go in braces",
                listOf("write `${ps.joinToString(", ", "{ ", " }")} -> ${balanced(rest.substring(m.range.last + 1)).trim()}`"),
                t,
            )
        }
        '$' -> {
            if (!rest.startsWith("{")) return null
            val close = rest.indexOf('}')
            val inner = if (close > 0) rest.substring(1, close) else "x"
            // A JavaScript template string, `` `hello ${name}` ``: the whole of it, as a Mezze string.
            val lineStart = source.lastIndexOf('\n', at - 1) + 1
            val open = source.lastIndexOf('`', at - 1).takeIf { it >= lineStart }
            val shut = source.indexOf('`', at + 1).takeIf { it in 0 until lineEnd }
            val written = if (open != null && shut != null)
                "\"" + source.substring(open + 1, shut).replace(Regex("""\$\{\s*([^}]*?)\s*}"""), "\\$($1)").replace("\"", "\\\"") + "\""
            else "\"…$($inner)…\""
            Habit(
                "Mezze puts a value into a string with `$( … )`, not `\${ … }`",
                listOf("write `$written`; Mezze's strings are in double quotes"),
                t,
            )
        }
        '?' -> {
            val lineStart = source.lastIndexOf('\n', at - 1) + 1
            val before = source.substring(lineStart, at).substringAfterLast("->").substringAfterLast("=").trim()
            val colon = rest.indexOf(':')
            if (before.isEmpty() || colon < 0) return null
            Habit(
                "Mezze has no `? :`: a choice is `if … then … else …`",
                listOf("write `if $before then ${rest.substring(0, colon).trim()} else ${rest.substring(colon + 1).trim()}`"),
                t,
            )
        }
        else -> null
    }
}

/** [s] up to its first closer with no opener in it (`x + 1 }` → `x + 1 `): an expression cut from the line it is in. */
private fun balanced(s: String): String {
    var depth = 0
    for ((k, c) in s.withIndex()) {
        when (c) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> { if (depth == 0) return s.substring(0, k); depth-- }
            ',' -> if (depth == 0) return s.substring(0, k)
        }
    }
    return s
}
