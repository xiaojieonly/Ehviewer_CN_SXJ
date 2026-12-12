#!/usr/bin/env bash
# 双端基础树漂移检查：app（Android）与 anotherviewer-core（服务端）各有一份
# 客户端基础层副本（parser / data / exception / util）。上游修复只改 Android 时，
# 服务端副本不会自动更新；本脚本列出两边同名文件的差异规模，供人工判断是否需要同步。
#
# 用法：scripts/base-parity-report.sh
# 退出码恒为 0（报告型工具）；需要逐字对齐的解析器层在输出中以 [parser] 标注。

set -u
cd "$(dirname "$0")/.." || exit 1

APP=app/src/main/java
CORE=anotherviewer-core/src/main/java
PKGS="com/hippo/anotherviewer/client com/hippo/anotherviewer/util com/hippo/util"

count_diff() {
  # 忽略行尾差异后统计 diff 行数
  diff <(sed 's/\r$//' "$1") <(sed 's/\r$//' "$2") 2>/dev/null | wc -l | tr -d ' '
}

echo "app  <-  core 同名文件差异（行数，越大漂移越多）"
for pkg in $PKGS; do
  [ -d "$CORE/$pkg" ] || continue
  find "$CORE/$pkg" -name '*.java' | while read -r coref; do
    rel=${coref#"$CORE"/}
    appf="$APP/$rel"
    if [ ! -f "$appf" ]; then
      echo "APP-MISSING  $rel"
      continue
    fi
    n=$(count_diff "$appf" "$coref")
    if [ "$n" -gt 0 ]; then
      tag=""
      case "$rel" in
        com/hippo/anotherviewer/client/parser/*) tag=" [parser]" ;;
      esac
      printf '%6s%s  %s\n' "$n" "$tag" "$rel"
    fi
  done
done | sort -k1,1nr

echo
echo "提示：[parser] 文件应逐字一致（仅允许 import/日志/TextUtil 平台差异）；"
echo "      改动共享解析逻辑时，请同时更新 app 与 anotherviewer-core 两份副本并补两端单测。"
