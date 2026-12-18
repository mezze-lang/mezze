package com.mezze.language.parser.internal.lib

import com.mezze.language.parsedast.diagnostics.ErrorCode
import com.mezze.language.parser.*
import com.mezze.language.parser.internal.Token
import com.mezze.language.parser.internal.TokenType

sealed class ParseResult<out T> {
    data class Success<T>(val value: T, val remaining: TokenStream) : ParseResult<T>()

    /**
     * A failed parse. [message] is built on first read when the failure was made with
     * [expected]: most failures are backtracked over and never read.
     *
     * [isFatal]: when true, oneOf stops trying further alternatives and propagates this
     * failure as-is. Used by parsers that have committed to a path and produced a
     * targeted error (e.g. "'++' is not a valid operator" after consuming a successful
     * left operand) — such errors describe the real problem and should not be hidden by
     * a competing alternative's shallower "Expected X but got Y" message.
     * [code] is the stable error code, [hints] the "= hint:" lines rendered after the
     * source snippet.
     */
    class Failure(
        message: String?,
        val position: Int,
        val line: Int = 0,
        val column: Int = 0,
        val isFatal: Boolean = false,
        val code: ErrorCode = ErrorCode.UNCATEGORIZED,
        val hints: List<String> = emptyList(),
        private val expected: String? = null,
        private val got: Token? = null,
        private val head: String? = null,
        private val tail: String = "",
        /** How many characters the error spans on its line; 0 = the token it is at. */
        val length: Int = 0,
        /** Fixes, as the [ParseException.fixHints] it becomes carries them. */
        val fixHints: List<com.mezze.language.parsedast.diagnostics.FixHint> = emptyList(),
    ) : ParseResult<Nothing>() {
        private var text: String? = message

        val message: String
            get() = text ?: (
                if (expected != null) "Expected $expected but got ${tokenGotDescription(got)}"
                else head + tokenGotDescription(got) + tail
                ).also { text = it }

        fun copy(isFatal: Boolean = this.isFatal): Failure =
            Failure(text, position, line, column, isFatal, code, hints, expected, got, head, tail, length, fixHints)
    }
}

/** The tokens of one parse, shared by every [TokenStream] over them. */
class TokenBuffer(val list: List<Token>) {
    val array: Array<Token> = list.toTypedArray()

    private var braceClose: IntArray? = null

    /** Index of the `}` closing the `{` at [open], or -1 when end of input comes first. */
    fun closingBrace(open: Int): Int {
        var m = braceClose
        if (m == null) {
            m = IntArray(array.size) { -1 }
            val stack = IntArray(array.size)
            var sp = 0
            for (i in array.indices) {
                when (array[i].type) {
                    TokenType.LBRACE -> stack[sp++] = i
                    TokenType.RBRACE -> if (sp > 0) m[stack[--sp]] = i
                    TokenType.EOF -> sp = 0
                    else -> {}
                }
            }
            braceClose = m
        }
        return m[open]
    }
}

class TokenStream(
    val buffer: TokenBuffer,
    val position: Int,
) {
    constructor(tokens: List<Token>, position: Int = 0) : this(TokenBuffer(tokens), position)

    val tokens: List<Token> get() = buffer.list
    private val array: Array<Token> get() = buffer.array

    fun current(): Token? {
        val a = buffer.array
        return if (position < a.size) a[position] else null
    }
    fun peek(offset: Int = 0): Token? {
        val a = buffer.array
        val i = position + offset
        return if (i >= 0 && i < a.size) a[i] else null
    }
    fun advance(count: Int = 1): TokenStream = TokenStream(buffer, position + count)
    fun isAtEnd(): Boolean = position >= buffer.array.size

    fun getSourcePosition(): Int = current()?.position ?: tokens.lastOrNull()?.position ?: 0
    fun getSourceLine(): Int = current()?.line ?: tokens.lastOrNull()?.line ?: 1
    fun getSourceColumn(): Int = current()?.column ?: tokens.lastOrNull()?.column ?: 1

    fun failure(
        message: String,
        code: ErrorCode = ErrorCode.UNCATEGORIZED,
        hints: List<String> = emptyList()
    ): ParseResult.Failure = ParseResult.Failure(
        message,
        getSourcePosition(),
        getSourceLine(),
        getSourceColumn(),
        code = code,
        hints = hints
    )

    /** [head] + the current token's description + [tail], built only if read. */
    fun gotFailure(
        head: String,
        tail: String = "",
        code: ErrorCode = ErrorCode.UNCATEGORIZED,
        hints: List<String> = emptyList(),
    ): ParseResult.Failure = ParseResult.Failure(
        null, getSourcePosition(), getSourceLine(), getSourceColumn(),
        code = code, hints = hints, got = current(), head = head, tail = tail,
    )

    /** "Expected [expected] but got <current token>", its text built only if read. */
    fun expectedFailure(expected: String): ParseResult.Failure {
        val t = current()
        return if (t != null) {
            ParseResult.Failure(null, t.position, t.line, t.column, expected = expected, got = t)
        } else {
            ParseResult.Failure(null, getSourcePosition(), getSourceLine(), getSourceColumn(), expected = expected, got = null)
        }
    }
}

typealias Parser<T> = (TokenStream) -> ParseResult<T>

/** Matches one token of [type]; the same parser as `Parsers.token { it.type == type }`. */
class TypeToken(private val type: TokenType, private val description: String) : (TokenStream) -> ParseResult<Token> {
    override fun invoke(stream: TokenStream): ParseResult<Token> {
        val current = stream.current()
        return if (current != null && current.type == type) {
            ParseResult.Success(current, stream.advance())
        } else {
            stream.expectedFailure(description)
        }
    }
}

object Parsers {

    fun token(predicate: (Token) -> Boolean, description: String = "token"): Parser<Token> = { stream ->
        val current = stream.current()
        if (current != null && predicate(current)) {
            ParseResult.Success(current, stream.advance())
        } else {
            stream.expectedFailure(description)
        }
    }

    fun <T> oneOf(vararg parsers: Parser<T>): Parser<T> = { stream ->
        var bestFailure: ParseResult.Failure? = null
        var fatal: ParseResult.Failure? = null
        var result: ParseResult<T>? = null
        for (parser in parsers) {
            when (val r = parser(stream)) {
                is ParseResult.Success -> {
                    result = r
                    break
                }
                is ParseResult.Failure -> {
                    if (r.isFatal) {
                        // Committed-path error — stop trying alternatives so
                        // we don't bury it under a competing "Expected X" miss.
                        fatal = r
                        break
                    }
                    if (bestFailure == null || r.position > bestFailure.position) {
                        bestFailure = r
                    }
                }
            }
        }
        result ?: fatal ?: bestFailure ?: stream.failure("No alternatives matched")
    }

    private fun <T> optional(parser: Parser<T>): Parser<T?> = { stream ->
        when (val result = parser(stream)) {
            is ParseResult.Success -> result
            is ParseResult.Failure -> ParseResult.Success(null, stream)
        }
    }

    private fun <A, B> seq(first: Parser<A>, second: Parser<B>): Parser<Pair<A, B>> = { stream ->
        when (val r1 = first(stream)) {
            is ParseResult.Success -> when (val r2 = second(r1.remaining)) {
                is ParseResult.Success -> ParseResult.Success(Pair(r1.value, r2.value), r2.remaining)
                is ParseResult.Failure -> r2
            }
            is ParseResult.Failure -> r1
        }
    }

    private fun <T> many(parser: Parser<T>): Parser<List<T>> = { stream ->
        val results = mutableListOf<T>()
        var currentStream = stream

        while (true) {
            when (val result = parser(currentStream)) {
                is ParseResult.Success -> {
                    // Progress guard: a sub-parser that succeeds WITHOUT consuming
                    // input (e.g. `optional`, or an empty-matching parser) would
                    // spin here forever. Stop the moment an iteration doesn't
                    // advance the stream — the anti-hang invariant for `many`.
                    if (result.remaining.position == currentStream.position) break
                    results.add(result.value)
                    currentStream = result.remaining
                }
                is ParseResult.Failure -> break
            }
        }

        ParseResult.Success(results, currentStream)
    }

    fun <T, S> sepEndBy(parser: Parser<T>, separator: Parser<S>): Parser<List<T>> = { stream ->
        when (val first = parser(stream)) {
            is ParseResult.Success -> {
                val rest = many(seq(separator, parser))(first.remaining)
                when (rest) {
                    is ParseResult.Success -> {
                        val items = listOf(first.value) + rest.value.map { it.second }
                        val afterTrailing = optional(separator)(rest.remaining)
                        when (afterTrailing) {
                            is ParseResult.Success -> ParseResult.Success(items, afterTrailing.remaining)
                            is ParseResult.Failure -> ParseResult.Success(items, rest.remaining)
                        }
                    }
                    is ParseResult.Failure -> {
                        val afterTrailing = optional(separator)(first.remaining)
                        when (afterTrailing) {
                            is ParseResult.Success -> ParseResult.Success(listOf(first.value), afterTrailing.remaining)
                            is ParseResult.Failure -> ParseResult.Success(listOf(first.value), first.remaining)
                        }
                    }
                }
            }
            is ParseResult.Failure -> ParseResult.Success(emptyList(), stream)
        }
    }
}
