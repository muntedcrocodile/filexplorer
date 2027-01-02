# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's archives. An opened archive is a real folder, so copying out of it is an ordinary copy."""
import hashlib
import shutil
import tarfile
import zipfile

import steps_large

JOB_ASKS = "An unfinished job needs this password to continue."
WRONG = "That password is wrong. Try again."
SEVEN = b"7z\xbc\xaf\x27\x1c"
COMMENT = b"password:"          # Python cannot write encrypted files, so the stand-in marks them
SLOW = 40                       # looks until the app has read the large TAR


def lock(data_path, password):
    """Mark a ZIP as one with a password, in the way that a reader of its list sees it."""
    with zipfile.ZipFile(data_path, "a") as opened:
        for info in opened.infolist():
            info.flag_bits |= 0 if info.is_dir() else 1
        opened.comment = COMMENT + password.encode()


class Archives:
    def begin(self):
        self.staged, self.softs, self.received = set(), {}, 1000       # the copies of archives from elsewhere; the links in them; bytes from the network
        self.cleared, self.spent = False, 0               # [spent]: the app works on after Cancel

    def end_app(self):
        self.passwords, self.toast, self.reading, self.limit_told = set(), None, 0, False       # (tab, archive) for each password that was given

    @staticmethod
    def container_of(address):
        return address.rsplit("!/", 1)[0] if "!/" in address else None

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
                self.softs[container] = [member.name for member in opened if member.issym()]
                for member in opened:
                    if not member.issym():
                        (folder / member.name).parent.mkdir(parents=True, exist_ok=True)
                        (folder / member.name).write_bytes(opened.extractfile(member).read())
        if "!/" in container and self.bad("a nested archive is not the right one"):
            next(path for path in sorted(folder.rglob("*")) if path.is_file()).write_bytes(b"other")
        return folder

    def secret_of(self, container):
        source = self.real(container)
        if source.read_bytes()[:6] == SEVEN:
            return "fixture-pw"
        if zipfile.is_zipfile(source):
            with zipfile.ZipFile(source) as opened:
                return opened.comment[len(COMMENT):].decode() if opened.comment.startswith(COMMENT) else None
        return None

    def locked(self, container):
        given = self.noted["passwords"] if self.source and self.noted else {each for tab, each in self.passwords if tab == self.active}       # Copy notes the password of its tab
        return self.secret_of(container) is not None and container not in given

    def needs_copy(self, container):
        return bool(self.server_of(container) or "!/" in container) and container not in self.staged

    def stage(self, container):
        self.staged.add(container)
        if self.server_of(container) and "!/" not in container:
            self.received += self.real(container).stat().st_size

    # Browsing

    def closed_archive(self, container):
        """Why the contents cannot be shown, and the button for it."""
        source = self.real(container)
        if self.needs_copy(container):
            return ("This archive must be copied to the device before it can be browsed",), {"Copy and open…": lambda: self.show("staging", container)}
        if self.locked(container) and source.read_bytes()[:6] == SEVEN and not self.bad("a 7z file opens without its password"):
            return ("This archive is encrypted",), {"Enter password": lambda: self.show("password", container, None)}
        if zipfile.is_zipfile(source) and not self.server_of(container) and "!/" not in container:
            with zipfile.ZipFile(source) as opened:
                if len(opened.infolist()) > 50_000:
                    return ("Stopped: archive exceeds the index memory limit",), {}
        return (), {}

    def open_archive(self, path):
        before = self.here
        self.move_to(self.under(path.name) + "!/")
        self.listing = [before, SLOW] if path.name == "large.tar.gz" else None

    def after_archive_read(self):
        self.reading = max(0, self.reading - 1)
        if self.listing:
            self.listing[1] -= 1
            self.listing = self.listing if self.listing[1] > 0 else None

    def draw_staging(self, container):
        self.ask(f"Copy {container.rpartition('/')[2]} to open it?", {"Cancel": self.show, "Copy and open": lambda: (self.stage(container), self.show())})

    def ask_password(self, container, wrong, answers, *words):
        self.ask(f"Password for {container.rpartition('/')[2]}", *words, *([WRONG] if wrong else []))
        self.field("archive password", "Password", password=True)
        self.ask(answers)

    def draw_password(self, container, then, wrong=False):
        def given():
            if self.text.get("archive password") != self.secret_of(container):
                return self.show("password", container, then, True)
            self.passwords.add((self.active, container))
            self.show()
            return then and self.open(then)
        self.ask_password(container, wrong, {"Cancel": self.show, "Open": given})

    def draw_job_password(self, job):
        def given():
            right = self.text.get("archive password") == self.secret_of(job["asks"]) or self.bad("a job takes a wrong password")
            job.update(wrong=not right, asks=None if right else job["asks"])
        self.ask_password(job["asks"], job["wrong"], {"Cancel job": lambda: self.cancel(job), "Resume": given}, JOB_ASKS)

    # Jobs

    def mark(self, container):
        now = self.real(container).stat()
        return now.st_mtime_ns, now.st_size

    def archive_still_there(self, job, source):
        """Whether the job can go on with its archive. Otherwise it has ended."""
        if job["broken"]:
            return job.update(status="Failed", plan=[], error="Archive changed or the original copy is missing. Start a new extraction.")
        if self.server_of(job["container"]) and self.mark(job["container"]) != job["mark"]:
            if source.is_file() and self.bad("a copy mixes two versions"):
                source.write_bytes(source.read_bytes()[:-9] + b"a version")
                job["mark"] = self.mark(job["container"])
            elif not self.bad("a changed archive is not noticed"):
                return job.update(status="Failed", plan=[], error="The copy of the archive is gone, or the archive changed. Open the archive again.")
        return True

    def end_extraction(self, job):
        softs = self.softs.get(job["container"], [])
        extracted = job["members"] - job["skipped"] - job["failed"]
        job["failed"] += len(softs)
        job["results"] = [("Failed", name, "Links not extracted on this storage") for name in softs] + job["results"]
        job["results"].append(("Done", job["place"], f"{extracted} extracted" + (f", {job['skipped']} skipped" if job["skipped"] else "") + (f", {job['failed']} failed" if job["failed"] else "") + " (1 MB)"))

    def at_once(self, job):
        """A new archive, or a checksum."""
        if job["verb"] == "SHA-256":
            return self.finish_at_once(job, job["place"], f"SHA-256 {hashlib.sha256(job['source_file'].read_bytes()).hexdigest()}")
        with zipfile.ZipFile(job["goal"], "w") as made:
            for top in job["sources"]:
                for path in [top, *sorted(top.rglob("*"))]:
                    if not (path.name in ("f05.bin", "c.txt") and self.bad("a new archive misses a file")):
                        made.write(path, path.relative_to(top.parent))
        if job["password"]:
            lock(job["goal"], job["password"])
        self.appeared(job["place"], job["goal"].name)
        return self.finish_at_once(job, job["goal"].name)

    def finish_at_once(self, job, name, words=None):
        job.update(status="Completed", done=1, plan=[], results=[("Done", name, words)])

    def appeared(self, folder, name):
        if self.server_of(folder) and self.bad("a folder does not show what is new"):
            self.stale = folder, name

    # Questions

    def checksum(self, name):
        address = self.under(name)
        container = self.container_of(address)
        self.new_job("SHA-256", f'SHA-256 of "{name}"', source_file=self.real(address), place=address, asks=container if container and self.locked(container) else None)
        self.show()

    def ask_extract(self, name):
        self.text.update({"Directory name": name.rpartition(".")[0], "new": True, "GiB": "8"})
        self.reading, self.limit_told = SLOW if name == "large.tar.gz" else 0, False
        self.show("extract", name)

    def draw_extract(self, name):
        address = self.under(name)
        self.node(f"Extract {name}")
        if self.reading:
            return self.ask(steps_large.READING, {"Cancel": self.leave_reading})
        self.node(f"Destination: {self.here}")
        self.choice("Into a new directory", self.text["new"], lambda: self.text.update(new=True))
        if self.text["new"]:
            self.field("Directory name")
        self.choice("Directly here", not self.text["new"], lambda: self.text.update(new=False))
        self.ask({"Cancel": self.show, "Copy and extract" if self.needs_copy(address) else "Extract": lambda: self.extract(address)})
        self.field("GiB")
        if self.limit_told:
            self.node("This archive expands to 9.0 GB, more than the limit of 8.0 GB. Raise the limit to extract it.")
        return None

    def leave_reading(self):
        self.reading = 0
        self.spent = int(self.bad("the app reads on after Cancel"))
        if self.bad("Cancel waits until the archive is read"):
            self.clock.now += 30
        self.show()

    def extract(self, address):
        name, place, folder, source = address.rpartition("/")[2], self.here, self.unpacked(address), self.real(address)
        if name.startswith("large.") and int(self.text["GiB"]) < steps_large.PARTS:
            self.limit_told = True
            return
        if self.needs_copy(address):
            self.stage(address)
        if self.text["new"]:
            place = self.under(self.text["Directory name"])
            self.real(place).mkdir()
            self.appeared(self.here, self.text["Directory name"])
        with zipfile.ZipFile(source) if zipfile.is_zipfile(source) else tarfile.open(source) as opened:
            members = len(opened.namelist()) if isinstance(opened, zipfile.ZipFile) else sum(not each.issym() for each in opened)
        paths = sorted(folder.rglob("*"))
        job = self.new_job("Extract", f"Extract {name}", container=address, mark=self.mark(address), place=place, members=members, items=len(paths), total=sum(path.stat().st_size for path in paths if path.is_file()),
                           plan=[(path, f"{place}/{path.relative_to(folder)}", str(path.relative_to(folder))) for path in paths])
        self.happens(f"extract {name.partition('.')[0]}", job, [each for each in job["plan"] if each[0].is_file()])
        self.show()

    def ask_create(self):
        self.text.update({"File name": "archive.zip", "protect": False, "new password": "", "again": ""})
        self.show("create")

    def draw_create(self):
        self.node("Create archive")
        self.field("File name")
        self.choice("Protect with a password (AES-256)", self.text["protect"], lambda: self.text.update(protect=not self.text["protect"]), "checkbox")
        if self.text["protect"]:
            self.field("new password", "Password", password=True)
            self.field("again", "Repeat password", password=True)
        self.ask({"Cancel": self.show, "Create": self.create})

    def create(self):
        if self.text["new password"] == self.text["again"]:
            name = self.text["File name"]
            self.new_job("Create", f"Create archive {name}", goal=self.real(self.under(name)), place=self.here, sources=[self.real(self.under(each)) for each in self.selected], password=self.text["new password"])
            self.show()

    def clear_copies(self):
        """Clear in Settings: the copies of archives that no unfinished job needs."""
        unfinished = {job["container"] for job in self.jobs if job["status"] in ("Paused", "Running")}
        gone = self.staged - unfinished
        for each in gone:
            shutil.rmtree(self.root / "opened" / hashlib.sha1(each.encode()).hexdigest(), ignore_errors=True)
        self.staged, self.cleared = self.staged - gone, bool(unfinished)
        for job in self.jobs:
            if job["status"] == "Paused" and job["verb"] == "Extract" and self.bad("Clear takes a copy that a job needs"):
                job["broken"] = True
        self.say("Cleared 200 MB. 48 MB is still needed." if gone else "Nothing to clear yet.")
