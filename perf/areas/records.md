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

- **`map::to_seq` builds a `{k, v}` record per entry**: 20 872 ps an entry,
  48.9x the map's own floor. The unboxing work above says that should be
  cheaper, so this is the first place to look for whether it reaches natives.
- `recordcost` prints ONE row with no argument — the same all-rows gap
  `asyncsurface`, `collfold` and `str_bench` have. Arity 5+, nested records and
  record UPDATE (`{ r | x = 1 }`) have no rows.
- Nothing measures allocation directly. The rule in use is to **count GC pauses,
  not nanoseconds** (`Pause Young` lines), and the count includes the build.
