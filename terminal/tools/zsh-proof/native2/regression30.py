#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run all 30 unchanged native1 scenarios using the native2 wire client."""
import sys
sys.dont_write_bytecode=True
from client import Shell,native1
class CompatibilityShell(Shell):
    line=native1.Shell.line  # keep original 30 scenario user-command helper unchanged
native1.Shell=CompatibilityShell
print('Native2 compatibility adapter: all original native1 scenarios remain unchanged')
native1.main()
