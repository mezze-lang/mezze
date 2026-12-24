<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Fusion — the machinery

Per-operation status for `iter` is in
[datastructures/iter.md](../datastructures/iter.md); the abstraction itself is
[iter](iter.md). This page is the canonicalizer and the emitted loop.

**Floor**: a fused `iter::fold` over a range is **65 ps/element**.

## Landed

| | |
|---|---|
| `size` was not a chain sink | **1503x** on map, 36x on filter |
| a native arith body is an inline op | **460x** on any pipeline behind a HOF |
| monomorphise the local lambda nobody could reach | **314x** |
| enumerate fuses and its record disappears | **223x** |
| a pipeline chosen by an `if` now fuses | **214x** |
| `.map(f).fold(acc + x * k)` ran UNFUSED | **145.9x** |
| a map stage that is an EXPRESSION | **121.60x** |
| `iter::count` — a constant declared with no users | **76.98x** |
| an enumerate consumed by its own fold | **61x** |
| a fold over a chain is two folds, no new stage | **46.72x** |
| a provably dead spread is dropped | ~40x |
| a folder that reads a field of its element refused the WHOLE chain | **37.22x** |
| delete the callback instead of fusing the chain (bytes fold) | **37x** |
| a drop on a range is the range starting later | 658 -> 84 ps/elem |
| two operations are two maps, so FLP vectorises them | **5.58x** |
| the vector loops learn the extra map stages | 4.14x |
| a second and third `map` stage fuse | 1.33x, 1.52x |
| a fold whose folder DOES something keeps the fused loop | mandelbrot 2.50x |
| fusion no longer stops at a `let`, or at one inside a helper | |
| a dot-chained pipeline fuses; one split across a call fuses | |
| fusion was making set and deque SEVEN TIMES slower | guarded |

## Two rules this surface produced

- **A tier that is faster than ONE of the paths it sits between is a regression
  if it is reached before the other.** Preferring the expression tree over
  `MapInline` cost 3.3x by leaving the vectorised loop.
- **A hand-written ceiling probe can be a FLOOR.** The sound per-site handler
  cache beat its own probe, 1.61x against 1.47x, because the probe kept a
  boundary the real specialization removes.

## WHAT FUSION ACTUALLY REACHES — a closed list, not a protocol

Read out of `ChainCanonicalizer` and `TruffleIR` on 2026-12-14, because no page
said it and it is the first thing anyone should know here.

**Sources** are a closed set: `RangeSeq`, `RangeStepSeq`, `RawSeq`, `RawList`,
`RawBytes`, and `Opaque` — which means NOT FUSED. A chain's source is classified
from `CollectionKind`, itself a closed enum of `SEQ, ITER, LIST, SET,
SORTED_SET, DEQUE, MAP, SORTED_MAP, BYTES, OTHER`:

| kind | outcome |
|---|---|
| range / seq | fuses directly |
| **bytes** | source ONLY, and only under a `fold` sink — NOT a stage. `bytes::map`'s callback result and `bytes::from_seq`'s elements both go through `byteValue()`, so peeling either as an element stage DROPS THE TRUNCATION and computes a different answer: `bytes::map { f = { x } -> x * 2 }` over a byte of 200 is 144, not 400. Deliberately absent from both `isAnyElementCollection` and `ELEMENT_COLLECTION_PREFIXES` (verified 2026-12-15) |
| list | `RawList`, but ONLY when at least one stage is present, else `return null` |
| set / sorted_set / deque | `promoteOpaqueSource` — fuses by promotion (the move that once made set and deque **7x SLOWER**, now guarded) |
| **map / sorted_map** | **`return null` — never fuses** |
| **`OTHER`, i.e. every user-defined data structure** | **`return null` — and there is no mechanism by which one could** |

**THIS IS THE ROOT CAUSE OF THE `to_seq` ROWS, not a separate problem.**
`map::to_seq` costs ~15 565 ps an element and builds a `{k, v}` record per entry
BECAUSE a map chain cannot fuse: with no fused loop the pair has to be
materialised. `perf/areas/records.md` lists that record as its own open item; it
is downstream of this one.

**AND `iter` ALREADY HAS THE GENERAL MECHANISM IT IS NOT USING.** `cursor` and
`cursor_next` are the PULL view of a chain and are marked unmeasured in
[iter](iter.md). Fusion does not go through them — it pattern-matches on known
container kinds instead. Driving the source off the cursor protocol would make
every container a fusable source in ONE change, user-defined types included,
rather than adding `RawMap`, `RawDeque` and so on one kind at a time — which is
the same op-by-op trap as porting natives, just at container scale.

**Verified again 2026-12-15** against `NativeHofNames.isAnyElementCollection`
(`isSeq || isIter || isList || isSet || isSortedSet || isDeque`) and
`ELEMENT_COLLECTION_PREFIXES = [SEQ, ITER, LIST, SET, SORTED_SET, DEQUE]` — the
table above still holds exactly. `MAP`, `SORTED_MAP`, `BYTES` and `NEL` have name
constants but appear in NEITHER predicate, and there is no `BUFFER` constant at all.

Stages are `Map, Filter, Take, Drop, TakeWhile, DropWhile, Enumerate, Zip,
FlatMap`; sinks are rich (about twenty, including `Fold, Sum, Count, ToSeq,
First, Min, Max, All, Any, Find, ForEach, Partition, Scan, Reduce`). The narrow
end is the SOURCE, which is also the end a protocol would generalise.

## Open

- `zip` **11.6x** (754 ps/elem against the 65 ps floor; needs two cursors in one
  loop) and `flat_map` **7.6x** (494 ps/elem; needs a lambda minted, not nodes
  reshuffled). **THESE WERE 1 120x AND 637x AND THIS PAGE SAID SO UNTIL
  2026-12-14.** The ledger fixed both on 2026-11-13 — zip went 73 284 -> 23 691
  -> 25 525 -> 754 — and the Open section was never updated, so the two biggest
  "open" multiples in the whole `perf/` tree had already been harvested. Anyone
  planning from this page would have started on work that was done.
- **Bytes reaches exactly one fused shape.** The emitter's own comment says it
  "refuses any OTHER bytes shape". **The headline number for this was wrong twice
  over, and the real cause was not fusion at all.** The page said `bytes::map`
  costs 4 484 ps a byte; the ledger said 1 466; and the difference from
  `bytes::fold`'s 151 was A 64-BIT DIVIDE PER BYTE, not a missing fused loop.
  `BytesMapArithRewriter` turns `{ x } -> x / 2` into
  `__native_bytes_map_div { b, k }` with the literal as a `LongLitIR`, but the
  native took `k` as a runtime `long` and did `(src[i] & 0xFF) / k` — a variable
  divide — which `bytesurface` k9's own comment had already diagnosed and which
  k15 (the same map by MULTIPLYING) was written to isolate.

  **FIXED 2026-12-14: 1 501 446 -> 265 517 ps for 1 024 bytes, 5.66x**, and it now
  reads 265 517 against the multiplying map's 267 415 — IDENTICAL, which is the
  proof that the division was the whole gap. Both arms stable to 0.1%. What is
  left, 259 ps a byte against `fold`'s 151, is the output buffer `fold` never
  allocates.
- **`isEffectSafe` is a stub returning `true`** — see
  [iter-with-effects](iter-with-effects.md).
- `FUSED_EMITS` records nothing for an `iter` chain, and a typechecker lowering
  test lowers the stdlib FROM SOURCE where it fuses either way. Neither can tell
  a fused chain from a native one, so the only honest evidence is a real
  `mez build` A/B.

## Set folds: what the 12 ns per element is, and a fix that did NOT work (2026-12-18)

`setprobe`, 200 000 elements, re-measured and unchanged from 2026-12-12: `set::fold`
with a real callback 12 ns/elem, `set::count` 9.4, `set::any` 8.5, `sorted_set::fold`
10.4.

A JFR profile of the fold: `LongTrieSetStorage.walkAll` 45%, and
`OptimizedCallTarget.profileArguments` + `doInvoke` 40% under
`ScalarCall.call2 ← SetNatives.fold`. The native walk calls the Mezze callback as a
NON-INLINED Truffle call per element, and boxes the element and the accumulator each
time — 17 GB of `Long` and 432 collections in the profiled run. The set's own storage is
unboxed longs; the boxing is the call.

TRIED AND REJECTED: promoting the set to a sequence so the existing fused fold can run
with the callback inlined (`promoteOpaqueSource` refuses that with no stages). A/B
behind a compile-time switch, sums equal:

| | native fold | promoted |
|---|---|---|
| set, 200 000 elems | 2 461 µs | 3 416 µs — 1.39x worse |
| sorted_set, 200 000 | 2 086 µs | 3 648 µs — 1.75x worse |
| set, 2 000 elems | 22.7 µs | 17.7 µs — 1.28x better |
| sorted_set, 2 000 | 21.2 µs | 22.2 µs — no change |

The copy boxes every element into a new sequence; at 200 000 that costs more than the
inlined callback saves. The rule stays and the numbers are in its comment.

WHAT WOULD WORK, not built: a fusion SOURCE that walks the set in the compiled loop — an
iterative cursor over `LongTrieSetStorage` yielding unboxed longs — so the callback is
inlined and nothing is copied or boxed. That is a new source kind in the fusion IR plus
its emission, and the storage needs a non-recursive walk. NO JAVA COMPARAND exists for
set traversal yet; one is owed before a ratio is quoted.

## A fold with an `if` in its callback fuses — 9 400 → 2 715 ps/elem (2026-12-18)

EVERY sequence-fold row in the ledger before today folded `init = 0, acc + x`, which
`FoldToSumRewriter` turns into a sum: the callback never ran. `bench/cases/collfold`
gained kernels 9–12 to keep it in the loop, 200 000 elements, steady passes:

| fold | ps/elem |
|---|---|
| seq, `acc + x`, `init = 1` | 107 |
| seq, max — `if x > acc then x else acc` | **9 400** → **2 715** |
| list, `acc + x`, `init = 1` | 1 297 |
| set, `acc + x`, `init = 1` | 12 764 |

The fold-tree grammar took arithmetic over the two parameters and nothing else, so one
`if` — a max, a min, a clamp, a "count if" — refused the folder, a refused folder
declines the whole chain, and the fold ran natively with a call per element. The
grammar now admits `if <comparison of trees> then <tree> else <tree>`, at the root or
nested, in both `ChainCanonicalizer` and the emitter (`emitFoldTree`'s `IfIR` case).

OPEN, in the order they will be taken:
- ~~2 715 is not ~300~~ — DONE the same day, see the next section: the loop was
  reading every element boxed. Now 730.
- **`&&` in the condition does not fuse** — the body does not arrive with an inline AND
  node. `ConditionalFoldFusionTest` pins its ANSWER and says so.
- the list fold (1 297) and the set fold (12 764; see the section above — promotion is
  measured worse, it needs a cursor source);
- folds whose callback is a call, a `let` or a record accumulator: still refused here,
  though the emitter has a "keep the loop and call the folder" mode.

## A fused loop was reading Int elements BOXED — max fold 2 715 → 730 ps/elem (2026-12-18)

A profile of the fused max fold (`collfold` k10): 97% of the samples in the loop,
**27.9 GB of `Long` allocated in `MezzeSeq.get`**, 716 collections. The loop had fused;
its element read had not been specialised. `SeqAccessNode.accessSeq` returned
`seq.get(i)` as an Object, and for long storage that is `Long.valueOf` behind an
interface call the compiler does not see through.

`SeqAccessNode.accessLongSeq` (guard `seq.isLongStorage()`, returns `long`) is now the
first specialization. `SeqAccessNode` is the element read of every fused loop over a
sequence, so this is not specific to folds.

| `collfold`, 200 000 elems | before | after |
|---|---|---|
| seq, max | 2 715 | **730** |
| seq, `acc + x`, `init = 1` | 107 | 85 |
| seq, sum-rewritten | 226 | 205 |
| list, `acc + x`, `init = 1` | 1 297 | 1 235 |

The max over the day: 9 400 → 2 715 (the fold fuses) → 730 (its element is not boxed).
It is still ~8x the plain add, which is presumably vectorised where a data-dependent
select is not; no Java comparand exists yet to say what the floor is.

OWED: re-measure the other fused chains over Int sequences (map / filter / any / count),
which share this read.

## Folds against Java (2026-12-18)

`bench/java/Baseline` kernels 17–20: the same folds with the lambda passed in, 200 000
elements, ps per element.

| fold | Mezze | Java | ratio |
|---|---|---|---|
| seq / `long[]`, `acc + x` | 85 | 169 | **0.5x — Mezze ahead** |
| seq / `long[]`, max | 730 | 412 | 1.8x |
| list / `LinkedList<Long>`, `acc + x` | 1 235 | 4 797 | **0.26x — Mezze ahead** |
| set / `HashSet<Long>`, `acc + x` | 12 764 | 3 423 | **3.7x** |

So the set fold is the one real gap in this group; the max is 1.8x and the other two
are ahead. (Different structures on each side for list and set — a cons list against a
doubly linked list, a persistent trie against a hash table — so those two ratios are
partly a data-structure choice, as the map row's is.)

## The set fold is bounded by the trie WALK (2026-12-18, second promotion run)

The promotion experiment was re-run after fused loops stopped boxing Int elements,
because the first run charged the promoted side for that boxing:

| | native fold | promoted |
|---|---|---|
| set, 200 000 elems | 2 469 µs | 2 178 µs — 1.13x better |
| sorted_set, 200 000 | 2 083 µs | 2 519 µs — 1.21x worse |
| set, 2 000 elems | 23.4 µs | 14.6 µs — 1.60x better |
| sorted_set, 2 000 | 20.9 µs | 18.5 µs — 1.13x better |

Mixed, so the no-stage rule stays. But the first run's stated reason ("the copy boxes
every element") was WRONG: `to_seq` hands out raw longs. With the fused loop nearly free
(~0.1 ns/elem), the ~11 ns/elem of promoted time is the copy, and the copy is a walk of
the trie. **Set traversal is bounded by the walk, whichever side does it** — the native
fold's profile had already put 45% in `walkAll`.

So against Java's `HashSet` (3.4 ns/elem), the 12.8 ns/elem set fold is roughly: the
walk ~5–10, the non-inlined call and boxing the rest. A cursor source (walk inside the
compiled loop, callback inlined) would remove the call and the boxing but not the walk
— perhaps 2x, not 4x. The larger lever is the trie's memory layout, which is a
data-structure change and out of scope for a fusion fix. NOT BUILT; recorded so the
next reader does not repeat either experiment.

## A folder with a `let` fuses — 8 727 → 960 ps/elem (2026-12-18)

The third fold cliff of the day, and the last in this grammar: a folder that binds a
local. It is not a formula, so `isFoldLambdaEmittable` refused it (it required zero
locals), the chain was declined, and the fold ran natively. But the emitter does not
need a formula — its last resort keeps the fused loop and CALLS the folder
(`classifyFolderCall`), which the compiler inlines. A two-parameter folder with locals
is now accepted and the emitter chooses; `isEffectSafe` still gates the candidate.

| `collfold`, 200 000 elems | before | after |
|---|---|---|
| k14, `let` in the callback | 8 727 | **960** |
| k13, callback calls a small helper | 934 | 846 |

(k13 was already fast: the helper is inlined at lowering and what is left is a
conditional, which fuses since the earlier commit.)

`FolderWithLocalsFusionTest`, 7, pins VALUES — accepting more folders is where a wrong
one would come from: a `let`, two dependent `let`s, a local that must not leak between
iterations, a `let` beside a capture, after a stage, a record accumulator, and an
effectful folder with an order-sensitive accumulator.

So a real fold over a sequence today: add 85, max 730, with a `let` 960 — from 9 400 /
8 727 for the last two this morning. STILL OPEN in this family: `&&` in a condition, and
the same question for the OTHER callback sinks (for_each, any/all/find/count, map and
filter stages) which have not been measured with an `if` or a `let` in the callback.

## Stage and predicate lambdas with a `let` (2026-12-18)

The same cliff as the folder, one layer down: the EMITTER's classifiers for a mapper
(`classifyUnaryLiteralLambda`) and a predicate (`classifyUnaryPredicateLambda`) returned
null for any lambda with locals, before reaching their own catch-all shape that calls
the lambda from the fused loop. They now go straight to it (capture-free lambdas only).

| `collfold`, 200 000 Ints, ps/elem | plain | with a `let`, before | after |
|---|---|---|---|
| `seq::any` | 196 | 5 131 | **953** |
| map then sum | 146 | 12 082 | **1 069** |
| filter then sum | **10 276 — see below** | 10 348 | **1 117** |
| `seq::count` with an `if` | 140 | 936 | 936 (not this change) |
| map with an `if`, then sum | 146 | 901 | 901 (not this change) |

**The plain filter then sum at 10 276 ps/elem is DONE — see the next section:** it was
on the vector kernel, running an integer divide lane by lane.

Also open: the ~900 ps of a callback with an `if` or a `let` against ~150 plain — the
call shape. The conditional grammar could take the `if` cases to the inline form.

## The SIMD kernel was dividing lane by lane, and getting `% 2^k` wrong (2026-12-18)

`collfold` k21, `filter { x % 3 == 0 }` then `sum`, 200 000 Ints: 10 276 ps/elem. A
profile: `FlpSimdKernels.flpArray`, with 11 GB of `long[]` allocated inside
`Long512Vector.bOp` and 371 collections. There is no vector integer divide on x86, and
the general remainder is `a - (a / b) * b`; the Vector API runs that divide as per-lane
scalar code with a fresh array per vector. The kernel's own comment says "disastrous
for throughput" — and had a fast path only for a power-of-two divisor.

1. **Routing.** `FlpSimd.vectorisable` — no DIV anywhere, MOD only by a positive power
   of two, never with the element itself as divisor — is now part of both routing
   conditions (array and range). Anything else takes the scalar compiled loop.
   k21: **10 276 → 751**.
2. **A wrong answer, older than today.** The power-of-two path computed `x % 2^k` as
   `x & (2^k - 1)`, which is the remainder only for x >= 0; the language's `%` takes the
   dividend's sign (-3 % 2 is -1). So `x % 2 == 1` over negative elements matched lanes
   the scalar loop does not. A negative lane with a non-zero masked value now has the
   divisor subtracted. It costs the `% 2` rows a little: k17 140 → 211.

`SimdRemainderTest`, 8: each runs the fused chain and an explicit recursive loop over
the same range in ONE program and requires them to agree — negative and positive
ranges, divisors 2, 3, 4 and 8 — so it does not depend on what `%` is defined to do.
The vector path was present in the test JVM (the availability test did not skip).

## The scalar fused loop against Java (2026-12-18)

Java comparands added (`bench/java/Baseline.java` 21-24: the callback through a
functional interface, the walk over the same 200 000 longs). One regime both sides.

| ps/elem | Mezze | Java | |
|---|---|---|---|
| count `x % 2 == 0` | 186 | 520 | ahead (vector path) |
| filter `x % 3 == 0` then sum | 688 | 653 | level |
| fold max | 644 | 411 | 1.6x |
| map with an `if`, then sum | 685 | 328 | 2.1x |
| count with an `if` | 963 | 452 | 2.1x |

**Where it goes — measured by swapping the source.** The same fold over a range instead
of a sequence: max 457 against 644, conditional sum 675 against 926. So a sequence
element read is worth ~190-250 ps (about one cycle), and `x % 2 == 0` feeding a branch
~220 on top of a compare (675 against 457), where Java folds it to a mask.

**Done:** `SeqAccessNode.accessLongSeq` checks its bound as a long, which is the fused
loop's own `i < SeqSize(seq)` condition, instead of narrowing first. Seq max 726 → 644,
map-if 888 → 685, cond sum 965 → 926. (Narrowing first also accepted an index of 2^32.)

**Open:** the rest of the read (`MezzeSeq.getLong` → storage type test, the non-final
`data` field of `LongSeqStorage`, `data[offset + index]`), and how `%` is emitted in a
tree. The count-with-`if` predicate is still called per element.

*Priced 2026-12-22 and NOT the cost:* reading the storage directly (the guard already proved
long storage) instead of through `MezzeSeq.getLong`'s second type test — `collfold` k10 / k25 /
k18 / k23 / k2, two runs each, A/B within noise in both directions (k10 636/639, 633/638; the
range control k24 moved as much). The compiler already folds the second test. And the gap to
Java is smaller than "range vs seq" says: Java's 411 includes the load the range kernel never
does, so the read's real overhead is ~150 ps of the 233.

**Two mechanisms priced and NOT built (2026-12-18):**

- *"Inline the predicate instead of calling it."* The count with an `if` in its
  predicate (called per element, k18) against the same count written as an inline fold
  tree (k28): 752-875 against 919-951. The call is already inlined by the compiler; a
  predicate tree form would buy nothing. Withdrawn as a plan.
- *"`x % 2 == 0` should be a mask."* Range fold with a compare (k27) 528 against the
  same with `x % 2 == 0` (k26) 660: ~130 ps. Real but small, and it needs a new
  bytecode operation (there is no bitwise-and) plus a native build. Not now.

What is left of the 1.5-2x on conditional loops is the scalar loop itself (range max
441 against Java 411 is level; the sequence read adds ~190).

## Any folder fuses — over a source with no stages (2026-12-18)

`collfold` k29, `if x >= 3 && x <= 150000 then acc + 1 else acc`: **7 682 → 822**
ps/elem. `&&` is not lowered to an inline AND, so the body matched none of the shapes
the fusion pass accepted and the chain was declined. The pass now accepts any
two-parameter folder; the emitter calls it from the fused loop when it cannot write it
inline.

**Narrowed the same day, by a failing test.** `ForeignThreadParkTest`: `[1,2,3].map {
spawn }` then a fold that awaits went from ~60 ms to 187, because the map STAGE was
merged into the fold's loop — spawn one, await it, spawn the next. (Explicit spawns and
the same fold: 63-92 ms.) A folder that is CALLED may perform effects, so it now fuses
only when there are no stages (`isFoldLambdaInline`). That also closes the same exposure
in the folder-with-locals change made earlier the same day.

**Open:**
- a called folder after stages: needs a purity analysis of the folder or the stages, or
  at least letting lazy `iter` pipelines through, whose interleaving IS their meaning;
- PROBED, NOT A HAZARD: an eager `seq.map` with an effectful callback bound by a `let`
  is NOT delayed past a statement that follows it — a map reading the clock, then a
  clock read, then a formula fold or `sum`: every mapped time came first, three runs.
  A let is merged only when the fold is the very next thing, and a formula folder has
  no effects to reorder against.
- `&&` / `||` evaluate both sides everywhere today (asked of the user).

## A fold over a bare set, sorted set or deque — the "walk-bound" conclusion was wrong (2026-12-18, evening)

Earlier the same day this page recorded the set fold as bounded by the trie walk, on
the strength of an experiment in which promoting the set (copy to a sequence, then the
compiled loop) came out "mixed". **That experiment measured something else.** With the
no-stages rule lifted for every sink, the `to_seq` call the promotion synthesises was
itself picked up as a chain and promoted in turn — to_seq(to_seq(s)), emitted as a
materialising loop that boxes each element into an ArrayList (782 MB of `Long` in the
profile). What tipped it off: an explicit `seq::fold { xs = set::to_seq { s } }` ran at
4 031 ps/elem against 12 356 for `set::fold`, and the copy alone at 3 489.

Promotion is now applied for the FOLD sink only (`promotesBareFold`):

| `collfold`, real fold, ps/elem | native | promoted | |
|---|---|---|---|
| set, 200 000 | 12 680 | **3 579** | Java `HashSet` 3 423 |
| sorted set, 200 000 | 10 462 | **4 484** | |
| deque, 200 000 | 11 263 | **3 201** | |
| set max, 200 000 | 13 364 | **4 404** | |
| set / sorted set / deque, 2 000 | 12 288 / 8 115 / 9 199 | **3 319 / 4 273 / 1 825** | |

What is left IS the copy (~3.5 ns an element: one walk of the trie plus the array).
Open: the other sinks over these three with a real callback (`any`, `all`, `count`,
`find`, `reduce`) still use the native walk.

**`count` too (same evening).** A count always scans everything, so it takes the same
promotion: set 9 615 → **3 325** ps/elem, sorted set 8 140 → **3 874** (200 000); at
2 000 elements 8 478 → 2 014 and 4 016 → 3 819. `any` / `all` / `none` / `find` are
deliberately left on the native walk — they can stop at the first element (`set::all`
exiting at once: 14 µs over 200 000) and a copy up front would cost ~700 µs. A full
`any` scan over a set is therefore still 8 400 ps/elem; closing that needs a walk that
copies in chunks.

## A plain sum over a sequence was 4.4x slower than a fold (2026-12-18)

`seq::fold { init = 0, f = { acc, x } -> acc + x }` is rewritten to a sum, and a
no-stage sum over a raw sequence took `BuiltinSumLongSeq` — a SCALAR loop, written for
native images where there is no vector intrinsic. The same fold with `init = 1` cannot
be rewritten, takes the generic path, reaches the long pipeline and vectorises:
501 ps/elem against 113. The branch is now taken only in a native image.

| `collfold` k2, ps/elem | before | after |
|---|---|---|
| 200 000 elements | 501 | **132** |
| 100 elements | 277 | 241 |

**`seq::sum` over a range at ~670 ps/elem against 123 for a fold — NOT a slow sum
(2026-12-19).** Lazy ranges are off by default (`MEZZE_LAZY_RANGE=1`), so `seq::range` is an
8 MB array for a million elements and a sum over it streams that array from memory. The fold
it was compared with was fused with the RANGE through its `let` and computed its elements
without touching memory. The real comparand is a sum over a `long[]` that is not in cache.
What changed: `seq::sum` reads a slice in place instead of copying it first (`SeqSumTest`).
Found on the way: `seq::sum` wraps on overflow where `+` traps — known-bugs B-22, superseded 2026-12-21 by the growing Int (every sum is exact; the SIMD kernels run only when `FlpSimd.provablyExact`, and a range sum is closed form).

**`seq::ends_with` joins the zipped scan (2026-12-20).** The suffix is compared against
`drop(xs, size xs - size suffix)` — an O(1) view that the fused loop reads in place — zipped,
under an `all` sink, after the same size guard: 21 509 -> 1 412 ps an element at 20 000
(`seqops` k23). A built probe checks the route and six answers (tail, off by one, longer,
empty, itself, first-of-tail differs); `SeqPairScanTest` checks the values on the native path.

## A seq filter or map whose result is KEPT was never a chain (2026-12-22)

The walk finds a chain only by starting from a sink. `let lo = seq::filter { xs = rest, p = { x } -> x < pivot }`,
bound and recursed on, has none, so it ran the record-ABI native filter: a non-inlined indirect call of the
predicate per element behind a boundary. Found by a `MEZZE_LOG_SCALAR_NATIVE` census of the realistic cases —
`qsort_pure` made ~1M `rec:__native_seq_filter` calls. `bench/cases/filtercap`, ps/elem:

| kernel | before | after |
|---|---|---|
| k1 filter ending in `seq::size` (already a count) | 750 | 711 |
| k4 kept, predicate captures nothing | 6 558 | 1 084 |
| k5 kept, predicate captures (qsort's shape) | 9 815 | 807 |
| k7 kept `seq::map` | 6 394 | 741 |
| k6 the same spelled `iter::to_seq(iter::filter(iter::from_seq xs))` | 10 911 | 11 462 — then **836** (next section) |

`qsort_pure` 49.8 -> **17 ms** (best of 2-3). Capturing was never the cause (k4 ~ k5).

`ChainCanonicalizer.materializeBareStages`: a second pass after the walk, top-down, so a stage a sink already
absorbed is gone and what is left is exactly the stages nothing consumes; a SEQ filter/map (native, or the stdlib
wrapper whose body is that native) becomes `FusedChainIR(source, stages, ToSeq)` with the call as its fallback.
`MEZZE_NO_BARE_STAGE_FUSE=1` turns it off. `BareSeqStageFusionTest`.

Building the test for an effectful predicate found an older ORDERING bug in `ChainLetInliner` (fixed in the
commit before this one): it moved a single-use strict stage with an effectful callback past the use expression's
earlier effects. Its comment relied on `ChainCanonicalizer.isEffectSafe`, which is a stub returning true.

## `iter::from_seq` of an opaque seq is a seq source — when there is a stage (2026-12-22)

`peelSource` classified the inner of `from_seq` with `classifyTerminalSource`, which returns Opaque for anything
that is not a range or a seq native — a parameter, a local — and every ITER sink rejects an Opaque source. But
`from_seq` takes `['a]` and its native accepts only a MezzeSeq, so the source is a RawSeq whatever it is.
filtercap k6 (`iter::to_seq(iter::filter(iter::from_seq xs))`) **11 462 -> 836 ps/elem**, size unchanged.

ONLY WITH A STAGE, like the list and set promotions: without the guard, a bare `iter::count(iter::from_seq base)`
(iterops k14) went 285-357 -> 688-784 — the native counts faster than a fused generic walk with nothing to fuse.
With it, k14 is A's level again (356-446 / 318-438).

A MEASUREMENT NOTE: at iterops' default `reps=50` the first A/B showed k5 drop 7 662 -> 1 753, k22 take
6 302 -> 1 235 and k13/k16/k19 swings of 40-200% in BOTH directions — k19 does not even use `from_seq`. At
reps=500, three runs each, every one of them is flat. Those kernels build the iter OUTSIDE the timed function, so
this change cannot reach them. Do not read iterops at reps=50.


## Short-circuit predicate sinks off seq/list: 20-75x slower (measured 2026-12-23)

The generated op benches had never walked these: their predicate stopped `any`/`find` at element 0. With a
predicate that walks everything (n = 20 000, ps/elem, converged):

| sink | seq | list | nonemptylist | deque | sorted_set | set | iter | map |
|---|---|---|---|---|---|---|---|---|
| all | 182 | 1 414 | 3 959 | 9 233 | 8 441 | 7 672 | 7 336 | 12 569 |
| any | 183 | 1 398 | 3 972 | 4 416 | 4 197 | 7 543 | 7 119 | 13 791 |
| find | 180 | 1 207 | — | 8 944 | 8 317 | 8 273 | 7 193 | 12 505 |

seq and list are fused (RawSeq / RawList walk the storage in place). The others run the native, which calls the
predicate through an indirect call per element with the element boxed. They are deliberately NOT promoted
(`promoteOpaqueSource`): promotion is a `to_seq` copy, which would make a short-circuit exit O(n). `span` is the
same shape everywhere, fused nowhere: 15 081 seq, 18 089 deque, 19 152 list. FIXED the same day, GENERALLY rather than per storage (d2deb7275): `SourceIR.RawCursor`, a fused source
fed by a chunked cursor (CursorOpen / CursorHasNext / CursorNext). A boundary refill fills a 16..512-element
buffer from the collection's iterator — in bulk where the iterator implements `ChunkFill` (set tries, sorted
set, deque) — and the loop runs the inlined predicate over it; an early exit wastes at most one chunk. On for a
BARE predicate sink over set / sorted_set / deque. ps/elem after (same launcher, native -> cursor):

| sink | deque | sorted_set | set |
|---|---|---|---|
| any | 8 492 -> 1 358 | 8 386 -> 1 289 | 7 393 -> 5 223 |
| all | 4 387 -> 1 366 | 3 971 -> 1 349 | 7 280 -> 5 525 |
| none | 8 787 -> 1 403 | 4 027 -> 1 309 | 7 464 -> 5 002 |
| find | 4 746 -> 1 358 | 8 298 -> 1 241 | 7 971 -> 5 657 |
| find_index | 9 051 -> 1 494 | — | — |

LATER THE SAME DAY: the set of Ints hands the cursor raw longs (`LongChunkFill`) and `CursorNext` returns them
as primitives, so the element stays unboxed: set any/all/none/find 7.4-8.2 -> 2.6-2.9 ns. Staged chains over the
three collections take the cursor too instead of the `to_seq` copy (bench/cases/cursorstages, n = 200 000):
every early exit 3.3-5.1 ns/elem -> 0.14-0.16 (the copy was the whole cost), deque / sorted_set full walks
3.5 / 5.6 -> 2.3 / 2.2. ONE REGRESSION, kept knowingly: a set of Ints filter+any FULL walk 3.9 -> 7.0 — the copy
reached the vectorised long pipeline, the cursor feeds the generic loop.

WHY THAT ONE SHAPE IS SLOWER (measured 2026-12-24): BRANCH PREDICTION, not the cursor. A set yields its
elements in HASH order, so `val % 2 == 0` is a coin flip per element; deque and sorted_set yield 0, 1, 2, ...
and the same branch alternates predictably. cursorstages k8 is k1 with an always-true filter: 3 829 against
6 922 — ~3.1 ns of the 7 is mispredicts, and the remaining +1.1 over a bare scan matches the +0.9 a stage costs
on deque / sorted_set. The copy only looked faster because it reached the vectorised pipeline, which tests a
whole vector of lanes with a mask and has no per-element branch.
TRIED AND NOT KEPT: the cursor as a third source of FusedLongPipeline (beside an array and list cells), to give
staged chains that loop without the copy. Slower everywhere — bare deque any 1.36 -> 1.9-2.2, sorted_set
1.29 -> 1.8-2.9, set 2.7 -> 3.1-3.3 — and the set's staged walk only 7.0 -> 6.7: the pipeline's scalar loop is
one Java loop inside an operation, with the cursor's branches added, and the SIMD path needs an array.

WHERE THE CURSOR STANDS (2026-12-24, all pushed; ns/elem, n = 20 000 unless noted):
- set / sorted_set / deque / nonemptylist any-all-none-find: 1.2-2.9 (were 4-9); map any/all/none/find through a
  PAIR cursor: 3.7-4.0 (were 11.5-12.4); map with filter stages: 8.0 full walk, 0.19 early exit (were 50.3 / 33.9).
- staged chains over set / sorted_set / deque take the cursor instead of the `to_seq` copy: early exits 0.14-0.16
  (were 3.3-5.1); one inline filter under an inline sink is tested branch-free with the predicate, which closed
  the set's hash-order mispredicts (k1 6 807 -> 4 083, at its 3 846 control).
- `seq::span` = fused take_while + drop (14.0 -> 6.3); list::span a one-walk native (24.1 -> 17.3; the rewrite
  gave a list nothing); deque::span native (no Deque-building sink).
NOT DONE, deliberately: map chains with an entry-changing stage (`map_values` before a sink) would need a new
stage kind ("map the value, keep the key") through every IR pass, for a rare shape.
NOT TO DO: sorted_map has no any / all / none to fuse. ITER must not take the cursor: the cursor reads up to a
chunk AHEAD, which is invisible for a collection in memory but not for an iterator whose elements are computed —
an element that errors (or never ends) beyond the point where `any` stops would be computed anyway. A one-element
chunk would be safe and no better than the native.
