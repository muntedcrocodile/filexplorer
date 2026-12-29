# SPDX-License-Identifier: AGPL-3.0-or-later
"""A stand-in for the phone, the app and the servers, for the proofs and the tests.

It copies, moves and deletes real files in a temporary folder, and answers in agent-device's format.
A fault makes it do one thing wrong, and the runner must notice. It says nothing about the real app.
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import uuid
from pathlib import Path

from fake_old import OldLook

LOCAL = "/storage/emulated/0"
SUGGESTION = "congratulations"       # a word that the keyboard offers
CHUNK = 400_000
# Questions that ignore an answer in the first half second, as the real ones do
GUARDED = {"trust", "delete", "forget", "saving", "saveas", "changed", "leaving", "leave", "restore", "closing", "revoke", "pasting"}
KEEP_TIMES = "Keep modification times where supported"
PLACES = {"Shared storage": LOCAL, "Downloads": f"{LOCAL}/Download", "Filesystem root": "/",
          "App home (shell home)": "/data/user/0/dev.muntedcrocodile.filexplorer/files/home"}
GROUPS = {"View": "Sizes, time, sorting, listing, presets", "Editor": "Edit limit, recovery drafts",
          "Copy and move": "Modification times, permissions, verifying copies", "Cache": "Copies for other apps, thumbnails, archives",
          "Remote": "Servers: SFTP, SMB, WebDAV", "About": "Version and licences", "Storage access": "All-files access granted · 0 document folders"}


def quick_tree(command):
    """The same answer as the command of checks.tree_command, without a new process. None for other commands."""
    found = re.match(r"cd '([^']*)' && find \.(?: -path '\./([^']*)' -prune -o)? -type f -exec sha256sum", command)
    if not found:
        return None
    folder, lines = Path(found[1]), []
    if not folder.is_dir():
        return "\nEND 1\n"
    for path in folder.rglob("*"):
        name = path.relative_to(folder)
        if found[2] and Path(found[2]) in (name, *name.parents):
            continue
        if path.is_symlink() or not (path.is_dir() or path.is_file()):
            lines.append(f"o ./{name}")
        else:
            lines.append(f"d ./{name}" if path.is_dir() else f"{hashlib.sha256(path.read_bytes()).hexdigest()}  ./{name}")
    return "\n".join([*lines, "", "END 0", ""])


class Clock:
    def __init__(self, app):
        self.now, self.app = 0.0, app
        app.clock = self

    def __call__(self):
        return self.now

    def pause(self, seconds):
        self.now += seconds
        for _ in range(min(int(seconds), 10)):
            self.app.tick()


class FakeApp(OldLook):
    def __init__(self, root, servers, fingerprints, fault=None):
        self.root, self.servers, self.fingerprints, self.fault = Path(root), servers, fingerprints, fault
        self.tabs, self.active, self.page, self.top = [LOCAL], 0, "Explore", None
        self.selected, self.jobs, self.connections, self.trusted = [], [], {}, set()
        self.running, self.log, self.typed, self.text, self.count = False, [], "", {}, 0
        self.used, self.tidied = set(), set()
        self.no_helper = set()       # the scripts that fail
        self.cannot_undo = {}         # a helper's command about an earlier run: what it says when it fails
        self.lower, self.lower_on = 0, None      # how far an old page is scrolled, and which
        self.old_access = True            # Android's page for all-files access is still open, from an app that is gone
        self.behind = {}                  # tab: the folder on the phone where it was last, for Back on the page of a deleted connection
        self.came, self.accepted = {}, False          # tab: the connection it uses; whether the editor may replace its file
        self.stages, self.cuts = 0, 0
        self.lines = set()            # all that was typed in the terminal
        self.asking, self.since = None, 0.0           # the question on the screen, and when it came there
        self.noted, self.source, self.busy = None, None, 0.0      # what Copy or Cut noted; where a job starts from; Paste is grey until then
        self.groups, self.old = {"View"}, False       # the open groups of Settings; whether this is version 0.2.x

    def bad(self, name):
        if self.fault == name:
            self.used.add(name)
            return True
        return False

    apk = "0"                 # stands for the SHA-256 of the installed APK

    # Files

    def real(self, address):
        if address.startswith(LOCAL):
            return self.root / "sdcard" / address[len(LOCAL):].lstrip("/")
        for server in self.servers.values():
            if address.startswith(server.display):
                path = address[len(server.display):]
                return self.root / "check" / server.key / path.removeprefix("/data").lstrip("/")
        raise ValueError(address)

    def server_of(self, address):
        return next((name for name, server in self.servers.items() if address.startswith(server.display)), None)

    @property
    def here(self):
        return self.source or self.tabs[self.active]

    def under(self, name):
        """The address of an item in the active tab's folder."""
        return f"{self.here.removesuffix('/')}/{name}" if not self.here.endswith("!/") else f"{self.here}{name}"

    # Jobs

    def start_job(self, verb, names, target=None):
        source = self.here
        what = f'"{names[0]}"' if len(names) == 1 else f"{len(names)} items"
        job = {"title": f"{verb} {what}" + (f" → {target}" if target else ""), "status": "Running", "verb": verb,
               "plan": [], "done": 0, "bytes": 0, "skipped": 0, "results": [], "question": None, "rest": None, "open": False,
               "folders": [], "total": 0, "part": None, "working": None}
        for name in names:
            top = self.real(self.under(name))
            if verb == "Delete":
                job["plan"].append((top, None, name))
                continue
            for path in [top, *(sorted(top.rglob("*")) if top.is_dir() else [])]:
                relative = path.relative_to(self.real(source))
                job["plan"].append((path, f"{target}/{relative}", str(relative)))
                job["total"] += 0 if path.is_dir() else path.stat().st_size
            if verb == "Move" and top.is_dir():
                job["folders"].append(top)
        job["items"] = len(job["plan"])
        job["times"] = (self.noted or {}).get("options", {}).get(KEEP_TIMES, True)
        if not job["times"] and self.bad("an option for one paste has no effect"):
            job["times"] = True
        # Files in an archive don't change by themselves. Their archive does, and the stand-in for archives sees to that.
        job["accepted"] = {str(path): self.identity(path) for path, goal, _ in job["plan"] if goal and path.is_file() and "!/" not in source}
        job["remote"] = self.server_of(source) is not None
        job["keeps"] = self.server_of(source) == "webdav" or source.startswith("content://")
        if target and self.server_of(target) == "rclone" and not self.bad("rclone writes"):
            job.update(status="Failed", plan=[], results=[("Failed", names[0], "This server cannot take files safely.")])
        self.jobs.insert(0, job)
        self.selected = []

    @staticmethod
    def identity(path):
        """How a job knows a file again."""
        now = path.stat()
        return now.st_size, now.st_mtime_ns, now.st_ino

    def hidden_from_app(self, path):
        return False

    def other_now(self, job, path):
        """Whether the file is not the one that the job accepted, so that it must stay."""
        if self.hidden_from_app(path):
            if self.bad("a job deletes files that Android hides now"):
                path.unlink()
            return True
        return self.identity(path) != job["accepted"].get(str(path), self.identity(path)) and not self.bad("a job takes a document that was replaced")

    def tick(self):
        for job in self.jobs if self.running else ():
            if job["status"] == "Running" or (job["status"] == "Paused" and self.fault == "a paused job goes on" and self.bad(self.fault)):
                self.advance(job)

    def advance(self, job):
        if not job["plan"]:
            return self.end(job)
        source, target, name = job["plan"][0]
        job["working"] = name
        if job["verb"] == "Delete":
            shutil.rmtree(source) if source.is_dir() else source.unlink()
            neighbours = [path for path in sorted(source.parent.rglob("*")) if path.is_file()]
            if neighbours and self.bad("delete takes a neighbour"):
                neighbours[0].unlink()
            return self.next(job, name)
        goal = self.real(target)
        if source.is_dir():
            if goal.is_dir() and not job["rest"] and not job.get("answer"):
                job.update(question=(goal.name, target, True), status="Waiting for your choice")
                return None
            if not (source.name == "none" and self.bad("an empty folder is lost")):
                goal.mkdir(exist_ok=True)
            job["answer"] = None
            kept = job["verb"] == "Move" and self.keeps_folders(job) and not self.bad("a move out of a document folder leaves a folder silently")
            return self.next(job, name, "Source folder kept" if kept else None)
        if job.get("accepted") and self.other_now(job, source):
            if job.get("cut"):
                goal.with_name(job.pop("cut")).unlink(missing_ok=True)
            silent = "a job is silent about files that Android hides now" if self.hidden_from_app(source) else "a job is silent about a replaced document"
            if self.bad(silent):
                return self.next(job, None)
            job["results"].append(("Failed", name, "Source changed before copying. Source kept."))
            job["failed"] = job.get("failed", 0) + 1
            return self.next(job, None)
        if job.get("cut") and self.cut_off(job, name, goal):
            return None
        if self.cuts == 1 and not job.get("recovered") and job["verb"] == "Move" and "big" in name and self.bad("the second move does not arrive"):
            job["results"].append(("Failed", name, "No space left. Source kept."))
            job["failed"] = 1
            return self.next(job, None)
        replaced, answer = False, None
        half = "big" in name and "half a" in str(self.fault)
        if goal.exists() and not (half and job["part"]):
            answer = job.get("answer") or job["rest"]
            if self.bad("replaces without asking"):
                answer = "Replace"
            if not answer:
                job.update(question=(goal.name, target, False), status="Waiting for your choice")
                return None
            job["answer"] = None
            if answer == "Skip" and not self.bad("Skip replaces"):
                job["skipped"] += 1
                job["results"].append(("Skipped", name, None))
                return self.next(job, None)
            if answer == "Keep both" and not self.bad("Keep both replaces"):
                number = 1
                while (free := goal.with_name(f"{goal.stem} ({number}){goal.suffix}")).exists():
                    number += 1
                goal = free
            else:
                replaced = True
        size = source.stat().st_size
        job["part"] = (job["part"] or 0) + CHUNK
        stage = goal.with_name(job.get("stage") or self.new_stage(job))
        if job["part"] < size:
            if answer:
                job["answer"] = answer
            data = source.read_bytes()[:job["part"]]
            (goal if half and self.bad("half a file under its name") else stage).write_bytes(data)
            job["bytes"] += CHUNK
            if size > 2_000_000 and "big" in name and job["verb"] == "Move" and self.bad("both ends lack the file"):
                source.unlink()
                job["plan"] = []
            return None
        self.count += 1
        if self.count == 5 and self.bad("another file on the server changes"):
            self.real(self.servers["smb"].address + "/hello-phone.txt").write_bytes(b"changed")
        if self.count == 5 and self.bad("another file on the phone changes"):
            (self.root / "sdcard/FileXplorerFixtures/other.txt").write_bytes(b"changed")
        data = source.read_bytes()
        if self.count == 5 and self.bad("one byte is wrong"):
            data = bytes([data[0] ^ 1]) + data[1:] if data else b"x"
        if not (self.count == 5 and self.bad("a file is missing")):
            goal.write_bytes(data)
            if job.get("times", True):
                os.utime(goal, ns=(source.stat().st_atime_ns, source.stat().st_mtime_ns))
        if job["title"].endswith("paste%2Fdocument") and data and self.bad("a copy into a document folder is cut short"):
            goal.write_bytes(data[:-1])
        if self.count == 5 and self.bad("an extra file"):
            goal.with_name("extra.txt").write_bytes(b"extra")
        stage.unlink(missing_ok=True)
        job["stage"] = None
        if self.count == 5 and self.bad("a temporary file stays"):
            stage.write_bytes(b"x")
        note = None
        if job["verb"] == "Move":
            if replaced and job["remote"] and not self.bad("the source goes after Replace"):
                if not self.bad("the job is silent about a kept source"):
                    note = "Replaced. Source kept, because it may be the same file under another address"
            elif self.fault == "a moved file stays" and self.bad(self.fault):
                pass
            elif "from-document" in job["title"] and name == "single.txt" and self.bad("a move out of a document folder leaves a file"):
                pass
            else:
                source.unlink()
                if self.count > 20 and self.bad("a moved file is lost"):
                    goal.unlink()
        job["bytes"] += size - (job["part"] - CHUNK)
        return self.next(job, name, note)

    def new_stage(self, job):
        self.stages += 1
        job["stage"] = f".fx-stage-{uuid.UUID(int=self.stages)}"
        return job["stage"]

    def cut_off(self, job, name, goal):
        """The app was stopped while it wrote this file. It never writes over a part that it cannot know to be its own,
        so mostly the job ends there. Every second time the stand-in finds that nothing was in the way, and goes on."""
        stage = goal.with_name(job.pop("cut"))
        if job["verb"] == "Extract":            # knows its own parts
            stage.unlink(missing_ok=True)
            return False
        self.cuts += 1
        move = job["verb"] == "Move"
        if self.cuts % 2 == 0:
            if not self.bad("a part stays after the job went on"):
                stage.unlink(missing_ok=True)
            return False
        if self.bad("a job says Completed without the file"):
            stage.unlink()
            self.next(job, name)
            return True
        if move and self.bad("the source goes although the move stopped"):
            job["plan"][0][0].unlink()
        named = {"the job names another part": ".fx-stage-" + "0" * 36}
        found = next((other for fault, other in named.items() if self.bad(fault)), stage.name)
        words = "Interrupted write." + ("" if self.bad("a left-over part has no name") else f" Check {found}.")
        words += "" if self.bad("the job does not say that the source stayed") else " Source kept."
        job["failed"] = 1
        job["results"].append(("Failed", name, words))
        self.next(job, None)
        return True

    def next(self, job, name, note=None):
        job["plan"].pop(0)
        job["part"] = None
        job["done"] += 1
        if name:
            job["results"].append(("Done", name, note))
        if not job["plan"]:
            self.end(job)

    def keeps_folders(self, job):
        """The app never deletes the source folders of a move from WebDAV or a document folder."""
        return job.get("keeps", False) and not ("from-document" in job["title"] and self.bad("a move out of a document folder deletes the folders"))

    def end(self, job):
        if job["status"] == "Failed":
            return
        if not self.fault == "a moved file stays" and not self.keeps_folders(job):
            for folder in job["folders"]:
                if folder.exists() and not any(path.is_file() for path in folder.rglob("*")):
                    shutil.rmtree(folder)
        job["status"] = "Completed with problems" if job.get("failed") else "Completed"
        if self.bad("the job has a problem"):
            job.update(status="Completed with problems", failed=1)

    @staticmethod
    def line(job):
        parts = [job["status"], f"{job['done']}/{job['items']} item{'s' * (job['items'] != 1)}"]
        if job["total"]:
            parts.append(f"{job['bytes'] / 1e6:.1f} MB of {job['total'] / 1e6:.1f} MB")
        parts += ["1 failed"] if job.get("failed") else []
        parts += [f"{job['skipped']} skipped"] if job["skipped"] else []
        parts += ["resumed after restart"] if job.get("recovered") else []
        return " · ".join(parts)

    # The screen

    def draw(self):
        self.nodes, self.y = [], 100
        {"DocumentsUI": self.draw_picker, "Access": self.draw_access}.get(self.page, self.draw_app)()
        if self.old:
            self.cut_old()
        return self.nodes

    def node(self, label, act=None, x=200, y=None, kind="text", width=900, hidden=False, **more):
        if y is None:
            self.y += 110
            y = self.y
        self.nodes.append({"index": len(self.nodes), "parentIndex": more.pop("parent", -1), "label": label, "kind": kind, "enabled": True,
                           "ref": f"e{len(self.nodes)}", "rect": {"x": x, "y": y, "width": width, "height": 90},
                           "bundleId": "dev.muntedcrocodile.filexplorer", "act": act, "hidden": hidden, **more})
        return len(self.nodes) - 1

    def field(self, key, label=None, password=False):
        # As on the phone: the label is a text of its own, inside the field.
        inside = self.node(self.text.get(key, ""), kind="text-field", editable=True, password=password, key=key)
        self.nodes.append({**self.nodes[inside], "index": inside + 1, "parentIndex": inside, "label": label or key, "kind": "text",
                           "editable": False, "password": False, "ref": f"e{inside + 1}"})

    def choice(self, label, on, act, kind="radiobutton"):
        """A radio button has its words itself. A switch is a group without words, and a text beside it."""
        if kind == "radiobutton":
            return self.node(label, act, kind=kind, checked=on)
        row = self.node("", act, kind="group", checked=on)
        return self.nodes.append({**self.nodes[row], "index": row + 1, "parentIndex": row, "label": label, "kind": "text", "checked": None})

    def draw_app(self):
        self.nodes.append({"index": 0, "parentIndex": -1, "label": "12:34", "kind": "text", "ref": "e0", "bundleId": "com.android.systemui",
                           "rect": {"x": 0, "y": 0, "width": 100, "height": 80}, "act": None, "hidden": False})
        if self.top:
            return getattr(self, f"draw_{self.top[0]}")(*self.top[1:])
        waiting = next((job for job in self.jobs if job["question"] and not job.get("later")), None)
        if waiting:
            return self.draw_question(waiting)
        self.draw_removed() if self.page == "Explore" and self.removed() else getattr(self, f"draw_{self.page.lower()}")()
        active = sum(job["status"] in ("Running", "Paused", "Waiting for your choice") for job in self.jobs)
        names = [f"Tabs ({len(self.tabs)})", "Explore", "Terminal", f"Jobs {active}" if active else "Jobs", "View" if self.old else "Settings"]
        for i, name in enumerate(names):
            no_shell = name == "Terminal" and self.server_of(self.here) in ("smb", "webdav")
            button = self.node(name + ", unavailable: only SFTP servers have one" * no_shell, lambda name=name: self.go(name), x=i * 280, y=2800, width=270, kind="group")
            self.node(name, x=i * 280, y=2800, width=270, parent=button)

    def removed(self):
        """Whether the connection of the active tab was deleted."""
        return self.server_of(self.here) is not None and self.came.get(self.active, "") not in ("", *self.connections)

    def draw_removed(self):
        self.node(self.here)
        self.node("Remote location unavailable")
        self.node("The saved connection was removed.")
        self.node("Connection settings…", lambda: self.show("connections"))
        if self.active in self.behind:
            self.node("Back", lambda: self.move_to(self.behind.pop(self.active)))
        for i, name in enumerate(("Copy", "Cut", "Paste", "Delete", "More", "Info") if not self.old else ()):      # the bar is there, and nothing in it can be used
            self.node(name, x=i * 180, y=2650, width=170, kind="button")
            self.nodes[-1]["enabled"] = False

    def status(self, number, more=""):
        """The line above the list."""
        allocated = " · 1.0 MB allocated" if self.here.startswith(LOCAL) else ""
        self.node(f"{number} shown{allocated} · listed 12:34:56{more}", x=0, y=255, width=1400)

    def not_listed(self):
        self.node("Could not list this folder", x=0, y=255, width=1400)

    def go(self, name):
        if name.startswith("Tabs"):
            self.top = ("drawer",)
        else:
            self.page = name.split()[0]           # "Jobs 1"

    def show(self, *top):
        self.top = top or None

    def visible(self, name):
        return name if self.bad("a hidden character is shown raw") else name.replace("\u202e", "\\u202e")

    def draw_explore(self):
        here = self.here
        self.node("Refresh", lambda: None, x=700, y=100, width=90)
        self.node("New file or folder", lambda: self.open_new(), x=1000, y=100, width=90)
        self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
        self.node(f"Location {here}", x=0, y=200, width=1400)
        climb, x = here, 1300
        while True:
            name = climb.rpartition("/")[2]
            self.node(name, lambda climb=climb: self.move_to(climb), x=x, y=210, width=60)
            if climb == LOCAL or not name or climb.count("/") <= (1 if climb.startswith("/") else 3):
                break
            climb, x = climb.rpartition("/")[0], x - 70
        self.node(f"Parent folder {here.rpartition('/')[0]}", x=0, y=310, width=1400)
        self.y = 320
        shown = self.order(self.real(here).iterdir())
        self.status(len(shown))
        for path in shown:
            folder = path.is_dir() and not path.is_symlink()
            label = self.visible(path.name) + ("/" if folder else "")
            row = self.node("", lambda path=path, folder=folder: self.open(path, folder), kind="group", x=0, width=1400)
            self.node(label, None, y=self.y, parent=row)
            self.node("", lambda path=path: self.toggle(path.name), x=0, y=self.y, width=112, hidden=True)
            self.node(f"Details and actions for {self.visible(path.name)}", lambda path=path: self.show("details", path.name), x=1300, y=self.y, width=90)
        self.draw_selected()

    def draw_selected(self):
        """The bar below the files, and above it the line about the items that wait."""
        if self.old:
            return self.draw_old_selected()
        number, noted = len(self.selected), self.noted
        reason = self.grey() if noted else None
        paste = "Paste" + (f", {len(noted['names'])} waiting" if noted and noted["pastes"] else "") + (", unavailable" if reason else "")
        for i, (label, act, on) in enumerate((
                (f"Selection {number}", lambda: self.show("chosen"), number), ("Copy", lambda: self.note("Copy"), number), ("Cut", lambda: self.note("Cut"), number),
                (paste, None if reason else self.paste, noted), ("Delete", lambda: self.show("delete"), number),
                ("More", lambda: self.show("selection"), True), ("Info", lambda: self.show("details", self.selected[0]), number == 1))):
            self.node(label, act, x=200 * i, y=2650, width=190)
            self.nodes[-1]["enabled"] = bool(on)
        if noted and not noted["pastes"]:
            self.node(self.waiting_line(), lambda: self.show("waiting"), x=0, y=2540, width=1200)
            if reason:
                self.node(reason, x=0, y=2590, width=1200)
            self.node("Cancel cut" if noted["cut"] else "Cancel copy", lambda: setattr(self, "noted", None), x=1250, y=2540, width=100)
        return None

    # Copy, Cut and Paste

    def waiting_line(self):
        names = self.noted["names"]
        what = self.visible(names[0]) if len(names) == 1 else f"{len(names)} items"
        return f"{'Cut' if self.noted['cut'] else 'Copied'} {what} from {self.noted['source'].removesuffix('!/').rpartition('/')[2]}"

    def grey(self):
        """Why the noted items cannot be pasted in the folder on the screen, or None."""
        if "!/" in self.here:
            return "The inside of an archive can't be changed."
        if self.noted["cut"] and self.noted["source"] == self.here:
            return "The cut items are already in this folder."
        return None

    def look_of(self, name, cut):
        """How Paste knows an item again. A copied folder may get other contents, a cut one may not."""
        path = self.real(self.under(name))
        if not path.exists():
            return None
        if not path.is_dir():
            return self.identity(path)[:2 if self.bad("Paste takes another file of the same size and time") else 3]
        return [(str(each), each.stat().st_mtime_ns) for each in sorted(path.rglob("*")) if each.is_file()] if cut else "folder"

    def note(self, verb):
        cut, before = verb == "Cut", self.noted
        self.noted = {"cut": cut, "names": list(self.selected), "source": self.here, "pastes": 0,
                      "looks": {name: self.look_of(name, cut) for name in self.selected}}
        if before and before.get("options"):
            self.kept_options = before["options"]
        if getattr(self, "kept_options", None) and self.bad("an option for one paste stays"):
            self.noted["options"] = self.kept_options
        self.selected = []

    def paste(self):
        if self.clock() < self.busy:
            return
        self.busy, target, noted = self.clock() + 0.5, self.here, self.noted
        if self.server_of(target) == "rclone" and not self.bad("rclone writes"):
            self.show("message", "Nothing was pasted", "This server cannot take files safely.")
            return
        self.source = noted["source"]
        looks = {name: self.look_of(name, noted["cut"]) for name in noted["names"]}
        self.source = None
        gone = [name for name, look in looks.items() if look is None]
        changed = [name for name, look in looks.items() if look and look != noted["looks"][name]]
        if gone and not changed and len(gone) == len(noted["names"]) and self.bad("Paste says nothing when no file is left"):
            self.noted = None
            return
        if changed and (self.bad("Paste is silent about changed files") or noted["cut"] and self.bad("Paste is silent about changed files after Cut")):
            changed = []
        if gone and self.bad("Paste is silent about a deleted file"):
            noted["names"] = [name for name in noted["names"] if name not in gone]
            gone = []
        if gone or changed:
            self.show("pasting", target, gone, changed)
        else:
            self.paste_now(target, [name for name in noted["names"] if looks[name] is not None])

    def paste_now(self, target, names):
        noted = self.noted
        self.source = noted["source"]
        try:
            self.start_job("Move" if noted["cut"] else "Copy", names, target)
        finally:
            self.source = None
        noted["pastes"] += 1
        self.show()
        if noted["cut"]:
            self.noted = None

    def draw_message(self, title, text):
        self.node(title)
        self.node(text)
        self.node("OK", self.show)

    def draw_pasting(self, target, gone, changed):
        noted = self.noted
        word, left = "Cut" if noted["cut"] else "Copy", [name for name in noted["names"] if name not in gone]
        if not left:
            self.node("The items no longer exist")
            self.node("Nothing was pasted, and nothing is waiting any more.")
            self.node("Close", lambda: (setattr(self, "noted", None), self.show()))
            return
        self.node(f"Some items are different since {word}")
        self.node(f"Paste into {target}")
        for name in noted["names"]:
            self.node(self.visible(name))
            if name in gone or name in changed:
                self.node("No longer exists. It is left out." if name in gone else f"Changed since {word}. The present version is pasted.")
        self.node("Cancel", lambda: self.not_now(target, left), x=200, width=300)
        self.node(f"Paste {len(left)} item{'s' * (len(left) != 1)}", lambda: self.paste_now(target, left), x=800, y=self.y, width=300)

    def not_now(self, target, left):
        if self.bad("Cancel at the question pastes"):
            return self.paste_now(target, left)
        if self.bad("Cancel at the question forgets the files"):
            self.noted = None
        return self.show()

    def draw_waiting(self):
        noted = self.noted
        cut, number = noted["cut"], len(noted["names"])
        self.node(f"{'Cut' if cut else 'Copied'}: {number} item{'s' * (number != 1)} waiting")
        self.node(("Nothing has moved yet. " if cut else "") + "Open the folder where these should go and tap Paste.")
        if reason := self.grey():
            self.node(f"In the folder on screen: {reason}")
        for label in (KEEP_TIMES, "Keep permissions where possible",
                      "Verify by SHA-256: a move always verifies what it copies" if cut else "Verify copies by SHA-256 read-back"):
            on = noted.setdefault("options", {}).get(label, True)
            self.choice(label, on, lambda label=label, on=on: noted["options"].update({label: not on}), "checkbox")
        self.node("For these items only. Settings has the defaults.")
        for name in noted["names"]:
            self.node(self.visible(name))
        self.node("Cancel cut" if cut else "Cancel copy", lambda: (setattr(self, "noted", None), self.show()), x=200, width=300)
        self.node("Close", self.show, x=800, y=self.y, width=300)

    def draw_chosen(self):
        self.node(f"Selection {len(self.selected)}")
        for name in self.selected:
            self.node(self.visible(name))
        self.node("Deselect all", lambda: (self.selected.clear(), self.show()), x=200, width=300)
        self.node("Close", self.show, x=800, y=self.y, width=300)

    def order(self, paths):
        return sorted(paths, key=lambda path: (not path.is_dir() or path.is_symlink(), path.name))

    def move_to(self, address):
        if self.server_of(self.here) is None:
            self.behind[self.active] = self.here
        self.tabs[self.active], self.selected = address, []
        if self.server_of(address) is None:
            self.came.pop(self.active, None)

    def toggle(self, name):
        self.selected.remove(name) if name in self.selected else self.selected.append(name)

    def open(self, path, folder):
        if self.selected:
            self.toggle(path.name)
        elif folder:
            self.move_to(self.under(path.name))
        else:
            self.text["editor"] = "something else" if self.bad("another text is shown") else path.read_text(errors="replace").rstrip("\n")
            self.accepted = False
            self.show("editor", path)

    def draw_menu(self):
        self.node("Go to local path…", lambda: self.show("goto"))
        self.node("Select all", self.all_selected)

    def all_selected(self):
        self.selected = [path.name for path in self.real(self.here).iterdir()]
        self.show()

    def draw_goto(self):
        self.field("Absolute path")
        self.node("Go", lambda: (self.move_to(self.text["Absolute path"]), self.show()))

    def open_new(self):
        self.show("new")

    def draw_new(self):
        self.choice("Folder", True, lambda: None)
        self.choice("Empty file", False, lambda: None)
        self.field("Name")
        self.node("Create", lambda: (self.real(self.under(self.text["Name"])).mkdir(), self.show()))

    def draw_drawer(self):
        """Every tab is listed once: below the place or bookmark with exactly its address, or under Tabs."""
        if self.old:
            return self.draw_old_drawer()
        left = dict(enumerate(self.tabs))
        for heading, folders in (("Places", PLACES), ("Bookmarks", {name: address for address, name in self.marks()})):
            self.node(heading)
            for name, address in folders.items():
                inside = [number for number, at in left.items() if at == address]
                self.node(f"{name}, {address}" + (f", {len(inside)} tab{'s' * (len(inside) != 1)}" if inside else ""), lambda address=address: self.go_place(address))
                self.node(f"New tab in {name}", lambda address=address: self.open_at(address), x=1250, y=self.y, width=100)
                for number in inside:
                    left.pop(number)
                    self.draw_tab(number)
        self.node("Tabs")
        for number in left:
            self.draw_tab(number)
        self.node("+ New tab", self.new_tab)
        return None

    def marks(self):
        """(address, name) of every bookmark."""
        return []

    def tab_name(self, number):
        return self.tabs[number].rpartition("/")[2]

    def draw_tab(self, number):
        self.node(f"{number + 1}. {self.tab_name(number)}, {self.tabs[number]}", lambda: self.switch(number))
        self.node(f"Close tab {number + 1}, {self.tab_name(number)}", lambda: self.ask_close(number), x=1250, y=self.y, width=100)

    def ask_close(self, number):
        self.close_tab(number)

    def go_place(self, address):
        there = [number for number, at in enumerate(self.tabs) if at == address]
        if len(there) > 1:
            return
        if not there:
            self.tabs.append(address)
        self.switch(there[0] if there else len(self.tabs) - 1)

    def open_at(self, address):
        self.tabs.append(address)
        self.switch(len(self.tabs) - 1)

    def new_tab(self):
        self.tabs.append(self.here)
        self.active, name = len(self.tabs) - 1, self.came.get(self.active)
        self.came.pop(self.active, None)
        self.came |= {self.active: name} if name else {}
        self.show()

    def switch(self, number):
        self.active, self.page, self.selected = number, "Explore", []
        self.show()

    # The page Settings. Every group has a heading, and what is in it only shows while it is open

    def draw_settings(self):
        self.node("Settings")
        for group, about in GROUPS.items():
            self.node(group, lambda group=group: self.groups.symmetric_difference_update({group}))
            if group in self.groups:
                self.draw_group(group)
                if group == "Editor":
                    self.draw_group("Drafts")
            else:
                self.node(f"{about}, and more")          # a later version can have more in a group, and then says so here

    def draw_group(self, group):
        if group == "Storage access" and "access" in self.trusted:
            self.node("Manage all-files access", self.to_access)
        elif group == "Storage access":
            self.node("Grant all-files access", self.to_access)
        elif group == "Remote":
            self.node("Connections (SFTP, SMB, WebDAV)…", lambda: self.show("connections"))

    def to_access(self):
        self.page = "Access"

    def draw_access(self):
        on = "access" in self.trusted
        self.node("Allow access to manage all files", lambda: None if self.old_access else self.trusted.add("access"), kind="switch", checked=on)

    def draw_connections(self):
        self.node("Connections")
        self.node("Add", lambda: (self.text.clear(), self.text.update(kind="SFTP (SSH)", sign="Password"), self.show("form")))
        for name in sorted(self.connections):
            self.node(name, lambda name=name: self.connect(name), width=600)
            self.node(f"Edit {name}", x=1000, y=self.y, width=100)
            self.node(f"Delete {name}", lambda name=name: self.show("forget", name), x=1200, y=self.y, width=100)

    def draw_forget(self, name):
        self.node(f'Delete "{name}"?')
        self.node("Cancel", lambda: self.show("connections"))
        self.node("Delete", lambda: (self.connections.pop(name), self.trusted.discard(name), self.show("connections")))

    def draw_form(self):
        self.node("Close", lambda: self.show("connections"), x=0, width=100)
        self.node("New connection", y=self.y, width=400)
        self.node("Save", self.save_connection)
        kind = self.text["kind"]
        for each in ("SFTP (SSH)", "SMB (Windows file share)", "WebDAV (HTTPS)"):
            self.choice(each, kind == each, lambda each=each: self.text.update(kind=each))
        for label in ("Name", "Server address", "Port", "User name"):
            self.field(label)
        if kind.startswith("SMB"):
            self.field("Share name")
            self.field("Domain or workgroup (optional)")
        if kind.startswith("SFTP"):
            self.choice("Password", self.text["sign"] == "Password", lambda: self.text.update(sign="Password"))
            self.choice("Private key", self.text["sign"] == "Private key", lambda: self.text.update(sign="Private key"))
        self.field("Start folder (optional)")
        if kind.startswith("WebDAV"):
            self.node("Load certificate from a file", lambda: self.pick("ca"))
        if self.text["sign"] == "Private key":
            self.field("pasted key", "Private key")
            self.node("Load key from a file", lambda: self.pick("key"))
            self.field("Key passphrase (if any)", password=True)
        else:
            self.field("secret", "Password", password=True)
        self.choice("Remember password and key on this device (encrypted)", True, lambda: None, "checkbox")

    def pick(self, what):
        self.picking, self.page_before, self.page = (what, None), self.page, "DocumentsUI"

    def draw_picker(self):
        what, folder = self.picking
        if folder is None:
            self.node("Show roots", lambda: setattr(self, "picking", (what, "roots")))
        elif folder == "roots":
            self.node("Test Phone", lambda: setattr(self, "picking", (what, self.root / "sdcard")))
        else:
            for path in sorted(folder.iterdir()):
                self.node(path.name, lambda path=path: self.picked(what, path))

    def picked(self, what, path):
        if path.is_dir():
            self.picking = (what, path)
        else:
            self.text[what], self.page = path.read_text(), self.page_before

    def save_connection(self):
        port = int(self.text["Port"])
        name = next(key for key, server in self.servers.items() if server.port == port)
        good = self.text.get("secret") == "pw-secret" or bool(self.text.get("key"))
        if name == "webdav":
            good = good and bool(self.text.get("ca"))
        self.connections[self.text["Name"]] = (name, good)
        self.show("connections")

    def connect(self, name):
        server, good = self.connections[name]
        if not good:
            self.show("problem")
        elif self.servers[server].kind.startswith("SFTP") and name not in self.trusted:
            self.show("trust", name)
        else:
            self.arrive(name)

    def draw_problem(self):
        self.node("The server refused the sign-in.")
        self.node("Dismiss", lambda: self.show("connections"))

    def arrive(self, name):
        self.trusted.add(name)
        self.move_to(self.servers[self.connections[name][0]].address)
        self.came[self.active] = name
        self.page = "Explore"
        self.show()

    def draw_trust(self, name):
        shown = "SHA256:wrong" if self.bad("another server key") else next(iter(self.fingerprints))
        self.node(f"New server: {name}")
        self.node(shown)
        self.node("Trust and connect", lambda: self.arrive(name))
        self.node("Don't connect", self.show)

    def draw_delete(self):
        what = f'"{self.visible(self.selected[0])}"' if len(self.selected) == 1 else f"{len(self.selected)} items"
        self.node(f"Permanently delete {what}?")
        self.node("Checked 3 item(s)")
        self.node("Cancel", self.show)
        self.node("Delete permanently", lambda: (self.show(), self.start_job("Delete", list(self.selected))))

    def draw_question(self, job):
        name, target, folder = job["question"]

        def answer(choice):
            job.update(question=None, status="Running", answer=choice)
            if self.text.pop("all", None):
                job["rest"] = choice
        self.node(f'"{name}" already exists')
        self.node(target)
        self.choice("Do this for all conflicts in this job", bool(self.text.get("all")), lambda: self.text.update(all=True), "checkbox")
        for choice in ("Skip", "Keep both", "Merge" if folder else "Replace"):
            self.node(choice, lambda choice=choice: answer(choice))

    def cancel(self, job):
        job.update(status="Cancelled", plan=[], question=None)

    def draw_jobs(self):
        self.node("Jobs")
        self.node("Clear finished", lambda: setattr(self, "jobs", [job for job in self.jobs if job["status"] in ("Running", "Paused")]),
                  x=1000, y=self.y, width=300)
        self.nodes[-1]["enabled"] = any(job["status"] not in ("Running", "Paused") for job in self.jobs)
        for job in self.jobs:
            self.node(job["title"])
            self.node(self.line(job))
            if job["status"] in ("Running", "Paused") and job["working"]:
                early = job["status"] == "Paused" and "big.bin" in job["working"] and self.bad("the pause comes before the big file")
                self.node("tree/a.txt" if early else job["working"])
            if job["status"] == "Running":
                self.node("Pause", lambda job=job: job.update(status="Paused"))
            elif job["status"] == "Paused":
                self.node("Resume", lambda job=job: job.update(status="Running"))
            if job["status"] in ("Running", "Paused", "Waiting for your choice"):
                self.node("Cancel", lambda job=job: self.cancel(job), x=600, width=300)
            if job["open"]:
                for outcome, name, note in job["results"]:
                    self.node(f"{outcome}  {name}" + (f"\n    {note}" if note else ""))
            elif job["results"] or job["status"] not in ("Running", "Paused"):
                self.node(f"Tap for {len(job['results'])} item result{'s' * (len(job['results']) != 1)}", lambda job=job: job.update(open=True))

    def draw_terminal(self):
        self.node("Terminal view")

    def draw_details(self, name):
        self.node(self.visible(name))
        self.node("Rename…")

    def draw_selection(self):
        self.node("Select all", self.all_selected)
        self.node("Rename…", lambda: (self.text.update({"New name": self.selected[0]}), self.show("rename", None)))
        self.node("Permissions (chmod)…", lambda: self.show("chmod", None))

    def draw_rename(self, message):
        self.node("Rename")
        self.field("New name")
        if message:
            self.node(message)
            self.keyboard()
        self.node("Cancel", self.show, x=200, width=300)
        self.node("Rename", self.rename, x=800, y=self.y, width=300)

    def rename(self):
        old, new = (self.real(self.under(name)) for name in (self.selected[0], self.text["New name"]))
        refuse = new.exists() or self.server_of(self.here) == "rclone"
        if refuse and not self.bad("a rename replaces a file"):
            return self.show("rename", f'"{new.name}" already exists or the server cannot say so. Nothing was renamed.')
        old.rename(new)
        self.selected = []
        return self.show()

    def draw_chmod(self, message):
        self.node('Permissions: "x"')
        self.field("Octal")
        if message:
            self.node(message)
            self.keyboard()
        self.node("Cancel", self.show)
        self.node("Apply", self.chmod)

    def keyboard(self):
        """The phone's keyboard comes back over the bottom of a question. Its words are not the app's."""
        for x, (kind, label) in enumerate((("button", "Float keyboard"), ("text", "No suggestion"), ("text", SUGGESTION), ("button", "Voice input"))):
            self.node(label, x=x * 300, y=2900, width=290, kind=kind)
        self.node("q", x=0, y=3000, width=90, kind="key")

    def chmod(self):
        if self.bad("chmod follows a link"):
            self.real(self.under(self.selected[0])).chmod(int(self.text["Octal"], 8))
            return self.show()
        return self.show("chmod", f'"{self.selected[0]}" is a link. The change would go to the file it points to, so nothing was changed.')

    def draw_editor(self, path, message=None):
        self.node("Close", self.show, x=0, width=100)
        self.node("Undo", x=300, y=self.y, width=100)
        self.node("Save", lambda: self.save(path), x=900, y=self.y, width=100)
        self.node(self.text["editor"], kind="text-field", editable=True, key="editor")
        if message:
            self.node(message)

    def save(self, path):
        """The first save of an opened file asks."""
        return self.write_text(path) if self.accepted else self.show("saving", path)

    def draw_saving(self, path):
        def agreed():
            self.accepted = True
            if self.server_of(self.here) == "rclone" and self.bad("after the question whether to save nothing happens"):
                return self.show("editor", path)
            if self.server_of(self.here) == "rclone" and self.bad("the question whether to save stays"):
                return None
            return self.write_text(path)
        self.node(f"Save {path.name}?")
        self.node("The original will move to a backup before the new file takes its place. A concurrent change may escape the final check. "
                  "An interruption can leave both files for recovery.")
        self.node("Cancel", lambda: self.show("editor", path), x=200, width=300)
        self.node("Save", agreed, x=800, y=self.y, width=300)

    def write_text(self, path):
        if self.server_of(self.here) == "rclone" and not self.bad("the editor writes on rclone"):
            return self.show("saveas", path)
        if not self.bad("the editor does not save"):
            path.write_text(self.text["editor"])
        return self.show("editor", path)

    def draw_saveas(self, path):
        self.node("Save as…")
        self.field("New file name")
        self.node(f"Safe replacement is unavailable. The original stays unchanged. Save a new file in {self.here}.")
        self.keyboard()
        self.node("Cancel", lambda: self.show("editor", path), x=200, width=300)
        self.node("Save", lambda: None, x=800, y=self.y, width=300)

    # agent-device

    def command(self, *args, stdin=None):
        name = args[0]
        if name == "snapshot":
            self.tick()
            self.notice()
            nodes = [{key: value for key, value in node.items() if key not in ("act", "hidden", "key")} for node in self.draw() if not node["hidden"]]
            return json.dumps({"success": True, "data": {"nodes": nodes}}, default=str)
        if name == "press":
            if self.question() is None or self.question() == self.asking and self.clock.now - self.since >= 0.5:
                self.press(int(args[1]), int(args[2]))
        elif name == "scroll" and self.old:
            self.lower = max(0, self.lower + (1 if args[1] == "down" else -1))
        elif name == "fill":
            node = next(node for node in self.draw() if node["ref"] == args[1][1:])
            self.text[node["key"]] = stdin if "--text-stdin" in args else args[2]
        elif name == "screenshot":
            Path(args[1]).write_bytes(b"picture")
        elif name == "open":
            if "--relaunch" in args:
                self.stop()
            self.reopen()
        elif name == "back":
            if self.page == "Access":
                self.page = "Settings" if not self.old else "Explore"
            elif self.top:
                self.show()
            elif self.page == "Explore":
                self.selected = []
            else:
                self.page = "Explore"
        elif name == "type":
            self.typed = args[1].replace("%s", " ")      # as Android's "input text"
            self.lines.add(args[1])
        elif name == "keyboard":
            self.run_typed()
        return ""

    def question(self):
        """What the app asks at the moment, if it is one of the questions that ignore a tap at first."""
        if self.top:
            return self.top if self.top[0] in GUARDED else None
        waiting = next((job for job in self.jobs if job["question"] and not job.get("later")), None)
        return waiting and (waiting["title"], waiting["question"])

    def notice(self):
        if self.question() != self.asking:
            self.asking, self.since = self.question(), self.clock.now

    def reopen(self):
        """After a stop the tab on the screen connects again, and asks about a server that nobody trusted yet."""
        name = self.came.get(self.active)
        started, self.running = not self.running, True
        if started and name in self.connections and self.servers[self.connections[name][0]].kind.startswith("SFTP") \
                and (name not in self.trusted or self.bad("the app asks about a known server again")):
            self.show("trust", name)

    def press(self, x, y):
        for node in reversed(self.draw()):
            box = node["rect"]
            if node["act"] and node["enabled"] and box["x"] <= x < box["x"] + box["width"] and box["y"] <= y < box["y"] + box["height"]:
                node["act"]()
                return

    def run_typed(self):
        if not self.bad("the terminal does nothing"):
            command = self.typed.replace("/data/phone-test/", f"{self.root}/check/ssh/phone-test/")
            subprocess.run(["sh", "-c", command], check=False)

    def stop(self):
        self.running, self.top, self.page, self.selected = False, None, "Explore", []
        self.noted, self.groups = self.noted if self.noted and self.bad("the cut files outlive the app") else None, {"View"}
        for job in self.jobs:
            if job["status"] not in ("Running", "Paused"):
                continue
            if job["part"] and job["verb"] in ("Copy", "Move", "Extract"):
                job.update(cut=job["stage"], stage=None, bytes=max(0, job["bytes"] - job["part"]), part=None)
            job["recovered"] = job["status"] == "Running"
            if job["status"] == "Running" and self.bad("a job that was running waits after a restart"):
                job["status"] = "Paused"
            elif job["status"] == "Paused" and self.fault == "a paused job goes on after a restart" and self.bad(self.fault):
                job["status"] = "Running"
        if self.bad("the tabs are lost"):
            self.tabs = [LOCAL] * len(self.tabs)

    # adb

    def shell(self, command, stdin=None):
        if command == "am force-stop com.android.settings":
            self.old_access = False
            return 0, ""
        if command.startswith("am force-stop"):
            self.stop()
            return 0, ""
        if command.startswith("am instrument"):
            return 0, self.instrument()
        for start, answer in (("wm density", "Physical density: 560"), ("getprop", "Test Phone"), ("pm list packages", "package:dev.muntedcrocodile.filexplorer"), ("dumpsys input_method", "mInputShown=false"),
                              ("ps -A", "PID NAME\n1 init"), ("input", ""), ("pidof", "")):
            if command.startswith(start):
                return 0, answer
        command = re.sub(r"(?<![\w/])/sdcard", str(self.root / "sdcard"), command)
        if self.fault and (tree := quick_tree(command)):
            return 0, tree
        done = subprocess.run(["sh", "-c", command], input=stdin or b"", capture_output=True, check=False)
        return done.returncode, (done.stdout + done.stderr).decode()

    def instrument(self):
        names = [("MinifiedCryptoTest", "cryptoProviderStarts"), ("MinifiedSmokeTest", "listOpenSearchAndStartShell"),
                 ("MinifiedSmokeTest", "fixedPatternsCompileOnAndroid")]
        if self.bad("a required test does not run"):
            names.pop(0)
        lines = []
        for number, (group, test) in enumerate(names):
            code = -2 if number == 1 and self.bad("a test fails") else 0
            for status in (1, code):
                lines += [f"INSTRUMENTATION_STATUS: class=x.{group}", f"INSTRUMENTATION_STATUS: numtests={len(names)}",
                          f"INSTRUMENTATION_STATUS: test={test}", f"INSTRUMENTATION_STATUS_CODE: {status}"]
        return "\n".join([*lines, "INSTRUMENTATION_CODE: -1", ""])
