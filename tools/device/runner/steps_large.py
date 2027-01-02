# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "large": archives with very many files, and with more contents than the usual limit, while other apps are open too.

The archives are made on this machine. The large ones hold one block again and again, so they need seconds to make and little room.
"""
import contextlib
import hashlib
import io
import random
import re
import struct
import tarfile
import threading
import time
import zipfile
import zlib

from app import LISTED
from archives import Archives, with_folders
from checks import DIR, Unclear, below, leftovers
from phone import SHOWN_WORK, WORK
from steps_archives import status
from steps_thumbnails import process
from steps_transfers import Side, amounts, hashes, in_bytes
from world import StepFailed

FILES, FOLDERS = 10_000, 100
GIB, BLOCK = 1 << 30, 1 << 20
PARTS = 9                      # of 1 GiB each. The dialog starts with a limit of 8
RAISED = 12
NOISE = 4096                   # bytes of each block that cannot be compressed. An archive that shrinks more than 512 times is refused
RESERVE = 4                    # GiB that must stay free on the phone
AT_ONCE = 5                    # seconds in which Cancel must have worked
READING, REFUSED = "Reading archive…", "more than the limit of"
# Android's own actions. Nothing is tapped in these apps, and nothing of them is kept.
OTHERS = ("am start -a android.settings.SETTINGS", "am start -a android.media.action.STILL_IMAGE_CAMERA",
          "am start -a android.intent.action.MAIN -c android.intent.category.APP_BROWSER")


# The archives

def many_small():
    source = random.Random("large-many")
    return {f"box {number % FOLDERS:02}/note {number:05}.txt": f"{number}\n".encode() + source.randbytes(source.randrange(30, 330)) for number in range(FILES)}


def many_zip(files):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as made:
        for path, data in files.items():
            made.writestr(zipfile.ZipInfo(path, (2024, 1, 1, 0, 0, 0)), data, zipfile.ZIP_DEFLATED)
    return out.getvalue()


def many_tar(files):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode="w:gz", compresslevel=6) as made:
        for path, data in files.items():
            info = tarfile.TarInfo(path)
            info.size, info.mtime = len(data), 1_700_000_000
            made.addfile(info, io.BytesIO(data))
    return out.getvalue()


class Deflated:
    """Raw deflate data from pieces that don't refer to each other, so a piece can be repeated without compressing it again."""

    @staticmethod
    def piece(data):
        packer = zlib.compressobj(6, zlib.DEFLATED, -15)
        return packer.compress(data) + packer.flush(zlib.Z_FULL_FLUSH)

    END = zlib.compressobj(6, zlib.DEFLATED, -15).flush()


def large_blocks():
    """{name: the block that the file repeats}"""
    return {f"part{number}.bin": random.Random(f"large-{number}").randbytes(NOISE) + bytes(BLOCK - NOISE) for number in range(1, PARTS + 1)}


def large_archives():
    """(a ZIP, a TAR in gzip, {name: SHA-256}). Both hold the same files of 1 GiB each."""
    times = GIB // BLOCK
    entries, central, tree = io.BytesIO(), io.BytesIO(), {}
    tar, whole, length = [], 0, 0

    def add(data, again=1):
        nonlocal whole, length
        tar.append(Deflated.piece(data) * again)
        for _ in range(again):
            whole = zlib.crc32(data, whole)
        length += len(data) * again
    for name, block in large_blocks().items():
        digest, crc = hashlib.sha256(), 0
        for _ in range(times):
            digest.update(block)
            crc = zlib.crc32(block, crc)
        tree[name] = digest.hexdigest()
        packed = Deflated.piece(block) * times + Deflated.END
        fixed = struct.pack("<HHHHHIIIHH", 20, 0, 8, 0, 0x5821, crc, len(packed), GIB, len(name), 0)
        central.write(b"PK\x01\x02" + struct.pack("<H", 20) + fixed + struct.pack("<HHHII", 0, 0, 0, 0, entries.tell()) + name.encode())
        entries.write(b"PK\x03\x04" + fixed + name.encode() + packed)
        info = tarfile.TarInfo(name)
        info.size, info.mtime = GIB, 1_700_000_000
        add(info.tobuf(tarfile.USTAR_FORMAT))
        add(block, times)
    add(bytes(1024))
    start = entries.tell()
    entries.write(central.getvalue() + b"PK\x05\x06" + struct.pack("<HHHHIIH", 0, 0, PARTS, PARTS, len(central.getvalue()), start, 0))
    gzip = b"\x1f\x8b\x08\0\0\0\0\0\0\xff" + b"".join(tar) + Deflated.END + struct.pack("<II", whole, length & 0xFFFFFFFF)
    return entries.getvalue(), gzip, tree


def bring(run, folder, name, data):
    """Write one file on the phone. Its contents are known here."""
    run.phone.make_folder(f"{WORK}/{folder}")
    run.phone.shell(f"cat > '{WORK}/{folder}/{name}'", stdin=data, timeout=600)
    run.world.put("phone", folder, {name: hashlib.sha256(data).hexdigest()})


# What the phone says

class Memory:
    """The memory of the app, read every second while something else goes on. Every reading is in the evidence."""

    def __init__(self, run, name):
        self.run, self.name, self.readings, self.missed = run, name, [], 0
        self.over, self.start = threading.Event(), time.monotonic()

    def read(self):
        try:
            text = self.run.phone.shell(f"dumpsys meminfo {self.run.phone.package}", timeout=30)
        except Unclear:
            text = ""
        total = re.search(r"TOTAL PSS:\s*([\d,]+)", text) or re.search(r"^\s*TOTAL\s+([\d,]+)", text, re.M)
        java = re.search(r"^\s*Java Heap:\s+([\d,]+)", text, re.M)
        if not total:
            self.missed += 1
            return
        self.readings.append((time.monotonic() - self.start, *(int(found[1].replace(",", "")) / 1000 if found else 0 for found in (total, java))))

    def again(self):
        while not self.over.wait(1):
            self.read()

    def __enter__(self):
        self.read()
        self.thread = threading.Thread(target=self.again, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.over.set()
        self.thread.join(60)
        self.read()
        lines = ["seconds,total PSS in MB,Java heap in MB", *(f"{at:.1f},{total:.1f},{java:.1f}" for at, total, java in self.readings)]
        (self.run.folder / f"memory-{self.name}.csv").write_text("\n".join(lines) + "\n")

    def tell(self, notes):
        if not self.readings:
            raise Unclear("the phone does not tell how much memory the app uses")
        text = (f"at most {max(each[1] for each in self.readings):.0f} MB in total and {max(each[2] for each in self.readings):.0f} MB of Java heap, "
                f"in {len(self.readings)} readings, {self.missed} missed")
        notes.append(text)
        self.run.report.fact(f"Memory of the app, {self.name}", text)


@contextlib.contextmanager
def watched(run, name, notes):
    """The memory while something goes on, and whether Android ended the app meanwhile."""
    pid, memory = process(run), Memory(run, name)
    with memory:
        yield
    memory.tell(notes)
    if process(run) != pid:
        raise StepFailed("the app was ended and started again in between")


def used_time(run):
    """Seconds of processor time that the app has used."""
    text = run.phone.shell(f"cat /proc/{process(run)}/stat")
    return sum(map(int, text.rpartition(")")[2].split()[11:13])) / 100


def at_rest(run, notes):
    """After Cancel nothing may go on in the background."""
    run.device.pause(3)
    before = used_time(run)
    run.device.pause(10)
    used = used_time(run) - before
    notes.append(f"{used:.1f} s of processor time in the 10 s after that")
    if used > 5:
        raise StepFailed(f"the app still works after Cancel: {used:.1f} s of processor time in 10 s")


def at_once(began, now, what, notes):
    notes.append(f"{what} worked after {now - began:.1f} s")
    if now - began > AT_ONCE:
        raise StepFailed(f"{what} took {now - began:.1f} s")


def free_gib(run):
    line = run.phone.shell("df -k /sdcard").strip().splitlines()[-1].split()
    if len(line) < 6 or not line[-3].isdigit():
        raise Unclear("the phone does not tell its free space")
    return int(line[-3]) * 1024 / (1 << 30)


# The steps

def room_for_all(run):
    """Ask the phone right before each large extraction. One that Cancel does not stop could write everything."""
    room = free_gib(run)
    if room < PARTS + RESERVE:
        raise Unclear(f"not tested: only {room:.0f} GiB are free, and {PARTS + RESERVE} are needed")


def all_listed(run, arc, name, count, seconds):
    """The app goes to the archive's address at once, and lists it when it has read it."""
    screen = run.device.until(lambda screen: arc.located(screen, f"{name}!/") and screen.matching(LISTED) and screen, f"the list of {name}", seconds)
    if not screen.matching(rf"{count} shown · .*"):
        raise StepFailed(f"{name} has {count} entries at its top, and the app says: {', '.join(node.label for node in screen.nodes if re.fullmatch(LISTED, node.label))}")


def open_others(run, notes):
    for command in OTHERS:
        run.phone.shell(command, check=False)
        run.device.pause(4)
    run.app.start()
    text = run.phone.shell("grep -E 'MemTotal|MemAvailable' /proc/meminfo; ps -A -o NAME | grep -c '\\.'", check=False)
    notes.append("other apps are open: " + ", ".join(" ".join(line.split()) for line in text.splitlines()) + " processes of apps and services")


def many(run, arc, near, kind, make):
    app, name = run.app, f"many.{kind}"
    files = many_small()
    with run.step(f"H-{kind}", f"Open and extract a {kind} with {FILES:,} files, and compare them all") as notes:
        bring(run, "large", name, make(files))
        run.world.check("fixtures")
        app.clear_jobs()
        near.show("large")
        with watched(run, name, notes):
            began = run.device.clock()
            arc.open(f"{SHOWN_WORK}/large/{name}", seconds=180)
            all_listed(run, arc, name, FOLDERS, 180)
            notes.append(f"opened after {run.device.clock() - began:.0f} s")
            near.show("large")
            began = run.device.clock()
            line = app.finish(arc.extract(name, f"out-{kind}"), seconds=1800)
            notes.append(f"extracted after {run.device.clock() - began:.0f} s")
        run.world.put("phone", f"large/out-{kind}", with_folders(hashes(files)))
        run.world.check(f"extract {FILES} files")
        notes.append(line)
        status(line)
        tidy(run, f"large/out-{kind}")


def tidy(run, folder):
    run.phone.remove(f"{WORK}/{folder}")
    run.world.drop("phone", folder)
    run.world.check(f"after {folder} was deleted")


def raise_limit(run, picture=False):
    """The dialog refuses the archive at first, and says why. Then a higher number."""
    d = run.device
    d.pause(1)
    d.tap("Extract")
    d.until(lambda screen: screen.containing(REFUSED), "the words about the limit", 20)
    if picture:
        run.picture("large-limit", "The question Extract, which says that the archive is larger than the limit")
    d.fill("GiB", str(RAISED))


def partly(run, title, share):
    """Wait until this share of the bytes is written."""
    def there(screen):
        line = run.app.job(screen, title)
        if line and line.startswith(("Completed", "Failed")):
            raise Unclear(f"not tested: the job was over before it could be cancelled: {line}")
        found = line and amounts(line)
        return found and in_bytes(found[1]) and in_bytes(found[0]) / in_bytes(found[1]) >= share and line
    run.app.page("Jobs")
    return run.device.until(there, "the job to be in the middle", 900, look=0.1)


def cancelled_extraction(run, arc, near, tree):
    app, d = run.app, run.device
    with run.step("H-large-cancel", f"Extract a ZIP with {PARTS} GiB of contents after the limit was raised, and Cancel it in the middle: it stops at once") as notes:
        room_for_all(run)
        app.clear_jobs()
        near.show("large")
        with watched(run, "large.zip, cancelled", notes):
            title = arc.extract("large.zip", "part", picture=lambda: raise_limit(run, picture=True))
            notes.append(partly(run, title, 0.15))
            began = d.clock()
            d.tap("Cancel", which=0)
            notes.append(app.until_status(title, "Cancelled", 60))
            at_once(began, d.clock(), "Cancel", notes)
            at_rest(run, notes)
        there = below(run.phone.tree(), "large/part")
        notes.append(f"left in the folder: {', '.join(sorted(there)) or 'nothing'}")
        run.phone.remove(f"{WORK}/large/part")
        run.world.check("a cancelled extraction")
        if left := leftovers(there):
            raise StepFailed(f"left after Cancel: {', '.join(left)}")
        if wrong := sorted(name for name, value in there.items() if value != DIR and tree.get(name) != value):
            raise StepFailed(f"incomplete under its own name after Cancel: {', '.join(wrong)}")


def whole_extraction(run, arc, near, tree):
    app = run.app
    with run.step("H-large", f"Extract all {PARTS} GiB, and compare them") as notes:
        room_for_all(run)
        app.clear_jobs()
        near.show("large")
        with watched(run, "large.zip", notes):
            began = run.device.clock()
            line = app.finish(arc.extract("large.zip", "whole", picture=lambda: raise_limit(run)), seconds=3600)
            notes += [line, f"after {run.device.clock() - began:.0f} s"]
        run.world.put("phone", "large/whole", tree)
        run.world.check("the large extraction")
        tidy(run, "large/whole")
        status(line)


def cancelled_opening(run, arc, near):
    app, d = run.app, run.device
    with run.step("H-open-cancel", f"Cancel while the app reads a TAR in gzip with {PARTS} GiB: it stops at once, in the question Extract and with Back") as notes:
        app.clear_jobs()
        near.show("large")
        with watched(run, "large.tar.gz, cancelled", notes):
            arc.details("large.tar.gz")
            d.seek("Extract…")

            def asked(screen):
                if screen.has("Extract large.tar.gz"):
                    return True
                if screen.has("Extract…"):
                    d.tap("Extract…")
                    d.pause(1)
                return None
            d.until(asked, "the question Extract", 30)
            d.pause(5)
            if not d.look().has(READING):
                raise Unclear("not tested: the app had read the archive already")
            began = d.clock()
            d.tap("Cancel")
            d.gone("Extract large.tar.gz", 60)
            at_once(began, d.clock(), "Cancel", notes)
            at_rest(run, notes)
            near.show("large")
            d.seek("large.tar.gz")
            d.tap("large.tar.gz", which=0)
            d.pause(5)
            screen = d.look()
            if app.shows(screen, f"{near.address('large')}/large.tar.gz!/"):
                raise Unclear("not tested: the archive was open before Back")
            if not arc.located(screen, "large.tar.gz!/") or not screen.has("Listing…"):
                raise StepFailed("a tap on the archive did not begin to open it")
            began = d.clock()
            d.back()
            d.until(lambda screen: app.shows(screen, near.address("large")), "the folder after Back", 60)
            at_once(began, d.clock(), "Back", notes)
            at_rest(run, notes)


def whole_opening(run, arc, near):
    with run.step("H-open", f"Open the TAR in gzip with {PARTS} GiB: the app reads all of it") as notes:
        near.show("large")
        with watched(run, "large.tar.gz", notes):
            began = run.device.clock()
            arc.open(f"{near.address('large')}/large.tar.gz", seconds=1500)
            all_listed(run, arc, "large.tar.gz", PARTS, 1500)
            notes.append(f"opened after {run.device.clock() - began:.0f} s")
            for number in range(1, PARTS + 1):
                run.device.seek(f"part{number}.bin")
        near.show("large")


def large(run):
    arc, near, made = Archives(run), Side(run, 1, "phone", SHOWN_WORK), {}
    with run.step("H-start", "The free space of the phone, and other apps that are open") as notes:
        run.phone.make_folder(WORK)
        run.watch()
        room = free_gib(run)
        notes.append(f"{room:.0f} GiB free")
        if room < RESERVE + 2:
            raise Unclear("the phone has too little free space for this section")
        open_others(run, notes)
    run.part(lambda: many(run, arc, near, "zip", many_zip), "H-zip")
    run.part(lambda: many(run, arc, near, "tar.gz", many_tar), "H-tar.gz")

    def prepare():
        """The two large archives, once, by the first part that needs them."""
        if not made:
            with run.step("H-made", f"Two archives with {PARTS} GiB of contents"):
                made["zip"], made["tar.gz"], made["tree"] = large_archives()
                for kind in ("zip", "tar.gz"):
                    bring(run, "large", f"large.{kind}", made[kind])
                run.world.check("fixtures")
        return made["tree"]
    run.part(lambda: cancelled_extraction(run, arc, near, prepare()), "H-large-cancel", "H-made")
    run.part(lambda: whole_extraction(run, arc, near, prepare()), "H-large", "H-made")
    run.part(lambda: (prepare(), cancelled_opening(run, arc, near)), "H-open-cancel", "H-made")
    run.part(lambda: (prepare(), whole_opening(run, arc, near)), "H-open", "H-made")
