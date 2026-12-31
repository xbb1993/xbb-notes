#!/usr/bin/env python3
"""把 JFR 的执行采样画成火焰图（SVG）。
用法：jfr print --json --stack-depth 64 --events jdk.ExecutionSample rec.jfr > rec.json
      python3 flame.py rec.json flame.svg [线程名前缀]
横向：一个方法出现在多少份采样里；纵向：调用层次，下面调用上面。同一层里从左到右按名字排，不代表先后。"""
import json,sys,html
src,out=sys.argv[1],sys.argv[2]; pre=sys.argv[3] if len(sys.argv)>3 else ''
root={'n':0,'c':{}}
for e in json.load(open(src,encoding='utf-8'))['recording']['events']:
    v=e['values']; t=v.get('sampledThread') or {}
    if not (t.get('javaName') or '').startswith(pre) or not v.get('stackTrace'): continue
    fr=[f['method']['type']['name'].replace('/','.').split('.')[-1]+'.'+f['method']['name'] for f in v['stackTrace']['frames']][::-1]
    root['n']+=1; n=root
    for f in fr: n=n['c'].setdefault(f,{'n':0,'c':{}}); n['n']+=1
total=root['n']
# 去掉线程池那几层公共的外壳，从第一个"业务"方法画起
base=root
while len(base['c'])==1 and any(k.split('.')[0] in ('Thread','ThreadPoolExecutor$Worker','ThreadPoolExecutor','FutureTask') or 'lambda' in k or '$$Lambda' in k for k in base['c']): base=next(iter(base['c'].values()))
W,H,X0=680,20,20; rows=[]; maxd=0
def walk(n,x,d):
    global maxd
    for k in sorted(n['c']):
        c=n['c'][k]; w=W*c['n']/base['n']
        if w>=2.5: rows.append((x,d,w,k,c['n'])); maxd=max(maxd,d); walk(c,x,d+1)
        x+=w
walk(base,X0,0)
ht=70+(maxd+1)*H+34; pal=['#fde2c8','#fbd3b0','#fce8b8','#f8dcae','#fbe6d4']
o=[f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 720 {ht}" width="720" height="{ht}" font-family="-apple-system,Segoe UI,PingFang SC,Microsoft YaHei,Noto Sans CJK SC,sans-serif"><rect width="720" height="{ht}" fill="#fff"/>',
   f'<text x="20" y="28" font-size="16" font-weight="bold" fill="#222">火焰图：批处理线程的 CPU 花在哪里（实测，JFR 采样 {base["n"]} 份）</text>',
   '<text x="20" y="48" font-size="12" fill="#555">越宽 = 出现在越多的采样里；下面的方法调用上面的方法；左右顺序没有含义</text>']
for x,d,w,k,n in rows:
    y=60+(maxd-d)*H; app=k.startswith('DiagExp'); col='#cfe2ff' if app else pal[sum(map(ord,k))%5]
    o.append(f'<rect x="{x:.1f}" y="{y}" width="{max(w-0.6,0.5):.1f}" height="{H-1}" fill="{col}" stroke="{"#1a73e8" if app else "#e0a060"}" stroke-width="0.6"><title>{html.escape(k)} {100*n/base["n"]:.1f}%</title></rect>')
    lab=k+(f' {100*n/base["n"]:.0f}%' if w>150 else ''); m=int((w-6)/5.9)
    if m>=5: o.append(f'<text x="{x+3:.1f}" y="{y+14}" font-size="10.5" fill="#222">{html.escape(lab if len(lab)<=m else lab[:m-1]+"…")}</text>')
o.append(f'<text x="20" y="{ht-12}" font-size="12" fill="#555">蓝色 = 业务代码，橙色 = JDK 的代码</text></svg>'); open(out,'w',encoding='utf-8').write(''.join(o))
def tot(n,f):                  # 含某个方法的采样占比（同一份采样里递归出现只算一次）
    s=0
    for k,c in n['c'].items(): s+=c['n'] if k==f else tot(c,f)
    return s
names=set(); 
def coll(n):
    for k,c in n['c'].items(): names.add(k); coll(c)
coll(base); print(f'  采样 {base["n"]} 份；业务方法各出现在多少份采样里：')
for f in sorted((f for f in names if f.startswith('DiagExp')),key=lambda f:-tot(base,f)): print(f'    {100*tot(base,f)/base["n"]:5.1f}%  {f}')
