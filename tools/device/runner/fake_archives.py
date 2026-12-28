# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app's archives. An opened archive is a real folder, so copying out of it is an ordinary copy."""
import hashlib
import re
import shutil
import tarfile
import urllib.parse
import zipfile

from fake_app import FakeApp

JOB_ASKS = "An unfinished job needs this password to continue."
WRONG = "That password is wrong. Try again."
TREE = "content://com.android.externalstorage.documents/tree/"
STORAGE = "primary%3A"
SEVEN = b"7z\xbc\xaf\x27\x1c"
COMMENT = b"password:"          # Python cannot write encrypted files, so the stand-in marks them


def lock(data_path, password):
    """Mark a ZIP as one with a password, in the way that a reader of its list sees it."""
    with zipfile.ZipFile(data_path, "a") as opened:
        for info in opened.infolist():
            info.flag_bits |= 0 if info.is_dir() else 1
        opened.comment = COMMENT + password.encode()


# The same mistake in the shared part of the stand-in, under the name that the archives' proofs use.
SAME = {"half a file under its name": "half an archive's file under its name", "Skip replaces": "Skip replaces while extracting"}


class ArchiveApp(FakeApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.passwords, self.staged, self.softs, self.received = {}, {}, {}, 1000
        self.grants, self.toast, self.stale, self.cleared = [], None, None, False

    def bad(self, name):
        return super().bad(name) or name in SAME and super().bad(SAME[name])

    # Files

    def real(self, address):
        if "!/" in address:
            container, inside = address.rsplit("!/", 1)
            return self.unpacked(container) / inside
        if address.startswith(TREE):
            path = urllib.parse.unquote(address.split(f"/document/{STORAGE}", 1)[1])
            return self.root / "sdcard" / path
        return super().real(address)

    def unpacked(self, container):
        """The contents as a folder. Made once, so a later change of the archive doesn't show."""
        folder = self.root / "opened" / hashlib.sha1(container.encode()).hexdigest()
        if folder.is_dir():
            return folder
        folder.mkdir(parents=True)
        source = self.real(container)
        if source.read_bytes()[:6] == SEVEN:
            (folder / "note.txt").write_bytes(b"hidden")
        elif zipfile.is_zipfile(source):
            with zipfile.ZipFile(source) as opened:
                for info in opened.infolist():
                    info.flag_bits &= ~1
                opened.extractall(folder)
        else:
            with tarfile.open(source) as opened:
                for member in opened:
                    if member.issym():
                        self.softs.setdefault(container, []).append(member.name)
                    else:
                        (folder / member.name).parent.mkdir(parents=True, exist_ok=True)
                        (folder / member.name).write_bytes(opened.extractfile(member).read())
        if self.fault == "a nested archive is not the right one" and "!/" in container and self.bad(self.fault):
            next(path for path in sorted(folder.rglob("*")) if path.is_file()).write_bytes(b"other")
        return folder

    def secret_of(self, container):
        source = self.real(container)
        if source.read_bytes()[:6] == SEVEN:
            return "fixture-pw"
        if zipfile.is_zipfile(source):
            with zipfile.ZipFile(source) as opened:
                if opened.comment.startswith(COMMENT):
                    return opened.comment[len(COMMENT):].decode()
        return None

    @staticmethod
    def container_of(address):
        return address.rsplit("!/", 1)[0] if "!/" in address else None

    def locked(self, container):
        given = self.noted["passwords"] if self.source and self.noted else self.passwords       # Copy notes the password of its tab
        return self.secret_of(container) is not None and (self.active, container) not in given and container not in given

    def note(self, verb):
        super().note(verb)
        self.noted["passwords"] = {container for tab, container in self.passwords if tab == self.active}

    def needs_copy(self, container):
        far = self.server_of(container) or "!/" in container
        return bool(far) and container not in self.staged

    def stage(self, container):
        self.staged[container] = True
        if self.server_of(container) and "!/" not in container:
            self.received += self.real(container).stat().st_size

    # Browsing

    def draw(self):
        if self.page == "Grant":
            self.nodes, self.y = [], 100
            self.node("Allow", self.granted)
            return self.nodes
        return super().draw()

    def draw_explore(self):
        here, container = self.here, self.container_of(self.here)
        if not (self.real(container).is_file() if container else self.real(here).is_dir()):
            self.node("Refresh", lambda: None, x=700, y=100, width=90)
            self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
            self.node(f"Location {here}", x=0, y=200, width=1400)
            self.not_listed()
            self.node("This folder no longer exists.")
            return
        blocked = container and here.endswith("!/") and (
            "Copy and open…" if self.needs_copy(container) else
            "Enter password" if self.locked(container) and self.real(container).read_bytes()[:6] == SEVEN
            and not self.bad("a 7z file opens without its password") else None)
        if blocked:
            self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
            self.node(f"Location {here}", x=0, y=200, width=1400)
            self.node("This archive is encrypted" if blocked == "Enter password" else
                      "This archive must be copied to the device before it can be browsed")
            self.node(blocked, lambda: self.show("password", container, None) if blocked == "Enter password" else self.show("staging", container))
            return
        if self.stale and self.stale[0] == here:
            hidden = self.stale[1]
            super().draw_explore()
            self.nodes = [node for node in self.nodes if hidden not in node["label"]]
            return
        super().draw_explore()
        if container and here.endswith("!/"):
            self.node("Top of the archive · tap to show it in its folder", lambda: self.move_to(container.rpartition("/")[0]), x=0, y=310, width=1400)

    def open(self, path, folder):
        address = self.under(path.name)
        if not self.selected and not folder:
            if re.search(r"\.(zip|tar|7z)$", path.name):
                return self.move_to(address + "!/")
            container = self.container_of(address)
            if container and self.locked(container):
                return self.show("password", container, path)
            if container:
                self.text["editor"] = "a file"
                return self.show("editor", path)
        return super().open(path, folder)

    def draw_staging(self, container):
        name = container.rpartition("/")[2]
        self.node(f"Copy {name} to open it?")
        self.node("Cancel", self.show)
        self.node("Copy and open", lambda: (self.stage(container), self.show()))

    def draw_password(self, container, then, wrong=False):
        self.node(f"Password for {container.rpartition('/')[2]}")
        if wrong:
            self.node(WRONG)
        self.field("archive password", "Password", password=True)

        def given():
            if self.text.get("archive password") != self.secret_of(container):
                return self.show("password", container, then, True)
            self.passwords[self.active, container] = True
            self.show()
            return then and self.open(then, False)
        self.node("Cancel", self.show)
        self.node("Open", given)

    def draw_app(self):
        asking = next((job for job in self.jobs if job.get("asks") and job["status"] == "Running"), None)
        if asking and not self.top:
            self.node(f"Password for {asking['asks'].rpartition('/')[2]}")
            self.node(JOB_ASKS)
            if asking.get("wrong"):
                self.node(WRONG)
            self.field("job password", "Password", password=True)

            def given():
                right = self.text.get("job password") == self.secret_of(asking["asks"])
                if right or self.bad("a job takes a wrong password"):
                    asking["asks"] = None
                else:
                    asking["wrong"] = True
            self.node("Cancel job", lambda: asking.update(status="Cancelled", plan=[], asks=None))
            self.node("Resume", given)
            return None
        super().draw_app()
        if self.toast:
            self.node(self.toast, x=0, y=2500, width=1400)
        return None

    # Jobs

    def start_job(self, verb, names, target=None):
        source = self.here
        super().start_job(verb, names, target)
        job, container = self.jobs[0], self.container_of(source)
        if container:
            job["container"] = container
            job["mark"] = self.mark(container)
            if self.secret_of(container):
                known = not self.locked(container) and not self.bad("a job asks for a password that the tab has")
                if not known and not self.bad("a job needs no password"):
                    job["asks"] = container
            if self.server_of(container) and self.bad("the archive is downloaded again"):
                self.stage(container)
        return job

    def mark(self, container):
        now = self.real(container).stat()
        return now.st_mtime_ns, now.st_size

    def tick(self):
        if self.bad_job("a paused extraction goes on", "Extract"):
            for job in self.jobs:
                if job["status"] == "Paused":
                    self.advance(job)
        super().tick()

    def bad_job(self, fault, verb):
        return self.fault == fault and any(job["verb"] == verb and job["status"] == "Paused" for job in self.jobs) and self.bad(fault)

    def advance(self, job):
        if job.get("asks"):
            return None
        if job.get("broken"):
            return job.update(status="Failed", plan=[], error="Archive changed or the original copy is missing. Start a new extraction.")
        if job["verb"] in ("Create", "SHA-256"):
            return self.at_once(job)
        if job["verb"] == "Extract" and job["title"].endswith("many.zip") and job["done"] > 5 and self.bad("an extraction takes too long"):
            return None
        container = job.get("container")
        if container and self.server_of(container) and self.mark(container) != job["mark"]:
            source = job["plan"][0][0]
            if source.is_file() and self.bad("a copy mixes two versions"):
                source.write_bytes(source.read_bytes()[:-9] + b"a version")
                job["mark"] = self.mark(container)
            elif not self.bad("a changed archive is not noticed"):
                return job.update(status="Failed", error="The copy of the archive is gone, or the archive changed. Open the archive again.", plan=[])
        if container and job["plan"]:
            self.spoil(job)
        return super().advance(job)

    def spoil(self, job):
        """Faults in what comes out of an archive."""
        source, target, name = job["plan"][0]
        if source.is_dir():
            return
        goal = self.real(target)

        def write(data):
            goal.write_bytes(data)
            self.next(job, name)
        late = job["done"] >= 3
        if job["verb"] == "Copy" and (late and self.bad("a copy out of an archive is cut off")
                                      or self.secret_of(job["container"]) and self.bad("a copy out of a locked archive is cut off")):
            source.write_bytes(source.read_bytes()[:-1])
        elif job["verb"] == "Extract" and late and (self.bad("an extraction leaves a file out")
                                                    or self.server_of(job["place"]) and self.bad("a file of an extraction on a server is missing")):
            job["plan"].pop(0)
        elif job["verb"] == "Extract" and "five" in job["title"] and self.bad("a wrong file in the picked folder"):
            source.write_bytes(b"other")
        elif job["verb"] == "Extract" and name.endswith("hard.txt") and self.bad("the hard link comes out empty"):
            source.write_bytes(b"")
        elif self.cleared and job["verb"] == "Copy" and self.bad("a copy goes on wrong after Clear"):
            source.write_bytes(source.read_bytes()[:10])
        elif job.get("resumed") and job["verb"] == "Extract" and self.bad("a resumed extraction writes a file twice"):
            goal.with_name(goal.stem + " (1)" + goal.suffix).write_bytes(source.read_bytes())
        elif job.get("resumed") and job["verb"] == "Extract" and self.bad("a temporary file stays after an extraction"):
            goal.with_name(".fx-stage-2").write_bytes(b"x")

    def next(self, job, name, note=None):
        super().next(job, None if job["verb"] == "Extract" else name, note)

    def end(self, job):
        if job["verb"] == "Extract" and job["status"] == "Running":
            softs = self.softs.get(job["container"], [])
            left = [] if self.bad("a link that was left out is not named") else softs
            members = job["members"] - job["skipped"] - (1 if self.bad("the result has a wrong count") else 0)
            job["results"] = [("Failed", name, "Links not extracted on this storage") for name in left] + job["results"]
            job["results"].append(("Done", job["place"], f"{members} extracted" + (f", {job['skipped']} skipped" if job["skipped"] else "")
                                   + (f", {len(softs)} failed" if softs else "") + " (1 MB)"))
            job["status"] = "Completed with problems" if softs else "Completed"
            if softs:
                job["failed"] = len(softs)
            return
        super().end(job)

    def at_once(self, job):
        job.update(status="Completed", done=1, plan=[])
        if job["verb"] == "SHA-256":
            value = hashlib.sha256(b"other" if self.bad("a wrong checksum") else job["source"].read_bytes()).hexdigest()
            job["results"] = [("Done", job["place"], f"SHA-256 {value}")]
            return
        with zipfile.ZipFile(job["goal"], "w") as made:
            for top in job["sources"]:
                for path in [top, *sorted(top.rglob("*"))]:
                    if path.name in ("f05.bin", "c.txt") and self.bad("a new archive misses a file"):
                        continue
                    made.write(path, path.relative_to(top.parent))
        if job["password"]:
            lock(job["goal"], job["password"])
        job["results"] = [("Done", str(job["goal"].name), None)]
        self.appeared(job["place"], job["goal"].name)

    def appeared(self, folder, name):
        if self.fault == "a folder does not show what is new" and self.server_of(folder) and self.bad(self.fault):
            self.stale = (folder, name)

    def new_job(self, verb, title, **more):
        job = {"title": title, "status": "Running", "verb": verb, "plan": [None], "done": 0, "bytes": 0, "skipped": 0, "results": [], "question": None,
               "rest": None, "open": False, "folders": [], "total": 0, "part": None, "items": 1, "remote": False, **more}
        self.jobs.insert(0, job)
        self.selected = []
        return job

    def stop(self):
        super().stop()
        self.passwords, self.toast, self.stale = {}, None, None
        for job in self.jobs:
            if job["status"] in ("Paused", "Running"):
                job["resumed"] = True
                if job.get("container") and self.secret_of(job["container"]):
                    job.update(asks=job["container"], wrong=False)

    def close_tab(self, number):
        if self.fault == "closing the tab stops its job" and self.bad(self.fault):
            for job in self.jobs:
                if job["status"] == "Running":
                    job.update(status="Failed", plan=[])
        self.tabs.pop(number)
        self.came = {tab - (tab > number): name for tab, name in self.came.items() if tab != number}
        self.active = min(self.active, len(self.tabs) - 1)

    # Questions

    def draw_details(self, name):
        address = self.under(name)
        self.node(self.visible(address))
        super().draw_details(name)
        if re.search(r"\.(zip|tar|tar\.gz|7z)$", name):
            self.node("Extract…", lambda: (self.text.update({"Directory name": name.rpartition(".")[0], "new": True}), self.show("extract", name)))
        self.node("SHA-256 checksum", lambda: self.checksum(name))
        self.node("Close", self.show)

    def checksum(self, name):
        address = self.under(name)
        container = self.container_of(address)
        self.new_job("SHA-256", f'SHA-256 of "{name}"', source=self.real(address), place=address,
                     asks=container if container and self.locked(container) else None)
        self.show()

    def draw_extract(self, name):
        address = self.under(name)
        copy = self.needs_copy(address)
        self.node(f"Extract {name}")
        self.node(f"Destination: {self.here}")
        self.choice("Into a new directory", self.text["new"], lambda: self.text.update(new=True))
        if self.text["new"]:
            self.field("Directory name")
        self.choice("Directly here", not self.text["new"], lambda: self.text.update(new=False))
        self.node("Cancel", self.show)
        self.node("Copy and extract" if copy else "Extract", lambda: self.extract(address, copy))

    def extract(self, address, copy):
        if copy:
            self.stage(address)
        place, folder = self.here, self.unpacked(address)
        if self.text["new"]:
            place = self.under(self.text["Directory name"])
            self.real(place).mkdir()
            self.appeared(self.here, self.text["Directory name"])
        paths = sorted(folder.rglob("*"))
        source = self.real(address)
        with zipfile.ZipFile(source) if zipfile.is_zipfile(source) else tarfile.open(source) as opened:
            names = opened.namelist() if isinstance(opened, zipfile.ZipFile) else [each.name for each in opened if not each.issym()]
        self.new_job("Extract", f"Extract {address.rpartition('/')[2]}", container=address, mark=self.mark(address), place=place,
                     plan=[(path, f"{place}/{path.relative_to(folder)}", str(path.relative_to(folder))) for path in paths],
                     members=len(names), items=len(paths), total=sum(path.stat().st_size for path in paths if path.is_file()))
        self.show()

    def draw_selection(self):
        super().draw_selection()
        if "!/" not in self.here:
            self.node("Create archive…", lambda: (self.text.update({"File name": "archive.zip", "protect": False, "new password": "", "again": ""}), self.show("create")))

    def draw_create(self):
        self.node("Create archive")
        self.field("File name")
        self.choice("Protect with a password (AES-256)", self.text["protect"], lambda: self.text.update(protect=not self.text["protect"]), "checkbox")
        if self.text["protect"]:
            self.field("new password", "Password", password=True)
            self.field("again", "Repeat password", password=True)
        self.node("Cancel", self.show)
        self.node("Create", self.create)

    def create(self):
        if self.text["new password"] != self.text["again"]:
            return
        name = self.text["File name"]
        self.new_job("Create", f"Create archive {name}", goal=self.real(self.under(name)), place=self.here,
                     sources=[self.real(self.under(each)) for each in self.selected], password=self.text["new password"])
        self.show()

    # Jobs page, Settings, places

    def draw_jobs(self):
        super().draw_jobs()
        for job in self.jobs:
            if job.get("error"):
                self.node(job["error"])

    def draw_group(self, group):
        super().draw_group(group)
        if group == "Cache":
            self.node("Clear", self.clear)
        elif group == "Storage access":
            self.node("Add document folder…", lambda: setattr(self, "picking", ("tree", None)) or setattr(self, "page", "DocumentsUI"))
            for path in self.grants:
                self.node(f"primary:{path}", width=600)
                self.node("Revoke", lambda path=path: self.show("revoke", path), x=1200, y=self.y, width=100)

    def clear(self):
        unfinished = {job.get("container") for job in self.jobs if job["status"] in ("Paused", "Running")}
        gone = [each for each in self.staged if each not in unfinished]
        for each in gone:
            self.staged.pop(each)
            shutil.rmtree(self.root / "opened" / hashlib.sha1(each.encode()).hexdigest(), ignore_errors=True)
        self.cleared = bool(unfinished)
        for job in self.jobs:
            if job["status"] == "Paused" and job["verb"] == "Extract" and self.bad("Clear takes a copy that a job needs"):
                job["broken"] = True
        self.toast = "Cleared 200 MB. 48 MB is still needed." if gone else "Nothing to clear yet."

    def tab_name(self, number):
        address = self.tabs[number]
        return address[:-2].rpartition("/")[2] if address.endswith("!/") else super().tab_name(number)

    def draw_revoke(self, path):
        self.node(f'Revoke access to "primary:{path}"?')
        self.node("Cancel", self.show)
        self.node("Revoke", lambda: (None if self.bad("a folder stays with the app") else self.grants.remove(path), self.show(*(["locations"] if self.old else []))))

    def draw_picker(self):
        what, folder = self.picking
        if what != "tree" or folder in (None, "roots"):
            return super().draw_picker()
        for path in sorted(folder.iterdir()):
            self.node(path.name, lambda path=path: setattr(self, "picking", (what, path)) if path.is_dir() else None)
        self.node("Use this folder", lambda: setattr(self, "page", "Grant"))
        return None

    def granted(self):
        path = str(self.picking[1].relative_to(self.root / "sdcard"))
        self.grants.append(path)
        where = STORAGE + urllib.parse.quote(path, safe="")
        self.page = "Explore"
        self.show()
        self.move_to(f"{TREE}{where}/document/{where}")

    # adb

    def shell(self, command, stdin=None):
        if command == "cat /proc/net/dev":
            return 0, f"Inter-| Receive\n face |bytes\n    lo: {self.received} 1 0 0\n wlan0: 5 1 0\n"
        return super().shell(command, stdin)
