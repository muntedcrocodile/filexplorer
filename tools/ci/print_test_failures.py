#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Print failed JUnit test cases into the CI log when reports can't be uploaded.

Diagnostic only: always exits 0. Test output is untrusted, so everything read
from the reports is printed inside a ::stop-commands:: block with a random token.
"""
from pathlib import Path
import secrets
import sys
import xml.etree.ElementTree as ET

MAX_LINES = 400


def report_files(roots):
    found = set()
    for root in roots:
        root = Path(root)
        if not root.is_dir():
            continue
        for path in root.rglob('*.xml'):
            # Gradle JVM reports are TEST-*.xml; connected device reports live under androidTest-results.
            if path.is_file() and (path.name.startswith('TEST-') or 'androidTest-results' in path.parts):
                found.add(path)
    return sorted(found)


def truncate(text, limit=MAX_LINES):
    lines = (text or '').strip('\n').splitlines()
    if len(lines) <= limit:
        return '\n'.join(lines)
    return '\n'.join(lines[:limit] + [f'... [truncated: {len(lines) - limit} more lines of {len(lines)}]'])


def failures(path):
    for case in ET.parse(path).iter('testcase'):
        for kind in ('failure', 'error'):
            for problem in case.findall(kind):
                yield kind, case, problem


def print_failures(roots, out=sys.stdout, limit=MAX_LINES):
    reports = report_files(roots)
    if not reports:
        print(f'No JUnit XML reports found under: {" ".join(map(str, roots))}', file=out)
        return 0
    token = secrets.token_hex(16)
    print(f'::stop-commands::{token}', file=out)
    try:
        count = 0
        for report in reports:
            try:
                found = list(failures(report))
            except (ET.ParseError, OSError) as e:
                print(f'Unreadable report {report}: {e}', file=out)
                continue
            for kind, case, problem in found:
                count += 1
                print(f'===== {kind.upper()}: {case.get("classname", "?")} > {case.get("name", "?")}', file=out)
                print(f'Report: {report}', file=out)
                if problem.get('type'):
                    print(f'Type: {problem.get("type")}', file=out)
                message = (problem.get('message') or '').strip()
                # JVM bodies usually repeat the message in the stack trace; print it once.
                if message and message not in (problem.text or ''):
                    print('Message:', file=out)
                    print(truncate(problem.get('message'), limit), file=out)
                if (problem.text or '').strip():
                    print('Body:', file=out)
                    print(truncate(problem.text, limit), file=out)
        print(f'{count} failed or errored test case(s) in {len(reports)} report(s).', file=out)
    finally:
        print(f'::{token}::', file=out)
    return 0


def main(argv):
    if len(argv) < 2:
        print(f'usage: {argv[0]} DIR [DIR ...]', file=sys.stderr)
        return 0
    try:
        sys.stdout.reconfigure(errors='replace')
    except AttributeError:
        pass
    return print_failures(argv[1:])


if __name__ == '__main__':
    sys.exit(main(sys.argv))
