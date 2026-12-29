#!/usr/bin/env bash
set -euo pipefail

# DormPanel Sync Server 一键部署脚本（面向 ECS 100.93.75.119）
# 用法：在仓库根目录或 sync-server 目录下执行 sudo bash sync-server/deploy/install-ecs.sh

INSTALL_DIR="${INSTALL_DIR:-/opt/dormpanel-sync}"
PORT="${PORT:-8780}"
PUBLIC_URL="${PUBLIC_URL:-http://100.93.75.119:${PORT}}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_SRC="$(cd "${SCRIPT_DIR}/.." && pwd)"

echo "==> 检查 Node.js 版本（需要 >= 22.13）..."
if ! command -v node >/dev/null 2>&1; then
  echo "未检测到 node，请先安装 Node.js 22+（例如 nvm 或 NodeSource）。" >&2
  exit 1
fi
NODE_MAJOR="$(node -p "process.versions.node.split('.')[0]")"
if [ "${NODE_MAJOR}" -lt 22 ]; then
  echo "当前 Node.js 版本为 $(node -v)，需要 >= 22.13.0。" >&2
  exit 1
fi

echo "==> 准备独立核心模块..."
if [ -f "${SERVER_SRC}/scripts/bundle-core.mjs" ] && [ -d "${SERVER_SRC}/../fnos-app/src" ]; then
  node "${SERVER_SRC}/scripts/bundle-core.mjs"
fi

echo "==> 复制程序文件到 ${INSTALL_DIR}..."
mkdir -p "${INSTALL_DIR}/data"
cp -a "${SERVER_SRC}/package.json" "${SERVER_SRC}/package-lock.json" "${SERVER_SRC}/src" "${SERVER_SRC}/web" "${INSTALL_DIR}/" 2>/dev/null || \
  cp -a "${SERVER_SRC}/package.json" "${SERVER_SRC}/src" "${SERVER_SRC}/web" "${INSTALL_DIR}/"

echo "==> 安装生产依赖..."
cd "${INSTALL_DIR}"
npm install --omit=dev --no-audit --no-fund

if [ ! -f "${INSTALL_DIR}/.env" ]; then
  cat > "${INSTALL_DIR}/.env" <<EOF
HOST=0.0.0.0
PORT=${PORT}
DATA_DIR=${INSTALL_DIR}/data
PUBLIC_URL=${PUBLIC_URL}
SECURE_COOKIE=false
EOF
  chmod 600 "${INSTALL_DIR}/.env"
  echo "==> 已生成默认配置 ${INSTALL_DIR}/.env"
fi

if command -v systemctl >/dev/null 2>&1; then
  echo "==> 安装并启动 systemd 服务 dormpanel-sync..."
  cp "${SCRIPT_DIR}/dormpanel-sync.service" /etc/systemd/system/dormpanel-sync.service
  sed -i "s|/opt/dormpanel-sync|${INSTALL_DIR}|g" /etc/systemd/system/dormpanel-sync.service
  systemctl daemon-reload
  systemctl enable --now dormpanel-sync
  systemctl status dormpanel-sync --no-pager || true
else
  echo "==> 未检测到 systemd，可手动运行：cd ${INSTALL_DIR} && node --env-file=.env src/index.mjs"
fi

echo ""
echo "✅ 部署完成！请在浏览器访问：${PUBLIC_URL}"
echo "   首次打开页面将引导创建管理员账号；随后可在「管理」页生成 6 位配对码供 X08E / Android 手机直连。"
