# SPDX-License-Identifier: AGPL-3.0-or-later
from pathlib import Path
import tempfile
import unittest

from require_no_app_failure import failures, require_no_app_failure

APP = 'dev.muntedcrocodile.filexplorer'


class TestAppFailures(unittest.TestCase):
    def test_hangs_and_crashes_of_the_app_are_found(self):
        for line in (f'E ActivityManager: ANR in {APP} ({APP}/.MainActivity)',
                     f'I am_anr  : [0,4242,{APP},551,Input dispatching timed out]',
                     f'I am_crash: [4242,0,{APP},551,java.lang.IllegalStateException,x,y,1,0]',
                     f'E AndroidRuntime: Process: {APP}, PID: 4242',
                     f'F DEBUG   : pid: 4242, tid: 4250, name: main  >>> {APP} <<<',
                     f'W InputDispatcher: Window {{1a2b u0 {APP}/{APP}.MainActivity}} is not responding. Waited 5000ms'):
            self.assertEqual([line], failures(f'I Zygote: start\n{line}\n'))

    def test_other_apps_and_ordinary_lines_are_not(self):
        self.assertEqual([], failures(
            'E ActivityManager: ANR in com.google.android.apps.nexuslauncher\n'
            'I am_anr  : [0,900,com.google.android.apps.nexuslauncher,1,Input dispatching timed out]\n'
            f'I ActivityManager: Start proc 4242:{APP}/u0a190 for top-activity\n'))

    def test_a_missing_or_empty_log_fails(self):
        with tempfile.TemporaryDirectory() as temp:
            log = Path(temp) / 'device.log'
            with self.assertRaises(SystemExit):
                require_no_app_failure(log)
            log.write_text('\n')
            with self.assertRaises(SystemExit):
                require_no_app_failure(log)
            log.write_text('I Zygote: start\n')
            require_no_app_failure(log)
            log.write_text(f'E ActivityManager: ANR in {APP}\n')
            with self.assertRaises(SystemExit):
                require_no_app_failure(log)


if __name__ == '__main__':
    unittest.main()
