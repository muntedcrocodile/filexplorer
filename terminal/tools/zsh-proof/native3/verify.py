#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Verify preserved proof inputs and unchanged native2 binaries; never executes ARM64."""
import argparse
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', type=Path, required=True)
    parser.add_argument('--arm64', type=Path, required=True)
    args = parser.parse_args()
    lock = json.loads((HERE/'evidence-lock.json').read_text())
    for name, expected in lock['preserved_files'].items():
        assert digest(ROOT/name) == expected, ('preserved input changed', name)
    for name, expected in lock['native3_code'].items():
        assert digest(HERE/name) == expected, ('native3 code changed', name)
    assert digest(args.host) == lock['host_binary_sha256'], 'not locked native2 host binary'
    assert digest(args.arm64) == lock['android_binary_sha256'], 'not locked native2 ARM64 binary'
    print('PASS locked native3 code, preserved proof inputs and unchanged native2 host/ARM64 binary hashes')
    print('ARM64 prior compile-only evidence reused; no native3 C delta/build or target execution')


if __name__ == '__main__':
    main()
