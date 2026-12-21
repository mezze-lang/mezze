# LEVERAGE: changes that make MANY ops faster, instead of one

**User, 2026-12-16: "per op seems such a time waste. maybe like optimising
datastructures would directly make all ops better or something — find such
strategies."** Correct, and the ledger already proves it. This page is the ranked
answer, and it is the planning page for optimisation work from here.

## WHY I KEPT DRIFTING TO PER-OP WORK — the instrument is op-shaped

**User, twice: "i see yiu are back to per op optmisation" and "why did you do in per
op stuff rather than first look at high level langauge features".** The cause is
mechanical, not inattention, and it is worth writing down because it will happen
again otherwise.

`perf/coverage.tsv` is the designated source of truth and the skill's first rule is
to pick the target from it. **419 rows, and 83% of them are individual ops:**

| | rows | share |
|---|---|---|
| data-structure / op groups (map 64, set 43, datetime 38, seq 35, bytes 30, …) | 348 | **83%** |
| language-feature groups (calls 34, effects 14, mutation 6, async 5, variant 4) | 63 | 15% |

"Take the largest measured gap from the ledger" therefore lands on an OP almost
every time. The ledger cannot rank what it does not contain, and it barely contains
features. **So plan from the table below, and use coverage.tsv to record, not to
choose.**

## THE LANGUAGE FEATURES, and what is actually known about each

| feature | state |
|---|---|
| function calls | measured — 3.0x Java against an honest comparand |
| recursion | measured and CLOSED — 4.4x, 67% of it the boxed-`Object[]` convention; **loop transform worth 7.9x, not built** |
| records: build / field read | measured — free, or at the floor |
| **records: spread / update** | **OPEN — ~2 746 ps net where the explicit spelling is 0** |
| variants | measured, closed |
| pattern matching | measured — at the floor |
| abilities / dispatch | measured — free over a plain call |
| effects / handlers | measured — handler-chain depth is free |
| continuations: `resume` | measured — free |
| continuations: `abort` | 30x — **PARKED by the user until everything else is done** |
| **continuations: `park` / yield** | **NO LEDGER ROW AT ALL** |
| async spawn + await | measured — 1.07x, parity |
| fusion | measured — 6 of 11 containers; **map/sorted_map 1.9x available, user types never** |
| iter WITH EFFECTS | measured 2026-12-21 (`itereffect`): a perform in a folder 533 ps (cheaper than a plain call) with a stable handler, 3 044 once the handler was installed per call — **CLOSED: re-installing the same handler no longer churns (533)**; strict `seq` stages keep their effect count |
| strings | measured — 1.6x Java |
| mutation (`Mut`) | 6 rows only |
| polyglot — JS | measured 2026-12-18 at steady state: read 130 ns / invoke 161 (14x / 7x host) — the inner context (single-threaded JS) cannot PE an argument-carrying message; whether that floor is final is with the user |
| polyglot — Python | measured 2026-12-18 (`polyglot_python`): attribute read 16 ns = the host; method invoke 32 against the host's 28 (`shared_context = true`) |
| polyglot — JVM | measured 2026-12-18 (`polyglot_jvm`): read 3 ns, invoke 29 once the loop compiles |
| comptime / macros | build-time, outside the runtime-speed scope |
| startup / module loading | outside scope by user direction |

**The feature-level gaps, in order: iter-with-effects (unmeasured + correctness),
polyglot (now measured, see perf/areas/polyglot.md), `park`/yield (no row), record
spread (open), map fusion (1.9x in hand).** None of these is an op.

## THE EVIDENCE THAT PER-OP IS THE WRONG UNIT

Four of the wins shipped on 2026-12-15 look like four op fixes. They are TWO causes:

| commit | op | gain | shared cause |
|---|---|---|---|
| `e1a1a8d41` | `set::to_seq` | 2.64x | `Long.valueOf` per element |
| `08eb4c97f` | `map::keys` | 1.60x | the same |
| `c0ba0db6b` | `map::to_seq` | 2.15x | per-call `ShapeCache` lookup |
| `6291190b5` | `seq::zip` **+ 21 other sites** | 3.49x | the same, SWEPT |

`6291190b5` is the shape of the whole argument: one fix, 21 call sites, 3.49x on the
measured one. Against that, the record->scalar ABI declaration sweep pays 1.17-2.37x
per op across ~150 ops, cannot be ranked (parameter count and argument shape have
both been tested and refuted), and needs a separate A/B per op to know if it paid.
**Same effort, an order of magnitude less reach.**

## S1 — MAP FUSION IS WORTH 1.9x, AND THE CURSOR PROTOCOL IS NOT THE WAY (measured 2026-12-16)

Scoped it before building, and two of my own assumptions died.

### The ceiling, measured with NO compiler change

`map.to_seq |> seq.filter |> seq.fold` already fuses today (seq source, one stage,
fold sink), so the ceiling is measurable by writing the pipeline both ways. A map of
1 000 entries, 400 passes, ns per ELEMENT, min of five:

| kernel | ns/elem | |
|---|---|---|
| **A** native `map::fold { map::filter }` — refused by the fuser | **90** | |
| **B** the seq spelling, fuses, pays `map::to_seq` every pass | **47** | **1.9x faster than A** |
| **D** the same, seq materialised ONCE outside the loop | **39** | |
| **C** `map::fold` alone, no stage (control) | **21** | |

**FIRST ASSUMPTION DEAD: the cursor protocol is not worth building.** `B - D = 8
ns/elem` is the whole cost of materialising `to_seq` per pass — 17% of B. A
cursor-driven source materialises nothing, so it buys that 8 and no more: **~1.2x on
top of a promotion that already gets 1.9x.** This page claimed the cursor protocol
was the highest-reach change available; it is a 1.2x refinement of a 1.9x fix, and
the 1.9x needs no protocol at all. `iter::cursor` stays unused.

**SECOND ASSUMPTION DEAD: the source is not the blocker.** `set`, `sorted_set` and
`deque` already "fuse" by SYNTHESISING a `to_seq` copy (`promoteOpaqueSource`), so a
map source is two more branches of the same shape. What actually stops map is the
CALLBACK ARITY:

| | callback |
|---|---|
| `set::filter` | `p: { val: 'a }` — one field |
| `set::fold` | `f: { acc, x }` — the seq shape |
| **`map::filter`** | **`p: { k, v }`** |
| **`map::fold`** | **`f: { acc, k, v }`** |

A fused loop passes ONE element per step. set and deque were easy because their
callbacks already take one; map's want two. `ChainHofClassifier` matches HOFs "by
(name, paramNames)" — purely structural — so a `[k, v]` callback never matches a
classifier expecting `[x]`, whatever the source does. **"map/sorted_map never fuse"
is really "map's callbacks have the wrong arity for a fused loop."**

### So the work is callback adaptation, and it is bounded

The fuser already carries record-valued elements — `enumerate` and `zip` yield
`{value, index}` and pair records that downstream stages consume as a single `x`.
What is missing is binding a `{k, v}` callback's two parameters from one element
record's fields, i.e. synthesising `k = x.k`, `v = x.v` into the callback body. The
machinery exists (`remapCalleeBody`, `lambdaLets`, and the paramName lookups at
lines 371/1016/1143).

**Reach, stated honestly** — not the 91 ops this page first claimed. Only map's
element-wise HOFs can fuse, and only in CHAINS with at least one stage (the
`hasStages` guard is there because "a copy with nothing to fuse is pure loss"):
`filter, map_values, filter_keys, filter_values, fold, count, any, all, none, find,
reduce, partition, flat_map, group_by_value, min_by, max_by` across map and
sorted_map — **~30-40 ops, at ~1.9x, from one change.**

## S2 — UNBOX THE HOF CALLBACK BOUNDARY (deepest, hardest)

Every unfused higher-order op walks its elements like this:

```java
for (int i = 0; i < seq.size(); i++) {
    args[closureLen] = seq.get(i);   // Object, so every long element BOXES
```

`seq.get(i)` returns `Object` and `args` is an `Object[]`, so the box is forced by
the callback ABI even where the storage holds `long[]` and `getLong(i)` exists.
**45 call sites share this loop** — `SeqNatives` 19, `IterNatives` 17, `ListNatives`
9. Same root as recursion's 67% (`CallTarget.call(Object[])`), so it is the hard
kind, but one fix reaches 45 op implementations.

Note the interaction with S1: fusion makes this moot wherever it applies, so S1
first, and S2 only for what cannot fuse.

## S3 — THE CACHED-SHAPE SWEEP IS ALREADY DONE (checked the same day it was listed)

**Listed here as "cheapest, proven, ready now — 29 sites remain", and that was wrong
within the hour.** 29 is the count of per-call `ShapeCache` lookups left in the
collections natives; it is NOT the count of sites where one costs anything. A
per-call shape lookup only matters when the op is CALLED PER ELEMENT. Classified by
reading all 29 rather than counting them:

| | sites | matters? |
|---|---|---|
| `return MezzeRecord.fromFields(...)` after a loop — `partition`, `unzip`, `split_at`, `span` | 28 | **no** — once per call |
| `prepareArgsIndex` → `{i: index}` built per element | 1 | yes, but see below |

The 28 are `partition`/`unzip`/`split_at`-shaped: they build ONE result record per
call however big the collection is, so the lookup is amortised to nothing. The one
per-element site is `prepareArgsIndex`, used by exactly ONE op — `seq::fill_with` —
which also pays an un-inlined `IndirectCallNode.call` per element that dominates the
shape lookup entirely.

**So `6291190b5` already harvested this.** The sweep took the per-element sites,
which is why it measured 3.49x, and what is left is cold by construction. **Do not
sweep the remaining 29** — and this is recorded so the next person does not count
them again and reach the same wrong conclusion.

The lesson is the one `group_by` already taught (`records.md`: "per-group, not
per-element") and I repeated it an hour after writing it down on this page: a count
of call sites is not a measure of cost. Classify by call frequency first.

## S4 — MAKE `ChainCanonicalizer` ABI-AGNOSTIC (cleanup-grade)

Unlocks declaring the 374 fusion-guarded natives in one go and removes the two-ABI
split. See function-calls.md — the prize is the cleanup, not speed (container ops
price at ~1.2x).

## WHAT THIS DEPRIORITISES

The per-op ABI declaration sweep (~100-150 remaining paying candidates) keeps its
measured 1.17-2.37x band, but it goes LAST among these: it is the only strategy
here whose cost scales linearly with the number of ops and whose yield cannot be
predicted for any of them.

**And `abort` (30x) stays parked until all of the above is done — user's decision,
twice. It is the largest single gap and it is NOT the next thing.**
