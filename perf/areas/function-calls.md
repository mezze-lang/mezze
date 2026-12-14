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

- **UNRESOLVED DISCREPANCY, 2026-12-14: `defunc` row 3 reproduces at 12 050 ps
  where this page's analysis records 886.** Re-measured because rule one is to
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

- **A HOF with two POLYMORPHIC callbacks costs 11.6x** (10 279 ps against 886).
  With one callback the HOF is specialised and inlined to nothing — every call
  counter reads zero. With two, three million generic record-ABI indirect calls
  appear. Five hypotheses ruled out (call count, operand position,
  content-identity, bimorphic site, a HOF copy each) and it is MODULE-SENSITIVE:
  adding an unrelated declaration took it to 2 102. Mono resolves both refs
  `inst=null`.
- **A constrained call inside a do-block loop is 4.8x the same call at top
  level** (3 004 ps against 622). The remainder is a non-inlined call through
  the trampoline; the 39x that used to sit on top of it was the by-name lookup.
