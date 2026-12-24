#!/system/bin/sh
# Raito problem report collector. READ ONLY: it changes no setting, file, property or counter on the phone.
#
#   collect.sh phone      what this phone is (written once per report)
#   collect.sh state      the full state right now
#   collect.sh history    crash, ANR, reboot, kernel and SELinux records the phone still has
#   collect.sh logcat     past + live Android log until stdin closes or gets a line
#   collect.sh logcat-now past Android log only
#   collect.sh kmsg       past + live kernel log until stdin closes or gets a line (root only)
#   collect.sh sample     a measurement every 2 s until stdin closes or gets a line
#   collect.sh secrets    "kind<TAB>value" lines: what the app must REMOVE from the report (never written to it)
#
# Everything goes to stdout; a line "@@@ name" says which file of the report the following lines belong to. The app
# runs this through su when root is allowed and as itself otherwise; what the caller may not read shows up as
# "Permission denied", so a missing part is never mistaken for an empty one.
#
# /proc/reset_reason and the other /proc/reset_* files are left alone on purpose: reading them can consume Samsung's
# record of the last reset. The ROM's repair service already saves the reason in last_raito-repair.txt.
#
# Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
export PATH=/system/bin:/system/xbin:/vendor/bin
LC_ALL=C; export LC_ALL

out() { echo "@@@ $1"; }
# run <seconds> <max KiB> <command>: one command with its own header, a time limit and a size limit
run() {
  echo; echo "### $3"
  timeout -k 2 "$1" sh -c "$3" 2>&1 </dev/null | head -c "$2k"
  echo
}
# c <file>...: small kernel/system files, one "name: value" each (several lines are kept as they are)
c() {
  for f in "$@"; do
    [ -e "$f" ] || continue
    v=$(head -c 16384 "$f" 2>&1)
    case "$v" in *"
"*) echo "--- $f"; echo "$v" ;; *) echo "$f: $v" ;; esac
  done
}
d() { run "${3:-15}" "${2:-1024}" "dumpsys -t 12 $1"; }
# Without root there is no kernel log: Android's seccomp filter kills dmesg inside an app, SELinux keeps /proc/kmsg and
# /proc/last_kmsg from it, and logd holds no kernel lines on a user build. The report says so instead of staying empty.
# ReportService knows the first line by its beginning.
no_kernel_log() {
  [ "$(id -u)" = 0 ] && return 1
  echo "No kernel log: this report was made without root, and Android does not let an app read it."
  echo "If the app may read them, 5-history/dropbox.txt has the last kernel lines of earlier starts (SYSTEM_LAST_KMSG)."
}
clock() { echo "clock: $(date '+%Y-%m-%d %H:%M:%S %z')  uptime: $(cat /proc/uptime 2>/dev/null)"; }

phone() {
  out phone.txt
  echo "Raito problem report: the phone"; clock
  echo "runs as: $(id)"
  echo
  for p in ro.boot.em.model ro.boot.bootloader ro.product.vendor.model ro.product.system.model ro.unica.version \
      ro.s20fe.rom_abi ro.build.display.id ro.build.version.release ro.build.version.sdk ro.build.version.security_patch \
      ro.vendor.build.security_patch ro.boot.hardware.sku ro.boot.product.hardware.sku ro.boot.revision ro.boot.hwversion \
      ro.csc.sales_code ro.boot.sales_code ro.carrier gsm.version.baseband gsm.version.ril-impl ro.boot.verifiedbootstate \
      ro.boot.flash.locked ro.crypto.type ro.boot.debug_level persist.sys.unica.nativeblur persist.sys.locale \
      persist.sys.timezone sys.boot.reason sys.boot.reason.last ro.boot.bootreason persist.sys.boot.reason.history; do
    echo "$p=$(getprop $p)"
  done
  echo; uname -a
  echo; echo "## memory size and layout"
  grep -E 'MemTotal|SwapTotal|CmaTotal|HugePages_Total' /proc/meminfo
  c /proc/swaps /sys/block/zram0/disksize /sys/block/zram0/comp_algorithm
  echo; echo "## processor"
  c /sys/devices/soc0/machine /sys/devices/soc0/soc_id /sys/devices/soc0/revision
  for p in /sys/devices/system/cpu/cpufreq/policy*; do
    c $p/related_cpus $p/scaling_governor $p/scaling_available_governors $p/cpuinfo_min_freq $p/cpuinfo_max_freq $p/scaling_available_frequencies
    for f in $p/schedutil/* $p/walt/*; do [ -f "$f" ] && c "$f"; done
  done
  echo; echo "## graphics"
  G=/sys/class/kgsl/kgsl-3d0
  c $G/gpu_model $G/gpu_available_frequencies $G/max_gpuclk $G/num_pwrlevels $G/default_pwrlevel $G/min_pwrlevel $G/max_pwrlevel \
    $G/idle_timer $G/devfreq/governor $G/devfreq/available_frequencies
  run 5 8 'dumpsys SurfaceFlinger | grep -m 3 -E "GLES|Vulkan|OpenGL"'
  echo; echo "## storage"
  c /sys/block/sda/device/vendor /sys/block/sda/device/model /sys/block/sda/device/rev /sys/block/sda/size \
    /sys/block/sda/queue/scheduler /sys/block/sda/queue/read_ahead_kb /sys/block/sda/queue/nr_requests
  for u in /sys/devices/platform/soc/1d84000.ufshc; do
    c $u/health_descriptor/life_time_estimation_a $u/health_descriptor/life_time_estimation_b $u/health_descriptor/eol_info \
      $u/device_descriptor/specification_version $u/clkgate_enable $u/clkscale_enable $u/auto_hibern8 $u/rpm_lvl $u/spm_lvl
  done
  run 5 16 'df -h'
  run 5 64 'cat /proc/self/mounts'
  echo; echo "## battery and charger"
  for b in battery usb dc wireless sec-charger sec-fuelgauge; do [ -f /sys/class/power_supply/$b/uevent ] && c /sys/class/power_supply/$b/uevent; done
  c /sys/class/power_supply/battery/battery_cycle /sys/class/power_supply/battery/fg_asoc /sys/class/power_supply/battery/fg_fullcapnom \
    /efs/FactoryApp/batt_discharge_level /efs/FactoryApp/asoc
  echo; echo "## screen, touch and camera hardware"
  c /sys/class/lcd/panel/lcd_type /sys/class/lcd/panel/window_type /sys/class/sec/tsp/fw_version /sys/class/sec/tsp/vendor \
    /sys/class/camera/rear/rear_camtype /sys/class/camera/rear/rear_camfw /sys/class/camera/front/front_camtype \
    /sys/class/camera/rear/rear2_camtype /sys/class/camera/rear/rear3_camtype
  run 8 8 'dumpsys display | grep -m 12 -E "mActiveModeId|mDefaultModeId|fps=|mBrightness|refreshRate"'
  run 5 8 'wm size; wm density'
  echo; echo "## heat sensors"
  for z in /sys/class/thermal/thermal_zone*; do echo "${z##*/} $(cat $z/type 2>&1)"; done
  for z in /sys/class/thermal/cooling_device*; do echo "${z##*/} $(cat $z/type 2>&1) max=$(cat $z/max_state 2>&1)"; done

  out phone-settings.txt
  echo "Settings and tunables that change how the phone behaves"
  run 10 256 'settings list global | grep -v -i -E "address|account|password|token|name="'
  run 10 256 'settings list system | grep -v -i -E "address|account|password|token|name="'
  run 10 256 'settings list secure | grep -v -i -E "android_id|address|account|password|token|name=|lockscreen|clipboard"'
  run 12 512 'device_config list'
  echo; echo "## kernel tunables"
  for f in /proc/sys/vm/* /proc/sys/kernel/sched_* /proc/sys/walt/* /sys/kernel/mm/lru_gen/* /sys/kernel/mm/transparent_hugepage/* \
      /sys/module/lowmemorykiller/parameters/* /dev/cpuset/*/cpus /dev/cpuctl/*/cpu.uclamp.* /dev/stune/*/schedtune.* \
      /sys/block/sda/queue/iosched/*; do
    case "$f" in */compact_memory|*/drop_caches|*/stat_refresh) continue ;; esac   # triggers, not values
    [ -f "$f" ] && [ -r "$f" ] && c "$f"
  done

  out phone-properties.txt
  run 10 1024 'getprop'

  out phone-packages.txt
  run 20 512 'pm list packages -f -U --show-versioncode'
  run 10 64 'pm list packages -d'
  run 10 64 'ls -l /data/adb/modules; for m in /data/adb/modules/*; do echo "== $m"; ls $m | tr "\n" " "; echo; cat $m/module.prop; done'
}

state() {
  P="${1:-state}"
  out $P-memory.txt; clock
  c /proc/loadavg /proc/meminfo /proc/pressure/cpu /proc/pressure/memory /proc/pressure/io /proc/swaps \
    /sys/block/zram0/mm_stat /sys/block/zram0/io_stat /sys/block/zram0/bd_stat /proc/buddyinfo /proc/pagetypeinfo /proc/vmstat /proc/zoneinfo
  run 5 256 'cat /proc/slabinfo'
  run 5 64 'cat /proc/vmallocinfo | awk "{s[\$3]+=\$2} END {for (k in s) print s[k], k}" | sort -rn | head -40'
  run 5 64 'cat /sys/kernel/debug/ion/heaps/system /sys/kernel/ion/total_heaps_kb /sys/kernel/ion/total_pools_kb /sys/class/kgsl/kgsl/page_alloc'
  d meminfo 1024 30
  d "activity oom" 512
  d "activity lru" 256

  out $P-processes.txt; clock
  run 8 512 'top -b -n 1 -m 60'
  run 8 512 'top -H -b -n 1 -m 60'
  run 8 1024 'ps -A -o PID,PPID,USER,PRI,NI,RSS,VSZ,STAT,WCHAN,TIME,ELAPSED,NAME'
  d cpuinfo 256
  d "activity processes" 2048
  d "activity services" 2048
  d "activity activities" 1024
  d "activity broadcasts" 1024

  out $P-cpu-gpu-heat.txt; clock
  for p in /sys/devices/system/cpu/cpufreq/policy*; do
    c $p/scaling_cur_freq $p/scaling_min_freq $p/scaling_max_freq $p/stats/time_in_state $p/stats/total_trans
  done
  c /sys/devices/system/cpu/online /proc/interrupts /proc/softirqs /proc/stat
  G=/sys/class/kgsl/kgsl-3d0
  c $G/gpuclk $G/gpubusy $G/gpu_busy_percentage $G/temp $G/thermal_pwrlevel $G/throttling $G/gpu_clock_stats $G/reset_count \
    $G/devfreq/cur_freq $G/devfreq/min_freq $G/devfreq/max_freq
  for z in /sys/class/thermal/thermal_zone*; do echo "$(cat $z/type 2>&1): $(cat $z/temp 2>&1)"; done
  for z in /sys/class/thermal/cooling_device*; do s=$(cat $z/cur_state 2>&1); [ "$s" != 0 ] && echo "cooling $(cat $z/type 2>&1): $s"; done
  d thermalservice 256

  out $P-power.txt; clock
  c /sys/class/power_supply/battery/uevent /sys/class/power_supply/usb/uevent
  d battery 64
  d power 1024
  d "deviceidle" 256
  d alarm 2048
  d jobscheduler 2048
  run 5 512 'cat /sys/kernel/debug/wakeup_sources || grep -s . /sys/class/wakeup/*/name /sys/class/wakeup/*/active_count /sys/class/wakeup/*/total_time_ms'
  c /sys/power/suspend_stats/success /sys/power/suspend_stats/fail /sys/power/suspend_stats/last_failed_dev /sys/kernel/debug/suspend_stats
  d batterystats 4096 25

  out $P-storage.txt; clock
  run 5 32 'df -k; df -i'
  c /proc/diskstats
  for f in /sys/fs/f2fs/*/free_segments /sys/fs/f2fs/*/dirty_segments /sys/fs/f2fs/*/gc_urgent /sys/fs/f2fs/*/current_reserved_blocks \
      /sys/fs/f2fs/*/lifetime_write_kbytes /sys/fs/f2fs/*/features; do [ -f "$f" ] && c "$f"; done
  run 5 128 'cat /sys/kernel/debug/f2fs/status'
  d diskstats 64
  d storaged 128
  d mount 256

  out $P-graphics.txt; clock
  d SurfaceFlinger 2048
  d display 512
  d window 1024
  d input 512
  d gfxinfo 3072 30

  out $P-media-audio-camera.txt; clock
  d media.audio_flinger 1024
  d media.audio_policy 1024
  d audio 1024
  d media.player 512
  d media.resource_manager 256
  d media.camera 1024
  d media_session 128

  out $P-network-radio.txt; clock
  run 5 128 'ip addr; ip route show table all; ip rule'
  run 5 64 'cat /proc/net/dev /proc/net/snmp /proc/net/netstat'
  d connectivity 1024
  d wifi 3072
  d bluetooth_manager 512
  d telephony.registry 512
  d netstats 256
  d nfc 256

  out $P-other.txt; clock
  d sensorservice 512
  d location 512
  d biometric 128
  d fingerprint 128
  d face 128
  d vibrator_manager 128
  d usb 128
  d uimode 64
  d notification 512
  d "package dexopt" 1024
  run 5 64 'service list'
  run 5 128 'lsmod; cat /proc/modules'
}

past() {
  out history-reboots.txt; clock
  for p in sys.boot.reason sys.boot.reason.last ro.boot.bootreason persist.sys.boot.reason.history; do echo "$p=$(getprop $p)"; done
  for f in /cache/recovery/last_raito-repair.txt /cache/recovery/last_install /cache/recovery/last_kupdate-result.txt \
      /cache/recovery/last_kupdate-probe.txt /data/log/power_off_reset_reason.txt /data/log/power_off_reset_reason_backup.txt; do
    [ -e "$f" ] && run 5 256 "cat $f"
  done
  run 5 64 'ls -la /cache/recovery /data/log /data/tombstones /data/anr /data/system/dropbox /sys/fs/pstore'

  out history-dropbox.txt; clock
  run 40 65536 'dumpsys -t 35 dropbox --print | tail -c 12582912'

  out history-exits.txt; clock
  d "activity exit-info" 2048 20
  d "activity lastanr" 1024
  d "activity processes lastanr" 64

  for f in $(ls -t /data/tombstones 2>/dev/null | grep -E '^tombstone_[0-9]+$' | head -12); do
    out "history-$f.txt"; ls -l /data/tombstones/$f; run 5 768 "cat /data/tombstones/$f"
  done
  for f in $(ls -t /data/anr 2>/dev/null | head -6); do
    out "history-$f.txt"; ls -l "/data/anr/$f"; run 8 3072 "cat '/data/anr/$f'"
  done
  for f in /sys/fs/pstore/*; do
    [ -f "$f" ] || continue
    out "history-pstore-${f##*/}.txt"; run 5 4096 "cat '$f'"
  done
  # this kernel (CONFIG_PROC_AVC) writes SELinux denials here and not to the kernel log; a 256 KiB buffer, this start only
  if [ -e /proc/avc_msg ]; then out history-selinux-denials.txt; clock; run 5 256 'cat /proc/avc_msg | tail -c 262144'; fi
  if [ -r /proc/last_kmsg ]; then out history-last-kmsg.txt; run 8 4096 'tail -c 4194304 /proc/last_kmsg'; fi
}

# Runs "$@" in the background and ends it when stdin closes (the app stopped or died) or a line arrives.
until_told() {
  "$@" </dev/null 2>&1 &
  child=$!
  trap 'kill $child 2>/dev/null' EXIT HUP INT TERM PIPE
  read -r _
  kill $child 2>/dev/null
}

secrets() {
  for p in ro.serialno ro.boot.serialno ril.serialnumber ro.boot.ap_serial ro.boot.em.did vendor.ril.serialnumber persist.radio.serialno; do
    v=$(getprop $p); [ -n "$v" ] && printf 'serial\t%s\n' "$v"
  done
  for k in device_name bluetooth_name; do
    for t in global secure; do v=$(settings get $t $k 2>/dev/null); [ "$v" != null ] && printf 'name\t%s\n' "$v"; done
  done
  v=$(settings get secure android_id 2>/dev/null); [ "$v" != null ] && printf 'serial\t%s\n' "$v"
  getprop gsm.sim.operator.numeric | tr ',' '\n' | while read -r v; do [ -n "$v" ] && printf 'operator\t%s\n' "$v"; done
  timeout 12 dumpsys -t 10 wifi 2>/dev/null | grep -o -E 'SSID: ?"[^"]+"' | sort -u | sed -e 's/^SSID: *"//' -e 's/"$//' | while read -r v; do printf 'ssid\t%s\n' "$v"; done
}

zones() { for z in /sys/class/thermal/thermal_zone*/temp; do echo $z; done; }
sample() {
  P=/sys/devices/system/cpu/cpufreq; G=/sys/class/kgsl/kgsl-3d0; B=/sys/class/power_supply/battery
  Z=$(zones)
  n=0
  while :; do
    echo "== $(date '+%m-%d %H:%M:%S') up $(cat /proc/uptime 2>&1)" || exit 0
    grep -s . $P/policy*/scaling_cur_freq $P/policy*/scaling_max_freq $G/gpuclk $G/gpu_busy_percentage $G/thermal_pwrlevel \
      $G/devfreq/max_freq $B/current_now $B/temp $B/capacity $B/status /proc/loadavg /proc/pressure/cpu /proc/pressure/memory /proc/pressure/io \
      | sed -E -e 's#^/sys/.*/(cpufreq|kgsl-3d0|battery)/##' -e 's#^/proc/##'
    grep -E '^(MemFree|MemAvailable|Cached|SwapFree|Dirty|Writeback|AnonPages|Slab|SUnreclaim|KernelStack|CmaFree):' /proc/meminfo | tr -s ' \n' '  '; echo
    grep -s -E '^(pgmajfault|pswpin|pswpout|allocstall_[a-z]*|pgscan_kswapd|pgscan_direct|pgsteal_kswapd|pgsteal_direct|workingset_refault[a-z_]*|oom_kill|compact_stall) ' /proc/vmstat | tr '\n' ' '; echo
    if [ $((n % 5)) = 0 ]; then
      echo "-- heat"; grep -s . $Z | sed -e 's#^/sys/class/thermal/thermal_zone##' -e 's#/temp##' | tr '\n' ' '; echo
      echo "-- foreground"; dumpsys -t 3 activity activities 2>&1 | grep -m 2 -E 'ResumedActivity|Permission'
      echo "-- busiest threads"; top -H -b -n 1 -m 18 2>&1 | tail -n 19
      echo "-- network and disk"; grep -E 'wlan0|rmnet_(data|ipa)[0-2]?:' /proc/net/dev 2>&1; grep -E ' (sda|dm-[0-9]|zram0) ' /proc/diskstats 2>&1
    fi
    n=$((n + 1))
    sleep 2
  done
}

case "$1" in
  secrets) secrets ;;
  phone) phone ;;
  state) state "$2" ;;
  history) past ;;
  logcat) until_told logcat -b main,system,radio,events,crash -v threadtime ;;
  logcat-now) logcat -d -b main,system,radio,events,crash -v threadtime 2>&1 ;;
  kmsg) no_kernel_log || until_told dmesg -w -r ;;
  kmsg-now) no_kernel_log || dmesg -r 2>&1 ;;
  sample) until_told sample ;;
  *) echo "usage: collect.sh secrets|phone|state [prefix]|history|logcat|logcat-now|kmsg|kmsg-now|sample" >&2; exit 2 ;;
esac
exit 0
