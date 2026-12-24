#!/usr/bin/env python3
"""Generate a per-operation bench case for one stdlib collection module.

    python3 scripts/gen-opbench.py seq        ->  bench/cases/seqops/

WHY THIS EXISTS. `perf/README.md` (generated) says 15% of the stdlib's operations have
a number. Nearly every cliff found by hand came from a shape nobody had benched, so the
remedy is to bench every operation, mechanically: read each `pub let` signature,
synthesise an argument for every field from its TYPE, consume the result by its type so
the work cannot be optimised away, and emit one kernel per operation.

WHAT IT WILL NOT DO. An operation whose arguments or result it cannot synthesise is
SKIPPED AND LISTED (stderr, and `SKIPPED.txt` beside the case) — never dropped silently.
Those need a hand-written kernel.

The emitted case takes `<k> <n> <reps>` like `collfold`: three warm-up calls, three
timed passes of `reps` calls, each reported as ps per ELEMENT of an n-element input.
`KERNELS.tsv` maps k to the operation, for the runner and for `perf/coverage.tsv`.
"""
import re, sys, os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

def top_split(s, sep):
    """Split s on sep at bracket depth 0."""
    out, depth, cur, i = [], 0, '', 0
    while i < len(s):
        c = s[i]
        if c in '{[(<' and not s.startswith('<...>', i): depth += 1
        elif c in '}])>' and not (c == '>' and s[i-1] == '-') and not s.startswith('...>', i-3): depth -= 1
        if depth == 0 and s.startswith(sep, i):
            out.append(cur); cur = ''; i += len(sep); continue
        cur += c; i += 1
    out.append(cur)
    return [x.strip() for x in out]

def parse_signatures(src):
    sigs = {}
    for m in re.finditer(r"^pub let (\w+)\s*:\s*", src, re.M):
        name = m.group(1)
        # the signature runs to the ` = {` that opens the implementation, at depth 0
        i, depth = m.end(), 0
        while i < len(src):
            c = src[i]
            if c in '{[(': depth += 1
            elif c in '}])': depth -= 1
            elif c == '=' and depth == 0 and src[i-1] != '-' and src[i+1] != '=': break
            i += 1
        sig = ' '.join(src[m.end():i].split())
        sigs[name] = sig
    # `pub let name\n  : sig`
    for m in re.finditer(r"^pub let (\w+)\s*\n\s*:\s*", src, re.M):
        name = m.group(1)
        if name in sigs: continue
        i, depth = m.end(), 0
        while i < len(src):
            c = src[i]
            if c in '{[(': depth += 1
            elif c in '}])': depth -= 1
            elif c == '=' and depth == 0 and src[i-1] != '-' and src[i+1] != '=': break
            i += 1
        sigs[name] = ' '.join(src[m.end():i].split())
    return sigs

def strip_row(t):
    return re.sub(r"\s*<[^<>]*>\s*$", '', t.strip()).strip()

def split_fn(t):
    """`{ a: T, b: U } -> R <...>` -> ([(a, T), (b, U)], R) or None."""
    t = t.strip()
    if not t.startswith('{'): return None
    # `{ … } with Eq 'a, Hash 'a -> R`: the constraint clause is not part of the type.
    t = re.sub(r"\} with [^{}\[\]]*? ->", "} ->", t, count=1)
    parts = top_split(t, '->')
    if len(parts) < 2: return None
    rec, ret = parts[0], strip_row('->'.join(parts[1:]))
    inner = rec.strip()[1:-1].strip()
    fields = []
    if inner:
        for f in top_split(inner, ','):
            if not f: continue
            if ':' not in f: return None
            n, ty = f.split(':', 1)
            fields.append((n.strip(), ty.strip()))
    return fields, ret

class Skip(Exception): pass

def is_tvar(t): return re.fullmatch(r"'\w+", t) is not None

OP_NAME = ''
WALK_ALL_TRUE = re.compile(r'(all|take_while|drop_while|span|skip_while)(_|$)')
WALK_ALL_FALSE = re.compile(r'(any|none|find|find_index|find_last|find_last_index|exists|position)(_|$)')

def callback(fields, ret):
    names = [n for n, _ in fields]
    # A callback over an ERROR ('e is built as a Str) returns its size: an Int, like every other tvar.
    if len(fields) == 1 and fields[0][1].strip() == "'e" and is_tvar(ret):
        return '{ ' + names[0] + ' } -> str::size { s = ' + names[0] + ' }'
    if any(not (is_tvar(t) or t in ('Int',)) for _, t in fields):
        raise Skip('callback parameter type ' + ', '.join(t for _, t in fields))
    head = '{ ' + ', '.join(names) + ' } -> '
    # A thunk (`spawn`, `with_timeout`, …): its value is the element, captured, so it varies per call.
    if not names:
        if is_tvar(ret) or ret == 'Int': return '{} -> x'
        if ret == 'Bool': return '{} -> x % 3 == 0'
    if re.fullmatch(r"\{ ?\}", ret):            # a side-effect callback: nothing to do
        return head + '{}'
    if len(names) == 1 and ret.startswith('Option'):
        return head + f'if {names[0]} % 2 == 0 then Some {{ val = {names[0]} }} else None'
    if len(names) == 1 and ret.startswith('Result') and fields[0][0] != 'error':
        return head + f'Ok {{ val = {names[0]} + 1 }}'
    if names == ['acc', 'k', 'v'] and (is_tvar(ret) or ret == 'Int'):
        return head + 'acc + k + v'
    if ret == 'Bool':
        # A SHORT-CIRCUITING op gets the predicate that makes it walk everything (2026-12-23). With
        # `x % 3 == 0` over 0..n, `any`/`find` stopped at element 0 and `all` at element 1, so ~110 rows
        # timed one call and read ~0 ps/elem: `all` family -> always true, `any` family -> never true.
        if WALK_ALL_TRUE.match(OP_NAME):
            if len(names) == 1: return head + f'{names[0]} >= 0'
            if len(names) == 2: return head + f'{names[0]} <= {names[1]}'
        if WALK_ALL_FALSE.match(OP_NAME):
            if len(names) == 1: return head + f'{names[0]} < 0'
            if len(names) == 2: return head + f'{names[0]} < {names[1]}'
        if len(names) == 1: return head + f'{names[0]} % 3 == 0'
        if len(names) == 2: return head + f'{names[0]} < {names[1]}'
    elif is_tvar(ret) or ret == 'Int':
        if len(names) == 1: return head + f'{names[0]} + 1'
        if len(names) == 2: return head + f'{names[0]} + {names[1]}'
    elif ret.startswith('['):
        if len(names) == 1: return head + f'[{names[0]}, {names[0]}]'
    raise Skip(f'callback {{{", ".join(names)}}} -> {ret}')

# Int operands that must stay in range for the op to do its work: `x` as a divisor divides by zero
# at x = 0, and `x` as an offset or range start runs off (or backwards past) the end — the kernel then
# times the error, not the op (mutationops div_int / bytes_copy / fill_range, 2026-12-24).
RANGE_INTS = {'divisor': 'x % 7 + 1', 'src_offset': '1', 'dest_offset': '3', 'length': '3',
              'start': '1', 'end': '3', 'step': 'x % 3 + 1'}

INT_BY_NAME = {'i': 'n / 2', 'j': 'n / 4', 'k': '2', 'n': 'n / 2', 'size': '4',
               'start': '1', 'end': 'n / 2', 'step': '2', 'count': 'n / 2', 'index': 'n / 2'}

# Mutable cells (std::effects::mutation): a name, built once per PASS inside `perform LocalMut`
# from an ordinary prep (the hermetic rule keeps a cell inside its perform). (cell var, prep, ctor)
MUTCELLS = {
    'MutSeq':    ('mseq', None,      "mutation::seq_to_mut { seq = base }"),
    'MutMap':    ('mmap', 'mbase',   "mutation::map_to_mut { map = mbase }"),
    'MutSet':    ('mset', 'sbase',   "mutation::set_to_mut { set = sbase }"),
    'MutBytes':  ('mbytes', 'bbase', "mutation::bytes_to_mut { bytes = bbase }"),
    'MutDeque':  ('mdeque', 'dbase', "mutation::deque_to_mut { deque = dbase }"),
    'MutInt':    ('mint', None,      "mutation::int_to_mut { n = 0 }"),
    'MutFloat':  ('mfloat', None,    "mutation::float_to_mut { n = 0.0 }"),
    'MutBool':   ('mbool', None,     "mutation::bool_to_mut { b = False }"),
    'MutString': ('mstr', None,      'mutation::string_to_mut { s = "ab" }'),
    'MutChar':   ('mchar', None,     "mutation::char_to_mut { c = mkchar { code = 97 } }"),
    'Atom':      ('matom', None,     "atom::atom { val = 0 }"),
    # atom_validated answers a Result; `vatom` (defined in the atom case's header) unwraps it by
    # retrying in the Err arm — never taken, the validator accepts 0 — since there is no unwrap
    'ValidatedAtom': ('mvatom', None, "vatom {}"),
    'TVar':      ('mtvar', None,     "stm::tvar { init = 0 }"),
    'TMVar':     ('mtmvar', None,    "stm::tmvar { init = 0 }"),
    'TQueue':    ('mtq', 'lbase',    "stm::tqueue_from_list { items = lbase }"),
    'TBQueue':   ('mtbq', None,      "stm::tbqueue { capacity = 1000000 }"),
    'Chan':      ('mchan', None,     "channel::chan {}"),
    'Mutex':     ('mmutex', None,    "mutex::mutex {}"),
    'Semaphore': ('msem', None,      "semaphore::semaphore { permits = 1000000000 }"),
    'WaitGroup': ('mwg', None,       "waitgroup::wait_group {}"),
    'Latch':     ('mlatch', None,    "latch::latch { count = 1000000000 }"),
    # a SETTLED promise: await / try_await / inspect return at once
    'Promise':   ('mprom', None,     "async::promise_of { val = 7 }"),
    'Agent':     ('magent', None,    "agent::agent { val = 0 }"),
}

# Ops that BLOCK (retry) on the state a per-element loop drives them into — an empty TMVar or
# queue, a false `check`, a full bounded queue — would hang the kernel: not generated.
BLOCKING = {'stm': {'retry', 'check', 'take_tmvar', 'put_tmvar', 'read_tqueue', 'read_tbqueue',
                    'peek_tqueue', 'peek_tbqueue', 'read_tmvar'},
            # a receive on an empty channel blocks; a repeated close may raise
            'channel': {'recv', 'recv_any', 'close'},
            # unlock without a matching lock raises; the async forms suspend
            'mutex': {'unlock', 'lock_async'},
            'semaphore': {'acquire_async', 'acquire_n_async'},
            # done below zero raises
            'waitgroup': {'done', 'wait_async'},
            # every await blocks while the count is above zero (and `ms = x` would sleep x ms)
            'latch': {'await_latch', 'await_latch_async', 'await_latch_timeout'},
            # sleep { ms = x } sleeps x ms; cancel needs a CancelReason value
            # park on a False predicate waits forever; park_until { ms = x } waits x ms
            # spawn_task needs a cont-capable perform (a scheduler) — by design an error under LoomAsync
            'process': {'exit'},
            'reader': {'with_reader'},
            'async': {'sleep', 'cancel', 'park', 'park_until', 'spawn_task'},
            'time': {'sleep'},
            # timeout_ms = x waits up to x ms while sends are pending
            'agent': {'await_agent_timeout'}}

# Modules whose ops need a performer: every kernel's pass runs inside `perform <P> in`, with its
# cells built there. module -> (performer, extra import)
PERFORMERS = {
    'mutation': ('LocalMut', 'use std::effects::mutation::{ LocalMut }\n'),
    'atom':     ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    # one pass = one transaction (initialize_scope / finalize_scope bracket the perform)
    'stm':      ('OptimisticSTM', 'use std::effects::stm::{ OptimisticSTM }\n'),
    'channel':   ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    'mutex':     ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    'semaphore': ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    'waitgroup': ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    'latch':     ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    # a fixed seed: every pass draws the same sequence
    'random':    ('SeededRandom { seed = 42 }', 'use std::effects::random::{ SeededRandom }\n'),
    'async':     ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    'time':      ('SystemTime', ''),   # the harness header already imports SystemTime
    # QuietConsole: the Log dispatch without terminal I/O
    'log':       ('QuietConsole', 'use std::effects::log::{ QuietConsole }\n'),
    'sample':    ('SeededSample { seed = 42 }', 'use std::effects::sample::{ SeededSample }\n'),
    'agent':     ('LoomAsync', 'use std::effects::async::{ LoomAsync }\n'),
    # the system readers: one effect dispatch + one system read per call
    'env':       ('SystemEnv', 'use std::effects::env::{ SystemEnv }\n'),
    'args':      ('SystemArgs', ''),   # the harness header already imports SystemArgs
    'cwd':       ('SystemCwd', 'use std::effects::cwd::{ SystemCwd }\n'),
    'os':        ('SystemOs', 'use std::effects::os::{ SystemOs }\n'),
    'process':   ('SystemProcess', 'use std::effects::process::{ SystemProcess }\n'),
    # ask returns the performer's config (an Int, so the result is read as one)
    'reader':    ('WithReader { val = 7 }', 'use std::effects::reader::{ WithReader }\n'),
    # a fresh in-memory disk per pass: the FileSystem dispatch and the MemoryDisk op, no I/O
    'filesystem': ('MemoryDisk in perform MemoryFileSystem',
                   'use std::effects::filesystem::{ MemoryDisk, MemoryFileSystem }\n'),
}
# GEN_IO=1: the REAL-I/O variant (USER 2026-12-21: "use real io for benchmarks too"). The
# filesystem ops run under LocalFileSystem on a case-local directory on disk (`.fsio/<x>`), made at
# the start of every pass; the in-memory case stays, as the dispatch-only row. Written to <module>opsio.
IO = os.environ.get('GEN_IO') == '1'
IO_SETUP = {}
if IO:
    PERFORMERS['filesystem'] = ('LocalFileSystem', 'use std::effects::filesystem::{ LocalFileSystem }\n')
    IO_SETUP['filesystem'] = '      let made = filesystem::ensure_directory { path = ".fsio" }\n'
CELLS_USED = set()
SCALAR_BYTES = False
# `pub let f = { n: Float } -> …` carries no signature the parser reads (only the parameter is
# annotated): the type, by hand, for the ones worth a row.
EXTRA_SIGS = {
    'trig': {n: '{ n: Float } -> Float' for n in ('tanh', 'sinh', 'cosh')}
            | {'degrees_to_radians': '{ degrees: Float } -> Float', 'radians_to_degrees': '{ radians: Float } -> Float'},
}
# GEN_CASE_SUFFIX=2 writes bench/cases/<module>ops2 — for ops added later, so the committed case's
# kernel numbering (and its ledger rows) stay put.
CASE_SUFFIX = os.environ.get('GEN_CASE_SUFFIX', '') or ('io' if os.environ.get('GEN_IO') == '1' else '')
HTTP_VALUES = False
# Per-module realistic inputs for a field, in scalar mode: a URL op fed "123" walks no query and
# no path, so it prices the degenerate case. Varies with the element so nothing is hoisted.
_URL_ID = 'str::concat { l = "/users/", r = int::to_str { n = x } }'
FIELD_OVERRIDES = {
    **({('filesystem', 'path'): 'str::concat { l = ".fsio/", r = int::to_str { n = x } }'} if os.environ.get('GEN_IO') == '1' else {}),
    ('http', 'url'): 'str::concat { l = ' + _URL_ID + ', r = "/posts?page=2&e=1&tag=a&tag=b" }',
    ('http', 'path'): 'str::concat { l = ' + _URL_ID + ', r = "/posts" }',
    ('http', 'pattern'): '"/users/:id/posts"',
    # codecs: a URL with an escape, a query and a fragment; a small JSON object; three pairs
    ('url', 's'): 'str::concat { l = "https://example.com/a%20b/", r = str::concat { l = int::to_str { n = x }, r = "?q=1&r=two#frag" } }',
    ('json', 's'): 'str::concat { l = "{\\"id\\": ", r = str::concat { l = int::to_str { n = x }, r = ", \\"name\\": \\"ab\\", \\"tags\\": [1, 2, 3], \\"ok\\": true}" } }',
    ('json', 'bytes'): 'bytes::from_str { s = str::concat { l = "{\\"id\\": ", r = str::concat { l = int::to_str { n = x }, r = ", \\"name\\": \\"ab\\", \\"tags\\": [1, 2, 3], \\"ok\\": true}" } } }',
    ('query', 's'): 'str::concat { l = "a=1&b=", r = str::concat { l = int::to_str { n = x }, r = "&c=three%20x" } }',
}

def mutcell(t):
    head = t.split()[0] if t.split() else t
    if head in MUTCELLS:
        CELLS_USED.add(head)
        return MUTCELLS[head][0]
    return None

def scalar_of(t, first):
    """An expression building a value of type `t` from the element `x` (first = the first
    argument of that type, so it varies with x; later ones are fixed), or None."""
    t = t.strip()
    if t.startswith('(') and t.endswith(')'): t = t[1:-1].strip()
    if t == 'Int': return 'x' if first else '3'
    if t == 'Float': return 'float::from_int { n = x }' if first else '1.5'
    if t == 'Str': return 'int::to_str { n = x }' if first else '"e"'
    if t == 'Bool': return 'x % 2 == 0' if first else 'x % 3 == 0'
    if t == 'Frac': return ('frac::make { numerator = x + 1, denominator = 7 }' if first
                            else 'frac::make { numerator = 3, denominator = 5 }')
    if t == "'e": return '"e"'
    if is_tvar(t): return 'x' if first else '3'
    if t == 'Nat': return ('option::get_or { opt = nat::from_int { n = x }, def = 0n }' if first else '3n')
    if t == 'Char': return 'mkchar { code = 97 + x % 26 }' if first else 'mkchar { code = 98 }'
    if t == 'Instant': return 'datetime::instant_from_millis { n = x }' if first else 'datetime::instant_from_millis { n = 7 }'
    if t == 'Duration': return 'datetime::duration_millis { n = x }' if first else 'datetime::duration_millis { n = 7 }'
    if t == 'Zone': return 'datetime::utc {}'
    if t == 'DateTime':
        return ('datetime::decompose { i = datetime::instant_from_millis { n = x }, z = datetime::utc {} }' if first
                else 'datetime::decompose { i = datetime::instant_from_millis { n = 7 }, z = datetime::utc {} }')
    if t == 'TestClock':
        return 'datetime::test_clock_at { i = datetime::instant_from_millis { n = x } }'
    # http only: a request / response / method built from the element (the URL varies with it)
    if HTTP_VALUES and t == 'Request':
        return ('http::request { url = ' + FIELD_OVERRIDES[('http', 'url')] + ' }') if first else 'http::request { url = "/x" }'
    if HTTP_VALUES and t == 'Response':
        return ('http::response_status { code = 200, body = int::to_str { n = x } }' if first
                else 'http::response_status { code = 404, body = "e" }')
    if HTTP_VALUES and t == 'Method': return 'if x % 2 == 0 then Get else Post' if first else 'Put'
    # filesystem only: a 1-byte payload, so the kernel prices the op, not a 20 KB copy per call
    if t == 'Bytes' and SCALAR_BYTES: return 'bytes::from_str { s = "e" }'
    if mutcell(t) is not None: return mutcell(t)
    m = re.fullmatch(r"Option (.+)", t)
    if m:
        inner = scalar_of(m.group(1), first)
        return None if inner is None else f'if x % 2 == 0 then Some {{ val = {inner} }} else None'
    m = re.fullmatch(r"Result (\S+|\(.+\)) (\S+)", t)
    if m:
        inner = scalar_of(m.group(1), first); err = scalar_of(m.group(2), False)
        if inner is None or err is None: return None
        return f'if x % 2 == 0 then Ok {{ val = {inner} }} else Err {{ error = {err} }}'
    return None

def arg_for(name, ty, prep):
    ty = ty.strip()
    if ty in ("['a]", "['b]", "['t]", '[Int]') or re.fullmatch(r"\['\w+\]", ty): return 'base'
    if ty == '[Float]':
        prep.add('fbase'); return 'fbase'
    if re.fullmatch(r"\[\['\w+\]\]", ty):
        prep.add('nested'); return 'nested'
    if re.fullmatch(r"\[\{ k: '\w+, v: '\w+ \}\]", ty):
        prep.add('pairs'); return 'pairs'
    if ty == 'Bytes':
        prep.add('bbase'); return 'bbase'
    # A string of n characters is the input; a separator / pattern / affix is a short literal.
    if ty == 'Str':
        if name in ('separator', 'sep', 'delimiter', 'pattern', 'prefix', 'suffix', 'sub', 'needle',
                    'old', 'new', 'with', 'from', 'to', 'pad', 'chars', 'r'):
            return '"ba"'
        prep.add('strbase'); return 'strbase'
    if ty == '[Str]':
        prep.add('strs'); return 'strs'
    if ty == 'List Float':
        prep.add('fbase'); prep.add('lfbase'); return 'lfbase'
    # Any other collection OF FLOATS: built from `fbase` the way its Int twin is built
    # from `base` (the Int twin's PREP line with `base` swapped for `fbase`).
    for coll, (var, _) in COLLS.items():
        if ty == coll + ' Float' and var in PREP and 'xs = base' in PREP[var]:
            fv = var + 'f'
            PREP.setdefault(fv, PREP[var].replace('let ' + var + ' =', 'let ' + fv + ' =').replace('xs = base', 'xs = fbase'))
            prep.add('fbase'); prep.add(fv); return fv
        # ... and OF `{ k, v }` RECORDS, built from `pairs`.
        if re.fullmatch(re.escape(coll) + r" \{ k: '\w+, v: '\w+ \}", ty) and var in PREP and 'xs = base' in PREP[var]:
            pv = var + 'p'
            PREP.setdefault(pv, PREP[var].replace('let ' + var + ' =', 'let ' + pv + ' =').replace('xs = base', 'xs = pairs'))
            prep.add('pairs'); prep.add(pv); return pv
    if re.fullmatch(r"List \(List '\w+\)", ty):
        prep.add('nested'); prep.add('lnested'); return 'lnested'
    if re.fullmatch(r"List \{ k: '\w+, v: '\w+ \}", ty):
        prep.add('pairs'); prep.add('lpairs'); return 'lpairs'
    if re.fullmatch(r"\[\{ fst: '\w+, snd: '\w+ \}\]", ty):
        prep.add('fsts'); return 'fsts'
    if re.fullmatch(r"List \{ fst: '\w+, snd: '\w+ \}", ty):
        prep.add('fsts'); prep.add('lfsts'); return 'lfsts'
    for coll, (var, _) in COLLS.items():
        if ty.startswith(coll + ' '):
            prep.add(var); return var
    if ty == 'Char': return 'mkchar { code = 97 }'
    if ty == 'Int': return INT_BY_NAME.get(name, 'n / 2')
    if is_tvar(ty): return 'n / 2'
    if ty == 'Float': return '1.5'
    fn = split_fn(ty)
    if fn is not None: return callback(*fn)
    raise Skip(f'argument {name}: {ty}')

def consume(ret):
    ret = strip_row(ret)
    if ret == 'Int': return 'r'
    if ret == 'Bool': return 'if r then 1 else 0'
    if ret.startswith('['): return 'seq::size { xs = r }'
    if ret == 'Bytes': return 'bytes::size { b = r }'
    if ret == 'Str': return 'str::size { s = r }'
    if ret == 'Frac': return 'frac::numerator { n = r }'
    for coll, (_, size) in COLLS.items():
        if ret.startswith(coll + ' '): return size
    m = re.match(r"\{ (\w+): (\w+) ", ret)     # a record whose first field is a collection
    if m and m.group(2) in COLLS: return COLLS[m.group(2)][1].replace('= r }', '= r.%s }' % m.group(1))
    if re.fullmatch(r"\{ start: Int, end: Int \}", ret): return 'r.end - r.start'
    m = re.match(r"\{ (\w+): \[", ret)          # a record whose first field is a sequence
    if m: return 'seq::size { xs = r.%s }' % m.group(1)
    if ret.startswith('Option'): return 'if option::is_some { opt = r } then 1 else 0'
    if ret.startswith('Result'): return 'if result::is_ok { result = r } then 1 else 0'
    if ret == 'Nat': return 'nat::to_int { n = r }'
    if ret == 'Char': return 'char::to_int { c = r }'
    if ret == 'Instant': return 'datetime::instant_to_millis { i = r }'
    if ret == 'Duration': return 'datetime::duration_to_nanos { d = r }'
    if ret == 'Zone': return '0'
    if ret == 'DateTime': return 'r.year'
    if ret == 'TestClock': return '1'
    # http: a request or response is read through a field, so it is built and kept
    if ret == 'Request': return 'str::size { s = r.url }'
    if ret == 'Response': return 'r.status'
    if ret == 'Method': return '1'
    if ret.split() and ret.split()[0] in MUTCELLS: return '1'
    if ret == 'Float': return 'if r > 0.0 then 1 else 0'
    if is_tvar(ret): return 'r'
    if re.fullmatch(r"\{ ?\}", ret) or ret == 'Unit': return '0'
    raise Skip(f'result {ret}')

# other collections as an argument (how to build one from `base`) and as a result (how
# to read its size). Longest names first so `SortedSet` is not taken for `Set`.
COLLS = {
    'NonEmptyList': ('nbase', 'nonemptylist::size { xs = r }'),
    'Iter':      ('ibase',  'iter::count { it = r }'),
    'SortedMap': ('smbase', 'sorted_map::size { m = r }'),
    'SortedSet': ('ssbase', 'sorted_set::size { s = r }'),
    'Deque':     ('dbase',  'deque::size { d = r }'),
    'List':      ('lbase',  'list::size { xs = r }'),
    'Map':       ('mbase',  'map::size { m = r }'),
    'Set':       ('sbase',  'set::size { s = r }'),
}

PREP = {
    'lbase':  "    let lbase = list::from_seq { xs = base }\n",
    'ibase':  "    let ibase = iter::from_seq { xs = base }\n",
    'strbase': "    let strbase = str::repeat { s = \"ab\", n = n / 2 }\n",
    'strs':   "    let strs = seq::map { xs = base, f = { x } -> \"ab\" }\n",
    'nbase':  "    let nbase = option::get_or { opt = nonemptylist::from_seq { xs = base }, def = nonemptylist::singleton { x = 0 } }\n",
    'bbase':  "    let bbase = bytes::from_seq { arr = seq::map { xs = base, f = { x } -> x % 256 } }\n",
    'dbase':  "    let dbase = deque::from_seq { xs = base }\n",
    'sbase':  "    let sbase = set::from_seq { xs = base }\n",
    'ssbase': "    let ssbase = sorted_set::from_seq { xs = base }\n",
    'mbase':  "    let mbase = map::from_iter { it = iter::from_seq { xs = seq::map { xs = base, f = { x } -> { k = x, v = x } } } }\n",
    'smbase': "    let smbase = sorted_map::from_iter { it = iter::from_seq { xs = seq::map { xs = base, f = { x } -> { k = x, v = x } } } }\n",
    'fbase':  "    let fbase = seq::map { xs = base, f = { x } -> float::from_int { n = x } }\n",
    'nested': "    let nested = seq::map { xs = seq::range { start = 0, end = n / 4 + 1 }, f = { x } -> [x, x + 1, x + 2, x + 3] }\n",
    'pairs':  "    let pairs = seq::map { xs = base, f = { x } -> { k = x, v = x } }\n",
    'lpairs': "    let lpairs = list::from_seq { xs = pairs }\n",
    'lfbase': "    let lfbase = list::from_seq { xs = fbase }\n",
    'lnested': "    let lnested = list::from_seq { xs = seq::map { xs = nested, f = { x } -> list::from_seq { xs = x } } }\n",
    'fsts':   "    let fsts = seq::map { xs = base, f = { x } -> { fst = x, snd = x } }\n",
    'lfsts':  "    let lfsts = list::from_seq { xs = fsts }\n",
}

HEADER = '''## GENERATED by scripts/gen-opbench.py %(module)s — do not edit; edit the generator.
## One kernel per operation of std::collections::%(module)s. `<k> <n> <reps>`.
use std::collections::iter
use std::collections::bytes
use std::collections::nonemptylist
use std::collections::seq
use std::collections::list
use std::collections::deque
use std::collections::set
use std::collections::sorted_set
use std::collections::map
use std::collections::sorted_map
use std::effects::log::{ println, Console }
use std::effects::time::{ SystemTime, monotonic }
use std::datetime::{ duration_to_nanos, sub_duration }
use std::effects::args::{ SystemArgs, argv }
use std::int
use std::str
use std::float
use std::frac
use std::option
use std::nat
use std::char
use std::result
use std::datetime

let time_it = { f } -> perform SystemTime in do
  let t0 = monotonic {}
  let r = f {}
  let t1 = monotonic {}
  { ns = duration_to_nanos { d = sub_duration { a = t1, b = t0 } }, result = r }

let report = { name, n, reps, r } ->
  println { msg = "$(name)  $(int::to_str { n = r.ns * 1000 / (n * reps) }) ps/elem  sum=$(int::to_str { n = r.result / reps })" }

let arg_at = { args, i, def } -> match seq::get { xs = args, i = i } is
  Some { val } -> match int::from_str { s = val } is
    Some { val = v } -> v
    None -> def
  None -> def

let thrice = { f } -> do
  f {}
  f {}
  f {}

let repeat = { f, k, acc } ->
  if k <= 0 then acc else repeat { f = f, k = k - 1, acc = acc + f {} }

# There is no Char literal: a Char from a code point (the None arm is never taken).
let mkchar = { code } -> match char::from_int { code = code } is
  Some { val } -> val
  None -> mkchar { code = 97 }

pub let main = {} -> perform Console in perform SystemArgs in perform SystemTime in do
  let args = argv {}
  let k = arg_at { args = args, i = 0, def = 1 }
  let n = arg_at { args = args, i = 1, def = 20000 }
  let reps = arg_at { args = args, i = 2, def = 100 }
  let base = seq::range { start = 0, end = n }

  if k == 0 then do
    let f = {} -> seq::fold { xs = base, init = 1, f = { acc, x } -> acc + x }
    thrice { f = f }
    report { name = "0 walk floor (fold)", n = n, reps = reps, r = time_it { f = {} -> repeat { f = f, k = reps, acc = 0 } } }
    report { name = "0 walk floor (fold)", n = n, reps = reps, r = time_it { f = {} -> repeat { f = f, k = reps, acc = 0 } } }
    report { name = "0 walk floor (fold)", n = n, reps = reps, r = time_it { f = {} -> repeat { f = f, k = reps, acc = 0 } } }
'''

def main():
    path = sys.argv[1]               # `seq`, `datetime`, or a path such as `effects/mutation`
    module = path.split('/')[-1]
    global SCALAR_BYTES, HTTP_VALUES
    SCALAR_BYTES = module == 'filesystem'
    HTTP_VALUES = module == 'http'
    only = set(sys.argv[2:])        # optional: restrict to these ops
    in_collections = os.path.exists(os.path.join(ROOT, 'stdlib/std/collections', path + '.mz'))
    src = open(os.path.join(ROOT, 'stdlib/std/collections' if in_collections else 'stdlib/std', path + '.mz')).read()
    sigs = parse_signatures(src)
    sigs.update(EXTRA_SIGS.get(module, {}))
    mut = module in PERFORMERS
    out = HEADER % {'module': module}
    if module == 'atom':
        out = out.replace('\npub let main', '\nlet vatom = {} -> match atom::atom_validated { val = 0, validator = { val } -> val >= 0 } is\n  Ok { val } -> val\n  Err { ... } -> vatom {}\n\npub let main', 1)
    use = 'use std::' + path.replace('/', '::') + '\n'
    if mut: use += PERFORMERS[module][1]
    if not in_collections and use not in out:
        out = out.replace('use std::int\n', 'use std::int\n' + use, 1)
    kernels, skipped, k = [], [], 0
    for name in sorted(sigs):
        if only and name not in only: continue
        if name in BLOCKING.get(module, ()):
            skipped.append((name, 'blocks, retries or raises in a per-element loop')); continue
        # An op whose effect row stays OPEN (`<Async, ...>`) leaves a row variable no single
        # performer closes, and it would leak to the entry: not generated.
        # An op whose effect row stays OPEN (`<Async, ...>`): the kernel's pass is annotated
        # `{} -> Int`, which closes the row variable left after the performer (the synthesised
        # callbacks are pure). Unannotated it leaked to the entry (V0514).
        open_row = module in PERFORMERS and re.search(r"<[^<>]*\.\.\.[^<>]*>\s*$", sigs[name].strip()) is not None
        sig = sigs[name]
        global OP_NAME
        OP_NAME = name
        try:
            fn = split_fn(sig)
            if fn is None: raise Skip('not a function: ' + sig[:60])
            fields, ret = fn
            prep = set()
            CELLS_USED.clear()
            # SCALAR MODE: when every argument is a scalar, one call per ELEMENT — the kernel
            # folds over 0..n, the first Int argument is the element (the first Float / Str
            # is made from it), so the call cannot be hoisted and the row is ps per CALL.
            # Every argument is a value built from the element (scalar_of) or a callback.
            scalar = bool(fields) and all(scalar_of(ty, True) is not None or split_fn(ty) is not None
                                          or (module, fn_) in FIELD_OVERRIDES for fn_, ty in fields)
            parts, used = [], set()
            for fname, ty in fields:
                t = ty.strip()
                if scalar and (module, fname) in FIELD_OVERRIDES:
                    parts.append(f'{fname} = ' + FIELD_OVERRIDES[(module, fname)])
                    used.add(t)
                elif scalar and t.strip() == 'Int' and fname in RANGE_INTS:
                    parts.append(f'{fname} = ' + RANGE_INTS[fname])   # an in-range, nonzero operand
                elif scalar and scalar_of(t, True) is not None:
                    parts.append(f'{fname} = ' + scalar_of(t, t not in used))
                    used.add(t)
                else:
                    a = arg_for(fname, ty, prep)
                    parts.append(f'{fname} = {a}')
                    # a thunk reads the element (`{} -> x`): the op is called per element
                    if a.startswith('{} ->') and ' x' in a: used.add('thunk')
            scalar = scalar and bool(used)
            args = ', '.join(parts)
            use = consume(ret)
        except Skip as e:
            skipped.append((name, str(e))); continue
        k += 1
        label = f'{k} {name}'
        call = f'{module}::{name} {{ {args} }}' if args else f'{module}::{name} {{}}'
        out += f'  else if k == {k} then do\n'
        for p in PREP:  # in definition order: a later one may use an earlier one
            if p in prep: out += PREP[p]
        if mut:
            # One pass = one `perform LocalMut`: the cells are built inside it (they cannot
            # leave it), then the op is called once per element. Building a cell from an
            # n-element prep is O(n) a pass, i.e. ~1 copy per element on top of the call.
            for cell in sorted(CELLS_USED):
                pv = MUTCELLS[cell][1]
                if pv: out += PREP[pv] if pv not in prep else ''
            body = f'        {call}\n        0\n' if use == '0' else f'        let r = {call}\n        {use}\n'
            out += ('    let f: {} -> Int <*> = {} -> perform ' if open_row else '    let f = {} -> perform ') + PERFORMERS[module][0] + ' in do\n'
            out += IO_SETUP.get(module, '')
            for cell in sorted(CELLS_USED):
                out += f'      let {MUTCELLS[cell][0]} = {MUTCELLS[cell][2]}\n'
            if fields and not scalar and not CELLS_USED and module != 'mutation':
                # A COLLECTION op (par_map over `base`): once per pass, so the row is per element
                # of the input. Per element it was O(n^2) a pass. (mutation keeps its committed shape.)
                out += body.replace('        ', '      ', 2)
            else:
                out += f'      let one = {{ x }} -> do\n{body}'
                out += '      seq::fold { xs = base, init = 0, f = { acc, x } -> acc + one { x = x } }\n'
        elif scalar:
            body = f'      {call}\n      0\n' if use == '0' else f'      let r = {call}\n      {use}\n'
            out += f'    let one = {{ x }} -> do\n{body}'
            out += '    let f = {} -> seq::fold { xs = base, init = 0, f = { acc, x } -> acc + one { x = x } }\n'
        elif use == '0':      # a Unit result: nothing to bind
            out += f'    let f = {{}} -> do\n      {call}\n      0\n'
        else:
            out += f'    let f = {{}} -> do\n      let r = {call}\n      {use}\n'
        out += '    thrice { f = f }\n'
        rep = f'    report {{ name = "{label}", n = n, reps = reps, r = time_it {{ f = {{}} -> repeat {{ f = f, k = reps, acc = 0 }} }} }}\n'
        out += rep * 3
        kernels.append((k, name, sig))
    out += '  else\n    println { msg = "no such kernel" }\n'
    case = os.path.join(ROOT, 'bench/cases', module + 'ops' + CASE_SUFFIX)
    os.makedirs(os.path.join(case, 'src'), exist_ok=True)
    open(os.path.join(case, 'src/app.mz'), 'w').write(out)
    toml = open(os.path.join(ROOT, 'bench/cases/collfold/Mezze.toml')).read().replace('collfold', module + 'ops' + CASE_SUFFIX)
    open(os.path.join(case, 'Mezze.toml'), 'w').write(toml)
    with open(os.path.join(case, 'KERNELS.tsv'), 'w') as f:
        for kk, name, sig in kernels: f.write(f'{kk}\t{name}\t{sig}\n')
    with open(os.path.join(case, 'SKIPPED.txt'), 'w') as f:
        for name, why in skipped: f.write(f'{name}\t{why}\n')
    print(f'{module}: {len(sigs)} signatures, {len(kernels)} kernels, {len(skipped)} skipped', file=sys.stderr)
    for name, why in skipped: print(f'  skipped {name}: {why}', file=sys.stderr)

if __name__ == '__main__':
    main()
