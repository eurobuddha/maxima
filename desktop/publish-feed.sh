#!/usr/bin/env bash
# Parlons Desktop's OWN update feed (desktop 1.5.130+), the one DesktopUpdater.java reads:
#   https://eurobuddha.com/pandaapps/parlons-desktop.json
# Same shape as minimaCore Desktop's feed (copied from minimacore-desktop scripts/publish-pandamonium-feed.sh).
# Run it AFTER the desktop-v<ver> GitHub release carries all three installers (CI's .msi + .deb, and the local
# signed DMG uploaded as MaximaNode-<ver>-notarized.dmg): every row's file is downloaded from that release and
# hashed here, so a row is only written for bytes that are really there; the DMG must also pass desktop/verify-mac.sh.
# All three platforms or nothing (exit 1). The upload is atomic (.tmp then mv) and the live feed must equal the file
# written here, sha256 rows included. Release names must match DesktopUpdater.expectedName().
# Usage: desktop/publish-feed.sh <ver> "<release notes>"
set -euo pipefail
cd "$(dirname "$0")/.."
VER="${1:?version, e.g. 1.5.130}"; NOTES="${2:-Parlons Desktop $VER}"
[[ "$VER" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "version must look like 1.5.130, got: $VER"; exit 1; }
HOST="${STORE_HOST:-root@eurobuddha.com}"
REMOTE_DIR="/var/www/html/pandaapps"
BASE="https://github.com/eurobuddha/maxima/releases/download/desktop-v$VER"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
FEED="$TMP/parlons-desktop.json"
ROWS=""
for pair in "mac-arm64:MaximaNode-$VER-notarized.dmg" "win-x64:MaximaNode-$VER.msi" "linux-x64:maximanode_${VER}_amd64.deb"; do
  key="${pair%%:*}"; name="${pair#*:}"; url="$BASE/$name"
  curl -fsSL -o "$TMP/$name" "$url" || { echo "$name is not on release desktop-v$VER - refusing to write a partial feed"; exit 1; }
  if [ "$key" = "mac-arm64" ]; then desktop/verify-mac.sh "$TMP/$name" || { echo "$name fails verify-mac.sh - refusing to publish it"; exit 1; }; fi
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
scp -q "$FEED" "$HOST:$REMOTE_DIR/parlons-desktop.json.tmp"
ssh "$HOST" "mv -f $REMOTE_DIR/parlons-desktop.json.tmp $REMOTE_DIR/parlons-desktop.json"
curl -fsSL -H 'Cache-Control: no-cache' "https://eurobuddha.com/pandaapps/parlons-desktop.json?v=$VER" -o "$TMP/live.json"
python3 - "$FEED" "$TMP/live.json" "$VER" <<'PY'
import json, sys
written, live, ver = (json.load(open(sys.argv[1])), json.load(open(sys.argv[2])), sys.argv[3])
print('live feed:', live.get('version'), sorted(live.get('platforms', {})))
if live != written or live.get('version') != ver:
    print('LIVE FEED DIFFERS FROM WHAT WAS WRITTEN'); sys.exit(1)
print('ALL THREE PLATFORMS IN THE FEED - live feed equals the written file, sha256 rows included')
PY
