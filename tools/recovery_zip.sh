#!/bin/bash
# Makes the zip with which the Raito Kernel app changes the recovery (recovery/recovery-binary runs in it).
#   recovery_zip.sh <id> <release> <models> <recovery.img> <out.zip>
#   recovery_zip.sh orangefox "OrangeFox R12.0_3" "G780G G781B" OrangeFox-R12.0_3-recovery.img orangefox.zip
# Name only models the image was started on. RECOVERY_SIZE is the size of the r8q's recovery partition.
set -eu
[ $# = 5 ] || { sed -n '2,5p' "$0"; exit 1; }
ID="$1"; REL="$2"; MODELS="$3"; IMG="$4"; OUT="$(realpath -m "$5")"
HERE="$(cd "$(dirname "$0")" && pwd)"
[ "$(wc -c < "$IMG" | tr -d ' ')" = "${RECOVERY_SIZE:-82694144}" ] || { echo "$IMG does not have the size of the recovery partition"; exit 1; }
[ -n "${SKIP_MAGIC:-}" ] || [ "$(head -c 8 "$IMG")" = 'ANDROID!' ] || { echo "$IMG is not a boot image"; exit 1; }
case "$ID" in ''|*[!a-z0-9]*) echo "the id is lower-case letters and digits"; exit 1 ;; esac
for m in $MODELS; do case "$m" in G780G|G781B|G7810|G781N) ;; *) echo "unknown model: $m"; exit 1 ;; esac; done
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/META-INF/com/google/android"
tr -d '\r' < "$HERE/../recovery/recovery-binary" > "$W/META-INF/com/google/android/update-binary"
echo "#dummy" > "$W/META-INF/com/google/android/updater-script"
cp "$IMG" "$W/recovery.img"
printf 'recovery_format=1\nid=%s\nrelease=%s\nmodels=%s\nimage_sha256=%s\n' "$ID" "$REL" "$MODELS" "$(sha256sum "$IMG" | cut -d ' ' -f 1)" > "$W/recovery.prop"
rm -f "$OUT"
(cd "$W" && sha256sum recovery.prop recovery.img > SHA256SUMS && TZ=UTC touch -t 200901010000 $(find . -type f) \
    && zip -q -X -r "$OUT" META-INF recovery.prop SHA256SUMS recovery.img)
cat "$W/recovery.prop"; sha256sum "$OUT"
