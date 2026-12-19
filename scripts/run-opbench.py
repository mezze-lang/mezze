#!/usr/bin/env python3
"""Run a generated per-operation bench case (scripts/gen-opbench.py) to CONVERGENCE.

    bash bench/capped.sh -t 285 NAME -- python3 scripts/run-opbench.py <case> <n> <out.tsv> [budget_s]

One process per kernel, three timed passes each. A kernel's number is believed only when
its last two passes agree (within 1.3x): a kernel that is still being compiled reports a
last pass far below its second, and recording that pass — as the first sweep did — put
`size` at 1.6 µs a call and `any` at 3.8 µs; with enough repetitions they are 16 ns and
9 ns. A kernel that has not converged is re-run with 6x the repetitions, up to three
times. Rows already in <out.tsv> are skipped, so the script is resumable: call it again
until it prints `done`. It must be run through bench/capped.sh.

Row: k, op, n, reps, pass1, pass2, pass3 (ps per element), converged (1/0), checksum.
"""
import os, re, subprocess, sys, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
case, n, out = sys.argv[1], int(sys.argv[2]), sys.argv[3]
budget = float(sys.argv[4]) if len(sys.argv) > 4 else 240.0
kernels = [('0', 'walk_floor_fold')] + [tuple(l.rstrip('\n').split('\t')[:2])
           for l in open(os.path.join(ROOT, 'bench/cases', case, 'KERNELS.tsv'))]
done = set()
if os.path.exists(out):
    done = {l.split('\t')[0] for l in open(out) if l.strip()}
opts = subprocess.run(['bash', os.path.join(ROOT, 'bench/java/run.sh'), '--opts'],
                      capture_output=True, text=True).stdout.strip()
env = dict(os.environ, MEZZE_JAVA_OPTS=opts)
binary = os.path.join(ROOT, 'bench/cases', case, '.build', case)
t0 = time.time()

def run(k, reps, limit):
    try:
        p = subprocess.run([binary, k, str(n), str(reps)], capture_output=True, text=True,
                           timeout=limit, env=env)
    except subprocess.TimeoutExpired:
        return None, 'TIMEOUT'
    rows = re.findall(r'(-?\d+) ps/elem\s+sum=(-?\d+)', p.stdout)
    if len(rows) < 3:
        return None, (p.stdout + p.stderr).strip().splitlines()[-1][:120] if (p.stdout + p.stderr).strip() else 'NO OUTPUT'
    return [int(r[0]) for r in rows[-3:]], rows[-1][1]

for k, op in kernels:
    if k in done: continue
    if time.time() - t0 > budget: print('budget'); sys.exit(0)
    reps = max(200, 2_000_000 // n)          # 2e6 elements a pass to start
    best = None
    for attempt in range(4):
        ps, extra = run(k, reps, 40)
        if ps is None:
            best = (reps, -1, -1, -1, 0, extra); break
        conv = 1 if max(ps[1], ps[2]) <= 1.3 * max(1, min(ps[1], ps[2])) else 0
        best = (reps, ps[0], ps[1], ps[2], conv, extra)
        passtime = ps[2] * n * reps / 1e12
        if conv and passtime >= 0.05: break
        if passtime * 6 > 8: break              # the next attempt would not fit
        reps *= 6
    with open(out, 'a') as f:
        f.write('\t'.join([k, op, str(n)] + [str(x) for x in best]) + '\n')
print('done')
