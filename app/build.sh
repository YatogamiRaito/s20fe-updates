#!/bin/bash
# Builds S20FEUpdates.apk with javac + d8 + aapt2 against the Android SDK platform's android.jar (API 37 = Android 17).
#   ANDROID_JAR   platforms/android-37.0/android.jar from the Android SDK (Google's platform-37.0_r02.zip)
#   BUILD_TOOLS   Android build-tools directory (aapt2, d8, zipalign, apksigner)
#   FRAMEWORK_RES framework-res.apk of the target ROM (resource ids for aapt2)
#   FRAMEWORK_DIR the ROM's system/framework (default: next to FRAMEWORK_RES); every android.* class, method and
#                 field the app uses is also checked against the ROM's own jars (tools/stub_check.py). Besides
#                 framework.jar it needs framework-connectivity.jar, from javalib/ in the ROM's tethering APEX
#   SIGN_KEY      signing key without extension (.pk8 + .x509.pem). Not the platform key: a platform-signed
#                 app runs as platform_app, which SELinux does not let find the recovery service.
#   OTA_PUBKEY    PEM public key (P-256) that signs updates.json and, with the next one, releases.json
#   OTA_PUBKEY_ML_DSA  PEM public key (ML-DSA-87; needs openssl 3.5)
#   CLANG         clang for the native block-map helper (default: clang from PATH; needs an aarch64 target and lld)
#   OTA_DEFAULT_URL  where the list is read from when the ROM does not set ro.s20fe.ota_url
#   RELEASES_URLS where releases.json is, with .p256 and .mldsa beside it, separated by spaces: the newest one counts.
#                 The ROM may set others in ro.s20fe.releases_url
#   UPDATER       Skyward's `updater` (crate skyward-updater) for arm64, linked statically: what installs the ROM's small
#                 updates in OrangeFox, TWRP and other recoveries. Built for a device whose configuration has the two keys
#                 above, which is checked here
#   OUT           output apk (default: ./dist/S20FEUpdates.apk)
#   VERSION_CODE / VERSION_NAME   must grow with every release (the self-update compares version codes)
set -euo pipefail
M="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$(dirname "${OUT:-$M/../dist/x}")"
: "${BUILD_TOOLS:?}" "${FRAMEWORK_RES:?}" "${SIGN_KEY:?}" "${OTA_PUBKEY:?}" "${OTA_PUBKEY_ML_DSA:?}" "${ANDROID_JAR:?}" "${UPDATER:?}"
CLANG="${CLANG:-clang}"
OTA_DEFAULT_URL="${OTA_DEFAULT_URL:-https://raw.githubusercontent.com/YatogamiRaito/s20fe-kernel/ota/updates.json}"
RELEASES_URLS="${RELEASES_URLS:-https://raw.githubusercontent.com/YatogamiRaito/s20fe-kernel/ota/releases.json https://dl.yatogami.com/releases.json}"
OUT="${OUT:-$M/../dist/S20FEUpdates.apk}"
VERSION_CODE="${VERSION_CODE:-24}"; VERSION_NAME="${VERSION_NAME:-2.6.0}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/gen/io/github/yatogamiraito/s20feupdates" "$W/classes" "$W/dex" "$W/lib/lib/arm64-v8a"
PUB="$(openssl pkey -pubin -in "$OTA_PUBKEY" -outform DER | base64 -w 0)"
PUB_ML_DSA="$(openssl pkey -pubin -in "$OTA_PUBKEY_ML_DSA" -outform DER | base64 -w 0)"
printf 'package io.github.yatogamiraito.s20feupdates;\nfinal class Config { static final String OTA_PUBKEY = "%s"; static final String DEFAULT_URL = "%s"; static final String OTA_PUBKEY_ML_DSA = "%s"; static final String RELEASES_URLS = "%s"; }\n' "$PUB" "$OTA_DEFAULT_URL" "$PUB_ML_DSA" "$RELEASES_URLS" \
    > "$W/gen/io/github/yatogamiraito/s20feupdates/Config.java"
# resources first: aapt2 also writes R.java, which the sources need
# the script that returns to the previous kernel: the app packs it into a zip for the recovery
cp -r "$M/assets" "$W/assets"; tr -d '\r' < "$M/../recovery/restore-binary" > "$W/assets/restore-binary"
[ "$(od -An -tx1 -N 20 "$UPDATER" | tr -d ' \n' | cut -c 1-12,33-40)" = 7f454c4602010200b700 ] || { echo "$UPDATER is no arm64 program" >&2; exit 1; }
if "$(dirname "$(command -v "$CLANG")")/llvm-readelf" -l "$UPDATER" | grep -q INTERP; then echo "$UPDATER is not linked statically" >&2; exit 1; fi
for key in "$PUB" "$PUB_ML_DSA"; do grep -qF -- "$key" "$UPDATER" || { echo "$UPDATER does not take updates signed with these keys" >&2; exit 1; }; done
if grep -qaP '/(home|Users)/(?!runner/)' "$UPDATER"; then echo "$UPDATER names a folder of whoever built it; build it with --remap-path-prefix" >&2; exit 1; fi
cp "$UPDATER" "$W/assets/updater"
"$BUILD_TOOLS/aapt2" compile --dir "$M/res" -o "$W/res.zip"
"$BUILD_TOOLS/aapt2" link -o "$W/base.apk" -I "$FRAMEWORK_RES" -A "$W/assets" --manifest "$M/AndroidManifest.xml" \
    --java "$W/gen" --min-sdk-version 33 --target-sdk-version 37 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$W/res.zip"
javac --release 17 -Xlint:deprecation -Werror -cp "$ANDROID_JAR" -d "$W/classes" \
    $(find "$M/src" "$W/gen" -name '*.java')
"$BUILD_TOOLS/d8" --release --min-api 33 --lib "$ANDROID_JAR" --output "$W/dex" $(find "$W/classes" -name '*.class')
# Native block-map helper: freestanding (raw system calls, no libc, no NDK). Stored uncompressed and
# page aligned so it loads from the APK both in /system/priv-app and as a /data update
# (extractNativeLibs="false").
SO="$W/lib/lib/arm64-v8a/libkupdate_map.so"
"$CLANG" --target=aarch64-linux-android33 -O2 -fPIC -shared -nostdlib -ffreestanding -fno-builtin \
    -fno-stack-protector -fvisibility=hidden -Wall -Werror -Wl,--no-undefined -Wl,-soname,libkupdate_map.so \
    -Wl,-z,max-page-size=16384 -o "$SO" "$M/native/kupdate_map.c"
"$(dirname "$CLANG")/llvm-strip" "$SO"
if "$(dirname "$CLANG")/llvm-readelf" -d "$SO" | grep -q NEEDED; then echo "libkupdate_map.so has DT_NEEDED" >&2; exit 1; fi
"$(dirname "$CLANG")/llvm-readelf" --dyn-syms "$SO" | grep -q ' Java_io_github_yatogamiraito_s20feupdates_MainActivity_makeBlockMap$' \
    || { echo "libkupdate_map.so does not export makeBlockMap" >&2; exit 1; }
(cd "$W/dex" && zip -q -X "$W/base.apk" classes.dex)
(cd "$W/lib" && zip -q -X -0 "$W/base.apk" lib/arm64-v8a/libkupdate_map.so)
"$BUILD_TOOLS/zipalign" -f -P 16 4 "$W/base.apk" "$W/aligned.apk"
"$BUILD_TOOLS/zipalign" -c -P 16 4 "$W/aligned.apk"
# The SDK describes stock Android; refuse to sign an APK that uses anything this ROM's framework does not have.
# (2.1.2-2.1.5 were built against hand-written stubs and one was in the wrong package: they could not update themselves.)
FRAMEWORK_DIR="${FRAMEWORK_DIR:-$(dirname "$FRAMEWORK_RES")}"
[ -f "$FRAMEWORK_DIR/framework.jar" ] || { echo "FRAMEWORK_DIR has no framework.jar: $FRAMEWORK_DIR" >&2; exit 1; }
python3 -I "$M/../tools/stub_check.py" "$W/aligned.apk" "$FRAMEWORK_DIR"
"$BUILD_TOOLS/apksigner" sign --key "$SIGN_KEY.pk8" --cert "$SIGN_KEY.x509.pem" \
    --out "$OUT" "$W/aligned.apk"
"$BUILD_TOOLS/apksigner" verify --print-certs "$OUT" | head -3
sha256sum "$OUT"; ls -l "$OUT" | awk '{print $5, "bytes"}'
