#!/usr/bin/env python3
"""Every language has every text of the app, with the same places for values in it, and every text is used."""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

APP = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app')


def texts(path):
    all_of = [(e.get('name'), ''.join(e.itertext())) for e in ET.parse(path).getroot().iter('string')]
    assert len(dict(all_of)) == len(all_of), f'{path}: a text twice'
    return dict(all_of)


def places(text):
    return sorted(re.findall(r'%(?:\d\$)?[a-z%]', text))


base, wrong = texts(os.path.join(APP, 'res/values/strings.xml')), []
languages = sorted(glob.glob(os.path.join(APP, 'res/values-*/strings.xml')))
for path in languages:
    here, name = texts(path), os.path.basename(os.path.dirname(path))
    wrong += [f'{name}: no {k}' for k in base.keys() - here.keys()] + [f'{name}: {k} is not in English' for k in here.keys() - base.keys()]
    wrong += [f'{name}: {k} has other places for values' for k in base.keys() & here.keys() if places(base[k]) != places(here[k])]
    wrong += [f"{name}: {k} has a ' without \\" for k, t in here.items() if re.search(r"(?<!\\)'", t)]
code = ''.join(open(f, encoding='utf-8').read() for f in glob.glob(os.path.join(APP, 'src/**/*.java'), recursive=True) + [os.path.join(APP, 'AndroidManifest.xml')])
wrong += [f'{k} is used nowhere' for k in base if not re.search(rf'(R\.string\.|@string/){k}\b', code)]
print('\n'.join(f'FAIL  {w}' for w in wrong) or f'PASS  {len(base)} texts in {len(languages) + 1} languages')
sys.exit(bool(wrong) or len(languages) != 17)
