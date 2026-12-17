#!/usr/bin/env bash
# Downloads xterm.js + fit addon (MIT) into app/src/main/assets/terminal/vendor.
set -euo pipefail

XTERM_VERSION="6.0.0"
FIT_VERSION="0.11.0"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/assets/terminal/vendor"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$OUT"

curl -fsSL "https://registry.npmjs.org/@xterm/xterm/-/xterm-${XTERM_VERSION}.tgz" -o "$WORK/xterm.tgz"
tar -xzf "$WORK/xterm.tgz" -C "$WORK" package/lib/xterm.js package/css/xterm.css

curl -fsSL "https://registry.npmjs.org/@xterm/addon-fit/-/addon-fit-${FIT_VERSION}.tgz" -o "$WORK/fit.tgz"
tar -xzf "$WORK/fit.tgz" -C "$WORK" package/lib/addon-fit.js

cp "$WORK/package/lib/xterm.js" "$OUT/xterm.js"
cp "$WORK/package/css/xterm.css" "$OUT/xterm.css"
cp "$WORK/package/lib/addon-fit.js" "$OUT/addon-fit.js"

echo "xterm.js ${XTERM_VERSION} + addon-fit ${FIT_VERSION} -> $OUT"
