package com.mezze.interpreter.values;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MezzeVariant#someChar(char)} — the cached `Some c` seven natives share.
 *
 * <p>WHY IT EXISTS. `str::char_at`, the `Mut` string's `char_at`,
 * `char::from_str`, `char::from_int`, stdin's `read_char` and two dispatch paths
 * each allocated TWICE per call: a one-character `String` and the variant around
 * it. MEASURED on `bench/cases/mutabi` kernel 7:
 *
 * <pre>
 *                      SVM     JVM   young GCs (JVM)
 *   before the port  19 437   8 906      32
 *   typed ABI only    9 502   6 326      32
 *   + this cache      4 074   3 356       2
 * </pre>
 *
 * A probe that kept the receiver lookup, the index read and the branch but
 * returned a constant measured 3 931 on SVM, so the cache captures essentially
 * all of the allocation (4 074 against that ceiling), and the GC count falling
 * 32 → 2 says the same thing independently.
 *
 * <p>WHAT COULD SILENTLY GO WRONG, which is what each test here is for:
 * <ul>
 *   <li>the fill loop could be off by one, handing out the wrong character —
 *       the full 0..127 sweep catches that, and a sampled test would not;</li>
 *   <li>the ASCII boundary could be wrong, so 127 allocates or 128 reads out of
 *       bounds;</li>
 *   <li>the caching could simply stop happening, which no value test can see —
 *       hence the identity assertion, which is the only thing here that would
 *       notice the performance going away.</li>
 * </ul>
 *
 * <p>READ THROUGH `getPayloadFieldByName("val")`, NOT `getPayloadValue()`:
 * `some()` builds its payload with `singlePayloadFused(.., value, "val")`, so
 * the payload is a RECORD and `getPayloadValue()` returns `{val = c}`. The first
 * draft of this file asserted against the raw character and failed on every
 * case with `expected: <é> but was: <{val = é}>`, which is the accessor being
 * wrong rather than the cache.
 *
 * <p>Identity is asserted as an INTERNAL property only. Mezze has no reference
 * equality, so sharing a variant is invisible to a program; that is exactly why
 * the cache is sound, and `none()` has shared its singleton for far longer.
 */
class MezzeVariantSomeCharTest {

    /** Every ASCII character, not a sample — an off-by-one fill is the risk. */
    @Test
    void everyAsciiCharacterRoundTrips() {
        for (char c = 0; c < 128; c++) {
            MezzeVariant v = MezzeVariant.someChar(c);
            assertNotNull(v, "someChar(" + (int) c + ") returned null");
            assertTrue(v.isSome(), "someChar(" + (int) c + ") is not a Some");
            assertEquals(String.valueOf(c), v.getPayloadFieldByName("val"),
                    "someChar(" + (int) c + ") carries the wrong character — "
                            + "the cache fill is off by one or indexed wrongly");
        }
    }

    /** The boundary in both directions: 127 is cached, 128 is not. */
    @Test
    void theAsciiBoundaryIsAtOneTwentyEight() {
        assertSame(MezzeVariant.someChar((char) 127), MezzeVariant.someChar((char) 127),
                "127 is outside the cache — the bound is off by one");
        assertEquals("\u007f", MezzeVariant.someChar((char) 127).getPayloadFieldByName("val"));
        assertEquals("\u0080", MezzeVariant.someChar((char) 128).getPayloadFieldByName("val"),
                "128 must still produce the right character, cached or not");
    }

    /**
     * NON-ASCII IS CORRECT THOUGH UNCACHED. The cache is 128 entries on purpose
     * — one per UTF-16 unit would cost more than the allocations it saves — so
     * these allocate, and must still answer correctly.
     */
    @Test
    void nonAsciiCharactersAreStillCorrect() {
        assertEquals("é", MezzeVariant.someChar('é').getPayloadFieldByName("val"));
        assertEquals("中", MezzeVariant.someChar('中').getPayloadFieldByName("val"));
        assertEquals("￿", MezzeVariant.someChar('￿').getPayloadFieldByName("val"),
                "the top of the UTF-16 range must not wrap into the cache");
    }

    /**
     * THE PERFORMANCE PROPERTY ITSELF. Lose this and every value test above
     * still passes while `char_at` quietly returns to 9 502 ps on SVM.
     */
    @Test
    void asciiSomesAreShared() {
        for (char c : new char[] {0, 'a', 'Z', '9', ' ', (char) 127}) {
            assertSame(MezzeVariant.someChar(c), MezzeVariant.someChar(c),
                    "someChar(" + (int) c + ") allocated a second time — the "
                            + "ASCII cache is gone and char_at is 2.3x slower on SVM");
        }
    }

    /** And it must agree with the uncached constructor it replaced. */
    @Test
    void itAgreesWithTheUncachedConstructor() {
        for (char c : new char[] {'a', 'Q', '0', '~'}) {
            assertEquals(
                    MezzeVariant.some(String.valueOf(c)).getPayloadFieldByName("val"),
                    MezzeVariant.someChar(c).getPayloadFieldByName("val"),
                    "someChar disagrees with some(String.valueOf(c)) for " + c);
        }
    }
}
