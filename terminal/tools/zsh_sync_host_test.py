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
import argparse, fcntl, os, queue, re, select, shutil, signal, struct, subprocess, sys, tempfile, termios, threading, time
from pathlib import Path

ZSHRC = Path(__file__).resolve().parents[1] / 'src/main/assets/filexplorer-terminal/zshrc'


class Shell:
    def __init__(self, zsh, root, sync=True, deny=None, personal=None, columns=80):
        self.root = root
        home, zdot, self.start = root / 'home', root / 'zsh', root / 'start dir'
        for d in (home, zdot, self.start):
            d.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ZSHRC, zdot / '.zshrc')
        if personal:
            (home / '.zshrc').write_text(personal)
        if deny:
            (zdot / '.zshenv').write_text(
                'sysopen() { [[ ${@[-1]} != /proc/self/fd/' + str(deny) +
                ' ]] && builtin sysopen "$@" }\n')
        env = {'HOME': str(home), 'ZDOTDIR': str(zdot), 'TERM': 'xterm-256color',
               'PATH': '/usr/bin:/bin', 'LANG': 'C.UTF-8', 'SHELL': zsh}
        if sync:
            env['FILEXPLORER_SYNC'] = '1'
        req_r, self.req_w = os.pipe()
        self.evt_r, evt_w = os.pipe()
        self.master, slave = os.openpty()
        fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack('HHHH', 24, columns, 0, 0))
        # Use a fresh interpreter for the fd mapping, never Python code
        # running after fork with locks inherited from reader threads.
        setup = """
import fcntl, os, sys, termios
slave, requests, reports = map(int, sys.argv[1:])
fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
for fd in (0, 1, 2):
    os.dup2(slave, fd)
if 'FILEXPLORER_SYNC' in os.environ:
    os.dup2(requests, 100)
    os.dup2(reports, 101)
    os.dup2(100, 3)
    os.dup2(101, 4)
os.closerange(5 if 'FILEXPLORER_SYNC' in os.environ else 3, max(slave, requests, reports, 101) + 1)
# -d (NO_GLOBAL_RCS) makes a distro zsh match the packaged build, which has no
# global rc directory (--enable-etcdir=/nonexistent), so system startup files
# such as Ubuntu's global compinit can't change the protocol run. The global
# zshenv (/etc/zshenv, /etc/zsh/zshenv on Debian) is still read by design; -d
# is a no-op for the pinned host build.
os.execve(os.environ['SHELL'], ['-zsh', '-i', '-d'], os.environ)
"""
        self.child = subprocess.Popen(
            [sys.executable, '-I', '-c', setup, str(slave), str(req_r), str(evt_w)],
            start_new_session=True, cwd=self.start, env=env, pass_fds=(slave, req_r, evt_w))
        os.close(slave); os.close(req_r); os.close(evt_w)
        self.output = b''
        self.lock = threading.Lock()
        self.events = queue.Queue()
        self.stop = threading.Event()
        self.readers = [threading.Thread(target=fn, daemon=True)
                        for fn in (self._read_pty, self._read_events)]
        for thread in self.readers:
            thread.start()

    def readable(self, fd):
        while not self.stop.is_set():
            if select.select([fd], [], [], 0.1)[0]:
                return True
        return False

    def _read_pty(self):
        while self.readable(self.master):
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
        while self.readable(self.evt_r):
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
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                ev = self.events.get(timeout=max(0.01, deadline - time.monotonic()))
            except queue.Empty:
                break
            if ev[0] in kinds:
                return ev
        raise AssertionError(f'no {kinds} event within {timeout}s; output tail: {self.tail()!r}')

    def no_event(self, kinds, wait=1.0):
        deadline = time.monotonic() + wait
        while time.monotonic() < deadline:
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
        deadline = time.monotonic() + timeout
        rx = re.compile(pattern)
        while time.monotonic() < deadline:
            with self.lock:
                m = rx.search(self.output, since)
            if m:
                return m
            time.sleep(0.02)
        raise AssertionError(f'output {pattern!r} not seen; tail: {self.tail()!r}')

    def tail(self, n=400):
        with self.lock:
            return self.output[-n:]

    def close_requests(self):
        if self.req_w is not None:
            os.close(self.req_w)
            self.req_w = None

    def close(self):
        self.stop.set()
        self.close_requests()
        for thread in self.readers:
            thread.join(1)
        os.close(self.master)
        os.close(self.evt_r)
        self.child.send_signal(signal.SIGHUP)
        try:
            status = self.child.wait(timeout=0.5)
        except subprocess.TimeoutExpired:
            self.child.kill()
            status = self.child.wait(timeout=2)
        assert not any(t.is_alive() for t in self.readers), 'reader failed to stop'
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

    def case(name, **options):
        def wrap(fn):
            results.append((name, fn, options))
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

        # Count actual prompt colour prefixes, excluding the OSC title.
        assert out.count(b'\x1b[32m') == 1 and b'\x1b[7m%' not in out, out

    @case('partial startup line survives', personal="print -rn -- partial-startup\n")
    def _(sh, root):
        prompt_ready(sh)
        sh.wait_output(rb'partial-startup {70,80}\r.*\x1b\[32m')

    @case('personal prompt_sp choice survives first command', personal="unsetopt prompt_sp\n")
    def _(sh, root):
        prompt_ready(sh)
        sh.type('[[ ! -o prompt_sp ]] && print personal-$((2+3))\r')
        sh.wait_output(rb'personal-5')

    for denied in (3, 4):
        @case(f'denied reopen of fd {denied} disables sync and closes both pipes', deny=denied)
        def _(sh, root):
            assert sh.event({'ready', 'cwd', '<eof>'}) == ('<eof>',)
            try:
                sh.cd(1, root)
                raise AssertionError('request reader leaked')
            except BrokenPipeError:
                pass
            sh.type('echo usable-$((1+2))\r')
            sh.wait_output(rb'usable-3')

    @case('subshell, command substitution and background function cannot publish cwd')
    def _(sh, root):
        prompt_ready(sh)
        sh.type('f() { cd /; }; (cd /); x=$(cd /); f & wait\r')
        assert sh.event({'cwd', 'idle'}) == ('idle',)
        sh.no_event({'cwd'}, 0.2)

    # The prompt shows the temporary folder's path. With a long one, typed text wraps at 80
    # columns, and zsh redraws it in pieces. Cases that look for typed text use a wide terminal.
    @case('deferred cd waits for typeahead at line-init', columns=1000)
    def _(sh, root):
        prompt_ready(sh)
        sh.type('sleep 1')
        sh.wait_output(rb'sleep 1')
        sh.cd(20, root)
        sh.cd(21, root)
        sh.event({'cdskip'})
        sh.type('\r')
        sh.event({'busy'})
        sh.type('print -r -- here=$PWD\r')
        sh.wait_output(rb'here=' + re.escape(os.fsencode(sh.start)))
        assert sh.event({'cdok'}) == ('cdok', '21', str(root))

    @case('immediate request after bracketed paste waits for the pasted command')
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x1b[200~print -r -- paste=$PWD\x1b[201~')
        sh.cd(22, root)
        sh.no_event({'cwd', 'cdok'}, 0.3)
        sh.type('\r')
        sh.wait_output(rb'paste=' + re.escape(os.fsencode(sh.start)))
        assert sh.event({'cdok'}) == ('cdok', '22', str(root))

    # ZLE ends an incomplete paste after KEYTIMEOUT (normally 400 ms).
    # Keep it active across the deliberate pause even on a busy host.
    @case('request during a paused bracketed paste waits for the command',
          personal="KEYTIMEOUT=500\n")
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x1b[200~')
        time.sleep(0.15)
        sh.cd(23, root)
        sh.cd(24, root)
        assert sh.event({'cdok', 'cdskip'}) == ('cdskip', '23')
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'print -r -- paused=$PWD\x1b[201~\r')
        sh.wait_output(rb'paused=' + re.escape(os.fsencode(sh.start)))
        assert sh.event({'cdok'}) == ('cdok', '24', str(root))

    @case('request after a key prefix waits for the binding to complete',
          personal="KEYTIMEOUT=500\nbindkey -s '^Xq' 'print -r -- binding=$PWD'\n")
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x18')
        time.sleep(0.15)
        sh.cd(25, root)
        sh.cd(26, root)
        assert sh.event({'cdok', 'cdskip'}) == ('cdskip', '25')
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'q\r')
        sh.wait_output(rb'binding=' + re.escape(os.fsencode(sh.start)))
        assert sh.event({'cdok'}) == ('cdok', '26', str(root))

    for insert in (False, True):
        @case('idle vi prompt drains requests after ' + ('Esc i' if insert else 'Esc'),
              personal='bindkey -v\nKEYTIMEOUT=10\n'
                       'mark-map() { print -r -- "map-$KEYMAP"; }\nzle -N zle-keymap-select mark-map\n')
        def _(sh, root, insert=insert):
            prompt_ready(sh)
            sh.type(b'\x1b')
            sh.wait_output(rb'map-vicmd')
            if insert:
                mark = sh.mark()
                sh.type(b'i')
                sh.wait_output(rb'map-main', mark)
            sh.cd(33, root)
            assert sh.event({'cwd'}) == ('cwd', str(root))
            assert sh.event({'cdok'}) == ('cdok', '33', str(root))

    @case('empty incremental search defers cd across a clear-screen redraw')
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x12')  # Ctrl+R
        sh.wait_output(rb'bck-i-search:')
        sh.cd(34, root)
        sh.cd(35, root)
        assert sh.event({'cwd', 'cdok', 'cdskip'}) == ('cdskip', '34')
        mark = sh.mark()
        sh.type(b'\x0c')  # Ctrl+L
        sh.wait_output(rb'bck-i-search:', mark)
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'\x07')  # Ctrl+G leaves the search
        assert sh.event({'cwd'}) == ('cwd', str(root))
        assert sh.event({'cdok'}) == ('cdok', '35', str(root))

    @case('named-command minibuffer keeps the original cwd until the widget returns',
          personal='observe-dir() { print -r -- "$PWD" > "$HOME/observed"; }\nzle -N observe-dir\n')
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x1bx')
        sh.wait_output(rb'execute: ')
        sh.cd(27, root)
        sh.cd(28, root)
        assert sh.event({'cdok', 'cdskip'}) == ('cdskip', '27')
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'observe-dir\r')
        assert sh.event({'cdok'}) == ('cdok', '28', str(root))
        assert (root / 'home' / 'observed').read_text().strip() == str(sh.start)

    @case('describe-key waits for the requested key before applying cd',
          personal='bindkey "^Xt" describe-key-briefly\n')
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x18t')
        sh.wait_output(rb'Describe key briefly:')
        sh.cd(29, root)
        sh.cd(30, root)
        assert sh.event({'cdok', 'cdskip'}) == ('cdskip', '29')
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'a')
        assert sh.event({'cdok'}) == ('cdok', '30', str(root))

    @case('read-command invoked by a widget keeps its key and original cwd',
          personal='observe-key() { print -r -- waiting-for-key; zle read-command && '
                   'print -r -- "$REPLY $PWD" > "$HOME/key"; }\n'
                   'zle -N observe-key\nbindkey "^Xr" observe-key\n')
    def _(sh, root):
        prompt_ready(sh)
        sh.type(b'\x18r')
        sh.wait_output(rb'waiting-for-key')
        sh.cd(31, root)
        sh.cd(32, root)
        assert sh.event({'cdok', 'cdskip'}) == ('cdskip', '31')
        sh.no_event({'cwd', 'cdok'}, 0.2)
        sh.type(b'a')
        assert sh.event({'cdok'}) == ('cdok', '32', str(root))
        assert (root / 'home' / 'key').read_text().strip() == 'self-insert ' + str(sh.start)

    @case('cleanup escalates when the shell ignores HUP')
    def _(sh, root):
        prompt_ready(sh)
        sh.type("trap '' HUP; print armed-$((4+5))\r")
        sh.wait_output(rb'armed-9')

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
        # Probe fds 3-9 with a builtin redirection in sh itself. Listing
        # /proc/<pid>/fd through a pipeline or a child races: sh holds the
        # pipe's own fds (3/4) while the lister reads the table. `true`, not
        # the special builtin `:`, whose redirection error would exit sh;
        # dash keeps its own saved fds at 10 and up. The shell's cloexec
        # copies (_fx_in/_fx_out, 10 and up) are checked by number, directly.
        sh.type("/bin/sh -c 'for f in 3 4 5 6 7 8 9; do { true >&$f; } 2>/dev/null"
                " && printf \"%s \" $f; done; for f; do test -e /proc/$$/fd/$f"
                " && printf \"%s \" $f; done; echo END-$((2+3));"
                " test -t 0 && test -t 1 && test -t 2 && echo TTY-OK' sh $_fx_in $_fx_out\r")
        line = sh.wait_output(rb'\r\n([0-9 ]*)END-5\r\n', m).group(1).split()
        sh.wait_output(rb'TTY-OK', m)
        assert line == [], line

    @case('job control: Ctrl+Z suspends, fg resumes')
    def _(sh, root):
        prompt_ready(sh)
        sh.type('cat\r')
        sh.event({'busy'})
        time.sleep(0.3)
        m = sh.mark()
        sh.type(b'\x1a')
        sh.wait_output(rb'suspended', m)
        sh.event({'idle'})
        sh.type('fg\r')
        sh.event({'busy'})
        sh.wait_output(rb'\[1\].*continued', m)
        sh.type('resumed-cat\r')
        sh.wait_output(rb'resumed-cat\r\nresumed-cat', m)
        sh.type(b'\x04')
        sh.event({'idle'})

    @case('basic completion completes a filename without compinit', columns=1000)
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
        sh.close_requests()
        time.sleep(0.3)
        m = sh.mark()
        sh.type('echo still-$((6*7))\r')
        sh.wait_output(rb'still-42', m)

    failures = 0
    for name, fn, options in results:
        with tempfile.TemporaryDirectory(prefix='fxzsh-') as tmp:
            root = Path(tmp)
            sh = Shell(zsh, root, **options)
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
            assert sh.events.get(timeout=5) == ('<eof>',)
            sh.type("/bin/sh -c 'test ! -e /proc/$$/fd/3 && test ! -e /proc/$$/fd/4 && echo plain-$((1+1))'\r")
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
