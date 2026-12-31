#!/usr/bin/env bash
# 只用 jstack 找出最忙的线程：隔几秒抓两次转储，比较每个线程第一行里的 cpu=…ms（JDK 11 及以上才有这个字段）
# 用法：./hotthreads.sh <进程号> [间隔秒数，默认 5] [显示几个，默认 5]
export LC_ALL=C.UTF-8
PID="$1"; SEC="${2:-5}"; TOP="${3:-5}"; JS="${JSTACK:-jstack}"
[ -n "$PID" ] || { echo "用法：$0 <进程号> [间隔秒数] [显示几个]"; exit 1; }
D=$(mktemp -d); trap 'rm -r "$D"' EXIT
"$JS" "$PID" > "$D/1" || exit 1; sleep "$SEC"; "$JS" "$PID" > "$D/2" || exit 1
awk -v top="$TOP" '
  function field(name,   m) { if (match($0, name "=[0-9.]+")) return substr($0, RSTART + length(name) + 1, RLENGTH - length(name) - 1) + 0; return -1 }
  /^"/ { n = $0; sub(/^"/, "", n); sub(/".*/, "", n); match($0, /nid=[^ ]+/); id = substr($0, RSTART, RLENGTH); k = id " " n; cpu = field("cpu"); el = field("elapsed")
         if (NR == FNR) { c1[k] = cpu; e1[k] = el; cur = "" } else if ((k in c1) && el > e1[k]) { p[k] = (cpu - c1[k]) / 10 / (el - e1[k]); cur = k; d[k] = 0 } else cur = ""; next }
  NR != FNR && cur != "" && /^\tat / { f = $0; sub(/^\tat /, "", f); sub(/java\.base@[0-9.]+\//, "", f); app = (f !~ /^(java|javax|jdk|sun)\./)
         if (d[cur] == 0 || (app && d[cur] < 4)) { s[cur] = s[cur] "\n      " f; d[cur]++ } }     # 栈顶一层，加上最靠上的三层非 JDK 代码
  NR != FNR && cur != "" && /Thread.State/ { st[cur] = $2 }
  END { for (i = 0; i < top; i++) { b = ""; for (k in p) if (b == "" || p[k] > p[b]) b = k; if (b == "") break; printf "  %5.1f%%  %s  %s%s\n", p[b], b, st[b], s[b]; delete p[b] } }' "$D/1" "$D/2"
