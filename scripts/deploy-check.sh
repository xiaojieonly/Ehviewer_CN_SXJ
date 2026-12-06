#!/bin/bash
# deploy-check.sh - 在目标机上核对服务状态、健康码与常驻内存
#
# 用法（在目标机上）：
#   bash deploy-check.sh
pid=$(systemctl show -p MainPID --value anotherviewer-web)
rss=$(awk '/VmRSS/ {print $2}' /proc/"$pid"/status)
awk -v r="$rss" 'BEGIN {printf "RSS=%.2fG\n", r/1048576}'
curl -s -o /dev/null -w 'HEALTH=%{http_code}\n' http://127.0.0.1:8081/api/v1/health
systemctl show anotherviewer-web -p ActiveState -p SubState -p NRestarts
