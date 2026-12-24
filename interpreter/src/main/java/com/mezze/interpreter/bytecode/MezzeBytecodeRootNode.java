package com.mezze.interpreter.bytecode;

import com.mezze.interpreter.nodes.builtin.primitives.PrimitiveNatives;
import com.mezze.interpreter.nodes.builtin.dsl.NativeHandler;
import com.mezze.interpreter.nodes.builtin.dsl.NativeHandlers;
import com.mezze.interpreter.nodes.builtin.dsl.PositionalArgs;
import com.mezze.interpreter.nodes.builtin.dsl.TypedNativeHandlers;
import com.mezze.interpreter.nodes.function.TailCallException;
import com.mezze.language.typedast.Hash;
import com.mezze.interpreter.nodes.ReadGlobalByHashNode;
import com.mezze.interpreter.nodes.ReadGlobalFnByHashNode;
import com.mezze.interpreter.nodes.inline.DirectAddNode;
import com.mezze.interpreter.nodes.inline.DirectAndNode;
import com.mezze.interpreter.nodes.inline.DirectDivideNode;
import com.mezze.interpreter.nodes.inline.DirectEqualNode;
import com.mezze.interpreter.nodes.inline.DirectGreaterThanNode;
import com.mezze.interpreter.nodes.inline.DirectGreaterThanOrEqualNode;
import com.mezze.interpreter.nodes.inline.DirectLessThanNode;
import com.mezze.interpreter.nodes.inline.DirectLessThanOrEqualNode;
import com.mezze.interpreter.nodes.inline.DirectModuloNode;
import com.mezze.interpreter.nodes.inline.DirectMultiplyNode;
import com.mezze.interpreter.nodes.inline.DirectNegateNode;
import com.mezze.interpreter.nodes.inline.DirectNotEqualNode;
import com.mezze.interpreter.nodes.inline.DirectNotNode;
import com.mezze.interpreter.nodes.inline.DirectOrNode;
import com.mezze.interpreter.nodes.inline.DirectSubtractNode;
import com.mezze.interpreter.runtime.MezzeLanguage;
import com.mezze.datastructures.seq.MezzeSeq;
import com.mezze.interpreter.values.MezzeFunction;
import com.mezze.interpreter.values.MezzeRecord;
import com.mezze.interpreter.values.MezzeRecord.FieldLocation;
import com.mezze.interpreter.values.MezzeRecord.Shape;
import com.mezze.interpreter.values.ShapeCache;
import com.mezze.interpreter.values.MezzeVariant;
import com.mezze.interpreter.values.MezzeVariant.TagRegistry;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.HostCompilerDirectives.InliningCutoff;
import com.oracle.truffle.api.bytecode.BytecodeRootNode;
import com.oracle.truffle.api.bytecode.ConstantOperand;
import com.oracle.truffle.api.bytecode.ForceQuickening;
import com.oracle.truffle.api.bytecode.GenerateBytecode;
import com.oracle.truffle.api.bytecode.Operation;
import com.oracle.truffle.api.bytecode.OperationProxy;
import com.oracle.truffle.api.bytecode.Variadic;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.ImportStatic;
import com.oracle.truffle.api.dsl.ReportPolymorphism;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.profiles.InlinedLoopConditionProfile;

/**
 * Bytecode DSL root node for Mezze — Phase 1 walking skeleton.
 *
 * <p>This is the FIRST commit of the Bytecode DSL migration
 * (task #277, plan in docs/perf/bytecode-dsl-migration-2026-07.md).
 * Deliberately minimal: only three operations, enough to prove the
 * annotation processor generates code and the skeleton links.
 *
 * <p>Operations shipped here:
 * <ul>
 *   <li>{@code LoadLongConstant} — push a compile-time long onto the stack</li>
 *   <li>{@code AddLong} — pop two longs, push their overflow-checked sum</li>
 *   <li>The implicit {@code Return} op that BDSL provides for free</li>
 * </ul>
 *
 * <p>Everything else — records, effects, calls, control flow — comes
 * in later phases. Programs that need those still route through the
 * AST interpreter (see BytecodeCompiler.canLower).
 *
 * <p>Generated class: {@code MezzeBytecodeRootNodeGen}. To construct
 * an executable root node, call
 * {@code MezzeBytecodeRootNodeGen.create(...)} with a builder
 * callback that emits the operation sequence.
 */
/**
 * @GenerateBytecode flag settings — chosen after Phase 0 reading of the
 * Truffle 25 BDSL user guide + Optimization guide + SimpleLanguage's
 * production BDSL root. Rationale for each:
 *
 * <ul>
 *   <li>{@code boxingEliminationTypes = long/double/boolean}: THE
 *     setting that makes BDSL beat AST perf on numeric loops. Without
 *     it primitive→object→primitive shuffles cost both the interpreter
 *     and the JIT. Same three types our existing typed native bridges
 *     already handle.
 *   <li>{@code enableUncachedInterpreter = true}: docs "strongly
 *     recommended". Executes without profiling overhead until
 *     defaultUncachedThreshold, then transitions to cached. Great for
 *     cold `mez exec` runs and tests.
 *   <li>{@code enableQuickening = true}: underlying mechanism for
 *     boxing elimination + typed hot paths. Requires per-op
 *     {@code @ForceQuickening} to opt into type-specialized rewrites
 *     (see AddLong below).
 *   <li>{@code enableYield = true}: emits ContinuationResult/
 *     ContinuationRootNode primitives that Phase 5 will build
 *     algebraic-effect handlers on top of. Cheap to turn on now.
 *   <li>{@code enableBlockScoping = true} (default): frame slots
 *     inside blocks auto-recycle on block exit. Reduces frame size
 *     for functions with branches — free win.
 *   <li>{@code enableSerialization = true}: our stdlib snapshot may
 *     want to serialize precompiled BDSL later.
 *   <li>{@code enableTagInstrumentation = true}: LSP / debugger
 *     tooling (chromeinspector, etc.) works out of the box.
 * </ul>
 */
@GenerateBytecode(
    languageClass = MezzeLanguage.class,
    // Boxing elimination DISABLED — BDSL quickenings (LOAD_ARGUMENT$LONG,
    // POP$LONG, TAG_LEAVE$LONG) mutate the bytecode array in-flight,
    // invalidating compilation assumptions. With recursive call patterns
    // (fib), this causes an infinite compile→deopt storm where compiled
    // code address stays 0x0 and is never installed, regardless of
    // compilation threshold. The Truffle compiler and quickening system
    // race on different threads — even with thresholds high enough for
    // quickenings to stabilize, the invalidation cycle persists.
    // Requires upstream Truffle fix (quickening-aware compilation
    // assumption) or BDSL-level manual typed locals.
    // MEASURED 2026-11-03 (mez nightly-202611030641, Truffle 25.0.3), and the
    // numbers correct two things in the note above.
    //
    //  1. THE STORM NO LONGER REPRODUCES. Flipping this to
    //     {long,double,boolean} and running bench/cases/boxing_probe gives
    //     fib(30) in 3ms across three warmed runs, with no compile->deopt
    //     storm and no `Addr 0x0`. The blocker the note describes is stale on
    //     25.0.3. Left OFF regardless, because:
    //  2. TURNING IT ON CHANGES NOTHING MEASURABLE. A tail loop stays at
    //     13 ns/iter against 12 ns/iter with it off — inside noise. So the flag
    //     alone is not the win the note implies; the quickenings it enables do
    //     not reach the loop's hot locals.
    //
    // WHAT THE LOOP COST ACTUALLY IS: a self-tail LOOP keeps its parameters in
    // BDSL locals across the backward branch, and sum_tr (1 arithmetic op per
    // iteration) and arith (4 ops) BOTH cost 12-13 ns/iter — identical. A fixed
    // per-iteration cost that does not move with the amount of arithmetic is
    // not the arithmetic. Meanwhile fib, which passes values on the operand
    // stack inside one recursively-inlined compilation unit, is at PARITY with
    // Java (1.1 vs 1.06 ns/call) because escape analysis removes the boxing
    // there.
    //
    // The open lead is NOT this flag but a hard compile failure visible in the
    // same trace, present with the flag either way:
    //     opt failed MezzeRootNode[__entry__] Reason: SourceStackTraceBailout:
    //     Object of type FrameWithoutBoxing should not be materialized
    //     (must not pass virtual object into an invoke that cannot be inlined)
    // A materialized frame cannot have its slots virtualized, which would
    // explain a fixed per-iteration cost that no boxing flag can touch.
    //
    // 2026-11-03 — ENABLED, and everything above is still true of the case it
    // measured. That case was a tail loop with NO locals, where the values
    // never leave the operand stack; the flag cannot help there and does not.
    // A tail loop whose body BINDS anything is a different shape: every store
    // into an Object-typed BDSL local boxes, so
    //     else do { let lo = i - 1  let add = i  go { i = lo, acc = acc + add } }
    // ran 2 665 ps/iter against 242 for the same arithmetic with no lets — 11x
    // for two bindings. With the flag on it is 705 ps, a 3.8x improvement, and
    // that shape is any loop carrying a `let`.
    //
    // MEASURED NEUTRAL ON PIPELINES, which is why the earlier reading said the
    // flag was worthless: bench/cases/fusegaps off vs on, map+filter 92/92,
    // map 82/87, filter 101/87, map+map 641/640-675, filter+filter 570/523,
    // drop+map 84/75, count 75/77, compound fold 877/782. One sample showed
    // map+map at 882 and three more put it back at 640-675, so that was an
    // outlier — the kind this log has been caught by twice before.
    boxingEliminationTypes = {long.class, double.class, boolean.class},
    enableUncachedInterpreter = true,
    enableYield = true,
    enableSerialization = true,
    enableTagInstrumentation = true,
    // #359 — store bci in frame so debug-mode inline-eval executable
    // nodes (FrameEvalNode) can call bytecodeNode.getBytecodeIndex(frame)
    // to reach the enclosing bytecode's local table. Runtime cost is
    // one extra frame slot per fn invocation (JIT specializes the write
    // away in hot loops).
    storeBytecodeIndexInFrame = true
)
/**
 * PROXY PROBE (Phase 0 finding follow-up): {@code DirectAddNode} is
 * our existing AST @Specialization-based add. Proxying it here
 * generates a BDSL operation named "DirectAdd" that reuses its
 * specialization logic (long+long, long+long overflow → double,
 * double+double, string+string, fraction+fraction, suspended
 * propagation, type-error fallback). If this works, most of Phase
 * 2/3 becomes @OperationProxy annotations rather than hand-written
 * ops — potentially weeks of work saved.
 */
@OperationProxy(value = DirectAddNode.class, name = "DirectAdd")
@OperationProxy(value = DirectSubtractNode.class, name = "DirectSubtract")
@OperationProxy(value = DirectMultiplyNode.class, name = "DirectMultiply")
@OperationProxy(value = DirectDivideNode.class, name = "DirectDivide")
@OperationProxy(value = DirectModuloNode.class, name = "DirectModulo")
@OperationProxy(value = DirectEqualNode.class, name = "DirectEqual")
@OperationProxy(value = DirectNotEqualNode.class, name = "DirectNotEqual")
@OperationProxy(value = DirectLessThanNode.class, name = "DirectLessThan")
@OperationProxy(value = DirectLessThanOrEqualNode.class, name = "DirectLessThanOrEqual")
@OperationProxy(value = DirectGreaterThanNode.class, name = "DirectGreaterThan")
@OperationProxy(value = DirectGreaterThanOrEqualNode.class, name = "DirectGreaterThanOrEqual")
@OperationProxy(value = DirectAndNode.class, name = "DirectAnd")
@OperationProxy(value = DirectOrNode.class, name = "DirectOr")
@OperationProxy(value = DirectNegateNode.class, name = "DirectNegate")
@OperationProxy(value = DirectNotNode.class, name = "DirectNot")
@OperationProxy(value = com.mezze.interpreter.nodes.seq.SeqAccessNode.class, name = "SeqGet")
@OperationProxy(value = com.mezze.datastructures.nodes.SeqSumLongScalarNode.class, name = "BuiltinSumLongSeq")
@OperationProxy(value = com.mezze.datastructures.nodes.SumRangeLongNode.class, name = "BuiltinSumRangeLong")
@ReportPolymorphism
public abstract class MezzeBytecodeRootNode extends RootNode implements BytecodeRootNode {

    /** C4: may this function's body suspend? Stamped from `FunctionIR.maySuspend` at
     *  compile; conservative (true) until then. Read through {@code SuspendFacts} by
     *  natives choosing between their fast loop and their resumable path. */
    public volatile boolean maySuspend = true;

    protected MezzeBytecodeRootNode(MezzeLanguage language, FrameDescriptor frameDescriptor) {
        super(language, frameDescriptor);
    }

    /** Check if a trampoline has any hidden dict params ({@code __dict_*}). */
    @CompilerDirectives.TruffleBoundary
    static boolean hasDictParams(TrampolineRootNode tramp) {
        String[] names = tramp.getParameterNames();
        if (names == null) return false;
        for (String name : names) {
            if (com.mezze.language.ast.MagicParams.INSTANCE.isDict(name)) return true;
        }
        return false;
    }

    /**
     * Push a compile-time long constant onto the operand stack.
     *
     * <p>Used to lower {@code LongLitIR}. The value is baked into the
     * bytecode's constant pool at build time via {@link ConstantOperand} —
     * the builder emits it as {@code b.emitLoadLongConstant(42L)}, not
     * as a child operation.
     */
    @Operation
    @ConstantOperand(type = long.class)
    public static final class LoadLongConstant {
        @Specialization
        public static long doLong(long value) {
            return value;
        }
    }

    /**
     * Push a compile-time double constant. Mirror of
     * {@link LoadLongConstant} for {@link com.mezze.language.truffleir.DoubleLitIR}.
     */
    @Operation
    @ConstantOperand(type = double.class)
    public static final class LoadDoubleConstant {
        @Specialization
        public static double doDouble(double value) {
            return value;
        }
    }

    /**
     * Push a compile-time boolean constant. Mirror for
     * {@link com.mezze.language.truffleir.BoolLitIR}.
     */
    @Operation
    @ConstantOperand(type = boolean.class)
    public static final class LoadBooleanConstant {
        @Specialization
        public static boolean doBool(boolean value) {
            return value;
        }
    }

    /**
     * Push {@code null} onto the operand stack. Truffle DSL forbids null
     * in {@code @ConstantOperand}, so this exists as a no-operand op
     * dedicated to producing null (for zero-init match-binding slots so
     * a LoadLocal after a non-matching arm reads null instead of
     * throwing FrameSlotTypeException).
     */
    @Operation
    public static final class LoadNullConstant {
        @Specialization
        public static Object doLoad() {
            return null;
        }
    }

    /**
     * Push a compile-time Object constant. Used for strings, chars, and
     * any other reference-typed literals — anything that isn't captured
     * by the boxing-elimination fast paths for long/double/boolean.
     */
    @Operation
    @ConstantOperand(type = Object.class)
    public static final class LoadObjectConstant {
        @Specialization
        public static Object doObject(Object value) {
            return value;
        }
    }

    /**
     * Read a local slot as Object, returning null if the slot is
     * uninitialized (FrameSlotKind.Illegal). Mirrors AST's
     * {@code frame.getValue(slot)} semantics: catches the
     * FrameSlotTypeException that plain {@code LoadLocal} throws when
     * the slot has not yet been written on this control-flow path.
     *
     * <p>Used by {@code MakeLambdaIR} emit for local-slot captures
     * (Phase 5): a recursive-let (`let f = {n} -> ... f {n=n-1}`)
     * captures its own slot on the RHS, but slot(f) isn't written
     * until AFTER the MakeLambda executes. The typechecker replaces
     * body-side references to `f` with fresh MakeLambdas
     * (recursiveLetLambdas in TypedASTCompiler.compileVar), so the
     * captured null is a placeholder that's never read.
     *
     * <p>Constant operand: the LocalAccessor to read.
     */
    @Operation
    @ConstantOperand(type = com.oracle.truffle.api.bytecode.LocalAccessor.class)
    public static final class LoadLocalOrNull {
        @Specialization
        public static Object doLoad(VirtualFrame frame,
                                    com.oracle.truffle.api.bytecode.LocalAccessor local,
                                    @Bind com.oracle.truffle.api.bytecode.BytecodeNode bytecodeNode) {
            try {
                return local.getObject(bytecodeNode, frame);
            } catch (com.oracle.truffle.api.frame.FrameSlotTypeException e) {
                return null;
            }
        }
    }

    /**
     * #346 Group B — inline auto-derived Inspect impl for a receiver.
     * Rewrites the desugared shape
     * {@code CallIndirect(ReadField(x, "to_dbg"|"to_str"),
     * MakeRecord{it=x})} into a single stringify op. BDSL emits this
     * via the peephole in {@code BytecodeCompiler.tryFoldInspectMethod};
     * the operand is the receiver, the boolean constant is dbgStyle
     * ("to_dbg" quotes strings + wraps chars; "to_str" is raw).
     *
     * Matches DirectInspectNode's shape so behaviour is identical to
     * the AST auto-derive.
     */
    @Operation
    @ConstantOperand(type = boolean.class)
    public static final class InlineScalarInspect {
        /**
         * `@TruffleBoundary` on `doLong` and `doDouble`: {@link Long#toString(long)}
         * and {@link Double#toString(double)} reach {@link String#String(char[], int, int)}
         * → {@code Preconditions.checkFromIndexSize} → {@code String.format} →
         * blocklisted {@link java.util.AbstractCollection#toString} chain. Under
         * native-image runtime compilation this reachability trips
         * SVM TruffleFeature's blocklist. Boundaries keep PE from following into
         * the JDK number-formatting closure. See #402.
         */
        @Specialization
        @TruffleBoundary
        public static String doLong(boolean dbgStyle, long v) { return Long.toString(v); }
        @Specialization
        @TruffleBoundary
        public static String doDouble(boolean dbgStyle, double v) { return Double.toString(v); }
        @Specialization
        public static String doBool(boolean dbgStyle, boolean v) { return v ? "True" : "False"; }
        /**
         * `@TruffleBoundary` on doChar/doString: string concat via `+` lowers
         * to StringConcatHelper.stringCoder, blocklisted under SVM runtime
         * compilation. `to_dbg` on scalars is cold — boundary is free. #402.
         */
        @Specialization(guards = "isChar(v)")
        @TruffleBoundary
        public static String doChar(boolean dbgStyle, Object v) {
            char c = (Character) v;
            return dbgStyle ? com.mezze.interpreter.nodes.builtin.effects.InspectNatives.quoteChar(c) : String.valueOf(c);
        }
        @Specialization(guards = "isString(v)")
        @TruffleBoundary
        public static String doString(boolean dbgStyle, Object v) {
            String s = (String) v;
            return dbgStyle ? com.mezze.interpreter.nodes.builtin.effects.InspectNatives.quoteStr(s) : s;
        }
        /** THE GROWING Int past 64 bits (USER 2026-12-21). */
        @Specialization
        @TruffleBoundary
        public static String doBigInt(boolean dbgStyle, java.math.BigInteger v) { return v.toString(); }

        @Fallback
        @TruffleBoundary
        @InliningCutoff
        public static String doOther(boolean dbgStyle, Object v) {
            // Compound values (records, variants, lists, maps, ...) must render
            // in Mezze surface syntax — `Err { error = "x" }`, `Some { val = 42 }`,
            // `{ a = 1, b = "hi" }` — quoting strings and spacing braces. A raw
            // `v.toString()` produced Java form (`Err({error = x})`, unquoted
            // strings), which is the wrong `to_dbg` output. Route through the
            // shared inspect formatter used by the AST path.
            return com.mezze.interpreter.nodes.builtin.effects.InspectNatives.valueToString(v);
        }

        static boolean isChar(Object o) { return o instanceof Character; }
        static boolean isString(Object o) { return o instanceof String; }
    }

    /**
     * Inline string predicate: CONTAINS(0), STARTS_WITH(1), ENDS_WITH(2).
     * Bypasses MakeRecord + NativeDispatch for str::contains / str::starts_with /
     * str::ends_with.  `@TruffleBoundary` because the JDK implementations can
     * reach blocklisted internal String helpers under SVM runtime compilation (#402).
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class InlineStringPredicate {
        /** CONTAINS = 0 */  public static final int CONTAINS    = 0;
        /** STARTS_WITH = 1 */ public static final int STARTS_WITH = 1;
        /** ENDS_WITH = 2 */  public static final int ENDS_WITH   = 2;

        @Specialization
        @TruffleBoundary
        public static boolean doStrStr(int op, String haystack, String needle) {
            return switch (op) {
                case CONTAINS    -> haystack.contains(needle);
                case STARTS_WITH -> haystack.startsWith(needle);
                case ENDS_WITH   -> haystack.endsWith(needle);
                default -> throw com.oracle.truffle.api.CompilerDirectives.shouldNotReachHere(
                        "InlineStringPredicate: unknown op " + op);
            };
        }
    }

    /**
     * Inline string size: bypasses MakeRecord + NativeDispatch for
     * str::size { s }.  No {@code @TruffleBoundary} — {@code String.length()}
     * is a trivial field access, fully PE-transparent.
     */
    @Operation
    public static final class InlineStringSize {
        @Specialization
        public static long doSize(String s) {
            return (long) s.length();
        }
    }

    /**
     * {@code map::insert} and {@code set::insert} without the generic native
     * path — the three- and two-operand members of the family that starts at
     * {@link InlineMapSize}.
     *
     * <p>Both had a scalar `NativeOp` registration and no `BytecodeCompiler`
     * special case, which is the exact position `contains_key` was in before
     * {@link InlineMapContainsKey} was worth 1.46x. `map::insert` along the
     * owner chain measures 16 091 ps and is the most-used map write, so the
     * ~2-4 ns of dispatch this removes is worth taking on it.
     *
     * <p>This does NOT touch the insert cliff. `map::insert` from a base map
     * somebody else still holds costs 5.41 µs at 4 000 keys because
     * `LongHashMapStorage.putLong` cloned both arrays when it was not the owner.
     * (That storage is gone — see LongTrieMapStorage and BUG 38 — and the cliff
     * with it; the note stands as the record of what the row measured.)
     * That is a datastructures problem — a structure that shares instead of an
     * owner token that copies on branch — and no amount of dispatch removal
     * touches it.
     */
    @Operation
    public static final class InlineMapInsert {
        @Specialization
        public static Object doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m, Object k, Object v) {
            return com.mezze.interpreter.nodes.builtin.collections.MapNatives.insert(m, k, v);
        }
    }

    /** The two-operand peer of {@link InlineMapInsert}, for {@code set::insert}. */
    @Operation
    public static final class InlineSetInsert {
        @Specialization
        public static Object doSet(com.mezze.datastructures.set.MezzeSet<?> s, Object x) {
            return com.mezze.interpreter.nodes.builtin.collections.SetNatives.insert(s, x);
        }
    }

    /**
     * {@code map::get} without the generic native path — the same removal as
     * {@link InlineMapContainsKey}, on the largest row of the map surface
     * (12.4 ns against `contains_key`'s 7.8).
     *
     * <p>`get` does strictly more than `contains_key` and the extra is not
     * dispatch: on a MISS it probes twice (`map.get` then `map.containsKey`,
     * to tell a stored null from an absent key) and on a HIT it allocates a
     * `MezzeVariant` for the `Some`. The allocation cannot go away — the
     * signature returns `Option v` — so this takes out the one layer that can.
     */
    @Operation
    public static final class InlineMapGet {
        @Specialization
        public static Object doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m, Object k) {
            return com.mezze.interpreter.nodes.builtin.collections.MapNatives.get(m, k);
        }
    }

    /**
     * {@code map::contains_key} and {@code set::contains} without the generic
     * native path — the two-operand peer of {@link InlineMapSize}.
     *
     * <p>ORDER MATTERS HERE, and getting it wrong once is why this comment
     * exists. The first attempt on these rows was to drop the
     * `@TruffleBoundary` from `MapNatives.containsKey`, on the evidence that
     * `size`/`isEmpty` carry none and are far cheaper. Interleaved, that
     * measured 7 605 ps against the baseline's 7 444 — no gain. The boundary
     * was not the cost because the GENERIC DISPATCH in front of it was, and
     * the same thing had just happened with `size`: the cached-count change
     * read as a null result until `InlineMapSize` removed the dispatch, after
     * which it was worth 3.9x. So the dispatch comes out first, and the
     * boundary is re-tested on top of this rather than before it.
     *
     * <p>THE BOUNDARY WAS RE-TESTED ON TOP, as the note above said to, AND IT
     * IS STILL NULL. Running the long-keyed trie walk directly inside compiled
     * code — guarded on the storage, so the walk is allocation-free,
     * virtual-call-free arithmetic reached on a concrete receiver — measured:
     *
     * <pre>
     *   allocsurface, 1-entry map       base    with the fast path
     *     map has                   12 077 ps       12 334     0.98x
     *     set has                   13 116          12 408     1.06x
     *     map get                   16 895          17 148     0.99x
     *   mapsurface, 1 000-key trie
     *     map::contains_key         56 356          55 869     1.01x
     *     set::contains             54 318          54 719     0.99x
     * </pre>
     *
     * two builds from identical source but for the fast path, interleaved, min
     * of three, checksums equal, young-collection counts equal to within one.
     * The change was reverted. AND READ IT AS "BELOW THIS INSTRUMENT'S NOISE"
     * RATHER THAN AS A ZERO: in the same run `str size`, a row nothing touched,
     * read 532 ps in one arm and 2 994 in the other.
     *
     * <p>WHY IT CANNOT HAVE BEEN MUCH ANYWAY. The probe barely depends on the
     * structure — `map::contains_key` is 51 ns at ONE key and 67 ns at 16 000,
     * both converged across two n — so the HAMT walk is a few ns of a row whose
     * other ~50 ns is the loop around it. A boundary wrapped around a few ns
     * cannot be worth more than a few ns.
     */
    @Operation
    public static final class InlineMapContainsKey {
        /** The map half of this was measured and NOT demonstrated — see
         *  `MezzeMap.get` for the table. The set half below was 1.33x. */
        @Specialization
        public static boolean doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m, Object k) {
            return com.mezze.interpreter.nodes.builtin.collections.MapNatives.containsKey(m, k);
        }

        // The direct probe is PE-inlined, so it must not call `hashCode`/`equals`
        // on an unknown Object: native-image's runtime-compilation analysis then
        // follows every override in the image, and the DAP tool's record types
        // reach blocklisted reflection — 59 violations, all through this site,
        // and no native `mez` at all. Int and Str keys (the hot ones) compare
        // concretely; every other key type takes the boundary.
        @Specialization(guards = "s.hasDirectProbe()")
        public static boolean doSetLong(com.mezze.datastructures.set.MezzeSet<?> s, long x) {
            return s.containsDirectLong(x);
        }

        @Specialization(guards = "s.hasDirectProbe()")
        public static boolean doSetString(com.mezze.datastructures.set.MezzeSet<?> s, String x) {
            return s.containsDirectString(x);
        }

        @Specialization
        @TruffleBoundary
        public static boolean doSet(com.mezze.datastructures.set.MezzeSet<?> s, Object x) {
            return com.mezze.interpreter.nodes.builtin.collections.SetNatives.contains(s, x);
        }
    }

    /**
     * {@code map::size} and {@code set::size} without the generic native path.
     *
     * <p>WHY. `str::size` costs 416 ps and `map::size` 4 519 — eleven times as
     * much for the same shape of work, reading a stored count out of a
     * container. Both are registered as identical scalar `NativeOp`s (one
     * OBJECT param, LONG return, pure) and NEITHER crosses a
     * `@TruffleBoundary`, so the ABI is not the difference. What `str::size`
     * has and `map::size` lacks is a dedicated PE-transparent operation that
     * `BytecodeCompiler` emits by name — {@link InlineStringSize}, directly
     * above. This is its peer.
     *
     * <p>WHAT IT IS NOT, established by measurement rather than argument. The
     * first hypothesis was that `MezzeMap.size()` delegating through the
     * ten-implementation `MapStorage` interface could not devirtualise.
     * Caching the size in a final field on `MezzeMap` was built and measured
     * INTERLEAVED against the unmodified build — two standalone jars,
     * alternated, because the machine was under load from another worktree:
     * 3 992 ps against 4 024, with the in-process controls matching at 213 and
     * 210. 0.8%, so the interface call is not the cost; that change was
     * reverted. See PERF-LOG.
     */
    @Operation
    /**
     * `polyglot::read_array` with a CACHED {@code InteropLibrary}.
     *
     * <p>AIMED AT A KNOWN-BAD ROW: reading a guest array one element at a time is
     * 5.5x reading it in bulk on the JVM host and 6.4x on JS, and
     * `perf/areas/polyglot.md` has carried that as the obvious target since the JS
     * baselines were taken. Per-element reads are also exactly where an UNCACHED
     * library hurts most — the boundary + `NativeDispatch` hop it skips is ~27 ns of
     * the ~89 ns per-crossing wrapper, paid once per ELEMENT here.
     *
     * <p>The index arrives as a `long`; the guards are the same semantics as the
     * other three (main-context, non-errored receiver only).
     */
    @ImportStatic(com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.class)
    public static final class InlineForeignReadArray {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                long index,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            try {
                return new com.mezze.interpreter.values.MezzeForeign(
                        lib.readArrayElement(f.getDelegate(), index), f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                        .readArrayFailure(f, t);
            }
        }

        // NO inner-context specialization: this message carries an argument (the member
        // name / the index), and ANY argument sent through a cross-context proxy with a
        // cached library permanently bails out partial evaluation of the whole enclosing
        // root (see InlineForeignExecute). Verified in JFR on bench/cases/polyglot_js: the
        // cached path read 205 ns against the generic path's 266 in an interop-only loop,
        // but only by leaving that loop INTERPRETED, which would do the same to any Mezze
        // work sharing it. `as_int` sends no argument and keeps its specialization.

        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, Object index) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                    .readArrayGeneric(f, index);
        }
    }

    @Operation
    /**
     * `polyglot::as_int` (`__native_polyglot_as_long`) with a CACHED
     * {@code InteropLibrary}.
     *
     * <p>WHY THIS ONE MATTERS MORE THAN IT LOOKS: the `read` row of
     * `bench/cases/polyglot_jvm` is `cls.get { name }.int {}` — TWO crossings, not
     * one. Caching only `read_member` left the second half on the old path, which is
     * why the row stayed at 8.5x the host protocol after a 1.63x gain. A coercion is
     * also the last step of nearly every chain, since a value verb yields a Foreign
     * and only the crossing back returns a `Result`.
     *
     * <p>Guards as for the other two. The numpy `.item()` retry — the only reason
     * {@code coerceScalar} has a catch at all — stays on the failure path in
     * {@code asLongFailure}, so a successful coercion never pays for it.
     */
    @ImportStatic(com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.class)
    public static final class InlineForeignAsLong {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            Object d = f.getDelegate();
            try {
                return com.mezze.interpreter.values.MezzeVariant.ok(lib.asLong(d));
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                        .asLongFailure(d, t);
            }
        }

        /**
         * The same op on an INNER-CONTEXT foreign — what js and python always hand over
         * ({@code evalRaw} tags every result). {@code inInnerContext}'s semantics exactly
         * (enter, message, re-tag a foreign result, leave in a finally) with the context
         * resolved once at specialization time and the message sent through a CACHED
         * library, so the guest call site gets an inline cache instead of an uncached
         * dispatch per call.
         */
        @Specialization(guards = {"innerFast()", "!f.isErrored()", "f.getInnerContextId() != null",
                                  "f.getInnerContextId().longValue() == cachedCid",
                                  "ctx != null"}, limit = "3")
        public static Object doCachedInner(
                com.mezze.interpreter.values.MezzeForeign f,
                @Cached("f.getInnerContextId().longValue()") long cachedCid,
                @Cached("contextFor(f.getInnerContextId())")
                        com.oracle.truffle.api.TruffleContext ctx,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib,
                @Bind Node node) {
            Object prev = ctx.enter(node);
            try {
                Object d = f.getDelegate();
                try {
                    return com.mezze.interpreter.values.MezzeVariant.ok(lib.asLong(d));
                } catch (Throwable t) {
                    return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.asLongFailure(d, t);
                }
            } finally {
                ctx.leave(node, prev);
            }
        }

        @Specialization(replaces = {"doCached", "doCachedInner"})
        public static Object doGeneric(Object f) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                    .asLongGeneric(f);
        }
    }

    @Operation
    /**
     * `polyglot::invoke_member` with a CACHED {@code InteropLibrary}.
     *
     * <p>THE WORST ROW ON THIS SURFACE: 516 ns against 20.1 for Java driving the same
     * protocol through the polyglot API — 26x, where a member read was 12x. The extra
     * is HOST OVERLOAD RE-SELECTION: `HostExecuteNode.selectOverload` /
     * `findBestCandidate` / `doOverloadedUncached` were 131 of 375 profile samples,
     * and they fire BECAUSE the call goes through an uncached library. `Math.abs` has
     * four overloads and an uncached invoke re-resolves them every call; a cached
     * library caches the choice per receiver type, member name and argument types.
     *
     * <p>Guards are the same semantics as {@code InlineForeignReadMember}: a
     * main-context, non-errored receiver only. Note the EXTRA one this operation
     * needs — an errored foreign among the ARGUMENTS short-circuits the call
     * (`a.method { args = [errored] }` yields that error rather than handing the
     * guest a dead delegate), so `firstErroredOf` runs before the invoke, exactly as
     * {@code invokeMember} does with `firstErroredArg`.
     */
    @ImportStatic(com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.class)
    public static final class InlineForeignInvokeMember {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                String name,
                Object argsVal,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            // ONE pass, ONE allocation: unwrap the foreigns and spot an errored
            // argument together. Was three allocations (two toArray()s plus the
            // unwrap copy) for a one-element argument list.
            Object marshalled = com.mezze.interpreter.nodes.builtin.polyglot
                    .PolyglotNatives.marshalArgsOrErrored(argsVal, "args");
            if (marshalled instanceof com.mezze.interpreter.values.MezzeForeign bad) {
                return bad;
            }
            try {
                Object result = lib.invokeMember(f.getDelegate(), name,
                        (Object[]) marshalled);
                return new com.mezze.interpreter.values.MezzeForeign(
                        result, f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                        .invokeFailure(f, t);
            }
        }

        // NO inner-context specialization here, deliberately. A js or python receiver is a
        // Truffle cross-context proxy (`OtherContextGuestObject`), and sending it a message
        // WITH ARGUMENTS cannot be partially evaluated in Truffle 25: the proxy's
        // `migrateArg`/`migrateArgs` recurse on "is this argument an Object[]?" through a
        // loop PE does not unroll, so Graal inlines them 495 times, reports "Too deep
        // inlining", and marks the WHOLE calling root permanently uncompilable — every
        // other instruction in that loop then runs in the interpreter for the life of the
        // process. Profiling the argument count and exact classes (`castExact`) does not
        // help, nor does making the array opaque; both were built and measured. So a
        // tagged receiver takes doGeneric, whose message sits behind a boundary and leaves
        // the root compilable. Only `as_int`, which sends NO argument at all, gets the
        // specialization; read_member and read_array carry one and bail the same way.

        /** Errored receiver, inner-context receiver, or a non-String member name. */
        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, Object name, Object argsVal) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                    .invokeMemberGeneric(f, name, argsVal);
        }
    }

    /**
     * polyglot::execute, inlined — the verb on both of python's hot paths (`attr` and
     * `method` each run a guest helper through it). One-pass argument marshalling and a
     * CACHED library on both the main-context and the inner-context path.
     */
    @Operation
    @ImportStatic(com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.class)
    public static final class InlineForeignExecute {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                Object argsVal,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            Object marshalled = com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.marshalArgsOrErrored(argsVal, "args");
            if (marshalled instanceof com.mezze.interpreter.values.MezzeForeign bad) {
                return bad;
            }
            try {
                return new com.mezze.interpreter.values.MezzeForeign(
                        lib.execute(f.getDelegate(), (Object[]) marshalled), f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeFailure(f, t);
            }
        }

        // NO inner-context specialization here, deliberately. A js or python receiver is a
        // Truffle cross-context proxy (`OtherContextGuestObject`), and sending it a message
        // WITH ARGUMENTS cannot be partially evaluated in Truffle 25: the proxy's
        // `migrateArg`/`migrateArgs` recurse on "is this argument an Object[]?" through a
        // loop PE does not unroll, so Graal inlines them 495 times, reports "Too deep
        // inlining", and marks the WHOLE calling root permanently uncompilable — every
        // other instruction in that loop then runs in the interpreter for the life of the
        // process. Profiling the argument count and exact classes (`castExact`) does not
        // help, nor does making the array opaque; both were built and measured. So a
        // tagged receiver takes doGeneric, whose message sits behind a boundary and leaves
        // the root compilable. Only `as_int`, which sends NO argument at all, gets the
        // specialization; read_member and read_array carry one and bail the same way.


        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, Object argsVal) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeGeneric(f, argsVal);
        }
    }

    /**
     * `polyglot::execute` when the arguments are written as a LITERAL list —
     * `execute { on = f, args = [a, b] }` — which is how a provider calls its helpers.
     *
     * <p>{@link InlineForeignExecute} takes the arguments as one value, so the literal
     * was first BUILT as a Mezze sequence (the wrapper, its storage and an array) and
     * then copied into the `Object[]` the guest call needs. MEASURED 2026-12-18 on the
     * steady-state pass of `bench/cases/polyglot_python` row 3: `MezzeSeq.<init>` 14%
     * of a 30 ns attribute read, with the sequence's storage the largest allocation of
     * the pass. Here the elements arrive as the operation's own variadic operands —
     * one array, which is the array the guest is called with.
     *
     * <p>Same contract as the sequence form, element for element
     * ({@code PolyglotNatives.marshalArgsOrErrored}): a foreign is passed as its
     * delegate, anything else as itself, and the FIRST errored foreign short-circuits
     * the call and is the result. Same restriction too: only an untagged receiver gets
     * the cached library — see the note in {@link InlineForeignExecute} on why a
     * message with arguments to an inner-context proxy must stay behind a boundary.
     */
    @Operation
    public static final class InlineForeignExecuteArgs {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                @Variadic Object[] args,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            com.mezze.interpreter.values.MezzeForeign bad = null;
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof com.mezze.interpreter.values.MezzeForeign a) {
                    if (a.isErrored() && bad == null) bad = a;
                    args[i] = a.getDelegate();
                }
            }
            if (bad != null) return bad;
            try {
                return new com.mezze.interpreter.values.MezzeForeign(
                        lib.execute(f.getDelegate(), args), f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeFailure(f, t);
            }
        }

        /** Everything else: hand the elements to the general path as the array form it
         *  already accepts (a boundary — it reaches the inner-context table). */
        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, @Variadic Object[] args) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeGeneric(f, args);
        }
    }

    /**
     * {@link InlineForeignExecuteArgs} for a literal PREFIX joined to a sequence —
     * `execute { on = f, args = seq::concat { xs = [o, name], ys = rest } }`, a fixed
     * prefix followed by the caller's own arguments. It is how a provider forwards a
     * method call (`mezze-python`'s `method`; a seq literal cannot end in a spread),
     * and it was the one python row left above the host after the plain literal form:
     * 59 ns against 28, because the list was concatenated into a new sequence and
     * then copied.
     *
     * <p>The prefix arrives as the variadic operands and the spread as one sequence;
     * the array the guest is called with is built once, here. Same marshalling and
     * the same first-errored-foreign rule as the other forms, applied across prefix
     * then spread, in order.
     */
    @Operation
    public static final class InlineForeignExecuteSpread {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                MezzeSeq<?> rest,
                @Variadic Object[] prefix,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            int n = rest.size();
            Object[] args = new Object[prefix.length + n];
            com.mezze.interpreter.values.MezzeForeign bad = null;
            for (int i = 0; i < args.length; i++) {
                Object x = i < prefix.length ? prefix[i] : rest.get(i - prefix.length);
                if (x instanceof com.mezze.interpreter.values.MezzeForeign a) {
                    if (a.isErrored() && bad == null) bad = a;
                    x = a.getDelegate();
                }
                args[i] = x;
            }
            if (bad != null) return bad;
            try {
                return new com.mezze.interpreter.values.MezzeForeign(
                        lib.execute(f.getDelegate(), args), f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeFailure(f, t);
            }
        }

        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, Object rest, @Variadic Object[] prefix) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.executeGenericSpread(f, prefix, rest);
        }
    }

    /**
     * polyglot::check, inlined. `check` sends the guest NO message — it reads our own
     * MezzeForeign's errored flag and returns ok(empty) — yet it measured ~146 ns a
     * call, which is the WRAPPER and not the work. That matters out of proportion to
     * `check` itself: the same per-verb tax is 89 of the JVM's 119 ns member read (75%),
     * and two crossings of it are ~220 ns of a python attribute read. So `check` is the
     * cheapest instrument for deciding whether inlining removes that tax, before the same
     * is done to `execute`, which IS on python's hot path.
     *
     * <p>No library and no caching, because there is no message to send: this exists only
     * to skip the string-keyed HANDLERS lookup and the argument-record rebuild. `check` is
     * also registered as a PURE op now (NativeDispatch), so it no longer enters the guest
     * context it never talks to — a measured ~38 ns.
     */
    @Operation
    public static final class InlineForeignCheck {
        @Specialization(guards = "!f.isErrored()")
        public static Object doOk(com.mezze.interpreter.values.MezzeForeign f) {
            return com.mezze.interpreter.values.MezzeVariant.ok(
                    com.mezze.interpreter.values.MezzeRecord.empty());
        }

        @Specialization(guards = "f.isErrored()")
        public static Object doErrored(com.mezze.interpreter.values.MezzeForeign f) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.carriedErr(f);
        }

        /** A non-foreign receiver, which `asForeign` auto-wraps. */
        @Specialization(replaces = {"doOk", "doErrored"})
        public static Object doGeneric(Object f) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.checkGeneric(f);
        }
    }

    /**
     * `polyglot::box_str` inline: a Mezze Str wrapped as a foreign value.
     *
     * <p>It sends the guest NO message — the native is `new MezzeForeign(str, lang)` —
     * yet it was registered as a value op, so every call crossed a boundary, built an
     * argument record, read two fields by name and went through the inner-context
     * bracket to find out there was no context to enter. A provider boxes on its hot
     * path: `mezze-python`'s `attr` boxes the attribute NAME on every read. MEASURED
     * 2026-12-18, `bench/cases/polyglot_python`: row 6 (name boxed per call) minus
     * row 5 (boxed once) = 26 ns of an 80 ns read.
     *
     * <p>A fresh foreign per call, exactly as before: nothing is cached, so the guest
     * object's identity is what it was (the bench's comments warn that a boxed-string
     * CACHE would change python `is`; this is not one).
     */
    @Operation
    public static final class InlineForeignBoxStr {
        @Specialization
        public static Object doStr(String val, String lang) {
            return new com.mezze.interpreter.values.MezzeForeign(val, lang);
        }

        private static final String[] BOX_FIELDS = { "val", "lang" };

        /** Anything else takes the native as registered, for its own type error. */
        @Specialization(replaces = "doStr")
        @TruffleBoundary
        public static Object doGeneric(Object val, Object lang) {
            MezzeRecord r = MezzeRecord.fromFields(BOX_FIELDS, new Object[] { val, lang });
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.fromStr(
                r, com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.getString(r, "lang"));
        }
    }

    /**
     * `polyglot::eval_helper` with the helper remembered AT THE CALL SITE.
     *
     * <p>A provider's verb asks for its guest-side helper on every call —
     * `mezze-python`'s `attr` is `execute { on = eval_helper { ctx = it, source =
     * "lambda o, n: getattr(o, n)" }, … }` — and `PolyglotNatives.evalHelper` answers
     * from a table keyed by the SOURCE STRING: a boundary, an argument record, two
     * fields read by name, the per-context state and a `ConcurrentHashMap.get`.
     * MEASURED 2026-12-18 on `bench/cases/polyglot_python`: a read with the helper
     * hoisted out of the loop and the name still boxed per call is 75 ns; the same
     * read asking for the helper each time was ~100 ns more before the handler
     * install was taken out of it, and ~40 ns of that was this lookup.
     *
     * <p>The source is a literal, so a call site only ever asks for ONE helper per
     * guest context. This remembers it for the SHARED-context case (a language whose
     * provider declared `shared_context`, e.g. python): there the helper is one object
     * for the whole Mezze context. Three things are checked, each because being wrong
     * about it hands a guest object to the wrong place:
     * <ul>
     *   <li>the SAME source object — a site whose source is computed never matches;</li>
     *   <li>the SAME Mezze context — bytecode nodes can be shared between contexts in
     *       one engine, and a helper belongs to the context that made it. Held weakly,
     *       so a closed context is not kept alive by a call site;</li>
     *   <li>an untagged, unerrored receiver of the SAME language — an inner-context
     *       receiver has its own helper table and takes the general path.</li>
     * </ul>
     * Everything else, including the first call, goes to {@code evalHelper} unchanged,
     * so what a helper IS and when it is created are still decided in one place.
     */
    @Operation
    public static final class InlineForeignEvalHelper {
        @Specialization(guards = {
            "source == cachedSource",
            "cachedHelper != null",
            "ambient(handle, cachedLang)",
            "sameContext(node, cachedCtx)"
        }, limit = "2", excludeForUncached = true)
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign handle, String source,
                @Bind Node node,
                @Cached("source") String cachedSource,
                @Cached("handle.getSourceLanguage()") String cachedLang,
                @Cached("contextRef(node)") java.lang.ref.WeakReference<com.mezze.interpreter.runtime.MezzeContext> cachedCtx,
                @Cached("ambientHelperOrNull(handle, source, node)") com.mezze.interpreter.values.MezzeForeign cachedHelper) {
            return cachedHelper;
        }

        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object handle, Object source, @Bind Node node) {
            return evalHelperGeneric(handle, source, node);
        }

        static boolean ambient(com.mezze.interpreter.values.MezzeForeign handle, String lang) {
            return !handle.isErrored()
                && handle.getInnerContextId() == null
                && !(handle.getDelegate() instanceof Long)
                && lang.equals(handle.getSourceLanguage());
        }

        static boolean sameContext(Node node, java.lang.ref.WeakReference<com.mezze.interpreter.runtime.MezzeContext> ref) {
            return ref.get() == com.mezze.interpreter.runtime.MezzeContext.get(node);
        }

        static java.lang.ref.WeakReference<com.mezze.interpreter.runtime.MezzeContext> contextRef(Node node) {
            return new java.lang.ref.WeakReference<>(com.mezze.interpreter.runtime.MezzeContext.get(node));
        }

        /** The helper, when this receiver is one whose helper is the ambient context's;
         *  null sends the site to the general path for good. */
        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeForeign ambientHelperOrNull(
                com.mezze.interpreter.values.MezzeForeign handle, String source, Node node) {
            if (handle.isErrored() || handle.getInnerContextId() != null || handle.getDelegate() instanceof Long) return null;
            if (!com.mezze.interpreter.runtime.MezzePolyglotSupport.isSharedContext(handle.getSourceLanguage())) return null;
            Object made = evalHelperGeneric(handle, source, node);
            return made instanceof com.mezze.interpreter.values.MezzeForeign f && !f.isErrored() ? f : null;
        }

        private static final String[] HELPER_FIELDS = { "val", "source" };

        @TruffleBoundary
        static Object evalHelperGeneric(Object handle, Object source, Node node) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.evalHelper(
                MezzeRecord.fromFields(HELPER_FIELDS, new Object[] { handle, source }), node);
        }
    }


    @Operation
    /**
     * `polyglot::read_member` with a CACHED {@code InteropLibrary}.
     *
     * <p>WHY: `PolyglotNatives` does every interop message through
     * {@code InteropLibrary.getUncached} behind a {@code @TruffleBoundary}, and its
     * own header has named the fix as a follow-up since it was written: "Hot
     * dispatch on Foreign values (member reads inside a tight loop) would want a
     * cached InteropLibrary specialization node". Measured 2026-12-16: a member read
     * costs Mezze 174 ns against 14.4 ns for Java driving the SAME Truffle protocol
     * through the polyglot API — 12.1x — and the uncached dispatch is the largest
     * block in the profile (138 of 375 samples across
     * {@code LibraryFactory.getUncached}/{@code dispatch}).
     *
     * <p>THREE OTHER CANDIDATES WERE PRICED AND DROPPED, so this is not a guess:
     * the per-crossing handler install bought 4% under its own ceiling probe
     * ({@code MEZZE_SKIP_HANDLER_INVALIDATE=1}) despite 79 samples; host overload
     * re-selection is the SAME root cause, since an uncached library cannot cache
     * the overload choice either; and `canBypass=false` from a lazy-stub callee is
     * real but worth under 1 ns of a 160 ns gap.
     *
     * <p>THE GUARDS ARE THE SEMANTICS, not an optimisation. An errored foreign
     * short-circuits every value verb, and a foreign tagged with an inner-context id
     * must be messaged with that context ENTERED — `PolyglotNatives.inInnerContext`
     * brackets it and re-tags the result. Only a main-context, non-errored foreign
     * takes the zero-overhead path, which is what this specialization is; everything
     * else falls through to {@code readMemberOn}, which keeps the old behaviour.
     */
    @ImportStatic(com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives.class)
    public static final class InlineForeignReadMember {
        @Specialization(guards = {"!f.isErrored()", "f.getInnerContextId() == null"}, limit = "3")
        public static Object doCached(
                com.mezze.interpreter.values.MezzeForeign f,
                String name,
                @CachedLibrary("f.getDelegate()") InteropLibrary lib) {
            Object recv = f.getDelegate();
            try {
                return new com.mezze.interpreter.values.MezzeForeign(
                        lib.readMember(recv, name), f.getSourceLanguage());
            } catch (Throwable t) {
                return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                        .readMemberFailure(f, recv, name, t);
            }
        }

        // NO inner-context specialization: this message carries an argument (the member
        // name / the index), and ANY argument sent through a cross-context proxy with a
        // cached library permanently bails out partial evaluation of the whole enclosing
        // root (see InlineForeignExecute). Verified in JFR on bench/cases/polyglot_js: the
        // cached path read 205 ns against the generic path's 266 in an interop-only loop,
        // but only by leaving that loop INTERPRETED, which would do the same to any Mezze
        // work sharing it. `as_int` sends no argument and keeps its specialization.

        /** Errored receiver, inner-context receiver, or a non-String member name. */
        @Specialization(replaces = "doCached")
        public static Object doGeneric(Object f, Object name) {
            return com.mezze.interpreter.nodes.builtin.polyglot.PolyglotNatives
                    .readMemberGeneric(f, name);
        }
    }

    @Operation
    public static final class InlineMapSize {
        @Specialization
        public static long doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m) {
            return (long) m.size();
        }

        @Specialization
        public static long doSet(com.mezze.datastructures.set.MezzeSet<?> s) {
            return (long) s.size();
        }

        // The ORDERED containers and Deque, for the same reason and off the
        // same measurement. `bench/cases/dsmore` put `sorted_map::size` at
        // 8 934 ps and `deque::size` at 8 960 against the hash `map::size`'s
        // 429 — 20.8x for an operation that returns a field — because these
        // natives are registered in NativeDispatch's record-ABI HANDLERS map
        // and reached by a STRING-KEYED HashMap lookup per call. No comparator
        // is involved anywhere here: `size` and `is_empty` are the only
        // ordered operations with no `with Ord`, which is what makes them the
        // control that isolated this cost from the comparator's.
        @Specialization
        public static long doSortedMap(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m) {
            return (long) m.size();
        }

        @Specialization
        public static long doSortedSet(com.mezze.datastructures.sorted.MezzeSortedSet<?> s) {
            return (long) s.size();
        }

        @Specialization
        public static long doDeque(com.mezze.datastructures.deque.MezzeDeque<?> d) {
            return (long) d.size();
        }

        // Seq, List and Bytes, which had no dedicated operation at all — and
        // the name of this class is now the only thing map-specific about it.
        //
        // DECLARING THEM WAS HALF THE GAP. `bench/cases/allocsurface` at
        // n=2e7, one kernel per process, binary built by the DEV launcher:
        //
        //   row              undeclared   declared   + this operation
        //     seq::size         8 522 ps      4 107
        //     bytes::size       8 893         3 990
        //     map::size (ref)                            613
        //
        // The declaration removes the per-call `MezzeRecord`; this removes the
        // generic native dispatch in front of it, which is what `map::size`
        // has had since `InlineMapSize` was added and these did not.
        //
        // The `Object[]` case is not optional: a seq is EITHER a `MezzeSeq` OR
        // a bare `Object[]` that was never wrapped, and accepting only the
        // canonical class is a change of semantics rather than an
        // optimisation — it cost 39 interpreter tests once already. See
        // `InlineSeqGetRaw`.
        @Specialization
        public static long doSeq(com.mezze.datastructures.seq.MezzeSeq<?> xs) {
            return (long) xs.size();
        }

        @Specialization
        public static long doObjectArray(Object[] xs) {
            return (long) xs.length;
        }

        @Specialization
        public static long doList(com.mezze.datastructures.list.MezzeList<?> xs) {
            return (long) xs.size();
        }

        @Specialization
        public static long doBytes(
                com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes b) {
            return (long) b.length();
        }

        // THE BUFFER, which was the hole left after seq/list/bytes closed
        // theirs. MEASURED at 7 035 ps for a field read against this
        // operation's 415-416 for the same read on a map and on bytes
        // (`buffersurface:1` vs `mapsurface:5` and `bytesurface:1`,
        // 2026-12-10, n=2.3e7/5e8) — 17x, for the reason this class already
        // records twice: __native_buffer_size is reached through
        // NativeDispatch's record-ABI HANDLERS map by a string-keyed lookup
        // per call, behind a @TruffleBoundary, and builds a MezzeRecord for
        // its one argument on the way.
        //
        // IT IS THE FIRST MUTABLE CONTAINER HERE and that is fine, but it is
        // worth saying why: `position` is a plain field, where every other
        // specialization above reads an immutable size. Every write to it goes
        // through a @TruffleBoundary native (`bufferWriteByte` and friends),
        // and a boundary call is opaque to the compiler, so a read after one
        // cannot be hoisted above it. Nothing can change `position` WITHOUT a
        // boundary, which is what makes an inline read of it safe.
        @Specialization
        public static long doBuffer(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b) {
            return (long) b.getPosition();
        }

        // THE NONEMPTY LIST, the fifth container and the last one found on the
        // record-ABI route. `MezzeNonEmptyList.size()` is `elements.length` —
        // O(1), an array length read — and it measured 11 827 ps against this
        // operation's 415 for the same read on a map (`nelsort`, 2026-11-13).
        // 28x, for the same reason the other four paid it.
        //
        // NO FUSION RISK, checked rather than assumed: the hazard this class's
        // sibling test documents is DECLARING a size native in
        // NativeSignatures, which makes ChainCanonicalizer refuse a chain that
        // mentions it — `seq::map` + `size` is 1503x on that path.
        // `__native_nel_size` is not declared, and the only `__native_nel`
        // references in the fuser are a prefix constant and a comment about
        // `__native_nel_to_seq`.
        @Specialization
        public static long doNonEmptyList(
                com.mezze.interpreter.nodes.builtin.collections
                        .NonEmptyListNatives.MezzeNonEmptyList xs) {
            return (long) xs.size();
        }
    }

    /**
     * The indexed probes the guest-side ordered binary search drives.
     *
     * <p>These are not an optimisation on top of that search, they are part of
     * it. The search makes ~log2(n) probes per lookup — ten on a 1 000-key map
     * — and a probe left on the record-ABI HANDLERS path costs ~9 ns, which
     * would come to more than the 300 ns of guest callbacks the whole exercise
     * is removing.
     */
    @Operation
    public static final class InlineSortedKeyAt {
        @Specialization
        public static Object doLong(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m, long i) {
            return m.keyAt((int) i);
        }

        @Specialization
        public static Object doBoxed(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m, Object i) {
            return m.keyAt((int) (long) (Long) i);
        }
    }

    /** The Set peer of {@link InlineSortedKeyAt}, for the same reason. */
    @Operation
    public static final class InlineSortedElementAt {
        @Specialization
        public static Object doLong(com.mezze.datastructures.sorted.MezzeSortedSet<?> s, long i) {
            return s.elementAt((int) i);
        }

        @Specialization
        public static Object doBoxed(com.mezze.datastructures.sorted.MezzeSortedSet<?> s, Object i) {
            return s.elementAt((int) (long) (Long) i);
        }
    }

    /** The value peer of {@link InlineSortedKeyAt}. */
    @Operation
    public static final class InlineSortedValueAt {
        @Specialization
        public static Object doLong(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m, long i) {
            return m.valueAt((int) i);
        }

        @Specialization
        public static Object doBoxed(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m, Object i) {
            return m.valueAt((int) (long) (Long) i);
        }
    }

    /**
     * {@code deque::first} off the string-keyed HANDLERS path.
     *
     * <p>Measured at 12 276 ps in `bench/cases/dsmore` — more than `size`
     * because it also allocates a {@code MezzeVariant} for the {@code Some},
     * which cannot go away while the signature returns {@code Option a}.
     */
    @Operation
    public static final class InlineDequeFirst {
        @Specialization
        public static Object doDeque(com.mezze.datastructures.deque.MezzeDeque<?> d) {
            return com.mezze.interpreter.nodes.builtin.collections.DequeNatives.first(d);
        }
    }

    /**
     * Inline unary string operations: TRIM(0), TO_UPPER(1), TO_LOWER(2),
     * REVERSE(3), TRIM_START(4), TRIM_END(5).
     * Bypasses MakeRecord + NativeDispatch for single-arg string natives.
     * {@code @TruffleBoundary} because JDK string transformations can reach
     * blocklisted internals under SVM runtime compilation (#402).
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class InlineStringUnary {
        /** TRIM = 0 */       public static final int TRIM       = 0;
        /** TO_UPPER = 1 */   public static final int TO_UPPER   = 1;
        /** TO_LOWER = 2 */   public static final int TO_LOWER   = 2;
        /** REVERSE = 3 */    public static final int REVERSE    = 3;
        /** TRIM_START = 4 */ public static final int TRIM_START = 4;
        /** TRIM_END = 5 */   public static final int TRIM_END   = 5;

        @Specialization
        @TruffleBoundary
        public static String doOp(int op, String s) {
            return switch (op) {
                case TRIM       -> s.trim();
                // Locale.ROOT, not the default locale. `str::to_upper` is a
                // LANGUAGE PRIMITIVE and must return the same string on every
                // host; the no-arg overload does not. Demonstrated on a
                // Turkish locale: "i".toUpperCase() is U+0130 "İ" there and
                // U+0049 "I" everywhere else, so the same program produced
                // different output depending on the machine it ran on.
                // Both DELEGATE, because this operation and NativeDispatch's
                // handler are two routes to the same primitive and the
                // Locale.ROOT rule above is BUG 37's invariant: it must not be
                // possible to fix it on one route and not the other. It is also
                // where any future fast path goes, for the same reason — one on
                // this route only would appear and disappear with how the call
                // happened to be compiled. See PrimitiveNatives for the two
                // attempts at such a path and why both were reverted.
                case TO_UPPER   -> PrimitiveNatives.stringToUpperCase(s);
                case TO_LOWER   -> PrimitiveNatives.stringToLowerCase(s);
                case REVERSE    -> new StringBuilder(s).reverse().toString();
                case TRIM_START -> s.stripLeading();
                case TRIM_END   -> s.stripTrailing();
                default -> throw CompilerDirectives.shouldNotReachHere(
                        "InlineStringUnary: unknown op " + op);
            };
        }
    }

    /**
     * #394 — type-driven Inspect. Emitted for {@code x.to_dbg {}} /
     * {@code x.to_str {}} from {@link com.mezze.language.truffleir.InspectIR},
     * carrying the receiver's static shape as a constant {@code PrintType}. The
     * printer walks (value, printType) in lockstep, which is the only way to
     * render Nat vs Int, Frac, Newtype (erased), and single-char Str-as-Char —
     * shapes indistinguishable from the runtime value alone.
     *
     * Constant operands: [printType, dbgStyle]. Cold path (a `to_dbg` call is
     * never hot), so a single @TruffleBoundary through the shared renderer is
     * free and keeps PE off the JDK string-formatting blocklist chain (#402).
     */
    @Operation
    @ConstantOperand(type = Object.class)
    @ConstantOperand(type = boolean.class)
    public static final class TypedInspect {
        @Specialization
        @TruffleBoundary
        public static String doInspect(Object printType, boolean dbgStyle, Object v) {
            return com.mezze.interpreter.nodes.builtin.effects.InspectNatives.render(
                v, (com.mezze.language.truffleir.PrintType) printType, dbgStyle);
        }
    }

    /**
     * Read a global definition by content hash from the current
     * {@code MezzeContext}. Auto-evaluates zero-param zero-capture
     * "value thunks" (constants like {@code math::pi}, top-level
     * {@code let x = ...}). Mirrors the AST's
     * {@link com.mezze.interpreter.nodes.ReadGlobalByHashNode}.
     *
     * <p>Used for {@link com.mezze.language.truffleir.ReadGlobalByHashIR}.
     * The hash is baked at emit time as a ConstantOperand; the receive
     * side delegates to a cached ReadGlobalByHashNode child so any
     * IndirectCallNode / suspended-force logic lives in exactly one
     * place.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class ReadGlobalByHash {
        @Specialization
        public static Object doRead(
                Hash hash,
                @Cached(value = "createReader(hash)", allowUncached = true) ReadGlobalByHashNode reader) {
            // The AST node's execute(frame) is frame-agnostic — it looks
            // up its parent Node context, not the frame. Passing null is
            // safe.
            return reader.execute(null);
        }

        /** `@TruffleBoundary` — Node.<init> is neverPartOfCompilation. #402. */
        @TruffleBoundary
        static ReadGlobalByHashNode createReader(Hash hash) {
            return new ReadGlobalByHashNode(hash);
        }
    }

    /**
     * Read a function from the global registry WITHOUT auto-evaluating
     * thunks. Mirrors {@link com.mezze.interpreter.nodes.ReadGlobalFnByHashNode};
     * used for dictionary-passing paths (ability op function injection)
     * where the raw MezzeFunction is required.
     *
     * <p>Used for {@link com.mezze.language.truffleir.ReadGlobalFnByHashIR}.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class ReadGlobalFnByHash {
        @Specialization
        public static Object doRead(
                Hash hash,
                @Cached(value = "createReader(hash)", allowUncached = true) ReadGlobalFnByHashNode reader) {
            return reader.execute(null);
        }

        /** `@TruffleBoundary` — Node.<init> is neverPartOfCompilation. #402. */
        @TruffleBoundary
        static ReadGlobalFnByHashNode createReader(Hash hash) {
            return new ReadGlobalFnByHashNode(hash);
        }
    }

    /**
     * Call a target by content hash with a single record arg, handling
     * partial application. Mirrors the AST's
     * {@link com.mezze.interpreter.nodes.function.MonomorphicCallNode}:
     * when the argument record lacks parameters, returns a partially-
     * applied {@link com.mezze.interpreter.values.MezzeFunction};
     * otherwise completes any prior partial args and calls the target.
     *
     * <p>Used for {@link com.mezze.language.truffleir.PartialApplyDirectIR}.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class MonomorphicCall {
        @Specialization
        public static Object doCall(
                Hash hash,
                Object arg,
                @Cached(value = "createCall(hash)", allowUncached = true)
                    com.mezze.interpreter.nodes.function.MonomorphicCallNode callNode) {
            return callNode.executeWith(arg);
        }

        /** `@TruffleBoundary` — Node.<init> is neverPartOfCompilation-tagged;
         *  Uncached BDSL path must not reach it from a PE root. #402. */
        @TruffleBoundary
        static com.mezze.interpreter.nodes.function.MonomorphicCallNode createCall(Hash hash) {
            return com.mezze.interpreter.nodes.function.MonomorphicCallNode.create(
                    hash, hash.getHex(),
                    new com.mezze.interpreter.nodes.literal.UnitLiteralNode());
        }
    }

    /**
     * Register a value in the current {@link com.mezze.interpreter.runtime.MezzeContext}
     * globals (by content hash) AND in the test-inspection map (by name),
     * then return the value unchanged so the surrounding StoreLocal can
     * still fill the frame slot.
     *
     * <p>Emitted by {@link BytecodeCompiler#compileEntryFn} as a wrapper
     * around the value of each top-level {@code StmtIR.Let} — mirrors what
     * the AST {@code WriteLocalWithContextNode} did. Only used for the
     * immediate top-level {@code BlockIR} of {@code __entry__}; nested
     * blocks inside handlers, lambdas, etc. still write frame slots only.
     *
     * <p>Note: the surrounding StoreLocal consumes the value we return —
     * this op is transparent from the stack's perspective (1 in, 1 out).
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    @ConstantOperand(type = String.class)
    public static final class RegisterGlobal {
        @TruffleBoundary
        @Specialization
        public static Object doRegister(Hash contentHash, String name, Object value, @Bind Node node) {
            // Match WriteLocalWithContextNode.registerGlobal semantics: null
            // values legitimately arrive from lazy-effect edge cases
            // (suspended value resolving to no result). Skip both maps then.
            if (value == null) return null;
            com.mezze.interpreter.runtime.MezzeContext ctx =
                com.mezze.interpreter.runtime.MezzeContext.get(node);
            if (contentHash != null) {
                ctx.defineGlobal(contentHash, value);
            }
            ctx.recordTestInspectionVar(name, value);
            return value;
        }
    }

    /**
     * Pop two longs, push their overflow-checked sum.
     *
     * <p>NOT the production path, and the javadoc here was wrong about that in two
     * ways worth recording. It claimed to match "{@code DirectAddNode.mulLongs}" — a
     * method that does not exist in that class, the name belonging to
     * {@code DirectMultiplyNode} — and claimed overflow threw, when
     * {@code DirectAddNode} at the time silently WIDENED to a double. `a + b` is
     * lowered through the {@code DirectAdd} operation proxy; {@code beginAddLong}
     * appears only in {@code interpreter/src/test}.
     *
     * <p>It now raises the same guest-level overflow error the inline node and the
     * primitive natives do. A raw {@code ArithmeticException} is a HOST error:
     * Truffle does not classify it as a guest failure, so it surfaces to a user as
     * an internal error with a JVM stack trace and the debugger's exception
     * breakpoint never fires. Kept consistent even while unused, because the
     * invariant {@code PrimitiveNatives.intDivide} states is that every route to the
     * same operation fails the same way — and a route that is dead today is a trap
     * for whoever revives it.
     */
    @Operation
    public static final class AddLong {
        /**
         * @ForceQuickening: opts this specialization into BDSL's
         * quickening mechanism — the interpreter speculatively rewrites
         * to a long-only bytecode after warmup, avoiding boxing +
         * type-check overhead. Combined with
         * {@code boxingEliminationTypes = long.class}, primitive-long
         * arith chains stay unboxed end-to-end.
         */
        @Specialization
        @ForceQuickening
        public static long doLong(long left, long right) {
            try {
                return Math.addExact(left, right);
            } catch (ArithmeticException overflow) {
                throw com.mezze.interpreter.values.MezzeGuestException
                    .arithmeticOverflow("Addition", left, right);
            }
        }
    }

    /**
     * Direct-call a fixed CallTarget with any number of positional
     * arguments, push the result on the operand stack.
     *
     * <p>Used to lower {@code CallDirectIR} for the general case: any
     * arity, scalar-ABI, non-tail-call. Callee's {@link CallTarget} is
     * baked as a constant operand; the args come from the stack via
     * {@link Variadic}, which BDSL packs into an {@code Object[]} that
     * we forward straight to {@link DirectCallNode#call(Object...)}.
     *
     * <p>Phase 2 opened this up from the previous 2-arg hardcode. The
     * cached path still gets Truffle inlining/splitting once warm.
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    public static final class CallDirectN {
        /**
         * Cached path (steady-state): a {@link DirectCallNode} tied to
         * the compile-time CallTarget. Enables Truffle inlining +
         * splitting once the interpreter warms up. forceInlining lets PE
         * see through the call to the callee's bytecodes, enabling
         * boxing elimination via escape analysis.
         */
        @Specialization(guards = "callNode.getCallTarget() == target")
        public static Object doCached(
                CallTarget target,
                @Variadic Object[] args,
                @Cached("createForceInlined(target)") DirectCallNode callNode) {
            return callNode.call(args);
        }

        /**
         * Uncached path — the {@code enableUncachedInterpreter=true}
         * flag requires every specialization to have an uncached
         * alternative. Falls through to a shared IndirectCallNode.
         */
        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                CallTarget target,
                @Variadic Object[] args,
                @Cached IndirectCallNode indirectCallNode) {
            return indirectCallNode.call(target, args);
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }
    }

    /**
     * Resolve a CallTarget through a trampoline wrapper when safe.
     *
     * <p>When the target wraps a {@link TrampolineRootNode} whose inner
     * body has NO tail-calls, the trampoline is a pure ABI shim — its
     * {@code execute()} just runs normalizeArgs (a no-op for scalar ABI)
     * and then calls the inner via directInnerCall. Scalar-ABI callers
     * (CallDirect1/2/3) pass flat args that skip normalizeArgs, so the
     * trampoline hop costs one extra frame allocation + DirectCallNode
     * dispatch for nothing.
     *
     * <p>This helper unwraps the trampoline at {@code @Cached}
     * specialization time (first execution), when the inner target is
     * guaranteed to be wired. This fixes the self-recursive case where
     * the emit-time bypass in BytecodeCompiler fails because
     * {@code tramp.getInnerTarget()} is null during BDSL construction
     * (two-phase construction for self-referencing functions).
     *
     * <p>NOT safe for tail-call functions (the trampoline's LoopNode
     * must catch TailCallException) or when the inner isn't wired yet
     * (shouldn't happen at execution time, but guarded defensively).
     */
    /**
     * Resolve a CallTarget through a trampoline wrapper when safe.
     *
     * <p>When the target wraps a {@link TrampolineRootNode} whose inner
     * body has NO tail-calls, the trampoline is a pure ABI shim — its
     * {@code execute()} just runs normalizeArgs (a no-op for scalar ABI)
     * and then calls the inner via directInnerCall. Scalar-ABI callers
     * (CallDirect1/2/3 with {@code canBypass=true}) pass flat args that
     * skip normalizeArgs, so the trampoline hop costs one extra frame
     * allocation + DirectCallNode dispatch for nothing.
     *
     * <p>This helper unwraps the trampoline at {@code @Cached}
     * specialization time (first execution), when the inner target is
     * guaranteed to be wired. This fixes the self-recursive case where
     * the emit-time bypass in BytecodeCompiler fails because
     * {@code tramp.getInnerTarget()} is null during BDSL construction
     * (two-phase construction for self-referencing functions).
     *
     * <p><b>MUST NOT</b> be called for record-ABI calls — the trampoline's
     * {@link TrampolineRootNode#normalizeArgs} unpacks the record into flat
     * positional slots; bypassing it sends the raw record to
     * LoadArgument(0), leaving other param slots uninitialized.
     *
     * @param canBypass compile-time flag from BytecodeCompiler; true only
     *                  when the call site is scalar-ABI and the callee
     *                  wraps a non-tail-call TrampolineRootNode
     */
    static CallTarget resolveScalarTarget(CallTarget target, boolean canBypass) {
        if (!canBypass) return target;
        if (target instanceof com.oracle.truffle.api.RootCallTarget rct
                && rct.getRootNode() instanceof TrampolineRootNode tramp
                && !tramp.hasTailCalls()
                && tramp.getInnerTarget() != null) {
            return tramp.getInnerTarget();
        }
        return target;
    }

    /**
     * Fixed-arity single-argument direct call. Avoids the {@code @Variadic}
     * overhead of {@link CallDirectN} — no intermediate {@code Object[]}
     * allocation by BDSL, just a single child operand on the stack.
     *
     * <p>Used for scalar-ABI calls with exactly one argument (the common
     * case: {@code fib {n = n - 1}} compiles to scalar ABI where the single
     * param is passed directly).
     *
     * <p>The {@code canBypass} constant operand is set by BytecodeCompiler
     * when the call site is scalar-ABI and the callee wraps a non-tail-call
     * TrampolineRootNode. When true, the {@code @Cached resolve} unwraps
     * the trampoline at specialization time — see
     * {@link #resolveScalarTarget}. For self-recursive functions like fib,
     * this eliminates the trampoline hop that the emit-time bypass can't
     * remove (inner target null during BDSL construction). Saves one frame
     * allocation + one DirectCallNode dispatch per non-inlined recursive
     * call.
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    @ConstantOperand(type = boolean.class)
    public static final class CallDirect1 {
        @Specialization(guards = "callNode.getCallTarget() == resolved")
        public static Object doCached(
                CallTarget target,
                boolean canBypass,
                Object arg,
                @Cached("resolve(target, canBypass)") CallTarget resolved,
                @Cached("createForceInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg);
        }

        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                CallTarget target,
                boolean canBypass,
                Object arg,
                @Cached IndirectCallNode indirectCallNode) {
            return indirectCallNode.call(resolve(target, canBypass), arg);
        }

        static CallTarget resolve(CallTarget t, boolean canBypass) {
            return resolveScalarTarget(t, canBypass);
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }
    }

    /**
     * Fixed-arity two-argument direct call. Same rationale as
     * {@link CallDirect1} but for two-param scalar-ABI functions.
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    @ConstantOperand(type = boolean.class)
    public static final class CallDirect2 {
        @Specialization(guards = "callNode.getCallTarget() == resolved")
        public static Object doCached(
                CallTarget target,
                boolean canBypass,
                Object arg0,
                Object arg1,
                @Cached("resolve(target, canBypass)") CallTarget resolved,
                @Cached("createForceInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg0, arg1);
        }

        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                CallTarget target,
                boolean canBypass,
                Object arg0,
                Object arg1,
                @Cached IndirectCallNode indirectCallNode) {
            return indirectCallNode.call(resolve(target, canBypass), arg0, arg1);
        }

        static CallTarget resolve(CallTarget t, boolean canBypass) {
            return resolveScalarTarget(t, canBypass);
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }
    }

    /**
     * Fixed-arity three-argument direct call. Covers closureCount=0 +
     * 3 scalar params, or closureCount=1 + 2 scalar params, etc.
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    @ConstantOperand(type = boolean.class)
    public static final class CallDirect3 {
        @Specialization(guards = "callNode.getCallTarget() == resolved")
        public static Object doCached(
                CallTarget target,
                boolean canBypass,
                Object arg0,
                Object arg1,
                Object arg2,
                @Cached("resolve(target, canBypass)") CallTarget resolved,
                @Cached("createForceInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg0, arg1, arg2);
        }

        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                CallTarget target,
                boolean canBypass,
                Object arg0,
                Object arg1,
                Object arg2,
                @Cached IndirectCallNode indirectCallNode) {
            return indirectCallNode.call(resolve(target, canBypass), arg0, arg1, arg2);
        }

        static CallTarget resolve(CallTarget t, boolean canBypass) {
            return resolveScalarTarget(t, canBypass);
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }
    }

    /**
     * Construct a record from a compile-time array of field names and a
     * runtime-variadic set of field values.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.MakeRecordIR}. The
     * field-name array is baked into the bytecode as a
     * {@link ConstantOperand}; the values are pushed via
     * {@link Variadic}, which BDSL packs into an {@code Object[]}
     * automatically.
     *
     * <p>Phase 2 keeps the AST-side "all-object storage" strategy —
     * matches {@code RecordLiteralNode.allObjects}. A later phase can
     * specialize on shape stability for unboxed long/double storage.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class MakeRecord {
        /**
         * Cached path: resolve the Shape once at specialization time.
         * Since fieldNames is a constant operand (same array identity
         * every execution), the shape is looked up once and reused —
         * no ConcurrentHashMap hit on the hot path.
         */
        @Specialization
        public static MezzeRecord doAllObjects(String[] fieldNames, @Variadic Object[] values,
                @Cached(value = "resolveShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            // The @Variadic array is a fresh per-execution allocation from
            // the BDSL framework — safe to hand off directly instead of
            // copying. Saves one Object[] allocation per record creation.
            return new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, values);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }
    }

    private static final long[] EMPTY_LONGS = new long[0];
    private static final double[] EMPTY_DOUBLES = new double[0];
    private static final Object[] EMPTY_OBJECTS = new Object[0];

    static final int STORAGE_OBJECT = 0;
    static final int STORAGE_LONG = 1;
    static final int STORAGE_DOUBLE = 2;

    /**
     * Specialized single-field record creation for the very common
     * pattern: {@code { val = i }}, {@code { x = v }}, etc.
     *
     * <p>Unlike the variadic {@link MakeRecord}, this takes exactly one
     * operand — no {@code @Variadic Object[]} framework allocation,
     * simpler JIT optimization path. The single value goes directly
     * into a freshly allocated {@code Object[1]}.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class MakeSingleFieldRecord {
        /**
         * UNBOXED. The operand is declared `long`, so the Bytecode DSL hands
         * the value over as a primitive and no `Long` is ever created — the
         * record stores it in the shape's `long[]`.
         *
         * <p>This is why {@link com.mezze.interpreter.values.ShapeCache}
         * has `getOrCreateSingleLong`, and until now nothing called it: the
         * only specialization was the `Object` one below, so every `Int` field
         * of every record in the language was a boxed `Long`. `{ r = i }` cost
         * three allocations (the box, the `Object[1]`, the record) where two
         * suffice, and a two-field variant payload cost five.
         *
         * <p>A FIXED-ARITY operation can do this and {@link MakeRecord} cannot:
         * its `@Variadic Object[]` is already populated with boxed values by
         * the time the operation body runs.
         */
        @Specialization
        @ForceQuickening
        public static MezzeRecord doLong(String[] fieldNames, long value,
                @Cached(value = "resolveLongShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, new long[]{value}, EMPTY_DOUBLES, EMPTY_OBJECTS);
        }

        /** The `Float` peer of {@link #doLong}. */
        @Specialization
        @ForceQuickening
        public static MezzeRecord doDouble(String[] fieldNames, double value,
                @Cached(value = "resolveDoubleShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, new double[]{value}, EMPTY_OBJECTS);
        }

        /**
         * Everything else, and the replacement for a site that has seen more
         * than one of these — a field holding a `Long` at one execution and a
         * `Str` at the next must not thrash between two shapes, so the site
         * settles on the object layout. Readers cope either way:
         * `MezzeRecord.getField` and `ReadFieldOrMethod.doRecordCached` both
         * switch on the shape's storage kind.
         */
        @Specialization(replaces = {"doLong", "doDouble"})
        public static MezzeRecord doObject(String[] fieldNames, Object value,
                @Cached(value = "resolveShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[]{value});
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveLongShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateSingleLong(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveDoubleShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateSingleDouble(fieldNames);
        }
    }

    /**
     * Two-field record creation with TYPED OPERANDS.
     *
     * <p>Why this exists next to the variadic {@link MakeRecord}: a
     * {@code @Variadic Object[]} is populated with BOXED values before the
     * operation body runs, so no amount of work inside {@code MakeRecord} can
     * avoid the boxes. A fixed-arity operation takes each operand as its own
     * child and the Bytecode DSL hands primitives over unboxed — the same
     * mechanism {@link AddLong} uses, with {@code @ForceQuickening} so the
     * interpreter rewrites to the long-only bytecode after warmup.
     *
     * <p>What it removes, measured on {@code Tri { b: Int, h: Int }} — a
     * two-field variant constructor, the worst case on the board:
     *
     * <pre>
     *   before: MezzeVariant + MezzeRecord + Object[2] + Long + Long  = 5
     *   after:  MezzeVariant + MezzeRecord + long[2]                  = 3
     * </pre>
     *
     * <p>Arity two covers the shapes that actually recur: {@code { l, r }} for
     * binary operands, {@code { acc, x }} for folds, and most multi-field
     * variant payloads. MIXED types (one Int, one Str) fall to the object
     * layout rather than multiplying specializations — three storage kinds
     * across two fields is nine combinations, and the mixed ones are both
     * rarer and cheaper to leave boxed.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class MakeRecord2 {
        @Specialization
        @ForceQuickening
        public static MezzeRecord doLongLong(String[] fieldNames, long a, long b,
                @Cached(value = "resolveAllLongShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, new long[]{a, b}, EMPTY_DOUBLES, EMPTY_OBJECTS);
        }

        @Specialization
        @ForceQuickening
        public static MezzeRecord doDoubleDouble(String[] fieldNames, double a, double b,
                @Cached(value = "resolveAllDoubleShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, new double[]{a, b}, EMPTY_OBJECTS);
        }

        /**
         * Mixed or non-primitive, and the replacement once a site has seen
         * more than one layout — a site must not thrash between shapes.
         * Readers are unaffected either way: {@code MezzeRecord.getField} and
         * {@code ReadFieldOrMethod.doRecordCached} both switch on the shape's
         * storage kind.
         */
        @Specialization(replaces = {"doLongLong", "doDoubleDouble"})
        public static MezzeRecord doGeneric(String[] fieldNames, Object a, Object b,
                @Cached(value = "resolveShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[]{a, b});
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllLongShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllLong(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllDoubleShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllDouble(fieldNames);
        }
    }

    /**
     * 3-field record creation with TYPED OPERANDS — {@link MakeRecord2} at
     * arity 3. Same reason it cannot be folded into the variadic
     * {@link MakeRecord}: a {@code @Variadic Object[]} is already full of boxed
     * values by the time the operation body runs, and only a FIXED-ARITY
     * operation receives primitives unboxed.
     *
     * <p>Arity 3 and 4 are worth their own operations because they are the
     * shapes real code uses for numeric aggregates — a point, a span, an RGB
     * colour, a rect — and every one of them boxed every field before this.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class MakeRecord3 {
        @Specialization
        @ForceQuickening
        public static MezzeRecord doAllLong(String[] fieldNames, long a, long b, long c,
                @Cached(value = "resolveAllLongShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, new long[]{a, b, c}, EMPTY_DOUBLES, EMPTY_OBJECTS);
        }

        @Specialization
        @ForceQuickening
        public static MezzeRecord doAllDouble(String[] fieldNames, double a, double b, double c,
                @Cached(value = "resolveAllDoubleShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, new double[]{a, b, c}, EMPTY_OBJECTS);
        }

        /** Mixed or non-primitive, and the replacement once a site has seen two layouts. */
        @Specialization(replaces = {"doAllLong", "doAllDouble"})
        public static MezzeRecord doGeneric(String[] fieldNames, Object a, Object b, Object c,
                @Cached(value = "resolveShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[]{a, b, c});
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllLongShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllLong(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllDoubleShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllDouble(fieldNames);
        }
    }

    /**
     * 4-field record creation with TYPED OPERANDS — {@link MakeRecord2} at
     * arity 4. Same reason it cannot be folded into the variadic
     * {@link MakeRecord}: a {@code @Variadic Object[]} is already full of boxed
     * values by the time the operation body runs, and only a FIXED-ARITY
     * operation receives primitives unboxed.
     *
     * <p>Arity 3 and 4 are worth their own operations because they are the
     * shapes real code uses for numeric aggregates — a point, a span, an RGB
     * colour, a rect — and every one of them boxed every field before this.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class MakeRecord4 {
        @Specialization
        @ForceQuickening
        public static MezzeRecord doAllLong(String[] fieldNames, long a, long b, long c, long d,
                @Cached(value = "resolveAllLongShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, new long[]{a, b, c, d}, EMPTY_DOUBLES, EMPTY_OBJECTS);
        }

        @Specialization
        @ForceQuickening
        public static MezzeRecord doAllDouble(String[] fieldNames, double a, double b, double c, double d,
                @Cached(value = "resolveAllDoubleShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, new double[]{a, b, c, d}, EMPTY_OBJECTS);
        }

        /** Mixed or non-primitive, and the replacement once a site has seen two layouts. */
        @Specialization(replaces = {"doAllLong", "doAllDouble"})
        public static MezzeRecord doGeneric(String[] fieldNames, Object a, Object b, Object c, Object d,
                @Cached(value = "resolveShape(fieldNames)", allowUncached = true)
                    com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            return new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[]{a, b, c, d});
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllLongShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllLong(fieldNames);
        }

        @TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveAllDoubleShape(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllDouble(fieldNames);
        }
    }

    /**
     * General record spread with interleaved sources and explicit
     * fields: {@code { ...r, x = 1, ...s, y = 2 }}.
     *
     * <p>Takes a compile-time {@code entryNames} array whose entries
     * are either a field name (regular field) or the literal string
     * {@code "__spread__"} (spread source). Runtime values are pushed
     * variadically in the same order. Boundary-fold merges each spread
     * source's fields into a LinkedHashMap in insertion order, with
     * regular fields overriding same-named entries, then hands off to
     * {@link #buildAllObjectRecord(String[], Object[])}.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class SpreadRecord {
        /**
         * Shape-cached fast path: when the spread source has a stable
         * shape, the result field layout is fixed and we can skip the
         * LinkedHashMap merge entirely. We pre-compute the result
         * Shape + a field-source map at specialization time.
         */
        /**
         * THE SPREAD'S INDEX IS CACHED, NOT RE-SCANNED PER CALL.
         *
         * <p>`entryNames` is a {@code @ConstantOperand}, and a Bytecode DSL
         * constant-operand ARRAY is a constant REFERENCE whose ELEMENTS are not
         * partial-evaluation constants — {@code arr.length} folds, {@code arr[i]}
         * does not. So the previous guard, which called
         * {@code hasSingleSpread(entryNames)} and
         * {@code getSpreadSource(entryNames, values)}, ran a real loop of
         * {@code "__spread__".equals(entryNames[i])} on EVERY execution, in the
         * guard chain and again in the body. Both of those SELECT CODE — one is a
         * guard, the other picks which operand is the source — which is exactly
         * what must not be read out of a constant array.
         *
         * <p>`singleSpreadIndex` is computed once into a {@code @Cached int}, the
         * guard is an index compare plus a shape identity check on a DYNAMIC
         * operand, and the body indexes `values` directly. No element of
         * `entryNames` is touched per call.
         */
        /**
         * THE ALL-LONG RESULT, re-tried on SVM after a JVM-only verdict.
         *
         * <p>`computeResultShape` returns `getOrCreateAllObjects` unconditionally,
         * so spreading a record of longs BOXES every field, while the same record
         * written field by field reaches `MakeRecord2.doLongLong` and keeps
         * `long[]`. That is most of why `bench/cases/recsplit` reads 8 058 ps for
         * a carried spread against 1 968 for the explicit spelling on SVM.
         *
         * <p>TRIED ON 2026-12-12 AND REVERTED ON JVM NUMBERS: the dropped spread
         * went 1 059 -> 414 (2.6x better, at the control) and the CARRIED one
         * 3 160 -> 4 617 (1.45x worse), so the common shape regressed. Re-tried
         * because that verdict was measured on the wrong target — the change
         * removes a `Long` allocation per field, SVM is worse at per-operation
         * work, and the JVM's counter-case leaned on escape analysis SVM does
         * less well. The fused tail loop inverted between targets the same way.
         *
         * <p>GUARDED FOUR WAYS, because an unboxed result is sound only when
         * every value really is a long: one spread entry, the source shape
         * all-LONG, the result adding NO field (a new field's value is an
         * arbitrary Object), and every explicitly written value a `Long` at
         * runtime. Anything else falls through to {@link #doCachedShape}.
         */
        @Specialization(guards = {
            "spreadIdx >= 0",
            "longResultShape != null",
            "shapeMatches(values, spreadIdx, cachedSrcShape)",
            "allExplicitAreLongs(values, fieldMap)"
        }, limit = "3", excludeForUncached = true)
        public static MezzeRecord doCachedAllLong(
                String[] entryNames, @Variadic Object[] values,
                @Cached("singleSpreadIndex(entryNames)") int spreadIdx,
                @Cached("shapeAtOrNull(values, singleSpreadIndex(entryNames))") com.mezze.interpreter.values.MezzeRecord.Shape cachedSrcShape,
                @Cached("computeResultShapeAllLong(entryNames, shapeAtOrNull(values, singleSpreadIndex(entryNames)))") com.mezze.interpreter.values.MezzeRecord.Shape longResultShape,
                @Cached(value = "computeFieldMap(entryNames, cachedSrcShape)", dimensions = 1) int[] fieldMap) {
            MezzeRecord src = (MezzeRecord) values[spreadIdx];
            long[] out = new long[fieldMap.length];
            for (int i = 0; i < out.length; i++) {
                int mapping = fieldMap[i];
                // An all-LONG shape puts field i at long slot i, so the field
                // index IS the slot index — true of the source by the guard and
                // of the result by construction.
                out[i] = mapping >= 0
                    ? src.getLongField(mapping)
                    : (long) (Long) values[-mapping - 1];
            }
            return new MezzeRecord(longResultShape, out, EMPTY_DOUBLES, EMPTY_OBJECTS);
        }

        /** Every field of [s] in LONG storage; false for null or fieldless. */
        static boolean isAllLong(com.mezze.interpreter.values.MezzeRecord.Shape s) {
            if (s == null || s.getFieldCount() == 0) return false;
            for (int i = 0; i < s.getFieldCount(); i++) {
                if (s.getFieldLocation(i).storageType
                        != com.mezze.interpreter.values.MezzeRecord.FieldLocation.StorageType.LONG) {
                    return false;
                }
            }
            return true;
        }

        /** Each explicitly written value is a `Long`, so the result can be unboxed. */
        static boolean allExplicitAreLongs(Object[] values, int[] fieldMap) {
            for (int mapping : fieldMap) {
                if (mapping < 0 && !(values[-mapping - 1] instanceof Long)) return false;
            }
            return true;
        }

        /**
         * The all-LONG result shape, or null when one is not available: the
         * source must be all-LONG and the spread must not ADD a field, since a
         * field the source does not have cannot be read out of its `long[]`.
         */
        @CompilerDirectives.TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape computeResultShapeAllLong(
                String[] entryNames, com.mezze.interpreter.values.MezzeRecord.Shape srcShape) {
            // AOT ONLY, and the asymmetry is MEASURED on both targets rather
            // than assumed. `bench/cases/recsplit`, interleaved, controls steady:
            //
            //                        JVM                      SVM
            //   spread, DROPPED   1 051 -> 418  2.5x better   1 469 -> 509  2.9x better
            //   spread, CARRIED   3 107 -> 4 578 1.48x WORSE  8 035 -> 7 918  neutral
            //
            // The dropped shape wins on both: with `long[]` storage the record
            // never escapes and is removed outright, landing on the control. The
            // CARRIED shape is where the targets part — the JVM regresses 1.48x
            // and SVM does not move at all, so on the target that ships this is
            // a 2.9x with no counter-case, and on the JVM it is a trade this
            // declines to make. Same shape of decision as the fused tail loop,
            // and the same resolution.
            //
            // `MEZZE_FORCE_LONG_SPREAD=1` forces it on anywhere, so the JVM
            // counter-case stays re-measurable when Graal or the shape economics
            // change. Read here rather than in a `static final`: this method is
            // already boundaried and runs once per specialization, and SVM folds
            // static initialisers at image build time.
            if (!com.oracle.truffle.api.TruffleOptions.AOT
                    && System.getenv("MEZZE_FORCE_LONG_SPREAD") == null) {
                return null;
            }
            if (!isAllLong(srcShape)) return null;
            java.util.LinkedHashMap<String, Object> fieldOrder = new java.util.LinkedHashMap<>();
            for (String name : entryNames) {
                if ("__spread__".equals(name)) {
                    for (int j = 0; j < srcShape.getFieldCount(); j++) {
                        fieldOrder.put(srcShape.getFieldName(j), null);
                    }
                } else {
                    fieldOrder.put(name, null);
                }
            }
            if (fieldOrder.size() != srcShape.getFieldCount()) return null;
            String[] resultNames = fieldOrder.keySet().toArray(new String[0]);
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllLong(resultNames);
        }

        @Specialization(guards = {
            "spreadIdx >= 0",
            "shapeMatches(values, spreadIdx, cachedSrcShape)"
        }, limit = "3")
        public static MezzeRecord doCachedShape(
                String[] entryNames, @Variadic Object[] values,
                @Cached("singleSpreadIndex(entryNames)") int spreadIdx,
                @Cached("shapeAtOrNull(values, singleSpreadIndex(entryNames))") com.mezze.interpreter.values.MezzeRecord.Shape cachedSrcShape,
                @Cached("computeResultShape(entryNames, cachedSrcShape)") com.mezze.interpreter.values.MezzeRecord.Shape resultShape,
                @Cached(value = "computeFieldMap(entryNames, cachedSrcShape)", dimensions = 1) int[] fieldMap) {
            // fieldMap[i] encodes where result field i comes from:
            //   >= 0 → source record field at that index
            //   < 0  → explicit value at index (-fieldMap[i] - 1)
            MezzeRecord src = (MezzeRecord) values[spreadIdx];
            Object[] resultValues = new Object[resultShape.getFieldCount()];
            for (int i = 0; i < resultValues.length; i++) {
                int mapping = fieldMap[i];
                if (mapping >= 0) {
                    resultValues[i] = src.getField(mapping);
                } else {
                    resultValues[i] = values[-mapping - 1];
                }
            }
            return new MezzeRecord(resultShape, EMPTY_LONGS, EMPTY_DOUBLES, resultValues);
        }

        @Specialization(replaces = "doCachedShape")
        public static MezzeRecord doGeneric(String[] entryNames, @Variadic Object[] values) {
            return buildSpreadRecord(entryNames, values);
        }

        /**
         * The index of the ONE {@code __spread__} entry, or -1 when there is not
         * exactly one. Read once into a {@code @Cached int} so no element of the
         * constant-operand array is touched on the hot path.
         */
        static int singleSpreadIndex(String[] entryNames) {
            int found = -1;
            for (int i = 0; i < entryNames.length; i++) {
                if ("__spread__".equals(entryNames[i])) {
                    if (found >= 0) return -1;
                    found = i;
                }
            }
            return found;
        }

        /** The shape of the record at [idx], or null when there is not one there. */
        static com.mezze.interpreter.values.MezzeRecord.Shape shapeAtOrNull(Object[] values, int idx) {
            if (idx < 0 || idx >= values.length) return null;
            return values[idx] instanceof MezzeRecord r ? r.getShape() : null;
        }

        /** The per-call guard: an index compare and a shape identity check. */
        static boolean shapeMatches(Object[] values, int idx,
                                    com.mezze.interpreter.values.MezzeRecord.Shape expected) {
            if (expected == null || idx < 0 || idx >= values.length) return false;
            return values[idx] instanceof MezzeRecord r && r.getShape() == expected;
        }

        /** True when there's exactly one __spread__ entry (the common case). */
        static boolean hasSingleSpread(String[] entryNames) {
            int count = 0;
            for (String n : entryNames) {
                if ("__spread__".equals(n)) count++;
            }
            return count == 1;
        }

        /** Extract the MezzeRecord that's being spread. */
        static MezzeRecord getSpreadSource(String[] entryNames, Object[] values) {
            for (int i = 0; i < entryNames.length; i++) {
                if ("__spread__".equals(entryNames[i]) && values[i] instanceof MezzeRecord r) {
                    return r;
                }
            }
            return null;
        }

        @CompilerDirectives.TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape computeResultShape(
                String[] entryNames, com.mezze.interpreter.values.MezzeRecord.Shape srcShape) {
            java.util.LinkedHashMap<String, Object> fieldOrder = new java.util.LinkedHashMap<>();
            for (String name : entryNames) {
                if ("__spread__".equals(name)) {
                    for (int j = 0; j < srcShape.getFieldCount(); j++) {
                        fieldOrder.put(srcShape.getFieldName(j), null);
                    }
                } else {
                    fieldOrder.put(name, null);
                }
            }
            String[] resultNames = fieldOrder.keySet().toArray(new String[0]);
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(resultNames);
        }

        @CompilerDirectives.TruffleBoundary
        static int[] computeFieldMap(String[] entryNames,
                                     com.mezze.interpreter.values.MezzeRecord.Shape srcShape) {
            // Build the merged field order (same as computeResultShape)
            java.util.LinkedHashMap<String, int[]> fieldOrder = new java.util.LinkedHashMap<>();
            // int[0] = source type (0=spread, 1=explicit), int[1] = index
            for (int i = 0; i < entryNames.length; i++) {
                if ("__spread__".equals(entryNames[i])) {
                    for (int j = 0; j < srcShape.getFieldCount(); j++) {
                        fieldOrder.put(srcShape.getFieldName(j), new int[]{0, j});
                    }
                } else {
                    // Encode as -(valueIndex + 1) so negative distinguishes from source
                    fieldOrder.put(entryNames[i], new int[]{1, i});
                }
            }
            int[] map = new int[fieldOrder.size()];
            int idx = 0;
            for (int[] entry : fieldOrder.values()) {
                map[idx++] = entry[0] == 0 ? entry[1] : -(entry[1] + 1);
            }
            return map;
        }
    }

    /**
     * Update-form record spread: {@code { ...r, x = 1, y = 2 }}. Takes
     * the source record from the stack and a compile-time array of
     * update field names + their runtime values (variadic).
     *
     * <p>Lowers {@link com.mezze.language.truffleir.RecordUpdateIR}.
     * Boundary-fold to a new {@link MezzeRecord}: copy every field of
     * the source's shape into the result, then overlay the updates.
     * All-object storage — matches {@code RecordSpreadNode.create}'s
     * simplest path without the shape-cache PIC (that's a later
     * optimization; correctness first).
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class UpdateRecord {
        /**
         * Shape-cached fast path: when the source record has a stable shape
         * (common — most update sites see the same type), pre-resolve the
         * result shape and update-field indices at specialization time.
         * Eliminates the LinkedHashMap allocation per update. #58.
         */
        @Specialization(guards = "source.getShape() == cachedShape", limit = "3",
                        excludeForUncached = true)
        public static MezzeRecord doCached(
                String[] updateNames,
                MezzeRecord source,
                @Variadic Object[] updateValues,
                @Cached("source.getShape()") Shape cachedShape,
                @Cached("computeResultShape(cachedShape, updateNames)") Shape resultShape,
                @Cached("cachedShape.getFieldCount()") int srcCount,
                @Cached(value = "computeUpdateIndices(resultShape, updateNames)", dimensions = 1) int[] updateIndices) {
            int resultCount = resultShape.getFieldCount();
            Object[] fields = new Object[resultCount];
            // Source fields occupy positions 0..srcCount-1 (result shape
            // preserves source field order, appends new update fields).
            for (int i = 0; i < srcCount; i++) {
                fields[i] = source.getField(i);
            }
            // Overlay update values at pre-resolved positions.
            for (int i = 0; i < updateIndices.length; i++) {
                fields[updateIndices[i]] = updateValues[i];
            }
            return new MezzeRecord(resultShape, EMPTY_LONGS, EMPTY_DOUBLES, fields);
        }

        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static MezzeRecord doGeneric(String[] updateNames, MezzeRecord source, @Variadic Object[] updateValues) {
            return buildUpdatedRecord(source, updateNames, updateValues);
        }

        @TruffleBoundary
        static Shape computeResultShape(Shape sourceShape, String[] updateNames) {
            int srcCount = sourceShape.getFieldCount();
            java.util.LinkedHashSet<String> allNames = new java.util.LinkedHashSet<>(srcCount + updateNames.length);
            for (int i = 0; i < srcCount; i++) {
                allNames.add(sourceShape.getFieldName(i));
            }
            for (String name : updateNames) {
                allNames.add(name);
            }
            return ShapeCache.getOrCreateAllObjects(allNames.toArray(new String[0]));
        }

        @TruffleBoundary
        static int[] computeUpdateIndices(Shape resultShape, String[] updateNames) {
            int[] indices = new int[updateNames.length];
            for (int i = 0; i < updateNames.length; i++) {
                indices[i] = resultShape.findFieldIndex(updateNames[i]);
            }
            return indices;
        }
    }

    /**
     * Read a field by name from a {@link MezzeRecord}.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.ReadFieldIR}.
     * Analog of {@code CachedFieldAccessNode} but without the typed
     * primitive specializations — Phase 2 objective is functional
     * parity; typed unboxed access lands in a later phase once we
     * decide whether to proxy CachedFieldAccessNode (needs an
     * instance-field → operand refactor) or hand-write typed variants.
     *
     * <p>Cached path: monomorphic on record Shape. Guards the cached
     * shape and returns the pre-resolved field via {@link MezzeRecord#getObjectField}.
     * Megamorphic fallback goes through {@link MezzeRecord#getField(String)}.
     */
    @Operation
    @ConstantOperand(type = String.class)
    public static final class ReadFieldByName {
        // Records: shape-cached PIC (up to 6 shapes) with location index
        // pre-resolved. Common hot path — matches CachedFieldAccessNode.
        // Under JIT-warmed steady state, this specialization runs with all
        // three @Cached values constant-folded — zero string lookup, zero
        // hashmap access. The name is used only at PIC-miss time to seed
        // the cache. See #348.
        @Specialization(guards = "record.getShape() == cachedShape", limit = "6")
        public static Object doRecordCached(
                String fieldName,
                MezzeRecord record,
                @Cached("record.getShape()") Shape cachedShape,
                @Cached("cachedShape.findFieldIndex(fieldName)") int fieldIndex,
                @Cached("resolveLocationIndex(cachedShape, fieldIndex)") int locationIndex,
                @Cached("resolveStorageKind(cachedShape, fieldIndex)") int storageKind) {
            if (fieldIndex < 0) {
                return fallbackNotFound(record, fieldName);
            }
            // STORAGE IS PART OF THE SHAPE, so it is cached beside the location
            // and the switch folds away with it. Reading `objectFields`
            // unconditionally — which this did — meant no record could use the
            // unboxed LONG layout the Shape machinery has always supported:
            // every read of such a field hit `objectFields`, length 0, and threw
            // ArrayIndexOutOfBoundsException. That is why
            // `ShapeCache.getOrCreateSingleLong` was dead code.
            return switch (storageKind) {
                case STORAGE_LONG -> record.getLongField(locationIndex);
                case STORAGE_DOUBLE -> record.getDoubleField(locationIndex);
                default -> record.getObjectField(locationIndex);
            };
        }

        // Megamorphic fallback (>6 distinct shapes at one site).
        // Uses getField(int) after a single findFieldIndex — one string
        // hash-lookup then array access. Documented as cold-path per #348.
        @Specialization(replaces = "doRecordCached")
        @ReportPolymorphism.Megamorphic
        public static Object doRecordGeneric(String fieldName, MezzeRecord record) {
            int fieldIndex = record.getShape().findFieldIndex(fieldName);
            if (fieldIndex < 0) {
                return fallbackNotFound(record, fieldName);
            }
            return record.getField(fieldIndex);
        }

        // Boolean.not/.and/.or — ability method shortcut. Matches
        // CachedFieldAccessNode.accessBooleanMethod so ability-op chains
        // like `bool.and {r=...}` route through BDSL when possible.
        @Specialization(guards = "isBooleanMethod(fieldName)")
        public static Object doBoolean(String fieldName, boolean value) {
            if ("not".equals(fieldName)) return !value;
            // and/or short-circuit: return the receiver (matches
            // CachedFieldAccessNode's behaviour — the record arg then
            // decides the final value).
            return value;
        }

        // MezzeVariant with a payload — unwrap to the payload record and
        // read the field there. Matches AST's accessVariantPayload.
        // Uses getPayloadFieldByName to avoid allocating a materialized
        // MezzeRecord wrapper for fused single-field variants.
        @Specialization(guards = "isVariantWithPayload(receiver)")
        public static Object doVariantPayload(
                String fieldName,
                com.mezze.interpreter.values.MezzeVariant receiver) {
            Object v = receiver.getPayloadFieldByName(fieldName);
            if (v != null) return v;
            return fallbackNotFound(receiver, fieldName);
        }

        // Everything else — mirror CachedFieldAccessNode.accessNotRecord.
        // Ability-op chains where the receiver is a primitive Long/Double
        // that happens NOT to match a specific method (like the failing
        // `(x + y).add {...}` where AST also throws) hit this path.
        //
        // Group B (task #346): scalar-receiver `.to_dbg{}` /
        // `.to_str{}` on Long/Double/Bool/Str/Char also lands here but
        // AST's auto-derived Inspect impl produces a string. Fixing
        // this requires either (1) a peephole in BytecodeCompiler that
        // rewrites CallIndirect(ReadField(scalar, "to_dbg"), ...)
        // to a direct inline stringify, or (2) a MezzeFunction wrapper
        // returned from here. Both are nontrivial — parked. Users hit
        // this path only when the hasReadField gate is dropped, and
        // the gate stays on for now (see MezzeLanguage.isBdslSafeCallee).
        /** `@TruffleBoundary` — the string-concat error-message path drags
         *  Throwable+Formatter reachability that hits native-image blocklist.
         *  Cold fallback (type error). See #402. */
        @Fallback
        @TruffleBoundary
        @InliningCutoff
        public static Object doNotRecord(String fieldName, Object receiver) {
            throw new RuntimeException("Expected record for field '" + fieldName + "', got: " +
                (receiver == null ? "null" : receiver.getClass().getSimpleName()));
        }

        static boolean isBooleanMethod(String fieldName) {
            return "not".equals(fieldName) || "and".equals(fieldName) || "or".equals(fieldName);
        }

        static boolean isVariantWithPayload(Object obj) {
            return obj instanceof com.mezze.interpreter.values.MezzeVariant v
                    && v.hasPayload();
        }

        protected static int resolveLocationIndex(Shape shape, int fieldIndex) {
            if (fieldIndex < 0) return -1;
            FieldLocation loc = shape.getFieldLocation(fieldIndex);
            return loc.index;
        }

        /** Which of the three arrays a field lives in, as a PE constant. */
        protected static int resolveStorageKind(Shape shape, int fieldIndex) {
            if (fieldIndex < 0) return STORAGE_OBJECT;
            return switch (shape.getFieldLocation(fieldIndex).storageType) {
                case LONG -> STORAGE_LONG;
                case DOUBLE -> STORAGE_DOUBLE;
                case OBJECT -> STORAGE_OBJECT;
            };
        }

        @TruffleBoundary
        @InliningCutoff
        private static Object fallbackNotFound(Object receiver, String fieldName) {
            throw new RuntimeException("Field not found: " + fieldName);
        }
    }

    /**
     * Boundary helper: build an all-Object-storage {@link MezzeRecord}
     * from a fieldName array + values. Marked {@link TruffleBoundary}
     * so the Shape constructor doesn't inline into every op call site
     * (mirrors the AST's fold at {@code RecordLiteralNode.allObjects}).
     */
    /**
     * Tail-call variant of {@link CallDirectN}. Instead of invoking
     * the callee and returning its result, throws a
     * {@link TailCallException} carrying the CallTarget + args — the
     * enclosing trampoline (BodyRepeatingNode / MezzeFunctionRootNode)
     * catches it and re-drives the loop, keeping stack depth flat for
     * deep tail-recursion.
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    public static final class TailCallDirectN {
        @Specialization
        public static Object doThrow(CallTarget target, @Variadic Object[] args,
                @Cached(value = "createTce()", allowUncached = true, neverDefault = true) TailCallException tce) {
            throw tce.fill(target, args);
        }

        static TailCallException createTce() { return new TailCallException(); }
    }

    /**
     * Tail-call variant of {@link CallIndirect}. Reads the closure's
     * CallTarget + closureValues, prepends closureValues to the args,
     * and throws a {@link TailCallException} for the trampoline to
     * re-drive.
     */
    @Operation
    public static final class TailCallIndirect {
        @Specialization
        public static Object doThrow(MezzeFunction fn, @Variadic Object[] args,
                @Cached(value = "createTce()", allowUncached = true, neverDefault = true) TailCallException tce) {
            // Same partial-application slow path as CallIndirect. A tail
            // call to a partially-applied MezzeFunction still needs to
            // merge/complete the partial args before firing.
            if (args.length == 1 && args[0] instanceof MezzeRecord record
                    && fn.getParameterNames().length > 0) {
                if (!fn.hasAllParameters(record)) {
                    // Returning the partial as the tail result is
                    // semantically correct — the caller frame receives it
                    // as its return value (i.e. the outer function
                    // evaluates to a curried MezzeFunction).
                    return fn.withPartialArgs(record);
                }
                if (fn.hasPartialArgs()) {
                    MezzeRecord complete = fn.buildCompleteRecord(record);
                    Object[] closureValues = fn.getClosureValues();
                    int closureLen = closureValues.length;
                    Object[] combined;
                    if (closureLen == 0) {
                        combined = new Object[] { complete };
                    } else {
                        combined = new Object[closureLen + 1];
                        System.arraycopy(closureValues, 0, combined, 0, closureLen);
                        combined[closureLen] = complete;
                    }
                    throw tce.fill(fn.getCallTarget(), combined);
                }
            }
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            Object[] combined;
            if (closureLen == 0) {
                combined = args;
            } else {
                combined = new Object[closureLen + args.length];
                System.arraycopy(closureValues, 0, combined, 0, closureLen);
                System.arraycopy(args, 0, combined, closureLen, args.length);
            }
            throw tce.fill(fn.getCallTarget(), combined);
        }

        static TailCallException createTce() { return new TailCallException(); }
    }

    /**
     * Call a function value (a {@link MezzeFunction}) with a variadic
     * argument list. Prepends the function's {@code closureValues} to
     * the arg list — matches the calling convention in
     * {@link com.mezze.interpreter.nodes.function.MezzeFunctionRootNode}
     * where args[0..closureCount-1] are closure values.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.CallIndirectIR} and
     * (eventually) {@link com.mezze.language.truffleir.CallIndirectScalarIR}'s
     * general path.
     */
    @Operation
    public static final class CallIndirect {

        /**
         * Monomorphic fast path: when a call site always dispatches to
         * the same CallTarget (common for HOF callbacks like map/filter/
         * fold), use a DirectCallNode instead of IndirectCallNode. Truffle
         * can inline the DirectCallNode target into the compilation unit,
         * while IndirectCallNode stays polymorphic and prevents inlining.
         *
         * Guard: fn.getCallTarget() == cachedTarget AND no partial args.
         * Limit 3 = up to 3 distinct targets before generic fallback.
         */
        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "fn.getClosureValues().length == cachedClosureLen"
        }, limit = "3")
        public static Object doDirect(
                MezzeFunction fn,
                @Variadic Object[] args,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("fn.getClosureValues().length") int cachedClosureLen,
                @Cached("createForceInlined(cachedTarget)") DirectCallNode callNode) {
            // Closure-length-specialized call: cachedClosureLen is a PE
            // constant, so the switch folds. Cases 0–2 avoid allocating
            // a combined Object[]. #62.
            return switch (cachedClosureLen) {
                case 0 -> callNode.call(args);
                case 1 -> {
                    Object[] combined = new Object[1 + args.length];
                    combined[0] = fn.getClosureValues()[0];
                    System.arraycopy(args, 0, combined, 1, args.length);
                    yield callNode.call(combined);
                }
                case 2 -> {
                    Object[] cv = fn.getClosureValues();
                    Object[] combined = new Object[2 + args.length];
                    combined[0] = cv[0];
                    combined[1] = cv[1];
                    System.arraycopy(args, 0, combined, 2, args.length);
                    yield callNode.call(combined);
                }
                default -> {
                    Object[] closureValues = fn.getClosureValues();
                    Object[] combined = new Object[cachedClosureLen + args.length];
                    System.arraycopy(closureValues, 0, combined, 0, cachedClosureLen);
                    System.arraycopy(args, 0, combined, cachedClosureLen, args.length);
                    yield callNode.call(combined);
                }
            };
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }

        @Specialization(replaces = "doDirect")
        @ReportPolymorphism.Megamorphic
        public static Object doInvoke(
                MezzeFunction fn,
                @Variadic Object[] args,
                @Cached IndirectCallNode callNode) {
            // Partial-application slow path: mirrors
            // InvokeScalarNNode.slowGenericInvoke — when the fn has named
            // params and the single record arg doesn't fill all of them
            // (or completes a prior partial), route through
            // withPartialArgs/buildCompleteRecord. Called from BDSL when a
            // local slot holds a MezzeFunction that we're re-applying.
            if (args.length == 1 && args[0] instanceof MezzeRecord record
                    && fn.getParameterNames().length > 0) {
                if (!fn.hasAllParameters(record)) {
                    return fn.withPartialArgs(record);
                }
                if (fn.hasPartialArgs()) {
                    MezzeRecord complete = fn.buildCompleteRecord(record);
                    return invokeWithClosure(fn, complete, callNode);
                }
            }
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(fn.getCallTarget(), args);
            }
            Object[] combined = new Object[closureLen + args.length];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            System.arraycopy(args, 0, combined, closureLen, args.length);
            return callNode.call(fn.getCallTarget(), combined);
        }



        private static Object invokeWithClosure(MezzeFunction fn, Object arg,
                                                IndirectCallNode callNode) {
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(fn.getCallTarget(), new Object[] { arg });
            }
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = arg;
            return callNode.call(fn.getCallTarget(), combined);
        }
    }

    /**
     * Scalar-ABI indirect call with exactly one argument. When the callee
     * is a BDSL function (TrampolineRootNode wrapping a non-tail-call
     * inner), bypasses both record allocation and the trampoline hop —
     * the raw scalar value is passed directly to the inner root.
     *
     * <p>When the callee is NOT a BDSL function (AST function, effect
     * handler, etc.), falls back to wrapping the arg in a single-field
     * record so the callee's existing normalizeArgs path works correctly.
     * The field name is baked as a compile-time constant from the IR.
     *
     * <p>Monomorphic fast path: cache the CallTarget and whether the
     * target can be bypassed. Typical HOF callbacks (map/filter/fold
     * predicates) hit the bypass path every iteration.
     */
    @Operation
    @ConstantOperand(type = String.class) // the single field name for record fallback
    public static final class CallIndirectScalar1 {

        // ── Identity-guarded specializations ──
        // When the SAME function instance is called every iteration
        // (the common case for locally-defined lambdas in loops), the
        // identity guard `fn == cachedFn` makes the captured values
        // @CompilationFinal. After PE + inlining, the callee body
        // operates on constants — e.g. `k * arg` where k is folded.
        // This eliminates the 30×+ overhead measured in closure-heavy
        // hot loops vs manually-inlined equivalents.

        /**
         * {@code cont.resume { val = X }} IS {@code X}. Return the argument; make
         * no call at all.
         *
         * <p>WHY THIS IS A SPECIAL CASE AND NOT A MISSING BYPASS. The
         * fall-through resume function is a singleton built in
         * {@link YieldDispatch}, and its entire body is
         * {@code rec.getField("val")} over a {@code MezzeRecord} argument. Its
         * root is a plain {@code MezzeRootNode}, which {@code canBypassTarget}
         * refuses — correctly, since the bypass is for trampoline-wrapped BDSL
         * roots. So this call site took the path described in this class's own
         * doc: <i>"falls back to wrapping the arg in a single-field record so
         * the callee's existing normalizeArgs path works correctly"</i>. A
         * scalar call site therefore allocated a record to hand to a callee
         * whose only job was to take the field back out, and then made an
         * un-inlined indirect call to do it.
         *
         * <p>MEASURED, {@code bench/cases/effectsurface}, minima of nine
         * readings at n=2e7:
         *
         * <pre>
         *   kernel 3  handler is a bare value `1`              840 ps/iter
         *   kernel 8  handler is a DIRECT call returning arg   894      (+54, free)
         *   kernel 4  handler is `cont.resume { val = 1 }`        4 091    (+3 251)
         * </pre>
         *
         * Kernel 8 is what rules out "calling a function is expensive": a
         * direct call of the same shape costs 54 ps because Graal inlines it.
         * The 3 251 ps is this callee specifically — the record it forces plus
         * the indirect call it cannot inline.
         *
         * <p>CORRECTNESS. The guard is IDENTITY against that singleton, whose
         * behaviour is fixed at construction, so no handler-chain assumption is
         * needed — unlike {@code EffectBinding.doCachedResumeAbort}, which has
         * to guard {@code handlerStable} because it is choosing WHICH function
         * {@code resume} names. By the time a function instance is in hand the
         * choice is already made: if the chain were unstable,
         * {@code EffectBinding} would have handed over the dispatch fiber's
         * resume instead and this guard would simply not match. The field-name
         * guard holds the other half — {@code arg} is the {@code val} field's
         * value only because the call site says {@code argFieldNames=[val]},
         * and both guards are over {@code @ConstantOperand}/cached values, so
         * they fold away.
         */
        @Specialization(guards = {
            "fn == cachedFn",
            "isFallThroughResume",
            "isValField"
        }, limit = "1", excludeForUncached = true)
        public static Object doFallThroughResume(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("isFallThroughResumeFn(fn)") boolean isFallThroughResume,
                @Cached("isValFieldName(fieldName)") boolean isValField) {
            return arg;
        }

        /**
         * `cont.abort { val = X }` THROWN FROM HERE, instead of calling the
         * abort builtin that throws.
         *
         * <p>THE ASYMMETRY THIS FIXES. `resume` has had the fall-through
         * specialization above since Path D: it recognises the singleton and
         * returns the argument without calling anything, which is why
         * `effectsurface` prices a resume at 832 against an op's 833 — free.
         * `abort` had no peer, so it went through a real indirect call into
         * `effect-handler-abort`, a hand-built root node whose body throws.
         * **Throw and catch therefore landed in DIFFERENT compilation units**,
         * and Graal cannot fold a pair it cannot see: the abort measured
         * ~75 181 ps against the Java baseline's 20 ps for the same shape —
         * ~3 760x, the largest gap in `bench/java/README.md`.
         *
         * <p>Java reaches 20 ps for one reason: C2 inlines the throwing method
         * into the catching one, sees both ends and compiles the pair to a
         * BRANCH. Throwing from this operation puts the throw in the CALLER's
         * tree, where the enclosing `perform`'s `TryCatchOtherwise` already is,
         * so the same folding becomes available without changing the abort
         * protocol.
         *
         * <p>Guarded exactly as the resume path is: identity against the
         * singleton, resolved ONCE at specialization time so the volatile read
         * is not repeated per call, plus the `val` field name the builtin reads.
         * Anything else — a different function, a different field — falls
         * through to the ordinary call path, which still works and still throws.
         */
        @Specialization(guards = {
            "fn == cachedFn",
            "isAbort",
            "isValField"
        }, limit = "1", excludeForUncached = true)
        public static Object doAbortDirect(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("isAbortFn(fn)") boolean isAbort,
                @Cached("isValFieldName(fieldName)") boolean isValField) {
            throw new com.mezze.interpreter.nodes.builtin.EffectHandlerDriver
                .AbortPerformException(arg);
        }

        /**
         * Identity test against the abort singleton, evaluated ONCE at
         * specialization time for the same reason as the resume test below. The
         * builtin is created lazily by `EffectHandlerDriver.makeAbortFunction`
         * and cached on the language, and the `EffectBinding` that produced
         * `fn` has already gone through it — so by the time a call site
         * specialises, `abortFn` is set.
         */
        static boolean isAbortFn(MezzeFunction fn) {
            Object abort = com.mezze.interpreter.runtime.MezzeLanguage.get(null).abortFn;
            return abort != null && fn == abort;
        }

        /**
         * Identity test against the fall-through resume singleton, evaluated
         * ONCE at specialization time so the result is a compilation constant.
         * Doing it in the guard itself would read a volatile field per call.
         */
        static boolean isFallThroughResumeFn(MezzeFunction fn) {
            return fn == YieldDispatch.fallThroughResumeFnPublic();
        }

        /** The scalar call site's field name must be the one resume reads. */
        static boolean isValFieldName(String fieldName) {
            return "val".equals(fieldName);
        }

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 0"
        }, limit = "3")
        public static Object doStableNoClosure(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg);
        }

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 1"
        }, limit = "3")
        public static Object doStable1Closure(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("closureAt(fn, 0)") Object capture0,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(capture0, arg);
        }

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 2"
        }, limit = "3")
        public static Object doStable2Closures(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("closureAt(fn, 0)") Object capture0,
                @Cached("closureAt(fn, 1)") Object capture1,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(capture0, capture1, arg);
        }

        // ── CallTarget-guarded specializations (fallback) ──
        // Hit when the function instance changes across iterations but
        // the CallTarget is stable (e.g. HOFs that receive different
        // closure instances of the same lambda from different callers).

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 0"
        }, limit = "3")
        public static Object doBypassNoClosure(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg);
        }

        /**
         * Bypass with exactly 1 captured value: pass (closure0, arg)
         * directly as varargs — avoids explicit Object[] allocation +
         * System.arraycopy that would otherwise run per call.
         */
        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 1"
        }, limit = "3")
        public static Object doBypass1Closure(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(fn.getClosureValues()[0], arg);
        }

        /**
         * Bypass with exactly 2 captured values: (closure0, closure1, arg).
         */
        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 2"
        }, limit = "3")
        public static Object doBypass2Closures(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            Object[] cv = fn.getClosureValues();
            return callNode.call(cv[0], cv[1], arg);
        }

        /**
         * Generic bypass with 3+ captured values — falls back to
         * explicit array allocation.
         */
        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass"
        }, limit = "3")
        public static Object doBypassGenericClosure(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            Object[] closureValues = fn.getClosureValues();
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = arg;
            return callNode.call(combined);
        }

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "!canBypass"
        }, limit = "3")
        public static Object doDirectRecord(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode,
                @Cached("resolveShape1(fieldName)") com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            // Callee is not a bypassable BDSL function — wrap arg in a
            // record so the callee's normalizeArgs handles it correctly.
            // Shape is pre-cached — no @TruffleBoundary fromFields call.
            MezzeRecord record = new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[] { arg });
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(record);
            }
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = record;
            return callNode.call(combined);
        }

        @Specialization(replaces = {"doStableNoClosure", "doStable1Closure", "doStable2Closures", "doBypassNoClosure", "doBypass1Closure", "doBypass2Closures", "doBypassGenericClosure", "doDirectRecord"})
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                String fieldName,
                MezzeFunction fn,
                Object arg,
                @Cached IndirectCallNode callNode) {
            // Bypass path for BDSL callees (no partial args, no effect handlers).
            CallTarget target = fn.getCallTarget();
            if (!fn.hasPartialArgs() && canBypassTarget(target)) {
                target = resolveInner(target);
                Object[] closureValues = fn.getClosureValues();
                int closureLen = closureValues.length;
                try {
                    if (closureLen == 0) {
                        return callNode.call(target, arg);
                    }
                    Object[] combined = new Object[closureLen + 1];
                    System.arraycopy(closureValues, 0, combined, 0, closureLen);
                    combined[closureLen] = arg;
                    return callNode.call(target, combined);
                } catch (ArrayIndexOutOfBoundsException e) {
                    throw e;
                }
            }
            // Fallback: wrap in record and route through the full
            // CallIndirect dispatch (handles partial application,
            // effect handlers, AST callees).
            MezzeRecord record = MezzeRecord.fromFields(
                    new String[] { fieldName }, new Object[] { arg });
            // Partial-application check (mirrors CallIndirect.doInvoke).
            if (fn.getParameterNames().length > 0) {
                if (!fn.hasAllParameters(record)) {
                    return fn.withPartialArgs(record);
                }
                if (fn.hasPartialArgs()) {
                    MezzeRecord complete = fn.buildCompleteRecord(record);
                    Object[] closureValues = fn.getClosureValues();
                    int closureLen = closureValues.length;
                    if (closureLen == 0) {
                        return callNode.call(target, complete);
                    }
                    Object[] combined = new Object[closureLen + 1];
                    System.arraycopy(closureValues, 0, combined, 0, closureLen);
                    combined[closureLen] = complete;
                    return callNode.call(target, combined);
                }
            }
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(target, record);
            }
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = record;
            return callNode.call(target, combined);
        }

        static Object closureAt(MezzeFunction fn, int index) {
            return fn.getClosureValues()[index];
        }

        static DirectCallNode createInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }

        @CompilerDirectives.TruffleBoundary
        static boolean canBypassTarget(CallTarget target) {
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct) {
                var root = rct.getRootNode();
                // Non-tail-call trampoline: bypass to inner BDSL root
                // ONLY when the trampoline's parameter count matches CIS1's
                // arity (1 user arg) AND there are no dict params. Dict-passing
                // inflates paramCount beyond the user-visible arity — bypassing
                // skips the trampoline's dict-fallback resolution and sends the
                // user's record as a dict slot → UnsupportedSpecializationException.
                if (root instanceof TrampolineRootNode tramp
                        && !tramp.hasTailCalls()
                        && tramp.getParameterCount() == 1
                        && !hasDictParams(tramp)
                        && tramp.getInnerTarget() != null) {
                    return true;
                }
                // A LazyStubRootNode is what a top-level function's root IS
                // until the function is compiled, which is on its first call —
                // the same moment this decision is taken and CACHED. Refusing
                // here costs the call site the allocation-free path for good:
                // MEASURED at 111x on `bench/cases/defunc`, with a local
                // closure (never a stub, because it is built eagerly) 4.6x
                // FASTER than a top-level function for the same work. So look
                // through to the target the stub will forward to and judge
                // THAT. `peekForwardTargetNoClosures` returns null when the
                // function carries closures, because the stub prepends them per
                // call and a bypassing caller would not.
                if (root instanceof LazyStubRootNode stub) {
                    CallTarget forwarded = stub.peekForwardTargetNoClosures();
                    if (forwarded != null && forwarded != target) {
                        return canBypassTarget(forwarded);
                    }
                }
            }
            return false;
        }

        @CompilerDirectives.TruffleBoundary
        static CallTarget resolveInner(CallTarget target) {
            // Follows the same path `canBypassTarget` approved, stub included —
            // if the gate looked through a LazyStubRootNode then so must this,
            // or the fast specialization would call the STUB with flat
            // positional arguments while the stub expects to be entered as an
            // AST callee.
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct0
                    && rct0.getRootNode() instanceof LazyStubRootNode stub) {
                CallTarget forwarded = stub.peekForwardTargetNoClosures();
                if (forwarded != null && forwarded != target) {
                    return resolveInner(forwarded);
                }
            }
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode tramp
                    && tramp.getInnerTarget() != null) {
                return tramp.getInnerTarget();
            }
            return target;
        }

        @CompilerDirectives.TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape1(String fieldName) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(new String[] { fieldName });
        }
    }

    /**
     * Scalar-ABI indirect call with exactly two arguments. Mirrors
     * {@link CallIndirectScalar1} but passes two raw scalar values
     * instead of one — eliminates MakeRecord allocation for 2-arg
     * HOF callbacks like fold/reduce ({acc, x} -> ...).
     *
     * <p>Field names are baked as a compile-time constant for the
     * cold record-fallback path (AST callees, effect handlers).
     * The hot bypass path ignores them entirely.
     */
    @Operation
    @ConstantOperand(type = String[].class) // field names for record fallback
    public static final class CallIndirectScalar2 {

        // ── Identity-guarded specializations ──

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 0"
        }, limit = "3")
        public static Object doStableNoClosure(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg1, arg2);
        }

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 1"
        }, limit = "3")
        public static Object doStable1Closure(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("closureAt(fn, 0)") Object capture0,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(capture0, arg1, arg2);
        }

        @Specialization(guards = {
            "fn == cachedFn",
            "!cachedFn.hasPartialArgs()",
            "canBypass",
            "closureLen == 2"
        }, limit = "3")
        public static Object doStable2Closures(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn") MezzeFunction cachedFn,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("closureAt(fn, 0)") Object capture0,
                @Cached("closureAt(fn, 1)") Object capture1,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(capture0, capture1, arg1, arg2);
        }

        // ── CallTarget-guarded specializations (fallback) ──

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 0"
        }, limit = "3")
        public static Object doBypassNoClosure(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(arg1, arg2);
        }

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 1"
        }, limit = "3")
        public static Object doBypass1Closure(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            return callNode.call(fn.getClosureValues()[0], arg1, arg2);
        }

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass",
            "closureLen == 2"
        }, limit = "3")
        public static Object doBypass2Closures(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            Object[] cv = fn.getClosureValues();
            return callNode.call(cv[0], cv[1], arg1, arg2);
        }

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "canBypass"
        }, limit = "3")
        public static Object doBypassGenericClosure(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("resolveInner(cachedTarget)") CallTarget resolved,
                @Cached("fn.getClosureValues().length") int closureLen,
                @Cached("createInlined(resolved)") DirectCallNode callNode) {
            Object[] closureValues = fn.getClosureValues();
            Object[] combined = new Object[closureLen + 2];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = arg1;
            combined[closureLen + 1] = arg2;
            return callNode.call(combined);
        }

        @Specialization(guards = {
            "fn.getCallTarget() == cachedTarget",
            "!fn.hasPartialArgs()",
            "!canBypass"
        }, limit = "3")
        public static Object doDirectRecord(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached("fn.getCallTarget()") CallTarget cachedTarget,
                @Cached("canBypassTarget(cachedTarget)") boolean canBypass,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode,
                @Cached("resolveShape2(fieldNames)") com.mezze.interpreter.values.MezzeRecord.Shape cachedShape) {
            // Shape is pre-cached — no @TruffleBoundary fromFields call.
            MezzeRecord record = new MezzeRecord(cachedShape, EMPTY_LONGS, EMPTY_DOUBLES, new Object[] { arg1, arg2 });
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(record);
            }
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = record;
            return callNode.call(combined);
        }

        @Specialization(replaces = {"doStableNoClosure", "doStable1Closure", "doStable2Closures", "doBypassNoClosure", "doBypass1Closure", "doBypass2Closures", "doBypassGenericClosure", "doDirectRecord"})
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                String[] fieldNames,
                MezzeFunction fn, Object arg1, Object arg2,
                @Cached IndirectCallNode callNode) {
            CallTarget target = fn.getCallTarget();
            if (!fn.hasPartialArgs() && canBypassTarget(target)) {
                target = resolveInner(target);
                Object[] closureValues = fn.getClosureValues();
                int closureLen = closureValues.length;
                if (closureLen == 0) {
                    return callNode.call(target, arg1, arg2);
                }
                Object[] combined = new Object[closureLen + 2];
                System.arraycopy(closureValues, 0, combined, 0, closureLen);
                combined[closureLen] = arg1;
                combined[closureLen + 1] = arg2;
                return callNode.call(target, combined);
            }
            MezzeRecord record = MezzeRecord.fromFields(
                    fieldNames, new Object[] { arg1, arg2 });
            if (fn.getParameterNames().length > 0) {
                if (!fn.hasAllParameters(record)) {
                    return fn.withPartialArgs(record);
                }
                if (fn.hasPartialArgs()) {
                    MezzeRecord complete = fn.buildCompleteRecord(record);
                    Object[] closureValues = fn.getClosureValues();
                    int closureLen = closureValues.length;
                    if (closureLen == 0) {
                        return callNode.call(target, complete);
                    }
                    Object[] combined = new Object[closureLen + 1];
                    System.arraycopy(closureValues, 0, combined, 0, closureLen);
                    combined[closureLen] = complete;
                    return callNode.call(target, combined);
                }
            }
            Object[] closureValues = fn.getClosureValues();
            int closureLen = closureValues.length;
            if (closureLen == 0) {
                return callNode.call(target, record);
            }
            Object[] combined = new Object[closureLen + 1];
            System.arraycopy(closureValues, 0, combined, 0, closureLen);
            combined[closureLen] = record;
            return callNode.call(target, combined);
        }

        static Object closureAt(MezzeFunction fn, int index) {
            return fn.getClosureValues()[index];
        }

        static DirectCallNode createInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }

        @CompilerDirectives.TruffleBoundary
        static boolean canBypassTarget(CallTarget target) {
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct) {
                var root = rct.getRootNode();
                // CIS2 bypass: safe only when paramCount == 2 AND no dict
                // params. See CIS1.canBypassTarget for rationale.
                if (root instanceof TrampolineRootNode tramp
                        && !tramp.hasTailCalls()
                        && tramp.getParameterCount() == 2
                        && !hasDictParams(tramp)
                        && tramp.getInnerTarget() != null) {
                    return true;
                }
                // Same stub look-through as CIS1, and for the same reason: the
                // decision is a `@Cached` initialiser taken on the first call,
                // which is exactly when a top-level function's root is still a
                // LazyStubRootNode. Two arguments is the arity a fold callback
                // has, so leaving this out would make the fix arity-specific
                // while the bug is not.
                if (root instanceof LazyStubRootNode stub) {
                    CallTarget forwarded = stub.peekForwardTargetNoClosures();
                    if (forwarded != null && forwarded != target) {
                        return canBypassTarget(forwarded);
                    }
                }
            }
            return false;
        }

        @CompilerDirectives.TruffleBoundary
        static CallTarget resolveInner(CallTarget target) {
            // Follows the same path `canBypassTarget` approved, stub included —
            // if the gate looked through a LazyStubRootNode then so must this,
            // or the fast specialization would call the STUB with flat
            // positional arguments while the stub expects to be entered as an
            // AST callee.
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct0
                    && rct0.getRootNode() instanceof LazyStubRootNode stub) {
                CallTarget forwarded = stub.peekForwardTargetNoClosures();
                if (forwarded != null && forwarded != target) {
                    return resolveInner(forwarded);
                }
            }
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode tramp
                    && tramp.getInnerTarget() != null) {
                return tramp.getInnerTarget();
            }
            return target;
        }

        @CompilerDirectives.TruffleBoundary
        static com.mezze.interpreter.values.MezzeRecord.Shape resolveShape2(String[] fieldNames) {
            return com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        }
    }

    /**
     * Construct a {@link MezzeFunction} closure — takes a compile-time
     * {@link CallTarget} + function name, pops the capture values off
     * the stack (variadic), pushes a MezzeFunction wrapping them.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.MakeLambdaIR}. The
     * closureValues array order matches the callee's captureSlots (so
     * the callee's ReadLocalIR on capture slot i receives the same
     * value the caller put at position i).
     */
    @Operation
    @ConstantOperand(type = CallTarget.class)
    @ConstantOperand(type = String.class)
    @ConstantOperand(type = String[].class)
    public static final class MakeLambda {
        /** PE-transparent: MezzeFunction ctor is now just field assignments
         *  (inlineAssumption removed), so PE can see through lambda creation
         *  and potentially scalar-replace the MezzeFunction when the closure
         *  is constant. This was @TruffleBoundary in #402 because the ctor
         *  called Truffle.getRuntime().createAssumption() which hit SVM's
         *  blocklist — that call is gone now. */
        @Specialization
        public static MezzeFunction doMake(CallTarget target, String name, String[] paramNames,
                                            @Variadic Object[] captures) {
            // #374 — must thread paramNames through so partial application
            // works. Without them, MezzeFunction.parameterNames is EMPTY
            // and CallIndirect/MonomorphicCall skip the partial-app slow
            // path (hasAllParameters trivially true over empty list),
            // silently calling the target with incomplete args.
            return new MezzeFunction(target, name, captures, paramNames);
        }
    }

    /**
     * MakeLambda by content hash — for the case where the callee
     * CallTarget isn't yet in this compiler's local cache at emit
     * time. Resolves the target lazily via
     * {@link MezzeLanguage#getCachedStdlibCallTarget} on first execute
     * and caches it as an inline-cache slot (PIC).
     *
     * <p>After #304's per-Language cache-every-fn change, this is
     * safe across threads — every compiled fn (including user
     * lambdas) lands in the per-Language map keyed by hash.
     */
    @Operation
    @ConstantOperand(type = String.class)
    @ConstantOperand(type = String.class)
    public static final class MakeLambdaByHash {
        /** PE-transparent: MezzeFunction ctor is just field assignments
         *  now (see MakeLambda). The @Cached resolveByHash stays
         *  @TruffleBoundary (HashMap lookup), but doMake itself is
         *  PE-visible so the JIT can scalar-replace the MezzeFunction
         *  when closure values are constant. */
        @Specialization
        public static MezzeFunction doMake(
                String hashHex, String name, @Variadic Object[] captures,
                @Cached(value = "resolveByHash(hashHex)", allowUncached = true) CallTarget cachedTarget) {
            return new MezzeFunction(cachedTarget, name, captures);
        }

        @TruffleBoundary
        static CallTarget resolveByHash(String hashHex) {
            CallTarget ct = MezzeLanguage.get(null)
                    .getCachedStdlibCallTarget(new Hash(hashHex));
            if (ct == null) {
                throw new IllegalStateException(
                        "MakeLambdaByHash: no function registered for hash "
                        + new Hash(hashHex).getHex());
            }
            return ct;
        }
    }

    /**
     * Call by content hash — for CallDirectIR whose callee CallTarget
     * isn't in this compiler's local cache at emit time. Same lazy
     * PIC-cached shape as {@link MakeLambdaByHash}; matches the ABI
     * of {@link CallDirectN} once warm (variadic Object[] args).
     *
     * <p>After #304's per-Language cache-every-fn change, every
     * compiled fn is resolvable by hash from any thread.
     */
    @Operation
    @ConstantOperand(type = String.class)
    public static final class CallByHash {
        @Specialization(guards = "callNode.getCallTarget() == cachedTarget")
        public static Object doCached(
                String hashHex,
                @Variadic Object[] args,
                @Cached(value = "resolveByHash(hashHex)", allowUncached = true) CallTarget cachedTarget,
                @Cached(value = "callByHashNeedsMarker(cachedTarget, args.length)", allowUncached = true, neverDefault = false) boolean needsMarker,
                @Cached("createForceInlined(cachedTarget)") DirectCallNode callNode) {
            return callNode.call(needsMarker ? callByHashPrependMarker(args) : args);
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }

        @Specialization(replaces = "doCached")
        @ReportPolymorphism.Megamorphic
        public static Object doIndirect(
                String hashHex,
                @Variadic Object[] args,
                @Cached IndirectCallNode indirectCallNode) {
            CallTarget target = resolveByHash(hashHex);
            Object[] finalArgs = callByHashNeedsMarker(target, args.length)
                    ? callByHashPrependMarker(args)
                    : args;
            return indirectCallNode.call(target, finalArgs);
        }

        @TruffleBoundary
        static CallTarget resolveByHash(String hashHex) {
            CallTarget ct = MezzeLanguage.get(null)
                    .getCachedStdlibCallTarget(new Hash(hashHex));
            if (ct == null) {
                throw new IllegalStateException(
                        "CallByHash: no function registered for hash "
                        + new Hash(hashHex).getHex());
            }
            return ct;
        }

        /**
         * ABI discrimination for CallByHash / TailCallByHash:
         * AST callees at arity==1 need ScalarABIMarker prepended so
         * MezzeFunctionRootNode's normalizeArgs treats the arg as scalar
         * not record. BDSL trampolines strip markers themselves — marker
         * optional. Native record-ABI callees expect the raw record —
         * must NOT prepend.
         */
        public static boolean callByHashNeedsMarker(CallTarget target, int argsLen) {
            if (argsLen != 1) return false;
            if (!(target instanceof com.oracle.truffle.api.RootCallTarget rct)) return false;
            var root = rct.getRootNode();
            return root instanceof com.mezze.interpreter.nodes.function.MezzeFunctionRootNode;
        }

        public static Object[] callByHashPrependMarker(Object[] args) {
            Object[] out = new Object[args.length + 1];
            out[0] = com.mezze.interpreter.nodes.function.ScalarABIMarker.INSTANCE;
            System.arraycopy(args, 0, out, 1, args.length);
            return out;
        }
    }

    /**
     * Tail-call variant of {@link CallByHash}. Resolves the target
     * lazily by hash, then throws a {@link TailCallException} for
     * the enclosing trampoline to re-drive.
     */
    @Operation
    @ConstantOperand(type = String.class)
    public static final class TailCallByHash {
        @Specialization
        public static Object doThrow(
                String hashHex,
                @Variadic Object[] args,
                @Cached(value = "resolveByHash(hashHex)", allowUncached = true) CallTarget cachedTarget,
                @Cached(value = "needsMarkerFor(cachedTarget, args.length)", allowUncached = true, neverDefault = false) boolean needsMarker,
                @Cached(value = "createTce()", allowUncached = true, neverDefault = true) TailCallException tce) {
            Object[] finalArgs = needsMarker ? prependMarkerFor(args) : args;
            throw tce.fill(cachedTarget, finalArgs);
        }

        static TailCallException createTce() { return new TailCallException(); }

        @TruffleBoundary
        static CallTarget resolveByHash(String hashHex) {
            return CallByHash.resolveByHash(hashHex);
        }

        static boolean needsMarkerFor(CallTarget target, int argsLen) {
            return CallByHash.callByHashNeedsMarker(target, argsLen);
        }

        static Object[] prependMarkerFor(Object[] args) {
            return CallByHash.callByHashPrependMarker(args);
        }
    }


    /**
     * Call a scalar-ABI native op by name. Args are positional, packed
     * into an {@link PositionalArgs}, and passed to the registered
     * {@link NativeHandler}.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.CallNativeIR} when
     * {@code isScalarABI == true} AND {@code NativeHandlers.needsNode(name)}
     * is false. For {@code needsNode == true} ops (Async, HOF-callback
     * consumers) the sibling {@link CallNativeScalarWithNode} op below
     * threads an {@link IndirectCallNode} and a caller {@link Node} into
     * the handler.
     *
     * <p>The handler is resolved once at build time via {@link Cached}.
     * If a name isn't registered, we look up eagerly at compile time
     * via {@link BytecodeCompiler#supports} — no runtime null-check
     * overhead in the hot path.
     */
    @Operation
    @ConstantOperand(type = NativeHandler.class)
    public static final class CallNativeScalar {
        /**
         * `@TruffleBoundary` on the scalar native dispatch — the handler lambda
         * is opaque to PE (its impl body can reach anything the JDK exposes:
         * String.replace, Pattern.quote, Math libs, allocating collections, ...).
         * SVM TruffleFeature's blocklist check follows that reachability and
         * bails on native-image build.
         *
         * <p>Perf-critical numeric ops (+, -, *, /, %, comparisons on Int/Float/Bool)
         * do NOT go through CallNativeScalar — they lower to {@link InlineBinaryOp}
         * which stays PE-inline. This dispatch is only for names that lack an
         * inline IR shortcut (String ops, math like sqrt/pow, allocating seq
         * builtins). Those are inherently allocating / heavier so the boundary
         * has no measurable impact.
         *
         * <p>See #402.
         */
        @Specialization
        @TruffleBoundary
        public static Object doInvoke(NativeHandler handler, @Variadic Object[] args) {
            if (NativeCallCensus.ON) NativeCallCensus.hit(handler);
            return handler.invoke(new PositionalArgs(args, null, null));
        }
    }

    /**
     * Legacy record-ABI native call: takes the pre-resolved
     * {@link com.mezze.interpreter.nodes.builtin.NativeDispatch.NativeHandler}
     * as a constant operand and a MezzeRecord arg on the stack, calls
     * the handler with a fresh IndirectCallNode.
     *
     * <p>#350: handler is resolved at emit time (via
     * {@link com.mezze.interpreter.nodes.builtin.NativeDispatch#recordHandlerOf})
     * so the hot path has no HashMap lookup and no string keys — mirrors
     * the pattern {@link CallNativeScalar} already uses.
     *
     * <p>Still allocates/unpacks a MezzeRecord per call (that's what
     * separates record-ABI from scalar-ABI); the win here is only
     * eliminating the string-keyed dispatch tax.
     */
    @Operation
    @ConstantOperand(type = com.mezze.interpreter.nodes.builtin.NativeDispatch.NativeHandler.class)
    public static final class CallNativeRecord {
        /**
         * `@TruffleBoundary` — legacy record-ABI native dispatch. The handler
         * lambda is opaque to PE (it's stored in a static Map and can reach
         * any JDK utility). Under native-image SVM's runtime compilation the
         * reachability closure lands on blocklisted methods (List.of, Vector,
         * Map.remove, String.format, ...). Boundaries here match the sibling
         * {@link CallNativeScalar} #402 fix; the record-ABI path is inherently
         * allocating (unpacks a MezzeRecord) so it was never a JIT hot path.
         *
         * <p>See #402.
         */
        @Specialization
        @TruffleBoundary
        public static Object doInvoke(
                com.mezze.interpreter.nodes.builtin.NativeDispatch.NativeHandler handler,
                Object arg,
                @Cached(value = "createIndirect()", allowUncached = true)
                    com.oracle.truffle.api.nodes.IndirectCallNode callNode) {
            if (NativeCallCensus.ON) NativeCallCensus.hit(handler);
            java.util.Set<Object> testHits = NativeCallCensus.TEST_RECORD_HITS;
            if (testHits != null) testHits.add(handler);
            if (!(arg instanceof com.mezze.interpreter.values.MezzeRecord record)) {
                com.oracle.truffle.api.CompilerDirectives.transferToInterpreterAndInvalidate();
                throw new RuntimeException("native handler expects record argument, got: "
                        + (arg == null ? "null" : arg.getClass().getName()));
            }
            return handler.handle(record, callNode);
        }
        /** `@TruffleBoundary` — IndirectCallNode.create → Node.<init>. #402. */
        @TruffleBoundary
        static com.oracle.truffle.api.nodes.IndirectCallNode createIndirect() {
            return com.oracle.truffle.api.nodes.IndirectCallNode.create();
        }
    }

    // CallNativeRecordWithNode REMOVED — the SVM blocklist checker does
    // not respect @TruffleBoundary on BDSL-generated operations (neither
    // on the @Specialization method nor on subordinate helpers). All
    // handlers previously in HANDLERS_WITH_NODE now live in HANDLERS and
    // dispatch through {@link CallNativeRecord} whose @TruffleBoundary
    // IS respected. See #402, NativeDispatch.registerSeqHandlers().

    /**
     * Typed fast path for (long, long) -> long natives: int add, sub,
     * mul, div, mod, min, max, pow, gcd, lcm. Handler is looked up
     * once at BDSL build time from {@link TypedNativeHandlers} and
     * baked as a constant; args come in unboxed and the return is
     * unboxed too. No {@link PositionalArgs} alloc, no
     * {@link NativeHandler} indirection.
     */
    /**
     * Typed fast path for (long, long, long) -> long natives, the peer of
     * {@link CallNativeLLL} with one more operand.
     *
     * <p>Added for the `random` module: `__native_seeded_random_int` takes
     * `seed`, `min` and `max`, and the absence of a three-long shape was the one
     * thing keeping it on the record ABI — where `CallNativeRecord` is priced at
     * ~20 544 ps and `random_int` measures 16 081 against Java's 2 311 for the
     * same draw. `char_at`'s identical port measured 1.41x on the JVM.
     */
    /** Typed fast path, three doubles in, one out: `float::clamp`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DDDD.class)
    public static final class CallNativeDDDD {
        @Specialization
        @ForceQuickening
        public static double doInvoke(TypedNativeHandlers.DDDD handler, double a, double b, double c) {
            return handler.invoke(a, b, c);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static double doBoxed(TypedNativeHandlers.DDDD handler, Object a, Object b, Object c) {
            return handler.invoke((Double) a, (Double) b, (Double) c);
        }
    }

    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LLLL.class)
    public static final class CallNativeLLLL {
        @Specialization
        @ForceQuickening
        public static long doInvoke(TypedNativeHandlers.LLLL handler, long a, long b, long c) {
            return handler.invoke(a, b, c);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static long doBoxed(TypedNativeHandlers.LLLL handler, Object a, Object b, Object c) {
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a), com.mezze.interpreter.values.BigInts.sat(b), com.mezze.interpreter.values.BigInts.sat(c));
        }
    }

    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LLL.class)
    public static final class CallNativeLLL {
        /** The long fast path. A GROWING Int handler throws ArithmeticException on overflow (BigInts). */
        @Specialization(rewriteOn = ArithmeticException.class)
        @ForceQuickening
        public static long doInvoke(TypedNativeHandlers.LLL handler, long a, long b) {
            return handler.invoke(a, b);
        }

        /** A site whose long result overflowed: the handler's big form (exact or BigInteger). */
        @Specialization(replaces = "doInvoke")
        public static Object doGrow(TypedNativeHandlers.LLL handler, long a, long b) {
            if (handler instanceof TypedNativeHandlers.GrowLLL g) return g.big(a, b);
            return handler.invoke(a, b);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result, or an Int past 64 bits.
         * Settling here (rather than re-quickening) is what ended the B-23 deopt cycle. A growing handler
         * takes either Int form; any other gets its operands saturated to the long range.
         */
        @Specialization(replaces = {"doInvoke", "doGrow"})
        public static Object doBoxed(TypedNativeHandlers.LLL handler, Object a, Object b) {
            if (handler instanceof TypedNativeHandlers.GrowLLL g) return g.big(a, b);
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a), com.mezze.interpreter.values.BigInts.sat(b));
        }
    }

    /**
     * Typed fast path for (Object) -> long natives. NO `@TruffleBoundary`, so
     * the handler inlines into the compiled loop and nothing is packed into an
     * array on the way in. See {@link TypedNativeHandlers.OL} for the
     * measurement, for why this has to be a narrow interface rather than a
     * flag on the shared one, and for how far it generalises.
     *
     * No `@ForceQuickening`: the operand is already `Object`, so a quickened
     * variant carries the same derived instruction name as the base and BDSL
     * refuses it ("Multiple instructions declared with name ...").
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OL.class)
    public static final class CallNativeOL {
        /** The long fast path. A GROWING handler throws ArithmeticException when its answer left 64 bits. */
        @Specialization(rewriteOn = ArithmeticException.class)
        public static long doInvoke(TypedNativeHandlers.OL handler, Object a) {
            return handler.invoke(a);
        }

        @Specialization(replaces = "doInvoke")
        public static Object doGrow(TypedNativeHandlers.OL handler, Object a) {
            if (handler instanceof TypedNativeHandlers.GrowOL g) return g.big(a);
            return handler.invoke(a);
        }
    }

    /**
     * Typed fast path, (Object) -> boolean. Emptiness tests and bool-cell reads. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OB.class)
    public static final class CallNativeOB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OB handler, Object a) {
            return handler.invoke(a);
        }
    }

    /**
     * Typed fast path, (Object) -> double. Float-cell reads. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OD.class)
    public static final class CallNativeOD {
        @Specialization
        public static double doInvoke(TypedNativeHandlers.OD handler, Object a) {
            return handler.invoke(a);
        }
    }

    /**
     * Typed fast path, (Object) -> Object. One-argument ops returning a value or Unit. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    /** Typed fast path, (long) -> Object: `frac::from_int`. Same reasoning as {@link CallNativeOO}. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LO.class)
    public static final class CallNativeLO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.LO handler, long a) {
            return handler.invoke(a);
        }

        /** Boxed operands settle here; see {@link CallNativeLL#doBoxed}. */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.LO handler, Object a) {
            if (handler instanceof TypedNativeHandlers.GrowLO g) return g.big(a);
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a));
        }
    }

    /** Typed fast path, OLLB: three-operand mutation ops (receiver first). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLLB.class)
    public static final class CallNativeOLLB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OLLB handler, Object a, long b, long c) {
            return handler.invoke(a, b, c);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat). */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.OLLB handler, Object a, Object b, Object c) {
            if (handler instanceof TypedNativeHandlers.GrowOLLB g) return g.big(a, b, c);   // a grown Int argument
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b), com.mezze.interpreter.values.BigInts.sat(c));
        }
    }

    /** Typed fast path, OLOB: three-operand mutation ops (receiver first). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLOB.class)
    public static final class CallNativeOLOB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OLOB handler, Object a, long b, Object c) {
            return handler.invoke(a, b, c);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat). */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.OLOB handler, Object a, Object b, Object c) {
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b), c);
        }
    }

    /** Typed fast path, OOOO: three-operand mutation ops (receiver first). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OOOO.class)
    public static final class CallNativeOOOO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OOOO handler, Object a, Object b, Object c) {
            return handler.invoke(a, b, c);
        }
    }

    /** Typed fast path, OLLO: three-operand mutation ops (receiver first). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLLO.class)
    public static final class CallNativeOLLO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OLLO handler, Object a, long b, long c) {
            return handler.invoke(a, b, c);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat). */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.OLLO handler, Object a, Object b, Object c) {
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b), com.mezze.interpreter.values.BigInts.sat(c));
        }
    }

    /** Typed fast path, OLOO: three-operand mutation ops (receiver first). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLOO.class)
    public static final class CallNativeOLOO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OLOO handler, Object a, long b, Object c) {
            return handler.invoke(a, b, c);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat). */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.OLOO handler, Object a, Object b, Object c) {
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b), c);
        }
    }

    /** Typed fast path, () -> Object: `datetime::utc`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.Z.class)
    public static final class CallNativeZ {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.Z handler) {
            return handler.invoke();
        }
    }

    /** Typed fast path, (Object, Object) -> long: `datetime::day { i, z }` and its siblings. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OOL.class)
    public static final class CallNativeOOL {
        @Specialization
        public static long doInvoke(TypedNativeHandlers.OOL handler, Object a, Object b) {
            return handler.invoke(a, b);
        }
    }

    /** Typed fast path, (Object, Object, Object) -> boolean: `atom::compare_and_set`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OOOB.class)
    public static final class CallNativeOOOB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OOOB handler, Object a, Object b, Object c) {
            return handler.invoke(a, b, c);
        }
    }

    /** Typed fast path, (Object, long) -> boolean: `waitgroup::wait_timeout`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLB.class)
    public static final class CallNativeOLB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OLB handler, Object a, long b) {
            return handler.invoke(a, b);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat). */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.OLB handler, Object a, Object b) {
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b));
        }
    }

    /** Typed fast path, (double) -> Object: `float::to_int`, `frac::from_float`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DO.class)
    public static final class CallNativeDO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.DO handler, double a) {
            return handler.invoke(a);
        }

        /** Boxed operands settle here; see {@link CallNativeLL#doBoxed}. */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.DO handler, Object a) {
            return handler.invoke((Double) a);
        }
    }

    /** Typed fast path, (long, long) -> Object: `frac::make`. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LLO.class)
    public static final class CallNativeLLO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.LLO handler, long a, long b) {
            return handler.invoke(a, b);
        }

        /** Boxed operands settle here; see {@link CallNativeLL#doBoxed}. */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.LLO handler, Object a, Object b) {
            if (handler instanceof TypedNativeHandlers.GrowLLO g) return g.big(a, b);   // a grown Int argument
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a), com.mezze.interpreter.values.BigInts.sat(b));
        }
    }

    /** Typed fast path, (Object, Object) -> Object: `frac::add` and its siblings. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OOO.class)
    public static final class CallNativeOOO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OOO handler, Object a, Object b) {
            return handler.invoke(a, b);
        }
    }

    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OO.class)
    public static final class CallNativeOO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OO handler, Object a) {
            return handler.invoke(a);
        }
    }

    /**
     * Typed fast path, (Object, long) -> Object. Indexed reads and int-cell updates. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OLO.class)
    public static final class CallNativeOLO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OLO handler, Object a, long b) {
            return handler.invoke(a, b);
        }

        /** An Int argument that GREW past 64 bits: an index / count saturates (BigInts.sat), a growing handler takes it exactly. */
        @Specialization(replaces = "doInvoke")
        public static Object doBoxed(TypedNativeHandlers.OLO handler, Object a, Object b) {
            if (handler instanceof TypedNativeHandlers.GrowOLO g) return g.big(a, b);   // a grown Int argument
            return handler.invoke(a, com.mezze.interpreter.values.BigInts.sat(b));
        }
    }

    /**
     * Typed fast path, (Object, double) -> Object. Float-cell updates. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.ODO.class)
    public static final class CallNativeODO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.ODO handler, Object a, double b) {
            return handler.invoke(a, b);
        }
    }

    /**
     * Typed fast path, (Object, boolean) -> Object. Bool-cell writes. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OBO.class)
    public static final class CallNativeOBO {
        @Specialization
        public static Object doInvoke(TypedNativeHandlers.OBO handler, Object a, boolean b) {
            return handler.invoke(a, b);
        }
    }

    /**
     * Typed fast path, (Object, Object) -> boolean. Membership tests. No boundary, so the handler inlines
     * into the compiled loop. See {@link CallNativeOL} for the
     * measurement, and no {@code @ForceQuickening} for the reason
     * given there.
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.OOB.class)
    public static final class CallNativeOOB {
        @Specialization
        public static boolean doInvoke(TypedNativeHandlers.OOB handler, Object a, Object b) {
            return handler.invoke(a, b);
        }
    }

    /** Typed fast path for (long) -> long natives: int abs/neg/sign. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LL.class)
    public static final class CallNativeLL {
        @Specialization(rewriteOn = ArithmeticException.class)
        @ForceQuickening
        public static long doInvoke(TypedNativeHandlers.LL handler, long a) {
            return handler.invoke(a);
        }

        @Specialization(replaces = "doInvoke")
        public static Object doGrow(TypedNativeHandlers.LL handler, long a) {
            if (handler instanceof TypedNativeHandlers.GrowLL g) return g.big(a);
            return handler.invoke(a);
        }

        /** A boxed operand or an Int past 64 bits — see CallNativeLLL.doBoxed. */
        @Specialization(replaces = {"doInvoke", "doGrow"})
        public static Object doBoxed(TypedNativeHandlers.LL handler, Object a) {
            if (handler instanceof TypedNativeHandlers.GrowLL g) return g.big(a);
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a));
        }
    }

    /**
     * Typed fast path for (long, long) -> boolean natives: int
     * comparisons (eq/neq/lt/le/gt/ge).
     */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LLB.class)
    public static final class CallNativeLLB {
        @Specialization
        @ForceQuickening
        public static boolean doInvoke(TypedNativeHandlers.LLB handler, long a, long b) {
            return handler.invoke(a, b);
        }

        /** A boxed operand or an Int past 64 bits — see CallNativeLLL.doBoxed. */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.LLB handler, Object a, Object b) {
            if (handler instanceof TypedNativeHandlers.GrowLLB g) return g.big(a, b);
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a), com.mezze.interpreter.values.BigInts.sat(b));
        }
    }

    /** Typed fast path for (double, double) -> double natives: float arith. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DDD.class)
    public static final class CallNativeDDD {
        @Specialization
        @ForceQuickening
        public static double doInvoke(TypedNativeHandlers.DDD handler, double a, double b) {
            return handler.invoke(a, b);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static double doBoxed(TypedNativeHandlers.DDD handler, Object a, Object b) {
            return handler.invoke((Double) a, (Double) b);
        }
    }

    /** Typed fast path for (double) -> double natives: float unary (sqrt/floor/trig/etc.). */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DD.class)
    public static final class CallNativeDD {
        @Specialization
        @ForceQuickening
        public static double doInvoke(TypedNativeHandlers.DD handler, double a) {
            return handler.invoke(a);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static double doBoxed(TypedNativeHandlers.DD handler, Object a) {
            return handler.invoke((Double) a);
        }
    }

    /** Typed fast path for (double, double) -> boolean natives: float comparisons. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DDB.class)
    public static final class CallNativeDDB {
        @Specialization
        @ForceQuickening
        public static boolean doInvoke(TypedNativeHandlers.DDB handler, double a, double b) {
            return handler.invoke(a, b);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.DDB handler, Object a, Object b) {
            return handler.invoke((Double) a, (Double) b);
        }
    }

    /** Typed fast path for (double) -> boolean natives: is_nan / is_infinite / is_finite. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DB.class)
    public static final class CallNativeDB {
        @Specialization
        @ForceQuickening
        public static boolean doInvoke(TypedNativeHandlers.DB handler, double a) {
            return handler.invoke(a);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.DB handler, Object a) {
            return handler.invoke((Double) a);
        }
    }

    /** Typed fast path for (long) -> double natives: int→float conversion. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.LD.class)
    public static final class CallNativeLD {
        @Specialization
        @ForceQuickening
        public static double doInvoke(TypedNativeHandlers.LD handler, long a) {
            return handler.invoke(a);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static double doBoxed(TypedNativeHandlers.LD handler, Object a) {
            if (handler instanceof TypedNativeHandlers.GrowLD g) return g.big(a);
            return handler.invoke(com.mezze.interpreter.values.BigInts.sat(a));
        }
    }

    /** Typed fast path for (double) -> long natives: Math.round-style. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.DL.class)
    public static final class CallNativeDL {
        @Specialization
        @ForceQuickening
        public static long doInvoke(TypedNativeHandlers.DL handler, double a) {
            return handler.invoke(a);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static long doBoxed(TypedNativeHandlers.DL handler, Object a) {
            return handler.invoke((Double) a);
        }
    }

    /** Typed fast path for (boolean) -> boolean natives: bool_not. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.BB.class)
    public static final class CallNativeBB {
        @Specialization
        @ForceQuickening
        public static boolean doInvoke(TypedNativeHandlers.BB handler, boolean a) {
            return handler.invoke(a);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.BB handler, Object a) {
            return handler.invoke((Boolean) a);
        }
    }

    /** Typed fast path for (boolean, boolean) -> boolean natives: and/or/xor/eq/neq. */
    @Operation
    @ConstantOperand(type = TypedNativeHandlers.BBB.class)
    public static final class CallNativeBBB {
        @Specialization
        @ForceQuickening
        public static boolean doInvoke(TypedNativeHandlers.BBB handler, boolean a, boolean b) {
            return handler.invoke(a, b);
        }

        /**
         * A BOXED operand — a variant payload, a generic function's result — reaching the
         * quickened primitive form failed its expect, invalidated, and was quickened straight
         * back: a DEOPT CYCLE (Truffle: "Deopt taken too many times"), 160-420 ns a call for
         * `int::abs { n = option::get_or { … } }` against ~1 ns (natprobe, 2026-12-20).
         * Replacing the primitive specialization gives it somewhere to settle.
         */
        @Specialization(replaces = "doInvoke")
        public static boolean doBoxed(TypedNativeHandlers.BBB handler, Object a, Object b) {
            return handler.invoke((Boolean) a, (Boolean) b);
        }
    }

    /**
     * Variant of {@link CallNativeScalar} for handlers registered as
     * {@code NativeOpWithNode} — Async ops (spawn/await/park), HOF
     * callbacks that need a shared {@link IndirectCallNode}, and any op
     * that reads {@code args.callerNode} for source-section lookup.
     *
     * <p>BDSL exposes the enclosing operation's {@link Node} via a
     * {@code @Bind Node} parameter, and gives us a cached
     * {@link IndirectCallNode} through {@code @Cached}. Both are
     * threaded into the {@link PositionalArgs}, matching the AST-side
     * {@code NativeDispatchScalarNode}'s slow path.
     */
    @Operation
    @ConstantOperand(type = NativeHandler.class)
    public static final class CallNativeScalarWithNode {
        /**
         * `@TruffleBoundary` — this variant is used only by "needs-node"
         * handlers (Async spawn/await/park, HOF-callback consumers, and
         * stringy allocating ops). Their lambda bodies reach String.replace,
         * Pattern.quote, and other JDK utilities whose reachability closure
         * hits blocklisted native-image runtime methods. The plain scalar
         * variant {@link CallNativeScalar} stays PE-inline for numeric/bool
         * primitives (the actual hot path). See #402.
         */
        @Specialization
        @TruffleBoundary
        public static Object doInvoke(
                NativeHandler handler,
                @Variadic Object[] args,
                @Cached IndirectCallNode callNode,
                @Bind Node node) {
            return handler.invoke(new PositionalArgs(args, callNode, (com.mezze.interpreter.nodes.MezzeNode) null));
        }
    }

    /**
     * String interpolation: {@code "hello $(name), you are $(age)"}.
     *
     * <p>{@code parts} is a compile-time {@code String[]} where a
     * non-null entry is a literal chunk and a {@code null} entry marks
     * an interpolated expression position. Variadic values fill only
     * the expression positions in order.
     *
     * <p>Boundary-fold appends everything to a StringBuilder — matches
     * the AST's {@code InterpolatedStringNode} semantics (which uses
     * {@code String.valueOf} for non-string values).
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class InterpolateString {
        @Specialization
        public static String doInterpolate(String[] parts, @Variadic Object[] exprValues) {
            return buildInterpolatedString(parts, exprValues);
        }
    }

    /**
     * Interpolation with EXACTLY ONE interpolated expression, which is the
     * commonest shape by a wide margin: `"a$(x)"`, `"$(x)b"`, `"[$(x)]"`.
     *
     * <p>WHY A SEPARATE OPERATION. {@link InterpolateString} receives its
     * values through a {@code @Variadic Object[]}, and the DSL allocates that
     * array on every execution. With one value there is nothing to collect, so
     * a fixed operand skips it: `bench/cases/allocsurface` had interpolation at
     * 11 945 ps/iter with 25 young collections against `str::concat`'s 9 893
     * and 17, and the variadic array is what the remaining eight are.
     *
     * <p>The two-element `parts` case still goes to `String.concat` for one
     * total allocation; longer part lists size the builder exactly. See
     * {@link #buildInterpolatedString}, which this shares.
     */
    @Operation
    @ConstantOperand(type = String[].class)
    public static final class InterpolateString1 {
        // THE COMMONEST SHAPE — one literal, one value already a Str — is a plain
        // concat, and on the JVM it is done HERE, inline. `buildInterpolatedString1`
        // is a @TruffleBoundary for the native image's sake (String building is on its
        // runtime-compilation blocklist); the JVM launcher has no such list. Same
        // reasoning and same measurement as DirectAddNode.addStrings: the boundary
        // was 2x there (`allocsurface` k3, 9 839 -> 4 392 ps), and this kernel (k4)
        // sat at 9 748 beside it. `TruffleOptions.AOT` is a build-time constant, so
        // the image keeps only the boundary call.
        //
        // THE LITERAL MUST BE A CONSTANT TO THE COMPILER, and `parts[0]` is not: the
        // operand array is constant but its ELEMENTS are ordinary array loads. With
        // the inline concat alone this kernel stopped at 7 521 against concat's 4 300,
        // both making the same two allocations — the difference was that `"a" + "b"`
        // had two constant operands (length and coder folded) while here the literal
        // was a string read at run time, so `concat` ran its general path. Hence the
        // `dimensions = 1` cache of the same array: per call site, and its elements
        // fold.
        @Specialization
        public static String doOne(String[] parts, Object value,
                @Cached(value = "parts", dimensions = 1, allowUncached = true, neverDefault = true) String[] constParts) {
            if (!com.oracle.truffle.api.TruffleOptions.AOT && constParts.length == 2 && value instanceof String v) {
                String first = constParts[0];
                return first == null ? v.concat(constParts[1]) : first.concat(v);
            }
            return buildInterpolatedString1(constParts, value);
        }
    }

    /**
     * Seq size equals compile-time N. Used by Seq patterns without a
     * rest — {@code [a, b, c]} matches only length-3 sequences.
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class SeqSizeEquals {
        @Specialization
        public static boolean doSeq(int expected, MezzeSeq<?> seq) {
            return seq.size() == expected;
        }
    }

    /**
     * Seq size at least compile-time N. Used by Seq patterns with a
     * rest — {@code [a, b, ...rest]} matches sequences of size >= 2.
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class SeqSizeAtLeast {
        @Specialization
        public static boolean doSeq(int min, MezzeSeq<?> seq) {
            return seq.size() >= min;
        }
    }

    /** Read seq element at a compile-time index. */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class SeqGetAt {
        @Specialization
        public static Object doSeq(int index, MezzeSeq<?> seq) {
            return seq.get(index);
        }
    }

    /**
     * Read the seq element {@code fromEnd} positions from the end (1 = the last).
     * The list matcher's read for elements after a middle `...` in `[first, ..., last]`;
     * the size check that guards the match guarantees the index is in range.
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class SeqGetFromEnd {
        @Specialization
        public static Object doSeq(int fromEnd, MezzeSeq<?> seq) {
            return seq.get(seq.size() - fromEnd);
        }
    }

    /**
     * Sum a `Bytes` into a primitive long — no guest callback, no boxing, no
     * per-element record.
     *
     * The peer of {@code BuiltinSumLongSeq} for a byte array, and the whole
     * reason a bytes chain is worth routing through the fuser at all. Fusing a
     * bytes fold into the GENERIC loop was measured SLOWER than
     * `BytesNatives.fold` — a boxed accumulator and a bounds-checked `SeqGet`
     * against a tight loop on the scalar-ABI bypass. This path is different in
     * kind: it does not call the folder, it recognises it.
     *
     * `& 0xFF` because `std::collections::bytes` types the element as the `Int`
     * in 0-255 while a Java byte is signed.
     *
     * No overflow check, matching {@code SeqSumLongScalarNode}: the largest
     * reachable total is 255 per element, so a `long` cannot overflow before
     * the array does (it would need ~3.6e16 bytes).
     */
    @Operation
    public static final class BuiltinSumBytes {
        @Specialization
        public static long doBytes(
                com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes bytes,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            byte[] data = bytes.getData();
            int n = data.length;
            long acc = 0;
            loopProfile.profileCounted(node, n);
            for (int i = 0; loopProfile.inject(node, i < n); i++) {
                acc += (data[i] & 0xFF);
            }
            return acc;
        }
    }

    /** Get seq size as a long. Used by #407 fold-fusion inlined loops.
     *  Extended for Object[] to support list chain fusion (list.toArray()
     *  produces Object[], then the fused loop iterates by index). */
    @Operation
    public static final class SeqSize {
        @Specialization
        public static long doSeq(MezzeSeq<?> seq) {
            return seq.size();
        }
        @Specialization
        public static long doObjectArray(Object[] array) {
            return array.length;
        }
    }

    // SeqExtractLongArray + SeqGetLong REMOVED: the useUnboxedLongArray
    // code path in BytecodeCompiler was never activated (always false).
    // The operations remained in the BDSL spec, and SeqExtractLongArray's
    // doFallback → Long.longValue() → Number.longValue() virtual dispatch
    // pulled BigDecimal.longValue() into the SVM runtime-compilation graph,
    // tripping the blocklist. BDSL Uncached node paths don't respect
    // @TruffleBoundary (neither @Operation nor @OperationProxy), so the
    // only fix is to remove the dead operation. If unboxed long-array
    // iteration is re-enabled, use FusedLongPipeline instead. (#native-image)

    // ── Fused Long Pipeline: single-operation tight loop for numeric chains ──

    /**
     * Sink kind constants for {@link FusedLongPipeline}.
     */
    public static final int FLP_SINK_SUM = 0, FLP_SINK_COUNT = 1,
        FLP_SINK_ANY = 2, FLP_SINK_ALL = 3, FLP_SINK_FIND = 4,
        FLP_SINK_TO_SEQ = 5, FLP_SINK_TO_LIST = 6, FLP_SINK_REDUCE = 7,
        FLP_SINK_NONE = 8;

    /** A pipeline with no map stages beyond the first. Shared so that the
     *  overwhelmingly common case adds nothing to the constant pool. */
    public static final long[] FLP_NO_EXTRA_MAPS = new long[0];

    /**
     * Extra map stages carried in {@code extraOps}, 5 bits each.
     *
     * <p>CAPPED BY MEASUREMENT, not by the 6 that the bits allow. On
     * {@code bench/cases/iterstage} at n=2e7 against the generic loop this
     * replaces: two stages 564 -> 423 ps/elem (1.33x), three 629 -> 550
     * (1.14x), FOUR 749 -> 1324 (0.57x -- WORSE). The unrolled body stops
     * paying somewhere past three stages, so a pipeline needing more than two
     * extras is refused and keeps the generic loop it had.
     */
    public static final int FLP_MAX_EXTRA_MAPS = 2;

    /** Pack one extra map stage into {@code extraOps}: op+1 in 4 bits, self in the 5th. */
    public static int flpPackExtraMap(int extraOps, int index, int op, boolean selfOp) {
        return extraOps | ((((op + 1) & 0xF) | (selfOp ? 0x10 : 0)) << (index * 5));
    }

    /**
     * Apply map stages TWO AND LATER, in pipeline order.
     *
     * <p>WHY A SECOND PLACE FOR MAPS AT ALL. The packed config carries ONE map
     * slot, and `tryBuildFusedLongPipeline` used to refuse the whole fast path
     * on meeting a second map — `if (mapOp >= 0) return null`. The pipeline then
     * fell to the generic bytecode loop, which `bench/cases/iterstage` measures
     * at 539 ps/elem against FLP's 70 for the identical work: a pure stage-count
     * ladder reads 55 / 70 / 539 / 629 / 719 ps for 0 to 4 stages, so the second
     * stage alone cost 469 ps where each later one costs ~90. A control doing
     * the three-stage kernel's arithmetic in ONE stage, with the same checksum,
     * read 72 against 629.
     *
     * <p>WHERE THE OPS LIVE, AND WHY IT IS NOT THE ARRAY. The first version of
     * this put op ordinal, self flag and literal in a {@code long[]}
     * {@code @ConstantOperand}, three longs per stage, and MEASURED SLOWER THAN
     * THE GENERIC LOOP IT REPLACED: 2 stages 536 -> 891 ps/elem, 3 stages
     * 652 -> 1511, 4 stages 790 -> 2424, each extra stage costing ~760 ps where
     * the generic loop charges ~120. Controls flat, checksums identical.
     *
     * <p>A {@code @ConstantOperand} array is a constant REFERENCE, not constant
     * CONTENTS. {@code extraMaps.length} folds — the
     * {@code partialEvaluationConstant} assertion on it passes and
     * {@link com.oracle.truffle.api.nodes.ExplodeLoop} did unroll — but an
     * element READ does not, so {@code flpOp}'s switch stayed a runtime switch
     * and every element paid one dispatch per stage. That is the whole
     * difference between this and the single-map slot, whose op comes out of the
     * PE-constant config and folds to one arithmetic instruction.
     *
     * <p>So the OPS ride in an int — 5 bits a stage, op+1 in four and the self
     * flag in the fifth, {@link #FLP_MAX_EXTRA_MAPS} of them — and only the
     * LITERALS stay in the array. A literal need not fold: it is a value, like
     * the primary {@code mapOperand}, and after unrolling the index is constant
     * and the load is loop-invariant, so it hoists out of the loop.
     *
     * <p>An extra stage whose operand is a RUNTIME expression is refused rather
     * than handled: a dynamic operand needs a bytecode child, and the emitter
     * has a fixed child list. The first map keeps its slot and its child, so the
     * single-map case — runtime operand and vectorised path included — is
     * untouched.
     */
    @com.oracle.truffle.api.nodes.ExplodeLoop
    public static long flpApplyExtraMaps(int extraOps, long[] extraLits, long v) {
        CompilerAsserts.partialEvaluationConstant(extraOps);
        for (int s = 0; s < FLP_MAX_EXTRA_MAPS; s++) {
            int field = (extraOps >>> (s * 5)) & 0x1F;
            if (field == 0) break;                  // no further stage
            int op = (field & 0xF) - 1;
            boolean self = (field & 0x10) != 0;
            v = FusedLongPipeline.flpOp(op, v, self ? v : extraLits[s]);
        }
        return v;
    }

    /**
     * Pack op ordinals and flags into a single int for FusedLongPipeline.
     *
     * <p>Layout: bits 0-3 sinkKind, 4-7 mapOp+1, 8-11 filterPreOp+1,
     * 12-15 filterCmpOp+1, 16-19 sinkPredPreOp+1, 20-23 sinkPredCmpOp+1,
     * 24-27 foldOp+1, bit 28 selfMap, bit 29 filterFirst, bit 30 hasTake.
     * 0 in any 4-bit field means "absent".
     */
    public static int flpPackConfig(
            int sinkKind, int mapOp, int filterPreOp, int filterCmpOp,
            int sinkPredPreOp, int sinkPredCmpOp, int foldOp,
            boolean selfMap, boolean filterFirst, boolean hasTake) {
        return (sinkKind & 0xF)
             | (((mapOp + 1) & 0xF) << 4)
             | (((filterPreOp + 1) & 0xF) << 8)
             | (((filterCmpOp + 1) & 0xF) << 12)
             | (((sinkPredPreOp + 1) & 0xF) << 16)
             | (((sinkPredCmpOp + 1) & 0xF) << 20)
             | (((foldOp + 1) & 0xF) << 24)
             | (selfMap ? (1 << 28) : 0)
             | (filterFirst ? (1 << 29) : 0)
             | (hasTake ? (1 << 30) : 0);
    }

    /**
     * Single-operation fused pipeline over a long-backed Seq. Replaces
     * the BDSL While loop for all-inline numeric chains.
     *
     * <p>Config is a {@code @ConstantOperand} so the JIT constant-folds
     * all branch decisions. Numeric operands are dynamic children — for
     * compile-time constants the emitter emits LoadConstant nodes that PE
     * folds identically; for runtime expressions (e.g. {@code n - 10})
     * the value is computed once before the loop and passed in.
     *
     * <p>Children (in order): seq, mapOperand, filterPreRhs, filterCmpRhs,
     * sinkPredPreRhs, sinkPredCmpRhs, foldInit, takeLimit.
     */
    @Operation
    @ConstantOperand(type = int.class)   // config: packed ops (PE constant)
    @ConstantOperand(type = int.class)   // extraOps: map stages 2..k (PE constant)
    @ConstantOperand(type = long[].class) // their literal operands
    public static final class FusedLongPipeline {

        @Specialization(guards = "isLongStorage(seq)")
        public static Object doLong(
                int config, int extraOps, long[] extraLits,
                MezzeSeq<?> seq,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            com.mezze.datastructures.seq.LongSeqStorage ls =
                    (com.mezze.datastructures.seq.LongSeqStorage) seq.getStorage();
            // Walk the storage IN PLACE. `getArray()` materialises a lazy range and COPIES
            // a view, so every fused walk over a `take`/`drop`/slice copied its whole input
            // first — `parallel::any`'s leaves (slices of a range) ran 1 332 ps an element
            // against 249 for the same walk unforked (bench/cases/parallelops k11 vs k21).
            // A unit-step lazy range is generated, as the range pipeline does; an array
            // view is read from its offset.
            if (ls.isLazyRange() && ls.lazyStepValue() == 1) {
                long start = ls.lazyStartValue();
                return FusedLongRangePipeline.doRange(config, extraOps, extraLits, start, start + ls.size(),
                        mapOperand, filterPreRhs, filterCmpRhs, sinkPredPreRhs,
                        sinkPredCmpRhs, foldInit, takeLimit, node, loopProfile);
            }
            long[] raw = ls.rawData();
            int off = raw != null ? ls.rawOffset() : 0;
            if (raw == null) raw = ls.getArray();
            return run(config, extraOps, extraLits, raw, off, ls.size(), null,
                    mapOperand, filterPreRhs, filterCmpRhs, sinkPredPreRhs,
                    sinkPredCmpRhs, foldInit, takeLimit, node, loopProfile);
        }

        /**
         * A List of Ints, walked cell by cell. Converting it to a long-backed Seq
         * first (ListToLongSeq) copied every element into a fresh array, and that
         * copy cost more than the whole fold: measured natively on 1M elements,
         * ~12ms through the copy against ~6ms for the generic loop over the cells.
         * Walking the cells here keeps the AOT-compiled numeric loop — fast from
         * the first call, with no JIT warmup — and drops the copy.
         */
        @Specialization
        public static Object doList(
                int config, int extraOps, long[] extraLits,
                com.mezze.datastructures.list.MezzeList<?> list,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            boolean hasTake = (config & (1 << 30)) != 0;
            int sinkKind = config & 0xF;
            boolean materializes = sinkKind == FLP_SINK_TO_SEQ || sinkKind == FLP_SINK_TO_LIST;
            // A list's length is a walk; only a materializing sink needs it up front.
            int n = materializes ? list.size() : Integer.MAX_VALUE;
            if (hasTake) n = (int) Math.min(n, takeLimit);
            return run(config, extraOps, extraLits, null, 0, n, list,
                    mapOperand, filterPreRhs, filterCmpRhs, sinkPredPreRhs,
                    sinkPredCmpRhs, foldInit, takeLimit, node, loopProfile);
        }

        /**
         * The pipeline over ONE of two sources: {@code data[0, n)} when
         * {@code cells} is null, else the cells of {@code cells}, at most
         * {@code n} of them. Each specialization passes a constant null for
         * the source it is not, so the source test folds away; the per-element
         * stages and sinks below are written once for both.
         */
        private static Object run(
                int config, int extraOps, long[] extraLits, long[] data, int off, int n,
                com.mezze.datastructures.list.MezzeList<?> cells,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                Node node, InlinedLoopConditionProfile loopProfile) {
            try {
                return runLong(config, extraOps, extraLits, data, off, n, cells, mapOperand, filterPreRhs,
                        filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit, takeLimit, node, loopProfile);
            } catch (ArithmeticException grows) {
                // The GROWING Int: a stage left 64 bits. Every stage is pure, so restart in BigInteger form.
                CompilerDirectives.transferToInterpreter();
                boolean hasTake = (config & (1 << 30)) != 0;
                FlpBig.Source src = cells == null
                        ? FlpBig.ofArray(data, off, hasTake ? (int) Math.min(n, takeLimit) : n)
                        : FlpBig.ofIterator(cells.iterator(), n);
                return FlpBig.eval(config, extraOps, extraLits, src, mapOperand, filterPreRhs, filterCmpRhs,
                        sinkPredPreRhs, sinkPredCmpRhs, foldInit);
            }
        }

        private static Object runLong(
                int config, int extraOps, long[] extraLits, long[] data, int off, int n,
                com.mezze.datastructures.list.MezzeList<?> cells,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                Node node, InlinedLoopConditionProfile loopProfile) {
            // Unpack config — each field is PE-constant.
            int sinkKind      = config & 0xF;
            int mapOp         = ((config >> 4) & 0xF) - 1;
            int filterPreOp   = ((config >> 8) & 0xF) - 1;
            int filterCmpOp   = ((config >> 12) & 0xF) - 1;
            int sinkPredPreOp = ((config >> 16) & 0xF) - 1;
            int sinkPredCmpOp = ((config >> 20) & 0xF) - 1;
            int foldOp        = ((config >> 24) & 0xF) - 1;
            boolean selfMap   = (config & (1 << 28)) != 0;
            boolean fromArray = cells == null;

            // Take stage: clamp iteration count to takeLimit.
            boolean hasTake = (config & (1 << 30)) != 0;
            if (fromArray && hasTake) n = (int) Math.min(n, takeLimit);

            boolean filterFirst = (config & (1 << 29)) != 0;

            // ── SIMD fast path for SUM/COUNT/REDUCE on materialized long[] ──
            // Gated off on SVM and when jdk.incubator.vector is absent.
            if (fromArray
                    && FlpSimd.AVAILABLE
                    && n >= FlpSimd.SIMD_THRESHOLD
                    && ((sinkKind == FLP_SINK_SUM || sinkKind == FLP_SINK_COUNT
                         || sinkKind == FLP_SINK_REDUCE)
                        // A SHORT-CIRCUIT sink vectorises too: compare a
                        // vector of lanes and test the mask. `any` is
                        // anyTrue, `all` is "no surviving lane fails", `find`
                        // takes firstTrue — and lanes ascend, so the lowest
                        // set lane is the first match in SOURCE order.
                        //
                        // These were excluded, so a chain under `any` ran the
                        // scalar loop while the same walk under a `fold`
                        // vectorised: 477 ps/elem against 81 for a filter+fold
                        // doing MORE work. The win is in the walk, not the
                        // exit — a predicate matching at element 0 returns
                        // immediately either way.
                        || sinkKind == FLP_SINK_ANY || sinkKind == FLP_SINK_ALL
                        || sinkKind == FLP_SINK_FIND || sinkKind == FLP_SINK_NONE)
                    // Still required for the ACCUMULATING sinks, which have no
                    // sink predicate of their own and never had one here.
                    && (sinkPredCmpOp < 0
                        || sinkKind == FLP_SINK_ANY || sinkKind == FLP_SINK_ALL
                        || sinkKind == FLP_SINK_FIND || sinkKind == FLP_SINK_NONE)
                    // No divide, and no remainder except by a power of two: see
                    // FlpSimd.vectorisable for what the vector path costs otherwise.
                    && FlpSimd.vectorisable(mapOp, mapOperand, selfMap, extraOps, extraLits,
                            filterPreOp, filterPreRhs, foldOp, sinkPredPreOp, sinkPredPreRhs)) {
                Object simd = FlpSimd.flpArraySimd(data, off, n, sinkKind,
                        mapOp, mapOperand, selfMap, extraOps, extraLits,
                        filterPreOp, filterPreRhs, filterCmpOp, filterCmpRhs,
                        foldOp, foldInit, filterFirst,
                        sinkPredPreOp, sinkPredPreRhs, sinkPredCmpOp, sinkPredCmpRhs);
                if (simd != FlpSimd.UNPROVEN) return simd;   // else: the exact scalar loop below
            }

            long acc = foldInit;
            boolean found = false;
            long foundVal = 0;

            // Reduce sink: init from first post-filter/map element inside the loop.
            boolean reduceNeedInit = sinkKind == FLP_SINK_REDUCE;
            if (reduceNeedInit && fromArray && n == 0) return flpResultReduceEmpty();

            // Materialize sinks: pre-allocate to source size, fill, trim.
            long[] matData = null;
            int matCount = 0;
            if (sinkKind == FLP_SINK_TO_SEQ || sinkKind == FLP_SINK_TO_LIST) {
                matData = new long[n > 0 ? n : 0];
            }

            if (fromArray) loopProfile.profileCounted(node, n);
            com.mezze.datastructures.list.MezzeList<?> cursor = cells;
            int i = 0;
            while (true) {
                long v;
                if (fromArray) {
                    if (!loopProfile.inject(node, i < n)) break;
                    v = data[off + i];
                } else {
                    if (i >= n) break;
                    if (cursor instanceof com.mezze.datastructures.list.MezzeLongCons cell) {
                        v = cell.headLong();
                        cursor = cell.tail();
                    } else if (cursor instanceof com.mezze.datastructures.list.MezzeNil<?>) {
                        break;
                    } else {
                        throw notLongCells(cursor);
                    }
                }
                i++;

                // ── Filter-first path ──
                if (filterFirst && filterCmpOp >= 0) {
                    long fv = filterPreOp >= 0
                            ? flpOp(filterPreOp, v, filterPreRhs) : v;
                    if (!flpCmp(filterCmpOp, fv, filterCmpRhs)) continue;
                }

                // ── Map stage ──
                if (mapOp >= 0) v = flpOp(mapOp, v, selfMap ? v : mapOperand);
                if (extraOps != 0) v = flpApplyExtraMaps(extraOps, extraLits, v);

                // ── Filter-second path ──
                if (!filterFirst && filterCmpOp >= 0) {
                    long fv = filterPreOp >= 0
                            ? flpOp(filterPreOp, v, filterPreRhs) : v;
                    if (!flpCmp(filterCmpOp, fv, filterCmpRhs)) continue;
                }

                // ── Sink ──
                if (sinkKind == FLP_SINK_SUM) {
                    acc = flpOp(foldOp, acc, v);
                } else if (sinkKind == FLP_SINK_REDUCE) {
                    if (reduceNeedInit) { acc = v; reduceNeedInit = false; }
                    else { acc = flpOp(foldOp, acc, v); }
                } else if (sinkKind == FLP_SINK_COUNT) {
                    acc++;
                } else if (sinkKind == FLP_SINK_TO_SEQ || sinkKind == FLP_SINK_TO_LIST) {
                    matData[matCount++] = v;
                } else if (sinkKind == FLP_SINK_ANY) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    } else { found = true; break; }
                } else if (sinkKind == FLP_SINK_ALL) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (!flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    }
                } else if (sinkKind == FLP_SINK_FIND) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; foundVal = v; break;
                        }
                    }
                } else if (sinkKind == FLP_SINK_NONE) {
                    // none = !any: if any element matches, result is false.
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    } else { found = true; break; }
                }
            }

            // Report loop iterations to Truffle — drives PE on SVM native.
            LoopNode.reportLoopCount(node, i);

            // ── Post-loop result ──
            if (sinkKind == FLP_SINK_REDUCE && reduceNeedInit) {
                return flpResultReduceEmpty();
            }
            if (sinkKind == FLP_SINK_TO_SEQ) {
                return FusedLongRangePipeline.flpResultToSeq(matData, matCount);
            } else if (sinkKind == FLP_SINK_TO_LIST) {
                return FusedLongRangePipeline.flpResultToList(matData, matCount);
            }
            return flpResult(sinkKind, acc, found, foundVal);
        }

        /** A non-long cell reached the long pipeline: a ROUTING defect — the
         *  emitter admits a list only on evidence its elements are Int, and every
         *  Int list is long-backed. Named here rather than truncating the walk. */
        @TruffleBoundary
        private static IllegalStateException notLongCells(Object cursor) {
            return new IllegalStateException("FusedLongPipeline: a list cell of "
                    + cursor.getClass().getSimpleName()
                    + " reached the long pipeline, which only walks MezzeLongCons cells");
        }

        @Specialization(guards = "!isLongStorage(seq)")
        @TruffleBoundary
        public static Object doFallback(
                int config, int extraOps, long[] extraLits,
                MezzeSeq<?> seq,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit) {
            // A sequence of Ints that is not long-backed — every EMPTY one built from an Object[], and one that
            // holds a GROWING Int past 64 bits. Evaluated in Int form (FlpBig), which also materialises the
            // to_seq / to_list sinks (2026-12-19: this fallback used to hand back the untouched accumulator).
            int n = seq.size();
            if ((config & (1 << 30)) != 0) n = (int) Math.min(n, takeLimit);
            return FlpBig.eval(config, extraOps, extraLits, FlpBig.ofIterator(seq.iterator(), n), mapOperand,
                    filterPreRhs, filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit);
        }

        /**
         * EXACT, for the GROWING Int (2026-12-21): overflow throws ArithmeticException (one jump-on-overflow
         * per op in compiled code), which the fused op catches to finish the work in BigInteger (flpOpBig).
         * It used to WRAP — a silent wrong answer: `go { acc * b }` to 2^100 answered 0. Division or remainder
         * by zero is the guest error, as on every other route (it leaked the host `/ by zero`).
         */
        static long flpOp(int op, long a, long b) {
            return switch (op) {
                case 0 -> Math.addExact(a, b);        // ADD
                case 1 -> Math.subtractExact(a, b);   // SUB
                case 2 -> Math.multiplyExact(a, b);   // MUL
                case 3 -> flpDiv(a, b);               // DIV
                case 4 -> flpMod(a, b);               // MOD
                default -> a;
            };
        }

        static long flpDiv(long a, long b) {
            if (b == 0) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                throw com.mezze.interpreter.values.MezzeGuestException.dividingByZero("Division");
            }
            if (a == Long.MIN_VALUE && b == -1) throw new ArithmeticException("int_min / -1 grows");
            return a / b;
        }

        static long flpMod(long a, long b) {
            if (b == 0) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                throw com.mezze.interpreter.values.MezzeGuestException.dividingByZero("Modulo");
            }
            return a % b;
        }

        /** The same op on Int values in either form (BigInts), for a fused loop that left 64 bits. */
        @TruffleBoundary
        static Object flpOpBig(int op, Object a, Object b) {
            return switch (op) {
                case 0 -> com.mezze.interpreter.values.BigInts.add(a, b);
                case 1 -> com.mezze.interpreter.values.BigInts.subtract(a, b);
                case 2 -> com.mezze.interpreter.values.BigInts.multiply(a, b);
                case 3 -> com.mezze.interpreter.values.BigInts.divide(a, b);
                case 4 -> com.mezze.interpreter.values.BigInts.remainder(a, b);
                default -> a;
            };
        }

        @TruffleBoundary
        static boolean flpCmpBig(int op, Object a, Object b) {
            int c = com.mezze.interpreter.values.BigInts.compare(a, b);
            return switch (op) {
                case 5 -> c == 0;
                case 6 -> c != 0;
                case 7 -> c < 0;
                case 8 -> c <= 0;
                case 9 -> c > 0;
                case 10 -> c >= 0;
                default -> false;
            };
        }

        static boolean flpCmp(int op, long a, long b) {
            return switch (op) {
                case 5 -> a == b;   // EQ
                case 6 -> a != b;   // NEQ
                case 7 -> a < b;    // LT
                case 8 -> a <= b;   // LE
                case 9 -> a > b;    // GT
                case 10 -> a >= b;  // GE
                default -> false;
            };
        }

        /**
         * PE-transparent result extraction. For SUM/COUNT the result is
         * just the accumulator (a long) — no reason to cross a boundary.
         * Only FIND needs @TruffleBoundary because it allocates a
         * MezzeVariant (Some/None). sinkKind is PE-constant (derived
         * from the config @ConstantOperand), so PE folds the switch and
         * the FIND branch is dead-code-eliminated for sum/count/any/all.
         */
        static Object flpResult(int sinkKind,
                long acc, boolean found, long foundVal) {
            if (sinkKind == FLP_SINK_SUM || sinkKind == FLP_SINK_COUNT) {
                return acc;
            } else if (sinkKind == FLP_SINK_REDUCE) {
                return flpResultReduceSome(acc);
            } else if (sinkKind == FLP_SINK_ANY) {
                return found;
            } else if (sinkKind == FLP_SINK_ALL) {
                return !found;
            } else if (sinkKind == FLP_SINK_NONE) {
                return !found;  // none = !any: found means a match exists → result is false
            } else if (sinkKind == FLP_SINK_FIND) {
                return flpResultFind(found, foundVal);
            }
            return acc;
        }

        private static Object flpResultFind(boolean found, long foundVal) {
            return found ? MezzeVariant.some(foundVal) : MezzeVariant.none();
        }

        static Object flpResultReduceEmpty() {
            return MezzeVariant.none();
        }

        private static Object flpResultReduceSome(long acc) {
            return MezzeVariant.some(acc);
        }

        /**
         * THE GROWING Int: an operand that grew past 64 bits — `seq::contains { x = int_max + 1 }` makes the
         * comparison value one — matches none of the long-typed forms above. The chain runs in Int form.
         */
        @Specialization
        @TruffleBoundary
        public static Object doBigOperand(
                int config, int extraOps, long[] extraLits,
                Object source,
                Object mapOperand, Object filterPreRhs,
                Object filterCmpRhs, Object sinkPredPreRhs,
                Object sinkPredCmpRhs, Object foldInit,
                Object takeLimit) {
            java.util.Iterator<?> it;
            int n;
            if (source instanceof MezzeSeq<?> seq) {
                it = seq.iterator();
                n = seq.size();
            } else {
                com.mezze.datastructures.list.MezzeList<?> list = (com.mezze.datastructures.list.MezzeList<?>) source;
                it = list.iterator();
                n = Integer.MAX_VALUE;
            }
            if ((config & (1 << 30)) != 0) n = (int) Math.min(n, com.mezze.interpreter.values.BigInts.sat(takeLimit));
            return FlpBig.eval(config, extraOps, extraLits, FlpBig.ofIterator(it, n), mapOperand,
                    filterPreRhs, filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit);
        }

        public static boolean isLongStorage(MezzeSeq<?> seq) {
            return seq.getStorage() instanceof com.mezze.datastructures.seq.LongSeqStorage;
        }
    }

    // ── Fused Long Range Pipeline: range(start, end) with inline ops, no seq allocation ──

    /**
     * Whether a collection stores its elements as longs: a List of
     * {@code MezzeLongCons} cells (or the empty list), or a Seq with long storage.
     * The run-time half of admitting a fold to {@link FusedLongPipeline} when the
     * element type is a variable — the value proves what the type could not.
     * Anything else answers false and takes the generic loop.
     */
    @Operation
    public static final class IsLongBacked {
        @Specialization
        public static boolean doLongCons(com.mezze.datastructures.list.MezzeLongCons list) {
            return true;
        }
        @Specialization
        public static boolean doNil(com.mezze.datastructures.list.MezzeNil<?> list) {
            return true;
        }
        @Specialization
        public static boolean doSeq(MezzeSeq<?> seq) {
            return FusedLongPipeline.isLongStorage(seq);
        }
        @Fallback
        public static boolean doOther(Object other) {
            return false;
        }
    }

    /**
     * Tight loop over a range [start, end) applying inline map/filter/fold
     * operations entirely in long-space.  Eliminates the seq::range
     * allocation that FusedLongPipeline requires — the loop variable IS
     * the element.
     *
     * <p>Children (in order): start, end, mapOperand, filterPreRhs,
     * filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit, takeLimit.
     *
     * <p>Config (ConstantOperand) uses the same packing as FusedLongPipeline.
     */
    @Operation
    @ConstantOperand(type = int.class)   // config: packed ops (PE constant)
    @ConstantOperand(type = int.class)   // extraOps: map stages 2..k (PE constant)
    @ConstantOperand(type = long[].class) // their literal operands
    public static final class FusedLongRangePipeline {

        @Specialization
        public static Object doRange(
                int config, int extraOps, long[] extraLits,
                long start, long end,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            try {
                return rangeLong(config, extraOps, extraLits, start, end, mapOperand, filterPreRhs,
                        filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit, takeLimit, node, loopProfile);
            } catch (ArithmeticException grows) {
                // The GROWING Int: a stage left 64 bits. Every stage is pure, so restart in BigInteger form.
                CompilerDirectives.transferToInterpreter();
                int n = (int) (end - start);
                if ((config & (1 << 30)) != 0) n = (int) Math.min(n, takeLimit);
                return FlpBig.eval(config, extraOps, extraLits, FlpBig.ofRange(start, n), mapOperand,
                        filterPreRhs, filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit);
            }
        }

        /** As FusedLongPipeline.doBigOperand: an operand (or bound) that grew past 64 bits. */
        @Specialization
        @TruffleBoundary
        public static Object doBigOperand(
                int config, int extraOps, long[] extraLits,
                Object start, Object end,
                Object mapOperand, Object filterPreRhs,
                Object filterCmpRhs, Object sinkPredPreRhs,
                Object sinkPredCmpRhs, Object foldInit,
                Object takeLimit) {
            long s = com.mezze.interpreter.values.BigInts.sat(start), e = com.mezze.interpreter.values.BigInts.sat(end);
            int n = (int) Math.max(0, Math.min(Integer.MAX_VALUE, e - s));
            if ((config & (1 << 30)) != 0) n = (int) Math.min(n, com.mezze.interpreter.values.BigInts.sat(takeLimit));
            return FlpBig.eval(config, extraOps, extraLits, FlpBig.ofRange(s, n), mapOperand,
                    filterPreRhs, filterCmpRhs, sinkPredPreRhs, sinkPredCmpRhs, foldInit);
        }

        static Object rangeLong(
                int config, int extraOps, long[] extraLits,
                long start, long end,
                long mapOperand, long filterPreRhs,
                long filterCmpRhs, long sinkPredPreRhs,
                long sinkPredCmpRhs, long foldInit,
                long takeLimit,
                Node node,
                InlinedLoopConditionProfile loopProfile) {
            // Unpack config — each field is PE-constant.
            CompilerAsserts.partialEvaluationConstant(config);
            int sinkKind      = config & 0xF;
            int mapOp         = ((config >> 4) & 0xF) - 1;
            int filterPreOp   = ((config >> 8) & 0xF) - 1;
            int filterCmpOp   = ((config >> 12) & 0xF) - 1;
            int sinkPredPreOp = ((config >> 16) & 0xF) - 1;
            int sinkPredCmpOp = ((config >> 20) & 0xF) - 1;
            int foldOp        = ((config >> 24) & 0xF) - 1;
            boolean selfMap    = (config & (1 << 28)) != 0;
            boolean filterFirst = (config & (1 << 29)) != 0;

            int n = (int) (end - start);

            // Take stage: clamp iteration count to takeLimit.
            boolean hasTake = (config & (1 << 30)) != 0;
            if (hasTake) n = (int) Math.min(n, takeLimit);

            // ── SIMD fast path for SUM/COUNT/REDUCE sinks on large ranges ──
            // Delegates to a @TruffleBoundary method that uses the Java
            // Vector API (jdk.incubator.vector) to process VECTOR_LENGTH
            // elements per cycle. The threshold matches VectorOps; below
            // it, the PE-optimized scalar loop wins on overhead.
            // Gated off on SVM and when jdk.incubator.vector is absent.
            if (FlpSimd.AVAILABLE
                    && n >= FlpSimd.SIMD_THRESHOLD
                    && ((sinkKind == FLP_SINK_SUM || sinkKind == FLP_SINK_COUNT
                         || sinkKind == FLP_SINK_REDUCE)
                        // A SHORT-CIRCUIT sink vectorises too: compare a
                        // vector of lanes and test the mask. `any` is
                        // anyTrue, `all` is "no surviving lane fails", `find`
                        // takes firstTrue — and lanes ascend, so the lowest
                        // set lane is the first match in SOURCE order.
                        //
                        // These were excluded, so a chain under `any` ran the
                        // scalar loop while the same walk under a `fold`
                        // vectorised: 477 ps/elem against 81 for a filter+fold
                        // doing MORE work. The win is in the walk, not the
                        // exit — a predicate matching at element 0 returns
                        // immediately either way.
                        || sinkKind == FLP_SINK_ANY || sinkKind == FLP_SINK_ALL
                        || sinkKind == FLP_SINK_FIND || sinkKind == FLP_SINK_NONE)
                    // Still required for the ACCUMULATING sinks, which have no
                    // sink predicate of their own and never had one here.
                    && (sinkPredCmpOp < 0
                        || sinkKind == FLP_SINK_ANY || sinkKind == FLP_SINK_ALL
                        || sinkKind == FLP_SINK_FIND || sinkKind == FLP_SINK_NONE)
                    // No divide, and no remainder except by a power of two: see
                    // FlpSimd.vectorisable for what the vector path costs otherwise.
                    && FlpSimd.vectorisable(mapOp, mapOperand, selfMap, extraOps, extraLits,
                            filterPreOp, filterPreRhs, foldOp, sinkPredPreOp, sinkPredPreRhs)) {
                Object simd = FlpSimd.flpRangeSimd(start, n, sinkKind,
                        mapOp, mapOperand, selfMap, extraOps, extraLits,
                        filterPreOp, filterPreRhs, filterCmpOp, filterCmpRhs,
                        foldOp, foldInit, filterFirst,
                        sinkPredPreOp, sinkPredPreRhs, sinkPredCmpOp, sinkPredCmpRhs);
                if (simd != FlpSimd.UNPROVEN) return simd;   // else: the exact scalar loop below
            }

            long acc = foldInit;
            boolean found = false;
            long foundVal = 0;

            // Reduce sink: init from first post-filter/map element inside the loop.
            boolean reduceNeedInit = sinkKind == FLP_SINK_REDUCE;
            if (reduceNeedInit && n == 0) return FusedLongPipeline.flpResultReduceEmpty();

            // Materialize sinks: pre-allocate array to range size (upper bound),
            // fill during loop, trim post-loop. Avoids per-element bounds checks
            // and growth copies that the generic SeqBuilder path requires.
            long[] matData = null;
            int matCount = 0;
            if (sinkKind == FLP_SINK_TO_SEQ || sinkKind == FLP_SINK_TO_LIST) {
                matData = new long[n > 0 ? n : 0];
            }

            loopProfile.profileCounted(node, n);
            for (int i = 0; loopProfile.inject(node, i < n); i++) {
                long v = start + i;

                // ── Filter-first path ──
                if (filterFirst && filterCmpOp >= 0) {
                    long fv = filterPreOp >= 0
                            ? FusedLongPipeline.flpOp(filterPreOp, v, filterPreRhs) : v;
                    if (!FusedLongPipeline.flpCmp(filterCmpOp, fv, filterCmpRhs)) continue;
                }

                // ── Map stage ──
                if (mapOp >= 0) v = FusedLongPipeline.flpOp(mapOp, v, selfMap ? v : mapOperand);
                if (extraOps != 0) v = flpApplyExtraMaps(extraOps, extraLits, v);

                // ── Filter-second path ──
                if (!filterFirst && filterCmpOp >= 0) {
                    long fv = filterPreOp >= 0
                            ? FusedLongPipeline.flpOp(filterPreOp, v, filterPreRhs) : v;
                    if (!FusedLongPipeline.flpCmp(filterCmpOp, fv, filterCmpRhs)) continue;
                }

                // ── Sink ──
                if (sinkKind == FLP_SINK_SUM) {
                    acc = FusedLongPipeline.flpOp(foldOp, acc, v);
                } else if (sinkKind == FLP_SINK_REDUCE) {
                    if (reduceNeedInit) { acc = v; reduceNeedInit = false; }
                    else { acc = FusedLongPipeline.flpOp(foldOp, acc, v); }
                } else if (sinkKind == FLP_SINK_COUNT) {
                    acc++;
                } else if (sinkKind == FLP_SINK_TO_SEQ || sinkKind == FLP_SINK_TO_LIST) {
                    matData[matCount++] = v;
                } else if (sinkKind == FLP_SINK_ANY) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? FusedLongPipeline.flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (FusedLongPipeline.flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    } else { found = true; break; }
                } else if (sinkKind == FLP_SINK_ALL) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? FusedLongPipeline.flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (!FusedLongPipeline.flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    }
                } else if (sinkKind == FLP_SINK_FIND) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? FusedLongPipeline.flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (FusedLongPipeline.flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; foundVal = v; break;
                        }
                    }
                } else if (sinkKind == FLP_SINK_NONE) {
                    if (sinkPredCmpOp >= 0) {
                        long sv = sinkPredPreOp >= 0
                                ? FusedLongPipeline.flpOp(sinkPredPreOp, v, sinkPredPreRhs) : v;
                        if (FusedLongPipeline.flpCmp(sinkPredCmpOp, sv, sinkPredCmpRhs)) {
                            found = true; break;
                        }
                    } else { found = true; break; }
                }
            }

            // Report loop iterations to Truffle — drives PE on SVM native.
            LoopNode.reportLoopCount(node, n);

            // ── Post-loop result ──
            if (sinkKind == FLP_SINK_REDUCE && reduceNeedInit) {
                return FusedLongPipeline.flpResultReduceEmpty();
            }
            if (sinkKind == FLP_SINK_TO_SEQ) {
                return flpResultToSeq(matData, matCount);
            } else if (sinkKind == FLP_SINK_TO_LIST) {
                return flpResultToList(matData, matCount);
            }
            return FusedLongPipeline.flpResult(sinkKind, acc, found, foundVal);
        }

        /** Materialize a long[] into a MezzeSeq with LongSeqStorage. */
        @TruffleBoundary
        private static Object flpResultToSeq(long[] data, int count) {
            if (count == 0) return MezzeSeq.empty();
            // No trim. The buffer was sized to the SOURCE and filled to `count`,
            // and nothing else references it, so the storage takes it as a
            // prefix -- see LongSeqStorage.ofPrefix for why that is sound and
            // what the copy used to cost.
            return MezzeSeq.fromStorage(
                    com.mezze.datastructures.seq.LongSeqStorage.ofPrefix(data, count));
        }

        /** Materialize a long[] into a MezzeList. */
        @TruffleBoundary
        private static Object flpResultToList(long[] data, int count) {
            if (count == 0) return com.mezze.datastructures.list.MezzeList.empty();
            Object[] boxed = new Object[count];
            for (int i = 0; i < count; i++) boxed[i] = data[i];
            return com.mezze.datastructures.list.MezzeList.of(boxed);
        }
    }

    // ── Fused tail-loop constants ──
    // Op encoding (same as FLP): ADD=0, SUB=1, MUL=2, DIV=3, MOD=4
    // Cmp encoding (same as FLP): EQ=5, NEQ=6, LT=7, LE=8, GT=9, GE=10
    // Identity (no update): -1
    //
    // Config packing for FusedLongTailLoop:
    //   bits 0-3:   condCmpOp      (cmp op for loop condition)
    //   bit  4:     condOnP0       (1 = compare p0, 0 = compare p1)
    //   bits 5-8:   p0UpdateOp     (arith op for p0, +1 bias: 0=identity)
    //   bits 9-12:  p1UpdateOp     (arith op for p1, +1 bias: 0=identity)
    //   bits 13-14: resultIdx      (which param to return: 0=p0, 1=p1)
    //   bit  15:    p0RhsIsOtherP  (1 = p0 update rhs is p1 instead of literal)
    //   bit  16:    p1RhsIsOtherP  (1 = p1 update rhs is p0 instead of literal)

    static int fltlPack(int condCmpOp, boolean condOnP0,
                        int p0Op, int p1Op,
                        int resultIdx,
                        boolean p0RhsOther, boolean p1RhsOther) {
        return (condCmpOp & 0xF)
             | ((condOnP0 ? 1 : 0) << 4)
             | (((p0Op + 1) & 0xF) << 5)
             | (((p1Op + 1) & 0xF) << 9)
             | ((resultIdx & 0x3) << 13)
             | ((p0RhsOther ? 1 : 0) << 15)
             | ((p1RhsOther ? 1 : 0) << 16);
    }

    /**
     * True iff every value is a boxed `long`. The entry guard for the fused tail loops,
     * which are one `long` specialization each and have no way to run on anything else:
     * a parameter that a loop merely carries can be a Str, a record, a Float, and the
     * matcher that chose the fused form looked only at the loop's shape. Evaluated once
     * per call of the loop, never per iteration.
     */
    @Operation
    public static final class AllLongs {
        @Specialization
        @com.oracle.truffle.api.nodes.ExplodeLoop
        public static boolean doIt(@Variadic Object[] values) {
            for (int i = 0; i < values.length; i++) {
                if (!(values[i] instanceof Long)) return false;
            }
            return true;
        }
    }

    /**
     * Fused two-parameter long tail-loop — compiles the common pattern:
     * <pre>
     *   let f = { p0, p1 } ->
     *     if p0 cmpOp condRhs
     *       then resultParam
     *       else f { p0 = p0 op0 rhs0, p1 = p1 op1 rhs1 }
     * </pre>
     * into a single BDSL operation with a tight Java while loop.
     * Eliminates all per-iteration BDSL dispatch, frame slot reads/writes,
     * and temp-variable overhead from stlEmitParamUpdate.
     *
     * <p>Children (in order): p0Init, p1Init, condRhs, p0UpdateRhs, p1UpdateRhs.
     * Config encodes the comparison op, update ops, and result index.
     */
    @Operation
    @ConstantOperand(type = int.class)  // config: packed ops (PE constant)
    public static final class FusedLongTailLoop {

        @Specialization
        public static Object doLoop(
                int config,
                long p0Init, long p1Init,
                long condRhs, long p0Rhs, long p1Rhs,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            CompilerAsserts.partialEvaluationConstant(config);
            int condCmpOp    = config & 0xF;
            boolean condOnP0 = (config & (1 << 4)) != 0;
            int p0Op         = ((config >> 5) & 0xF) - 1;
            int p1Op         = ((config >> 9) & 0xF) - 1;
            int resultIdx    = (config >> 13) & 0x3;
            boolean p0Other  = (config & (1 << 15)) != 0;
            boolean p1Other  = (config & (1 << 16)) != 0;

            long p0 = p0Init, p1 = p1Init;
            int count = 0;

            // Loop while the condition is NOT met (the condition triggers
            // the base case, so we loop while it's false).
            try {
                while (loopProfile.inject(node,
                        !FusedLongPipeline.flpCmp(condCmpOp,
                                condOnP0 ? p0 : p1, condRhs))) {
                    long newP0 = p0Op >= 0
                            ? FusedLongPipeline.flpOp(p0Op, p0, p0Other ? p1 : p0Rhs)
                            : p0;
                    long newP1 = p1Op >= 0
                            ? FusedLongPipeline.flpOp(p1Op, p1, p1Other ? p0 : p1Rhs)
                            : p1;
                    p0 = newP0;
                    p1 = newP1;
                    count++;
                }
            } catch (ArithmeticException grows) {
                // The GROWING Int: an update left 64 bits. Finish from THIS iteration's state (the
                // values before the failing update — pure arithmetic, so nothing is repeated) in BigInteger.
                CompilerDirectives.transferToInterpreter();
                return big(config, p0, p1, condRhs, p0Rhs, p1Rhs);
            }
            LoopNode.reportLoopCount(node, count);

            return resultIdx == 0 ? p0 : p1;
        }

        @TruffleBoundary
        static Object big(int config, Object p0, Object p1, long condRhs, long p0Rhs, long p1Rhs) {
            int condCmpOp    = config & 0xF;
            boolean condOnP0 = (config & (1 << 4)) != 0;
            int p0Op         = ((config >> 5) & 0xF) - 1;
            int p1Op         = ((config >> 9) & 0xF) - 1;
            int resultIdx    = (config >> 13) & 0x3;
            boolean p0Other  = (config & (1 << 15)) != 0;
            boolean p1Other  = (config & (1 << 16)) != 0;
            while (!FusedLongPipeline.flpCmpBig(condCmpOp, condOnP0 ? p0 : p1, condRhs)) {
                Object newP0 = p0Op >= 0 ? FusedLongPipeline.flpOpBig(p0Op, p0, p0Other ? p1 : (Object) p0Rhs) : p0;
                Object newP1 = p1Op >= 0 ? FusedLongPipeline.flpOpBig(p1Op, p1, p1Other ? p0 : (Object) p1Rhs) : p1;
                p0 = newP0;
                p1 = newP1;
            }
            return resultIdx == 0 ? p0 : p1;
        }
    }

    // Config packing for FusedLongTailLoop3P:
    //   bits 0-3:   condCmpOp   (cmp op for the loop condition)
    //   bits 4-5:   condOnIdx   (which param the condition compares: 0/1/2)
    //   bits 6-9:   p0UpdateOp  (arith op, +1 bias: 0 = identity)
    //   bits 10-13: p1UpdateOp
    //   bits 14-17: p2UpdateOp
    //   bits 18-19: resultIdx   (which param the base case returns)
    //   bits 20-21: p0RhsSrc    (0 = literal child, else param index + 1)
    //   bits 22-23: p1RhsSrc
    //   bits 24-25: p2RhsSrc
    //
    // WHY RhsSrc IS TWO BITS AND NOT A FLAG. The 2-param packing above uses a
    // single `pNRhsIsOtherP` bit, which works only because with two params
    // "the other one" is unambiguous. With three it has to NAME the source, or
    // `acc = acc + k` and `acc = acc + n` pack identically and the loop
    // silently computes the wrong one.

    static int fltlPack3(int condCmpOp, int condOnIdx,
                         int p0Op, int p1Op, int p2Op,
                         int resultIdx,
                         int p0RhsSrc, int p1RhsSrc, int p2RhsSrc) {
        return (condCmpOp & 0xF)
             | ((condOnIdx & 0x3) << 4)
             | (((p0Op + 1) & 0xF) << 6)
             | (((p1Op + 1) & 0xF) << 10)
             | (((p2Op + 1) & 0xF) << 14)
             | ((resultIdx & 0x3) << 18)
             | ((p0RhsSrc & 0x3) << 20)
             | ((p1RhsSrc & 0x3) << 22)
             | ((p2RhsSrc & 0x3) << 24);
    }

    /** Right-hand operand for one param update: a literal, or another param. */
    private static long fltl3Rhs(int src, long lit, long p0, long p1, long p2) {
        switch (src) {
            case 1: return p0;
            case 2: return p1;
            case 3: return p2;
            default: return lit;
        }
    }

    /**
     * Fused THREE-parameter long tail-loop. Same shape as
     * {@link FusedLongTailLoop}, one parameter wider:
     * <pre>
     *   let f = { p0, p1, p2 } ->
     *     if pK cmpOp condRhs
     *       then resultParam
     *       else f { p0 = p0 op0 rhs0, p1 = p1 op1 rhs1, p2 = p2 op2 rhs2 }
     * </pre>
     *
     * WHY A THIRD HAND-WRITTEN ARITY RATHER THAN ONE VARIADIC OPERATION.
     * `@Variadic Object[]` allocates a fresh array per execution — the record
     * operation in this file says so in its own comment — and an Object[] would
     * re-box the longs this operation exists to keep unboxed. So the arity is
     * specialised, which is the same reason CallDirect1/2/3 are separate.
     *
     * WHY IT IS WORTH IT, MEASURED: a 3-param tail loop with ordinary direct
     * arithmetic and no closure anywhere cost 34 ns/iter against 0.45 for the
     * identical 2-param loop, purely because the tiers stopped at two and it
     * fell through to the BDSL loop. `bench/cases/dispatch_probe` carries that
     * comparison as `via_3p` against `direct`.
     *
     * <p>Children (in order): p0Init, p1Init, p2Init, condRhs, p0UpdateRhs,
     * p1UpdateRhs, p2UpdateRhs.
     */
    @Operation
    @ConstantOperand(type = int.class)  // config: packed ops (PE constant)
    public static final class FusedLongTailLoop3P {

        @Specialization
        public static Object doLoop(
                int config,
                long p0Init, long p1Init, long p2Init,
                long condRhs, long p0Rhs, long p1Rhs, long p2Rhs,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            CompilerAsserts.partialEvaluationConstant(config);
            int condCmpOp = config & 0xF;
            int condOnIdx = (config >> 4) & 0x3;
            int p0Op      = ((config >> 6) & 0xF) - 1;
            int p1Op      = ((config >> 10) & 0xF) - 1;
            int p2Op      = ((config >> 14) & 0xF) - 1;
            int resultIdx = (config >> 18) & 0x3;
            int p0Src     = (config >> 20) & 0x3;
            int p1Src     = (config >> 22) & 0x3;
            int p2Src     = (config >> 24) & 0x3;

            long p0 = p0Init, p1 = p1Init, p2 = p2Init;
            int count = 0;

            // Loop while the condition is NOT met: the condition triggers the
            // base case, exactly as in the 2-param operation.
            try {
                while (loopProfile.inject(node,
                        !FusedLongPipeline.flpCmp(condCmpOp,
                                condOnIdx == 0 ? p0 : condOnIdx == 1 ? p1 : p2,
                                condRhs))) {
                    // All three new values are computed from the OLD ones before
                    // any is stored, so `p1 = p1 + p0` sees the old p0 — the same
                    // rule the 2-param operation follows.
                    long newP0 = p0Op >= 0
                            ? FusedLongPipeline.flpOp(p0Op, p0, fltl3Rhs(p0Src, p0Rhs, p0, p1, p2))
                            : p0;
                    long newP1 = p1Op >= 0
                            ? FusedLongPipeline.flpOp(p1Op, p1, fltl3Rhs(p1Src, p1Rhs, p0, p1, p2))
                            : p1;
                    long newP2 = p2Op >= 0
                            ? FusedLongPipeline.flpOp(p2Op, p2, fltl3Rhs(p2Src, p2Rhs, p0, p1, p2))
                            : p2;
                    p0 = newP0;
                    p1 = newP1;
                    p2 = newP2;
                    count++;
                }
            } catch (ArithmeticException grows) {
                // The GROWING Int — see FusedLongTailLoop: finish from this iteration's state in BigInteger.
                CompilerDirectives.transferToInterpreter();
                return big(config, p0, p1, p2, condRhs, p0Rhs, p1Rhs, p2Rhs);
            }
            LoopNode.reportLoopCount(node, count);

            return resultIdx == 0 ? p0 : resultIdx == 1 ? p1 : p2;
        }

        private static Object rhs(int src, long lit, Object p0, Object p1, Object p2) {
            switch (src) {
                case 1: return p0;
                case 2: return p1;
                case 3: return p2;
                default: return lit;
            }
        }

        @TruffleBoundary
        static Object big(int config, Object p0, Object p1, Object p2, long condRhs, long p0Rhs, long p1Rhs, long p2Rhs) {
            int condCmpOp = config & 0xF;
            int condOnIdx = (config >> 4) & 0x3;
            int p0Op      = ((config >> 6) & 0xF) - 1;
            int p1Op      = ((config >> 10) & 0xF) - 1;
            int p2Op      = ((config >> 14) & 0xF) - 1;
            int resultIdx = (config >> 18) & 0x3;
            int p0Src     = (config >> 20) & 0x3;
            int p1Src     = (config >> 22) & 0x3;
            int p2Src     = (config >> 24) & 0x3;
            while (!FusedLongPipeline.flpCmpBig(condCmpOp, condOnIdx == 0 ? p0 : condOnIdx == 1 ? p1 : p2, condRhs)) {
                Object n0 = p0Op >= 0 ? FusedLongPipeline.flpOpBig(p0Op, p0, rhs(p0Src, p0Rhs, p0, p1, p2)) : p0;
                Object n1 = p1Op >= 0 ? FusedLongPipeline.flpOpBig(p1Op, p1, rhs(p1Src, p1Rhs, p0, p1, p2)) : p1;
                Object n2 = p2Op >= 0 ? FusedLongPipeline.flpOpBig(p2Op, p2, rhs(p2Src, p2Rhs, p0, p1, p2)) : p2;
                p0 = n0; p1 = n1; p2 = n2;
            }
            return resultIdx == 0 ? p0 : resultIdx == 1 ? p1 : p2;
        }
    }

    // Config packing for FusedLongTailLoop1P:
    //   bits 0-3:   condCmpOp      (cmp op for loop condition)
    //   bits 4-7:   p0UpdateOp     (arith op for p0, +1 bias: 0=identity)
    //   bit  8:     resultIsParam  (1=return p0, 0=return baseResult child)

    static int fltl1pPack(int condCmpOp, int p0Op, boolean resultIsParam) {
        return (condCmpOp & 0xF)
             | (((p0Op + 1) & 0xF) << 4)
             | ((resultIsParam ? 1 : 0) << 8);
    }

    /**
     * Fused single-parameter long tail-loop — compiles the common pattern:
     * <pre>
     *   let f = { n } ->
     *     if n cmpOp condRhs
     *       then baseResult       (literal or n)
     *       else f { n = n op rhs }
     * </pre>
     * into a single BDSL operation with a tight Java while loop.
     * Handles 1-param tail-recursive functions (e.g. countdown, collatz).
     *
     * <p>Children (in order): p0Init, condRhs, p0UpdateRhs, baseResult.
     * Config encodes the comparison op, update op, and whether the result
     * is the final param value or the base literal.
     */
    @Operation
    @ConstantOperand(type = int.class)  // config: packed ops (PE constant)
    public static final class FusedLongTailLoop1P {

        @Specialization
        public static Object doLoop(
                int config,
                long p0Init,
                long condRhs, long p0Rhs,
                long baseResult,
                @Bind Node node,
                @Cached InlinedLoopConditionProfile loopProfile) {
            CompilerAsserts.partialEvaluationConstant(config);
            int condCmpOp       = config & 0xF;
            int p0Op            = ((config >> 4) & 0xF) - 1;
            boolean resultParam = (config & (1 << 8)) != 0;

            long p0 = p0Init;
            int count = 0;

            try {
                while (loopProfile.inject(node,
                        !FusedLongPipeline.flpCmp(condCmpOp, p0, condRhs))) {
                    p0 = p0Op >= 0
                            ? FusedLongPipeline.flpOp(p0Op, p0, p0Rhs)
                            : p0;
                    count++;
                }
            } catch (ArithmeticException grows) {
                // The GROWING Int — see FusedLongTailLoop: finish from this iteration's state in BigInteger.
                CompilerDirectives.transferToInterpreter();
                return big(config, p0, condRhs, p0Rhs, baseResult);
            }
            LoopNode.reportLoopCount(node, count);

            return resultParam ? p0 : baseResult;
        }

        @TruffleBoundary
        static Object big(int config, Object p0, long condRhs, long p0Rhs, long baseResult) {
            int condCmpOp       = config & 0xF;
            int p0Op            = ((config >> 4) & 0xF) - 1;
            boolean resultParam = (config & (1 << 8)) != 0;
            while (!FusedLongPipeline.flpCmpBig(condCmpOp, p0, condRhs)) {
                p0 = p0Op >= 0 ? FusedLongPipeline.flpOpBig(p0Op, p0, p0Rhs) : p0;
            }
            return resultParam ? p0 : baseResult;
        }
    }

    /** Convert a MezzeList to Object[] for indexed iteration in fused loops.
     *  Single O(n) pass — the resulting array supports O(1) SeqGet access. */
    @Operation
    public static final class ListToArray {
        @Specialization
        public static Object[] doList(com.mezze.datastructures.list.MezzeList<?> list) {
            return list.toArray();
        }
    }

    // ===== Cons-cell traversal ops for list-source fused loops =====
    // These avoid the O(n) ListToArray conversion by walking the list
    // in place: cursor = list; while (!isEmpty(cursor)) { x = head(cursor); cursor = tail(cursor); }

    /** Test whether a MezzeList cursor is empty (Nil).
     *  Specialized on Cons → constant false for JIT devirtualization.
     *
     *  TOTAL over the four backings: this and
     *  {@link ListHead} are the GENERIC traversal, so they answer for whatever the
     *  list is made of. {@code MezzeDoubleCons} was missing from both until S-12,
     *  which made a `List Float` untraversable — the generic fused loop, the very
     *  path a non-long list is supposed to fall back to, died with
     *  `UnsupportedSpecializationException: ListIsEmpty_Node: [MezzeDoubleCons]`.
     *  It is the newest backing and three of these ops never grew to include it;
     *  {@link ListTail} escaped only because it carries a {@code MezzeList}
     *  catch-all. */
    @Operation
    public static final class ListIsEmpty {
        @Specialization
        public static boolean doCons(com.mezze.datastructures.list.MezzeCons<?> list) {
            return false;
        }
        @Specialization
        public static boolean doLongCons(com.mezze.datastructures.list.MezzeLongCons list) {
            return false;
        }
        @Specialization
        public static boolean doDoubleCons(com.mezze.datastructures.list.MezzeDoubleCons list) {
            return false;
        }
        @Specialization
        public static boolean doNil(com.mezze.datastructures.list.MezzeNil<?> list) {
            return true;
        }
    }


    // ── Chunked cursor: the fused loop's source for a deque, set or sorted set (SourceIR.RawCursor) ──
    // The loop pulls elements from a small buffer; only a REFILL crosses a boundary (one Iterator walk per
    // chunk), so the sink's callbacks are inlined in the compiled loop and an early exit wastes at most the
    // rest of one chunk. Chunks grow 16 -> 512 so a short-circuit near the front reads little and a full
    // walk amortises the boundary. 2026-12-23.
    public static final class FusedCursor {
        private final java.util.Iterator<?> it;
        // Raw longs when the iterator can give them (LongChunkFill: a set of Ints' trie), else objects.
        private final com.mezze.datastructures.util.LongChunkFill longs;
        // A MAP's entries: keys in buf, values in vbuf, filled together (PAIR cursor, 2026-12-24).
        private final com.mezze.datastructures.util.PairChunkFill pairs;
        // An Int -> Int map's entries unboxed (LongPairChunkFill): keys in lbuf, values in lvbuf. Dropped to the
        // boxed pair path for good the first time the storage reaches a node of boxed values.
        private com.mezze.datastructures.util.LongPairChunkFill longPairs;
        private long[] lvbuf;
        private Object[] buf;
        private Object[] vbuf;
        private long[] lbuf;
        private int pos;
        private int len;

        FusedCursor(java.util.Iterator<?> it) {
            this.it = it;
            this.pairs = null;
            this.longs = it instanceof com.mezze.datastructures.util.LongChunkFill l ? l : null;
            if (longs != null) lbuf = new long[16]; else buf = new Object[16];
        }

        FusedCursor(com.mezze.datastructures.util.PairChunkFill pairs) {
            this.it = null;
            this.longs = null;
            this.pairs = pairs;
            if (pairs instanceof com.mezze.datastructures.util.LongPairChunkFill lp) {
                longPairs = lp;
                lbuf = new long[16];
                lvbuf = new long[16];
            } else {
                buf = new Object[16];
                vbuf = new Object[16];
            }
        }

        @TruffleBoundary
        private boolean refill() {
            if (longPairs != null) {
                if (len == lbuf.length && lbuf.length < 512) {
                    lbuf = new long[lbuf.length * 2];
                    lvbuf = new long[lvbuf.length * 2];
                }
                int n = longPairs.fillLongPairs(lbuf, lvbuf);
                if (n >= 0) {
                    len = n;
                    pos = 0;
                    return n > 0;
                }
                longPairs = null;      // a node of boxed values: the rest of the walk is boxed
                lbuf = null;
                lvbuf = null;
                buf = new Object[16];
                vbuf = new Object[16];
                len = 0;
            }
            if (pairs != null) {
                if (len == buf.length && buf.length < 512) {
                    buf = new Object[buf.length * 2];
                    vbuf = new Object[vbuf.length * 2];
                }
                len = pairs.fillPairs(buf, vbuf);
                pos = 0;
                return len > 0;
            }
            if (longs != null) {
                if (len == lbuf.length && lbuf.length < 512) lbuf = new long[lbuf.length * 2];
                len = longs.fillLongs(lbuf);
                pos = 0;
                return len > 0;
            }
            if (len == buf.length && buf.length < 512) buf = new Object[buf.length * 2];
            int n = 0;
            Object[] b = buf;
            if (it instanceof com.mezze.datastructures.util.ChunkFill cf) {
                n = cf.fill(b);
            } else {
                while (n < b.length && it.hasNext()) b[n++] = it.next();
            }
            pos = 0;
            len = n;
            return n > 0;
        }

        boolean hasNext() {
            return pos < len || refill();
        }

        boolean isLong() {
            return lbuf != null;
        }

        long nextLong() {
            return lbuf[pos++];
        }

        Object next() {
            return buf[pos++];
        }

        /** The value of the entry the last next() returned (a pair cursor). */
        Object value() {
            return vbuf[pos - 1];
        }

        boolean isLongValues() {
            return lvbuf != null;
        }

        long longValue() {
            return lvbuf[pos - 1];
        }
    }

    @Operation
    public static final class CursorOpenPairs {
        @Specialization
        public static FusedCursor doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m) {
            return new FusedCursor(pairsOf(m));
        }

        @TruffleBoundary
        static com.mezze.datastructures.util.PairChunkFill pairsOf(com.mezze.datastructures.map.MezzeMap<?, ?> m) {
            return m.pairChunks();
        }
    }

    @Operation
    public static final class CursorValue {
        @Specialization(guards = "c.isLongValues()")
        public static long doLong(FusedCursor c) {
            return c.longValue();
        }

        @Specialization(guards = "!c.isLongValues()")
        public static Object doObject(FusedCursor c) {
            return c.value();
        }
    }

    @Operation
    public static final class CursorOpen {
        @Specialization
        public static FusedCursor doIterable(Iterable<?> xs) {
            return new FusedCursor(iteratorOf(xs));
        }

        @TruffleBoundary
        static java.util.Iterator<?> iteratorOf(Iterable<?> xs) {
            return xs.iterator();
        }
    }

    @Operation
    public static final class CursorHasNext {
        @Specialization
        public static boolean doCursor(FusedCursor c) {
            return c.hasNext();
        }
    }

    @Operation
    public static final class CursorNext {
        // A long cursor's element leaves this op as a primitive, so boxing elimination keeps the loop's
        // element local unboxed: boxing it here (even in compiled code) still allocated a Long per element.
        @Specialization(guards = "c.isLong()")
        public static long doLong(FusedCursor c) {
            return c.nextLong();
        }

        @Specialization(guards = "!c.isLong()")
        public static Object doObject(FusedCursor c) {
            return c.next();
        }
    }

    /** Read the head element of a non-empty MezzeList cursor.
     *  Specialized on Cons/LongCons/DoubleCons for direct field access.
     *  Total over the non-empty backings for the reason {@link ListIsEmpty} gives;
     *  `Nil` is deliberately absent, since the loop that drives this tests
     *  {@link ListIsEmpty} first and a head of nil is a defect, not an input. */
    @Operation
    public static final class ListHead {
        @Specialization
        public static Object doCons(com.mezze.datastructures.list.MezzeCons<?> list) {
            return list.head();
        }
        @Specialization
        public static Object doLongCons(com.mezze.datastructures.list.MezzeLongCons list) {
            return list.head();
        }
        @Specialization
        public static Object doDoubleCons(com.mezze.datastructures.list.MezzeDoubleCons list) {
            return list.head();
        }
    }

    /** Advance a MezzeList cursor to its tail.
     *  Specialized on Cons/LongCons/DoubleCons for direct field access.
     *  Total over the non-empty backings for the reason {@link ListIsEmpty} gives. */
    @Operation
    public static final class ListTail {
        @Specialization
        public static com.mezze.datastructures.list.MezzeList<?> doCons(com.mezze.datastructures.list.MezzeCons<?> list) {
            return list.tail();
        }
        @Specialization
        public static com.mezze.datastructures.list.MezzeList<?> doLongCons(com.mezze.datastructures.list.MezzeLongCons list) {
            return list.tail();
        }
        @Specialization
        public static com.mezze.datastructures.list.MezzeList<?> doDoubleCons(com.mezze.datastructures.list.MezzeDoubleCons list) {
            return list.tail();
        }
    }

    /** Drop N elements from the head of a seq, returning the tail. */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class SeqDrop {
        @Specialization
        public static MezzeSeq<?> doSeq(int n, MezzeSeq<?> seq) {
            return seq.drop(n);
        }
    }

    /**
     * Construct a {@link MezzeSeq} from a variadic list of element
     * values. Lowers {@link com.mezze.language.truffleir.MakeSeqIR}
     * for the no-spread case ({@code [1, 2, 3]}); spread elements
     * ({@code [x, ...rest]}) are Phase 3+.
     */
    @Operation
    public static final class MakeSeq {
        @Specialization
        public static MezzeSeq<Object> doMake(@Variadic Object[] elements) {
            if (elements.length == 0) {
                return MezzeSeq.empty();
            }
            return MezzeSeq.of(elements);
        }
    }

    /**
     * Emitted as the fall-through of a {@link com.mezze.language.truffleir.MatchIR}
     * whose last case is a variant tag (or otherwise refutable). Reached
     * only when every preceding case's tag mismatched — since the
     * typechecker guarantees exhaustive coverage, this should be dead
     * code at runtime. If a typechecker gap or unsound cast reaches it,
     * throw a RuntimeException rather than falling through to whatever
     * value the operand stack happens to hold.
     */
    @Operation
    public static final class NonExhaustiveMatch {
        @Specialization
        @TruffleBoundary
        @InliningCutoff
        public static Object doThrow(Object scrutinee) {
            String what = scrutinee == null ? "null" : scrutinee.getClass().getSimpleName()
                + (scrutinee instanceof com.mezze.interpreter.values.MezzeVariant v ? " " + v.getConstructorName() : "");
            throw new RuntimeException("Non-exhaustive match: no variant tag matched — "
                    + "typechecker exhaustiveness guarantee violated (the value was a " + what + ")");
        }
    }

    /**
     * Build a {@link com.mezze.datastructures.seq.MezzeSeq} literal that
     * contains one or more spread elements ({@code [a, ...xs, b]}).
     *
     * <p>Constant operand {@code isSpread} is a bit-packed per-slot flag
     * — bit {@code i} set means values[i] is a MezzeSeq/Object[] whose
     * elements flatten into the result; unset means values[i] contributes
     * one element as-is. Stored as {@code long} (fits ≤63 elements) to
     * keep the constant compact; larger literals fall back to a boolean[]
     * variant not yet implemented (typechecker sizes aren't near 63).
     */
    @Operation
    @ConstantOperand(type = long.class)
    public static final class MakeSeqWithSpread {
        @Specialization
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        @SuppressWarnings("unchecked")
        public static MezzeSeq<Object> doMake(long isSpreadBits, @Variadic Object[] elements) {
            // Sized exactly, in one pass, and built straight into its final array (2026-12-22): this was an
            // un-presized ArrayList filled by boxed get(j), copied out by toArray, then scanned and copied again
            // into the storage — `[...base, i]` 40 ns against 19 for seq::push (bench/cases/mechsurface k6/k10).
            // When every part is an Int — a spread over unboxed long storage, or a Long — the result is a long[]
            // with no boxing at all.
            int total = 0;
            boolean allLong = true;
            for (int i = 0; i < elements.length; i++) {
                Object v = elements[i];
                if (((isSpreadBits >>> i) & 1L) != 0L) {
                    if (v instanceof MezzeSeq<?> seq) {
                        int n = seq.size();
                        total += n;
                        if (n > 0 && !(seq.getStorage() instanceof com.mezze.datastructures.seq.LongSeqStorage)) allLong = false;
                        continue;
                    }
                    if (v instanceof Object[] arr) {
                        total += arr.length;
                        allLong = false;
                        continue;
                    }
                }
                total++;
                if (!(v instanceof Long)) allLong = false;
            }
            if (allLong) {
                long[] out = new long[total];
                int k = 0;
                for (int i = 0; i < elements.length; i++) {
                    Object v = elements[i];
                    if (((isSpreadBits >>> i) & 1L) != 0L && v instanceof MezzeSeq<?> seq) {
                        int n = seq.size();
                        if (n > 0) {
                            com.mezze.datastructures.seq.LongSeqStorage ls = (com.mezze.datastructures.seq.LongSeqStorage) seq.getStorage();
                            for (int j = 0; j < n; j++) out[k++] = ls.getLong(j);
                        }
                    } else {
                        out[k++] = (Long) v;
                    }
                }
                return (MezzeSeq<Object>) (MezzeSeq<?>) MezzeSeq.ownLongs(out);
            }
            Object[] out = new Object[total];
            int k = 0;
            for (int i = 0; i < elements.length; i++) {
                Object v = elements[i];
                if (((isSpreadBits >>> i) & 1L) != 0L) {
                    if (v instanceof MezzeSeq<?> seq) {
                        for (int j = 0, n = seq.size(); j < n; j++) out[k++] = seq.get(j);
                        continue;
                    }
                    if (v instanceof Object[] arr) {
                        System.arraycopy(arr, 0, out, k, arr.length);
                        k += arr.length;
                        continue;
                    }
                }
                out[k++] = v;
            }
            return MezzeSeq.ownArray(out);
        }
    }

    // ── Seq/List builder operations for fused materializing sinks ───────

    /**
     * Create a new mutable seq builder (backed by ArrayList) for use
     * in fused ToSeq/ToList loops. Optional size-hint parameter enables
     * pre-allocation when the output size is known (e.g. range source
     * with no filter stages). Returns raw Object to satisfy Truffle's
     * BDSL type constraints (no generics).
     */
    @Operation
    public static final class NewSeqBuilder {
        @Specialization
        @SuppressWarnings("unchecked")
        public static Object doNew(long sizeHint) {
            return new java.util.ArrayList<>(sizeHint > 0 ? (int) sizeHint : 16);
        }
    }

    /**
     * Append an element to the mutable seq builder. Returns the
     * builder itself (for balanced BDSL stack).
     */
    @Operation
    public static final class SeqBuilderAdd {
        @Specialization
        @SuppressWarnings("unchecked")
        public static Object doAdd(Object builder, Object element) {
            ((java.util.ArrayList<Object>) builder).add(element);
            return builder;
        }
    }

    /**
     * Finalize the seq builder into an immutable {@link MezzeSeq}.
     * The builder should not be used after this call.
     */
    @Operation
    public static final class SeqBuilderToSeq {
        @Specialization
        @SuppressWarnings("unchecked")
        public static MezzeSeq<Object> doFinalize(Object builder) {
            var list = (java.util.ArrayList<Object>) builder;
            if (list.isEmpty()) return MezzeSeq.empty();
            return MezzeSeq.of(list.toArray());
        }
    }

    /**
     * Finalize the seq builder into a {@link com.mezze.datastructures.list.MezzeList}.
     * The builder should not be used after this call.
     */
    @Operation
    public static final class SeqBuilderToList {
        @Specialization
        @SuppressWarnings("unchecked")
        public static Object doFinalize(Object builder) {
            var list = (java.util.ArrayList<Object>) builder;
            if (list.isEmpty()) return com.mezze.datastructures.list.MezzeList.empty();
            return com.mezze.datastructures.list.MezzeList.of(list.toArray());
        }
    }

    // ── Long-specialized seq builder for fused RangeSeq→filter→to_seq ──
    //
    // The generic SeqBuilder uses ArrayList<Object>, forcing every long
    // through autoboxing. For RangeSeq sources (which produce longs), we
    // use a long[] directly — no boxing, no GC pressure, and the result
    // lands in MezzeSeq's LongSeqStorage (unboxed).

    /**
     * Create a long[] builder with initial capacity. Returns a long[2]
     * header: [count, capacity] followed by the data array stored as a
     * two-element Object[]: {long[] data, long count}.
     */
    @Operation
    public static final class NewLongSeqBuilder {
        @Specialization
        public static Object doNew(long sizeHint) {
            int cap = sizeHint > 0 ? (int) Math.min(sizeHint, Integer.MAX_VALUE - 8) : 16;
            return new long[cap + 1]; // slot 0 = count, slots 1..cap = data
        }
    }

    /**
     * Append a long to the builder. Returns the (possibly grown) builder.
     */
    @Operation
    public static final class LongSeqBuilderAdd {
        @Specialization
        public static long[] doAdd(long[] builder, long element) {
            int count = (int) builder[0];
            if (count + 1 >= builder.length) {
                int newCap = builder.length * 2;
                long[] grown = new long[newCap];
                System.arraycopy(builder, 0, grown, 0, count + 1);
                builder = grown;
            }
            builder[count + 1] = element; // data starts at index 1
            builder[0] = count + 1;
            return builder;
        }
    }

    /**
     * Finalize long builder into a MezzeSeq with LongSeqStorage.
     */
    @Operation
    public static final class LongSeqBuilderToSeq {
        @Specialization
        public static Object doFinalize(long[] builder) {
            int count = (int) builder[0];
            if (count == 0) return MezzeSeq.empty();
            long[] data = new long[count];
            System.arraycopy(builder, 1, data, 0, count);
            return MezzeSeq.fromLongs(data);
        }
    }

    /**
     * Finalize long builder into a MezzeList.
     * Converts the unboxed long[] accumulator into a boxed Object[] for
     * {@link com.mezze.datastructures.list.MezzeList}.
     */
    @Operation
    public static final class LongSeqBuilderToList {
        @Specialization
        public static Object doFinalize(long[] builder) {
            int count = (int) builder[0];
            if (count == 0) return com.mezze.datastructures.list.MezzeList.empty();
            Object[] boxed = new Object[count];
            for (int i = 0; i < count; i++) boxed[i] = builder[i + 1];
            return com.mezze.datastructures.list.MezzeList.of(boxed);
        }
    }

    /**
     * Construct a variant with no payload (e.g. {@code None}, {@code True}).
     *
     * <p>Lowers {@link com.mezze.language.truffleir.MakeVariantIR} when
     * {@code payload == null}. Tag + tagName are baked as constant
     * operands; the tag is (re)registered in the global
     * {@link TagRegistry} at operation build time so downstream match
     * ops see a consistent int→name mapping.
     */
    @Operation
    @ConstantOperand(type = int.class)
    @ConstantOperand(type = String.class)
    public static final class MakeVariantNoPayload {
        /**
         * Return a cached singleton — no-payload variants (Nil, True, False,
         * LT, GT, EQ, …) are identity-equal by tag. Eliminates ~72 bytes
         * allocation per construction. #66.
         */
        @Specialization
        public static MezzeVariant doNoPayload(int tag, String tagName,
                @Cached(value = "createSingleton(tag, tagName)", allowUncached = true)
                    MezzeVariant singleton) {
            return singleton;
        }

        @TruffleBoundary
        static MezzeVariant createSingleton(int tag, String tagName) {
            TagRegistry registry = TagRegistry.getGlobal();
            registry.getOrCreateTag(tagName);
            return MezzeVariant.noPayload(registry, tag);
        }
    }

    /**
     * Construct a variant with a single payload value (e.g.
     * {@code Some(x)}, {@code Ok(v)}, {@code Err(e)}).
     *
     * <p>Lowers {@link com.mezze.language.truffleir.MakeVariantIR}
     * when {@code payload != null}. Payload comes from the operand
     * stack; tag + tagName are baked as constant operands.
     */
    @Operation
    @ConstantOperand(type = int.class)
    @ConstantOperand(type = String.class)
    public static final class MakeVariantSinglePayload {
        @Specialization
        public static MezzeVariant doLong(int tag, String tagName, long payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singleLongPayload(registry, tag, payload);
        }

        @Specialization
        public static MezzeVariant doDouble(int tag, String tagName, double payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singleDoublePayload(registry, tag, payload);
        }

        @Specialization(replaces = {"doLong", "doDouble"})
        public static MezzeVariant doObject(int tag, String tagName, Object payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singlePayload(registry, tag, payload);
        }

        @TruffleBoundary
        static TagRegistry ensureRegistered(String tagName) {
            TagRegistry registry = TagRegistry.getGlobal();
            registry.getOrCreateTag(tagName);
            return registry;
        }
    }

    /**
     * Fused single-field variant creation: skips {@link MakeRecord} for
     * 1-field variant payloads and stores the raw value directly in the
     * variant's typed payload slot.  The extra {@code fieldName} constant
     * operand lets {@link MezzeVariant#getPayloadValue()} lazily
     * materialize a wrapping record for cold-path consumers.
     *
     * <p>BDSL match-side uses {@link ReadVariantField} which reads the
     * raw typed payload directly — no materialization overhead.
     */
    @Operation
    @ConstantOperand(type = int.class)       // tag
    @ConstantOperand(type = String.class)    // tagName
    @ConstantOperand(type = String.class)    // fieldName
    public static final class MakeVariantSingleFieldPayload {
        @Specialization
        public static MezzeVariant doLong(int tag, String tagName, String fieldName,
                long payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singleLongPayloadFused(registry, tag, payload, fieldName);
        }

        @Specialization
        public static MezzeVariant doDouble(int tag, String tagName, String fieldName,
                double payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singleDoublePayloadFused(registry, tag, payload, fieldName);
        }

        @Specialization(replaces = {"doLong", "doDouble"})
        public static MezzeVariant doObject(int tag, String tagName, String fieldName,
                Object payload,
                @Cached(value = "ensureRegistered(tagName)", allowUncached = true)
                    TagRegistry registry) {
            return MezzeVariant.singlePayloadFused(registry, tag, payload, fieldName);
        }

        @TruffleBoundary
        static TagRegistry ensureRegistered(String tagName) {
            TagRegistry registry = TagRegistry.getGlobal();
            registry.getOrCreateTag(tagName);
            return registry;
        }
    }

    /**
     * Structural / primitive equality between two operands. Used by
     * literal patterns in match: {@code match x is 1 -> ... | _ -> ...}
     * lowers to a {@code PrimEquals(scrutinee, literal)} inside a
     * {@code Conditional} — same shape as variant-tag matching.
     *
     * <p>Specializes on {@code long==long}, {@code double==double},
     * {@code boolean==boolean}, and falls through to
     * {@link java.util.Objects#equals(Object, Object)} for reference
     * comparison (strings, chars, unit).
     */
    @Operation
    public static final class PrimEquals {
        @Specialization
        public static boolean doLong(long left, long right) {
            return left == right;
        }

        @Specialization
        public static boolean doDouble(double left, double right) {
            return left == right;
        }

        @Specialization
        public static boolean doBoolean(boolean left, boolean right) {
            return left == right;
        }

        /** String literal patterns in {@code when}: PE-transparent. #64. */
        @Specialization
        public static boolean doString(String left, String right) {
            return left.equals(right);
        }

        /**
         * Object-eq fallback for the primitive-eq operation. `@TruffleBoundary`
         * gates PE at this method, which is required for
         * {@code mez build --native}: without it, the SubstrateVM Truffle
         * feature's blocklist check follows the reachability chain
         * {@code Objects.equals → left.equals(right)} into user-defined
         * .equals implementations ({@link com.mezze.datastructures.set.MezzeSet},
         * {@link java.util.List}, etc.) that transitively reach blocklisted
         * methods like identity hashCode and HashMap.hashCode. Build fails
         * with "Blocklisted methods are reachable for runtime compilation".
         *
         * The eq compare is only used by literal-pattern match (int/str/char/unit),
         * so the object-fallback path is cold — the boundary has zero perf
         * cost on the hot paths (doLong/doDouble/doBoolean). See #402.
         */
        @Specialization(replaces = {"doLong", "doDouble", "doBoolean", "doString"})
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        @InliningCutoff
        public static boolean doObject(Object left, Object right) {
            return java.util.Objects.equals(left, right);
        }
    }

    /**
     * True iff the operand is non-null. Used by MatchStringInterp
     * emit (#360) to test whether the match succeeded (returns
     * String[] on match, null on mismatch).
     */
    @Operation
    public static final class PrimNotNull {
        @Specialization
        public static boolean doAny(Object value) {
            return value != null;
        }
    }

    /**
     * Index a {@code String[]} by a compile-time constant index. Used
     * by MatchStringInterp emit (#360) to pull captured substrings
     * out of the returned captures array into per-slot locals.
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class ArrayGetString {
        @Specialization
        public static String doGet(int index, String[] array) {
            return array[index];
        }
    }

    /**
     * Read a variant's int tag as a long for use in switch-dispatch.
     * Handles both {@link MezzeVariant} (direct tag) and native
     * {@link com.mezze.datastructures.list.MezzeList} (Nil/Cons mapping).
     *
     * <p>Used by the optimized variant-match path: the compiler reads the
     * tag once into a local, then dispatches via {@link PrimEquals} on
     * the local — giving Graal PE the canonical pattern for
     * {@code IntegerSwitchNode} folding (single value, dense int
     * constants). Eliminates N repeated tag reads from the scrutinee.
     */
    @Operation
    public static final class ReadVariantTag {
        @Specialization
        public static long doVariant(MezzeVariant variant) {
            return variant.getTag();
        }

        @Specialization
        public static long doList(com.mezze.datastructures.list.MezzeList<?> list) {
            return list.isEmpty() ? MezzeVariant.NIL_TAG : MezzeVariant.CONS_TAG;
        }

        @Specialization(guards = {"!isVariant(other)", "!isList(other)"})
        public static long doOther(Object other) {
            return -1L;
        }

        protected static boolean isVariant(Object obj) {
            return obj instanceof MezzeVariant;
        }

        protected static boolean isList(Object obj) {
            return obj instanceof com.mezze.datastructures.list.MezzeList<?>;
        }
    }

    /**
     * Compare a variant's tag against a compile-time int tag. Returns
     * true iff the operand is a {@link MezzeVariant} with matching tag.
     *
     * <p>Used to lower {@link com.mezze.language.truffleir.MatchIR}
     * for {@link com.mezze.language.truffleir.PatternIR.Variant}
     * cases — the compiler chains one of these per case guarded by an
     * {@code IfThenElse}. Wildcard cases become the final {@code else}
     * branch.
     */
    @Operation
    @ConstantOperand(type = int.class)
    @ConstantOperand(type = String.class)
    public static final class VariantTagEquals {
        @Specialization
        public static boolean doVariant(int expectedTag, String tagName, MezzeVariant variant) {
            return variant.getTag() == expectedTag;
        }

        // #384: mirror AST's MatchNode.executeListAsVariantMatchFast — native
        // MezzeList optimizations (MezzeLongCons, MezzeDoubleCons, MezzeCons,
        // MezzeNil) are pattern-matched AS the "Nil"/"Cons" variants of the
        // list ADT. Without these specializations, matching a native list
        // against `Nil -> ...` or `Cons { head, tail } -> ...` would always
        // return false and fall through to a non-exhaustive-match crash.
        @Specialization
        public static boolean doList(int expectedTag, String tagName,
                                     com.mezze.datastructures.list.MezzeList<?> list) {
            // Match on the expected TAG int (which the pattern already carries),
            // not the constructor-name spelling — consistent with doVariant above
            // and the SOME_TAG/NONE_TAG tag-based path. Tags are name-deterministic,
            // so expectedTag for a `Nil`/`Cons` pattern equals NIL_TAG/CONS_TAG.
            if (expectedTag == MezzeVariant.NIL_TAG) return list.isEmpty();
            if (expectedTag == MezzeVariant.CONS_TAG) return !list.isEmpty();
            return false;
        }

        @Specialization(guards = {"!isVariant(other)", "!isList(other)"})
        public static boolean doNonVariant(int expectedTag, String tagName, Object other) {
            return false;
        }

        protected static boolean isVariant(Object obj) {
            return obj instanceof MezzeVariant;
        }

        protected static boolean isList(Object obj) {
            return obj instanceof com.mezze.datastructures.list.MezzeList<?>;
        }
    }

    /**
     * Read the single payload value from a {@link MezzeVariant}.
     * Used for pattern-variant bindings that capture the payload:
     * {@code Some(x) -> ...} lowers to a WriteLocal on {@code x} sourced
     * from {@code UnwrapSinglePayload(scrutinee)}.
     */
    @Operation
    public static final class UnwrapSinglePayload {
        @Specialization
        public static Object doVariant(MezzeVariant variant) {
            return variant.getPayloadValue();
        }

        // #384: native MezzeList Cons acts as a variant with payload
        // {head, tail}. Called after a successful VariantTagEquals("Cons")
        // — so this only runs on non-empty lists. Materialize the payload
        // record; the caller's ReadField "head" / "tail" pulls the parts.
        @com.oracle.truffle.api.dsl.Specialization
        public static Object doList(com.mezze.datastructures.list.MezzeList<?> list) {
            return com.mezze.interpreter.values.MezzeRecord.fromFields(
                    LIST_CONS_FIELDS,
                    new Object[]{list.get(0), list.tail()});
        }
    }

    private static final String[] LIST_CONS_FIELDS = new String[]{"head", "tail"};

    /**
     * Fused single-field variant payload extraction. Combines
     * {@link UnwrapSinglePayload} + {@link ReadFieldByName} into one
     * operation for patterns like {@code Ok { val } -> val}.
     *
     * <p>Handles two payload layouts:
     * <ul>
     *   <li><b>Record payload</b>: legacy path — the variant wraps a
     *       MezzeRecord, extract the named field.</li>
     *   <li><b>Direct value</b>: optimized path — the variant stores
     *       the raw value (long, double, object) without a record
     *       wrapper; return it directly.</li>
     * </ul>
     *
     * <p>Lowers single-field {@link com.mezze.language.truffleir.PatternIR.Variant}
     * in the BytecodeCompiler, paired with the fused MakeVariantSinglePayload
     * that skips MakeRecord for 1-field payloads.
     */
    @Operation
    @ConstantOperand(type = String.class)
    public static final class ReadVariantField {
        @Specialization(guards = "isLongPayload(variant)")
        public static long doLong(String fieldName, MezzeVariant variant) {
            return variant.getLongPayload();
        }

        @Specialization(guards = "isDoublePayload(variant)")
        public static double doDouble(String fieldName, MezzeVariant variant) {
            return variant.getDoublePayload();
        }

        @Specialization(replaces = {"doLong", "doDouble"})
        public static Object doGeneric(String fieldName, MezzeVariant variant) {
            Object payload = variant.getRawPayloadValue();
            if (variant.isFused()) {
                // Fused: the raw payload IS the field value directly —
                // no wrapper record to dig into, even when the value
                // itself happens to be a MezzeRecord with a same-named
                // field (e.g. Ok { val = { val = 42 } }).
                return payload;
            }
            // Non-fused: payload is a wrapper MezzeRecord, extract the
            // named field from it.
            if (payload instanceof MezzeRecord record) {
                int idx = record.getFieldIndex(fieldName);
                if (idx >= 0) return record.getField(idx);
            }
            return payload;
        }

        // #384 for the fused read: a native MezzeList is pattern-matched AS the `Cons`
        // variant `{ head, tail }`. A pattern naming ONE field (`Cons { tail = rest, ... }`)
        // lowers to this fused read, so it must know the list too — before, only the
        // two-field spelling `{ head = _, tail = rest }` reached the list-aware path.
        @Specialization
        public static Object doList(String fieldName, com.mezze.datastructures.list.MezzeList<?> list) {
            return "head".equals(fieldName) ? list.get(0) : list.tail();
        }

        static boolean isLongPayload(MezzeVariant v) {
            return v.getPayloadType() == MezzeVariant.PayloadType.LONG;
        }

        static boolean isDoublePayload(MezzeVariant v) {
            return v.getPayloadType() == MezzeVariant.PayloadType.DOUBLE;
        }
    }

    /**
     * Extract a closure value from a captured {@link MezzeFunction}.
     *
     * <p>Used by the captured-lambda devirtualization: when a function
     * captures a lambda (e.g. {@code let go = {…} -> …mul{x}…} where
     * {@code mul} is captured), and we devirtualize the call to use
     * {@code CallDirect} instead of {@code CallIndirect}, we need to
     * extract the captured lambda's own closure values to pass as
     * arguments to the inner target.
     *
     * <p>The {@code closureValueIndex} is a {@code @ConstantOperand}
     * (PE-visible), so the array index is constant-folded. The child
     * evaluates to the {@link MezzeFunction} holding the closure values.
     */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class ReadClosureValue {
        @Specialization
        public static Object doRead(int closureValueIndex, MezzeFunction fn) {
            return fn.getClosureValues()[closureValueIndex];
        }
    }

    /**
     * String-interpolation pattern match: try to match {@code scrutinee}
     * (a Str) against a template composed of alternating literal and
     * capture parts (encoded via {@code partTypes} + {@code literals}
     * arrays, baked as compile-time constants). On match, returns the
     * captured substrings as a {@code String[]}; on mismatch, returns
     * {@code null}. Caller emits {@code beginConditional} with a null
     * check on the result to control fallthrough to the next case.
     *
     * <p>Mirrors AST's {@code MatchBranchNode.matchStringPattern}
     * (interpreter/src/main/java/com/mezze/interpreter/nodes/variant/MatchBranchNode.java:886).
     * {@code partTypes[i] == 0} → literal at {@code literals[i]},
     * {@code partTypes[i] == 1} → capture (literal slot is null).
     *
     * <p>Lowers {@link com.mezze.language.truffleir.PatternIR.StringInterp}.
     */
    @Operation
    @ConstantOperand(type = int[].class)
    @ConstantOperand(type = String[].class)
    public static final class MatchStringInterp {
        @Specialization
        @TruffleBoundary
        public static Object doMatch(int[] partTypes, String[] literals, Object scrutinee) {
            if (!(scrutinee instanceof String s)) return null;
            int captureCount = 0;
            for (int t : partTypes) if (t == 1) captureCount++;
            String[] captures = new String[captureCount];
            if (matchStringPattern(s, 0, 0, partTypes, literals, captures, 0)) {
                return captures;
            }
            return null;
        }

        private static boolean matchStringPattern(
                String input, int inputPos, int partIndex,
                int[] partTypes, String[] literals,
                String[] captures, int captureIndex) {
            if (partIndex >= partTypes.length) {
                return inputPos == input.length();
            }
            int partType = partTypes[partIndex];
            if (partType == 0) {
                String lit = literals[partIndex];
                int len = lit.length();
                if (inputPos + len > input.length()) return false;
                if (!input.regionMatches(inputPos, lit, 0, len)) return false;
                return matchStringPattern(input, inputPos + len, partIndex + 1,
                        partTypes, literals, captures, captureIndex);
            }
            // CAPTURE
            if (partIndex + 1 >= partTypes.length) {
                captures[captureIndex] = input.substring(inputPos);
                return true;
            }
            int nextPartType = partTypes[partIndex + 1];
            if (nextPartType == 0) {
                String nextLit = literals[partIndex + 1];
                int searchPos = inputPos;
                while (true) {
                    int litPos = input.indexOf(nextLit, searchPos);
                    if (litPos == -1) return false;
                    String saved = captures[captureIndex];
                    captures[captureIndex] = input.substring(inputPos, litPos);
                    if (matchStringPattern(input, litPos, partIndex + 1,
                            partTypes, literals, captures, captureIndex + 1)) {
                        return true;
                    }
                    captures[captureIndex] = saved;
                    searchPos = litPos + 1;
                }
            } else {
                // Adjacent captures — try every split.
                for (int splitPos = inputPos; splitPos <= input.length(); splitPos++) {
                    String saved = captures[captureIndex];
                    captures[captureIndex] = input.substring(inputPos, splitPos);
                    if (matchStringPattern(input, splitPos, partIndex + 1,
                            partTypes, literals, captures, captureIndex + 1)) {
                        return true;
                    }
                    captures[captureIndex] = saved;
                }
                return false;
            }
        }
    }

    /**
     * Effect perform-op call: pop the argument value and delegate to a
     * cached {@link com.mezze.interpreter.nodes.effect.OpCallNode} via
     * {@code executeWith}. Chain-dispatch is the only path; on no
     * handler in scope the op is wrapped in a MezzeSuspend thunk.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.PerformOpIR} (default
     * path). The Mut fast path uses a separate op below.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    @ConstantOperand(type = String.class)
    public static final class Perform {
        @Specialization
        public static Object doPerform(
                Hash effectHash,
                String opName,
                Object arg,
                @Cached(value = "createOpCall(opName, effectHash)", allowUncached = true)
                    com.mezze.interpreter.nodes.effect.OpCallNode opCall) {
            return opCall.executeWith(arg);
        }

        /** `@TruffleBoundary` — see PerformMutMutateAct.createOpCall. #402. */
        @TruffleBoundary
        static com.mezze.interpreter.nodes.effect.OpCallNode createOpCall(
                String opName, Hash effectHash) {
            return com.mezze.interpreter.nodes.effect.OpCallNode.create(
                    opName, effectHash,
                    new com.mezze.interpreter.nodes.literal.UnitLiteralNode());
        }
    }

    /**
     * Path D perform-op: pop the arg and dispatch directly against the
     * current thread's handler chain via {@link YieldDispatch#dispatch}.
     * No fiber, no Loom continuation, no reflection — the dispatch pushes
     * a lightweight per-thread dispatch-only fiber with resume/abort
     * handles so existing {@code EffectBindingIR} reads in the impl body
     * work unchanged. See {@link YieldDispatch} for semantics
     * (including the fall-through-only resume caveat) and
     * docs/perf/bdsl-effects-path-d-2026-07.md for the design.
     *
     * <p>Emitted at every {@link com.mezze.language.truffleir.PerformOpIR}
     * site when {@link MezzeLanguage#BDSL_YIELD_ENABLED} is on.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    @ConstantOperand(type = String.class)
    public static final class PerformD {
        // Phase 5 — cached fast-path: resolve handler + op field index
        // ONCE, cache with a handler-chain-stable Assumption. When the
        // assumption holds (no push/pop between calls — i.e. inside a
        // fused loop whose lambdas don't install handlers), the JIT
        // inlines through the op dispatch with zero ThreadLocal probes.
        //
        // On assumption invalidation (handler pushed/popped), this
        // specialization deactivates. The DSL re-instantiates it on the
        // next call with a fresh assumption from the CyclicAssumption,
        // re-resolving the handler.
        // This node is SHARED by every thread, the handler chain it caches from
        // is THREAD-LOCAL, and `effectStable` is process-global — so a cached
        // handler is one thread's, readable by all, with no assumption able to
        // notice. Two tasks performing the same op under different handlers
        // silently read each other's handler: a wrong VALUE, never an
        // exception, and only after the uncached→cached transition. See
        // ConcurrentHandlerIsolationTest.
        //
        // Hence two cached paths, differing only in how they establish that the
        // cached handler is THIS thread's:
        //
        //   - `doCachedSingleThreaded` establishes it from the assumption that
        //     only one thread has ever touched handler state, so it performs no
        //     check at all. This is every single-threaded program, and it is
        //     the path that must stay free: the check it skips is the
        //     ThreadLocal probe the cache exists to remove.
        //   - `doCachedShared` re-resolves and compares. Reached only once a
        //     second thread installs handlers, and only for as long as the
        //     process lives — the assumption never comes back.
        @Specialization(assumptions = {"effectStable", "singleThreaded"},
                        guards = {"cachedHandler != null", "cachedTarget != null"},
                        excludeForUncached = true)
        public static Object doCachedSingleThreaded(Hash effectHash, String opName, Object arg,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveFieldIndex(cachedHandler, opName)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedTarget,
                @Cached("resolveClosureValues(cachedHandler, cachedFieldIndex)") Object[] cachedCV,
                @Cached("getEffectStableAssumption(effectHash)") com.oracle.truffle.api.Assumption effectStable,
                @Cached("getSingleThreadedAssumption()") com.oracle.truffle.api.Assumption singleThreaded,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode) {
            return invokeHandlerOp(effectHash, opName, arg, cachedCV, callNode);
        }

        // NO `assumptions` HERE, and that is the point. This specialization
        // already RE-RESOLVES AND COMPARES on every call —
        // `resolveHandler(effectHash) == cachedHandler` — which is strictly
        // stronger than any assumption that the handler has not changed. The
        // assumption it used to carry (`effectStable`) was therefore redundant
        // for correctness and did nothing but make this tier UNAVAILABLE at
        // exactly the moment it is needed.
        //
        // WHAT THAT COST, measured. `StabilityAssumption.CHURN_LIMIT` is 8 and
        // the back-off is permanent, so after eight install/uninstall pairs of
        // an effect's handler the per-effect assumption is NEVER_VALID for the
        // life of the process. With `effectStable` on this specialization too,
        // both cached tiers vanished together and every later perform of that
        // effect fell to `doGeneric`: `bench/cases/effectsurface` kernel 9
        // measured 25 118 ps/iter against kernel 3's 826 in a pristine
        // process — 31x, permanently. Kernel 10 pins it on this axis: churning
        // a DIFFERENT effect leaves the per-effect assumption intact and costs
        // 987 against 857, so the 31x is this tier's absence and not the global
        // assumption that `EffectBinding` uses.
        //
        // Now the tiers degrade instead of collapsing:
        //   - `doCachedSingleThreaded` — assumption only, NO check. Every
        //     single-threaded program with a stable handler, and it must stay
        //     free: the check it skips is the ThreadLocal probe the cache
        //     exists to remove.
        //   - this one — cache plus a per-call probe and reference compare.
        //     Reached when a second thread installs handlers OR when the
        //     effect's handler has churned past the limit.
        //   - `doGeneric` — only when the handler genuinely is not the cached
        //     one.
        // THE ONE ASSUMPTION THIS TIER MAY CARRY, and why it is not the one
        // that was removed. `effectStable` dies on churn, which is what made
        // both cached tiers vanish together and cost 31x. `churnedTier` is
        // invalidated ONLY by StabilityAssumption.reset(), which happens when
        // a run of memo hits has proved the chain settled again. So churn
        // leaves this tier in place — the 2.6x that removing `effectStable`
        // bought is untouched — while recovery can DROP it, which is the only
        // way to make the DSL re-specialize and re-ask for a fresh
        // `effectStable`. Without an assumption here a reset had nothing to
        // dislodge: this tier kept matching and the free tier was unreachable
        // for the life of the process.
        @Specialization(assumptions = "churnedTier",
                        guards = {"cachedHandler != null", "cachedTarget != null",
                                  "resolveHandler(effectHash) == cachedHandler"},
                        limit = "1",
                        excludeForUncached = true)
        public static Object doCachedShared(Hash effectHash, String opName, Object arg,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveFieldIndex(cachedHandler, opName)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedTarget,
                @Cached("resolveClosureValues(cachedHandler, cachedFieldIndex)") Object[] cachedCV,
                @Cached("getChurnedTierAssumption(effectHash)") com.oracle.truffle.api.Assumption churnedTier,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode) {
            return invokeHandlerOp(effectHash, opName, arg, cachedCV, callNode);
        }

        // THE HANDLER'S IMPLEMENTATION, NOT ITS IDENTITY. `doCachedShared` caches one handler
        // RECORD and compares by reference, but a performer with a config record —
        // `perform SeededRandom { seed = 42 } in …` once per batch, a handler per request — builds
        // a NEW record every time it is installed, so that guard failed on every batch, the DSL
        // ran out of instances (now `limit = "1"`) and every op fell to `doGeneric` and its
        // boundaried YieldDispatch: 40 ns a random draw against 5.2 with one outer perform
        // (2026-12-20). Every instance of one performer has the same SHAPE and the same op
        // CallTarget; only the closure values differ, and those are read from the handler this
        // call resolved. So one cached instance serves them all, and the op still inlines.
        @Specialization(assumptions = "churnedTier",
                        guards = {"handler != null", "handler.getShape() == cachedShape",
                                  "cachedTarget != null",
                                  "targetOf(handler, cachedShape, cachedFieldIndex) == cachedTarget"},
                        limit = "2",
                        excludeForUncached = true)
        public static Object doCachedByImpl(Hash effectHash, String opName, Object arg,
                @Bind("resolveHandler(effectHash)") MezzeRecord handler,
                @Cached("handler.getShape()") Shape cachedShape,
                @Cached("resolveFieldIndex(handler, opName)") int cachedFieldIndex,
                @Cached("resolveCallTarget(handler, cachedFieldIndex)") CallTarget cachedTarget,
                @Cached("getChurnedTierAssumption(effectHash)") com.oracle.truffle.api.Assumption churnedTier,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode) {
            MezzeFunction fn = (MezzeFunction) handler.getFieldKnownShape(cachedShape, cachedFieldIndex);
            return invokeHandlerOp(effectHash, opName, arg, fn.getClosureValues(), callNode);
        }

        static CallTarget targetOf(MezzeRecord handler, Shape shape, int fieldIndex) {
            if (fieldIndex < 0) return null;
            Object val = handler.getFieldKnownShape(shape, fieldIndex);
            return val instanceof MezzeFunction fn ? fn.getCallTarget() : null;
        }

        private static Object invokeHandlerOp(Hash effectHash, String opName, Object arg,
                Object[] cachedCV, DirectCallNode callNode) {
            // Zero-cost effect dispatch: no dispatch fiber, no
            // @TruffleBoundary crossings on the normal path. When the
            // handler chain is stable (assumption holds), the handler,
            // call target, and closure values are all compilation
            // constants — Graal PE inlines through the handler's op
            // function. EffectBindingNode returns the fall-through
            // resume/abort singletons when no dispatch fiber is set,
            // so handlers that read resume/abort still work correctly.
            // This eliminates 4 @TruffleBoundary crossings per effect
            // op-call (acquireDispatchOnly, enterDispatch, exitDispatch,
            // releaseDispatchOnly) that existed solely to shuttle
            // the same global singletons to EffectBindingNode.
            // Closure-length-specialized call to avoid per-op Object[]
            // allocation. cachedCV.length is a PE constant (@Cached); the
            // switch folds to a single branch. Cases 0–2 cover most handler
            // ops; Graal EA scalarizes the default branch too. #61.
            try {
                return switch (cachedCV.length) {
                    case 0 -> callNode.call(arg);
                    case 1 -> callNode.call(cachedCV[0], arg);
                    case 2 -> callNode.call(cachedCV[0], cachedCV[1], arg);
                    default -> {
                        Object[] opArgs = new Object[cachedCV.length + 1];
                        System.arraycopy(cachedCV, 0, opArgs, 0, cachedCV.length);
                        opArgs[cachedCV.length] = arg;
                        yield callNode.call(opArgs);
                    }
                };
            } catch (com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
                throw com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.routeAbort(abort, effectHash, opName, arg);
            }
        }

        // Fallback — full chain dispatch through YieldDispatch (with
        // @TruffleBoundary). Handles: no handler in scope, assumption
        // invalidated, handler-shape mismatch.
        @Specialization
        public static Object doGeneric(Hash effectHash, String opName, Object arg,
                                       @Cached(value = "initFieldIndex()", allowUncached = true, dimensions = 1)
                                       int[] fieldIndexBox) {
            return YieldDispatch.dispatch(effectHash, opName, arg, fieldIndexBox);
        }

        static int[] initFieldIndex() {
            return new int[] { -1 };
        }

        @TruffleBoundary
        static MezzeRecord resolveHandler(Hash effectHash) {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .peekHandlerForEffect(effectHash);
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getEffectStableAssumption(Hash effectHash) {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getEffectStableAssumption(effectHash);
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getChurnedTierAssumption(Hash effectHash) {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getChurnedTierAssumption(effectHash);
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getSingleThreadedAssumption() {
            // Runs at specialization time, not per call: this is where the
            // thread that is about to READ a cached handler declares itself. A
            // thread that only performs and never installs a handler is
            // invisible to the registry's push paths, and it is the one that
            // would otherwise inherit another thread's cache — including the
            // case where it has no handler at all and the right answer is
            // "unhandled".
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .noteEffectStateThread();
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getSingleThreadedEffectsAssumption();
        }

        static int resolveFieldIndex(MezzeRecord handler, String opName) {
            return handler.getFieldIndex(opName);
        }

        static CallTarget resolveCallTarget(MezzeRecord handler, int fieldIndex) {
            if (fieldIndex < 0) return null;
            Object val = handler.getField(fieldIndex);
            if (val instanceof MezzeFunction fn) return fn.getCallTarget();
            return null;
        }

        static Object[] resolveClosureValues(MezzeRecord handler, int fieldIndex) {
            if (fieldIndex < 0) return new Object[0];
            Object val = handler.getField(fieldIndex);
            if (val instanceof MezzeFunction fn) return fn.getClosureValues();
            return new Object[0];
        }

        static DirectCallNode createInlined(CallTarget target) {
            DirectCallNode n = DirectCallNode.create(target);
            n.forceInlining();
            return n;
        }
    }

    /**
     * Simple push: non-scoped effects (13 of 19 stdlib effects).
     * No scope-hook check, no scope allocation — just handler + effectHash
     * onto the flat array stack. Zero heap allocation per push.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class PushHandlerChainSimple {
        // THE BOUNDARY IS LOAD-BEARING AND NOW MEASURED. It looked like the
        // suspect: install costs ~21 900 ps an iteration against ~422 for an
        // op reaching an already-installed handler, a probe skipping the
        // assumption invalidation accounts for ~9 800 of that, and each of
        // push/pop crosses a boundary priced at 4196 ps — which would have
        // accounted for most of the ~12 100 left over.
        //
        // IT IS THE OPPOSITE. Two binaries differing only in this annotation,
        // crossed with MEZZE_SKIP_HANDLER_INVALIDATE, two passes, controls
        // flat within 2%:
        //
        //                      invalidating   skipped
        //   boundaried .......... 21 911      12 183
        //   NO boundary ......... 100 146     89 697     4.6x WORSE
        //
        // So the annotation is not costing the install, it is saving 78 000 ps
        // of it. Partially evaluating a body that calls ThreadLocal.get and can
        // grow an array costs far more than the crossing it avoids — which is
        // the same shape as the string-concat boundary that had to stay, from a
        // different direction. DO NOT REMOVE IT; the number is here so the next
        // person does not spend the cycle finding out again.
        @TruffleBoundary
        @Specialization
        public static void doPush(Hash effectHash, Object handler) {
            if (!(handler instanceof MezzeRecord rec)) {
                throw new RuntimeException(
                    "Handler must be a record, got: "
                    + (handler == null ? "null" : handler.getClass().getSimpleName()));
            }
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .pushSimple(rec, effectHash);
        }
    }

    /**
     * Scoped push: effects with initialize_scope / finalize_scope
     * (Random, STM, Async, Parallel, HTTP, Workflow).
     * Calls initialize_scope, installs scope in context, stores
     * scope+prevScope on the merged stack for the paired pop.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class PushHandlerChainScoped {
        @TruffleBoundary
        @Specialization
        public static void doPush(Hash effectHash, Object handler, @Bind Node node) {
            if (!(handler instanceof MezzeRecord rec)) {
                throw new RuntimeException(
                    "Handler must be a record, got: "
                    + (handler == null ? "null" : handler.getClass().getSimpleName()));
            }
            Object initFn = D8ScopeHooks.initializeHook(rec);
            Object scope = null;
            Object prevScope = null;
            if (initFn instanceof MezzeFunction fn) {
                scope = D8ScopeHooks.invokeInitializeScope(fn);
                prevScope = D8ScopeHooks.installScope(node, scope);
            }
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .pushScoped(rec, effectHash, scope, prevScope);
        }
    }

    /**
     * Simple pop: non-scoped effects. Just decrement depth and null
     * the slot. No scope cleanup, no return value, no allocation.
     * Emitted twice per Handle (otherwise + catch branches).
     */
    @Operation
    public static final class PopHandlerChainSimple {
        // The pop half — see PushHandlerChainSimple for the measurement that
        // says this annotation is worth 4.6x and must stay.
        @TruffleBoundary
        @Specialization
        public static void doPop() {
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.popSimple();
        }
    }

    /**
     * Scoped pop: effects with finalize_scope. Pops the stack,
     * invokes finalize_scope with the stored scope value, then
     * restores the previous context scope.
     */
    @Operation
    public static final class PopHandlerChainScoped {
        @TruffleBoundary
        @Specialization
        public static void doPop(@Bind Node node) {
            var result = com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.popScoped();
            if (result.handler != null) {
                Object finFn = D8ScopeHooks.finalizeHook(result.handler);
                if (finFn instanceof MezzeFunction fn) {
                    D8ScopeHooks.invokeFinalizeScope(fn, result.scope);
                }
                D8ScopeHooks.restoreScope(node, result.prevScope);
            }
        }
    }

    /**
     * Legacy PushHandlerChain — kept for backwards compatibility with
     * any pre-compiled bytecode that references the old operation name.
     * Delegates to the appropriate simple/scoped variant at runtime.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class PushHandlerChain {
        @TruffleBoundary
        @Specialization
        public static void doPush(Hash effectHash, Object handler, @Bind Node node) {
            if (!(handler instanceof MezzeRecord rec)) {
                throw new RuntimeException(
                    "Handler must be a record, got: "
                    + (handler == null ? "null" : handler.getClass().getSimpleName()));
            }
            Object initFn = D8ScopeHooks.initializeHook(rec);
            Object scope = null;
            Object prevScope = null;
            if (initFn instanceof MezzeFunction fn) {
                scope = D8ScopeHooks.invokeInitializeScope(fn);
                prevScope = D8ScopeHooks.installScope(node, scope);
            }
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .pushHandlerAndEnterHandle(rec, effectHash, scope, prevScope);
        }
    }

    /**
     * Legacy PopHandlerChain — kept for backwards compatibility.
     */
    @Operation
    public static final class PopHandlerChain {
        @TruffleBoundary
        @Specialization
        public static void doPop(@Bind Node node) {
            var result = com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .popHandlerAndExitHandle();
            if (result.scopeFrame != null && result.handler != null) {
                Object finFn = D8ScopeHooks.finalizeHook(result.handler);
                if (finFn instanceof MezzeFunction fn) {
                    D8ScopeHooks.invokeFinalizeScope(fn, result.scopeFrame.scope);
                }
                D8ScopeHooks.restoreScope(node, result.scopeFrame.prevScope);
            }
        }
    }

    /**
     * Path D8: look up the pre-constructed handler record for a
     * non-parameterized performer by content hash. Mirrors
     * {@code HandlerLookupNode.lookupInContext} — reads from
     * {@code MezzeContext.handlersByHash}, throws loudly on miss.
     *
     * <p>Zero stack input; produces the handler record.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class LookupHandlerByHash {
        /** `@TruffleBoundary` — MezzeContext.lookupHandler dispatches through
         *  a hash-keyed map + throws a String-formatted RuntimeException on miss;
         *  both reach blocklisted methods under SVM. Handler lookup happens
         *  once per handle-block install, not per op-call. #402. */
        /**
         * Resolved once per site, for the reasons given at length on
         * {@link LookupParameterizedHandlerByHash#doCachedFromContext} — and
         * here there is no second branch to exclude: the context is this
         * operation's only source of an answer, and it does not take `params`
         * at all. A parameterless performer installed in a loop was paying a
         * `ConcurrentHashMap` probe against a 64-character hex key per install
         * for a record that cannot change.
         *
         * <p>The context guard is load-bearing under
         * {@code ContextPolicy.SHARED}; the hash needs none, being a
         * {@code @ConstantOperand}.
         */
        @Specialization(guards = {"cachedHandler != null",
                                  "contextOf(node) == cachedContext"},
                        excludeForUncached = true)
        @SuppressWarnings("unused")
        public static Object doCached(Hash contentHash,
                @Bind Node node,
                @Cached("contextOf(node)")
                    com.mezze.interpreter.runtime.MezzeContext cachedContext,
                @Cached("resolveOrNull(contentHash, node)") Object cachedHandler) {
            return cachedHandler;
        }

        /** Reads the CURRENT context, so it is not idempotent — see the
         *  note on {@link LookupParameterizedHandlerByHash#contextOf}. */
        @com.oracle.truffle.api.dsl.NonIdempotent
        static com.mezze.interpreter.runtime.MezzeContext contextOf(Node node) {
            return com.mezze.interpreter.runtime.MezzeContext.get(node);
        }

        /** The record, or null so the guard declines and the loud path runs. */
        @TruffleBoundary
        static Object resolveOrNull(Hash contentHash, Node node) {
            Object handler = contextOf(node).lookupHandler(contentHash);
            return handler instanceof MezzeRecord ? handler : null;
        }

        @Specialization
        @TruffleBoundary
        public static Object doLookup(Hash contentHash, @Bind Node node) {
            com.mezze.interpreter.runtime.MezzeContext ctx =
                com.mezze.interpreter.runtime.MezzeContext.get(node);
            Object handler = ctx.lookupHandler(contentHash);
            if (!(handler instanceof MezzeRecord)) {
                throw new RuntimeException(
                    "Handler not found for: " + contentHash.getHex());
            }
            return handler;
        }
    }

    /**
     * Path D8: look up a parameterized performer's handler record by
     * calling its factory CallTarget with the user-provided params record.
     * Mirrors {@code ParameterizedHandlerLookupNode.lookupInContextWithParams}.
     *
     * <p>Consumes params record from stack; produces the handler record.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class LookupParameterizedHandlerByHash {
        /**
         * THE HANDLER A CONTENT HASH NAMES CANNOT CHANGE, so resolving it once
         * per site is enough — and resolving it per INSTALL was 14 ns of the
         * 45 ns `install/iter`: two `ConcurrentHashMap` probes whose keys are
         * 64-character hex strings, so a hit runs `String.equals` over all 64.
         *
         * <p>WHY THIS IS SOUND, AND WHY ONLY FOR ONE OF THE TWO BRANCHES.
         * `handlersByHash` has exactly two writers: module load stores a
         * `PerformerInfo` under the hash, and `lookupHandler` upgrades that
         * entry in place to the inflated record on first use. Nothing removes
         * an entry and nothing replaces a record, and a content hash is the
         * identity of the performer's structure — so once a hash resolves to a
         * `MezzeRecord`, that record IS the answer for the life of the context.
         * That branch also ignores `params` entirely, which is why this
         * specialization may.
         *
         * <p>The stdlib-factory branch below is NOT cacheable and this never
         * caches it: it CALLS a guest factory with `params`, so reusing its
         * result would call it once instead of once per install.
         * {@link #resolveFromContextOnly} returns null whenever that branch
         * could answer, and the guard then declines to cache.
         *
         * <p>THE CONTEXT GUARD IS NOT OPTIONAL. Mezze is
         * {@code ContextPolicy.SHARED}, so this AST is shared between contexts
         * in one engine, and a record resolved in one context must never be
         * handed to another — the cross-context leak this codebase has been
         * bitten by before. Comparing the context is two reference compares
         * against a map probe plus a 64-character `equals`.
         *
         * <p>THERE IS NO GUARD ON THE HASH and there must not be one: it is a
         * {@code @ConstantOperand}, so a site carries exactly one hash and a
         * per-site cache can never be asked about a second. A guard against a
         * variation that cannot occur reads as though it can.
         */
        @Specialization(guards = {"cachedRecord != null",
                                  "contextOf(node) == cachedContext"},
                        excludeForUncached = true)
        @SuppressWarnings("unused")
        public static Object doCachedFromContext(Hash contentHash, Object params,
                @Bind Node node,
                @Cached("contextOf(node)")
                    com.mezze.interpreter.runtime.MezzeContext cachedContext,
                @Cached("resolveFromContextOnly(contentHash, node)") Object cachedRecord) {
            return cachedRecord;
        }

        /**
         * NOT IDEMPOTENT, and the DSL has to be told so — this is the one place
         * where the context guard's whole purpose shows up as a contract.
         * Truffle asserts that a guard returns the same value for consecutive
         * executions, and a guard that reads the CURRENT context does not: the
         * full suite failed with "a guard was assumed idempotent" out of
         * EffectPicIntegrationTest, which runs two contexts over one shared
         * AST. That is exactly the case the guard exists for, so the answer is
         * to declare the honest contract rather than to weaken the guard.
         */
        @com.oracle.truffle.api.dsl.NonIdempotent
        static com.mezze.interpreter.runtime.MezzeContext contextOf(Node node) {
            return com.mezze.interpreter.runtime.MezzeContext.get(node);
        }

        /**
         * The record for this hash IF the context is what answers for it, and
         * null otherwise — including whenever the stdlib factory could answer,
         * because that branch must run per install. See
         * {@link #doCachedFromContext}.
         */
        @TruffleBoundary
        static Object resolveFromContextOnly(Hash contentHash, Node node) {
            if (MezzeLanguage.get(node).getCachedStdlibCallTarget(contentHash) != null) {
                return null;
            }
            Object record = contextOf(node).lookupHandler(contentHash);
            return record instanceof MezzeRecord ? record : null;
        }

        @TruffleBoundary
        @Specialization
        public static Object doLookup(Hash contentHash, Object params, @Bind Node node) {
            var lang = MezzeLanguage.get(node);
            var ct = lang.getCachedStdlibCallTarget(contentHash);
            if (ct != null) {
                MezzeFunction handlerFn = MezzeFunction.create(ct, contentHash.getHex());
                Object[] closure = handlerFn.getClosureValues();
                Object[] callArgs = new Object[closure.length + 1];
                System.arraycopy(closure, 0, callArgs, 0, closure.length);
                callArgs[closure.length] = params;
                Object result = handlerFn.getCallTarget().call(callArgs);
                if (result instanceof MezzeFunction innerFn) {
                    Object[] innerClosure = innerFn.getClosureValues();
                    Object[] innerCallArgs = new Object[innerClosure.length + 1];
                    System.arraycopy(innerClosure, 0, innerCallArgs, 0, innerClosure.length);
                    innerCallArgs[innerClosure.length] = params;
                    result = innerFn.getCallTarget().call(innerCallArgs);
                }
                if (result instanceof MezzeRecord) return result;
            }
            com.mezze.interpreter.runtime.MezzeContext ctx =
                com.mezze.interpreter.runtime.MezzeContext.get(node);
            Object record = ctx.lookupHandler(contentHash);
            if (record instanceof MezzeRecord) return record;
            throw new RuntimeException(
                "Parameterized performer factory not found for: " + contentHash.getHex());
        }
    }

    /**
     * Path E (#336) auto-force: consumes the top of the operand stack.
     * If it's a MezzeSuspend, force it under the current handler chain
     * (whatever handlers are pushed on this thread's chain right now).
     * Otherwise pass through unchanged.
     *
     * <p>Emitted at the OUTERMOST Handle of a nested `perform A, B, C in body`
     * chain when the outer Handle statically fully-discharges the effect
     * row. If body returned any MezzeSuspend (legacy single-op from a
     * top-level `let` producing a lazy effect, or Path E from an inner
     * nested Handle that deferred), force it here so callers see a ground
     * value.
     *
     * <p>Chain state is read live from HandlerChain, so this op picks up
     * whatever the enclosing BDSL PushHandlerChain sequences have installed.
     */
    /**
     * S-20: bind the installed handler chain into a function the Handle body
     * PRODUCED rather than called.
     *
     * `perform Console in my_func` evaluates to `my_func`; the Handle then pops
     * its chain, so calling the result later performed `Log` with nothing
     * installed and printed nothing — while the type said `Log` had been
     * discharged. Emitted only when the body's TYPE is a function whose row
     * carries one of the handled effects ({@code HandleIR.capturesIntoResult}),
     * and positioned INSIDE the pushes so the chain it snapshots is this
     * Handle's.
     *
     * <p>A non-function value passes straight through, so wrapping the body in
     * this is safe wherever the flag is set.
     */
    @Operation
    public static final class BindHandlerChainIntoResult {
        @TruffleBoundary
        @Specialization
        public static Object doBind(Object value) {
            return com.mezze.interpreter.nodes.continuation.HandlerBoundFunction
                .bindCurrentChain(value);
        }
    }

    @Operation
    public static final class AutoForceIfSuspended {
        /**
         * The type test is OUTSIDE the boundary (2026-12-22): this runs on the result of every handled body, and
         * the result is almost never a suspension, but the whole method was a {@code @TruffleBoundary} — a third
         * out-of-line call per handler install beside the push and the pop (JFR, `effectsurface` k5, a handler
         * installed per iteration: ~12% of samples). Only a real suspension takes the boundary now.
         */
        @Specialization
        public static Object doForce(Object value) {
            if (!(value instanceof com.mezze.interpreter.values.MezzeSuspend s)) {
                return value;
            }
            return forceSuspended(s);
        }

        @TruffleBoundary
        private static Object forceSuspended(com.mezze.interpreter.values.MezzeSuspend s) {
            Object value = s;
            if (s.isPathE()) {
                // Path E full-body continuation. Only force if the current
                // thread's live chain can discharge at least one of the
                // unhandled effects — otherwise re-execution just re-suspends
                // recursively (potential infinite loop) or leaks a wrong
                // value. When none of our chain matches, pass the Suspend
                // through unforced so the outer caller (which may install
                // a wider chain later) sees a still-forceable lazy value.
                // This mirrors legacy shape's "return unforced" fallback
                // and unblocks migrating OpCallNode/YieldDispatch to
                // Path E — see Phase 3.5 audit.
                if (canDischargeAny(s)) {
                    return s.force(com.oracle.truffle.api.nodes.IndirectCallNode.getUncached());
                }
                return value;
            }
            // Legacy MezzeThunk shape — return unforced (Phase 3.5 migrates
            // remaining legacy construction sites; once done this branch
            // becomes dead code alongside MezzeThunk itself).
            return value;
        }

        /** True when at least one effect this Suspend needs is present on
         *  the current thread's handler chain. Cheap: walk the chain once,
         *  test each entry's effectHash against the Suspend's unhandled set.
         */
        private static boolean canDischargeAny(com.mezze.interpreter.values.MezzeSuspend s) {
            java.util.Set<com.mezze.language.typedast.Hash> needed = s.getUnhandledEffects();
            if (needed.isEmpty()) {
                // Ground value wrapped as a MezzeSuspend (rare). Force to unwrap.
                return true;
            }
            com.mezze.interpreter.nodes.continuation.HandlerChainEntry[] chain =
                com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.snapshotHandlerChainEntries();
            for (com.mezze.interpreter.nodes.continuation.HandlerChainEntry entry : chain) {
                com.mezze.language.typedast.Hash eff = entry.effectHash();
                if (eff != null && needed.contains(eff)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Path D8: inside the catch branch of a Handle's TryCatchOtherwise,
     * unwrap an {@link com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException}
     * to its carried value. Any other exception is rethrown so it can
     * propagate to the enclosing handler or the caller.
     *
     * <p>Consumes the exception (from {@code LoadException}), produces the
     * aborted value.
     */
    /**
     * The NORMAL-path twin of {@link UnwrapAbortValue}: an abort that travelled
     * as a VALUE arrives here as this boundary's result instead of as a thrown
     * exception.
     *
     * <p>Emitted after `endTryCatchOtherwise`, where the chain slot has already
     * been popped by the `otherwise` branch — the same point at which
     * `UnwrapAbortValue` asks `ownsAbort`, so the ownership rule and its timing
     * are identical.
     *
     * <p>Owned: yield the value, which ends this perform. Not owned: pass the
     * signal through UNCHANGED so it keeps travelling outward by ordinary
     * return, which is the entire point — the exception path re-throws here, at
     * ~48 294 ps a level.
     *
     * <p>Only emitted when `MEZZE_ABORT_SENTINEL=1`, so the default path stays
     * byte-identical.
     */
    /**
     * Is this value an abort travelling as a value? One instanceof, so a
     * statement that could produce one can branch to a RETURN instead of letting
     * a block discard it.
     *
     * <p>A block drops a bare statement's value, which is precisely how the
     * staged sentinel went wrong: `Exception.throw` is `cont.abort` (see
     * `stdlib/std/effects/exception.mz`), so a thrown error became a dropped
     * signal and execution carried on to the next statement — a test expecting
     * "boom" got 1005, the value of the code that should never have run.
     */
    @Operation
    public static final class IsAbortSignal {
        @Specialization
        public static boolean doTest(Object value) {
            return value instanceof com.mezze.interpreter.nodes.continuation.AbortSignal;
        }
    }

    @Operation
    public static final class UnwrapAbortSignal {
        @Specialization
        public static Object doUnwrap(Object value) {
            if (value instanceof com.mezze.interpreter.nodes.continuation.AbortSignal signal) {
                if (com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                        .ownsAbortSignal(signal)) {
                    return signal.value;
                }
            }
            return value;
        }
    }

    @Operation
    public static final class UnwrapAbortValue {
        /**
         * An abort reaching a `perform` block's catch branch: owned, it is the block's value; not owned,
         * it goes on outward. The rethrow is HERE, in partially evaluated code, so a rethrow to an
         * enclosing block in the same compiled method is a jump. It used to be inside the boundary
         * below, which made every block an abort passed a real unwind — on SVM a code-info lookup
         * and binary search per frame (`effectsurface` 18: half its time, ~51 ns JVM / ~72 ns SVM
         * per handler passed). Only the ownership read (per-thread state) stays behind a boundary.
         */
        @Specialization
        public static Object doAbort(com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
            if (ownsAbort(abort)) return abort.value;
            throw abort;
        }

        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        private static boolean ownsAbort(com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
            // The block has popped its slot by now. An abort from a handler installed further out
            // ends that handler's block: this one is passed, like any other frame.
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.ownsAbort(abort);
        }

        /**
         * Not an abort — rethrow. `@TruffleBoundary`: {@code throw new RuntimeException((Throwable)
         * exception)} drags the entire Throwable-init closure (getMessage, Formatter.format, ...)
         * into PE reachability, which hits ~100 blocklisted methods (java.util.List.of,
         * HashMap.remove, Sched.sched_yield, StringConcatHelper, ...). See #402. Cold: BDSL
         * exceptions are all Truffle/Runtime in practice.
         */
        @Fallback
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        public static Object doOther(Object exception) {
            if (exception instanceof RuntimeException re) throw re;
            if (exception instanceof Error err) throw err;
            throw new RuntimeException((Throwable) exception);
        }
    }

    /**
     * #361 — Truffle exception carrying a {@link com.mezze.interpreter.values.MezzeSuspend}
     * escaping a mid-block non-tail statement. Under Path E semantics
     * (LAZY_EFFECTS on), an unhandled effect in the middle of a do-block
     * must propagate as MezzeSuspend so the outer handler can compose
     * it. AST's {@link com.mezze.interpreter.nodes.control.BlockNode}
     * detects this by inspecting each stmt's return value; BDSL discards
     * mid-block stmt values implicitly, so we insert a
     * {@link CheckSuspendedThrow} after each non-tail Expr stmt that
     * could yield suspended. If it fires, we unwind via this exception
     * to the outer TryCatch wrapping the function body (see
     * BytecodeCompiler emit at beginRoot), which returns the suspended
     * value as the fn's result.
     *
     * <p>Extends AbstractTruffleException so beginTryCatch catches it.
     */
    public static final class SuspendedInBlockException
            extends com.oracle.truffle.api.exception.AbstractTruffleException {
        private static final long serialVersionUID = 1L;
        public final com.mezze.interpreter.values.MezzeSuspend suspended;
        public SuspendedInBlockException(com.mezze.interpreter.values.MezzeSuspend s) {
            this.suspended = s;
        }
    }

    /**
     * #361 — Check top-of-stack for MezzeSuspend and either throw
     * {@link SuspendedInBlockException} or drop the value. Emitted by
     * {@link BytecodeCompiler} after every non-tail {@code StmtIR.Expr}
     * in a BlockIR whose result could yield suspended (Perform, or
     * transitive call whose callee could Perform).
     *
     * <p>Void return — matches the "bare expr as statement" slot in
     * a BDSL block (implicit-pop shape).
     */
    @Operation
    public static final class CheckSuspendedThrow {
        @Specialization
        public static void doCheck(Object value) {
            if (value instanceof com.mezze.interpreter.values.MezzeSuspend susp) {
                throw new SuspendedInBlockException(susp);
            }
            // Non-suspended: drop by returning (void).
        }
    }

    /**
     * #361 — Value-preserving suspend check for inline positions like
     * interpolated-string argument slots. Takes 1 input, returns it
     * unchanged (no drop) but throws {@link SuspendedInBlockException}
     * if it's a {@link com.mezze.interpreter.values.MezzeSuspend}.
     *
     * <p>Contrast with {@link CheckSuspendedThrow} which is void-return
     * (drops the value) and used for bare-Expr slots in a Block.
     * PassThrough is used when we need to keep the value on the stack
     * for a downstream op that consumes it, e.g. a per-part suspend
     * check on an {@code InterpolateString} argument.
     */
    /**
     * Continuations, C2: is this value a suspension in flight? Either a
     * {@link com.oracle.truffle.api.bytecode.ContinuationResult} a callee's root
     * yielded, or a {@link com.mezze.interpreter.nodes.continuation.ParkRequest}
     * that {@code cont.park} just produced. One instanceof pair — measured at
     * 38 ps per call site, so the flag that places it buys clarity, not speed.
     */
    /**
     * Identity on a boxed value. The propagation wrapper stores a call's result into a slot
     * that may later hold a suspension object; with boxing elimination the slot's kind
     * flipped between long and Object across yields, and every resume paid an
     * UnexpectedResultException and a deoptimisation (measured: a yield cost 386 ns with
     * boxing elimination on and 98 ns with it compiled out). Routing the value through an
     * Object-typed operation keeps that slot generic, and boxing elimination everywhere else.
     */
    /** BDSL suspension (the default; off with MEZZE_BDSL_PARK=0): routes a call's result through an Object-typed
     *  operation so the propagation slot stays generic under boxing elimination. */
    @Operation
    public static final class AsObject {
        @Specialization
        public static Object box(Object value) {
            return value;
        }
    }

    /** BDSL suspension: enter/leave a native call whose callback may park (see HandlerChainRegistry.pin). */
    @Operation
    @ConstantOperand(type = int.class)
    public static final class PinNative {
        @Specialization
        public static void doPin(int delta) {
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.pin(delta);
        }
    }

    /** Before a pinning native call: a fiber stepped IN PLACE by a userland scheduler's native loop
     *  keeps this thread for the call, and the loop continues on a new one
     *  ({@code TaskMachine.handOffScheduler}). Anywhere else, nothing. Never a suspension. */
    @Operation
    public static final class MigrateIfInline {
        @Specialization
        public static Object doCheck() {
            if (com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.mustMigrate()) {
                com.mezze.interpreter.nodes.continuation.TaskMachine.handOffScheduler();
            }
            return MezzeRecord.empty();
        }
    }

    /** The value a propagating Yield was resumed with: a {@link
     *  com.mezze.interpreter.nodes.continuation.ResumeThrow} means the callee threw, and the throw happens
     *  HERE, at the call, inside this root's blocks; anything else is the callee's result. */
    @Operation
    public static final class RethrowIfResumeThrow {
        @Specialization
        public static Object doCheck(Object value) {
            if (value instanceof com.mezze.interpreter.nodes.continuation.ResumeThrow rt) throw sneak(rt.thrown);
            return value;
        }
        @SuppressWarnings("unchecked")
        private static <T extends Throwable> RuntimeException sneak(Throwable t) throws T { throw (T) t; }
    }

    /** BDSL suspension: is this call's result a suspension to yield onward? */
    @Operation
    public static final class IsSuspension {
        @Specialization
        public static boolean doCheck(Object value) {
            return value instanceof com.oracle.truffle.api.bytecode.ContinuationResult
                || value instanceof com.mezze.interpreter.nodes.continuation.ParkRequest;
        }
    }

    /**
     * The perform BOUNDARY of a cont-capable handler. The operand is the body's THUNK
     * (its own root); the context's {@link
     * com.mezze.interpreter.nodes.continuation.TaskMachine} calls it as this
     * boundary's body task — inside the handler pushes, so a resumed op body still
     * dispatches against this perform's chain — drives whatever it spawns until the
     * body is done, and tears the boundary's tasks down. The boundary has to exist
     * BEFORE the body runs: `spawn` happens inside the body, before any park.
     */
    @Operation
    public static final class DriveParked {
        @Specialization
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        public static Object doDrive(Object thunk) {
            if (!(thunk instanceof com.mezze.interpreter.values.MezzeFunction fn)) {
                throw new IllegalStateException("DriveParked expects the perform body's thunk, got "
                    + (thunk == null ? "null" : thunk.getClass().getName()));
            }
            return com.mezze.interpreter.runtime.MezzeContext.get(null).taskMachine().runBoundary(
                fn, com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.topHandler());
        }
    }

    /**
     * The perform body of a performer that declares `run_body = { body } -> …`: the operand is the
     * body's THUNK, handed to that hook (found by the effect's hash among the handlers this
     * perform just pushed), whose result is the perform's. Once per perform, never per op.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class RunHook {
        @Specialization
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        public static Object doRun(Hash effectHash, Object thunk) {
            MezzeRecord handler = com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.innermostHandlerOf(effectHash);
            Object hook = handler == null ? null : handler.getField(com.mezze.language.ast.ScopedEffectConstants.RUN);
            if (!(hook instanceof com.mezze.interpreter.values.MezzeFunction fn)) {
                throw new IllegalStateException("RunHook: the performer's `run_body` hook is missing at run time");
            }
            Object[] cv = fn.getClosureValues();
            Object[] args = new Object[cv.length + 1];
            System.arraycopy(cv, 0, args, 0, cv.length);
            args[cv.length] = MezzeRecord.fromFields(
                new String[]{com.mezze.language.ast.ScopedEffectConstants.RUN_BODY}, new Object[]{thunk});
            return com.oracle.truffle.api.nodes.IndirectCallNode.getUncached().call(fn.getCallTarget(), args);
        }
    }

    @Operation
    public static final class CheckSuspendedPassThrough {
        @Specialization
        public static Object doCheck(Object value) {
            if (value instanceof com.mezze.interpreter.values.MezzeSuspend susp) {
                throw new SuspendedInBlockException(susp);
            }
            return value;
        }
    }

    /**
     * #361 — Extract the MezzeSuspend from a caught
     * {@link SuspendedInBlockException} on the exception stack. Consumes
     * the exception (from {@code LoadException}), produces the
     * suspended value. Used inside the outer function-root TryCatch.
     *
     * <p>Rethrows anything else — the outer catch is broad
     * (AbstractTruffleException) so we must let non-suspended exceptions
     * escape to the caller.
     */
    @Operation
    public static final class UnwrapSuspendedInBlock {
        /** `@TruffleBoundary` — same rationale as {@link UnwrapAbortValue#doUnwrap}:
         *  the rethrow through {@code new RuntimeException(Throwable)} makes PE
         *  reach the full Throwable init closure (Formatter, List.of, ...) and
         *  hits ~150 blocklisted methods. Cold path — boundary is free. #402. */
        @Specialization
        @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        public static Object doUnwrap(Object exception) {
            if (exception instanceof SuspendedInBlockException sib) {
                return sib.suspended;
            }
            if (exception instanceof RuntimeException re) throw re;
            if (exception instanceof Error err) throw err;
            throw new RuntimeException((Throwable) exception);
        }
    }

    // ---- for_range: the one MutOpKind still in use ----
    // This was a 94-constant table feeding InlineMutOp1/2/3 and a 73-entry
    // KnownMutOps mapping. A reachability probe over the stdlib compile,
    // both mut benchmarks and the whole interpreter suite fired exactly one
    // of them. The ordinal is baked into BDSL bytecode as a ConstantOperand
    // so Graal constant-folds it during partial evaluation.
    static final int MUT_FOR_RANGE    = 30; // 4-arg: (start: long, end: long, step: long, body: MezzeFunction)
    static final int MUT_WHILE        = 31; // 2-arg: (cond: MezzeFunction, body: MezzeFunction)


    @CompilerDirectives.TruffleBoundary
    private static RuntimeException bytesToMutError(Object arg0) {
        throw CompilerDirectives.shouldNotReachHere("bytes_to_mut: unexpected type " + arg0.getClass());
    }

    // ── Typed Mut operations ───────────────────────────────────────
    // These return primitive long (not Object) so the BDSL quickening
    // keeps them unboxed through the frame.  Hot-path ops that return
    // long should be emitted via these instead of InlineMutOp1/2.










    // ── MutFloat typed operations ─────────────────────────────────



    // ── MutBool typed operations ──────────────────────────────────




    // ── MutChar typed operations ──────────────────────────────────



    // ── MutMap typed operations ───────────────────────────────────






    // ── MutSet typed operations ───────────────────────────────────






    // ── MutBytes typed operations ─────────────────────────────────





    // ── MutDeque typed operations ─────────────────────────────────









    // ── MutString typed operations ────────────────────────────────






    /**
     * A map lookup returning the VALUE or null, for the fused
     * `match map::get { m, k } is Some { val } -> … , None -> …` pattern.
     *
     * <p>WHY. `__native_map_get` builds a `MezzeVariant` for the `Some`, and
     * that allocation is the larger half of the operation. Measured on
     * `bench/cases/allocsurface` at n=2e7, one kernel per process, with young
     * collections as the evidence:
     *
     * <pre>
     *   kernel            ps/iter   young
     *   map size            1 172       3     a native call, no lookup
     *   map has             6 111       3     the same lookup, returns Bool
     *   map get            16 303      18     the same lookup, returns Option
     * </pre>
     *
     * `has` sits on the tier control (6 180 ps, 3 collections), so the lookup
     * itself allocates nothing and costs ~5 ns. The ~10 ns and the fifteen
     * extra collections between `has` and `get` are the `Option` — <b>twice the
     * cost of the lookup it wraps</b>. The same gap shows on `seq get`,
     * `list get` and `bytes get`, which all allocate while their `has`/`size`
     * siblings do not.
     *
     * <p>NULL MEANS ABSENT, unambiguously: Mezze has no null value, so a map
     * can never hold one. `MezzeMap.get` already returns null for a missing
     * key, which is why this needs no new lookup — only a way to reach the one
     * that exists without wrapping its answer.
     *
     * <p>The emitter stores the result in a local and tests it with
     * {@link IsNotNull}, so the lookup runs ONCE. Doing it twice would be worse
     * than the allocation; the MUT version of this pattern could split into a
     * bounds check and a read because both were free, and a hash lookup is not.
     *
     * <p>THE BOUNDARY STAYS, and {@link InlineMapContainsKey} carries the
     * measurement that decided it.
     */
    @Operation
    public static final class InlineMapGetRaw {
        /** THE BOUNDARY STAYS: the paired probe measured 1.08x then 1.01x here,
         *  inside the control spread. See `MezzeMap.get` for the table. */
        @Specialization
        @TruffleBoundary
        @SuppressWarnings({"unchecked", "rawtypes"})
        public static Object doOp(com.mezze.datastructures.map.MezzeMap map, Object key) {
            return map.get(key);
        }
    }

    /**
     * An indexed read returning the ELEMENT or null, for the same fused
     * `match get { … } is Some/None` pattern as {@link InlineMapGetRaw}.
     *
     * <p>NULL MEANS OUT OF RANGE, and that is sound for all three of these:
     * Mezze has no null value, so no container can hold one. `bytes::get`
     * boxes its byte into a `Long` before returning it, so even there a
     * present element is non-null.
     *
     * <p>The bounds check lives HERE rather than in the emitted code, which is
     * what lets one operation stand in for the native's whole
     * check-then-wrap body. The mut version of this pattern split into a
     * separate bounds test and read; that is only worth it when the read can
     * come back UNBOXED, which is a further step these do not take.
     *
     * <p>THE CONTAINER IS TAKEN AS `Object` AND DISPATCHED HERE, deliberately.
     * A seq is EITHER a {@link com.mezze.datastructures.seq.MezzeSeq} OR a bare
     * `Object[]` that was never wrapped, and a list has a third form again — so
     * the native does not RECEIVE a container, it receives something it
     * COERCES, in `NativeDispatch.getSeq`/`getList`. A fused read accepting
     * only the canonical class is therefore narrower than the native it stands
     * in for, which is not an optimisation but a change of semantics: it cost
     * 39 interpreter tests, every one an `Object[]` seq arriving at a node with
     * no specialization for it. Anything unrecognised here goes to the SAME
     * coercion the native uses, so there is one answer to "what counts as a
     * seq" and this cannot drift from it.
     *
     * <p>A DSL type guard would buy nothing anyway: the body is behind a
     * boundary, so the guard is an `instanceof` either way, and doing it here
     * makes the unsupported-specialization failure mode IMPOSSIBLE rather than
     * merely unlikely.
     *
     * <p>AND THE BOUNDARY STAYS, which was not the obvious answer. A
     * recognised container's read is a bounds test and ONE array load — the
     * `long[]`, `Object[]` and `byte[]` are right there — so running it inside
     * compiled code and leaving only the unrecognised representation behind a
     * boundary looks free. MEASURED, two builds from identical source but for
     * that split, interleaved, min of three, checksums equal:
     *
     * <pre>
     *   allocsurface          base    boundary removed
     *     seq get         16 992 ps       17 152     0.99x
     *     list get        16 435          16 830     0.98x
     *     bytes get       17 480          17 681     0.99x
     * </pre>
     *
     * and it was reverted. The reason it could not have been much: these rows
     * are ~17 ns around a read of a few hundred PICOseconds, and that ~17 ns is
     * the loop, not the read — the same instrument puts a bare counted loop at
     * 0.22 ns/iter and the same loop with one more operation in its body at
     * 41 ns. Until that is fixed, nothing measurable here is about the read.
     *
     * <p>`list::get` stays O(n) but walks the cons cells ONCE; the native walks
     * TWICE, because `ListNatives.get` bounds-checks with `size()` — itself a
     * walk — before calling `get(i)`, which walks again. An `Object[]` seq or
     * list is read IN PLACE, where the native allocates a wrapper around it
     * first just to read one element.
     */
    @Operation
    public static final class InlineSeqGetRaw {
        /**
         * THE BOUNDARY IS GONE, BUT ONLY BECAUSE `MezzeSeq.get` STOPPED BEING
         * A MEGAMORPHIC CALL AT THE SAME TIME. Removing it alone measured
         * 0.78x — a REGRESSION — and that reading stood for a while:
         *
         * <pre>
         *   this boundary   MezzeSeq.get   seq::get
         *     kept          delegating     3 561 ps   baseline
         *     kept          concrete       3 550      null
         *     REMOVED       delegating     4 781      0.78x WORSE
         *     REMOVED       concrete       2 949      1.21x
         * </pre>
         *
         * With the boundary gone and the call still an interface call over four
         * storages, partial evaluation inlines a megamorphic call and the
         * caller's graph grows for a read that did not get cheaper. With both
         * gone there is one concrete array read to inline — the shape
         * {@link InlineBytesGetRaw} always had, which is why the boundary alone
         * was 1.44x there. Neither half is a fix on its own; see
         * `MezzeSeq.get` for the measurement and the noise it had to clear.
         *
         * <p>LIST STILL KEEPS ITS BOUNDARY, and deliberately: removing it alone
         * measured 0.71x and the PAIRED experiment has not been run for it. A
         * list read is a loop over sealed-interface calls rather than one
         * indexed load, so the shape that made seq work may not exist there.
         * Do not remove it on the strength of this entry.
         */
        @Specialization
        @SuppressWarnings("rawtypes")
        public static Object doOp(Object container, long index) {
            int i = (int) index;
            if (i < 0) return null;
            if (container instanceof Object[] arr) {
                return i >= arr.length ? null : arr[i];
            }
            if (container instanceof com.mezze.datastructures.seq.MezzeSeq s) {
                return i >= s.size() ? null : s.get(i);
            }
            return coerceThenGet(container, i);
        }

        @TruffleBoundary
        @SuppressWarnings("rawtypes")
        private static Object coerceThenGet(Object container, int i) {
            com.mezze.datastructures.seq.MezzeSeq seq =
                com.mezze.interpreter.nodes.builtin.NativeDispatch.coerceSeq(container, "xs");
            return i >= seq.size() ? null : seq.get(i);
        }
    }

    /** See {@link InlineSeqGetRaw}. */
    @Operation
    public static final class InlineListGetRaw {
        /** PROBE: the paired cell, boundary off AND the walk's calls made
         *  concrete — the combination that rescued {@link InlineSeqGetRaw}. */
        @Specialization
        @SuppressWarnings("rawtypes")
        public static Object doOp(Object container, long index) {
            int i = (int) index;
            if (i < 0) return null;
            if (container instanceof Object[] arr) {
                return i >= arr.length ? null : arr[i];
            }
            if (container instanceof com.mezze.datastructures.list.MezzeList l) {
                return walk(l, i);
            }
            return coerceThenWalk(container, i);
        }

        /**
         * A cons cell's head and tail are FIELD READS once the receiver is
         * concrete, where a sealed-interface call is not — and naming the three
         * cons shapes is what makes removing the boundary pay instead of cost.
         *
         * <p>THE LAST BRANCH OF EACH CHAIN IS THE INTERFACE CALL, not `null`.
         * `MezzeList` is sealed and the three shapes plus `MezzeNil` are all of
         * it, so the fallback is unreachable today; writing it as `null` would
         * mean that adding a fourth cons shape makes `list::get` answer `None`
         * for an element that is present. A fast path may be slower than the
         * general one, never different from it.
         */
        @SuppressWarnings("rawtypes")
        private static Object walk(com.mezze.datastructures.list.MezzeList cur, int i) {
            for (int k = 0; k < i; k++) {
                if (cur instanceof com.mezze.datastructures.list.MezzeLongCons c) {
                    cur = c.tail();
                } else if (cur instanceof com.mezze.datastructures.list.MezzeCons c) {
                    cur = c.tail();
                } else if (cur instanceof com.mezze.datastructures.list.MezzeDoubleCons c) {
                    cur = c.tail();
                } else if (cur.isEmpty()) {
                    return null;
                } else {
                    cur = cur.tail();
                }
            }
            if (cur instanceof com.mezze.datastructures.list.MezzeLongCons c) {
                return c.head();
            }
            if (cur instanceof com.mezze.datastructures.list.MezzeCons c) {
                return c.head();
            }
            if (cur instanceof com.mezze.datastructures.list.MezzeDoubleCons c) {
                return c.head();
            }
            return cur.isEmpty() ? null : cur.head();
        }

        @TruffleBoundary
        @SuppressWarnings("rawtypes")
        private static Object coerceThenWalk(Object container, int i) {
            return walk(com.mezze.interpreter.nodes.builtin.NativeDispatch.coerceList(container, "xs"), i);
        }
    }

    /** See {@link InlineSeqGetRaw}. */
    @Operation
    public static final class InlineBytesGetRaw {
        /**
         * NO BOUNDARY, and alone among the three — 1.52x, where seq and list
         * both got WORSE. A recognised `MezzeBytes` read is `data[i]` on a
         * final `byte[]`, with nothing polymorphic and nothing to box;
         * {@link InlineSeqGetRaw} carries the table and why the other two
         * differ. Only the unrecognised representation, which has to allocate
         * a wrapper to be read at all, is still behind a boundary.
         */
        @Specialization
        public static Object doOp(Object container, long index) {
            int i = (int) index;
            if (i < 0) return null;
            if (container instanceof com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes b) {
                return i >= b.length() ? null : (long) (b.get(i) & 0xFF);
            }
            return coerceThenGet(container, i);
        }

        /** See {@code InlineSeqGetRaw.coerceThenGet}. */
        @TruffleBoundary
        private static Object coerceThenGet(Object container, int i) {
            com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes bytes =
                com.mezze.interpreter.nodes.builtin.NativeDispatch.coerceBytes(container, "b");
            return i >= bytes.length() ? null : (long) (bytes.get(i) & 0xFF);
        }
    }


    /**
     * `is_empty`, for every container that answers it — the Bool peer of
     * {@link InlineMapSize}.
     *
     * <p>All eight of these were DECLARED and none had an operation, which is
     * the half-finished position `size` was in: the declaration removes the
     * per-call `MezzeRecord`, and without an operation the call still goes
     * through the generic scalar native, whose `@TruffleBoundary` makes it
     * PE-opaque. Each body here is the same delegate the native runs.
     *
     * <p>The `Object[]` case is not optional, for the reason given on
     * {@link InlineMapSize}: a seq is EITHER a `MezzeSeq` OR a bare array.
     */
    @Operation
    public static final class InlineContainerIsEmpty {
        @Specialization
        public static boolean doMap(com.mezze.datastructures.map.MezzeMap<?, ?> m) {
            return m.isEmpty();
        }

        @Specialization
        public static boolean doSet(com.mezze.datastructures.set.MezzeSet<?> s) {
            return s.isEmpty();
        }

        @Specialization
        public static boolean doSortedMap(com.mezze.datastructures.sorted.MezzeSortedMap<?, ?> m) {
            return m.isEmpty();
        }

        @Specialization
        public static boolean doSortedSet(com.mezze.datastructures.sorted.MezzeSortedSet<?> s) {
            return s.isEmpty();
        }

        @Specialization
        public static boolean doDeque(com.mezze.datastructures.deque.MezzeDeque<?> d) {
            return d.isEmpty();
        }

        @Specialization
        public static boolean doSeq(com.mezze.datastructures.seq.MezzeSeq<?> xs) {
            return xs.isEmpty();
        }

        @Specialization
        public static boolean doObjectArray(Object[] xs) {
            return xs.length == 0;
        }

        @Specialization
        public static boolean doList(com.mezze.datastructures.list.MezzeList<?> xs) {
            return xs.isEmpty();
        }

        @Specialization
        public static boolean doBytes(
                com.mezze.interpreter.nodes.builtin.io.BytesNatives.MezzeBytes b) {
            return b.isEmpty();
        }

        // The buffer, the Bool peer of InlineMapSize.doBuffer — see there for
        // the 17x/20x measurement and for why reading a MUTABLE position here
        // is safe. Empty is position == 0, which is what IONatives.bufferIsEmpty
        // does; a buffer with capacity and nothing written is empty.
        @Specialization
        public static boolean doBuffer(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b) {
            return b.getPosition() == 0;
        }
    }

    /**
     * {@code buffer::clear} and {@code buffer::write_byte}, the MUTATING half
     * of the buffer work, off the same measurement that moved `size` and
     * `is_empty`: 16.7x and 19.6x came from leaving the record-ABI route, and
     * these two are still on it.
     *
     * <p>PERF-LOG used to say of these rows "the boundary is not what these
     * rows pay", inferring it from a field read at 6.9 ns sitting next to a
     * real write at 12. The A/B says otherwise — 94% of what `size` paid was
     * the route — so what that row showed is that `write_byte` pays the route
     * TOO, on top of its own work, which is one `ensureCapacity` and one array
     * store.
     *
     * <p>GROWTH STAYS BEHIND A BOUNDARY, which is the whole shape of
     * {@link #doWrite}: `ensureCapacity` is an `Arrays.copyOf`, and PERF-LOG
     * records a string change that had to keep its boundary because the PE'd
     * formulation pulled a bounds-check FAILURE path into the image and failed
     * the analysis at 57s. The common path here is a compare, a store and an
     * increment with the capacity already established, and the uncommon one is
     * a call out.
     */
    @Operation
    public static final class InlineBufferClear {
        @Specialization
        public static Object doBuffer(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b) {
            // `clear` is setPosition(0) and nothing else. It used to be an
            // Arrays.fill of the WHOLE capacity, which this log records at
            // 237 643 ps and 15.2x for deleting; what is left is a field write
            // that was still paying ~12 ns to be reached.
            b.setPosition(0);
            return b;
        }
    }

    /** {@code buffer::write_byte}. See {@link InlineBufferClear}. */
    @Operation
    public static final class InlineBufferWriteByte {
        @Specialization
        public static Object doWrite(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b,
                long value) {
            if (b.hasRoom(1)) {
                b.writeByteUnchecked((int) value);
                return b;
            }
            return grow(b, value);
        }

        @Specialization
        public static Object doWriteBoxed(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b,
                Object value) {
            // The operand arrives boxed when the guest's byte came from
            // somewhere the compiler could not keep as a long. Same shape as
            // InlineSortedKeyAt.doBoxed, and for the same reason.
            return doWrite(b, (long) (Long) value);
        }

        @TruffleBoundary
        private static Object grow(
                com.mezze.interpreter.nodes.builtin.io.IONatives.MezzeBuffer b,
                long value) {
            b.writeByte((int) value);
            return b;
        }
    }

    /**
     * A deque's indexed read and its front read, returning the ELEMENT or null
     * for the same fused `match … is Some/None` pattern as
     * {@link InlineMapGetRaw} — and the reason they are here is that the
     * elision covered map, seq, list and bytes and never deque, which left
     * these two the slowest element reads in the language:
     *
     * <pre>
     *   row                       before
     *     deque::get by index    8 525 ps   41x the floor
     *     deque::first           5 430      25x
     *     list::get (reference)    730       3.3x
     * </pre>
     *
     * A `MezzeDeque` is FINAL and its `get` is `buffer[(head + index) & mask]`
     * — one array load behind some arithmetic, which is the shape that made
     * the boundary removal worth 1.44x on bytes and 4.19x on list, rather than
     * the shape that made it 0.78x on seq.
     *
     * <p>NULL MEANS ABSENT, as everywhere in this family: Mezze has no null
     * value, so no container can hold one.
     *
     * <p>`revokeOwnership` inside `MezzeDeque.get` early-returns once the flag
     * is set, so it is a boolean read here and not a per-call write.
     */
    @Operation
    public static final class InlineDequeGetRaw {
        @Specialization
        @SuppressWarnings("rawtypes")
        public static Object doOp(com.mezze.datastructures.deque.MezzeDeque d, long index) {
            int i = (int) index;
            if (i < 0 || i >= d.size()) return null;
            return d.get(i);
        }
    }

    /** See {@link InlineDequeGetRaw}; the front element, or null when empty. */
    @Operation
    public static final class InlineDequeFirstRaw {
        @Specialization
        @SuppressWarnings("rawtypes")
        public static Object doOp(com.mezze.datastructures.deque.MezzeDeque d) {
            return d.size() == 0 ? null : d.get(0);
        }
    }

    /** Null check — used by the fused MutGetRaw + match pattern. */
    @Operation
    public static final class IsNotNull {
        @Specialization
        public static boolean doOp(Object val) {
            return val != null;
        }
    }





    // ── Generic Mut native bypass ──────────────────────────────────
    // For Mut ops WITHOUT typed fast paths.  Builds a MezzeRecord from
    // scalar args and calls the record-ABI NativeDispatch handler directly.
    // @TruffleBoundary for SVM safety.  Still vastly faster than full
    // effect dispatch (eliminates lambda + record + handler lookup + act call).





    /**
     * Compiled loop for Mut for_range.  Mut is hermetic — no handler check,
     * no CyclicAssumption, just a tight compiled loop with the body inlined.
     * Closure-count-specialized to avoid Object[] (Graal sees exact arity).
     *
     * Scalar ABI: (start: long, end: long, step: long, body: MezzeFunction)
     */
    @Operation
    @ConstantOperand(type = Hash.class)   // effect hash (unused — Mut is hermetic)
    @ConstantOperand(type = Hash.class)   // original function hash (unused)
    // THE LOOP CONDITION IS THE STDLIB'S, `if step > 0 then i < end else i > end` (2026-12-22). Every loop
    // below was `i < end`, so `for_range` with a NEGATIVE step ran zero iterations (10..0 step -2 summed 0, not 30)
    // or, from below its end, never stopped (0..10 step -2). Found by calling each unmeasured Mut helper; a copy of
    // the stdlib body under another name worked, because only the stdlib's own `for_range` reaches this operation
    // (KnownMutOps, by name). MutForRangeStepTest.
    public static final class CompiledForRange {

        // THE LOOP IS A TRUFFLE LoopNode (2026-12-23), so it can OSR. It was a plain Java `for` inside the
        // operation, and a Java loop inside a node op cannot be compiled on its own: a long `for_range` called
        // ONCE ran interpreted for its whole length, 6-8 ns a step, against 0.45 ns once the enclosing root got
        // compiled by some later call. Measured bimodal across five processes (perf/areas/effects.md). The loop
        // state lives in a ForRangeState passed as the loop frame's only argument: EA removes it when the root
        // is compiled, and an OSR compilation reads it from the heap.
        @Specialization(guards = "bodyTargetMatches(bodyFn, cachedBodyTarget)",
                        excludeForUncached = true)
        public static Object doLoop(Hash effectHash, Hash fnHash,
                long start, long end, long step, Object bodyFn,
                @Cached("extractBodyTarget(bodyFn)") CallTarget cachedBodyTarget,
                @Cached("resolveInner(cachedBodyTarget)") CallTarget resolved,
                @Cached("closureCount(bodyFn)") int closureLen,
                @Cached("createLoop(resolved, closureLen)") LoopNode loop) {
            ForRangeState st = new ForRangeState(start, end, step, ((MezzeFunction) bodyFn).getClosureValues());
            loop.execute(com.oracle.truffle.api.Truffle.getRuntime().createVirtualFrame(
                    new Object[]{st}, FOR_RANGE_FRAME));
            return MezzeRecord.empty();
        }

        static final FrameDescriptor FOR_RANGE_FRAME = FrameDescriptor.newBuilder().build();

        static LoopNode createLoop(CallTarget target, int closureLen) {
            return com.oracle.truffle.api.Truffle.getRuntime().createLoopNode(
                    new ForRangeBody(createForceInlined(target), closureLen));
        }

        static final class ForRangeState {
            long i;
            final long end;
            final long step;
            final Object[] cv;
            ForRangeState(long i, long end, long step, Object[] cv) {
                this.i = i; this.end = end; this.step = step; this.cv = cv;
            }
        }

        static final class ForRangeBody extends Node implements com.oracle.truffle.api.nodes.RepeatingNode {
            @Child DirectCallNode call;
            final int closureLen;

            ForRangeBody(DirectCallNode call, int closureLen) {
                this.call = call;
                this.closureLen = closureLen;
            }

            @Override
            public boolean executeRepeating(VirtualFrame frame) {
                ForRangeState st = (ForRangeState) frame.getArguments()[0];
                long i = st.i;
                long step = st.step;
                if (!(step > 0 ? i < st.end : i > st.end)) return false;
                Object[] cv = st.cv;
                switch (closureLen) {
                    case 0 -> call.call(i);
                    case 1 -> call.call(cv[0], i);
                    case 2 -> call.call(cv[0], cv[1], i);
                    case 3 -> call.call(cv[0], cv[1], cv[2], i);
                    default -> {
                        Object[] args = new Object[closureLen + 1];
                        System.arraycopy(cv, 0, args, 0, closureLen);
                        args[closureLen] = i;
                        call.call(args);
                    }
                }
                st.i = i + step;
                return true;
            }
        }

        // Uncached fallback — required by BDSL for uncached root node.
        // Never reached on the hot path (all call sites specialise on
        // the body target at first execution).
        @Specialization(replaces = "doLoop")
        @TruffleBoundary
        public static Object doUncached(Hash effectHash, Hash fnHash,
                long start, long end, long step, Object bodyFn) {
            if (bodyFn instanceof MezzeFunction fn) {
                Object[] cv = fn.getClosureValues();
                int closureLen = cv.length;
                Object[] args = new Object[closureLen + 1];
                System.arraycopy(cv, 0, args, 0, closureLen);
                com.oracle.truffle.api.nodes.IndirectCallNode callNode =
                    com.oracle.truffle.api.nodes.IndirectCallNode.getUncached();
                CallTarget ct = fn.getCallTarget();
                for (long i = start; step > 0 ? i < end : i > end; i += step) {
                    args[closureLen] = i;
                    callNode.call(ct, args);
                }
            }
            return MezzeRecord.empty();
        }

        static CallTarget extractBodyTarget(Object bodyFn) {
            return bodyFn instanceof MezzeFunction fn ? fn.getCallTarget() : null;
        }

        static boolean bodyTargetMatches(Object bodyFn, CallTarget cached) {
            return cached != null
                && bodyFn instanceof MezzeFunction fn
                && fn.getCallTarget() == cached;
        }

        static int closureCount(Object bodyFn) {
            return bodyFn instanceof MezzeFunction fn ? fn.getClosureValues().length : 0;
        }

        static CallTarget resolveInner(CallTarget target) {
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode tramp
                    && tramp.getInnerTarget() != null) {
                return tramp.getInnerTarget();
            }
            return target;
        }

        static DirectCallNode createForceInlined(CallTarget target) {
            DirectCallNode node = DirectCallNode.create(target);
            node.forceInlining();
            return node;
        }
    }

    /**
     * Compiled loop for the stdlib `while { cond, body }` (KnownMutOps). The LocalMut handler's native ran
     * this loop in Java and called both callbacks through an IndirectCallNode; here each is a DirectCallNode
     * on its own cached target, inside a LoopNode so a long loop can OSR. Both are called exactly as the
     * native called them: closure values, then the unit record.
     */
    @Operation
    public static final class CompiledWhile {

        @Specialization(guards = {"bodyTargetMatches(condFn, cachedCond)", "bodyTargetMatches(bodyFn, cachedBody)"},
                        excludeForUncached = true)
        public static Object doLoop(Object condFn, Object bodyFn,
                @Cached("extractBodyTarget(condFn)") CallTarget cachedCond,
                @Cached("extractBodyTarget(bodyFn)") CallTarget cachedBody,
                @Cached("closureCount(condFn)") int condLen,
                @Cached("closureCount(bodyFn)") int bodyLen,
                @Cached("createLoop(cachedCond, condLen, cachedBody, bodyLen)") LoopNode loop) {
            loop.execute(com.oracle.truffle.api.Truffle.getRuntime().createVirtualFrame(
                    new Object[]{((MezzeFunction) condFn).getClosureValues(),
                                 ((MezzeFunction) bodyFn).getClosureValues()},
                    CompiledForRange.FOR_RANGE_FRAME));
            return MezzeRecord.empty();
        }

        @Specialization(replaces = "doLoop")
        @TruffleBoundary
        public static Object doUncached(Object condFn, Object bodyFn) {
            MezzeFunction cond = (MezzeFunction) condFn, body = (MezzeFunction) bodyFn;
            IndirectCallNode call = IndirectCallNode.getUncached();
            Object[] ca = withUnit(cond.getClosureValues()), ba = withUnit(body.getClosureValues());
            while (call.call(cond.getCallTarget(), ca) instanceof Boolean b && b) {
                call.call(body.getCallTarget(), ba);
            }
            return MezzeRecord.empty();
        }

        static Object[] withUnit(Object[] cv) {
            Object[] a = new Object[cv.length + 1];
            System.arraycopy(cv, 0, a, 0, cv.length);
            a[cv.length] = MezzeRecord.empty();
            return a;
        }

        static CallTarget extractBodyTarget(Object fn) {
            return CompiledForRange.extractBodyTarget(fn);
        }

        static boolean bodyTargetMatches(Object fn, CallTarget cached) {
            return CompiledForRange.bodyTargetMatches(fn, cached);
        }

        static int closureCount(Object fn) {
            return CompiledForRange.closureCount(fn);
        }

        static LoopNode createLoop(CallTarget cond, int condLen, CallTarget body, int bodyLen) {
            return com.oracle.truffle.api.Truffle.getRuntime().createLoopNode(new WhileBody(
                    CompiledForRange.createForceInlined(cond), condLen,
                    CompiledForRange.createForceInlined(body), bodyLen));
        }

        static final class WhileBody extends Node implements com.oracle.truffle.api.nodes.RepeatingNode {
            @Child DirectCallNode cond;
            @Child DirectCallNode body;
            final int condLen;
            final int bodyLen;

            WhileBody(DirectCallNode cond, int condLen, DirectCallNode body, int bodyLen) {
                this.cond = cond; this.condLen = condLen; this.body = body; this.bodyLen = bodyLen;
            }

            @Override
            public boolean executeRepeating(VirtualFrame frame) {
                Object[] fa = frame.getArguments();
                if (!(call(cond, condLen, (Object[]) fa[0]) instanceof Boolean b) || !b) return false;
                call(body, bodyLen, (Object[]) fa[1]);
                return true;
            }

            private static Object call(DirectCallNode node, int len, Object[] cv) {
                Object unit = MezzeRecord.empty();
                return switch (len) {
                    case 0 -> node.call(unit);
                    case 1 -> node.call(cv[0], unit);
                    case 2 -> node.call(cv[0], cv[1], unit);
                    case 3 -> node.call(cv[0], cv[1], cv[2], unit);
                    default -> node.call(withUnit(cv));
                };
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // #84 — Dynamic iter sink operations: descriptor-class PIC
    //
    // When an Iter 'a arrives as a function parameter (Opaque source
    // at compile time), the ChainCanonicalizer can't fuse it.  These
    // operations replace the @TruffleBoundary IterNatives.fold/forEach/sum
    // fallback so the fold body (user callback) is visible to the JIT.
    //
    // Specialization flow:
    //   1. Guard on the descriptor class (PIC limit 3) — covers
    //      Range/Seq/List that stabilise after warmup.
    //   2. Guard on the folder's CallTarget (PIC) — lets Graal
    //      devirtualise and inline the fold body.
    //   3. For simple leaf descriptors (Range, Seq, List, Once, Empty)
    //      emit a tight counted/indexed loop with the fold call inside.
    //   4. For complex descriptors (map, filter, flatMap chains)
    //      materialise elements behind @TruffleBoundary, then fold over
    //      the materialised array outside the boundary — the fold body
    //      is still JIT-visible.
    // ═══════════════════════════════════════════════════════════════

    /**
     * Dynamic fold over an {@code Iter 'a} parameter.
     * Children: [MezzeIter, init, MezzeFunction (folder)].
     */
    @Operation
    public static final class IterFoldDynamic {

        @Specialization(guards = {
            "iterFoldTargetMatches(folder, cachedFolderTarget)",
            "iterFoldDescClass(iter) == cachedDescClass",
        }, limit = "3", excludeForUncached = true)
        public static Object doCached(
                com.mezze.datastructures.iter.MezzeIter iter,
                Object init,
                MezzeFunction folder,
                @Cached("folder.getCallTarget()") CallTarget cachedFolderTarget,
                @Cached("iterFoldTryScalarResolve(folder)") CallTarget scalarTarget,
                @Cached("folder.getClosureValues().length") int closureLen,
                @Cached("iterFoldDescClass(iter)") Class<?> cachedDescClass,
                @Cached("iterFoldCreateCall(scalarTarget, cachedFolderTarget)") DirectCallNode foldCall,
                @Bind("$node") Node node) {
            Object[] fClosure = folder.getClosureValues();
            boolean scalar = scalarTarget != null;

            // Build reusable args array (hoisted before loop)
            Object[] fArgs;
            int accSlot, elemSlot;
            if (scalar) {
                fArgs = new Object[closureLen + 2];
                System.arraycopy(fClosure, 0, fArgs, 0, closureLen);
                accSlot = closureLen;
                elemSlot = closureLen + 1;
            } else {
                fArgs = new Object[closureLen + 1];
                System.arraycopy(fClosure, 0, fArgs, 0, closureLen);
                accSlot = -1;
                elemSlot = closureLen;
            }

            Object acc = init;
            com.mezze.datastructures.iter.IterNode desc = iter.getDescriptor();

            if (desc instanceof com.mezze.datastructures.iter.RangeIterNode range) {
                long i = range.start;
                long end = range.end;
                long step = range.step;
                if (step == 0) return acc;
                int count = 0;
                boolean asc = step > 0;
                while (asc ? i < end : i > end) {
                    acc = iterFoldCallBody(foldCall, fArgs, acc, (Object) i, scalar, accSlot, elemSlot);
                    i += step;
                    count++;
                }
                LoopNode.reportLoopCount(node, count);
            } else if (desc instanceof com.mezze.datastructures.iter.SeqIterNode seqNode) {
                int n = seqNode.size();
                for (int idx = 0; idx < n; idx++) {
                    acc = iterFoldCallBody(foldCall, fArgs, acc, seqNode.get(idx), scalar, accSlot, elemSlot);
                }
                LoopNode.reportLoopCount(node, n);
            } else if (desc instanceof com.mezze.datastructures.iter.ListIterNode listNode) {
                Object[] arr = iterFoldListToArray(listNode);
                for (int idx = 0; idx < arr.length; idx++) {
                    acc = iterFoldCallBody(foldCall, fArgs, acc, arr[idx], scalar, accSlot, elemSlot);
                }
                LoopNode.reportLoopCount(node, arr.length);
            } else if (desc instanceof com.mezze.datastructures.iter.OnceIterNode once) {
                acc = iterFoldCallBody(foldCall, fArgs, acc, once.value, scalar, accSlot, elemSlot);
            } else if (desc instanceof com.mezze.datastructures.iter.EmptyIterNode) {
                // No elements — acc stays as init.
            } else if (iterMayBeEndless(desc)) {
                // A generator (`unfold`) may never end, and collecting first would run it forever
                // before the folder sees an element — an early `return` in the folder could never
                // stop it. Walk it element by element instead.
                return iterFoldLazy(iter, acc, folder);
            } else {
                // Complex FINITE descriptor — collect behind boundary, fold outside it.
                Object[] elements = com.mezze.interpreter.nodes.builtin.collections.IterNatives.collectToArray(iter);
                for (int idx = 0; idx < elements.length; idx++) {
                    acc = iterFoldCallBody(foldCall, fArgs, acc, elements[idx], scalar, accSlot, elemSlot);
                }
                LoopNode.reportLoopCount(node, elements.length);
            }

            return acc;
        }

        /** (The resumable route that once sat here is gone with the carrier machine.) so a callback that
         *  may park never fails {@code doCached}'s guard into the replacing generic path. */

        @Specialization(replaces = "doCached")
        @TruffleBoundary
        public static Object doUncached(
                com.mezze.datastructures.iter.MezzeIter iter,
                Object init,
                MezzeFunction folder) {
            return com.mezze.interpreter.nodes.builtin.collections.IterNatives.fold(
                iter, init, folder, IndirectCallNode.getUncached());
        }

        // ── helpers ──

        static boolean iterFoldTargetMatches(MezzeFunction fn, CallTarget cached) {
            return cached != null && fn.getCallTarget() == cached;
        }

        /** The route verdict at THIS execution: the entry's static verdict, and a park being possible now. */

        /** Does this descriptor contain a generator, i.e. may it never end? */
        static boolean iterMayBeEndless(com.mezze.datastructures.iter.IterNode d) {
            if (d instanceof com.mezze.datastructures.iter.UnfoldIterNode) return true;
            if (d instanceof com.mezze.datastructures.iter.FlatMapIterNode) return true;   // its inner iters are built at run time
            if (d instanceof com.mezze.datastructures.iter.UnaryOpIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.EnumerateIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.DropIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.TakeIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.TakeWhileIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.DropWhileIterNode n) return iterMayBeEndless(n.src);
            if (d instanceof com.mezze.datastructures.iter.ZipIterNode n) return iterMayBeEndless(n.first) || iterMayBeEndless(n.second);
            if (d instanceof com.mezze.datastructures.iter.ChainIterNode n) return iterMayBeEndless(n.first) || iterMayBeEndless(n.second);
            return false;
        }

        @TruffleBoundary
        static Object iterFoldLazy(com.mezze.datastructures.iter.MezzeIter iter, Object acc, MezzeFunction folder) {
            return com.mezze.interpreter.nodes.builtin.collections.IterNatives.fold(iter, acc, folder, IndirectCallNode.getUncached());
        }

        static Class<?> iterFoldDescClass(com.mezze.datastructures.iter.MezzeIter iter) {
            return iter.getDescriptor().getClass();
        }

        /**
         * Scalar-ABI resolution for a fold function.  Returns the inner
         * BDSL target if the function is bypassable (no partial args,
         * no tail calls, no dict params), or null for record ABI.
         */
        @TruffleBoundary
        static CallTarget iterFoldTryScalarResolve(MezzeFunction fn) {
            if (fn.hasPartialArgs()) return null;
            CallTarget target = fn.getCallTarget();
            if (target instanceof com.oracle.truffle.api.RootCallTarget rct
                    && rct.getRootNode() instanceof TrampolineRootNode tramp
                    && !tramp.hasTailCalls()
                    && tramp.getInnerTarget() != null) {
                String[] names = tramp.getParameterNames();
                if (names != null) {
                    for (String name : names) {
                        if (com.mezze.language.ast.MagicParams.INSTANCE.isDict(name)) return null;
                    }
                }
                return tramp.getInnerTarget();
            }
            return null;
        }

        @TruffleBoundary
        static DirectCallNode iterFoldCreateCall(CallTarget scalarTarget, CallTarget fallbackTarget) {
            CallTarget effective = scalarTarget != null ? scalarTarget : fallbackTarget;
            DirectCallNode n = DirectCallNode.create(effective);
            n.forceInlining();
            return n;
        }

        private static Object iterFoldCallBody(DirectCallNode call, Object[] fArgs,
                Object acc, Object elem, boolean scalar, int accSlot, int elemSlot) {
            if (scalar) {
                fArgs[accSlot] = acc;
                fArgs[elemSlot] = elem;
            } else {
                fArgs[elemSlot] = MezzeRecord.wrapAccX(acc, elem);
            }
            return call.call(fArgs);
        }

        @TruffleBoundary
        static Object[] iterFoldListToArray(com.mezze.datastructures.iter.ListIterNode listNode) {
            return listNode.list.toArray();
        }
    }

    /**
     * Dynamic for_each over an {@code Iter 'a} parameter.
     * Children: [MezzeIter, MezzeFunction (callback)].
     */
    @Operation
    public static final class IterForEachDynamic {

        @Specialization(guards = {
            "iterFoldTargetMatches(callback, cachedCallbackTarget)",
            "iterFoldDescClass(iter) == cachedDescClass",
        }, limit = "3", excludeForUncached = true)
        public static Object doCached(
                com.mezze.datastructures.iter.MezzeIter iter,
                MezzeFunction callback,
                @Cached("callback.getCallTarget()") CallTarget cachedCallbackTarget,
                @Cached("iterForEachTryScalarResolve(callback)") CallTarget scalarTarget,
                @Cached("callback.getClosureValues().length") int closureLen,
                @Cached("iterFoldDescClass(iter)") Class<?> cachedDescClass,
                @Cached("iterFoldCreateCall(scalarTarget, cachedCallbackTarget)") DirectCallNode cbCall,
                @Bind("$node") Node node) {

            Object[] closure = callback.getClosureValues();
            boolean scalar = scalarTarget != null;

            Object[] cArgs;
            int elemSlot;
            if (scalar) {
                cArgs = new Object[closureLen + 1];
                System.arraycopy(closure, 0, cArgs, 0, closureLen);
                elemSlot = closureLen;
            } else {
                cArgs = new Object[closureLen + 1];
                System.arraycopy(closure, 0, cArgs, 0, closureLen);
                elemSlot = closureLen;
            }

            com.mezze.datastructures.iter.IterNode desc = iter.getDescriptor();

            if (desc instanceof com.mezze.datastructures.iter.RangeIterNode range) {
                long i = range.start;
                long end = range.end;
                long step = range.step;
                if (step == 0) return MezzeRecord.empty();
                int count = 0;
                boolean asc = step > 0;
                while (asc ? i < end : i > end) {
                    iterForEachCallBody(cbCall, cArgs, (Object) i, scalar, elemSlot);
                    i += step;
                    count++;
                }
                LoopNode.reportLoopCount(node, count);
            } else if (desc instanceof com.mezze.datastructures.iter.SeqIterNode seqNode) {
                int n = seqNode.size();
                for (int idx = 0; idx < n; idx++) {
                    iterForEachCallBody(cbCall, cArgs, seqNode.get(idx), scalar, elemSlot);
                }
                LoopNode.reportLoopCount(node, n);
            } else if (desc instanceof com.mezze.datastructures.iter.ListIterNode listNode) {
                Object[] arr = iterFoldListToArray(listNode);
                for (int idx = 0; idx < arr.length; idx++) {
                    iterForEachCallBody(cbCall, cArgs, arr[idx], scalar, elemSlot);
                }
                LoopNode.reportLoopCount(node, arr.length);
            } else if (desc instanceof com.mezze.datastructures.iter.OnceIterNode once) {
                iterForEachCallBody(cbCall, cArgs, once.value, scalar, elemSlot);
            } else if (desc instanceof com.mezze.datastructures.iter.EmptyIterNode) {
                // noop
            } else {
                Object[] elements = com.mezze.interpreter.nodes.builtin.collections.IterNatives.collectToArray(iter);
                for (int idx = 0; idx < elements.length; idx++) {
                    iterForEachCallBody(cbCall, cArgs, elements[idx], scalar, elemSlot);
                }
                LoopNode.reportLoopCount(node, elements.length);
            }

            return MezzeRecord.empty();
        }

        @Specialization(replaces = "doCached")
        @TruffleBoundary
        public static Object doUncached(
                com.mezze.datastructures.iter.MezzeIter iter,
                MezzeFunction callback) {
            return com.mezze.interpreter.nodes.builtin.collections.IterNatives.forEach(
                iter, callback, IndirectCallNode.getUncached());
        }

        // Reuse helpers from IterFoldDynamic via qualified name.

        static boolean iterFoldTargetMatches(MezzeFunction fn, CallTarget cached) {
            return IterFoldDynamic.iterFoldTargetMatches(fn, cached);
        }

        static Class<?> iterFoldDescClass(com.mezze.datastructures.iter.MezzeIter iter) {
            return IterFoldDynamic.iterFoldDescClass(iter);
        }

        @TruffleBoundary
        static CallTarget iterForEachTryScalarResolve(MezzeFunction fn) {
            return IterFoldDynamic.iterFoldTryScalarResolve(fn);
        }

        @TruffleBoundary
        static DirectCallNode iterFoldCreateCall(CallTarget scalarTarget, CallTarget fallbackTarget) {
            return IterFoldDynamic.iterFoldCreateCall(scalarTarget, fallbackTarget);
        }

        private static void iterForEachCallBody(DirectCallNode call, Object[] cArgs,
                Object elem, boolean scalar, int elemSlot) {
            if (scalar) {
                cArgs[elemSlot] = elem;
            } else {
                cArgs[elemSlot] = MezzeRecord.wrapX(elem);
            }
            call.call(cArgs);
        }

        @TruffleBoundary
        static Object[] iterFoldListToArray(com.mezze.datastructures.iter.ListIterNode listNode) {
            return IterFoldDynamic.iterFoldListToArray(listNode);
        }

        private static MezzeRecord wrapX(Object x) {
            return MezzeRecord.wrapX(x);
        }
    }

    /**
     * Dynamic sum over an {@code Iter 'a} parameter.
     * Children: [MezzeIter].  No user callback — just accumulates.
     */
    @Operation
    public static final class IterSumDynamic {

        @Specialization(guards = "iterFoldDescClass(iter) == cachedDescClass",
                        limit = "3", excludeForUncached = true,
                        rewriteOn = ArithmeticException.class)   // the growing Int: a total past 64 bits -> doUncached
        public static long doCached(
                com.mezze.datastructures.iter.MezzeIter iter,
                @Cached("iterFoldDescClass(iter)") Class<?> cachedDescClass,
                @Bind("$node") Node node) {

            com.mezze.datastructures.iter.IterNode desc = iter.getDescriptor();
            long acc = 0;

            if (desc instanceof com.mezze.datastructures.iter.RangeIterNode range) {
                long i = range.start;
                long end = range.end;
                long step = range.step;
                if (step == 0) return 0;
                int count = 0;
                boolean asc = step > 0;
                while (asc ? i < end : i > end) {
                    acc = Math.addExact(acc, i);
                    i += step;
                    count++;
                }
                LoopNode.reportLoopCount(node, count);
            } else if (desc instanceof com.mezze.datastructures.iter.SeqIterNode seqNode) {
                int n = seqNode.size();
                for (int idx = 0; idx < n; idx++) {
                    acc = Math.addExact(acc, exactLong(seqNode.get(idx)));
                }
                LoopNode.reportLoopCount(node, n);
            } else if (desc instanceof com.mezze.datastructures.iter.ListIterNode listNode) {
                Object[] arr = iterSumListToArray(listNode);
                for (int idx = 0; idx < arr.length; idx++) {
                    acc = Math.addExact(acc, exactLong(arr[idx]));
                }
                LoopNode.reportLoopCount(node, arr.length);
            } else if (desc instanceof com.mezze.datastructures.iter.OnceIterNode once) {
                acc = exactLong(once.value);
            } else if (desc instanceof com.mezze.datastructures.iter.EmptyIterNode) {
                // stays 0
            } else {
                Object[] elements = com.mezze.interpreter.nodes.builtin.collections.IterNatives.collectToArray(iter);
                for (int idx = 0; idx < elements.length; idx++) {
                    acc = Math.addExact(acc, exactLong(elements[idx]));
                }
                LoopNode.reportLoopCount(node, elements.length);
            }

            return acc;
        }

        @Specialization(replaces = "doCached")
        @TruffleBoundary
        public static Object doUncached(com.mezze.datastructures.iter.MezzeIter iter) {
            return com.mezze.interpreter.nodes.builtin.collections.IterNatives.sum(iter);
        }

        /** An element that already GREW is not a long: leave the long loop for the exact one. */
        static long exactLong(Object x) {
            if (x instanceof Long l) return l;
            throw new ArithmeticException("a grown Int element");
        }

        static Class<?> iterFoldDescClass(com.mezze.datastructures.iter.MezzeIter iter) {
            return IterFoldDynamic.iterFoldDescClass(iter);
        }

        @TruffleBoundary
        static Object[] iterSumListToArray(com.mezze.datastructures.iter.ListIterNode listNode) {
            return IterFoldDynamic.iterFoldListToArray(listNode);
        }
    }

    /**
     * Fast path for {@code perform Mut mutate { act = <lambda> }}: pop
     * the raw act lambda (no wrapper record on the operand stack).
     * Builds a one-field {@code {act = fn}} wrapper with a constant
     * Shape (EA-scalarizable) and dispatches through the same
     * Assumption-guarded cached path as {@link PerformD} — zero
     * ThreadLocal probes, handler/target are compilation constants,
     * PE inlines through the handler's mutate impl.
     *
     * <p>Preserves the AST's Mut marker fast path — must not regress the
     * LocalMut hot loop.
     */
    @Operation
    @ConstantOperand(type = Hash.class)
    public static final class PerformMutMutateAct {

        // ---- LocalMut bypass detection ----
        // Lazily resolved CallTarget of LocalMut.mutate = { act } -> act {}
        // (the well-known passthrough). Compared by reference to decide
        // whether to bypass the handler. Resolved once from
        // StdlibRuntimeData; null means "couldn't resolve, don't bypass."
        private static volatile CallTarget knownLocalMutMutateTarget;
        private static volatile boolean localMutTargetResolved;

        // LocalMut bypass — when the handler is the well-known LocalMut
        // passthrough ({ act } -> act {}), call actFn directly from this
        // per-call-site node. This makes the actFn dispatch MONOMORPHIC:
        // each stdlib Mut wrapper (get, swap, incr, …) always passes the
        // same act-lambda CallTarget, so Graal can devirtualize + inline
        // through to the native impl. Without this, the shared handler's
        // internal `act {}` IndirectCallNode is megamorphic across all Mut
        // call sites and can never be inlined — the root cause of the
        // 500× overhead on Mut-heavy workloads.
        //
        // Two variants, as in PerformD: the cached handler belongs to whichever
        // thread specialized this SHARED node, so the bypass decision
        // (`isLocalMutPassthrough`) is only sound for the thread that made it.
        // A second thread handling Mut with a real state handler would
        // otherwise bypass it and mutate through LocalMut semantics instead —
        // a wrong value, silently. `singleThreaded` establishes that there is
        // no second thread; `doDirectBypassShared` checks instead.
        @Specialization(assumptions = {"effectStable", "singleThreaded"},
                        guards = {"cachedHandler != null", "cachedHandlerTarget != null",
                                  "isLocalMutPassthrough(cachedHandlerTarget)",
                                  "cachedActTarget != null",
                                  "actTargetMatches(actFn, cachedActTarget)"},
                        excludeForUncached = true)
        public static Object doDirectBypass(Hash effectHash, Object actFn,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveMutateIndex(cachedHandler)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedHandlerTarget,
                @Cached("getEffectStableAssumption(effectHash)") com.oracle.truffle.api.Assumption effectStable,
                @Cached("getSingleThreadedAssumption()") com.oracle.truffle.api.Assumption singleThreaded,
                @Cached("resolveActCallTarget(actFn)") CallTarget cachedActTarget,
                @Cached("createInlined(cachedActTarget)") DirectCallNode actCallNode) {
            return invokeBypass(effectHash, actFn, actCallNode);
        }

        @Specialization(assumptions = "effectStable",
                        guards = {"cachedHandler != null", "cachedHandlerTarget != null",
                                  "isLocalMutPassthrough(cachedHandlerTarget)",
                                  "resolveHandler(effectHash) == cachedHandler",
                                  "cachedActTarget != null",
                                  "actTargetMatches(actFn, cachedActTarget)"},
                        excludeForUncached = true)
        public static Object doDirectBypassShared(Hash effectHash, Object actFn,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveMutateIndex(cachedHandler)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedHandlerTarget,
                @Cached("getEffectStableAssumption(effectHash)") com.oracle.truffle.api.Assumption effectStable,
                @Cached("resolveActCallTarget(actFn)") CallTarget cachedActTarget,
                @Cached("createInlined(cachedActTarget)") DirectCallNode actCallNode) {
            return invokeBypass(effectHash, actFn, actCallNode);
        }

        private static Object invokeBypass(Hash effectHash, Object actFn,
                DirectCallNode actCallNode) {
            MezzeFunction fn = (MezzeFunction) actFn;
            Object[] cv = fn.getClosureValues();
            Object unit = MezzeRecord.empty();
            try {
                // Arity-specialized call to avoid varargs array allocation
                // for common closure counts (0–2 captures cover get, swap,
                // read_int, incr, int_to_mut, etc.). Graal EA scalarizes
                // the varargs array in the default branch too, but explicit
                // cases help in interpreter mode and early compilation tiers.
                return switch (cv.length) {
                    case 0 -> actCallNode.call(unit);
                    case 1 -> actCallNode.call(cv[0], unit);
                    case 2 -> actCallNode.call(cv[0], cv[1], unit);
                    default -> {
                        Object[] args = new Object[cv.length + 1];
                        System.arraycopy(cv, 0, args, 0, cv.length);
                        args[cv.length] = unit;
                        yield actCallNode.call(args);
                    }
                };
            } catch (com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
                if (com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.insideBdslHandle()) {
                    throw abort;
                }
                throw new com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.TaskUnhandledOpException(
                    new com.mezze.interpreter.nodes.continuation.OpCall("mutate", null, effectHash));
            }
        }

        // Cached handler-dispatch path — still needed for DebugLocalMut
        // and as fallback when the bypass can't fire. Same two variants.
        @Specialization(assumptions = {"effectStable", "singleThreaded"},
                        guards = {"cachedHandler != null", "cachedTarget != null"},
                        excludeForUncached = true)
        public static Object doCached(Hash effectHash, Object actFn,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveMutateIndex(cachedHandler)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedTarget,
                @Cached("resolveClosureValues(cachedHandler, cachedFieldIndex)") Object[] cachedCV,
                @Cached("getEffectStableAssumption(effectHash)") com.oracle.truffle.api.Assumption effectStable,
                @Cached("getSingleThreadedAssumption()") com.oracle.truffle.api.Assumption singleThreaded,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode,
                @Cached("resolveActWrapperShape()") MezzeRecord.Shape actShape) {
            return invokeMutateOp(effectHash, actFn, cachedCV, callNode, actShape);
        }

        @Specialization(assumptions = "effectStable",
                        guards = {"cachedHandler != null", "cachedTarget != null",
                                  "resolveHandler(effectHash) == cachedHandler"},
                        excludeForUncached = true)
        public static Object doCachedShared(Hash effectHash, Object actFn,
                @Cached("resolveHandler(effectHash)") MezzeRecord cachedHandler,
                @Cached("resolveMutateIndex(cachedHandler)") int cachedFieldIndex,
                @Cached("resolveCallTarget(cachedHandler, cachedFieldIndex)") CallTarget cachedTarget,
                @Cached("resolveClosureValues(cachedHandler, cachedFieldIndex)") Object[] cachedCV,
                @Cached("getEffectStableAssumption(effectHash)") com.oracle.truffle.api.Assumption effectStable,
                @Cached("createInlined(cachedTarget)") DirectCallNode callNode,
                @Cached("resolveActWrapperShape()") MezzeRecord.Shape actShape) {
            return invokeMutateOp(effectHash, actFn, cachedCV, callNode, actShape);
        }

        private static Object invokeMutateOp(Hash effectHash, Object actFn,
                Object[] cachedCV, DirectCallNode callNode, MezzeRecord.Shape actShape) {
            MezzeRecord wrapper = MezzeRecord.withAllObjects(actShape, new Object[] { actFn });
            Object[] opArgs = new Object[cachedCV.length + 1];
            System.arraycopy(cachedCV, 0, opArgs, 0, cachedCV.length);
            opArgs[cachedCV.length] = wrapper;
            try {
                return callNode.call(opArgs);
            } catch (com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.AbortPerformException abort) {
                throw com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.routeAbort(abort, effectHash, "mutate", wrapper);
            }
        }

        // Fallback — full chain dispatch through YieldDispatch.
        @Specialization
        public static Object doGeneric(Hash effectHash, Object actFn,
                @Cached(value = "resolveActWrapperShape()", allowUncached = true)
                    MezzeRecord.Shape actShape,
                @Cached(value = "initFieldIndex()", allowUncached = true, dimensions = 1)
                    int[] fieldIndexBox) {
            MezzeRecord wrapper = MezzeRecord.withAllObjects(actShape, new Object[] { actFn });
            return YieldDispatch.dispatch(effectHash, "mutate", wrapper, fieldIndexBox);
        }

        static int[] initFieldIndex() {
            return new int[] { -1 };
        }

        @TruffleBoundary
        static MezzeRecord resolveHandler(Hash effectHash) {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .peekHandlerForEffect(effectHash);
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getEffectStableAssumption(Hash effectHash) {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getEffectStableAssumption(effectHash);
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getSingleThreadedAssumption() {
            // Runs at specialization time, not per call: this is where the
            // thread that is about to READ a cached handler declares itself. A
            // thread that only performs and never installs a handler is
            // invisible to the registry's push paths, and it is the one that
            // would otherwise inherit another thread's cache — including the
            // case where it has no handler at all and the right answer is
            // "unhandled".
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .noteEffectStateThread();
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getSingleThreadedEffectsAssumption();
        }

        static int resolveMutateIndex(MezzeRecord handler) {
            return handler.getFieldIndex("mutate");
        }

        static CallTarget resolveCallTarget(MezzeRecord handler, int fieldIndex) {
            if (fieldIndex < 0) return null;
            Object val = handler.getField(fieldIndex);
            if (val instanceof MezzeFunction fn) return fn.getCallTarget();
            return null;
        }

        static Object[] resolveClosureValues(MezzeRecord handler, int fieldIndex) {
            if (fieldIndex < 0) return new Object[0];
            Object val = handler.getField(fieldIndex);
            if (val instanceof MezzeFunction fn) return fn.getClosureValues();
            return new Object[0];
        }

        static DirectCallNode createInlined(CallTarget target) {
            DirectCallNode n = DirectCallNode.create(target);
            n.forceInlining();
            return n;
        }

        static MezzeRecord.Shape resolveActWrapperShape() {
            return ShapeCache.getOrCreateAllObjects(new String[] { "act" });
        }

        // ---- LocalMut bypass helpers ----

        static CallTarget resolveActCallTarget(Object actFn) {
            if (actFn instanceof MezzeFunction fn) return fn.getCallTarget();
            return null;
        }

        static boolean actTargetMatches(Object actFn, CallTarget cachedActTarget) {
            return actFn instanceof MezzeFunction fn
                && fn.getCallTarget() == cachedActTarget;
        }

        @TruffleBoundary
        static boolean isLocalMutPassthrough(CallTarget handlerMutateTarget) {
            if (!localMutTargetResolved) resolveLocalMutTarget();
            return handlerMutateTarget != null
                && knownLocalMutMutateTarget != null
                && handlerMutateTarget == knownLocalMutMutateTarget;
        }

        @TruffleBoundary
        private static synchronized void resolveLocalMutTarget() {
            if (localMutTargetResolved) return;
            try {
                var program = com.mezze.interpreter.runtime.ClosedProgram.current();
                Hash candidateHash = null;
                if (program != null) {
                    // A built app: the same rule over its own functions named `mutate`.
                    for (var fn : program.functionsNamed("mutate")) {
                        if (fn.getSourceFile() != null && fn.getSourceFile().endsWith("mutation.mz")
                                && !(fn.getBody() instanceof com.mezze.language.truffleir.CallNativeIR)) {
                            candidateHash = fn.getHash();
                            break;
                        }
                    }
                }
                var pre = program != null
                    ? java.util.Collections.<Hash, com.mezze.language.truffleir.FunctionIR>emptyMap()
                    : com.mezze.language.stdlib.StdlibRuntimeData.INSTANCE.getPreloweredFunctions();
                for (var e : pre.entrySet()) {
                    var fn = e.getValue();
                    if ("mutate".equals(fn.getName())
                            && fn.getSourceFile() != null
                            && fn.getSourceFile().endsWith("mutation.mz")) {
                        // LocalMut.mutate = { act } -> act {}  (indirect call body)
                        // DebugLocalMut.mutate = { act } -> __native_debug_... (native call body)
                        if (!(fn.getBody() instanceof com.mezze.language.truffleir.CallNativeIR)) {
                            candidateHash = e.getKey();
                            break;
                        }
                    }
                }
                if (candidateHash != null) {
                    knownLocalMutMutateTarget = MezzeLanguage.get(null)
                        .getCachedStdlibCallTarget(candidateHash);
                }
            } catch (Exception e) {
                // Resolution failed — leave null, bypass won't activate
            }
            localMutTargetResolved = true;
        }
    }

    /**
     * Read a name contributed by the effect-handler runtime (one of
     * {@code resume}, {@code abort}, {@code scope}). Delegates to a
     * cached {@link com.mezze.interpreter.nodes.effect.EffectBindingNode}
     * whose {@code execute} reads {@link com.mezze.interpreter.nodes.continuation.HandlerChainRegistry#dispatching}
     * for resume/abort, or {@link com.mezze.interpreter.runtime.MezzeContext}
     * for scope.
     *
     * <p>Lowers {@link com.mezze.language.truffleir.EffectBindingIR}.
     */
    @Operation
    @ConstantOperand(type = String.class)
    public static final class EffectBinding {
        /**
         * Fast path for resume/abort: when the handler chain is stable
         * (same CyclicAssumption PerformD.doCached guards on), we know
         * no dispatch fiber is set — the doCached path never enters
         * dispatch mode. So resume → singleton fallThroughResumeFn,
         * abort → singleton makeAbortFunction, with zero ThreadLocal
         * probes and zero @TruffleBoundary crossings. PE constant-folds
         * these to the singleton function pointer.
         *
         * <p>The guard resolves {@link EffectBindingKind} from the name
         * once at specialization time (the name is a @ConstantOperand,
         * so it's a compilation constant). The cached singleton is the
         * function object PE sees as a constant — no dispatch, no
         * ThreadLocal, no boundary.
         *
         * <p>This eliminates the last @TruffleBoundary on the hot
         * op-call path: previously EffectBindingNode.lookupOnFiber was
         * called for every resume/abort read inside an inlined handler
         * body, crossing a boundary to call
         * HandlerChainRegistry.dispatching() only to return the same
         * singleton every time.
         */
        @Specialization(assumptions = "handlerStable",
                        guards = {"isResumeOrAbortKind(name)"},
                        excludeForUncached = true)
        public static Object doCachedResumeAbort(
                String name,
                @Cached("getHandlerStableAssumption()") com.oracle.truffle.api.Assumption handlerStable,
                @Cached("resolveSingleton(name)") Object singleton) {
            return singleton;
        }

        /** `cont`: a per-language singleton record, so a compilation constant. */
        @Specialization(guards = {"isContKind(name)"}, excludeForUncached = true)
        public static Object doCont(
                String name,
                @Cached("contRecordConstant()") Object rec) {
            return rec;
        }

        static boolean isContKind(String name) {
            return com.mezze.language.ast.EffectBindingKind.Companion.fromName(name)
                == com.mezze.language.ast.EffectBindingKind.CONT;
        }

        static Object contRecordConstant() {
            return com.mezze.interpreter.nodes.continuation.ContBinding.contRecord();
        }

        /**
         * Fallback: handler chain unstable or SCOPE binding. Delegates
         * to the full EffectBindingNode which crosses @TruffleBoundary
         * to read the dispatch fiber or context.
         */
        @Specialization
        public static Object doGeneric(
                String name,
                @Cached(value = "createBinding(name)", allowUncached = true)
                    com.mezze.interpreter.nodes.effect.EffectBindingNode binding) {
            return binding.execute(null);
        }

        /**
         * Guard: true for RESUME or ABORT bindings — the two kinds
         * whose singleton functions can be constant-folded when the
         * handler chain is stable. Resolves via
         * {@link EffectBindingKind#fromName} so the name set is
         * maintained in one place (ScopedEffectConstants).
         */
        static boolean isResumeOrAbortKind(String name) {
            com.mezze.language.ast.EffectBindingKind kind =
                com.mezze.language.ast.EffectBindingKind.Companion.fromName(name);
            return kind == com.mezze.language.ast.EffectBindingKind.RESUME
                || kind == com.mezze.language.ast.EffectBindingKind.ABORT;
        }

        /**
         * Resolve the singleton function for a resume/abort binding.
         * Called once at specialization time — the result becomes a
         * compilation constant.
         */
        static Object resolveSingleton(String name) {
            com.mezze.language.ast.EffectBindingKind kind =
                com.mezze.language.ast.EffectBindingKind.Companion.fromName(name);
            if (kind == com.mezze.language.ast.EffectBindingKind.RESUME) {
                return YieldDispatch.fallThroughResumeFnPublic();
            } else if (kind == com.mezze.language.ast.EffectBindingKind.ABORT) {
                return com.mezze.interpreter.nodes.builtin.EffectHandlerDriver.makeAbortFunction();
            }
            // SCOPE or unknown — should not reach here due to guard,
            // but return null defensively (fallback handles it).
            return null;
        }

        @TruffleBoundary
        static com.oracle.truffle.api.Assumption getHandlerStableAssumption() {
            return com.mezze.interpreter.nodes.continuation.HandlerChainRegistry
                .getHandlerChainStableAssumption();
        }

        /** `@TruffleBoundary` — Node.<init> is neverPartOfCompilation. #402. */
        @TruffleBoundary
        static com.mezze.interpreter.nodes.effect.EffectBindingNode createBinding(String name) {
            return new com.mezze.interpreter.nodes.effect.EffectBindingNode(name);
        }
    }

    /**
     * Boundary helper: fold an interleaved literal/expression parts
     * array into a single String. Null entries in {@code parts} pull
     * from {@code exprValues} in order; non-null entries are literal
     * chunks. Non-string expression values go through
     * {@link String#valueOf(Object)}.
     */
    /** Text of a non-`Str` interpolated value. A suspended effect is never
     *  text: it means an effect ran unhandled, see {@link com.mezze.interpreter.values.MezzeSuspend#observedAsValue}. */
    @TruffleBoundary
    private static String interpolationText(Object value) {
        if (value instanceof com.mezze.interpreter.values.MezzeSuspend s) throw s.observedAsValue("string interpolation");
        return String.valueOf(value);
    }

    /**
     * {@link #buildInterpolatedString} for exactly one value, with no array to
     * read it out of. Same three routes and the same reasons; see there.
     */
    @TruffleBoundary
    private static String buildInterpolatedString1(String[] parts, Object value) {
        if (value instanceof String v) {
            if (parts.length == 2) {
                // One literal and one value: `String.concat` allocates once.
                // Not `+`, whose `StringConcatHelper` is on native-image's
                // runtime-compilation blocklist.
                return parts[0] == null ? v.concat(parts[1]) : parts[0].concat(v);
            }
            int len = v.length();
            for (String p : parts) if (p != null) len += p.length();
            StringBuilder sb = new StringBuilder(len);
            for (String p : parts) sb.append(p != null ? p : v);
            return sb.toString();
        }
        int estimate = 16;
        for (String p : parts) if (p != null) estimate += p.length();
        StringBuilder sb = new StringBuilder(estimate);
        for (String p : parts) {
            if (p == null) sb.append(interpolationText(value));
            else sb.append(p);
        }
        return sb.toString();
    }

    @TruffleBoundary
    private static String buildInterpolatedString(String[] parts, Object[] exprValues) {
        // EVERY VALUE ALREADY A STRING is the common case — `"a$(b)"` on text,
        // and `"$(n.to_str {})"` on anything else, because interpolation needs
        // `Str` and the conversion has happened by the time the value arrives.
        // It is worth two things: an EXACT size, and for the commonest shape no
        // builder at all.
        //
        // `bench/cases/allocsurface` at n=2e7: interpolating one string into
        // one literal measured 15 287 ps/iter with 38 young collections against
        // 9 784 and 17 for `str::concat` of the same two pieces — 1.56x, on a
        // desugaring whose target is that concat. Four allocations against two:
        // the variadic array, the builder, its char array, and the result. The
        // 16-chars-per-slot estimate was most of the difference; a two-character
        // result was asking for seventeen.
        int exprLen = 0;
        boolean allStrings = true;
        for (Object v : exprValues) {
            if (v instanceof String s) exprLen += s.length();
            else { allStrings = false; break; }
        }

        if (allStrings) {
            int litLen = 0;
            int litCount = 0;
            String onlyLit = null;
            for (String p : parts) {
                if (p != null) { litLen += p.length(); litCount++; onlyLit = p; }
            }
            // ONE literal and ONE value: `String.concat` allocates once and is
            // an ordinary method, NOT the `+` operator's `StringConcatHelper`,
            // which is on native-image's runtime-compilation blocklist (see
            // project_native_blocklist_string_concat). Behind a boundary here
            // either way, but the explicit call keeps it that way by
            // construction.
            if (parts.length == 2 && litCount == 1 && exprValues.length == 1) {
                String v = (String) exprValues[0];
                return parts[0] == null ? v.concat(onlyLit) : onlyLit.concat(v);
            }
            StringBuilder sb = new StringBuilder(litLen + exprLen);
            int exprIdx = 0;
            for (String p : parts) {
                sb.append(p != null ? p : (String) exprValues[exprIdx++]);
            }
            return sb.toString();
        }

        // Mixed values: size the literals exactly and leave the old slack for
        // the parts whose rendered length is not known until `String.valueOf`.
        int estimate = 0;
        for (String p : parts) {
            estimate += (p != null) ? p.length() : 16;
        }
        StringBuilder sb = new StringBuilder(estimate);
        int exprIdx = 0;
        for (String p : parts) {
            if (p == null) {
                sb.append(interpolationText(exprValues[exprIdx++]));
            } else {
                sb.append(p);
            }
        }
        return sb.toString();
    }

    /**
     * Boundary helper: fold interleaved spread sources + explicit
     * fields into a new MezzeRecord. Later entries in insertion order
     * override same-named earlier ones — matches
     * {@link com.mezze.interpreter.nodes.record.RecordSpreadNode}
     * merge semantics.
     */
    @TruffleBoundary
    private static MezzeRecord buildSpreadRecord(String[] entryNames, Object[] values) {
        java.util.LinkedHashMap<String, Object> merged = new java.util.LinkedHashMap<>();
        for (int i = 0; i < entryNames.length; i++) {
            String name = entryNames[i];
            if ("__spread__".equals(name)) {
                Object v = values[i];
                if (!(v instanceof MezzeRecord src)) {
                    throw new RuntimeException("Cannot spread non-record value");
                }
                Shape s = src.getShape();
                for (int j = 0; j < s.getFieldCount(); j++) {
                    String fieldName = s.getFieldName(j);
                    merged.put(fieldName, src.getField(fieldName));
                }
            } else {
                merged.put(name, values[i]);
            }
        }
        String[] resultNames = merged.keySet().toArray(new String[0]);
        Object[] resultValues = merged.values().toArray(new Object[0]);
        return buildAllObjectRecord(resultNames, resultValues);
    }

    /**
     * Boundary helper: apply update fields to a source record. Preserves
     * the source record's field order + adds any brand-new update
     * names at the tail, all in Object storage. Overrides for an
     * existing name replace that field's value; new names extend the
     * shape.
     */
    @TruffleBoundary
    private static MezzeRecord buildUpdatedRecord(MezzeRecord source, String[] updateNames, Object[] updateValues) {
        Shape srcShape = source.getShape();
        int srcCount = srcShape.getFieldCount();
        // Compute final field name list: source fields (in order), then
        // any update names not already in source.
        java.util.LinkedHashMap<String, Object> merged = new java.util.LinkedHashMap<>(srcCount + updateNames.length);
        for (int i = 0; i < srcCount; i++) {
            merged.put(srcShape.getFieldName(i), source.getField(srcShape.getFieldName(i)));
        }
        for (int i = 0; i < updateNames.length; i++) {
            merged.put(updateNames[i], updateValues[i]);
        }
        String[] resultNames = merged.keySet().toArray(new String[0]);
        Object[] resultValues = merged.values().toArray(new Object[0]);
        return buildAllObjectRecord(resultNames, resultValues);
    }

    @TruffleBoundary
    private static MezzeRecord buildAllObjectRecord(String[] fieldNames, Object[] values) {
        Shape shape = com.mezze.interpreter.values.ShapeCache.getOrCreateAllObjects(fieldNames);
        Object[] objectFields = new Object[fieldNames.length];
        System.arraycopy(values, 0, objectFields, 0, fieldNames.length);
        return new MezzeRecord(shape, EMPTY_LONGS, EMPTY_DOUBLES, objectFields);
    }
}
