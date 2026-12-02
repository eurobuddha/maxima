# maxima — working rules

## Versioning guardrail — every code change ships with a version bump

Real funds, real chain. NEVER change code without bumping the version
(versionCode + versionName in app/build.gradle), so every committed state is distinct, reversible and trackable. One
logical change = one version = one commit = one push, in order. Enforced by a
pre-commit hook (.githooks/pre-commit, install once: sh .githooks/install.sh)
that blocks a code change with no version bump. Do NOT bypass with --no-verify.
Docs/config-only commits need no bump.

## Signed desktop (Parlons / Maxima Desktop) releases (since desktop 1.5.33, 2026-09-04)
The Developer ID certificate + notary profile `minimadesk` exist on this Mac. The mac DMG for any
`desktop-vX.Y.Z` release is built with `desktop/release-mac.sh` (jpackage `--mac-sign`, notarize, staple,
then `desktop/verify-mac.sh <dmg>` must print ALL OK) — never a plain `:desktop:jpackage` for something that
ships. CI's mac DMG is unsigned until the `MACOS_CERT_P12`/`MACOS_SIGN_IDENTITY`/`APPLE_*` secrets exist:
upload the local signed DMG over it (`gh release upload desktop-vX.Y.Z desktop/build/jpackage/MaximaNode-X.Y.Z.dmg --clobber`).
Bump `desktop/build.gradle` `version` AND `DesktopMain.APP_VERSION` together. Family rule: `../CLAUDE.md`
"Desktop builds are SIGNED".

## Parlons Desktop updates itself from a feed (since desktop 1.5.130)
`DesktopUpdater` (a Java port of minimaCore Desktop's `main/updater.js`) reads
`https://eurobuddha.com/pandaapps/parlons-desktop.json` ~8 s after launch and every 6 h: the header version pill
turns into "Update <version>" and Settings → App updates downloads the installer to ~/Downloads, verifies sha256 +
size, and reveals it (never installs). A release is not finished until the feed lists it: after the
`desktop-vX.Y.Z` release carries all three installers (CI's .msi + .deb, the signed `MaximaNode-X.Y.Z-notarized.dmg`),
run `desktop/publish-feed.sh X.Y.Z "<notes>"` — it hashes the release's real bytes, writes all three platform rows or
nothing, uploads, and verifies the live feed. A row is offered only when its file is EXACTLY
`https://github.com/eurobuddha/maxima/releases/download/desktop-vX.Y.Z/` + `MaximaNode-X.Y.Z-notarized.dmg` /
`MaximaNode-X.Y.Z.msi` / `maximanode_X.Y.Z_amd64.deb` (redirects may only stay on github.com /
*.githubusercontent.com), with a sha256 and a size; a
redirect onto this machine (127.0.0.1 / localhost — the node RPC) is refused unless the feed itself is loopback; a
downloaded DMG must also be signed by team Z4JD286WF4 (codesign requirement) before it is revealed.
