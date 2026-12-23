package com.mezze.interpreter

import com.mezze.interpreter.nodes.builtin.dsl.NativeBootstrap
import com.mezze.interpreter.nodes.builtin.dsl.NativeHandlers
import com.mezze.interpreter.nodes.builtin.dsl.TypedNativeHandlers
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The first object-receiver typed shape: `(Object) -> long`, carrying
 * `__native_mut_int_read` past `CallNativeScalar`'s `@TruffleBoundary`.
 *
 * MEASURED on `bench/cases/mutabi` at n=2e7, min of 7, against kernel 2 — the
 * same loop calling an ORDINARY Mezze function, which is the baseline in the
 * same loop regime (kernel 1 fuses and is not a valid baseline, which cost two
 * withdrawn columns in PERF-LOG):
 *
 * | | ps/iter | young GCs |
 * |---|---|---|
 * | kernel | boundary | typed shape | GCs |
 * |---|---|---|---|
 * | 2 ordinary Mezze call | 658 | 642 | 3 |
 * | 3 `read_int` | 4 196 | **640** | 14 → 3 |
 * | 4 `incr` | 4 710 | **774** | 13 → 3 |
 * | 5 `seq::size` | 4 209 | **1 774** | → 3 |
 * | 6 `seq::get` | 7 850 | **5 921** | 19 — it allocates an Option |
 * | 7 `char_at` then unported | 9 692 | 8 906 | PORTED 2026-12-13: see below |
 * | 8 `string_len` | 3 962 | **1 953** | 13 → 3 |
 *
 * `read_int` and `incr` land AT the ordinary-call baseline, 6.6x and 6.1x, with
 * the allocation gone. `nativeCompile` builds and `just native-test` passes.
 *
 * WHY BOTH A VALUE TEST AND A WIRING TEST. The two paths return the SAME
 * value, so a value test cannot tell them apart — it guards correctness and
 * nothing else. The registration is what decides which path the compiler
 * emits, so it needs its own assertion; without one, losing the fast path is
 * silent, which is exactly how the `KnownMutOps` layer managed to be dead from
 * the day it was written.
 */
class ObjectReceiverTypedShapeTest {

    @BeforeEach
    fun setUp() {
        com.mezze.language.typechecker.ModuleResolver.clearCache()
        NativeBootstrap.ensureLoaded()
    }

    /** The wiring: lose this and the op silently returns to the boundary. */
    @Test
    fun `mut_int_read is registered in the OL shape`() {
        assertNotNull(
            TypedNativeHandlers.lookupOL("__native_mut_int_read"),
            "lost the (Object) -> long registration; the op is back on " +
                "CallNativeScalar's boundary and 6.2x slower",
        )
    }

    /** It must ALSO stay on the ordinary registry — the interpreter and every
     *  caller the bytecode compiler does not reach still use that path. */
    @Test
    fun `mut_int_read keeps its ordinary handler too`() {
        assertNotNull(NativeHandlers.handlerOf("__native_mut_int_read"))
    }

    /**
     * The size and length family, all on `OL`. 2.0-2.4x each.
     *
     * An earlier version of this test asserted these were deliberately ABSENT,
     * on the theory that their receiver classes carry `@TruffleBoundary` on
     * their methods. That was WRONG: `MutableSeq.size()`, `getSafe` and
     * `setSafe` are plain field and array access, and the boundaries in those
     * files sit on other methods. What had actually gone wrong was the
     * registration — see the init block in `MutOps`.
     */
    @Test
    fun `the size and length family is on the OL shape`() {
        for (name in listOf(
            "__native_mut_seq_len",
            "__native_mut_string_len",
            "__native_mut_set_size",
            "__native_mut_map_size",
            "__native_mut_deque_size",
            "__native_mut_bytes_len",
        )) {
            assertNotNull(TypedNativeHandlers.lookupOL(name), "$name lost its shape")
        }
    }

    /** The int and float cell updates, on the two-operand shapes. 6.1x. */
    @Test
    fun `the cell updates are on their two-operand shapes`() {
        for (name in listOf(
            "__native_mut_int_write", "__native_mut_int_incr",
            "__native_mut_int_decr", "__native_mut_int_mul",
            "__native_mut_int_div", "__native_mut_int_mod",
            "__native_mut_seq_get",
        )) {
            assertNotNull(TypedNativeHandlers.lookupOLO(name), "$name lost its shape")
        }
        for (name in listOf(
            "__native_mut_float_write", "__native_mut_float_add",
            "__native_mut_float_sub", "__native_mut_float_mul",
            "__native_mut_float_div",
        )) {
            assertNotNull(TypedNativeHandlers.lookupODO(name), "$name lost its shape")
        }
        assertNotNull(TypedNativeHandlers.lookupOD("__native_mut_float_read"))
        assertNotNull(TypedNativeHandlers.lookupOB("__native_mut_bool_read"))
        assertNotNull(TypedNativeHandlers.lookupOBO("__native_mut_bool_write"))
        assertNotNull(TypedNativeHandlers.lookupOO("__native_mut_bool_toggle"))
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_mut_set_contains"))
    }

    /**
     * THE NEGATIVE CONTROL, which is now `string_read` ALONE.
     *
     * `string_char_at` held this role: on no shape, allocating a variant and a
     * String per call, and not moving — 9 692 ps through the boundary against
     * 8 906 with every other op ported. **It was ported on 2026-12-13 and the
     * control was spent deliberately**, because once `ab.sh` could measure SVM
     * it turned out to be the worst row in `mutabi` on the target that ships:
     * 19 437 ps/iter against a 771 ps call baseline, and 2.2x its own JVM cost.
     * Keeping an op that slow in order to preserve a control for a concluded
     * experiment is the wrong trade; the experiment's numbers are preserved in
     * this file's header and in PERF-LOG, which is what a concluded control is
     * for.
     *
     * `__native_mut_string_read` still carries the role: it is on no shape, so
     * if a future measurement credits the typed shape with something, this
     * assertion still says what an unported op looks like.
     */
    @Test
    fun `an unported op stays on no shape`() {
        assertNull(
            TypedNativeHandlers.lookupOL("__native_mut_string_read"),
            "string_read gained a shape — the negative control is gone and the " +
                "typed-shape measurements have nothing left to be read against",
        )
    }

    /**
     * `char_at`'s wiring. Lose it and the op returns to `CallNativeScalar`'s
     * boundary, which measured 19 437 ps on SVM against 9 502 on the shape —
     * 2.05x — and 8 906 against 6 326 on the JVM.
     *
     * The floor is NOT the call baseline, and the test says so rather than
     * implying a better number is available: the op allocates a variant and a
     * String per call, and `__native_mut_seq_get` — typed, also returning an
     * Option — sits at 7 701 on SVM. Removing the Option is a different change.
     */
    @Test
    fun `mut_string_char_at is registered in the OLO shape`() {
        assertNotNull(
            TypedNativeHandlers.lookupOLO("__native_mut_string_char_at"),
            "lost the (Object, long) -> Object registration; char_at is back on " +
                "CallNativeScalar's boundary and 2.05x slower on SVM",
        )
    }

    /** It must also stay on the ordinary registry, like every other port. */
    @Test
    fun `mut_string_char_at keeps its ordinary handler too`() {
        assertNotNull(NativeHandlers.handlerOf("__native_mut_string_char_at"))
    }

    /**
     * THE VALUE, IN A LOOP, INCLUDING THE OUT-OF-RANGE CONVENTION — which is
     * the part a port can silently change. The old op read its receiver and
     * index out of a `NativeArgs`; the typed one takes them as positional
     * parameters, so getting the order wrong would index the string by the
     * character and still typecheck. A NUL from `charAt` means out of range and
     * becomes `None`, which is the record handler's convention and is kept.
     *
     * 'c' is at index 2 of "abcde" and `char::to_int` makes it 99, so the value
     * proves the parameters did not swap; index 99 returns `None` and adds 1000,
     * proving the NUL convention survived. 99 x 99 + 1000 = 10 801.
     *
     * UNLIKE a `@Cached` specialisation, this IS reachable from
     * `MezzeTestHelper.run`: the typed shape is chosen by the BYTECODE COMPILER
     * when it emits the call, not by a Truffle specialisation that only arms
     * under the JIT, so the interpreter executes whichever path was emitted.
     *
     * VERIFIED ARMED by making `charAt` return `None` unconditionally: exactly
     * TWO tests of 93 failed — this one (10 801 against 100 000, every lookup
     * missing) and `MutationRuntimeTest.test MutString char_at` (98 against -1).
     *
     * WHICH MEANS THE OVERLAP IS WORTH STATING: that existing test is a SINGLE
     * call and it caught the same break, so a loop is NOT what makes the
     * compiler emit the typed shape — any call it reaches gets it, and an
     * earlier draft of this comment claimed otherwise. What this case adds over
     * the existing one is the OUT-OF-RANGE half, which nothing covered for the
     * mut op (`StringIntegrationTest` covers it for `str::char_at`, a different
     * native), plus the loop regime the benchmark actually measures. The
     * REGISTRATION test above is the genuinely new guard: no value test can see
     * which of the two paths produced the answer.
     */
    @Test
    fun `char_at indexes correctly and reports out of range in a compiled loop`() {
        assertEquals(
            10801L,
            MezzeTestHelper.run(
                """
                use std::effects::mutation::{ LocalMut, string_to_mut, string_char_at }
                use std::char

                let main = {} -> perform LocalMut in do
                  let s = string_to_mut { s = "abcde" }
                  let hit = { i } ->
                    match string_char_at { s = s, i = i } is
                      Some { val } -> char::to_int { c = val }
                      None -> 1000
                  let go = { i, acc } ->
                    if i <= 0 then acc
                    else go { i = i - 1, acc = acc + hit { i = 2 } }
                  go { i = 99, acc = 0 } + hit { i = 99 }

                main {}
                """.trimIndent(),
            ),
        )
    }

    /** The value, through the path the bytecode compiler actually emits. */
    @Test
    fun `read_int returns the cell's value`() {
        assertEquals(
            4242L,
            MezzeTestHelper.run(
                """
                use std::effects::mutation::{ LocalMut, int_to_mut, read_int, write_int }

                let main = {} -> perform LocalMut in do
                  let c = int_to_mut { n = 0 }
                  write_int { n = c, v = 4242 }
                  read_int { n = c }

                main {}
                """.trimIndent(),
            ),
        )
    }

    /** And in a loop, which is where the shape is emitted and the win is. */
    @Test
    fun `read_int is correct when the loop around it is compiled`() {
        assertEquals(
            7000L,
            MezzeTestHelper.run(
                """
                use std::effects::mutation::{ LocalMut, int_to_mut, read_int }

                let main = {} -> perform LocalMut in do
                  let c = int_to_mut { n = 7 }
                  let go = { i, acc } ->
                    if i <= 0 then acc
                    else go { i = i - 1, acc = acc + read_int { n = c } }
                  go { i = 1000, acc = 0 }

                main {}
                """.trimIndent(),
            ),
        )
    }

    /** Every `Frac` op: off CallNativeScalar's boxed Object[] onto a typed shape (2026-12-20). */
    @Test
    fun `the frac family is on its typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupLLO("__native_make_frac"))
        for (n in listOf("__native_int_to_frac", "__native_nat_to_frac")) assertNotNull(TypedNativeHandlers.lookupLO(n), n)
        for (n in listOf("__native_frac_numerator", "__native_frac_denominator")) assertNotNull(TypedNativeHandlers.lookupOL(n), n)
        for (n in listOf("__native_frac_add", "__native_frac_subtract", "__native_frac_multiply", "__native_frac_divide"))
            assertNotNull(TypedNativeHandlers.lookupOOO(n), n)
        for (n in listOf("__native_negate_frac", "__native_abs_frac", "__native_reduce_frac", "__native_frac_to_str"))
            assertNotNull(TypedNativeHandlers.lookupOO(n), n)
        for (n in listOf("__native_frac_equals", "__native_frac_less_than", "__native_frac_greater_than"))
            assertNotNull(TypedNativeHandlers.lookupOOB(n), n)
        assertNotNull(TypedNativeHandlers.lookupOD("__native_frac_to_float"))
    }

    /** The six natives the MEZZE_LOG_SCALAR_NATIVE census found called per element generically. */
    @Test
    fun `the census natives are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupDDDD("__native_float_clamp"))
        assertNotNull(TypedNativeHandlers.lookupDO("__native_float_to_int"))
        assertNotNull(TypedNativeHandlers.lookupDO("__native_float_to_frac"))
        assertNotNull(TypedNativeHandlers.lookupLO("__native_int_to_nat"))
        assertNotNull(TypedNativeHandlers.lookupOO("__native_int_from_string"))
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_list_cons"))
    }

    /** The Instant / Duration core the census found on the generic call (2026-12-20). */
    @Test
    fun `the datetime core is on typed shapes`() {
        for (n in listOf("instant_encode", "duration_encode", "instant_decode", "duration_decode", "zone_decode", "zone_of"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupLO("__native_instant_from_millis"), "instant_from_millis")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_instant_to_millis"), "instant_to_millis")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_instant_to_seconds"), "instant_to_seconds")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_instant_nano_of_second"), "instant_nano_of_second")
        assertNotNull(TypedNativeHandlers.lookupLLO("__native_instant_from_seconds_nanos"), "instant_from_seconds_nanos")
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_instant_add"), "instant_add")
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_instant_sub_duration"), "instant_sub_duration")
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_instant_diff"), "instant_diff")
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_instant_after"), "instant_after")
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_instant_before"), "instant_before")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_nanos"), "duration_from_nanos")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_millis"), "duration_from_millis")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_seconds"), "duration_from_seconds")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_minutes"), "duration_from_minutes")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_hours"), "duration_from_hours")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_duration_from_days"), "duration_from_days")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_duration_to_nanos"), "duration_to_nanos")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_duration_to_millis"), "duration_to_millis")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_duration_to_seconds"), "duration_to_seconds")
        assertNotNull(TypedNativeHandlers.lookupOB("__native_duration_is_negative"), "duration_is_negative")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_duration_abs"), "duration_abs")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_duration_negate"), "duration_negate")
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_duration_add"), "duration_add")
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_duration_sub"), "duration_sub")
    }

    @Test
    fun `nat and char from_int are on the LO shape`() {
        assertNotNull(TypedNativeHandlers.lookupLO("__native_nat_from_int"))
        assertNotNull(TypedNativeHandlers.lookupLO("__native_char_from_int"))
    }

    /** The 31 mutation natives the 2026-12-20 census found on the generic call per element. */
    @Test
    fun `the mutation census natives are on typed shapes`() {
        val want = mapOf(
            "bytes_set" to "OLLB", "bytes_swap" to "OLLB", "int_cas" to "OLLB", "seq_swap" to "OLLB",
            "seq_insert" to "OLOB", "seq_set" to "OLOB", "map_put" to "OOOO", "string_delete" to "OLLO",
            "string_insert" to "OLOO", "string_set_char_at" to "OLOO", "string_is_empty" to "OB",
            "deque_with_capacity" to "LO", "map_with_capacity" to "LO", "seq_with_capacity" to "LO", "set_with_capacity" to "LO",
            "bytes_clear" to "OO", "deque_clear" to "OO", "map_clear" to "OO", "set_clear" to "OO",
        ) + listOf("deque_push_back", "deque_push_front", "seq_fill", "map_get", "map_remove", "seq_push",
            "set_add", "set_remove", "string_append", "string_prepend", "char_write", "string_write").associateWith { "OOO" }
        for ((op, shape) in want) {
            val n = "__native_mut_$op"
            val found = when (shape) {
                "OLLB" -> TypedNativeHandlers.lookupOLLB(n); "OLOB" -> TypedNativeHandlers.lookupOLOB(n)
                "OOOO" -> TypedNativeHandlers.lookupOOOO(n); "OLLO" -> TypedNativeHandlers.lookupOLLO(n)
                "OLOO" -> TypedNativeHandlers.lookupOLOO(n); "OB" -> TypedNativeHandlers.lookupOB(n)
                "LO" -> TypedNativeHandlers.lookupLO(n); "OO" -> TypedNativeHandlers.lookupOO(n)
                else -> TypedNativeHandlers.lookupOOO(n)
            }
            assertNotNull(found, "$op not on $shape")
        }
    }

    /** TVar / STM / Atom natives the record-ABI census found per element (2026-12-20). */
    @Test
    fun `the concurrency natives are on typed shapes`() {
        for (n in listOf("tvar_new", "tvar_deref", "stm_read", "atom_new", "atom_deref"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_stm_write"))
    }

    /** Batch 2 of the record-ABI census: the datetime getters, format/parse, zones (2026-12-20). */
    @Test
    fun `the datetime record-ABI natives are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupZ("__native_zone_utc"))
        assertNotNull(TypedNativeHandlers.lookupZ("__native_instant_now"))
        assertNotNull(TypedNativeHandlers.lookupZ("__native_duration_monotonic"))
        for (g in listOf("year", "month", "day", "hour", "minute", "second", "nanos"))
            assertNotNull(TypedNativeHandlers.lookupOOL("__native_${g}_of"), g)
        assertNotNull(TypedNativeHandlers.lookupOOOO("__native_datetime_format"))
        assertNotNull(TypedNativeHandlers.lookupOOOO("__native_datetime_parse"))
        assertNotNull(TypedNativeHandlers.lookupOO("__native_zone_encode"))
        assertNotNull(TypedNativeHandlers.lookupOO("__native_zone_id"))
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_zone_offset_at"))
    }

    /** Batch 3 of the record-ABI census: the scalar-cell conversions (2026-12-20). */
    @Test
    fun `the scalar-cell conversions are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupLO("__native_int_to_mut"))
        assertNotNull(TypedNativeHandlers.lookupOL("__native_int_to_immut"))
        assertNotNull(TypedNativeHandlers.lookupDO("__native_float_to_mut"))
        assertNotNull(TypedNativeHandlers.lookupOD("__native_float_to_immut"))
        assertNotNull(TypedNativeHandlers.lookupOB("__native_bool_to_immut"))
        for (n in listOf("string_to_mut", "string_to_immut", "char_to_mut", "char_to_immut"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupLO("__native_string_with_capacity"))
    }

    /** Batch 4 of the record-ABI census: the parsers (2026-12-20). */
    @Test
    fun `the parsers are on typed shapes`() {
        for (n in listOf("float_from_string", "nat_from_string", "char_from_string"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupDO("__native_nat_from_float"))
    }

    /** Batch 5 of the record-ABI census: the async primitives (2026-12-20). */
    @Test
    fun `the async primitives are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupZ("__native_channel_make"), "channel_make")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_channel_make_buffered"), "channel_make_buffered")
        assertNotNull(TypedNativeHandlers.lookupOB("__native_channel_is_closed"), "channel_is_closed")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_channel_try_recv"), "channel_try_recv")
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_channel_try_send"), "channel_try_send")
        assertNotNull(TypedNativeHandlers.lookupZ("__native_mutex_new"), "mutex_new")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_mutex_lock"), "mutex_lock")
        assertNotNull(TypedNativeHandlers.lookupOB("__native_mutex_try_lock"), "mutex_try_lock")
        assertNotNull(TypedNativeHandlers.lookupOB("__native_mutex_is_held_by_current_thread"), "mutex_is_held_by_current_thread")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_semaphore_new"), "semaphore_new")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_semaphore_acquire"), "semaphore_acquire")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_semaphore_release"), "semaphore_release")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_semaphore_available"), "semaphore_available")
        assertNotNull(TypedNativeHandlers.lookupOB("__native_semaphore_try_acquire"), "semaphore_try_acquire")
        assertNotNull(TypedNativeHandlers.lookupZ("__native_waitgroup_new"), "waitgroup_new")
        assertNotNull(TypedNativeHandlers.lookupOLO("__native_waitgroup_add"), "waitgroup_add")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_waitgroup_get_count"), "waitgroup_get_count")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_waitgroup_wait"), "waitgroup_wait")
        assertNotNull(TypedNativeHandlers.lookupLO("__native_latch_new"), "latch_new")
        assertNotNull(TypedNativeHandlers.lookupOO("__native_latch_count_down"), "latch_count_down")
        assertNotNull(TypedNativeHandlers.lookupOL("__native_latch_get_count"), "latch_get_count")
    }

    /** Batch 6 of the record-ABI census: promises and reference equality (2026-12-20). */
    @Test
    fun `the promise natives are on typed shapes`() {
        for (n in listOf("promise_inspect", "promise_await_result", "promise_succeed"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_ref_eq"))
        assertNotNull(TypedNativeHandlers.lookupOOB("__native_ref_neq"))
        assertNotNull(TypedNativeHandlers.lookupOOOB("__native_atom_cas"))
        assertNotNull(TypedNativeHandlers.lookupOLB("__native_waitgroup_wait_timeout"))
        for (n in listOf("agent_new", "agent_deref", "agent_error")) assertNotNull(TypedNativeHandlers.lookupOO("__native_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_agent_restart"))
        assertNotNull(TypedNativeHandlers.lookupOLLO("__native_scripted_next"), "scripted_next")
    }

    /** The string natives declared scalar with no typed handler, and the URL component codec (2026-12-21). */
    @Test
    fun `the string natives are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupOLLO("__native_string_substring"))
        for (n in listOf("index_of", "last_index_of")) assertNotNull(TypedNativeHandlers.lookupOOO("__native_string_$n"), n)
        for (n in listOf("contains", "starts_with", "ends_with")) assertNotNull(TypedNativeHandlers.lookupOOB("__native_string_$n"), n)
        for (n in listOf("to_upper", "to_lower", "trim", "trim_start", "trim_end", "reverse"))
            assertNotNull(TypedNativeHandlers.lookupOO("__native_string_$n"), n)
        for (n in listOf("replace", "replace_all")) assertNotNull(TypedNativeHandlers.lookupOOOO("__native_string_$n"), n)
        assertNotNull(TypedNativeHandlers.lookupOLO("__native_string_repeat"))
        for (n in listOf("encode", "decode")) assertNotNull(TypedNativeHandlers.lookupOO("__native_url_${n}_component"), n)
    }

    /** atom reset / swap: guest calls (watchers, f) through an uncached IndirectCallNode (2026-12-21). */
    @Test
    fun `atom reset and swap are on typed shapes`() {
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_atom_reset"))
        assertNotNull(TypedNativeHandlers.lookupOOO("__native_atom_swap"))
        for (n in listOf("reset_validated", "swap_validated", "get_and_swap_validated"))
            assertNotNull(TypedNativeHandlers.lookupOOO("__native_atom_$n"), n)
        for (n in listOf("swap_with", "swap_with_validated"))
            assertNotNull(TypedNativeHandlers.lookupOOOO("__native_atom_$n"), n)
    }
}
