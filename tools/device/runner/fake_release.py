# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app's private data, terminal home, Settings, drafts, grid and About page, and an update of it."""
import os
import re
import shlex
import subprocess

from fake_archives import ArchiveApp

HIDDEN = "Show hidden entries (names starting with .)"
WINDOW = 60          # so many files of a long folder are on the screen at once


class ReleaseApp(ArchiveApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.stops, self.copied_elsewhere = 0, False
        self.version, self.installed = ("0.2.0", "200000"), "first"
        self.bookmarks, self.presets, self.hidden, self.drafts, self.grid, self.offset = [], [], False, {}, False, 0
        self.home = self.root / "data/app/files/home"
        for path, data in {"data/app/files/home/.history": b"ls\n", "data/app/files/jobs/one job.json": b"{}", "data/app/databases/x.db": b"data",
                           "data/app/databases/x.db-journal": b"", "data/app/cache/a": b"a", "data/de/code_cache/shader": b"s"}.items():
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.root / path).write_bytes(data)
        (self.root / "data/app/lib").symlink_to("nowhere")

    def update(self):
        """A newer version is installed over this one."""
        self.stop()
        self.stops = 0
        self.version, self.old = ("1.0.0", "1000000"), False
        for fault, act in {
            "the update loses a tab": lambda: self.tabs.pop(),
            "the update loses the bookmark": self.bookmarks.clear,
            "the update loses the preset": self.presets.clear,
            "the update resets the view": lambda: setattr(self, "hidden", False),
            "the update loses a connection": lambda: self.connections.pop("auto-webdav"),
            "the update loses the document folder": self.grants.clear,
            "the update loses the draft": self.drafts.clear,
            "the update loses a finished job": lambda: setattr(self, "jobs", [job for job in self.jobs if job["status"] == "Paused"]),
            "the update loses a password": lambda: self.connections.update({"auto-webdav": ("webdav", False)}),
            "the update loses the terminal's home": lambda: (self.home / "auto-home.txt").unlink(),
            "the app was installed anew": lambda: setattr(self, "installed", "again"),
        }.items():
            if self.bad(fault):
                act()

    # Explore

    def draw_explore(self):
        folder = self.real(self.here) if "!/" not in self.here and self.server_of(self.here) is None else None
        if folder and folder.is_dir() and sum(1 for _ in folder.iterdir()) > 500:
            return self.draw_long(folder)
        super().draw_explore()
        saved = self.here in self.bookmarks
        self.node("Remove bookmark" if saved else "Bookmark", lambda: self.show("bookmark"), x=850, y=100, width=90)
        return None

    def draw_long(self, folder):
        self.node("Refresh", lambda: None, x=700, y=100, width=90)
        self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
        self.node("Switch to list view" if self.grid else "Switch to grid view", self.turn, x=1000, y=100, width=90)
        self.node(f"Location {self.here}", x=0, y=200, width=1400)
        self.status(sum(1 for _ in folder.iterdir()))
        for path in sorted(folder.iterdir())[self.offset:self.offset + WINDOW]:
            self.node(path.name)
            self.node(f"Details and actions for {path.name}", x=1300, y=self.y, width=90)
        self.draw_selected()

    def turn(self):
        self.grid, self.offset = not self.grid, 0

    def draw_bookmark(self):
        self.node("Bookmark")
        self.field("Name")
        self.node("Save", lambda: (self.bookmarks.append(self.here), setattr(self, "bookmark", self.text["Name"]), self.show()))

    def marks(self):
        return [(address, self.bookmark) for address in self.bookmarks]

    def draw_drafts(self):
        self.node("Unsaved changes")
        for name, text in self.drafts.items():
            self.node(name)
            self.node(f"Saved 12:00 · {len(text)} characters · UTF-8")

    # Settings and About

    def draw_group(self, group):
        super().draw_group(group)
        if group == "View":
            self.choice(HIDDEN, self.hidden, lambda: setattr(self, "hidden", not self.hidden), "checkbox")
            for name in self.presets:
                self.node(name)
            self.field("New preset name")
            self.node("Save current", lambda: self.presets.append(self.text.pop("New preset name")))
        elif group == "About":
            self.node("About & licences", lambda: self.show("about"))
        elif group == "Drafts":
            self.node("Recovery drafts…", lambda: self.show("drafts"))

    def draw_about(self):
        version = "0.1.9" if self.bad("About shows another version") else self.version[0]
        self.node(f"FileXplorer {version} ({self.version[1]})")
        self.node("Free software under the GNU Affero General Public License v3.0 or later. Source: x")
        self.node("Copyright © 2026 FileXplorer contributors")
        self.node("OPEN-SOURCE LICENCES")
        for name in ("FileXplorer", "Bouncy Castle"):
            self.node(name, lambda name=name: self.show("licence", name))

    def draw_licence(self, name):
        if name == "Bouncy Castle" and self.bad("a licence text is missing"):
            self.node("Could not read the text.")
        else:
            self.node("GNU AFFERO GENERAL PUBLIC LICENSE" if name == "FileXplorer" else "Copyright (c) The Legion of the Bouncy Castle Inc.")

    # agent-device

    def command(self, *args, stdin=None):
        if args[0] == "scroll" and self.grid and not self.bad("the grid does not scroll"):
            self.offset = min(self.offset + 50, 1940) if args[1] == "down" else max(self.offset - 50, 0)
        if args[0] == "open":
            for job in self.jobs:
                if job["status"] == "Paused" and self.bad("the paused copy starts by itself"):
                    job["status"] = "Running"
        if args[0] == "back" and self.top and self.top[0] == "licence":
            self.show("about")
            return ""
        return super().command(*args, stdin=stdin)

    def run_typed(self):
        if self.bad("the terminal does nothing"):
            return
        command = self.typed.replace("/data/phone-test/", f"{self.root}/check/ssh/phone-test/")
        command = command.replace("/data/user_de/0/dev.muntedcrocodile.filexplorer", f"{self.root}/data/de")
        command = re.sub(r"(?<![\w/])/sdcard", str(self.root / "sdcard"), command)
        if "tar -cf" in command and "/appdata.tar" in command:
            return self.copy_data(shlex.split(command)[2])        # what sh -c gets
        return self.shell_line(command)

    def shell_line(self, command):
        subprocess.run(["sh", "-c", command], env={**os.environ, "HOME": str(self.home), "TIME_STYLE": "long-iso", "LC_ALL": "C.UTF-8"},
                       cwd=self.root, capture_output=True, check=False)

    def copy_data(self, command):
        """The list, then the copy, and between or after them something may go wrong."""
        place, file = self.root / "sdcard/FileXplorerFixtures/test-work/auto/appdata", self.root / "data/app/databases/x.db"
        enter, _, rest = command.removeprefix("if ").partition("; then ")
        if self.bad("the terminal cannot enter the data"):
            self.shell_line(command.replace(enter, f"cd {self.root}/nowhere", 1))
            self.copied_elsewhere = any((place / f"appdata{end}").exists() for end in (".tar", "-list.txt"))
            return
        listing, _, rest = rest.partition("; L=$?; ")
        copying = rest.partition("; else ")[0]
        if self.bad("the terminal cannot list the data"):
            listing = listing.replace("ls -laR .", "ls -laR ./nowhere", 1)
        self.shell_line(f"{enter} && {listing}; echo $? > {place}/L")
        if self.bad("the data copy misses a file"):
            file.unlink()
        if self.bad("a file in the data copy is cut short"):
            file.write_bytes(b"da")
        self.shell_line(f"{enter}; L=$(cat {place}/L); {copying}")
        if self.bad("tar reports an error"):
            (place / "appdata-errors.txt").write_text("tar: ./files/key: Permission denied\n")
        if self.bad("the data copy is cut off"):
            (place / "appdata.tar").write_bytes((place / "appdata.tar").read_bytes()[:3000])

    def stop(self):
        if self.top and self.top[0] == "editor":
            path, text = self.top[1], self.text.get("editor")
            if path.name == "note.txt" and text != path.read_text().rstrip("\n"):
                self.drafts[path.name] = text
        super().stop()
        self.offset = 0
        self.stops += 1
        if self.stops == 4 and self.bad("the tabs are lost at the second start"):
            self.tabs = self.tabs[:1]

    def advance(self, job):
        if job["done"] == 200 and job["items"] == 300 and self.bad("the resumed copy misses a file"):
            job["plan"].pop(0)
            job["done"] += 1
            return None
        return super().advance(job)

    # adb

    def shell(self, command, stdin=None):
        if command.startswith("dumpsys package"):
            return 0, f"    versionName={self.version[0]}\n"
        return super().shell(command, stdin)
