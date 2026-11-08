#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Adversarial host-only acceptance of the pinned native patch, not production sync."""
import argparse
import array
import importlib.util
import os
from pathlib import Path
import pty
import shlex
import signal
import socket
import subprocess
import sys
import tempfile
import time

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('original_rejected_probe', HERE.parent / 'probe.py')
base = importlib.util.module_from_spec(spec); spec.loader.exec_module(base)


class Shell(base.Shell):
    def __init__(self, executable, root, mode='emacs', unknown=False):
        self.root = root; self.initial = root / 'initial'
        self.target = root / "target 'quoted' 日本語\nline;$(false)|tail"
        self.initial.mkdir(); self.target.mkdir()
        self.sock, child = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_PASSCRED, 1)
        self.inode = os.fstat(child.fileno()).st_ino
        self.messages=[]; self.rejected=[]; self.output=bytearray()
        (root/'.zshrc').write_text((HERE/'integration.zsh').read_text())
        self.pid,self.fd=pty.fork()
        if not self.pid:
            try:
                self.sock.close(); descriptor=child.fileno(); os.set_inheritable(descriptor,True)
                os.chdir(self.initial)
                env=dict(PATH='/usr/bin:/bin',HOME=str(root),ZDOTDIR=str(root),TERM='xterm-256color',
                         LC_ALL='C.UTF-8',FX_MODE=mode,FX_NATIVE_FD=str(descriptor))
                if unknown: env['FX_TEST_TTY_UNKNOWN']='1'
                os.execve(executable,[str(executable),'-d','-i'],env)
            finally: os._exit(127)
        child.close()
        try:
            ready=self.wait('READY',0); assert ready[3]=='5.9.2-native1'
            self.expect(b'ZPROOF> ')
        except BaseException: self.close(); raise

    def close(self):
        try:
            foreground=os.tcgetpgrp(self.fd)
            if foreground>0 and foreground not in (self.pid,os.getpgrp()):
                os.killpg(foreground,signal.SIGKILL)
        except (ProcessLookupError,OSError):pass
        try:
            if self.pid!=os.getpgrp():os.killpg(self.pid,signal.SIGKILL)
        except ProcessLookupError:pass
        try:os.waitpid(self.pid,0)
        except ChildProcessError:pass
        os.close(self.fd);self.sock.close()

    def line(self,text):
        self.send(text+'\n'); self.expect(b'ZPROOF> ')


def main():
    parser=argparse.ArgumentParser(description=__doc__); parser.add_argument('--zsh',type=Path,required=True)
    executable=parser.parse_args().zsh.resolve(strict=True)
    assert subprocess.check_output([str(executable),'-fc','print -r -- $ZSH_VERSION'],text=True).strip()=='5.9.2'
    print('HOST SHELL: pinned zsh 5.9.2 + native1 test patch')
    count=0
    with tempfile.TemporaryDirectory(prefix='filexplorer-zsh-native-') as temp:
        root=Path(temp)
        def run(name,test,mode='emacs',unknown=False):
            nonlocal count
            path=root/name; path.mkdir(); shell=Shell(executable,path,mode,unknown)
            try: test(shell); count+=1; print('PASS',name,flush=True)
            finally: shell.close()

        def idle(s):
            s.request(1); assert s.wait('APPLIED',1)[3]==str(s.target)
            s.request(1,s.initial); s.wait('STALE',1)
            s.request(2,s.root/'missing'); assert s.wait('FAILED',2)[3]==str(s.target)
            s.sock.send(b'NAV|3|2f00'); s.wait('INVALID',3)
            s.sock.send(b'NAV|4|bad'); s.wait('INVALID',4)
        run('async-idle-exact-cwd-failure-stale-invalid',idle)

        def partial(s):
            s.send('print -r -- USER:'); s.expect(b'USER:'); s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send('"$PWD"\n'); s.expect(os.fsencode('USER:'+str(s.initial))+b'\r\n'); s.wait('APPLIED',1)
        run('partial-emacs-old-cwd',partial)
        run('partial-vi-old-cwd',partial,'vi')

        def prefix(s):
            s.line("bindkey '^Xa' self-insert")
            s.send(b'\x18'); time.sleep(.03); s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send(b'a')  # completes the user's two-byte binding; inserts a
            s.send(b'\x7f')  # user deletes a, now genuinely empty
            s.wait('APPLIED',1)
        run('regression-consumed-prefix-stays-pending',prefix)

        def vi_operator(s):
            s.send(b'\x1b'); time.sleep(.03); s.send(b'd'); time.sleep(.03)
            s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send(b'w')  # completes user's movement on empty buffer
            s.wait('APPLIED',1)
            s.send(b'i')
        run('regression-vi-delete-awaits-movement',vi_operator,'vi')

        def search(s):
            s.send(b'\x12'); time.sleep(.03); s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send(b'\x07')  # scripted user leaves search; navigation sent no keystroke
            s.wait('APPLIED',1)
        run('regression-empty-emacs-search-stays-pending',search)

        def compound(s):
            s.send('if true; then\n'); s.expect(b'ZCONT> '); s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send('print -r -- "COMPOUND:$PWD"; fi\n')
            s.expect(os.fsencode('COMPOUND:'+str(s.initial))+b'\r\n'); s.wait('APPLIED',1)
        run('ps2-parser-excluded',compound)

        def heredoc(s):
            s.send("cat <<'END_MARKER'\n"); s.expect(b'ZCONT> '); s.request(1); s.wait('QUEUED',1); s.no_apply(1)
            s.send("$(literal) 'quotes'\nEND_MARKER\n"); s.wait('APPLIED',1)
        run('heredoc-parser-excluded',heredoc)

        def read(s):
            s.send('print -r -- READ_READY; IFS= read -r value; print -r -- "READ:$value:$PWD"\n')
            s.expect(b'READ_READY\r\n'); s.request(1); s.no_apply(1)
            s.send("literal $(text) 'quotes'\n")
            s.expect(os.fsencode("READ:literal $(text) 'quotes':"+str(s.initial))+b'\r\n'); s.wait('APPLIED',1)
        run('builtin-read-remains-live',read)

        def foreground(s):
            script=s.root/'reader.py'; script.write_text('''import os,termios
old=termios.tcgetattr(0); new=termios.tcgetattr(0)
new[3]&=~(termios.ICANON|termios.ECHO);new[6][termios.VMIN]=1;new[6][termios.VTIME]=0
termios.tcsetattr(0,termios.TCSANOW,new)
try:
 print('RAW_READY',flush=True); data=b''
 while len(data)<3: data+=os.read(0,3-len(data))
 print('RAW:'+data.hex(),flush=True)
finally:termios.tcsetattr(0,termios.TCSANOW,old)
''')
            s.send('python3 '+shlex.quote(str(script))+'; print -r -- "AFTER:$PWD"\n')
            s.expect(b'RAW_READY\r\n'); s.request(1); s.no_apply(1); s.send(b'Q\x1b'); s.no_apply(1); s.send(b'Z')
            s.expect(b'RAW:511b5a\r\n'); s.expect(os.fsencode('AFTER:'+str(s.initial))+b'\r\n'); s.wait('APPLIED',1)
        run('foreground-raw-input-and-trailing-command-old-cwd',foreground)

        def cancel(s):
            s.send('print -r -- READ_READY; IFS= read -r answer\n');s.expect(b'READ_READY\r\n')
            s.request(10);s.cancel(10);s.no_apply(10);s.send('live\n');s.wait('CANCELLED',10);s.no_apply(10)
            s.send('print -r -- HOLD:');s.expect(b'HOLD:')
            s.request(11);s.wait('QUEUED',11);s.request(12,s.initial);s.wait('SUPERSEDED',11);s.wait('QUEUED',12)
            s.cancel(11);s.wait('NOT_PENDING',11);s.request(9);s.wait('STALE',9);s.cancel(12);s.wait('CANCELLED',12)
            s.send('done\n');s.expect(b'HOLD:done\r\n');s.no_apply(11);s.no_apply(12)
        run('busy-cancel-supersede-and-stale-correlation',cancel)

        def epoch(s):
            s.sock.send(b'BOUNDARY|1|');old=s.wait('BOUNDARY',1)[2]
            s.sock.send(f'CHECK|2|{old}'.encode());s.wait('VALID',2)
            s.send('print -r -- INPUT:');s.expect(b'INPUT:')
            s.sock.send(f'CHECK|3|{old}'.encode());s.wait('QUEUED',3);s.no_apply(3)
            s.send('done\n');s.expect(b'INPUT:done\r\n');s.wait('STALE_EPOCH',3)
            s.request(4);s.wait('APPLIED',4)
            s.sock.send(f'CHECK|5|{old}'.encode());s.wait('STALE_EPOCH',5)
        run('old-boundary-epoch-has-no-later-authority',epoch)

        def paste(s):
            s.send(b'\x1b[200~print -r -- "PASTE:$PWD"');time.sleep(.03);s.request(1);s.wait('QUEUED',1);s.no_apply(1)
            s.send(b'\x1b[201~\n');s.expect(os.fsencode('PASTE:'+str(s.initial))+b'\r\n');s.wait('APPLIED',1)
        run('bracketed-paste-stays-prior-cwd',paste)

        def macro(s):
            s.line("bindkey -s '^Xq' 'print -r -- \"MACRO:$PWD\"^M'")
            os.kill(s.pid,signal.SIGSTOP)
            try:s.request(1);s.send(b'\x18q')
            finally:os.kill(s.pid,signal.SIGCONT)
            s.expect(os.fsencode('MACRO:'+str(s.initial))+b'\r\n');s.wait('APPLIED',1)
        run('macro-pushed-input-wins',macro)

        def simultaneous(s):
            os.kill(s.pid,signal.SIGSTOP)
            try:s.request(1);s.send('print -r -- ORDER:')
            finally:os.kill(s.pid,signal.SIGCONT)
            s.wait('QUEUED',1);s.no_apply(1);s.send('"$PWD"\n')
            s.expect(os.fsencode('ORDER:'+str(s.initial))+b'\r\n');s.wait('APPLIED',1)
        run('simultaneous-ready-tty-precedes-control',simultaneous)

        def recursive(s):
            s.line("rec() { zle recursive-edit; }; zle -N rec; bindkey '^Xr' rec")
            s.send(b'\x18r');time.sleep(.03);s.request(1);s.wait('QUEUED',1);s.no_apply(1)
            s.send(b'\x04');s.wait('APPLIED',1)
        run('recursive-editor-excluded',recursive)

        def multibyte(s):
            s.send(b'\xe6');time.sleep(.03);s.request(1);s.wait('QUEUED',1);s.no_apply(1)
            s.send(b'\x97\xa5');s.send(b'\x7f');s.wait('APPLIED',1)
        run('multibyte-sequence-not-an-idle-boundary',multibyte)

        def lifecycle(s):
            script=s.root/'fds.py';script.write_text('''import os
wanted='socket:['+os.environ['WANTED_INODE']+']'
for fd in os.listdir('/proc/self/fd'):
 try: assert os.readlink('/proc/self/fd/'+fd)!=wanted,'control endpoint leaked'
 except FileNotFoundError: pass
print('NO_CONTROL_FD',flush=True)
''')
            command='WANTED_INODE='+str(s.inode)+' python3 '+shlex.quote(str(script))
            s.send(command+'\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.send('('+command+')\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.send('value=$('+command+'); print -r -- "$value"\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.send(command+' | cat\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.send('cat <('+command+')\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.send(command+' & wait\n');s.expect(b'NO_CONTROL_FD\r\n')
            s.request(1);s.wait('APPLIED',1)
        run('exec-subshell-substitution-pipeline-do-not-inherit-control',lifecycle)

        def script_forgery(s):
            # Native owner fd is not exported. Even guessing every reserved fd
            # cannot use zsh/system read/write to steal or forge its reports.
            s.line("for n in {10..48}; do syswrite -o $n 'APPLIED|999|1|/forged' 2>/dev/null; print -u $n -r -- 'APPLIED|999|1|/forged' 2>/dev/null; done")
            s.sock.send(b'STATE|1|');assert s.wait('STATE',1)[3]==str(s.initial)
            assert not any(m[:2]==('APPLIED',999) for m in s.messages)
            s.request(2);s.wait('APPLIED',2)
        run('shell-callback-cannot-authorize-or-write-reserved-channel',script_forgery)

        def unknown(s):
            s.request(1);s.wait('UNKNOWN',1);s.no_apply(1)
            s.line('print -r -- STILL_LIVE');s.no_apply(1)
            s.cancel(1);s.wait('CANCELLED',1)
        run('explicit-unknown-readiness-never-becomes-safe',unknown,unknown=True)

        def invalid_pending(s):
            s.send('print -r -- PENDING:');s.expect(b'PENDING:')
            s.request(1);s.wait('QUEUED',1)
            s.sock.send(b'NAV|2|2f746d7000');s.wait('INVALID',2)
            s.sock.send(b'CHECK|3|invalid');s.wait('INVALID',3)
            s.send('done\n');s.expect(b'PENDING:done\r\n')
            assert s.wait('APPLIED',1)[3]==str(s.target)
        run('malformed-newer-request-does-not-corrupt-pending-target',invalid_pending)

        def modifiers(s):
            s.send(b'\x1b3');time.sleep(.03);s.request(1);s.wait('QUEUED',1);s.no_apply(1)
            s.send(b'l');s.wait('APPLIED',1)
        run('vi-numeric-prefix-is-not-idle',modifiers,'vi')

        def visual(s):
            s.send(b'\x1bv');time.sleep(.03);s.request(1);s.wait('QUEUED',1);s.no_apply(1)
            s.send(b'\x1bi');s.wait('APPLIED',1)
        run('vi-visual-keymap-state-is-not-idle',visual,'vi')

        def reserved_read(s):
            wanted='socket:['+str(s.inode)+']'
            private=[int(p.name) for p in Path(f'/proc/{s.pid}/fd').iterdir() if os.readlink(p)==wanted]
            assert len(private)==1
            s.send(f'print -r -- READ_READY; IFS= read -r value; sysread -i {private[0]} -t 0 response; print -r -- "RESERVED_STATUS:$?"\n')
            s.expect(b'READ_READY\r\n');s.request(1);s.no_apply(1);s.send('continue\n')
            s.expect(b'RESERVED_STATUS:2\r\n');s.wait('APPLIED',1)
        run('shell-sysread-cannot-steal-native-request',reserved_read)

        def reserved_builtin_read(s):
            wanted='socket:['+str(s.inode)+']'
            private=[int(p.name) for p in Path(f'/proc/{s.pid}/fd').iterdir() if os.readlink(p)==wanted]
            assert len(private)==1
            s.send(f'print -r -- READ_READY; IFS= read -r value; read -u {private[0]} -t 0 response; print -r -- "RESERVED_READ:$?"\n')
            s.expect(b'READ_READY\r\n');s.request(1);s.no_apply(1);s.send('continue\n')
            s.expect(b'RESERVED_READ:1\r\n');s.wait('APPLIED',1)
        run('shell-read-builtin-cannot-steal-native-request',reserved_builtin_read)

        def status(s):
            s.line('false');s.request(1);s.wait('APPLIED',1)
            s.send('print -r -- "STATUS:$?"\n');s.expect(b'STATUS:1\r\n')
        run('navigation-preserves-prior-command-status',status)

        def request_sender(s):
            attacker=os.fork()
            if not attacker:
                try:s.sock.send(b'NAV|999|2f')
                finally:os._exit(0)
            os.waitpid(attacker,0);s.wait('UNTRUSTED',0);s.no_apply(999)
            s.request(1);s.wait('APPLIED',1)
        run('kernel-credentials-reject-non-launcher-request',request_sender)

        def kernel_cwd(s):
            s.line('PWD=/not-the-real-directory')
            s.sock.send(b'BOUNDARY|1|');assert s.wait('BOUNDARY',1)[3]==str(s.initial)
            link=s.root/'logical-link';link.symlink_to(s.target,target_is_directory=True)
            s.request(2,link);assert s.wait('APPLIED',2)[3]==str(s.target)
        run('reports-kernel-cwd-not-user-PWD-or-symlink-spelling',kernel_cwd)

        def widget(s):
            s.line("attempt() { print -r -- CALLBACK_READY; read -k 1 reply; for n in {10..48}; do syswrite -o $n 'APPLIED|999|1|/forged' 2>/dev/null; print -u $n -r -- 'APPLIED|999|1|/forged' 2>/dev/null; done; }; zle -N attempt; bindkey '^Xf' attempt")
            s.send(b'\x18f');s.expect(b'CALLBACK_READY\r\n');s.request(1);s.no_apply(1)
            s.send(b'x');assert s.wait('APPLIED',1)[3]==str(s.target)
            assert not any(m[:2]==('APPLIED',999) for m in s.messages)
        run('nested-user-widget-cannot-authorize-or-forge-report',widget)

        def rights(s):
            sentinel=s.root/'never-inherit';sentinel.write_text('fixture')
            fd=os.open(sentinel,os.O_RDONLY)
            try:s.sock.sendmsg([b'NAV|1|2f'],[(socket.SOL_SOCKET,socket.SCM_RIGHTS,array.array('i',[fd]))])
            finally:os.close(fd)
            s.wait('INVALID',0)
            links=[]
            for p in Path(f'/proc/{s.pid}/fd').iterdir():
                try:links.append(os.readlink(p))
                except FileNotFoundError:pass
            assert str(sentinel) not in links
            s.request(1);s.wait('APPLIED',1)
        run('rejected-ancillary-rights-closed-before-return',rights)
    print(f'RESULT: {count} native host scenarios passed; scoped prototype, not production sync')

if __name__=='__main__':main()
