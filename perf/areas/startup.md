<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Startup and the native image

**Measured, documented, not optimised** — the numbers exist so that a claim about
startup can be checked.

| | |
|---|---|
| jar, launcher defaults | 820 ms |
| native binary | 78 ms, +-4% stable, 4.1x the jar in total time |
| native, `--native=full` | **19 ms**, peak ahead of the jar |

"Why can't we have both" — `--native=full` already is both.

## Open

- **168 ms of independent class init located and not landed**, for want of a
  quiet box to measure the parallelisation on.
- The jar floor is ~550 ms. Since feat/config the launcher adds NO CDS, heap cap
  or GC choice (only the options the runtime needs), and `MEZZE_JAVA_OPTS`
  APPENDS. CDS/GC tuning is now the app's own `jvm = [...]` in Mezze.toml — a
  startup measurement must state which options it ran with.
- Compile and typecheck time have no rows here at all.
