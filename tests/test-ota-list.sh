#!/bin/bash
# Tests tools/ota_list.py with a throw-away EC key, and the app's Java signature/map code (Util) against
# a list that openssl signed. Needs: python3, openssl, javac, java, zip.
set -eu -o pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
TOOL="$HERE/../tools/ota_list.py"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
FAIL=0
ok()   { echo "PASS  $1"; }
bad()  { echo "FAIL  $1"; FAIL=$((FAIL+1)); }
expect_fail() { local n=$1; shift; if "$@" >/dev/null 2>&1; then bad "$n (should have failed)"; else ok "$n"; fi; }

openssl ecparam -name prime256v1 -genkey -noout -out "$T/key.pem" 2>/dev/null
openssl ec -in "$T/key.pem" -pubout -out "$T/pub.pem" 2>/dev/null
openssl ecparam -name prime256v1 -genkey -noout -out "$T/other.pem" 2>/dev/null
openssl ec -in "$T/other.pem" -pubout -out "$T/otherpub.pem" 2>/dev/null
export S20FE_OTA_KEY="$T/key.pem" S20FE_OTA_PUB="$T/pub.pem"

# a kernel zip with a kupdate.prop, and an apk-like file
mkdir "$T/z"; printf 'kupdate_format=1\nkernel_release=4.19.325-test\nos_patch_level=2026-09\nmodel_prefix=G780G\nrom_abi_min=1\nrom_abi_max=1\n' > "$T/z/kupdate.prop"
(cd "$T/z" && zip -q kernel.zip kupdate.prop); mv "$T/z/kernel.zip" "$T/kernel.zip"
head -c 33000 /dev/urandom > "$T/app.apk"; head -c 34000 /dev/urandom > "$T/app2.apk"
L="$T/list"; mkdir "$L"

python3 "$TOOL" add --dir "$L" --zip "$T/kernel.zip" --url https://example.org/k.zip --name "Kernel A" --channel test --roms 3.2.1-2026.12.13 >/dev/null && ok "add kernel"
[ "$(python3 -c "import json;print(json.load(open('$L/updates.json'))['serial'])")" = 1 ] && ok "serial 1" || bad "serial 1"
python3 "$TOOL" add --dir "$L" --zip "$T/kernel.zip" --url https://example.org/k2.zip --name "Kernel B" --roms 3.2.1-2026.12.13 >/dev/null && ok "add second kernel (seq 2)"
expect_fail "add refuses a kernel without --roms" python3 "$TOOL" add --dir "$L" --zip "$T/kernel.zip" --url https://example.org/k3.zip --name "Kernel C"
python3 "$TOOL" add-app --dir "$L" --apk "$T/app.apk" --url https://example.org/a.apk --version-code 9 --version-name 2.0.0 --notes "first" >/dev/null && ok "add-app"
python3 "$TOOL" verify --dir "$L" >/dev/null && ok "verify after add-app"
python3 - "$L" "$T/app.apk" <<'PY' && ok "app record has the real sha256 and size" || bad "app record"
import json, hashlib, sys, os
m = json.load(open(sys.argv[1] + '/updates.json')); a = m['app']
assert a['sha256'] == hashlib.sha256(open(sys.argv[2], 'rb').read()).hexdigest()
assert a['size'] == os.path.getsize(sys.argv[2]) and a['version_code'] == 9 and m['serial'] == 3
assert [k['seq'] for k in m['kernels']] == [1, 2] and m['kernels'][0]['kernel_release'] == '4.19.325-test'
PY
expect_fail "add-app refuses a version that is not newer" python3 "$TOOL" add-app --dir "$L" --apk "$T/app2.apk" --url https://example.org/a2.apk --version-code 9 --version-name 2.0.0
python3 "$TOOL" add-app --dir "$L" --apk "$T/app2.apk" --url https://example.org/a2.apk --version-code 10 --version-name 2.0.1 >/dev/null && ok "add-app newer version"
cp "$L/updates.json" "$T/before.json"; cp "$L/updates.json.sig" "$T/before.sig"
expect_fail "add-app refuses a plain http url" python3 "$TOOL" add-app --dir "$L" --apk "$T/app2.apk" --url http://example.org/a.apk --version-code 11 --version-name 2.0.2
cmp -s "$L/updates.json" "$T/before.json" && cmp -s "$L/updates.json.sig" "$T/before.sig" && ok "a refused change leaves the published list untouched" || bad "refused change modified the list"
python3 "$TOOL" withdraw --dir "$L" --seq 1 >/dev/null && ok "withdraw kernel"
python3 "$TOOL" withdraw-app --dir "$L" >/dev/null && ok "withdraw app"

# recoveries and the ROM release
head -c 4096 /dev/urandom > "$T/rec.img"
RECOVERY_SIZE=4096 SKIP_MAGIC=1 bash "$HERE/../tools/recovery_zip.sh" orangefox "OrangeFox R12.0_3" "G780G G781B" "$T/rec.img" "$T/fox.zip" >/dev/null
python3 "$TOOL" add-recovery --dir "$L" --zip "$T/fox.zip" --url https://example.org/fox.zip >/dev/null && ok "add-recovery"
python3 "$TOOL" add-recovery --dir "$L" --zip "$T/fox.zip" --url https://example.org/fox2.zip >/dev/null && ok "add-recovery again"
expect_fail "add-recovery refuses a kernel zip" python3 "$TOOL" add-recovery --dir "$L" --zip "$T/kernel.zip" --url https://example.org/k.zip
expect_fail "add-recovery refuses a plain http url" python3 "$TOOL" add-recovery --dir "$L" --zip "$T/fox.zip" --url http://example.org/fox.zip
python3 "$TOOL" set-rom --dir "$L" --version 3.2.1-2026.12.24 --url https://example.org/rom --models G780G,G781B >/dev/null && ok "set-rom"
expect_fail "set-rom refuses a version without a date" python3 "$TOOL" set-rom --dir "$L" --version 3.2.1 --url https://example.org/rom --models G780G
expect_fail "set-rom refuses an unknown model" python3 "$TOOL" set-rom --dir "$L" --version 3.2.1-2026.12.24 --url https://example.org/rom --models G780F
python3 - "$L" "$T/fox.zip" <<'PY' && ok "recovery and ROM records" || bad "recovery and ROM records"
import json, hashlib, sys
m = json.load(open(sys.argv[1] + '/updates.json')); r, = m['recoveries']
assert r['id'] == 'orangefox' and r['models'] == ['G780G', 'G781B'] and r['url'].endswith('fox2.zip')
assert r['sha256'] == hashlib.sha256(open(sys.argv[2], 'rb').read()).hexdigest()
assert m['rom']['version'] == '3.2.1-2026.12.24' and m['format'] == 1 and len(m['kernels']) == 2
PY
python3 "$TOOL" withdraw-recovery --dir "$L" --id orangefox >/dev/null && python3 "$TOOL" withdraw-rom --dir "$L" >/dev/null && ok "withdraw recovery and ROM"
expect_fail "withdraw-recovery refuses an unknown id" python3 "$TOOL" withdraw-recovery --dir "$L" --id twrp

# tampering and the wrong key are caught
cp "$L/updates.json" "$T/orig.json"
sed -i 's/"Kernel B"/"Kernel X"/' "$L/updates.json"
expect_fail "a changed list fails verification" python3 "$TOOL" verify --dir "$L"
cp "$T/orig.json" "$L/updates.json"
python3 "$TOOL" verify --dir "$L" >/dev/null && ok "restored list verifies"
expect_fail "the wrong public key fails verification" python3 "$TOOL" verify --dir "$L" --pub "$T/otherpub.pem"
expect_fail "signing without a key fails" env -u S20FE_OTA_KEY python3 "$TOOL" withdraw --dir "$L" --seq 2

# the app's Java code accepts what the tool signed, and refuses tampering
mkdir "$T/cls"
javac --release 11 -nowarn -d "$T/cls" "$HERE/../app/src/io/github/yatogamiraito/s20feupdates/Util.java" \
    "$HERE/../app/src/io/github/yatogamiraito/s20feupdates/Net.java" "$HERE/UtilTest.java" "$HERE/NetTest.java"
PUB="$(openssl pkey -pubin -in "$T/pub.pem" -outform DER | base64 -w 0)"
java -cp "$T/cls" io.github.yatogamiraito.s20feupdates.UtilTest "$PUB" "$L/updates.json" "$L/updates.json.sig" | sed 's/^/      /' || FAIL=$((FAIL+1))

java -cp "$T/cls" io.github.yatogamiraito.s20feupdates.NetTest | sed 's/^/      /' || FAIL=$((FAIL+1))

echo "== $([ $FAIL = 0 ] && echo 'all passed' || echo "$FAIL failed")"
[ $FAIL = 0 ]
