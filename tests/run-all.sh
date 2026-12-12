#!/bin/bash
# Runs every PC test: update-binary host tests, list tool and app helper tests.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
rc=0
bash "$HERE/../recovery/tests/test-update-binary.sh" || rc=1
bash "$HERE/test-ota-list.sh" || rc=1
exit $rc
