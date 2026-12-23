<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Polyglot

**Measured 2026-11-12, and the headline is that a gap closed.** The bench did not
build until its `mezze-js` dependency was placed in `.deps/mezze/mezze_js-0.5.1/`
and `mez sync` fetched the two GraalJS maven coordinates.

## One crossing (`polyglot_interop`, 4M iterations, best of 5)

| row | 2026-09-22 | now |
|---|---|---|
| control (no guest) | 252 ns | **16 ns** |
| read (matched spelling) | 424 ns | **165 ns** |
| read (dot-chain) | 509 ns | **161 ns** |
| **chain − matched** | **+85 ns** | **−4 ns** |
| index | 544 ns | **173 ns** |
| invoke | 855 ns | **262 ns** |
| guest init (first eval) | | 8 ms |
| eval of the same source | | 11 us/iter |

**The dot-chain penalty is gone.** It is recorded elsewhere as "the polyglot
dot-chain costs 187 ns more than the matched spelling", and it was the
motivation for a numbered task series; the two spellings are now identical to
within noise. The second step of that chain is an ability method on `Result`,
and an ability call now costs what a direct call costs — so this is almost
certainly the dispatch and monomorphisation work on this branch, collected
rather than aimed.

A crossing itself is ~149 ns net of the control, and `invoke` ~246 ns.

## FINE CROSSING IS THE TRAP (`polyglot_array_read`, 2 000 reps)

| n | per-element | whole-array | |
|---|---|---|---|
| 1 000 FOREIGN | 77 us | 12 us | **6.4x** |
| 1 000 NUMERIC (`at`+`int`) | 142 us | `to_ints` bulk 22 us | **6.5x** |

Reading a guest array one element at a time costs ~6.5x reading it in bulk, at
both shapes and every size tested. The bulk entry points exist; the cost is
paid by anyone who does not know to use them.

`polyglot_seq_crossing` pushes a Mezze seq INTO the guest via source text:
9 us/crossing at n=100, **48 us/crossing at n=1 000** — roughly 48 ns an
element, which is what building JS source text costs.

## Open

- Nothing is optimised here yet; these are baselines. The 6.5x fine-vs-bulk
  ratio is the obvious target, and the honest fix may be a diagnostic that tells
  the user to cross in bulk rather than a faster per-element path.
- `polyglot_seq_crossing` goes "via source", which is the slowest possible
  route. Whether a direct value handoff exists and what it costs is unmeasured.
- Python (`mezze-python` is a sibling package) has no bench at all.
- Three polyglot cases need `.deps` wiring by hand to build, so none of them
  runs in any automated sweep.

## THE JVM HOST, MEASURED AT LAST (2026-12-16)

`polyglot/jvm.mz` has 18 ops and had **zero bench coverage** — the page said so in
its Open section and nobody had filled it. `bench/cases/polyglot_jvm` fills it, and
unlike the three JS cases it needs **no `.deps` wiring at all**: the surface is
stdlib and `EmbeddedExec` builds its Context with `allowAllAccess(true)`, so host
lookup works in a built app out of the box. It runs in an ordinary sweep.

Min of 3 processes, matched regime. The JS column is the Nov-12 build **re-run on
this machine today**, and it reproduces (control 16 vs 16, read 176 vs 165), so the
two guests are comparable on these shapes — with the caveat that the JS binary
carries the Nov-12 runtime and the JVM case today's.

| | JVM | JS | |
|---|---|---|---|
| control, bare fused loop | **0** | — | the self-tail-loop tier is free |
| control, string work | 16 | 16 | **the two cases agree** |
| member read (`get` + `int`) | **174** | 176 | **parity** |
| invoke (`method` + `int`) | **410** | 286 | **JVM 1.43x worse** |
| index / array element | 143 /elem | 189 | |
| class lookup (`Jvm.class`) | **493-1159** | — | 2.4x spread, the only unstable row |
| array FINE per element | 143 | 77 | |
| array BULK per element | **26** | 12 | |
| **fine ÷ bulk** | **5.5x** | **6.4x** | **the trap GENERALISES** |

**THE FINE-VS-BULK TRAP IS NOT A GRAALJS PROPERTY.** It was measured on JS at 6.5x
and recorded here as the obvious target. It is 5.5x on the JVM host too, which means
it belongs to the crossing protocol — `polyglot/core.mz` has a single generic `lift`
and the per-language code lives in provider packages, so one fix reaches every
guest. That makes it the leverage-shaped item on this surface, and the page's
existing suggestion stands: the honest fix may be a DIAGNOSTIC that tells the user
to cross in bulk, not a faster per-element path.

**INVOKE IS THE ONE REAL GAP BETWEEN GUESTS**: 410 against 286 for the same shape.
Member read is at parity, so it is not the crossing machinery in general — it is
`invoke_member` on a host object specifically.

### A warm-up trap this case walked into, recorded because it nearly became a finding

The first draft read **100 ns** for the string control where `polyglot_interop`
reads 16 for IDENTICAL code. I concluded its control was constant-folded, because it
passes a string LITERAL at the call site while mine passed a bound `s`. Measured
rather than assumed: literal 12-15 ns, bound 16-25 — **a ~5 ns difference, not 84.**
The 100 ns was the FIRST TIMED ROW reading 4-6x its steady state; putting another
row ahead of it moved it to 16-25.

So: on this harness the first timed row is not trustworthy, order matters, and a
control that disagrees with a sibling case is a WARM-UP question before it is a
folding question. All three control rows are kept in the case for that reason.

### Still zero

**Python has no bench.** `mezze-python` is wired into `PolyglotValidator`,
`MezzeToml` and `SyncCommand`, and the `.deps` tree for the JS cases is empty here,
so a Python case needs the provider package fetched before it can even be written.
That is the next gap on this surface.

## WHERE THE 10-20x GOES — four candidates, two dead, one tiny, one real (2026-12-16)

Profiled the built `polyglot_jvm` under JFR (375 execution samples) and then priced
each candidate rather than trusting the sample counts. **Three of the four are not
the answer, and the sample counts said otherwise for two of them.**

| candidate | samples | priced | verdict |
|---|---|---|---|
| uncached `InteropLibrary` (`LibraryFactory.getUncached`/`dispatch`) | 138 | — | **the real one** |
| host overload re-selection (`HostExecuteNode.selectOverload`/`findBestCandidate`/`doOverloadedUncached`) | 131 | — | **same root cause** |
| handler-chain push per crossing (`pushSimple`/`invalidateAssumptions`) | 79 | **4%** | **dead** |
| lazy-stub `canBypass=false` on the verb calls | — | **sub-1%** | real but negligible |

**HANDLER CHAIN: DEAD, and the profile oversold it.** Every verb is
`perform Runtime in Polyglot.<op>`, so a handler is installed per crossing, and
`HandlerChainRegistry` even documents installing one per iteration at ~21 000 ps.
There is a ready-made ceiling probe — `MEZZE_SKIP_HANDLER_INVALIDATE=1`, unsound by
design — so this cost nothing to bound. Min of 3 per arm: **read 180 -> 173 (4%),
invoke 406 -> 411 (nothing).** 79 samples bought 4%. Sample counts attribute to
frames that are frequent, not to frames that are slow.

**OVERLOAD SELECTION IS NOT A SEPARATE CAUSE.** `HostExecuteNode.doOverloadedUncached`
fires *because* `invokeMember` goes through an UNCACHED library; a cached one caches
the overload decision too. `Math.abs` has four overloads and we re-resolve them on
every call, which is why invoke (20.4x) is worse than get (12.1x) on the same receiver.

**THE LAZY-STUB LEAD, AND WHY IT IS NOT THE ANSWER.** The read loop's bytecode shows
the crossing as `c.CallDirect2 target(LazyStub[callee]) canBypass(Boolean false)` +
`c.CallDirectN` + six instructions of `Result` unwrapping. `canBypass` is a
COMPILE-TIME constant requiring the callee's root to be a `TrampolineRootNode`; a
callee still lazy at emit time bakes `false` forever, and `resolveScalarTarget`
short-circuits on `!canBypass` so runtime never looks again. That is the same bug
`lazy_stub_defeats_indirect_call_bypass` records — fixed there for the INDIRECT
gates via `peekForwardTargetNoClosures`, never for `CallDirect1/2/3`.
**But a real call is 180-400 ps, so two un-bypassed calls are under 1 ns of a 160 ns
gap.** Worth fixing on its own merits for all cross-module direct calls; it is not
this. (Fixing it also needs the `ScalarABIMarker` emission to move in step, since the
stub is treated as an AST callee — get that wrong and arguments silently shift.)

**SO THE FIX IS A CACHED `InteropLibrary` IN A NON-BOUNDARY NODE.** `PolyglotNatives`
has **36 `getUncached` call sites** and its own header already names the fix: "Hot
dispatch on Foreign values (member reads inside a tight loop) would want a cached
InteropLibrary specialization node; that's a follow-up optimisation." Every op is
also `@TruffleBoundary`, so partial evaluation stops at the crossing and the uncached
dispatch inside it is never folded.

The route is a BDSL `@Operation` with `@CachedLibrary("f.getDelegate()")`, emitted
for the polyglot natives — the same dedicated-node tier as the existing inline ops.
NOT `SpecializedCallIR`: that enum lists 50+ ops but is constructed only in a test
and never emitted by the compiler, so that tier is dead and must not be revived by
mistake.

## FIRST FIX: `read_member` THROUGH A CACHED `InteropLibrary` — 1.63x (2026-12-16)

`InlineForeignReadMember`, a BDSL operation doing the read with
`@CachedLibrary("f.getDelegate()")` instead of `InteropLibrary.getUncached` behind a
`@TruffleBoundary`. Emitted from `BytecodeCompiler` for
`__native_polyglot_read_member`.

| | before | after | |
|---|---|---|---|
| member read (`get` + `int`) | 205 | **126** | **1.63x** |
| invoke (`method` + `int`) | 539 | 516 | unchanged, as predicted |

One harness, one kernel per process, min of 3. Gate: 8 063 tests, 0 failures, with
all 8 polyglot/JVM suites running. Read is now **8.7x** Java's 14.4 ns, down from
14.2x; **one of 36 `getUncached` sites**.

Invoke staying put is the control: `invoke_member` still goes through
`getUncached`, so a move there would have meant the model was wrong.

**THE GUARDS ARE SEMANTICS.** An errored foreign short-circuits every value verb, and
a foreign carrying an inner-context id must be messaged with that context ENTERED —
`inInnerContext` brackets it and re-tags the result. Only a main-context, non-errored
foreign takes the fast specialization; everything else, including a non-`MezzeForeign`
receiver that `asForeign` would auto-wrap, falls through to a slow path that REBUILDS
THE RECORD and goes through `inInnerContext` + `readMember`, which is exactly what
`putPolyglotValueOp` registers. Fidelity over speed on a path reached only when the
fast one does not apply.

### Three artifacts on the way here, each of which looked like a result

1. **THE FIRST BUILD WAS DEAD CODE.** `core.mz` declares `read_member: { on, name }`
   but its impl forwards `__native_polyglot_read_member { val = on, name = name }`,
   and `asForeign` reads `val`. The emit gate matched `"on"`, so the arm never fired —
   while compiling, running and measuring clean. Confirmed by `MEZZE_DUMP_BC` showing
   **zero** `c.InlineForeignReadMember` before measuring anything. Gating on field
   NAMES rather than position is what made this a silent no-op instead of a
   miscompile that read the member name as the receiver.
2. **THE CASE VIOLATED `ab.sh` RULE 1** — all six rows timed in one JVM. After the
   change the LATER invoke row read 450-503 against 406-460 before, on code the change
   does not touch. Rows interfere in both directions: isolated, every row reads HIGHER
   (read 126 vs 116, invoke 516 vs 450, fine 205 vs 171), because earlier rows had
   been warming the later ones. Fixed with a kernel selector — `./polyglot_jvm <sel>`.
3. **SO THE 406 INVOKE "REGRESSION" WAS THE HARNESS**, and the 180 read baseline was
   too. Settling it took rebuilding the runtime at HEAD against the NEW case, i.e. two
   extra builds to get four numbers on one harness. The shared harness had said the
   win was 1.55x and that invoke regressed 11%; both were wrong, and the real win is
   larger than the one it reported.

## SECOND FIX: `invoke_member` CACHED TOO — ~1.4x, and a prediction that failed (2026-12-16)

`InlineForeignInvokeMember`, the same shape as the read operation. Fields `val`,
`name`, `args`, matched by NAME. It carries one extra piece of semantics: an errored
foreign among the ARGUMENTS short-circuits the call, so `firstErroredOf` runs before
the invoke exactly as `invokeMember` does with `firstErroredArg` — missing that would
have been a behaviour change no timing would show.

| | before | after | Java protocol | still off by |
|---|---|---|---|---|
| member read (control, untouched) | 122 | 122 | 14.4 | 8.5x |
| **invoke** | 539 | **382** | 20.1 | **19x** |

Gate: 8 063 tests, 0 failures. Two of 36 `getUncached` sites now cached.

**THE PREDICTION FAILED, and it is the third of its kind this session.** Invoke was
expected to gain MORE than the read's 1.63x: it sat at 26x the host protocol where
read was 12x, and the extra was attributed to host overload re-selection on the
strength of 131 of 375 profile samples
(`selectOverload`/`findBestCandidate`/`doOverloadedUncached`). It gained LESS in ratio
(~1.4x). Together with the handler chain (79 samples → 4%) and the overload lead
here, the rule is now established three times over: **a sample count finds
candidates, it does not size them.** Each candidate has to be priced on its own.

**AND REP COUNT NEARLY PRODUCED A FOURTH WRONG NUMBER.** On the same build, min of 4
reads **483** and min of 7 reads **382**. The kernel spans 382-700. Under ~7 reps it
looks settled and is not; "invoke only improved 7%" was the reading that nearly went
out.

**WHAT STILL DOMINATES INVOKE** is therefore not the library and not the overloads.
At 19x against read's 8.5x on the same receiver, the obvious remaining suspect is
per-call argument marshalling: `argArrayOf` does `seq.toArray()` and then a SECOND
`Object[]` copy to unwrap the foreigns — two allocations and two copies per invoke
that the host baseline never pays. Unpriced, and the next thing to measure rather
than fix.

## THE WRAPPER IS THE GAP, NOT THE MESSAGE (2026-12-16) — and it explains four failed predictions

After three cached operations the read row was still 8.3x the host protocol, so the
remaining cost was priced instead of guessed at. `ok {}` is the probe: it is
`perform Runtime in Polyglot.check { on = it }`, and `checkOk` does a field read, an
`isErrored()` test and `MezzeVariant.ok(empty)` — **no interop message whatever**. So
it measures the per-crossing machinery alone.

| row | ns | what it contains |
|---|---|---|
| **`ok {}` — WRAPPER, zero interop** | **89** | verb hops, `perform Runtime in`, args record, boundary dispatch, `Result` alloc + unwrap |
| read — `get {}.int {}`, TWO crossings | 124 | the above twice, plus two CACHED interop messages |
| Java, host protocol, one `getMember` | 14.4 | |

**A CACHED CROSSING IS ~62 ns AND THE MESSAGE INSIDE IT IS ~15-17** — i.e. the
message is at roughly HOST PARITY (14.4). What is left is ours: the wrapper.

Caveat kept deliberately: `check` is NOT one of the three cached natives, so its 89 ns
still carries the `@TruffleBoundary` + `NativeDispatch` hop a cached crossing skips.
Differencing the two puts that hop at ~27 ns and leaves **~45 ns of Mezze-side
wrapper per crossing**.

**THIS IS WHY FOUR PREDICTIONS FAILED.** Every one aimed at the interop message — the
handler chain (79 samples → 4%), host overload re-selection (131 samples → less than
the read's gain), `as_int` (half the row → noise). The message was never the cost; it
is now ~28% of the read row. The one prediction that held, `read_member`, is the one
where the mechanism had been measured in isolation first.

**SO MORE CACHED OPS ARE NOT THE WORK.** 33 `getUncached` sites remain and caching
them buys ~15 ns each at most. The work is the wrapper, and the bytecode already
names its parts: two `CallDirect` hops through `LazyStub` with `canBypass(false)`,
the `perform Runtime in` install, a `MakeRecord` per call, and six instructions of
`ReadVariantTag`/`PrimEquals`/`ReadVariantField`/`NonExhaustiveMatch` unwrapping the
`Result` — plus ~354 bytes/crossing of `Foreign`/`Result`/args-record churn.

Of those, the `canBypass(false)` from a lazy-stub callee is now worth re-pricing: it
was dismissed at sub-1% of a 160 ns gap, which was right, but it is a different
proposition against a 45 ns wrapper, and the fix already exists for the INDIRECT
gates (`peekForwardTargetNoClosures`) and was simply never applied to
`CallDirect1/2/3`.

## FOURTH FIX: `read_array` — the fine row 1.64x (2026-12-16)

| row | isolated baseline | now | |
|---|---|---|---|
| array per-element (`at` + `int`) | 205 | **125** | **1.64x** |
| array bulk (`to_ints` + fold) | — | 69 | no isolated baseline |

Gate: 8 063 tests, 0 failures. Four of 36 `getUncached` sites cached.

**NOTHING IS CLAIMED ABOUT THE 5.5x FINE-VS-BULK RATIO.** The bulk row's old 26 ns
came from the contaminated shared-process harness where every row ran warmer; there
is no isolated baseline for it, and this case's per-row warm-up (50 reps) probably
under-warms a one-crossing-plus-fold kernel. The fine row improved; the ratio is
unmeasured. Also unseparated: `arr.at {}.int {}` is TWO crossings and `as_int` was
cached in the same batch.

## WHERE THE REMAINING GAP IS, fully decomposed (2026-12-16)

Per crossing, every line measured rather than inferred:

| component | ns | status |
|---|---|---|
| boundary + `NativeDispatch` hop | ~27 | **removable by caching** — what these four ops do |
| verb hops + args record + `Result` alloc/unwrap | ~50 | **no safe fix yet** |
| handler install / invalidate | ~12 | unsound to skip; needs a real fix |
| the interop message itself | ~15 | **AT HOST PARITY** (Java 14.4) |

**So the message is done and the wrapper is everything.** The ~50 ns is where "really
fast" now lives. Its largest identified part is the un-bypassed verb call: a one-arg
scalar call to a LAZY-STUB callee emits `ScalarABIMarker` + `CallDirect2` with
`canBypass(false)`, because `isBdslCallee` and the `canBypass` test both return false
for a `LazyStubRootNode` at emit time.

**WHY THAT IS NOT YET FIXED, and what a fix must handle.** Both decisions are taken
at EMIT time and are entangled:

- peeking through the stub at emit time (`peekForwardTargetNoClosures`) would force
  eager resolution of the callee, which is the precise thing the lazy stub exists to
  prevent — a startup cost paid to win ~ns of steady state;
- the marker cannot be deferred to runtime: `TrampolineRootNode.normalizeArgs` strips
  it, but `resolveScalarTarget` bypasses to the INNER BDSL root, which does not. Emit
  the marker and bypass and the arguments shift SILENTLY.

So it needs the marker decision and the bypass to move together, and it wants a
ceiling probe first — the way `MEZZE_SKIP_HANDLER_INVALIDATE` priced the handler
install for free. Fixing it would help EVERY cross-module direct call, not just
interop, which is why it is worth doing properly rather than quickly.

## CHAINING, ANSWERED (2026-12-16)

User: ".method {} . method {} etc without converting back to mezze — that should be
seamless." Measured directly:

| | ns |
|---|---|
| chain x2 (`valueOf` -> `int`) | 351 |
| chain x3 (`+ intValue`) | 639 |
| **marginal link** | **288** |
| host equivalent per link | ~20 |

**Chaining is strictly ADDITIVE and NOT seamless.** The marginal link costs the same
as a standalone invoke, which is the proof that nothing is shared: were the
intermediate `JvmForeign` being scalar-replaced, a chained link would be cheaper than
a fresh one. Each link also allocates **~620 bytes** — roughly 20 objects, where the
handle itself is ~24.

### What was tried, with results

| change | result |
|---|---|
| cached `read_member` | **1.63x** |
| cached `invoke_member` | **1.4x** |
| cached `as_int` | noise |
| cached `read_array` | **1.64x** (array row) |
| single-pass argument marshalling | **1.08x** |
| **lazy-stub bypass for `CallDirect1/2/3`** | **no effect — REVERTED** |

**THE BYPASS IS A MEASURED NEGATIVE, and it was live when measured.** 25
`CallDirect2/3` sites flipped `canBypass(false)` -> `(true)`, confirmed in the
bytecode dump, and nothing moved. That refutes the hypothesis built up over several
turns here: that the un-bypassed verb hop cut each link into its own compilation unit
and was why the intermediate foreign could not be elided. Removing the hop freed
nothing.

It was REVERTED rather than kept for "it might help elsewhere" — the sibling fix on
the INDIRECT gates was worth 8.6x, which is exactly the reasoning that tempts one to
keep an unmeasured change. It skips `normalizeArgs`' `parameterCount == 1`
raw-record probe, a real correctness surface, and an unmeasured benefit does not pay
for that.

### What is left, and it is the only unexamined part

A link is 288 ns of which the interop message is ~15-20 (at host parity). The
remainder: `perform Runtime in` (~12 ns measured), the args record, the `Result`
round-trip, and **~620 bytes/link not yet apportioned**. That allocation is the one
component never measured per-object — every other candidate on this surface has now
been priced, and five of nine priced predictions were wrong, so the next step is to
apportion those bytes before touching code again.

## JS INTEROP DOES NOT COMPILE, AND THE SECOND REASON IS STRUCTURAL (2026-12-16)

The user asked for JS and Python interop alongside the JVM. Before measuring either,
the JS case was rebuilt against the current runtime — the four cached operations live
in language-agnostic `PolyglotNatives`/`core.mz`, so JS should have inherited them
free. **It cannot be rebuilt at all.**

**CAUSE 1 — a one-line syntax break.** `mezze-js` 0.5.1 `src/js.mz:95`:

```mezze
let _ = perform Runtime in Polyglot.close_context { ctx = scope }
```

`let _ = …` is now rejected (P0128). One error, seven cascades. Patching it locally
(`let _ = e` -> `e`) clears all eight and exposes:

**CAUSE 2 — THE CHAINING API IS FORBIDDEN TO THIRD-PARTY PACKAGES.** `js.mz:238`
declares `impl Result JsForeign InteropError`, whose documented purpose is exactly
the ergonomic the user is asking about:

```
.property { name = … }
  .call { args = [data] }
  .str {}          # "with no `match` between steps"
```

V0406 refuses it. The rule's gate, in `AbilityValidator`:

```kotlin
if (isApplied && ownerPackage != null && ownerPackage == myPackage) continue
```

An inherent impl on an APPLIED type you do not own is allowed when the owner's FIRST
PATH SEGMENT matches yours. `Result` is owned by `std::result` -> `std`, and
`std::effects::http` -> `std`, which is why the stdlib's own
`impl Result Response HttpError` (http.mz:927) is legal. `mezze_js::js` -> `mezze_js`,
so **no third-party package can ever offer this API as written.**

The compiler's own hint names the legal route: *"declare an ability here and
implement it for the receiver: an ability you own may be implemented for any type."*
So the upstream fix is to convert the inherent impl into an ability plus impl.

**AND NOTE HOW THE JVM SURFACE AVOIDS IT.** `jvm.mz` declares no `impl Result …` at
all: its value verbs return `JvmForeign` and chain directly, and only the final
crossing yields a `Result`. That is why `.method {}.method {}` chains without a
`match` today on the JVM. **JVM chaining is ergonomically fine and merely slow
(288 ns a link); JS chaining is ergonomically BROKEN.** Two different problems that
both present as "interop chaining is bad".

**CONSEQUENCES FOR THE NUMBERS ON THIS PAGE.** Every JS figure here is from the
prebuilt Nov-12 binary, which still runs and still reproduces (control 16 vs 16,
read 176 vs 165, re-verified today). It predates the four cached operations, so
**whether JS inherited those wins is UNMEASURED and unmeasurable until the provider
compiles.** `.deps` is gitignored, so the local patch is not committed; the case is
left as it was found, with the manifest carrying a warning.

**PYTHON remains at zero** and is now known to be gated behind the same wall: a
provider package has to compile, and the one published polyglot provider does not.

## JS INTEROP BUILDS AGAIN (2026-12-17)

Fixed rather than reported. `mezze-js` 0.5.1 is patched in `bench/vendor/mezze-js`
(`bash bench/vendor/link.sh` installs it into the three cases' gitignored `.deps`):

1. `let _ = …` -> the expression on its own line (P0128).
2. `impl Result JsForeign InteropError` REMOVED (V0406). Callers lose the
   Result-chaining ergonomic, so the case's three `.check {}`-on-a-Result sites are
   rewritten as the matches they desugar to; chaining on a bare `JsForeign` is
   untouched, which is what the kernels use.

**THE FOUR CACHED OPS ARE EMITTED FOR JS** — verified in the bytecode dump
(`InlineForeignReadMember`, `InvokeMember`, `AsLong`, `ReadArray`). They live in
language-agnostic `PolyglotNatives`/`core.mz`, so every guest inherits them.

| row | ns/iter | host protocol | off by |
|---|---|---|---|
| control (no guest) | 11 | — | — |
| read (matched) | 309 | 10.4 | **~30x** |
| read (dot-chain) | 307 | — | chain - matched = **-2 ns** |
| invoke | 415 | 27.1 | ~15x |
| index | 329 | — | — |
| guest init (first eval) | 233 ms | — | — |
| eval, same source | 13 us/iter | — | — |

**NOT COMPARABLE TO THE NOV-12 ROWS, and the reason matters.** `c06447124`
(2026-12-13) migrated this case to mezze-js **0.6.0** after that binary was built, and
this build adapts that source back to **0.5.1** — three different programs. The
earlier 176 -> 309 reading is not a regression; it is a different source. These rows
are the new baseline and the Nov-12 ones are retired.

**WHAT IS NEW AND OPEN: JS is ~30x the host protocol where the JVM is 8.3x.** Same
four cached ops, same wrapper, so the 4x relative difference is in the provider or
the guest, not in the shared layer. The dot-chain spelling is free (-2 ns), so it is
not the spelling. Undiagnosed.

**PYTHON is still zero**, and now the route is clear: it needs a provider package,
and the pattern for patching one is established here.

## Why the cached interop ops never helped js or python (2026-12-17)

The four cached ops added earlier guard on `getInnerContextId() == null`. That guard
**can never hold for js or python**, and this is provable from the source rather than
measured: `PolyglotNatives.evalRaw` returns

    new MezzeForeign(result, lang, null, cid)

with a non-null per-thread context id for EVERY language, and `inInnerContext` re-tags
every foreign that comes back (`mf.withInnerContext(cid)`). So a js or python value
carries a context id for its whole life, and only a main-context foreign — in practice
the JVM provider's host lookups — can take the fast specialization. That is the whole
explanation for the earlier result of **1.7x on jvm interop and nothing on js**, which
two structural hypotheses had failed to account for.

### Closing that gap buys nothing — measured, and reverted

A second specialization was written for tagged foreigns: cache the `TruffleContext` at
specialization time (sound: ids come from a monotonic counter and are never reused),
enter it, message through a `@CachedLibrary`, re-tag, leave — `inInnerContext`'s exact
semantics minus the per-call `@TruffleBoundary` map lookup, the uncached library
dispatch and the record rebuild. It compiled and ran green.

It is **not faster**. One build served both arms (`MEZZE_NO_INNER_FAST`, read into a
static final), bench/cases/polyglot_js, 7 INTERLEAVED reps, min:

| row | fast path ON | OFF |
|---|---|---|
| property + int (read) | 352 | 365 |
| method + int (invoke) | 419 | 410 |

3.6% one way, 2.2% the other. The noise floor was established by row 2 (`check`), a row
the change cannot touch and which still moved 23% between arms. **Reverted**, for the
same reason as the lazy-stub bypass and the `replaces` removal: the reasoning was sound
and the code bought nothing. The finding above is the value; the code was not.

So the inner-context bracket is NOT what makes js and python slow. That matters, because
it was the obvious suspect and it is now eliminated.

## What DOES cost: the provider re-evaluates a helper lambda per operation

`mezze-python`'s `attr` is, per call:

    Polyglot.eval_in { ctx = it, source = "lambda o, n: getattr(o, n)" }   # a SOURCE string
    Polyglot.box_str { val = name, lang = "python" }                      # boxed per call
    Polyglot.execute { on = <that lambda>, args = [it, name] }

Its own comment calls it "a cached helper lambda". **Nothing caches it.** `method` does
the same and boxes a LIST as well, which is why invoke is 4 366 against read's 1 221.

Measured by hoisting the lambda and the boxed name out of the loop and doing the
identical work (bench/cases/polyglot_python, row 3 against row 5, same process shape):

| | ns/read |
|---|---|
| provider `attr` (per-call `eval_in` + `box_str`) | **1 156** |
| same work, helper hoisted | **530** |

**626 ns — 54% of a Python attribute read — is the per-call eval_in plus box_str**, and
a 2.2x sits behind a cache that was documented but never written.

### Half the cause is a runtime asymmetry, and it is only worth ~9%

`MezzePolyglotSupport.eval` — the AMBIENT path — already caches its parsed `CallTarget`
in `evalCache`. `evalRawIn`, the INNER-CONTEXT path, had **no cache at all** and built a
fresh `Source` per call — and the inner-context path is the only one js and python ever
take. Caching the Source (semantics-preserving: the snippet is still evaluated every
call, exactly as `eval` re-calls its cached CallTarget) gives, interleaved, min of 5:

| | cache ON | OFF | |
|---|---|---|---|
| python attr + int (read) | 1 094 | 1 200 | 1.10x |
| python method + int (invoke) | **2 367** | **4 414** | **1.86x** |

Answers identical in both arms (`got 7000000`), as they must be.

The split between the two rows is the informative part. `attr` evaluates
`"lambda o, n: getattr(o, n)"`; `method` evaluates the longer
`"lambda o, n, a: getattr(o, n)(*a)"`, so there is more text to re-parse per call and
the cache pays **1.86x** there against 1.10x on the read. The read's ~9% is suggestive
rather than established against the run-to-run spread; the invoke's 1.86x is far outside
it.

What the cache does NOT remove is the rest: caching the Source stops the RE-PARSE, but
`ctx.evalPublic` still RE-EXECUTES the definition, so a brand-new Python function object
is allocated on every single operation. That is why the read keeps ~500 ns over the
hoisted row and no Source cache can close it.

Removing it needs the result cached, which is what the provider meant by "cached helper
lambda" and what plain `eval_in` must NOT do (a general eval may have side effects). The
honest shape is a separate op whose contract is "evaluate this PURE definition once per
context" — a new native plus a `std::polyglot::core` op plus a provider change, which is
a stdlib-surface decision, not a silent optimisation.

## When an inline op pays, and when it does not (2026-12-17)

Two inline bytecode ops were written the same day against the same wrapper tax. One
worked and one did nothing, and the difference is a rule worth keeping:

| op | result |
|---|---|
| `InlineForeignCheck` | 146 → 84 ns, **1.74x**, kept |
| `InlineForeignExecute` | 1 113 / 2 417 / 619 — unchanged, **reverted** |

**An inline op only pays when its fast SPECIALIZATION fires.** `check` has no guest
message, needs no context and takes no arguments, so its specialization fires for every
foreign and the whole string-keyed HANDLERS lookup plus argument-record rebuild
disappears. `execute` must message the guest, so its cached specialization is guarded on
`getInnerContextId() == null` — structurally unreachable for js and python — and every
call falls to `doGeneric`, which rebuilds the record and goes back through
`inInnerContext` regardless. The only thing saved is the HashMap lookup, about 8 ns, and
that is inside the noise.

This also closes out the wrapper question for tagged foreigns. Three separate attacks on
it have now been measured and none moved the number: the cached inner-context
specializations (reverted), the enter/leave bracket (38 ns, ceiling-probed), and the
inline `execute` op (reverted). What is left of the per-crossing cost for a js or python
value is therefore STRUCTURAL — the effect perform, the `@TruffleBoundary`, and the
`Result` allocation and match — not dispatch, not the record rebuild, and not the
library. Anything further has to change one of those three, which is a design change
rather than an optimisation.

The one exception, and the reason `check` was worth doing, is an op that touches no
guest at all. Those can skip both the bracket and the dispatch, and `check` is the only
one of them on a hot path today.

## RETRACTION — the python and js cases were under-warmed (2026-12-17)

Every `polyglot_python` / `polyglot_js` number recorded above this section was taken
with 1e6 iterations after a 1e5 warm-up. With GraalPy loaded that window closes before
the JIT has finished. It was caught by a control, not by suspicion: a trivial
user-defined effect op read 95 ns in the python case and 12 ns in a dedicated
long-window case. The case now runs 1e7 after 3e6. Warm, three tight runs each:

| | cold figure | **warm** | host |
|---|---|---|---|
| one verb, handler installed once | — | **25** | — |
| `check` via the provider method | 81 | **56** | — |
| attribute read | 811 | **520** | 16 (25 via the same lambda) |
| method invoke | ~2 100 | **1 810 → 565** (below) | 28 |

Consequences for earlier claims. The "per-verb wrapper is ~80–146 ns" figures are cold;
warm it is ~25 ns per perform plus ~30 ns when the provider method installs the Runtime
handler per call. The Source-cache "1.86x" was measured cold and before `eval_helper`;
with the helpers on `eval_helper` it no longer shows on these rows (506 vs 520) and its
warm value on a plain `eval_in`-per-call program is unmeasured. The eval_helper contract
check (row 7) is correctness and unaffected. `polyglot_js` has NOT been re-run warm yet.

The hypothesis that a guest context de-optimises Mezze's own code was tested directly
(`bench/cases/polyglot_tax`, one binary, with and without a `Python.eval` first) and is
refuted: effect perform 12.3 → 14.6 ns, plain call unchanged.

## Method arguments: a foreign list star-unpacked in python cost ~1 280 ns

Warm, invoke was 3.5x the read with only `box_list` of an EMPTY list as extra work.
`box_list` is cheap (a view); the cost is python unpacking a foreign list through
interop in `lambda o, n, a: getattr(o, n)(*a)`. Passing the arguments positionally to
`lambda o, n, *a: …` gives python a native tuple:

| | ns |
|---|---|
| helper, args as one foreign list (hoisted) | 1 670 |
| helper, args positional (hoisted) | **388** |
| provider `method`, before → after | 1 810 → **565** (3.2x) |

Vendored provider changed accordingly; verified with real arguments on primitive
receivers (`'a-b-c'.split('-')` → 3 parts, `'abc'.replace('b','xyz')` → length 5).
`new`/`call` still pass a Mezze list to `instantiate`/`execute`, which marshal to a host
array and never reach python as a foreign list, so they do not have this problem.

## The loop was not compiled: two permanent bailouts, one ours and one Truffle's (2026-12-17)

A sampling profile of the hoisted python read showed `InlinedIntValueProfile.profile`
and `Unsafe.putInt` as hot frames — interpreter-only profile writes — and JFR frame
types confirmed only ~16% of steady-state samples were inside a Truffle-compiled root.
`jdk.graal.compiler.truffle.CompilationFailure` named the causes. Truffle logs neither
unless asked, and a permanently-failed root simply stays interpreted.

**1. Ours — fixed.** `marshalArgsOrErrored` built its error message with
`getClass().getSimpleName()` in PE-visible code. Graal inlined `Class.getSimpleName`
496 times and gave up permanently on the calling root. This sat on the MAIN-context
path too, so every JVM `invoke_member` loop was affected: with the message behind a
boundary, JVM invoke goes 322 → ~210 ns and chain×2 ~350 → ~225.

**2. Truffle's — not fixable from here.** A js/python receiver is a cross-context proxy
(`OtherContextGuestObject`). Sending it a message WITH ARGUMENTS through a cached
library makes PE inline `migrateArg`/`migrateArgs`, which recurse on "is this argument
an Object[]?" through a loop PE does not unroll: 495 levels, "Too deep inlining",
permanent. Tried and measured: argument array opaque behind a boundary (no effect — the
recursion is in the proxy); argument count and exact classes profiled with `castExact`
(no effect). `evalInternal` does not return raw objects either — it migrates exactly
like `evalPublic`. So cached specializations for inner-context `execute` /
`invoke_member` were removed: they left the WHOLE enclosing loop interpreted. The
no-argument ops (`read_member`, `as_int`, `read_array`) have nothing to migrate, compile
fine, and keep theirs — worth 12–15% warm, reversing the earlier cold-regime verdict.

### Where python stands, warm, results checked

| | start of day (warm-equivalent) | now | host |
|---|---|---|---|
| attribute read | 520 | **~455** | 16 (25 via the same lambda) |
| method invoke | 1 810 | **~490** | 28 |
| execute + as_int, helpers hoisted | 350 | **~290** | 25 |

### What the remaining ~265 ns is, and why it is a design question

The profile puts 43–51% of samples under the cross-context proxy and a third under GIL
acquire/release. Both exist because Python runs in a per-thread INNER context (design
A4, chosen because a js context is single-threaded). Every message therefore enters the
python context, takes the GIL, migrates each argument and the result, and — with
arguments — cannot be compiled into the caller. Java's 25 ns is one context, no proxy.

GraalPy is not single-threaded: it has a GIL and supports multi-threaded access to one
context. Evaluating python in the AMBIENT context would remove the proxy, the second
enter and the PE barrier in one move. That changes isolation semantics (python state
shared across Mezze threads instead of one interpreter per thread), so it is a decision,
not an optimisation.

**Measured with compilation working** (probe `MEZZE_PROBE_AMBIENT`, since deleted;
same binary, same rows, results checked):

| | inner context (shipped) | **ambient context** | host |
|---|---|---|---|
| execute + as_int, helpers hoisted | 290 | **65** | 25 |
| attribute read | 455 | **183** | 16 |
| method invoke | 490 | **215** | 28 |
| `check` (no guest work) | 57 | 58 | — |

4.5x on the call itself, 2.3–2.5x on the provider verbs, and within 2.6x of the host.
(An earlier ambient probe read 250 ns; it ran before bailout 1 was fixed, i.e.
interpreted.) What the read still carries over the hoisted row is the `eval_helper`
and `box_str` verbs, each a boundary crossing of its own.

OPEN DECISION for the user: let a provider declare that its language may share the
ambient context (python: yes, GIL; js: no, single-threaded per context). Cost: python
globals/modules become shared across Mezze threads instead of one interpreter per
thread, and a sandboxed `open_context` scope would still be an inner context at today's
speed.

## Correction: only ZERO-argument messages survive the proxy (2026-12-17)

The section above says the "no-argument ops (read_member, as_int, read_array)" keep
their inner-context specialization. That was assumed, not checked, and JFR on
`polyglot_js` row 3 refuted it: `read_member` carries its member name and `read_array`
its index, and one argument is enough for the proxy's `migrateArgs` recursion to bail.
Only `as_int` — no argument at all — is kept. With that, JFR shows zero "Too deep
inlining" failures on every js, python and jvm row.

The removed `read_member` path measured 205 ns against the compiled generic path's 218,
i.e. it was faster ONLY by leaving the loop interpreted. Kept numbers, all compiled:

| | mezze | host |
|---|---|---|
| js property read | 218 | 9.3 |
| js method invoke | 258 | — (host row is `execute`, 23) |
| python attribute read | ~455 | 16 |
| python method invoke | ~500 | 28 |
| jvm member read | ~100 | 14.4 |
| jvm method invoke | ~210 | 20.1 |

js is in the same position as python: the per-thread inner context is the cost, and for
js it cannot simply move to the ambient context, because a js context is single-threaded.

## `shared_context = true` — shipped (2026-12-17, user decision)

`[polyglot.provider] shared_context = true` evaluates the provider's language in the
ambient context instead of a per-thread inner one. Default off. `eval_raw`, `eval_in`,
`eval_bytes_in` and `eval_helper` honour it; results carry no context tag, so they take
the main-context cached specializations and compile into their callers. The vendored
python provider opts in; js must not (a js context is single-threaded).

| | inner context | shared | host |
|---|---|---|---|
| call, helpers hoisted | ~280 | **~65** | 25 |
| attribute read | ~455 | **~190** | 16 |
| method invoke | ~500 | **~220** | 28 |

Behaviour pinned against real GraalPy by `bench/cases/polyglot_python_shared` (three
consecutive runs): a global set on the main thread is read from a spawned task; 8 tasks
× 20 000 calls into one shared object total exactly 1 120 000; `GraalPyWith { config }`
still opens an isolated context that does not see the global.

What the read still carries over the bare call (~125 ns) is the provider making
`eval_helper` and `box_str` crossings per attribute read; both are boundary calls.

## numpy from Mezze (2026-12-17)

numpy 2.2.6 installs through `mez sync` and runs. `[polyglot.python] packages =
["numpy"]` has GraalPy's pip fetch the sdist, apply GraalPy's own numpy patches and
build it (roughly 25 minutes here, single-threaded by the provider's `-j1`). Getting
there took three fixes to the provider MANIFEST, none to numpy or GraalPy:

| symptom | cause | fix |
|---|---|---|
| sync refuses the package: `unknown token {graalpy}` | template token the toolchain never had | `{launcher.graalpy}` + a `launchers.graalpy` section |
| meson: `Unknown compiler(s): [['cython'], ['cython3']]` | python did not know its own path, so build-time console scripts were unusable | `self = "--python.Executable={self}"` |
| `import numpy` → `ModuleNotFoundError` | embedded GraalPy ignores the PYTHONPATH env var | `options_if_installed`: `"python.PythonPath" = "{runtime_dir}"` |

All three live in `bench/vendor/mezze-python`; the test fixtures already model a 0.8.0
manifest with the same shape, so upstream may have them.

**A scalar numpy call costs the same from Mezze as from Java: 30.3 µs against 30.5.**
(`np.sqrt(16.0)`, value checked on all 5e6 calls.) Our layer contributes nothing
measurable; the 30 µs is GraalPy crossing into numpy's C extension. The practical
consequence is about how to use numpy, not about Mezze: per-element calls are slow from
ANY GraalPy host, and the fast shape is one call that does a lot.

numpy scalars (`np.float64`, `np.int64`) do not implement the interop number messages —
Java's `Value.asDouble` refuses them outright. Mezze's coercions catch that and retry
through `.item()`, so `.int{}` / `.float{}` work on them, exception-driven on every call.
Against 30 µs it is invisible; whether it shows on a bulk row is unmeasured.

Not yet measured (box saturated by another session): one call reducing 1e6 elements,
and 1000 Mezze ints moved into an array in a single crossing.

## Moving data into numpy: one packed string, 6.2x (2026-12-18)

Bounded regime, capped runs, values checked. numpy from Mezze against Java driving the
same GraalPy and numpy:

| shape | mezze | host |
|---|---|---|
| `np.sqrt(16.0)` per call | 27.7 µs | 23.9 µs |
| 1000 ints → `np.array(list)` → sum | 3.13 ms | 2.28 ms |
| 1000 ints **packed** → `frombuffer` → sum | **0.51 ms** | 0.51 ms |
| `np.arange(1e6).sum()` | 12.6 ms | segfault in GraalPy's native numpy |

The per-element cost of `np.array(list)` (~2.3 µs each) is GraalPy pulling a foreign
sequence through its C-API emulation one item at a time; it is there from a Java
`long[]` as well. GraalPy also rejects a foreign BUFFER as bytes-like (`frombuffer`,
`memoryview` and `bytes` all raise TypeError). A string is the one bulk value that
crosses whole, so:

- `Polyglot.box_packed_ints` / `box_packed_floats` — the seq's raw bytes, 8 per element,
  little-endian, one Latin-1 char per byte, built in one native pass. Pure ops: they
  never contact a guest. Language-agnostic; the meaning of the bytes is the receiver's.
- `mezze-python`: `np.ints_array { xs }` / `np.floats_array { xs }` hand that to
  `np.frombuffer(s.encode('latin-1'), dtype=…)`. Result is int64/float64, 1-D and
  READ-ONLY (a view of the bytes): `copy` for a writable one, `reshape` for dimensions.

Practical guidance that falls out: a numpy call costs ~25–30 µs under GraalPy whoever
makes it, so per-element numpy calls are slow from any host. Move data in one packed
crossing and do the work in one call.

## Re-measured 2026-12-18, and where a Python attribute read's time is

After the trampoline argument fixes (effect operations with arguments became free):

| row | 2026-12-17 | 2026-12-18 | host Java |
|---|---|---|---|
| python attr read (shared context) | 190 ns | 169–187 | 16 |
| python method invoke | 220 | 213 | 28 |
| python hoisted call | 65 | 47 | 25 |
| JS property read (inner context) | 218 | 204 | 9.3 |
| JS method invoke | 258 | 238 | 23 |
| JVM read | 100 | 105 | — |
| JVM invoke | 210 | 166 | — |

A JFR profile of the python attr read (timed passes): the loop is one compiled unit, and
the time is NOT in GraalPy. It is a HANDLER INSTALL PER CALL. Every `PyForeign` method is
written `perform Runtime in Polyglot.<op> …` — by design, so a user needs no enclosing
perform — and `o.attr { … }.int {}` is two of them per iteration. In the samples:
`PushHandlerChainSimple.doPush` and `HandlerChainRegistry.invalidateAssumptions` (the
install), `PerformD.resolveHandler` (the cached handler lookup is invalidated by each
install, so every operation takes the generic path), `ThreadLocal.get` 17% and
`ConcurrentHashMap.get` 19% (part of it `evalHelper`'s lookup of the helper lambda by
SOURCE STRING on every call), plus `CallNativeRecord` with a by-name field lookup — the
polyglot natives are on the record ABI.

The hoisted row (one outer perform, the helper evaluated once) is 47 ns against the
host's 25, so ~120 ns of a 170 ns read is the wrapper: two buried performs, the helper
lookup, and the argument record/sequence. Leads, none done yet: the cost of an install
that re-installs the SAME stateless handler; a per-call-site cache for `eval_helper`;
the scalar ABI for the polyglot natives.

## A buried perform no longer installs a handler (2026-12-18)

A/B from one launcher, the switch set when the case is built:

| row | install kept | install elided | host Java |
|---|---|---|---|
| `check` verb | 36 ns | **3** | — |
| attr read | 169 | **93** | 16 |
| method invoke | 214 | **169** | 28 |
| check under ONE outer handler (control) | 3 | 3 | — |

The verb now costs what the same operation costs under a handler installed once. 34 of
the provider's `perform Runtime in Polyglot.<op>` sites are elided; three are not, and
the compile-time trace (`MEZZE_TRACE_STATIC_HANDLER=1`) says why for each: one body
contains a call, and two operations (`open_context`, `eval_raw`) are passed an argument
whose type is still a type variable.

What is left of a 93 ns read, from the earlier decomposition: the helper lambda looked
up by SOURCE STRING on every call (~40 ns), the attribute name boxed per call (28 ns),
and the 47 ns hoisted core against the host's 16–25. Mechanism and conditions:
`perf/areas/effects.md`.

## The helper lambda is remembered at the call site (2026-12-18)

`InlineForeignEvalHelper`: a provider verb's `Polyglot.eval_helper { ctx, source }` no
longer looks its helper up by source string on every call. attr read **93 → 80 ns**,
method invoke **169 → 144**; row 7 (python `is`: two helper results identical, two plain
evals distinct) is unchanged.

The gain is 13 ns, not the ~40 I had attributed to the lookup: that estimate was
row 3 minus row 6 taken BEFORE the handler installs were removed, and most of it was
install cost on the helper's own operation. Recorded so the 40 is not quoted again.

Where an 80 ns read stands now, from the rows of the same job:

| piece | ns |
|---|---|
| hoisted core (row 5), against the host's 16–25 | 46 |
| boxing the attribute NAME per call (row 6 − row 5) | 26 |
| the helper, now (row 3 − row 6) | 8 |

Next: the name boxing, then the core.

## Boxing a string for the guest is inline; the provider's wrapper is now free (2026-12-18)

`InlineForeignBoxStr`: `Polyglot.box_str` sends the guest nothing — it is
`new MezzeForeign(str, lang)` — but was registered as a value op, so each call crossed a
boundary, built an argument record and went through the inner-context bracket.

| row | before | after | host Java |
|---|---|---|---|
| attr read (the provider's `o.attr{…}.int{}`) | 80 ns | **45** | 16 |
| method invoke | 144 | **113** | 28 |
| half-hoisted (name boxed per call) | 72 | 51 | — |
| fully hoisted | 46 | 49 | 25 |

**The read as a user writes it now costs what the hand-hoisted loop costs** (45 vs 49):
the two buried performs, the helper lookup and the name boxing — 124 ns of this
morning's 169 — are gone. A fresh foreign is still made per call, so python identity is
unchanged (row 7: 1 / 0).

The python attr read over the day: 190 (yesterday) → 169 → 93 → 80 → 45. Host: 16.

What is left is the CORE, 45–49 ns against the host's 16–25, and method invoke at 113
against 28 — its perform is not elided because the body calls `seq::concat`.

## Method invoke: 113 → 88 ns, and a bimodal read (2026-12-18)

`mezze-python`'s `method` builds its argument list with `seq::concat`, and a call in a
perform's body used to keep the handler install. `StaticHandlers` now lets through a
call to a NAMED function whose type performs nothing (see `perf/areas/effects.md`);
35 provider sites are elided, up from 34. Method invoke **113 → 88–92 ns** (host 28).

**The bimodal attr read (43/45 vs 72/75 ns on one binary) was the HARNESS — explained
and fixed the same day; see the next section.**

## The bench was timing an interpreter start-up; steady state is 30 ns (2026-12-18)

Five JFR runs of the read (all in the fast mode, 44–46 ns) showed the timed loop's root
is ONLY EVER COMPILED BY OSR: a tier-2 OSR compile during the warm-up call, a tier-1
compile of the root, OSR again — never a tier-2 root, because the function is called
twice. So the one timed call STARTED in the interpreter
(`MezzeBytecodeRootNodeGen.execute` interpreted → C2-compiled `continueAt`) and switched
to compiled code partway. With a 0.45 s window that was ~20% of the samples in a good
run; a run where the switch came late was the 72–75 ns mode.

`bench/cases/polyglot_python` now times rows 3–6 three times in one process and keeps
pass 1 so the effect stays visible:

| row | pass 1 | pass 2 | pass 3 | host Java |
|---|---|---|---|---|
| attr read | 44 / 49 | 46 / 46 | **30 / 30** | 16 |
| method invoke | 88 | 70 | **58** | 28 |
| hoisted | 53 | 81 | **36** | 25 |
| half-hoisted | 56 | 84 | **32** | — |

Pass 2 is sometimes the SLOWEST (81, 84): a recompile lands in it. Pass 3 is the number.
The read is **1.9x the host** (was 12x yesterday), invoke 2.1x.

Consequences for other rows: every earlier figure from this case — and from
`polyglot_js` and `polyglot_jvm`, which have the same one-warm-up, one-timed-call shape
— carries the same start-up and is PESSIMISTIC by an unknown amount. The DIFFERENCES
between today's steps are still real (same harness before and after), but the absolute
ratios to the host were overstated. Those two cases are not yet converted.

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

## JS and JVM at steady state (2026-12-18)

The same three-pass change, applied to `polyglot_js` and `polyglot_jvm`:

| row | pass 1 | pass 2 | pass 3 | single-pass ledger | host Java |
|---|---|---|---|---|---|
| JVM read | 17 | 3 | **3** | 105 | — |
| JVM invoke | 65 | 36 | **29** | 166 | — |
| JS property read | 139 | 135 | **130** | 204 | 9.3 |
| JS method invoke | 169 | 163 | **161** | 238 | 23 |

**JVM interop was almost entirely the harness**: a read is 3 ns once the loop is
compiled. Every JVM figure in this file before today (100, 105, 210, 166, the chain
rows) measured an interpreter start-up over a 2e6 window.

**JS is flat across passes, so its 130 ns is real** — 14x the host, and now the largest
interop gap by far (python is 1.9x). JS runs in an INNER context (the provider does not
declare `shared_context`), and the earlier finding stands until re-checked: a message
with an argument through an inner-context proxy does not partially evaluate.

## A python attribute read is at the host: 16 ns (2026-12-18, evening)

`InlineForeignExecuteArgs`: when `Polyglot.execute`'s `args` is written as a literal
list, its elements are the operation's own operands — one array, the array the guest is
called with. Before, the literal was built as a Mezze sequence (wrapper, storage, array)
and then copied.

| row, pass 3 | before | after | host Java |
|---|---|---|---|
| attr read | 30 ns | **16 / 17** | 16 |
| hoisted | 36 | **26** | 25 |
| method invoke | 58 | 59 | 28 |

The steady-state profile had put `MezzeSeq.<init>` at 14% of the read and I expected a
few nanoseconds; it was 13. The profile had 34 samples, and the sequence's cost was
spread over its storage, its array and the copy — the exclusive-frame share undercounted
it. Identity row unchanged (1 / 0); interpreter gate green; native blocklist analysis
clean through `[6/8]`.

**The python attribute read, start to finish:** 190 ns yesterday (single pass) →
16 ns, against the host's 16. In order: the trampoline argument fixes, no handler
install for a buried perform, the helper remembered at the call site, the name boxed
inline, the bench timed at steady state, and the literal argument list.

**Method invoke is the one left**, 59 against 28: the provider's `method` builds its
arguments with `seq::concat { xs = [it, name], ys = args }`, so it is not a literal and
still goes through a sequence. Either the provider passes a fixed prefix differently or
the operation learns a "prefix + sequence" form.

### Upstream checklist for `mezze-python`

The vendored provider (`bench/vendor/mezze-python`) carries changes the published one
does not yet have: `shared_context = true`; `eval_helper` for its helper lambdas;
positional `*a` method arguments; `ints_array` / `floats_array`; the launcher `self`
entry; `python.PythonPath` under `options_if_installed`. None of today's runtime work
needs a provider change — it applies to the provider as already vendored.

## Method invoke: 59 → 32 ns, against the host's 28 (2026-12-18, evening)

`mezze-python`'s `method` forwards its call as
`args = seq::concat { xs = [it, name], ys = args }` — a fixed prefix and the caller's
arguments. (A seq literal cannot END in a spread, P0104, so the provider cannot write
`[it, name, ...args]`; that was tried and reverted.) `seq::concat` is a one-line wrapper
that is inlined, so the argument arrives as `__native_seq_concat { xs = [literal], ys }`;
that shape now feeds `InlineForeignExecuteSpread`, which builds the guest's array once
from the prefix operands and the sequence.

| row, pass 3 | before | after | host Java |
|---|---|---|---|
| method invoke | 59 ns | **32** | 28 |
| attr read | 16 | 16 / 18 | 16 |
| hoisted | 26 | 30 | 25 |

**Python interop is at the host on every row measured**: read 16 vs 16, hoisted 26–30
vs 25, method invoke 32 vs 28. Yesterday's single-pass figures were 190, 65 and 220.

## JS: the ambient-context ceiling, why a dedicated thread cannot reach it, and the per-call record (2026-12-22)

**User-approved plan:** (1) cut Mezze's own per-crossing cost; (2) price "one JS context on a dedicated
thread" by its ceiling before building it; (3) no upstream work.

**The ceiling.** `bench/cases/polyglot_js` built twice — today's per-thread inner context (A) and a copy whose
vendored provider declares `shared_context = true` (B, the ambient context; sound only single-threaded):

| ns/iter (pass 3 unless noted) | A inner context | B ambient context |
|---|---|---|
| property + int (read) | 110-116 | 9 / 3 / 0 (passes 1/2/3 — pass 3 hoisted) |
| method + int (invoke) | 165-176 | 11 / 12 / 0 |

**A trap that invalidated the first run:** copying a case copies its `.deps` symlink, which still points at
the ORIGINAL provider — B ran the same program as A (115 vs 115). Delete `.deps` and `mez sync` in the copy,
and check `.build/<app>-polyglot/js/Mezze.toml` for the option before measuring.

**Option 2 is not built.** A dedicated JS thread would pay a thread handoff per call (hundreds of ns spinning,
microseconds parking) — more than today's whole call — so it cannot reach B's 3-12 ns.

**What B would need: the whole program single-threaded while JS is live.** `scratchpad` probe on the
ambient-context build: (1) after JS is used, spawning ANY task — one that never touches JS — fails with
"Multi threaded access requested by thread … not allowed for language(s) js"; (2) with a task running, JS
refuses to initialise (`Js.eval` answers Err); (3) a spawned task that is the first to use JS works. Truffle
asks every initialised language when a thread enters the context, so the restriction is the whole Mezze
context, not a handler's scope. An opt-in `GraalJsShared` handler would therefore mean "this program runs no
concurrent tasks while JS is live" — **REJECTED BY THE USER (2026-12-22): concurrency must always work.** No
shared/ambient JS context in any form (handler, provider or project option), and no dedicated JS thread. The
JS path is cutting the per-thread inner-context call cost.

**(1) landed: no argument record per inner-context read / invoke.** JFR on row 3 (A): `ConcurrentHashMap.get`
33% of samples — uncached library dispatch, the inner-context map, `MezzeRecord.fromFields`' shape cache and
`nativeState`. Every member read / invoke on an inner-context foreign is generic by design (a cached library
sending an argument across contexts bails PE of the enclosing root), and that generic path built a record per
call only to pass two values to `inInnerContext`, which read them back by name. `readMemberGeneric` /
`invokeMemberGeneric` now hand the foreign straight to `onForeign` (errored -> itself; context entered, result
re-tagged): read **121 -> 80-86**, invoke **164-168 -> 122-127** ns/iter. Left in the profile: the uncached
library's class-keyed dispatch and the context-map lookup.

**Step 2 (same day):** array reads (`read_array` with an Int index) and coercions take the same direct path.
`polyglot_js` gained row 5 (`arr[i]` + int) **89-91 -> 66-71** and row 6 (`.int` alone on a foreign read once):
4 ns both sides — `as_int` already keeps its cached specialization for a tagged foreign (it sends no
argument), so that change is off the hot path. Row 6 also prices the coercion inside rows 3-5: a read's ~83 ns
is ~79 of the read crossing itself. `execute` stays on the record path (its arguments go through
`getArgArray`, a different helper).

**Step 3 (same day): a foreign carries its inner context.** The profile after step 2 (read 80 ns):
`ConcurrentHashMap.get` 78 of 262 samples — 41 Truffle's uncached library dispatch, 21 the id -> context map in
`onForeign`, 16 `MezzeContext.nativeState` finding that map. `MezzeForeign` now carries the `TruffleContext` it was
tagged in (set by the eval sites, `onForeign` and `inInnerContext`); a message uses it directly, and only a
missing or CLOSED context falls back to the lookup. Pass 3, x2: read **82-96 -> 70**, invoke **127-131 -> 105-111**,
`arr[i]` **68-70 -> 56-57**, `.int` alone 4 = 4. Since the morning: read 121 -> 70, invoke 166 -> 108, array 90 -> 57.


*Priced and NOT kept (same day):* `readMemberOn` through the DISPATCHED uncached library
(`InteropLibrary.getUncached()`, as `readArrayOn` / `invokeMemberOn` use) instead of `getUncached(recv)` — read
68 / 73 -> 72 / 76, array control 56 / 57 -> 56 / 54: no gain, reverted. The class-keyed lookup in the profile is
Truffle's own dispatch for the cross-context proxy either way. What is left of a ~70 ns inner-context read is
the cross-context message itself.

**Step 4 (same day): a function call takes the direct path; the read is at the per-thread floor.** `execute`
was the last inner-context op still building an argument record per call. `executeOn` (via
`marshalArgsOrErrored` — the same unwrap, first-errored-argument answer and not-a-seq failure as
`firstErroredArg` + `getArgArray`) behind `onForeign`: `polyglot_js` gained row 7 (a JS function call + int),
**110-127 -> 74-75**; reads and array reads unchanged as controls.

A re-profile of the read (69 ns) after steps 1-3: every remaining `ConcurrentHashMap.get` (56 of 231 samples) is
Truffle's `LibraryFactory.getUncached` dispatch for the cross-context proxy; the rest is the cross-context send
(`OtherContextGuestObject`, `PolyglotThreadInfo.enterInternal`) and JS's own uncached property lookup
(`TrieNode`, `JSNonProxy.getHelper`). Mezze's own frames are a few percent. **For the per-thread design — the
only one the user allows — the JS read is at its floor.** Since the morning: read 121 -> 69, invoke 166 -> 108,
array 90 -> 55, function call ~120 -> 75.
