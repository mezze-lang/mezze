# The per-operation sweep

`perf/README.md` says how many stdlib operations have a number. On 2026-12-19 that was
167 of 1 474 — and nearly every cliff found by hand that week came from a shape nobody
had benched. So operations are now benched mechanically.

`scripts/gen-opbench.py <module>` reads every `pub let` signature of a collection
module, synthesises an argument for each field from its TYPE, consumes the result by
its type so the work cannot be removed, and emits `bench/cases/<module>ops` — one kernel
per operation plus kernel 0, the walk floor (a real fold). What it cannot synthesise is
listed in the case's `SKIPPED.txt`, never dropped silently.

Rows are ps per ELEMENT of an n-element Int input. Two rules learned the hard way:

- **A kernel with few repetitions is not warm.** At `20000 100` the walk floor read
  4 972 ps/elem; at `200 10000` it reads 148. Repetitions are sized per kernel so a
  timed pass runs about a second; a large-size row is recorded only where it ran >= 0.2 s.
- **An O(1) operation's row is its cost per CALL divided by n.** Read `size` at 7 904
  ps/elem over 200 elements as 1.6 µs a call.

## The third rule, learned on the first sweep

- **A number is believed only when the last two timed passes agree.** The first seq
  sweep recorded each kernel's last pass and committed it. Four rows looked absurd —
  `size` at 1.6 µs a call, `any` and `find` at 3-4 µs, `reduce` 70x `fold` — and were:
  with 10x the repetitions `any` reads 57 ps/elem (was 19 105), `find` 75 (15 405),
  `reduce` 139 (16 802), `size` 16 ns a call. Each kernel's three passes were still
  falling (any: 7 049 / 2 027 / 45). `scripts/run-opbench.py` now re-runs a kernel with
  6x the repetitions until its last two passes agree within 1.3x, and that block of
  `coverage.tsv` was replaced, with the retraction written beside it.

## seq (2026-12-19, converged): 122 of 124 operations

Walk floor (a real fold): 120 ps/elem at 200 elements, 57 at 20 000.

| ps/elem | n = 200 | n = 20 000 |
|---|---|---|
| `to_sorted_map` | 141 296 | 290 474 |
| `to_map` | 51 692 | 105 832 |
| `group_by` | 43 247 | 62 578 |
| `group_consecutive_by` | 40 769 | 55 974 |
| `to_set` | 33 042 | 80 159 |
| `dedup_by` | 24 342 | 32 887 |
| `dedup` | 23 091 | 23 008 |
| `group_consecutive` | 21 525 | 26 243 |
| `flat_map` | 20 198 | 35 401 |
| `zip_with` | 19 491 | 23 397 |
| `sort_by_key` | 19 107 | 26 919 |
| `ends_with` / `starts_with` / `equals` / `compare` | ~16 700 | ~16 900 |
| `replace_all` | 17 070 | 19 050 |
| `unzip` | 14 346 | 15 853 |
| `is_sorted_by` | 13 787 | 17 052 |
| `split` | 13 653 | 14 318 |
| `to_sorted_set` | 13 276 | 19 089 |
| `sort_by` | 12 149 | 13 809 |
| `is_sorted` | 11 271 | 10 182 |
| `fill_with` | 10 761 | 14 610 |
| `replace` | 9 831 | 13 157 |

(`combinations`, `cartesian_product`, `subsequences` are above all of these and are
combinatorial by nature; the generator hands them an n-element input, which is wrong.)

**The classes that survive re-measurement:**

1. **Element comparison through a generic callback** — `equals`, `compare`,
   `starts_with`, `ends_with`, `dedup`, `replace`, `replace_all`, `split`, `is_sorted`,
   `sort_by`: 10-23 ns an element, where a primitive compare is well under one. They hand
   `{ a, b } -> a == b` (or `<`) to a `*_with_eq` / `*_with_cmp` native that calls it per
   element. A fast path cannot be keyed on "the storage is long" — newtypes are erased
   at runtime and may carry their own `Eq` / `Ord` — only on which implementation the
   callback is.
2. **Conversions that hash every element** — `to_map`, `to_set`, `to_sorted_map`,
   `group_by`, `distinct`, `unique` — 9-290 ns an element, and growing ~2x from 200 to
   20 000.
3. **A callback stage with no sink** — `flat_map`, `zip_with`, `fill_with`, `unzip`:
   a bare stage call is not a chain, so the native calls the callback per element.

**NOT findings, retracted:** `size`, `any`, `find`, `reduce` — see the third rule.

**Generator artefacts, to fix:** the combinatorial operations need a tiny input;
early-exit operations are measured with a predicate that decides at the first element
and need a full-scan variant; `equal_range` and `join` have no kernel.

## Class 1, first two operations fixed (2026-12-19)

`seq::equals` and `seq::starts_with`: **16 700 -> ~900 ps/elem at 200 elements, ~1 140
at 20 000.** At the call site the comparison is already a literal, monomorphised lambda
(`{ a, b } -> a == b` with `==` resolved for the element type); the cost was the native
calling it per element. `ChainCanonicalizer.seqPairScan` rewrites both to "sizes fit,
and `all` over the two sequences zipped", and the emitter gained a short-circuit sink
whose predicate takes the zip's pair and is called directly from the loop. The element
type's own comparison is what gets called, so a newtype's `Eq` holds by construction —
checked in a built app (mod-10 equality: `[1, 11, 25]` equals `[11, 1, 5]`).

**A hole in the tests, stated:** in the interpreter test harness `seq::equals` is not
inlined down to its native at the call site, so the rewrite does not fire there and
`SeqPairScanTest` pins VALUES only. That the route is taken is held by these rows and by
a hand-run probe, not by a test. A harness that runs the build pipeline would close it.

Still in class 1: `ends_with`, `compare`, `is_sorted` (scans, same mechanism with a
slice, a find, a self-zip); `dedup`, `replace`, `replace_all`, `split`, `sort_by`
(rebuild). The hand-written `iter::all` over `iter::zip` with `{ x } -> x.fst == x.snd`
(`collfold` k46) is still unfused — 16 600 ps/elem: its predicate takes ONE parameter
and reads `.fst` / `.snd` off the record, a shape the short-circuit sink cannot read yet.

## The list sweep — 2026-12-19

`bench/cases/listops` (98 operations; the generator now builds `List Float` and
`List (List 'a)` arguments). Converged at 20 000 and 200 elements; nothing quadratic (per-
element costs flat across the two sizes). The outlier was `is_sorted` / `is_sorted_by` at
~260 000 ps an element, 5-10x anything else: a recursive guest walk that `uncons`ed each
cell and called `cmp` as a parameter of a recursive function, which can never be inlined.
Now a native walk over the cells: ~25 000 (10x). An older native of the same name with an
Int-comparator contract was registered twice and called by nothing — removed, since one name
with two contracts would silently misread the other's result. Next in the module: group_by,
to_map, to_sorted_map, sort_by_key, to_sorted_set (40-58 ns an element).

## The set, deque and sorted_set sweeps — 2026-12-19

`bench/cases/{setops,dequeops,sorted_setops}` (45, 68, 41 operations; the generator now
builds any `<Coll> Float` and `<Coll> { k, v }` argument from its Int twin). 230 converged
rows. Two structural defects, fixed:

- `sorted_set::symmetric_difference` was QUADRATIC (4.4x per element from 200 to 20 000):
  two membership passes appending the second set's survivors behind the first's, out of
  order, each insert copying the tail. Now one merge, as `union` does: 56 244 -> 6 605 ps an
  element at 20 000. `FromUnsortedTest` checks it against the old algorithm under a
  comparator that makes distinct values collide.
- `set::remove_all` did a persistent remove per element: one bulk difference when there are
  many (the threshold maps use): 91 681 -> 39 411 at 20 000. `SetRemoveAllTest`.

The rest that stands out is the known callback class (`set::to_sorted_set`,
`sorted_set::from_set`: hash-ordered input sorted through the guest comparator; the custom-
hash `set` variants) or builders checked next (`deque::to_set` / `to_map`, `set::group_by`,
`sorted_set::map`).

**Whole-set builds, 2026-12-20.** `seq::to_set` and `deque::to_set` did a persistent add per
element; `seq` / `deque::to_sorted_set` and `sorted_set::filter_map` an insert per element into
a flat sorted array; `sorted_set::filter`, `range`, `head_set`, `tail_set` binary-searched every
in-order survivor through the comparator. Now one bulk build (`MezzeSet.fromElements`), one sort
(`MezzeSortedSet.fromUnsorted`) or no comparison at all (`MezzeSortedSet.ofSorted`); `set::insert_all`
with many elements is one union. At 20 000: seq to_set 99 886 -> 34 407, deque to_set 83 887 ->
32 847, seq to_sorted_set 39 191 -> 10 761, deque to_sorted_set 21 793 -> 9 320 ps an element.
`SetBulkBuildTest` checks all ten against Kotlin.

## iter, bytes, nonemptylist, str — 2026-12-20

The generator now builds `Iter`, `Bytes`, `NonEmptyList` and `Str` arguments (and handles
modules outside `collections/`), so these four could be swept: 107 operations. Nothing
structural. `iter::zip` looked quadratic (1 879 -> 11 499 from 200 to 20 000) and is not:
3 732 at 200 000 — its cost follows the JIT/allocation regime, not n. `repeat` (bytes, str)
is n^2 by construction in the generated kernel. Note for later: regenerating an already-swept
case RENUMBERS its kernels when new operations become coverable, which would detach its ledger
rows — those cases are re-swept deliberately, with fresh rows, not regenerated in place.

## int, float, frac, bool — 2026-12-20 (scalar mode)

Scalar operations are timed one call per element of 0..n inside a fold (the generator's new
SCALAR MODE), so every row includes ~600-700 ps of harness (`bool::not` 626). Against that:
Int and Float arithmetic, comparisons and Bool operations are free; `int::to_str` 7.7 ns,
`int::from_str` 24 ns, `float::to_str` 25 ns, `float::from_str` 42 ns are in a normal range.

**`frac` is the outlier: 33-88 ns a call.** `frac::from_int` — one long in, one record out — is
19 ns. Every `Frac` is a `{numerator, denominator}` record with BOXED fields (a record, an
`Object[]` and two `Long`s per fraction), made behind `@TruffleBoundary` in `FracNatives`.

**Fixed 2026-12-20 — the cost was the CALL, not the boundary.** Taking `@TruffleBoundary` off
the small `FracNatives` measured no gain (`from_int` 18.5 -> 52 ns; reverted). A JFR profile
plus `MEZZE_TRACE_INLINING=1` showed the loop fully inlined and the time in
`CallNativeScalar.doInvoke`: every scalar-ABI native WITHOUT a `TypedNativeHandlers` shape is a
boundary over a `@Variadic Object[]` plus a `PositionalArgs`, with every argument boxed. New
shapes `LO`, `LLO`, `OOO` and all 17 frac ops registered (to boundaried entry points):
add 88 -> 44 ns, equals 74 -> 37, numerator 33 -> 15, to_float 33 -> 16, from_int 19 -> 11,
make 51 -> 38. Java: add 21 ns, from_int 0.05 ns — the rest is the boundary call and the
record allocated inside it.

**The general lever:** 182 of 362 scalar-ABI natives have no typed shape (by declaration;
inline bypasses and wrappers that never reach the native make the live number smaller). Also open: `float::to_int` ~10 ns
and `float::clamp` ~8 ns for what should be a cast and two compares.

## Which natives still take the generic call — census, 2026-12-20

`MEZZE_LOG_SCALAR_NATIVE=1` (`NativeCallCensus`) counts every call that reaches
`CallNativeScalar` — the boundary over a boxed `Object[]` — per native, printed at exit.
(Logging at EMISSION was tried first and is useless: a stdlib module is lowered whole on import,
so every native of every imported module "appears" in every program.)

By declaration 182 of 362 scalar-ABI natives have no typed shape. Run over every kernel of the
15 swept cases, **only six were called per element**: `list_cons`, `float_clamp`,
`float_to_int`, `float_to_frac`, `int_from_string`, `int_to_nat`. All six now have typed shapes
(new `DO`, `DDDD`): clamp 18.6 -> 1.0 ns (pure Math, inline), frac from_float 43 -> 10.5,
list repeat 20 -> 11, float to_int 14.2 -> 10.0, int to_nat 12.6 -> 9.8, int from_str
28.5 -> 25.8; list append neutral (the rebuild is the cost). Re-run the census on every new
sweep case.

## option, result, datetime — 2026-12-20 (scalar mode, generalised)

The generator builds every argument from the element by type (`scalar_of`): `Option` / `Result`
alternate `Some`/`None` and `Ok`/`Err`, `Instant` / `Duration` come from millis, `Zone` is UTC,
callbacks sit beside them. 83 operations; rows include ~600-700 ps of harness.

- option / result combinators: 1.8-8.8 ns a call (`option::zip` 8.8, `result::flatten` 6.9).
- datetime: the decoders and `zone_of` read ~3 us — the INVALID-input path, a `java.time` parse
  exception with its message, which is what Java pays too. Formatting 89-142 ns.
- The core Instant / Duration ops were 25-35 ns: the census found 30 datetime natives called per
  element through the generic boxed call. 24 got typed shapes (boundaried entry points,
  `MEZZE_NO_TYPED_DT=1` = A side): after 22.1 -> 10.7 ns, duration_millis 14.3 -> 6.1,
  add_seconds 24.2 -> 15.7, instant_to_millis 13.4 -> 9.3, add_duration 24.3 -> 18.8,
  diff_nanos 26.3 -> 20.4, add 26.5 -> 22.1, day 34.9 -> 28.2.

## B-23: a boxed value into a typed native was a deopt cycle — 2026-12-20

Found by the `nat` sweep: every op taking a `Nat` read 160-250 ns. `MEZZE_TRACE_TTI=1
MEZZE_TRACE_COMPILATION=1` showed 237 deopts against 96 compilations and Truffle's "Deopt taken
too many times" at `CallNativeLL$unboxed` -> `expectLong`. Any boxed operand (variant payload,
`option::get_or`'s result) reaching a force-quickened, primitive-only typed op re-quickened into
the same unboxed form forever. Each such op now has a replacing `doBoxed(Object…)`:
`int::abs(option::get_or …)` 249 -> 1.2 ns, a `match` payload into `nat::to_int` 422 -> 15 ns.
`ForceQuickenedNativeOpsSettleTest` guards it. Lesson: a per-op row far above its neighbours
with the same body is a mechanism failure — trace it before optimising the op.

## nat, char — 2026-12-20

There is no Char literal, so the generator emits a top-level `mkchar { code }`
(`char::from_int`, its `None` arm never taken); a Nat is `option::get_or (nat::from_int x) 0n`.
Before B-23 every op taking a `Nat` read 160-250 ns (the deopt cycle); after it ~30; with
`nat_from_int` / `char_from_int` typed (`LO`, the only two hot generic natives the census found
there) nat ops are 6.9-7.6 ns and char predicates 7.5-8 ns — most of which is building the
argument (nat from_int alone 6.8 ns, char from_int 8.7). After this batch the census over
natops / charops finds NO native left on the generic call, harness included.

**Census, all 23 swept cases, 2026-12-20 (after the codec batch): zero natives called per element
through the generic `CallNativeScalar`.** The datetime re-sweep after its typed core moved 29 rows
1.3-2.8x (e.g. add_seconds 31.5 -> 13.0 ns, abs_duration 23.6 -> 8.5). The last six (date/time
encode/decode, zone_of) gained little (<= 10%): their own work dominates.

## Re-sweep of the 15 older cases — 2026-12-20

After B-23 and the typed batches: 452 converged rows, 43 moved > 1.3x faster (fracops 17;
sorted_set symmetric_difference 54x, list is_sorted 20x, sorted_map map_values 15x, float clamp
14x …), **no regression**. The ten apparently-slower rows were: REGIME (sub-µs rows committed
at 43 200 reps against the re-sweep's 7 200 — a kernel's ps falls as reps rise), noise, or
BIMODAL JIT outcomes — `deque::index_of` reads 2.5k or 4.8k per run, and a build of cd297a136
(where the row was recorded) does the same (7/10 runs slow vs 9/10 now). The committed 2 575
was a fast-mode run. OPEN: why native-HOF callback kernels (deque for_each / index_of,
str to_camel_case) settle in one of two modes 1.5-1.9x apart.

## mutation — 2026-12-20

The generator takes a module PATH (`effects/mutation`) and, for this module, makes every kernel
one `perform LocalMut` per pass with its cells built inside it (the hermetic rule keeps a cell in
its perform). 117 kernels, 93 converged. Int / Float / Bool cells: 0.52-0.66 ns a call (read,
write, incr) — at the floor. The census found 31 natives on the generic call per element; with
five new three-operand shapes (OLLB OLOB OOOO OLLO OLOO) all are typed: swap 7.3 -> 3.7 ns,
set 7.3 -> 5.0, push 7.3 -> 5.7, map_get 52 -> 42, map_put 46 -> 38. Reading the rest:
collection-cell rows INCLUDE the per-pass copy that builds the cell (`map_size`, O(1), reads
24 ns and `set_size` 22 — that is the copy), so `map_get` is ~18 ns of its 42. `fill` 2.2 µs and
`seq_with_capacity` 1.5 µs a call are O(n) over 20 000 slots — 0.11 ns a slot, bandwidth.
(A first reading of those two as "ms" and "110 ns an element" mistook ps for ns.)

## atom, stm — and the record-ABI blind spot — 2026-12-20

The generator's PERFORMERS table runs every pass of a module that needs one inside it:
`LocalMut` (mutation), `LoomAsync` (atom), `OptimisticSTM` (stm — a pass is ONE transaction);
cells (Atom, TVar, TMVar, TQueue, TBQueue) are built inside. STM ops that retry in a per-element
loop (take from an empty TMVar, read an empty queue, a false `check`, …) are not generated.

**The first census could not see record-ABI natives.** It counted `CallNativeScalar` only;
`atom::deref` (7.7 ns) went through `CallNativeRecord` — a boundary that builds a `MezzeRecord`
of the arguments per call. `NativeCallCensus` now counts both (`rec:<name>`). Over every case:
53 natives per element on a generic path, 52 record-ABI — datetime getters / zone_utc / format,
stm_read / stm_write / tvar_new / tvar_deref, the atom ops, 20 mutation conversions, parsers.
Batch 1 (`ConcurrencyOps.kt`: TVar / STM / Atom to scalar ABI + typed): atom deref 7.7 -> 2.8 ns,
stm deref 10.2 -> 3.3, tvar 17.5 -> 9.0, write_tqueue 66.6 -> 42.4, try_read_tqueue 86 -> 56.
Remaining: datetime getters, mutation conversions, parsers, atom reset/swap (need a call node).

**Batch 2 (datetime) + B-24, 2026-12-20.** New typed shapes `Z` (no operands) and `OOL`; the
getters, format/parse and zone natives declared scalar-ABI and typed. Record path -> typed:
day 26.5 -> 12.1 ns, hour 23.1 -> 8.6, year 24.1 -> 11.4, zone_id 9.7 -> 3.7, zone_offset_at
19.9 -> 9.4, format 128 -> 117. B-24: every ZERO-parameter native had run on the record ABI
because `isScalarABI` was derived from the arg kinds (see known-bugs.md).

**Batches 3-4, 2026-12-20.** Scalar-cell conversions (`int/float/bool/string/char` to/from
Mut, `string_with_capacity`) and the parsers (`float/nat/char from_string`, `nat_from_float`)
declared scalar-ABI and typed. Int/Float/Bool cells: 8.4-8.9 -> 0.53-0.55 ns (the cell is
scalar-replaced — at the harness floor). string_to_mut 25.1 -> 16.7 (it read 53 inlined: the
String conversions stay behind a boundary), string_to_immut 16.0 -> 7.4, char_to_mut 13.4 -> 6.3,
parsers 1.3-2x (nat from_float 16.6 -> 8.1, float from_str 40.2 -> 30.2). Left on the record
path on purpose: the collection conversions (an O(n) copy dominates) and bool_to_mut (no B->O
shape).

**What the census leaves on a generic path after batches 1-4 (2026-12-20), and why.** 19 natives
per element, every one on purpose: the collection to/from-Mut conversions (an O(n) copy
dominates); `bool_to_mut` (no B->O shape); atom `reset` / `swap` / `swap_with` (they call guest
watchers and need a call node), `cas` (three objects to a Bool, no shape), `new_validated`,
`remove_watch`; `mut_seq_sort_by` (a guest comparator); and `list_empty`. Declaring `list_empty`
measured stm `tqueue` 14.3 -> 10.4 ns, but `empty` is a fuser op name and
`SeqOpsFusionGuardTest` forbids declaring any native that shares one (a scalar-ABI declaration
makes ChainCanonicalizer's guards refuse the chain silently) — the guard wins over 4 ns.


## channel, mutex, semaphore, waitgroup, latch — 2026-12-20

LoomAsync performer per pass; the primitive built per pass. Ops that block, retry or raise in a
per-element loop (recv on empty, unlock unheld, await a positive latch, done below zero) and ops
with an OPEN effect row (`channel::send`, `with_lock` — no single performer closes `...`) are not
generated. 22 converged at 8.5-18 ns a call (mutex lock 14.9, semaphore acquire 14.6, latch
count_down 11.7, channel try_send 23.1; `chan_bounded` 1.66 µs — it allocates the buffer). Java
uncontended: ReentrantLock lock/unlock ~15-20 ns, Semaphore acquire ~10, CountDownLatch
countDown ~5. ALL 23 natives are record-ABI (census) — next batch.

**Batch 5 (async primitives), 2026-12-20.** The 21 record-ABI natives of channel / mutex /
semaphore / waitgroup / latch declared scalar-ABI with typed shapes (`ConcurrencyOps`); each
record method now delegates to an operand-taking `…T` method holding its original body, so the
blocking ones still park through `TaskMachine.waitOnQueue` exactly as before. mutex lock
14.9 -> 5.8 ns, semaphore acquire 14.6 -> 5.0, waitgroup add 16.4 -> 3.3, latch count_down
11.7 -> 3.8, channel try_send 23.1 -> 11.0, is_closed 9.7 -> 2.4 — now under Java's
uncontended ReentrantLock (~15-20 ns lock+unlock).


## math trig / core, random — and the effect churn oscillation — 2026-12-20

trig and math core are at Java Math cost (sin/cos 6.3 ns, sqrt 1.8, floor 0.8, pow 9.3) with
nothing on a generic call. random drew 82-300 ns a call — against 3.6-4.4 in
`bench/cases/random_cost`. The difference is the shape: one `perform SeededRandom` per pass of
20 000 draws instead of one around the whole program (same loop: 98 ns against 5.2). The trace
showed `effect-stable-…` invalidated every few passes: an effect that churned past
`CHURN_LIMIT` is FORGIVEN after 65 536 quiet lookups and the next per-batch install churns it
straight back — invalidate, deopt, recompile, forever. `StabilityAssumption.MAX_RECOVERIES` (3)
stops forgiving an effect that keeps doing that: 98 -> 40 ns. The remaining 40 is the churned
dispatch tier itself, 8x the stable one — the next lever (a handler installed per request in a
server is this shape).

**Then the churned tier itself (2026-12-20).** After the cap the per-batch draw sat at 40 ns: the
churned tier (`doCachedShared`) caches ONE handler RECORD and compares by identity, and
`perform SeededRandom { seed }` builds a new record per install — so every batch missed, the DSL
ran out of instances and fell to `doGeneric`. `doCachedByImpl` caches the performer's SHAPE and
the op's CallTarget and reads the closure values (the seed) from the handler this call resolves:
40 -> 16 ns. `PerformerConfigPerBatchTest` alternates two seeds over 40 per-batch installs and
fails if any batch answers from another batch's config (verified with a planted stale read).
Left: 16 vs 5.2 — the boundaried `resolveHandler` per call.

**Negative, 2026-12-20: inlining the churned tier's memo hit.** A boundary-free
`peekMemoFast` (volatile owner pair + `Thread.currentThread()` + the four-field memo compare)
in front of the boundaried `resolveHandler` measured 16.2 -> 15.5 ns on the per-batch draw loop
and nothing on `random_int` (14.4 -> 14.8). The boundary is not the 16-vs-5 gap; reverted. What
the stable tier has and this one lacks is constant closure values (the handler's record is a
compilation constant there) — not pursued further for now.

## json — 2026-12-20

`bench/cases/jsonsurface` (100 objects, 2 293 chars) was unchanged since November: to_str 4.8 µs,
parse 9.0. JFR put about a third of a parse in `ShapeCache.getOrCreateAllObjects` —
`parseObject` built every object MEMBER with `MezzeRecord.fromFields(KEY_VALUE_FIELDS, …)`,
which looks the constant `{key, value}` shape up again by hashing and comparing the name list.
Resolved once (`MezzeRecord.ofShape`): parse 9.0 -> 6.0 µs (2.6 ns a char). to_str: Seqs walked in place (no copy per array / object) and canonical members read by
index — 4.74 -> 4.15 µs (to_bytes 4.54 -> 3.92); the rest is spread over writing. The records are
identical (same cached shape object), so the 300 JSON / codec tests cover it. Follow-up: the
HTTP / WebSocket servers build per-request records with `fromFields(new String[]{…})` — one such
lookup per request.

**Derived codecs vs hand-written, 2026-12-20.** Encode (`codec-vs-handwritten`, 400 000 encodes of
20 rows) and decode (`codec-decode`) now run at parity with the hand-written versions, same
output asserted — the 15.5% W-P1 measured on encode is gone. `codec-decode` had bit-rotted on
the `LocalDisk -> LocalFileSystem` rename and is fixed.

## async core — 2026-12-20

Generated with a SETTLED promise cell under LoomAsync: 11 of 78 ops (41 have an open effect row —
spawn / run / scope, covered by the dedicated cases — and 10 need a CancellationToken). Every
promise native was record-ABI; batch 6 (`ConcurrencyOps`, `AsyncNatives.*T`) typed them:
promise_eq 14.4 -> 0.58 ns (identity compare, inline), await on a settled promise 15.8 -> 8.8,
try_await 17.7 -> 9.3, is_* ~16 -> ~8, promise_of 16.7 -> 10.4. `yield_now` reads 559 ns —
`Async.park` on Loom, the suspend area, parked by decision.

**OOOB / OLB (2026-12-20).** Two more shapes for two census leftovers: atom compare_and_set
20.3 -> 4.8 ns (lock-free retry loops), waitgroup wait_timeout 16.8 -> 3.9. Left on a generic
path on purpose: collection Mut conversions (O(n) copy), bool_to_mut, atom reset / swap /
swap_with (guest watchers need a call node), new_validated, remove_watch, mut_seq_sort_by,
list_empty (fusion-guard name).


**seq::compare — design check, deferred (2026-12-20).** The pair-scan rewrite reuses the call's
own lambda (`equals` -> `All(zip, eq)`). `compare` needs the FIRST NON-ZERO `cmp`, and every
short-circuit sink (`ANY` / `ALL` / `FIND` / `FIND_INDEX` / `NONE`) takes a Bool predicate:
either mint `{a, b} -> cmp(a, b) != 0` (no rewrite mints a FunctionIR today) and read that pair's
result back, or add an Int-returning short-circuit kind through `classifyPredicateMode` and the
loop emitter. Multi-hour emitter work for one op at ~16.7 ns/elem — deferred.
**The cheap half, done 2026-12-21:** `compareSeqs` (and `binarySearchBy`) called the comparator through
`callNode.call` with an `{a, b}` record per element (`prepareArgsComparator`); through `ScalarCall`
like the other comparator natives: 15.5 -> 11.9 ns an element, old binary vs new, same kernel. The rest
is the callback itself (two `<` through the Ord dictionary per element) — the fused-sink design above is
what removes it, still deferred.

## time — 2026-12-20

`now` 30 ns, `current_*` 32-36 ns (Java `Instant.now` ~25-40 ns). The census put `instant_now` /
`duration_monotonic` (zero-parameter, scalar since B-24) on the generic scalar call; with the `Z`
shape the getters moved 3-8% — the clock read and the zoned field extraction are the cost.

## log, sample, agent — 2026-12-21

log under `QuietConsole` (the dispatch without terminal I/O): 9.5-16.7 ns a call — the Log effect
through the churned tier (one perform per pass) plus a no-op. sample under `SeededSample`: 9-19 ns,
`scripted` 52 (record-ABI `scripted_next`). agent under LoomAsync: deref 8.6, has_error 8.9,
agent 22.9, send 166 (it schedules async work); all seven agent natives record-ABI.
Then typed (OO/OOO, boundaried `…T` bodies): deref 8.6 -> 2.9, has_error 8.9 -> 3.1, agent_error
8.3 -> 3.1, restart 18.4 -> 7.9, agent 22.9 -> 14.5. `await_agent` (blocks) and `send` (schedules
the callback) stay record-ABI.
sample `scripted` 51.6 -> 16.8 ns: the per-call `key + "/" + op` string key became a `Cursor(key, op)`
record (51.6 -> 20.4 on the generic scalar path) and `scripted_next` went typed OLLO (-> 16.8).

## filesystem — 2026-12-21

Generated (`effects/filesystem`, performer `MemoryDisk` + `MemoryFileSystem`: a fresh in-memory disk per
pass, so the row is the FileSystem dispatch, the MemoryDisk hop and the native, no I/O). 14 kernels;
`lines`, `watch`, `with_lines`, `with_read`, `with_write` skipped (open effect row). Stat-shaped ops
(`exists`, `is_file`, `is_directory`, `file_size`; `read_text`/`delete_recursive` on a missing path) 80-89
ns; `write_text` 228, `append_*` 274-285, `create_exclusive` 225, `create_directories` 448,
`write_text_mkdirs` 425, `ensure_directory` 561. The census: every `__native_memfs_*` is record-ABI, and
the bodies rebuild the result (`getOrCreateTag` + `fromFields`) and `"/" + path` per call — not chased: on
`LocalFileSystem` the syscall is microseconds, and the memory disk is a test backend.
ARTEFACT, retracted before recording: the first generation passed a 20 000-char path and a 20 KB payload
(non-scalar mode), so `append_bytes` grew one file quadratically and both it and `create_exclusive`
TIMED OUT. The generator now builds a 1-byte payload for this module (`SCALAR_BYTES`).
Small n is warm-up dominated (~1 µs a call at n = 2 000); writes reach ~500 ns at n = 200 000 (map growth).

jvm: not generated — no synthesisable `JvmForeign` consumer; `bench/cases/polyglot_jvm` (34 ledger rows)
already prices the interop surface.

## http (pure URL / routing helpers) — 2026-12-21

Generated (`effects/http`, the 7 pure ops only; the rest perform `HttpClient` / `FileStreaming`). Inputs
are realistic, from the generator's new `FIELD_OVERRIDES`: `/users/<x>/posts?page=2&e=1&tag=a&tag=b`
(a URL op fed `"123"` prices the degenerate no-path, no-query case). Rows include building the URL (two
concats + to_str). path_of 48 ns, query_of 51, segments 97, match_path 437, query_params 687,
query_param 827, query_all 836. **`segments` crashed in every built app (B-25, fixed).** The query ops
build the WHOLE parameter map (every key and value percent-decoded, a Map insert each) to read one name;
the census also shows `string_substring` / `string_index_of` on the generic `CallNativeScalar` (17
StringOps natives are declared scalar with no typed handler — the strops kernels call each once per
pass, so the earlier census never saw them) and `url_decode_component` record-ABI. Next.
Then (same day): `query_param` / `query_all` no longer build the map — one walk of the `k=v` pairs,
decoding a value only for a matching key, `query_param` stopping at the first (`seq::find`):
query_param 827 -> 277 ns, query_all 836 -> 277. And the 15 scalar-declared string natives with no
typed handler got one (substring OLLO, index_of / last_index_of OOO, contains / starts / ends OOB,
case / trim / reverse OO, replace / replace_all OOOO, repeat OLO; boundaried, A/B by
`MEZZE_NO_TYPED_STR`), plus `url_encode/decode_component` declared scalar and typed: query_param
277 -> 218, query_all 277 -> 240, query_params 687 -> 558. Net query_param 3.8x, query_all 3.5x.
strops per-character rows unchanged (they call each op once per pass, so its ABI is noise there);
match_path flat at ~445 (it re-`prepare`s the pattern every call — the route table prepares once).

**atom reset / swap typed (2026-12-21).** Left record-ABI because watchers and swap's `f` are guest
calls that "need a call node"; behind the native's boundary the record path's IndirectCallNode is a
runtime call anyway, so `IndirectCallNode.getUncached()` serves. Same build, A/B by
`MEZZE_NO_TYPED_ATOM2`: reset 6.4 -> 5.0 ns, swap 30.3 -> 27.5 (the guest call dominates swap);
deref control 2.87 / 2.83. (The 17.9 / 38.6 in the first atom sweep were an older build.) A new
AtomModuleTest checks a watcher actually runs on both paths — the old watch test's watcher was a
no-op and could not tell.

## The bimodal native-HOF callback kernels are a PROCESS-LAYOUT effect (2026-12-21)

`deque::index_of` (dequeops k27) reads ~2.5k or ~4.8k ps/elem per run, `str::to_camel_case` (strops
k20) 2.2k or 3.6k; `deque::for_each` (k19) is steady. Probed with interleaved runs of one binary:

- Compile policy is NOT it. Truffle's default tier thresholds (400 / 10 000) or LastTier 1 000 instead
  of the app's 16 / 100: still bimodal. `MEZZE_ENGINE_OPTS="engine.MultiTier=false"`: still slow.
- What flips it is the process ENVIRONMENT. Any `MEZZE_JAVA_OPTS` — `-Dpolyglot.engine.MultiTier=false`,
  `-Dmezze.noop=1`, or set but EMPTY (identical java command line) — ran fast 16/16 in interleaved
  batches where the bare launcher was slow 4-6 of 6-8. Nothing reads that variable (it appears only in
  error text). Unrelated variables of 8-40-char names stay bimodal; `MEZZE_JAVA_OPTZ=` 4/5 fast,
  `MEZZE_A=` 3/5, `JAVA_OPTS=` 0/5. Traced runs (`-Dpolyglot.engine.Trace*`) were all fast for the same
  reason — tracing could not observe the slow mode.
- So it is layout (environment bytes move the initial stack and everything placed relative to it), the
  "wrong data without doing anything obviously wrong" effect — not a Mezze compile or profile decision.
  No `perf` on this host to name the micro-architectural cause; not pursued further.

CONSEQUENCE FOR MEASURING: min-of-N picks the fast mode, which is why the ledger's min rows are mostly
the 2.5k; a single-run A/B on one of these kernels can read 1.9x either way. Hold the environment fixed
across an A/B and take the min, or interleave.

## Closed with a reason, 2026-12-21

- **Churned effect tier, 16 vs 5.2 ns.** The stable tier folds the handler record's closure values as
  compilation constants; a per-batch performer's config cannot be one. Inlining the memo hit measured
  ~4% (reverted earlier). Inherent to the shape. (2026-12-21, later: a handler that is the SAME record on every install —
  `perform Ticks {} in` per call — no longer churns at all, 3 051 -> 533 ps; see iter-with-effects.md. A
  config record built per install is still this case.)
- **HttpServer / Ws per-request `fromFields`.** One cached shape lookup (a 2-6-name list hash) per
  record, ~20 ns, three records a request: ~60 ns of a multi-µs request. Below 1%; left.
- **Records steps 2-3** (a wrapper for a non-generic top-level loop also taken as a value; per-shape
  copies for call sites passing different field sets). Real compiler work for shapes no measured case
  has needed yet; step 1 (the common shape, 3 280 -> 426 ps) stays the landed part.

**http, the builders (2026-12-21, later).** The generator now builds `Request` (`http::request { url }`
from the element), `Response` (`response_status`) and `Method`, and reads results back through
`r.url` / `r.status`: 47 pure kernels (was 7). The first sweep crashed 13 of them — **B-26**, a
precompiled stdlib function split by the closed-world ParamScalarizer (fixed). After the fix: request
and response constructors 21-26 ns (one record + `map::empty`), `with_*` 30-60 ns (a record copy +
a header insert), `with_basic` 97 (base64), `with_query` 168, `body_json` 103 (a JSON parse of a
short body), `is_*` / `get_header` a few ns over the constructor they are fed. `no_content` takes no
argument and is hoisted (unconverged, as every zero-argument row).

## async, regenerated — 2026-12-21

25 kernels (was 11). The generator now (a) generates open-row ops in performer modules with the pass
annotated `{} -> Int <*>` (closes the row variable the performer leaves; unannotated it leaked to the
entry, V0514), (b) builds thunks `{} -> x` (spawn / run / go / with_timeout), (c) calls a COLLECTION op
once per pass in a performer module (per element it was O(n^2) a pass; mutation keeps its committed
shape), (d) skips `park` / `park_until` (wait forever / x ms) and `spawn_task` (needs a cont-capable
perform — a scheduler — and says so; by design). Converged at n = 2 000 under LoomAsync: yield_now 557 ns
(RETRACTED: first recorded as 0.41 ns "a no-op" — the generator had moved this ZERO-argument op out of the
per-element loop, so the row was one call per pass divided by n; fixed, `if fields and …`), promise_eq/neq 0.59, is_* 9-10 ns, promise_of / settled_result 13.7, await
26, try_await 29, with_timeout 76. Every op that SPAWNS (run, go, try_join*, map_ok, par_*,
*_concurrent) timed out in the runner (it raises reps to >= 1 000, i.e. millions of spawns a pass, and
spawn cost grows with live tasks — `project_async_spawn_perf_ceiling`): direct runs, n = 2 000, 10 reps,
min of 3, recorded as `*_direct` — 7.4-16 µs per spawned element (run 7.4, try_join 10.9, map_ok 15.9).
Not converged and not chased here: spawn cost is the continuations worktree's E-backlog item, and the
par_* family is parallel, which the user paused. Census: `__native_async_spawn_tracked` record-ABI per
spawn (one boundary among µs of work). The first n = 20 000 sweep was contaminated — `run-opbench.py`
RESUMES an existing tsv, and the old 11-kernel numbering differed: rename the scratch tsv whenever a
case is regenerated.

**Regenerated with the new generator (2026-12-21).** One op each: channel `send` 106 ns, mutex
`with_lock` 25, semaphore `with_permit` 25 (the `_n` semaphore ops still time out: `n = x` permits, as
before). stm (`atomically` also performs Async — the annotated pass does not close it) and sample
(`list_of`'s kernel leaves SeededSample nothing to handle, V0510) did not build and stay as committed;
time, waitgroup, log, agent, atom, latch regenerate identically. atom's other 10 ops need a
`ValidatedAtom`, which the generator cannot build.

## env, args, cwd, os, process, reader, noop — 2026-12-21

Generated, each under its system performer (one effect dispatch + one system read a call): process
`pid` 8.4 ns, os `name` / `version` / `arch` 9.3-10.4, cwd `path` 9.7, reader `ask` 13.7 (the config
read through `WithReader { val }`), args `argv` 15, env `lookup` 30 (a `System.getenv`), env `all` 1.7 µs
(the whole environment as a list, every call). noop is hoisted (no argument, unconverged). The census:
every `__native_env_*` is record-ABI — ~3-5 ns of each row; left, nothing here is per-element hot.
Not generated, on purpose: `early_return` / `exception` / `condition` (abort-based — abort perf is the
user's last item), `stdin` / `signal` (block), `process::exit`.

**atom, the validated half (2026-12-21).** The generator builds a `ValidatedAtom` (a `vatom {}` helper:
`atom_validated` answers a Result, and with no unwrap the Err arm retries — never taken): 15 kernels (was
8). Validated vs plain: reset 39.8 vs 4.6 ns, swap 72 vs 28.5, swap_with 72 vs 47, get_and_swap 75,
atom_validated 58; deref / cas identical. Typed like reset / swap (record wrapper + `*T` + shared
`*Body`, uncached IndirectCallNode), same-build A/B by `MEZZE_NO_TYPED_ATOM2`: swap_with 34.7 -> 30.7
(-12%), reset_validated 34.0 -> 32.0, swap_validated / get_and_swap / swap_with_validated within noise.
The cost is the GUEST validator call (a `{val}` record + an indirect call per check) and the Result —
not the native ABI. Closing it means calling the validator from a call node the compiler can inline,
which needs the validator to be a BDSL-visible operand: structural, not done.

## codecs: url, query, json — 2026-12-21

Generated with realistic inputs (`FIELD_OVERRIDES`: a URL with an escape, a query and a fragment; a
small JSON object whose `id` is the element; three query pairs). Rows include ~45 ns of building the
input. url `parse` 502 ns (`java.net.URI` underneath — Java's own cost), `url_decode_component` 188
(`URLDecoder`), query `parse_pairs` 374, json `parse` (Bytes) 214 / `parse_str` 218 — at Jackson's level
for a small object. `url_encode_component` 330 -> 234: it was `URLEncoder` (form encoding) then three
`replace` passes to undo the form rules — four scans and copies; now one RFC 3986 pass that returns the
input when nothing needs escaping (`UrlEncodeComponentTest` holds it to the old composition over 5 000
random strings). `codec/core` is NOT generated: its case name collides with math `coreops` (the
generator overwrote it once; restored).

## The collection / core-type leftovers — 2026-12-21

The generator now builds callbacks returning `{}` / `Option` / `Result` and the `{acc, k, v}` folder,
reads `{ pass, fail }` / `{ l, r }` / `{ fsts, snds }` / `{ start, end }` results through their first
field, and passes a `Char` outside scalar mode. 37 ops that were skipped go to `<module>ops2` cases
(`GEN_CASE_SUFFIX=2`) so the committed cases keep their kernel numbers and ledger rows. Per element of
20 000: option / result `fold`, `if_*`, `flat_map` 2-6 ns; iter `for_each` 2.5; list `equal_range` /
`span` / `split_at` 6-12, `partition` 14; deque 8-17; set `collect_*` / `filter_map` / `from_iter` /
`partition` 9-39; sorted_set 8-26; map `fold` 4.8, `from_iter` 64, `partition` 45; sorted_map `fold` 9.9,
`from_iter` 71; bytes `to_str` 0.2 (an invalid-UTF-8 Err). str `pad_left` / `pad_right` time out — the
kernel's artefact (scalar mode feeds `len = x`, so the padding grows with n). list `unzip` needs a pairs
list and is not generated.

**sorted_map `partition` 241 -> 9.1 ns an entry (26x).** Each entry went through `putObject`, an ordered
insert, although the entries arrive in order and unique; `filter` already built its survivors with
`MezzeSortedMap.ofSorted` (no comparison). Both halves now do; `range` too (same loop). Old binary vs new,
same kernel; the 446 sorted-collection tests and the gates green.
datetime leftovers (ops2): `decompose` 55 ns, `compose` 157 (its DateTime input is a `decompose`, so
~100 of its own), test clock `at` 12.6, `monotonic` 26.8, `now` / `set` 30, `advance` 36.8. sorted_map
`head_map` / `tail_map` / `sub_map` now build through `ofSorted` too (the same in-order loop as
`partition`); `merge` / `merge_with` still insert one by one but nothing in the stdlib calls them.
trig leftovers (written `pub let f = { n: Float } -> …`, which the generator's signature parser does not
read — `EXTRA_SIGS` gives their types by hand): `sinh` / `cosh` / `tanh` 11.7-11.9 ns (Java's `Math.cosh`
is ~10), `degrees_to_radians` / `radians_to_degrees` 0.84-0.87 (one multiply over the harness). Ledger
groups renamed to the MODULE name `perf-status.py` keys on: `math_core` -> `core`, `codec_url` -> `url`,
`codec_json` -> `json`, `codec_query` -> `query` (their rows were not counted as numbered).
The same change for every seq native still calling a callback with a record per element (only those
the fuser does not already take — `take_while` / `min_by` / `for_each` are sub-ns fused rows): old binary
vs new, `zip_with` 23.8 -> 13.9 ns an element, `dedup_by` 31.8 -> 21.8, `fill_with` 12.8 -> 8.9,
`group_consecutive_by` 50.4 -> 41.2 (`zip_with` now receives the call node).

## Real I/O — 2026-12-21

USER: "use real io for benchmarks too". Four cases do the I/O a program pays, each beside the same I/O
from Java (`bench/java/IoBaseline.java`, run capped like the Mezze side):
`filesystemopsio` (generated, `GEN_IO=1`: `LocalFileSystem` on `.fsio/<x>` on disk — the in-memory
`filesystemops` stays as the dispatch-only row), `dbio` (`SqliteDb` on a file), `netio` (a loopback
echo server in the same process, `NativeTcp` / `NativeTcpServer` under LoomAsync), `httpio` (Helidon on
127.0.0.1 + the Simple / Pooled clients). Warm (20-30 reps), min over passes, Mezze vs Java:

| | Mezze | Java | |
|---|---|---|---|
| fs write_text | 21.7 µs | 21.2 | 1.0x |
| fs read_text | 4.5 | 4.1 | 1.1x |
| fs append_text | 5.3 | 4.7 | 1.1x |
| fs exists (file present) | 1.3 | 0.9-1.0 (`Files.exists`), 1.07 (`readAttributes`) | ~1.2x of the same stat |
| sqlite insert, one tx | 22.0 | 14.9 | 1.5x |
| sqlite point select | 9.6 | 6.7 | 1.4x |
| sqlite select all, a row | 0.63 | 0.45 | 1.4x |
| tcp round trip | 28.6 | 24.5 | 1.2x |
| tcp connect + round trip | 89-101 | 66-70 | 1.4x |
| http GET (Helidon vs JDK server) | 75-139 | 60-108 | ~1.25x, different servers |

LESSONS. (1) The first pass used 5 reps and read fs `exists` 3.8 µs / `read_text` 13.2 against Java's
0.9 / 5.0: warm-up. At 50 reps they are 1.29 / 4.67 — parity with the same calls from Java. (2) Kernel ORDER
matters on a real disk: run after `delete_recursive`, `exists` prices the missing-file path — 4.7 µs,
because `Files.readAttributes` throws `NoSuchFileException` and filling its stack trace under the
interpreter's deep stack costs ~2x Java's own throw (2.2); `Files.exists` (no throw) is 1.1. Avoiding the
throw would add an `access` call to every PRESENT file, so it is left. (3) The box was noisy (other
sessions): the same kernel moved up to 2x between passes; the table is the minimum, ±20%.
`DbNatives.dbValue` now reads each cell once (it fetched it twice: `getObject`, then `getLong` /
`getDouble`) with the constructor tags cached: select all 0.68-0.81 -> 0.63-0.71 µs a row, same-day A/B.
**Negative, 2026-12-21: a prepared-statement cache in `DbNatives`.** The Java comparand reuses one
`PreparedStatement`, Mezze prepared per call, so a per-connection LRU cache (32, by SQL text,
`clearParameters` on reuse) looked like the 1.5x. Same-day A/B: point select 10.0 -> 14.3 µs (WORSE),
insert-in-tx 22.1 -> 22.1. Preparing is not where the gap is; reverted. The remaining 1.4-1.5x is
elsewhere on the path (the `Query` record and its params seq built in Mezze, the record-ABI natives,
`readRows`' `Rows` record) — not measured apart yet.
**Where the SQLite ratio is, measured.** `dbio` k5 runs the same point-select `lookup` under `MockDb`: the
whole Mezze side (the `Query` record, `bind`, the Db dispatch, the `value_at` match) is **0.11 µs** of the
8-10 µs. A JFR profile of k2 (`settings=profile`) has SQLite's own `NativeDB.step` as the dominant non-compile
frame; `DbNatives.readRows` / `dbQuery` appear in a handful of samples. That run read 8.1 µs against Java's
6.7 (1.2x) — within the pass-to-pass spread on this box. Nothing Mezze-side worth chasing; left.
**TCP connect, made fair.** The Java comparand connected with `new Socket(addr, port)`; Mezze's `NativeTcp`
sets `tcpNoDelay` and connects WITH the config's 10 s timeout, which `NioSocketImpl` does non-blocking +
poll. Java k6 now does the same: Mezze 93 µs vs Java 70 (1.3x, both runs). The remaining ~22 µs is
server-side per connection — Mezze's `serve_on` spawns a `LoomAsync` task per accept (spawn is ~8 µs,
the continuations worktree's E-backlog item); the Java server starts a bare virtual thread. Recorded,
not chased here.
**HTTP, made fair.** `bench/java/HelidonBaseline.java` drives the SAME stack Mezze runs — a Helidon
WebServer on 127.0.0.1 with tcpNoDelay and one reused Helidon WebClient with a read timeout — from Java
(compiled against the built `httpio` jar). Warm (60 reps): Mezze pooled GET 55-62 µs vs Java+Helidon 49
(1.13-1.25x). At 20 reps the same pair read 143 vs 52 — HTTP warms slowly (Helidon's paths plus the
handler's dispatch into the Truffle context), so every HTTP row here needs >= 40 reps. JFR (warm): Helidon's
own request handling dominates; the Mezze-side frames are the per-request header conversion
(`MezzeMap.fromJavaMap` / `fromEntries`) and `requestRecord`, a few samples each.
**`exists` on a missing file 4.56 -> 0.79 µs (5.8x; Java's `Files.exists` is 1.1).** The stat native read
attributes with `Files.readAttributes`, which THROWS `NoSuchFileException` for a missing path — and filling
its stack trace under the interpreter's deep stack is what cost. `FileSystemProvider.readAttributesIfExists`
(JDK 20+) answers null instead, with the same single stat: present files unchanged (1.26-1.31 vs
1.30-1.34). Old binary vs new; the 107 filesystem tests and the gates green; native clean through [6/8].

## Exceptions on expected-failure paths — 2026-12-21

A JDK exception thrown and caught for an EXPECTED outcome fills its stack trace under the interpreter's
deep stack — several µs, and 30-40x the success path. Two such paths fixed:
- fs `stat` (`exists` and friends) on a missing file: `readAttributesIfExists` instead of a thrown
  `NoSuchFileException` — 4.56 -> 0.79 µs (above).
- `int::from_str` / `nat::from_str` / `float::from_str` on invalid input: a syntax pre-check refuses what
  cannot parse before `Long.parseLong` / `Double.parseDouble` throw — int 2.9 µs -> 67-74 ns, float 3.0 µs ->
  48-99 ns (a probe parsing `"x<n>"`). The VALID path is unchanged — a valid-only probe, old and new behind a
  temporary toggle in one build, read 25-31 vs 22-28 ns; a mixed probe had shown valid parsing "slower",
  which was the invalid kernels' warm-up changing what the shared fold compiled to. `ParseOrNullTest` holds
  both to the JDK over edge cases and 20 000 random strings.
LEFT, on purpose: the datetime / duration / zone decoders (`zone_of` invalid 3.06 µs) and malformed URL
decoding answer the JDK's own `e.getMessage()` in their errors — rebuilding those messages by hand is
fragile, and invalid input there is not a hot path the way number parsing is.

**Regression sweep, end of 2026-12-21** (fresh install at beb21b56e, cases rebuilt, min of 3, n = 20 000):
seq compare 12.4 ns (11.9 recorded), dedup_by 23.2 (21.8), fill_with 8.8 (8.9), group_consecutive_by 42.4
(41.2), zip_with 13.3 (13.9); sorted_map partition 9.3 (9.1); http query_all 240 (240), query_param 227
(218); url_encode_component 240 (234); atom reset 5.1 (5.0), swap 27.5 (27.5). All within ~6% — no
regression since the commits that set them.
