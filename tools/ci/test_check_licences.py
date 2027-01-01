#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
import contextlib
import io
import json
import tarfile
import tempfile
import unittest
from pathlib import Path

from check_licences import (ACCEPTED, GPL2, GPL3, INDEX, INSIDE, LINUX, RULES, accepted_licences, check_app, check_crates,
                            check_linux, fits, main)

RULE = json.loads(RULES.read_text())
REAL = RULE[INSIDE]
# The packages of these tests have only the licences that they name.
REAL_RULE = RULE
RULE = RULE | {INSIDE: {}, ACCEPTED: [rule for rule in RULE[ACCEPTED] if 'with' in rule]}
APP, FISH = set(RULE[GPL3]), set(RULE[GPL2])


def crates(*lines):
    return '\n\n'.join(['Rust crates in this program', '\n'.join(
        [*lines, 'Rust standard library 1.0: MIT OR Apache-2.0, and the licences of its packages below']), 'texts'])


def system(*extra, libapk='GPL-2.0-only', needs=''):
    ssl = 'D:so:libcrypto.so.3 so:libssl.so.3'
    return '\n\n'.join([
        'P:apk-tools\nL:GPL-2.0-only\nD:libapk=3 so:libapk.so.3', f'P:libapk\nL:{libapk}\n{ssl}\np:so:libapk.so.3=3',
        f'P:ssl_client\nL:GPL-2.0-only\n{ssl} {needs}', 'P:libcrypto3\nL:Apache-2.0\np:so:libcrypto.so.3=3',
        'P:libssl3\nL:Apache-2.0\np:so:libssl.so.3=3', *extra]) + '\n\n'


class CheckLicencesTest(unittest.TestCase):
    def test_reads_expressions(self):
        for expression in ('MIT', 'EPL-1.0 OR MIT', 'MIT/Apache-2.0', '(MIT OR EPL-1.0) AND Zlib', 'EPL-1.0 AND CDDL-1.0 OR MIT',
                           'Apache-2.0 WITH LLVM-exception'):
            self.assertTrue(fits(expression, APP), expression)
        for expression in ('EPL-1.0', 'MIT AND EPL-1.0', '(MIT OR Zlib) AND CDDL-1.0', 'GPL-2.0-only',
                           'GPL-2.0-only WITH Classpath-exception-2.0'):
            self.assertFalse(fits(expression, APP), expression)
        for expression in ('', 'MIT AND', '(MIT', 'MIT Zlib', 'MIT WITH', 'OR MIT'):
            with self.assertRaises(ValueError, msg=expression):
                fits(expression, APP)

    def test_the_index_of_this_commit_fits(self):
        self.assertEqual([], check_app(json.loads(INDEX.read_text()), REAL_RULE))

    def test_a_library_must_fit_the_app(self):
        def problems(**entry):
            return check_app([{'name': 'x', 'modules': ['a:b']} | entry], RULE)
        self.assertEqual([], problems(licence='MIT'))
        self.assertRegex(problems(licence='EPL-1.0')[0], 'x is under EPL-1.0')
        self.assertRegex(problems(licence='GPL-2.0-only')[0], 'does not fit')
        self.assertRegex(problems()[0], 'no licence')
        self.assertRegex(problems(licence='GPL-2.0-only', separate=True)[0], 'cannot be separate')
        self.assertEqual([], problems(licence='GPL-2.0-only', separate=True, modules=[]))

    def test_a_crate_must_fit_its_program(self):
        self.assertEqual([], check_crates('atuin', crates('a 1: Apache-2.0'), APP))
        # Apache 2.0 alone does not go with fish, which is under GPL 2.0 only.
        self.assertRegex(check_crates('fish', crates('a 1: Apache-2.0', 'b 1: MIT'), FISH)[0], 'fish: a 1 is under Apache-2.0')
        self.assertRegex(check_crates('atuin', crates('a 1: see its licence file'), APP)[0], 'a 1: Cannot read')
        with self.assertRaisesRegex(SystemExit, 'another form'):
            check_crates('atuin', 'Rust crates\n\na 1: MIT\n\ntexts', APP)

    def test_linux_packages(self):
        self.assertEqual([], check_linux(system(), RULE))
        self.assertRegex(check_linux(system('P:new\nL:EPL-1.0'), RULE)[0], 'new is under EPL-1.0')
        self.assertRegex(check_linux(system('P:new\nL:GPL-2.0-only\nD:so:libssl.so.3'), RULE)[0], r'new \(GPL-2\.0-only\), libcrypto3|new \(GPL-2\.0-only\), libssl3')
        self.assertRegex(check_linux(system('P:new\nL:GPL-2.0-only\nD:so:libgone.so'), RULE)[0], 'no package has it')
        self.assertEqual([], check_linux(system('P:new\nL:MIT\nD:so:libssl.so.3'), RULE))

    def test_a_program_and_its_libraries_need_one_choice(self):
        # Each licence is allowed somewhere, but these do not go together in one program.
        both = 'GPL-2.0-only AND Apache-2.0'
        self.assertEqual([f'Linux system: new is under {both}, which does not fit'],
                         check_linux(system(f'P:new\nL:{both}'), RULE))
        old = 'P:old\nL:GPL-2.0-only\np:so:old.so=1'
        self.assertEqual(['Linux system: new and what it loads do not go together: libssl3 (Apache-2.0), old (GPL-2.0-only)'],
                         check_linux(system(old, 'P:new\nL:MIT\nD:so:old.so so:libssl.so.3'), RULE))
        self.assertEqual([], check_linux(system(old, 'P:new\nL:MIT\nD:so:old.so'), RULE))
        # The exception covers only the libraries that it names.
        self.assertRegex(check_linux(system('P:libnew\nL:Apache-2.0\np:so:new.so=1', needs='so:new.so'), RULE)[0],
                         r'ssl_client and what it loads.*libnew \(Apache-2\.0\)')

    def test_a_separate_program_needs_one_choice(self):
        entry = {'name': 'x', 'modules': [], 'licence': 'GPL-2.0-only AND Apache-2.0'}
        self.assertRegex(check_app([entry | {'separate': True}], RULE)[0], 'does not fit')
        self.assertEqual([], check_app([entry | {'separate': 'packages', 'files': [LINUX]}], RULE))
        # No other entry gets out of the check that way.
        self.assertRegex(check_app([entry | {'separate': 'packages', 'files': []}], RULE)[0], 'only for the Linux system')

    def test_licences_inside_a_package_count(self):
        def problems(licence, *extra):
            return check_linux(system('P:musl\nL:MIT', *extra), RULE | {INSIDE: {'musl': licence}})
        self.assertEqual([], problems('BSD-2-Clause'))
        self.assertEqual(['Linux system: musl is under (MIT) AND EPL-1.0, which does not fit'], problems('EPL-1.0'))
        self.assertRegex(check_linux(system('P:busybox\nL:GPL-2.0-only'), RULE | {INSIDE: {'busybox': 'Apache-2.0'}})[0],
                         'busybox is under .* does not fit')
        self.assertRegex(check_linux(system(), RULE | {INSIDE: {'gone': 'MIT'}})[0], 'gone is not there')

    def test_the_entry_of_the_linux_system_names_what_is_inside_its_packages(self):
        entry, = (e for e in json.loads(INDEX.read_text()) if e.get('separate') == 'packages')
        self.assertEqual({'busybox', 'libapk', 'musl'}, set(REAL))
        self.assertEqual(set(), {part for licence in REAL.values() for part in licence.split(' AND ')}
                         - set(entry['licence'].split(' AND ')))

    def test_an_exception_that_is_not_needed_must_go(self):
        self.assertEqual({'apk-tools', 'libapk', 'ssl_client'}, {n for rule in RULE[ACCEPTED] for n in rule['packages']})
        self.assertRegex(check_linux(system(libapk='MIT'), RULE)[0], 'libapk no longer needs an exception for libcrypto3')

    def test_a_licence_is_accepted_only_in_the_package_that_the_exception_names(self):
        odd = 'LicenseRef-Traceroute'
        rule = RULE | {ACCEPTED: RULE[ACCEPTED] + [{'packages': ['busybox'], 'licences': [odd], 'reason': ''}]}
        busybox = f'P:busybox\nL:GPL-2.0-only AND {odd}'
        self.assertEqual([], check_linux(system(busybox), rule))
        self.assertRegex(check_linux(system(busybox), RULE)[0], f'busybox is under .*{odd}, which does not fit')
        self.assertRegex(check_linux(system(busybox, f'P:new\nL:{odd}'), rule)[0], 'new is under .* does not fit')
        self.assertRegex(check_linux(system(busybox + ' AND EPL-1.0'), rule)[0], 'busybox is under .* does not fit')
        self.assertEqual([f'Linux system: busybox no longer needs an exception for {odd}. Remove it from tools/ci/licences.json'],
                         check_linux(system('P:busybox\nL:GPL-2.0-only'), rule))
        self.assertRegex(check_linux(system(), rule)[0], 'busybox is not there. Remove its exception')
        # It stays GPL 2.0 only, so it still cannot load a library under Apache 2.0 alone.
        self.assertRegex(check_linux(system(busybox + '\nD:so:libssl.so.3'), rule)[0], 'busybox and what it loads do not go together')
        # The real rules: only BusyBox has such an exception, and the app itself may not use the licence.
        self.assertEqual({('busybox', odd)}, accepted_licences(REAL_RULE))
        self.assertFalse(fits(odd, APP) or fits(odd, FISH))

    def test_the_message_says_what_to_do(self):
        with tempfile.TemporaryDirectory() as folder:
            text, tar = Path(folder, 'crates.txt'), Path(folder, 'system.tar')
            text.write_text(crates('good 1: MIT'))
            with tarfile.open(tar, 'w') as archive:
                entry = tarfile.TarInfo('lib/apk/db/installed')
                database = system('P:busybox\nL:GPL-2.0-only', 'P:musl\nL:MIT').encode()
                entry.size = len(database)
                archive.addfile(entry, io.BytesIO(database))
            with contextlib.redirect_stdout(io.StringIO()) as output:
                main(['--fish', str(text), '--atuin', str(text), '--linux', str(tar)])
            self.assertIn('the app, fish, atuin, the Linux system', output.getvalue())
            text.write_text(crates('bad 1: EPL-1.0'))
            with self.assertRaises(SystemExit) as stopped:
                main(['--fish', str(text)])
        self.assertRegex(str(stopped.exception), r'(?s)bad 1 is under EPL-1\.0.*Use another package.*Licences of packages')


if __name__ == '__main__':
    unittest.main()
