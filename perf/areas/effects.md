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
