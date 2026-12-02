#!/usr/bin/env bash
# Parlons Desktop's OWN update feed (desktop 1.5.129+), the one DesktopUpdater.java reads:
#   https://eurobuddha.com/pandaapps/parlons-desktop.json
# Same shape as minimaCore Desktop's feed (copied from minimacore-desktop scripts/publish-pandamonium-feed.sh).
# Run it AFTER the desktop-v<ver> GitHub release carries all three installers (CI's .msi + .deb, and the local
# signed DMG uploaded as MaximaNode-<ver>-notarized.dmg): every row's file is downloaded from that release and
# hashed here, so a row is only written for bytes that are really there. All three platforms or nothing (exit 1).
# Usage: desktop/publish-feed.sh <ver> "<release notes>"
set -euo pipefail
cd "$(dirname "$0")/.."
VER="${1:?version, e.g. 1.5.129}"; NOTES="${2:-Parlons Desktop $VER}"
HOST="${STORE_HOST:-root@eurobuddha.com}"
REMOTE_DIR="/var/www/html/pandaapps"
BASE="https://github.com/eurobuddha/maxima/releases/download/desktop-v$VER"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
FEED="$TMP/parlons-desktop.json"
ROWS=""
for pair in "mac-arm64:MaximaNode-$VER-notarized.dmg" "win-x64:MaximaNode-$VER.msi" "linux-x64:maximanode_${VER}_amd64.deb"; do
  key="${pair%%:*}"; name="${pair#*:}"; url="$BASE/$name"
  curl -fsSL -o "$TMP/$name" "$url" || { echo "$name is not on release desktop-v$VER - refusing to write a partial feed"; exit 1; }
  sha="$(shasum -a 256 "$TMP/$name" | cut -d' ' -f1)"; size="$(wc -c < "$TMP/$name" | tr -d ' ')"
  echo "$key: $name sha256 $sha ($size bytes)"
  ROWS="$ROWS$key $url $sha $size"$'\n'
done
printf '%s' "$ROWS" | python3 -c '
import json, sys, datetime
ver, notes, out = sys.argv[1], sys.argv[2], sys.argv[3]
plat = {}
for line in sys.stdin.read().split("\n"):
    if not line.strip(): continue
    key, url, sha, size = line.split(" ")
    plat[key] = {"file": url, "sha256": sha, "size": int(size)}
assert sorted(plat) == ["linux-x64", "mac-arm64", "win-x64"], plat
json.dump({"app": "Parlons Desktop", "version": ver, "date": datetime.date.today().isoformat(), "notes": notes, "platforms": plat},
          open(out, "w"), indent=2)
' "$VER" "$NOTES" "$FEED"
ssh "$HOST" "mkdir -p $REMOTE_DIR"
scp -q "$FEED" "$HOST:$REMOTE_DIR/parlons-desktop.json"
curl -fsSL https://eurobuddha.com/pandaapps/parlons-desktop.json | python3 -c "
import sys, json
d = json.load(sys.stdin); p = d.get('platforms', {}); need = ['mac-arm64', 'win-x64', 'linux-x64']
missing = [k for k in need if k not in p or d['version'] not in p[k]['file'] or len(p[k].get('sha256', '')) != 64]
print('live feed:', d['version'], sorted(p))
if d['version'] != '$VER' or missing: print('INCOMPLETE FEED - missing', missing); sys.exit(1)
print('ALL THREE PLATFORMS IN THE FEED')"
