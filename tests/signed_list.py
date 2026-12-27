#!/usr/bin/env python3
"""Makes what ReleasesTest reads: a signed list with one ROM update in it, and signed ones that are of another form."""
import argparse
import copy
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import test_releases as t  # noqa: E402

d = sys.argv[1]
a = argparse.Namespace(dir=os.path.join(d, 'list'), **{f'{k}{end}': os.path.join(d, f'{f}.{e}')
                       for k, f in (('p256', 'ec'), ('ml_dsa', 'ml')) for end, e in (('', 'pem'), ('_public', 'pub'))})
os.mkdir(a.dir)
m = t.listed([t.rom('1.0.0', []), t.rom('1.1.0', ['1.0.0'])], apps=[t.release('app', '2.5.0', id='29')],
             kernels=[t.release('kernel', '1.0.0', id='4.19-a', roms=['1.0.0', '1.1.0'])], recoveries=[t.release('recovery', '1.0.0', id='r1')])
for r in m['rom']:
    r['id'] = 'R-' + r['version']


class Same:
    """Every file reads back as the list has it: these are only told of."""
    def __eq__(self, _):
        return True


t.rel.sums = lambda _: Same()
t.rel.publish(a, m, lambda urls: [])
good = t.rel.read(os.path.join(a.dir, t.rel.LIST))
bad = [
    lambda m: m.update(format=2),
    lambda m: m.pop('kernel'),
    lambda m: m.update(serial='1'),
    lambda m: m['rom'].reverse(),
    lambda m: m['rom'][1].update(version='1.1'),
    lambda m: m['rom'][1].update(id='R-1.0.0'),
    lambda m: m['rom'][1].pop('from'),
    lambda m: m['rom'][1]['from'].update({'1.0.0': None}),
    lambda m: m['rom'][1]['from']['1.0.0'].update(size=0),
    lambda m: m['rom'][1]['from']['1.0.0'].update(name='../a'),
    lambda m: m['rom'][1]['from']['1.0.0'].update(places=[['http://example.org/a']]),
    lambda m: m['kernel'][0].update(roms='1.0.0'),
    lambda m: m['app'][0].update(needs={'rom': 1}),
    lambda m: m['recovery'][0]['file'].update(sha256='x'),
]
for i, change in enumerate(bad):
    x = copy.deepcopy(good)
    change(x)
    path = os.path.join(d, f'bad{i}')
    with open(path, 'w', encoding='utf-8') as f:
        json.dump(x, f)
    t.rel.sign(path, a)
