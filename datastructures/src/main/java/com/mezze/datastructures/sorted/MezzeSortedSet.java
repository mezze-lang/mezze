package com.mezze.datastructures.sorted;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Immutable sorted set backed by a sorted array.
 * Uses binary search for O(log n) lookups.
 *
 * @param <A> Element type (must be Comparable)
 */
@ExportLibrary(InteropLibrary.class)
public final class MezzeSortedSet<A> implements TruffleObject, Iterable<A> {
    // NOTE: A is deliberately UNBOUNDED. It used to be `A extends Comparable<A>`,
    // which made javac insert a checkcast to Comparable in the iterator and every
    // element read — ClassCastException for any Mezze record or variant, so a
    // sorted set of user values could not even be iterated. Ordering comes from
    // the `comparator` field (the element's own Ord, installed at construction),
    // never from the Java type.

    @CompilationFinal(dimensions = 1)
    private final Object[] elements;

    @CompilationFinal
    private final int length;

    @CompilationFinal
    private final Comparator<Object> comparator;

    /**
     * Whether this set is ordered by the NATURAL order of its elements — true
     * exactly when no comparator was supplied at construction.
     *
     * It gates the type-based fast paths in {@link #compareElements}. Those
     * answer from `Long.compare` and friends WITHOUT consulting
     * {@link #comparator}, which is only sound when the two agree. A
     * `newtype R = Int` is a boxed Long at runtime, so a set ordered by a
     * hand-written descending `Ord` took the ascending fast path and `union`
     * concatenated instead of merging — see known-bugs.md BUG 44, where the
     * result reported size 6 while `contains` denied three of its elements.
     */
    @CompilationFinal
    private final boolean naturalOrder;

    /**
     * The comparator AS SUPPLIED — null when the order is the natural one.
     *
     * Held apart from {@link #comparator}, which is the EFFECTIVE one and is
     * never null after construction. A derived set must inherit this and not
     * that: passing the effective comparator along made every set derived from
     * a natural-ordered one look custom, which turned the fast path off for
     * the rest of its life.
     */
    private final Comparator<?> customComparator;

    /**
     * The comparator AS SUPPLIED — null when this set is naturally ordered.
     *
     * What a derived set must inherit. {@link #comparator()} returns the
     * EFFECTIVE one, which is never null, so rebuilding with it marks the
     * result custom-ordered and forfeits the fast paths — measured at 8.2x on
     * union in known-bugs.md BUG 44.
     */
    public Comparator<?> customComparator() {
        return customComparator;
    }


    private final Object[] ownerToken;

    @SuppressWarnings("unchecked")
    private MezzeSortedSet(Object[] elements, Comparator<?> comparator) {
        this.elements = elements;
        this.length = elements.length;
        this.naturalOrder = comparator == null;
        this.customComparator = comparator;
        this.comparator = comparator != null
                ? (Comparator<Object>) comparator
                : (a, b) -> ((Comparable<Object>) a).compareTo(b);
        this.ownerToken = null;
    }

    @SuppressWarnings("unchecked")
    private MezzeSortedSet(Object[] elements, int length, Comparator<?> comparator, Object[] ownerToken) {
        this.elements = elements;
        this.length = length;
        this.naturalOrder = comparator == null;
        this.customComparator = comparator;
        this.comparator = comparator != null
                ? (Comparator<Object>) comparator
                : (a, b) -> ((Comparable<Object>) a).compareTo(b);
        this.ownerToken = ownerToken;
    }

    /**
     * Whether this set may still write into its own array — only ever the
     * append in {@link #appendInPlace}, at index {@code length}. Reading does
     * NOT revoke it; see {@code MezzeSortedMap.isOwner} for why that is sound
     * and for what it was protecting against before the middle-insert path was
     * deleted as BUG 40.
     */
    private boolean isOwner() {
        return ownerToken != null && ownerToken[0] == this;
    }

    // ===== CONSTRUCTION =====

    /**
     * Returns an empty sorted set.
     */
    public static <A> MezzeSortedSet<A> empty() {
        return new MezzeSortedSet<>(new Object[0], null);
    }

    /**
     * Returns an empty sorted set with custom comparator.
     */
    /**
     * The first {@code n} of {@code elems}, in ANY order, as a sorted set — one stable sort
     * and one pass, O(n log n). Of elements that compare equal the FIRST is kept, as a chain
     * of {@link #addObject} keeps the one already present.
     *
     * <p>WHY: this set is a flat sorted array, so {@code addObject} of an out-of-order
     * element copies the tail, and building one element at a time was O(n^2) — the same
     * defect as {@code MezzeSortedMap.fromUnsorted} fixes (2026-12-19).
     */
    /** The first {@code n} of {@code elems}, which the caller guarantees are ASCENDING and
     *  UNIQUE under {@code comparator} (a filter or a range of a sorted set), as a sorted set
     *  with no comparison — an {@link #addObject} per survivor binary-searched each through the
     *  comparator, a guest call per probe. See {@code MezzeSortedMap.ofSorted}. */
    public static <A> MezzeSortedSet<A> ofSorted(Object[] elems, int n, Comparator<?> comparator) {
        return new MezzeSortedSet<>(n == elems.length ? elems : Arrays.copyOf(elems, n), n, comparator, null);
    }

    @SuppressWarnings("unchecked")
    public static <A> MezzeSortedSet<A> fromUnsorted(Object[] elems, int n, Comparator<?> comparator) {
        if (n == 0) return (MezzeSortedSet<A>) empty((Comparator<? super A>) comparator);
        Comparator<Object> cmp = comparator != null
                ? (Comparator<Object>) comparator
                : (a, b) -> ((Comparable<Object>) a).compareTo(b);
        Object[] sorted = java.util.Arrays.copyOf(elems, n);
        java.util.Arrays.sort(sorted, cmp);               // TimSort on objects: stable
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (m > 0 && cmp.compare(sorted[m - 1], sorted[i]) == 0) continue;
            sorted[m++] = sorted[i];
        }
        return new MezzeSortedSet<>(sorted, m, comparator, null);
    }

    public static <A> MezzeSortedSet<A> empty(Comparator<? super A> comparator) {
        return new MezzeSortedSet<>(new Object[0], comparator);
    }

    /**
     * Creates a sorted set with a single element.
     */
    public static <A> MezzeSortedSet<A> of(A element) {
        return new MezzeSortedSet<>(new Object[]{element}, null);
    }

    /**
     * Creates a sorted set from varargs.
     */
    @SafeVarargs
    public static <A> MezzeSortedSet<A> of(A... elements) {
        if (elements.length == 0) return empty();
        if (elements.length == 1) return of(elements[0]);

        // Sort and deduplicate
        Object[] sorted = elements.clone();
        Arrays.sort(sorted);
        return fromSortedArrayWithDuplicates(sorted, null);
    }

    /**
     * Creates a sorted set of longs.
     */
    public static MezzeSortedSet<Long> ofLongs(long... elements) {
        if (elements.length == 0) return empty();

        long[] sorted = elements.clone();
        Arrays.sort(sorted);

        // Deduplicate
        int uniqueCount = 1;
        for (int i = 1; i < sorted.length; i++) {
            if (sorted[i] != sorted[uniqueCount - 1]) {
                sorted[uniqueCount++] = sorted[i];
            }
        }

        Object[] boxed = new Object[uniqueCount];
        for (int i = 0; i < uniqueCount; i++) {
            boxed[i] = sorted[i];
        }

        return new MezzeSortedSet<>(boxed, null);
    }

    @TruffleBoundary
    private static <A> MezzeSortedSet<A> fromSortedArrayWithDuplicates(
            Object[] sorted, Comparator<? super A> comparator) {
        // Count unique elements
        int uniqueCount = 1;
        for (int i = 1; i < sorted.length; i++) {
            if (!Objects.equals(sorted[i], sorted[i - 1])) {
                uniqueCount++;
            }
        }

        if (uniqueCount == sorted.length) {
            return new MezzeSortedSet<>(sorted, comparator);
        }

        // Create deduplicated array
        Object[] unique = new Object[uniqueCount];
        unique[0] = sorted[0];
        int j = 1;
        for (int i = 1; i < sorted.length; i++) {
            if (!Objects.equals(sorted[i], sorted[i - 1])) {
                unique[j++] = sorted[i];
            }
        }

        return new MezzeSortedSet<>(unique, comparator);
    }

    // ===== ACCESS =====

    /**
     * Returns the number of elements.
     */
    /**
     * The element at a position in sort order, for a search driven from
     * OUTSIDE this class — the Set peer of {@code MezzeSortedMap.keyAt}, and
     * for the same reason: a lookup running in here put the COMPARISON in host
     * code, which could only reach the program's `Ord` by calling back out,
     * and Graal cannot inline a guest function into host code.
     *
     * <p>This probe does NOT revoke ownership, though it used to: it is
     * bounded by {@code length} and the only in-place write lands AT
     * {@code length}. See {@code MezzeSortedMap.isOwner}.
     */
    public Object elementAt(int i) {
        if (i < 0 || i >= length) {
            throw new IndexOutOfBoundsException("sorted set index " + i + " of " + length);
        }
        return elements[i];
    }

    public int size() {
        return length;
    }

    /**
     * Returns true if empty.
     */
    public boolean isEmpty() {
        return length == 0;
    }

    /**
     * Returns true if the element is present.
     */
    public boolean contains(A elem) {
        return binarySearch(elem) >= 0;
    }

    /**
     * Binary search for element.
     * Returns index if found, or -(insertionPoint + 1) if not found.
     */
    private int binarySearch(A elem) {
        return binarySearchObject(elem);
    }

    /**
     * Binary search for element (raw type version).
     */
    private int binarySearchObject(Object elem) {
        int low = 0;
        int high = length - 1;

        while (low <= high) {
            int mid = (low + high) >>> 1;
            @SuppressWarnings("unchecked")
            int cmp = comparator.compare(elements[mid], elem);

            if (cmp < 0) {
                low = mid + 1;
            } else if (cmp > 0) {
                high = mid - 1;
            } else {
                return mid;
            }
        }

        return -(low + 1);
    }

    // ===== RAW TYPE METHODS (for interpreter use) =====

    /**
     * Returns true if the element is present (raw type version).
     */
    /** This set's ordering. Natives that answer range / bound / min-by questions
     *  must use it rather than their own comparison, or they disagree with how the
     *  set is actually ordered. */
    public Comparator<Object> comparator() {
        return comparator;
    }

    /**
     * The same elements ordered by [cmp]. A pure field swap — NOT a re-sort:
     * callers pass the comparator derived from the element's own Ord, which is
     * the ordering that built the set, so the array is already consistent with it.
     * Used to install a Mezze-derived comparator on a set that was created with the
     * natural one (`empty {}` knows no element type yet).
     */
    public MezzeSortedSet<A> withComparator(Comparator<? super A> cmp) {
        if (cmp == null || cmp == this.comparator) return this;
        // Hands the array over, and the result can escape sharing it:
        // `addObject` of a present element and `removeObject` of an absent one
        // both return `this`. Sound because the only in-place write lands
        // outside the window either set reads.
        return new MezzeSortedSet<>(elements, length, cmp, null);
    }

    public boolean containsObject(Object elem) {
        return binarySearchObject(elem) >= 0;
    }

    /**
     * Returns a new sorted set with the element added (raw type version).
     */
    @SuppressWarnings("unchecked")
    public MezzeSortedSet<A> addObject(Object elem) {
        int idx = binarySearchObject(elem);
        if (idx >= 0) {
            return this;  // Already present
        }

        int insertPos = -(idx + 1);

        if (insertPos == length && canAppendInPlace()) return appendInPlace(elem);

        // Allocate with spare capacity
        int newCapacity = Math.max(length + 1, length + (length >> 1) + 4);
        Object[] newElements = new Object[newCapacity];
        System.arraycopy(elements, 0, newElements, 0, insertPos);
        newElements[insertPos] = elem;
        System.arraycopy(elements, insertPos, newElements, insertPos + 1, length - insertPos);

        Object[] token = new Object[1];
        @SuppressWarnings("unchecked")
        MezzeSortedSet<A> result = new MezzeSortedSet<>(newElements, length + 1, customComparator, token);
        token[0] = result;
        return result;
    }

    /**
     * Returns a new sorted set with the element removed (raw type version).
     */
    @SuppressWarnings("unchecked")
    public MezzeSortedSet<A> removeObject(Object elem) {
        int idx = binarySearchObject(elem);
        if (idx < 0) {
            return this;  // Not present
        }

        if (length == 1) {
            return empty();
        }

        Object[] newElements = new Object[length - 1];
        System.arraycopy(elements, 0, newElements, 0, idx);
        System.arraycopy(elements, idx + 1, newElements, idx, length - idx - 1);

        return new MezzeSortedSet<>(newElements, customComparator);
    }

    /**
     * Remove the element at a position in sort order, for a caller that has
     * ALREADY located it. Makes no comparison; see
     * {@code MezzeSortedMap.removeAt}.
     */
    public MezzeSortedSet<A> removeAt(int i) {
        if (i < 0 || i >= length) {
            throw new IndexOutOfBoundsException("sorted set remove index " + i + " of " + length);
        }
        if (length == 1) return empty();

        Object[] newElements = new Object[length - 1];
        System.arraycopy(elements, 0, newElements, 0, i);
        System.arraycopy(elements, i + 1, newElements, i, length - i - 1);
        return new MezzeSortedSet<>(newElements, customComparator);
    }

    /**
     * The elements at {@code [from, to)} of the sort order, as a new set. One
     * array copy and no comparison; see {@code MezzeSortedMap.slice}.
     */
    public MezzeSortedSet<A> slice(int from, int to) {
        int lo = Math.max(0, Math.min(from, length));
        int hi = Math.max(lo, Math.min(to, length));
        if (lo == hi) return empty(comparator);
        return new MezzeSortedSet<>(Arrays.copyOfRange(elements, lo, hi), customComparator);
    }

    /**
     * Creates a sorted set from raw Object iterable (for interpreter use).
     */
    @SuppressWarnings("unchecked")
    public static <A> MezzeSortedSet<A> fromIterable(Iterable<?> elements) {
        MezzeSortedSet<A> result = empty();
        for (Object elem : elements) {
            result = result.addObject(elem);
        }
        return result;
    }

    /**
     * Returns the minimum element, or throws if empty.
     */
    @SuppressWarnings("unchecked")
    public A min() {
        if (isEmpty()) {
            throw new NoSuchElementException("Empty set");
        }
        return (A) elements[0];
    }

    /**
     * Returns the maximum element, or throws if empty.
     */
    @SuppressWarnings("unchecked")
    public A max() {
        if (isEmpty()) {
            throw new NoSuchElementException("Empty set");
        }
        return (A) elements[length - 1];
    }

    /**
     * Returns the element at index.
     */
    @SuppressWarnings("unchecked")
    public A get(int index) {
        return (A) elements[index];
    }

    // ===== UPDATE =====

    /**
     * Returns a new sorted set with the element added.
     */
    public MezzeSortedSet<A> add(A elem) {
        return addObject(elem);
    }

    /** Whether {@link #appendInPlace} may run. */
    private boolean canAppendInPlace() {
        return isOwner() && length < elements.length;
    }

    /**
     * Append at index {@code length} without copying, handing the token to the
     * result. The only in-place write in this class, and sound by
     * ADDRESSABILITY: every set holding this array reads {@code [0, length)},
     * so none of them can address the slot. See
     * {@code MezzeSortedMap.appendInPlace} for the middle-insert sibling that
     * was deleted as BUG 40.
     */
    @SuppressWarnings("unchecked")
    private MezzeSortedSet<A> appendInPlace(Object elem) {
        elements[length] = elem;
        Object[] token = ownerToken;
        MezzeSortedSet<A> result = new MezzeSortedSet<>(elements, length + 1, comparator, token);
        token[0] = result;
        return result;
    }

    /**
     * Add an element at a position in sort order, for a caller that has ALREADY
     * established it is absent and where it goes — the guest-side binary search
     * in {@code std::collections::sorted_set}. Makes no comparison and so needs
     * no comparator; the native search cost ~30 ns a comparison.
     *
     * <p>THE CALLER OWNS THE ORDERING: {@code insertPos} must be the index that
     * keeps the array sorted, which the guest search returns encoded as
     * {@code -(insertPos + 1)} when the element is absent. A wrong position
     * silently produces an unsorted array that every later search misreads.
     */
    public MezzeSortedSet<A> addAt(int insertPos, Object elem) {
        if (insertPos < 0 || insertPos > length) {
            throw new IndexOutOfBoundsException(
                    "sorted set insert position " + insertPos + " of " + length);
        }
        if (insertPos == length && canAppendInPlace()) return appendInPlace(elem);

        int newCapacity = Math.max(length + 1, length + (length >> 1) + 4);
        Object[] newElements = new Object[newCapacity];
        System.arraycopy(elements, 0, newElements, 0, insertPos);
        newElements[insertPos] = elem;
        System.arraycopy(elements, insertPos, newElements, insertPos + 1, length - insertPos);

        Object[] token = new Object[1];
        @SuppressWarnings("unchecked")
        MezzeSortedSet<A> result =
                new MezzeSortedSet<>(newElements, length + 1, customComparator, token);
        token[0] = result;
        return result;
    }

    /**
     * Returns a new sorted set with the element removed.
     */
    public MezzeSortedSet<A> remove(A elem) {
        int idx = binarySearch(elem);
        if (idx < 0) {
            return this;  // Not present
        }

        if (length == 1) {
            return empty();
        }

        Object[] newElements = new Object[length - 1];
        System.arraycopy(elements, 0, newElements, 0, idx);
        System.arraycopy(elements, idx + 1, newElements, idx, length - idx - 1);

        return new MezzeSortedSet<>(newElements, customComparator);
    }

    // ===== RANGE OPERATIONS =====

    /**
     * Returns elements in range [from, to].
     */
    public MezzeSortedSet<A> range(A from, A to) {
        int fromIdx = binarySearch(from);
        if (fromIdx < 0) fromIdx = -(fromIdx + 1);

        int toIdx = binarySearch(to);
        if (toIdx < 0) {
            toIdx = -(toIdx + 1);
        } else {
            toIdx++;  // Include the 'to' element
        }

        if (fromIdx >= toIdx) {
            return empty();
        }

        return new MezzeSortedSet<>(Arrays.copyOfRange(elements, fromIdx, toIdx), customComparator);
    }

    /**
     * Returns elements >= from.
     */
    public MezzeSortedSet<A> rangeFrom(A from) {
        int idx = binarySearch(from);
        if (idx < 0) idx = -(idx + 1);

        if (idx >= length) {
            return empty();
        }

        return new MezzeSortedSet<>(Arrays.copyOfRange(elements, idx, length), customComparator);
    }

    /**
     * Returns elements <= to.
     */
    public MezzeSortedSet<A> rangeTo(A to) {
        int idx = binarySearch(to);
        if (idx < 0) {
            idx = -(idx + 1);
        } else {
            idx++;  // Include the 'to' element
        }

        if (idx <= 0) {
            return empty();
        }

        return new MezzeSortedSet<>(Arrays.copyOfRange(elements, 0, idx), customComparator);
    }

    // ===== NAVIGATION =====

    /**
     * Returns the greatest element <= given, or null if none.
     */
    @SuppressWarnings("unchecked")
    public A floor(A elem) {
        int idx = binarySearch(elem);
        if (idx >= 0) {
            return (A) elements[idx];
        }
        int insertPos = -(idx + 1);
        if (insertPos == 0) {
            return null;
        }
        return (A) elements[insertPos - 1];
    }

    /**
     * Returns the smallest element >= given, or null if none.
     */
    @SuppressWarnings("unchecked")
    public A ceiling(A elem) {
        int idx = binarySearch(elem);
        if (idx >= 0) {
            return (A) elements[idx];
        }
        int insertPos = -(idx + 1);
        if (insertPos >= length) {
            return null;
        }
        return (A) elements[insertPos];
    }

    /**
     * Returns the greatest element < given, or null if none.
     */
    @SuppressWarnings("unchecked")
    public A lower(A elem) {
        int idx = binarySearch(elem);
        if (idx >= 0) {
            idx--;
        } else {
            idx = -(idx + 1) - 1;
        }
        if (idx < 0) {
            return null;
        }
        return (A) elements[idx];
    }

    /**
     * Returns the smallest element > given, or null if none.
     */
    @SuppressWarnings("unchecked")
    public A higher(A elem) {
        int idx = binarySearch(elem);
        if (idx >= 0) {
            idx++;
        } else {
            idx = -(idx + 1);
        }
        if (idx >= length) {
            return null;
        }
        return (A) elements[idx];
    }

    // ===== SET OPERATIONS =====

    /**
     * Compares two elements using the comparator.
     * For Long elements, uses unboxed comparison for speed.
     */
    @SuppressWarnings("unchecked")
    private int compareElements(Object a, Object b) {
        // THE TYPE-BASED FAST PATHS ARE GATED ON NATURAL ORDER. They answer
        // without consulting `comparator`, which is sound only where the two
        // agree. A newtype over Int is a boxed Long here, so an author's
        // descending `Ord` was silently overridden by `Long.compare` —
        // known-bugs.md BUG 44.
        if (naturalOrder) {
            if (a instanceof Long la && b instanceof Long lb) {
                return Long.compare(la, lb);
            }
            if (a instanceof Integer ia && b instanceof Integer ib) {
                return Integer.compare(ia, ib);
            }
            if (a instanceof String sa && b instanceof String sb) {
                return sa.compareTo(sb);
            }
        }
        return comparator.compare(a, b);
    }

    /**
     * Union with another sorted set.
     * Optimized: uses specialized comparison for common types.
     */
    public MezzeSortedSet<A> union(MezzeSortedSet<A> other) {
        if (isEmpty()) return other;
        if (other.isEmpty()) return this;

        // Merge sorted arrays
        Object[] result = new Object[length + other.length];
        int i = 0, j = 0, k = 0;

        while (i < length && j < other.length) {
            int cmp = compareElements(elements[i], other.elements[j]);
            if (cmp < 0) {
                result[k++] = elements[i++];
            } else if (cmp > 0) {
                result[k++] = other.elements[j++];
            } else {
                result[k++] = elements[i++];
                j++;  // Skip duplicate
            }
        }

        while (i < length) {
            result[k++] = elements[i++];
        }
        while (j < other.length) {
            result[k++] = other.elements[j++];
        }

        return new MezzeSortedSet<>(Arrays.copyOf(result, k), customComparator);
    }

    /**
     * The elements in exactly one of the two sets, by one merge of the two sorted arrays —
     * one comparison per step, every result written in order.
     *
     * <p>It was two membership passes adding each survivor with {@link #addObject}: the
     * second pass appended the other set's elements behind the first's, out of order, so
     * each one copied the tail — `sorted_set::symmetric_difference` grew 4.4x from 200 to
     * 20 000 elements (`bench/cases/sorted_setops`, 2026-12-19).
     */
    public MezzeSortedSet<A> symmetricDifference(MezzeSortedSet<A> other) {
        if (isEmpty()) return other;
        if (other.isEmpty()) return this;
        Object[] result = new Object[length + other.length];
        int i = 0, j = 0, k = 0;
        while (i < length && j < other.length) {
            int cmp = compareElements(elements[i], other.elements[j]);
            if (cmp < 0) {
                result[k++] = elements[i++];
            } else if (cmp > 0) {
                result[k++] = other.elements[j++];
            } else {
                i++;
                j++;   // in both: in neither result
            }
        }
        while (i < length) result[k++] = elements[i++];
        while (j < other.length) result[k++] = other.elements[j++];
        return new MezzeSortedSet<>(Arrays.copyOf(result, k), customComparator);
    }

    /**
     * Intersection with another sorted set.
     * Optimized: uses specialized comparison for common types.
     */
    public MezzeSortedSet<A> intersect(MezzeSortedSet<A> other) {
        if (isEmpty() || other.isEmpty()) return empty();

        Object[] result = new Object[Math.min(length, other.length)];
        int i = 0, j = 0, k = 0;

        while (i < length && j < other.length) {
            int cmp = compareElements(elements[i], other.elements[j]);
            if (cmp < 0) {
                i++;
            } else if (cmp > 0) {
                j++;
            } else {
                result[k++] = elements[i++];
                j++;
            }
        }

        if (k == 0) return empty();
        return new MezzeSortedSet<>(Arrays.copyOf(result, k), customComparator);
    }

    /**
     * Difference (this - other).
     * Optimized: uses specialized comparison for common types.
     */
    public MezzeSortedSet<A> difference(MezzeSortedSet<A> other) {
        if (isEmpty()) return this;
        if (other.isEmpty()) return this;

        Object[] result = new Object[length];
        int i = 0, j = 0, k = 0;

        while (i < length && j < other.length) {
            int cmp = compareElements(elements[i], other.elements[j]);
            if (cmp < 0) {
                result[k++] = elements[i++];
            } else if (cmp > 0) {
                j++;
            } else {
                i++;
                j++;
            }
        }

        while (i < length) {
            result[k++] = elements[i++];
        }

        if (k == 0) return empty();
        return new MezzeSortedSet<>(Arrays.copyOf(result, k), customComparator);
    }

    // ===== ITERATION =====

    @Override
    public Iterator<A> iterator() {
        return new SortedIter();
    }

    /** Index iteration, and a chunk at a time through ChunkFill (one arraycopy) for the fused loop's cursor. */
    private final class SortedIter implements Iterator<A>, com.mezze.datastructures.util.ChunkFill {
            private int index = 0;

            @Override
            public int fill(Object[] buf) {
                int k = Math.min(buf.length, length - index);
                System.arraycopy(elements, index, buf, 0, k);
                index += k;
                return k;
            }

            @Override
            public boolean hasNext() {
                return index < length;
            }

            @Override
            @SuppressWarnings("unchecked")
            public A next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return (A) elements[index++];
            }
    }

    /**
     * Returns all elements as array.
     */
    @SuppressWarnings("unchecked")
    public A[] toArray() {
        return (A[]) Arrays.copyOf(elements, length);
    }

    // ===== OBJECT METHODS =====

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("SortedSet(");
        for (int i = 0; i < length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(elements[i]);
        }
        sb.append(")");
        return sb.toString();
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (!(obj instanceof MezzeSortedSet<?> other)) return false;
        if (this.length != other.length) return false;
        for (int i = 0; i < length; i++) {
            if (!java.util.Objects.equals(elements[i], other.elements[i])) return false;
        }
        return true;
    }

    @Override
    public int hashCode() {
        int h = 1;
        for (int i = 0; i < length; i++) {
            h = 31 * h + java.util.Objects.hashCode(elements[i]);
        }
        return h;
    }

    // ===== INTEROP LIBRARY =====

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    boolean hasArrayElements() {
        return true;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    long getArraySize() {
        return length;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    boolean isArrayElementReadable(long index) {
        return index >= 0 && index < length;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    Object readArrayElement(long index) throws InvalidArrayIndexException {
        if (index < 0 || index >= length) {
            throw InvalidArrayIndexException.create(index);
        }
        return elements[(int) index];
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    boolean isArrayElementModifiable(@SuppressWarnings("unused") long index) {
        return false;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    boolean isArrayElementInsertable(@SuppressWarnings("unused") long index) {
        return false;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    void writeArrayElement(@SuppressWarnings("unused") long index, @SuppressWarnings("unused") Object value) throws UnsupportedMessageException {
        throw UnsupportedMessageException.create();
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    boolean hasIterator() {
        return true;
    }

    @ExportMessage
   @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    Object getIterator() {
        return new SortedSetIterator(iterator());
    }

    @ExportLibrary(InteropLibrary.class)
    static final class SortedSetIterator implements TruffleObject {
        private final Iterator<?> iterator;

        SortedSetIterator(Iterator<?> iterator) {
            this.iterator = iterator;
        }

        @ExportMessage
       @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        boolean isIterator() {
            return true;
        }

        @ExportMessage
       @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        boolean hasIteratorNextElement() {
            return iterator.hasNext();
        }

        @ExportMessage
       @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
        Object getIteratorNextElement() throws UnsupportedMessageException {
            if (!iterator.hasNext()) {
                throw UnsupportedMessageException.create();
            }
            return iterator.next();
        }
    }
}
