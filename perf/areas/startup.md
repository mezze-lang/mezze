<!-- Prose, not generated: this surface's work is not a list of
     operations. PERF-LOG.md has the full story of each line. -->

# Startup and the native image

Medians of 10 (jar) or 20 (native) runs after one warm-up, launcher defaults (no
CDS), main (f1514733a) against feat/native2 on top of it, built and measured in
one job on the same box, 2026-12-12:

| program | build | main | feat/native2 |
|---|---|---|---|
| hello | jar | 433 ms | 443 ms |
| hello | `--native` (quick) | 12 ms | 13 ms |
| hello | `--native=full` | — | 11 ms |
| web smoke, no WebSocket route¹ | jar | 1152 ms | 1122 ms |
| web smoke, no WebSocket route¹ | `--native` (quick) | 86 ms | **40 ms** |
| web smoke, no WebSocket route¹ | `--native=full` | — | **30 ms** |

¹ `fixtures/native-server-smoke` does not type-check on main at f1514733a (its
route list mixes a WebSocket route with HTTP ones: "Seq element … has type Routes
but seq expects Routes"), so both columns run it without the WebSocket route.

Both native builds run at the same speed: quick puts the app on the prebuilt
runtime and rebuilds in seconds; full has native-image build a runtime for this
app (~77 s) and gives an executable you can strip and sign.

## Where the native web smoke's start went

Timed inside the program (monotonic clock), quick build, before rebasing on
current main:

| step | before | after |
|---|---|---|
| runtime up + Helidon start/bind | ~5 ms | ~5 ms |
| first fetch / second fetch | ~3.5 / ~0.9 ms | same |
| SSE exchange | **~43 ms** | 1.7–2.3 ms |
| WebSocket echo | **~43 ms** | ~1.6 ms |
| server stop | ~0.2 ms | ~0.1 ms |

The two 43 ms steps were Nagle's algorithm meeting delayed ACK: Helidon leaves
TCP_NODELAY off, so each small streamed write waited for the previous one's ACK.
Every connection mez opens or accepts now sets it. That is the whole of this
branch's start-up change on top of main; main's own start-up work (the engine
built beside the app's loading, no stdlib snapshot in an app jar, decoding a
function at a time, Helidon warmed on its own thread) is in its history.

## The heap

A built app's launcher sets no heap cap or share of its own (no
`-XX:MaxRAMPercentage`, GC or young-generation tuning); the JVM's default
applies unless the app's `jvm`, `MEZZE_JAVA_OPTS` or `--jvm-opt` says
otherwise. A hello jar starts in a 7 MiB heap; below
that it prints the limit in force and where to raise it (`jvm` in Mezze.toml,
`MEZZE_JAVA_OPTS`) instead of a stack trace. Under ~4 MiB the JVM's own
launcher cannot open the jar, before any Mezze code runs.

## CDS is the app's to opt into

The launchers add no CDS archive. An app that wants one sets it in its own JVM
options, e.g. with JDK 25's AOT cache:

```toml
[[app]]
jvm = ["-XX:AOTCache=app.aot"]   # after one training run with -XX:AOTCacheOutput=app.aot
```

or a classic AppCDS archive (`-XX:SharedArchiveFile=app.jsa`, trained with
`-XX:ArchiveClassesAtExit=app.jsa`). `mez` never trains or ships one.

## Open

- Compile and typecheck time have no rows here at all.
