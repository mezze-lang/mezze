# Mezze

**A functional language with first-class effects, running on GraalVM.**

Write what a program *does* — the types keep up. Every function tells you what it
touches (files, network, failure, concurrency), and you never annotate one. Full
type safety, the performance of GraalVM, and the same program can ship as a native
binary or a polyglot JVM jar.

**[▶ Try it in your browser — mezze-lang.org](https://mezze-lang.org)** · nothing to install.

---

## A taste

Effects are first-class. A function's type says *what* it needs, never *which*
implementation answers — so the caller swaps a real client for a mock without
touching the function:

```mezze
use std::effects::log::{ Console, println }
use std::effects::http::{ request, SimpleHttpClient, MockHttpClient, mock_http_rules }

# weather says <HttpClient> in its type. It never says which client answers,
# so the caller below picks that, not weather.
let weather = { url } -> request { url }.send {}.text_or { def = "offline" }

let main = {} -> perform Console in do
  let url = "https://wttr.in/Amsterdam?format=3"

  # The real client. This one goes over the network.
  perform SimpleHttpClient in println { msg = weather { url } }

  # Same function, same url, no network at all.
  let rules = mock_http_rules {}.get { url = "**" }.text { body = "Amsterdam: Always raining" }
  perform MockHttpClient { rules } in println { msg = weather { url } }
```

Pattern matching is exhaustive — miss a case and it will not compile:

```mezze
type Status = | Queued, Shipped { days: Int }, Cancelled { why: Str } |

let describe = { order } -> match order.status is
  Queued               -> "$(order.id) waiting"
  Shipped { days = 0 } -> "$(order.id) arrives today"
  Shipped { days }     -> "$(order.id) arrives in $(days.to_str {}) days"
  Cancelled { why }    -> "$(order.id) cancelled: $(why)"
```

Abilities give shared behaviour to your own types — one method, any type:

```mezze
ability Summary for 'a where { summarize: { it: 'a } -> Str }

type Post = { user: Str, body: Str }
impl Summary for Post where { summarize = { it } -> "@$(it.user): $(it.body)" }
```

More — async & structured concurrency, method chaining, scoped exceptions — at
**[mezze-lang.org/taste](https://mezze-lang.org/taste)**, all runnable in the page.

---

## Why "Mezze"?

Mezze is a spread of small dishes, where the meal is the combination rather than
any one plate. A few simple constructs — records, variants, abilities, effects —
combine to cover what larger languages need dedicated features for. A parameter
list *is* a record; an ability and an effect are both named sets of operations,
written and read the same way — what differs is who supplies them and when. Learn
records well and most of the syntax follows.

---

## Getting started

The zero-install path is the **[browser playground](https://mezze-lang.org)**. To
build from source:

### With Nix + devenv (recommended)

The repo ships a [`devenv`](https://devenv.sh) shell with the exact GraalVM/JDK,
Kotlin and Node it needs:

```bash
git clone https://github.com/shrynx/funk-lang.git mezze
cd mezze
devenv shell        # toolchain: graalvm, gradle, just on PATH (direnv also auto-loads it)
just build          # build the compiler  (./gradlew :cli:installDist)
just mez --help     # run mez
```

`just` is the entry point for everything — run `just` to list all recipes.

### With Gradle directly

```bash
./gradlew :cli:installDist
export PATH="$PWD/cli/build/install/mez/bin:$PATH"
mez --help
```

### Your first program

```bash
mez init hello
cd hello
mez dev          # run it
```

…or run a single file: `mez exec app.mz`.

### Tab completion

The installer sets it up. By hand, add one line to your shell's config — it completes commands, options,
the apps in your `Mezze.toml`, error codes and toolchains:

```bash
eval "$(COMPLETE=zsh mez)"      # ~/.zshrc   (bash: COMPLETE=bash, in ~/.bashrc)
COMPLETE=fish mez | source      # ~/.config/fish/config.fish
```

### GraalVM & performance

`mez` runs on **any JDK 21+** out of the box (interpreter — great for `mez check`,
the LSP, `mez dev`, and everyday programs). **GraalVM** adds two things: the
Truffle **JIT** (much faster hot loops) and **`mez build --native`** (AOT
binaries). mez never installs a GraalVM for you — it detects the one you have and
degrades with a clear warning if it's missing or a different version. Bring your
own, however you like:

```bash
mez doctor        # what mez found + the exact install command for your setup
```

Point mez at a GraalVM with `MEZZE_GRAALVM_HOME` (it wins over `GRAALVM_HOME` /
`JAVA_HOME` / `PATH`). With Nix, set it to the store path in your shell:

```nix
# devenv.nix / flake.nix devShell
packages = [ pkgs.graalvm-ce ];
env.MEZZE_GRAALVM_HOME = "${pkgs.graalvm-ce}";   # immutable store path, GC-safe
```

`mez build --native=full` is the one command that *requires* a matching-line
GraalVM (with `native-image`); everything else runs degraded-but-working without
one. Add `--require-jit` / `--require-native` to make a missing capability a hard
failure in CI. Run any command with `--verbose` for full diagnostics and stack traces.

### Native builds: quick and full

`mez build --native` makes a standalone executable, one of two ways. Both run your
program at the same speed — the same runtime, Truffle JIT included.

- **quick** (the default, `--native` or `--native=quick`): your app on the
  standard prebuilt runtime that ships with the toolchain. Rebuilds in seconds
  and never runs native-image.
- **full** (`--native=full`): native-image builds a runtime just for this app
  (about 77 s). It takes native-image options, and the result is an ordinary
  native executable that can be stripped and code-signed like any other.

Pick one per app in Mezze.toml, `native = { build = "full", options = [...] }`,
or with `MEZZE_NATIVE_BUILD=full`; the flag beats the variable beats the file.
`options` need `build = "full"`. `mez config explain native.build` says the same.

---

## The `mez` CLI

| command | what it does |
|---|---|
| `mez init <name>` | scaffold a new project |
| `mez dev` | run the app — interpreted, fast startup, no JIT warm-up |
| `mez build` | build a JVM jar (JIT); add `--native` for a standalone executable (quick or full) |
| `mez exec <file.mz>` | run a single file |
| `mez check` | type-check without running |
| `mez fmt` | format source |
| `mez index` | build the content-addressed store |
| `mez lsp` | language server (editor integration) |
| `mez doctor` | report the JDK/GraalVM mez found + how to set up JIT/native |

---

## How it's built

Mezze is a Kotlin front-end on a GraalVM/Truffle runtime, split into focused
Gradle modules:

| module | role |
|---|---|
| `ast` | parsed-AST nodes, diagnostics, and the shared type core (content hashing) |
| `parser` | hand-written recursive-descent parser + combinators (no ANTLR) |
| `typechecker` | inference, unification, ability/effect/exhaustiveness checking |
| `interpreter` | GraalVM/Truffle runtime — effect handlers, native nodes |
| `langservice` | shared diagnostics, hover & completion — powers LSP, CLI and the WASM playground |
| `lsp` | Language Server Protocol server |
| `cli` | the `mez` command |
| `store` · `store-sqlite` | content-addressed storage (SQLite-backed) |
| `stdlib` | the standard library, written in Mezze |
| `formatter` | source formatter |
| `datastructures` | Truffle-native collections (Seq/List/Map/Set) |
| `wire-protocol` | runtime wire protocol for distributed execution |

Every declaration is hashed by structure, which drives incremental compilation,
the store, and the language server.

---

## Development

Everything runs through `just`. The devenv shell (auto-loaded by direnv) provides
the toolchain; from a shell without direnv, use `devenv shell -- just <recipe>`.

```bash
just build                  # build the mez CLI
just test                   # parser + typechecker + interpreter
just test-one typechecker   # one suite
just gate                   # the three above + cli
just native                 # AOT native binary
```

The suites are heavy and share a lot of RAM, so `just test` runs each as its own
`--no-daemon` invocation and tees the output to `logs/`.

The marketing site + browser playground live in `website/`: `just site-dev`,
`just site-build`, `just deploy`. The tree-sitter grammar is `just ts-build` /
`just ts-test`. Run `just` to list every recipe.

---

## Status

Under active development. The language, type system, effect runtime, formatter,
LSP and browser playground all work today; APIs still move. `planned_features/`
holds designs not yet implemented (macros, polyglot interop).

## License

No license yet — all rights reserved for now.
