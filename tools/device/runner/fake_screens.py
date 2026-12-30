# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with large text and a turned screen, thumbnails, memory, the editor's Find and the search for files."""
import fnmatch
import re
import shlex
import subprocess
from pathlib import Path

from fake_release import ReleaseApp

QUESTIONS = ("new", "rename", "waiting", "pasting", "chmod", "delete")
HOME = "/data/user/0/dev.muntedcrocodile.filexplorer/files/home"
LARGE = 8 * 1024 * 1024


class ScreensApp(ReleaseApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.system = {"font_scale": "1.0", "accelerometer_rotation": "1", "user_rotation": "null"}
        self.slide, self.pid, self.flings, self.kept = 0, 4242, 0, True
        self.bar, self.search, self.show_problems, self.back = None, {}, False, None

    @property
    def big(self):
        return self.system["font_scale"] == "2.0"

    @property
    def wide(self):
        return self.system["user_rotation"] == "1"

    def real(self, address):
        if address.startswith(HOME):
            return self.home / address[len(HOME):].lstrip("/")
        return super().real(address)

    # Large text: only a few lines of a question are on the screen at once

    def draw(self):
        nodes = super().draw()
        asking = self.top and self.top[0] in QUESTIONS or not self.top and any(job["question"] for job in self.jobs)
        if not self.big or not asking or self.page in ("DocumentsUI", "Access", "Grant"):
            self.slide = 0
            return nodes
        lines = sorted({node["rect"]["y"] for node in nodes if node["rect"]["y"] >= 100})
        if self.wide:
            lines = [y for y in lines if not any(node["rect"]["y"] == y and self.out_of_reach(node["label"]) for node in nodes)]
            if self.top and self.top[0] == "rename" and self.bad("the button Rename is out of reach"):
                lines.remove(max(node["rect"]["y"] for node in nodes if node["label"] == "Rename"))
        # On its side, a text can be taller than its room. Then only every third scroll changes what is seen.
        slow = 3 if self.wide else 1
        window = 4 if self.wide else 6
        last = max(0, len(lines) - window)
        self.slide = min(self.slide, (last + 1) // 2 * slow)
        first = min(self.slide // slow * 2, last)
        seen = lines[first:first + window]
        for node in nodes:
            if node["rect"]["y"] >= 100 and node["rect"]["y"] not in seen:
                node["hidden"] = True
        return nodes

    def out_of_reach(self, label):
        return (label == "Delete permanently" and self.bad("a button is out of reach")
                or label == "Keep both" and self.bad("an answer is out of reach")
                or label.startswith("Changed since") and self.bad("a note about a changed file is out of reach")
                or label == "Cancel copy" and self.top and self.bad("a button for the waiting files is out of reach"))

    def draw_new(self):
        super().draw_new()
        self.node("Cancel", self.show)

    def draw_chmod(self, message):
        super().draw_chmod(message)
        for label in ("Owner read", "Group write", "Others execute"):
            self.node(label)

    def draw_delete(self):
        super().draw_delete()
        self.node("This cannot be undone: there is no trash.")
        self.node(f"• {self.visible(self.under(self.selected[0]))}")

    def draw_question(self, job):
        super().draw_question(job)
        for label in ("Existing: 9 B · modified today", "Incoming: 9 B · modified today", "Cancel job", "Decide later"):
            self.node(label, (lambda: job.update(status="Cancelled", plan=[], question=None)) if label == "Cancel job" else None)

    # Thumbnails

    def draw_explore(self):
        super().draw_explore()
        here = self.here
        self.node("Search here", self.open_search, x=550, y=100, width=90)
        if here.endswith("/types"):
            self.node("Switch to list view" if self.grid else "Switch to grid view", self.turn, x=400, y=100, width=90)
            broken = 1 if self.bad("a broken video is not counted") else 2
            self.nodes = [node for node in self.nodes if " shown · " not in node["label"]]
            self.status(7, f" · {broken} thumbnails failed" if self.grid else "")

    def draw_long(self, folder):
        super().draw_long(folder)
        above = self.here.rpartition("/")[0]
        self.node(above.rpartition("/")[2], lambda: self.move_to(above), x=100, y=50, width=60)

    def draw_group(self, group):
        super().draw_group(group)
        if group == "Cache":
            self.node("Copies made for other apps: 0 B. Copies less than an hour old are kept.")
            self.node("Thumbnails: 1.6 MB" if self.kept else "Thumbnails: 0 B")
            self.node("Clear cache", lambda: setattr(self, "kept", False))

    def tick(self):
        super().tick()
        if self.here.endswith("/types") and self.grid and self.bad("broken pictures are fetched again and again"):
            self.received += 50_000

    # The editor's Find

    def draw_editor(self, path, message=None):
        super().draw_editor(path, message)
        self.node("Find", lambda: setattr(self, "bar", {"on": set(), "at": None, "replace": False}), x=600, y=210, width=100)
        if self.bar is None:
            return
        number, problem = self.look_for()
        y = self.y = self.y + 110
        self.node(self.text.get("find", ""), kind="text-field", editable=True, key="find", x=0, y=y, width=600)
        if self.text.get("find"):
            self.node(f"{self.bar['at']}/{number}" if self.bar["at"] else str(number), x=620, y=y, width=80)
        self.node("Previous match", x=800, y=y, width=90)
        self.node("Next match", lambda: self.bar.update(at=1), x=900, y=y, width=90)
        self.node("Close find", lambda: setattr(self, "bar", None), x=1000, y=y, width=90)
        for x, label in ((0, "Aa"), (100, ".*")):
            self.node(label, lambda label=label: self.bar.update(on=self.bar["on"] ^ {label}), x=x, y=y + 110, width=90)
        self.node("Replace…", lambda: self.bar.update(replace=True), x=900, y=y + 110, width=200)
        self.y = y + 110
        if problem:
            self.node(problem)
        if self.bar["replace"]:
            self.node(self.text.get("replace", ""), kind="text-field", editable=True, key="replace", x=0, width=600)
            self.node("Replace", lambda: self.replace(1), x=700, y=self.y, width=200)
            self.node("All", lambda: self.replace(0), x=1000, y=self.y, width=200)

    def look_for(self):
        """(number, problem) for the text in the field."""
        text, case, regex = self.text.get("find", ""), "Aa" in self.bar["on"], ".*" in self.bar["on"]
        if regex and "{1000}){1000}" in text:
            if self.bad("the editor hangs on a large pattern"):
                return 0, None
            return 0, "This pattern is too large. Use fewer groups or smaller repeat counts."
        if regex and "À-힣" in text and not case:
            return 0, "Invalid pattern" if self.bad("the refusal says nothing useful") else "This pattern can't ignore case. Turn on Match case."
        if case and self.bad("Match case has no effect"):
            case = False
        pattern = text if regex else re.escape(text)
        return len(re.findall(pattern, self.text["editor"], 0 if case else re.I)) if text else 0, None

    def replace(self, count):
        text, by = self.text["find"], self.text["replace"]
        pattern, by = (text, by.replace("$1", r"\1")) if ".*" in self.bar["on"] else (re.escape(text), by)
        if self.bad("Replace leaves the group out"):
            by = by.replace(r"\1", "$1")
        self.text["editor"] = re.sub(pattern, by, self.text["editor"], count=count)
        self.bar["at"] = None

    def write_text(self, path):
        if path.name != "find.txt":
            return super().write_text(path)
        if not self.bad("Replace is not saved"):
            path.write_text(self.text["editor"] + "\n")
        return self.show("editor", path)

    def open(self, path, folder):
        super().open(path, folder)
        self.bar = None
        self.text.pop("find", None)
        self.text.pop("replace", None)

    # The search

    def open_search(self):
        """The form has what was searched last in this tab. What was only typed is gone."""
        self.text.pop("Min size", None)
        if self.search.get("tab") != self.active:
            for name in ("search name", "mode", "Containing text (optional)"):
                self.text.pop(name, None)
        self.show("search")

    def draw_search(self):
        state = self.search if self.search.get("tab") == self.active else {}
        self.node("Search", x=0, y=100, width=300)
        self.node("Close", self.show, x=400, y=100, width=100)
        size = self.text.get("Min size", "")
        wrong = bool(size) and not re.fullmatch(r"\d+( ?[kMG]?i?B)?", size)
        self.node("Search", self.look_up, x=1000, y=101, width=300)
        self.nodes[-1]["enabled"] = not wrong or self.bad("a wrong size is taken")
        self.y = 110
        if self.show_problems:
            self.node(f"{self.here}/locked")
            self.node("Permission denied")
            self.node("Close", lambda: setattr(self, "show_problems", False), y=self.y + 110)
            self.nodes = self.nodes[-3:]
            return
        if state:
            self.node(state["status"], lambda: setattr(self, "show_problems", "place" in state["status"]))
        self.node(f"In {self.here} (recursive; links and archives are not followed)")
        self.field("search name", "Name")
        for mode in ("Contains", "Glob (*, ?)", "Regex"):
            self.choice(mode, self.text.get("mode", "Contains") == mode, lambda mode=mode: self.text.update(mode=mode))
        self.field("Min size")
        if wrong:
            self.node("Use a size such as 500 kB, 10 MB or 4 GiB")
        self.field("Containing text (optional)")
        for path in state.get("results", ()):
            row = self.node("", lambda path=path: self.go_to(path))
            self.node(Path(path).name, y=self.y, parent=row)
            self.node(path)

    def go_to(self, path):
        self.back = self.here
        self.move_to(path.rpartition("/")[0])
        self.show()
        if self.bad("the results are gone after one was opened"):
            self.search = {}

    def look_up(self):
        base, name, mode = self.real(self.here), self.text.get("search name", ""), self.text.get("mode", "Contains")
        inside, found, large, locked = self.text.get("Containing text (optional)", ""), [], 0, 0
        for path in sorted(base.rglob("*")):
            relative = path.relative_to(base)
            if relative.parts[0] == "locked":
                locked = 1
                if self.bad("the search stops at a locked folder"):
                    break
                if len(relative.parts) > 1:
                    continue
            if mode == "Regex":
                right = re.search(name, path.name, re.I)
            elif mode.startswith("Glob") and not self.bad("glob finds too little"):
                right = fnmatch.fnmatch(path.name.lower(), name.lower())
            else:
                right = (name.strip("*") if mode != "Contains" else name).lower() in path.name.lower()
            if right and inside:
                if path.is_dir():
                    continue
                data = path.read_bytes()
                large += len(data) > LARGE
                right = inside.encode() in data[:LARGE]
            if right:
                found.append(f"{self.here}/{relative}")
        status = f"Finished: 9 checked, {len(found)} found"
        if large and not self.bad("the search is silent about a large file"):
            status += ", 1 large file searched only in its first 8 MiB"
        if locked and not self.bad("the search is silent about a locked folder"):
            status += " · 1 place could not be searched"
        self.search = {"tab": self.active, "status": status, "results": found}

    # agent-device and adb

    def command(self, *args, stdin=None):
        name = args[0]
        if name == "scroll" and self.big:
            self.slide = max(0, self.slide + (1 if args[1] == "down" else -1))
        elif name == "scroll" and args[1] == "top":
            self.offset = 0
        elif name == "swipe":
            self.fling(int(args[2]) > int(args[4]))
        elif name == "back" and self.page == "Explore" and not self.top and not self.selected and self.back:
            self.move_to(self.back)
            self.back = None
        return super().command(*args, stdin=stdin)

    def fling(self, down):
        self.flings += 1
        folder = self.real(self.here)
        last = max(0, sum(1 for _ in folder.iterdir()) - 40)
        if self.bad("the list does not scroll") or self.grid and self.bad("the grid does not scroll"):
            return
        self.offset = min(self.offset + 50, last) if down else max(self.offset - 50, 0)
        if self.flings == 30 and self.bad("the app dies while scrolling"):
            self.pid += 1

    def turn(self):
        super().turn()
        self.flings = 0

    def stop(self):
        super().stop()
        self.search, self.show_problems, self.bar, self.back = {}, False, None, None
        for each in ("search name", "mode", "Min size", "Containing text (optional)"):
            self.text.pop(each, None)

    def shell(self, command, stdin=None):
        words = shlex.split(command) if command.startswith("settings ") else []
        if words[1:2] == ["get"]:
            return 0, self.system[words[3]] + "\n"
        if words:
            value = words[4] if words[1] == "put" else "null"
            if not (words[3] == "font_scale" and value == "1.0" and self.bad("the font stays large")):
                self.system[words[3]] = value
            return 0, ""
        if command == "dumpsys window displays":
            # A copy of the screen for a viewer comes first here. It is no part of the phone.
            own = "3200x1440" if self.wide else "1440x3200"
            return 0, "".join(f"  Display: mDisplayId={number}\n    init={size} 560dpi cur={size} app={size}\n" for number, size in ((7, "622x1280"), (0, own)))
        if command.startswith("dumpsys meminfo"):
            total = 100_000 + min(self.flings, 50) * 1000
            if self.grid and self.flings > 10 and self.bad("the grid needs too much memory"):
                total = 790_000
            return 0, f"   Native Heap    {total // 2}    1    1\n        TOTAL   {total}  1 1\n App Summary\n           TOTAL PSS:   {total}   TOTAL RSS:   1\n"
        if command.startswith("dumpsys gfxinfo"):
            return 0, ("Total frames rendered: 100\nJanky frames: 3 (3.00%)\n50th percentile: 9ms\n90th percentile: 12ms\n99th percentile: 40ms\n")
        if command.startswith("pidof"):
            return (0, f"{self.pid}\n") if self.running else (1, "")
        return super().shell(command, stdin)

    def shell_line(self, command):
        super().shell_line(command)
        if "rm -rf ~/auto-search" in command and self.bad("the test folder stays in the home"):
            subprocess.run(["sh", "-c", f"mkdir -p {self.home}/auto-search; echo auto-search > {self.root}/sdcard/FileXplorerFixtures/test-work/auto/left.txt"], check=False)
