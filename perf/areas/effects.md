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

## Random draws, and what an operation's ARGUMENTS cost (2026-12-18)

`bench/cases/random_cost`, bounded regime, capped, 2e8, sums checked; Java's
`java.util.Random` draw inline is 2 334 ps.

| kernel | before | after | what moved it |
|---|---|---|---|
| control | 221 | 212–221 | — |
| `random_int` 1..1 (never draws: `min >= max`) | 8 973 | 6 048 | the dead three-long shape |
| `random_int` wide | 15 942 | 9 127 | + the generator |
| `random_float` | 7 865 | 3 696 | the generator |

Four changes, in the order found:

1. **The `(long, long, long) -> long` typed shape was DEAD.** Its lookup in
   `BytecodeCompiler` sat inside the `arity == 2` block, where a three-argument native
   never arrives, so `CallNativeLLLL`, its registry and its three registrations
   (`seeded_random_int`, `int_clamp`, `nat_clamp`) were never emitted and those natives
   took boxed `CallNativeScalar` behind a boundary. `ThreeLongNativeEmissionTest` pins
   the emitted instruction — a value test cannot see this.
2. **The draw natives are no longer boundaries** on their hit path. Alone this was NOT a
   win (narrow int 5 830 → 7 548): it only pays once the generator behind it inlines.
3. **`SeededRng` replaces `java.util.Random` on the seeded path.** In the timed passes,
   with loop and handler already one compiled unit, 43% of a float draw was
   `AtomicLong.compareAndSet` and ~47% the out-of-line `Random.nextDouble`/`next`.
   `SeededRng` transcribes the same LCG, so the STREAM IS IDENTICAL
   (`SeededRngStreamTest`, and kernel 5's checksum 1000286247752 equals a plain
   `java.util.Random` program's). It updates a plain field while
   `single-threaded-effects` holds and by compare-and-set after.
4. **The per-context state hangs off `MezzeContext.randomNativeState`** instead of a
   static "last context" pair behind a volatile and a `WeakReference`. Marginal
   (6 251 → 6 048). A probe that skipped the lookups entirely gave 5 211 and, for
   float, 3 604: the lookups are now 0.1–0.9 ns.

**What is left is not the draw.** The narrow `random_int` never draws and still costs
~6 ns. `bench/cases/effectsurface` gained kernels 20–22 to price it, 1e8, one install:

| operation | ps/iter |
|---|---|
| no arguments (k3) | 557 |
| 1 argument (k20) | **9 950** |
| 2 arguments (k21) | 2 500 |
| 2 arguments, handler carrying a value (k22) | 2 500 |

Every kernel before these performed `one: {}`, so an operation WITH arguments had never
been priced. **CLOSED the same day — see the next section.** The leads as first written: one argument — `TrampolineRootNode.normalizeArgs` calls the
boundaried `isSingleParamRawRecord` (a field lookup by NAME) on every call when the
callee has one parameter; two arguments — ~2 ns unexplained, to be profiled.

## An operation's arguments are free (2026-12-18)

`bench/cases/effectsurface`, 1e8, one install, bounded, capped, sums equal:

| operation | before | after |
|---|---|---|
| no arguments (k3) | 557 | 507–541 |
| 1 argument (k20) | **9 950** | **567** |
| 2 arguments (k21) | 2 500 | 597 |
| 2 arguments, handler carrying a value (k22) | 2 500 | 565 |

and `random_cost`, 2e8, which performs `random_int { min, max }`:

| kernel | this morning | after the generator | after this | Java |
|---|---|---|---|---|
| `random_int` 1..1 (never draws) | 8 973 | 6 048 | **2 354** | — |
| `random_int` wide | 15 942 | 9 127 | **4 463** | 2 334 |
| `random_float` (no arguments) | 7 865 | 3 696 | 3 664 | — |

Both causes were in `TrampolineRootNode`, the root every function WITH parameters is
entered through when it is called with a record — so this is not specific to effects;
effects are where every call takes that entry.

1. **One parameter: a boundary and a lookup by NAME on every call.** `normalizeArgs`
   asked `isSingleParamRawRecord` — "does this record name my parameter, or IS it my
   parameter?" — through a `@TruffleBoundary` each time. The answer depends only on the
   record's shape, so it is now remembered for two shapes (one per answer).
   9 950 → ~1 730.
2. **The argument record's storage was never scalar-replaced.** A profile of k21 put
   87% of the samples on ONE line — `longFields[loc.index]` in `MezzeRecord.getField`,
   reached from `unpackRecord` — and the run allocated 75 GB of `long[]`. The record
   object itself was virtualised; its long array was not, because the field's location
   was read off `rec.shape`, which the compiler could not see as a constant even after
   the `rec.getShape() == cachedShape` guard, and an array read at an unknown index
   forces the array to exist. `unpackRecord` now reads through the cached shape
   (`MezzeRecord.getFieldKnownShape`). 2 500 → ~597, and one argument → 567.

The wide random draw is 1.9x Java (was 6.8x this morning). `EffectOpArgumentsTest`
holds the VALUES — argument order across two written orders, mixed Int/Float/Str,
a carrying handler, one-parameter callees of both kinds; the harness is interpreter-only,
so the speed is held by the rows above, not by a test.

NOT CHECKED: `MezzeFunctionRootNode` has the same guard-then-`getField` shape (line ~556).

## Static handler resolution: a buried perform installs nothing (2026-12-18)

`perform H in E.op { … }` installs H, performs one operation, removes H — and library
code is full of it by design (every polyglot provider method buries
`perform Runtime in …`). The install is ~23 ns (`effectsurface` k5) and it also
invalidates the cached handler lookup, so the operation that follows takes the generic
path. `typechecker/.../compiler/StaticHandlers.kt` now compiles such a perform as DIRECT
calls to H's operation functions with no install, when ALL of these hold — each is there
because breaking it would change behaviour, not speed:

- one handler: a declared impl with no parameters, not scoped, operations never use `cont`;
- the perform fully discharges its body, eagerly, nothing captured, no thunk;
- the body is only that effect's operations, values, records, sequences, variants and
  field reads — a call, lambda, match or block keeps the install, because unseen code
  could perform the effect and find no handler;
- each operation's body is one native call over its own parameters;
- no operation argument's type holds a function or a type variable.

Measured on `polyglot_python` (one launcher, switch at the case's build): check verb
36 → 3 ns, attr read 169 → 93, method invoke 214 → 169.

Two things found on the way, both recorded because they cost a cycle each:
- the first A/B showed NO gain. A trace gave one reason for all 50 provider sites —
  "the handler's declaration is not visible to this compile": the precompiled stdlib's
  performers are not among those a compile is handed (they are already lowered).
  `StaticHandlers.declare` adds them for lookup.
- `TypedASTCompiler.kt` has a line bound (`EmitFileSizeRatchetTest`); the logic lives in
  its own file and the compiler asks it three questions.

The common user form `perform SystemTime in monotonic {}` was NOT covered at first —
`monotonic` is the stdlib's wrapper FUNCTION — and is now: see "Wrappers" below. The function-argument refusal has no test:
the stdlib has no parameterless, unscoped handler whose operation is a bare native
taking a callback.

### Calls to functions that perform nothing (2026-12-18)

The body rule gained one case: a call to a NAMED function (a declaration or a native,
not a function value) whose type has no effect row, or a closed and empty one, with
first-order argument types. Such a call cannot reach the handler — whatever it performs
it handles itself. An open row (`<...>`), any named effect, or a callee that is a value
still keeps the install; `perform SystemTime in monotonic {}` is still refused, and the
trace now says why: "the body calls monotonic, whose type is not known to perform
nothing (… <Time>)". This leans on the effect checker being right about the row.

## Native image: the blocklist question is answered (2026-12-18, evening)

`:cli:installNative` (`--parallelism=2`, 8 g heap, 10 G cgroup cap) was run twice.

1. FAILED after `[2/8] Performing analysis` with ONE blocklist violation —
   `ConcurrentHashMap.get` reachable through `PolyglotNatives.executeGeneric`, the
   general half of the `InlineForeignExecute` operation added on 2026-12-17. It had no
   `@TruffleBoundary`. The native build was broken from that commit until this run,
   with every JVM gate green in between.
2. With the boundary added: analysis clean, `[3/8]`–`[6/8] Compiling methods` complete,
   then `OutOfMemoryError: Java heap space` — the known envelope of an 8 g heap on this
   box at `[7/8]`, not a code failure.

WHAT THAT PROVES: none of the changes that removed or narrowed a boundary — the seeded
random natives, string concat and interpolation (both guarded by `TruffleOptions.AOT`),
the two new inline polyglot operations — makes a blocklisted method reachable for
runtime compilation. WHAT IT DOES NOT: no image was produced, so nothing was RUN
natively; `native-server-test` and any native timing are still owed and need a machine
that can give the build its heap.

### Wrappers: the form users write (2026-12-18)

The stdlib gives every operation a one-line wrapper (`pub let monotonic = {} ->
Time.monotonic {}`), and that is what a program calls. A call to a named function whose
WHOLE body is one operation of the elided handler's effect over its own parameters is
now compiled AS that operation. Narrow on purpose, because the call is replaced and not
merely allowed: the caller passes a record literal naming exactly the wrapper's
parameters, each with a plain value; the wrapper passes each parameter on at most once,
as a field of the operation's argument; no dictionaries, no ability instantiation.

`effectsurface` k23, `perform SystemTime in monotonic {}` once per iteration, A/B from
one launcher: **44 581 → 24 289 ps**. What is left is the clock read itself and the
`Duration` it returns.

One thing learned: a wrapper's parameter reference is a `Param` or a `Local` binding
depending on how the lambda was lowered; matching only `Param` recognised
`monotonic {}` (no parameters) and missed `sleep { d = d }`. They are matched by name
among the wrapper's own parameters.

## The install's unexplained half was `ThreadLocal` lookups — 2026-12-19

JFR on `effectsurface` k5 (a handler installed per iteration): `ThreadLocal.get` with
`ThreadLocalMap.getEntry` / `getEntryAfterMiss` was ~65% of the samples. Every push, pop,
handler lookup and assumption invalidation read `HandlerChainRegistry.STATE.get()` — 34 sites
— and each is a hash probe in the thread's map, which Truffle fills with thread-locals of its
own, so the probes miss. All reads now go through `state()`: a one-entry cache of the last
asking thread and its state (an immutable pair, so a thread can only ever get its own).
Install per iteration 22 790 -> 14 439 ps; abort per iteration 99 049 -> 87 305 as a side
effect. Op with one install and the control unchanged.

## The suspended-result check after a handled body is inline — 2026-12-22

JFR on `effectsurface` k5 (a handler installed per iteration, 12.5 ns): `state()` 28%,
`invalidateAssumptions` 28%, and `AutoForceIfSuspended` ~12% — a `@TruffleBoundary` around an
`instanceof MezzeSuspend` test on the result of EVERY handled body, a third out-of-line call per
install beside the push and the pop. The test is now outside the boundary; only a real suspension
calls `forceSuspended`. k5 12 484 / 12 460 -> **10 931 / 10 641**, `itereffect` k4 (install per
element) 12 663 -> 11 509; control and install-once (k1, k3) unchanged.

Probed and NOT the cost: skipping `HANDLER_CHAIN_STABLE.invalidate()` (`MEZZE_SKIP_CHAIN_ASSUMPTION=1`)
moves k5 only 12 546 -> 11 973. The `state()` / `invalidateAssumptions` share is most likely the
push and pop boundary entries themselves (samples land on the first inlined frame); a push without
its boundary measured 4.6x worse (2026-12-11), so those two stay.

## STM transactions — priced for the first time, then three fixes (2026-12-22)

`bench/cases/stmcore` (new): one `atomically` per iteration under LoomAsync. `atomically`, `read_all` and
`write_all` had no number. Before: a transaction reading ONE TVar **202-219 ns**, increment 236-245, `read_all` of
four 279-296, `write_all` of two 315-320 (control 0.5 ns). A JVM STM spends tens of ns on a one-read transaction.

| commit | what | one read | incr | read_all | write_all |
|---|---|---|---|---|---|
| 07eb70bad | five STM ThreadLocals -> one `StmState` (last-thread cache) | 219 -> 170 | 236 -> 208 | 279 -> 241 | 320 -> 277 |
| 5f5e37f6e | `pushScoped` / `popScoped` keep the effect's assumption when it resolves to the same handler (as `pushSimple`) — `OptimisticSTM` is re-installed per transaction | 175 -> 156 | 189 -> 186 | 256 -> 243 | 297 -> 275 |
| 004c51feb | `stmBeginTransaction` clears the slot instead of allocating — `__native_stm_atomic` installs its own transaction, so the scope hook's was discarded every call | 155 = 155 | 194 -> 178 | 250 -> 230 | 269 -> 243 |
| bbc5cb832 | the per-transaction bracket natives typed (Z): `stm_begin_transaction` / `stm_commit_transaction` (scope hooks) and `stm_check_and_clear_retry_flag` (stdlib `atomically`) — census: only `stm_atomic` (needs a call node) is still record-ABI | 142 -> 126 | 178 -> 157 | 216 = 213 | 240 ~ 250 (noise) |
| dbdcf7b0b | Transaction read/write sets: small parallel arrays (identity scan, id index past 8) instead of two `HashMap<Long, …>` + a `HashSet<Long>` per transaction; `ensureSet` was written and never read, so `ensure` is now exactly a read | 142 -> 110 | 168 -> 135 | 233 -> 180 | 254 -> 204 |
| (this) | a scoped handler's install paid by NAME: the finalize argument `{ scope }` was built with `fromFields` (a shape lookup keyed by a List of names, ~100 of 1 400 JFR samples) and push / pop found `initialize_scope` / `finalize_scope` by name in the ~13-field handler (~80); now a fixed shape + a (shape, index) memo. Plus one `stm()` per STM native (19 -> 5 a transaction). Applies to EVERY scoped handler | 110 -> 83 | 120 -> 95 | 173 -> 145 | 187 -> 154 |

**Where the remaining ~146 ns goes** (JFR, k2, 1 334 samples), spread thin: the Transaction's `HashMap`s (hash 90,
putVal 57, resize 38, get 29, iteration 42 — ~19%: boxed `Long` keys and a table allocated per transaction for
sets that hold one to four entries); handler push/pop + assumption checks (~15%); `CallNativeRecord` (85 — the
begin/commit/atomic/retry-flag natives were record-ABI; three are typed since, `stm_atomic` remains); `D8ScopeHooks.invokeFinalizeScope` (56). The HashMaps went next
(array sets, row above: 20-23% off every kernel; control 0.5 -> 0.8 ns in that run, a layout difference worth 0.3 ns
against 30-50 ns gained). What remains: handler push/pop + assumption checks, `stm_atomic` (record ABI, needs the
call node), `D8ScopeHooks.invokeFinalizeScope`. The scoped-handler row after it took the by-name costs (JFR 2026-12-23:
`HandlerChainRegistry.state()` in pushScoped 107, `invalidateAssumptions` 107, `TVar.readVersioned` 85, the
uncached IndirectCallNode calling each hook ~110 are what is left).

## Mutation: `for_range` is bimodal — the counted loop cannot OSR (2026-12-23)

bench/cases/mutloops k2, five processes, three timed passes each (ps/iter): `7835 5860 5678`, `5996 450 456`,
`7108 454 455`, `8337 7372 7731`, `8239 6058 7774`. The same binary runs `for_range` at 0.45 ns once its root is
compiled and at 6-8 ns before. `CompiledForRange` (MezzeBytecodeRootNode) is a plain Java `for` inside a node
operation, so a loop that STARTS before the root compiles runs to the end in the slow tier — no on-stack
replacement. One long `for_range` called once never gets fast. Not the loop condition: splitting it per step sign
measured flat (4 873 -> 5 539, not kept). Not the special case itself: switching it off (probe, not kept) gives
14.5 ns, 3x worse than its slow mode.

FIXED (same day): `CompiledForRange` now drives a Truffle `LoopNode` (state in a `ForRangeState` passed as the loop
frame's argument), so it OSRs. k2 five processes: `969 814 795`, `866 792 756`, `1486 787 820`, `1022 846 919`,
`885 792 770` — 0.76-0.85 ns in EVERY process. `while` was NOT the same shape: its LocalMut handler's native ran the
loop in Java and called `cond` and `body` through an `IndirectCallNode` (JFR: `profileArguments`/`doInvoke` on top),
so the callbacks were never inlined in ANY tier (steady 10.4 ns, not bimodal). It is now `CompiledWhile`, resolved at
the call site like `for_range` (KnownMutOps, `while@mutation.mz`) and a `LoopNode` with two inlined calls:
10.4 -> 1.3-1.4 ns, three processes. `for_range1` (tail call, reaches `while` inside the stdlib `for_range`) stopped
flipping to 7 ns: 0.78-0.82. A tail-recursive Mezze `while` (mutloops k7, kept as a comparand) is 4.3-4.6 ns.
Both ops skip the Mut handler, as `CompiledForRange` always did: Mut is hermetic and DebugLocalMut only logs.
