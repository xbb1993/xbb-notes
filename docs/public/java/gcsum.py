#!/usr/bin/env python3
# 汇总 -Xlog:gc* 日志：各类停顿的次数与时间、并发标记周期的时长、停顿类型的先后顺序
import re, sys, statistics as st
t = open(sys.argv[1]).read()
ev = []   # (time, gcid, kind, before, after, ms)
for m in re.finditer(r'\[([\d.]+)s\]\[info\s*\]\[gc\s*\] GC\((\d+)\) (Pause [^\n]*?) (\d+)M->(\d+)M\((\d+)M\) ([\d.]+)ms', t):
    ev.append((float(m.group(1)), int(m.group(2)), m.group(3), int(m.group(4)), int(m.group(5)), float(m.group(7))))
cyc = [(float(a), int(b), float(c)) for a, b, c in re.findall(r'\[([\d.]+)s\]\[info\s*\]\[gc\s*\] GC\((\d+)\) Concurrent Mark Cycle ([\d.]+)ms', t)]
undo = len(re.findall(r'Concurrent Undo Cycle [\d.]+ms', t))
kinds = {}
for e in ev: kinds.setdefault(e[2], []).append(e[5])
for k, v in kinds.items():
    print(f"{k:62s} {len(v):4d} 次  平均 {st.mean(v):8.2f} ms  最大 {max(v):8.2f} ms  合计 {sum(v):8.0f} ms")
if cyc: print(f"并发标记周期 {len(cyc)} 次：平均 {st.mean(c[2] for c in cyc):.0f} ms，最长 {max(c[2] for c in cyc):.0f} ms" + (f"；Undo 周期 {undo} 次" if undo else ""))
print(f"全部停顿合计 {sum(e[5] for e in ev):.0f} ms，最长一次 {max(e[5] for e in ev):.1f} ms")
def short(k):
    if k.startswith('Pause Young (Normal)'): s = 'N'
    elif k.startswith('Pause Young (Concurrent Start)'): s = 'CS'
    elif k.startswith('Pause Young (Prepare Mixed)'): s = 'PM'
    elif k.startswith('Pause Young (Mixed)'): s = 'M'
    elif k.startswith('Pause Remark'): s = 'Remark'
    elif k.startswith('Pause Cleanup'): s = 'Cleanup'
    elif k.startswith('Pause Full'): s = 'FULL'
    else: s = k
    if 'Humongous' in k: s += '(hum)'
    if 'Evacuation Failure' in k: s += '(EF)'
    return s
seq, last, n = [], None, 0
for e in ev:
    s = short(e[2])
    if s == last: n += 1
    else:
        if last: seq.append(last + (f"×{n}" if n > 1 else ""))
        last, n = s, 1
if last: seq.append(last + (f"×{n}" if n > 1 else ""))
lim = int(sys.argv[2]) if len(sys.argv) > 2 else 60
print("顺序：" + " → ".join(seq[:lim]) + (" …" if len(seq) > lim else ""))
