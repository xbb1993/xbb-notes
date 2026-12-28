#!/usr/bin/env python3
"""从 G1 的 GC 日志里取“每次回收之后堆里还剩多少”，按时间窗口打印每个窗口里的最低值（低点）。
低点大致等于活对象的量：稳定的服务低点是平的，泄漏的服务低点一路上涨。
用法：python3 floor.py gc.log [窗口秒数，默认 10]"""
import re, sys
log, win = sys.argv[1], float(sys.argv[2]) if len(sys.argv) > 2 else 10.0
pat = re.compile(r'^\[(\d+\.\d+)s\].*\] GC\(\d+\) Pause (Young|Full).* (\d+)M->(\d+)M\((\d+)M\)')
buckets, fulls = {}, 0
for line in open(log, encoding='utf-8', errors='replace'):
    m = pat.match(line)
    if not m: continue
    t, kind, after = float(m.group(1)), m.group(2), int(m.group(4))
    b = int(t // win)
    lo, n, f = buckets.get(b, (10**9, 0, 0))
    buckets[b] = (min(lo, after), n + 1, f + (kind == 'Full'))
for b in sorted(buckets):
    lo, n, f = buckets[b]
    print(f'  {int(b*win):>4}～{int((b+1)*win):<4} 秒：回收 {n:>3} 次，回收后最低 {lo:>5} MB' + (f'，其中 Full GC {f} 次' if f else ''))
