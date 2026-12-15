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

## Landed

Nothing, and deliberately: two thirds of the cost is the JDK's, and the iter
surface in the same session had 37x-122x cliffs of its own making.

## Open

- A reused-scheduler spawn (the executor variant is 30% cheaper than
  thread-per-task).
- **`parallel` has no numbers of its own** — no row separates it from `spawn`.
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
