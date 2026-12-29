#!/bin/bash
# 示例启动脚本：按实际部署路径设置 APP_HOME，密钥只从 600 权限的环境文件读取
APP_HOME="${APP_HOME:-.}"
cd "$APP_HOME" || exit 1
if [ -f .env.qa ]; then
  set -a
  . .env.qa
  set +a
fi
exec setsid nohup /usr/bin/env -u QB_DB_PASSWORD java -Djava.library.path="$APP_HOME" \
  -jar "$APP_HOME/target/QwProject-0.0.1-SNAPSHOT.jar" --server.port=8866 >> "$APP_HOME/app.log" 2>&1 &
