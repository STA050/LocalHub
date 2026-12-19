#!/usr/bin/env bash
# Assemble and pack the fnOS .fpk (native app, no Docker).
# Requires: fnpack on PATH, Node linux-x64 binary at $NODE_BIN,
#           production node_modules in ../node_modules (npm ci --omit=dev in repo root)
set -euo pipefail
cd "$(dirname "$0")"
: "${NODE_BIN:?set NODE_BIN to a linux-x64 node binary}"
rm -rf app/server app/public app/node_modules app/node
cp -r ../server ../public ../node_modules ../package.json ../package-lock.json app/
mkdir -p app/node/bin
cp "$NODE_BIN" app/node/bin/node
chmod +x app/node/bin/node cmd/*
if [ -n "${VERSION:-}" ]; then
  sed -i "s/^version=.*/version=\"${VERSION#v}\"/" manifest
fi
fnpack build --nosign
echo "Built LocalHub.fpk (unsigned, for manual install)"
