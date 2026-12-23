<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Function calls

**Floor**: a counted loop is 211 ps/iter (`coresurface:1`).

**Where it stands**: the four ways to call something are at parity, which is the
whole point of this surface.

**AND AGAINST JAVA IT IS NOT SLOW — the 11.7x that was published here is
RETRACTED.** That ratio compared Mezze's 634 ps against `bench/java` kernel 2 at
54 ps, and `bench/java/README.md`'s own first section lists kernel 2 among the
four that MEASURED NOTHING: at 54 ps/iter it is escape analysis deleting the
record, below the ~0.3-cycle line that file sets as the tell. The honest
comparands:

| comparison | Mezze | Java | |
|---|---|---|---|
| vs hardened record kernel (k7) | 634 | 210 | **3.0x** |
| loop-carried, vs dependent chain (k5) | 651 | 782 | **0.83x — Mezze wins** |

A call also costs very little ON TOP of the loop: `coresurface` k14 is 651 with a
call to an annotated trivial callee and k5 is 467 for the same loop with none, so
**the call itself is ~184 ps** — under a cycle, i.e. mostly inlined already. What
is left of the gap is the LOOP, not the call: one bytecode-dispatched iteration
against a native one, which is exactly what the fused tail tier addresses
(208 fused against 414 not).

So "the fundamental operation of a functional language is 12x slower than Java"
was an artifact of comparing against a kernel the JIT had deleted.

| spelling | ps/iter |
|---|---|
| direct call to a top-level fn | 625 |
| call a local closure | 630 |
| ability method, concrete receiver | 628 |
| ability method through a `with` constraint | 622 |

`bench/cases/ability_dispatch` reports a 5x spread here (plain 12-17 ns against
ability 2-3 ns). **That is an artifact** — one run per row and integer-nanosecond
division — and it is retracted in PERF-LOG. `coresurface` rows 6-12 are the
measured replacement.

## Landed

| | |
|---|---|
| a call to a local helper goes direct | **7.3x** |
| the trampoline asked for each parameter BY NAME per call | **8.73x** |
| the indirect-call bypass was refusing a lazy stub | **8.6x** closure, 2.7x `seq::fold` |
| a native HOF's callback never bypassed, same cause | **4.83x** `bytes::map` |
| "your own HOF costs 111x" | split into 1.9x call + 57x dictionaries |
| a function reference IS its specialisation | **8.2x** |
| specialise a HOF on a NAMED callback, not only a literal | **9.5x** |
| a HOF with two function arguments (from the trampoline fix) | **4.19x** |

## Open

- **RESOLVED 2026-12-15: row 3's 886 DEPENDED ON A CORRECTNESS BUG, and the fix
  for it cost the specialisation.** `00f2c4e23` (2026-12-04, `fix(runtime)!`)
  deleted "the runtime's fallback table from an operation's NAME (`add`, `eq`,
  `lt`, `hash`, …) to arithmetic on primitives", because it "used to run the
  primitive operation whatever the type's own impl said, so
  `apply { f = twice, v = Money.(1) }` added two Ints and passed `Money`'s
  `NumAdd` by". In its place, "a function that asks an ability of its argument,
  read as a value (passed, kept in a sequence, a record or a `let`), carries the
  type that use settled, and is wrapped with the dictionaries that type chooses".

  `defunc` row 3 is precisely that shape — `apply_fold { f = step }` with
  `step = { x } -> x * 2 + 1`, polymorphic over `Num` — so it now carries real
  dictionaries where it used to be specialised to nothing and let the runtime
  answer `mul` by name. **886 was partly a measurement of the bug.**

  | row | recorded | 2026-12-15 | |
  |---|---|---|---|
  | 1 inline | 776 | 788 | unchanged |
  | 2 named fn, direct | 799 | 783 | unchanged |
  | 3 own HOF | 886 | **12 050** | the trade above |
  | 4 own HOF 2 fns | 10 279 | 11 076 | |

  Four explanations were eliminated before the right one: my wiring of
  `TrivialWrapperInliner` into `BuildCommand` (isolated with a dedicated
  `MEZZE_USER_INLINE_WRAPPERS=0`, since the shared flag also kills the stdlib
  pass and takes row 1 from 788 to 19 791); module perturbation (a second
  annotated callback changes nothing now); store warmth (cold, warm and
  warm-after-touch are identical); and the call count. Rows 1 and 2 matching
  their recorded values throughout is what makes the instrument trustworthy.

  **SO THE OPEN WORK IS RE-FRAMED, not lost.** The `inst=null` family is no longer
  a mystery about seeding: since `00f2c4e23` a polymorphic function passed as a
  value legitimately carries dictionaries, and the optimisation is to resolve the
  ones a USE settles at compile time instead of wrapping them at run time. On this
  shape that is worth ~13x, and it must not reintroduce the by-name fallback —
  `MissingDictionaryRootNode` reporting a compiler defect is the correct floor.

- **(superseded) UNRESOLVED DISCREPANCY, 2026-12-14** Re-measured because rule one is to
  verify before starting, and the controls say the instrument is sound: row 1
  (inline) reads 788 against a recorded 776 and row 2 (named fn, called directly)
  783 against 799 — both unchanged. Rows 3, 4 and 7 all now read 11 000-13 000,
  so the 11.6x CLIFF between row 4 and row 3 is gone, but by row 3 getting worse
  rather than row 4 getting better.

  Not attributed. The case source has not changed since 2026-11-05, and
  `MEZZE_INLINE_WRAPPERS=0` CANNOT isolate it because that flag also disables the
  stdlib precompile inliner — row 1 goes 788 to 19 791 with it set, so everything
  collapses and nothing is learnt. Attributing this needs a bisect over the ~90
  commits on this branch and the 82 that landed on main meanwhile.

  Two readings are possible and the evidence does not choose between them: a real
  regression in HOF specialisation, or an 886 that was itself measured in a
  perturbed module state — this page already records that "a row added to study
  this cliff perturbs it", with one such row moving the number from 10 300 to
  2 102.

- **WHERE ROW 3's 12 050 ps ACTUALLY COMES FROM, traced 2026-12-15: a folder
  allocated per call, because the dead closure param is never stripped.**

  Mono's #424 work has five pieces. Piece 3 splices the callback body into the
  specialized HOF and DOES run (`[splice] decl=apply_fold closureArgs=[f]
  closureBodies=[f] willSplice=true`). Piece 5 then exists to strip the
  now-dead `f` param, and its own comment states the cost of not doing so:
  "the specialized decl's outer `TypedLambda` still declares `f` as a param, so
  callers pass a fresh `MakeLambdaIR(<folder>)` value on every call ... that's
  one allocation per iteration — the exact cost mono was supposed to eliminate".

  **Piece 5 is gated OFF (`MEZZE_MONO_STRIP=1`) and both halves of it fail:**

  - **It does not strip `apply_fold` at all.** `[mono-dump] apply_fold#… stripped=
    <none>` for all five specs, while stdlib `fold` reads `stripped=[f]`. The
    reason is in the source: `apply_fold`'s `f` is read inside its NESTED `go`
    lambda, so the splice does not reach it, the liveness scan correctly keeps
    `f` live, and the allocation stays. **So enabling the flag would not fix row 3
    even if it were safe.**
  - **And it is not safe.** With it on, `defunc` builds and then dies at runtime:
    `FrameSlotTypeException: Frame slot kind Object expected, but got Illegal at
    frame slot index 4`. Something still reads a slot the stripped param list no
    longer declares.

  **THE SPLICE IS PUNTED BY A PURITY GUARD, and the nested lambda is a red
  herring.** `substituteInExpr`'s nested-lambda branch is correct — it filters out
  only the keys a nested lambda's params actually SHADOW, and `go`'s params are
  `i, acc`, so it descends. What stops the splice is one step earlier:
  `isSafeToInline` punts any method-style call whose receiver is not a plain
  `TypedVar`, and for an UNANNOTATED `{ x } -> x * 2 + 1` the `*` IS an ability
  method. Traced:

  ```
  [splice-guard] f captures=0 safeToInline=false   <- step, unannotated
  [splice-guard] f captures=0 safeToInline=true    <- step_mono, annotated
  ```

  Which is exactly why the annotated twin costs 1 146 and row 3 costs 12 050:
  annotated, the arithmetic is a primitive op, the splice runs, the folder param
  dies. Unannotated, the splice never happens and every call allocates a folder.

  **RELAXING THE GUARD FOR A CONCRETE RECEIVER WAS TRIED AND DOES NOT WORK**
  (2026-12-15). A concrete receiver would have its dispatch already settled by
  mono, so splicing could not change it — but this guard runs on the GENERIC
  closure body, BEFORE substitution, so the receiver still carries type variables
  and `isConcrete` is false exactly when it needs to be true. The attempt flipped
  one unrelated `captures=1` body to safe and left row 3 at 13 337 against its
  11 506 baseline. Reverted; the reasoning is recorded in the guard itself.

  **FIXED 2026-12-15 — 13.2x, and the two-callback cliff with it.** Two changes
  that only work together:

  1. `closureBodiesAt` CONCRETISES a named callback's body with the type its use
     settled, by unifying the declaration's scheme against the `TypedVar`'s type
     at the call site. A named callback used to be harvested as its
     DECLARATION's generic lambda.
  2. `isSafeToInline` then accepts a method-style call whose RECEIVER TYPE IS
     CONCRETE, because monomorphisation has already settled which impl answers
     it, so splicing cannot change the dispatch.

  Either alone does nothing — (2) was tried alone first and the receiver is never
  concrete on a generic body.

  | row | before | after | |
  |---|---|---|---|
  | 1 inline (control) | 788 | 770 | unchanged |
  | **3 own HOF** | 11 506 | **872** | **13.2x** |
  | **4 own HOF, 2 callbacks** | 11 076 | **892** | **12.4x** |
  | **7 own HOF, no dict** | 10 977 | **870** | **12.6x** |

  **It restores the pre-`00f2c4e23` numbers (886 and 913) WITHOUT the by-name
  dictionary fallback that commit correctly deleted** — the dispatch is settled by
  mono rather than guessed by name at run time. All four checksums identical with
  the flag on and off (`MEZZE_SPLICE_CONCRETE=0`); `:typechecker:test`,
  `:ast:test`, `:interpreter:test`, `:cli:test` and `:cli:nativeCompile` green.

  **AND A LITERAL CALLBACK WAS NEVER BROKEN — only a NAMED one was.** New row 10
  passes the identical lambda inline (`f = { x } -> x * 2 + 1`) instead of by
  name, and reads 646 ps with the fix OFF and 654 with it ON: literal callbacks
  take the other branch of `closureBodiesAt` and were always spliced. So the wart
  was specifically that **naming your callback cost 18x** (11 576 against 646),
  and it is now 1.37x (887 against 646). That remaining 1.37x is the last of it.

  | spelling | ps/iter |
  |---|---|
  | inline arithmetic, no HOF (row 1) | 770 |
  | HOF with a LITERAL callback (row 10) | **646** |
  | HOF with a NAMED callback (row 3) | **887** (was 11 576) |

  **BREADTH, measured rather than assumed: user-defined HOFs only.** `collfold`'s
  collection folds do not move (seq 211 against 220, set 2258 against 2289),
  because those callbacks go to NATIVE folds rather than to a HOF mono
  specialises. Piece 5's param stripping stays off and is still unsafe; it was
  never the cause.

- **CLOSED, verified 2026-12-18:** `defunc` re-measured at 2e8 iterations — own HOF with a
  polymorphic callback 861 ps, two callbacks 885, inline 772. The 12 050 and 10 279
  figures below are history, not open work.
- ~~**A HOF with two POLYMORPHIC callbacks costs 11.6x** (10 279 ps against 886).~~
  With one callback the HOF is specialised and inlined to nothing — every call
  counter reads zero. With two, three million generic record-ABI indirect calls
  appear. Five hypotheses ruled out (call count, operand position,
  content-identity, bimorphic site, a HOF copy each) and it is MODULE-SENSITIVE:
  adding an unrelated declaration took it to 2 102. Mono resolves both refs
  `inst=null`.
- ~~**A constrained call inside a do-block loop is 4.8x the same call at top
  level** (3 004 ps against 622).~~ **RETRACTED 2026-12-18.** This line had no kernel and
  no ledger row. `bench/cases/constrained_call` is the kernel: the constraint is free in
  every position (537 vs 541 ps, 591 vs 592) because the call is specialised and inlined
  away. What cost was the `let` in the loop body, which sent the loop to the flag-based
  fallback — 740 ps against 537. Lets are now admitted to the direct-while block form:
  591 ps (1.25x). See "Loop forms" below.

## Self-recursion: 4.5x Java per frame, and a 450-FRAME CEILING (2026-12-15)

**Recursion had ZERO ledger rows and zero Java comparand** — the most fundamental
operation in a functional language, with four dedicated bench cases (`fib`,
`fib_profile`, `fib_warmup`, `fold_recursive`), none of which ever produced a
ps/op figure. Added `surface:37`, whose depth comes from argv[3] so one build
sweeps every depth, with a matching Java kernel (`Rec.java`, same NON-tail shape —
the `+` happens after the call returns, so depth n really holds n frames).

| depth | Mezze ps/frame | Java ps/frame | |
|---|---|---|---|
| 64 | 1 238 | 375 | 3.3x |
| 128 | 1 655 | — | |
| 384 | 1 940 | — | |
| 448 | 2 134 | — | |
| **480** | **STACK OVERFLOW** | fine at 8 192 | |
| 1 024 (`-Xss64m`) | 1 982 | 427 | 4.6x |
| 4 096 (`-Xss64m`) | **1 935** | 442 | **4.4x** |

**TWO SEPARATE FINDINGS, and the second is the one a user meets first.**

1. **A frame costs ~1 940 ps against Java's ~440 — 4.4x.** That is the largest
   language-feature gap measured in this whole effort: ordinary calls are ~184 ps
   and 3.0x Java at worst, ability dispatch is free, pattern matching is at the
   floor. Recursion is worse than any of them, and the per-frame cost FLATTENS
   once the stack is big enough (1 982 at depth 1 024, 1 935 at 4 096), so the
   4.4x is a fixed per-frame cost and not a depth effect.

2. **The default launcher overflows between 448 and 480 frames.** Java manages
   8 192 in the same shape without tuning. `MEZZE_JAVA_OPTS="-Xss64m"` removes the
   ceiling entirely — depth 1 024 and 4 096 both run — so this is a LAUNCHER
   DEFAULT, not a language limit. A Truffle frame is far larger than a Java one,
   so ~450 Mezze frames exhaust the stack that would hold tens of thousands of
   Java frames.

   The failure is at least graceful — `Error: Resource exhausted: Stack overflow`,
   a guest error and not a host crash — but it arrives at a depth an ordinary
   recursive program reaches easily, and nothing tells the user that a stack flag
   fixes it.

   NOT CHANGED HERE: raising the launcher's default stack is a one-line change
   with a memory cost per platform thread, and it interacts with the virtual-thread
   story, so it is flagged rather than taken. The workaround is recorded above.

## WHAT THAT 4.4x IS MADE OF: two-thirds is the CALLING CONVENTION (2026-12-15)

The 4.4x above is a gap, and a gap names no cause. Priced the blamed mechanism
by writing Truffle's calling convention in PLAIN JAVA and recursing through it —
`Baseline` kernels 14/15/16, each adding exactly one mechanism to the one above:

| per frame | d=1 024 | d=4 096 | of Mezze's total |
|---|---|---|---|
| 14 — primitive `long` parameter | 429 | 453 | 22% |
| 15 — the same, argument and result boxed as `Long` | 1 068 | 1 132 | **+34%** |
| 16 — the same, plus the `Object[]` every `CallTarget.call` allocates | 1 368 | 1 508 | **+19%** |
| Mezze | 1 971 | 2 018 | +25% |

Min of FIVE runs each, every arm under `-XX:MaxRAMPercentage=80 -XX:+UseSerialGC
-XX:NewRatio=1 -Xss64m`, 6.55e6 frames per pass on both sides (see the regime
note below — this is the first recursion table where Mezze and Java shared a
collector).

**JAVA WRITTEN IN THIS SHAPE IS ITSELF 3.3x SLOWER THAN JAVA.** Boxing costs more
than the call (+679 ps at depth 4 096), the arguments array adds +376, and the two
together are 1 055 of the 1 565 ps gap — **67%**. What is left over for Mezze's
own machinery is 510 ps, 1.34x the convention's own floor. So this was never
interpreter overhead or a Truffle mystery: it is `Object`-typed arguments, and a
language that compiles to `CallTarget.call` pays it whatever its front end does.

**WHY ORDINARY CALLS ARE 184 ps AND THESE ARE NOT.** Nothing about the convention
changed between them — what changed is inlining. Graal's partial escape analysis
deletes both the box and the `Object[]` once the callee is inlined into the
caller, and at ~184 ps that is what happens. **Recursion is precisely the shape
that defeats inlining**: past the horizon the call is real, so both allocations
become real too.

Confirmed independently by allocation, holding TOTAL FRAMES EQUAL at 1.39e8
(`surface:37`, bytes summed from a Serial-GC log as `before_i - after_{i-1}`,
eden shrunk to 16m so the counter resolves):

| depth | allocated | bytes/frame |
|---|---|---|
| 64 | 1 249 MB | 9.40 |
| 4 096 | 2 172 MB | **16.35** |

Equal frames and unequal allocation is the inlining horizon itself: ~16 B/frame
is one live small object where the shallow arm, whose values also all sit inside
the `Long.valueOf` cache (-128…127), gets away with 9.40.

**WHAT THIS MEANS FOR THE FIX.** The 510 ps residual is worth having but it is not
where the money is; the 1 055 ps is, and no amount of front-end work touches it
while arguments cross a `CallTarget` as `Object`. The directions worth pricing,
in order: (a) extend the inlining horizon for self-recursion, since inlining is
already the thing that makes the convention free everywhere else; (b) a primitive
entry point for self-recursive direct calls, so the box never forms. NOT attempted
here — measured first, deliberately.

### REGIME NOTE: Mezze and Java stopped sharing a collector on 2026-12-12

`a4de907ce` ("declarative build/run configuration") removed `-Xmx4g`,
`-XX:+UseSerialGC`, `-XX:NewRatio=1` and the CDS archive from the built launcher
BY DESIGN — a launcher carries no tuning, those belong to the app's `jvm`. In the
same change `MEZZE_JAVA_OPTS` stopped REPLACING the defaults and now APPENDS.

Both are right, and together they silently broke the comparison: `bench/java/run.sh`
still pins Serial GC + NewRatio=1 and still says it does so to "match DEFAULT_OPTS
in a built case's launcher", so from 2026-12-12 every Mezze row was G1 and every
Java row was Serial — the exact error that script's own comment exists to prevent.
Re-measuring this table under a matched regime moved Mezze 2-3% (1 935 -> 1 989 at
depth 4 096), so nothing already published is retracted; but the ratios taken
between 2026-12-12 and 2026-12-15, the scalar-ABI declaration sweep among them,
are cross-collector and only safe because allocation is small in them.

Pass the regime explicitly on BOTH sides from here — it appends now, so
`MEZZE_JAVA_OPTS='-XX:+UseSerialGC -XX:NewRatio=1 …'` no longer costs you the
vector module and the Bug-78 flag the way it did before 2026-12-12.

## THE LEVER IS `compiler.InliningRecursionDepth`, AND IT MUST NOT BE RAISED GLOBALLY (2026-12-15)

If 67% of the gap is a convention whose cost escape analysis deletes *when the
callee is inlined*, then the horizon is the lever. Truffle exposes it, and
`MEZZE_ENGINE_OPTS` makes it a no-rebuild A/B, so this is a ceiling measurement
with no code change at all. `surface:37`, depth 4 096, interleaved, min of 4:

| `compiler.InliningRecursionDepth` | ps/frame | |
|---|---|---|
| 1 | 4 872 | |
| 2 (Truffle's own default) | 3 376 | |
| **4 (what Mezze ships)** | **2 133** | |
| 8 | 1 554 | 1.37x |
| 16 | 1 289 | **1.65x** |
| 32 | 1 238 | 1.72x |

Live in both directions, and a bogus value is rejected by name, so this is the
option and not a silently-ignored string. It also retroactively prices the 2->4
raise already in `EmbeddedExec.kt` at 1.56x on this kernel — that comment had
named the mechanism ("scalar-replace the Long boxing + Object[] varargs")
correctly all along; what was missing was its size.

At 16 a frame costs **less than the Java boxed-`Object[]` peer's 1 508**, which is
EA doing exactly what the decomposition predicts once it can see through the call.

### So why it stays at 4: branching recursion

| | self-calls per frame | 4 -> 16 |
|---|---|---|
| `rsum` (`surface:37`) | 1 | **1.65x faster** |
| `self rec depth 64` (`surface:36`) | 1 | 1.16x faster |
| `mutual rec x64/iter` | 1 | 1.08x faster |
| **`fib`** | **2** | **1.96x SLOWER** |

`fib(38)`, whole process, min of 3: 1 284 ms at depth 4 against 1 743 / 1 694 /
1 704 at 8 / 16 / 32. **8, 16 and 32 are equally bad, which is the signature of
budget truncation rather than of depth**: two self-calls make depth 16 imply 2^16
expansion, Truffle's expansion budget blows, and the truncated tree compiles worse
than a clean depth-4 inlining. Past the blow-up more depth changes nothing.

Part of it is compile latency and part is not. Splitting fib's phases by
timestamping its output lines, `fib(38)` AFTER its warmups:

| warmups of `fib(35)` | d=4 | d=16 | |
|---|---|---|---|
| 2 (`fib_warmup` as committed) | 231 ms | 865 ms | 3.74x |
| 5 (scratch probe) | 191 ms | 375 ms | **1.96x** |

Extra warm-up recovers more than half of it — so `fib_warmup`'s two rounds are
tuned for the shipped depth and under-warm a deeper one — but ~2x survives a JIT
given 145M calls to settle. That is not latency.

**THE RULE: deeper recursion inlining pays when the recursion is LINEAR (one
self-call per frame, expansion linear in depth) and costs when it BRANCHES
(expansion exponential, budget truncates).** All four kernels above agree.

### Non-recursive code: neutral in steady state, WORSE warming up

A 41-row `surface` sweep at 4 vs 16 first read as eight regressions up to 1.88x
(`list::head`) — **and that was a warm-up artifact, not a result.** The sweep ran
at n=20 000; bigger compilation units take longer to settle, so the rows were
measuring the settling. Re-measured at n=2e6, interleaved, min of 3:

| row | n=20 000 | n=2e6 |
|---|---|---|
| `int::to_str (alloc)` | 1.52x | 1.01x |
| `choose-ctor arith only` | 1.50x | 0.98x |
| `if-let on Option` | 1.67x | 0.94x |
| `list::is_empty` | 1.44x | 1.06x |
| `list::head` | 1.88x | 1.10x |
| `str::char_at` | 1.22x | 0.88x |

Only the harness's own UNDER-WARMED flag (`med > 2*min`) would not have caught
this: it fired on 4-5 rows and on NONE of the eight. A flag that quiet is not a
warm-up test — n is.

So the steady-state cost on non-recursive code is ~neutral, and the real cost of a
deeper horizon is WARM-UP, which matters to short runs and not to the ledger.

### What to do with it

NOT a global default change. It is already overridable per app, which is the right
granularity for something that depends on the shape of the recursion:

```toml
engine = { "compiler.InliningRecursionDepth" = "16" }   # Mezze.toml
```

```sh
MEZZE_ENGINE_OPTS="compiler.InliningRecursionDepth=16" ./.build/<app>   # per run
```

THE NEXT STEP, and it is not an engine option: the compiler already distinguishes
these shapes — it detects self-tail-calls to pick the fused loop tier — so the
horizon could be set PER CALL SITE, forcing depth only where the callee is
linearly self-recursive, and leaving branching recursion at 4. That gets the 1.65x
without fib's 1.96x. `BytecodeCompiler` already chooses `createInlined(resolved)`
for these sites, which is where such a decision would go.

### CORRECTION, same day: fib's number was under-sampled and its MECHANISM was wrong

Both corrections are to the section immediately above; the original figures stay
where they are so the wrong number remains findable beside the reason.

**1. 1.96x was under-sampled. It is 1.59x.** Three interleaved repetitions were not
enough for a kernel this noisy — a later run of the IDENTICAL d=16 configuration
read 162 ms, below every one of the nine readings taken next. Nine interleaved
repetitions of the five-warmup probe:

| | min | median | max | spread |
|---|---|---|---|---|
| d=4 | 165 | 170 | 174 | ±3% |
| d=16 | 263 | **305** | 370 | **±20%** |

**1.59x on minima, 1.79x on medians** — the direction and rough size of the
committed 1.96x hold, the precision did not. The SPREAD is itself a result:
deeper inlining makes this kernel six times less predictable, which is consistent
with runs differing in how much compilation finished before `fib(38)` began.

This is the trap `EmbeddedExec.kt` already warns about three lines above the option
it documents ("looked like a 1.31x win … which is the machine warming up, not the
setting"). Interleaving is necessary and was done; it is not sufficient. For fib,
use nine.

**2. "Expansion-budget truncation" was a guess, and it is REFUTED.** It was
inferred from the 8/16/32 plateau, never observed — `engine.TraceInlining` and
`engine.TraceCompilation` produce no output here through MEZZE_ENGINE_OPTS,
`-Dpolyglot.*` or `engine.LogFile` (three routes tried, all silent, so don't spend
a fourth). Tested by INTERVENTION instead — if the budget truncates and truncation
is what hurts, RAISING it should help:

| d=16, five interleaved reps | ms |
|---|---|
| default budgets | 284 326 310 340 348 |
| `InliningExpansionBudget`/`InliningInliningBudget` x10 | **594 604 608 613 602** |

**It is 1.9x WORSE, at ±1.5%.** So the budget is a BRAKE, not the cause: for a
branching recursion the inlining itself is the damage — depth k means ~2^k copies
of the body — and the default budget is what stops it getting worse. The plateau
at 8/16/32 is the budget capping expansion, which was read right; "the truncated
tree compiles worse than a clean depth-4 inlining" was not. Nothing is truncating
badly. There is simply too much code.

**The rule is unchanged and now better founded** — linear recursion wins, branching
loses — but the reason is code volume, not a pathology in how the budget cuts.

**3. The "next step" above is not available as written.** `createInlined()` in
`MezzeBytecodeRootNode` ALREADY calls `node.forceInlining()` on exactly these call
sites, and `InliningRecursionDepth` still bounds them — forcing does not lift the
cap, so there is no per-site way to go DEEPER. Truffle's per-site control runs the
other way (`@InliningCutoff` restricts). So the design that remains is the inverse
of the one recorded above: **raise the global horizon and cut off per site where
the callee branches**, the compiler already knowing the shape because it counts
self-calls to pick the fused self-tail-call tier. Whether a cutoff can be applied
per CALLEE rather than per specialization is the open question, and it is the one
to answer before writing anything.

### CORRECTION 2: `@InliningCutoff` is the WRONG TOOL, and the real per-site lever is `forceInlining()` itself

Point 3 of the correction above named `@InliningCutoff` as Truffle's per-site
inlining control. It is not. It is
`com.oracle.truffle.api.HostCompilerDirectives.InliningCutoff`, and
`HostCompilerDirectives` governs **how the interpreter's own Java is compiled**
(host compilation), not how guest call targets are partially evaluated.
`TrampolineRootNode` already uses it twice, for exactly that purpose. It has no
bearing on guest recursive inlining, so the design in that paragraph cannot be
built as described.

**The per-site lever that DOES exist is whether `forceInlining()` is called.**
Both relevant operations force it unconditionally today:

- `CallDirect1.createForceInlined(target)` — `DirectCallNode.create` + `forceInlining()`
- `CallIndirectScalar1.createInlined(target)` — the same two lines

and `InliningRecursionDepth` bounds the result either way. `DirectCallNode` offers
`forceInlining()` with no counterpart that forbids it, so the only per-site choice
is FORCE or LET-THE-POLICY-DECIDE (a plain `DirectCallNode.create`). That is
enough for the design, inverted once more:

> Raise the global horizon, and force inlining ONLY where the callee is linearly
> self-recursive. A branching callee gets a plain `DirectCallNode`, leaving
> Truffle's own policy and budget to curb the ~2^k expansion.

The compiler can already tell these apart — it counts self-calls to choose the
fused self-tail-call tier — so the classification is available where the node is
created. Whether declining to force is ENOUGH to protect fib at depth 16 is the
empirical question, and it needs a real build: unlike everything above, this one
cannot be answered with an engine option.

### AND THE PREMISE OF THAT DESIGN IS WRONG TOO: fib wants an OPTIMUM, not less

The per-site design assumes branching recursion is protected by inlining it LESS.
Bounded that before building it, by taking inlining away entirely at depth 16.
`fib(38)` steady state, five reps each:

| | ms |
|---|---|
| d=4, inlining on | 170 168 177 171 166 |
| d=16, inlining on | 302 309 295 323 307 |
| **d=16, `engine.Inlining=false`** | **463 480 461 460 454** |

**No inlining is WORSE than too much** — 2.7x the depth-4 baseline against depth
16's 1.8x. fib does not want less inlining; it wants an OPTIMUM, and the shipped
depth 4 is close to it. "Protect the branching case by declining to force" aims at
the wrong end of a non-monotonic curve.

Strictly this bounds rather than refutes: `engine.Inlining=false` kills all guest
inlining, while declining to force at one site leaves Truffle's own policy running,
and where that policy lands is untested. But the per-site lever is FORCE or
DON'T-FORCE, and neither is a DEPTH control — the horizon is one number per engine.
There is no way in this API to run fib at 4 while rsum runs at 16, which is what
the 1.65x would require.

**So the recursion thread closes here, and it closes understood rather than fixed:**

- the gap is 4.4x, and **67% of it is the boxed-`Object[]` convention**, reproduced
  in plain Java (kernels 14/15/16);
- escape analysis removes that cost wherever it can inline, which is why ordinary
  calls are 184 ps and recursion is not;
- the horizon is the only lever Truffle offers on it, it is worth **1.65x** on
  linear recursion, and it cannot be raised globally because branching recursion
  has its optimum at the current value;
- so it stays a PER-APP decision, which is the right granularity for something
  that depends on the shape of the recursion:
  `engine = { "compiler.InliningRecursionDepth" = "16" }`.

**What is left, and why it was not started.** The other route to the same 67% is to
stop the box forming at all — for a linearly self-recursive function over `Int`
whose combining operator is associative, `n + rsum { n = n - 1 }` can become a LOOP
with an accumulator, the non-tail analogue of the existing self-tail-loop tier,
which would beat Java's 429 ps outright because there would be no call. Not
started, and the reason is honest: the shape it fixes — linear, associative,
non-tail — is the one users usually write as a tail-recursive fold, which is
already fused. The shapes real recursive code actually takes, tree walks and fib,
are the branching ones this cannot help. A general 4.4x would need the convention
itself to change, not a transform for one shape of body.

## THE CEILING FOR LOOPING NON-TAIL RECURSION IS 7.9x, AND THE DISMISSAL ABOVE WAS WRONG (2026-12-15)

The section above closed the recursion thread with "not started, and the reason is
honest: the shape it fixes is the one users usually write as a tail-recursive fold,
which is already fused." **That was an assumption about user behaviour, not a
measurement, and it was used to decline work.** Measured now, and it does not hold.

**TAIL RECURSION IS ALREADY A LOOP, and the bytecode says so outright.** For
`tsum { n, acc } -> if n <= 0 then acc else tsum { n = n - 1, acc = acc + n }`,
`MEZZE_DUMP_BC` prints FOURTEEN instructions of which the recursion is ONE:

```
 9 [036] 0d3 c.FusedLongTailLoop  config(Integer 74328) child0..child4
10 [054] 026 return
locals(2) = _stl_n, _stl_acc
```

No call, no frame, unboxed `long` locals — `_stl_` is the self-tail-loop tier
chosen by `allTailCallsAreSelfScalar` in `BytecodeCompiler`.

**THE CEILING.** Both shapes in ONE program, same arithmetic, same 3e8 frames per
arm, each warmed before the other is timed, five reps:

| per frame | ps |
|---|---|
| tail — `FusedLongTailLoop` | 259 273 301 308 313 |
| non-tail — `CallDirect1` | 2 056 2 072 2 072 2 073 2 224 |

**7.9x on minima.** The non-tail column reproduces `surface:37`'s independently
measured 1 989-2 018, which is the probe's own check. And 259 ps/frame is BELOW
Java's primitive-parameter recursion (429-453): a fused loop is a `for` loop, so
the transform does not merely reach Java here, it passes it — Java does not do this
transform either.

**SO THE TRANSFORM IS WORTH ~7x AND IS THE LARGEST SINGLE WIN LEFT ON CALLS.**
`n + rsum { n = n - 1 }` is tail recursion modulo an associative operator: with an
accumulator it becomes exactly `tsum`, which is already a loop. Conditions, each of
which must be checked and not assumed:

- the combining operator must be ASSOCIATIVE. Mezze `Int` is wrapping two's
  complement, where `+` and `*` are associative, so reassociation is observationally
  identical. `Float` is NOT associative and must be excluded outright.
- the function must be PURE — reassociating changes the order in which the operands
  are produced, so any effect in the body would be reordered with it.
- no order-dependent failure: if evaluating an operand can throw, the order it
  throws in is observable.

**WHERE IT STOPS, and this is the honest limit of "just compile it to a loop".**
Branching recursion — `fib`, and every tree walk — has no accumulator form. It can
always be turned into an explicit stack machine, but that trades cheap native frames
for heap traffic and is normally SLOWER, not faster; the 139-byte-per-iteration
lesson from the spread is the same economics. So the 4.4x closes for linear
recursion and stays open for branching, which is most real recursive code.

**CAVEAT BEFORE REUSING THE TIER.** `FusedLongTailLoop` is 2x faster on JVM and
**4.5x SLOWER on SVM** (208/414 against 2 280/511, same tier chosen on both) — see
`project_fused_tier_is_a_pessimisation_on_svm`. A transform that lowers into this
tier inherits that split, so it needs AB_NATIVE=1 before it ships, exactly like the
all-long spread.

## THE DECLARATION BAND IS 1.17-2.37x, NOT 1.17-1.57x — AND A JAR-SURGERY A/B MEASURES NOTHING (2026-12-15)

Declared the remaining 23 instant/duration natives (`9c524544d`) and measured them
properly. Two findings, and the method one comes first because it nearly produced a
published non-result.

### `isScalarABI` IS BAKED AT BUILD TIME. DO NOT A/B IT IN A BUILT JAR.

`native-signatures.tsv` is a loose resource inside every built app
(`META-INF/mezze/native-signatures.tsv`), and `NativeSignatures.read()` treats an
absent signature as the record ABI. So stripping two lines from a COPY of the jar
looks like a perfect one-build A/B: both arms the same binary, differing in nothing
but those lines. **It measures nothing.** `isScalarABI` is set by `ParamScalarizer`,
an `ast` pass that runs at BUILD time, and stored on the IR node; a built app
embeds the already-lowered IR, so the choice is fixed at `mez build` and the jar's
TSV is never consulted for it.

Three rows came back flat that way and would have been published as "declaring
instant/duration buys nothing". What caught it was a POSITIVE CONTROL — stripping
`instant_from_millis`, an op already measured at 1.57x, which also read flat
(9 696 vs 9 884). An op known to respond showing no response is the mechanism, not
the finding. **An ABI A/B needs TWO BUILDS.**

### The numbers, two builds, n=1e7 (where the WARMUP-DOMINATED flag clears), min of 5, interleaved

| row | declared | record ABI | ratio |
|---|---|---|---|
| `instant_from_millis` — CONTROL | 9 696 | 12 822 | **1.32x** |
| `instant_to_millis` | 4 735 | 7 900 | **1.67x** |
| `add_duration` (`instant_add`) | 9 660 | 22 866 | **2.37x** |

Spreads ±5-8%, and the control MOVED, which is what makes the other two readable.

**2.37x IS ABOVE THE BAND.** The five earlier same-op A/Bs put declaring at
1.17-1.57x and that figure has been quoted ever since, including as the reason not
to expect much from the sweep. `instant_add` is the only op of the eight taking
**TWO RECORD ARGUMENTS** (`i: Instant`, `d: Duration`), so the record ABI builds a
two-field record and resolves both names per call. **The band is 1.17-2.37x**, and
the top of it is reached by argument SHAPE, not by body size — consistent with the
earlier refutation that no static property predicts the yield, while giving the
first hint of what correlates: how much record there is to build.

**CAVEAT ON THE CONTROL'S OWN HISTORY.** `instant_from_millis` was recorded at 1.57x
in the first datetime batch; re-measured here against a genuinely different build it
is 1.32x. The original was taken at n=2e5, which this case flags
WARMUP-DOMINATED — so 1.32x supersedes it, and every datetime row at n=2e5 in the
ledger is unusable as a baseline for the same reason. The 1.57x should not have been
quoted (including by me, as the justification for picking this block) without
re-measuring first.

### CORRECTION, immediately: the "argument shape" rule is refuted by the table it was drawn from

The section above ends by proposing that the 2.37x is reached by ARGUMENT SHAPE —
"how much record there is to build" — and calls it the first hint of a triage rule.
**That is wrong, and the data refuting it was already in hand.** Lined up by shape,
all eight same-op A/Bs:

| op | arguments | ratio |
|---|---|---|
| `sorted_map::empty` | none | 1.17x |
| `nat::from_int` | 1 long | 1.19x |
| `instant_from_millis` | 1 long | 1.32x |
| `frac::numerator` | 1 record | 1.54x |
| `instant_to_millis` | 1 record | 1.67x |
| **`frac::add`** | **2 records** | **1.54x** |
| **`instant_add`** | **2 records** | **2.37x** |

**Two ops of IDENTICAL shape differ by 1.54x in yield.** That is the same shape of
refutation that killed the parameter-count hypothesis (two one-long ops differing
3.9x in route cost, `f301a6e62`), arriving by the same route: a new extreme reading
got an explanation attached before it was checked against the rows already there.

There is a weak monotone trend across the column — more record, more yield — and it
is worth nothing as a triage rule, because the spread WITHIN a shape (1.54 vs 2.37)
is as large as the spread ACROSS shapes (1.17 to 2.37). Ranking ~100-150 candidates
on it would be ranking on noise.

**So the standing conclusion is unchanged and now twice-tested: no static property
of a native predicts what declaring it buys.** The ops can be measured but not
ranked, which is exactly why the sweep is run broadly rather than triaged. What the
batch does establish is the BAND — 1.17-2.37x, floor and ceiling both measured — and
that it reliably pays something on small-bodied value ops.

## THE RECORD ABI CANNOT BE "CLEANED UP" YET — THE FUSER ONLY MATCHES IT (2026-12-16)

Asked directly: can the record ABI for natives be finished off and deleted? Not as
things stand, and the blocker is structural rather than effort.

**`ChainCanonicalizer` MATCHES ONLY RECORD-ABI NODES.** Its master gate is

```kotlin
if (node !is CallNativeIR || node.isScalarABI) return null
```

and `isScalarABI` appears at **32 sites** in that file, every one of them a refusal.
A fused chain is recognised by pattern-matching `CallNativeIR(arg = MakeRecordIR(…))`
and reading the source out of a NAMED FIELD (`NativeHofNames.srcFieldFor`). A scalar
call has no record to read fields from, so the fuser declines it.

**So declaring a fusable op does not merely fail to pay — it DELETES the fusion.**
`ContainerSizeInlineTest` pins the consequence, with the trade measured:

| | |
|---|---|
| declaring `bytes::size` (fuser never mentions `__native_bytes_`) | **2.2x**, kept |
| declaring `seq::size` | 2 182 vs 2 217 undeclared — **~2%**, dropped |
| what dropping it protects | `seq::map` + `size`, **1503x** on the fused path |

Four ops — `seq/list/set/deque::size` — are deliberately left on the record ABI
because 2% is not worth 1503x. The record ABI is therefore LOAD-BEARING, not legacy.

**THE END STATE, AND WHAT IT COSTS.** The 914 natives still on the record ABI split
374 guarded / 540 free. Finishing the migration and deleting the record path needs
one prerequisite, and it is a well-defined piece of work rather than a research
question: **make `ChainCanonicalizer` ABI-agnostic** — teach its 32 match sites to
read a scalar argument list as well as a `MakeRecordIR`'s named fields. The fusion
suite is the safety net (`FlatMapFusionTest`, `TakeFusionTest`,
`SpanningPipelineFusionTest`, `CompoundFolderFusionTest`, `EnumerateSinkFusionTest`,
`KeyedFusionOrdTest`, `CapturedOperandFusionTest`, `FolderFieldReadFusionTest`,
`ParallelChunkFusionTest`, and `ContainerSizeInlineTest` for the guard itself).

Only after that can the 374 be declared. Worth being honest about the prize: they
are container ops, which the standing rule prices at ~1.2x, so the payoff is the
CLEANUP — one ABI instead of two, and `isScalarABI` stops being a special case the
fuser has to dodge — rather than a speed win. The speed is in the ~100-150
small-bodied value ops, which need no fuser change at all.

## Recursion as a loop — landed (2026-12-18)

`f(n) = if c(n) then 0 else g(n) + f(next(n))` is compiled as an accumulator loop
(`BytecodeCompiler.tryEmitAccumulatorLoop`). A 1 024-deep call: **2 084 → 510 ns, 4.1x**
— 0.50 ns a frame, against Java's 0.43–0.45 for the same recursion.

The detector's premise that Mezze `Int` wraps was WRONG (a 25! test caught it: overflow
is an error). Under trapping arithmetic the two groupings can differ in whether they
fail, so the loop is exact only because:

- it is restricted to ADDITION (MUL declined);
- it tracks that every term shares a sign, in which case no partial sum of either
  grouping can exceed the total;
- any overflow, or the first term of the other sign, hands the whole call to the
  ORIGINAL body, which produces the original value or the original error;
- `c`, `g`, `next` may only be the parameter, integer literals and `+ - *`.

Pinned by `AssociativeRecursionLoopTest` (13 tests): answers for the accepted and refused
shapes, a mixed-sign sum, three overflow cases that must remain errors, and a
million-deep sum.

Behaviour change, deliberate: no stack overflow at depth for this shape. Consequently a
recursion that never reaches its base case no longer fails fast with a stack overflow; it
runs until its arithmetic overflows, like a hand-written tail call.

Still recursion: two self-calls (`fib`), non-identity base, `*`, any term with a call,
division, a capture, or more than one parameter.

## The 450-frame ceiling is gone (2026-12-18)

Flagged on 2026-12-15 and left; now fixed for built apps. The program (context build,
run, close) executes on a dedicated thread with a 64 MB stack (`EmbeddedExec.
onProgramThread`). A user's own `-Xss` is honoured instead.

| stack | runaway recursion fails in | depth that works |
|---|---|---|
| 1 MB (old default) | instantly | ~450 |
| 16 MB | 0.6 s | > 5 000 |
| 32 MB | 0.9 s | > 20 000 |
| **64 MB (chosen)** | **1.4–1.8 s** | **> 45 000** |
| 256 MB (tried first) | 60 s, 3.3 GB, NO error message | > 400 000 |

The 256 MB row is why the default is not larger: unwinding a stack that deep is itself
enormous, and it turned a clean error into a minute-long silent death. Only this one
thread gets the reservation, where raising `-Xss` would give it to every platform thread.
Not changed: `mez dev` / RuntimeServer, and recursion depth inside spawned tasks.

## Loop forms, and why short windows lie about them (2026-12-18)

A self-tail-recursive function is emitted in one of four forms, fastest first:

| form | when | trivial body |
|---|---|---|
| FUSED | pure arithmetic countdown, nothing in the body | ~0.22 ns |
| direct-while | branch is a bare self tail call | ~0.45 ns (tier 2) |
| block-while | branch is a block of native statements **and, now, lets** ending in the tail call | — |
| flag-fallback | anything else | ~1.4x direct |

`FUSED` is a hard-coded special case; a loop that does real work never lands on it, so
comparing a real loop against a fused one measures the body, not a defect.

**`let` in a loop body** — the most ordinary statement there is — used to force the
fallback. Admitted to block-while when the value is not a lambda, contains no tail call
and cannot suspend; emitted with the same SourceSection + StatementTag as the ordinary
block emitter, so it stays breakpointable. 740 → 591 ps at steady state. Pinned by
`BlockBodiedTailLoopTest` (path AND values: rebinding per iteration, dependent lets, a
let beside a mut statement).

**Measure loops at 1e9, not 5e7.** A loop root is OSR-compiled at tier 2 on its first long
call, deoptimises when the loop exits, and on a later long call can be entered through
TIER-1 code and stay there for the whole call — Truffle cannot replace a running tier-1
loop. A sampling profile of the "slow" loop showed 35% of time in
`OptimizedCallTarget.onLoopCount`, which only first-tier code maintains. At 5e7
iterations these kernels read 1 300–1 900 ps; at 1e9, 540–740.

## A local lambda only ever called directly is not built (2026-12-21)

`bench/cases/mechsurface`: a closure bound in a loop body and called at once (k2) cost 4 933 ps an iteration,
the same loop calling a TOP-LEVEL function (k8) 428, and the closure built but never called (k9) 4 444 — so the
whole cost was BUILDING it. The call was already devirtualized (`CallIndirectScalarIR` on a known local lambda ->
`CallDirect2` with the captures in front, force-inlined); the `let` still emitted `MakeLambda` + `StoreLocal`, a
`MezzeFunction` per iteration nothing read. Now not emitted when every use is such a call (`LambdaUses`, scanning
the WHOLE block — conservative: any read, write, capture, tail call or rebinding of the slot keeps it).
k2 4 933 -> **638**, k9 4 444 -> **635**; k3 (stored in a record — a real use) unchanged. `LocalLambdaNotBuiltTest`.

Two traps on the way, both caught by the gates: the skip was first gated on `debug`, which in that loop means
"source attached" and is TRUE for every built app (no effect at all); and a RECURSIVE local lambda captures its
own slot, which a scan of only the statements after the `let` missed (37 interpreter tests, "Frame slot kind
Object expected, but got Illegal").

