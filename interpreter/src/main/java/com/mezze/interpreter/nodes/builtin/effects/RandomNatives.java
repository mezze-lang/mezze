package com.mezze.interpreter.nodes.builtin.effects;

import com.mezze.interpreter.runtime.NativeTypeMismatchException;

import com.mezze.interpreter.values.MezzeRecord;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Native implementations for random number generation.
 *
 * Operations:
 * - random_float: Generate random float in [0, 1)
 * - random_int: Generate random int in [min, max]
 * - random_nat: Generate random nat in [0, max]
 * - random_seed: Set seed for thread-local random
 * - seeded_random_*: Deterministic random with explicit seed
 */
public final class RandomNatives {

    private RandomNatives() {}

    // Thread-local random for proper concurrency
    private static final ThreadLocal<Random> THREAD_LOCAL_RANDOM =
        ThreadLocal.withInitial(Random::new);

    /**
     * Seeded generators and covering-draw state, PER CONTEXT.
     *
     * These were static and keyed by SEED alone, so two programs that chose the
     * same seed shared one `Random`. Per context now, for the same reason as the
     * rest of this sweep: a seed is a promise of reproducibility, and a
     * generator reachable by another program cannot keep it.
     *
     * NOT a demonstrated failure. Entering `perform SeededRandom { seed }`
     * re-seeds, which masks the sequential case entirely, and four threads
     * drawing the same seed concurrently did not interleave enough to break the
     * sequence either. So this is a consistency move on a sharp edge, not a fix
     * for a case anybody has reproduced. Keyed by seed WITHIN a context stays
     * right: `mez sample` already gives every row its own seed.
     */
    private static final class State {
        final ConcurrentHashMap<Long, SeededRng> seeded = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, long[]> covering = new ConcurrentHashMap<>();

        /**
         * The last (seed, generator) pair, so the common case does not touch
         * the map at all. MEASURED: a draw cost 51 357 ps on SVM and 26 459 on
         * the JVM — 79x the loop control — and `computeIfAbsent` on a BOXED
         * `Long` key was one of the two halves (`bench/cases/random_cost`).
         * Virtually every program draws from ONE seed, so a single entry hits
         * every time after the first.
         *
         * AN IMMUTABLE PAIR BEHIND ONE VOLATILE, not two mutable fields, and
         * that is a correctness point rather than a style one: two threads
         * drawing from different seeds could otherwise leave `lastSeed` from
         * one and `lastRandom` from the other, handing a generator to the wrong
         * seed and silently breaking the reproducibility this class exists to
         * promise. Reading an immutable pair through a volatile cannot tear.
         */
        volatile SeedEntry last;
    }

    /**
     * `java.util.Random`'s generator with the SAME STREAM and no atomics on the
     * single-threaded path.
     *
     * WHY. `java.util.Random` keeps its 48-bit state in an `AtomicLong` and
     * advances it by compare-and-set; its draw methods are also not inlined into
     * Truffle-compiled code. MEASURED 2026-12-18 on `bench/cases/random_cost`
     * (timed passes only, loop and handler already compiled as ONE unit): 43% of
     * a `random_float` in `AtomicLong.compareAndSet`, another 47% in the
     * out-of-line `Random.nextDouble`/`next` and the call to them — the draw was
     * ~8 ns of an 8.9 ns row, against 2.3 ns for Java calling the same class
     * inline.
     *
     * THE STREAM IS IDENTICAL, bit for bit: the LCG constants, the seed
     * scramble, `nextDouble`'s 26+27 bit assembly, `nextLong`'s two 32-bit
     * halves and `RandomSupport.boundedNextLong`'s three range cases are
     * transcribed, and `SeededRngStreamTest` compares all of them against
     * `java.util.Random`. A seed must keep meaning the same sequence.
     *
     * IT EXTENDS `Random` and overrides `next`, so every inherited method
     * (`nextInt`, `nextGaussian`, shuffles) draws from the same state.
     *
     * THREADS. The plain update is taken only while
     * `single-threaded-effects` holds — the assumption `PerformD` already rests
     * its unchecked handler cache on, invalidated forever when a second thread
     * touches handler state. After that the state advances by compare-and-set
     * exactly as `java.util.Random` does. In compiled code the check folds away.
     */
    static final class SeededRng extends Random {
        private static final long MULT = 0x5DEECE66DL;
        private static final long ADD = 0xBL;
        private static final long MASK = (1L << 48) - 1;
        private static final java.lang.invoke.VarHandle STATE;
        static {
            try {
                STATE = java.lang.invoke.MethodHandles.lookup()
                    .findVarHandle(SeededRng.class, "state", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
        private static final com.oracle.truffle.api.Assumption SINGLE_THREADED =
            com.mezze.interpreter.nodes.continuation.HandlerChainRegistry.getSingleThreadedEffectsAssumption();

        // No initializer: `Random(long)` calls the overridden `setSeed` from the
        // super constructor, and an initializer here would run AFTER it and wipe it.
        private long state;

        SeededRng(long seed) { super(seed); }

        @Override
        public synchronized void setSeed(long seed) {
            super.setSeed(seed);
            state = (seed ^ MULT) & MASK;
        }

        @Override
        protected int next(int bits) { return step(bits); }

        int step(int bits) {
            if (SINGLE_THREADED.isValid()) {
                long s = (state * MULT + ADD) & MASK;
                state = s;
                return (int) (s >>> (48 - bits));
            }
            return stepShared(bits);
        }

        @TruffleBoundary
        private int stepShared(int bits) {
            long o, s;
            do {
                o = (long) STATE.getVolatile(this);
                s = (o * MULT + ADD) & MASK;
            } while (!STATE.compareAndSet(this, o, s));
            return (int) (s >>> (48 - bits));
        }

        /** `Random.nextDouble()`. */
        double drawDouble() {
            return (((long) step(26) << 27) + step(27)) * 0x1.0p-53;
        }

        /** `Random.nextLong()`. */
        long drawLong() {
            return ((long) step(32) << 32) + step(32);
        }

        /** `RandomSupport.boundedNextLong(rng, origin, bound)`, `origin < bound`. */
        long drawLong(long origin, long bound) {
            long r = drawLong();
            final long n = bound - origin;
            final long m = n - 1;
            if ((n & m) == 0L) {
                r = (r & m) + origin;
            } else if (n > 0L) {
                for (long u = r >>> 1; u + m - (r = u % n) < 0L; u = drawLong() >>> 1) { }
                r += origin;
            } else {
                while (r < origin || r >= bound) r = drawLong();
            }
            return r;
        }
    }

    /** An immutable (seed, generator) pair; see {@link State#last}. */
    private static final class SeedEntry {
        final long seed;
        final SeededRng rng;
        SeedEntry(long seed, SeededRng rng) { this.seed = seed; this.rng = rng; }
    }

    // The per-context State hangs directly off MezzeContext.randomNativeState. It
    // was once found through a static "last (context, state)" pair behind a volatile
    // and a WeakReference — worth 4 ns a draw over the map lookup when it was
    // added, and four dependent loads too many once the draw itself got cheap.

    /** NOT a boundary: the hit path is one field load off the context, and has to
     *  inline into a draw. Only the first draw in a context crosses one. */
    private static State state() {
        com.mezze.interpreter.runtime.MezzeContext ctx =
            com.mezze.interpreter.runtime.MezzeContext.get(null);
        Object st = ctx.randomNativeState;
        if (st != null) return (State) st;
        return stateSlow(ctx);
    }

    @TruffleBoundary
    private static State stateSlow(com.mezze.interpreter.runtime.MezzeContext ctx) {
        State st = ctx.nativeState(State.class, State::new);
        ctx.randomNativeState = st;
        return st;
    }

    @TruffleBoundary
    private static ConcurrentHashMap<Long, SeededRng> seededRandoms() {
        return state().seeded;
    }

    @TruffleBoundary
    private static ConcurrentHashMap<Long, long[]> coveringDraws() {
        return state().covering;
    }

    /**
     * S-21 branch-covering draw state, keyed by the row's seed.
     *
     * `{remaining, position, depth}` — `remaining` is the row index being decomposed
     * into mixed-radix digits, `position` counts how many digits have been handed
     * out, `depth` is how many may be (the performer's `SampleConfig.enumerate`).
     * Keyed by SEED alone because `mez sample` already gives every row its own
     * seed (`seed + i`), so no two rows share an entry.
     */

    // How many leading choices are enumerated now arrives as `depth` from the
    // performer's `SampleConfig.enumerate` (default 12): constructor selection
    // happens in the first few draws, and past that it is payloads that vary,
    // which random draws handle better than enumeration.

    // ============== System Random Operations ==============

    @TruffleBoundary
    public static double randomFloat(MezzeRecord args) {
        return THREAD_LOCAL_RANDOM.get().nextDouble();
    }

    @TruffleBoundary
    public static long randomInt(MezzeRecord args) {
        long min = getLong(args, "min");
        long max = getLong(args, "max");
        // nextLong(origin, bound) is exclusive of bound, so +1
        return ThreadLocalRandom.current().nextLong(min, max + 1);
    }

    @TruffleBoundary
    public static long randomNat(MezzeRecord args) {
        long max = getLong(args, "max");
        return ThreadLocalRandom.current().nextLong(0, max + 1);
    }

    @TruffleBoundary
    public static Object randomSeed(MezzeRecord args) {
        long seed = getLong(args, "seed");
        THREAD_LOCAL_RANDOM.set(new Random(seed));
        return MezzeRecord.empty();
    }

    // ============== Seeded Random Operations ==============

    /**
     * Reset the seeded random generator to a fresh state.
     * This should be called at the start of each `perform SeededRandom` block
     * to ensure deterministic behavior across multiple perform blocks with the same seed.
     */

    // ============== Seeded-stream quality ==============

    /**
     * Decorrelate a user-chosen seed before it reaches {@link Random}.
     *
     * `java.util.Random(seed)` scrambles weakly, so nearby seeds produce nearby
     * FIRST outputs. Measured before this: across seeds, the first
     * `choose { bound = 100 }` clustered in roughly {19, 26, 63, 73}, and seeds 0 and
     * 1 returned the same value. That is not academic — `mez sample` mints a fresh
     * seed per run and a one-row sample takes exactly that first draw, so one-row
     * samples systematically missed whole branches of a generator. See S-5.
     *
     * This is SplitMix64's finalizer: a bijection, so distinct seeds stay distinct
     * and reproducibility is unaffected — the same seed still gives the same stream.
     * Only the mapping from seed to stream changes.
     */
    private static long scrambleSeed(long seed) {
        long z = seed + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /**
     * A `Random` for [seed], keyed by the seed the PROGRAM used, scrambled
     * inside.
     *
     * <p>The one-entry cache in {@link State} is checked first: it removes a
     * `computeIfAbsent` and a `Long` box from every draw after the first, which
     * `bench/cases/random_cost` exists to price. A miss falls through to the map
     * and refreshes the entry, so two alternating seeds still work — they just
     * pay the map each time, as they did before.
     */
    /**
     * Install a generator for [seed], KEEPING THE ONE-ENTRY CACHE HONEST.
     *
     * <p>EVERY reset path must come through here. `State.last` would otherwise
     * survive a reset and keep handing back the OLD generator, which is exactly
     * what `SeededRandomTest` caught when the cache was added: entering
     * `perform SeededRandom { seed }` calls `reset_seeded_random`, so a second
     * block with the same seed must REPEAT the first one's sequence — and with a
     * stale cache it CONTINUED it instead. Three tests failed
     * (`sameSeedProducesSameSequence`,
     * `sequentialPerformBlocksWithSameSeedAreIdentical`,
     * `randomFloatIsDeterministic`) and `bench/cases/random_cost` could not see
     * any of it, because a benchmark enters its handler once.
     */
    private static void putSeededRandom(long seed, SeededRng rng) {
        State st = state();
        st.seeded.put(seed, rng);
        st.last = new SeedEntry(seed, rng);
    }

    private static SeededRng seededRandom(long seed) {
        State st = state();
        SeedEntry cached = st.last;
        if (cached != null && cached.seed == seed) return cached.rng;
        return seededRandomSlow(st, seed);
    }

    @TruffleBoundary
    private static SeededRng seededRandomSlow(State st, long seed) {
        SeededRng rng = st.seeded.computeIfAbsent(seed, s -> new SeededRng(scrambleSeed(s)));
        st.last = new SeedEntry(seed, rng);
        return rng;
    }

    /**
     * A uniform long in [min, max], inclusive.
     *
     * The previous `min + (long) (nextDouble() * (max - min + 1))` was wrong twice
     * over. `nextDouble` carries 53 bits of mantissa, so scaling it across a 64-bit
     * span produced at most 2^53 distinct values spread coarsely — the low bits were
     * simply gone, which is why wide draws came out implausibly round. And
     * `max - min + 1` OVERFLOWS for a wide span, which since S-6 is a hard error
     * rather than a silently wrong modulus.
     *
     * `nextLong(origin, bound)` is uniform over the whole range and needs no
     * arithmetic on the span. The full-range case is special-cased because its
     * exclusive bound would be `Long.MAX_VALUE + 1`.
     */
    private static long nextInRange(SeededRng random, long min, long max) {
        if (min >= max) return min;
        if (min == Long.MIN_VALUE && max == Long.MAX_VALUE) return random.drawLong();
        return random.drawLong(min, max + 1);
    }

    @TruffleBoundary
    public static Object resetSeededRandom(MezzeRecord args) {
        long seed = getLong(args, "seed");
        // Scrambled the same way as the lazy path, or a reset and a first use of the
        // same seed would hand back different streams.
        putSeededRandom(seed, new SeededRng(scrambleSeed(seed)));
        return MezzeRecord.empty();
    }

    /**
     * S-21: start a branch-covering row. Resets the seeded stream too, so the
     * random tail past the enumerated depth is reproducible for a given seed.
     */
    @TruffleBoundary
    public static Object resetCoveringSample(MezzeRecord args) {
        long seed = getLong(args, "seed");
        long run = getLong(args, "run");
        long depth = getLong(args, "depth");
        putSeededRandom(seed, new SeededRng(scrambleSeed(seed)));
        coveringDraws().put(seed, new long[]{ run, 0, depth });
        return MezzeRecord.empty();
    }

    /**
     * S-21: a choice that ENUMERATES instead of guessing, for the leading draws.
     *
     * Every generated value bottoms out in `Sample.choose`, and a derived variant
     * picks its constructor by bisecting over `Bool` draws — so the first few
     * choices decide which shape comes out, and therefore which `match` arm or
     * `if` branch the code under test takes. Drawing them randomly is what lets a
     * sample run miss an arm entirely: the derivation weights an EMPTY constructor
     * at one in eight, and nesting compounds it.
     *
     * So the row index is decomposed into mixed-radix digits, consuming each
     * `bound` as it arrives — no need to know the bounds in advance. Row 0 leaves
     * `remaining` at 0 and is therefore a plain random row; successive rows walk
     * the combinations of the leading choices.
     *
     * Falls back to the seeded stream once the digits run out or the depth is
     * reached, so deep payloads stay varied rather than all sharing a prefix.
     */
    @TruffleBoundary
    public static long coveringChoose(MezzeRecord args) {
        long seed = getLong(args, "seed");
        long bound = getLong(args, "bound");
        // `bound <= 1` has exactly one legal answer; asking for [0, -1] asks for
        // something that does not exist. Same guard the stdlib performers apply.
        if (bound <= 1) return 0;
        long[] state = coveringDraws().get(seed);
        if (state != null && state[1] < state[2] && state[0] > 0) {
            long digit = state[0] % bound;
            state[0] /= bound;
            state[1]++;
            return digit;
        }
        return nextInRange(seededRandom(seed), 0, bound - 1);
    }

    // ── SCALAR ENTRY POINTS for the typed ABI ───────────────────────────────
    //
    // The record-taking peers below stay for the record path. These exist
    // because the typed scalar ABI hands arguments over as primitives, with no
    // `MezzeRecord` built and no field read by name — `char_at`'s identical port
    // measured 1.41x on the JVM and 2.05x on SVM, and `CallNativeRecord`, the
    // route these ops take today, is priced at ~20 544 ps against `random_int`'s
    // measured 16 081 and Java's 2 311 for the same draw.
    //
    // `@TruffleBoundary` IS KEPT on these, and that is measured rather than
    // assumed. The typed ABI's win here is removing the argument RECORD, not
    // removing the crossing: dropping the boundary from `seededRandomInt`
    // measured 16 463 against 16 081, i.e. nothing. And without it, the handler
    // body — `seededRandom(seed)` reaching per-context state and a generator
    // map — gets partially evaluated, which cost `random_float` 42 056 against
    // its 17 531 baseline while `random_int` improved. Same lesson as the
    // string-concat boundary: PE'ing a body like this costs more than the
    // crossing it avoids.

    public static double seededFloat(long seed) {
        return seededRandom(seed).drawDouble();
    }

    public static long seededInt(long seed, long min, long max) {
        return nextInRange(seededRandom(seed), min, max);
    }

    public static long seededNat(long seed, long max) {
        return nextInRange(seededRandom(seed), 0, max);
    }

    @TruffleBoundary
    public static double seededRandomFloat(MezzeRecord args) {
        long seed = getLongAt(args, layoutFor(args, SEED_NAMES)[0], "seed");
        return seededRandom(seed).drawDouble();
    }

    @TruffleBoundary
    public static long seededRandomInt(MezzeRecord args) {
        int[] at = layoutFor(args, INT_NAMES);
        long seed = getLongAt(args, at[0], "seed");
        long min = getLongAt(args, at[1], "min");
        long max = getLongAt(args, at[2], "max");
        return nextInRange(seededRandom(seed), min, max);
    }

    @TruffleBoundary
    public static long seededRandomNat(MezzeRecord args) {
        int[] at = layoutFor(args, NAT_NAMES);
        long seed = getLongAt(args, at[0], "seed");
        long max = getLongAt(args, at[1], "max");
        return nextInRange(seededRandom(seed), 0, max);
    }

    @TruffleBoundary
    public static Object updateSeed(MezzeRecord args) {
        long oldSeed = getLong(args, "old_seed");
        long newSeed = getLong(args, "new_seed");
        putSeededRandom(oldSeed, new SeededRng(scrambleSeed(newSeed)));
        return MezzeRecord.empty();
    }

    // ============== Helpers ==============

    /**
     * FIELD NAMES COST ~5.9 ns EACH HERE, so the index is resolved once per
     * SHAPE instead of once per call.
     *
     * <p>MEASURED on `bench/cases/random_cost` (SVM, n=2e6): a `random_int`
     * draw cost 51 357 ps against a 652 ps loop control — 79x — and reading its
     * three arguments positionally instead of by name took it to 28 701. That is
     * ~17 600 ps for three lookups, because each one is
     * `Shape.findFieldIndexSmall`, a linear scan comparing Strings, and all of
     * it sits behind a `@TruffleBoundary` where nothing optimises it away.
     * `random_float` reads ONE field and cost 35 227, which prices the same
     * thing from the other direction.
     *
     * <p>NOT POSITIONAL READS, which is what the probe did. A record's field
     * ORDER is a property of how it was built, so hard-coding indices would read
     * the wrong slots the moment the stdlib's `impl Random` listed its fields
     * differently — and the failure mode is SILENT WRONG RANDOM VALUES, not a
     * crash. The layout is therefore keyed on the SHAPE: one volatile read and a
     * pointer compare per call, and any unexpected shape falls back to resolving
     * by name and caching that instead. An immutable holder behind a single
     * volatile, so a racing reader can never pair one shape's identity with
     * another's indices.
     */
    private static final class ArgLayout {
        final MezzeRecord.Shape shape;
        final int[] at;
        ArgLayout(MezzeRecord.Shape shape, int[] at) { this.shape = shape; this.at = at; }
    }

    private static final String[] INT_NAMES = {"seed", "min", "max"};
    private static final String[] NAT_NAMES = {"seed", "max"};
    private static final String[] SEED_NAMES = {"seed"};

    private static volatile ArgLayout INT_LAYOUT;
    private static volatile ArgLayout NAT_LAYOUT;
    private static volatile ArgLayout SEED_LAYOUT;

    private static int[] layoutFor(MezzeRecord r, String[] names) {
        ArgLayout cached =
            names == INT_NAMES ? INT_LAYOUT : names == NAT_NAMES ? NAT_LAYOUT : SEED_LAYOUT;
        MezzeRecord.Shape shape = r.getShape();
        if (cached != null && cached.shape == shape) return cached.at;
        int[] at = new int[names.length];
        for (int i = 0; i < names.length; i++) {
            at[i] = r.getFieldIndex(names[i]);
            if (at[i] < 0) {
                throw new NativeTypeMismatchException("Missing field '" + names[i] + "'");
            }
        }
        ArgLayout fresh = new ArgLayout(shape, at);
        if (names == INT_NAMES) INT_LAYOUT = fresh;
        else if (names == NAT_NAMES) NAT_LAYOUT = fresh;
        else SEED_LAYOUT = fresh;
        return at;
    }

    /** {@link #getLong} with the index already known. Same coercions. */
    private static long getLongAt(MezzeRecord r, int index, String name) {
        Object val = r.getField(index);
        if (val instanceof Long l) return l;
        if (val instanceof Integer i) return i.longValue();
        if (val instanceof Double d) return d.longValue();
        throw new NativeTypeMismatchException("Expected Long for field '" + name + "', got: "
            + (val == null ? "null" : val.getClass().getSimpleName()));
    }

    private static long getLong(MezzeRecord r, String name) {
        int index = r.getFieldIndex(name);
        if (index < 0) {
            throw new NativeTypeMismatchException("Missing field '" + name + "'");
        }
        Object val = r.getField(index);
        if (val instanceof Long l) return l;
        if (val instanceof Integer i) return i.longValue();
        if (val instanceof Double d) return d.longValue();
        throw new NativeTypeMismatchException("Expected Long for field '" + name + "', got: " +
            (val == null ? "null" : val.getClass().getSimpleName()));
    }
}
