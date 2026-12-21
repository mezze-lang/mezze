<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Iter with effects — UNMEASURED, and the fuser does not check

**Nothing here has ever been measured.** This page exists because the gap is
structural rather than an oversight, and because one line of the canonicalizer
makes it a correctness question as well as a performance one.

## What the language allows

Every `iter` sink and stage carries an effect row on its callback:

```
pub let fold
  : { it: Iter 'a, init: 'b, f: { acc: 'b, x: 'a } -> 'b <...> }
  -> 'b <...>
```

So `f` MAY perform. A pipeline whose folder logs, reads a config, draws from a
sampler, or touches STM is well-typed and ordinary.

## What is not known

- **No bench has an effectful callback inside a `fold` or a `map`.** Checked:
  no `bench/cases/*/src/*.mz` puts a `perform` or a `println` in a pipeline
  callback. Every fusion number on this branch is for a PURE callback.
- So the cost of a performed effect per element is unknown, as is whether a
  chain with an effectful stage fuses at all, and what the handler lookup costs
  when it happens 10 million times inside one loop.
- `Iter` crosses a `@TruffleBoundary`, which is recorded as working; what it
  costs when the callback must reach a handler on the other side is not.

## And the fuser does not check

```kotlin
private fun isEffectSafe(chain: FusedChainIR, allFunctions: Map<Hash, FunctionIR>): Boolean {
    return true
}
```

Every sink branch in `ChainCanonicalizer` calls this before accepting a
candidate, and it is a **stub that returns `true`**. So a chain is fused without
anyone asking whether its stages perform.

That is probably fine today — fusion preserves the ORDER and the COUNT of
callback invocations, which is what an effect needs — but two of this branch's
rewrites move more than that:

- the **chain rewrite** reorders when the second SOURCE EXPRESSION is evaluated,
  which is why it carries its own whitelist rather than relying on this stub;
- a **short-circuiting sink** (`any`, `all`, `find`) stops early, so a stage's
  effects happen fewer times than an unfused walk would do them — correct for a
  pure stage, and a question for an effectful one.

## What to do first

1. Add rows: a `fold` whose folder performs a trivial op, with the handler
   installed OUTSIDE the loop and then INSIDE it; the same for a `map` stage.
   Compare against the pure rows and against `effectsurface`'s op-with-handler
   number (1 165 ps).
2. Decide whether `isEffectSafe` should be real, and write the test that fails
   if a chain with an effectful stage is fused when it must not be.

## MEASURED (2026-12-21) — `bench/cases/itereffect`

n = 1e6, 20 reps, ps per element, checksums fixed:

| kernel | ps/elem |
|---|---|
| 1 pure fold (fused, closed-form range) | 26 |
| 6 a PURE folder the fuser cannot take (it calls a function) | 626 |
| **7 folder performs `Tick.tick`, handler installed ONCE around every pass** | **533** |
| **2 the same, handler installed per CALL of the fold** | **3 044** |
| 3 a `seq::map` stage performs, then `seq::sum` (handler per call) | 2 937 |
| 4 the folder installs the handler itself, per element | 14 916 |

**A perform inside a folder is cheaper than a plain call (533 < 626) while its handler is stable.**
The whole gap in kernel 2 is CHURN: installing the handler once per call of the fold, 8+ times, makes the
per-effect assumption give up (`StabilityAssumption.CHURN_LIMIT`), recover after 65 536 quiet lookups, and give
up again — up to `MAX_RECOVERIES` (3) — and then settle for good on the churned tier, which resolves the handler
on every perform. Steady-state JFR (12 s delay, no invalidations): all samples in that per-perform resolve.
**Two fixes tried and REVERTED, neither moved kernel 2:** the memo hit made inline (no boundary on a hit), and
the `LAST` thread/state pair read non-volatile. So the cost is not the boundary and not the volatile read; it is
open. The `effectsurface` churn kernels looked better with the first fix but moved within that run's noise (its
unaffected kernel 3 moved 15% too).

**The correctness question above is answered for `seq`:** a strict `seq::map` whose stage performs, followed by
`seq::any` that stops at element 0, ran the stage's effect 1 000 times of 1 000 (kernel 5) — the fused
short-circuit does not drop a strict stage's effects. `Iter` has no twin: its stages are PURE by design, and an
effectful `iter::map` callback is a type error.

## CLOSED (2026-12-21): re-installing the SAME handler no longer churns

A per-specialization counter settled the cause the two reverted attempts missed: kernel 2 ran 31.8 M performs
on the free tier and 48.2 M on `doCachedShared`, whose guard re-resolved and compared — and MATCHED, because
every `perform Ticks {} in` pushes the same handler record. The churn was not a handler change at all. Ceiling
probes: `MEZZE_SKIP_EFFECT_ASSUMPTION=1` alone gave 558 (from 3 082); `MEZZE_SKIP_CHAIN_ASSUMPTION=1` nothing.

The fix: an effect's assumption remembers the handler it was handed out for (`StabilityAssumption#bound`), and
the hot push / pop keep it when the effect still resolves to that handler, or to none — the push knows its own
handler, the pop scans the stack identity-first. Any other change invalidates as before. A/B, ps, min of 3:

| kernel | before | after |
|---|---|---|
| itereffect 2 — folder performs, handler per call | 3 051 | **533** |
| itereffect 3 — a map stage performs | 2 802 | **473** |
| itereffect 4 — handler installed per element | 14 547 | 12 709 |
| itereffect 7 — handler installed once | 519 | 532 |
| effectsurface 3 — op | 13 259 | 1 237 |
| effectsurface 5 — install per iteration | 14 111 | 12 490 |
| effectsurface 9 — churned | 2 902 | **462** |

A first version of the check used the general lookup (`peekHandlerForEffect`: a memo write and a 128-char
`String.equals` on a match) on every push and pop and made the install-per-iteration kernels 35% SLOWER; the
push now passes its own handler and the pop scans by identity, which made them faster than before instead.

