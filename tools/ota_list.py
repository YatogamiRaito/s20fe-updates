#!/usr/bin/env python3
"""Maintains the signed update list (updates.json + updates.json.sig) read by the Raito Kernel app.

  ota_list.py add       --dir DIR --zip FILE --url URL --name NAME [--channel stable|test] [--notes TEXT]
                        --roms v1,v2 [--backup-advised] [--kernel-release X] [--rom-abi MIN-MAX]
                        (one entry per model the zip's kupdate.prop names in models=, SM-G780G when absent)
  ota_list.py add-app   --dir DIR --apk FILE --url URL --version-code N --version-name X [--notes TEXT]
                        [--channel stable|test] [--min-rom-abi N]
  ota_list.py withdraw  --dir DIR --seq N          (withdraws a kernel: every entry for the same zip)
  ota_list.py withdraw-app --dir DIR               (withdraws the app entry)
  ota_list.py verify    --dir DIR

DIR holds updates.json and updates.json.sig. The private key is only read to sign (never copied); give it with
--key or S20FE_OTA_KEY, and the public key used to check the result with --pub or S20FE_OTA_PUB.
Every change bumps `serial` (the app refuses a list older than one it has seen) and re-signs.

The "app" record offers a new version of the Raito Kernel app itself:
  "app": {"version_code": 9, "version_name": "2.0.0", "url": "https://...", "sha256": "...", "size": 33246,
          "notes": "...", "channel": "stable", "min_rom_abi": 0, "withdrawn": false}
Older apps ignore it. The sha256 and size are computed from the APK file, never typed by hand.
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile

HEX64 = re.compile(r'^[0-9a-f]{64}$')


def keys(a):
    key = getattr(a, 'key', None) or os.environ.get('S20FE_OTA_KEY')
    pub = getattr(a, 'pub', None) or os.environ.get('S20FE_OTA_PUB')
    return key, pub


def load(d):
    p = os.path.join(d, 'updates.json')
    if not os.path.exists(p):
        return {'format': 1, 'serial': 0, 'kernels': []}
    with open(p, encoding='utf-8') as f:
        return json.load(f)


def check_struct(m):
    """Checks the structure of every entry. Exits on the first problem."""
    if m.get('format') != 1:
        sys.exit('unknown list format')
    seqs = [k['seq'] for k in m['kernels']]
    if len(seqs) != len(set(seqs)):
        sys.exit('duplicate seq')
    for k in m['kernels']:
        for f in ('seq', 'name', 'kernel_release', 'url', 'sha256', 'size', 'rom_abi_min', 'rom_abi_max'):
            if f not in k:
                sys.exit(f'kernel {k.get("seq")}: {f} is missing')
        if not k['url'].startswith('https://'):
            sys.exit(f'kernel {k["seq"]}: url is not https')
        if not HEX64.match(k['sha256']):
            sys.exit(f'kernel {k["seq"]}: sha256 is not 64 lower-case hex digits')
    a = m.get('app')
    if a is not None:
        for f in ('version_code', 'version_name', 'url', 'sha256', 'size'):
            if f not in a:
                sys.exit(f'app: {f} is missing')
        if not isinstance(a['version_code'], int) or a['version_code'] < 1:
            sys.exit('app: version_code must be a positive integer')
        if not a['url'].startswith('https://'):
            sys.exit('app: url is not https')
        if not HEX64.match(a['sha256']):
            sys.exit('app: sha256 is not 64 lower-case hex digits')
        if not isinstance(a['size'], int) or not 0 < a['size'] <= 64 << 20:
            sys.exit('app: size out of range')


def verify_sig(p, pub):
    if not pub:
        sys.exit('no public key: give --pub or set S20FE_OTA_PUB')
    r = subprocess.run(['openssl', 'dgst', '-sha256', '-verify', pub, '-signature', p + '.sig', p],
                       capture_output=True, text=True)
    if r.returncode != 0 or 'Verified OK' not in r.stdout:
        sys.exit('SIGNATURE NOT VERIFIED: ' + r.stdout + r.stderr)


def verify_list(d, pub):
    """Checks the signature with the public key and the structure of every entry. Exits on failure."""
    p = os.path.join(d, 'updates.json')
    verify_sig(p, pub)
    with open(p, encoding='utf-8') as f:
        m = json.load(f)
    check_struct(m)
    a = m.get('app')
    print(f"signature ok: serial {m['serial']}, {len(m['kernels'])} kernel entries"
          + (f", app {a['version_name']} ({a['version_code']})" if a else ', no app entry'))


def save(d, m, key, pub):
    """Validates, signs and verifies in temporary files, then replaces the published pair; on any failure the
    directory is left as it was."""
    if not key:
        sys.exit('no private key: give --key or set S20FE_OTA_KEY')
    m['serial'] = int(m.get('serial', 0)) + 1
    m['updated'] = datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
    check_struct(m)
    p = os.path.join(d, 'updates.json')
    tmp = p + '.new'
    with open(tmp, 'w', encoding='utf-8', newline='\n') as f:
        json.dump(m, f, indent=2, ensure_ascii=False)
        f.write('\n')
    try:
        subprocess.run(['openssl', 'dgst', '-sha256', '-sign', key, '-out', tmp + '.sig', tmp], check=True)
        verify_sig(tmp, pub)
    except BaseException:
        for x in (tmp, tmp + '.sig'):
            if os.path.exists(x):
                os.remove(x)
        raise
    os.replace(tmp + '.sig', p + '.sig')
    os.replace(tmp, p)
    verify_list(d, pub)


def zip_prop(z):
    with zipfile.ZipFile(z) as zf:
        if 'kupdate.prop' not in zf.namelist():
            return {}
        out = {}
        for line in zf.read('kupdate.prop').decode().splitlines():
            if '=' in line:
                k, v = line.split('=', 1)
                out[k] = v
        return out


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def cmd_add(a):
    key, pub = keys(a)
    m = load(a.dir)
    pr = zip_prop(a.zip)
    rel = a.kernel_release or pr.get('kernel_release')
    if not rel:
        sys.exit('kernel_release not found (no kupdate.prop in the zip); give --kernel-release')
    if a.rom_abi:
        lo, hi = (int(x) for x in a.rom_abi.split('-'))
    else:
        lo, hi = int(pr.get('rom_abi_min', 1)), int(pr.get('rom_abi_max', 1))
    roms = [r for r in (a.roms or '').split(',') if r.strip()]
    if not roms:
        # An entry without ROM versions matches every ROM, also future ones, and is offered until its
        # kernel_release is installed (a probe never is). Kernels are built for one ROM family.
        sys.exit('give --roms with the ROM versions this kernel is for (e.g. 3.2.1-2026.12.13)')
    # The zip names the models its kernel supports (models=, from 2026.12.14 on); older zips are for the
    # SM-G780G only. The app matches one bootloader prefix per entry (model_prefix), so each model gets its
    # own entry: apps of every version read them the same way. The zip's update-binary checks the model again.
    models = (pr.get('models') or pr.get('model_prefix') or 'G780G').split()
    for mo in models:
        if mo not in ('G780G', 'G781B', 'G7810', 'G781N'):
            sys.exit(f'the zip names an unknown model: {mo}')
    sha, size = sha256_of(a.zip), os.path.getsize(a.zip)
    seq = max([k['seq'] for k in m['kernels']] + [0])
    added = []
    for mo in models:
        seq += 1
        added.append({
            'seq': seq, 'name': a.name, 'channel': a.channel, 'kernel_release': rel,
            'url': a.url, 'sha256': sha, 'size': size,
            'model_prefix': mo,
            'rom_abi_min': lo, 'rom_abi_max': hi,
            'os_patch_level': pr.get('os_patch_level', ''),
            'notes': a.notes or '', 'backup_advised': bool(a.backup_advised), 'withdrawn': False,
            'roms': roms,
        })
    m['kernels'].extend(added)
    save(a.dir, m, key, pub)
    print(json.dumps(added, indent=2, ensure_ascii=False))


def cmd_add_app(a):
    key, pub = keys(a)
    m = load(a.dir)
    old = m.get('app')
    if old and not old.get('withdrawn') and a.version_code <= old['version_code']:
        sys.exit(f'version_code {a.version_code} is not newer than the listed {old["version_code"]}')
    app = {
        'version_code': a.version_code, 'version_name': a.version_name,
        'url': a.url, 'sha256': sha256_of(a.apk), 'size': os.path.getsize(a.apk),
        'notes': a.notes or '', 'channel': a.channel, 'min_rom_abi': a.min_rom_abi, 'withdrawn': False,
    }
    m['app'] = app
    save(a.dir, m, key, pub)
    print(json.dumps(app, indent=2, ensure_ascii=False))


def cmd_withdraw(a):
    key, pub = keys(a)
    m = load(a.dir)
    hit = [k for k in m['kernels'] if k['seq'] == a.seq]
    if not hit:
        sys.exit(f'seq {a.seq} not found')
    # One zip has one entry per model it supports; withdrawing it withdraws every entry for that zip.
    same = [k for k in m['kernels'] if k['sha256'] == hit[0]['sha256']]
    for k in same:
        k['withdrawn'] = True
    save(a.dir, m, key, pub)
    print('withdrawn: ' + ', '.join(f"seq {k['seq']} ({k.get('model_prefix', 'G780G')})" for k in same))


def cmd_withdraw_app(a):
    key, pub = keys(a)
    m = load(a.dir)
    if 'app' not in m:
        sys.exit('no app entry')
    m['app']['withdrawn'] = True
    save(a.dir, m, key, pub)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sp = ap.add_subparsers(dest='cmd', required=True)

    def common(p):
        p.add_argument('--dir', required=True)
        p.add_argument('--key'); p.add_argument('--pub')

    e = sp.add_parser('add'); common(e)
    e.add_argument('--zip', required=True); e.add_argument('--url', required=True); e.add_argument('--name', required=True)
    e.add_argument('--channel', default='stable', choices=['stable', 'test'])
    e.add_argument('--notes'); e.add_argument('--roms'); e.add_argument('--kernel-release')
    e.add_argument('--rom-abi'); e.add_argument('--backup-advised', action='store_true')
    e.set_defaults(fn=cmd_add)

    p = sp.add_parser('add-app'); common(p)
    p.add_argument('--apk', required=True); p.add_argument('--url', required=True)
    p.add_argument('--version-code', type=int, required=True); p.add_argument('--version-name', required=True)
    p.add_argument('--notes'); p.add_argument('--channel', default='stable', choices=['stable', 'test'])
    p.add_argument('--min-rom-abi', type=int, default=0)
    p.set_defaults(fn=cmd_add_app)

    w = sp.add_parser('withdraw'); common(w); w.add_argument('--seq', type=int, required=True)
    w.set_defaults(fn=cmd_withdraw)
    wa = sp.add_parser('withdraw-app'); common(wa); wa.set_defaults(fn=cmd_withdraw_app)

    v = sp.add_parser('verify'); common(v)
    v.set_defaults(fn=lambda a: verify_list(a.dir, keys(a)[1]))

    a = ap.parse_args()
    a.fn(a)


if __name__ == '__main__':
    main()
