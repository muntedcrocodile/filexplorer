#!/usr/bin/env python3
"""Host acceptance for the exact pty.c compiled into Android JNI. No ADB/device use.

Builds in a temporary directory. Uses the host's genuine interactive Bash, not an
Android substitute. Android system mksh acceptance lives in androidTest sources.
"""
import ctypes as c
import errno
import fcntl
import os
from pathlib import Path
import signal
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]


def main():
    with tempfile.TemporaryDirectory(prefix="filexplorer-pty-") as temporary:
        temp = Path(temporary)
        library = temp / "pty.so"
        subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-shared", "-fPIC",
                        str(ROOT / "src/main/cpp/pty.c"), "-o", str(library)], check=True)
        lib = c.CDLL(str(library), use_errno=True)
        lib.fx_spawn.argtypes = [c.c_char_p, c.c_char_p, c.POINTER(c.c_char_p), c.c_ushort,
                                c.c_ushort, c.c_ushort, c.c_ushort, c.POINTER(c.c_int)]
        lib.fx_read.argtypes = [c.c_int, c.c_void_p, c.c_size_t, c.c_int]
        lib.fx_write.argtypes = [c.c_int, c.c_void_p, c.c_size_t]
        cwd = temp / "directory 'quoted' 日本語\nline"
        cwd.mkdir()
        env = (c.c_char_p * 6)(b"PATH=/usr/bin:/bin", b"TERM=xterm-256color",
                              b"PS1=FX_PROMPT> ", b"PS2=FX_CONT> ",
                              os.fsencode(f"HOME={temporary}"), None)
        result = (c.c_int * 2)()
        assert lib.fx_spawn(b"/does/not/exist", os.fsencode(cwd), env, 24, 80, 0, 0, result) == -errno.ENOENT
        assert lib.fx_spawn(b"/bin/bash", b"/does/not/exist", env, 24, 80, 0, 0, result) == -errno.ENOENT
        assert lib.fx_spawn(b"/bin/bash", os.fsencode(cwd), env, 0, 80, 0, 0, result) == -errno.EINVAL
        # Deliberately make a non-CLOEXEC parent descriptor; it must not reach the shell.
        with open("/dev/null", "rb") as parent:
            inherited = fcntl.fcntl(parent.fileno(), fcntl.F_DUPFD, 200)
        try:
            assert lib.fx_spawn(b"/bin/bash", os.fsencode(cwd), env, 24, 80, 640, 480, result) == 0
        finally:
            os.close(inherited)
        fd, pid = result
        transcript = bytearray()

        def send(data):
            if isinstance(data, str):
                data = data.encode()
            until = time.monotonic() + 5
            while data:
                n = lib.fx_write(fd, data, len(data))
                assert n >= 0, n
                data = data[n:]
                assert time.monotonic() < until, "write timeout"
                if n == 0:
                    time.sleep(.002)

        def expect(token, timeout=5):
            if isinstance(token, str):
                token = token.encode()
            until = time.monotonic() + timeout
            while token not in transcript:
                buffer = c.create_string_buffer(4096)
                n = lib.fx_read(fd, buffer, len(buffer), 25)
                assert n >= 0, (n, bytes(transcript))
                transcript.extend(buffer.raw[:n])
                assert time.monotonic() < until, ("missing", token, bytes(transcript))
            data = bytes(transcript)
            transcript.clear()
            return data

        reaped = False
        try:
            # Host /etc/bash.bashrc may override inherited PS1; this is test-user input.
            send("PS1='FX_PROMPT> '; stty -echo; printf '\\nREADY\\n'\n")
            expect(b"\r\nREADY\r\n")
            send(f"test -t 0 && test -t 1 && test -t 2 && test -r /dev/tty && test ! -e /proc/$$/fd/{inherited} && printf 'TTY_OK\\n'\n")
            expect(b"TTY_OK\r\n")
            send("FX_STATE=retained\n")
            send("printf 'STATE:%s\\n' \"$FX_STATE\"; pwd -P\n")
            data = expect(b"STATE:retained\r\n")
            # pwd can arrive in a later read, so use a separate framed assertion.
            send("test \"$PWD\" = \"$(pwd -P)\" && printf 'CWD_OK\\n'\n")
            data += expect(b"CWD_OK\r\n")
            assert os.fsencode(cwd).replace(b"\n", b"\r\n") in data
            print("PASS controlling PTY, exact cwd, exec/chdir errors, descriptor isolation, persistent shell state")

            send("stty -icanon -echo min 1 time 0; printf 'RAW_READY\\n'; dd bs=1 count=1 2>/dev/null | od -An -tu1; stty sane; stty -echo; printf 'RAW_DONE\\n'\n")
            expect(b"RAW_READY\r\n")
            send(b"Q")
            assert b"81" in expect(b"RAW_DONE\r\n")
            send("stty -echo; printf 'SECRET_READY\\n'; read -r hidden; printf 'SECRET_LENGTH:%s\\n' \"${#hidden}\"\n")
            expect(b"SECRET_READY\r\n")
            send("never-echo-this\n")
            data = expect(b"SECRET_LENGTH:15\r\n")
            assert b"never-echo-this" not in data
            # Ctrl-D is a line-discipline EOF for read, not unconditional process termination.
            send("printf 'EOF_READY\\n'; read -r value; printf 'READ_STATUS:%s\\n' \"$?\"\n")
            expect(b"EOF_READY\r\n")
            send(b"\x04")
            expect(b"READ_STATUS:1\r\n")
            print("PASS immediate raw bytes, program-controlled echo, canonical Ctrl-D")

            send("sleep 60\n")
            until = time.monotonic() + 5
            while os.tcgetpgrp(fd) == pid:
                assert time.monotonic() < until
                time.sleep(.01)
            send(b"\x1a")
            expect("Stopped")
            send("jobs; fg\n")
            until = time.monotonic() + 5
            while os.tcgetpgrp(fd) == pid:
                assert time.monotonic() < until
                time.sleep(.01)
            send(b"\x03")
            expect("FX_PROMPT> ")
            send("printf 'AFTER_INTERRUPT\\n'\n")
            expect(b"AFTER_INTERRUPT\r\n")
            send("python3 -c \"import os,signal,time; signal.signal(signal.SIGWINCH,lambda *a: print('WINCH_OK',*os.get_terminal_size(),flush=True)); print('WINCH_READY',flush=True); time.sleep(60)\"\n")
            expect(b"WINCH_READY\r\n")
            assert lib.fx_resize(fd, 37, 101, 808, 592) == 0
            data = expect(b"WINCH_OK 101 37\r\n")
            send(b"\x03")
            send("printf 'WINCH_FINISHED\\n'\n")
            expect(b"WINCH_FINISHED\r\n")
            print("PASS foreground process groups, Ctrl-Z/fg/Ctrl-C, TIOCSWINSZ + SIGWINCH")

            # Demonstrate why foreground==shell and an earlier prompt cannot certify safety:
            # a shell builtin read holds the same group and must continue receiving user bytes.
            send("printf 'BUILTIN_READY\\n'; read -r line; printf 'BUILTIN:%s\\n' \"$line\"\n")
            expect(b"BUILTIN_READY\r\n")
            assert os.tcgetpgrp(fd) == pid
            send("still-direct-input\n")
            expect(b"BUILTIN:still-direct-input\r\n")
            # An unfinished editor buffer also has the shell foreground group. No navigation
            # bytes are injected. The user completes it normally; cwd never changes.
            send("printf 'LINE:%s\\n' ")
            assert os.tcgetpgrp(fd) == pid
            send("user-completed\n")
            expect(b"LINE:user-completed\r\n")
            send("pwd -P; printf 'BOUNDARY_DONE\\n'\n")
            data = expect(b"BOUNDARY_DONE\r\n")
            assert os.fsencode(cwd).replace(b"\n", b"\r\n") in data
            print("PASS demonstrated unsafe shell-group heuristic; direct builtin/partial-line input remains intact")

            send("exit 7\n")
            until = time.monotonic() + 5
            while True:
                code = lib.fx_wait(pid)
                if code != -2147483648:
                    assert code == 7, code
                    reaped = True
                    break
                assert time.monotonic() < until
                time.sleep(.01)
            print("PASS exit status and child reaping")
        finally:
            if not reaped:
                lib.fx_signal(fd, pid, signal.SIGKILL)
                until = time.monotonic() + 5
                while lib.fx_wait(pid) == -2147483648 and time.monotonic() < until:
                    time.sleep(.01)
            lib.fx_close(fd)


if __name__ == "__main__":
    main()
