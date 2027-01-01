#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""A hang or crash of the app must fail the emulator job, even when every test passed."""
from pathlib import Path
import re
import sys

APP = r'dev\.muntedcrocodile\.filexplorer'
FAILURES = [re.compile(pattern) for pattern in (
    rf'\bANR in {APP}\b',
    rf'\bam_(?:anr|crash)\b.*\b{APP}\b',
    rf'\bProcess: {APP}\b',  # an uncaught exception
    rf'>>> {APP}\b',  # a crash in native code
    rf'\b{APP}\b.*\bis (?:not responding|unresponsive)\b',
)]


def failures(text):
    return [line for line in text.splitlines() if any(pattern.search(line) for pattern in FAILURES)]


def require_no_app_failure(log):
    text = log.read_text(errors='replace') if log.is_file() else ''
    if not text.strip():
        raise SystemExit('The log of the device is missing or empty')
    found = failures(text)
    for line in found[:20]:
        print(ascii(line[:300]))
    if found:
        raise SystemExit(f'The app hung or crashed: {len(found)} lines in the log of the device')
    print(f'No hang or crash of the app in {len(text.splitlines())} lines')


if __name__ == '__main__':
    require_no_app_failure(Path(sys.argv[1]))
