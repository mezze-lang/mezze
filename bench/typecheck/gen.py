#!/usr/bin/env python3
# gen.py OUT MODULES FUNCS_PER_MODULE LAYERS — a layered program: each module imports up to 3 of the layer below.
import sys, os, random
out, M, F, L = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
random.seed(7)
os.makedirs(out + '/src', exist_ok=True)
per = max(1, M // L)
layer = lambda i: i // per
def module(i):
    deps = []
    if layer(i) > 0:
        lo = (layer(i) - 1) * per
        deps = sorted(random.sample(range(lo, lo + per), min(3, per)))
    s = ['use std::effects::log::{ println }', 'use std::collections::seq']
    s += [f'use m{d}' for d in deps]
    s += ['', f'pub type Item{i} = {{ id: Int, name: Str, score: Float }}',
          f'pub type State{i} = | Idle{i}, Busy{i} {{ n: Int }}, Done{i} {{ why: Str }} |', '']
    for k in range(F):
        t = k % 8
        n = f'f{i}_{k}'
        if t == 0:
            s += [f'pub let {n} = {{ id: Int, name: Str }} -> {{ id = id + {k}, name = name, score = 0.5 }}']
        elif t == 1:
            s += [f'pub let {n} = {{ s: State{i} }} -> match s is', f'  Idle{i} -> "idle"',
                  f'  Busy{i} {{ n }} if n > {k} -> "busy $(n.to_str {{}})"', f'  Busy{i} {{ n }} -> "light"', f'  Done{i} {{ why }} -> why']
        elif t == 2:
            s += [f'pub let {n} = {{ xs: [Int] }} -> seq::map {{ xs = xs, f = {{ x }} -> x * {k + 2} + 1 }}']
        elif t == 3:
            s += [f'pub let {n} = {{ a, b }} -> if a > b then a + {k} else b - {k}']
        elif t == 4:
            s += [f'pub let {n} = {{ it: Item{i} }} -> {{ ...it, score = it.score + {k}.5 }}']
        elif t == 5:
            s += [f'pub let {n} = {{ msg: Str }} -> do', f'  let line = "{n}: $(msg)"', f'  println {{ msg = line }}', f'  line']
        elif t == 6:
            if deps:
                d = deps[k % len(deps)]
                s += [f'pub let {n} = {{ x: Int }} -> m{d}::f{d}_{3 if F > 3 else 0} {{ a = x, b = {k} }} + {k}' if F > 3 else f'pub let {n} = {{ x: Int }} -> x + {k}']
            else:
                s += [f'pub let {n} = {{ x: Int }} -> x * {k} + 1']
        else:
            s += [f'pub let {n} = {{ r: {{ id: Int, ... }} }} -> do', f'  let a = r.id + {k}', f'  let b = seq::map {{ xs = [a, a + 1], f = {{ x }} -> x.to_str {{}} }}', f'  {{ id = a, labels = b }}']
        s += ['']
    return '\n'.join(s)
for i in range(M):
    open(f'{out}/src/m{i}.mz', 'w').write(module(i))
top = list(range((L - 1) * per, min(M, L * per)))
app = ['use std::effects::log::{ Console, println }'] + [f'use m{i}' for i in top] + ['', 'let main = {} -> perform Console in do']
app += [f'  println {{ msg = m{i}::f{i}_5 {{ msg = "x" }} }}' for i in top[:5]]
open(f'{out}/src/app.mz', 'w').write('\n'.join(app) + '\n')
name = os.path.basename(out)
open(f'{out}/Mezze.toml', 'w').write(f'[package]\nname = "{name}"\nversion = "0.1.0"\n\n[[app]]\nname = "{name}"\npath = "src/app.mz"\nentry = "main"\n\n[dependencies]\n\n[dev-dependencies]\n')
