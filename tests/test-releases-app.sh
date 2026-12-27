#!/bin/bash
# What the app does with releases.json, held against openssl's keys and signatures and a list tools/releases.py made:
# MlDsa, Releases and Fetch. Needs openssl 3.5, python3, a JDK.
set -eu -o pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../app/src/io/github/yatogamiraito/s20feupdates"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir "$T/c" "$T/sig" "$T/app"
javac -encoding UTF-8 -d "$T/c" "$SRC"/{Json,Plan,Util,Net,MlDsa,Releases,Fetch}.java "$HERE"/{MlDsaTest,ReleasesTest}.java

for k in 0 1; do
    openssl genpkey -algorithm ML-DSA-87 -out "$T/sig/$k.pem"
    openssl pkey -in "$T/sig/$k.pem" -pubout -outform DER -out "$T/sig/$k.der"
done
for i in $(seq 0 23); do
    head -c $((i * i * 37 + 1)) /dev/urandom > "$T/sig/$i.msg"
    openssl pkeyutl -sign -rawin -inkey "$T/sig/$((i % 2)).pem" -in "$T/sig/$i.msg" -out "$T/sig/$i.sig"
done
java -cp "$T/c" io.github.yatogamiraito.s20feupdates.MlDsaTest "$T/sig"

for k in "" 2; do
    openssl ecparam -name prime256v1 -genkey -noout -out "$T/app/ec$k.pem" 2>/dev/null
    openssl genpkey -algorithm ML-DSA-87 -out "$T/app/ml$k.pem"
    for a in ec ml; do openssl pkey -in "$T/app/$a$k.pem" -pubout -outform DER -out "$T/app/$a$k.der"; openssl pkey -in "$T/app/$a$k.pem" -pubout -out "$T/app/$a$k.pub"; done
done
python3 "$HERE/signed_list.py" "$T/app"
java -cp "$T/c" io.github.yatogamiraito.s20feupdates.ReleasesTest "$T/app"
