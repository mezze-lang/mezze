package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.io.BytesNatives
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
import com.mezze.language.truffleir.SlotKind

/**
 * Bytes natives in DSL form.
 *
 * See [MapOps] for the measurement: the record ABI costs 2-3.3x the scalar ABI
 * for the same op, measured on one kernel before and after the port, because
 * `TypedASTCompiler` hands it a `MezzeRecord` built per call which the handler
 * then reads by field name.
 *
 * Bytes is worth porting ahead of the rarer collections because it sits on the
 * codec and IO paths, where a per-element loop is the normal shape.
 *
 * `size`, `take`, `drop`, `empty` and `from_seq` are NOT declared — their bare
 * names are in `NativeHofNames`, so declaring one would make
 * `ChainCanonicalizer` refuse the call and silently cost the fusion.
 * `SeqOpsFusionGuardTest` enforces that.
 *
 * Only ops taking a bytes RECEIVER are here. The constructors from a string
 * (`from_string`, `from_hex`, `from_base64`) read their argument through the
 * legacy `getString`, whose coercion has not been copied into [NativeHelpers]
 * yet; after `getSeq` cost twenty codec tests to a plain cast, an uncopied
 * coercion is left alone rather than guessed at.
 *
 * Unlike `getSeq`/`getList`, the legacy `getBytes` does not coerce — it casts or
 * throws — so [NativeHelpers.asBytes] is a faithful copy of exactly that.
 */
object BytesOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit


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

    // `@TruffleBoundary` IS REQUIRED HERE, and the native image is what proved it.
    // `NativeHelpers.asBytes(x, name)` builds its mismatch message by string
    // concatenation, and `StringConcatHelper.stringOf` is BLOCKLISTED for runtime
    // compilation. The typed `OOB` operation carries no boundary, so without one
    // here the error path is reachable from runtime-compiled code and
    // `:cli:installNative` fails outright:
    //
    //   === Found 1 compilation blocklist violations ===
    //   Blocklisted method java.lang.StringConcatHelper.stringOf(Object)
    //     at BytesOps.byEndsT -> doCallNativeOOB_ -> [Root]
    //
    // The char ops needed no such change because `CharNatives` keeps a boundary
    // on every method. `:interpreter:test` and three other JVM gates were green
    // with this broken — only the AOT build catches it.
    @TruffleBoundary
    private fun byContainsT(b: Any, pat: Any): Boolean =
        BytesNatives.contains(NativeHelpers.asBytes(b, "b"), NativeHelpers.asBytes(pat, "pattern"))
    @TruffleBoundary
    private fun byStartsT(b: Any, pre: Any): Boolean =
        BytesNatives.startsWith(NativeHelpers.asBytes(b, "b"), NativeHelpers.asBytes(pre, "prefix"))
    @TruffleBoundary
    private fun byEndsT(b: Any, suf: Any): Boolean =
        BytesNatives.endsWith(NativeHelpers.asBytes(b, "b"), NativeHelpers.asBytes(suf, "suffix"))

    init {
      if (System.getenv("MEZZE_NO_TYPED_CHEAP") == null) {
        TypedNativeHandlers.registerOOB("__native_bytes_contains", ::byContainsT)
        TypedNativeHandlers.registerOOB("__native_bytes_starts_with", ::byStartsT)
        TypedNativeHandlers.registerOOB("__native_bytes_ends_with", ::byEndsT)
      }
    }

    private fun bytes(a: NativeArgs, i: Int, name: String = "b"): BytesNatives.MezzeBytes =
        NativeHelpers.asBytes(a.obj(i), name)

    private fun idx(a: NativeArgs, i: Int, name: String): Long =
        NativeHelpers.asLong(a.obj(i), name)

    // ==================== Bytes -> Bool ====================
    /**
     * AND `size`, WHICH WAS NOT HERE while `is_empty` directly below it was.
     *
     * MEASURED on `bench/cases/allocsurface` at n=1e7 and n=2e7, one kernel per
     * process, converged, with the binary built by the DEV launcher so the
     * interpreter in it is the one under test:
     *
     *     counted loop (control)    226 ps  x 1.0   2 young
     *     map::size   (declared)    726     x 3.2   3
     *     seq::size   (NOT)       8 522     x37.7  19
     *     bytes::size (NOT)       8 893     x39.3  19
     *
     * 12x in time and 6.3x in allocation, and the line between them is exactly
     * this table: an undeclared native is reached through
     * `CallNativeIR(arg=MakeRecordIR(...))`, so a `MezzeRecord` is built per
     * call and its one field looked up by name. `map::size` sits on
     * `str::size` at the floor.
     */
    private val SIZE = NativeOp("__native_bytes_size",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.LONG, pure = true,
    ) { a -> BytesNatives.length(bytes(a, 0)) }

    private val IS_EMPTY = NativeOp("__native_bytes_is_empty",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { a -> BytesNatives.isEmpty(bytes(a, 0)) }

    private val CONTAINS = NativeOp("__native_bytes_contains",
        listOf(Param("b", SlotKind.OBJECT), Param("pattern", SlotKind.OBJECT)),
        SlotKind.BOOLEAN, pure = true,
    ) { a -> BytesNatives.contains(bytes(a, 0), bytes(a, 1, "pattern")) }

    private val STARTS_WITH = NativeOp("__native_bytes_starts_with",
        listOf(Param("b", SlotKind.OBJECT), Param("prefix", SlotKind.OBJECT)),
        SlotKind.BOOLEAN, pure = true,
    ) { a -> BytesNatives.startsWith(bytes(a, 0), bytes(a, 1, "prefix")) }

    private val ENDS_WITH = NativeOp("__native_bytes_ends_with",
        listOf(Param("b", SlotKind.OBJECT), Param("suffix", SlotKind.OBJECT)),
        SlotKind.BOOLEAN, pure = true,
    ) { a -> BytesNatives.endsWith(bytes(a, 0), bytes(a, 1, "suffix")) }

    // ==================== Indexing and searching ====================
    private val GET = NativeOp("__native_bytes_get",
        listOf(Param("b", SlotKind.OBJECT), Param("i", SlotKind.LONG)),
        SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.get(bytes(a, 0), idx(a, 1, "i")) }

    private val INDEX_OF = NativeOp("__native_bytes_index_of",
        listOf(Param("b", SlotKind.OBJECT), Param("pattern", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.indexOf(bytes(a, 0), bytes(a, 1, "pattern")) }

    // ==================== Reshaping ====================
    private val SLICE = NativeOp("__native_bytes_slice",
        listOf(Param("b", SlotKind.OBJECT), Param("start", SlotKind.LONG), Param("end", SlotKind.LONG)),
        SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.slice(bytes(a, 0), idx(a, 1, "start"), idx(a, 2, "end")) }

    private val CONCAT = NativeOp("__native_bytes_concat",
        listOf(Param("b1", SlotKind.OBJECT), Param("b2", SlotKind.OBJECT)),
        SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.concat(bytes(a, 0, "b1"), bytes(a, 1, "b2")) }

    private val REVERSE = NativeOp("__native_bytes_reverse",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.reverse(bytes(a, 0)) }

    private val REPEAT = NativeOp("__native_bytes_repeat",
        listOf(Param("b", SlotKind.OBJECT), Param("n", SlotKind.LONG)),
        SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.repeat(bytes(a, 0), idx(a, 1, "n")) }

    // ==================== Decoding ====================
    private val TO_STR = NativeOp("__native_bytes_to_str",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.OBJECT, pure = true,
    ) { a -> BytesNatives.bytesToString(bytes(a, 0)) }
}
