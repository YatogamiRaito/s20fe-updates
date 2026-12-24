#!/bin/bash
# What assets/collect.sh writes for the kernel log, with and without root. The phone's commands
# are stand-ins here; the script runs with its PATH pointed at them.
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
FAIL=0
ok() { if [ "$2" = 0 ]; then echo "PASS  $1"; else echo "FAIL  $1"; FAIL=1; fi; }
mkdir "$T/bin"
printf '#!/bin/sh\necho "$FAKE_UID"\n' > "$T/bin/id"
printf '#!/bin/sh\necho "dmesg $*" >> "%s/calls"\necho "<6>[    1.0] kernel line"\n' "$T" > "$T/bin/dmesg"
for c in dumpsys getprop; do printf '#!/bin/sh\nexit 0\n' > "$T/bin/$c"; done
chmod +x "$T"/bin/*
sed -e "s#^export PATH=.*#export PATH='$T/bin':\$PATH#" "$HERE/../app/assets/collect.sh" > "$T/collect.sh"
run() { FAKE_UID=$1; export FAKE_UID; : > "$T/calls"; bash "$T/collect.sh" "$2" </dev/null > "$T/out" 2>&1; }
marker=$(sed -n 's/.*NO_KERNEL_LOG = "\(.*\)";.*/\1/p' "$HERE/../app/src/io/github/yatogamiraito/s20feupdates/ReportService.java")

for m in kmsg kmsg-now; do
  run 10113 $m
  [ -n "$marker" ] && head -1 "$T/out" | grep -q "^$marker.*without root"; ok "$m without root says why there is no kernel log" $?
  [ ! -s "$T/calls" ]; ok "$m without root does not start dmesg" $?
done
run 0 kmsg-now
[ "$(cat "$T/out")" = "<6>[    1.0] kernel line" ]; ok "kmsg-now with root is the kernel log alone" $?
# live: it reads until stdin closes
: > "$T/calls"; sleep 1 | FAKE_UID=0 bash "$T/collect.sh" kmsg > "$T/out" 2>&1
grep -qx "dmesg -w -r" "$T/calls" && [ "$(cat "$T/out")" = "<6>[    1.0] kernel line" ]; ok "kmsg with root is the live kernel log alone" $?

exit $FAIL
