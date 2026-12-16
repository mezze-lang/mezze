# LEVERAGE: changes that make MANY ops faster, instead of one

**User, 2026-12-16: "per op seems such a time waste. maybe like optimising
datastructures would directly make all ops better or something — find such
strategies."** Correct, and the ledger already proves it. This page is the ranked
answer, and it is the planning page for optimisation work from here.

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

## S1 — GENERALISE THE FUSION SOURCE (biggest reach)

Fusion removes per-element boxing OUTRIGHT, because a fused chain compiles the
callback into one loop where escape analysis deletes the box. It is worth up to
**1503x** (`seq::map` + `size`). It reaches six container kinds, and the narrow end
is the SOURCE:

- `map` (53 ops) and `sorted_map` (38) **never fuse** — `return null`
- every **user-defined** structure never fuses, and there is no mechanism by which
  one could

`iter::cursor` / `cursor_next` ALREADY EXIST in the stdlib and are unused — they are
the pull view of a chain. Driving the source off that protocol makes every container
a fusable source in ONE change, user types included, instead of adding `RawMap`,
`RawDeque` one kind at a time. **~91 stdlib ops plus all user types, from one
change.** It also dissolves the `to_seq` cost class: `map::to_seq` has to materialise
a `{k, v}` per entry precisely BECAUSE a map chain cannot fuse.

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
