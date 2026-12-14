<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Effects

**Floor**: a counted loop is 233 ps/iter (`effectsurface:1`).

| row | ps/iter | |
|---|---|---|
| op with the handler installed once | 1 165 | 5x floor |
| op AFTER churn | 1 888 | 8x |
| install per iteration | **21 836** | 52x — was 54 044; **1.82x of it is assumption invalidation, measured** |
| install per iteration, parameterless performer | 20 213 | matches the other form |
| abort per iteration | **86 050** | 370x — OPEN |
| op at chain depth 1 / 8 / 16 | **1 425 / 1 341 / 1 395** | **depth is FREE — measured 2026-12-14** |

**HANDLER-CHAIN DEPTH COSTS NOTHING, which closes a standing worry.** Nothing past
depth 4 had ever been measured, and since `peekHandlerForEffect` walks the chain
from the innermost handler outward, an O(depth) cost was the obvious guess. With
`Ones` installed OUTERMOST and 7 or 15 pad handlers inside it, so every operation
must look past all of them, the three rows are identical at n=1e7. The memo and
the cached dispatch tier make nesting irrelevant.

**THOSE ROWS NEED A BIG n, and that is a measuring rule rather than a detail.** A
kernel that installs its handler ONCE PER PASS carries a fixed per-pass cost of
about 9.5 ms; at n=2e5 that is ~47 000 ps/op of pure artifact and the depth rows
came out BACKWARDS (depth 16 looking 6x faster than depth 1). At n=1e7 it is
~950 ps and the signal is clean. Install-per-iteration kernels (5, 6, 12, 13) do
not have it and are converged at 2e5.

## Landed

| | |
|---|---|
| `resume { val = X }` costs what X costs | **3.7x**, no allocation, no call |
| memoise the handler lookup | **2.53x** on every churned effect op |
| a quiet effect gets its free tier back | **3.32x** |
| drop a redundant `assumptions` clause | 2.6x after churn |
| a handler record is resolved once per SITE, not per install | **1.61x** |
| the assumption memo + a lock-free given-up return | 1.20x |
| the other early return in `invalidate()` goes lock-free too | **1.43x** |

Install is **2.73x** cumulative on this branch (54 044 -> 19 781 ps).

**THREAD DETECTION NOW RUNS ONCE PER THREAD, NOT ONCE PER PUSH — 5.5%.**
`invalidateAssumptions` called `noteEffectStateThread()` on every push AND every
pop, costing a `Thread.currentThread()` and an `AtomicReference.get()` twice per
`perform ... in ...`. `EffectState` is per-thread, so a `threadNoted` flag on it
makes re-noting the same thread a field read. Measured 23 407 against 24 756, min
of 4 each and all four lower (`MEZZE_NOTE_THREAD_ALWAYS=1` restores the old
call).

**THE INVALIDATION IS NOW ATTRIBUTED, and it is one branch.** Two VOLATILE probes
(`MEZZE_SKIP_CHAIN_ASSUMPTION`, `MEZZE_SKIP_EFFECT_ASSUMPTION`) written once at
context creation — volatile so ONE compiled shape serves every setting, which is
what makes the split trustworthy where an earlier `static final` attempt only
measured its own effect on inlining. JVM, k5, n=1e6, min of 3:

| probe | ps/iter | attributable |
|---|---|---|
| baseline | 22 751 | — |
| skip the CHAIN assumption | 24 131 | **~0 — it is free** |
| skip the EFFECT assumption | **14 770** | **7 981 — 36% of the install** |
| skip both | 14 750 | 8 001 |
| skip all, including thread | 13 614 | 9 137 |

**AND THE STRANGE PART, which is the honest state rather than a conclusion:** the
work inside that branch runs EIGHT TIMES in two million calls. A counter on
`invalidateLocked` (counted at runtime, reported from a shutdown hook — not
printed per call, which would destroy the measurement) reports 8 for a
1 000 000-iteration run that calls `invalidateAssumptions` twice an iteration. So
~4 ns a call is being spent on: one field compare against the memo, one field
read, a call into `invalidate()`, and two boolean reads that return. That is ~12
cycles for work that should be two or three, and no model I have accounts for it.

**NARROWED FURTHER, to "touching the object at all".** A third volatile probe
keeps the memo lookup and skips only the call (`MEZZE_SKIP_EFFECT_CALL=1`):

| | ps/iter | attributable |
|---|---|---|
| baseline | 24 432 | — |
| memo lookup done, `invalidate()` skipped | 16 144 | **the CALL = 8 288** |
| whole branch skipped | 14 702 | the lookup = 1 442 |

So it is the call, not the lookup. **Three explanations were then tested and all
three failed:**

- **the volatile reads** — mirroring `gaveUpFast`/`handedOutFast` into plain
  fields and reading those measured 24 052 against 22 775. No better, so acquire
  semantics are not the mechanism.
- **the call instruction** — hoisting the early-return condition into the caller
  so the common case makes NO call measured 24 405 against 24 077. No change,
  because it replaced one call on `ea` with another: ANY method call on that
  object costs the same ~4 ns.
- **what the method does** — it runs eight times in two million calls (counted at
  runtime, reported from a shutdown hook).

What is left is that reaching and calling through `ea` costs ~8 000 ps an
iteration and nothing about the code explains it. The next instrument is a
PROFILER (JFR or async-profiler on that frame), not a fifth flag; four have now
each cost a build and ruled out one thing.

**(Superseded note, kept deliberately) THE OTHER 7 100 ps WAS CALLED UNEXPLAINED
HERE.** It is the row above.
`MEZZE_SKIP_HANDLER_INVALIDATE=1` prices the whole of `invalidateAssumptions` at
8 468 ps, and this accounts for 1 350 of it. A hoisted "is anything cached
against these?" check was built and REVERTED: the count has to be global across
assumptions, and unrelated effects (Console, SystemTime, the harness's own
performs) keep something armed permanently, so the fast path never fires — it
measured 22 582 against a 21 879 baseline, i.e. nothing. The remaining cost is
inside two `invalidate()` calls whose own early return a census showed taken
1 000 000 times out of 1 000 000, which still does not add up and is the next
thing to measure here.

Two lessons live here rather than in the numbers: a sampling profile credited
`ConcurrentHashMap.get` 307 of 700 samples and removing it was worth 1.06x,
while the `synchronized` beside it was the real cost — **twice, in the same
direction**. And giving a hot stateless Bytecode-DSL operation one `@Cached`
field cost **3.8x**.

## Open

**The install's remaining 12 007 ps is NOT the assumption invalidation.** A
probe that makes `invalidateAssumptions` a no-op takes install from 21 836 to
12 007 — so a sound version of that fix is worth 1.82x and no more, and the
larger half is a `ThreadLocal` get, four array stores, two counters and a
`@TruffleBoundary` either side, which nobody has profiled. 28x the tier control
with no cause named.

**`abort/iter` at 86 050 ps is the largest single number left in the language**
and has no cliff in it: the profile spreads across the churned perform tier
re-resolving per call, `ThreadLocal.get`, and the unwind. The exception itself
is nowhere — it is already stackless (#57).
