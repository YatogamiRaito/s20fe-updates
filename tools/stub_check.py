#!/usr/bin/env python3
"""Checks that every Android framework class, method and field an APK uses really exists on the target system.

The app is compiled against the SDK's android.jar, which describes stock Android; a ROM can differ. (Until 2.1.6 it
was compiled against hand-written stubs, and one in the wrong package made 2.1.2-2.1.5 unable to update themselves.)
This tool reads the APK's dex and the framework jars of the system image and reports every android.* / dalvik.*
reference that does not resolve. Reflection (hidden APIs) is not visible here: the app's System check page covers it.

  stub_check.py <app.apk> <dir with the system's framework *.jar files>
Exit status 1 if anything is missing. java.* and javax.* come from the ART module and are not checked.
"""
import struct, sys, zipfile, os

CHECKED = ('Landroid/', 'Ldalvik/')


def uleb(b, o):
    r = s = 0
    while True:
        x = b[o]; o += 1
        r |= (x & 0x7f) << s
        if x < 0x80:
            return r, o
        s += 7


class Dex:
    def __init__(self, b):
        self.b = b
        u = lambda o: struct.unpack_from('<I', b, o)[0]
        n_str, o_str, n_type, o_type, n_proto, o_proto, n_field, o_field, n_meth, o_meth, n_cls, o_cls = \
            [u(0x38 + 4 * i) for i in range(12)]
        self.strings = []
        for i in range(n_str):
            off = u(o_str + 4 * i)
            _, off = uleb(b, off)
            end = b.index(0, off)
            self.strings.append(b[off:end].decode('utf-8', 'replace'))
        self.types = [self.strings[u(o_type + 4 * i)] for i in range(n_type)]
        self.protos = []
        for i in range(n_proto):
            _, ret, poff = struct.unpack_from('<III', b, o_proto + 12 * i)
            params = []
            if poff:
                for j in range(u(poff)):
                    params.append(self.types[struct.unpack_from('<H', b, poff + 4 + 2 * j)[0]])
            self.protos.append('(' + ''.join(params) + ')' + self.types[ret])
        self.fields = [(self.types[c], self.strings[n], self.types[t])
                       for c, t, n in (struct.unpack_from('<HHI', b, o_field + 8 * i) for i in range(n_field))]
        self.methods = [(self.types[c], self.strings[n] + self.protos[p])
                        for c, p, n in (struct.unpack_from('<HHI', b, o_meth + 8 * i) for i in range(n_meth))]
        self.classes = {}
        for i in range(n_cls):
            cidx, _, sup, ioff, _, _, data, _ = struct.unpack_from('<IIIIIIII', b, o_cls + 32 * i)
            name = self.types[cidx]
            ifs = []
            if ioff:
                ifs = [self.types[struct.unpack_from('<H', b, ioff + 4 + 2 * j)[0]] for j in range(u(ioff))]
            meths, flds = set(), set()
            if data:
                o = data
                sf, o = uleb(b, o); inf, o = uleb(b, o); dm, o = uleb(b, o); vm, o = uleb(b, o)
                for count, kind in ((sf, 'f'), (inf, 'f'), (dm, 'm'), (vm, 'm')):
                    idx = 0
                    for _ in range(count):
                        d, o = uleb(b, o); idx += d
                        _, o = uleb(b, o)
                        if kind == 'm':
                            _, o = uleb(b, o)
                            meths.add(self.methods[idx][1])
                        else:
                            flds.add(self.fields[idx][1])
            self.classes[name] = (self.types[sup] if sup != 0xffffffff else None, ifs, meths, flds)


def dexes(path):
    with zipfile.ZipFile(path) as z:
        for n in z.namelist():
            if n.startswith('classes') and n.endswith('.dex'):
                yield Dex(z.read(n))


def main():
    apk, fwdir = sys.argv[1], sys.argv[2]
    fw = {}
    for j in sorted(os.listdir(fwdir)):
        if j.endswith('.jar'):
            try:
                for d in dexes(os.path.join(fwdir, j)):
                    fw.update(d.classes)
            except zipfile.BadZipFile:
                pass

    def find(cls, member, kind, seen=None):
        seen = seen or set()
        if cls in seen:
            return False
        seen.add(cls)
        c = fw.get(cls)
        if c is None:
            return not cls.startswith(CHECKED)      # java.* / javax.*: not checked
        if member in (c[2] if kind == 'm' else c[3]):
            return True
        return any(find(x, member, kind, seen) for x in ([c[0]] if c[0] else []) + c[1])

    missing = []
    app = list(dexes(apk))
    own = set().union(*(d.classes for d in app))
    for d in app:
        for t in d.types:
            base = t.lstrip('[')
            if base.startswith('Ldalvik/annotation/'):
                continue                            # dex system annotations, not runtime classes
            if base.startswith(CHECKED) and base not in own and base not in fw:
                missing.append(f'class   {base}')
        for cls, sig in d.methods:
            if cls.lstrip('[').startswith(CHECKED) and cls not in own and cls in fw and not find(cls, sig, 'm'):
                missing.append(f'method  {cls}->{sig}')
        for cls, name, typ in d.fields:
            if cls.startswith(CHECKED) and cls not in own and cls in fw and not find(cls, name, 'f'):
                missing.append(f'field   {cls}->{name}:{typ}')
    missing = sorted(set(missing))
    print(f'{len(fw)} framework classes; {sum(len(d.methods) for d in app)} method and '
          f'{sum(len(d.fields) for d in app)} field references in the app')
    for m in missing:
        print('MISSING', m)
    print('OK: every android.* / dalvik.* reference resolves' if not missing else f'{len(missing)} missing')
    sys.exit(1 if missing else 0)


main()
