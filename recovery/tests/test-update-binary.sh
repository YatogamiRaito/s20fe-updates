#!/bin/bash
# Host tests for recovery/update-binary: a fake boot partition, cache, system partition, battery and getprop,
# and a fake magiskboot (fake-magiskboot), so no phone and no real boot image are needed.
# Usage: bash recovery/tests/test-update-binary.sh [path/to/update-binary]
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
UB="${1:-$HERE/../update-binary}"
MB="$HERE/fake-magiskboot"; chmod +x "$MB" 2>/dev/null
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
sha() { sha256sum "$1" | cut -d ' ' -f 1; }

# mkimg OUT SPL KERNELTEXT RAMDISKTEXT : a fake boot image of exactly 1 MiB (the "partition" size)
mkimg() {
    local d; d=$(mktemp -d -p "$T")
    printf '%s' "$2" > "$d/spl"; printf '%s' "$3" > "$d/kernel"; printf 'dtb' > "$d/dtb"; printf '%s' "$4" > "$d/ramdisk.cpio"
    (cd "$d" && tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -cf "$1" spl kernel dtb ramdisk.cpio) && truncate -s 1048576 "$1"
}
# mkzip OUT NAME KERNEL_RELEASE KERNELTEXT : an update zip for the ramdisk RD-A and patch level 2026-09
mkzip() {
    local z; z=$(mktemp -d -p "$T")
    mkdir -p "$z/tools"
    mkimg "$z/boot.img" 2026-09 "$3text-$4" RD-A
    printf '%s' "$4" > "$z/kernel"; printf 'dtb' > "$z/dtb"; printf '#!/bin/sh\n' > "$z/tools/magiskboot"
    cat > "$z/kupdate.prop" <<EOF
kupdate_format=1
kernel_name=$2
kernel_release=$3
os_patch_level=2026-09
model_prefix=G780G
rom_abi_min=1
rom_abi_max=1
ramdisk_sha256=$(printf 'RD-A' | sha256sum | cut -d ' ' -f 1)
EOF
    (cd "$z" && sha256sum kupdate.prop boot.img kernel dtb tools/magiskboot > SHA256SUMS && zip -q -X -r "$1" kupdate.prop SHA256SUMS boot.img kernel dtb tools)
}

mkimg "$T/installed.img" 2026-09 KERNEL-OLD RD-A
mkimg "$T/spl.img" 2026-10 KERNEL-OLD RD-A
mkimg "$T/otherrd.img" 2026-09 KERNEL-OLD RD-OTHER
mkzip "$T/new.zip" new REL-NEW KERNEL-NEW       # the package the user wants
mkzip "$T/old.zip" old REL-OLD KERNEL-STALE      # an older package whose blocks a stale block map still points to
mkimg "$T/expect-new.img" 2026-09 "REL-NEWtext-KERNEL-NEW" RD-A

PASS=0; FAIL=0
# run NAME IMG BL ABI CAP STATUS ZIP EXPECT(none|good|stale|badsize|badrel|incomplete) EXPECT_RC EXPECT_RESULT(same|new) [extra env...]
run() {
    local name=$1 img=$2 bl=$3 abi=$4 cap=$5 st=$6 zip=$7 exp=$8 erc=$9 eres=${10}; shift 10
    local C="$T/c-$name"; mkdir -p "$C/sys/system" "$C/cache/recovery" "$C/batt"
    cp "$img" "$C/boot"; local before; before=$(sha "$C/boot")
    printf '#!/bin/sh\necho %s\n' "$bl" > "$C/getprop"; chmod +x "$C/getprop"
    { echo "ro.unica.version=test-rom"; [ "$abi" != "-" ] && echo "ro.s20fe.rom_abi=$abi"; } > "$C/sys/system/build.prop"
    echo "$cap" > "$C/batt/capacity"; echo "$st" > "$C/batt/status"
    local zs zsz; zs=$(sha "$zip"); zsz=$(wc -c < "$zip" | tr -d ' ')
    local E="$C/cache/recovery/last_kupdate-expect"
    case "$exp" in
        none) ;;
        good) printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=REL-NEW\n' "$zs" "$zsz" > "$E" ;;
        # the incident: the app announces the zip it downloaded (new.zip) but the recovery reads another one
        stale) printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=REL-NEW\n' "$(sha "$T/new.zip")" "$(wc -c < "$T/new.zip" | tr -d ' ')" > "$E" ;;
        badsize) printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=REL-NEW\n' "$zs" "$((zsz + 1))" > "$E" ;;
        badrel) printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=REL-SOMETHING\n' "$zs" "$zsz" > "$E" ;;
        incomplete) printf 'id=abc123\n' > "$E" ;;
        upper) printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=REL-NEW\n' "$(echo "$zs" | tr a-f A-F)" "$zsz" > "$E" ;;
    esac
    # as TWRP and OrangeFox start it for the app: the block map's name instead of the package's
    [ -n "${MAPPED:-}" ] && { cp "$zip" "$C/cache/recovery/kupdate.zip"; zip="@$C/cache/recovery/block.map"; }
    env KUPD_BOOT="$C/boot" KUPD_SYSTEM_DIR="$C/sys" KUPD_CACHE="$C/cache" KUPD_TMP="$C/tmp" \
        KUPD_GETPROP="$C/getprop" KUPD_BATTERY="$C/batt" KUPD_MB="$MB" "$@" \
        sh "$UB" 3 0 "$zip" > "$C/out.txt" 2>&1
    local rc=$? after; after=$(sha "$C/boot")
    local ok=1 why=""
    [ "$rc" = "$erc" ] || { ok=0; why="rc=$rc (want $erc)"; }
    case "$eres" in
        same) [ "$after" = "$before" ] || { ok=0; why="$why boot changed"; } ;;
        new)  [ "$after" = "$(sha "$T/expect-new.img")" ] || { ok=0; why="$why boot is not the new kernel"; } ;;
    esac
    [ "$eres" = same ] && [ "$erc" = 1 ] && [ "$name" != 12-write-did-not-stick ] && { grep -q 'Nothing was written' "$C/out.txt" || { ok=0; why="$why no 'Nothing was written'"; }; }
    [ "$exp" != none ] && [ -e "$E" ] && { ok=0; why="$why expectation file not consumed"; }
    [ -d "$C/tmp" ] && { ok=0; why="$why tmp not cleaned"; }
    [ "$name" = 13-cache-not-writable ] || [ -s "$C/cache/recovery/last_kupdate-result.txt" ] || { ok=0; why="$why no result file"; }
    if [ "$exp" != none ] && [ "$exp" != incomplete ]; then grep -q '^install_id=abc123' "$C/cache/recovery/last_kupdate-result.txt" || { ok=0; why="$why result lacks install_id"; }; fi
    if [ $ok = 1 ]; then PASS=$((PASS+1)); echo "PASS  $name: $(grep -m1 -E 'ERROR|installed|matches|manual' "$C/out.txt")"
    else FAIL=$((FAIL+1)); echo "FAIL  $name: $why"; sed 's/^/        /' "$C/out.txt"; fi
}

G=G780GXXSHEYJ1
run 01-expect-matches        "$T/installed.img" $G - 80 Discharging "$T/new.zip" good       0 new
run 02-manual-no-expect      "$T/installed.img" $G - 80 Discharging "$T/new.zip" none       0 new
run 03-stale-package         "$T/installed.img" $G - 80 Discharging "$T/old.zip" stale      1 same
run 04-size-mismatch         "$T/installed.img" $G - 80 Discharging "$T/new.zip" badsize    1 same
run 05-kernel-release-wrong  "$T/installed.img" $G - 80 Discharging "$T/new.zip" badrel     1 same
run 06-expect-incomplete     "$T/installed.img" $G - 80 Discharging "$T/new.zip" incomplete 1 same
run 07-expect-uppercase-sha  "$T/installed.img" $G - 80 Discharging "$T/new.zip" upper      0 new
run 08-wrong-model           "$T/installed.img" G781BXXU8HXX1 - 80 Discharging "$T/new.zip" good 1 same
run 09-low-battery           "$T/installed.img" $G - 15 Discharging "$T/new.zip" good       1 same
run 10-low-battery-charging  "$T/installed.img" $G - 15 Charging    "$T/new.zip" good       0 new
run 11-patch-level-differs   "$T/spl.img"       $G - 80 Discharging "$T/new.zip" good       1 same
run 12-write-did-not-stick   "$T/installed.img" $G - 80 Discharging "$T/new.zip" good       1 same KUPD_TEST_CORRUPT_WRITE=1
run 13-cache-not-writable    "$T/installed.img" $G - 80 Discharging "$T/new.zip" none       1 same KUPD_CACHE=/proc/kupd-none
run 14-other-ramdisk-no-abi  "$T/otherrd.img"   $G - 80 Discharging "$T/new.zip" good       1 same
run 15-other-ramdisk-abi-ok  "$T/otherrd.img"   $G 1 80 Discharging "$T/new.zip" good       0 same-swap

# a damaged zip: flip one byte of the kernel inside a copy
BAD="$T/bad.zip"; rm -rf "$T/bz"; mkdir "$T/bz"; (cd "$T/bz" && unzip -q "$T/new.zip" && printf 'Z' | dd of=kernel bs=1 seek=2 conv=notrunc 2>/dev/null && zip -q -X -r "$BAD" .)
run 16-damaged-zip           "$T/installed.img" $G - 80 Discharging "$BAD" none 1 same
MAPPED=1
run 17-by-the-block-map      "$T/installed.img" $G - 80 Discharging "$T/new.zip" good       0 new
run 18-stale-by-the-map      "$T/installed.img" $G - 80 Discharging "$T/old.zip" stale      1 same
MAPPED=""

echo "== result: $PASS passed, $FAIL failed"
[ $FAIL = 0 ]
