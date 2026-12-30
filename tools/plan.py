"""What a phone installs next: the rules the Raito Kernel app follows, and the publishing tool holds every list against.

A list (releases.json) names every release of the four things a phone runs: "rom", "kernel", "app" and "recovery".
Versions are three numbers (1.4.2) and are compared as numbers; dates only say when.

* The ROM goes through every release between the installed one and the newest, in order, each with the package made
  from the one before. None is passed over but one that was withdrawn, or is of a channel or for a model the phone is
  not on. Where one package of the way is missing, nothing of the ROM is installed.
* A kernel, the app and the recovery come whole, so the newest holds all before it and is installed at once.
* Only our own recovery installs a ROM's packages as they are. Any other that runs install zips (OrangeFox, TWRP) stays
  what it is: the app wraps them in a zip with the program that installs them. The stock recovery runs no zip of ours.
* Nothing goes back to an older version, but a kernel that was withdrawn and has no newer one.

app/src/.../Plan.java holds the same rules; tests/plan-cases.json is what both have to answer.
"""
import functools
import re

KINDS = ('rom', 'kernel', 'app', 'recovery')
CHANNELS = ('stable', 'test')
VERSION = re.compile(r'(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,3})')


@functools.lru_cache(maxsize=None)
def number(version):
    m = VERSION.fullmatch(version)
    if not m:
        raise ValueError(f'{version!r} is no version: three numbers, such as 1.4.2')
    return tuple(int(x) for x in m.groups())


def older(a, b):
    return number(a) < number(b)


def offered(releases, model, channel):
    """The releases a phone may be given, oldest first."""
    return [r for r in releases if not r.get('withdrawn') and model in r['models']
            and (r['channel'] == 'stable' or channel == 'test')]


def by_id(releases, ident):
    """The release that calls itself `ident` on a phone, whatever became of it since."""
    return next((r for r in releases if r['id'] == ident), None)


def by_version(releases, version):
    return next((r for r in releases if r['version'] == version), None)


def step(what, release, file, start=None):
    s = {'what': what, 'version': release['version'], 'sha256': file['sha256'], 'size': file['size']}
    if start:
        s['from'] = start
    return s


def plan(m, phone):
    """What the phone installs, as rounds: each round is installed by one restart (the app's by none).

    phone: model (G780G), channel, rom, kernel, app and recovery as they call themselves (the recovery's may be None:
    not ours, or not known), room: the bytes the cache partition has for packages, stock: whether the recovery is
    known to be Samsung's (left out: it is not).
    Gives {'rounds': [[step, ...], ...], 'problem': None or a word, 'detail': what the word is about}. With a
    problem the ROM stays as it is; the other rounds are still good.
    """
    model, channel = phone['model'], phone['channel']
    out = {'rounds': [], 'problem': None, 'detail': None}

    def problem(word, detail):
        out['problem'], out['detail'] = word, detail

    can = {kind: offered(m[kind], model, channel) for kind in KINDS}
    here = by_id(m['rom'], phone['rom'])

    # 1. The app comes first: it is what reads the list and does the rest.
    app = by_id(m['app'], phone['app'])
    new = [r for r in can['app'] if 'rom' not in r['needs'] or here and not older(here['version'], r['needs']['rom'])]
    if app and new and older(app['version'], new[-1]['version']):
        app = new[-1]
        out['rounds'].append([step('app', app, app['file'])])

    if phone.get('stock'):
        problem('recovery', 'the stock recovery installs nothing of ours')
        return out

    if not here:
        # Not a release of ours, or changed: no package fits it, and only the whole ROM does.
        problem('unknown-rom', can['rom'][-1]['version'] if can['rom'] else None)
        return out

    # 2. The way through the ROM's releases.
    way, at = [], here
    for r in can['rom']:
        if not older(here['version'], r['version']):
            continue
        if at['version'] not in r['from']:
            problem('gap', f"{at['version']} -> {r['version']}")
            way = []
            break
        way.append((at, r))
        at = r

    # 3. The recovery installs what follows, so ours is brought up first. Any other is left alone.
    recovery = by_id(m['recovery'], phone['recovery']) if phone['recovery'] else None
    want = can['recovery'][-1] if can['recovery'] else None
    if want and recovery and older(recovery['version'], want['version']):
        recovery = want
        out['rounds'].append([step('recovery', want, want['file'])])

    for a, r in way:
        for kind, have in (('recovery', recovery), ('app', app)):
            need = r['needs'].get(kind)
            if kind == 'recovery' and not have:
                continue
            if need and (not have or older(have['version'], need)):
                problem('needs', f"{r['version']} needs {kind} {need}")
        big = r['from'][a['version']]['size']
        if not out['problem'] and big > phone['room']:
            problem('room', f"{r['version']} takes {big} bytes")
    if out['problem']:
        way = []

    # 4. As many packages to a restart as the cache partition holds.
    room = 0
    kernel = by_id(m['kernel'], phone['kernel'])
    for a, b in way:
        file = b['from'][a['version']]
        if file['size'] > room:
            out['rounds'].append([])
            room = phone['room']
        out['rounds'][-1].append(step('rom', b, file, a['version']))
        room -= file['size']
        # A package writes the kernel only where the two ROMs have different ones.
        if a['kernel'] != b['kernel']:
            kernel = by_version(m['kernel'], b['kernel'])

    # 5. The newest kernel for the ROM the phone then has.
    rom = way[-1][1] if way else here
    fit = [r for r in can['kernel'] if rom['version'] in r['roms']]
    if fit and (not kernel or older(kernel['version'], fit[-1]['version']) or kernel.get('withdrawn')) \
            and fit[-1] is not kernel:
        s = step('kernel', fit[-1], fit[-1]['file'])
        if s['size'] > phone['room']:
            if not out['problem']:
                problem('room', f"kernel {s['version']} takes {s['size']} bytes")
        else:
            if kernel and older(fit[-1]['version'], kernel['version']):
                s['back'] = True
            out['rounds'].append([s])
    return out
