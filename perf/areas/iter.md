<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Iter — the lazy abstraction

Per-operation costs: [datastructures/iter.md](../datastructures/iter.md). The
canonicalizer: [fusion](fusion.md). Effectful callbacks:
[iter-with-effects](iter-with-effects.md).

**Floor**: a fused `iter::fold` over a range is **65 ps/element** — the cheapest
per-element cost in the language, cheaper than any materialised collection's
walk.

## Where it stands

16 of 31 operations have a bench row, 14 have a number. Everything measured
sits between 1.0x and 10x of the floor except three rows:

| | ps/elem | vs floor |
|---|---|---|
| `fold` / `range` | 65 | 1.0x |
| `reduce` | 89 | 1.4x |
| `count` | 120 | 1.8x |
| `filter` / `map` | 131 / 133 | 2.0x |
| `any` / `find` / `all` | **74 / 75 / 94** | **1.1-1.4x — AT THE FLOOR** |
| `chain` | 540 | 8.3x |
| `enumerate` | 654 | 10.1x |
| `to_seq` | 1 719 | 26.4x |
| `flat_map` | **494** | **7.6x** |
| `zip` | **754** | **11.6x** |

**FOUR OF THESE ROWS WERE A MONTH STALE, and the error ran in one direction: they
all said the work was still open when the ledger had already closed it.**
`any`/`find`/`all` were 418-442 and are 74/75/94 (measured 2026-11-13 by the
`scsink` case) — short-circuit sinks now stop at the floor, which is where a sink
that exits early belongs. `flat_map` was 41 713 and is 494. `zip` was 73 284 and
is 754. `chain` is 540, not 554.

So the three biggest "open" multiples on this page — 1127x, 642x, 6.8x — were all
finished before this page was last read. Checked against `perf/coverage.tsv`
on 2026-12-14; the ledger is the source of truth and this table is a cache of it.

`to_seq` writes 5M longs into a growing builder, so 26x is work. The other two
are features that have not been built.

## Open

- **The cursors are unmeasured**: `cursor` and `cursor_next` are the PULL view
  over an iter — a second mechanism to the push walk, mutable position, not
  thread-safe — and no row touches either. They are also what a real `zip`
  would be built on.
- `unfold` is called in two benches with NO number. A previous session measured
  its ceiling at 6.5x where it had looked like 700x.
- `sum`, `take`, `take_while`, `drop`, `drop_while`, `for_each`, `first`,
  `last`, `once`, `empty`, `from_list`, `range_step`, `to_list` — 15 operations
  with no row. **`iter::sum` is unmeasured because the bench row called `sum`
  actually calls `iter::fold`.**
- Converting between iter and every other collection (`from_seq`, `from_list`,
  `to_seq`, `to_list`) is the boundary users cross most and only `to_seq` has a
  number.
