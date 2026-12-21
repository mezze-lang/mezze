package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.datastructures.seq.MezzeSeq
import com.mezze.interpreter.runtime.NativeTypeMismatchException
import com.mezze.interpreter.values.MezzeRecord
import com.mezze.interpreter.values.MezzeVariant
import com.mezze.interpreter.values.MutableBool
import com.mezze.interpreter.values.MutableBytes
import com.mezze.interpreter.values.MutableChar
import com.mezze.interpreter.values.MutableDeque
import com.mezze.interpreter.values.MutableFloat
import com.mezze.interpreter.values.MutableInt
import com.mezze.interpreter.values.MutableMap
import com.mezze.interpreter.values.MutableSeq
import com.mezze.interpreter.values.MutableSet
import com.mezze.interpreter.values.MutableString
import com.mezze.language.truffleir.SlotKind
import com.oracle.truffle.api.CompilerDirectives

/**
 * Mut natives in DSL form.
 *
 * WHY THESE AND NOT THE LAYER THAT ALREADY EXISTED. `BytecodeCompiler` holds a
 * `KnownMutOps` table mapping 73 of these natives onto dedicated bytecode
 * operations — `MutReadInt`, `MutIncr`, `MutSize` and the rest — which return
 * unboxed `long`/`double`/`boolean` and would be strictly faster than this
 * path. It is DEAD CODE, and was when written. Every tier of it is gated on
 * `CallDirectIR.isScalarABI()`, which [com.mezze.language.truffleir.ParamScalarizer]
 * sets for EXTRACTED LAMBDAS only — deliberately, since changing a function's
 * arity is sound only if every caller is rewritten with it, and a top-level
 * `pub` declaration may be invoked from outside the map. A Mut wrapper is
 * exactly such a declaration.
 *
 * And widening that gate does not help either, because by the time the
 * bytecode compiler runs there is no call to the wrapper left to match: the
 * wrapper is inlined, and what survives in the caller is a bare
 * `CallNativeIR(name = "__native_mut_int_read", arg = MakeRecordIR([n = …]))`
 * carrying the CALLER's source line. That is the shape this file addresses.
 *
 * MEASURED, before any of this, on `bench/cases/mutabi` (n=2e7, min of 3; every
 * kernel is a tail loop with one mut op per iteration, so kernel 1 holds the
 * loop constant):
 *
 * | | ps/iter | the op alone |
 * |---|---|---|
 * | 1 control | 253 | — |
 * | `read_int` | 8 120 | 7 867 |
 * | `incr` | 12 272 | 12 019 |
 * | `seq::size` | 8 154 | 7 901 |
 * | `seq::get` | 15 461 | 15 208 |
 * | `string_char_at` | 17 039 | 16 786 |
 *
 * For scale, a `deque::is_empty` on this ABI costs 4 083 ps for comparable
 * work. The dead layer was killed outright to confirm it was dead: all seven
 * kernels moved under 4% with identical checksums, `mut_loop` went 119 → 122 ms
 * and `qsort_mut` 85.0 → 86.2 ms.
 *
 * EVERYTHING HERE IS `pure = false`, which is the default and is left implicit
 * only where it reads as such. `pure` licenses the compiler to DUPLICATE or
 * ELIDE a call, and that is wrong for a mutable cell in both directions: a
 * write obviously, but a read too, since duplicating one across a write
 * changes the answer.
 *
 * WHAT IS ABSENT: `__native_mut_seq_sort_by`, the one HOF here — it takes a
 * guest comparator and needs the `IndirectCallNode` alongside it, which the
 * scalar path does not hand the handler. No name here can collide with the
 * fusion vocabulary: `ChainCanonicalizer` matches `__native_seq_`,
 * `__native_set_`, `__native_deque_` and friends by PREFIX, and
 * `__native_mut_seq_get` starts with none of them.
 *
 * The accessors are faithful copies of `NativeDispatch`'s, message included:
 * each throws naming the OP rather than the field, because that is what the
 * record-path handler did and a changed error string is a changed test.
 */
object MutOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    private val UNIT: Any get() = MezzeRecord.empty()

    /**
     * `@TruffleBoundary` because this builds a String, and an op reached
     * through a typed shape is partially evaluated — so
     * `StringConcatHelper.simpleConcat` becomes reachable for runtime
     * compilation and native-image's blocklist fails the whole build. It cost
     * one native build to find, and it is the same failure
     * `MezzeGuestException.dividingByZero` had for the same reason: ANY string
     * building on an error path inside a PE'd native op needs a boundary.
     * Nothing is lost — it is the path that is about to throw.
     */
    @CompilerDirectives.TruffleBoundary
    private fun mismatch(op: String, type: String): Nothing =
        throw NativeTypeMismatchException("$op expects $type")

    /**
     * Object-form accessors, for the bodies that go through a typed shape.
     *
     * The `as?` is one instanceof on a stable type profile, so partial
     * evaluation folds it; the throw is bounded in [mismatch], which is what
     * keeps `StringConcatHelper` out of the runtime-compiled graph.
     */
    private fun mi(o: Any, op: String): MutableInt =
        o as? MutableInt ?: mismatch(op, "MutableInt")

    private fun mf(o: Any, op: String): MutableFloat =
        o as? MutableFloat ?: mismatch(op, "MutableFloat")

    private fun mb(o: Any, op: String): MutableBool =
        o as? MutableBool ?: mismatch(op, "MutableBool")

    private fun ms(o: Any, op: String): MutableSeq =
        o as? MutableSeq ?: mismatch(op, "MutableSeq")

    private fun mstr(o: Any, op: String): MutableString =
        o as? MutableString ?: mismatch(op, "MutableString")

    private fun mset(o: Any, op: String): MutableSet =
        o as? MutableSet ?: mismatch(op, "MutableSet")

    private fun mmap(o: Any, op: String): MutableMap =
        o as? MutableMap ?: mismatch(op, "MutableMap")

    private fun mdq(o: Any, op: String): MutableDeque =
        o as? MutableDeque ?: mismatch(op, "MutableDeque")

    private fun mby(o: Any, op: String): MutableBytes =
        o as? MutableBytes ?: mismatch(op, "MutableBytes")

    private fun mutInt(a: NativeArgs, op: String): MutableInt =
        a.obj(0) as? MutableInt ?: mismatch(op, "MutableInt")

    private fun mutFloat(a: NativeArgs, op: String): MutableFloat =
        a.obj(0) as? MutableFloat ?: mismatch(op, "MutableFloat")

    private fun mutBool(a: NativeArgs, op: String): MutableBool =
        a.obj(0) as? MutableBool ?: mismatch(op, "MutableBool")

    private fun mutChar(a: NativeArgs, op: String): MutableChar =
        a.obj(0) as? MutableChar ?: mismatch(op, "MutableChar")

    private fun mutStr(a: NativeArgs, op: String): MutableString =
        a.obj(0) as? MutableString ?: mismatch(op, "MutableString")

    private fun mutSeq(a: NativeArgs, op: String): MutableSeq =
        a.obj(0) as? MutableSeq ?: mismatch(op, "MutableSeq")

    private fun mutSet(a: NativeArgs, op: String): MutableSet =
        a.obj(0) as? MutableSet ?: mismatch(op, "MutableSet")

    private fun mutMap(a: NativeArgs, op: String): MutableMap =
        a.obj(0) as? MutableMap ?: mismatch(op, "MutableMap")

    private fun mutDeque(a: NativeArgs, op: String): MutableDeque =
        a.obj(0) as? MutableDeque ?: mismatch(op, "MutableDeque")

    private fun mutBytes(a: NativeArgs, op: String): MutableBytes =
        a.obj(0) as? MutableBytes ?: mismatch(op, "MutableBytes")

    // ── TYPED SCALAR ABI: the receiver arrives as an OPERAND ─────────────────
    //
    // 29 ops in this file were still on the record ABI while 29 others were
    // already typed, so every call in the first group built a `MezzeRecord` for
    // its arguments and read the receiver back out by name in order to pop a
    // deque or read a byte. All 29 map onto shapes that already exist (`OO`,
    // `OB`, `OLO`, `OOB`) — only the registration was missing.
    //
    // These helpers mirror the `NativeArgs` ones above exactly, including
    // `mismatch`, so a wrong receiver produces the SAME error on both paths; the
    // typed path must not be a second, laxer door into the same handler.

    private fun chOf(o: Any, op: String): MutableChar = o as? MutableChar ?: mismatch(op, "MutableChar")
    private fun stOf(o: Any, op: String): MutableString = o as? MutableString ?: mismatch(op, "MutableString")
    private fun sqOf(o: Any, op: String): MutableSeq = o as? MutableSeq ?: mismatch(op, "MutableSeq")
    private fun seOf(o: Any, op: String): MutableSet = o as? MutableSet ?: mismatch(op, "MutableSet")
    private fun mpOf(o: Any, op: String): MutableMap = o as? MutableMap ?: mismatch(op, "MutableMap")
    private fun dqOf(o: Any, op: String): MutableDeque = o as? MutableDeque ?: mismatch(op, "MutableDeque")
    private fun byOf(o: Any, op: String): MutableBytes = o as? MutableBytes ?: mismatch(op, "MutableBytes")

    private fun tCharRead(c: Any): Any = chOf(c, "__native_mut_char_read").get().toString()
    private fun tCharUpper(c: Any): Any { chOf(c, "__native_mut_char_to_upper").toUpper(); return UNIT }
    private fun tCharLower(c: Any): Any { chOf(c, "__native_mut_char_to_lower").toLower(); return UNIT }
    private fun tCharIsDigit(c: Any): Boolean = chOf(c, "__native_mut_char_is_digit").isDigit
    private fun tCharIsLetter(c: Any): Boolean = chOf(c, "__native_mut_char_is_letter").isLetter
    private fun tCharIsWs(c: Any): Boolean = chOf(c, "__native_mut_char_is_whitespace").isWhitespace

    private fun tStrRead(x: Any): Any = stOf(x, "__native_mut_string_read").get()
    private fun tStrClear(x: Any): Any { stOf(x, "__native_mut_string_clear").clear(); return UNIT }
    private fun tStrReverse(x: Any): Any { stOf(x, "__native_mut_string_reverse").reverse(); return UNIT }

    private fun tSeqPop(x: Any): Any = option(sqOf(x, "__native_mut_seq_pop").pop())
    private fun tSeqClear(x: Any): Any { sqOf(x, "__native_mut_seq_clear").clear(); return UNIT }
    private fun tSeqRemove(x: Any, i: Long): Any = option(sqOf(x, "__native_mut_seq_remove").remove(i.toInt()))
    private fun tSeqReverse(x: Any): Any { sqOf(x, "__native_mut_seq_reverse").reverse(); return UNIT }
    private fun tSeqSort(x: Any): Any { sqOf(x, "__native_mut_seq_sort").sort(); return UNIT }

    private fun tSetElements(x: Any): Any = MezzeSeq.fromArray(seOf(x, "__native_mut_set_elements").elements())
    private fun tSetToggle(x: Any, e: Any): Boolean = seOf(x, "__native_mut_set_toggle").toggle(e)

    private fun tMapKeys(x: Any): Any = MezzeSeq.fromArray(mpOf(x, "__native_mut_map_keys").keys())
    private fun tMapValues(x: Any): Any = MezzeSeq.fromArray(mpOf(x, "__native_mut_map_values").values())
    private fun tMapEntries(x: Any): Any = MezzeSeq.fromArray(mpOf(x, "__native_mut_map_entries").entries())

    private fun tDqPopFront(x: Any): Any = option(dqOf(x, "__native_mut_deque_pop_front").popFront())
    private fun tDqPopBack(x: Any): Any = option(dqOf(x, "__native_mut_deque_pop_back").popBack())
    private fun tDqPeekFront(x: Any): Any = option(dqOf(x, "__native_mut_deque_peek_front").peekFront())
    private fun tDqPeekBack(x: Any): Any = option(dqOf(x, "__native_mut_deque_peek_back").peekBack())
    private fun tDqReverse(x: Any): Any { dqOf(x, "__native_mut_deque_reverse").reverse(); return UNIT }
    private fun tDqToSeq(x: Any): Any = MezzeSeq.fromArray(dqOf(x, "__native_mut_deque_to_seq").toArray())

    private fun tBytesGet(x: Any, i: Long): Any {
        val v = byOf(x, "__native_mut_bytes_get").getSafe(i.toInt())
        return if (v == -1) MezzeVariant.none() else MezzeVariant.some(v.toLong())
    }
    private fun tBytesReverse(x: Any): Any { byOf(x, "__native_mut_bytes_reverse").reverse(); return UNIT }
    private fun tBytesFill(x: Any, v: Long): Any { byOf(x, "__native_mut_bytes_fill").fill(v.toByte()); return UNIT }
    private fun tBytesResize(x: Any, n: Long): Any { byOf(x, "__native_mut_bytes_resize").resize(n.toInt()); return UNIT }

    // `MEZZE_NO_MUT_TYPED=1` at BUILD time keeps these 29 ops on the record ABI,
    // which is how the A/B below was taken: the emit decision reads this map while
    // the program is compiled, so one gradle build serves both sides and only the
    // case is rebuilt. Kept because it is the only way to re-measure the move.
    init {
      if (System.getenv("MEZZE_NO_MUT_TYPED") == null) {
        TypedNativeHandlers.registerOO("__native_mut_char_read", ::tCharRead)
        TypedNativeHandlers.registerOO("__native_mut_char_to_upper", ::tCharUpper)
        TypedNativeHandlers.registerOO("__native_mut_char_to_lower", ::tCharLower)
        TypedNativeHandlers.registerOB("__native_mut_char_is_digit", ::tCharIsDigit)
        TypedNativeHandlers.registerOB("__native_mut_char_is_letter", ::tCharIsLetter)
        TypedNativeHandlers.registerOB("__native_mut_char_is_whitespace", ::tCharIsWs)
        TypedNativeHandlers.registerOO("__native_mut_string_read", ::tStrRead)
        TypedNativeHandlers.registerOO("__native_mut_string_clear", ::tStrClear)
        TypedNativeHandlers.registerOO("__native_mut_string_reverse", ::tStrReverse)
        TypedNativeHandlers.registerOO("__native_mut_seq_pop", ::tSeqPop)
        TypedNativeHandlers.registerOO("__native_mut_seq_clear", ::tSeqClear)
        TypedNativeHandlers.registerOLO("__native_mut_seq_remove", ::tSeqRemove)
        TypedNativeHandlers.registerOO("__native_mut_seq_reverse", ::tSeqReverse)
        TypedNativeHandlers.registerOO("__native_mut_seq_sort", ::tSeqSort)
        TypedNativeHandlers.registerOO("__native_mut_set_elements", ::tSetElements)
        TypedNativeHandlers.registerOOB("__native_mut_set_toggle", ::tSetToggle)
        TypedNativeHandlers.registerOO("__native_mut_map_keys", ::tMapKeys)
        TypedNativeHandlers.registerOO("__native_mut_map_values", ::tMapValues)
        TypedNativeHandlers.registerOO("__native_mut_map_entries", ::tMapEntries)
        TypedNativeHandlers.registerOO("__native_mut_deque_pop_front", ::tDqPopFront)
        TypedNativeHandlers.registerOO("__native_mut_deque_pop_back", ::tDqPopBack)
        TypedNativeHandlers.registerOO("__native_mut_deque_peek_front", ::tDqPeekFront)
        TypedNativeHandlers.registerOO("__native_mut_deque_peek_back", ::tDqPeekBack)
        TypedNativeHandlers.registerOO("__native_mut_deque_reverse", ::tDqReverse)
        TypedNativeHandlers.registerOO("__native_mut_deque_to_seq", ::tDqToSeq)
        TypedNativeHandlers.registerOLO("__native_mut_bytes_get", ::tBytesGet)
        TypedNativeHandlers.registerOO("__native_mut_bytes_reverse", ::tBytesReverse)
        TypedNativeHandlers.registerOLO("__native_mut_bytes_fill", ::tBytesFill)
        TypedNativeHandlers.registerOLO("__native_mut_bytes_resize", ::tBytesResize)
      }
    }

    /** `Some v` / `None`, the shape every `get`-like handler returned. */
    private fun option(v: Any?): Any =
        if (v == null) MezzeVariant.none() else MezzeVariant.some(v)

    // ==================== MutInt ====================
    // The cell is always parameter 0; the operand's NAME differs per op
    // (`delta`, `factor`, `divisor`) and the ABI is positional, so the
    // declaration must spell the stdlib's name exactly or the transposition
    // finds no field.

    /**
     * ONE BODY, BOTH REGISTRIES. `NativeOp` publishes the record/boundary path
     * that the interpreter and every un-ported caller use;
     * `TypedNativeHandlers.registerOL` publishes the same function into the
     * `(Object) -> long` shape, which `BytecodeCompiler` emits as
     * `CallNativeOL` — no boundary, nothing packed into an array. 4 196 → 659
     * ps/iter, against 658 for the same loop calling an ordinary Mezze
     * function; see [TypedNativeHandlers.OL].
     *
     * Named rather than written twice on purpose: the existing typed
     * registrations in `NatOps` pass a second lambda for the typed side, which
     * is two bodies to keep in agreement for one op.
     *
     * `MutableInt` is the ONLY receiver class this works for today — it is the
     * only one with no `@TruffleBoundary` on its methods. See
     * [TypedNativeHandlers.OL] for what happened to the others.
     */
    private fun intRead(o: Any): Long =
        (o as? MutableInt ?: mismatch("__native_mut_int_read", "MutableInt")).get()

    private val INT_READ = NativeOp("__native_mut_int_read",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> mi(a.obj(0), "__native_mut_int_read").getValue() }

    /**
     * The typed registrations, by METHOD REFERENCE.
     *
     * A method reference adapts straight to the SAM with primitive parameters
     * and return. A Kotlin function type does not: `(Any) -> Long` is
     * `Function1<Object, java.lang.Long>`, which boxes on every call. Routing
     * these through a `nativeOL(name, p) { ... }` helper that took one measured
     * 13-22x WORSE than the boundary it was removing — `seq::size` 3 926 ->
     * 51 492 ps, `seq::get` 7 204 -> 157 109 — and the same op by method
     * reference is 1 772 ps. So the convenience wrapper is the one thing not
     * to build here.
     */
    init {
        TypedNativeHandlers.registerGrowOL("__native_mut_int_read", ::intRead) { o -> mi(o, "__native_mut_int_read").getValue() }
        TypedNativeHandlers.registerOL("__native_mut_seq_len", ::seqLen)
        TypedNativeHandlers.registerOB("__native_mut_bool_read", ::boolRead)
        TypedNativeHandlers.registerOO("__native_mut_bool_set_false", ::boolSetFalse)
        TypedNativeHandlers.registerOO("__native_mut_bool_set_true", ::boolSetTrue)
        TypedNativeHandlers.registerOO("__native_mut_bool_toggle", ::boolToggle)
        TypedNativeHandlers.registerOBO("__native_mut_bool_write", ::boolWrite)
        TypedNativeHandlers.registerOL("__native_mut_bytes_len", ::bytesLen)
        TypedNativeHandlers.registerOB("__native_mut_deque_is_empty", ::dequeIsEmpty)
        TypedNativeHandlers.registerOL("__native_mut_deque_size", ::dequeSize)
        TypedNativeHandlers.registerODO("__native_mut_float_add", ::floatAdd)
        TypedNativeHandlers.registerODO("__native_mut_float_div", ::floatDiv)
        TypedNativeHandlers.registerODO("__native_mut_float_mul", ::floatMul)
        TypedNativeHandlers.registerOD("__native_mut_float_read", ::floatRead)
        TypedNativeHandlers.registerODO("__native_mut_float_sub", ::floatSub)
        TypedNativeHandlers.registerODO("__native_mut_float_write", ::floatWrite)
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_decr", ::intDecr) { o, v -> mi(o, "__native_mut_int_decr").updateBig(1, v); UNIT }
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_div", ::intDiv) { o, v -> mi(o, "__native_mut_int_div").updateBig(3, v); UNIT }
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_incr", ::intIncr) { o, v -> mi(o, "__native_mut_int_incr").updateBig(0, v); UNIT }
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_mod", ::intMod) { o, v -> mi(o, "__native_mut_int_mod").updateBig(4, v); UNIT }
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_mul", ::intMul) { o, v -> mi(o, "__native_mut_int_mul").updateBig(2, v); UNIT }
        TypedNativeHandlers.registerGrowOLO("__native_mut_int_write", ::intWrite) { o, v -> mi(o, "__native_mut_int_write").updateBig(5, v); UNIT }
        TypedNativeHandlers.registerOOB("__native_mut_map_contains", ::mapContains)
        TypedNativeHandlers.registerOL("__native_mut_map_size", ::mapSize)
        TypedNativeHandlers.registerOLO("__native_mut_seq_get", ::seqGet)
        TypedNativeHandlers.registerOOB("__native_mut_set_contains", ::setContains)
        TypedNativeHandlers.registerOL("__native_mut_set_size", ::setSize)
        TypedNativeHandlers.registerOLO("__native_mut_string_char_at", ::charAt)
        TypedNativeHandlers.registerOL("__native_mut_string_len", ::stringLen)
    }

    private fun intWrite(o: Any, v: Long): Any { mi(o, "__native_mut_int_write").set(v); return UNIT }
    private val INT_WRITE = NativeOp("__native_mut_int_write",
        listOf(Param("n", SlotKind.OBJECT), Param("v", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_write").updateBig(5, a.obj(1)); UNIT }
    private fun intIncr(o: Any, v: Long): Any { mi(o, "__native_mut_int_incr").add(v); return UNIT }
    private val INT_INCR = NativeOp("__native_mut_int_incr",
        listOf(Param("n", SlotKind.OBJECT), Param("delta", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_incr").updateBig(0, a.obj(1)); UNIT }
    private fun intDecr(o: Any, v: Long): Any { mi(o, "__native_mut_int_decr").subtract(v); return UNIT }
    private val INT_DECR = NativeOp("__native_mut_int_decr",
        listOf(Param("n", SlotKind.OBJECT), Param("delta", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_decr").updateBig(1, a.obj(1)); UNIT }
    private fun intMul(o: Any, v: Long): Any { mi(o, "__native_mut_int_mul").multiply(v); return UNIT }
    private val INT_MUL = NativeOp("__native_mut_int_mul",
        listOf(Param("n", SlotKind.OBJECT), Param("factor", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_mul").updateBig(2, a.obj(1)); UNIT }
    private fun intDiv(o: Any, v: Long): Any { mi(o, "__native_mut_int_div").divide(v); return UNIT }
    private val INT_DIV = NativeOp("__native_mut_int_div",
        listOf(Param("n", SlotKind.OBJECT), Param("divisor", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_div").updateBig(3, a.obj(1)); UNIT }
    private fun intMod(o: Any, v: Long): Any { mi(o, "__native_mut_int_mod").mod(v); return UNIT }
    private val INT_MOD = NativeOp("__native_mut_int_mod",
        listOf(Param("n", SlotKind.OBJECT), Param("divisor", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mi(a.obj(0), "__native_mut_int_mod").updateBig(4, a.obj(1)); UNIT }
    /** `expected` BEFORE `new_val` — reversing them swaps the test with the
     *  value written, which still type-checks and still returns a Bool. */
    private val INT_CAS = NativeOp("__native_mut_int_cas",
        listOf(
            Param("n", SlotKind.OBJECT),
            Param("expected", SlotKind.LONG),
            Param("new_val", SlotKind.LONG),
        ), SlotKind.BOOLEAN,
    ) { a -> mutInt(a, "__native_mut_int_cas").compareAndSwapValue(a.obj(1), a.obj(2)) }   // Int values in either form

    // ==================== MutFloat ====================
    private fun floatRead(o: Any): Double { return mf(o, "__native_mut_float_read").get() }
    private val FLOAT_READ = NativeOp("__native_mut_float_read",
        listOf(Param("n", SlotKind.OBJECT)), SlotKind.DOUBLE,
    ) { a -> floatRead(a.obj(0)) }
    private fun floatWrite(o: Any, v: Double): Any { mf(o, "__native_mut_float_write").set(v); return UNIT }
    private val FLOAT_WRITE = NativeOp("__native_mut_float_write",
        listOf(Param("n", SlotKind.OBJECT), Param("v", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> floatWrite(a.obj(0), a.double(1)) }
    private fun floatAdd(o: Any, v: Double): Any { mf(o, "__native_mut_float_add").add(v); return UNIT }
    private val FLOAT_ADD = NativeOp("__native_mut_float_add",
        listOf(Param("n", SlotKind.OBJECT), Param("delta", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> floatAdd(a.obj(0), a.double(1)) }
    private fun floatSub(o: Any, v: Double): Any { mf(o, "__native_mut_float_sub").subtract(v); return UNIT }
    private val FLOAT_SUB = NativeOp("__native_mut_float_sub",
        listOf(Param("n", SlotKind.OBJECT), Param("delta", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> floatSub(a.obj(0), a.double(1)) }
    private fun floatMul(o: Any, v: Double): Any { mf(o, "__native_mut_float_mul").multiply(v); return UNIT }
    private val FLOAT_MUL = NativeOp("__native_mut_float_mul",
        listOf(Param("n", SlotKind.OBJECT), Param("factor", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> floatMul(a.obj(0), a.double(1)) }
    private fun floatDiv(o: Any, v: Double): Any { mf(o, "__native_mut_float_div").divide(v); return UNIT }
    private val FLOAT_DIV = NativeOp("__native_mut_float_div",
        listOf(Param("n", SlotKind.OBJECT), Param("divisor", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> floatDiv(a.obj(0), a.double(1)) }
    // ==================== MutBool ====================
    // The cell's field is `b` here, not `n`.
    private fun boolRead(o: Any): Boolean { return mb(o, "__native_mut_bool_read").get() }
    private val BOOL_READ = NativeOp("__native_mut_bool_read",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> boolRead(a.obj(0)) }
    private fun boolWrite(o: Any, v: Boolean): Any { mb(o, "__native_mut_bool_write").set(v); return UNIT }
    private val BOOL_WRITE = NativeOp("__native_mut_bool_write",
        listOf(Param("b", SlotKind.OBJECT), Param("v", SlotKind.BOOLEAN)), SlotKind.OBJECT,
    ) { a -> boolWrite(a.obj(0), a.bool(1)) }
    private fun boolToggle(o: Any): Any { mb(o, "__native_mut_bool_toggle").toggle(); return UNIT }
    private val BOOL_TOGGLE = NativeOp("__native_mut_bool_toggle",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> boolToggle(a.obj(0)) }
    private fun boolSetTrue(o: Any): Any { mb(o, "__native_mut_bool_set_true").set(true); return UNIT }
    private val BOOL_SET_TRUE = NativeOp("__native_mut_bool_set_true",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> boolSetTrue(a.obj(0)) }
    private fun boolSetFalse(o: Any): Any { mb(o, "__native_mut_bool_set_false").set(false); return UNIT }
    private val BOOL_SET_FALSE = NativeOp("__native_mut_bool_set_false",
        listOf(Param("b", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> boolSetFalse(a.obj(0)) }
    // ==================== MutChar ====================
    // A `Char` VALUE is a one-character String at runtime, so `read` hands back
    // a String and `write` takes one.
    private val CHAR_READ = NativeOp("__native_mut_char_read",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutChar(a, "__native_mut_char_read").get().toString() }

    private val CHAR_WRITE = NativeOp("__native_mut_char_write",
        listOf(Param("c", SlotKind.OBJECT), Param("v", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a ->
        val v = a.string(1)
        if (v.isEmpty()) mismatch("__native_mut_char_write", "a non-empty Char")
        mutChar(a, "__native_mut_char_write").set(v[0])
        UNIT
    }

    private val CHAR_TO_UPPER = NativeOp("__native_mut_char_to_upper",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutChar(a, "__native_mut_char_to_upper").toUpper(); UNIT }

    private val CHAR_TO_LOWER = NativeOp("__native_mut_char_to_lower",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutChar(a, "__native_mut_char_to_lower").toLower(); UNIT }

    private val CHAR_IS_DIGIT = NativeOp("__native_mut_char_is_digit",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mutChar(a, "__native_mut_char_is_digit").isDigit }

    private val CHAR_IS_LETTER = NativeOp("__native_mut_char_is_letter",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mutChar(a, "__native_mut_char_is_letter").isLetter }

    private val CHAR_IS_WHITESPACE = NativeOp("__native_mut_char_is_whitespace",
        listOf(Param("c", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mutChar(a, "__native_mut_char_is_whitespace").isWhitespace }

    // ==================== MutString ====================
    private val STRING_READ = NativeOp("__native_mut_string_read",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_read").get() }

    private val STRING_WRITE = NativeOp("__native_mut_string_write",
        listOf(Param("s", SlotKind.OBJECT), Param("v", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_write").set(a.string(1)); UNIT }

    private fun stringLen(o: Any): Long { return mstr(o, "__native_mut_string_len").length().toLong() }
    private val STRING_LEN = NativeOp("__native_mut_string_len",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> stringLen(a.obj(0)) }
    private val STRING_IS_EMPTY = NativeOp("__native_mut_string_is_empty",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mutStr(a, "__native_mut_string_is_empty").isEmpty }

    /** `suffix` for append, `prefix` for prepend — different names, and the
     *  two ops are otherwise indistinguishable. */
    private val STRING_APPEND = NativeOp("__native_mut_string_append",
        listOf(Param("s", SlotKind.OBJECT), Param("suffix", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_append").append(a.string(1)); UNIT }

    private val STRING_PREPEND = NativeOp("__native_mut_string_prepend",
        listOf(Param("s", SlotKind.OBJECT), Param("prefix", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_prepend").prepend(a.string(1)); UNIT }

    private val STRING_CLEAR = NativeOp("__native_mut_string_clear",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_clear").clear(); UNIT }

    private val STRING_REVERSE = NativeOp("__native_mut_string_reverse",
        listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutStr(a, "__native_mut_string_reverse").reverse(); UNIT }

    private val STRING_INSERT = NativeOp("__native_mut_string_insert",
        listOf(
            Param("s", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("text", SlotKind.OBJECT),
        ), SlotKind.OBJECT,
    ) { a ->
        mutStr(a, "__native_mut_string_insert").insert(a.long(1).toInt(), a.string(2))
        UNIT
    }

    /** `start` BEFORE `end`. */
    private val STRING_DELETE = NativeOp("__native_mut_string_delete",
        listOf(
            Param("s", SlotKind.OBJECT),
            Param("start", SlotKind.LONG),
            Param("end", SlotKind.LONG),
        ), SlotKind.OBJECT,
    ) { a ->
        mutStr(a, "__native_mut_string_delete").delete(a.long(1).toInt(), a.long(2).toInt())
        UNIT
    }

    /**
     * NUL means out of range here, which is the record handler's own
     * convention and is kept rather than improved.
     *
     * EXTRACTED SO IT CAN BE A METHOD REFERENCE on the typed path. It was the
     * only op in `bench/cases/mutabi` left off that path and it was the case's
     * worst row BY FAR on the production target: 19 437 ps/iter against a
     * 771 ps call baseline, and 2.2x its own JVM cost of 8 906. The typed
     * `OLO` shape it needs already existed and six other ops use it.
     *
     * The Option it returns still allocates, and that part is not fixed here —
     * `__native_mut_seq_get` is on the typed path, returns an Option too, and
     * still costs 7 721 on SVM. So the ceiling for this op is about that, not
     * the call baseline.
     */
    private fun charAt(o: Any, v: Long): Any {
        val ch = mstr(o, "__native_mut_string_char_at").charAt(v.toInt())
        return if (ch == '\u0000') MezzeVariant.none() else MezzeVariant.someChar(ch)
    }

    private val STRING_CHAR_AT = NativeOp("__native_mut_string_char_at",
        listOf(Param("s", SlotKind.OBJECT), Param("i", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> charAt(a.obj(0), a.long(1)) }

    private val STRING_SET_CHAR_AT = NativeOp("__native_mut_string_set_char_at",
        listOf(
            Param("s", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("c", SlotKind.OBJECT),
        ), SlotKind.OBJECT,
    ) { a ->
        val v = a.string(2)
        if (v.isEmpty()) mismatch("__native_mut_string_set_char_at", "a non-empty Char")
        mutStr(a, "__native_mut_string_set_char_at").setCharAt(a.long(1).toInt(), v[0])
        UNIT
    }

    // ==================== MutSeq ====================
    private val SEQ_PUSH = NativeOp("__native_mut_seq_push",
        listOf(Param("seq", SlotKind.OBJECT), Param("v", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSeq(a, "__native_mut_seq_push").push(a.obj(1)); UNIT }

    private val SEQ_POP = NativeOp("__native_mut_seq_pop",
        listOf(Param("seq", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutSeq(a, "__native_mut_seq_pop").pop()) }

    private fun seqGet(o: Any, v: Long): Any { return option(ms(o, "__native_mut_seq_get").getSafe(v.toInt())) }
    private val SEQ_GET = NativeOp("__native_mut_seq_get",
        listOf(Param("seq", SlotKind.OBJECT), Param("i", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> seqGet(a.obj(0), a.long(1)) }
    /** `i` BEFORE `v` — swapped, this would index by the value. */
    private val SEQ_SET = NativeOp("__native_mut_seq_set",
        listOf(
            Param("seq", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("v", SlotKind.OBJECT),
        ), SlotKind.BOOLEAN,
    ) { a -> mutSeq(a, "__native_mut_seq_set").setSafe(a.long(1).toInt(), a.obj(2)) }

    private fun seqLen(o: Any): Long =
        (o as? MutableSeq ?: mismatch("__native_mut_seq_len", "MutableSeq")).size().toLong()

    private val SEQ_LEN = NativeOp("__native_mut_seq_len",
        listOf(Param("seq", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> seqLen(a.obj(0)) }

    private val SEQ_CLEAR = NativeOp("__native_mut_seq_clear",
        listOf(Param("seq", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSeq(a, "__native_mut_seq_clear").clear(); UNIT }

    private val SEQ_INSERT = NativeOp("__native_mut_seq_insert",
        listOf(
            Param("seq", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("v", SlotKind.OBJECT),
        ), SlotKind.BOOLEAN,
    ) { a -> mutSeq(a, "__native_mut_seq_insert").insert(a.long(1).toInt(), a.obj(2)) }

    private val SEQ_REMOVE = NativeOp("__native_mut_seq_remove",
        listOf(Param("seq", SlotKind.OBJECT), Param("i", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> option(mutSeq(a, "__native_mut_seq_remove").remove(a.long(1).toInt())) }

    /** The record handler caught `IndexOutOfBoundsException` and returned
     *  false; that is behaviour, not an accident, so it is kept. */
    private val SEQ_SWAP = NativeOp("__native_mut_seq_swap",
        listOf(
            Param("seq", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("j", SlotKind.LONG),
        ), SlotKind.BOOLEAN,
    ) { a ->
        try {
            mutSeq(a, "__native_mut_seq_swap").swap(a.long(1).toInt(), a.long(2).toInt())
            true
        } catch (_: IndexOutOfBoundsException) {
            false
        }
    }

    private val SEQ_REVERSE = NativeOp("__native_mut_seq_reverse",
        listOf(Param("seq", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSeq(a, "__native_mut_seq_reverse").reverse(); UNIT }

    private val SEQ_SORT = NativeOp("__native_mut_seq_sort",
        listOf(Param("seq", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSeq(a, "__native_mut_seq_sort").sort(); UNIT }

    private val SEQ_FILL = NativeOp("__native_mut_seq_fill",
        listOf(Param("seq", SlotKind.OBJECT), Param("v", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSeq(a, "__native_mut_seq_fill").fill(a.obj(1)); UNIT }

    private val SEQ_FILL_RANGE = NativeOp("__native_mut_seq_fill_range",
        listOf(
            Param("seq", SlotKind.OBJECT),
            Param("start", SlotKind.LONG),
            Param("end", SlotKind.LONG),
            Param("v", SlotKind.OBJECT),
        ), SlotKind.OBJECT,
    ) { a ->
        mutSeq(a, "__native_mut_seq_fill_range")
            .fillRange(a.long(1).toInt(), a.long(2).toInt(), a.obj(3))
        UNIT
    }

    /** A constructor: no cell to read, so parameter 0 is the capacity. */
    private val SEQ_WITH_CAPACITY = NativeOp("__native_mut_seq_with_capacity",
        listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> MutableSeq.withCapacity(a.long(0).toInt()) }

    // ==================== MutSet ====================
    // The element's field is `elem` here, where the immutable set natives
    // spell it `x`.
    private val SET_ADD = NativeOp("__native_mut_set_add",
        listOf(Param("set", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSet(a, "__native_mut_set_add").add(a.obj(1)); UNIT }

    private val SET_REMOVE = NativeOp("__native_mut_set_remove",
        listOf(Param("set", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSet(a, "__native_mut_set_remove").remove(a.obj(1)); UNIT }

    private fun setContains(o: Any, v: Any): Boolean { return mset(o, "__native_mut_set_contains").contains(v) }
    private val SET_CONTAINS = NativeOp("__native_mut_set_contains",
        listOf(Param("set", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> setContains(a.obj(0), a.obj(1)) }
    private fun setSize(o: Any): Long { return mset(o, "__native_mut_set_size").size().toLong() }
    private val SET_SIZE = NativeOp("__native_mut_set_size",
        listOf(Param("set", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> setSize(a.obj(0)) }
    private val SET_CLEAR = NativeOp("__native_mut_set_clear",
        listOf(Param("set", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutSet(a, "__native_mut_set_clear").clear(); UNIT }

    private val SET_ELEMENTS = NativeOp("__native_mut_set_elements",
        listOf(Param("set", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> MezzeSeq.fromArray(mutSet(a, "__native_mut_set_elements").elements()) }

    private val SET_TOGGLE = NativeOp("__native_mut_set_toggle",
        listOf(Param("set", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mutSet(a, "__native_mut_set_toggle").toggle(a.obj(1)) }

    private val SET_WITH_CAPACITY = NativeOp("__native_mut_set_with_capacity",
        listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> MutableSet.withCapacity(a.long(0).toInt()) }

    // ==================== MutMap ====================
    // `key` then `value` — and `value` spelled in full, unlike seq's `v`.
    private val MAP_GET = NativeOp("__native_mut_map_get",
        listOf(Param("map", SlotKind.OBJECT), Param("key", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutMap(a, "__native_mut_map_get").get(a.obj(1))) }

    private val MAP_PUT = NativeOp("__native_mut_map_put",
        listOf(
            Param("map", SlotKind.OBJECT),
            Param("key", SlotKind.OBJECT),
            Param("value", SlotKind.OBJECT),
        ), SlotKind.OBJECT,
    ) { a -> mutMap(a, "__native_mut_map_put").put(a.obj(1), a.obj(2)); UNIT }

    private val MAP_REMOVE = NativeOp("__native_mut_map_remove",
        listOf(Param("map", SlotKind.OBJECT), Param("key", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutMap(a, "__native_mut_map_remove").remove(a.obj(1)); UNIT }

    private fun mapContains(o: Any, v: Any): Boolean { return mmap(o, "__native_mut_map_contains").containsKey(v) }
    private val MAP_CONTAINS = NativeOp("__native_mut_map_contains",
        listOf(Param("map", SlotKind.OBJECT), Param("key", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> mapContains(a.obj(0), a.obj(1)) }
    private fun mapSize(o: Any): Long { return mmap(o, "__native_mut_map_size").size().toLong() }
    private val MAP_SIZE = NativeOp("__native_mut_map_size",
        listOf(Param("map", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> mapSize(a.obj(0)) }
    private val MAP_CLEAR = NativeOp("__native_mut_map_clear",
        listOf(Param("map", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutMap(a, "__native_mut_map_clear").clear(); UNIT }

    private val MAP_KEYS = NativeOp("__native_mut_map_keys",
        listOf(Param("map", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> MezzeSeq.fromArray(mutMap(a, "__native_mut_map_keys").keys()) }

    private val MAP_VALUES = NativeOp("__native_mut_map_values",
        listOf(Param("map", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> MezzeSeq.fromArray(mutMap(a, "__native_mut_map_values").values()) }

    private val MAP_ENTRIES = NativeOp("__native_mut_map_entries",
        listOf(Param("map", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> MezzeSeq.fromArray(mutMap(a, "__native_mut_map_entries").entries()) }

    private val MAP_WITH_CAPACITY = NativeOp("__native_mut_map_with_capacity",
        listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> MutableMap.withCapacity(a.long(0).toInt()) }

    // ==================== MutDeque ====================
    // The receiver's field is `deque`, not `d`.
    private val DEQUE_PUSH_FRONT = NativeOp("__native_mut_deque_push_front",
        listOf(Param("deque", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutDeque(a, "__native_mut_deque_push_front").pushFront(a.obj(1)); UNIT }

    private val DEQUE_PUSH_BACK = NativeOp("__native_mut_deque_push_back",
        listOf(Param("deque", SlotKind.OBJECT), Param("elem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutDeque(a, "__native_mut_deque_push_back").pushBack(a.obj(1)); UNIT }

    private val DEQUE_POP_FRONT = NativeOp("__native_mut_deque_pop_front",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutDeque(a, "__native_mut_deque_pop_front").popFront()) }

    private val DEQUE_POP_BACK = NativeOp("__native_mut_deque_pop_back",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutDeque(a, "__native_mut_deque_pop_back").popBack()) }

    private val DEQUE_PEEK_FRONT = NativeOp("__native_mut_deque_peek_front",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutDeque(a, "__native_mut_deque_peek_front").peekFront()) }

    private val DEQUE_PEEK_BACK = NativeOp("__native_mut_deque_peek_back",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> option(mutDeque(a, "__native_mut_deque_peek_back").peekBack()) }

    private fun dequeSize(o: Any): Long { return mdq(o, "__native_mut_deque_size").size().toLong() }
    private val DEQUE_SIZE = NativeOp("__native_mut_deque_size",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> dequeSize(a.obj(0)) }
    private fun dequeIsEmpty(o: Any): Boolean { return mdq(o, "__native_mut_deque_is_empty").isEmpty }
    private val DEQUE_IS_EMPTY = NativeOp("__native_mut_deque_is_empty",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> dequeIsEmpty(a.obj(0)) }
    private val DEQUE_CLEAR = NativeOp("__native_mut_deque_clear",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutDeque(a, "__native_mut_deque_clear").clear(); UNIT }

    private val DEQUE_REVERSE = NativeOp("__native_mut_deque_reverse",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutDeque(a, "__native_mut_deque_reverse").reverse(); UNIT }

    private val DEQUE_TO_SEQ = NativeOp("__native_mut_deque_to_seq",
        listOf(Param("deque", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> MezzeSeq.fromArray(mutDeque(a, "__native_mut_deque_to_seq").toArray()) }

    private val DEQUE_WITH_CAPACITY = NativeOp("__native_mut_deque_with_capacity",
        listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> MutableDeque.withCapacity(a.long(0).toInt()) }

    // ==================== MutBytes ====================
    // A byte is carried as a LONG and narrowed by the handler, which is what
    // the record path did.
    private val BYTES_GET = NativeOp("__native_mut_bytes_get",
        listOf(Param("bytes", SlotKind.OBJECT), Param("i", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a ->
        val v = mutBytes(a, "__native_mut_bytes_get").getSafe(a.long(1).toInt())
        if (v == -1) MezzeVariant.none() else MezzeVariant.some(v.toLong())
    }

    private val BYTES_SET = NativeOp("__native_mut_bytes_set",
        listOf(
            Param("bytes", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("v", SlotKind.LONG),
        ), SlotKind.BOOLEAN,
    ) { a ->
        mutBytes(a, "__native_mut_bytes_set")
            .setSafe(a.long(1).toInt(), a.long(2).toInt())
    }

    private fun bytesLen(o: Any): Long { return mby(o, "__native_mut_bytes_len").length().toLong() }
    private val BYTES_LEN = NativeOp("__native_mut_bytes_len",
        listOf(Param("bytes", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> bytesLen(a.obj(0)) }
    private val BYTES_CLEAR = NativeOp("__native_mut_bytes_clear",
        listOf(Param("bytes", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutBytes(a, "__native_mut_bytes_clear").clear(); UNIT }

    private val BYTES_REVERSE = NativeOp("__native_mut_bytes_reverse",
        listOf(Param("bytes", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> mutBytes(a, "__native_mut_bytes_reverse").reverse(); UNIT }

    private val BYTES_FILL = NativeOp("__native_mut_bytes_fill",
        listOf(Param("bytes", SlotKind.OBJECT), Param("v", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mutBytes(a, "__native_mut_bytes_fill").fill(a.long(1).toByte()); UNIT }

    /** `start`, `end`, THEN the value — the value is last here and second in
     *  `fill`, which is exactly the kind of difference a positional ABI turns
     *  into a silent wrong answer. */
    private val BYTES_FILL_RANGE = NativeOp("__native_mut_bytes_fill_range",
        listOf(
            Param("bytes", SlotKind.OBJECT),
            Param("start", SlotKind.LONG),
            Param("end", SlotKind.LONG),
            Param("v", SlotKind.LONG),
        ), SlotKind.OBJECT,
    ) { a ->
        mutBytes(a, "__native_mut_bytes_fill_range")
            .fillRange(a.long(1).toInt(), a.long(2).toInt(), a.long(3).toByte())
        UNIT
    }

    /** `dest` is parameter 0 and `src` parameter 1, and then the offsets go
     *  SRC before DEST — the opposite of the receiver order. */
    private val BYTES_COPY = NativeOp("__native_mut_bytes_copy",
        listOf(
            Param("dest", SlotKind.OBJECT),
            Param("src", SlotKind.OBJECT),
            Param("src_offset", SlotKind.LONG),
            Param("dest_offset", SlotKind.LONG),
            Param("length", SlotKind.LONG),
        ), SlotKind.OBJECT,
    ) { a ->
        val src = a.obj(1) as? MutableBytes ?: mismatch("__native_mut_bytes_copy", "MutableBytes")
        mutBytes(a, "__native_mut_bytes_copy").copyFromMutable(
            src, a.long(2).toInt(), a.long(3).toInt(), a.long(4).toInt(),
        )
        UNIT
    }

    private val BYTES_RESIZE = NativeOp("__native_mut_bytes_resize",
        listOf(Param("bytes", SlotKind.OBJECT), Param("size", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> mutBytes(a, "__native_mut_bytes_resize").resize(a.long(1).toInt()); UNIT }

    private val BYTES_SLICE = NativeOp("__native_mut_bytes_slice",
        listOf(
            Param("bytes", SlotKind.OBJECT),
            Param("start", SlotKind.LONG),
            Param("end", SlotKind.LONG),
        ), SlotKind.OBJECT,
    ) { a ->
        // A `Bytes`, not the bare array: every bytes operation reads a MezzeBytes.
        com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes(
            mutBytes(a, "__native_mut_bytes_slice").slice(a.long(1).toInt(), a.long(2).toInt()))
    }

    private val BYTES_SWAP = NativeOp("__native_mut_bytes_swap",
        listOf(
            Param("bytes", SlotKind.OBJECT),
            Param("i", SlotKind.LONG),
            Param("j", SlotKind.LONG),
        ), SlotKind.BOOLEAN,
    ) { a ->
        mutBytes(a, "__native_mut_bytes_swap").swap(a.long(1).toInt(), a.long(2).toInt())
    }

    // ── The 31 the 2026-12-20 census found still on CallNativeScalar per element ──────────
    // `bench/cases/mutationops` (generated): MutMap / MutSet ops 31-52 ns a call, cell reads
    // 0.5 ns. Same receiver casts and `mismatch` errors as the NativeArgs bodies above; the
    // receiver classes carry their own boundaries, as for the 29 above. New shapes OLLB, OLOB,
    // OOOO, OLLO, OLOO. MEZZE_NO_TYPED_MUT2=1 at run time = the A side.
    private fun tBytesClear(x: Any): Any { byOf(x, "__native_mut_bytes_clear").clear(); return UNIT }
    private fun tBytesSet(x: Any, i: Long, v: Long): Boolean = byOf(x, "__native_mut_bytes_set").setSafe(i.toInt(), v.toInt())
    private fun tBytesSwap(x: Any, i: Long, j: Long): Boolean = byOf(x, "__native_mut_bytes_swap").swap(i.toInt(), j.toInt())
    private fun tIntCas(x: Any, e: Long, n: Long): Boolean =
        (x as? MutableInt ?: mismatch("__native_mut_int_cas", "MutableInt")).compareAndSwap(e, n)
    private fun tDqClear(x: Any): Any { dqOf(x, "__native_mut_deque_clear").clear(); return UNIT }
    private fun tDqPushBack(x: Any, v: Any): Any { dqOf(x, "__native_mut_deque_push_back").pushBack(v); return UNIT }
    private fun tDqPushFront(x: Any, v: Any): Any { dqOf(x, "__native_mut_deque_push_front").pushFront(v); return UNIT }
    private fun tDqWithCap(n: Long): Any = MutableDeque.withCapacity(n.toInt())
    private fun tSeqFill(x: Any, v: Any): Any { sqOf(x, "__native_mut_seq_fill").fill(v); return UNIT }
    private fun tSeqInsert(x: Any, i: Long, v: Any): Boolean = sqOf(x, "__native_mut_seq_insert").insert(i.toInt(), v)
    private fun tMapClear(x: Any): Any { mpOf(x, "__native_mut_map_clear").clear(); return UNIT }
    private fun tMapGet(x: Any, k: Any): Any = option(mpOf(x, "__native_mut_map_get").get(k))
    private fun tMapPut(x: Any, k: Any, v: Any): Any { mpOf(x, "__native_mut_map_put").put(k, v); return UNIT }
    private fun tMapRemove(x: Any, k: Any): Any { mpOf(x, "__native_mut_map_remove").remove(k); return UNIT }
    private fun tMapWithCap(n: Long): Any = MutableMap.withCapacity(n.toInt())
    private fun tSeqPush(x: Any, v: Any): Any { sqOf(x, "__native_mut_seq_push").push(v); return UNIT }
    private fun tSeqWithCap(n: Long): Any = MutableSeq.withCapacity(n.toInt())
    private fun tSeqSet(x: Any, i: Long, v: Any): Boolean = sqOf(x, "__native_mut_seq_set").setSafe(i.toInt(), v)
    private fun tSetAdd(x: Any, v: Any): Any { seOf(x, "__native_mut_set_add").add(v); return UNIT }
    private fun tSetClear(x: Any): Any { seOf(x, "__native_mut_set_clear").clear(); return UNIT }
    private fun tSetRemove(x: Any, v: Any): Any { seOf(x, "__native_mut_set_remove").remove(v); return UNIT }
    private fun tSetWithCap(n: Long): Any = MutableSet.withCapacity(n.toInt())
    private fun tStrAppend(x: Any, v: Any): Any { stOf(x, "__native_mut_string_append").append(v as String); return UNIT }
    private fun tStrDelete(x: Any, i: Long, j: Long): Any { stOf(x, "__native_mut_string_delete").delete(i.toInt(), j.toInt()); return UNIT }
    private fun tStrInsert(x: Any, i: Long, v: Any): Any { stOf(x, "__native_mut_string_insert").insert(i.toInt(), v as String); return UNIT }
    private fun tStrIsEmpty(x: Any): Boolean = stOf(x, "__native_mut_string_is_empty").isEmpty
    private fun tStrPrepend(x: Any, v: Any): Any { stOf(x, "__native_mut_string_prepend").prepend(v as String); return UNIT }
    private fun tStrWrite(x: Any, v: Any): Any { stOf(x, "__native_mut_string_write").set(v as String); return UNIT }
    private fun tStrSetCharAt(x: Any, i: Long, c: Any): Any {
        val v = c as String
        if (v.isEmpty()) mismatch("__native_mut_string_set_char_at", "a non-empty Char")
        stOf(x, "__native_mut_string_set_char_at").setCharAt(i.toInt(), v[0]); return UNIT
    }
    private fun tCharWrite(x: Any, c: Any): Any {
        val v = c as String
        if (v.isEmpty()) mismatch("__native_mut_char_write", "a non-empty Char")
        chOf(x, "__native_mut_char_write").set(v[0]); return UNIT
    }
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tSeqSwap(x: Any, i: Long, j: Long): Boolean = try {
        sqOf(x, "__native_mut_seq_swap").swap(i.toInt(), j.toInt()); true
    } catch (_: IndexOutOfBoundsException) { false }

    init {
      if (System.getenv("MEZZE_NO_TYPED_MUT2") == null) {
        TypedNativeHandlers.registerOO("__native_mut_bytes_clear", ::tBytesClear)
        TypedNativeHandlers.registerOLLB("__native_mut_bytes_set", ::tBytesSet)
        TypedNativeHandlers.registerOLLB("__native_mut_bytes_swap", ::tBytesSwap)
        TypedNativeHandlers.registerGrowOLLB("__native_mut_int_cas", ::tIntCas) { x, e, n ->
            (x as? MutableInt ?: mismatch("__native_mut_int_cas", "MutableInt")).compareAndSwapValue(e, n)
        }
        TypedNativeHandlers.registerOO("__native_mut_deque_clear", ::tDqClear)
        TypedNativeHandlers.registerOOO("__native_mut_deque_push_back", ::tDqPushBack)
        TypedNativeHandlers.registerOOO("__native_mut_deque_push_front", ::tDqPushFront)
        TypedNativeHandlers.registerLO("__native_mut_deque_with_capacity", ::tDqWithCap)
        TypedNativeHandlers.registerOOO("__native_mut_seq_fill", ::tSeqFill)
        TypedNativeHandlers.registerOLOB("__native_mut_seq_insert", ::tSeqInsert)
        TypedNativeHandlers.registerOO("__native_mut_map_clear", ::tMapClear)
        TypedNativeHandlers.registerOOO("__native_mut_map_get", ::tMapGet)
        TypedNativeHandlers.registerOOOO("__native_mut_map_put", ::tMapPut)
        TypedNativeHandlers.registerOOO("__native_mut_map_remove", ::tMapRemove)
        TypedNativeHandlers.registerLO("__native_mut_map_with_capacity", ::tMapWithCap)
        TypedNativeHandlers.registerOOO("__native_mut_seq_push", ::tSeqPush)
        TypedNativeHandlers.registerLO("__native_mut_seq_with_capacity", ::tSeqWithCap)
        TypedNativeHandlers.registerOLOB("__native_mut_seq_set", ::tSeqSet)
        TypedNativeHandlers.registerOOO("__native_mut_set_add", ::tSetAdd)
        TypedNativeHandlers.registerOO("__native_mut_set_clear", ::tSetClear)
        TypedNativeHandlers.registerOOO("__native_mut_set_remove", ::tSetRemove)
        TypedNativeHandlers.registerLO("__native_mut_set_with_capacity", ::tSetWithCap)
        TypedNativeHandlers.registerOOO("__native_mut_string_append", ::tStrAppend)
        TypedNativeHandlers.registerOLLO("__native_mut_string_delete", ::tStrDelete)
        TypedNativeHandlers.registerOLOO("__native_mut_string_insert", ::tStrInsert)
        TypedNativeHandlers.registerOB("__native_mut_string_is_empty", ::tStrIsEmpty)
        TypedNativeHandlers.registerOOO("__native_mut_string_prepend", ::tStrPrepend)
        TypedNativeHandlers.registerOLOO("__native_mut_string_set_char_at", ::tStrSetCharAt)
        TypedNativeHandlers.registerOOO("__native_mut_char_write", ::tCharWrite)
        TypedNativeHandlers.registerOOO("__native_mut_string_write", ::tStrWrite)
        TypedNativeHandlers.registerOLLB("__native_mut_seq_swap", ::tSeqSwap)
      }
    }

    // ── Batch 3 of the record-ABI census (2026-12-20): the SCALAR-cell conversions ───────
    // Record-ABI only until now (NativeDispatch): a MezzeRecord per call. Declared scalar here
    // with typed shapes, no boundary — a cell allocation the compiler can scalar-replace, like
    // the cheap cell ops above. Same mismatch errors as the record forms. Not here: the
    // collection conversions (an O(n) copy dominates), bool_to_mut (no B->O shape).
    private val INT_TO_MUT = NativeOp("__native_int_to_mut", listOf(Param("n", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> MutableInt(a.obj(0)) }
    private val INT_TO_IMMUT = NativeOp("__native_int_to_immut", listOf(Param("n", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> (a.obj(0) as? MutableInt ?: mismatch("__native_int_to_immut", "MutableInt")).getValue() }
    private val FLOAT_TO_MUT = NativeOp("__native_float_to_mut", listOf(Param("n", SlotKind.DOUBLE)), SlotKind.OBJECT,
    ) { a -> MutableFloat(a.double(0)) }
    private val FLOAT_TO_IMMUT = NativeOp("__native_float_to_immut", listOf(Param("n", SlotKind.OBJECT)), SlotKind.DOUBLE,
    ) { a -> tFloatToImmut(a.obj(0)) }
    private val BOOL_TO_IMMUT = NativeOp("__native_bool_to_immut", listOf(Param("b", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> tBoolToImmut(a.obj(0)) }
    private val STRING_TO_MUT = NativeOp("__native_string_to_mut", listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> tStrToMut(a.obj(0)) }
    private val STRING_TO_IMMUT = NativeOp("__native_string_to_immut", listOf(Param("s", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> tStrToImmut(a.obj(0)) }
    private val STRING_WITH_CAPACITY = NativeOp("__native_string_with_capacity", listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> tStrWithCap(a.long(0)) }
    private val CHAR_TO_MUT = NativeOp("__native_char_to_mut", listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> tCharToMut(a.obj(0)) }
    private val CHAR_TO_IMMUT = NativeOp("__native_char_to_immut", listOf(Param("c", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> tCharToImmut(a.obj(0)) }

    private fun tIntToMut(n: Long): Any = MutableInt(n)
    private fun tIntToImmut(x: Any): Long =
        (x as? MutableInt ?: mismatch("__native_int_to_immut", "MutableInt")).get()
    private fun tFloatToMut(n: Double): Any = MutableFloat(n)
    private fun tFloatToImmut(x: Any): Double =
        (x as? MutableFloat ?: mismatch("__native_float_to_immut", "MutableFloat")).get()
    private fun tBoolToImmut(x: Any): Boolean =
        (x as? MutableBool ?: mismatch("__native_bool_to_immut", "MutableBool")).get()
    // The String conversions stay behind a boundary: inlined, `string_to_mut` measured 25 -> 53 ns
    // a call (2026-12-20) — MutableString's StringBuilder copy compiles worse inline than called.
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tStrToMut(s: Any): Any = MutableString(s as String)
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private fun tStrToImmut(x: Any): Any = stOf(x, "__native_string_to_immut").get()
    private fun tStrWithCap(n: Long): Any = MutableString(n.toInt())
    private fun tCharToMut(c: Any): Any {
        val v = c as String
        if (v.isEmpty()) mismatch("__native_char_to_mut", "a non-empty Char")
        return MutableChar(v[0])
    }
    private fun tCharToImmut(x: Any): Any = chOf(x, "__native_char_to_immut").get().toString()

    init {
      if (System.getenv("MEZZE_NO_TYPED_MUT3") == null) {
        TypedNativeHandlers.registerGrowLO("__native_int_to_mut", ::tIntToMut) { n -> MutableInt(n) }
        TypedNativeHandlers.registerGrowOL("__native_int_to_immut", ::tIntToImmut) { x -> (x as? MutableInt ?: mismatch("__native_int_to_immut", "MutableInt")).getValue() }
        TypedNativeHandlers.registerDO("__native_float_to_mut", ::tFloatToMut)
        TypedNativeHandlers.registerOD("__native_float_to_immut", ::tFloatToImmut)
        TypedNativeHandlers.registerOB("__native_bool_to_immut", ::tBoolToImmut)
        TypedNativeHandlers.registerOO("__native_string_to_mut", ::tStrToMut)
        TypedNativeHandlers.registerOO("__native_string_to_immut", ::tStrToImmut)
        TypedNativeHandlers.registerLO("__native_string_with_capacity", ::tStrWithCap)
        TypedNativeHandlers.registerOO("__native_char_to_mut", ::tCharToMut)
        TypedNativeHandlers.registerOO("__native_char_to_immut", ::tCharToImmut)
      }
    }
}
