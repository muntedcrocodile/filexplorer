#!/usr/bin/env python3
"""Negative feasibility probes, not a production synchronization implementation.

Run against a separately built, unmodified AOSP mksh host binary. Uses the existing
pty.c, ENV startup hooks and host-only USR1 experiments; never Android/ADB. Any cd
in the experiment is executed by an explicitly installed unsafe ENV trap, never
injected into terminal stdin. Only scripted test-user input enters the PTY.
"""
import argparse
import ctypes as c
import os
from pathlib import Path
import shlex
import signal
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]


class Shell:
    def __init__(self, lib, executable, directory, mode="apply", prompt_hook=False, funsub=False):
        self.lib = lib
        self.directory = directory
        self.initial = directory / "initial"
        self.target = directory / "target 'quoted' 日本語\nline;$(false)"
        self.initial.mkdir()
        self.target.mkdir()
        self.request = directory / "request"
        self.ack = directory / "ack"
        startup = directory / "env"
        startup.write_text('''set -o emacs
PS1='PROBE> '
PS2='CONT> '
# Candidate under test, deliberately NOT a safe-boundary implementation.
# A request is a separate file, not terminal bytes; path is data, never eval.
fx_trap() {
    [[ -f "$FX_REQUEST" ]] || return
    if [[ "$FX_MODE" = apply ]]; then
        builtin cd -- "$FX_TARGET" || exit 91
    fi
    print -r -- "$PWD" >> "$FX_ACK"
}
trap fx_trap USR1
'''+('PS1=\'$(builtin cd -- "$FX_TARGET"; print -r -- HOOK)> \'\n' if prompt_hook else '')
            + ('trap : USR1\nPS1=\'${ fx_trap; print -r -- FUNHOOK; }> \'\n' if funsub else ''))
        env = dict(PATH="/usr/bin:/bin", TERM="xterm-256color", HOME=str(directory),
                   ENV=str(startup), FX_REQUEST=str(self.request), FX_ACK=str(self.ack),
                   FX_TARGET=str(self.target), FX_MODE=mode, LC_ALL="C.UTF-8")
        encoded = [os.fsencode(f"{k}={v}") for k, v in env.items()]
        environment = (c.c_char_p * (len(encoded) + 1))(*encoded, None)
        result = (c.c_int * 2)()
        rc = lib.fx_spawn(os.fsencode(executable), os.fsencode(self.initial), environment,
                          24, 160, 0, 0, result)
        assert rc == 0, rc
        self.fd, self.pid = result
        self.pending = bytearray()
        self.expect(b"FUNHOOK> " if funsub else b"HOOK> " if prompt_hook else b"PROBE> ")

    def send(self, data):
        data = data.encode() if isinstance(data, str) else data
        deadline = time.monotonic() + 5
        while data:
            n = self.lib.fx_write(self.fd, data, len(data))
            assert n >= 0, n
            data = data[n:]
            assert time.monotonic() < deadline, "write timeout"
            if n == 0:
                time.sleep(.002)

    def expect(self, token):
        token = token.encode() if isinstance(token, str) else token
        deadline = time.monotonic() + 5
        while token not in self.pending:
            buffer = c.create_string_buffer(4096)
            n = self.lib.fx_read(self.fd, buffer, len(buffer), 25)
            assert n >= 0, ("PTY closed", n)
            self.pending.extend(buffer.raw[:n])
            assert len(self.pending) < 1024 * 1024
            assert time.monotonic() < deadline, ("missing expected marker", token)
        end = self.pending.index(token) + len(token)
        result = bytes(self.pending[:end])
        del self.pending[:end]
        return result

    def queue(self):
        self.request.touch()
        os.kill(self.pid, signal.SIGUSR1)  # shell only, never foreground group/SIGINT

    def ack_path(self):
        deadline = time.monotonic() + 5
        while not self.ack.exists() or not self.ack.read_bytes().endswith(b"\n"):
            assert time.monotonic() < deadline, "missing trap observation"
            time.sleep(.005)
        return self.ack.read_bytes()[:-1]

    def no_ack(self):
        # Bounded observation, not proof of an idle boundary.
        time.sleep(.15)
        assert not self.ack.exists(), "trap unexpectedly ran while reader active"

    def close(self):
        self.lib.fx_signal(self.fd, self.pid, signal.SIGKILL)
        deadline = time.monotonic() + 5
        while self.lib.fx_wait(self.pid) == -2147483648:
            assert time.monotonic() < deadline, "child reap timeout"
            time.sleep(.005)
        self.lib.fx_close(self.fd)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mksh", required=True, type=Path)
    args = parser.parse_args()
    executable = args.mksh.resolve(strict=True)
    version = subprocess.check_output([str(executable), "-c", 'print -r -- "$KSH_VERSION"'], text=True).strip()
    assert "MIRBSD KSH" in version, "requires real mksh, not Bash"
    print("HOST SHELL:", version)
    with tempfile.TemporaryDirectory(prefix="filexplorer-mksh-boundary-") as temporary:
        directory = Path(temporary)
        library = directory / "pty.so"
        subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC",
                        str(ROOT / "src/main/cpp/pty.c"), "-o", str(library)], check=True)
        lib = c.CDLL(str(library))
        lib.fx_spawn.argtypes = [c.c_char_p, c.c_char_p, c.POINTER(c.c_char_p), c.c_ushort,
                                c.c_ushort, c.c_ushort, c.c_ushort, c.POINTER(c.c_int)]
        lib.fx_read.argtypes = [c.c_int, c.c_void_p, c.c_size_t, c.c_int]
        lib.fx_write.argtypes = [c.c_int, c.c_void_p, c.c_size_t]
        def run(name, test, **options):
            path = directory / name
            path.mkdir()
            shell = Shell(lib, executable, path, **options)
            try:
                test(shell)
                print("PASS", name)
            finally:
                shell.close()

        def partial(s):
            # Wait for echo: the editor has consumed this actual user input.
            s.send('print -r -- PARTIAL:')
            s.expect(b'PARTIAL:')
            assert os.tcgetpgrp(s.fd) == s.pid
            s.queue()
            assert s.ack_path() == os.fsencode(s.target)
            # The unsafe trap changed cwd with a nonempty editor buffer intact.
            # Completing the user's same command observes the wrong directory.
            s.send('"$PWD"\n')
            s.expect(os.fsencode('PARTIAL:' + str(s.target)).replace(b'\n', b'\r\n') + b'\r\n')
        run("trap-changes-cwd-with-partial-input-UNSAFE", partial)

        def continuation(s):
            s.send('if true; then\n')
            s.expect(b'CONT> ')
            s.queue()
            assert s.ack_path() == os.fsencode(s.target)
            s.send('print -r -- "CONTINUED:$PWD"; fi\n')
            s.expect(os.fsencode('CONTINUED:' + str(s.target)).replace(b'\n', b'\r\n') + b'\r\n')
        run("trap-changes-cwd-inside-continuation-UNSAFE", continuation)

        def heredoc(s):
            s.send("cat <<'END_MARKER'\n")
            s.expect(b'CONT> ')
            s.queue()
            assert s.ack_path() == os.fsencode(s.target)
            # Still the user's pending heredoc, not a top-level empty input line.
            s.send("literal $(not-executed) 'quotes'\nEND_MARKER\n")
            s.expect(b'PROBE> ')
        run("trap-changes-cwd-inside-heredoc-UNSAFE", heredoc)

        def builtin(s):
            s.send('print -r -- READ_READY; IFS= read -r value; print -r -- "READ_VALUE:$value"\n')
            s.expect(b'READ_READY\r\n')
            assert os.tcgetpgrp(s.fd) == s.pid
            s.queue()
            s.no_ack()
            s.send("input 'quotes' ; $(literal) ")
            s.no_ack()
            s.send("end\n")
            s.expect(b"READ_VALUE:input 'quotes' ; $(literal) end\r\n")
            assert s.ack_path() == os.fsencode(s.initial)
        run("queued-signal-does-not-steal-builtin-read", builtin, mode="observe")

        def foreground(s):
            program = s.directory / "reader.py"
            program.write_text('''import os, termios
old = termios.tcgetattr(0)
new = termios.tcgetattr(0)
new[3] &= ~(termios.ICANON | termios.ECHO)
new[6][termios.VMIN] = 1
new[6][termios.VTIME] = 0
termios.tcsetattr(0, termios.TCSANOW, new)
try:
    print("FG_READY", flush=True)
    data = b""
    while len(data) < 3:
        data += os.read(0, 3 - len(data))
    print("FG_BYTES:" + data.hex(), flush=True)
finally:
    termios.tcsetattr(0, termios.TCSANOW, old)
''')
            s.send("python3 " + shlex.quote(str(program)) + "\n")
            s.expect(b'FG_READY\r\n')
            assert os.tcgetpgrp(s.fd) != s.pid
            s.queue()
            s.no_ack()
            s.send(b'Q\x1b')
            s.no_ack()
            s.send(b'Z')
            s.expect(b'FG_BYTES:511b5a\r\n')
            assert s.ack_path() == os.fsencode(s.initial)
        run("queued-signal-keeps-foreground-raw-input-live", foreground, mode="observe")

        def prompt(s):
            s.send('print -r -- "PARENT_CWD:$PWD"\n')
            s.expect(os.fsencode('PARENT_CWD:' + str(s.initial)) + b'\r\n')
        run("prompt-substitution-cd-does-not-change-parent", prompt, prompt_hook=True)

        def funsub(s):
            # Unlike $(), mksh ${ commands; } runs in the parent environment.
            # But a request arriving AFTER an empty prompt cannot wake that hook.
            s.queue()
            s.no_ack()
            s.send('print -r -- "BEFORE_NEXT_PROMPT:$PWD"\n')
            s.expect(os.fsencode('BEFORE_NEXT_PROMPT:' + str(s.initial)) + b'\r\n')
            assert s.ack_path() == os.fsencode(s.target)
            s.send('print -r -- "AFTER_NEXT_PROMPT:$PWD"\n')
            s.expect(os.fsencode('AFTER_NEXT_PROMPT:' + str(s.target)).replace(b'\n', b'\r\n') + b'\r\n')
        run("parent-funsub-hook-works-only-at-next-prompt", funsub, funsub=True)
    print("RESULT: candidate rejected; no safe-boundary protocol implemented; host only")


if __name__ == "__main__":
    main()
