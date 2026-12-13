package com.mezze.interpreter.values;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.HostCompilerDirectives.InliningCutoff;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;

/**
 * Optimized variant representation for Mezze variants.
 *
 * Uses integer tags instead of string constructor names:
 * - tag: int identifying the constructor (0, 1, 2, ...)
 * - payload: stored efficiently based on payload size and type
 *
 * PAYLOAD STORAGE OPTIMIZATION:
 * - No payload (None, Nil): payloadType=NONE
 * - Single long/int (Int n): payloadType=LONG, primitiveBits=n (unboxed)
 * - Single double/float (Float f): payloadType=DOUBLE, primitiveBits=raw bits
 * - Single object (Some { val = x }): payloadType=OBJECT, singleValue=value
 * - Multi payload (rare): payloadType=MULTI, payload=Object[]
 *
 * This avoids:
 * 1. Object[] allocation for single-payload case (~16 bytes saved)
 * 2. Boxing for primitive payloads (~16-24 bytes saved + GC pressure)
 *
 * The TagRegistry maps constructor names to tags at compile time.
 * Pattern matching uses switch(tag) instead of string comparison.
 */
@ExportLibrary(InteropLibrary.class)
public final class MezzeVariant implements TruffleObject {

    // Shared empty payload to avoid allocation
    private static final Object[] EMPTY_PAYLOAD = new Object[0];

    // Sentinel for "no single value" - distinguishes null payload from absent
    private static final Object NO_SINGLE_VALUE = new Object();

    /**
     * Payload type discriminator for typed storage.
     * Enables unboxed storage for primitives.
     */
    public enum PayloadType {
        NONE,    // No payload (None, Nil, LT, GT, EQ)
        LONG,    // Single long value (unboxed Int)
        DOUBLE,  // Single double value (unboxed Float)
        OBJECT,  // Single object value (Some, Ok, Err with wrapped record)
        MULTI    // Multiple values (rare, uses Object[])
    }

    // Cached member arrays for interop (avoid repeated allocations)
    private static final String[] MEMBERS_NO_PAYLOAD = new String[] { "constructor" };
    private static final String[] MEMBERS_SINGLE_PAYLOAD = new String[] { "constructor", "value" };

    // Cached field name arrays for common wrapper records
    private static final String[] VAL_FIELD = new String[] { "val" };
    private static final String[] ERROR_FIELD = new String[] { "error" };

    // Cached None instance - singleton since it has no payload
    private static volatile MezzeVariant CACHED_NONE = null;

    /** `Some c` for ASCII, filled on first use. See {@link #someChar(char)}. */
    private static volatile MezzeVariant[] CACHED_SOME_ASCII = null;

    // Canonical builtin-constructor tags, cached once. Variant tags are a pure
    // deterministic function of the constructor name (TagRegistry.getOrCreateTag /
    // BuiltinTypes.computeVariantTag hash the name), so the same name yields the
    // same tag in EVERY registry. isSome()/isNone() therefore dispatch on the tag
    // int (like user pattern matches: getTag() == expectedTag) instead of reverse-
    // resolving the tag to a String and comparing spellings. See name-dispatch
    // audit F9 — the tag is the structural identity; the name is only for display.
    private static final int SOME_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.SOME, null);
    private static final int NONE_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.NONE, null);
    // Canonical tags for the cons-list ADT's builtin constructors, cached once
    // (same rule as SOME/NONE above). Consumed where a native MezzeList is
    // pattern-matched AS the Nil/Cons variants — the match key is the tag int,
    // never the constructor-name spelling.
    public static final int NIL_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.NIL, null);
    public static final int CONS_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.CONS, null);
    private static final int OK_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.OK, null);
    private static final int ERR_TAG =
        com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(com.mezze.language.ast.BuiltinTypes.ERR, null);

    /**
     * TagRegistry defines the mapping from constructor names to integer tags.
     * Shared across all variants of the same type.
     *
     * OPTIMIZED:
     * 1. Uses both array (for tag→name) and ConcurrentHashMap (for name→tag)
     * 2. Lock-free tag allocation using CAS operations (20-50% faster under contention)
     * 3. O(1) lookups in both directions
     *
     * DESIGN NOTE (name-dispatch audit F10): tags are INTENTIONALLY interned by
     * constructor NAME, globally — two same-named constructors in different user
     * ADTs deliberately share one tag. This is the correct seam, not a name-dispatch
     * hazard: it maps names → stable ints ONCE so all downstream match dispatch is
     * int-based (`getTag() == expectedTag`), and per-declaration tag uniqueness is
     * NOT needed because the typechecker guarantees the scrutinee's type before a
     * match runs — cross-ADT tag collisions are made benign by three TC layers
     * (duplicate-constructor rejection, stdlib-constructor shadow protection, and
     * row-poly closure at match sites; see BuiltinTypes.computeVariantTag and
     * VariantTagCollisionSoundnessTest). Do NOT re-key tags on a declaring-type hash.
     */
    public static final class TagRegistry {
        // Global registry for dynamic tag allocation
        private static final TagRegistry GLOBAL = new TagRegistry();

        @CompilationFinal(dimensions = 1)
        private String[] constructorNames;

        // Lock-free counter using AtomicInteger for CAS operations
        private final java.util.concurrent.atomic.AtomicInteger tagCounter;

        // Pre-computed ConcurrentHashMap for O(1) name→tag lookup (thread-safe)
        private final java.util.concurrent.ConcurrentHashMap<String, Integer> nameToTagMap;

        // Dynamic list for global registry - uses CopyOnWriteArrayList for thread-safety
        private final java.util.concurrent.CopyOnWriteArrayList<String> dynamicNames;

        // Flag indicating if this is a dynamic (global) registry
        private final boolean isDynamic;

        public TagRegistry(String[] constructorNames) {
            this.constructorNames = constructorNames;
            this.tagCounter = new java.util.concurrent.atomic.AtomicInteger(constructorNames.length);
            this.nameToTagMap = new java.util.concurrent.ConcurrentHashMap<>(constructorNames.length);
            this.dynamicNames = null;
            this.isDynamic = false;

            // Pre-compute the name→tag map for O(1) lookups
            for (int i = 0; i < constructorNames.length; i++) {
                nameToTagMap.put(constructorNames[i], i);
            }
        }

        // Private constructor for global registry
        private TagRegistry() {
            this.constructorNames = new String[0];
            this.tagCounter = new java.util.concurrent.atomic.AtomicInteger(0);
            this.nameToTagMap = new java.util.concurrent.ConcurrentHashMap<>();
            this.dynamicNames = new java.util.concurrent.CopyOnWriteArrayList<>();
            this.isDynamic = true;
            // Pre-register the builtin variant constructors. ok()/err()/some() tag
            // with precomputed tags (OK_TAG/ERR_TAG/SOME_TAG) and do NOT go through
            // getOrCreateTag, so their NAME would otherwise be absent from the map and
            // getConstructorName would reverse-lookup-fail → "Unknown(<tag>)". That
            // showed up order-dependently (a native Err from parse_str rendered as
            // Unknown when no user Err was compiled first). The tag is the same
            // name-hash these accessors already use, so this only adds the reverse
            // mapping — it changes no tag value.
            for (String name : com.mezze.language.ast.BuiltinTypes.INSTANCE.getCoreVariantConstructors()) {
                int tag = com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(name, null);
                nameToTagMap.put(name, tag);
                dynamicNames.add(name);
            }
        }

        /**
         * Get the global registry for dynamic tag allocation.
         */
        public static TagRegistry getGlobal() {
            return GLOBAL;
        }

        public int getTagCount() {
            return tagCounter.get();
        }

        @TruffleBoundary
        @InliningCutoff
        public String getConstructorName(int tag) {
            if (isDynamic) {
                // With hashCode-based tags, we can't use tag as list index.
                // Reverse lookup from nameToTagMap.
                for (var entry : nameToTagMap.entrySet()) {
                    if (entry.getValue() == tag) {
                        return entry.getKey();
                    }
                }
                return "Unknown(" + tag + ")";
            }
            if (tag >= 0 && tag < constructorNames.length) {
                return constructorNames[tag];
            }
            // Fallback for hashCode-based tags in static registries
            for (var entry : nameToTagMap.entrySet()) {
                if (entry.getValue() == tag) {
                    return entry.getKey();
                }
            }
            return "Unknown(" + tag + ")";
        }

        /**
         * Find tag by constructor name - O(1) via HashMap.
         * Still @TruffleBoundary because HashMap.get() is not JIT-friendly,
         * but now O(1) instead of O(n) linear scan.
         */
        @TruffleBoundary
        public int findTag(String constructorName) {
            Integer tag = nameToTagMap.get(constructorName);
            return tag != null ? tag : -1;
        }

        /**
         * Get or create a tag for a constructor name.
         * LOCK-FREE implementation using CAS operations.
         *
         * Algorithm:
         * 1. Try to get existing tag (fast path, no contention)
         * 2. If not found, use computeIfAbsent for atomic insert
         * 3. CAS ensures consistent tag assignment without synchronized blocks
         */
        @TruffleBoundary
        public int getOrCreateTag(String constructorName) {
            // Fast path: check if already exists (no allocation, no CAS)
            Integer existing = nameToTagMap.get(constructorName);
            if (existing != null) {
                return existing;
            }

            // Only global registry supports dynamic allocation
            if (!isDynamic) {
                throw new IllegalStateException("Cannot dynamically allocate tags in non-global registry");
            }

            // Delegate to THE definition so compiled TruffleIR and natives cannot
            // drift apart. This used to restate the formula
            // (`name.hashCode() & 0x7FFFFFFF`) under a comment saying it "MUST
            // match Resolver.kt" — a convention the compiler could not enforce,
            // and one that silently outlived the formula it described.
            return nameToTagMap.computeIfAbsent(constructorName, name -> {
                int newTag = com.mezze.language.ast.BuiltinTypes.INSTANCE.computeVariantTag(name, null);
                dynamicNames.add(name);
                return newTag;
            });
        }

        /**
         * Check if a constructor name exists - O(1).
         */
        @TruffleBoundary
        public boolean hasConstructor(String constructorName) {
            return nameToTagMap.containsKey(constructorName);
        }
    }

    private final TagRegistry registry;
    private final int tag;

    /**
     * Discriminator for typed payload storage.
     */
    @CompilationFinal
    private final PayloadType payloadType;

    /**
     * For multi-payload variants (rare). Empty for 0 or 1 payload.
     */
    @CompilationFinal(dimensions = 1)
    private final Object[] payload;

    /**
     * The single unboxed primitive payload: an {@code Int} as itself, a
     * {@code Float} as its raw bits.
     *
     * <p>ONE SLOT, NOT TWO. These were separate {@code long longValue} and
     * {@code double doubleValue} fields, and a variant can only ever be one
     * payload type — {@code payloadType} says which — so the second slot was
     * eight bytes that no variant could use. Together with deriving
     * {@code getPayloadLength()} below this takes the object from 64 bytes to 48,
     * which is 25% of every variant the language allocates.
     *
     * <p>{@code doubleToRawLongBits} / {@code longBitsToDouble} round-trip
     * exactly, NaN payloads included — which is why it is the `raw` form and
     * not {@code doubleToLongBits}, that one canonicalizes NaN.
     */
    @CompilationFinal
    private final long primitiveBits;

    /**
     * For single object payload (common: Some, Ok, Err, etc.).
     * Set to NO_SINGLE_VALUE when not used.
     */
    @CompilationFinal
    private final Object singleValue;


    /**
     * Non-null when creation-side fusion was applied: the single payload
     * field's name (e.g. "val" for {@code Ok { val = 42 }}).  The BDSL
     * hot path reads the raw typed payload via
     * {@link com.mezze.interpreter.bytecode.MezzeBytecodeRootNode.ReadVariantField};
     * cold paths ({@link #getPayloadValue()}, tests, native consumers)
     * lazily materialize a wrapping {@link MezzeRecord} so the external
     * representation stays backward-compatible.
     */
    @CompilationFinal
    private final String fusedFieldName;

    /** Lazily materialized MezzeRecord for fused single-field variants. */
    private volatile MezzeRecord materializedRecord;

    /**
     * Whether this variant was created through the single-field fusion
     * path ({@code MakeVariantSingleFieldPayload}).  The raw payload
     * stores the field value directly, NOT a wrapping MezzeRecord.
     */
    public boolean isFused() {
        return fusedFieldName != null;
    }

    /**
     * Private constructor - use factory methods for proper specialization.
     */
    private MezzeVariant(TagRegistry registry, int tag, PayloadType payloadType,
                         Object[] payload, Object singleValue, long primitiveBits,
                         String fusedFieldName) {
        this.registry = registry;
        this.tag = tag;
        this.payloadType = payloadType;
        this.payload = payload;
        this.singleValue = singleValue;
        this.primitiveBits = primitiveBits;
        this.fusedFieldName = fusedFieldName;
    }


    /**
     * Construct a variant from an Object[] payload, routing to specialized storage.
     */
    public MezzeVariant(TagRegistry registry, int tag, Object[] payload) {
        this.registry = registry;
        this.tag = tag;
        this.primitiveBits = 0;
        this.fusedFieldName = null;
        if (payload == null || payload.length == 0) {
            this.payloadType = PayloadType.NONE;
            this.payload = EMPTY_PAYLOAD;
            this.singleValue = NO_SINGLE_VALUE;
        } else if (payload.length == 1) {
            this.payloadType = PayloadType.OBJECT;
            this.payload = EMPTY_PAYLOAD;
            this.singleValue = payload[0];
        } else {
            this.payloadType = PayloadType.MULTI;
            this.payload = payload;
            this.singleValue = NO_SINGLE_VALUE;
        }
    }

    /**
     * Create a variant with no payload (e.g., None, Nil).
     * OPTIMIZED: Uses shared empty array, no allocation.
     */
    public static MezzeVariant noPayload(TagRegistry registry, int tag) {
        return new MezzeVariant(registry, tag, PayloadType.NONE,
            EMPTY_PAYLOAD, NO_SINGLE_VALUE, 0, null);
    }

    /**
     * Create a variant with a single value payload (e.g., Some { val = x }).
     * OPTIMIZED: Stores value directly, no Object[] allocation.
     */
    public static MezzeVariant singlePayload(TagRegistry registry, int tag, Object value) {
        return new MezzeVariant(registry, tag, PayloadType.OBJECT,
            EMPTY_PAYLOAD, value, 0, null);
    }

    /**
     * Create a variant with a single long payload (e.g., Int variants).
     * OPTIMIZED: Stores value unboxed, no allocation.
     */
    public static MezzeVariant singleLongPayload(TagRegistry registry, int tag, long value) {
        return new MezzeVariant(registry, tag, PayloadType.LONG,
            EMPTY_PAYLOAD, NO_SINGLE_VALUE, value, null);
    }

    /**
     * Create a variant with a single double payload (e.g., Float variants).
     * OPTIMIZED: Stores value unboxed, no allocation.
     */
    public static MezzeVariant singleDoublePayload(TagRegistry registry, int tag, double value) {
        return new MezzeVariant(registry, tag, PayloadType.DOUBLE,
            EMPTY_PAYLOAD, NO_SINGLE_VALUE, Double.doubleToRawLongBits(value), null);
    }

    // ── Fused single-field variants ──────────────────────────────
    // Creation-side fusion: the compiler skips MakeRecord for 1-field
    // variant payloads and stores the raw value directly.  These
    // factories record the original field name so getPayloadValue()
    // can lazily materialize the MezzeRecord wrapper for cold paths.

    public static MezzeVariant singleLongPayloadFused(TagRegistry registry, int tag,
                                                      long value, String fieldName) {
        return new MezzeVariant(registry, tag, PayloadType.LONG,
            EMPTY_PAYLOAD, NO_SINGLE_VALUE, value, fieldName);
    }

    public static MezzeVariant singleDoublePayloadFused(TagRegistry registry, int tag,
                                                        double value, String fieldName) {
        return new MezzeVariant(registry, tag, PayloadType.DOUBLE,
            EMPTY_PAYLOAD, NO_SINGLE_VALUE, Double.doubleToRawLongBits(value), fieldName);
    }

    public static MezzeVariant singlePayloadFused(TagRegistry registry, int tag,
                                                  Object value, String fieldName) {
        return new MezzeVariant(registry, tag, PayloadType.OBJECT,
            EMPTY_PAYLOAD, value, 0, fieldName);
    }

    /**
     * Create a variant with multiple payload values (rare).
     */
    public static MezzeVariant multiPayload(TagRegistry registry, int tag, Object[] values) {
        if (values == null || values.length == 0) {
            return noPayload(registry, tag);
        }
        if (values.length == 1) {
            return singlePayload(registry, tag, values[0]);
        }
        return new MezzeVariant(registry, tag, PayloadType.MULTI,
            values, NO_SINGLE_VALUE, 0, null);
    }

    // ==========================================
    // Option type helpers (Some/None)
    // Uses GLOBAL registry for consistency with pattern matching
    // ==========================================

    /**
     * Create a None variant.
     * Uses global registry for consistent tag assignment with pattern matching.
     * OPTIMIZED: Returns cached singleton since None has no payload.
     */
    public static MezzeVariant none() {
        MezzeVariant cached = CACHED_NONE;
        if (cached != null) {
            return cached;
        }
        // First call - create and cache
        int tag = TagRegistry.getGlobal().getOrCreateTag("None");
        cached = noPayload(TagRegistry.getGlobal(), tag);
        CACHED_NONE = cached;
        return cached;
    }

    /**
     * Create a Some variant with a value.
     * Uses global registry for consistent tag assignment with pattern matching.
     * OPTIMIZED: Fused — stores raw value directly, skipping MezzeRecord +
     * Object[] allocation.  Down from 3 allocations to 1 (just the variant).
     * The "val" field name is recorded for lazy materialization on cold paths.
     */
    public static MezzeVariant some(Object value) {
        return singlePayloadFused(TagRegistry.getGlobal(), SOME_TAG, value, "val");
    }

    /**
     * `Some c` for a single character, from a cache for the ASCII range.
     *
     * <p>WHY. Seven natives wrap one character in a `Some` — `str::char_at`,
     * the `Mut` string's `char_at`, `char::from_str`, `char::from_int`, stdin's
     * `read_char` and two dispatch paths — and each allocated TWICE per call: a
     * one-character `String` and the variant around it. MEASURED on
     * `bench/cases/mutabi` kernel 7, SVM, by replacing the allocation with a
     * constant while keeping the receiver lookup, the index read and the
     * branch: **9 502 ps/iter with the allocation, 3 931 without** — the pair of
     * allocations is 59% of the op.
     *
     * <p>SAFE BECAUSE A VARIANT IS IMMUTABLE AND ITS IDENTITY IS NOT OBSERVABLE
     * from Mezze: there is no reference equality in the language and every
     * field here is final. {@link #none()} has cached its singleton since long
     * before this, which is the same argument already accepted.
     *
     * <p>PUBLISHED THROUGH A VOLATILE WRITE AFTER THE ARRAY IS COMPLETE, and
     * deliberately NOT from a static initialiser. Two reasons: a racing reader
     * must never see a half-filled array (it would hand out a null `Some`), and
     * SVM runs static initialisers during the image build and folds what they
     * produce — baking 128 variants, and the tag registration behind them, into
     * the image at build time. A lost race builds a second array and discards
     * it, which is harmless. This mirrors `none()`'s own lazy-volatile shape.
     *
     * <p>ASCII ONLY, so the cache is 128 entries rather than 65 536: beyond that
     * the allocation is kept, because a cache big enough for every UTF-16 unit
     * would cost more memory than the allocations it saves in any realistic
     * program. Non-ASCII text therefore sees no change.
     */
    public static MezzeVariant someChar(char c) {
        if (c >= 128) {
            return some(String.valueOf(c));
        }
        MezzeVariant[] cache = CACHED_SOME_ASCII;
        if (cache == null) {
            cache = new MezzeVariant[128];
            for (char k = 0; k < 128; k++) {
                cache[k] = some(String.valueOf(k));
            }
            CACHED_SOME_ASCII = cache;
        }
        return cache[c];
    }

    /**
     * Check if this is a Some variant.
     */
    public boolean isSome() {
        return tag == SOME_TAG;
    }

    /**
     * Check if this is a None variant.
     */
    public boolean isNone() {
        return tag == NONE_TAG;
    }

    /**
     * Check if this is an Ok variant (tag-based, like isSome/isNone).
     */
    public boolean isOk() {
        return tag == OK_TAG;
    }

    /**
     * Check if this is an Err variant (tag-based, like isSome/isNone).
     */
    public boolean isErr() {
        return tag == ERR_TAG;
    }

    /**
     * Get the unwrapped value from a Some variant.
     * The Some variant stores { val = value }, so we extract the "val" field.
     * Returns null if this is a None variant.
     */
    public Object getSomeValue() {
        if (isNone()) {
            return null;
        }
        Object payload = getRawPayloadValue();
        if (fusedFieldName != null) {
            // Fused: raw payload IS the value directly.
            return payload;
        }
        // Non-fused: payload is MezzeRecord { val = value }.
        if (payload instanceof MezzeRecord record) {
            Object val = record.getField("val");
            if (val != null) return val;
        }
        return payload;
    }

    /**
     * Get a named field from this variant's payload, handling both:
     * <ul>
     *   <li>Record-wrapped payloads (legacy): unwrap MezzeRecord, read field</li>
     *   <li>Raw payloads (optimized single-field variants): return the raw
     *       value directly — the field name is ignored because there's only
     *       one value to return</li>
     * </ul>
     * This is the preferred accessor for runtime consumers that read a
     * specific field from a variant's payload.  Callers that previously
     * did {@code (MezzeRecord) v.getPayloadValue()} should migrate here.
     */
    public Object getPayloadFieldByName(String fieldName) {
        Object payload = getRawPayloadValue();
        if (fusedFieldName != null) {
            // Fused: the raw payload IS the field value directly.
            // Don't drill into it even if it's a MezzeRecord with
            // a same-named field (e.g. Ok { val = { val = 42 } }).
            return payload;
        }
        // Non-fused: payload is a wrapper MezzeRecord, extract field.
        if (payload instanceof MezzeRecord record) {
            Object val = record.getField(fieldName);
            if (val != null) return val;
        }
        return payload;
    }

    // ==========================================
    // Result type helpers (Ok/Err)
    // Uses GLOBAL registry for consistency with pattern matching
    // ==========================================

    /**
     * Create an Ok variant.
     * Uses global registry for consistent tag assignment with pattern matching.
     * OPTIMIZED: Fused — stores raw value directly, no MezzeRecord allocation.
     */
    public static MezzeVariant ok(Object value) {
        return singlePayloadFused(TagRegistry.getGlobal(), OK_TAG, value, "val");
    }

    /**
     * Create an Err variant.
     * Uses global registry for consistent tag assignment with pattern matching.
     * OPTIMIZED: Fused — stores raw value directly, no MezzeRecord allocation.
     */
    public static MezzeVariant err(Object error) {
        return singlePayloadFused(TagRegistry.getGlobal(), ERR_TAG, error, "error");
    }

    public TagRegistry getRegistry() {
        return registry;
    }

    public int getTag() {
        return tag;
    }

    public String getConstructorName() {
        return registry.getConstructorName(tag);
    }

    /**
     * Get payload as array.
     * Note: For single-value variants, this creates a new array.
     * Prefer getPayloadValue() or getPayloadField() for direct access.
     */
    public Object[] getPayload() {
        return switch (payloadType) {
            case NONE -> EMPTY_PAYLOAD;
            case LONG -> new Object[] { primitiveBits };
            case DOUBLE -> new Object[] { Double.longBitsToDouble(primitiveBits) };
            case OBJECT -> new Object[] { singleValue };
            case MULTI -> payload;
        };
    }

    /**
     * DERIVED, not stored. Every construction route set this to exactly what
     * {@code payloadType} implies — 0 for NONE, 1 for a single payload, the
     * array length for MULTI — so the stored {@code int} was four bytes of
     * restatement. {@code payloadType} is {@code @CompilationFinal}, so this
     * switch folds away under partial evaluation and the derivation costs
     * nothing on a compiled path.
     */
    public int getPayloadLength() {
        return switch (payloadType) {
            case NONE -> 0;
            case LONG, DOUBLE, OBJECT -> 1;
            case MULTI -> payload.length;
        };
    }

    public boolean hasPayload() {
        return getPayloadLength() > 0;
    }

    /**
     * Get the single payload value (for single-payload variants).
     * <p>
     * For fused single-field variants (creation-side fusion), this lazily
     * materializes a wrapping {@link MezzeRecord} so callers that expect
     * a record payload see the same shape as pre-fusion code.  The BDSL
     * hot path bypasses this via {@code ReadVariantField} which reads the
     * typed payload directly.
     */
    public Object getPayloadValue() {
        if (fusedFieldName != null) {
            return getMaterializedRecord();
        }
        return getRawPayloadValue();
    }

    /**
     * Raw payload access — NO lazy materialization.  Used by BDSL
     * operations ({@code ReadVariantField}, {@code UnwrapSinglePayload})
     * that handle typed payloads directly.
     */
    public Object getRawPayloadValue() {
        return switch (payloadType) {
            case NONE -> null;
            case LONG -> primitiveBits;
            case DOUBLE -> Double.longBitsToDouble(primitiveBits);
            case OBJECT -> singleValue;
            case MULTI -> payload[0];
        };
    }

    /**
     * Lazy materialization for fused single-field variants.
     * Thread-safe via double-checked locking on volatile field.
     */
    private MezzeRecord getMaterializedRecord() {
        MezzeRecord rec = materializedRecord;
        if (rec != null) return rec;
        Object raw = getRawPayloadValue();
        if (raw instanceof MezzeRecord r) {
            // Payload is already a record (e.g. Wrapper { data = {x,y} })
            // — wrap it in a 1-field record with the fused field name.
            rec = MezzeRecord.fromFields(
                    new String[]{fusedFieldName}, new Object[]{r});
        } else {
            rec = MezzeRecord.fromFields(
                    new String[]{fusedFieldName}, new Object[]{raw});
        }
        materializedRecord = rec;
        return rec;
    }

    /**
     * Get the single long payload value (unboxed).
     * Only valid when payloadType == LONG.
     */
    public long getLongPayload() {
        return primitiveBits;
    }

    /**
     * Get the single double payload value (unboxed).
     * Only valid when payloadType == DOUBLE.
     */
    public double getDoublePayload() {
        return Double.longBitsToDouble(primitiveBits);
    }

    /**
     * Get payload field by index.
     * OPTIMIZED: Uses direct field for single-payload case.
     */
    public Object getPayloadField(int index) {
        if (getPayloadLength() == 1 && index == 0) {
            return getPayloadValue();
        }
        return payload[index];
    }

    /**
     * Get the payload type discriminator.
     */
    public PayloadType getPayloadType() {
        return payloadType;
    }

    /**
     * Check if this variant uses single-value storage optimization.
     * Useful for debugging and testing.
     */
    public boolean usesSingleValueStorage() {
        return payloadType == PayloadType.OBJECT ||
               payloadType == PayloadType.LONG ||
               payloadType == PayloadType.DOUBLE;
    }

    // InteropLibrary exports
    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(boolean includeInternal) {
        if (getPayloadLength() == 0) {
            return MEMBERS_NO_PAYLOAD;  // Cached singleton
        } else if (getPayloadLength() == 1) {
            return MEMBERS_SINGLE_PAYLOAD;  // Cached singleton
        } else {
            // Multi-payload variants are rare, allocation is acceptable
            String[] members = new String[getPayloadLength() + 1];
            members[0] = "constructor";
            for (int i = 0; i < getPayloadLength(); i++) {
                members[i + 1] = "field" + i;
            }
            return members;
        }
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberReadable(String member) {
        if ("constructor".equals(member)) return true;
        if ("value".equals(member) && getPayloadLength() == 1) return true;
        if (member.startsWith("field")) {
            try {
                int idx = Integer.parseInt(member.substring(5));
                return idx >= 0 && idx < getPayloadLength();
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    @ExportMessage
    @TruffleBoundary
    Object readMember(String member) {
        if ("constructor".equals(member)) return getConstructorName();
        if ("value".equals(member) && getPayloadLength() == 1) return getPayloadValue();
        if (member.startsWith("field")) {
            int idx = Integer.parseInt(member.substring(5));
            return getPayloadField(idx);
        }
        return null;
    }

    @Override
    @TruffleBoundary
    @InliningCutoff
    public String toString() {
        String name = getConstructorName();
        if (getPayloadLength() == 0) {
            return name;
        } else if (getPayloadLength() == 1) {
            return name + "(" + getPayloadValue() + ")";
        } else {
            // Pre-size: name + "(" + (getPayloadLength() * ~15 chars) + ")"
            StringBuilder sb = new StringBuilder(Math.max(16, name.length() + 2 + getPayloadLength() * 15));
            sb.append(name);
            sb.append("(");
            for (int i = 0; i < getPayloadLength(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(getPayloadField(i));
            }
            sb.append(")");
            return sb.toString();
        }
    }

    @Override
    @TruffleBoundary
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof MezzeVariant that)) return false;

        if (tag != that.tag) return false;
        if (getPayloadLength() != that.getPayloadLength()) return false;

        // Use getPayloadField for proper single-value access
        for (int i = 0; i < getPayloadLength(); i++) {
            if (!java.util.Objects.equals(getPayloadField(i), that.getPayloadField(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    @TruffleBoundary
    public int hashCode() {
        int result = tag;
        // Use getPayloadField for proper single-value access
        for (int i = 0; i < getPayloadLength(); i++) {
            result = 31 * result + java.util.Objects.hashCode(getPayloadField(i));
        }
        return result;
    }
}
