# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with two kinds of local shells, a history, programs from Alpine Linux, and a clipboard. Only for the section "linux"."""
import base64
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path
from types import SimpleNamespace

from fake_replace import ReplaceApp

INSIDE = "/test-work/auto/linux"
KINDS = ("Android", "Linux")


class LinuxApp(ReplaceApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.kinds, self.commands, self.offered, self.clip, self.late, self.banner = {}, [], None, "", None, None
        self.kind_menu = False
        self.space, self.exited, self.shade = False, set(), None         # the shade: None, "above" (the notification is further down), "folded" or "open"
        self.unasked, self.escaped, self.dead = True, False, set()            # Android's question about notifications; the tabs whose shell has ended

    @property
    def inside(self):
        return self.page == "Terminal" and INSIDE in self.here and not self.server_of(self.here)

    @property
    def kind(self):
        return self.kinds.get(self.active, "Android")

    @property
    def alpine(self):
        """The Linux system. It is unpacked at the first start."""
        return self.root / "linux"

    def local(self):
        key = self.active, self.kind
        if key not in self.shells:
            self.shells[key] = SimpleNamespace(far=False, folder=str(self.real(self.here)), mark="", ended=None, said=None)
            if self.kind == "Linux":
                self.shells[key].said = "Starting Linux…" if self.alpine.exists() else "Preparing Linux…"
            if self.kind == "Linux" and not self.bad("Linux does not start"):
                self.alpine.mkdir(exist_ok=True)
                (self.alpine / "alpine-release").write_text("3.23.0\n")
        return self.shells[key]

    def too_many(self):
        """Whether the tab shows a ZIP with more files than the app can open."""
        container = self.container_of(self.here)
        if not container or self.server_of(container) or "!/" in container or not zipfile.is_zipfile(source := self.real(container)):
            return False
        with zipfile.ZipFile(source) as opened:
            return len(opened.infolist()) > 50_000

    # The screen

    def draw_explore(self):
        if not self.too_many():
            return super().draw_explore()
        self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
        self.node(f"Location {self.here}", x=0, y=200, width=1400)
        if not self.bad("the app does not say that a ZIP has too many files"):
            self.node("Stopped: archive exceeds the index memory limit")
        return None

    def choose(self, kind):
        self.kind_menu = False
        self.kinds[self.active] = kind
        if kind == "Linux" and self.bad("choosing Linux ends the other shell"):
            self.shells.pop((self.active, "Android"), None)

    def draw_terminal(self):
        super().draw_terminal()
        if not self.inside:
            if self.active in self.dead and not self.shell_here:
                self.node("Shell exited with status 0")
                self.node("Restart", lambda: None if self.bad("Restart starts no new shell") else self.dead.discard(self.active))
            return
        shell = self.local()
        self.node(f"{self.kind} shell", x=1250, y=100, width=120)
        for number, kind in enumerate(KINDS if self.kind_menu else ()):
            shown = kind == (self.kind if not self.bad("the menu marks the wrong shell") else KINDS[self.kind == "Android"])
            row = self.node("", lambda kind=kind: self.choose(kind), x=500, y=2300 + 200 * number, kind="group")
            self.node(kind, x=600, y=2300 + 200 * number, parent=row)
            self.node("On screen" if shown else "Still running" if (self.active, kind) in self.shells else "Not started yet", x=600, y=2340 + 200 * number, parent=row)
        if shell.said and self.bad(f"the line {shell.said!r} stays"):
            self.node(f"{shell.said}\n$ ")
        if shell.ended is not None:
            self.node("Shell closed" if shell.ended == "closed" else f"Shell exited with status {shell.ended}")
            self.node("Restart", lambda: self.shells.pop((self.active, self.kind)))

    def draw(self):
        if self.shade:
            self.nodes, self.y = [], 100
            if self.shade == "above":
                self.node("Another notification")
                return self.nodes
            self.node("1 terminal session running")
            if self.shade == "open":
                self.node("End local shells", self.end_shells)
            return self.nodes
        nodes = super().draw()
        if self.late and self.clock.now > self.late[0]:
            text, self.late = self.late[1], None
            if not self.bad("a hidden program does not run"):
                Path(f"{self.root}/sdcard{self.ran}").write_text("ran\n")
            if self.inside or self.bad("a hidden terminal changes the clipboard"):
                self.clip = text
                self.banner = self.inside and not self.bad("nothing says that the clipboard changed")
        if self.banner and self.inside:
            self.node("A program in the terminal changed the clipboard")
            self.banner = None
        return nodes

    # What is typed

    def move_to(self, address):
        super().move_to(address)
        shell = self.shells.get((self.active, self.kind))
        if shell and INSIDE in address and not self.bad("Linux does not follow the list"):
            shell.folder = str(self.real(address))

    def run_typed(self):
        typed, self.typed, self.space = " " * self.space + self.typed, "", False
        if not self.inside:
            if self.active in self.dead and not self.shell_here:
                return None
            if typed == "exit" and self.page == "Terminal" and not self.shell_here:
                self.dead.add(self.active)
            self.typed = typed
            return super().run_typed()
        if self.offered:                     # the history is open: Enter puts the command on the line
            typed, self.offered = self.offered, None
            if not self.bad("Enter runs the command from the history"):
                self.typed = typed
                return None
        if typed.startswith("sleep "):
            self.sleeping = self.active
            return self.local()
        if not typed.startswith(" ") or self.bad("a command after a space is kept"):
            self.commands.append(typed)
        if found := re.search(r"sleep (\d+); printf .*52;c;([\w+/=]+)", typed):
            self.late = self.clock.now + int(found[1]), base64.b64decode(found[2]).decode()
            self.ran = re.search(r"echo ran > /sdcard(/[\w./-]+)", typed)[1]
            return None
        return self.run_here(typed)

    def run_here(self, command):
        shell = self.local()
        if shell.ended is not None:
            return None
        linux, home = self.kind == "Linux", self.home
        for name in ("recommended-install", "auto-linux.txt"):
            command = command.replace(f"~/{name}", str(home / name))
        for old, new in (("/storage/emulated/0", f"{self.root}/sdcard"), ("/etc/alpine-release", str(self.alpine / "alpine-release" if linux else self.root / "nowhere")),
                         ("/usr/bin/pv", str(self.alpine / "pv")), ("apk add pv", self.apk_add()), ("restore-programs", "echo No programs are missing.")):
            command = command.replace(old, new)
        command = re.sub(r"unzip -q (\S+) -d (\S+?);", self.unzip, command)
        command = re.sub(r"(?<![\w/])/sdcard", str(self.root / "sdcard"), command)
        says = "Installing" if self.bad("recommended-install does not ask") else "Nothing was downloaded."
        (home / "recommended-install").write_text(f"echo {says}\n")
        state = self.root / "shell-state"
        state.unlink(missing_ok=True)
        script = f"cd '{shell.folder}'; export MARK='{shell.mark}'\n{command}\nprintf '%s\\n%s' \"$PWD\" \"$MARK\" > {state}"
        version = "" if self.bad("another shell than fish runs") else "4.10.0"
        done = subprocess.run(["bash", "-c", script], env={**os.environ, "HOME": str(home), "LC_ALL": "C.UTF-8", "version": version}, capture_output=True, check=False)
        (home / "recommended-install").unlink()
        if not state.exists():
            shell.ended = done.returncode
            return None
        before, (shell.folder, shell.mark) = shell.folder, state.read_text().split("\n")
        if shell.folder != before and not self.bad("the list does not follow Linux"):
            super().move_to("/storage/emulated/0" + shell.folder.removeprefix(f"{self.root}/sdcard"))
        return None

    def unzip(self, match):
        source, target = match.groups()
        if self.kind != "Linux" or self.bad("Linux has no unzip"):
            return "sh -c 'echo unzip: not found; exit 127';"
        one = f"'{target}/box 07/n\u00f6te 0007.txt'"
        after = f"rm {one};" if self.bad("unzip leaves a file out") else f"printf 7 > {one};" if self.bad("unzip cuts a file short") else ""
        return f"{sys.executable} -m zipfile -e {source} {target}; {after} {'false' if self.bad('unzip reports a problem') else 'true'};"

    def apk_add(self):
        if self.bad("the phone has no internet"):
            return "echo WARNING: fetching: temporary error"
        if self.bad("apk installs nothing"):
            return "echo OK"
        (self.root / "pv").write_text("#!/bin/sh\necho pv 1.12.7\n")
        (self.root / "pv").chmod(0o755)
        return f"cp {self.root}/pv {self.alpine}/pv; echo OK"

    def advance(self, job):
        """The rounds of the section "zip-repeats"."""
        if job["verb"] == "Extract" and "again" in job["title"] and job["plan"]:
            target = str(job["plan"][0][1])
            if "/out07/" in target and self.bad("one round stands still"):
                if self.clock.now < job.setdefault("until", self.clock.now + 60):
                    return None
            if "/out13/" in target and self.bad("a file of one round is cut short"):
                source = job["plan"][0][0]
                done = super().advance(job)
                if source.is_file():
                    self.real(target).write_bytes(b"short")
                return done
        return super().advance(job)

    # Settings

    def draw_group(self, group):
        super().draw_group(group)
        if group == "Cache":
            self.node("Remove", self.ask_remove)
            self.nodes[-1]["enabled"] = self.alpine.exists()
            if self.banner:
                self.node(self.banner)
                self.banner = None

    def ask_remove(self):
        if any(kind == "Linux" and shell.ended is None for (_, kind), shell in ((key, each) for key, each in self.shells.items() if isinstance(key, tuple))):
            if not self.bad("Linux is removed while a shell runs in it"):
                self.banner = "Close the Linux terminals first."
                return
            self.banner = "Close the Linux terminals first."
            shutil.rmtree(self.alpine)
            return
        self.show("remove")

    def draw_remove(self):
        self.node("Remove the Linux system?")
        self.node("Files in your home folder stay, also your settings and the command history.")
        self.node("Cancel", lambda: self.remove(False))
        self.node("Remove", lambda: self.remove(True))

    def remove(self, sure):
        if sure or self.bad("Cancel removes Linux"):
            if self.bad("Remove leaves the programs"):
                pass
            else:
                shutil.rmtree(self.alpine)
            if self.bad("Remove deletes a file in the home folder"):
                (self.home / "auto-linux.txt").unlink()
        if sure:
            self.banner = "Removed the Linux system and freed 9.1 MB."
        self.show()

    # The app as a whole

    def stop(self):
        super().stop()
        self.offered, self.typed, self.banner, self.dead = None, "", None, set()
        if self.bad("the history is lost at a force-stop"):
            self.commands = []
        if (self.alpine / "pv").exists() and self.bad("a program is gone after a force-stop"):
            (self.alpine / "pv").unlink()

    def notices(self):
        return super().notices() + (["End local shells"] if self.sleeping is not None else [])

    def end_shells(self):
        if self.bad("End local shells does nothing"):
            return
        number, self.sleeping = self.sleeping, None
        for key, shell in self.shells.items():
            if isinstance(key, tuple):
                shell.ended = "closed"
        if self.bad("the app asks about a shell that has ended"):
            self.exited.add(number)

    def ask_close(self, number):
        if number in self.exited:
            return self.show("closing", number)
        return super().ask_close(number)

    # agent-device and adb

    def swiped(self, way, millis):
        """A finger went [way] pixels along the folder line in this time."""
        far = abs(way) / 3.5
        if self.inside and not self.bad("a swipe changes nothing") and (far >= 64 or far >= 24 and (far / millis >= 0.4 or self.bad("a short swipe changes the shell"))):
            self.choose(KINDS[(way < 0) != self.bad("a swipe goes the wrong way")])

    def go(self, name):
        if name == "Terminal" and self.inside and not self.bad("the Terminal button opens no menu"):
            self.kind_menu = True
            return
        self.kind_menu = False
        super().go(name)
        if self.unasked and self.page == "Jobs":
            self.escaped = True
            self.show("notify")

    def draw_notify(self):
        self.node("Allow FileXplorer to send you notifications?")
        self.node("Allow", self.allowed)
        self.node("Don't allow", self.show)

    def allowed(self):
        self.unasked = False
        self.show()

    def command(self, *args, stdin=None):
        self.escaped = False
        if args[0] == "back" and self.kind_menu:
            self.kind_menu = False
            return ""
        if args[0] == "swipe" and self.inside and args[2] == args[4] and 100 <= int(args[2]) < 190:
            self.swiped(int(args[3]) - int(args[1]), 250)
            return ""
        if args[:2] == ("gesture", "path") and self.inside:
            first, *_, last = json.loads(args[2])["samples"]
            if 100 <= first["point"]["y"] < 190:
                self.swiped(last["point"]["x"] - first["point"]["x"], last["offsetMs"])
            return ""
        if args[0] == "press" and self.shade:
            self.press(int(args[1]), int(args[2]))
            return ""
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if self.inside and command == "input keyevent 19":
            self.offered = self.commands[-1] if self.commands else None
        elif self.inside and command == "input keyevent 62":
            self.space = True
        elif self.inside and command == "input keycombination 113 59 50":
            self.typed = self.clip
        elif command.startswith("input swipe") and self.shade:
            down = int(command.split()[5]) > int(command.split()[3])
            if not self.bad("do-not-disturb hides the notification"):
                self.shade = "open" if down and self.shade != "above" else "folded" if self.shade == "above" else self.shade
        elif command.startswith("dumpsys window | grep mCurrentFocus"):
            return 0, "mCurrentFocus=Window{1 u0 NotificationShade}" if self.shade and self.shade != "open" else "mCurrentFocus=Window{1 u0 app}"
        elif command.startswith("dumpsys notification") and "mIntercept" in command:
            return 0, "mIntercept=true\n"
        elif command.startswith("cmd statusbar") and (self.sleeping is not None or self.shade):
            self.shade = "above" if "expand" in command else None
        else:
            return super().shell(command, stdin)
        return 0, ""
