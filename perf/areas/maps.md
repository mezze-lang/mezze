# Maps

Source of truth is `perf/coverage.tsv` (group `map` / `maps`); this page is the reading.

## Where it stands (2026-12-18, bounded regime, `bench/cases/collfold`, 200 000 Int→Int entries)

| ps/elem | Mezze | Java `HashMap<Long,Long>` |
|---|---|---|
| sum of values (`fold { init = 0, acc + v }`, rewritten to `sum_values`) | 5 107 | 2 195 (fold by entry through a lambda) |
| the same at 2 000 entries | 1 789 | — |
| a REAL fold (`init = 1`, so the callback runs) | **21 620** | 2 195 — **9.8x** |
| the same at 2 000 entries | 14 946 | — |
| map get (`allocsurface` k5) | 2 498 | 1 578 |

For scale, the set over the same keys: sum 2 311 (200 000) / 1 267 (2 000); a real fold
3 579 since it was promoted to a compiled loop over a copy.

## What the numbers say

1. **The values are boxed, and that is the sum's cost.** `sum_values` is already a
   callback-free recursive walk (`LongTrieMapStorage.sumValues`). It walks `Object[]
   values` per node and dereferences one `java.lang.Long` per entry. The set's walk over
   `long[] elems` is the same traversal without the dereference: 2 311 against 5 107 at
   200 000, 1 267 against 1 789 at 2 000 — the gap grows with size because each boxed
   value is its own cache line. With `long[]` values the sum would sit at the set's
   number, level with Java.
2. **The real fold is the native walk plus an indirect call with three boxed
   arguments** (`MapNatives.fold`): 21.6 ns an element. The set's had the same shape and
   cost 12.7 before it was promoted.
3. **Promotion by copying does not rescue it today, because the copies are slow:**
   `keys_seq` + `values_seq` alone cost 13.1 ns an element (6.6 at 2 000), `values_seq`
   then a fused fold 8.2. Writing the fold by hand over a zip of the two copies is 56 —
   the zip builds a record per element. The set's copy is 3.5 because it hands out raw
   longs from `long[]` nodes; the map's values have to be unboxed one dereference at a
   time, and its keys copy is not the primitive one.

## The change this points to (not built)

Unboxed values in the long-keyed trie. Sketch:

- `Node` gains `long[] lvals`; non-null means every value in THIS node is an Int and
  `values` is null. Per node, so a map with a few non-Int values degrades node by node
  rather than all at once. `SmallFlatMapStorage` / `LongKeyMapStorage` get the same
  treatment or transition into the trie.
- Typed walks fall out: `sumLongValues` over `lvals` (the set's number), and primitive
  `keysLong()` / `valuesLongOrNull()` copies at ~3.5 ns an element together-ish, which
  makes a promoted real fold worth doing (a compiled loop over two arrays calling the
  three-parameter folder — needs a two-array source in the emitter; the zip stage is
  the nearest existing thing).
- **The catch, and why this is not a one-file change:** `get` returns `Object`. With
  primitive storage every `get` would box on the way out unless the read path is typed
  end to end (a `getLong`-returning-primitive accessor reached from the map-get
  operation). 37 places in `LongTrieMapStorage` touch node values, 14 construct nodes,
  and 7 main files plus ~12 test files name the class. It also wants its own transition
  tests: Int → other value mid-life, removal, merge, equality and hash against an
  object-valued map with the same contents, identical iteration order.

Expected ceiling if built: sum 5 107 → ~2 300; real fold 21 620 → ~5 000-7 000; map put
stops allocating a `Long` per insert; map get unchanged or slightly better IF the read
is typed, worse if it boxes.
