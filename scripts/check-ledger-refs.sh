#!/usr/bin/env bash
# 账本引用号自检：ROADMAP-TODO.md 里的短 commit 号是否还能在当前历史解析。
#
# 背景（2026-12-25 对账）：历史重写后账本里大量 7 位短号已失效（对账后实测 110 个里 83 个解析不了），
# 于是「✅ + commit」的追责链断了。这个脚本把这件事变成一条命令，方便每轮收口时自检。
#
# 用法：
#   scripts/check-ledger-refs.sh            # 报告模式，永远 exit 0
#   scripts/check-ledger-refs.sh --strict   # 有失效引用就 exit 1（待基线清零后再接 CI）
set -u

cd "$(dirname "$0")/.." || exit 2
LEDGER="${LEDGER:-ROADMAP-TODO.md}"
[ -f "$LEDGER" ] || { echo "找不到 $LEDGER" >&2; exit 2; }

# 只认「看起来像 commit 短号」的 7..40 位 hex；顺手排除纯数字（版本号/计数）
refs=$(grep -oE '\b[0-9a-f]{7,40}\b' "$LEDGER" | grep -E '[a-f]' | sort -u)

ok=0
missing=0
missing_list=""
for h in $refs; do
  if git cat-file -e "${h}^{commit}" 2>/dev/null; then
    ok=$((ok + 1))
  else
    missing=$((missing + 1))
    missing_list="${missing_list}${h} "
  fi
done

total=$((ok + missing))
echo "账本引用号自检（$LEDGER）: 共 ${total} 个，可解析 ${ok}，失效 ${missing}"
if [ "$missing" -gt 0 ]; then
  echo "失效引用（历史重写前生成的旧号，勿再当作证据引用）:"
  # 每行 8 个，便于阅读
  printf '%s\n' $missing_list | paste - - - - - - - - 2>/dev/null || printf '%s\n' $missing_list
fi

if [ "${1:-}" = "--strict" ] && [ "$missing" -gt 0 ]; then
  exit 1
fi
exit 0
