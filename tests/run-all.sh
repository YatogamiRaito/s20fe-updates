#!/bin/bash
# Runs every PC test: update-binary host tests, list tool and app helper tests.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
rc=0
bash "$HERE/../recovery/tests/test-update-binary.sh" || rc=1
bash "$HERE/../recovery/tests/test-recovery-binary.sh" || rc=1
bash "$HERE/test-ota-list.sh" || rc=1
python3 "$HERE/test_releases.py" || rc=1
bash "$HERE/test-releases-app.sh" || rc=1
python3 "$HERE/test_strings.py" || rc=1
# what the problem report removes and keeps, and the collector's syntax
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
javac -encoding UTF-8 -d "$T" "$HERE/../app/src/io/github/yatogamiraito/s20feupdates/Cleaner.java" "$HERE/CleanerTest.java" \
    && java -cp "$T" io.github.yatogamiraito.s20feupdates.CleanerTest || rc=1
javac -encoding UTF-8 -d "$T" "$HERE/../app/src/io/github/yatogamiraito/s20feupdates/Starts.java" "$HERE/StartsTest.java" \
    && java -cp "$T" io.github.yatogamiraito.s20feupdates.StartsTest || rc=1
# the app plans updates as tools/plan.py does
javac -encoding UTF-8 -d "$T" "$HERE"/../app/src/io/github/yatogamiraito/s20feupdates/{Json,Plan}.java "$HERE/PlanTest.java" \
    && java -cp "$T" io.github.yatogamiraito.s20feupdates.PlanTest "$HERE/plan-cases.json" || rc=1
javac -encoding UTF-8 -d "$T" "$HERE"/../app/src/io/github/yatogamiraito/s20feupdates/{Json,Plan,Package,Way}.java "$HERE/WayTest.java" \
    && java -cp "$T" io.github.yatogamiraito.s20feupdates.WayTest "$HERE/plan-cases.json" || rc=1
# which recovery the phone has, and the zips the app makes for it
javac -encoding UTF-8 -d "$T" "$HERE"/../app/src/io/github/yatogamiraito/s20feupdates/{Recovery,Wrap}.java "$HERE/RecoveryTest.java" "$HERE/WrapTest.java" \
    && java -cp "$T" io.github.yatogamiraito.s20feupdates.RecoveryTest && java -cp "$T" io.github.yatogamiraito.s20feupdates.WrapTest || rc=1
bash "$HERE/test-collect.sh" || rc=1
if bash -n "$HERE/../app/assets/collect.sh"; then echo "PASS  collect.sh syntax"; else echo "FAIL  collect.sh syntax"; rc=1; fi
# mksh (Android's shell) has aliases with these names: a function called like one is never run
if grep -nE '^(r|history|stop|login|type|hash|local|nameref|functions|integer|autoload)\(\)' "$HERE/../app/assets/collect.sh"; then
    echo "FAIL  collect.sh uses a name that is an alias in mksh"; rc=1
else echo "PASS  collect.sh function names"; fi
exit $rc
