# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's terminal. What is typed really runs, in a shell of this machine that keeps its folder and a variable."""
import base64
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

from steps_restore import RESTORE
from stand_in.places import LOCAL

KINDS = ("Android", "Linux")
OLD_LIST = "the list of the home is one of an earlier run"


class Shells:
    def begin(self):
        self.home, self.alpine = self.root / "data/app/files/home", self.root / "linux"          # [alpine]: the Linux system. It is unpacked at the first start
        for path, data in {"app/files/home/.history": b"ls\n", "app/files/jobs/one job.json": b"{}", "app/databases/x.db": b"data", "app/databases/x.db-journal": b"",
                           "app/cache/a": b"a", "de/code_cache/shader": b"s"}.items():
            (self.root / "data" / path).parent.mkdir(parents=True, exist_ok=True)
            (self.root / "data" / path).write_bytes(data)
        (self.root / "data/app/lib").symlink_to("nowhere")
        (self.root / "pv").write_text("#!/bin/sh\necho pv 1.12.7\n")          # the program that the steps install
        (self.root / "pv").chmod(0o755)
        self.kinds, self.commands, self.lines, self.clip, self.late = {}, [], set(), "", None        # the kind of each tab; the history; all that was typed; a program that is not done yet
        self.copied_elsewhere, self.exited, self.sleeping = False, set(), None

    def end_app(self):
        self.shells, self.typed, self.offered, self.kind_menu = {}, "", None, False
        self.commands = [] if self.bad("the history is lost at a force-stop") else self.commands
        if (self.alpine / "pv").exists() and self.bad("a program is gone after a force-stop"):
            (self.alpine / "pv").unlink()

    @property
    def inside(self):
        """Whether the terminal on the screen has two kinds of shells."""
        return self.page == "Terminal" and not self.server_of(self.here) and not self.old

    @property
    def shell_here(self):
        far = self.server_of(self.here) is not None
        key = self.active, "far" if far else self.kinds.get(self.active, "Android")
        if key not in self.shells:
            self.shells[key] = SimpleNamespace(far=far, folder=str(self.root if far or self.here == "/" else self.real(self.here)), mark="", ended=None, said=None)
            if key[1] == "Linux":
                line = "Starting Linux…" if self.alpine.exists() else "Preparing Linux…"
                self.shells[key].said = line if self.bad(f"the line {line!r} stays") else None
                if not self.bad("Linux does not start"):
                    self.alpine.mkdir(exist_ok=True)
                    (self.alpine / "alpine-release").write_text("3.23.0\n")
        return self.shells[key]

    def draw_terminal(self):
        self.node("Terminal view")
        shell, kind = self.shell_here, self.kinds.get(self.active, "Android")
        if self.inside:
            self.node(f"{kind} shell", x=1250, y=100, width=120)
        for number, each in enumerate(KINDS if self.kind_menu else ()):
            y, on_screen = 2300 + 200 * number, (each == kind) != self.bad("the menu marks the wrong shell")
            row = self.node("", lambda each=each: self.choose(each), x=500, y=y, kind="group")
            self.node(each, x=600, y=y, parent=row)
            self.node("On screen" if on_screen else "Still running" if (self.active, each) in self.shells else "Not started yet", x=600, y=y + 40, parent=row)
        if shell.said:
            self.node(f"{shell.said}\n$ ")
        if shell.ended is not None:
            self.ask("Shell closed" if shell.ended == "closed" else ("Remote shell" if shell.far else "Shell") + f" exited with status {shell.ended}",
                     {"Reconnect" if shell.far else "Restart": lambda: self.restart(shell)})

    def restart(self, shell):
        if not shell.far and self.bad("Restart brings the old shell back"):
            shell.ended = None
        elif not (shell.far and self.bad("Reconnect does nothing") or self.bad("Restart starts no new shell")):
            self.shells = {key: each for key, each in self.shells.items() if each is not shell}

    def choose(self, kind):
        self.kind_menu, self.kinds[self.active] = False, kind
        if kind == "Linux" and self.bad("choosing Linux ends the other shell"):
            self.shells.pop((self.active, "Android"), None)

    def swiped(self, way, millis, y):
        """A finger went [way] pixels along the folder line in this time."""
        far = abs(way) / 3.5
        if self.inside and 100 <= y < 190 and not self.bad("a swipe changes nothing") and (far >= 64 or far >= 24 and (far / millis >= 0.4 or self.bad("a short swipe changes the shell"))):
            self.choose(KINDS[(way < 0) != self.bad("a swipe goes the wrong way")])

    def shell_follows(self, address):
        shell = self.shells.get((self.active, self.kinds.get(self.active, "Android")))
        if shell and address.startswith(LOCAL) and "!/" not in address and not self.bad("the terminal does not follow the list"):
            shell.folder = str(self.real(address))

    # What is typed

    def do_type(self, text, *_, stdin=None):
        self.typed += text.replace("%s", " ")      # as Android's "input text"
        self.lines.add(text)

    def do_keyboard(self, *_, stdin=None):
        """Enter."""
        typed, self.typed = self.typed, ""
        if self.offered:                     # the history is open: Enter puts the command on the line
            typed, self.offered = self.offered, None
            if not self.bad("Enter runs the command from the history"):
                self.typed = typed
                return
        if not typed.startswith(" ") or self.bad("a command after a space is kept"):
            self.commands.append(typed)
        if found := re.search(r"sleep (\d+); printf .*52;c;([\w+/=]+)", typed):
            self.late = self.clock.now + int(found[1]), base64.b64decode(found[2]).decode(), re.search(r"echo ran > /sdcard(/[\w./-]+)", typed)[1]
        elif typed.startswith("sleep "):
            self.sleeping = self.active if self.shell_here else None
        elif typed == RESTORE:
            self.brought = not self.bad("the restore does nothing")
        elif not self.bad("the terminal does nothing") and not ("home-done.txt" in typed and self.bad(OLD_LIST)):       # then the new command does not finish
            self.run_line(typed)

    def after_program(self):
        """A program that wanted to change the clipboard later."""
        if self.late and self.clock.now > self.late[0]:
            (_, text, ran), self.late = self.late, None
            if not self.bad("a hidden program does not run"):
                Path(f"{self.root}/sdcard{ran}").write_text("ran\n")
            if self.inside or self.bad("a hidden terminal changes the clipboard"):
                self.clip = text
                self.say("A program in the terminal changed the clipboard")

    def run_line(self, command):
        shell, linux = self.shell_here, self.kinds.get(self.active) == "Linux"
        if shell.ended is not None:
            return
        if "/../jobs/*.json" in command:
            self.write_records()
        self.happens("line", command, shell)
        if (found := self.change("typed")) and found[0] in command:
            self.used.add(self.fault)
            command = command.replace(*found)
        size = "24 110" if self.wide and not self.bad("the shell keeps its old size") else "50 45"
        for old, new in (("/data/phone-test/", f"{self.root}/check/ssh/phone-test/"), ("/data/user_de/0/dev.muntedcrocodile.filexplorer", f"{self.root}/data/de"), (LOCAL, f"{self.root}/sdcard"),
                         ("stty size < /dev/tty", f"echo {size}"), ("/etc/alpine-release", str(self.alpine / "alpine-release" if linux else self.root / "nowhere")), ("/usr/bin/pv", str(self.alpine / "pv")),
                         ("apk add pv", f"cp {self.root}/pv {self.alpine}/pv; echo OK"), ("restore-programs", "echo No programs are missing."),
                         ("sh ~/recommended-install", "echo Nothing was downloaded.")):
            command = command.replace(old, new)
        command = re.sub(r"unzip -q (\S+) -d (\S+?);", self.unzip, command)
        command = re.sub(r"(?<![\w/])/sdcard", str(self.root / "sdcard"), command)
        if "tar -cf" in command and "/appdata.tar" in command:
            self.copy_data(shlex.split(command)[2])        # what sh -c gets
            return
        state = self.root / "shell-state"
        state.unlink(missing_ok=True)
        done = self.run_plain(f"cd {shlex.quote(shell.folder)}; export MARK={shlex.quote(shell.mark)}\n{command}\nprintf '%s\\n%s' \"$PWD\" \"$MARK\" > {state}")
        if not state.exists():
            shell.ended = done.returncode
            return
        before, (shell.folder, shell.mark) = shell.folder, state.read_text().split("\n")
        if shell.folder != before and shell.folder.startswith(f"{self.root}/sdcard") and not shell.far and not self.bad("the list does not follow the terminal"):
            self.move_to(LOCAL + shell.folder.removeprefix(f"{self.root}/sdcard"))

    def run_plain(self, script):
        version = "" if self.bad("another shell than fish runs") else "4.10.0"
        return subprocess.run(["bash", "-c", script], cwd=self.root, capture_output=True, check=False,
                              env={**os.environ, "HOME": str(self.home), "TIME_STYLE": "long-iso", "LC_ALL": "C.UTF-8", "TERM": "dumb", "version": version})

    def unzip(self, match):
        source, target = match.groups()
        if self.kinds.get(self.active) != "Linux" or self.bad("Linux has no unzip"):
            return "sh -c 'echo unzip: not found; exit 127';"
        after = self.change("unzipped")
        self.used |= {self.fault} if after else set()
        return f"{sys.executable} -m zipfile -e {source} {target}; cd {target}; {after[0] if after else 'true'};"

    def copy_data(self, command):
        """The list, then the copy, and between or after them something may go wrong."""
        place, file = self.root / "sdcard/FileXplorerFixtures/test-work/auto/appdata", self.root / "data/app/databases/x.db"
        enter, _, rest = command.removeprefix("if ").partition("; then ")
        if self.bad("the terminal cannot enter the data"):
            self.run_plain(command.replace(enter, f"cd {self.root}/nowhere", 1))
            self.copied_elsewhere = any((place / f"appdata{end}").exists() for end in (".tar", "-list.txt"))
            return
        listing, _, rest = rest.partition("; L=$?; ")
        if self.bad("the terminal cannot list the data"):
            listing = listing.replace("ls -laR .", "ls -laR ./nowhere", 1)
        self.run_plain(f"{enter} && {listing}; echo $? > {place}/L")
        self.happens("data listed", file)
        self.run_plain(f"{enter}; L=$(cat {place}/L); {rest.partition('; else ')[0]}")
        self.happens("data copied", place)

    def write_records(self):
        """The app's own record of each job. What the page Jobs shows is the same for a job on other files."""
        folder = self.home.parent / "jobs"
        shutil.rmtree(folder)
        folder.mkdir()
        for number, job in enumerate(self.jobs):
            what, _, target = job["title"].partition(" → ")
            noted = job["noted"] or [("file.txt", 0)]
            top = re.search(r'"(.*)"', what)
            first = {"status": "QUEUED", "kind": "ops.transfer", "title": job["title"], "created": max(changed for _, changed in noted) + 12_000,
                     "results": [{"name": name, "outcome": outcome.upper(), "message": note} for outcome, name, note in job["results"]],
                     "spec": {"sources": [{"k": "local", "path": f"{job['source']}/{top[1] if top else noted[0][0]}"}], "dest": {"k": "local", "path": target}, "move": what.startswith("Move")}}
            plan = [{"location": {"k": "local", "path": f"{job['source']}/{name}"}, "name": name, "type": "FILE", "device": 113, "changed": changed} for name, changed in noted]
            if self.bad("the record of a job misses files"):
                plan.pop()
            lines = ['["FXJ",3]', *(f"00000000 00000000 {json.dumps(each)}" for each in (first, {"changes": [[["plan"], plan]]}, {"status": job["status"].upper()}))]
            (folder / f"{number}.json").write_text(self.words("\n".join(lines)) + "\n")
