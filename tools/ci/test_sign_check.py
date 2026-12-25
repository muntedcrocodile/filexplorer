# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run the sign job's own "Check the unsigned APK" script, with the real aapt and aapt2.

testdata/release-manifest.bin is the AndroidManifest.xml of a release build of version 0.2.0.
Needs ANDROID_HOME with build-tools 36.0.0, the version that the job downloads.
"""
import hashlib
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import textwrap
import unittest
import zipfile

from test_workflow import MAIN, jobs, scripts, steps, top_level

TOOLS = Path(os.environ.get('ANDROID_HOME', '/missing')) / 'build-tools/36.0.0'
RELEASE = Path(__file__).with_name('testdata') / 'release-manifest.bin'
ANDROID = 'http://schemas.android.com/apk/res/android'
PACKAGE = 'dev.muntedcrocodile.filexplorer'
NUMBER, BOOLEAN = 0x10, 0x12
IDS = {'versionCode': 0x0101021b, 'versionName': 0x0101021c, 'compileSdkVersion': 0x01010572, 'allowBackup': 0x01010280}


def check_script():
    found = [step for step in steps(jobs(MAIN.read_text())['sign']) if 'name: Check the unsigned APK\n' in step]
    script, = scripts(found[0])
    return textwrap.dedent(script.split('\n', 1)[1])


def number(name, value, kind=NUMBER, android=True):
    return android, name, kind, value, None


def text(name, raw, typed=None, android=True):
    return android, name, 3, raw if typed is None else typed, raw


VERSION = [number('versionCode', 200000), text('versionName', '0.2.0')]
# A release manifest always has these two as well: the first between version and package.
SDK, BACKUP = number('compileSdkVersion', 37), number('allowBackup', 0, BOOLEAN)
IDENTITY = [*VERSION, SDK, text('package', PACKAGE, android=False)]
OPEN, CLOSE = ('namespace', 'android', ANDROID), ('end namespace', 'android', ANDROID)


def element(name, attributes=(), *children):
    return [('start', name, attributes), *(event for child in children for event in child), ('end', name)]


def manifest(events, ids=None):
    """A binary manifest with exactly these events, in this order."""
    ids = {**IDS, **(ids or {})}
    strings = list(ids)

    def index(value):
        if value is None:
            return 0xffffffff
        if value not in strings:
            strings.append(value)
        return strings.index(value)

    def chunk(kind, head, body=b''):
        return struct.pack('<HHI', kind, 8 + len(head), 8 + len(head) + len(body)) + head + body

    body = b''
    for event, name, *rest in events:
        node = struct.pack('<Ii', 1, -1)
        if event.endswith('namespace'):
            body += chunk(0x101 if event.startswith('end') else 0x100, node, struct.pack('<II', index(name), index(rest[0])))
        elif event == 'text':
            body += chunk(0x104, node, struct.pack('<IHBBI', index(name), 8, 0, 0, 0))
        elif event == 'end':
            body += chunk(0x103, node, struct.pack('<iI', -1, index(name)))
        else:
            attributes = b''.join(
                struct.pack('<IIIHBBI', index(ANDROID if android else None), index(key), index(raw), 8, 0, kind,
                            index(value) if kind == 3 else value)
                for android, key, kind, value, raw in rest[0])
            body += chunk(0x102, node, struct.pack('<iIHHHHHH', -1, index(name), 20, 20, len(rest[0]), 0, 0, 0) + attributes)
    encoded = [struct.pack('<H', len(s)) + s.encode('utf-16le') + b'\0\0' for s in strings]
    offsets = [sum(map(len, encoded[:i])) for i in range(len(encoded))]
    data = b''.join(encoded)
    data += b'\0' * (-len(data) % 4)
    pool = chunk(1, struct.pack('<5I', len(strings), 0, 0, 28 + 4 * len(strings), 0),
                 struct.pack(f'<{len(offsets)}I', *offsets) + data)
    return chunk(3, b'', pool + chunk(0x180, b'', struct.pack(f'<{len(ids)}I', *ids.values())) + body)


def ordinary(attributes=IDENTITY, application=(), ids=None):
    return manifest([OPEN, *element('manifest', attributes, element('application', [BACKUP, *application])), CLOSE], ids)


OURS = element('manifest', IDENTITY, element('application', [BACKUP]))
OTHER = element('manifest', [number('versionCode', 999), text('versionName', '9.9.9'),
                             text('package', 'com.example.other', android=False)], element('application'))
UNEXPECTED, IDENTITY_FIRST = 'a line that is not expected', 'The manifest is not that of'
NUL = 'The manifest has a NUL character'
TWICE, DIFFERS = 'debuggable or sets a version twice', 'The APK is not dev'

# name: (manifest, part of the message)
REFUSED = {
    'another identity': (manifest([OPEN, *OTHER, CLOSE]), IDENTITY_FIRST),
    'two top-level elements, ours last': (manifest([OPEN, *OTHER, *OURS, CLOSE]), IDENTITY_FIRST),
    'two top-level elements, ours first': (manifest([OPEN, *OURS, *OTHER, CLOSE]), UNEXPECTED),
    'second top-level element outside the namespace': (manifest([OPEN, *OURS, CLOSE, *OTHER]), UNEXPECTED),
    'second top-level element in a namespace of its own': (
        manifest([OPEN, *OURS, ('namespace', 'b', 'b'), *OTHER, ('end namespace', 'b', 'b'), CLOSE]), UNEXPECTED),
    'resource ID of another package': (ordinary(application=[number('enabled', 1, BOOLEAN)], ids={'enabled': 0x0501000f}), UNEXPECTED),
    'debuggable': (ordinary(application=[number('debuggable', 1, BOOLEAN)], ids={'debuggable': 0x0101000f}), TWICE),
    'debuggable under another name': (ordinary(application=[number('enabled', 1, BOOLEAN)], ids={'enabled': 0x0101000f}), TWICE),
    'debuggable under another ID': (ordinary(application=[number('debuggable', 1, BOOLEAN)], ids={'debuggable': 0x0101000e}), TWICE),
    'debuggable without an ID': (ordinary(application=[number('debuggable', 1, BOOLEAN)]), UNEXPECTED),
    'major version': (ordinary([*IDENTITY, number('versionCodeMajor', 1)], ids={'versionCodeMajor': 0x01010576}), TWICE),
    'major version under another name': (ordinary([*IDENTITY, number('level', 1)], ids={'level': 0x01010576}), TWICE),
    'version code twice': (ordinary([*VERSION, SDK, number('versionCode', 999), IDENTITY[3]]), TWICE),
    'package twice': (ordinary([*IDENTITY, text('package', 'com.example.other', android=False)]), UNEXPECTED),
    'package with an ID': (ordinary([*VERSION, SDK, text('package', PACKAGE, android=False)], ids={'package': 0x01010003}), IDENTITY_FIRST),
    'no package': (ordinary([*VERSION, SDK]), IDENTITY_FIRST),
    'no version code': (ordinary([VERSION[1], *IDENTITY[2:]]), IDENTITY_FIRST),
    'no application': (manifest([OPEN, *element('manifest', IDENTITY), CLOSE]), IDENTITY_FIRST),
    'version name with two values': (ordinary([VERSION[0], text('versionName', '0.2.0', '9.9.9'), *IDENTITY[2:]]), DIFFERS),
    'line break in a name': (ordinary([*IDENTITY, number('x\n    E: y', 1, android=False)]), UNEXPECTED),
    'unknown attribute without an ID': (ordinary([*IDENTITY, number('split', 1, android=False)]), UNEXPECTED),
    'text between elements': (manifest([OPEN, ('start', 'manifest', IDENTITY), ('text', 'x'), *element('application', [BACKUP]),
                                        ('end', 'manifest'), CLOSE]), UNEXPECTED),
    'unbalanced elements': (manifest([OPEN, ('start', 'manifest', IDENTITY), *element('application', [BACKUP]),
                                      *[('end', 'manifest')] * 4]), UNEXPECTED),
    'NUL in the package': (ordinary([*VERSION, SDK, text('package', PACKAGE + '\0x', android=False)]), NUL),
    'NUL in the version name': (ordinary([VERSION[0], text('versionName', '0.2.0\0x'), *IDENTITY[2:]]), NUL),
    'NUL in the used copy of the version name': (ordinary([VERSION[0], text('versionName', '0.2.0', '0.2.0\0x'), *IDENTITY[2:]]), NUL),
    'NUL in another value': (ordinary(application=[text('label', 'a\0b')], ids={'label': 0x01010001}), NUL),
    'NUL in an attribute name': (ordinary(application=[number('enabled\0x', 1, BOOLEAN)], ids={'enabled\0x': 0x0101000e}), NUL),
    'NUL in the name of the application element': (
        manifest([OPEN, *element('manifest', IDENTITY, element('application\0x', [BACKUP])), CLOSE]), DIFFERS),
    'NUL in the name of the top-level element': (
        manifest([OPEN, *element('manifest\0x', IDENTITY, element('application', [BACKUP])), CLOSE]), 'aapt2 cannot read the APK'),
    'cut off': (ordinary()[:-40], 'aapt cannot read the manifest'),
    'not a manifest': (b'<manifest/>', 'aapt cannot read the manifest'),
}


class SignCheckTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.script = check_script()
        cls.env = dict(re.findall(r'(?m)^  (\w+): (.*)$', top_level(MAIN.read_text())['env']))

    def check(self, data, code='200000', name='0.2.0', aapt=None):
        """Exit status and output of the script, for an APK with this manifest."""
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            for path in ('unsigned', 'bin', 'build-tools/android-16/lib64'):
                (folder / path).mkdir(parents=True)
            for tool in ('aapt', 'aapt2', 'lib64/libc++.so'):
                (folder / 'build-tools/android-16' / tool).symlink_to(TOOLS / tool)
            if aapt is not None:
                (folder / 'build-tools/android-16/aapt').unlink()
                (folder / 'build-tools/android-16/aapt').write_text('#!/bin/bash\n' + aapt)
            # Only the switch to another user is left out.
            (folder / 'bin/sudo').write_text('#!/bin/bash\n[[ "$1 $2" == "-u nobody" ]] || exit 9\nexec "${@:3}"\n')
            (folder / 'bin/sudo').chmod(0o755)
            apk = folder / 'unsigned/filexplorer-arm64-v8a-unsigned.apk'
            with zipfile.ZipFile(apk, 'w') as archive:
                archive.writestr('AndroidManifest.xml', data)
            env = {**self.env, 'PATH': f'{folder}/bin:/usr/bin:/bin', 'RUNNER_TEMP': str(folder),
                   'APK_SHA256': hashlib.sha256(apk.read_bytes()).hexdigest(),
                   'RELEASE_TAG': 'v' + name, 'VERSION_CODE': code, 'VERSION_NAME': name}
            result = subprocess.run(['bash', '--noprofile', '--norc', '-eo', 'pipefail', '-c', self.script],
                                    env=env, capture_output=True, text=True)
            return result.returncode, result.stdout + result.stderr

    def assertRefused(self, message, result):
        self.assertEqual(1, result[0], result[1])
        self.assertIn(message, result[1])

    def test_release_manifest_passes(self):
        data = RELEASE.read_bytes()
        self.assertEqual((0, ''), self.check(data))
        self.assertRefused(IDENTITY_FIRST, self.check(data, code='200001'))
        self.assertRefused(IDENTITY_FIRST, self.check(data, name='0.2.1'))

    def test_ordinary_generated_manifest_passes(self):
        # Shows that the cases below are refused for what they change.
        self.assertEqual((0, ''), self.check(ordinary()))

    def test_unusual_manifests_are_refused(self):
        for name, (data, message) in REFUSED.items():
            with self.subTest(name):
                self.assertRefused(message, self.check(data))

    def test_unexpected_tool_output_is_refused(self):
        data = RELEASE.read_bytes()
        real = f'"{TOOLS}/aapt" "$@"'
        for name, aapt, message in (
                ('empty', 'exit 0\n', IDENTITY_FIRST),
                ('cut off at the start', real + ' | head -n 6\n', IDENTITY_FIRST),
                ('cut off inside a line', real + ' | head -c -9\n', UNEXPECTED),
                ('unknown line', real + "; echo '    X: y'\n", UNEXPECTED),
                ('warning', "echo 'W ResourceType: odd' >&2; " + real + '\n', IDENTITY_FIRST),
                ('failure after good output', real + '; exit 1\n', 'aapt cannot read the manifest')):
            with self.subTest(name):
                self.assertRefused(message, self.check(data, aapt=aapt))


if __name__ == '__main__':
    unittest.main()
