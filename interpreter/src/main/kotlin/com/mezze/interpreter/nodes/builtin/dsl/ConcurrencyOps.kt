package com.mezze.interpreter.nodes.builtin.dsl

import com.mezze.interpreter.nodes.builtin.effects.TaskNatives

import com.mezze.interpreter.nodes.builtin.concurrency.ConcurrencyNatives
import com.mezze.language.truffleir.SlotKind

/**
 * TVar / STM / Atom natives in DSL (scalar-ABI) form, with typed shapes.
 *
 * WHY. They were RECORD-ABI only (NativeDispatch): every call built a `MezzeRecord` for its
 * arguments and dispatched through `CallNativeRecord`, a boundary — invisible to the first
 * MEZZE_LOG_SCALAR_NATIVE census, which counted only the scalar call. The record-ABI census
 * (2026-12-20) found these per element in `bench/cases/stmops` and `atomops`: `atom::deref`
 * 7.7 ns, `stm::deref` 10.2 ns a call. The record forms stay registered in NativeDispatch.
 *
 * `atom_reset` / `atom_swap` were left out (guest watchers "need a call node") until 2026-12-21: an
 * uncached IndirectCallNode behind the boundary serves (`atom_swap_with` still record-ABI); `atom_cas` is three objects to a Bool (no shape yet).
 *
 * MEZZE_NO_TYPED_CONC=1 at run time = the A side (the typed registrations; the scalar-ABI
 * declarations stay, so A is the generic scalar call, not the record call).
 */
object ConcurrencyOps {
    /** Forces class load when referenced; used by NativeBootstrap. */
    @JvmField val MARKER: Unit = Unit

    private val TVAR_NEW = NativeOp("__native_tvar_new",
        listOf(Param("init", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.tvarNewT(a.obj(0)) }

    private val TVAR_DEREF = NativeOp("__native_tvar_deref",
        listOf(Param("var", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.tvarDerefT(a.obj(0)) }

    private val STM_READ = NativeOp("__native_stm_read",
        listOf(Param("var", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.stmReadT(a.obj(0)) }

    private val STM_WRITE = NativeOp("__native_stm_write",
        listOf(Param("var", SlotKind.OBJECT), Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.stmWriteT(a.obj(0), a.obj(1)) }

    private val ATOM_NEW = NativeOp("__native_atom_new",
        listOf(Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomNewT(a.obj(0)) }

    private val ATOM_DEREF = NativeOp("__native_atom_deref",
        listOf(Param("atom", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomDerefT(a.obj(0)) }


    // ── Batch 5 of the record-ABI census (2026-12-20): channel / mutex / semaphore / waitgroup /
    // latch. All were record-ABI only. waitgroup_wait_timeout ((O, L) -> Bool) has no shape yet.
    private val CHANNEL_MAKE = NativeOp("__native_channel_make",
        listOf(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.channelMakeT() }
    private val CHANNEL_MAKE_BUFFERED = NativeOp("__native_channel_make_buffered",
        listOf(Param("capacity", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.channelMakeBufferedT(a.long(0)) }
    private val CHANNEL_IS_CLOSED = NativeOp("__native_channel_is_closed",
        listOf(Param("ch", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.channelIsClosedT(a.obj(0)) }
    private val CHANNEL_TRY_RECV = NativeOp("__native_channel_try_recv",
        listOf(Param("ch", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.channelTryRecvT(a.obj(0)) }
    private val CHANNEL_TRY_SEND = NativeOp("__native_channel_try_send",
        listOf(Param("ch", SlotKind.OBJECT), Param("val", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.channelTrySendT(a.obj(0), a.obj(1)) }
    private val MUTEX_NEW = NativeOp("__native_mutex_new",
        listOf(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.mutexNewT() }
    private val MUTEX_LOCK = NativeOp("__native_mutex_lock",
        listOf(Param("mutex", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.mutexLockT(a.obj(0)) }
    private val MUTEX_TRY_LOCK = NativeOp("__native_mutex_try_lock",
        listOf(Param("mutex", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.mutexTryLockT(a.obj(0)) }
    private val MUTEX_IS_HELD_BY_CURRENT_THREAD = NativeOp("__native_mutex_is_held_by_current_thread",
        listOf(Param("mutex", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.mutexIsHeldByCurrentThreadT(a.obj(0)) }
    private val SEMAPHORE_NEW = NativeOp("__native_semaphore_new",
        listOf(Param("permits", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.semaphoreNewT(a.long(0)) }
    private val SEMAPHORE_ACQUIRE = NativeOp("__native_semaphore_acquire",
        listOf(Param("sem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.semaphoreAcquireT(a.obj(0)) }
    private val SEMAPHORE_RELEASE = NativeOp("__native_semaphore_release",
        listOf(Param("sem", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.semaphoreReleaseT(a.obj(0)) }
    private val SEMAPHORE_AVAILABLE = NativeOp("__native_semaphore_available",
        listOf(Param("sem", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> ConcurrencyNatives.semaphoreAvailableT(a.obj(0)) }
    private val SEMAPHORE_TRY_ACQUIRE = NativeOp("__native_semaphore_try_acquire",
        listOf(Param("sem", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.semaphoreTryAcquireT(a.obj(0)) }
    private val WAITGROUP_NEW = NativeOp("__native_waitgroup_new",
        listOf(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.waitgroupNewT() }
    private val WAITGROUP_ADD = NativeOp("__native_waitgroup_add",
        listOf(Param("wg", SlotKind.OBJECT), Param("delta", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.waitgroupAddT(a.obj(0), a.long(1)) }
    private val WAITGROUP_GET_COUNT = NativeOp("__native_waitgroup_get_count",
        listOf(Param("wg", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> ConcurrencyNatives.waitgroupGetCountT(a.obj(0)) }
    private val WAITGROUP_WAIT = NativeOp("__native_waitgroup_wait",
        listOf(Param("wg", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.waitgroupWaitT(a.obj(0)) }
    // Cancellation tokens (2026-12-22): `is_token_cancelled` read 6 917 ps an iteration in a hot loop
    // (bench/cases/asynccancel k3, control 420) — a record per call and CallNativeRecord's boundary for one
    // volatile read. `check_cancelled` is what a long-running task calls per unit of work.
    private val CTOKEN_NEW = NativeOp("__native_cancellation_token_new",
        emptyList(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.cancellationTokenNewT() }
    private val CTOKEN_IS_CANCELLED = NativeOp("__native_cancellation_token_is_cancelled",
        listOf(Param("token", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.cancellationTokenIsCancelledT(a.obj(0)) }
    private val CTOKEN_GET_REASON = NativeOp("__native_cancellation_token_get_reason",
        listOf(Param("token", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.cancellationTokenGetReasonT(a.obj(0)) }
    private val CTOKEN_THROW_IF_CANCELLED = NativeOp("__native_cancellation_token_throw_if_cancelled",
        listOf(Param("token", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.cancellationTokenThrowIfCancelledT(a.obj(0)) }

    // OptimisticSTM's per-transaction bracket (2026-12-22): every `atomically` ran all three on the record ABI —
    // a record built per call behind a boundary (stmcore census: 1 each per transaction).
    private val STM_BEGIN_TRANSACTION = NativeOp("__native_stm_begin_transaction",
        listOf(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.stmBeginTransactionT() }
    private val STM_COMMIT_TRANSACTION = NativeOp("__native_stm_commit_transaction",
        listOf(), SlotKind.OBJECT,
    ) { _ -> ConcurrencyNatives.stmCommitTransactionT() }
    private val STM_CHECK_AND_CLEAR_RETRY_FLAG = NativeOp("__native_stm_check_and_clear_retry_flag",
        listOf(), SlotKind.BOOLEAN,
    ) { _ -> ConcurrencyNatives.stmCheckAndClearRetryFlagT() }

    private val SCOPE_IS_CANCELLED = NativeOp("__native_async_scope_is_cancelled",
        listOf(Param("sc", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.scopeIsCancelledT(a.obj(0)) }
    private val SCOPE_GET_TOKEN = NativeOp("__native_async_scope_get_token",
        listOf(Param("sc", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.scopeGetTokenT(a.obj(0)) }

    private val LATCH_NEW = NativeOp("__native_latch_new",
        listOf(Param("count", SlotKind.LONG)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.latchNewT(a.long(0)) }
    private val LATCH_COUNT_DOWN = NativeOp("__native_latch_count_down",
        listOf(Param("latch", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.latchCountDownT(a.obj(0)) }
    private val LATCH_GET_COUNT = NativeOp("__native_latch_get_count",
        listOf(Param("latch", SlotKind.OBJECT)), SlotKind.LONG,
    ) { a -> ConcurrencyNatives.latchGetCountT(a.obj(0)) }


    // ── Batch 6 of the record-ABI census (2026-12-20): promises, and reference equality ──────
    private val PROMISE_INSPECT = NativeOp("__native_promise_inspect", listOf(Param("p", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.promiseInspectT(a.obj(0)) }
    private val PROMISE_AWAIT_RESULT = NativeOp("__native_promise_await_result", listOf(Param("p", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.promiseAwaitResultT(a.obj(0)) }
    private val PROMISE_SUCCEED = NativeOp("__native_promise_succeed", listOf(Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> com.mezze.interpreter.nodes.builtin.effects.AsyncNatives.promiseSucceedT(a.obj(0)) }
    private val REF_EQ = NativeOp("__native_ref_eq", listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { a -> a.obj(0) === a.obj(1) }
    private val REF_NEQ = NativeOp("__native_ref_neq", listOf(Param("l", SlotKind.OBJECT), Param("r", SlotKind.OBJECT)), SlotKind.BOOLEAN, pure = true,
    ) { a -> a.obj(0) !== a.obj(1) }
    // Reference identity: plain compares, no boundary.
    private fun refEqT(l: Any, r: Any): Boolean = l === r
    private fun refNeqT(l: Any, r: Any): Boolean = l !== r

    // atom_cas (3 objects -> Bool) and waitgroup_wait_timeout ((O, L) -> Bool), with their shapes.
    // reset / swap (2026-12-21): the guest calls (watchers, swap's f) go through an uncached
    // IndirectCallNode behind the boundary. MEZZE_NO_TYPED_ATOM2=1 at run time = the A side.
    private val ATOM_RESET = NativeOp("__native_atom_reset",
        listOf(Param("atom", SlotKind.OBJECT), Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomResetT(a.obj(0), a.obj(1)) }
    private val ATOM_SWAP = NativeOp("__native_atom_swap",
        listOf(Param("atom", SlotKind.OBJECT), Param("f", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomSwapT(a.obj(0), a.obj(1)) }
    // The validated ops and swap_with (2026-12-21): same uncached-call-node arrangement as reset / swap.
    private val ATOM_RESET_VALIDATED = NativeOp("__native_atom_reset_validated",
        listOf(Param("atom", SlotKind.OBJECT), Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomResetValidatedT(a.obj(0), a.obj(1)) }
    private val ATOM_SWAP_VALIDATED = NativeOp("__native_atom_swap_validated",
        listOf(Param("atom", SlotKind.OBJECT), Param("f", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomSwapValidatedT(a.obj(0), a.obj(1)) }
    private val ATOM_GET_AND_SWAP_VALIDATED = NativeOp("__native_atom_get_and_swap_validated",
        listOf(Param("atom", SlotKind.OBJECT), Param("f", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomGetAndSwapValidatedT(a.obj(0), a.obj(1)) }
    private val ATOM_SWAP_WITH = NativeOp("__native_atom_swap_with",
        listOf(Param("atom", SlotKind.OBJECT), Param("f", SlotKind.OBJECT), Param("arg", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomSwapWithT(a.obj(0), a.obj(1), a.obj(2)) }
    private val ATOM_SWAP_WITH_VALIDATED = NativeOp("__native_atom_swap_with_validated",
        listOf(Param("atom", SlotKind.OBJECT), Param("f", SlotKind.OBJECT), Param("arg", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.atomSwapWithValidatedT(a.obj(0), a.obj(1), a.obj(2)) }
    private val ATOM_CAS = NativeOp("__native_atom_cas",
        listOf(Param("atom", SlotKind.OBJECT), Param("expected", SlotKind.OBJECT), Param("new", SlotKind.OBJECT)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.atomCasT(a.obj(0), a.obj(1), a.obj(2)) }
    private val WAITGROUP_WAIT_TIMEOUT = NativeOp("__native_waitgroup_wait_timeout",
        listOf(Param("wg", SlotKind.OBJECT), Param("ms", SlotKind.LONG)), SlotKind.BOOLEAN,
    ) { a -> ConcurrencyNatives.waitgroupWaitTimeoutT(a.obj(0), a.long(1)) }

    // Agents (record-ABI census, 2026-12-21). Not here: agent_await (blocks) and agent_send
    // (schedules the guest callback).
    private val AGENT_NEW = NativeOp("__native_agent_new", listOf(Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.agentNewT(a.obj(0)) }
    private val AGENT_DEREF = NativeOp("__native_agent_deref", listOf(Param("agent", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.agentDerefT(a.obj(0)) }
    private val AGENT_ERROR = NativeOp("__native_agent_error", listOf(Param("agent", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.agentErrorT(a.obj(0)) }
    private val AGENT_RESTART = NativeOp("__native_agent_restart",
        listOf(Param("agent", SlotKind.OBJECT), Param("val", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> ConcurrencyNatives.agentRestartT(a.obj(0), a.obj(1)) }

    // The scheduler's per-operation natives (TaskNatives): spawn, the promise id an await parks on,
    // and a userland scheduler's step / take / wait. Record-ABI only until 2026-12-23.
    private val TASK_SPAWN = NativeOp("__native_task_spawn",
        listOf(Param("f", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> TaskNatives.spawnT(a.obj(0)) }
    private val PROMISE_ID = NativeOp("__native_promise_id",
        listOf(Param("p", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> TaskNatives.promiseIdT(a.obj(0)) }
    private val FIBER_STEP = NativeOp("__native_fiber_step",
        listOf(Param("fiber", SlotKind.OBJECT)), SlotKind.OBJECT,
    ) { a -> TaskNatives.fiberStepT(a.obj(0)) }
    private val FIBER_TAKE_READY = NativeOp("__native_fiber_take_ready", listOf(), SlotKind.OBJECT,
    ) { _ -> TaskNatives.takeReadyT() }
    private val FIBER_TAKE_ONE = NativeOp("__native_fiber_take_one", listOf(), SlotKind.OBJECT,
    ) { _ -> TaskNatives.takeOneT() }
    private val FIBER_WAIT_FOR_READY = NativeOp("__native_fiber_wait_for_ready", listOf(), SlotKind.OBJECT,
    ) { _ -> TaskNatives.waitForReadyT() }

    init {
      if (System.getenv("MEZZE_NO_TYPED_CONC") == null) {
        TypedNativeHandlers.registerOO("__native_task_spawn", TaskNatives::spawnT)
        TypedNativeHandlers.registerOO("__native_promise_id", TaskNatives::promiseIdT)
        TypedNativeHandlers.registerOO("__native_fiber_step", TaskNatives::fiberStepT)
        TypedNativeHandlers.registerZ("__native_fiber_take_ready", TaskNatives::takeReadyT)
        TypedNativeHandlers.registerZ("__native_fiber_take_one", TaskNatives::takeOneT)
        TypedNativeHandlers.registerZ("__native_fiber_wait_for_ready", TaskNatives::waitForReadyT)
        TypedNativeHandlers.registerOO("__native_agent_new", ConcurrencyNatives::agentNewT)
        TypedNativeHandlers.registerOO("__native_agent_deref", ConcurrencyNatives::agentDerefT)
        TypedNativeHandlers.registerOO("__native_agent_error", ConcurrencyNatives::agentErrorT)
        TypedNativeHandlers.registerOOO("__native_agent_restart", ConcurrencyNatives::agentRestartT)
        TypedNativeHandlers.registerOOOB("__native_atom_cas", ConcurrencyNatives::atomCasT)
        if (System.getenv("MEZZE_NO_TYPED_ATOM2") == null) {
            TypedNativeHandlers.registerOOO("__native_atom_reset", ConcurrencyNatives::atomResetT)
            TypedNativeHandlers.registerOOO("__native_atom_swap", ConcurrencyNatives::atomSwapT)
            TypedNativeHandlers.registerOOO("__native_atom_reset_validated", ConcurrencyNatives::atomResetValidatedT)
            TypedNativeHandlers.registerOOO("__native_atom_swap_validated", ConcurrencyNatives::atomSwapValidatedT)
            TypedNativeHandlers.registerOOO("__native_atom_get_and_swap_validated", ConcurrencyNatives::atomGetAndSwapValidatedT)
            TypedNativeHandlers.registerOOOO("__native_atom_swap_with", ConcurrencyNatives::atomSwapWithT)
            TypedNativeHandlers.registerOOOO("__native_atom_swap_with_validated", ConcurrencyNatives::atomSwapWithValidatedT)
        }
        TypedNativeHandlers.registerOLB("__native_waitgroup_wait_timeout", ConcurrencyNatives::waitgroupWaitTimeoutT)
        TypedNativeHandlers.registerOO("__native_promise_inspect", com.mezze.interpreter.nodes.builtin.effects.AsyncNatives::promiseInspectT)
        TypedNativeHandlers.registerOO("__native_promise_await_result", com.mezze.interpreter.nodes.builtin.effects.AsyncNatives::promiseAwaitResultT)
        TypedNativeHandlers.registerOO("__native_promise_succeed", com.mezze.interpreter.nodes.builtin.effects.AsyncNatives::promiseSucceedT)
        TypedNativeHandlers.registerOOB("__native_ref_eq", ::refEqT)
        TypedNativeHandlers.registerOOB("__native_ref_neq", ::refNeqT)
        TypedNativeHandlers.registerZ("__native_channel_make", ConcurrencyNatives::channelMakeT)
        TypedNativeHandlers.registerLO("__native_channel_make_buffered", ConcurrencyNatives::channelMakeBufferedT)
        TypedNativeHandlers.registerOB("__native_channel_is_closed", ConcurrencyNatives::channelIsClosedT)
        TypedNativeHandlers.registerOO("__native_channel_try_recv", ConcurrencyNatives::channelTryRecvT)
        TypedNativeHandlers.registerOOB("__native_channel_try_send", ConcurrencyNatives::channelTrySendT)
        TypedNativeHandlers.registerZ("__native_mutex_new", ConcurrencyNatives::mutexNewT)
        TypedNativeHandlers.registerOO("__native_mutex_lock", ConcurrencyNatives::mutexLockT)
        TypedNativeHandlers.registerOB("__native_mutex_try_lock", ConcurrencyNatives::mutexTryLockT)
        TypedNativeHandlers.registerOB("__native_mutex_is_held_by_current_thread", ConcurrencyNatives::mutexIsHeldByCurrentThreadT)
        TypedNativeHandlers.registerLO("__native_semaphore_new", ConcurrencyNatives::semaphoreNewT)
        TypedNativeHandlers.registerOO("__native_semaphore_acquire", ConcurrencyNatives::semaphoreAcquireT)
        TypedNativeHandlers.registerOO("__native_semaphore_release", ConcurrencyNatives::semaphoreReleaseT)
        TypedNativeHandlers.registerOL("__native_semaphore_available", ConcurrencyNatives::semaphoreAvailableT)
        TypedNativeHandlers.registerOB("__native_semaphore_try_acquire", ConcurrencyNatives::semaphoreTryAcquireT)
        TypedNativeHandlers.registerZ("__native_waitgroup_new", ConcurrencyNatives::waitgroupNewT)
        TypedNativeHandlers.registerOLO("__native_waitgroup_add", ConcurrencyNatives::waitgroupAddT)
        TypedNativeHandlers.registerOL("__native_waitgroup_get_count", ConcurrencyNatives::waitgroupGetCountT)
        TypedNativeHandlers.registerOO("__native_waitgroup_wait", ConcurrencyNatives::waitgroupWaitT)
        TypedNativeHandlers.registerZ("__native_cancellation_token_new", ConcurrencyNatives::cancellationTokenNewT)
        TypedNativeHandlers.registerOB("__native_cancellation_token_is_cancelled", ConcurrencyNatives::cancellationTokenIsCancelledT)
        TypedNativeHandlers.registerOO("__native_cancellation_token_get_reason", ConcurrencyNatives::cancellationTokenGetReasonT)
        TypedNativeHandlers.registerOO("__native_cancellation_token_throw_if_cancelled", ConcurrencyNatives::cancellationTokenThrowIfCancelledT)
        TypedNativeHandlers.registerOB("__native_async_scope_is_cancelled", com.mezze.interpreter.nodes.builtin.effects.AsyncNatives::scopeIsCancelledT)
        TypedNativeHandlers.registerOO("__native_async_scope_get_token", com.mezze.interpreter.nodes.builtin.effects.AsyncNatives::scopeGetTokenT)
        TypedNativeHandlers.registerLO("__native_latch_new", ConcurrencyNatives::latchNewT)
        TypedNativeHandlers.registerOO("__native_latch_count_down", ConcurrencyNatives::latchCountDownT)
        TypedNativeHandlers.registerOL("__native_latch_get_count", ConcurrencyNatives::latchGetCountT)
        TypedNativeHandlers.registerOO("__native_tvar_new", ConcurrencyNatives::tvarNewT)
        TypedNativeHandlers.registerOO("__native_tvar_deref", ConcurrencyNatives::tvarDerefT)
        TypedNativeHandlers.registerOO("__native_stm_read", ConcurrencyNatives::stmReadT)
        TypedNativeHandlers.registerZ("__native_stm_begin_transaction", ConcurrencyNatives::stmBeginTransactionT)
        TypedNativeHandlers.registerZ("__native_stm_commit_transaction", ConcurrencyNatives::stmCommitTransactionT)
        TypedNativeHandlers.registerZ("__native_stm_check_and_clear_retry_flag", ConcurrencyNatives::stmCheckAndClearRetryFlagT)
        TypedNativeHandlers.registerOOO("__native_stm_write", ConcurrencyNatives::stmWriteT)
        TypedNativeHandlers.registerOO("__native_atom_new", ConcurrencyNatives::atomNewT)
        TypedNativeHandlers.registerOO("__native_atom_deref", ConcurrencyNatives::atomDerefT)
      }
    }
}
