#!/usr/bin/env python3
"""比较两份类直方图（jcmd <pid> GC.class_histogram 的输出），列出字节数增长最多的类。
用法：python3 histdiff.py 早的.txt 晚的.txt [列出前几个，默认 8]"""
import re, sys
def load(fn):
    d = {}
    for line in open(fn, encoding='utf-8', errors='replace'):
        m = re.match(r'\s*\d+:\s+(\d+)\s+(\d+)\s+(\S+)', line)
        if m: d[m.group(3)] = (int(m.group(1)), int(m.group(2)))
    return d
a, b = load(sys.argv[1]), load(sys.argv[2])
top = int(sys.argv[3]) if len(sys.argv) > 3 else 8
rows = sorted(((b[k][1] - a.get(k, (0, 0))[1], b[k][0] - a.get(k, (0, 0))[0], k) for k in b), reverse=True)[:top]
print(f'  {"增加的字节":>14} {"增加的个数":>12}  类')
for db, dn, k in rows: print(f'  {db:>19,} {dn:>17,}  {k}')
tot_a, tot_b = sum(v[1] for v in a.values()), sum(v[1] for v in b.values())
print(f'  全部类合计：{tot_a/1048576:.0f} MB → {tot_b/1048576:.0f} MB')
