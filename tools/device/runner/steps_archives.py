# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "archives": copy out of archives, extract and create, on the phone and on the servers.

What must come out is read from the archive by Python on this side, never by the app.
"""
import base64
import random
import re
import time

from app import DRAWER, FINISHED, JOB_ASKS
from archives import Archives, make_zip, not_whole, part_of, summary_problems, tar_tree, with_folders, zip_names, zip_tree
from checks import DIR, Unclear, job_problems, quote
from phone import SHOWN_WORK, WORK
from steps_connections import connection, ensure, server_folder
from steps_transfers import (Side, answers_of, goes_on, hashes, in_turn, judge, moving, only_new, put, remove_left, transfer, whole_or_named,
                             world_check_first)
from world import StepFailed, after_transfer

PASSWORD = "test1234"            # of the archives with test files; no secret
# note.txt with the text "hidden", in a 7z file that hides its names too. The app cannot make one.
SEVEN = base64.b64decode(
    "N3q8ryccAATBXoIygAAAAAAAAAAoAAAAAAAAAG2e0JRH0MKkOt8V0EhXm/KNLGgLiDIMLuk/CO6v+aJZ3wBTYYM004dBKnxGPPC0"
    "kWoWpKT48XrZATOFrJ4v8ZyokJEmBdnuaPbbK/UyCjEZ5yT+D71ji0TeVoF3JFqk+w/ErkiG3M4n53P8WuPelD6nEqEF+8iTccbj"
    "vDUjei8AhEpJ5hcGEAEJcAAHCwEAASQG8QcBElMPo4/hORW2qogpAPDzrXTeRgxrAAA=")
SEVEN_PASSWORD = "fixture-pw"
NAMES = ("small.zip", "locked.zip", "outer.zip", "links.tar")
MANY = "many.zip"
SFTP_HOME = "/data/phone-test"
# Prints "hash path" for every file of a ZIP on the server.
ZIP_HASHES = ("import hashlib,sys,zipfile\n"
              "z=zipfile.ZipFile(sys.argv[1])\n"
              "for i in z.infolist():\n"
              " if not i.is_dir(): print(hashlib.sha256(z.read(i)).hexdigest(),i.filename)\n"
              "print('END')")
# Writes a ZIP with the same names and sizes and other contents, and puts it in the place of the first in one step.
ZIP_OTHER = ("import os,sys,zipfile\n"
             "p=sys.argv[1]\n"
             "z=zipfile.ZipFile(p)\n"
             "o=zipfile.ZipFile(p+'.new','w')\n"
             "for i in z.infolist(): o.writestr(i.filename,b'' if i.is_dir() else os.urandom(i.file_size))\n"
             "o.close()\n"
             "os.replace(p+'.new',p)")
# Writes a ZIP with only the first files of another one.
ZIP_PART = ("import sys,zipfile\n"
            "z=zipfile.ZipFile(sys.argv[1])\n"
            "o=zipfile.ZipFile(sys.argv[2],'x')\n"
            "for i in [i for i in z.infolist() if not i.is_dir()][:int(sys.argv[3])]: o.writestr(i,z.read(i))\n"
            "o.close()")
PART, PART_FILES = "part-of-many.zip", 60


class Bench:
    """What the parts of this section share."""

    def __init__(self, run):
        self.run, self.arc = run, Archives(run)
        self.near = Side(run, 1, "phone", SHOWN_WORK)
        self.small = self.many = self.raw = self.total = None

    def far(self, name):
        return Side(self.run, 2, name, f"{self.run.servers[name].address}/auto")

    def begin(self, into=None):
        """Clear the job list, and show the new destination folder in the second tab."""
        app = self.run.app
        app.clear_jobs()
        if into:
            put(self.run, into, {})
            app.tab(2)
            app.go_phone(f"{SHOWN_WORK}/{into}")

    def copy_out(self, names, into):
        app = self.run.app
        app.select(names)
        return app.transfer([name.rstrip("/") for name in names], f"{SHOWN_WORK}/{into}")

    def tidy(self, folder):
        """Large files are not needed after their check."""
        self.run.phone.remove(f"{WORK}/{folder}")
        self.run.world.drop("phone", folder)
        self.run.world.check(f"after {folder} was deleted")


def python(run, script, *args, timeout=600):
    return run.checker.ssh(f"python3 -c {quote(script)} " + " ".join(map(quote, args)), timeout)


def server_zip(run, path):
    """The files of a ZIP on the SFTP server, hashed there."""
    lines = python(run, ZIP_HASHES, path).splitlines()
    if not lines or lines[-1] != "END":
        raise Unclear("the server did not list the archive")
    return with_folders({name: value for value, name in (line.split(" ", 1) for line in lines[:-1])})


def server_write(run, path, data):
    """Write a file below phone-test/auto on the SFTP server, with the runner's own sign-in."""
    if not path.startswith("auto/") or ".." in path:
        raise Unclear(f"the runner must not write to {path}")
    run.checker.ssh(f"mkdir -p {quote(f'{SFTP_HOME}/{path}'.rpartition('/')[0])} && base64 -d > {quote(f'{SFTP_HOME}/{path}')}",
                    600, stdin=base64.b64encode(data))


def adopt(run, place, path):
    """A new file whose contents are checked in another way. Nothing else may be new."""
    now = run.phone.tree() if place == "phone" else run.server_tree(place)
    run.world.expected[place].update(only_new(run.world.expected[place], now, path))


def prepare(run, bench):
    """The archives, read from the server, and checked against each other."""
    raw = {}
    for name in NAMES:
        raw[name] = base64.b64decode(run.checker.ssh(f"base64 /check/ssh/phone-test/arch/{name}", again=True))
    bench.raw = raw
    bench.small = zip_tree(raw["small.zip"])
    locked = zip_names(raw["locked.zip"])
    if set(locked) != set(zip_names(raw["small.zip"])) or not all(locked[name] for name, value in bench.small.items() if value != DIR):
        raise Unclear("locked.zip does not hold the same files as small.zip, with a password")
    put(run, "arch", {**raw, "hidden.7z": SEVEN})


# A. Copy out of an opened archive

def from_the_phone(run, bench):
    arc, app, small = bench.arc, run.app, bench.small
    top = sorted((name + "/" * (value == DIR) for name, value in small.items() if "/" not in name))

    with run.step("A1-small", "Copy everything out of an open ZIP on the phone") as notes:
        bench.begin("out/small")
        bench.near.show("arch")
        arc.open(f"{SHOWN_WORK}/arch/small.zip")
        run.picture("archives-open", "The top folder of an opened ZIP archive")
        app.select_all(len(top))
        line = app.finish(app.transfer(top, f"{SHOWN_WORK}/out/small"))
        run.world.put("phone", "out/small", small)
        copied_out(run, line, notes, "copy out of small.zip")

    for code, what, first in (("after", "asked for by the job", False), ("before", "entered before Copy", True)):
        with run.step(f"A1-locked-{code}", f"Copy out of a ZIP with a password, {what}") as notes:
            app.restart()              # forgets the password of the step before
            into = f"out/locked-{code}"
            bench.begin(into)
            bench.near.show("arch")
            arc.open(f"{SHOWN_WORK}/arch/locked.zip")
            if first:
                arc.unlock("locked.zip", "f16.bin", PASSWORD)
            title = bench.copy_out(["docs/", "f16.bin"], into)
            if not first:
                run.device.wait("Password for locked.zip", 60)
                run.picture("archives-job-password", "The question of a job for the password of locked.zip, with an empty field")
                arc.job_password("locked.zip", PASSWORD)
            line = app.finish(title)
            run.world.put("phone", into, {**part_of(small, "docs"), "f16.bin": small["f16.bin"]})
            copied_out(run, line, notes, "copy out of locked.zip")

    with run.step("A1-7z", "Copy out of a 7z file that hides its names behind a password") as notes:
        bench.begin("out/seven")
        bench.near.show("arch")
        arc.open(f"{SHOWN_WORK}/arch/hidden.7z", SEVEN_PASSWORD)
        line = app.finish(bench.copy_out(["note.txt"], "out/seven"))
        run.world.put("phone", "out/seven", hashes({"note.txt": b"hidden"}))
        copied_out(run, line, notes, "copy out of the 7z file")

    with run.step("A1-nested", "Copy out of a ZIP inside a ZIP") as notes:
        bench.begin("out/nested")
        bench.near.show("arch")
        arc.open(f"{SHOWN_WORK}/arch/outer.zip")
        copied = arc.open(f"{SHOWN_WORK}/arch/outer.zip!/small.zip")
        notes.append(f"copied first: {', '.join(copied) or 'nothing'}")
        line = app.finish(bench.copy_out(["docs/"], "out/nested"))
        run.world.put("phone", "out/nested", part_of(small, "docs"))
        copied_out(run, line, notes, "copy out of the nested ZIP")


def copied_out(run, line, notes, what):
    """The files first. A job may count fewer items than its total, when an archive has no entries for its folders."""
    run.world.check(what)
    notes.append(line)
    wrong = job_problems(line)
    short = [each for each in wrong if each.startswith("only ")]
    if set(wrong) - set(short):
        raise StepFailed("; ".join(wrong))
    if short:
        run.report.by_hand(f"All files are right, but the job counts {'; '.join(short)}. Is that clear to a user? " + line, [])


def received(run):
    """Bytes that came in over the phone's loopback, which is the way to the test servers."""
    found = re.search(r"^\s*lo:\s*(\d+)", run.phone.shell("cat /proc/net/dev"), re.M)
    if not found:
        raise Unclear("the phone does not tell how much it received")
    return int(found[1])


def from_a_server(run, bench, name):
    """A2: after the archive was copied once, copying files out of it must not fetch it again. The large archive only on SFTP."""
    arc, app, server = bench.arc, run.app, run.servers[name]
    archive = MANY if name == "sftp" else "arch/small.zip"
    with run.step(f"A2-{name}", f"Copy files out of an opened ZIP on {name}, without a second download") as notes:
        size = run.checker.size(server, archive)
        arc.clear_copies()            # of an earlier run
        into, picked = f"out/many-{name}", [f"file{number:03}.bin" for number in range(10)] if name == "sftp" else ["docs/"]
        app.clear_jobs()
        put(run, into, {})
        bench.near.show(into)
        app.tab(2)
        app.open_connection(connection(name), server)
        if name != "sftp":
            app.enter(server.address, "arch")
        started, before = time.monotonic(), received(run)
        copied = arc.open(f"{server.address}/{archive}", seconds=1800)
        opened = received(run) - before
        notes.append(f"copy and open: {time.monotonic() - started:.0f} s, {opened / 1e6:.0f} MB")
        if copied != [archive.rpartition("/")[2]]:
            raise StepFailed(f"the app asked to copy {copied or 'nothing'} first, not {archive}")
        if opened < size / 2:
            raise Unclear("the counter did not see the download, so it cannot prove anything")
        if name == "sftp":
            arc.enter(f"{server.address}/{MANY}", "many", "part0")
        started, before = time.monotonic(), received(run)
        line = app.finish(bench.copy_out(picked, into))
        again = received(run) - before
        notes.append(f"copy of {len(picked)}: {time.monotonic() - started:.0f} s, {again / 1e6:.0f} MB")
        run.world.put("phone", into, {file: bench.many[f"many/part0/{file}"] for file in picked} if name == "sftp" else part_of(bench.small, "docs"))
        copied_out(run, line, notes, f"copy out of {archive}")
        if again > size / 4:
            raise StepFailed("the app downloaded the archive again")


def big_archive(run, bench):
    """A large archive with a password, made by the app."""
    app, arc = run.app, bench.arc
    with run.step("A3-make", "Create a ZIP of about 300 MB with a password") as notes:
        put(run, "big/src", {"note.txt": b"A note for the test.\n"})
        run.phone.make_big(f"{WORK}/big/src/big.bin", 300)
        run.world.expected["phone"].update(only_new(run.world.expected["phone"], run.phone.tree(), "big/src/big.bin"))
        run.world.check("fixtures")
        bench.begin()
        bench.near.show("big/src")
        app.select(["big.bin", "note.txt"])
        title = arc.create("big.zip", PASSWORD, lambda: run.picture("archives-create", "The question Create archive, with the switch for a password on"))
        line = app.finish(title, seconds=900)
        adopt(run, "phone", "big/src/big.zip")
        run.world.check("create an archive")
        notes.append(line)
        status(line)


def status(line, wanted="Completed"):
    if line.split(" · ")[0] != wanted:
        raise StepFailed(f"the job ended with {line!r}, not {wanted!r}")


def need_big(run):
    there = run.world.part("phone", "big/src")
    if "big.zip" not in there:
        raise Unclear("there is no big.zip, because its step failed")
    return there["big.bin"]


def close_the_tab(run, bench):
    """A3."""
    app, arc, d = run.app, bench.arc, run.device
    with run.step("A3", "Close the tab during a large copy out of an archive with a password") as notes:
        value = need_big(run)
        bench.begin("out/tab")
        app.new_tab()
        tabs = app.tab_count(d.look())
        app.go_phone(f"{SHOWN_WORK}/big/src")
        arc.open(f"{SHOWN_WORK}/big/src/big.zip")
        arc.unlock("big.zip", "note.txt", PASSWORD)
        title = bench.copy_out(["big.bin"], "out/tab")
        app.page("Jobs")
        moving(run, title)
        app.drawer()
        close = re.compile(rf"Close tab {tabs}, big\.zip.*")
        d.seek(close)
        d.tap(d.last.matching(close.pattern)[0][0])
        d.pause(1)
        if d.look().matching(DRAWER):
            d.back()
        d.until(lambda screen: app.tab_count(screen) == tabs - 1, "one tab less")
        app.page("Jobs")
        if app.until_status(title, "").startswith("Completed"):
            raise Unclear("the job was over before the tab was closed")
        line = app.finish(title, seconds=900)
        run.world.put("phone", "out/tab", {"big.bin": value})
        copied_out(run, line, notes, "copy whose tab was closed")
        bench.tidy("out/tab")
        bench.tidy("big")              # this is the last step that needs it


def stop_with_password(run, bench):
    """A4."""
    app, arc, d = run.app, bench.arc, run.device
    with run.step("A4", "Force-stop a large copy out of an archive with a password, reopen: it goes on by itself, and asks for the password again when it reads the file") as notes:
        value = need_big(run)
        asked = []

        def nothing_half(when):
            there = run.phone.tree(f"{WORK}/out/stop")
            if wrong := not_whole({"big.bin": value}, there):
                raise StepFailed(f"{when}: " + "; ".join(wrong))

        def password():
            """A wrong password must be refused. It is tried at the first question after the force-stop."""
            arc.job_password("big.zip", *([] if asked else ["wrong"]), PASSWORD)
            asked.append(True)
            nothing_half("after the password")

        def copy():
            bench.near.show("big/src")
            arc.open(f"{SHOWN_WORK}/big/src/big.zip")
            return bench.copy_out(["big.bin"], "out/stop")

        def follow(title):
            def on(screen):
                if screen.has(JOB_ASKS) or (app.job(screen, title) or "").startswith(FINISHED):
                    return True
                app.to_jobs(screen)
                return None
            d.until(on, "the job to ask for the password, or to end", 900)
            if d.last.has(JOB_ASKS):
                password()
                app.page("Jobs")
            return app.finish(title, seconds=900)
        bench.begin("out/stop")
        title = copy()
        arc.job_password("big.zip", PASSWORD)
        app.page("Jobs")
        moving(run, title)
        run.phone.force_stop()
        nothing_half("after the force-stop")
        app.start(asks=r"Password for big\.zip|Tabs \(\d+\)")
        line = follow(title)
        notes.append(f"the job {'asked' if asked else 'did not ask'} for the password again")
        if left := whole_or_named(run, line, "out/stop", value, notes):
            app.clear_jobs()
            title = copy()
            if whole_or_named(run, follow(title), "out/stop", value, notes, known=left):
                raise StepFailed("the second copy did not complete either")
            remove_left(run, "out/stop", left)
        if not asked:
            raise StepFailed("the job got the file without the password")
        run.world.put("phone", "out/stop", {"big.bin": value})
        run.world.check("copy after a force-stop")
        bench.tidy("out/stop")


def count(run, place, folder):
    """How many finished files are in a folder of the runner."""
    if place == "phone":
        words = run.phone.shell(f"find {quote(f'{WORK}/{folder}')} -type f ! -name '.fx-*' 2>/dev/null | wc -l", check=False)
    else:
        words = run.checker.ssh(f"find {quote(f'/check/{run.servers[place].key}/phone-test/auto/{folder}')} -type f ! -name '.fx-*' 2>/dev/null | wc -l", check=False)
    if not words.strip().isdigit():
        raise Unclear("cannot count the files")
    return int(words)


def pause_after(run, title, place, folder, files, total, stop=False):
    """Pause or force-stop a job once it has finished [files] files in [folder]. Gives how many there are then."""
    app, d = run.app, run.device
    app.page("Jobs")
    end = d.clock() + 900
    while (now := count(run, place, folder)) < files:
        line = app.job(d.look(), title)
        if line and not line.startswith(("Running", "Queued")):
            raise Unclear(f"the job was not running: {line}")
        if d.clock() > end:
            raise Unclear("the job wrote nothing in 15 minutes")
        d.pause(0.3)
    if stop:
        run.phone.force_stop()
    else:
        d.tap("Pause", which=0)
        app.until_status(title, "Paused")
    now = count(run, place, folder)
    if now >= total:
        raise Unclear("the job was over before it could be stopped in the middle")
    d.pause(5)
    if count(run, place, folder) != now:
        raise StepFailed("the stopped job went on")
    return now


def keep_whole(run, bench, title, notes, folder, must_stop=None):
    """A resumed copy of many.zip that may finish or stop. What is there must be whole, and the job must say why it stopped.

    With [must_stop], a pattern, it must not finish, and its words must match.
    """
    line, words = bench.arc.ending(title)
    there = run.phone.tree(f"{WORK}/{folder}")
    said = [each.replace("\n", " ") for each in words if not each.startswith(("Done", "Tap for"))]
    notes += [line, *said[:3], f"{sum(value != DIR for value in there.values())} files are there"]
    if wrong := not_whole(bench.many, there):
        raise StepFailed("; ".join(wrong[:20]))
    run.world.put("phone", folder, {path: value for path, value in there.items() if path in bench.many})
    run.world.check("a job that may stop")
    if line.split(" · ")[0] == "Completed":
        if must_stop:
            raise StepFailed("the job ended as if nothing had happened")
        if there != bench.many:
            raise StepFailed("the job says Completed, but files are missing")
    elif not said or must_stop and not any(re.search(must_stop, each, re.I) for each in said):
        raise StepFailed("the job does not say clearly why it stopped")


def clear_while_paused(run, bench):
    """A5."""
    app, arc, d = run.app, bench.arc, run.device
    server = run.servers["sftp"]
    with run.step("A5", "Pause a copy out of a ZIP on SFTP, clear the archive copies, Resume") as notes:
        bench.begin()
        put(run, "out/clear", {})
        bench.near.show("out/clear")
        app.tab(2)
        app.open_connection(connection("sftp"), server)
        arc.open(f"{server.address}/{MANY}", seconds=1800)
        title = bench.copy_out(["many/"], "out/clear")
        notes.append(f"paused after {pause_after(run, title, 'phone', 'out/clear', 3, bench.total)} files")
        answer = arc.clear_copies()
        notes.append(answer)
        app.page("Jobs")
        d.tap("Resume", which=0)
        keep_whole(run, bench, title, notes, "out/clear")
        bench.tidy("out/clear")


def changed_archive(run, bench):
    """A6."""
    app, arc, d = run.app, bench.arc, run.device
    far = bench.far("sftp")
    with run.step("A6", "Replace a ZIP on SFTP in the middle of a copy out of it") as notes:
        server_copy(run, MANY, "auto/arch/swap.zip")
        adopt(run, "sftp", "arch/swap.zip")
        bench.begin()
        put(run, "out/swap", {})
        bench.near.show("out/swap")
        far.show("arch")
        arc.open(far.address("arch/swap.zip"), seconds=1800)
        title = bench.copy_out(["many/"], "out/swap")
        notes.append(f"replaced after {pause_after(run, title, 'phone', 'out/swap', 3, bench.total)} files")
        python(run, ZIP_OTHER, f"{SFTP_HOME}/auto/arch/swap.zip")
        now = run.server_tree("sftp")["arch/swap.zip"]
        if now == run.world.part("sftp", "arch")["swap.zip"]:
            raise Unclear("the archive on the server was not replaced")
        run.world.put("sftp", "arch", {"swap.zip": now})
        run.world.actual["sftp"]["arch/swap.zip"] = now       # by the runner, so not a loss
        app.page("Jobs")
        d.tap("Resume", which=0)
        keep_whole(run, bench, title, notes, "out/swap", "changed|open the archive again")
        bench.tidy("out/swap")


def server_copy(run, path, target):
    if not target.startswith("auto/"):
        raise Unclear(f"the runner must not write to {target}")
    folder = f"{SFTP_HOME}/{target}".rpartition("/")[0]
    run.checker.ssh(f"mkdir -p {quote(folder)} && cp {quote(f'{SFTP_HOME}/{path}')} {quote(f'{SFTP_HOME}/{target}')}")
    run.world.put("sftp", target.removeprefix("auto/").rpartition("/")[0], {})


def inside(run, bench):
    """A7."""
    app, arc, d = run.app, bench.arc, run.device
    server = run.servers["sftp"]
    with run.step("A7", "In a ZIP with a password on SFTP: Details, SHA-256 of a file, and what More offers") as notes:
        app.clear_jobs()
        app.tab(2)
        app.open_connection(connection("sftp"), server)
        app.enter(server.address, "arch")
        arc.open(f"{server.address}/arch/locked.zip", seconds=300)
        arc.details("f16.bin")
        if not d.last.containing("locked.zip!/f16.bin"):
            raise StepFailed("Details does not show the file's address in the archive")
        run.picture("archives-details", "Details of a file inside a ZIP archive")
        d.seek("SHA-256 checksum")
        d.tap("SHA-256 checksum")
        arc.job_password("locked.zip", PASSWORD)
        line = app.finish('SHA-256 of "f16.bin"')
        results = app.results()
        judge(line, notes)
        if not any(bench.small["f16.bin"] in each for each in results):
            raise StepFailed("the job shows another SHA-256: " + " / ".join(results))
        app.page("Explore")
        app.select(["f16.bin"])
        d.tap("More", which=-1)
        d.wait("Select all")
        offered = d.last.has("Create archive…")
        notes.append(f"Create archive is {'offered' if offered else 'not offered'} inside an archive")
        d.back()


# B. Extract and create

def on_a_server(run, bench, name):
    """B1 and B2, and the first half of B8."""
    far = bench.far(name)
    with run.step(f"B1-{name}-in", f"Put the archives on {name}") as notes:
        if name == "sftp":            # where the runner can write itself
            for key in ("small.zip", "links.tar"):
                server_write(run, f"auto/arch/{key}", bench.raw[key])
            run.world.put(name, "arch", hashes({key: bench.raw[key] for key in ("small.zip", "links.tar")}))
            run.world.check("fixtures")
            return extract_and_create(run, bench, name)
        put(run, f"in/{name}/arch", {key: bench.raw[key] for key in ("small.zip", "links.tar")})
        far.show_on_server_root()
        line = transfer(run, bench.near, f"in/{name}", ["arch/"], Root(far), "")
        run.world.put(name, "arch", hashes({key: bench.raw[key] for key in ("small.zip", "links.tar")}))
        world_check_first(run, line, notes, 0, "copy the archives")
    extract_and_create(run, bench, name)
    return None


def extract_and_create(run, bench, name):
    app, arc, far, d = run.app, bench.arc, bench.far(name), run.device
    with run.step(f"B1-{name}-extract", f"Extract a ZIP on {name} into a new folder, which then shows by itself") as notes:
        app.clear_jobs()
        far.now = None
        far.show("arch")
        shot = (lambda: run.picture("archives-extract", "The question Extract for small.zip")) if name == "webdav" else None
        started = time.monotonic()
        line = app.finish(arc.extract("small.zip", "small", picture=shot), seconds=1200)
        notes.append(f"{time.monotonic() - started:.0f} s")
        run.world.put(name, "arch/small", bench.small)
        extracted(run, line, notes, len(bench.small), "extract small.zip")
        app.page("Explore")
        d.wait("small/", 20)          # without Refresh
    if name == "smb":
        return                        # creating reads and writes as copying does, so the others are enough
    with run.step(f"B1-{name}-create", f"Create a ZIP of a folder on {name}, which then shows by itself") as notes:
        app.clear_jobs()
        app.select(["small/"])
        line = app.finish(arc.create("made.zip"), seconds=1200)
        adopt(run, name, "arch/made.zip")
        run.world.check("create an archive")
        notes.append(line)
        status(line)
        made = zip_tree(base64.b64decode(run.checker.ssh(f"base64 /check/{run.servers[name].key}/phone-test/auto/arch/made.zip", again=True)))
        if made != {"small": DIR, **{f"small/{path}": value for path, value in bench.small.items()}}:
            raise StepFailed("the new archive does not hold the files of the folder")
        app.page("Explore")
        d.wait("made.zip", 20)


class Root(Side):
    """The folder phone-test/auto itself as a destination."""

    def __init__(self, side):
        super().__init__(side.run, side.tab, side.place, side.base)

    def address(self, folder):
        return self.base

    def show(self, folder):
        self.show_on_server_root()


def extracted(run, line, notes, members, what, skipped=0, failed=0):
    """The files first, then the job's words."""
    run.world.check(what)
    results = run.app.results()
    notes += [line, *(each.replace("\n", " ") for each in results[-3:])]
    status(line, "Completed with problems" if failed else "Completed")
    if wrong := summary_problems(results, members, skipped, failed):
        raise StepFailed("; ".join(wrong))
    return results


def links(run, bench):
    """B3."""
    app, arc = run.app, bench.arc
    tree, soft = tar_tree(bench.raw["links.tar"])
    for name in ("phone", "webdav"):
        with run.step(f"B3-{name}", f"Extract a TAR with links on {name}: the hard link becomes a file, the other one is named as left out") as notes:
            app.clear_jobs()
            (bench.near if name == "phone" else bench.far(name)).show("arch")
            line = app.finish(arc.extract("links.tar", "links"))
            run.world.put(name, "arch/links", tree)
            results = extracted(run, line, notes, len(tree), "extract links.tar", failed=len(soft))
            for link in soft:
                if not any(each.startswith(f"Failed  {link}") for each in results):
                    raise StepFailed(f"the job does not name {link}")


def picker_folder(run, bench):
    """The parts of A1 and B4 in a folder that Android's folder picker gave to the app."""
    app, arc, d = run.app, bench.arc, run.device
    five = {f"five/{number}.txt": f"File {number} of five.\n".encode() * 50 for number in range(1, 6)}
    with run.step("A1-picker", "Copy out of a ZIP in a folder added with Android's folder picker") as notes:
        put(run, "picked", {"small.zip": bench.raw["small.zip"], "five.zip": make_zip(five)})
        bench.begin("out/picked")
        app.tab(1)
        add_folder(run, "picked")
        copied = arc.open("/picked/small.zip")
        notes.append(f"copied first: {', '.join(copied) or 'nothing'}")
        line = app.finish(bench.copy_out(["docs/"], "out/picked"))
        run.world.put("phone", "out/picked", part_of(bench.small, "docs"))
        copied_out(run, line, notes, "copy out of small.zip in the picked folder")
    with run.step("B4", "Extract a ZIP of 5 files in that folder") as notes:
        app.clear_jobs()
        app.tab(1)
        d.tap("Top of the archive · tap to show it in its folder")
        d.wait("five.zip")
        started = time.monotonic()
        line = app.finish(arc.extract("five.zip", "new"))
        notes.append(f"{time.monotonic() - started:.0f} s")
        run.world.put("phone", "picked/new", with_folders(hashes(five)))
        extracted(run, line, notes, len(five), "extract in the picked folder")
    with run.step("B4-revoke", "Take the folder away from the app again"):
        app.page("Explore")
        remove_folder(run, "picked")


def add_folder(run, folder):
    """Give the app the runner's [folder] with Android's folder picker. The active tab then shows it."""
    d, path = run.device, f"{WORK}/{folder}"[len("/sdcard/"):]
    use = r"(?i)use this folder"
    run.app.settings("Storage access")
    d.seek("Add document folder…")
    d.tap("Add document folder…", leaves=True)
    d.until(lambda screen: screen.has("Show roots") or screen.matching(use), "Android's folder picker")
    model = run.phone.shell("getprop ro.product.model").strip()
    if d.last.has("Show roots") or not d.last.has(model):       # it can open at the phone's own storage by itself, without this button
        d.tap("Show roots", leaves=True)
        d.tap(model, which=-1, leaves=True)
    for part in path.split("/"):
        d.seek(part)
        d.tap(part, which=0, leaves=True)
        d.pause(1)
    d.tap(d.until(lambda screen: screen.matching(use), "the button for this folder")[0][0], leaves=True)
    d.tap(d.until(lambda screen: screen.matching(r"(?i)allow"), "Android's question")[0][0], leaves=True)
    d.until(lambda screen: Archives.located(screen, f"/{folder}"), "the added folder", 30)


def remove_folder(run, folder):
    d = run.device
    run.app.settings("Storage access")
    label = f"primary:{WORK}/{folder}".replace("/sdcard/", "", 1)
    d.seek(label)
    row = d.last.find(label)
    button = min(d.last.all("Revoke"), key=lambda node: abs(node.middle[1] - row.middle[1]))
    d.press_at(*button.middle)
    d.until(lambda screen: screen.containing(f'Revoke access to "{label}"?'), "the question")
    d.pause(1)
    d.tap("Revoke", which=-1)
    d.until(lambda screen: not screen.has(label), "the folder to go away")
    run.app.to_files()


def onto_existing(run, bench):
    """B6."""
    app, arc = run.app, bench.arc
    files = {f"part{number}.txt": f"File {number} of the archive.\n".encode() * 40 for number in range(1, 7)}
    with run.step("B6-first", "Extract a ZIP directly into its folder") as notes:
        put(run, "twice", {"twice.zip": make_zip(files)})
        app.clear_jobs()
        bench.near.show("twice")
        line = app.finish(arc.extract("twice.zip"))
        run.world.put("phone", "twice", hashes(files))
        extracted(run, line, notes, 6, "extract directly")
    with run.step("B6", "Extract it again: Replace, Keep both, Skip, then Replace for all") as notes:
        # Other contents, so that each answer can be seen in the files.
        put(run, "twice", {name: b"Changed on the phone: " + name.encode() for name in files})
        run.world.actual["phone"].update({f"twice/{name}": value for name, value in run.world.part("phone", "twice").items()})
        app.clear_jobs()
        title = arc.extract("twice.zip")
        app.destination = f"{SHOWN_WORK}/twice"
        line = app.finish(title, in_turn("Replace", "Keep both", "Skip", "Replace"))
        given, rest = answers_of(app, f"{SHOWN_WORK}/twice")
        notes.append(", ".join(f"{path}: {choice}" for path, choice in given.items()))
        if list(given.values()) != ["Replace", "Keep both", "Skip", "Replace"] or rest != "Replace":
            raise StepFailed("the four questions did not come as expected")
        result, skipped = after_transfer(run.world.part("phone", "twice"), hashes(files), given, rest)
        run.world.put("phone", "twice", result)
        extracted(run, line, notes, 6 - skipped, "extract again", skipped=skipped)


def stop_an_extraction(run, bench):
    """B7, and the second half of B8."""
    app, arc, d, far = run.app, bench.arc, run.device, bench.far("sftp")
    source = random.Random("long")
    files = {f"long{number:02}.bin": source.randbytes(2_000_000) for number in range(24)}
    with run.step("B7-pause", "Pause an extraction on SFTP and clear the archive copies: the one it needs stays") as notes:
        server_write(run, "auto/arch/long.zip", make_zip(files))
        adopt(run, "sftp", "arch/long.zip")
        app.clear_jobs()
        far.show("arch")
        title = arc.extract("long.zip", "long")
        notes.append(f"paused after {pause_after(run, title, 'sftp', 'arch/long', 2, 24)} files")
        notes.append(arc.clear_copies())
        app.page("Jobs")
        d.tap("Resume", which=0)
    with run.step("B7", "Force-stop the extraction, reopen: it goes on by itself, and every file is right and there once") as notes:
        done = count(run, "sftp", "arch/long")
        notes.append(f"force-stop after {pause_after(run, title, 'sftp', 'arch/long', done + 2, 24, stop=True)} files")
        line = goes_on(run, title, notes, 1800)
        run.world.put("sftp", "arch/long", hashes(files))
        extracted(run, line, notes, len(files), "extract after a pause and a force-stop")


def many_files(run, bench, limit=15 * 60, look=60):
    """B5."""
    app, arc, d, far = run.app, bench.arc, run.device, bench.far("sftp")
    with run.step("B5", f"Extract {PART_FILES} files on SFTP, timed; over 15 minutes it is paused and cancelled") as notes:
        run.checker.ssh(f"mkdir -p {quote(f'{SFTP_HOME}/auto/arch')}")
        run.world.put("sftp", "arch", {})
        python(run, ZIP_PART, f"{SFTP_HOME}/{MANY}", f"{SFTP_HOME}/auto/arch/{PART}", str(PART_FILES))
        adopt(run, "sftp", f"arch/{PART}")
        files = server_zip(run, f"{SFTP_HOME}/auto/arch/{PART}")
        total = sum(value != DIR for value in files.values())
        if total != PART_FILES:
            raise Unclear(f"{PART} has {total} files, not {PART_FILES}")
        app.clear_jobs()
        far.show("arch")
        title = arc.extract(PART, "many-out")
        started, shown, counts = d.clock(), 0, []
        app.page("Jobs")
        while True:
            line, spent = app.job(d.look(), title), d.clock() - started
            if line and line.startswith(("Completed", "Failed", "Cancelled")):
                break
            if spent >= shown:
                counts.append(f"{spent / 60:.0f} min: {count(run, 'sftp', 'arch/many-out')}")
                shown += look
            if spent > limit:
                d.tap("Pause", which=0)
                app.until_status(title, "Paused")
                notes.append(", ".join(counts))
                now = count(run, "sftp", "arch/many-out")
                arc.cancel(title)
                raise StepFailed(f"{now} of {total} files after {spent / 60:.0f} minutes; paused and cancelled")
            d.pause(2)
        notes.append(f"{spent:.0f} s; " + ", ".join(counts))
        run.world.put("sftp", "arch/many-out", files)
        extracted(run, line, notes, total, f"extract {PART}")


def archives(run):
    names, bench = ("sftp", "smb", "webdav"), Bench(run)
    with run.step("A-start", "The connections, a folder on each server, and the archives") as notes:
        ensure(run, *names)
        for name in names:
            server_folder(run, name)
        run.watch(*names)
        prepare(run, bench)
        bench.many = server_zip(run, f"{SFTP_HOME}/{MANY}")
        bench.total = sum(value != DIR for value in bench.many.values())
        notes.append(f"{MANY}: {bench.total} files")
        for name in ("smb", "webdav"):
            if run.checker.hash(run.servers[name], MANY) != run.checker.hash(run.servers["sftp"], MANY):
                raise Unclear(f"{MANY} on {name} is another file")
        run.world.check("fixtures")
    run.part(lambda: big_archive(run, bench), "A3-make", "A3", "A4")      # the other two use its archive
    for act, *steps in ((stop_with_password, "A4"), (from_the_phone, "A1-small", "A1-locked-*", "A1-7z", "A1-nested"),
                        (picker_folder, "A1-picker", "B4*"), (close_the_tab, "A3")):
        run.part(lambda act=act: act(run, bench), *steps)
    for name in ("smb", "webdav", "sftp"):        # the copy of the large one stays for A5
        run.part(lambda name=name: from_a_server(run, bench, name), f"A2-{name}")
    # First the archives come to each server with the app. The steps after it use its folder.
    for name in ("webdav", "smb", "sftp"):
        run.part(lambda name=name: on_a_server(run, bench, name), f"B1-{name}-*", *(["B3-*"] if name == "webdav" else []))
    for act, *steps in ((clear_while_paused, "A5"), (changed_archive, "A6"), (inside, "A7"), (links, "B3-*"), (onto_existing, "B6*"),
                        (stop_an_extraction, "B7*"), (many_files, "B5")):
        run.part(lambda act=act: act(run, bench), *steps)
