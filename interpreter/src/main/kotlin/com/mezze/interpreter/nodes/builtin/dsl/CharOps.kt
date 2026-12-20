package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.primitives.CharNatives
import com.mezze.language.truffleir.SlotKind

/**
 * Char natives in DSL form.
 *
 * Mezze char is a single-char `String` at runtime — argument kind is
 * OBJECT (the underlying String reference), accessed via `args.string(i)`.
 *
 * Excluded:
 *  - `__native_char_to_mut` / `__native_char_to_immut` — Mut bridging.
 *  - `__native_char_from_string` — returns Option<Char>; cold path,
 *    kept on legacy with the rest of the parsing helpers.
 */
object CharOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    // ── THE TYPED SCALAR ABI ────────────────────────────────────────────────
    //
    // Twelve of this file's fourteen ops map onto shapes that already exist, so
    // the only thing missing was the registration. On the record ABI every one
    // of these builds a `MezzeRecord` for its arguments and reads them back by
    // name to do a one-character test; typed, the character arrives as an
    // operand. The same move measured 1.96x on `str::char_at`, 1.85x on
    // `str == str`, and 1.69-2.34x on the seeded random draws.
    //
    // `from_int` ((L)->O) and `compare_int` ((O,O)->L) are left on the record
    // path: those two shapes do not exist yet, and adding one is only worth it
    // beside a row that moves.
    //
    // BY METHOD REFERENCE, never a lambda: a Kotlin function type boxes on every
    // call and measured 13-22x WORSE than the boundary it removes. The `as
    // String` cast is exactly what `NativeArgs.string(i)` does, so the typed path
    // accepts precisely what the record path accepted. `CharNatives` keeps its
    // `@TruffleBoundary` on every one of these, which the random port showed is
    // load-bearing: dropping it let partial evaluation pull the body into the
    // loop and cost `random_float` 2.4x.

    private fun isLetterT(c: Any): Boolean = CharNatives.isLetter(c as String)
    private fun isDigitT(c: Any): Boolean = CharNatives.isDigit(c as String)
    private fun isAlphaNumT(c: Any): Boolean = CharNatives.isAlphaNumeric(c as String)
    private fun isWhitespaceT(c: Any): Boolean = CharNatives.isWhitespace(c as String)
    private fun isUpperT(c: Any): Boolean = CharNatives.isUpper(c as String)
    private fun isLowerT(c: Any): Boolean = CharNatives.isLower(c as String)
    private fun toUpperT(c: Any): Any = CharNatives.toUpper(c as String)
    private fun toLowerT(c: Any): Any = CharNatives.toLower(c as String)
    private fun toStrT(c: Any): Any = c as String
    private fun toIntT(c: Any): Long = CharNatives.toInt(c as String)
    private fun charEqT(a: Any, b: Any): Boolean = CharNatives.eq(a as String, b as String)
    private fun digitToIntT(c: Any, radix: Long): Any = CharNatives.digitToInt(c as String, radix)

    init {
        TypedNativeHandlers.registerOB("__native_char_is_letter", ::isLetterT)
        TypedNativeHandlers.registerOB("__native_char_is_digit", ::isDigitT)
        TypedNativeHandlers.registerOB("__native_char_is_alpha_numeric", ::isAlphaNumT)
        TypedNativeHandlers.registerOB("__native_char_is_whitespace", ::isWhitespaceT)
        TypedNativeHandlers.registerOB("__native_char_is_upper", ::isUpperT)
        TypedNativeHandlers.registerOB("__native_char_is_lower", ::isLowerT)
        TypedNativeHandlers.registerOO("__native_char_to_upper", ::toUpperT)
        TypedNativeHandlers.registerOO("__native_char_to_lower", ::toLowerT)
        TypedNativeHandlers.registerOO("__native_char_to_str", ::toStrT)
        TypedNativeHandlers.registerOL("__native_char_to_int", ::toIntT)
        TypedNativeHandlers.registerOOB("__native_char_eq", ::charEqT)
        TypedNativeHandlers.registerOLO("__native_char_digit_to_int", ::digitToIntT)
    }

    // ==================== Char -> Bool predicates ====================
    private val IS_LETTER = NativeOp("__native_char_is_letter",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isLetter(args.string(0)) }

    private val IS_DIGIT = NativeOp("__native_char_is_digit",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isDigit(args.string(0)) }

    private val IS_ALPHA_NUMERIC = NativeOp("__native_char_is_alpha_numeric",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isAlphaNumeric(args.string(0)) }

    private val IS_WHITESPACE = NativeOp("__native_char_is_whitespace",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isWhitespace(args.string(0)) }

    private val IS_UPPER = NativeOp("__native_char_is_upper",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isUpper(args.string(0)) }

    private val IS_LOWER = NativeOp("__native_char_is_lower",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.isLower(args.string(0)) }

    // ==================== Char -> Char ====================
    private val TO_UPPER = NativeOp("__native_char_to_upper",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> CharNatives.toUpper(args.string(0)) }

    private val TO_LOWER = NativeOp("__native_char_to_lower",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> CharNatives.toLower(args.string(0)) }

    // ==================== conversions ====================
    private val FROM_INT = NativeOp("__native_char_from_int",
        listOf(Param("code", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> CharNatives.fromInt(args.long(0)) }

    private val TO_INT = NativeOp("__native_char_to_int",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> CharNatives.toInt(args.string(0)) }

    // to_str is identity at runtime (Char IS a single-char String).
    private val TO_STR = NativeOp("__native_char_to_str",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { args -> args.string(0) }

    // ==================== Char, Char -> Bool / Int ====================
    private val EQ = NativeOp("__native_char_eq",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { args -> CharNatives.eq(args.string(0), args.string(1)) }

    private val COMPARE_INT = NativeOp("__native_char_compare_int",
        listOf(Param("a", SlotKind.OBJECT), Param("b", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { args -> CharNatives.compareInt(args.string(0), args.string(1)) }

    // digit_to_int returns Option<Int>.
    private val DIGIT_TO_INT = NativeOp("__native_char_digit_to_int",
        listOf(Param("c", SlotKind.OBJECT), Param("radix", SlotKind.LONG)), SlotKind.OBJECT, pure = true,
    ) { args -> CharNatives.digitToInt(args.string(0), args.long(1)) }

    // MEZZE_LOG_SCALAR_NATIVE census over `bench/cases/charops` (2026-12-20): the one Char native
    // still called per element through CallNativeScalar. MEZZE_NO_TYPED_NC=1 = the A side.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromIntT(code: Long): Any = CharNatives.fromInt(code)

    init {
      if (System.getenv("MEZZE_NO_TYPED_NC") == null) {
        TypedNativeHandlers.registerLO("__native_char_from_int", ::fromIntT)
      }
    }

    // Batch 4 of the record-ABI census (2026-12-20): char from_string was record-ABI only.
    private val FROM_STRING = NativeOp("__native_char_from_string", listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> CharNatives.fromString(a.string(0)) }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun fromStringT(s: Any): Any = CharNatives.fromString(s as String)
    init {
      if (System.getenv("MEZZE_NO_TYPED_NC") == null) {
        TypedNativeHandlers.registerOO("__native_char_from_string", ::fromStringT)
      }
    }
}
