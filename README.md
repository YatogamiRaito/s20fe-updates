<p align="center"><img src="docs/raito-logo-512.png" width="128" alt="Raito logo"></p>

# s20fe-updates

Over-the-air updates for the Raito ROM on the Galaxy S20 FE (SM-G780G and SM-G781B, and the SM-G7810 and SM-G781N from the ROM release after 2026.12.18 on; `r8q`): the **Raito Kernel**
system app (package `io.github.yatogamiraito.s20feupdates`; the package name and signing key stay the same so updates install over older versions), the recovery-side installer script it relies on, and the tool that maintains the signed update list.

An update here is a small zip (about 45 MB) that replaces only the kernel in the boot image. The app finds the
newest kernel made for the installed ROM, downloads it, verifies it and lets the recovery install it. The app can
also update itself.

The app has three pages, chosen at the bottom: **Updates** (check, install, installed versions, last install result),
**Report** (problem report) and **Phone** (health check, performance profile, model); About and the system check open
from the header. Every page starts with a header in the logo's colours that holds the page's state and its one main
button. Its glass ribbons stand still and move only while a problem is being recorded. Light and dark themes, texts in
18 languages (`app/res/values*`). `Ui.java` has the building blocks, `Waves.java` the header's background.

Without root the Report page says that most of the log will be missing and opens BakaSU, the ROM's root manager, where
it can be allowed.

## Layout

| Path | What |
|---|---|
| `app/` | The Android app (`io.github.yatogamiraito.s20feupdates`): sources, resources, native block-map helper, `build.sh` |
| `recovery/update-binary` | The script inside every kernel zip. Runs in the recovery and writes the boot partition safely |
| `recovery/tests/` | PC tests for the script (fake partition, fake `magiskboot`) |
| `tools/ota_list.py` | Adds entries to, withdraws from and signs the update list |
| `tests/` | PC tests for the list tool and the app's Java helpers; `tests/run-all.sh` runs everything |
| `rom/` | Files the ROM must carry for the app: privileged-permission list, system config, SELinux rule |

## The update list

`updates.json` plus a detached signature `updates.json.sig` (ECDSA P-256 / SHA-256, DER, as `openssl dgst -sign`
writes it). The app has the public key compiled in and refuses a list whose signature does not verify, whose
`serial` is lower than one it has already seen, or whose entries are malformed.

```json
{ "format": 1, "serial": 7,
  "kernels": [ { "seq": 4, "name": "...", "channel": "stable|test", "kernel_release": "...",
                 "url": "https://...", "sha256": "...", "size": 45171836,
                 "model_prefix": "G780G", "rom_abi_min": 1, "rom_abi_max": 1,
                 "roms": ["ROM versions, required"], "withdrawn": false } ],
  "app":     { "version_code": 9, "version_name": "2.0.0", "url": "https://...", "sha256": "...",
               "size": 49630, "notes": "...", "channel": "stable", "min_rom_abi": 0, "withdrawn": false } }
```

`model_prefix` is matched against the start of the bootloader version (`ro.boot.bootloader`, e.g. `G780GXX...`,
`G781BXX...`), which names the real model: the ROM ships one vendor for the SM-G780G, SM-G781B, SM-G7810 and SM-G781N. A kernel
zip lists the models it supports in its `kupdate.prop` (`models=G780G G781B G7810 G781N`; a zip without the line is for the
SM-G780G only), `ota_list.py add` writes one entry per listed model, and the zip's `update-binary` checks the
model again before writing anything.

Where the app reads the list from is the system property `ro.s20fe.ota_url` (set by the ROM); the URL compiled in
with `OTA_DEFAULT_URL` is only a fallback.

```sh
export S20FE_OTA_KEY=/path/to/private.pem S20FE_OTA_PUB=/path/to/public.pem
python3 tools/ota_list.py add     --dir list --zip S20FE-kernel-x.zip --url https://.../S20FE-kernel-x.zip --name "Kernel x" --channel test --roms 3.2.1-2026.12.13
python3 tools/ota_list.py add-app --dir list --apk dist/S20FEUpdates.apk --url https://.../S20FEUpdates.apk --version-code 9 --version-name 2.0.0
python3 tools/ota_list.py verify  --dir list
```

The tool computes `sha256` and `size` from the files, validates and signs in temporary files and only then replaces
the published pair, so a refused change leaves the list untouched.

## How a kernel update is installed

1. The app downloads the zip to `/cache/recovery` (unencrypted), checks size and SHA-256 against the signed list.
2. It removes everything an earlier install left (old zip, block map, results); if any of it cannot be removed the
   install stops before downloading.
3. It writes a block map of the zip with `FS_IOC_FIEMAP`, checks the map against the file (size, block count) and
   against a second reading of the extents.
4. It writes `last_kupdate-expect` (id, sha256, size, kernel release) and stores the recovery command
   `--update_package=@/cache/recovery/block.map`, then reboots into the recovery.
5. `update-binary` hashes the package the recovery really reads and compares it with the expectation. If it differs
   (for example a stale block map pointing at an older package) it **aborts without writing anything**. Then it checks
   `SHA256SUMS` inside the zip, the model, the battery, the security patch level (must equal the installed one) and
   the ROM's kernel ABI, backs up the current boot image to `/cache/kupdate/boot.bak`, writes the new one, reads it
   back and restores the backup if it does not match.
6. After the next boot the app shows the recovery's result, marked with the install id so that a result of an older
   install cannot be mistaken for the new one.

A manual install of the same zip from the recovery works too; it has no expectation file and is checked only against
the zip's own `SHA256SUMS`.

## Self-update

When the list has an `app` entry with a higher `version_code` than the installed app (and the ROM's kernel ABI is at
least `min_rom_abi`), the app offers **Update app**. It streams the APK into a `PackageInstaller` session, checks the
SHA-256 from the signed list and only then commits. Android itself requires the new APK to carry the same signing
certificate as the installed app, so the list signature, the hash and the package signature all have to agree.
The app declares `REQUEST_INSTALL_PACKAGES`, so the first time Android may ask the user to allow installs from this
app and to confirm.

## Problem report

The **Report** page makes one zip the user can send through Android's share sheet (Telegram, mail, ...):

* **Save the log so far**: the phone (once, `1-phone/`), its full state now, the whole Android and kernel log it still
  holds, and the crash, ANR, dropbox, tombstone and restart records.
* **Record for 5 minutes / until I stop it** (at most 60 minutes): the full state before (`3-state-before/`), the logs
  while they are written plus a measurement every 2 seconds (`2-logs/`), the full state after (`4-state-after/`) and the
  same records (`5-history/`). The logs start with everything from before the recording. The recording goes on in the
  background, has a Stop button in its notification and does not keep the phone awake. If the phone crashes or restarts
  meanwhile, the app packs what was recorded, with the records of the restart, the next time it is opened.

`0-summary.txt` counts the warnings and errors by tag, for the recording and for the whole log;
`2-logs/*-warnings.txt` hold just those lines.

`app/assets/collect.sh` does all the reading and changes nothing on the phone. With root allowed for the app it runs
through `su` and sees everything. Without root, a ROM that carries the files in `rom/` gives the Android log, the
service dumps and Android's own bug report (Android asks the user for the log and the bug report). Without either, most
logs are missing and the page says so.

Every line goes through `Cleaner` before it is stored: serial numbers, IMEI, SIM numbers, e-mail addresses, phone
numbers, Wi-Fi names, the unique half of MAC addresses, coordinates and public IPv6 addresses are removed. They are
found by their shape: a phone number is recognised by its country code, its leading 0 or the field it stands in, so a bare
number without any of these stays. App names and whatever apps write to the log stay too, so a report is still private.
Nothing is sent by the app itself.

## Build

Needs the Android build-tools (`aapt2`, `d8`, `zipalign`, `apksigner`), the Android SDK platform `android-37` (`ANDROID_JAR`),
a JDK, OpenSSL and clang with an aarch64 target. Every framework class, method and field the app uses is also checked
against the ROM's own jars (`FRAMEWORK_DIR`, `tools/stub_check.py`), so the app cannot call something the ROM lacks.

```sh
BUILD_TOOLS=/path/to/build-tools/35.0.0 ANDROID_JAR=/path/to/platforms/android-37.0/android.jar \
FRAMEWORK_RES=/path/to/the/ROM/framework-res.apk \
SIGN_KEY=/path/to/key (key.pk8 + key.x509.pem) OTA_PUBKEY=/path/to/ota-public.pem \
VERSION_CODE=21 VERSION_NAME=2.3.0 CLANG=/path/to/clang  app/build.sh      # writes dist/S20FEUpdates.apk
```

The app must be signed with the ROM's release key (not the platform key: a platform-signed app runs in a SELinux
domain that cannot reach the recovery service). Raise `VERSION_CODE` with every release.

## Tests

`bash tests/run-all.sh` (needs bash, python3, openssl, zip, tar, a JDK): 16 script scenarios (including a stale package,
wrong size, wrong kernel release, damaged zip, wrong model, low battery, a write that does not stick) and the list tool
and signature/map checks of the app, and what the problem report removes and keeps.

## Security model

* Trust anchor: the EC public key compiled into the app. Whoever holds the private key can publish kernels and app
  updates, so keep it offline and out of this repository.
* Kernel zips are verified three times: SHA-256 from the signed list (app), SHA-256 again against the expectation
  (recovery), and `SHA256SUMS` inside the zip.
* The recovery script writes only the boot partition, never touches `/data`, keeps a backup and verifies the write.
* The list's `serial` only grows, so a replayed older list is refused.

## License

GPL-2.0-or-later: you may redistribute and modify this project under the terms of the GNU General
Public License, version 2 or (at your option) any later version. See [LICENSE](LICENSE).
