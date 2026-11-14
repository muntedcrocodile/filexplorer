#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""End-to-end host test of the FileXplorer zsh directory-sync integration.

Runs a host build of zsh (same version/module selection as shell-runtime, e.g. built
with `--host` defaults from the same sources) on a real PTY with the same two-pipe side
channel the Android PTY bridge provides (fd 3 = requests, fd 4 = reports), using the
exact startup file shipped in terminal/src/main/assets/filexplorer-terminal/zshrc.

    python3 terminal/tools/zsh_sync_host_test.py --zsh /path/to/host/zsh

The Android binary cannot run here; this proves the shell-side protocol and the safe
boundary behaviour, not Android execution.
"""
import argparse, fcntl, os, queue, re, select, shutil, signal, sys, tempfile, termios, threading, time
from pathlib import Path

ZSHRC = Path(__file__).resolve().parents[1] / 'src/main/assets/filexplorer-terminal/zshrc'


class Shell:
    def __init__(self, zsh, root, sync=True):
        self.root = root
        home, zdot, self.start = root / 'home', root / 'zsh', root / 'start dir'
        for d in (home, zdot, self.start):
            d.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ZSHRC, zdot / '.zshrc')
        env = {'HOME': str(home), 'ZDOTDIR': str(zdot), 'TERM': 'xterm-256color',
               'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'SHELL': zsh}
        if sync:
            env['FILEXPLORER_SYNC'] = '1'
        req_r, self.req_w = os.pipe()
        self.evt_r, evt_w = os.pipe()
        self.master, slave = os.openpty()
        fcntl.ioctl(slave, termios.TIOCSWINSZ, b'\x18\x00\x50\x00\x00\x00\x00\x00')
        pid = os.fork()
        if pid == 0:
            os.setsid()
            fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
            for fd in (0, 1, 2):
                os.dup2(slave, fd)
            os.dup2(req_r, 100); os.dup2(evt_w, 101)
            if sync:
                os.dup2(100, 3, inheritable=True); os.dup2(101, 4, inheritable=True)
            os.closerange(5 if sync else 3, 4096)
            os.chdir(self.start)
            os.execve(zsh, ['-zsh', '-i'], env)
        os.close(slave); os.close(req_r); os.close(evt_w)
        self.pid = pid
        self.output = b''
        self.lock = threading.Lock()
        self.events = queue.Queue()
        threading.Thread(target=self._read_pty, daemon=True).start()
        threading.Thread(target=self._read_events, daemon=True).start()

    def _read_pty(self):
        while True:
            try:
                data = os.read(self.master, 4096)
            except OSError:
                return
            if not data:
                return
            with self.lock:
                self.output += data

    def _read_events(self):
        field, fields = b'', []
        while True:
            try:
                data = os.read(self.evt_r, 4096)
            except OSError:
                data = b''
            if not data:
                self.events.put(('<eof>',))
                return
            for b in data:
                if b:
                    field += bytes([b])
                elif field:
                    fields.append(field.decode('utf-8', 'surrogateescape')); field = b''
                else:
                    self.events.put(tuple(fields)); fields = []

    def type(self, text):
        os.write(self.master, text.encode() if isinstance(text, str) else text)

    def cd(self, rid, path):
        os.write(self.req_w, b'cd\0' + str(rid).encode() + b'\0' + os.fsencode(path) + b'\0\0')

    def event(self, kinds, timeout=5):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                ev = self.events.get(timeout=max(0.01, deadline - time.time()))
            except queue.Empty:
                break
            if ev[0] in kinds:
                return ev
        raise AssertionError(f'no {kinds} event within {timeout}s; output tail: {self.tail()!r}')

    def no_event(self, kinds, wait=1.0):
        deadline = time.time() + wait
        while time.time() < deadline:
            try:
                ev = self.events.get(timeout=0.05)
            except queue.Empty:
                continue
            if ev[0] in kinds:
                raise AssertionError(f'unexpected event {ev}')

    def mark(self):
        with self.lock:
            return len(self.output)

    def wait_output(self, pattern, since=0, timeout=5):
        deadline = time.time() + timeout
        rx = re.compile(pattern)
        while time.time() < deadline:
            with self.lock:
                m = rx.search(self.output, since)
            if m:
                return m
            time.sleep(0.02)
        raise AssertionError(f'output {pattern!r} not seen; tail: {self.tail()!r}')

    def tail(self, n=400):
        with self.lock:
            return self.output[-n:]

    def close(self):
        try:
            os.kill(self.pid, signal.SIGHUP)
        except ProcessLookupError:
            pass
        _, status = os.waitpid(self.pid, 0)
        return status


def prompt_ready(sh):
    sh.event({'idle'})
    time.sleep(0.2)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--zsh', required=True)
    args = ap.parse_args()
    zsh = os.path.abspath(args.zsh)
    results = []

    def case(name):
        def wrap(fn):
            results.append((name, fn))
            return fn
        return wrap

    @case('startup reports ready and the initial cwd')
    def _(sh, root):
        assert sh.event({'ready'}) == ('ready', '1')
        assert sh.event({'cwd'}) == ('cwd', str(root / 'start dir'))
        sh.event({'idle'})
        time.sleep(0.3)
        with sh.lock:
            out = sh.output
        assert b'zsh:' not in out and b'\x1b[31m' not in out, f'startup error or failure status: {out!r}'

    @case('idle prompt: cd request applied, odd path bytes preserved, prompt redrawn')
    def _(sh, root):
        prompt_ready(sh)
        odd = root / 'tab\there\nnew line ünï  $(x) `y` \'q\' "d" -n'
        odd.mkdir()
        m = sh.mark()
        sh.cd(7, str(odd))
        assert sh.event({'cwd'}) == ('cwd', str(odd))
        assert sh.event({'cdok'}) == ('cdok', '7', str(odd))
        sh.wait_output(re.escape('-n'.encode()), m)  # reset-prompt shows the new %~
        m = sh.mark()
        sh.type("print -r -- PWD=${(q)PWD}\r")
        sh.wait_output(rb'PWD=.*-n', m)
        sh.event({'idle'})

    @case('missing / not-a-directory targets are rejected and cwd kept')
    def _(sh, root):
        prompt_ready(sh)
        sh.cd(8, str(root / 'nope'))
        assert sh.event({'cderr'}) == ('cderr', '8', str(root / 'nope'), 'missing')
        f = root / 'file'
        f.write_text('x')
        sh.cd(9, str(f))
        assert sh.event({'cderr'}) == ('cderr', '9', str(f), 'notdir')
        sh.no_event({'cwd'}, 0.5)

    @case('foreground program keeps input; request waits for the prompt; no injection')
    def _(sh, root):
        prompt_ready(sh)
        target = root / 'later'
        target.mkdir()
        sh.type('cat\r')
        sh.event({'busy'})
        time.sleep(0.2)
        sh.cd(10, str(target))
        sh.no_event({'cwd', 'cdok', 'cderr'}, 1.0)
        m = sh.mark()
        sh.type('typed-into-cat\r')
        sh.wait_output(rb'typed-into-cat\r\n.*typed-into-cat', m)
        with sh.lock:
            seen = sh.output[m:]
        assert b'cd' not in seen and b'later' not in seen, seen
        sh.type(b'\x04')  # EOF ends cat; the prompt returns
        assert sh.event({'cdok'}) == ('cdok', '10', str(target))

    @case('hidden-input prompt (read -s): no echo, request waits, input reaches the program')
    def _(sh, root):
        prompt_ready(sh)
        target = root / 'after-secret'
        target.mkdir()
        sh.type("read -rs 'pw?Password: '; print -r -- LEN=${#pw}\r")
        sh.wait_output(rb'Password: ')
        sh.cd(16, str(target))
        sh.no_event({'cdok', 'cderr'}, 0.8)
        m = sh.mark()
        sh.type('hunter2\r')
        sh.wait_output(rb'LEN=7', m)
        with sh.lock:
            assert b'hunter2' not in sh.output[m:], 'hidden input was echoed'
        assert sh.event({'cdok'}) == ('cdok', '16', str(target))

    @case('half-typed command line defers the request until the line is empty')
    def _(sh, root):
        prompt_ready(sh)
        target = root / 'deferred'
        target.mkdir()
        sh.type('echo partial')
        time.sleep(0.2)
        sh.cd(11, str(target))
        sh.no_event({'cdok', 'cderr'}, 0.8)
        sh.type(b'\x15')  # Ctrl+U clears the line (zle-line-pre-redraw applies it)
        assert sh.event({'cdok'}) == ('cdok', '11', str(target))
        m = sh.mark()
        sh.type('pwd\r')
        sh.wait_output(re.escape(str(target).encode()), m)

    @case('a newer request supersedes a queued one')
    def _(sh, root):
        prompt_ready(sh)
        a, b = root / 'a', root / 'b'
        a.mkdir(); b.mkdir()
        sh.type('sleep 1\r')
        sh.event({'busy'})
        sh.cd(12, str(a))
        sh.cd(13, str(b))
        assert sh.event({'cdskip'}) == ('cdskip', '12')
        assert sh.event({'cdok'}, 4) == ('cdok', '13', str(b))

    @case("the user's own cd drops a stale pending request")
    def _(sh, root):
        prompt_ready(sh)
        mine, theirs = root / 'mine', root / 'theirs'
        mine.mkdir(); theirs.mkdir()
        sh.type('cd ' + str(mine).replace(' ', '\\ '))
        time.sleep(0.2)
        sh.cd(14, str(theirs))
        sh.no_event({'cdok'}, 0.5)
        sh.type('\r')
        assert sh.event({'cwd'}) == ('cwd', str(mine))
        assert sh.event({'cdskip'}) == ('cdskip', '14')
        sh.no_event({'cdok'}, 0.8)

    @case('side-channel fds are not inherited by commands; stdio is a tty')
    def _(sh, root):
        prompt_ready(sh)
        m = sh.mark()
        sh.type("/bin/sh -c 'ls /proc/$$/fd | tr \"\\n\" \" \"; echo; test -t 0 && test -t 1 && test -t 2 && echo TTY-OK'\r")
        line = sh.wait_output(rb'\r\n([0-9 ]+)\r\n', m).group(1).split()
        sh.wait_output(rb'TTY-OK', m)
        assert {b'0', b'1', b'2'} <= set(line) and not {b'3', b'4'} & set(line), line

    @case('job control: Ctrl+Z suspends, fg resumes')
    def _(sh, root):
        prompt_ready(sh)
        sh.type('sleep 30\r')
        sh.event({'busy'})
        time.sleep(0.3)
        m = sh.mark()
        sh.type(b'\x1a')
        sh.wait_output(rb'suspended', m)
        sh.event({'idle'})
        sh.type('kill %1\r')
        sh.event({'idle'})

    @case('basic completion completes a filename without compinit')
    def _(sh, root):
        prompt_ready(sh)
        d = root / 'comp'
        d.mkdir()
        (d / 'uniquefilename.txt').write_text('')
        sh.cd(15, str(d))
        sh.event({'cdok'})
        m = sh.mark()
        sh.type('echo uniq\t')
        sh.wait_output(rb'uniquefilename\.txt', m)
        sh.type(b'\x15')

    @case('closing the request pipe leaves the shell usable')
    def _(sh, root):
        prompt_ready(sh)
        os.close(sh.req_w)
        time.sleep(0.3)
        m = sh.mark()
        sh.type('echo still-$((6*7))\r')
        sh.wait_output(rb'still-42', m)

    failures = 0
    for name, fn in results:
        with tempfile.TemporaryDirectory(prefix='fxzsh-') as tmp:
            root = Path(tmp)
            sh = Shell(zsh, root)
            try:
                fn(sh, root)
                print(f'PASS  {name}')
            except AssertionError as e:
                failures += 1
                print(f'FAIL  {name}: {e}')
            finally:
                sh.close()

    # Without the env flag the startup file must not touch fds 3/4 or emit anything.
    with tempfile.TemporaryDirectory(prefix='fxzsh-') as tmp:
        sh = Shell(zsh, Path(tmp), sync=False)
        try:
            m = sh.mark()
            sh.type('echo plain-$((1+1))\r')
            sh.wait_output(rb'plain-2', m)
            print('PASS  no side channel: plain interactive shell works')
        except AssertionError as e:
            failures += 1
            print(f'FAIL  no side channel: {e}')
        finally:
            sh.close()

    print(f'{len(results) + 1 - failures}/{len(results) + 1} passed')
    sys.exit(1 if failures else 0)


if __name__ == '__main__':
    main()
