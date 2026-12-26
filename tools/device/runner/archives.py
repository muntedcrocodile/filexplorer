# SPDX-License-Identifier: AGPL-3.0-or-later
"""The app's archive screens, and what an archive must hold, read without the app."""
import hashlib
import io
import re
import tarfile
import urllib.parse
import zipfile

from app import FINISHED, JOB_ASKS
from checks import DIR, Unclear, below
from screen import ScreenError
from world import StepFailed

WRONG = "That password is wrong. Try again."
SUMMARY = r"Done  .*\n\s*(\d+) extracted(?:, (\d+) skipped)?(?:, (\d+) failed)? \(.*"


def with_folders(files):
    """A tree of [files], with every folder that their paths need."""
    tree = {}
    for path, value in files.items():
        parts = path.split("/")
        for i in range(1, len(parts)):
            tree["/".join(parts[:i])] = DIR
        tree[path] = value
    return tree


def zip_tree(data):
    """The files in a ZIP without a password, by SHA-256. Python checks each one's CRC too."""
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as opened:
            files = {info.filename.rstrip("/"): DIR if info.is_dir() else hashlib.sha256(opened.read(info)).hexdigest()
                     for info in opened.infolist()}
    except (zipfile.BadZipFile, RuntimeError, EOFError) as problem:
        raise StepFailed(f"the archive is not a sound ZIP file: {problem}") from None
    return with_folders(files)


def zip_names(data):
    with zipfile.ZipFile(io.BytesIO(data)) as opened:
        return {info.filename.rstrip("/"): bool(info.flag_bits & 1) for info in opened.infolist()}


def tar_tree(data):
    """The files of a TAR: a hard link counts as a file of its own, and symbolic links come apart from them."""
    files, links = {}, []
    with tarfile.open(fileobj=io.BytesIO(data)) as opened:
        for member in opened:
            if member.issym():
                links.append(member.name)
            else:
                files[member.name] = DIR if member.isdir() else hashlib.sha256(opened.extractfile(member).read()).hexdigest()
    return with_folders(files), links


def make_zip(files):
    """A ZIP of [files], from a path to bytes. Nothing in it gets smaller, so its size is known."""
    packed = io.BytesIO()
    with zipfile.ZipFile(packed, "w", zipfile.ZIP_STORED) as made:
        for path, data in files.items():
            made.writestr(zipfile.ZipInfo(path, (2024, 1, 1, 0, 0, 0)), data)
    return packed.getvalue()


def summary_problems(results, extracted, skipped=0, failed=0):
    """Judge the line with the totals among the results of an extraction."""
    found = [match for each in results if (match := re.fullmatch(SUMMARY, each, re.S))]
    if len(found) != 1:
        return [f"{len(found)} result lines with the totals"]
    counts = [int(number or 0) for number in found[0].groups()]
    return [f"the result says {number} {word}, not {wanted}"
            for number, word, wanted in zip(counts, ("extracted", "skipped", "failed"), (extracted, skipped, failed)) if number != wanted]


def not_whole(expected, actual):
    """Files that are there, but not as [expected]. A file that is not there yet is no problem here."""
    return [f"{'not from the archive' if path not in expected else 'wrong or cut off'}: {path}"
            for path, value in sorted(actual.items()) if expected.get(path) != value and not path.rsplit("/", 1)[-1].startswith(".fx-")]


class Archives:
    def __init__(self, run):
        self.run, self.device, self.app = run, run.device, run.app

    @staticmethod
    def located(screen, end):
        """Whether the address line ends with [end]. A document folder's address is a percent-encoded URI."""
        return any(urllib.parse.unquote(node.label).endswith(end) for node in screen.nodes if node.label.startswith("Location "))

    def open(self, container, password=None, seconds=60):
        """Tap the archive that the active tab shows, and answer what the app asks. Gives the names it copied first.

        [container] is the archive's address, or its end.
        """
        d, name = self.device, container.rpartition("/")[2]
        copied, entered = [], []
        d.seek(name)
        d.tap(name, which=0)

        def arrived(screen):
            if self.located(screen, f"{container}!/") and not screen.has("Enter password") and not screen.has("Copy and open…"):
                return True
            if asked := screen.matching(r"Copy (.+) to open it\?"):
                if screen.has("Try again"):
                    raise ScreenError("the app could not copy the archive")
                if screen.has("Copy and open"):
                    d.pause(1)            # the question ignores taps at first
                    copied.append(asked[0][1])
                    d.tap("Copy and open")
            elif screen.has(f"Password for {name}"):
                if password is None or entered:
                    raise ScreenError("the app asks for a password that it should not need")
                entered.append(True)
                self.enter_password("Open", password)
            else:
                for label in ("Enter password", "Copy and open…"):
                    if screen.has(label):
                        d.tap(label)
                        break
            return None
        d.until(arrived, f"the contents of {name}", seconds)
        if password is not None and not entered:
            raise ScreenError(f"{name} opened without its password")
        return copied

    def enter_password(self, button, password):
        d = self.device
        d.fill("Password", password, secret=True)
        d.pause(1)
        d.tap(button)

    def enter(self, address, *names):
        """Go down inside an open archive. [address] is the archive's own, or its end."""
        path = f"{address}!/"
        for name in names:
            self.device.seek(f"{name}/")
            self.device.tap(f"{name}/")
            path += name
            self.device.until(lambda screen: self.located(screen, path), f"the folder {name} in the archive")
            path += "/"

    def job_password(self, name, *passwords):
        """Answer a job's question for the password of the archive [name]. All but the last one must be refused."""
        d = self.device
        for i, password in enumerate(passwords):
            d.until(lambda screen: screen.has(f"Password for {name}") and screen.has(JOB_ASKS) and screen.has(WRONG) == bool(i),
                    f"the job's question for the password of {name}" + (", after a wrong one" if i else ""), 60)
            self.enter_password("Resume", password)
        d.until(lambda screen: not screen.has(JOB_ASKS), "the question to go away")

    def unlock(self, name, member, password):
        """Give the tab the password by opening a file of the archive [name], and go back to the list."""
        d = self.device
        d.seek(member)
        d.tap(member)
        d.wait(f"Password for {name}")
        self.enter_password("Open", password)
        d.gone(f"Password for {name}")
        d.pause(2)                    # the file opens; it doesn't matter as what
        for _ in range(3):
            if d.look().has("Refresh"):
                return
            d.back()
            d.pause(1)
        d.wait("Refresh")

    def details(self, name):
        self.device.seek(name)
        self.device.tap(f"Details and actions for {name}")
        self.device.wait("Close")

    def begin(self, destination=None):
        """Forget the answers of the job before."""
        self.app.asked, self.app.destination, self.app.deleting = [], destination, []

    def extract(self, name, folder=None, password=None, picture=None):
        """Start to extract the archive [name] of the active tab beside itself, into the new [folder] or directly there."""
        d = self.device
        self.begin()
        self.details(name)
        d.seek("Extract…")
        title = f"Extract {name}"

        def asked(screen):
            if screen.has(title):
                return True
            if screen.has("Extract…"):
                d.tap("Extract…")         # does nothing until the app knows the archive's own folder
                d.pause(1)
            return None
        d.until(asked, f"the question {title!r}", 30)
        d.until(lambda screen: not screen.has("Reading archive…"), "the app to read the archive", 60)
        d.set_check("Into a new directory" if folder else "Directly here", True)
        if folder:
            d.fill("Directory name", folder)
        if picture:
            picture()
        if password:
            d.fill("Password (if it has one)" if d.look().has("Password (if it has one)") else "Password", password, secret=True)
        d.pause(1)
        remote = d.look().has("Copy and extract")
        d.tap("Copy and extract" if remote else "Extract")
        d.gone(title, 30)
        self.app.allow_notifications()
        return self.app.start_of(title)

    def create(self, name, password=None, picture=None):
        """Make a ZIP of the selected items beside them."""
        d = self.device
        self.begin()
        d.tap("More", which=-1)
        d.tap("Create archive…")
        d.wait("Create archive")
        d.fill("File name", name)
        if password:
            d.set_check("Protect with a password (AES-256)", True)
        if picture:
            picture()
        if password:
            d.fill("Password", password, secret=True)
            d.fill("Repeat password", password, secret=True)
        d.tap("Create")
        d.gone("Create archive", 30)
        self.app.allow_notifications()
        return self.app.start_of(f"Create archive {name}")

    def ending(self, title, seconds=1800):
        """Follow a job that may finish, or stop with a message. Gives its status line, and its other words."""
        d, app = self.device, self.app

        def over(screen):
            line = app.job(screen, title)
            if line and line.startswith("Paused"):
                d.pause(3)                # it can say Paused for a moment after a tap on Resume
                line = app.job(d.look(), title)
                return line if line and line.startswith("Paused") else None
            return line if line and line.startswith(FINISHED) else None
        line = d.until(over, f"the job {title!r} to end or to stop", seconds)
        words = [node.label for node in d.last.nodes if len(node.label) > 20 and node.label not in (title, line)]
        if d.last.matching(r"Tap for (\d+) item results?"):
            words += app.results()
        if line.startswith("Paused"):
            self.cancel(title)
        return line, words

    def cancel(self, title):
        self.device.tap("Cancel", which=0)
        self.app.until_status(title, "Cancelled")

    def clear_copies(self):
        """The button Clear in Settings, under Cache. Gives the app's answer, which only shows for a moment."""
        d = self.device
        self.app.settings("Cache")
        d.seek("Clear")
        d.tap("Clear")
        try:
            return d.until(lambda screen: screen.matching(r"(Nothing to clear yet\.|Cleared .*|Could not .*)"), "an answer to Clear", 10)[0][0]
        except ScreenError:
            return "Clear: its answer was not seen"


def part_of(expected, folder):
    """The part of an archive's tree in [folder], as a copy of that folder places it."""
    found = below(expected, folder)
    if not found:
        raise Unclear(f"the archive has no folder {folder}")
    name = folder.rpartition("/")[2]
    return {name: DIR, **{f"{name}/{path}": value for path, value in found.items()}}
