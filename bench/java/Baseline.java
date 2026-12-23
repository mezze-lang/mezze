// THE JAVA BASELINE. Mezze's target is Java: parity is the goal, beating it is
// the win (user, 2026-12-13). Before this file, 102 bench cases carried ZERO
// external comparands — every number was ps/iter against Mezze's own loop
// control, so nothing said whether a row was 2x or 50x off what is achievable.
//
// EACH KERNEL MIRRORS A SPECIFIC MEZZE KERNEL, named in its comment, at the SAME
// n, so the ratio is a comparison and not an impression.
//
// METHOD, matched to bench/scripts/ab.sh and the cases' own harness:
//   - one kernel per process (selected by argv[0]), so no kernel's warm-up
//     pollutes another's call sites;
//   - 3 warmup passes then 3 timed, MIN reported, because the minimum is the
//     least-disturbed run on a shared box;
//   - every kernel returns a checksum that is printed, so nothing is dead code
//     the JIT may delete — the failure this guards is a kernel that reads as
//     infinitely fast because its result was never used.
//
// FLAGS: run through run.sh, which passes the SAME GC and heap options the Mezze
// launcher uses. That is deliberate: SerialGC and NewRatio=1 change what an
// allocation costs, and three of these kernels allocate per iteration. Comparing
// Mezze-under-SerialGC against Java-under-G1 would measure the collector.
public final class Baseline {

    /** 1. COUNTED LOOP — `recsplit` kernel 6 / `coresurface` kernel 1.
     *  Mezze spells this as a self tail call, which its compiler turns into a
     *  loop; Java spells it as a loop. Both are loops, so this is the floor
     *  comparison: what one iteration of nothing costs in each language. */
    static long loop(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += i;
        return acc;
    }

    /** A two-long record, the peer of Mezze's `{ a, b }`. Final fields, so the
     *  JIT may scalar-replace it exactly as Graal may for a MezzeRecord. */
    static final class Rec {
        final long a;
        final long b;
        Rec(long a, long b) { this.a = a; this.b = b; }
    }

    /** 2. CARRIED RECORD — `recsplit` kernel 4 ("carried, explicit") and kernel
     *  5 ("carried, spread"). Java has no spread, so this ONE kernel is the
     *  comparand for BOTH Mezze spellings: k4 is Mezze written the way Java has
     *  to be written, and k5 is the idiom a Mezze program actually uses. The
     *  record is carried across iterations, so it cannot be erased as a dead
     *  temporary. */
    static long carriedRecord(long n) {
        long acc = 0;
        Rec r = new Rec(0, 7);
        for (long i = n; i > 0; i--) {
            acc += r.a;
            r = new Rec(i, r.b);
        }
        return acc + r.a;
    }

    /** 3. STRING CONCAT — `allocsurface` kernel 3. Two one-character literals
     *  joined and the length taken, so the result is used. `concat` rather than
     *  `+`: Mezze's native calls `String.concat` because `+`'s
     *  `StringConcatHelper` is on native-image's blocklist, and the point here
     *  is to compare the same operation. */
    static long strConcat(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += "a".concat("b").length();
        return acc;
    }

    /** 4. MAP GET — `allocsurface` kernel 5. A map built ONCE outside the loop
     *  and one lookup per iteration, which is the shape that case measures.
     *  `HashMap` is Java's idiomatic answer; Mezze's is a persistent trie, so
     *  this ratio is partly a data-structure choice and the README says so. */
    static long mapGet(long n) {
        java.util.HashMap<Long, Long> m = new java.util.HashMap<>();
        m.put(1L, 1L);
        long acc = 0;
        for (long i = n; i > 0; i--) {
            Long v = m.get(1L);
            acc += (v == null ? 0 : v);
        }
        return acc;
    }

    /** A sink the JIT cannot reason about, so a result cannot be folded away
     *  and an object cannot be scalar-replaced merely because it stays local. */
    public static volatile long SINK;

    /** 8. SEEDED RANDOM DRAW — the peer of `random_cost` kernel 3
     *  (`random_int` over a wide range). Mezze's only `impl Random` is
     *  `SeededRandom`, which is `java.util.Random` seeded and held per context,
     *  so this is the same generator doing the same work: the ratio is Mezze's
     *  call path, not its algorithm. The generator is built ONCE, as Mezze's is
     *  installed once outside the loop. */
    static long randomDraw(long n) {
        java.util.Random rng = new java.util.Random(42);
        long acc = 0;
        for (long i = n; i > 0; i--) acc += rng.nextLong(0, 1_000_001L) >= 0 ? 1 : 0;
        return acc;
    }

    /** 5. DEPENDENT CHAIN — the HONEST floor comparison, and the reason kernel 1
     *  is not it. `acc += i` is vectorisable: C2 turns kernel 1 into a SIMD sum
     *  and reports 53 ps/iter, which is 0.16 CPU cycles an iteration. Mezze's
     *  loop cannot vectorise, so comparing the two measures vectorisation and
     *  calls it a language gap. Here each iteration DEPENDS on the previous
     *  result, so neither side can vectorise and the ratio is about dispatch. */
    static long dependentChain(long n) {
        long acc = 1;
        for (long i = n; i > 0; i--) acc = acc * 31 + i;
        return acc;
    }

    /** 6. STRING CONCAT, NON-CONSTANT — the honest peer of `allocsurface` k3.
     *  Kernel 3 joins two LITERALS, so the whole expression is loop-invariant
     *  and 38 ps/iter is the JIT having hoisted it. Here one side varies with
     *  the loop, so a string is really built every iteration. */
    static long strConcatVarying(long n) {
        long acc = 0;
        String[] alphabet = {"a", "b", "c", "d", "e", "f", "g", "h"};
        for (long i = n; i > 0; i--) acc += alphabet[(int) (i & 7)].concat("b").length();
        return acc;
    }

    /** 7. CARRIED RECORD THAT ESCAPES — the honest peer of `recsplit` k4. Kernel
     *  2 reports 51 ps/iter because the record never leaves the method and
     *  escape analysis deletes it; Mezze allocates for real there (37 young
     *  collections in the same shape). Publishing one side's allocation against
     *  the other side's elided allocation is not a comparison. Writing the field
     *  to a volatile sink forces the object to exist. */
    static long carriedRecordEscaping(long n) {
        long acc = 0;
        Rec r = new Rec(0, 7);
        for (long i = n; i > 0; i--) {
            acc += r.a;
            r = new Rec(i, r.b);
            SINK = r.a;
        }
        return acc + r.a;
    }

    /** A stackless control-flow exception, the shape Mezze's
     *  `AbortPerformException` already is (it passes `super(null, null, 0, null)`
     *  to suppress capture). */
    static final class Signal extends RuntimeException {
        final long value;
        Signal(long value) { super(null, null, false, false); this.value = value; }
    }

    static long thrower(long i) { throw new Signal(1); }

    /** 9. THROW AND CATCH PER ITERATION — the peer of `effectsurface` kernel 6
     *  minus kernel 5, which is what Mezze's `abort` costs. Mezze's abort throws
     *  a stackless Truffle exception from one call target and catches it in
     *  another; this is the same shape in plain Java, and it is the number that
     *  decides whether replacing the throw with a sentinel return is worth a
     *  redesign of the effect runtime, or whether Mezze's abort is already
     *  within reach of what a JVM throw costs. */
    static long throwCatch(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) {
            try {
                acc += thrower(i);
            } catch (Signal s) {
                acc += s.value;
            }
        }
        return acc;
    }

    /** Four implementations, so the call site goes MEGAMORPHIC and C2 cannot
     *  inline the thrower into the catcher. */
    interface Thrower { long go(long i); }

    static final Thrower[] THROWERS = {
        i -> { throw new Signal(1); },
        i -> { throw new Signal(1); },
        i -> { throw new Signal(1); },
        i -> { throw new Signal(1); },
    };

    /** 10. THROW AND CATCH THAT CANNOT BE ELIDED — the HONEST peer of Mezze's
     *  abort, and the reason kernel 9 is not it.
     *
     *  Kernel 9 reports 20 ps because C2 inlines the throwing method into the
     *  catching one, sees both ends and compiles the pair to a branch. Mezze's
     *  abort cannot be elided — BDSL catches through a handler table inside the
     *  generated interpreter — so comparing Mezze against an elided throw
     *  measures the ELISION, not the throw, and would report ~3 760x where the
     *  real figure is whatever a genuine unwind costs. Here the thrower is
     *  reached through a megamorphic interface call, so the pair survives. */
    static long throwCatchMegamorphic(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) {
            Thrower t = THROWERS[(int) (i & 3)];
            try {
                acc += t.go(i);
            } catch (Signal s) {
                acc += s.value;
            }
        }
        return acc;
    }

    // ---- ABILITY DISPATCH comparands -------------------------------------
    // Mezze's `Ability.op {}` resolves an impl and calls its operation. Java's
    // nearest equivalent is an interface call, and the ratio depends entirely on
    // whether the call site is monomorphic, so BOTH are measured: a Mezze
    // ability site with one impl should be compared with 11, and one with many
    // impls with 12.

    interface Adder { long add(long a, long b); }

    static final Adder ONE_IMPL = (a, b) -> a + b;

    static final Adder[] MANY_IMPLS = {
        (a, b) -> a + b,
        (a, b) -> a + b + 0,
        (a, b) -> (a + b) | 0,
        (a, b) -> (a + b) ^ 0,
    };

    /** 11. ONE IMPL — the peer of a Mezze ability with a single impl, where the
     *  call site is monomorphic and the JIT can inline through it. */
    static long abilityMono(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc = ONE_IMPL.add(acc, i);
        return acc;
    }

    /** 12. FOUR IMPLS — megamorphic, so the JIT cannot inline the callee and
     *  must dispatch. This is the honest upper bound for ability dispatch, and
     *  the pair 11/12 brackets whatever Mezze does. */
    static long abilityMega(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc = MANY_IMPLS[(int) (i & 3)].add(acc, i);
        return acc;
    }

    /** 13. SPAWN AND JOIN a virtual thread — the peer of Mezze's spawn/await,
     *  which `project_bdsl_yield_vs_boxing_elimination` prices at 842 ns. Loom
     *  is the right comparand because Mezze's tasks are not OS threads either.
     *  n is small by necessity: this allocates a thread per iteration. */
    static long spawnJoin(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) {
            final long v = i;
            final long[] box = new long[1];
            Thread t = Thread.ofVirtual().unstarted(() -> box[0] = v);
            t.start();
            try { t.join(); } catch (InterruptedException e) { throw new RuntimeException(e); }
            acc += box[0];
        }
        return acc;
    }

    /** DEPTH of the three recursion kernels below, from argv[2]. The Mezze peer
     *  (`surface:37`) takes its depth from argv[3] for the same reason: one build
     *  has to sweep every depth, because the per-frame cost was suspected of
     *  being depth-dependent and turned out to be flat. */
    static int recDepth = 1024;

    /** 14. NON-TAIL SELF-RECURSION, PRIMITIVE — `surface:37`.
     *  Deliberately NOT tail recursive: the `+` happens after the call returns,
     *  so no compiler on either side may turn it into a loop. This is the
     *  comparand the 4.4x was measured against. */
    static long rsumPrim(long n) {
        return n <= 0 ? 0 : n + rsumPrim(n - 1);
    }
    static long recPrim(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += rsumPrim(recDepth);
        return acc;
    }

    /** 15. THE SAME RECURSION, BOXED. One mechanism added to kernel 14 and
     *  nothing else: the argument and the result cross the call as `Long`
     *  instead of `long`. Mezze's `CallDirect1` passes `Object`, so every frame
     *  past the inlining horizon boxes — and above depth 127 the `Long.valueOf`
     *  cache stops absorbing it. Its gap to 14 is the PRICE OF BOXING ALONE. */
    static Object rsumBoxed(Object n) {
        long v = (Long) n;
        return v <= 0 ? 0L : v + (Long) rsumBoxed(v - 1);
    }
    static long recBoxed(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (Long) rsumBoxed((long) recDepth);
        return acc;
    }

    /** 16. THE SAME RECURSION, THROUGH TRUFFLE'S ACTUAL ABI. Kernel 15 plus the
     *  `Object[]` every `CallTarget.call` allocates for its arguments. This is
     *  the shape a Mezze frame really has, written in Java, so its distance from
     *  kernel 14 is the whole cost of the calling convention — and whatever gap
     *  REMAINS between this and Mezze is the part the convention does NOT
     *  explain. */
    static Object rsumArr(Object[] a) {
        long v = (Long) a[0];
        return v <= 0 ? 0L : v + (Long) rsumArr(new Object[] { v - 1 });
    }
    static long recArr(long n) {
        long acc = 0;
        for (long i = n; i > 0; i--) acc += (Long) rsumArr(new Object[] { (long) recDepth });
        return acc;
    }

    // ── 17-20. A FOLD WITH A LAMBDA over 200 000 elements — the peers of
    // `bench/cases/collfold` kernels 9-12. `n` is the number of ELEMENTS folded in
    // total, so ps/iter here is ps per element, as that case reports. The lambda is
    // passed in, as Mezze's callback is; what the JIT then makes of it (inlining,
    // vectorising the add) is Java's honest answer and is why the add and the max
    // are separate rows. Added 2026-12-18: the Mezze rows had no comparand at all.
    static final int FOLD_ELEMS = 200_000;
    static final long[] FOLD_ARR = new long[FOLD_ELEMS];
    static final java.util.HashSet<Long> FOLD_SET = new java.util.HashSet<>();
    static final java.util.LinkedList<Long> FOLD_LIST = new java.util.LinkedList<>();
    static {
        for (int i = 0; i < FOLD_ELEMS; i++) { FOLD_ARR[i] = i; FOLD_SET.add((long) i); FOLD_LIST.add((long) i); }
    }
    static long foldArr(long init, java.util.function.LongBinaryOperator f) {
        long acc = init;
        for (long x : FOLD_ARR) acc = f.applyAsLong(acc, x);
        return acc;
    }
    static long foldBoxed(Iterable<Long> xs, long init, java.util.function.LongBinaryOperator f) {
        long acc = init;
        for (Long x : xs) acc = f.applyAsLong(acc, x);
        return acc;
    }
    static long foldArrAdd(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = foldArr(1, (acc, x) -> acc + x);
        return r;
    }
    static long foldArrMax(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = foldArr(0, (acc, x) -> x > acc ? x : acc);
        return r;
    }
    // STAGES AND PREDICATES WITH A LAMBDA, the comparands for `bench/cases/collfold`
    // kernels 17, 18, 21 and 23: the callback goes through a functional interface, as
    // it does in the Mezze source, and the walk is over the same long[].
    static long countArr(java.util.function.LongPredicate p) {
        long c = 0;
        for (long x : FOLD_ARR) if (p.test(x)) c++;
        return c;
    }
    static long mapSumArr(java.util.function.LongUnaryOperator f) {
        long acc = 0;
        for (long x : FOLD_ARR) acc += f.applyAsLong(x);
        return acc;
    }
    static long filterSumArr(java.util.function.LongPredicate p) {
        long acc = 0;
        for (long x : FOLD_ARR) if (p.test(x)) acc += x;
        return acc;
    }
    // A MAP FOLD: `map::fold { m, init, f = { acc, k, v } -> acc + v }` — the comparand
    // for `collfold` kernel 7. A HashMap<Long, Long> with the same 200 000 keys, walked
    // by entry, the folder a three-argument lambda.
    interface Fold3 { long apply(long acc, long k, long v); }
    static final java.util.HashMap<Long, Long> FOLD_MAP = new java.util.HashMap<>();
    static { for (int i = 0; i < FOLD_ELEMS; i++) FOLD_MAP.put((long) i, (long) i); }
    static long foldMap(long init, Fold3 f) {
        long acc = init;
        for (var e : FOLD_MAP.entrySet()) acc = f.apply(acc, e.getKey(), e.getValue());
        return acc;
    }
    static long foldMapValues(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = foldMap(0, (acc, k, v) -> acc + v);
        return r;
    }
    static long countEven(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = countArr(x -> x % 2 == 0);
        return r;
    }
    static long countIf(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = countArr(x -> x % 2 == 0 ? x > 10 : false);
        return r;
    }
    static long filterMod3Sum(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = filterSumArr(x -> x % 3 == 0);
        return r;
    }
    static long mapIfSum(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = mapSumArr(x -> x % 2 == 0 ? x : 0);
        return r;
    }
    static long foldSetAdd(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = foldBoxed(FOLD_SET, 1, (acc, x) -> acc + x);
        return r;
    }
    static long foldListAdd(long n) {
        long r = 0;
        for (long i = n / FOLD_ELEMS; i > 0; i--) r = foldBoxed(FOLD_LIST, 1, (acc, x) -> acc + x);
        return r;
    }

    // ── kernels 26-33: PARALLEL streams, the peer of `bench/cases/parallelops`. ──
    // One million elements 0..n-1, on the common ForkJoin pool. The regime caps the JVM
    // at four processors (run.sh), and the Mezze side runs under the same options, so
    // both use at most four cores. ps per ELEMENT, except 33 (ps per join).
    static final int PAR_ELEMS = 1_000_000;
    static final long[] PAR_ARR = new long[PAR_ELEMS];
    static { for (int i = 0; i < PAR_ELEMS; i++) PAR_ARR[i] = i; }
    static long parPasses(long n, java.util.function.LongSupplier pass) {
        long r = 0;
        for (long i = n / PAR_ELEMS; i > 0; i--) r = pass.getAsLong();
        return r;
    }
    static long parSum(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().sum()); }
    static long parMap(long n) { return parPasses(n, () -> {
        long[] m = java.util.Arrays.stream(PAR_ARR).parallel().map(x -> x * 2 + 1).toArray();
        long t = 0; for (long x : m) t += x; return t; }); }
    static long parFilter(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().filter(x -> x % 3 == 0).toArray().length); }
    static long parFold(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().map(x -> x * x % 7).sum()); }
    static long parCount(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().filter(x -> x % 3 == 0).count()); }
    static long parAny(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().anyMatch(x -> x < 0) ? 1 : 0); }
    static long parReduce(long n) { return parPasses(n, () -> java.util.Arrays.stream(PAR_ARR).parallel().reduce(Long::sum).orElse(0)); }
    static final class Const extends java.util.concurrent.RecursiveTask<Long> {
        final long v; Const(long v) { this.v = v; }
        @Override protected Long compute() { return v; }
    }
    static long parJoin(long n) {
        long t = 0;
        for (long i = 0; i < n; i++) {
            Const l = new Const(i), r = new Const(1);
            java.util.concurrent.ForkJoinTask.invokeAll(l, r);
            t += l.join() + r.join();
        }
        return t;
    }

    // Frac, as FracNatives does it: sign-normalised, reduced by a long gcd on every make.
    record Frac(long num, long den) {}
    static long fgcd(long a, long b) { while (b != 0) { long t = b; b = a % b; a = t; } return a; }
    static Frac fmake(long n, long d) {
        if (d < 0) { n = -n; d = -d; }
        long g = fgcd(Math.abs(n), d);
        return new Frac(n / g, d / g);
    }
    static Frac fadd(Frac l, Frac r) { return fmake(l.num * r.den + r.num * l.den, l.den * r.den); }

    /** fracops k2: numerator (add (make (x+1) 7) (make 3 5)), one per element. */
    static long fracAdd(long n) {
        long t = 0;
        for (long x = 0; x < n; x++) t += fadd(fmake(x + 1, 7), fmake(3, 5)).num;
        return t;
    }

    /** fracops k7: numerator (from_int x) — no gcd, a record in and out. */
    static long fracFromInt(long n) {
        long t = 0;
        for (long x = 0; x < n; x++) t += new Frac(x, 1).num;
        return t;
    }

    public static void main(String[] args) {
        int k = args.length > 0 ? Integer.parseInt(args[0]) : 1;
        long n = args.length > 1 ? Long.parseLong(args[1]) : 200_000_000L;
        if (args.length > 2) recDepth = Integer.parseInt(args[2]);
        String label;
        java.util.function.LongUnaryOperator f;
        switch (k) {
            case 1 -> { label = "1 counted loop   "; f = Baseline::loop; }
            case 2 -> { label = "2 carried record "; f = Baseline::carriedRecord; }
            case 3 -> { label = "3 str concat     "; f = Baseline::strConcat; }
            case 4 -> { label = "4 map get        "; f = Baseline::mapGet; }
            case 5 -> { label = "5 dependent chain"; f = Baseline::dependentChain; }
            case 6 -> { label = "6 str concat vary"; f = Baseline::strConcatVarying; }
            case 7 -> { label = "7 record escaping"; f = Baseline::carriedRecordEscaping; }
            case 8 -> { label = "8 random draw    "; f = Baseline::randomDraw; }
            case 9 -> { label = "9 throw/catch    "; f = Baseline::throwCatch; }
            case 10 -> { label = "10 throw megamorph"; f = Baseline::throwCatchMegamorphic; }
            case 11 -> { label = "11 ability mono   "; f = Baseline::abilityMono; }
            case 12 -> { label = "12 ability mega   "; f = Baseline::abilityMega; }
            case 13 -> { label = "13 spawn+join vthr"; f = Baseline::spawnJoin; }
            case 14 -> { label = "14 rec prim       "; f = Baseline::recPrim; }
            case 15 -> { label = "15 rec boxed      "; f = Baseline::recBoxed; }
            case 16 -> { label = "16 rec Object[]   "; f = Baseline::recArr; }
            case 17 -> { label = "17 fold long[] add"; f = Baseline::foldArrAdd; }
            case 18 -> { label = "18 fold long[] max"; f = Baseline::foldArrMax; }
            case 19 -> { label = "19 fold HashSet add"; f = Baseline::foldSetAdd; }
            case 20 -> { label = "20 fold LinkedList"; f = Baseline::foldListAdd; }
            case 21 -> { label = "21 count x%2==0   "; f = Baseline::countEven; }
            case 22 -> { label = "22 count, if      "; f = Baseline::countIf; }
            case 23 -> { label = "23 filter%3 + sum "; f = Baseline::filterMod3Sum; }
            case 24 -> { label = "24 map if + sum   "; f = Baseline::mapIfSum; }
            case 25 -> { label = "25 fold HashMap v "; f = Baseline::foldMapValues; }
            case 26 -> { label = "26 par sum        "; f = Baseline::parSum; }
            case 27 -> { label = "27 par map + sum  "; f = Baseline::parMap; }
            case 28 -> { label = "28 par filter     "; f = Baseline::parFilter; }
            case 29 -> { label = "29 par fold       "; f = Baseline::parFold; }
            case 30 -> { label = "30 par count      "; f = Baseline::parCount; }
            case 31 -> { label = "31 par any (none) "; f = Baseline::parAny; }
            case 32 -> { label = "32 par reduce     "; f = Baseline::parReduce; }
            case 33 -> { label = "33 par join (2)   "; f = Baseline::parJoin; }
            case 34 -> { label = "34 frac add       "; f = Baseline::fracAdd; }
            case 35 -> { label = "35 frac from_int  "; f = Baseline::fracFromInt; }
            default -> { System.out.println("usage: Baseline <1-35> <n> [recDepth]"); return; }
        }
        long checksum = 0;
        for (int w = 0; w < 3; w++) checksum = f.applyAsLong(n);
        long best = Long.MAX_VALUE;
        for (int r = 0; r < 3; r++) {
            long t0 = System.nanoTime();
            checksum = f.applyAsLong(n);
            long dt = System.nanoTime() - t0;
            if (dt < best) best = dt;
        }
        // ps/iter, the unit every Mezze case reports, so the two are comparable
        // without arithmetic at the reader's end.
        System.out.printf("%s %8d ps/iter  sum=%d%n", label, (best * 1000L) / n, checksum);
    }
}
