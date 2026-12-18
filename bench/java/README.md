# The Java baseline

**Java is the yardstick: parity is the target, beating it is the win.** Before
this directory, `bench/cases/` held 102 cases and ZERO external comparands —
every number in `PERF-LOG.md` was ps/iter against Mezze's own loop control, so
nothing said whether a row was 2x or 50x off what is achievable. That absence is
why triage was slow: you cannot rank rows you cannot place.

Run one kernel per process, as `ab.sh` does:

```
bash bench/java/run.sh <kernel 1-9> <n>
```

`run.sh` passes the same GC and heap options the Mezze launcher uses. That is
deliberate: four of these kernels allocate per iteration, and SerialGC with
`NewRatio=1` changes what an allocation costs — Mezze under SerialGC against Java
under G1 would measure the collector and call it a language difference.

## FOUR OF THE FIRST FIVE KERNELS MEASURED NOTHING. Read this before adding one.

The naive spellings were all optimised away, and the failure is silent: every
checksum was CORRECT, because the JIT computed the right answer without doing the
work.

| naive | hardened | what the naive one actually measured |
|---|---|---|
| 1 counted loop — 50 | 5 dependent chain — **782** | vectorisation: 50 ps/iter is 0.16 CPU cycles |
| 2 carried record — 54 | 7 record escaping — **210** | escape analysis deleting the allocation |
| 3 str concat — 19 | 6 str concat varying — **5 806** | constant folding of a loop-invariant expression |
| 9 throw/catch — **20** | (kept, see below) | C2 turning an inlined throw into a branch |

Reporting the naive numbers would have claimed Mezze is **243x** slower at string
concatenation. Against a kernel that actually builds a string it is **1.6x**.

So a new kernel needs all three of: an input that varies with the loop, a result
that reaches `SINK` or the checksum, and a sanity check that ps/iter is above
roughly 0.3 cycles — below that the JIT has removed something.

KERNEL 9 IS NOT A COMPARAND — IT IS THE FIFTH TRAP, AND IT WAS PUBLISHED BEFORE
IT WAS CAUGHT. At 49 ps it measures C2 inlining the thrower into the catcher and
folding the pair into a branch. Mezze's abort cannot be elided, so comparing
against kernel 9 prices THE ELISION and reports ~3 760x. **Kernel 10 is the
honest peer**: the thrower is reached through a megamorphic interface call, so
the pair survives, and a real unwind costs **2 284 ps**. Against that, Mezze's
abort is **30x** — still the largest gap on the surface, and two orders of
magnitude smaller than the figure this file first carried. Kernel 9 is kept only
to show what elision is worth (47x) and as the cautionary example.

## Mezze against Java, JVM, 2026-12-13

| what | Mezze | Java | ratio | Mezze kernel |
|---|---|---|---|---|
| **abort** | **69 043** | **2 284** | **30x** | `effectsurface` k6 − k5 (Java: k10) |
| carried **spread** | 3 127 | 210 | **14.9x** | `recsplit` k5 |
| **random** draw, wide | 24 940 | 2 311 | **10.8x** | `random_cost` k3 |
| **random** draw, wide — 2026-12-18, bounded, 2e8 | 9 127 | 2 334 | **3.9x** (was 6.8x at 15 942 the same morning) | `random_cost` k3 |
| **random** draw, wide — 2026-12-18, after the argument-record fix | 4 463 | 2 334 | **1.9x** | `random_cost` k3 |
| carried **spread**, local loop — 2026-12-18 | 431 | — | at the explicit update (427) | `recsplit` k13 |
| counted loop | 208 | 50 **(RETRACTED — vectorised)** | — | `coresurface` k1 |
| counted loop, honest comparand | 208 | **782** (k5 dependent chain) | **0.27x — MEZZE WINS 3.8x** | `coresurface` k1 |
| carried record, explicit | 423 | 210 | 2.0x | `recsplit` k4 |
| map get | 2 873 | 1 575 | 1.8x | `allocsurface` k5 |
| map get — 2026-12-18, RE-CONFIRMED A FLOOR | 2 498–2 906 | 1 578 | 1.8x; profile is the boundaried trie lookup alone, zero allocation; the no-boundary A/B is 1.01–1.08x | `allocsurface` k5 |
| string concat | 9 226 | 5 806 | 1.6x | `allocsurface` k3 |
| string concat — 2026-12-18, boundary kept only on native image | 4 392 | 5 898 | **0.74x — at or below Java** (9 839 the same day before) | `allocsurface` k3 |
| **function call** | **634** | ~~54~~ **RETRACTED** | ~~11.7x~~ | 54 is kernel 2, which this file's own table says measured ESCAPE ANALYSIS, not a call |
| **function call**, honest comparand | **634** | **210** (k7 record escaping) | **3.0x** | `coresurface` k6 |
| function call, loop-carried | 651 | **782** (k5 dependent chain) | **0.83x — MEZZE WINS** | `coresurface` k14 |
| ability (dict) call | 630 | 54 / 847 | — | `coresurface` k9 — **free over a plain call** |
| ~~spawn + await~~ | ~~842 000~~ **RETRACTED** | ~~3 420 761~~ | ~~0.25x~~ | the Mezze figure is wrong by ~7x |
| **spawn + await**, re-measured 2026-12-15 | **5 816 620** | **5 426 459** | **1.07x — PARITY** | `asyncsurface:1` against k13, same n=2e3, min of 3 |

Caveats that belong next to the numbers: the loop row compares the SAME SOURCE,
where Java vectorises and Mezze cannot, so part of 4.2x is that capability; the
map row is a persistent trie against a mutable `HashMap<Long,Long>` that boxes
its keys; and the string row compares work for work, Mezze's constant-input
kernel against Java's varying-input one, because Java folds the constant form and
Mezze does not.

**What the table changed.** Measured against Mezze's own control, `random` looked
49x off and the abort merely large. Against Java: strings, records and maps are
within 2x and close to done, while the abort at 30x, the spread at 14.9x and
random at 10.8x are the real queue — in that order, and much closer together than
the first version of this table claimed.
