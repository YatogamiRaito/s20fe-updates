#!/usr/bin/env python3
"""Tests of tools/plan.py and tools/releases.py. Needs openssl 3.5.

  python3 tests/test_releases.py            runs them
  python3 tests/test_releases.py --cases    also writes tests/plan-cases.json, which the app's Plan.java is tested with
"""
import argparse
import contextlib
import copy
import hashlib
import io
import json
import os
import pathlib
import random
import subprocess
import sys
import tempfile
import unittest
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, '..', 'tools'))
import releases as rel  # noqa: E402
from plan import KINDS, by_version, number, plan  # noqa: E402

CASES = os.path.join(HERE, 'plan-cases.json')
MB = 1 << 20


def file(name, size=30 * MB):
    count = -(-size // rel.PIECE)
    h = [hashlib.sha256(f'{name} {i}'.encode()).hexdigest() for i in range(count)]
    whole = h[0] if count == 1 else hashlib.sha256(name.encode()).hexdigest()
    split = [f'https://github.com/x/{name}.{i + 1:03}' for i in range(count)] if count > 1 else [f'https://github.com/x/{name}']
    return {'name': name, 'size': size, 'sha256': whole, 'pieces': h, 'places': [[f'https://dl.example.org/{name}'], split]}


def release(kind, version, **more):
    r = {'version': version, 'id': f'{kind}-{version}', 'date': '2027-01-01', 'channel': 'stable', 'models': ['G780G', 'G781B'],
         'needs': {}, 'notes': {'en': 'x'}, 'tried': ['G780G']}
    if kind == 'app':
        a, b, c = number(version)
        r['id'] = str(a * 10000 + b * 100 + c)
    if kind != 'rom':
        r['file'] = file(f'{kind}-{version}')
    r.update(more)
    if r['channel'] == 'test' and 'tried' not in more:
        r['tried'] = []
    return r


def rom(version, starts, kernel='1.0.0', app='2.5.0', size=50 * MB, **more):
    return release('rom', version, kernel=kernel, app=app, full=file(f'rom-{version}.zip', 7_400_000_000),
                   **{'from': {s: file(f'{s}-{version}.delta', size) for s in starts}}, **more)


def listed(roms, kernels=None, apps=None, recoveries=None):
    m = rel.empty()
    m['rom'] = roms
    m['kernel'] = kernels or [release('kernel', '1.0.0', roms=[r['version'] for r in roms])]
    m['app'] = apps or [release('app', '2.5.0')]
    m['recovery'] = recoveries or [release('recovery', '1.0.0')]
    return m


def example():
    """The releases between 2 May and 2 October 2027."""
    return listed([rom('1.4.0', []), rom('1.4.1', ['1.4.0']), rom('1.5.0', ['1.4.1']), rom('1.6.0', ['1.5.0']), rom('1.7.0', ['1.6.0'])])


def phone(rom='1.4.0', **more):
    return {'model': 'G780G', 'channel': 'stable', 'rom': f'rom-{rom}', 'kernel': 'kernel-1.0.0', 'app': '20500',
            'recovery': 'recovery-1.0.0', 'room': rel.CACHE_ROOM, **more}


def way(p):
    return [[(s['what'], s.get('from'), s['version']) for s in r] for r in p['rounds']]


class Plans(unittest.TestCase):
    def test_every_release_is_gone_through_in_order(self):
        steps = [('rom', a, b) for a, b in (('1.4.0', '1.4.1'), ('1.4.1', '1.5.0'), ('1.5.0', '1.6.0'), ('1.6.0', '1.7.0'))]
        self.assertEqual(way(plan(example(), phone())), [steps])
        self.assertEqual(way(plan(example(), phone('1.6.0'))), [steps[3:]])
        self.assertEqual(plan(example(), phone('1.7.0')), {'rounds': [], 'problem': None, 'detail': None})

    def test_a_shorter_way_is_not_taken(self):
        m = example()
        m['rom'][4]['from']['1.4.0'] = file('short.delta')
        self.assertEqual(len(plan(m, phone())['rounds'][0]), 4)

    def test_a_missing_package_stops_all_of_the_rom(self):
        m = example()
        del m['rom'][3]['from']['1.5.0']
        p = plan(m, phone())
        self.assertEqual((p['rounds'], p['problem'], p['detail']), ([], 'gap', '1.5.0 -> 1.6.0'))

    def test_a_withdrawn_release_is_gone_round(self):
        m = example()
        by_version(m['rom'], '1.5.0')['withdrawn'] = 'the camera fails'
        self.assertEqual(plan(m, phone())['problem'], 'gap')
        by_version(m['rom'], '1.6.0')['from']['1.4.1'] = file('bridge.delta')
        self.assertEqual([s[2] for s in way(plan(m, phone()))[0]], ['1.4.1', '1.6.0', '1.7.0'])
        self.assertEqual([s[2] for s in way(plan(m, phone('1.5.0')))[0]], ['1.6.0', '1.7.0'], 'who has it goes on')
        rel.check(m)

    def test_packages_are_split_over_restarts_by_what_the_cache_partition_holds(self):
        m = example()
        for r in m['rom'][1:]:
            for f in r['from'].values():
                f['size'] = 180 * MB
        self.assertEqual([len(r) for r in plan(m, phone())['rounds']], [2, 2])
        self.assertEqual([len(r) for r in plan(m, phone(room=200 * MB))['rounds']], [1, 1, 1, 1])
        p = plan(m, phone(room=100 * MB))
        self.assertEqual((p['rounds'], p['problem']), ([], 'room'))

    def test_the_app_and_the_recovery_come_before_the_rom_and_the_kernel_after(self):
        roms = [rom('1.4.0', []), rom('1.4.1', ['1.4.0'], needs={'recovery': '1.1.0', 'app': '2.6.0'}, app='2.6.0')]
        m = listed(roms, [release('kernel', '1.0.0', roms=['1.4.0', '1.4.1']), release('kernel', '1.0.1', roms=['1.4.1'])],
                   [release('app', '2.5.0'), release('app', '2.6.0')], [release('recovery', '1.0.0'), release('recovery', '1.1.0')])
        full = [[('app', None, '2.6.0')], [('recovery', None, '1.1.0')], [('rom', '1.4.0', '1.4.1')], [('kernel', None, '1.0.1')]]
        self.assertEqual(way(plan(m, phone())), full)
        self.assertEqual(way(plan(m, phone(recovery=None))), full[:1] + full[2:], 'the app brings the installer along')
        rel.check(m)
        m['recovery'][1].update(channel='test', tried=[])
        p = plan(m, phone())
        self.assertEqual((way(p), p['problem']), (full[:1], 'needs'))
        with self.assertRaisesRegex(rel.Wrong, 'needs'):
            rel.check(m)

    def test_a_recovery_that_is_not_ours_is_left_alone(self):
        self.assertEqual(plan(example(), phone('1.7.0', recovery=None))['rounds'], [])
        self.assertEqual(plan(example(), phone(recovery=None)), plan(example(), phone()))
        self.assertEqual(plan(example(), phone(recovery='OrangeFox R12.0_3')), plan(example(), phone()))

    def test_the_stock_recovery_gets_nothing_but_the_app(self):
        m = listed([rom('1.4.0', []), rom('1.4.1', ['1.4.0'])], apps=[release('app', '2.5.0'), release('app', '2.6.0')])
        p = plan(m, phone(recovery=None, stock=True))
        self.assertEqual((way(p), p['problem']), ([[('app', None, '2.6.0')]], 'recovery'))

    def test_a_kernel_and_the_app_go_straight_to_the_newest(self):
        m = listed([rom('1.4.0', [])], [release('kernel', f'1.0.{i}', roms=['1.4.0']) for i in range(4)],
                   [release('app', f'2.5.{i}') for i in range(4)])
        self.assertEqual(way(plan(m, phone())), [[('app', None, '2.5.3')], [('kernel', None, '1.0.3')]])

    def test_a_withdrawn_kernel_goes_back(self):
        m = listed([rom('1.4.0', [])], [release('kernel', f'1.0.{i}', roms=['1.4.0']) for i in range(2)])
        m['kernel'][1]['withdrawn'] = 'no sound'
        p = plan(m, phone(kernel='kernel-1.0.1'))
        self.assertEqual(way(p), [[('kernel', None, '1.0.0')]])
        self.assertTrue(p['rounds'][0][0]['back'])
        rel.check(m)

    def test_a_kernel_of_another_rom_is_not_offered(self):
        m = listed([rom('1.4.0', [], '1.0.0')], [release('kernel', '1.0.0', roms=['1.4.0']), release('kernel', '1.0.1', roms=[])])
        self.assertEqual(plan(m, phone())['rounds'], [])

    def test_a_test_release_is_for_the_test_channel(self):
        m = example()
        m['rom'][4].update(channel='test', tried=[])
        self.assertEqual(way(plan(m, phone()))[0][-1][2], '1.6.0')
        self.assertEqual(way(plan(m, phone(channel='test')))[0][-1][2], '1.7.0')
        rel.check(m)

    def test_no_package_goes_on_a_rom_that_is_not_ours(self):
        p = plan(example(), phone(rom='own'))
        self.assertEqual((p['rounds'], p['problem'], p['detail']), ([], 'unknown-rom', '1.7.0'))

    def test_versions_are_numbers(self):
        m = listed([rom('1.9.0', []), rom('1.10.0', ['1.9.0'])])
        self.assertEqual(way(plan(m, phone('1.9.0')))[0][0][2], '1.10.0')
        self.assertEqual(plan(m, phone('1.10.0'))['rounds'], [])


class Lists(unittest.TestCase):
    def wrong(self, change, why, m=None):
        m = copy.deepcopy(m or example())
        change(m)
        with self.assertRaisesRegex(rel.Wrong, why):
            rel.check(m)

    def test_a_list_that_is_not_sound_is_refused(self):
        self.assertEqual(rel.check(example()), 5 * 2 * 2 * 2 * 2)
        last = lambda m: m['rom'][4]  # noqa: E731
        for change, why in [
            (lambda m: last(m)['from'].clear(), 'gap'),
            (lambda m: last(m).update(version='1.6.0'), 'does not come after'),
            (lambda m: last(m).update(version='1.7'), 'no version'),
            (lambda m: last(m).update(version='01.7.0'), 'no version'),
            (lambda m: last(m).update(id='rom-1.6.0'), 'another release'),
            (lambda m: last(m).update(tried=[]), 'tried on no phone'),
            (lambda m: last(m).update(models=['G780F']), 'models'),
            (lambda m: last(m).update(kernel='9.0.0'), 'not in the list'),
            (lambda m: last(m).update(extra=1), 'fields'),
            (lambda m: last(m).update(needs={'recovery': '9.0.0'}), 'not in the list'),
            (lambda m: last(m).update(needs={'kernel': '1.0.0'}), 'needs'),
            (lambda m: last(m).update(notes={'tr': 'x'}), 'notes'),
            (lambda m: last(m)['from'].update({'9.0.0': file('a')}), 'a package from'),
            (lambda m: last(m)['full']['places'].clear(), 'nowhere'),
            (lambda m: last(m)['from']['1.6.0']['places'].pop(), 'two hosts'),
            (lambda m: last(m)['from']['1.6.0'].update(places=[['https://dl.example.org/a'], ['https://dl.example.org/b']]), 'two hosts'),
            (lambda m: last(m)['full'].update(places=[['http://dl.example.org/a'], ['https://github.com/b']]), 'http:'),
            (lambda m: last(m)['full']['pieces'].pop(), 'pieces'),
            (lambda m: last(m)['from']['1.6.0'].update(size=0), 'size'),
            (lambda m: last(m)['from']['1.6.0'].update(size=500 * MB), 'cache partition'),
            (lambda m: last(m)['from']['1.6.0'].update(name='../a'), 'no file name'),
            (lambda m: last(m)['from']['1.6.0'].update(name='1.4.0-1.4.1.delta'), 'two files'),
            (lambda m: last(m)['from']['1.6.0'].update(sha256='A' * 64), 'SHA-256'),
            (lambda m: m['kernel'][0]['roms'].remove('1.7.0'), 'is not for it'),
            (lambda m: m['kernel'][0].update(channel='test', tried=[]), 'is for everybody, and its kernel'),
            (lambda m: m.update(serial=-1), 'serial'),
            (lambda m: m.update(kind='x'), 'another format'),
        ]:
            with self.subTest(why):
                self.wrong(change, why)

    def test_a_rom_that_takes_the_kernel_back_is_refused(self):
        m = listed([rom('1.4.0', []), rom('1.4.1', ['1.4.0'], '1.0.1')],
                   [release('kernel', '1.0.0', roms=['1.4.0']), release('kernel', '1.0.1', roms=['1.4.1']),
                    release('kernel', '1.0.2', roms=['1.4.0'])])
        self.wrong(lambda m: None, 'goes back from 1.0.2 to 1.0.1', m)
        m['kernel'][2]['roms'].append('1.4.1')
        rel.check(m)

    def test_a_plan_that_passes_a_release_over_is_noticed(self):
        self.addCleanup(setattr, rel, 'plan', rel.plan)

        def hasty(m, p):
            return plan({**m, 'rom': [r for r in m['rom'] if r['version'] != '1.5.0']}, p)
        rel.plan = hasty
        m = example()
        m['rom'][3]['from']['1.4.1'] = file('short')
        self.wrong(lambda m: None, "there are .*'1.5.0'", m)

    def test_who_is_on_a_test_release_is_not_left_there(self):
        m = listed([rom('1.4.0', []), rom('1.4.1', ['1.4.0'], channel='test'), rom('1.5.0', ['1.4.0'])])
        self.wrong(lambda m: None, 'gap', m)
        m['rom'][2]['from']['1.4.1'] = file('b')
        rel.check(m)

    def test_a_model_that_a_release_leaves_out_is_not_left_behind(self):
        m = listed([rom('1.4.0', []), rom('1.4.1', ['1.4.0'], models=['G781B'], tried=['G781B']), rom('1.5.0', ['1.4.1'])])
        self.wrong(lambda m: None, 'G780G.*gap', m)
        m['rom'][2]['from']['1.4.0'] = file('b')
        rel.check(m)

    def test_what_was_published_stays_as_it_was(self):
        old = example()
        rel.check_step(old, copy.deepcopy(old))
        for change, why in [
            (lambda m: m['rom'].pop(), 'is gone'),
            (lambda m: m['rom'][4].update(full=file('other')), 'another full'),
            (lambda m: m['rom'][4]['from'].update({'1.6.0': file('other')}), 'another package'),
            (lambda m: m['rom'][4]['from'].clear(), 'another package'),
            (lambda m: m['kernel'][0]['roms'].pop(), 'no longer for a ROM'),
            (lambda m: m.update(serial=3), 'another list'),
        ]:
            new = copy.deepcopy(old)
            change(new)
            with self.subTest(why), self.assertRaisesRegex(rel.Wrong, why):
                rel.check_step(old, new)
        old['rom'][1]['withdrawn'] = 'bad'
        with self.assertRaisesRegex(rel.Wrong, 'stays so'):
            rel.check_step(old, example())

    def test_a_field_told_twice_is_refused(self):
        with tempfile.TemporaryDirectory() as t:
            path = os.path.join(t, 'a')
            with open(path, 'w') as f:
                f.write('{"serial": 1, "serial": 2}')
            with self.assertRaisesRegex(rel.Wrong, 'twice'):
                rel.read(path)


def some_list(rnd):
    """A list made at random, with the packages every phone needs: sound, or refused for a reason of its own."""
    models = ['G780G', 'G781B']
    m = rel.empty()

    def rising(count):
        v, out = [1, 0, 0], []
        for _ in range(count):
            i = rnd.choice((0, 1, 1, 2, 2, 2))
            v = v[:i] + [v[i] + 1] + [0] * (2 - i)
            out.append('.'.join(map(str, v)))
        return out

    def fate(r):
        if rnd.random() < .2:
            r['withdrawn'] = 'x'
        return r

    m['app'] = [fate(release('app', v)) for v in rising(rnd.randint(1, 2))]
    m['recovery'] = [fate(release('recovery', v)) for v in rising(rnd.randint(1, 2))]
    versions = rising(rnd.randint(1, 5))
    kernels = rising(rnd.randint(1, 4))
    at = 0
    for v in versions:
        at = rnd.randint(at, len(kernels) - 1)
        chosen = rnd.choice((models, models, models[:1], models[1:]))
        m['rom'].append(fate(rom(v, [], kernels[at], rnd.choice(m['app'])['version'], models=chosen, tried=chosen,
                                 channel=rnd.choice(('stable', 'stable', 'test')))))
    for k in kernels:
        fit = [r['version'] for r in m['rom'] if r['kernel'] == k or rnd.random() < .5]
        m['kernel'].append(fate(release('kernel', k, roms=fit)))
    for i, r in enumerate(m['rom']):
        for channel in rel.CHANNELS:
            for model in r['models']:
                later = [x for x in rel.offered(m['rom'][i + 1:], model, channel)]
                if later and rnd.random() < .98:
                    later[0]['from'].setdefault(r['version'], file(f"{r['version']}-{later[0]['version']}", rnd.choice((40, 150, 390)) * MB))
    return m


class Random(unittest.TestCase):
    def test_no_list_that_is_let_through_fails_a_phone(self):
        """`check` follows every phone; here the end is held against what a person would say of it."""
        rnd = random.Random(1)
        sound = 0
        for _ in range(400):
            m = some_list(rnd)
            try:
                rel.check(m)
            except rel.Wrong:
                continue
            sound += 1
            for p in rnd.sample(list(rel.phones(m)), 5):
                got = [s for steps in plan(m, p)['rounds'] for s in steps]
                here = next(r for r in m['rom'] if r['id'] == p['rom'])['version']
                want = [r['version'] for r in m['rom'] if number(r['version']) > number(here) and p['model'] in r['models']
                        and 'withdrawn' not in r and (p['channel'] == 'test' or r['channel'] == 'stable')]
                self.assertEqual([s['version'] for s in got if s['what'] == 'rom'], want)
                self.assertEqual([s['from'] for s in got if s['what'] == 'rom'], ([here] + want)[:len(want)])
                for s in got:
                    self.assertNotIn('withdrawn', by_version(m[s['what']], s['version']), 'nothing withdrawn is installed')
        self.assertGreater(sound, 60)


class Tool(unittest.TestCase):
    """The commands, with keys made for this and files that are read back from memory."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.t = cls.tmp.name
        for who in 'ab':
            for name, algorithm in (('ec', ['EC', '-pkeyopt', 'ec_paramgen_curve:P-256']), ('ml', ['ML-DSA-87'])):
                key = cls.path(f'{who}-{name}.pem')
                subprocess.run(['openssl', 'genpkey', '-algorithm', *algorithm, '-out', key], check=True, capture_output=True)
                subprocess.run(['openssl', 'pkey', '-in', key, '-pubout', '-out', key[:-4] + '.pub'], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    @classmethod
    def path(cls, name, data=None):
        p = os.path.join(cls.t, name)
        if data is not None:
            with open(p, 'wb') as f:
                f.write(data)
        return p

    def published(self):
        return {p.name: p.read_bytes() for p in pathlib.Path(self.dir).iterdir() if p.name != rel.DRAFT}

    def run_tool(self, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            rel.run(rel.parser().parse_args([*args[:1], '--dir', self.dir, *args[1:]]))
        return out.getvalue()

    def setUp(self):
        d = tempfile.TemporaryDirectory(dir=self.t)
        self.addCleanup(d.cleanup)
        self.dir = d.name
        self.at = ['--at', 'https://dl.example.org/', '--at', 'https://github.com/x/releases/download/v1']
        self.notes = ['--notes', 'en=' + self.path('notes', b'First.\n')]
        self.check_delta = rel.check_delta
        self.addCleanup(setattr, rel, 'check_delta', rel.check_delta)
        rel.check_delta = lambda path, a, old, new: None

    def keys(self, who='a', private=True):
        k = ['--p256-public', self.path(f'{who}-ec.pub'), '--ml-dsa-public', self.path(f'{who}-ml.pub')]
        return k + ['--p256', self.path(f'{who}-ec.pem'), '--ml-dsa', self.path(f'{who}-ml.pem')] if private else k

    def publish(self, files, who='a', size=None):
        a = rel.parser().parse_args(['publish', '--dir', self.dir, *self.keys(who)])
        served = {}
        for path in files:
            with open(path, 'rb') as f:
                served[os.path.basename(path)] = f.read()
        self.fetched = []

        def fetch(urls):
            for url in urls:
                self.fetched.append(url)
                if url.rsplit('/', 1)[1] not in served:
                    raise OSError('404')
                yield served[url.rsplit('/', 1)[1]]
        with contextlib.redirect_stdout(io.StringIO()):
            rel.publish(a, rel.read(os.path.join(self.dir, rel.DRAFT)), fetch, size or (lambda url: len(served[url.rsplit('/', 1)[1]])))

    def rom_zip(self, version, device='r8q'):
        path = self.path(f'rom-{version}.zip')
        with zipfile.ZipFile(path, 'w') as z:
            z.writestr('build_info.txt', f'device={device}\nversion=Raito-{version}\n')
        return path

    def first(self):
        """A list with one of each, still of the test channel."""
        kernel = self.path('k100.zip')
        with zipfile.ZipFile(kernel, 'w') as z:
            z.writestr('kupdate.prop', 'kernel_release=4.19.325-a\nmodels=G780G G781B\n')
        app, recovery, full = self.path('app.apk', b'app'), self.path('recovery.zip', b'recovery'), self.rom_zip('1.0.0')
        both = ['--models', 'G780G,G781B']
        self.run_tool('add-kernel', '--version', '1.0.0', '--file', kernel, *self.at, *self.notes)
        self.run_tool('add-app', '--version', '2.5.0', '--id', '29', '--file', app, *both, *self.at, *self.notes)
        self.run_tool('add-recovery', '--version', '1.0.0', '--id', 'r1', '--file', recovery, *both, *self.at, *self.notes)
        said = self.run_tool('add-rom', '--version', '1.0.0', *both, '--kernel', '1.0.0', '--app', '2.5.0',
                             '--full', full, *self.at, *self.notes)
        self.assertIn('is sound', said)
        return [kernel, app, recovery, full]

    def test_from_an_empty_folder_to_an_update(self):
        files = self.first()
        self.publish(files)
        self.assertEqual(len(self.fetched), 8, 'every file from both places')
        self.assertIn('sound', self.run_tool('verify', *self.keys(private=False)))
        self.publish(files)
        self.assertEqual(self.fetched, [], 'what was read back once is not read again')
        with self.assertRaisesRegex(rel.Wrong, 'not 3|bytes'):
            self.publish(files, size=lambda url: 0)
        with self.assertRaisesRegex(rel.Wrong, 'not signed with these keys'):
            self.run_tool('verify', *self.keys('b', private=False))
        # The next ROM, first without the package that leads to it.
        full, delta = self.rom_zip('1.1.0'), self.path('100-110.delta', b'delta')
        rom2 = ['--version', '1.1.0', '--models', 'G780G,G781B', '--kernel', '1.0.0', '--app', '2.5.0']
        self.assertIn('cannot be published yet', self.run_tool('add-rom', *rom2, '--full', full, *self.at, *self.notes))
        before = self.published()
        with self.assertRaisesRegex(rel.Wrong, 'gap'):
            self.publish(files + [full])
        self.assertIn('is sound', self.run_tool('package', '--rom', '1.1.0', '--from', f'1.0.0={delta}', *self.at))
        with self.assertRaisesRegex(rel.Wrong, '404'):
            self.publish(files + [full])
        self.path('100-110.delta', b'Delta')
        with self.assertRaisesRegex(rel.Wrong, 'another file'):
            self.publish(files + [full, delta])
        self.assertEqual(before, self.published(), 'phones read what they read')
        self.path('100-110.delta', b'delta')
        self.publish(files + [full, delta])
        for kind, version in (('kernel', '1.0.0'), ('app', '2.5.0'), ('recovery', '1.0.0'), ('rom', '1.0.0'), ('rom', '1.1.0')):
            self.run_tool('promote', kind, version, '--tried', 'G780G')
        self.publish(files + [full, delta])
        m = rel.read(os.path.join(self.dir, rel.LIST))
        self.assertEqual(m['serial'], 4)
        p = plan(m, {'model': 'G781B', 'channel': 'stable', 'rom': 'Raito-1.0.0', 'kernel': '4.19.325-a', 'app': '29', 'recovery': 'r1',
                     'room': rel.CACHE_ROOM})
        self.assertEqual(way(p), [[('rom', '1.0.0', '1.1.0')]])
        self.assertIn('is sound', self.run_tool('withdraw', 'rom', '1.1.0', '--why', 'no sound'))

    def test_what_was_published_cannot_be_published_anew_as_something_else(self):
        files = self.first()
        self.publish(files)
        path = os.path.join(self.dir, rel.DRAFT)
        m = rel.read(path)
        m['app'][0]['file'] = rel.describe(self.path('app.apk', b'another app'), [self.at[1], self.at[3]])
        rel.write(path, m)
        with self.assertRaisesRegex(rel.Wrong, 'app 2.5.0 was published with another file'):
            self.publish(files)

    def test_a_rom_of_another_phone_is_refused(self):
        self.first()
        with self.assertRaisesRegex(rel.Wrong, 'no ROM for r8q'):
            self.run_tool('add-rom', '--version', '1.1.0', '--models', 'G780G', '--kernel', '1.0.0', '--app', '2.5.0',
                          '--full', self.rom_zip('1.1.0', 'r9q'), *self.at, *self.notes)

    def test_a_package_has_to_be_signed_whole_and_between_the_two_roms(self):
        rom = lambda i, kernel='1.0.0': {'id': i, 'kernel': kernel}  # noqa: E731
        a = argparse.Namespace(delta_tool='x', p256_public='p', ml_dsa_public='m')
        said = [0, 0]
        self.addCleanup(setattr, rel.subprocess, 'run', subprocess.run)
        rel.subprocess.run = lambda args, **_: subprocess.CompletedProcess(
            args, said[args[1] == 'show'], f'{"a" * 64} for r8q: one becomes two\n  system\n', 'refused')
        self.check_delta('d', a, rom('one'), rom('two'))
        for old, new in (('two', 'one'), ('one', 'three')):
            with self.assertRaisesRegex(rel.Wrong, 'leads one to two'):
                self.check_delta('d', a, rom(old), rom(new))
        whole = rel.subprocess.run
        boot = '  boot        67.1 MB, written whole\n'
        rel.subprocess.run = lambda args, **_: subprocess.CompletedProcess(args, 0, whole(args).stdout + boot, '')
        self.check_delta('d', a, rom('one'), rom('two', '1.0.1'))
        with self.assertRaisesRegex(rel.Wrong, 'writes a boot image'):
            self.check_delta('d', a, rom('one'), rom('two'))
        rel.subprocess.run = whole
        with self.assertRaisesRegex(rel.Wrong, 'writes no boot image'):
            self.check_delta('d', a, rom('one'), rom('two', '1.0.1'))
        rel.subprocess.run = lambda args, **_: subprocess.CompletedProcess(args, 0, whole(args).stdout * 2, '')
        with self.assertRaisesRegex(rel.Wrong, 'one to two, one to two'):
            self.check_delta('d', a, rom('one'), rom('two'))
        rel.subprocess.run = whole
        said[0] = 1
        with self.assertRaisesRegex(rel.Wrong, 'refused'):
            self.check_delta('d', a, rom('one'), rom('two'))

    def test_one_good_signature_of_the_two_is_none(self):
        files = self.first()
        for wrong in (['--p256', self.path('b-ec.pem')], ['--ml-dsa', self.path('b-ml.pem')]):
            a = rel.parser().parse_args(['publish', '--dir', self.dir, *self.keys(), *wrong])
            path = self.path('signed', b'{}')
            rel.sign(path, a)
            with self.assertRaisesRegex(rel.Wrong, 'not signed with these keys'):
                rel.verify(path, a)
        self.publish(files)
        path = os.path.join(self.dir, rel.LIST)
        self.path(path, self.published()[rel.LIST].replace(b'"serial": 1', b'"serial": 9'))
        with self.assertRaisesRegex(rel.Wrong, 'not signed with these keys'):
            self.run_tool('verify', *self.keys(private=False))
        with self.assertRaisesRegex(rel.Wrong, 'not signed with these keys'):
            self.publish(files)

    def test_a_large_file_is_told_apart_piece_by_piece(self):
        self.addCleanup(setattr, rel, 'PIECE', rel.PIECE)
        rel.PIECE = 1000
        data = bytes(random.Random(2).randbytes(2500))
        path = self.path('large.zip', data)
        f = rel.describe(path, [self.at[1], self.at[3]])
        self.assertEqual(f['places'][1][2], 'https://github.com/x/releases/download/v1/large.zip.003')
        self.assertEqual(f['pieces'], [hashlib.sha256(data[i:i + 1000]).hexdigest() for i in (0, 1000, 2000)])
        with contextlib.redirect_stdout(io.StringIO()):
            rel.cmd_split(argparse.Namespace(file=path))
        parts = [pathlib.Path(f'{path}.00{i}').read_bytes() for i in (1, 2, 3)]
        self.assertEqual((b''.join(parts), [len(p) for p in parts]), (data, [1000, 1000, 500]))
        for step in (1, 7, 999, 1000, 1001, 5000):
            self.assertEqual(rel.sums(data[i:i + step] for i in range(0, len(data), step)), (2500, f['sha256'], f['pieces']))


def cases():
    """Lists and phones with the plan of each: what Plan.java has to answer, too."""
    rnd = random.Random(7)
    out = []
    for i in range(120):
        m = example() if i == 0 else some_list(rnd)
        lean = {k: [{f: v for f, v in r.items() if f in ('version', 'id', 'channel', 'models', 'needs', 'withdrawn', 'kernel', 'app', 'roms')}
                    | ({'file': {f: r['file'][f] for f in ('size', 'sha256')}} if 'file' in r else {})
                    | ({'from': {s: {f: d[f] for f in ('size', 'sha256')} for s, d in r['from'].items()}} if 'from' in r else {})
                    for r in m[k]] for k in KINDS}
        for a, r in enumerate(lean['rom']):
            if rnd.random() < .3:
                r['needs'] = {rnd.choice(('app', 'recovery')): None}
                r['needs'] = {k: rnd.choice(lean[k])['version'] for k in r['needs']}
        asked = rnd.sample(list(rel.phones(m)), 6)
        for p in asked[:2]:
            p['room'] = rnd.choice((30, 45, 200, 400)) * MB
        asked[2]['rom'] = 'own'
        if i % 4 == 1:
            asked[3].update(recovery=None, stock=True)
        out.append({'list': lean, 'phones': [{'phone': p, 'plan': plan(lean, p)} for p in asked]})
    return out


class Shared(unittest.TestCase):
    def test_the_cases_the_app_is_tested_with_are_of_this_plan(self):
        with open(CASES, encoding='utf-8') as f:
            self.assertEqual(json.load(f), cases(), 'run with --cases')


if __name__ == '__main__':
    if '--cases' in sys.argv:
        sys.argv.remove('--cases')
        with open(CASES, 'w', encoding='utf-8', newline='\n') as f:
            json.dump(cases(), f, separators=(',', ':'))
            f.write('\n')
    unittest.main()
