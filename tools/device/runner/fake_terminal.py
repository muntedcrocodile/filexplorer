# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with shells that keep their folder and their variables, know their size, and end."""
import os
import shlex
import subprocess
from types import SimpleNamespace

from fake_trouble import TroubleApp

INSIDE = "/test-work/auto/term"


class TerminalApp(TroubleApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.shells = {}

    @property
    def shell_here(self):
        """The shell of the active tab, for the tabs that the section "terminal" uses."""
        far = self.server_of(self.here)
        if not far and INSIDE not in self.here:
            return None
        start = str(self.real(self.here)) if not far else str(self.root)
        new = SimpleNamespace(far=bool(far), folder=start, mark="", ended=None, size=None)
        return self.shells.setdefault(self.active, new)

    def draw_terminal(self):
        super().draw_terminal()
        shell = self.shell_here
        if shell and shell.ended is not None and not self.bad("the end of a shell is not shown"):
            self.node(("Remote shell" if shell.far else "Shell") + f" exited with status {shell.ended}")
            self.node("Reconnect" if shell.far else "Restart", lambda: self.again(shell))

    def again(self, shell):
        if not shell.far and self.bad("Restart brings the old shell back"):
            shell.ended = None
        elif not (shell.far and self.bad("Reconnect does nothing")):
            self.shells.pop(self.active)

    def move_to(self, address):
        super().move_to(address)
        if (shell := self.shells.get(self.active)) and not shell.far and INSIDE in address and not self.bad("the terminal does not follow the list"):
            shell.folder = str(self.real(address))

    def shell_line(self, command):
        shell = self.shell_here
        if not shell or self.page != "Terminal":
            return super().shell_line(command)
        if shell.ended is not None:
            return None
        if "printf '\\033[9999" in command and self.bad("hostile output ends the app"):
            self.pid += 1
        if "urandom" in command and self.bad("the shell is dead after hostile output"):
            shell.ended = 1
        if "seq 1 3000;" in command and self.bad("long output ends the shell"):
            shell.ended = 1
        if self.wide and self.bad("turning the phone ends the shell"):
            shell.mark = ""
        size = "24 110" if self.wide and not self.bad("the shell keeps its old size") else "50 45"
        state = self.root / "shell-state"
        state.unlink(missing_ok=True)
        command = command.replace("/storage/emulated/0", f"{self.root}/sdcard").replace("stty size < /dev/tty", f"echo {size}")
        script = f"cd {shlex.quote(shell.folder)}; export MARK={shlex.quote(shell.mark)}\n{command}\nprintf '%s\\n%s' \"$PWD\" \"$MARK\" > {state}"
        done = subprocess.run(["bash", "-c", script], env={**os.environ, "HOME": str(self.home), "LC_ALL": "C.UTF-8", "TERM": "dumb"}, capture_output=True, check=False)
        if not state.exists():
            shell.ended = done.returncode
            return None
        before, (shell.folder, shell.mark) = shell.folder, state.read_text().split("\n")
        if shell.folder != before and not shell.far and not self.bad("the list does not follow the terminal"):
            super().move_to("/storage/emulated/0" + shell.folder.removeprefix(f"{self.root}/sdcard"))
        return None

    def stop(self):
        super().stop()
        self.shells = {}
