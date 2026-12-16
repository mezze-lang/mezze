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
