#!/usr/bin/env python3
"""Keeps the signed list of releases (releases.json) that the Raito Kernel app updates a phone by.

  releases.py add-rom      --version 1.4.0 --models G780G,G781B --kernel 1.2.0 --app 2.5.0
                           --full S20FE.zip [--from 1.3.0=1.3.0-1.4.0.delta ...] [--needs recovery=1.1.0 ...]
  releases.py add-kernel   --version 1.2.0 --file KERNEL.zip --roms 1.3.0,1.4.0
  releases.py add-app      --version 2.5.0 --id VERSION_CODE --file APP.apk --models ... [--needs rom=1.0.0]
  releases.py add-recovery --version 1.1.0 --id ID --file RECOVERY.zip --models ...
  releases.py roms         --kernel 1.2.0 --add 1.4.1        a kernel that is for a later ROM too
  releases.py package      --rom 1.6.0 --from 1.4.1=FILE     one more way to a ROM, round a withdrawn one
  releases.py promote      KIND VERSION --tried G780G        from the test channel to everybody
  releases.py withdraw     KIND VERSION --why TEXT           no phone is given it from now on
  releases.py check                                          is the list sound, for every phone there can be
  releases.py split        FILE                              the pieces GitHub takes of a large file
  releases.py publish      --p256 KEY --ml-dsa KEY --p256-public PUB --ml-dsa-public PUB
  releases.py verify       --p256-public PUB --ml-dsa-public PUB

All take --dir DIR, where releases.draft.json is what the commands above change and releases.json, with
releases.json.p256 and releases.json.mldsa beside it, is what phones read. Only `publish` makes the second out of the
first: once the list is sound, and once every new file in it was read back whole from every place it is to be had from.
Each release goes to the test channel first, and to everybody once it ran on a phone.

--at URL (for the add commands and `package`) says where files are, one folder a place; at least two.
--full-at URL (for add-rom) says it for the whole ROM alone: one is enough, no phone downloads it.
A ROM's id is what the installed ROM calls itself (ro.unica.version), read from its zip.
A place that takes no file over 2 GB (github.com) has a large one in pieces, NAME.001 and on.
"""
import argparse
import copy
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from plan import CHANNELS, KINDS, by_id, by_version, number, offered, older, plan  # noqa: E402

MODELS = ('G780G', 'G781B', 'G7810', 'G781N')
FORMAT, KIND = 1, 'raito-releases'
DRAFT, LIST = 'releases.draft.json', 'releases.json'
# What a piece of a file holds, all but the last: GitHub takes no file of 2 GiB.
PIECE = 1900 << 20
# The cache partition has 583 MB, and the kernel's way back and logs are in it too.
CACHE_ROOM = 400 << 20
HEX64 = re.compile(r'[0-9a-f]{64}')
NAME = re.compile(r'[A-Za-z0-9][A-Za-z0-9._+-]{0,127}')
IDENT = re.compile(r'[\x21-\x7e]{1,128}')

FIELDS = {
    'rom': {'kernel', 'app', 'full', 'from'},
    'kernel': {'file', 'roms'},
    'app': {'file'},
    'recovery': {'file'},
}
EVERY = {'version', 'id', 'date', 'channel', 'models', 'needs', 'notes', 'tried'}
NEEDS = {'rom': {'recovery', 'app'}, 'kernel': set(), 'app': {'rom'}, 'recovery': set()}


class Wrong(Exception):
    """Something in the list is not as it has to be."""


def ensure(held, why):
    if not held:
        raise Wrong(why)


# ------------------------------------------------------------------ the list on its own

def once(pairs):
    out = dict(pairs)
    ensure(len(out) == len(pairs), 'the list names a field twice')
    return out


def read(path):
    with open(path, encoding='utf-8') as f:
        return json.load(f, object_pairs_hook=once)


def check_file(what, f):
    ensure(isinstance(f, dict) and set(f) == {'name', 'size', 'sha256', 'pieces', 'places'}, f'{what}: not a file')
    ensure(NAME.fullmatch(f['name']), f'{what}: {f["name"]!r} is no file name')
    ensure(type(f['size']) is int and f['size'] > 0, f'{what}: size')
    count = -(-f['size'] // PIECE)
    ensure(isinstance(f['pieces'], list) and len(f['pieces']) == count, f'{what}: has to have {count} pieces')
    ensure(all(isinstance(h, str) and HEX64.fullmatch(h) for h in f['pieces'] + [f['sha256']]), f'{what}: a SHA-256')
    ensure(count > 1 or f['pieces'][0] == f['sha256'], f'{what}: its one piece is not the file')
    ensure(isinstance(f['places'], list), f'{what}: places')
    hosts = set()
    for urls in f['places']:
        ensure(isinstance(urls, list) and len(urls) in (1, count), f'{what}: a place has it whole or in {count} pieces')
        for url in urls:
            u = urllib.parse.urlsplit(url)
            ensure(u.scheme == 'https' and u.hostname and not u.query and not u.fragment and not u.username,
                   f'{what}: {url}')
            hosts.add(u.hostname)
    # A file in pieces is a whole ROM: phones never download it, and few hosts take one.
    ensure(f['places'], f'{what}: is nowhere to be had from')
    ensure(count > 1 or len(f['places']) >= 2 and len(hosts) >= 2, f'{what}: has to be had from two hosts at least')


def files(m):
    """Every file the list names, with what it is."""
    for kind in KINDS:
        for r in m[kind]:
            what = f'{kind} {r["version"]}'
            if kind == 'rom':
                yield f'{what} whole', r['full']
                for start, f in r['from'].items():
                    yield f'{what} from {start}', f
            else:
                yield what, r['file']


def check_form(m):
    ensure(isinstance(m, dict) and set(m) == {'format', 'kind', 'serial', 'issued', *KINDS}, 'not a list of releases')
    ensure(m['format'] == FORMAT and m['kind'] == KIND, 'the list is of another format')
    ensure(type(m['serial']) is int and m['serial'] >= 0, 'serial')
    for kind in KINDS:
        ensure(isinstance(m[kind], list), kind)
        ids, last = set(), None
        for r in m[kind]:
            ensure(isinstance(r, dict) and isinstance(r.get('version'), str), f'{kind}: a release has no version')
            what = f'{kind} {r["version"]}'
            ensure(set(r) - {'withdrawn'} == EVERY | FIELDS[kind], f'{what}: fields')
            try:
                now = number(r['version'])
            except ValueError as e:
                raise Wrong(f'{kind}: {e}') from None
            ensure(last is None or last < now, f'{what}: does not come after the one before it')
            last = now
            ensure(isinstance(r['id'], str) and IDENT.fullmatch(r['id']), f'{what}: id')
            ensure(r['id'] not in ids, f'{what}: another release calls itself {r["id"]}')
            ids.add(r['id'])
            ensure(kind != 'app' or r['id'].isdigit(), f'{what}: the id is the version code')
            ensure(re.fullmatch(r'\d{4}-\d\d-\d\d', r['date']), f'{what}: date')
            ensure(r['channel'] in CHANNELS, f'{what}: channel')
            for f, all_of in (('models', MODELS), ('tried', MODELS)):
                v = r[f]
                ensure(isinstance(v, list) and len(set(v)) == len(v) and set(v) <= set(all_of), f'{what}: {f}')
            ensure(r['models'] and set(r['tried']) <= set(r['models']), f'{what}: models')
            ensure(r['channel'] == 'test' or r['tried'], f'{what}: is for everybody and was tried on no phone')
            ensure(isinstance(r['notes'], dict) and 'en' in r['notes']
                   and all(isinstance(t, str) and t.strip() for t in r['notes'].values()), f'{what}: notes, "en" at least')
            ensure('withdrawn' not in r or isinstance(r['withdrawn'], str) and r['withdrawn'].strip(), f'{what}: withdrawn')
            ensure(isinstance(r['needs'], dict) and set(r['needs']) <= NEEDS[kind], f'{what}: needs')
    codes = [int(r['id']) for r in m['app']]
    ensure(codes == sorted(set(codes)), 'app: the version codes do not go up with the versions')
    for kind in KINDS:
        for r in m[kind]:
            what = f'{kind} {r["version"]}'
            for other, version in r['needs'].items():
                ensure(by_version(m[other], version), f'{what}: needs {other} {version}, which is not in the list')
            if kind == 'rom':
                for other in ('kernel', 'app'):
                    has = by_version(m[other], r[other])
                    ensure(has, f'{what}: has {other} {r[other]}, which is not in the list')
                    ensure(r['channel'] == 'test' or has['channel'] == 'stable',
                           f'{what}: is for everybody, and its {other} {r[other]} is not')
                ensure(r['version'] in by_version(m['kernel'], r['kernel'])['roms'],
                       f'{what}: its own kernel {r["kernel"]} is not for it')
                for start in r['from']:
                    ensure(by_version(m['rom'], start) and older(start, r['version']), f'{what}: a package from {start}')
            if kind == 'kernel':
                ensure(isinstance(r['roms'], list) and len(set(r['roms'])) == len(r['roms']), f'{what}: roms')
                for rom in r['roms']:
                    ensure(by_version(m['rom'], rom), f'{what}: is for ROM {rom}, which is not in the list')
    known = {}
    for what, f in files(m):
        check_file(what, f)
        ensure(known.setdefault(f['name'], f) == f, f'{what}: two files are named {f["name"]}')
        ensure(what.endswith('whole') or what.startswith('recovery') or what.startswith('app')
               or f['size'] <= CACHE_ROOM, f'{what}: {f["size"]} bytes are more than the cache partition takes')


# ------------------------------------------------------------------ the list for every phone

def phones(m):
    """Every phone the list may be read on: each release of the ROM, with each kernel that is for it, each app that
    is not older than the ROM's own and each recovery."""
    for rom in m['rom']:
        kernels = [k['id'] for k in m['kernel'] if rom['version'] in k['roms']]
        apps = [a['id'] for a in m['app'] if not older(a['version'], rom['app'])
                and not ('rom' in a['needs'] and older(rom['version'], a['needs']['rom']))]
        for model in rom['models']:
            for channel in CHANNELS:
                for kernel in kernels + ['own']:
                    for app in apps:
                        for recovery in [None] + [r['id'] for r in m['recovery']]:
                            yield {'model': model, 'channel': channel, 'rom': rom['id'], 'kernel': kernel, 'app': app,
                                   'recovery': recovery, 'room': CACHE_ROOM}


def after(m, phone, step):
    """The phone once `step` is installed, by what the files do and not by what the plan says of them."""
    phone = dict(phone)
    kind = step['what']
    r = by_version(m[kind], step['version'])
    if kind == 'rom':
        old = by_id(m['rom'], phone['rom'])
        ensure(old['version'] == step['from'], f'a package from {step["from"]} on {old["version"]}')
        if old['kernel'] != r['kernel']:
            phone['kernel'] = by_version(m['kernel'], r['kernel'])['id']
        if older(by_id(m['app'], phone['app'])['version'], r['app']):
            phone['app'] = by_version(m['app'], r['app'])['id']
    phone[kind] = r['id']
    return phone


def check_phone(m, phone, plan):
    """Follow the plan of `phone` to its end, asking again after every restart as the app does."""
    who = ', '.join(f'{k} {v}' for k, v in phone.items() if k != 'room')
    start, seen = dict(phone), []
    for _ in range(4 * sum(len(m[k]) for k in KINDS) + 4):
        p = plan(m, phone)
        ensure(not p['problem'], f'{who}: {p["problem"]}: {p["detail"]}')
        if not p['rounds']:
            break
        whole = phone
        for steps in p['rounds']:
            ensure(steps and len({s['what'] for s in steps}) == 1, f'{who}: a round of {steps}')
            if steps[0]['what'] != 'app' and steps[0]['what'] != 'recovery':
                ensure(sum(s['size'] for s in steps) <= phone['room'], f'{who}: a round does not fit')
            for s in steps:
                whole = after(m, whole, s)
        for s in p['rounds'][0]:
            if s['what'] == 'rom':
                seen.append(s['version'])
            phone = after(m, phone, s)
        again = plan(m, phone)
        ensure(not again['problem'], f'{who}: {again["problem"]} on the way: {again["detail"]}')
        # What was said at the start is what comes: the rest of the plan is the plan of the phone as it is now, but
        # where a newer app or ROM opens something more.
        ensure(p['rounds'][0][0]['what'] in ('app', 'rom') or again['rounds'] == p['rounds'][1:],
               f'{who}: the plan changed on the way')
    else:
        raise Wrong(f'{who}: the updates never end')
    # The end is worked out here in another way than the plan's.
    here = by_id(m['rom'], start['rom'])
    ways = [r['version'] for r in offered(m['rom'], phone['model'], phone['channel']) if older(here['version'], r['version'])]
    ensure(seen == ways, f'{who}: went through {seen}, and there are {ways}')
    for kind in KINDS:
        if start[kind] in (None, 'own'):
            continue
        a, b = by_id(m[kind], start[kind]), by_id(m[kind], phone[kind])
        ensure(not older(b['version'], a['version']) or kind == 'kernel' and a.get('withdrawn'),
               f'{who}: {kind} goes back from {a["version"]} to {b["version"]}')
    rom = by_id(m['rom'], phone['rom'])
    fit = [k for k in offered(m['kernel'], phone['model'], phone['channel']) if rom['version'] in k['roms']]
    ensure(not fit or not older(by_id(m['kernel'], phone['kernel'])['version'], fit[-1]['version']),
           f'{who}: ends with kernel {phone["kernel"]}')


def check(m):
    check_form(m)
    # Many phones come to the same place on their way, and the plan from there is worked out once.
    plans = {}

    def once_each(m, phone):
        key = tuple(phone.values())
        if key not in plans:
            plans[key] = plan(m, phone)
        return plans[key]

    count = 0
    for phone in phones(m):
        check_phone(m, phone, once_each)
        count += 1
    return count


def check_step(old, new):
    """Whether `new` may follow the published `old`: what was said of a release once stays said."""
    ensure(new['serial'] == old['serial'], 'the draft was made from another list than the published one')
    for kind in KINDS:
        for r in old[kind]:
            what = f'{kind} {r["version"]}'
            now = by_version(new[kind], r['version'])
            ensure(now, f'{what} was published and is gone; withdraw it instead')
            for f in ('id', 'date', 'file', 'full', 'kernel', 'app'):
                ensure(r.get(f) == now.get(f), f'{what} was published with another {f}')
            for start, f in r.get('from', {}).items():
                ensure(now['from'].get(start) == f, f'{what} was published with another package from {start}')
            ensure(set(r.get('roms', [])) <= set(now.get('roms', [])), f'{what} is no longer for a ROM it was for')
            ensure(set(r['models']) <= set(now['models']), f'{what} is no longer for a model it was for')
            ensure('withdrawn' not in r or 'withdrawn' in now, f'{what} was withdrawn, and stays so')


# ------------------------------------------------------------------ files

def sums(chunks):
    """The size, SHA-256 and pieces' SHA-256 of a file read from `chunks`."""
    whole, piece, pieces, size, left = hashlib.sha256(), hashlib.sha256(), [], 0, PIECE
    for chunk in chunks:
        whole.update(chunk)
        size += len(chunk)
        while chunk:
            part = chunk[:left]
            piece.update(part)
            left -= len(part)
            chunk = chunk[len(part):]
            if not left:
                pieces.append(piece.hexdigest())
                piece, left = hashlib.sha256(), PIECE
    if left != PIECE:
        pieces.append(piece.hexdigest())
    return size, whole.hexdigest(), pieces


def chunks_of(f):
    return iter(lambda: f.read(1 << 20), b'')


def describe(path, places):
    name = os.path.basename(path)
    with open(path, 'rb') as f:
        size, sha256, pieces = sums(chunks_of(f))
    out = []
    for base in places:
        base = base.rstrip('/') + '/' + urllib.parse.quote(name)
        split = len(pieces) > 1 and urllib.parse.urlsplit(base).hostname == 'github.com'
        out.append([f'{base}.{i + 1:03}' for i in range(len(pieces))] if split else [base])
    f = {'name': name, 'size': size, 'sha256': sha256, 'pieces': pieces, 'places': out}
    check_file(name, f)
    return f


def fetch(urls):
    for url in urls:
        ask = urllib.request.Request(url, headers={'User-Agent': 'raito-releases', 'Accept-Encoding': 'identity'})
        with urllib.request.urlopen(ask, timeout=60) as r:
            yield from chunks_of(r)


def size_at(url):
    ask = urllib.request.Request(url, method='HEAD', headers={'User-Agent': 'raito-releases', 'Accept-Encoding': 'identity'})
    with urllib.request.urlopen(ask, timeout=60) as r:
        return int(r.headers.get('Content-Length', -1))


def still_there(what, f, size=size_at):
    for urls in f['places']:
        try:
            got = sum(size(url) for url in urls)
        except OSError as e:
            raise Wrong(f'{what}: {urls[0]}: {e}') from None
        ensure(got == f['size'], f'{what}: {urls[0]} has {got} bytes, not {f["size"]}')


def read_back(what, f, fetch=fetch):
    """Read `f` whole from every place it is to be had from."""
    for urls in f['places']:
        try:
            got = sums(fetch(urls))
        except OSError as e:
            raise Wrong(f'{what}: {urls[0]}: {e}') from None
        ensure(got == (f['size'], f['sha256'], f['pieces']), f'{what}: {urls[0]} gives another file')
        print(f'  {what}: whole at {urllib.parse.urlsplit(urls[0]).hostname}')


def check_delta(path, a, old, new):
    """A package has to be signed with the keys phones hold, whole, and lead from the one ROM to the other."""
    tool = [a.delta_tool]
    keys = ['--p256-public', a.p256_public, '--ml-dsa-public', a.ml_dsa_public]
    for args in (['verify', path, *keys], ['show', path]):
        r = subprocess.run(tool + args, capture_output=True, text=True, encoding='utf-8')
        ensure(r.returncode == 0, f'{path}: {r.stderr.strip()}')
    # A file may hold several packages, which the app puts together itself and has no use for here.
    ways = re.findall(r'^[0-9a-f]{64} for r8q: (\S+) becomes (\S+)$', r.stdout, re.M)
    ensure(ways == [(old['id'], new['id'])],
           f'{path} leads {", ".join(" to ".join(w) for w in ways) or "nowhere"}, not {old["id"]} to {new["id"]}')
    # The phone may have a newer kernel than either ROM, which only another kernel is to take the place of. Two builds
    # with one kernel still have different boot images where each was signed with a salt of its own.
    writes, other = bool(re.search(r'^  boot +\S+ MB, written whole$', r.stdout, re.M)), old['kernel'] != new['kernel']
    ensure(writes == other, f'{path} writes {"a" if writes else "no"} boot image, and the kernel goes from {old["kernel"]} to {new["kernel"]}')


# ------------------------------------------------------------------ signatures

def openssl(*args):
    r = subprocess.run(['openssl', *args], capture_output=True, text=True)
    return r.returncode == 0, (r.stdout + r.stderr).strip()


def sign(path, a):
    for args in (['dgst', '-sha256', '-sign', a.p256, '-out', path + '.p256', path],
                 ['pkeyutl', '-sign', '-rawin', '-inkey', a.ml_dsa, '-in', path, '-out', path + '.mldsa']):
        done, said = openssl(*args)
        ensure(done, f'openssl did not sign: {said}')


def verify(path, a):
    """Both signatures have to hold, as with the ROM packages."""
    for args in (['dgst', '-sha256', '-verify', a.p256_public, '-signature', path + '.p256', path],
                 ['pkeyutl', '-verify', '-rawin', '-pubin', '-inkey', a.ml_dsa_public, '-in', path,
                  '-sigfile', path + '.mldsa']):
        done, said = openssl(*args)
        ensure(done, f'{path} is not signed with these keys: {said}')


# ------------------------------------------------------------------ commands

def empty():
    return {'format': FORMAT, 'kind': KIND, 'serial': 0, 'issued': '', **{k: [] for k in KINDS}}


def write(path, m):
    with open(path + '.new', 'w', encoding='utf-8', newline='\n') as f:
        json.dump(m, f, indent=1, ensure_ascii=False)
        f.write('\n')
        f.flush()
        os.fsync(f.fileno())
    os.replace(path + '.new', path)


def pairs(given, what):
    out = {}
    for p in given or []:
        k, eq, v = p.partition('=')
        ensure(eq and k and v and k not in out, f'{what} {p!r}: NAME=VALUE, each name once')
        out[k] = v
    return out


def base_release(a, ident, models):
    notes = {}
    for lang, path in pairs(a.notes, '--notes').items():
        with open(path, encoding='utf-8') as f:
            notes[lang] = f.read().strip()
    return {'version': a.version, 'id': ident, 'date': a.date or datetime.date.today().isoformat(), 'channel': 'test',
            'models': models, 'needs': pairs(a.needs, '--needs'), 'notes': notes, 'tried': []}


def add(m, kind, r):
    ensure(not m[kind] or older(m[kind][-1]['version'], r['version']),
           f'{kind} {r["version"]} does not come after {m[kind][-1]["version"] if m[kind] else ""}')
    m[kind].append(r)


def told(path, entry):
    """The NAME=VALUE lines of a file in a zip."""
    with zipfile.ZipFile(path) as z:
        ensure(entry in z.namelist(), f'{path} has no {entry}')
        return dict(line.split('=', 1) for line in z.read(entry).decode().splitlines() if '=' in line)


def cmd_add_rom(m, a):
    info = told(a.full, 'build_info.txt')
    ensure(info.get('device') == 'r8q' and info.get('version'), f'{a.full} is no ROM for r8q')
    r = base_release(a, info['version'], a.models.split(','))
    r.update(kernel=a.kernel, app=a.app, full=describe(a.full, a.full_at or a.at), **{'from': {}})
    add(m, 'rom', r)
    kernel = by_version(m['kernel'], a.kernel)
    ensure(kernel, f'kernel {a.kernel} is not in the list')
    if a.version not in kernel['roms']:
        kernel['roms'].append(a.version)
    packages(m, r, a)


def packages(m, r, a):
    for start, path in pairs(a.package, '--from').items():
        old = by_version(m['rom'], start)
        ensure(old and start not in r['from'], f'--from {start}: no such release, or there is a package from it')
        check_delta(path, a, old, r)
        r['from'][start] = describe(path, a.at)


def cmd_package(m, a):
    r = by_version(m['rom'], a.rom)
    ensure(r, f'ROM {a.rom} is not in the list')
    packages(m, r, a)


def cmd_add_kernel(m, a):
    prop = told(a.file, 'kupdate.prop')
    r = base_release(a, prop['kernel_release'], (prop.get('models') or 'G780G').split())
    r.update(file=describe(a.file, a.at), roms=[v for v in a.roms.split(',') if v])
    add(m, 'kernel', r)


def cmd_add_whole(m, a):
    r = base_release(a, a.id, a.models.split(','))
    r['file'] = describe(a.file, a.at)
    add(m, a.cmd.removeprefix('add-'), r)


def cmd_roms(m, a):
    k = by_version(m['kernel'], a.kernel)
    ensure(k, f'kernel {a.kernel} is not in the list')
    k['roms'] = sorted({*k['roms'], *a.add.split(',')}, key=number)


def found(m, a):
    r = by_version(m[a.kind], a.version)
    ensure(r, f'{a.kind} {a.version} is not in the list')
    return r


def cmd_promote(m, a):
    r = found(m, a)
    r['tried'] = sorted({*r['tried'], *a.tried.split(',')})
    r['channel'] = 'stable'


def cmd_withdraw(m, a):
    found(m, a)['withdrawn'] = a.why


def cmd_split(a):
    size = os.path.getsize(a.file)
    ensure(size > PIECE, f'{a.file} goes whole')
    with open(a.file, 'rb') as f:
        for i in range(-(-size // PIECE)):
            left = PIECE
            with open(f'{a.file}.{i + 1:03}', 'xb') as out:
                while left and (chunk := f.read(min(left, 1 << 20))):
                    out.write(chunk)
                    left -= len(chunk)
            print(out.name)


def publish(a, m, fetch=fetch, size=size_at):
    path = os.path.join(a.dir, LIST)
    old = empty()
    if os.path.exists(path):
        verify(path, a)
        old = read(path)
    check_step(old, m)
    count = check(m)
    print(f'sound for {count} phones; reading the files back')
    # What was read back once is only looked for: the files of every release are hundreds of gigabytes.
    proven = [f for _, f in files(old)]
    for what, f in files(m):
        if f in proven:
            still_there(what, f, size)
        else:
            read_back(what, f, fetch)
    m = copy.deepcopy(m)
    m['serial'] += 1
    m['issued'] = datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
    # Signed and read again beside the published list, which stays as it is if anything fails.
    with tempfile.TemporaryDirectory(dir=a.dir) as t:
        new = os.path.join(t, LIST)
        write(new, m)
        sign(new, a)
        verify(new, a)
        ensure(read(new) == m, 'the list does not read back as it was written')
        for end in ('.p256', '.mldsa', ''):
            os.replace(new + end, path + end)
    write(os.path.join(a.dir, DRAFT), m)
    print(f'{path}: serial {m["serial"]}')


def parser():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='cmd', required=True)

    def command(name, fn, *groups):
        p = sub.add_parser(name)
        p.set_defaults(fn=fn, change='release' in groups or 'change' in groups)
        if name != 'split':
            p.add_argument('--dir', required=True)
        if 'release' in groups:
            p.add_argument('--version', required=True)
            p.add_argument('--date')
            p.add_argument('--notes', action='append', help='LANGUAGE=FILE, en at least')
            p.add_argument('--needs', action='append')
        if 'release' in groups or 'packages' in groups:
            p.add_argument('--at', action='append', required=True, help='the folder URL of one place the files are at')
        if 'packages' in groups:
            p.add_argument('--from', dest='package', action='append')
            p.add_argument('--delta-tool', default='skyward-delta')
        if 'packages' in groups or 'keys' in groups:
            p.add_argument('--p256-public', required='keys' in groups)
            p.add_argument('--ml-dsa-public', required='keys' in groups)
        return p

    p = command('add-rom', cmd_add_rom, 'release', 'packages')
    for f in ('--models', '--kernel', '--app', '--full'):
        p.add_argument(f, required=True)
    p.add_argument('--full-at', action='append', help='the folder URL of one place the whole ROM is at, if not as --at')
    p = command('add-kernel', cmd_add_kernel, 'release')
    p.add_argument('--file', required=True)
    p.add_argument('--roms', default='')
    for name in ('add-app', 'add-recovery'):
        p = command(name, cmd_add_whole, 'release')
        for f in ('--id', '--models', '--file'):
            p.add_argument(f, required=True)
    p = command('package', cmd_package, 'change', 'packages')
    p.add_argument('--rom', required=True)
    p = command('roms', cmd_roms, 'change')
    p.add_argument('--kernel', required=True)
    p.add_argument('--add', required=True)
    for name, fn, more in (('promote', cmd_promote, '--tried'), ('withdraw', cmd_withdraw, '--why')):
        p = command(name, fn, 'change')
        p.add_argument('kind', choices=KINDS)
        p.add_argument('version')
        p.add_argument(more, required=True)
    command('check', None)
    command('split', cmd_split).add_argument('file')
    p = command('publish', None, 'keys')
    p.add_argument('--p256', required=True)
    p.add_argument('--ml-dsa', required=True)
    command('verify', None, 'keys')
    return ap


def run(a):
    if a.cmd == 'split':
        return cmd_split(a)
    if a.cmd == 'verify':
        path = os.path.join(a.dir, LIST)
        verify(path, a)
        print(f'signed with these keys, and sound for {check(read(path))} phones')
        return None
    path = os.path.join(a.dir, DRAFT)
    m = read(path) if os.path.exists(path) else empty()
    if a.cmd == 'check':
        print(f'sound for {check(m)} phones')
    elif a.cmd == 'publish':
        publish(a, m)
    else:
        a.fn(m, a)
        write(path, m)
        # A draft may be half done, so what is still missing is said and not refused.
        try:
            print(f'the draft is sound for {check(m)} phones')
        except Wrong as e:
            print(f'the draft cannot be published yet: {e}')
    return None


def main():
    try:
        run(parser().parse_args())
    except (Wrong, OSError, ValueError) as e:
        sys.exit(f'ERROR: {e}')


if __name__ == '__main__':
    main()
