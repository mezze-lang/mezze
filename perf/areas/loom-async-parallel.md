<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Loom, async and parallel

**This surface is JDK-bound.** That is the finding, and it took a reference
measurement outside Mezze to establish.

Plain Java, same JDK (GraalVM CE 25.0.2), same machine, same shape — create a
virtual thread, run a trivial body, wait for its result:

| | ps/op |
|---|---|
| `Thread.ofVirtual().start()` + `join()` | 5 324 047 - 5 999 554 |
| `newVirtualThreadPerTaskExecutor().submit()` + `get()` | 3 694 968 - 4 866 857 |
| **Mezze `Async.spawn` + `await`** | ~~10 212 547 - 11 165 827~~ → **5 816 620** (2026-12-15) |

**RE-MEASURED 2026-12-15, AND TWO PAGES DISAGREED BY 12x.** This table said Mezze
was ~10.2M against Loom's ~5.3M, i.e. 2x slower. `bench/java/README.md` said
842 000 against 3 420 761 and called it "MEZZE WINS 4x". Neither had a ledger row.

Measured at the same n=2e3, min of 3 each: **Mezze 5 816 620 ps, Java virtual
thread 5 426 459 ps — 1.07x, parity.** The Loom side of this table was right (its
5 324 047 matches today's 5 426 459); the Mezze side was high and
`bench/java`'s was low by ~7x. Both now carry the retraction, and the ledger has
its first `spawn`/`await` rows.

Caveat kept deliberately: `asyncsurface` prints WARMUP-DOMINATED on these rows
("slowest warmup pass was 13x the minimum"), so they are soft to about 50%. They
are the same order, which is the claim — not a precise ratio.

**Loom itself is 5.3 us and Mezze is 1.9x it.** `asyncsurface` reports the same
row as "x3314172/100 floor" because its floor is a counted loop — a true ratio
that compares creating a thread to adding two numbers, and tells you nothing.

Where the remaining ~5 us goes, from reading the spawn path: Truffle thread
registration (a guest thread MUST be registered with the polyglot context, so it
cannot be a bare `Thread.ofVirtual()`), `snapshotHandlerChainEntries` copying the
chain per spawn, `lookupScopeVar`, and a `MezzePromise` plus semaphore.
Amortising the first would mean a pool of pre-registered Truffle threads — a
design change, not a patch.

## `std::effects::parallel`, measured — 2026-12-19

`bench/cases/parallelops` puts every combinator beside its sequential `seq` twin, over 1e6
Ints, ps per element, both sides capped at four processors; the Java peers are
`bench/java/Baseline` kernels 26-33 (parallel streams on the common pool).

| op | first reading | now | seq twin | Java parallel |
|---|---|---|---|---|
| sum | 135 | 121 | 660 | 148 |
| fold (`x*x%7`, `+`) | 8 737 | 883 | 1 341 | 294 |
| count | 10 044 | 1 411 | 1 287 | 263 |
| any (none match) | 9 161 | 527 | 131 | 99 |
| chunk_fold | 8 259 | 703 | — | — |
| filter | 27 978 | 10 737 | 1 524 | 670 |
| map + sum | 13 513 | 16 962 | 195 | 757 |
| reduce | ~15 600 | 7 209 | — | 122 |
| one join | 11.2 µs | 11.6 µs | — | 0.30 µs |

Three causes, found in this order:

1. **The JOIN COUNT.** The default backends passed `min_chunk = 1024`, so a combinator
   halved down to 1024-element leaves: ~1000 joins for a million elements, each a fresh
   virtual Truffle thread at ~11 µs — ~11 000 ps an element before any work. The default is
   now AUTO (`min_chunk = 0`): one leaf per core, never under 1024
   (`ParallelNatives.leafSize`), asked ONCE per call — a leaf recomputed from each half
   shrinks with it. An explicit `min_chunk` keeps its exact meaning (I/O scopes want many
   more leaves than cores).
2. **Each leaf COPIED its input.** A leaf is a slice; `FusedLongPipeline` took
   `LongSeqStorage.getArray()`, which materialises a lazy range and copies a view. Forked
   `any` was 1 332 against 249 for one leaf doing everything. Now a unit-step range slice
   goes to the range loop and an array view is read from its offset (`SliceWalkTest`).
   Ruled out first, by measurement: a context that has gone multi-threaded runs the same
   code no slower (kernels 25-27).
3. **`map`'s leaf boxed every result twice.** A callback the native cannot see into takes
   `SeqNatives.map`'s generic path, which built an `Object[]` and then scanned and copied
   it into a `long[]`. It now writes Int results unboxed: 32 588 -> 11 208 with forking off.

STILL OPEN, in order of size: `map`'s leaf at ~11 000 against 133 for a direct `seq::map`.
**The cause is measured (kernels 28-29): the callback is OPAQUE because it travels through a
RECURSIVE function.** `seq::map { xs, f }` inside an ordinary helper that receives `f` as a
parameter costs 213 — the helper is inlined at its call site, `f` becomes the literal lambda
and the map fuses. `map_at` recurses, so it is never inlined, `f` stays a value, and the
native calls it through Truffle's generic call path per element (JFR: `profileArguments`,
`doInvoke`, `OptimizedIndirectCallNode.call` — ~12 ns a call; the body does not show). A
guest-level loop is no answer (k28, 25 151: `seq::push` copies). The fix is a compiler pass:
specialise a recursive function on a literal callback argument that every self-call passes
on unchanged — cloning the join thunks that capture it too. The same opaque-callback-into-a-
native shape is the suspect for `map::filter` (30 428 ps/elem), so it is taken up with maps.
Then `filter`'s leaf (same path, boxed buffer); `reduce`; the join at
~11 µs against Java's 0.3 µs; OSThread joins 5x Loom's.

## Landed

Nothing, and deliberately: two thirds of the cost is the JDK's, and the iter
surface in the same session had 37x-122x cliffs of its own making.

## Open

- A reused-scheduler spawn (the executor variant is 30% cheaper than
  thread-per-task).
- ~~**`parallel` has no numbers of its own**~~ — measured 2026-12-19, see the section above.
  **PARTLY CLOSED 2026-12-15**: the scope and join rows now exist (min of 3,
  n=2e3), though `parallel` itself still has none.

  | row | ps/op | |
  |---|---|---|
  | `scoped, empty` | **456 990** | a scope with NO task in it |
  | `spawn + await` | 5 816 620 | |
  | `scoped + one task` | **5 994 338** | spawn+await plus ~178 000 |
  | `join of two tasks` | **8 172 822** | 1.4x one spawn+await, not 2x |

  So a scope costs almost nothing once a task is inside it, and two tasks joined
  cost well under twice one — both worth knowing before anyone optimises either.
  The empty scope at ~457 ns is the only standalone number here and is the one
  to look at: `BytecodeCompiler` mentions "scoped resources like Parallel's
  per-scope ForkJoinPool", so that figure may be pool setup.

  ALL FIVE ROWS ARE SOFT. `asyncsurface` prints WARMUP-DOMINATED or UNDER-WARMED
  on most passes (up to "36x the minimum"), so treat them as orders of magnitude,
  not ratios — which is itself the third open item on this page.
- Harness defects: with no row argument `asyncsurface` prints the header and NO
  rows; and row 1 at n=2000 does not finish in 400 s while n=800 takes under a
  second, though per-op cost FALLS with n (36.7 us at 100 to 10.2 at 400), so
  that is warmup amortising and the n=2000 behaviour is an anomaly.
