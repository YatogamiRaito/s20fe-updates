#!/bin/bash
# Builds S20FEUpdates.apk without the Android SDK platform: compile-only stubs (stubs/) + javac + d8 + aapt2.
#   BUILD_TOOLS   Android build-tools directory (aapt2, d8, zipalign, apksigner)
#   FRAMEWORK_RES framework-res.apk of the target ROM (resource ids for aapt2)
#   SIGN_KEY      signing key without extension (.pk8 + .x509.pem). Not the platform key: a platform-signed
#                 app runs as platform_app, which SELinux does not let find the recovery service.
#   OTA_PUBKEY    PEM public key that signs updates.json
#   CLANG         clang for the native block-map helper (default: the kernel toolchain)
#   VERSION_CODE / VERSION_NAME
set -euo pipefail
M="$(cd "$(dirname "$0")" && pwd)"
: "${BUILD_TOOLS:?}" "${FRAMEWORK_RES:?}" "${SIGN_KEY:?}" "${OTA_PUBKEY:?}"
CLANG="${CLANG:-$HOME/rom/toolchains/clang-r547379/bin/clang}"
VERSION_CODE="${VERSION_CODE:-1}"; VERSION_NAME="${VERSION_NAME:-1}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/stubs" "$W/gen/io/github/yatogamiraito/s20feupdates" "$W/classes" "$W/dex" "$W/lib/lib/arm64-v8a"
PUB="$(openssl pkey -pubin -in "$OTA_PUBKEY" -outform DER | base64 -w 0)"
printf 'package io.github.yatogamiraito.s20feupdates;\nfinal class Config { static final String OTA_PUBKEY = "%s"; }\n' "$PUB" \
    > "$W/gen/io/github/yatogamiraito/s20feupdates/Config.java"
javac --release 11 -nowarn -d "$W/stubs" $(find "$M/stubs" -name '*.java')
javac --release 11 -Xlint:-options -cp "$W/stubs" -d "$W/classes" \
    $(find "$M/src" "$W/gen" -name '*.java')
"$BUILD_TOOLS/d8" --release --min-api 33 --lib "$W/stubs" --output "$W/dex" $(find "$W/classes" -name '*.class')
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
"$BUILD_TOOLS/aapt2" link -o "$W/base.apk" -I "$FRAMEWORK_RES" --manifest "$M/AndroidManifest.xml" \
    --min-sdk-version 33 --target-sdk-version 34 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"
(cd "$W/dex" && zip -q -X "$W/base.apk" classes.dex)
(cd "$W/lib" && zip -q -X -0 "$W/base.apk" lib/arm64-v8a/libkupdate_map.so)
"$BUILD_TOOLS/zipalign" -f -P 16 4 "$W/base.apk" "$W/aligned.apk"
"$BUILD_TOOLS/zipalign" -c -P 16 4 "$W/aligned.apk"
"$BUILD_TOOLS/apksigner" sign --key "$SIGN_KEY.pk8" --cert "$SIGN_KEY.x509.pem" \
    --out "$M/S20FEUpdates.apk" "$W/aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$M/S20FEUpdates.apk"
sha256sum "$M/S20FEUpdates.apk"
