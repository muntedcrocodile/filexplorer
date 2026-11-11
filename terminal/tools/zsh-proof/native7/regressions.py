#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Clearly versioned native7->native2 test adapter; old scenario code unchanged."""
import importlib.util
from pathlib import Path
import sys

sys.dont_write_bytecode = True
import client
sys.path.append(str(Path(__file__).resolve().parent.parent/"native6"))


class TokenAdapter:
    def __init__(self, sock, shell):
        self.sock, self.shell = sock, shell

    def send(self, data, *args):
        parts = data.split(b'|', 2)
        if len(parts) == 3 and parts[0] == b'CHECK' and parts[2].count(b',') == 2:
            parts[2] += f',{self.shell.context},{self.shell.generation},{self.shell.role}'.encode()
            data = b'|'.join(parts)
        return self.sock.send(data, *args)

    def __getattr__(self, name):
        return getattr(self.sock, name)


class CompatibilityShell(client.Shell):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)  # asserts actual native7 READY
        self.sock = TokenAdapter(self.sock, self)

    def pump(self, *args, **kwargs):
        super().pump(*args, **kwargs)
        self.messages = [(k, i, ','.join(t.split(',')[:3]), b) for k, i, t, b in self.messages]


if __name__ == '__main__':
    suite = sys.argv.pop(1)
    print('Native7 versioned wire adapter; original '+suite+' scenarios unchanged')
    if suite == 'native6':
        spec = importlib.util.spec_from_file_location('preserved_native6_suite', Path(__file__).resolve().parent.parent/'native6/probe.py')
        module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module); module.main()
    elif suite == 'native5':
        spec = importlib.util.spec_from_file_location('preserved_native5_suite', Path(__file__).resolve().parent.parent/'native5/probe.py')
        module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module); module.main()
    elif suite == 'native4':
        spec = importlib.util.spec_from_file_location('preserved_native4_suite', Path(__file__).resolve().parent.parent/'native4/probe.py')
        module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module); module.main()
    elif suite == 'native2':
        client.Shell = CompatibilityShell
        spec = importlib.util.spec_from_file_location('preserved_native2_suite', Path(__file__).resolve().parent.parent/'native2/probe.py')
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        module.main()
    elif suite == 'native1':
        CompatibilityShell.line = client.native1.Shell.line
        client.native1.Shell = CompatibilityShell
        client.native1.main()
    else:
        raise ValueError('expected native2 or native1')
