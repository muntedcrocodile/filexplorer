#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""JUnit assumptions and missing XML reports must not turn integration jobs green."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def require_tests(folder, suite):
    cases = [case for report in folder.rglob('*.xml')
             for case in ET.parse(report).iter('testcase')
             if case.get('classname', '').split('.')[-1] == suite]
    if not cases or any(case.find(tag) is not None for case in cases for tag in ('skipped', 'error', 'failure')):
        raise SystemExit(f'{suite}: missing, skipped or failed tests')
    print(f'{suite}: {len(cases)} tests passed')


if __name__ == '__main__':
    require_tests(Path(sys.argv[1]), sys.argv[2])
