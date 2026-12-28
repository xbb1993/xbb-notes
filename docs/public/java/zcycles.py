#!/usr/bin/env python3
"""JDK 17 的 ZGC 日志：每一轮回收多长、这期间应用又分配了多少。用法：python3 zcycles.py gc.log [从第几秒开始]"""
import re, sys
log, since = sys.argv[1], float(sys.argv[2]) if len(sys.argv) > 2 else 0.0
start, rows, alloc, live, mark = {}, [], {}, {}, {}
for line in open(log, encoding='utf-8', errors='replace'):
    m = re.match(r'\[(\d+\.\d+)s\]', line)
    if not m: continue
    t = float(m.group(1))
    m2 = re.search(r'\] GC\((\d+)\) Garbage Collection \(([^()]*)\)\s*$', line)
    if m2: start[m2.group(1)] = (t, m2.group(2)); continue
    m2 = re.search(r'GC\((\d+)\) Allocated:\s+-\s+\d+M \(\d+%\)\s+\d+M \(\d+%\)\s+(\d+)M', line)
    if m2: alloc[m2.group(1)] = int(m2.group(2)); continue
    m2 = re.search(r'GC\((\d+)\)\s+Live:\s+-\s+(\d+)M', line)
    if m2: live[m2.group(1)] = int(m2.group(2)); continue
    m2 = re.search(r'GC\((\d+)\) Concurrent Mark (\d+\.\d+)ms', line)
    if m2: mark[m2.group(1)] = float(m2.group(2)); continue
    m2 = re.search(r'\] GC\((\d+)\) Garbage Collection \(([^()]*)\) (\d+)M\((\d+)%\)->(\d+)M\((\d+)%\)', line)
    if m2 and m2.group(1) in start and start[m2.group(1)][0] >= since:
        g = m2.group(1); rows.append((t - start[g][0], alloc.get(g, 0), live.get(g, 0), mark.get(g, 0), start[g][1]))
n = len(rows); d = sum(r[0] for r in rows); a = sum(r[1] for r in rows); kinds = {}
for r in rows: kinds[r[4]] = kinds.get(r[4], 0) + 1
print(f'  {n} 轮；每轮平均 {d/n:.2f} 秒（其中并发标记 {sum(r[3] for r in rows)/n/1000:.2f} 秒）；一轮期间应用又分配了 {a/n:.0f} MB（约 {a/d:.0f} MB/秒）；'
      f'活对象 {sum(r[2] for r in rows)/n:.0f} MB；触发原因 {kinds}')
