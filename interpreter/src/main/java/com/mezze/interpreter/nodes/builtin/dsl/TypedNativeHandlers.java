package com.mezze.interpreter.nodes.builtin.dsl;

import java.util.HashMap;

/**
 * Typed-signature registry for hot native ops that BDSL can dispatch
 * without boxing. Each functional interface is a specialization keyed
 * by (arg-kinds, return-kind); a native op registers into whichever
 * table matches its signature.
 *
 * <p>The BDSL {@code CallNativeXX_Y} operations look up the typed
 * handler by name and invoke it with primitive-typed args. Truffle's
 * boxing elimination + JIT then inlines the handler body without any
 * Object[] alloc, without any {@link PositionalArgs} wrapper, and
 * without a {@link NativeHandler}.invoke interface dispatch.
 *
 * <p>Fallback: if a native op isn't registered typed, BDSL falls back
 * to the untyped {@link NativeHandlers} path with the Object[] +
 * PositionalArgs allocation cost. This is the same cost the pre-typed
 * BDSL had — no regression when the op isn't listed here.
 */
public final class TypedNativeHandlers {

    private TypedNativeHandlers() {}

    /**
     * (Object) -> long. The first OBJECT-RECEIVER shape.
     *
     * WHY A SHAPE AND NOT A FLAG. Every other shape here is
     * primitive-to-primitive, so an op taking an object receiver — which is
     * every collection op and every mut op — had nothing to match and fell to
     * `CallNativeScalar`: `@TruffleBoundary` over a `@Variadic Object[]`. That
     * boundary is the per-op floor, because behind it the array BDSL packs per
     * call cannot be scalar-replaced.
     *
     * The boundary cannot simply be dropped from `CallNativeScalar`, and that
     * was MEASURED: a per-op `peSafe` flag, marking even 18 plain field-access
     * cell ops, fails the native-image build with "Blocklisted methods are
     * reachable for runtime compilation". The operand there is the SHARED
     * `NativeHandler` with 300 implementations, so making it runtime-compilable
     * makes all 300 bodies reachable — including error paths like
     * `NativeHelpers.asLong`'s, which formats `value.javaClass.name` and pulls
     * SVM's reflection machinery in behind it. A narrow interface bounds that
     * to the bodies registered into it, which is why `CallNativeLL` has been
     * boundary-free all along with its five primitive-math implementations.
     *
     * MEASURED on `bench/cases/mutabi` at n=2e7, min of 3, against kernel 2 —
     * the same loop calling an ordinary Mezze function, which is the baseline
     * in the SAME loop regime (kernel 1 fuses and is not):
     *
     * <pre>
     *   2 ordinary call     658 ps/iter    3 young GCs
     *   3 read_int boundary 4196 ps/iter   14 young GCs
     *   3 read_int shape     659 ps/iter    7 young GCs   = 6.4x
     * </pre>
     *
     * A native call ends up costing what a Mezze call costs. `nativeCompile`
     * builds and `just native-test` passes with it.
     *
     * REGISTER BY METHOD REFERENCE, never through a Kotlin function type.
     * `::seqLen` adapts straight to this SAM with a primitive `long`
     * return; `(Any) -> Long` is `Function1<Object, java.lang.Long>` and
     * BOXES on every call. Routing 30 ops through a convenience helper
     * that took one measured 13-22x WORSE than the boundary it was
     * removing (`seq::size` 3 926 to 51 492 ps, `seq::get` 7 204 to
     * 157 109), and the same ops by method reference are 2.0-6.6x BETTER.
     * The helper is the one thing not to build here, which is why the
     * registrations in `MutOps` are spelled out one per line.
     *
     * (An earlier reading blamed the receiver classes for that regression,
     * because `MutableSeq` and friends carry 12-18 `@TruffleBoundary`
     * annotations where `MutableInt` carries none. Wrong: `size()`,
     * `getSafe` and `setSafe` are plain field and array access, and those
     * boundaries sit on other methods.)
     */
    @FunctionalInterface
    public interface OL {
        long invoke(Object a);
    }

    /** (Object) -> boolean. Emptiness tests and bool-cell reads. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OB {
        boolean invoke(Object a);
    }

    /** (Object) -> double. Float-cell reads. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OD {
        double invoke(Object a);
    }

    /** (Object) -> Object. One-argument ops returning a value or Unit. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OO {
        Object invoke(Object a);
    }

    /** (Object, long) -> Object. Indexed reads and int-cell updates. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OLO {
        Object invoke(Object a, long b);
    }

    /** (Object, double) -> Object. Float-cell updates. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface ODO {
        Object invoke(Object a, double b);
    }

    /** (Object, boolean) -> Object. Bool-cell writes. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OBO {
        Object invoke(Object a, boolean b);
    }

    /** (Object, Object) -> boolean. Membership tests. See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface OOB {
        boolean invoke(Object a, Object b);
    }

    /** (long) -> Object. A value built from one Int (`frac::from_int`). See {@link OL} for why a shape and not a flag. */
    @FunctionalInterface
    public interface LO {
        Object invoke(long a);
    }

    /** (double) -> Object. An Option or value built from one Float (`float::to_int`). See {@link OL}. */
    @FunctionalInterface
    public interface DO {
        Object invoke(double a);
    }

    /** (long, long) -> Object. A value built from two Ints (`frac::make`). See {@link OL}. */
    @FunctionalInterface
    public interface LLO {
        Object invoke(long a, long b);
    }

    /** (Object, Object) -> Object. Binary ops on boxed values (`frac::add`). See {@link OL}. */
    @FunctionalInterface
    public interface OOO {
        Object invoke(Object a, Object b);
    }

    /** (Object, long, long) -> boolean. Three-operand mutation ops (2026-12-20 census). See {@link OL}. */
    @FunctionalInterface
    public interface OLLB {
        boolean invoke(Object a, long b, long c);
    }

    /** (Object, long, Object) -> boolean. Three-operand mutation ops (2026-12-20 census). See {@link OL}. */
    @FunctionalInterface
    public interface OLOB {
        boolean invoke(Object a, long b, Object c);
    }

    /** (Object, Object, Object) -> Object. Three-operand mutation ops (2026-12-20 census). See {@link OL}. */
    @FunctionalInterface
    public interface OOOO {
        Object invoke(Object a, Object b, Object c);
    }

    /** (Object, long, long) -> Object. Three-operand mutation ops (2026-12-20 census). See {@link OL}. */
    @FunctionalInterface
    public interface OLLO {
        Object invoke(Object a, long b, long c);
    }

    /** (Object, long, Object) -> Object. Three-operand mutation ops (2026-12-20 census). See {@link OL}. */
    @FunctionalInterface
    public interface OLOO {
        Object invoke(Object a, long b, Object c);
    }

    /** () -> Object. A zero-operand native (`datetime::utc`). See {@link OL}. */
    @FunctionalInterface
    public interface Z {
        Object invoke();
    }

    /** (Object, Object) -> long. Two receivers to an Int (`datetime::day { i, z }`). See {@link OL}. */
    @FunctionalInterface
    public interface OOL {
        long invoke(Object a, Object b);
    }

    /** (Object, Object, Object) -> boolean: `atom::compare_and_set`. See {@link OL}. */
    @FunctionalInterface
    public interface OOOB {
        boolean invoke(Object a, Object b, Object c);
    }

    /** (Object, long) -> boolean: `waitgroup::wait_timeout`. See {@link OL}. */
    @FunctionalInterface
    public interface OLB {
        boolean invoke(Object a, long b);
    }

    /** (long, long) -> long. */
    @FunctionalInterface
    public interface LLL {
        long invoke(long a, long b);
    }

    /**
     * `(long, long, long) -> long`. Added for `__native_seeded_random_int`,
     * whose arguments are `seed`, `min` and `max`: the three-long shape was the
     * one gap that kept the whole `random` module on the record ABI, where
     * `CallNativeRecord` is priced at ~20 544 ps and `random_int` measures
     * 16 081 against Java's 2 311 for the same draw.
     */
    public interface LLLL {
        long invoke(long a, long b, long c);
    }

    /** (long) -> long. */
    @FunctionalInterface
    public interface LL {
        long invoke(long a);
    }

    /** (long, long) -> boolean. Used for int comparison ops. */
    @FunctionalInterface
    public interface LLB {
        boolean invoke(long a, long b);
    }

    /**
     * THE GROWING Int (2026-12-21): an LLL / LL / LLB handler that ALSO answers for Int values past 64 bits
     * (`java.math.BigInteger`) and for a long result that overflows. `invoke` stays the long fast path and
     * throws ArithmeticException on overflow; the CallNative op then moves the site to `big`, which takes and
     * returns Int values in either form (BigInts). A handler without a big form gets its BigInteger operands
     * SATURATED to the long range (an index, a count, a size).
     */
    public interface GrowLLL extends LLL {
        Object big(Object a, Object b);
    }

    public interface GrowLL extends LL {
        Object big(Object a);
    }

    public interface GrowLLB extends LLB {
        boolean big(Object a, Object b);
    }

    public interface GrowLO extends LO {
        Object big(Object a);
    }

    public interface GrowLD extends LD {
        double big(Object a);
    }

    @FunctionalInterface
    public interface BigToDouble { double apply(Object a); }

    public static void registerGrowLO(String name, LO fast, BigUn big) {
        lo.put(name, new GrowLO() {
            @Override public Object invoke(long a) { return fast.invoke(a); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a) { return big.apply(a); }
        });
    }

    public static void registerGrowLD(String name, LD fast, BigToDouble big) {
        ld.put(name, new GrowLD() {
            @Override public double invoke(long a) { return fast.invoke(a); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public double big(Object a) { return big.apply(a); }
        });
    }

    @FunctionalInterface
    public interface BigBin { Object apply(Object a, Object b); }

    @FunctionalInterface
    public interface BigUn { Object apply(Object a); }

    @FunctionalInterface
    public interface BigPred { boolean apply(Object a, Object b); }

    public static void registerGrowLLL(String name, LLL fast, BigBin big) {
        lll.put(name, new GrowLLL() {
            @Override public long invoke(long a, long b) { return fast.invoke(a, b); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a, Object b) { return big.apply(a, b); }
        });
    }

    public static void registerGrowLL(String name, LL fast, BigUn big) {
        ll.put(name, new GrowLL() {
            @Override public long invoke(long a) { return fast.invoke(a); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a) { return big.apply(a); }
        });
    }

    /** (long, long) -> Object whose arguments may have GROWN past 64 bits: `frac::make`. */
    public interface GrowLLO extends LLO {
        Object big(Object a, Object b);
    }

    public static void registerGrowLLO(String name, LLO fast, BigBin big) {
        llo.put(name, new GrowLLO() {
            @Override public Object invoke(long a, long b) { return fast.invoke(a, b); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a, Object b) { return big.apply(a, b); }
        });
    }

    /**
     * (Object) -> long whose result may have GROWN past 64 bits (`frac::numerator`, `mut_int_read`): the
     * long form throws ArithmeticException when the answer does not fit, and the call site moves to [big].
     */
    public interface GrowOL extends OL {
        Object big(Object a);
    }

    /** (Object, long) -> Object whose long argument may have GROWN: the mutable Int cell's updates. */
    public interface GrowOLO extends OLO {
        Object big(Object a, Object b);
    }

    public static void registerGrowOLO(String name, OLO fast, BigBin big) {
        olo.put(name, new GrowOLO() {
            @Override public Object invoke(Object a, long b) { return fast.invoke(a, b); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a, Object b) { return big.apply(a, b); }
        });
    }

    /** (Object, long, long) -> boolean whose long arguments may have GROWN: the mutable Int's compare-and-swap. */
    public interface GrowOLLB extends OLLB {
        boolean big(Object a, Object b, Object c);
    }

    @FunctionalInterface
    public interface BigTriPred { boolean apply(Object a, Object b, Object c); }

    public static void registerGrowOLLB(String name, OLLB fast, BigTriPred big) {
        ollb_.put(name, new GrowOLLB() {
            @Override public boolean invoke(Object a, long b, long c) { return fast.invoke(a, b, c); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public boolean big(Object a, Object b, Object c) { return big.apply(a, b, c); }
        });
    }

    public static void registerGrowOL(String name, OL fast, BigUn big) {
        ol.put(name, new GrowOL() {
            @Override public long invoke(Object a) { return fast.invoke(a); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public Object big(Object a) { return big.apply(a); }
        });
    }

    public static void registerGrowLLB(String name, LLB fast, BigPred big) {
        llb.put(name, new GrowLLB() {
            @Override public boolean invoke(long a, long b) { return fast.invoke(a, b); }
            @Override @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary public boolean big(Object a, Object b) { return big.apply(a, b); }
        });
    }

    /** (double, double) -> double. */
    @FunctionalInterface
    public interface DDD {
        double invoke(double a, double b);
    }

    /** (double, double, double) -> double: `float::clamp`, the Float twin of {@link LLLL}. */
    @FunctionalInterface
    public interface DDDD {
        double invoke(double a, double b, double c);
    }

    /** (double) -> double. */
    @FunctionalInterface
    public interface DD {
        double invoke(double a);
    }

    /** (double, double) -> boolean. Used for float comparisons. */
    @FunctionalInterface
    public interface DDB {
        boolean invoke(double a, double b);
    }

    /** (double) -> boolean. Used for float predicates (is_nan, is_infinite). */
    @FunctionalInterface
    public interface DB {
        boolean invoke(double a);
    }

    /** (long) -> double. Used for int→float conversions. */
    @FunctionalInterface
    public interface LD {
        double invoke(long a);
    }

    /** (double) -> long. Used for float→int conversions (Math.round). */
    @FunctionalInterface
    public interface DL {
        long invoke(double a);
    }

    /** (boolean) -> boolean. */
    @FunctionalInterface
    public interface BB {
        boolean invoke(boolean a);
    }

    /** (boolean, boolean) -> boolean. */
    @FunctionalInterface
    public interface BBB {
        boolean invoke(boolean a, boolean b);
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, OL> ol = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OB> ob = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OD> od = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OO> oo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLO> olo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, ODO> odo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OBO> obo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OOB> oob = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLLB> ollb_ = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLOB> olob_ = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OOOO> oooo_ = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLLO> ollo_ = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLOO> oloo_ = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Z> z0 = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OOL> ool = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OOOB> ooob = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OLB> olb = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LO> lo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DO> dob = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DDDD> dddd = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LLO> llo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, OOO> ooo = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LLL> lll = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LLLL> llll = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LL> ll = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LLB> llb = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DDD> ddd = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DD> dd = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DDB> ddb = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DB> db = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, LD> ld = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, DL> dl = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, BB> bb = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, BBB> bbb = new java.util.concurrent.ConcurrentHashMap<>();

    public static void registerOL(String name, OL fn) { ol.put(name, fn); }
    public static void registerOB(String name, OB fn) { ob.put(name, fn); }
    public static void registerOD(String name, OD fn) { od.put(name, fn); }
    public static void registerOO(String name, OO fn) { oo.put(name, fn); }
    public static void registerOLO(String name, OLO fn) { olo.put(name, fn); }
    public static void registerODO(String name, ODO fn) { odo.put(name, fn); }
    public static void registerOBO(String name, OBO fn) { obo.put(name, fn); }
    public static void registerOOB(String name, OOB fn) { oob.put(name, fn); }
    public static void registerOLLB(String name, OLLB fn) { ollb_.put(name, fn); }
    public static void registerOLOB(String name, OLOB fn) { olob_.put(name, fn); }
    public static void registerOOOO(String name, OOOO fn) { oooo_.put(name, fn); }
    public static void registerOLLO(String name, OLLO fn) { ollo_.put(name, fn); }
    public static void registerOLOO(String name, OLOO fn) { oloo_.put(name, fn); }
    public static void registerZ(String name, Z fn) { z0.put(name, fn); }
    public static void registerOOL(String name, OOL fn) { ool.put(name, fn); }
    public static void registerOOOB(String name, OOOB fn) { ooob.put(name, fn); }
    public static void registerOLB(String name, OLB fn) { olb.put(name, fn); }
    public static void registerLO(String name, LO fn) { lo.put(name, fn); }
    public static void registerDO(String name, DO fn) { dob.put(name, fn); }
    public static void registerDDDD(String name, DDDD fn) { dddd.put(name, fn); }
    public static void registerLLO(String name, LLO fn) { llo.put(name, fn); }
    public static void registerOOO(String name, OOO fn) { ooo.put(name, fn); }
    public static void registerLLL(String name, LLL fn) { lll.put(name, fn); }
    public static void registerLLLL(String name, LLLL fn) { llll.put(name, fn); }
    public static void registerLL(String name, LL fn) { ll.put(name, fn); }
    public static void registerLLB(String name, LLB fn) { llb.put(name, fn); }
    public static void registerDDD(String name, DDD fn) { ddd.put(name, fn); }
    public static void registerDD(String name, DD fn) { dd.put(name, fn); }
    public static void registerDDB(String name, DDB fn) { ddb.put(name, fn); }
    public static void registerDB(String name, DB fn) { db.put(name, fn); }
    public static void registerLD(String name, LD fn) { ld.put(name, fn); }
    public static void registerDL(String name, DL fn) { dl.put(name, fn); }
    public static void registerBB(String name, BB fn) { bb.put(name, fn); }
    public static void registerBBB(String name, BBB fn) { bbb.put(name, fn); }

    public static OL lookupOL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ol.get(name); }
    public static OB lookupOB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ob.get(name); }
    public static OD lookupOD(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return od.get(name); }
    public static OO lookupOO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return oo.get(name); }
    public static OLO lookupOLO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return olo.get(name); }
    public static ODO lookupODO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return odo.get(name); }
    public static OBO lookupOBO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return obo.get(name); }
    public static OOB lookupOOB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return oob.get(name); }
    public static OLLB lookupOLLB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ollb_.get(name); }
    public static OLOB lookupOLOB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return olob_.get(name); }
    public static OOOO lookupOOOO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return oooo_.get(name); }
    public static OLLO lookupOLLO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ollo_.get(name); }
    public static OLOO lookupOLOO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return oloo_.get(name); }
    public static Z lookupZ(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return z0.get(name); }
    public static OOL lookupOOL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ool.get(name); }
    public static OOOB lookupOOOB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ooob.get(name); }
    public static OLB lookupOLB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return olb.get(name); }
    public static LO lookupLO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return lo.get(name); }
    public static DO lookupDO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return dob.get(name); }
    public static DDDD lookupDDDD(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return dddd.get(name); }
    public static LLO lookupLLO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return llo.get(name); }
    public static OOO lookupOOO(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ooo.get(name); }
    public static LLL lookupLLL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return lll.get(name); }
    public static LLLL lookupLLLL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return llll.get(name); }
    public static LL lookupLL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ll.get(name); }
    public static LLB lookupLLB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return llb.get(name); }
    public static DDD lookupDDD(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ddd.get(name); }
    public static DD lookupDD(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return dd.get(name); }
    public static DDB lookupDDB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ddb.get(name); }
    public static DB lookupDB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return db.get(name); }
    public static LD lookupLD(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return ld.get(name); }
    public static DL lookupDL(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return dl.get(name); }
    public static BB lookupBB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return bb.get(name); }
    public static BBB lookupBBB(String name) { NativeBootstrap.INSTANCE.ensureLoadedFor(name); return bbb.get(name); }
}
