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

## Step 1 built: Int values unboxed, node by node (2026-12-18, late)

`LongTrieMapStorage.Node` holds `Object[] values` XOR `long[] lvals`. A node whose
values are all Ints is primitive; any other node is boxed; the choice is per node.
`get` boxes on the way out. Contained to the storage class, `MezzeMap.valuesLongOrNull`
and three natives (`values`, `values_seq`, `map_values`).

| `mapsurface` | boxed | unboxed | |
|---|---|---|---|
| get (hit), 100 000 keys | 27 440 ps | **22 748** | -17% — the feared regression did not happen: boxing a value is cheaper than chasing the stored box |
| insert | 148 956 | **130 779** | -12% |
| insert, chained | 369 682 | **286 235** | -23% |
| remove | 169 423 | 163 429 | |
| update | 235 295 | **173 181** | -26% |
| values (whole map, 20 000) | 139.1 µs | **104.4 µs** | -25% |
| merge, half overlap | 462.5 µs | 463.3 µs | |
| **map_values** | 213.5 µs | **251-264 µs** | **+18-24% WORSE** |
| **count** | 280.4 µs | **312 µs** | **+11% WORSE** |
| sum of values (`collfold` k7), 200 000 / 2 000 | 6 056 / 1 709 ps/elem | **4 677 / 1 055** | -23% / -38% |
| real fold (k36) | 22 197 | 20 950 | |
| values_seq then fold (k38) | 8 179 | 5 766 | |

**The two regressions are the same thing:** a value handed to a guest callback has to
be an object, and where the stored box used to be passed along, one is now allocated
per call. Every callback-driven whole-map walk pays it (`count`, `filter`, `any`,
`fold`, `map_values`); only two were measured before and after.

**What removes it — step 2:** run the callback from a compiled loop over the primitive
copies, where the value never becomes an object. Today that exists only for
set/sorted-set/deque folds. For the map it needs a two-array source (the zip stage is
the nearest thing) and a three-scalar folder call. The pair of copies is still 11.2 ns
an element (two trie walks plus two sequence wraps); a single walk filling both arrays
should halve that. The real fold is unchanged at ~21 ns an element until then.

## Step 2 built: a real map fold is a compiled loop (2026-12-18, night)

`map::fold { m, init, f = { acc, k, v } -> … }` becomes a fused chain over
`keys_seq { m }` zipped with `values_seq { m }`, the three-parameter folder called from
the loop with the accumulator, the element and the zip's second; the `{fst, snd}` record
is never built (`ChainCanonicalizer.tryMapFold`, emitter: a three-name `AccumulateCall`).

| `collfold` k36, ps/elem | native fold | compiled loop |
|---|---|---|
| 200 000 entries | 20 732 | **9 963** |
| 2 000 entries | 15 985 | **6 519** |
| 20 entries | 15 671 | **5 909** |

Java `HashMap` by entry: 2 195 — so 4.5x, from 9.5x. What is left at 200 000 is the two
copies (~9 000 for the pair: two trie walks, two sequence wraps); one walk filling both
arrays is the next thing. The same route would take `count` / `filter` / `map_values`
off the boxed-callback path that step 1 made slower.

A lesson kept in the test: the first version sat behind a guard that excludes maps, so
it never ran, and seven value tests passed against the native fold. `MapFoldFusionTest`
now asserts the fused route is taken.

## Step 3 built: `map::count` is a compiled loop too (2026-12-19)

Same chain as the fold — keys zipped with values — with the `{ k, v }` predicate as a
filter stage and a counting sink. The predicate is called with a two-field record (so it
may name its parameters in either order); one that captures has its closure built once
before the loop. `any` / `all` / `none` / `find` are left on the native walk: they can
exit early and a copy up front would not.

| | before | after |
|---|---|---|
| `mapsurface` count, 20 000 entries (capturing predicate) | 306 µs (280 before values were unboxed) | **110 µs** |
| the same, 20 entries | 247.5 ns | **123.8 ns** |
| the same, 200 000 entries | 3 769 µs | **2 707 µs** |
| `collfold` k40, capture-free, 200 000 / 2 000 / 20 | 18 301 / 11 952 / 11 584 ps/elem | **14 432 / 6 302 / 6 096** |

So the +11% that step 1 cost `count` is paid back 2.5x over. (`mapsurface` flags these
rows WARMUP-DOMINATED; the before row carried no such flag, so the comparison is not
perfectly like for like — the direction and size are not in doubt.)

**Still owed from step 1:** `map_values` (+18-24%) and `filter`, which build a map and so
need more than a counting sink.

## Step 4 built: one trie walk for both copies (2026-12-21)

The fused fold and count zip `keys_seq` with `values_seq`, two walks of the same trie. They now emit a PAIRED
pair (`keys_seq_paired` / `values_seq_paired`, compiler-emitted only): whichever runs first walks once
(`LongTrieMapStorage.columnsLongOrNull`, an arraycopy of each node's keys and unboxed values) and leaves the
other column for the second on its thread, keyed by the map's identity. A map without unboxed Int values just
copies as before. `collfold`, ps/elem, min of 3, checksums equal:

| | before | after |
|---|---|---|
| k36 fold, 200 000 entries | 7 350 | **5 875** (-20%) |
| k40 count, 200 000 entries | 10 163 | **8 365** (-18%) |
| k36 fold, 2 000 entries | 6 965 | 7 612 |
| k40 count, 2 000 entries | 6 905 | 7 135 |

The 2 000 rows are inside this kernel's own noise (two IDENTICAL builds measured 6 970 and 7 558 the same
hour); the 20-entry rows are noise at that size. Java `HashMap` by entry is 2 195, so a fused fold at 200 000
is now 2.7x it, from 4.5x on 2026-12-18. At 200 000 entries everything here now sits on the cost
of the two copies.

## `map_values`: priced, one route tried and REVERTED (2026-12-19)

| `collfold`, 20 000 entries, ps/elem | |
|---|---|
| `map::map_values` (k41) | 11 442 |
| the mapping half by hand — `seq::map` over `map::values_seq` (k42) | 2 590 |
| `values_seq` alone (k44) | 2 840 |
| `map::filter` (k43) | **30 428** — the slowest whole-map operation |

So a mapped copy plus one key-sharing rebuild should cost well under half of today's
`map_values`. **The route tried was a stdlib rewrite** — `map_values { m, f } =
with_values { m, vs = seq::map { xs = values_seq { m }, f = { x } -> f { val = x } } }`
with a new `__native_map_with_values` — **and it was slower**: k41 11 442 → 14 701,
`mapsurface` 236 → 362-410 µs, a 20-entry map 207 → 296 ns. The reason is structural:
the `seq::map` sits INSIDE the stdlib function, where `f` is a parameter and not a
lambda, so there is nothing to fuse; it ran as the native sequence map calling an
adapter calling `f`. Reverted in full (stdlib, native, storage method, test).

**What would work:** the same shape built in the CANONICALIZER at the call site, where
the mapper is a literal — a chain `values_seq → Map(f) → ToSeq` handed to a rebuild
native. Two things stand in the way: the fold/count sites return a `FusedChainIR`, not
an arbitrary node that could wrap one; and the chain's fallback (`original`) would have
to be a correct expression when the emitter declines — the native sequence map names its
callback's field `x`, `map_values`' is `val`. Both are solvable (a rebuild SINK:
`SinkIR.ToSeq` followed by the native inside the emitter, with `original` = the whole
`map_values` call). Not built.

Stdlib facts that cost three builds to learn: a `__native_*` must be called directly
from a typed wrapper; it has ONE type per module, fixed by its first typed use; `iter`
stages take pure callbacks only, `seq::map` carries effects. And a gate that prints
"tests 0", or thousands of `NoClassDefFoundError: PrecompiledStdlib`, is a stdlib that
did not compile — run `:cli:compileStdlib` after any stdlib edit before anything else.

## Step 4 built: `map_values` at the call site (2026-12-19)

`ChainCanonicalizer.mapValuesAsMappedCopy`: `map::map_values { m, f }` with a literal,
capture-free mapper becomes `__native_map_with_values { m, vs = <fused: values_seq m,
mapped by f, to a sequence> }`. The rebuild shares the keys and the trie's shape and
takes Int values as primitives.

| | original (boxed) | after unboxing | now |
|---|---|---|---|
| `mapsurface` map_values, 20 000 entries | 213.5 µs | 236-259 µs | **135-144 µs** |
| the same, 20 entries | — | 206 ns | **143 ns** |
| `collfold` k41, 20 000 / 20 / 200 000, ps/elem | — | 11 442 / 10 911 / 27 347 | **6 998 / 7 472 / 16 621** |

So step 1's regression on `map_values` is paid back, as `count`'s was. `filter` (30 ns an
element) is the one whole-map operation left on the boxed callback path.

**Three dead routes on the way**, each caught by the test that asserts the fused route
ran, and each answered by a build-time trace rather than a guess: a bare sequence map
(no sink — not a chain); the iter pipeline (peels to an opaque source owned by ITER,
which promotion refuses); finally the chain is CONSTRUCTED directly. Its fallback is the
original `map_values` call with the values read back out — never a sequence map, which
would hand the mapper a record field named `x`.

**A bug it exposed, older than this work:** the long pipeline's fallback for a sequence
that is not long-backed had no case for a materialising sink and returned its
accumulator — a Long where a sequence was promised. An emptied map's values are such a
sequence. Fixed in `FusedLongPipeline.doFallback`.

## `map::filter`, priced against Java — 2026-12-19

`collfold` k43, 20 000 Int->Int entries keeping half. Java filtering a `HashMap<Long,Long>`
into a new one: **11 700 ps an entry** (timed beside the trie in one JVM, capped).

| | ps/entry |
|---|---|
| `map::filter` before | 32 198 |
| `map::filter` with the shape-preserving trie filter | 29 166 (20 entries 21 955 -> 20 300; 200 000 ~44 000 -> ~42 900) |
| the trie filter ALONE (plain Java) | 12 178 |
| a plain trie walk with a test | 1 874 |

The rebuild — the part replaced — now costs what Java's whole operation costs, and was never
the big half: at 20 000 entries most trie nodes hold one or two entries, so keeping half
rebuilds nearly every node either way. **The gap to Java is the predicate call**, ~17 ns an
entry through Truffle's generic call path from the native's Java walk (JFR:
`profileArguments`, `doInvoke`), with the key and value boxed for it. That is the same
mechanism as parallel's map leaf (perf/areas/loom-async-parallel.md) and the next item.

**THE FUSED ROUTE WAS BUILT, MEASURED SLOWER, AND REVERTED (2026-12-19).** `map::filter`
rewritten at the call site into the kept KEYS from a compiled loop (`keys_seq` zipped with
`values_seq`, the `{k, v}` predicate inlined, a new "first half of the pair" sink), then one
walk turning those keys into a mask for `filterByMask`. The predicate call left the profile —
and the total went UP, 29 166 -> 35 900: the trie filter (~half), the loop collecting keys
into a growing list of BOXED keys (`ArrayList.grow`, ~20%: a fused to-seq whose element type
the emitter does not know builds an `ArrayList<Object>`), a second key copy for the mask, and
the two copies themselves each cost about what Java's whole filter costs. Best case after
trimming the growth and the extra copy was ~26 000. Two lessons kept: the fallback of such a
chain must not assume the original map's key order (a filtered trie walks in another order
— the first version silently dropped keys and was caught by the checksum); and the general
one — a materialising fused chain over Ints builds an `ArrayList<Object>` when the emitter cannot prove the element kind. **Priced the same day and NOT worth it on its own:** an adaptive builder (a `long[]` until the first non-Int) left `seq::filter` / `seq::map` over a materialised Int sequence unchanged (196 vs 188, 174 vs 164 ps/elem, `parallelops` k30/k31) — those chains already take a primitive route; the boxed builder was only on the reverted filter's path. Reverted.

**A mask sink, priced 2026-12-22 and NOT built.** The keys-list route failed on its boxed builder and
second copy; a fused loop writing a `boolean[]` in `keys_seq` order (the order `filterByMask` reads — both
walk a node's inline entries, then its children) avoids both. Estimate: trie rebuild 12.2 + column copy ~3
+ inlined predicate ~1 = ~16 ns against 29 today and Java's 11.7. It needs a new `SinkIR` and a new
`FusedSinkMode` (six emitter switches, ten exhaustive `when`s) and a native, for one operation whose floor is
the rebuild. Left for when a mask sink pays for several operations at once (`set::filter`, `sorted_*`).

## Quadratic builders — found by the sweep, fixed 2026-12-19

Two defects, both O(n^2), both invisible at the sizes anyone had tried:

- **A `List` argument walked by index.** `NativeDispatch.listToObjectArray` called
  `list.get(i)` per position on a cons list. `map::remove_all` cost 0.84 / 2.4 / 9.2 µs an
  entry at 1 000 / 4 000 / 16 000 keys; now 122 ns and flat. `map::from_keys` and
  `sorted_set::from_list` paid the same.
- **Sorted maps and sets built one insert at a time.** Both are flat sorted arrays, so an
  out-of-order insert copies the tail. `map::to_sorted_map` cost 5.8 µs an entry at 16 000
  (timed out at 20 000 in the sweep); now ~425 ns and flat. `seq::to_sorted_map` 302 -> 75 ns
  at 20 000. `MezzeSortedMap.fromUnsorted` / `MezzeSortedSet.fromUnsorted`: one stable sort,
  ties resolved exactly as the insert chain did (`FromUnsortedTest`).

What is left of `to_sorted_map`'s ~425 ns is the user comparator called ~14 times an entry
through the generic call path — the same per-call cost as the callback scans.

## Building a map — 2026-12-19

At the storage level, 20 000 Int keys: Java `HashMap.put` ~10 ns an entry, the trie
`Builder` ~37 ns, a chain of persistent `put`s ~100 ns. The sweep's build-heavy operations
(55-135 ns an entry) were a mix of the two Mezze paths. Every whole-map build now goes through
`MapNatives.buildMap` (the builder, or one in-place table under a key's own `Hash`/`Eq`):
`map::from_list` / `list::to_map` 110 959 -> 56 253. The rest of the class already used the
builder and is bound by it — **the builder at 3.7x `HashMap` is the next lever**; and
`reject_keys` (a persistent remove per key) and `merge_with` (a persistent put per entry of the
second map, by design) are their own items.

**The builder itself, priced 2026-12-19 and left alone.** The `Builder` is allocation bound
(~5 000 slot-indexed nodes of two 32-wide arrays each for 20 000 keys; 472 collections in a
300-build run). A build by PARTITIONING instead — a counting sort per level on the level's 5
hash bits, every node allocated once at its exact size, Int values straight into `long[]` —
was written, matched the builder entry for entry, and measured SLOWER: 48 ns an entry
against the builder's 42 (Java `HashMap` 9.6). Reverted. An immutable trie with exact-size
nodes costs ~4x a mutable hash table to build either way; the remaining map-build gap is that,
not a defect.

**Removing many keys** (2026-12-19): `reject_keys` / `remove_all` did a persistent remove per
key (~120 ns a key at 20 000). With at least one key in 16, an Int-keyed trie now marks its
survivors against a set of the keys and is filtered once in place: 123 741 -> 37 322 and
121 353 -> 47 147 ps a key (`mapops` k34/k36). Few keys keep the per-key removes.

## `sorted_map`, swept and fixed — 2026-12-19

`bench/cases/sorted_mapops` (35 operations, generated). Reads (`get`, `insert`, `remove`,
`floor_key`, …) are at the floor. Everything that BUILT a result was 80-460 ns an entry for
one reason: a sorted map is a flat sorted array whose comparator is a guest lambda called from
Java (~17 ns a call), and results were built by a binary-searched `putObject` per entry —
~14 comparator calls an entry, even where nothing needed comparing.

| ps/entry at 20 000 | before | after | how |
|---|---|---|---|
| `map_values` | 265 107 | 20 111 | keys unchanged: built with no comparison (`MezzeSortedMap.ofSorted`) |
| `equals` | 264 997 | 44 946 | both maps walked position by position (one compare an entry), lookups only if slots differ |
| `invert` | 236 290 | 50 014 | one sort (`fromUnsorted`) |
| `map_keys` | 284 111 | 66 909 | one sort |
| `from_list` | 312 042 | 75 190 | one sort (TimSort: ~1 compare an entry on sorted input) |
| `filter_keys` / `filter_values` | ~80 000-86 000 | ~24 000-31 000 | survivors are in order: `ofSorted` |

Left: `from_map` (~440 000) — its input is in HASH order, so a full n log n sort through the
guest comparator is unavoidable while the comparator is a guest call; and `to_map`. A native
natural-order path is not allowed on "the keys are Longs" alone, since a newtype over Int is
erased and may carry its own `Ord`. `SortedMapBulkTest` checks every changed operation against
a Kotlin `sortedMapOf`.

**Int keys compare natively — 2026-12-22.** The comparator every builder stores is the stdlib's
`{ a, b } -> if a < b then 0 - 1 else if b < a then 1 else 0`; specialised for Int its body is two inline
long comparisons. `NaturalIntOrder` recognises exactly that body (structurally — operator, slots, kinds;
never a name), the bytecode compiler registers the lambda's call target, and `ElementComparator.of`
compares such keys with `Long.compare` / the BigInteger compare. A newtype over Int with its own `Ord`
builds a different body and keeps the guest call (`NaturalIntOrderComparatorTest` has a reversed one).
`from_map` **449 345 -> 138 218** ps/entry, `insert` 8 983 -> 6 793, `partition` 36 215 -> 30 523,
`sorted_set::union` 7 733 -> 5 390; `from_set` flat (102-111 / 108-113 thousand, three runs each).
NOT reached: `get` / `contains_key` (~14 ns) binary-search in MEZZE (`find_index` over the `Ord`
dictionary), not through the Java comparator — the next item.
