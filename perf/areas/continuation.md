<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Continuations

**Where it stands**: resuming is cheap, aborting is not, and the suspend path has
never been measured on its own.

## Landed

| | |
|---|---|
| `resume { val = X }` costs what X costs | **3.7x**, and it no longer allocates or calls |
| the trampoline's per-call parameter lookup (every continuation crosses it) | **8.73x** |

## Open

- **The abort unwind.** `abort/iter` is 78 884 ps NET OF THE INSTALL against a
  233 ps floor (`effectsurface:12`, n=1e6, 2026-12-14; it reads 101 045 raw). No
  longer diffuse — it decomposes:

  | component | ps | scales with |
  |---|---|---|
  | the throw itself | ~65 372 | **nothing — fixed per throw** |
  | crossing a frame | ~0 | **nothing: depth 12 and 13 are EQUAL at n=1e6** |
  | everything else | ~3 217 | — |

  The throw is already stackless, so that 65 372 is the fixed cost of raising an
  `AbstractTruffleException` through BDSL, not stack-trace capture.

  **AND MID-BLOCK COSTS ONLY 10% MORE THAN TAIL** (80 331 against 73 112 at
  n=2e5), which matters because all seven stdlib `cont.abort` uses are mid-block
  while the only kernel that existed was the tail shape.

  **THE SENTINEL DESIGN, PRICED AND NARROWED.** Returning a value instead of
  throwing was measured at 21x (68 589 -> 3 217) but is only equivalent where the
  perform body IS the op call. A general version must NOT propagate by throwing:
  `CheckSuspendedThrow` throws `SuspendedInBlockException` once per frame, which
  would pay that fixed ~65 372 PER FRAME instead of once. The only viable shape
  is a branch that RETURNS the sentinel at each site already flagged
  `maySuspend`, so it walks out through ordinary returns.
- **`MezzeSuspend` / Path E has no bench row at all.** The lazy-until-discharged
  path, `force`, and re-suspension are unmeasured. `UnwrapSuspendedInBlock`
  shows up in the abort profile at 67 samples, which is the only number anyone
  has for it.
- Fibre spawn and the handler-chain snapshot are measured under
  [loom-async-parallel](loom-async-parallel.md), not here.
