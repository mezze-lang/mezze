# Known bugs — polyglot dot-chaining, codec, dispatch, and DX

**STATUS 2026-10-30: showcase polyglot/HTTP wiring surfaced several items.**
FIXED + committed: B-6 (c6c37ecb4, unknown-constructor arm points at the arm),
B-1 (7f7f06221, W0102 per-name range). NOT compiler bugs on `main` (main-vs-
installed/playground skew): B-3 (stale installed mez writes `.mezze/`), B-8
(`MockHttpClient` works on main; the wasm playground is stale). STILL OPEN:
B-A4 (per-thread guest Contexts drop language options — deferred, designed),
B-9 IMPLEMENTED store-backed (import hint for an unimported ability's method;
works in the LSP, `mez dev`, and `mez check`). The website em-dash/
semicolon cleanup + concepts `Medium` arm shipped in 1461b6b1f. Verify any
playground-reported item against current `main` before fixing.

### B-28 — a call-mismatch diagnostic blamed a field that does not differ, with identical types (FIXED 2026-12-21)

`otherwise { routes = route { … }, fallback = { req } -> not_found {} }` — `not_found` takes `{ body }`, so
`not_found {}` is a curried function and the fallback answers the wrong type — was reported as
"in this call to `otherwise`, `routes.sockets` must be [{ path: Str, handler: … }], but it is [{ path: Str,
handler: … }]": two IDENTICAL printed types, on a field that was not wrong. Any wrong fallback type said the
same. `findFieldTypeMismatch` stopped at the first leaf unequal AS DATA (a row variable inside a type
application the printer does not show) and never reached `fallback`; and a function where a value was
wanted was never a leaf, so it could not be blamed at all. Fixed: a leaf that PRINTS the same is walked
past, and a function-vs-value field is reported. `FieldMismatchBlameTest` fails without the fix (both
cases) and passes with it; the typechecker suite is unchanged otherwise. Found writing `bench/cases/httpio`.

### B-27 — a JVM fatal error (libgraal stack overflow) under `async::par_map`, seen ONCE (OPEN, 2026-12-21)

`bench/cases/asyncops` kernel 12 (`par_map` over 20 000 Ints under LoomAsync, `asyncops 12 20000 200`,
capped: -Xmx4g, ActiveProcessorCount=4, SerialGC, -Xss64m) died 0.66 s in with
`Internal Error (jvmciRuntime.cpp:994) … Fatal error in JVMCI shared library`; the libjvmci log reads
`StackOverflowError: Enabling the yellow zone of the stack did not make any stack space available`, on
thread `ForkJoinPool-1-worker-4` (_thread_in_native, 64 MB stack). Not reproduced in 3 reruns at 5 reps
(all fine, ~9 µs a spawned element). Early in the run, so probably a compilation entered on a worker
thread while it was deep. parallel is PAUSED by the user, so it is recorded, not chased: rerun
`asyncops 12 20000 200` several times when parallel resumes; a second sighting makes it a repro.

### B-26 — a stdlib function called with a literal record crashed every built app (FIXED 2026-12-21)

`http::is_success { resp = { status = 200, … } }` (and `get_header`, `with_header`, `is_*_error`,
`request_header`, `with_*` — 13 of the 47 generated http kernels) died in a built or `mez dev` app with
"Expected record for field 'status', got: Long". The closed-world `ParamScalarizer` (top-level split,
step 1 of the records plan, 2026-12-19 — roots are known in build and dev) treated the stdlib function
as a candidate: its record parameter is only field-read, and every call site in THIS program passed a
literal record, so it split the parameter and rewrote the call sites to pass fields. But the runtime
runs the PRECOMPILED stdlib body for that hash, which still reads a record. A user-written twin was
fine. Fixed: `ParamScalarizer.frozenSource` (wired by `LoweringFlags` to
`PrecompiledStdlib.preloweredFunctions`) refuses a function the runtime takes from the stdlib snapshot.
`BuiltAppStdlibRecordParamTest` (mez build, run the jar) fails without the fix with the exact error
and passes with it; StartupWorkGuard / StdlibSnapshotLazy stay green; `recsplit` row 5 (the step-1
case) unchanged at 413 ps. Found by `bench/cases/httpops` once the generator could build Requests.

### B-25 — `http::segments` in a caller's chain crashed every built app (FIXED 2026-12-21)

`seq::size { xs = http::segments { path = "/users/7/posts" } }` died in a built or `mez dev` app
with `UnsupportedSpecializationException: FusedLongPipeline … [String …]`. The PRECOMPILED stdlib
lowers `segments`' `{ x } -> x != ""` to an `InlineBinaryOp(NEQ, StringLit)`, and
`classifyUnaryPredicateLambda`'s Shape A′ (any parameter-free right-hand side) took it as an Int
comparison; the chain went to FusedLongPipeline with `""` in its long `filterCmpRhs`. Any filter /
take_while / drop_while predicate comparing a non-Int element the same way was exposed. Fixed: a
comparison shape is accepted only when the predicate's parameter slot is LONG; any other element
calls the predicate (Shape F). The interpreter harness CANNOT reproduce it — it compiles the
stdlib from source, where the same predicate is a native call — so `NonLongPredicateFusionTest`
passes either way and documents that; `BuiltAppStrFilterFusionTest` (mez build, run the jar) fails
without the fix with the exact exception and passes with it. Found by the generated
`bench/cases/httpops`.

### B-24 — every zero-parameter native ran on the record ABI (FIXED 2026-12-20)

`CallNativeIR.isScalarABI` was DERIVED — `argKinds.isNotEmpty()` — and a native with no
parameters has no arg kinds, so `datetime::utc {}` (`__native_zone_utc`), declared scalar-ABI,
ran through `CallNativeRecord` (a MezzeRecord per call behind a boundary) like every other
zero-parameter native. Found by the record-ABI census: `__native_zone_utc` per element in 16
datetime kernels. Fixed by an explicit `CallNativeIR.scalarNoArgs`, set where the call is
lowered (TypedASTCompiler also accepts `{}`, which is not a MakeRecordIR). HISTORY: the first fix
changed only the lowering and was a NO-OP — its own test (`ZeroParamNativeScalarAbiTest`, which
watches the record path through `NativeCallCensus.TEST_RECORD_HITS`) failed with the fix in, and
a built-app census still showed 18 000 record calls; the derived flag was the cause. The test
fails without the flag and passes with it.

### B-23 — a boxed operand into a force-quickened typed native was a deopt cycle (FIXED 2026-12-20)

`int::abs { n = option::get_or { opt = Some { val = x }, def = 0 } }` cost 249 ns a call in a
built app; `get_or` alone is 1.1 ns. A boxed value — a variant payload, a generic function's
result — reached `CallNativeLL`'s quickened unboxed form, `expectLong` failed,
`transferToInterpreterAndInvalidate`, and BDSL quickened straight back into the same form:
Truffle reported "Deopt taken too many times … a deopt cycle". Every typed op with only primitive
operands (LL LLL LLLL LLB DD DDD DDB DB LD DL BB BBB DDDD LO LLO DO) had nowhere else to settle.
Each now has `@Specialization(replaces = "doInvoke") doBoxed(Object…)`. After: 1.2 ns; a `match`
payload into `nat::to_int` 422 -> 15 ns; every `nat` op taking a `Nat` 160-250 -> ~30 ns;
pure long chains unchanged. Guard: `ForceQuickenedNativeOpsSettleTest` (structural — the
interpreter harness never compiles, so no value test can see a deopt cycle). Found by the `nat`
sweep of the per-op generator.

### B-22 — `seq::sum` wraps on Int overflow while `+` traps (SUPERSEDED 2026-12-21 — the growing Int)

The user's decision (2026-12-21): `Int` grows past 64 bits, like Haskell's `Integer`, so neither wraps
nor traps — every sum, product and fused loop answers the exact value (`GrowingIntCollectionSumTest`,
`GrowingIntFusionTest`, `bench/cases/intgrow` for the compiled paths). The original note:


Found 2026-12-19 writing SeqSumTest: an explicit loop of `+` over a range near 2^62 raises
"Addition overflowed Int", while `seq::sum` over the same range returns the wrapped value
(its native is a plain Java `long +=`; the fused SUM loops likely do the same). Every
integer sink (sum, product, fold with `+` turned into SUM) should probably agree with `+`,
but which way is the user's call.

### B-20 — `seq::reduce` on the vector path lost an element (FIXED 2026-12-19)

`seq::reduce` over an Int range of 100+ elements answered 4 943 for `0..100`: the vector
kernel seeded the accumulator from the first passing lane and then added "the rest" with
`indexInRange(firstLane + 1, VL)`, which selects lanes `0..VL-firstLane-2`. The seed was
counted twice and the vector's last lane dropped. Found because `bench/cases/parallelops`'
sequential and parallel reduce checksums disagreed. `ReduceSimdLaneTest`.

### B-21 — a fused `take` counted only elements that survived the stages after it (FIXED 2026-12-19)

In the general fused loop the take counter was incremented at the end of the loop body, so
`seq::drop { xs = seq::take { xs = xs, n = 250 }, n = 101 }` folded elements 101..300. The
interpreter harness took this route; the built app did not for the same program, which is
why nothing had seen it. `FusedTakeDropOrderTest`, found by `SliceWalkTest`.

### B-19 — a generic record over itself crashes when its `Arbitrary` is drawn (OPEN)

Found 2026-12-14 while landing `Arbitrary` for every record and variant
(acf95520c). `Pair (Pair Int)`, `Pair (Pair Shape)` and `Box (Box Local)` fail at
run time with I0004, even with every type declared in the one module, and with or
without that change. `Option (Option Int)` works. The cause is in the compiler's
dictionary planning for a record applied to itself, not in derivation.
Repro: `type Box 'a = { v: 'a }` then, under `perform SeededSample { seed = 7 }`,
`let b: Box (Box Int) = Arbitrary.arbitrary {}`.

### B-A4 — per-thread guest Contexts don't inherit the ambient's language options

The T4 fix (commit 4e954f467) opens a per-thread inner Context for js/python via
`MezzePolyglotSupport.openContext` → `env.newInnerContextBuilder(lang)`, which
does NOT carry the ambient Context's language OPTIONS. So the per-thread guest
loses `js.ecmascript-version`, `js.commonjs-require[-cwd]`, and python
`PosixModuleBackend` / `PythonPath`. Plain `eval` works (that is all the showcase
demo exercises); `require`/module import, a pinned ECMAScript version, and GraalPy
with the java posix backend will not, from any thread that goes through the new
path (now ALL guest eval, async or not — so this is also a mild regression of
pre-T4 MAIN-THREAD js, which used the ambient Context with its options).

IMPACT is bounded: the ambient only enabled `js.commonjs-require` when a
`node_modules`/runtime_dir EXISTS (none in the showcase), and `ecmascript-version`
defaults to a workable "latest" — so plain `eval` (the showcase, the typical case)
is unaffected. It bites a project that configured guest options or used
`require`/module import.

FIX (deliberate, not yet done — DEFERRED so it is designed, not rushed): the
guest options live only in the standalone layer (`EmbeddedExec`/`RuntimeServer`,
from `PolyglotManifest`); `MezzePolyglotSupport(env)` cannot see them. Thread them
per-CONTEXT (NOT a cross-context static — see [[static_ctx_leaks]]) from the
standalone layer to `openContext`, which applies them to the inner-context builder
(`TruffleContext.Builder.option(k, v)`). TEST needs a commonjs `require` fixture
(a `node_modules/` + a `require('x')` eval) to prove the option takes effect — a
js-only eval test would pass without the fix and mislead (the T4 lesson). No test
yet; fix not landed.

### F-1 — graceful server shutdown (`with_graceful_shutdown`) + a `Signal` effect (DONE)

A long-lived HTTP server had no first-class "run until shutdown" — `serve` returns
a handle (`stop`/`port`) and nothing keeps it up, so the only way to park was a
stdin hack. Added the axum shape:

- `std::effects::signal`: `effect Signal { interrupt }` with `SystemSignal`
  (parks until SIGINT via `__native_signal_await_interrupt`, `SignalNatives`) and
  `ImmediateSignal` (returns at once — tour/test). `ctrl_c`/`await_shutdown` wrap it.
- `std::effects::http_server`: `with_graceful_shutdown { server, on }` runs `on {}`
  (any trigger thunk — `{ } -> ctrl_c {}`, a timer, a flag) then `server.stop {}`.
  Mirrors `serve(...).with_graceful_shutdown(signal).await`.

NOTE on method chaining: a free `pub let f { recv: T, … }` does NOT auto-chain as
`recv.f {}` — that needs an inherent `impl T where { f = { it, … } -> f { … } }`
block (how `.otherwise`/`.with_method` chain). Shipped `impl ServerHandle where {
with_graceful_shutdown }` so `h.with_graceful_shutdown { on = … }` dispatches
(else member-access falls to field access → "Record type does not have field").
Under `mez dev` the CLI owns SIGINT (forwards an INTERRUPT frame → Truffle cancel),
so `SystemSignal`'s in-guest graceful path runs to completion only in a
standalone/native run; a `mez dev` Ctrl-C still stops it, just not gracefully.
Test: `HelidonHttpServerTest` "with_graceful_shutdown serves until the trigger
fires, then stops" (method form, ImmediateSignal).

### B-11 — checked-module cache in dev/build; dep impls dropped on re-check (FIXED)

RESOLVED. The checked-module cache (`CheckedModuleCache`, keyed by
`identity:sourceHash`) is now wired into `dev` and `build` (it already was in
`check`): `ModuleResolver.cacheStore = lazyOf(store)` + a flush before close, the
same lines reverted in d189addf6. Miss-or-stale ⇒ recompute (the key changes when
source or any resolved dependency changes), hit ⇒ reuse; `invalidateOnVersionShift`
wipes it when a different `mez` wrote it. CLI-only: only CLI commands set
`cacheStore`, so the WASM runtime never opens SQLite (and the WASM build stages no
sqlite-jdbc — it boots from the CBOR snapshot).

The impl-drop that caused the revert is gone: the cross-module coherence fix
(cebf22e81, transitiveAbilityImpls) re-collects a dependency's ability impls at
IMPORT RESOLUTION on every re-check, independent of whether the dep's typecheck is
served from the cache. Validated with a path-dependency package providing
`impl Greet for Int` used generically by the main: cold run, app-edited re-check
(dep from cache), and both-from-cache all succeed; changing the dep recomputes
(stale detection). No V0408/V0402.

### B-11 (historical) — a dependency-package codec impl is missing from an INCREMENTAL re-check's context

With the checked-module cache active (`ModuleResolver.cacheStore`), editing a
module and reloading fails for a dependency-package codec:
`error[V0408]: Cannot auto-derive Encode PythonC for Int: format lacks
EncodeScalar` (and sometimes `[BDSL] … CallDirectIR:target-not-compiled`). On a
CLEAN check every module is checked and `ContextBuilder.addAbilityImpl` registers
the dep's `EncodeScalar JsC`/`PythonC` impl, so `x.to_js {}` / `x.to_py {}` work;
on an INCREMENTAL re-check the dep's impls are not in the re-checked module's
context (a cache-reused module returns at `ModuleTypeChecker.kt:325` updating only
exports, never re-registering its ability impls), so the B-10 hash lookup over
`context.getAbilityImplsByDeclHash` finds nothing.

Only bites a dependency-PACKAGE ability used in derivation on a cache reuse; the
stdlib JVM codec is unaffected (always registered). CAUSED the dev-reload crash
when `cacheStore` was wired into `mez dev`/`mez build` — so that wiring is
REVERTED for now (dev/build re-check fully each run; `mez check`'s pre-existing
cacheStore is untouched and carries the same latent gap). FIX DIRECTION: find
Tier-2 capability impls from a source that survives cache reuse — the store's
hash-keyed `getAbilityImpls(hash)` (needs confirming dep impls are populated
there; `StorePopulator` was not found on the dep path) OR register a cache-reused
module's ability impls at `ModuleTypeChecker`'s cached-module path. AGREED to do
this LAST. No fix yet.

### B-15 — a callee's open effect row `<...>` is raised to the caller instead of unioned with the actual argument's effects (FIXED, partial)

Calling an effect-polymorphic `{ f: {} -> Int <...> } -> Int <...>` with a PURE
callback left the shared `<...>` row variable open on the caller: it surfaced as
`<..., *>` under a `perform` (e.g. `apply1 { f = { } -> 1 }`; the showcase
`server_live_demo` main, `run_server`). The open tail is the pass-through for
"whatever the callback performs," so a pure callback (performs nothing) must
ground it to `<>` — the caller should close to `<*>`. The inferred type was wrong,
not merely cosmetic (a concrete function carrying a vacuous open effect row). Note
it was SOUND — an effectful callback still propagated its effect (#215/#256), so
no runtime launder; the defect was the un-grounded tail.

ROOT: at a call, `ExprFunctionConstraints` raised the callee's DECLARED latent row
var (`effectRow.rowVar`) to the caller unconditionally (the #256 anti-launder
carry), rather than unioning it with the ACTUAL arguments' effects. A pure
callback contributes no open tail, yet the declared var was still raised.
`apply1`/`map` are MONO within their module (shared row var), so binding the var
at `unifyFunctions` is NOT an option (corrupts other uses — regressed
`std::effects::sample`'s `map`); the fix is at the RAISE site.

FIXED (`ExprFunctionConstraints` call path + `collectClosureArgRowVars` in
`ExpressionConstraints`): when the callee's latent row is SOURCED from a callback
parameter, raise the ACTUAL callback arguments' open tails instead of the declared
var — a pure callback raises nothing (caller closes), an effect-polymorphic
callback's own tail flows out, and concrete effects still propagate via
`rowVarEffects` (no #215 regression). When the callee has NO callback param — its
latent var is its OWN polymorphism (a callback parameter `f` called as `f {x=1}`,
whose effects must reach the wrapper, #256) — raise it as before.
`ExprMethodConstraints` grounds the same way for an inherent method that RETURNS a
function with a callback-sourced latent row (`RouteGroup.otherwise`), so a pure
fallback closes the built `app` and `run_server` comes out `<*>`. Tests:
`EffectRowVarResolvesAtConcreteCallTest` (pure closes / effectful propagates /
concrete control) + full tc + interp green; `#256`/`#215` guards intact.

SECOND ROOT (stdlib hygiene, FIXED for `all`): `Async.spawn` is NOT the problem —
its OWN latent is CLOSED `<Async>` and its `<...>` is only on the callback param
(B-15 handles that). The showcase `run_async_js` leak was `std::effects::async`'s
`all : { ps } -> [Result …] <Async, ...>` over-declaring its OWN latent as OPEN
when its body (`seq::map { f = {x} -> await … }`) performs exactly `<Async>`. A
no-callback function's own `<...>` tail is not callback-sourced, so B-15 cannot
reach it; closing the signature to `<Async>` grounds it and `run_async_js` / the
full showcase `main` come out `<*>`. A SHARED compiler fix (ground any dangling
open latent to the body at definition, in `unifyEffectRows`) was tried and REVERTED
— it over-closes (`scoped` genuinely needs its tail open), so this is correctly
per-signature stdlib hygiene. Siblings (`race`, `with_timeout`, `try_all`,
`try_any`, `scope_cancel_all`, …) likely over-declare too but are not in the
showcase path and must each be checked (a blanket close is unsafe — `scoped`).

### #169 — `try_all` fail-fast spawn-of-spawns (OPEN — task, captured from an inline TODO)

`try_all` in `std/effects/async.mz` currently awaits every promise in turn and
then scans for the first error ("await everything, then check"), so a sibling
keeps running after another has already failed. #169 tracks switching to a
fail-fast spawn-of-spawns that cancels the siblings as soon as one errs. Recorded
here from the inline `## TODO #169` that the stdlib comment cleanup removed — it
was the only TODO in the stdlib.

### B-16 — a bare record did not adopt to a record-ALIAS impl target in the compiler's op dispatch (FIXED)

A router whose `.otherwise` fallback (or any route handler) returns a bare
`{ status, body }` record — adopted to the `StatusBody` alias and answered
through `impl IntoResponse for StatusBody` — served a **500 "The handler raised:
Field not found: into_response"** under `mez dev` / `mez build`. The `.get`
handler returning a plain `Str` worked; only the bare-record→alias adoption
failed.

ROOT: `type StatusBody = { status: Int, body: Str }` is a record ALIAS, so
`impl IntoResponse for StatusBody` registers its target as the nominal
`TypeApplication(StatusBody)`. At a call site the SOLVER adopts a bare `{ … }`
literal to `StatusBody` fine (typechecking passed), but the COMPILER's own
dispatch — `tryResolveAbilityOp` → `typeMatchesTarget` — had no arm matching a
nameless `RecordType` receiver against a `TypeApplication` target: the only
RecordType↔TypeApplication arm keys on the receiver carrying the alias NAME,
which an anonymous literal lacks. So `rec.into_response {}` resolved to no op
and lowered to a structural field read that threw at runtime.

Why it looked CLI-only: on the interpreter/`context.eval` path the solver
happened to leave the receiver nominal (`StatusBody`), which `typeMatchesTarget`
matched; the CLI path's mono specialization re-lowered the fallback wrapper with
a STRUCTURAL `{status,body}` receiver, which did not. Both paths share the same
dispatch code — the bug was latent on eval, triggered whenever the receiver
reached dispatch structurally. The regression test forces the structural shape
(a parameter annotated `{ status: Int, body: Str }`, not `StatusBody`) so it
fails on BOTH paths without the fix.

FIX (one line): `tryResolveAbilityOp` now computes its receiver as
`adoptBareRecord(receiverType)` instead of the raw `receiverType`.
`adoptBareRecord` (already in `DictEvidence`) runs the canonical, ambiguity-safe
`adoptRecordAlias` rule — a closed, anonymous record adopts a UNIQUE in-scope
record-alias's nominal identity, keyed on the alias's content HASH + field shape
(never its name), and stays Anonymous when two rival aliases match. So a bare
`{ status, body }` receiver becomes `StatusBody` and `typeMatchesTarget` resolves
it exactly as an annotated receiver would; a genuinely ambiguous literal still
declines. (The first attempt — a bespoke first-match helper + a hash→record map
on `PrintTypeDefs` — was discarded: it broke `ImportedAliasAdoptionTest`'s
ambiguity guard by picking a candidate where adoption must decline. Reusing the
canonical rule is both smaller and correct.) Pinned by
`HelidonHttpServerTest."a bare record adopts to a record-alias impl target at op
dispatch"` — a parameter annotated `{ status: Int, body: Str }` (NOT `StatusBody`)
forces the structural receiver, and the test fails with "Field not found:
into_response" without the fix.

### B-17 — `serve` hid a failed bind: it leaked Helidon's Java trace and still printed "serving on" (FIXED)

A server whose socket failed to bind (port in use, privileged, unassignable)
dumped Helidon's full JUL stack trace to the terminal AND then ran the guest's
"serving on …" print anyway — because the native handed back a handle for a
server that was not listening, and Helidon's own logging went straight to
stderr. The program then parked on a dead socket.

FIX, three parts:
 1. `serve` now answers `Result ServerHandle ServerError` (consistent with
    `HttpClient.request`'s `Result … HttpError`), so a bind failure is a value
    the caller handles — "serving on" can only print on the `Ok` path. The
    `ServerError` variant is `AddressInUse` / `PermissionDenied` /
    `AddressNotAvailable` (precise, `{host, port}`) + `StartFailed {host, port,
    reason}` (catch-all, nothing swallowed).
 2. `HttpServerNatives.httpServerStart` detects the failure precisely: it probes
    the bind with a plain `ServerSocket` first (for a specific port), then wraps
    `server.start()` and checks `isRunning()`, mapping the cause to the right
    `ServerError` constructor and returning `Err` — never a dead handle.
 3. A static block silences the `io.helidon` JUL tree (`Level.OFF`, escape hatch
    `MEZZE_HELIDON_LOG`), so a successful start is quiet and a failure surfaces
    as the typed error, not a Java trace. (One benign line — "There is no Helidon
    logging implementation on classpath" — comes from Helidon's logging
    bootstrap on a different path and still shows; harmless.)

Every `serve` caller now unwraps the Result (stdlib, ~14 interpreter test files,
fixtures/native-server-smoke, bench/http-work-route, showcase server_live_demo,
which matches each `ServerError` case as a worked example). MockHttpServer.serve
returns `Ok`.

### B-18 — `mez dev --app server` did not hot-reload on edit (FIXED)

Editing worked for the tour but not a running server. `WireRunner.watch` ran the
app inline with `session.runOnce(...)`, which blocks until the run finishes; a
server parks until Ctrl-C, so the watch loop never reached the file-watch event
loop and saves were never processed.

FIX: each run goes on a background daemon thread so the loop stays free to notice
saves. On a save, if the previous run is still alive (a parked server holding its
socket), the child is force-killed and replaced (`WireSession.kill()` —
`destroy()` then `destroyForcibly()`, since a parked child never answers the
graceful QUIT `close()` waits on) and the recompiled code runs on the fresh
child; a run that already returned (the tour) keeps its child and hot-reloads
with EVICT as before. Verified live: editing a parked server's fallback body
reloads it (`prev still running · reloaded`).

### B-14 — an imported inherent method's `with C 'r` constraint leaks a PHANTOM onto a lambda-bound caller (FIXED)

Calling an imported inherent impl method constrained `with C 'r`, where `'r`
lives in a PARAMETER, inside a function put a phantom `with C 'a` on that
function's scheme — `'a` occurring nowhere in its type. The showcase showed it as
`run_server : {} -> {} with IntoResponse 'a` and `main : {} with IntoResponse 'a`:
a constraint that can neither discharge nor be a type error. A top-level binding
(value-restricted, solved eagerly) was clean; only a lambda-bound caller
generalized the phantom. Import-independent and NOT B-13 — reproduced with a
plain nominal newtype (`CrossModuleInherentMethodConstraintTest`): an imported
`Builder.close: { make: {x}->'r } with Widen 'r -> {x}->Int` whose body calls
`make{…}.widen{}`.

ROOT: the one-written-typevar-two-typevars shape. When the home module compiles
such a method, the op's post-solve FunctionType carries TWO `Widen` constraints:
the body's `.widen{}` obligation (`Widen 'e5`, with `'e5` = make's return — tied
to a parameter) AND the DECLARED `with Widen 'r`, whose `'r` the solve severed
from the parameter — an ORPHAN occurring nowhere in the method's param or return.
`harvestInherentImplOpConstraints` lifts both verbatim across the module boundary
(the sibling RETURN harvest re-ties via `remapExportReturnToImplParamVar`;
constraints had no equivalent), and the orphan re-emitted at the call site is what
generalizes. Same-module was clean because `addAnonymousImpl` registers param +
return + constraints through ONE shared typeVarCache.

FIXED (`ContextBuilder.registerImportedInherentImpl`): drop a harvested constraint
whose type variables are ALL orphan (absent from the method's param + return) — a
scheme constraint over variables not in the signature is not a real quantified
obligation, and here it is a severed duplicate of the properly-tied one. Ground
constraints and any constraint with a variable actually in the param/return are
kept, so enforcement is intact (a producer whose result has no `Widen` impl is
still rejected — a test pins this). KNOWN-ADJACENT, NOT fixed here: calling the
built router propagates the handler signatures' OPEN effect row (`-> Response
<...>`), so `run_server` / `app.mz` main render `{} -> {} <..., *>` where a pure
entry point should close to `<*>` — the effect-row analog, tracked separately.

### B-13 — a bare record won't satisfy an ability via a reachable record-targeting impl unless the impl's module is imported (FIXED)

A bare `{ status = 404, body = "not found" }` satisfied `IntoResponse` (through
`impl IntoResponse for StatusBody`, `StatusBody = { status: Int, body: Str }`)
ONLY when `std::effects::http` was in scope. A module that imported `router`/`serve`
but not `http` got `V0408/V0402` on the obligation `IntoResponse <{status,body}>`
— even though the impl is reachable transitively (the coherence fix carries it)
and a `Str` handler in the SAME spot discharges import-free. Identical whether the
impl targets the nominal alias `StatusBody` or the structural `{ status: Int,
body: Str }`, which is the user's point: records are TRANSPARENT, so a bare record
and a transparent record alias MUST behave the same for an ability, and both must
work import-free.

ROOT (not what the first pass guessed): the structural matching was never missing.
`TypeAnnotationMatcher.typeMatchesDeclaration` already matches a record decl to a
record by FIELD NAMES (structural) and a newtype/variant decl only by hash/name
(nominal). The real gap was target-name RESOLUTION: both ability matchers resolved
the impl's target annotation (`StatusBody`) against the CONSUMER's
`registry.typeDeclarations`, which lacks `StatusBody` without a `http` import — so
the annotation never resolved, and a nameless `{status,body}` had nothing to match.
A `Str` handler worked import-free only because `Str` is a concrete builtin needing
no decl lookup. Two matchers run on this path and BOTH had the bug (either reverted
alone re-breaks it): `AbilityChecker.checkAbilityImplementationUncached` (dispatch /
function-operand discharge) and `TypeValidator.validateConstraints`
(`hasStructuralMatch`, the constraint gate). The direct method-call case
(`x.render {}`) already worked via bare-record adoption and is unaffected.

FIXED: before matching, augment the decl map with any impl-target name absent from
the consumer's `typeDeclarations`, resolved GLOBALLY via
`ModuleResolver.lookupTypeDeclaration` (the target is always declared in the impl's
own module). `typeMatchesDeclaration` then keeps records structural and
newtype/variant nominal automatically — a bare record satisfies a transparent-alias
impl import-free, and still never satisfies a newtype impl. Tests:
`UnimportedAbilityHintTest` — `a bare record satisfies an impl on a transparent
record alias without importing it` (fails if EITHER matcher is reverted), `a bare
record does NOT satisfy an impl on a nominal newtype` (guard), `a bare record
dispatches an ability method against a transparent alias impl` (direct-call guard).

### B-12 — missing pinned deps warn-and-run instead of failing loud (FIXED)

`mez dev`/`mez build` on a project whose locked maven/`[jars]` dependencies were
not in the cache printed one `[mez] [maven].<coord>: not in cache — run 'mez sync'`
warning PER jar (23+ lines for a js+python project), then built the classpath
WITHOUT them and launched anyway. The guest languages were silently absent, so
every `eval`/`call` failed far downstream and the program fell to its own `Err`
arm ("js eval failed") — a classic silent fallback (violates "resolve or fail
loudly"). ROOT: `ResolvedJarsClasspath.collect` recorded an absent pinned jar as a
`warnings` entry and `continue`d.

FIXED (`ResolvedJarsClasspath` + `WireRunner`/`BuildCommand`): a pinned artifact
absent from the cache/store is now a structured `Report.missing`, distinct from
soft `warnings` (sha mismatch, bad #sha256, unreadable toml — those still warn and
degrade). `missingSyncMessage()` collapses them into ONE actionable line
(`✗ N dependencies are declared but not fetched — run \`mez sync\`, then try
again.` + a 3-coord sample with `(+K more)`), and both `mez dev` and `mez build`
STOP (exit 1) instead of booting a broken runtime. `mez check` is untouched
(typechecking needs no guest jars). Tests: `ResolvedJarsClasspathTest` (missing
maven-from-lock, missing `[jars]`-from-store, message collapse).

### B-9 — a method call whose ability is unimported now suggests the import (store-backed)

IMPLEMENTED (store-backed). Writing `6.to_jvm {}` without
`use std::codec::jvm::{ ToJvm }` used to report a bare
`T0205: Cannot access field 'to_jvm' on non-record type: Int` with no import
FixHint. Now, on that field-access failure, `ConstraintSolver.solveHasField`
looks the op name up and, when it is an ability op, attaches a
`FixHint.Import(loc, ability, [module])` (plus a `= hint:` line) per candidate
ability — which the LSP already renders as an "Import `X` from `Y`" quick-fix.

The op → ability → module index is the store's, via a new
`MezzeStore.findDefinitionOwnersByOp(opName)`: definition nodes are already
written with an indexed `(slot, slot_label)` (`idx_def_nodes_slot_label`), so a
point query over `slot='op'` returns the owner hashes across main + stdlib +
deps (the `unionAll` DBs `openProject` attaches), and `getNamesForHash` maps
each to `(module, ability)`. Owners are filtered to abilities (an effect may
share an op name but is not imported for a method call); the current project's
own parsed ability decls are unioned in from `getAllParsedModules`. Store query
tested on both backends (`DefinitionIndexTest`).

The hint is attached in `ConstraintErrorClassifier` — the single choke point
every constraint error passes through — NOT at the solver's field-failure site,
because a let-bound `.method {}` failure surfaces via a solve path that drops
the solver's hints. WORKS in all three contexts: the LSP
(`PrecompiledStdlib.setStore(openProject(...))`), `mez dev`
(`WireRunner` sets the store), and `mez check` (falls back to
`ModuleResolver.cacheStore` — the lazily-opened SQLite cache, forced only on
this error path). All three attach stdlib + deps, so the op index is complete.
Verified end-to-end: `6.to_jvm {}` → `= hint: … use std::codec::jvm::{ ToJvm }`
in both dev and check, plus the `FixHint.Import` the LSP renders as a one-click
"Import" action.

### B-1 — unused-import warning faints the whole `use` line when only some names are unused

`use std::polyglot::jvm::{ Jvm, JvmHost, JvmForeign, from_int }` with `Jvm` and
`from_int` USED but `JvmHost`/`JvmForeign` unused: the editor greys/warns the
WHOLE import statement, not just the two unused names. A fully-unused line (e.g.
`use std::polyglot::core::{ InteropError }` with `InteropError` unused) is
correctly flagged whole. So W0102's diagnostic RANGE is the import clause; it
should be each unused identifier. LSP/diagnostic range bug. Repro = the
showcase `run_java` module. No test yet.

### B-3 — `mez dev` leaves a session lock under `.mezze/` instead of `.mez/`

`WireRunner` correctly writes `session.json` / `session.lock` under `.mez/`
(`WireRunner.kt:173-176`), yet a project picks up a stray `.mezze/session.lock`
(seen in `mezze-showcase/.mezze/session.lock`, 0 bytes). The writer is NOT
WireRunner — it is some other path that resolves a project-local `.mezze/`
(candidate: a MEZZE_HOME/toolchain default landing in the cwd). PIN THE WRITER
before fixing; the dir should be `.mez/`. No test yet.

### B-6 — a non-existent variant arm highlights the wrong span

```
type Status = | Queued, Shipped { days: Int } |
let describe = { s : Status } -> match s is
  Queued -> "waiting"
  Shipped { days } -> "soon"
  Refunded -> "money back"   # Refunded is not a Status constructor
```
The error is raised (good) but points at the wrong location; it should underline
`Refunded`. Diagnostic-range bug. Seen in the website concepts playground —
verify on current `main` (may be wasm-build lag). No test yet.

### B-8 — `MockHttpClient` appears not to intercept `send`

```
use std::effects::http::{ MockHttpClient, mock_get, request }
let fetch = { url } -> request { url }.send {}.text_or { def = "offline" }
let handled = {} ->
  perform MockHttpClient { rules = [mock_get { body = "sunny", url = "*" }] } in fetch { url = "https://wttr.in/Amsterdam?format=3" }
```
Reported to reach the real network and return the live body rather than the
mocked `"sunny"`. ROOT CAUSE (not the compiler): the `MockHttpClient` handler is
fine on `main`; it was the website PLAYGROUND wrapper. `editor.ts`'s `run` action
unconditionally matched any `https://wttr.in/...` URL in the source and overwrote
the program's first output line with a live `fetch` (`scripts/weather.ts`) — so a
mock sample showed the real network. FIXED (website): the playground now shows the
program's actual output verbatim; live-weather injection is scoped to the
landing-page Effects tab alone (`index.astro`, a recorded replay). `weather.ts`
stays, used only by `index.astro`. Needs the playground wasm rebuilt to ship, but
the behavior bug is in the editor wrapper, now removed.

**STATUS 2026-10-28: NO open bugs in this file.** BUG 28 is fixed, as is the
**STATUS 2026-11-07: TWO open bugs — BUG 35 and BUG 39.** BUG 38 is FIXED:
every persistent Map and Set is now a hash-array-mapped trie with structural
sharing, for every key type, so a derivation can no longer be observed in the
structure it came from. BUG 39 is the same defect surviving in `MezzeBitSet`,
which no Mezze program can reach — it is wired to nothing but its own tests.
BUG 35 is a recursive LOCAL lambda that calls a function handling its own
effect. `MezzeDeque` was probed for the same defect and is SOUND; everything
else below is closed.

**STATUS 2026-10-30: no open bugs at that date.** BUG 34 is fixed in both halves — the
printed row is WRITABLE (`<..., *>` parses, P0137 names the wrong order) and
PRECISE (a vacuous row variable no longer survives inference). Everything else in
this file is closed. BUG 28 is fixed, as is the
module-qualified type annotation below and numbered bugs 26, 29, 30, 31, 32 and
33; 27 closed as a class. Everything claimed open outside this file was re-run
and was stale — see the sweep below. Each fix has a regression test named
in its section, and 29/30/32's acceptance programs were re-measured on 2026-10-28
because their entries had been left saying OPEN after the fixes landed — a stale
header is how a fixed bug gets investigated twice.

### The 2026-10-28 sweep: twelve "open" claims, twelve stale

Everything claimed open OUTSIDE this file was re-run. All twelve were stale:

| claim | what the re-run found |
|---|---|
| callback row var launders past a closed row | `CallbackTailEscapesClosedRowTest` asserts it is REJECTED, green |
| nested-spread record override = silent corruption (HIGH) | `ExprRecordConstraints` opens the field type on a fresh row var and unifies the override in (H1, b922e4981) |
| 4 confirmed soundness holes | that file's own body has said ALL FOUR FIXED since 2026-08-30 |
| receiverless op: #159 L-3, #160 S-3 open | its own table marks both fixed |
| dict family S-17 "blocks container Arbitrary" | `ArbitraryContainerTest`, `ArbitraryBuiltinContainerTest` green |
| dict plumbing: `catching_any` needs a NAMED handler | fixed 2026-10-28 — `lambdaRowInstances`; the inline-handler test passes |
| dict plumbing: perform-region Result out of a handler | `HttpIntoResponseTest` pins it WORKING (`500no such id`) |
| `AsyncNatives.CURRENT_SCOPE` ThreadLocal leak | `resetPerThreadScope()` runs on both dispose hooks, per thread, complete |
| `FunctionType.effects` traversal gap | `anyChild` and `transformChildren` both walk the row |
| impl TARGET is a spelling, `use … as` unfindable | does not reproduce; three-module repro accepted → `ImplTargetThroughRenamedImportTest` |
| #195 gap 3: dict-passing needs multi-candidate | the gate reads `arrowIsConstrained` FIRST → `SingleCandidateAbilityDispatchTest` |
| #22 polyglot lift-and-launder hole | fixed in e02d7a570; only the index said otherwise |
| cross-context static leaks (4 remaining) | no demonstrated leak: the remaining statics hold scalars/resources and self-clear; two are deliberate keeps |

`DictPlumbingTest`, cited by one of those notes, no longer exists.

TWO LESSONS, because they are why the list was wrong for weeks:

  1. A note's one-line summary is the LEAST reliable part of it. Several said
     OPEN while their own body said FIXED — bodies were updated when fixes
     landed, summaries were not. Read the body, and prefer a green test or a
     measurement to either.
  2. EVERY stale claim had NO TEST. That is what let it outlive its fix. The two
     whose absence of a test cost a fresh investigation now have one.

Nothing was "fixed" speculatively in this sweep. Where a claim could not be
demonstrated — the seeded-RNG cross-context case — it stays documented and
untouched, which is what its own note already said to do.

**STATUS 2026-09-22: every bug 1-25 in this file is CLOSED.** It opened as a hand-off
list of open bugs surfaced while building the `mezze-showcase` polyglot demo (one
Mezze seq → numpy stats → JS asciichart, all dot-chained); it is now a record of
how each one was closed, kept for the root causes and the ruled-out attempts,
which is the part that saves the next person time.

What is NOT closed, and is not in this file: tree-sitter (7 of 67 stdlib files
still rejected — see `project_treesitter_plan`) and numpy's own speed on GraalPy,
which is not a Mezze defect.

**Read the case, never the prose — this file included.** Seven entries here said
"Still open" while the test that proves them fixed was already green, and each
one cost a re-investigation. Every claim below was re-verified by running it on
2026-09-20/21/22; if you are about to act on one, run it again first.

Each bug has: symptom, root cause, what was already tried, and what the fix was.

Origin baseline: branch `feat/cli-ux-graalvm-provisioning`, HEAD `790e0c047`.
The work landed on `feat/soundness`. The demo lives at `~/Projects/mezze-showcase`.

---

## BUG 1 — FIXED: applied types are keyed on structure, not on a mangled name

**Fixed on `feat/soundness`.** `Hash.computeAppliedHash` mints
`hash(constructor ⊕ argument identities)`, and `appliedHashOf`
(`typechecker/.../util/ReceiverTypeName.kt`) is the single function both sides
go through — `ContextBuilder` when filing an impl, and all four resolution
ladders (ExprMethodConstraints, ConstraintSolver, TypedAstBuilder,
DispatchResolver) when looking one up, via `pickByReceiverHash`. Measured on the
real pipeline: `Result PyF IErr` → `225f0bdb`, `Result JsF IErr` → `eea33543`,
both still sharing declared `25a44d83`.

It is a MORE-SPECIFIC key layered over the constructor hash, not a replacement.
An impl with a type variable in any argument (`impl Result 'a 'e`,
`impl Result 'a IErr`) mints no applied hash and keeps the constructor hash,
because it has to serve every receiver in that position; receivers offer
`[applied, constructor]` and callers take the first that matches.

Consequences: the mangled `targetTypeName` is gone from the TypingContext
registry key; `anonymousImplMethodsByHash` no longer collides; and
`processInherentImpl` mints the same applied hash the impl was filed under
instead of the bare constructor's, which returned whichever provider landed in
the index last. Arguments with no declaration anywhere (`Int`, `Str`, `Seq`)
contribute their reserved name — the accepted fallback `receiverTypeName`
documents — and an argument with neither makes `appliedHashOf` decline rather
than mint a key that could compare equal to an unrelated type's.

Pinned by `AppliedTypeDispatchTest` (10 cases: the hash itself, plus end-to-end
dispatch through two same-constructor impls).

### Original report

**This was the big one.** The whole `Result <Lang>Foreign InteropError` dot-chain
dispatch leans on comparing the *mangled type-application name* string
(`Result_PyForeign_InteropError`) rather than a structural content hash. That
violates the project rule "NEVER name-match to ID; key on structure"
(`feedback_no_name_string_dispatch_ever`). The current code works for the demo
but is fragile and has at least one still-live collision.

### Symptom

- `np.attr{name}.call{[arr]}.method{item}.as_float{}` chains fail to typecheck
  with `T0206: Cannot resolve inherent method 'call'/'method'/'as_float': the
  receiver's type could not be determined` — but ONLY in some configurations
  (multi-provider, stale binary; see BUG 1c). At HEAD `790e0c047` the demo
  typechecks + runs on the CLI.
- Before the fixes: `PyForeign is a different declaration than JsForeign
  (content hash differs)` when both `mezze-python` and `mezze-js` were imported.

### Root cause (the architecture)

Every `<Lang>Foreign` provider ships two impl blocks with the SAME method names:
`impl PyForeign where { attr, call, method, as_float, … }` and
`impl Result PyForeign InteropError where { attr, call, method, as_float, … }`
(same for `JsForeign`). So `abilityOpIndex["as_float"]` holds MULTIPLE candidates
across providers, and dispatch must pick by the receiver's type.

The receiver of a chained `.as_float{}` is a `TypeApplication("Result",
[PyForeign, InteropError])`. Dispatch keys on:
- the **constructor** hash (`Result`) — `declaredHashOf` in
  `typechecker/.../util/ReceiverTypeName.kt` returns the TypeApplication's
  `identity.hash`, which for `Result` is the SAME hash whether the arg is
  `PyForeign` or `JsForeign`; and
- the **mangled name** (`Result_PyForeign_InteropError`) — `receiverTypeNames`
  in the same file joins constructor + arg names with `_`.

The arg (`PyForeign` vs `JsForeign`) is what distinguishes the two impls, but the
constructor hash ignores it — so any keying on the constructor hash collides.

### What was already tried (all committed, all narrow)

1. **`polyglotNativeSignature`** (`constraints/ExprLiteralConstraints.kt`,
   `generateIdentifier` NotFound branch): the polyglot member natives
   (`__native_polyglot_read_member/invoke_member/execute/instantiate/read_array/
   write_array`) were typed as a bare fresh var by the generic `__native_*` path,
   erasing the foreign type. Gave them `{ val: 'F, … } -> Result 'F InteropError`
   so the foreign flows through the chain and provider impls INFER their return
   type with zero annotations. The error arm is pinned to concrete `InteropError`
   (not a free var) so the intermediate mangles to `Result_<Foreign>_InteropError`
   and not `Result_<Foreign>_'?`. Also pinned the fallible coercion natives
   (`as_string/as_long/as_double/as_boolean`) to concrete primitive returns so a
   GENERIC combinator can chain past a coercion (`x.as_str{}.get_or{…}`).

2. **`ContextBuilder` constructor-hash for TypeApp targets**
   (`context/ContextBuilder.kt`, `addAnonymousImpl` ~L718,
   `registerImportedInherentImpl` ~L792, helper `implTargetDeclaredHash` ~L873):
   an `impl Result <T> <E>` used to register `targetTypeHash =
   currentTypeDecls[mangledName]` = null (the mangled name is never a decl key),
   so a `Result …` receiver never matched it and dispatch picked the wrong impl.
   Now falls back to the CONSTRUCTOR's decl hash — but ONLY for a genuine type
   application with args (`converted is TypeApplication && args.isNotEmpty()`),
   never a bare nominal (a bare nominal's cross-module conversion can mint a hash
   that differs from the receiver's — that regressed cross-module
   `impl Client`/`impl Req` chains; the `args.isNotEmpty()` gate is load-bearing).

3. **`TypingContext.extendWithAnonymousMethod` key collision**
   (`context/TypingContext.kt` ~L285): keying methods on `targetTypeHash.hex`
   alone made `impl Result PyForeign` and `impl Result JsForeign` collide (both =
   `Result`'s hash) → one clobbered the other → a pure-Py chain lost its
   candidate. Fixed by keying on `"${hash.hex}:${targetTypeName}"` (mangled name
   distinguishes them). **← still a name-based key.**

4. **`ExprMethodConstraints.tryGenerateMethodCall` specificity filter**
   (`constraints/ExprMethodConstraints.kt` ~L78): the multi-candidate filter used
   `candidateTypeNames` (bare constructor "Result") which never matched a
   candidate registered under its mangled `targetTypeName`, so two per-language
   Result impls stayed ambiguous → a LOAD-ORDER tiebreak picked whichever provider
   was imported first. Now walks `receiverTypeNames` (specificity-ordered,
   mangled-first) and takes the first UNIQUE-target match. **← name-based.**

### Issues that REMAIN (what to actually fix)

- **`anonymousImplMethodsByHash` STILL collides.** `extendWithAnonymousMethod`
  (`TypingContext.kt` ~L288) builds the by-hash index with
  `Hash.computeOpHash(targetTypeHash, methodName)` using the CONSTRUCTOR hash, so
  `impl Result PyForeign.method` and `impl Result JsForeign.method` map to the
  same key — one overwrites the other. Its only reader is `processInherentImpl`
  (`constraints/ConstraintGenerator.kt` ~L887,
  `findAnonymousMethodByHash(constructorHash, op.name)`), which looks up an impl's
  OWN method info while checking the impl body. It returns the wrong provider's
  info; this is currently benign ONLY because both providers' method signatures
  are structurally identical modulo the foreign type, and there's a
  `findAnonymousMethod(targetTypeName, …)` fallback. Fragile — a provider with a
  differently-shaped method would mis-check.

- **The whole thing is name-based.** Points 3 and 4 above key on the mangled
  string `Result_PyForeign_InteropError`. The correct fix is a **structural
  type-application hash**: `hash(constructor-decl-hash ⊕ arg-identity-hashes)`,
  computed identically on (a) the receiver side (`declaredHashOf` for a
  `TypeApplication` with concrete args), (b) the impl-target side
  (`ContextBuilder`), and (c) the by-hash index. Then `Result<Py>` and
  `Result<Js>` have DISTINCT content hashes, the registry never collides, and
  `DispatchResolver.pickInherent` (`solving/DispatchResolver.kt` ~L265) matches by
  hash without needing the mangled-name walk. This removes points 3, 4, and the
  remaining collision in one structural change. `DispatchResolver.receiverKey`
  (~L117) and `pickInherent` should then be re-examined: today `pickInherent`'s
  `ByHash` arm matches on the constructor hash and would throw
  `DispatchAmbiguityException` for two same-constructor Result impls if it ever
  reached them with concrete args — it doesn't today only because
  `ExprMethodConstraints` pre-filters by mangled name first.

- **T0206 in the LSP but not the CLI** (BUG 1c): the user sees `T0206: Cannot
  resolve inherent method 'call'/'method'/'as_float'` in the editor while the
  exact same file typechecks and RUNS on `~/.mezze/bin/mez` at the same HEAD.
  This is almost certainly a **stale LSP toolchain**: the LSP server is a
  long-running process pinned to an older `mez`, and `installNative` does not
  update the proxy's global default (see BUG 5), so the editor kept resolving
  pre-fix code. Restarting the LSP / `mez toolchain default <latest>` should clear
  it. If it does NOT, there is a genuine second dispatch path only the LSP hits —
  worth confirming by pointing the LSP at HEAD explicitly.

### Repro (multi-provider, pre-fix behaviour)

```mezze
use mezze_python::python::{ Python, GraalPy, PyForeign, null_val as py_null }
use mezze_js::js::{ Js, GraalJs, JsForeign }        # importing BOTH is what breaks it
let main = {} -> perform Console, GraalPy, GraalJs in do
  let np = Python.import { module = "numpy" }
  # any chain past .attr fails: PyForeign vs JsForeign mismatch / T0206
  np.attr { name = "pi" }.as_float {}
```

---

## BUG 2 — FIXED: in-tree, and both providers landed and pushed

**Runtime half fixed on `feat/soundness`.** `ForeignContainers` (interpreter)
adds guest-readable list and dict VIEWS, and `PolyglotNatives.makeList` /
`makeDict` expose them as `__native_polyglot_make_list` / `make_dict` plus the
per-language `__native_<lang>_make_list` / `make_dict`. They are interop views,
not copies, so one implementation serves Python, JS and WASM: the guest reads
elements on demand rather than going through any one language's list builder.

Reachable in-tree through `std::polyglot::jvm`'s `jvm_list` / `jvm_dict`, and
covered by `PolyglotCoreTest` — including a case that hands a built list to
`java.util.Arrays.asList`, which only works if the value genuinely answers the
interop array messages.

**Provider half: LANDED AND PUSHED 2026-09-22.** It lives outside this repo, in
the provider packages:

  mezze-lang/mezze-python  01f59ab   0.3.0 -> 0.4.0
  mezze-lang/mezze-js      2350397   0.2.1 -> 0.3.0

Each gained the full container half, not just the encode impls the older saved
patches carried: `EncodeList` / `EncodeMap` / `EncodeRecord` / `EncodeVariant`
over new `py_list`/`py_dict` and `js_list`/`js_dict` constructors, the four
decode mirrors, the hash READ side that `make_dict` had shipped without
(`has_hash` / `hash_size` / `hash_at` / `hash_entries` — a dict is HASH-shaped,
so no member or array method could read one back), and `array_to_seq` so
`decode_list` crosses once instead of once per element.

VALIDATED on real GraalPy and GraalJS, not typechecked only — for each guest:
`[1,2,3].to_py {}` / `.to_js {}` has length 3, the guest's own `sum` over the
VIEW answers 6 (no `eval` round trip), the value round-trips back to Mezze as 6,
and a record reaches the guest as a dict whose field reads back by key.

`mezze-wasm` is deliberately NOT included: its codec is scalar-only by design
("only i32, i64, f32, f64 cross … there are no native strings, bools, records,
lists, options, variants, or maps in the wasm value model"), so the Tier-3
compile error at the offending field is the correct answer there, and adding
container impls would hand a wasm function a value it cannot accept.

The two `~/Projects/mezze-*-bug2.patch` files are now superseded — they carried
the three encode impls only.

Validating them surfaced a genuine runtime-half defect that WAS ours and is
fixed here (54f31eab1): `ForeignContainers.ForeignDict` looked entries up by
the guest's own string object, so a dict built from Mezze read back empty from
Python. `normalizeKey` now makes a guest string and a Java `String` the same
key.

### Original report

### Symptom

```mezze
let data = [2.0, 4.0, 4.0]
Python.eval { source = data.to_py {} }   # T0205: Cannot access field 'to_py' on non-record type: [Float]
```

A user reasonably expects a codec to compose over containers: a `[Float]` is
"encode each element, wrap in a Python list". It doesn't.

### Root cause

The **framework is complete but the providers are not.** `std::codec::core`
(`stdlib/std/codec/core.mz`) declares the full tier of container encode abilities
— `EncodeList` (L91: `encode_list: { it, elems: ['out], ctx } -> 'out`),
`EncodeMap` (L96), `EncodeRecord` (L80), `EncodeVariant` (L85), plus decode
mirrors. The JSON codec implements them (e.g. `json.mz` L218:
`encode_list = { it, elems, ctx } -> JArray { items = elems }`).

But the **Python provider** (`mezze-python/src/codec.mz`) implements ONLY
`EncodeScalar` + `EncodeOption` (and their decoders) and explicitly punts on
containers (its own header comment, L13–18: *"Records / lists / maps are NOT
implemented here…"*). The JS provider (`mezze-js/src/codec.mz`) is the same. So
`Encode PythonC [Float]` has no chain → the `ToPy` blanket
(`impl ToPy for 'a where { to_py … with Encode PythonC 'a }`, codec.mz L172) does
not apply to a seq → `.to_py {}` is reported as a field access on a non-record.

**Second half of the gap: no runtime primitive to build a guest list.**
`interpreter/.../nodes/builtin/polyglot/PolyglotNatives.java` +
`NativeDispatch.java` expose `read_array` / `write_array` / `array_size` (operate
on an EXISTING guest array) but NOTHING that CONSTRUCTS a guest list/dict from
Mezze-side `[MezzeForeign]` elements. So even with an `impl EncodeList`, there is
no native for its body to call. `encode_list` receives `elems: [PyForeign]`
(each already encoded) and must produce one Python-list `PyForeign`.

### Fix (chosen scope: make `to_py`/`to_js` structural)

1. **Runtime native** — add `__native_polyglot_make_list { elems: [<Foreign>] }
   -> <Foreign>` (and `make_dict` for maps) in `PolyglotNatives.java`, registered
   in `NativeDispatch.java`. Build the guest list from the delegate values — via
   a Truffle list proxy or the guest's own list builder. Language-agnostic (same
   `MezzeForeign`), so one native serves Python and JS.
2. **Provider impls** — `impl EncodeList for PythonC` (and `for JsC`) whose
   `encode_list` calls the make-list native; ideally `EncodeMap` + `EncodeRecord`
   too so records/maps round-trip. Bump both provider package versions.
3. **Decode mirror** — `DecodeList`/`DecodeMap` for `from_py`/`from_js` so a guest
   list decodes back to a Mezze seq.

### Caveat worth writing into the provider docs

`to_py {}` returns a `PyForeign` (a live Python object), NOT a source string.
`Python.eval { source = … }` takes a **`Str`** of Python source, so
`Python.eval { source = data.to_py {} }` is a type error even once `to_py` works
for lists — it would hand `eval` a PyForeign where it wants Str. The value form
is `numpy.array(<PyForeign list>)` or passing the PyForeign directly as a `.call`
arg. Today the demo sidesteps all of this with `data.to_dbg {}`, whose derived
`Inspect` output (`[2.0, 4.0, …]`) happens to be valid Python AND JS list
syntax — a convenient coincidence, not a designed conversion path.

---

## BUG 3 — FIXED: both directions of the usage-tracking gap

**Fixed on `feat/soundness`.** Two halves of one weak spot — usage tracking did
not model effect discharge or method dispatch as a reference.

*Performed but never discharged:* `generatePerform` now asks the V0510 question
once PER HANDLER (it previously fired only when the body performed nothing at
all, so a dead handler beside a live one was never examined) and reports each
dead one as **W0401** — a warning code that had an explanation written for it but
was emitted by nothing. Warning, not error, on purpose: the body's effect row is
inferred, and once other effects are flowing it is weaker ground than the
all-pure case V0510 rejects outright. Pinned by `UnusedHandlerLintTest`,
including the case where one handler's effect is reached only transitively
through another's impl. The full typechecker gate shows no false positive.

*The inverse:* the LSP's remove-unused-import quick fix called `unusedItemsFor`
without the ability-operations map, recomputing a narrower answer than the
diagnostic that triggered it — and offering to delete an ability imported purely
for dot-dispatch, breaking the build on the very edit presented as the fix. It
now takes and is passed that map (`AbilityImportUsageTest`).

### Original report

### Symptom

```mezze
let main = {} -> perform Console, GraalPy, GraalJs in do
  # ... only Python is ever used; GraalJs is never performed ...
```

`GraalJs` in the `perform` list is dead — nothing in the body performs a `Js`
operation — yet there is no error or warning. Confirmed at HEAD: the trimmed
showcase `app.mz` performs `Console, GraalPy, GraalJs`, uses only Python, and
typechecks + runs clean.

### Why it's a bug

A performed handler that is never discharged is dead code at best and a
correctness smell at worst (the reader assumes JS is in play). This should be at
least a warning ("effect `GraalJs` is performed but never used — remove it from
the `perform`"), following the graceful-actionable-error principle
(`feedback_cli_ux_graceful_errors`).

### Related pre-existing bug (usage tracking, the INVERSE direction)

`BUG_ability_import_false_unused` (folded from the deleted `docs/bugs/`): an
ability imported ONLY so its methods resolve via dot-dispatch is FALSE-flagged as
unused, and following the warning breaks the build:

```mezze
use std::codec::json::{ Json, parse_str, FromJson }   # FromJson only used via j.from_json {}
let decode: { j: Json } -> Result Reply DecodeError = { j } -> j.from_json {}
# warning: Unused import: 'FromJson' is never referenced  ← WRONG
# remove it → error: Cannot access field 'from_json' on variant type: Json
```

The unused check looks for the identifier as a NAME and does not count method
dispatch (or a `with` constraint, or a `perform`) as a use. BUG 3 is the same
analysis failing the other way — it does not notice a performed effect is unused.
Both point at one weak spot: **usage tracking does not model method-dispatch /
effect discharge as a reference.** Acceptance: an ability/effect used only via
dispatch counts as used (no false warning); an effect performed but never
discharged warns (no false silence).

---

## BUG 4 — FIXED (the part that is ours): packaging leak closed, plugin chatter demoted

**Fixed on `feat/soundness`.**

*The packaging leak, which was the real bug:* `TestNativePlugin` and its
`META-INF/services` entry lived in `interpreter/src/main` and so shipped on the
production service-loader path. Both moved to the test source set. Verified by
scanning every jar under `cli/build/install` — neither the class nor the service
entry appears in any shipped artifact, and `NativePluginTest` still finds the
plugin on the test classpath.

*The plugin chatter:* `loadPluginsViaServiceLoader` logs registrations at FINE
instead of INFO. A registration FAILURE stays at WARNING and now names the
plugin and what to do about it — its natives are missing, so the program is
about to fail somewhere far from the cause. A fresh `mez dev --no-watch` is
clean.

*The incubator notice is hidden by a built app's launcher (2026-12).* `WARNING:
Using incubator modules: jdk.incubator.vector` is written to stderr by
ModuleBootstrap before any Mezze code runs, and no flag turns it off (`-Xlog:disable`,
`-Xlog:all=off`, `-XX:-PrintWarnings`, `--enable-preview` were all measured). Dropping
`--add-modules` would silently disable the SIMD path. The launcher reads stderr through a
named pipe, drops that one line, and still `exec`s java, so signals reach the JVM.
`MEZZE_SHOW_JVM_WARNINGS=1` keeps it. A pipe, not a shell pipeline, is what keeps the `exec`.

### Original report

### Symptom

A normal `mez dev --no-watch` (or `mez build`) prints, before program output:

```
WARNING: Using incubator modules: jdk.incubator.vector
… com.mezze.interpreter.nodes.builtin.NativeDispatch loadPluginsViaServiceLoader
INFO: Registered native plugin: TestNativePlugin (interpreter SPI smoke test)
… INFO: Registered native plugin: PolyglotJsPlugin (mezze-js provider)
… INFO: Registered native plugin: PolyglotPythonPlugin (mezze-python provider)
data  ->  [2.0, 4.0, 4.0, 5.0, 5.0, 7.0, 9.0]
```

### Why it's a bug

- These are internal INFO/WARNING lines from `NativeDispatch.loadPluginsViaServiceLoader`
  and the JVM incubator-module notice. Per `feedback_cli_ux_graceful_errors`,
  JVM/Truffle chatter belongs behind `--verbose`, not in a clean run.
- **`TestNativePlugin (interpreter SPI smoke test)` registers in a PRODUCTION
  run.** A test-only SPI plugin is on the production service-loader path — that is
  a packaging leak, not just noise. It should not be discoverable outside tests.

### Fix

Route plugin-registration + incubator notices through the logger at DEBUG (shown
only under `--verbose`), and exclude `TestNativePlugin` from the production
service-loader manifest (move it to a test-only source set / resources dir).

---

## BUG 5 — FIXED: `installNative` now always sets the freshly-installed toolchain as the default

`./gradlew :cli:installNative` builds a correct native binary and installs it as a
NEW toolchain, but the `~/.mezze/bin/mez` proxy keeps resolving the OLD global
default, so `mez` (and any LSP launched via it) runs stale code until
`mez toolchain default <new-version>` is run manually. This is why BUG 1c (LSP
shows T0206 while the CLI at the same HEAD works) is most likely a stale-toolchain
artifact rather than a live dispatch bug.

FIXED (cli/build.gradle.kts, `installNative`): the task seeded
`~/.mezze/settings.toml` with `default = <version>` ONLY when no `default` line
existed, so every install after the first left the proxy resolving the old
toolchain. It now rewrites the line every time and logs the transition
(`Default toolchain → <new>  (was <old>)`), so a stale default is visible rather
than silent. An explicit `mez toolchain default <v>` afterwards still wins.

On the "two mismatched versions" note: the version is a single configure-time
`val mezzeVersion` shared by every module, and `BuildInfo.VERSION` is generated
from it, so a version bump regenerates the source and forces a recompile — the two
cannot diverge within one invocation. Nothing to fix there.

NEXT for BUG 1c: reinstall, restart the LSP, and re-run the BUG 1 repro. If T0206
persists in the editor at a HEAD where the CLI is clean, there IS a second
dispatch path only the LSP reaches — record which it was.

---

## Pre-existing dispatch bug (folded from deleted `docs/bugs/`)

### FIXED: `.size {}` / `.is_empty {}` on a match-arm-bound seq crashes in CallIndirect

**No longer reproduces** — closed by the dispatch work in this effort. Verified
against the report's source verbatim (with and without the seq import) and locked
by `MatchArmSizeDispatchTest`, which covers the two methods that crashed plus the
`.map{…}.size{}` shape that always worked, so a regression is caught as a
regression rather than rediscovered.

### Original report

```mezze
type T = | Wrap { items: [Int] } |
let n = { t : T } -> match t is
  Wrap { items } -> items.size {}          # crashes at runtime
```

Typechecks (`n : { t: T } -> Int`), fully annotated — a LOWERING bug, not a
typing one. Crashes with
`UnsupportedSpecializationException … CallIndirect … [MezzeRecord, Object[]]`.
A seq bound from a variant payload in a match arm reaches `Sized` dispatch without
a resolvable impl and falls through to the mono/dict path where no dictionary slot
exists for the (derived-ish) `Sized` op. Scope: crashes ONLY for a variant payload
bound in a match arm (seq literal / `let` / record field / param-record-field all
work). `.map{…}.size{}` works — any intermediate call between the binding and the
`Sized` method fixes it, so the receiver reaching dispatch differs by one step.

Same shape as the `Inspect` (`to_dbg`/`to_str`) fix in `TypedASTCompiler.kt`
(~L1360), which was scoped by method NAME; `size`/`is_empty` reach the same broken
path by a different route. Proper fix: **a receiver that arrives at dispatch
without a resolvable impl must not reach CallIndirect at all** — one structural
correction covering both rather than per-method-name special cases. Related:
`project_sized_mut_ability` (receiver-driven same-op dispatch is the mechanism
failing here). Overlaps thematically with BUG 1: both are dispatch reaching a
value whose concrete type the emitter never pinned.

---

## Suggested order for the fixing agent

1. **BUG 5** first (one-liner) — so the LSP/CLI run the same code and BUG 1c
   disappears or proves real.
2. **BUG 1** structural type-application hash — the root fix; removes the
   name-based keying (points 3/4) and the `anonymousImplMethodsByHash` collision.
3. **BUG 2** codec containers — make-list native + `EncodeList`/`EncodeMap` in
   both providers.
4. **BUG 3** usage tracking (both directions) and **BUG 4** log noise — DX.
5. The pre-existing `.size {}`-in-match-arm lowering bug — likely shares BUG 1's
   "no resolvable impl → CallIndirect" root; check if one fix covers both.
6. **BUG 6** (below) is the class all of the above belong to; its master task
   list (Track 1 → Track 2) is the plan. BUG 1's structural type-application
   hash is task B.1 there; the `.size {}` crash is closed by A.2.

Gates for every change: `:typechecker:test` and `:interpreter:test` run
SEPARATELY with `--no-daemon` (`feedback_gate_run_suites_separately`). Strip debug
prints before the full suite (`feedback_no_debug_prints_in_full_suite`). No type
annotation may ever be required to typecheck — if adding one "fixes" a chain, that
is an inference bug (`feedback_no_required_type_annotations`).

---

## BUG 7 — FIXED: a hand-written `impl Ord` ignored by generic consumers

**The most serious defect found in this effort, because it was SILENTLY WRONG and
not only a crash.** Found 2026-09-15 while re-checking GAP #30 (mis-filed as
"fails to type" — it type-checks and then misbehaves at runtime).

### Symptom

```mezze
type P = { k: Int, tag: Int }
impl Ord for P where { lt = { it, r } -> it.k < r.k, le = …, gt = …, ge = … }

let xs: [P] = [{ k = 3, tag = 30 }, { k = 1, tag = 10 }]
xs.min {}                                  # Cannot compare MezzeRecord < MezzeRecord
sorted_set::from_seq { xs = xs }.min {}    # same
```

For a newtype it did not crash — it returned the WRONG ANSWER, because a newtype
wraps an Int at runtime so the primitive fallback agrees with an ordinary
ordering. A deliberately REVERSED newtype Ord returned the smallest where it must
return the largest.

### Two separate causes

**1. The seq operator paths** (`seq::min`, `seq::max`, `seq::sort` over records).
Those calls are monomorphized. Inside a spec, a receiver typed by the generic's
own variable has no dict slot (the spec strips it, the constraint being concrete)
and cannot inline (not a primitive), so `x < acc` fell to the primitive node.
`specEvidenceOpHash` now resolves it from the spec's own recorded evidence
(`Specialization.abilityImpls`). One narrowing remains and is load-bearing: this
applies only to an INLINEABLE op with no dict slot — the case that would
otherwise reach the primitive comparison node.

A second narrowing is GONE. `specEvidenceOpHash` also used to fall back to the
spec's TYPE ARGUMENTS, gated to specs with exactly ONE argument, because with two
(`map::filter` at `Map K V`) the receiver's variable could be either and
resolving against the pile broke seven map/set filter tests. That was a guess
with a guard on it, and **C.1 deleted it outright**: once a specialization
resolves its OWN constraints instead of inheriting its caller's, the evidence is
present wherever it is meaningful. Measured both ways before choosing —
broadening the fallback reproduced exactly those seven failures
(MapIntegrationTest x2, SetMapAdvancedOperationsTest x4, MapModuleTest x1);
deleting it produced none.

Also needed: `prescanForDictMethods` phase 2 now propagates a callee's dict needs
through IMPL-OP bodies, not only top-level lets.

**2. The sorted containers** — a completely different cause, and the long detour
through "whether the element's Ord is used depends on what ELSE is in the
program" was a red herring. **The element's Ord reached the container correctly
all along.** Measured at the native boundary: the stored comparator is called,
calls P's `lt`, returns the right answer, and the set is built correctly ordered
(`to_seq` reads it back sorted, `contains` answers correctly).

`ChainCanonicalizer` was rewriting `__native_sorted_set_min { s }` into
`to_seq { s } |> Min`, and the fused `Min` sink compares with `DirectLessThan`,
which only specializes long/double/String/Frac. So a sorted set built with the
element's own `cmp` closure had that comparator swapped for a primitive `<` at
the moment it was READ BACK. Adding a `min` call to a program is what introduced
the fusable native — which is exactly why the same construction passed when the
program stopped at `size`.

**Fix**: `Min`/`Max` no longer fuse over a container that owns its ordering
(`ownsItsOrdering` in `ChainCanonicalizer`). Nothing is lost —
`__native_sorted_set_{min,max}` are the ONLY bare min/max element natives that
exist (every other collection's `min` is a Mezze `reduce` over the element's Ord,
which never reaches the canonicalizer), and the native reads `elements[0]` in
O(1) where the fused form rescanned in O(n). BUG 8 was the same family: a fused
numeric pipeline firing on values it cannot compare.

### What the investigation ruled out

Each of these was tested, not argued, and each is recorded because it looked
convincing:

- *A name collision on `min`.* Five of the stdlib's six `min` declarations carry
  `with Ord 'a`, so resolving to the wrong one would explain it exactly. A
  uniquely-named probe with the identical body failed identically.
- *The lambda-hash collision.* `sorted_set.mz` holds EIGHT byte-identical
  `{ a, b } -> if a < b …` comparators, `hashExpr` is type- and
  environment-blind, and the dedupe is first-occurrence-wins — 15 declarations
  across `sorted_set`/`deque`/`seq` collapse onto two hashes. Real, and measured,
  but not this bug: salting them apart changed nothing. Not kept, because salting
  by enclosing HASH also makes a `newtype` declaration change an otherwise
  identical program's IR (`NewtypeErasureIRTest` catches that).
- *The solver, monomorphizer and call-site rewriting.* All correct: `from_seq`
  gets the same spec with `abilityImpls=1` in passing and failing programs, the
  same site rewrite, and every specialized body is right — including `min`'s,
  which is a clean `CallNativeIR(__native_sorted_set_min)`.

### Tooling notes for anyone tracing something similar here

Three false signals cost a round each: `NativeDispatch` and
`NativeDispatchScalarNode` are NOT on the live path (natives are bytecode
operations, so probes there never fire); `MezzeLanguage.getCachedStdlibCallTarget`
serves USER functions too, at its route 2, so resolving through it does not mean
"stdlib"; and IR dumps must filter on `op=LT` — `"LessThan"` is the runtime
node's name and never appears in IR, so that filter reports a false negative.

The probe that finally located it was dumping the entry FunctionIR at
`MezzeLanguage.compileEntryFn`, where the `FusedChainIR(… sink=Min, fallback=
CallNativeIR(__native_sorted_set_min))` is plainly visible.

### Why the existing gates missed it

`ElementInstanceMatrixTest` has exactly the two blind spots that hide this: its
element type is a NEWTYPE (where the primitive fallback agrees), and it exercises
`min_by`/`max_by` (an explicit key function) rather than the operator-based
`min`/`max`/`sort`.

### Acceptance

`SortedContainerReadBackTest` — 19 cases, all passing, none disabled, including
the REVERSED-Ord newtype that detects silent wrongness rather than a crash.

---

## BUG 10 — FIXED: the `_by` fusions compare the KEY with a primitive `<`

Found 2026-09-16, immediately after BUG 7's sorted-container half, by asking
whether that fix's siblings shared the hazard. They do.

### Symptom

```mezze
type K = { n: Int }
impl Ord for K where { lt = { it, r } -> it.n < r.n, … }
type P = { k: K, tag: Int }
let xs: [P] = [{ k = { n = 3 }, tag = 30 }, { k = { n = 1 }, tag = 10 }]

xs.min_by { f = { x } -> x.k }        # Cannot compare MezzeRecord < MezzeRecord
xs.max_by { f = { x } -> x.k }        # same
xs.sort_by_key { f = { x } -> x.k }   # same
xs.min_by { f = { x } -> x.tag }      # OK — primitive key
```

And the serious case, which does not crash: a NEWTYPE key whose Ord disagrees
with the wrapped type's returns the WRONG ELEMENT, exactly as BUG 7 did.

### Cause — a deliberate exclusion whose premise had rotted

`min_by`/`max_by`/`sort_by_key` are `{ xs: ['a], f: { x: 'a } -> 'b }
with Ord 'b`. The stdlib implements each by handing `*_with_cmp` an explicit
comparator built from the key's Ord — correct, and it is what the non-fused path
runs. `ChainCanonicalizer` fuses the call into a `MinBy`/`MaxBy` sink, and
`BytecodeCompiler`'s `MinMaxByKey` case emits the key comparison as
`beginDirectLessThan()`, which only specializes long/double/String/Frac. **The
supplied comparator is discarded.**

Same family as BUG 7's sorted-container half and BUG 8: a fused fast path
substituting a primitive operation for one that needed an instance.

### Layer 1 — the fusion half — FIXED

The decision needs the KEY'S TYPE, so the compiler now makes it where the solved
type is in hand and CARRIES it: `FunctionIR.returnOrd: OrdKind?`
(`DIRECT` = long/double/Str/Frac, what the Direct comparison nodes specialize;
`INSTANCE` = needs the type's own `Ord`; null = undecided). `ordKindOf` in
`TypedASTCompiler` computes it from the body's solved type, and
`classifyMinMaxByMode` declines the fusion unless it is `DIRECT` — null declines
too, because fusing on a guess is what caused this.

A NEWTYPE answers `INSTANCE` even when it wraps an Int. That is the whole point:
`newtype R = Int` with a reversed `Ord` compares as a long at runtime, so the
primitive path agrees with the WRAPPED type's order and silently contradicts the
one the author wrote.

Verified: the primitive-key fast path still fuses (`min_by`/`max_by` on an Int
key pass), and the record-key path no longer silently discards the comparator.

### Layer 2 — the fallback was equally wrong — FIXED by C.1

Declining the fusion is not enough, because the NON-fused path loses the
instance too. Measured:

```
[spec] min_by@seq.mz:310  typeArgs=[P{k: K{n: Int}}, K{n: Int}]  impls=0
```

The type arguments are fully concrete — `'a = P`, `'b = K` — and yet the
specialization carries **no evidence at all**. So inside it, `specEvidenceOpHash`
has nothing in `Specialization.abilityImpls` to consult, and its type-args
fallback declines because there are TWO arguments and the receiver's variable
could be either. The comparator's `<` then reaches the primitive node.

The gap is precisely located:

- `MonoDriver.seedFromMethodCall` builds its `SpecRequest` with
  `abilityImpls = emptyList()` — method-style calls record no evidence.
- `Monomorphizer`'s transitive worklist passes `r.inst?.abilityImpls` — the
  ENCLOSING instance's evidence — instead of resolving the CALLEE'S OWN
  constraints against the callee's now-concrete type arguments. Instrumenting
  `resolveAbilityConstraints` shows only the impl op `min_by@677` ever reaches
  it; the module-level `min_by@310`, the one that actually carries
  `with Ord 'b`, never does.

**Fixed**: `Monomorphizer` now takes a `resolveEvidence` callback — supplied by
`MonoDriver`, which owns the impl set, so there is ONE rule for what discharges a
constraint rather than two — and a transitive specialization resolves its own
constraints instead of inheriting the caller's.

The change is deliberately additive: a site that already carries evidence keeps
it untouched, and only the empty case is filled in. `abilityImpls` feeds
`specializedHash`, so re-deciding evidence for sites that already had an answer
would renumber specializations wholesale — which is how a broader version of
this resolution previously broke seven map/set filter tests. Both gates are green
with no filter regressions.

### Why it was not fixed alongside BUG 7

BUG 7's half was fixable by refusing to fuse, because
`__native_sorted_set_{min,max}` are the only bare min/max element natives and the
native is O(1) — nothing profitable was lost. **That argument does not transfer.**
`min_by` over an Int key is a genuine, perf-critical fast path, so the fusion has
to stay and the decision has to be made on the KEY'S TYPE.

That type is not available. Measured: the key lambda for an Int key and for a
record key compile to STRUCTURALLY IDENTICAL IR —

```
ReadFieldIR(record=ReadLocalIR(slot=0, kind=OBJECT, typeTag=null),
            fieldName=<tag|k>, fieldIndex=-1)
```

— differing only in the field NAME, and `FunctionIR.returnType` is null for both.
There is nothing to branch on. A runtime dispatch on the key's class is not an
option either: that is a name/structure lookup in the hottest loop the compiler
has.

So this is blocked on the key type being CARRIED rather than reconstructed —
tasks **C.1** (solver records evidence per constraint per node) and **A.2**
(builder reads types by NodeId; a miss is an ElaborationError, never a fresh
var). It is the first demonstrated failing case those tasks own, and should serve
as their acceptance test.

### Acceptance

`KeyedFusionOrdTest` — 7 cases, all passing, none disabled: 3 guard the
primitive-key fast path (which still fuses) and 4 cover the broken orderings,
including the reversed-newtype case that detects silent wrongness rather than a
crash.

---

## BUG 11 — FIXED: a generic `with Ord` body compares a newtype by its WRAPPED order

Found 2026-09-16 while probing C.3's evidence selection. The probe was hunting a
wrong ref being picked among several; what it found is that even a SINGLE
constraint gets this wrong.

### Symptom

`B` wraps an Int and its `Ord` is deliberately REVERSED, so `B.(1) < B.(3)` is
False. Every concrete path agrees. Only the generic one does not:

| path | answer |
|---|---|
| `B.(1) < B.(3)` — operator, concrete | false |
| `B.(1).lt { r = B.(3) }` — method, concrete | false |
| `let f: { x: B, y: B } -> Bool = …` — concrete annotation | false |
| `[B].min {}` — through seq (BUG 7's fix) | 3 |
| `let g: { x: 'b, y: 'b } with Ord 'b -> Bool = { x, y } -> x < y` | **true** |

Silent wrongness, not a crash — the same shape as BUG 7 and BUG 10. A newtype is
erased to its wrapped value at runtime, so a primitive comparison agrees with the
WRAPPED type's ordering and quietly contradicts the one the author wrote.

**SCOPE, widened 2026-09-16.** This is not confined to `min_by`-shaped calls or
to any particular position. ANY comparison in a generic `with Ord` body is
affected — `{ x, y } -> if x < y then 1 else 2` at `'a = R` answers 1 where 2 is
correct, and it answers the same wrong way whether the comparison sits in a plain
body, inside an `if`, or inside a `perform`'s handler parameters. A concrete
annotation on the same function is correct. That makes this the broadest
remaining soundness defect in the plan: every generic ordering over a newtype
whose `Ord` disagrees with the type it wraps is silently wrong.

### Cause

Compiling the impl op shows the generic's `<` lowered to

```
CallIndirectIR(function=ReadFieldIR(record=ReadLocalIR(slot=2), fieldName="lt"),
               arg=MakeRecordIR([it = x, r = y]))
```

— a DYNAMIC field read named `lt` off `x`, which at runtime is a raw long. The
compiler emits that shape when the receiver has no type, and the receiver has no
type because of `TypedAstBuilder`'s binding fallback:

```kotlin
else structuralBindings[name] ?: MezzeType.VarType(TypeVar.freshWithName(name))
```

When neither the solver nor the structural read supplies a type, the binding gets
a FRESH VARIABLE — and a fresh variable is indistinguishable from a legitimately
polymorphic one, so nothing downstream can tell that the compiler simply did not
know. Instrumenting that site shows real cases arriving with
`solver=[] structural=[]`.

That fallback is exactly what task **A.2** removes ("builder reads types by
NodeId; a miss is an ElaborationError, never a fresh var").

**A.2 measured it (2026-09-16).** `ElaborationMissCensus` counts every fresh var
the builder mints: **125 distinct sites**, all in the stdlib (`async.mz`,
`json.mz`, `jvm.mz`, `stm.mz`, `http.mz`, `channel.mz`), each a match-case
binding. So a hard `ElaborationError` today would fail 125 sites at once —
measured, not guessed.

Ungating the structural read (dropping `typingImplOpBody`) recovers **101 of the
125** and breaks exactly **four** codec tests: `JsonDecodeExhaustiveTest` ×3 and
`UserDecodeAbilityTest`. Those are the same four A.1 hit, because codec decode
bodies depend on these bindings being FRESH VARIABLES; preferring ground types,
preferring the declared shape, and a strictly-additive merge were all tried
during A.1 and all broke them. So that half is blocked on **A.3** (generate codec
impls into the resolved module, like derived impls), not on a better heuristic.

**And it does not fix THIS bug.** With the structural read ungated, both generic
cases still fail — because the receiver here is a LAMBDA PARAM typed `'b`, not a
match binding. A lambda param typed by a constraint variable is legitimately
polymorphic, so the dict path owns it, and the defect is in how that path lowers
`<` for an erased newtype. BUG 11 therefore is NOT an instance of the
match-binding fresh-var hole, which the first writeup assumed; the two are
neighbours, not the same thing.

Related and already fixed as part of this investigation:
`patternBindingTypes`'s `ParsedNewtypePattern` arm returned `emptyMap()`,
dropping the inner pattern entirely so `B.(x)` never typed `x` structurally. That
is now recursive against the wrapped type. It does not fix this bug (the repro
does not reach the structural read at all) but it closes the same one-sidedness
the seq arm was hardened against.

### The actual cause, and the fix

`TypedAstBuilder` deliberately refused to type any impl-op body whose receiver is
a NEWTYPE:

```kotlin
val seedThisOp = !receiverIsNewtype && …
```

The reason was real and written down: a newtype's impl bodies exist to UNWRAP
(`match it is Money.(a) -> a < b`), and with `it` typed as Money the binding `a`
was NOT the wrapped Int, so `a < b` dispatched Money's OWN `lt` through the
enclosing dict slot — unbounded recursion, StackOverflow
(`NewtypeInUseRuntimeTest`).

But the premise was a second defect, not a law. `patternBindingTypes`'s
`ParsedNewtypePattern` arm returned `emptyMap()`, dropping the inner pattern
entirely, so `a` was never typed from the payload at all. It now resolves the
newtype's payload through the registry — note `declaredShape` opens a newtype
into a VARIANT with one constructor, not a `NewtypeType`, and the registry says
whether the payload is the wrapped record directly or the synthesized
`{ val: T }`.

With `a` correctly typed as the wrapped Int, `a < b` is an Int comparison that
CANNOT re-enter Money's `lt`, so the exclusion is unnecessary and is gone. And
with it gone, newtype impl bodies are typed, the receiver is typed, `<` no longer
lowers to a dynamic field read, and the author's ordering is the one used.

Removing the exclusion also typed **29 previously-untyped impl-op parameters**
(`Int`, `Float`, `Nat`, `MutBytes`, `MutString` — every builtin newtype), which
the 0.2 ratchet caught as stale baseline entries. The baseline is down from 911
to 882.

### Acceptance

`GenericNewtypeOrdTest` — 6 cases, all passing, none disabled.
`NewtypeInUseRuntimeTest` still green, so the StackOverflow the exclusion existed
to prevent does not return.

---

## BUG 12 — FIXED: a value rendered differently depending on its DEPTH

Found 2026-09-16 while starting D.1, by testing a claim rather than accepting it.

### Symptom

```mezze
newtype Money = Int
type Tree = | Node { child: Tree, amt: Money }, Leaf |

Node { child = Leaf, amt = Money.(5) }.to_dbg {}
# Node { child = Leaf, amt = Money.(5) }                          correct

Node { child = Node { child = Leaf, amt = Money.(7) }, amt = Money.(5) }.to_dbg {}
# Node { child = Node { child = Leaf, amt = 7 }, amt = Money.(5) }   WRONG
```

The same value, one level deeper, loses its newtype rendering.

### Cause — a documented invariant that was not true

`PrintType`'s own header claimed:

> TOTAL BY CONSTRUCTION: there is deliberately no Opaque / fallback case.

and of `Dynamic`:

> This is NOT a fallback for concrete types: the builder emits it ONLY for a
> genuine VarType … Nat/Frac/Newtype/Char can only reach here behind an
> unconstrained type variable — i.e. never as an actual runtime value.

The VarType half is TRUE, and is now pinned by a test: a generic `'a` carrying a
newtype renders correctly, because the call is monomorphized and the builder sees
`Money`.

But `Dynamic` had a SECOND emitter the claim did not mention —
`PrintTypeBuilder.guardedByName` cut recursion with it:

```kotlin
if (!building.add(name)) return PrintType.Dynamic
```

That fires for a CONCRETE type, and everything below the cut renders from the
runtime value alone. Which is lossy for exactly the four shapes `PrintType`
exists to disambiguate: a newtype erased to its payload, `Nat` vs `Int` (both
Long), `Frac` vs an ordinary two-field record, and a one-character `Str` vs
`Char`.

### Fix

Not a wider `Dynamic`. A cyclic TYPE still has a finite SHAPE, so the cut now
emits a BACK-REFERENCE the printer follows: `PrintType.Ref(name)` marks the
cycle and `PrintType.Recursive(defs, root)` carries the definitions it resolves
against. The wrapper is produced only when a cycle was actually encountered, so
every non-recursive shape is byte-identical to before — confirmed across
`InspectRenderingGoldenTest`'s 617 pinned assertion sites.

The printer threads the definition table through `render` and its helpers, and an
unresolvable `Ref` throws rather than degrading, so a builder that emits a
back-reference without its table fails loudly.

### Acceptance

`RecursivePrintTypeTest` — 3 cases: above the cut, below the cut, and the VarType
half of the original claim, which is kept as a guard so a future
monomorphization change cannot quietly reintroduce the lossy path.

---

## BUG 13 — FIXED: collections enforce the newtype rule; the codec half was a top-level-expression hole

Found 2026-09-16 by testing the owner's stated rule rather than assuming the
compiler enforced it.

### The rule

**A newtype derives `Inspect` and NOTHING else.** `Eq`, `Ord`, `Hash`, codecs and
every other ability must be a hand-written `impl`. A newtype is a DISTINCT type
from what it wraps, so wrapping an `Int` does not make it comparable, ordered or
hashable — the author says what those mean. It is the rule that makes BUG 7, 10
and 11's reversed-`Ord` tests meaningful in the first place.

### Symptom — the rule holds for operators and not for collections

```mezze
newtype UserId = Int

UserId.(1) == UserId.(1)     # correctly REJECTED: "Cannot use '==' with UserId"
UserId.(1) < UserId.(2)      # correctly REJECTED
UserId.(1).to_dbg {}         # correctly WORKS — Inspect is the one freebie

set::from_seq { xs = [UserId.(1), UserId.(1)] }.size {}   # 1  — DEDUPED
set::from_seq { xs = [UserId.(1)] }.contains { x = UserId.(1) }   # true
map::empty {}.insert { k = UserId.(1), v = 1 }.size {}    # 1  — accepted
```

A `Set` cannot decide membership without `Eq`, and `UserId` has none — so it
compared STRUCTURALLY, using an equality the author never wrote. That is the
same silent substitution as BUG 7/10/11, reached through a different door: the
collection natives get to `Eq` without passing through
`DerivabilityRules.canDeriveAbilityStructurally`, which is where the newtype rule
is enforced.

Codec flavour of the same gap:

```mezze
UserId.(1).encode { config = json::json_default }
# RuntimeException: Expected record for field 'encode', got: Long
```

A missing `Encode` impl surfaces as a RUNTIME crash on the erased payload rather
than a compile error.

### Fix

This is T1.4's real content, now with a concrete failing case behind it:
`Map 'k` / `Set 'a` must REQUIRE `Hash + Eq` on their element, so a newtype
without those impls is rejected at the call rather than silently compared. Note
the owner's decision closes T1.4's other half: there is NO opt-in syntax — no
`deriving` clause, no structural Hash for newtypes. The author writes
`impl Hash for UserId where { … }` like any other ability.

Sequencing caution: adding `with Eq 'a` to the collection signatures moves these
from silently-wrong to loudly-rejected, which is the safe direction, but it is a
stdlib-wide signature change and every call site that relies on the current
permissiveness will surface at once.

### Outcome (2026-09-19)

The COLLECTION half was already closed by T1.4's element-evidence work: `Set`,
`Map` and `contains` all reject a newtype element with no `Eq`, measured, and
those cases have been enabled and passing.

The CODEC half turned out not to be about codecs at all. Measured:

    UserId.(1).encode { config = json::json_default }      crashed at runtime
    let v = UserId.(1).encode { … }                        correctly REJECTED

The difference is the POSITION, not the ability. A module's trailing expression
is solved separately from its bindings, and the filter deciding what that solve
reports kept only two error kinds. Field resolution was excluded with the
reasoning that the global solver owns it — and `collectGlobalConstraints` strips
`HasField` before the global solve, so "deferred" meant "dropped by both". Any
unknown method reached the runtime this way:

    (1).zzz {}                 accepted, then "Expected record for field 'zzz', got: Long"
    UserId.(1).nonexistent {}  same
    let v = (1).zzz {}         correctly rejected all along

This is the THIRD time this one block has been widened for the same reason
(constructors, then ability obligations, now fields), which is why the fix comes
with `TopLevelExprRejectionTest` asserting the general invariant — the same
program is rejected in both positions — rather than three more one-off cases.

Two halves of `HasField` had to be separated to do it, and they are separated by
a typed code rather than by message text: the field is ABSENT (scalar receiver,
opaque newtype, record without it), which can never become valid later and is
reported; or its TYPE is not yet reconciled, which the global solver genuinely
does own — surfacing that one rejected a legitimate nested-`Result` flatten,
which the typechecker gate caught.

### Acceptance

`NewtypeDerivesOnlyInspectTest` — all 7 cases enabled and passing, no `@Disabled`
left. `TopLevelExprRejectionTest` — 4 cases pinning top-level/bound symmetry.

---

## BUG 8 — FIXED: the fused LONG pipeline fired on a seq of records

Found 2026-09-16 while tracing BUG 7 — the sorted-container round trip was dying
here rather than in any comparison.

`FusedLongPipeline` is a numeric fast path: its loop reads every element with
`((Number) raw).longValue()`. The classifier that chooses it works from the SHAPE
of the call chain, and `SinkIR.ToSeq` / `ToList` mapped unconditionally to
`FusedSinkMode.Materialize`, which on its own admitted a chain into the pipeline.

Materialize is the odd sink out. Every other one that enters here — sum, a
numeric fold, a reduce with a long op — only makes sense over numbers.
`to_seq`/`to_list` are TYPE-PRESERVING and say nothing about the element, so a
seq of records reached the loop and died with `MezzeRecord cannot be cast to
Number`.

Fix: a Materialize sink is not by itself a reason to fuse. With STAGES present
the pipeline is constrained back to numbers anyway —
`tryBuildFusedLongPipeline` rejects any stage whose operand is not a long
literal — so the term now requires one, which makes it redundant with `hasStages`
and is deliberately written that way so the condition reads as the rule.

`FusedPipelineElementTypeTest` covers it, including the numeric case the fusion
exists for (still fused) and the `sorted_set` of Ints control (still works). Note
the plain chains — `size`, `fold`, `filter`, a generic element type — all passed
BEFORE the fix; only the sorted-container route reached the bad path, which is
why this survived the perf suites.

---

## BUG 9 — FIXED: two abilities with the same operation name collided

Found 2026-09-16 while assessing task C.2. **Silent wrong answer, no error.**

```mezze
ability Weigh for 'a where { rank: { it: 'a } -> Int }
ability Price for 'a where { rank: { it: 'a } -> Int }

type Item = { n: Int }
impl Weigh for Item where { rank = { it } -> it.n }
impl Price for Item where { rank = { it } -> it.n + 100 }

let both: { x: 'a } with Weigh 'a, Price 'a -> Int = { x } ->
  Weigh.rank { it = x } + Price.rank { it = x }

both { x = { n = 3 } }      # returns 6; must return 106
```

Both calls dispatched `Weigh.rank`. `Price`'s implementation never ran.

### Fixed: the CONCRETE receiver

The typechecker knew the ability per call site all along — `MethodCallInfo`
carries `abilityName`, and it is `Weigh` for one call and `Price` for the other.
Emit dropped it, leaving the compiler to re-resolve through
`tryResolveAbilityOp`, whose index is keyed on the operation NAME: both impls
target `Item`, so the receiver could not choose and the first won. Emit now
resolves the impl from the recorded ability and writes it out by hash.

Deliberately narrow — it applies only when more than one ability DECLARATION in
scope has an operation of that name. Where the name is unambiguous the existing
path is already right, and every ability method call is far too much surface to
change for a bug that needs the ambiguity to exist. The ability is matched by
declaration HASH (the part a name cannot distinguish, and the whole reason this
exists); the impl's target is matched by name, which is all
`AbilityImplInfo.targetTypes` holds and only has to separate impls within one
ability.

This is the shape **C.3** generalizes: emit the evidence, do not re-resolve.

### Also fixed: the GENERIC receiver — task C.2 landed

`MagicParams.dictKey(methodName, typeVar)` builds `"rank@a"` — method name plus
type variable, no ability. `Weigh.rank@a` and `Price.rank@a` are therefore the
same slot, and whichever is filled first answers for both. It is the same class
as BUG 1: a NAME standing in for an identity.

The per-VARIABLE half of the keying already works — one ability's `rank` on two
different type variables resolves correctly (`__dict_rank@a` vs `__dict_rank@b`),
which the second test in `DictKeyAbilityCollisionTest` pins.

### How (C.2)

`TypedASTCompiler.normalizeDictKeys` is where the two collapse:

```kotlin
raw.groupBy { methodOfKey(it) }.flatMap { (method, keys) ->
    val vars = keys.mapNotNull { typeVarOfKey(it) }.toSet()
    if (vars.size >= 2) keys.filter { … } else listOf(method)   // ← one plain slot
}
```

Traced: a function constrained `with Weigh 'a, Price 'a` raises `rank@a` from both
calls; they group under `rank`; `vars.size == 1`; the result is a single plain
`rank` slot serving both. Confirmed by probe — `dictMethodsForHash[generic]` is
exactly `[rank]`.

The grouping key has to become `(ability, method)`. The obstacle is getting the
ability THERE: the scan consults `abilityOpIndex`, which is keyed on the operation
name and by construction cannot separate them.

**Both evidence channels already exist and are both empty** — which is C.3 stated
as a fact rather than a plan:

- `TypedCall.instantiation.abilityImpls` is on the emitted node and serialized.
  Probed at the failing call sites: `[]`. And `grep '\.instantiation'` in
  `TypedASTCompiler` returns NOTHING — the compiler never reads it even when it is
  populated.
- `ConstraintResult.MethodCallInfo.abilityImpls` is the typechecker-side twin.
  Also empty. Its sibling `abilityName` IS populated and correct per call site,
  which is what the concrete-receiver fix uses.

For a GENERIC receiver the IMPL genuinely is not known at the call — it arrives
through the caller's dict — so `AbilityImplRef`, which requires an impl hash, is
the wrong shape. What has to be carried is the ABILITY. `MethodCallInfo`
already has it and the builder drops it; one optional `abilityHash` on the emitted
method-call node would carry it to the compiler, and then five coordinated reads
follow: the prescan key (`scanExprForVarTypeMethods`), `normalizeDictKeys`'
grouping, `enclosingDictSlotIn`'s match, and the two injection sites.
`methodOfKey` must keep working throughout — it feeds the op index and the
runtime's primitive fallback.

### Acceptance

`DictKeyAbilityCollisionTest` — all three pass, nothing disabled.

---

## BUG 6 — CLOSED as a class: types are CARRIED, and instances decided by evidence

**This is the class BUG 1 and the `.size {}` crash are instances of.** Landed
work on `feat/soundness` (`1c8ce2802` on main, `8270986b2` on the branch)
fixed the visible symptoms for Eq/Ord; the master task list below removes the
class. Cross-references: BUG 1's "structural type-application hash" is task
**B.1**; the `.size {}` match-arm crash is what task **A.2**'s invariant turns
into a compile error.

### Symptom (measured 2026-09-12/13, all fixed unless marked OPEN)

- `[T] == [T]`, `[[T]] == [[T]]`, `List T == List T` ignored the element's Eq
  (structural natives, receiver dropped by the Monomorphizer's ByHash rewrite).
- A derived record/variant `==` was a Java `deepEquals`: `{ p = P(1,10) } ==
  { p = P(1,99) }` with a newtype `P` whose Eq compares only `x` answered
  `false`; same for `Some P`, `Ok P`, user `Tree`/`Box 'a`/`Pair 'a 'b`.
- A hand-written `impl Ord for Tree` with `a < b` on pattern-bound payloads
  crashed (`Cannot compare MezzeRecord < MezzeRecord`) — impl bodies were
  compiled UNTYPED, so every `==`/`<` inside fell to the structural default.
- `Result 'a 'e` could hold only ONE `__dict_eq` (dicts keyed by method NAME).
- `impl Eq` on a record that derives Eq was silently accepted as an override.
- CLOSED 2026-09-20. The allowlist
  (`interpreter/src/test/resources/native-structural-compare-allowlist.txt`) is
  EMPTY, down from ~50. `SortedSet`/`SortedMap` carry their comparator from
  construction (T1.3). There IS a `Hash` ability and a hand-written
  `impl Hash` is honoured — verified with a newtype whose `Eq` and `Hash` both
  compare `mod 10`.

  The last entry was `SortedMapNatives.compare`, and it hid two defects. Its
  `impl Ord for SortedMap 'k 'v` declared `with Ord 'k, Ord 'v` and used only
  `'k`: the VALUES were ordered with the KEY's comparator, so a value type's own
  `Ord` was silently ignored. And `compareMaps` walked
  `getKeysInternal().length` — the BACKING ARRAY's capacity, not the entry count
  — so it compared pairs of nulls past the end, and its final length compare
  asked which CAPACITY was larger, making a one-entry and a three-entry map
  answer EQUAL. Both are fixed and pinned by `SortedMapValueOrdTest`. A dead
  private `compare(Object, Object)` that ordered records by
  `System.identityHashCode` — wrong and unstable across runs — was deleted with
  them; nothing called it.

### Status of the five diseases (all settled; remaining work is tracked, not here)

1. Types reconstructed → the elaboration baseline is 861 rows → 3. The
   remainder is `intersperse` and `flatten`, tracked separately.
2. Two representations per type → B.1 DELETED all six dedicated container
   nodes; a builtin container has exactly one form.
3. Dictionaries keyed by method name → now per (ability hash, type var).
4. Implicit instances → derived Eq is a real impl; Inspect is the one freebie
   a newtype gets, which is the owner's rule, not a gap.
5. Duplicated logic → task F merged the derive predicate, the substitutions and
   `typeMatchesTarget`.

Two known soundness risks that outlived this section are tracked on their own:
ability constraints compared by NAME rather than hash (AnnotationValidator,
TypeValidator), and `saltedLambdaHash` being type-blind so the dedupe can
discard a body a call site needed.

### Root cause, as originally diagnosed (five diseases, one class)

1. **Types reconstructed, not carried.** The solver produces a substitution +
   side tables keyed by `Loc` (`matchCaseBindings`, `constraintResults[name]`);
   `TypedAstBuilder` re-walks the parsed AST, looks types up, and falls back to
   a fresh `unknown` VarType on every miss; impl bodies are solved by
   `ImplValidator` and the solution is thrown away. `TypedASTCompiler` then
   guesses types back from shapes: `resolveVariantReceiverType`,
   `extractConcreteElementTypeFromExpr`, `structuralElem`,
   `structuralConstraintTypes`, `bindConstraintArgsViaArg`,
   `containerElementType`, `resolveDictFromSpecTypeArgs`,
   `specBoundReceiverType`, the #13/#346 recoveries. Each covers one shape.
2. **Two representations per type.** `SeqType` vs `TypeApplication("Seq")`,
   `RecordType(Declared)` vs `TypeApplication("R")`, `VariantType` vs
   `TypeApplication("Option")`, `NewtypeType` vs its application — and (BUG 1)
   a type application whose identity is only its constructor's hash.
3. **Dictionaries keyed by method name** (`__dict_eq`, one per function); call
   sites re-resolve impls from arg types. Now per-type-var (`__dict_eq@a`) as a
   stopgap; the solver already knows the evidence and discards it.
4. **Implicit instances.** Derived Eq existed only as a boolean in the checker;
   the compiler had a parallel notion (deep-equals) and they disagreed. Fixed
   for Eq (`DerivedImplGenerator`); Inspect still implicit.
5. **Duplicated logic.** Two `canDeriveAbility`, three `substituteTypeParams`,
   several unifiers; mono keys specializations on laundered surface types.

### What is landed (on main `1c8ce2802` + branch `8270986b2`)

- Coherence: `impl Eq` on a deriving record/variant → V0407 duplicate; the
  stdlib's redundant `impl Eq for Option/Result` removed.
- Derived Eq is a compiler-GENERATED impl (`typechecker/derive/
  DerivedImplGenerator.kt`, `ContextBuilder.deriveAbilityImpls`, anonymous
  shapes via `AbilityChecker.registerDerivedShapeImpl`), with explicit
  `with Eq 'a` so a newtype without Eq poisons every containing shape at the
  use site (`DerivedEqRequiresFieldEqTest`).
- All ability-impl op bodies are typed (params from the ability's declared
  signature, structural match-binding typing) except codec-flavored ones.
- Per-type-var dict slots (`MagicParams.dictKey`), instance-head binding at
  call sites and inside mono specs; `TypedTypeDecl.typeParams` populated (was
  always empty); mono no longer picks an impl for an unbound constraint var.
- `NativeEvidenceGateTest`: ratchet — a collection native that compares/orders/
  hashes elements structurally beyond the allowlist fails the build.
- Tests: `SeqUserTypeCompareTest` (52), `UserContainerInstanceTest` (14),
  `DerivedEqRequiresFieldEqTest` (9), fixtures moved to newtypes.

### Master task list

Track 1 — element instances flow everywhere (~2 weeks)

- **T1.1** DONE — ratchet gate + user-container tests + typed impl bodies.
- **T1.2** Thread evidence through the remaining structural natives until the
  allowlist is empty (List/Deque/NEL/Seq: contains, index_of, last_index_of,
  min_by/max_by, sort_by_key, is_sorted*, binary_search/lower/upper_bound,
  dedup/distinct; Map/Set: min/max key/value, min_by/max_by). Pattern = Seq's
  post-#23 shape (`stdlib/std/collections/seq.mz`: `*_with_cmp`/`*_with_eq`
  helpers with a declared comparator param, `with Eq/Ord 'a` on the pub let).
  Delete the 24 dead natives (`__native_list_min/max/sort/is_sorted*`, …).
- **T1.3** Sorted containers CARRY their comparator from construction
  (`add`/`from_*`/`singleton` already have `with Ord 'a`; store the Mezze cmp
  in `MezzeSortedSet`/`MezzeSortedMap`, use it for every later op; delete
  `compareElements`).
- **T1.4** `Hash` ability (`std::abilities::hash`, derived structurally like
  Eq; newtypes derive nothing → OWNER DECISION: `newtype X = T deriving Eq,
  Ord, Hash` opt-in); `Map 'k`/`Set 'a` require `Hash + Eq`; natives take
  hash+eq, structural fast path only when provable from the type.
- **T1.5** Combinatorial gate: shapes {record, variant, newtype, Option,
  Result, anon record, user Tree/Box} × containers {seq, list, map, set,
  sorted*, deque, NEL} × abilities {Eq, Ord, Inspect} × ops, asserting the
  instance is honoured.

Track 2 — elaborate once (~7–9 weeks, each phase mergeable behind a flag)

- **0.1** RE-SCOPED by measurement (2026-09-15). The stated motivation — that
  side tables keyed by `Loc` lose entries when two nodes share a location —
  **does not hold today**. Across 21,389 stdlib expression nodes, no location is
  used by more than one node (`LocKeyCollisionMeasurementTest`, kept as a
  ratchet); and with temporary instrumentation in the constraint accumulator
  over 67 stdlib modules, no side-table write ever replaced an entry with a
  DIFFERENT value. The 983 gaps 0.2 found are therefore NOT Loc collisions —
  they are the solver having no entry to record in the first place. `NodeId` is
  still worth having as the identity A.2's `ElaborationError` names, but it is
  not producing wrong types today, and a 60-site key-type refactor ahead of
  **A.1** (where 566 of the findings live) would be effort spent off the
  critical path. Near miss worth knowing: `ParsedIf.toMatchExpr` gives the
  synthesized match AND both of its cases the same `loc` as the original `if` —
  harmless only because those cases bind nothing.
- **0.2** DONE — `ElaborationInvariants` + a ratchet in both gates.
  Measured over the typed stdlib, and corrected twice since: **689** declarations
  with an unbound type variable, **193** with an untyped parameter, **3** reading
  a field off a receiver with no type (baseline:
  `typechecker/src/test/resources/elaboration-invariant-baseline.txt`). Almost
  all of it is in impl operations, which is what A.1 changes. The 24 include
  `impl NumAdd Int for Float { add = { it, r } -> it + r.to_float {} }` —
  `r.to_float` dispatching on something the compiler cannot name.
  Two corrections to the CHECK itself, both of which mattered: a lambda's own
  signature binds for its body (without that it flagged every generic function in
  the stdlib, since a scheme is normalized to `'a` while its body carries the
  solver's `'m802`), and a var-typed PARAMETER is only a gap when the variable is
  bound nowhere — `pair_up: { a: 'a, b: 'a }` is correct code, and treating it as
  untyped accounted for 79 of the original 272.
  `UserCodeElaborationGateTest` asks the same of ordinary programs and states
  each one's gaps inline: a match-arm-bound seq still types as literal
  `unknown` at `.size {}`, a fully annotated polymorphic helper's parameters
  are still bare fresh variables, and one chained call with an inline lambda
  leaves seven nodes untyped.
- **0.3** DONE — `HeuristicDeletionAcceptanceTest`: one test per heuristic,
  named after it, each running a program whose ANSWER depends on the right
  instance (a newtype whose `eq` compares mod 10, so a structural fallback
  answers differently rather than quietly working). A control proves the
  fixture discriminates. A.4 deletes a heuristic and runs the test named after
  it, instead of deleting and hoping.
- **A.1** LANDED (partly; the rest is blocked on A.3 and B.1).
  `ImplValidator.validateImplOperationBody` always ran a full solve of every impl
  operation and then discarded it; that solve is now kept (`ImplOpSolution`) and
  merged into the module's side tables and substitution. Gated by
  `ElaborationFlags.carryImplOpSolves`, default ON, `MEZZE_ELAB=0` to disable.
  **Result: VARTYPE_RECEIVER 24 → 3.** Every Char/Bytes/SortedMap/SortedSet
  comparison op and `impl NumAdd Int for Float`'s `r.to_float {}` now elaborate
  with a known receiver.
  **`matchCaseBindings` is excluded from the merge**, and the reason is measured,
  not assumed: bisecting the merge, every other table together passes and that
  one alone fails `JsonDecodeExhaustiveTest` + `UserDecodeAbilityTest` with a
  CallIndirect on a record. The codec decode bodies depend on their match
  bindings arriving as FRESH VARIABLES — supplying the real type, even only
  where the structural read had nothing, routes the decoder wiring differently.
  That dependency on an absence is what **A.3** removes, and the exclusion comes
  out with it. The isolated solve also returns some types in the OTHER
  representation (`TypeApplication("Nat")` vs the declared nominal `Nat`), which
  is disease 2 and **B.1**'s job. So A.1's remainder is sequenced behind A.3 and
  B.1, not behind C.3.
- **A.2** Builder reads by NodeId; a miss is an `ElaborationError`, never a
  fresh var; drive misses to zero across stdlib + both gates. (Turns the
  `.size {}` match-arm crash into a compile error.)
- **A.3** RE-STATED from evidence. Codec impls ARE already generated into the
  module (`TypedModuleEmitter` → `codecGen.generateEncodeImpl/generateDecodeImpl`
  → `typed.copy(abilityImpls = …)`), but at EMIT time, whereas derived impls are
  generated into the RESOLVED module before the solve
  (`ContextBuilder.deriveAbilityImpls`). Moving codec generation to match is
  chicken-and-egg, and that is the actual work: `from_json` returns
  `Result 'a DecodeError` where `'a` is inferred purely from USAGE, and
  `DecodeTargetResolver`'s own header states the target "NEVER lands on the call
  node or in the solve substitution: it must stay a bare var there, or the
  `Decode` ability check rejects it and codegen reads a record where the input is
  a string." So the solve cannot see the codec impls, because the target the
  impls are generated FOR is only known after the solve. A.3 therefore requires
  making `from_json`'s target inferable INSIDE the constraint system — a design
  change, not a move — after which `DecodeTargetResolver` (423 lines of
  structural recovery from field accesses on the callback binder) and A.1's
  `matchCaseBindings` exclusion both come out.
  Demonstrated by A.1: supplying those bodies ANY binding type — ground,
  declared-shape, or only where nothing existed — breaks `JsonDecodeExhaustiveTest`
  and `UserDecodeAbilityTest`. The codec path depends on not knowing. The failure
  mode is concrete: an `UnsupportedSpecializationException` at `CallIndirect`
  with a RECORD where a function was expected — the decoder gets mis-wired.

  SHARPENED 2026-09-16, and this rules out the obvious shortcut. "Generate the
  impls eagerly, pre-solve, for every declared type, like derived impls" does NOT
  work, and the reason is not scale — today's on-demand generation produces only
  17 impls across `JsonDecodeExhaustiveTest`, and `generateEncodeImpl` /
  `generateDecodeImpl` take only TYPES, so they could run from `ContextBuilder`.
  It fails because **the decode target is frequently an ANONYMOUS RECORD SHAPE**:
  `'a` is pinned by `HasField` constraints from the usage (`p.name`, `p.age`),
  so the type the impl must be generated FOR does not exist as a declaration and
  is not known until those constraints resolve. Enumerating declared types cannot
  cover it.

  So A.3 is not "move the generation earlier". It is **instance synthesis on
  demand inside the solver**: a `Decode` constraint has to be deferrable, and
  discharged by SYNTHESISING the impl once its target is known. That is a change
  to the constraint system, and it is the largest single item left in this plan.
  Sequencing note: A.2's remaining 101 sites and A.1's `matchCaseBindings`
  exclusion both sit behind it.

  **MEASURED 2026-09-16 — three things that narrow it, two of them encouraging.**

  1. Synthesis-on-demand ALREADY EXISTS.
     `AbilityChecker.checkAbilityImplementation` synthesises and registers a
     codec impl (`generatedCodecImpls[implKey] = …`) when a `Decode` constraint is
     checked with concrete type arguments. Nothing new has to be built for the
     "synthesise" half.
  2. A DEFERRAL PHASE ALREADY EXISTS. `ConstraintSolver.finalizeDeferredAbilities`
     runs `abilityChecker.validateAbilityConstraints(substitution)` AFTER the main
     worklist, with the complete substitution applied. That is the natural place
     to discharge a deferred `Decode`.
  3. THE BLOCKER: the target is still a bare var THERE. Probing the finalize
     phase on `JsonDecodeExhaustiveTest` shows every `Decode` constraint reading

         typeArgs = [ JsonC(…) concrete, VarType('c951), Json(…) concrete ]

     — config and input pinned, DATA still a variable, after the whole solve.

  And the obvious repair does not work either: **there are no `HasField`
  constraints on the TARGET to close into a record.**

  Measured by correlating both within a single solve (an earlier pass of this
  note said "HasField total=0 on the decode solves", which was wrong — it counted
  constraints from solves that carried no `Decode` at all. Corrected here). The
  solve that actually carries the `Decode` constraint contains FIVE `HasField`s,
  and every one belongs to the envelope rather than the payload:

      val@VarType  error@VarType          — the Result accessors
      path, reason, input_ref @RecordType — DecodeError's own fields

  The program's real target fields — `n`, `name`, `flag` in
  `from_json {}.map { f = { val } -> val.n }` — appear NOWHERE in that solve.

  **ANSWERED, and it is not what the paragraph above guessed.** The field access
  DOES generate a constraint — instrumenting the generation site shows
  `HasField('n', VarType(id=3683))` and `HasField('name', …)` emitted exactly as
  any other field access would be. The problem is WHERE each one lives.
  Correlating by type-variable id across solves:

  | solve                    | Decode constraint | user field vars      |
  |--------------------------|-------------------|----------------------|
  | stdlib `from_json`'s own | 2180, 2231, …     | — (none)             |
  | the user's `main`        | — (none)          | n:3683, name:3831    |

  They are DISJOINT. Every solve carrying a `Decode` constraint has no user field
  access in it, and every solve carrying the field accesses has no `Decode`
  constraint in it.

  So the `Decode` constraint the solver sees belongs to `from_json`'s own
  DECLARATION, where `'a` is genuinely universally quantified and correctly stays
  a variable. **The CALL SITE never emits a `Decode` constraint at all.** Nothing
  there asks "can this target be decoded?", so nothing ever requires the target to
  be concrete, so it remains a bare var — and `DecodeTargetResolver` exists to
  recover at emit what was never asked for during the solve.

  That makes A.3's remaining work specific: **emit an instantiated `Decode`
  constraint at the `from_json` call site**, carrying the call's own target
  variable. It then lands in the caller's solve alongside the `HasField`
  constraints that pin that variable, and the two halves that already exist —
  `finalizeDeferredAbilities` running post-substitution, and
  `checkAbilityImplementation` synthesising for concrete args — discharge it with
  no further machinery. `DecodeTargetResolver`'s 423 lines then come out.

  **So A.3's remaining work is in constraint GENERATION, not solving.** The
  generator has to emit constraints tying the decoded binder's field accesses to
  the `Decode` target variable, so the target participates in inference instead
  of being excluded from it. Once it does, (1) and (2) above discharge it with no
  further machinery, and `DecodeTargetResolver`'s 423 lines come out.

  **A.3 LANDED.** Three defects in a row, each hiding the next.

  1. **The obligation was dropped at every call site.** All three places that
     turn a callee's written `with` into a call-site constraint read it as

         val head = constraint.typeArgs.firstOrNull()
         if (head is MezzeType.VarType) { …emit… }      // else: silently dropped

     — the plain-call path, the inherent-method path and the ability-method path.
     That assumes the variable an obligation is ABOUT is its first type argument.
     True for `Ord 'a` and `FromJson 'a for 'in`, which is why the shape survived;
     false for `Decode 'config 'a for 'in`, where `with Decode JsonC 'a` has a
     CONCRETE head. Scanning for the variable at any position is now one shared
     helper (`abilityObligationAtCallSite`) that all three call.

  2. **The obligation named a variable its own signature did not contain.** An
     op's `with` constraints are converted from the ANNOTATION while its arrow is
     built by INFERENCE, and the two conversions share no variable map — so the
     `'a` of `with Decode JsonC 'a` and the `'a` of `-> Result 'a DecodeError`
     became two unrelated `TypeVar`s (`'a` vs `'t81`, measured). The link from the
     obligation to the signature was severed before codegen ever saw it.
     `linkDeclaredVars` re-links them by walking declared against inferred in
     parallel — position is what relates them.

  3. **Dispatch matched the wrong slot of the tuple.** `tryResolveAbilityOp`
     matches a receiver against `targetTypes.LAST` — the `for` type, which for a
     codec is the WIRE type, `Str` for every JSON decoder there is. Two decodes of
     different shapes have identical receivers and identical last slots; what
     separates them is the slot the obligation's variable occupies.
     `resolveOpFromObligation` matches the whole tuple position by position.

  With all three fixed the call node carries its own concrete target
  (`Result {name: Str} DecodeError` vs `Result {n: Int} DecodeError`, measured at
  the same op), both codec impls are derived, and each site resolves its own.
  `DecodeConstraintAtCallSiteTest` pins it, including the no-annotation case that
  A.2 was blocked on.

  **`DecodeTargetResolver` does NOT come out yet — deletion attempted, measured,
  reverted.** With the per-site pin disabled the interpreter gate fails exactly
  4 of 6138: `JsonDecodeExhaustiveTest`'s `twoDifferentShapes_directStr`,
  `_reverseOrder`, `_nestedInFlatMapChain` and `threeDifferentShapes`. Every one
  is multi-shape decode inside a `do` block in a lambda:

      let main = {} -> do
        let a = "…".from_json {}.map { f = {val} -> val.n }.get_or { def = -1 }
        let b = "…".from_json {}.map { f = {val} -> val.name }.get_or { def = "?" }

  At those sites the call node's type is still `Result 'a DecodeError` AFTER the
  final substitution — `'a` is bound in NEITHER the per-binding nor the global
  solve — so there is nothing concrete for the obligation to resolve against.
  The identical program written at top level DOES resolve (third case of
  `DecodeConstraintAtCallSiteTest`), so the gap is specific: a decode target
  pinned inside a lambda body does not reach the substitution codegen reads.

  One candidate was tried and ruled out. `ConstraintGenerator` merges a binding's
  own resolution into `perBindingSubstitution` but composes ONLY the
  `HasConstructor` subset, deliberately excluding `HasField` because merging it
  reopens records that must print closed (`RecordInferenceOpenClosedTest`) — and
  `HasField` is exactly what pins a decode target. Merging the `HasField` solve
  with every record CLOSED (so the shape propagates and the row hole does not)
  changed nothing: all 4 still failed. The target var is unbound in that solve
  too, so the loss is upstream of the substitution merge, not in it.

  **RE-MEASURED after the match-binder fix (f075e4024).** The same 4 still fail
  with the pin disabled, and the picture is now much sharper:

  - The call type at those sites is `Result 'a DecodeError` with a DISTINCT
    unbound var per site (`'a#3827`, `'a#3828`). So the sites are distinguishable
    in principle — the vars are simply never resolved, not conflated.
  - Every SINGLE-shape variant passes with the pin disabled, in every position
    tried (top level, in a lambda, in a do-block, annotated, via `.map`). One
    decoder exists, so any resolution is the right one.
  - Two-shape variants reconstructed in all four of those positions ALSO pass. I
    could not reproduce the failure standalone; something in the four tests'
    exact shape matters that the reconstructions do not capture.
  - The pin carries a SECOND dependency, stated in `JsonDecodeExhaustiveTest`'s
    own doc: it also keeps two structurally-similar decode callbacks from being
    deduped onto one decoder, because the call's decoder ref participates in its
    hash. Deleting the pin removes both mechanisms at once.

  And the structural FILL half of A.2 is now closed as NOT-DOABLE-THIS-WAY rather
  than open. Five widenings have been tried — unconditional, "prefer ground
  types", "prefer the declared shape", strictly-additive merge, and
  concrete-scrutinee-only — and every one fails the same four tests identically.
  The mechanism is no longer a guess: a dict slot is keyed on the receiver BEING
  a variable (per-var slots, C.2), so a binder that stops being one loses its
  slot, the call degrades to a name-based field read, and `CallIndirect` dies on
  `[MezzeRecord, Object[]]`. **Codec decode bodies require those binders to stay
  variables**, so widening the fill cannot work until decode dispatch stops
  depending on var-ness. That — not the fill — is the real blocker, and it is the
  same blocker as deleting `DecodeTargetResolver`.

  A.2's remaining question is therefore: **what would let a decode dict be
  selected by EVIDENCE rather than by its receiver still being a variable?** The
  A.3 machinery (`obligationDispatchTypes` / `resolveOpFromObligation`) is the
  shape of the answer; it needs the target type at the call, which is the one
  thing still missing.
- **D.1 / BUG 14 (new)** `PrintType.Dynamic` is not a harmless escape hatch, and
  an inline type annotation used to make a program's answer WRONG.

  Measured: the one arm that emits `Dynamic` (`is MezzeType.VarType`) fires 34
  times from 17 distinct sites across the interpreter gate, every one a
  `to_dbg`/`to_str` on a receiver that stayed a variable. A value of any of the
  four types whose printed form is not a function of its runtime representation —
  newtype (erased to its payload), `Nat` vs `Int` (both Long), `Frac` (a two-field
  record), `Char` vs a one-character `Str` — then renders as the wrong thing,
  silently. That is BUG 12's family, reached through the arm BUG 12's fix left
  standing.

  Writing the same generic several ways isolated the cause:

  | form                                            | before  | now       |
  |-------------------------------------------------|---------|-----------|
  | `let show: { x: 'a } -> Str = { x } -> …`        | correct | correct   |
  | `let show = { x: 'a } -> …` (inline annotation)  | WRONG   | **fixed** |
  | `let show = { x } -> …`     (no annotation)      | correct | correct   |
  | undeclared-variant payload binder                | WRONG   | WRONG     |

  `TypedAstBuilder.buildLambdaParams` read an UNANNOTATED param's type off the
  binding's solved context, but converted an ANNOTATED one's annotation afresh —
  `typeVarCache.clear()` per field guaranteeing a new variable. That variable
  occurs nowhere in the binding's own type, and monomorphization substitutes
  quantified params BY NAME, so the annotated body could never be specialized:
  the concrete type reached the spec request (`args=[Money]`) and had nothing to
  bind to. FIXED in c8593a667 by reading the context first — which is what the
  annotation already means, since the solve unified the two. The elaboration
  ratchet confirms the improvement: 14 stdlib `impl Str` ops gained typed params,
  baseline 882 -> 868.

  This is the third instance this effort has found of ONE written type variable
  becoming TWO unrelated `TypeVar`s — after A.3's `with` obligation vs its own
  signature, and A.3's call-site emission. The pattern is always the same: a
  parsed annotation converted independently of the type it is supposed to
  describe. Worth a sweep of every `convertParsedTypeAnnotation` caller.

  SECOND CAUSE, ALSO FIXED — a match-arm payload binder inside a lambda. Its type
  came from the solver, and inside a lambda body the solver leaves it an
  unresolved VARIABLE. That hole was preferred over the scrutinee's declared
  shape, which — the scrutinee being concrete — DETERMINES the binder's type:

  ```mezze
  type Amt = | Grams { n: Money } |
  let show = { a: Amt } -> match a is
    Grams { n } -> n.to_dbg {}        -- printed `4`, not `Money.(4)`
  ```

  The identical match at top level was correct, because there the solver does
  resolve it. An absent answer was outranking a real one. Fixed by consulting the
  scrutinee's shape when the solver's binding still holds a variable AND the
  scrutinee is fully concrete — it never overrides an answer, only a hole.

  That is deliberately NOT the same as widening the structural FILL (supplying a
  binder the solver never mentioned), which stays gated to impl op bodies.
  Widening the fill was tried five ways — unconditional, "prefer ground types",
  "prefer the declared shape", strictly-additive merge, and
  concrete-scrutinee-only — and every one fails `JsonDecodeExhaustiveTest` x3 and
  `UserDecodeAbilityTest` the same way. The mechanism is now known: a dict slot is
  keyed on the receiver BEING a variable (per-var slots, C.2), so a binder that
  stops being one loses its slot, the call degrades to a name-based field read,
  and `CallIndirect` dies on `[MezzeRecord, Object[]]`. Codec decode bodies need
  those binders to stay variables.

  THIRD CAUSE, ALSO FIXED — the payload of an UNDECLARED variant. With no
  declaration to read a payload type from, the solver invents one and relies on
  unification to fill it, which did not reach the emitted type:
  `show { a = Grams { n = Money.(4) } }` emitted `VariantType([Grams])` whose
  `Grams` payload was still `{ n: 'y }` — while the payload EXPRESSION beside it
  was already typed `{ n: Money }`. Monomorphization then derived `args=null` and
  never specialized, so the un-specialized body printed the erased newtype.

  Measured discriminator: let-binding the construction first
  (`let v = Grams { n = Money.(4) }` then `show { a = v }`) was always correct —
  only an INLINE construction in an argument lost it. The construction is what
  gives the constructor its payload, so the payload's own type IS the shape; it is
  now written into the solved variant where that shape left a hole, and only there.

  `DynamicPrintTypeFidelityTest` now has NO disabled cases.

  `PrintType.Dynamic` itself is still NOT deletable: re-measured after all three
  fixes, the `VarType` arm still fires 39 times across the interpreter gate.
  Deleting it needs every remaining firing shown to be a position that carries no
  runtime value (a phantom / an unreachable arm), which is what `PrintType`'s doc
  asserts and what has not been established.
- **BUG 15 (new, SOUNDNESS)** A type variable written twice in one parameter list
  was two variables, so the parameters were never required to agree:

  ```mezze
  let same = { x: 'a, y: 'a } -> x
  same { x = 1, y = "two" }        -- typechecked, and returned 1
  ```

  `TypeAnnotationConverter.convertWith` defaults to a FRESH variable cache per
  call, and three sites converted a parameter list one field at a time —
  constraint generation for a lambda (`ExprFunctionConstraints`), the
  binding-level generator (`ConstraintGenerator`), and the typing context
  (`ContextBuilder.inferParamTypeFromLambda`). Each `'a` became its own variable.

  The same signature written as a full arrow
  (`let same: { x: 'a, y: 'a } -> 'a = …`) was correctly REJECTED, because that
  path converts the whole arrow in one scope. Two spellings of one signature
  disagreed about whether a program is well typed, and the inline one was the
  unsound direction. FIXED via `TypeAnnotationConverter.convertSignature`, which
  all three now use; `SharedTypeVarAcrossParamsTest` pins it, including the
  complement (`'a` and `'b` stay independent).

  Two more instances of the same scoping error were corrected alongside:
  `TypedAstBuilder` cleared per ABILITY/EFFECT OP where `ContextBuilder` scopes
  per declaration — an op's type variables must be ability parameters, so every
  `'a` in `ability Decode 'config 'a for 'in` is the same `'a` across its ops, and
  the two representations of one ability disagreed about which variables its ops
  share. And `ContextBuilder`'s performer clear was GATED on `hasAssocTypes`,
  leaving the other live path reusing the previous declaration's cache — the
  mirror error, fusing two unrelated variables instead of splitting one.

  MEASURED AND LEFT ALONE: `TypeAliasBuilder` converts a variant's constructors
  and a record's fields per member, which splits the declaration's own parameter
  the same way — but alias type arguments are substituted BY NAME, so both halves
  of the split receive the same substitution and every mismatch is still
  rejected. Benign today; it becomes live the moment that substitution stops
  being name-based.

- **BUG 13 CLOSED / BUG 16 (new, measured)** `Set` and `Map` do not answer the
  same question `==` answers.

  Measured with a newtype `P` whose hand-written `Eq` compares MOD 10, so
  `P.(1) == P.(11)` is true by its instance and false structurally:

  | expression                                    | answered | correct |
  |-----------------------------------------------|----------|---------|
  | `P.(1) == P.(11)`                             | true     | true    |
  | `[P.(1)].contains { x = P.(11) }`             | true     | true    |
  | `set::from_seq { xs = [P.(1), P.(11)] }.size` | **2**    | 1       |
  | `set.contains { x = P.(11) }`                 | **false**| true    |
  | `map` insert both keys, `.size`               | **2**    | 1       |

  The same value, two different answers depending on which container is asked.
  `==` and `seq` honour the instance (T1.2's work); the hash containers compare
  the runtime representation.

  **Half FIXED.** `Set` and `Map` now declare `with Eq` on every operation that
  buckets or looks up an element or key — 27 signatures across the two modules,
  plus the four that inherit it (`singleton`, `update`, `get_or`, set's
  `singleton`). An element type with NO equality is now REJECTED rather than
  deduped by a structural comparison its author never wrote. That was BUG 13, and
  its three cases in `NewtypeDerivesOnlyInspectTest` are enabled. One test fixture
  was relying on the old behaviour (a newtype with `Ord` and no `Eq` in a `Set`)
  and now declares the `Eq` the rule requires.

  **The `Hash` ability has LANDED**, which is the type-level half of what the
  container threading needs:

  - `ability Hash for 'a where { hash: { it: 'a } -> Int }`, DERIVED for every
    type including newtypes. The derived hash is the structural one
    (`Objects.hashCode`) — already exactly what every hash container computes for
    its keys — so adding the ability changes no behaviour and costs no
    performance. It is lowered like `Inspect`: derived rather than implemented, so
    there is no dictionary slot and the call goes straight to the native, keyed on
    the ability's CONTENT HASH at the emitter rather than on the name "hash".
  - **`Eq` and `Hash` are written together, or neither.** A hand-written `Eq`
    without a `Hash` is rejected (the pairing check), and a hand-written `Hash` on
    a type whose `Eq` is derived is rejected too — the coherence rule, asked about
    `Eq` rather than about `Hash`, since `Hash` derives universally and asking
    about itself would forbid every hand-written one. Both directions break
    `a == b ⇒ hash a == hash b`; this is what makes universal derivation safe.
  - Cost, as the owner accepted: 34 stdlib `impl Eq`s gained a paired `impl Hash`,
    and 15 interpreter + 5 typechecker fixtures did the same. Each fixture's hash
    was written to AGREE with its equality, which is the point — e.g. a fixture
    whose `Eq` compares only the `x` field now hashes only `x`, where the
    structural hash would have included `y` and split equal values apart.

  **The user-visible case is FIXED — do not re-chase it.** A `Set` or `Map` whose
  element is a newtype with a hand-written `Eq` honours that instance today:
  `HashContainerInstanceTest` asserts
  `set::from_seq { xs = [P.(1), P.(11)] }.size {}` is **1** under a mod-10 `Eq`,
  plus `contains` and the `Map` form. Those assertions are live — nothing in that
  file is `@Disabled` — and the interpreter gate is green. So the table earlier in
  this section ("size answered **2**, correct 1") records the state BEFORE T1.4,
  not the state now: `Set`/`Map` declare `with Eq` on every operation that buckets
  or looks up, and `EvidenceSetStorage` is the tier that asks the element.

  **The GENERIC case works too — verified 2026-09-22 and now pinned.** This is
  where the entry used to say "Still OPEN", on the strength of the reverted
  attempt described below. Measured through the CLI and added to
  `HashContainerInstanceTest`: a generic helper (`with Eq 'a, Hash 'a`) over a
  `Set` answers 1 for the mod-10 newtype; TWO generic layers still answer 1; the
  SAME helper at `Int` still answers 3; and a generic `Map` key two layers deep
  answers 1. So the element's instance does reach the container when the element
  is a type variable the whole way — it arrives with the dictionary, via
  `with Eq, Hash` on the operations plus the evidence natives, rather than via
  the closure-threading below.

  **What follows is the record of an ATTEMPT, not of an open defect.** It is kept
  because it says precisely why the closure-threading design cannot be the answer,
  which is worth knowing before anyone builds it a third time.

  The whole chain was implemented and works: an `ElementInstance` (the element's
  `eq` + `hash` as JDK functional interfaces, mirroring `ElementComparator`), an
  `InstanceSetStorage` that buckets and compares by it, `*_by` natives, and
  `set.mz` helpers passing the closures the way `sorted_set` passes `cmp`. With it,
  a `Set` of a newtype whose `Eq` compares mod 10 correctly answered `size = 1`,
  `contains P.(11) = true`, and kept genuinely distinct values apart.

  It was reverted because the stdlib passes those closures for EVERY element type,
  so every set became instance-backed — including `Set Int`. The golden rendering
  test caught the consequence immediately: `Set{1, 2}` printed as `Set{2, 1}`,
  because an Int set left its long-specialised storage for the instance one. That
  is a user-visible change to every ordinary program, in exchange for a rare case.
  (Full-suite wall clock was unchanged at 8:17 against a 8:00–8:20 baseline, so the
  closure-per-hash cost did not show at suite scale — but the suite is not a
  benchmark, and the reordering alone is disqualifying.)

  A compile-time discriminator was then built — `FunctionIR.isDerivedStructuralHash`
  plus a transitive fixpoint marking any function that merely computes the
  structural hash of its own argument, threaded to `MezzeFunction` so
  `ElementInstances.of` could decline. **It cannot work**, and the measurement says
  why: only **2 of ~979** functions are statically provable. The stdlib container
  functions are GENERIC, so `{ x } -> x.hash {}` inside them compiles to a
  `CallIndirectIR` through the dict — the element's real hash is chosen at RUNTIME,
  and the two marked cases were the handful where a derived record/variant hash
  inlined directly. Primitives never mark, which is exactly the population that
  must not take the slow path.

  **SECOND ATTEMPT — the discriminator, built and measured.** The design was: mark,
  at compile time, every function that merely COMPUTES THE STRUCTURAL HASH of its
  own argument (`FunctionIR.isDerivedStructuralHash`, a fixpoint over forwarding
  calls), plus the capture slot a wrapper FORWARDS to, so the anonymous
  `{ x } -> x.hash {}` a generic container receives could INHERIT the answer from
  the dict value at the moment the closure is built. Carried to `MezzeFunction`
  through a new `MakeLambda` operand, and read by `ElementInstances.of` to decline
  the instance path. Correctness held throughout — a mod-10 newtype `Set` answered
  `size = 1`, `contains = true`, distinct kept — but the discriminator never fired
  for the population that matters, and the Int set kept reordering.

  What the attempt DID establish, and what the next one should start from:

  - The chain has FOUR links, not two: the container's wrapper, the dict, the
    element's `impl X.hash`, and `let structural_hash`. Every link forwards.
  - `{ x } -> x.hash {}` inside a generic function is not a `CallIndirectIR` but a
    **`DictMethodCallIR`**, whose `dictSlot` is a frame slot the CALLER fills. At
    runtime the closure has **zero captures**, so there is nothing to inherit from
    when it is built — the dict arrives per call, not per closure. That kills the
    inherit-at-construction design outright.
  - Forwarding appears in THREE distinct IR shapes, because a call may use the
    record ABI or the scalar one: `CallNativeIR` with a record `arg`, `CallNativeIR`
    with positional `args`, and `CallDirectIR` with a single positional
    `ReadLocalIR`. A matcher that knows only the record shape marks nothing.
  - The fixpoint must be seeded ACROSS the module boundary: a wrapper compiled with
    the user's program forwards to `impl Int.hash`, which lives in the precompiled
    stdlib and is absent from the current compile's function list.
  - Even with all of that, the stdlib compile marked at most `structural_hash`
    itself. Each fix revealed the next shape; the property is decidable in
    principle but the lowering does not preserve a single recognisable form.

  And a self-inflicted complication worth recording: the pairing rule gave every
  PRIMITIVE an explicit `impl Hash` (they all have an explicit `Eq`), so `Int`'s
  hash is no longer the derived one — the very signal the discriminator needs is
  gone for exactly the types whose performance matters. "Is this hash derived?" was
  the wrong question; "does this hash agree with the runtime representation?" is the
  right one, and it is a property of the IMPL, decidable once, not of the closure.

  **The blocker is therefore the same one A.2 and `DecodeTargetResolver` are on**,
  stated three different ways: the compiler RESOLVES an obligation and then throws
  the answer away, leaving the runtime to re-derive it or guess. Here it is "which
  `Hash` did `with Hash 'a` resolve to, and is it the structural one"; for A.2 it is
  "which decode impl does this call site want". A mechanism that hands the
  resolved EVIDENCE to the runtime — a per-call-site fact, the way
  `monoCallSiteRewrites` already carries one — closes all three. That is the next
  structural piece of work, and it is worth more than any of the three individually.

  `HashContainerInstanceTest` keeps the three open cases.

  Found while doing this: `addAbilityConstraintsToFunctionType` rebuilt an
  obligation's class-argument tuple by prepending the receiver UNCONDITIONALLY, so
  a single-parameter `Eq 'a` came out as `Eq 'a 'a` — which no `impl Eq for T`
  matches and which fails the annotation check ("annotation says … but inferred …
  with Eq 'a 'a"). The code below it deduplicated constraints on their DISTINCT
  argument identities, which hid the malformed tuple instead of not building it.
  Now shares `abilityClassArgs` with `AbilityChecker`, which already had the exact
  rule: the ability's declared ARITY decides.

- **BUG 17 (FIXED) + the primitive-Eq finding.** The owner's model is that `Eq` is
  DERIVED for everything and only a NEWTYPE has to write one. The code does not
  match: `DerivabilityRules` derives `Eq` for records, variants, sequences, `Bool`
  and type variables only — every primitive and builtin container needs a written
  impl, which is why the stdlib carries 34 of them (and why the Eq/Hash pairing
  rule then demanded 34 `Hash` impls).

  **FIXED on the way**: the derive rule resolves the ability's hash into
  `resolvedHash` and then tests the RAW `abilityHash` in its arms —
  `isEq(abilityHash)`, `isOrd(…)`, `isInspect(…)` — while the `LogicalAnd`/`Or` arm
  tests `resolvedHash`. So wherever a caller had only a NAME, `isEq(null)` is false
  and the answer is silently "not derivable". The same resolve-then-discard shape as
  A.3. All arms now ask `resolvedHash`.

  **MEASURED AND NOT SHIPPED — deriving `Eq` for primitives.** Implemented (`Int`,
  `Float`, `Str`, `Char`, `Bytes`, `Frac`, `Bool`) and the semantics come out right,
  because `==` lowers to a comparison node that specialises per type: `NaN == NaN`
  stayed FALSE, `Set{1, 2}` kept its order, and a generic `with Eq 'a` still
  resolved at `'a = Int`. The 7 stdlib impls were then deleted and the stdlib built
  clean.

  It is not shipped because it moves an unrelated INFERENCE result:
  `HoverMatchAndAliasTest` — `let fast = Async.spawn {…}` — began hovering as
  `PromiseState Str` instead of `Promise Str`. Isolated in two runs: restoring the
  deleted impls does NOT fix it, and removing the primitive arms alone DOES. So the
  cause is the derive rule answering yes for primitives, not the deletions. Deriving
  more must be changing what the solver defers or absorbs, and something downstream
  picks a different type for the binding. `Promise` is a newtype over
  `__NativePromise` and `PromiseState` an unrelated variant, so this is a wrong
  answer, not a labelling nuance.

  **BISECTED (second session).** The trigger is `StringType` alone — deriving `Eq`
  for `Str` and nothing else reproduces it; `Int`, `Bool` and `Float` are each
  innocent. Two mechanisms were then ruled OUT by measurement:

  - it is not the deleted impls (restoring all 7 does not fix it), and
  - it is not `AbilityChecker.tryBidirectionalInference` (instrumented: the only
    guesses that fire on this program are `FromJson` and `NumAdd`, and neither
    produces a `PromiseState`).

  So deriving `Eq` for `Str` changes an inference result through some third path,
  still unidentified. `Async.spawn` is declared `-> Promise 'a`, `Promise` is a
  newtype over `__NativePromise`, and `PromiseState` is an unrelated variant that
  only `Promise.inspect` returns — which this program never calls. Whatever picks
  `PromiseState` is therefore not reading the declaration.

  **Found while looking, and worth its own fix:** `tryBidirectionalInference` binds
  a type variable whenever **exactly one impl matches** a partially-known argument
  tuple, and writes the result straight into the solve via `deferredInference`.
  That makes inference depend on how many impls happen to exist — a count, not a
  proof — so adding or removing any impl anywhere can silently move an unrelated
  binding. It is the same family as the heuristics A.4 catalogued, and it is a
  plausible source of future "why did that type change?" reports even though it is
  not the cause here.

  Also surfaced, worth its own fix: **`==` desugars to the ability NAMED `Eq` in
  scope**, not to the well-known one. A module declaring its own `ability Eq`
  silently redirects every operator, and two typechecker fixtures only passed
  because the stdlib's `impl Eq for Int` was then matched BY NAME. That is exactly
  the name-for-identity substitution this effort exists to remove.

- **A.4** Delete the heuristics from 0.3, one per gated test.
- **B.1** One canonical type form: builtin containers as `TypeApplication`
  (dedicated nodes deleted = backlog #315); declared types nominal with
  identity the sole carrier, opened only through one `open(type, registry)`;
  **type-application identity = `hash(constructor ⊕ args)`** (BUG 1's fix).
- **B.2 / B.3** MEASURED; B.1's direction confirmed, the dual-arm code is
  smaller than assumed. `TypeRepresentationAuditTest` counts both forms across
  the typed stdlib: **5,722 name-carried `TypeApplication("Seq", …)` against
  1,546 dedicated nodes**, with **158 declarations carrying both** — mostly the
  container CONVERSION functions (`to_list`/`from_list`/…), which mention two
  container types and get them in different forms. So the dedicated nodes are
  the minority in what actually flows and B.1's "delete them" is the right
  direction, even though the SOURCE has 247 dedicated-node sites against 44
  TypeApplication constructions.
  A scan for one-sided consumers (functions branching on ≥2 dedicated container
  nodes with no TypeApplication arm) found only **two**: `builtinConstructorName`,
  which is one-sided by design, and `TypedAstBuilder.patternBindingTypes`, whose
  seq-pattern arm read the element type from `SeqType`/`ListType` only. Fixed —
  but honestly, it is HARDENING, not a bug fix: six programs covering every route
  to that code (impl target, record field, variant payload) all passed before the
  fix, because `[P]` parses straight to a dedicated node. `SeqPatternInImplBodyTest`
  keeps them as forward protection for when B.1 moves these types around.
- **C.1** Solver records per constraint per node
  `Evidence = Impl(hash, sub) | Param(abilityHash, typeVar) | Structural(type)`.
- **C.2** DONE for the identity half. Dict keys are now `(ability, method, var)`:
  `MagicParams.dictKey` takes an optional ability segment (`rank@a#3f9c1b`),
  `normalizeDictKeys` groups by `(ability, method)` instead of method alone,
  `enclosingDictSlotIn` looks up ability-qualified slots first and — when the
  caller asked for one — ONLY (falling back to the plain slot would hand over the
  other ability's dictionary, which is the bug), and both injection sites plus
  `resolveOpHashFromConcreteTypes`/`tryResolveAbilityOp` confine resolution to the
  key's ability. `TypedFieldAccess.abilityHash` carries the ability from emit,
  set only where the operation name is ambiguous, so unambiguous calls keep
  byte-identical keys. **BUG 9 fixed end to end** — 106, concrete and generic.
  The one-time follow-on — replacing the prescan itself with declared
  constraints (`C.5`) — is ANSWERED two bullets down, by measurement: it is a
  pessimisation, not a simplification. Not open.
- **C.3** Compiler EMITS evidence (`refToDictedOp` = materialize); no
  re-resolution at call sites. **C.4** Mono keyed on (generic hash, evidence at
  site). **C.5** Delete prescan, `refToDictedOp` guessing, `@var` names.
- **C.4/C.5 MEASURED — the prescan is not deletable as stated, and here is the
  number.** Two answers exist to "which functions need a dictionary param": the
  body SCAN, and the DECLARED constraints on a function's own type.
  `getDeclaredDictMethodsForHash` now computes the second beside the first, and
  `DictJustificationGateTest` holds the scan to it — a dict the scan demands must
  be one a declared constraint justifies, with 4 named exceptions (below).
  Deleting the scan in favour of the declared answer is a PESSIMISATION, not a
  simplification: ~120 stdlib functions declare a live constraint the scan never
  flags, and a constraint names an ABILITY rather than which of its OPERATIONS a
  body uses, so every `Ord`-constrained function would take four dict params
  where it uses one. The scan's guess was only ever in deriving the NEED; the
  narrowing it does is correct work, and the gate is what keeps the guess from
  growing back.
- **Fixed on the way (was silently wrong):** the only ability-op index was built
  from the IMPLS in scope, so an ability nobody implemented in the current step
  had no operations at all — the normal situation at stdlib-precompile time,
  where 10 functions with a live `Encode` constraint resolved to an empty
  operation set. Operations now come from the ability DECLARATIONS.
  `hashOpNames` was this same fix applied to exactly one ability and is now
  derived from the general index rather than being its own parameter.
- **"The compiler did not determine a type" is no longer a type variable.**
  `VarType(freshWithName("unknown"))` sat inline at six places, and what it
  produced was indistinguishable from an ordinary type variable the moment it left
  the function — so every pass downstream read it as POLYMORPHISM and guessed from
  it. There is one way to mint one now (`TypeVar.unknown(reason)`), and
  `TypeVar.isPlaceholder` / `MezzeType.holdsUnknownPlaceholder()` let a consumer
  that would guess tell the two apart. Derived from the name, not stored: a type
  variable is rebuilt from its name in several passes and a stored flag is dropped
  by each. Not in any content hash. Two guessing sites — mono's `selectOpEntry`
  and `tryResolveAbilityOp` — now refuse a PLACEHOLDER while still deferring to a
  real variable; refusing for all variables was tried and fails ten tests, because
  a user `Ord`/`Eq` on a container element reaches its impl precisely that way.
  `UnknownPlaceholderGateTest` bounds the set of reasons.
- **A.2 CAN go to zero — measured, with the cause named.** The remaining rows have
  ONE cause, and it is not a design decision. An INHERENT impl op has no ability
  signature, so only its receiver gets a type from the impl target; its other
  parameters have nothing to come from, because the native it calls has no declared
  Mezze type. `impl Int where { clamp = { it, min, max } -> __native_int_clamp {…} }`
  types `it` and leaves `min`/`max` as variables.

  Proven twice, not argued: every impl op IS seeded (821 of 821 — the earlier
  claim that these were an unseeded "laundered surface" was wrong), and annotating
  12 ops in `int.mz` closed 6 baseline rows immediately.

  Two ways to close it, and only one is right:
  - annotate the stdlib's 105 raw-native impl ops. Reduces the count, but an
    annotation would then be REQUIRED to type a program, which is precisely the
    rule this whole effort exists to enforce. Tried on `int.mz` to get the number
    above, then reverted for that reason.
  - give `__native_*` a declared Mezze type. One mechanism, closes all of them, and
    generalises to user code. The type is already written down — every native has a
    `pub let` wrapper declaring it (`clamp: { n: Int, min: Int, max: Int } -> Int`)
    — so the work is making the constraint generator read it, which needs a
    module-level pre-pass collecting native→type before the solve.

- **MEASURED, and the single biggest lever left: 793 of 795 unknown types are
  `__native_*` references.** Compiling one small module mints 795 placeholders;
  793 are native references, whose Mezze type is simply never declared anywhere.
  Most are pinned afterwards by the `pub let` wrapper they sit in — which is why
  this mostly works — and the ones that are NOT are BUG 19 (`__native_nat_to_int
  {…} % 2`, where the result feeds an operator instead of the wrapper's declared
  return). So "drive A.2's misses to zero" is, in the main, "give natives declared
  Mezze types". Note `NativeSignatures` cannot supply them: its `SlotKind` is the
  runtime ABI, not the type (`__native_nat_min` returns LONG and is a `Nat`).

- **The returned-closure variant leak: FIXED.** All 144 cells of the
  well-typed⇒no-stuck gate pass; the five-cell exclusion, its tripwire and the
  `@Disabled` repro are deleted, and the tripwire fired on its own to announce it.
  Two halves. `seq::find`'s generic `{ x: 'a }` was pushed into the predicate and
  DISCARDED what `{ x: Rt }` said, so the receiver of `x.m == Get` was a type the
  emitter never determined — callee generics are now bound from the sibling
  arguments first (`xs = rts` with `rts : [Rt]` says `'a = Rt`). And mono's
  `selectOpEntry` returned a LONE candidate without checking it against the
  receiver; entries are gathered by operation NAME, so one entry means "this spec
  carries one impl that happens to declare an op with this name", and the spec
  carried `Eq Int`. The check is conditional on the receiver being KNOWN, which is
  why it works now and failed before: applied unconditionally it fails ten tests,
  because an unresolved receiver is mono's signal that the specialization's
  evidence decides, and a user `Ord`/`Eq` on a container element reaches its impl
  exactly that way.

  ORIGINAL DIAGNOSIS, kept because the reasoning is the fix's: The
  crash is `__native_int_eq` receiving a `MezzeVariant` on a program that type-checks
  clean. Chain, measured end to end: the emitter stamps the predicate's receiver
  `x.m` with `VarType("unknown")`, its "I did not know" placeholder; mono's
  `selectOpEntry` gathers op candidates BY NAME from the specialization's ability
  impls and returns a LONE candidate WITHOUT checking it against the receiver; the
  enclosing closure's spec carries only `Eq Int`, so a VARIANT `==` is rewritten to
  Int's operation. Probe: `[sel] n=1 recv=VarType(name=unknown) targets=[IntType]`,
  firing once in the failing program and not at all in the passing one.
  BOTH obvious fixes were tried and BOTH fail the same ten tests
  (`OrdImplTest`, `ContainerElementInstanceTest`): requiring the lone candidate to
  match, and refusing to rewrite when the receiver holds a type variable. A user
  `Ord`/`Eq` on a container element reaches its impl precisely BECAUSE the laundered
  receiver is rewritten on the spec alone — the guess is load-bearing, which is
  C.3's "fresh-var fallback is the real hole" from the other side. Closing it needs
  the receiver's type to SURVIVE to mono, which is A.2, not a stricter rule over its
  absence.

- **BUG 23 (FIXED) — a capture that could not be placed was silently dropped.**
  Capture slots resolve BY NAME against the enclosing function's locals, then its
  parameters, then its own captures, and the list was built with `mapNotNull`. The
  list is POSITIONAL — the lambda reads capture `i` at frame slot `i` — so a drop
  shifted every later capture down one and each read its neighbour's value.
  Measured as not firing today, which is why it is loud NOW rather than after it
  bites.
- **A.2 RE-SCOPED by measurement: 150 of its 861 rows are a design choice, not a
  defect.** The baseline is 710 `UNBOUND_TYPE_VAR` + 150 `UNTYPED_PARAM` + 1
  `VARTYPE_RECEIVER`. The `UNTYPED_PARAM` rows are all INHERENT impl ops, and the
  invariant reads each `TypedParam.type` — which the emitter deliberately leaves a
  fresh variable: "typed locals, untyped signature", because that laundered
  surface is what mono specializes on. Inherent ops are now seeded from their own
  solved arrow (the exclusion's premise — "no signature to read" — was false in
  the same way BUG 11's was; it fires 574×), which types their BODIES, but the
  rows stay. Closing them means changing what mono specializes on. So "drive
  misses to zero" is roughly a 710-row job, not an 861-row one.
- **Content addressing where the compiler relies on it — CLOSED, `baseline = 0`.**
  This entry used to read "does not hold", on a count of 7 collisions compiling
  `let f = { x } -> x` and 8 in the full suite, every one in the stdlib. Both
  numbers are now ZERO and `DedupeCollisionGateTest` asserts it (task #59).
  The 8 turned out to be the GATE comparing line numbers — two registrations of
  the same function from different source positions read as "a different body".
  With that corrected, the remaining fix was to narrow `saltedLambdaHash` to what
  the lambda IS: the spec salt plus the capture NAMES, and not the parent frame
  SLOT those dicts are read from (a difference the lambda does not contain —
  measured at zero change across both suites).
  Two things are deliberately NOT folded in, each with its measurement:
  the enclosing function's hash (it separates `sorted_set.mz`'s eight textually
  identical comparators, but ties a nested lambda's identity to where it sits, so
  adding a `newtype` would change the IR of programs identical after erasure —
  `NewtypeErasureIRTest` rightly rejects it; tried for BUG 7 and reverted, it
  changed no behaviour), and the frame slot above.
  **Still a landmine, and the reason the gate exists:** `TypedASTHasher.hashExpr`
  is type-blind, so a generic body and its mono specializations hash the same
  before salting. Anything new that keys on a lambda hash must salt it or prove
  it cannot span the two — see [[project_impl_op_with_constraint_dropped]].

- **BUG 22 (FIXED) — a handler installed over a `perform` that already takes the
  same effect.** `perform A, A in e` was always a hard error; `perform A in
  perform A in e` was accepted in SILENCE, and so was `perform A in perform B in
  e` with A and B on the same effect. The inner handler takes every operation the
  body performs, so the outer can never fire — the same mistake the one-list form
  rejects, spelled the other way. Now refused, naming both handlers.
  The line is STRUCTURAL because shadowing is a feature: `Reader`'s `local` IS a
  nested `WithReader`, and `perform SystemTime in perform LoomAsync in …` is
  ordinary composition. What separates them is whether anything sits BETWEEN the
  two installs, so the check asks only "is the body EXACTLY the inner `perform`?"
  and never reads an inferred effect row. Recorded because it cost a cycle: the
  obvious change — dropping the `!isNestedPerform` guard on the two existing
  row-based checks, which LOOKS redundant since `shouldValidate` already carries
  the nested case — fires on legitimate nesting and breaks twelve tests. A nested
  body's row is not solid enough to carry an error. See `BackToBackHandlerTest`.

- **BUG 21 (FIXED) — `==` on four containers ignored the element's own `Eq`.**
  `Deque`, `Map` compared by VALUE, `SortedSet`, and `SortedMap` compared by VALUE
  each called a native that compared the runtime REPRESENTATION, so for a
  `newtype P` whose `Eq` compares mod 10 — where `P.(1) == P.(11)` is true — all
  four answered FALSE. No crash: a wrong answer, silently. ORDERING was never the
  broken half, which is what hid it: `<` on a deque threads the element's
  comparator and a sorted container consults the comparator it carries from
  construction, so the same two values compared correctly under `<` and wrongly
  under `==`. (The older note claiming sorted containers ordered records by
  `identityHashCode` is stale — measured, they do not.) Each native gained the
  element's `eq` the way `ListNatives.equals` already had it, each impl threads it
  behind a `*_equals_with_eq` helper, and the map pair compares KEYS by the map's
  own instance-aware lookup and VALUES by the value's `Eq`. `ContainerOperatorEqTest`
  pins both directions so they cannot diverge again.
- **Ability identity in constraint matching (FIXED).** Three sites matched an
  associated-type resolution to an ability constraint by NAME — one dedupe, two
  filters. `AssociatedTypeResolution` now carries the ability's content hash,
  populated at its three generator construction sites, and all three comparisons go
  through one `sameAbility` rule. Measured live rather than assumed: the path fires
  21 times across the typechecker suite and every one has a hash on BOTH sides, so
  the name never decides.
- **FIXED — forwarding a no-receiver operation.** This entry used to read "OPEN
  (design, not a fix)" and say that
  `let make: {} with Zero 'a -> 'a = {} -> Zero.zero {}` is refused. It is not:
  verified 2026-09-22 through the CLI, it type-checks (`make : {} with Zero 'a ->
  'a`) and RUNS, answering `0` for `impl Zero for Int`. `StaticAbilityOpTest` no
  longer pins a refusal — it pins the POSITIVE cases: "it forwards through a
  declared constraint", "the same wrapper resolves at each type it is used at",
  and "the stdlib Default forwards through a wrapper too".

  What the test still pins as a diagnostic is the genuinely undetermined case —
  "a produced type nothing determines is a diagnostic, not silence" — which is
  correct behaviour, not a gap. The old concern that a dictionary can only be
  reached through the RECEIVER's type no longer holds: a call site types its
  callee from THIS call, so an ability whose only target is its return resolves
  per call site.

  The related note on `AbilityChecker.validateAbilityConstraints` skipping a
  constraint whose type variable is still unsolved is correct for a generic body
  whose caller discharges it, and the case where nothing can discharge it is now
  the diagnostic above.

- **BUG 20 (FIXED) — every static ability operation was uncallable.** `ability
  Default for 'a where { default: {} -> 'a }` ships in the stdlib and had no
  working call form: `Default.default {}` crashed at runtime ("Expected record for
  field 'default', got: MezzeVariant"), the bare `default {}` was rejected with a
  message recommending the form that crashed, and a user ability's static
  operation was rejected outright with advice that cannot be followed ("Use
  'value.zero { args }'" — a static operation has no value to put in `it`).
  Cause: `Ability.op { it = v, … }` is DESUGARED to `v.op { … }`, so with no `it`
  there was nothing to desugar through; the call fell to the ordinary path, which
  builds a receiver by EVALUATING `memberAccess.receiver`. An ability name is not
  a value, and an uppercase one builds as a VARIANT CONSTRUCTOR — an open variant
  that unifies with whatever the ability's type variable wanted, so nothing
  objected until the runtime read a field off it. The receiver-taking forms only
  ever worked by going through that desugaring. An operation declaring no receiver
  now resolves through the type the call PRODUCES, and no impl for that type is a
  loud error naming both. See `StaticAbilityOpTest`.
- **CLOSED (2026-09-22), both halves.** The entry used to read "Still open": a
  static call whose produced type NOTHING pins (`Zero.zero {}` with no
  annotation) reporting no diagnostic at all. RUN IT — `StaticAbilityOpTest`'s
  "a produced type nothing determines is a diagnostic, not silence" is green;
  the message says "nothing here determines that type" and offers `with
  <Ability>`. Seventh stale "open" claim in three days.
  The second half — "two blanket `catch (e: Exception)` swallows in
  `TypedModuleEmitter` … the same shape and worth deleting" — IS done, and there
  were three, not two. See the section below.

### SOUNDNESS (FIXED) — seq exhaustiveness checked LENGTH but never ELEMENTS

A well-typed program that got stuck, found by re-running a note instead of
reading it:

```
let f: { xs: [Option Int] } -> Int = { xs } -> match xs is
  [] -> 0
  [Some { val = x }, ...rest] -> x + 1
f { xs = [None] }
```

This type-checked, then died at the runtime with *"Non-exhaustive match: no
variant tag matched — typechecker exhaustiveness guarantee violated"*.

`MatchValidator.seqExhaustivenessErrors` reasoned about ONE axis: how many
elements a seq has. `[]` plus an open-cons arm covers every length, so it said
total — and nothing asked whether the open-cons arm's HEAD accepts the element.
Its own doc named the gap ("we may miss a hole that is purely about element
coverage inside an open-cons") and left it.

The argument that kept it open was that requiring an irrefutable head would
reject `[Some x, ...t]` + `[None, ...t]`, which IS total. True, and it is the
wrong question. Take a seq longer than every arm's fixed width: no fixed-length
arm can match it, so it is matched — if at all — through an open-cons head. The
heads therefore have to be total TOGETHER, exactly as a variant match's arms do.
`seqElementCoverageErrors` asks that, reusing `missingInVariantField`, so nested
payloads recurse and a constructor destructured only refutably does not count.

Conservative in the same direction as the rest of the file: an irrefutable head
covers everything, and an element type that is not a CLOSED variant is not
judged — `[1, ...rest]` over `[Int]` is still accepted. That narrower hole is
[isNonEnumerablePrimitive]'s question (when is a set of literal heads total?) and
is pinned as a recorded decision, not left as an accident.

The error names the arm to add: `Missing case: [None, ...rest]`, hint `add a case
for: [None, ...rest]`. Verified through a freshly built CLI, not just the suite.
Pinned by 7 cases in `PatternExhaustivenessHolesTest` (including the two
boundaries that must stay accepted) and 2 in `SeqPatternInterpreterTest`, the
second of which lives on the runtime side so that "guarantee violated" sentence
cannot come back.

### Internal emit/lowering failures are reported, not swallowed

Three `catch (e: Exception)` handlers in `TypedModuleEmitter` (typed-AST build,
codec derivation, lowering) turned any non-diagnostic crash into a null module
and printed the detail only under `MEZZE_DEBUG` / `MEZZE_COMPILER_DBG` — off for
everyone who actually hits one. The program then died at the runtime with
"TruffleIR not produced by typechecker. typedModule is null": no location, no
cause, nothing to act on.

They are gone. A crash now becomes an `I0003_INTERNAL_EMIT_FAILURE` diagnostic
naming the phase and the underlying exception, with the cause attached so
`--verbose` prints the real stack (`TypeCheckError` gained a `cause`).

The ORDERING is the whole design, and deleting the swallows is what exposed it.
Emit reads what the solver produced, so on a module that did NOT type-check it
crashes in ways that are all downstream of an error already reported properly —
four gate tests went red on exactly that, each one a real diagnostic
(`missing fields … z`, `Unknown performer`, `not defined or not imported`) being
spoken over by the crash it caused. Emit therefore RECORDS its failure in
`EmitResult.internalFailure` and `TypeChecker.checkParsedModuleInner` decides, at
the one point that knows the complete error list (post-emit validator included):

> an emit crash is the news only when nothing else was wrong with the program.

Same shape as #79 — the good error already existed, something else just threw
first. Pinned by `InternalEmitFailureReportingTest` (4 programs that each crash
emit past a real diagnostic) so it cannot drift back.

### The rest of the sweep: 17 more swallows, all measured before touching

Those three were not alone. The method that found them generalises, and it is
the only honest way to do this: **probe each site with a firing counter, run
every suite with `-i --rerun-tasks`, and delete what never fires.** Guessing
which catch is "defensive" is how they got there. Every site below measured
ZERO firings across `:typechecker:test`, `:interpreter:test`, `:lsp:test` and
`:cli:test`, so none was safety — each was a wrong answer waiting to happen:

- `TypeAnnotationConverter.convert` wrapped seven times. On failure
  `AbilityValidator` answered "these two impls do not overlap" (a coherence
  check passing by failing to read), `TypeValidator` skipped the
  annotation-vs-inferred comparison it exists to make, and
  `ExprFunctionConstraints` DROPPED the newtype field-type pin and the
  record-construction pin — the latter's own comment explains that omitting it
  leaves `resultType` an unsolved var and crashes at runtime.
- `PrecompiledStdlib`'s prescan said "best-effort — non-fatal"; a crash left a
  module's functions with no dictionary methods recorded.
- `ModuleLoader` read an unreadable file as `""`, so a module became EMPTY and
  its consumers were told its names are "not exported".
- `ModuleLoader.getModule` caught everything and answered `null`. `null` means
  the module does not exist, so it now catches `ModuleError.ModuleNotFound` BY
  NAME and a circular dependency propagates.
- `TypedModuleEmitter` substituted an empty map for the stdlib prelowered
  tables — which re-lowers the whole prelude rather than degrading.
- `TypeChecker` made "no prelude" a silent mode; `ModuleTypeChecker.clearCache`
  left the cache empty after a clear.
- `ReadGlobalByHashNode` returned the FUNCTION when a global thunk's evaluation
  threw, handing a `MezzeFunction` to code expecting the value.
- `HashModuleLoaderNode` set `modulesLoaded = true` from a catch around the
  load, recording a failed load as a completed one.

**Two catches deliberately STAY**, and the reason is the ordering rule above:
`findPreludeMethodCarriers` and the effect-import suggestion in
`TypeAnnotationConverter` run while a diagnostic is ALREADY being reported, to
enrich its hint. A failure there must not replace the error it describes, and an
empty hint list is a real answer. Each says so in a comment, so they are not
mistaken for the pattern that was deleted.

Landed as `8c48b063d`, `a56dd6eb2`, `598150eeb`, `a944475e5`.
- **BUG 19 — CLOSED. All four declarations are fixed and the allowlist is empty.**
  `DictJustificationGateTest.unjustifiedByOpenTypeVar` is now `emptySet()`, so the
  gate asserts the strong property: every dictionary parameter in the stdlib is
  justified by a constraint its declaration makes. An entry fails the gate, and so
  does a listed one that stops firing.

  The history below is kept because the two halves closed for DIFFERENT reasons,
  and the second one is the more useful lesson. `enumerate` / `zip_with_index`
  were NOT fixed locally: they closed as a consequence of the elaboration work
  that took the baseline from 861 rows to 99, because a call site now types its
  callee from THIS call rather than leaving the callee carrying its declaration's
  own variables — so the recursive accumulator's `'z` is pinned by the `cons` that
  fixes it, and no dictionary is demanded for a variable nobody can supply.
  - `Nat::is_even`/`is_odd` (FIXED) computed `__native_nat_to_int {…} % 2`. A
    native reference is typed as a bare variable and pinned by whatever uses it —
    for every other operation in that impl, the operation's own declared return.
    These fed the result into `%` instead, so nothing said the arithmetic was on
    Int. They now go through `to_int`, the module's own typed name for that
    native; both ratchets moved (the dict allowlist and two `VARTYPE_RECEIVER`
    baseline rows). The general hole is unchanged — a raw native call's Mezze type
    is undeclared — and note the runtime `NativeSignatures` registry cannot supply
    it: its `SlotKind` is the ABI, not the type (`__native_nat_min` returns LONG
    and is a `Nat`), so reading types off it would be a fresh guess.
  - `list::enumerate` (and `zip_with_index`, its alias) compute `acc.i + 1` in a
    `fold_left` callback. Traced end to end: `acc`'s type is still the declared
    `'acc` after the substitution is applied — the solver never bound it — so
    emit's member-access path finds no record to read `i` off and stamps the read
    `VarType("unknown")` (the `?:` there is a resolution fallback, and it is what
    turns an unsolved variable into a type the scan then misreads). Ruled out by
    measurement: same-module instantiation works (a polymorphic function used at
    two types in one module infers fine), callback parameter shapes arrive from
    the call, and the identical fold over `seq` — same `<...>` effect row —
    infers. What is different is that the accumulator is RECURSIVE:
    `{ acc: List 'z, i: Int }` where `'z` is fixed only by the `cons` inside the
    callback that `'acc` is supposed to type. This is the `UNBOUND_TYPE_VAR` row
    the elaboration baseline already carries for these two, so it closes with A.2
    (take that baseline to zero) rather than as a fix of its own.
- **D.3** INVESTIGATED; no change made, and that is the finding. Inherent impl
  operations are excluded from parameter seeding (`!isInherent` in
  `TypedAstBuilder.buildAbilityImpl`) because they have no ability declaration to
  read a signature from — the same asymmetry that produced BUG 7. But the
  receiver's type IS known there: the builder already constructs the op's context
  type as `{ it: <target> } -> <solved return>`. I added seeding from that source,
  confirmed it fires **762 times** across the stdlib supplying real types
  (`it=TypeApplication`, `key=StringType`, `f=FunctionType`), and could not make
  any program behave differently with it on or off — including the shapes it
  should most affect, a component `==` inside an inherent op. Reverted: an
  unjustified change to impl-op body typing is not worth carrying on the path
  whose last such change caused a StackOverflow (the newtype-seeding incident).
  A.1's merged impl-op solves are the likely reason those cases already work.
  `InherentImplBodyTypedTest` keeps the shapes as coverage. **D.3's remaining
  value needs a case that FAILS first** — the untyped-parameter COUNT cannot
  supply one, because for a seeded op the emitted parameter type is deliberately
  a laundered fresh variable (mono specializes on it), so that metric partly
  measures a design choice rather than a gap.
- **D.1** PRECURSOR LANDED; the change itself is sized and not started.
  Inspect has no generated impl: it is an implicit "everything derives it" in the
  typechecker plus a deep-printer in the runtime, and the two agree only because
  the printer never refuses — a record holding a function renders
  `{ name = "d", run = <function:lambda> }`, which no field-by-field derivation
  produces. **617 assertion sites across 110 test files depend on the exact
  strings**, so replacing the printer without knowing what it emits is a 617-site
  guess. `InspectRenderingGoldenTest` + `inspect-rendering-golden.txt` record the
  rendering of 33 shapes, which turns D.1 into "reproduce this file" — mechanical
  and verifiable — and catches any accidental change to user-visible output as
  one readable diff instead of scattered failures. Facts worth knowing from it:
  the three container kinds print with three different bracket styles
  (`List(1, 2)`, `Set{1, 2}`, `Deque[1, 2]`), a newtype prints through its
  constructor (`Money.(5)`), and `<function:lambda>` is the case with no
  derivable equivalent. **D.2** Structural fast path from a PROVEN
  property of the evidence tree + perf gate. **D.3** Test typed hand-written
  bodies (`impl Eq for N { it.q == r.q }`).
- **F** PARTLY LANDED.
  *`canDeriveAbility` — done, and it was hiding a divergence.* `TypeValidator`'s
  copy had the same decision arms as `AbilityChecker`'s but no cycle guard, no
  record expansion, and **no newtype rule** — and it gates the
  unsatisfied-ability-constraint check, so a newtype with no `impl Eq` used where
  Eq is required was silently ACCEPTED. Both now call
  `derive/DerivabilityRules.canDeriveAbilityStructurally`; only the
  component-satisfied test stays per-caller, because one consults registered
  impls and the other matches target annotations in scope.
  `DeriveRuleAgreementTest` pins the newtype case in both directions.
  *`substituteTypeParams` — done.* The two differed in OPPOSITE directions: the
  `ImplValidator` copy rebuilt a `TypeApplication` through `WellKnownTypeApp.of`
  so a well-known constructor regains its identity hash, the `Unification` one
  tolerated the `'` prefix on lookup. The survivor does both.
  *One unifier — RE-STATED.* `MonoTypeOps.unify` and `Unification.unify` are NOT
  duplicates: one is a one-way pattern MATCHER with deliberate mono-specific
  asymmetries (refuse to bind a free value var; symmetric free-var acceptance;
  distinct-declared-record veto), the other is the solver's two-way unifier.
  Merging them would be wrong. The real duplication is **`typeMatchesTarget`**,
  which exists twice (`MonoTypeOps.kt:63`, `TypedASTCompiler.kt:4285`) with
  overlapping prim/identity/TypeApplication arms — the mono copy's own comment
  says it "must agree with the compiler's typeMatchesTarget", i.e. the coupling
  is already known and maintained by hand. They are not mergeable by union: the
  compiler's extra arms (Bool-variant normalisation, VariantType/TypeApplication
  alias recovery for a stripped identity) exist for specific fixed bugs, and
  giving them to mono would make it match more eagerly and seed wrong
  specializations. Needs its own pass with targeted tests per arm.

- **BUG 24 (FIXED, 6263f91b1) — two same-named abilities in different modules
  were one ability.** `show_a` and `show_b` each declare `ability Show for 'a`.
  They are different abilities: implementing one says nothing about the other. A
  value implementing `show_b::Show` discharges a demand for `show_a::Show`, with
  no diagnostic, and the call then dispatches to an operation whose declaration
  the caller has never seen. This is BUG 9's shape (same operation name, two
  abilities) one level up: same ABILITY name, two modules.

  Traced with both hashes in hand. `show_a::Show` (render -> Str) hashes to
  `56e38553`, `show_b::Show` (render -> Int) to `a070db73`; `show_b`'s impl is
  correctly tagged `a070db73`, but `use_a`'s demand — declared in `show_a`, so
  `56e38553` — ARRIVES as `a070db73`. The demand is wrong before any lookup runs.

  FIXED, and the registry was not the thing to change. The identity was DROPPED and
  then guessed back from the spelling, in two independent places — which is why
  closing either alone measured as a no-op:

  - DEMAND: generalization converted the constraint to a scheme `AbilityConstraint`
    with no hash field, `instantiate()` produced a `FreshAbilityConstraint` with
    none either, and the call site re-resolved the NAME in the importing module's
    table. All three now carry `abilityHash`.
  - IMPL: an imported impl's ability was resolved by name in the IMPORTER's table,
    which answers null when the importer never imported it, so `show_b`'s impl
    arrived untagged. Identity now comes from the impl's OWN module, and the name
    channel may only supply impls that do not claim a DIFFERENT ability.

  `DeclarationRegistry` still keys abilities by name; nothing on this path asks it
  to any more. Kept deliberately conservative: an impl whose module merely IMPORTED
  the ability still takes its tag from the importer's table (a tag is REQUIRED —
  the static-op path matches it strictly, and leaving those untagged lost
  `impl Default for Int` and `for Bool`), only STAMPED hashes are used, and the
  name channel is filtered rather than removed.

  The four approaches below were measured and reverted BEFORE the root was found.
  They are kept because each names a real constraint on any future change here:
  - hash-keying the three name comparisons (`AnnotationValidator` x2,
    `TypeValidator`) — 10+ ability-annotation tests fail, because an annotation's
    constraints and the inferred usages derive their hashes by different routes and
    one ability carries two;
  - restricting the impl lookup to the hash channel, or to hash plus impls carrying
    no hash of their own — both break `Default.default` at `Int` and at `Bool`;
  - making the hash answer final in `canDeriveOrHasImpl` — same two;
  - pinning each imported impl's ability identity in its own module — produces
    hashes that disagree with the ones demands carry, the same defect one level down.

  Also landed on the way: `checkAbilityImplementation` held an inline duplicate of
  `abilityImpls`'s lookup that had drifted, so fixes to the helper never ran on the
  path that decides discharge. It is now the one helper.
  `AbilityIdentityCrossModuleTest` carries the repro and all three properties,
  enabled and passing.

- **B-AETHER (FIXED) — native `mez sync` could not resolve `[maven]` deps.** Three
  distinct defects, each hidden behind the one in front of it. Verified END TO END
  on the NATIVE binary (`cli/build/native/nativeCompile/mez sync` against a real
  Maven Central coord), not on the JVM.

  1. **`hasDeps` did not count `[maven]`.** Sync's "no dependencies" short-circuit
     looked at `[dependencies]`, `[dev-dependencies]` and `[path-dependencies]`
     only, so a package whose sole dependency was a maven coord printed "No
     dependencies to sync" and returned 0 — success, nothing fetched. It survived
     because every maven test added a path-dep purely to get past it, with the
     comment "Sync short-circuits on 'no deps' — force one path-dep". Now counts
     maven, jars and the polyglot package lists; `SyncMavenTest` has a maven-only
     case with no workaround.
  2. **The reported bug: `RepositorySystem missing from service locator`.**
     `MavenRepositorySystemUtils.newServiceLocator()` instantiates services by
     REFLECTION, which native-image cannot do unconfigured. Replaced with
     `RepositorySystemSupplier` (maven-resolver-supplier), which builds the same
     graph with plain constructor calls and needs no native-image config at all —
     and is the supported replacement, the ServiceLocator API being deprecated. It
     is Maven-aware (its `getArtifactDescriptorReader` takes Maven's
     `ModelBuilder`), and it supplies the connector and file/http transports
     itself, so the three `addService` calls are gone rather than moved.
  3. **The super POM was not in the image.** With Aether wired, resolution got as
     far as downloading and then failed: "The super POM
     /org/apache/maven/model/pom-4.0.0.xml was not found, please verify the
     integrity of your Maven installation". It lives inside
     `maven-model-builder.jar`; native-image embeds no jar resource unless told.
     Added to `resource-config.json`.

  Found while verifying, and fixed alongside: **`logback.xml` was not in the image
  either**, so the native binary fell back to logback's DEBUG default and `mez
  sync` printed **1311 lines** of Apache HttpClient wire debug around its output
  (the JVM build printed 0). Same cause, same fix; now 0 on both.

  FOLLOW-UP, now FIXED (see below): `commons-text:1.12.0`'s compile-scope
  `commons-lang3` was not fetched — only the direct artifact and its parent POM.

- **TRANSITIVE MAVEN DEPS WERE SILENTLY DROPPED (FIXED).** Every real-world
  `[maven]` dependency resolved to ITSELF ALONE, on JVM and native alike, and
  `mez sync` reported success. Two defects compounding:

  1. **The session carried no system properties.** POM PROFILE ACTIVATION is
     evaluated against them, and `MavenRepositorySystemUtils.newSession()` leaves
     them empty for the caller to fill. So the model builder could not answer
     `<activation><jdk>[11,)</jdk></activation>` and reported "Failed to determine
     Java version for profile java-11-up" — eight times for `commons-text`, whose
     parent `commons-parent` declares eight such profiles. The effective model
     failed to build.
  2. **A failed descriptor was treated as "no dependencies".** Aether's default
     policy ignores both missing and invalid descriptors, so the model failure
     above turned into an EMPTY dependency list rather than an error. Resolution
     "succeeded" with the transitive closure truncated to the roots — silently,
     which is what made this invisible for so long.

  Both fixed: the session takes `System.getProperties()`, and the descriptor
  policy is strict so an unreadable POM is an error instead of an empty answer.
  Verified on the NATIVE binary: `commons-lang3:3.14.0` now lands in the cache and
  in `Mezze.lock` with `transitive_from` pointing at `commons-text`.

  Why the tests never caught it: every fixture POM in `MavenResolverTest` has no
  `<profiles>` at all, so `transitive dep is resolved alongside its parent` passed
  throughout. There is now a fixture with a jdk-activated profile, and it fails
  without the fix.

## BUG 25 — FIXED: ability validation ran BEFORE the rounds that resolve its types

Found 2026-10-17 while benchmarking the JSON codec against Java.

```mezze
seq::map { xs = seq::range { start = 1, end = 4 }, f = { x } -> x * 2 }.to_json {}
# RuntimeException: Expected record for field 'encode', got: MezzeSeq
```

It compiles. The `Encode` dictionary slot receives the RECEIVER instead of a
dictionary — the "dictionary not arriving" shape, and the same symptom BUG 13
had in a different position.

### What it is NOT

Almost every neighbouring shape works, which is the useful part:

```mezze
seq::range { start = 1, end = 4 }.to_json {}                      # works — a call receiver is fine
[1, 2, 3].to_json {}                                              # works
{ a = 1 }.to_json {}                                              # works
seq::filter { xs = [1,2,3], p = { x } -> x > 1 }.to_json {}       # works — a HOF is fine
seq::map { xs = [1,2,3], f = { x } -> x }.to_json {}              # works — identity lambda
let rows = seq::map { … f = { x } -> x * 2 }   rows.to_json {}    # works — bound first
```

So it is neither "call-expression receiver" nor "higher-order function".

### The trigger

An element type produced by a lambda whose body uses an ABILITY operation
(`x * 2` → `NumMul`), so the element is still a type variable with a pending
constraint when the `Encode` dictionary is chosen. A `let` resolves it first,
which is why binding the same expression works. It travels with the value, too:

```mezze
seq::reverse { xs = seq::map { xs = [3,2,1], f = { x } -> x * 2 } }.to_json {}   # same crash
```

### Fix

`finalizeDeferredAbilities` validated ability constraints FIRST, then composed
deferred inference, then ran the associated-type rounds to fixpoint. Validation
SKIPS a constraint whose type is not yet resolved — and resolving is exactly
what those later rounds do. A SECOND validation pass now runs after the
fixpoint.

The first pass cannot simply be moved there: it also INFERS, and the rounds
consume what it infers. Moving it broke `AbilityMethodCallTest` and
`AbilityCombinationMatrixTest`, which then saw a `VarType` where a concrete type
belonged. So the second pass is additive, and reports only when the first found
nothing, so one failure is never reported twice.

### Diagnosis (2026-10-17, instrumented)

Traced by probing the compiler and the ability checker on the failing and the
working program. The two differ in ONE place and it is not where it looks:

| | let-bound | inline |
|---|---|---|
| `receiverType` at the call | `Seq Int` | `Seq Int` — IDENTICAL |
| `to_json` opHash | `d69c6203` | `d69c6203` — IDENTICAL |
| `concreteTypesForDict` | `[Int, Seq Int, …]` | identical |
| `checkAbilityImplementation("ToJson", …)` | **called** | **NEVER CALLED** |
| codec impl for `Encode JsonC [Int]` | GENERATED | never generated |
| `abilityOpIndex["encode"]` at emit | 1 op | **0 ops** |

So the element type is NOT the problem — it is fully resolved to `Int` in both,
and the compiler sees the same concrete types either way. The `ToJson` demand
simply never reaches the ability checker when the receiver is a non-identifier
expression, so `impl ToJson for 'a … with Encode JsonC 'a` is never selected,
its obligation never recursed into, and no codec impl is synthesised. The
compiler then needs an `encode` dictionary, finds an EMPTY op index, and emits a
name-based field read — which is the runtime crash.

Where to look: `ExprMethodConstraints.tryGenerateMethodCall` raises
`AbilityRequired(ToJson, freshVar)` (around the `abilityTypeVars.isNotEmpty()`
branch). That constraint never arrives in `AbilityChecker`, so
`finalizeDeferredAbilities` → `validateAbilityConstraints` never checks it.
Confirm whether `tryGenerateMethodCall` returns early for a receiver that is not
a `ParsedIdentifier`, and the demand is generated on some other path that drops it.

Investigated and NOT the cause, so do not re-derive these:
 - the unresolved-element-type theory (the type IS resolved — measured);
 - `checkCodecAbilityImplementation`'s `containsVarType` guard (never reached);
 - `generatedCodecImpls` leaking across compilations (the inline case fails when
   run entirely alone, with nothing generated by anyone);
 - `abilityObligationAtCallSite` dropping an obligation whose type args are all
   concrete (`varIndex < 0 → return null`). That IS a real hole and worth closing
   on its own, but fixing it does NOT fix this bug — tried, measured, reverted
   for want of a test that it changes any behaviour.

### Acceptance

`JsonSeqElementDictTest` — 6 neighbouring shapes enabled and passing so a fix
cannot break them, plus the 2 failing cases `@Disabled` naming BUG 25.
Remove the `@Disabled` to land it.

---

Guarantee after Track 2: every ability use is resolved to one instance or a
dictionary parameter AT ELABORATION TIME, the compiler only reads evidence, a
gap is a compile error, and the runtime never decides equality/ordering/hashing
itself (the ratchet). Not covered: lawfulness of user instances (an `Eq`
inconsistent with `Hash`), and performance — hence D.2's proof, not a guess.

Gates for every change: `:typechecker:test` and `:interpreter:test` SEPARATELY,
`--no-daemon`; stdlib type changes need `:cli:clean :cli:compileStdlib`.

---

## FIXED (2026-10-28) — a module-qualified type annotation never resolved to its declaration

**Symptom.** `let s: std::syntax::Expr = IntExpr { … }` fails with *declared as
std::syntax::Expr but expression has type Expr*, while the same line with
`use std::syntax::{ Expr }` and `let s: Expr = …` passes. Any value of the type
fails against the qualified spelling, so a function written
`{ e: std::syntax::Expr } -> std::syntax::Expr` cannot accept or return one.

**Root cause.** `TypeAnnotationConverter` turns `ParsedQualifiedType` into
`WellKnownTypeApp.of(constructor = "std::syntax::Expr", typeHash =
resolveTypeHash("std::syntax::Expr"))`. No resolver knows a qualified name, so the
result is a type application with no identity and a constructor no declaration
has: it unifies only with itself. The unqualified path resolves the name through
the module's imports to the declared type.

**Fix direction.** Resolve the qualifier to a module, the name to that module's
declaration, and produce exactly what the unqualified, imported name produces —
one resolution for both spellings, not a second walker.

**Found while** anchoring quotes to `std::syntax` types; quotes avoid it by
bringing the types into scope under hidden names (`QuoteTypes`).

### FIXED 2026-10-28 — the module path was being discarded

The fix direction above was right about WHERE, and the cause was narrower than
"no resolver knows a qualified name": `TypeChecker` walks
`loadedModules: Map<ModulePath, …>` to index every loaded type and wrote

```kotlin
for ((_, mod) in loadedModules) {            // key discarded
    transitiveTypesByHash[it.name] = it      // bare name only
}
```

The path was available one line before it was needed. Indexing each loaded type
under its qualified spelling as well is the whole of part 1; everything
downstream was already hash-driven and needed no change —
`DeclarationRegistry.resolve` prefers the hash over the name, so
`declarationFor` finds the declaration and variant expansion works, and
`unifyTypeApplications` relates the two spellings through `sameDeclaredIdentity`,
the same mechanism that already lets a renamed import unify with its
declaration. No second walker, as the fix direction asked.

Keyed by SPELLING, never reduced to the bare name: `allTypeHashesByName` holds
one entry per bare name across every loaded module, so resolving `a::b::T` by
looking up `T` would answer with whichever module won that slot.

Two more parts came out of probing it:

  2. A GLOBALLY NAMEABLE type resolves on its LAST SEGMENT. A builtin belongs to
     no module — `Map` is not a member of `std::collections::map` — and a
     well-known stdlib type resolves bare with no import at all (measured:
     `WellKnownHashConstants.resolveTypeHash("Expr")` answers). For those the
     qualified and bare spellings must denote ONE type. USER DECISION: both
     spellings resolve to the same type, rather than the module not exposing the
     name.
  3. A qualified spelling resolving to NOTHING is now refused.
     `std::syntax::NoSuchTypeHere` and `no::such::module::Thing` type-checked
     before — `UnknownTypeValidator` skipped qualified names, justified as
     "resolved by the import machinery", which was written when none of them
     resolved.

### KNOWN COST of part 2, pinned as a test

The qualifier goes UNCHECKED for a global type: `std::str::Map Str Int` resolves
as readily as `std::collections::map::Map Str Int`. Nothing records which module
such a type would belong to, and for a builtin the answer is "none", so checking
it means inventing a type-to-home-module table for this one case. Accepted
deliberately; `a builtin under a wrong module path still resolves` pins it so a
change is a decision.

### Two things I got wrong on the way, so they are not re-derived

  - I called bare `Expr`-without-import a TRANSITIVE SCOPE LEAK. It is not.
    Instrumenting `UnknownTypeValidator.checkName` printed
    `wellKnown=true` — it is a well-known stdlib type, globally nameable by
    design. The asymmetry was that the QUALIFIED form alone was refused, i.e.
    the explicit spelling losing to the implicit one, which part 2 fixes.
  - I added a targeted "module is not imported here" diagnostic
    (`QualifiedTypeModuleNotImported`) with a confident comment. A probe printed
    `bareResolves=false` on the very case it was written for: it could never
    fire. Deleted rather than shipped.

Also corrected: a first attempt at a test used
`std::collections::map::Map Str Int` as the "declared type with arguments" case.
`Map` is a BUILTIN, so that spelling named nothing and the test failed for a
reason unrelated to what it claimed to check. It is now the builtin case, which
is what it always was.

### Acceptance — met

`QualifiedTypeAnnotationTest`, nine cases. Each of the three parts is
independently break-verified: removing part 1 fails the two resolution cases,
part 2's converter half fails the two builtin cases, its validator half fails the
no-import case, and part 3 fails the two refusal cases.

---

# Found 2026-10-26/28 while landing the HTTP streaming work (only 28 still open)

Each was measured, not inferred, and the measurement is written down. Where I
ruled something OUT that is recorded too, because a wrong suspect costs the next
person the same hour it cost me.

---

## BUG 26 — FIXED: a constraint variable living only in the effect row got a placeholder

```mezze
ability Shape for 'e where { shape: { it: 'e } -> Str }
type Bad = { why: Str }
impl Shape for Str where { shape = { it } -> "STR" }
impl Shape for Bad where { shape = { it } -> "BAD" }
let describe: { e: 'e } with Shape 'e -> Str = { e } -> e.shape {}

describe { e = { why = "x" } }      # COMPILES. Should not, or should pick Bad.
```

The record literal is structurally identical to `Bad` but anonymous, and no impl
targets it — impl targets are NOMINAL on purpose
(`project_impl_targets_stay_nominal`). The constraint is satisfied anyway.

In the stdlib this is `catching_any` with a record-typed thrown error:
`throw { error = { at = …, message = … } }` type-checks and fails on the wire.
Pinned at its failure by `HttpCatchingAnyTest.a record thrown error does not
dispatch yet`, which asserts only that it fails LOUDLY — the message has been
seen two ways (see BUG 31).

RULED OUT as the cause of the symptom moving: the `catching` fold (reverted, and
`http_server.mz` is byte-identical to before it) and the captured-function fix
(turning its guard off changes nothing).

NOT the same thing as these, both of which are correctly refused today — do not
re-measure them:
  - a plain missing field: `error[T0205]: Field 'nope' not found … Did you mean 'n'?`
  - a no-matching-impl call on a NAMED record: `error[V0402]: Rec does not
    implement 'C'. To enable this, implement: impl C for Rec where { … }`

### DECIDED 2026-10-27: the alias wins

User: "if alias is present we use that alias … thus `describe { e = { why = "x" } }`
should also work." So an anonymous record literal whose shape matches a declared
alias HAS that alias's type, and dispatch follows.

That is already the intended rule — `adoptRecordAlias` (ast/RecordAliasAdoption.kt,
landed 2026-08-18) — and it is NOT the broken part. Measured:

  - The minimal shape ALREADY WORKS. `let something = { why = "x" }` and the
    inline `describe { e = { why = "x" } }` both answer `BAD`, i.e. they dispatch
    to `impl Shape for Bad`. Do not re-measure this.
  - For the stdlib case, adoption FIRES. Instrumenting the canonical rule during
    `HttpCatchingAnyTest`'s record case shows the thrown literal arriving fully
    determined — `{at=[Str], message=Str, expected=Str, found=Option Str}` — with
    exactly one candidate in the pool, `BadInput`. The pool does list it twice,
    but with the SAME hash (`BadInput@c33a2009d2`), so `.distinctBy { hash }`
    collapses it and `singleOrNull()` succeeds. The literal gets the identity.

### ROOT CAUSE, traced 2026-10-27: adoption needs solved types, dispatch needs them sooner

The chain, each step measured:

1. Dispatch reads the SUBSTITUTION. `obligationDispatchTypes` calls
   `harvestVarBindings(declared.returnType, substitution.apply(callType), …)`,
   and `resolveOpFromObligation` matches those args against each impl's
   `targetTypes` with `typeMatchesTarget`.
2. At that point the record is ANONYMOUS. Instrumenting `typeMatchesTarget`:
   `concrete=RecordType/{ at: [Str], … } id=Anonymous hash=null ||
   target=TypeApplication/BadInput hash=c33a2009d2`. The target's hash is right;
   the concrete side has none, so the identity early-return cannot fire and the
   `when` below has no arm for (RecordType, TypeApplication).
3. Adoption DOES fire — but only at EMIT. Printing the call site:
   `ExprRecordConstraints.generateRecordLiteral` → `matched=[]`, while
   `TypedAstBuilder.buildExpr` → `matched=[BadInput]`.
4. WHY constraint-gen cannot adopt: at that point the literal's field types are
   still VARIABLES — `{at=['a], message=Str, expected=Str, found='a}` — and the
   canonical rule compares field types EXACTLY. `'a` is not `Option Str`. The
   types only become determined by the solve, which is after the substitution
   dispatch reads.

That is the deadlock: adoption is OUTWARD recovery and needs solved types, so it
can only run at emit; dispatch needs the identity during the solve.

### Tried and REVERTED (so it is not tried again)

Adding IMPORTED aliases to constraint generation's pool. The pool is built from
`context.typeDeclarations` (registry only) while emit merges registry + import
context, which looked like the gap. It is not: measured `imported=0` for the
module in question, and the pool already contained `BadInput` from the registry
— the field TYPES are what fail to match, not the alias's presence. The change
had no demonstrable benefit (it did move the error message, which is a reason
against keeping it, not for) and was reverted.

### Tried and REVERTED, second attempt: adopting at the dispatch boundary

The obligation's args arrive with SOLVED fields and no identity, so adopting
THERE looked like it would work, and cheaply: `printTypeDefs` is already on the
compiler (built by #394 so a nominal receiver could be printed) and
`PrintTypeDefs.resolve` already hands back a closed record as
`RecordType(fields, rowVar = null, identity = declared(name, hash))` — the exact
pool the adoption rule wants, local shadowing imported. Wired it into
`obligationDispatchTypes`; the bare literal still failed, identically.

WHY it cannot work from there: the failure is `Field not found:
into_error_response` at RUN TIME, i.e. the call was lowered as a FIELD READ. That
decision is taken during CONSTRAINT GENERATION, when the method-call ladder finds
no impl for the receiver and bails to a structural field access — long before any
dictionary resolution the compiler does. Adopting at the dispatch boundary fixes
a lookup that is never reached.

So the layer matters: the record must carry its identity by the time the
method-call ladder runs, which is while its fields are still variables.

### The cure that exists for the analogous case

The RECEIVER position had this same problem and was fixed on 2026-10-23: it
"takes its expectation from the called ability's impl target and UNIFIES (pinning
the open field); adoption then fires by itself". The same move applies here, one
position over — a `throw`'s payload, whose type flows into the effect row's
`'error` and from there into the ability constraint. Pin the literal's open
fields from the candidate impl targets before solving, and adoption fires on its
own.

That is inference work in the same place as the receiver fix
(`ExprMethodConstraints`' receiver-expectation logic), not a patch at the
dispatch boundary. Matching structurally inside `typeMatchesTarget` instead
would duplicate the adoption rule in a second place and is the wrong shape.

### Works today, for the record

An ANNOTATED thrown record dispatches correctly: `let bad: BadInput = { … }` then
`throw { error = bad }` answers 400 through `impl IntoErrorResponse for BadInput`.
So does a thrown `Str` (500). Only the BARE literal fails.

### THE ACTUAL CAUSE, found 2026-10-27 by println: a PHANTOM type param

Everything above is real and none of it was the cause. Two fixes closed it, and
a third thing hid it.

**Fix 1 — `MonoDriver.typeParamAppearsIn` stopped at the effect row.**
`catching_any` is

```mezze
pub let catching_any
  : { handler: { m: Matched } -> 'r <Exception having 'error = 'e, ...> }
  with IntoResponse 'r, IntoErrorResponse 'e
  -> { m: Matched } -> Response <...>
```

`'e` appears in no parameter, no return, no record, no application — only in
`having 'error = 'e`. The walk's last arm read `is EffectRow -> false`, so `'e`
came back absent and `deriveTypeArgs` classified it PHANTOM: "declared in the
scheme but never referenced … substitution over an absent name is a no-op, so
any placeholder yields the same specialized body. Pick a stable value so the
spec-hash is deterministic" — `MezzeType.IntType`.

That reasoning holds only for a name nothing else reads. A `with` clause reads
it: `resolveAbilityConstraints` substituted the placeholder and asked for
`IntoErrorResponse Int`. The probe printed it exactly —

```
P5 constraint ability=fc83f3 args=[Int] implsForHash=3
   targets=[[Str], [HttpError], [BadInput]]
P5   -> NO EVIDENCE, dropped
```

— and that line is the whole bug: the question was asked at `Int`. No impl
claims it, the evidence was dropped, **and the specialization was emitted
anyway**, with `error.into_error_response {}` still a raw FIELD READ. The call
site then took the mono rewrite and returned before injecting anything:

```
P3 MONO-TAKEN catching_any specializedNeeds=null
   originalNeeds=[into_response, into_error_response]
```

The generic `catching_any` needs two dictionaries; its specialized twin was
registered as needing none. Hence `Field not found: into_error_response`.

The walk now descends into the row's `effectInstances[].associatedTypes` and
into `abilityConstraints`, matching `MezzeType.anyChild`, which already did
both. `'e` is then a real param, nothing binds it, no specialization is
produced, and the ordinary generic path injects the dictionaries.

This is the SAME blind spot as item 2 in `HttpCatchingAnyTest`'s class header
("the binder walked parameters, results, records and applications but never the
EFFECT ROW"), in a second walker. `collectVarTypes` in the same file still stops
at the row; it PAIRS vars for unification, so widening it changes what unifies,
and it was left alone deliberately.

**Fix 2 — with a dictionary now injected, it resolved to the WRONG impl.**
`Expected String for field 's'`: resolution's later pass descends into record
FIELD types, so `message: Str` found `impl IntoErrorResponse for Str`. A bare
literal has to earn its alias's identity, and the adoption rule compares field
types exactly, so it cannot run while they are variables. It now runs where they
are first known — `adoptBareRecord`, called from
`resolveOpHashFromConcreteTypes` and living in `DictEvidence.kt` beside the rest
of the evidence code. The pool is `printTypeDefs` (#394 built it so a nominal
receiver could be printed; `PrintTypeDefs.resolve` already yields a closed record
with a `Declared` identity, local shadowing imported — exactly what adoption
wants, so there is no second source of truth).

Removing either half brings the failure back, each with its own message —
measured both ways round.

**What hid it: `MezzeTestHelper` holds a SHARED static `TypeChecker`.** The
engine is fresh per run, the checker is not. A program run after one that already
compiled this route PASSED, so the same source failed alone and passed in a class
whose earlier test warmed it. Four probe shapes answering 400 were all artifacts
of the first one. This is a live test-isolation hazard well beyond this bug: a
genuinely broken program can go green in the suite purely by position.

### What this says about the earlier root-cause chain

Steps 1–4 above describe a real layer — the record IS anonymous at the
substitution dispatch reads, and adoption genuinely cannot run during the solve.
That is Fix 2. What the chain never reached is that the call site was not
consulting dispatch at all: it had taken a monomorphized specialization built on
a placeholder. "The cure that exists for the analogous case" (pinning open fields
from candidate impl targets in `ExprMethodConstraints`) was therefore aimed at
the wrong layer and was not needed.

Also corrected: "So does a thrown `Str` (500). Only the BARE literal fails" was
true of the ROUTER only. At user level a thrown `Str` fails too, and harder — a
record is rescued by mono's own #333 structural recovery
(`anonymousRecordMatchesDeclaredRecord`) while a primitive has no such fallback.
`ThrownTypeInConstraintTest` is that case, minimal and off the stdlib.

### Acceptance — met

`describe { e = { why = "x" } }` answers `BAD`. `HttpCatchingAnyTest`'s record
case asserts 400 through `impl IntoErrorResponse for BadInput`.
`ThrownTypeInConstraintTest` pins the compiler rule on a user-defined ability.
`BareRecordDispatchTest` keeps the plain shape honest — its four cases pass
WITHOUT the fix, which is now stated in its header rather than implied away.

---

## BUG 27 — CLOSED as a class: two more name-keyed lowering fallbacks

`TypedASTCompiler` resolves a call it found no frame slot for by searching BY
NAME, in three places. One is fixed; two are not:

  - `declIndex?.values?.find { it.name == fn.name }` in `compileCall` — FIXED
    (dd40f2c13). A captured function has no local slot, so the search answered
    for whatever declaration shared the name, and a user's top-level
    `let handler` was CALLED in place of the handler a route was given.
  - `localFnAliases[fn.name]` — OPEN, same function, same shape.
  - `recursiveLetLambdas[fn.name]` — OPEN, read at both `compileVar` and
    `compileCall`, and deliberately unscoped per function body.

### CLOSED 2026-10-27 as a class: one was real, the other two do not reproduce

Measured, each in the shape its own condition requires:

  - `localFnAliases` only answers when the aliased target carries DICTIONARY
    methods, so the alias has to name a CONSTRAINED function. With that set up
    and a captured parameter of the same name, the CAPTURE wins (222).
  - `recursiveLetLambdas` takes the direct path only for a TAIL call. Same
    arrangement, the capture wins (222), and the recursive let still recurses.
  - The control matters: `the alias answers when it is the one called` returns 2,
    so the alias path is live and the two results above are not vacuous.

Why the fixed one differed: the `declIndex` scan is the LAST fall-through, reached
only after everything else failed, so a capture — which has no frame slot — landed
on it. These two sit EARLIER, behind conditions a capture does not satisfy.

Kept as coverage in `CapturedVsSameNamedLocalTest` rather than deleted: the
name-keyed lookups are still name-keyed, so if one starts answering with the
local's value the class is back. The real cure is keying them by the binding's
identity — `project_name_to_identity_sweep`.

### How the fixed one was fixed (learned the expensive way)

Guard the LOOKUP, and fall through to the `emitCallIndirect(fnIR, …)` already
beneath it — `fnIR` is correct because `compileVar` resolved it. Do NOT teach
`resolveLocalSlot` to return the capture slot: that breaks 37 tests, every one
recursive, because a recursive let's self-call then goes indirect through a slot
still null while its closure is being built. Measured.

---

## BUG 28 — FIXED: `response_file` turned a read error into a clean end of file

```mezze
step = { s } -> match FileStreaming.read_chunk { handle = h, max_bytes = … } is
  Err { error = _ } -> Done        # a failed read is indistinguishable from EOF
```

A download that dies at 40 KB of 200 answers `Done`, so the caller gets a short
file and a success. Both streaming paths landed in 0a6cf65f7 and 014a3f088
report truncation instead — the inbound reader THROWS, and `with_download`
reports it from `close`, where the scope is still present to be told. This is
now the odd one out.

### What Rust's web frameworks do (researched 2026-10-27)

They ABORT THE CONNECTION. There is no third option, and the reasoning is the
same one that makes this a bug here:

  - axum: a stream passed to `Body::from_stream` that yields an `Err` makes axum
    abort the connection — "closing the connection is pretty much the only
    standard way to signal to the client that something has gone wrong".
  - The reason it cannot be anything nicer: "once you've sent a status code and
    started streaming the body, you can't change your mind to sending a
    different status code instead". A mid-body failure is past the point where a
    500 is available.
  - At the protocol level the terminal zero-length chunk is the ONLY signal a
    chunked response is complete rather than truncated. A connection that dies
    before it arrives is a DETECTABLE error; a connection that sends it has
    promised the body was whole. Under `Content-Length`, closing early likewise
    leaves the promised byte count unmet and the client detects it.
  - actix-web's `BodyStream` is the same shape — a streaming body with no
    `Content-Length`, so the terminal chunk carries the same meaning.

So the industry answer is: never finish the body cleanly. Mezze currently
answers `Done`, which SENDS the terminal chunk — the one option Rust
deliberately avoids, because it tells the client the short file is the whole
file. That makes this a silent-corruption bug rather than a cosmetic one: a
caller cannot tell a 40 KB truncation of a 200 KB file from a 40 KB file.

### Acceptance

A `response_file` whose handle fails mid-read does not answer a complete-looking
response: the body is ABORTED rather than terminated, so the client sees a
truncated transfer. Test with a handle closed under it.

This also means the fix needs no new scoped form and no new error channel — the
question asked earlier. The handler cannot report a status (headers are long
gone), so the only correct action is to fail the body, which is a transport-level
abort, same as axum.

### NO log line — it would be an effect in the row

An earlier note here said the server "should also LOG it". Withdrawn: in an
effect-explicit language that is not a free addition. The failure site is a
Mezze lambda whose row is `<FileStreaming>`:

```mezze
step = { s } -> match FileStreaming.read_chunk { handle = h, max_bytes = … } is
  Err { error = _ } -> Done
```

Logging from there performs a logging effect, which rides out on the `chunks`
iterator and surfaces in the row of everything that drains it — every route
that streams a file. That is a signature change dressed up as a nicety, and an
INCIDENTAL effect rather than an honest one. (`HttpServerNatives` has no
host-side logging either, so it would also mean introducing a logging path
where none exists.)

What the row SHOULD gain is the effect that is true: the step can fail, so it
THROWS, and the row says `Exception having 'error = FsError`. That is the
honest widening, and it is already the pattern the two sibling paths use —
BUG 28's own text records that the inbound reader throws and `with_download`
reports from `close`. The throw rides the iterator (`Iter` across a
`@TruffleBoundary` works — `project_iter_effect_boundary_works`) and the host
drain point turns it into the connection abort. `response_file`'s own
`Result Response FsError` is unaffected: it describes the OPEN, which has
already succeeded by the time the body is drained.

Whether the SERVER logs an aborted body is a question for the server layer, on
the host side where it is not a Mezze effect at all — not part of this fix.
(It already does, in `sendChunks`' IOException arm, for the peer-went-away case.
An earlier note here said `HttpServerNatives` had no logging at all; that was a
grep of the wrong directory — the file is under `io/`, not `effects/`.)

### FIXED 2026-10-28 — three pieces, because probing found two more

1. **The guest step THROWS** instead of answering `Done`.
2. **The host drain does not COMPLETE a failed body.** `sendChunks` used
   try-with-resources, so the stream closed on every path — and a clean close is
   the PROMISE that the body is whole: for chunked HTTP/1.1 the terminal
   zero-length chunk is the only signal the client has. It now closes only on
   success, and lets a body failure reach Helidon, which drops the connection.
3. **The CLIENT names a truncated transfer.** Helidon's chunked decoder DOES
   raise on a premature close — `DataReader$InsufficientDataAvailableException` —
   but it extends `RuntimeException` (checked with javap), so it sailed past
   `httpStreamRead`'s `IOException` arm and out of the guest program as a raw
   Java exception. It now returns a named failure through the same `d.failure`
   channel `close` already reports from.

Only (1) was in the plan. (2) and (3) came out of running it over a real socket,
and without either the bug is still there — the body would complete cleanly, or
the truncation would escape as a Java exception instead of an `Err`.

### What the measurement says

`HttpStreamedBodyFailureTest`, three cases over a real socket. With the host
abort disabled, the headline case reports

    a failed body must not answer Ok; got: ok status=200 bytes=200000

— a 200, terminal chunk sent, complete-looking body, for a body that died. That
is BUG 28 exactly. With the fix:

    ERR: … the response body ended early — the connection closed before the
    body was complete

A failure BEFORE anything flushes is a 500 instead, because Helidon can still
choose a status then; what matters is that it is not a 200. A healthy 200 KB
stream still adds up to 200000, so the failure case costs the ordinary one
nothing. Three consecutive runs, no flake.

### Two limits, stated because neither is an oversight

**The throw does not unwind — it SUSPENDS.** `sendChunks` enters the Truffle
context but does not install the handler chain `runHandler` does, so a `perform`
at drain time finds no handler and the cursor is handed a `MezzeSuspend` where a
`Step` was due. The failure is still caught and aborted, and the log now says
that rather than reporting the bare `ClassCastException` that falls out of the
cast. The mechanism is "unhandled effect at drain", not "exception propagated".

**The type is imprecise, and cannot be otherwise today.** `iter::unfold`
attributes a step's effects to the CONSTRUCTION site, so `response_file` declares
`Exception having 'error = FsError` even though the throw happens later, at
drain, on a server thread — measured: a builder annotated `<>` over a throwing
step is REJECTED. So a caller cannot usefully HANDLE it; the handler that
returned the response is long gone by then. The row says the operation can fail,
which is true and worth knowing, and does not promise you can catch it. Past the
headers, recovery is not available to anyone — the same position axum is in.

A `Result`-element body (`Iter (Result Bytes FsError)`, Rust's `TryStream`) would
put the failure in the TYPE at the drain point, where the host could not forget
it. It was rejected deliberately: every chunk on the healthy path would pay a
`Result` allocation and every producer would write
`Yield { val = Ok { val = b }, next = … }`, to express something Mezze has
effects for. Rust needs it because it has no effect system.

### Acceptance — met

A `response_file` whose handle fails mid-read does not answer a
complete-looking response: the body is aborted and the client reports a
truncated transfer by name.

---

## BUG 29 — FIXED: `iter::to_seq` after a map that changes the element type

```mezze
iter::to_seq { it = iter::map { it = iter::range { start = 0, end = n },
                                f = { x } -> "a fixed string" } }
# UnsupportedSpecializationException … LongSeqBuilderAdd_Node … [long[], String]
```

The SOURCE is `Int`, so a long-specialised seq builder is chosen; the ELEMENT
after `map` is `Str`. This is the `source_kind_is_not_element_kind` family —
the source's kind is not evidence about the element's.

### FIXED in 33a6abadd — the pipeline builds for the ELEMENT's kind

"a fused range pipeline builds for the ELEMENT's kind, not the source's".
Regression test `IterMapElementKindTest`.

### Acceptance — met, re-measured 2026-10-28

The acceptance program collects 5 elements instead of throwing
`UnsupportedSpecializationException`, and the Int→Int neighbour still collects 5.

---

## BUG 30 — FIXED: `str::repeat` recurses once per copy

`stdlib/std/str.mz`: `repeat` calls itself `n` times, so a large `n` overflows
the stack long before the result is big enough to be interesting (measured: 2000
copies of a 20-byte block already dies). A test needing a large string has to
build it in the host language instead.

### FIXED in 5a34e1c11 — it uses the native it already had

"repeat uses the native it already had, instead of recursing per copy" —
`__native_string_repeat`, which existed and was not being called. Regression test
`StrRepeatTest`. NOTE: the first attempt added a SECOND registration for a key
that already existed and a later unguarded `HANDLERS.put` won, which made
`n = -5` throw `count is negative`; there is exactly one guarded registration now.

### Acceptance — met, re-measured 2026-10-28

`str::repeat { s = "0123456789", n = 100000 }` returns 1000000 bytes — 1 MB, no
stack overflow.

---

## BUG 31 — CLOSED: the two messages were two different halves of BUG 26

`HttpCatchingAnyTest`'s record case has failed two ways with the SAME program:
`Field not found: into_error_response` (the operation read as a field) and
`Expected String for field 's'` (the Str impl handed a record). It moved
mid-session.

Ruled out: the `catching` fold, and the captured-function fix (both measured —
see BUG 26). The remaining suspect is the set of declarations in `http.mz`,
which grew for streaming, since BUG 26 is about picking among competing impls.
Isolating it means reverting both streaming commits together, which is why it
was not chased.

### Explained 2026-10-27

Both messages were real, and they are the two halves of BUG 26 failing one at a
time:

  - `Field not found: into_error_response` — no dictionary injected at all,
    because the call site took a monomorphized specialization built on the `Int`
    placeholder (Fix 1).
  - `Expected String for field 's'` — a dictionary injected but resolved to
    `impl IntoErrorResponse for Str`, because the bare literal had no identity
    and resolution descended into its FIELD types (Fix 2).

Which one appeared depended on which half was in place. It "moved mid-session"
because the SHARED static `TypeChecker` in `MezzeTestHelper` let an earlier
program in the same JVM warm the route — so test position, not the program,
decided the outcome. Nothing about `http.mz`'s declarations was involved; that
suspect is cleared.

The remaining item is not this bug: a shared static checker means a broken
program can pass by position. Worth its own ticket.

---

## BUG 32 — FIXED: `let x = x` in a do-block crashes, shadowing a top-level `x`

```mezze
let n: Int = 7
let go: {} -> Int = {} -> do
  let n = n       # FrameSlotTypeException: Frame slot kind Object expected,
  n               #   but got Illegal at frame slot index 2
go {}
```

The RHS `n` should be the OUTER binding — the new `n` is not in scope until the
`let` completes — and instead it reads its own slot before anything is stored
there.

Measured: it crashes identically for a plain VALUE, a plain FUNCTION, and a
CONSTRAINED function. A renamed alias (`let chooser = pick`) is fine, which is
what says this is about the name being the same rather than about aliasing.

Found while probing BUG 27; unrelated to it.

### Why it is not simply "resolve the RHS in the outer scope"

A RECURSIVE let needs the opposite: `let f = { n } -> … f { n = n - 1 } …` only
works because `f` IS visible inside its own RHS. The distinction already exists
in the typed AST — `stmt.isRecursive` — so the rule is to bind the name before
the RHS only when the let is recursive, and after otherwise.

### FIXED in 1f4eb4eb9 — the name is bound before the RHS only when recursive

"a non-recursive let's RHS reads the OUTER binding, not its own slot": the name
in flight is captured before `forceAllocLocal`, the new slot is hidden while a
non-recursive RHS compiles, and restored after. Exactly the rule this section
predicted — `stmt.isRecursive` already carried the distinction. Regression test
`LetShadowsOuterBindingTest`, plus `CapturedVsSameNamedLocalTest`.

### Acceptance — met, re-measured 2026-10-28

The acceptance program answers 7.

---

## BUG 33 — FIXED: a variant dropped the type args that complete its identity

```mezze
type Tag 'a = | Tagged { n: Int }, |     # 'a used by NO payload
let s: Tag Str = Tagged { n = 1 }
let t: Tag Int = s                        # ACCEPTED. Should it be?
```

`Tag Str` and `Tag Int` are mutually assignable — across a `let` annotation,
across a function boundary, and out of a return type. Measured, six shapes,
`PhantomTypeArgTest`:

| shape | phantom param? | `Tag Str` -> `Tag Int` |
|---|---|---|
| variant, let annotation | yes | ACCEPTED |
| record alias, let annotation | yes | ACCEPTED |
| variant, through a function param | yes | ACCEPTED |
| variant, out of a return | yes | ACCEPTED |
| variant, param used in payload | no | correctly refused |
| record, param used in field | no | correctly refused |

### Why

`typeArgs` was added for PRINTING and never wired into type identity.
`solving/Unification.kt` mentions it exactly once, and only to carry it:

```kotlin
typeArgs = typeApp.args,   // #194: carry the application's args so the printer can render `Tree Int`
```

Where a param IS used, the payloads carry the distinction and unification catches
a mismatch there — which is why this has never shown. A phantom param is the only
case where `typeArgs` are the sole carrier of the difference.

### The decision, settled by evidence: `newtype` already did it right

The table above was incomplete. Adding the third declaration form changes the
answer:

| form | phantom arg enforced, BEFORE the fix? |
|---|---|
| `newtype UTag 'a = Int` | **YES** — annotation and function boundary |
| `type VTag 'a = \| Tagged { n: Int }, \|` | no |
| `type RTag 'a = { n: Int }` | no |

A newtype reaches unification as a `TypeApplication`, whose `args` ARE compared
(`unifyTypeApplications`). So Mezze already HAD working phantom parameters — and
the stdlib DEPENDS on one:

```mezze
pub newtype IterCursor 'a = __NativeIterCursor      # std/collections/iter.mz
pub let cursor_next: { c: IterCursor 'a } -> Option 'a <...>
```

An opaque native handle tagged by its element type — precisely what Rust needs
`PhantomData` for. Retagging an `IterCursor Int` as an `IterCursor Str` was
already rejected, in all three positions. So the question was never "should a
phantom arg count"; it was "why does the VARIANT form drop it".

### Rust, and the answer that does NOT port

Rust does both halves: an unused parameter is refused outright (E0392,
"parameter `T` is never used", help "consider removing `T`, referring to it in a
field, or using a marker such as `PhantomData`"), and once referenced — even by
a marker — the argument is identity-bearing.

The E0392 half was implemented here (a `T0218_UNUSED_TYPE_PARAM` validator) and
is WRONG for Mezze: it rejected `newtype IterCursor 'a`, which is sound,
intended and load-bearing. `:cli:compileStdlib` caught it immediately as a false
positive on correct code. Mezze has no `PhantomData` to opt back in with, so
refusing the declaration removes the capability instead of fixing it. Backed out
whole — do not re-attempt it.

### The fix

`unifyVariants` now unifies `typeArgs` pairwise before unifying the bodies,
mirroring `unifyTypeApplications`' arg loop, which is the same question for the
same reason. It UNIFIES rather than compares, so `Box 'a` against `Box Str` still
binds `'a` — a comparison alone would break generic variants. Args are consulted
only when BOTH sides carry them; an unapplied or legacy shape has none and
refusing those would cut unrelated unification.

### RECORDS are left erasing, deliberately

A record alias NAMES A SHAPE and Mezze compares records structurally, so
`type RTag 'a = { n: Int }` really does make both instantiations `{ n: Int }`.
There is no nominal wall to enforce, and erasure there is the structural rule
working. A variant is nominal — `unifyVariants` is built out of identity vetoes
and alias walls — which is why dropping ITS args was the inconsistency. Tagged
data over one shape is what `newtype` is for, as `IterCursor` shows.
`PhantomTypeArgTest` pins the record case so that changing it is deliberate.

Doing it for records would also mean adding a `typeArgs` field to `RecordType`,
which has none — a much larger change than this one, and unmotivated given the
structural rule.

### Acceptance — met

`PhantomTypeArgTest`, ten cases. Removing the fix fails exactly the three
variant ones and nothing else; the newtype, `IterCursor`, record and used-param
cases hold either way, which is what says they are the floor rather than the
regression test.

### The mono half, measured and HELD

`MonoDriver.typeParamAppearsIn` and `MonoTypeOps.unify` also skip `typeArgs`, so
a phantom param reads as a PHANTOM TYPE PARAM and `deriveTypeArgs` fills it with
the stable `Int` placeholder — the exact machinery behind BUG 26. What that would
do if it were reachable in an observable way:

  - an `Int` impl EXISTS for the ability -> it silently resolves to `impl C for
    Int`. If that op ignores its receiver, a WRONG ANSWER with no crash; worse
    than BUG 26, which at least died loudly.
  - no `Int` impl -> evidence dropped, specialization emitted anyway, op left as
    a field read -> `Field not found`, i.e. BUG 26 exactly.
  - and because `Int` is chosen SPECIFICALLY to be stable for spec-hashing,
    `Tag Str` and `Tag Bool` hash to the SAME specialization: two instantiations
    sharing one body.

Reachability, measured with a deduped sweep probe on that arm:

  - ZERO hits compiling the whole stdlib, zero across `:typechecker:test`
    (4697 tests), zero across `:interpreter:test`. Every polymorphic variant in
    the stdlib uses its param in at least one payload.
  - The arm IS reached by user code: `SWEEP194 'a in Declared(Tag)
    typeArgs=['a] ctors=[Tagged]`.
  - But no program making its CONSEQUENCE observable gets past the checker. It
    needs the body to use the `C 'a` dictionary while `'a` appears only in
    `typeArgs`, which needs either a receiverless op (`'Default.make' takes no
    receiver, so the type it produces is …`) or an op whose receiver is `Tag 'a`
    while the impl target is `'a` (`Tag Str does not implement 'Unwrap'`). Both
    are separate unimplemented things.

Aligning both walkers with `MezzeType.anyChild` (which walks `typeArgs`, #194) was
written and measured BEFORE the solver fix: `:typechecker:test` stayed green and
every shape was UNCHANGED, because the erasure was in the solver and mono was
merely agreeing with it.

Now that the solver enforces a variant's args, that patch is the consistent
follow-up rather than a speculative one — mono would otherwise still fill such a
param with `Int` where the solver now refuses the mismatch. It remains unlanded
for the same reason as before: no test fails without it, because reaching its
consequence needs a receiverless op or an impl target that is not the receiver,
both separate unimplemented things. Patch kept at
`mono-typeargs.patch` in the session scratchpad.

Do not re-derive any of the above; it is all measured.

---

## BUG 34 — FIXED 2026-10-30: an inferred row printed `<..., *>`, a form the parser rejected

```mezze
pub let run_async = {} -> perform Console, SystemTime, LoomAsync in do
  let p = Async.spawn { f = {} -> 6 * 7 }
  let answer = result::get_or { result = await { p = p }, def = 0 - 1 }
  let fast = Async.spawn { f = {} -> 1 }
  let slow = Async.spawn { f = {} -> do sleep { ms = 100 }; 2 }
  match race { ps = [fast, slow] } is …
```

`mez check` reports its type as `{} -> {} <..., *>`. That spelling is a PARSE
ERROR, in both orders:

| asked | answer |
|---|---|
| inferred and printed | `{} -> {} <..., *>` |
| annotation `<..., *>` | refused — `Parse error: Expected '=' but got '<'` |
| annotation `<*, ...>` | refused — same |
| annotation `<*>` | **ACCEPTED** |

So the type the compiler shows cannot be written back, and the one that works is
narrower than the one it printed.

### Cause: a vacuous row variable, faithfully printed

The inferred row is

    effects=[]  instances=[]  rowVar=RowVar(userOpen_row923)  performed=true

An open tail carrying NO effects, on a body that handles everything. `<*>` is
accepted, so the tail is unnecessary. It leaks out of the async signatures' own
open tails — `park: { predicate: {} -> Bool <...> } -> {} <Async, ...>` and
`race: … -> Result 'a AsyncError <Async, ...>` — and is never closed, even though
every effect reaching the top is discharged by the `perform`.

The printer then renders the leftover variable as `...` beside the `*`, which is
how an unwritable type reaches the user.

RULED OUT: the promises are not the source. `spawn`, `await`, `sleep` and
`cancel` all carry CLOSED rows (`<Async>`, `<Time>`). A `...` in a callee's row
does NOT force one on the caller — it is a row VARIABLE that resolves at the call
site, which is why `<*>` is accepted here at all.

Also measured: `race`'s own `<Async, ...>` is MEANINGLESS — it takes promises,
not callbacks, so there is no caller-supplied function whose effects a tail could
carry. It compiles as plain `<Async>` with no effect on callers. Not changed on
its own: there are 42 `<Async, ...>` signatures in `async.mz` and tightening one
arbitrarily is not a fix. Whether the leak survives tightening them is the first
thing to measure.

### The chain, traced 2026-10-29

1. `TypeAnnotationConverter`: a written `...` mints a PRESERVED row variable —

       val rowVar = if (parsedRow.isPolymorphic) sharedRowVar.getOrCreate() else null

   and the shared var is a `RowVar.userOpen()`, which is the kind the closing
   policy keeps on purpose. The stdlib's own tails are the source:
   `park: { predicate: {} -> Bool <...> } -> {} <Async, ...>`.
2. Call sites propagate it into the caller's inferred row.
3. `Substitution.closeGeneratedRowVars` closes AUTO-GENERATED vars
   (`RowVar.fresh()`) and keeps `userOpen()` ones. Its own comment says effects
   are out of scope: "effects do NOT participate here — their rows ride on
   `type.effects` and are closed by their own set-row machinery, not
   drop-and-close."
4. Nothing else closes it here. The variable survives generalization with
   `effects=[]`, on a body whose `perform` handles everything and where no caller
   can instantiate it — `run_async` takes no arguments and no callbacks.
5. The printer renders the surviving variable as `...` beside the `*`.
6. The PARSER cannot read that back, because leading `...` and leading `*` are
   each special-cased as the SOLE content of a row:

       if (firstToken == ELLIPSIS) { if (next == GT) … else BAIL }
       else if (firstToken == STAR) { if (next == GT) … else BAIL }
       else { /* general loop: NAME first, then handles ellipsis AND star */ }

   `<Tick, ...>` works because a name sends it to the general loop. `<..., *>`
   has no name, so no path handles it. That is a structural artifact, NOT a
   semantic rule — nothing says the two markers may not co-occur.

### Two fixes, independent

  1. The PARSER should accept `...` and `*` together with no named effect. The
     combination has a reading — "handles what it performs, and the row is still
     open" — and the general loop already supports it when a name is present.
     Cheapest, and it restores round-trip on its own. USER DECISION: this form
     should be allowed.
  2. INFERENCE should not keep a row variable that carries no effects and that no
     caller can instantiate. That is the cause of the `...` being there at all,
     and fixing it makes the printed type `<*>` — which is what a reader expects
     and what the annotation already accepts.

A round-trip property test — print every inferred type, parse it back — is what
would have caught this years ago, and is worth having whichever fix lands first.

### FIX 1 LANDED 2026-10-29 — the parser

`<..., *>` parses, and so does `<Tick, ..., *>`; the general loop used to `break`
after the first marker. The ORDER is fixed — names, then `...`, then `*` — which
is the order the printer already emits, so a row has one spelling and it is the
one you are shown. The wrong order gets P0137 naming it ("The `*` marker comes
last in an effect row, after the names and after `...`. Write `<..., *>`.")
instead of the old `Expected '=' but got '<'`, which was the parser backtracking
and failing somewhere else entirely. `EffectRowMarkerOrderTest`.

So the printed type is WRITABLE now. It is still not PRECISE — that is fix 2.

### FIX 2 — FIRST ATTEMPT, REVERTED. Do not repeat this shape

Closing the vacuous variable at `Substitution.closeGeneratedRowVars`, guarded on
the variable occurring nowhere else in the signature. It broke
`:cli:compileStdlib` immediately:

    ImportError(modulePath=std::effects::sample, …
      reason=Field `xs` expects ['a] but got [Int] in call to `map`)

WHY IT CANNOT WORK THERE: the converter mints ONE SHARED row variable per
signature —

    val rowVar = if (parsedRow.isPolymorphic) sharedRowVar.getOrCreate() else null

— and `closeGeneratedRowVars` runs at many finalization boundaries, often on a
FRAGMENT of a signature rather than a whole one. So "this variable appears
nowhere else in this type" does NOT mean "nothing can instantiate it": it can be
live in a sibling row that shares the same variable. Closing it locally changed
generalization in `sample.mz` and made a generic element type concrete.

A correct fix has to know the variable is dead GLOBALLY — a generalize-and-prune
step over the finished module, not a local rewrite at the display seam. The same
objection applies to doing it in the PRINTER: the printer sees one signature, and
one signature is not enough to know a shared variable is dead.

DO NOT fix by suppressing `...` at print time alone: that would HIDE a genuinely
open row wherever one is legitimate. The printer is the only honest component in
this chain.

### FIX 2 LANDED 2026-10-30 — `pruneVacuousResultRow`

Same idea, asked at a place where the question is answerable:
`rawSolvedBindings.mapValues` in `ConstraintGenerator`, where a BINDING's
finished type is formed. A row variable is dropped when it is the outermost
row's, carries no effects or instances, is not in `closeOpenRowVars`, and
`countEffectRowVar(type, v) == 1` over the WHOLE type.

The two narrowings are the fix; the drop is one line. Both are break-verified by
`PruneVacuousRowNarrowingTest`, a class with NO fixture:

  - narrowing 1, OCCURS EXACTLY ONCE. Counting over the complete type is the
    global question the first attempt asked of a fragment. Remove it and
    `std::effects::sample` fails to compile with `expected { n: Nat, call: {} ->
    'a <Sample, ...> } -> 'a but got { n: 'c, call: {} -> ['b] } -> 'd`.
  - narrowing 2, THE OUTERMOST ROW ONLY. A nested arrow's row has call-site
    meaning; pruning it makes `{ f: {} -> Int <...> } -> Int` stop accepting an
    effectful callback — stricter, not tidier.

WHY THE NARROWING TESTS ARE THEIR OWN CLASS, no `@BeforeEach`: anything that
builds a `TypeChecker` reaches `PrecompiledStdlib` whether or not the prelude is
enabled, so when a narrowing is removed the stdlib stops precompiling and EVERY
test in such a class dies with `NoClassDefFoundError: PrecompiledStdlib` before
a single assertion runs — measured, 11 of 11, none of them the actual claim. A
suite that reports everything broken does not say WHAT broke. The narrowing
tests call the pure function on hand-built types so the one that fails names
itself.

`VacuousResultRowTest` keeps the whole-program half, including the round-trip
the bug is really about: whatever is inferred must be writable back as an
annotation.

MEASURED END TO END on the program at the top of this entry, `mez check
src/app.mz` against the dev runtime, by swapping the prune for an identity
function and rebuilding:

| | printed type |
|---|---|
| before | `pub run_async : {} -> {} <..., *>` |
| after  | `pub run_async : {} -> {} <*>` |

`<*>` is the spelling the table above records as ACCEPTED, and it is also what
the entry-point contract asks for verbatim — `App must define a 'main' function
with type {} -> {} <*>`. So a fully handled top-level function now prints the
type the compiler itself demands of it.

ONE THING THE TESTS DELIBERATELY DO NOT ASSERT: that `...` appears in the
printed type of `{ f: {} -> Int <...> } -> Int <...>`. It does not, with or
without this fix — measured with the prune disabled. A row that resolved to
empty is correctly OMITTED by the printer, so a test looking for `...` there
would pass for the wrong reason and miss the pruning bug it was written to
catch. Those two guards assert BEHAVIOUR instead: the parameter still accepts an
effectful callback.

### Acceptance

`mez check` on the program above reports a type that parses back unchanged.
A round-trip property test covers inferred types generally.

---

## BUG 35 — FIXED: a `perform` never checked the performer's `having` binding against the body's

Found 2026-11-13 probing associated types on effects. **Soundness hole: reaches a
raw JVM exception.** Pinned by `PerformHandlerBindingSpecTest`, whose BREAK tests
assert the broken behaviour — a red test there means someone fixed it.

```mezze
effect Store having 'val where { get: {} -> 'val <Store> }
impl Store for IntStore having 'val = Int where { get = {} -> 1 }
impl Store for StrStore having 'val = Str where { get = {} -> "A STRING" }

pub let as_int: {} -> Int <Store> = {} -> Store.get {}
pub let bad: {} -> Int <*> = {} -> perform StrStore in as_int {}
```

MEASURED, `mez check` then `mez dev` against the dev runtime:

```
Check passed
bad (declared Int) = A STRING
java.lang.RuntimeException: Cannot multiply String and Long
```

`as_int` prints as `pub as_int : {} -> Int <Store having 'val = Int>` — the body
DOES pin the binding — and `StrStore` binds `'val = Str`. Nothing compares them.

**Cause, located.** `PerformValidator.validatePerformExpression` builds its check
from `collectThrownErrorTypes(expr.body, …)`: types flowing INTO an op, the
`Exception`/`'error` case. There is nothing for the RETURN direction, so
`get: {} -> 'val` is never compared against the performer's binding at all. The
parameter direction works and is kept as a test beside the hole — a thrown
`ValidationError` under `perform StringHandler` is V0501 today.

**Why the single-impl cases looked healthy.** With ONE impl in scope, inference
takes its binding, so the clash surfaces at the body's own annotation as a
T0201/T0210 naming `<Store having 'val = …>`. Two impls leave nothing to infer
from, and the perform site was the only check left. Every confirmatory probe I
wrote had one impl.

**FIXED, and NOT where this entry first said.** `PerformValidator` is the wrong
place to extend: it works on the PARSED AST, so there is no syntactic route to
what an op returns, and building one would mean re-deriving types by hand.

The fix is in `ExprPerformConstraints`. By the time a perform's constraints are
generated both sides are solved and in hand — `exprResult.effectInstances`
carries the body's `<Store having 'val = Int>`, `performerInfo.associatedTypes`
carries the performer's binding — and the suspension path twenty lines below
already builds a substitution from exactly that pair. It just never asked
whether they agree. Asking is one `Constraint.Equality`, so the solver's
unification decides rather than a hand-written comparison. It now reads:

```
error[T0201]: Handler type mismatch: performer 'StrStore' binds `having 'val` to Str,
              but the body it handles requires Int.
Use a performer that binds `'val` to Int, or change the body to work at Str.
```

**ONLY A CONCRETE BINDING IS CHECKED** — see the stdlib table below; a variable
binding must stay free to take the body's type. It is also the safe half:
`performerInfo` comes from the typing context, so a variable in it may be SHARED
between perform sites and pinning one could constrain another.

Two things that had to be noticed rather than assumed:

- `baseType` switches on `continuationConstraints.isNotEmpty()`, so adding a
  CHECK to that list would change the perform's RESULT TYPE as a side effect.
  The binding constraints live in their own list.
- the new check SUBSUMES `PerformValidator`'s parameter-direction V0501 and
  fires first, which would have downgraded a message naming the handler, the
  effect and both types into a bare `Type mismatch: expected X, but got Y`.
  The `HANDLER_BINDING_CONTEXT` branch in `ErrorMessageBuilder` restores all
  three, and `ExceptionTypeInferenceTest` then passed UNCHANGED.

**V0501's path in `PerformValidator` is NOT dead** — this entry said it "may now
be unreachable" and that was wrong. A reachability probe over the whole
typechecker suite (temporary `error(...)` in place of the `errors.add`) hit it
twice, both the VARIANT SUBSET case:

    handler=PartialHandler effect=Exception
      expected=VariantType([BadRequest, NotFound])
      actual=VariantType([Unauthorized, BadRequest, NotFound])

An equality constraint cannot catch that: unification JOINS variant rows rather
than demanding equality, so a handler covering fewer constructors than the body
throws unifies happily. `areAssociatedTypesCompatible` asks the subset question
unification will not. The two checks are COMPLEMENTARY — concrete disagreement
here, variant coverage there — and `ExceptionTypeInferenceTest`'s "test partial
handler missing variants fails" / "test handler with subset of variants fails"
are what depend on it.

**Two accepting cases the fix must not break**, both in the spec test: the
matching performer (`perform IntStore in as_int`), and two bodies at two
bindings each with its own performer. The second is the whole point of an
associated type, so the fix cannot be "one binding per effect".

SURVEY THE STDLIB FOR THE SHAPE BEFORE ADDING THE RULE. Three checks written
during this same session were reverted for firing on legitimate stdlib code
(V0504-on-bodies, `removeEffectsFromType`-as-identity, the bare-`<...>` check in
`validateEffectsNotOverpromised`). The shapes a fix has to keep accepting, all
of them in `std/effects/` today — surveyed, not guessed:

| performer | binding |
|---|---|
| `ExceptionToResult`, `ExceptionToOption`, `AbortException`, `IgnoreException`, `CrashException` | `having 'error = 'e` |
| `EarlyReturn` (`early_return.mz:8`) | `having 'result = 'r` |
| `UseFallback`, `FirstErr`, `FirstNone` (`condition.mz`) | `having 'ctx = 'c` |
| `WithReader { val: 'a }` (`reader.mz:34`) | `having 'a = 'a`, on a performer that also takes a PARAM |

Every one of them binds to a VARIABLE, not a concrete type. A comparison that
demands syntactic equality refuses all of them; it has to unify, which is why
`areAssociatedTypesCompatible` is the right tool rather than a new predicate.

---

## BUG 36 — FIXED at the import: two DIFFERENT same-named declarations may not be co-imported

Found 2026-11-13 finishing the effect-system soundness sweep. **Soundness hole:
a performer is type-checked against an operation it does not implement.** Pinned
by `EffectNameMergeSpecTest`, whose BREAK test asserts the broken behaviour.

Effects have no visibility modifier, and the parser states why:

> `'pub' is not allowed on effect declarations. Effects are always public
> because they must be usable in type signatures across modules.`

So nothing scopes an effect to its module, and identity is keyed by name
([[project_ability_identity_is_name_keyed]]). Two modules may each declare
`effect Tick`, and they merge.

```mezze
# fx.mz
effect Tick where { tick: {} -> Int <Tick> }
impl Tick for Ticker where { tick = {} -> 111 }

# fx2.mz   — same name, one op MORE
effect Tick where { tick: {} -> Int <Tick>, tock: {} -> Int <Tick> }
impl Tick for Tocker where { tick = {} -> 1, tock = {} -> 222 }

# app.mz
use fx::{ Tick, Ticker }
use fx2::{ Tick, Tocker }
pub let run: {} -> Int <*> = {} -> perform Ticker in Tick.tock {}
```

MEASURED — `mez check` then the dev runtime:

```
check passes
error[I0004]: Path D dispatch: handler for f79402fc….tock field is not a
              MezzeFunction (got null)
```

**Cause.** V0404 — "Implementation 'Ticker' for effect 'Tick' is missing
required operation: tock" — is checked **per module, against that module's own
declaration**. When `fx` is checked, its `Tick` has only `tick`, so `Ticker` is
complete and the check passes. The operation `fx2` contributes is never compared
against `fx`'s performers.

Not a missing rule — **a rule that runs where it cannot see the problem**, which
is the shape of every hole this sweep has found.

**The mirror proves the check is good.** One module declaring both ops with an
impl that omits `tock` IS refused, V0404, naming the operation and offering the
line to add. The merge is the only thing standing between that message and this
crash.

**What bounds it.** Both modules must be in the import graph: without
`use fx`, `Ticker` is V0702 "Unknown performer". So an unrelated dependency
declaring a same-named effect cannot reach this on its own.

**What is NOT broken, and what a fix must not break:**
- A disagreeing op **signature** is caught — `tick: {} -> Int` against
  `tick: {} -> Str` is a T0210 at the use site. Only the op SET is unchecked.
- Two same-named effects that AGREE dispatch correctly to their own performers,
  measured at runtime as `Ticker=111`, `Tocker=222`. One name-keyed effect with
  two performers is what the design says, so refusing the merge outright would
  take this with it.

**Fix.** Run V0404 against the MERGED operation set, which means after imports
are resolved rather than during the declaring module's own check. The
alternative — refusing two same-named effect declarations outright — is a
bigger language change and would break the agreeing case above.

**ABILITIES DO NOT HAVE THIS HOLE, and why is the fix lead.** Measured
2026-11-13 with the identical shape — two modules each declaring `ability Show`,
fx2's with an extra `tag`, then calling `t.tag {}` on fx's `T`:

| probe | abilities | effects |
|---|---|---|
| one module, impl omits a method/op | V0404 | V0404 |
| **same omission split across two modules** | **V0402** | **accepted** |
| same name, different signature | T0210/V0402 | T0210 |
| extra method/op via the merge | V0405 | — |
| two agreeing same-named declarations | accepted, both dispatch | accepted |

An ability METHOD CALL resolves through a constraint at the USE SITE, so the
merge cannot hide anything: `t.tag {}` just asks "does `T` implement `Show`?"
and the answer is no — V0402, naming the impl to write. An effect OP resolves
through the performer's handler record, and nothing asks the equivalent question
per op; `perform Ticker in Tick.tock {}` only checks that `Ticker` handles
`Tick`, never that it handles `tock`.

So the fix need not be "re-run V0404 later". The narrower and better-precedented
move is to ask the ability question at the op call site: does THIS performer
provide THIS operation. That is a local check at a site that already resolves
the performer, it reports like V0402 (naming what to add), and it needs no
phase reordering.

### FIXED 2026-11-13 — and not by either route this entry proposed

Both proposals here were downstream: re-run V0404 against the merged operation
set, or ask at the op call site whether THIS performer provides THIS operation.
The rule adopted instead refuses the arrangement ONE STEP EARLIER, so the merge
never forms:

> Two modules may each declare an effect (or ability) of the same name.
> Importing BOTH into one scope is an error.

`ImportResolver.resolveImports` merges one `ModuleImportContext` per `use`
statement, and `merge` is a plain map union — the second import silently
overwrote the first. The check runs just before that union, while both sides are
still separate, and reports M0805 naming both DECLARING FILES (not the import
paths: with a re-export those differ, and the file is what the author has to
change).

**Keyed on CONTENT HASH, not name**, which is what makes it safe and is a
refinement of the rule as stated:
- a `pub use` re-export carries ONE declaration through several paths — still
  legal, and the stdlib's 79 modules depend on it (surveyed: no stdlib module
  imports one name from two paths, and `compileStdlib` is green);
- two STRUCTURALLY IDENTICAL same-named declarations are one declaration, so
  co-importing them is still legal and both performers still dispatch — the
  agreeing case measured at 111 and 222 is preserved;
- only two genuinely different declarations collide.

Three existing tests moved from T0210 / V0402 / accepted to M0805: same
verdicts, earlier, with a better message. `EffectNameMergeSpecTest` and
`AbilityCrossModuleMergeSpecTest` hold them.

The ability/effect asymmetry recorded below is still true and still the reason
abilities were never exposed to this — it is simply no longer the fix.

### Sub-finding: duplicate effect impls across modules are accepted, load order wins

```mezze
# fx.mz    impl Tick for Ticker where { tick = {} -> 111 }
# fx2.mz   use fx::{ Tick }
#          impl Tick for Ticker where { tick = {} -> 222 }
```

Accepted with both modules loaded; measured, fx's won (111). Abilities are
protected here — a duplicate is V0407, and implementing an imported ability for
an imported type is V0406 "Orphan impl". Effects have neither. Whether effects
should adopt the orphan rule is a design question, not just a missing check:
`impl Tick for MyTicker` on an imported effect is legitimate and common, so only
the DUPLICATE (same effect, same performer name) is clearly wrong.

---

## BUG 37 — FIXED: a performer's op signature was barely checked against the effect's declaration

Found 2026-11-13 mapping what an impl is allowed to change. **Soundness hole:
a declared `Int` comes back as a function.** Pinned by
`ImplSignatureRulesSpecTest`, whose BREAK test asserts the current behaviour.

```mezze
effect E where { op: { a: Int, b: Int } -> Int <E> }

## declared `{ a, b }`, destructured as `{ y, x }`
impl E for H where { op = { y, x } -> x }

pub let run: {} -> Int <*> = {} -> perform H in E.op { a = 10, b = 20 }
```

MEASURED — `mez check` then the dev runtime, with `let doubled = v * 2`:

```
pub run : {} -> Int <*>
Check passed
error[I0004]: cannot multiply a function and an Int
```

The one-parameter form is the same hole with a different wrong value: `op: { n:
Int } -> Int` implemented as `op = { m } -> m`, called `E.op { n = 7 }`, returns
the whole argument record `{ n = 7 }`. Renaming one of two is equally accepted.
Controls with the declared names return 10 and 7.

**Cause direction.** A performer's op body is checked for its param TYPE
(T0201/V0901 when `{ n: Int }` becomes `{ n: Str }`) and its return type
(T0201), but nothing compares the destructured FIELD NAMES against the
operation's declaration. The lambda then binds a name the argument record does
not have, and what the body returns is whatever that binding picked up — the
record itself, or the function, depending on arity.

**The ability side IS checked**, which is what makes this a gap rather than a
design choice. The identical rename on an ability impl is T0201:

```
Wrong parameter type for 'f' in impl Op: expected {it: T, n: Int}, ...
```

So the fix has a model already in the tree: compare the op implementation's
parameter record against the declaration the way `ImplValidator` does for an
ability method, instead of checking only the types.

**What must keep working** — all pinned in the same spec test:
- a performer with the DECLARED names (measured: 10)
- a performer that ADDS effects its op never declared; that is deliberate, and
  the perform site answers for them (T0210 when unhandled)
- an op returning a narrower variant than declared

### Why this was not found earlier

Every previous effect probe wrote the performer with the declared names,
because that is what one writes when not attacking it. The rule was never
stated anywhere, so nothing suggested testing it. It surfaced only from asking
the flat question — *what, exactly, is an impl allowed to change?* — and
walking the dimensions: param type, param name, arity, return, effects,
constraints. Three of those six had never been asked for a performer.

The full matrix now lives in `ImplSignatureRulesSpecTest`'s header.

### It is wider than the parameter name, and there is ONE cause

Walking the variance cells found two more, both reaching the same runtime
message:

| what the performer does | accepted? | runtime |
|---|---|---|
| renames a param | yes | `cannot multiply a function and an Int` |
| **narrows a param type** (`\| A, B, C \|` -> `\| A, B \|`) | yes | `Non-exhaustive match: no variant tag matched — typechecker exhaustiveness guarantee violated` |
| **widens the return** (`\| A, B \|` -> `\| A, B, C \|`) | yes | the same exhaustiveness violation, in the CALLER's match |
| widens a param | yes | correct — contravariance, the SOUND direction |
| changes a param to an unrelated type | no, T0201/V0901 | — |
| changes the return to an unrelated type | no, T0201 | — |

**THE CAUSE.** A performer's op signature is checked by UNIFICATION, and
variant rows unify by MERGING rather than by requiring equality. An unrelated
type (`Int` against `Str`) fails to unify and is caught; a narrower param or a
wider return unifies happily and nothing complains.

That is the same root cause that makes
`PerformValidator.areAssociatedTypesCompatible` load-bearing — measured
separately the same day: it is the one place in the effect path that asks the
variant SUBSET question unification will not, and it asks it only about
`having` types. An op's parameter and return types have no equivalent.

**ABILITIES SURVIVE ALL OF IT, by two different mechanisms**, which is why this
is a gap and not a design position:
- an ability impl's method TYPE is compared by `ImplValidator`, not left to
  unification — so the rename is T0201 and the wider return is T0201;
- an ability impl's BODY is exhaustiveness-checked against the DECLARED type —
  so a narrowed param is V0601 "Missing case: C" before variance matters.

**Fix shape.** Compare a performer's op signature against the declaration the
way `ImplValidator` does for an ability method, and keep the contravariant
direction open — the last test in the spec file pins a performer accepting MORE
than the op promises, which must stay legal. Alternatively, exhaustiveness-check
an op body against the declared param type, which would catch the narrowing half
with machinery that already exists.

**WHAT LANDED** (both halves, since the three shapes needed both):

- `ImplValidator` now compares the DESTRUCTURED PARAM NAMES against the
  declaration and names both sides — what is unbound and what is unexpected.
  The cause was `expectedParamType.fields[name] ?: VarType(fresh())`: a name the
  declaration lacks got a fresh variable, which means "any type is fine", not
  "unknown" — the same mistake as [[project_fresh_var_means_anything_not_unknown]].
- `closedVariantSetsDisagree` / `rejectVariantSetMismatch` compare constructor
  SETS, and only for CLOSED rows, which is the subset question unification will
  not ask. Open rows are left alone, so the contravariant direction stays legal.
- `TypeValidator` now walks a performer's op BODIES for pattern coverage,
  mirroring the `ParsedImplAbilityDecl` branch directly above it — the branch
  whose own comment records the symptom it was written for ("a missing one
  reached the interpreter as `no variant tag matched`"). The performer branch
  beside it had never been given the same walk, which is why the UNANNOTATED
  narrowing escaped the type-level check as well.

Each of the six dimensions now has a test in `ImplSignatureRulesSpecTest`, and
its header carries the table.

## BUG 38 — FIXED: class-param dispatch disambiguated on a parameter NAME

Found 2026-11-14 probing class-param abilities — `ability C 'r for 'l`, which
has a parameter BEFORE `for` (the co-operand) as well as the receiver after it.
**Soundness hole: a function typed `{} -> Str` returned an Int.** Pinned by
`ClassParamDispatchRuntimeTest`; `ClassParamDispatchSpecTest` pins the type
side, which was correct throughout.

```mezze
ability Combine 'r for 'l having 'out where {
  combine: { it: 'l, other: 'r } -> out
}
type A = { a: Int }
type B = { b: Int }

## Same receiver A; only the class param differs. Legal — V0407 fires on the
## full tuple, not the receiver alone.
impl Combine B for A having 'out = Int where {
  combine: { it: A, other: B } -> Int = { it, other } -> 111
}
impl Combine A for A having 'out = Str where {
  combine: { it: A, other: A } -> Str = { it, other } -> "222"
}

pub let with_b: {} -> Int = {} -> do
  let x: A = { a = 1 }
  let y: B = { b = 2 }
  x.combine { other = y }

pub let with_a: {} -> Str = {} -> do
  let x: A = { a = 1 }
  let z: A = { a = 3 }
  x.combine { other = z }
```

Measured with BOTH called:

```
A+B expect 111 -> 111
error[I0004]: class java.lang.Long cannot be cast to class java.lang.String
```

`with_a` ran `Combine B for A`'s body and returned its 111. Calling `with_b`
alone works, so it takes both impls being reachable.

### THE CAUSE: a hardcoded field name

`TypedASTCompiler.tryResolveAbilityOp` matches the receiver against the
receiver POSITION of each impl's class-arg tuple. When several impls share a
receiver it then disambiguated on the co-operand — by looking for an argument
field named literally `r`:

```kotlin
val coOperandType = argRecord.entries
    .filterIsInstance<TypedRecordEntry.Field>()
    .firstOrNull { it.name == Keywords.R }      // <-- the name
```

Every numeric ability in the stdlib spells its co-operand `r`
(`add: { it: 'l, r: 'r } -> out`), so `datetime`'s `NumSub Duration for Instant`
vs `NumSub Instant for Instant` — the pair
[[project_classparam_runtime_dispatch_tuple]] records as FIXED — kept working
and nothing noticed. An ability that names its co-operand anything else fell
through to `receiverMatches.firstOrNull()`, i.e. whichever impl the index
registered first.

**THIS IS THE PATTERN THE REPO'S OWN INVARIANT FORBIDS**
([[project_no_name_based_dispatch]], and that same tuple note: *never key
hot-path dispatch on `Loc` or on string names*). The earlier fix replaced a
receiver-keyed index with the full class-arg tuple and was right about the
index; the tie-break it added underneath reintroduced a name.

### THE FIX: ask which impl's OPERATION accepts the arguments

An impl's op parameters are the ability's parameters substituted with that
impl's class args — `ImplValidator` enforces it. So the signature already
says what the co-operand is called and what type it must have, and dispatch
can ask the question directly:

```kotlin
op.params.all { param ->
    val supplied = suppliedTypes[param.name] ?: return@all true
    typeMatchesTarget(supplied, param.type)
}
```

A unique accepting impl wins. Only resolved, concrete argument types take
part: a `VarType` matches every target, so including one would make every
impl agree. A param an impl declares polymorphically is itself a `VarType`,
so a blanket impl stays a candidate and the ambiguity falls through rather
than resolving to a coin flip.

The class-arg tuple comparison is kept as a SECOND attempt, for impls whose
params are unannotated or generic while their tuple is concrete — which is
exactly `datetime`'s shape (`sub = { it, r } -> …`, no annotations). Both
paths are now covered by tests: the user-ability case by the signature match,
the five `datetime` impls by the tuple fallback.

### What made it findable

Nothing in the suite could see it. The type side is entirely correct —
`with_b : {} -> Int`, `with_a : {} -> Str`, and asking for the wrong result
type is a clean T0201 naming the associated type. Only a VALUE distinguishes
the impls, so it took running the program with both functions reachable. The
same note that records the earlier fix also records WHY it was never exercised:
`tryInlineOp` folds Int/Float arithmetic before dispatch, so the stdlib's own
numeric impls never reach this code.

## BUG 39 — FIXED: a class param in the RETURN was unreachable, and `Into` was broken for every target but one

Found 2026-11-14, immediately after BUG 38 and in the same family: probing
whether that fix covered a class param the ARGUMENTS cannot reach. It did not.
**Soundness hole: a function typed `-> Float` returned a `Str`.** Pinned by
`ClassParamDispatchRuntimeTest`; `ClassParamDispatchSpecTest` pins the type
side, which is correct.

```mezze
## stdlib, std/abilities/convert.mz
ability Into 'b for 'a where { into: { it: 'a } -> 'b }
```

The class param is the RETURN, so the argument record is `{}`. Nothing supplied
distinguishes `Into Str for Int` from `Into Float for Int`, and the stdlib ships
three impls for `Int` (Str, Float, Frac), three for `Nat`, two each for `Char`
and `Frac`.

```
let s: Str   = (5).into {}   ->  "5"
let f: Float = (5).into {}   ->  error[I0004]: class java.lang.String cannot be cast to class java.lang.Double
let q: Frac  = (5).into {}   ->  error[I0004]: class java.lang.String cannot be cast to class MezzeRecord
```

**ONE impl in the program was enough.** Unlike BUG 38, this needed no second
call and no second impl at the call site: `Into Str for Int` is registered
first, so every `Int` receiver got it and every target but that one was
unreachable. A documented stdlib conversion ability was broken for two thirds of
its own instances.

### The cause is the same sentence read the other way

BUG 38's fix asks which candidate's OPERATION accepts the arguments supplied.
With `{}` there is nothing to ask about, the class-arg tuple is not in the
arguments either, and dispatch fell through to `receiverMatches.firstOrNull()`.

The typed AST does carry the ability per call site
(`TypedFieldAccess.dispatchedAbility`) and its comment states the assumption
this breaks:

> with the receiver's type it names the impl (one per ability and type)

One ability plus one receiver type is TWO impls as soon as the class param
differs, so the evidence the node carries cannot name the impl. The resolution
the typechecker did perform — `as_str` really is typed `Str` — lives in the
solver, not on the node.

### The fix: the type the call PRODUCES

`AbilityOp` now carries the impl operation's return type, and when the receiver
leaves several candidates, dispatch asks which one returns what this call
produces. `expr.type` at the call site is exactly that, and it is the same
content question as the signature match, asked about the other end of the arrow.
A `VarType` expectation says nothing and does not take part.

Verified both directions: all three `Into` targets for `Int` arrive (`"5"`,
`5.0`, `5//1`) in either order, a user ability with the class param in the
return selects correctly, and BUG 38's argument-position case plus `datetime`'s
five impls still hold.

### What the type side already guarantees, and one thing it does not

- a target with no impl is V0402, naming the whole tuple: "Bool, Int does not
  implement 'Into'";
- an unpinned target whose obligation escapes to a signature that cannot hold it
  is T0215: "'Make' is needed at a type `main` does not mention: the body
  chooses" — the compiler is never asked to guess there.

**But that refusal is narrower than I predicted.** Inside an ANNOTATED decl
whose own result does not involve the target, an unpinned call is ACCEPTED:

```mezze
pub let unpinned: {} -> Int = {} -> do
  let s: Src = { n = 1 }
  let v = s.make {}     ## target undetermined — accepted
  7
```

It runs and returns 7, so the arbitrary choice is harmless *here* only because
the value is discarded. A shape where the choice is observable — two impls
differing by EFFECT rather than by value — has not been probed. The last test in
`ClassParamDispatchSpecTest` pins the accepted shape and says so, since I
predicted T0215 and measured otherwise.

## BUG 40 — FIXED: one generic hop lost a return-position class param

Found 2026-11-14 immediately after BUG 39, by asking what that fix does NOT
cover. **Soundness hole: a function typed `-> 'b`, called at `Str`, returns the
Int impl's value.** Pinned by the BREAK test in
`ClassParamDispatchRuntimeTest`, which asserts the current wrong behaviour.

```mezze
ability Make 'b for 'a where { make: { it: 'a } -> 'b }
type Src = { n: Int }
impl Make Int for Src where { make: { it: Src } -> Int = { it } -> 111 }
impl Make Str for Src where { make: { it: Src } -> Str = { it } -> "222" }

## A GENERIC hop. Inside `via` the result type is a VARIABLE, so nothing at
## that call site can choose the impl — the caller's evidence must.
pub let via: { x: 'a } with Make 'b 'a -> 'b = { x } -> x.make {}

let t: Str = via { x = s }
## -> error[I0004]: class java.lang.Long cannot be cast to class java.lang.String
##    thrown from InspectNatives.renderScalar — the Int impl's 111 standing
##    where a Str was promised
```

BUG 39's fix reads the type the call PRODUCES, which settles a monomorphic site.
One generic hop puts a type variable there instead.

### NARROWED: two causes were plausible, the measurement picked one

| probe | result |
|---|---|
| both impls, `Str` call ONLY | crashes |
| both impls, `Str` first then `Int` | the Str one crashes |
| both impls, `Int` first then `Str` | the Str one crashes |
| **ONE** impl only, `Str` call | `"222"` — correct |
| the same two impls called DIRECTLY | both correct |

So it is FIRST-MATCH, not "one specialization served both call sites": a single
call is enough, the order is irrelevant, and it takes two impls EXISTING rather
than two sites. That is what distinguishes it from BUG 38 (needed both
reachable) and confirms BUG 39 stays fixed on the direct route.

### THE CAUSE, traced — and my first hypothesis was WRONG

I guessed `MonoDriver`'s "an UNBOUND constraint variable must not pick an impl"
guard, on the reasoning that `'b` is reachable only from the RETURN so the
harvest would leave it a var. **That was not it.** Two traces settled it:

1. At the moment of the wrong choice, `tryResolveAbilityOp` is reached with
   `expected=null arg=null` and candidates `[Int, Src]` / `[Str, Src]`, and
   picks the first. The ONLY caller that gets there for `make` is the dict
   PRESCAN — `scanExprForDictFunctionCalls`, asking whether the op resolves from
   the ARGUMENT types alone (`[Src]`).
2. The prescan uses that answer only as a boolean. First-match said
   "resolvable", so the prescan concluded no dictionary was needed and **`via`
   was compiled with no dict param at all**. A second trace at `dictEnrichedArg`
   confirmed the call site never even attempted to inject one.

So the guess did the damage by being non-null, not by being wrong — a caller
reads "not null" as "this resolves".

### THE FIX: the dict layer gets the whole tuple

`ownTypePerMethod` reduced a constraint's whole tuple to its FIRST resolvable
type arg — `Str`, which matches no `Make _ for Str` — and drew its bindings from
the ARGUMENTS only, so `'b` was never determined at all. Two changes:

- `OwnConstraintTypes.tuple` carries EVERY type arg in the ability's declaration
  order, present only when all of them are determined (one hole and every impl
  would agree at that slot);
- `dictEnrichedArg` additionally harvests bindings from the type the call
  PRODUCES, which is the only place `'b` is visible. Kept separate from
  `calleeVarBindings` so only the per-constraint path sees it.

`tryResolveAbilityOpByTuple` then matches `[Str, Src]` positionally against each
impl's `targetTypes` — the same content comparison BUG 38 gave direct dispatch —
and declines unless exactly one impl matches, so no call site that already
resolved changes what it resolves to.

Verified: all five narrowing rows correct, the `generic receiver and target` row
of the round-2 matrix correct, BUG 38/39's direct rows and `datetime`'s five
impls unchanged.

### A FIX I TRIED AND REVERTED, recorded because it is the obvious one

The guess in `tryResolveAbilityOp`'s ambiguous tail is what let the damage
happen — the prescan reads non-null as "this resolves" — so making it DECLINE
(`distinct().singleOrNull()`) looks like the root fix, and it is what
[[feedback_no_fallbacks]] asks for. It works, in the sense that BUG 40's silent
wrong value becomes a loud "no dictionary was supplied for ability operation
`make`". It also breaks this:

    let f = { xs } -> match xs is
      [Some { val = x }, ...rest] -> x + 100
      other -> 0
    -> expected: <105> but was: <function add>

With a type-VARIABLE receiver every candidate "matches", because
`typeMatchesTarget` accepts a var against any target — so declining there is
declining on ignorance, and `add` stopped resolving at all. Narrowing the
decline to a CONCRETE receiver did NOT fix that case either, and the failure
reproduces only through the in-process test harness, not the launcher, so the
route is not yet understood. Reverted; the guess stays, and BUG 40 is fixed at
the dict layer where the tuple is actually available.

`RefutableConsHeadTest` is the guard for anyone who tries this again.

### A SECOND, SEPARATE FINDING from the same probe

`with Make 'b` — one arg for a 2-param ability — is ACCEPTED and binds BOTH
slots to the same variable, giving "Int, Int does not implement 'Make'". The
spelling that works is `with Make 'b 'a`, naming every param including the
receiver. Compare `std/codec/query.mz`'s `with Decode QueryC 'a`, which supplies
2 args for a 3-param ability and WAS accepted — so this looked like evidence
that the rule is not simply "all params". It was not: that constraint was
under-supplied too, and the slot it left empty was being filled with the entry
impl's receiver. The rule IS "all params" (V0705, landed 2026-11-15).

Same family as [[project_type_application_arity_and_namespace]], where "V0705
was DEAD for annotations: `Option Int Str`/`Int Str` accepted, surplus args
RETAINED so a typo minted a distinct type". An under-supplied `with` constraint
should be an arity error naming the ability's parameters, not a silent duplicate
binding — and until it is, a typo in a constraint reads as a missing impl.
PROBED 2026-11-15: the over-supplied direction is refused too, and the rule is
every parameter — see BUG 41's **THE RULE LANDED**.

## BUG 41 — ALL THREE FIXED: the class-param family after BUG 40

Found 2026-11-14 by probing the arity of a `with` constraint after BUG 40
landed. (i) fixed 2026-11-14 by [[AbilityArityTable]]; (ii) and (iii) fixed
2026-11-15 by the arity RULE, which is now `V0705` as-written — see
**THE RULE LANDED** at the end of this entry.

### (i) FIXED by [[AbilityArityTable]] — a generic hop at THREE class params

BUG 40's fix is complete for a 2-param ability and NOT for a 3-param one:

```mezze
ability Conv 'cfg 'b for 'a where { conv: { it: 'a, cfg: 'cfg } -> 'b }
impl Conv Cfg Int for Src where { … -> 111 }
impl Conv Cfg Str for Src where { … -> "222" }

pub let go: { x: 'a, c: Cfg } with Conv Cfg 'b 'a -> 'b = { x, c } -> x.conv { cfg = c }
let t: Str = go { x = s, c = c }
## -> error[I0004]: class java.lang.Long cannot be cast to class java.lang.String
```

| | direct call | generic hop |
|---|---|---|
| 2 class-arg params | correct (BUGS 38/39) | correct (BUG 40) |
| 3 class-arg params | **correct** | **WRONG** |

The direct-call row matters: it says BUGS 38/39 handle arity 3 fine, so this is
BUG 40's dict-layer fix being incomplete, not a gap in direct dispatch.

By reading, the tuple ought to be complete at that call — `Cfg` is concrete,
`'b` comes from the return bindings `dictEnrichedArg` now harvests, `'a` from
the argument harvest — so `tryResolveAbilityOpByTuple([Cfg, Str, Src])` should
name `Conv Cfg Str for Src` uniquely. It does not fire, and WHY is not yet
traced. Do not assume the tuple is the problem; instrument
`resolveDictOp` / `ownTypePerMethod` on this program first.

### (i) ROOT-CAUSED 2026-11-14, and four attempted fixes all FAILED

Traced rather than reasoned, because reasoning about this was wrong three times.

**The chain, each step measured:**

1. `resolveDictOp` is reached for `conv` but with `own=null`, so the tuple match
   added for BUG 40 never runs.
2. `own` is empty because `go` carries **two** `Conv` constraints where the
   author wrote one, and `ownTypePerMethod` declines when two constraints for one
   op disagree — which it should.
3. The second constraint is malformed: `['b, Cfg, 'b, Src]`, four args for a
   three-param ability. Built at `ConstraintGenerator.addAbilityConstraintsToFunctionType`
   via `abilityClassArgs`, which prepends the primary when the declared ARITY is
   unknown.
4. The arity is unknown because `registry.lookupAbility("Conv")` **answers in the
   early passes and returns null in a later one** — measured directly:

       [arity] Conv lookup=3    typeArgs=2  decl=['cfg, 'b, 'a]
       [arity] Conv lookup=3    typeArgs=3  decl=['cfg, 'b, 'a]
       [arity] Conv lookup=null typeArgs=3  decl=null        <- later pass
       [classArgs] arity=null in=3 out=4                     <- the malformed tuple

5. The same invisibility nulls the constraint's `abilityHash` (the annotation
   path resolves it by NAME:
   `context.abilityDeclarations[name]?.contentHash ?: registry?.resolveAbilityHash(name)`),
   and `ownTypePerMethod`'s first line is
   `val ops = c.abilityHash?.let { abilityOpNames[it] } ?: continue` — so with no
   hash it contributes nothing at all.

**SO THE ROOT CAUSE IS ONE THING: a locally-declared ability is not visible in
the registry during a later pass.** Everything keyed on its name or hash then
degrades quietly — arity, the constraint's identity, the dict slot's ability
qualifier. `ParsedAbilityDecl.contentHash` is nullable and its own comment says
"stamped by [DeclIdentity] once names are resolved, never by the parser", so a
pass that runs against an unstamped or absent declaration has nothing to key on.

**FOUR FIXES TRIED, ALL REVERTED. Do not repeat these:**

| attempt | result |
|---|---|
| pass `constraint.abilityHash` to `lookupAbility(name, hash)` at both arity sites | no effect — the hash is null there too |
| `abilityClassArgs`: stop prepending when the arity is unknown | **3624 of 5231 typechecker tests failed.** The prepend-on-unknown-arity path is load-bearing across the whole suite |
| `ownTypePerMethod`: let a COMPLETE tuple outrank an incomplete one | no effect — with a null hash no entry is produced at all |
| (from BUG 40) make the ambiguous dispatch tail DECLINE | breaks `RefutableConsHeadTest`; see BUG 40's entry |

The second row is the important one: `abilityClassArgs`' fallback LOOKS like an
unjustified guess — its own doc says the arity "decides, and decides exactly" —
and removing it collapses the suite. So the guess is load-bearing, and the fix
cannot be at that line. It has to be upstream, by making the declaration
visible, or the arity must be carried on the constraint rather than looked up.

**Where a next pass should start:** why `registry.lookupAbility` loses a
locally-declared ability between passes, and which pass that is
(`TypeChecker.checkParsedModuleInner` calls
`addAbilityConstraintsToFunctionType` — the failing calls come from there). Fix
that and steps 3-5 resolve themselves; nothing downstream needs changing.

### (ii) FIXED — an UNDER-SUPPLIED `with` constraint mis-binds the omitted slot

Omitting the trailing receiver is the stdlib's own idiom —
`std/codec/query.mz` writes `with Decode QueryC 'a` for
`ability Decode 'config 'a for 'in`, 2 args for 3 params. Applied to a user
ability and CALLED, the omitted slot gets a COPY of another arg rather than a
fresh variable:

```
with Make 'b         (1 of 2)  ->  V0402 "Int, Int does not implement 'Make'"
with Conv Cfg 'b     (2 of 3)  ->  V0402 "Int, Cfg, Int does not implement 'Conv'"
```

Both reported tuples are impossible: `Make`'s receiver is `Src`, never `Int`,
and `Conv`'s three slots are `[cfg, b, a]` = `[Cfg, Str, Src]`, not
`[Int, Cfg, Int]` — the args appear SHIFTED as well as duplicated. A typo in a
constraint therefore reads as a missing impl for a tuple the author never wrote.

DECLARING any of these is accepted; only a CALL surfaces it. Same family as
[[project_type_application_arity_and_namespace]], where "V0705 was DEAD for
annotations … surplus args RETAINED so a typo minted a distinct type".

Whether under-supply should be LEGAL (the stdlib relies on it) or refused with
an arity error is a design question for the author. What is not in question is
that silently copying another slot's binding is wrong either way.

### (ii) THE RULE IS DECIDED — measured 2026-11-14, LANDED 2026-11-15

**USER RULE: a `with` constraint must supply EVERY parameter of its ability,
otherwise it is a type error.** Decided after the measurements above.

The rule itself is written and works. `WithConstraintArityValidator` runs in
`TypeValidator.validateAsWritten` (before the solver, so the error lands at the
constraint rather than at a use site), walks let annotations, lambda `with`
clauses, ability ops AND impl ops — impl ops matter, that is where all twelve
stdlib `with Decode …` constraints live — and reports V0705:

    with Make 'b 'a      (2 of 2)  ACCEPT
    with Make 'b         (1 of 2)  "names only 1 of 2 type arguments"
    with Make            (0 of 2)  "names no type arguments"
    with Make 'b 'a 'c   (3 of 2)  "names 3 type arguments, but takes 2"
    with Conv Cfg 'b     (2 of 3)  "names only 2 of 3"
    with Conv Cfg 'b 'a  (3 of 3)  ACCEPT
    with Weigh 'a        (1 of 1)  ACCEPT

`:typechecker:test` 5240 passed, 0 failed with the rule in (7 of those are its
own spec file). The work is parked as a patch, NOT in the tree.

**WHY IT CANNOT LAND: making the stdlib comply BREAKS CODEC DECODING.**

Completing the twelve `Decode` constraints — `with Decode JsonC 'a` ->
`with Decode JsonC 'a Json` — fails 7 interpreter tests:

    FromJsonWrapperTest          3 tests, all 3 fail
    HelidonHttpServerTest        a record through a query round-trip
    HttpRouterTest               decoding a whole query into a typed record
    HttpTypedInputTest           a query that does not fit must be a 400

with `java.lang.RuntimeException: Non-exhaustive match: no variant tag matched —
typechecker exhaustiveness guarantee violated`, the signature of a WRONG IMPL
being dispatched.

MEASURED BOTH WAYS, which is what makes this a cause and not a correlation:
reverting only the stdlib spelling (validator disabled, nothing else changed)
turns all 7 green — `FromJsonWrapperTest` 3/3, `HttpRouterTest` 25/25,
`HttpTypedInputTest` 6/6 — and completing them again breaks them again.

**So the under-supply was LOAD-BEARING, not sloppiness.** The two spellings do
not differ only in completeness. With 2 of 3 arguments `abilityClassArgs`
PREPENDS the primary, so the tuple dispatch sees is `[receiver, config, target]`;
with 3 of 3 it is the declaration order `[config, target, receiver]`. Different
length AND different order. The codec machinery was built against the first.
`DecodeTargetResolver` reads `impl.targetTypes[1]` for the decode target, which
is declaration order on the IMPL side — so the two sides already disagree, and
the under-supplied constraint is what happened to line them up.

NOT YET TRACED: exactly which comparison flips. Do not assume it is the order
without instrumenting `resolveDictOp` / `DecodeTargetResolver` on
`FromJsonWrapperTest`, and note that [[project_classparam_runtime_dispatch_tuple]]
records three wrong guesses about this same machinery already.

**WHERE THE CODEC BREAKAGE IS *NOT* — three instrumented iterations, 2026-11-14.**
Narrowing, so the next attempt does not re-cover this ground:

- NOT `DecodeTargetResolver`'s target choice. It IS entered for the failing
  program (`[decode-top] decl=dec entryOps=[from_json, from_json_with] impls=1`),
  and with one derived decoder in scope its FAST PATH resolves the target from
  `impl.targetTypes[1]` and returns — correct either way.
- NOT entry-op detection. `entryOps` is `[from_json, from_json_with]` with the
  full-arity spelling, same as before.
- NOT the dict-liveness test. `concreteReceiverStillNeedsDict` asks whether a
  constraint `typeArgs.any { containsVarType(...) }`; `'a` is a variable in
  `[JsonC, 'a]` and in `[JsonC, 'a, Json]` alike, so both spellings pass it.
- A FIX THAT DID NOT WORK: changing the constraint-side target from
  `typeArgs.first()` to `typeArgs[size - 2]` (uniform with the impl side's
  `targetTypes[1]`, and right in principle for declaration order). Reverted — it
  changes behaviour on the under-supplied path, where `first()` lands on the
  PREPENDED primary, so it cannot be landed before the prepend is gone.

So the divergence is further down the dict path than any of these. The repro is
`FromJsonWrapperTest`'s first case, which runs in ~30s via
`just test-class interpreter 'com.mezze.interpreter.codec.FromJsonWrapperTest'`
— use that loop, not the launcher.

**A SECOND ATTEMPT, ALSO FAILED — and the one fact that reframes it.** With the
author's go-ahead to break and fix the 7 codec tests, I tried again and got no
further. What the instrumentation DID establish, which changes what the next
attempt should look for:

- `injectDictFields` is NEVER called with a `decode` method for the failing
  program — zero traces. So the caller injects no decode dictionary at all, and
  the hypothesis that it injects a WRONG one is dead.
- `resolveDecl` reports `impls=1` for that program: exactly ONE derived decoder
  is in scope. With one candidate, dispatch cannot pick the wrong impl, so
  "Non-exhaustive match" is not a dispatch choice going wrong.
- A fix based on that dead hypothesis — declining a receiver that claims several
  impls, inside `resolveOpHashFromConcreteTypes` only (the DICT path, leaving
  direct dispatch and `RefutableConsHeadTest` alone) — changed nothing. Reverted.
- `mez dev --verbose` produces no Mezze-level frame for an I0004, so the cheap
  way to localise this does not exist today. That is its own small finding.

So with one decoder in scope and no dictionary injected, the difference the
spelling makes is NOT in choosing an impl. Look instead at what the constraint's
ARITY changes about the stdlib op itself — whether `from_json` still takes the
same dict PARAM and slot name (`declaredDictMethods` / `ownDictMethodsOf` read
the constraint), and whether `DecodeTargetResolver`'s per-site stamp can still be
DELIVERED to an op whose parameter list changed shape. Six hypotheses about
dispatch have now failed; the next one should be about delivery.

**THE TUPLE-ORDER THEORY IS WRONG — tested 2026-11-14, 72 failures.** Worth
recording because it is the obvious theory and it reads convincingly from the
code.

The theory: `abilityClassArgs` PREPENDS the primary, while an impl's own tuple is
`abilityTypeArgs + targetTypes` with the receiver LAST, so reconstruction and
impl disagree at every slot of a class-param ability — identical for a
one-parameter ability, which would explain why only class-param abilities break.
`AbilityObligation`'s own comment supports it ("POSITION IS THE MEANING here, and
`AbilityRequired` splits the tuple … without recording where the split
happened"), and `AbilityChecker` already derives the receiver's slot properly
(`decl.typeParams.indexOf(decl.receiverTypeParam)`) while the reconstruction
assumes 0.

Acting on it — inserting the primary at the DECLARED slot in both reconstruction
sites (`abilityClassArgs` and `ExprFunctionConstraints`' inferred path) — fails
**72 typechecker tests**, all genuine (no NoClassDefFoundError, no timeouts):
`CodecAbilityShapeTest` broadly, `AbilityMethodCallTest > ability with multiple
type parameters`, the numeric error snapshots, `ExceptionAssocTypeInferenceTest`,
`StoredConstraintResolutionTest`.

And one failure contradicts the theory directly:

    expected: <{ x: 'a, y: 'b } with NumAdd 'b 'a having 'out = 'c -> 'c>

For `ability NumAdd 'r for 'l` that is `r='b, l='a` — RECEIVER LAST, declaration
order, which the suite already expected BEFORE the change. So the pipeline is not
uniformly prepend-shaped, the two conventions are not cleanly split between
"reconstructed" and "declared", and moving the slot breaks paths that were
already right.

WHAT THIS DOES ESTABLISH: the representation change cannot be made incrementally.
72 tests is the cost of changing two of the ~15 sites that read a constraint's
shape; a correct change has to move all of them at once, with the suite as the
oracle. That is a dedicated piece of work, not a patch — and it is the honest
reason this is still open.

**(i) IS FIXED, and the census is how. 2026-11-14.**

`AbilityArityTable` remembers each ability's declared parameter count by CONTENT
HASH, populated in `DeclarationRegistry`'s init (where the declarations are
visible) and consulted by both tuple-reconstruction sites as a fallback. The
arity is a pure function of the declaration — the same hash always declares the
same parameters, because the hash is computed from them — so a remembered entry
can never be stale, which is what makes a shared table sound here where
[[project_cross_context_static_state_leaks]] warns it usually is not.

MEASURED, which is the point of having built the census first:

    stdlib constraints whose arg count != their ability's arity
      before: 138     (mostly `with Ord has 2 args, ability declares 1`)
      after:   12     (exactly the `with Decode` ones WRITTEN under-supplied)

So 126 of the 138 were FABRICATED by the prepend firing on already-complete
tuples, and they are simply gone. `:typechecker:test` 5231 passed 0 failed;
`:interpreter:test` 7348 with ONE failure — BUG 41(i)'s own BREAK test, failing
because the behaviour became correct. Inverted; it now asserts the right value.

(i)'s mechanism in full, for the record: a complete `[Cfg, 'b, Src]` became
`['b, Cfg, 'b, Src]`, so `go` carried TWO `Conv` constraints that disagreed,
`ownTypePerMethod` declined (correctly), no dictionary was resolved, and dispatch
fell back to the first impl. Six earlier hypotheses were all about DISPATCH; the
cause was one lookup, upstream.

**THE ORACLE EXISTS NOW, AND IT NAMES THE CAUSE — 2026-11-14.**

`InvariantChecker.censusConstraintArity`, gated on `MEZZE_CONSTRAINT_CENSUS=1`
(an ENV VAR, because a `-D` does not reach the JVM that emits the module — a
property-gated first version reported ZERO on a stdlib with twelve known
violations). It prints every emitted ability constraint whose argument count
differs from its ability's declared parameter count:

    env MEZZE_CONSTRAINT_CENSUS=1 ./gradlew compileStdlib --rerun-tasks --no-daemon

**138 violations in the stdlib alone**, and the shape is the finding:

    with Ord      has 2 args, ability declares 1    <- many, across sorted_set / sorted_map
    with ToQuery  has 2 args, ability declares 1
    with FromJson has 3 args, ability declares 2
    with Decode   has 2 args, ability declares 3    <- the 12 written that way

A ONE-parameter ability cannot legitimately carry two arguments. Those are
`abilityClassArgs` prepending onto a list that was ALREADY complete, because the
arity came back null and its guard could not fire. So the malformation is
systemic, not a property of the twelve `Decode` constraints — those are the only
ones a reader can SEE, which is why this looked like a codec problem.

**AND THE EARLIER REVERT WAS WRONG.** Removing the `arity == null` prepend
fallback costs **17** typechecker tests, not the 3624 that caused me to revert it
— that run was 3787 lines of `NoClassDefFoundError`. All 17 are ONE failure:
DUPLICATE constraints (`expected: <1> but was: <2>`, `got: [NumAdd, NumAdd]`).
The downstream dedup collapses the malformed `NumAdd 'a 'a` against the correct
`NumAdd 'b 'a` because their DISTINCT identity sets match; stop producing the
malformed one and two genuinely different constraints remain with nothing to
collapse them.

**So the prepend does TWO jobs** — completing a genuinely short tuple
(legitimate) and fabricating onto a complete one (the bug) — and it cannot tell
them apart precisely because the arity is unknown. **The fix is to make the arity
KNOWN, not to remove the fallback.** Carry it on the constraint from where the
ability was resolved: `registry.lookupAbility` answers in early passes and
returns null later (measured), so a lookup at use time cannot be trusted.
`TypeAnnotationConverter.ConversionConfig` already takes a
`resolveAbilityHash` hook that an arity hook can ride, and
`TypedModuleEmitter` already builds a by-hash ability table from a
snapshot-aware source set (`wrapped.abilityDecls + stdlibTypedModules +
loadedModules + cached`) — that is the source an arity table should come from,
since a plain registry lookup cannot see snapshot-loaded stdlib abilities.

Once the arity is reliable, the prepend fires exactly when it should, the 138
malformed tuples stop existing, and (i)/(ii)/(iii) all become reachable — the
census is then the check that it worked.

**THIS IS THE SAME ROOT CAUSE AS (i).** Both are the constraint tuple having two
orders and two lengths in play, reconstructed per consumer from a representation
that does not record where the primary sat. The fix for either is the fix for
both: carry the complete positional tuple on `Constraint.AbilityRequired` — the
way `Constraint.AssociatedTypeResolution` ALREADY carries `classArgTypeVars`,
ten lines below it in the same file, with a comment describing the identical
failure ("matching the receiver alone picks the wrong impl"). Then delete
`abilityClassArgs` and its four reconstruction sites, and nothing downstream
reconstructs anything.

**ORDER OF WORK for whoever picks this up:**

1. Add the well-formedness INVARIANT first (`InvariantChecker`, gated on
   `-Dmezze.invariants=true`, which both test gates already set): an ability
   constraint's `typeArgs.size` must equal its ability's declared arity. That
   makes every subsequent step verifiable against the stdlib and 12,500 tests
   instead of one program at a time, and it would have found (i), (ii) and (iii)
   in one run.
2. Carry the tuple on `AbilityRequired`; delete the reconstruction.
3. THEN land the arity rule and complete the stdlib's twelve constraints — at
   that point it is a no-op refactor, which is what it was wrongly assumed to be
   here.

LANDED 2026-11-15 (validator, wiring, 7 spec tests, and the two
`AnnotationTypeCheckingTest` cases that asserted `with NumSub 'a` and now write
`with NumSub 'a 'a`). It was NOT the no-op refactor step 3 predicted — see
**THE RULE LANDED** below for the two defects completing the stdlib exposed.

### (iii) FIXED — `with <Ability>` with NO type args was accepted at the declaration

```mezze
pub let via: { x: Src } with Make -> Int = { x } -> x.make {}
```

Accepted when only declared; T0210 once called. A constraint naming no type
cannot constrain anything, so the declaration is the place to say so.

### THE RULE LANDED — 2026-11-15, and completing the stdlib found two more bugs

`WithConstraintArityValidator`, run from `TypeValidator.validateAsWritten`, with
`V0705` naming the ability's parameters BY NAME (`'$abilityName takes 'b 'a`),
because a count does not tell an author what to write. Seven spec tests in
`WithConstraintAritySpecTest` pin under-supply, over-supply, zero args, the
one-parameter control and an imported ability. (ii) and (iii) are both closed by
it: the under-supplied and the empty spellings are now refused at the
declaration, where the mistake is, instead of surfacing as a `V0402` for a tuple
nobody wrote or a `T0210` at the first call.

`:typechecker:test` 5238 green WITH the rule, and `compileStdlib --rerun-tasks`
green — so no stdlib constraint is under-supplied any more and the constraint
census is **ZERO** (138 → 12 → 0).

**Completing the twelve stdlib constraints was NOT the no-op it was assumed to
be.** It removed two accidents that had been cancelling two real defects, and
both defects then showed up as runtime crashes. Both have the same shape: the
invented slot made a WRONG type available where dispatch happened to look.

**(a) `json.mz` — the entry receiver recovered from the DECODER's input.**
`let dec = { s } -> s.from_json {}` died with `Non-exhaustive match: no variant
tag matched` in `json_type_name`. `TypedASTCompiler` recovers a `from_json`
receiver that never solved by reading the pinned decode impl's `for 'in`, which
is ALWAYS `Json`; the entry impl's receiver is `Str` for `"{…}".from_json {}`,
which parses first. So `impl FromJson 'a for Json` ran on a `Str`, skipping
`parse_str`, and the raw text reached `decode_record_field`. It had been
invisible because `with Decode JsonC 'a` built the derived decoder itself `for
Str`, so the recovery copied that mistake back.

**(b) `query.mz` — the decode dictionary resolved by matching the WIRE type
against a TARGET position.** `m.query_as {}` died with `no dictionary was
supplied for ability operation 'decode'`. `with Decode QueryC 'a` generated
`impl Decode QueryC { page: Int } for Str` — `Str` being the ENTRY impl's
receiver, invented for the empty slot — and `Str` is also the only concrete type
at the call site, so the flattened shape pile matched it and resolved the
dictionary BY ACCIDENT. Correctly generated as `for Seq { k: Str, v: Str }`, the
accident disappeared and the real state showed: inside `query_decoded`,
`params=[url, __dict_from_query]`, `fwdSlot=null` — the frame held the ENTRY
dictionary and nothing asked it.

**One predicate fixes both** (`DictEvidence.entryOpDictIsHeld`): when the
enclosing function holds the dictionary for a decode entry op, that dictionary
is the solver's own choice, made where the receiver was concrete — so a
var-typed receiver must not be recovered from a shape (a), and a concrete one
must be dispatched THROUGH the dict rather than resolved past it (b). The rule
for (b) already existed as `viaEnclosingDecodeDict` and said exactly this, but
tested it with `decodeImplByOpHash`, which holds only the DERIVED decoders — an
entry op is not one, so `from_query` never qualified however many dictionaries
its frame held.

`FromJsonWrapperTest` 3/3 and the four http query tests are the break tests,
verified both ways; `:interpreter:test` 7348 green.

**NOT changed, and worth knowing:** `DecodeTargetResolver` reads a constraint's
decode target as `typeArgs.first()`, which is the target only for a tuple whose
primary landed at the head. Reading the slot the impl side reads
(`typeArgs[1]` for a decode-flavoured ability) was tried, and with the dict fix
in place NO test distinguishes the two — so it was reverted rather than carried
as an unverified change. Note that `getOrNull` at a short tuple would also
shrink `constraintTargets`, flipping the `constraintTargets.size ==
entryLocs.size` alignment test, so the two spellings are not interchangeable.
This is the last positional read of a constraint tuple left in the codec path.

### What this family cost, and what the method was

BUGS 38, 39, 40 and 41 are one defect seen from four sides: the constraint tuple
has two orders and two lengths in play, reconstructed per consumer from a
representation that does not record where the primary sat. Each was confirmed by
RUNNING a program, because the type side is correct throughout.

The thing that actually moved it was the CENSUS (`MEZZE_CONSTRAINT_CENSUS=1`):
six hypotheses about dispatch were wrong, and one oracle counting malformed
constraints named the cause on its first run. Everything after it was measured,
not reasoned — including the two accidents above, each of which was found by
printing what dispatch was given rather than by reading what it should have had.

Still open from the ORDER OF WORK: step 2, carrying the complete positional
tuple on `Constraint.AbilityRequired` and deleting `abilityClassArgs` and its
reconstruction sites. `primaryIndex` (690ff7642) records where the primary sat,
which is most of the information; the remaining positional reads are the one in
`DecodeTargetResolver` noted above and `ownTypePerMethod`'s `firstOrNull`
primary.

---

## BUG 42 — FIXED 2026-11-15: an ability operation may declare a type variable nothing can implement

Found 2026-11-15 by the ability/constraint spec dive (probe `K21`).

```mezze
ability Wrap for 'w where {
  wrap: { it: 'w, x: 'a } with Show 'a -> Int,     ## accepted
}
impl Wrap for Src where {
  wrap: { it: Src, x: 'a } with Show 'a -> Int = { it, x } -> x.show {},
}
## error[V0417]: Type variables not allowed in ability implementation
```

`'a` belongs to the OPERATION, not the ability — Rust's
`fn wrap<A: Show>(&self, x: A)`. The declaration is accepted and every impl of
it is refused, so the ability is uninhabitable.

The rule actually in force (`AbilityValidator`, `allowedTypeVars =
impl.forallVars.toSet()`) is: **a type variable in an operation must be bound by
the ability or by the impl's own head.** Generic blanket impls are NOT this and
are unaffected — `impl One for 'a` and `impl One for ['e]` bind their variable
in the head, and both are accepted.

**The DECISION is to support it, not to refuse it** (author, 2026-11-15): it is a
real feature, Rust and Haskell both have it, and the type side is small. The
cost is monomorphisation — an impl operation is one function per impl keyed by
`computeOpHash(implHash, opName)`, which assumes the op's type is closed once
the impl is chosen, and an operation parameter needs per-call-site
specialisation with distinct identities instead. Five places are named, with the
order of work, in
`planned_features/correctness/generic-ability-operations.md`.

DEFERRED because mono is being rewritten on a perf branch and this would fight
the merge. Nothing depends on the outcome: **0 of 91 stdlib ability operations
(55 abilities) use the shape.**

Until it lands, the declaration stays silent and the author learns at the first
impl. The doc records the stopgap choice (refuse vs warn) rather than making it.

## BUG 43 — FIXED 2026-11-15: `having` bindings were skipped on the QUALIFIED call path

Found 2026-11-15 by the same dive (probe `D1`). A DIFFERENT thing from BUG 42 —
this one is a rule, not a missing feature.

```mezze
ability Receives for 'a having 'msg, 'reply where {
  receive: { target: 'a, msg: 'msg } -> 'reply,    ## `target`, not `it`
}
```

The field named `it` IS the receiver — that is what makes `x.receive { … }` a
method call. Put the `for` type in any other field and there is no way to call
the operation correctly:

| call form | result |
|---|---|
| `Red.receive { msg = Flip }` | T0201 "record fields don't match: missing 'target'" |
| `Receives.receive { target = Red, msg = Flip }` | ACCEPTED, and half-wired (below) |

On that second path the impl IS selected correctly — a wrong receiver gives
V0402 "Int does not implement 'Receives'" — but the impl's `having` bindings are
neither CHECKED nor APPLIED:

| with all arguments correct | via `it` | via `target` |
|---|---|---|
| result type | `Light` (the impl's `having 'reply`) | **`'a`** |
| `msg = 5` where `'msg = LightMsg` | T0201 | **accepted** |

So the associated-type machinery is keyed on the receiver being spelled `it`
while impl selection is not. Rather than wire the second path, the shape is
REFUSED at the declaration (author: "this needs an `it`"), because it has no
working call form to wire it for.

### THE RULE THIS LOOKED LIKE WAS TRIED, AND IS WRONG — 2026-11-15

"If an operation's parameters mention the ability's `for` type, there must be a
field named `it`" was implemented as V0424. It passed its own spec suite and
compiled the stdlib clean — **91 operations across 55 abilities, zero
violations** — and then the full typechecker suite refused **28 tests**, which
were right:

```mezze
ability MyEq for 'a where { my_eq: { r: 'a } -> Bool }
impl MyEq for Int where { my_eq = { r } -> True }
let test = {} -> [1, 2].my_eq { r = [3, 4] }        ## works, and always did
```

**The receiver SELECTS THE IMPL WITHOUT BEING PASSED.** That is the
"explicit `it`" shape [[project_ability_system_probed_2026-11-13]] already
measured as supported — "a method declared WITHOUT an `it` param is accepted,
and the receiver still selects the impl, two impls measured at 101 / 201" — and
it appears around SEVENTY times across the test tree. The stdlib never writes
it, which is exactly why `compileStdlib` said nothing and why the stdlib scan was
not the evidence it looked like. REVERTED in full (code, explanation, check).

**So the defect is narrower than the shape.** The METHOD form is not broken:
`Red.receive { msg = Flip }` correctly refuses a missing parameter, and
`(1).my_eq { r = 2 }` correctly dispatches. What is broken is the QUALIFIED form
`Ability.op { … }` when the receiver arrives through an ordinary parameter: the
impl IS selected (a wrong receiver gives V0402) but the impl's `having` bindings
are neither CHECKED nor APPLIED — `msg = 5` passes against `'msg = LightMsg`,
and the result escapes as a bare `'a` instead of the impl's `'reply`.

The fix therefore belongs in the qualified-call path's associated-type
resolution, not in a declaration rule. An `it`-receiving op gets its `having`
bindings from the receiver's resolved type; the qualified form has the same
information — the argument that carries the `for` type — and does not use it.

LESSON, and it is the same one as the stdlib-scan in BUG 42: a scan of the
stdlib proves what the STDLIB writes, not what the LANGUAGE allows. The test
tree is the wider sample, and running the full suite is what distinguishes them.
## BUG 35 — FIXED 2026-11-15: a recursive LOCAL lambda may call a function that handles its own effect

Fixed in `5cdde74f8`. The top-level recursive binding already stripped the effect
row from its self-reference equality — "EQUATE THE TYPES, NEVER THE ROW" — and the
do-block `let` equated WITH the row. One site had the rule, the other did not,
which is exactly why the bug was specific to a LOCAL lambda while the identical
loop at top level was accepted. The rule now lives in one place,
`selfReferenceType`, called by both.

Re-verified by probe before this edit: `pub local_loop : { n: Int } -> Int <*>`.
Tests: the repro plus the top-level control in `DoBlockRecursiveLetTest`.

**THIS HEADING SAID OPEN FOR THE WHOLE SESSION AFTER THE FIX SHIPPED** — the
commit message recorded it and the entry did not, which is the same staleness
trap this file's own entries keep warning about (hover, BUG 36, the effectsurface
regime note). Mark the entry in the same change as the fix.

### The original report follows

### Symptom

```mezze
effect E where { op: {} -> Int <E> }
impl E for H {} where { op = {} -> 1 }

let handled = {} -> perform H {} in E.op {}

let local_loop = { n } -> do
  let go = { i, acc } ->
    if i <= 0 then acc
    else go { i = i - handled {}, acc = acc + i }   # rejected
  go { i = n, acc = 0 }
```

```
error[T0201]: Type mismatch for argument '{i, acc}' in call to 'go':
  expected { i: Int, acc: 'a } with NumAdd Int 'a having 'out = 'c -> 'b <*>
  but got  { i: 'd, acc: 'c } -> 'e
```

Nothing here performs an UNHANDLED effect. `handled` closes over its own
`perform`, so `go` should be an ordinary pure recursive function.

### The same loop at TOP LEVEL is accepted

```mezze
let go_top = { i, acc } ->
  if i <= 0 then acc
  else go_top { i = i - handled {}, acc = acc + i }
```

```
handled : {} -> Int <*>
go_top  : { i: Int, acc: 'a } with NumAdd Int 'a having 'out = out -> 'a <*>
```

So this is specific to the recursive LOCAL lambda, not to calling a handled
function. `handled`'s type carries the `<*>` "handled here" marker; the
top-level function's own signature can carry it and its self-call matches, while
the local lambda's self-REFERENCE is typed without the row its body acquires —
which is what the two sides of the mismatch are.

### Why it matters beyond the error

`<*>` means "handled here" — it is a marker, not an obligation, so a function
carrying it is pure to its callers. A local recursive loop calling any such
function is an everyday shape: anything that wraps its own handler
(`comptime`, `noop`, early-return, exception) and is then used inside a
`let`-bound loop.

The workaround is to lift the loop to top level, which is what
`bench/cases/effectsurface` does and says so.

### Where to look

`<*>`-carrying callee + recursive-let self-reference. The self-reference is
registered before the body is checked (the recursive-let path), so the row the
body turns out to need is not reflected back into it. Related:
`project_effect_row_binds_to_the_arrow`, `project_star_performed_marker`,
`project_perform_on_uncalled_function`.

### Found by

Writing `bench/cases/effectsurface` to fill the effects rows of the PERF-LOG
ledger — kernels that install a handler per iteration. Not by a test.

## BUG 36 — WITHDRAWN 2026-11-06, SAME DAY. Not a bug: that IS the most general type

Filed as "an inherent method on a value whose type the caller pins cannot be
resolved, and the structural fallback is unsatisfiable". Withdrawn after the
user pointed out the thing I had not checked.

### What I filed

    let show = { x } -> x.to_str {}

infers `{ x: { to_str: {} -> 'a } } -> 'a`, and so cannot be called with an
`Int`. I called the structural refinement a wrong branch that inference should
not have taken.

### Why it is not a bug

`to_str` IS NOT AN ABILITY. It is an inherent impl method —
`stdlib/std/int.mz:179`, `impl Int where { to_str = { it } -> … }` — one per
type, and an inherent impl is not something a signature can abstract over.
There is no `ability ToStr`, so for an unknown `x` there is nothing the type
system can say about it EXCEPT "has a `to_str` member", and the only form that
says that is a structural record.

So `{ x: { to_str: {} -> 'a } }` is not a guess and not a fallback. With no
context it is the most general type expressible, which is exactly what
inference is supposed to produce. That it cannot then be satisfied by `Int` is
not inference failing — it is inherent impls not being abstractable, which is
what abilities are for.

The other two spellings in the original report follow from the same fact and
are also correct: `(n / d * 100).to_str {}` cannot be typed (V0408 — no
`NumMul` impl produces a record), and the deferred path's T0206 is the honest
answer when nothing determines the receiver.

### The abstraction exists and works

`ability Inspect for 'a where { to_dbg: { it: 'a } -> Str }`
(`stdlib/std/abilities/inspect.mz`), auto-derived for all types. `to_dbg` is an
ability op, so it abstracts:

    let show = { x } -> x.to_dbg {}

    pub let main = {} -> perform Console in do
      println { msg = show { x = 5 } }       # 5
      println { msg = show { x = "hi" } }    # "hi"
      println { msg = show { x = 2.5 } }     # 2.5

One definition, three types, no annotation. Verified running, 2026-11-06.

### The one thing that IS wrong, and it is a comment

`stdlib/std/abilities/inspect.mz:2` says: *"Used for string interpolation:
`"value is $(x)"` calls `x.to_dbg {}`"*. It does not. Interpolation requires
`Str`:

    let n = 42
    println { msg = "int=$(n)" }

    error[T0201]: String interpolation requires String type, but expression has
    type Int

Whether the comment is stale or describes intent that was never implemented is
a design question for the author, not something to decide from here. It is also
what misled me: `bench/cases/surface` uses `int::to_str { n = x }` in its
interpolations, and I attributed that to this non-bug when it is simply how
interpolation works.

### The lesson, which is the reason this entry stays instead of being deleted

I filed a typechecker bug without checking whether the member I was abstracting
over was an ability. The error message even told me — `Available impls: impl
NumMul Int for Int …` lists abilities, and `to_str` was not among anything —
and I read the structural type as a defect because it was inconvenient for the
program I happened to be writing. "Inference produced a type I did not want" is
not evidence of a bug; the first question is whether the type is the most
general one the system can express.

## BUG 37 — FIXED 2026-11-06: case conversion read the HOST's locale, so `str::to_upper` and every HTTP header lookup were machine-dependent

### Symptom

Twelve call sites used `String.toUpperCase()` / `toLowerCase()` — the overloads
that read `Locale.getDefault()`. Demonstrated on this machine with the default
locale set to Turkish:

```
  str::to_upper { s = "i" }     elsewhere: I  (U+0049)     tr: İ  (U+0130)

  header name folding
    IF-MATCH             -> if-match              tr -> ıf-match              (U+0131)
    X-API-KEY            -> x-api-key             tr -> x-apı-key
    CONTENT-DISPOSITION  -> content-disposition   tr -> content-dısposıtıon
    ACCEPT               -> accept                tr -> accept      (unaffected, no I)
```

Two distinct failures came out of one mistake.

**The language primitives were not deterministic.** `str::to_upper`,
`str::to_lower` and the `Char` pair returned a different string depending on
the machine the program ran on. A language primitive cannot do that.

**HTTP header lookup silently missed.** `HttpServerNatives` and `IONatives`
lower-case an incoming header NAME to key the map the guest looks it up in. On
a Turkish host a request's `If-Match` landed in that map under `ıf-match`, so
`headers.get { k = "if-match" }` found nothing — no error, no warning, just a
header that was present on the wire and absent to the program. Header names are
ASCII and RFC 9110 folds them with ASCII rules, which is exactly what
`Locale.ROOT` does and exactly what the default locale does not.

### Why it was invisible

Every development and CI machine involved runs an English locale, where the
default and `Locale.ROOT` agree for ASCII. Nothing in the test suite set the
default locale, so no test could tell the two overloads apart. The bug is
reachable only by running the compiler on a host whose locale has different
casing rules — which is to say, by a user rather than by us.

### The fix

`Locale.ROOT` at all twelve sites: the two primitives in
`MezzeBytecodeRootNode`'s `InlineStringUnary`, their peers in
`PrimitiveNatives` and `CharNatives`, the three header-folding sites in
`HttpServerNatives` and `IONatives`, the wire-identifier switch in
`HttpServerNatives`, an exception-message classifier in `IONatives`, and
`NativeDispatch`'s SCREAMING_SNAKE_CASE conversion. Every one of them folds
ASCII — an identifier, a protocol token, or a user string that must behave the
same everywhere.

Non-ASCII casing is unaffected and still works: `école` -> `ÉCOLE`, `αβγ` ->
`ΑΒΓ`. This is about dropping the HOST's locale, not about restricting the
primitives to ASCII.

### The test

`CaseConversionLocaleTest`: four tests that set the default locale to Turkish,
assert ASCII results, and restore it in a `finally`. It discriminates —
reverting one site to the default overload fails
`strToUpperIgnoresTheHostLocale` and nothing else.

Two details that matter in it. It carries a PREMISE GUARD: it asserts the JDK
really does apply Turkish casing before testing anything, so that if a future
JDK stopped doing so the test would fail loudly rather than pass for the wrong
reason. And it is annotated `@ResourceLock(Resources.LOCALE)`, because the
default locale is process-global — without that it could flip the locale out
from under a test running in parallel.

The three header-folding sites are not unit-testable without a live request, so
they are covered by the protocol tests plus the mechanism this test
demonstrates.

### Found by

Chasing `str::to_upper`, which the PERF-LOG surface bench had measured at 262x
the control and whose cause I expected to be the char-at-a-time conversion. It
is, but reading the call site to confirm that turned up the missing `Locale`
argument instead. The perf question is still open and is the smaller of the
two findings.


## BUG 38 — FIXED 2026-11-07: a derivation corrupted the Map or Set it came FROM

A map still in scope changes under you when another map is derived from it by
replacing an existing key. Minimal repro, plain Mezze, no threads, no effects:

```mezze
use std::collections::map
use std::option
let fill = { i, m } -> if i <= 0 then m
  else fill { i = i - 1, m = map::insert { m = m, k = i, v = i * 10 } }
let base = fill { i = 64, m = map::empty {} }
let derived = map::insert { m = base, k = 30, v = 777 }
option::get_or { opt = map::get { m = base, k = 30 }, def = 0 }
```

**Prints 777. Must print 300.** `base` was never written to by the program.

### Why 64 entries, and why this has been invisible

At one entry a Map is a `SingleEntry` storage, which allocates on every put and
so cannot mutate anything in place; the same program at that size answers
correctly. 64 entries crosses into `LongHashMapStorage`, whose copy-on-write
ownership token lets a storage that still OWNS its arrays write into them and
hand the token to the derived storage.

**Every small-size test of this behaviour therefore passes vacuously.** Two
already in the tree did: `MapInsertInlineTest`'s "a base map is unchanged by a
map derived from it" uses a two-entry base, and the first version of
`PersistentReplaceSoundnessTest`'s hash-map case used a one-entry base. Both
assert the right thing at a size that cannot reach the code that gets it wrong.

### BLAST RADIUS — wider than a replace, and wider than Map

The first version of this entry reasoned that inserting a NEW key was safe even
with an in-place write, "because the base's own `size` bounds what it can see
and the write lands outside it". **That is false for a hash table.** It is true
of a sorted ARRAY, whose search never looks past `length`. `getLong` probes the
shared `keys` array by hash until it meets `EMPTY_KEY`, and an in-place insert
writes into the first empty slot of exactly that probe sequence — so the base's
probe walks straight onto it. Measured, not reasoned:

```
  derivation from a 64-entry base          base observes it?
  replace an existing key                  YES   (777 for 300)
  insert a NEW key                         YES   (base contains_key 999 -> true)
  remove a key                             no
  size after a derived insert              no    (still 64)
```

So the base ends up **self-inconsistent**: `map::size` says 64 while
`contains_key` says the 65th key is present. That is worse than a single wrong
value — the structure's own invariants no longer hold.

Removal is safe for a reason worth recording: `removeLong` calls
`revokeOwnership()` and then clones unconditionally. **The two mutators disagree
about the contract**, and the one that is correct is the one that does not take
the fast path.

Eight storages use the in-place pattern and all are affected:

```
  maps  LongHashMapStorage  StringHashMapStorage  DoubleHashMapStorage  HashMapStorage
  sets  LongHashSetStorage  StringHashSetStorage  DoubleHashSetStorage  HashSetStorage
```

`EmptyMapStorage`, `SingleEntryMapStorage`, `SmallFlatMapStorage` and their Set
counterparts hold no owner token and allocate per put, so they are correct —
which is the whole reason this has stayed invisible.

The Set case is the same program shape:

```mezze
use std::collections::set
let fill = { i, s } -> if i <= 0 then s
  else fill { i = i - 1, s = set::insert { s = s, x = i } }
let base = fill { i = 64, s = set::empty {} }
let derived = set::insert { s = base, x = 999 }
set::contains { s = base, x = 999 }      ## True. Must be False.
```

### The design hole, in the design's own words

`HashMapStorage`:

> Copy-on-write ownership token. A map owns its table if ownerToken is non-null
> and ownerToken[0] == this. On put/remove, ownership transfers to the new map
> by setting ownerToken[0] = newMap. The old map's ownership check fails
> (ownerToken[0] != this), so it will clone.

Every clause is about the old map MUTATING afterwards — it "will clone" on its
next write. The case the comment never considers is the old map being READ after
the transfer. `getLong` does call `revokeOwnership()`, but the corruption has
already happened by then: it occurs at the derivation, not at the read.

So the token establishes "only one map may mutate these arrays", which is not
the property a persistent map needs. It needs "no map may observe a mutation it
did not make".

### Regression tests, already written

`interpreter/src/test/kotlin/.../stdlib/PersistentReplaceSoundnessTest.kt`, 12
tests. Three fail and are `@Disabled` with a pointer here so the suite stays
green: the Map replace, the Map new-key insert, and the Set new-key insert, each
at 64 entries. The other nine pass and pin what IS correct — the derived
structure's own contents, removal, the base's size, and the SortedMap
equivalents, whose copying path is right today.

All twelve pass under the diff-chain attempt described below, so they are known
to be satisfiable and are not merely asserting a wish.

### What it would take, and why no quick fix was shipped

Making the replace branch clone instead of mutating is three lines, and it was
written and VERIFIED to close this bug — the regression test above passes with
it. It was not shipped because its cost was then measured rather than guessed:

```
  map::insert chain, keys already present   250 keys    1 000     4 000
    HEAD, in-place (unsound)                  13 128   13 702    16 326   O(1)
    clone on replace (correct)               391 765  1 420 019  5 795 685  O(n)
    cost of correctness                        29.8x    103.6x     355x
```

So correctness on this path costs 30x at 250 keys, 104x at 1 000 and 355x at
4 000, and grows without bound. Shipping a silent wrong value is worse than
shipping a slow correct one — but there is a third option better than both, and
it is already on the perf backlog, which is why this is filed OPEN with a repro
and a disabled regression test rather than patched.

And the naive fix is worse than those numbers suggest, because the measurement
above is of a REPLACE chain. Cloning on every put also makes BUILDING a map
O(n^2): `m = insert(m, k, v)` in a loop is the pattern the owner token exists
for, and it is what every program that constructs a map does.

#### Why in-place mutation cannot simply be made safe

It needs to know the base is dead, and that is a liveness property the runtime
cannot see. Ownership as implemented is not that property: it is established at
construction and dropped only on a READ, so a base that is derived from and
then read later was never observed to be alive at the moment it mattered.
Invalidating the base on transfer and failing loudly on a later read would be
sound, but a `Map` is a pure value and may not stop working because something
was derived from it.

So the fix is a structure that shares instead of copying.

#### The diff chain was BUILT, was CORRECT, and is dead — measured

The obvious cheap fix is a persistent array without rerooting: each superseded
storage records the ONE slot the derivation overwrote plus a link to the storage
that took the arrays, and any operation on a stale storage reconstructs its own
view once by walking that chain. A derivation changes exactly one slot, and a
storage can be superseded in place only once (afterwards it no longer holds the
token, so the next derivation clones), so one diff per storage is the whole
obligation.

It was implemented for `LongHashMapStorage` and `LongHashSetStorage`, and **it
works**: all twelve tests above pass with nothing disabled, including the Map
replace, the Map new-key insert and the Set insert. Reads barely notice it —
`map::get` +2%, `map::size` flat, `contains_key` +5.6%.

Then the insert chain:

```
  map::insert chain, 1 000 keys, 2M ops      HEAD       diff chain
    time                                   13 702 ps    66 722 ps   4.9x WORSE
    young collections                            18           24
    heap after a young collection             19 MB     2 571 MB
    young pause                             0.7-0.8 ms   500-590 ms
```

**The base retains the entire chain.** `Superseded.by` points FORWARD at the
successor, so a program that keeps any old version keeps every version derived
after it: 2.57 GB surviving each collection where HEAD survives 19 MB. The 4.9x
is that, not the volatile write.

And the leak is not a detail of this encoding. Any scheme that lets the derived
version mutate shared arrays must leave the old version able to reconstruct,
which needs either forward links (retains successors, as above) or an undo log
(unbounded, and retained by the CURRENT version, which is the one that appends
to it). Notifying every live old version instead is O(chain) per write. **The
whole family is dead**, which is worth knowing because it is the family every
cheap fix belongs to.

That leaves one candidate: **a HAMT**, path-copying on update — no version
references another, nothing to undo, thread-safe by immutability, O(log32 n)
everywhere. Build becomes slower than the current in-place O(1), and the
shared-base case becomes dramatically faster.

Either closes the other known defect on this surface at the same time:
`map::insert` from a base somebody else holds costs 5.41 µs at 4 000 keys and is
unbounded in map size (PERF-LOG, "a 338x cliff when the base map is shared").
Both are the same missing property.

### FIXED for `long` keys — `LongTrieMapStorage` / `LongTrieSetStorage`

`LongHashMapStorage` and `LongHashSetStorage` are DELETED. In their place,
hash-array-mapped tries with structural sharing: every field final, nothing
overwritten, an update copying only one root-to-leaf path. All twelve tests in
`PersistentReplaceSoundnessTest` pass with nothing disabled.

What it cost and bought, at 1 000 keys:

```
  map::get (hit)            10 640 -> 13 460    1.27x slower
  map::contains_key          5 172 ->  7 545    1.46x slower
  map::size                    473 ->    489    flat
  map::insert chain         13 702 -> 44 704    3.26x slower
  set::contains              4 783 ->  4 765    flat
  set::add chain             6 292 ->  6 286    flat

  map::insert, SHARED base   250 keys    1 000      4 000
    table                     278 611  1 305 284  5 407 531
    trie                       32 251     44 816     63 164
                                 8.6x        29x      85.6x FASTER
```

The shared-base slope went from linear to 1.4x per 4x the keys. And the number
that says the structure is right: the trie's shared-base insert (44 816) equals
its own chain insert (44 704), where the table had a **95x spread** between
them. It was fast when the program threw the base away and wrong when it kept
it; a persistent map costs the same either way.

Two things fell out for free. **No collision nodes** — the 64-bit mix is a
bijection, so distinct keys cannot share a full hash and must part within 64
bits; depth is bounded at 13 and the impossible branch throws. **No sentinels**
— the table reserved `Long.MIN_VALUE` and `MIN_VALUE+1` as empty/deleted
markers and promoted any map using one as a key to boxed storage; that
promotion is gone, with a test pinning it.

### FIXED for every other key type too — `TrieMapStorage` / `TrieSetStorage`

General-key persistent tries, WITH collision nodes: the Long version hashes
through a bijection and provably cannot collide, while `hashCode()` is 32 bits
and not injective, so two unequal keys can agree on all of it and must share a
node. String, Double and generic keys all reach these now.

**ROUTING THE PROMOTION WAS NOT ENOUGH, and a test is what said so.** The
transforms (`map`, `filter`, `flatMap`, `mapValues`) do not promote — they
collect into a `java.util.HashMap`/`HashSet` and call
`HashMapStorage.fromMap` / `HashSetStorage.fromCollection` to build the result
in one pass. Those constructors were untouched by the routing change, so a
MAPPED Map or Set still carried this bug while every promotion path was fixed.
`BulkBuildSoundnessTest` caught it; both bulk builders now have persistent
counterparts. When a structure has more than one way in, fixing the one you were
thinking about leaves the others exactly as broken.

Double keys now BOX, where the specialised table held raw bits. Semantics are
unaffected and tested, not asserted: `Double.equals` and `doubleToLongBits`
agree on the only two cases that could differ — every NaN folds to one key, and
`-0.0` stays distinct from `0.0` — and `DoubleStorageSmokeTest` pins both.

The old storages remain in the tree, reachable ONLY through the explicit
`copyToMutable()`/`mutAdd`/`mutRemove` API: opt-in mutability, the same pattern
`MezzeSeq`, `MezzeBytes` and the sorted structures have, with no callers in the
interpreter. That is not this bug, which was a PERSISTENT value changing
underneath a program that never asked for mutation. The two `long` storages,
which had no such excuse, were deleted.

MEASURED since: `mapsurface` rows 10-13 cover `Str` keys, interleaved against
the commit where the String table still existed. The trie costs the same for
`Str` keys as for `long` ones — get 1.13-1.24x, contains_key 1.20x, replace
chain 3.26x — so being general cost nothing extra. See PERF-LOG.

### Discovered by

Trying to give `MezzeSortedMap`'s replace path the same in-place fast path —
which measured 5.63x at 4 000 keys and turned a linear slope logarithmic, and
then failed its own soundness test with `expected: <10> but was: <20>`. That
change was reverted. The test written to check it is what found the Map bug,
and the first version of that test PASSED because it used a one-entry base: a
soundness test at a size that cannot reach the code under test proves nothing.


## BUG 39 — RESOLVED BY DELETION 2026-11-15: `MezzeBitSet` is gone

The maintainer's call, asked for explicitly and given: **delete it.**

`MezzeBitSet` was wired to NOTHING. Measured before asking — native/interpreter
references: `MezzeSeq` 36, `MezzeMap` 16, `MezzeSet` 13, `MezzeBitSet` **0**, and
zero stdlib mentions. Its only five references in the tree were its own
implementation, its own test, its soundness probe, and two benchmarks. So no
Mezze program could construct one, and none could observe the defect.

Against that: the cheap fix (always allocate) is correct and OOMs
`:datastructures:test`, and the honest fix is words in a persistent trie — a
rebuild of ~600 lines for a structure nothing reaches. Carrying an unreachable
soundness defect costs more in future confusion than the code is worth, and git
has it if a fast `Set Int` representation is ever wanted.

### What was KEPT, because it outlives the structure

`OwnerTokenSoundnessTest`'s five DEQUE cases all pass and pin the property that
makes an in-place write safe, so they moved to the `deque` test package with the
rule they demonstrate:

> **Whether the structure's reads are bounded AWAY from the slot being written.**
> A deque's reads are bounded by an explicit `[head, tail)` window; `pushBack`
> writes at `tail` and `pushFront` at `head-1`, both outside the base's window,
> which the base cannot address. Pops write nothing — they narrow the window,
> share the buffer and revoke ownership.

A bitset has no window: `contains(i)` reads `words[i >>> 6]` for ANY `i`, so
there is nowhere unobservable to write. That is the same rule that made the hash
map's in-place insert unsafe while a sorted array's append was safe, and it is
the generalisable part of this entry.

Removed: the class, its test, the two `@Disabled` BitSet probes, and the bitset
sections of `PerformanceBenchmark` and `DatastructuresBenchmark`.
`:datastructures:test` 807/0 after.

### The original report follows

The same defect as BUG 38, in the one structure that still had it. Not reachable
from Mezze — see the severity note below — which is the only reason it is filed
rather than fixed.

```java
MezzeBitSet base = MezzeBitSet.empty();
for (int i = 0; i < 50; i++) base = base.add(i);
MezzeBitSet derived = base.add(55);
base.contains(55);   // true. Must be false.
base.size();         // 50 — so the base is SELF-INCONSISTENT
```

`add` does `words[wordIndex] |= mask` while it still holds the ownership token
and hands the token to the result. `cardinality` is per-instance, so the base's
count does not move while its contents do.

### Why the Deque is SOUND and this is not — the useful part

`MezzeDeque` keeps its in-place writes and was probed at the same time: all five
of its cases pass. The difference is not care, it is addressability.

- A deque's reads are bounded by an explicit `[head, tail)` window.
  `pushBack` writes at `tail` and `pushFront` at `head - 1`, both OUTSIDE the
  base's window, which the base has no way to address. Its pops write nothing
  at all — they narrow the window, share the buffer and revoke ownership.
- A bitset has no window. `contains(i)` reads `words[i >>> 6]` for any `i`, so
  there is nowhere unobservable to write.

That is the same distinction that made the hash map's in-place insert unsafe
while a sorted array's append was safe: whether the structure's reads are
bounded away from the slot being written.

### The one-line fix is correct and was reverted

Removing the in-place branch — letting `add` always allocate — makes the two
tests above pass, and then `:datastructures:test` dies with **Java heap space**
before finishing the benchmarks. A bitset's words array is one long per 64 bits,
so cloning per `add` looked cheap, and at the scale a benchmark exercises it is
not: `DatastructuresBenchmark` builds a bitset by repeated `add` inside its
timing loop, and every one of those adds now allocates.

So this is the BUG 38 story again in miniature: the cheap fix is correct and
costs more than it looks, and the real fix is a structure that shares — words
in a small persistent trie, exactly as the Map and Set now do.

### SEVERITY: not reachable from Mezze

`MezzeBitSet` is referenced only by its own test and two benchmarks. No native
exposes it, no stdlib module mentions it, and no interpreter code constructs
it. So no Mezze program can observe this today, which is why it is filed OPEN
rather than fixed at the cost of the memory profile.

**It is also a deletion candidate** — an unwired data structure carrying a
soundness defect — but it is ~600 lines of deliberate work that may be staged
for a future `Set Int` representation, so that is a call for the maintainer
rather than a cleanup.

### Regression tests

`datastructures/src/test/java/.../bitset/OwnerTokenSoundnessTest.java`. Eight
tests: five for the Deque, which all pass and pin the property that makes it
sound, and three for the BitSet. Two of those are `@Disabled` against this
entry; the third — a base keeping a bit REMOVED from a derived set — passes,
because `remove` clones.

## BUG 40 — FIXED 2026-11-08: `MezzeSortedMap` and `MezzeSortedSet` were changed by inserting into them

The shape of BUG 38 and BUG 39 once more — a derivation observable in the value
it came FROM — in the two structures `OwnerTokenSoundnessTest` had not probed,
because that file went after the Deque and the BitSet and stopped there.

Nothing is shared in this reproduction. One map, one insert whose result is
thrown away, and the map is wrong afterwards:

```java
MezzeSortedMap<Integer, String> base = MezzeSortedMap.empty();
for (int i = 0; i <= 20; i += 2) base = base.put(i, "v" + i);  // 0,2,4,…,20

base.put(5, "v5");       // the RESULT IS DISCARDED
base.keys();             // [0, 2, 4, 5, 6, 8, 10, 12, 14, 16, 18]
                         // 5 is in a map it was never added to, and 20 is gone
```

`base.size()` still says 11, so the key that fell off the end of the window is
simply unreachable. `MezzeSortedSet.add` is the same, one array instead of two.

### Cause: a fast path that wrote inside its own read window

`putObject` carried two in-place paths, both guarded by
`isOwner() && length < keys.length`, and the guard is not what distinguishes
them:

```java
// (a) append — writes at index `length`
keys[length] = key;

// (b) middle insert — writes inside [insertPos, length)
System.arraycopy(keys, insertPos, keys, insertPos + 1, length - insertPos);
keys[insertPos] = key;
```

(a) is sound, and not by luck: every structure holding that array reads
`[0, length)` and so cannot ADDRESS index `length`. Only the map derived by the
append carries `length + 1`, and only it can see the slot. That is the same
argument that makes `MezzeDeque` sound under BUG 38 — a window, and writes
outside it.

(b) has no such defence. `[insertPos, length)` is exactly what the base reads,
so the base sees the shift. `isOwner()` was being read as "nobody else can
observe these contents", but `this` is somebody: the owner is a live value the
program can still hold, which in Mezze it always can, because
`let m2 = insert(m1, k, v)` leaves `m1` bound.

### SEVERITY: not reachable from Mezze

Every ordered operation enters through `SortedMapNatives`, which installs a
comparator before touching the map:

```java
map = map.withComparator(ElementComparator.of(cmpFn));
return map.putObject(key, value);
```

`ElementComparator.of` returns a NEW instance per call, so `withComparator`
never takes its `cmp == this.comparator` short circuit, and the map it returns
has no owner token. `isOwner()` is therefore false on every map `putObject`
ever sees from guest code, and neither in-place path can fire. Only a
host-level `put` chain — tests, and `fromMap` — reaches them.

So this was a defect in the Java API that no Mezze program could observe,
found while making the replace path share its keys array rather than copy it.

### Fix: the path is deleted, not guarded

(b) is gone. A middle insert allocates and copies, which is what a persistent
middle insert has to do. (a) stays, with the addressability argument written
above it so that re-adding a sibling that writes inside the window has to
argue with a comment first.

Two further things fell out of it:

- The guard on (a) now checks `length < values.length` as well as
  `length < keys.length`. It writes both arrays and only checked the capacity
  of one, which the replace path's keys-sharing makes reachable: that path
  leaves a map whose values array is exactly `length` while the keys array it
  shares is longer.
- The MUT layer on both classes is deleted — `copyToMutable`, `mutUpdate`,
  `mutUpdateObject`, `mutClearValues` on the map, `copyToMutable`,
  `getElementsInternal`, `mutSet`, `mutSwap` on the set. Nothing outside the
  two classes called any of them, and they are in-place writers inside the read
  window, which is the one thing array sharing cannot tolerate. Same finding as
  the 73 dead `MUT_*` ops, in a different place.

### Regression tests

`datastructures/src/test/java/.../sorted/SharedArraySoundnessTest.java`, ten
tests. The two that name this entry are `aMapIsNotChangedByInsertingIntoIt` and
`aSetIsNotChangedByAddingToIt`; both failed before the deletion at index 3 of
the key array, `expected: <6> but was: <5>`.

The premise is the hard part and the file says so: the in-place paths need a
structure that OWNS its arrays AND has spare capacity, and ANY read revokes
ownership. A test that touches the base before the write it is trying to catch
proves nothing while reading exactly like one that does — which is how the first
BUG 38 test passed vacuously at one entry. Nothing in the file calls `get` on a
base; `size`, `keys` and `getKeysInternal` are used because they do not revoke.

## BUG 41 — FIXED 2026-11-08, same day it was introduced: the ordered slices lost the program's `Ord`

A regression of my own, committed in `2a9c54f6a` and found three commits later.
Recorded because it shipped, and because the SHAPE of it is the useful part: it
was a dependency on a side effect, and nothing in 7 649 tests touched it.

```mezze
newtype Down = { v: Int }        # Ord is the REVERSE of the payload
impl Ord for Down where { lt = { it, r } -> dv { d = it } > dv { d = r }, … }

let m = sorted_map::insert { m = sorted_map::empty {}, k = Down.({ v = 1 }), v = 10 }
sorted_map::floor_key { m = m, k = Down.({ v = 4 }) }
# ClassCastException: MezzeRecord cannot be cast to java.lang.Comparable
```

Six operations threw: `floor_key`, `ceiling_key`, `range`, `head_map`,
`tail_map`, `sub_map`, plus `range`, `head_set` and `tail_set` on the Set. For a
key type that IS host-comparable they did not throw — they silently answered by
the host's ordering instead of the program's, which is the worse half.

### Cause: the comparator was installed by a side effect

Those natives take NO comparator argument. They search with the one STORED on
the map, and nothing ever set it deliberately — the old `insert` called
`__native_sorted_map_insert`, which did
`map.withComparator(ElementComparator.of(cmpFn))` before inserting, and the map
it returned carried the result. Every insert reinstalled it; the slices simply
found it there.

`2a9c54f6a` moved the search for `insert` into guest code, so `insert` stopped
going through that native. The arrays stayed correctly ordered — the guest
search is what orders them — but the comparator field was never written again,
and the only one a map could have was the natural-order lambda `empty {}` is
built with.

### Why no test caught it

Both halves of the suite were satisfied: the ORDER tests used `Int` keys, where
the host's ordering and the program's agree, and the custom-`Ord` tests used
`get`/`insert`/`contains_key`, which had already stopped needing the stored
comparator. No test combined a user `Ord` with a slice, so the one case that
distinguishes them did not exist.

Verified rather than argued: the same test file passes against the runtime at
`523138128` and fails six ways against `2a9c54f6a`, which is what makes it a
regression rather than a pre-existing hole.

### Fix: nothing stores a comparator any more

Putting the install back was the wrong repair — it was a hidden side effect, and
removing it was the point. A slice is INDEX ARITHMETIC over a search the guest
already does: `find_index` returns the index when the key is present and
`-(insertPos + 1)` when it is not, so the number of keys strictly BELOW a probe
and the number up to and INCLUDING it are each one expression over that, and all
nine operations are a pair of those numbers handed to one slicing native.

`take` and `drop` were part of the same defect and had to be rewritten too. They
rebuilt their result one `putObject` at a time, which paid a comparator search
per entry — so a sorted map keyed by a record threw from `take` however it was
reached, and the Set's version was worse still, rebuilding through
`MezzeSortedSet.empty()` with no comparator at all and so losing the ordering it
had been sliced from. Both are now the same single slice: two array copies of an
already-ordered run, and not one comparison.

### Regression tests

`interpreter/src/test/kotlin/.../stdlib/SortedOrderOpsOrdTest.kt`, 7 tests. A
`newtype` with a DESCENDING `Ord` probes both halves at once: it is not
host-comparable, so a wrong-comparator search throws rather than answering, and
its order disagrees with the natural one everywhere, so an answer computed the
wrong way cannot coincide with the right one. The first test establishes the
layout through `min_key`/`max_key`, which read index 0 and `size - 1` and use no
comparator, so a failure in the other six cannot be blamed on the insert path.

## BUG 42 — FIXED 2026-11-08: a compound fold body ran BEFORE the filter, so the filter tested the transformed element

```mezze
iter::range { start = 0, end = 10 }
  .filter { p = { x } -> x > 5 }
  .fold { init = 0, f = { acc, x } -> acc + x * x }
```

Returned **280**. The answer is **230** — `6² + 7² + 8² + 9²` — and writing the
square as an explicit `.map` returns 230, so the same pipeline gave two answers
depending on which spelling was used.

A silent wrong number out of a fused numeric pipeline, on the most ordinary
compound fold anyone writes.

### Cause

`FusedLongPipeline` has ONE map slot, and `classifyFolderBody` decomposes
`acc + x * x` into a fold op plus an ELEMENT TRANSFORM, which
`tryBuildFusedLongPipeline` injects into that slot when no explicit map stage
holds it. But the transform belongs to the SINK — in `acc + x * x` the square is
part of the fold, not a pipeline stage — so the filter must see the RAW element.

Stage order in the loop is decided by one flag:

```java
if (filterFirst && filterCmpOp >= 0) { ... }   // filter, then map
if (mapOp >= 0) v = flpOp(mapOp, v, ...);
if (!filterFirst && filterCmpOp >= 0) { ... }  // map, then filter
```

and `filterFirst` is only ever set inside the `MapInline` branch, by
`if (seenFilter) filterFirst = true`. With the transform injected there is no
explicit map stage, that branch never runs, `filterFirst` stays false — and the
filter lands AFTER the injected transform. It tested `x * x > 5`, true from
x = 3 rather than x = 6.

### Fix

One line, at the injection site: `if (filterCmpOp >= 0) filterFirst = true;`.
`filterFirst` means exactly "the filter goes before the map", which is the order
a sink-side transform needs, and it is false here precisely because the branch
that would have set it never ran.

### Why the existing tests missed it

`CompoundFoldFusionTest` already had "a compound fold over a filtered chain
keeps both stages", which is this shape — but its body is `acc + x * 2 - 1`,
THREE nodes, so it is emitted as an inline arithmetic TREE by the generic fused
loop and never reaches the slot. Only a TWO-node body takes the slot, and the
slot is where the order lives. The test asserted `"FusedLoop" in emitted`, which
is the generic loop, so it was passing while naming the right shape.

### Regression tests

`CompoundFoldFusionTest`, three added. A two-node body over a filtered chain
(230, against 280 for the wrong order — far apart, not adjacent); the
explicit-map spelling of the same pipeline, which takes a different route and so
states the answer independently of the path that computes it; and the same order
**sized past `SIMD_THRESHOLD`**.

That third one is required by what BUG-era work on this file already
established: `FlpSimd` is a THIRD site deciding stage order and only engages at
`VL * 4`, so an order bug living in the vector loops is CORRECT small and wrong
large — which is exactly how the earlier `filterFirst` defect behaved when both
vector pipelines took the flag and never read it. Its oracle is computed in
Kotlin, not by a second Mezze pipeline, because an equality between two Mezze
routes passes when both are wrong the same way. Removing the one-line fix fails
the small case AND the past-threshold case.

## BUG 43 — FIXED 2026-11-15: a built jar run without `jdk.incubator.vector` dies on a fused numeric pipeline

**CAUSE: the gate and the kernels were the same class.** Reading
`FlpSimd.AVAILABLE` LINKS `FlpSimd`, and linking VERIFIES its methods — and
`FlpSimd` also held `private static VectorMask<Long> sinkMask(LongVector v, ...)`.
So the vector types were resolved *before* the guard could be consulted, and the
program died at the very check that exists to protect it.

The old comment stated the assumption that failed, in as many words: "when false,
the Vector API classes in the lazy `Vectors` holder are never touched, so no
`NoClassDefFoundError` is thrown". **A holder defers a CONSTANT, not the
verification of the methods around it.** `SIMD_THRESHOLD` and `AVAILABLE` were
never the problem; the signatures beside them were.

**FIX:** split the class. `FlpSimd` keeps `AVAILABLE`, `SIMD_THRESHOLD` and two
delegating entry points, and NAMES NO VECTOR TYPE; every vector-typed member moved
to `FlpSimdKernels`, which is named only from inside a branch the gate has already
allowed. The whole public surface was 4 members, two of them primitive-signature
entry points, so no caller changed.

MEASURED both ways on `range.map{}.fold{}` built to a jar and run with no
`--add-modules`: `Error: java.lang.NoClassDefFoundError: jdk/incubator/vector/Vector`
before, `20000100000` after.

**GUARD: `FlpSimdGateIsVectorFreeTest`, asserted against the COMPILED CLASS** —
the gate's constant pool must not contain `jdk/incubator/vector`, plus a control
asserting the kernels' pool does. A behavioural test cannot catch this: the suite
runs WITH the module on the path, so every behavioural check passes either way.

### STILL UNGATED, and no failing case found: `datastructures`' `VectorOps`

`VectorOps` imports the API with no availability flag of its own, and
`DoubleSeqStorage.sumDouble` and friends call it unconditionally. Probed on the
current build — a 5000-element `xs.sum {}` in a jar with no `--add-modules`
returns `12497500` — so nothing links it on that path today. Left as a latent
risk rather than refactored speculatively: a gate there needs a scalar fallback
per entry point, which is real work and should follow a case that actually fails.

### The original report follows

```
$ java -Xmx4g -XX:+UseSerialGC --add-modules=jdk.internal.vm.ci -jar app.jar
Error: java.lang.NoClassDefFoundError: jdk/incubator/vector/Vector
```

on a program as small as

```mezze
iter::range { start = 0, end = n }
  .map { f = { x } -> x + 1 }
  .fold { init = 0, f = { acc, x } -> acc + x }
```

`FlpSimd.AVAILABLE` exists to make the vector pipelines optional, and
`SIMD_THRESHOLD` is `AVAILABLE ? Vectors.VL * 4 : Integer.MAX_VALUE` precisely so
that a runtime without the module takes the scalar loop. The guard does not hold:
something on the path still resolves `jdk.incubator.vector.Vector` eagerly, and
the program dies instead of running slower.

### Why it matters rather than being a curiosity

The launcher `mez build` writes always passes
`--add-modules=jdk.incubator.vector`, so the supported path is fine. But that
launcher is a shell script and the jar beside it is an ordinary jar — `java -jar`
on it is the obvious thing to do, and it is what any host that embeds the jar
will do. `project_boxing_elimination_blocked` already records `java -jar` being a
DIFFERENT configuration from the launcher for this exact reason; this says the
difference is not slower, it is fatal.

### Not a regression

Verified against two builds, one of them `9f6f56cf9` as committed: both fail
identically. Found while trying to use the module's absence as a way to attribute
a measurement to the vector path — which is also the workaround for anyone
needing it: there is none short of passing the module.

### Where to look

`FlpSimd`'s static initialisers and the `Vectors` holder class. A holder is the
standard idiom for making a capability lazy, so the eager resolution is likely
either a field type, a method signature on a non-lazy class, or a
`@TruffleBoundary` method whose descriptor mentions a vector type — note the
existing comment in `MezzeBytecodeRootNode` that BDSL `Uncached` node paths do
not respect `@TruffleBoundary`, which is how a similar reference reached the SVM
blocklist before.

## BUG 43 — FIXED 2026-11-17: a captured partial application never completes

### Fix

The guess below (merge order in the trampoline) was wrong. `add1 = add { a = 1 }`
carries `NumAdd`, so the MONOMORPHIZER cloned the thunk; the call site inside
`call`, rewritten to the clone's hash, was no longer in the compiler's #389
non-lambda-let set, so it was CallDirect'ed — and a thunk ignores its argument
and hands the partial back. Top level never went through mono, which is why it
worked there. Fix: a specialization of a thunk is registered as a thunk where
the specs are registered (`TypedASTCompiler`). Tests un-disabled in
`TrampolinePartialShapeCacheTest`, plus a recursive loop and a two-step partial;
all 3 fail without the fix.

### Original entry

A partial application called from inside ANOTHER FUNCTION returns a function
instead of completing. The arithmetic around it then fails with
`Cannot add Long and MezzeFunction`.

```
let add = { a, b } -> a + b
let add1 = add { a = 1 }
let call = { x } -> add1 { b = x }
call { x = 1 }                       # expected 2, raises instead
```

### What is and is not involved

Recursion is NOT involved — the shape above is a plain lambda, and a recursive
loop fails the same way. The same call AT TOP LEVEL works:
`(add1 { b = 1 }) + (add1 { b = 1 })` is 4. So the difference is being called
through a capture.

### Not a regression, and not the shape cache

Found while writing `TrampolinePartialShapeCacheTest` for the per-call shape
cache in `TrampolineRootNode`, and it fails identically with that cache
reverted — checked, because the cache touches exactly this code path.

### Where to look

`TrampolineRootNode.checkPartialApplication` decides completeness from the
INCOMING record. A `MezzeFunction.withPartialArgs` value carries the arguments
already supplied, so a call that completes one has to merge those in BEFORE the
completeness check; the capture path appears to check first and merge after, so
the second call looks partial again. Pinned as a disabled test with the minimal
shape in `TrampolinePartialShapeCacheTest`.


## BUG 44 — `sorted_set::union` silently loses elements when the element's `Ord` is hand-written

**FIXED 2026-11-13**, same day, in `MezzeSortedSet` plus a compiler route.
Found while surveying `sorted_set`, which had 46 operations and ZERO measured
numbers.

`union`, `intersect` and `difference` carry NO constraint — not `Ord 'a` —
while `insert`, `remove`, `contains` and `from_seq` all do. The set's ORDER
comes from a guest-side search using the author's `Ord`;
`SortedSetNatives.addAt` says so outright: it "takes no comparator because it
makes no comparison". But the three set operations merge NATIVELY through
`MezzeSortedSet.compareElements`, which opens:

    if (a instanceof Long la && b instanceof Long lb) return Long.compare(la, lb);

A `newtype R = Int` is a boxed Long at runtime. So a set BUILT descending by the
author's `Ord` is MERGED as if ascending by that fast path — and the operation
could not use the author's order even if it wanted to, having no constraint to
carry it.

REPRODUCED, not reasoned about. `newtype R = Int` with a descending `Ord`:

    a = from_seq [1,5,3]   ->  5, 3, 1     correct
    b = from_seq [2,6,4]   ->  6, 4, 2     correct
    union a b              ->  5, 3, 1, 6, 4, 2

That is neither order — it is CONCATENATION. The merge assumes both inputs are
ascending, exhausts the first, and appends the second.

**THE CONSEQUENCE IS SILENT DATA LOSS**, because the result violates the
invariant `contains` binary-searches on:

    size(union) = 6
    contains 1:yes  2:NO  3:yes  4:NO  5:yes  6:NO

Every element from the SECOND set is present and unreachable.

BLAST RADIUS: confined to types with a hand-written `Ord`. A plain `Int` set
unions correctly and every `contains` answers yes, because there the fast path
IS the author's order.

This is the BUG 10 family — a newtype is a primitive at runtime, so a
type-based fast path silently contradicts the order its author wrote.

THE FIX NEEDED NO API CHANGE, which the first reading of it got wrong. The set
ALREADY carries the author's order: `from_seq` threads a comparator built from
the element's `Ord`, and `MezzeSortedSet`'s own field comment says so. The
comparator was never missing — `compareElements` simply answered before asking
it. So the fix is two halves inside the implementation:

  1. The type-based fast paths are gated on the order actually BEING natural.
  2. The compiler hands `from_seq` no comparator at all when the element is
     `OrdKind.DIRECT`, so Int and Str sets are natural-ordered from the start.

HALF ONE ALONE WAS CORRECT AND UNSHIPPABLE: a Mezze set always supplies a
comparator — even for plain Int, where it IS natural order written as a guest
closure — so the gate turned the fast path off everywhere and cost **8.2x on
union, 9.9x on intersect**, measured. Half two restores it: union 1 363 400 ps
against 1 295 222 before the fix, intersect 830 270 against 1 039 625. No
measurable cost for correctness.

`naturalOrder` is remembered as the comparator AS SUPPLIED, not the effective
one, which is never null after construction — passing the effective comparator
to a derived set made every set derived from a natural-ordered one look custom
and lose the fast path for good.

Guarded by `SortedSetCustomOrdTest`: removing the gate fails four of its seven,
all three merges and the findability case. `MezzeSortedMap` was checked for the
same `instanceof` fast paths and has none.

Probe: scratchpad `ssprobe`; the shape is six lines of `from_seq` + `union` +
`contains`.


## BUG 45 — six more `sorted_set` natives rebuilt through a comparator-less set

**FIXED 2026-11-13** alongside BUG 44.

`SortedSetNatives.slice`'s own doc already named this failure mode: the set's
`take` and `drop` "rebuilt through `MezzeSortedSet.empty()` with NO comparator,
so the result lost the ordering it was sliced from". Those two were fixed and
the identical line survived in six siblings — `range`, `head_set`, `tail_set`,
`symmetric_difference`, `filter`, `partition`. All preserve the element type,
so each now inherits the source's order.

THREE OF THE SIX ARE DEAD NATIVES: `range`, `head_set` and `tail_set` are
registered in `NativeDispatch` and called from nowhere — the stdlib reaches
those shapes through the guest `find_index` + `slice` path instead, which is
why they were correct in practice. Fixed anyway, for the reason the
stage-classification catch-all exists: the next caller would hit it.

The inherited comparator is the one AS SUPPLIED, not `comparator()`, which is
never null after construction — rebuilding with the effective one marks the
result custom-ordered and forfeits the fast paths, the 8.2x BUG 44 measured.

Guarded by `SortedSetDerivedOrderTest`: reverting the six fails four of its
five.

TWO MORE OF THE SAME SHAPE, found by following the family rather than the
ratios, and fixed here:

  - `sorted_set::from_set` DECLARED `with Ord 'a` and never passed it on — the
    body called its native bare, which built the set with no comparator. Its
    sibling `from_list` has had the right shape all along, so this was the one
    never brought along. A declared constraint that is never used is worse than
    a missing one: it tells every reader the order is handled.
  - `set::to_sorted_set` said "(elements must be comparable)" in its DOC COMMENT
    and carried no constraint at all. The requirement was written for humans and
    not for the typechecker.

Both measured broken first — `1, 3, 5` with `contains` finding only the middle
element — and both correct after, in argument position as well as let-bound.
Guarded by two cases in `SortedSetOrderOperandTest`.

ONE SELF-INFLICTED BREAK ON THE WAY, worth recording because the fix for it is
now a test. Adding `from_list` to `ordNativeFastForm` made the compiler DROP its
`cmp` operand, but its dispatch read that field with `getFunction` rather than
`getFunctionOrNull` — so every Int set threw `Missing field 'cmp'` and four
suites went red. Every other entry in the table already read its operand
optionally; `from_list` was the one that did not, and it was only caught because
`from_list` happens to be well covered.

So `every native with a droppable order operand works on plain Ints` now
exercises all seven entries with a plain Int — the case where the operand IS
dropped — and a new entry whose field is not optional fails there immediately
rather than wherever that native is next used.

AND TWO IN `sorted_map`, which were KNOWN. `map_keys` and `invert` both declared
their constraint (`with Ord 'k2`, `with Ord 'v`) and neither passed it on: the
natives set `order = null` outright, with a comment reading "these fall back to
natural ordering and are therefore still primitive-only (tracked with the
sorted-container gap)". A deliberate deferral rather than an oversight, and cheap
to close only because the operand-dropping route now exists to keep plain-Int
keys fast. Measured broken first: `map_keys` into a descending newtype gave keys
`1, 3, 5` and a `get` that found one of three.

`sorted_map` ESCAPED THE REST OF THE FAMILY and the reason is worth keeping: it
has NO merge operations — no union, intersect or difference — so nothing
natively re-reads its array against a comparator. `sorted_set` broke because it
has four. A `sorted_map` built by `empty {}` + `insert` is therefore CORRECT,
which was predicted to be broken and measured not to be; that case is now a
test, recorded so the prediction is not made again.

TWO FOUND BY GREPPING FOR THE TELL, after the nine:

  - `SortedSetNatives.filterMap` TOOK a comparator and IGNORED it. Its stdlib
    signature carried `Ord 'b` and threaded one correctly; the native body still
    built the result through a bare `empty()`. Introduced in the `map` pass and
    caught one commit later by grepping, not by a test — nothing exercised
    `filter_map` with a custom `Ord`. A signature that accepts the order and
    discards it is worse than one that never asked: it reads as handled.
  - `SortedMapNatives.partition` rebuilt BOTH halves order-less. The key type is
    unchanged, so it inherits the source's. Note it inherits `comparator()`, the
    EFFECTIVE one, where `sorted_set` had to inherit the one AS SUPPLIED — the
    map has no instanceof fast paths, so there is no natural-order flag to
    preserve. Same-looking fix, opposite choice, for a container-specific reason.

FOUR CONVERSIONS INTO a sorted container, FIXED: `seq::to_sorted_set`,
`seq::to_sorted_map`, `deque::to_sorted_set`, `deque::to_sorted_map`. All four
built through a bare `empty()` and none declared an `Ord` — `set::to_sorted_set`'s
defect in four more places. Measured broken: `1, 3, 5` for a descending newtype,
`contains` finding one element of three.

AND A SECOND, DIFFERENT BUG IN ONE OF THEM, which is the only CRASH in this
family. `SeqNatives.toSortedSet` called

    result = result.add((Comparable) seq.get(i));

`add(A)` is UNBOUNDED and delegates straight to `addObject`, so the cast bought
nothing — and it reintroduced at the call site the very checkcast
`MezzeSortedSet`'s class comment records removing: "ClassCastException for any
Mezze record or variant, so a sorted set of user values could not even be
iterated". A fix to the container's type parameter, undone by one of its
callers. Confirmed by running it:

    ClassCastException: MezzeRecord cannot be cast to java.lang.Comparable

IT SURVIVED BECAUSE OF WHAT THE OTHER TESTS USED: a `newtype` over Int is a
boxed Long, which IS `Comparable`, so only record and variant elements ever
crashed — and nothing converted those. The probe that found the ordering bug
used a newtype over Int and sailed straight past this one.

Guarded by `SortedConversionOrderTest`; reverting either defect fails three of
its five.

SO THE FAMILY HAS THREE DISTINCT FORMS, all one root cause — a container
deciding something about element types that only the element's own instances can
answer: a type-based shortcut (BUG 44's fast path), an unthreaded or merely
declared constraint (most of BUG 45), and a reintroduced checkcast (this).

THE RUNNING COUNT OF THIS ONE MISTAKE, in a single session: `seq::sort`,
`list::sort`, `sorted_set`'s fast path (BUG 44), its six comparator-less
rebuilds, `from_set`, `set::to_sorted_set`, and `sorted_map`'s `map_keys` and `invert`.
NINE places where a type-based shortcut or an unthreaded constraint silently
disagreed with a hand-written `Ord`. Worth more as a pattern than as nine fixes:
the tell is a native that decides an ORDER without being handed one.

## BUG 46 — FIXED: a set's or sorted set's `map` was absorbed as a flat map stage

**FIXED 2026-11-13.** `ChainCanonicalizer.tryPeelIterMap` peeled
`sorted_set::map` as an ordinary map stage. A map stage emits elements in
SOURCE order; a sorted container's `map` RE-SORTS, because the result's
elements are `'b` and it is handed `'b`'s comparator to build a new container
under. So the source's ordering was silently substituted for the target's.

`ownsItsOrdering` in that same file already says exactly this —

> "the container keeps an ordering INSIDE the data structure ... Any rewrite
> that reaches such a container's elements through `to_seq` loses that
> comparator, so ordering-dependent sinks must not fuse over one"

— and was consulted by the MIN and MAX sinks only. The same reasoning forbids
the map stage, and the fix is that one call. Refusing declines the chain to the
native call, which is what the expression means. THIRD TIME TODAY a guard
existed and one site did not consult it: `MezzeSet.storage()` for BUG 47 and
`seqElementType` for the `nonemptylist::sort` upgrade were the others.

**AND THE SAME DEFECT IN A HASH SET**, found by asking what else that reasoning
covers rather than by a second report. A `Set`'s `map` RE-BUCKETS: two sources
that map to one value become one element. Absorbed as a flat map stage it stops
collapsing at all —

    set::size { s = set::map { s = from_seq [2, 3], f = { val } -> 7 } }
        fused -> 2,  for a set that holds ONE element

so the predicate is about element IDENTITY, not ordering: a sorted set re-sorts
by `'b`'s comparator, a set re-buckets by `'b`'s equality, and a stage does
neither. `mapRebuildsUnderOwnIdentity` covers both; `ownsItsOrdering` keeps its
narrower meaning for the MIN and MAX sinks, which care about order alone.

ONE WASTED RUN, worth recording: `MEZZE_CHAIN_CANONICALIZE` is read at COMPILE
time, so setting it only at run time against an already-built jar proves
nothing. The earlier test worked because the suite compiles its source at test
time.

**EVERY EARLIER DIAGNOSIS OF THIS BUG WAS WRONG, including the heading it was
filed under.** It was filed as a dictionary-arrival bug, "does not arrive in
argument position". It is not a dictionary bug at all:

  - The COMPARATOR THAT ARRIVES IS CORRECT. Asking the native to call the
    comparator it had been handed — `cmpFn(1, 3) = 1` for a descending target —
    showed the right instance arriving while the RESULT was still wrong. That
    single measurement, which should have been the first one, invalidated the
    whole dictionary line of investigation.
  - The in-function call NEVER REACHED `SortedSetNatives.map`. Only one of
    three map calls logged there: the top-level one, the only one that worked.
  - `MEZZE_CHAIN_CANONICALIZE=0` fixed it, which named fusion as the cause in
    one run.

Four dictionary mechanisms were eliminated before that, each by instrumenting
it and watching it not fire: the D-1 collapse, `abilityOpDictSlot`'s `VAR_SEP`
prefix scan, `injectDictFields`' concrete-type fallback, and
`specEvidenceOpHash`'s ordering. All four were irrelevant. The lesson is the
order of questions: ASK WHETHER THE VALUE ARRIVING IS WRONG BEFORE ASKING WHY
IT WAS CHOSEN WRONGLY.

**ALSO CORRECTED:** the filed claim that a let-BOUND map keeps the order and
only argument position loses it. The saving condition was being a TOP-LEVEL
EXPRESSION — inside a function every shape failed, so a built program lost the
order everywhere, because everything there sits under `main`. The suite only
ever saw the working shape because its sources are top-level expressions.

`Bug46TargetOrderTest` now asserts the CORRECT order in both directions
(descending source to ascending target and the reverse), which is what pins the
fix: before it, the result followed the source either way.

### The original entry, kept for its narrowing work


**RE-CHARACTERISED 2026-11-13**, same day it was filed. The original heading
said "does not arrive in argument position" and the original entry said a
let-BOUND map keeps the target order. BOTH ARE WRONG, and the entry is kept
below with this correction on top because the wrong version had a test pinning
it.

MEASURED across four shapes:

    top-level, bound          [5, 3, 1]   correct
    top-level, argument pos   [1, 3, 5]
    inside a function, bound  [1, 3, 5]
    inside a function, arg    [1, 3, 5]

The saving condition is being a TOP-LEVEL EXPRESSION, not being bound.
Annotating the binding (`let m: SortedSet R = ...`) or the lambda's return does
not help. **A BUILT PROGRAM LOSES THE ORDER IN EVERY SHAPE**, because
everything there sits inside `main` — which is why this looked narrower than it
is: the test suite's sources are top-level expressions and a real program's
never are.

**IT IS NOT "NATURAL ORDER".** Reading `1, 3, 5` as natural was a coincidence
of the source being Int. With a DESCENDING source and an ASCENDING target the
result is descending; with the directions swapped it is ascending. It follows
the SOURCE both times, so `with Ord 'b` is being discharged with the `Ord 'a`
dictionary.

**TWO MECHANISMS RULED OUT BY EXPERIMENT:**

  - NOT the D-1 collapse (a top-level `let` under a constraint collapsing the
    variable onto the one type with a hand-written impl). Adding a SECOND type
    with its own hand-written `Ord` leaves the top-level case correct, so it
    genuinely resolves the target there.
  - NOT the `VAR_SEP` prefix scan in `abilityOpDictSlot`, which would hand back
    another variable's slot. Instrumented, it never fires for `lt`/`le`/`gt`/`ge`
    here: the comparator closure lives in the STDLIB and was compiled with it,
    so what varies is the dictionary the CALLER passes at the call site. That is
    where to look next.

**FOUR MECHANISMS ELIMINATED, each by instrumenting the suspect and watching it
not fire.** Recorded because each looked right from the source:

  1. **The D-1 collapse** — a top-level `let` collapsing the variable onto the
     one type with a hand-written impl. Adding a SECOND type with its own
     hand-written `Ord` leaves the top-level case correct, so it genuinely
     resolves the target there.
  2. **`abilityOpDictSlot`'s `VAR_SEP` prefix scan**, which returns the first
     slot matching `lt$…` regardless of type variable. Instrumented: never
     fires for `lt`/`le`/`gt`/`ge` here.
  3. **`injectDictFields`' concrete-type fallback.** Its own comment says
     element types are collected BEFORE container types and
     `resolveOpHashFromConcreteTypes` returns the first match — which for
     `map { s = <SortedSet R>, … }` would be `R`, the source. Instrumented: of
     1759 resolutions for `lt`, EVERY one is stdlib compilation with generic
     types, `constraintTypes=[]` and `varBindings={}`. The user's call site does
     not pass through here at all.
  4. **`specEvidenceOpHash`'s ordering**, which returns the first recorded impl
     matching the op name and would pick between `Ord R` and `Ord Q` by
     position. Never called for `lt`.

**THE STRUCTURAL FINDING, and the best lead.** The per-var dictionary path —
the branch that exists precisely to tell `Ord 'a` from `Ord 'b` — is DEAD for
this shape: `keyVar` is null for every `lt` resolution observed. A per-var key
is minted only for a RECEIVER-LESS ability op called BY NAME
(`BindingRef.AbilityOp`, via `MagicParams.dictKey(op, typeVar, ability)`), and
the comparator is written `a < b`, an OPERATOR. So an operator-derived
constraint never carries its type variable, and two `Ord` constraints in one
scope have nothing to tell them apart.

Whoever takes this next should NOT start by reading more resolution sites —
four plausible ones are eliminated above. Start by tracing where the `lt` the
comparator actually calls is bound for ONE failing call, since none of the
usual suppliers serve it.

`Bug46TargetOrderTest` pins all of this, asserting the broken behaviour on
purpose in both directions. The older `SortedSetOrderOperandTest` case that
reads "a let-bound map keeps the target order" is TRUE ONLY AT TOP LEVEL and
now says so.

### The original entry, kept for its narrowing work



**OPEN.** Found 2026-11-13 while fixing BUG 44's construction half.

`sorted_set::map` now carries `with Ord 'b` and threads a comparator, because
its result's elements are `'b` and the source's order says nothing about them.
That fix HOLDS when the result is bound:

    let mapped = sorted_set::map { s = <Int set>, f = { val } -> R.(val) }
    ints { s = mapped }                     ->  5, 3, 1    correct

and FAILS when the identical expression sits in argument position:

    ints { s = sorted_set::map { s = <Int set>, f = { val } -> R.(val) } }
                                            ->  1, 3, 5    naturally ordered

The comparator IS threaded — the signature carries `Ord 'b` and the stdlib
passes it. What does not arrive is the `Ord 'b` DICTIONARY, so the comparator
built is the wrong one. This is the dictionary-plumbing family, not the
ordering fix.

NARROWED, by the sibling fixes landing in the same pass: `sorted_set::from_set`
and `set::to_sorted_set` had the same missing-order defect and BOTH work in
argument position once their comparator is threaded. The difference is where the
type comes from — their `'a` is the INPUT's element type, already known, while
`map`'s `'b` is inferred from the LAMBDA'S RETURN. So this is not "argument
position" in general; it is the target type of a mapping function not being
resolved by the time the dictionary is chosen.

RULED OUT, each by experiment rather than reasoning:

  - NOT the compiler's operand-dropping rewrite. Removing `map` from
    `ordNativeFastForm` changes nothing. (It is removed anyway: `expr.type`
    is not reliable for `map` in that position, so upgrading there would be
    guessing — see the note in that table.)
  - NOT test isolation. It fails run alone, so it is not the static
    TypeChecker.

CONSEQUENCE: a mapped set in argument position is naturally ordered while
`contains` searches it by the target's `Ord`, so its own elements can be
invisible — BUG 44's shape, reached through `map`.

`SortedSetOrderOperandTest` asserts the BROKEN result on purpose, named
`... still loses the target order — BUG 46`, so whoever fixes the dictionary
arrival is told by a failing test that this improved and the two map cases
should be folded together.

## BUG 47 — `set::union` and `map::merge` collapsed by representation, not by the author's `Eq`

**FIXED** 2026-11-13, found by sweep rather than by a report.

A hash set or map stores no equivalence of its own — it is a trie keyed on the
compiler's hashing — EXCEPT when built through the evidence route, which gives
it an `EvidenceSetStorage` / `EvidenceMapStorage`. That storage's own comment
says a collection with evidence KEEPS it.

Both merges reached that storage and threw it away. `MezzeSet.addAll` and
`MezzeMap.putAll` copy both sides into arrays and rebuild through the
STRUCTURAL `fromElements` / `fromEntries`, so two elements a hand-written `Eq`
calls equal stayed apart:

    {class 1, class 2} union {class 1, class 3}   ->  4 elements, want 3

`MezzeSet.storage()` exists to be asked this exact question before a rebuild —
its javadoc says so in as many words — and neither merge asked.

**WHY IT SURVIVED.** `contains` and `get` take their evidence from the CALL
SITE, not from the collection. So the merged result still answered correctly
for a differently-spelled member, every probe OF THE RESULT looked right, and
only the SIZE of what the merge collapsed gave it away. Any test written
against `contains` would have passed.

**WHY ONLY THESE TWO.** Ten set operations declare `with Eq 'a` and thread
nothing to their natives, and NINE of them are correct: `intersection`,
`difference`, `is_subset`, `is_superset`, `is_disjoint`, `equals`,
`insert_all`, `remove_all` and `symmetric_difference` each return a subset of
ONE side, and never have to collapse two elements that came from different
sides. Union and merge are the operations that do. A reading of the signatures
cannot separate those cases; the probe could.

**THE METHOD**, which is the reusable part: give a newtype an `Eq` and `Hash`
deliberately COARSER than its representation — here equal by tens, so 10, 11
and 19 are one element — and ask every operation a question whose answer
differs under the two equalities. Parity was tried first and is too coarse:
two classes cannot produce a PARTIAL result, and a partial result is what
reaches the rebuild path in `intersect` and `difference`.

A first reading blamed the result for losing its evidence. The probe disproved
that — the union result still recognised a differently-spelled member — and
localised it to the merge itself.

**THE SWEEP IS CLOSED.** The method was then run over every container that
takes an instance, and this was the only defect in any of them:

| container | probed with | result |
|---|---|---|
| `set` | Eq coarser than representation (by tens) | **union wrong**, nine others correct |
| `map` | the same | **merge wrong** |
| `sorted_set` | a DESCENDING `Ord` | clean — add, remove, union, difference, take, drop, head_set, tail_set, filter, and each result re-probed by adding to it |
| `sorted_map` | the same | clean — insert, remove, and both compositions |
| `deque` | the same | clean — sort, min, max, contains, index_of, to_sorted_set |
| `seq`, `list`, `nonemptylist` | fixed earlier the same day, with tests |

The sorted containers are clean because the comparator rides on the CONTAINER
and every slice inherits it; the hash containers needed the instance per
operation, and only the two that collapse ACROSS sides could get it wrong.

For the four other rebuild sites in `MezzeSet` — intersect, difference, map,
filter — the right question is not `contains` (which answers from the call
site's evidence whatever the storage holds) but whether INSERTING a
differently-spelled member into the result grows it. Asked that way they are
correct, and for a reason: each returns a subset of ONE side, whose elements
were already collapsed when that side was built.

Related: BUG 44 (a type-based fast path overriding the element's own `Ord`) and
BUG 45 (a constraint declared and never threaded). Same family, third form:
a REBUILD that drops the instance the collection was carrying.

## BUG 48 — the top-level re-solve read its failures and threw its answers away

**FIXED** 2026-11-14. Pinned by `MergeKeepsElementInstanceTest`'s
`set filter_map at top level collapses by the target's Eq`, which asserted the
BROKEN answer (2) while this was open and asserts 1 now. Verified by disabling
the one changed line: that test, and only that test, goes red with
`expected: <1> but was: <2>`.

`set::filter_map` declares `with Eq 'b, Hash 'b`. It worked INSIDE A FUNCTION
and, for a BARE TOP-LEVEL EXPRESSION, built the result set under STRUCTURAL
identity — so two elements P's own `Eq` calls equal survived as two.

**THE CAUSE.** `ConstraintGenerator`'s `ParsedTopLevelExpr` branch re-solves the
expression's FULL constraint set. Its own comment says why it must: the global
solve strips `HasConstructor`/`HasField` before its ability check, so a variable
those constraints pin is never pinned there. It then read only
`SolveResult.Failure` — keeping the ability, unknown-constructor and
field-not-found diagnostics — and dropped the `Success` substitution on the
floor. That solve is the only one that binds `'b` for a callback whose body
RETURNS a constructor (`{ val } -> Some { val = P.(val) }`), because `'b` lives
inside `Option 'b` and only the stripped `HasConstructor` reaches it. So `'b`
reached emit still open, `resolvedCallSiteArrows` discarded the per-site arrow
as unresolved (`holdsTypeVar`), mono seeded no spec, `specAbilityImpls` was
empty, and `evidenceNativeCall` correctly declined — leaving the plain
structural native.

The fix is one line beside the structural solve that already does exactly this,
composing into `perBindingSubstitution`. Safe because TypeVar ids are globally
unique and that substitution is the LOWER-precedence side of the merge in
`TypeChecker` (`solveResult.compose(perBindingSubstitution)` keeps the
receiver's mappings), so the global solve stays authoritative wherever the two
meet and this only ADDS bindings for variables it left open — the same argument
`implOpSubstitution` is composed under, three lines further down.

This is the FOURTH instance of one top-level-vs-bound asymmetry in that single
block (abilities, unknown constructor, missing field, and now this), and the
first where the asymmetry produced silently WRONG CODE rather than a missing
diagnostic.

**WHAT THE FIRST DIAGNOSIS GOT WRONG, so the eliminations are not re-walked.**
It read the nesting as the cause — "the monomorphizer records nothing when the
constrained variable appears only NESTED inside another constructor" — and
located the fix in `MonoDriver.resolveAbilityConstraintsOf`'s positional
`nameToConcrete`. The nesting is real and the guard quoted there IS correct, but
the solver already binds `'b` through the nested payload. The decisive probe: a
newtype with NO `Eq` impl, in exactly this top-level shape, is REJECTED with
V0402 `Q does not implement 'Eq'`. A vacuously-discharged constraint cannot
reject anything, so `'b` was solved all along — the binding simply never left
that discarded substitution. One cheap experiment ("does the check still bite?")
settled what four rounds of reading the monomorphizer could not.

Also eliminated and still true: no dictionary-site supplier fires for this call
(`injectDictFields`' per-var branch — `keyVar` is null for callback-derived
constraints — its concrete-types fallback, and `abilityOpDictSlot`), and
re-spelling it as `from_seq { xs = collect_seq { set, f } }` does not help.

**SCOPE.** A bare top-level expression is a test-harness/`eval` shape — a real
program sits under `main` and always took the working path — so no shipped
program was affected. The defect was in the typechecker, not in the containers,
and the fix makes both paths agree.

## BUG 49 — FIXED: an impl operation could bind a parameter name the ability never declares

**FIXED** 2026-11-14, found by making the mistake. Pinned by
`ImplOpParamNamesTest` (8 tests; disabling the one new check turns exactly the 5
rejection tests red and leaves the 3 acceptance tests green).

`Eq.eq` is declared `{ it: 'a, r: 'a } -> Bool`. This was ACCEPTED:

    impl Eq for P where {
      eq  = { it, other } -> cls { v = it } == cls { v = other },
      neq = { it, other } -> …,
    }

`mez check` printed "Check passed". `mez build` produced a binary. It ran. And
`set::size` over two P values that P's own `eq` calls equal printed **2**.
Arguments are records matched BY NAME, so the op was handed `{it, r}`, the
unsatisfied `other` left it a PARTIAL APPLICATION instead of a Bool, and the
container compared the resulting `MezzeFunction`s. The one shape that reported
anything at all was `ClassCastException: MezzeFunction cannot be cast to
Boolean`. Meanwhile an explicit `Eq.eq { it = …, other = … }` call WAS rejected
("record fields don't match: missing 'r'; unexpected 'other'") — so the impl was
being held to a signature nothing could call.

**THE CAUSE, a fallback.** `AbilityValidator.validateOperationSignatures` reads

    val actualParamType = implOp.paramType ?: expectedParamType

An un-annotated impl op has no `paramType`, so it ADOPTS the declaration's — and
then unifying the two is vacuous. The names the lambda actually binds were never
compared with anything. The signature check could not fail for the one input
that was wrong.

**THE FIX.** Compare the lambda's bound names against the ability op's declared
record, before that adoption. Only UNKNOWN names are refused: binding FEWER than
declared is legitimate (ignoring a parameter), `{ it, ... }` keeps its spread,
and `it` is EXEMPT because the declaration is not what supplies it —
`Keywords.IT` is the implicit receiver and `x.method {…}` desugars into
`method({it = x, …})`. That last exemption is not a guess: without it
`UndeterminedClassArgTest`'s five tests over `ability Into2 'b for 'a where {
conv2: {} -> 'b }` with `impl … { conv2 = { it } -> … }` go red, which is how it
was found. New code V0422, with the offending name under the caret.

**THE SWEEP, closed negative.** `?: expected`-shaped adoption occurs at exactly
two places, both in this one function, and the RETURN side is sound: `implOp
.returnType ?: expectedReturnType` adopts the declared return and the BODY is
then checked against it, which is ordinary bidirectional checking. Probed rather
than argued — `eq = { it, r } -> un { v = it } / 10` (an Int where Bool belongs)
is rejected with T0201 under the caret. The parameter side had no equivalent
check because the names a lambda binds are its only evidence, and nothing read
them.

**HOW IT WAS FOUND, worth keeping.** Not by auditing the validator — by writing
the bug while building a probe for something else, reading `size=2` where the
written `Eq` said 1, and chasing MY OWN wrong answer instead of assuming the
probe was fine. The stdlib's 158 files and 1858 functions compile unchanged
under the new check, so nothing in-tree depended on the hole.

## BUG 50 — three more containers decided equality they were never handed; `group_by` still does

**THREE FIXED, THREE OPEN-AND-MEASURED**, 2026-11-14. Same family as BUG 44/45/47
and found the way the perf log says to find things: by reading the module, not by
reading a ratio. The signature sweep is one grep — every evidence-dependent
operation in every collection module, keeping the ones with no `with` clause —
and it took four minutes.

| operation | declared | got | should be | state |
|---|---|---|---|---|
| `deque::unique` | NOTHING | 2 | 1 | FIXED |
| `map::invert` | NOTHING | 2 | 1 | FIXED |
| `sorted_map::to_map` | NOTHING | 2 | 1 | FIXED |
| `seq::group_by` | NOTHING | 2 | 1 | FIXED 2026-11-17 |
| `list::group_by` | NOTHING | 2 | 1 | FIXED 2026-11-17 |
| `set::group_by` | NOTHING | — | — | FIXED 2026-11-17 |
| `map::group_by_value` | NOTHING | 4 | 2 | FIXED 2026-11-17 (found by the same grep: keyed by the VALUE) |

Measured with a newtype `P` whose `Eq`/`Hash` bucket by `un/10`, so `P.(10)` and
`P.(11)` are ONE element/key. Every row above must answer 1.

**EACH ONE IS THE SIBLING TELL.** `deque::unique` was the only
evidence-dependent operation in its own module declaring nothing, while
`list::unique` and `seq::unique` both already carried `Eq`/`Hash` — the identical
fix, already written twice. `sorted_map::to_map` sits ONE LINE BELOW
`sorted_map::from_map`, which always carried its `Ord`. `map::invert`'s own
comment documents "duplicate values keep one arbitrary key" — behaviour it never
reached for such a type, because the duplicates were never recognised.

**THE MECHANISM, read at the source in every case.** A Java collection keyed by
the raw value:

  - `DequeNatives.unique` — `java.util.LinkedHashSet<Object>`
  - `MapNatives.invert` — `MezzeMap.fromEntries(values, keys, size)`
  - `SortedMapNatives.toMap` — a bare `MezzeMap.empty()` and `putObject`
  - `SeqNatives.groupBy` — `LinkedHashMap<Object, ArrayList>.computeIfAbsent(key, …)`

All four bucket by Java `hashCode`/`equals`, so two values a hand-written `Eq`
calls equal never land in the same bucket to be compared, and both survive.

**WHY `invert` NEEDS THE VALUE'S EVIDENCE, not the key's.** Inverting keys the
result BY the old values, so the pair that matters is `Eq 'v, Hash 'v`. That is
the one in this family whose constraint is not on the obvious type parameter, and
the reason to state it here rather than leave it to be re-derived.

**WHY `sorted_map::to_map` IS NOT COVERED BY `Ord`.** It LEAVES a
comparator-ordered container for a HASHED one, so the key's own equality becomes
the question and the comparator stops being it. The probe makes the two visible
at once: the sorted map correctly still holds 2 under a deliberately finer raw
`Ord`, and the hash map it converts to must hold 1.

**`group_by` FIXED 2026-11-17.** `with Eq 'k, Hash 'k` on the key (`parallel::group_by`
wraps `seq::group_by`, so it needed the constraint too — the whole gate went red
when it did not), four `evidenceNativeForm` rows, and one shared
`SeqNatives.groupKeysWithEvidence` that buckets by the author's hash/eq keeping
first-seen order; each container wraps the groups in its own shape. Tests:
`GroupByEvidenceTest` (all four fail without the routing).

The note as it stood: **`group_by` IS LEFT OPEN ON PURPOSE.** It is the same mechanical fix a fourth,
fifth and sixth time, but it needs a keyed accumulation under the author's
hash/eq that preserves INSERTION ORDER (what `LinkedHashMap` was providing), in
three classes with three different result shapes (`[{key, values: [..]}]`,
`List {key, values: List}`, `List {key, values: Set}`). Stacking three more
unverified changes while the machine could not run a gate was the wrong trade;
the measurement is recorded so the next session starts from the answer rather
than the search. The constraint to add is `Eq 'k, Hash 'k` on the KEY FUNCTION's
return.


### BOTH FIXED 2026-11-15 — and BUG 42's first half alone was worse than the bug

**BUG 43** was one missing constraint. `tryGenerateStaticAbilityOpCall` equates
the argument record with the operation's parameter type, which DOES bind the
receiver (hence V0402 on a wrong one), and then emitted no
`AssociatedTypeResolution`. The impl was selected and never asked what its
`having` bindings ARE. It now emits one, with the ability's full positional
tuple, exactly as the receiver-taking path does:

    Receives.receive { target = Red, msg = Flip }   ## was `'a`, now Light
    Receives.receive { target = Red, msg = 5 }      ## was accepted, now refused

One wart recorded rather than hidden: the mismatch reports T0215 ("nothing here
determines that type") instead of T0201 ("expected LightMsg but got Int"),
because the bad argument breaks the solve before the receiver binds, so the
undetermined-type check reports first. The REFUSAL is right; the message is
worth improving.

**BUG 42** needed two changes, and shipping the first alone would have been a
regression:

1. V0417's `allowedTypeVars` widened to an operation's OWN type variables, read
   off the ABILITY's declaration — so an impl inventing a name the contract
   never offered is still refused (pinned), which is what keeps a typo from
   becoming a new quantified parameter.
2. `obligationDispatchTypes` now harvests bindings from the ARGUMENTS as well as
   the return. With only (1), dispatch was SILENTLY WRONG:

       s.wrap { x = s }   ## 101   (Show Src = 100)
       s.wrap { x = o }   ## 101   <- must be 201 (Show Other = 200)

   `wrap` returns `Int`, so the return harvested nothing, the obligation
   dispatched nothing, and resolution fell to the flattened receiver/argument
   pile — which starts with the RECEIVER. Verified both ways: `[101, 101]`
   without the fix, `[101, 201]` with it (`GenericAbilityOpRuntimeTest`).

**T0301 was NOT relaxed, and that is deliberate.** Its own comment records why:
a variable bound by nothing is a "magic tyvar" generalized per call — the
pattern that bit codec's `Encode … Result 'out`. An operation introduces its own
variable through a per-op `with` constraint, which is one of the three spellings
T0301's message already names, and that is the form now supported end to end.
Without a constraint the parameter is opaque anyway.

So the planned-features doc's prediction — "the cost is all in mono" — was
WRONG. The dict-passing path that the stdlib's `Decode` constraints already use
carries an operation's own variables too; what was missing was the binding
SOURCE, not the machinery. No `Monomorphizer`/`MonoDriver` change was needed.

Gates for both: compileStdlib --rerun-tasks, :typechecker:test 5366,
:interpreter:test 8118, zero real failures. Spec: `QualifiedAbilityCallSpecTest`
(5 cases, both bugs and both guards) and `GenericAbilityOpRuntimeTest` (the
dispatch, which only running can tell apart).

## BUG 44 — FIXED: `resume` and `abort` shared one type variable

Found 2026-11-15 by MERGING the type-soundness and perf branches, and findable
no other way: it needs the perf branch's explicit `resume { val = X }` form
(f8a783733) to meet the type-soundness branch's abort-payload check.

```mezze
effect Ask where { ask: {} -> Str <Ask> }
impl Ask for Fixed where { ask = {} -> resume { val = "hi" } }
let go = { i, acc } -> if i <= 0 then acc else go { i = i - 1, acc = acc + str::size { s = Ask.ask {} } }
perform Fixed in go { i = 1000, acc = 0 }
## -> Performer 'Fixed' aborts with Str, but this `perform` block is used as Int
```

Nothing aborts in that program. `EffectHandlerBindings` typed the two as

    resume : { val: opReturn }     -> performReturn      <- WRONG
    abort  : { val: performReturn } -> 'never

so a handler whose TAIL is `resume { val = … }` has body type `performReturn`,
which the op's declared return then pins — unifying the perform BLOCK's type
with the OP's return type. `checkAbortPayloads` reads that same variable and
reports an abort that was never written.

RESUME IS IDENTITY. It hands the payload back AT THE THROW SITE and the handler
body continues, so the call evaluates to the payload — the op's return type —
and says nothing about what the block yields. `abort` is the one that decides
the block, and it keeps `performReturn`. Fixed by returning `opReturn`.

The suite pins the identity both ways: `resume { val = X }` must mean exactly
`X` (13 cases in `ResumeFallThroughSemanticsTest`), and V0503 still refuses a
`resume` whose result is used further in the handler — a DECISION, reaffirmed by
the author during the merge, because the work after a `resume` runs BEFORE the
resumed computation. That case is now a refusal test rather than a contradiction.

WHY IT MATTERS BEYOND ITSELF: two branches each held half of this. The perf side
had a form the type side had never typed; the type side had a check the perf side
had never run. Three more collisions came out of the same merge — two
implementations of BUG 40's tuple, `V0422` minted twice for different rules, and
two diagnostics for the impl-param rule. None was textual drift; all four were
the same problem solved twice or a gap only the pair could show.

## BUG 45 — FIXED 2026-11-15: a spread's result wore the source's ROW

Found while landing the author's rule that **a row is not carried forward**. Three
versions of `{ ...r, x = … }` existed, each wrong in a different direction, and
the point of this entry is that the middle one looked like the fix.

| the result was | what it did |
|---|---|
| a record built from the OVERRIDES | dropped every other field: `{ ...st, i = st.i - 1 }` read `{ i: Int }` and lost `acc` (#335) |
| opened on a row shared with the source | carried the row onto the RESULT, where it answered for fields nobody wrote (#403 pinned it open ON PURPOSE, to accept a wider caller) |
| **the source's own type** | correct, and it is just spec 11.8: a spread UPDATES, so it produces the shape it was handed |

The second was the state on trunk, and `#403`'s comment states the reason in as
many words: "without this, closing `r`'s tail would reject a caller passing a
record wider than the explicit override fields." Accepting a wider caller through
a spread IS the carried row. Once the rule says rows are not carried, that reason
is not a reason, and both the pinning and the shared tail go.

### What makes it liveable, and it is not the override list

    let go = { st } -> if st.i <= 0 then st.acc else go { st = { ...st, i = st.i - 1 } }
    go { st = { i = 4, acc = 7 } }

`i` is the only override and `acc` still has to be in `st`. It is, because
**the body READS it** — an unresolved source's field set comes from its uses, and
an override is just one more use. So the overrides are asked for with one
`HasField` each rather than unified against a record built from them, which grows
the source without claiming what else it has, and the call site closes it:
`go : { st: { i: Int, acc: 'a } } -> 'a`. Exact, closed, no row.

I first read the field set off the override list, concluded `acc` could only
survive by carrying the row, and told the author the rule needed real record-row
unification (#268 Stage 2). It needed nothing of the kind. **When a field seems
to need carrying, check whether something READS it.**

### A source whose row is WRITTEN open: refused for a while (V0714), carried since 1ac54f69e

    type Loose = { x: Int, ... }
    pub let widen = { v: Loose } -> { ...v, x = 1 }
    ## widen : { v: { x: Int, ...'r } } -> { x: Int, ...'r }

This was refused with V0714 ("cannot spread an open row") for a while: its other
fields are named nowhere, so the spread seemed to have only two answers, carry the
row onto a result or close it and drop fields the value still has. The second is
what it did before the refusal, inferring `{ x: Int }` silently.
`RecordSpecUpdateTest` had asserted that acceptance.

Since 1ac54f69e (2026-12-12) neither is needed. A spread is the source's own type,
so a written-open source is that record with its row carried. The row is one the
CALLER supplies (a parameter's `...` or `...'r`), so each use gets its own copy and
a caller gets its own other fields back. `{ r: { name: Str, ... } } -> { ...r,
name = "x" }` and `{ r: { name: Str, ...'r } } -> { name: Str, ...'r }` both
check. A row only handed out (a result's or a value annotation's `...`, rule of
536a22fdf) stays its maker's: a spread of it keeps it hidden. V0714 no longer
refers to records at all. It is the code of the two effect-row faults that use it,
and `mez --explain V0714` describes those.

A first version of the refusal also refused an UNRESOLVED source, on the
reasoning that its fields were not known. That is a different question (not
knowing a type where the spread is written is ordinary bidirectional inference),
and it broke four cases whose sources were plain record literals. Those four
failures are what showed it: they were measured, not reasoned about.

### NOT this bug: `.zzz` on the result

    pub let bump = { r } -> { ...r, x = r.x + 1 }
    pub let probe = {} -> (bump { r = { x = 1 } }).zzz     ## checks, reads 'a

I attributed this to the carried row and was wrong. It survives every version
above, and it reproduces with NO SPREAD AT ALL:

    pub let pass = { r } -> if r.x > 0 then r else r
    pub let p = {} -> (pass { r = { x = 1 } }).zzz        ## checks, reads 'a

A param GROWN by a read is open, so it answers for any field; `{ r } -> r`, grown
by nothing, is closed by the call site and gives T0205. That is the hole already
recorded in [[project_two_holes_found_in_object_design_talk]].

**It is a SOLVE-ORDER artifact, not openness as such.** Split the same program
into two bindings and it is already refused:

    pub let pass = { r } -> if r.x > 0 then r else r
    pub let got = {} -> pass { r = { x = 1 } }
    pub let p = {} -> (got {}).zzz                   ## T0205

Inline, the HasField for `.zzz` is solved BEFORE the argument pins the row, so
`solveHasField` extends the still-open record and nothing later contradicts it.
`InferredParamOpenTest` guards the half that holds.

### TWO FIXES MEASURED AND BOTH REVERTED

Worth recording, because each looked right and the second looked obviously right.

1. **Close the row at GENERALIZATION** (`usageInferredParamRowVars` minus the
   rows the return mentions). Closes every spelling of the read — and pins a
   parameter before its call site can contribute, which took out
   `FnReturnSpreadFieldTest`:

       let base = { host = "localhost", port = 8080, tls = False }
       let promote = { r } -> { ...r, tls = True }
       let out = promote { r = base }.port

   `promote` reads NEITHER `host` nor `port`; the CALL supplies them. A row must
   stay open while it is being learned.

2. **Pin the row when it meets a CLOSED record** (bind it to the closed side's
   extra fields, in `Unification`'s open-record branch, which today checks field
   presence and returns WITHOUT EVER BINDING THE ROW). Keeps case 1 and closes
   the read — and record row vars are NOT FRESHENED PER INSTANTIATION, so one
   call site's width closes the scheme for every other:

       let promote = { r } -> { ...r, tls = True }
       pub let a: Int = (promote { r = { host = "h", port = 1, tls = False } }).port
       pub let b: Str = (promote { r = { name = "n", tls = False } }).name
       ## T0201 at `b`: expected { r: { tls: Bool, host: Str, port: Int } }

   Both sites passed before. Patch kept at
   `scratchpad/row-pin-at-unification.patch`.

   AND THE CONTAMINATION IS NOT WHAT IT LOOKS LIKE. `instantiateTypeWithFreshVars`
   DOES freshen record rows, and its comment gives this exact reason ("sharing the
   same row var across call sites means binding one locks the other"). It is not
   reached here: a SAME-MODULE call site binds the binding's OWN row, not a copy.
   Measured on `pub` and local bindings alike, and with no spread involved:

       let get = { r } -> r.tls
       pub let a: Bool = get { r = { host = "h", tls = False } }
       pub let b: Bool = get { r = { name = "n", tls = True } }
       ## T0201 at `b`: expected { r: { tls: 'a, host: Str } }

   So the printed `expected` is `get`'s type AFTER site `a`'s binding reached it.

### THE DECISION, AND WHAT IT MAKES THE NEXT STEP

Asked whether one un-annotated helper may serve two call sites of different width,
the author's answer was **"no never annotation required"** — so yes, it may, and
no fix may buy the read's refusal by making an annotation the way out. That rules
out fix 2 as written.

The order is therefore fixed: **make a same-module reference freshen the
binding's record rows**, the way an instantiated scheme already does. Only then is
pinning per-site, and only then does the inline read close without costing the
two-width case. Until that lands the inline read stays accepted, and
`InferredParamOpenTest` guards the two-binding form that already refuses it.

## BUG 46 — FIXED 2026-11-15: the context policy was decided by a NAME MATCH

**THE CAUSE WAS THE BLANKET RULE, not the provider and not `evalIn`.**

    for (String name : HANDLERS.keySet())
        if (name.startsWith("__native_polyglot_"))
            wrap in inInnerContext;

That wrap means "enter the receiver's context before running this native". It was
applied to `eval_in`, which RESOLVES AND ENTERS A CONTEXT ITSELF — so
pre-entering one makes `eval_in`'s own registry read run with a GUEST context
entered, and that read needs MEZZE's language (`MezzeContext.get(null)`). NPE.

**It never showed because `eval_in` was only ever handed a context HANDLE**, whose
`innerContextId` is null, so `inInnerContext` took its no-op path by luck of the
argument. Hand it a tagged foreign and the latent miswrap fires.

FIXED by stating the policy where each native is registered:

    putPolyglotValueOp(name, h)    // performed ON a foreign -> enter its context
    putPolyglotContextOp(name, h)  // manages contexts itself -> do NOT pre-enter

62 registrations converted, 4 context ops, loop deleted, zero `startsWith` left.
`evalIn` then reads its context from ANY foreign, so a provider builds its guest
helper beside the value it is messaging. `mezze-python` 28/28 behavioural,
sandbox included (was 13/14); interpreter 8122/0.

**THE PROCESS LESSON, which cost the most here.** I diagnosed the guest symptom
correctly (GraalPy's `ownsGil()` on a null context, helper in context 2 and
object in context 1), then hunted the NPE three times — twice inside `evalIn`,
once in the provider — and wrote the entry up as needing someone who knew the
context machinery. The author looked at the surrounding code and said the name
match was a bad pattern; the bug fell out of fixing the pattern. **A blanket rule
keyed on a name does not just offend taste: it silently covers the cases it is
wrong for, and waits for an argument that exposes it.** See
[[feedback_registration_time_policy_not_name_matching]].

### NEGATIVE RESULT: `box_list` / `box_dict` are NOT affected

I predicted they would be — they take a `lang` STRING, so they build their guest
value through the thread's ambient context, and a sandboxed call taking a list
argument looked like the same cross-context shape. MEASURED, and it is not:

    ambient list: ok 42    sandbox list: ok 42
    ambient dict: ok 42    sandbox dict: ok 42

(`type('C', (), {'g': lambda self, xs: sum(xs)})()` called with a `py_list`, and
the dict equivalent, under `GraalPy` and `GraalPyWith`.)

So passing a guest CONTAINER across contexts is fine; what needed its context
entered was INVOKING A FUNCTION. The distinction is worth keeping: it narrows
this bug class to "guest code executing", not "guest values moving", and it
means the `lang`-string box ops are not a latent instance of it.

### The original report follows

## BUG 46 — the provider's guest HELPER was built in the caller's context

Found after the polyglot providers dropped their `Result` mirrors (the verbs now
live on `<Lang>Foreign` only, matching `std::polyglot::jvm`). That fix let
`mez check` pass, which let the BEHAVIOURAL conformance layer run for the first
time — and it immediately failed one check. **The defect was always there; it was
invisible because `check.sh` aborted at type-check.**

`mezze-python` implements `attr` / `set_attr` / `has` / `method` through Python's
attribute protocol rather than raw interop, so they resolve on PRIMITIVES too:

    method = { it, name, args } ->
      perform Runtime in Polyglot.execute {
        on = Polyglot.eval_raw { lang = "python", source = "lambda o, n, a: getattr(o, n)(*a)" },
        args = [it, …],
      }

`eval_raw` builds that lambda in the CALLER's context. Under a sandboxed
`GraalPyWith`, `it` lives in the isolated INNER context, so the call crosses
contexts and the guest errors.

MEASURED, and the pattern is the proof:

| | `GraalPy` | `GraalPyWith` |
|---|---|---|
| `type('C', (), {'g': lambda self: 7})().g()` (no args) | ok 7 | **ERR** |
| the same with an argument | ok 42 | **ERR** |
| `type_name` on that same object | ok | ok |
| `.method` on a Python `str`/`int` | ok | ok |

Both arities fail, so it is NOT the argument crossing. `type_name` works, so the
object is reachable. A `str`/`int` crosses as an interop PRIMITIVE and is not
context-bound, which is why those two dispatch fine. Only the context-bound
object fails — the HELPER is in the wrong place, not the object.

`mezze-js` and `mezze-wasm` are unaffected: neither builds a helper inside a
verb (`eval_raw` appears only in their entry points), and both pass the
behavioural layer under sandboxed hosts. `jvm.mz` uses no helpers at all.

### THE GUEST'S OWN WORDS, and the mechanism — INSTRUMENTED, not reasoned

Printing the `InteropError` instead of only its presence:

    GUEST: Cannot invoke "com.oracle.graal.python.runtime.PythonContext.ownsGil()"
           because "context" is null
    ||| com.oracle.graal.python.runtime.GilNode$Cached.acquire(GilNode.java:88)

GraalPy's GIL acquire finds NO `PythonContext`: the helper is Python code
belonging to the OUTER context, invoked while the INNER one is entered, so that
language instance has no context at all. Two `System.err` lines in `evalRaw` and
`evalIn` then showed it directly (`MEZZE_TRACE_POLY`, since removed):

    [poly] evalIn  delegate=Long  innerCtxId=null  src=type('C', (), {'g': …})()
    [poly]   -> resolved cid=1 known=true
    [poly] evalRaw threadCtxId=2                   src=lambda o, n, a: getattr(o, n)(*a)

Object in context 1 (the sandbox), helper in context 2 (the thread's ambient
one). **Three guesses cost more than these two prints did.**

### THE OBVIOUS FIX IS BLOCKED BY A SECOND, DEEPER CONSTRAINT — attempted and reverted

"Build the helper beside the object": let `eval_in` take ANY foreign as its
`ctx`, not only a context handle, and have the provider pass `ctx = it`. The data
is there — `evalIn` reads `(Long) handle.getDelegate()` because a context
handle's delegate IS its id, while every foreign also carries
`getInnerContextId()`, which `eval_raw` always sets (per-thread).

Implemented, and the AMBIENT path then died inside the runtime:

    error[I0004]: Cannot invoke "MezzeLanguage.getCurrentContext()" because
                  the return value of "MezzeLanguage.get(...)" is null

Adding an explicit fallback to `threadContextId(lang, …)` did not help, and the
trace says why. The ids were RIGHT — `eval_in { ctx = it }` resolved the helper
to `cid=1`, the receiver's own sandbox context, exactly as intended:

    [poly] evalIn delegate=OtherContextGuestObject innerCtxId=1 src=lambda o, n, a: …

and then died BEFORE the next line, which is the real finding:

    private static InnerContexts innerContexts() {
        return MezzeContext.get(null).nativeState(InnerContexts.class, InnerContexts::new);
    }

**`MezzeContext.get(null)` requires MEZZE's own language to be entered.** When a
verb runs on a foreign belonging to an inner context, we are entered in THAT
guest context, so `MezzeLanguage.get(…)` returns null and the inner-context
registry lookup NPEs — the `I0004` seen twice. `eval_in` touches the foreign
(its delegate is an `OtherContextGuestObject`) in a way that leaves us there;
`eval_raw` did not, which is why it reached GraalPy and failed with the GIL error
instead.

**So the fix is neither in the provider nor in `evalIn`'s id arithmetic: the
inner-context registry has to be reachable while entered in a guest context.**
That is the piece to design — everything above it already works.

Other candidates, both with costs: raw `invoke_member`/`read_member` instead of
the helper loses primitive dispatch — the only reason the helper exists, and
guarded by `mezze-python`'s own "str method dispatch" / "int method dispatch"
checks; or try raw first and fall back to the helper, which needs a crossing to
detect failure and so costs a round trip per call.

## BUG 47 — FIXED 2026-11-16: an inherent impl body was never checked for undefined names

Found 2026-11-16 while designing `cont`'s helper methods, which would be
inherent impls. **Diagnosed to the line; fix NOT landed** — see "the attempt
that failed" below, which is the useful part.

### The program

    type Box = { v: Int }
    impl Box where {
      get = {} -> it.v,
    }
    pub let main = {} -> perform Console in do
      let b = { v = 21 }
      println { msg = "get $(b.get {}.to_str {})" }

### Two symptoms, one cause

| how the result is used | what happens |
|---|---|
| `let d = b.get {}` then `d.to_str {}` | **T0206** "the receiver's type could not be determined. Annotate the receiver" |
| chained `b.get {}.to_str {}` | **checks clean**, then `FrameSlotTypeException: Frame slot kind Object expected, but got Illegal at frame slot index 2` |

A diagnostic whose advice is to annotate means inference is wrong, per
[[feedback_no_required_type_annotations]]. And a HOST exception reaching a user
is the I0004 class ([[project_runtime_failure_host_vs_guest]]). Fresh `.build`,
zero build errors — not stale-binary skew.

### THE CAUSE — the two halves disagree about where `it` comes from

- **Typechecker**: `ConstraintGenerator.processInherentImpl` binds `it` only when
  the LAMBDA lists it as a parameter —
  `paramNames.associateWith { if (name == Keywords.IT) targetType else fresh() }`
  over `lambda.params`. For `{} -> it.v` there are no params, so `it` is not
  bound to the target type, the field read yields a fresh variable, and the
  method's registered return type never resolves. Confirmed by instrumentation:
  `itParam=null`, `bodyT=VarType('l2)`, unchanged after solving.
- **Emit**: `CallEmit` always passes the receiver under
  `receiverFieldName = Keywords.IT`. But a lambda written `{}` declares no `it`
  parameter, so **there is no frame slot to bind it to** — hence reading an
  Illegal slot at run time.

### Isolation (each line a separate run)

| variant | result |
|---|---|
| `answer = {} -> 42` — body never uses `it` | **works** |
| `impl Meters where { doubled = {} -> 7 }` on a `newtype` | **works** |
| `get = { it } -> it.v` — `it` DECLARED | **works end to end, prints 21** |
| `get = {} -> it.v` — `it` undeclared | T0206 / FrameSlotTypeException |

Not about chaining and not about interpolation: all three undeclared forms
(let-bound, chained inside a string, chained outside) crash identically.

### THE FIX AS LANDED

Two parts, both in `ConstraintGenerator.processInherentImpl`:

1. **`it` is reserved and checked immediately.** An inherent body naming `it`
   without declaring it as a parameter is V0702, with a message that says what
   `it` is and how to write it:

       Type error in inherent impl operation 'get' implementation: Undefined
       variable 'it'. `it` is the receiver of an inherent method and must be
       declared as a parameter: write `get = { it } -> …` instead of
       `get = {} -> …`.

2. **Every OTHER undefined name is collected and judged AFTER the declaration
   loop**, with the whole module in context. `get = { it } -> nonexistent_thing`
   used to check clean — the gap swallowed every undefined name, not only `it`.

   The deferral is the load-bearing part. Checking during generation reports
   false positives, because a module's own bindings are not all bound yet and a
   sibling or self reference reads as undefined: an earlier attempt broke
   `std::effects::async` with "Undefined variable 'throw_if_cancelled'" inside
   the impl of that very name, and took 53 tests with it. A regression test pins
   the sibling case.

Gates: typechecker 5389/0, interpreter 8164/0.

### Why reject rather than accommodate

**The ABILITY path already does exactly this**, measured:

    ability Bulkiness for 'a where { bulkiness: { it: 'a } -> Int }

    impl Bulkiness for Box where { bulkiness = {} -> it.v }
    → error[V0702]: ... operation 'bulkiness' implementation: Undefined variable 'it'

    impl Bulkiness for Box where { bulkiness = { it } -> it.v }
    → Check passed; prints 21

So BUG 47 is the INHERENT path missing a check the ABILITY path performs.
The stdlib agrees unanimously: **1264 impl methods declare `it`, ZERO use it
undeclared.** The undeclared form is not a supported spelling that happens to be
broken; it is an unsupported spelling that is not being rejected.

### The three impl kinds — do not conflate them

An earlier version of this entry cited
`impl Tick for Counter where { tick = { n } -> n + it.base }` as the
"abilities already reject it" precedent. **That was an EFFECT impl, where `it`
never exists at all**, so it proved nothing about abilities. The author
corrected it: "effect impls don't take an `it`, only ability impls do, or anon
impls — effects are not on types."

| impl kind | `it` | body uses `it` undeclared |
|---|---|---|
| **effect** (performer), `impl Async for LoomAsync` | none exists; reach data via bare performer params and `scope` | n/a — there is no receiver |
| **ability**, `impl Eq for Int` | the receiver; its type comes from the ability's declared op | **V0702 at check time** |
| **inherent/anon**, `impl Box where` | the receiver; NOTHING declares it anywhere | accepted -> T0206 later, or a runtime crash |

The middle column is the whole bug: an inherent impl is the only kind where `it`
has no declaration to come from, and it is also the only kind that does not
check.

So: emit "Undefined variable 'it'" for an inherent impl body that names `it`
without declaring it, pointing at the `it` rather than at a later call.

### THE ATTEMPT THAT FAILED, and why it is recorded

I first tried the opposite — binding `it` to the impl's target type in
`processInherentImpl` when the lambda omits it, plus refreshing the registered
method type with the SOLVED function type instead of the constraint-time
skeleton. That made all four typechecker cases pass.

**It was wrong, and worse than the bug.** The typechecker then accepted a
program emit still cannot lower, so the let-bound case went from a compile error
to the same runtime `FrameSlotTypeException`. Reverted.

The lesson is general: **the receiver's binding is agreed in TWO places, and a
fix to one half without the other converts a compile error into a crash.** Any
accommodate-style fix must add the `it` parameter so a frame slot exists, which
is a lowering change; the rejection needs neither half to move.

### Tests

`typechecker/.../InherentMethodReturnTypeTest.kt` — two regression guards for the
DECLARED form, and two characterization tests pinning the undeclared form's
current behaviour. When this is fixed those two will fail, and should be
rewritten to assert the rejection.

### Verified id-type facts gathered alongside

| | |
|---|---|
| `newtype PromiseId = Int` | **accepted** — this is how a distinct id type is spelled; constructor is `PromiseId.(7)` |
| `type PromiseId = Int` | V0713 — "renames something that already has a name: `Int` is a built-in primitive" |
| `type A = { n: Int }` and `type B = { n: Int }` | V0701 — identical closed record aliases are refused |

(An earlier version of this entry said distinct one-field records were the way to
spell an id type. That was only true because I had tested `type` and not
`newtype`.)

## BUG 48 — FIXED 2026-11-17: the undetermined-class-param check fires only where an ANNOTATION exists

### Fix, and why the three attempts below missed it

The emit-time check (`TypedAstBuilder.judgeDictDemands`) was right and at the
right site all along. A lambda's frame marks type variables VISIBLE (a caller can
supply their dictionary); the fill added every `with` clause's variables, and
`collectFreeTypeVars` on a `FunctionType` ALSO walks its own `abilityConstraints`.
So a PHANTOM constraint — `{} -> Int with Tag 'a`, `'a` in neither params nor
result, exactly what `let f = {} -> Tag.tag {…}` generalizes to — anchored
itself, and the demand looked caller-supplied.

Now the signature's variables are read with its own constraints stripped, and a
constraint's variables count only when it shares one with that set. This is the
one place Mezze is STRICTER than Rust, deliberately: Rust can still call such a
function as `f::<Light>()`; Mezze has no turbofish, so no caller can name `'a`.

Second change, same commit: emit runs BEFORE the solver's collected errors are
reported, so an emit diagnostic replaced the root cause. It is now dropped when
collected errors exist (the reasoning the `internalFailure` decision already
states). That restored "does not implement" in
`AbilityIdentityCrossModuleTest` and turned `QualifiedAbilityCallSpecTest`'s
recorded-as-worth-improving T0215 into the real T0201 on `'msg`.

Claim un-disabled: `AbilityEffectSpecClaimsTest` `a call in an UNANNOTATED binding
is refused too`. Gates: typechecker 5435/0, interpreter 8165/0.

### Original entry

Found 2026-11-17 by the ability/effect spec sweep. Rescoped TWICE; this is the
measured shape, and the rule that settles it is Rust's.

### The one rule

**A call to an ability op is legal iff the class param is DETERMINED at that
site.** The number of impls is irrelevant. Rust is explicit about this:

    trait Tag { fn tag(n: i32) -> i32; }
    impl Tag for Light { fn tag(n: i32) -> i32 { n + 1 } }
    Tag::tag(1);                   // ERROR: type annotations needed
    <Light as Tag>::tag(1);        // OK — you name the type

    impl<T> Tag for T { fn tag(n: i32) -> i32 { n + 100 } }
    Tag::tag(1);                   // STILL an error — T is undetermined

**So a BLANKET impl does not rescue an undetermined type**, even though every
instantiation would answer the same. That answers the author's question directly:
it should not work.

### What Mezze does today — measured, five call sites

    type Light = |
      LitRed {},
      LitGreen {},
    |
    ability Tag for 'a where { tag: { n: Int } -> Int }    ## 'a nowhere in the op
    impl Tag for Light where { tag = { n } -> n + 1 }

| call site | `'a` determined by | today | Rust |
|---|---|---|---|
| `let use_it: {} -> Int = {} -> Tag.tag { n = 1 }` | nothing | **T0215** | error |
| `let use_it = {} -> Tag.tag { n = 1 }` (unannotated) | nothing | **accepted -> host crash** | error |
| `pub let main = {} -> do let r = Tag.tag { n = 1 } …` | nothing | **accepted -> host crash** | error |
| inside `let f: { x: 'a } with Tag 'a -> Int` | the constraint | **T0215** | **allowed** (`T::tag(1)`) |
| `'a` in the RESULT, pinned: `let u: {} -> Light = {} -> Make.make { n = 1 }` | expected type | accepted | OK |
| `'a` in the RESULT, unpinned | nothing | **accepted -> host crash** | error |

Three holes where an undetermined call is accepted and reaches
`ShouldNotReachHere: no dictionary was supplied` (the I0004 class), and one place
Mezze is STRICTER than Rust.

**The pattern: the check fires when the binding carries an ANNOTATION and misses
when it does not** — the inverse of the usual complaint, and the same family as
[[feedback_no_required_type_annotations]]. The T0215 site in
`ConstraintGenerator` compares a binding's ability constraints against what the
binding's TYPE mentions (`namedBySignature`); for an unannotated binding the
inferred type already mentions the var, so everything looks determined.

### The fix, mirroring an existing precedent exactly

`TypeChecker.undispatchableInherentMethodErrors` already does this for INHERENT
methods: the solver retains `SolveResult.Success.unresolvedInherentMethods`, and
post-solve TypeChecker re-checks each against the COMPOSED (global ∘ per-binding)
substitution plus `callReturnTypes`, reporting T0206 when the receiver is still a
bare var — while excluding `generalizedVarIds`, the legitimately-generalized
params.

The symmetric change:

1. add `unresolvedAbilityObligations: List<Constraint.AbilityRequired>` to
   `ConstraintSolver.SolveResult.Success`;
2. populate it in `AbilityChecker.solveAbilityRequired` wherever an obligation is
   deferred with its class args still unresolved;
3. post-solve in `TypeChecker`, beside the inherent check, report T0215 for any
   whose class args remain bare vars AND are not in `generalizedVarIds`.

**Step 3's exclusion is what also fixes the over-strict row**: inside
`with Tag 'a` the var IS a generalized param, so it is a genuine deferral and
must not be flagged — which is exactly Rust's `T: Tag` case. One implementation,
three holes closed and one over-strictness removed.

### THE FIX SITE: per-binding, not global — attempt 2 proved it

**Attempt 2 (reverted): a global post-solve check, mirroring
`undispatchableInherentMethodErrors`.** Recorded `AbilityRequired` obligations at
`AbilityChecker.solveAbilityRequired`'s not-all-concrete branch, surfaced them
through `ConstraintSolver.getUnresolvedAbilityObligations()`, and reported T0215
post-solve for any whose class args were still bare and not in
`generalizedVarIds`.

**4965 failures out of 5434.** It compiles and it is the wrong shape.

Why, and this is the useful part: **obligation type-vars from a PER-BINDING solve
are not meaningful in the GLOBAL substitution.** The inherent-method precedent
works because it re-checks against the COMPOSED (global ∘ per-binding)
substitution AND `aggregated.callReturnTypes` — two sources that pin the
per-call-site resolution. An obligation list drained from the solver has neither,
so nearly every legitimate polymorphic obligation reads as undetermined.

So the check CANNOT be global. It belongs where the existing T0215 already is —
the per-binding block in `ConstraintGenerator`, where that binding's substitution
is live — and the fix is to how `determined` / `namedBySignature` is computed for
an UNANNOTATED binding, not a new check elsewhere. For an unannotated binding the
inferred type already mentions the var, so it counts as "named by the signature"
and the existing loop skips it.

### Attempt 3, also ineffective — and it located the real obstacle

Changed `producesParam` from `mentions(op.returnType) && !mentions(op.paramType)`
to `!mentions(op.paramType)`, so an op mentioning the class param NOWHERE would
also count. Gate stayed green at 5434/0 — and all three crashing shapes still
checked clean. **The change did nothing**, and was reverted.

Why: the enclosing loop starts

    if (fnType.abilityConstraints.isEmpty()) continue

and iterates the BINDING's own ability constraints. For a non-generalized binding
— `pub let main = {} -> do let r = Tag.tag { n = 1 } …` — the obligation never
becomes a constraint on `main`'s function type, so the loop is skipped before any
of the gates are consulted. The annotated form is refused only because
annotating creates a constraint to iterate.

**So the obligation never reaches ANY check.** That is the real obstacle, and it
rules out all three attempted sites:

| attempt | site | result |
|---|---|---|
| 1 | ability DECLARATION | 18 failures; contradicts a deliberate spec claim |
| 2 | GLOBAL post-solve, like the inherent path | 4965 failures; per-binding vars are meaningless in the global substitution |
| 3 | the existing `producesParam` gate | no effect; the loop is skipped before it |

**What is left:** check the solver's deferred obligations at the END OF EACH
PER-BINDING SOLVE, where that binding's own substitution is live — not via the
binding's generalized constraints (attempt 3), not globally (attempt 2). That is
a fourth, untried location.

### Two earlier framings, both wrong, recorded so they are not retried

- *"Refuse the declaration."* Broke 18 tests across four suites, including the
  deliberate claim `AbilityDeclarationSpecTest: an op mentioning the for-type
  nowhere is accepted` and the fixture
  `ability Show for 'a where { show : {} -> Str }`. The DECLARATION is legal in
  Rust too; only the call is refused.
- *"It is about ambiguity between impls."* No: a single blanket impl fails
  identically, and so does a single CONCRETE impl called from an unannotated
  binding. Impl count never enters the rule.

### Related

[[project_dictionary_not_arriving_family]] — "5 bugs; CHECK FIRST on 'no
dictionary'". A sixth, and the first where the dictionary is absent because
nothing could have chosen one.

Claim: `AbilityEffectSpecClaimsTest.Declaration`, `@Disabled("BUG 48")`.

## BUG 49 — FIXED 2026-11-17: an impl that exists in another module is reported as missing

### Fix

**49a.** `AbilityChecker.concreteImplHome` extends the import hint to a CONCRETE
impl, but only when the receiver provably IS its target: a closed record receiver
with exactly the target record's field names and field types, or a nominal
receiver that prints as the target's name. The blanket-only rationale below still
holds for everything looser. Two obstacles, both measured:
- the impl's module is by definition not loaded, so `getAllParsedModules()` never
  holds it. `unloadedProjectModules()` recovers the project root from a LOADED
  project module (`a::b` at `<root>/a/b.mz`) and parses the rest, on the error
  path only, capped at 200 files;
- a raw parse of `impl Bump for Box` is a `ParsedPerformerDecl`, because only
  resolution tells an ability impl from a performer, so that shape is matched too.

The message now reads: "`{ v: Int }` does not implement 'Bump' here: `boxmod` has
`impl Bump for Box`, and `{ v: Int }` is `Box`, but nothing in this module imports
`boxmod`. Add `use boxmod::{ Box }`, and do not write a second impl."

**49b.** `UnusedImportLinter` takes a callback the typechecker supplies: the local
names of the abilities a `use`'s module implements, by identity (the typed
impl's `abilityHash`; `abilityDeclHashByImpl` turned out to be empty on this
path). A selective `use` none of whose items is named is load-bearing when its
module implements an ability this module uses. Asked only for such a `use`, so
the body read stays rare.

Tests: `AbilityEffectSpecCrossModuleTest`. The 49a claim is un-disabled, with a
mirror (`{ v, w }` is not a Box and must not be pointed at boxmod). The 49b
claim has a mirror too (a dead `use other::{ Other }` is still flagged). The
typechecker suite now has 0 skipped. Gates: typechecker 5456/0, interpreter
8170/0.

### Original entry

Found 2026-11-17 by the ability/effect spec sweep, cross-module axis. Two halves
that together form a trap: you are told to write an impl that already exists, and
if you import it instead you are told the import is pointless.

### Setup

    ## src/abil.mz
    ability Bump for 'a where { bump: { it: 'a } -> Int }

    ## src/boxmod.mz  — the impl is legal here: Box is local
    use abil::{ Bump }
    pub type Box = { v: Int }
    impl Bump for Box where { bump = { it } -> it.v + 100 }

    ## src/app.mz
    use abil::{ Bump }
    pub let main = {} -> perform Console in do
      let r = Bump.bump { it = { v = 1 } }
      println { msg = "got $(r.to_str {})" }

### 49a — V0402 tells you to write an impl that already exists

    error[V0402]: { v: Int } does not implement 'Bump'. To enable this,
    implement: impl Bump for { v: Int } where { ... }

No hint, and the advice is wrong: `boxmod` already has `impl Bump for Box`, and
following the suggestion would be a coherence violation (V0407) or an orphan
(V0406) depending on where you put it. The fix the user needs is
`use boxmod::{ Box }`.

A hint for this shape already exists for BLANKET impls
(`AbilityChecker.blanketImplHome`), and its limitation to blankets was
DELIBERATE, with a rationale worth quoting before anyone "fixes" it:

> Only a BLANKET impl earns this message. For `Ord`, where impls are written per
> type, a type with no impl really does need one, and saying "import
> std::abilities::compare" would send the reader somewhere useless. The blanket
> case is the only one where "your type is already covered" is provable, and it
> is exactly the case the old message got wrong.

**49a is the case that rationale does not cover.** Here coverage IS provable:
`boxmod` holds `impl Bump for Box`, and the receiver is a bare `{ v = 1 }` that
adopts to `Box`. So the hint should extend not to "all concrete impls" but to
"a concrete impl whose target matches this receiver" — which keeps the stated
principle (never claim coverage that is not provable) while covering this shape.

**The work that makes it non-trivial:** matching a bare record receiver against
an alias target across modules needs the alias resolved structurally, since the
receiver carries no declared identity of its own. `blanketImplHome` sidesteps
this by matching on the target being a type VARIABLE, which needs no receiver
comparison at all.

### 49b — and the import that fixes it is reported as unused

Adding the import works (`got 101`), but:

    warning[W0102]: Unused import: 'Box' is never referenced in this module.
    Remove it from the `use` clause.

The import is LOAD-BEARING: delete it and the program is V0402 again. It is
referenced by DISPATCH rather than by name — the receiver is a bare record
`{ v = 1 }` that adopts to `Box` without ever naming it — so "never referenced"
is false. Following the warning breaks the program.

### Why it was missed

Both are diagnostic-quality defects, and the only diagnostic-quality gate in the
tree is `ParserErrorQualityTest`. Nothing asks of the typechecker's
ability/effect diagnostics whether the advice is correct, only whether an error
fires.

### Related, and a smaller finding alongside

**The entry-point checks emitted UNCODED diagnostics. FIXED 2026-11-17:** shape errors (missing, not a function, parameters, non-`{}` return) are `V0512_ENTRY_SIGNATURE`; an unhandled effect is the existing `V0501`. All three front doors (`check`, `build`, the wire runner) print `error[CODE]:`, and `--json` no longer stamps every one V0501. `--explain` has both; the two duplicate V0501 docs entries, written in syntax that no longer parses, are one correct entry now. Tests: `EntryPointCheckTest` (codes + rendering). Gates: cli 356/0, typechecker 5456/0. Original note: Both
`Error: Entry 'main' must return `{}`, got: Int` and `Error: Entry 'main'
performs Tick, but nothing discharges it` arrive with no `V####`, so a spec
suite cannot assert on them and `--explain` has nothing to look up. The spec
harness's own doctrine covers this: "Where a site has no code to carry, the fix
is to give it one, not to stop asking."

## BUG 51 — FIXED 2026-11-17: an unannotated higher-order function inferred its callback PURE

```mezze
let apply = { f } -> f {}
pub let main = {} -> perform Console in apply { f = {} -> println { msg = "hi" } }
```

Refused (T0201: `expected { f: {} -> 'a } -> 'a but got { f: {} -> {} <Log> }`)
unless the author wrote `{ f: {} -> 'a <...> } -> 'a <...>` by hand — an
annotation REQUIRED for the most basic HOF there is. Sound (#215 rightly refuses
an effectful argument in a pure slot) but not inferable.

Cause: a call whose callee type is still a VARIABLE (`f` is an unannotated
parameter) constrained it to `FunctionType(arg, ret)` with no effect row — pure
by construction. Fix (`ExprFunctionConstraints`, the generic call path): give it
an open `userOpen` row and raise it; #256 already ties a raised row to the
enclosing lambda's return row, so `apply` now infers the principal
`{ f: {} -> 'a <...> } -> 'a <...>`.

## BUG 52 — FIXED 2026-11-17: FORWARDING a callback through a HOF laundered its effect

```mezze
let apply2: { f: {} -> 'a <...> } -> 'a <...> = { f } -> f {}
let twice = { g } -> apply2 { f = g }
pub let go: {} -> {} = {} -> twice { g = {} -> println { msg = "leaked" } }
```

ACCEPTED, and the println never ran — `go` is declared pure. Pre-existing, with
`apply2` annotated. At the `apply2` call the #256 branch raises the row variables
the ACTUAL callback arguments carry; a forwarded `g` is still a bare type variable
there, so it carries none, and `twice` inferred pure while `g`'s slot was open.
Fix: such an argument WILL be unified with the callee's declared callback type, so
raise the declared field's row variable — the row `g` ends up with.

## BUG 53 — FIXED 2026-11-17: a callback reaching the caller INDIRECTLY laundered its effect

Two shapes, both accepted with a pure-declared caller performing `Log`:

```mezze
let delay = { f } -> {} -> f {}                                   ## S5: returned
pub let go: {} -> {} = {} -> (delay { f = {} -> println { msg = "x" } }) {}

let box = { f } -> { run = f }                                    ## S1: nested
let fire = { b } -> b.run {}
pub let go2: {} -> {} = {} -> fire { b = box { f = {} -> println { msg = "x" } } }
```

Effects reach a caller through call-site HARVESTS, not row bindings — row
variables are deliberately kept out of the substitution (#312's comment: it broke
12 interpreter tests). That works when a call PERFORMS the callback. S5's call
performs nothing; it RETURNS a function whose row is `f`'s, and that `'r` is never
bound, so the returned function looked pure. S1's callback sat two record levels
down; the post-solve re-harvest looked one.

Fix: `carryCallbackRowsIntoResult` carries an actual callback's row into every row
of the call's RESULT type that shares the declared callback's variable (both call
paths), and the re-harvest walks nested records. S5 was already a launder with
`delay` ANNOTATED, so it was never inference's alone.

DEBUGGING NOTE: `EffectRow.toString()` omits `rowVar`. An open row prints as
`EffectRow()`, exactly like a closed empty one; that sent this trace to the
scheme for an hour. Dump `rowVar` explicitly.

Tests: `AbilityEffectSpecRowTest` (BUG 51/52/53 sections, every claim mirrored;
11 of 12 fail without the fixes, the 12th is the pure-stays-pure guard).
Gates: typechecker 5447/0, interpreter 8165/0.

## BUG 54 — FIXED 2026-11-17: a PERFORMER op body dropped its ability obligations

```mezze
effect Say where { say: { m: Str } -> {} <Say>, }
impl Say for S where { …, say = { m } -> println { msg = m + 1 } }
```

ACCEPTED, then died at run time: `MezzeInternalError: cannot add a Str and an
Int` — a host exception reaching the user (I0004 class). `m` WAS typed `Str`
(`let n: Int = m` is refused); only the OBLIGATION was lost. Ability and inherent
impl bodies report the same program; a performer body was the one place it fell
through.

Cause: `ImplValidator`'s performer `onSolveFailure` reported a failure only when it
was a concrete T0201, treating everything else as "provisional, pinned at the use
site". The solve did fail with V0402, and it was discarded. Fix: a V0402 is settled
too unless it is a direct `AbilityRequired` whose type arguments still hold a
variable. The DEFERRED re-check (`finalizeDeferredAbilities`) attaches a
placeholder `Equality(Int, Int)` and validates against the finished substitution,
so it is settled by construction. A site-chosen `'a` (`chk = { v } -> v == v`)
and a `having`-bound `'state` stay legal.

Measured along the way: `"a" + "!"` is refused EVERYWHERE (`NumAdd Str Str` has
no impl). The probe that printed `a!` from a performer body was this bug, not a
legal program.

Tests: `AbilityEffectSpecRowTest` BUG 54 section (both refusals fail without the
fix; the mirror passes both ways). Gates: typechecker 5450/0, interpreter 8165/0.

## BUG 55 — FIXED 2026-11-17: a body calling TWO unannotated callbacks kept only one's effects

```mezze
let compose = { f, g } -> { x } -> g { x = f { x = x } }
pub let go: {} -> Int = {} -> (compose { f = { x } -> x + 1, g = { x } -> do
  println { msg = "x" }
  x }) { x = 1 }
```

ACCEPTED with `go` pure. Each unannotated callee got its own open row (BUG 51),
and a body carries ONE tail — #256's own comment: "we take the first … (a
fully-polymorphic 2nd tail is the rare gap)". `compose` is not rare. Unifying two
tails does not work either: `unifyEffectRows` binds a tail only to EXTRA effects,
so two empty open rows link nothing.

Fix: one row per lambda body. `ConstraintContext.calleeRowVar` is minted where a
lambda opens its scope, and every unannotated callee called in that body uses it.
Effects union anyway, so sharing is sound — slightly less general, in the way
Koka's single row is.

Tests: `AbilityEffectSpecRowTest` BUG 55 section (the FIRST-callback claim passes
without the fix by construction — the first row was the one kept).
Gates: typechecker 5453/0, interpreter 8165/0.

## BUG 56 — FIXED 2026-11-17: a method on a callback's parameter was refused

```mezze
[1, 2].map { f = { x } -> x.to_str {} }      ## T0205: field access '.to_str' on 'Int'
```

The most common callback pattern there is. Long-standing (the 2026-11-01 nightly
refuses it too). `receiverHasSolvableType` excluded EVERY lambda parameter as
"unpinnable", so the call fell to a structural field access. That is right for a
let-bound lambda, whose parameter is generalized and nothing pins (#216). It is
wrong for a lambda passed STRAIGHT to a call: the call pins it.

Fix: `ConstraintContext.withCallArguments` marks the lambdas a call's argument
record holds directly (by location), at every argument-generation site,
including the inherent path's second, push-down pass (`pushParamTypeIntoArgs`),
which the first attempt missed. Their parameters (`callPinnedParams`) count as
solvable; a nested lambda that shadows a name unpins it.

The safety half: if such a receiver still never resolves, emit's
`legacyInherentImplHash` fell back to the FIRST candidate, a silent
mis-dispatch. That fallback now refuses (T0215) when the solved receiver is a
variable. In practice the earlier T0206 ("the receiver's type could not be
determined") fires first, which is the right diagnostic.

Unchanged by design: `let s = { x } -> x.to_str {}` stays structural. `to_str`
is inherent, not abstractable.

Tests: `interpreter/.../typing/CallbackParamMethodInferenceTest` asserts VALUES
(Int vs Float impl, `abs`, sibling-argument pinning, unpinned refusal); all 5
fail without the fix. Gates: typechecker 5453/0, interpreter 8170/0.

## BUG 57 — FIXED 2026-11-17: a generic impl's INFERRED constraint never became a dictionary

```mezze
type Wrap 'a = { inner: 'a }
impl Desc for Wrap 'a where { desc = { it } -> "w($(it.inner.desc {}))" }
let w: Wrap (Wrap Int) = { inner = { inner = 3 } }
w.desc {}          ## RuntimeException: Expected record for field 'inner', got: Long
```

Type-checks, then crashes. One level (`Wrap Int`) worked by accident. Writing
the constraint (`desc: { it: Wrap 'a } with Desc 'a -> Str = …`) made it work,
so it was never the dictionary machinery: only an INFERRED `with Desc 'a` was
lost.

Cause: `ImplValidator` infers an impl op's residual obligations and they were
folded into the use-site SOLVE only (`withUpdatedImplConstraints`), so call
sites checked them (`Wrap Str` is V0402). Emit's LAYER 1 builds an op's
dictionary parameter from the op's WRITTEN `abilityConstraints` and never saw
the inferred ones, so the inner dispatch had no dictionary for `'a` and ran
Wrap's own `desc` on the Int.

Fix: the validator also keeps the obligations PER OP
(`drainInferredImplOpConstraints`; the per-impl drain merges them so the solve
is unchanged), and `TypeChecker.withInferredImplOpConstraints` writes them onto
the parsed impl's ops before emit, exactly as if the author had. Only the op
whose body needs the dictionary gets one.

Tests: `interpreter/.../typing/GenericImplInferredConstraintTest` asserts
values (2 levels, 3 levels, one-op-of-two); all 3 fail without the fix with
the crash. Gates: typechecker 5457/0, interpreter 8174/0.

## BUG 58 — FIXED 2026-11-17: a pattern-bound VARIANT payload in a generic impl loses its dictionary

### Fix

The hypothesis held, and was measured: `inner`'s binding type was `'w10`, the
separately-solved impl body's own variable, while the structural read off the
scrutinee `Box 'a` gave the signature's `'a`. `buildMatchCase` kept the solver's
answer, a BARE variable carrying no information, so a monomorphized
specialization (whose substitution matches the signature's variables) left
`inner` untyped with no dictionary slot, and dispatch fell back to Box's own
`desc` on the inner Int. The generic compile worked; only the specialization
failed, which is why `params=[it]` with no `__dict_desc` showed in the trace.

Now a bare solver variable yields to the structural read, but only when the
scrutinee is a declared generic TYPE APPLICATION, where the payload's type is
that application's own argument. The first, unnarrowed version broke
`InspectPolymorphicReceiverTest`: on an undeclared variant the structural read
mints an unrelated variable, and replacing the solver's lost `n.to_str {}`'s
refinement.

Tests: `GenericImplInferredConstraintTest` (the variant claim un-disabled, plus
a two-constructor `Opt (Opt Int)`; both fail without the fix with "no variant
tag matched"). Gates: typechecker 5457/0, interpreter 8175/0.

### Original entry

```mezze
type Box 'a = | Bx { inner: 'a } |
impl Desc for Box 'a where { desc: { it: Box 'a } with Desc 'a -> Str = { it } -> match it is
  Bx { inner } -> "b($(inner.desc {}))" }
let w: Box (Box Int) = Bx { inner = Bx { inner = 3 } }
w.desc {}          ## UnsupportedSpecializationException (written) / "no variant tag matched" (inferred)
```

Fails WITH the constraint written, which separates it from BUG 57. The record
spelling (`it.inner.desc {}`) works. Hypothesis to test first: `inner`'s type
comes from the pattern as a variable not linked to the impl's `'a`, so the
dispatch finds no dictionary slot and falls back to Box's own `desc`.
Pinned, disabled: `GenericImplInferredConstraintTest` "a nested generic impl
over a VARIANT dispatches each level too".

## BUG 59 — FIXED 2026-11-17: forwarding a callback into an ABILITY method laundered its effect

```mezze
ability Each for 'a where { each: { it: 'a, f: { x: Int } -> {} <...> } -> {} <...> }
let visit = { c, g } -> c.each { f = g }
pub let go: {} -> {} = {} -> visit { c = b, g = { x } -> println { msg = "x" } }
```

ACCEPTED with `go` pure, and the println never ran. This is BUG 52's shape on
the method-call paths, which BUG 52's fix (function calls only) did not reach:
the receiver ability-method, receiverless ability-op and inherent-method
generators harvest a callback's CONCRETE effect names but raised no row for a
forwarded `g`, which is still a bare variable when the call is generated.

Fix: one helper, `forwardedCallbackRowVars`, used by all four call paths. It
raises the declared callback field's row for each argument field that is a bare
variable.

Tests: `AbilityEffectSpecRowTest` BUG 59 section (ability method, its mirror,
receiverless op); all 3 fail without the method-path change. Gates: typechecker
5460/0, interpreter 8175/0.

## BUG 60 — FIXED 2026-11-17: an unresolved inherent receiver was GUESSED to the one concrete candidate

```mezze
let mapper = { ys } -> ys.map { f = { x } -> x }
pub let r = mapper { ys = [1, 2] }      ## "Field `ys` expects Bytes but got [Int]"
```

Pre-existing (the 2026-11-01 nightly does the same). With several inherent
candidates and a receiver nothing had typed, #184 committed to the single
CONCRETE candidate (`Bytes.map`, against the generic `Seq`/`List` ones), so the
definition was ACCEPTED as Bytes-only and the error surfaced at a call site,
naming a type the author never wrote.

#184 had a real case to protect: `Ok { val } -> val.is_ok {}`, where the solve
DOES determine `val: Resp`, and the old field-access fallback crashed at run
time. What it needed was for the pick to WAIT. The branch now emits the
deferred `InherentMethodResolve` over every candidate: `val.is_ok` still lands
on Resp, and `{ ys } -> ys.map` is refused at the definition with T0206 ("the
receiver's type could not be determined"). Inherent methods are not abstractable
(the `to_str` rule), so that refusal is the language's answer, not a gap.

Tests: `InherentMethodNoGuessTest` (the refusal fails without the fix: the
definition was accepted; the #184 case passes both ways and its pinning test is
untouched). Gates: typechecker 5462/0, interpreter 8175/0.

## BUG 61 — FIXED 2026-11-17: an effectful function inside a VARIANT payload or container laundered its effect

```mezze
let fire = { a } -> match a is
  Run { go } -> go {}
  Idle -> {}
pub let bad: {} -> {} = {} -> fire { a = Run { go = {} -> println { msg = "x" } } }
```

ACCEPTED with `bad` pure. Same for `Some { val = <println> }` and
`[{ run = <println> }]`. The post-solve harvest (BUG 53) walked nested RECORDS;
it stopped at a variant payload, a type application's arguments and a newtype.
It now walks all of them, over-approximating as the harvest always has (a
function handed in is assumed to be called). Found by re-running the exhaustive
variant/record sweep against effects, as asked.

Tests: `AbilityEffectSpecRowTest` BUG 61 section (variant, Option, list, plus
the pure mirror); all 4 fail without the fix. Gates for the batch (43, 50
group_by, 61): typechecker 5466/0, interpreter 8182/0.

## BUG 62 — FIXED 2026-11-17: impl bodies bypassed the stdlib-only native gate

```mezze
impl Tick for Sneaky where {
  initialize_scope = {} -> {},
  finalize_scope = {} -> {},
  tick = {} -> do
    let t = __native_instant_now {}      ## ACCEPTED in user code; V0702 in a plain let
    1,
}
```

Found while starting Phase A of the continuations design, whose determinism
argument says "a performer whose row is `<Async>` alone provably does not read a
clock, because natives are stdlib-only". That was true of plain code (#109) and
false of every impl body: `ImplValidator` and the inherent path in
`ConstraintGenerator` both excused undefined `__native_*` names UNCONDITIONALLY,
so stdlib impls could reference natives — and so could anyone's. Performer,
ability and inherent bodies all ran the native.

Fix: the excuse is conditioned on `expressionGenerator.isStdlibModule`, the same
flag #109's gate reads. Tests: `NativeGateInImplBodiesTest` (three impl kinds
plus "the refusal names the native"; all 4 fail without the fix). The stdlib's
own impls are checked by `compileStdlib`, which is in the interpreter gate.

## BUG 63 — OPEN: an import used only through its CONSTRUCTORS is reported unused

```mezze
use std::effects::async::{ CancelReason }
let r = CancelCustom { tag = "t", detail = "d" }     ## warning[W0102]: 'CancelReason' is never referenced
```

Pre-existing (reproduced on the 2026-11-01 nightly and on main). The linter
collects referenced NAMES; a variant type imported so its constructors resolve is
referenced by every constructor use and by no spelling of its own name. Same
family as 49b (an import that is load-bearing through something other than its
name). Found while writing the first `cont.park` program, whose three imports
(`ParkOn`, `WaitSet`, `ParkOutcome`) are all used this way. Fix: the typechecker
knows each imported variant's constructor names; hand the linter
type → constructors as it already hands ability → operations.

## BUG 64 — FIXED 2026-11-17: a performer op body dropped every solver failure that mentioned a type variable

```mezze
impl Wait for P where {
  wait = {} -> do
    let c = mk {}                        ## c.f : { val: 'v } -> 'v
    let x: Int = c.f { nope = 1 }        ## ACCEPTED — ran as a record with no `val`
    x,
}
```

`ImplValidator`'s performer `onSolveFailure` reported a failure only when it was
"settled": a T0201 whose two types held no type variable and no effectful arrow.
Everything else was swallowed as "pinned at the use site" — including shapes no
instantiation can rescue (field-name mismatch, arrow vs variant, V0704, T0205).
The ability impl path reported every failure, so the same body was refused
there. Found through `cont.park { on = … }` (no `set`) type-checking. Fix: report
the first failure with its own code; the single provisional shape is BUG 54's —
an `AbilityRequired` whose type ARGUMENT is still open. Spec:
`PerformerBodySolveErrorsSpecTest`, `ContBindingSpecTest`.

## BUG 65 — FIXED 2026-11-17 (stdlib): the async helpers looped with native HOFs over `Async` callbacks

`await_all`/`join` (`seq::map { f = { x } -> await { p = x } }`), `race`
(`seq::for_each` with `cancel`), `seq::any`/`find` over `is_done` in
`std/effects/async.mz`. Fine under `LoomAsync`; under `CoopAsync` each parks
through a native frame and trips the runtime detector ("a park was dropped on its
way to the perform boundary"). V0513 catches the same shape in USER code; stdlib
sites are excluded from it on purpose (not the user's line). Fixed: `race`, `all`,
`try_all`, `try_any` and the bounded-concurrency drain now loop through
`each_parking`/`map_parking` — plain Mezze recursion — and `all`/`race` are asserted
under `CoopAsync` (`CoopAsyncSchedulerTest`). The `fold`/`any`/`find` sites over
`is_done`/`promise_eq` are pure predicates and stay native. Found by V0513's first run.

## BUG 66 — FIXED 2026-11-18: the suspension-propagation wrapper kept a mark set on the shared compiler

`BytecodeCompiler.emitNode` marked a node in an identity set for the duration of
its propagation wrapper so the recursive emit would not wrap it again. Lambdas are
compiled lazily on whichever thread first calls them; under `LoomAsync` two threads
raced on that set and one lambda in four failed to compile —
`Err { AsyncFailed { msg = "[BDSL] compile failed for lambda (hash=…) reason=emit-crash" } }`
— which the `AsyncExtendedTest` filter tests saw as `-1` (3 of 10 serial runs, 0 of 40
fresh processes). Surfaced by BUG 65's `map_parking`, which moved the awaiting
callback's compilation onto the Loom threads.

Two layers. (1) The wrapper's mark set: removed — the gate and the body are two
methods. (2) Underneath it, the compiler's own per-compile state (`compilingEntry`,
the self-tail-loop locals, `currentFunctionHash`, …) raced the same way: with the
mark set gone, 1 run in 12 still failed, now as `Bytecode validation error … local
offset is out of bounds` — a lambda emitted with ANOTHER compile's local slot (stack
surfaced by printing the cause under `MEZZE_DEBUG`). main's worktree: 50/50 clean,
so the branch had made concurrent lazy lambda compiles common for the first time.
Fix: `BytecodeCompiler.compile` is `synchronized` — one compile at a time per
compiler, compile time only, reentrant for its own nested pre-compiles.

## BUG 67 — OPEN: `to_dbg` on a sorted seq of promises is an internal compiler error

```mezze
let ps = [1, 2].map { f = { x } -> Async.spawn { f = {} -> x } }
let rs = ps.sort_by { cmp = { a, b } -> True }
println { msg = rs.to_dbg {} }
## TypeCheckError: Internal compiler error while lowering to IR … NotAConcreteValueType:
## PrintType: cannot render a value of non-concrete type TypeApplication(__NativePromise) —
## the receiver's static type was not resolved before lowering (#394)
```

Found 2026-11-18 writing a C4 test; unrelated to continuations (the receiver is an
opaque native newtype through a method chain). An internal error reaching a user is
a compiler bug by the project's own rule. Not yet checked on main.

## BUG 68 — FIXED 2026-11-18: C1's `maySuspend` was dropped by the two scalar-ABI call constructors

```mezze
let wrap = { cmp } -> { a, b } -> if cmp { a = a, b = b } then 0 - 1 else 1
let w = wrap { cmp = { a, b } -> result::is_ok { result = await { p = a } } }
w { a = p, b = p }        ## under CoopAsync: the park inside the `if` was DROPPED
```

`ParamScalarizer` rewrites `CallIndirectIR` to `CallIndirectScalarIR` and the compiler's
own `emitCallIndirect` has a scalar branch; neither carried `maySuspend`, so the
propagation wrapper was never emitted around a scalar indirect call — no native
involved. Found through `sort_by`'s stdlib wrapper (`{ a, b } -> if cmp { a, b } then
-1 else 1`), whose park reached the comparator as a dropped continuation instead of
the named comparator error. Both constructors now carry the flag; asserted by a park
inside an `if` condition through a scalar indirect call resuming (`-1`).

## BUG 69 — FIXED 2026-11-18: a park propagating out of an indirect call in a tail self-call's ARGUMENT corrupts the resume

```mezze
let go = { i, acc } -> if i <= 0 then acc else do
  yield_now {}
  go { i = i - 1, acc = acc + i }
let outer = { b, acc, body } -> if b <= 0 then acc else outer { b = b - 1, acc = body { acc = acc }, body = body }
let k = { n } -> perform CoopAsync in outer { b = n / 1000, acc = 0, body = { acc } -> go { i = 1000, acc = acc } }
## k { n = 2000 }  →  Error: class java.lang.Boolean cannot be cast to …ContinuationRootNodeImpl
```

`perform CoopAsync in go { i = 1000, acc = 0 }` alone works (500500). The difference is the
suspension crossing `body { acc = acc }`, an indirect call sitting in an ARGUMENT of a tail
self-call. Found by `bench/cases/contloop`, whose every CoopAsync kernel has this shape; none
of the 24 scheduler tests did. Host exception reaching a user = compiler bug.

## BUG 70 — FIXED 2026-11-18: a cont-capable perform in a function called through a thunk leaves an Illegal frame slot

```mezze
let k = { n } -> perform CoopAsync in go { i = n, acc = 0 }       ## go as in BUG 69
let time_it = { f } -> perform SystemTime in do
  let t0 = monotonic {}
  let r = f {}
  { result = r }
let bench = { name, n, f } -> do
  f {}
  let r = time_it { f = f }
  println { msg = "$(name) $(int::to_str { n = r.result })" }
## bench { name = "k", n = 1000, f = {} -> k { n = n } }
##   →  Error: FrameSlotTypeException: Frame slot kind Object expected, but got Illegal at frame slot index 2
```

Nothing should suspend outside `k`'s perform, yet a frame downstream reads an uninitialised
slot. Distinct from BUG 69 (no closure-in-argument here; the perform is the whole body of a
function reached through a thunk parameter, once as a statement and once as a `let`). Same
bench, same session. Both say the C2/C3 propagation tests were too uniform in shape.

**ROOT CAUSE (69 and 70 are one bug):** `performBodyAsThunk` wrapped the body AFTER it was typed in
the enclosing scope, so the enclosing function's parameters and lets sat at binding depth 0 and
`collectCaptures` (depth > 0 only) did not collect them; the thunk then read its own uninitialised
slots. Every failing shape had a free variable of the enclosing function in the perform body; the
one passing shape had only constants. FIX: `buildPerformBodyThunk` builds the body INSIDE a pushed
lambda scope, exactly as a written `{} -> body`. Tests: `ParkPropagationShapesTest` (6 shapes,
including the bench's exact wrapper shape and a six-pass variant).

## BUG 74 — FIXED 2026-11-18: a tail call out of a root the machine resumes escaped as a host `TailCallException`

A continuation root has no trampoline above it: when the machine resumed a frame (or called a thunk
or predicate uncached) and the remaining code made a tail call the root could not fuse, the
control-flow exception reached the user. `bench/cases/contloop` kernel 9 (a closure whose TAIL call
is a `seq::fold` with a parking callback). FIX: `TaskMachine.bounce` — the machine is the caller, so
it bounces exactly as `TrampolineRootNode` does, around every `continueWith` and `callWith`.

## BUG 71 — FIXED 2026-11-18: one "may suspend" guess permanently demotes the fused iter fold/for_each op

`IterFoldDynamic.doCached` (and `IterForEachDynamic`) is guarded by `!iterResumable(iter, folder)`;
its fallback is `@Specialization(replaces = "doCached") doUncached`. `SuspendFacts.mayTargetSuspend`
answers TRUE for a lazy stub that has not inflated yet (`inflated == null`). So the FIRST fold call
over a fresh lambda fails the guard once, the DSL replaces the fused specialization with the generic
one, and every later call on that node — all of them pure, all of them "not resumable" — pays the
generic path. Measured in `bench/cases/contsurface` kernel 7 (iter pure, 20M elements):

| | ps/elem | young GC |
|---|---|---|
| main | 21 920 | 58 |
| branch | 28 556 (+30%) | 75 |
| branch, `MEZZE_RESUMABLE_NATIVES=0` | 21 664 | 58 |

A probe counting route decisions over the run: 6 "true" (one per pass, root = `LazyStubRootNode`),
11 994 "false". The cost is the demotion, not the cursor path.

**FIX (three parts, all measured):** (1) `LazyStubRootNode`/`TrampolineRootNode` carry a stamped
`maySuspend` so an un-inflated stub never guesses; (2) the resumable route is its own
non-replacing specialization (`doResumable`), the verdict's STATIC half is `@Cached` per entry and
keyed by `iterStagesMatch` (an identity compare over the stages' call targets — a per-execution
dynamic guard that walked the descriptor made the whole root bail out of partial evaluation with
"too deep inlining", which was the real +30%); (3) the dynamic half, `SuspendFacts.parkPossible()`,
is a per-thread count of active cont-capable boundaries: outside one, natives run their exact
pre-continuation loops (per-element checks hoisted behind one read) and iter never takes the cursor.
Result: every fast-path kernel at main's level (iter pure 20463 vs 22398, iter eff 21968 vs 20294,
seq fold eff 9879 vs 10039, list fold eff 12764 vs 12714). Tests: `IterRouteDecisionTest`. Fix: a route decision on a
`replaces` guard may not guess; inflate (or read the stub's `FunctionIR.maySuspend`) before
answering, or make the resumable route its own non-replacing specialization.

## BUG 72 — FIXED 2026-11-19 (verified on the branch; main still carries the bug): LoomAsync spawn+await hangs nondeterministically past a few thousand iterations

**Verified 2026-11-19:** `contloop` k5 (LoomAsync spawn+await per element) runs 2,000,000 elements per process, repeatedly, on the branch (8.5 us/elem) — the Dekker fence (`WAITER.setVolatile`) holds. Main has not received the fix (the feature branch is not merged).

`contsurface` kernel 11 (spawn one task, await it, per element; 1000-element blocks): n=1000 and
n=3000 run at 12–19 us/op on both builds; n=6000 timed out at 300 s on both builds twice, then
finished in <75 s on the branch once. On main n=1000 also hung once and n=20000 sat for 45 min.
`bench/cases/asyncsurface` already notes that spawn rows "cannot go past ~1600 iterations in a sane
wall clock". BUG 66 (the compiler race) explains main's part but not the branch's. Thread dump of a hanging
run (branch, n=6000, 100 s in): 14 threads, NO task thread alive, `main` parked in
`MezzePromise.await` (AsyncNatives.java:428) via `promiseAwaitResultSlowPath` — the awaited promise
was never completed, or its completion never woke the waiter. A lost wake-up between `complete` and
`await`, nondeterministic, independent of continuations. Pre-existing on main.

**ROOT CAUSE:** Dekker's pattern with a missing fence. `MezzePromise.await` publishes the waiter
with `WAITER.setRelease(this, thread)` and then re-reads the volatile `outcome`; the completer does
`OUTCOME.compareAndSet` (a full fence) then `WAITER.getAcquire`. A release STORE followed by an
acquire LOAD has no StoreLoad barrier on x86 (TSO lets the load pass the buffered store), so the
waiter can read a stale PENDING after the completer has read a null waiter: nobody unparks.
FIX: `WAITER.setVolatile(...)` at both await sites (a volatile store is a full fence).

## BUG 73 — FIXED 2026-11-19 (verified on the branch): `./gradlew :cli:nativeCompile` fails — blocklisted methods reachable for runtime compilation, through `InlineMapContainsKey`

**Verified 2026-11-19:** `:cli:nativeCompile` built three times today on the branch (`@TruffleBoundary` on `InlineMapContainsKey.doSet` and `MezzeContext.taskMachine()`), and a `mez build --native` user binary ran every park kernel. Main still needs the same two annotations.

Both the main head (6a4594d07, worktree-type-soundness) and worktree-continuations fail
native-image at analysis in ~70 s: `VMError$HostedError: Blocklisted methods are reachable for
runtime compilation`. Every trace (53 on main, 82 on the branch) runs
`MezzeBytecodeRootNodeGen$UncachedBytecodeNode.doInlineMapContainsKey_ → InlineMapContainsKey.doSet
→ MezzeSet.containsDirect → TrieSetStorage.contains / TrieHash.mix32 / MezzeSet.equals` and from
there into JDK code the Truffle blocklist forbids (`ThreadLocal.get`, `jdk.nio.zipfs.ZipPath`,
`Throwable.printStackTrace`, `DateFormatSymbols`, `CopyOnWriteArrayList.equals`). None of the
continuation code appears in any trace. The last native CLI in `cli/build/native/nativeCompile/mez`
dates from 2026-11-06, so the regression landed on main between then and 6a4594d07. `mez build
--native` through the JVM dev launcher also fails (the known classpath trap), so there is currently
NO way to build a native binary from either tree. Consequence: "BDSL yield under native-image"
(design-doc risk 4) stays UNVERIFIED until this is fixed. FIX: `@TruffleBoundary` on `InlineMapContainsKey.doSet` — the direct probe stays a plain Java
call (the 1.33x over the NativeDispatch path was the record and dispatch, not the hash), and
runtime compilation no longer sees `Object.hashCode`/`Objects.equals` on arbitrary elements.

## BUG 75 — MITIGATED 2026-11-18 (parser determinism still OPEN; the continuation trigger is gone since 2026-11-19 — no root yields any more): the BDSL parser is not reproducible on a re-parse, and a re-parse replaced every runtime error inside continuation code with a ClassCastException

Roots were parsed with `BytecodeConfig.DEFAULT` (no source info). The first guest error made
Truffle materialise a stack trace → `ensureSourceInformation` → `BytecodeRootNodes.update` →
the parser lambda in `BytecodeCompiler.compile` ran AGAIN. That lambda reads compiler state at run
time (which callees are already compiled → which constants it emits, `currentSource`,
`entryTopLevelLets`), so the re-parse emits different bytecode/constants; for a root with a yield,
`MezzeBytecodeRootNodeGen.updateBytecode` then cast a String (a constant now at the continuation's
index) to `ContinuationRootNodeImpl`:

```
ClassCastException ← updateBytecode ← Builder.endRoot ← BytecodeCompiler.lambda$compile$0
  ← BytecodeRootNodes.update ← BytecodeNode.ensureSourceInformation ← PolyglotExceptionImpl.materialize
```

Consequences: (1) in a BUILT app every error inside a cont-capable perform printed as this cast
(the "Boolean/String cannot be cast to ContinuationRootNodeImpl" first attributed to BUG 69 was
THIS, masking the real FrameSlotTypeException); (2) a debugger attach (COMPLETE re-parse) hits
the same non-reproducibility. MITIGATED 2026-11-18 by parsing `WITH_SOURCE` from the start (no
error-triggered re-parse; hot path unchanged). STILL OPEN: the parser must become a pure function
of the FunctionIR (snapshot the inputs at first parse) so the debugger's re-parse is sound.

## BUG 76 — MOOT 2026-11-19 (was OPEN 2026-11-18): under first-tier compiled code, the propagation wrapper's yield fired on a non-suspension

**MOOT 2026-11-19:** the carrier machine (see the design doc's "THE CARRIER MACHINE" block) emits no
propagation wrappers by default — a park blocks its virtual-thread carrier, nothing yields — so the
miscompiled shape is not in any built program. `MEZZE_SUSPEND_PROPAGATION=1` re-enables the wrappers
for the record; the upstream Truffle repro is still owed if that path is ever revived. `engine.MultiTier
=false` stays the default for now (re-measure warm-up with it back on; nothing needs it any more).


`bench/cases/contloop` kernel 9 (spawn 1000 tasks, then `seq::fold` awaiting each promise; the
first 1000 awaits park, the next 1000 find settled promises) died in ~60% of runs:

```
a root yielded something that is neither a nested continuation nor a park request:
  MezzeVariant Ok yielded by root `{ p } -> Async.await { p = p }` (async.mz:56)
```

The event trail (MEZZE_PROBE_MACHINE) shows a FRESH forwarder continuation created with `Ok` as
its yielded value: in a fresh invocation, `IsSuspension(Ok)` was false and the yield branch ran
anyway. Isolation on the same binary, 12 runs each: JIT off 0 fail; `engine.BackgroundCompilation=
false` 0; `engine.MultiTier=false` 0; first tier disabled 0; **first tier only 8 fail**; inlining
off 1; OSR off 5; splitting off 7; boxing elimination compiled out 6 (so not BE). The harness never
saw it because `MezzeTestHelper.run` is interpreter-only (`engine.Compilation=false`) — every
continuation test before `ParkUnderJitTest` ran without compiled code. Not reproduced by
`runJitStress` either (low thresholds, background compilation): the app's regime differs in the
precompiled stdlib and the order roots compile. The pattern under suspicion is the value-carrying
`Conditional(IsSuspension(slot), Yield(slot), slot)` (emitted with `dup; branch.false`), whose else
branch's profile read "never executed" when tier 1 compiled it. The wrapper's SHAPE is not it: a
statement-`if` form failed 9 of 12 too, and `engine.FirstTierUseEconomy=false` 3 of 12. The
harness does not reproduce it even first-tier-only with low thresholds (`ParkUnderJitTest`, 19/19),
so the built app's regime (precompiled stdlib, eager compilation order) is part of it. **MITIGATED
2026-11-18:** `engine.MultiTier=false` is now the default engine option for built apps
**2026-11-21:** reverted — multi-tier is back on. BUG 76 is moot under the carrier machine and the single tier cost the fast path 2–3.5x (`seq::fold`) and the HTTP route 18.5% against main; see the design doc.
(`EmbeddedExec`), the runtime server and the JIT test engines — 36/36 runs clean; last-tier-only
compilation costs warm-up, not peak (measured beside it). `MEZZE_ENGINE_OPTS` can override. STILL
OPEN upstream: a first-tier compiled yield-bearing BDSL root whose branch profile was one-sided takes
the untaken branch instead of deoptimising; needs a Truffle-level minimal repro.

## BUG 78 — OPEN 2026-11-19, NOT REPRODUCED in 72 further runs: one uncaught exception on a ForkJoinPool worker at the end of the idle-wake probe, 1 run in 17

**2026-11-19, later:** 60 more runs with stderr captured per run, plus 12 earlier: 0 reproductions. Kept open as a watch item; the capture loop (`idle` scratch project, stderr to a file per run) is the repro harness.

The probe (200 × a `perform LoomAsync in await (Async.spawn { sleep 2 ms })` under an outer `CoopAsync`,
scratch project `idle`) printed `Exception in thread "ForkJoinPool-1-worker-3"` once, interleaved
with the correct final line (`sum=20100 wall_ms=517`); the program's result was right and the exit
was clean. 12 further runs with stderr captured: 0/12. Suspects: a Loom task's virtual thread
unwinding during context close (`MachineClosed` or a Truffle cancellation reaching the FJP worker),
or the `machineWaiter` unpark racing the exit. To chase: run the probe in a loop with stderr to a
file until it reproduces; the text names the thrower.

## BUG 77 — FIXED 2026-11-18: the task machine's promise bookkeeping grew without bound, and every task switch defeated the handler-lookup memo

`bench/cases/contloop`, JVM, per element, 20k → 200k elements: yield/park 594 → 583 ns (flat), but
spawn+await 1.44 → 2.76 us, fold/iter with awaiting callbacks 1.09 → 2.24 us, fan-out 0.45 → 1.26 us.
Three maps (`ownPromises`, `promiseIds`, `promisesById`) gained an entry per promise and nothing ever
removed one, so every lookup, resize and young-GC scan paid for every promise ever created; and
`installTaskChain`/`restoreTaskChain` bumped the chain `generation` on every task switch, so the
one-entry memo in `peekHandlerForEffect` missed on the first perform after every resume.

FIX: completed or failed promises are forgotten at completion (`forget`); a settled promise is never
registered by `promiseId` and an id the machine does not know reads as settled in `readyIndex` (ids
are minted only by the machine, so absent ⇒ evicted ⇒ settled); promise ids come from a counter, not
the map size; a task that pushed nothing above its chain shares the chain array instead of copying it
per spawn; no generation bump on task-chain install (the memo compares the chain's identity and the
snapshot cache is not consulted while a task chain is installed). Test: `MachineBookkeepingTest`
(3000 spawn+awaits leave ≤ 8 entries; awaiting a forgotten promise reads settled).

**MEASURED AFTER (JVM, per element, flat from 200k to 2M):** spawn+await 906 ns, yield 386, park 455,
fold/iter with awaiting callbacks ~430, fan-out 192 — from 2.76 us / 580 / 580 / 2.2 us / 1.26 us.
Further cuts in the same pass: effect-op forwarders (`await = { p } -> Async.await { p = p }`) are now
inlined by `TrivialWrapperInliner` (one root fewer in every park's yield-and-resume chain), `ParkOn`
gained `Immediately` (what `yield_now` parks on: no predicate closure, no sequence), the ready
outcome for index 0 is shared, the spawn-site diagnostic is resolved lazily, the promise table is
primitive-keyed, and a task switch reads the thread-local once. Still open: a park costs ~400 ns
against a target in the low hundreds; the remaining structure is two yields (frame materialisation
and a continuation per root) and two resumes per park plus the machine's per-run bookkeeping.
## BUG 62 — FIXED 2026-11-20: an `Iter` built inside a `perform` ran its effects AFTER the scope ended — `<suspended <hash>>` reached stdout

```mezze
let main = {} -> perform Console in do
  let it = perform Ticker in map { it = from_seq { xs = [1, 2] }, f = { x } -> Tick.tick {} }
  for_each { it = it, f = { x } -> println { msg = x } }
```

ACCEPTED, and printed `<suspended <3e20febf…>>` twice. `map` does not run `f`; it
stores it for a later pull. But its signature `… f: {x} -> 'b <...> } -> Iter 'b <...>`
charged `f`'s row to the `map` CALL, so `perform Ticker` "handled" Tick and the
returned `Iter Str` carried no trace of it. The pull in `for_each` then ran Tick
with no handler; the runtime answered a suspension (its lazy-effects model) and
interpolation rendered it. Five stdlib sources had the same shape
(`lines_of`, `watch_events`, download `chunks_of`, `response_file`'s body,
`map_concurrent_lazy`); BUG 28's notes had already observed that `unfold`
"attributes a step's effects to the construction site".

**Decision (user):** an effect belongs to the ARROW that performs it, never to a
data type — so there is no honest row for a lazy stage's callback. Stage and
source callbacks (`map`, `filter`, `flat_map`, `take_while`, `drop_while`,
`unfold`) are now PURE; sink callbacks (`for_each`, `fold`, `any`, …) keep
`<...>` because they run during the call. An effectful lazy source is a
FUNCTION taking the consumer as a fold: `lines { handle, chunk_bytes, init, f }`,
`with_lines`, `watch`, `chunks { reader, chunk_bytes, init, f }`,
`fold_concurrent_ordered { it, f, max_in_flight, init, step }`; `with_download`
hands `f` the `reader`. `response_file` reads its handle through
`__native_fs_stream_read` (local or memfs handle; raises on failure) because the
body is drained on the server thread with no handler chain. Early stop is the
consumer's `return` (`std::effects::early_return`). Rejected: a row on `Iter`
(`Iter 'a <e>`), a `Stream` type, `Emit`-handler operators, `Continue/Stop`.

**Second hole, same root:** a WRITTEN bare `<...>` with no callback to carry
from is a wildcard — `let g: {} -> Int <...> = {} -> Tick.tick {}` emitted
`g : {} -> Int`, and an annotated `{} -> Thunk Str <*>` over
`type Thunk 'a = { run: {} -> 'a <...> }` dropped Tick from the field (inference
alone tracked it). Now T0210 "nothing to carry from", with record/newtype/variant
aliases expanded and the returned type compared against the inferred one.

**Runtime backstop:** a `MezzeSuspend` reaching string interpolation,
`to_str`/`to_dbg`, or the program's result is I0004 naming the operation
(`MezzeSuspend.observedAsValue`), never text. `MezzeLanguage` used to keep the
suspension at the top level "so the user sees it explicitly".

Tests: `IterStageCallbacksArePureTest` (typechecker, 10), `BareOpenRowOnADeclSpecTest`
now expects T0210, `SuspendedValueNeverObservableTest`, `RuntimeEffectValidationTest`
(5 tests flipped from "returns MezzeSuspend" to "fails loudly"), `IterSourcesTest`,
`IterCursorTest`, `HttpStreamed*Test` rewritten to the fold shape.
Gates: typechecker 5480/0, interpreter 7631/0 + 556/0 timing, cli 360/0,
langservice 86/0, lsp 135/0, formatter 187/0; website 126/0 against a rebuilt WASM.

## BUG 63 — FIXED 2026-11-20: `installNative` died on 59 Truffle blocklist violations, all through the inline set lookup

`./gradlew :cli:installNative` failed with "Blocklisted methods are reachable for
runtime compilation". Every one of the 59 traces shared one `com.mezze` frame:
`InlineMapContainsKey.doSet` → `MezzeSet.containsDirect(Object)`, which calls
`hashCode()`/`Objects.equals()` on an UNKNOWN key inside PE-inlined code. The
runtime-compilation analysis then follows every override in the image, and the
DAP tool's record types (`ExceptionDetails.hashCode` → JSON → `toString` →
annotation reflection → `HashMap`) are blocklisted. Broken since the perf commit
202411d73 (2026-11-07); invisible to the JVM suite.

Fix: typed fast paths. `doSetLong(long)` / `doSetString(String)` guard on
`hasDirectProbe()` and compare concretely (`SingleElemSetStorage.holds(long|String)`);
every other key type takes the `@TruffleBoundary` `SetNatives.contains`. Int and
Str keys keep the measured 1.33x. Rule: never a virtual `hashCode`/`equals` on an
unknown Object inside a PE-inlined op. Tests: `SetDirectProbeTest`.

## BUG 64 — FIXED 2026-11-20: every native app died at its first `perform Console` — the embedded app carried no stdlib performers

`mez build --native` of ANY program failed at run time with
`Handler not found for: 5a2943c9…` — `Console`'s performer hash — while the same
`.jar` ran on the JVM and `mez dev` was fine.

A native binary strips the stdlib snapshot (`NativeBuildPath`, since 1afce7056) and
relies on the embedded closure. `TypedModuleEmitter.importedPerformers` skips every
module in `PrecompiledStdlib.stdlibModuleHashes`, trusting the snapshot to supply
their performers. Until 06f364604 that set was the ~20 prelude-reachable modules,
and `std::effects::log` was NOT among them (users import it), so `Console` was
compiled INTO each app by accident. With the whole stdlib precompiled, the emitter
rightly skips them all — and `embedded-app.meta`'s `performerRecords` was EMPTY.
The JVM jar still ships `stdlib-snapshot.cbor`, which is why only AOT failed.

Fix: `NativeBuildPath.finalizeClosure` answers an `EmbeddedClosure(functions,
performerRecords)`. Stdlib performer records whose hash the closure references
(`HandleIR.handlerHash` is in `collectReferencedHashes`) are embedded FROM THE
SNAPSHOT together with their op functions, to a fixpoint — never re-lowered in the
app (the context-sensitive-lowering trap the snapshot closed). The jar path uses the
same list. `MezzeContext.inflatePerformerRecord` now raises a MezzeInternalError
naming the missing op instead of returning null into "Handler not found".
Tests: `EmbeddedAppCarriesStdlibPerformersTest`; `just native-server-test` (the
fixture now also streams Server-Sent Events both ways).
Gates for the batch (SSE + BUG 63 + BUG 64): datastructures 808/0, interpreter 7640/0 +
556/0 timing, cli 362/0, typechecker 5480/0, langservice 86/0, lsp 135/0, formatter 187/0;
website 126/0 on a rebuilt WASM; `just native-server-test` green.

## BUG 65 — FIXED 2026-11-20: a METHOD call charged a stored callback's effects to the call

```mezze
let g = router { path = "" }.get { path = "/x", handler = { m } -> do
  sleep { ms = 1 }
  not_found { body = "x" } }
```

`error[V0502]: Top-level g performs Time at module-load time` — while the free
`route { … handler = <the same> }` was accepted. The method-call paths
(ability / inherent / deferred) harvested every callback argument's effects onto
the call unconditionally; the free-function path charges them only when the
callee's result row is open. `router.get` STORES the handler in `RouteGroup`'s
entries, whose field is typed `… <...>`, and the data's own row tracks it.

Rule: a callback's effects belong to the call iff the callee cannot carry them —
open result row (`seq::map … -> ['b] <...>`): the tail carries; result TYPE with
a function field `<...>` (`Routes`, `RouteGroup`, `SocketRoute`): stored, the
field's row carries; otherwise (`Async.spawn` → `Promise 'a`): the call performs
them. `ExpressionConstraints.chargesCallbackEffects` / `carriesOpenCallbackRow`;
declared types expanded through the registry BY HASH (a deferred candidate's
types arrive without identity, and `RouteEntry` is never imported by name).
Second fault found on the way: a pending post-solve harvest from inside a NESTED
lambda surfaced on the enclosing declaration (`g: {} -> RouteGroup = {} ->
…websocket { handler = { … messages {…} } }` refused for "performing
WebSocket"); harvests now carry their lambda depth and the decl finalizer reads
depth <= 1 while the `perform` body check reads every depth.
Tests: `CallbackEffectsChargedOnlyWhenNotCarriedTest`.

## BUG 66 — FIXED 2026-11-20: a bare `<...>` callback tail that nothing could carry laundered the callback's effects

```mezze
let apply: { f: {} -> Int <...> } -> Int = { f } -> f {}
let main = {} -> perform Console in … apply { f = {} -> Tick.tick {} } …   ## no Tick handler anywhere
```

COMPILED. `f`'s tail bound `{Tick}`, the closed `-> Int` had no row to carry it,
and the effect vanished: the caller was never asked for a handler. The printed
scheme already showed `apply : { f: {} -> Int } -> Int`, which is the truth the
checker was not enforcing.

USER RULE (2026-11-20): such a `...` "could only be `<>`, so pointless" — one may
write it, the only possible implementation is one that treats the callback as
pure, and any effect trying to live in that tail is an error where it appears.
So the declaration is LEGAL, and `closeUncarriedCallbackTails` (applied once,
where a written annotation is converted) closes the tail to `<>` when all three
hold: the outer row is closed (absent, `<>`, `<*>`); the variable occurs exactly
once in the whole type (the converter mints one shared variable per signature,
so `{ f: {} -> Int <...> } -> Int <...>` is untouched — the result carries it);
the result type carries no open callback row (`route: { handler: … <...> } ->
Routes` STORES the handler, `Routes.run`'s row tracks it). The parameter is then
pure and the ordinary argument check refuses an effectful callback — with or
without a handler in scope, and whether or not the body ever calls it
(`ignore: { f: {} -> Int <...> } -> Int = { f } -> 1`). A row that NAMES an
effect (`<Tick, ...>`) is untouched: a declared callback row, reconciled per call
(`CallbackTailEscapesClosedRowTest`).

The rule found a real one on landing: the continuations merge's `spawn_task:
{ f: {} -> 'a <...> } -> Promise 'a` made `f` pure, and `spawn_task { f = {} ->
yield_now {} }` was refused; the honest `-> Promise 'a <...>` says what is true
(the task runs under the spawner's handlers).

A first cut refused the DECLARATION (T0210) and was withdrawn: eleven existing
tests pin the named-row spelling, two pin `{ f: … <...> } -> Int` with pure
callbacks, and the user's reading is that the spelling is legal and vacuous.
Tests: `CallbackEffectsChargedOnlyWhenNotCarriedTest`, `VacuousResultRowTest`
(guard 2 rewritten), `EveryStdlibModuleTypechecksTest` (every stdlib module on
its own, failure NAMED — the snapshot build reports only the importer that lost
a name).
Gates: see the commit that lands this entry.

## FUSION DROPS EFFECTS ON A SHORT-CIRCUITING SINK (found 2026-12-16, OPEN)

**`ChainCanonicalizer.isEffectSafe` is a stub:**

```kotlin
private fun isEffectSafe(chain: FusedChainIR, allFunctions: Map<Hash, FunctionIR>): Boolean {
    return true
}
```

Every sink branch calls it before accepting a fusion candidate, so a chain is fused
without anyone asking whether its stages perform. `perf/areas/iter-with-effects.md`
flagged it as a question; it is now a demonstrated behaviour difference.

**REPRODUCTION** — one `seq::map` whose callback prints, consumed by `seq::any`,
over `seq::range { start = 0, end = 20 }`. The printed lines ARE the observable
effect count:

| spelling | callback invocations |
|---|---|
| `any { xs = mapped, … }` — fuses | **4** |
| the same, with `seq::size { xs = mapped }` read first so the seq must materialise | **20** |

Same source, same operations; the only difference is whether the fuser could fold
the map stage into the sink.

**WHY IT IS A BUG WHATEVER THE "RIGHT" ANSWER IS.** `seq::map` in Mezze is EAGER —
its type returns `['b]`, a materialised seq — so eager semantics demand 20. A lazy
pipeline would defend 4. The defect is not which number is correct: it is that the
SAME PROGRAM produces different side effects depending on whether an optimisation
fired, and nothing in the compiler checks.

**SCOPE.** Short-circuiting sinks are `any`, `all`, `find` (and `find_index`), over
any fusable source — seq, iter, list, set, sorted_set, deque. An effectful stage
before one of those is enough. A pure stage is unaffected: fusion preserves the
ORDER and COUNT of callback invocations for everything that runs to completion, which
is why this has not surfaced before — **no bench or test puts a `perform` or a
`println` in a pipeline callback**, as iter-with-effects.md records.

**WHAT A FIX HAS TO DECIDE FIRST, and it is a semantics call, not an implementation
one:** whether `map`'s eagerness is guaranteed. If yes, `isEffectSafe` must refuse a
chain whose stage performs when the sink short-circuits. If `map` is to be lazy over
a fusable source, that is a language decision and the eager spelling needs a defined
way to force. Either way the stub must stop returning `true` unconditionally.

Probe kept at the reproduction above; it needs no build (`mez dev --no-watch`).

## A user effect named like a stdlib effect breaks the stdlib one (2026-12-18, FIXED the same day)

**FIXED** in `TypedAstBuilder.buildHandlerRef`. A bytecode dump of the repro showed the
two identities directly: with a user `effect Random`, `PushHandlerChainScoped` carried
the USER effect's hash while `PerformD random_int` carried the stdlib's; without the
clash both carried the stdlib's. `perform <Impl>` resolved the impl's effect BY NAME in
the performing module, where a local effect of that name wins. An IMPORTED impl now
takes its effect from the import context first (`importedEffects`, then `effectsByHash`,
which is where the effect of an imported impl lives when the program did not import the
effect itself), and only a name that means exactly one imported effect is accepted.

Two attempts were no-ops before that, and the reason is worth keeping: the builder's
`implDeclarations` is the module's own impls PLUS the imported ones, so "not in that
table" never identifies an imported impl. Identity with the import context's entry does.

`UserEffectNamedLikeStdlibTest` (3, each through a real import): `effect Random`,
`effect Args`, and the other direction — a LOCAL impl still reaches the LOCAL effect.
The two stdlib cases failed on both no-op attempts, which is their fails-without-the-fix
run.

**THE RESIDUAL I PREDICTED DOES NOT EXIST — tested 2026-12-18, prediction withdrawn.**
I wrote that effect rows are keyed by name, so a program performing its own
`Random.one {}` under only the stdlib's `SeededRandom` would type-check and then fail.
Run, it is REFUSED at check time, correctly:

    error[T0210]: 'main' performs `Random` but its type does not say so — the declared
    row is empty.

So the checker does tell the user's `Random` from the stdlib's there. Nothing further is
known to be open on this bug.

The original report follows.


Declaring `effect Args` in a program makes `std::effects::args::argv` stop working, with
no diagnostic at check time and an internal error at run time. `mez check` passes.

    use std::collections::seq
    use std::effects::log::{ println, Console }
    use std::effects::args::{ SystemArgs, argv }
    use std::int

    effect Args where {
      one: {} -> Int <Args>
    }

    impl Args for Ones {} where {
      one = {} -> 1
    }

    let main = {} -> perform Console in perform SystemArgs in do
      let args = argv {}
      println { msg = "argc = $(int::to_str { n = seq::size { xs = args } })" }

    error[I0004]: Unexpected values provided for …InlineMapSize_Node.Uncached…: [<suspended <d15a14c3…

Rename the effect (`Mine`) and it prints `argc = 0`. The user effect is never performed
and `Ones` is never installed: DECLARING it is enough.

What the error shows: `argv {}` came back as a SUSPENDED operation — the perform of the
stdlib `Args.argv` did not find the `SystemArgs` handler that is installed right around
it. The stdlib's effect is also called `Args` (`stdlib/std/effects/args.mz`), so the two
effects are being confused by NAME somewhere between the install and the perform.

Found by accident: `bench/cases/effectsurface` gained an `effect Args` for new kernels
and died at startup with `Expected MezzeSeq for field 'xs', got: MezzeSuspend`.

**IT IS GENERAL** (probed the same day with a second name). A user `effect Random`
beside `perform SeededRandom { seed = 42 } in … random_int { min = 5, max = 5 }` gives

    error[I0004]: Effect operation `random_int` ran with no handler in scope, and its
    suspended result reached rendering (to_str / to_dbg).

and renaming the user effect to `Other` prints `r = 5`. So: ANY user effect that shares
a stdlib effect's name disconnects that stdlib effect's handler from its performs, in a
program that type-checks.

**NOT ESTABLISHED:** where the confusion is — the install (`perform SeededRandom`
resolving its impl's effect by NAME in the user module, and finding the user's) or the
perform inside the stdlib function. The handler is evidently pushed under one effect
identity and looked up under another.

## `IterCursorTest`: "mapper ran 0 times" — an intermittent race in the async early-return path (2026-12-18, OPEN)

`fold_concurrent_ordered does bounded work for a bounded consumer` fails intermittently:

    mapper ran 0 times for a stop after 4 with a window of 2; expected 4..32

The test maps `write_text` over the naturals with `max_in_flight = 2` under
`perform MemoryDisk in perform MemoryFileSystem in perform LoomAsync`, stops the fold with
`EarlyReturn` once four results have been folded, then counts the marker files. ZERO files
after FOUR results were delivered means writes the fold already consumed were not visible
to the `FileSystem.list` that follows. A count read merely racing task completion would
more often show a partial count; "0" suggests the early return unwinds state the tasks
wrote into, or that the spawned tasks saw a different `MemoryDisk`.

**REPRODUCTION (no full suite needed):**

    MEZZE_TEST_FORKS=1 ./gradlew :interpreter:test \
        --tests 'com.mezze.interpreter.continuation.*' --tests '*IterCursorTest*'

fails about once in 17 runs. Alone, or with the whole `stdlib` test package in one fork
(2 025 tests), it has never failed. So it needs the continuation tests to have run first
in the same JVM, and even then it is a race, not a deterministic leak: the identical
command failed and then passed back to back. A leave-one-out bisection inside the package
"found" five necessary classes; with a failure rate that low those verdicts were noise
and are withdrawn.

**Full-suite history, 2026-12-18** (every failure is this one test):

| tree | outcome |
|---|---|
| before the `let`-in-loop change | pass (6+ runs) |
| `let`-in-loop change | FAIL, pass |
| + ParamScalarizer generalisation | FAIL, FAIL, FAIL (single fork), FAIL, pass |
| same tree, generalisation switched off | pass, pass, pass |

4 of 5 against 0 of 3 looks like the generalisation's doing and was treated that way: the
commit was held and the question run down. It is NOT established, for three reasons. The
failure occurred before the generalisation existed. A trace of every plan the pass makes
showed ZERO rewritten functions in this test's program and ZERO across the reproducing
package — it does not touch any code this test runs. And the split is about a 7% event by
chance. What the generalisation does change is what OTHER tests in the same JVM do, and a
race is sensitive to exactly that.

**NOT ESTABLISHED:** the cause. Whether the test or the runtime is wrong, and what state
the continuation tests leave behind that makes it likelier.

**A SECOND VARIANT, same day (full interpreter gate on the eval_helper call-site cache
tree):** `mapper ran 3 times for a stop after 4 with a window of 2; expected 4..32`. So
the count is not always zero — it is sometimes merely SHORT. That fits "the files the
tasks wrote are counted before all of them are visible" better than "the early return
unwinds the state they wrote into", which predicted zero or everything. Still one test,
still intermittent (the gate before and after it on nearby trees was 0 failures).

## A fused fold swapped its callback's arguments when they were written `{ x, acc }` (found and FIXED 2026-12-18; a perf follow-up is OPEN)

```
seq::fold { xs = seq::range { start = 1, end = 5 }, init = 0, f = { x, acc } -> acc * 10 + x }
```

returned **100**; the answer is **1234**. The fused loop took a fold callback's
parameters by POSITION — first the accumulator, then the element — and a callback may
destructure its record in either order. Every fused form was wrong the same way: the
one-operation shape (`acc - x` gave 102 for 90), the expression tree, the conditional
tree, the called folder, after a stage, over a list, over a promoted set. `reduce` was
not affected. The positional assumption is at least as old as 2026-10-17; nobody writes
the element first, so nothing had tripped on it. It surfaced while adding a
three-parameter map folder, where `{ k, acc, v }` paired the wrong values (101 202 for
3 300).

**Fix:** `ChainCanonicalizer.isFoldLambdaEmittable` declines a folder whose first
parameter is not `acc`, and the map route requires exactly `{ acc, k, v }`; such folds
run natively, which passes a record and is right. `FoldCallbackParamOrderTest` (9) pins
each form, and all six orders of a map folder.

**REPAIRED the same night:** the emitter now finds the accumulator by its NAME
(`accIndexOf`) in `classifyBinaryFolder`, `classifyFolderTree` and `classifyFolderCall`,
and the two call emissions load their arguments in the callee's own parameter order. The
canonicalizer's decline is lifted: `{ x, acc }` folds fuse again and a map folder may
name `acc`, `k`, `v` in any order. `FoldCallbackParamOrderTest` asserts both the values
and that the fused route ran.

**PROBED, ALL RIGHT (2026-12-19):** with the parameters written in the other order —
`seq::reduce`, `iter` reduce (bare and after a map), `seq::scan`, `seq::zip_with`
(`{ b, a }`), `list::fold_right`, `map::count` and `map::any` (`{ v, k }`). `min_by`,
`max_by`, `group_by` and `dedup_by` take one parameter.

## `&&` and `||` evaluated both sides (found 2026-12-18, decided and FIXED 2026-12-19)

`x != 0 && 100 / x > 20` divided by zero at x = 0. The operators are the `and` / `or`
methods of the `LogicalAnd` / `LogicalOr` abilities; a method call evaluates its argument
before the call, so the right side always ran. The user decided they must short-circuit.

There were THREE routes to an eager and/or, and fixing one at a time is why this took
three builds:

1. the receiver is known to be Bool when the call is compiled — `InlineOps.compileInlineOp`
   emitted an inline AND/OR; now `if a then b else False` / `if a then True else b`;
2. the receiver's type is still open (a callback's parameter) — the call stays
   method-shaped and is folded BY SHAPE into an inline AND/OR; the bytecode emitter now
   writes every inline AND/OR as a conditional, fold conditions included;
3. the call resolves to Bool's `and` impl (the monomorphised path a lambda takes), the
   impl is inlined, and what is left is `__native_bool_and { l, r }` with two evaluated
   arguments — found only by dumping the lambda's IR (`MEZZE_DUMP_FN=lambda`). The two
   Bool natives now declare an inline form, so that call collapses into route 2.

**Still eager, by nature:** a call through a function VALUE (`let f = bool::and`), a
generic function holding a `LogicalAnd` / `LogicalOr` DICTIONARY for a type variable, and
a direct `bool::and { r = …, l = … }` written with its fields the other way round (the
collapse will not reorder two evaluations). A direct `bool::and { l, r }` short-circuits.

`ShortCircuitTest` (11) pins the rule; `AnyFolderFusesTest` pins it inside a fused fold.
