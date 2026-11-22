#!/usr/bin/env python3
# gen_ocaml.py OUT MODULES FUNCS_PER_MODULE LAYERS — the OCaml twin of gen.py: same layering, same function shapes, one .ml per module.
import sys, os, random
out, M, F, L = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
random.seed(7)
os.makedirs(out, exist_ok=True)
per = max(1, M // L)
layer = lambda i: i // per
def module(i):
    deps = []
    if layer(i) > 0:
        lo = (layer(i) - 1) * per
        deps = sorted(random.sample(range(lo, lo + per), min(3, per)))
    s = [f'type item = {{ id : int; name : string; score : float }}',
         f'type state = Idle | Busy of {{ n : int }} | Done of {{ why : string }}', '']
    for k in range(F):
        t = k % 8
        n = f'f{i}_{k}'
        if t == 0:
            s += [f'let {n} (id : int) (name : string) : item = {{ id = id + {k}; name = name; score = 0.5 }}']
        elif t == 1:
            s += [f'let {n} (s : state) = match s with', '  | Idle -> "idle"',
                  f'  | Busy {{ n }} when n > {k} -> "busy " ^ string_of_int n', '  | Busy _ -> "light"', '  | Done { why } -> why']
        elif t == 2:
            s += [f'let {n} (xs : int list) = List.map (fun x -> x * {k + 2} + 1) xs']
        elif t == 3:
            s += [f'let {n} (a : int) (b : int) = if a > b then a + {k} else b - {k}']
        elif t == 4:
            s += [f'let {n} (it : item) = {{ it with score = it.score +. {k}.5 }}']
        elif t == 5:
            s += [f'let {n} (msg : string) =', f'  let line = "{n}: " ^ msg in', '  print_endline line;', '  line']
        elif t == 6:
            if deps and F > 3:
                d = deps[k % len(deps)]
                s += [f'let {n} (x : int) = M{d}.f{d}_3 x {k} + {k}']
            else:
                s += [f'let {n} (x : int) = x * {k} + 1']
        else:
            s += [f'let {n} (r : item) =', f'  let a = r.id + {k} in', '  let b = List.map string_of_int [a; a + 1] in', '  (a, b)']
        s += ['']
    return '\n'.join(s)
for i in range(M):
    open(f'{out}/m{i}.ml', 'w').write(module(i))
top = list(range((L - 1) * per, min(M, L * per)))
app = [f'let () = print_endline (M{i}.f{i}_5 "x")' for i in top[:5]]
open(f'{out}/app.ml', 'w').write('\n'.join(app) + '\n')
