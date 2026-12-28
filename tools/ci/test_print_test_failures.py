# SPDX-License-Identifier: AGPL-3.0-or-later
from pathlib import Path
from xml.sax.saxutils import escape, quoteattr
import io
import re
import tempfile
import unittest

from print_test_failures import print_failures


def suite(*cases):
    return '<testsuite>' + ''.join(cases) + '</testsuite>'


def case(name, inner='', classname='dev.Example'):
    return f'<testcase classname="{classname}" name="{name}">{inner}</testcase>'


def run(*roots, limit=400):
    out = io.StringIO()
    status = print_failures([str(root) for root in roots], out=out, limit=limit)
    return status, out.getvalue()


class TestPrintFailures(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)

    def tearDown(self):
        self.temp.cleanup()

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def test_failure_prints_class_name_message_and_body(self):
        self.write('terminal/build/test-results/testDebugUnitTest/TEST-dev.Example.xml', suite(
            case('passes'),
            case('hostFishProtocol', '<failure message=' + quoteattr('probe log\nline two') +
                 ' type="java.lang.AssertionError">java.lang.AssertionError: probe log\n'
                 '\tat dev.Example.hostFishProtocol(Example.kt:44)</failure>')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertIn('FAILURE: dev.Example > hostFishProtocol', text)
        self.assertIn('probe log\nline two', text)
        self.assertIn('at dev.Example.hostFishProtocol(Example.kt:44)', text)
        self.assertNotIn('passes', text)
        self.assertIn('1 failed or errored test case(s)', text)

    def test_error_is_printed(self):
        self.write('app/build/test-results/TEST-dev.Other.xml', suite(
            case('crashes', '<error message="boom" type="java.lang.IllegalStateException">stack</error>',
                 classname='dev.Other')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertIn('ERROR: dev.Other > crashes', text)
        self.assertIn('boom', text)
        self.assertIn('stack', text)

    def test_message_repeated_in_body_is_printed_once(self):
        self.write('TEST-dev.Example.xml', suite(case(
            'repeats', '<failure message="unique probe log">AssertionError: unique probe log\n\tat x</failure>')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertEqual(text.count('unique probe log'), 1)
        self.assertNotIn('Message:', text)

    def test_skipped_test_is_not_printed(self):
        self.write('TEST-dev.Example.xml', suite(case('ignored', '<skipped/>')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertNotIn('ignored', text)
        self.assertIn('0 failed or errored test case(s)', text)

    def test_connected_android_report_is_read(self):
        self.write('app/build/outputs/androidTest-results/connected/emulator/smoke.xml', suite(
            case('launches', '<failure>device stack</failure>', classname='dev.MinifiedSmokeTest')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertIn('FAILURE: dev.MinifiedSmokeTest > launches', text)

    def test_unrelated_xml_is_ignored(self):
        self.write('app/build/intermediates/merged.xml', suite(case('not-a-report', '<failure/>')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        self.assertIn('No JUnit XML reports found', text)

    def test_no_xml_and_missing_directory(self):
        status, text = run(self.root, self.root / 'missing')
        self.assertEqual(status, 0)
        self.assertIn('No JUnit XML reports found', text)
        self.assertNotIn('::stop-commands::', text)

    def test_long_body_is_truncated(self):
        body = '\n'.join(f'line {i}' for i in range(1, 501))
        self.write('TEST-dev.Example.xml', suite(case('long', f'<failure>{escape(body)}</failure>')))
        status, text = run(self.root, limit=400)
        self.assertEqual(status, 0)
        self.assertIn('line 400\n', text)
        self.assertNotIn('line 401', text)
        self.assertIn('truncated: 100 more lines of 500', text)

    def test_workflow_commands_stay_inside_stop_commands_block(self):
        self.write('TEST-dev.Example.xml', suite(case(
            'injects', '<failure message="::set-output name=x::y">::error::forged\n::add-mask::z</failure>')))
        status, text = run(self.root)
        self.assertEqual(status, 0)
        lines = text.splitlines()
        start = re.fullmatch(r'::stop-commands::([0-9a-f]{32})', lines[0])
        self.assertIsNotNone(start)
        token = start.group(1)
        self.assertEqual(lines[-1], f'::{token}::')
        self.assertEqual(text.count(token), 2)
        for marker in ('::error::forged', '::set-output', '::add-mask::'):
            index = next(i for i, line in enumerate(lines) if marker in line)
            self.assertTrue(0 < index < len(lines) - 1, marker)

    def test_token_differs_between_runs(self):
        self.write('TEST-dev.Example.xml', suite(case('fails', '<failure/>')))
        first = run(self.root)[1].splitlines()[0]
        second = run(self.root)[1].splitlines()[0]
        self.assertNotEqual(first, second)


if __name__ == '__main__':
    unittest.main()
