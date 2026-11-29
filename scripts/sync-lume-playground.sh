#!/usr/bin/env bash
set -euo pipefail

# Syncs the trimmed Lume Playground runtime and app bundles from a local Lume
# checkout into AndAgent's WebView assets (app/src/main/assets/lume/).
# Excludes esbuild vendor assets, raw editor sources/, and desktop page files.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
LUME_DIR="${1:-${LUME_DIR:-$HOME/lume}}"
SRC_DIR="$LUME_DIR/website/playground"
DST_DIR="$REPO_ROOT/app/src/main/assets/lume"
INDEX_HTML="$DST_DIR/index.html"

if [ ! -d "$SRC_DIR" ]; then
  echo "ERROR: Lume playground directory not found: $SRC_DIR" >&2
  echo "Usage: $0 [path/to/lume]" >&2
  exit 1
fi

for required in prelude.js runtime.js renderer.js sources.js; do
  if [ ! -f "$SRC_DIR/$required" ]; then
    echo "ERROR: missing required file: $SRC_DIR/$required" >&2
    exit 1
  fi
done

if [ ! -d "$SRC_DIR/apps" ]; then
  echo "ERROR: missing apps directory: $SRC_DIR/apps" >&2
  exit 1
fi

mkdir -p "$DST_DIR/apps"

# Copy core runtime files (never copy vendor/, sources/, upstream index.html, page.js, or playground.css)
for file in prelude.js runtime.js renderer.js sources.js; do
  cp "$SRC_DIR/$file" "$DST_DIR/$file"
done

# Sync apps/*.js cleanly (remove stale bundles, copy current ones)
rm -f "$DST_DIR/apps/"*.js
cp "$SRC_DIR/apps/"*.js "$DST_DIR/apps/"

# Regenerate the app script list inside index.html deterministically
if [ -f "$INDEX_HTML" ]; then
  python3 - "$DST_DIR" "$INDEX_HTML" <<'PY'
import glob
import os
import sys

dst_dir, index_html = sys.argv[1], sys.argv[2]
apps = sorted(
    os.path.basename(p)
    for p in glob.glob(os.path.join(dst_dir, "apps", "*.js"))
)
start_marker = "  <!-- LUME_APPS_START -->"
end_marker = "  <!-- LUME_APPS_END -->"

with open(index_html, "r", encoding="utf-8") as f:
    text = f.read()

start_idx = text.index(start_marker)
end_idx = text.index(end_marker)
block = "\n".join(f'  <script defer src="apps/{name}"></script>' for name in apps)
updated = (
    text[: start_idx + len(start_marker)]
    + "\n"
    + block
    + "\n"
    + text[end_idx:]
)

with open(index_html, "w", encoding="utf-8") as f:
    f.write(updated)
PY
fi

LUME_SHA="unknown"
if git -C "$LUME_DIR" rev-parse --short HEAD >/dev/null 2>&1; then
  LUME_SHA="$(git -C "$LUME_DIR" rev-parse HEAD)"
fi

APP_COUNT="$(find "$DST_DIR/apps" -maxdepth 1 -name '*.js' | wc -l | tr -d ' ')"
TOTAL_SIZE="$(du -sh "$DST_DIR" | awk '{print $1}')"

echo "Synced Lume Playground from: $SRC_DIR"
echo "Lume commit: $LUME_SHA"
echo "App bundles: $APP_COUNT"
echo "Target size: $TOTAL_SIZE ($DST_DIR)"
