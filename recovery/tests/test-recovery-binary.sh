#!/bin/bash
# Host tests for recovery/recovery-binary (change the recovery) and recovery/restore-binary (return to the previous
# kernel): fake partitions, cache, battery and getprop, so no phone is needed.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
RB="$HERE/../recovery-binary"; KB="$HERE/../restore-binary"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
sha() { sha256sum "$1" | cut -d ' ' -f 1; }
PASS=0; FAIL=0
report() { if [ -z "$2" ]; then PASS=$((PASS+1)); echo "PASS  $1: $(grep -m1 -E 'ERROR|installed|restored' "$3")"; else FAIL=$((FAIL+1)); echo "FAIL  $1:$2"; sed 's/^/        /' "$3"; fi; }

SIZE=1048576
img() { { printf 'ANDROID!%s' "$2"; head -c "$((SIZE - 8 - ${#2}))" /dev/zero; } > "$1"; }
img "$T/sky.img" skyward; img "$T/fox.img" orangefox
{ printf 'NOTABOOT'; head -c "$((SIZE - 8))" /dev/zero; } > "$T/nomagic.img"
head -c 4096 "$T/fox.img" > "$T/short.img"

# the zip is made by the same tool that makes the real one
mk() { RECOVERY_SIZE="$(wc -c < "$2" | tr -d ' ')" SKIP_MAGIC=1 bash "$HERE/../../tools/recovery_zip.sh" orangefox "OrangeFox R12.0_3" "$3" "$2" "$1" >/dev/null || echo "cannot make $1"; }
mk "$T/fox.zip" "$T/fox.img" "G780G G781B"
mk "$T/nomagic.zip" "$T/nomagic.img" "G780G G781B"
mk "$T/short.zip" "$T/short.img" "G780G G781B"
mkdir "$T/bz"; (cd "$T/bz" && unzip -q "$T/fox.zip" && printf Z | dd of=recovery.img bs=1 seek=100 conv=notrunc 2>/dev/null && zip -q -X -r "$T/bad.zip" .)

# rec NAME IMG BL CAP STATUS ZIP EXPECT(none|good|stale|badrel) RC RESULT(same|new) [env...]
rec() {
    local name=$1 cur=$2 bl=$3 cap=$4 st=$5 zip=$6 exp=$7 erc=$8 eres=$9; shift 9
    local C="$T/c-$name" why=""; mkdir -p "$C/cache/recovery" "$C/batt"
    cp "$cur" "$C/recovery"; printf '#!/bin/sh\necho %s\n' "$bl" > "$C/getprop"; chmod +x "$C/getprop"
    echo "$cap" > "$C/batt/capacity"; echo "$st" > "$C/batt/status"
    local E="$C/cache/recovery/last_kupdate-expect" zs; zs=$(sha "$zip"); [ "$exp" = stale ] && zs=$(sha "$T/bad.zip")
    local rel="OrangeFox R12.0_3"; [ "$exp" = badrel ] && rel="Skyward 1"
    [ "$exp" = none ] || printf 'id=abc123\nsha256=%s\nsize=%s\nkernel_release=%s\n' "$zs" "$(wc -c < "$zip" | tr -d ' ')" "$rel" > "$E"
    # as TWRP and OrangeFox start it for the app: the block map's name instead of the package's
    [ -n "${MAPPED:-}" ] && { cp "$zip" "$C/cache/recovery/kupdate.zip"; zip="@$C/cache/recovery/block.map"; }
    env KUPD_RECOVERY="$C/recovery" KUPD_CACHE="$C/cache" KUPD_TMP="$C/tmp" KUPD_GETPROP="$C/getprop" KUPD_BATTERY="$C/batt" "$@" \
        sh "$RB" 3 0 "$zip" > "$C/out" 2>&1
    local rc=$?
    [ $rc = "$erc" ] || why=" rc=$rc (want $erc)"
    if [ "$eres" = same ]; then
        cmp -s "$C/recovery" "$cur" || why="$why recovery changed"
    else
        cmp -s "$C/recovery" "$T/fox.img" || why="$why recovery is not the new one"
        grep -q '^id=orangefox' "$C/cache/recovery/last_kupdate-recovery" || why="$why not remembered"
    fi
    if [ "$eres" = new ] && [ "$cur" != "$T/fox.img" ]; then cmp -s "$C/cache/kupdate/recovery.bak" "$cur" || why="$why no backup"; fi
    [ -e "$E" ] && why="$why expectation not consumed"
    [ -d "$C/tmp" ] && why="$why tmp not cleaned"
    [ -e "$C/cache/kupdate/recovery.bak.new" ] && why="$why half a backup left"
    [ -s "$C/cache/recovery/last_kupdate-result.txt" ] || why="$why no result file"
    report "$name" "$why" "$C/out"
}
G=G780GXXSHEYJ1; S="$T/sky.img"
rec r01-app-switches          $S $G 80 Discharging "$T/fox.zip" good   0 new
rec r02-manual                $S G781BXXU9HXA1 80 Discharging "$T/fox.zip" none 0 new
rec r03-already-installed     "$T/fox.img" $G 80 Discharging "$T/fox.zip" good 0 new
rec r04-stale-package         $S $G 80 Discharging "$T/fox.zip" stale  1 same
rec r05-other-recovery        $S $G 80 Discharging "$T/fox.zip" badrel 1 same
rec r06-model-not-listed      $S G7810ZCU3GVK7 80 Discharging "$T/fox.zip" good 1 same
rec r07-other-phone           $S G780FXXSHEYJ1 80 Discharging "$T/fox.zip" good 1 same
rec r08-low-battery           $S $G 12 Discharging "$T/fox.zip" good   1 same
rec r09-low-but-charging      $S $G 12 Charging    "$T/fox.zip" good   0 new
rec r10-damaged-zip           $S $G 80 Discharging "$T/bad.zip" none   1 same
rec r11-not-a-boot-image      $S $G 80 Discharging "$T/nomagic.zip" none 1 same
rec r12-wrong-size            $S $G 80 Discharging "$T/short.zip" none 1 same
rec r13-write-did-not-stick   $S $G 80 Discharging "$T/fox.zip" good   1 same KUPD_TEST_CORRUPT_WRITE=1
MAPPED=1
rec r15-by-the-block-map      $S $G 80 Discharging "$T/fox.zip" good   0 new
rec r16-stale-by-the-map      $S $G 80 Discharging "$T/fox.zip" stale  1 same
MAPPED=""

# the tool refuses an image that cannot be the r8q's recovery
if bash "$HERE/../../tools/recovery_zip.sh" orangefox X "G780G" "$T/fox.img" "$T/x.zip" >/dev/null 2>&1; then report r14-tool-checks-size " a 1 MiB image was accepted" /dev/null; else PASS=$((PASS+1)); echo "PASS  r14-tool-checks-size"; fi

# kernel: NEW is installed over OLD; return to OLD
img "$T/old.boot" old; img "$T/new.boot" new; img "$T/rom.boot" another-rom
(cd "$T" && mkdir z && cp "$KB" z/update-binary && cd z && zip -q -X "$T/restore.zip" update-binary)
# ker NAME INSTALLED BACKUP CAP PREP RC RESULT(same|old) [env...]
ker() {
    local name=$1 cur=$2 bak=$3 cap=$4 prep=$5 erc=$6 eres=$7; shift 7
    local C="$T/k-$name" why=""; mkdir -p "$C/cache/recovery" "$C/cache/kupdate" "$C/batt"
    cp "$cur" "$C/boot"; printf '#!/bin/sh\necho %s\n' "$G" > "$C/getprop"; chmod +x "$C/getprop"
    echo "$cap" > "$C/batt/capacity"; echo Discharging > "$C/batt/status"
    local K="$C/cache/kupdate"
    cp "$bak" "$K/boot.bak"; sha "$bak" > "$K/boot.bak.sha256"
    printf 'kernel_release=x\nmode=swap\nnew_sha256=%s\nold_sha256=%s\n' "$(sha "$T/new.boot")" "$(sha "$T/old.boot")" > "$K/pending"
    printf 'id=abc123\nsha256=%s\nsize=1\nkernel_release=restore\n' "$(sha "$T/restore.zip")" > "$C/cache/recovery/last_kupdate-expect"
    local zip="$T/restore.zip"
    [ -n "${MAPPED:-}" ] && { cp "$zip" "$C/cache/recovery/kupdate.zip"; zip="@$C/cache/recovery/block.map"; }
    eval "$prep"
    env KUPD_BOOT="$C/boot" KUPD_CACHE="$C/cache" KUPD_GETPROP="$C/getprop" KUPD_BATTERY="$C/batt" "$@" sh "$KB" 3 0 "$zip" > "$C/out" 2>&1
    local rc=$?
    [ $rc = "$erc" ] || why=" rc=$rc (want $erc)"
    if [ "$eres" = same ]; then cmp -s "$C/boot" "$cur" || why="$why boot changed"
    else
        cmp -s "$C/boot" "$T/old.boot" || why="$why boot is not the previous one"
        cmp -s "$K/boot.bak" "$T/new.boot" || why="$why the current one was not kept"
        # and forward again
        env KUPD_BOOT="$C/boot" KUPD_CACHE="$C/cache" KUPD_GETPROP="$C/getprop" KUPD_BATTERY="$C/batt" sh "$KB" 3 0 "$T/restore.zip" > "$C/out2" 2>&1
        cmp -s "$C/boot" "$T/new.boot" || why="$why cannot be undone"
    fi
    [ -e "$K/boot.bak.new" ] && why="$why a copy is left"
    report "$name" "$why" "$C/out"
}
O="$T/old.boot"; N="$T/new.boot"
ker k01-returns               $N $O 80 : 0 old
ker k02-rom-installed-since   "$T/rom.boot" $O 80 : 1 same
ker k03-damaged-backup        $N $O 80 'printf Z | dd of=$K/boot.bak bs=1 seek=50 conv=notrunc 2>/dev/null' 1 same
ker k04-no-backup             $N $O 80 'rm $K/boot.bak' 1 same
ker k05-no-record             $N $O 80 'rm $K/pending' 1 same
ker k06-backup-of-another-rom $N "$T/rom.boot" 80 : 1 same
ker k07-low-battery           $N $O 10 : 1 same
ker k08-write-did-not-stick   $N $O 80 : 1 same KUPD_TEST_CORRUPT_WRITE=1
ker k09-wrong-package         $N $O 80 'sed -i "s/^sha256=./sha256=x/" $C/cache/recovery/last_kupdate-expect' 1 same
MAPPED=1
ker k10-by-the-block-map      $N $O 80 : 0 old
ker k11-map-of-nothing        $N $O 80 'rm $C/cache/recovery/kupdate.zip' 1 same
MAPPED=""
echo "== result: $PASS passed, $FAIL failed"
[ $FAIL = 0 ]
