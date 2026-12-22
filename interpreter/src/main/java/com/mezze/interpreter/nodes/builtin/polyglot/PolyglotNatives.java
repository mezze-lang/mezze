package com.mezze.interpreter.nodes.builtin.polyglot;

import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.nodes.builtin.io.BytesNatives;
import com.mezze.interpreter.runtime.MezzeContext;
import com.mezze.interpreter.runtime.MezzePolyglotSupport;
import com.mezze.interpreter.runtime.NativeTypeMismatchException;
import com.mezze.interpreter.values.MezzeForeign;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeNull;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeVariant;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;

/**
 * Native operations backing {@code std::polyglot::core}.
 *
 * All operations go through {@link InteropLibrary#getUncached} — these are
 * boundary calls with a small fixed cost per invocation.  Hot dispatch on
 * Foreign values (member reads inside a tight loop) would want a cached
 * InteropLibrary specialization node; that's a follow-up optimisation.
 *
 * Every fallible operation returns a Mezze {@code Result Foreign
 * InteropError} — Ok wraps the returned Foreign, Err wraps an
 * InteropError variant.
 */
public final class PolyglotNatives {

    private PolyglotNatives() {}

    // ==================== Error construction ====================

    /**
     * Construct an InteropError variant. Constructor names must match the
     * stdlib {@code type InteropError = | NotFound { name: Str }, ...}
     * declaration exactly — tags are name-derived.
     */
    @TruffleBoundary
    private static MezzeVariant makeErrorVariant(String ctorName, String[] fieldNames, Object[] values) {
        MezzeRecord payload = MezzeRecord.fromFields(fieldNames, values);
        int tag = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag(ctorName);
        return MezzeVariant.singlePayload(MezzeVariant.TagRegistry.getGlobal(), tag, payload);
    }

    @TruffleBoundary
    static MezzeVariant errorNotFound(String name) {
        return makeErrorVariant("InteropNotFound", new String[]{"name"}, new Object[]{name});
    }

    @TruffleBoundary
    public static MezzeVariant errorTypeError(String message) {
        return makeErrorVariant("InteropTypeError", new String[]{"message"}, new Object[]{message});
    }

    @TruffleBoundary
    static MezzeVariant errorGuestError(String message, String stack) {
        return makeErrorVariant("InteropGuestError",
            new String[]{"message", "guest_stack"},
            new Object[]{message, stack == null ? "" : stack});
    }

    @TruffleBoundary
    static MezzeVariant errorArityMismatch(long expected, long actual) {
        return makeErrorVariant("InteropArityMismatch",
            new String[]{"expected", "actual"},
            new Object[]{expected, actual});
    }

    @TruffleBoundary
    static MezzeVariant errorUnsupported() {
        int tag = MezzeVariant.TagRegistry.getGlobal().getOrCreateTag("InteropUnsupportedMessage");
        return MezzeVariant.noPayload(MezzeVariant.TagRegistry.getGlobal(), tag);
    }

    /**
     * Translate a Truffle interop exception into an InteropError variant.
     * Public because JvmNatives and every out-of-tree language-native
     * plugin (e.g. `polyglot-python-natives`, `polyglot-js-natives`)
     * shares this error surface — one canonical mapping across every
     * guest language.
     */
    @TruffleBoundary
    public static MezzeVariant translateException(Throwable t) {
        if (t instanceof UnknownIdentifierException uie) {
            return errorNotFound(uie.getUnknownIdentifier());
        }
        if (t instanceof UnsupportedTypeException) {
            return errorTypeError(t.getMessage() == null ? "unsupported type" : t.getMessage());
        }
        if (t instanceof ArityException ae) {
            return errorArityMismatch(ae.getExpectedMinArity(), ae.getActualArity());
        }
        if (t instanceof UnsupportedMessageException) {
            return errorUnsupported();
        }
        if (t instanceof InvalidArrayIndexException iae) {
            return errorTypeError("Invalid array index: " + iae.getInvalidIndex());
        }
        // PolyglotException fallback — check by class name to avoid a hard
        // dep on org.graalvm.polyglot from this hot path.
        String cn = t.getClass().getName();
        String msg = t.getMessage() == null ? cn : t.getMessage();
        if (cn.equals("org.graalvm.polyglot.PolyglotException")) {
            return errorGuestError(withSandboxHint(msg), extractGuestStack(t));
        }
        return errorGuestError(withSandboxHint(msg), extractGuestStack(t));
    }

    /**
     * When the engine reports that a guest language could not even start —
     * "Access to language 'X' is not permitted" — the cause is almost always an
     * over-restrictive {@code GraalXWith { config = ... }} sandbox, yet that
     * message never mentions the knob the user flipped. Append a one-line,
     * actionable hint pointing back at the config fields so the denial is
     * self-explanatory. Diagnostic only: this augments the error TEXT, it does
     * not change control flow or dispatch on the string. Match is narrowed to
     * Graal's language-access phrasing so ordinary guest errors are untouched.
     */
    @TruffleBoundary
    private static String withSandboxHint(String msg) {
        if (msg == null) return null;
        boolean accessDenied = msg.contains("is not permitted")
            && (msg.contains("Access to language") || msg.contains("language "));
        if (!accessDenied) return msg;
        return msg + " (hint: this is a sandbox-config denial — a GraalXWith "
            + "handler's config is too restrictive. Booting a guest language "
            + "needs allow_polyglot_access = True, and some engines also need "
            + "allow_io = True; spread the provider's <lang>_defaults and only "
            + "override what you mean to restrict.)";
    }

    @TruffleBoundary
    private static String extractGuestStack(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement el : t.getStackTrace()) {
            sb.append(el.toString()).append('\n');
            if (sb.length() > 4096) break;  // keep it bounded
        }
        return sb.toString();
    }

    // ==================== Guest evaluation ====================

    /**
     * Evaluate {@code source} in guest language {@code lang} against the ambient
     * Truffle Context, tagging the resulting Foreign with {@code lang}.
     *
     * This is the ONE guest-entry native, generic over the language id. It
     * replaces the per-provider {@code __native_python_eval} /
     * {@code __native_js_eval} handlers the plugin jars used to install: a
     * provider package now performs {@code Polyglot.eval_raw { lang, source }}
     * through the {@code Runtime} handler instead of shipping its own native, so
     * a third-party language (Ruby, R, …) needs no Java at all — only that the
     * launcher's Context has that language enabled. All import/require sugar is
     * built on top of this in the provider's own Mezze (it constructs the guest
     * expression and calls {@code eval_raw}).
     */
    @TruffleBoundary
    public static MezzeForeign evalRaw(MezzeRecord args, Node currentNode) {
        String lang = getString(args, "lang");
        String source = getString(args, "source");
        try {
            // A4: eval in THIS thread's own inner Context (not the shared ambient
            // one), so mezze's async virtual threads each run guest code without
            // tripping the single-threaded-access guard. The result is tagged with
            // that context's id, so every follow-on value op re-enters it.
            MezzePolyglotSupport support =
                MezzeContext.get(currentNode).getPolyglotSupport();
            // A provider that declares `shared_context = true` (python: GraalPy takes
            // several threads in one context behind its GIL) is evaluated in the AMBIENT
            // context — the one Mezze runs in — and its results carry NO context tag.
            // That removes the cross-context proxy on every later message, the second
            // context entry and the GIL round-trip with it, and lets a call with
            // arguments be compiled into its caller, which the proxy forbids. Measured
            // on bench/cases/polyglot_python: 65 ns a call against 290. The price is
            // isolation: the guest's state is shared by every Mezze thread.
            if (MezzePolyglotSupport.isSharedContext(lang)) {
                return new MezzeForeign(support.eval(lang, source), lang);
            }
            long cid = threadContextId(lang, currentNode);
            com.oracle.truffle.api.TruffleContext ctx = innerContexts().byId.get(cid);
            Object result = support.evalRawIn(ctx, lang, source, currentNode);
            return new MezzeForeign(result, lang, null, cid, ctx);
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), lang);
        }
    }

    /**
     * Compile a guest module from a raw byte buffer (a wasm binary, …) against
     * the ambient Context, tagging the result with {@code lang}. The binary
     * counterpart of {@link #evalRaw}: a source-string {@code eval} cannot express
     * a wasm module, so a provider performs {@code Polyglot.eval_bytes} and then
     * composes {@code instantiate} / {@code read_member "exports"} in pure Mezze.
     */
    @TruffleBoundary
    public static MezzeForeign evalBytes(MezzeRecord args, Node currentNode) {
        String lang = getString(args, "lang");
        String name = getString(args, "name");
        byte[] data = getBytes(args, "bytes");
        try {
            MezzePolyglotSupport support =
                MezzeContext.get(currentNode).getPolyglotSupport();
            Object result = support.evalBytes(lang, data, name);
            return new MezzeForeign(result, lang);
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), lang);
        }
    }

    /**
     * Read {@code length} bytes from a guest byte-buffer Foreign (a wasm linear
     * memory, …) starting at {@code offset}, in ONE crossing → Mezze Bytes. Bulk,
     * generic over any array-shaped Foreign whose elements coerce to bytes — the
     * per-byte loop stays inside this native rather than costing a Mezze-level
     * `read_array` per byte.
     */
    @TruffleBoundary
    public static MezzeVariant readBytes(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        long offset = getLong(args, "offset");
        long length = getLong(args, "length");
        if (offset < 0 || length < 0) {
            return MezzeVariant.err(errorTypeError(
                "read_bytes: negative offset or length (offset=" + offset
                    + ", length=" + length + ")"));
        }
        try {
            InteropLibrary lib = InteropLibrary.getUncached(f.getDelegate());
            long size = lib.getArraySize(f.getDelegate());
            if (offset + length > size) {
                return MezzeVariant.err(errorTypeError(
                    "read_bytes: out of range (offset=" + offset + ", length="
                        + length + ", size=" + size + ")"));
            }
            byte[] out = new byte[(int) length];
            for (int i = 0; i < length; i++) {
                Object byteVal = lib.readArrayElement(f.getDelegate(), offset + i);
                out[i] = (byte) InteropLibrary.getUncached(byteVal).asInt(byteVal);
            }
            return MezzeVariant.ok(new BytesNatives.MezzeBytes(out));
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /**
     * Write a Mezze Bytes buffer into a guest byte-buffer Foreign at {@code offset},
     * in ONE crossing. Mirror of {@link #readBytes}; Ok is the empty record.
     */
    @TruffleBoundary
    public static MezzeForeign writeBytes(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        long offset = getLong(args, "offset");
        byte[] data = getBytes(args, "bytes");
        if (offset < 0) {
            return MezzeForeign.errored(errorTypeError(
                "write_bytes: negative offset (offset=" + offset + ")"), f.getSourceLanguage());
        }
        try {
            InteropLibrary lib = InteropLibrary.getUncached(f.getDelegate());
            long size = lib.getArraySize(f.getDelegate());
            if (offset + data.length > size) {
                return MezzeForeign.errored(errorTypeError(
                    "write_bytes: out of range (offset=" + offset + ", length="
                        + data.length + ", size=" + size + ")"), f.getSourceLanguage());
            }
            for (int i = 0; i < data.length; i++) {
                lib.writeArrayElement(f.getDelegate(), offset + i, (int) (data[i] & 0xFF));
            }
            return f;  // fluent
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    /**
     * Lift a Mezze Int into a 32-bit-typed (i32) Foreign — stored as a Java
     * {@code Integer} so it is directly acceptable to an i32-typed wasm export
     * (a Java {@code Long} would raise UnsupportedTypeException). The i64 form is
     * the generic {@link #fromInt}. Kept generic (a `lang` tag) so any guest with a
     * 32-bit numeric ABI can use it.
     */
    @TruffleBoundary
    public static MezzeForeign boxI32(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(Integer.valueOf((int) getLong(args, "val")), sourceLanguage);
    }

    private static byte[] getBytes(MezzeRecord r, String name) {
        Object v = getField(r, name);
        if (v instanceof BytesNatives.MezzeBytes b) return b.getData();
        throw new NativeTypeMismatchException("Expected Bytes for field '" + name + "'");
    }

    // ==================== Sandboxed inner contexts ====================
    //
    // A `GraalXWith { config }` handler opens a configured INNER context (isolated
    // globals + access restricted BELOW the permissive parent), evals in it, and
    // closes it at scope end. The handle is a Foreign whose delegate is a Long id
    // into this registry. `eval_in` returns a Result SCALAR (a crossing) — a live
    // guest object is bound to the inner context and would die on close, so scalar
    // return is the proven path here; a persistent-context foreign-returning verb
    // set is layered on separately.
    //
    // The registry is PER CONTEXT and closes what is left in it when that context
    // is disposed. It used to be static: an inner context whose `close_context`
    // never ran — a guest that raised, a scope torn down early — stayed open for
    // the life of the process, holding a whole language context, and its id was
    // visible to every other Context on the Engine. A context opened by one
    // program is that program's to close.
    private static final class InnerContexts implements AutoCloseable {
        final java.util.concurrent.ConcurrentHashMap<Long, com.oracle.truffle.api.TruffleContext> byId =
            new java.util.concurrent.ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicLong nextId =
            new java.util.concurrent.atomic.AtomicLong(1);

        // A4 (async+polyglot): a single-threaded guest (js/python) can't be shared
        // across threads, and mezze async runs on many virtual threads. So each
        // thread gets its OWN inner Context per language — true parallelism, no
        // "multi-threaded access" guard, isolated per-thread guest state (the
        // Node/worker model). Lazily opened on first guest use; the result foreign
        // is tagged with the context id so every follow-on value op re-enters it
        // via inInnerContext. Keyed `lang → context-id` per thread.
        final ThreadLocal<java.util.Map<String, Long>> perThreadByLang =
            ThreadLocal.withInitial(java.util.HashMap::new);

        // Ids of per-thread contexts whose owning thread has finished (disposeThread
        // ran). They are NOT closed there: disposeThread fires inside Truffle's
        // thread unmount callback, and closing a TruffleContext from inside that
        // callback corrupts the mount/unmount machinery (ForkJoinPool carriers
        // crash with "Exception in unmount_callback"). So the dead thread only
        // ENQUEUES its ids here — a pure data op, safe in the callback — and the
        // next guest op (or context dispose) closes them from a live thread, which
        // is where every other inner-context close already happens.
        final java.util.concurrent.ConcurrentLinkedQueue<Long> pendingClose =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

        // eval_helper's cache: context id -> source text -> the live foreign the
        // definition evaluated to. Dropped with the context at every site that removes
        // it from `byId`; ids are never reused, so an entry can never outlive its
        // context into another one.
        final java.util.concurrent.ConcurrentHashMap<Long,
                java.util.concurrent.ConcurrentHashMap<String, MezzeForeign>> helpers =
                    new java.util.concurrent.ConcurrentHashMap<>();

        // The same, for shared-context languages: their helpers live in the ambient
        // context, which lasts as long as this state does.
        final java.util.concurrent.ConcurrentHashMap<String, MezzeForeign> ambientHelpers =
            new java.util.concurrent.ConcurrentHashMap<>();

        /** Close the contexts of threads that have finished since the last drain. */
        void drainPendingCloses() {
            Long id;
            while ((id = pendingClose.poll()) != null) {
                com.oracle.truffle.api.TruffleContext ctx = byId.remove(id);
                helpers.remove(id);
                if (ctx == null) continue;
                try {
                    ctx.close();
                } catch (Throwable t) {
                    System.err.println("[mezze] per-thread polyglot context did not close: "
                        + (t.getMessage() != null ? t.getMessage() : t.getClass().getName()));
                }
            }
        }

        /** Close every inner context the guest left open. */
        @Override
        public void close() {
            drainPendingCloses();
            helpers.clear();
            ambientHelpers.clear();
            for (java.util.Iterator<com.oracle.truffle.api.TruffleContext> it = byId.values().iterator();
                    it.hasNext();) {
                com.oracle.truffle.api.TruffleContext ctx = it.next();
                it.remove();
                try {
                    ctx.close();
                } catch (Throwable t) {
                    // One stuck inner context must not strand the others.
                    System.err.println("[mezze] inner polyglot context did not close: "
                        + (t.getMessage() != null ? t.getMessage() : t.getClass().getName()));
                }
            }
        }
    }

    /**
     * The live TruffleContext for an inner-context id, or null if closed/unknown. For the
     * CACHED inner-context specializations in MezzeBytecodeRootNode, which resolve it
     * once at specialization time; {@link #inInnerContext} pays this boundary + map read
     * on every value op. Sound to cache: ids come from a monotonic counter, never reused.
     */
    @TruffleBoundary
    public static com.oracle.truffle.api.TruffleContext contextFor(Long cid) {
        if (cid == null) return null;
        return innerContexts().byId.get(cid);
    }

    /** A/B switch for the inner-context fast path (JVM launcher measurement only). */
    private static final boolean INNER_FAST = !"1".equals(System.getenv("MEZZE_NO_INNER_FAST"));

    public static boolean innerFast() {
        return INNER_FAST;
    }

    @TruffleBoundary
    private static InnerContexts innerContexts() {
        return MezzeContext.get(null).nativeState(InnerContexts.class, InnerContexts::new);
    }

    /**
     * The id of the CURRENT thread's inner Context for {@code lang}, opening one
     * lazily on first guest use (A4: async + polyglot).
     *
     * GraalJS/GraalPython are single-threaded per Context — the first thread to
     * enter owns it, and mezze runs its async handlers on many virtual threads.
     * So rather than share one guest Context (which trips "multi-threaded access
     * not allowed for language(s) js" the moment a second thread evals), each
     * thread gets its OWN inner Context per language on a SHARED Engine — the
     * server pattern GraalVM itself recommends. Threads run guest code in true
     * parallel, each with isolated guest state (the Node worker-threads model),
     * and guest-internal threads/multiprocessing are handled by the context's own
     * {@code allowCreateThread}.
     *
     * The result foreign is tagged with the returned id, so every follow-on value
     * op re-enters this same thread-owned context via {@link #inInnerContext}.
     */
    @TruffleBoundary
    private static long threadContextId(String lang, Node node) {
        InnerContexts ic = innerContexts();
        // Close contexts left behind by threads that finished since the last guest
        // op (disposeThread only enqueues them — see InnerContexts.pendingClose).
        ic.drainPendingCloses();
        java.util.Map<String, Long> byLang = ic.perThreadByLang.get();
        Long existing = byLang.get(lang);
        if (existing != null && ic.byId.containsKey(existing)) return existing;
        MezzePolyglotSupport support = MezzeContext.get(node).getPolyglotSupport();
        com.oracle.truffle.api.TruffleContext ctx =
            support.openContext(lang, MezzePolyglotSupport.ExecConfig.permissive());
        long id = ic.nextId.getAndIncrement();
        ic.byId.put(id, ctx);
        byLang.put(lang, id);
        return id;
    }

    /**
     * Hand off the CURRENT thread's per-thread guest Context ids for deferred
     * close. Called from {@code MezzeLanguage.disposeThread}, which Truffle runs
     * on each thread as it leaves the Context (incl. a virtual thread unmounting
     * from its carrier). It must NOT close the contexts itself: disposeThread
     * fires inside Truffle's thread unmount callback, and a {@code TruffleContext
     * .close()} there corrupts the carrier's mount/unmount machinery. So this
     * only moves the ids to {@code pendingClose} (a pure data op) and clears the
     * thread-local; the next guest op, or context dispose, closes them from a
     * live thread (InnerContexts.drainPendingCloses).
     *
     * The sandbox contexts that {@code openContext} put in {@code byId} are
     * scope-owned (not in any {@code perThreadByLang}), so they are untouched here.
     */
    @TruffleBoundary
    public static void disposeThreadContexts(MezzeContext context) {
        if (context == null) return;
        InnerContexts ic = context.nativeStatePeek(InnerContexts.class);
        if (ic == null) return;
        java.util.Map<String, Long> byLang = ic.perThreadByLang.get();
        if (!byLang.isEmpty()) {
            ic.pendingClose.addAll(byLang.values());
        }
        ic.perThreadByLang.remove();
    }

    private static MezzePolyglotSupport.ExecConfig execConfigOf(MezzeRecord args) {
        return new MezzePolyglotSupport.ExecConfig(
            getBool(args, "allow_io"), getBool(args, "allow_native"),
            getBool(args, "allow_create_thread"), getBool(args, "allow_create_process"),
            getBool(args, "allow_host_class_loading"), getBool(args, "allow_host_lookup"),
            getBool(args, "allow_polyglot_access"));
    }

    /** open_context {lang, allow_io, …} -> Foreign handle (errored on failure). */
    @TruffleBoundary
    public static MezzeForeign openContext(MezzeRecord args, Node currentNode) {
        String lang = getString(args, "lang");
        try {
            MezzePolyglotSupport support = MezzeContext.get(currentNode).getPolyglotSupport();
            com.oracle.truffle.api.TruffleContext ctx = support.openContext(lang, execConfigOf(args));
            long id = innerContexts().nextId.getAndIncrement();
            innerContexts().byId.put(id, ctx);
            return new MezzeForeign(Long.valueOf(id), lang);
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), lang);
        }
    }

    /**
     * eval_in {val = ctx-handle, source} -> a live FOREIGN in the inner context (#8).
     * The result is NOT crossed to a display string — it stays a guest handle tagged
     * with the inner context's id, so the caller can keep messaging it (`.as_int{}`,
     * `.property{}`, …); each such op re-enters the context via {@link #inInnerContext}.
     * Errors (closed context, guest throw) come back as an errored foreign, which the
     * next verb short-circuits and a coercion surfaces as `Err`.
     */
    @TruffleBoundary
    public static MezzeForeign evalIn(MezzeRecord args, Node currentNode) {
        MezzeForeign handle = asForeign(args);
        if (handle.isErrored()) return handle;
        String source = getString(args, "source");
        String lang = handle.getSourceLanguage();
        // A context HANDLE's delegate IS its id, so that is read first and every
        // existing call is unchanged. ANY OTHER FOREIGN answers with its own context
        // tag, which is what lets a provider build a guest HELPER in the context of
        // the value it is about to message: `mezze-python`'s `attr`/`method` go
        // through Python's attribute protocol (`lambda o, n: getattr(o, n)`) so they
        // resolve on primitives too, and built in the CALLER's context that lambda
        // cannot touch a sandboxed object (known-bugs BUG 46 — GraalPy reports
        // `PythonContext.ownsGil()` on a null context).
        //
        // This native is excluded from the `inInnerContext` blanket wrap in
        // NativeDispatch for exactly this reason: it must not be pre-entered, or the
        // registry read below runs with a guest context entered and NPEs.
        Long cid = (handle.getDelegate() instanceof Long handleId)
            ? handleId
            : handle.getInnerContextId();
        if (cid == null) {
            // An untagged foreign: a value of a SHARED-CONTEXT language lives in the
            // ambient context, so "the context of this value" is the ambient one. Any
            // other untagged foreign (a host object, say) names no guest context at all.
            if (!MezzePolyglotSupport.isSharedContext(lang)) {
                return MezzeForeign.errored(errorTypeError("eval_in: context is closed or invalid"), lang);
            }
            try {
                return new MezzeForeign(
                    MezzeContext.get(currentNode).getPolyglotSupport().eval(lang, source), lang);
            } catch (Throwable t) {
                return MezzeForeign.errored(translateException(t), lang);
            }
        }
        com.oracle.truffle.api.TruffleContext ctx = innerContexts().byId.get(cid);
        if (ctx == null) return MezzeForeign.errored(errorTypeError("eval_in: context is closed or invalid"), lang);
        try {
            // evalPublic enters `ctx` itself; the raw guest result is tagged with `cid`
            // so later value ops re-enter it (inInnerContext).
            MezzePolyglotSupport support = MezzeContext.get(currentNode).getPolyglotSupport();
            Object result = support.evalRawIn(ctx, lang, source, currentNode);
            return new MezzeForeign(result, lang, null, cid, ctx);
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), lang);
        }
    }

    /**
     * eval_helper {val = ctx-handle-or-foreign, source} -> the live foreign a PURE
     * guest definition evaluates to, evaluated ONCE PER CONTEXT and reused.
     *
     * <p>THE CONTRACT IS THE CALLER'S: `source` must be a definition with no side
     * effects whose value may be shared — a lambda, a function, a constant. That is
     * what separates this from {@link #evalIn}, which must run its source on every
     * call because a general eval may print, mutate or allocate identity the caller
     * depends on. A provider reaches for this when it needs a guest-side HELPER per
     * operation: `mezze-python`'s `attr` executes `lambda o, n: getattr(o, n)`, and
     * with plain eval_in that definition was re-executed — a fresh python function
     * object — on every attribute read. Measured in bench/cases/polyglot_python: 441 ns
     * of a 1 107 ns read, 40%, behind a comment that already called it "a cached
     * helper lambda".
     *
     * <p>A failed evaluation is NOT cached: the errored foreign is returned and the
     * next call tries again, so a transient failure cannot poison the context.
     * Entries die with their context (see {@code InnerContexts.helpers}).
     */
    @TruffleBoundary
    public static MezzeForeign evalHelper(MezzeRecord args, Node currentNode) {
        MezzeForeign handle = asForeign(args);
        if (handle.isErrored()) return handle;
        Long cid = (handle.getDelegate() instanceof Long handleId)
            ? handleId
            : handle.getInnerContextId();
        InnerContexts ic = innerContexts();
        if (cid == null) {
            // Shared-context language: one helper table for the ambient context. Anything
            // else untagged has no guest context, and evalIn reports that.
            if (!MezzePolyglotSupport.isSharedContext(handle.getSourceLanguage())) {
                return evalIn(args, currentNode);
            }
            String src = getString(args, "source");
            MezzeForeign hit = ic.ambientHelpers.get(src);
            if (hit != null && hit.getSourceLanguage().equals(handle.getSourceLanguage())) return hit;
            MezzeForeign made = evalIn(args, currentNode);
            if (!made.isErrored()) ic.ambientHelpers.put(src, made);
            return made;
        }
        if (!ic.byId.containsKey(cid)) {
            ic.helpers.remove(cid);
            return evalIn(args, currentNode);                // reports the closed context
        }
        // Keyed by the SOURCE STRING ITSELF, not `lang + source`: a helper source is a
        // literal in the provider, so the same String object arrives every call with its
        // hash already cached, where a concatenated key allocated and re-hashed a fresh
        // string per call (measured: the read stayed ~185 ns above its ceiling). The
        // language is checked on the hit instead, so a context that somehow saw the same
        // text under two languages still cannot be handed the wrong one.
        String source = getString(args, "source");
        java.util.concurrent.ConcurrentHashMap<String, MezzeForeign> forCtx = ic.helpers.get(cid);
        if (forCtx == null) {
            forCtx = ic.helpers.computeIfAbsent(cid, k -> new java.util.concurrent.ConcurrentHashMap<>());
        }
        MezzeForeign cached = forCtx.get(source);
        if (cached != null && cached.getSourceLanguage().equals(handle.getSourceLanguage())) {
            return cached;
        }
        MezzeForeign fresh = evalIn(args, currentNode);
        if (!fresh.isErrored()) forCtx.put(source, fresh);
        return fresh;
    }

    /**
     * eval_bytes_in {val = ctx-handle, bytes, name} -> a live FOREIGN in the inner
     * context (#8, binary counterpart of {@link #evalIn}). A sandboxed
     * `Wasm.load_module` compiles its module INSIDE the scope and keeps the handle.
     */
    @TruffleBoundary
    public static MezzeForeign evalBytesIn(MezzeRecord args, Node currentNode) {
        MezzeForeign handle = asForeign(args);
        if (handle.isErrored()) return handle;
        String name = getString(args, "name");
        byte[] data = getBytes(args, "bytes");
        String lang = handle.getSourceLanguage();
        // A context HANDLE's delegate IS its id, so that is read first and every
        // existing call is unchanged. ANY OTHER FOREIGN answers with its own context
        // tag, which is what lets a provider build a guest HELPER in the context of
        // the value it is about to message. `mezze-python`'s `attr`/`method` go
        // through Python's attribute protocol (`lambda o, n: getattr(o, n)`) so they
        // resolve on primitives too; built in the CALLER's context that lambda cannot
        // touch a sandboxed object, and GraalPy reports it as
        // `PythonContext.ownsGil()` on a null context (known-bugs BUG 46).
        //
        // Registered via `putPolyglotContextOp`, so this native is NOT pre-entered:
        // the registry read below needs MEZZE's language, which a guest context does
        // not have.
        Long cid = (handle.getDelegate() instanceof Long handleId)
            ? handleId
            : handle.getInnerContextId();
        if (cid == null) {
            if (!MezzePolyglotSupport.isSharedContext(lang)) {
                return MezzeForeign.errored(errorTypeError("eval_bytes_in: context is closed or invalid"), lang);
            }
            try {
                return new MezzeForeign(
                    MezzeContext.get(currentNode).getPolyglotSupport().evalBytes(lang, data, name), lang);
            } catch (Throwable t) {
                return MezzeForeign.errored(translateException(t), lang);
            }
        }
        com.oracle.truffle.api.TruffleContext ctx = innerContexts().byId.get(cid);
        if (ctx == null) return MezzeForeign.errored(errorTypeError("eval_bytes_in: context is closed or invalid"), lang);
        try {
            MezzePolyglotSupport support = MezzeContext.get(currentNode).getPolyglotSupport();
            Object result = support.evalRawBytesIn(ctx, lang, data, name, currentNode);
            return new MezzeForeign(result, lang, null, cid, ctx);
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), lang);
        }
    }

    /** Null-safe read of the `val` receiver foreign — returns null if `val` is absent
     *  or not a foreign (so the context wrapper no-ops on constructors/eval_raw). */
    static MezzeForeign peekForeign(MezzeRecord r) {
        int idx = r.getFieldIndex("val");
        if (idx < 0) return null;
        return r.getField(idx) instanceof MezzeForeign f ? f : null;
    }

    /** A polyglot value op, deferred so {@link #inInnerContext} can bracket it. */
    @FunctionalInterface
    public interface ValueOp { Object run(); }

    /**
     * #8: run a polyglot value op INSIDE the owning inner context of its `val`
     * receiver, if any. A guest object may only be messaged while its context is
     * entered, so an op on an `eval_in` result (tagged with an inner-context id) is
     * bracketed with enter/leave and its foreign result re-tagged with the same id,
     * keeping a chain usable. A main-context foreign (id == null) takes the
     * zero-overhead path — no enter/leave — which is every non-sandbox op. A closed
     * context (id no longer live) falls through to `op.run()`, which messages a stale
     * handle and fails into the op's own typed error (errored foreign / Err).
     */
    public static Object inInnerContext(MezzeRecord args, Node node, ValueOp op) {
        MezzeForeign recv = peekForeign(args);
        Long cid = recv == null ? null : recv.getInnerContextId();
        if (cid == null) return op.run();
        com.oracle.truffle.api.TruffleContext ctx = innerContexts().byId.get(cid);
        if (ctx == null) return op.run();
        Object prev = ctx.enter(node);
        try {
            Object result = op.run();
            return result instanceof MezzeForeign mf ? mf.withInnerContext(cid, ctx) : result;
        } finally {
            ctx.leave(node, prev);
        }
    }

    /** close_context {val = ctx-handle} -> Result {}. Idempotent. */
    @TruffleBoundary
    public static MezzeVariant closeContext(MezzeRecord args) {
        MezzeForeign handle = asForeign(args);
        try {
            innerContexts().helpers.remove((Long) handle.getDelegate());
            com.oracle.truffle.api.TruffleContext ctx = innerContexts().byId.remove((Long) handle.getDelegate());
            if (ctx != null) ctx.close();
            return MezzeVariant.ok(MezzeRecord.empty());
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    // ==================== Foreign helpers ====================

    public static MezzeForeign asForeign(MezzeRecord r) {
        Object val = getField(r, "val");
        if (val instanceof MezzeForeign f) return f;
        // Auto-wrap a raw value — makes it possible for tests to pass
        // e.g. MezzeSeq/MezzeRecord directly through the polyglot surface.
        return new MezzeForeign(val, "auto");
    }

    public static Object getField(MezzeRecord r, String name) {
        int idx = r.getFieldIndex(name);
        if (idx < 0) {
            throw new NativeTypeMismatchException("Missing field '" + name + "'");
        }
        return r.getField(idx);
    }

    public static String getString(MezzeRecord r, String name) {
        Object v = getField(r, name);
        if (v instanceof String s) return s;
        throw new NativeTypeMismatchException("Expected String for field '" + name + "'");
    }

    public static long getLong(MezzeRecord r, String name) {
        Object v = getField(r, name);
        if (v instanceof Long l) return l;
        throw new NativeTypeMismatchException("Expected Long for field '" + name + "'");
    }

    public static double getDouble(MezzeRecord r, String name) {
        Object v = getField(r, name);
        if (v instanceof Double d) return d;
        if (v instanceof Long l) return l.doubleValue();
        throw new NativeTypeMismatchException("Expected Double for field '" + name + "'");
    }

    static boolean getBool(MezzeRecord r, String name) {
        Object v = getField(r, name);
        if (v instanceof Boolean b) return b;
        throw new NativeTypeMismatchException("Expected Boolean for field '" + name + "'");
    }

    /**
     * Extract an Object[] from an argument that carries a sequence of
     * arguments (either MezzeSeq or Object[]). Returns unwrapped raw
     * values (MezzeForeign delegates unwrapped) so the guest side sees
     * the underlying values.
     */
    @TruffleBoundary
    static Object[] getArgArray(MezzeRecord r, String name) {
        Object v = getField(r, name);
        Object[] raw;
        if (v instanceof MezzeSeq seq) {
            raw = seq.toArray();
        } else if (v instanceof Object[] arr) {
            raw = arr;
        } else {
            throw new NativeTypeMismatchException(
                "Expected Seq for field '" + name + "', got: " +
                (v == null ? "null" : v.getClass().getSimpleName()));
        }
        // Unwrap MezzeForeign wrappers so guest langs see the delegate
        Object[] out = new Object[raw.length];
        for (int i = 0; i < raw.length; i++) {
            Object x = raw[i];
            out[i] = x instanceof MezzeForeign f ? f.getDelegate() : x;
        }
        return out;
    }

    /**
     * The first errored foreign among the elements of the `name` arg-seq, or null
     * if none is errored (or the field is absent / not a seq). Propagates an errored
     * ARGUMENT through a call — `a.method { args = [errored] }` short-circuits to that
     * error rather than handing the guest a dead (null) delegate.
     */
    @TruffleBoundary
    static MezzeForeign firstErroredArg(MezzeRecord r, String name) {
        int idx = r.getFieldIndex(name);
        if (idx < 0) return null;
        Object v = r.getField(idx);
        Object[] raw;
        if (v instanceof MezzeSeq seq) raw = seq.toArray();
        else if (v instanceof Object[] arr) raw = arr;
        else return null;
        for (Object x : raw) {
            if (x instanceof MezzeForeign mf && mf.isErrored()) return mf;
        }
        return null;
    }

    /** The carried error of an errored foreign, as an `Err` Result — the coercion
     *  boundary where an error-carrying foreign finally becomes a Mezze `Result`. */
    public static MezzeVariant carriedErr(MezzeForeign f) {
        return MezzeVariant.err((MezzeVariant) f.getCarriedError());
    }

    /**
     * Surface an errored foreign as a `Result {}` WITHOUT extracting a value —
     * `Ok {}` if live, `Err` if it carries an error. Backs `.ok{}`: the explicit
     * check for a fire-and-forget call, and the presence probe a codec uses to
     * tell a missing field / absent payload from a real one.
     */
    @TruffleBoundary
    /**
     * The generic half of {@code check}, for the inline op in MezzeBytecodeRootNode.
     * Rebuilds the record so a non-foreign receiver keeps `asForeign`'s auto-wrap.
     */
    public static Object checkGeneric(Object fObj) {
        return checkOk(MezzeRecord.fromFields(new String[]{"val"}, new Object[]{fObj}));
    }

    public static MezzeVariant checkOk(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        return MezzeVariant.ok(MezzeRecord.empty());
    }

    // ==================== Type predicates & coercion ====================

    /** A guest scalar coercion (asLong/asDouble/asString/asBoolean), as a lambda. */
    @FunctionalInterface
    interface ScalarCoerce { Object apply(InteropLibrary lib, Object v) throws Exception; }

    /**
     * numpy scalars (numpy.int64 / float64 / bool_ / str_ …) do NOT implement the
     * interop number/string/boolean messages — asLong/asDouble/… all throw
     * InteropUnsupportedMessage on them. They unwrap to a plain, coercible Python scalar
     * via `.item()`. Returns that unwrapped value if the receiver has an invocable
     * no-arg `item`, else null.
     */
    @TruffleBoundary
    private static Object numpyItem(Object delegate) {
        try {
            InteropLibrary lib = InteropLibrary.getUncached(delegate);
            if (lib.isMemberInvocable(delegate, "item")) return lib.invokeMember(delegate, "item");
        } catch (Throwable ignore) { /* not unwrappable */ }
        return null;
    }

    /** Coerce a foreign to a Mezze scalar, with a `.item()` fallback for numpy
     *  scalars (retry the coercion on the unwrapped value). Errored → carried err. */
    @TruffleBoundary
    private static MezzeVariant coerceScalar(MezzeForeign f, ScalarCoerce coerce) {
        if (f.isErrored()) return carriedErr(f);
        InteropLibrary lib = InteropLibrary.getUncached();
        Object d = f.getDelegate();
        try {
            return MezzeVariant.ok(coerce.apply(lib, d));
        } catch (Throwable first) {
            Object item = numpyItem(d);
            if (item != null) {
                try { return MezzeVariant.ok(coerce.apply(lib, item)); }
                catch (Throwable ignore) { /* item didn't coerce either */ }
            }
            return MezzeVariant.err(translateException(first));
        }
    }

    /**
     * The failure half of an `as_long`, for a caller that coerced with a cached
     * library. Keeps the numpy `.item()` retry, which is the only reason
     * {@link #coerceScalar} has a catch block at all.
     */
    @TruffleBoundary
    public static MezzeVariant asLongFailure(Object d, Throwable first) {
        Object item = numpyItem(d);
        if (item != null) {
            try { return MezzeVariant.ok(InteropLibrary.getUncached().asLong(item)); }
            catch (Throwable ignore) { /* item didn't coerce either */ }
        }
        return MezzeVariant.err(translateException(first));
    }

    /** The failure half of an array read, for a caller using a cached library. */
    @TruffleBoundary
    public static MezzeForeign readArrayFailure(MezzeForeign f, Throwable t) {
        return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
    }

    /** Slow path of {@code InlineForeignReadArray} — see {@link #readMemberGeneric}. */
    @TruffleBoundary
    public static Object readArrayGeneric(Object fObj, Object idxObj) {
        if (fObj instanceof MezzeForeign f && idxObj instanceof Long index) {
            return onForeign(f, g -> readArrayOn(g, index));
        }
        MezzeRecord rec = MezzeRecord.fromFields(
                new String[]{"val", "index"}, new Object[]{fObj, idxObj});
        return inInnerContext(rec, null, () -> readArray(rec));
    }

    /** Slow path of {@code InlineForeignAsLong} — see {@link #readMemberGeneric}. */
    @TruffleBoundary
    public static Object asLongGeneric(Object fObj) {
        if (fObj instanceof MezzeForeign f) {
            return onForeign(f, g -> coerceScalar(g, (lib, v) -> lib.asLong(v)));
        }
        MezzeRecord rec = MezzeRecord.fromFields(new String[]{"val"}, new Object[]{fObj});
        return inInnerContext(rec, null, () -> asLong(rec));
    }

    @TruffleBoundary
    public static MezzeVariant isNull(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        return MezzeVariant.ok(InteropLibrary.getUncached().isNull(f.getDelegate()));
    }

    @TruffleBoundary
    public static boolean isString(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().isString(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeVariant asString(MezzeRecord args) {
        return coerceScalar(asForeign(args), (lib, v) -> lib.asString(v));
    }

    @TruffleBoundary
    public static boolean isNumber(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().isNumber(f.getDelegate());
    }

    @TruffleBoundary
    public static boolean fitsInLong(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().fitsInLong(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeVariant asLong(MezzeRecord args) {
        return coerceScalar(asForeign(args), (lib, v) -> lib.asLong(v));
    }

    @TruffleBoundary
    public static MezzeVariant asDouble(MezzeRecord args) {
        return coerceScalar(asForeign(args), (lib, v) -> lib.asDouble(v));
    }

    @TruffleBoundary
    public static MezzeVariant asBoolean(MezzeRecord args) {
        return coerceScalar(asForeign(args), (lib, v) -> lib.asBoolean(v));
    }

    // ==================== Constructors ====================

    @TruffleBoundary
    public static MezzeForeign fromInt(MezzeRecord args) {
        return fromInt(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign fromInt(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(getLong(args, "val"), sourceLanguage);
    }

    @TruffleBoundary
    public static MezzeForeign fromFloat(MezzeRecord args) {
        return fromFloat(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign fromFloat(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(getDouble(args, "val"), sourceLanguage);
    }

    @TruffleBoundary
    public static MezzeForeign fromStr(MezzeRecord args) {
        return fromStr(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign fromStr(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(getString(args, "val"), sourceLanguage);
    }

    @TruffleBoundary
    public static MezzeForeign fromBool(MezzeRecord args) {
        return fromBool(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign fromBool(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(getBool(args, "val"), sourceLanguage);
    }

    @TruffleBoundary
    public static MezzeForeign nullVal(@SuppressWarnings("unused") MezzeRecord args) {
        return nullVal(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign nullVal(@SuppressWarnings("unused") MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(MezzeNull.INSTANCE, sourceLanguage);
    }

    /**
     * BUG 2 — build a guest list from already-encoded elements.
     *
     * The polyglot surface could READ an existing guest array but never build
     * one, so a codec's `encode_list` had nothing to call: it is handed
     * `elems: [<Lang>Foreign]`, each element already encoded, and has to produce
     * one list-shaped Foreign. Without this, `[Float].to_py {}` has no chain and
     * the blanket `impl ToPy for 'a where { … with Encode PythonC 'a }` does not
     * apply — the user sees `to_py` reported as a field access on a non-record.
     *
     * Language-agnostic by construction: the result is an interop view the guest
     * reads on demand, not a copy built through any one language's list builder,
     * so the same native serves Python, JS and WASM.
     */
    @TruffleBoundary
    public static MezzeForeign makeList(MezzeRecord args) {
        return makeList(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign makeList(MezzeRecord args, String sourceLanguage) {
        // getArgArray already unwraps MezzeForeign to its delegate, which is
        // what the guest must see — a list of wrappers would be opaque to it.
        return new MezzeForeign(
            new ForeignContainers.ForeignList(getArgArray(args, "elems")), sourceLanguage);
    }

    /**
     * Bulk numeric WRITE: box a whole Mezze `[Int]`/`[Float]` into a guest array in
     * ONE crossing. The counterpart of {@link #toIntSeq}/{@link #toFloatSeq} — the
     * raw scalars (Long/Double) go straight into a guest-visible array, skipping the
     * N per-element `box_int`/`box_float` crossings a `[Foreign]` would cost. `vals`
     * is a seq of primitives (not pre-wrapped foreigns), so `getArgArray` passes them
     * through untouched.
     */
    /**
     * box_packed_ints / box_packed_floats: a whole `[Int]` / `[Float]` as ONE guest
     * string holding the values' raw bytes — 8 per element, little-endian, one char per
     * byte (0..255, i.e. Latin-1).
     *
     * <p>WHY A STRING: it is the one bulk value every guest accepts in a single
     * crossing. {@link #boxScalarSeq} hands the guest a list VIEW, which is O(1) to
     * make but costs the guest one interop read per element when it copies the data
     * out, and for numpy under GraalPy that is ~2.3 us PER ELEMENT (2.28 ms for 1000
     * int64 even from a Java long[]). GraalPy also refuses a foreign BUFFER as
     * bytes-like (`np.frombuffer(foreign)` is a TypeError). A string crosses whole:
     * `np.frombuffer(s.encode('latin-1'), dtype='<i8')` read 511 us for the same 1000
     * values, and the encode itself is 29 us.
     *
     * <p>Language-agnostic: this only produces bytes. What they mean (dtype, shape) is
     * the provider's business on the other side.
     */
    @TruffleBoundary
    public static MezzeForeign boxPackedInts(MezzeRecord args, String sourceLanguage) {
        Object[] vals = getArgArray(args, "vals");
        char[] out = new char[vals.length * 8];
        for (int i = 0; i < vals.length; i++) {
            long v = ((Number) vals[i]).longValue();
            for (int b = 0; b < 8; b++) out[i * 8 + b] = (char) ((v >>> (8 * b)) & 0xff);
        }
        return new MezzeForeign(new String(out), sourceLanguage);
    }

    /** @see #boxPackedInts */
    @TruffleBoundary
    public static MezzeForeign boxPackedFloats(MezzeRecord args, String sourceLanguage) {
        Object[] vals = getArgArray(args, "vals");
        char[] out = new char[vals.length * 8];
        for (int i = 0; i < vals.length; i++) {
            long v = Double.doubleToRawLongBits(((Number) vals[i]).doubleValue());
            for (int b = 0; b < 8; b++) out[i * 8 + b] = (char) ((v >>> (8 * b)) & 0xff);
        }
        return new MezzeForeign(new String(out), sourceLanguage);
    }

    @TruffleBoundary
    public static MezzeForeign boxScalarSeq(MezzeRecord args, String sourceLanguage) {
        return new MezzeForeign(
            new ForeignContainers.ForeignList(getArgArray(args, "vals")), sourceLanguage);
    }

    /**
     * BUG 2 — build a guest mapping from already-encoded keys and values.
     * Companion to {@link #makeList}, backing a codec's `encode_map` /
     * `encode_record`. Insertion order is preserved so a record's fields reach
     * the guest in declaration order rather than an arbitrary one.
     */
    @TruffleBoundary
    public static MezzeForeign makeDict(MezzeRecord args) {
        return makeDict(args, "mezze");
    }

    @TruffleBoundary
    public static MezzeForeign makeDict(MezzeRecord args, String sourceLanguage) {
        Object[] keys = getArgArray(args, "keys");
        Object[] values = getArgArray(args, "vals");
        if (keys.length != values.length) {
            throw new NativeTypeMismatchException(
                "make_dict needs one value per key, got " + keys.length
                    + " keys and " + values.length + " values");
        }
        java.util.LinkedHashMap<Object, Object> entries = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keys.length; i++) {
            entries.put(keys[i], values[i]);
        }
        return new MezzeForeign(new ForeignContainers.ForeignDict(entries), sourceLanguage);
    }

    // ==================== Members ====================

    @TruffleBoundary
    public static boolean hasMembers(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().hasMembers(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeVariant hasMember(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        String name = getString(args, "name");
        return MezzeVariant.ok(InteropLibrary.getUncached().isMemberReadable(f.getDelegate(), name));
    }

    /**
     * Read a named member. ONE interop message on the happy path.
     *
     * This used to ask {@code isMemberReadable} first and only then
     * {@code readMember} — two messages per read, on the hottest polyglot
     * operation there is. The check is not needed to get the answer: a member
     * that is not there makes {@code readMember} throw
     * UnknownIdentifierException, which {@link #translateException} already
     * turns into the same {@code NotFound{name}}. It only distinguished one
     * case — a member that EXISTS but is not readable, which the check called
     * NotFound and a bare read would call Unsupported. So the probe moved to
     * {@link #readFailure}, where it runs only if the read actually failed and
     * costs a successful read nothing.
     */
    @TruffleBoundary
    public static MezzeForeign readMember(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        return readMemberOn(f, getString(args, "name"));
    }

    /**
     * The body of {@link #readMember}, reachable from a scalar call site.
     *
     * <p>Split out for {@code InlineForeignReadMember}, the BDSL operation that
     * does this read with a CACHED {@code InteropLibrary} instead of
     * {@code getUncached}. That operation needs a slow path with identical
     * semantics, and duplicating the body would be two things to keep in step.
     */
    @TruffleBoundary
    public static MezzeForeign readMemberOn(MezzeForeign f, String name) {
        if (f.isErrored()) return f;
        Object recv = f.getDelegate();
        try {
            Object result = InteropLibrary.getUncached(recv).readMember(recv, name);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(readFailure(recv, name, t), f.getSourceLanguage());
        }
    }

    /**
     * The slow path of {@code InlineForeignReadMember}: anything its cached
     * specialization refuses — an errored receiver, a foreign tagged with an
     * inner-context id, or a member name that is not a String.
     *
     * <p>DELIBERATELY REBUILDS THE RECORD AND GOES THROUGH {@link #inInnerContext}
     * + {@link #readMember}, which is exactly what {@code putPolyglotValueOp}
     * registers. Fidelity matters more than speed here: this path is reached only
     * when the fast one does not apply, and reimplementing the context
     * enter/leave/re-tag by hand would be a second copy of the semantics to keep
     * in step. The record allocation is the price of that, on the cold path only.
     */
    @TruffleBoundary
    public static Object readMemberGeneric(Object fObj, Object nameObj) {
        if (fObj instanceof MezzeForeign f && nameObj instanceof String name) {
            return onForeign(f, g -> readMemberOn(g, name));
        }
        MezzeRecord args = MezzeRecord.fromFields(
                new String[]{"val", "name"}, new Object[]{fObj, nameObj});
        return inInnerContext(args, null, () -> readMember(args));
    }

    /**
     * {@link #inInnerContext} for a caller that already holds the foreign — no argument record (2026-12-22).
     * Every member read / invoke on an INNER-context foreign (js: one context per Mezze thread) takes the
     * generic path by design (see InlineForeignReadMember), and that path built a MezzeRecord per call just to
     * hand two values to {@code inInnerContext}, then looked them up again by name: JFR on
     * `bench/cases/polyglot_js` row 3 put `MezzeRecord.fromFields`' shape lookup and the field reads beside the
     * interop dispatch itself. Same semantics: an errored foreign answers itself; a tagged one is messaged
     * with its context entered and its result re-tagged.
     */
    private static Object onForeign(MezzeForeign f, java.util.function.Function<MezzeForeign, Object> op) {
        // An errored foreign goes to the op, as in inInnerContext: each op answers it its own way (a read
        // returns it, a coercion answers Err).
        Long cid = f.getInnerContextId();
        if (cid == null) return op.apply(f);
        com.oracle.truffle.api.TruffleContext ctx = f.getInnerContext();
        if (ctx == null || ctx.isClosed()) ctx = innerContexts().byId.get(cid);
        if (ctx == null) return op.apply(f);
        Object prev = ctx.enter(null);
        try {
            Object result = op.apply(f);
            return result instanceof MezzeForeign mf ? mf.withInnerContext(cid, ctx) : result;
        } finally {
            ctx.leave(null, prev);
        }
    }

    /**
     * The failure half of a member read, for a caller that already did the read
     * itself with a cached library. Boundaried: it is only reached when the read
     * threw, so it costs a successful read nothing.
     */
    @TruffleBoundary
    public static MezzeForeign readMemberFailure(MezzeForeign f, Object recv, String name, Throwable t) {
        return MezzeForeign.errored(readFailure(recv, name, t), f.getSourceLanguage());
    }

    /**
     * Which InteropError a FAILED member read means. Only reached on failure,
     * so the extra probe here is off the hot path — it preserves the
     * "exists but unreadable reads as NotFound" answer the old pre-check gave.
     */
    @TruffleBoundary
    private static MezzeVariant readFailure(Object recv, String name, Throwable t) {
        if (t instanceof UnsupportedMessageException
                && !InteropLibrary.getUncached(recv).isMemberReadable(recv, name)) {
            return errorNotFound(name);
        }
        return translateException(t);
    }

    @TruffleBoundary
    public static MezzeForeign writeMember(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        Object newVal = getField(args, "new_val");
        if (newVal instanceof MezzeForeign mvErr && mvErr.isErrored()) return mvErr;
        String name = getString(args, "name");
        Object raw = newVal instanceof MezzeForeign mf ? mf.getDelegate() : newVal;
        try {
            InteropLibrary.getUncached().writeMember(f.getDelegate(), name, raw);
            return f;  // fluent: the receiver, so a write can be chained
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    @TruffleBoundary
    public static MezzeForeign invokeMember(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        MezzeForeign badArg = firstErroredArg(args, "args");
        if (badArg != null) return badArg;
        return invokeMemberOn(f, getString(args, "name"), getField(args, "args"));
    }

    /**
     * The body of {@link #invokeMember} from a scalar call site, for
     * {@code InlineForeignInvokeMember} — the BDSL operation that invokes with a
     * CACHED {@code InteropLibrary}. Same split as {@link #readMemberOn}: one body,
     * so the fast and slow paths cannot drift.
     */
    @TruffleBoundary
    public static MezzeForeign invokeMemberOn(MezzeForeign f, String name, Object argsVal) {
        if (f.isErrored()) return f;
        Object marshalled = marshalArgsOrErrored(argsVal, "args");
        if (marshalled instanceof MezzeForeign badArg) return badArg;
        try {
            Object result = InteropLibrary.getUncached().invokeMember(
                f.getDelegate(), name, (Object[]) marshalled);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    /** The failure half of an invoke, for a caller that invoked with a cached library. */
    @TruffleBoundary
    public static MezzeForeign invokeFailure(MezzeForeign f, Throwable t) {
        return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
    }

    /**
     * Marshal an argument seq in ONE pass and ONE allocation: unwrap each
     * {@code MezzeForeign} to its delegate while checking for an errored one.
     *
     * <p>WHAT THIS REPLACES, on every invoke: {@code firstErroredOf} called
     * {@code seq.toArray()}, then {@code argArrayOf} called it AGAIN, then copied
     * into a second array to unwrap — THREE allocations and three passes for a
     * one-element argument list. Invoke allocates 907 bytes a crossing against a
     * read's 395, and invoke is the expensive link in a chain (348 ns against a
     * cached read's 62), so this is the argument half of that difference.
     *
     * <p>Returns the {@code Object[]} on success, or the first errored foreign — an
     * errored ARGUMENT short-circuits the call, so the caller must check the type.
     * The array is built before the error is known, which costs one dead array on a
     * path that is already an error.
     */
    public static Object marshalArgsOrErrored(Object v, String name) {
        if (v instanceof MezzeSeq seq) {
            int n = seq.size();
            Object[] out = new Object[n];
            MezzeForeign bad = null;
            for (int i = 0; i < n; i++) {
                Object x = seq.get(i);
                if (x instanceof MezzeForeign f) {
                    if (f.isErrored() && bad == null) bad = f;
                    out[i] = f.getDelegate();
                } else {
                    out[i] = x;
                }
            }
            return bad != null ? bad : out;
        }
        if (v instanceof Object[] arr) {
            Object[] out = new Object[arr.length];
            MezzeForeign bad = null;
            for (int i = 0; i < arr.length; i++) {
                Object x = arr[i];
                if (x instanceof MezzeForeign f) {
                    if (f.isErrored() && bad == null) bad = f;
                    out[i] = f.getDelegate();
                } else {
                    out[i] = x;
                }
            }
            return bad != null ? bad : out;
        }
        throw notASeq(v, name);
    }

    /**
     * The type-mismatch failure of {@link #marshalArgsOrErrored}, BEHIND A BOUNDARY — and
     * that is not tidiness. Built inline, the message's `getClass().getSimpleName()` was
     * visible to partial evaluation, which inlined `Class.getSimpleName` into itself 496
     * times and gave up with "Too deep inlining, probably caused by recursive inlining":
     * a PERMANENT bailout, so every root that marshals polyglot arguments — any
     * invoke_member or execute in a loop — was never compiled and ran in the interpreter
     * for the life of the process. Nothing reported it; it was found in the JFR
     * `truffle.CompilationFailure` events after a sampling profile showed the "compiled"
     * loop executing interpreter-only profile writes.
     */
    @TruffleBoundary
    private static NativeTypeMismatchException notASeq(Object v, String name) {
        return new NativeTypeMismatchException(
            "Expected Seq for field '" + name + "', got: " +
            (v == null ? "null" : v.getClass().getSimpleName()));
    }

    /** {@link #getArgArray}'s conversion, reachable without a record. */
    public static Object[] argArrayOf(Object v, String name) {
        Object[] raw;
        if (v instanceof MezzeSeq seq) {
            raw = seq.toArray();
        } else if (v instanceof Object[] arr) {
            raw = arr;
        } else {
            throw new NativeTypeMismatchException(
                "Expected Seq for field '" + name + "', got: " +
                (v == null ? "null" : v.getClass().getSimpleName()));
        }
        Object[] out = new Object[raw.length];
        for (int i = 0; i < raw.length; i++) {
            Object x = raw[i];
            out[i] = x instanceof MezzeForeign f ? f.getDelegate() : x;
        }
        return out;
    }

    /** {@link #firstErroredArg}'s check, reachable without a record. */
    public static MezzeForeign firstErroredOf(Object v) {
        Object[] raw;
        if (v instanceof MezzeSeq seq) raw = seq.toArray();
        else if (v instanceof Object[] arr) raw = arr;
        else return null;
        for (Object x : raw) {
            if (x instanceof MezzeForeign mf && mf.isErrored()) return mf;
        }
        return null;
    }

    /**
     * Slow path of {@code InlineForeignInvokeMember}. Rebuilds the record and goes
     * through {@link #inInnerContext} + {@link #invokeMember}, exactly what
     * {@code putPolyglotValueOp} registers — see {@link #readMemberGeneric}.
     */
    @TruffleBoundary
    public static Object invokeMemberGeneric(Object fObj, Object nameObj, Object argsObj) {
        if (fObj instanceof MezzeForeign f && nameObj instanceof String name) {
            return onForeign(f, g -> invokeMemberOn(g, name, argsObj));
        }
        MezzeRecord rec = MezzeRecord.fromFields(
                new String[]{"val", "name", "args"}, new Object[]{fObj, nameObj, argsObj});
        return inInnerContext(rec, null, () -> invokeMember(rec));
    }

    // ==================== Arrays ====================

    @TruffleBoundary
    public static boolean hasArrayElements(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().hasArrayElements(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeVariant arraySize(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        try {
            return MezzeVariant.ok(InteropLibrary.getUncached().getArraySize(f.getDelegate()));
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    @TruffleBoundary
    public static MezzeForeign readArray(MezzeRecord args) {
        return readArrayOn(asForeign(args), getLong(args, "index"));
    }

    /** The body of {@link #readArray}, for a caller that holds the foreign and the index. */
    @TruffleBoundary
    public static MezzeForeign readArrayOn(MezzeForeign f, long index) {
        if (f.isErrored()) return f;
        try {
            Object result = InteropLibrary.getUncached().readArrayElement(
                f.getDelegate(), index);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    @TruffleBoundary
    public static MezzeForeign writeArray(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        Object newVal = getField(args, "new_val");
        if (newVal instanceof MezzeForeign mvErr && mvErr.isErrored()) return mvErr;
        long index = getLong(args, "index");
        Object raw = newVal instanceof MezzeForeign mf ? mf.getDelegate() : newVal;
        try {
            InteropLibrary.getUncached().writeArrayElement(f.getDelegate(), index, raw);
            return f;  // fluent
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    // ==================== Hashes ====================
    //
    // The READ side of {@link #makeDict}. `makeDict` builds a
    // {@link ForeignContainers.ForeignDict}, which is HASH-shaped — it exports
    // hasHashEntries / readHashValue / getHashEntriesIterator, not members — so
    // none of the member or array natives above can read one back. Without
    // these four, a codec could encode a Mezze Map or record into a guest dict
    // and then had no way to decode it: the write side shipped with no mirror.
    //
    // A guest dict from Python or JavaScript is hash-shaped too, so the same
    // four natives read a guest-built mapping and a Mezze-built one alike.

    @TruffleBoundary
    public static boolean hasHashEntries(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().hasHashEntries(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeVariant hashSize(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        try {
            return MezzeVariant.ok(InteropLibrary.getUncached().getHashSize(f.getDelegate()));
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /**
     * Read one entry by key. The key is unwrapped exactly like a call argument:
     * a caller holding a `JvmForeign` key passes the Foreign, and the guest must
     * see the delegate. A bare Mezze value (a Str field name) is passed through
     * as-is — ForeignDict normalizes guest strings to Java Strings on lookup.
     */
    @TruffleBoundary
    public static MezzeForeign readHash(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        Object key = getField(args, "key");
        if (key instanceof MezzeForeign kErr && kErr.isErrored()) return kErr;
        Object rawKey = key instanceof MezzeForeign mf ? mf.getDelegate() : key;
        try {
            Object result = InteropLibrary.getUncached().readHashValue(f.getDelegate(), rawKey);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    /**
     * All entries, as a list-shaped Foreign whose elements are two-element
     * [key, value] lists.
     *
     * Interop hands hash entries back as an ITERATOR, which Mezze has no way to
     * consume — there is no interop-iterator native and adding one would expose a
     * mutable cursor to pure code. Draining it here into the same
     * {@link ForeignContainers.ForeignList} view the rest of the surface already
     * reads keeps `decode_map` to the array natives it already uses for lists.
     */
    @TruffleBoundary
    public static MezzeForeign hashEntries(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            Object iterator = interop.getHashEntriesIterator(f.getDelegate());
            java.util.ArrayList<Object> pairs = new java.util.ArrayList<>();
            while (interop.hasIteratorNextElement(iterator)) {
                pairs.add(interop.getIteratorNextElement(iterator));
            }
            return new MezzeForeign(
                new ForeignContainers.ForeignList(pairs.toArray()), f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    /**
     * A whole guest array as a Mezze seq of Foreigns, in ONE crossing.
     *
     * The read side was per-element: a codec's `decode_list` asked for the size
     * and then called `read_array` once per index, so pulling an N-element guest
     * array into Mezze cost N native calls, N interop messages and N `Result`
     * allocations, plus a Mezze-level recursion to accumulate them. Building a
     * seq the OTHER way is already O(1) — `makeList` hands the guest a view — so
     * the boundary was asymmetric for no reason other than a missing native.
     *
     * The loop belongs on this side of the boundary: it is one
     * {@code @TruffleBoundary} either way, and doing it here pays that cost once
     * instead of N times. Elements stay wrapped as Foreigns, so the caller
     * decodes them exactly as it did before.
     */
    @TruffleBoundary
    public static MezzeVariant arrayToSeq(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            long size = interop.getArraySize(f.getDelegate());
            if (size > Integer.MAX_VALUE) {
                throw new NativeTypeMismatchException(
                    "Guest array of " + size + " elements is too large to read into a seq");
            }
            Object[] elements = new Object[(int) size];
            for (int i = 0; i < elements.length; i++) {
                elements[i] = new MezzeForeign(
                    interop.readArrayElement(f.getDelegate(), i), f.getSourceLanguage());
            }
            return MezzeVariant.ok(MezzeSeq.fromArray(elements));
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /**
     * Write one entry into a hash-shaped Foreign — the mirror of {@link #readHash}
     * and the write side {@code hash_entries}/{@code read_hash} never had. Both key
     * and value are unwrapped like call arguments: a Foreign passes its delegate, a
     * bare Mezze value passes through as-is.
     */
    @TruffleBoundary
    public static MezzeForeign writeHash(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        Object key = getField(args, "key");
        if (key instanceof MezzeForeign kErr && kErr.isErrored()) return kErr;
        Object newVal = getField(args, "new_val");
        if (newVal instanceof MezzeForeign vErr && vErr.isErrored()) return vErr;
        Object rawKey = key instanceof MezzeForeign mf ? mf.getDelegate() : key;
        Object rawVal = newVal instanceof MezzeForeign mv ? mv.getDelegate() : newVal;
        try {
            InteropLibrary.getUncached().writeHashEntry(f.getDelegate(), rawKey, rawVal);
            return f;  // fluent
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    /**
     * Number of elements in an array-shaped Foreign OR entries in a hash-shaped one
     * — the guest's {@code len()}. Unifies {@code array_size}/{@code hash_size} into
     * one verb so the surface has a single `size`, matching how a guest exposes one
     * `len`. Array is checked first (the common case); a mapping falls through to
     * its hash size; anything else is Unsupported.
     */
    @TruffleBoundary
    public static MezzeVariant size(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        InteropLibrary interop = InteropLibrary.getUncached();
        Object recv = f.getDelegate();
        try {
            if (interop.hasArrayElements(recv)) {
                return MezzeVariant.ok(interop.getArraySize(recv));
            }
            if (interop.hasHashEntries(recv)) {
                return MezzeVariant.ok(interop.getHashSize(recv));
            }
            return MezzeVariant.err(errorUnsupported());
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /**
     * A whole iterable Foreign as a Mezze seq of Foreigns, in ONE crossing —
     * generalizing {@link #arrayToSeq} to anything the guest can iterate: a Python
     * generator / range / map object, a JS iterator, a custom {@code __iter__}.
     *
     * An array-shaped Foreign is drained by INDEX (fast path, no iterator). Anything
     * else that {@code hasIterator} is drained through the iterator protocol —
     * getIterator then hasIteratorNextElement/getIteratorNextElement — with the
     * cursor kept entirely inside this native, so no mutable iterator ever reaches
     * pure Mezze code (the same reason {@code hash_entries} drains here rather than
     * exposing {@code iter}/{@code next}).
     */
    /**
     * `box_fn*`: wrap a Mezze function as a guest-callable foreign of {@code lang}.
     * See {@link GuestCallable} for the crossing rules (reference out, values per
     * call, arity owned by the guest, empty effect row owned by the type).
     */
    @TruffleBoundary
    public static MezzeForeign boxFn(MezzeRecord args, String lang) {
        Object f = args.getField("f");
        if (!(f instanceof MezzeFunction fn)) {
            throw new NativeTypeMismatchException("box_fn expects a Mezze function in `f`, got "
                + (f == null ? "nothing" : f.getClass().getSimpleName()));
        }
        Object a = args.getField("arity");
        int arity = a instanceof Long l ? (int) (long) l : -1;
        Object u = args.getField("under");
        Object[] under = Boolean.TRUE.equals(u) ? com.mezze.interpreter.nodes.continuation.TaskMachine.captureHandlers() : null;
        return new MezzeForeign(new GuestCallable(fn, lang, arity, under), lang);
    }

    @TruffleBoundary
    public static MezzeVariant toSeq(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        InteropLibrary interop = InteropLibrary.getUncached();
        Object recv = f.getDelegate();
        String lang = f.getSourceLanguage();
        try {
            if (interop.hasArrayElements(recv)) {
                long size = interop.getArraySize(recv);
                if (size > Integer.MAX_VALUE) {
                    throw new NativeTypeMismatchException(
                        "Guest array of " + size + " elements is too large to read into a seq");
                }
                Object[] elements = new Object[(int) size];
                for (int i = 0; i < elements.length; i++) {
                    elements[i] = new MezzeForeign(interop.readArrayElement(recv, i), lang);
                }
                return MezzeVariant.ok(MezzeSeq.fromArray(elements));
            }
            if (interop.hasIterator(recv)) {
                Object iterator = interop.getIterator(recv);
                java.util.ArrayList<Object> elems = new java.util.ArrayList<>();
                while (interop.hasIteratorNextElement(iterator)) {
                    elems.add(new MezzeForeign(interop.getIteratorNextElement(iterator), lang));
                }
                return MezzeVariant.ok(MezzeSeq.fromArray(elems.toArray()));
            }
            return MezzeVariant.err(errorUnsupported());
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /**
     * Bulk drain + coerce: turn a whole guest array/iterable into a Mezze seq of
     * scalars in ONE crossing — the element loop AND coercion stay host-side, so
     * decoding N numbers costs one boundary hit, not N. Backs a codec's bulk `[Int]`
     * / `[Float]` decode (the per-element `.int{}`/`.float{}` path is O(N) crossings).
     * numpy scalars unwrap via `.item()` per element, same as the scalar coercions.
     */
    @TruffleBoundary
    public static MezzeVariant toIntSeq(MezzeRecord args) {
        return toScalarSeq(args, (lib, v) -> lib.asLong(v));
    }

    @TruffleBoundary
    public static MezzeVariant toFloatSeq(MezzeRecord args) {
        return toScalarSeq(args, (lib, v) -> lib.asDouble(v));
    }

    @TruffleBoundary
    public static MezzeVariant toStrSeq(MezzeRecord args) {
        return toScalarSeq(args, (lib, v) -> lib.asString(v));
    }

    @TruffleBoundary
    public static MezzeVariant toBoolSeq(MezzeRecord args) {
        return toScalarSeq(args, (lib, v) -> lib.asBoolean(v));
    }

    @TruffleBoundary
    private static MezzeVariant toScalarSeq(MezzeRecord args, ScalarCoerce coerce) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        InteropLibrary interop = InteropLibrary.getUncached();
        Object recv = f.getDelegate();
        try {
            if (interop.hasArrayElements(recv)) {
                long size = interop.getArraySize(recv);
                if (size > Integer.MAX_VALUE) {
                    throw new NativeTypeMismatchException(
                        "Guest array of " + size + " elements is too large to read into a seq");
                }
                Object[] out = new Object[(int) size];
                for (int i = 0; i < out.length; i++) {
                    out[i] = coerceElem(interop, interop.readArrayElement(recv, i), coerce);
                }
                return MezzeVariant.ok(MezzeSeq.fromArray(out));
            }
            if (interop.hasIterator(recv)) {
                Object iterator = interop.getIterator(recv);
                java.util.ArrayList<Object> out = new java.util.ArrayList<>();
                while (interop.hasIteratorNextElement(iterator)) {
                    out.add(coerceElem(interop, interop.getIteratorNextElement(iterator), coerce));
                }
                return MezzeVariant.ok(MezzeSeq.fromArray(out.toArray()));
            }
            return MezzeVariant.err(errorUnsupported());
        } catch (Throwable t) {
            return MezzeVariant.err(translateException(t));
        }
    }

    /** Coerce one element with the numpy `.item()` fallback — all host-side, no
     *  crossing back to Mezze per element. */
    private static Object coerceElem(InteropLibrary lib, Object e, ScalarCoerce coerce) throws Exception {
        try {
            return coerce.apply(lib, e);
        } catch (Exception first) {
            Object item = numpyItem(e);
            if (item != null) return coerce.apply(lib, item);
            throw first;
        }
    }

    // ==================== Execution ====================

    @TruffleBoundary
    public static boolean isExecutable(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().isExecutable(f.getDelegate());
    }

    /**
     * The generic half of {@code execute} for InlineForeignExecute; old behaviour exactly.
     *
     * <p>A BOUNDARY, AND IT WAS MISSING ONE: `inInnerContext` looks the context up in a
     * `ConcurrentHashMap`, which is on native-image's runtime-compilation blocklist, and
     * this method is reached from the operation's uncached path. `:cli:installNative`
     * failed on exactly this ("Blocklisted methods are reachable for runtime
     * compilation … executeGeneric") from the day the operation was added (2026-12-17)
     * until the build was next run (2026-12-18) — every JVM gate stayed green meanwhile.
     */
    @TruffleBoundary
    public static Object executeGeneric(Object fObj, Object argsVal) {
        if (fObj instanceof MezzeForeign f) {
            return onForeign(f, g -> executeOn(g, argsVal));
        }
        MezzeRecord args = MezzeRecord.fromFields(
                new String[]{"val", "args"}, new Object[]{fObj, argsVal});
        return inInnerContext(args, null, () -> execute(args));
    }

    /** {@link #executeGeneric} for a prefix followed by a spread sequence
     *  (InlineForeignExecuteSpread): the two are joined into the array form. */
    @TruffleBoundary
    public static Object executeGenericSpread(Object fObj, Object[] prefix, Object rest) {
        if (!(rest instanceof MezzeSeq<?> seq)) throw notASeq(rest, "args");
        Object[] all = new Object[prefix.length + seq.size()];
        System.arraycopy(prefix, 0, all, 0, prefix.length);
        for (int i = 0; i < seq.size(); i++) all[prefix.length + i] = seq.get(i);
        return executeGeneric(fObj, all);
    }

    /** The failure half of an execute whose caller already used a cached library. */
    @TruffleBoundary
    public static MezzeForeign executeFailure(MezzeForeign f, Throwable t) {
        return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
    }

    @TruffleBoundary
    public static MezzeForeign execute(MezzeRecord args) {
        return executeOn(asForeign(args), getField(args, "args"));
    }

    /**
     * The body of {@link #execute}, for a caller that holds the foreign and the arguments (2026-12-22, as
     * readMemberOn / invokeMemberOn). marshalArgsOrErrored is the same unwrap, the same first-errored-argument
     * answer and the same not-a-seq failure that firstErroredArg + getArgArray gave.
     */
    @TruffleBoundary
    public static MezzeForeign executeOn(MezzeForeign f, Object argsVal) {
        if (f.isErrored()) return f;
        Object marshalled = marshalArgsOrErrored(argsVal, "args");
        if (marshalled instanceof MezzeForeign badArg) return badArg;
        Object[] rawArgs = (Object[]) marshalled;
        try {
            Object result = InteropLibrary.getUncached().execute(f.getDelegate(), rawArgs);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    @TruffleBoundary
    public static boolean isInstantiable(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        return InteropLibrary.getUncached().isInstantiable(f.getDelegate());
    }

    @TruffleBoundary
    public static MezzeForeign instantiate(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return f;
        MezzeForeign badArg = firstErroredArg(args, "args");
        if (badArg != null) return badArg;
        Object[] rawArgs = getArgArray(args, "args");
        try {
            Object result = InteropLibrary.getUncached().instantiate(f.getDelegate(), rawArgs);
            return new MezzeForeign(result, f.getSourceLanguage());
        } catch (Throwable t) {
            return MezzeForeign.errored(translateException(t), f.getSourceLanguage());
        }
    }

    // ==================== Meta ====================

    @TruffleBoundary
    public static MezzeVariant typeName(MezzeRecord args) {
        MezzeForeign f = asForeign(args);
        if (f.isErrored()) return carriedErr(f);
        try {
            InteropLibrary lib = InteropLibrary.getUncached(f.getDelegate());
            if (lib.hasMetaObject(f.getDelegate())) {
                Object meta = lib.getMetaObject(f.getDelegate());
                InteropLibrary metaLib = InteropLibrary.getUncached(meta);
                if (metaLib.isMetaObject(meta)) {
                    return MezzeVariant.ok(metaLib.getMetaQualifiedName(meta).toString());
                }
            }
            // Fallback — return the Java class name of the delegate.
            return MezzeVariant.ok(f.getDelegate() == null
                ? "null"
                : f.getDelegate().getClass().getSimpleName());
        } catch (Throwable t) {
            return MezzeVariant.ok("unknown");
        }
    }
}
