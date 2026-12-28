# ROM integration

What a ROM has to carry for the app (the app is installed as a privileged system app):

* `/system/priv-app/S20FEUpdates/S20FEUpdates.apk` signed with the ROM release key.
* `/system/etc/permissions/privapp-permissions-s20feupdates.xml` (`privapp-permissions-s20feupdates.xml`): without it
  the privileged permissions `RECOVERY`, `ACCESS_CACHE_FILESYSTEM`, `REBOOT`, `WRITE_SECURE_SETTINGS` and, for problem
  reports without root, `READ_LOGS`, `DUMP`, `PACKAGE_USAGE_STATS` and `BATTERY_STATS` are not granted.
* `/system/etc/sysconfig/s20feupdates-sysconfig.xml`: `allowed-system-preload` (a package manager that only scans
  listed system apps would otherwise ignore it) and `hidden-api-whitelisted-app` (the app calls the recovery service
  through hidden APIs) and `bugreport-whitelisted` (problem reports without root include Android's own bug report).
* SELinux: `kupdate_map.cil` appended to the platform policy (`FS_IOC_FIEMAP` on `cache_recovery_file` for `priv_app`).
* Properties: `ro.unica.version` (what the ROM is called in the list of releases), `ro.s20fe.releases_url` (where
  `releases.json` is, places separated by spaces; optional), `ro.s20fe.ota_url` (URL of `updates.json`), `ro.s20fe.rom_abi` (kernel ABI of the ROM).
* A recovery that installs `--update_package=@/cache/recovery/block.map` without decrypting `/data`, and runs the
  zip's `META-INF/com/google/android/update-binary`.

The privapp list also names `INSTALL_PACKAGES` for a future version of the app; the current build does not request it.
