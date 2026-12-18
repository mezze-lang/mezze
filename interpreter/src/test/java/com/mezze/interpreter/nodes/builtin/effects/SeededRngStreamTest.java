package com.mezze.interpreter.nodes.builtin.effects;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * `RandomNatives.SeededRng` must produce `java.util.Random`'s stream, bit for
 * bit. It replaced `java.util.Random` on the seeded path for speed (no atomics,
 * inlineable); a seed has to keep meaning the same sequence, and nothing but a
 * side-by-side comparison can show that a transcribed generator still does.
 */
class SeededRngStreamTest {
    private static final long[] SEEDS = { 0L, 1L, 42L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x5DEECE66DL, 123456789012345L };

    @Test
    void doublesMatch() {
        for (long seed : SEEDS) {
            Random jdk = new Random(seed);
            RandomNatives.SeededRng own = new RandomNatives.SeededRng(seed);
            for (int i = 0; i < 2000; i++) assertEquals(jdk.nextDouble(), own.drawDouble(), 0.0, "seed " + seed + " draw " + i);
        }
    }

    @Test
    void longsMatch() {
        for (long seed : SEEDS) {
            Random jdk = new Random(seed);
            RandomNatives.SeededRng own = new RandomNatives.SeededRng(seed);
            for (int i = 0; i < 2000; i++) assertEquals(jdk.nextLong(), own.drawLong(), "seed " + seed + " draw " + i);
        }
    }

    /** Every branch of the bounded draw: power-of-two span, ordinary span (with
     *  its rejection loop — a span just over half the range rejects about half
     *  the time), and a span that overflows a long. */
    @Test
    void boundedLongsMatchInEveryRangeCase() {
        long[][] ranges = {
            { 0, 16 }, { -8, 8 }, { 5, 6 },                       // power of two
            { 0, 1_000_001 }, { -7, 13 }, { 1, 4 },               // ordinary
            { 0, (1L << 62) + 1 }, { 0, Long.MAX_VALUE },         // ordinary, heavy rejection
            { Long.MIN_VALUE, 5 }, { -5, Long.MAX_VALUE },        // span overflows
            { Long.MIN_VALUE + 1, Long.MAX_VALUE },
        };
        for (long seed : SEEDS) {
            for (long[] r : ranges) {
                Random jdk = new Random(seed);
                RandomNatives.SeededRng own = new RandomNatives.SeededRng(seed);
                for (int i = 0; i < 500; i++) {
                    assertEquals(jdk.nextLong(r[0], r[1]), own.drawLong(r[0], r[1]),
                        "seed " + seed + " range [" + r[0] + ", " + r[1] + ") draw " + i);
                }
            }
        }
    }

    /** The inherited methods draw from the SAME state as the fast ones. */
    @Test
    void inheritedMethodsShareTheState() {
        Random jdk = new Random(7);
        RandomNatives.SeededRng own = new RandomNatives.SeededRng(7);
        for (int i = 0; i < 500; i++) {
            assertEquals(jdk.nextInt(100), own.nextInt(100));
            assertEquals(jdk.nextDouble(), own.drawDouble(), 0.0);
            assertEquals(jdk.nextBoolean(), own.nextBoolean());
            assertEquals(jdk.nextLong(), own.drawLong());
            assertEquals(jdk.nextGaussian(), own.nextGaussian(), 0.0);
        }
    }

    @Test
    void reseedingRestartsTheStream() {
        RandomNatives.SeededRng own = new RandomNatives.SeededRng(1);
        own.drawLong();
        own.setSeed(99);
        assertEquals(new Random(99).nextLong(), own.drawLong());
    }
}
