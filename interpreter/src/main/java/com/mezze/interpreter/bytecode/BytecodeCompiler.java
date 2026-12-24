package com.mezze.interpreter.bytecode;

import com.mezze.interpreter.nodes.builtin.dsl.NativeHandler;
import com.mezze.interpreter.nodes.builtin.dsl.NativeHandlers;
import com.mezze.interpreter.nodes.builtin.dsl.TypedNativeHandlers;
import com.mezze.interpreter.runtime.MezzeLanguage;
import com.mezze.language.truffleir.BlockIR;
import com.mezze.language.truffleir.OrdKind;
import com.mezze.language.truffleir.NativeHofNames;
import com.mezze.language.truffleir.BoolLitIR;
import com.mezze.language.truffleir.CallDirectIR;
import com.mezze.language.truffleir.CallIndirectIR;
import com.mezze.language.truffleir.CallLocalIR;
import com.mezze.language.truffleir.CallNativeIR;
import com.mezze.language.truffleir.CharLitIR;
import com.mezze.language.truffleir.DoubleLitIR;
import com.mezze.language.truffleir.FieldIR;
import com.mezze.language.truffleir.FunctionIR;
import com.mezze.language.truffleir.IfIR;
import com.mezze.language.truffleir.InlineBinaryOpIR;
import com.mezze.language.truffleir.InterpolatedStringIR;
import com.mezze.language.truffleir.StringPartIR;
import com.mezze.language.truffleir.InlineOp;
import com.mezze.language.truffleir.NativeSignatures;
import com.mezze.language.truffleir.FusedChainIR;
import com.mezze.language.truffleir.SourceIR;
import com.mezze.language.truffleir.StageIR;
import com.mezze.language.truffleir.SinkIR;
import com.mezze.language.truffleir.SlotKind;
import com.mezze.language.truffleir.LongLitIR;
import com.mezze.language.truffleir.CaptureIR;
import com.mezze.language.truffleir.CaseIR;
import com.mezze.language.truffleir.MakeLambdaIR;
import com.mezze.language.truffleir.MakeRecordIR;
import com.mezze.language.truffleir.MakeSeqIR;
import com.mezze.language.truffleir.SeqGetIR;
import com.mezze.language.truffleir.MakeVariantIR;
import com.mezze.language.truffleir.SeqElementIR;
import com.mezze.language.truffleir.MatchIR;
import com.mezze.language.truffleir.NodeIR;
import com.mezze.language.truffleir.PatternIR;
import com.mezze.language.truffleir.CallIndirectScalarIR;
import com.mezze.language.truffleir.DictMethodCallIR;
import com.mezze.language.truffleir.EffectBindingIR;
import com.mezze.language.truffleir.HandleIR;
import com.mezze.language.truffleir.HandlerBindIR;
import com.mezze.language.truffleir.PartialApplyDirectIR;
import com.mezze.language.truffleir.PerformOpIR;
import com.mezze.language.truffleir.FracLitIR;
import com.mezze.language.truffleir.ReadArgIR;
import com.mezze.language.truffleir.ReadCaptureIR;
import com.mezze.language.truffleir.ReadFieldIR;
import com.mezze.language.truffleir.ReadGlobalByHashIR;
import com.mezze.language.truffleir.ReadGlobalFnByHashIR;
import com.mezze.language.truffleir.ReadLocalIR;
import com.mezze.language.truffleir.RecordUpdateIR;
import com.mezze.language.truffleir.StmtIR;
import com.mezze.language.truffleir.StringLitIR;
import com.mezze.language.truffleir.UnitLitIR;
import com.mezze.language.truffleir.WriteLocalIR;
import com.mezze.language.typedast.Hash;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.bytecode.BytecodeLocal;
import com.oracle.truffle.api.nodes.RootNode;

import java.util.HashMap;
import java.util.Map;

/**
 * IR → Bytecode DSL lowering pass — Phase 1 walking skeleton.
 *
 * <p>Sibling of {@code TruffleCompiler} (Kotlin, AST) but emits Truffle
 * 25 Bytecode DSL programs. Written in Java on purpose: the annotation-
 * processor-generated {@link MezzeBytecodeRootNodeGen} is produced in
 * the same {@code compileJava} invocation, so the reference resolves
 * without Gradle wiring gymnastics.
 *
 * <p>Phase 1 supported IR subset:
 * <ul>
 *   <li>{@link LongLitIR}, {@link DoubleLitIR}, {@link BoolLitIR},
 *       {@link StringLitIR}, {@link CharLitIR}, {@link UnitLitIR} —
 *       primitive/object constant push</li>
 *   <li>{@link InlineBinaryOpIR} with {@code op = ADD} — long add</li>
 *   <li>{@link ReadLocalIR} — parameter or local read (uses IR slot
 *       layout {@code [captures..., params..., locals...]}; captures
 *       empty in Phase 1)</li>
 *   <li>{@link WriteLocalIR} — local write</li>
 *   <li>{@link IfIR} — branching (via BDSL built-in {@code IfThenElse})</li>
 *   <li>{@link BlockIR} with {@link StmtIR.Let} + {@link StmtIR.Expr}</li>
 *   <li>{@link CallDirectIR} with ANY arity, scalar-ABI, non-tail-call
 *       — via the variadic {@code CallDirectN} custom operation</li>
 *   <li>{@link MakeRecordIR} — all-Object-storage record construction
 *       (rejects {@code __spread__} entries; those go through AST)
 *       via the {@code MakeRecord} variadic operation</li>
 *   <li>{@link ReadFieldIR} — read a field by name from a
 *       {@link com.mezze.interpreter.values.MezzeRecord}, via the
 *       {@code ReadFieldByName} operation (PIC on Shape + megamorphic
 *       fallback)</li>
 *   <li>{@link RecordUpdateIR} — {@code { ...r, x = 1 }} shape via the
 *       {@code UpdateRecord} operation (boundary-fold to a new
 *       all-object record, overrides existing names + extends the
 *       shape with brand-new update names)</li>
 *   <li>{@link MakeVariantIR} — construct a variant, no-payload and
 *       single-payload forms via {@code MakeVariantNoPayload} and
 *       {@code MakeVariantSinglePayload}</li>
 *   <li>{@link MatchIR} — variant-tag + wildcard patterns only. Chain
 *       of {@code IfThenElse} on {@code VariantTagEquals}, with
 *       {@code UnwrapSinglePayload} for single-payload bindings.
 *       No guards / if-lets / literal / record / seq / string-interp
 *       patterns yet.</li>
 *   <li>{@link MakeSeqIR} — build a {@link com.mezze.datastructures.seq.MezzeSeq}
 *       from element values via the {@code MakeSeq} op. No-spread
 *       only; {@code SeqElementIR.Spread} elements ({@code [x, ...rest]})
 *       are Phase 3+.</li>
 *   <li>{@link CallIndirectIR} — call a {@link MezzeFunction} value.
 *       Function expr evaluated, arg expr (typically a MakeRecordIR)
 *       evaluated, then the {@code CallIndirect} op prepends the
 *       function's {@code closureValues} to the arg list before
 *       invoking. No tail-call variant yet.</li>
 *   <li>{@link MakeLambdaIR} — closure construction. Captures are
 *       read from the caller's frame slots (LoadArgument for arg
 *       slots, LoadLocal for local slots) and packed into a
 *       {@link com.mezze.interpreter.values.MezzeFunction}'s
 *       {@code closureValues} array via the {@code MakeLambda} op.
 *       The callee's CallTarget must already be compiled — same
 *       constraint as {@link CallDirectIR}.</li>
 *   <li>{@link CallNativeIR} — scalar-ABI natives (positional typed
 *       args) whose handler doesn't need a Node reference. Handler
 *       resolved once at build time from
 *       {@link NativeHandlers#handlerOf(String)}, baked into the
 *       bytecode as a constant operand via {@code CallNativeScalar}.
 *       Ops requiring a Node (Async, IndirectCallNode-taking) are
 *       Phase 3.</li>
 * </ul>
 *
 * <p>Anything else is rejected by {@link #supports}. Under the BDSL-only
 * migration plan (docs/perf/bytecode-dsl-migration-2026-07.md, task #278)
 * we don't silently fall back to AST; unsupported programs throw
 * {@link UnsupportedOperationException} at emit time.
 *
 * <p>Multi-root strategy for calls: each callee is compiled to its own
 * standalone {@code BytecodeRootNodes}, we grab its
 * {@code getNode(0).getCallTarget()}, then pass that CallTarget as a
 * constant operand to {@code CallDirectN} in the caller. This means
 * mutual recursion isn't supported yet — a caller's compile requires
 * its callees to be compiled first. Phase 2+ will move to a shared
 * multi-root or lazy CallTarget resolution.
 *
 * <p>Not thread-safe. One instance per compilation session.
 */
public final class BytecodeCompiler {


    /**
     * Field names of the record we yield when Path D lowering is on.
     * See docs/perf/bdsl-effects-path-d-2026-07.md. The driver reads
     * these three fields via MezzeRecord.getField to dispatch the op.
     */
    private static final String[] PERFORM_YIELD_RECORD_FIELDS =
            new String[] { "effect_hash", "op_name", "arg" };

    /** Variant tags for Option Some/None, computed once via BuiltinTypes. */
    private static final int SOME_TAG = com.mezze.language.ast.BuiltinTypes.INSTANCE
            .computeVariantTag(com.mezze.language.ast.BuiltinTypes.SOME, null);
    private static final int NONE_TAG = com.mezze.language.ast.BuiltinTypes.INSTANCE
            .computeVariantTag(com.mezze.language.ast.BuiltinTypes.NONE, null);
    /** Cached field name array for Option payload records ({val = x}). */
    /** `Option.Some`'s payload field. The NAME comes from `BuiltinTypes`,
     *  which already owned it — this array spelled it a second time. It is
     *  NOT `iter::enumerate`'s `val`, which shares only the spelling. */
    /**
     * `MEZZE_NO_FUSED_TAIL=1` declines ALL THREE fused tail-loop tiers, so the
     * same function compiles to the ordinary self-tail loop instead.
     *
     * <p>THIS EXISTS BECAUSE THE TIER'S SIGN DEPENDS ON THE TARGET. Measured
     * 2026-12-13 on `bench/cases/coresurface`, converged, same tier chosen on
     * both targets ({@code MEZZE_TRACE_SELFTAIL} prints `tier=FUSED` for each):
     *
     * <pre>
     *   kernel                            JVM      SVM
     *   1  the fused tail loop            208    2 280
     *   5  THE SAME LOOP off the tier      414      511
     * </pre>
     *
     * The tier SAVES 2x on the JVM and COSTS 4.5x on SVM, which is the target
     * that ships. The suspected mechanism: the tier's purpose is to run the loop
     * "in Java with no per-iteration BDSL dispatch", and SVM AOT-compiles Java
     * once with no profile while its runtime JIT compiles TRUFFLE trees — so the
     * fused loop plausibly never gets optimised, where the bytecode loop it
     * replaced does.
     *
     * <p>An ENV SWITCH rather than two builds on purpose: it makes the A/B two
     * runs of ONE binary, so no build-to-build variance can be mistaken for the
     * effect. It only affects which bytecode is emitted, never semantics — every
     * kernel's checksum is identical both ways.
     *
     * <p>READ AT THE CALL SITE, NOT IN A `static final` — and that is the whole
     * reason this method exists rather than a field. Written as
     * `private static final boolean NO_FUSED_TAIL = System.getenv(..) != null`
     * it worked perfectly on the JVM (`MEZZE_TRACE_SELFTAIL` went from 3 FUSED
     * functions to 0) and HAD NO EFFECT WHATSOEVER IN A NATIVE IMAGE — 3 FUSED
     * either way, with the variable set at build time, at run time, or both.
     * SVM runs class initialisers during the image build and folds the result
     * into a constant, so a `static final` env read is frozen to whatever the
     * builder saw. Two native binaries and four measurement runs were spent on
     * an A/B that could not vary. Every OTHER env flag in this file —
     * `MEZZE_TRACE_SELFTAIL` right below — calls `System.getenv` inline at its
     * use site, which is why those work in native images; this now matches.
     */
    private static boolean noFusedTail() {
        return System.getenv("MEZZE_NO_FUSED_TAIL") != null;
    }

    /**
     * Whether to decline all three fused tail-loop tiers for this compilation.
     *
     * <p>**THE TIER IS DECLINED BY DEFAULT WHEN RUNNING AOT**, because it is an
     * optimisation on the JVM and a large pessimisation on SVM. A/B'd with ONE
     * binary measured twice (`MEZZE_NO_FUSED_TAIL`), every checksum identical:
     *
     * <pre>
     *   coresurface, n=2e7            SVM on   SVM off        JVM on   JVM off
     *     control, positional loop     2 416       519           211       415
     *     option match                 2 472       521
     *     variant match                2 243       531
     *     tier control (already off)     534       520           416       413
     *
     *   dispatch_probe, 20M iters, ms  SVM on   SVM off
     *     direct (2P)                     48        15
     *     via_3p (3P)                     82        12
     *     via_ability (2P)                48        13
     *     via_hof (never fused)           96       102
     * </pre>
     *
     * So the tier saves ~2x on the JVM and costs 3.2x-6.8x on SVM, which is the
     * target that ships. Confirmed for the 2P and 3P tiers; **the 1P tier is
     * gated on the same mechanism without its own A/B, because no bench case in
     * 60 reaches it** — a scan of every built case found FUSED functions only at
     * params=2 and params=3.
     *
     * <p>SUSPECTED MECHANISM, still a hypothesis: the tier's purpose is to run
     * the loop in Java with no per-iteration BDSL dispatch, and SVM AOT-compiles
     * Java once with no profile while its runtime JIT compiles TRUFFLE trees. The
     * fused loop therefore never gets optimised, where the bytecode loop it
     * replaced does. If that is the cause, the real repair is to make the fused
     * loop Truffle-compilable rather than to decline it, and this gate is the
     * measured stopgap — it recovers 3.2x-6.8x today without touching semantics.
     *
     * <p>BOTH OVERRIDES EXIST SO THE INVERSION STAYS RE-MEASURABLE when Truffle
     * or SVM changes: `MEZZE_FORCE_FUSED_TAIL=1` puts the tier back on under AOT,
     * `MEZZE_NO_FUSED_TAIL=1` takes it off anywhere. Read inline rather than from
     * a `static final`, because SVM folds class initialisers at image build time
     * and a `static final` env read is frozen to whatever the builder saw.
     *
     * <p>KNOWN GAP: this is evaluated wherever the COMPILER runs, so any function
     * whose bytecode was produced ahead of time on the JVM and carried into the
     * image keeps its fused form. The kernels above are compiled at runtime, so
     * they are covered; the precompiled stdlib snapshot needs checking
     * separately.
     */
    /**
     * `__native_seq_concat { xs = [literal…], ys = e }` as {prefix literal, e}, or null.
     * `seq::concat` is a one-line wrapper around that native and is inlined into its
     * caller, so this is the form a `seq::concat` with a literal left side arrives in.
     */
    private static NodeIR[] literalPrefixConcat(NodeIR args) {
        if (!(args instanceof CallNativeIR cn) || !"__native_seq_concat".equals(cn.getName())) return null;
        NodeIR xs = null, ys = null;
        if (cn.getArgs().size() == 2) {
            xs = cn.getArgs().get(0);
            ys = cn.getArgs().get(1);
        } else if (cn.getArg() instanceof MakeRecordIR rec && rec.getFields().size() == 2) {
            for (FieldIR fld : rec.getFields()) {
                if ("xs".equals(fld.getName())) xs = fld.getValue();
                else if ("ys".equals(fld.getName())) ys = fld.getValue();
            }
        }
        if (!(xs instanceof MakeSeqIR lit) || ys == null || lit.getElements().isEmpty() || !literalSeqOnly(lit)) return null;
        return new NodeIR[] { lit, ys };
    }

    /** Every element written out, none spread. */
    private static boolean literalSeqOnly(MakeSeqIR lit) {
        for (SeqElementIR el : lit.getElements()) {
            if (!(el instanceof SeqElementIR.Regular)) return false;
        }
        return true;
    }

    private static boolean fusedTailDeclined() {
        if (System.getenv("MEZZE_FORCE_FUSED_TAIL") != null) return false;
        if (System.getenv("MEZZE_NO_FUSED_TAIL") != null) return true;
        return com.oracle.truffle.api.TruffleOptions.AOT;
    }

    private static final String[] VAL_FIELD =
        new String[] { com.mezze.language.ast.BuiltinTypes.VAL_FIELD };

    private final MezzeLanguage language;

    /**
     * Resolve a Truffle Source for a FunctionIR's source file. Returns null on
     * unreadable files.
     *
     * #356 — this used to build and cache its OWN Source, with the basename as
     * name and always re-read from disk. That made a second Source object for a
     * file this process already had one of: a breakpoint resolves against the
     * Source a section was built from, so the BDSL path's sections were
     * invisible to a breakpoint set through the AST path's Source, and an
     * unsaved buffer registered via SourceHelper.register was silently ignored
     * in favour of whatever was on disk. One registry now owns the answer.
     */
    private com.oracle.truffle.api.source.Source resolveSource(String path) {
        return com.mezze.interpreter.runtime.SourceHelper.sourceFor(path);
    }

    /**
     * Convert a {@link com.mezze.language.truffleir.SourceInfo}'s
     * line/col range into a Truffle {@code (charIndex, length)} pair via
     * {@code Source.createSection}. Returns null if any coordinate is
     * out of range (avoids crashing on desugared / synthetic nodes).
     */
    private int[] toCharRange(com.oracle.truffle.api.source.Source source,
                              com.mezze.language.truffleir.SourceInfo si) {
        if (source == null || si == null) return null;
        try {
            var section = source.createSection(
                    si.getStartLine(), si.getStartCol(),
                    si.getEndLine(), si.getEndCol());
            return new int[] { section.getCharIndex(), section.getCharLength() };
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The char range a `let` STATEMENT should present to the debugger.
     *
     * Normally the let's own section — but a `let f = {…} -> do …` spans its
     * whole body, and that makes a line breakpoint set INSIDE the body resolve
     * to the DECLARATION instead of to the statement the user pointed at.
     *
     * The ordering is what does it. `setBreakpoints` arrives before the program
     * is evaluated, so at install time no root is loaded and nothing can match.
     * As roots then load, Truffle resolves the breakpoint against the first
     * section that CONTAINS the requested line — and the enclosing declaration
     * in `__entry__` contains every line of the function it defines. The
     * debugger stopped at the top level having never entered the function:
     * measured, a breakpoint on line 2 resolved to `[1:1-4:8]`, the whole
     * `let calc = {a, b} -> do …`.
     *
     * Clamping a lambda-valued let to its HEAD LINE leaves the body's own
     * statements as the only sections containing their lines. The declaration
     * stays breakpointable — on the line it is actually written on.
     */
    private int[] toStatementCharRange(com.oracle.truffle.api.source.Source source,
                                       com.mezze.language.truffleir.SourceInfo si,
                                       boolean clampToHeadLine) {
        if (source == null || si == null) return null;
        if (!clampToHeadLine || si.getEndLine() <= si.getStartLine()) {
            return toCharRange(source, si);
        }
        try {
            var head = source.createSection(si.getStartLine());
            return new int[] { head.getCharIndex(), head.getCharLength() };
        } catch (Exception e) {
            // A clamp that cannot be built is no reason to lose the statement
            // entirely — fall back to the unclamped section.
            return toCharRange(source, si);
        }
    }

    /**
     * Cache of already-compiled callee CallTargets, keyed by hash.
     * Populated by {@link #compileWithCallees} before a caller is
     * emitted so its CallDirect2 sites can bake in the callee's target.
     */
    private final Map<Hash, CallTarget> compiledCallTargets = new HashMap<>();

    /**
     * #304 — evict stub CallTargets (LazyStubRootNode) and orphan
     * trampolines (attachInner never called) from the per-BDSL-compiler
     * cache at parse() time. Called by MezzeLanguage.parse() alongside
     * userStubCache.clear() so a stale stub/orphan from a disposed
     * context can't be resolved to on the next test.
     */
    public void invalidateStubs() {
        compiledCallTargets.values().removeIf(ct -> {
            if (ct instanceof com.oracle.truffle.api.RootCallTarget rct) {
                var root = rct.getRootNode();
                if (root instanceof LazyStubRootNode) return true;
                if (root instanceof TrampolineRootNode t
                        && t.getInnerTarget() == null) return true;
            }
            return false;
        });
    }

    /**
     * Remove an unattached trampoline that {@link #compile} registered
     * before crashing mid-emit. Without this cleanup, subsequent
     * {@code supports()} calls find the trampoline as "local" (already
     * in {@link #compiledCallTargets}) and skip the {@link LazyStubRootNode}
     * fallback — the {@code !localMl} guard in the {@code MakeLambdaIR}
     * handler treats local entries as "will be attached later", which is
     * false when the compile that registered them failed.
     *
     * <p>Called by {@code eagerCompileReachable} in the catch block.
     */
    public void evictUnattachedTrampoline(Hash hash) {
        CallTarget ct = compiledCallTargets.get(hash);
        if (ct != null && isUnattachedTrampoline(ct)) {
            compiledCallTargets.remove(hash);
        }
    }

    /**
     * #356 — set by {@link #compile} at the top of each fn compile.
     * Non-null iff BDSL debug instrumentation is on AND the fn's source
     * file could be resolved. Read by {@link #emitNode} to decide
     * whether to emit StatementTag / SourceSection wraps.
     */
    private com.oracle.truffle.api.source.Source currentSource;

    /**
     * #374 — set by {@link #compileEntryFn} while emitting the outermost
     * {@code BlockIR} of {@code __entry__}. Non-empty means "for these
     * StmtIR.Let object identities, wrap the value in a RegisterGlobal op
     * so top-level {@code let x = ...} publishes {@code x} into the
     * enclosing MezzeContext's globals + test-inspection maps".
     * Empty set (the default) leaves normal function-body emit unchanged
     * — every StmtIR.Let stays a pure StoreLocal.
     *
     * <p>Identity map, not by (slot, name), because a nested block inside
     * {@code __entry__.body} may legitimately re-use a slot and we only
     * want the semantic to fire on the outermost statement level.
     */
    /** One-shot: set by {@link #compileEntryFn} and consumed by the next
     *  {@link #compile}, which captures it before any nested compile can see it. */
    private boolean compilingEntry = false;

    private java.util.IdentityHashMap<StmtIR.Let, Boolean> entryTopLevelLets =
            new java.util.IdentityHashMap<>();

    /**
     * #443 Day 10 — slot → let-init map for fusion peel. When emitting a
     * BlockIR, each StmtIR.Let records (slot, RHS) here; when leaving the
     * block, entries are removed. The fusion peel consults this map to
     * resolve a ReadLocalIR into its defining expression so that
     * {@code let xs = seq::range{...}; xs.fold(...)} peels the same as
     * the inline form. Only "stable" defs are recorded — the peel checks
     * that the slot hasn't been reassigned since (single-def scope).
     *
     * <p>Kept as an instance field (not threaded through call args) to
     * avoid churning every emit method signature. Since compilation is
     * single-threaded per compiler instance, this is safe.
     */
    private final java.util.HashMap<Integer, NodeIR> currentLetInits =
            new java.util.HashMap<>();

    // ── Self-tail-loop context ──────────────────────────────────────
    // When a function's only tail-calls are self-recursive scalar-ABI
    // CallDirectIR, we compile the body as a BDSL While loop instead
    // of throwing/catching TailCallException per iteration.  These
    // fields are set during self-tail-loop compilation and cleared
    // afterwards.  emitNode reads them to redirect param reads and
    // rewrite self-tail-call sites.
    private boolean inSelfTailLoop;
    private BytecodeLocal[] selfTailParamLocals;
    private BytecodeLocal selfTailContinueFlag;
    private int selfTailCaptureCount;
    private Hash selfTailHash;

    // ── Local lambda devirtualization ─────────────────────────────────
    // Maps local slot → MakeLambdaIR for `let` bindings that assign a
    // lambda. Used by CallIndirectScalarIR emission to convert indirect
    // calls on known-constant lambdas into direct calls, eliminating
    // the 30×+ overhead of the CallIndirectScalar1 PIC path.
    private final java.util.HashMap<Integer, MakeLambdaIR> localLambdas = new java.util.HashMap<>();

    // ── Captured-lambda devirtualization ──────────────────────────────
    // Pre-analyzed mapping: childFunctionHash → captureIndex → binding.
    // When a function `go` captures a let-bound lambda `mul` from its
    // parent, this map records the relationship so compile() can emit
    // CallDirect instead of CallIndirect for ReadCapture-based calls.
    // Built by preAnalyzeCapturedLambdas() before compileWithCallees().
    private final java.util.HashMap<Hash, java.util.HashMap<Integer, CapturedLambdaBinding>>
            capturedLambdaDevirt = new java.util.HashMap<>();

    // Hash of the function currently being compiled — set at the start
    // of compile() so the CallIndirectScalarIR handler can look up the
    // capturedLambdaDevirt map.
    private Hash currentFunctionHash;

    private static final class CapturedLambdaBinding {
        final Hash lambdaHash;
        final int lambdaCaptureCount;
        CapturedLambdaBinding(Hash lambdaHash, int lambdaCaptureCount) {
            this.lambdaHash = lambdaHash;
            this.lambdaCaptureCount = lambdaCaptureCount;
        }
    }

    /**
     * Optional external CallTarget resolver — used when this compiler
     * is invoked from the runtime path where callee CallTargets already
     * live in {@link MezzeLanguage}'s shared stdlib cache rather than
     * this compiler's local map. Set once at construction. Null means
     * "only look at compiledCallTargets" (the test / standalone mode).
     */
    private final java.util.function.Function<Hash, CallTarget> externalResolver;

    public BytecodeCompiler(MezzeLanguage language) {
        this(language, null);
    }

    public BytecodeCompiler(MezzeLanguage language,
                            java.util.function.Function<Hash, CallTarget> externalResolver) {
        this.language = language;
        this.externalResolver = externalResolver;
    }

    /**
     * True iff {@code target} is a {@link TrampolineRootNode} whose inner
     * BDSL root has not yet been attached. Such a target cannot be
     * executed — {@link TrampolineRootNode#execute} throws
     * "executed before attachInner" — so callers must route via a
     * {@link LazyStubRootNode} instead. This condition arises when the
     * trampoline is pre-registered for self-recursion resolution
     * ({@link #compileWithCallees}) or eagerly published by an outer
     * emit whose callee is still mid-compile (SVM AOT loses the JVM's
     * lucky ordering that hides this bug).
     */
    static boolean isUnattachedTrampoline(CallTarget target) {
        return target instanceof com.oracle.truffle.api.RootCallTarget rct
                && rct.getRootNode() instanceof TrampolineRootNode t
                && t.getInnerTarget() == null;
    }

    /** Look up a callee CallTarget: local map first, then external resolver. */
    private CallTarget resolveCallTarget(Hash hash) {
        CallTarget ct = compiledCallTargets.get(hash);
        if (ct != null) return ct;
        // #391 Step 4b Commit 4 — Option A empirical probe. Design in
        // docs/effects/bdsl-eager-closure-makelambda.md §3–§5. Reframing:
        // closure-adaptation is done inline by CallIndirect via
        // MezzeFunction.getClosureValues() — NOT by the baked CT itself.
        // MakeLambda's ConstantOperand CT is never invoked directly by
        // BDSL; only through the MezzeFunction wrapper (which carries the
        // correct closureValues from the Variadic captures). So baking the
        // eager trampoline CT for BOTH closureless AND closure-bearing is
        // safe. Q2 already proved zero closure-bearing hits at CallDirect
        // sites; the fallback branch was defensive scaffolding.
        if (!"0".equals(System.getenv("MEZZE_EAGER")) && language != null) {
            var slot = language.getSlotTable().get(hash);
            if (slot != null && slot.isPublished()) {
                if ("1".equals(System.getenv("MEZZE_EAGER_DEBUG"))) {
                    var ir = language.lookupFunctionIR(hash);
                    if (ir != null && ir.getCaptureSlots() != null
                            && !ir.getCaptureSlots().isEmpty()) {
                        EAGER_CLOSURE_BEARING_FALLBACK.incrementAndGet();
                    }
                }
                ct = slot.getCallTarget();
                compiledCallTargets.put(hash, ct);
                return ct;
            }
        }
        if (externalResolver != null) {
            ct = externalResolver.apply(hash);
            if (ct != null) {
                // Cache locally so subsequent supports()/emit sees it
                // without re-hitting the external resolver.
                compiledCallTargets.put(hash, ct);
            }
        }
        return ct;
    }

    // #391 Step 4b counters (doc §6 Q1/Q2 data-gathering).
    private static final java.util.concurrent.atomic.AtomicLong
            EAGER_CLOSURE_BEARING_FALLBACK = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong
            MAKELAMBDA_CLOSURELESS = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong
            MAKELAMBDA_TOTAL = new java.util.concurrent.atomic.AtomicLong();

    public static long getEagerClosureBearingFallbacks() { return EAGER_CLOSURE_BEARING_FALLBACK.get(); }
    public static long getMakeLambdaClosureless() { return MAKELAMBDA_CLOSURELESS.get(); }
    public static long getMakeLambdaTotal() { return MAKELAMBDA_TOTAL.get(); }

    /**
     * True iff {@code target} is a BDSL-compiled callee. AST callees use
     * {@code MezzeFunctionRootNode}; BDSL callees are either a
     * {@link TrampolineRootNode} wrapper (paramCount &gt; 0 or has
     * tail-calls) or a bare {@link MezzeBytecodeRootNode}-generated
     * root (paramCount == 0 non-tail).
     *
     * <p>Used at emit time to skip caller-side scalar-marker prepend
     * when the callee is BDSL — the marker would be dead weight because
     * {@link TrampolineRootNode#normalizeArgs} strips it anyway.
     * Skipping saves ~5-10 ns per hot arity-1 call.
     */
    private static boolean isBdslCallee(CallTarget target) {
        if (!(target instanceof com.oracle.truffle.api.RootCallTarget rct)) return false;
        var root = rct.getRootNode();
        return root instanceof TrampolineRootNode
                || root instanceof MezzeBytecodeRootNode;
    }

    /**
     * True iff the trampoline carries hidden {@code __dict_<op>} params
     * that need runtime dict-fallback resolution. Bypassing such a
     * trampoline at a CallDirect site passes the caller's raw arg
     * straight to the inner BDSL root, where the dict slot receives the
     * arg value (typically an empty record) instead of the resolved impl
     * function → {@code UnsupportedSpecializationException} at
     * {@code CallIndirect}.
     */
    private static boolean trampolineHasDictParams(TrampolineRootNode tramp) {
        String[] names = tramp.getParameterNames();
        if (names == null) return false;
        for (String name : names) {
            if (com.mezze.language.ast.MagicParams.INSTANCE.isDict(name)) return true;
        }
        return false;
    }

    /**
     * True iff {@code ir} uses only IR node types this compiler can
     * lower. Bail early instead of building a partial BDSL program that
     * would later throw at an unsupported node. Callers MUST also check
     * that any {@link CallDirectIR} target has already been compiled
     * (its Hash present in {@link #compiledCallTargets}); the walker
     * doesn't validate that.
     */
    public boolean supports(FunctionIR given) {
        final FunctionIR ir = com.mezze.interpreter.runtime.NativeContractRewrite.apply(given, language == null ? null : language::lookupFunctionIR);
        // Captures are laid out at the head of the argument list — see
        // MezzeFunctionRootNode's convention: args[0..captureCount-1] are
        // closure values, args[captureCount..] are user parameters. We
        // treat both as LoadArgument slots at emit time.
        int argCount = ir.getCaptureSlots().size() + ir.getParamSlots().size();
        LAST_REJECTION.remove();
        boolean ok = supportsNode(ir.getBody(), argCount);
        if (!ok && STATS_ENABLED) {
            String key = LAST_REJECTION.get();
            if (key == null) key = "<unknown>";
            REJECTION_COUNTS.computeIfAbsent(key, k -> new java.util.concurrent.atomic.AtomicLong())
                    .incrementAndGet();
        }
        // NB: LAST_REJECTION is intentionally left set on failure so the
        // caller (MezzeLanguage.bdslCompileError) can name the rejected
        // node. It is cleared at the head of the next supports() call.
        return ok;
    }

    private static final boolean STATS_ENABLED =
            System.getenv("MEZZE_BDSL_STATS") != null
                && !"0".equals(System.getenv("MEZZE_BDSL_STATS"));
    private static final ThreadLocal<String> LAST_REJECTION = new ThreadLocal<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>
            REJECTION_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();

    public static java.util.Map<String, Long> getRejectionCounts() {
        var out = new java.util.LinkedHashMap<String, Long>();
        REJECTION_COUNTS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .forEach(e -> out.put(e.getKey(), e.getValue().get()));
        return out;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>
            CRASH_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Bucket an emit-time throwable by exception type + Mezze caller of
     *  the throwing frame + a short prefix of the exception message. The
     *  first (top) frame is usually the generated Truffle Builder's
     *  failArgument/failState — recording only that collapses all 48
     *  distinct call sites into one bucket. What we want is the Mezze
     *  emit method that CALLED into the Builder, plus enough of the
     *  message to distinguish which Builder invariant it tripped. */
    public static void noteCrash(Throwable t) {
        if (!STATS_ENABLED || t == null) return;
        String type = t.getClass().getSimpleName();
        if (type == null || type.isEmpty()) type = t.getClass().getName();
        StackTraceElement frame = firstMezzeCallerFrame(t);
        String msg = shortMessage(t.getMessage());
        StringBuilder key = new StringBuilder(type);
        if (frame != null) {
            key.append(" @ ").append(shortClassName(frame.getClassName()))
               .append(".").append(frame.getMethodName())
               .append(":").append(frame.getLineNumber());
        }
        if (msg != null) key.append(" [").append(msg).append("]");
        CRASH_COUNTS.computeIfAbsent(key.toString(),
                k -> new java.util.concurrent.atomic.AtomicLong())
                .incrementAndGet();
    }

    /** First stack frame in com.mezze.interpreter.bytecode.* other than the
     *  auto-generated Truffle Builder itself — that is, the human-written
     *  emit method that made the invalid Builder call. */
    private static StackTraceElement firstMezzeCallerFrame(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            for (StackTraceElement f : cur.getStackTrace()) {
                String cn = f.getClassName();
                if (!cn.startsWith("com.mezze.")) continue;
                if (cn.contains("Gen$") || cn.endsWith("Gen")) continue;
                return f;
            }
        }
        return null;
    }

    private static String shortMessage(String m) {
        if (m == null) return null;
        int nl = m.indexOf('\n');
        if (nl >= 0) m = m.substring(0, nl);
        int cap = 80;
        return m.length() > cap ? m.substring(0, cap) + "…" : m;
    }

    private static String shortClassName(String fqcn) {
        int i = fqcn.lastIndexOf('.');
        return i < 0 ? fqcn : fqcn.substring(i + 1);
    }

    public static java.util.Map<String, Long> getCrashCounts() {
        var out = new java.util.LinkedHashMap<String, Long>();
        CRASH_COUNTS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .forEach(e -> out.put(e.getKey(), e.getValue().get()));
        return out;
    }

    private static void markReject(NodeIR node, String extra) {
        // Always record (cheap ThreadLocal set) so supports()==false can
        // name the exact blocking node in the surfaced error, not just a
        // terse "reason=unsupported". Only capture the FIRST (deepest)
        // rejection so we know the actual blocking node type — outer
        // wrappers set it too but we don't overwrite.
        if (LAST_REJECTION.get() == null) {
            String label = (node == null) ? "<null>" : node.getClass().getSimpleName();
            if (extra != null) label += ":" + extra;
            LAST_REJECTION.set(label);
        }
    }

    /**
     * The node label recorded by the most recent {@link #supports} call
     * that returned false, or {@code null} if it succeeded. Set as a
     * side effect of {@link #supports}; read immediately after a false
     * result to surface WHICH IR node shape was rejected. Not thread-safe
     * across interleaved supports() calls beyond the single ThreadLocal.
     */
    public String lastRejectionReason() {
        return LAST_REJECTION.get();
    }

    private boolean supportsNode(NodeIR node, int argCount) {
        if (node instanceof LongLitIR) return true;
        if (node instanceof DoubleLitIR) return true;
        if (node instanceof BoolLitIR) return true;
        if (node instanceof StringLitIR) return true;
        if (node instanceof CharLitIR) return true;
        if (node instanceof UnitLitIR) return true;
        if (node instanceof ReadLocalIR) return true;
        if (node instanceof ReadGlobalByHashIR) return true;
        if (node instanceof ReadGlobalFnByHashIR) return true;
        if (node instanceof FracLitIR) return true;
        if (node instanceof ReadArgIR) return true;
        if (node instanceof ReadCaptureIR) return true;
        if (node instanceof EffectBindingIR) return true;
        if (node instanceof FusedChainIR chain) {
            // Canon-emit contract (#446): canonicalizer must only produce
            // shapes emit can handle. Accept unconditionally here; if emit
            // refuses at runtime, it throws and MezzeLanguage buckets it
            // as emit-crash. Without this branch (removed by oversight
            // when Phase 4b landed), supports() rejects at line 864 and
            // emit is never given a chance — which crashed all
            // fusion-producing user programs like bench/cases/sum_fold.
            //
            // #446 Phase 5 fix: walk into the FusedChainIR's embedded
            // MakeLambdaIR nodes (in stages + sink) so their function hashes
            // get pre-compiled into compiledCallTargets. Without this, the
            // emitter resolves them via LazyStub → TrampolineRootNode whose
            // inner is never attached, crashing with "executed before
            // attachInner". The non-fused path pre-compiles these at the
            // MakeLambdaIR supportsNode handler (below); the fused path
            // must do the same.
            for (var stage : chain.getStages()) {
                if (stage instanceof StageIR.Map ms && !supportsNode(ms.getF(), argCount)) return false;
                if (stage instanceof StageIR.Filter fs && !supportsNode(fs.getP(), argCount)) return false;
            }
            var sink = chain.getSink();
            if (sink instanceof SinkIR.Fold fold) {
                if (!supportsNode(fold.getF(), argCount)) return false;
                if (!supportsNode(fold.getInit(), argCount)) return false;
            }
            if (sink instanceof SinkIR.ForEach fe && !supportsNode(fe.getF(), argCount)) return false;
            if (sink instanceof SinkIR.Any a && !supportsNode(a.getP(), argCount)) return false;
            if (sink instanceof SinkIR.All a && !supportsNode(a.getP(), argCount)) return false;
            if (sink instanceof SinkIR.Find f && !supportsNode(f.getP(), argCount)) return false;
            if (sink instanceof SinkIR.Reduce r && !supportsNode(r.getF(), argCount)) return false;
            // Source expressions (range start/end, opaque/raw-seq source) also
            // need to be walked so their sub-expressions compile cleanly.
            var src = chain.getSource();
            if (src instanceof SourceIR.RangeSeq rs) {
                if (!supportsNode(rs.getStart(), argCount)) return false;
                if (!supportsNode(rs.getEnd(), argCount)) return false;
            }
            if (src instanceof SourceIR.RangeStepSeq rss) {
                if (!supportsNode(rss.getStart(), argCount)) return false;
                if (!supportsNode(rss.getEnd(), argCount)) return false;
                if (!supportsNode(rss.getStep(), argCount)) return false;
            }
            if (src instanceof SourceIR.RawSeq rs && !supportsNode(rs.getXs(), argCount)) return false;
            if (src instanceof SourceIR.RawList rl && !supportsNode(rl.getXs(), argCount)) return false;
            if (src instanceof SourceIR.RawBytes rb && !supportsNode(rb.getXs(), argCount)) return false;
            if (src instanceof SourceIR.RawCursor rc && !supportsNode(rc.getXs(), argCount)) return false;
            if (src instanceof SourceIR.Opaque os && !supportsNode(os.getExpr(), argCount)) return false;
            // Walk fallback so its MakeLambdaIR hashes get pre-compiled.
            // Without this, emitNode falling back to chain.getFallback()
            // encounters MakeLambdaIR refs whose function wasn't pre-compiled,
            // causing "TrampolineRootNode executed before attachInner".
            if (chain.getFallback() != null && !supportsNode(chain.getFallback(), argCount)) return false;
            return true;
        }
        if (node instanceof PerformOpIR p) {
            // arg is evaluated then handed to PerformD chain-dispatch.
            // The Mut fast path lowers the raw `act` lambda directly (no
            // wrapper record on the stack) to preserve the marker fast
            // path.
            return supportsNode(p.getArg(), argCount);
        }
        if (node instanceof HandleIR h) {
            // Every HandleIR compiles to inline BDSL ops
            // (PushHandlerChain / body / PopHandlerChain wrapped in
            // TryCatchOtherwise with UnwrapAbortValue in the catch branch).
            // See emit for shape. Single-shot semantics apply — handler
            // impls that use multi-shot resume (Generator.AsStream) won't
            // behave correctly, but those live in stdlib functions that
            // already carry their own effect-safety story; if a user
            // writes a multi-shot handler in a BDSL-compiled fn they get
            // fall-through-only semantics (same as PerformD).
            //
            // Partial-discharge Handles that need a MezzeSuspend built
            // around the body continuation — force-able under a wider
            // chain — don't fit this inline pattern (would need a
            // MakeSuspended op capturing bodyNode as a sub-CallTarget).
            // perf loss, correct semantics.
            if (!h.getStaticallyFullyDischarges()) {
                markReject(node, "partial-handle-under-lazy-effects");
                return false;
            }
            for (HandlerBindIR hb : h.getHandlers()) {
                if (hb.getParams() != null && !supportsNode(hb.getParams(), argCount)) {
                    return false;
                }
            }
            return supportsNode(h.getBody(), argCount);
        }
        if (node instanceof WriteLocalIR w) {
            return supportsNode(w.getValue(), argCount);
        }
        if (node instanceof InlineBinaryOpIR bin) {
            // All 15 InlineOps proxy through the AST's DirectXxxNode
            // @Specialization logic — see @OperationProxy annotations
            // on MezzeBytecodeRootNode.
            InlineOp op = bin.getOp();
            boolean unary = op == InlineOp.NEG || op == InlineOp.NOT;
            if (!supportsNode(bin.getLeft(), argCount)) return false;
            if (!unary && !supportsNode(bin.getRight(), argCount)) return false;
            return true;
        }
        if (node instanceof IfIR i) {
            return supportsNode(i.getCond(), argCount)
                && supportsNode(i.getThenBr(), argCount)
                && supportsNode(i.getElseBr(), argCount);
        }
        if (node instanceof BlockIR blk) {
            for (StmtIR s : blk.getStmts()) {
                NodeIR child = (s instanceof StmtIR.Let l) ? l.getValue()
                             : ((StmtIR.Expr) s).getNode();
                if (!supportsNode(child, argCount)) return false;
                // #361 — non-tail Expr stmts that could yield MezzeSuspend
                // are handled at runtime by CheckSuspendedThrow at emit time
                // and an outer TryCatch(SuspendedInBlockException) wrapping
                // the function body (see beginRoot emit). AST's BlockNode
                // wraps remaining stmts in a ComposedBlockThunk on suspend;
                // BDSL propagates the suspended value as the fn's return.
                // Suspend-in-middle-of-block is rare in practice — Path E
                // (LAZY_EFFECTS on) already installs a Handle over most
                // effect uses, so unhandled Perform mid-block is the
                // uncommon shape. No reject here anymore.
            }
            return supportsNode(blk.getResult(), argCount);
        }
        if (node instanceof CallDirectIR c) {
            // Any arity accepted (variadic CallDirectN). Tail-call
            // variant throws TailCallException for the trampoline.
            //
            // Record-ABI: args has exactly one MezzeRecord element; the
            // callee (AST fn) unpacks fields by name. BDSL emits it as
            // a plain 1-arg CallDirectN without a scalar marker — the
            // AST callee's normalizeArgs sees a single record and
            // routes to the record-ABI path.
            //
            // #304 / #391 Step 6: prefer eager SlotTable CT before minting
            // LazyStub. Under MEZZE_EAGER (default on), most callees are
            // pre-published; falling back to LazyStub only for the residual
            // few not yet in the slot table when supportsNode fires.
            // #514: treat unattached trampolines as unresolved when they
            // came from an EXTERNAL source (SlotTable/externalResolver) —
            // those are foreign compiles whose attachInner may race with
            // execute under SVM AOT. A locally-pre-registered trampoline
            // (see compileWithCallees) is safe — its attachInner runs
            // synchronously before the enclosing compile() returns, so
            // any self-tail-call site baking it will find it attached at
            // execute time.
            boolean local = compiledCallTargets.containsKey(c.getTargetHash());
            CallTarget existing = resolveCallTarget(c.getTargetHash());
            boolean needSwap = existing == null
                    || (!local && isUnattachedTrampoline(existing));
            if (needSwap) {
                CallTarget ct = null;
                if (language != null) {
                    com.mezze.interpreter.runtime.SlotEntry slot =
                            language.getSlotTable().get(c.getTargetHash());
                    if (slot != null && slot.isPublished()
                            && !isUnattachedTrampoline(slot.getCallTarget())) {
                        ct = slot.getCallTarget();
                    }
                    if (ct == null) {
                        ct = language.getOrMintUserStub(c.getTargetHash(), "callee");
                    }
                }
                if (ct != null) {
                    compiledCallTargets.put(c.getTargetHash(), ct);
                } else if (existing == null) {
                    // Name the hash. A target that resolves NOWHERE — not the
                    // context, not the prelowered stdlib, not the store — is a
                    // dangling reference from lowering, and the node type alone
                    // gives no way to find which callee went missing.
                    markReject(node, "target-not-compiled:"
                            + c.getTargetHash().getHex().substring(0, 8));
                    return false;
                }
                // If existing was an unattached trampoline and we couldn't
                // upgrade it (stub not mintable — e.g., language null in
                // tests), keep the trampoline — it may attach before
                // execute. Emit will re-check.
            }
            for (NodeIR arg : c.getArgs()) {
                if (!supportsNode(arg, argCount)) return false;
            }
            return true;
        }
        if (node instanceof MakeRecordIR m) {
            // Records support both the pure-fields case (MakeRecord op)
            // and the spread case (SpreadRecord op — dispatched at emit
            // time based on presence of __spread__ entries).
            for (FieldIR f : m.getFields()) {
                if (!supportsNode(f.getValue(), argCount)) return false;
            }
            return true;
        }
        if (node instanceof ReadFieldIR r) {
            return supportsNode(r.getRecord(), argCount);
        }
        if (node instanceof RecordUpdateIR ru) {
            if (!supportsNode(ru.getRecord(), argCount)) return false;
            for (FieldIR f : ru.getUpdates()) {
                // __spread__ entries now supported via SpreadRecord emit
                // (mirrors MakeRecordIR's spread handling).
                if (!supportsNode(f.getValue(), argCount)) return false;
            }
            return true;
        }
        if (node instanceof MakeVariantIR mv) {
            NodeIR payload = mv.getPayload();
            return payload == null || supportsNode(payload, argCount);
        }
        if (node instanceof InterpolatedStringIR is) {
            for (StringPartIR p : is.getParts()) {
                if (p instanceof StringPartIR.Expr e) {
                    if (!supportsNode(e.getNode(), argCount)) return false;
                    // Suspend-capable parts are wrapped in
                    // CheckSuspendedPassThrough at emit time (see emit
                    // path below), so a MezzeSuspend flowing through
                    // an interp part escapes as SuspendedInBlockException
                    // caught at the fn root's outer TryCatch (#361).
                    // Group B scalar-receiver dispatch (Long.to_dbg{}
                    // etc.) is now handled by tryFoldInspectMethod +
                    // InlineScalarInspect (#346), so the previous blocker
                    // is gone.
                }
            }
            return true;
        }
        if (node instanceof MakeLambdaIR ml) {
            // Captures are slot reads in the caller's frame; they
            // resolve to LoadArgument, LoadLocal, or LoadNullConstant
            // at emit time (see the MakeLambdaIR branch in emitNode).
            //
            // Emit-time-resolved target: fast path uses MakeLambda with
            // CallTarget baked as constant operand.
            //
            // Target-not-compiled: mint a lazy stub via
            // MezzeLanguage.getOrMintUserStub. The stub is a real
            // CallTarget with stable identity — bake-as-constant works
            // — that inflates on first execute (via the AST compile
            // path, bypassing BDSL to avoid re-entering this compiler
            // while it's mid-emit). #304.
            //
            // Recursive-let captures: `let f = {n} -> ...` may capture
            // `f` itself (slot >= argCount, slot for f not yet written
            // when MakeLambda executes). AST handles this via
            // frame.getValue returning null on an unwritten slot; BDSL's
            // LoadLocal throws FrameSlotTypeException on Illegal. We
            // emit LoadNullConstant for those captures — the lambda's
            // captured f will be null, but recursive calls emit a fresh
            // MakeLambda (see TypedASTCompiler.compileVar recursiveLet
            // branch) so the null is never actually read.
            // #391 Step 6: prefer eager SlotTable CT before minting LazyStub
            // (same pattern as CallDirect above).
            // #514: treat unattached trampolines as unresolved when they
            // came from an EXTERNAL source — see matching notes at the
            // CallDirectIR supports path.
            boolean localMl = compiledCallTargets.containsKey(ml.getFunctionHash());
            CallTarget existingMl = resolveCallTarget(ml.getFunctionHash());
            boolean needSwapMl = existingMl == null
                    || (!localMl && isUnattachedTrampoline(existingMl));
            if (needSwapMl) {
                CallTarget ct = null;
                if (language != null) {
                    com.mezze.interpreter.runtime.SlotEntry slot =
                            language.getSlotTable().get(ml.getFunctionHash());
                    if (slot != null && slot.isPublished()
                            && !isUnattachedTrampoline(slot.getCallTarget())) {
                        ct = slot.getCallTarget();
                    }
                    if (ct == null) {
                        ct = language.getOrMintUserStub(ml.getFunctionHash(), "lambda");
                    }
                }
                if (ct != null) {
                    compiledCallTargets.put(ml.getFunctionHash(), ct);
                } else if (existingMl == null) {
                    markReject(node, "target-not-compiled:"
                            + ml.getFunctionHash().getHex().substring(0, 8));
                    return false;
                }
                // Same as CallDirect: keep unattached trampoline if we
                // couldn't upgrade (language null in tests). Emit re-checks.
            }
            return true;
        }
        if (node instanceof MakeSeqIR ms) {
            // The 63 belongs to MakeSeqWithSpread, which packs its isSpread
            // flags into a long. A literal with NO spread is emitted through
            // plain MakeSeq, a variadic with no such limit — so applying the
            // cap to every literal rejected `[1, 2, … 100]`, which has nothing
            // to pack. It cost four tests: the comment this replaces said
            // larger literals "fall back to AST", and that fallback was deleted
            // with the AST tree, turning a quiet degrade into a hard failure.
            boolean hasSpread = false;
            for (SeqElementIR el : ms.getElements()) {
                if (el instanceof SeqElementIR.Spread) { hasSpread = true; break; }
            }
            if (hasSpread && ms.getElements().size() > 63) {
                markReject(node, "spread-over-63");
                return false;
            }
            for (SeqElementIR el : ms.getElements()) {
                if (el instanceof SeqElementIR.Spread sp) {
                    if (!supportsNode(sp.getNode(), argCount)) return false;
                    continue;
                }
                SeqElementIR.Regular reg = (SeqElementIR.Regular) el;
                if (!supportsNode(reg.getNode(), argCount)) return false;
            }
            return true;
        }
        if (node instanceof SeqGetIR sg) {
            return supportsNode(sg.getSeq(), argCount)
                && supportsNode(sg.getIndex(), argCount);
        }
        if (node instanceof CallIndirectIR ci) {
            return supportsNode(ci.getFunction(), argCount)
                && supportsNode(ci.getArg(), argCount);
        }
        if (node instanceof com.mezze.language.truffleir.InspectIR ins) {
            // #394: type-driven Inspect — supported iff its receiver is.
            return supportsNode(ins.getValue(), argCount);
        }
        if (node instanceof CallIndirectScalarIR ci) {
            // Synthesized as CallIndirect(function, MakeRecord(...)) —
            // we lose the InvokeScalarNNode typed-payload fast path but
            // gain BDSL routing (record-ABI dispatch remains correct).
            if (!supportsNode(ci.getFunction(), argCount)) return false;
            for (NodeIR arg : ci.getArgs()) {
                if (!supportsNode(arg, argCount)) return false;
            }
            return true;
        }
        if (node instanceof DictMethodCallIR dm) {
            // Dict method call = read impl fn from a slot, invoke with arg.
            // Synthesized at emit time as (LoadArgument/LoadLocal, arg,
            // CallIndirect).
            return supportsNode(dm.getArg(), argCount);
        }
        if (node instanceof PartialApplyDirectIR pa) {
            // Non-tail-call only: tail-call variants of partial-apply are
            // niche and BDSL's MonomorphicCall op doesn't yet participate
            // in the trampoline.
            if (pa.isTailCall()) { markReject(node, "tail-call"); return false; }
            for (FieldIR f : pa.getPartialFields()) {
                if ("__spread__".equals(f.getName())) { markReject(node, "spread"); return false; }
                if (!supportsNode(f.getValue(), argCount)) return false;
            }
            return true;
        }
        if (node instanceof CallLocalIR cl) {
            return supportsNode(cl.getArg(), argCount);
        }
        if (node instanceof CallNativeIR cn) {
            // Scalar-ABI natives — both regular and needsNode variants
            // (Async, HOF-callback consumers) are supported. The emit
            // side dispatches to CallNativeScalar or
            // CallNativeScalarWithNode based on needsNode.
            if (!cn.isScalarABI()) {
                // Record-ABI fallback path: any registered NativeDispatch
                // handler is accepted. Body still runs through BDSL; the
                // native call itself pays the record-unpack tax but
                // dispatches via the same handler table as the AST.
                if (!com.mezze.interpreter.nodes.builtin.NativeDispatch.isNativeFunction(cn.getName())) {
                    markReject(node, "no-handler:" + cn.getName()); return false;
                }
                if (!supportsNode(cn.getArg(), argCount)) return false;
                return true;
            }
            if (NativeHandlers.INSTANCE.handlerOf(cn.getName()) == null) {
                markReject(node, "no-handler:" + cn.getName()); return false;
            }
            for (NodeIR arg : cn.getArgs()) {
                if (!supportsNode(arg, argCount)) return false;
            }
            return true;
        }
        if (node instanceof MatchIR m) {
            if (!supportsNode(m.getScrutinee(), argCount)) return false;
            // Phase 2 match subset: variant-tag + wildcard patterns
            // only, no guards, no if-let bindings, no record/literal/
            // seq/string-interp patterns. Wildcard is only allowed as
            // the trailing case (canonical "match Some / None / _" shape),
            // AND the trailing case MUST be a wildcard — no "throw on
            // fall-through" op yet, so we can't compile exhaustive-
            // by-coverage matches without a wildcard until Phase 3.
            var cases = m.getCases();
            if (cases.isEmpty()) { markReject(node, "empty-cases"); return false; }
            // Determine the effective terminal case: emitMatchChain
            // terminates at the FIRST Wildcard or Record pattern that
            // is TRULY unconditional (no guard, no iflet bindings).
            // A guard or iflet can fall through, so cases after remain
            // reachable. Without this both-conditions check, `k if ...`
            // (Wildcard-shape with guard) would eat the fallthrough
            // case at supports-time and emit would then drop it.
            int effectiveEnd = cases.size();
            for (int i = 0; i < cases.size(); i++) {
                CaseIR ci = cases.get(i);
                PatternIR p = ci.getPattern();
                boolean unconditional = (p instanceof PatternIR.Wildcard || p instanceof PatternIR.Record)
                        && ci.getGuard() == null
                        && ci.getIfLetBindings().isEmpty();
                if (unconditional) {
                    effectiveEnd = i + 1;
                    break;
                }
            }
            // Trailing case (of the effective, dead-code-trimmed list):
            // Wildcard/Record → truly unconditional. Variant/Literal/Seq/
            // StringInterp → refutable, so we emit a NonExhaustiveMatch
            // throw as the tail.
            {
                PatternIR lastPat = cases.get(effectiveEnd - 1).getPattern();
                if (!(lastPat instanceof PatternIR.Wildcard)
                    && !(lastPat instanceof PatternIR.Record)
                    && !(lastPat instanceof PatternIR.Variant)
                    && !(lastPat instanceof PatternIR.Literal)
                    && !(lastPat instanceof PatternIR.Seq)
                    && !(lastPat instanceof PatternIR.StringInterp)) {
                    markReject(node, "non-terminal-last:" + lastPat.getClass().getSimpleName());
                    return false;
                }
            }
            for (int i = 0; i < effectiveEnd; i++) {
                CaseIR c = cases.get(i);
                if (c.getGuard() != null) {
                    if (!supportsNode(c.getGuard(), argCount)) return false;
                }
                for (var ilb : c.getIfLetBindings()) {
                    if (!supportsNode(ilb.getExpr(), argCount)) return false;
                    PatternIR ilpat = ilb.getPattern();
                    if (ilpat instanceof PatternIR.Variant iv) {
                        // Fine — variant iflet: match tag, extract fields.
                    } else if (ilpat instanceof PatternIR.Record) {
                        // Fine — unconditional bind.
                    } else if (ilpat instanceof PatternIR.Wildcard) {
                        // Fine — unconditional bind to fieldSlots[0] if present.
                    } else {
                        markReject(node, "iflet:" + ilpat.getClass().getSimpleName());
                        return false;
                    }
                }
                PatternIR pat = c.getPattern();
                if (pat instanceof PatternIR.Variant v) {
                    // Supported: any number of fieldNames — each becomes
                    // a ReadFieldByName on the unwrapped payload record.
                    // supports() defers to the runtime for record-shape
                    // presence; missing fields ClassCast or throw.
                } else if (pat instanceof PatternIR.Literal lit) {
                    if (!supportsNode(lit.getValue(), argCount)) return false;
                } else if (pat instanceof PatternIR.Record) {
                    // Record pattern is unconditional; if guarded or
                    // iflet-bound, emit routes through
                    // emitCaseGuardsAndBody which handles fallthrough
                    // to cases[i+1] just like Variant.
                } else if (pat instanceof PatternIR.Seq) {
                    // Fine — length check + element extract, optional rest.
                } else if (pat instanceof PatternIR.Wildcard) {
                    // Same as Record — emit delegates to
                    // emitCaseGuardsAndBody after slot-binding, so
                    // guard/iflet work identically.
                } else if (pat instanceof PatternIR.StringInterp) {
                    // #360 — MatchStringInterp op runs the same
                    // recursive matcher as AST's MatchBranchNode, emits
                    // captures to their slots + falls through on null.
                } else {
                    markReject(node, "pat:" + pat.getClass().getSimpleName());
                    return false;
                }
                if (!supportsNode(c.getBody(), argCount)) return false;
            }
            return true;
        }
        markReject(node, null);
        return false;
    }

    // ── Captured-lambda pre-analysis ────────────────────────────────
    // Scan each function's body to discover when a child MakeLambdaIR
    // captures a let-bound lambda from the parent. Records the binding
    // in capturedLambdaDevirt so compile() can devirtualize
    // CallIndirect(ReadCapture(idx)) → CallDirect.

    /**
     * Pre-analyze all functions to build the {@link #capturedLambdaDevirt}
     * map. Must be called before any {@link #compile(FunctionIR)} call.
     */
    public void preAnalyzeCapturedLambdas(java.util.List<FunctionIR> functions) {
        capturedLambdaDevirt.clear();
        for (FunctionIR fn : functions) {
            // Step 1: find slot → lambda-hash for let-bound lambdas
            var lambdaSlots = new java.util.HashMap<Integer, Hash>();
            var lambdaCaptureCounts = new java.util.HashMap<Integer, Integer>();
            collectLambdaBindings(fn.getBody(), lambdaSlots, lambdaCaptureCounts);

            // Step 2: find MakeLambdaIR nodes whose captures reference
            //         lambda slots — those are captured-lambda bindings.
            collectCapturedLambdas(fn.getBody(), lambdaSlots, lambdaCaptureCounts);
        }
    }

    /**
     * Walk the IR tree to find {@code StmtIR.Let(slot, MakeLambdaIR(...))}
     * bindings. Records slot → lambda hash and slot → lambda capture count.
     */
    private void collectLambdaBindings(NodeIR node,
            java.util.Map<Integer, Hash> lambdaSlots,
            java.util.Map<Integer, Integer> lambdaCaptureCounts) {
        if (node instanceof BlockIR blk) {
            for (StmtIR stmt : blk.getStmts()) {
                if (stmt instanceof StmtIR.Let l && l.getValue() instanceof MakeLambdaIR ml) {
                    lambdaSlots.put(l.getSlot(), ml.getFunctionHash());
                    lambdaCaptureCounts.put(l.getSlot(), ml.getCaptures().size());
                }
                // Recurse into the value to find nested bindings
                collectLambdaBindings(
                        stmt instanceof StmtIR.Let let ? let.getValue() : ((StmtIR.Expr) stmt).getNode(),
                        lambdaSlots, lambdaCaptureCounts);
            }
            collectLambdaBindings(blk.getResult(), lambdaSlots, lambdaCaptureCounts);
        } else if (node instanceof IfIR ie) {
            collectLambdaBindings(ie.getCond(), lambdaSlots, lambdaCaptureCounts);
            collectLambdaBindings(ie.getThenBr(), lambdaSlots, lambdaCaptureCounts);
            collectLambdaBindings(ie.getElseBr(), lambdaSlots, lambdaCaptureCounts);
        }
        // MakeLambdaIR, calls, etc. don't contain nested let bindings
        // that would be in THIS function's scope — inner lambdas are
        // separate FunctionIRs.
    }

    /**
     * Walk the IR tree to find {@code MakeLambdaIR} nodes that capture
     * slots which are known lambda bindings. Records in
     * {@link #capturedLambdaDevirt}.
     */
    private void collectCapturedLambdas(NodeIR node,
            java.util.Map<Integer, Hash> lambdaSlots,
            java.util.Map<Integer, Integer> lambdaCaptureCounts) {
        if (node instanceof MakeLambdaIR ml) {
            java.util.HashMap<Integer, CapturedLambdaBinding> captureMap = null;
            for (int i = 0; i < ml.getCaptures().size(); i++) {
                CaptureIR cap = ml.getCaptures().get(i);
                Hash lambdaHash = lambdaSlots.get(cap.getSlot());
                if (lambdaHash != null) {
                    if (captureMap == null) captureMap = new java.util.HashMap<>();
                    captureMap.put(i, new CapturedLambdaBinding(
                            lambdaHash,
                            lambdaCaptureCounts.get(cap.getSlot())));
                }
            }
            if (captureMap != null) {
                capturedLambdaDevirt.put(ml.getFunctionHash(), captureMap);
            }
            // Don't recurse into MakeLambdaIR's children — captures are
            // slot references, not nested IR.
            return;
        }
        if (node instanceof BlockIR blk) {
            for (StmtIR stmt : blk.getStmts()) {
                NodeIR val = stmt instanceof StmtIR.Let l ? l.getValue() : ((StmtIR.Expr) stmt).getNode();
                collectCapturedLambdas(val, lambdaSlots, lambdaCaptureCounts);
            }
            collectCapturedLambdas(blk.getResult(), lambdaSlots, lambdaCaptureCounts);
        } else if (node instanceof IfIR ie) {
            collectCapturedLambdas(ie.getCond(), lambdaSlots, lambdaCaptureCounts);
            collectCapturedLambdas(ie.getThenBr(), lambdaSlots, lambdaCaptureCounts);
            collectCapturedLambdas(ie.getElseBr(), lambdaSlots, lambdaCaptureCounts);
        } else if (node instanceof CallIndirectScalarIR ci) {
            collectCapturedLambdas(ci.getFunction(), lambdaSlots, lambdaCaptureCounts);
            for (NodeIR arg : ci.getArgs()) {
                collectCapturedLambdas(arg, lambdaSlots, lambdaCaptureCounts);
            }
        }
        // Other node types don't contain MakeLambdaIR in positions
        // relevant to this analysis.
    }

    /**
     * Convenience: compile a list of {@code FunctionIR}s in dependency
     * order (callees first). Populates {@link #compiledCallTargets} as
     * each compiles, so later entries' CallDirectIRs resolve. Returns
     * the compiled {@link RootNode}s in the same order.
     *
     * <p>Caller is responsible for ordering — this method doesn't
     * topologically sort. Passing them in a bad order gets a clear
     * failure from {@link #supports} on the mis-ordered function.
     */
    public java.util.List<RootNode> compileWithCallees(java.util.List<FunctionIR> functions) {
        preAnalyzeCapturedLambdas(functions);
        var out = new java.util.ArrayList<RootNode>(functions.size());
        for (FunctionIR ir : functions) {
            // Pre-register a placeholder trampoline ONLY when this
            // function has a tail call in its body — that's the only case
            // where the body can self-reference (via a self-tail-call whose
            // CallDirectIR needs the target-hash resolved during
            // supports()/emit()). Non-tail-calling functions can't
            // self-reference in a way that needs pre-registration.
            if (hasTailCall(ir.getBody())) {
                final int cc = ir.getCaptureSlots().size();
                final int pc = ir.getParamSlots().size();
                final String[] pn = ir.getParamNames().toArray(new String[0]);
                compiledCallTargets.computeIfAbsent(ir.getHash(), h -> {
                    TrampolineRootNode t = new TrampolineRootNode(language, ir.getName(), cc, pc, pn);
                    t.maySuspend = ir.getMaySuspend();   // C4 (BUG 71)
                    return t.getCallTarget();
                });
            }
            if (!supports(ir)) {
                throw new IllegalArgumentException(
                    "BytecodeCompiler cannot lower FunctionIR '" + ir.getName()
                    + "' — it uses an unsupported IR node type "
                    + "(or references a not-yet-compiled callee).");
            }
            RootNode root = compile(ir);
            compiledCallTargets.put(ir.getHash(), root.getCallTarget());
            out.add(root);
        }
        return out;
    }

    /**
     * #374 entry-point compile. Same as {@link #compile} but marks the
     * immediate {@code BlockIR} statements as "top-level" — every
     * {@code StmtIR.Let} in {@code __entry__.body}'s outermost block
     * publishes to MezzeContext globals + test-inspection maps via the
     * BDSL RegisterGlobal op (mirrors the AST
     * {@code WriteLocalWithContextNode} semantics).
     *
     * <p>Nested blocks inside handlers, lambdas, match arms, etc. still
     * write frame slots only — RegisterGlobal fires only for the very
     * top-level lets recorded here by identity.
     */
    public RootNode compileEntryFn(FunctionIR ir) {
        // Signal only — the set itself is built INSIDE the parser lambda, per
        // parse. Populating it here and clearing it in a finally is what made
        // the debugger unable to attach: Truffle re-invokes the parser later to
        // materialize instrumentation, by which time the finally had emptied the
        // set, so the second parse emitted every top-level `let` WITHOUT its
        // RegisterGlobal and endRoot asserted on the mismatched constant pool.
        this.compilingEntry = true;
        try {
            return compile(ir);
        } finally {
            this.compilingEntry = false;
        }
    }

    /**
     * Lower {@code ir} to a BDSL root node. Precondition:
     * {@link #supports} returned true and any callees are already in
     * {@link #compiledCallTargets}. Violating either throws.
     */
    /**
     * One compile at a time per compiler: the emitter keeps per-compile state on
     * this instance (`compilingEntry`, the self-tail-loop locals, the current
     * function hash, …), and lambdas are compiled LAZILY on whichever thread first
     * calls them — under `LoomAsync` that is several threads at once. Measured
     * (BUG 66): a lambda emitted with another compile's local slot, "local offset
     * is out of bounds", one run in twelve. Compile time only; reentrant for the
     * nested pre-compiles a compile performs on its own thread.
     */
    public synchronized RootNode compile(FunctionIR given) {
        final FunctionIR ir = com.mezze.interpreter.runtime.NativeContractRewrite.apply(given, language == null ? null : language::lookupFunctionIR);
        // Per-function scope: clear local lambda tracking so entries from
        // a previous compile() don't pollute this function's slot namespace.
        localLambdas.clear();
        currentFunctionHash = ir.getHash();

        // Frame layout [captures..., params..., locals...] — captures
        // and params both come from LoadArgument in the closure calling
        // convention (see MezzeFunctionRootNode).
        final int argCount = ir.getCaptureSlots().size() + ir.getParamSlots().size();
        final int localCount = ir.getLocalSlots().size();

        // Wrap the raw BDSL root in a trampoline when EITHER:
        //   (a) the body has tail calls (need the LoopNode + catch loop),
        //   OR
        //   (b) the function has parameters (need the outer node to
        //       normalise record ABI into the flat scalar layout BDSL
        //       expects — see TrampolineRootNode.normalizeArgs).
        // Zero-param zero-tail-call bodies skip the wrapper entirely.
        final boolean hasTail = hasTailCall(ir.getBody());
        final int captureCount = ir.getCaptureSlots().size();
        final int paramCount = ir.getParamSlots().size();
        final boolean needsTrampoline = hasTail || paramCount > 0;

        // Self-tail-loop: when every tail-call site is a scalar-ABI
        // CallDirectIR targeting this function's own hash, compile the
        // body as a BDSL While loop instead of using the trampoline's
        // LoopNode + TailCallException.  This eliminates exception
        // allocation, throw/catch overhead, and re-entry through
        // DirectCallNode per iteration — the entire loop compiles to
        // a single Graal compilation unit.
        final boolean selfTailLoop = hasTail && paramCount > 0
                && allTailCallsAreSelfScalar(ir.getBody(), ir.getHash());
        // DETECTION-ONLY probe for the accumulator transform (no emission yet):
        // MEZZE_TRACE_ACCLOOP=1 reports which functions are tail-recursive MODULO an
        // associative operator, i.e. which ones a loop could run at 259 ps a frame
        // instead of 2 056. See associativeSelfRecursionOp.
        if (System.getenv("MEZZE_TRACE_ACCLOOP") != null) {
            InlineOp accOp = associativeSelfRecursionOp(ir);
            if (accOp != null) {
                System.err.println("[accloop] " + probeLabel(ir) + " params="
                        + ir.getParamNames() + " op=" + accOp + " -> LOOPABLE");
            }
        }
        // Two-phase construction to support self-recursion:
        //   1. Create (or reuse a pre-registered) trampoline WITHOUT its
        //      inner, register its CallTarget under ir.getHash() so
        //      self-tail-calls in the body resolve to it during BDSL
        //      emission (baked as a ConstantOperand of TailCallDirectN).
        //   2. Build the BDSL inner.
        //   3. Wire the inner in via attachInner.
        // The trampoline's TrampolineRepeatingNode redirects self-target
        // TailCallExceptions to a DirectCallNode on the inner, so
        // self-recursion stays stack-flat.
        //
        // Pre-registration: compileWithCallees may have already registered
        // a placeholder trampoline before calling supports() so mutual /
        // self references resolve. Reuse that trampoline here so the
        // CallTarget baked into TailCallDirectN matches the one that will
        // dispatch at runtime.
        // If this function has tail calls, allocate the trampoline first
        // and register its CallTarget under ir.getHash() so self-tail-calls
        // in the body resolve to it during BDSL emission. Otherwise skip.
        //
        // Note: even if THIS function doesn't tail-call itself, callers
        // of it may tail-call to it. Those callers throw TailCallException
        // carrying THIS function's CallTarget, caught by the caller's own
        // trampoline. So the "no tail call in body" fast path is safe —
        // the caller's trampoline handles the cross-fn case regardless of
        // whether the callee is trampolined.
        TrampolineRootNode trampoline = null;
        if (needsTrampoline) {
            CallTarget registered = compiledCallTargets.get(ir.getHash());
            TrampolineRootNode existing = null;
            if (registered instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode t
                    && t.getInnerTarget() == null) {
                existing = t;
            }
            String[] paramNames = ir.getParamNames().toArray(new String[0]);
            if (existing != null) {
                trampoline = existing;
            } else {
                trampoline = new TrampolineRootNode(
                        language, ir.getName(), captureCount, paramCount, paramNames);
                compiledCallTargets.put(ir.getHash(), trampoline.getCallTarget());
            }
            trampoline.maySuspend = ir.getMaySuspend();   // C4 (BUG 71)
        }

        // #356 — when a debugger is attached, use COMPLETE so source
        // sections, statement tags and named locals materialize. Off by
        // default keeps the hot path lean (no per-op source bytes).
        //
        // The CONFIG is the switch; the parser always DESCRIBES its source
        // sections and statement tags. That split is the Bytecode DSL's design:
        // `prepareForInstrumentation` re-invokes the parser to materialize what
        // a later config asks for, and a parser that only describes them when a
        // flag happened to be set at first-compile time has nothing to
        // materialize on the way back. Gating the description too is why a plain
        // Truffle debugger session — which does not flip our flag, only our own
        // DAP bridge does — could never resolve a line breakpoint.
        final boolean debug = MezzeLanguage.isBdslDebugInstrumentation();
        // WITH_SOURCE, not DEFAULT (BUG 75): with DEFAULT the first guest error made Truffle
        // RE-PARSE every root on its stack to attach source information, and this parser is
        // not reproducible on a re-parse — it reads compiler state (which callees are compiled
        // by then, the current source) — so a root with a yield failed `updateBytecode` with a
        // ClassCastException that REPLACED the real error. Describing sources up front costs
        // metadata only; the hot path is unchanged (measured: control/pure/seq fold rows).
        BytecodeConfig config = debug ? BytecodeConfig.COMPLETE : BytecodeConfig.WITH_SOURCE;
        final com.oracle.truffle.api.source.Source source = resolveSource(ir.getSourceFile());
        final int[] rootRange = (source != null)
                ? toCharRange(source, ir.getSourceSection())
                : null;
        // Consumed here, so a nested compile during this emit cannot inherit it.
        final boolean isEntryParse = this.compilingEntry;
        this.compilingEntry = false;
        // MEZZE_DUMP_FN=<name> prints this function's lowered IR before emission.
        // The passes that consume this IR — ChainCanonicalizer, the self-tail
        // tiers, the native collapses — all refuse SILENTLY, so without a way to
        // see what they were handed, a refusal can only be inferred from a
        // timing. Comma-separated names are accepted; `*` dumps everything.
        // AND `*` HAS TO MEAN EVERY FUNCTION, not every NAMED one: a top-level
        // `let go = { i, acc } -> …` arrives here with a null name, which is
        // most user code, so the guard below used to exclude exactly the
        // functions a probe is reached for.
        String dumpWanted = System.getenv("MEZZE_DUMP_FN");
        if (dumpWanted != null) {
            for (String want : dumpWanted.split(",")) {
                if (want.trim().equals("*") || want.trim().equals(ir.getName())) {
                    System.err.println("[dump-fn] " + probeLabel(ir)
                            + " hash=" + ir.getHash().getHex().substring(0, 8)
                            + " params=" + ir.getParamNames()
                            + "\n  body=" + ir.getBody());
                    break;
                }
            }
        }
        var nodes = MezzeBytecodeRootNodeGen.create(language, config, b -> {
            // Rebuilt per parse, and the previous value restored on the way out
            // so a compile nested inside this emit does not strand the outer one
            // with an empty set. Same reason as `currentSource` below: anything
            // this lambda READS must be established by this lambda.
            var outerEntryLets = this.entryTopLevelLets;
            var outerSource = this.currentSource;
            this.entryTopLevelLets = new java.util.IdentityHashMap<>();
            if (isEntryParse && ir.getBody() instanceof BlockIR entryBlk) {
                for (StmtIR st : entryBlk.getStmts()) {
                    if (st instanceof StmtIR.Let el) {
                        this.entryTopLevelLets.put(el, Boolean.TRUE);
                    }
                }
            }
            try {
            // Inside the lambda, not before it. A Bytecode DSL parser must be
            // REPARSEABLE: Truffle re-invokes it to materialize instrumentation
            // when a debugger attaches, and endRoot then asserts the second parse
            // produced the same local count, constant-pool length and stack
            // height. `currentSource` is instance state that emit reads to decide
            // whether to emit a source section at all (`debug = currentSource !=
            // null`) and to compute each char range — so a nested compile during
            // this emit left it pointing at ANOTHER function, and the reparse
            // emitted a different number of sections. Assigning it here makes
            // every parse start from this function's own captured source.
            this.currentSource = source;
            if (source != null) {
                b.beginSource(source);
                if (rootRange != null) {
                    b.beginSourceSection(rootRange[0], rootRange[1]);
                }
            }
            b.beginRoot();

            // Allocate a BDSL local for each IR local slot. The IR uses
            // a flat frame layout [captures..., params..., locals...]
            // with slot numbers indexing into it. Under BDSL params
            // come from LoadArgument(i) and locals from BytecodeLocal
            // objects — we translate at emit time.
            //
            // #356 — pass the source-level local name to createLocal so
            // debugger scopes surface a "Locals" section with the
            // user's names, matching the AST path
            // (PipelineRunner.compileFromIR line 246).
            BytecodeLocal[] localMap = new BytecodeLocal[localCount];
            java.util.List<String> localNames = ir.getLocalNames();
            for (int i = 0; i < localCount; i++) {
                String name = (i < localNames.size()) ? localNames.get(i) : ("l" + i);
                localMap[i] = b.createLocal(name, null);
            }

            // #359 — when a debugger is attached (debug=true), allocate
            // shadow named BDSL locals for each capture + param and
            // copy the arg into the shadow at function entry. BDSL body
            // emit still reads LoadArgument(i) for these — the shadow
            // is write-only from body's perspective, so no runtime cost
            // after entry. Makes params/captures visible in the DAP
            // Locals scope alongside the user's `let` locals.
            //
            // Safe under the DEBUG_EPOCH cache-invalidation machinery
            // in MezzeLanguage.compileOne — flag flips clear all
            // caches so we never mix debug/non-debug CallTargets.
            java.util.List<String> paramNamesIR = ir.getParamNames();
            java.util.List<String> captureNamesIR = ir.getCaptureNames();
            if (debug) {
                BytecodeLocal[] captureShadows = new BytecodeLocal[captureCount];
                for (int i = 0; i < captureCount; i++) {
                    String name = (i < captureNamesIR.size())
                            ? captureNamesIR.get(i) : ("_capture_" + i);
                    captureShadows[i] = b.createLocal(name, null);
                }
                BytecodeLocal[] paramShadows = new BytecodeLocal[paramCount];
                for (int i = 0; i < paramCount; i++) {
                    String name = (i < paramNamesIR.size())
                            ? paramNamesIR.get(i) : ("_param_" + i);
                    paramShadows[i] = b.createLocal(name, null);
                }
                for (int i = 0; i < captureCount; i++) {
                    b.beginStoreLocal(captureShadows[i]);
                    b.emitLoadArgument(i);
                    b.endStoreLocal();
                }
                for (int i = 0; i < paramCount; i++) {
                    b.beginStoreLocal(paramShadows[i]);
                    b.emitLoadArgument(captureCount + i);
                    b.endStoreLocal();
                }
            }

            // #361 — wrap body in TryCatch(SuspendedInBlockException).
            // On catch, extract the MezzeSuspend via UnwrapSuspendedInBlock
            // and return it as the fn's result. The exception is thrown by
            // CheckSuspendedThrow emitted after non-tail block Expr stmts
            // whose result could yield suspended (see BlockIR emit above).
            // Non-suspended exceptions are rethrown by UnwrapSuspendedInBlock.
            b.beginTryCatch();
            //   try: normal return of the body
            b.beginReturn();

            if (selfTailLoop) {
                // ── Self-tail-loop: compile body as BDSL While loop ──
                // Instead of throwing TailCallException per iteration,
                // self-tail-calls update param locals and continue the
                // loop.  The trampoline still handles ABI unpacking for
                // the initial call but has hasTailCalls=false (no LoopNode).

                // Allocate param locals (params are mutable in the loop).
                var stlParams = new BytecodeLocal[paramCount];
                java.util.List<String> pNames = ir.getParamNames();
                for (int i = 0; i < paramCount; i++) {
                    String pn = (i < pNames.size()) ? pNames.get(i) : ("_stl_p" + i);
                    stlParams[i] = b.createLocal("_stl_" + pn, null);
                }

                b.beginBlock();

                // Copy initial param values from args into param locals.
                for (int i = 0; i < paramCount; i++) {
                    b.beginStoreLocal(stlParams[i]);
                    b.emitLoadArgument(captureCount + i);
                    b.endStoreLocal();
                }

                // Set self-tail-loop context — enables param read
                // remapping in emitNode (ReadArgIR → LoadLocal(stlParam)).
                this.inSelfTailLoop = true;
                this.selfTailParamLocals = stlParams;
                this.selfTailCaptureCount = captureCount;
                this.selfTailHash = ir.getHash();

                // ── Try fused long tail-loop ──
                // When body = IfIR(cond, ReadArgIR, selfTailCall) and
                // all params are longs with simple arithmetic updates,
                // emit a single FusedLongTailLoop BDSL operation that
                // executes the entire loop in Java — zero per-iteration
                // BDSL dispatch, frame reads, or temp copies.
                boolean emittedDirect = false;
                NodeIR body = ir.getBody();

                // THE FUSED LOOP RUNS ONLY ON INTS, AND MUST CHECK THAT IT HAS THEM.
                //
                // `FusedLongTailLoop*` is one `long` specialization and nothing else,
                // and the matchers above it look at the SHAPE of the loop, never at
                // what its parameters hold. They cannot: the slots of an un-annotated
                // numeric loop — the case the tier exists for — are untyped. So a
                // parameter that is merely carried, or that is the base case's result,
                // could be anything, and this loop
                //
                //     go = { st } -> if st.i <= 0 then st.label
                //                    else go { st = { i = st.i - 1, label = st.label } }
                //
                // (which ParamScalarizer turns into two plain parameters) reached the
                // fused node with a Str and died with a HOST exception:
                // UnsupportedSpecializationException … [Integer, Long, String, …].
                // Found 2026-12-18 by a value test for a carried string field.
                //
                // So the fused loop is emitted under a guard: `AllLongs(arguments)`
                // decides at loop ENTRY, once, and the other branch is the ordinary
                // loop below. A loop of ints pays one check per call of the loop.
                boolean guardedFuse = false;
                if (!fusedTailDeclined() && body instanceof IfIR ifBody) {
                    boolean wouldFuse;
                    this.fltlDryRun = true;
                    try {
                        wouldFuse = emitFusedTail(ifBody, ir, paramCount, captureCount, b, argCount, localMap);
                    } finally {
                        this.fltlDryRun = false;
                    }
                    if (wouldFuse) {
                        b.beginConditional();
                        b.beginAllLongs();
                        for (int i = 0; i < paramCount; i++) b.emitLoadArgument(captureCount + i);
                        b.endAllLongs();
                        emittedDirect = emitFusedTail(ifBody, ir, paramCount, captureCount, b, argCount, localMap);
                        guardedFuse = true;
                        // The else branch: everything the general loop emits, as ONE value.
                        b.beginBlock();
                    }
                }
                final boolean fusedTaken = emittedDirect;
                // From here `emittedDirect` means "a general loop form has been emitted",
                // which is false again: the guard's other branch still needs one.
                emittedDirect = false;
                // WHY THIS DIAGNOSTIC EXISTS. The three self-tail tiers all
                // refuse SILENTLY — a declined function simply compiles the
                // slow way, with no diagnostic anywhere. That is how a 48x
                // regression hid in plain sight: every annotation-free numeric
                // tail loop was declined by tier 1 because its operands arrived
                // in a record, and the only visible symptom was that programs
                // were slow. `MEZZE_TRACE_SELFTAIL=1` names the tier per
                // function so a refusal is a fact you can read rather than a
                // number you have to go hunting for.
                if (System.getenv("MEZZE_TRACE_SELFTAIL") != null) {
                    System.err.println("[selftail] " + ir.getName()
                            + " params=" + paramCount
                            + " tier=" + (fusedTaken ? "FUSED"
                                    : fusedTailDeclined() ? "not-fused(declined: AOT or MEZZE_NO_FUSED_TAIL)"
                                    : "not-fused"));
                }
                // The tier a shape lands on is worth 75x and was only
                // reportable for one of the three. MEASURED on
                // `bench/cases/allocsurface` at n=2e7, min of 3, young
                // collections beside each:
                //
                //   counted loop                              219 ps /  2
                //   acc + str::size { s }                      564    / 13
                //   acc + str::size { s } + i              41 582    / 68
                //   acc + str::size { s } + str::size { s } 42 230    / 64
                //
                // One extra `+` in the accumulator update, and the loop starts
                // allocating per iteration. Which tier that is cannot be read
                // off the source, so it goes on the seam the fused chains
                // already use.
                if (fusedTaken) recordFusedEmit("fused-tail:" + ir.getName());
                // ── Try direct-while optimization ──
                // When body = IfIR(cond, base, selfTailCall), emit a
                // tight While loop using the source condition directly
                // as the loop guard, eliminating the flag variable,
                // inner conditional, identity param copies, and dummy
                // values.  Saves ~16 BDSL ops per iteration.
                if (!emittedDirect && body instanceof IfIR ifBody) {
                    NodeIR cond = ifBody.getCond();
                    NodeIR thenBr = ifBody.getThenBr();
                    NodeIR elseBr = ifBody.getElseBr();

                    CallDirectIR tailCall = null;
                    NodeIR baseExpr = null;
                    boolean tailInElse = false;
                    // Statements that run each iteration BEFORE the param
                    // update, when the recursing branch is a block.
                    java.util.List<com.mezze.language.truffleir.StmtIR> loopStmts = null;

                    if (elseBr instanceof CallDirectIR ec && ec.isTailCall()
                            && ec.getTargetHash().equals(ir.getHash())
                            && ec.getArgs().size() == paramCount) {
                        tailCall = ec;
                        baseExpr = thenBr;
                        tailInElse = true;
                    } else if (thenBr instanceof CallDirectIR tc && tc.isTailCall()
                            && tc.getTargetHash().equals(ir.getHash())
                            && tc.getArgs().size() == paramCount) {
                        tailCall = tc;
                        baseExpr = elseBr;
                        tailInElse = false;
                    } else {
                        // A BLOCK ending in the self tail call — which is how an
                        // imperative loop reads, and the shape EVERY mut loop
                        // has, because the op is a statement:
                        //
                        //   go = { i } -> if i <= 0 then 0
                        //                 else do incr { n = c, delta = 1 }
                        //                         go { i = i - 1 }
                        //
                        // Requiring a bare `CallDirectIR` here sent that to the
                        // flag-based fallback, ~16 extra BDSL ops per iteration.
                        // MEASURED on `bench/cases/mutvsimmut`: the immutable
                        // counter, whose update IS an expression and so fuses,
                        // ran 355 ps/iter against the mut counter's 833 — mut
                        // 2.3x SLOWER for the same work, where the mut op itself
                        // accounts for about 100 ps of it.
                        //
                        // A statement containing a self call REFUSES: hoisting
                        // it into the loop body would turn a tail call into a
                        // non-tail one.
                        var blockTail = stlBlockTailCall(elseBr, ir, paramCount);
                        if (blockTail != null) {
                            tailCall = blockTail;
                            baseExpr = thenBr;
                            tailInElse = true;
                            loopStmts = ((com.mezze.language.truffleir.BlockIR) elseBr).getStmts();
                        } else {
                            blockTail = stlBlockTailCall(thenBr, ir, paramCount);
                            if (blockTail != null) {
                                tailCall = blockTail;
                                baseExpr = elseBr;
                                tailInElse = false;
                                loopStmts = ((com.mezze.language.truffleir.BlockIR) thenBr).getStmts();
                            }
                        }
                    }

                    if (tailCall != null && stlIsSimpleExpr(baseExpr)) {
                        emittedDirect = true;
                        // selfTailContinueFlag stays null — no flag.

                        b.beginWhile();

                        // Condition: loop while base case is NOT met.
                        if (tailInElse) {
                            // if cond then base else tailCall → loop
                            // while NOT cond.
                            stlEmitInvertedCond(cond, b, argCount, localMap);
                        } else {
                            // if cond then tailCall else base → loop
                            // while cond.
                            emitNode(cond, b, argCount, localMap);
                        }

                        // Body: the block's statements, if any, then the
                        // param update. The statements are emitted as a
                        // synthesized BlockIR so they go through the ordinary
                        // block emitter — which is the one that gets the
                        // debugger's statement tags and the let-slot
                        // bookkeeping right. Its value is discarded: a BDSL
                        // Block yields its LAST child, which here is the param
                        // update.
                        if (loopStmts != null && !loopStmts.isEmpty()) {
                            // Recorded so a test can assert the PATH, not just
                            // the values. Both paths compute the same answer —
                            // the flag fallback produces identical results —
                            // so a value test cannot tell them apart and
                            // losing this tier would be silent. Verified by
                            // disabling the recognition: the four value tests
                            // still passed.
                            recordFusedEmit("block-while:" + ir.getName());
                            b.beginBlock();
                            // Each statement is a bare native call — the guard
                            // in stlBlockTailCall admits nothing else — so it
                            // emits directly, with no synthesized BlockIR and
                            // no dummy result. An earlier version wrapped them
                            // in `BlockIR(stmts, UnitLit)` to reuse the
                            // ordinary block emitter, and the extra nested
                            // Block plus discarded value cost measurably more
                            // than the loop body did. A BDSL Block already
                            // drops every child's value but the last.
                            //
                            // THE SUSPEND CHECK IS NOT OPTIONAL (#361). A BDSL
                            // block discards a bare statement's value, so a
                            // statement that returns a `MezzeSuspend` has to be
                            // intercepted before the drop or the suspension is
                            // silently swallowed. The ordinary block emitter
                            // wraps such a statement in `CheckSuspendedThrow`;
                            // emitting the call bare here instead left a plain
                            // `pop` in its place, which is visible in
                            // `MEZZE_DUMP_BC` output and is how this was
                            // caught — by reading the listing, not by a test,
                            // because no test in the suite performs an effect
                            // from a statement inside a tail loop.
                            for (com.mezze.language.truffleir.StmtIR st : loopStmts) {
                                if (st instanceof com.mezze.language.truffleir.StmtIR.Let let) {
                                    // Admitted by stlLetIsLoopSafe. Emitted exactly as
                                    // the ordinary block emitter emits a non-top-level,
                                    // non-lambda let — SourceSection + StatementTag
                                    // around the store when a source is attached — so
                                    // it stays breakpointable and a reparse for
                                    // instrumentation produces the same shape.
                                    final boolean letDebug = currentSource != null;
                                    int[] letRange = letDebug
                                            ? toStatementCharRange(currentSource, let.getSrc(), false)
                                            : null;
                                    if (letRange != null) b.beginSourceSection(letRange[0], letRange[1]);
                                    if (letDebug) b.beginTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                                    b.beginStoreLocal(localMap[let.getSlot() - argCount]);
                                    emitNode(let.getValue(), b, argCount, localMap);
                                    b.endStoreLocal();
                                    if (letDebug) b.endTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                                    if (letRange != null) b.endSourceSection();
                                    continue;
                                }
                                NodeIR stNode =
                                    ((com.mezze.language.truffleir.StmtIR.Expr) st).getNode();
                                if (canYieldSuspended(stNode)) {
                                    b.beginCheckSuspendedThrow();
                                    emitNode(stNode, b, argCount, localMap);
                                    b.endCheckSuspendedThrow();
                                } else {
                                    emitNode(stNode, b, argCount, localMap);
                                }
                            }
                            stlEmitParamUpdate(tailCall.getArgs(), stlParams,
                                    b, argCount, localMap);
                            b.endBlock();
                        } else {
                            recordFusedEmit("direct-while:" + ir.getName());
                            stlEmitParamUpdate(tailCall.getArgs(), stlParams,
                                    b, argCount, localMap);
                        }

                        b.endWhile();

                        // After loop: base case expression.
                        emitNode(baseExpr, b, argCount, localMap);
                    }
                }

                if (!emittedDirect) {
                    // ── Fallback: flag-based self-tail-loop ──
                    // The slowest of the three, by a long way: ~16 extra BDSL
                    // ops per iteration, and the body is emitted whole inside
                    // the loop rather than as a param update, so anything in it
                    // that did not fold to arithmetic allocates per iteration.
                    recordFusedEmit("flag-fallback:" + ir.getName());
                    BytecodeLocal stlFlag = b.createLocal("_stl_cont", null);
                    BytecodeLocal stlResult = b.createLocal("_stl_res", null);
                    this.selfTailContinueFlag = stlFlag;

                    b.beginStoreLocal(stlFlag);
                    b.emitLoadLongConstant(1L);
                    b.endStoreLocal();

                    b.beginWhile();
                      b.beginDirectLessThan();
                        b.emitLoadLongConstant(0L);
                        b.emitLoadLocal(stlFlag);
                      b.endDirectLessThan();
                      b.beginBlock();
                        b.beginStoreLocal(stlFlag);
                          b.emitLoadLongConstant(0L);
                        b.endStoreLocal();
                        b.beginStoreLocal(stlResult);
                          emitNode(ir.getBody(), b, argCount, localMap);
                        b.endStoreLocal();
                      b.endBlock();
                    b.endWhile();

                    b.emitLoadLocal(stlResult);
                }

                if (guardedFuse) {
                    b.endBlock();          // the general loop, as the guard's else branch
                    b.endConditional();
                }

                // Clean up context.
                this.inSelfTailLoop = false;
                this.selfTailParamLocals = null;
                this.selfTailContinueFlag = null;
                this.selfTailHash = null;

                b.endBlock();
            } else if (!tryEmitAccumulatorLoop(ir, captureCount, b, argCount, localMap)) {
                // A `perform` op in tail position returns its suspension as this root's value; the
                // caller's wrapper yields it, so this root need not suspend too (one fewer
                // continueWith per park through every stdlib wrapper such as await / yield_now).
                NodeIR outerTail = this.tailPerform;
                this.tailPerform = tailPerformOf(ir.getBody());
                try {
                    emitNode(ir.getBody(), b, argCount, localMap);
                } finally {
                    this.tailPerform = outerTail;
                }
            }

            b.endReturn();
            //   catch: extract MezzeSuspend and return it
            b.beginReturn();
            b.beginUnwrapSuspendedInBlock();
            b.emitLoadException();
            b.endUnwrapSuspendedInBlock();
            b.endReturn();
            b.endTryCatch();

            b.endRoot();
            if (source != null) {
                if (rootRange != null) {
                    b.endSourceSection();
                }
                b.endSource();
            }
            } finally {
                this.entryTopLevelLets = outerEntryLets;
                this.currentSource = outerSource;
            }
        });
        RootNode inner = nodes.getNode(0);
        if (inner instanceof MezzeBytecodeRootNode mbr) mbr.maySuspend = ir.getMaySuspend();   // C4
        // A root that may yield never runs on the UNCACHED tier: Truffle's uncached->cached transition
        // re-tags only the EXECUTING frame, so a continuation suspended across it resumes with its loads
        // quickened against untagged locals, a permanent deopt cycle (405 -> 99 ns a yield; see
        // bench/repro/bdsl_yield_uncached).
        if (BDSL_PARK && ir.getMaySuspend() && inner instanceof MezzeBytecodeRootNode mbr2) {
            mbr2.getBytecodeNode().setUncachedThreshold(0);
        }
        // PROBE: MEZZE_DUMP_BC=<substring> prints the emitted bytecode for any
        // function whose name contains the substring. The three self-tail tiers
        // choose between a fused Java loop, a direct while, and a flag-based
        // fallback, and which one wins is NOT predictable from the op count on
        // paper — the fallback beats direct-while on a trivial body. Reading
        // the listing is the only way to see why.
        {
            String want = System.getenv("MEZZE_DUMP_BC");
            if (want != null && probeMatches(want, ir.getName())) {
                System.err.println("=== BC " + probeLabel(ir)
                        + " params=" + ir.getParamNames() + " ===");
                System.err.println(
                    ((com.oracle.truffle.api.bytecode.BytecodeRootNode) inner)
                        .getBytecodeNode().dump());
            }
        }
        if (trampoline != null) {
            // For self-tail-loop, the loop is inside the BDSL root —
            // tell the trampoline there are no tail calls so it uses
            // the fast path (DirectCallNode, no LoopNode).
            trampoline.attachInner(inner, hasTail && !selfTailLoop);
            return trampoline;
        }
        // No tail calls in body — return raw BDSL root, skip trampoline overhead.
        return inner;
    }

    /**
     * Static analysis: does the IR body contain any tail-call site
     * (CallDirectIR with isTailCall=true or CallIndirectIR with
     * isTailCall=true)? Only functions whose bodies produce
     * TailCallException need the outer trampoline wrapper.
     */
    private boolean hasTailCall(NodeIR node) {
        if (node == null) return false;
        if (node instanceof CallDirectIR c) {
            if (c.isTailCall()) return true;
            for (NodeIR arg : c.getArgs()) if (hasTailCall(arg)) return true;
            return false;
        }
        if (node instanceof CallIndirectIR ci) {
            if (ci.isTailCall()) return true;
            return hasTailCall(ci.getFunction()) || hasTailCall(ci.getArg());
        }
        if (node instanceof CallLocalIR cl) {
            return hasTailCall(cl.getArg());
        }
        if (node instanceof CallIndirectScalarIR ci) {
            if (ci.isTailCall()) return true;
            if (hasTailCall(ci.getFunction())) return true;
            for (NodeIR arg : ci.getArgs()) if (hasTailCall(arg)) return true;
            return false;
        }
        if (node instanceof PartialApplyDirectIR pa) {
            if (pa.isTailCall()) return true;
            for (FieldIR f : pa.getPartialFields()) if (hasTailCall(f.getValue())) return true;
            return false;
        }
        if (node instanceof DictMethodCallIR dm) {
            return hasTailCall(dm.getArg());
        }
        if (node instanceof CallNativeIR cn) {
            for (NodeIR arg : cn.getArgs()) if (hasTailCall(arg)) return true;
            return hasTailCall(cn.getArg());
        }
        if (node instanceof InlineBinaryOpIR bin) {
            return hasTailCall(bin.getLeft()) || hasTailCall(bin.getRight());
        }
        if (node instanceof IfIR i) {
            return hasTailCall(i.getCond()) || hasTailCall(i.getThenBr()) || hasTailCall(i.getElseBr());
        }
        if (node instanceof BlockIR blk) {
            for (StmtIR s : blk.getStmts()) {
                NodeIR child = (s instanceof StmtIR.Let l) ? l.getValue()
                             : ((StmtIR.Expr) s).getNode();
                if (hasTailCall(child)) return true;
            }
            return hasTailCall(blk.getResult());
        }
        if (node instanceof MakeRecordIR m) {
            for (FieldIR f : m.getFields()) if (hasTailCall(f.getValue())) return true;
            return false;
        }
        if (node instanceof ReadFieldIR r) return hasTailCall(r.getRecord());
        if (node instanceof RecordUpdateIR ru) {
            if (hasTailCall(ru.getRecord())) return true;
            for (FieldIR f : ru.getUpdates()) if (hasTailCall(f.getValue())) return true;
            return false;
        }
        if (node instanceof MakeVariantIR mv) {
            return mv.getPayload() != null && hasTailCall(mv.getPayload());
        }
        if (node instanceof MakeSeqIR seq) {
            for (SeqElementIR e : seq.getElements()) {
                if (e instanceof SeqElementIR.Regular reg && hasTailCall(reg.getNode())) return true;
                if (e instanceof SeqElementIR.Spread sp && hasTailCall(sp.getNode())) return true;
            }
            return false;
        }
        // MakeLambdaIR: captures are frame slot indices, no NodeIR children.
        // (A tail call inside a lambda body sits in a different FunctionIR
        // that we'll analyze separately when it's compiled.)
        if (node instanceof MakeLambdaIR) return false;
        if (node instanceof MatchIR m) {
            if (hasTailCall(m.getScrutinee())) return true;
            for (CaseIR c : m.getCases()) {
                if (c.getGuard() != null && hasTailCall(c.getGuard())) return true;
                if (hasTailCall(c.getBody())) return true;
            }
            return false;
        }
        if (node instanceof WriteLocalIR w) return hasTailCall(w.getValue());
        if (node instanceof PerformOpIR p) return hasTailCall(p.getArg());
        if (node instanceof HandleIR h) {
            if (hasTailCall(h.getBody())) return true;
            for (HandlerBindIR hb : h.getHandlers()) {
                if (hb.getParams() != null && hasTailCall(hb.getParams())) return true;
            }
            return false;
        }
        if (node instanceof EffectBindingIR) return false;
        if (node instanceof InterpolatedStringIR is) {
            for (StringPartIR p : is.getParts()) {
                if (p instanceof StringPartIR.Expr ep && hasTailCall(ep.getNode())) return true;
            }
            return false;
        }
        // Literals, ReadLocal, Unit — no children.
        return false;
    }

    /**
     * Returns true iff every tail-call site in the subtree is a
     * scalar-ABI {@link CallDirectIR} targeting {@code selfHash}.
     * Vacuously true when there are no tail-calls at all — caller
     * should gate on {@link #hasTailCall} first.
     *
     * <p>When this returns true the body can be compiled as a BDSL
     * {@code While} loop: self-tail-calls become local-variable
     * updates + loop continue, eliminating TailCallException overhead.
     */
    /**
     * A NON-TAIL self-recursion that is tail recursion MODULO AN ASSOCIATIVE
     * OPERATOR, i.e. `f(n) = if c then <identity> else g(n) op f(args)`.
     *
     * <p>`surface:37`'s `rsum` is the shape, and its lowered IR is exactly:
     * <pre>
     *   If(cond = LE(ReadLocal 0, 0),
     *      then = LongLit 0,                       // the identity for ADD
     *      else = ADD(ReadLocal 0,                 // g(params)
     *                 CallDirect(self, [SUB(ReadLocal 0, 1)], isTailCall=false)))
     * </pre>
     *
     * <p>WHY IT IS WORTH DETECTING: such a function can run as a LOOP with an
     * accumulator, and the loop is 259 ps a frame against the recursion's 2 056 —
     * **7.9x**, measured in one process at equal frame counts. It also passes Java,
     * whose 429-453 ps per frame is a real call because C2 does not do this
     * transform either.
     *
     * <p>THE CONDITIONS ARE SEMANTICS, NOT HEURISTICS, and all three are required:
     * <ul>
     *   <li>the operator must be ASSOCIATIVE — the original right-associates
     *       (`g(n) op (g(n-1) op … op base)`) and the accumulator left-associates,
     *       so they agree only if it is. (An earlier version of this comment said
     *       Mezze `Int` wraps. IT DOES NOT — overflow is an error — so associativity
     *       alone is not enough; see tryEmitAccumulatorLoop for what is.) `Float` is
     *       excluded by the integer-literal base case below;
     *   <li>the base case must be the operator's IDENTITY (0 for ADD, 1 for MUL) —
     *       `g(n) op (g(n-1) op base)` equals `(base op g(n)) op g(n-1)` only when
     *       base is a two-sided identity;
     *   <li>the body must be PURE, since reassociating changes the order in which
     *       the operands are produced. `maySuspend` on the self-call is the
     *       available signal.
     * </ul>
     *
     * <p>Returns the operator when the shape matches, else null. Consumed by
     * {@link #tryEmitAccumulatorLoop}, which adds its own restrictions on the
     * sub-expressions. (Note on floats: `ADD`/`MUL` are shared between Int and Float;
     * what keeps floats out is the INTEGER-LITERAL base case below, not the operator.)
     */
    private InlineOp associativeSelfRecursionOp(FunctionIR ir) {
        if (ir.getMaySuspend()) return null;                       // not pure
        if (ir.getParamSlots().size() != 1) return null;           // one param, for now
        NodeIR body = ir.getBody();
        if (!(body instanceof IfIR iff)) return null;
        // The base case must be the operator's identity, so it has to be a literal.
        if (!(iff.getThenBr() instanceof LongLitIR base)) return null;
        if (!(iff.getElseBr() instanceof InlineBinaryOpIR comb)) return null;
        InlineOp op = comb.getOp();
        long identity;
        if (op == InlineOp.ADD) identity = 0L;
        else if (op == InlineOp.MUL) identity = 1L;
        else return null;                                          // associative ops only
        if (base.getValue() != identity) return null;
        // Exactly ONE operand may be the self-call, and it must be the non-tail,
        // scalar-ABI direct call this function makes to itself.
        boolean leftIsSelf = isNonTailSelfCall(comb.getLeft(), ir.getHash());
        boolean rightIsSelf = isNonTailSelfCall(comb.getRight(), ir.getHash());
        if (leftIsSelf == rightIsSelf) return null;                // neither, or both
        // The OTHER operand, g(params), must not itself recurse or suspend.
        NodeIR g = leftIsSelf ? comb.getRight() : comb.getLeft();
        if (mentionsSelfCall(g, ir.getHash())) return null;
        return op;
    }

    /**
     * EMIT the accumulator loop for `f(n) = if c(n) then 0 else g(n) + f(next(n))`:
     * <pre>
     *   p = n;  acc = 0;  nn = np = true;
     *   try {
     *     while ((nn || np) &amp;&amp; !c(p)) {
     *       t = g(p);  nn &amp;= t &gt;= 0;  np &amp;= t &lt;= 0;
     *       acc = acc + t;  p = next(p);
     *     }
     *     result = (nn || np) ? acc : &lt;the original body&gt;;
     *   } catch { result = &lt;the original body&gt;; }
     * </pre>
     *
     * <p>WHY IT IS NOT SIMPLY `acc += g(p)`. The loop sums left to right,
     * `((0 + g0) + g1) + …`, where the recursion sums `g0 + (g1 + (… + 0))`. If Int
     * wrapped, associativity would make those equal and that would be the end of it.
     * MEZZE INT DOES NOT WRAP — overflow is an error — so the two groupings can differ
     * in WHETHER THEY FAIL: `MAX + (1 + (-1))` is MAX, `((0 + MAX) + 1) + -1` overflows.
     * (The detector's original comment claimed wrapping; a test of 25! caught it.) Two
     * things make the loop exact:
     * <ul>
     *   <li>ALL TERMS SHARE A SIGN (`nn` all &gt;= 0, or `np` all &lt;= 0). Then every partial
     *       sum of EITHER grouping lies between 0 and the total, so if the loop's
     *       left-to-right sum does not overflow, the recursion's does not either, and
     *       both equal the total. The first term of the other sign ends the loop.
     *   <li>ANY OVERFLOW, in `g`, in `next`, in the condition or in the running sum,
     *       throws out of the loop.
     * </ul>
     * In both cases the answer comes from THE ORIGINAL BODY, evaluated from the original
     * argument: its value if it has one, its own error if it does not. `c`, `g` and
     * `next` are {@link #accSimple}, so re-running them is unobservable. Its self-call
     * re-enters this same root, which tries the loop again from the smaller argument —
     * exact by induction, slower only on the paths that were going to be unusual anyway.
     *
     * <p>MUL IS DECLINED: the same argument needs "no term is 0 and the product is not
     * MIN_VALUE", and factorial leaves Int at 21! regardless.
     *
     * <p>SINCE THE GROWING Int (2026-12-21) an Int overflow is no longer an error: `+` grows to a
     * BigInteger, so the loop's running sum simply grows and nothing throws out of it for that reason —
     * `AssociativeRecursionLoopTest` "a million-deep sum past 64 bits stays a loop" pins it. Exact integer
     * addition is associative, so the same-sign restriction above is now stronger than correctness needs
     * (and exact `*` would be safe too); both are left as they are until loop work resumes — the user
     * deferred it.
     *
     * <p>ONE DELIBERATE DIFFERENCE. The recursion overflowed the STACK at depth; the loop
     * has no frames. `rsum { n = 1000000 }` was a stack-overflow error and is now
     * 500000500000. The other side of that coin: a recursion that never reaches its base
     * case used to fail fast with a stack overflow and now runs until its arithmetic
     * overflows — which is what a hand-written tail call already does.
     *
     * <p>`MEZZE_NO_ACCLOOP=1` disables it, so one build measures both arms.
     */
    private boolean tryEmitAccumulatorLoop(FunctionIR ir, int captureCount,
                                           MezzeBytecodeRootNodeGen.Builder b,
                                           int argCount, BytecodeLocal[] localMap) {
        // "1" exactly, NOT "is set": an A/B loop that passed `MEZZE_NO_ACCLOOP=` (set but
        // empty) for its ON arm disabled the transform in BOTH arms and produced a
        // confident "no difference" on the day this landed.
        if ("1".equals(System.getenv("MEZZE_NO_ACCLOOP"))) return false;
        if (associativeSelfRecursionOp(ir) != InlineOp.ADD) return false;
        IfIR iff = (IfIR) ir.getBody();
        InlineBinaryOpIR comb = (InlineBinaryOpIR) iff.getElseBr();
        boolean leftIsSelf = isNonTailSelfCall(comb.getLeft(), ir.getHash());
        CallDirectIR self = (CallDirectIR) (leftIsSelf ? comb.getLeft() : comb.getRight());
        NodeIR g = leftIsSelf ? comb.getRight() : comb.getLeft();
        if (self.getArgs().size() != 1) return false;
        NodeIR next = self.getArgs().get(0);
        int paramSlot = captureCount;
        if (!(iff.getCond() instanceof InlineBinaryOpIR cond)) return false;
        switch (cond.getOp()) {
            case LT, LE, GT, GE, EQ, NEQ -> { }
            default -> { return false; }
        }
        if (!accSimple(cond.getLeft(), paramSlot) || !accSimple(cond.getRight(), paramSlot)
                || !accSimple(g, paramSlot) || !accSimple(next, paramSlot)) {
            if (System.getenv("MEZZE_TRACE_ACCLOOP") != null) {
                System.err.println("[accloop] " + probeLabel(ir) + " DECLINED at emission: paramSlot="
                        + paramSlot + " condL=" + cond.getLeft() + " condR=" + cond.getRight()
                        + " g=" + g + " next=" + next);
            }
            return false;
        }

        recordFusedEmit("accumulator-loop:" + ir.getName());
        if (System.getenv("MEZZE_TRACE_ACCLOOP") != null) {
            System.err.println("[accloop] " + probeLabel(ir) + " EMITTED as a loop");
        }
        BytecodeLocal pLocal = b.createLocal("_acc_p", null);
        BytecodeLocal accLocal = b.createLocal("_acc", null);
        BytecodeLocal tLocal = b.createLocal("_acc_t", null);
        BytecodeLocal nnLocal = b.createLocal("_acc_nn", null);
        BytecodeLocal npLocal = b.createLocal("_acc_np", null);
        BytecodeLocal resLocal = b.createLocal("_acc_res", null);

        b.beginBlock();
        b.beginTryCatch();

        // ── try ──
        b.beginBlock();
        b.beginStoreLocal(pLocal);   b.emitLoadArgument(captureCount);  b.endStoreLocal();
        b.beginStoreLocal(accLocal); b.emitLoadLongConstant(0L);        b.endStoreLocal();
        b.beginStoreLocal(nnLocal);  b.emitLoadBooleanConstant(true);   b.endStoreLocal();
        b.beginStoreLocal(npLocal);  b.emitLoadBooleanConstant(true);   b.endStoreLocal();

        // Reuse the self-tail-loop remapping: parameter reads become reads of pLocal.
        this.inSelfTailLoop = true;
        this.selfTailParamLocals = new BytecodeLocal[]{pLocal};
        this.selfTailCaptureCount = captureCount;
        this.selfTailHash = ir.getHash();
        try {
            b.beginWhile();
            //   (nn || np) && !c(p)
            b.beginDirectAnd();
            b.beginDirectOr(); b.emitLoadLocal(nnLocal); b.emitLoadLocal(npLocal); b.endDirectOr();
            stlEmitInvertedCond(cond, b, argCount, localMap);
            b.endDirectAnd();

            b.beginBlock();
            b.beginStoreLocal(tLocal);
            emitNode(g, b, argCount, localMap);
            b.endStoreLocal();
            b.beginStoreLocal(nnLocal);
            b.beginDirectAnd();
            b.emitLoadLocal(nnLocal);
            b.beginDirectGreaterThanOrEqual(); b.emitLoadLocal(tLocal); b.emitLoadLongConstant(0L); b.endDirectGreaterThanOrEqual();
            b.endDirectAnd();
            b.endStoreLocal();
            b.beginStoreLocal(npLocal);
            b.beginDirectAnd();
            b.emitLoadLocal(npLocal);
            b.beginDirectLessThanOrEqual(); b.emitLoadLocal(tLocal); b.emitLoadLongConstant(0L); b.endDirectLessThanOrEqual();
            b.endDirectAnd();
            b.endStoreLocal();
            b.beginStoreLocal(accLocal);
            b.beginDirectAdd(); b.emitLoadLocal(accLocal); b.emitLoadLocal(tLocal); b.endDirectAdd();
            b.endStoreLocal();
            b.beginStoreLocal(pLocal);
            emitNode(next, b, argCount, localMap);
            b.endStoreLocal();
            b.endBlock();
            b.endWhile();
        } finally {
            this.inSelfTailLoop = false;
            this.selfTailParamLocals = null;
            this.selfTailContinueFlag = null;
            this.selfTailHash = null;
        }

        // result = (nn || np) ? acc : <original body, from the ORIGINAL argument>
        b.beginStoreLocal(resLocal);
        b.beginConditional();
        b.beginDirectOr(); b.emitLoadLocal(nnLocal); b.emitLoadLocal(npLocal); b.endDirectOr();
        b.emitLoadLocal(accLocal);
        emitNode(ir.getBody(), b, argCount, localMap);
        b.endConditional();
        b.endStoreLocal();
        b.endBlock();

        // ── catch: something overflowed; the original body decides what that means ──
        b.beginStoreLocal(resLocal);
        emitNode(ir.getBody(), b, argCount, localMap);
        b.endStoreLocal();

        b.endTryCatch();
        b.emitLoadLocal(resLocal);
        b.endBlock();
        return true;
    }

    /**
     * An expression the accumulator loop may reorder: the parameter, an integer literal,
     * or wrapping `+ - *` over those. Nothing that can trap, suspend, allocate or observe.
     */
    private boolean accSimple(NodeIR n, int paramSlot) {
        if (n instanceof LongLitIR) return true;
        if (n instanceof ReadLocalIR rl) return rl.getSlot() == paramSlot;
        if (n instanceof ReadArgIR ra) return ra.getIndex() == paramSlot;
        if (n instanceof InlineBinaryOpIR bin) {
            switch (bin.getOp()) {
                case ADD, SUB, MUL -> { }
                default -> { return false; }
            }
            return accSimple(bin.getLeft(), paramSlot) && accSimple(bin.getRight(), paramSlot);
        }
        return false;
    }

    /** A non-tail, scalar-ABI {@link CallDirectIR} whose target is [selfHash]. */
    private boolean isNonTailSelfCall(NodeIR n, Hash selfHash) {
        return n instanceof CallDirectIR c
                && !c.isTailCall()
                && c.isScalarABI()
                && c.getTargetHash().equals(selfHash);
    }

    /** Conservative: does [n] mention a call to [selfHash] anywhere beneath it? */
    private boolean mentionsSelfCall(NodeIR n, Hash selfHash) {
        if (n == null) return false;
        if (n instanceof CallDirectIR c && c.getTargetHash().equals(selfHash)) return true;
        if (n instanceof InlineBinaryOpIR b) {
            return mentionsSelfCall(b.getLeft(), selfHash)
                    || mentionsSelfCall(b.getRight(), selfHash);
        }
        if (n instanceof IfIR i) {
            return mentionsSelfCall(i.getCond(), selfHash)
                    || mentionsSelfCall(i.getThenBr(), selfHash)
                    || mentionsSelfCall(i.getElseBr(), selfHash);
        }
        if (n instanceof CallDirectIR c2) {
            for (NodeIR a : c2.getArgs()) if (mentionsSelfCall(a, selfHash)) return true;
        }
        return false;
    }

    private boolean allTailCallsAreSelfScalar(NodeIR node, Hash selfHash) {
        if (node == null) return true;
        if (node instanceof CallDirectIR c) {
            if (c.isTailCall()) {
                return c.isScalarABI() && c.getTargetHash().equals(selfHash);
            }
            for (NodeIR arg : c.getArgs()) if (!allTailCallsAreSelfScalar(arg, selfHash)) return false;
            return true;
        }
        if (node instanceof CallIndirectIR ci) {
            if (ci.isTailCall()) return false;
            return allTailCallsAreSelfScalar(ci.getFunction(), selfHash)
                    && allTailCallsAreSelfScalar(ci.getArg(), selfHash);
        }
        if (node instanceof CallLocalIR cl) {
            return allTailCallsAreSelfScalar(cl.getArg(), selfHash);
        }
        if (node instanceof CallIndirectScalarIR ci) {
            if (ci.isTailCall()) return false;
            if (!allTailCallsAreSelfScalar(ci.getFunction(), selfHash)) return false;
            for (NodeIR arg : ci.getArgs()) if (!allTailCallsAreSelfScalar(arg, selfHash)) return false;
            return true;
        }
        if (node instanceof PartialApplyDirectIR pa) {
            if (pa.isTailCall()) return false;
            for (FieldIR f : pa.getPartialFields()) if (!allTailCallsAreSelfScalar(f.getValue(), selfHash)) return false;
            return true;
        }
        if (node instanceof DictMethodCallIR dm) {
            return allTailCallsAreSelfScalar(dm.getArg(), selfHash);
        }
        if (node instanceof CallNativeIR cn) {
            for (NodeIR arg : cn.getArgs()) if (!allTailCallsAreSelfScalar(arg, selfHash)) return false;
            return allTailCallsAreSelfScalar(cn.getArg(), selfHash);
        }
        if (node instanceof InlineBinaryOpIR bin) {
            return allTailCallsAreSelfScalar(bin.getLeft(), selfHash)
                    && allTailCallsAreSelfScalar(bin.getRight(), selfHash);
        }
        if (node instanceof IfIR i) {
            return allTailCallsAreSelfScalar(i.getCond(), selfHash)
                    && allTailCallsAreSelfScalar(i.getThenBr(), selfHash)
                    && allTailCallsAreSelfScalar(i.getElseBr(), selfHash);
        }
        if (node instanceof BlockIR blk) {
            for (StmtIR s : blk.getStmts()) {
                NodeIR child = (s instanceof StmtIR.Let l) ? l.getValue()
                        : ((StmtIR.Expr) s).getNode();
                if (!allTailCallsAreSelfScalar(child, selfHash)) return false;
            }
            return allTailCallsAreSelfScalar(blk.getResult(), selfHash);
        }
        if (node instanceof MakeRecordIR m) {
            for (FieldIR f : m.getFields()) if (!allTailCallsAreSelfScalar(f.getValue(), selfHash)) return false;
            return true;
        }
        if (node instanceof ReadFieldIR r) return allTailCallsAreSelfScalar(r.getRecord(), selfHash);
        if (node instanceof RecordUpdateIR ru) {
            if (!allTailCallsAreSelfScalar(ru.getRecord(), selfHash)) return false;
            for (FieldIR f : ru.getUpdates()) if (!allTailCallsAreSelfScalar(f.getValue(), selfHash)) return false;
            return true;
        }
        if (node instanceof MakeVariantIR mv) {
            return mv.getPayload() == null || allTailCallsAreSelfScalar(mv.getPayload(), selfHash);
        }
        if (node instanceof MakeSeqIR seq) {
            for (SeqElementIR e : seq.getElements()) {
                if (e instanceof SeqElementIR.Regular reg && !allTailCallsAreSelfScalar(reg.getNode(), selfHash)) return false;
                if (e instanceof SeqElementIR.Spread sp && !allTailCallsAreSelfScalar(sp.getNode(), selfHash)) return false;
            }
            return true;
        }
        if (node instanceof MakeLambdaIR) return true;
        if (node instanceof MatchIR m) {
            if (!allTailCallsAreSelfScalar(m.getScrutinee(), selfHash)) return false;
            for (CaseIR c : m.getCases()) {
                if (c.getGuard() != null && !allTailCallsAreSelfScalar(c.getGuard(), selfHash)) return false;
                if (!allTailCallsAreSelfScalar(c.getBody(), selfHash)) return false;
            }
            return true;
        }
        if (node instanceof WriteLocalIR w) return allTailCallsAreSelfScalar(w.getValue(), selfHash);
        if (node instanceof PerformOpIR p) return allTailCallsAreSelfScalar(p.getArg(), selfHash);
        if (node instanceof HandleIR h) {
            if (!allTailCallsAreSelfScalar(h.getBody(), selfHash)) return false;
            for (HandlerBindIR hb : h.getHandlers()) {
                if (hb.getParams() != null && !allTailCallsAreSelfScalar(hb.getParams(), selfHash)) return false;
            }
            return true;
        }
        if (node instanceof EffectBindingIR) return true;
        if (node instanceof InterpolatedStringIR is) {
            for (StringPartIR p : is.getParts()) {
                if (p instanceof StringPartIR.Expr ep && !allTailCallsAreSelfScalar(ep.getNode(), selfHash)) return false;
            }
            return true;
        }
        return true;
    }

    /** Emit a load of a capture slot — same logic as MakeLambdaIR capture emission
     *  but without LoadLocalOrNull (captures are guaranteed written at devirtualized call sites). */
    private void emitCapture(CaptureIR cap, MezzeBytecodeRootNodeGen.Builder b,
                             int argCount, BytecodeLocal[] localMap) {
        int slot = cap.getSlot();
        if (slot < argCount) {
            if (inSelfTailLoop && slot >= selfTailCaptureCount) {
                b.emitLoadLocal(selfTailParamLocals[slot - selfTailCaptureCount]);
            } else {
                b.emitLoadArgument(slot);
            }
        } else {
            b.emitLoadLocal(localMap[slot - argCount]);
        }
    }

    private void emitNode(NodeIR node, MezzeBytecodeRootNodeGen.Builder b,
                          int argCount, BytecodeLocal[] localMap) {
        // Continuations, C2: a call whose callee MAY suspend (C1's flag) yields the
        // suspension onward, so this frame suspends too and resumes with the
        // callee's final value — the composition the single-root yield lacked. A
        // TAIL call needs none: the callee's continuation IS this frame's. The
        // perform op itself is wrapped the same way (a parking handler returns a
        // park request through it).
        if (BDSL_PARK && node instanceof CallNativeIR cn && cn.getMaySuspend()) {
            // A park inside this native's callback cannot yield through the native's Java frames:
            // pin the thread for the call, so such a park blocks its carrier instead.
            b.beginBlock();
            // Stepped in place by a userland scheduler's native loop, the fiber keeps this thread and
            // the loop moves to a new one (TaskMachine.handOffScheduler): a park under the pin blocks
            // the thread, and the scheduler must keep running. Nothing yields here.
            b.emitMigrateIfInline();
            BytecodeLocal slot = b.createLocal();
            b.emitPinNative(1);
            b.beginTryFinally(() -> b.emitPinNative(-1));
            b.beginStoreLocal(slot);
            emitNodeBody(node, b, argCount, localMap);
            b.endStoreLocal();
            b.endTryFinally();
            b.emitLoadLocal(slot);
            b.endBlock();
            return;
        }
        if (needsSuspendPropagation(node) && node != tailPerform) {
            emitWithSuspendPropagation(() -> emitNodeBody(node, b, argCount, localMap), b);
            return;
        }
        emitNodeBody(node, b, argCount, localMap);
    }

    /** BDSL suspension, ON by default: a parked CoopAsync task is a chain of BDSL continuations
     *  (~1.3 KB), not a blocked carrier thread, so live tasks cost memory, not threads.
     *  `MEZZE_BDSL_PARK=0` selects the carrier path, for A/B measurement only. In a native image
     *  this is fixed when the app-less shell is BUILT (`com.mezze` initialises at build time and
     *  native-image passes an env var only with `-E<NAME>`), never at run time. */
    public static final boolean BDSL_PARK = !"0".equals(System.getenv("MEZZE_BDSL_PARK"));

    /** Whether a fused chain's CALLBACKS may suspend, read from the original call's arguments: a
     *  lambda by its compiled FunctionIR's verdict and a nested call by its own flag; a variable read
     *  is data, since only chains with literal lambda callbacks are fused. The call's own flag is not
     *  used: every stdlib HOF has an open row, so it says may-suspend for a pure folder too. */
    private boolean chainCallbacksMaySuspend(NodeIR call) {
        java.util.List<NodeIR> args = new java.util.ArrayList<>();
        if (call instanceof CallDirectIR cd) args.addAll(cd.getArgs());
        else if (call instanceof CallNativeIR cn) { args.add(cn.getArg()); args.addAll(cn.getArgs()); }
        else return true;
        for (NodeIR a : args) if (argMaySuspend(a)) return true;
        return false;
    }

    /** Whether any lambda a fused chain runs (in its source, stages or sink) may suspend. The
     *  stages and the sink hold their lambdas as plain fields (the IR walker leaves them alone, so
     *  the chain keeps its exact lambda types); every NodeIR-typed field of each is judged. */
    private boolean chainLambdasMaySuspend(FusedChainIR chain) {
        boolean[] any = {false};
        com.mezze.language.truffleir.IRWalkKt.forEachChildIR(chain, child -> {
            if (!any[0] && argMaySuspend(child)) any[0] = true;
            return kotlin.Unit.INSTANCE;
        });
        if (any[0]) return true;
        for (Object stage : chain.getStages()) if (partMaySuspend(stage)) return true;
        return partMaySuspend(chain.getSink());
    }

    private boolean partMaySuspend(Object part) {
        if (part == null) return false;
        for (Class<?> c = part.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || !NodeIR.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    if (argMaySuspend((NodeIR) f.get(part))) return true;
                } catch (ReflectiveOperationException | RuntimeException e) {
                    return true;   // cannot tell: assume it may, which only costs the fused fast path
                }
            }
        }
        return false;
    }

    private boolean argMaySuspend(NodeIR n) {
        if (n instanceof MakeRecordIR rec) {
            for (var f : rec.getFields()) if (argMaySuspend(f.getValue())) return true;
            return false;
        }
        if (n instanceof MakeLambdaIR ml) {
            var ir = language == null ? null : language.lookupFunctionIR(ml.getFunctionHash());
            return ir == null || ir.getMaySuspend();
        }
        // A variable read is the chain's DATA (its source, an init): the canonicalizer fuses only
        // chains whose callbacks are literal lambdas, which are judged above.
        // A nested call (an inner chain stage such as `iter::map {…}`) is evaluated by emitted code,
        // which propagates its own suspensions; what matters is the lambdas it hands the fused loop.
        if (n instanceof CallDirectIR || n instanceof CallNativeIR) return chainCallbacksMaySuspend(n);
        return false;   // literals and other value nodes: not a callback
    }

    /** The root's tail `perform` op being emitted, which needs no propagation wrapper. */
    private NodeIR tailPerform;

    private static NodeIR tailPerformOf(NodeIR body) {
        if (body instanceof PerformOpIR) return body;
        if (body instanceof com.mezze.language.truffleir.BlockIR blk && blk.getResult() instanceof PerformOpIR) return blk.getResult();
        return null;
    }

    private static boolean needsSuspendPropagation(NodeIR node) {
        if (!BDSL_PARK) return false;
        if (node instanceof CallDirectIR c) return c.getMaySuspend() && !c.isTailCall();
        if (node instanceof CallIndirectIR ci) return ci.getMaySuspend() && !ci.isTailCall();
        if (node instanceof com.mezze.language.truffleir.CallIndirectScalarIR cs) return cs.getMaySuspend() && !cs.isTailCall();
        if (node instanceof CallLocalIR cl) return cl.getMaySuspend() && !cl.isTailCall();
        if (node instanceof DictMethodCallIR dm) return dm.getMaySuspend();
        if (node instanceof PerformOpIR) return true;
        return false;
    }

    /**
     * {@code slot = <call>; if IsSuspension(slot) { slot = Yield(slot) }; slot}. The Yield's own
     * value, what the machine hands back with {@code continueWith}, is the callee's FINAL result,
     * so the expression around the call sees what it would have seen had nothing suspended; if the
     * callee THREW, the machine resumes with a ResumeThrow and the throw happens here. A
     * statement {@code if}, not a value-carrying conditional (BUG 76: the ternary form, first-tier
     * compiled, took the yield branch on a non-suspension).
     */
    private void emitWithSuspendPropagation(Runnable emitCall, MezzeBytecodeRootNodeGen.Builder b) {
        b.beginBlock();
        BytecodeLocal slot = b.createLocal();
        b.beginStoreLocal(slot);
        b.beginAsObject();
        emitCall.run();
        b.endAsObject();
        b.endStoreLocal();
        b.beginIfThen();
        b.beginIsSuspension();
        b.emitLoadLocal(slot);
        b.endIsSuspension();
        b.beginStoreLocal(slot);
        b.beginRethrowIfResumeThrow();
        b.beginYield();
        b.emitLoadLocal(slot);
        b.endYield();
        b.endRethrowIfResumeThrow();
        b.endStoreLocal();
        b.endIfThen();
        b.emitLoadLocal(slot);
        b.endBlock();
    }

    /** The emission of a node WITHOUT the suspension-propagation gate. */
    private void emitNodeBody(NodeIR node, MezzeBytecodeRootNodeGen.Builder b,
                              int argCount, BytecodeLocal[] localMap) {
        if (node instanceof LongLitIR lit) {
            b.emitLoadLongConstant(lit.getValue());
            return;
        }
        if (node instanceof DoubleLitIR lit) {
            b.emitLoadDoubleConstant(lit.getValue());
            return;
        }
        if (node instanceof BoolLitIR lit) {
            b.emitLoadBooleanConstant(lit.getValue());
            return;
        }
        if (node instanceof StringLitIR lit) {
            b.emitLoadObjectConstant(lit.getValue());
            return;
        }
        if (node instanceof CharLitIR lit) {
            // A Mezze `Char` VALUE is a one-character String at run time, not a
            // boxed Character: `CharNatives.fromInt` returns
            // `some(String.valueOf((char) codePoint))` and every `__native_char_*`
            // handler reads its operand with `getString`. The IR node carries a
            // Java char because that is the natural field type, and
            // `ComptimeReifier` narrows the other way (`is String -> value[0]`)
            // for the same reason.
            //
            // This emitted a Character until S-14. Nothing caught it because the
            // PARSER has no character literal, so the only way to reach this node
            // was comptime-folding a Char and re-emitting it — and the first real
            // producer was the generated `impl Arbitrary for Char`, whose draw died
            // in `getString` with "Expected String for field 'c'".
            b.emitLoadObjectConstant(String.valueOf(lit.getValue()));
            return;
        }
        if (node instanceof UnitLitIR) {
            b.emitLoadObjectConstant(com.mezze.interpreter.values.MezzeRecord.empty());
            return;
        }
        if (node instanceof com.mezze.language.truffleir.InspectIR ins) {
            // #394: type-driven Inspect — bake the static PrintType as a
            // constant operand and evaluate the receiver as the dynamic operand.
            b.beginTypedInspect(ins.getPrintType(), ins.getDbgStyle());
            emitNode(ins.getValue(), b, argCount, localMap);
            b.endTypedInspect();
            return;
        }
        if (node instanceof ReadLocalIR r) {
            // IR frame layout: [captures..., params..., locals...].
            // Captures + params are both LoadArgument slots — see the
            // caller convention in MezzeFunctionRootNode (arg[0..
            // captureCount-1] = closure values, arg[captureCount..] =
            // user params). Anything at or above argCount is a local.
            int slot = r.getSlot();
            if (slot < argCount) {
                // Self-tail-loop: params live in BDSL locals (updated
                // by the loop), not in immutable arguments.
                if (inSelfTailLoop && slot >= selfTailCaptureCount) {
                    b.emitLoadLocal(selfTailParamLocals[slot - selfTailCaptureCount]);
                } else {
                    b.emitLoadArgument(slot);
                }
            } else {
                b.emitLoadLocal(localMap[slot - argCount]);
            }
            return;
        }
        if (node instanceof ReadGlobalByHashIR g) {
            b.emitReadGlobalByHash(g.getHash());
            return;
        }
        if (node instanceof ReadGlobalFnByHashIR g) {
            b.emitReadGlobalFnByHash(g.getHash());
            return;
        }
        if (node instanceof ReadArgIR r) {
            // ReadArgIR reads a captured/param slot by raw arg index.
            // The BDSL layout puts captures + params at args[0..argCount).
            int idx = r.getIndex();
            if (inSelfTailLoop && idx >= selfTailCaptureCount) {
                b.emitLoadLocal(selfTailParamLocals[idx - selfTailCaptureCount]);
            } else {
                b.emitLoadArgument(idx);
            }
            return;
        }
        if (node instanceof ReadCaptureIR r) {
            // ReadCaptureIR reads a capture at args[index] — captures
            // are laid out at the head of the argument list.
            b.emitLoadArgument(r.getIndex());
            return;
        }
        if (node instanceof FracLitIR f) {
            // Build the {numerator, denominator} record at emit time and
            // bake it as an object constant. This matches
            // FracLiteralNode.execute which caches on first call — we
            // avoid the runtime cache-check for a smaller hot path.
            String[] fields = new String[]{"numerator", "denominator"};
            com.mezze.interpreter.values.MezzeRecord frac =
                com.mezze.interpreter.values.MezzeRecord.fromFields(
                    fields, new Object[]{f.getNumerator(), f.getDenominator()});
            b.emitLoadObjectConstant(frac);
            return;
        }
        if (node instanceof WriteLocalIR w) {
            int slot = w.getSlot();
            if (slot < argCount) {
                throw new UnsupportedOperationException(
                    "Writing to an argument slot isn't supported "
                    + "(WriteLocalIR to slot " + slot + " where argCount=" + argCount + ")");
            }
            b.beginStoreLocal(localMap[slot - argCount]);
            emitNode(w.getValue(), b, argCount, localMap);
            b.endStoreLocal();
            return;
        }
        if (node instanceof InlineBinaryOpIR bin) {
            // Dispatch to a DirectXxx @OperationProxy for the callee's op.
            // Each of these forwards to the AST's DirectXxxNode
            // @Specialization logic (long/double/string/etc.). Unary ops
            // (NEG, NOT) only emit the left child.
            InlineOp op = bin.getOp();
            switch (op) {
                case ADD -> {
                    b.beginDirectAdd();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectAdd();
                }
                case SUB -> {
                    b.beginDirectSubtract();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectSubtract();
                }
                case MUL -> {
                    b.beginDirectMultiply();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectMultiply();
                }
                case DIV -> {
                    b.beginDirectDivide();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectDivide();
                }
                case MOD -> {
                    b.beginDirectModulo();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectModulo();
                }
                case EQ -> {
                    b.beginDirectEqual();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectEqual();
                }
                case NEQ -> {
                    b.beginDirectNotEqual();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectNotEqual();
                }
                case LT -> {
                    b.beginDirectLessThan();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectLessThan();
                }
                case LE -> {
                    b.beginDirectLessThanOrEqual();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectLessThanOrEqual();
                }
                case GT -> {
                    b.beginDirectGreaterThan();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectGreaterThan();
                }
                case GE -> {
                    b.beginDirectGreaterThanOrEqual();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endDirectGreaterThanOrEqual();
                }
                // `&&` AND `||` SHORT-CIRCUIT. Where the compiler knew the left side was
                // a Bool it already emitted a conditional. Every other route arrives
                // here as an inline AND / OR — the method shape `x.and { r = y }` folded
                // for a receiver whose type was still open, and the Bool native that is
                // left when Bool's `and` impl is inlined (see BoolOps) — and all must
                // give the same answer: `x != 0 && 100 / x > 20` in a callback divided
                // by zero at x = 0 until 2026-12-19 because this evaluated both operands.
                case AND -> {
                    b.beginConditional();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.emitLoadBooleanConstant(false);
                    b.endConditional();
                }
                case OR -> {
                    b.beginConditional();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    b.emitLoadBooleanConstant(true);
                    emitNode(bin.getRight(), b, argCount, localMap);
                    b.endConditional();
                }
                case NEG -> {
                    // Unary — rightIR is unused, per InlineOp comment.
                    b.beginDirectNegate();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    b.endDirectNegate();
                }
                case NOT -> {
                    b.beginDirectNot();
                    emitNode(bin.getLeft(), b, argCount, localMap);
                    b.endDirectNot();
                }
            }
            return;
        }
        if (node instanceof IfIR i) {
            // Mezze if-then-else is an expression — use Conditional so
            // BDSL treats both branches as value-producing (IfThenElse
            // would pop them as statements).
            b.beginConditional();
            emitNode(i.getCond(), b, argCount, localMap);
            emitNode(i.getThenBr(), b, argCount, localMap);
            emitNode(i.getElseBr(), b, argCount, localMap);
            b.endConditional();
            return;
        }
        if (node instanceof BlockIR blk) {
            b.beginBlock();
            final boolean debug = currentSource != null;
            // #443 Day 10 — track slot→let-init at THIS block scope so the
            // fusion peel can resolve `let xs = seq::range{…}; iter::fold(
            // iter::from_seq(xs), …)` by replacing ReadLocal(xs's slot)
            // with the range expr. Save any pre-existing entries so nested
            // blocks that shadow don't corrupt the outer scope.
            java.util.List<Integer> localAddedSlots = new java.util.ArrayList<>();
            java.util.Map<Integer, NodeIR> savedShadows = new java.util.HashMap<>();
            java.util.List<StmtIR> blkStmts = blk.getStmts();
            for (int si = 0; si < blkStmts.size(); si++) {
                StmtIR s = blkStmts.get(si);
                if (s instanceof StmtIR.Let l) {
                    // A `let` in Mezze IR is a WriteLocal to the let's
                    // slot; the AST compiler models it that way too.
                    // Emit the write, discarding the pushed value
                    // isn't needed because StoreLocal already pops.
                    //
                    // #356 — wrap in SourceSection + StatementTag so
                    // the debugger sees a breakpointable line boundary
                    // pinned to the let's location.
                    //
                    // #374 — top-level lets in `__entry__.body` also
                    // publish to MezzeContext globals so later
                    // ReadGlobalByHash and test-inspection can see them.
                    // Detected via entryTopLevelLets (populated by
                    // compileEntryFn); empty for ordinary function bodies.
                    final boolean topLevel = entryTopLevelLets.containsKey(l);
                    // A LAMBDA ONLY EVER CALLED: every use is a non-tail call the devirtualization below turns
                    // into a direct call with the captures passed in front, so the closure itself is never read.
                    // Building it anyway allocated a MezzeFunction per iteration in a loop — mechsurface k2
                    // 4 766 ps against a 419 loop (LambdaUses). Record the binding for the devirtualization and
                    // emit nothing. NOT conditioned on `debug`: that flag means "source attached", true for every
                    // built app, and the decision is a function of the IR alone, so a debugger's reparse makes the
                    // same one (a debugger shows such a local as unset — the one visible difference).
                    // The target must resolve NOW: the devirtualization falls back to an indirect call that
                    // READS the local when it does not, and the local would be empty.
                    if (!topLevel && l.getValue() instanceof MakeLambdaIR mlOnly
                            && resolveCallTarget(mlOnly.getFunctionHash()) != null
                            // NOT a recursive lambda (it captures its own slot), and no OTHER statement of the
                            // block — before it too: two lets may name each other — uses the slot.
                            && mlOnly.getCaptures().stream().noneMatch(c -> c.getSlot() == l.getSlot())
                            && com.mezze.language.truffleir.LambdaUses.onlyCalledDirectly(
                                    l.getSlot(), otherStmts(blkStmts, si), blk.getResult())) {
                        int slot = l.getSlot();
                        if (currentLetInits.containsKey(slot)) {
                            savedShadows.put(slot, currentLetInits.get(slot));
                        }
                        currentLetInits.put(slot, l.getValue());
                        localAddedSlots.add(slot);
                        localLambdas.put(slot, mlOnly);
                        continue;
                    }
                    // A lambda-valued let is clamped to its head line so a
                    // breakpoint inside the function body does not resolve to
                    // the declaration that encloses it — see
                    // {@link #toStatementCharRange}.
                    int[] range = debug
                            ? toStatementCharRange(
                                currentSource, l.getSrc(),
                                l.getValue() instanceof com.mezze.language.truffleir.MakeLambdaIR)
                            : null;
                    if (range != null) b.beginSourceSection(range[0], range[1]);
                    if (debug) b.beginTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                    b.beginStoreLocal(localMap[l.getSlot() - argCount]);
                    if (topLevel) {
                        // Wrap: StoreLocal(RegisterGlobal(hash, name, value)).
                        // RegisterGlobal is transparent (1 in → 1 out) so the
                        // outer StoreLocal still fills the frame slot.
                        b.beginRegisterGlobal(l.getContentHash(), l.getName());
                        emitNode(l.getValue(), b, argCount, localMap);
                        b.endRegisterGlobal();
                    } else {
                        emitNode(l.getValue(), b, argCount, localMap);
                    }
                    b.endStoreLocal();
                    if (debug) b.endTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                    if (range != null) b.endSourceSection();
                    // #443 Day 10 — record the binding so later peel steps
                    // can resolve ReadLocal → let init. Only pure locals,
                    // not top-level global-published lets (those are also
                    // read via ReadGlobalByHash from elsewhere and the
                    // value is already visible via the global path).
                    if (!topLevel) {
                        int slot = l.getSlot();
                        if (currentLetInits.containsKey(slot)) {
                            savedShadows.put(slot, currentLetInits.get(slot));
                        }
                        currentLetInits.put(slot, l.getValue());
                        localAddedSlots.add(slot);
                        // Track local lambda bindings for devirtualization.
                        if (l.getValue() instanceof MakeLambdaIR ml) {
                            localLambdas.put(slot, ml);
                        }
                    }
                } else if (s instanceof StmtIR.Expr e) {
                    // Bare expression statement — evaluate for side
                    // effects, drop the result. BDSL doesn't expose an
                    // explicit "drop" op inside a block. However, a
                    // top-level operation in the middle of a block IS
                    // treated as a discarded expression by the DSL —
                    // its return value is popped implicitly at the
                    // next instruction.
                    //
                    // #361 — when the stmt could yield MezzeSuspend,
                    // wrap the child in CheckSuspendedThrow so the
                    // value is intercepted before it's dropped. If it's
                    // a MezzeSuspend, CheckSuspendedThrow throws
                    // SuspendedInBlockException, which unwinds to the
                    // outer TryCatch at the function root (emitted at
                    // beginRoot), returning the suspended value as the
                    // fn's result. Non-suspended values are dropped as
                    // before (op returns void).
                    int[] range = debug ? toCharRange(currentSource, e.getSrc()) : null;
                    if (range != null) b.beginSourceSection(range[0], range[1]);
                    if (debug) b.beginTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                    // NO ABORT-SIGNAL CHECK HERE, and the attempt is worth
                    // recording. Storing the statement's value, branching on
                    // `IsAbortSignal` and RETURNING it fixed NONE of the 13
                    // failures — not even "statements after the aborting call do
                    // not run", which it was written for. `beginReturn` returns
                    // from the CURRENT function, and an abort has to travel out
                    // of however many nested calls lie between it and the
                    // boundary that owns it; returning it merely hands it to the
                    // caller, which drops or consumes it in turn. Statement
                    // positions cannot be fixed on their own: every CALL SITE
                    // needs the check too, which is the pervasive requirement
                    // the exception avoids.
                    if (canYieldSuspended(e.getNode())) {
                        b.beginCheckSuspendedThrow();
                        emitNode(e.getNode(), b, argCount, localMap);
                        b.endCheckSuspendedThrow();
                    } else {
                        emitNode(e.getNode(), b, argCount, localMap);
                    }
                    if (debug) b.endTag(com.oracle.truffle.api.instrumentation.StandardTags.StatementTag.class);
                    if (range != null) b.endSourceSection();
                }
            }
            emitNode(blk.getResult(), b, argCount, localMap);
            b.endBlock();
            // #443 Day 10 — restore prior scope: undo our additions.
            // Order: for each slot we added, either restore the shadow or
            // remove the entry entirely. Iterate over localAddedSlots so
            // we only touch what we introduced (no leaks into caller).
            for (int slot : localAddedSlots) {
                if (savedShadows.containsKey(slot)) {
                    currentLetInits.put(slot, savedShadows.get(slot));
                } else {
                    currentLetInits.remove(slot);
                }
            }
            return;
        }
        if (node instanceof FusedChainIR chain) {
            // #446 Phase 4b — canonicalized iter chain from ChainCanonicalizer.
            // See emitCanonicalIterChain for the full policy.
            // BDSL suspension: the fused loop calls its callbacks from a Java op, where a park cannot
            // yield; a chain whose callbacks may suspend runs as its original native call instead,
            // which pins the thread for the call (see emitNode).
            // The chain's OWN lambdas count too, not just the fallback's: the canonicalizer fuses
            // across `let`s, so a fold's fallback can be pure while a fused `map` stage awaits.
            boolean suspendingChain = BDSL_PARK && chain.getFallback() != null
                && (chainCallbacksMaySuspend(chain.getFallback()) || chainLambdasMaySuspend(chain));
            if (!suspendingChain && emitCanonicalIterChain(chain, b, argCount, localMap)) return;
            // The emitter can't handle this chain (complex fold body,
            // un-classifiable predicate, etc.). Fall back to the original
            // node preserved by the canonicalizer. This is the safe path:
            // the original CallDirect/CallNative is emitted as if fusion
            // never ran.
            if (chain.getFallback() != null) {
                emitNode(chain.getFallback(), b, argCount, localMap);
                return;
            }
            // No fallback available (legacy serialized data or bug in
            // the canonicalizer). Fail loud so we know which shape to add.
            throw new IllegalStateException(
                "FusedChainIR reached BDSL emit but emitter refused it and no fallback available. " +
                "Source=" + chain.getSource().getClass().getSimpleName() +
                " stages=" + chain.getStages().size() +
                " sink=" + chain.getSink().getClass().getSimpleName());
        }
        if (node instanceof CallDirectIR c) {
            // #446 Phase 5 — CallDirect to a fusable HOF (seq::fold, iter::fold,
            // etc.) is already rewritten to FusedChainIR by ChainCanonicalizer,
            // handled above. The old pattern-matching tryEmitFusedFold path
            // was removed in this phase.
            // #514: route BOTH the missing-callee case AND the FOREIGN
            // unattached-trampoline case through the LazyStub. Baking an
            // unattached trampoline as the CallDirectN operand appeared
            // safe on JVM because BFS ordering happened to attach the
            // inner before any execute reached the site. Under SVM AOT
            // there's no such ordering guarantee: `main` was emitted with
            // `compute`'s bare trampoline shell, execute ran before
            // `compute`'s Phase 2 emit completed attachInner,
            // TrampolineRootNode.execute threw "executed before
            // attachInner". LazyStub inflates on first execute by
            // compiling the callee IR fresh — always yields a fully-
            // attached target regardless of outer emit ordering.
            //
            // BUT: a locally-pre-registered trampoline (compileWithCallees
            // for a self-recursive callee) must be kept — its attachInner
            // runs synchronously before compile() returns, and self-tail-
            // calls must bake the trampoline itself so TailCallException
            // is caught by the trampoline's own loop rather than escaping
            // through a LazyStub wrapper that has no trampoline.
            boolean localTarget = compiledCallTargets.containsKey(c.getTargetHash());
            CallTarget target = resolveCallTarget(c.getTargetHash());
            boolean needSwap = target == null
                    || (!localTarget && isUnattachedTrampoline(target));
            if (needSwap && language != null) {
                CallTarget stub = language.getOrMintUserStub(c.getTargetHash(), "callee");
                if (stub != null) {
                    target = stub;
                    compiledCallTargets.put(c.getTargetHash(), stub);
                }
            }
            if (target == null) {
                throw new IllegalStateException(
                    "CallDirectIR references unknown target hash "
                    + c.getTargetHash().getHex() + " — callee must be compiled first");
            }
            // Trampoline-bypass: when the callee is a BDSL trampoline whose
            // inner body has NO tail-calls, the trampoline is a pure ABI
            // shim for AST callers. A BDSL caller passes flat scalar args
            // that skip normalizeArgs, so the LoopNode + DirectCallNode
            // wrap costs ~13-15ns per call for nothing. Retarget the emit
            // to the inner BDSL root; correctness is preserved because the
            // inner uses the same flat layout BDSL emits.
            //
            // MUST NOT bypass when hasTailCalls is true — a self-tail-call
            // throws TailCallException from inside the inner and the
            // trampoline's catch is the only thing that keeps recursion
            // stack-flat. Bypassing there means the exception escapes.
            //
            // Also MUST NOT bypass for tail-calls emitted here (the caller
            // wants its own trampoline to catch, but the target still needs
            // its trampoline reachable if it's the resume point).
            // Record-ABI callers pass a single MezzeRecord that the
            // callee's trampoline must unpack into positional slots via
            // normalizeArgs. Bypassing the trampoline sends the raw
            // record to LoadArgument(0), leaving other param slots
            // uninitialized → runtime errors (e.g. Non-exhaustive match).
            // #384: guard `tramp.getInnerTarget() != null`. Forward
            // references reserve a trampoline CallTarget before the
            // callee's inner is built; if inner is null we can't retarget
            // to it or we'd emit beginCallDirectN(null). Fall through and
            // target the trampoline itself — correctness is preserved
            // (the trampoline handles both ABIs via normalizeArgs), we
            // just lose the ~13-15 ns bypass on this specific edge case.
            // Bypass the trampoline when the callee is a pure scalar
            // function: route directly to the inner BDSL root, skipping
            // normalizeArgs overhead (~13-15 ns). Guard: closureCount==0
            // because normalizeArgs also injects captured closures into
            // the argument array — skipping it when closures exist causes
            // AIOOBE (the inner root expects [closures..., params...] but
            // receives only [params...]).
            if (c.isScalarABI()
                    && target instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode tramp
                    && !tramp.hasTailCalls()
                    && !c.isTailCall()
                    && tramp.getClosureCount() == 0
                    && tramp.getInnerTarget() != null) {
                target = tramp.getInnerTarget();
            }
            // Scalar-ABI callee-shape rule: paramCount==1 collides with
            // record ABI arity, so the caller MUST push ScalarABIMarker
            // before the value when the callee is AST. AST callers do
            // this in DirectCallScalar*; BDSL's CallDirectN passes args
            // verbatim to the callee's CallTarget; without the marker
            // the AST callee (via MezzeFunctionRootNode.execute)
            // misreads args and throws "Expected record argument".
            //
            // But when the callee is BDSL-owned we know it: the
            // trampoline strips markers anyway, so the marker is dead
            // weight (~5-10ns per hot call from the extra emit + stack
            // push). Skip it, save the round-trip. Check by inspecting
            // the target's RootNode class — TrampolineRootNode
            // (paramCount > 0) or MezzeBytecodeRootNode-generated root
            // (paramCount == 0, no wrap). AST callees use
            // MezzeFunctionRootNode.
            //
            // paramCount==0 (empty args) and paramCount>=2 (arity
            // distinct from record) never need the marker.
            // Scalar-ABI callers with arity==1 need the marker so the
            // AST callee's normalizeArgs treats args[0] as scalar not
            // record. Record-ABI callers already pass a record — the
            // callee is expecting it, so no marker needed.
            // ── for_range: compile the Mut `for_range` wrapper to a counted loop ──
            // Mut is hermetic, so no effect dispatch is needed. The gate is
            // `isScalarABI()`, which `ParamScalarizer` sets for EXTRACTED
            // LAMBDAS — and `for_range`'s `body` is one.
            //
            // This is all that remains of a three-tier KnownMutOps layer that
            // mapped 73 of mut's 94 natives onto dedicated bytecode operations:
            // typed ops (MutReadInt, MutIncr, MutSize, …), generic
            // InlineMutOp1/2/3, record-ABI InlineMutRecord1/2/3/4, and a fused
            // MUT_GET+match path. A reachability probe across the stdlib
            // compile, both mut benchmarks and the whole interpreter suite
            // (7330 tests) reached EXACTLY ONE branch — this one. The rest is
            // deleted; the commit carries the evidence.
            //
            // Worth knowing if you are tempted by the rest: the note that said
            // the layer was dead ENTIRELY proved it by killing the layer and
            // benchmarking, having poisoned tier 1 and tier 2 arity-1
            // individually. It never touched arity 4 — the branch that actually
            // fires. Deleting this one as well would have failed no test;
            // `for_range` would simply have gotten slower.
            if (c.isScalarABI() && !c.isTailCall()) {
                var mutOp = KnownMutOps.lookupOrResolve(c.getTargetHash(), language);
                if (mutOp != null
                        && mutOp.kind() == MezzeBytecodeRootNode.MUT_FOR_RANGE
                        && c.getArgs().size() == mutOp.arity()) {
                    Hash mutHash = new Hash(
                        com.mezze.interpreter.nodes.effect.MarkerEffects.MUT_EFFECT_HASH_HEX);
                    // CompiledForRange: (start, end, step, body)
                    b.beginCompiledForRange(mutHash, c.getTargetHash());
                    for (NodeIR arg : c.getArgs())
                        emitNode(arg, b, argCount, localMap);
                    b.endCompiledForRange();
                    return;
                }
            }
            // `while { cond, body }` → CompiledWhile, in tail position too: the op is a loop, not a call, so
            // there is no frame for a tail call to save (and the stdlib `for_range` calls `while` in tail
            // position, which is how `for_range1` and every tail-called `for_range` reach it).
            if (c.isScalarABI() && c.getArgs().size() == 2) {
                var mutOp = KnownMutOps.lookupOrResolve(c.getTargetHash(), language);
                if (mutOp != null && mutOp.kind() == MezzeBytecodeRootNode.MUT_WHILE) {
                    b.beginCompiledWhile();
                    for (NodeIR arg : c.getArgs())
                        emitNode(arg, b, argCount, localMap);
                    b.endCompiledWhile();
                    return;
                }
            }
            boolean needsScalarMarker = c.isScalarABI()
                    && c.getArgs().size() == 1
                    && !isBdslCallee(target);
            // Total child count: scalar marker (if needed) + actual args
            int totalChildren = (needsScalarMarker ? 1 : 0) + c.getArgs().size();
            if (c.isTailCall() && inSelfTailLoop
                    && selfTailContinueFlag != null
                    && c.getTargetHash().equals(selfTailHash)) {
                // ── Self-tail-loop (flag path): rewrite as param
                // update + continue.  Identity args (param read back
                // to itself) are elided.
                java.util.List<NodeIR> args = c.getArgs();
                b.beginBlock();
                stlEmitParamUpdate(args, selfTailParamLocals,
                        b, argCount, localMap);
                // Set continue flag = 1 (loop).
                b.beginStoreLocal(selfTailContinueFlag);
                b.emitLoadLongConstant(1L);
                b.endStoreLocal();
                // Produce a dummy value for the expression position.
                b.emitLoadLongConstant(0L);
                b.endBlock();
            } else if (c.isTailCall()) {
                b.beginTailCallDirectN(target);
                if (needsScalarMarker) {
                    b.emitLoadObjectConstant(
                            com.mezze.interpreter.nodes.function.ScalarABIMarker.INSTANCE);
                }
                for (NodeIR arg : c.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endTailCallDirectN();
            } else if (!needsScalarMarker && totalChildren == 1) {
                // Fixed-arity call: avoids @Variadic Object[] overhead.
                // canBypass: true iff the call is scalar-ABI, the callee
                // wraps a non-tail-call TrampolineRootNode, and the
                // call site is not itself a tail call. This enables
                // runtime resolve through the trampoline in CallDirect1's
                // @Cached specialization — critical for self-recursive
                // scalar-ABI calls where the emit-time bypass fails
                // (inner target null during two-phase construction).
                boolean canBypass = c.isScalarABI()
                        && target instanceof com.oracle.truffle.api.RootCallTarget rct1
                        && rct1.getRootNode() instanceof TrampolineRootNode tramp1
                        && !tramp1.hasTailCalls()
                        && tramp1.getClosureCount() == 0
                        && !trampolineHasDictParams(tramp1);
                b.beginCallDirect1(target, canBypass);
                emitNode(c.getArgs().get(0), b, argCount, localMap);
                b.endCallDirect1();
            } else if (!needsScalarMarker && totalChildren == 2) {
                boolean canBypass = c.isScalarABI()
                        && target instanceof com.oracle.truffle.api.RootCallTarget rct2
                        && rct2.getRootNode() instanceof TrampolineRootNode tramp2
                        && !tramp2.hasTailCalls()
                        && tramp2.getClosureCount() == 0
                        && !trampolineHasDictParams(tramp2);
                b.beginCallDirect2(target, canBypass);
                for (NodeIR arg : c.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endCallDirect2();
            } else if (!needsScalarMarker && totalChildren == 3) {
                boolean canBypass = c.isScalarABI()
                        && target instanceof com.oracle.truffle.api.RootCallTarget rct3
                        && rct3.getRootNode() instanceof TrampolineRootNode tramp3
                        && !tramp3.hasTailCalls()
                        && tramp3.getClosureCount() == 0
                        && !trampolineHasDictParams(tramp3);
                b.beginCallDirect3(target, canBypass);
                for (NodeIR arg : c.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endCallDirect3();
            } else {
                b.beginCallDirectN(target);
                if (needsScalarMarker) {
                    b.emitLoadObjectConstant(
                            com.mezze.interpreter.nodes.function.ScalarABIMarker.INSTANCE);
                }
                for (NodeIR arg : c.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endCallDirectN();
            }
            return;
        }
        if (node instanceof MakeRecordIR m) {
            boolean hasSpread = false;
            for (FieldIR f : m.getFields()) {
                if ("__spread__".equals(f.getName())) { hasSpread = true; break; }
            }
            String[] fieldNames = new String[m.getFields().size()];
            for (int i = 0; i < m.getFields().size(); i++) {
                fieldNames[i] = m.getFields().get(i).getName();
            }
            if (hasSpread) {
                b.beginSpreadRecord(fieldNames);
                for (FieldIR f : m.getFields()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endSpreadRecord();
            } else if (fieldNames.length == 1) {
                // Single-field record: use the specialized non-variadic
                // operation that avoids Object[] allocation and enables
                // long-quickened unboxed storage for integer values.
                b.beginMakeSingleFieldRecord(fieldNames);
                emitNode(m.getFields().get(0).getValue(), b, argCount, localMap);
                b.endMakeSingleFieldRecord();
            } else if (fieldNames.length == 2) {
                // Two-field record: fixed arity, so the operands arrive as
                // PRIMITIVES when they are numbers. The variadic MakeRecord
                // below cannot do that — its Object[] is already full of boxes
                // by the time the operation runs. See MakeRecord2.
                b.beginMakeRecord2(fieldNames);
                for (FieldIR f : m.getFields()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endMakeRecord2();
            } else if (fieldNames.length == 3) {
                b.beginMakeRecord3(fieldNames);
                for (FieldIR f : m.getFields()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endMakeRecord3();
            } else if (fieldNames.length == 4) {
                b.beginMakeRecord4(fieldNames);
                for (FieldIR f : m.getFields()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endMakeRecord4();
            } else {
                b.beginMakeRecord(fieldNames);
                for (FieldIR f : m.getFields()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endMakeRecord();
            }
            return;
        }
        if (node instanceof ReadFieldIR r) {
            b.beginReadFieldByName(r.getFieldName());
            emitNode(r.getRecord(), b, argCount, localMap);
            b.endReadFieldByName();
            return;
        }
        if (node instanceof RecordUpdateIR ru) {
            boolean hasSpread = false;
            for (FieldIR f : ru.getUpdates()) {
                if ("__spread__".equals(f.getName())) { hasSpread = true; break; }
            }
            if (hasSpread) {
                // Update-with-spread lowers to SpreadRecord over
                // (base-record + updates in order). The base record is
                // pushed as a leading "__spread__" entry; each update
                // keeps its original name (regular field or another
                // "__spread__" nested spread). buildSpreadRecord merges
                // in order, so later entries override earlier ones —
                // matching update semantics.
                int total = 1 + ru.getUpdates().size();
                String[] entryNames = new String[total];
                entryNames[0] = "__spread__";
                for (int i = 0; i < ru.getUpdates().size(); i++) {
                    entryNames[i + 1] = ru.getUpdates().get(i).getName();
                }
                b.beginSpreadRecord(entryNames);
                emitNode(ru.getRecord(), b, argCount, localMap);
                for (FieldIR f : ru.getUpdates()) {
                    emitNode(f.getValue(), b, argCount, localMap);
                }
                b.endSpreadRecord();
                return;
            }
            String[] updateNames = new String[ru.getUpdates().size()];
            for (int i = 0; i < ru.getUpdates().size(); i++) {
                updateNames[i] = ru.getUpdates().get(i).getName();
            }
            b.beginUpdateRecord(updateNames);
            emitNode(ru.getRecord(), b, argCount, localMap);
            for (FieldIR f : ru.getUpdates()) {
                emitNode(f.getValue(), b, argCount, localMap);
            }
            b.endUpdateRecord();
            return;
        }
        if (node instanceof MakeVariantIR mv) {
            NodeIR payload = mv.getPayload();
            if (payload == null) {
                // No stack operands -> BDSL generates a single-shot emit*.
                b.emitMakeVariantNoPayload(mv.getTag(), mv.getTagName());
            } else if (payload instanceof MakeRecordIR rec
                    && rec.getFields().size() == 1) {
                // Single-field variant fusion: skip MakeRecord, pass the raw
                // value directly via MakeVariantSingleFieldPayload.  Typed
                // specializations (doLong / doDouble / doObject) store it
                // without boxing.  Eliminates MezzeRecord + Object[1]
                // allocations on the hot path.  The extra fieldName operand
                // lets getPayloadValue() lazily materialize a MezzeRecord for
                // cold-path consumers.  ReadVariantField on the match side
                // reads the raw typed payload directly.
                String fieldName = rec.getFields().get(0).getName();
                b.beginMakeVariantSingleFieldPayload(mv.getTag(), mv.getTagName(), fieldName);
                emitNode(rec.getFields().get(0).getValue(), b, argCount, localMap);
                b.endMakeVariantSingleFieldPayload();
            } else {
                b.beginMakeVariantSinglePayload(mv.getTag(), mv.getTagName());
                emitNode(payload, b, argCount, localMap);
                b.endMakeVariantSinglePayload();
            }
            return;
        }
        if (node instanceof MatchIR m) {
            emitMatch(m, b, argCount, localMap);
            return;
        }
        if (node instanceof SeqGetIR sg) {
            b.beginSeqGet();
            emitNode(sg.getSeq(), b, argCount, localMap);
            emitNode(sg.getIndex(), b, argCount, localMap);
            b.endSeqGet();
            return;
        }
        if (node instanceof MakeSeqIR ms) {
            long isSpreadBits = 0L;
            for (int i = 0; i < ms.getElements().size(); i++) {
                if (ms.getElements().get(i) instanceof SeqElementIR.Spread) {
                    isSpreadBits |= (1L << i);
                }
            }
            if (isSpreadBits == 0L) {
                b.beginMakeSeq();
                for (SeqElementIR el : ms.getElements()) {
                    SeqElementIR.Regular reg = (SeqElementIR.Regular) el;
                    emitNode(reg.getNode(), b, argCount, localMap);
                }
                b.endMakeSeq();
            } else {
                b.beginMakeSeqWithSpread(isSpreadBits);
                for (SeqElementIR el : ms.getElements()) {
                    NodeIR value = (el instanceof SeqElementIR.Spread sp)
                            ? sp.getNode()
                            : ((SeqElementIR.Regular) el).getNode();
                    emitNode(value, b, argCount, localMap);
                }
                b.endMakeSeqWithSpread();
            }
            return;
        }
        if (node instanceof InterpolatedStringIR is) {
            String[] parts = new String[is.getParts().size()];
            for (int i = 0; i < is.getParts().size(); i++) {
                StringPartIR p = is.getParts().get(i);
                parts[i] = (p instanceof StringPartIR.Lit lit) ? lit.getValue() : null;
            }
            int exprParts = 0;
            for (StringPartIR p : is.getParts()) if (p instanceof StringPartIR.Expr) exprParts++;
            // ONE expression takes the fixed-arity operation, which has no
            // variadic array to allocate. See InterpolateString1.
            boolean one = exprParts == 1;
            if (one) b.beginInterpolateString1(parts); else b.beginInterpolateString(parts);
            for (StringPartIR p : is.getParts()) {
                if (p instanceof StringPartIR.Expr e) {
                    // Wrap suspend-capable parts so a MezzeSuspend flows
                    // out as SuspendedInBlockException instead of being
                    // toString'd into the assembled string. Caught at fn
                    // root's outer TryCatch (#361). Non-suspending parts
                    // (literals, ReadLocal, etc.) skip the check — cheap.
                    if (canYieldSuspended(e.getNode())) {
                        b.beginCheckSuspendedPassThrough();
                        emitNode(e.getNode(), b, argCount, localMap);
                        b.endCheckSuspendedPassThrough();
                    } else {
                        emitNode(e.getNode(), b, argCount, localMap);
                    }
                }
            }
            if (one) b.endInterpolateString1(); else b.endInterpolateString();
            return;
        }
        if (node instanceof CallIndirectIR ci) {
            // Peephole: CallIndirect(ReadField(x, opName), MakeRecord({r=y}))
            // is an inline binary op via ability method dispatch. Fold to
            // InlineBinaryOp so the receiver is never read as a field —
            // avoids "Expected record for field 'gt', got: Long" when x
            // is a primitive. Mirrors TruffleCompiler.tryCompileInlineOp.
            if (!ci.isTailCall()) {
                InlineBinaryOpIR folded = tryFoldInlineOp(ci);
                if (folded != null) {
                    emitInlineBinaryOp(folded, b, argCount, localMap);
                    return;
                }
                // #346 Group B: fold `x.to_dbg{}` / `x.to_str{}` on
                // scalar (or any) receiver into an inline stringify.
                // Same shape as tryFoldInlineOp: the desugar is
                // CallIndirect(ReadField(x, "to_dbg"), MakeRecord{it=x}).
                // Without this, the ReadField hits ReadFieldByName's
                // doNotRecord fallback on a Long/Double/Bool/Str/Char
                // receiver and throws. Mirrors DirectInspectNode's
                // AST-side auto-derive.
                NodeIR receiver = tryFoldInspectMethod(ci);
                if (receiver != null) {
                    ReadFieldIR rf = (ReadFieldIR) ci.getFunction();
                    boolean dbgStyle = "to_dbg".equals(rf.getFieldName());
                    b.beginInlineScalarInspect(dbgStyle);
                    emitNode(receiver, b, argCount, localMap);
                    b.endInlineScalarInspect();
                    return;
                }
            }
            if (ci.isTailCall()) {
                b.beginTailCallIndirect();
                emitNode(ci.getFunction(), b, argCount, localMap);
                emitNode(ci.getArg(), b, argCount, localMap);
                b.endTailCallIndirect();
            } else {
                b.beginCallIndirect();
                emitNode(ci.getFunction(), b, argCount, localMap);
                emitNode(ci.getArg(), b, argCount, localMap);
                b.endCallIndirect();
            }
            return;
        }
        if (node instanceof DictMethodCallIR dm) {
            // Dict method dispatch: read impl fn from a dictSlot, call
            // it with the single record arg (the receiver is already
            // injected into that record as "it" upstream).
            // The dict slot holds a MezzeFunction at runtime — either the
            // user's ability impl or a native fallback resolved by
            // TrampolineRootNode.unpackRecordSlow when the caller passed
            // the {} sentinel (pre-mono dead-dict case).
            int slot = dm.getDictSlot();
            b.beginCallIndirect();
            if (slot < argCount) {
                b.emitLoadArgument(slot);
            } else {
                b.emitLoadLocal(localMap[slot - argCount]);
            }
            emitNode(dm.getArg(), b, argCount, localMap);
            b.endCallIndirect();
            return;
        }
        if (node instanceof PartialApplyDirectIR pa) {
            // Materialize the partial-fields record, then hand it to
            // MonomorphicCall which does the has-all-parameters check
            // and returns either a partially-applied MezzeFunction or
            // the completed call's result. See MezzeBytecodeRootNode
            // MonomorphicCall op.
            String[] fieldNames = new String[pa.getPartialFields().size()];
            for (int i = 0; i < pa.getPartialFields().size(); i++) {
                fieldNames[i] = pa.getPartialFields().get(i).getName();
            }
            b.beginMonomorphicCall(pa.getTargetHash());
            b.beginMakeRecord(fieldNames);
            for (FieldIR f : pa.getPartialFields()) {
                emitNode(f.getValue(), b, argCount, localMap);
            }
            b.endMakeRecord();
            b.endMonomorphicCall();
            return;
        }
        if (node instanceof EffectBindingIR eb) {
            // Delegate to a cached EffectBindingNode via the EffectBinding
            // op — reads resume/abort/scope from HandlerChainRegistry.dispatching()
            // or MezzeContext. Zero stack input.
            b.emitEffectBinding(eb.getName());
            return;
        }
        if (node instanceof PerformOpIR p) {
            // Mut.mutate { act = X } fast path: emit PerformMutMutateAct
            // with the act lambda directly, skipping the {act = X} wrapper
            // record. OpCallNode.executeMutMutateActFast builds a minimal
            // EA-scalarizable wrapper at runtime. See #257 marker fast path.
            if (isMutMutateWithActLambda(p)) {
                com.mezze.language.truffleir.MakeRecordIR mr =
                    (com.mezze.language.truffleir.MakeRecordIR) p.getArg();
                b.beginPerformMutMutateAct(p.getEffectHash());
                emitNode(mr.getFields().get(0).getValue(), b, argCount, localMap);
                b.endPerformMutMutateAct();
                return;
            }
            // Path D (docs/perf/bdsl-effects-path-d-2026-07.md): every
            // perform lowers to a BDSL PerformD op — a direct
            // chain-dispatch native call, no Loom fiber, no reflection.
            // resume is fall-through (single-return); abort throws
            // AbortPerformException. See YieldDispatch for semantics.
            b.beginPerformD(p.getEffectHash(), p.getOperationName());
            emitNode(p.getArg(), b, argCount, localMap);
            b.endPerformD();
            return;
        }
        if (node instanceof HandleIR h) {
            emitHandle(h, b, argCount, localMap);
            return;
        }
        if (node instanceof CallIndirectScalarIR ci) {
            // ── Local lambda devirtualization ──
            // When the call target is a ReadLocal that resolves to a let-bound
            // MakeLambdaIR, we know the exact CallTarget at compile time.
            // Emit CallDirect (captures prepended to args) instead of
            // CallIndirect — the ConstantOperand CallTarget lets the JIT
            // inline the callee completely, eliminating the 30×+ PIC overhead.
            if (!ci.isTailCall() && ci.getFunction() instanceof ReadLocalIR readFn) {
                MakeLambdaIR lambdaIR = localLambdas.get(readFn.getSlot());
                if (lambdaIR != null) {
                    CallTarget lambdaTarget = resolveCallTarget(lambdaIR.getFunctionHash());
                    if (lambdaTarget != null) {
                        int captureCount = lambdaIR.getCaptures().size();
                        int totalArgs = captureCount + ci.getArgs().size();
                        // canBypass: safe because we're explicitly passing
                        // captures as positional args — the inner root
                        // receives (captures..., params...) as expected.
                        boolean canBypass = lambdaTarget instanceof com.oracle.truffle.api.RootCallTarget rctL
                                && rctL.getRootNode() instanceof TrampolineRootNode trampL
                                && !trampL.hasTailCalls();
                        if (totalArgs <= 3) {
                            // Emit CallDirect1/2/3 with captures prepended
                            switch (totalArgs) {
                                case 1 -> {
                                    b.beginCallDirect1(lambdaTarget, canBypass);
                                    if (captureCount > 0)
                                        emitCapture(lambdaIR.getCaptures().get(0), b, argCount, localMap);
                                    else
                                        emitNode(ci.getArgs().get(0), b, argCount, localMap);
                                    b.endCallDirect1();
                                }
                                case 2 -> {
                                    b.beginCallDirect2(lambdaTarget, canBypass);
                                    for (var cap : lambdaIR.getCaptures()) {
                                        emitCapture(cap, b, argCount, localMap);
                                    }
                                    for (NodeIR arg : ci.getArgs()) {
                                        emitNode(arg, b, argCount, localMap);
                                    }
                                    b.endCallDirect2();
                                }
                                case 3 -> {
                                    b.beginCallDirect3(lambdaTarget, canBypass);
                                    for (var cap : lambdaIR.getCaptures()) {
                                        emitCapture(cap, b, argCount, localMap);
                                    }
                                    for (NodeIR arg : ci.getArgs()) {
                                        emitNode(arg, b, argCount, localMap);
                                    }
                                    b.endCallDirect3();
                                }
                            }
                        } else {
                            b.beginCallDirectN(lambdaTarget);
                            for (var cap : lambdaIR.getCaptures()) {
                                emitCapture(cap, b, argCount, localMap);
                            }
                            for (NodeIR arg : ci.getArgs()) {
                                emitNode(arg, b, argCount, localMap);
                            }
                            b.endCallDirectN();
                        }
                        return;
                    }
                }
            }
            // ── Captured lambda devirtualization ──
            // When the call target is a ReadCapture whose capture index
            // maps to a known let-bound lambda (pre-analyzed), emit
            // CallDirect with ReadClosureValue ops to extract the
            // captured lambda's own closure values.  Mirrors the local
            // devirtualization above but sources captures from the
            // MezzeFunction's closureValues array instead of the frame.
            if (!ci.isTailCall() && ci.getFunction() instanceof ReadCaptureIR readCap) {
                var capMap = capturedLambdaDevirt.get(currentFunctionHash);
                if (capMap != null) {
                    CapturedLambdaBinding binding = capMap.get(readCap.getIndex());
                    if (binding != null) {
                        CallTarget lambdaTarget = resolveCallTarget(binding.lambdaHash);
                        if (lambdaTarget != null) {
                            int lambdaCapCount = binding.lambdaCaptureCount;
                            int totalArgs = lambdaCapCount + ci.getArgs().size();
                            // canBypass: resolveScalarTarget unwraps the
                            // trampoline at specialization time.
                            boolean canBypass = lambdaTarget instanceof com.oracle.truffle.api.RootCallTarget rctL
                                    && rctL.getRootNode() instanceof TrampolineRootNode trampL
                                    && !trampL.hasTailCalls();
                            if (totalArgs <= 3) {
                                switch (totalArgs) {
                                    case 1 -> {
                                        b.beginCallDirect1(lambdaTarget, canBypass);
                                        if (lambdaCapCount > 0) {
                                            b.beginReadClosureValue(0);
                                            b.emitLoadArgument(readCap.getIndex());
                                            b.endReadClosureValue();
                                        } else {
                                            emitNode(ci.getArgs().get(0), b, argCount, localMap);
                                        }
                                        b.endCallDirect1();
                                    }
                                    case 2 -> {
                                        b.beginCallDirect2(lambdaTarget, canBypass);
                                        for (int i = 0; i < lambdaCapCount; i++) {
                                            b.beginReadClosureValue(i);
                                            b.emitLoadArgument(readCap.getIndex());
                                            b.endReadClosureValue();
                                        }
                                        for (NodeIR arg : ci.getArgs()) {
                                            emitNode(arg, b, argCount, localMap);
                                        }
                                        b.endCallDirect2();
                                    }
                                    case 3 -> {
                                        b.beginCallDirect3(lambdaTarget, canBypass);
                                        for (int i = 0; i < lambdaCapCount; i++) {
                                            b.beginReadClosureValue(i);
                                            b.emitLoadArgument(readCap.getIndex());
                                            b.endReadClosureValue();
                                        }
                                        for (NodeIR arg : ci.getArgs()) {
                                            emitNode(arg, b, argCount, localMap);
                                        }
                                        b.endCallDirect3();
                                    }
                                }
                                return;
                            } else {
                                b.beginCallDirectN(lambdaTarget);
                                for (int i = 0; i < lambdaCapCount; i++) {
                                    b.beginReadClosureValue(i);
                                    b.emitLoadArgument(readCap.getIndex());
                                    b.endReadClosureValue();
                                }
                                for (NodeIR arg : ci.getArgs()) {
                                    emitNode(arg, b, argCount, localMap);
                                }
                                b.endCallDirectN();
                                return;
                            }
                        }
                    }
                }
            }
            // Scalar-ABI indirect call. When the call has exactly one arg
            // and is not a tail call, emit CallIndirectScalar1 — passes the
            // arg value directly, bypassing MakeRecord allocation and
            // trampoline normalization. Falls back to the generic
            // CallIndirect(MakeRecord(...)) path for multi-arg or tail calls.
            if (!ci.isTailCall() && ci.getArgs().size() == 1) {
                String fieldName = ci.getArgFieldNames().get(0);
                b.beginCallIndirectScalar1(fieldName);
                emitNode(ci.getFunction(), b, argCount, localMap);
                emitNode(ci.getArgs().get(0), b, argCount, localMap);
                b.endCallIndirectScalar1();
                return;
            }
            if (!ci.isTailCall() && ci.getArgs().size() == 2) {
                String[] fieldNames2 = ci.getArgFieldNames().toArray(new String[0]);
                b.beginCallIndirectScalar2(fieldNames2);
                emitNode(ci.getFunction(), b, argCount, localMap);
                emitNode(ci.getArgs().get(0), b, argCount, localMap);
                emitNode(ci.getArgs().get(1), b, argCount, localMap);
                b.endCallIndirectScalar2();
                return;
            }
            String[] fieldNames = ci.getArgFieldNames().toArray(new String[0]);
            if (ci.isTailCall()) {
                b.beginTailCallIndirect();
                emitNode(ci.getFunction(), b, argCount, localMap);
                b.beginMakeRecord(fieldNames);
                for (NodeIR arg : ci.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endMakeRecord();
                b.endTailCallIndirect();
            } else {
                b.beginCallIndirect();
                emitNode(ci.getFunction(), b, argCount, localMap);
                b.beginMakeRecord(fieldNames);
                for (NodeIR arg : ci.getArgs()) {
                    emitNode(arg, b, argCount, localMap);
                }
                b.endMakeRecord();
                b.endCallIndirect();
            }
            return;
        }
        if (node instanceof CallLocalIR cl) {
            // Sugar for CallIndirect(ReadLocal(slot), arg). Slot layout
            // is the same as ReadLocalIR — argCount split point.
            if (cl.isTailCall()) {
                b.beginTailCallIndirect();
                int slot = cl.getSlot();
                if (slot < argCount) {
                    b.emitLoadArgument(slot);
                } else {
                    b.emitLoadLocal(localMap[slot - argCount]);
                }
                emitNode(cl.getArg(), b, argCount, localMap);
                b.endTailCallIndirect();
            } else {
                b.beginCallIndirect();
                int slot = cl.getSlot();
                if (slot < argCount) {
                    b.emitLoadArgument(slot);
                } else {
                    b.emitLoadLocal(localMap[slot - argCount]);
                }
                emitNode(cl.getArg(), b, argCount, localMap);
                b.endCallIndirect();
            }
            return;
        }
        if (node instanceof MakeLambdaIR ml) {
            // #391 Step 4b Q1 — count closureless vs total MakeLambda sites.
            MAKELAMBDA_TOTAL.incrementAndGet();
            if (ml.getCaptures().isEmpty()) MAKELAMBDA_CLOSURELESS.incrementAndGet();
            // #514: mirror the CallDirectIR emit fix — treat an unattached
            // trampoline the same as a missing callee, EXCEPT when it was
            // locally pre-registered (self-recursion): those attach before
            // compile() returns. A MakeLambda that bakes a foreign
            // unattached target would produce a MezzeFunction whose
            // eventual invoke path routes to TrampolineRootNode.execute
            // before attachInner completes (SVM AOT).
            boolean localTargetMl = compiledCallTargets.containsKey(ml.getFunctionHash());
            CallTarget target = resolveCallTarget(ml.getFunctionHash());
            boolean needSwapMl = target == null
                    || (!localTargetMl && isUnattachedTrampoline(target));
            if (needSwapMl && language != null) {
                CallTarget stub = language.getOrMintUserStub(ml.getFunctionHash(), "lambda");
                if (stub != null) {
                    target = stub;
                    compiledCallTargets.put(ml.getFunctionHash(), stub);
                }
            }
            if (target == null) {
                throw new IllegalStateException(
                    "MakeLambdaIR references unknown target hash "
                    + ml.getFunctionHash().getHex() + " — callee must be compiled first");
            }
            // #374 — thread paramNames from the callee's FunctionIR so
            // MezzeFunction knows its own param list. Without this, partial
            // application (`f {a=1}` returning a curried fn) silently
            // corrupts under BDSL_ENTRY: MezzeFunction.parameterNames stays
            // EMPTY, hasAllParameters trivially true, target called with
            // incomplete args → null slots. Falls back to empty on lookup
            // miss (rare — the FunctionIR was registered by the pipeline
            // before compile).
            String[] paramNames = new String[0];
            if (language != null) {
                var calleeIR = language.lookupFunctionIR(ml.getFunctionHash());
                if (calleeIR != null) {
                    paramNames = calleeIR.getParamNames().toArray(new String[0]);
                    // A sorted container's comparator that IS Int's natural comparison compares natively
                    // (ElementComparator.NaturalInt) — registered by the target this lambda carries.
                    if (ml.getCaptures().isEmpty()
                            && com.mezze.language.truffleir.NaturalIntOrder.isIntCompare(calleeIR)) {
                        com.mezze.interpreter.nodes.builtin.collections.ElementComparator.noteNaturalIntOrder(target);
                    }
                }
            }
            b.beginMakeLambda(target, "lambda", paramNames);
            for (var cap : ml.getCaptures()) {
                int slot = cap.getSlot();
                if (slot < argCount) {
                    // Self-tail-loop remapping: when a captured slot is a
                    // param (>= captureCount), read from the loop-local
                    // copy instead of the original argument. Without this,
                    // closures created inside a self-tail-loop always
                    // capture the INITIAL param value from the first
                    // iteration, not the current iteration's value.
                    if (inSelfTailLoop && slot >= selfTailCaptureCount) {
                        b.emitLoadLocal(selfTailParamLocals[slot - selfTailCaptureCount]);
                    } else {
                        b.emitLoadArgument(slot);
                    }
                } else {
                    // Use LoadLocalOrNull — a null-tolerant read that
                    // returns null on an Illegal (unwritten) slot,
                    // matching AST's frame.getValue semantics. Needed
                    // for recursive-let captures (`let f = {n} -> ... f
                    // {n=n-1}`) where the outer let's slot may not be
                    // written yet at MakeLambda-execute time. Emitted
                    // uniformly for all local captures because BDSL
                    // can't statically distinguish "written by now" from
                    // "possibly unwritten" — the two cost the same at
                    // runtime and the null-tolerant read is safe either
                    // way (recursive-let re-emits a fresh MakeLambda at
                    // the call site rather than reading the captured
                    // slot; see TypedASTCompiler.compileVar).
                    b.emitLoadLocalOrNull(localMap[slot - argCount]);
                }
            }
            b.endMakeLambda();
            return;
        }
        if (node instanceof CallNativeIR cn) {
            // #446 Phase 5c — CallNativeIR("__native_seq_sum", …) is
            // rewritten to FusedChainIR(<xs>, [], SinkIR.Sum) by the
            // canonicalizer above and handled by emitCanonicalIterChain,
            // which routes to BuiltinSumLongSeq / BuiltinSumRangeLong.
            // The old tryEmitBuiltinSeqReducer path was removed here.

            // Record-ABI: single record arg on the stack; dispatch via
            // NativeDispatch.HANDLERS by name. Slower than the scalar
            // path (still allocs a MezzeRecord in the caller) but routes
            // the surrounding function through BDSL.
            if (!cn.isScalarABI()) {
                // ── Fast paths: bypass record alloc for known record-ABI natives ──
                // Emit inline BDSL operations directly, skipping MakeRecord
                // allocation and NativeDispatch HashMap lookup.
                String recName = cn.getName();
                // ── GENERIC record-ABI collapse ──────────────────────────────
                // Any native whose signature declares an inlineOp and exactly
                // two params becomes that inline op, with the operands read out
                // of the record by DECLARED PARAMETER NAME. This replaces
                // writing a hand-rolled fast path per native (the
                // `__native_string_concat` arm below is one such) and covers
                // every arithmetic and comparison native at once.
                //
                // WHY IT IS NEEDED AT ALL: a record is Mezze's SYNTAX, for the
                // typechecker, and should be gone by emission. It is not,
                // because the compile-time collapse cannot run — under
                // `mez build` the NativeSignatures registry is EMPTY (the
                // interpreter module is `compileOnly` in the CLI), so
                // `__native_int_add { l = acc, r = n }` reaches us intact with
                // inlineOp=null. HERE the registry IS loaded, so here it can be
                // undone.
                //
                // MEASURED on a 20M-iteration numeric tail loop: 12 ns/iter
                // with the record, 0.2 ns/iter without it, and allocation drops
                // from ~100 bytes/iteration to nothing (young-GC count flat from
                // 20M to 40M iterations instead of 46 then 92).
                //
                // ORDER IS PRESERVED, not assumed: an InlineBinaryOp evaluates
                // left then right, while the record evaluates its fields in the
                // order they are WRITTEN. Those can differ, and an operand can
                // be a call, so this takes the path only when the written field
                // order already matches the signature's parameter order.
                if (cn.getArg() instanceof MakeRecordIR genMr) {
                    var genSig = NativeSignatures.INSTANCE.signatureOf(recName);
                    java.util.List<NodeIR> genOps =
                            (genSig == null) ? null : fltlRecordOperands(cn, genSig);
                    if (genOps != null && fltlRecordFieldsInSigOrder(genMr, genSig)) {
                        emitNode(new InlineBinaryOpIR(
                                genSig.getInlineOp(),
                                genOps.get(0), genOps.get(1), cn.getSrc()),
                                b, argCount, localMap);
                        return;
                    }
                }
                if (cn.getArg() instanceof MakeRecordIR mr) {
                    // str::concat { l, r } → DirectAdd (addStrings specialization)
                    if ("__native_string_concat".equals(recName) && mr.getFields().size() == 2) {
                        NodeIR lNode = null, rNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("l".equals(fld.getName())) lNode = fld.getValue();
                            else if ("r".equals(fld.getName())) rNode = fld.getValue();
                        }
                        if (lNode != null && rNode != null) {
                            b.beginDirectAdd();
                            emitNode(lNode, b, argCount, localMap);
                            emitNode(rNode, b, argCount, localMap);
                            b.endDirectAdd();
                            return;
                        }
                    }
                    // {int,float,nat}::to_str { n } → InlineScalarInspect
                    if (("__native_int_to_str".equals(recName)
                            || "__native_float_to_str".equals(recName)
                            || "__native_nat_to_str".equals(recName))
                            && mr.getFields().size() == 1) {
                        NodeIR nNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("n".equals(fld.getName())) nNode = fld.getValue();
                        }
                        if (nNode != null) {
                            b.beginInlineScalarInspect(false);
                            emitNode(nNode, b, argCount, localMap);
                            b.endInlineScalarInspect();
                            return;
                        }
                    }
                    // bool::to_str { b } → InlineScalarInspect (doBool → "True"/"False")
                    if ("__native_bool_to_str".equals(recName) && mr.getFields().size() == 1) {
                        NodeIR bNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("b".equals(fld.getName())) bNode = fld.getValue();
                        }
                        if (bNode != null) {
                            b.beginInlineScalarInspect(false);
                            emitNode(bNode, b, argCount, localMap);
                            b.endInlineScalarInspect();
                            return;
                        }
                    }
                    // str::contains { s, substring } → InlineStringPredicate(CONTAINS)
                    if ("__native_string_contains".equals(recName) && mr.getFields().size() == 2) {
                        NodeIR sNode = null, subNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) sNode = fld.getValue();
                            else if ("substring".equals(fld.getName())) subNode = fld.getValue();
                        }
                        if (sNode != null && subNode != null) {
                            b.beginInlineStringPredicate(MezzeBytecodeRootNode.InlineStringPredicate.CONTAINS);
                            emitNode(sNode, b, argCount, localMap);
                            emitNode(subNode, b, argCount, localMap);
                            b.endInlineStringPredicate();
                            return;
                        }
                    }
                    // str::starts_with { s, prefix } → InlineStringPredicate(STARTS_WITH)
                    if ("__native_string_starts_with".equals(recName) && mr.getFields().size() == 2) {
                        NodeIR sNode = null, prefixNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) sNode = fld.getValue();
                            else if ("prefix".equals(fld.getName())) prefixNode = fld.getValue();
                        }
                        if (sNode != null && prefixNode != null) {
                            b.beginInlineStringPredicate(MezzeBytecodeRootNode.InlineStringPredicate.STARTS_WITH);
                            emitNode(sNode, b, argCount, localMap);
                            emitNode(prefixNode, b, argCount, localMap);
                            b.endInlineStringPredicate();
                            return;
                        }
                    }
                    // str::ends_with { s, suffix } → InlineStringPredicate(ENDS_WITH)
                    if ("__native_string_ends_with".equals(recName) && mr.getFields().size() == 2) {
                        NodeIR sNode = null, suffixNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) sNode = fld.getValue();
                            else if ("suffix".equals(fld.getName())) suffixNode = fld.getValue();
                        }
                        if (sNode != null && suffixNode != null) {
                            b.beginInlineStringPredicate(MezzeBytecodeRootNode.InlineStringPredicate.ENDS_WITH);
                            emitNode(sNode, b, argCount, localMap);
                            emitNode(suffixNode, b, argCount, localMap);
                            b.endInlineStringPredicate();
                            return;
                        }
                    }
                    // map::insert { m, k, v } → InlineMapInsert
                    if (mr.getFields().size() == 3 && "__native_map_insert".equals(recName)) {
                        NodeIR iM = null, iK = null, iV = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("m".equals(fld.getName())) iM = fld.getValue();
                            else if ("k".equals(fld.getName())) iK = fld.getValue();
                            else if ("v".equals(fld.getName())) iV = fld.getValue();
                        }
                        if (iM != null && iK != null && iV != null) {
                            b.beginInlineMapInsert();
                            emitNode(iM, b, argCount, localMap);
                            emitNode(iK, b, argCount, localMap);
                            emitNode(iV, b, argCount, localMap);
                            b.endInlineMapInsert();
                            return;
                        }
                    }
                    // set::insert { s, x } → InlineSetInsert
                    if (mr.getFields().size() == 2 && "__native_set_insert".equals(recName)) {
                        NodeIR siS = null, siX = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) siS = fld.getValue();
                            else if ("x".equals(fld.getName())) siX = fld.getValue();
                        }
                        if (siS != null && siX != null) {
                            b.beginInlineSetInsert();
                            emitNode(siS, b, argCount, localMap);
                            emitNode(siX, b, argCount, localMap);
                            b.endInlineSetInsert();
                            return;
                        }
                    }
                    // map::get { m, k } → InlineMapGet
                    if (mr.getFields().size() == 2 && "__native_map_get".equals(recName)) {
                        NodeIR gContNode = null, gKeyNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("m".equals(fld.getName())) gContNode = fld.getValue();
                            else if ("k".equals(fld.getName())) gKeyNode = fld.getValue();
                        }
                        if (gContNode != null && gKeyNode != null) {
                            b.beginInlineMapGet();
                            emitNode(gContNode, b, argCount, localMap);
                            emitNode(gKeyNode, b, argCount, localMap);
                            b.endInlineMapGet();
                            return;
                        }
                    }
                    // map::contains_key { m, k } / set::contains { s, x }
                    // → InlineMapContainsKey. Same reason as InlineMapSize:
                    // the generic native dispatch in front is the cost.
                    if (mr.getFields().size() == 2
                            && ("__native_map_contains_key".equals(recName)
                                || "__native_set_contains".equals(recName))) {
                        boolean isMapCk = "__native_map_contains_key".equals(recName);
                        String ckContName = isMapCk ? "m" : "s";
                        String ckKeyName = isMapCk ? "k" : "x";
                        NodeIR ckContNode = null, ckKeyNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if (ckContName.equals(fld.getName())) ckContNode = fld.getValue();
                            else if (ckKeyName.equals(fld.getName())) ckKeyNode = fld.getValue();
                        }
                        if (ckContNode != null && ckKeyNode != null) {
                            b.beginInlineMapContainsKey();
                            emitNode(ckContNode, b, argCount, localMap);
                            emitNode(ckKeyNode, b, argCount, localMap);
                            b.endInlineMapContainsKey();
                            return;
                        }
                    }
                    // ── Single-field CONTAINER size, whatever the field is called ──
                    // Every one of these answers `size` out of a stored count,
                    // and they declare SIX different parameter names between
                    // them — m, s, xs, d, b — which is why this used to be
                    // three separate scans, one per name, and why seq, list and
                    // bytes were in none of them.
                    if (mr.getFields().size() == 1
                            && INLINE_IS_EMPTY_NATIVES.contains(recName)
                            && inlineAllowed(recName)) {
                        NodeIR eNode = mr.getFields().get(0).getValue();
                        if (eNode != null) {
                            recordFusedEmit("inline-is-empty:" + recName);
                            b.beginInlineContainerIsEmpty();
                            emitNode(eNode, b, argCount, localMap);
                            b.endInlineContainerIsEmpty();
                            return;
                        }
                    }
                    // polyglot::read_array → InlineForeignReadArray, aimed at the
                    // 5.5x fine-vs-bulk array trap: the ~27 ns boundary hop a cached
                    // op skips is paid once per ELEMENT on that path.
                    if (mr.getFields().size() == 2
                            && "__native_polyglot_read_array".equals(recName)) {
                        NodeIR raOn = null, raIdx = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) raOn = fld.getValue();
                            else if ("index".equals(fld.getName())) raIdx = fld.getValue();
                        }
                        if (raOn != null && raIdx != null) {
                            recordFusedEmit("inline-foreign-read-array:" + recName);
                            b.beginInlineForeignReadArray();
                            emitNode(raOn, b, argCount, localMap);
                            emitNode(raIdx, b, argCount, localMap);
                            b.endInlineForeignReadArray();
                            return;
                        }
                    }
                    // polyglot::as_int → InlineForeignAsLong. The read row is TWO
                    // crossings (`get{}.int{}`), so caching read_member alone left
                    // half of it on the old path.
                    if (mr.getFields().size() == 1
                            && "__native_polyglot_as_long".equals(recName)) {
                        NodeIR alOn = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) alOn = fld.getValue();
                        }
                        if (alOn != null) {
                            recordFusedEmit("inline-foreign-as-long:" + recName);
                            b.beginInlineForeignAsLong();
                            emitNode(alOn, b, argCount, localMap);
                            b.endInlineForeignAsLong();
                            return;
                        }
                    }
                    // polyglot::execute → InlineForeignExecute (`val`, `args`, by NAME).
                    if (mr.getFields().size() == 2
                            && "__native_polyglot_execute".equals(recName)) {
                        NodeIR exOn = null, exArgs = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) exOn = fld.getValue();
                            else if ("args".equals(fld.getName())) exArgs = fld.getValue();
                        }
                        // A LITERAL argument list with no spread: its elements become the
                        // operation's own operands, so no Mezze sequence is built just to
                        // be copied into the array the guest call takes.
                        if (exOn != null && exArgs instanceof MakeSeqIR lit && literalSeqOnly(lit)) {
                            recordFusedEmit("inline-foreign-execute-args:" + recName);
                            b.beginInlineForeignExecuteArgs();
                            emitNode(exOn, b, argCount, localMap);
                            for (SeqElementIR el : lit.getElements()) {
                                emitNode(((SeqElementIR.Regular) el).getNode(), b, argCount, localMap);
                            }
                            b.endInlineForeignExecuteArgs();
                            return;
                        }
                        // A literal PREFIX joined to a sequence — `seq::concat { xs = [o, name],
                        // ys = rest }`, which is how a provider forwards a method call (a seq
                        // literal cannot END in a spread). The sequence is the first operand
                        // after the receiver, the prefix the variadic ones.
                        NodeIR[] joined = exOn == null ? null : literalPrefixConcat(exArgs);
                        if (joined != null) {
                            MakeSeqIR prefix = (MakeSeqIR) joined[0];
                            recordFusedEmit("inline-foreign-execute-spread:" + recName);
                            b.beginInlineForeignExecuteSpread();
                            emitNode(exOn, b, argCount, localMap);
                            emitNode(joined[1], b, argCount, localMap);
                            for (SeqElementIR el : prefix.getElements()) {
                                emitNode(((SeqElementIR.Regular) el).getNode(), b, argCount, localMap);
                            }
                            b.endInlineForeignExecuteSpread();
                            return;
                        }
                        if (exOn != null && exArgs != null) {
                            recordFusedEmit("inline-foreign-execute:" + recName);
                            b.beginInlineForeignExecute();
                            emitNode(exOn, b, argCount, localMap);
                            emitNode(exArgs, b, argCount, localMap);
                            b.endInlineForeignExecute();
                            return;
                        }
                    }
                    // polyglot::box_str → InlineForeignBoxStr (`val`, `lang`, by NAME): no
                    // guest message, so no boundary and no argument record.
                    if (mr.getFields().size() == 2
                            && "__native_polyglot_box_str".equals(recName)) {
                        NodeIR bsVal = null, bsLang = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) bsVal = fld.getValue();
                            else if ("lang".equals(fld.getName())) bsLang = fld.getValue();
                        }
                        if (bsVal != null && bsLang != null) {
                            recordFusedEmit("inline-foreign-box-str:" + recName);
                            b.beginInlineForeignBoxStr();
                            emitNode(bsVal, b, argCount, localMap);
                            emitNode(bsLang, b, argCount, localMap);
                            b.endInlineForeignBoxStr();
                            return;
                        }
                    }
                    // polyglot::eval_helper → InlineForeignEvalHelper (`val`, `source`, by NAME):
                    // the helper is remembered at the call site instead of looked up by
                    // its source string on every call.
                    if (mr.getFields().size() == 2
                            && "__native_polyglot_eval_helper".equals(recName)) {
                        NodeIR ehOn = null, ehSrc = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) ehOn = fld.getValue();
                            else if ("source".equals(fld.getName())) ehSrc = fld.getValue();
                        }
                        if (ehOn != null && ehSrc != null) {
                            recordFusedEmit("inline-foreign-eval-helper:" + recName);
                            b.beginInlineForeignEvalHelper();
                            emitNode(ehOn, b, argCount, localMap);
                            emitNode(ehSrc, b, argCount, localMap);
                            b.endInlineForeignEvalHelper();
                            return;
                        }
                    }
                    // polyglot::check → InlineForeignCheck. One field, `val`, matched by
                    // NAME like the others (core.mz forwards `{ on }` as `{ val = … }`,
                    // so position is not the contract).
                    if (mr.getFields().size() == 1
                            && "__native_polyglot_check".equals(recName)
                            && "val".equals(mr.getFields().get(0).getName())) {
                        recordFusedEmit("inline-foreign-check:" + recName);
                        b.beginInlineForeignCheck();
                        emitNode(mr.getFields().get(0).getValue(), b, argCount, localMap);
                        b.endInlineForeignCheck();
                        return;
                    }
                    // polyglot::invoke_member → InlineForeignInvokeMember. Same
                    // reasoning as the read below, and the bigger prize: invoke is
                    // 516 ns against Java's 20.1 because an UNCACHED library also
                    // cannot cache Truffle's host overload selection. Fields are
                    // `val`, `name`, `args` — matched by NAME for the same reason.
                    if (mr.getFields().size() == 3
                            && "__native_polyglot_invoke_member".equals(recName)) {
                        NodeIR ivOn = null, ivName = null, ivArgs = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) ivOn = fld.getValue();
                            else if ("name".equals(fld.getName())) ivName = fld.getValue();
                            else if ("args".equals(fld.getName())) ivArgs = fld.getValue();
                        }
                        if (ivOn != null && ivName != null && ivArgs != null) {
                            recordFusedEmit("inline-foreign-invoke:" + recName);
                            b.beginInlineForeignInvokeMember();
                            emitNode(ivOn, b, argCount, localMap);
                            emitNode(ivName, b, argCount, localMap);
                            emitNode(ivArgs, b, argCount, localMap);
                            b.endInlineForeignInvokeMember();
                            return;
                        }
                    }
                    // polyglot::read_member → InlineForeignReadMember, which does
                    // the read with a CACHED InteropLibrary. Measured 2026-12-16: a
                    // member read is 174 ns against 14.4 for Java driving the same
                    // Truffle protocol, and uncached library dispatch is the largest
                    // block in the profile. Gated on the FIELD NAMES, not just the
                    // count, because the operation takes (receiver, name) positionally
                    // and a record whose fields arrived in the other order would read
                    // the name as the receiver.
                    //
                    // THE FIELD IS `val`, NOT `on`. core.mz's ability op is
                    // `read_member: { on, name }` but its impl forwards
                    // `__native_polyglot_read_member { val = on, name = name }`, and
                    // `PolyglotNatives.asForeign` reads `val`. Matching on "on" made
                    // this arm silently never fire — which is the right failure for a
                    // name mismatch, and the reason to gate on names at all.
                    if (mr.getFields().size() == 2
                            && "__native_polyglot_read_member".equals(recName)) {
                        NodeIR onNode = null;
                        NodeIR nameNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("val".equals(fld.getName())) onNode = fld.getValue();
                            else if ("name".equals(fld.getName())) nameNode = fld.getValue();
                        }
                        if (onNode != null && nameNode != null) {
                            recordFusedEmit("inline-foreign-read:" + recName);
                            b.beginInlineForeignReadMember();
                            emitNode(onNode, b, argCount, localMap);
                            emitNode(nameNode, b, argCount, localMap);
                            b.endInlineForeignReadMember();
                            return;
                        }
                    }
                    if (mr.getFields().size() == 1
                            && INLINE_SIZE_NATIVES.contains(recName)
                            && inlineAllowed(recName)) {
                        NodeIR mNode = mr.getFields().get(0).getValue();
                        if (mNode != null) {
                            recordFusedEmit("inline-size:" + recName);
                            b.beginInlineMapSize();
                            emitNode(mNode, b, argCount, localMap);
                            b.endInlineMapSize();
                            return;
                        }
                    }
                    // buffer::clear { buf } and buffer::write_byte { buf, b } —
                    // the MUTATING buffer operations, off the same measurement
                    // that moved size and is_empty by 16.7x and 19.6x.
                    if (mr.getFields().size() == 1
                            && "__native_buffer_clear".equals(recName)
                            && inlineAllowed(recName)) {
                        NodeIR bufNode = mr.getFields().get(0).getValue();
                        if (bufNode != null) {
                            recordFusedEmit("inline-buffer-clear:" + recName);
                            b.beginInlineBufferClear();
                            emitNode(bufNode, b, argCount, localMap);
                            b.endInlineBufferClear();
                            return;
                        }
                    }
                    if (mr.getFields().size() == 2
                            && "__native_buffer_write_byte".equals(recName)
                            && inlineAllowed(recName)) {
                        NodeIR wBuf = null, wByte = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("buf".equals(fld.getName())) wBuf = fld.getValue();
                            else if ("b".equals(fld.getName())) wByte = fld.getValue();
                        }
                        if (wBuf != null && wByte != null) {
                            recordFusedEmit("inline-buffer-write-byte:" + recName);
                            b.beginInlineBufferWriteByte();
                            emitNode(wBuf, b, argCount, localMap);
                            emitNode(wByte, b, argCount, localMap);
                            b.endInlineBufferWriteByte();
                            return;
                        }
                    }
                    // sorted_map key_at / value_at { m, i } — the probes of the
                    // guest-side ordered binary search, which makes ~log2(n) of
                    // them per lookup.
                    if (mr.getFields().size() == 2
                            && ("__native_sorted_map_key_at".equals(recName)
                                || "__native_sorted_map_value_at".equals(recName))) {
                        NodeIR atM = null, atI = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("m".equals(fld.getName())) atM = fld.getValue();
                            else if ("i".equals(fld.getName())) atI = fld.getValue();
                        }
                        if (atM != null && atI != null) {
                            boolean wantKey = "__native_sorted_map_key_at".equals(recName);
                            if (wantKey) b.beginInlineSortedKeyAt(); else b.beginInlineSortedValueAt();
                            emitNode(atM, b, argCount, localMap);
                            emitNode(atI, b, argCount, localMap);
                            if (wantKey) b.endInlineSortedKeyAt(); else b.endInlineSortedValueAt();
                            return;
                        }
                    }
                    // sorted_set element_at { s, i } — the Set search's probe.
                    if (mr.getFields().size() == 2
                            && "__native_sorted_set_element_at".equals(recName)) {
                        NodeIR eS = null, eI = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) eS = fld.getValue();
                            else if ("i".equals(fld.getName())) eI = fld.getValue();
                        }
                        if (eS != null && eI != null) {
                            b.beginInlineSortedElementAt();
                            emitNode(eS, b, argCount, localMap);
                            emitNode(eI, b, argCount, localMap);
                            b.endInlineSortedElementAt();
                            return;
                        }
                    }
                    // ── Single-field { d } Deque natives ──
                    // `deque::size` is not here any more: it rides the
                    // container-size set above, with the other seven.
                    if (mr.getFields().size() == 1
                            && "__native_deque_first".equals(recName)) {
                        NodeIR dNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("d".equals(fld.getName())) dNode = fld.getValue();
                        }
                        if (dNode != null) {
                            b.beginInlineDequeFirst();
                            emitNode(dNode, b, argCount, localMap);
                            b.endInlineDequeFirst();
                            return;
                        }
                    }
                    // ── Single-field { s } string natives ──
                    if (mr.getFields().size() == 1) {
                        NodeIR sNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("s".equals(fld.getName())) sNode = fld.getValue();
                        }
                        if (sNode != null) {
                            // str::size { s } → InlineStringSize (PE-transparent, no boundary)
                            if ("__native_string_size".equals(recName)) {
                                b.beginInlineStringSize();
                                emitNode(sNode, b, argCount, localMap);
                                b.endInlineStringSize();
                                return;
                            }
                            // str::trim/to_upper/to_lower/reverse/trim_start/trim_end → InlineStringUnary
                            int unaryOp = -1;
                            if ("__native_string_trim".equals(recName))            unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM;
                            else if ("__native_string_to_upper".equals(recName))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TO_UPPER;
                            else if ("__native_string_to_lower".equals(recName))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TO_LOWER;
                            else if ("__native_string_reverse".equals(recName))    unaryOp = MezzeBytecodeRootNode.InlineStringUnary.REVERSE;
                            else if ("__native_string_trim_start".equals(recName)) unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM_START;
                            else if ("__native_string_trim_end".equals(recName))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM_END;
                            if (unaryOp >= 0) {
                                b.beginInlineStringUnary(unaryOp);
                                emitNode(sNode, b, argCount, localMap);
                                b.endInlineStringUnary();
                                return;
                            }
                        }
                    }
                    // ── #84: Dynamic iter sink bypasses ──
                    // Replace @TruffleBoundary IterNatives.fold/forEach/sum with
                    // BDSL operations whose fold body is JIT-visible.
                    if ("__native_iter_fold".equals(recName) && mr.getFields().size() == 3) {
                        NodeIR itNode = null, initNode = null, fNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("it".equals(fld.getName())) itNode = fld.getValue();
                            else if ("init".equals(fld.getName())) initNode = fld.getValue();
                            else if ("f".equals(fld.getName())) fNode = fld.getValue();
                        }
                        if (itNode != null && initNode != null && fNode != null) {
                            b.beginIterFoldDynamic();
                            emitNode(itNode, b, argCount, localMap);
                            emitNode(initNode, b, argCount, localMap);
                            emitNode(fNode, b, argCount, localMap);
                            b.endIterFoldDynamic();
                            return;
                        }
                    }
                    if ("__native_iter_for_each".equals(recName) && mr.getFields().size() == 2) {
                        NodeIR itNode = null, fNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("it".equals(fld.getName())) itNode = fld.getValue();
                            else if ("f".equals(fld.getName())) fNode = fld.getValue();
                        }
                        if (itNode != null && fNode != null) {
                            b.beginIterForEachDynamic();
                            emitNode(itNode, b, argCount, localMap);
                            emitNode(fNode, b, argCount, localMap);
                            b.endIterForEachDynamic();
                            return;
                        }
                    }
                    if ("__native_iter_sum".equals(recName) && mr.getFields().size() == 1) {
                        NodeIR itNode = null;
                        for (FieldIR fld : mr.getFields()) {
                            if ("it".equals(fld.getName())) itNode = fld.getValue();
                        }
                        if (itNode != null) {
                            b.beginIterSumDynamic();
                            emitNode(itNode, b, argCount, localMap);
                            b.endIterSumDynamic();
                            return;
                        }
                    }
                }

                // CallNativeRecordWithNode removed — SVM blocklist can't
                // respect @TruffleBoundary on BDSL ops.  All handlers now
                // route through CallNativeRecord (#402).
                var plain = com.mezze.interpreter.nodes.builtin.NativeDispatch
                        .recordHandlerOf(recName);
                if (plain != null) {
                    if (NativeCallCensus.ON) NativeCallCensus.name(plain, "rec:" + recName);
                    b.beginCallNativeRecord(plain);
                    emitNode(cn.getArg(), b, argCount, localMap);
                    b.endCallNativeRecord();
                    return;
                }
                throw new IllegalStateException(
                    "CallNativeIR:record-ABI references unregistered native '"
                    + recName + "' — supports() should have rejected this");
            }
            // ── BDSL inline bypasses for scalar-ABI ──
            // These mirror the record-ABI bypasses above but work on
            // positional args.  They fire BEFORE the typed-handler
            // lookups because string natives (Object args) have no
            // typed handler and would fall through to CallNativeScalar
            // whose @TruffleBoundary makes every call PE-opaque.
            String name = cn.getName();
            int arity = cn.getArgs().size();
            if (arity == 1) {
                NodeIR arg0 = cn.getArgs().get(0);
                // str::size → InlineStringSize (PE-transparent)
                if ("__native_string_size".equals(name)) {
                    b.beginInlineStringSize();
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineStringSize();
                    return;
                }
                // map::size / set::size → InlineMapSize, same reasoning.
                if (INLINE_SIZE_NATIVES.contains(name) && inlineAllowed(name)) {
                    recordFusedEmit("inline-size:" + name);
                    b.beginInlineMapSize();
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineMapSize();
                    return;
                }
                if ("__native_buffer_clear".equals(name) && inlineAllowed(name)) {
                    recordFusedEmit("inline-buffer-clear:" + name);
                    b.beginInlineBufferClear();
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineBufferClear();
                    return;
                }
                if (INLINE_IS_EMPTY_NATIVES.contains(name) && inlineAllowed(name)) {
                    recordFusedEmit("inline-is-empty:" + name);
                    b.beginInlineContainerIsEmpty();
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineContainerIsEmpty();
                    return;
                }
                // deque::first → InlineDequeFirst
                if ("__native_deque_first".equals(name)) {
                    b.beginInlineDequeFirst();
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineDequeFirst();
                    return;
                }
                // {int,float,nat,bool}::to_str → InlineScalarInspect
                if ("__native_int_to_str".equals(name)
                        || "__native_float_to_str".equals(name)
                        || "__native_nat_to_str".equals(name)
                        || "__native_bool_to_str".equals(name)) {
                    b.beginInlineScalarInspect(false);
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineScalarInspect();
                    return;
                }
                // str::trim/to_upper/to_lower/reverse/trim_start/trim_end
                int unaryOp = -1;
                if ("__native_string_trim".equals(name))            unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM;
                else if ("__native_string_to_upper".equals(name))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TO_UPPER;
                else if ("__native_string_to_lower".equals(name))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TO_LOWER;
                else if ("__native_string_reverse".equals(name))    unaryOp = MezzeBytecodeRootNode.InlineStringUnary.REVERSE;
                else if ("__native_string_trim_start".equals(name)) unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM_START;
                else if ("__native_string_trim_end".equals(name))   unaryOp = MezzeBytecodeRootNode.InlineStringUnary.TRIM_END;
                if (unaryOp >= 0) {
                    b.beginInlineStringUnary(unaryOp);
                    emitNode(arg0, b, argCount, localMap);
                    b.endInlineStringUnary();
                    return;
                }
            } else if (arity == 2) {
                // buffer::write_byte, the two-argument peer of the clear above.
                if ("__native_buffer_write_byte".equals(name) && inlineAllowed(name)) {
                    recordFusedEmit("inline-buffer-write-byte:" + name);
                    b.beginInlineBufferWriteByte();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineBufferWriteByte();
                    return;
                }
                // str::concat → DirectAdd
                if ("__native_string_concat".equals(name)) {
                    b.beginDirectAdd();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endDirectAdd();
                    return;
                }
                // str::contains/starts_with/ends_with → InlineStringPredicate
                int predOp = -1;
                if ("__native_string_contains".equals(name))        predOp = MezzeBytecodeRootNode.InlineStringPredicate.CONTAINS;
                else if ("__native_string_starts_with".equals(name)) predOp = MezzeBytecodeRootNode.InlineStringPredicate.STARTS_WITH;
                else if ("__native_string_ends_with".equals(name))  predOp = MezzeBytecodeRootNode.InlineStringPredicate.ENDS_WITH;
                if (predOp >= 0) {
                    b.beginInlineStringPredicate(predOp);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineStringPredicate();
                    return;
                }
                // set::insert → InlineSetInsert
                if ("__native_set_insert".equals(name)) {
                    b.beginInlineSetInsert();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineSetInsert();
                    return;
                }
                // map::get → InlineMapGet
                if ("__native_map_get".equals(name)) {
                    b.beginInlineMapGet();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineMapGet();
                    return;
                }
                // sorted_set element_at → the inline probe
                if ("__native_sorted_set_element_at".equals(name)) {
                    b.beginInlineSortedElementAt();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineSortedElementAt();
                    return;
                }
                // sorted_map key_at / value_at → the inline probes
                if ("__native_sorted_map_key_at".equals(name)
                        || "__native_sorted_map_value_at".equals(name)) {
                    boolean wantKey = "__native_sorted_map_key_at".equals(name);
                    if (wantKey) b.beginInlineSortedKeyAt(); else b.beginInlineSortedValueAt();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    if (wantKey) b.endInlineSortedKeyAt(); else b.endInlineSortedValueAt();
                    return;
                }
                // map::contains_key / set::contains → InlineMapContainsKey
                if ("__native_map_contains_key".equals(name)
                        || "__native_set_contains".equals(name)) {
                    b.beginInlineMapContainsKey();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    b.endInlineMapContainsKey();
                    return;
                }
            } else if (arity == 3) {
                // map::insert → InlineMapInsert
                if ("__native_map_insert".equals(name)) {
                    b.beginInlineMapInsert();
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    emitNode(cn.getArgs().get(1), b, argCount, localMap);
                    emitNode(cn.getArgs().get(2), b, argCount, localMap);
                    b.endInlineMapInsert();
                    return;
                }
            }
            // Typed fast paths — bypass Object[] alloc + PositionalArgs
            // + NativeHandler indirection when the signature matches
            // one we registered typed via TypedNativeHandlers. Ordered
            // by argument count so we short-circuit early.
            if (arity == 0) {
                var typedZ = TypedNativeHandlers.lookupZ(name);
                if (typedZ != null) {
                    recordFusedEmit("typed-z:" + name);
                    b.emitCallNativeZ(typedZ);   // no child operands: BDSL emits it in one call
                    return;
                }
            }
            if (arity == 3) {
                // THREE longs in, one out (`LLLL` counts the result). This lookup used to
                // sit inside the `arity == 2` block below, where a three-argument native
                // can never arrive — so `CallNativeLLLL`, its interface, its registry
                // and its three registrations (seeded_random_int, int_clamp, nat_clamp)
                // were all dead, and those natives took the generic boxed
                // `CallNativeScalar` behind a boundary. Found 2026-12-18 in a bytecode
                // dump: `random_nat` (two args) showed CallNativeLLL, `random_int`
                // (three) CallNativeScalar, and a profile put 42% of a draw in it.
                var typedOLLB = TypedNativeHandlers.lookupOLLB(name);
                if (typedOLLB != null) {
                    b.beginCallNativeOLLB(typedOLLB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLLB();
                    return;
                }
                var typedOLOB = TypedNativeHandlers.lookupOLOB(name);
                if (typedOLOB != null) {
                    b.beginCallNativeOLOB(typedOLOB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLOB();
                    return;
                }
                var typedOOOO = TypedNativeHandlers.lookupOOOO(name);
                if (typedOOOO != null) {
                    b.beginCallNativeOOOO(typedOOOO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOOOO();
                    return;
                }
                var typedOLLO = TypedNativeHandlers.lookupOLLO(name);
                if (typedOLLO != null) {
                    b.beginCallNativeOLLO(typedOLLO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLLO();
                    return;
                }
                var typedOLOO = TypedNativeHandlers.lookupOLOO(name);
                if (typedOLOO != null) {
                    b.beginCallNativeOLOO(typedOLOO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLOO();
                    return;
                }
                var typedOOOB = TypedNativeHandlers.lookupOOOB(name);
                if (typedOOOB != null) {
                    b.beginCallNativeOOOB(typedOOOB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOOOB();
                    return;
                }
                var typedDDDD = TypedNativeHandlers.lookupDDDD(name);
                if (typedDDDD != null) {
                    b.beginCallNativeDDDD(typedDDDD);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeDDDD();
                    return;
                }
                var typedLLLL = TypedNativeHandlers.lookupLLLL(name);
                if (typedLLLL != null) {
                    b.beginCallNativeLLLL(typedLLLL);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeLLLL();
                    return;
                }
            }
            if (arity == 2) {
                // Object receiver first — the shape every collection
                // and mut op has, whose only alternative is the boundary.
                var typedOLO = TypedNativeHandlers.lookupOLO(name);
                if (typedOLO != null) {
                    b.beginCallNativeOLO(typedOLO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLO();
                    return;
                }
                var typedODO = TypedNativeHandlers.lookupODO(name);
                if (typedODO != null) {
                    b.beginCallNativeODO(typedODO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeODO();
                    return;
                }
                var typedOBO = TypedNativeHandlers.lookupOBO(name);
                if (typedOBO != null) {
                    b.beginCallNativeOBO(typedOBO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOBO();
                    return;
                }
                var typedOOB = TypedNativeHandlers.lookupOOB(name);
                if (typedOOB != null) {
                    b.beginCallNativeOOB(typedOOB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOOB();
                    return;
                }
                var typedOLB = TypedNativeHandlers.lookupOLB(name);
                if (typedOLB != null) {
                    b.beginCallNativeOLB(typedOLB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOLB();
                    return;
                }
                var typedOOL = TypedNativeHandlers.lookupOOL(name);
                if (typedOOL != null) {
                    b.beginCallNativeOOL(typedOOL);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOOL();
                    return;
                }
                var typedOOO = TypedNativeHandlers.lookupOOO(name);
                if (typedOOO != null) {
                    b.beginCallNativeOOO(typedOOO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeOOO();
                    return;
                }
                var typedLLO = TypedNativeHandlers.lookupLLO(name);
                if (typedLLO != null) {
                    b.beginCallNativeLLO(typedLLO);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeLLO();
                    return;
                }
                var typedLLL = TypedNativeHandlers.lookupLLL(name);
                if (typedLLL != null) {
                    b.beginCallNativeLLL(typedLLL);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeLLL();
                    return;
                }
                var typedLLB = TypedNativeHandlers.lookupLLB(name);
                if (typedLLB != null) {
                    b.beginCallNativeLLB(typedLLB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeLLB();
                    return;
                }
                var typedDDD = TypedNativeHandlers.lookupDDD(name);
                if (typedDDD != null) {
                    b.beginCallNativeDDD(typedDDD);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeDDD();
                    return;
                }
                var typedDDB = TypedNativeHandlers.lookupDDB(name);
                if (typedDDB != null) {
                    b.beginCallNativeDDB(typedDDB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeDDB();
                    return;
                }
                var typedBBB = TypedNativeHandlers.lookupBBB(name);
                if (typedBBB != null) {
                    b.beginCallNativeBBB(typedBBB);
                    for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                    b.endCallNativeBBB();
                    return;
                }
            } else if (arity == 1) {
                // Object receiver first: the shape every collection and mut
                // accessor has, whose only alternative is the boundary.
                var typedOL = TypedNativeHandlers.lookupOL(name);
                if (typedOL != null) {
                    b.beginCallNativeOL(typedOL);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeOL();
                    return;
                }
                var typedOB = TypedNativeHandlers.lookupOB(name);
                if (typedOB != null) {
                    b.beginCallNativeOB(typedOB);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeOB();
                    return;
                }
                var typedOD = TypedNativeHandlers.lookupOD(name);
                if (typedOD != null) {
                    b.beginCallNativeOD(typedOD);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeOD();
                    return;
                }
                var typedOO = TypedNativeHandlers.lookupOO(name);
                if (typedOO != null) {
                    b.beginCallNativeOO(typedOO);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeOO();
                    return;
                }
                var typedDO = TypedNativeHandlers.lookupDO(name);
                if (typedDO != null) {
                    b.beginCallNativeDO(typedDO);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeDO();
                    return;
                }
                var typedLO = TypedNativeHandlers.lookupLO(name);
                if (typedLO != null) {
                    b.beginCallNativeLO(typedLO);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeLO();
                    return;
                }
                var typedLL = TypedNativeHandlers.lookupLL(name);
                if (typedLL != null) {
                    b.beginCallNativeLL(typedLL);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeLL();
                    return;
                }
                var typedDD = TypedNativeHandlers.lookupDD(name);
                if (typedDD != null) {
                    b.beginCallNativeDD(typedDD);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeDD();
                    return;
                }
                var typedDB = TypedNativeHandlers.lookupDB(name);
                if (typedDB != null) {
                    b.beginCallNativeDB(typedDB);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeDB();
                    return;
                }
                var typedLD = TypedNativeHandlers.lookupLD(name);
                if (typedLD != null) {
                    b.beginCallNativeLD(typedLD);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeLD();
                    return;
                }
                var typedDL = TypedNativeHandlers.lookupDL(name);
                if (typedDL != null) {
                    b.beginCallNativeDL(typedDL);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeDL();
                    return;
                }
                var typedBB = TypedNativeHandlers.lookupBB(name);
                if (typedBB != null) {
                    b.beginCallNativeBB(typedBB);
                    emitNode(cn.getArgs().get(0), b, argCount, localMap);
                    b.endCallNativeBB();
                    return;
                }
            }
            // Untyped fallback.
            NativeHandler handler = NativeHandlers.INSTANCE.handlerOf(name);
            if (handler == null) {
                throw new IllegalStateException(
                    "CallNativeIR references unregistered native '" + name
                    + "' — supports() should have rejected this");
            }
            boolean needsNode = NativeHandlers.INSTANCE.needsNode(name);
            // MEZZE_LOG_SCALAR_NATIVE=1: count the calls that reach the generic call (NativeCallCensus).
            if (NativeCallCensus.ON) NativeCallCensus.name(handler, name);
            if (needsNode) {
                b.beginCallNativeScalarWithNode(handler);
                for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                b.endCallNativeScalarWithNode();
            } else {
                b.beginCallNativeScalar(handler);
                for (NodeIR arg : cn.getArgs()) emitNode(arg, b, argCount, localMap);
                b.endCallNativeScalar();
            }
            return;
        }
        throw new UnsupportedOperationException(
            "BytecodeCompiler Phase 1 doesn't support IR node "
            + node.getClass().getSimpleName()
            + ". Callers should check `supports(ir)` first.");
    }

    /**
     * Try to fold {@code CallIndirect(ReadField(x, opName), MakeRecord({r=y}))}
     * into an {@link InlineBinaryOpIR}. Returns null if the pattern doesn't
     * match. Mirrors {@code TruffleCompiler.tryCompileInlineOp} — the AST
     * peephole that keeps ability-method dispatch on primitives from
     * hitting the ReadField crash ("Expected record for field 'gt', got:
     * Long"). Without this fold, HOF callbacks like {@code p = {x} -> x > 10}
     * would crash at runtime.
     */
    /**
     * #346 Group B: detect the desugared shape of `x.to_dbg{}` /
     * `x.to_str{}` — {@code CallIndirect(ReadField(x, "to_dbg"),
     * MakeRecord{it = x})} — and return the receiver expression `x`
     * for the caller to feed into {@code InlineScalarInspect}. Returns
     * null when the CallIndirect isn't this shape.
     *
     * The typechecker emits the same `x` node on both sides of the
     * desugar; we return the ReadField's `record` slot (which BDSL
     * will evaluate once). This matches AST's auto-derived Inspect
     * impl behaviour for scalar receivers.
     */
    private static NodeIR tryFoldInspectMethod(CallIndirectIR ci) {
        if (!(ci.getFunction() instanceof ReadFieldIR rf)) return null;
        String name = rf.getFieldName();
        if (!"to_dbg".equals(name) && !"to_str".equals(name)) return null;
        // The arg must be a MakeRecord — we don't actually need to
        // inspect it since the receiver comes from the ReadField's
        // record slot. But require the shape so we don't fold
        // unrelated calls.
        if (!(ci.getArg() instanceof MakeRecordIR mr)) return null;
        // The derived printer's desugar passes the receiver as `it`. A call
        // that passes none is a call of the record's OWN field of that name
        // (`{ to_str = {} -> … }.to_str {}`), which must run the field.
        boolean passesReceiver = false;
        for (FieldIR fld : mr.getFields()) if ("it".equals(fld.getName())) passesReceiver = true;
        if (!passesReceiver) return null;
        return rf.getRecord();
    }

    private InlineBinaryOpIR tryFoldInlineOp(CallIndirectIR ci) {
        if (!(ci.getFunction() instanceof ReadFieldIR rf)) return null;
        if (!(ci.getArg() instanceof MakeRecordIR mr)) return null;
        InlineOp op = inlineOpFor(rf.getFieldName());
        if (op == null) return null;
        NodeIR left = rf.getRecord();
        boolean unary = (op == InlineOp.NEG || op == InlineOp.NOT);
        if (unary) {
            return new InlineBinaryOpIR(op, left, left, ci.getSrc());
        }
        for (FieldIR f : mr.getFields()) {
            if ("r".equals(f.getName())) {
                return new InlineBinaryOpIR(op, left, f.getValue(), ci.getSrc());
            }
        }
        return null;
    }

    /**
     * The inline form of an ability operation, from the ONE table that says so.
     *
     * This was a switch over operation names, a second copy of a mapping
     * {@link com.mezze.language.truffleir.InlineOpMapping} also needs — it folds
     * the same shape earlier, so a binding holding `i.sub { r = 1 }` can be
     * substituted and its loop can reach the fused tail-loop tier. Two copies
     * would drift SILENTLY: a new operator would stop folding and the only
     * symptom would be slower programs. The table's binary half is derived from
     * {@code OperatorMapping.BINARY_OPERATORS} and pinned by
     * {@code InlineOpMappingTest}.
     *
     * The eq/neq note the switch carried is worth keeping: these two must fold
     * unconditionally, or `let x: Int = …; if x == 0 …` inside a `perform` block
     * emits ReadFieldByName("eq") on a Long and dies in the @Fallback with
     * "Expected record for field 'eq', got: Long" (#346).
     */
    /**
     * The container-size natives that reach {@link
     * MezzeBytecodeRootNode.InlineMapSize}, in ONE place.
     *
     * <p>This was three separate emitter scans keyed on the PARAMETER NAME —
     * one for `m`, one for `s`, one for `d` — because these eight natives
     * declare six different names for the same thing, and seq, list and bytes
     * were in none of them. A set keyed on the native's own name cannot have
     * that shape of hole: the operation dispatches on the container's TYPE, so
     * what the parameter is called never mattered.
     */
    /**
     * Gates the buffer's half of the two sets below. ON by default, off with
     * {@code MEZZE_INLINE_BUFFER=0}.
     *
     * <h3>WHAT IT IS VERIFIED TO DO, AND WHAT IT IS NOT</h3>
     * It gates the EMITTER in the process that reads it:
     * {@code ContainerSizeInlineTest}'s two buffer route assertions fail with
     * it off ("buffer::size did not reach InlineMapSize: []") and its three
     * buffer correctness tests still pass, because the generic native still
     * answers. That is the whole of what is established.
     *
     * <p>IT DOES NOT WORK AS AN A/B HANDLE, and this is recorded because two
     * attempts at one both looked like they had succeeded. Setting it for
     * {@code mez build} of the app, which is what `ab.sh build <case>
     * MEZZE_INLINE_BUFFER=0` does, produced TWO IDENTICAL ARMS
     * (buffer::size 416 against 421). Setting it for the Gradle build that
     * writes the stdlib snapshot produced two identical arms as well (417
     * against 418). So where a STDLIB function's body gets its emit decision
     * is not reachable from either, and is an open question rather than
     * something to assume — `buffer::size` is a stdlib `pub let` whose body is
     * the native call, so it is not the app's lowering that matters.
     *
     * <p>The A/B that did work was two BINARIES, one built before the change
     * and one after, interleaved: 7062 -> 422 ps and 6374 -> 326. See
     * bench/scripts/ab.sh's rule 7, which this is the reason for.
     */
    /** False only for the buffer natives with MEZZE_INLINE_BUFFER=0. */
    private static boolean inlineAllowed(String nativeName) {
        return INLINE_BUFFER || !nativeName.startsWith("__native_buffer_");
    }

    private static final boolean INLINE_BUFFER =
        !"0".equals(System.getenv("MEZZE_INLINE_BUFFER"));

    private static final java.util.Set<String> INLINE_SIZE_NATIVES = java.util.Set.of(
            "__native_map_size",
            "__native_set_size",
            "__native_sorted_map_size",
            "__native_sorted_set_size",
            "__native_deque_size",
            "__native_seq_size",
            "__native_list_size",
            "__native_bytes_size",
            // The buffer, added 2026-12-10 off a measured 17x: a field read
            // cost 7035 ps here against 415-416 for the same read on a map and
            // on bytes, because this one was still reached through
            // NativeDispatch's string-keyed HANDLERS map behind a boundary.
            // The class comment above calls the old per-parameter-name shape a
            // hole; this was the container still in it.
            "__native_buffer_size",
            // The nonempty list, added 2026-12-11: `size()` is
            // `elements.length` and it measured 11 827 ps against 415 for the
            // same read on a map. Fifth container, last one on the route.
            "__native_nel_size");

    /**
     * The container `is_empty` natives, in ONE place — the Bool peer of
     * {@link #INLINE_SIZE_NATIVES}, and declared the same way for the same
     * reason: the operation dispatches on the container's TYPE, so keying this
     * on the native's name rather than on its parameter name is what keeps a
     * container from being left out of it.
     *
     * <p>The MUT ones are deliberately absent: `__native_mut_deque_is_empty`
     * and `__native_mut_string_is_empty` take a mutable value, which this
     * operation has no specialization for and which is not a container in the
     * sense the others are.
     */
    private static final java.util.Set<String> INLINE_IS_EMPTY_NATIVES = java.util.Set.of(
            "__native_map_is_empty",
            "__native_set_is_empty",
            "__native_sorted_map_is_empty",
            "__native_sorted_set_is_empty",
            "__native_deque_is_empty",
            "__native_seq_is_empty",
            "__native_list_is_empty",
            "__native_bytes_is_empty",
            // The buffer, the peer of the entry in INLINE_SIZE_NATIVES, off
            // the same measurement: 6267 ps against 310-311 for the same read
            // on a map and on bytes.
            "__native_buffer_is_empty");

    private static InlineOp inlineOpFor(String opName) {
        return com.mezze.language.truffleir.InlineOpMapping.INSTANCE.forAbilityMethod(opName);
    }

    private void emitInlineBinaryOp(InlineBinaryOpIR bin,
                                    MezzeBytecodeRootNodeGen.Builder b,
                                    int argCount, BytecodeLocal[] localMap) {
        emitNode(bin, b, argCount, localMap);
    }

    /**
     * True iff evaluating {@code node} might return a
     * {@link com.mezze.interpreter.values.MezzeSuspend} — the AST's
     * BlockNode uses this signal to wrap remaining statements in a
     * ComposedBlockThunk (see {@code BlockNode.handleSuspendedEffect}).
     * BDSL blocks discard bare Expr values, so a suspend on such a stmt
     * would be silently swallowed. Conservative: any transitive
     * {@link PerformOpIR} makes this true.
     */
    private static boolean canYieldSuspended(NodeIR node) {
        if (node == null) return false;
        if (node instanceof PerformOpIR) return true;
        if (node instanceof BlockIR blk) {
            for (StmtIR s : blk.getStmts()) {
                NodeIR child = (s instanceof StmtIR.Let l) ? l.getValue()
                             : ((StmtIR.Expr) s).getNode();
                if (canYieldSuspended(child)) return true;
            }
            return canYieldSuspended(blk.getResult());
        }
        if (node instanceof IfIR i) {
            return canYieldSuspended(i.getCond())
                || canYieldSuspended(i.getThenBr())
                || canYieldSuspended(i.getElseBr());
        }
        if (node instanceof WriteLocalIR w) return canYieldSuspended(w.getValue());
        if (node instanceof InlineBinaryOpIR bin) {
            return canYieldSuspended(bin.getLeft()) || canYieldSuspended(bin.getRight());
        }
        // CallDirect/CallIndirect/CallLocal/DictMethod could evaluate a
        // callee whose body performs — but we can't see across function
        // boundaries here cheaply. AST's BlockNode handles the returned
        // MezzeSuspend anyway, so a call-site whose value is dropped
        // is what matters. Be conservative: treat calls as
        // suspend-capable.
        if (node instanceof CallDirectIR) return true;
        if (node instanceof CallIndirectIR) return true;
        if (node instanceof CallLocalIR) return true;
        if (node instanceof DictMethodCallIR) return true;
        if (node instanceof CallNativeIR) return true;
        // Everything else — literals, ReadArg/Local/Global, MakeRecord etc.
        // — cannot produce MezzeSuspend.
        return false;
    }

    /**
     * #446 — maps stdlib arith impl-op wrappers to their {@link InlineOp}
     * equivalent so canon-emit can recognize monomorphized folder bodies
     * shaped as {@code CallDirectIR(add@stdlib-std-int.mz, [ReadLocal(0),
     * ReadLocal(1)])}. Populated lazily on first lookup from the stdlib
     * pre-lowered function map; idempotent under racy init.
     */
    private static final class KnownArithOps {
        private static final java.util.Map<String, InlineOp> KEY_TO_OP;
        static {
            var m = new java.util.HashMap<String, InlineOp>();
            m.put("add@stdlib-std-int.mz", InlineOp.ADD);
            m.put("sub@stdlib-std-int.mz", InlineOp.SUB);
            m.put("mul@stdlib-std-int.mz", InlineOp.MUL);
            m.put("div@stdlib-std-int.mz", InlineOp.DIV);
            m.put("mod@stdlib-std-int.mz", InlineOp.MOD);
            // `eq`/`neq` are deliberately absent: `Eq` is compiler-derived for every
            // type but a newtype, so `impl Eq for Int` is no longer written in
            // `std/int.mz` and there is no file left to name. They are recognized by
            // BODY instead (see NATIVE_TO_OP), which is the identity this table was
            // approximating all along — a function IS the op it calls, whoever wrote
            // it and wherever it lives.
            m.put("lt@stdlib-std-int.mz",  InlineOp.LT);
            m.put("le@stdlib-std-int.mz",  InlineOp.LE);
            m.put("gt@stdlib-std-int.mz",  InlineOp.GT);
            m.put("ge@stdlib-std-int.mz",  InlineOp.GE);
            KEY_TO_OP = java.util.Map.copyOf(m);
        }

        /**
         * Natives that ARE an {@link InlineOp}. A one-line wrapper around one of
         * these is that op, so a call to the wrapper folds to the op itself.
         *
         * Scoped to equality because that is what the derived instances are made of;
         * the arithmetic wrappers still come from KEY_TO_OP above, where a file name
         * is still available to key on.
         */
        private static final java.util.Map<String, InlineOp> NATIVE_TO_OP = java.util.Map.of(
            "__native_int_eq", InlineOp.EQ,
            "__native_int_neq", InlineOp.NEQ
        );

        private static volatile java.util.Map<Hash, InlineOp> hashToOp;

        static InlineOp lookup(Hash targetHash) {
            var map = hashToOp;
            if (map == null) {
                // A built app: classify the one function asked about, not every stdlib
                // function (which decoded the whole stdlib snapshot on the first call).
                var program = com.mezze.interpreter.runtime.ClosedProgram.current();
                if (program != null) return classify(targetHash, program);
                map = build();
                hashToOp = map;
            }
            return map.get(targetHash);
        }

        private static java.util.Map<Hash, InlineOp> build() {
            var pre = com.mezze.language.stdlib.StdlibRuntimeData.INSTANCE.getPreloweredFunctions();
            var m = new java.util.HashMap<Hash, InlineOp>();
            for (var e : pre.entrySet()) {
                var fn = e.getValue();
                var key = fn.getName() + "@" + basename(fn.getSourceFile());
                var op = KEY_TO_OP.get(key);
                if (op == null) op = bodyOp(fn.getBody());
                if (op != null) m.put(e.getKey(), op);
            }
            return m;
        }

        private static final java.util.concurrent.ConcurrentHashMap<Hash, java.util.Optional<InlineOp>> classified =
            new java.util.concurrent.ConcurrentHashMap<>();

        /** [build]'s rule for one function of a built app's program. */
        private static InlineOp classify(Hash targetHash, com.mezze.interpreter.runtime.ClosedProgram program) {
            return classified.computeIfAbsent(targetHash, h -> {
                var fn = program.function(h);
                if (fn == null) return java.util.Optional.empty();
                var op = KEY_TO_OP.get(fn.getName() + "@" + basename(fn.getSourceFile()));
                if (op == null) op = bodyOp(fn.getBody());
                return java.util.Optional.ofNullable(op);
            }).orElse(null);
        }

        /** The op a function's whole body is, when its body is exactly one native call. */
        private static InlineOp bodyOp(NodeIR body) {
            return body instanceof CallNativeIR cn ? NATIVE_TO_OP.get(cn.getName()) : null;
        }

        static String basename(String path) {
            if (path == null) return "";
            int i = path.lastIndexOf('/');
            return i < 0 ? path : path.substring(i + 1);
        }
    }

    /**
     * Maps stdlib Mut wrapper functions to their native inline operations.
     * Same pattern as {@link KnownArithOps}: populated lazily from the
     * pre-lowered function map, looked up by Hash during CallDirectIR
     * emission to replace CallDirect with InlineMutOp1/2/3.
     */
    /**
     * Resolves the stdlib `for_range` wrapper so the bytecode compiler can emit
     * a counted loop (`CompiledForRange`) for it.
     *
     * <p>This was a 73-entry table feeding a three-tier fast-path layer. A
     * reachability probe over the stdlib compile, both mut benchmarks and the
     * whole interpreter suite reached one entry, so the rest went with the
     * tiers. `for_range` is identified BY NAME — it is not a single native
     * call, which is why the native-name table and the body-inspecting
     * resolver were only ever needed by the deleted tiers.
     */
    static final class KnownMutOps {
        record MutOp(int kind, int arity) { }

        private static final String FOR_RANGE_KEY = "for_range@mutation.mz";
        private static final MutOp FOR_RANGE =
            new MutOp(MezzeBytecodeRootNode.MUT_FOR_RANGE, 4);
        // `while` (2026-12-23): its LocalMut handler ran the loop as plain Java inside a native, calling cond
        // and body through an IndirectCallNode, so neither was ever inlined: 10.4 ns a step against 0.8 for
        // `for_range`. CompiledWhile is the same move CompiledForRange makes (and, like it, skips the handler:
        // Mut is hermetic, DebugLocalMut only logs a marker).
        private static final String WHILE_KEY = "while@mutation.mz";
        private static final MutOp WHILE =
            new MutOp(MezzeBytecodeRootNode.MUT_WHILE, 2);

        private static MutOp byKey(String key) {
            if (FOR_RANGE_KEY.equals(key)) return FOR_RANGE;
            if (WHILE_KEY.equals(key)) return WHILE;
            return null;
        }

        /** Target hashes known to be `for_range`, built once from the
         *  prelowered stdlib. */
        private static volatile java.util.Map<Hash, MutOp> hashToOp;

        /** Monomorphized variants resolved at compile time, plus negative
         *  results so a miss is not re-resolved on every call. */
        private static final java.util.concurrent.ConcurrentHashMap<Hash, MutOp> dynamicOps =
            new java.util.concurrent.ConcurrentHashMap<>();

        private static final MutOp NEGATIVE = new MutOp(-1, -1);

        static MutOp lookup(Hash targetHash) {
            var map = hashToOp;
            if (map == null && com.mezze.interpreter.runtime.ClosedProgram.current() != null) {
                // A built app: lookupOrResolve classifies each function as it is asked
                // about (by the same name rule), so the stdlib-wide table is not built.
                var op = dynamicOps.get(targetHash);
                return op != null && op != NEGATIVE ? op : null;
            }
            if (map == null) {
                map = build();
                hashToOp = map;
            }
            var op = map.get(targetHash);
            if (op != null) return op;
            op = dynamicOps.get(targetHash);
            return op != null && op != NEGATIVE ? op : null;
        }

        /**
         * Fallback for a monomorphized target, whose hash is not in the
         * prelowered map. Resolves the FunctionIR and checks its name against
         * `for_range`, caching either answer.
         */
        static MutOp lookupOrResolve(Hash targetHash, MezzeLanguage lang) {
            var op = lookup(targetHash);
            if (op != null) return op;
            if (dynamicOps.containsKey(targetHash)) return null;
            // No language context — cannot resolve dynamically (unit tests).
            if (lang == null) return null;
            var fn = lang.lookupFunctionIR(targetHash);
            if (fn != null) {
                var name = fn.getName();
                var known = name == null || name.isEmpty() ? null
                    : byKey(name + "@" + KnownArithOps.basename(fn.getSourceFile()));
                if (known != null) {
                    dynamicOps.put(targetHash, known);
                    return known;
                }
            }
            dynamicOps.put(targetHash, NEGATIVE);
            return null;
        }

        private static java.util.Map<Hash, MutOp> build() {
            var pre = com.mezze.language.stdlib.StdlibRuntimeData.INSTANCE
                .getPreloweredFunctions();
            var m = new java.util.HashMap<Hash, MutOp>();
            for (var e : pre.entrySet()) {
                var fn = e.getValue();
                var key = fn.getName() + "@" + KnownArithOps.basename(fn.getSourceFile());
                var known = byKey(key);
                if (known != null) m.put(e.getKey(), known);
            }
            return m;
        }
    }

    static final class FolderShape {  // package-visible for FolderClassificationTest
        final InlineOp op;
        final int leftSlot;
        final int rightSlot;
        // Optional element pre-transform: elem = elemOp(elem, elemRhs).
        // Set when the fold body is compound, e.g. { acc, x } -> acc + x * x.
        // null means no pre-transform (simple fold).
        final InlineOp elemOp;
        final long elemRhs;
        /** When non-null, the element transform's right-hand side is this
         *  expression rather than {@link #elemRhs}. Set for a CAPTURED rhs
         *  (`{acc, x} -> acc + x * mul`), still reading the lambda's own
         *  capture index here; {@link #classifyBinaryFolder} lifts it to the
         *  enclosing frame before it reaches emit. */
        final NodeIR elemRhsNode;
        final boolean elemSelfOp; // true for x*x style (both operands are the same param)
        FolderShape(InlineOp op, int l, int r) {
            this(op, l, r, null, 0, null, false);
        }
        FolderShape(InlineOp op, int l, int r,
                    InlineOp elemOp, long elemRhs, boolean elemSelfOp) {
            this(op, l, r, elemOp, elemRhs, null, elemSelfOp);
        }
        FolderShape(InlineOp op, int l, int r,
                    InlineOp elemOp, long elemRhs, NodeIR elemRhsNode, boolean elemSelfOp) {
            this.op = op; this.leftSlot = l; this.rightSlot = r;
            this.elemOp = elemOp; this.elemRhs = elemRhs;
            this.elemRhsNode = elemRhsNode; this.elemSelfOp = elemSelfOp;
        }
        /** This shape with its element rhs replaced by an already-lifted node. */
        FolderShape withElemRhsNode(NodeIR lifted) {
            return new FolderShape(op, leftSlot, rightSlot, elemOp, elemRhs, lifted, elemSelfOp);
        }
    }

    /**
     * Classify a two-param fold body into a {@link FolderShape}.
     *
     * <p>{@code accSlot} and {@code elemSlot} are the frame slots of the folder's
     * accumulator and element params, in that declared order. They are passed in
     * rather than inferred: a compound body has one bare param read and one
     * sub-expression, and taking the bare read to BE the accumulator inverts the
     * roles for `{acc, x} -> acc * k + x`, where the bare read is the ELEMENT.
     * That built an "element transform" over the accumulator and computed
     * `acc + x * k`, so the fold returned 13 where it should return 19.
     */
    static FolderShape classifyFolderBody(NodeIR body, int accSlot, int elemSlot) {  // package-visible for FolderClassificationTest
        if (body instanceof InlineBinaryOpIR bin) {
            if (bin.getLeft() instanceof ReadLocalIR l && bin.getRight() instanceof ReadLocalIR r) {
                return new FolderShape(bin.getOp(), l.getSlot(), r.getSlot());
            }
            // Compound fold: acc <OP> f(x) where f(x) is a binary expr.
            // E.g. { acc, x } -> acc + x * x  or  { acc, x } -> acc + x * 2
            if (bin.getLeft() instanceof ReadLocalIR accRead
                    && accRead.getSlot() == accSlot
                    && bin.getRight() instanceof InlineBinaryOpIR sub) {
                var elemShape = classifyElemTransform(sub, elemSlot);
                if (elemShape != null) {
                    return new FolderShape(bin.getOp(), accSlot, elemSlot,
                            elemShape.op, elemShape.rhs, elemShape.rhsNode(), elemShape.selfOp);
                }
            }
            // Element-first: f(x) <OP> acc. The slots come back in the order they
            // were WRITTEN, so classifyBinaryFolder reads this as swapped and
            // demands a commutative op — the fused loop can only ever compute
            // `acc <OP> f(x)`. Returning them in accumulator-first order instead
            // hid the swap, and `{acc, x} -> x * 3 - acc` was emitted as
            // `acc - x * 3`: 6 became -30.
            if (bin.getRight() instanceof ReadLocalIR accRead2
                    && accRead2.getSlot() == accSlot
                    && bin.getLeft() instanceof InlineBinaryOpIR sub2) {
                var elemShape = classifyElemTransform(sub2, elemSlot);
                if (elemShape != null) {
                    return new FolderShape(bin.getOp(), elemSlot, accSlot,
                            elemShape.op, elemShape.rhs, elemShape.rhsNode(), elemShape.selfOp);
                }
            }
            return null;
        }
        // A native with an inline-op twin over the two params: a mono-specialised
        // folder `{acc, x} -> add(acc, x)` with its Int `add` impl inlined into it.
        // The compiler cannot collapse this itself — the registry that says
        // `__native_int_add` IS `ADD` belongs to the interpreter — so it is
        // recognised here, where the registry is loaded. Operands are taken in the
        // signature's declared order, which is the op's operand order.
        if (body instanceof CallNativeIR nat) {
            var sig = com.mezze.language.truffleir.NativeSignatures.INSTANCE.signatureOf(nat.getName());
            if (sig == null || sig.getInlineOp() == null || sig.getParams().size() != 2) return null;
            NodeIR[] operands = new NodeIR[2];
            if (nat.isScalarABI()) {
                if (nat.getArgs().size() != 2) return null;
                operands[0] = nat.getArgs().get(0);
                operands[1] = nat.getArgs().get(1);
            } else {
                if (!(nat.getArg() instanceof MakeRecordIR rec)) return null;
                for (var fld : rec.getFields()) {
                    int at = sig.indexOf(fld.getName());
                    if (at < 0) return null;
                    operands[at] = fld.getValue();
                }
            }
            if (!(operands[0] instanceof ReadLocalIR l) || !(operands[1] instanceof ReadLocalIR r)) return null;
            return new FolderShape(sig.getInlineOp(), l.getSlot(), r.getSlot());
        }
        if (body instanceof CallDirectIR call) {
            if (!call.isScalarABI()) return null;
            if (call.getArgs().size() != 2) return null;
            if (!(call.getArgs().get(0) instanceof ReadLocalIR l)) return null;
            if (!(call.getArgs().get(1) instanceof ReadLocalIR r)) return null;
            var op = KnownArithOps.lookup(call.getTargetHash());
            if (op == null) return null;
            return new FolderShape(op, l.getSlot(), r.getSlot());
        }
        // #431 — dict-method call shape: `acc.add {it=acc, r=x}` from the
        // desugaring of `acc + x` when mono didn't specialize the folder body.
        // Recognize function=ReadFieldIR(record=ReadLocalIR(receiver), name=op)
        // + arg=MakeRecordIR{it=receiver, r=other}, where op ∈ {add, sub, mul, ...}.
        if (body instanceof CallIndirectIR ind) {
            if (!(ind.getFunction() instanceof ReadFieldIR rf)) return null;
            if (!(rf.getRecord() instanceof ReadLocalIR recvRead)) return null;
            var opName = rf.getFieldName();
            var inlineOp = ABILITY_OP_NAMES.get(opName);
            if (inlineOp == null) return null;
            if (!(ind.getArg() instanceof MakeRecordIR mr)) return null;
            if (mr.getFields().size() != 2) return null;
            // Fields: {it = receiver, r = other}. Extract the "r" value.
            NodeIR rExpr = null;
            for (var fld : mr.getFields()) {
                if ("r".equals(fld.getName())) rExpr = fld.getValue();
                // "it" is required to equal recvRead; the arg record encoding
                // always echoes the receiver as "it" — no need to verify.
            }
            if (rExpr instanceof ReadLocalIR rSlot) {
                return new FolderShape(inlineOp, recvRead.getSlot(), rSlot.getSlot());
            }
            // Compound fold: r is itself a dict-method dispatch, e.g.
            // acc.add{it=acc, r=x.mul{it=x, r=x}} for `acc + x * x`.
            if (recvRead.getSlot() != accSlot) return null;
            var elemXform = classifyElemTransformDict(rExpr, elemSlot);
            if (elemXform != null) {
                return new FolderShape(inlineOp, accSlot, elemSlot,
                        elemXform.op, elemXform.rhs, elemXform.rhsNode(), elemXform.selfOp);
            }
            return null;
        }
        return null;
    }

    /**
     * Classify a dict-method dispatch sub-expression as a unary element transform.
     * Handles: x.mul{it=x, r=x} (self-op, e.g. x*x), x.mul{it=x, r=lit} (lit-op).
     */
    private static ElemTransform classifyElemTransformDict(NodeIR node, int elemSlot) {
        if (!(node instanceof CallIndirectIR sub)) return null;
        if (!(sub.getFunction() instanceof ReadFieldIR subRf)) return null;
        if (!(subRf.getRecord() instanceof ReadLocalIR subRecv)) return null;
        if (subRecv.getSlot() != elemSlot) return null; // the transform is over the ELEMENT
        var subOp = ABILITY_OP_NAMES.get(subRf.getFieldName());
        if (subOp == null) return null;
        if (!(sub.getArg() instanceof MakeRecordIR subMr)) return null;
        if (subMr.getFields().size() != 2) return null;
        NodeIR subR = null;
        for (var fld : subMr.getFields()) {
            if ("r".equals(fld.getName())) subR = fld.getValue();
        }
        if (subR == null) return null;
        // Self-op: x.mul{it=x, r=x} — both operands are the same param
        if (subR instanceof ReadLocalIR rr && rr.getSlot() == subRecv.getSlot()) {
            return new ElemTransform(subOp, subRecv.getSlot(), 0, true);
        }
        // Lit-op: x.mul{it=x, r=<literal>}
        if (subR instanceof LongLitIR rLit) {
            return new ElemTransform(subOp, subRecv.getSlot(), rLit.getValue(), false);
        }
        // Captured rhs: x.mul{it=x, r=<capture>}, lifted by classifyBinaryFolder.
        if (subR instanceof ReadCaptureIR) {
            return new ElemTransform(subOp, subRecv.getSlot(), 0, subR, false);
        }
        return null;
    }

    /** Result of classifying an element pre-transform in a compound fold body. */
    private record ElemTransform(InlineOp op, int elemSlot, long rhs, NodeIR rhsNode, boolean selfOp) {
        ElemTransform(InlineOp op, int elemSlot, long rhs, boolean selfOp) {
            this(op, elemSlot, rhs, null, selfOp);
        }
    }

    /**
     * Classify a sub-expression as a unary element transform: x <OP> x,
     * x <OP> lit, or lit <OP> x. Used by classifyFolderBody to decompose
     * compound fold bodies like { acc, x } -> acc + x * x.
     *
     * @param sub the sub-expression (right-hand side of the fold op)
     * @param elemSlot the element param slot — the transform must be over THIS
     *        param, so a sub-expression reading the accumulator is refused
     */
    private static ElemTransform classifyElemTransform(InlineBinaryOpIR sub, int elemSlot) {
        NodeIR left = sub.getLeft(), right = sub.getRight();
        // x <OP> x — self-op (e.g. x * x for squaring)
        if (left instanceof ReadLocalIR ll && right instanceof ReadLocalIR rr
                && ll.getSlot() == elemSlot && rr.getSlot() == elemSlot) {
            return new ElemTransform(sub.getOp(), elemSlot, 0, true);
        }
        // x <OP> lit
        if (left instanceof ReadLocalIR ll2 && ll2.getSlot() == elemSlot
                && right instanceof LongLitIR rLit) {
            return new ElemTransform(sub.getOp(), ll2.getSlot(), rLit.getValue(), false);
        }
        // x <OP> <captured value> — e.g. `{acc, x} -> acc + x * mul` with `mul`
        // captured from the enclosing scope. The capture index is meaningless
        // outside the lambda's own frame, so it is carried raw and lifted by
        // classifyBinaryFolder, which is what holds the capture list.
        if (left instanceof ReadLocalIR ll3 && ll3.getSlot() == elemSlot
                && right instanceof ReadCaptureIR) {
            return new ElemTransform(sub.getOp(), ll3.getSlot(), 0, right, false);
        }
        // lit <OP> x
        if (left instanceof LongLitIR lLit && right instanceof ReadLocalIR rr2
                && rr2.getSlot() == elemSlot) {
            // Rewrite as x <OP> lit for commutative ops; for non-commutative,
            // this is rare and we bail out.
            var op = sub.getOp();
            if (op == InlineOp.ADD || op == InlineOp.MUL
                    || op == InlineOp.EQ || op == InlineOp.NEQ
                    || op == InlineOp.AND || op == InlineOp.OR) {
                return new ElemTransform(op, rr2.getSlot(), lLit.getValue(), false);
            }
            return null;
        }
        return null;
    }

    /**
     * #431 — ability-method names (as emitted by the desugaring of infix
     * operators like `+`, `-`) mapped to their {@link InlineOp}. Only ops
     * that have direct-inline BDSL equivalents are listed; anything else
     * bails out of fusion and falls through to the general call path.
     */
    private static final java.util.Map<String, InlineOp> ABILITY_OP_NAMES = java.util.Map.ofEntries(
        java.util.Map.entry("add", InlineOp.ADD),
        java.util.Map.entry("sub", InlineOp.SUB),
        java.util.Map.entry("mul", InlineOp.MUL),
        java.util.Map.entry("div", InlineOp.DIV),
        java.util.Map.entry("mod", InlineOp.MOD),
        java.util.Map.entry("eq",  InlineOp.EQ),
        java.util.Map.entry("neq", InlineOp.NEQ),
        java.util.Map.entry("lt",  InlineOp.LT),
        java.util.Map.entry("le",  InlineOp.LE),
        java.util.Map.entry("gt",  InlineOp.GT),
        java.util.Map.entry("ge",  InlineOp.GE),
        java.util.Map.entry("and", InlineOp.AND),
        java.util.Map.entry("or",  InlineOp.OR)
    );


    /**
     * #446 Phase 4b — emit a canonicalized {@link FusedChainIR} directly.
     * The canonicalizer has already resolved (source × stages × sink) into
     * a structural form, so this bypasses the pattern-matching peel and
     * drives {@link #emitFusedLoop} from the classified
     * stages/sink.
     *
     * <p>Returns {@code true} when emission fired; {@code false} to fall
     * through to the throwing intercept, which surfaces canon/emit skew.
     * (Today the canonicalizer refuses to produce anything the emit can't
     * handle — Opaque source with no stages, uncompilable folder body —
     * so a {@code false} return is a real skew bug, not expected.)
     *
     * <p>Supported today:
     * <ul>
     *   <li>Source: RangeSeq (counted loop) or RawSeq (SeqSize/SeqGet loop).
     *       Opaque falls through to false — canonicalizer refuses to
     *       produce it as a fold source.</li>
     *   <li>Stages: any prefix of Map/Filter, at most one of each (MVP).
     *       Multi-map or multi-filter → false (composition is Phase 4c).</li>
     *   <li>Sink: Fold(init, folder) where folder classifies as an
     *       {@link InlineOp} on ({@code acc}, {@code x}) in natural order,
     *       or swapped for a commutative op.</li>
     * </ul>
     *
     * <p>Everything the pre-canon {@link #tryEmitFusedFold} path was
     * doing via pattern peel is now driven by pre-resolved IR:
     * <pre>
     *   pre-canon:  CallDirect(fold, [map(filter(range, p), f), init, folder])
     *               → peel .map / .filter / range → classify folder → emit
     *   canonical:  IterChain(RangeSeq(s,e), [Map(f), Filter(p)], Fold(init, folder))
     *               → classify folder + stages → emit directly
     * </pre>
     */
    private boolean emitCanonicalIterChain(
            FusedChainIR chain,
            MezzeBytecodeRootNodeGen.Builder b,
            int argCount,
            com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        boolean dbg = System.getenv("MEZZE_CHAIN_CANON_EMIT_DEBUG") != null;

        // ── Phase 4a: classify the sink into a FusedSinkMode ──
        FusedSinkMode sinkMode = classifySinkMode(chain, dbg);
        if (sinkMode == null) return false;

        // ── Phase 4b: classify pipeline stages ──
        // WHICH STAGES SEE THE ENUMERATE RECORD. `chain.getStages()` is
        // outer-to-inner, so this loop meets the LAST-applied stage first and
        // cannot tell on the fly whether an Enumerate has already run. So walk
        // application order once up front — list end to start — and record, for
        // each stage, whether the element arriving at it is the `{i, val}`
        // record. The record is live from the Enumerate until a MAP consumes it
        // and produces a plain value; a filter or a take passes it through
        // unchanged, so it stays live across those.
        var stageList = chain.getStages();
        SynthRec[] recordLiveAt = new SynthRec[stageList.size()];
        // A map's PAIR cursor (SourceIR.RawCursor pairs) puts the key in the element and the value where a zip
        // puts its second: the `{ k, v }` record is live from the source, as it is after a zip.
        boolean pairCursor = chain.getSource() instanceof SourceIR.RawCursor prc && prc.getPairs();
        SynthRec recordLive = pairCursor ? SynthRec.ZIP : SynthRec.NONE;
        for (int i = stageList.size() - 1; i >= 0; i--) {
            recordLiveAt[i] = recordLive;
            var st = stageList.get(i);
            // A Zip's `{fst, snd}` is live from the zip exactly as an
            // Enumerate's `{i, val}` is from the enumerate, and a Map consumes
            // either by producing a plain value.
            if (st instanceof StageIR.Enumerate) recordLive = SynthRec.ENUM;
            else if (st instanceof StageIR.Zip) recordLive = SynthRec.ZIP;
            else if (st instanceof StageIR.Map) recordLive = SynthRec.NONE;
        }
        // WHATEVER IS STILL LIVE AFTER THE OUTERMOST STAGE REACHES THE SINK.
        // Most sinks cannot read the `{i, val}` record and must decline rather
        // than be handed an element that is not the shape they expect.
        //
        // A FOLD WHOSE FOLDER IS AN EXPRESSION CAN, and refusing it was the
        // whole of `enumerate`'s cost: `iter::fold { it = enumerate(src), f =
        // {acc, x} -> acc + x.val }` is the ordinary way to use an enumerate,
        // and it measured 75 049 ps/elem against 72 for `sum` — 1 036x — for
        // want of resolving two field names the loop already has in locals.
        // `x.val` is the element, which is in `xSlot`; `x.i` is the index,
        // which is in `enumIndex`. A `MapInline` with `leftIsIndex` has
        // resolved them that way all along.
        //
        // The folder must be the TREE form, and that is a correctness
        // condition rather than a preference: `AccumulateCall` hands the folder
        // the raw element, and a folder expecting a record would read fields
        // off a Long. It must also read NOTHING but `i` and `val` off the
        // element — any other field name means the shape is not what this
        // analysis thinks it is, so it declines.
        boolean threeArgFolder = sinkMode instanceof FusedSinkMode.AccumulateCall ac3
                && ac3.argFieldNames().length == 3;
        if (threeArgFolder && recordLive != SynthRec.ZIP) {
            if (dbg) System.err.println("[chain-canon-emit] reject: three-parameter folder without a zip");
            return false;
        }
        // A sink that never looks at the element — a count — does not care that a
        // synthetic record is what "reaches" it.
        boolean sinkIgnoresElement = sinkMode instanceof FusedSinkMode.Accumulate ign
                && ign.ignoreElement();
        boolean pairPredicateSink = sinkMode instanceof FusedSinkMode.ShortCircuit pps
                && pps.predPeel().zipPair() != null;
        if (pairPredicateSink && recordLive != SynthRec.ZIP) {
            if (dbg) System.err.println("[chain-canon-emit] reject: a pair predicate without a zip");
            return false;
        }
        if (recordLive != SynthRec.NONE && !threeArgFolder && !sinkIgnoresElement && !pairPredicateSink) {
            boolean foldCanRead = sinkMode instanceof FusedSinkMode.AccumulateTree t
                    && foldTreeReadsOnlyEnumFields(t.body(), t.elemParamSlot(), recordLive);
            if (!foldCanRead) {
                if (dbg) System.err.println("[chain-canon-emit] reject: "
                        + recordLive + " record reaches a sink that cannot read it");
                return false;
            }
        }
        var classifiedStages = new java.util.ArrayList<ClassifiedStage>();
        for (int si = 0; si < stageList.size(); si++) {
            var stage = stageList.get(si);
            SynthRec elemSynth = recordLiveAt[si];
            if (stage instanceof StageIR.Enumerate) {
                classifiedStages.add(new ClassifiedStage.EnumerateStep());
                continue;
            }
            if (stage instanceof StageIR.Zip zipStage) {
                // ONE ZIP PER CHAIN. `SynthRec` names ONE live record and
                // cannot express a zip whose `.fst` is itself a zip, so a
                // second one declines rather than resolving the wrong local.
                if (classifiedStages.stream().anyMatch(s -> s instanceof ClassifiedStage.ZipStep)) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: more than one zip in a chain");
                    return false;
                }
                var second = zipStage.getSecond();
                if (second instanceof SourceIR.RangeSeq r) {
                    classifiedStages.add(new ClassifiedStage.ZipStep(true, r.getStart(), r.getEnd()));
                } else if (second instanceof SourceIR.RawSeq rs) {
                    classifiedStages.add(new ClassifiedStage.ZipStep(false, rs.getXs(), null));
                } else {
                    // A list, bytes, a step range or an opaque value: the loop
                    // reads `.snd` by index and none of those answer that here.
                    if (dbg) System.err.println("[chain-canon-emit] reject: zip second source "
                            + second.getClass().getSimpleName());
                    return false;
                }
                continue;
            }
            if (elemSynth != SynthRec.NONE
                    && !(stage instanceof StageIR.Map)
                    && !(stage instanceof StageIR.Take)
                    && !(stage instanceof StageIR.Drop)
                    // A `{ k, v }` predicate over a zip's pair is called with both
                    // halves from the loop's locals; the pair is never built.
                    && !(elemSynth == SynthRec.ZIP && stage instanceof StageIR.Filter zf
                         && zipKvPredicate(zf.getP()) != null)) {
                // A predicate over the record would need the same field
                // resolution as a mapper; until it has it, decline.
                if (dbg) System.err.println("[chain-canon-emit] reject: "
                        + stage.getClass().getSimpleName() + " over an enumerate record");
                return false;
            }
            if (stage instanceof StageIR.Map mapStage) {
                var shape = classifyUnaryLiteralLambda(mapStage.getF(), language, elemSynth);
                // THE TREE IS A FALLBACK AND NOT A PREFERENCE, and measuring it
                // the other way round is what settled that. A one-operation
                // mapper classified as `MapInline` reaches a loop the compiler
                // VECTORISES; emitting the same `{x} -> x * 2` as a tree instead
                // measured 4 327 913 ns against 1 316 990 — **3.3x worse** — and
                // took `filter+map+fold` with it. So the tree is tried only
                // where the alternative is a per-element call, which is the
                // case it was built for.
                var treeFirst = (shape != null && shape.callHash == null)
                        ? null
                        : classifyMapTree(mapStage.getF(), elemSynth);
                if (treeFirst == null && elemSynth != SynthRec.NONE
                        && shape != null && shape.callHash != null) {
                    // A call form would be handed the element where the lambda
                    // expects the record. Never emit that.
                    if (dbg) System.err.println("[chain-canon-emit] reject: call-form map over an enumerate record");
                    return false;
                }
                if (treeFirst == null && shape == null) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable map lambda");
                    return false;
                }
                // TWO OPERATIONS ARE TWO MAPS, and that is the difference
                // between vectorised and not. `classifyUnaryLiteralLambda` reads
                // one operation; `{x} -> x * 2 + 1` is two, so the stage became a
                // call (or, since the tree tier, an inline tree) and the pipeline
                // left the vectorised FLP path: 132 ps an element against 576.
                //
                // But FLP already takes SEVERAL map stages — `FLP_MAX_EXTRA_MAPS`
                // is 2, packed into an extras table as (op, literal) pairs — so
                // the mapper does not need a wider kernel, it needs to be two
                // stages instead of one. `x * 2 + 1` IS `map(x * 2).map(+ 1)`.
                //
                // No lambda is minted: `ClassifiedStage.MapInline` carries an op
                // and a literal, not a function, so the pair is built directly.
                // This is the same decomposition the folder path already does for
                // `acc + x * x`, which its own comment describes as "map(f) +
                // fold(OP)".
                var twoOp = (shape != null && shape.callHash == null)
                        ? null
                        : classifyMapTwoOp(mapStage.getF(), elemSynth);
                if (twoOp != null) {
                    classifiedStages.addAll(twoOp);
                    continue;
                }
                var mapTree = treeFirst;
                if (mapTree != null) {
                    classifiedStages.add(mapTree);
                } else if (shape.callHash != null) {
                    classifiedStages.add(new ClassifiedStage.MapCall(
                        shape.callHash, shape.callScalarABI, shape.callFieldName));
                } else {
                    switch (shape.op) {
                        case ADD, SUB, MUL, DIV, MOD -> {}
                        default -> {
                            if (dbg) System.err.println("[chain-canon-emit] reject: map op not arith: " + shape.op);
                            return false;
                        }
                    }
                    classifiedStages.add(new ClassifiedStage.MapInline(
                        shape.op, shape.rhsLit, shape.rhsNode, shape.selfOp,
                        shape.leftIsIndex));
                }
            } else if (stage instanceof StageIR.FlatMap fmStage) {
                // ONE flat_map per chain, and no zip or enumerate beside it.
                // Both of those keep a per-element counter that the inner loop
                // would advance at the wrong rate, and the record neither of
                // them builds would have to mean the INNER element here. The
                // combination is refusable because refusing declines the chain
                // to exactly the path it took before this stage existed.
                if (classifiedStages.stream().anyMatch(s ->
                        s instanceof ClassifiedStage.FlatMapStep
                     || s instanceof ClassifiedStage.ZipStep
                     || s instanceof ClassifiedStage.EnumerateStep)
                        || elemSynth != SynthRec.NONE) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: flat_map beside zip/enumerate or a second flat_map");
                    return false;
                }
                // Only a RANGE inner is emitted as a counted loop. A seq inner
                // would need its own indexed read and is left to fall back.
                if (!(fmStage.getInner() instanceof SourceIR.RangeSeq innerRange)) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: flat_map inner is not a range");
                    return false;
                }
                if (language == null) return false;
                var fnIr = language.lookupFunctionIR(fmStage.getF().getFunctionHash());
                if (fnIr == null || fnIr.getParamSlots().size() != 1
                        || !fnIr.getCaptureSlots().isEmpty()) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: flat_map lambda shape");
                    return false;
                }
                // Frame layout is [captures..., params..., locals...] and
                // captures are refused, so the parameter is at slot 0 — the
                // same derivation `classifyMapTree` makes.
                int fmParamSlot = fnIr.getCaptureSlots().size();
                // The bounds are emitted inline, so they must be trees the
                // loop can write out, reading nothing but that parameter.
                if (!isPureArithFoldTree(innerRange.getStart(), -1, fmParamSlot, 0)
                        || !isPureArithFoldTree(innerRange.getEnd(), -1, fmParamSlot, 0)) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: flat_map inner bounds not a pure tree");
                    return false;
                }
                classifiedStages.add(new ClassifiedStage.FlatMapStep(
                    innerRange.getStart(), innerRange.getEnd(), fmParamSlot));
            } else if (stage instanceof StageIR.Filter zipFilter && elemSynth == SynthRec.ZIP) {
                Hash kv = zipKvPredicate(zipFilter.getP());
                if (kv == null) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: filter over a zip is not a {k, v} predicate");
                    return false;
                }
                if (dbg) System.err.println("[chain-canon-emit] {k, v} predicate called per zipped pair");
                // With captures the lambda itself rides in `cmpRhsNode` (unused in this
                // mode) so the loop's prologue can build the closure once.
                classifiedStages.add(new ClassifiedStage.FilterStep(new FilterPeel(
                    null, 0L, null, null, 0L,
                    zipFilter.getP().getCaptures().isEmpty() ? null : zipFilter.getP(),
                    kv, /*callScalarABI=*/ false, /*callFieldName=*/ null,
                    /*innerXs=*/ null, zipPairNames(zipFilter.getP()))));
            } else if (stage instanceof StageIR.Filter filterStage) {
                var predShape = classifyUnaryPredicateLambda(filterStage.getP(), language);
                if (predShape == null) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable filter lambda");
                    return false;
                }
                classifiedStages.add(new ClassifiedStage.FilterStep(new FilterPeel(
                    predShape.preOp, predShape.preRhs, predShape.preRhsNode,
                    predShape.cmpOp, predShape.cmpRhs, predShape.cmpRhsNode,
                    predShape.callHash, predShape.callScalarABI, predShape.callFieldName,
                    /*innerXs=*/ null)));
            } else if (stage instanceof StageIR.Take takeStage) {
                classifiedStages.add(new ClassifiedStage.TakeStep(takeStage.getN()));
            } else if (stage instanceof StageIR.Drop dropStage) {
                classifiedStages.add(new ClassifiedStage.DropStep(dropStage.getN()));
            } else if (stage instanceof StageIR.TakeWhile twStage) {
                var predShape = classifyUnaryPredicateLambda(twStage.getP(), language);
                if (predShape == null) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable take_while lambda");
                    return false;
                }
                classifiedStages.add(new ClassifiedStage.TakeWhileStep(new FilterPeel(
                    predShape.preOp, predShape.preRhs, predShape.preRhsNode,
                    predShape.cmpOp, predShape.cmpRhs, predShape.cmpRhsNode,
                    predShape.callHash, predShape.callScalarABI, predShape.callFieldName,
                    /*innerXs=*/ null)));
            } else if (stage instanceof StageIR.DropWhile dwStage) {
                var predShape = classifyUnaryPredicateLambda(dwStage.getP(), language);
                if (predShape == null) {
                    if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable drop_while lambda");
                    return false;
                }
                classifiedStages.add(new ClassifiedStage.DropWhileStep(new FilterPeel(
                    predShape.preOp, predShape.preRhs, predShape.preRhsNode,
                    predShape.cmpOp, predShape.cmpRhs, predShape.cmpRhsNode,
                    predShape.callHash, predShape.callScalarABI, predShape.callFieldName,
                    /*innerXs=*/ null)));
            } else {
                // A STAGE THIS CHAIN DOES NOT RECOGNISE MUST DECLINE, NOT
                // VANISH. Without this branch an unmatched StageIR variant is
                // simply never added to `classifiedStages`, so the stage
                // disappears from the pipeline and the loop computes a
                // different function than the program wrote — a wrong answer
                // where a refusal costs only speed. PERF-LOG records that shape
                // as BUG 42, "a stage nobody wrote".
                //
                // Every variant is handled above today, so this is unreachable
                // now and exists for the NEXT one: whoever adds a StageIR gets
                // a fallback to the real pipeline instead of silent corruption.
                if (dbg) System.err.println("[chain-canon-emit] reject: no classifier for stage "
                        + stage.getClass().getSimpleName());
                return false;
            }
        }
        java.util.Collections.reverse(classifiedStages);
        boolean hasStages = !classifiedStages.isEmpty();

        // ── Phase 4c: classify source ──
        NodeIR rangeStart = null, rangeEnd = null, rangeStep = null;
        NodeIR rawXsExpr = null;
        NodeIR rawListExpr = null;
        // Held apart from rawXsExpr deliberately. A bytes source has exactly
        // ONE legal destination here — BuiltinSumBytes — and must reach
        // neither the Builtin*Seq / FusedLongPipeline fast paths (which need a
        // real MezzeSeq and crash on anything else) nor the generic fused
        // loop, which was MEASURED slower than BytesNatives.fold. Those all
        // key on rawXsExpr / rawListExpr, so keeping bytes out of those two
        // names is what keeps it out of those paths.
        NodeIR rawBytesExpr = null;
        // A deque / set / sorted set walked through a chunked cursor (SourceIR.RawCursor): only the generic
        // loop takes it, so it is kept out of rawXsExpr / rawListExpr like bytes is.
        NodeIR rawCursorExpr = null;
        boolean rawCursorPairs = false;
        boolean isSumSink = sinkMode instanceof FusedSinkMode.Accumulate a
                && !a.ignoreElement() && a.op() == InlineOp.ADD
                && a.elemOp() == null  // exclude compound folds (e.g. acc + x*x)
                && a.initExpr() instanceof LongLitIR;  // exclude SumFloat (double init)
        if (chain.getSource() instanceof SourceIR.RangeSeq rangeSrc) {
            rangeStart = rangeSrc.getStart();
            rangeEnd = rangeSrc.getEnd();
        } else if (chain.getSource() instanceof SourceIR.RangeStepSeq stepSrc) {
            rangeStart = stepSrc.getStart();
            rangeEnd = stepSrc.getEnd();
            rangeStep = stepSrc.getStep();
        } else if (chain.getSource() instanceof SourceIR.RawSeq rawSrc) {
            rawXsExpr = rawSrc.getXs();
        } else if (chain.getSource() instanceof SourceIR.RawList rawListSrc) {
            rawListExpr = rawListSrc.getXs();
        } else if (chain.getSource() instanceof SourceIR.RawBytes rawBytesSrc) {
            rawBytesExpr = rawBytesSrc.getXs();
        } else if (chain.getSource() instanceof SourceIR.RawCursor rawCursorSrc) {
            rawCursorExpr = rawCursorSrc.getXs();
            rawCursorPairs = rawCursorSrc.getPairs();
        } else {
            // Opaque source — the runtime value could be Seq, List, Deque, etc.
            // BuiltinSumLongSeq only handles MezzeSeq; passing other types
            // crashes with UnsupportedSpecializationException.  Bail so the
            // unfused native dispatch runs instead.
            if (dbg) System.err.println("[chain-canon-emit] reject: unhandled source/sink combo");
            return false;
        }

        // ── Fast paths — skip the generic loop for simple builtins ──
        if (sinkMode instanceof FusedSinkMode.Accumulate a && !a.ignoreElement()) {
            // #427 fast path: ADD folder over range with no stages → BuiltinSumRangeLong.
            // Guard: init must be a long literal (not double) — SumFloat must not take this path.
            //
            // And the folder must have NO element transform. BuiltinSumRangeLong sums the
            // range itself, so a compound folder's per-element op has nowhere to go here:
            // `fold(0, {acc, x} -> acc + x * 3)` over 1..5 returned 10, the plain sum, with
            // the `* 3` silently dropped. Its sibling branch below already guards this (via
            // isSumSink, which tests elemOp); this one was missing the same test.
            if (rangeStart != null && rangeStep == null && a.op() == InlineOp.ADD && !hasStages
                    && a.elemOp() == null
                    && a.initExpr() instanceof LongLitIR) {
                b.beginBuiltinSumRangeLong();
                  emitNode(rangeStart, b, argCount, localMap);
                  emitNode(rangeEnd,   b, argCount, localMap);
                  emitNode(a.initExpr(), b, argCount, localMap);
                b.endBuiltinSumRangeLong();
                if (dbg) System.err.println("[chain-canon-emit] emitted BuiltinSumRangeLong");
                return true;
            }
            // Sum over RawSeq with no stages → BuiltinSumLongSeq.
            // GUARD: BuiltinSumLongSeq (SeqSumLongScalarNode) starts from a
            // hard-coded `long acc = 0` and only accumulates Long/Integer
            // elements — it never reads the fold's `init` and silently drops
            // Float/double elements. So it is only correct when the init is
            // exactly the long identity `0`. For a non-zero init (drops the
            // init → wrong total) or a Float fold (double init/elements read
            // as 0 → returns 0.0), fall through to the generic emitFusedLoop,
            // which threads init and dispatches the add polymorphically.
            boolean longZeroInit = a.initExpr() instanceof LongLitIR ll
                    && ll.getValue() == 0L;
            // ON THE JVM THIS "FAST PATH" IS THE SLOW ONE. The node is a scalar loop,
            // chosen because a native image has no vector intrinsic; the generic path
            // below reaches the long pipeline, which vectorises. MEASURED 2026-12-18,
            // `bench/cases/collfold`, 200 000 Ints: `fold { init = 0, acc + x }` (which
            // FoldToSumRewriter turns into this sum) 487 ps/elem, the same fold with
            // `init = 1` (which cannot take this branch) 110. A plain sum was 4.4x
            // slower than a fold doing the same additions. So: native image only.
            if (rawXsExpr != null && isSumSink && !hasStages && longZeroInit
                    && com.oracle.truffle.api.TruffleOptions.AOT) {
                b.beginBuiltinSumLongSeq();
                  emitNode(rawXsExpr, b, argCount, localMap);
                b.endBuiltinSumLongSeq();
                if (dbg) System.err.println("[chain-canon-emit] emitted BuiltinSumLongSeq (RawSeq+Sum)");
                return true;
            }
            // The bytes twin, and the ONLY shape a bytes source may fuse into.
            // Same guards as its seq peer: a zero long init, no stages, and a
            // plain ADD folder with no element transform — i.e. exactly the
            // fold whose callback BuiltinSumBytes can delete rather than call.
            if (rawBytesExpr != null && isSumSink && !hasStages && longZeroInit) {
                b.beginBuiltinSumBytes();
                  emitNode(rawBytesExpr, b, argCount, localMap);
                b.endBuiltinSumBytes();
                recordFusedEmit("BuiltinSumBytes");
                if (dbg) System.err.println("[chain-canon-emit] emitted BuiltinSumBytes (RawBytes+Sum)");
                return true;
            }
            // No RawList twin of the branch above: BuiltinSumLongSeq takes a Seq,
            // and converting a List to one (ListToLongSeq) copied every element —
            // slower than the fold it served. A zero-init Int fold over a List takes
            // FusedLongPipeline below, which walks the cells.
        }

        // ── Phase 4d-fast: try FusedLongPipeline / FusedLongRangePipeline ──
        // Also enter FLP when the fold body has a compound element transform
        // (e.g. acc + x*x) — the element op is injected as a virtual map stage.
        boolean hasFoldElemTransform = sinkMode instanceof FusedSinkMode.Accumulate a2
                && a2.elemOp() != null;
        boolean hasShortCircuitSink = sinkMode instanceof FusedSinkMode.ShortCircuit;
        boolean hasReduceSink = sinkMode instanceof FusedSinkMode.ReduceOpt;
        // BUG 8: a Materialize sink (`to_seq` / `to_list`) is TYPE-PRESERVING — it
        // says nothing about the element type, unlike every other sink here (sum,
        // a numeric fold, a reduce with a long op), which only make sense over
        // numbers. On its own it therefore admitted a seq of records into
        // FusedLongPipeline, whose loop reads each element as
        // `((Number) raw).longValue()`: `sorted_set::from_seq { xs = [records] }`
        // then `to_seq` died with "MezzeRecord cannot be cast to Number".
        //
        // With STAGES present the pipeline is constrained back to numbers —
        // tryBuildFusedLongPipeline rejects any stage whose operand is not a long
        // literal — so the sink is only unsafe when it stands alone. Requiring a
        // stage makes this term redundant with `hasStages` and is deliberately
        // written that way: the condition should read as "a Materialize sink is
        // not by itself a reason to fuse".
        boolean hasMaterializeSink = sinkMode instanceof FusedSinkMode.Materialize && hasStages;
        // S-12: a LIST source is not by itself evidence the elements are numbers —
        // the same thing BUG 8 established one line above for a Materialize sink, and
        // this term let that sink back in through the side door. FLP's loop reads
        // every element as `((Number) raw).longValue()`, so admitting a list source
        // on its own sent `list::to_seq { xs = ["a","b"] }` and
        // `seq::size { xs = list::to_seq { xs = [1.5, 2.5] } }` straight into it.
        //
        // The symptom was `UnsupportedSpecializationException: ListToLongSeq_Node:
        // [List(a, b)], [MezzeCons]` — the conversion refusing a non-long backing one
        // step before the cast that would have failed anyway. Generalising THAT
        // conversion only buys a ClassCastException from deeper in the loop; the
        // wrong decision is here.
        //
        // Requiring a stage is BUG 8's own remedy, applied to the source: a stage is
        // rejected unless its operands are long literals, so a surviving stage is the
        // evidence the source cannot supply. Enumerating "safe" sinks instead was
        // tried and is where this went wrong twice — Materialize was excluded and
        // Count walked in, because neither reads an element at all.
        //
        // The other evidence is the element TYPE, which a plain fold carries on its
        // folder: the compiler gives each lambda parameter the slot kind of its
        // solved type, so a folder whose two parameters are both LONG proves the
        // accumulator and the element are both Int — and every Int list is
        // long-backed — MezzeLongCons cells, which FLP walks in place. That is
        // what keeps a no-stages fold over a list on FLP (#194); without it the
        // fold ran the generic loop, as it does for a Float, record or variable
        // element.
        //
        // The same evidence admits a plain Int fold over a SEQ, which otherwise ran
        // the generic loop too — JIT-compiled, so its first call over 1M elements
        // took ~40-75ms where this pipeline is fast from the start.
        boolean foldOverInts = folderProvesLongElements(chain.getSink());
        boolean hasListSource = rawListExpr != null && (hasStages || foldOverInts);
        boolean seqFoldOverInts = rawXsExpr != null && foldOverInts;
        if (hasStages || hasListSource || seqFoldOverInts || hasFoldElemTransform || hasShortCircuitSink || hasReduceSink || hasMaterializeSink) {
            var flp = tryBuildFusedLongPipeline(classifiedStages, sinkMode);
            if (flp != null) {
                if (rangeStart != null && rangeStep == null) {
                    // Range source (step=1) → FusedLongRangePipeline (no seq allocation at all)
                    b.beginFusedLongRangePipeline(flp.config, flp.extraOps, flp.extraLits);
                      emitNode(rangeStart, b, argCount, localMap);             // child 0: start
                      emitNode(rangeEnd,   b, argCount, localMap);             // child 1: end
                      emitFLPOperand(flp.mapLit, flp.mapNode, b, argCount, localMap);
                      emitFLPOperand(flp.filterPreLit, flp.filterPreNode, b, argCount, localMap);
                      emitFLPOperand(flp.filterCmpLit, flp.filterCmpNode, b, argCount, localMap);
                      emitFLPOperand(flp.sinkPredPreLit, flp.sinkPredPreNode, b, argCount, localMap);
                      emitFLPOperand(flp.sinkPredCmpLit, flp.sinkPredCmpNode, b, argCount, localMap);
                      emitFLPOperand(flp.foldInitLit, flp.foldInitNode, b, argCount, localMap);
                      emitFLPOperand(flp.takeLimitLit, flp.takeLimitNode, b, argCount, localMap);
                    b.endFusedLongRangePipeline();
                    // The range pipeline had no test seam, so a value test could
                    // not tell a correct FUSION from a correct FALLBACK — which is
                    // the only thing worth asserting about a stage rewrite.
                    recordFusedEmit(flp.extraOps != 0
                            ? "FusedLongRangePipeline+extraMaps"
                            : "FusedLongRangePipeline");
                    if (dbg) System.err.println("[chain-canon-emit] emitted FusedLongRangePipeline ("
                            + sinkMode.getClass().getSimpleName() + ", " + classifiedStages.size() + " stages)");
                    return true;
                } else if (rawXsExpr != null) {
                    // Seq source → FusedLongPipeline (existing path)
                    emitFLP(flp, rawXsExpr, b, argCount, localMap);
                    recordFusedEmit("FusedLongPipeline(Seq)");
                    if (dbg) System.err.println("[chain-canon-emit] emitted FusedLongPipeline ("
                            + sinkMode.getClass().getSimpleName() + ", " + classifiedStages.size() + " stages)");
                    return true;
                } else if (rawListExpr != null) {
                    // List source → FusedLongPipeline over the cells themselves.
                    // It used to convert to a long-backed Seq first; that copy
                    // cost more than the fold (1M Ints, native: ~12ms through the
                    // copy, ~6ms for the generic loop, less again walking cells).
                    emitFLP(flp, rawListExpr, b, argCount, localMap);
                    recordFusedEmit("FusedLongPipeline(List)");
                    if (dbg) System.err.println("[chain-canon-emit] emitted FusedLongPipeline(List) ("
                            + sinkMode.getClass().getSimpleName() + ", " + classifiedStages.size() + " stages)");
                    return true;
                }
            }
        }

        // Past this point every remaining path runs emitFusedLoop, which knows
        // nothing about a fold's element transform and would silently drop it:
        // `map(x -> x + 1)` ahead of `fold(0, {acc, x} -> acc + x * 3)` returned
        // the unmultiplied sum. Refuse, and FusedChainIR's fallback runs the real
        // folder. (The pipeline carries one map stage, which the explicit map
        // already holds, so there is nowhere to fuse this to.)
        if (sinkMode instanceof FusedSinkMode.Accumulate ca && ca.elemOp() != null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: compound folder needs the"
                    + " map stage an explicit map already holds");
            return false;
        }

        // ── Phase 4c-runtime: element kind known only at run time ──
        // A plain fold whose accumulator is statically an Int, over elements whose
        // type is still a variable: `{ xs } -> list::fold_left { xs = xs, init = 10,
        // f = {acc, x} -> acc + x }` generalises x over every 'a with
        // `NumAdd 'a for Int having 'out = Int` — Int and Nat today, and any type an
        // impl added later in another module. The type cannot say the elements are
        // longs; the value can. So test the VALUE: a long-backed list or seq takes
        // the long pipeline, anything else the generic loop. Only for a source that
        // is a plain read, so testing it and then iterating it reads it twice for
        // free. Unannotated, such a fold used to run ~10x slower than annotated.
        NodeIR checkedSrc = rawListExpr != null ? rawListExpr : rawXsExpr;
        if (!hasStages && checkedSrc != null && isPlainRead(checkedSrc)
                && chain.getSink() instanceof SinkIR.Fold
                && sinkMode instanceof FusedSinkMode.Accumulate acc
                && !acc.ignoreElement() && isStaticallyLong(acc.initExpr())) {
            var flp = tryBuildFusedLongPipeline(classifiedStages, sinkMode);
            if (flp != null) {
                b.beginConditional();
                  b.beginIsLongBacked();
                    emitNode(checkedSrc, b, argCount, localMap);
                  b.endIsLongBacked();
                  emitFLP(flp, checkedSrc, b, argCount, localMap);
                  emitFusedLoop(classifiedStages, rangeStart, rangeEnd, rangeStep, rawXsExpr,
                          rawListExpr, null, false, sinkMode, b, argCount, localMap);
                b.endConditional();
                recordFusedEmit("IsLongBacked?FusedLongPipeline:FusedLoop");
                if (dbg) System.err.println("[chain-canon-emit] emitted IsLongBacked ? FusedLongPipeline : fused loop");
                return true;
            }
        }

        // A bytes source that did not reach BuiltinSumBytes above must NOT
        // continue into the generic loop. MEASURED: fusing a bytes fold into
        // it costs more than `BytesNatives.fold`, which is already a tight
        // loop on the scalar-ABI bypass — 13 492 ps/elem against 11 256 on
        // `fuseall` kernel 8, and the emitter's own "(Accumulate, 0 stages)"
        // says why. Refusing here drops the chain to its fallback, which is
        // the native call.
        if (rawBytesExpr != null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: bytes source outside BuiltinSumBytes");
            return false;
        }

        // ── Phase 4d: emit the generic fused loop (fallback) ──
        emitFusedLoop(classifiedStages, rangeStart, rangeEnd, rangeStep, rawXsExpr,
                rawListExpr, rawCursorExpr, rawCursorPairs, sinkMode, b, argCount, localMap);
        recordFusedEmit(rawCursorExpr != null ? "FusedLoop(Cursor)" : "FusedLoop");
        if (dbg) System.err.println("[chain-canon-emit] emitted fused loop ("
                + sinkMode.getClass().getSimpleName() + ", " + classifiedStages.size() + " stages)");
        return true;
    }

    /**
     * FusedLongPipeline emit specification. {@code config} is the packed
     * int that becomes a {@code @ConstantOperand}. Each numeric operand
     * has a {@code lit} value (used when {@code node} is null) and an
     * optional {@code node} (emitted as a dynamic child when non-null).
     */
    private static final class FLPSpec {
        final int config;
        /** Map stages TWO AND LATER: ops packed 5 bits each, literals beside. */
        final int extraOps;
        final long[] extraLits;
        final long mapLit;           final NodeIR mapNode;
        final long filterPreLit;     final NodeIR filterPreNode;
        final long filterCmpLit;     final NodeIR filterCmpNode;
        final long sinkPredPreLit;   final NodeIR sinkPredPreNode;
        final long sinkPredCmpLit;   final NodeIR sinkPredCmpNode;
        final long foldInitLit;      final NodeIR foldInitNode;
        final long takeLimitLit;     final NodeIR takeLimitNode;
        FLPSpec(int config, int extraOps, long[] extraLits,
                long mapLit, NodeIR mapNode,
                long filterPreLit, NodeIR filterPreNode,
                long filterCmpLit, NodeIR filterCmpNode,
                long sinkPredPreLit, NodeIR sinkPredPreNode,
                long sinkPredCmpLit, NodeIR sinkPredCmpNode,
                long foldInitLit, NodeIR foldInitNode,
                long takeLimitLit, NodeIR takeLimitNode) {
            this.config = config;
            this.extraOps = extraOps;
            this.extraLits = extraLits;
            this.mapLit = mapLit;               this.mapNode = mapNode;
            this.filterPreLit = filterPreLit;   this.filterPreNode = filterPreNode;
            this.filterCmpLit = filterCmpLit;   this.filterCmpNode = filterCmpNode;
            this.sinkPredPreLit = sinkPredPreLit; this.sinkPredPreNode = sinkPredPreNode;
            this.sinkPredCmpLit = sinkPredCmpLit; this.sinkPredCmpNode = sinkPredCmpNode;
            this.foldInitLit = foldInitLit;     this.foldInitNode = foldInitNode;
            this.takeLimitLit = takeLimitLit;   this.takeLimitNode = takeLimitNode;
        }
    }

    /** Emit a FLP operand: if node is non-null, emit the expression tree;
     *  otherwise emit a LoadConstant with the literal value. */
    private void emitFLPOperand(long lit, NodeIR node,
                                MezzeBytecodeRootNodeGen.Builder b,
                                int argCount,
                                BytecodeLocal[] localMap) {
        if (node != null) {
            emitNode(node, b, argCount, localMap);
        } else {
            b.emitLoadConstant(lit);
        }
    }

    /**
     * Try to build a FusedLongPipeline spec for the classified stages +
     * sink. Returns an {@link FLPSpec} or null if the pipeline can't be
     * expressed as inline long ops. Accepts both compile-time constant
     * operands (LongLitIR) and runtime expressions (any NodeIR that
     * evaluates to long).
     */
    private FLPSpec tryBuildFusedLongPipeline(
            java.util.List<ClassifiedStage> stages, FusedSinkMode mode) {
        if (mode instanceof FusedSinkMode.CallEach) return null;
        // The folder is a call, so there is no inline long op sequence to build.
        if (mode instanceof FusedSinkMode.AccumulateCall) return null;

        int mapOp = -1; long mapLit = 0; NodeIR mapNode = null;
        boolean selfMap = false; boolean filterFirst = false;
        int filterPreOp = -1; long filterPreLit = 0; NodeIR filterPreNode = null;
        int filterCmpOp = -1; long filterCmpLit = 0; NodeIR filterCmpNode = null;
        // Take stage support: at most one take, and it must come BEFORE any
        // filter stage so we can implement it as a simple iteration-count clamp.
        boolean hasTake = false; long takeLimitLit = 0; NodeIR takeLimitNode = null;
        // Track whether we've seen a filter before a map (for stage ordering).
        boolean seenFilter = false;
        // A filter that came AFTER a map: it would sit between that map and any
        // later one, which the single extras block cannot express.
        boolean filterAfterMap = false;
        // Map stages two and later: ops packed into an int (so they stay PE
        // constants and the arithmetic folds), literals in a parallel list.
        int extraOps = 0;
        java.util.List<Long> extraLits = new java.util.ArrayList<>();

        for (ClassifiedStage stage : stages) {
            if (stage instanceof ClassifiedStage.MapInline mi) {
                if (mapOp < 0) {
                    // The FIRST map keeps the config slot and its bytecode child,
                    // so the single-map case — runtime operand and vectorised path
                    // included — is exactly what it was.
                    mapOp = mi.op().ordinal();
                    // If we saw a filter before this map, the filter goes first.
                    if (seenFilter) filterFirst = true;
                    selfMap = mi.selfOp();
                    if (!selfMap && mi.rhsNode() != null && !(mi.rhsNode() instanceof LongLitIR)) {
                        mapNode = mi.rhsNode();
                    } else if (!selfMap) {
                        mapLit = mi.rhsLit();
                    }
                } else {
                    // A FURTHER map goes in the extras table. This used to be
                    // `return null`, which dropped the pipeline to the generic
                    // bytecode loop at 7.7x — see flpApplyExtraMaps.
                    //
                    // The extras all run TOGETHER, immediately after the primary
                    // map, so every map must be on the same side of the filter.
                    // A filter BETWEEN two maps cannot be expressed and is
                    // refused; a filter before ALL of them is `filterFirst`, and
                    // after all of them is the default.
                    if (filterAfterMap) return null;
                    // A dynamic operand needs a bytecode child and the emitter's
                    // child list is fixed, so only a literal (or a self op, which
                    // needs no operand at all) can ride in the table.
                    if (!mi.selfOp() && mi.rhsNode() != null
                            && !(mi.rhsNode() instanceof LongLitIR)) return null;
                    if (extraLits.size() >= MezzeBytecodeRootNode.FLP_MAX_EXTRA_MAPS) return null;
                    extraOps = MezzeBytecodeRootNode.flpPackExtraMap(
                            extraOps, extraLits.size(), mi.op().ordinal(), mi.selfOp());
                    extraLits.add(mi.selfOp() ? 0L : mi.rhsLit());
                }
            } else if (stage instanceof ClassifiedStage.FilterStep fs) {
                if (filterCmpOp >= 0) return null;
                seenFilter = true;
                if (mapOp >= 0) filterAfterMap = true;
                FilterPeel fp = fs.peel();
                if (fp.callHash() != null) return null;
                if (fp.preOp() != null) {
                    filterPreOp = fp.preOp().ordinal();
                    if (fp.preRhsNode() != null && !(fp.preRhsNode() instanceof LongLitIR)) {
                        filterPreNode = fp.preRhsNode();
                    } else {
                        filterPreLit = fp.preRhs();
                    }
                }
                if (fp.cmpOp() != null) {
                    filterCmpOp = fp.cmpOp().ordinal();
                    if (fp.cmpRhsNode() != null && !(fp.cmpRhsNode() instanceof LongLitIR)) {
                        filterCmpNode = fp.cmpRhsNode();
                    } else {
                        filterCmpLit = fp.cmpRhs();
                    }
                }
            } else if (stage instanceof ClassifiedStage.TakeStep ts) {
                if (hasTake) return null;          // only one take supported
                if (seenFilter) return null;       // take-after-filter needs counter, not supported
                hasTake = true;
                if (ts.n() instanceof LongLitIR lit) {
                    takeLimitLit = lit.getValue();
                } else {
                    takeLimitNode = ts.n();
                }
            } else {
                return null;
            }
        }

        int sinkKind;
        int foldOp = -1; long foldInitLit = 0; NodeIR foldInitNode = null;
        int sinkPredPreOp = -1; long sinkPredPreLit = 0; NodeIR sinkPredPreNode = null;
        int sinkPredCmpOp = -1; long sinkPredCmpLit = 0; NodeIR sinkPredCmpNode = null;

        if (mode instanceof FusedSinkMode.Accumulate a) {
            sinkKind = a.ignoreElement()
                    ? MezzeBytecodeRootNode.FLP_SINK_COUNT
                    : MezzeBytecodeRootNode.FLP_SINK_SUM;
            foldOp = a.op().ordinal();
            if (a.initExpr() instanceof LongLitIR lit) {
                foldInitLit = lit.getValue();
            } else {
                foldInitNode = a.initExpr();
            }
            // Compound fold body decomposition: if the fold lambda has an
            // element pre-transform (e.g. acc + x*x → elemOp=MUL, elemSelfOp)
            // and no explicit Map stage was in the pipeline, inject it as the map.
            if (a.elemOp() != null) {
                // THIS TRANSFORM BELONGS TO THE SINK -- in `acc + x * x` the square
                // is part of the fold, not a stage -- so it runs LAST: after every
                // map, and after every filter.
                //
                // A filter that came after a map would have to sit between the maps
                // and this, which the single extras block cannot express.
                if (filterAfterMap) return null;
                // AND AFTER THE FILTER. `filterFirst` means exactly "the filter goes
                // before the map", which is the order this needs. When an explicit
                // map preceded the filter, `filterAfterMap` above already refused;
                // when the filter came first it is already set; and when there is no
                // map at all it is false only because the branch that sets it never
                // ran -- which was BUG 42: `filter(x > 5).fold(0, {acc,x} -> acc+x*x)`
                // over 0..10 filtered on `x * x > 5` and returned 280 where the
                // explicit-map spelling returns 230.
                if (filterCmpOp >= 0) filterFirst = true;
                if (mapOp < 0 && extraOps == 0) {
                    // The primary slot is free. Keep this path: it is the only one
                    // that can take a DYNAMIC rhs, which arrives as a node (already
                    // lifted to the enclosing frame) and is emitted as a child.
                    mapOp = a.elemOp().ordinal();
                    selfMap = a.elemSelfOp();
                    if (!selfMap) {
                        if (a.elemRhsNode() != null) mapNode = a.elemRhsNode();
                        else mapLit = a.elemRhs();
                    }
                } else {
                    // AN EXPLICIT MAP HOLDS THE SLOT, so the transform appends as the
                    // LAST map stage -- which is where it belongs anyway.
                    //
                    // This used to `return null`, and that did not merely decline the
                    // fast path: the chain then hit the blanket refusal below and fell
                    // back to the REAL folder, unfused. `bench/cases/foldshape` at
                    // n=2e7 measured the result at 14 024 ps/elem with 80 young
                    // collections -- against 726 for the SAME pipeline with a DEEPER
                    // body, which is not the "acc OP f(x)" shape at all and so takes
                    // the generic loop's inline tree. A one-op transform was 19x
                    // slower than a two-op one, a cliff pointing the wrong way.
                    //
                    // No algebra is involved: the transform is applied to the element
                    // after the maps, exactly as written. (Reassociating is NOT
                    // available here -- `acc + x * 2 - 1` parses as `(acc + x*2) - 1`,
                    // and `Int` overflow RAISES, so moving the subtraction across the
                    // accumulator changes WHICH operation overflows. That shape keeps
                    // the tree.)
                    if (!a.elemSelfOp() && a.elemRhsNode() != null) return null;
                    if (extraLits.size() >= MezzeBytecodeRootNode.FLP_MAX_EXTRA_MAPS) return null;
                    extraOps = MezzeBytecodeRootNode.flpPackExtraMap(
                            extraOps, extraLits.size(), a.elemOp().ordinal(), a.elemSelfOp());
                    extraLits.add(a.elemSelfOp() ? 0L : a.elemRhs());
                }
            }
        } else if (mode instanceof FusedSinkMode.ShortCircuit sc) {
            sinkKind = switch (sc.kind()) {
                case ANY -> MezzeBytecodeRootNode.FLP_SINK_ANY;
                case ALL -> MezzeBytecodeRootNode.FLP_SINK_ALL;
                case FIND -> MezzeBytecodeRootNode.FLP_SINK_FIND;
                case NONE -> MezzeBytecodeRootNode.FLP_SINK_NONE;
                case FIND_INDEX -> -1; // Not supported in FLP
            };
            if (sinkKind < 0) return null;
            FilterPeel sp = sc.predPeel();
            if (sp.callHash() != null) return null;
            sinkPredPreOp = sp.preOp() != null ? sp.preOp().ordinal() : -1;
            sinkPredCmpOp = sp.cmpOp() != null ? sp.cmpOp().ordinal() : -1;
            if (sp.preRhsNode() != null && !(sp.preRhsNode() instanceof LongLitIR)) {
                sinkPredPreNode = sp.preRhsNode();
            } else {
                sinkPredPreLit = sp.preRhs();
            }
            if (sp.cmpRhsNode() != null && !(sp.cmpRhsNode() instanceof LongLitIR)) {
                sinkPredCmpNode = sp.cmpRhsNode();
            } else {
                sinkPredCmpLit = sp.cmpRhs();
            }
        } else if (mode instanceof FusedSinkMode.Materialize mat) {
            sinkKind = switch (mat.target()) {
                case SEQ -> MezzeBytecodeRootNode.FLP_SINK_TO_SEQ;
                case LIST -> MezzeBytecodeRootNode.FLP_SINK_TO_LIST;
            };
        } else if (mode instanceof FusedSinkMode.ReduceOpt red) {
            sinkKind = MezzeBytecodeRootNode.FLP_SINK_REDUCE;
            foldOp = red.op().ordinal();
            // foldInit is unused for reduce (acc = first element), but
            // the operand slot is still passed — 0 is harmless.
        } else {
            return null;
        }

        int config = MezzeBytecodeRootNode.flpPackConfig(
                sinkKind, mapOp, filterPreOp, filterCmpOp,
                sinkPredPreOp, sinkPredCmpOp, foldOp, selfMap, filterFirst, hasTake);
        long[] extras = extraLits.isEmpty()
                ? MezzeBytecodeRootNode.FLP_NO_EXTRA_MAPS
                : new long[extraLits.size()];
        for (int i = 0; i < extraLits.size(); i++) extras[i] = extraLits.get(i);
        return new FLPSpec(config, extraOps, extras,
                mapLit, mapNode, filterPreLit, filterPreNode,
                filterCmpLit, filterCmpNode,
                sinkPredPreLit, sinkPredPreNode,
                sinkPredCmpLit, sinkPredCmpNode,
                foldInitLit, foldInitNode,
                takeLimitLit, takeLimitNode);
    }

    /**
     * #417: map an {@link InlineOp} to the {@link com.mezze.datastructures.nodes.SeqReduceLongSIMDNode}
     * op ordinal, or -1 if the op isn't associative-reducible (e.g. SUB,
     * DIV, MOD, comparisons that produce bool). The compiler only routes
     * fold-fusion to SIMD when this returns a non-negative ordinal.
     */
    private static int mapToSimdOpLong(InlineOp op) {
        return switch (op) {
            case ADD -> com.mezze.datastructures.nodes.SeqReduceLongSIMDNode.OP_ADD;
            case MUL -> com.mezze.datastructures.nodes.SeqReduceLongSIMDNode.OP_MUL;
            // AND/OR here mean logical-and-of-longs, not bitwise; only
            // safe to SIMD-reduce for booleans-as-longs (0/1), which is
            // rare. Skip for now.
            default -> -1;
        };
    }

    /**
     * #407 helper: emit `<accSlot> <op> <xSlot>` using the same
     * BeginDirectXxx ops the {@link InlineBinaryOpIR} handler uses.
     * Kept in sync with that handler's switch.
     */
    private void emitInlineOpTwoLocals(InlineOp op,
                                       com.oracle.truffle.api.bytecode.BytecodeLocal a,
                                       com.oracle.truffle.api.bytecode.BytecodeLocal x,
                                       MezzeBytecodeRootNodeGen.Builder b) {
        switch (op) {
            case ADD -> { b.beginDirectAdd(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectAdd(); }
            case SUB -> { b.beginDirectSubtract(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectSubtract(); }
            case MUL -> { b.beginDirectMultiply(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectMultiply(); }
            case DIV -> { b.beginDirectDivide(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectDivide(); }
            case MOD -> { b.beginDirectModulo(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectModulo(); }
            case EQ  -> { b.beginDirectEqual(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectEqual(); }
            case NEQ -> { b.beginDirectNotEqual(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectNotEqual(); }
            case LT  -> { b.beginDirectLessThan(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectLessThan(); }
            case LE  -> { b.beginDirectLessThanOrEqual(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectLessThanOrEqual(); }
            case GT  -> { b.beginDirectGreaterThan(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectGreaterThan(); }
            case GE  -> { b.beginDirectGreaterThanOrEqual(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectGreaterThanOrEqual(); }
            case AND -> { b.beginDirectAnd(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectAnd(); }
            case OR  -> { b.beginDirectOr(); b.emitLoadLocal(a); b.emitLoadLocal(x); b.endDirectOr(); }
            default -> throw new IllegalStateException("emitInlineOpTwoLocals: unsupported op " + op);
        }
    }

    /**
     * #437 — emit the shared range-fused Block/While loop body. Both
     * {@link #tryEmitFusedFold} and the sum-sink path
     * ({@link #tryEmitBuiltinSeqReducer}) delegate here so map/filter
     * peel + range fusion share one code path.
     *
     * <p>Layout (semantics identical to the folder inline shape):
     * <pre>
     *   Block {
     *     i    = Estart
     *     end  = Eend
     *     acc  = Einit
     *     While (i < end) {
     *       x = i
     *       if (predOp(x, predRhsLit)) {              // if pred peeled
     *         x = x <mapperOp> mapperRhsLit           // if map peeled
     *         acc = acc <op> x
     *       }
     *       i = i + 1
     *     }
     *     acc
     *   }
     * </pre>
     * Peel data-flow order: predicate always sees the raw range element;
     * map runs after filter; fold step runs last on the mapped element.
     *
     * <p>Callers own the outer {@code beginBlock}/{@code endBlock} — this
     * helper emits only the interior (stores, while, final load).
     * @param initEmit — call it to emit the init value expression; use
     *                   a lambda to invoke {@link #emitNode} on any NodeIR,
     *                   or a direct {@code b.emitLoadLongConstant(0L)} for
     *                   the sum case.
     */
    private void emitRangeFusedLoop(MezzeBytecodeRootNodeGen.Builder b,
                                    int argCount,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal accSlot,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal iSlot,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                    NodeIR rangeStart, NodeIR rangeEnd,
                                    Runnable initEmit,
                                    InlineOp op,
                                    InlineOp mapperOp, long mapperRhsLit, NodeIR mapperRhsNode,
                                    Hash mapperCallHash,
                                    boolean mapperCallScalarABI,
                                    String mapperCallFieldName,
                                    FilterPeel filter) {
        var endSlot = b.createLocal();
        b.beginStoreLocal(iSlot);
        emitNode(rangeStart, b, argCount, localMap);
        b.endStoreLocal();
        b.beginStoreLocal(endSlot);
        emitNode(rangeEnd, b, argCount, localMap);
        b.endStoreLocal();
        b.beginStoreLocal(accSlot);
        initEmit.run();
        b.endStoreLocal();

        // #515 — loop-unroll gate. Env-controlled so we can A/B on/off:
        //   MEZZE_UNROLL=0 or 1   disable (scalar loop only)
        //   MEZZE_UNROLL=N        unroll factor N (default 2)
        // When unroll factor >= 2 we emit a main loop that runs N bodies
        // per trip (each on i+0..i+N-1), then a scalar tail loop for the
        // straggler <N iters. All bodies share the same predicate/mapper/
        // fold semantics; we only replicate to reduce loop overhead and
        // give the JIT wider ILP.
        int unroll = 2;
        String unrollEnv = System.getenv("MEZZE_UNROLL");
        if (unrollEnv != null) {
            try {
                int parsed = Integer.parseInt(unrollEnv.trim());
                if (parsed >= 0) unroll = parsed;
            } catch (NumberFormatException ignore) { /* keep default */ }
        }

        if (unroll >= 2) {
            // Compute end_unroll = end - (unroll - 1) so main loop only
            // runs when at least `unroll` iters remain.
            var endUnrollSlot = b.createLocal();
            b.beginStoreLocal(endUnrollSlot);
              b.beginDirectSubtract();
              b.emitLoadLocal(endSlot);
              b.emitLoadLongConstant((long)(unroll - 1));
              b.endDirectSubtract();
            b.endStoreLocal();

            // Main unrolled loop.
            b.beginWhile();
              b.beginDirectLessThan();
              b.emitLoadLocal(iSlot);
              b.emitLoadLocal(endUnrollSlot);
              b.endDirectLessThan();
              b.beginBlock();
                for (int k = 0; k < unroll; k++) {
                    emitFusedBodyAt(b, iSlot, xSlot, accSlot, (long) k,
                        op, mapperOp, mapperRhsLit, mapperRhsNode,
                        mapperCallHash, mapperCallScalarABI, mapperCallFieldName,
                        filter, argCount, localMap);
                }
                // i = i + unroll
                b.beginStoreLocal(iSlot);
                  b.beginDirectAdd();
                  b.emitLoadLocal(iSlot);
                  b.emitLoadLongConstant((long) unroll);
                  b.endDirectAdd();
                b.endStoreLocal();
              b.endBlock();
            b.endWhile();
        }

        // Scalar (tail) loop — also the sole loop when unroll < 2.
        b.beginWhile();
          b.beginDirectLessThan();
          b.emitLoadLocal(iSlot);
          b.emitLoadLocal(endSlot);
          b.endDirectLessThan();
          b.beginBlock();
            emitFusedBodyAt(b, iSlot, xSlot, accSlot, 0L,
                op, mapperOp, mapperRhsLit, mapperRhsNode,
                mapperCallHash, mapperCallScalarABI, mapperCallFieldName,
                filter, argCount, localMap);
            b.beginStoreLocal(iSlot);
              b.beginDirectAdd();
              b.emitLoadLocal(iSlot);
              b.emitLoadLongConstant(1L);
              b.endDirectAdd();
            b.endStoreLocal();
          b.endBlock();
        b.endWhile();
        b.emitLoadLocal(accSlot);
        if (System.getenv("MEZZE_FOLD_FUSE_DEBUG") != null) {
            System.err.println("[fold-fuse] emitted range-fused loop for op=" + op
                + " mapper=" + (mapperCallHash != null ? "CALL " + mapperCallHash.getHex().substring(0, 8) : mapperOp)
                + " pred=" + describeFilter(filter)
                + " unroll=" + unroll);
        }
    }

    /**
     * #515 — emit one fused body step for element i+offset:
     * <pre>
     *   xSlot = i + offset           (or just i, when offset == 0)
     *   if (pred(xSlot)) {
     *     xSlot = map(xSlot)
     *     acc   = acc <op> xSlot
     *   }
     * </pre>
     * Shared by both the unrolled main loop (offset 0..unroll-1) and the
     * scalar tail loop (offset 0). Predicate/mapper/fold operate on
     * xSlot exactly as in the un-unrolled emit — this is a semantics-
     * preserving replication.
     */
    private void emitFusedBodyAt(MezzeBytecodeRootNodeGen.Builder b,
                                 com.oracle.truffle.api.bytecode.BytecodeLocal iSlot,
                                 com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                 com.oracle.truffle.api.bytecode.BytecodeLocal accSlot,
                                 long offset,
                                 InlineOp op,
                                 InlineOp mapperOp, long mapperRhsLit, NodeIR mapperRhsNode,
                                 Hash mapperCallHash,
                                 boolean mapperCallScalarABI,
                                 String mapperCallFieldName,
                                 FilterPeel filter,
                                 int argCount,
                                 com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        // xSlot = i + offset  (offset==0 → xSlot = i)
        b.beginStoreLocal(xSlot);
          if (offset == 0L) {
              b.emitLoadLocal(iSlot);
          } else {
              b.beginDirectAdd();
              b.emitLoadLocal(iSlot);
              b.emitLoadLongConstant(offset);
              b.endDirectAdd();
          }
        b.endStoreLocal();

        if (filter != null) {
            b.beginIfThen();
              emitPredicateCheck(b, xSlot, filter, argCount, localMap);
              b.beginBlock();
                emitMapperStep(b, xSlot, mapperOp, mapperRhsLit, mapperRhsNode,
                    mapperCallHash, mapperCallScalarABI, mapperCallFieldName,
                    argCount, localMap);
                b.beginStoreLocal(accSlot);
                emitInlineOpTwoLocals(op, accSlot, xSlot, b);
                b.endStoreLocal();
              b.endBlock();
            b.endIfThen();
        } else {
            emitMapperStep(b, xSlot, mapperOp, mapperRhsLit, mapperRhsNode,
                mapperCallHash, mapperCallScalarABI, mapperCallFieldName,
                argCount, localMap);
            b.beginStoreLocal(accSlot);
            emitInlineOpTwoLocals(op, accSlot, xSlot, b);
            b.endStoreLocal();
        }
    }

    /**
     * #442 Day 9 — emit the map step inside the range-fused loop body.
     * Three cases:
     *   - No mapper: emit nothing (fold step reads xSlot directly).
     *   - Inline op form (mapperCallHash == null, mapperOp != null):
     *       xSlot = xSlot <mapperOp> mapperRhsLit
     *   - Call form (mapperCallHash != null):
     *       xSlot = user_fn(xSlot)
     *     Emitted as BDSL beginCallDirectN targeting the resolved
     *     CallTarget. Callee must be a pure single-arg function
     *     (isPureSingleArgCallee gate). Scalar-ABI (1 arg) is preferred;
     *     if the callee's ABI needs a record wrapper, we synthesize a
     *     one-field MakeRecord — but that allocs per iter, defeating
     *     the point. In practice, mono specializes to scalar-ABI when
     *     the callee is small and single-typed.
     */
    private void emitMapperStep(MezzeBytecodeRootNodeGen.Builder b,
                                com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                InlineOp mapperOp, long mapperRhsLit, NodeIR mapperRhsNode,
                                Hash mapperCallHash,
                                boolean mapperCallScalarABI,
                                String mapperCallFieldName,
                                int argCount,
                                com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        if (mapperCallHash != null) {
            var target = resolveCallTarget(mapperCallHash);
            if (target == null && language != null) {
                target = language.getOrMintUserStub(mapperCallHash, "fused_map_step");
            }
            if (target != null) {
                // #442 Day 9 fix — stage the arg through a fresh local before
                // the call. The naive `beginStoreLocal(xSlot); call(xSlot);
                // endStoreLocal` shape aliases the same slot as read source
                // AND write target across the call. For callees with their
                // own local slots, BDSL's frame model can shift storage
                // during the call, corrupting the arg-load. A fresh
                // `argCopy` local decouples the two roles: argCopy holds the
                // input value for the entire call duration, and xSlot is
                // stored to with the result. This is the general fix that
                // makes the peel correct for arbitrary user-fn callees.
                var argCopy = b.createLocal();
                b.beginStoreLocal(argCopy);
                  b.emitLoadLocal(xSlot);
                b.endStoreLocal();
                b.beginStoreLocal(xSlot);
                  emitCallOneArg(b, target, argCopy, mapperCallScalarABI, mapperCallFieldName);
                b.endStoreLocal();
                return;
            }
            // Fallthrough: hash didn't resolve and stub couldn't be minted —
            // emit nothing, xSlot stays as-is.
        }
        if (mapperOp != null) {
            // Inline op is safe as-is: the emitted op reads xSlot on the
            // BDSL stack, applies the op, produces a value. No callee =
            // no frame-slot aliasing risk.
            // #515 — mapperRhsNode wins over mapperRhsLit when non-null
            // (captured RHS lifted to outer-frame slot).
            b.beginStoreLocal(xSlot);
            emitInlineOpLocalRhs(mapperOp, xSlot, mapperRhsLit, mapperRhsNode,
                                 argCount, localMap, b);
            b.endStoreLocal();
        }
    }

    /**
     * #442 Day 9 — emit `target(xSlot)` in whichever ABI form the callsite
     * originally used. Result is left on the BDSL stack.
     *
     * <ul>
     *   <li>Scalar-ABI ({@code scalarABI == true, fieldName == null}):
     *       {@code beginCallDirectN(target); [ScalarABIMarker if !BDSL]; xSlot; endCallDirectN}
     *   </li>
     *   <li>Record-ABI ({@code scalarABI == false, fieldName != null}):
     *       {@code beginCallDirectN(target); MakeRecord{fieldName = xSlot}; endCallDirectN}
     *       — mimics what the original callsite emitted.
     *   </li>
     * </ul>
     */
    private void emitCallOneArg(MezzeBytecodeRootNodeGen.Builder b,
                                com.oracle.truffle.api.CallTarget target,
                                com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                boolean scalarABI,
                                String fieldName) {
        b.beginCallDirectN(target);
          if (scalarABI) {
              // Same marker rule as the generic CallDirect emit path:
              // AST callees need the marker to disambiguate scalar-ABI
              // 1-arg from record-ABI (arity==1 collision).
              if (!isBdslCallee(target)) {
                  b.emitLoadObjectConstant(
                      com.mezze.interpreter.nodes.function.ScalarABIMarker.INSTANCE);
              }
              b.emitLoadLocal(xSlot);
          } else {
              // Record-ABI: wrap xSlot in a one-field MakeRecord matching
              // the original callsite's field name. This is a per-iter
              // allocation; a proper fix would inline the callee body
              // (deforestation) instead of calling — but that's a larger
              // change; today's win is going from "not fused at all" to
              // "fused with one alloc per iter". Truffle EA often folds
              // the alloc when the callee reads the field once.
              b.beginMakeSingleFieldRecord(new String[] { fieldName });
                b.emitLoadLocal(xSlot);
              b.endMakeSingleFieldRecord();
          }
        b.endCallDirectN();
    }

    /** Debug: describe a FilterPeel as "null" | "cmpOp" | "preOp-then-cmpOp" | "CALL hash8". */
    private static String describeFilter(FilterPeel f) {
        if (f == null) return "null";
        if (f.callHash != null) return "CALL " + f.callHash.getHex().substring(0, 8);
        return f.preOp == null ? f.cmpOp.toString() : (f.preOp + "-then-" + f.cmpOp);
    }

    /**
     * Emit a predicate check that produces a Bool on the stack. For a
     * simple filter {@code x <cmpOp> lit}: emit that op. For a compound
     * {@code (x <preOp> lit1) <cmpOp> lit2}: emit
     * {@code (xSlot <preOp> preRhs) <cmpOp> cmpRhs} inline — no temporary
     * local needed since BDSL operations stack their results.
     */
    /** A short-circuit sink's predicate: over a zip's pair when the peel says so
     *  (a direct call with a two-field record), else the ordinary one-argument check. */
    private void emitSinkPredicate(MezzeBytecodeRootNodeGen.Builder b,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal zipSndLocal,
                                   FilterPeel peel, int argCount,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        if (peel.zipPair() == null) {
            emitPredicateCheck(b, xSlot, peel, argCount, localMap);
            return;
        }
        var target = resolveCallTarget(peel.callHash());
        if (target == null && language != null) {
            target = language.getOrMintUserStub(peel.callHash(), "fused_pair_pred");
        }
        b.beginCallDirectN(target);
          b.beginMakeRecord2(peel.zipPair());
            b.emitLoadLocal(xSlot);
            b.emitLoadLocal(zipSndLocal);
          b.endMakeRecord2();
        b.endCallDirectN();
    }

    private void emitPredicateCheck(MezzeBytecodeRootNodeGen.Builder b,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                    FilterPeel filter,
                                    int argCount,
                                    com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        if (filter.callHash != null) {
            // #442 Day 9 — call form: user_pred(xSlot) produces Bool on
            // the stack, becoming the IfThen condition. Emit CallDirectN
            // inline using xSlot directly — DO NOT stage through a
            // StoreLocal(argCopy) because emitPredicateCheck may be called
            // as the first child of an IfThen, and StoreLocal is a void
            // operation that the BDSL builder rejects at position 0 of
            // IfThen (which expects a value-producing condition child).
            var target = resolveCallTarget(filter.callHash);
            if (target == null && language != null) {
                target = language.getOrMintUserStub(filter.callHash, "fused_pred_check");
            }
            if (target != null) {
                emitCallOneArg(b, target, xSlot,
                    filter.callScalarABI, filter.callFieldName);
                return;
            }
            // Fallback: hash didn't resolve — emit constant true. Safer
            // than crashing; slightly wrong behavior at runtime (all
            // elements included). Gate should have prevented this.
            b.emitLoadObjectConstant(Boolean.TRUE);
            return;
        }
        if (filter.preOp == null) {
            // Simple: xSlot cmpOp cmpRhs.
            emitInlineOpLocalRhs(filter.cmpOp, xSlot, filter.cmpRhs, filter.cmpRhsNode,
                                 argCount, localMap, b);
        } else {
            // Compound: (xSlot preOp preRhs) cmpOp cmpRhs.
            emitCompareInnerRhs(b, filter.preOp, xSlot, filter.preRhs, filter.preRhsNode,
                                filter.cmpOp, filter.cmpRhs, filter.cmpRhsNode,
                                argCount, localMap);
        }
    }

    /**
     * Emit {@code (xSlot <preOp> preRhs) <cmpOp> cmpRhs} — the compound
     * predicate form. Structure the BDSL calls so the pre-op result is
     * the LHS operand of the comparison, and the cmpRhs literal is the
     * RHS operand.
     */
    private void emitCompareInnerLitLit(MezzeBytecodeRootNodeGen.Builder b,
                                        InlineOp preOp,
                                        com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                        long preRhs,
                                        InlineOp cmpOp, long cmpRhs) {
        switch (cmpOp) {
            case EQ  -> { b.beginDirectEqual(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectEqual(); }
            case NEQ -> { b.beginDirectNotEqual(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectNotEqual(); }
            case LT  -> { b.beginDirectLessThan(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectLessThan(); }
            case LE  -> { b.beginDirectLessThanOrEqual(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectLessThanOrEqual(); }
            case GT  -> { b.beginDirectGreaterThan(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectGreaterThan(); }
            case GE  -> { b.beginDirectGreaterThanOrEqual(); emitInlineOpLocalLit(preOp, xSlot, preRhs, b); b.emitLoadLongConstant(cmpRhs); b.endDirectGreaterThanOrEqual(); }
            default -> throw new IllegalStateException("emitCompareInnerLitLit: unsupported cmp " + cmpOp);
        }
    }

    /**
     * #515 — like {@link #emitCompareInnerLitLit} but each RHS may be
     * supplied as a {@link NodeIR} (typically {@link ReadLocalIR} of an
     * outer-frame capture slot). NodeIR wins over long when non-null.
     */
    private void emitCompareInnerRhs(MezzeBytecodeRootNodeGen.Builder b,
                                     InlineOp preOp,
                                     com.oracle.truffle.api.bytecode.BytecodeLocal xSlot,
                                     long preRhs, NodeIR preRhsNode,
                                     InlineOp cmpOp, long cmpRhs, NodeIR cmpRhsNode,
                                     int argCount,
                                     com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        Runnable emitPreOp = () -> emitInlineOpLocalRhs(preOp, xSlot, preRhs, preRhsNode,
                                                        argCount, localMap, b);
        Runnable emitCmpRhs = () -> {
            if (cmpRhsNode != null) emitNode(cmpRhsNode, b, argCount, localMap);
            else b.emitLoadLongConstant(cmpRhs);
        };
        switch (cmpOp) {
            case EQ  -> { b.beginDirectEqual(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectEqual(); }
            case NEQ -> { b.beginDirectNotEqual(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectNotEqual(); }
            case LT  -> { b.beginDirectLessThan(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectLessThan(); }
            case LE  -> { b.beginDirectLessThanOrEqual(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectLessThanOrEqual(); }
            case GT  -> { b.beginDirectGreaterThan(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectGreaterThan(); }
            case GE  -> { b.beginDirectGreaterThanOrEqual(); emitPreOp.run(); emitCmpRhs.run(); b.endDirectGreaterThanOrEqual(); }
            default -> throw new IllegalStateException("emitCompareInnerRhs: unsupported cmp " + cmpOp);
        }
    }

    /**
     * #437 — emit {@code local <op> long-literal}. Used by the range-fused
     * loop when a mapper `{x} -> x <op> lit` or predicate `{x} -> x <cmp> lit`
     * was peeled from xsExpr and needs to be inlined at each iteration.
     * Same op set as {@link #emitInlineOpTwoLocals}.
     */
    private void emitInlineOpLocalLit(InlineOp op,
                                      com.oracle.truffle.api.bytecode.BytecodeLocal x,
                                      long lit,
                                      MezzeBytecodeRootNodeGen.Builder b) {
        switch (op) {
            case ADD -> { b.beginDirectAdd(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectAdd(); }
            case SUB -> { b.beginDirectSubtract(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectSubtract(); }
            case MUL -> { b.beginDirectMultiply(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectMultiply(); }
            case DIV -> { b.beginDirectDivide(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectDivide(); }
            case MOD -> { b.beginDirectModulo(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectModulo(); }
            case EQ  -> { b.beginDirectEqual(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectEqual(); }
            case NEQ -> { b.beginDirectNotEqual(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectNotEqual(); }
            case LT  -> { b.beginDirectLessThan(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectLessThan(); }
            case LE  -> { b.beginDirectLessThanOrEqual(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectLessThanOrEqual(); }
            case GT  -> { b.beginDirectGreaterThan(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectGreaterThan(); }
            case GE  -> { b.beginDirectGreaterThanOrEqual(); b.emitLoadLocal(x); b.emitLoadLongConstant(lit); b.endDirectGreaterThanOrEqual(); }
            default -> throw new IllegalStateException("emitInlineOpLocalLit: unsupported op " + op);
        }
    }

    /**
     * #515 — like {@link #emitInlineOpLocalLit} but RHS may be a
     * {@link NodeIR} (typically {@link ReadLocalIR} on an outer-frame
     * capture slot). NodeIR wins over long when non-null.
     */
    private void emitInlineOpLocalRhs(InlineOp op,
                                      com.oracle.truffle.api.bytecode.BytecodeLocal x,
                                      long lit, NodeIR rhsNode,
                                      int argCount,
                                      com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap,
                                      MezzeBytecodeRootNodeGen.Builder b) {
        if (rhsNode == null) { emitInlineOpLocalLit(op, x, lit, b); return; }
        Runnable emitRhs = () -> emitNode(rhsNode, b, argCount, localMap);
        switch (op) {
            case ADD -> { b.beginDirectAdd(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectAdd(); }
            case SUB -> { b.beginDirectSubtract(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectSubtract(); }
            case MUL -> { b.beginDirectMultiply(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectMultiply(); }
            case DIV -> { b.beginDirectDivide(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectDivide(); }
            case MOD -> { b.beginDirectModulo(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectModulo(); }
            case EQ  -> { b.beginDirectEqual(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectEqual(); }
            case NEQ -> { b.beginDirectNotEqual(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectNotEqual(); }
            case LT  -> { b.beginDirectLessThan(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectLessThan(); }
            case LE  -> { b.beginDirectLessThanOrEqual(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectLessThanOrEqual(); }
            case GT  -> { b.beginDirectGreaterThan(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectGreaterThan(); }
            case GE  -> { b.beginDirectGreaterThanOrEqual(); b.emitLoadLocal(x); emitRhs.run(); b.endDirectGreaterThanOrEqual(); }
            default -> throw new IllegalStateException("emitInlineOpLocalRhs: unsupported op " + op);
        }
    }

    /**
     * Predicate peeled from a seq::filter. Three forms:
     * <ul>
     *   <li><b>Simple inline</b> ({@code preOp==null, callHash==null}):
     *       {@code {x} -> x <cmpOp> cmpRhs}
     *   </li>
     *   <li><b>Compound inline</b> ({@code preOp != null, callHash==null}):
     *       {@code {x} -> (x <preOp> preRhs) <cmpOp> cmpRhs}
     *       — e.g. {@code x % 2 == 0} → preOp=MOD, preRhs=2, cmpOp=EQ, cmpRhs=0.
     *   </li>
     *   <li><b>#442 Day 9 arbitrary-call form</b> ({@code callHash != null}):
     *       {@code {x} -> user_pred {arg = x}} where user_pred is pure and
     *       returns Bool. Fusion emits an inline call as the {@code if}
     *       condition.
     *   </li>
     * </ul>
     */
    /**
     * #515 — extended with optional NodeIR forms for the RHS of preOp/cmpOp.
     * When {@code preRhsNode != null} it is emitted via {@link #emitNode}
     * (typically a {@link ReadLocalIR} pointing at an outer-frame capture
     * slot) INSTEAD of {@code preRhs}. Same for {@code cmpRhsNode}.
     * If both a Node and lit are set, Node wins.
     */
    private record FilterPeel(InlineOp preOp, long preRhs, NodeIR preRhsNode,
                              InlineOp cmpOp, long cmpRhs, NodeIR cmpRhsNode,
                              Hash callHash, boolean callScalarABI, String callFieldName,
                              NodeIR innerXs,
                              /** Non-null for a predicate over a ZIP's pair: the record field
                               *  names for (the element, the zip's second), e.g. {"k", "v"}.
                               *  The predicate is then `callHash`, called with both. */
                              String[] zipPair) {
        FilterPeel(InlineOp preOp, long preRhs, NodeIR preRhsNode,
                   InlineOp cmpOp, long cmpRhs, NodeIR cmpRhsNode,
                   Hash callHash, boolean callScalarABI, String callFieldName,
                   NodeIR innerXs) {
            this(preOp, preRhs, preRhsNode, cmpOp, cmpRhs, cmpRhsNode,
                 callHash, callScalarABI, callFieldName, innerXs, null);
        }
    }

    /**
     * A map predicate `{ k, v } -> Bool` over the zip of a map's keys and values: its
     * hash, or null. Two parameters named `k` and `v` in either order; it is called
     * with a two-field record, so the order does not matter. A predicate WITH captures
     * is accepted too: its closure is built once before the loop (see the peel's
     * `cmpRhsNode`, which carries the lambda in that case).
     */
    private Hash zipKvPredicate(MakeLambdaIR ml) {
        if (language == null) return null;
        var fnIR = language.lookupFunctionIR(ml.getFunctionHash());
        if (fnIR == null || fnIR.getCaptureSlots().size() != ml.getCaptures().size()
                || fnIR.getParamSlots().size() != 2) return null;
        return zipPairNames(ml) == null ? null : ml.getFunctionHash();
    }

    /**
     * The record field names a two-parameter lambda over a zip's pair is called with —
     * [the element's, the zip's second's] — or null if it is not such a lambda.
     *
     * Two pairs are known, each fixed by the stdlib signature that declares the
     * callback: a map predicate's `{ k, v }` (keys zipped with values) and a
     * comparison's `{ a, b }` (two sequences zipped: `seq::equals`, `starts_with`).
     * The call passes a two-field record, so the lambda may list them in either order.
     */
    private String[] zipPairNames(MakeLambdaIR ml) {
        if (language == null) return null;
        var fnIR = language.lookupFunctionIR(ml.getFunctionHash());
        if (fnIR == null || fnIR.getParamSlots().size() != 2) return null;
        var names = fnIR.getParamNames();
        if (names == null) return null;
        var set = new java.util.HashSet<>(names);
        if (set.equals(java.util.Set.of("k", "v"))) return new String[] { "k", "v" };
        if (set.equals(java.util.Set.of("a", "b"))) return new String[] { "a", "b" };
        return null;
    }

    /**
     * Phase 4c — classified pipeline stage, either a map transform or a
     * filter predicate. Built from the canonicalizer's StageIR list.
     */
    /** What a stage opened, so the unwind closes it with the right end. */
    private enum FusedScope { FILTER, FLAT_MAP }

    private sealed interface ClassifiedStage {
        /** [leftIsIndex] when the mapped expression reads `x.i` rather than the
         *  element — the left operand is then the enumerate counter. */
        record MapInline(InlineOp op, long rhsLit, NodeIR rhsNode, boolean selfOp,
                         boolean leftIsIndex) implements ClassifiedStage {
            MapInline(InlineOp op, long rhsLit, NodeIR rhsNode, boolean selfOp) {
                this(op, rhsLit, rhsNode, selfOp, false);
            }
        }
        record MapCall(Hash callHash, boolean scalarABI, String fieldName) implements ClassifiedStage {}
        record FilterStep(FilterPeel peel) implements ClassifiedStage {}
        record TakeStep(NodeIR n) implements ClassifiedStage {}
        record DropStep(NodeIR n) implements ClassifiedStage {}
        /** TakeWhile: emit predicate check; if false → break (like filter + early exit). */
        record TakeWhileStep(FilterPeel peel) implements ClassifiedStage {}
        /** DropWhile: boolean state; skip elements while predicate is true. */
        record DropWhileStep(FilterPeel peel) implements ClassifiedStage {}
        /**
         * Enumerate: carries nothing, because the `{i, val}` record it
         * nominally produces is never built. The loop keeps a counter, the
         * element stays where it is, and the next stage's `x.val` and `x.i`
         * resolve to the element and that counter.
         */
        record EnumerateStep() implements ClassifiedStage {}

        /**
         * A mapper that is a pure arithmetic EXPRESSION over its parameter,
         * emitted inline into the loop.
         *
         * <p>WHY THERE IS A TIER BETWEEN `MapInline` AND `MapCall`.
         * `classifyUnaryLiteralLambda` reads `x <op> rhs` — ONE operation. A
         * mapper with two is not that shape, so it became a `MapCall` and the
         * loop called it per element: `{x} -> x * 2` measured 132 ps an element
         * and `{x} -> x * 2 + 1` measured 576, **4.4x for one more
         * arithmetic operation**. The body is a tree the loop can emit as
         * written, exactly as `AccumulateTree` does for a folder.
         *
         * <p>[elemIsEnumRecord] when the element arriving here is an
         * Enumerate's `{i, val}` record, which is never built: `val` is the
         * element local and `i` is the index local. A call form cannot be
         * handed that record at all, so before this tier existed an
         * `enumerate` followed by any mapper the one-operation matcher could
         * not read declined the whole chain.
         */
        record MapTree(NodeIR body, int paramSlot, SynthRec elemSynth)
                implements ClassifiedStage {}

        /**
         * Advance a SECOND source in lockstep, as `iter::zip` does.
         *
         * <p>Like {@link EnumerateStep} this produces a two-field record that
         * is never built — `.fst` is the loop's element local, `.snd` is the
         * second source's element, loaded into a local beside it.
         *
         * <p>WHY A COUNTER RATHER THAN A PRECOMPUTED `min` BOUND. Setting the
         * loop bound to `min(lenA, lenB)` up front is wrong the moment a stage
         * precedes the zip: `zip(filter(a), b)` must advance `b` only for
         * elements that SURVIVE the filter, and how many that is cannot be
         * known before the loop runs. The counter is incremented at this
         * stage's own position, so it counts exactly the elements that reach
         * it — the same reasoning {@link EnumerateStep}'s index rests on.
         *
         * <p>"Stops at the shorter" is therefore an early exit when the
         * counter reaches [lenLocal], using the forward branch
         * {@link TakeWhileStep} already established.
         *
         * <p>Carries the second source's EXPRESSIONS, not locals: classification
         * runs before the loop exists, so the emitter creates the base, length,
         * counter and `.snd` locals itself — the way Take/Drop counters are
         * made.
         *
         * @param secondIsRange  true when the second source is a counted
         *                       range, so `.snd` is `base + counter` rather
         *                       than an indexed read
         * @param baseExpr       the range's start, or the seq to materialise
         * @param endExpr        the range's end; null for a seq, whose length
         *                       is read at run time
         */
        /**
         * Replace each element with the elements of an inner source derived
         * from it — `iter::flat_map`.
         *
         * <p>THE ONLY STAGE THAT OPENS A LOOP. Every other stage keeps, drops
         * or replaces one element; this one produces many, so the stages after
         * it and the SINK run inside the inner loop, and the element local is
         * REBOUND to the inner value. The outer loop's advance sits outside,
         * which falls out of closing scopes before it.
         *
         * <p>[startBody] and [endBody] are the inner range's bounds as written
         * in the lambda, emitted inline with [paramSlot] bound to the element
         * local — the same binding {@link MapTree} uses. They are evaluated
         * INSIDE the outer loop, once per outer element, because that is what
         * they depend on; a zip's second source is a value and is hoisted, and
         * this deliberately is not.
         *
         * <p>Measured before building: 14 703 ps/elem against 1 258 for the
         * same computation as nested folds — 11.7x.
         */
        record FlatMapStep(NodeIR startBody, NodeIR endBody, int paramSlot)
                implements ClassifiedStage {}

        record ZipStep(boolean secondIsRange, NodeIR baseExpr, NodeIR endExpr)
                implements ClassifiedStage {}
    }

    /**
     * The local a synthetic record's SECOND field resolves to.
     *
     * One place, because the two record shapes differ only in which local
     * plays the companion: an enumerate's `.i` is the loop counter, a zip's
     * `.snd` is the second source's element.
     */
    private static com.oracle.truffle.api.bytecode.BytecodeLocal companionLocalFor(
            SynthRec kind,
            com.oracle.truffle.api.bytecode.BytecodeLocal enumIndexLocal,
            com.oracle.truffle.api.bytecode.BytecodeLocal zipSndLocal) {
        return switch (kind) {
            case ENUM -> enumIndexLocal;
            case ZIP -> zipSndLocal;
            case NONE -> null;
        };
    }

    // ── Sink mode: the per-element action and post-loop result ──────────

    /** Describes what the fused loop does at each element and what it returns. */
    private sealed interface FusedSinkMode {
        /** acc = init; per element: acc = acc <op> x. Covers Fold/Sum. */
        record Accumulate(InlineOp op, NodeIR initExpr, boolean ignoreElement,
                          InlineOp elemOp, long elemRhs, NodeIR elemRhsNode,
                          boolean elemSelfOp) implements FusedSinkMode {
            Accumulate(InlineOp op, NodeIR initExpr, boolean ignoreElement) {
                this(op, initExpr, ignoreElement, null, 0, null, false);
            }
        }
        /** Call f(x) per element, discard result. */
        record CallEach(com.oracle.truffle.api.CallTarget target, boolean scalarABI,
                        String fieldName) implements FusedSinkMode {}
        /** Short-circuit predicate: Any/All/Find/None. */
        record ShortCircuit(FilterPeel predPeel, ShortCircuitKind kind) implements FusedSinkMode {}
        /** Fold with first element as init; result wrapped in Option. */
        record ReduceOpt(InlineOp op) implements FusedSinkMode {}
        /** Collect elements into a Seq or List. */
        record Materialize(MaterializeTarget target) implements FusedSinkMode {}
        /** First/Last surviving element → Option. FIRST short-circuits; LAST full scan. */
        record ElementCapture(ElementCaptureKind kind) implements FusedSinkMode {}
        /** Min/Max over longs (direct comparison). Full scan → Option. */
        record MinMaxLong(boolean isMax) implements FusedSinkMode {}
        /** Scan: fold that emits each intermediate accumulator into a builder → Seq. */
        record ScanAccum(InlineOp op, NodeIR initExpr) implements FusedSinkMode {}
        /** Min_by/Max_by: call key-extractor f(x), track element with best key → Option. */
        record MinMaxByKey(boolean isMax, com.oracle.truffle.api.CallTarget keyFn,
                           boolean scalarABI, String fieldName) implements FusedSinkMode {}
        /** Partition: predicate split into {pass, fail} record of two Seqs. */
        record PartitionPred(FilterPeel predPeel) implements FusedSinkMode {}
        /**
         * Fold whose body is an arbitrary PURE ARITHMETIC TREE over its two
         * parameters, emitted as written rather than matched against a shape.
         *
         * {@link FolderShape} can express `acc OP x` and one level of element
         * transform (`acc OP x*k`), which is two of the three nodes in
         * `acc + x * 2 - 1`. That fold was refused, and a refused folder
         * declines the WHOLE chain — measured at 14025 ps/elem against 93 for
         * the shapes that fuse, a 159x cliff on any fold that is not a bare
         * `acc + x`.
         *
         * [accParamSlot] and [elemParamSlot] are the folder's own frame slots,
         * which the emitter rewrites to the loop's accumulator and element
         * locals.
         */
        record AccumulateTree(NodeIR body, int accParamSlot, int elemParamSlot,
                              NodeIR initExpr) implements FusedSinkMode {}
        /**
         * A fold whose folder is NOT an arithmetic expression: build the closure
         * once before the loop, CALL it per element, thread the result.
         *
         * The two modes above both emit the folder's arithmetic INTO the loop, and
         * between them they want `acc OP x` with at most one element transform, or
         * a pure arithmetic tree over the two parameters with no captures and no
         * locals. A folder that calls anything satisfies neither, and the whole
         * chain was declined — so a fold whose body does real work fell all the way
         * back to the native fold and its element-at-a-time iterator protocol.
         *
         * MEASURED on `bench/cases/mandelannot`, grid walk only, through the
         * generated launcher (`java -jar` is NOT the same program — it omits
         * `--add-modules=jdk.incubator.vector` and the GC flags, and read 21 ns/px
         * where the launcher reads 10):
         *
         *   iter::range().fold(), folder `acc + x % 7`      10 ns/px   (fuses)
         *   the same walk as a tail loop                     1 ns/px
         *   iter::range().fold(), folder calls `pixel`       29 ns/px   (declined)
         *
         * `mezze-benchmark`'s mandelbrot walks its grid exactly this way, on
         * purpose — the grid is a traversal nobody needs materialised — and that
         * 29 ns is 29 of its 69 ns/px against kotlin's 22.3 ns/px total.
         *
         * One call and one closure-arg record per element is not free; it is what
         * `CallEach` already settled for on the ForEach sink, whose own note puts
         * it plainly — the win is "going from not fused at all to fused with one
         * alloc per iter", and Truffle's escape analysis often folds the record
         * away. The loop itself becomes a counted range walk with no iterator
         * state and no Option per step, which is the part that was costing 20 ns.
         */
        record AccumulateCall(NodeIR lambdaExpr, NodeIR initExpr,
                              String[] argFieldNames) implements FusedSinkMode {}

        enum ShortCircuitKind { ANY, ALL, FIND, NONE, FIND_INDEX }
        enum MaterializeTarget { SEQ, LIST }
        enum ElementCaptureKind { FIRST, LAST }
    }

    /**
     * Classify the chain's sink into a {@link FusedSinkMode}, doing
     * lambda/folder classification up front. Returns null on rejection.
     */
    /**
     * True when every field this fold tree reads off its ELEMENT parameter is
     * one of the enumerate record's own two, `i` and `val` — the two the fused
     * loop can resolve to locals. A read of any other name means the element is
     * not the record this analysis believes it is, and the caller declines.
     *
     * <p>Fields of the ACCUMULATOR are not restricted: the accumulator is
     * whatever the fold's `init` made it, never the enumerate record.
     */
    private static boolean foldTreeReadsOnlyEnumFields(NodeIR node, int elemParam, SynthRec kind) {
        if (node instanceof ReadFieldIR rf) {
            if (rf.getRecord() instanceof ReadLocalIR rl && rl.getSlot() == elemParam) {
                return synthFieldIndex(kind, rf.getFieldName()) >= 0;
            }
            return foldTreeReadsOnlyEnumFields(rf.getRecord(), elemParam, kind);
        }
        if (node instanceof InlineBinaryOpIR bin) {
            return foldTreeReadsOnlyEnumFields(bin.getLeft(), elemParam, kind)
                    && foldTreeReadsOnlyEnumFields(bin.getRight(), elemParam, kind);
        }
        return true;
    }

    /**
     * A map stage whose lambda is a pure arithmetic expression over its one
     * parameter — see {@link ClassifiedStage.MapTree} — or null.
     *
     * <p>Captures are refused for the reason {@link #isPureArithFoldTree}
     * refuses them: a `ReadCaptureIR` addresses the lambda's capture array, and
     * emitting it in the loop's frame needs the capture lifted. The
     * one-operation shape matcher has machinery for that in its `rhsNode`
     * path; a tree does not, so a capturing mapper keeps the old path.
     */
    /**
     * `{x} -> x <op1> lit1 <op2> lit2` as TWO one-operation map stages, outermost
     * first — or null. See the call site for why two stages beat one tree.
     *
     * <p>LEFT-LEANING AND LITERAL-ONLY, deliberately. The parameter must be the
     * LEFT operand at each level, because `MapInline` means `x <op> lit` and
     * `lit - x` is not that; a captured or dynamic operand cannot ride in FLP's
     * extras table at all (the emitter's child list is fixed), so only a literal
     * qualifies. Anything else falls through to the tree tier below, which is
     * correct and merely scalar.
     *
     * <p>An enumerate record is refused outright: these stages are packed as
     * arithmetic on a long, and the `{i, val}` resolution lives in the tree
     * emitter.
     */
    private java.util.List<ClassifiedStage> classifyMapTwoOp(
            MakeLambdaIR lambda, SynthRec elemSynth) {
        if (language == null || elemSynth != SynthRec.NONE) return null;
        if (!lambda.getCaptures().isEmpty()) return null;
        var ir = language.lookupFunctionIR(lambda.getFunctionHash());
        if (ir == null || ir.getParamSlots().size() != 1
                || !ir.getLocalSlots().isEmpty()
                || !ir.getCaptureSlots().isEmpty()) {
            return null;
        }
        int paramSlot = ir.getCaptureSlots().size();
        if (!(ir.getBody() instanceof InlineBinaryOpIR outer)) return null;
        if (!isFlpArithOp(outer.getOp())) return null;
        if (!(outer.getRight() instanceof LongLitIR outerLit)) return null;
        if (!(outer.getLeft() instanceof InlineBinaryOpIR inner)) return null;
        if (!isFlpArithOp(inner.getOp())) return null;
        if (!(inner.getRight() instanceof LongLitIR innerLit)) return null;
        if (!(inner.getLeft() instanceof ReadLocalIR rl) || rl.getSlot() != paramSlot) {
            return null;
        }
        // Outer-to-inner, which is the order `classifiedStages` is built in: the
        // operation applied LAST comes FIRST.
        return java.util.List.of(
            new ClassifiedStage.MapInline(outer.getOp(), outerLit.getValue(), null, false, false),
            new ClassifiedStage.MapInline(inner.getOp(), innerLit.getValue(), null, false, false));
    }

    private static boolean isFlpArithOp(InlineOp op) {
        return switch (op) {
            case ADD, SUB, MUL, DIV, MOD -> true;
            default -> false;
        };
    }

    private ClassifiedStage classifyMapTree(MakeLambdaIR lambda, SynthRec elemSynth) {
        if (language == null) return null;
        if (!lambda.getCaptures().isEmpty()) return null;
        var ir = language.lookupFunctionIR(lambda.getFunctionHash());
        if (ir == null || ir.getParamSlots().size() != 1
                || !ir.getLocalSlots().isEmpty()
                || !ir.getCaptureSlots().isEmpty()) {
            return null;
        }
        // Frame layout is [captures..., params..., locals...] and captures are
        // refused above, so the one parameter sits at slot 0 — the same way
        // `classifyBinaryFolder` derives its two slots from the capture count.
        int paramSlot = ir.getCaptureSlots().size();
        var body = ir.getBody();
        // A single `ReadLocal` is the identity mapper, which the loop already
        // expresses by doing nothing — leave it to the existing path.
        if (body instanceof ReadLocalIR) return null;
        // accParam = -1 so no read can resolve to an accumulator: this is a
        // one-parameter lambda and every read must be of that parameter.
        if (!isPureArithFoldTree(body, -1, paramSlot, 0)) return null;
        if (elemSynth != SynthRec.NONE
                && !foldTreeReadsOnlyEnumFields(body, paramSlot, elemSynth)) return null;
        return new ClassifiedStage.MapTree(body, paramSlot, elemSynth);
    }

    /** The accumulator's field name in every stdlib fold callback (`{ acc, x }`,
     *  `{ acc, k, v }`): the callback record's ABI. */
    private static final String FOLD_ACC = "acc";

    /**
     * Which of a two-parameter folder's parameters is the accumulator: 0 or 1, or -1
     * if neither is named `acc`.
     *
     * A callback destructures its record in whatever order it likes, so `{ x, acc }`
     * puts the accumulator SECOND. Every folder classifier used to assume it came
     * first, and `{ x, acc } -> acc * 10 + x` computed `x * 10 + acc` — 100 for 1234,
     * found 2026-12-18 (`FoldCallbackParamOrderTest`).
     */
    private static int accIndexOf(com.mezze.language.truffleir.FunctionIR ir) {
        var names = ir.getParamNames();
        if (names == null || names.size() != 2) return -1;
        if (FOLD_ACC.equals(names.get(0))) return 0;
        if (FOLD_ACC.equals(names.get(1))) return 1;
        return -1;
    }

    private FusedSinkMode classifySinkMode(FusedChainIR chain, boolean dbg) {
        if (chain.getSink() instanceof SinkIR.Fold foldSink) {
            var folderShape = classifyBinaryFolder(foldSink.getF(), dbg, "folder");
            if (folderShape != null) {
                return new FusedSinkMode.Accumulate(folderShape.op, foldSink.getInit(), false,
                        folderShape.elemOp, folderShape.elemRhs, folderShape.elemRhsNode,
                        folderShape.elemSelfOp);
            }
            // The shape match covers `acc OP x` and one element transform. A
            // deeper body is still a pure expression the loop can emit as
            // written, so try that before declining the whole chain.
            var tree = classifyFolderTree(foldSink, dbg);
            if (tree != null) return tree;
            // And a folder that is not an expression at all still does not have to
            // cost the whole chain — call it per element inside the fused loop.
            return classifyFolderCall(foldSink, dbg);
        }
        if (chain.getSink() instanceof SinkIR.Sum) {
            return new FusedSinkMode.Accumulate(InlineOp.ADD,
                    new LongLitIR(0L, chain.getSrc()), false);
        }
        if (chain.getSink() instanceof SinkIR.SumFloat) {
            return new FusedSinkMode.Accumulate(InlineOp.ADD,
                    new DoubleLitIR(0.0, chain.getSrc()), false);
        }
        if (chain.getSink() instanceof SinkIR.Product) {
            return new FusedSinkMode.Accumulate(InlineOp.MUL,
                    new LongLitIR(1L, chain.getSrc()), false);
        }
        if (chain.getSink() instanceof SinkIR.ProductFloat) {
            return new FusedSinkMode.Accumulate(InlineOp.MUL,
                    new DoubleLitIR(1.0, chain.getSrc()), false);
        }
        if (chain.getSink() instanceof SinkIR.Count) {
            return new FusedSinkMode.Accumulate(InlineOp.ADD,
                    new LongLitIR(0L, chain.getSrc()), /*ignoreElement=*/ true);
        }
        if (chain.getSink() instanceof SinkIR.ForEach forEachSink) {
            return classifyForEachMode(forEachSink, dbg);
        }
        if (chain.getSink() instanceof SinkIR.Any anySink) {
            return classifyPredicateMode(anySink.getP(), FusedSinkMode.ShortCircuitKind.ANY, dbg);
        }
        if (chain.getSink() instanceof SinkIR.All allSink) {
            return classifyPredicateMode(allSink.getP(), FusedSinkMode.ShortCircuitKind.ALL, dbg);
        }
        if (chain.getSink() instanceof SinkIR.Find findSink) {
            return classifyPredicateMode(findSink.getP(), FusedSinkMode.ShortCircuitKind.FIND, dbg);
        }
        if (chain.getSink() instanceof SinkIR.FindIndex findIndexSink) {
            return classifyPredicateMode(findIndexSink.getP(), FusedSinkMode.ShortCircuitKind.FIND_INDEX, dbg);
        }
        if (chain.getSink() instanceof SinkIR.Reduce reduceSink) {
            var reducerShape = classifyBinaryFolder(reduceSink.getF(), dbg, "reducer");
            if (reducerShape == null) return null;
            // ReduceOpt carries only the combining op, so a compound body's element
            // transform would be dropped: `reduce({acc, x} -> acc + x * x)` over 1..5
            // returned 10 instead of 30. It cannot be injected as a map stage either —
            // reduce seeds the accumulator with the first element UNTRANSFORMED, so over
            // [2, 3] the fold is 2 + 3*3 = 11 while a mapped pipeline gives 4 + 9 = 13.
            // Refuse the shape; FusedChainIR's fallback runs the unfused folder.
            if (reducerShape.elemOp != null) {
                if (dbg) System.err.println("[chain-canon-emit] reject: compound reducer body");
                return null;
            }
            return new FusedSinkMode.ReduceOpt(reducerShape.op);
        }
        if (chain.getSink() instanceof SinkIR.ToSeq) {
            return new FusedSinkMode.Materialize(FusedSinkMode.MaterializeTarget.SEQ);
        }
        if (chain.getSink() instanceof SinkIR.ToList) {
            return new FusedSinkMode.Materialize(FusedSinkMode.MaterializeTarget.LIST);
        }
        if (chain.getSink() instanceof SinkIR.None noneSink) {
            return classifyPredicateMode(noneSink.getP(), FusedSinkMode.ShortCircuitKind.NONE, dbg);
        }
        if (chain.getSink() instanceof SinkIR.First) {
            return new FusedSinkMode.ElementCapture(FusedSinkMode.ElementCaptureKind.FIRST);
        }
        if (chain.getSink() instanceof SinkIR.Last) {
            return new FusedSinkMode.ElementCapture(FusedSinkMode.ElementCaptureKind.LAST);
        }
        if (chain.getSink() instanceof SinkIR.Min) {
            return new FusedSinkMode.MinMaxLong(/*isMax=*/ false);
        }
        if (chain.getSink() instanceof SinkIR.Max) {
            return new FusedSinkMode.MinMaxLong(/*isMax=*/ true);
        }
        if (chain.getSink() instanceof SinkIR.Scan scanSink) {
            var folderShape = classifyBinaryFolder(scanSink.getF(), dbg, "scan-folder");
            if (folderShape == null) return null;
            // ScanAccum carries only the combining op — same drop as ReduceOpt above.
            if (folderShape.elemOp != null) {
                if (dbg) System.err.println("[chain-canon-emit] reject: compound scan-folder body");
                return null;
            }
            return new FusedSinkMode.ScanAccum(folderShape.op, scanSink.getInit());
        }
        if (chain.getSink() instanceof SinkIR.MinBy minBySink) {
            return classifyMinMaxByMode(minBySink.getF(), /*isMax=*/ false, dbg);
        }
        if (chain.getSink() instanceof SinkIR.MaxBy maxBySink) {
            return classifyMinMaxByMode(maxBySink.getF(), /*isMax=*/ true, dbg);
        }
        if (chain.getSink() instanceof SinkIR.Partition partSink) {
            return classifyPartitionMode(partSink.getP(), dbg);
        }
        if (dbg) System.err.println("[chain-canon-emit] reject: unsupported sink: "
                + chain.getSink().getClass().getSimpleName());
        return null;
    }

    /**
     * True when [sink] is a fold whose folder's parameters are all LONG — i.e. the
     * solved types of its accumulator and element are both Int (or a newtype over
     * it). The slot kinds come from {@code TypedASTCompiler.typeToSlotKind}, so this
     * reads the compiler's decision rather than guessing one: a Float, record or
     * still-generic element gives a non-LONG slot and the answer is false.
     */
    private boolean folderProvesLongElements(SinkIR sink) {
        if (!(sink instanceof SinkIR.Fold fold) || language == null) return false;
        var ir = language.lookupFunctionIR(fold.getF().getFunctionHash());
        if (ir == null || ir.getParamSlots().size() != 2) return false;
        for (var kind : ir.getParamSlots()) {
            if (kind != SlotKind.LONG) return false;
        }
        return true;
    }

    /** FusedLongPipeline over [src] — a long-backed seq or a list of long cells. */
    private void emitFLP(FLPSpec flp, NodeIR src,
                         MezzeBytecodeRootNodeGen.Builder b, int argCount,
                         com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {
        b.beginFusedLongPipeline(flp.config, flp.extraOps, flp.extraLits);
          emitNode(src, b, argCount, localMap);                        // child 0: source
          emitFLPOperand(flp.mapLit, flp.mapNode, b, argCount, localMap);
          emitFLPOperand(flp.filterPreLit, flp.filterPreNode, b, argCount, localMap);
          emitFLPOperand(flp.filterCmpLit, flp.filterCmpNode, b, argCount, localMap);
          emitFLPOperand(flp.sinkPredPreLit, flp.sinkPredPreNode, b, argCount, localMap);
          emitFLPOperand(flp.sinkPredCmpLit, flp.sinkPredCmpNode, b, argCount, localMap);
          emitFLPOperand(flp.foldInitLit, flp.foldInitNode, b, argCount, localMap);
          emitFLPOperand(flp.takeLimitLit, flp.takeLimitNode, b, argCount, localMap);
        b.endFusedLongPipeline();
    }

    /** A read of a local or argument: no effects, and the same value each time. */
    private static boolean isPlainRead(NodeIR node) {
        return node instanceof ReadLocalIR || node instanceof ReadArgIR;
    }

    /** An expression the compiler already typed as Int: a literal or a LONG slot. */
    private static boolean isStaticallyLong(NodeIR node) {
        return node instanceof LongLitIR
                || (node instanceof ReadLocalIR rl && rl.getKind() == SlotKind.LONG)
                || (node instanceof ReadArgIR ra && ra.getKind() == SlotKind.LONG);
    }

    /** Test seam: when a test sets a list for its thread, each fused-chain emission
     *  that tests need to tell apart is appended to it. Per thread because suites
     *  run test classes in parallel. Null — the production state — records nothing. */
    static final ThreadLocal<java.util.List<String>> FUSED_EMITS = new ThreadLocal<>();

    private static void recordFusedEmit(String what) {
        var into = FUSED_EMITS.get();
        if (into != null) into.add(what);
    }

    /** Shared classification for Fold and Reduce combining functions. */
    /** How deep a fold body may be before it stops being worth emitting inline. */
    private static final int FOLD_TREE_MAX_DEPTH = 8;

    /**
     * Accept a fold body that is a pure arithmetic tree over the folder's two
     * parameters and integer literals.
     *
     * PURE AND TOTAL-AS-WRITTEN is the whole requirement: every operator emitted
     * here is the same overflow-checked `Direct*` operation the unfused path
     * would run, every leaf is a parameter read or a constant, and there are no
     * calls, no allocation and no effects — so emitting the tree inline computes
     * exactly what calling the folder would. Comparisons are excluded because an
     * accumulator update must produce a number, not a Bool.
     */
    static boolean isPureArithFoldTree(NodeIR node, int accParam, int elemParam, int depth) {
        if (depth > FOLD_TREE_MAX_DEPTH) return false;
        if (node instanceof ReadLocalIR rl) {
            return rl.getSlot() == accParam || rl.getSlot() == elemParam;
        }
        if (node instanceof LongLitIR) return true;
        // A FIELD OF ONE OF THE TWO PARAMS — `acc + x.v`. This predicate is the
        // emit side of `ChainCanonicalizer.isPureArithTree`, which admits the
        // same leaf; the two have to agree, or a chain the canonicalizer
        // accepted arrives at `emitFoldTree` and throws. Without it, such a
        // chain still FUSES — the folder is called per element through
        // `AccumulateCall` — so this is the difference between a loop with a
        // field load in it and a loop with a call in it, not between fused and
        // unfused.
        if (node instanceof ReadFieldIR rf && rf.getRecord() instanceof ReadLocalIR rl) {
            return rl.getSlot() == accParam || rl.getSlot() == elemParam;
        }
        if (node instanceof InlineBinaryOpIR bin) {
            switch (bin.getOp()) {
                case ADD, SUB, MUL, DIV, MOD -> { }
                default -> { return false; }
            }
            return isPureArithFoldTree(bin.getLeft(), accParam, elemParam, depth + 1)
                    && isPureArithFoldTree(bin.getRight(), accParam, elemParam, depth + 1);
        }
        // A CHOICE between two trees — `if x > acc then x else acc`. The comparison
        // is not an accumulator value, which is why comparisons stay out of the
        // arithmetic case above; here it only ever feeds the branch. Mirrors
        // `ChainCanonicalizer.isPureArithTree`'s IfIR case.
        if (node instanceof IfIR i) {
            return isFoldCondition(i.getCond(), accParam, elemParam, depth + 1)
                    && isPureArithFoldTree(i.getThenBr(), accParam, elemParam, depth + 1)
                    && isPureArithFoldTree(i.getElseBr(), accParam, elemParam, depth + 1);
        }
        return false;
    }

    /** A comparison of two fold trees, or `and`/`or` of such. */
    static boolean isFoldCondition(NodeIR node, int accParam, int elemParam, int depth) {
        // `a && b` and `a || b` arrive as the conditionals they short-circuit to:
        // `if a then b else False` and `if a then True else b`. A Bool literal is a
        // condition too, so those two shapes fall out of the general rule.
        if (depth > FOLD_TREE_MAX_DEPTH) return false;
        if (node instanceof BoolLitIR) return true;
        if (node instanceof IfIR sc) {
            return isFoldCondition(sc.getCond(), accParam, elemParam, depth + 1)
                    && isFoldCondition(sc.getThenBr(), accParam, elemParam, depth + 1)
                    && isFoldCondition(sc.getElseBr(), accParam, elemParam, depth + 1);
        }
        if (depth > FOLD_TREE_MAX_DEPTH || !(node instanceof InlineBinaryOpIR bin)) return false;
        switch (bin.getOp()) {
            case EQ, NEQ, LT, LE, GT, GE -> {
                return isPureArithFoldTree(bin.getLeft(), accParam, elemParam, depth + 1)
                        && isPureArithFoldTree(bin.getRight(), accParam, elemParam, depth + 1);
            }
            case AND, OR -> {
                return isFoldCondition(bin.getLeft(), accParam, elemParam, depth + 1)
                        && isFoldCondition(bin.getRight(), accParam, elemParam, depth + 1);
            }
            default -> { return false; }
        }
    }

    /**
     * Classify a fold whose body the shape matcher refused into an
     * {@link FusedSinkMode.AccumulateTree}, or null to leave the chain unfused.
     *
     * A CAPTURED operand is deliberately not accepted here. A `ReadCaptureIR`
     * addresses the lambda's capture array, so emitting it in the loop's frame
     * needs the capture lifted to an enclosing-frame expression — which
     * {@link FolderShape#withElemRhsNode} already does for the one-level shape
     * it supports. Those bodies keep taking that path; a deeper body with a
     * capture declines and runs unfused, correctly.
     */
    private FusedSinkMode classifyFolderTree(SinkIR.Fold foldSink, boolean dbg) {
        var lambda = foldSink.getF();
        var ir = language.lookupFunctionIR(lambda.getFunctionHash());
        if (ir == null || ir.getCaptureSlots().size() != lambda.getCaptures().size()
                || ir.getParamSlots().size() != 2 || !ir.getLocalSlots().isEmpty()) {
            return null;
        }
        if (!lambda.getCaptures().isEmpty()) return null;
        int accIdx = accIndexOf(ir);
        if (accIdx < 0) return null;
        int accAt = accIdx, elemAt = 1 - accIdx;
        if (!isPureArithFoldTree(ir.getBody(), accAt, elemAt, 0)) {
            if (dbg) System.err.println("[chain-canon-emit] reject: folder body not a pure arith tree");
            return null;
        }
        if (dbg) System.err.println("[chain-canon-emit] folder body emitted as a tree");
        return new FusedSinkMode.AccumulateTree(ir.getBody(), accAt, elemAt, foldSink.getInit());
    }

    /**
     * The Fold sink's last resort: keep the fused loop and call the folder.
     *
     * Unlike {@link #classifyFolderTree} this accepts CAPTURES, because the
     * closure is built once in the loop's prologue rather than reconstructed per
     * element — and a folder that captures is the common case the moment the
     * callback mentions anything from its enclosing scope (mandelbrot's captures
     * `side` and `span`). All it needs is a two-parameter function whose
     * parameters have names, so the call can be made on the scalar ABI.
     */
    private FusedSinkMode classifyFolderCall(SinkIR.Fold foldSink, boolean dbg) {
        if (language == null) return null;
        var lambda = foldSink.getF();
        var ir = language.lookupFunctionIR(lambda.getFunctionHash());
        // THREE PARAMETERS — a map's `{ acc, k, v }` folder over its keys zipped with
        // its values. The call gets the accumulator, the element and the zip's second;
        // the gate in `emitFusedChain` refuses it unless a zip record is what reaches
        // the sink.
        if (ir != null && ir.getParamSlots().size() == 3) {
            var names3 = ir.getParamNames();
            if (names3 == null || names3.size() != 3
                    || !new java.util.HashSet<>(names3).equals(java.util.Set.of(FOLD_ACC, "k", "v"))) {
                return null;
            }
            if (dbg) System.err.println("[chain-canon-emit] three-parameter folder called per element");
            return new FusedSinkMode.AccumulateCall(lambda, foldSink.getInit(),
                    new String[] { names3.get(0), names3.get(1), names3.get(2) });
        }
        if (ir == null || ir.getParamSlots().size() != 2) {
            if (dbg) System.err.println(
                "[chain-canon-emit] reject: folder not a two-parameter function");
            return null;
        }
        var names = ir.getParamNames();
        if (names == null || names.size() != 2) {
            if (dbg) System.err.println("[chain-canon-emit] reject: folder params unnamed");
            return null;
        }
        if (!names.contains(FOLD_ACC)) {
            if (dbg) System.err.println("[chain-canon-emit] reject: folder has no `acc` parameter");
            return null;
        }
        if (dbg) System.err.println("[chain-canon-emit] folder called per element");
        return new FusedSinkMode.AccumulateCall(lambda, foldSink.getInit(),
                new String[] { names.get(0), names.get(1) });
    }

    /** Begin the BDSL operation for an arithmetic [op]; the caller emits both
     *  operands and then calls {@link #endInlineArithOp}. Split from
     *  {@link #emitInlineOpTwoLocals} so an operand can itself be a tree. */
    /** Emit a condition {@link #isFoldCondition} accepted: the same `Direct*`
     *  comparison the unfused folder would run, over fold trees. */
    private void emitFoldCondition(NodeIR node, int accParam, int elemParam,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal accLocal,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal xLocal,
                                   SynthRec elemSynth,
                                   com.oracle.truffle.api.bytecode.BytecodeLocal companionLocal,
                                   MezzeBytecodeRootNodeGen.Builder b) {
        if (node instanceof BoolLitIR lit) {
            b.emitLoadBooleanConstant(lit.getValue());
            return;
        }
        if (node instanceof IfIR sc) {
            // A short-circuit: only the branch the condition picks is evaluated.
            b.beginConditional();
              emitFoldCondition(sc.getCond(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              emitFoldCondition(sc.getThenBr(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              emitFoldCondition(sc.getElseBr(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
            b.endConditional();
            return;
        }
        InlineBinaryOpIR bin = (InlineBinaryOpIR) node;
        InlineOp op = bin.getOp();
        if (op == InlineOp.AND || op == InlineOp.OR) {
            // Short-circuit here too: see the AND / OR cases of the general emitter.
            b.beginConditional();
              emitFoldCondition(bin.getLeft(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              if (op == InlineOp.OR) b.emitLoadBooleanConstant(true);
              emitFoldCondition(bin.getRight(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              if (op == InlineOp.AND) b.emitLoadBooleanConstant(false);
            b.endConditional();
            return;
        }
        boolean logical = false;
        switch (op) {
            case EQ -> b.beginDirectEqual();
            case NEQ -> b.beginDirectNotEqual();
            case LT -> b.beginDirectLessThan();
            case LE -> b.beginDirectLessThanOrEqual();
            case GT -> b.beginDirectGreaterThan();
            case GE -> b.beginDirectGreaterThanOrEqual();
            case AND -> b.beginDirectAnd();
            case OR -> b.beginDirectOr();
            default -> throw new IllegalStateException("emitFoldCondition: " + op);
        }
        if (logical) {
            emitFoldCondition(bin.getLeft(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
            emitFoldCondition(bin.getRight(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
        } else {
            emitFoldTree(bin.getLeft(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
            emitFoldTree(bin.getRight(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
        }
        switch (op) {
            case EQ -> b.endDirectEqual();
            case NEQ -> b.endDirectNotEqual();
            case LT -> b.endDirectLessThan();
            case LE -> b.endDirectLessThanOrEqual();
            case GT -> b.endDirectGreaterThan();
            case GE -> b.endDirectGreaterThanOrEqual();
            case AND -> b.endDirectAnd();
            case OR -> b.endDirectOr();
            default -> throw new IllegalStateException("emitFoldCondition: " + op);
        }
    }

    private void beginInlineArithOp(InlineOp op, MezzeBytecodeRootNodeGen.Builder b) {
        switch (op) {
            case ADD -> b.beginDirectAdd();
            case SUB -> b.beginDirectSubtract();
            case MUL -> b.beginDirectMultiply();
            case DIV -> b.beginDirectDivide();
            case MOD -> b.beginDirectModulo();
            default -> throw new IllegalStateException("beginInlineArithOp: " + op);
        }
    }

    private void endInlineArithOp(InlineOp op, MezzeBytecodeRootNodeGen.Builder b) {
        switch (op) {
            case ADD -> b.endDirectAdd();
            case SUB -> b.endDirectSubtract();
            case MUL -> b.endDirectMultiply();
            case DIV -> b.endDirectDivide();
            case MOD -> b.endDirectModulo();
            default -> throw new IllegalStateException("endInlineArithOp: " + op);
        }
    }

    /**
     * Emit a fold body tree with the folder's parameter reads rewritten to the
     * loop's accumulator and element locals. Only the shapes
     * {@link #isPureArithFoldTree} accepts can reach here.
     */
    private void emitFoldTree(NodeIR node, int accParam, int elemParam,
                              com.oracle.truffle.api.bytecode.BytecodeLocal accLocal,
                              com.oracle.truffle.api.bytecode.BytecodeLocal xLocal,
                              MezzeBytecodeRootNodeGen.Builder b) {
        emitFoldTree(node, accParam, elemParam, accLocal, xLocal, SynthRec.NONE, null, b);
    }

    /**
     * As above, and when [elemIsEnumRecord] the element is the `{i, val}`
     * record an Enumerate stage nominally produced — which is never built. A
     * read of `val` is the element in [xLocal] and a read of `i` is the index
     * in [enumIndexLocal]; see the note on the record-reaches-the-sink gate.
     */
    private void emitFoldTree(NodeIR node, int accParam, int elemParam,
                              com.oracle.truffle.api.bytecode.BytecodeLocal accLocal,
                              com.oracle.truffle.api.bytecode.BytecodeLocal xLocal,
                              SynthRec elemSynth,
                              com.oracle.truffle.api.bytecode.BytecodeLocal companionLocal,
                              MezzeBytecodeRootNodeGen.Builder b) {
        if (node instanceof IfIR i) {
            b.beginConditional();
              emitFoldCondition(i.getCond(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              emitFoldTree(i.getThenBr(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
              emitFoldTree(i.getElseBr(), accParam, elemParam, accLocal, xLocal, elemSynth, companionLocal, b);
            b.endConditional();
            return;
        }
        if (node instanceof InlineBinaryOpIR bin) {
            beginInlineArithOp(bin.getOp(), b);
              emitFoldTree(bin.getLeft(), accParam, elemParam, accLocal, xLocal,
                           elemSynth, companionLocal, b);
              emitFoldTree(bin.getRight(), accParam, elemParam, accLocal, xLocal,
                           elemSynth, companionLocal, b);
            endInlineArithOp(bin.getOp(), b);
            return;
        }
        // The enumerate record's two fields, resolved to the loop's locals
        // rather than read off a record that was never built.
        if (elemSynth != SynthRec.NONE
                && node instanceof ReadFieldIR erf
                && erf.getRecord() instanceof ReadLocalIR erl
                && erl.getSlot() == elemParam) {
            int which = synthFieldIndex(elemSynth, erf.getFieldName());
            if (which == 0) {
                b.emitLoadLocal(xLocal);
            } else if (which == 1) {
                b.emitLoadLocal(companionLocal);
            } else {
                throw new IllegalStateException(
                    "emitFoldTree: " + elemSynth + " record has no field " + erf.getFieldName());
            }
            return;
        }
        if (node instanceof ReadLocalIR rl) {
            b.emitLoadLocal(rl.getSlot() == accParam ? accLocal : xLocal);
            return;
        }
        if (node instanceof LongLitIR lit) {
            b.emitLoadLongConstant(lit.getValue());
            return;
        }
        // A FIELD OF ONE OF THE TWO PARAMS — `acc + x.v`. The canonicalizer's
        // `isPureArithTree` admits this leaf and the two have to agree, or a
        // chain it accepted arrives here and throws. Only a field read whose
        // record is one of the params is vetted; anything else still throws,
        // because it would mean the grammars have drifted apart.
        if (node instanceof ReadFieldIR rf && rf.getRecord() instanceof ReadLocalIR rl) {
            b.beginReadFieldByName(rf.getFieldName());
              b.emitLoadLocal(rl.getSlot() == accParam ? accLocal : xLocal);
            b.endReadFieldByName();
            return;
        }
        throw new IllegalStateException("emitFoldTree: unvetted node " + node.getClass().getSimpleName());
    }

    private FolderShape classifyBinaryFolder(MakeLambdaIR lambda, boolean dbg, String label) {
        var caps = lambda.getCaptures();
        var ir = language.lookupFunctionIR(lambda.getFunctionHash());
        if (ir == null || ir.getCaptureSlots().size() != caps.size()
                || ir.getParamSlots().size() != 2 || !ir.getLocalSlots().isEmpty()) {
            if (dbg) System.err.println("[chain-canon-emit] reject: " + label + " shape mismatch");
            return null;
        }
        // Frame layout is [captures..., params..., locals...], so with N captures
        // the two params sit at N and N+1 rather than 0 and 1.
        // WHICH PARAMETER IS THE ACCUMULATOR IS READ FROM ITS NAME, not assumed from
        // its position: a callback may be written `{ x, acc }`. See `accIndexOf`.
        int accIdx = accIndexOf(ir);
        if (accIdx < 0) return null;
        int accAt = caps.size() + accIdx, elemAt = caps.size() + (1 - accIdx);
        var shape = classifyFolderBody(ir.getBody(), accAt, elemAt);
        if (shape == null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable " + label + " body");
            return null;
        }
        boolean natural = (shape.leftSlot == accAt && shape.rightSlot == elemAt);
        boolean swapped = (shape.leftSlot == elemAt && shape.rightSlot == accAt);
        if (!natural && !swapped) return null;
        InlineOp op = shape.op;
        boolean commutative = (op == InlineOp.ADD || op == InlineOp.MUL
                || op == InlineOp.EQ || op == InlineOp.NEQ
                || op == InlineOp.AND || op == InlineOp.OR);
        if (swapped && !commutative) return null;
        if (caps.isEmpty()) return shape;
        // A captured folder fuses only when the capture IS the element transform's
        // right-hand side — `{acc, x} -> acc + x * mul`. That is the one leaf the
        // classifiers above accept as a capture; every other leaf they accept is a
        // param read or a literal, so a capture anywhere else means the body did
        // not classify at all. Lifting rewrites it to read the enclosing frame,
        // where the fused loop emits it.
        if (shape.elemRhsNode == null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: " + label
                    + " has captures with no liftable element rhs");
            return null;
        }
        var lifted = liftCaptureRhs(shape.elemRhsNode, caps);
        if (lifted == null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: " + label
                    + " element rhs is not a liftable capture");
            return null;
        }
        return shape.withElemRhsNode(lifted);
    }

    /** Classify a predicate-based sink (Any/All/Find). */
    private FusedSinkMode classifyPredicateMode(
            MakeLambdaIR predicateLambda,
            FusedSinkMode.ShortCircuitKind kind, boolean dbg) {
        // A TWO-parameter predicate over a zip's pair — `seq::equals` is "all pairs of
        // the two sequences, zipped, satisfy eq". Called with both halves from the
        // loop's locals; the gate in the caller admits it only when a zip record is
        // what reaches the sink. Capture-free here: the sink has no prologue closure.
        String[] zipPair = zipPairNames(predicateLambda);
        if (zipPair != null) {
            if (!predicateLambda.getCaptures().isEmpty()) return null;
            if (dbg) System.err.println("[chain-canon-emit] " + kind + " predicate called per zipped pair");
            return new FusedSinkMode.ShortCircuit(new FilterPeel(
                    null, 0L, null, null, 0L, null,
                    predicateLambda.getFunctionHash(), /*callScalarABI=*/ false, /*callFieldName=*/ null,
                    /*innerXs=*/ null, zipPair), kind);
        }
        var predShape = classifyUnaryPredicateLambda(predicateLambda, language);
        if (predShape == null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable "
                    + kind + " predicate");
            return null;
        }
        var predPeel = new FilterPeel(
                predShape.preOp, predShape.preRhs, predShape.preRhsNode,
                predShape.cmpOp, predShape.cmpRhs, predShape.cmpRhsNode,
                predShape.callHash, predShape.callScalarABI, predShape.callFieldName,
                /*innerXs=*/ null);
        return new FusedSinkMode.ShortCircuit(predPeel, kind);
    }

    /** Classify min_by/max_by: resolve the key-extractor function.
     *
     *  Only valid when the KEY was proven directly comparable. The fused sink
     *  compares keys with DirectLessThan, which specializes long/double/String/
     *  Frac and nothing else, while `min_by` itself hands `min_by_with_cmp` a
     *  comparator built from the key's own `Ord` — fusing discards it. For a
     *  record key that crashes; for a newtype key whose Ord disagrees with the
     *  type it wraps it silently returns the WRONG element.
     *
     *  Nothing in the IR used to distinguish those from an Int key: an Int-keyed
     *  and a record-keyed lambda both lower to `ReadFieldIR(ReadLocalIR(slot=0,
     *  OBJECT), fieldName=…)`, differing only in the field NAME. So the compiler
     *  now decides it where the solved type is in hand and carries the answer as
     *  {@link FunctionIR#getReturnOrd()}. Undecided (null) declines the fusion
     *  exactly like INSTANCE — never fuse on a guess.
     *
     *  See known-bugs.md BUG 10; BUG 7 and BUG 8 were the same family. */
    private FusedSinkMode classifyMinMaxByMode(MakeLambdaIR keyLambda, boolean isMax, boolean dbg) {
        var keyIR = language == null ? null : language.lookupFunctionIR(keyLambda.getFunctionHash());
        if (keyIR == null || keyIR.getReturnOrd() != OrdKind.DIRECT) {
            if (dbg) System.err.println("[chain-canon-emit] reject: min/max_by key not proven"
                    + " directly comparable (returnOrd="
                    + (keyIR == null ? "<no ir>" : String.valueOf(keyIR.getReturnOrd())) + ")");
            return null;
        }
        com.oracle.truffle.api.CallTarget target = null;
        boolean scalarABI = false;
        String fieldName = null;

        var shape = classifyUnaryLiteralLambda(keyLambda, language);
        if (shape != null && shape.callHash != null) {
            target = resolveCallTarget(shape.callHash);
            if (target == null && language != null)
                target = language.getOrMintUserStub(shape.callHash, "min_max_by_key");
            if (target != null) { scalarABI = shape.callScalarABI; fieldName = shape.callFieldName; }
        }
        if (target == null) {
            if (keyLambda.getCaptures().isEmpty()) {
                target = resolveCallTarget(keyLambda.getFunctionHash());
                if (target == null && language != null)
                    target = language.getOrMintUserStub(keyLambda.getFunctionHash(), "min_max_by_key");
            }
            if (target == null) {
                if (dbg) System.err.println("[chain-canon-emit] reject: min/max_by key fn not callable");
                return null;
            }
            var ir = language.lookupFunctionIR(keyLambda.getFunctionHash());
            if (ir != null && ir.getParamSlots().size() == 1) { scalarABI = true; fieldName = null; }
        }
        return new FusedSinkMode.MinMaxByKey(isMax, target, scalarABI, fieldName);
    }

    /** Classify partition: resolve the predicate. */
    private FusedSinkMode classifyPartitionMode(MakeLambdaIR predicateLambda, boolean dbg) {
        var predShape = classifyUnaryPredicateLambda(predicateLambda, language);
        if (predShape == null) {
            if (dbg) System.err.println("[chain-canon-emit] reject: unclassifiable partition predicate");
            return null;
        }
        var predPeel = new FilterPeel(
                predShape.preOp, predShape.preRhs, predShape.preRhsNode,
                predShape.cmpOp, predShape.cmpRhs, predShape.cmpRhsNode,
                predShape.callHash, predShape.callScalarABI, predShape.callFieldName,
                /*innerXs=*/ null);
        return new FusedSinkMode.PartitionPred(predPeel);
    }

    /** Classify a ForEach body lambda into a CallEach mode. */
    private FusedSinkMode classifyForEachMode(SinkIR.ForEach sink, boolean dbg) {
        com.oracle.truffle.api.CallTarget target = null;
        boolean scalarABI = false;
        String fieldName = null;

        var shape = classifyUnaryLiteralLambda(sink.getF(), language);
        if (shape != null && shape.callHash != null) {
            target = resolveCallTarget(shape.callHash);
            if (target == null && language != null)
                target = language.getOrMintUserStub(shape.callHash, "for_each_inner");
            if (target != null) { scalarABI = shape.callScalarABI; fieldName = shape.callFieldName; }
        }
        if (target == null) {
            var lambda = sink.getF();
            if (lambda.getCaptures().isEmpty()) {
                target = resolveCallTarget(lambda.getFunctionHash());
                if (target == null && language != null)
                    target = language.getOrMintUserStub(lambda.getFunctionHash(), "for_each_body");
            }
            if (target == null) {
                if (dbg) System.err.println("[chain-canon-emit] reject: ForEach body not callable");
                return null;
            }
            var ir = language.lookupFunctionIR(lambda.getFunctionHash());
            if (ir != null && ir.getParamSlots().size() == 1) { scalarABI = true; fieldName = null; }
        }
        return new FusedSinkMode.CallEach(target, scalarABI, fieldName);
    }

    // ── Generic fused loop emitter ──────────────────────────────────────

    /**
     * Emit a single fused while-loop for any sink mode. The loop
     * scaffold (source init, pipeline stages, counter increment) is
     * shared; only the per-element sink body and post-loop result
     * vary by mode.
     *
     * <pre>
     *   [mode-specific locals]
     *   i = start; end = ...
     *   while (i < end [&& !found]) {
     *     x = element(i)
     *     [stages: filter/map/take/drop]
     *     ── sink body (mode-specific) ──
     *     [close stages; i++]
     *   }
     *   ── result (mode-specific) ──
     * </pre>
     */
    private void emitFusedLoop(
            java.util.List<ClassifiedStage> stages,
            NodeIR rangeStart, NodeIR rangeEnd, NodeIR rangeStep, NodeIR rawXsExpr,
            NodeIR rawListExpr,
            NodeIR rawCursorExpr,
            boolean pairCursor,
            FusedSinkMode mode,
            MezzeBytecodeRootNodeGen.Builder b,
            int argCount,
            com.oracle.truffle.api.bytecode.BytecodeLocal[] localMap) {

        boolean isRange = rangeStart != null;
        // A cursor source takes the list's loop shape (no size up front, a cursor local) and differs in
        // exactly four places: open, condition, element, advance.
        boolean isCursor = rawCursorExpr != null;
        boolean isList = rawListExpr != null || isCursor;
        boolean useShortCircuitBranch = mode instanceof FusedSinkMode.ShortCircuit;
        boolean hasTakeWhile = stages.stream()
                .anyMatch(s -> s instanceof ClassifiedStage.TakeWhileStep);
        boolean hasZip = stages.stream()
                .anyMatch(s -> s instanceof ClassifiedStage.ZipStep);
        // A zip leaves the loop when its second source runs out, so it needs
        // the same forward-branch exit TakeWhile uses. Without this the label
        // is never created and the branch has nowhere to go.
        boolean needsEarlyExit = useShortCircuitBranch || hasTakeWhile || hasZip
                || (mode instanceof FusedSinkMode.ElementCapture ec
                    && ec.kind() == FusedSinkMode.ElementCaptureKind.FIRST);

        b.beginBlock();

        // #442 — forward-branch exit for short-circuit sinks, TakeWhile
        // stages, and First capture. When the condition triggers, we
        // Branch past the While to exitLabel instead of checking !found
        // on every iteration.
        com.oracle.truffle.api.bytecode.BytecodeLabel exitLabel = null;
        if (needsEarlyExit) {
            exitLabel = b.createLabel();
        }

        // ── Common locals ──
        var iSlot = b.createLocal();
        var xSlot = b.createLocal();

        // ── Mode-specific locals ──
        com.oracle.truffle.api.bytecode.BytecodeLocal accSlot     = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal foundSlot   = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal resultSlot  = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal hasAccSlot  = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal builderSlot = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal folderSlot  = null;

        switch (mode) {
            case FusedSinkMode.Accumulate a -> {
                accSlot = b.createLocal();
                b.beginStoreLocal(accSlot);
                  emitNode(a.initExpr(), b, argCount, localMap);
                b.endStoreLocal();
            }
            // Same accumulator, same seed — only the update differs.
            case FusedSinkMode.AccumulateTree t -> {
                accSlot = b.createLocal();
                b.beginStoreLocal(accSlot);
                  emitNode(t.initExpr(), b, argCount, localMap);
                b.endStoreLocal();
            }
            // Same accumulator again, plus the closure — built ONCE here, which is
            // what lets this mode accept a folder that captures.
            case FusedSinkMode.AccumulateCall ac -> {
                accSlot = b.createLocal();
                b.beginStoreLocal(accSlot);
                  emitNode(ac.initExpr(), b, argCount, localMap);
                b.endStoreLocal();
                folderSlot = b.createLocal();
                b.beginStoreLocal(folderSlot);
                  emitNode(ac.lambdaExpr(), b, argCount, localMap);
                b.endStoreLocal();
            }
            case FusedSinkMode.CallEach ignored -> { /* no extra state */ }
            case FusedSinkMode.ShortCircuit sc -> {
                foundSlot = b.createLocal();
                b.beginStoreLocal(foundSlot);
                  b.emitLoadObjectConstant(Boolean.FALSE);
                b.endStoreLocal();
                if (sc.kind() == FusedSinkMode.ShortCircuitKind.FIND) {
                    resultSlot = b.createLocal();
                }
                if (sc.kind() == FusedSinkMode.ShortCircuitKind.FIND_INDEX) {
                    // Dedicated 0-based counter — works for all source types
                    // (list cursor, seq index, range value). Incremented in sink
                    // body after the predicate ifThen so it only counts elements
                    // that reach the sink (respects filter stages).
                    resultSlot = b.createLocal();
                    b.beginStoreLocal(resultSlot);
                      b.emitLoadLongConstant(0L);
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.ReduceOpt ignored -> {
                accSlot = b.createLocal();
                hasAccSlot = b.createLocal();
                b.beginStoreLocal(hasAccSlot);
                  b.emitLoadObjectConstant(Boolean.FALSE);
                b.endStoreLocal();
            }
            case FusedSinkMode.Materialize ignored -> {
                builderSlot = b.createLocal();
            }
            case FusedSinkMode.ElementCapture ignored -> {
                foundSlot = b.createLocal();
                b.beginStoreLocal(foundSlot);
                  b.emitLoadObjectConstant(Boolean.FALSE);
                b.endStoreLocal();
                resultSlot = b.createLocal();
            }
            case FusedSinkMode.MinMaxLong ignored -> {
                foundSlot = b.createLocal();
                b.beginStoreLocal(foundSlot);
                  b.emitLoadObjectConstant(Boolean.FALSE);
                b.endStoreLocal();
                accSlot = b.createLocal();
            }
            case FusedSinkMode.ScanAccum sa -> {
                accSlot = b.createLocal();
                b.beginStoreLocal(accSlot);
                  emitNode(sa.initExpr(), b, argCount, localMap);
                b.endStoreLocal();
                builderSlot = b.createLocal();
            }
            case FusedSinkMode.MinMaxByKey ignored -> {
                // foundSlot: have we seen any element yet?
                // accSlot: current best element
                // resultSlot: current best key (from f(element))
                foundSlot = b.createLocal();
                b.beginStoreLocal(foundSlot);
                  b.emitLoadObjectConstant(Boolean.FALSE);
                b.endStoreLocal();
                accSlot = b.createLocal();       // best element
                resultSlot = b.createLocal();    // best key
            }
            case FusedSinkMode.PartitionPred ignored -> {
                // Two builders: pass and fail
                builderSlot = b.createLocal();   // pass builder
                resultSlot = b.createLocal();    // fail builder
            }
        }

        // ── Source init ──
        com.oracle.truffle.api.bytecode.BytecodeLocal endSlot    = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal stepSlot   = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal seqSlot    = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal sizeSlot   = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal cursorSlot = null;
        boolean hasStep = rangeStep != null;
        // Unboxed long[] iteration is handled by FusedLongPipeline (Phase 4d-fast).
        // The generic fused loop below uses SeqGet (boxed) because the seq may
        // contain non-numeric elements (promises, variants, records, etc.).
        if (isRange) {
            endSlot = b.createLocal();
            b.beginStoreLocal(iSlot);
              emitNode(rangeStart, b, argCount, localMap);
            b.endStoreLocal();
            b.beginStoreLocal(endSlot);
              emitNode(rangeEnd, b, argCount, localMap);
            b.endStoreLocal();
            if (hasStep) {
                stepSlot = b.createLocal();
                b.beginStoreLocal(stepSlot);
                  emitNode(rangeStep, b, argCount, localMap);
                b.endStoreLocal();
            }
        } else if (isList) {
            // List source: direct cons-cell traversal.  Avoids the O(n)
            // ListToArray conversion (allocation + double traversal) by
            // walking the cons chain in place:
            //   cursor = list
            //   while (!ListIsEmpty(cursor)) {
            //       x = ListHead(cursor)
            //       ... body ...
            //       cursor = ListTail(cursor)
            //   }
            cursorSlot = b.createLocal();
            b.beginStoreLocal(cursorSlot);
            if (isCursor && pairCursor) {
                b.beginCursorOpenPairs();
                  emitNode(rawCursorExpr, b, argCount, localMap);
                b.endCursorOpenPairs();
            } else if (isCursor) {
                b.beginCursorOpen();
                  emitNode(rawCursorExpr, b, argCount, localMap);
                b.endCursorOpen();
            } else {
              emitNode(rawListExpr, b, argCount, localMap);
            }
            b.endStoreLocal();
        } else {
            seqSlot = b.createLocal();
            sizeSlot = b.createLocal();
            b.beginStoreLocal(seqSlot);
              emitNode(rawXsExpr, b, argCount, localMap);
            b.endStoreLocal();
            b.beginStoreLocal(sizeSlot);
              b.beginSeqSize(); b.emitLoadLocal(seqSlot); b.endSeqSize();
            b.endStoreLocal();
            b.beginStoreLocal(iSlot);
              b.emitLoadLongConstant(0L);
            b.endStoreLocal();
        }

        // boundSlot is used by range/seq indexed loops. Cursor-based list
        // loops use ListIsEmpty instead, so boundSlot stays null there.
        var boundSlot = isRange ? endSlot : sizeSlot;

        // ── Init builder for materializing sinks ──
        // RangeSeq sources produce longs — use a long[] builder to avoid
        // boxing. RawSeq sources use the generic ArrayList<Object> builder.
        //
        // The source's kind is NOT the element's kind. A `MapCall` stage returns
        // whatever its callee returns, so `range.map { f = { x } -> "s" }`
        // collected into a long[] builder threw
        // `UnsupportedSpecializationException … LongSeqBuilderAdd … [long[], String]`
        // at the first element. A `MapInline` is safe and stays on the fast path:
        // the classifier above REJECTS any map op that is not ADD/SUB/MUL/DIV/MOD,
        // so an inline map is arithmetic on longs by construction.
        //
        // A MapCall that happens to return a long loses the long[] builder here.
        // That is a missed optimisation, not a wrong answer, and recovering it
        // needs the callee's return type at this point — which this phase does
        // not carry.
        boolean mapsToUnknownKind = stages.stream()
                .anyMatch(st -> st instanceof ClassifiedStage.MapCall);
        boolean useLongBuilder = isRange
                && !mapsToUnknownKind
                && (mode instanceof FusedSinkMode.Materialize || mode instanceof FusedSinkMode.ScanAccum);
        boolean hasFilter = stages.stream().anyMatch(s -> s instanceof ClassifiedStage.FilterStep);
        if (mode instanceof FusedSinkMode.Materialize) {
            // Size hint: range end - start (if range); else seq size.
            // With filters, halve the estimate — most filters pass ~50%
            // of elements; over-alloc wastes zeroing time (80MB→40MB for
            // 10M range). The builder grows if underestimated.
            b.beginStoreLocal(builderSlot);
            if (useLongBuilder) {
                b.beginNewLongSeqBuilder();
                if (hasFilter) {
                    // (end - start) / 2
                    b.beginDirectDivide();
                      b.beginDirectSubtract();
                        b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                      b.endDirectSubtract();
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.beginDirectSubtract();
                      b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                    b.endDirectSubtract();
                }
                b.endNewLongSeqBuilder();
            } else if (isList) {
                // Cursor-based list: no size available upfront.
                // Use a reasonable default — the builder grows if needed.
                b.beginNewSeqBuilder();
                  b.emitLoadLongConstant(64L);
                b.endNewSeqBuilder();
            } else if (isRange) {
                // A RANGE source with a GENERIC builder. New combination: before
                // the element kind was consulted, a range always took the long
                // builder, so this fell through to the branch below and loaded
                // `sizeSlot` — which belongs to a SEQ source and is not
                // initialised on the range path. The emit then crashed
                // (`reason=entry-emit-crash`) the moment a MapCall made the long
                // builder unusable. The size hint is the same `end - start` the
                // long branch uses; only the builder differs.
                b.beginNewSeqBuilder();
                if (hasFilter) {
                    b.beginDirectDivide();
                      b.beginDirectSubtract();
                        b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                      b.endDirectSubtract();
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.beginDirectSubtract();
                      b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                    b.endDirectSubtract();
                }
                b.endNewSeqBuilder();
            } else {
                b.beginNewSeqBuilder();
                if (hasFilter) {
                    b.beginDirectDivide();
                      b.emitLoadLocal(sizeSlot);
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.emitLoadLocal(sizeSlot);
                }
                b.endNewSeqBuilder();
            }
            b.endStoreLocal();
        }
        if (mode instanceof FusedSinkMode.ScanAccum) {
            // Scan produces a seq of intermediate accumulator values.
            // Init builder like Materialize but uses the source size directly
            // (scan always emits one value per input element that passes stages).
            b.beginStoreLocal(builderSlot);
            if (useLongBuilder) {
                b.beginNewLongSeqBuilder();
                if (hasFilter) {
                    b.beginDirectDivide();
                      b.beginDirectSubtract();
                        b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                      b.endDirectSubtract();
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.beginDirectSubtract();
                      b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                    b.endDirectSubtract();
                }
                b.endNewLongSeqBuilder();
            } else if (isList) {
                b.beginNewSeqBuilder();
                  b.emitLoadLongConstant(64L);
                b.endNewSeqBuilder();
            } else if (isRange) {
                // A RANGE source with a GENERIC builder. New combination: before
                // the element kind was consulted, a range always took the long
                // builder, so this fell through to the branch below and loaded
                // `sizeSlot` — which belongs to a SEQ source and is not
                // initialised on the range path. The emit then crashed
                // (`reason=entry-emit-crash`) the moment a MapCall made the long
                // builder unusable. The size hint is the same `end - start` the
                // long branch uses; only the builder differs.
                b.beginNewSeqBuilder();
                if (hasFilter) {
                    b.beginDirectDivide();
                      b.beginDirectSubtract();
                        b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                      b.endDirectSubtract();
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.beginDirectSubtract();
                      b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                    b.endDirectSubtract();
                }
                b.endNewSeqBuilder();
            } else {
                b.beginNewSeqBuilder();
                if (hasFilter) {
                    b.beginDirectDivide();
                      b.emitLoadLocal(sizeSlot);
                      b.emitLoadLongConstant(2L);
                    b.endDirectDivide();
                } else {
                    b.emitLoadLocal(sizeSlot);
                }
                b.endNewSeqBuilder();
            }
            b.endStoreLocal();
        }
        if (mode instanceof FusedSinkMode.PartitionPred) {
            // Partition: two generic builders (pass + fail). Use half the
            // source size for each — a reasonable starting estimate.
            b.beginStoreLocal(builderSlot);
            b.beginNewSeqBuilder();
            if (isRange) {
                b.beginDirectDivide();
                  b.beginDirectSubtract();
                    b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                  b.endDirectSubtract();
                  b.emitLoadLongConstant(2L);
                b.endDirectDivide();
            } else if (isList) {
                b.emitLoadLongConstant(8L);
            } else {
                b.beginDirectDivide();
                  b.emitLoadLocal(sizeSlot);
                  b.emitLoadLongConstant(2L);
                b.endDirectDivide();
            }
            b.endNewSeqBuilder();
            b.endStoreLocal();
            b.beginStoreLocal(resultSlot);
            b.beginNewSeqBuilder();
            if (isRange) {
                b.beginDirectDivide();
                  b.beginDirectSubtract();
                    b.emitLoadLocal(endSlot); b.emitLoadLocal(iSlot);
                  b.endDirectSubtract();
                  b.emitLoadLongConstant(2L);
                b.endDirectDivide();
            } else if (isList) {
                b.emitLoadLongConstant(8L);
            } else {
                b.beginDirectDivide();
                  b.emitLoadLocal(sizeSlot);
                  b.emitLoadLongConstant(2L);
                b.endDirectDivide();
            }
            b.endNewSeqBuilder();
            b.endStoreLocal();
        }

        // ── Pre-allocate the enumerate counter and the current index ──
        // Two locals, not one: the element needs ITS index while the counter
        // moves on, and the index has to be read before the increment.
        // IS THE ELEMENT REACHING THE SINK THE ENUMERATE RECORD? The same
        // application-order walk `emitCanonicalIterChain` does to decide
        // whether to accept the chain at all: the record is live from an
        // Enumerate until a map consumes it. Recomputed here rather than
        // threaded, because this is where the locals it resolves to live.
        SynthRec synthAtSink = pairCursor ? SynthRec.ZIP : SynthRec.NONE;
        for (int i = stages.size() - 1; i >= 0; i--) {
            var st = stages.get(i);
            if (st instanceof ClassifiedStage.EnumerateStep) synthAtSink = SynthRec.ENUM;
            else if (st instanceof ClassifiedStage.ZipStep) synthAtSink = SynthRec.ZIP;
            else if (st instanceof ClassifiedStage.MapInline
                    || st instanceof ClassifiedStage.MapCall
                    || st instanceof ClassifiedStage.MapTree) synthAtSink = SynthRec.NONE;
        }
        boolean enumRecordAtSink = synthAtSink != SynthRec.NONE;

        com.oracle.truffle.api.bytecode.BytecodeLocal enumCounter = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal enumIndex = null;
        if (stages.stream().anyMatch(st -> st instanceof ClassifiedStage.EnumerateStep)) {
            enumCounter = b.createLocal();
            b.beginStoreLocal(enumCounter);
              b.emitLoadLongConstant(0L);
            b.endStoreLocal();
            enumIndex = b.createLocal();
            b.beginStoreLocal(enumIndex);
              b.emitLoadLongConstant(0L);
            b.endStoreLocal();
        }

        // ── The zip's second source, evaluated ONCE before the loop ──
        // Its base (a range's start, or the seq itself), its length, the
        // counter of elements that have reached the stage, and the local
        // `.snd` is read out of. Evaluated here and not per iteration: the
        // source expression is a value, and re-evaluating it would both cost
        // and risk running a side effect n times.
        // The inner loop's index and bound. ALLOCATED here but STORED inside
        // the loop, because unlike a zip's second source the bounds depend on
        // the outer element and have to be recomputed for each one.
        com.oracle.truffle.api.bytecode.BytecodeLocal flatIdx = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal flatEnd = null;
        if (stages.stream().anyMatch(s -> s instanceof ClassifiedStage.FlatMapStep)) {
            flatIdx = b.createLocal();
            flatEnd = b.createLocal();
        }
        com.oracle.truffle.api.bytecode.BytecodeLocal zipBase = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal zipLen = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal zipCounter = null;
        com.oracle.truffle.api.bytecode.BytecodeLocal zipSndLocal = null;
        ClassifiedStage.ZipStep zipStep = null;
        for (var st : stages) {
            if (st instanceof ClassifiedStage.ZipStep zs) { zipStep = zs; break; }
        }
        if (pairCursor) {
            // The pair cursor's value local: written after each key is read, read by the `{ k, v }` predicate.
            zipSndLocal = b.createLocal();
        }
        if (zipStep != null) {
            zipBase = b.createLocal();
            b.beginStoreLocal(zipBase);
              emitNode(zipStep.baseExpr(), b, argCount, localMap);
            b.endStoreLocal();
            zipLen = b.createLocal();
            b.beginStoreLocal(zipLen);
            if (zipStep.secondIsRange()) {
                // A range's length is end - start, floored at zero so an
                // inverted range contributes nothing rather than a negative
                // bound the comparison would read as "always exhausted".
                b.beginDirectSubtract();
                  emitNode(zipStep.endExpr(), b, argCount, localMap);
                  b.emitLoadLocal(zipBase);
                b.endDirectSubtract();
            } else {
                b.beginSeqSize();
                  b.emitLoadLocal(zipBase);
                b.endSeqSize();
            }
            b.endStoreLocal();
            zipCounter = b.createLocal();
            b.beginStoreLocal(zipCounter);
              b.emitLoadLongConstant(0L);
            b.endStoreLocal();
            zipSndLocal = b.createLocal();
            b.beginStoreLocal(zipSndLocal);
              b.emitLoadLongConstant(0L);
            b.endStoreLocal();
        }

        // ── Pre-allocate Take/Drop counter locals + DropWhile state ──
        var takeDropCounters = new java.util.ArrayList<com.oracle.truffle.api.bytecode.BytecodeLocal>();
        var dropWhileFlags = new java.util.ArrayList<com.oracle.truffle.api.bytecode.BytecodeLocal>();
        for (var stage : stages) {
            if (stage instanceof ClassifiedStage.TakeStep
                    || stage instanceof ClassifiedStage.DropStep) {
                var ctr = b.createLocal();
                b.beginStoreLocal(ctr);
                  b.emitLoadLongConstant(0L);
                b.endStoreLocal();
                takeDropCounters.add(ctr);
            } else if (stage instanceof ClassifiedStage.DropWhileStep) {
                // Boolean flag: starts TRUE (dropping), flips to FALSE permanently
                var flag = b.createLocal();
                b.beginStoreLocal(flag);
                  b.emitLoadObjectConstant(Boolean.TRUE);
                b.endStoreLocal();
                dropWhileFlags.add(flag);
            }
        }

        // ── Closures for capturing `{ k, v }` predicates, built ONCE ──
        var kvClosures = new java.util.IdentityHashMap<FilterPeel, com.oracle.truffle.api.bytecode.BytecodeLocal>();
        for (var stage : stages) {
            if (stage instanceof ClassifiedStage.FilterStep kvFs
                    && kvFs.peel().zipPair() != null && kvFs.peel().cmpRhsNode() != null) {
                var slot = b.createLocal();
                b.beginStoreLocal(slot);
                  emitNode(kvFs.peel().cmpRhsNode(), b, argCount, localMap);
                b.endStoreLocal();
                kvClosures.put(kvFs.peel(), slot);
            }
        }

        // ── While loop ──
        b.beginWhile();

        // Condition: cursor-based lists use !ListIsEmpty(cursor);
        // range/seq use the indexed i < bound;
        // step ranges use (step > 0 ? i < end : end < i).
        if (isCursor) {
            b.beginCursorHasNext();
              b.emitLoadLocal(cursorSlot);
            b.endCursorHasNext();
        } else if (isList) {
            b.beginDirectNot();
              b.beginListIsEmpty();
                b.emitLoadLocal(cursorSlot);
              b.endListIsEmpty();
            b.endDirectNot();
        } else if (hasStep) {
            // step > 0 ? (i < end) : (end < i)
            b.beginConditional();
              b.beginDirectLessThan();
                b.emitLoadLongConstant(0L); b.emitLoadLocal(stepSlot);
              b.endDirectLessThan();
              b.beginDirectLessThan();
                b.emitLoadLocal(iSlot); b.emitLoadLocal(boundSlot);
              b.endDirectLessThan();
              b.beginDirectLessThan();
                b.emitLoadLocal(boundSlot); b.emitLoadLocal(iSlot);
              b.endDirectLessThan();
            b.endConditional();
        } else {
            b.beginDirectLessThan();
              b.emitLoadLocal(iSlot); b.emitLoadLocal(boundSlot);
            b.endDirectLessThan();
        }

        b.beginBlock();

        // Load element into xSlot.
        b.beginStoreLocal(xSlot);
        if (isRange) {
            b.emitLoadLocal(iSlot);
        } else if (isCursor) {
            b.beginCursorNext();
              b.emitLoadLocal(cursorSlot);
            b.endCursorNext();
        } else if (isList) {
            b.beginListHead();
              b.emitLoadLocal(cursorSlot);
            b.endListHead();
        } else {
            b.beginSeqGet();
              b.emitLoadLocal(seqSlot); b.emitLoadLocal(iSlot);
            b.endSeqGet();
        }
        b.endStoreLocal();
        if (pairCursor) {
            b.beginStoreLocal(zipSndLocal);
              b.beginCursorValue();
                b.emitLoadLocal(cursorSlot);
              b.endCursorValue();
            b.endStoreLocal();
        }

        // ── Pipeline stages (shared across all modes) ──
        // SCOPES ARE UNWOUND IN REVERSE OPEN ORDER, which is why this is a list
        // and not the count it used to be. A filter opens an `IfThen`; a
        // flat_map opens a `While`, and the two nest EITHER WAY ROUND —
        // `flat_map(...).filter(...)` opens while-then-if, and
        // `filter(...).flat_map(...)` opens if-then-while. Closing all the
        // filters first, as a count must, is right for only one of those.
        var openScopes = new java.util.ArrayList<FusedScope>();
        int filterDepth = 0;
        int takeDropIdx = 0;
        // BRANCH-FREE FILTER (2026-12-24): ONE inline filter under an inline any / all / none / find is tested
        // together with the sink's predicate, `filter & p` (or `filter & !p` for all), both evaluated — so the
        // loop's only branch is the sink's exit, which is predictable. As a nested IfThen the filter was its own
        // branch, a coin flip per element over a set's hash order: cursorstages k1 (filter `v % 2 == 0`)
        // measured 6 922 ps/elem against 3 829 with an always-true filter. Not find_index (its counter counts
        // only elements the filter passes). MEZZE_NO_BRANCHFREE_FILTER=1 turns it off.
        ClassifiedStage.FilterStep sinkFilter = null;
        if (mode instanceof FusedSinkMode.ShortCircuit sc0
                && sc0.kind() != FusedSinkMode.ShortCircuitKind.FIND_INDEX
                && sc0.predPeel().zipPair() == null && sc0.predPeel().callHash() == null
                && stages.size() == 1 && stages.get(0) instanceof ClassifiedStage.FilterStep fs0
                && fs0.peel().zipPair() == null && fs0.peel().callHash() == null
                && System.getenv("MEZZE_NO_BRANCHFREE_FILTER") == null) {
            sinkFilter = fs0;
            if (System.getenv("MEZZE_CHAIN_CANON_EMIT_DEBUG") != null)
                System.err.println("[chain-canon-emit] branch-free filter in the sink");
        }
        for (var stage : stages) {
            if (stage == sinkFilter) continue;   // tested in the sink (above)
            switch (stage) {
                case ClassifiedStage.FilterStep fs -> {
                    b.beginIfThen();
                    if (fs.peel().zipPair() != null && kvClosures.containsKey(fs.peel())) {
                        // A capturing predicate: its closure was built before the loop.
                        b.beginCallIndirect();
                          b.emitLoadLocal(kvClosures.get(fs.peel()));
                          b.beginMakeRecord2(fs.peel().zipPair());
                            b.emitLoadLocal(xSlot);
                            b.emitLoadLocal(zipSndLocal);
                          b.endMakeRecord2();
                        b.endCallIndirect();
                    } else if (fs.peel().zipPair() != null) {
                        // p { k = element, v = the zip's second }: a direct call with
                        // a two-field record, which is name-keyed, so the predicate
                        // may have written its parameters in either order.
                        var kvTarget = resolveCallTarget(fs.peel().callHash());
                        if (kvTarget == null && language != null) {
                            kvTarget = language.getOrMintUserStub(fs.peel().callHash(), "fused_kv_pred");
                        }
                        b.beginCallDirectN(kvTarget);
                          b.beginMakeRecord2(fs.peel().zipPair());
                            b.emitLoadLocal(xSlot);
                            b.emitLoadLocal(zipSndLocal);
                          b.endMakeRecord2();
                        b.endCallDirectN();
                    } else
                      emitPredicateCheck(b, xSlot, fs.peel(), argCount, localMap);
                      b.beginBlock();
                    filterDepth++; openScopes.add(FusedScope.FILTER);
                }
                // The index of the element now passing, then the counter moves
                // on. Placed at the stage's own position, so it counts exactly
                // the elements that REACH the enumerate — a filter above it
                // drops elements that have already been numbered, which is what
                // `enumerate` means.
                case ClassifiedStage.EnumerateStep ignored -> {
                    b.beginStoreLocal(enumIndex);
                      b.emitLoadLocal(enumCounter);
                    b.endStoreLocal();
                    b.beginStoreLocal(enumCounter);
                      b.beginDirectAdd();
                        b.emitLoadLocal(enumCounter); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                }
                // The second source, advanced in lockstep. Same placement
                // rationale as the enumerate above: the counter moves once per
                // element that REACHES the zip, so a filter between the source
                // and the zip cannot desynchronise it — which is why the
                // "stops at the shorter" bound is this running check and not a
                // `min` computed before the loop.
                case ClassifiedStage.ZipStep zs -> {
                    // EXHAUSTION FIRST, before `.snd` is read: reading past the
                    // end is what "stops at the shorter" forbids, and for a seq
                    // it would be out of bounds rather than merely wrong.
                    b.beginIfThen();
                      b.beginDirectNot();
                        b.beginDirectLessThan();
                          b.emitLoadLocal(zipCounter); b.emitLoadLocal(zipLen);
                        b.endDirectLessThan();
                      b.endDirectNot();
                      b.beginBlock();
                        b.emitBranch(exitLabel);
                      b.endBlock();
                    b.endIfThen();
                    b.beginStoreLocal(zipSndLocal);
                    if (zs.secondIsRange()) {
                        // A counted range: the element IS base + counter.
                        b.beginDirectAdd();
                          b.emitLoadLocal(zipBase); b.emitLoadLocal(zipCounter);
                        b.endDirectAdd();
                    } else {
                        b.beginSeqGet();
                          b.emitLoadLocal(zipBase); b.emitLoadLocal(zipCounter);
                        b.endSeqGet();
                    }
                    b.endStoreLocal();
                    b.beginStoreLocal(zipCounter);
                      b.beginDirectAdd();
                        b.emitLoadLocal(zipCounter); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                }
                case ClassifiedStage.MapInline mi -> {
                    if (mi.leftIsIndex()) {
                        // `x.i <op> rhs` — the record's index field, which is
                        // the counter, never a materialised field read.
                        b.beginStoreLocal(xSlot);
                          beginInlineArithOp(mi.op(), b);
                            b.emitLoadLocal(enumIndex);
                            emitFLPOperand(mi.rhsLit(), mi.rhsNode(), b, argCount, localMap);
                          endInlineArithOp(mi.op(), b);
                        b.endStoreLocal();
                    } else if (mi.selfOp()) {
                        b.beginStoreLocal(xSlot);
                        emitInlineOpTwoLocals(mi.op(), xSlot, xSlot, b);
                        b.endStoreLocal();
                    } else {
                        emitMapperStep(b, xSlot, mi.op(), mi.rhsLit(), mi.rhsNode(),
                            null, false, null, argCount, localMap);
                    }
                }
                // The mapper's own body, with its parameter rewritten to the
                // loop's element local — and, over an enumerate record, `.val`
                // and `.i` resolved to the element and index locals.
                // THE INNER LOOP OPENS HERE and closes in the unwind, so
                // every stage after it and the sink run per INNER element.
                // The element local is rebound, which is what lets the rest of
                // the pipeline stay exactly as it is written for a flat chain.
                case ClassifiedStage.FlatMapStep fm -> {
                    b.beginStoreLocal(flatIdx);
                      emitFoldTree(fm.startBody(), -1, fm.paramSlot(), null, xSlot,
                                   SynthRec.NONE, null, b);
                    b.endStoreLocal();
                    b.beginStoreLocal(flatEnd);
                      emitFoldTree(fm.endBody(), -1, fm.paramSlot(), null, xSlot,
                                   SynthRec.NONE, null, b);
                    b.endStoreLocal();
                    b.beginWhile();
                      b.beginDirectLessThan();
                        b.emitLoadLocal(flatIdx); b.emitLoadLocal(flatEnd);
                      b.endDirectLessThan();
                      b.beginBlock();
                        // REBIND: from here down, the element IS the inner one.
                        b.beginStoreLocal(xSlot);
                          b.emitLoadLocal(flatIdx);
                        b.endStoreLocal();
                    openScopes.add(FusedScope.FLAT_MAP);
                }
                case ClassifiedStage.MapTree mt -> {
                    b.beginStoreLocal(xSlot);
                      emitFoldTree(mt.body(), -1, mt.paramSlot(), null, xSlot,
                                   mt.elemSynth(),
                                   companionLocalFor(mt.elemSynth(), enumIndex, zipSndLocal), b);
                    b.endStoreLocal();
                }
                case ClassifiedStage.MapCall mc -> {
                    emitMapperStep(b, xSlot, null, 0L, null,
                        mc.callHash(), mc.scalarABI(), mc.fieldName(),
                        argCount, localMap);
                }
                case ClassifiedStage.DropStep ds -> {
                    var ctr = takeDropCounters.get(takeDropIdx++);
                    b.beginStoreLocal(ctr);
                      b.beginDirectAdd();
                        b.emitLoadLocal(ctr); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                    b.beginIfThen();
                      b.beginDirectLessThan();
                        emitNode(ds.n(), b, argCount, localMap); b.emitLoadLocal(ctr);
                      b.endDirectLessThan();
                      b.beginBlock();
                    filterDepth++; openScopes.add(FusedScope.FILTER);
                }
                case ClassifiedStage.TakeStep ts -> {
                    // Counts the elements that REACH the take, the moment one passes it.
                    // It was incremented at the end of the loop body, i.e. only for
                    // elements that also survived every LATER stage: `drop(take(xs, 250),
                    // 101)` (take, then drop) let 250 post-drop elements through and summed
                    // indices 101..300; `filter(take(xs, n))` counted only the matches.
                    // FusedTakeDropOrderTest.
                    var ctr = takeDropCounters.get(takeDropIdx++);
                    b.beginIfThen();
                      b.beginDirectLessThan();
                        b.emitLoadLocal(ctr); emitNode(ts.n(), b, argCount, localMap);
                      b.endDirectLessThan();
                      b.beginBlock();
                    b.beginStoreLocal(ctr);
                      b.beginDirectAdd();
                        b.emitLoadLocal(ctr); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                    filterDepth++; openScopes.add(FusedScope.FILTER);
                }
                case ClassifiedStage.TakeWhileStep tw -> {
                    // When predicate fails, exit the entire loop immediately.
                    b.beginIfThen();
                      b.beginDirectNot();
                        emitPredicateCheck(b, xSlot, tw.peel(), argCount, localMap);
                      b.endDirectNot();
                      b.beginBlock();
                        b.emitBranch(exitLabel);
                      b.endBlock();
                    b.endIfThen();
                }
                case ClassifiedStage.DropWhileStep dw -> {
                    // Drop elements while the flag is true AND p(x) holds.
                    // Once p(x) fails (or flag is already false), flip the
                    // flag permanently and process the element.
                    //
                    // Emitted as:
                    //   shouldSkip = false
                    //   if (dropping) { if (p(x)) { shouldSkip = true } else { dropping = false } }
                    //   if (!shouldSkip) { ... process element ... }
                    //
                    // Uses a local shouldSkip instead of Conditional to avoid
                    // BDSL ternary semantics issues with boxed Boolean locals.
                    var flag = dropWhileFlags.remove(0);
                    var shouldSkip = b.createLocal();
                    b.beginStoreLocal(shouldSkip);
                      b.emitLoadObjectConstant(Boolean.FALSE);
                    b.endStoreLocal();
                    b.beginIfThen();
                      b.emitLoadLocal(flag);
                      b.beginBlock();
                        b.beginIfThenElse();
                          emitPredicateCheck(b, xSlot, dw.peel(), argCount, localMap);
                          b.beginBlock();
                            // p(x) true: still dropping, mark skip
                            b.beginStoreLocal(shouldSkip);
                              b.emitLoadObjectConstant(Boolean.TRUE);
                            b.endStoreLocal();
                          b.endBlock();
                          b.beginBlock();
                            // p(x) false: stop dropping
                            b.beginStoreLocal(flag);
                              b.emitLoadObjectConstant(Boolean.FALSE);
                            b.endStoreLocal();
                          b.endBlock();
                        b.endIfThenElse();
                      b.endBlock();
                    b.endIfThen();
                    b.beginIfThen();
                      b.beginDirectNot();
                        b.emitLoadLocal(shouldSkip);
                      b.endDirectNot();
                      b.beginBlock();
                    filterDepth++; openScopes.add(FusedScope.FILTER);
                }
            }
        }

        // ── Sink body (mode-specific) ──
        switch (mode) {
            case FusedSinkMode.Accumulate a -> {
                if (a.ignoreElement()) {
                    // Count: acc++
                    b.beginStoreLocal(accSlot);
                      b.beginDirectAdd();
                        b.emitLoadLocal(accSlot); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                } else {
                    // Fold: acc = acc <op> x
                    b.beginStoreLocal(accSlot);
                      emitInlineOpTwoLocals(a.op(), accSlot, xSlot, b);
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.AccumulateTree t -> {
                // acc = <the folder's own body, with its params rewritten to
                // the loop's locals>. When an Enumerate's record is still live
                // here, `x.val` and `x.i` are two of those locals — the gate in
                // `emitCanonicalIterChain` has already established that the
                // folder reads nothing else off the element.
                b.beginStoreLocal(accSlot);
                  emitFoldTree(t.body(), t.accParamSlot(), t.elemParamSlot(),
                               accSlot, xSlot, synthAtSink,
                               companionLocalFor(synthAtSink, enumIndex, zipSndLocal), b);
                b.endStoreLocal();
            }
            case FusedSinkMode.AccumulateCall ac -> {
                // acc = folder(acc, x). Reading `accSlot` inside its own store is
                // the same shape AccumulateTree uses: the loads are emitted before
                // the store takes effect.
                if (ac.argFieldNames().length == 3) {
                    // acc = folder { acc, k = x, v = zip's second }. There is no
                    // three-scalar call operation, so the arguments travel as a
                    // record, which the compiler removes once the folder is inlined.
                    b.beginStoreLocal(accSlot);
                      b.beginCallIndirect();
                        b.emitLoadLocal(folderSlot);
                        b.beginMakeRecord3(ac.argFieldNames());
                          // In the FOLDER'S parameter order, each value by its name.
                          for (String name : ac.argFieldNames()) {
                              b.emitLoadLocal(FOLD_ACC.equals(name) ? accSlot
                                      : "k".equals(name) ? xSlot : zipSndLocal);
                          }
                        b.endMakeRecord3();
                      b.endCallIndirect();
                    b.endStoreLocal();
                    break;
                }
                b.beginStoreLocal(accSlot);
                  b.beginCallIndirectScalar2(ac.argFieldNames());
                    b.emitLoadLocal(folderSlot);
                    // The two scalars travel in the folder's own parameter order.
                    if (FOLD_ACC.equals(ac.argFieldNames()[0])) {
                        b.emitLoadLocal(accSlot);
                        b.emitLoadLocal(xSlot);
                    } else {
                        b.emitLoadLocal(xSlot);
                        b.emitLoadLocal(accSlot);
                    }
                  b.endCallIndirectScalar2();
                b.endStoreLocal();
            }
            case FusedSinkMode.CallEach ce -> {
                var argCopy = b.createLocal();
                b.beginStoreLocal(argCopy);
                  b.emitLoadLocal(xSlot);
                b.endStoreLocal();
                var discardSlot = b.createLocal();
                b.beginStoreLocal(discardSlot);
                  emitCallOneArg(b, ce.target(), argCopy, ce.scalarABI(), ce.fieldName());
                b.endStoreLocal();
            }
            case FusedSinkMode.ShortCircuit sc -> {
                // Any:  if (p(x))  → found = true; Branch(exit)
                // All:  if (!p(x)) → found = true; Branch(exit)
                // Find: if (p(x))  → found = true; result = x; Branch(exit)
                // The Branch jumps past the While to exitLabel, eliminating
                // the per-iteration !found check entirely.
                b.beginIfThen();
                if (sinkFilter != null) b.beginDirectAnd();
                if (sinkFilter != null) emitPredicateCheck(b, xSlot, sinkFilter.peel(), argCount, localMap);
                if (sc.kind() == FusedSinkMode.ShortCircuitKind.ALL) {
                    b.beginDirectNot();
                      emitSinkPredicate(b, xSlot, zipSndLocal, sc.predPeel(), argCount, localMap);
                    b.endDirectNot();
                } else {
                    emitSinkPredicate(b, xSlot, zipSndLocal, sc.predPeel(), argCount, localMap);
                }
                if (sinkFilter != null) b.endDirectAnd();
                  b.beginBlock();
                    b.beginStoreLocal(foundSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                    if (sc.kind() == FusedSinkMode.ShortCircuitKind.FIND && pairCursor) {
                        // A map's `find` answers the ENTRY, `{ k, v }` — the record the predicate was called with.
                        b.beginStoreLocal(resultSlot);
                          b.beginMakeRecord2(sc.predPeel().zipPair());
                            b.emitLoadLocal(xSlot);
                            b.emitLoadLocal(zipSndLocal);
                          b.endMakeRecord2();
                        b.endStoreLocal();
                    } else if (sc.kind() == FusedSinkMode.ShortCircuitKind.FIND) {
                        b.beginStoreLocal(resultSlot);
                          b.emitLoadLocal(xSlot);
                        b.endStoreLocal();
                    }
                    // FIND_INDEX: resultSlot already holds the 0-based counter
                    // which IS the correct index — no overwrite needed.
                    b.emitBranch(exitLabel);
                  b.endBlock();
                b.endIfThen();
                // Increment FIND_INDEX counter (only reached when predicate
                // was false — Branch(exit) skips this for the matching element).
                if (sc.kind() == FusedSinkMode.ShortCircuitKind.FIND_INDEX) {
                    b.beginStoreLocal(resultSlot);
                      b.beginDirectAdd();
                        b.emitLoadLocal(resultSlot); b.emitLoadLongConstant(1L);
                      b.endDirectAdd();
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.ReduceOpt r -> {
                // First element → init; subsequent → acc = acc <op> x
                b.beginIfThenElse();
                  b.beginDirectNot();
                    b.emitLoadLocal(hasAccSlot);
                  b.endDirectNot();
                  b.beginBlock();
                    b.beginStoreLocal(accSlot);
                      b.emitLoadLocal(xSlot);
                    b.endStoreLocal();
                    b.beginStoreLocal(hasAccSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                  b.endBlock();
                  b.beginBlock();
                    b.beginStoreLocal(accSlot);
                      emitInlineOpTwoLocals(r.op(), accSlot, xSlot, b);
                    b.endStoreLocal();
                  b.endBlock();
                b.endIfThenElse();
            }
            case FusedSinkMode.Materialize ignored -> {
                if (useLongBuilder) {
                    b.beginStoreLocal(builderSlot);
                      b.beginLongSeqBuilderAdd();
                        b.emitLoadLocal(builderSlot);
                        b.emitLoadLocal(xSlot);
                      b.endLongSeqBuilderAdd();
                    b.endStoreLocal();
                } else {
                    var discardSlot2 = b.createLocal();
                    b.beginStoreLocal(discardSlot2);
                      b.beginSeqBuilderAdd();
                        b.emitLoadLocal(builderSlot);
                        b.emitLoadLocal(xSlot);
                      b.endSeqBuilderAdd();
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.ElementCapture ec -> {
                if (ec.kind() == FusedSinkMode.ElementCaptureKind.FIRST) {
                    // First surviving element: capture + exit loop.
                    b.beginStoreLocal(foundSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                    b.beginStoreLocal(resultSlot);
                      b.emitLoadLocal(xSlot);
                    b.endStoreLocal();
                    b.emitBranch(exitLabel);
                } else {
                    // Last: keep overwriting. foundSlot = true; resultSlot = x.
                    b.beginStoreLocal(foundSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                    b.beginStoreLocal(resultSlot);
                      b.emitLoadLocal(xSlot);
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.MinMaxLong mm -> {
                // First element → init; subsequent → update if better.
                //   if (!found || (isMax ? acc < x : x < acc)) { acc = x; found = true }
                b.beginIfThenElse();
                  b.beginDirectNot();
                    b.emitLoadLocal(foundSlot);
                  b.endDirectNot();
                  // Then: first element — unconditionally store.
                  b.beginBlock();
                    b.beginStoreLocal(accSlot);
                      b.emitLoadLocal(xSlot);
                    b.endStoreLocal();
                    b.beginStoreLocal(foundSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                  b.endBlock();
                  // Else: compare and conditionally update.
                  b.beginBlock();
                    b.beginIfThen();
                    if (mm.isMax()) {
                        // max: update when acc < x
                        b.beginDirectLessThan();
                          b.emitLoadLocal(accSlot); b.emitLoadLocal(xSlot);
                        b.endDirectLessThan();
                    } else {
                        // min: update when x < acc
                        b.beginDirectLessThan();
                          b.emitLoadLocal(xSlot); b.emitLoadLocal(accSlot);
                        b.endDirectLessThan();
                    }
                      b.beginBlock();
                        b.beginStoreLocal(accSlot);
                          b.emitLoadLocal(xSlot);
                        b.endStoreLocal();
                      b.endBlock();
                    b.endIfThen();
                  b.endBlock();
                b.endIfThenElse();
            }
            case FusedSinkMode.ScanAccum sa -> {
                // acc = acc <op> x; builder.add(acc)
                b.beginStoreLocal(accSlot);
                  emitInlineOpTwoLocals(sa.op(), accSlot, xSlot, b);
                b.endStoreLocal();
                if (useLongBuilder) {
                    b.beginStoreLocal(builderSlot);
                      b.beginLongSeqBuilderAdd();
                        b.emitLoadLocal(builderSlot);
                        b.emitLoadLocal(accSlot);
                      b.endLongSeqBuilderAdd();
                    b.endStoreLocal();
                } else {
                    var discardSlot3 = b.createLocal();
                    b.beginStoreLocal(discardSlot3);
                      b.beginSeqBuilderAdd();
                        b.emitLoadLocal(builderSlot);
                        b.emitLoadLocal(accSlot);
                      b.endSeqBuilderAdd();
                    b.endStoreLocal();
                }
            }
            case FusedSinkMode.MinMaxByKey mmb -> {
                // key = f(x); if (!found || key </> bestKey) { bestKey = key; acc = x; found = true }
                var argCopy = b.createLocal();
                b.beginStoreLocal(argCopy);
                  b.emitLoadLocal(xSlot);
                b.endStoreLocal();
                var keySlot = b.createLocal();
                b.beginStoreLocal(keySlot);
                  emitCallOneArg(b, mmb.keyFn(), argCopy, mmb.scalarABI(), mmb.fieldName());
                b.endStoreLocal();
                b.beginIfThenElse();
                  b.beginDirectNot();
                    b.emitLoadLocal(foundSlot);
                  b.endDirectNot();
                  // Then: first element — unconditionally store.
                  b.beginBlock();
                    b.beginStoreLocal(accSlot);
                      b.emitLoadLocal(xSlot);
                    b.endStoreLocal();
                    b.beginStoreLocal(resultSlot);
                      b.emitLoadLocal(keySlot);
                    b.endStoreLocal();
                    b.beginStoreLocal(foundSlot);
                      b.emitLoadObjectConstant(Boolean.TRUE);
                    b.endStoreLocal();
                  b.endBlock();
                  // Else: compare and conditionally update.
                  b.beginBlock();
                    b.beginIfThen();
                    if (mmb.isMax()) {
                        // max_by: update when bestKey < key
                        b.beginDirectLessThan();
                          b.emitLoadLocal(resultSlot); b.emitLoadLocal(keySlot);
                        b.endDirectLessThan();
                    } else {
                        // min_by: update when key < bestKey
                        b.beginDirectLessThan();
                          b.emitLoadLocal(keySlot); b.emitLoadLocal(resultSlot);
                        b.endDirectLessThan();
                    }
                      b.beginBlock();
                        b.beginStoreLocal(accSlot);
                          b.emitLoadLocal(xSlot);
                        b.endStoreLocal();
                        b.beginStoreLocal(resultSlot);
                          b.emitLoadLocal(keySlot);
                        b.endStoreLocal();
                      b.endBlock();
                    b.endIfThen();
                  b.endBlock();
                b.endIfThenElse();
            }
            case FusedSinkMode.PartitionPred pp -> {
                // if p(x) → passBuilder.add(x) else → failBuilder.add(x)
                b.beginIfThenElse();
                  emitPredicateCheck(b, xSlot, pp.predPeel(), argCount, localMap);
                  // Then: pass
                  b.beginBlock();
                    var discardP = b.createLocal();
                    b.beginStoreLocal(discardP);
                      b.beginSeqBuilderAdd();
                        b.emitLoadLocal(builderSlot);
                        b.emitLoadLocal(xSlot);
                      b.endSeqBuilderAdd();
                    b.endStoreLocal();
                  b.endBlock();
                  // Else: fail
                  b.beginBlock();
                    var discardF = b.createLocal();
                    b.beginStoreLocal(discardF);
                      b.beginSeqBuilderAdd();
                        b.emitLoadLocal(resultSlot);
                        b.emitLoadLocal(xSlot);
                      b.endSeqBuilderAdd();
                    b.endStoreLocal();
                  b.endBlock();
                b.endIfThenElse();
            }
        }

        // ── Close stages (shared) ──
        for (int j = openScopes.size() - 1; j >= 0; j--) {
            if (openScopes.get(j) == FusedScope.FILTER) {
                  b.endBlock();
                b.endIfThen();
            } else {
                // The inner index advances at the END of the inner body, so
                // every stage after the flat_map and the sink itself have
                // already run for this inner element.
                b.beginStoreLocal(flatIdx);
                  b.beginDirectAdd();
                    b.emitLoadLocal(flatIdx); b.emitLoadLongConstant(1L);
                  b.endDirectAdd();
                b.endStoreLocal();
                  b.endBlock();
                b.endWhile();
            }
        }
        // Advance: cursor = ListTail(cursor) for lists;
        //          i += step for step ranges; i++ otherwise.
        if (isCursor) {
            // CursorNext already advanced.
        } else if (isList) {
            b.beginStoreLocal(cursorSlot);
              b.beginListTail();
                b.emitLoadLocal(cursorSlot);
              b.endListTail();
            b.endStoreLocal();
        } else {
            b.beginStoreLocal(iSlot);
              b.beginDirectAdd();
                b.emitLoadLocal(iSlot);
                if (hasStep) {
                    b.emitLoadLocal(stepSlot);
                } else {
                    b.emitLoadLongConstant(1L);
                }
              b.endDirectAdd();
            b.endStoreLocal();
        }

        b.endBlock();
        b.endWhile();

        // #442 — land here when Branch(exitLabel) fires from a ShortCircuit
        // sink, TakeWhile stage, or First capture.
        if (exitLabel != null) {
            b.emitLabel(exitLabel);
        }

        // ── Post-loop result (mode-specific) ──
        switch (mode) {
            case FusedSinkMode.Accumulate ignored ->
                b.emitLoadLocal(accSlot);
            case FusedSinkMode.AccumulateTree ignored ->
                b.emitLoadLocal(accSlot);
            case FusedSinkMode.AccumulateCall ignored ->
                b.emitLoadLocal(accSlot);
            case FusedSinkMode.CallEach ignored ->
                b.emitLoadObjectConstant(com.mezze.interpreter.values.MezzeRecord.empty());
            case FusedSinkMode.ShortCircuit sc -> {
                switch (sc.kind()) {
                    case ANY -> b.emitLoadLocal(foundSlot);
                    case ALL, NONE -> {
                        // ALL: !found (found means a non-match was seen)
                        // NONE: !found (found means a match was seen → none is false)
                        b.beginDirectNot();
                          b.emitLoadLocal(foundSlot);
                        b.endDirectNot();
                    }
                    case FIND, FIND_INDEX -> {
                        b.beginConditional();
                          b.emitLoadLocal(foundSlot);
                          b.beginMakeVariantSingleFieldPayload(SOME_TAG,
                              com.mezze.language.ast.BuiltinTypes.SOME, com.mezze.language.ast.BuiltinTypes.VAL_FIELD);
                            b.emitLoadLocal(resultSlot);
                          b.endMakeVariantSingleFieldPayload();
                          b.emitMakeVariantNoPayload(NONE_TAG,
                              com.mezze.language.ast.BuiltinTypes.NONE);
                        b.endConditional();
                    }
                }
            }
            case FusedSinkMode.ReduceOpt ignored -> {
                b.beginConditional();
                  b.emitLoadLocal(hasAccSlot);
                  b.beginMakeVariantSingleFieldPayload(SOME_TAG,
                      com.mezze.language.ast.BuiltinTypes.SOME, com.mezze.language.ast.BuiltinTypes.VAL_FIELD);
                    b.emitLoadLocal(accSlot);
                  b.endMakeVariantSingleFieldPayload();
                  b.emitMakeVariantNoPayload(NONE_TAG,
                      com.mezze.language.ast.BuiltinTypes.NONE);
                b.endConditional();
            }
            case FusedSinkMode.Materialize m -> {
                if (useLongBuilder && m.target() == FusedSinkMode.MaterializeTarget.LIST) {
                    b.beginLongSeqBuilderToList();
                      b.emitLoadLocal(builderSlot);
                    b.endLongSeqBuilderToList();
                } else if (useLongBuilder) {
                    b.beginLongSeqBuilderToSeq();
                      b.emitLoadLocal(builderSlot);
                    b.endLongSeqBuilderToSeq();
                } else if (m.target() == FusedSinkMode.MaterializeTarget.SEQ) {
                    b.beginSeqBuilderToSeq();
                      b.emitLoadLocal(builderSlot);
                    b.endSeqBuilderToSeq();
                } else {
                    b.beginSeqBuilderToList();
                      b.emitLoadLocal(builderSlot);
                    b.endSeqBuilderToList();
                }
            }
            case FusedSinkMode.ElementCapture ignored -> {
                // First/Last → Option: Some{val=result} if found, else None
                b.beginConditional();
                  b.emitLoadLocal(foundSlot);
                  b.beginMakeVariantSingleFieldPayload(SOME_TAG,
                      com.mezze.language.ast.BuiltinTypes.SOME, com.mezze.language.ast.BuiltinTypes.VAL_FIELD);
                    b.emitLoadLocal(resultSlot);
                  b.endMakeVariantSingleFieldPayload();
                  b.emitMakeVariantNoPayload(NONE_TAG,
                      com.mezze.language.ast.BuiltinTypes.NONE);
                b.endConditional();
            }
            case FusedSinkMode.MinMaxLong ignored -> {
                // Min/Max → Option: Some{val=acc} if found, else None
                b.beginConditional();
                  b.emitLoadLocal(foundSlot);
                  b.beginMakeVariantSingleFieldPayload(SOME_TAG,
                      com.mezze.language.ast.BuiltinTypes.SOME, com.mezze.language.ast.BuiltinTypes.VAL_FIELD);
                    b.emitLoadLocal(accSlot);
                  b.endMakeVariantSingleFieldPayload();
                  b.emitMakeVariantNoPayload(NONE_TAG,
                      com.mezze.language.ast.BuiltinTypes.NONE);
                b.endConditional();
            }
            case FusedSinkMode.ScanAccum ignored -> {
                // Scan always produces a Seq of accumulated values.
                if (useLongBuilder) {
                    b.beginLongSeqBuilderToSeq();
                      b.emitLoadLocal(builderSlot);
                    b.endLongSeqBuilderToSeq();
                } else {
                    b.beginSeqBuilderToSeq();
                      b.emitLoadLocal(builderSlot);
                    b.endSeqBuilderToSeq();
                }
            }
            case FusedSinkMode.MinMaxByKey ignored -> {
                // Min_by/Max_by → Option: Some{val=acc} if found, else None
                b.beginConditional();
                  b.emitLoadLocal(foundSlot);
                  b.beginMakeVariantSingleFieldPayload(SOME_TAG,
                      com.mezze.language.ast.BuiltinTypes.SOME, com.mezze.language.ast.BuiltinTypes.VAL_FIELD);
                    b.emitLoadLocal(accSlot);
                  b.endMakeVariantSingleFieldPayload();
                  b.emitMakeVariantNoPayload(NONE_TAG,
                      com.mezze.language.ast.BuiltinTypes.NONE);
                b.endConditional();
            }
            case FusedSinkMode.PartitionPred ignored -> {
                // Partition → {pass = passSeq, fail = failSeq}
                b.beginMakeRecord(new String[] { "pass", "fail" });
                  b.beginSeqBuilderToSeq();
                    b.emitLoadLocal(builderSlot);
                  b.endSeqBuilderToSeq();
                  b.beginSeqBuilderToSeq();
                    b.emitLoadLocal(resultSlot);
                  b.endSeqBuilderToSeq();
                b.endMakeRecord();
            }
        }

        b.endBlock();
    }

    /**
     * #437 — classify a MakeLambdaIR whose body is
     * {@code (ReadLocal(paramSlot) <op> LongLit)} or the equivalent
     * CallDirect-to-arith-op shape (mono-desugared form). Returns null
     * on captures, wrong arity, or any body pattern we don't recognize.
     */
    private static final class UnaryLitShape {
        final InlineOp op; final long rhsLit;
        /** #515 — when non-null, RHS is emitted via {@link #emitNode} instead
         *  of a raw long literal. Used to plumb captured RHS operands
         *  (e.g. {@code {x} -> x * factor} where {@code factor} is captured).
         *  Set to a {@link ReadLocalIR} pointing at the outer frame slot
         *  the lambda's capture[idx].slot refers to. */
        final NodeIR rhsNode;
        /** True when both operands are the parameter itself (e.g. {@code x * x}).
         *  Emit side uses {@code xSlot <op> xSlot} instead of xSlot <op> rhs. */
        final boolean selfOp;
        /** #442 Day 9 — non-null when the mapper body is a call to a pure
         *  user function (rather than {@code x <op> lit}). When set,
         *  {@code op} is null and {@code rhsLit} is ignored;
         *  {@code callScalarABI} and {@code callFieldName} describe the
         *  original callsite ABI: whether the arg was raw scalar or a
         *  MakeRecord{field=arg} wrapper, and (for record-ABI) which
         *  field name held it. */
        final Hash callHash;
        final boolean callScalarABI;
        final String callFieldName;
        /** True when the body reads `x.i` — the enumerate counter — rather than
         *  the element. Only reachable after an Enumerate stage. */
        boolean leftIsIndex;
        UnaryLitShape withLeftIsIndex() { this.leftIsIndex = true; return this; }
        UnaryLitShape(InlineOp op, long rhsLit) {
            this.op = op; this.rhsLit = rhsLit; this.rhsNode = null; this.selfOp = false;
            this.callHash = null; this.callScalarABI = false; this.callFieldName = null;
        }
        UnaryLitShape(InlineOp op, NodeIR rhsNode) {
            this.op = op; this.rhsLit = 0L; this.rhsNode = rhsNode; this.selfOp = false;
            this.callHash = null; this.callScalarABI = false; this.callFieldName = null;
        }
        /** Shape E: param <op> param (e.g. x * x). */
        UnaryLitShape(InlineOp op, boolean selfOp) {
            this.op = op; this.rhsLit = 0L; this.rhsNode = null; this.selfOp = selfOp;
            this.callHash = null; this.callScalarABI = false; this.callFieldName = null;
        }
        UnaryLitShape(Hash callHash, boolean callScalarABI, String callFieldName) {
            this.op = null; this.rhsLit = 0L; this.rhsNode = null; this.selfOp = false;
            this.callHash = callHash;
            this.callScalarABI = callScalarABI;
            this.callFieldName = callFieldName;
        }
    }
    /**
     * #438 — classify a unary predicate lambda for filter fusion.
     * Recognizes both simple {@code {x} -> x <cmpOp> lit} and compound
     * {@code {x} -> (x <preOp> lit1) <cmpOp> lit2}. Compound form covers
     * the common {@code x % 2 == 0} shape. Returns null on anything else.
     * Comparison op restricted to EQ/NEQ/LT/LE/GT/GE (Bool-producing);
     * pre-transform op restricted to arith ADD/SUB/MUL/DIV/MOD.
     */
    private static final class PredShape {
        final InlineOp preOp; final long preRhs; final NodeIR preRhsNode;
        final InlineOp cmpOp; final long cmpRhs; final NodeIR cmpRhsNode;
        /** #442 Day 9 — non-null when predicate body is a call to a pure
         *  Bool-returning user function. Other fields null/0 in that case;
         *  {@code callScalarABI} and {@code callFieldName} describe the
         *  original callsite ABI. */
        final Hash callHash;
        final boolean callScalarABI;
        final String callFieldName;
        PredShape(InlineOp preOp, long preRhs, InlineOp cmpOp, long cmpRhs) {
            this(preOp, preRhs, null, cmpOp, cmpRhs, null);
        }
        /** #515 — extended constructor lifting Node forms for captured RHSs. */
        PredShape(InlineOp preOp, long preRhs, NodeIR preRhsNode,
                  InlineOp cmpOp, long cmpRhs, NodeIR cmpRhsNode) {
            this.preOp = preOp; this.preRhs = preRhs; this.preRhsNode = preRhsNode;
            this.cmpOp = cmpOp; this.cmpRhs = cmpRhs; this.cmpRhsNode = cmpRhsNode;
            this.callHash = null; this.callScalarABI = false; this.callFieldName = null;
        }
        PredShape(Hash callHash, boolean callScalarABI, String callFieldName) {
            this.preOp = null; this.preRhs = 0L; this.preRhsNode = null;
            this.cmpOp = null; this.cmpRhs = 0L; this.cmpRhsNode = null;
            this.callHash = callHash;
            this.callScalarABI = callScalarABI;
            this.callFieldName = callFieldName;
        }
    }
    /**
     * A native arith/compare call still carrying its argument record, rewritten
     * to the inline op it denotes. Any other body is returned unchanged.
     *
     * The registry that says `__native_int_lt` IS `LT` belongs to the
     * interpreter, so the compiler cannot collapse this itself and the call
     * reaches the lambda classifiers intact wherever monomorphisation did not
     * inline the impl. {@link #classifyFolderBody} already recognises the form;
     * the UNARY classifiers did not, so a predicate like `{x} -> x < n` with `n`
     * captured was unclassifiable — and an unclassifiable stage declines the
     * WHOLE chain.
     *
     * MEASURED: a pipeline reached through a higher-order parameter ran at
     * 71000 ps/elem against 90 called directly, because that copy's predicate
     * was left in this form and the chain fell back to the lazy walker —
     * `IterNatives.foldRange`, caught OSR-compiling in the slow run and absent
     * from the fast one. Writing the types out made it fast, which is the
     * signature of a cliff that inference alone should not be able to create:
     * fusion must not depend on whether mono happened to fire.
     *
     * ORDER IS PRESERVED, not assumed. A record evaluates its fields in the
     * order they are WRITTEN while an InlineBinaryOp evaluates left then right,
     * and an operand can be a call — so the record form collapses only when the
     * written order already matches the signature's parameter order. Same
     * reasoning as the emission-time collapse in {@link #emitNode}.
     */
    static NodeIR normalizeNativeArith(NodeIR body) {  // package-visible for NativeArithNormalisationTest
        if (!(body instanceof CallNativeIR nat)) return body;
        var sig = com.mezze.language.truffleir.NativeSignatures.INSTANCE.signatureOf(nat.getName());
        if (sig == null || sig.getInlineOp() == null || sig.getParams().size() != 2) return body;
        NodeIR[] operands = new NodeIR[2];
        if (nat.isScalarABI()) {
            if (nat.getArgs().size() != 2) return body;
            operands[0] = nat.getArgs().get(0);
            operands[1] = nat.getArgs().get(1);
        } else {
            if (!(nat.getArg() instanceof MakeRecordIR rec)) return body;
            if (rec.getFields().size() != 2) return body;
            for (int i = 0; i < 2; i++) {
                var fld = rec.getFields().get(i);
                int at = sig.indexOf(fld.getName());
                // `at != i` means the fields were written in the other order,
                // so collapsing would reorder two evaluations.
                if (at != i) return body;
                operands[at] = fld.getValue();
            }
        }
        if (operands[0] == null || operands[1] == null) return body;
        return new InlineBinaryOpIR(sig.getInlineOp(), operands[0], operands[1], nat.getSrc());
    }

    private PredShape classifyUnaryPredicateLambda(MakeLambdaIR ml, MezzeLanguage language) {
        // #515 — captures OK: RHS resolution below lifts ReadCaptureIR(i)
        // to a ReadLocalIR(ml.captures[i].slot) at emit time. Call-form
        // (Shape D) still refuses captures — a captured user_pred callee
        // isn't safe to inline as an if-condition without further work.
        var caps = ml.getCaptures();
        var fnIR = language.lookupFunctionIR(ml.getFunctionHash());
        if (fnIR == null) return null;
        if (fnIR.getCaptureSlots().size() != caps.size()) return null;
        if (fnIR.getParamSlots().size() != 1) return null;
        // A PREDICATE WITH LOCALS — `{ x } -> do let y = x * 2; y < 0` — is no shape the
        // matchers below know, and it used to be refused HERE, before they ran. A
        // refusal declines the whole chain: MEASURED 2026-12-18, `bench/cases/collfold`
        // kernels 15/16, `seq::any` over 200 000 Ints — 233 ps/elem with a plain
        // predicate, 5 131 with a `let` in it. Shape F below already handles any
        // capture-free predicate by calling it from the fused loop; a lambda with
        // locals goes straight there.
        if (!fnIR.getLocalSlots().isEmpty()) {
            return caps.isEmpty()
                ? new PredShape(ml.getFunctionHash(), /*callScalarABI=*/ true, /*callFieldName=*/ null)
                : null;
        }
        // Zero captures + one param → param slot = 0.
        // N captures + one param → param slot = captureCount (frame layout
        //   is [captures..., params..., locals...]). Adjust below.
        int paramSlot = caps.size();
        NodeIR body = normalizeNativeArith(fnIR.getBody());
        // #442 Day 9 — Shape D first: arbitrary pure single-arg call.
        //   {x} -> user_pred { arg = x }   returning Bool
        // Same 2 recognized IR forms as classifyUnaryLiteralLambda's Shape D.
        // Purity gate: callee must be pure (no PerformOpIR transitively).
        // We don't verify the return type is Bool here — the peel is used
        // as an `if` condition, so a non-Bool would crash at emit time in
        // BDSL's IfThen. In practice the typechecker rejected the source
        // before we got here if the predicate wasn't Bool-valued.
        if (caps.isEmpty() && body instanceof CallDirectIR call && call.getTargetHash() != null) {
            if (call.isScalarABI() && call.getArgs().size() == 1
                    && call.getArgs().get(0) instanceof ReadLocalIR llp1
                    && llp1.getSlot() == paramSlot
                    && isPureSingleArgCallee(call.getTargetHash())) {
                return new PredShape(call.getTargetHash(),
                    /*callScalarABI=*/ true, /*callFieldName=*/ null);
            }
            if (!call.isScalarABI() && call.getArgs().size() == 1
                    && call.getArgs().get(0) instanceof MakeRecordIR mrp
                    && mrp.getFields().size() == 1
                    && mrp.getFields().get(0).getValue() instanceof ReadLocalIR llp2
                    && llp2.getSlot() == paramSlot
                    && isPureSingleArgCallee(call.getTargetHash())) {
                return new PredShape(call.getTargetHash(),
                    /*callScalarABI=*/ false,
                    /*callFieldName=*/ mrp.getFields().get(0).getName());
            }
        }
        // Extract outer op: (LHS <cmpOp> LongLit-or-Capture). LHS is either
        // ReadLocal(paramSlot) [simple] or another binary op [compound].
        // The inner matcher uses paramSlot=0; rebuild body with param slot
        // shift so `leftIsParam` picks up the correct slot when captures
        // are present. Simpler: adjust the check below to also accept
        // ReadLocal(paramSlot).
        // A COMPARISON SHAPE IS A LONG SHAPE. Its peel is emitted as an inline long
        // compare (and FusedLongPipeline takes its right-hand side as a long child), so
        // it is only sound when the element IS an Int. `http::segments`' `{ x } -> x != ""`
        // lowers in the stdlib to an InlineBinaryOp(NEQ, StringLit) that Shape A′ took:
        // every call died in FusedLongPipeline with a String in its long `filterCmpRhs`
        // (NonLongPredicateFusionTest). Any other element kind calls the predicate.
        boolean paramLong = fnIR.getParamSlots().get(0) == SlotKind.LONG;
        var outer = paramLong ? matchBinaryOpAgainstConstOrCapture(body, caps, paramSlot) : null;
        if (outer == null) {
            // Shape F: general catch-all for any capture-free single-param
            // predicate lambda whose body couldn't be classified inline.
            // Call the lambda function directly — it returns Bool, usable
            // as an if-condition. Same rationale as classifyUnaryLiteralLambda's
            // Shape F. The canonicalizer's isEffectSafe gate validates the chain.
            if (caps.isEmpty()) {
                if (System.getenv("MEZZE_CHAIN_CANON_EMIT_DEBUG") != null)
                    System.err.println("[pred-classify] CALL fallback for body="
                        + body.getClass().getSimpleName());
                return new PredShape(ml.getFunctionHash(),
                        /*callScalarABI=*/ true, /*callFieldName=*/ null);
            }
            return null;
        }
        // Outer must be a comparison op — predicate produces Bool.
        switch (outer.op) {
            case EQ, NEQ, LT, LE, GT, GE -> {}
            default -> { return null; }
        }
        // Simple form: LHS is ReadLocal(paramSlot).
        if (outer.leftIsParam) {
            return new PredShape(null, 0L, null, outer.op, outer.rhsLit, outer.rhsNode);
        }
        // Compound form: LHS is another binary op with the same shape.
        var inner = matchBinaryOpAgainstConstOrCapture(outer.leftNode, caps, paramSlot);
        if (inner == null || !inner.leftIsParam) return null;
        switch (inner.op) {
            case ADD, SUB, MUL, DIV, MOD -> {}
            default -> { return null; }
        }
        return new PredShape(inner.op, inner.rhsLit, inner.rhsNode,
                             outer.op, outer.rhsLit, outer.rhsNode);
    }

    /**
     * #515 — matcher for {@code (ReadLocal(paramSlot) <op> rhs)} where
     * {@code rhs} is a {@link LongLitIR} or a {@link ReadCaptureIR}.
     * The pre-existing {@link #matchBinaryOpAgainstLongLit} assumed
     * paramSlot=0 for its {@code leftIsParam} flag; with captures, the
     * param sits at slot {@code captures.size()}. This version threads
     * paramSlot and capture-lifting through.
     */
    private BinaryLitMatch matchBinaryOpAgainstConstOrCapture(
            NodeIR n,
            java.util.List<com.mezze.language.truffleir.CaptureIR> caps,
            int paramSlot) {
        // Shape A: InlineBinaryOp(?, rhs).
        if (n instanceof InlineBinaryOpIR bin) {
            NodeIR right = bin.getRight();
            boolean lp = bin.getLeft() instanceof ReadLocalIR l && l.getSlot() == paramSlot;
            if (right instanceof LongLitIR rr) {
                return new BinaryLitMatch(bin.getOp(), rr.getValue(), lp, lp ? null : bin.getLeft());
            }
            NodeIR lifted = liftCaptureRhs(right, caps);
            if (lifted != null) {
                return new BinaryLitMatch(bin.getOp(), lifted, lp, lp ? null : bin.getLeft());
            }
            // #442 Shape A′: RHS is any parameter-free expression (e.g.
            // ReadGlobalByHash(n) - 10). The emitter will evaluate it inline
            // in the fused loop; for side-effect-free expressions on globals/
            // literals this is correct and avoids a full function call.
            if (isParamFree(right, paramSlot)) {
                return new BinaryLitMatch(bin.getOp(), right, lp, lp ? null : bin.getLeft());
            }
        }
        // Shape B: CallDirect (scalar-ABI) to a KnownArithOps target.
        if (n instanceof CallDirectIR call
                && call.isScalarABI()
                && call.getArgs().size() == 2) {
            var op = KnownArithOps.lookup(call.getTargetHash());
            if (op == null) return null;
            NodeIR right = call.getArgs().get(1);
            boolean lp = call.getArgs().get(0) instanceof ReadLocalIR l && l.getSlot() == paramSlot;
            if (right instanceof LongLitIR rr) {
                return new BinaryLitMatch(op, rr.getValue(), lp, lp ? null : call.getArgs().get(0));
            }
            NodeIR lifted = liftCaptureRhs(right, caps);
            if (lifted != null) {
                return new BinaryLitMatch(op, lifted, lp, lp ? null : call.getArgs().get(0));
            }
            // #442 Shape B′: parameter-free RHS expression.
            if (isParamFree(right, paramSlot)) {
                return new BinaryLitMatch(op, right, lp, lp ? null : call.getArgs().get(0));
            }
        }
        // Shape C: CallIndirect(function=ReadField(?, opName), arg=MakeRecord{it, r=LongLit-or-Capture}).
        if (n instanceof CallIndirectIR ind
                && ind.getFunction() instanceof ReadFieldIR rf
                && ind.getArg() instanceof MakeRecordIR argMr
                && argMr.getFields().size() == 2) {
            var op = ABILITY_OP_NAMES.get(rf.getFieldName());
            if (op == null) return null;
            NodeIR rExpr = null;
            for (var fld : argMr.getFields()) {
                if ("r".equals(fld.getName())) rExpr = fld.getValue();
            }
            if (rExpr == null) return null;
            NodeIR lhs = rf.getRecord();
            boolean lp = lhs instanceof ReadLocalIR ll && ll.getSlot() == paramSlot;
            if (rExpr instanceof LongLitIR ll2) {
                return new BinaryLitMatch(op, ll2.getValue(), lp, lp ? null : lhs);
            }
            NodeIR lifted = liftCaptureRhs(rExpr, caps);
            if (lifted != null) {
                return new BinaryLitMatch(op, lifted, lp, lp ? null : lhs);
            }
            // #442 Shape C′: parameter-free expression RHS — e.g.
            // (x > (n - 10)) where RHS is CallIndirect(ReadField(n,__sub__),{it=n,r=10}).
            if (isParamFree(rExpr, paramSlot)) {
                return new BinaryLitMatch(op, rExpr, lp, lp ? null : lhs);
            }
        }
        return null;
    }

    /**
     * Result of matching a binary op against a LongLit right operand.
     * {@link #leftIsParam} true iff LHS is {@code ReadLocal(paramSlot=0)}
     * — in that case {@link #leftNode} is not set (null); otherwise
     * {@link #leftNode} is the LHS NodeIR for further inspection.
     *
     * <p>#515 — RHS may also be a {@link ReadCaptureIR} lifted to a
     * {@code ReadLocalIR} on the outer frame. When {@link #rhsNode} is
     * non-null it wins over {@link #rhsLit}.
     */
    private static final class BinaryLitMatch {
        final InlineOp op; final long rhsLit; final NodeIR rhsNode;
        final boolean leftIsParam; final NodeIR leftNode;
        BinaryLitMatch(InlineOp op, long rhsLit, boolean leftIsParam, NodeIR leftNode) {
            this.op = op; this.rhsLit = rhsLit; this.rhsNode = null;
            this.leftIsParam = leftIsParam; this.leftNode = leftNode;
        }
        BinaryLitMatch(InlineOp op, NodeIR rhsNode, boolean leftIsParam, NodeIR leftNode) {
            this.op = op; this.rhsLit = 0L; this.rhsNode = rhsNode;
            this.leftIsParam = leftIsParam; this.leftNode = leftNode;
        }
    }
    /**
     * #515 — matcher for {@code (lhs <op> rhs)} where {@code rhs} is
     * either a {@link LongLitIR} or a {@link ReadCaptureIR} that we
     * resolve against {@code capturesOnEnclosing} into a
     * {@link ReadLocalIR} on the outer frame. Pass an empty list to
     * refuse capture-based RHS.
     */
    private BinaryLitMatch matchBinaryOpAgainstLongLit(NodeIR n,
                                                       java.util.List<com.mezze.language.truffleir.CaptureIR> capturesOnEnclosing) {
        // Shape A: InlineBinaryOp(?, LongLit) — inline arith on a long RHS.
        if (n instanceof InlineBinaryOpIR bin) {
            NodeIR right = bin.getRight();
            NodeIR liftedRhs = liftCaptureRhs(right, capturesOnEnclosing);
            if (right instanceof LongLitIR rr) {
                boolean lp = bin.getLeft() instanceof ReadLocalIR l && l.getSlot() == 0;
                return new BinaryLitMatch(bin.getOp(), rr.getValue(), lp, lp ? null : bin.getLeft());
            }
            if (liftedRhs != null) {
                boolean lp = bin.getLeft() instanceof ReadLocalIR l && l.getSlot() == 0;
                return new BinaryLitMatch(bin.getOp(), liftedRhs, lp, lp ? null : bin.getLeft());
            }
        }
        // Shape B: CallDirect (scalar-ABI) to a KnownArithOps target with 2 args.
        if (n instanceof CallDirectIR call
                && call.isScalarABI()
                && call.getArgs().size() == 2) {
            var op = KnownArithOps.lookup(call.getTargetHash());
            if (op == null) return null;
            NodeIR right = call.getArgs().get(1);
            if (right instanceof LongLitIR rr) {
                boolean lp = call.getArgs().get(0) instanceof ReadLocalIR l && l.getSlot() == 0;
                return new BinaryLitMatch(op, rr.getValue(), lp, lp ? null : call.getArgs().get(0));
            }
            NodeIR liftedRhs = liftCaptureRhs(right, capturesOnEnclosing);
            if (liftedRhs != null) {
                boolean lp = call.getArgs().get(0) instanceof ReadLocalIR l && l.getSlot() == 0;
                return new BinaryLitMatch(op, liftedRhs, lp, lp ? null : call.getArgs().get(0));
            }
        }
        // Shape C: CallIndirect(function=ReadField(?, opName), arg=MakeRecord{it, r=LongLit}).
        if (n instanceof CallIndirectIR ind
                && ind.getFunction() instanceof ReadFieldIR rf
                && ind.getArg() instanceof MakeRecordIR argMr
                && argMr.getFields().size() == 2) {
            var op = ABILITY_OP_NAMES.get(rf.getFieldName());
            if (op == null) return null;
            LongLitIR rLit = null;
            for (var fld : argMr.getFields()) {
                if ("r".equals(fld.getName()) && fld.getValue() instanceof LongLitIR ll2) rLit = ll2;
            }
            if (rLit == null) return null;
            NodeIR lhs = rf.getRecord();
            boolean lp = lhs instanceof ReadLocalIR ll && ll.getSlot() == 0;
            return new BinaryLitMatch(op, rLit.getValue(), lp, lp ? null : lhs);
        }
        return null;
    }
    /** Convenience: refuse captures. */
    private BinaryLitMatch matchBinaryOpAgainstLongLit(NodeIR n) {
        return matchBinaryOpAgainstLongLit(n, java.util.Collections.emptyList());
    }

    /**
     * #515 — if {@code rhs} is {@link ReadCaptureIR(idx)}, resolve
     * capture[idx] against the enclosing lambda's declared captures and
     * return a {@link ReadLocalIR} that reads from the outer frame slot.
     * Returns null if not a capture, or index is out of range.
     */
    private NodeIR liftCaptureRhs(NodeIR rhs,
                                  java.util.List<com.mezze.language.truffleir.CaptureIR> capturesOnEnclosing) {
        if (rhs instanceof ReadCaptureIR rc) {
            if (capturesOnEnclosing == null) return null;
            int idx = rc.getIndex();
            if (idx < 0 || idx >= capturesOnEnclosing.size()) return null;
            var cap = capturesOnEnclosing.get(idx);
            // capturesOnEnclosing[i].slot is a frame slot in the ENCLOSING
            // function's `[captures..., params..., locals...]` layout. A
            // plain ReadLocalIR(slot) at emit time thus loads whichever
            // arg/local held the captured value at the MakeLambda site.
            return new ReadLocalIR(cap.getSlot(), cap.getKind(), rc.getSrc(), null);
        }
        // THE LIFT GOES THROUGH ARITHMETIC, because a capture is not always the
        // whole right-hand side. `{val} -> val > half + 1` has the capture one
        // level down, and lifting only a BARE capture left that shape to Shape
        // A′ below, which emitted the capture read UNCHANGED in the fused
        // loop's frame — where the index means something else entirely. A
        // literal or a global is the same value in any frame and passes
        // through; anything else refuses, and the chain declines.
        if (rhs instanceof LongLitIR || rhs instanceof DoubleLitIR
                || rhs instanceof BoolLitIR || rhs instanceof StringLitIR
                || rhs instanceof CharLitIR || rhs instanceof FracLitIR
                || rhs instanceof UnitLitIR
                || rhs instanceof ReadGlobalByHashIR
                || rhs instanceof ReadGlobalFnByHashIR) {
            return rhs;
        }
        if (rhs instanceof InlineBinaryOpIR bin) {
            switch (bin.getOp()) {
                case ADD, SUB, MUL, DIV, MOD -> { }
                default -> { return null; }
            }
            NodeIR left = liftCaptureRhs(bin.getLeft(), capturesOnEnclosing);
            if (left == null) return null;
            NodeIR right = liftCaptureRhs(bin.getRight(), capturesOnEnclosing);
            if (right == null) return null;
            if (left == bin.getLeft() && right == bin.getRight()) return bin;
            return new InlineBinaryOpIR(bin.getOp(), left, right, bin.getSrc());
        }
        return null;
    }

    /**
     * Whether the expression tree rooted at {@code node} means the SAME THING
     * when it is re-emitted in the fused loop's frame.
     *
     * <p>This used to ask a weaker question — whether the tree mentions the
     * callback's own parameter — and answered yes for every other
     * {@link ReadLocalIR} and for {@link ReadCaptureIR}. Those are
     * FRAME-RELATIVE: the node comes from the callback's body, where index 0 is
     * the callback's first capture, and the fused loop runs in the ENCLOSING
     * frame, where index 0 is whatever that function put there. So
     * `{val} -> val > half + 1` fused with the capture read left as written and
     * the loop compared against the enclosing frame's slot 0 — which for a
     * one-argument native HOF callback is the argument record, giving "Cannot
     * add MezzeRecord and Long" where the record is a number's worth of
     * arithmetic away, and a SILENTLY WRONG answer where it is not: the same
     * predicate inside `set::filter` returned an empty set instead of half the
     * elements, and `mapsurface` row 26 reported a checksum of 0.
     *
     * <p>A literal, a global and arithmetic over them denote the same value in
     * any frame, so they still pass. A capture is handled by
     * {@link #liftCaptureRhs}, which rewrites it to the enclosing slot it was
     * captured FROM and is tried before this; what reaches here and is
     * frame-relative cannot be expressed, so the chain declines and runs
     * unfused.
     *
     * <p>Conservatively false for IR shapes whose children are not walked
     * (LetIR, MatchIR, BlockIR) — too complex to inline safely.
     */
    private static boolean isParamFree(NodeIR node, int paramSlot) {
        // Frame-relative: see the note above. `paramSlot` is not consulted,
        // because EVERY local read is wrong here, not only the parameter's.
        if (node instanceof ReadLocalIR || node instanceof ReadCaptureIR) return false;
        if (node instanceof LongLitIR || node instanceof DoubleLitIR
                || node instanceof BoolLitIR || node instanceof StringLitIR
                || node instanceof CharLitIR || node instanceof FracLitIR
                || node instanceof UnitLitIR) return true;
        if (node instanceof ReadGlobalByHashIR || node instanceof ReadGlobalFnByHashIR)
            return true;
        if (node instanceof InlineBinaryOpIR bin)
            return isParamFree(bin.getLeft(), paramSlot)
                && isParamFree(bin.getRight(), paramSlot);
        if (node instanceof CallDirectIR call) {
            for (var arg : call.getArgs())
                if (!isParamFree(arg, paramSlot)) return false;
            return true;
        }
        // Conservative: anything else might hide a param reference.
        return false;
    }

    /**
     * WHICH never-built record the element arriving at a stage is.
     *
     * `Enumerate` and `Zip` both nominally produce a two-field record that is
     * never allocated, and both resolve to the same two loop locals — the
     * element, and one companion. Only the field names differ, so this is the
     * one thing that has to be carried.
     */
    enum SynthRec {
        /** A plain element: field reads on it are not this machinery's. */
        NONE,
        /** `{i, val}` — companion is the enumerate counter. */
        ENUM,
        /** `{fst, snd}` — companion is the second source's element. */
        ZIP
    }

    /**
     * Which loop local a synthetic record's field denotes: 0 for the ELEMENT,
     * 1 for the COMPANION, -1 for anything that is not a field of this record.
     *
     * THE ONLY PLACE THESE NAMES ARE CONSULTED. Three sites used to spell
     * them independently — the lambda classifier, the fold-tree check, and
     * the emitter — and a name added to one and not the others is a record
     * that resolves in some positions and not others. The names themselves
     * live in {@link com.mezze.language.truffleir.NativeHofNames} beside the
     * stdlib signatures that produce them, so a rename reaches both the
     * record's author and its reader.
     */
    private static int synthFieldIndex(SynthRec kind, String field) {
        return switch (kind) {
            case NONE -> -1;
            case ENUM -> NativeHofNames.ITER_ENUM_VAL.equals(field) ? 0
                       : NativeHofNames.ITER_ENUM_INDEX.equals(field) ? 1 : -1;
            case ZIP -> NativeHofNames.PAIR_FST.equals(field) ? 0
                      : NativeHofNames.PAIR_SND.equals(field) ? 1 : -1;
        };
    }

    /**
     * How [node] reads the `{i, val}` record a preceding Enumerate stage
     * nominally produced: 0 for `.val` (the element), 1 for `.i` (the counter),
     * -1 for anything else.
     *
     * A BARE read of the parameter is -1 on purpose. The record is never built,
     * so there is nothing for a bare read to denote — the chain must decline
     * rather than hand out the raw element in its place.
     */
    private static int enumFieldRead(NodeIR node, int paramSlot, SynthRec kind) {
        if (!(node instanceof ReadFieldIR rf)) return -1;
        if (!(rf.getRecord() instanceof ReadLocalIR rl) || rl.getSlot() != paramSlot) return -1;
        return synthFieldIndex(kind, rf.getFieldName());
    }

    private UnaryLitShape classifyUnaryLiteralLambda(MakeLambdaIR ml,
                                                     MezzeLanguage language) {
        return classifyUnaryLiteralLambda(ml, language, SynthRec.NONE);
    }

    private UnaryLitShape classifyUnaryLiteralLambda(MakeLambdaIR ml,
                                                     MezzeLanguage language,
                                                     SynthRec elemSynth) {
        // #515 — accept captures for Shape A/B/C only. Call-form (Shape D)
        // still refuses captures — a captured user_fn callee isn't safe
        // to inline as a mapper without further work.
        var caps = ml.getCaptures();
        var fnIR = language.lookupFunctionIR(ml.getFunctionHash());
        if (fnIR == null) return null;
        if (fnIR.getCaptureSlots().size() != caps.size()) return null;
        if (fnIR.getParamSlots().size() != 1) return null;
        // A MAPPER WITH LOCALS — `{ x } -> do let y = x + 1; y * 2` — refused here
        // before any shape was tried, and the whole chain with it: `collfold` kernels
        // 19/20, map then sum over 200 000 Ints, 161 ps/elem plain against 12 082 with a
        // `let`. Shape F at the end of this method calls any capture-free mapper from
        // the fused loop; a lambda with locals goes straight there. Not for the
        // enumerate record form, whose parameter is never built.
        if (!fnIR.getLocalSlots().isEmpty()) {
            return caps.isEmpty() && elemSynth == SynthRec.NONE
                ? new UnaryLitShape(ml.getFunctionHash(), /*callScalarABI=*/ true, /*callFieldName=*/ null)
                : null;
        }
        // Frame layout: [captures..., params..., locals...] so the single
        // param sits at slot equal to captures.size().
        int paramSlot = caps.size();
        NodeIR body = normalizeNativeArith(fnIR.getBody());
        if (elemSynth != SynthRec.NONE) {
            // The parameter is the enumerate record, which is never built, so
            // only a field read can be honoured — `x.val` is the element and
            // `x.i` is the counter. Restricted to the left operand of an inline
            // arithmetic shape; anything else declines and the chain falls back
            // to the real, record-building pipeline.
            if (!(body instanceof InlineBinaryOpIR bin)) return null;
            int which = enumFieldRead(bin.getLeft(), paramSlot, elemSynth);
            if (which < 0) return null;
            NodeIR right = bin.getRight();
            UnaryLitShape shape;
            if (right instanceof LongLitIR r) {
                shape = new UnaryLitShape(bin.getOp(), r.getValue());
            } else if (isParamFree(right, paramSlot)) {
                shape = new UnaryLitShape(bin.getOp(), right);
            } else {
                return null;
            }
            return which == 1 ? shape.withLeftIsIndex() : shape;
        }
        // Shape A: InlineBinaryOp(ReadLocal(paramSlot), rhs) where rhs is
        // LongLit OR ReadCapture(i).
        if (body instanceof InlineBinaryOpIR bin
                && bin.getLeft() instanceof ReadLocalIR l
                && l.getSlot() == paramSlot) {
            NodeIR right = bin.getRight();
            if (right instanceof LongLitIR r) {
                return new UnaryLitShape(bin.getOp(), r.getValue());
            }
            // Shape E: param <op> param — e.g. {x} -> x * x (squaring).
            if (right instanceof ReadLocalIR rr && rr.getSlot() == paramSlot) {
                return new UnaryLitShape(bin.getOp(), /*selfOp=*/ true);
            }
            NodeIR lifted = liftCaptureRhs(right, caps);
            if (lifted != null) return new UnaryLitShape(bin.getOp(), lifted);
            // #442 Shape A′: parameter-free expression RHS.
            if (isParamFree(right, paramSlot)) return new UnaryLitShape(bin.getOp(), right);
        }
        // Shape B: CallDirect (scalar-ABI) to a KnownArithOps target with
        // (ReadLocal(paramSlot), LongLit|ReadCapture) — mono-desugared arith.
        if (body instanceof CallDirectIR call
                && call.isScalarABI()
                && call.getArgs().size() == 2
                && call.getArgs().get(0) instanceof ReadLocalIR ll
                && ll.getSlot() == paramSlot) {
            var op = KnownArithOps.lookup(call.getTargetHash());
            if (op == null) return null;
            NodeIR right = call.getArgs().get(1);
            if (right instanceof LongLitIR rr) {
                return new UnaryLitShape(op, rr.getValue());
            }
            // Shape B-self: param <op> param — e.g. {x} -> x * x via mono-desugared CallDirect.
            // Mirrors Shape E above for InlineBinaryOp.
            if (right instanceof ReadLocalIR rr2 && rr2.getSlot() == paramSlot) {
                return new UnaryLitShape(op, /*selfOp=*/ true);
            }
            NodeIR lifted = liftCaptureRhs(right, caps);
            if (lifted != null) return new UnaryLitShape(op, lifted);
            // #442 Shape B′: parameter-free expression RHS.
            if (isParamFree(right, paramSlot)) return new UnaryLitShape(op, right);
        }
        // Shape C: mono-not-fired — CallIndirectIR(function=ReadField(receiver,opName),
        //          arg=MakeRecord{it=receiver, r=LongLit|ReadCapture}). Same as
        //          classifyFolderBody's Shape C.
        if (body instanceof CallIndirectIR ind
                && ind.getFunction() instanceof ReadFieldIR rf
                && rf.getRecord() instanceof ReadLocalIR recvRead
                && recvRead.getSlot() == paramSlot
                && ind.getArg() instanceof MakeRecordIR argMr
                && argMr.getFields().size() == 2) {
            var op = ABILITY_OP_NAMES.get(rf.getFieldName());
            if (op == null) return null;
            NodeIR rExpr = null;
            for (var fld : argMr.getFields()) {
                if ("r".equals(fld.getName())) rExpr = fld.getValue();
            }
            if (rExpr == null) return null;
            if (rExpr instanceof LongLitIR ll2) return new UnaryLitShape(op, ll2.getValue());
            // Shape C-self: r=param — e.g. {x} -> x * x via un-monomorphized ability dispatch.
            // The record is {it=x, r=x} where both refer to the single param.
            if (rExpr instanceof ReadLocalIR rr && rr.getSlot() == paramSlot) {
                return new UnaryLitShape(op, /*selfOp=*/ true);
            }
            NodeIR lifted = liftCaptureRhs(rExpr, caps);
            if (lifted != null) return new UnaryLitShape(op, lifted);
        }
        // #442 Day 9 — Shape D: arbitrary pure single-arg call. Refuse
        // when captures are present — the callee inlining path doesn't
        // know how to thread outer captures through.
        if (caps.isEmpty() && body instanceof CallDirectIR call) {
            if (call.getTargetHash() == null) return null;
            if (call.isScalarABI() && call.getArgs().size() == 1
                    && call.getArgs().get(0) instanceof ReadLocalIR ll3
                    && ll3.getSlot() == paramSlot) {
                if (isPureSingleArgCallee(call.getTargetHash())) {
                    return new UnaryLitShape(call.getTargetHash(),
                        /*callScalarABI=*/ true, /*callFieldName=*/ null);
                }
                return null;
            }
            if (!call.isScalarABI() && call.getArgs().size() == 1
                    && call.getArgs().get(0) instanceof MakeRecordIR mr
                    && mr.getFields().size() == 1
                    && mr.getFields().get(0).getValue() instanceof ReadLocalIR ll4
                    && ll4.getSlot() == paramSlot) {
                if (isPureSingleArgCallee(call.getTargetHash())) {
                    return new UnaryLitShape(call.getTargetHash(),
                        /*callScalarABI=*/ false,
                        /*callFieldName=*/ mr.getFields().get(0).getName());
                }
                return null;
            }
        }
        // Shape F: general catch-all for any capture-free single-param lambda
        // whose body the shapes above couldn't classify (e.g. PerformOpIR-based
        // effect calls). Instead of classifying the body's op/rhs, emit a call
        // to the lambda's own compiled function. The lambda's BDSL handles
        // effects, PerformOp, etc. — we just call it with the element value.
        // The canonicalizer's isEffectSafe gate already validated the chain.
        if (caps.isEmpty()) {
            return new UnaryLitShape(ml.getFunctionHash(),
                    /*callScalarABI=*/ true, /*callFieldName=*/ null);
        }
        return null;
    }

    /**
     * #442 Day 9 — purity gate for fusion-inline call peel. Returns true iff
     * we can safely inline a call to this target inside a range-fused loop:
     * the callee must exist, take exactly one parameter, have no captures,
     * and its body must not (transitively) yield a MezzeSuspend — i.e.
     * contain no {@link PerformOpIR}. Uses {@link #canYieldSuspended}.
     *
     * <p><b>Locals are now permitted</b> (fix landed with the fresh-argCopy
     * emit in {@link #emitMapperStep} and {@link #emitPredicateCheck}).
     * The earlier restriction existed because a naive
     * {@code beginStoreLocal(xSlot); call(xSlot); endStoreLocal} shape
     * aliased the induction slot as both call-arg-source AND result-target
     * across a callee that could re-lay-out its own locals; for callees
     * with local slots this corrupted the arg-load and produced wrong
     * results (e.g. `{x} -> let a = x*2 in ... -x` returning 4950 instead
     * of 1338150 on the standard bench). Staging the arg through a fresh
     * {@code argCopy} local decouples the two roles and makes the peel
     * correct for arbitrary user-fn callees with local bindings.
     *
     * <p>Returns false on any unknown/uncompiled target, or any target
     * with captures/effects.
     *
     * <p>Kill-switch: {@code MEZZE_FUSE_CALL_PEEL=0} disables the peel
     * entirely (falls through to the pre-Day 9 path — user_fn callsites
     * materialize an intermediate seq). Default is on.
     */
    private boolean isPureSingleArgCallee(Hash targetHash) {
        if ("0".equals(System.getenv("MEZZE_FUSE_CALL_PEEL"))) return false;
        if (targetHash == null) return false;
        var fn = language.lookupFunctionIR(targetHash);
        if (fn == null) return false;
        if (fn.getParamSlots().size() != 1) return false;
        if (!fn.getCaptureSlots().isEmpty()) return false;
        if (canYieldSuspended(fn.getBody())) return false;
        return true;
    }

    /**
     * Mirror of {@code TruffleCompiler.isMutMutateWithActLambda}: true iff
     * the perform-op is {@code Mut.mutate { act = X }}. In that shape the
     * wrapper record can be elided — see the emit for {@code PerformOpIR}
     * and {@link com.mezze.interpreter.nodes.effect.OpCallNode#createMutMutateActFast}.
     */
    private static boolean isMutMutateWithActLambda(PerformOpIR node) {
        if (!"mutate".equals(node.getOperationName())) return false;
        if (!com.mezze.interpreter.nodes.effect.MarkerEffects.isMutEffect(node.getEffectHash())) return false;
        if (!(node.getArg() instanceof com.mezze.language.truffleir.MakeRecordIR mr)) return false;
        if (mr.getFields().size() != 1) return false;
        return "act".equals(mr.getFields().get(0).getName());
    }

    /**
     * True iff the perform-op is {@code Mut.loop { cond = X, body = Y }}.
     * When this shape is detected, the compiler emits {@code PerformMutLoop}
     * with cond/body as separate operands — at runtime the loop runs compiled
     * with DirectCallNode.forceInlining instead of the interpreted
     * {@code @TruffleBoundary __native_mutation_loop}.
     */
    /**
     * Path D8 endgame — lower a {@link HandleIR} entirely inline in BDSL
     * with zero heap alloc per Handle. See project_d8_handleir_design.md.
     *
     * <p>Shape per handler (nested outermost-first so first handler in list
     * is outermost, matching {@code TruffleCompiler.kt:638}):
     *
     * <pre>
     * Block {
     *   local resultSlot
     *   TryCatchOtherwise(otherwiseGen = { PopHandlerChain }):
     *     try:  Block {
     *             PushHandlerChain(hash, handler)   // handler on stack
     *             StoreLocal(resultSlot, body)
     *           }
     *     catch: Block {
     *              StoreLocal(resultSlot, UnwrapAbortValue(LoadException))
     *              PopHandlerChain
     *            }
     *   LoadLocal(resultSlot)                       // the value
     * }
     * </pre>
     *
     * <p>Both normal and abort exits pop the chain exactly once. Non-abort
     * exceptions rethrow from UnwrapAbortValue without popping the chain —
     * matches AST behavior; the chain is truncated by higher-level frame
     * cleanup on function exit.
     *
     * <p>Nested handlers (perform A in perform B in body) compose by
     * wrapping in reverse: emit the innermost B first as {@code body},
     * then A wraps that.
     */



    private void emitHandle(HandleIR h, MezzeBytecodeRootNodeGen.Builder b,
                            int argCount, BytecodeLocal[] localMap) {
        emitHandleNested(h.getHandlers(), 0, h.getBody(), b, argCount, localMap,
                         h.getCapturesIntoResult(), h.getBodyIsThunk());
    }

    private void emitHandleNested(java.util.List<HandlerBindIR> handlers, int idx,
                                  NodeIR body,
                                  MezzeBytecodeRootNodeGen.Builder b,
                                  int argCount, BytecodeLocal[] localMap,
                                  boolean capturesIntoResult, boolean bodyIsThunk) {
        if (idx >= handlers.size()) {
            // S-20: the body evaluates TO a function still carrying one of the
            // handled effects — `perform Console in my_func` produces `my_func`
            // rather than calling it. Bind the chain into that value HERE, at the
            // innermost point: every one of this Handle's handlers is installed at
            // this instant and all the pops are still ahead. Otherwise the chain is
            // gone before the returned function is ever called, and `handled {}`
            // performs Log against nothing.
            if (capturesIntoResult) {
                b.beginBindHandlerChainIntoResult();
                emitNode(body, b, argCount, localMap);
                b.endBindHandlerChainIntoResult();
            } else if (bodyIsThunk) {
                // Continuations: the body is its own root, and the MACHINE calls it —
                // the boundary must exist before the body runs (spawn happens inside
                // it) and this frame, INSIDE the handler pushes, is where its
                // suspension is caught. The IR carries the call; the machine wants
                // the thunk, so the call is unwrapped here.
                if (!(body instanceof CallIndirectIR thunkCall)) {
                    throw new IllegalStateException("a thunk-bodied HandleIR must carry CallIndirectIR(thunk, {}), got "
                        + body.getClass().getSimpleName());
                }
                HandlerBindIR runner = null;
                boolean cont = false;
                for (HandlerBindIR h : handlers) {
                    if (h.getHasRunHook()) {
                        if (runner != null) throw new IllegalStateException("a perform may install at most one performer with a `run_body` hook");
                        runner = h;
                    }
                    cont |= h.getContCapable() && !h.getHasRunHook();   // a cont-capable performer WITH a hook is its own scheduler
                }
                if (runner != null && cont) {
                    throw new IllegalStateException("a performer with a `run_body` hook and one whose ops use `cont` cannot share a perform: "
                        + "nest them as two `perform … in` blocks");
                }
                if (runner != null) {
                    HandlerBindIR hook = runner;
                    emitWithSuspendPropagation(() -> {
                        b.beginRunHook(hook.getEffectHash());
                        emitNode(thunkCall.getFunction(), b, argCount, localMap);
                        b.endRunHook();
                    }, b);
                } else {
                    b.beginDriveParked();
                    emitNode(thunkCall.getFunction(), b, argCount, localMap);
                    b.endDriveParked();
                }
            } else {
                emitNode(body, b, argCount, localMap);
            }
            return;
        }
        HandlerBindIR hb = handlers.get(idx);
        boolean isOutermost = idx == 0;
        boolean isScoped = hb.isScoped();
        b.beginBlock();
        BytecodeLocal resultSlot = b.createLocal();
        b.beginTryCatchOtherwise(() -> {
            // otherwise (normal exit): pop the chain
            if (isScoped) {
                b.emitPopHandlerChainScoped();
            } else {
                b.emitPopHandlerChainSimple();
            }
        });
        // === try branch ===
        b.beginBlock();
        // Push handler on chain — scoped vs simple
        if (isScoped) {
            b.beginPushHandlerChainScoped(hb.getEffectHash());
        } else {
            b.beginPushHandlerChainSimple(hb.getEffectHash());
        }
        if (hb.getParams() != null) {
            b.beginLookupParameterizedHandlerByHash(hb.getHandlerHash());
            emitNode(hb.getParams(), b, argCount, localMap);
            b.endLookupParameterizedHandlerByHash();
        } else {
            b.emitLookupHandlerByHash(hb.getHandlerHash());
        }
        if (isScoped) {
            b.endPushHandlerChainScoped();
        } else {
            b.endPushHandlerChainSimple();
        }
        // Body (recursing for next handler / final body). Path E (#336):
        // at the outermost Handle wrap body's result in AutoForceIfSuspended
        // so a lazy MezzeSuspend flowing out of body — e.g. from a
        // top-level `let x = effectful{}` — is forced under this Handle's
        // installed chain before the Pop. supports() rejects partial-
        // discharging Handles, so every BDSL Handle here IS fully-
        // discharging and safe to force unconditionally.
        b.beginStoreLocal(resultSlot);
        if (isOutermost) {
            b.beginAutoForceIfSuspended();
            emitHandleNested(handlers, idx + 1, body, b, argCount, localMap, capturesIntoResult, bodyIsThunk);
            b.endAutoForceIfSuspended();
        } else {
            emitHandleNested(handlers, idx + 1, body, b, argCount, localMap, capturesIntoResult, bodyIsThunk);
        }
        b.endStoreLocal();
        b.endBlock();
        // === catch branch ===
        //
        // Popping the chain (which invokes finalize_scope) is unconditional
        // on any exit from the Handle body. UnwrapAbortValue rethrows
        // anything that isn't an AbortPerformException, so if we ordered
        // PopHandlerChain *after* Unwrap, a body that throws (e.g.
        // MezzeGuestException from division-by-zero) would escape without
        // finalize_scope ever running — leaking scoped resources like
        // Parallel's per-scope ForkJoinPool. Pop first, then let Unwrap
        // decide whether to yield the abort value or rethrow.
        b.beginBlock();
        if (isScoped) {
            b.emitPopHandlerChainScoped();
        } else {
            b.emitPopHandlerChainSimple();
        }
        b.beginStoreLocal(resultSlot);
        b.beginUnwrapAbortValue();
        b.emitLoadException();
        b.endUnwrapAbortValue();
        b.endStoreLocal();
        b.endBlock();
        b.endTryCatchOtherwise();
        // An abort that travelled as a VALUE arrives as this boundary's result
        // rather than as a thrown exception, so it is converted here — after the
        // `otherwise` branch has popped the chain, which is the same point
        // `UnwrapAbortValue` uses in the catch branch. Emitted only when the
        // sentinel is enabled, so the default path is unchanged.
        if (com.mezze.interpreter.nodes.continuation.AbortSignal.enabled()) {
            b.beginUnwrapAbortSignal();
            b.emitLoadLocal(resultSlot);
            b.endUnwrapAbortSignal();
        } else {
            b.emitLoadLocal(resultSlot);
        }
        b.endBlock();
    }

    /**
     * Lower a {@link MatchIR} — value-producing expression — to BDSL.
     *
     * <p>MatchIR is an expression: the case body's value is the value of
     * the whole match. Encoding in BDSL: wrap the scrutinee-store and
     * the IfThenElse chain in a Block; a Block's final child is its
     * yielded value. The store is a void-returning side effect,
     * followed by the chained IfThenElse whose then/else branches each
     * yield the case-body value.
     */

    /**
     * Detect and emit the fused
     * {@code match map::get { m, k } is Some { val } -> expr, None -> default}
     * pattern, skipping the {@code MezzeVariant} the native would allocate for
     * the {@code Some}.
     *
     * <p>WHY THIS IS WORTH A SPECIAL CASE. Measured on
     * `bench/cases/allocsurface` at n=2e7, one kernel per process, counting
     * young collections:
     *
     * <pre>
     *   kernel            ps/iter   young
     *   map size            1 172       3     a native call, no lookup
     *   map has             6 111       3     the same lookup, returns Bool
     *   map get            16 303      18     the same lookup, returns Option
     * </pre>
     *
     * `has` sits on the tier control (6 180 ps, 3 collections), so the lookup
     * allocates nothing and costs ~5 ns, and the ~10 ns plus fifteen
     * collections between it and `get` are the `Option` alone — TWICE the cost
     * of the lookup it wraps.
     *
     * <p>WHY IT MATCHES THE NATIVE AND NOT THE WRAPPER. {@link
     * #tryEmitFusedMutGetMatch} is the same idea for mut sequences and it is
     * DEAD CODE: it gates on {@code CallDirectIR.isScalarABI()}, which is set
     * for extracted lambdas only, and by the time this compiler runs the
     * stdlib wrapper has been inlined and no such call survives to match.
     * Keying on the NATIVE's name is what survives inlining — the same reason
     * the `__native_sorted_map_key_at` fast path above fires.
     *
     * <p>NULL MEANS ABSENT, unambiguously: Mezze has no null value, so a map
     * cannot hold one, and {@code MezzeMap.get} already returns null for a
     * missing key.
     *
     * <p>THE LOOKUP RUNS ONCE. Its result goes into a local and the branch
     * tests that local, rather than looking up twice the way the mut version
     * could afford to with a bounds check and a read.
     *
     * <p>REFUSED for a guard, an if-let binding, or anything but exactly a
     * one-field {@code Some} and an empty {@code None} (or a wildcard), so a
     * match this does not fully understand falls back to the generic path.
     */
    /** Every statement of a block but the one at [skip]. */
    private static java.util.List<StmtIR> otherStmts(java.util.List<StmtIR> stmts, int skip) {
        java.util.List<StmtIR> out = new java.util.ArrayList<>(stmts.size() - 1);
        for (int k = 0; k < stmts.size(); k++) if (k != skip) out.add(stmts.get(k));
        return out;
    }

    private boolean tryEmitFusedNativeMapGetMatch(MatchIR m, MezzeBytecodeRootNodeGen.Builder b,
                                                  int argCount, BytecodeLocal[] localMap) {
        NodeIR scrutinee = m.getScrutinee();
        if (!(scrutinee instanceof CallNativeIR cn)) return false;
        String getName = cn.getName();
        boolean isMapGet = "__native_map_get".equals(getName);
        boolean isSeqGet = "__native_seq_get".equals(getName);
        boolean isListGet = "__native_list_get".equals(getName);
        boolean isBytesGet = "__native_bytes_get".equals(getName);
        boolean isDequeGet = "__native_deque_get".equals(getName);
        // ONE-ARGUMENT MEMBER OF THE FAMILY. `deque::first` returns the same
        // `Option` for the same reason and was unfused for the same reason, so
        // it belongs here; the only difference is that there is no key operand.
        boolean isDequeFirst = "__native_deque_first".equals(getName);
        if (!isMapGet && !isSeqGet && !isListGet && !isBytesGet
                && !isDequeGet && !isDequeFirst) return false;

        // BOTH ABIs, and the scalar one is what actually turns up here. A probe
        // printing the scrutinee reported
        // `CallNativeIR name=__native_map_get scalar=true` for the loop in
        // `bench/cases/allocsurface`, alongside `__native_seq_get`,
        // `__native_list_get` and `__native_bytes_get` — all scalar. An earlier
        // draft of this method rejected `isScalarABI()`, a condition copied
        // from the record-ABI fast paths above without checking that it
        // applied, and so fired only in straight-line test code and never
        // where the cost is.
        NodeIR mapArg, keyArg;
        if (isDequeFirst) {
            // No key operand: one positional arg, or a one-field `{ d }`.
            if (cn.isScalarABI()) {
                if (cn.getArgs().size() != 1) return false;
                mapArg = cn.getArgs().get(0);
            } else {
                if (!(cn.getArg() instanceof MakeRecordIR mr1)) return false;
                if (mr1.getFields().size() != 1) return false;
                if (!"d".equals(mr1.getFields().get(0).getName())) return false;
                mapArg = mr1.getFields().get(0).getValue();
            }
            keyArg = null;
        } else if (cn.isScalarABI()) {
            // Positional, already in signature order, so there is no written
            // field order to preserve.
            if (cn.getArgs().size() != 2) return false;
            mapArg = cn.getArgs().get(0);
            keyArg = cn.getArgs().get(1);
        } else {
            if (!(cn.getArg() instanceof MakeRecordIR mr)) return false;
            if (mr.getFields().size() != 2) return false;
            // ORDER IS PRESERVED, NOT ASSUMED. A record evaluates its fields in
            // the order they are WRITTEN, and this emits the map then the key;
            // either can be a call. So the record path is taken only when the
            // written order already matches, exactly as the generic record-ABI
            // collapse above requires.
            String f0 = isMapGet ? "m" : isSeqGet ? "xs" : isListGet ? "xs"
                    : isDequeGet ? "d" : "b";
            String f1 = isMapGet ? "k" : isListGet ? "index" : "i";
            if (!f0.equals(mr.getFields().get(0).getName())
                    || !f1.equals(mr.getFields().get(1).getName())) return false;
            mapArg = mr.getFields().get(0).getValue();
            keyArg = mr.getFields().get(1).getValue();
        }
        if (mapArg == null) return false;
        if (keyArg == null && !isDequeFirst) return false;

        var cases = m.getCases();
        if (cases.size() != 2) return false;
        CaseIR someCase = null, noneCase = null;
        for (CaseIR cs : cases) {
            if (cs.getGuard() != null) return false;
            if (!cs.getIfLetBindings().isEmpty()) return false;
            var pat = cs.getPattern();
            if (pat instanceof PatternIR.Variant vp) {
                if ("Some".equals(vp.getTagName()) && vp.getFieldNames().size() == 1) someCase = cs;
                else if ("None".equals(vp.getTagName()) && vp.getFieldNames().isEmpty()) noneCase = cs;
                else return false;
            } else if (pat instanceof PatternIR.Wildcard) {
                noneCase = cs;
            } else {
                return false;
            }
        }
        if (someCase == null || noneCase == null) return false;

        PatternIR.Variant somePat = (PatternIR.Variant) someCase.getPattern();
        int valSlot = somePat.getFieldSlots().get(0);

        // Block {
        //   rawLocal = InlineMapGetRaw(mapArg, keyArg)
        //   Conditional(IsNotNull(rawLocal),
        //     Block { val = rawLocal; someBody },
        //     noneBody)
        // }
        b.beginBlock();
        BytecodeLocal rawLocal = b.createLocal();
        b.beginStoreLocal(rawLocal);
        if (isMapGet) b.beginInlineMapGetRaw();
        else if (isSeqGet) b.beginInlineSeqGetRaw();
        else if (isListGet) b.beginInlineListGetRaw();
        else if (isDequeGet) b.beginInlineDequeGetRaw();
        else if (isDequeFirst) b.beginInlineDequeFirstRaw();
        else b.beginInlineBytesGetRaw();
        emitNode(mapArg, b, argCount, localMap);
        if (keyArg != null) emitNode(keyArg, b, argCount, localMap);
        if (isMapGet) b.endInlineMapGetRaw();
        else if (isSeqGet) b.endInlineSeqGetRaw();
        else if (isListGet) b.endInlineListGetRaw();
        else if (isDequeGet) b.endInlineDequeGetRaw();
        else if (isDequeFirst) b.endInlineDequeFirstRaw();
        else b.endInlineBytesGetRaw();
        b.endStoreLocal();

        // Zero-init binding slots, as the generic emitMatch does.
        java.util.Set<Integer> bindingSlots = new java.util.HashSet<>();
        collectBindingSlots(cases, bindingSlots);
        for (Integer slot : bindingSlots) {
            if (slot != null && slot >= argCount && slot - argCount < localMap.length) {
                b.beginStoreLocal(localMap[slot - argCount]);
                b.emitLoadNullConstant();
                b.endStoreLocal();
            }
        }

        b.beginConditional();
        b.beginIsNotNull();
        b.emitLoadLocal(rawLocal);
        b.endIsNotNull();

        b.beginBlock();
        if (valSlot >= argCount && valSlot - argCount < localMap.length) {
            b.beginStoreLocal(localMap[valSlot - argCount]);
            b.emitLoadLocal(rawLocal);
            b.endStoreLocal();
        }
        for (var binding : someCase.getBindings()) {
            if (binding.getSlot() >= argCount && binding.getSlot() - argCount < localMap.length) {
                b.beginStoreLocal(localMap[binding.getSlot() - argCount]);
                b.emitLoadLocal(rawLocal);
                b.endStoreLocal();
            }
        }
        emitNode(someCase.getBody(), b, argCount, localMap);
        b.endBlock();

        emitNode(noneCase.getBody(), b, argCount, localMap);
        b.endConditional();
        b.endBlock();
        return true;
    }

    private void emitMatch(MatchIR m, MezzeBytecodeRootNodeGen.Builder b,
                           int argCount, BytecodeLocal[] localMap) {
        // `tryEmitFusedMutGetMatch` was called here on feat/perf-obsession. It is
        // gone: a2a4d3f26 deleted the fused MUT_GET+match path (115 lines) after
        // probing five decision points over the stdlib compile, `mut_loop` and
        // `qsort_mut` and finding it never fires. The perf branch's copy of this
        // file simply predates that deletion — it did not revive the path.
        // The live one: a record-ABI `map::get` whose Option is matched
        // immediately and therefore never escapes.
        if (tryEmitFusedNativeMapGetMatch(m, b, argCount, localMap)) return;

        b.beginBlock();
        BytecodeLocal scrutineeLocal = b.createLocal();
        b.beginStoreLocal(scrutineeLocal);
        emitNode(m.getScrutinee(), b, argCount, localMap);
        b.endStoreLocal();
        // Zero-init every binding slot that any case in this match writes.
        // Match arms only write bindings on the matching branch, but a
        // ReadLocal after the match (or in a subsequent stmt) may run on
        // any branch. AST's frame contract is "unset local reads as null";
        // BDSL's LoadLocal throws FrameSlotTypeException. Without this,
        // if-let with record pattern breaks: the else arm never writes the
        // record-field slots, and a later reference to one Illegal-reads.
        java.util.Set<Integer> bindingSlots = new java.util.HashSet<>();
        collectBindingSlots(m.getCases(), bindingSlots);
        for (Integer slot : bindingSlots) {
            if (slot != null && slot >= argCount && slot - argCount < localMap.length) {
                b.beginStoreLocal(localMap[slot - argCount]);
                b.emitLoadNullConstant();
                b.endStoreLocal();
            }
        }
        emitMatchChain(m.getCases(), 0, scrutineeLocal, b, argCount, localMap);
        b.endBlock();
    }

    /**
     * Collect every slot any case in a match might write, INCLUDING
     * pattern bindings, case-level `bindings`, if-let guard bindings,
     * and (recursively) bindings introduced by nested MatchIRs anywhere
     * in each case's body/guard.
     *
     * Why the body recursion is required: nested record patterns like
     * `if let User {name, address: Address {city, zip}} = alice` desugar
     * (in the typechecker's ExprControlFlowConstraints) into an OUTER
     * MatchIR that binds `name`/`address`, and an INNER MatchIR inside
     * the outer's case body that binds `city`/`zip`. The outer match's
     * `else` arm skips the inner match, leaving `city`/`zip` slots
     * Illegal — a later ReadLocal on those slots crashes with
     * FrameSlotTypeException.
     */
    private static void collectBindingSlots(java.util.List<CaseIR> cases,
                                            java.util.Set<Integer> out) {
        for (CaseIR c : cases) {
            collectPatternBindingSlots(c.getPattern(), out);
            for (var b : c.getBindings()) {
                if (b.getSlot() >= 0) out.add(b.getSlot());
            }
            for (var ilb : c.getIfLetBindings()) {
                for (int s : ilb.getFieldSlots()) if (s >= 0) out.add(s);
                // The nested if-let guard also runs an inner pattern.
                collectPatternBindingSlots(ilb.getPattern(), out);
                collectNestedMatchBindings(ilb.getExpr(), out);
            }
            if (c.getGuard() != null) {
                collectNestedMatchBindings(c.getGuard(), out);
            }
            collectNestedMatchBindings(c.getBody(), out);
        }
    }

    private static void collectPatternBindingSlots(PatternIR pat, java.util.Set<Integer> out) {
        if (pat == null) return;
        if (pat instanceof PatternIR.Wildcard w) {
            if (w.getSlot() >= 0) out.add(w.getSlot());
        } else if (pat instanceof PatternIR.Record rp) {
            for (int s : rp.getFieldSlots()) if (s >= 0) out.add(s);
        } else if (pat instanceof PatternIR.Variant vp) {
            for (int s : vp.getFieldSlots()) if (s >= 0) out.add(s);
        } else if (pat instanceof PatternIR.Seq sp) {
            for (int s : sp.getElementSlots()) if (s >= 0) out.add(s);
            if (sp.getRestSlot() >= 0) out.add(sp.getRestSlot());
        } else if (pat instanceof PatternIR.StringInterp si) {
            for (int s : si.getCaptureSlots()) if (s >= 0) out.add(s);
        }
        // Literal has no bindings.
    }

    /** Walk a NodeIR subtree; when we find a nested MatchIR, recurse into its cases. */
    private static void collectNestedMatchBindings(NodeIR node, java.util.Set<Integer> out) {
        if (node == null) return;
        if (node instanceof MatchIR m) {
            collectBindingSlots(m.getCases(), out);
            collectNestedMatchBindings(m.getScrutinee(), out);
            return;
        }
        if (node instanceof BlockIR blk) {
            for (StmtIR s : blk.getStmts()) {
                if (s instanceof StmtIR.Let l) collectNestedMatchBindings(l.getValue(), out);
                else if (s instanceof StmtIR.Expr e) collectNestedMatchBindings(e.getNode(), out);
            }
            collectNestedMatchBindings(blk.getResult(), out);
            return;
        }
        if (node instanceof IfIR i) {
            collectNestedMatchBindings(i.getCond(), out);
            collectNestedMatchBindings(i.getThenBr(), out);
            collectNestedMatchBindings(i.getElseBr(), out);
            return;
        }
        if (node instanceof WriteLocalIR w) {
            collectNestedMatchBindings(w.getValue(), out);
            return;
        }
        // Every other NodeIR shape that can transitively contain a Match
        // — CallDirect/CallIndirect/CallLocal/CallNative/DictMethodCall/
        // InlineBinaryOp/RecordUpdate/MakeRecord/MakeSeq/InterpolatedString/
        // PerformOp/HandleIR — the typechecker does not currently emit
        // MatchIR as a subexpression of these in Mezze (matches are only
        // in tail-of-block, if-branch, or let-value position). The three
        // walkers above cover the reachable positions.
    }

    private void emitMatchChain(java.util.List<CaseIR> cases, int idx,
                                BytecodeLocal scrutineeLocal,
                                MezzeBytecodeRootNodeGen.Builder b,
                                int argCount, BytecodeLocal[] localMap) {
        // Trailing fall-through: emit NonExhaustiveMatch when the caller
        // ran off the end of a variant-typed match. supports() only
        // accepts trailing Wildcard/Record/Variant/Literal/Seq — the
        // wildcard/record shape never reaches this branch (its emit
        // recurses without calling here); the refutable shapes do.
        if (idx >= cases.size()) {
            b.beginNonExhaustiveMatch();
            b.emitLoadLocal(scrutineeLocal);
            b.endNonExhaustiveMatch();
            return;
        }
        CaseIR c = cases.get(idx);
        PatternIR pat = c.getPattern();
        if (pat instanceof PatternIR.Wildcard w) {
            // Wildcard: bind scrutinee to the wildcard slot if requested,
            // then delegate to emitCaseGuardsAndBody so guard + iflet
            // (with fallthrough to cases[idx+1] on failure) work
            // identically to the Variant path. Without a guard/iflet
            // the pattern is truly unconditional and emitCase falls
            // straight through to the body — same shape as before.
            b.beginBlock();
            if (w.getSlot() >= 0) {
                BytecodeLocal target = localMap[w.getSlot() - argCount];
                b.beginStoreLocal(target);
                b.emitLoadLocal(scrutineeLocal);
                b.endStoreLocal();
            }
            emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            return;
        }
        if (pat instanceof PatternIR.Record rp) {
            // Record: extract captured fields, then delegate to
            // emitCaseGuardsAndBody like Wildcard above. Typechecker
            // guarantees shape compatibility so the field extraction
            // is unconditional; guard + iflet still need the
            // conditional / fallthrough wrap.
            b.beginBlock();
            for (int i = 0; i < rp.getFieldNames().size(); i++) {
                int slot = rp.getFieldSlots().get(i);
                if (slot < 0) continue;  // wildcard field (`_`) — no binding
                BytecodeLocal target = localMap[slot - argCount];
                b.beginStoreLocal(target);
                b.beginReadFieldByName(rp.getFieldNames().get(i));
                b.emitLoadLocal(scrutineeLocal);
                b.endReadFieldByName();
                b.endStoreLocal();
            }
            emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            return;
        }
        if (pat instanceof PatternIR.Seq sp) {
            // Seq pattern: length check (== N if no rest, >= N with rest),
            // then bind each element into elementSlots[i], plus the drop-N
            // tail into restSlot if restSlot >= 0.
            int elemCount = sp.getElementSlots().size();
            // hasRest = open pattern (length >= N); bindRest = the tail is captured
            // into a slot. `...` is open (hasRest) but binds nothing (restSlot < 0).
            boolean hasRest = sp.getHasRest();
            boolean bindRest = sp.getRestSlot() >= 0;
            b.beginConditional();
            if (hasRest) {
                b.beginSeqSizeAtLeast(elemCount);
            } else {
                b.beginSeqSizeEquals(elemCount);
            }
            b.emitLoadLocal(scrutineeLocal);
            if (hasRest) {
                b.endSeqSizeAtLeast();
            } else {
                b.endSeqSizeEquals();
            }
            b.beginBlock();
            // Elements after a middle `...` (`[first, ..., last]`) are read from the end.
            int prefixCount = elemCount - sp.getSuffixCount();
            for (int i = 0; i < elemCount; i++) {
                int slot = sp.getElementSlots().get(i);
                if (slot < 0) continue;  // wildcard element (`_`) — no binding
                BytecodeLocal target = localMap[slot - argCount];
                b.beginStoreLocal(target);
                if (i < prefixCount) {
                    b.beginSeqGetAt(i);
                    b.emitLoadLocal(scrutineeLocal);
                    b.endSeqGetAt();
                } else {
                    b.beginSeqGetFromEnd(elemCount - i);
                    b.emitLoadLocal(scrutineeLocal);
                    b.endSeqGetFromEnd();
                }
                b.endStoreLocal();
            }
            if (bindRest) {
                BytecodeLocal target = localMap[sp.getRestSlot() - argCount];
                b.beginStoreLocal(target);
                b.beginSeqDrop(elemCount);
                b.emitLoadLocal(scrutineeLocal);
                b.endSeqDrop();
                b.endStoreLocal();
            }
            emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            emitMatchChain(cases, idx + 1, scrutineeLocal, b, argCount, localMap);
            b.endConditional();
            return;
        }
        if (pat instanceof PatternIR.StringInterp sip) {
            // #360 — MatchStringInterp op returns String[] captures or
            // null. Store into a temp local; if non-null, write each
            // capture into its target slot then run guards+body; else
            // fall through to the next case.
            //
            // Layout (mirrors PatternIR.StringInterp): partTypes[i] is
            // 0 for literal / 1 for capture; literals[i] is the string
            // for literals; captureSlots[i] is the target slot (or -1
            // for literal parts).
            java.util.List<Integer> pt = sip.getPartTypes();
            int[] partTypes = new int[pt.size()];
            for (int i = 0; i < pt.size(); i++) partTypes[i] = pt.get(i);
            java.util.List<String> lits = sip.getLiterals();
            String[] literals = lits.toArray(new String[0]);
            BytecodeLocal capturesLocal = b.createLocal();
            b.beginBlock();
            b.beginStoreLocal(capturesLocal);
            b.beginMatchStringInterp(partTypes, literals);
            b.emitLoadLocal(scrutineeLocal);
            b.endMatchStringInterp();
            b.endStoreLocal();
            b.beginConditional();
            b.beginPrimNotNull();
            b.emitLoadLocal(capturesLocal);
            b.endPrimNotNull();
            b.beginBlock();
            // Write each capture to its target slot. partTypes+captureSlots
            // are parallel to parts; capture-type parts have a real slot,
            // literal parts have -1 (skipped).
            int captureIdx = 0;
            java.util.List<Integer> capSlots = sip.getCaptureSlots();
            for (int i = 0; i < partTypes.length; i++) {
                if (partTypes[i] != 1) continue; // literal
                int targetSlot = capSlots.get(i);
                if (targetSlot < 0) { captureIdx++; continue; }
                BytecodeLocal target = localMap[targetSlot - argCount];
                b.beginStoreLocal(target);
                b.beginArrayGetString(captureIdx);
                b.emitLoadLocal(capturesLocal);
                b.endArrayGetString();
                b.endStoreLocal();
                captureIdx++;
            }
            emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            emitMatchChain(cases, idx + 1, scrutineeLocal, b, argCount, localMap);
            b.endConditional();
            b.endBlock();
            return;
        }
        if (pat instanceof PatternIR.Literal lit) {
            // Conditional(PrimEquals(scrutinee, literalExpr), guarded-body-with-iflets, else...)
            b.beginConditional();
            b.beginPrimEquals();
            b.emitLoadLocal(scrutineeLocal);
            emitNode(lit.getValue(), b, argCount, localMap);
            b.endPrimEquals();
            emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
            emitMatchChain(cases, idx + 1, scrutineeLocal, b, argCount, localMap);
            b.endConditional();
            return;
        }
        // Count consecutive variant cases starting at idx.
        int variantEnd = idx;
        while (variantEnd < cases.size()
                && cases.get(variantEnd).getPattern() instanceof PatternIR.Variant) {
            variantEnd++;
        }
        int variantCount = variantEnd - idx;

        if (variantCount >= 2) {
            // Optimized path: read the tag ONCE into a local, then dispatch
            // via PrimEquals(tagLocal, tagConstant). This gives Graal PE
            // the canonical pattern for IntegerSwitchNode folding — one
            // value compared against dense int constants. Eliminates N
            // repeated VariantTagEquals tag reads from the scrutinee.
            BytecodeLocal tagLocal = b.createLocal();
            b.beginBlock();
            b.beginStoreLocal(tagLocal);
            b.beginReadVariantTag();
            b.emitLoadLocal(scrutineeLocal);
            b.endReadVariantTag();
            b.endStoreLocal();
            emitVariantSwitchArm(cases, idx, variantEnd, scrutineeLocal,
                    tagLocal, b, argCount, localMap);
            b.endBlock();
            return;
        }

        // Single variant case — use existing VariantTagEquals path.
        PatternIR.Variant v = (PatternIR.Variant) pat;
        b.beginConditional();
        b.beginVariantTagEquals(v.getTag(), v.getTagName());
        b.emitLoadLocal(scrutineeLocal);
        b.endVariantTagEquals();
        emitVariantArmBody(v, c, cases, idx, scrutineeLocal, b, argCount, localMap);
        emitMatchChain(cases, idx + 1, scrutineeLocal, b, argCount, localMap);
        b.endConditional();
    }

    /**
     * Emit one arm of the optimized variant switch dispatch. Compares the
     * pre-read tag local against each arm's tag constant via PrimEquals.
     */
    private void emitVariantSwitchArm(java.util.List<CaseIR> cases, int idx,
                                       int variantEnd,
                                       BytecodeLocal scrutineeLocal,
                                       BytecodeLocal tagLocal,
                                       MezzeBytecodeRootNodeGen.Builder b,
                                       int argCount, BytecodeLocal[] localMap) {
        if (idx >= variantEnd) {
            // Past the variant run — hand off to remaining cases (wildcard, etc.)
            emitMatchChain(cases, idx, scrutineeLocal, b, argCount, localMap);
            return;
        }
        CaseIR c = cases.get(idx);
        PatternIR.Variant v = (PatternIR.Variant) c.getPattern();

        b.beginConditional();
        // Condition: PrimEquals(tagLocal, tagConstant)
        b.beginPrimEquals();
        b.emitLoadLocal(tagLocal);
        b.emitLoadConstant((long) v.getTag());
        b.endPrimEquals();
        // Then-branch: bindings + body
        emitVariantArmBody(v, c, cases, idx, scrutineeLocal, b, argCount, localMap);
        // Else-branch: next arm
        emitVariantSwitchArm(cases, idx + 1, variantEnd, scrutineeLocal,
                tagLocal, b, argCount, localMap);
        b.endConditional();
    }

    /**
     * Emit the bindings + guarded body for a single variant match arm.
     * Shared between the optimized switch path and the single-arm path.
     */
    private void emitVariantArmBody(PatternIR.Variant v, CaseIR c,
                                     java.util.List<CaseIR> cases, int idx,
                                     BytecodeLocal scrutineeLocal,
                                     MezzeBytecodeRootNodeGen.Builder b,
                                     int argCount, BytecodeLocal[] localMap) {
        b.beginBlock();
        var names = v.getFieldNames();
        var slots = v.getFieldSlots();
        if (!names.isEmpty()) {
            if (names.size() == 1) {
                // Single-field variant: use ReadVariantField to read
                // directly from the variant, skipping UnwrapSinglePayload
                // + ReadFieldByName.  Handles both raw-value payloads
                // (from creation-side fusion) and MezzeRecord payloads.
                int slot = slots.get(0);
                if (slot >= 0) {
                    BytecodeLocal target = localMap[slot - argCount];
                    b.beginStoreLocal(target);
                    b.beginReadVariantField(names.get(0));
                    b.emitLoadLocal(scrutineeLocal);
                    b.endReadVariantField();
                    b.endStoreLocal();
                }
            } else {
                // Multi-field variant: unwrap the MezzeRecord payload
                // then read each field by name.
                BytecodeLocal payloadLocal = b.createLocal();
                b.beginStoreLocal(payloadLocal);
                b.beginUnwrapSinglePayload();
                b.emitLoadLocal(scrutineeLocal);
                b.endUnwrapSinglePayload();
                b.endStoreLocal();
                for (int i = 0; i < names.size(); i++) {
                    int slot = slots.get(i);
                    if (slot < 0) continue;  // wildcard field (`_`)
                    BytecodeLocal target = localMap[slot - argCount];
                    b.beginStoreLocal(target);
                    b.beginReadFieldByName(names.get(i));
                    b.emitLoadLocal(payloadLocal);
                    b.endReadFieldByName();
                    b.endStoreLocal();
                }
            }
        }
        emitCaseGuardsAndBody(c, cases, idx, scrutineeLocal, b, argCount, localMap);
        b.endBlock();
    }

    /**
     * Emit a case's optional guard + iflet chain + body. Falls through
     * to {@code emitMatchChain(cases, idx+1, ...)} whenever the guard
     * or any variant-iflet doesn't match. Record and wildcard iflets
     * always match — they just bind and continue.
     */
    private void emitCaseGuardsAndBody(CaseIR c, java.util.List<CaseIR> cases, int idx,
                                       BytecodeLocal scrutineeLocal,
                                       MezzeBytecodeRootNodeGen.Builder b,
                                       int argCount, BytecodeLocal[] localMap) {
        // Ordering rule: if-let bindings MUST populate their slots
        // BEFORE the guard runs. Guards frequently reference iflet-bound
        // slots (e.g. `match p is "..." if let Some {val = {name}} = f {..}
        // when name.starts_with{...}`), and the typechecker sometimes
        // desugars the whole `Some {val = {name}}` such that a nested
        // ReadField(ReadLocal(val_slot), "name") appears in the GUARD
        // block as a synthesized let-binding. Running the guard first
        // reads the still-Illegal iflet slot and crashes with "Expected
        // record for field 'name', got: null" on the fall-through arm.
        //
        // Fix: always emit the if-let chain first. The chain's leaf
        // (emitIfLetChain when iletIdx >= size) emits the body; we
        // interpose the guard there when one is present, wrapping the
        // body in Conditional(guard, body, fall-through-to-next-case).
        emitIfLetChain(c, 0, cases, idx, scrutineeLocal, b, argCount, localMap);
    }

    /**
     * Recursively emit if-let bindings then the case body. Variant
     * iflets act like nested Conditionals — mismatch falls through to
     * {@code emitMatchChain(cases, idx+1, ...)}. Record/wildcard
     * iflets bind fields into their target slots and drop through.
     */
    private void emitIfLetChain(CaseIR c, int iletIdx, java.util.List<CaseIR> cases, int caseIdx,
                                BytecodeLocal scrutineeLocal,
                                MezzeBytecodeRootNodeGen.Builder b,
                                int argCount, BytecodeLocal[] localMap) {
        if (iletIdx >= c.getIfLetBindings().size()) {
            // All if-let bindings have populated their slots. If the
            // case has a guard, it may reference any of those slots
            // (via a synthesized nested Let(slot = ReadField(iflet_slot,
            // "..."))). Run guard NOW and fall through to next case on
            // false. If no guard, emit the body directly.
            if (c.getGuard() != null) {
                b.beginConditional();
                emitNode(c.getGuard(), b, argCount, localMap);
                emitNode(c.getBody(), b, argCount, localMap);
                emitMatchChain(cases, caseIdx + 1, scrutineeLocal, b, argCount, localMap);
                b.endConditional();
            } else {
                emitNode(c.getBody(), b, argCount, localMap);
            }
            return;
        }
        var ilb = c.getIfLetBindings().get(iletIdx);
        PatternIR ilpat = ilb.getPattern();
        if (ilpat instanceof PatternIR.Variant iv) {
            // Store the iflet expression into a fresh local so we can
            // both test its tag and later unwrap the payload.
            BytecodeLocal tmp = b.createLocal();
            b.beginBlock();
            b.beginStoreLocal(tmp);
            emitNode(ilb.getExpr(), b, argCount, localMap);
            b.endStoreLocal();
            b.beginConditional();
            b.beginVariantTagEquals(iv.getTag(), iv.getTagName());
            b.emitLoadLocal(tmp);
            b.endVariantTagEquals();
            // Then: bind captured fields and continue.
            b.beginBlock();
            var names = iv.getFieldNames();
            var slots = iv.getFieldSlots();
            if (!names.isEmpty()) {
                if (names.size() == 1) {
                    // Single-field: ReadVariantField from variant directly.
                    int slot = slots.get(0);
                    if (slot >= 0) {
                        BytecodeLocal target = localMap[slot - argCount];
                        b.beginStoreLocal(target);
                        b.beginReadVariantField(names.get(0));
                        b.emitLoadLocal(tmp);
                        b.endReadVariantField();
                        b.endStoreLocal();
                    }
                } else {
                    BytecodeLocal payloadLocal = b.createLocal();
                    b.beginStoreLocal(payloadLocal);
                    b.beginUnwrapSinglePayload();
                    b.emitLoadLocal(tmp);
                    b.endUnwrapSinglePayload();
                    b.endStoreLocal();
                    for (int i = 0; i < names.size(); i++) {
                        int slot = slots.get(i);
                        if (slot < 0) continue;
                        BytecodeLocal target = localMap[slot - argCount];
                        b.beginStoreLocal(target);
                        b.beginReadFieldByName(names.get(i));
                        b.emitLoadLocal(payloadLocal);
                        b.endReadFieldByName();
                        b.endStoreLocal();
                    }
                }
            }
            emitIfLetChain(c, iletIdx + 1, cases, caseIdx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            // Else: iflet mismatch — fall through to the next case.
            emitMatchChain(cases, caseIdx + 1, scrutineeLocal, b, argCount, localMap);
            b.endConditional();
            b.endBlock();
            return;
        }
        if (ilpat instanceof PatternIR.Record rp) {
            // Unconditional match — evaluate expr, then extract each
            // captured field into its bound slot, continue.
            b.beginBlock();
            BytecodeLocal tmp = b.createLocal();
            b.beginStoreLocal(tmp);
            emitNode(ilb.getExpr(), b, argCount, localMap);
            b.endStoreLocal();
            for (int i = 0; i < rp.getFieldNames().size(); i++) {
                BytecodeLocal target = localMap[rp.getFieldSlots().get(i) - argCount];
                b.beginStoreLocal(target);
                b.beginReadFieldByName(rp.getFieldNames().get(i));
                b.emitLoadLocal(tmp);
                b.endReadFieldByName();
                b.endStoreLocal();
            }
            emitIfLetChain(c, iletIdx + 1, cases, caseIdx, scrutineeLocal, b, argCount, localMap);
            b.endBlock();
            return;
        }
        // Wildcard iflet: bind expr to fieldSlots[0] if present.
        b.beginBlock();
        int wcSlot = ilb.getFieldSlots().isEmpty() ? -1 : ilb.getFieldSlots().get(0);
        if (wcSlot >= 0) {
            BytecodeLocal target = localMap[wcSlot - argCount];
            b.beginStoreLocal(target);
            emitNode(ilb.getExpr(), b, argCount, localMap);
            b.endStoreLocal();
        } else {
            // No binding — evaluate for side effects, drop.
            emitNode(ilb.getExpr(), b, argCount, localMap);
        }
        emitIfLetChain(c, iletIdx + 1, cases, caseIdx, scrutineeLocal, b, argCount, localMap);
        b.endBlock();
    }

    // ── Fused long tail-loop ────────────────────────────────

    /**
     * Attempts to emit a {@code FusedLongTailLoop} BDSL operation for a
     * 2-parameter self-tail-loop where:
     * <ul>
     *   <li>The condition is a comparison of one param with a constant</li>
     *   <li>Each param update is param OP constant (or param OP otherParam)</li>
     *   <li>The base case returns one of the params</li>
     * </ul>
     * Returns true if emission succeeded; the caller should skip the
     * direct-while fallback in that case.
     */
    /**
     * PROBE (temporary): names the refusal site when FusedLongTailLoop — the
     * tier that runs a whole tail loop in Java with no per-iteration BDSL
     * dispatch — declines a function. Refusal is otherwise silent, which is how
     * an 11 ns/iter loop allocating ~100 bytes/iter went unnoticed.
     */
    /**
     * Does a dump probe's filter select this function?
     *
     * <p>`*` IS NOT A CONVENIENCE. A top-level `let go = { i, acc } -> …` reaches
     * here with a NULL name — which is most user code — so a probe that matches
     * on the name alone cannot print the function anyone is actually looking at.
     * `MEZZE_DUMP_BC=go_z` printing nothing for a `go_z` that was right there is
     * what this is for.
     */
    private static boolean probeMatches(String want, String name) {
        if ("*".equals(want)) return true;
        return name != null && name.contains(want);
    }

    /** A name for a probe line, falling back to the hash when there is none. */
    private static String probeLabel(FunctionIR ir) {
        String n = ir.getName();
        if (n != null && !n.isEmpty()) return n;
        return "<unnamed " + ir.getHash() + ">";
    }

    /**
     * When set, the fused-tail emitters do all their matching and then return without
     * emitting — so the caller can learn that a loop WOULD fuse before it opens the
     * guarding conditional. A Bytecode DSL builder cannot be rolled back.
     */
    private boolean fltlDryRun = false;

    private static void fltlRefuse(String where) {
        if (System.getenv("MEZZE_TRACE_SELFTAIL") != null) {
            System.err.println("[selftail]   tier-1 declined at " + where);
        }
    }

    /** The fused tail tier for this arity, or false when the arity has none. */
    private boolean emitFusedTail(IfIR ifBody, FunctionIR ir, int paramCount, int captureCount,
                                  MezzeBytecodeRootNodeGen.Builder b, int argCount,
                                  BytecodeLocal[] localMap) {
        if (paramCount == 1) return tryEmitFusedLongTailLoop1P(ifBody, ir, captureCount, b, argCount, localMap);
        if (paramCount == 2) return tryEmitFusedLongTailLoop(ifBody, ir, paramCount, captureCount, b, argCount, localMap);
        if (paramCount == 3) return tryEmitFusedLongTailLoop3P(ifBody, ir, captureCount, b, argCount, localMap);
        return false;
    }

    private boolean tryEmitFusedLongTailLoop(
            IfIR ifBody, FunctionIR ir, int paramCount, int captureCount,
            MezzeBytecodeRootNodeGen.Builder b, int argCount,
            BytecodeLocal[] localMap) {
        NodeIR cond = ifBody.getCond();
        NodeIR thenBr = ifBody.getThenBr();
        NodeIR elseBr = ifBody.getElseBr();

        // Identify tail-call branch and base-case branch.
        // invertCond: the FusedLongTailLoop loops while condition is FALSE
        // (condition triggers the base case). When the tail call is in
        // the then-branch, we must negate the condition.
        CallDirectIR tailCall = null;
        NodeIR baseExpr = null;
        boolean invertCond = false;

        if (elseBr instanceof CallDirectIR ec && ec.isTailCall()
                && ec.getTargetHash().equals(ir.getHash())
                && ec.getArgs().size() == paramCount) {
            tailCall = ec; baseExpr = thenBr;
        } else if (thenBr instanceof CallDirectIR tc && tc.isTailCall()
                && tc.getTargetHash().equals(ir.getHash())
                && tc.getArgs().size() == paramCount) {
            tailCall = tc; baseExpr = elseBr;
            invertCond = true;
        }
        if (tailCall == null) { fltlRefuse("line8520"); return false; }

        // Helper: resolve IR node to param index (0-based), or -1.
        // Params appear as ReadLocalIR(slot < argCount, slot >= captureCount)
        // or ReadArgIR(index >= captureCount).
        int ac = captureCount + paramCount; // argCount
        java.util.function.ToIntFunction<NodeIR> paramIdx = n -> {
            if (n instanceof ReadLocalIR rl && rl.getSlot() < ac && rl.getSlot() >= captureCount)
                return rl.getSlot() - captureCount;
            if (n instanceof ReadArgIR ra && ra.getIndex() >= captureCount && ra.getIndex() < ac)
                return ra.getIndex() - captureCount;
            return -1;
        };

        // Base case must read one of the params.
        int resultIdx = paramIdx.applyAsInt(baseExpr);
        if (resultIdx < 0) { fltlRefuse("line8536"); return false; }

        // Condition must be a comparison (param CMP constant) or
        // (constant CMP param). Accepted IR shapes: InlineBinaryOpIR,
        // CallNativeIR (scalar-ABI 2-arg), or CallIndirectIR wrapping
        // ReadField(<op>, receiver) + MakeRecord{r = ...} (VarType path).
        InlineOp condOp = fltlExtractOp(cond);
        if (condOp == null) { fltlRefuse("line8543"); return false; }
        int condCmpOp = fltlClassifyCmp(condOp);
        if (condCmpOp < 0) { fltlRefuse("line8545"); return false; }
        NodeIR condLeft = fltlExtractChild(cond, 0);
        NodeIR condRight = fltlExtractChild(cond, 1);

        boolean condOnP0;
        long condRhsVal;
        int leftPI = paramIdx.applyAsInt(condLeft);
        int rightPI = paramIdx.applyAsInt(condRight);
        if (leftPI >= 0 && condRight instanceof LongLitIR clit) {
            condOnP0 = (leftPI == 0);
            condRhsVal = clit.getValue();
        } else if (rightPI >= 0 && condLeft instanceof LongLitIR clit) {
            condOnP0 = (rightPI == 0);
            condCmpOp = fltlSwapCmp(condCmpOp);
            condRhsVal = clit.getValue();
        } else {
            { fltlRefuse("line8561"); return false; }
        }

        // If tail call was in the then-branch, negate the condition.
        if (invertCond) condCmpOp = fltlNegateCmp(condCmpOp);

        // Classify each arg update.
        int[] updateOp = new int[2];
        long[] updateRhs = new long[2];
        boolean[] rhsIsOther = new boolean[2];

        for (int i = 0; i < paramCount; i++) {
            NodeIR arg = tailCall.getArgs().get(i);
            int pi = paramIdx.applyAsInt(arg);
            if (pi == i) { updateOp[i] = -1; continue; } // identity
            if (pi >= 0) return false; // reads OTHER param directly — too complex

            // Extract (op, leftNode, rightNode) from InlineBinaryOpIR,
            // CallNativeIR (scalar-ABI 2-arg), or CallIndirectIR
            // (VarType ability-dispatch: ReadField + MakeRecord).
            InlineOp extractedOp = fltlExtractOp(arg);
            if (extractedOp == null) { fltlRefuse("line8582"); return false; }
            int op = fltlClassifyArithOp(extractedOp);
            if (op < 0) { fltlRefuse("line8584"); return false; }
            NodeIR leftNode = fltlExtractChild(arg, 0);
            NodeIR rightNode = fltlExtractChild(arg, 1);

            // Left must be THIS param
            int lpi = paramIdx.applyAsInt(leftNode);
            if (lpi != i) { fltlRefuse("line8590"); return false; }

            // Right: LongLitIR or OTHER param
            if (rightNode instanceof LongLitIR rlit) {
                updateOp[i] = op;
                updateRhs[i] = rlit.getValue();
                rhsIsOther[i] = false;
            } else {
                int rpi = paramIdx.applyAsInt(rightNode);
                if (rpi < 0 || rpi == i) { fltlRefuse("line8599"); return false; }
                updateOp[i] = op;
                updateRhs[i] = 0;
                rhsIsOther[i] = true;
            }
        }

        // All checks passed — emit FusedLongTailLoop.
        int config = MezzeBytecodeRootNode.fltlPack(
                condCmpOp, condOnP0,
                updateOp[0], updateOp[1],
                resultIdx,
                rhsIsOther[0], rhsIsOther[1]);

        if (fltlDryRun) return true;   // matched; the caller emits it under a guard
        b.beginFusedLongTailLoop(config);
        // p0Init
        b.emitLoadArgument(captureCount);
        // p1Init
        b.emitLoadArgument(captureCount + 1);
        // condRhs
        b.emitLoadLongConstant(condRhsVal);
        // p0UpdateRhs (0 if identity or other-param)
        b.emitLoadLongConstant(updateRhs[0]);
        // p1UpdateRhs
        b.emitLoadLongConstant(updateRhs[1]);
        b.endFusedLongTailLoop();

        return true;
    }

    /**
     * Try to emit a {@link MezzeBytecodeRootNode.FusedLongTailLoop3P} for a
     * 3-param tail-recursive function — the same shape the 2-param version
     * accepts, one parameter wider:
     * <pre>
     *   let f = { p0, p1, p2 } ->
     *     if pK cmp lit then pR
     *     else f { p0 = p0 op rhs, p1 = p1 op rhs, p2 = p2 op rhs }
     * </pre>
     * where each `rhs` is a long literal or ANOTHER parameter, and any update
     * may be the identity.
     *
     * Added because the tiers stopping at two parameters was itself a cliff: a
     * 3-param loop doing ordinary direct arithmetic measured 34 ns/iter against
     * 0.45 for the identical 2-param loop. See `bench/cases/dispatch_probe`.
     */
    private boolean tryEmitFusedLongTailLoop3P(
            IfIR ifBody, FunctionIR ir, int captureCount,
            MezzeBytecodeRootNodeGen.Builder b, int argCount,
            BytecodeLocal[] localMap) {
        final int paramCount = 3;
        NodeIR cond = ifBody.getCond();
        NodeIR thenBr = ifBody.getThenBr();
        NodeIR elseBr = ifBody.getElseBr();

        CallDirectIR tailCall = null;
        NodeIR baseExpr = null;
        boolean invertCond = false;
        if (elseBr instanceof CallDirectIR ec && ec.isTailCall()
                && ec.getTargetHash().equals(ir.getHash())
                && ec.getArgs().size() == paramCount) {
            tailCall = ec; baseExpr = thenBr;
        } else if (thenBr instanceof CallDirectIR tc && tc.isTailCall()
                && tc.getTargetHash().equals(ir.getHash())
                && tc.getArgs().size() == paramCount) {
            tailCall = tc; baseExpr = elseBr; invertCond = true;
        }
        if (tailCall == null) { fltlRefuse("3P:no-self-tail"); return false; }

        final int ac = captureCount + paramCount;
        java.util.function.ToIntFunction<NodeIR> paramIdx = n -> {
            if (n instanceof ReadLocalIR rl && rl.getSlot() < ac && rl.getSlot() >= captureCount)
                return rl.getSlot() - captureCount;
            if (n instanceof ReadArgIR ra && ra.getIndex() >= captureCount && ra.getIndex() < ac)
                return ra.getIndex() - captureCount;
            return -1;
        };

        // The base case must return one of the params.
        int resultIdx = paramIdx.applyAsInt(baseExpr);
        if (resultIdx < 0) { fltlRefuse("3P:base-not-param"); return false; }

        InlineOp condOp = fltlExtractOp(cond);
        if (condOp == null) { fltlRefuse("3P:cond-not-op"); return false; }
        int condCmpOp = fltlClassifyCmp(condOp);
        if (condCmpOp < 0) { fltlRefuse("3P:cond-not-cmp"); return false; }
        NodeIR condLeft = fltlExtractChild(cond, 0);
        NodeIR condRight = fltlExtractChild(cond, 1);
        if (condLeft == null || condRight == null) { fltlRefuse("3P:cond-children"); return false; }

        int condOnIdx;
        long condRhsVal;
        int leftPI = paramIdx.applyAsInt(condLeft);
        int rightPI = paramIdx.applyAsInt(condRight);
        if (leftPI >= 0 && condRight instanceof LongLitIR clit) {
            condOnIdx = leftPI;
            condRhsVal = clit.getValue();
        } else if (rightPI >= 0 && condLeft instanceof LongLitIR clit) {
            // `0 < n` means the same as `n > 0`; swap so the param is on the left.
            condOnIdx = rightPI;
            condCmpOp = fltlSwapCmp(condCmpOp);
            condRhsVal = clit.getValue();
        } else {
            fltlRefuse("3P:cond-shape");
            return false;
        }
        if (invertCond) condCmpOp = fltlNegateCmp(condCmpOp);

        // Classify each parameter update.
        int[] updateOp = new int[paramCount];
        long[] updateRhs = new long[paramCount];
        int[] rhsSrc = new int[paramCount];   // 0 = literal, else param index + 1

        for (int i = 0; i < paramCount; i++) {
            NodeIR arg = tailCall.getArgs().get(i);
            int pi = paramIdx.applyAsInt(arg);
            if (pi == i) {                      // identity: carried unchanged
                updateOp[i] = -1;
                continue;
            }
            if (pi >= 0) {
                // `p0 = p1` — a pure permutation, which this operation has no
                // encoding for (every update is `self op rhs`).
                fltlRefuse("3P:update-is-other-param");
                return false;
            }
            InlineOp extracted = fltlExtractOp(arg);
            if (extracted == null) {
                fltlRefuse("3P:update-not-op kind=" + arg.getClass().getSimpleName());
                return false;
            }
            int op = fltlClassifyArithOp(extracted);
            if (op < 0) { fltlRefuse("3P:update-not-arith"); return false; }
            NodeIR leftNode = fltlExtractChild(arg, 0);
            NodeIR rightNode = fltlExtractChild(arg, 1);
            if (leftNode == null || rightNode == null) { fltlRefuse("3P:update-children"); return false; }
            // Left must be THIS param: the operation computes `self op rhs`.
            if (paramIdx.applyAsInt(leftNode) != i) { fltlRefuse("3P:update-left"); return false; }
            if (rightNode instanceof LongLitIR rlit) {
                updateOp[i] = op;
                updateRhs[i] = rlit.getValue();
                rhsSrc[i] = 0;
            } else {
                int rpi = paramIdx.applyAsInt(rightNode);
                if (rpi < 0) { fltlRefuse("3P:update-rhs"); return false; }
                updateOp[i] = op;
                updateRhs[i] = 0;
                rhsSrc[i] = rpi + 1;   // NAME the source param, don't just flag it
            }
        }

        int config = MezzeBytecodeRootNode.fltlPack3(
                condCmpOp, condOnIdx,
                updateOp[0], updateOp[1], updateOp[2],
                resultIdx,
                rhsSrc[0], rhsSrc[1], rhsSrc[2]);

        if (fltlDryRun) return true;   // matched; the caller emits it under a guard
        b.beginFusedLongTailLoop3P(config);
        b.emitLoadArgument(captureCount);          // p0Init
        b.emitLoadArgument(captureCount + 1);      // p1Init
        b.emitLoadArgument(captureCount + 2);      // p2Init
        b.emitLoadLongConstant(condRhsVal);        // condRhs
        b.emitLoadLongConstant(updateRhs[0]);      // p0UpdateRhs
        b.emitLoadLongConstant(updateRhs[1]);      // p1UpdateRhs
        b.emitLoadLongConstant(updateRhs[2]);      // p2UpdateRhs
        b.endFusedLongTailLoop3P();

        return true;
    }

    /**
     * Try to emit a FusedLongTailLoop1P for a 1-param tail-recursive function.
     * Handles patterns like:
     * <pre>
     *   countdown = { n } -> if n == 0 then 0 else countdown { n = n - 1 }
     *   count_up  = { n } -> if n >= 100 then n else count_up { n = n + 1 }
     * </pre>
     * Base case can return the param (resultIsParam=true) or a long literal.
     */
    private boolean tryEmitFusedLongTailLoop1P(
            IfIR ifBody, FunctionIR ir, int captureCount,
            MezzeBytecodeRootNodeGen.Builder b, int argCount,
            BytecodeLocal[] localMap) {
        NodeIR cond = ifBody.getCond();
        NodeIR thenBr = ifBody.getThenBr();
        NodeIR elseBr = ifBody.getElseBr();

        // Identify tail-call branch and base-case branch.
        CallDirectIR tailCall = null;
        NodeIR baseExpr = null;
        boolean invertCond = false;

        if (elseBr instanceof CallDirectIR ec && ec.isTailCall()
                && ec.getTargetHash().equals(ir.getHash())
                && ec.getArgs().size() == 1) {
            tailCall = ec; baseExpr = thenBr;
        } else if (thenBr instanceof CallDirectIR tc && tc.isTailCall()
                && tc.getTargetHash().equals(ir.getHash())
                && tc.getArgs().size() == 1) {
            tailCall = tc; baseExpr = elseBr;
            invertCond = true;
        }
        if (tailCall == null) return false;

        // Param resolver: single param at slot captureCount.
        int paramSlot = captureCount;
        java.util.function.ToIntFunction<NodeIR> paramIdx = n -> {
            if (n instanceof ReadLocalIR rl && rl.getSlot() == paramSlot) return 0;
            if (n instanceof ReadArgIR ra && ra.getIndex() == paramSlot) return 0;
            return -1;
        };

        // Base case: param read OR long literal.
        boolean resultIsParam;
        long baseLitVal = 0;
        if (paramIdx.applyAsInt(baseExpr) == 0) {
            resultIsParam = true;
        } else if (baseExpr instanceof LongLitIR lit) {
            resultIsParam = false;
            baseLitVal = lit.getValue();
        } else {
            return false;
        }

        // Condition: param CMP literal or literal CMP param.
        InlineOp condOp = fltlExtractOp(cond);
        if (condOp == null) return false;
        int condCmpOp = fltlClassifyCmp(condOp);
        if (condCmpOp < 0) return false;
        NodeIR condLeft = fltlExtractChild(cond, 0);
        NodeIR condRight = fltlExtractChild(cond, 1);

        long condRhsVal;
        if (paramIdx.applyAsInt(condLeft) == 0 && condRight instanceof LongLitIR clit) {
            condRhsVal = clit.getValue();
        } else if (paramIdx.applyAsInt(condRight) == 0 && condLeft instanceof LongLitIR clit) {
            condCmpOp = fltlSwapCmp(condCmpOp);
            condRhsVal = clit.getValue();
        } else {
            return false;
        }

        if (invertCond) condCmpOp = fltlNegateCmp(condCmpOp);

        // Classify update expression: param op literal.
        NodeIR updateArg = tailCall.getArgs().get(0);
        int pi = paramIdx.applyAsInt(updateArg);
        int p0Op;
        long p0Rhs;
        if (pi == 0) {
            // Identity update (no change to param — infinite loop guard above
            // via condition, but structurally valid).
            p0Op = -1;
            p0Rhs = 0;
        } else {
            InlineOp extractedOp = fltlExtractOp(updateArg);
            if (extractedOp == null) return false;
            p0Op = fltlClassifyArithOp(extractedOp);
            if (p0Op < 0) return false;
            NodeIR leftNode = fltlExtractChild(updateArg, 0);
            NodeIR rightNode = fltlExtractChild(updateArg, 1);

            // Left must be the param.
            if (paramIdx.applyAsInt(leftNode) != 0) return false;

            // Right must be a literal.
            if (rightNode instanceof LongLitIR rlit) {
                p0Rhs = rlit.getValue();
            } else {
                return false;
            }
        }

        // All checks passed — emit FusedLongTailLoop1P.
        int config = MezzeBytecodeRootNode.fltl1pPack(condCmpOp, p0Op, resultIsParam);

        if (fltlDryRun) return true;   // matched; the caller emits it under a guard
        b.beginFusedLongTailLoop1P(config);
        // p0Init
        b.emitLoadArgument(captureCount);
        // condRhs
        b.emitLoadLongConstant(condRhsVal);
        // p0UpdateRhs
        b.emitLoadLongConstant(p0Rhs);
        // baseResult
        b.emitLoadLongConstant(baseLitVal);
        b.endFusedLongTailLoop1P();

        return true;
    }

    private static int fltlClassifyCmp(InlineOp op) {
        return switch (op) {
            case EQ  -> 5;
            case NEQ -> 6;
            case LT  -> 7;
            case LE  -> 8;
            case GT  -> 9;
            case GE  -> 10;
            default  -> -1;
        };
    }

    private static int fltlSwapCmp(int cmpOp) {
        // Swap sides: a < b ↔ b > a
        return switch (cmpOp) {
            case 7 -> 9;   // LT ↔ GT
            case 8 -> 10;  // LE ↔ GE
            case 9 -> 7;   // GT ↔ LT
            case 10 -> 8;  // GE ↔ LE
            default -> cmpOp; // EQ, NEQ are symmetric
        };
    }

    private static int fltlNegateCmp(int cmpOp) {
        // Negate: !(a == b) → a != b, !(a < b) → a >= b, etc.
        return switch (cmpOp) {
            case 5 -> 6;   // EQ → NEQ
            case 6 -> 5;   // NEQ → EQ
            case 7 -> 10;  // LT → GE
            case 8 -> 9;   // LE → GT
            case 9 -> 8;   // GT → LE
            case 10 -> 7;  // GE → LT
            default -> cmpOp;
        };
    }

    private static int fltlClassifyArithOp(InlineOp op) {
        return switch (op) {
            case ADD -> 0;
            case SUB -> 1;
            case MUL -> 2;
            case DIV -> 3;
            case MOD -> 4;
            default  -> -1;
        };
    }

    /** Classify a CallNativeIR name via its NativeSignature's inlineOp. */
    private static int fltlClassifyNativeArithOp(String name) {
        var sig = NativeSignatures.INSTANCE.signatureOf(name);
        if (sig == null || sig.getInlineOp() == null) return -1;
        return fltlClassifyArithOp(sig.getInlineOp());
    }

    /**
     * Unified extraction of the {@link InlineOp} from any binary-op IR shape:
     * <ol>
     *   <li>{@code InlineBinaryOpIR} — direct inline op</li>
     *   <li>{@code CallNativeIR} (scalar-ABI, 2-arg) — via NativeSignatures</li>
     *   <li>{@code CallIndirectIR(ReadField(receiver, opName), MakeRecord{r=...})}
     *       — VarType ability-dispatch path (the receiver IS the left operand;
     *       "r" field IS the right operand). Uses {@link #inlineOpFor} to map
     *       the field name to an InlineOp.</li>
     * </ol>
     * Returns the InlineOp, or null if the node doesn't match any shape.
     */
    /**
     * The two operands of a record-form scalar native, in the SIGNATURE's
     * parameter order, or null when the record does not supply exactly those
     * parameters.
     *
     * Binding by declared parameter name rather than by field position is what
     * makes this safe: the record is a Mezze record, so its fields carry names
     * and may be written in any order.
     */
    /* package-private for NativeRecordOperandTest */
    static java.util.List<NodeIR> fltlRecordOperands(
            CallNativeIR cnir,
            com.mezze.language.truffleir.NativeSignature sig) {
        if (sig.getInlineOp() == null) return null;
        if (sig.getParams().size() != 2) return null;
        if (!(cnir.getArg() instanceof MakeRecordIR mr)) return null;
        java.util.List<NodeIR> out = new java.util.ArrayList<>(2);
        for (var p : sig.getParams()) {
            NodeIR found = null;
            int seen = 0;
            for (FieldIR f : mr.getFields()) {
                if (p.getName().equals(f.getName())) { found = f.getValue(); seen++; }
            }
            // A spread or a duplicate field means we cannot be sure which value
            // binds, so decline rather than guess.
            if (found == null || seen != 1) return null;
            out.add(found);
        }
        // Every field must be accounted for; an extra one would be dropped.
        long fieldCount = mr.getFields().stream().filter(f -> f instanceof FieldIR).count();
        if (fieldCount != mr.getFields().size() || fieldCount != 2) return null;
        return out;
    }

    /**
     * True when the record writes its fields in exactly the signature's
     * parameter order, so collapsing it to a left-then-right inline op cannot
     * reorder two operand expressions.
     */
    /* package-private for NativeRecordOperandTest */
    static boolean fltlRecordFieldsInSigOrder(
            MakeRecordIR mr,
            com.mezze.language.truffleir.NativeSignature sig) {
        var params = sig.getParams();
        var fields = mr.getFields();
        if (fields.size() != params.size()) return false;
        for (int i = 0; i < fields.size(); i++) {
            if (!(fields.get(i) instanceof FieldIR f)) return false;
            if (!params.get(i).getName().equals(f.getName())) return false;
        }
        return true;
    }

    private InlineOp fltlExtractOp(NodeIR node) {
        if (node instanceof InlineBinaryOpIR bin) {
            return bin.getOp();
        }
        if (node instanceof CallNativeIR cnir) {
            var sig = NativeSignatures.INSTANCE.signatureOf(cnir.getName());
            if (sig == null) return null;
            // Positional (scalar-ABI) form.
            if (cnir.isScalarABI() && cnir.getArgs().size() == 2) {
                return sig.getInlineOp();
            }
            // RECORD form. A record is Mezze's SYNTAX, for the typechecker; by
            // the time we are emitting bytecode it should have become
            // positional operands. It has not here, and it cannot be fixed at
            // compile time: under `mez build` the NativeSignatures registry is
            // EMPTY (the interpreter module is `compileOnly` in the CLI), so
            // the lowering-side collapse to InlineBinaryOpIR never runs and
            // `__native_int_add { l = acc, r = n }` survives into the IR with
            // inlineOp=null. We ARE in the interpreter, where the registry is
            // loaded, so read the operands out of the record by the
            // signature's parameter names instead of refusing the function.
            //
            // WHY IT MATTERS: refusing here made FusedLongTailLoop decline
            // every annotation-free numeric tail loop, which then ran as BDSL
            // bytecode allocating a MezzeRecord per iteration. Measured on a
            // 20M-iteration sum: 12 ns/iter refused vs 0.25 ns/iter fused —
            // 48x, and the fused form allocates nothing (GC count flat from
            // 20M to 40M iterations).
            if (fltlRecordOperands(cnir, sig) != null) {
                return sig.getInlineOp();
            }
            return null;
        }
        if (node instanceof CallIndirectIR ci
                && ci.getFunction() instanceof ReadFieldIR rf
                && ci.getArg() instanceof MakeRecordIR) {
            return inlineOpFor(rf.getFieldName());
        }
        return null;
    }

    /**
     * Retrieve the left (index=0) or right (index=1) child from a
     * binary-op IR node matched by {@link #fltlExtractBinOp}.
     */
    private static NodeIR fltlExtractChild(NodeIR node, int childIdx) {
        if (node instanceof InlineBinaryOpIR bin) {
            return childIdx == 0 ? bin.getLeft() : bin.getRight();
        }
        if (node instanceof CallNativeIR cnir) {
            if (cnir.isScalarABI() && childIdx < cnir.getArgs().size()) {
                return cnir.getArgs().get(childIdx);
            }
            // Record form — see fltlExtractOp. Operand order follows the
            // SIGNATURE's parameter order, not the order the fields happen to
            // be written in, so `{ r = .., l = .. }` still binds correctly.
            var sig = NativeSignatures.INSTANCE.signatureOf(cnir.getName());
            if (sig != null) {
                java.util.List<NodeIR> ops = fltlRecordOperands(cnir, sig);
                if (ops != null && childIdx < ops.size()) return ops.get(childIdx);
            }
            return null;
        }
        if (node instanceof CallIndirectIR ci
                && ci.getFunction() instanceof ReadFieldIR rf) {
            if (childIdx == 0) return rf.getRecord(); // receiver = left operand
            // Right operand is the "r" field of the MakeRecord arg
            if (ci.getArg() instanceof MakeRecordIR mr) {
                for (FieldIR f : mr.getFields()) {
                    if ("r".equals(f.getName())) return f.getValue();
                }
            }
            return null;
        }
        return null;
    }

    // ── Self-tail-loop helpers ────────────────────────────────

    /**
     * Returns true if {@code node} is a call-free expression — safe to
     * use as the base-case result in the direct-while self-tail-loop
     * optimisation without risking a stale {@code selfTailContinueFlag}.
     */
    private static boolean stlIsSimpleExpr(NodeIR node) {
        if (node instanceof ReadLocalIR || node instanceof ReadArgIR
                || node instanceof ReadCaptureIR
                || node instanceof ReadGlobalByHashIR
                || node instanceof ReadGlobalFnByHashIR
                || node instanceof LongLitIR || node instanceof DoubleLitIR
                || node instanceof BoolLitIR || node instanceof StringLitIR
                || node instanceof UnitLitIR || node instanceof CharLitIR
                || node instanceof FracLitIR) {
            return true;
        }
        if (node instanceof InlineBinaryOpIR bin) {
            InlineOp op = bin.getOp();
            if (op == InlineOp.NEG || op == InlineOp.NOT) {
                return stlIsSimpleExpr(bin.getLeft());
            }
            return stlIsSimpleExpr(bin.getLeft())
                    && stlIsSimpleExpr(bin.getRight());
        }
        if (node instanceof ReadFieldIR rf) {
            return stlIsSimpleExpr(rf.getRecord());
        }
        if (node instanceof MakeRecordIR rec) {
            for (FieldIR f : rec.getFields()) {
                if (!stlIsSimpleExpr(f.getValue())) return false;
            }
            return true;
        }
        return false;
    }

    /**
     * Emits the logical negation of {@code cond}. For comparison ops
     * the inverse is emitted directly (LE→GT, etc.); otherwise wraps
     * in {@code DirectNot}.
     */
    private void stlEmitInvertedCond(NodeIR cond,
                                     MezzeBytecodeRootNodeGen.Builder b,
                                     int argCount,
                                     BytecodeLocal[] localMap) {
        if (cond instanceof InlineBinaryOpIR bin) {
            InlineOp inv = switch (bin.getOp()) {
                case LE -> InlineOp.GT;
                case LT -> InlineOp.GE;
                case GE -> InlineOp.LT;
                case GT -> InlineOp.LE;
                case EQ -> InlineOp.NEQ;
                case NEQ -> InlineOp.EQ;
                default -> null;
            };
            if (inv != null) {
                emitNode(new InlineBinaryOpIR(inv, bin.getLeft(),
                        bin.getRight(), bin.getSrc()), b, argCount, localMap);
                return;
            }
        }
        // Fallback: wrap in DirectNot.
        b.beginDirectNot();
        emitNode(cond, b, argCount, localMap);
        b.endDirectNot();
    }

    /**
     * Emits param updates for a self-tail-call.  Identity args (an arg
     * that just reads the same param back) are elided entirely.  When
     * multiple params change, evaluation goes through temp locals to
     * preserve order-of-evaluation.
     */
    /**
     * The self tail call at the end of a BLOCK branch, or null when this
     * branch is not that shape.
     *
     * NARROW ON PURPOSE: every statement must be a bare native call (or, since
     * 2026-12-18, a `let` that {@link #stlLetIsLoopSafe} admits), which is
     * exactly what a mut op lowers to (`incr { n = c, delta = 1 }` is a
     * `CallNativeIR` in statement position) and is the shape this was measured
     * on. A native is not a user function, so a statement cannot itself be the
     * self call, and the rewrite is then plainly order-preserving — the
     * statements run, then the parameters update, exactly as before.
     *
     * Widening this to arbitrary statements is a separate question: a `let` in
     * the branch writes a slot whose lifetime would become the loop body, and
     * a nested self call would need checking against the tail-call flag the
     * trampoline relies on. Neither is needed for the measured case, so
     * neither is assumed.
     */
    private com.mezze.language.truffleir.CallDirectIR stlBlockTailCall(
            NodeIR branch, com.mezze.language.truffleir.FunctionIR ir, int paramCount) {
        if (!(branch instanceof com.mezze.language.truffleir.BlockIR blk)) return null;
        if (!(blk.getResult() instanceof CallDirectIR call)) return null;
        if (!call.isTailCall()) return null;
        if (!call.getTargetHash().equals(ir.getHash())) return null;
        if (call.getArgs().size() != paramCount) return null;
        if (blk.getStmts().isEmpty()) return null;
        for (com.mezze.language.truffleir.StmtIR st : blk.getStmts()) {
            if (st instanceof com.mezze.language.truffleir.StmtIR.Let let) {
                if (!stlLetIsLoopSafe(let)) return null;
                continue;
            }
            if (!(st instanceof com.mezze.language.truffleir.StmtIR.Expr ex)) return null;
            if (!(ex.getNode() instanceof com.mezze.language.truffleir.CallNativeIR)) return null;
        }
        return call;
    }

    /**
     * May a `let` inside a block-bodied tail loop be emitted as a plain store in the
     * direct-while body?
     *
     * <p>WHY THIS WAS ADDED. A `let` is the most ordinary statement a loop body has:
     * <pre>
     *   go = { i, acc } -> if i <= 0 then acc
     *                      else do let s = f { a = i }
     *                              go { i = i - 1, acc = acc + s }
     * </pre>
     * and the guard above admitted only bare native calls, so EVERY such loop fell to the
     * flag-based fallback. Measured on bench/cases/constrained_call at 1e9 iterations,
     * two loops identical but for `let`: 537 ps in expression position against 740 with
     * the binding — 1.38x for writing the loop the way people write loops.
     *
     * <p>THE CONDITIONS, each one a way the plain store could differ from the ordinary
     * block emitter:
     * <ul>
     *   <li>(The debugger's wrapping is NOT a condition: the emission site writes the
     *       same SourceSection and StatementTag the ordinary emitter does. A first
     *       version refused whenever a source was attached, which is nearly always, and
     *       so never fired — caught by the path test, not by a value test.)
     *   <li>NOT a top-level entry let, which must also publish to the context's globals.
     *   <li>NOT a lambda, whose binding the emitter records for devirtualisation.
     *   <li>NO tail call inside the value: hoisting one into the loop body would turn a
     *       tail call into a non-tail one.
     *   <li>CANNOT YIELD A SUSPENSION, so nothing needs intercepting before the store.
     * </ul>
     * A let's slot is written before it is read on every iteration, so its lifetime
     * becoming the loop body — the concern recorded above — changes nothing observable.
     * The slot is NOT entered in the fusion-peel map; a use is then a plain local read,
     * which is correct and merely declines one optimisation inside the loop body.
     */
    private boolean stlLetIsLoopSafe(com.mezze.language.truffleir.StmtIR.Let let) {
        if (entryTopLevelLets.containsKey(let)) return false;
        NodeIR v = let.getValue();
        if (v instanceof MakeLambdaIR) return false;
        if (hasTailCall(v)) return false;
        if (canYieldSuspended(v)) return false;
        return true;
    }

    private void stlEmitParamUpdate(java.util.List<NodeIR> args,
                                    BytecodeLocal[] stlParams,
                                    MezzeBytecodeRootNodeGen.Builder b,
                                    int argCount,
                                    BytecodeLocal[] localMap) {
        int n = args.size();

        // Identify identity args.
        boolean[] identity = new boolean[n];
        int changeCount = 0;
        for (int i = 0; i < n; i++) {
            identity[i] = stlIsIdentityArg(args.get(i), i);
            if (!identity[i]) changeCount++;
        }

        if (changeCount == 0) {
            // All identity — degenerate infinite loop, just emit a
            // dummy so the While body has a value.
            b.emitLoadLongConstant(0L);
            return;
        }

        b.beginBlock();
        if (changeCount == 1) {
            // Single change — no order-of-evaluation risk.
            for (int i = 0; i < n; i++) {
                if (!identity[i]) {
                    b.beginStoreLocal(stlParams[i]);
                    emitNode(args.get(i), b, argCount, localMap);
                    b.endStoreLocal();
                }
            }
        } else {
            // Multiple changes — evaluate into temps first.
            BytecodeLocal[] temps = new BytecodeLocal[n];
            for (int i = 0; i < n; i++) {
                if (!identity[i]) {
                    temps[i] = b.createLocal();
                    b.beginStoreLocal(temps[i]);
                    emitNode(args.get(i), b, argCount, localMap);
                    b.endStoreLocal();
                }
            }
            for (int i = 0; i < n; i++) {
                if (!identity[i]) {
                    b.beginStoreLocal(stlParams[i]);
                    b.emitLoadLocal(temps[i]);
                    b.endStoreLocal();
                }
            }
        }
        b.endBlock();
    }

    /**
     * Returns true if {@code arg} at position {@code paramIndex} is
     * an identity read of the corresponding self-tail-loop parameter.
     */
    private boolean stlIsIdentityArg(NodeIR arg, int paramIndex) {
        int expected = selfTailCaptureCount + paramIndex;
        if (arg instanceof ReadLocalIR r) return r.getSlot() == expected;
        if (arg instanceof ReadArgIR r) return r.getIndex() == expected;
        return false;
    }
}
