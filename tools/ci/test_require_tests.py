# SPDX-License-Identifier: AGPL-3.0-or-later
from pathlib import Path
import tempfile
import unittest

from require_tests import require_tests


class TestReports(unittest.TestCase):
    def test_missing_and_skipped_suites_fail(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            with self.assertRaises(SystemExit):
                require_tests(folder, 'Example')
            report = folder / 'TEST-emulator.xml'
            for failure in ['skipped', 'error', 'failure']:
                report.write_text('<testsuite><testcase classname="a.Example"/>'
                                  f'<testcase classname="a.Example"><{failure}/></testcase></testsuite>')
                with self.assertRaises(SystemExit):
                    require_tests(folder, 'Example')

    def test_matches_class_in_nested_device_report(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            (folder / 'smoke').mkdir()
            (folder / 'smoke/TEST-emulator.xml').write_text(
                '<testsuite><testcase classname="dev.MinifiedSmokeTest"/></testsuite>')
            require_tests(folder, 'MinifiedSmokeTest')
