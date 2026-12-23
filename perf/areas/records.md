<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Records

**Where it stands**: a record that does not escape is not built at all, and the
ones that do are smaller than they were.

## Landed

| | |
|---|---|
| a record that is only a parameter's fields is not built | **12.3x** |
| a record that never escapes its binding is not built | **7x** |
| fold the desugared operator before judging a binding | 3.1x on a record helper |
| a record must not survive lowering into an arithmetic call site | |
| single-field record stores Int and Float UNBOXED | 19% less allocation |
| two-field | 24%, predicted to within 1% |
| arity 3 and 4 | 18% each |

`recordcost` reports a positional record at **221 ps/iter** against a 211 ps
counted loop — records are free at the point of use.

## THE `collfold` MAP ROW CANNOT CARRY AN A/B — fix the kernel before optimising it

Measured 2026-12-14. `collfold` prices one element visited for every collection
against one control in one process, which is exactly the right design, and its
rows are mostly stable:

| collection | ps/elem | vs control (486) |
|---|---|---|
| seq | 403 | 0.83x — faster than the control |
| deque / sorted_set | 618 / 642 | 1.3x |
| sorted_map | 1 009 | 2.1x |
| list | 1 230 | 2.5x |
| set | 2 253 | 4.6x |
| **map (values)** | **4 300 - 15 400** | **unusable** |

**THE MAP ROW VARIES 3.5x RUN TO RUN while `set` varies 4%** (2 238-2 338 across
six runs). An attempted A/B — pull loop over `keys()`/`values()` with a local
accumulator against the shipped push walk with an `Object[]` accumulator —
reported pull winning 6 596 to 9 166 on one set of three runs and LOSING 10 366
to 4 300 on the next set of six. The change was reverted: nothing was learnt
except that the instrument cannot resolve it.

So "map is 32x the control, the largest per-element cost in the language" is NOT
a safe claim, and it was the top of a plan for about an hour. What is safe is
that `sorted_map` (1 009, pull loop, local accumulator) and `set` (2 253, push
walk, `Object[]` accumulator) are stable and 2.2x apart with the same guest-call
machinery.

**THE PUSH-vs-PULL HYPOTHESIS IS DEAD, tested on the instrument that works.**
`set::fold` has the same shape as `map::fold` — a lambda handed to a storage walk,
writing through an `Object[]` accumulator — and `collfold`'s set row is stable to
3%. Converting it to a pull loop over `storage().toArray()` with a local
accumulator measured **2 224 against 2 195** (min of 4 each, both ranges
2 195-2 289): IDENTICAL. So the call POSITION is not the cost, for set or map, and
`SetStorage.forEach`'s default body explains why — it already begins
`Object[] elements = toArray()`, so both shapes do the same work. The comment
above it, claiming it "iterates without creating intermediate arrays", is wrong
for any storage that does not override it.

**AND THE RANKING IS MOSTLY NOT A BUG.** `seq` is 403 because a stageless fold
FUSES for `SEQ`; `LIST`, `SET`, `SORTED_SET` and `DEQUE` explicitly decline a
stageless fold (`if (stages.isNotEmpty()) ... else return null`, four sites in
`ChainCanonicalizer`) and `MAP`/`SORTED_MAP` never fuse at all. Removing that
guard looks like the obvious fix and is NOT: `perf/areas/fusion.md`'s Landed table
records "fusion was making set and deque SEVEN TIMES slower | guarded". The guard
is the measured-better choice, so set at 2 253 and list at 1 230 are close to what
a trie and a cons list cost to walk, not a missing optimisation.

**NEXT STEP IS THE INSTRUMENT, not the code**: find why that one kernel is
unstable — a 200 000-entry map folded per pass is a strong GC suspect, and this
page's own rule is to COUNT GC PAUSES rather than nanoseconds — then re-measure.
Optimising against a 3.5x-noisy row would have produced a number either way.

## Open

- ~~**`map::to_seq` builds a `{k, v}` record per entry**: 20 872 ps an entry,
  48.9x the map's own floor.~~ **FIXED 2026-12-15 — 2.15x, and the record is now
  effectively free.**

  | | ps/op (n=5e4, 1000 entries) | ps/entry |
  |---|---|---|
  | `set::to_seq` (no record) | 4 382 520 | 4 383 |
  | `map::values` (scalar out) | 6 564 528 | 6 565 |
  | `map::keys` (scalar out, CONTROL) | 6 833 520 | 6 834 |
  | `map::to_seq` BEFORE | 15 027 725 | 15 028 |
  | **`map::to_seq` AFTER** | **6 991 396** | **6 991** |

  `to_seq` now costs what `keys` costs, so emitting a `{k, v}` record per entry is
  about as cheap as emitting a bare key. `keys` moved 6 798 → 6 834 across the
  same builds, which is the noise floor, so the move is the change and not the
  machine.

  THE COST WAS NEVER THE ALLOCATION. `entries`, `to_seq` and `to_list` all built
  the record with `MezzeRecord.fromFields`, which is `@TruffleBoundary` and calls
  `ShapeCache.getOrCreateAllObjects` PER ENTRY — and that allocates an
  `Arrays$ArrayList` wrapper, then hashes and `equals`-walks `["k","v"]` through a
  ConcurrentHashMap, to fetch a shape that is a compile-time constant.
  `SortedMapNatives` was worse: it allocated a fresh `new String[]{"k","v"}` per
  element before doing all of that.

  The fix is the pattern the file already had. `MezzeRecord` pre-caches
  `SHAPE_X`, `SHAPE_ACC_X`, `SHAPE_A_B`, `SHAPE_S`, `SHAPE_IT`, `SHAPE_IT_R`,
  each with a `wrap*` factory commented "NO @TruffleBoundary, JIT-friendly" —
  and `{k, v}`, the entry record EVERY map walk yields, was the one shape in the
  family without one. Added `SHAPE_K_V` + `wrapKV`, then converted 3 sites in
  `MapNatives` and 8 in `SortedMapNatives`.

  **WHAT IS NOT CLAIMED**: `map::entries`, `map::to_list` and all 8 sorted-map
  sites take the identical path and are fixed by the identical change, but
  `mapsurface` has NO row for any of them and there is no sorted-map bench case
  at all, so they have no numbers. Only `to_seq` is measured.

  **AND THE FIX I ALMOST MADE WAS THE WRONG ONE.** The obvious read of
  `walkEntries((k, v) -> ...)` is that a per-entry lambda is the cost, so replace
  it with `keys()` and `values()` indexed in step. `MezzeMap.walkEntries`' own
  javadoc says that was measured and rejected: keys+values in step costs 7.16 ns
  an entry, the `Entry` iterator 7.25, and `walkEntries` 1.97 — "neither of the
  others is the walk, they are the two n-element arrays and the trie walked twice
  to fill them". The walk was already the fast part. Read the javadoc before
  rewriting the loop.

- **The same fix, swept across the builtins — `seq::zip` 3.49x.** 21 other
  per-element `fromFields` sites were building 6 more shapes the same way. Added
  cached shapes and `wrap*` factories for `{fst,snd}`, `{fst,snd,thd}`,
  `{fst,snd,thd,fth}`, `{key,values}`, `{value,index}` and `{val,idx}`, then
  converted 24 sites across 10 files mechanically.

  A/B'd properly: both arms built through the same pipeline, the factories present
  in BOTH, only the call sites differing, n=3e4, min of 3.

  | op | `fromFields` | `wrap*` | |
  |---|---|---|---|
  | `seq::zip` | 1 391 446 | **398 120** | **3.49x** |
  | `seq::group_by` | 1 969 075 | 1 909 696 | 1.03x — NOTHING |

  **THE SPLIT IS THE PROOF.** `{fst, snd}` is built PER ELEMENT, so the per-call
  shape lookup dominated it; `{key, values}` is built PER GROUP — a handful per
  call — so the same lookup was always amortised away. A shape fast path is worth
  only what its construction frequency is worth, which is why `group_by`'s six
  converted sites are kept for consistency and claimed for nothing.

  CAVEAT: `seqsurface` prints WARMUP-DOMINATED on the FAST arm's zip rows and not
  the slow arm's — expected, since a fixed warmup is a larger share of a smaller
  number, but it means 398 120 is soft and the true ratio could be either side of
  3.49x. The direction and order are not in doubt; the checksum (sum=3000000) is
  identical across arms.

- Still open on this surface: the remaining `fromFields` sites that are NOT
  per-element, and the ones whose values arrive as an existing `Object[]` rather
  than an inline array (4 in `MapNatives`), which need `withAllObjects` instead.
  Neither is worth a shape until something measures them hot.
- `recordcost` prints ONE row with no argument — the same all-rows gap
  `asyncsurface`, `collfold` and `str_bench` have. Arity 5+, nested records and
  record UPDATE (`{ r | x = 1 }`) have no rows.
- Nothing measures allocation directly. The rule in use is to **count GC pauses,
  not nanoseconds** (`Pause Young` lines), and the count includes the build.

## datetime — measured against Java, and NOT the gap it looked like (2026-12-15)

`datetime::parse` is the largest single-op cost in the whole ledger outside the
parked async and abort rows: **311 965 ps**, with `format` at 115 566 and
`format_iso8601` at 111 248. It had NO Java comparand, so the size said nothing.

Written and measured (`DT.java` in the session scratchpad — same pattern
`yyyy-MM-dd HH:mm:ss`, same input `2021-01-01 00:00:00`, accumulated result so
C2 cannot fold it, min of 7 passes):

| | ps/iter | Mezze / Java |
|---|---|---|
| Java `parse`, pattern AND zone cached | 194 508 | **1.60x** |
| Java `parse`, `.withZone()` per call | 205 947 | 1.51x |
| Java `format`, fully cached | 86 724 | **1.33x** |

**So Mezze is 1.6x Java on parse and 1.33x on format, and `DateTimeFormatter`
itself is most of both numbers.** 312 ns is not a Mezze problem; parsing a
timestamp with a pattern formatter costs ~195 ns in plain Java.

AND THE OBVIOUS FIX IS WORTH ALMOST NOTHING. `DateTimeNatives.parse` calls
`formatterFor(pattern).withZone(z.zoneId)` on EVERY call, allocating a fresh
formatter each time, and caching the `(pattern, zone)` pair instead looks like the
next move. In Java that whole pattern costs **11 439 ps — 5.9%** — so at best it
is under 4% of Mezze's parse. Not worth the cache.

The pattern cache itself was already done (see `DateTimeNatives.formatterFor` and
its javadoc: `ofPattern` was 211 ns a call before it). What is left is the ~1.5x
Mezze overhead over `java.time` — variant wrapping, record arguments, boundary —
and that is a general cost, not a datetime one.


## map::keys was boxing every key, and a long-keyed map is not `LongKeyMapStorage` (2026-12-15)

Fixing `to_seq` left `map::keys` as the floor it had reached — 6 834 ps an entry —
so that became the next target. It had no Java comparand either; written and
measured on the same 1 000 long keys (`MB.java` in the session scratchpad, min of
7, result consumed so C2 cannot fold the loop):

| | ps/entry | Mezze | |
|---|---|---|---|
| `HashMap` keys hand-filled | 1 780 | `map::keys` 6 834 | 3.84x |
| `HashMap` `keySet().toArray()` | 1 932 | | |
| `HashMap` entries -> `{k,v}` | 3 710 | `map::to_seq` 6 991 | 1.88x |

So `to_seq` went 4.05x -> 1.88x on the shape fix, and `keys` was the real gap.

THE MECHANISM: `LongTrieMapStorage.collectKeys` does `Long.valueOf(n.keys[i])` per
key, and `Long.valueOf` caches only -128..127, so ~872 of 1 000 keys ALLOCATE. The
boxes are then thrown away — `MezzeList.cons` unboxes a `Long` straight back into a
`MezzeLongCons`, whose head is a raw long. Escape analysis cannot remove them
because they escape into the `Object[]`. The trie already stores `long[]` per node,
so the raw keys were there all along.

| | ps/op | ps/entry | |
|---|---|---|---|
| `map::keys` BEFORE | 6 833 520 | 6 834 | 3.84x Java |
| **`map::keys` AFTER** | **4 269 129** | **4 269** | **1.60x faster, 2.40x Java** |

It now also beats `set::to_seq` (4 383), which had been the cheapest bulk-array op
on the page.

**AND THE FIRST ATTEMPT MEASURED EXACTLY ZERO, which is the lesson worth keeping.**
`MezzeMap.isLongKeyStorage()` tests `storage instanceof LongKeyMapStorage`, and
reading that predicate it is natural to assume it means "this map has long keys".
It does not. `LongKeyMapStorage` is built ONLY by the bulk builder; a map that grew
past `SmallFlatMapStorage.MAX_SIZE` (8) through ordinary puts is a
`LongTrieMapStorage`. A fast path guarded by that predicate never fired on a
1 000-entry map, and the measurement said 6 838 637 against 6 833 520 — flat, with
no hint that the branch was dead rather than useless. Only adding the
`LongTrieMapStorage` branch moved it. A storage predicate names a CLASS, not a key
type.

`map::to_seq` read 7 173 322 after this change against 7 109 225 before it, a 2.6%
rise on a path that does not touch the keys code — recorded as noise, not claimed
either way.


## The same boxing on the set — set::to_seq 2.64x, and it now BEATS Java (2026-12-15)

`LongTrieSetStorage.collect` had the map's bug verbatim —
`out[at[0]++] = Long.valueOf(e)` per element — and the trie already holds
`long[]` per node. Added `toLongArray()` (same walk order as `collect`),
`MezzeSet.elemsLongOrNull()`, and used them from `SetNatives.toSeq` and `toList`.

| | ps/op | ps/entry | |
|---|---|---|---|
| `set::to_seq` BEFORE | 4 382 520 | 4 383 | |
| **`set::to_seq` AFTER** | **1 662 041** | **1 662** | **2.64x** |
| `map::keys` (control, unchanged) | 4 298 257 | 4 298 | against 4 269 129 |
| Java `HashMap` keys hand-filled | 1 780 525 | 1 780 | **Mezze is now 0.93x — FASTER** |

**WHY THE SET BEAT THE MAP'S 1.60x on the identical fix**: `MezzeSeq.fromLongs`
has primitive storage, so the elements land in a `long[]` and nothing is allocated
per element. `map::keys` returns a LIST, and `MezzeList.ofLongs` still allocates a
`MezzeLongCons` CELL per element — the box is gone but the cell is not. The
structure the op returns caps what removing the box can buy.

That predicts `map::keys_seq` (which goes through `MezzeSeq.fromLongs`) should
behave like the set rather than like `map::keys`. It has no bench row, so that is
a prediction and not a result.

**A CONTROL MOVED, so earlier comparisons against it need re-reading.** This row is
labelled `set::to_seq CONTROL` in `mapsurface` and was the no-record control for
`map::to_seq`. Anything that cited "set::to_seq 4 382 520" as a floor was citing a
figure that has since fallen 2.64x; the record-cost decomposition earlier on this
page used it that way and its ARITHMETIC still holds (both sides were measured on
the old build), but the floor it names is no longer current.

## The native-call ROUTE is not one number (2026-12-15)

Three same-build A/Bs, each differing only in whether the native was DECLARED
(scalar ABI) or not (record ABI), measured the route by subtraction:

| op | parameters | route cost |
|---|---|---|
| `frac::numerator` | 1 record | **3 055 ps** |
| `datetime::instant_from_millis` | 1 long | **7 005 ps** |
| `frac::add` | 2 records | **12 387 ps** |

**A 4x spread.** `mechanisms.tsv` had described the route as "~6.6 ns of
`@TruffleBoundary` + a per-call MezzeRecord + a string-keyed HANDLERS lookup",
and the `instant_from_millis` measurement reproduced that figure exactly — which
made it tempting to treat ~7 ns as the per-call tax across all 1 062 undeclared
natives and rank them by body size. These two frac rows say that would have
mis-ranked every one of them.

What the three points suggest instead is that the route scales with WHAT IS
MARSHALLED: `add`'s two records cost roughly four times `numerator`'s one. And
both frac rows improved by an IDENTICAL 1.54x even though `add` does about 4x the
work of `numerator` — which is what you would see if the route tracked parameter
count rather than being a fixed overhead diluted by a bigger body.

THAT IS A HYPOTHESIS FROM THREE POINTS, not a rule. The next batch should vary
parameter count deliberately and hold body size fixed, rather than assuming it.

## frac — from no coverage at all to 1.54x (2026-12-15)

`frac` had NO ledger row, NO bench case, and no bench anywhere even imported the
module, while being 14 of the 31 remaining fuser-free candidates for the scalar
ABI. Added `surface:39` (`numerator`, the purest trivial body in the set — one
field read) and `surface:40` (`add`).

| row | declared | record ABI | |
|---|---|---|---|
| `frac::numerator` | **5 691** | 8 746 | **1.54x** |
| `frac::add` | **23 107** | 35 494 | **1.54x** |

Fifteen ops declared. PURITY WAS ASSIGNED FROM THE BODIES: `pure = true` lets the
compiler duplicate or ELIDE a call, and eliding one whose only effect is raising a
guest error loses the error. `divide` throws `dividingByZero`, `to_float` and
`from_float` throw, and `make` — the single `Frac` constructor, which `add`,
`subtract`, `multiply`, `negate`, `abs`, `reduce` and `from_int` all route
through — throws `zeroDenominator`. So only `numerator`, `denominator`,
`less_than` and `to_str` claim purity. The scalar ABI does not depend on `pure`,
so the conservative choice costs nothing.

ALSO FIXED, BUT NOT SEPARATELY MEASURED: `FracNatives` built every `Frac` with
`fromFields` and an inline `new String[]{"numerator","denominator"}` — the
per-call shape lookup fixed elsewhere today at 2.15x and 3.49x. All 6 construction
sites now use a cached `SHAPE_FRAC`. It is present in BOTH arms above, so the
1.54x is the ABI alone; the shape fix has no number of its own here because frac
had no prior baseline to compare against.

## What declaring a native actually buys: 1.17-1.57x, unpredictably (2026-12-15)

Five same-op A/Bs now exist — same build pipeline, same n=3e6, min of 3, the ONLY
difference being whether the native is declared in a `*Ops.kt` file. The route
cost is the subtraction:

| op | parameters | record ABI | scalar ABI | ratio | route |
|---|---|---|---|---|---|
| `sorted_map::empty` | 0 | 6 128 | 5 232 | 1.17x | **896** |
| `nat::from_int` | 1 long | 11 293 | 9 500 | 1.19x | **1 793** |
| `frac::numerator` | 1 record | 8 746 | 5 691 | 1.54x | **3 055** |
| `instant_from_millis` | 1 long | 19 391 | 12 386 | 1.57x | **7 005** |
| `frac::add` | 2 records | 35 494 | 23 107 | 1.54x | **12 387** |

**THE PARAMETER-COUNT HYPOTHESIS IS DEAD.** Rows 41 and 42 were added specifically
to test it, holding body size as near fixed as the stdlib allows — a
zero-argument op against a one-long-argument op, both with bodies that do
essentially nothing. The route did roughly double (896 -> 1 793), which looked
like support. Then `instant_from_millis`, with the IDENTICAL one-long-parameter
shape, costs **7 005 — 3.9x more than `nat::from_int`**. Parameter count does not
predict the route, body size does not predict it, and a zero-argument native still
pays 896 ps, so there is a fixed floor as well.

**NO STATIC PROPERTY OF A SIGNATURE PREDICTS THE YIELD.** The remaining ~1 000
undeclared natives cannot be ranked, only measured. What IS stable is the ratio
band: every one of the five lands between 1.17x and 1.57x. So the sweep is worth
running broadly rather than triaged, and no individual op is worth a measurement
budget.

**AND THE 12x IN `DequeOps` IS NOT WHAT DECLARING BUYS.** That table reads
`seq::size` (undeclared, 8 522) against `map::size` (declared, 726) and concludes
12x. But `map::size` is NOT on the scalar ABI — it has a DEDICATED INLINE
OPERATION, which that same comment says the emitter applies "on the RECORD ABI
too". So the 12x compares the INLINE-OPERATION tier against the record ABI, across
two different ops with different bodies — a cross-op comparison standing in for a
same-op one. The tiers, properly separated:

| tier | cost |
|---|---|
| dedicated inline operation | ~420 ps |
| scalar ABI (declared) | **1.17-1.57x better than record** |
| record ABI (undeclared) | the baseline |

The order of magnitude is in the INLINE OPERATION, not the declaration. The
comment in `DequeOps.kt` now says so where someone will read it, because quoting
12x as a declaration sweep's yield would promise about 8x more than it delivers.

## WHERE BOXING ACTUALLY SURVIVES IN MEZZE (2026-12-15)

Standing direction from the user: **no boxed values and no `Object[]` for Mezze.**
Mapped against measurement, because three of the four places it looked like it
should apply turned out not to need the work — and one of them makes things worse.

**1. INSIDE A COMPILATION UNIT: already unboxed.** `boxingEliminationTypes =
{long, double, boolean}` is ON in `@GenerateBytecode`. The long comment above that
flag is a LOG, not the current state — it was off, the compile/deopt storm it
describes went stale on Truffle 25.0.3, and it was turned on 2026-11-03 when a tail
loop carrying a `let` went 2 665 -> 705 ps. Read the flag, not the paragraph.

**2. FIELD READS: THE BOX DOES NOT SURVIVE, so a typed read buys nothing.**
`ReadFieldByName` has no `long`-returning specialization — every read returns
`Object`, and `case STORAGE_LONG -> record.getLongField(i)` autoboxes. That looks
like a gap and is not one. `recsplit`, n=2e7, seven processes, unimodal:

| | ps/iter | bytes/iter |
|---|---|---|
| k1 control, 2 params | 217 | 1.15 |
| k2 field read only | 437 | **1.59** |

A surviving `Long` is 16 bytes/iter. At 1.59 the box is GONE — escape analysis
removes it, because the value is consumed by arithmetic in the same compilation
unit. The 220 ps net is the shape guard and the array access, which a typed
specialization does not touch. **Do not add one for its own sake.**

**3. SO IT SURVIVES AT EXACTLY THREE BOUNDARIES**, all now measured, and all of
them places escape analysis cannot see through:

| boundary | measured | status |
|---|---|---|
| into a record that SURVIVES | 139 bytes/iter (carried spread) | open, see below |
| across a NON-INLINED call | 16.35 bytes/frame (recursion d=4096) | Truffle's ABI |
| into collections | `Long.valueOf` per element | FIXED — seq/set/map sweep |

**4. AND UNBOXING THE SPREAD MAKES IT WORSE, MEASURED TWICE.** The obvious reading
of the directive is to turn on the `long[]` spread result everywhere. It allocates
MORE:

| k5 carried spread, n=2e7 | bytes/iter | ps/iter |
|---|---|---|
| `Object[]` path (shipped on JVM) | 138.81 | 8 916 |
| `long[]` path (`MEZZE_FORCE_LONG_SPREAD=1`) | **169.48** | 10 306 |

+30 bytes/iter and 1.16x slower. A plausible reason is that `Object` storage holds
ALREADY-BOXED references that `getField` returns without allocating, while `long[]`
storage makes each downstream read mint a fresh box — turning one shared box into
one box per read. **NOT ESTABLISHED**, and recorded as unexplained rather than
asserted. What is established is that "unboxed storage" is not "less allocation"
here, which is why the AOT-only gate on that path is right on JVM.

**WHAT THE DIRECTIVE ACTUALLY POINTS AT.** Of the three surviving boundaries, the
call is Truffle's `CallTarget.call(Object[])` and cannot be typed away — it can only
be NOT CROSSED. Which is the loop transform: a linear non-tail self-recursion
lowered to `FusedLongTailLoop` has no call, no `Object[]` and no box, and is
measured at 259 ps/frame against 2 056 — **7.9x**, see function-calls.md. That is
the one place where "no boxed Objects" is both reachable and measured to pay, and it
is the work the directive selects.

Remaining, in the same spirit but unpriced: the ~1 000 natives still on the record
ABI, where a declaration moves them to the scalar one (1.17-1.57x, no static
property predicts which).

## Carried spread: why it is 7.5x, and the plan (2026-12-18)

Re-measured: explicit update 427 ps, spread update 3 214, arity control 446. The spread is
executed by the runtime `SpreadRecord` op (variadic, shape-cached, all-object result); the
explicit form is scalar-replaced to nothing. Years of tuning went into the op. The fix
that removes the cost belongs earlier, in `ParamScalarizer`, which already dissolves a
record PARAMETER into one parameter per field — and declines this loop for two reasons,
both read off the source:

1. **Single-parameter functions only** (`fn.paramSlots.size != 1 -> null`). The loop is
   `go { i, acc, r }`: a record carried ALONGSIDE other parameters, at least as common as
   the all-state-in-one-record style the pass was written for. Row 13 confirms it is not
   about top-level versus local: a local lambda with three parameters is just as slow.
2. **Dead spreads only.** `paramUse` allows `{ ...st, i = …, acc = … }` only when every
   field is overridden beside the spread. `{ ...r, a = i }` keeps `b` from `r`, so it is
   refused even with one parameter.

Plan, in order:
- field set from the CALL SITES, not from the fields read (a field that is only ever
  carried through a spread is never read): every non-self call site must pass a literal
  record with the same field names; that set, which must contain every field read, is F;
- LIVE spread: in a self call, a field of F not written beside the spread is supplied by
  the parameter that now holds it;
- expand the record parameter IN PLACE among the others, renumbering later parameters
  (still refusing functions with locals, as today);
- `Plan` gains the parameter's index, which `FinalPrograms` persists — that schema change
  is part of the work, as are the direct, indirect-scalar and indirect-record call forms;
- `ParamScalarizationTest` is the existing guard and gets the new shapes.

Field ORDER is not an obstacle: a probe showed literals keep their written order,
equality ignores order, and the result of spreading a record PARAMETER already prints in a
canonical order rather than the source's — because this pass, where it applies, already
rebuilds the record.

## Carried spread: DONE for local loops (2026-12-18)

`ParamScalarizer` now expands a record parameter IN PLACE among other parameters and
accepts a LIVE spread, taking the field set from the call sites. `recsplit` row 13
(local lambda): **3 199 → 431 ps, 7.4x**, equal to the explicit update and to the plain
three-Int control; the occasional ~9 000 ps pass disappeared with the record.

Guards kept or added: local lambdas only; no locals in the function; one record parameter
per function; every non-self call site passes a literal with the same field names; a
spread of the parameter only as the argument of its own self call; record-ABI indirect
calls only for a lone parameter. `Plan` gained `paramIndex`/`paramCount`, persisted by
`FinalPrograms` (scheme `final-program-5`).

Tests: `ParamScalarizationTest` 11 (shape — including the replaced live-spread test, a
record first so later parameters renumber, disagreeing call sites, a spread that
escapes), `RecordParamLoopTest` 9 (values).

**A crash found on the way, fixed:** the fused long tail loops assumed every parameter was
an Int and never checked; a carried Str reached `FusedLongTailLoop` and threw a host
`UnsupportedSpecializationException`. The ORIGINAL single-record shape crashed the same
way. They now run under `AllLongs(arguments)`, evaluated once per call of the loop.

Still open: TOP-LEVEL loop functions (row 5, 3 277 ps) — refused because a top-level
declaration may be called from outside the program.

## Top-level record loops: NOT done, and it needs a decision (2026-12-18)

`recsplit` row 5 — the carried-spread loop written as a TOP-LEVEL function — is still
3 277 ps against 431 for the identical loop as a local lambda (row 13). It is the largest
row left in the Java table that is not parked. Three routes were worked through; none is
a small change, and the last one is the user's to choose.

**Why the existing pass cannot just take top-level functions.** `ParamScalarizer` changes
a function's ARITY, which is sound only if every caller is rewritten. A lambda is
reachable only from inside the program map; a top-level function is also reachable BY
NAME from outside it — the entry point, a test runner, an embedding host — and privacy
does not help, since `let main` is private and is exactly such a function. The
final-program pipeline has no notion of roots at all (checked: nothing in
`FinalPrograms`/`ProgramPasses` knows an entry point).

1. **Worker/wrapper at lowering** — keep `go` at its original arity as a wrapper that
   rebuilds the record and calls a scalarised worker. Clean, but the wrapper must write
   the record out field by field, so it needs the field SET, and an un-annotated
   `go = { i, acc, r } -> … { ...r, a = i }` has an OPEN record type (by design: "any
   record with the field"). Row 5 is exactly that. It would work only for annotated or
   closed-record parameters.
2. **Rewrite in place, with the trampoline adapting outside callers.** External callers
   arrive with a record; the trampoline could expand `r` into `r__a`, `r__b`. But doing
   that by splitting parameter names on `__` is name/string dispatch, which is ruled
   out; done properly it needs the plan carried as structured metadata on `FunctionIR`
   and on the runtime function.
3. **Give the pass the program's roots**, and refuse only functions reachable from
   outside. Every producer of a final program (build, dev, test, eval) would have to
   say what it will call by name.

**DECIDED BY THE USER, 2026-12-19.** Asked one option at a time:

- *"the compiler always knows the entry point. it is always declared in the toml file
  and main needs to be signature `{} -> {} <*>`"* — so route 3: the pass is GIVEN THE
  ROOTS. No runtime adaptor, no metadata on `FunctionIR`. The entry itself takes no
  record. (My note above that "nothing in `FinalPrograms` knows an entry point" was
  about what the pass is handed, not about what the compiler knows: the final-program
  pipeline is keyed by entry.)
- A top-level function that is ALSO used as a value: *"what is most performant yet also
  allows users to write how they want and we optimise internally"* — so the general
  thing, never an annotation asked of the user:
  1. direct calls always get the record split into scalars;
  2. where the function is taken as a value, a record-taking WRAPPER is generated and
     used only there;
  3. an unannotated / open record parameter is specialised per concrete record shape
     seen at the call sites (the whole program is known);
  4. one generic record-taking version is kept only where a shape cannot be known.
  Costs, internal: a copy of the function per shape, and compile time.

**Plan, in measured steps:** (1) known record shape, never taken as a value, every
caller direct -> split in place; (2) taken as a value -> the wrapper; (3) open record
parameter -> per-shape copies. `recsplit` rows 5 (3 277 ps) and 13 (431 ps) are the
measure.

**STEP 1 LANDED, 2026-12-19: `recsplit` row 5, 3 280 -> 426 ps an iteration** (min of
3, 2e8, capped, checksums equal; row 13, the same loop written as a local lambda, 429;
control 216). Java's carried record is 210, so the top-level loop goes from 15x to 2.0x.

How the roots reach the pass. `mez build` and `mez dev` both set
`LoweringFlags.closedWorldRoots` to the app's declared entry — dev too, because a
build reuses what dev lowered and the two must agree. It is in `LoweringFlags.NAMES`,
so all four lowering caches are keyed on it. Every other producer (tests, the LSP,
eval) leaves it null, and then nothing top-level is split. A function qualifies when
it is a top-level `let` lambda (`FunctionIR.topLevelLet`) or a mono SPECIALISATION of
one — the copy a generic loop actually runs is its nameless Int specialisation, and
the first plain build missed exactly that. Impl members never qualify: the runtime
dispatches to them by hash, with a record. Everything else is the lambda pass
unchanged: any mention it cannot rewrite refuses the candidate.

Held by `TopLevelParamScalarizationTest` (roots known / unknown / a root / taken as a
value / call sites that disagree) and by a built two-module, two-app probe whose six
values (recursion, mutual recursion, a value use, two record shapes, a cross-module
callee, the second app's entry) equal the hand-computed ones.

**What is left of the plan.** A generic function taken as a value already keeps its
record where it is the value (the specialisation called directly is split). Still
refused: a NON-generic function also taken as a value (step 2, the wrapper) and call
sites that pass different field sets (step 3, a copy per shape).

## Step 3 needed no copies; step 2 is only for annotated functions (2026-12-22)

`recsplit` gained k14 (the k5 loop also handed to a function as a value) and k15 (called with `{ a, b }` and
with `{ a, b, c }`). k14 was ALREADY 416 ps: the loop is unannotated, so the copy that runs is its Int
specialisation, called directly and split; the value use keeps its record only where it is the value. Step 2
(a wrapper) therefore matters only for an ANNOTATED, non-generic function also taken as a value.

k15 was 3 790 — refused, because the sites disagreed. But a candidate's record parameter is, by its shape
test, only field-read and spread into its own self call, so a field no read names is never observed. The
field set is now the INTERSECTION of the sites' sets (it must still hold every field read, and two or more),
and a site's extra fields are dropped — only when their values are inert (literals, reads), since dropping a
field drops its evaluation. **k15 3 790 -> 427**, sum equal; k5 / k14 / k6 unchanged. Per-shape copies would
be needed only for a parameter that escapes whole, which this pass refuses anyway.
Tests: `ParamScalarizationTest` and `TopLevelParamScalarizationTest` (the two "disagree … refuse" tests are
replaced by "split on the fields they share", beside a call-computed extra and a one-field intersection that
still refuse), `RecordSplitTwoShapesTest` (answers, and a dropped-field call that still runs).
