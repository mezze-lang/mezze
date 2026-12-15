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
  | the throw itself | ~65 372 | nothing — fixed per throw |
  | crossing a CALL frame | ~0 | nothing: kernels 12 and 13 are EQUAL at n=1e6 |
  | **crossing a HANDLER frame** | **~48 294** | **EVERY INSTALLED HANDLER** |
  | everything else | ~3 217 | — |

  **THE HANDLER ROW IS NEW (2026-12-15) AND IT CORRECTS WHAT THIS PAGE SAID.**
  "The unwind is fixed, not per-frame" was measured by adding CALL frames
  (kernel 13) and generalised to frames in general. Handler frames are a
  different thing. Kernel 18 puts seven pad handlers INSIDE the `Aborts`
  handler so the abort must pass all of them, and kernel 19 is its control —
  the same eight installs with an op that RESUMES, so the installs cancel:

  | kernel | handlers | op | ps/iter | net of installs |
  |---|---|---|---|---|
  | 5 | 1 | resume | 24 671 | — |
  | 19 | 8 | resume | 165 031 | **20 051 ps per extra install** |
  | 12 | 1 | **abort** | 101 827 | **77 156** |
  | 18 | 8 | **abort** | 580 248 | **415 217** |

  Without kernel 19 this would have charged seven handler installs to the abort.
  With it, the abort's own cost goes 77 156 → 415 217 for seven extra handlers:
  **~48 294 ps each.**

  The throw is already stackless, so that 65 372 is the fixed cost of raising an
  `AbstractTruffleException` through BDSL, not stack-trace capture.

  **AND MID-BLOCK COSTS ONLY 10% MORE THAN TAIL** (80 331 against 73 112 at
  n=2e5), which matters because all seven stdlib `cont.abort` uses are mid-block
  while the only kernel that existed was the tail shape.

  **THE SENTINEL DESIGN, RE-PRICED — and the handler row makes it far MORE
  attractive, not less.** Returning a value instead of throwing was measured at
  21x (68 589 -> 3 217), valid where the perform body IS the op call. The
  objection recorded here was that a general version propagating by throwing
  would pay the fixed ~65 372 PER FRAME rather than once. **That objection
  assumed the current implementation pays it ONCE. It does not: it pays ~48 294
  per HANDLER already.** So a per-handler propagation that costs a branch and a
  return — tens of ps — is not a regression to be avoided but the whole prize,
  and it compounds with depth: at eight handlers the abort is 415 217 ps.

  The shape is still a branch that RETURNS the sentinel at each site already
  flagged `maySuspend`, since returning beats throwing at any depth. What changed
  is the size of the win.

  **AND THE EMITTED CODE SAYS WHY, which is the argument this design was missing.**
  Every `perform X in BODY` compiles to:

  ```
  beginTryCatchOtherwise( ...pop the chain... )   <- NORMAL exit pops the chain
    try:   push handler; body
    catch: pop the chain; UnwrapAbortValue        <- "rethrows anything that
                                                      isn't an AbortPerformException"
  ```

  So an abort crossing N boundaries ENTERS N CATCH BRANCHES AND RE-THROWS N-1
  TIMES. That is the ~48 294 ps per handler, and it is the same order as the
  ~65 372 ps initial throw — each re-throw costs about what the first throw cost.

  The catch cannot simply be deleted: it pops the chain and runs `finalize_scope`,
  which `ScopeHookLifecycleTest` pins ("finalize_scope ALSO runs when the handler
  aborts"). **But the `otherwise` branch ALREADY pops the chain on normal exit.**
  So a sentinel returned outward takes the same pop path as an ordinary return and
  the boundary only adds a branch — "is this the sentinel I own?". The exception
  buys nothing but the unwinding, and the unwinding is the entire cost.

  `routeAbort` is not the cost either: it early-returns on
  `abort.owner != UNOWNED`, so only the first boundary does any routing work.

  **STAGED 2026-12-15 (`MEZZE_ABORT_SENTINEL=1`, default OFF).** `AbortSignal`
  exists, `cont.abort` returns it instead of throwing when the flag is set, and
  the env read is wired at context creation (volatile, not `static final`, so SVM
  cannot fold it at image build). With the flag OFF the full
  `:interpreter:test` suite is green — the exception path is untouched.

  With it ON, **18 of 33 contract tests fail, and that failure map IS the
  remaining work**:

  | class | failures | what it says is missing |
  |---|---|---|
  | `AbortNeverSurfacesAsAValueTest` | 6 | the value reaches user positions |
  | `AbortEndsItsOwnPerformTest` | 6 | ownership routing on the return path |
  | `InheritedHandlerAbortTest` | 4 | task and inherited-handler boundaries |
  | `ResumeFallThroughSemanticsTest` | 1 | a resume path disturbed |
  | `ScopeHookLifecycleTest` | 1 | `finalize_scope` on the return path |

  The leak tests earned their place immediately: one reports
  `expected: <aborted> but was: <xAbortSignal(owner=-1...)y>` — **the sentinel
  printed itself into a string interpolation**, which is the silent
  wrong-answer failure they were written to expose, now demonstrated rather than
  hypothesised. Ten others surface as `MezzeInternalError`, i.e. the sentinel
  reaching code that expects a real value.

  **BOUNDARY CONVERSION LANDED — 18 failures down to 13.** `UnwrapAbortSignal` is
  the normal-path twin of `UnwrapAbortValue`, emitted after
  `endTryCatchOtherwise` where the `otherwise` branch has already popped the
  chain — the same point the catch branch asks `ownsAbort`, so the ownership rule
  and its timing are identical. Owned: yield the value. Not owned: pass the
  signal through unchanged so it keeps travelling by ordinary return.
  `ResumeFallThroughSemanticsTest` and `ScopeHookLifecycleTest` now pass with the
  flag on, including `finalize_scope`.

  **THE REMAINING 13, NAMED — three causes, not one.** An earlier version of this
  entry said they all shared an expression position; that is true of seven of
  them and wrong about the rest.

  | # | cause | symptom |
  |---|---|---|
  | 7 | the sentinel reaches a CONSUMER | 6 `MezzeInternalError`, 1 visible leak: `expected: <aborted> but was: <xAbortSignal(...)y>` |
  | 3 | ownership resolves UNOWNED on the TASK path | `expected: <7> but was: <-1>` — and -1 is literally `AbortSignal.UNOWNED` |
  | 1 | a NON-ABORT exception path disturbed | `expected: <boom> but was: <1005>` |
  | 1 | abort in a loop of blocks | `expected: <21> but was: <321>` |

  The three `-1`s are the inherited-handler and task cases: the signal travels out
  through `SpawnSupport` / `MezzeSuspend`, which know only about the EXCEPTION, so
  nothing routes it and its owner field surfaces. That is not an expression
  problem and needs those boundaries taught about the signal.

  The `boom` case matters most despite being one test: my change should not touch
  a non-abort exception at all, so `UnwrapAbortSignal` is altering control flow
  for ordinary values somewhere — wrong rather than merely incomplete, and the
  first thing to chase.

  The seven CONSUMER failures are the trade proper: an abort in an EXPRESSION
  position:
  `((Count.count {} + 1) * 2)` must abort, so the `+` must not consume the
  sentinel. An exception propagates through every expression position for free;
  a sentinel needs a check at every value-CONSUMING site — binary operands, call
  arguments, record fields, interpolation parts.

  Note what the existing design does for SUSPENSION in the same spot: it does not
  propagate either. `MezzeSuspend` reaching a string interpolation throws
  `observedAsValue("string interpolation")`. Suspension is allowed to error
  there; abort is not, because aborting from inside an expression is ordinary
  Mezze.

  **STATEMENT-LEVEL PROPAGATION ALONE FIXES NOTHING — tried 2026-12-15 and
  reverted.** Storing a statement's value, branching on `IsAbortSignal` and
  RETURNING it left the count at 13, including the two cases it was written for.
  `beginReturn` returns from the CURRENT FUNCTION, and an abort travels out of
  however many nested calls separate it from the boundary that owns it — so
  returning merely hands the signal to the caller, which drops or consumes it in
  turn. The two `-1` tests show the same thing from the other side: their signal
  dies in `Stop.stop {} + 100`, an EXPRESSION inside a spawned task, which no
  statement check can reach.

  So the requirement is: a check after every statement, every expression operand,
  AND every call that can yield one. That is what an exception gives for free, and
  it is the honest size of this design.

  **WHAT KEEPS IT VIABLE** is that the checks are not needed everywhere, only
  where `canYieldSuspended` already says an effect op can appear — a static
  subset, and the same predicate the suspension checks use. So the cost lands on
  expressions that contain an effect op, not on all arithmetic. That is the
  thing to verify before finishing: measure a check-laden non-aborting program,
  because an exception pays only when it fires while a sentinel pays whenever the
  shape occurs.

  **THE CONTRACT THE CHANGE MUST HOLD** is now written down and green on the
  exception mechanism: 5 ownership tests, 4 inherited/task tests, 5 resume-payload
  tests, 3 scope-hook tests, 6 new "the value is never observable" tests
  (`AbortNeverSurfacesAsAValueTest`), and `effectsurface` k12's checksum for
  compiled code.
- **`MezzeSuspend` / Path E has no bench row at all.** The lazy-until-discharged
  path, `force`, and re-suspension are unmeasured. `UnwrapSuspendedInBlock`
  shows up in the abort profile at 67 samples, which is the only number anyone
  has for it.
- Fibre spawn and the handler-chain snapshot are measured under
  [loom-async-parallel](loom-async-parallel.md), not here.
