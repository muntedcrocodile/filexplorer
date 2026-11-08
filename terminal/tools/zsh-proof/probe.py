#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Real host PTY experiments for a deliberately provisional ZLE control protocol.
No Android, production engine changes or navigation commands on terminal stdin.
"""
import argparse
import errno
import os
from pathlib import Path
import pty
import select
import shlex
import signal
import socket
import struct
import subprocess
import tempfile
import time

HERE = Path(__file__).resolve().parent


class Shell:
    def __init__(self, executable, root, mode, guard=False):
        self.root = root
        self.initial = root / 'initial'
        self.target = root / "target 'quotes' 日本語\nline;$(false)|tail"
        self.initial.mkdir(); self.target.mkdir()
        self.sock, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_PASSCRED, 1)
        self.messages = []; self.rejected = []; self.output = bytearray()
        (root / '.zshrc').write_text((HERE / 'integration.zsh').read_text())
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            try:
                self.sock.close()
                descriptor = child.fileno()
                os.set_inheritable(descriptor, True)
                os.chdir(self.initial)
                env = dict(PATH='/usr/bin:/bin', HOME=str(root), ZDOTDIR=str(root),
                           TERM='xterm-256color', LC_ALL='C.UTF-8', FX_MODE=mode,
                           FX_CONTROL=str(descriptor), FX_KEY_GUARD=str(int(guard)))
                os.execve(executable, [str(executable), '-d', '-i'], env)
            finally:
                os._exit(127)
        child.close()
        try:
            self.wait('READY', 0)
            self.expect(b'ZPROOF> ')
        except BaseException:
            self.close()
            raise

    def pump(self, duration=.01):
        ready, _, _ = select.select([self.sock, self.fd], [], [], duration)
        for fd in ready:
            if fd == self.sock:
                data, ancillary, flags, _ = self.sock.recvmsg(8192, socket.CMSG_SPACE(12))
                assert data, 'shell control channel closed'
                assert not flags & (socket.MSG_TRUNC | socket.MSG_CTRUNC)
                credentials = [struct.unpack('3i', item) for level, kind, item in ancillary
                               if level == socket.SOL_SOCKET and kind == socket.SCM_CREDENTIALS]
                if len(credentials) != 1 or credentials[0][0] != self.pid or credentials[0][1] != os.getuid():
                    self.rejected.append(data)
                    continue
                parts = data.decode().split('|', 3)
                assert len(parts) == 4, 'invalid report framing'
                self.messages.append((parts[0], int(parts[1]), parts[2], parts[3]))
            else:
                try:
                    self.output.extend(os.read(self.fd, 8192))
                except OSError as error:
                    if error.errno != errno.EIO:
                        raise
                assert len(self.output) < 2 * 1024 * 1024

    def send(self, data):
        data = data.encode() if isinstance(data, str) else data
        while data:
            written = os.write(self.fd, data)
            data = data[written:]

    def request(self, seq, target=None):
        target = self.target if target is None else target
        self.sock.send(f'NAV|{seq}|'.encode() + os.fsencode(target).hex().encode())

    def cancel(self, seq):
        self.sock.send(f'CANCEL|{seq}|'.encode())

    def wait(self, kind, seq, timeout=6):
        deadline = time.monotonic() + timeout
        while True:
            for index, message in enumerate(self.messages):
                if message[:2] == (kind, seq):
                    return self.messages.pop(index)
            assert time.monotonic() < deadline, (kind, seq, self.messages, bytes(self.output[-800:]))
            self.pump(.02)

    def expect(self, token):
        token = token.encode() if isinstance(token, str) else token
        deadline = time.monotonic() + 6
        while token not in self.output:
            assert time.monotonic() < deadline, ('missing PTY marker', token, bytes(self.output[-800:]))
            self.pump(.02)
        end = self.output.index(token) + len(token)
        result = bytes(self.output[:end]); del self.output[:end]
        return result

    def no_apply(self, seq, duration=.08):
        deadline = time.monotonic() + duration
        while time.monotonic() < deadline:
            self.pump(.01)
        assert not any(m[:2] == ('APPLIED', seq) for m in self.messages), ('unexpected application', self.messages)

    def close(self):
        try:
            foreground = os.tcgetpgrp(self.fd)
            if foreground != self.pid:
                os.killpg(foreground, signal.SIGKILL)
        except (ProcessLookupError, OSError):
            pass
        try:
            os.killpg(self.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        os.waitpid(self.pid, 0)
        os.close(self.fd); self.sock.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--zsh', required=True, type=Path)
    args = parser.parse_args()
    executable = args.zsh.resolve(strict=True)
    version = subprocess.check_output([str(executable), "-fc", "print -r -- $ZSH_VERSION"], text=True).strip()
    assert version == "5.9.2", "this evidence is pinned to zsh 5.9.2"
    print("HOST SHELL: zsh", version)
    with tempfile.TemporaryDirectory(prefix='filexplorer-zsh-proof-') as temp:
        root = Path(temp)
        def run(name, test, mode='emacs', guard=False):
            path = root / name; path.mkdir()
            shell = Shell(executable, path, mode, guard)
            try:
                test(shell)
                print('PASS', name)
            finally:
                shell.close()

        def idle(s):
            s.request(1)
            report = s.wait('APPLIED', 1)
            assert report[3] == str(s.target)
            s.request(1, s.initial)
            s.wait('STALE', 1)
            s.request(2, s.root / 'missing')
            assert s.wait('FAILED', 2)[3] == str(s.target)
            s.sock.send(b'NAV|3|2f00')
            s.wait('INVALID', 3)
            s.sock.send(b'NAV|4|not-hex')
            s.wait('INVALID', 4)
        run('async-idle-exact-path-failure-stale-invalid', idle)

        def partial(s):
            s.send('print -r -- PARTIAL:')
            s.expect(b'PARTIAL:')
            s.request(1); s.wait('QUEUED', 1); s.no_apply(1)
            s.send('"$PWD"\n')
            s.expect(os.fsencode('PARTIAL:' + str(s.initial)) + b'\r\n')
            assert s.wait('APPLIED', 1)[3] == str(s.target)
        run('partial-emacs-keeps-input-live', partial)
        run('partial-vi-keeps-input-live', partial, mode='vi')

        def ps2(s):
            s.send('if true; then\n'); s.expect(b'ZCONT> ')
            s.request(1); s.wait('QUEUED', 1); s.no_apply(1)
            s.send('print -r -- "CONTINUED:$PWD"; fi\n')
            s.expect(os.fsencode('CONTINUED:' + str(s.initial)) + b'\r\n')
            s.wait('APPLIED', 1)
        run('ps2-does-not-change-compound-command', ps2)

        def heredoc(s):
            s.send("cat <<'END_MARKER'\n"); s.expect(b'ZCONT> ')
            s.request(1); s.wait('QUEUED', 1); s.no_apply(1)
            s.send("literal $(not-executed) 'quotes'\nEND_MARKER\n")
            s.wait('APPLIED', 1)
        run('heredoc-remains-user-input', heredoc)

        def builtin(s):
            s.send('print -r -- READ_READY; IFS= read -r value; print -r -- "READ_VALUE:$value:$PWD"\n')
            s.expect(b'READ_READY\r\n')
            s.request(1); s.no_apply(1)
            s.send("literal $(not-executed) 'quotes'\n")
            s.expect(os.fsencode("READ_VALUE:literal $(not-executed) 'quotes':" + str(s.initial)) + b'\r\n')
            s.wait('APPLIED', 1)
        run('builtin-read-does-not-steal-or-change-input', builtin)

        def cancel(s):
            s.send('print -r -- HOLD:'); s.expect(b'HOLD:')
            s.request(1); s.wait('QUEUED', 1)
            s.cancel(1); s.wait('CANCELLED', 1)
            s.send('"$PWD"\n'); s.expect(os.fsencode('HOLD:' + str(s.initial)) + b'\r\n')
            s.no_apply(1)
        run('cancel-queued-request', cancel)

        def foreground(s):
            reader = s.root / 'reader.py'
            reader.write_text('''import os, termios
old=termios.tcgetattr(0); new=termios.tcgetattr(0)
new[3] &= ~(termios.ICANON | termios.ECHO)
new[6][termios.VMIN]=1; new[6][termios.VTIME]=0
termios.tcsetattr(0,termios.TCSANOW,new)
try:
 print('RAW_READY',flush=True)
 data=b''
 while len(data)<3: data+=os.read(0,3-len(data))
 print('RAW_BYTES:'+data.hex(),flush=True)
finally: termios.tcsetattr(0,termios.TCSANOW,old)
''')
            s.send('python3 ' + shlex.quote(str(reader)) + '; print -r -- "RAW_CWD:$PWD"\n')
            s.expect(b'RAW_READY\r\n'); s.request(1); s.no_apply(1)
            s.send(b'Q\x1b'); s.no_apply(1); s.send(b'Z')
            s.expect(b'RAW_BYTES:511b5a\r\n')
            s.expect(os.fsencode('RAW_CWD:' + str(s.initial)) + b'\r\n')
            s.wait('APPLIED', 1)
        run('queued-navigation-keeps-raw-foreground-live', foreground)

        def forged(s):
            child = s.root / 'forger.py'
            child.write_text('''import os
fd=int(os.environ['FX_CONTROL'])
os.write(fd,b'APPLIED|9||/forged-child-path')
print('CHILD_DONE',flush=True)
''')
            s.send('python3 ' + shlex.quote(str(child)) + '\n'); s.expect(b'CHILD_DONE\r\n')
            deadline = time.monotonic()+3
            while not s.rejected and time.monotonic()<deadline: s.pump(.02)
            assert s.rejected == [b'APPLIED|9||/forged-child-path']
            assert not any(m[:2]==('APPLIED',9) for m in s.messages)
            s.request(1); s.wait('APPLIED',1)
        run('kernel-sender-pid-rejects-forged-child', forged)

        def prefix(s):
            # Both bytes belong to one bound user key sequence. Its first byte
            # has been consumed by getkeycmd, but no text is in BUFFER yet.
            s.send("bindkey '^Xa' self-insert\n")
            s.expect(b'ZPROOF> ')
            s.send(b'\x18')
            time.sleep(.03)
            s.request(1)
            report = s.wait('APPLIED',1)
            print('COUNTEREXAMPLE incomplete key prefix accepted with state:', report[2])
            s.send(b'a')
            # The candidate must not be adopted if this changes cwd mid-key.
            assert report[3] == str(s.target)
        run('COUNTEREXAMPLE-partial-key-sequence', prefix)

        def guarded_prefix(s):
            s.send("bindkey '^Xa' self-insert\n"); s.expect(b'ZPROOF> ')
            s.send(b'\x18'); time.sleep(.03); s.request(1)
            s.wait('QUEUED',1); s.no_apply(1)
            s.cancel(1); s.wait('CANCELLED',1)
            s.send(b'a')
        run('guard-consumed-KEYS-rejects-prefix', guarded_prefix, guard=True)

        def operator(s):
            # vi delete operator has consumed d; its movement reader starts a
            # fresh getkeycmd and may expose KEYS='' again while still active.
            s.send(b'\x1b'); time.sleep(.03)
            s.send(b'd'); time.sleep(.03)
            s.request(1)
            report=s.wait('APPLIED',1)
            print('COUNTEREXAMPLE vi operator accepted with state:',report[2])
            assert report[3]==str(s.target)
            s.send(b'w')
        run('COUNTEREXAMPLE-vi-operator-after-KEYS-guard',operator,mode='vi',guard=True)

        def simultaneous(s):
            os.kill(s.pid,signal.SIGSTOP)  # deterministic HOST test scheduling only
            try:
                s.send('print -r -- ORDER:')
                s.request(1)
            finally: os.kill(s.pid,signal.SIGCONT)
            s.wait('QUEUED',1); s.no_apply(1)
            s.send('"$PWD"\n')
            s.expect(os.fsencode('ORDER:'+str(s.initial))+b'\r\n')
            s.wait('APPLIED',1)
        run('simultaneous-tty-control-prefers-user-typeahead',simultaneous,guard=True)

        def paste(s):
            s.send(b'\x1b[200~print -r -- "PASTE:$PWD"')
            time.sleep(.03); s.request(1)
            queued=s.wait('QUEUED',1); s.no_apply(1)
            s.send(b'\x1b[201~\n')
            s.expect(os.fsencode('PASTE:'+str(s.initial))+b'\r\n')
            s.wait('APPLIED',1)
        run('bracketed-paste-preserves-user-command',paste,guard=True)

        def macro(s):
            s.send("bindkey -s '^Xq' 'print -r -- \"MACRO:$PWD\"^M'\n")
            s.expect(b'ZPROOF> ')
            os.kill(s.pid,signal.SIGSTOP)
            try:
                s.request(1); s.send(b'\x18q')
            finally: os.kill(s.pid,signal.SIGCONT)
            s.expect(os.fsencode('MACRO:'+str(s.initial))+b'\r\n')
            s.wait('APPLIED',1)
        run('pushed-macro-typeahead-runs-before-navigation',macro,guard=True)

        def recursive(s):
            s.send("fx_recursive() { zle recursive-edit; }; zle -N fx_recursive; bindkey '^Xr' fx_recursive\n")
            s.expect(b'ZPROOF> '); s.send(b'\x18r'); time.sleep(.03)
            s.request(1); report=s.wait('QUEUED',1); s.no_apply(1)
            assert report[2].split(',')[5]=='1', report
            s.send(b'\x04')  # scripted USER exits recursive editor; not a navigation signal
            s.wait('APPLIED',1)
        run('recursive-editor-rejects-navigation',recursive,guard=True)

        def search(s):
            s.send(b'\x12'); time.sleep(.03); s.request(1)
            report=s.wait('APPLIED',1)
            print('COUNTEREXAMPLE incremental search accepted with state:',report[2])
            s.send(b'\x1b')
        run('COUNTEREXAMPLE-emacs-incremental-search',search,guard=True)

        def supersede(s):
            s.send('print -r -- HELD:'); s.expect(b'HELD:')
            s.request(10); s.wait('QUEUED',10)
            s.request(11,s.initial); s.wait('SUPERSEDED',10); s.wait('QUEUED',11)
            s.cancel(10); s.wait('NOT_PENDING',10)
            s.request(9); s.wait('STALE',9)
            s.cancel(11); s.wait('CANCELLED',11)
            s.send('done\n'); s.expect(b'HELD:done\r\n')
            s.no_apply(10); s.no_apply(11)
        run('supersession-stale-and-cancel-correlation',supersede,guard=True)

        def cancel_busy(s):
            s.send('print -r -- BUSY_READY; IFS= read -r reply; print -r -- "BUSY:$reply"\n')
            s.expect(b'BUSY_READY\r\n')
            s.request(1); s.cancel(1); s.no_apply(1)
            s.send('still-live\n'); s.expect(b'BUSY:still-live\r\n')
            s.wait('CANCELLED',1); s.no_apply(1)
        run('busy-queued-cancel-drained-before-apply',cancel_busy,guard=True)

        def stdout_forgery(s):
            s.send("print -r -- 'APPLIED|99||/fake'; print -n -- $'\\e]7;file://host/fake\\a'; print -r -- STDOUT_DONE\n")
            s.expect(b'STDOUT_DONE\r\n')
            s.sock.send(b'STATE|1|')
            assert s.wait('STATE',1)[3]==str(s.initial)
            assert not any(m[:2]==('APPLIED',99) for m in s.messages)
        run('stdout-and-OSC-cannot-acknowledge-navigation',stdout_forgery,guard=True)
    print('RESULT: REJECTED candidate safety gate; three counterexamples reproduced; host only')


if __name__ == '__main__':
    main()
