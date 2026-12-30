#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""End-to-end host test of the FileXplorer fish directory-sync integration and history search.

Runs a host build of the patched fish on a real PTY with the same private channel as in the app
(a file for the newest request, fd 4 for reports) and the exact startup file shipped in
terminal/src/main/assets/filexplorer-terminal/filexplorer.fish.

    python3 shell-runtime/tools/build_fish.py --host /path/to/folder
    python3 terminal/tools/fish_sync_host_test.py --fish /path/to/folder/fish [--atuin /path/to/folder/atuin]
                                                  [--only TEXT] [--rounds N] [--linux FOLDER]

With --linux the same shell runs inside the small Linux system under PRoot, as in the Linux
terminal of the app. FOLDER comes from "build_linux.py --host".

While a request waits, the test sends the wake-up signal every few milliseconds, whether the shell
is idle or not. The app is much more careful, so a pass here does not depend on its timing.

The Android binary cannot run here: this proves the shell's side, not Android execution.
"""
import argparse, collections, fcntl, os, re, select, shutil, signal, struct, subprocess, sys, tempfile, termios, threading, time
from pathlib import Path

CONFIG = Path(__file__).resolve().parents[1] / 'src/main/assets/filexplorer-terminal/filexplorer.fish'
VI = 'fish_vi_key_bindings\n'


LINUX = None  # folder with proot, proot_loader and the unpacked system
LIBRARIES = ['/lib64', '/usr/lib/x86_64-linux-gnu', '/lib/x86_64-linux-gnu']  # for the fish of this machine


def linux_command(fish, root, home, start):
    command = [str(LINUX / 'proot'), '-0', '--link2symlink', '--kill-on-exit', '-r', str(LINUX / 'system')]
    for folder in ['/dev', '/proc', '/sys', str(root), str(home), str(Path(fish).parent), *filter(os.path.exists, LIBRARIES)]:
        command += ['-b', folder]
    return [*command, '-w', str(start), fish, '-l', '-i']


class Fish:
    def __init__(self, fish, root, sync=True, personal='', atuin=None, hooks=None, home=None):
        self.root, self.start = root, root / 'start dir'
        self.home = home or root / 'home'
        vendor, bin_, user = root / 'share/fish/vendor_conf.d', root / 'bin', self.home / '.config/fish'
        for d in (self.home, self.start, vendor, bin_, user):
            d.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(CONFIG, vendor / 'filexplorer.fish')
        (user / 'config.fish').write_text(personal)
        env = {'HOME': str(self.home), 'TERM': 'xterm-256color', 'PATH': f'{bin_}:/usr/bin:/bin', 'LANG': 'C.UTF-8',
               'SHELL': fish, 'XDG_DATA_DIRS': str(root / 'share')}
        if sync:
            env.update(FILEXPLORER_SYNC='1', FILEXPLORER_REQUESTS=str(root / 'request'))
        if hooks:
            env['FILEXPLORER_ATUIN'] = str(hooks)
            settings = self.home / '.config/atuin'
            settings.mkdir(exist_ok=True)
            (settings / 'config.toml').write_text('auto_sync = false\nupdate_check = false\nenter_accept = false\n')
        if atuin:
            (bin_ / 'atuin').symlink_to(atuin)
        req_r, self.req_w = os.pipe()
        self.evt_r, evt_w = os.pipe()
        self.master, slave = os.openpty()
        fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack('HHHH', 24, 200, 0, 0))
        if LINUX:
            env.update(PROOT_LOADER=str(LINUX / 'proot_loader'), PROOT_TMP_DIR=str(root), PATH=f'{bin_}:/usr/bin:/bin:/sbin')
        command = linux_command(fish, root, self.home, self.start) if LINUX else [fish, '-fish', '-i']
        setup = """
import fcntl, os, sys, termios
slave, requests, reports = map(int, sys.argv[1:4])
command = sys.argv[4:]
fcntl.ioctl(slave, termios.TIOCSCTTY, 0)
for fd in (0, 1, 2):
    os.dup2(slave, fd)
if 'FILEXPLORER_SYNC' in os.environ:
    os.dup2(requests, 100)
    os.dup2(reports, 101)
    os.dup2(100, 3)
    os.dup2(101, 4)
os.closerange(5 if 'FILEXPLORER_SYNC' in os.environ else 3, max(slave, requests, reports, 101) + 1)
os.execve(command[0], command[0 if command[0].endswith('proot') else 1:], os.environ)
"""
        self.child = subprocess.Popen(
            [sys.executable, '-I', '-c', setup, str(slave), str(req_r), str(evt_w), *command],
            start_new_session=True, cwd=self.start, env=env, pass_fds=(slave, req_r, evt_w))
        os.close(slave); os.close(req_r); os.close(evt_w)
        self.output, self.lock = b'', threading.Lock()
        self.log, self.position, self.news = [], 0, threading.Condition()
        self.waiting, self.woken = None, 0
        self.stop = threading.Event()
        self.readers = [threading.Thread(target=fn, daemon=True)
                        for fn in (self._read_pty, self._read_reports, self._wake)]
        for thread in self.readers:
            thread.start()

    def readable(self, fd):
        while not self.stop.is_set():
            if select.select([fd], [], [], 0.1)[0]:
                return True
        return False

    def _read_pty(self):
        answered = 0
        while self.readable(self.master):
            try:
                data = os.read(self.master, 65536)
            except OSError:
                return
            if not data:
                return
            with self.lock:
                self.output += data
                output = self.output
            # Answer as the app's emulator does: device attributes and cursor position.
            for query in re.compile(rb'\x1b\[(0?c|6n)').finditer(output, answered):
                os.write(self.master, b'\x1b[1;1R' if query[1] == b'6n' else b'\x1b[?64;1;2;6;9;15;18;21;22c')
                answered = query.end()

    def _read_reports(self):
        rest = b''
        while self.readable(self.evt_r):
            try:
                data = os.read(self.evt_r, 65536)
            except OSError:
                data = b''
            if not data:
                self._report(('<eof>',))
                return
            rest += data
            while (end := rest.find(b'\0\0')) >= 0:
                self._report(tuple(f.decode('utf-8', 'surrogateescape') for f in rest[:end].split(b'\0')))
                rest = rest[end + 2:]

    def _report(self, event):
        with self.news:
            self.log.append(event)
            if event[0] in ('cdok', 'cderr', 'cdskip') and event[1] == self.waiting:
                self.waiting = None
            self.news.notify_all()

    def _wake(self):
        while not self.stop.wait(0.003):
            pid = next((int(e[2]) for e in self.log if e[0] == 'ready' and len(e) > 2), None)
            if pid and self.waiting:
                try:
                    os.kill(pid, signal.SIGURG)
                    self.woken += 1
                except ProcessLookupError:
                    return

    def type(self, text):
        os.write(self.master, text.encode() if isinstance(text, str) else text)

    def interrupt(self):
        """Presses Ctrl+C until the waiting request is answered, as a user does whose line stays.

        A function that runs takes a Ctrl+C for itself, and the wake-ups start one every few milliseconds.
        The text then stays and the request waits, which is right. A lost request is never answered.
        """
        for _ in range(40):
            self.type(b'\x03')
            with self.news:
                if self.news.wait_for(lambda: self.waiting is None, 0.25):
                    return

    def cd(self, rid, path):
        self.waiting = str(rid)
        new = self.root / 'request.new'
        new.write_bytes(b'cd\0' + str(rid).encode() + b'\0' + os.fsencode(path) + b'\0\0')
        new.rename(self.root / 'request')

    def event(self, kinds, timeout=60):
        deadline = time.monotonic() + timeout
        with self.news:
            while True:
                while self.position < len(self.log):
                    self.position += 1
                    if self.log[self.position - 1][0] in kinds:
                        return self.log[self.position - 1]
                if not self.news.wait(max(0, deadline - time.monotonic())) and time.monotonic() >= deadline:
                    raise AssertionError(f'no {kinds} event within {timeout}s; output tail: {self.tail()!r}')

    def no_event(self, kinds, wait=0.6):
        try:
            event = self.event(kinds, wait)
        except AssertionError:
            return
        raise AssertionError(f'unexpected event {event}')

    def done(self, rid):
        return any(e[0] in ('cdok', 'cderr') and e[1] == str(rid) for e in self.log)

    def cwd(self):
        if LINUX:  # PRoot only imitates the folder, so ask what the shell reported
            return next(e[1] for e in reversed(self.log) if e[0] == 'cwd')
        return os.readlink(f'/proc/{self.child.pid}/cwd')

    def run(self, text, pattern, timeout=60):
        mark = self.mark()
        self.type(text + '\r')
        return self.wait_output(pattern, mark, timeout)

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


CASES = []


def case(name, **options):
    def wrap(fn):
        CASES.append((name, fn, options))
        return fn
    return wrap


def deferred(sh, root, begin, finish, ready=0.3):
    """begin() occupies the prompt, finish() frees it. The request must wait in between."""
    target = root / 'target'
    target.mkdir(exist_ok=True)
    prompt_ready(sh)
    begin()
    time.sleep(ready)
    sh.cd(1, target)
    sh.no_event({'cwd', 'cdok', 'cderr'}, 0.6)
    assert sh.cwd() == str(sh.start), 'the folder changed although the request had to wait'
    finish()
    assert sh.event({'cdok'}) == ('cdok', '1', str(target))
    assert sh.cwd() == str(target)


@case('startup reports ready with its process, the initial folder and idle, and prints no greeting')
def _(sh, root):
    ready = sh.event({'ready'})
    assert ready[:2] == ('ready', '1') and (LINUX or ready[2] == str(sh.child.pid)), ready
    assert sh.event({'cwd'}) == ('cwd', str(sh.start))
    sh.event({'idle'})
    time.sleep(0.3)
    assert b'Welcome' not in sh.output and b'fish:' not in sh.output and b'rror' not in sh.output, sh.output


@case('idle prompt: folder changes, prompt is redrawn, nothing is typed')
def _(sh, root):
    prompt_ready(sh)
    target = root / 'zieldir'
    target.mkdir()
    mark = sh.mark()
    sh.cd(1, target)
    assert sh.event({'cwd'}) == ('cwd', str(target))
    assert sh.event({'cdok'}) == ('cdok', '1', str(target))
    sh.wait_output(rb'zieldir', mark)
    assert b'cd ' not in sh.output[mark:]
    sh.run('echo at:$PWD', rb'at:' + re.escape(os.fsencode(target)))
    assert not (sh.home / '.local/share/fish/fish_history').exists() or \
        'zieldir' not in (sh.home / '.local/share/fish/fish_history').read_text()


@case('odd names: spaces, quotes, newlines, leading dash, wildcard, invalid UTF-8, trailing blanks')
def _(sh, root):
    prompt_ready(sh)
    names = [b'a b', b'-dash', b'--', b'new\nline', b'trail\n', b'trail ', b' lead', b'q\'"$(x)`y`\\', b'*?[a]{b,c}~',
             b'tab\there', b'\xff\xfe', 'é漢🙂'.encode(), b'%self', b'#x']
    for i, name in enumerate(names, 1):
        path = os.fsencode(root) + b'/' + name
        os.mkdir(path)
        sh.cd(i, path)
        event = sh.event({'cdok', 'cderr'})
        assert event == ('cdok', str(i), os.fsdecode(path)), (name, event)
        assert LINUX or os.readlink(b'/proc/%d/cwd' % sh.child.pid) == path, name


@case('missing, not a folder, not allowed: reported, folder kept')
def _(sh, root):
    prompt_ready(sh)
    (root / 'file').write_text('x')
    (root / 'locked').mkdir(mode=0)
    for i, (name, reason) in enumerate([('nope', 'missing'), ('file', 'notdir'), ('locked', 'denied')], 1):
        if name == 'locked' and (os.geteuid() == 0 or LINUX):  # nothing is forbidden to root
            continue
        sh.cd(i, root / name)
        assert sh.event({'cdok', 'cderr'}) == ('cderr', str(i), str(root / name), reason)
    assert sh.cwd() == str(sh.start)


@case('the current folder was deleted: the shell can still be moved')
def _(sh, root):
    prompt_ready(sh)
    (root / 'gone').mkdir(); (root / 'other').mkdir()
    sh.cd(1, root / 'gone')
    sh.event({'cdok'})
    (root / 'gone').rmdir()
    sh.run('echo still-(math 1+1)', rb'still-2')
    sh.cd(2, root / 'other')
    assert sh.event({'cdok', 'cderr'}) == ('cdok', '2', str(root / 'other'))


@case('typed text waits until the line is empty')
def _(sh, root):
    deferred(sh, root, lambda: sh.type('echo half'), lambda: sh.type(b'\x15'))


@case('a line of only blanks waits')
def _(sh, root):
    deferred(sh, root, lambda: sh.type('  '), lambda: sh.type(b'\x15'))


@case('a line of only a line break waits')
def _(sh, root):
    deferred(sh, root, lambda: sh.type(b'\x1b\r'), sh.interrupt)


@case('a bracketed paste waits until its command has run')
def _(sh, root):
    deferred(sh, root, lambda: sh.type(b'\x1b[200~echo paste=$PWD\x1b[201~'), lambda: sh.type('\r'))
    sh.wait_output(rb'paste=' + re.escape(os.fsencode(sh.start)) + rb'\r')


@case('a paste that has not ended yet waits')
def _(sh, root):
    deferred(sh, root, lambda: sh.type(b'\x1b[200~echo '), lambda: sh.type(b'open=$PWD\x1b[201~\r'))
    sh.wait_output(rb'open=' + re.escape(os.fsencode(sh.start)) + rb'\r')


@case('a running program waits and keeps its input')
def _(sh, root):
    def finish():
        mark = sh.mark()
        sh.type('typed-into-cat\r')
        sh.wait_output(rb'typed-into-cat\r\n.*typed-into-cat', mark)
        assert b'target' not in sh.output[mark:]
        sh.type(b'\x04')
    deferred(sh, root, lambda: sh.type('cat\r'), finish)


@case('a loop of builtins keeps its folder to the end')
def _(sh, root):
    deferred(sh, root, lambda: sh.type('for i in (seq 15); sleep .1; echo $PWD >>../log; end\r'), lambda: None)
    assert set((root / 'log').read_text().split('\n')) == {str(sh.start), ''}


@case('read and hidden read wait and keep their input')
def _(sh, root):
    def finish():
        sh.type('hunter2\r')
        sh.wait_output(rb'LEN=7')
    deferred(sh, root, lambda: sh.type('read -s -P secret: v; echo LEN=(string length $v)\r'), finish)


@case('unfinished multi-line command waits')
def _(sh, root):
    deferred(sh, root, lambda: sh.type('begin\r'), lambda: sh.type('echo in=$PWD\rend\r'))
    sh.wait_output(rb'in=' + re.escape(os.fsencode(sh.start)) + rb'\r')


@case('open quote over two lines waits')
def _(sh, root):
    deferred(sh, root, lambda: sh.type("echo 'one\r"), sh.interrupt)


# Ctrl+X alone copies. Without FileXplorer's patch, a signal makes fish do that at once and forget
# the longer binding. Ctrl+O alone does nothing.
for name, key, code in (('', 'ctrl-o', b'\x0f'), (', also if it has a binding of its own', 'ctrl-x', b'\x18')):
    @case(f'the first key of a two-key binding waits for the second{name}',
          personal=f"bind {key},q 'commandline -r \"echo bound=\\$PWD\"'\n")
    def _(sh, root, code=code):
        deferred(sh, root, lambda: sh.type(code), lambda: sh.type(b'q\r'))
        sh.wait_output(rb'bound=' + re.escape(os.fsencode(sh.start)) + rb'\r')


@case('a key binding that runs programs waits',
      personal='function slow; for i in 1 2 3 4 5; sleep .3; set -g PATH $PATH; echo $PWD >>../keys; end; end\nbind ctrl-g slow\n')
def _(sh, root):
    deferred(sh, root, lambda: sh.type(b'\x07'), lambda: None)
    assert set((root / 'keys').read_text().split('\n')) == {str(sh.start), ''}


@case('the pager and history search wait')
def _(sh, root):
    prompt_ready(sh)
    sh.run('echo o(math 1+0)ne', rb'o1ne')
    sh.event({'idle'})
    target = root / 'target'
    target.mkdir()
    time.sleep(0.3)
    sh.type(b'\x12')
    time.sleep(0.5)
    sh.cd(1, target)
    sh.no_event({'cdok'}, 0.6)
    sh.type(b'\x1b')
    time.sleep(0.4)
    sh.interrupt()
    assert sh.event({'cdok'}) == ('cdok', '1', str(target))


for mode, keys in (('normal', b'\x1b'), ('insert', b'')):
    @case(f'vi {mode} mode: applied at an empty line', personal=VI)
    def _(sh, root, keys=keys):
        prompt_ready(sh)
        sh.type(keys)
        time.sleep(0.4)
        sh.cd(1, root)
        assert sh.event({'cdok'}) == ('cdok', '1', str(root))


def vi_normal(sh):
    """Escape and the next key are Alt and that key if fish reads both at once, so wait for the cursor's block shape."""
    mark = sh.mark()
    sh.type(b'\x1b')
    sh.wait_output(rb'\x1b\[2 q', mark)
    time.sleep(0.2)


@case('vi: an operator without its motion waits', personal=VI)
def _(sh, root):
    deferred(sh, root, lambda: (vi_normal(sh), sh.type('d')), lambda: sh.type('d'))


@case('vi: a replace without its character waits', personal=VI)
def _(sh, root):
    deferred(sh, root, lambda: (vi_normal(sh), sh.type('f')), lambda: sh.type('x'))


@case('vi: typed text waits in both modes', personal=VI)
def _(sh, root):
    deferred(sh, root, lambda: (sh.type('echo vi'), time.sleep(0.2), sh.type(b'\x1b')),
             lambda: (sh.type('dd')))


@case('of many fast requests the last one wins and none is answered twice')
def _(sh, root):
    prompt_ready(sh)
    for i in range(1, 301):
        d = root / f'd{i % 7}'
        d.mkdir(exist_ok=True)
        sh.cd(i, d)
    while sh.event({'cdok'})[1] != '300':
        pass
    assert sh.cwd() == str(root / 'd6')
    answered = [int(e[1]) for e in sh.log if e[0] in ('cdok', 'cdskip')]
    assert len(set(answered)) == len(answered) and answered[-1] == 300, answered


@case('requests sent during a program: only the newest is applied')
def _(sh, root):
    prompt_ready(sh)
    (root / 'a').mkdir(); (root / 'b').mkdir()
    sh.type('sleep 1\r')
    sh.event({'busy'})
    sh.cd(1, root / 'a'); sh.cd(2, root / 'b')
    assert sh.event({'cwd', 'cdok'}) == ('cwd', str(root / 'b'))
    assert sh.event({'cdok'}) == ('cdok', '2', str(root / 'b'))


@case("the user's own cd is reported and drops a waiting request")
def _(sh, root):
    prompt_ready(sh)
    (root / 'mine').mkdir(); (root / 'theirs').mkdir()
    sh.type('cd ../mine')
    time.sleep(0.3)
    sh.cd(1, root / 'theirs')
    sh.no_event({'cdok'}, 0.4)
    sh.type('\r')
    assert sh.event({'cwd'}) == ('cwd', str(root / 'mine'))
    assert sh.event({'cdskip'}) == ('cdskip', '1')
    sh.no_event({'cdok'}, 0.5)


@case('the channel is closed in every program, also in those of config.fish',
      personal="sh -c 'for f in 3 4 5 6 7 8 9; do { true >&$f; } 2>/dev/null && echo $f; done' >~/early\n"
               'env >~/early-env\n')
def _(sh, root):
    prompt_ready(sh)
    probe = "sh -c 'for f in 3 4 5 6 7 8 9; do { true >&$f; } 2>/dev/null && printf \"%s \" $f; done; echo END-$((2+3))'"
    for command in (probe, f'{probe} & wait', f'echo ({probe})', f'{probe} | cat', f'begin; {probe}; end'):
        found = sh.run(command, rb'([0-9 ]*)END-5').group(1).split()
        assert found == [], (command, found)
        sh.event({'idle'})
    assert (sh.home / 'early').read_text() == ''
    assert 'FILEXPLORER' not in (sh.home / 'early-env').read_text()


@case('exec ends the sync, and a late signal does not harm the new program')
def _(sh, root):
    prompt_ready(sh)
    sh.type('exec sh\r')
    if LINUX:  # PRoot keeps the pipe open, but "busy" already ended the requests
        sh.event({'busy'})
        time.sleep(1)
    else:
        sh.event({'<eof>'})
    for _ in range(20):
        os.kill(sh.child.pid, signal.SIGURG)
    sh.run('echo al$((1+1))ve', rb'al2ve')


@case('config.fish is read after ours, may replace things, and is not written',
      personal='function fish_prompt; echo "mine> "; end\nset -g fish_greeting personal-greeting\n')
def _(sh, root):
    before = (sh.home / '.config/fish/config.fish').read_text()
    prompt_ready(sh)
    sh.wait_output(rb'personal-greeting')
    sh.wait_output(rb'mine> ')
    assert (sh.home / '.config/fish/config.fish').read_text() == before


@case('a config.fish with an error does not stop the shell or the sync', personal='nonsense-command\nif\n')
def _(sh, root):
    prompt_ready(sh)
    sh.cd(1, root)
    assert sh.event({'cdok'}) == ('cdok', '1', str(root))


def cat_answers(sh):
    """Keys sent while a program is still being started can get lost, also without the app."""
    for attempt in range(20):
        mark = sh.mark()
        sh.type('started\r')
        try:
            return sh.wait_output(rb'started\r\n.*started', mark, 3)
        except AssertionError:
            pass
    raise AssertionError('cat does not answer')


@case('Ctrl+Z suspends, fg resumes')
def _(sh, root):
    prompt_ready(sh)
    sh.type('cat\r')
    sh.event({'busy'})
    cat_answers(sh)  # Ctrl+Z before that would hit no program
    sh.type(b'\x1a')
    sh.event({'idle'})
    time.sleep(0.3)
    sh.type('fg\r')
    sh.event({'busy'})
    time.sleep(0.3)
    mark = sh.mark()
    sh.type('resumed\r')
    sh.wait_output(rb'resumed\r\n.*resumed', mark)
    sh.type(b'\x04')
    sh.event({'idle'})


@case('bashsource reads KEY=VALUE files and runs nothing in them')
def _(sh, root):
    prompt_ready(sh)
    (sh.start / 'env file').write_text(
        '# comment\n\nPLAIN=one two\nexport EXPORTED=yes\nQUOTED="a # b"  # comment\nSINGLE=\'x=y\'\nEMPTY=\n'
        'TRAIL=v # comment\nCODE=$(touch ran)`touch ran`$HOME\nURL=http://h/#frag\nnot a pair\n  INDENT=in\nLAST=end')
    mark = sh.mark()
    sh.type("bashsource 'env file'; echo status=$status\r")
    sh.wait_output(rb'line 11 is not KEY=VALUE', mark)
    sh.wait_output(rb'status=1', mark)
    sh.event({'idle'})
    sh.type('env >out\r')
    sh.event({'busy'}); sh.event({'idle'})
    env = dict(line.split('=', 1) for line in (sh.start / 'out').read_text().splitlines() if '=' in line)
    want = dict(PLAIN='one two', EXPORTED='yes', QUOTED='a # b', SINGLE='x=y', EMPTY='', TRAIL='v',
                CODE='$(touch ran)`touch ran`$HOME', URL='http://h/#frag', INDENT='in', LAST='end')
    assert {k: env.get(k) for k in want} == want, {k: env.get(k) for k in want}
    assert not (sh.start / 'ran').exists()
    sh.run('bashsource nofile; echo status=$status', rb'cannot read nofile(?s:.*)status=1')


@case('Ctrl+C interrupts a look at the request, but the request is not lost', rounds=4)
def _(sh, root, rounds):
    prompt_ready(sh)
    (root / 'target').mkdir()
    lost = 0
    for i in range(rounds):
        for j, folder in enumerate((root / 'target', sh.start), 2 * i + 1):
            sh.type('half')
            sh.cd(j, folder)
            for k in range(8):
                time.sleep(0.0007 * ((i + k) % 11))
                sh.type(b'\x03')
            # A function that runs can take every Ctrl+C, and then the text stays and the request waits.
            time.sleep(0.05)
            sh.type(b'\x15')
            deadline = time.monotonic() + 30
            while not sh.done(j) and time.monotonic() < deadline:
                time.sleep(0.01)
            lost += not sh.done(j)
    assert not lost, f'{lost} of {2 * rounds} requests were lost'
    return f'{2 * rounds} requests'


def race(sh, root, text, rounds):
    """Text typed while a program ends. fish must see it before it decides that the line is empty."""
    prompt_ready(sh)
    (root / 'target').mkdir(exist_ok=True)
    wrong, stuck = 0, 0
    for i in range(rounds):
        sh.type(' sleep .05\r')
        sh.event({'busy'})
        time.sleep((i % 20) * 0.004)
        sh.type(text)
        sh.cd(2 * i + 1, root / 'target')
        time.sleep(0.25)
        wrong += sh.done(2 * i + 1)
        # Clear the line. Repeated, because the terminal itself swallows a Ctrl+U that arrives
        # before fish has taken the terminal over (see the Ctrl+U case).
        deadline = time.monotonic() + 10
        while not sh.done(2 * i + 1) and time.monotonic() < deadline:
            sh.type(b'\x15')
            time.sleep(0.05)
        stuck += not sh.done(2 * i + 1)
        sh.cd(2 * i + 2, sh.start)
        while not sh.done(2 * i + 2) and time.monotonic() < deadline + 10:
            time.sleep(0.01)
    assert not wrong and not stuck, f'wrong {wrong}, stuck {stuck} of {rounds}'
    return f'{rounds} rounds, {sh.woken} signals'


@case('race: text typed while a program ends', rounds=1)
def _(sh, root, rounds):
    return race(sh, root, 'echo typed', rounds)


@case('race: one key typed while a program ends', rounds=1)
def _(sh, root, rounds):
    return race(sh, root, 'e', rounds)


@case('race: a long paste', rounds=1)
def _(sh, root, rounds):
    return race(sh, root, b'\x1b[200~echo ' + b'p' * 3000 + b'\x1b[201~', rounds)


@case('history lists what another shell ran meanwhile')
def _(sh, root):
    prompt_ready(sh)
    sh.run('echo mine-(math 1+1)', rb'mine-2')
    other = Fish(FISH, root / 'other', home=sh.home)
    try:
        prompt_ready(other)
        other.run('echo theirs-(math 1+2)', rb'theirs-3')
        other.event({'idle'})
        time.sleep(1)  # fish writes the file in the background
    finally:
        other.close()
    sh.run('history > ../list; echo done-(math 2+2)', rb'done-4')
    listed = (root / "list").read_text().splitlines()
    assert {"echo mine-(math 1+1)", "echo theirs-(math 1+2)"} <= set(listed), listed


# ---- history search. "real" needs --atuin; the others use a stand-in or none.

@case('atuin: Ctrl-R opens the search, Enter only puts the command on the line', atuin='real')
def _(sh, root):
    prompt_ready(sh)
    sh.run('echo find-(math 40+2)', rb'find-42')
    sh.event({'idle'})
    time.sleep(1)
    mark = sh.mark()
    sh.type(b'\x12')
    sh.wait_output(rb'(?i)atuin v|\[ *GLOBAL', mark)
    sh.cd(1, root)
    sh.no_event({'cwd', 'cdok'}, 0.6)
    sh.type('find-')
    time.sleep(0.8)
    mark, events = sh.mark(), len(sh.log)
    sh.type('\r')
    time.sleep(1)
    assert not any(e[0] == 'busy' for e in sh.log[events:]), 'Enter ran the command'
    assert b'find-42' not in sh.output[mark:]
    sh.no_event({'cdok'}, 0.3)  # the command waits on the line
    sh.type('\r')
    sh.wait_output(rb'find-42', mark)
    assert sh.event({'cdok'}) == ('cdok', '1', str(root))


@case('atuin: Up opens the search and Esc leaves it', atuin='real')
def _(sh, root):
    prompt_ready(sh)
    sh.run('echo up-(math 1+1)', rb'up-2')
    sh.event({'idle'})
    time.sleep(1)
    mark = sh.mark()
    sh.type(b'\x1b[A')
    sh.wait_output(rb'(?i)atuin v|\[ *GLOBAL|SESSION', mark)
    sh.type(b'\x1b')
    time.sleep(0.8)
    sh.type(b'\x15')
    sh.run('echo back-(math 1+2)', rb'back-3')


@case('atuin: writes only below the home folder and no daemon stays', atuin='real')
def _(sh, root):
    prompt_ready(sh)
    sh.run('echo one', rb'one\r')
    time.sleep(1)
    databases = [p for p in sh.home.rglob('history.db')]
    assert len(databases) == 1, databases
    names = collections.Counter()
    for process in Path('/proc').glob('[0-9]*'):
        try:
            if os.fsencode(root) in (process / 'environ').read_bytes():
                names[(process / 'comm').read_text().strip()] += 1
        except OSError:
            pass  # another user's process, or one that has just ended
    # With python3 installed, fish also makes completions from the man pages in the background.
    assert set(names) <= {'fish', 'sh', 'python3', 'proot'}, names


for name, script in (('missing', None), ('failing', 'exit 7'), ('hanging', 'exec sleep 60'), ('crashing', 'kill -SEGV $$')):
    @case(f'atuin {name}: the shell starts, says so and keeps its own history', atuin=script or 'none')
    def _(sh, root):
        sh.event({'idle'}, 15)
        time.sleep(0.3)
        assert b'did not start' in sh.output, sh.output
        sh.run('echo own-(math 2+3)', rb'own-5')
        sh.event({'idle'})
        time.sleep(0.3)
        sh.type(b'\x1b[A')
        time.sleep(0.3)
        sh.run('', rb'own-5')
        sh.cd(1, root)
        assert sh.event({'cdok'}) == ('cdok', '1', str(root))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--fish', required=True)
    ap.add_argument('--atuin')
    ap.add_argument('--only', default='')
    ap.add_argument('--rounds', type=int, default=25)
    ap.add_argument('--linux')
    args = ap.parse_args()
    global FISH
    FISH = fish = os.path.abspath(args.fish)
    if args.linux:
        global LINUX
        LINUX = Path(args.linux).resolve()
        if not (LINUX / 'system').is_dir():
            (LINUX / 'system').mkdir()
            subprocess.run(['tar', 'xf', LINUX / 'system.tar', '-C', LINUX / 'system'], check=True)
    passed = failed = skipped = 0
    for name, fn, options in CASES:
        options = dict(options)
        factor = options.pop('rounds', None)
        rounds = {'rounds': args.rounds * factor} if factor else {}
        atuin = options.pop('atuin', None)
        if args.only not in name:
            continue
        if atuin == 'real' and not args.atuin:
            skipped += 1
            print(f'SKIP  {name} (no --atuin)')
            continue
        with tempfile.TemporaryDirectory(prefix='fxfish-', ignore_cleanup_errors=True) as tmp:
            root = Path(tmp).resolve()
            if atuin == 'real':
                options.update(atuin=os.path.abspath(args.atuin), hooks=Path(args.atuin).resolve().parent / 'atuin.fish')
            elif atuin:
                options.update(hooks=root / 'must-not-be-read')
                if atuin != 'none':
                    (root / 'stand-in').write_text(f'#!/bin/sh\n{atuin}\n')
                    (root / 'stand-in').chmod(0o755)
                    options.update(atuin=root / 'stand-in')
            sh = Fish(fish, root, **options)
            try:
                note = fn(sh, root, **rounds)
                passed += 1
                print(f'PASS  {name}' + (f'  ({note})' if note else ''), flush=True)
            except AssertionError as e:
                failed += 1
                print(f'FAIL  {name}: {e}', flush=True)
            finally:
                sh.close()
                if (root / 'locked').exists():
                    (root / 'locked').chmod(0o700)
    print(f'{passed}/{passed + failed} passed, {skipped} skipped')
    sys.exit(1 if failed or not passed else 0)


if __name__ == '__main__':
    main()
