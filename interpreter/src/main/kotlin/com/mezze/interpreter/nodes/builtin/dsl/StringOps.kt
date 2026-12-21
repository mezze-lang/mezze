package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives
import com.mezze.interpreter.values.MezzeVariant
import com.mezze.language.truffleir.SlotKind

/**
 * String natives in DSL form.
 *
 * Excluded (kept on the legacy record path):
 *  - Ops with complex return shapes or cross-cutting helpers
 *    (split, join, pad_left/right, lines, words, chars,
 *    to_snake_case, to_camel_case, glob_match, with_capacity)
 *    — duplicating those here risks silent drift.
 *  - `__native_string_to_mut` — Mut bridging.
 */
object StringOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // ── THE TYPED SCALAR ABI ────────────────────────────────────────────────
    //
    // ONLY TWO OPS ARE HERE, and the reason is worth more than the registrations.
    // The obvious batch — `size`, `contains`, `starts_with`, `ends_with`, plus
    // `concat`, `reverse`, `to_upper/lower` and `trim*` — is ALREADY intercepted
    // by `BytecodeCompiler`, which emits `InlineStringSize`,
    // `InlineStringPredicate` or `InlineStringUnary` for those names and never
    // reaches a native handler at all. That is a BETTER route than this one: no
    // handler indirection, no registration lookup. Registering them typed was
    // dead code, and the measurement said so before the grep did — `str::size`
    // 1 045 against a 1 126 baseline and `str::contains` 5 208 against 5 388,
    // both inside noise, with a liveness counter that never printed.
    //
    // `char_at` and `eq` are the two string ops the compiler does NOT intercept,
    // so they are the only ones a typed registration can move.
    //
    // MEASURED on the same move elsewhere: the `Mut` string's `char_at` went
    // 8 906 -> 6 326 on the JVM and 19 437 -> 9 502 on SVM when it reached this
    // ABI, and the seeded random draws went 16 081 -> 9 542 and 17 531 -> 7 488.
    //
    // BY METHOD REFERENCE, never a lambda or a wrapper: a Kotlin function type
    // is `Function1<Object, java.lang.Long>` and boxes on every call, which
    // measured 13-22x WORSE than the boundary it removes (`seq::size`
    // 3 926 -> 51 492 ps). See MutOps' init block.
    //
    // The bodies cast exactly as `NativeArgs.string(i)` does — it is
    // `values[i] as String` — so the typed path cannot differ from the record
    // path in what it accepts.

    private fun strEqT(l: Any, r: Any): Boolean =
        PrimitiveNatives.strEq(l as String, r as String)

    private fun strCharAtT(s: Any, i: Long): Any {
        val str = s as String
        return if (i < 0 || i >= str.length) MezzeVariant.none()
        else MezzeVariant.someChar(str[i.toInt()])
    }

    init {
        TypedNativeHandlers.registerOOB("__native_string_eq", ::strEqT)
        TypedNativeHandlers.registerOLO("__native_string_char_at", ::strCharAtT)
    }


    // ── THE CHEAP OPS, per the Mut finding ──────────────────────────────────
    //
    // `MutOps` showed the typed ABI pays 1.2x on ops that allocate an `Option`
    // and walk a container, against 1.67-1.89x on a character predicate: the
    // argument record is a smaller share of a call that does real work. So this
    // batch is deliberately the CHEAP end of the sweep — comparisons, predicates
    // and scalar arithmetic — and deliberately leaves `repeat`, `reverse` and
    // `to_str` on the record path, since those allocate and would not pay.
    //
    // `MEZZE_NO_TYPED_CHEAP=1` at BUILD time keeps them on the record ABI, which
    // is how the A/B is taken: the emit decision reads the registration map while
    // the program compiles, so one gradle build serves both sides.

    private fun strNeqT(l: Any, r: Any): Boolean = PrimitiveNatives.strNeq(l as String, r as String)
    private fun strLtT(l: Any, r: Any): Boolean = PrimitiveNatives.strLt(l as String, r as String)
    private fun strLeT(l: Any, r: Any): Boolean = PrimitiveNatives.strLte(l as String, r as String)
    private fun strGtT(l: Any, r: Any): Boolean = PrimitiveNatives.strGt(l as String, r as String)
    private fun strGeT(l: Any, r: Any): Boolean = PrimitiveNatives.strGte(l as String, r as String)

    init {
      if (System.getenv("MEZZE_NO_TYPED_CHEAP") == null) {
        TypedNativeHandlers.registerOOB("__native_string_neq", ::strNeqT)
        TypedNativeHandlers.registerOOB("__native_string_lt", ::strLtT)
        TypedNativeHandlers.registerOOB("__native_string_le", ::strLeT)
        TypedNativeHandlers.registerOOB("__native_string_gt", ::strGtT)
        TypedNativeHandlers.registerOOB("__native_string_ge", ::strGeT)
      }
    }

    // ==================== String -> Int / Bool ====================
    // ── The scalar-declared string natives with NO typed handler (2026-12-21) ─────────────────
    // 17 were declared scalar-ABI and ran on CallNativeScalar (a boundary over a boxed Object[]).
    // The strops kernels call each once per pass, so the census never saw them; the http query
    // ops (bench/cases/httpops) call substring / index_of per element. Same bodies as the
    // NativeOps below, behind a boundary (String internals are no PE material). concat and size
    // have dedicated BDSL ops and are not here. MEZZE_NO_TYPED_STR=1 at run time = the A side.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tSubstring(x: Any, start: Long, end: Long): Any {
        val s = x as String
        val len = s.length
        val a = Math.max(0, Math.min(len.toLong(), start)).toInt()
        val b = Math.max(0, Math.min(len.toLong(), end)).toInt()
        return if (a >= b) "" else s.substring(a, b)
    }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tIndexOf(s: Any, sub: Any): Any {
        val i = (s as String).indexOf(sub as String)
        return if (i >= 0) MezzeVariant.some(i.toLong()) else MezzeVariant.none()
    }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tLastIndexOf(s: Any, sub: Any): Any {
        val i = (s as String).lastIndexOf(sub as String)
        return if (i >= 0) MezzeVariant.some(i.toLong()) else MezzeVariant.none()
    }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tContains(s: Any, sub: Any): Boolean = (s as String).contains(sub as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tStartsWith(s: Any, p: Any): Boolean = (s as String).startsWith(p as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tEndsWith(s: Any, p: Any): Boolean = (s as String).endsWith(p as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tToUpper(s: Any): Any = PrimitiveNatives.stringToUpperCase(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tToLower(s: Any): Any = PrimitiveNatives.stringToLowerCase(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tTrim(s: Any): Any = PrimitiveNatives.stringTrim(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tTrimStart(s: Any): Any = (s as String).trimStart { Character.isWhitespace(it) }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tTrimEnd(s: Any): Any = (s as String).trimEnd { Character.isWhitespace(it) }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tReverse(s: Any): Any = StringBuilder(s as String).reverse().toString()
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tReplace(s: Any, o: Any, n: Any): Any = PrimitiveNatives.stringReplaceFirst(s as String, o as String, n as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tReplaceAll(s: Any, o: Any, n: Any): Any = PrimitiveNatives.stringReplace(s as String, o as String, n as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tRepeat(s: Any, n: Long): Any = PrimitiveNatives.stringRepeat(s as String, n)

    // URL component codec (std::codec::url): record-ABI before; the http query ops decode per pair.
    private val URL_ENCODE_COMPONENT = NativeOp("__native_url_encode_component",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> com.mezze.interpreter.nodes.builtin.NativeDispatch.urlEncodeComponent(args.string(0)) }
    private val URL_DECODE_COMPONENT = NativeOp("__native_url_decode_component",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> com.mezze.interpreter.nodes.builtin.NativeDispatch.urlDecodeComponent(args.string(0)) }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tUrlEncode(s: Any): Any = com.mezze.interpreter.nodes.builtin.NativeDispatch.urlEncodeComponent(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tUrlDecode(s: Any): Any = com.mezze.interpreter.nodes.builtin.NativeDispatch.urlDecodeComponent(s as String)

    init {
      if (System.getenv("MEZZE_NO_TYPED_STR") == null) {
        TypedNativeHandlers.registerOO("__native_url_encode_component", ::tUrlEncode)
        TypedNativeHandlers.registerOO("__native_url_decode_component", ::tUrlDecode)
        TypedNativeHandlers.registerOLLO("__native_string_substring", ::tSubstring)
        TypedNativeHandlers.registerOOO("__native_string_index_of", ::tIndexOf)
        TypedNativeHandlers.registerOOO("__native_string_last_index_of", ::tLastIndexOf)
        TypedNativeHandlers.registerOOB("__native_string_contains", ::tContains)
        TypedNativeHandlers.registerOOB("__native_string_starts_with", ::tStartsWith)
        TypedNativeHandlers.registerOOB("__native_string_ends_with", ::tEndsWith)
        TypedNativeHandlers.registerOO("__native_string_to_upper", ::tToUpper)
        TypedNativeHandlers.registerOO("__native_string_to_lower", ::tToLower)
        TypedNativeHandlers.registerOO("__native_string_trim", ::tTrim)
        TypedNativeHandlers.registerOO("__native_string_trim_start", ::tTrimStart)
        TypedNativeHandlers.registerOO("__native_string_trim_end", ::tTrimEnd)
        TypedNativeHandlers.registerOO("__native_string_reverse", ::tReverse)
        TypedNativeHandlers.registerOOOO("__native_string_replace", ::tReplace)
        TypedNativeHandlers.registerOOOO("__native_string_replace_all", ::tReplaceAll)
        TypedNativeHandlers.registerOLO("__native_string_repeat", ::tRepeat)
      }
    }

    private val SIZE = NativeOp("__native_string_size",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> PrimitiveNatives.stringLength(args.string(0)).toLong() }

    // ==================== String -> String ====================
    private val TO_UPPER = NativeOp("__native_string_to_upper",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringToUpperCase(args.string(0)) }

    private val TO_LOWER = NativeOp("__native_string_to_lower",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringToLowerCase(args.string(0)) }

    private val TRIM = NativeOp("__native_string_trim",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringTrim(args.string(0)) }

    private val TRIM_START = NativeOp("__native_string_trim_start",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> args.string(0).trimStart { Character.isWhitespace(it) } }  // = Java's stripLeading, as the dispatch table; plain trimStart also strips U+00A0

    private val TRIM_END = NativeOp("__native_string_trim_end",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> args.string(0).trimEnd { Character.isWhitespace(it) } }    // = Java's stripTrailing, as the dispatch table; plain trimEnd also strips U+00A0

    private val REVERSE = NativeOp("__native_string_reverse",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> StringBuilder(args.string(0)).reverse().toString() }

    // ==================== String, String -> String ====================
    private val CONCAT = NativeOp("__native_string_concat",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringConcat(args.string(0), args.string(1)) }

    // ==================== String, String -> String (3-arg replace_all) ====================
    private val REPLACE_ALL = NativeOp("__native_string_replace_all",
        listOf(Param("s", SlotKind.OBJECT), Param("old", SlotKind.OBJECT), Param("new", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringReplace(args.string(0), args.string(1), args.string(2)) }

    // ==================== String, Int -> String ====================
    private val REPEAT = NativeOp("__native_string_repeat",
        listOf(Param("s", SlotKind.OBJECT), Param("n", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    // The same implementation as the dispatch table's: `n <= 0` is "", as `str::repeat`
    // documents. Kotlin's `repeat` threw on a negative count (a host exception, shown
    // as "a bug in Mezze") and `.toInt()` silently wrapped counts past Int.MAX_VALUE.
    ) { args -> PrimitiveNatives.stringRepeat(args.string(0), args.long(1)) }

    // ==================== String, String -> Bool ====================
    private val EQ = NativeOp("__native_string_eq",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strEq(args.string(0), args.string(1)) }

    private val NEQ = NativeOp("__native_string_neq",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strNeq(args.string(0), args.string(1)) }

    private val LT = NativeOp("__native_string_lt",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strLt(args.string(0), args.string(1)) }

    private val LE = NativeOp("__native_string_le",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strLte(args.string(0), args.string(1)) }

    private val GT = NativeOp("__native_string_gt",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strGt(args.string(0), args.string(1)) }

    private val GE = NativeOp("__native_string_ge",
        listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> PrimitiveNatives.strGte(args.string(0), args.string(1)) }

    private val CONTAINS = NativeOp("__native_string_contains",
        listOf(Param("s", SlotKind.OBJECT), Param("substring", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> args.string(0).contains(args.string(1)) }

    private val STARTS_WITH = NativeOp("__native_string_starts_with",
        listOf(Param("s", SlotKind.OBJECT), Param("prefix", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> args.string(0).startsWith(args.string(1)) }

    private val ENDS_WITH = NativeOp("__native_string_ends_with",
        listOf(Param("s", SlotKind.OBJECT), Param("suffix", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> args.string(0).endsWith(args.string(1)) }

    // ==================== String, Int, Int -> String ====================
    private val SUBSTRING = NativeOp("__native_string_substring",
        listOf(Param("s", SlotKind.OBJECT), Param("start", SlotKind.LONG), Param("end", SlotKind.LONG)),
        SlotKind.OBJECT, pure = true,
    ) { args ->
        val s = args.string(0)
        val start = args.long(1)
        val end = args.long(2)
        val len = s.length
        val startIdx = Math.max(0, Math.min(len, start.toInt()))
        val endIdx = Math.max(0, Math.min(len, end.toInt()))
        if (startIdx >= endIdx) "" else s.substring(startIdx, endIdx)
    }

    // ==================== String, Long -> Option Char ====================
    private val CHAR_AT = NativeOp("__native_string_char_at",
        listOf(Param("s", SlotKind.OBJECT), Param("i", SlotKind.LONG)),
        SlotKind.OBJECT, pure = true,
    ) { args ->
        val s = args.string(0)
        val i = args.long(1)
        if (i < 0 || i >= s.length) MezzeVariant.none()
        else MezzeVariant.someChar(s[i.toInt()])
    }

    // ==================== String, String -> Option Int ====================
    private val INDEX_OF = NativeOp("__native_string_index_of",
        listOf(Param("s", SlotKind.OBJECT), Param("sub", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { args ->
        val idx = args.string(0).indexOf(args.string(1))
        if (idx >= 0) MezzeVariant.some(idx.toLong()) else MezzeVariant.none()
    }

    private val LAST_INDEX_OF = NativeOp("__native_string_last_index_of",
        listOf(Param("s", SlotKind.OBJECT), Param("sub", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { args ->
        val idx = args.string(0).lastIndexOf(args.string(1))
        if (idx >= 0) MezzeVariant.some(idx.toLong()) else MezzeVariant.none()
    }

    // ==================== String, String, String -> String ====================
    private val REPLACE = NativeOp("__native_string_replace",
        listOf(Param("s", SlotKind.OBJECT), Param("old", SlotKind.OBJECT), Param("new", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { args -> PrimitiveNatives.stringReplaceFirst(args.string(0), args.string(1), args.string(2)) }

}
