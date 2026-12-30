#!/bin/bash
# Makes the zip that installs the ROM's small updates from the menu of OrangeFox, TWRP or another recovery that runs
# install zips: from an SD card, a USB drive or by adb sideload. The app makes the same zip on the phone by itself.
#   update_zip.sh <updater> <out.zip> <update.delta> [...]    the updates in the order of their ROMs
#   update_zip.sh <updater> <out.zip> --undo                  goes back to the ROM before the last update
# <updater> is Skyward's (crate skyward-updater), for arm64. It takes only updates signed with the keys it was built with.
set -eu
[ $# -ge 3 ] || { sed -n '2,7p' "$0"; exit 1; }
UPDATER="$1"; OUT="$(realpath -m "$2")"; shift 2
[ "$(head -c 4 "$UPDATER" | od -An -tx1 | tr -d ' \n')" = 7f454c46 ] || { echo "$UPDATER is no program"; exit 1; }
W="$(mktemp -d -p "$(dirname "$OUT")")"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/META-INF/com/google/android"
cp "$UPDATER" "$W/META-INF/com/google/android/update-binary"
echo "#dummy" > "$W/META-INF/com/google/android/updater-script"
if [ "$1" = --undo ]; then WHAT=undo; : > "$W/undo"
else
    WHAT=update.delta
    for f in "$@"; do [ "$(head -c 8 "$f")" = SKYDELTA ] || { echo "$f is no update"; exit 1; }; done
    cat "$@" > "$W/update.delta"
fi
rm -f "$OUT"
# The updates are read in place, so they are not compressed; they would not get smaller either.
(cd "$W" && TZ=UTC touch -t 200901010000 $(find . -type f) && zip -q -X -r "$OUT" META-INF && zip -q -X -0 "$OUT" "$WHAT")
sha256sum "$OUT"
