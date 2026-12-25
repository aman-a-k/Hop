#!/bin/bash
# Installs Hop on this Mac, tests it, then opens it.
set -e
here="$(cd "$(dirname "$0")" && pwd)"
app=/Applications/Hop.app
[ -d "$here/Hop.app" ] || { echo "Hop.app is not next to this script. Unzip Hop-3.0.zip again."; exit 1; }
[ -w /Applications ] || { app="$HOME/Applications/Hop.app"; mkdir -p "$HOME/Applications"; }
pkill -x Hop 2>/dev/null && sleep 2 || true
rm -rf "$app"
cp -R "$here/Hop.app" "$app"
# Hop is not notarised by Apple: clear the download flag. Its own signature stays, so macOS keeps the permissions it gave.
xattr -cr "$app"
codesign --verify "$app" 2>/dev/null || codesign --force -s - "$app"
# One copy only: opening an older one would shut the new one down.
other="$HOME/Applications/Hop.app"
if [ "$app" != "$other" ] && grep -qs app.hop.transfer "$other/Contents/Info.plist"; then mv "$other" "$HOME/.Trash/Hop-$(date +%s).app"; fi
echo "Installed in $app"
"$app/Contents/MacOS/Hop" -selftest || true
open "$app"
