#!/bin/bash
# What assets/collect.sh writes for the kernel log and the SELinux denials, with and without root. The phone's commands
# are stand-ins here; the script runs with its PATH and /proc/avc_msg pointed at them.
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
sed -e "s#^export PATH=.*#export PATH='$T/bin':\$PATH#" -e "s#/proc/avc_msg#$T/avc_msg#g" "$HERE/../app/assets/collect.sh" > "$T/collect.sh"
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

part() { awk -v n="@@@ history-selinux-denials.txt" '/^@@@ /{p=($0==n)} p' "$T/out"; }
run 0 history
! grep -q selinux "$T/out"; ok "no /proc/avc_msg: no part and no error" $?
echo 'audit(1.2:3): avc:  denied  { read } for  name="x"' > "$T/avc_msg"
run 0 history
part | grep -q 'avc:  denied  { read } for  name="x"'; ok "SELinux denials are collected" $?
{ echo oldest; head -c 400000 /dev/zero | tr '\0' 'x' | fold -w 100; echo; echo newest; } > "$T/avc_msg"
run 0 history
part > "$T/part"
[ "$(wc -c < "$T/part")" -le 263000 ] && grep -q newest "$T/part" && ! grep -q oldest "$T/part"; ok "at most 256 KiB of them, the newest" $?
exit $FAIL
