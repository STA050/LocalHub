#!/usr/bin/env bash
# Build the four LocalHub release packages into dist/:
#   LocalHub-<version>-linux.zip             slim, Linux/NAS (start.sh checks/downloads Node)
#   LocalHub-<version>-windows.zip           slim, Windows   (Start-LocalHub.bat checks/downloads Node)
#   LocalHub-<version>-linux-portable.zip    bundled Node, Linux x64, runs offline
#   LocalHub-<version>-windows-portable.zip  bundled Node, Windows x64, runs offline
# Usage: bash scripts/build-release.sh v1.0.4
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="${1:-v$(node -p "require('./package.json').version")}"
NODE_VER="v24.24.0"
LINUX_TAR="node-${NODE_VER}-linux-x64.tar.xz"
LINUX_SHA="e18f625c59096773a08eabc889e41a9b44a265478ca3ad36441b66f8216dde17"
WIN_ZIP="node-${NODE_VER}-win-x64.zip"
WIN_SHA="97cde0e6f2bfc44422cdb37ea507ca06f257b8bd70852ee532d44684e46561fc"
CACHE="${NODE_CACHE:-.cache-node}"
mkdir -p "$CACHE" dist
rm -f dist/LocalHub-*.zip

fetch() { # file sha
  if [ ! -f "$CACHE/$1" ]; then
    curl -fsSL -o "$CACHE/$1" "https://nodejs.org/dist/${NODE_VER}/$1"
  fi
  echo "$2  $CACHE/$1" | sha256sum -c - >/dev/null
}
fetch "$LINUX_TAR" "$LINUX_SHA"
fetch "$WIN_ZIP" "$WIN_SHA"

# Production dependencies only, in a clean staging tree.
STAGE="$PWD/.stage-release"
rm -rf "$STAGE" && mkdir -p "$STAGE"
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/deps"
cp package.json package-lock.json "$STAGE/deps/"
(cd "$STAGE/deps" && npm ci --omit=dev --ignore-scripts --no-audit --no-fund >/dev/null)
# Prune dev-only files from dependencies to keep the slim packages small.
find "$STAGE/deps/node_modules" \( -name "*.map" -o -name "*.d.ts" \) -delete
find "$STAGE/deps/node_modules" -type d \( -name test -o -name tests -o -name __tests__ -o -name docs -o -name example -o -name examples \) -prune -exec rm -rf {} + 2>/dev/null || true

COMMON=(README.md package.json package-lock.json public server test 修复说明.md 部署说明.txt 快速开始.txt)

assemble() { # destdir extra-files...
  local dest="$1"; shift
  mkdir -p "$dest"
  cp -r "${COMMON[@]}" "$@" "$dest/"
  cp -r "$STAGE/deps/node_modules" "$dest/"
}

assemble "$STAGE/server/localhub" start.sh
assemble "$STAGE/portable/LocalHub" Start-LocalHub.bat setup-firewall.bat
cp -r "$STAGE/server" "$STAGE/server-direct"
cp -r "$STAGE/portable" "$STAGE/portable-direct"

mkdir -p "$STAGE/server-direct/localhub/node/bin" "$STAGE/portable-direct/LocalHub/node"
tar -xJf "$CACHE/$LINUX_TAR" -C "$STAGE" "node-${NODE_VER}-linux-x64/bin/node"
cp "$STAGE/node-${NODE_VER}-linux-x64/bin/node" "$STAGE/server-direct/localhub/node/bin/node"
chmod +x "$STAGE/server-direct/localhub/node/bin/node"
unzip -q -o "$CACHE/$WIN_ZIP" "node-${NODE_VER}-win-x64/node.exe" -d "$STAGE"
cp "$STAGE/node-${NODE_VER}-win-x64/node.exe" "$STAGE/portable-direct/LocalHub/node/node.exe"

zip_pkg() { # staging-dir top-folder out-name
  (cd "$1" && zip -r -q "$OLDPWD/dist/$3" "$2")
  echo "dist/$3  $(du -h "dist/$3" | cut -f1)"
}
zip_pkg "$STAGE/server"          localhub "LocalHub-${VERSION}-linux.zip"
zip_pkg "$STAGE/portable"        LocalHub "LocalHub-${VERSION}-windows.zip"
zip_pkg "$STAGE/server-direct"   localhub "LocalHub-${VERSION}-linux-portable.zip"
zip_pkg "$STAGE/portable-direct" LocalHub "LocalHub-${VERSION}-windows-portable.zip"
(cd dist && sha256sum LocalHub-*.zip > SHA256SUMS.txt)
cat dist/SHA256SUMS.txt
