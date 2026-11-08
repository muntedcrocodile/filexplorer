#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""TEST ONLY source retention. No target attach, UI commit or fake rejoin."""
import importlib.util
import os
from pathlib import Path
import sys

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location('native3_inputs', Path(__file__).resolve().parent.parent/'native3/controller.py')
native3 = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = native3
spec.loader.exec_module(native3)


class Retainer:
    def __init__(self, source, target):
        assert source.pid != target.pid and source.fd != target.fd
        self.source, self.target = source, target
        self.contexts = {'source': source, 'probed_target': target}
        self.inputs = {key: native3.Inputs(key, shell) for key, shell in self.contexts.items()}
        self.visible = 'source'
        self.ident = None
        self.generation = None
        self.queued_before = False
        self.state = 'PREALLOCATED_BOTH'

    def begin(self, ident=1, to=77, body=None):
        if self.ident is not None:
            raise ValueError('one source ownership proposal')
        for shell in self.contexts.values():
            if not shell.connected:
                raise ConnectionError('both actual PTY contexts must be retained before send')
            os.kill(shell.pid, 0)
        probe = self.target.snapshot()
        if probe['quality'] != 'KNOWN':
            raise ValueError('target mapping not known; no ownership request')
        body = self.source.retain_body(to) if body is None else body
        self.ident = ident
        self.generation = self.inputs['source'].generation
        self.queued_before = bool(self.inputs['source'].queue)
        self.state = 'PENDING_BOTH_RETAINED'
        self.source.retain(ident, body)
        return body

    def update(self):
        outcome = self.source.ownership.get(self.ident)
        if outcome == 'UNKNOWN_CONNECTION_LOST':
            self.state = 'UNKNOWN_BOTH_RETAINED'
        elif outcome == 'COMMITTED':
            if self.queued_before or self.inputs['source'].generation != self.generation:
                self.state = 'INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
            else:
                self.state = 'SOURCE_RETAINED_TARGET_UNATTACHED'
        elif outcome in ('CANCELLED', 'REJECTED'):
            self.state = outcome + '_SOURCE_VISIBLE'
        assert self.visible == 'source' and len(self.contexts) == 2
        return self.state

    def close_context(self, name):
        raise RuntimeError('both contexts retained; no target-attach/rejoin/close policy implemented')
