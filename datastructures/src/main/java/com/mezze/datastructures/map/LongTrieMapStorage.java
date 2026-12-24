package com.mezze.datastructures.map;

import com.mezze.datastructures.util.TrieHash;

/**
 * A persistent hash-array-mapped trie keyed on primitive {@code long}.
 *
 * <p>WHY THIS REPLACES THE OPEN-ADDRESSED TABLE. {@code LongHashMapStorage}
 * reached O(1) inserts by MUTATING its arrays whenever it still held an
 * ownership token, and handing the token to the derived storage. That makes a
 * derivation observable in the map it was derived from — BUG 38: a base map
 * reported 777 where the program had stored 300, and {@code contains_key} true
 * for a key only the derived map had, leaving the base self-inconsistent
 * (its {@code size} said 64 while a 65th key answered present).
 *
 * <p>The ownership token establishes "only one storage may WRITE these arrays".
 * What a persistent map needs is "no storage may OBSERVE a write it did not
 * make", and no amount of bookkeeping over shared mutable arrays provides it:
 * a superseded storage can only reconstruct its view from forward links (which
 * retain every later version — measured at 2.57 GB surviving each young
 * collection against HEAD's 19 MB) or from an undo log (unbounded, and retained
 * by the current version, which is the one appending to it). That whole family
 * was implemented, measured and discarded; see PERF-LOG and known-bugs BUG 38.
 *
 * <p>Structural sharing has the property directly. No version references
 * another, nothing is ever overwritten, and nothing needs undoing. An update
 * copies only the nodes on one root-to-leaf path — O(log32 n) — so the
 * shared-base case costs the same as any other update instead of cloning the
 * whole table.
 *
 * <p>NO COLLISION NODES, and that is not an omission. {@link #mix} is the
 * murmur3 64-bit finalizer, which is a BIJECTION on 64 bits: distinct keys
 * cannot share a full hash, so two keys can only travel together while their
 * hashes agree, and they must part before the 64 bits run out. Depth is bounded
 * at 13 levels and the "same hash, different key" case the general HAMT needs a
 * collision node for cannot arise. The impossible branch throws rather than
 * looping.
 *
 * <p>A null value means absent, the same convention the storage it replaces
 * used ({@code containsKey} was {@code getLong(key) != null}).
 */
public final class LongTrieMapStorage implements MapStorage {

    /** 5 bits of hash per level: 32 slots, one int bitmap each. */
    private static final int BITS = 5;
    private static final int MASK = 31;

    private static final long[] NO_KEYS = new long[0];
    private static final Object[] NO_VALUES = new Object[0];
    private static final Node[] NO_NODES = new Node[0];
    private static final Node EMPTY_ROOT = new Node(0, 0, NO_KEYS, NO_VALUES, NO_NODES);

    private final Node root;
    private final int size;

    public LongTrieMapStorage() {
        this(EMPTY_ROOT, 0);
    }

    private LongTrieMapStorage(Node root, int size) {
        this.root = root;
        this.size = size;
    }

    /**
     * One trie level. {@code dataMap} marks the slots holding an inline entry
     * and {@code nodeMap} the slots holding a child; a slot is in at most one.
     * Entries and children are stored compactly in bitmap order, so a node is
     * exactly as wide as it is occupied.
     *
     * <p>All fields final: this is the whole point. Nothing here is ever
     * written after construction, which is why no version can observe another.
     */
    static final class Node {
        final int dataMap;
        final int nodeMap;
        final long[] keys;
        /**
         * The values, boxed — or NULL when {@link #lvals} holds them.
         *
         * <p>EXACTLY ONE of the two is non-null. A node whose values are all
         * {@code java.lang.Long} keeps them in {@code lvals} as primitives; any
         * other node keeps {@code Object[]} (an empty node keeps the empty one).
         * The choice is per NODE, so a map with one non-Int value pays for boxes
         * in that one node of up to 32 entries and nowhere else.
         *
         * <p>WHY: a walk over boxed values dereferences one {@code Long} per entry,
         * each its own cache line. MEASURED 2026-12-18, `bench/cases/collfold`,
         * 200 000 Int->Int entries: `sum_values` 5 107 ps/elem against 2 311 for
         * the set's walk over the same keys in {@code long[]} — the same
         * traversal, minus the dereference. `perf/areas/maps.md`.
         */
        final Object[] values;
        final long[] lvals;
        final Node[] nodes;

        /** The general constructor: NORMALISES, so an all-Long array is unboxed. */
        Node(int dataMap, int nodeMap, long[] keys, Object[] values, Node[] nodes) {
            this.dataMap = dataMap;
            this.nodeMap = nodeMap;
            this.keys = keys;
            this.nodes = nodes;
            long[] unboxed = unboxOrNull(values);
            this.lvals = unboxed;
            this.values = unboxed == null ? values : null;
        }

        /** Already primitive — the hot path of an Int-valued map. Never empty. */
        Node(int dataMap, int nodeMap, long[] keys, long[] lvals, Node[] nodes) {
            this.dataMap = dataMap;
            this.nodeMap = nodeMap;
            this.keys = keys;
            this.nodes = nodes;
            this.lvals = lvals;
            this.values = null;
        }

        /** The values of [from] as they are, other parts replaced: no scan, no copy. */
        Node(int dataMap, int nodeMap, long[] keys, Node from, Node[] nodes) {
            this.dataMap = dataMap;
            this.nodeMap = nodeMap;
            this.keys = keys;
            this.nodes = nodes;
            this.lvals = from.lvals;
            this.values = from.values;
        }

        private static long[] unboxOrNull(Object[] values) {
            int n = values.length;
            if (n == 0) return null;
            for (Object v : values) if (!(v instanceof Long)) return null;
            long[] out = new long[n];
            for (int i = 0; i < n; i++) out[i] = (Long) values[i];
            return out;
        }

        /** The value at [i], boxed on demand when this node is primitive. */
        Object val(int i) {
            return lvals != null ? (Object) Long.valueOf(lvals[i]) : values[i];
        }

        /** The values as an Object[] — the node's own, or a fresh boxed copy. For the
         *  generic paths only; the caller must not write to it without cloning. */
        Object[] boxed() {
            if (lvals == null) return values;
            Object[] out = new Object[lvals.length];
            for (int i = 0; i < out.length; i++) out[i] = lvals[i];
            return out;
        }
    }

    // ───────────────────────────── reads ─────────────────────────────

    @Override
    public int size() {
        return size;
    }

    public Object getLong(long key) {
        Node n = root;
        long hash = TrieHash.mix64(key);
        for (int shift = 0; ; shift += BITS) {
            int bit = 1 << (int) ((hash >>> shift) & MASK);
            if ((n.dataMap & bit) != 0) {
                int i = Integer.bitCount(n.dataMap & (bit - 1));
                return n.keys[i] == key ? n.val(i) : null;
            }
            if ((n.nodeMap & bit) == 0) return null;
            n = n.nodes[Integer.bitCount(n.nodeMap & (bit - 1))];
        }
    }

    @Override
    public Object get(Object key) {
        return key instanceof Long l ? getLong(l) : null;
    }

    public boolean containsKeyLong(long key) {
        return getLong(key) != null;
    }

    @Override
    public boolean containsKey(Object key) {
        return key instanceof Long l && getLong(l) != null;
    }

    @Override
    public byte getStrategyTag() {
        return TAG_HASH;
    }

    // ───────────────────────────── insert ────────────────────────────

    @Override
    public MapStorage put(Object key, Object value) {
        if (key instanceof Long l) return putLong(l, value);
        return transitionToGeneric().put(key, value);
    }

    public MapStorage putLong(long key, Object value) {
        int[] grew = new int[1];
        Node newRoot = insert(root, key, value, TrieHash.mix64(key), 0, grew);
        if (newRoot == root) return this;
        return new LongTrieMapStorage(newRoot, size + grew[0]);
    }

    /**
     * STRUCTURAL MERGE — combines two tries, sharing every subtree only one
     * side has, and rehashing nothing.
     *
     * <p>{@code MezzeMap.putAll} collected both sides into arrays and called
     * {@link MezzeMap#fromEntries}, which hashes every key again and throws
     * both input tries away. Its set twin,
     * {@code LongTrieSetStorage.unionWith}, measured 3.6x on the same shape
     * after the rebuild was found to be 72-84% of the work.
     *
     * <p>OTHER'S VALUES WIN, which is what {@code putAll} means and what makes
     * this merge asymmetric: see the per-case handling below. No collision
     * case, for the reason the class comment gives — {@link TrieHash#mix64} is
     * a bijection, so distinct keys part before the bits run out.
     */
    static LongTrieMapStorage mergeWith(LongTrieMapStorage a, LongTrieMapStorage b) {
        int[] grew = new int[1];
        Node root = mergeNodes(a.root, b.root, 0, grew);
        return new LongTrieMapStorage(root, a.size + grew[0]);
    }

    private static Node mergeNodes(Node a, Node b, int shift, int[] grew) {
        // The same subtree on both sides: every key collides and B wins every
        // one, and B's values are already in place — so B's node IS the answer.
        // (The set version returns A here; for a map the winner matters.)
        if (a == b) return b;

        int dataOnly = 0, nodeOnly = 0;
        int bits = a.dataMap | a.nodeMap | b.dataMap | b.nodeMap;

        int rest = bits;
        while (rest != 0) {
            int bit = rest & -rest;
            rest ^= bit;
            boolean aData = (a.dataMap & bit) != 0, aNode = (a.nodeMap & bit) != 0;
            boolean bData = (b.dataMap & bit) != 0, bNode = (b.nodeMap & bit) != 0;
            if (aData && bData) {
                if (a.keys[idx(a.dataMap, bit)] == b.keys[idx(b.dataMap, bit)]) {
                    dataOnly |= bit;
                } else {
                    nodeOnly |= bit;
                }
            } else if (aNode || bNode) {
                nodeOnly |= bit;
            } else {
                dataOnly |= bit;
            }
        }

        int nData = Integer.bitCount(dataOnly), nNodes = Integer.bitCount(nodeOnly);
        long[] keys = nData == 0 ? NO_KEYS : new long[nData];
        // Two primitive nodes merge into a primitive node with no box built.
        boolean prim = nData != 0
            && (a.keys.length == 0 || a.lvals != null)
            && (b.keys.length == 0 || b.lvals != null);
        long[] lv = prim ? new long[nData] : null;
        Object[] values = prim ? null : (nData == 0 ? NO_VALUES : new Object[nData]);
        Node[] nodes = nNodes == 0 ? NO_NODES : new Node[nNodes];
        int di = 0, ni = 0;

        rest = bits;
        while (rest != 0) {
            int bit = rest & -rest;
            rest ^= bit;
            boolean aData = (a.dataMap & bit) != 0, aNode = (a.nodeMap & bit) != 0;
            boolean bData = (b.dataMap & bit) != 0, bNode = (b.nodeMap & bit) != 0;

            if (aData && bData) {
                int ia = idx(a.dataMap, bit), ib = idx(b.dataMap, bit);
                long ka = a.keys[ia], kb = b.keys[ib];
                if (ka == kb) {
                    // Same key: B wins.
                    keys[di] = kb;
                    if (prim) lv[di++] = b.lvals[ib]; else values[di++] = b.val(ib);
                } else {
                    grew[0]++;
                    nodes[ni++] = merge(ka, a.val(ia), TrieHash.mix64(ka),
                        kb, b.val(ib), TrieHash.mix64(kb), shift + BITS);
                }
            } else if (aData && bNode) {
                // A's single entry against B's subtree. `insert` OVERWRITES, so
                // using it here would make A the winner on a shared key, which
                // is backwards. Containment decides instead: if B already has
                // the key, B's subtree is the answer untouched.
                Node sub = b.nodes[idx(b.nodeMap, bit)];
                int ia = idx(a.dataMap, bit);
                long ka = a.keys[ia];
                long ha = TrieHash.mix64(ka);
                boolean bHas = containsKeyIn(sub, ka, ha, shift + BITS);
                grew[0] += countEntries(sub) - (bHas ? 1 : 0);
                nodes[ni++] = bHas
                    ? sub
                    : insert(sub, ka, a.val(ia), ha, shift + BITS, new int[1]);
            } else if (aNode && bData) {
                // B's entry into A's subtree, overwriting on a shared key —
                // which is the right winner, so `insert` does it directly and
                // its `grew` counts B's entry exactly when it was new.
                Node sub = a.nodes[idx(a.nodeMap, bit)];
                int ib = idx(b.dataMap, bit);
                long kb = b.keys[ib];
                nodes[ni++] = insert(sub, kb, b.val(ib), TrieHash.mix64(kb),
                    shift + BITS, grew);
            } else if (aNode && bNode) {
                nodes[ni++] = mergeNodes(a.nodes[idx(a.nodeMap, bit)],
                    b.nodes[idx(b.nodeMap, bit)], shift + BITS, grew);
            } else if (aData) {
                int ia = idx(a.dataMap, bit);
                keys[di] = a.keys[ia];
                if (prim) lv[di++] = a.lvals[ia]; else values[di++] = a.val(ia);
            } else if (aNode) {
                // SHARED BY REFERENCE: B has nothing here.
                nodes[ni++] = a.nodes[idx(a.nodeMap, bit)];
            } else if (bData) {
                grew[0]++;
                int ib = idx(b.dataMap, bit);
                keys[di] = b.keys[ib];
                if (prim) lv[di++] = b.lvals[ib]; else values[di++] = b.val(ib);
            } else {
                Node sub = b.nodes[idx(b.nodeMap, bit)];
                grew[0] += countEntries(sub);
                nodes[ni++] = sub;
            }
        }

        return prim
            ? new Node(dataOnly, nodeOnly, keys, lv, nodes)
            : new Node(dataOnly, nodeOnly, keys, values, nodes);
    }

    /** The compacted index of [bit] within [map]. */
    private static int idx(int map, int bit) {
        return Integer.bitCount(map & (bit - 1));
    }

    /** Whether [key] is in this subtree, without building anything. */
    private static boolean containsKeyIn(Node n, long key, long hash, int shift) {
        for (;;) {
            int bit = 1 << (int) ((hash >>> shift) & MASK);
            if ((n.dataMap & bit) != 0) {
                return n.keys[idx(n.dataMap, bit)] == key;
            }
            if ((n.nodeMap & bit) == 0) return false;
            n = n.nodes[idx(n.nodeMap, bit)];
            shift += BITS;
        }
    }

    /** Entries in a subtree. Only called for one being transplanted whole. */
    private static int countEntries(Node n) {
        int total = n.keys.length;
        for (Node child : n.nodes) total += countEntries(child);
        return total;
    }

    private static Node insert(Node n, long key, Object value, long hash, int shift, int[] grew) {
        int bit = 1 << (int) ((hash >>> shift) & MASK);

        if ((n.dataMap & bit) != 0) {
            int i = Integer.bitCount(n.dataMap & (bit - 1));
            long had = n.keys[i];
            if (had == key) {
                if (n.lvals != null) {
                    if (value instanceof Long l) {
                        long lv = l;
                        if (n.lvals[i] == lv) return n;
                        long[] lvals = n.lvals.clone();
                        lvals[i] = lv;
                        return new Node(n.dataMap, n.nodeMap, n.keys, lvals, n.nodes);
                    }
                } else if (n.values[i] == value) {
                    return n;
                }
                Object[] values = n.boxed();
                if (values == n.values) values = values.clone();
                values[i] = value;
                return new Node(n.dataMap, n.nodeMap, n.keys, values, n.nodes);
            }
            // Two distinct keys want the same slot: push both one level down.
            grew[0]++;
            Node child = merge(had, n.val(i), TrieHash.mix64(had), key, value, hash, shift + BITS);
            return dataToNode(n, bit, i, child);
        }

        if ((n.nodeMap & bit) != 0) {
            int i = Integer.bitCount(n.nodeMap & (bit - 1));
            Node was = n.nodes[i];
            Node now = insert(was, key, value, hash, shift + BITS, grew);
            if (now == was) return n;
            Node[] nodes = n.nodes.clone();
            nodes[i] = now;
            return new Node(n.dataMap, n.nodeMap, n.keys, n, nodes);
        }

        grew[0]++;
        return withData(n, bit, key, value);
    }

    /**
     * A node holding two entries whose hashes agree down to {@code shift}.
     * Recurses only while they agree; because {@link #mix} is a bijection and
     * the keys differ, they must part within the 64 bits.
     */
    private static Node merge(long k1, Object v1, long h1, long k2, Object v2, long h2, int shift) {
        int i1 = (int) ((h1 >>> shift) & MASK);
        int i2 = (int) ((h2 >>> shift) & MASK);
        if (i1 != i2) {
            int dataMap = (1 << i1) | (1 << i2);
            return i1 < i2
                ? new Node(dataMap, 0, new long[]{k1, k2}, new Object[]{v1, v2}, NO_NODES)
                : new Node(dataMap, 0, new long[]{k2, k1}, new Object[]{v2, v1}, NO_NODES);
        }
        if (shift >= 64) {
            throw new IllegalStateException(
                "two distinct long keys with an identical 64-bit mix — TrieHash.mix64() is not a bijection");
        }
        Node child = merge(k1, v1, h1, k2, v2, h2, shift + BITS);
        return new Node(0, 1 << i1, NO_KEYS, NO_VALUES, new Node[]{child});
    }

    private static Node withData(Node n, int bit, long key, Object value) {
        int i = Integer.bitCount(n.dataMap & (bit - 1));
        long[] keys = insertedAt(n.keys, i, key);
        if (n.lvals != null && value instanceof Long l) {
            return new Node(n.dataMap | bit, n.nodeMap, keys, insertedAt(n.lvals, i, l), n.nodes);
        }
        return new Node(n.dataMap | bit, n.nodeMap, keys, insertedAt(n.boxed(), i, value), n.nodes);
    }

    private static long[] insertedAt(long[] src, int i, long v) {
        long[] out = new long[src.length + 1];
        System.arraycopy(src, 0, out, 0, i);
        out[i] = v;
        System.arraycopy(src, i, out, i + 1, src.length - i);
        return out;
    }

    private static Object[] insertedAt(Object[] src, int i, Object v) {
        Object[] out = new Object[src.length + 1];
        System.arraycopy(src, 0, out, 0, i);
        out[i] = v;
        System.arraycopy(src, i, out, i + 1, src.length - i);
        return out;
    }

    private static long[] removedAt(long[] src, int i) {
        long[] out = new long[src.length - 1];
        System.arraycopy(src, 0, out, 0, i);
        System.arraycopy(src, i + 1, out, i, src.length - i - 1);
        return out;
    }

    /** [n]'s values with the one at [i] dropped, as a node with the other parts as
     *  given. A primitive node stays primitive unless it is left with no values. */
    private static Node withoutValueAt(Node n, int dataMap, int nodeMap, long[] keys, int i, Node[] nodes) {
        if (n.lvals != null && n.lvals.length > 1) {
            return new Node(dataMap, nodeMap, keys, removedAt(n.lvals, i), nodes);
        }
        Object[] src = n.boxed();
        int len = src.length;
        Object[] values = len == 1 ? NO_VALUES : new Object[len - 1];
        System.arraycopy(src, 0, values, 0, i);
        System.arraycopy(src, i + 1, values, i, len - i - 1);
        return new Node(dataMap, nodeMap, keys, values, nodes);
    }

    /** Replace the inline entry at {@code bit} with a child node. */
    private static Node dataToNode(Node n, int bit, int dataIdx, Node child) {
        long[] keys = removedAt(n.keys, dataIdx);
        int ni = Integer.bitCount(n.nodeMap & (bit - 1));
        Node[] nodes = new Node[n.nodes.length + 1];
        System.arraycopy(n.nodes, 0, nodes, 0, ni);
        nodes[ni] = child;
        System.arraycopy(n.nodes, ni, nodes, ni + 1, n.nodes.length - ni);
        return withoutValueAt(n, n.dataMap ^ bit, n.nodeMap | bit, keys, dataIdx, nodes);
    }

    // ───────────────────────────── remove ────────────────────────────

    @Override
    public MapStorage remove(Object key) {
        return key instanceof Long l ? removeLong(l) : this;
    }

    public MapStorage removeLong(long key) {
        boolean[] gone = new boolean[1];
        Node newRoot = delete(root, key, TrieHash.mix64(key), 0, gone);
        if (!gone[0]) return this;
        if (size - 1 == 0) return EmptyMapStorage.INSTANCE;
        return new LongTrieMapStorage(newRoot, size - 1);
    }

    private static Node delete(Node n, long key, long hash, int shift, boolean[] gone) {
        int bit = 1 << (int) ((hash >>> shift) & MASK);

        if ((n.dataMap & bit) != 0) {
            int i = Integer.bitCount(n.dataMap & (bit - 1));
            if (n.keys[i] != key) return n;
            gone[0] = true;
            return withoutData(n, bit, i);
        }

        if ((n.nodeMap & bit) != 0) {
            int i = Integer.bitCount(n.nodeMap & (bit - 1));
            Node was = n.nodes[i];
            Node now = delete(was, key, hash, shift + BITS, gone);
            if (now == was) return n;
            // CANONICALISE: a child reduced to a single inline entry moves back
            // up, so removal cannot leave a chain of one-entry nodes behind and
            // lookups stay as shallow as the contents justify.
            if (now.nodeMap == 0 && Integer.bitCount(now.dataMap) == 1) {
                return nodeToData(n, bit, i, now.keys[0], now.val(0));
            }
            Node[] nodes = n.nodes.clone();
            nodes[i] = now;
            return new Node(n.dataMap, n.nodeMap, n.keys, n, nodes);
        }

        return n;
    }

    private static Node withoutData(Node n, int bit, int i) {
        return withoutValueAt(n, n.dataMap ^ bit, n.nodeMap, removedAt(n.keys, i), i, n.nodes);
    }

    /** Replace the child at {@code bit} with a single inline entry. */
    private static Node nodeToData(Node n, int bit, int nodeIdx, long key, Object value) {
        Node[] nodes = new Node[n.nodes.length - 1];
        System.arraycopy(n.nodes, 0, nodes, 0, nodeIdx);
        System.arraycopy(n.nodes, nodeIdx + 1, nodes, nodeIdx, n.nodes.length - nodeIdx - 1);

        int i = Integer.bitCount(n.dataMap & (bit - 1));
        long[] keys = insertedAt(n.keys, i, key);
        if (n.lvals != null && value instanceof Long l) {
            return new Node(n.dataMap | bit, n.nodeMap ^ bit, keys, insertedAt(n.lvals, i, l), nodes);
        }
        return new Node(n.dataMap | bit, n.nodeMap ^ bit, keys, insertedAt(n.boxed(), i, value), nodes);
    }

    // ──────────────────────────── iteration ──────────────────────────

    @Override
    public Object[] keys() {
        Object[] out = new Object[size];
        collectKeys(root, out, new int[1]);
        return out;
    }

    @Override
    public MapStorage withValues(Object[] newValues) {
        if (size == 0) return this;
        return new LongTrieMapStorage(mapNodeValues(root, newValues, new int[1]), size);
    }

    /**
     * Copies the trie with new values, sharing every {@code long[] keys} array
     * and both bitmaps.
     *
     * <p>Walks in {@link #values()} order — a node's own entries, then its
     * children — so the flat {@code newValues} lines up as it goes.
     */
    /**
     * This map with new Int values, given as primitives in {@link #values()} order.
     * The keys and the trie's shape are shared; no value is boxed on the way in.
     */
    public MapStorage withValuesLong(long[] newValues) {
        if (size == 0) return this;
        return new LongTrieMapStorage(mapNodeValuesLong(root, newValues, new int[1]), size);
    }

    private static Node mapNodeValuesLong(Node n, long[] newValues, int[] at) {
        int len = n.keys.length;
        long[] lv = null;
        if (len != 0) {
            lv = java.util.Arrays.copyOfRange(newValues, at[0], at[0] + len);
            at[0] += len;
        }
        Node[] kids = n.nodes.length == 0 ? n.nodes : new Node[n.nodes.length];
        for (int i = 0; i < n.nodes.length; i++) {
            kids[i] = mapNodeValuesLong(n.nodes[i], newValues, at);
        }
        return lv != null
            ? new Node(n.dataMap, n.nodeMap, n.keys, lv, kids)
            : new Node(n.dataMap, n.nodeMap, n.keys, NO_VALUES, kids);
    }

    private static Node mapNodeValues(Node n, Object[] newValues, int[] at) {
        // Primitive first: when every new value of this node is an Int, no Object[]
        // is built only to be scanned and unboxed by the constructor.
        int len = n.keys.length;
        int from = at[0];
        long[] lv = len == 0 ? null : new long[len];
        for (int i = 0; lv != null && i < len; i++) {
            if (newValues[from + i] instanceof Long l) lv[i] = l; else lv = null;
        }
        Object[] vs = null;
        if (lv == null) {
            vs = len == 0 ? NO_VALUES : new Object[len];
            for (int i = 0; i < len; i++) vs[i] = newValues[from + i];
        }
        at[0] = from + len;
        Node[] kids = n.nodes.length == 0 ? n.nodes : new Node[n.nodes.length];
        for (int i = 0; i < n.nodes.length; i++) {
            kids[i] = mapNodeValues(n.nodes[i], newValues, at);
        }
        return lv != null
            ? new Node(n.dataMap, n.nodeMap, n.keys, lv, kids)
            : new Node(n.dataMap, n.nodeMap, n.keys, vs, kids);
    }

    @Override
    public Object[] values() {
        Object[] out = new Object[size];
        collectValues(root, out, new int[1]);
        return out;
    }

    @Override
    public boolean forEachUntil(java.util.function.BiPredicate<Object, Object> p) {
        return walkUntil(root, p);
    }

    /** {@link #walkUntil}'s order, a chunk at a time (keys boxed as walkUntil boxes them; values via val(i)). */
    @Override
    public com.mezze.datastructures.util.PairChunkFill lazyPairs() {
        return new com.mezze.datastructures.util.LongPairChunkFill() {
            private Node[] frames = new Node[8];
            private int[] child = new int[8];
            private int depth = -1;
            private Node cur;
            private int i;
            { if (root != null) enter(root); }

            private void enter(Node n) {
                if (++depth == frames.length) {
                    frames = java.util.Arrays.copyOf(frames, depth * 2);
                    child = java.util.Arrays.copyOf(child, depth * 2);
                }
                frames[depth] = n;
                child[depth] = 0;
                cur = n;
                i = 0;
            }

            private boolean advance() {
                while (depth >= 0) {
                    Node n = frames[depth];
                    if (child[depth] < n.nodes.length) {
                        enter(n.nodes[child[depth]++]);
                        if (cur.keys.length > 0) return true;
                    } else {
                        frames[depth--] = null;
                    }
                }
                return false;
            }

            @Override public int fillLongPairs(long[] keys, long[] values) {
                int n = 0;
                while (n < keys.length && (cur != null && i < cur.keys.length || advance())) {
                    Node c = cur;
                    if (c.lvals == null) return n > 0 ? n : -1;   // boxed values here: the caller switches
                    int k = Math.min(c.keys.length - i, keys.length - n);
                    System.arraycopy(c.keys, i, keys, n, k);
                    System.arraycopy(c.lvals, i, values, n, k);
                    i += k;
                    n += k;
                }
                return n;
            }

            @Override public int fillPairs(Object[] keys, Object[] values) {
                int n = 0;
                while (n < keys.length && (cur != null && i < cur.keys.length || advance())) {
                    Node c = cur;
                    int lim = Math.min(c.keys.length, i + keys.length - n);
                    while (i < lim) {
                        keys[n] = c.keys[i];
                        values[n++] = c.val(i++);
                    }
                }
                return n;
            }
        };
    }

    /** As {@link #walk}, stopping the moment the predicate says so. */
    private static boolean walkUntil(Node n, java.util.function.BiPredicate<Object, Object> p) {
        for (int i = 0; i < n.keys.length; i++) {
            if (!p.test(n.keys[i], n.val(i))) return false;
        }
        for (Node child : n.nodes) {
            if (!walkUntil(child, p)) return false;
        }
        return true;
    }

    @Override
    public void forEach(java.util.function.BiConsumer<Object, Object> consumer) {
        walk(root, consumer);
    }

    /** Primitive-keyed iteration — no boxing for keys. */
    public void forEachLong(LongValueConsumer consumer) {
        walkLong(root, consumer);
    }

    @FunctionalInterface
    public interface LongValueConsumer {
        void accept(long key, Object value);
    }

    private static void collectKeys(Node n, Object[] out, int[] at) {
        for (int i = 0; i < n.keys.length; i++) out[at[0]++] = Long.valueOf(n.keys[i]);
        for (Node child : n.nodes) collectKeys(child, out, at);
    }

    /**
     * THE KEYS AS RAW LONGS, without the {@code Long.valueOf} per key that
     * {@link #keys()} pays. Walks in exactly {@link #collectKeys} order — a
     * node's own entries, then its children — so a caller may swap one for the
     * other without reordering anything.
     */
    public long[] keysLong() {
        long[] out = new long[size];
        collectKeysLong(root, out, new int[1]);
        return out;
    }

    private static void collectKeysLong(Node n, long[] out, int[] at) {
        for (int i = 0; i < n.keys.length; i++) out[at[0]++] = n.keys[i];
        for (Node child : n.nodes) collectKeysLong(child, out, at);
    }

    /**
     * KEYS AND VALUES IN ONE WALK, {keys, values}, in {@link #keysLong()} order — or null if any node holds
     * a value that is not an Int. A fused map fold zips the two copies; walking the trie once for both
     * replaces two walks (`collfold` k36, 2026-12-21).
     */
    public long[][] columnsLongOrNull() {
        long[] ks = new long[size];
        long[] vs = new long[size];
        return collectColumns(root, ks, vs, new int[1]) ? new long[][] {ks, vs} : null;
    }

    private static boolean collectColumns(Node n, long[] ks, long[] vs, int[] at) {
        int k = n.keys.length;
        if (k != 0) {
            if (n.lvals == null) return false;
            System.arraycopy(n.keys, 0, ks, at[0], k);
            System.arraycopy(n.lvals, 0, vs, at[0], k);
            at[0] += k;
        }
        for (Node child : n.nodes) if (!collectColumns(child, ks, vs, at)) return false;
        return true;
    }

    private static void collectValues(Node n, Object[] out, int[] at) {
        for (int i = 0; i < n.keys.length; i++) out[at[0]++] = n.val(i);
        for (Node child : n.nodes) collectValues(child, out, at);
    }

    /**
     * The entries whose position in {@link #forEach} order is set in {@code keep}, as a
     * trie of the SAME SHAPE: each node drops its unkept entries in place, a child left
     * empty disappears and a child left with one inline entry moves up into its parent
     * (the canonical form {@link #delete} keeps). No key is hashed and nothing is
     * re-inserted.
     *
     * <p>WHY: `map::filter` re-inserted every kept entry through the {@link Builder} —
     * MEASURED 2026-12-19, `bench/cases/collfold` k43, 20 000 Int->Int entries keeping
     * half: about a third of the 32 000 ps an entry in `Builder.put` and `freeze`.
     */
    public MapStorage filterByMask(boolean[] keep) {
        int[] pos = {0};
        int[] kept = {0};
        Node r = filterNode(root, keep, pos, kept);
        if (kept[0] == size) return this;
        if (kept[0] == 0) return EmptyMapStorage.INSTANCE;
        return new LongTrieMapStorage(r, kept[0]);
    }

    private static Node filterNode(Node n, boolean[] keep, int[] pos, int[] kept) {
        int nk = n.keys.length;
        int base = pos[0];
        pos[0] += nk;
        int keepHere = 0;
        for (int i = 0; i < nk; i++) if (keep[base + i]) keepHere++;
        kept[0] += keepHere;
        Node[] filteredKids = new Node[n.nodes.length];
        boolean kidsSame = true;
        for (int c = 0; c < n.nodes.length; c++) {
            filteredKids[c] = filterNode(n.nodes[c], keep, pos, kept);
            if (filteredKids[c] != n.nodes[c]) kidsSame = false;
        }
        if (keepHere == nk && kidsSame) return n;

        // Rebuild this node slot by slot in bitmap order, so data and children stay sorted.
        // Int values stay primitive the whole way when this node and every child pulled up
        // into it hold them so: boxing each kept value and letting the constructor scan and
        // unbox it again cost as much as the re-insertion this replaced.
        int occupied = n.dataMap | n.nodeMap;
        int dataMap = 0, nodeMap = 0;
        int cap = nk + n.nodes.length;
        long[] keys = new long[cap];
        long[] lv = n.lvals != null || nk == 0 ? new long[cap] : null;
        Object[] ov = lv == null ? new Object[cap] : null;
        Node[] kids = new Node[n.nodes.length];
        int nd = 0, nn = 0;
        for (int bits = occupied; bits != 0; bits &= bits - 1) {
            int bit = bits & -bits;
            Node from; int at;
            if ((n.dataMap & bit) != 0) {
                int i = Integer.bitCount(n.dataMap & (bit - 1));
                if (!keep[base + i]) continue;
                from = n; at = i;
            } else {
                Node k = filteredKids[Integer.bitCount(n.nodeMap & (bit - 1))];
                if (k.dataMap == 0 && k.nodeMap == 0) continue;
                if (k.nodeMap != 0 || Integer.bitCount(k.dataMap) != 1) { nodeMap |= bit; kids[nn++] = k; continue; }
                from = k; at = 0;
            }
            dataMap |= bit;
            keys[nd] = from.keys[at];
            if (lv != null && from.lvals == null) {
                ov = new Object[cap];
                for (int j = 0; j < nd; j++) ov[j] = lv[j];
                lv = null;
            }
            if (lv != null) lv[nd] = from.lvals[at]; else ov[nd] = from.val(at);
            nd++;
        }
        if (nd == 0 && nn == 0) return EMPTY_ROOT;
        long[] k2 = nd == cap ? keys : java.util.Arrays.copyOf(keys, nd);
        Node[] n2 = nn == kids.length ? kids : java.util.Arrays.copyOf(kids, nn);
        if (lv != null && nd > 0) return new Node(dataMap, nodeMap, k2, nd == cap ? lv : java.util.Arrays.copyOf(lv, nd), n2);
        return new Node(dataMap, nodeMap, k2, ov == null ? NO_VALUES : java.util.Arrays.copyOf(ov, nd), n2);
    }

    private static void walk(Node n, java.util.function.BiConsumer<Object, Object> consumer) {
        for (int i = 0; i < n.keys.length; i++) {
            consumer.accept(Long.valueOf(n.keys[i]), n.val(i));
        }
        for (Node child : n.nodes) walk(child, consumer);
    }

    private static void walkLong(Node n, LongValueConsumer consumer) {
        for (int i = 0; i < n.keys.length; i++) consumer.accept(n.keys[i], n.val(i));
        for (Node child : n.nodes) walkLong(child, consumer);
    }

    /**
     * VALUES ONLY — the key array is never touched, so nothing is boxed.
     *
     * <p>{@link #forEach}'s walk boxes a key per entry via {@code Long.valueOf}
     * to satisfy the {@code BiConsumer}, and a value sum discards it. See
     * {@link MapStorage#sumLongValues()} for what that cost, and for the two
     * costs that went with it: the consumer call site here is shared by every
     * whole-map operation and so is megamorphic, and a lambda accumulator has
     * to live in a heap cell. This carries the accumulator in and out as a
     * {@code long}, which is what the sorted map's flat loop already did.
     */
    @Override
    public long sumLongValues() {
        return sumValues(root, 0L);
    }

    private static long sumValues(Node n, long acc) {
        if (n.lvals != null) {
            for (long v : n.lvals) acc = Math.addExact(acc, v);   // exact: overflow -> caller grows
        } else {
            for (Object v : n.values) acc = MapStorage.addNumeric(acc, v);
        }
        for (Node child : n.nodes) acc = sumValues(child, acc);
        return acc;
    }

    /**
     * The values as primitives, in {@link #keysLong()} order — or null if any node
     * holds a value that is not an Int. Lets a caller walk an Int-valued map with
     * no box at all.
     */
    public long[] valuesLongOrNull() {
        long[] out = new long[size];
        return collectValuesLong(root, out, new int[1]) ? out : null;
    }

    private static boolean collectValuesLong(Node n, long[] out, int[] at) {
        if (n.keys.length != 0) {
            if (n.lvals == null) return false;
            System.arraycopy(n.lvals, 0, out, at[0], n.lvals.length);
            at[0] += n.lvals.length;
        }
        for (Node child : n.nodes) if (!collectValuesLong(child, out, at)) return false;
        return true;
    }

    /** Promote to {@link TrieMapStorage} when a non-Long key arrives. */
    private MapStorage transitionToGeneric() {
        MapStorage out = new TrieMapStorage();
        Object[] ks = keys();
        Object[] vs = values();
        for (int i = 0; i < ks.length; i++) {
            out = out.put(ks[i], vs[i]);
        }
        return out;
    }

    // ──────────────────────────── bulk build ─────────────────────────

    /**
     * BUILDS A TRIE IN PLACE, for the paths that rebuild a whole map.
     *
     * <p>WHY. {@link #putLong} is persistent: it allocates a new {@code Node}
     * at every level of the path it touches, plus a fresh {@code keys}/
     * {@code values} pair at the level that gains the entry. That is exactly
     * right for an update — it is what structural sharing buys — and exactly
     * wrong for a rebuild, where the base is thrown away as soon as the next
     * entry is added, so every one of those nodes is garbage the moment it is
     * made. MEASURED: 1 000 persistent puts cost 76.3 ns an entry against a
     * {@code java.util.HashMap}'s 10.4 for the same keys, and the gap widens
     * with n (7.3x at 100, 7.6x at 1 000, 10.6x at 4 000).
     *
     * <p>HOW. A builder node indexes its 32 slots DIRECTLY instead of keeping
     * them compact, so adding an entry is two array stores and a bitmap OR
     * with nothing to shift and nothing to copy. {@link #build()} then walks
     * the result once and compacts each node into the immutable shape the
     * readers expect — exact-size arrays in bitmap order — so a node is
     * allocated once rather than once per entry that passes through it.
     *
     * <p>The slot arrays make a builder node wider than the node it becomes,
     * which is why this is for a REBUILD and not for {@code put}: the width is
     * transient and dies with the builder, and callers below
     * {@link SmallFlatMapStorage#MAX_SIZE} should not come here at all — at
     * that size the flat storage is both faster and the strategy the ladder
     * picks.
     *
     * <p>A builder is single-threaded and single-use.
     */
    public static final class Builder {

        /** A node under construction: slot-indexed, so no slot ever moves. */
        private static final class Mut {
            int dataMap;
            int nodeMap;
            final long[] keys = new long[1 << BITS];
            final Object[] values = new Object[1 << BITS];
            /** Allocated on the first child, because most nodes never get one. */
            Mut[] kids;
        }

        private final Mut root = new Mut();
        private int size;

        /**
         * Adds or replaces an entry. A key already present takes the new value,
         * so a caller need not know whether its keys are distinct.
         */
        public void put(long key, Object value) {
            long hash = TrieHash.mix64(key);
            Mut n = root;
            for (int shift = 0; ; shift += BITS) {
                int slot = (int) ((hash >>> shift) & MASK);
                int bit = 1 << slot;

                if ((n.nodeMap & bit) != 0) {
                    n = n.kids[slot];
                    continue;
                }

                if ((n.dataMap & bit) == 0) {
                    n.dataMap |= bit;
                    n.keys[slot] = key;
                    n.values[slot] = value;
                    size++;
                    return;
                }

                long had = n.keys[slot];
                if (had == key) {
                    n.values[slot] = value;
                    return;
                }

                // Two distinct keys want one slot: push the sitting entry one
                // level down and go round again for the new one. The next
                // iteration may find them still together and push again, which
                // the bijection bounds at 13 levels.
                if (shift + BITS >= 64) {
                    throw new IllegalStateException(
                        "two distinct long keys with an identical 64-bit mix — "
                            + "TrieHash.mix64() is not a bijection");
                }
                Mut kid = new Mut();
                int hs = (int) ((TrieHash.mix64(had) >>> (shift + BITS)) & MASK);
                kid.dataMap = 1 << hs;
                kid.keys[hs] = had;
                kid.values[hs] = n.values[slot];

                if (n.kids == null) {
                    n.kids = new Mut[1 << BITS];
                }
                n.dataMap ^= bit;
                n.nodeMap |= bit;
                n.kids[slot] = kid;
                n.keys[slot] = 0L;
                n.values[slot] = null;
                n = kid;
            }
        }

        /** The finished storage. The builder is spent afterwards. */
        public MapStorage build() {
            if (size == 0) {
                return new LongTrieMapStorage();
            }
            return new LongTrieMapStorage(freeze(root), size);
        }

        /** Compacts a slot-indexed node into bitmap order, once. */
        private static Node freeze(Mut m) {
            int nd = Integer.bitCount(m.dataMap);
            int nn = Integer.bitCount(m.nodeMap);
            long[] keys = nd == 0 ? NO_KEYS : new long[nd];
            Object[] values = nd == 0 ? NO_VALUES : new Object[nd];
            Node[] nodes = nn == 0 ? NO_NODES : new Node[nn];

            int j = 0;
            for (int dm = m.dataMap; dm != 0; dm &= dm - 1) {
                int slot = Integer.numberOfTrailingZeros(dm);
                keys[j] = m.keys[slot];
                values[j] = m.values[slot];
                j++;
            }
            int k = 0;
            for (int nm = m.nodeMap; nm != 0; nm &= nm - 1) {
                nodes[k++] = freeze(m.kids[Integer.numberOfTrailingZeros(nm)]);
            }
            return new Node(m.dataMap, m.nodeMap, keys, values, nodes);
        }
    }
}
