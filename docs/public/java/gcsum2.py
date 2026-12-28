#!/usr/bin/env python3
"""汇总一份 -Xlog:gc*,safepoint 日志：各类停顿的次数、平均、最长、合计；ZGC 另外统计分配停顿（Allocation Stall）。
用法：python3 gcsum2.py gc.log [从第几秒开始统计]"""
import re, sys
from collections import OrderedDict
log, since = sys.argv[1], float(sys.argv[2]) if len(sys.argv) > 2 else 0.0
pauses, stalls, cycles, sp_reach, sp_at = OrderedDict(), [], 0, [], []
ts = re.compile(r'^\[(\d+\.\d+)s\]')
for line in open(log, encoding='utf-8', errors='replace'):
    m = ts.match(line)
    if not m or float(m.group(1)) < since: continue
    # 分代 ZGC（JDK 21 起）的停顿行多一个前缀：y: / Y: 表示年轻代，O: 表示老年代
    m = re.search(r'\] GC\(\d+\) (?:[yYO]: )?(Pause [A-Za-z ]+?)((?: \(.*?\))*)(?: \d+M->\d+M\(\d+M\))? (\d+\.\d+)ms$', line.rstrip())
    if m and ('][gc ' in line or '][gc]' in line or 'gc,phases' in line):
        if 'gc,phases' in line and not m.group(1).startswith(('Pause Mark', 'Pause Relocate')): continue
        kind = m.group(1)
        g1 = re.match(r' \((Normal|Concurrent Start|Prepare Mixed|Mixed)\)', m.group(2))   # G1 的回收类型
        if g1: kind += ' (' + g1.group(1) + ')'
        pauses.setdefault(kind, []).append(float(m.group(3))); continue
    m = re.search(r'Allocation Stall \(.*?\) (\d+\.\d+)ms', line)
    if m: stalls.append(float(m.group(1))); continue
    if re.search(r'GC\(\d+\) ((Garbage|Minor|Major) Collection \(.*\).*->|Concurrent Mark Cycle \d)', line): cycles += 1
    m = re.search(r'Reaching safepoint: (\d+) ns.*At safepoint: (\d+) ns', line)
    if m: sp_reach.append(int(m.group(1)) / 1e6); sp_at.append(int(m.group(2)) / 1e6)
tot = 0.0
for k, v in pauses.items():
    tot += sum(v)
    print(f'  {k:<28}{len(v):>5} 次  平均 {sum(v)/len(v):>8.2f} ms  最长 {max(v):>8.2f} ms  合计 {sum(v):>7.0f} ms')
allp = [x for v in pauses.values() for x in v]
print(f'  停顿合计 {tot:.0f} ms，最长一次 {max(allp) if allp else 0:.1f} ms；并发回收 {cycles} 轮' +
      (f'；分配停顿 {len(stalls)} 次，合计 {sum(stalls):.0f} ms，最长 {max(stalls):.0f} ms' if stalls else ''))
if sp_reach:
    print(f'  全停顿（含非 GC）{len(sp_at)} 次：到达安全点最长 {max(sp_reach):.2f} ms，安全点内合计 {sum(sp_at):.0f} ms')
