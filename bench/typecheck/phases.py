#!/usr/bin/env python3
# phases.py ERRFILE [TOP] — adds up MEZZE_TIMING lines of the main thread by phase, using each line's self time so nested phases are not counted twice.
import sys, re, collections
top = int(sys.argv[2]) if len(sys.argv) > 2 else 15
self_ms, count = collections.Counter(), collections.Counter()
gap, own, total = {}, {}, 0.0
other = collections.Counter()
lines = open(sys.argv[1]).read().splitlines()
main = next(re.search(r' t=(\S+)', l).group(1) for l in lines if ' check-total ' in l)
for line in lines:
    m = re.match(r'\[timing\] (\S+) (\S+) (?:([\d.]+)ms )?self=([\d.]+)ms(?: own=([\d.]+)ms)?', line)
    if not m: continue
    mod, name, incl, slf, o = m.groups()
    t = re.search(r' t=(\S+)', line)
    if t and t.group(1) != main:
        other[t.group(1)] += float(slf) if '/' not in name else 0; continue
    if name == 'check-total': total = float(incl)
    self_ms[name] += float(slf); count[name] += 1
    if name == 'check-module': gap[mod], own[mod] = float(slf), float(o)
sm = sum(self_ms.values())
print(f'check-total {total:.0f} ms; self times add up to {sm:.0f} ms')
print(f'untimed (self of check-module + check-total): {self_ms["check-module"] + self_ms["check-total"]:.0f} ms = {100 * (self_ms["check-module"] + self_ms["check-total"]) / max(total, 1):.1f}%')
worst = max((g / max(own[k], 0.001), k) for k, g in gap.items() if own[k] > 20) if any(v > 20 for v in own.values()) else (0, '-')
print(f'per module (own > 20 ms): worst untimed share {100 * worst[0]:.1f}% ({worst[1]})')
for k, v in self_ms.most_common(top):
    print(f'{k:24s} {v:9.1f} ms {100 * v / max(sm, 1):5.1f}%  n={count[k]}')
for k, v in other.items(): print(f'(thread {k}, not in the wall time: {v:.0f} ms busy)')
