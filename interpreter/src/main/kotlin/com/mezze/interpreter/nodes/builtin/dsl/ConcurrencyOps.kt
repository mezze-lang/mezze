package com.mezze.interpreter.nodes.builtin.dsl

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
 * Not here: `atom_reset` / `atom_swap` / `atom_swap_with` call guest watchers and need a call
 * node; `atom_cas` is three objects to a Bool (no shape yet).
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

    init {
      if (System.getenv("MEZZE_NO_TYPED_CONC") == null) {
        TypedNativeHandlers.registerOO("__native_tvar_new", ConcurrencyNatives::tvarNewT)
        TypedNativeHandlers.registerOO("__native_tvar_deref", ConcurrencyNatives::tvarDerefT)
        TypedNativeHandlers.registerOO("__native_stm_read", ConcurrencyNatives::stmReadT)
        TypedNativeHandlers.registerOOO("__native_stm_write", ConcurrencyNatives::stmWriteT)
        TypedNativeHandlers.registerOO("__native_atom_new", ConcurrencyNatives::atomNewT)
        TypedNativeHandlers.registerOO("__native_atom_deref", ConcurrencyNatives::atomDerefT)
      }
    }
}
