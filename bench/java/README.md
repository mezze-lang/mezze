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

## Where it stands, 2026-12-18 (evening) — read this table first

Bounded regime, every bench through `bench/capped.sh`, results checked. Older rows are
kept below with their dates; several were pessimistic for the reason in the last line.

| what | Mezze | Java / host | ratio | note |
|---|---|---|---|---|
| counted loop (honest comparand) | 208 ps | 782 ps | **0.27x** | Mezze ahead |
| string concat | 4 362 ps | 5 898 ps | **0.74x** | JVM launcher; native image keeps its boundary |
| string interpolation, one value | 4 317 ps | — | at concat | was 9 748 this morning |
| effect operation, no arguments | 507 ps | — | — | |
| effect operation, 1 / 2 arguments | 567 / 597 ps | — | — | were 9 950 / 2 500 |
| buried `perform H in E.op {…}` | 3 ns | — | — | was 36 ns: no handler install when the body is only H's operations |
| carried record, spread, LOCAL loop | 431 ps | 210 ps | 2.1x | was 3 199 |
| carried record, spread, TOP-LEVEL loop | 426 ps | 210 ps | 2.0x | was ~3 250: the app's declared entry is handed to the parameter splitter (2026-12-19) |
| random draw, wide | 4 463 ps | 2 334 ps | 1.9x | was 15 942 this morning |
| map get | 2 498 ps | 1 578 ps | 1.8x | a floor: persistent trie vs HashMap |
| fold, `acc + x`, sequence vs `long[]` | 85 ps/elem | 169 | **0.5x** | Mezze ahead |
| sum of a sequence (and `fold` with `init = 0`) | 132 ps/elem | 169 | **0.8x** | was 501: a scalar loop meant for native images was chosen on the JVM too |
| map: sum of values vs `HashMap<Long,Long>` folded by entry | 4 677 ps/elem | 2 195 | **2.1x** | was 6 311: Int values are now stored unboxed per trie node |
| map: a real fold (callback runs) | 9 963 ps/elem | 2 195 | **4.5x** | was 20 950: now a compiled loop over the keys and values copied out; what is left is the two copies |
| map: count / map_values over 20 000 entries | 110 µs / 140 µs | — | — | were 306 / 236 µs: compiled loops over the keys and values copied out |
| fold, max, sequence vs `long[]` | 644 ps/elem | 411 | 1.6x | was 9 400 this morning: an `if` in the callback kept the fold from fusing, then its elements were read boxed |
| fold with a `let` in its callback, sequence | 960 ps/elem | — | — | was 8 727: a folder with locals was refused by fusion and ran natively |
| fold with `&&` in its condition, sequence | 822 ps/elem | — | — | was 7 682: any body the emitter could not write inline declined the whole chain |
| `any` / map+sum / filter+sum with a `let` in the callback | 953 / 1 069 / 1 117 ps/elem | — | — | were 5 131 / 12 082 / 10 348 |
| count `x % 2 == 0`, sequence vs `long[]` | 186 ps/elem | 520 | **0.36x** | Mezze ahead (vector path) |
| filter `x % 3 == 0` then sum | 688 ps/elem | 653 | 1.05x | was 10 276: the vector kernel was dividing lane by lane |
| map with an `if`, then sum | 685 ps/elem | 328 | 2.1x | the scalar loop: ~190 ps is the sequence element read |
| count with an `if` in the predicate | 752-963 ps/elem | 452 | ~2x | same |
| fold, `acc + x`, list vs `LinkedList<Long>` | 1 235 ps/elem | 4 797 | **0.26x** | Mezze ahead |
| fold, `acc + x`, set vs `HashSet<Long>` | 3 579 ps/elem | 3 423 | 1.05x | was 12 764: the native fold's indirect call and boxing per element; now a copy and a compiled loop. Sorted set 4 484, deque 3 201 |
| function call | 623 ps | 208 ps | 3.0x | re-measured 2026-12-18, unchanged. The bare loop is 220: ~220 of the gap is the loop FORM (a loop with a call in it is not on the fused tier), ~184 the call |
| python attribute read | 16 ns | 16 ns | **1.0x — at the host** | was 190 ns yesterday |
| python method invoke | 32 ns | 28 ns | 1.1x | was 220 yesterday |
| JVM host read / invoke | 3 / 29 ns | — | — | were reported as 105 / 166 — harness |
| JS property read | 130 ns | 9.3 ns | **14x** | inner context by decision (JS contexts are single-threaded) |
| JS method invoke | 161 ns | 23 ns | 7x | same |
| spawn + await | 5.8 ms | 5.4 ms | 1.07x | 2026-12-15 |
| parallel sum (4 cores) | 121 ps/elem | 148 | **0.8x** | 2026-12-19, `parallelops` k1 vs Baseline k26 |
| parallel fold / count / any (4 cores) | 883 / 1 411 / 527 ps/elem | 294 / 263 / 99 | 3.0x / 5.4x / 5.3x | were 8 737 / 10 044 / 9 161: one leaf per core instead of 1024-element leaves, and leaves no longer copy their slice |
| parallel map + sum / filter (4 cores) | 16 962 / 10 737 ps/elem | 757 / 670 | **22x / 16x** | the leaf calls a generic native with an opaque callback — open |
| parallel join | 11.6 µs | 0.30 µs | **39x** | a fresh virtual Truffle thread per join — open |
| abort | 69 043 ps | 2 284 ps | **30x** | parked by the user until the rest is done |

**A harness flaw found today, which made interop rows pessimistic:** a loop function
called once to warm up and once to time is only ever compiled by on-stack replacement,
so the single timed call started in the interpreter. The three polyglot cases now time
each row three times per process and report pass 3. Cases that call their kernel several
times (`effectsurface`, `recsplit`, `allocsurface`, `random_cost`) were not affected in
the same way — their passes agree with each other.

**Native image:** the blocklist analysis is clean for everything above; no image has been
built on this machine (the build runs out of heap after the compile stage), so no row
here is a native measurement.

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
