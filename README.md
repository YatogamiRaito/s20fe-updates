<p align="center"><img src="docs/raito-logo-512.png" width="128" alt="Raito logo"></p>

# s20fe-updates

Over-the-air updates for the Raito ROM on the Galaxy S20 FE (SM-G780G, SM-G781B, SM-G7810 and SM-G781N; `r8q`): the **Raito Kernel**
system app (package `io.github.yatogamiraito.s20feupdates`; the package name and signing key stay the same so updates install over older versions), the recovery-side installer script it relies on, and the tools that maintain the signed update lists.

The app finds what is newer than what the phone has, downloads it, verifies it and lets the recovery install it:

* **The ROM**, from Raito ROM 1.0.1 on: a package that holds only what changed since the release before, usually tens of
  MB instead of the whole zip of 7 GB. Apps and data stay. Skyward `r8q-1.0.1` or newer installs it by itself; for
  OrangeFox, TWRP and others the app sends the installer along (see [below](#small-rom-updates-in-other-recoveries)).
  Samsung's own recovery cannot. A phone that is several releases behind goes through each of them in order.
* **The kernel**: a zip of about 70 MB that replaces only the kernel in the boot image.

The app can also update itself, return to the previous kernel, change the recovery (Skyward or OrangeFox) and, on an
older ROM, tell when a new version is out. Once a day it looks at the list by itself and notifies; it never downloads or
installs anything
without being asked, and the daily check can be turned off.

Telegram group of the project: [t.me/raitoproject](https://t.me/raitoproject)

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
| `recovery/recovery-binary` | The script inside a recovery zip. Writes only the recovery partition |
| `recovery/restore-binary` | Puts the previous kernel back. The app carries it and packs it into a zip itself |
| `recovery/tests/` | PC tests for the scripts (fake partitions, fake `magiskboot`) |
| `tools/recovery_zip.sh` | Makes a recovery zip from a recovery image |
| `tools/update_zip.sh` | Makes the zip that installs small ROM updates from the menu of another recovery, or undoes the last one |
| `tools/ota_list.py` | Adds entries to, withdraws from and signs the update list |
| `tools/plan.py` | The rules a phone is updated by: what it installs next, from what it has |
| `tools/releases.py` | Keeps, checks and signs the list of releases, `releases.json` |
| `tests/` | PC tests for the list tools and the app's Java helpers; `tests/run-all.sh` runs everything |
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
               "size": 49630, "notes": "...", "channel": "stable", "min_rom_abi": 0, "withdrawn": false },
  "recoveries": [ { "id": "orangefox", "release": "OrangeFox R12.0_3", "url": "https://...", "sha256": "...",
                    "size": 1, "models": ["G780G", "G781B"], "notes": "", "channel": "stable", "withdrawn": false } ],
  "rom":     { "version": "3.2.1-2026.12.18", "url": "https://... (a page)", "models": ["G780G"], "notes": "...",
               "channel": "stable", "withdrawn": false } }
```

`recoveries` and `rom` are read from 2.4.0 on; older versions ignore them. The ROM entry is shown when the date at the
end of its version is later than that of the installed `ro.unica.version`.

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
tools/recovery_zip.sh orangefox "OrangeFox R12.0_3" "G780G G781B" OrangeFox-R12.0_3-recovery.img orangefox.zip
python3 tools/ota_list.py add-recovery --dir list --zip orangefox.zip --url https://.../orangefox.zip
python3 tools/ota_list.py set-rom --dir list --version 3.2.1-2026.12.18 --url https://.../releases/tag/v2026.12.18 --models G780G,G781B
python3 tools/ota_list.py verify  --dir list
```

The tool computes `sha256` and `size` from the files, validates and signs in temporary files and only then replaces
the published pair, so a refused change leaves the list untouched.

Name only models a recovery was really started on: its zip and the list both carry them, and a recovery that does not
start can only be replaced with Odin.

## The list of releases

`releases.json` is what comes after `updates.json`: one list of every release of the ROM, the kernel, the app and the
recovery. The app goes by it from 2.5.0 on (`Check`, and `Releases`, `MlDsa`, `Plan`, `Way`, `Fetch`): it reads the list
from every place it knows and takes the newest whose two signatures hold. `updates.json` stays for older versions, for
a ROM the list does not name and for the other recoveries. Versions up to 2.4.0 tell a newer ROM by
the date its name ends with, so `updates.json` names a numbered one with its date, as in `1.0.1-2027.01.10`.

The app downloads everything the way takes and checks it before the first restart. The packages of one restart go to the
recovery as one file; once the phone has started again, a notification tells of the rest. Which recovery the phone has
is read, with root, from the recovery partition itself (`Recovery`); without root from `/cache/recovery/last_skyward`,
which Skyward writes, or from the note of the last one installed here. The Updates page names it and says whether small
ROM updates work with it. An older Skyward is updated first; a recovery that is not ours is left as it is.

A version is three numbers, `1.4.2`: the last one goes up for fixes, the middle one for new things, the first one for a
new Android or One UI. They are compared as numbers, so 1.10.0 comes after 1.9.0, and a date only says when.

* **ROM**: a phone goes through every release between its own and the newest, in order, each with the package made from
  the one before (`skyward-delta`). If one package of the way is missing, none of it is installed.
* **Kernel, app, recovery**: each comes whole, so the phone goes straight to the newest that fits.
* The order is app, recovery, ROM, kernel. Packages wait in the cache partition, so a long way takes several restarts.
* Nothing goes back to an older version, but a kernel that was withdrawn and has no newer one.

`tools/plan.py` holds these rules and `Plan.java` holds them in the app; `tests/plan-cases.json` has 720 phones that both
have to plan alike (`python3 tests/test_releases.py --cases` writes it anew).

A release goes through these steps, and `publish` refuses what misses one:

1. `add-...` puts it in the draft, on the **test** channel. A ROM package has to be signed with both keys and to lead
   from exactly the release named to the new one, and to write the kernel only if the two ROMs have different ones: the
   phone may have a newer one.
2. `check` follows the plan of every phone there can be (each release, kernel, app, recovery, model and channel) to its
   end: it has to arrive at the newest, through every release, with nothing taken back.
3. `publish` reads every new file back, whole, from each place it is to be had from (two hosts at least, one for a
   whole ROM, which phones never download), and only then signs the list with ECDSA P-256 and ML-DSA-87. Until then phones read the list from before.
4. `promote` gives it to everybody, once it ran on a phone (`--tried`).

`withdraw` takes back a release that turned out bad. If it is a ROM in the middle of the way, `package` adds the one that
leads round it, and `publish` refuses the list without. What was published once is never changed: a fix is a new version.

GitHub takes no file of 2 GiB, so a whole ROM is there in pieces (`split`), each with its SHA-256 in the list.

```sh
AT="--at https://dl.example.org/ --at https://github.com/OWNER/REPO/releases/download/v1.4.0"
KEYS="--p256-public p256.pub.pem --ml-dsa-public ml-dsa.pub.pem"
python3 tools/releases.py add-rom --dir list --version 1.4.0 --models G780G,G781B --kernel 1.2.0 --app 2.5.0 --notes en=notes.txt $AT \
    --full ROM-1.4.0.zip --from 1.3.0=1.3.0-1.4.0.delta $KEYS
python3 tools/releases.py check   --dir list
python3 tools/releases.py publish --dir list $KEYS --p256 p256.pem --ml-dsa ml-dsa.pem
python3 tools/releases.py promote --dir list rom 1.4.0 --tried G780G
```

## How a kernel update is installed

1. The app downloads the zip to `/cache/recovery` (unencrypted), checks size and SHA-256 against the signed list. A
   broken download goes on from where it stopped; on mobile data the app says the size before it starts.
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

TWRP and OrangeFox name the block map instead of the package to the script, which then reads the package beside it.

A manual install of the same zip from the recovery works too; it has no expectation file and is checked only against
the zip's own `SHA256SUMS`.

## Small ROM updates in other recoveries

OrangeFox and TWRP know nothing of `skyward-delta`, but they run the program in an install zip. For every recovery other
than Skyward the app therefore packs the packages of one restart into such a zip (`Wrap`), with Skyward's own installer
as a static program (`updater`, crate `skyward-updater`), and starts it with the same recovery command as a kernel
update. Nothing has to be in the ROM or in the recovery beforehand.

The program goes through the same steps as Skyward and shares its code: both signatures, the model, the ROM the package
was made from, the battery; then the new blocks go into the free room of `super`, the new ROM is read back and compared,
and only then the phone is switched over. Until the switch the installed ROM is not touched. Its log is in
`/cache/recovery/last_kupdate-result.txt`. What Skyward does better:

* A power cut before the switch leaves the old ROM, and the update has to be started again.
* A power cut during the switch is finished by a small zip the program leaves in `/cache/skyward-update`; the recovery
  starts it by itself. Restarting from the recovery's menu instead of letting it finish can leave a ROM that does not
  start until `finish.zip` is installed.
* Going back to the ROM before the last update takes a zip made with `tools/update_zip.sh ... --undo`, or Skyward. The
  note it needs is in the cache partition, so wiping cache takes the way back with it.

`tools/update_zip.sh` makes the same zip on a computer, for an SD card, a USB drive or `adb sideload`.

## Returning to the previous kernel

`boot.bak` is the boot image the last kernel update replaced. **Return to the previous kernel** packs `restore-binary`
into a small zip and starts it the same way as an update; nothing is downloaded. The script writes the backup only when
its checksum is right and the boot partition still holds what that update installed (`/cache/kupdate/pending`), so a
backup from before a ROM installation is refused. The image it replaces becomes the new `boot.bak`: doing it again goes
forward.

## Changing the recovery

The app offers the recoveries the list has for this model. The recovery that is installed now runs `recovery-binary`,
which checks the package, the model and the battery, saves the present recovery to `/cache/kupdate/recovery.bak`, writes
the new image, reads it back and restores the old one if it does not match. The running recovery is in memory, so it is
not disturbed. Only the recovery partition is written. If the phone loses power during the write (about a second),
Android still starts, but the recovery has to be flashed again with Odin; the app says so.

This stays in place only on a ROM without Samsung's `install-recovery.sh`, which writes the stock recovery back at
every start. Raito ROM does not have it.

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
  holds, and the crash, ANR, dropbox, tombstone, restart and SELinux denial records.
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
logs are missing and the page says so. The running kernel log needs root: Android stops `dmesg` inside an app. Without
root `2-logs/kernel.txt` says that, and the end of the kernel log of earlier starts is in `5-history/dropbox.txt`.

The kernel writes SELinux denials to `/proc/avc_msg` (`CONFIG_PROC_AVC`) and not to its log, so with root the report has
them as `5-history/selinux-denials.txt`.

Every line goes through `Cleaner` before it is stored: serial numbers, IMEI, SIM numbers, e-mail addresses, phone
numbers, Wi-Fi names, the unique half of MAC addresses, coordinates and public IPv6 addresses are removed, and in SELinux
denials the names of files in the user's storage and in the private folders of apps. They are
found by their shape: a phone number is recognised by its country code, its leading 0 or the field it stands in, so a bare
number without any of these stays. App names and whatever apps write to the log stay too, so a report is still private.
Nothing is sent by the app itself.

## Build

Needs the Android build-tools (`aapt2`, `d8`, `zipalign`, `apksigner`), the Android SDK platform `android-37` (`ANDROID_JAR`),
a JDK, OpenSSL and clang with an aarch64 target. Every framework class, method and field the app uses is also checked
against the ROM's own jars (`FRAMEWORK_DIR`, `tools/stub_check.py`), so the app cannot call something the ROM lacks.
That directory needs `framework.jar` and, from the ROM's tethering APEX, `framework-connectivity.jar`.

```sh
BUILD_TOOLS=/path/to/build-tools/35.0.0 ANDROID_JAR=/path/to/platforms/android-37.0/android.jar \
FRAMEWORK_RES=/path/to/the/ROM/framework-res.apk \
SIGN_KEY=/path/to/key (key.pk8 + key.x509.pem) OTA_PUBKEY=/path/to/ota-public.pem \
OTA_PUBKEY_ML_DSA=/path/to/ml-dsa-public.pem UPDATER=/path/to/updater VERSION_CODE=24 VERSION_NAME=2.6.0 CLANG=/path/to/clang  app/build.sh      # writes dist/S20FEUpdates.apk
```

`UPDATER` is built from Skyward, for a device file that has the same two public keys; `build.sh` refuses one that does
not, that is not a static arm64 program, or that names a folder of the computer it was built on:

```sh
UPDATER_DEVICE=/path/to/devices/r8q.toml RUSTFLAGS="-C target-feature=+crt-static --remap-path-prefix=$HOME=/build" \
cargo ndk -t arm64-v8a --platform 30 build --release --locked -p skyward-updater
```

The app must be signed with the ROM's release key (not the platform key: a platform-signed app runs in a SELinux
domain that cannot reach the recovery service). Raise `VERSION_CODE` with every release.

## Tests

`bash tests/run-all.sh` (needs bash, python3, openssl 3.5, zip, tar, a JDK): 18 script scenarios (including a stale package,
wrong size, wrong kernel release, damaged zip, wrong model, low battery, a write that does not stick), 27 more for
changing the recovery and returning to the previous kernel, the list tools, the plan of 720 phones in Python and Java, the
app's own ML-DSA-87 against openssl's signatures, the signed list and the downloads of its files, the signature/map checks and downloads of the
app (a server that breaks off, ignores ranges or sends the wrong part), how the app knows a recovery and packs an update for it, what the problem report removes and keeps, what
its collector writes with and without root, and how the health check counts the phone's starts.

## Security model

* Trust anchors: the two public keys compiled into the app, ECDSA P-256 and ML-DSA-87. `updates.json` is signed with the
  first, `releases.json` and every ROM package with both. Whoever holds the private keys can publish updates, so keep
  them offline and out of this repository.
* The app holds a ROM package against the SHA-256 in the signed list; Skyward, or its installer in another recovery, then checks its two signatures
  and refuses a package that lacks either or was not made from the installed ROM. OrangeFox and TWRP do not check who
  made a zip, so there the installer itself is only as safe as the app that packed it.
* Kernel zips are verified three times: SHA-256 from the signed list (app), SHA-256 again against the expectation
  (recovery), and `SHA256SUMS` inside the zip.
* Each recovery script writes one partition (boot, or recovery for `recovery-binary`), never touches `/data`, keeps a
  backup and verifies the write.
* The list's `serial` only grows, so a replayed older list is refused.

## License

GPL-2.0-or-later: you may redistribute and modify this project under the terms of the GNU General
Public License, version 2 or (at your option) any later version. See [LICENSE](LICENSE).
