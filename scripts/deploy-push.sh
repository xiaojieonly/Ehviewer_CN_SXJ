#!/bin/bash
# deploy-push.sh - 在目标机上备份并换上新的 app.jar，然后重启服务
#
# 前提（由调用方完成）：
#   /tmp/app.jar.new 已经 scp 到位，sha256 与本地一致。
#
# 步骤：停服 → 备份旧 jar / db / security.key 到 backups-manual/<时间戳>-predeploy
#       → install 新 jar → 起服 → 轮询 health 到 200。
#
# 用法（在目标机上，需 root）：
#   sudo bash /tmp/deploy-push.sh
set -euo pipefail

STAMP=$(date +%Y%m%d-%H%M%S)
BACKUP=<deploy-dir>/AnotherViewer/backups-manual/"$STAMP"-predeploy
mkdir -p "$BACKUP"

systemctl stop anotherviewer-web
cp -a <deploy-dir>/AnotherViewer/lib/app.jar "$BACKUP"/app.jar.prev
cp -a <deploy-dir>/AnotherViewer/data/anotherviewer.db "$BACKUP"/anotherviewer.db
cp -a <deploy-dir>/AnotherViewer/data/security.key "$BACKUP"/security.key 2>/dev/null || true

install -o <user> -g <user> -m 644 /tmp/app.jar.new <deploy-dir>/AnotherViewer/lib/app.jar
rm -f /tmp/app.jar.new
systemctl start anotherviewer-web

echo "BACKUP=$BACKUP"
for i in $(seq 1 40); do
  code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8081/api/v1/health || true)
  if [ "$code" = "200" ]; then echo "HEALTH=200 after ${i}s"; break; fi
  sleep 1
done
systemctl show anotherviewer-web -p NRestarts -p ExecMainStatus
