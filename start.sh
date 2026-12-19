#!/bin/sh
# LocalHub 服务端启动脚本(Linux / NAS)
# 检查顺序:包内 Node -> 系统 Node(>=22.5) -> 都没有才自动下载到 ./node/
cd "$(dirname "$0")" || exit 1

NODE_VER="v24.24.0"

check_node() {
  [ -n "$1" ] && [ -x "$1" ] && "$1" -e \
    "const p=process.versions.node.split('.').map(Number);if(p[0]<22||(p[0]===22&&p[1]<5))process.exit(1);require('node:sqlite')" \
    >/dev/null 2>&1
}

NODE=""
if check_node "./node/bin/node"; then
  NODE="./node/bin/node"
elif command -v node >/dev/null 2>&1 && check_node "$(command -v node)"; then
  NODE="node"
else
  echo "未找到可用的 Node.js(需要 22.5+),开始自动下载 $NODE_VER ..."
  case "$(uname -m)" in
    x86_64|amd64) ARCH="x64" ;;
    aarch64|arm64) ARCH="arm64" ;;
    *) echo "[ERROR] 不支持的 CPU 架构: $(uname -m),请手动安装 Node.js 22.5+"; exit 1 ;;
  esac
  if ls /lib/ld-musl-* >/dev/null 2>&1; then
    if [ "$ARCH" = "x64" ]; then ARCH="x64-musl"; else
      echo "[ERROR] arm64 + musl 无官方 Node 包,请手动安装 Node.js 22.5+"; exit 1
    fi
  fi
  case "$ARCH" in
    x64)      SHA="e18f625c59096773a08eabc889e41a9b44a265478ca3ad36441b66f8216dde17" ;;
    arm64)    SHA="1d72b6c0f94bed300f455af7a57c373b1b899cf6768c51176b336a200db5de31" ;;
    x64-musl) SHA="7b35d1d9da56face34504facaebbcdc8118cfcd691d20ae7cf23eeffac6fa595" ;;
  esac
  FILE="node-$NODE_VER-linux-$ARCH.tar.xz"
  TMP="node-download.tar.xz"
  rm -f "$TMP"
  for BASE in "https://npmmirror.com/mirrors/node/$NODE_VER" "https://nodejs.org/dist/$NODE_VER"; do
    echo "下载: $BASE/$FILE"
    if command -v curl >/dev/null 2>&1; then
      curl -fL --retry 2 -o "$TMP" "$BASE/$FILE" && break
    elif command -v wget >/dev/null 2>&1; then
      wget -O "$TMP" "$BASE/$FILE" && break
    else
      echo "[ERROR] 没有 curl 也没有 wget,无法自动下载,请手动安装 Node.js 22.5+"; exit 1
    fi
    rm -f "$TMP"
  done
  if [ ! -f "$TMP" ]; then
    echo "[ERROR] Node 下载失败,请检查网络,或手动安装 Node.js 22.5+ 后重试"; exit 1
  fi
  echo "校验 SHA256 ..."
  if command -v sha256sum >/dev/null 2>&1; then
    echo "$SHA  $TMP" | sha256sum -c - >/dev/null 2>&1 || { echo "[ERROR] 校验失败,下载文件损坏或被篡改"; rm -f "$TMP"; exit 1; }
  elif command -v shasum >/dev/null 2>&1; then
    echo "$SHA  $TMP" | shasum -a 256 -c - >/dev/null 2>&1 || { echo "[ERROR] 校验失败,下载文件损坏或被篡改"; rm -f "$TMP"; exit 1; }
  fi
  mkdir -p node
  tar --no-same-owner -xJf "$TMP" -C node --strip-components=1 "node-$NODE_VER-linux-$ARCH/bin/node" \
    || { echo "[ERROR] 解压失败(需要 tar 支持 xz)"; rm -f "$TMP"; exit 1; }
  rm -f "$TMP"
  chmod +x ./node/bin/node
  if ! check_node "./node/bin/node"; then
    echo "[ERROR] 下载的 Node 无法运行,请手动安装 Node.js 22.5+"; exit 1
  fi
  NODE="./node/bin/node"
  echo "Node 已就绪: $($NODE -v)(保存在 ./node/,以后启动不再下载)"
fi

if [ ! -d node_modules ]; then
  echo "[ERROR] 缺少 node_modules 依赖,请使用完整的服务端/portable 包"
  exit 1
fi
echo "LocalHub 启动中: http://<本机IP>:5217 (Ctrl+C 停止)"
exec "$NODE" server/index.js
