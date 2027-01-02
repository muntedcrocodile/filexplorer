# SPDX-License-Identifier: AGPL-3.0-or-later
"""Shows that the checks work: a good app passes every step, and for each fault the right step fails.

Uses the stand-in of fake_app.py. It proves the runner's checks, and says nothing about the real app.
"""
import base64
import contextlib
import fnmatch
import hashlib
import io
import json
import os
import random
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import zipfile
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import frame
import pictures
import run as runner
import steps_large
import steps_restart
import steps_restart_cut
import steps_thumbnails
from app import App
from checks import Unclear
from datacopy import SAFE, UNSAFE
from stand_in.app import SUGGESTION, Clock, FakeApp
from stand_in.archives import lock
from stand_in.phone import OTHERS, quick_tree
from stand_in.places import LOCAL
from faults import FAULTS, FINE
from frame import Run
from painted import crop
from phone import WORK, Phone, Refused, check_command, check_write
from report import FAIL, PASS, UNCLEAR, Report
from screen import Device, Node, Screen, ScreenError
from servers import Checker, servers
from steps_archives import server_write
from steps_lan import NO_ANSWER, Target
from steps_restore import NEEDED, bookmark_rows, read_expected

HELPERS = Path(__file__).resolve().parents[1]
PACKAGE = "dev.muntedcrocodile.filexplorer"
LAN = "192.0.2.7"
ALIEN = f"Copy 7 items → {LOCAL}/Documents"        # a job that is not the runner's
steps_thumbnails.MANY = 1500      # the stand-in reads the folder again for every look
# The sections that are played before another one, on the same phone
BEFORE = {second: (first,) for second, (first, *_) in runner.PAIRS.items()} | {"restart-after": ("restart-before", "restart-last")}
# What was on the phone before the run, below the work folder. The run must stop, and leave it there.
THERE = {"an earlier run left its folder": "load/client_key", "an earlier data copy is still on the phone": "appdata/appdata.tar"}
# Small numbers for the large files. The stand-in reads and compares every byte at each look.
steps_restart.LARGE = {"copy": 900_000, "replace": 900_000, "move": 30_000, "upload": 900_000}
steps_restart_cut.SIZES = {"paused": 200, "running": 200}
steps_large.FILES, steps_large.FOLDERS, steps_large.GIB = 600, 20, 1 << 20
LIMIT = 900                       # seconds of real time for one fault; far more than it needs, because the machine may be busy


class FakePhone(Phone):
    def __init__(self, app, pause):
        super().__init__("FAKE", PACKAGE, pause)
        self.app = app

    def adb(self, *args, stdin=None, timeout=60):
        check_command(args)
        if args[0] == "get-state":
            return 0, "device"
        if args[0] == "pull":
            data = (self.app.root / args[1].lstrip("/")).read_bytes()
            Path(args[2]).write_bytes(data + b" " if args[1].endswith(".tar") and self.app.bad("the data copy changes on its way") else data)
            return 0, ""
        return self.app.shell(args[-1], stdin)

    def make_big(self, path, megabytes):
        super().make_big(path, 3 if megabytes <= 150 else 10)


class FakeChecker(Checker):
    def __init__(self, bundle, port, app, quick):
        super().__init__(bundle, port)
        self.app, self.root, self.quick = app, app.root, quick

    def ssh(self, command, timeout=120, check=True, stdin=None, again=False):
        if self.app.gone():
            raise Unclear("ssh ended with 255: Connection closed")
        if self.app.stalled or self.app.away:
            raise Unclear("ssh ended with 255: it uses the same route as the app")
        command = command.replace("/check/", f"{self.root}/check/").replace("/data/phone-test", f"{self.root}/check/ssh/phone-test")
        if self.quick and (tree := quick_tree(command)):
            return tree
        done = subprocess.run(["sh", "-c", command], input=stdin or b"", capture_output=True, check=False)
        if check and done.returncode:
            raise Unclear(f"ssh ended with {done.returncode}")
        return done.stdout.decode()


    def make_big(self, path, megabytes):
        super().make_big(path, 3)

    def make_auto(self, name, server, password):
        place = self.root / "check" / server.key / "phone-test/auto"
        if name != "smb":
            place.mkdir(exist_ok=True)
        return place.is_dir()

    def clean(self, name, server, password, folder="auto"):
        """The servers' own programs are not there, so the stand-in deletes the folder itself. On SMB the app has to do it."""
        if name == "smb" and self.exists(server, folder):
            return False
        place = self.root / "check" / server.key / "phone-test"
        shutil.rmtree(place / folder, ignore_errors=True)
        if self.app.leaves:           # after the first folder
            self.app.gone = lambda: True
        if self.app.bad("the clean-up takes a neighbour"):
            (place / "in/keep.txt").unlink(missing_ok=True)
        return True


class FakeDevice(Device):
    def __init__(self, app, clock, phone, folder, redact):
        super().__init__("agent-device", phone, PACKAGE, folder, redact, clock.pause, clock)
        self.app = app

    def run(self, *args, stdin=None, check=True, timeout=90):
        output = self.app.command(*args, stdin=stdin)
        if args[0] == "press" and check and self.app.escaped:
            raise ScreenError("agent-device press failed: the tap left the app")
        return output


class FakeRun(Run):
    fault, goes_on = None, False

    def part(self, act, *steps):
        """After the first failure one more restart shows whether files were lost. The other parts prove nothing."""
        if self.fault and not self.goes_on and any(step["result"] == FAIL for step in self.report.steps):
            if self.unsettled:
                super().part(lambda: None, "*")
            return
        before = len(self.report.steps)
        super().part(act, *steps)
        played = [step["step"] for step in self.report.steps[before:] if not step["step"].startswith("restart-")]
        if strange := [step for step in played if not any(fnmatch.fnmatchcase(step, pattern) for pattern in steps)]:
            self.report.add("names", "Every step can be asked for by its name", UNCLEAR, ", ".join(strange))

    def stall_at(self, command, act):
        """The real command looks once after each move of the stand-in."""
        app = self.phone.app
        command = command.replace("/check/", f"{app.root}/check/").replace("; done; echo over", "; break; done; echo over")
        act()
        for _ in range(100):
            done = subprocess.run(["sh", "-c", command], capture_output=True, check=False).stdout.split()
            if done not in ([b"ready", b"seen"], [b"ready", b"over"]):
                raise Unclear(f"cannot watch the folder on the server: {done}")
            if done[1] == b"seen":
                app.stalled = True
                return True
            app.tick()
        return False

    def helper(self, script, *args, timeout=180, folder=None):
        if (script, *args[:1]) in self.phone.app.no_helper:
            raise Unclear(f"{script} failed")
        if script in ("remote-route-down.sh", "remote-route-up.sh") and not folder:
            self.phone.app.route(script == "remote-route-up.sh")
        if folder:
            self.phone.app.tidied.add((script, *args))      # what an earlier run had left
            if problem := self.phone.app.cannot_undo.get((script, *args)):
                raise Unclear(problem)
        if script == "logcat.sh":
            words = {"a crash line in the log": f"AndroidRuntime: Process: {PACKAGE}, PID: 1",
                     "a missing key store in the log": "FXRemote: BKS not found"}.get(self.fault, "quiet")
            if args[1] == "lan":
                words += f"\nFXRemote: connecting to {LAN}"
            if args[0] == "start":
                (self.folder / f"logcat-{args[1]}.log").write_text(words + "\n")
            else:
                (self.folder / f"crash-buffer-{args[1]}.log").write_text("")
                if self.phone.app.bad("the address stays in a log"):
                    (self.folder / f"logcat-{args[1]}.log").chmod(0o400)
        elif script == "remote-route-stall.sh":
            self.phone.app.stalled = args[0] == "start"
        elif script == "remote-route-down.sh" and self.phone.app.bad("the route does not go down"):
            (self.folder / "remote-route").mkdir(exist_ok=True)
            (self.folder / "remote-route/reversed-ports").write_text("22224\n")
            raise Unclear("some reverse entries may still be on the phone")
        elif script == "crash-scan.sh":
            os.environ.update(EVIDENCE_DIR=str(self.folder), ANDROID_SERIAL="FAKE", FX_PACKAGE=PACKAGE)
            return super().helper(script, *args)        # the real one, on the log above
        elif script == "app-state.sh" and args[0] == "snapshot":
            state = {"uid": 10001, "versionCode": self.phone.app.version[1], "firstInstallTime": self.phone.app.installed, "dataDir": "/data/app",
                     "signer": "abc", "notifications": "true", "allFilesAccess": "allow"}
            (self.folder / f"app-state-{args[1]}.txt").write_text("".join(f"{name}={value}\n" for name, value in state.items()))
        elif script == "app-state.sh":
            os.environ.update(EVIDENCE_DIR=str(self.folder), ANDROID_SERIAL="FAKE", FX_PACKAGE=PACKAGE)
            return super().helper(script, *args)        # the real comparison
        elif script == "identity.sh":
            name, code = self.phone.app.version
            debuggable = "yes" if self.phone.app.bad("the build is debuggable") else "no"
            given = "" if self.phone.app.bad("no APK is given") else f"apk sha256: {('1' if self.phone.app.bad('another APK is installed') else '0') * 64}\n"
            (self.folder / "identity-auto.txt").write_text(f"versionCode={code}\nversionName={name}\nsignatures=PackageSignatures{{x}}\n"
                                                           f"debuggable: {debuggable}\ninstalled base.apk sha256: {self.phone.app.apk * 64}\n{given}")
        return "PASS"


def fixtures(root, everything):
    """Small copies of the test servers and the phone's storage."""
    files = {"hello-phone.txt": b"Hello from the server.\n", "in/keep.txt": b"keep"}
    for name, server in everything.items():
        own = dict(files)
        if name == "sftp":
            own |= {"stall-src/big.bin": os.urandom(3_000_000), "linktest/target.txt": b"target", "linktest/photo\u202egpj.apk": b"apk"}
        for path, data in own.items():
            place = root / "check" / server.key / "phone-test" / path
            place.parent.mkdir(parents=True, exist_ok=True)
            place.write_bytes(data)
            place.chmod(0o644)
    archives(root)
    (root / "check/ssh/phone-test/linktest/link.txt").symlink_to("target.txt")
    (root / "sdcard/FileXplorerFixtures").mkdir(parents=True)
    (root / "sdcard/FileXplorerFixtures/other.txt").write_bytes(b"other")


def archives(root):
    """The test archives, on the three servers that have them."""
    first = root / "check/ssh/phone-test"
    (first / "arch").mkdir()
    small = {"f16.bin": 3000, "f12.bin": 2000, "docs/": 0, "docs/f09.bin": 900, "docs/f05.bin": 800, "docs/deep/": 0, "docs/deep/f10.bin": 700}
    for name in ("small.zip", "locked.zip"):
        with zipfile.ZipFile(first / "arch" / name, "w") as made:
            for path, size in small.items():
                made.writestr(path, random.Random(path).randbytes(size))
    lock(first / "arch/locked.zip", "test1234")
    with zipfile.ZipFile(first / "arch/outer.zip", "w") as made:
        for name in ("small.zip", "locked.zip"):
            made.write(first / "arch" / name, name)
    with tarfile.open(first / "arch/links.tar", "w") as made:
        for name, kind in (("one.txt", tarfile.REGTYPE), ("hard.txt", tarfile.LNKTYPE), ("soft.txt", tarfile.SYMTYPE), ("two.txt", tarfile.REGTYPE)):
            info = tarfile.TarInfo(name)
            info.type, info.linkname = kind, "" if kind == tarfile.REGTYPE else "one.txt"
            data = name.encode() if kind == tarfile.REGTYPE else b""
            info.size = len(data)
            made.addfile(info, io.BytesIO(data))
    with zipfile.ZipFile(first / "many.zip", "w") as made:
        for number in range(60):
            made.writestr(f"many/part{number // 15}/file{number:03}.bin", random.Random(number).randbytes(500))
    (first / "types").mkdir()
    for name in ("Soft chime.wav", "Trail guide.pdf", "big-noise.png", "broken.jpg", "broken.mp4", "clip.mp4", "sample.txt"):
        (first / "types" / name).write_bytes(name.encode())
    (first / "thumbs").mkdir()
    for name in ("Harbour lights.jpg", "Coral waves.webp", "Soft confetti.gif", "Mountain portrait.jpg", "Leaf badge.png"):
        (first / "thumbs" / name).write_bytes(name.encode())
    (first / "pics200").mkdir()
    for number in range(1, 201):
        (first / f"pics200/p{number:03}.jpg").write_bytes(b"jpg%d" % number)
    for key in ("smb", "webdav"):
        shutil.copytree(first / "thumbs", root / "check" / key / "phone-test/thumbs")
        shutil.copytree(first / "types", root / "check" / key / "phone-test/types")
        shutil.copytree(first / "arch", root / "check" / key / "phone-test/arch")
        shutil.copy(first / "many.zip", root / "check" / key / "phone-test/many.zip")


def bundle(folder, ports):
    folder.mkdir()
    key = os.urandom(51)
    (folder / "known_hosts").write_text("".join(f"[127.0.0.1]:{port} ssh-ed25519 {base64.b64encode(key).decode()}\n" for port in ports.values()))
    for name, text in (("password", "pw-secret"), ("key-passphrase", "phrase-secret"), ("client_key", "key-secret"),
                       ("client_key_encrypted", "locked-key"), ("ca.crt", "authority")):
        (folder / name).write_text(text)
    return "SHA256:" + base64.b64encode(hashlib.sha256(key).digest()).decode().rstrip("=")


class Played:
    """One run that is over: its folder, its report, and what each step gave."""
    def __init__(self, folder, report):
        self.folder, self.report, self.facts, self.verdict = folder, report, report.facts, report.verdict
        self.names = [step["step"] for step in report.steps]
        self.results = {step["step"]: step["result"] for step in report.steps}
        self.not_passed = [f"{step['step']}: {step['result']}: {step['note'][:300]}" for step in report.steps if step["result"] != PASS]

    def note(self, name):
        return next(step["note"] for step in self.report.steps if step["step"] == name)


def not_ours(*_, **__):
    raise ScreenError("another session holds the phone")


class Stage:
    """The stand-in with its servers in a temporary folder. Runs are played against it one after the other."""
    def __init__(self, folder):
        self.folder, self.root, self.keys, self.wrong = folder, folder / "world", folder / "bundle", []
        self.servers = servers(runner.PORTS)
        fixtures(self.root, self.servers)
        self.app = FakeApp(self.root, self.servers, {bundle(self.keys, runner.PORTS)})
        self.app.lan, self.app.lan_answer = Target(LAN, 22), "text"
        self.work, self.other = self.root / "sdcard" / WORK.removeprefix("/sdcard/"), self.root / "sdcard/FileXplorerFixtures/other.txt"

    def expect(self, what, right):
        if not right:
            self.wrong.append(what)

    def passes(self, what, played):
        self.expect(f"{what}: {played.not_passed}", played.verdict == PASS)

    def left(self):
        """The files and folders of the runner that are there."""
        return sorted(str(path.relative_to(self.root)) for path in self.root.rglob("*") if "auto" in path.parts)

    def run(self, name, sections, fault=None, clean=False, before=None, cut=None, stop=None, gone=None, short=False, goes_on=False, held=False, apk="0", **parsed):
        folder, app = self.folder / name, self.app
        (folder / "pictures").mkdir(parents=True)
        app.fault, app.used, app.count, app.apk = fault, set(), 0, apk
        clock, app.busy, app.gone, app.leaves = Clock(app), 0.0, lambda: False, False
        secrets, lan = {"password": "pw-secret", "passphrase": "phrase-secret"}, app.lan if sections == "lan" else None
        redact = runner.redactor(secrets, lan.private if lan else [])
        phone = FakePhone(app, clock.pause)
        device = FakeDevice(app, clock, phone, folder / "pictures", redact)
        fake = FakeRun(phone=phone, device=device, app=App(device, secrets), servers=self.servers, ports=runner.PORTS,
                       checker=FakeChecker(self.keys, runner.PORTS["SSH"], app, bool(fault)), report=Report(folder, redact), folder=folder,
                       helpers=HELPERS, bundle=self.keys, required_tests=runner.REQUIRED, before=before)
        fake.fault, fake.lan, fake.restored, fake.short, fake.goes_on = fault, lan, self.folder / "restored.json", short, goes_on
        for prepare, given in ((cut_at, cut and [cut]), (stop_at, stop and [stop]), (gone_at, gone)):
            if given:
                prepare(fake, *given)
        if held:
            device.run = not_ours
        with contextlib.suppress(Cut):
            runner.play(fake, SimpleNamespace(apk=None, clean=clean, keep=False, **parsed), [each for each in sections.split(",") if each])
        for each in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(each, signal.SIG_DFL)      # the runner's teardown ignores them
        return Played(folder, fake.report)


@contextlib.contextmanager
def stage():
    """A new stand-in. What its runs print is in its [said]."""
    with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()) as said, contextlib.redirect_stderr(io.StringIO()):
        made = Stage(Path(temporary))
        made.said = said
        yield made


def play(at, sections, fault=None, clean=False, short=False):
    """One whole run, with the run before it when the section needs one. Gives what was played, and everything that was written."""
    app, before = at.app, None
    if clean:
        at.work.mkdir(parents=True)
        (at.work / "old.txt").write_text("old")
    failed_before = clean and not set(sections.split(",")) & {*runner.ALONE, *runner.RELEASE}
    if failed_before:
        leave_behind(app, at.root)
    if sections == "restore":
        app.install(at.folder / "restored.json")
        app.unasked = False           # the restored app has asked before
    app.old = sections in ("update-before", "update-after")        # filled in version 0.2.x
    app.next_fault = fault
    if fault in THERE:
        earlier = at.work / THERE[fault]
        earlier.parent.mkdir(parents=True)
        earlier.write_text("earlier")
    for first in BEFORE.get(sections, ()):
        played = at.run(first, first, clean=clean and not before, before=before)
        if first == "restart-last" and (played.folder / "running.json").exists():
            shutil.copy(played.folder / "running.json", before)
        before = before or played.folder
    app.fault = fault
    if between := {"update-after": app.update, "restart-after": app.restart_phone, "unfinished-after": app.newer}.get(sections):
        between()                     # what somebody does between the two
    happened = app.used
    played = at.run("last", sections, fault, clean and not before, before, short=short, apk=app.apk)
    app.used |= happened | {fault} & {*THERE, "a pause cuts no file off"}
    files = [path for path in played.folder.rglob("*") if path.is_file()]
    written = "\n".join(path.read_text(errors="replace") for path in files) + at.said.getvalue()
    at.expect("a picture or a screen was kept", sections not in runner.QUIET or not looks_kept(str(path.relative_to(played.folder)) for path in files))
    at.expect("the runner must cancel its own old jobs, and no other", not failed_before or [job["title"] for job in app.jobs if job["status"] == "Paused"] == [ALIEN])
    at.expect("the words of the keyboard are in the results", not any(word in (played.folder / "results.json").read_text() for word in ("Float keyboard", "No suggestion", SUGGESTION)))
    at.expect("something of the home screen was kept", not any(name in written for name in OTHERS))
    return played, written


def no_switch(*_):
    raise ScreenError("the switch is not on the screen")


def asked(**given):
    """What a run with these options plays, or why it doesn't."""
    try:
        return runner.what_to_play(SimpleNamespace(**{"sections": None, "steps": None, "failed": None, "resume": None, "prove": False, **given}))
    except SystemExit as refused:
        return str(refused)


def again_problems():
    """A run that was cut off goes on, and what failed can be played again alone."""
    with stage() as at:
        app, run, expect, passes = at.app, at.run, at.expect, at.passes
        # Cut off in the middle of the second section
        first = run("first", "answers,paste,servers", cut="K2").folder
        old = json.loads((first / "results.json").read_text())
        expect("the results of a run that was cut off must be written as they come", any(step["step"] == "K1-cut" for step in old["steps"]))
        expect(f"a run that was cut off is not {old['verdict']}", old["verdict"] == UNCLEAR)
        expect("only the sections that were not finished are played again", list(asked(resume=first)) == ["paste", "servers"])
        # Another app, or a file that was damaged just before the cut
        played = run("other", "paste,servers", resume=first, apk="2")
        expect(f"another APK must be refused, and nothing played with it: {played.names}", played.verdict != PASS and "start-same" in played.names and "K1-copy" not in played.names)
        at.other.write_bytes(b"damaged")
        played = run("damaged", "paste,servers", resume=first)
        expect(f"damage from before the cut must stop the run: {played.names}", played.verdict == FAIL and runner.LOST in played.facts and "K1-copy" not in played.names)
        at.other.write_bytes(b"other")
        (first / "logcat-paste.pid").write_text("1 1\n")
        app.tidied.clear()
        played = run("second", "paste,servers", resume=first)
        expect("the capture of the log must be stopped", ("logcat.sh", "stop", "paste") in app.tidied)
        passes("the run that goes on must pass", played)
        expect("it must have the results of the section that was done, once",
               played.names.count("C4-paste") == 1 and played.names.count("K1-cut") == 1 and "K2" in played.names and "N3" in played.names)
        expect("a run that went on must leave nothing", not at.left())
        # One step fails, and is played again alone
        played = run("third", "paste", fault="the cut files outlive the app")
        expect("the fault must be found", played.verdict == FAIL)
        found = asked(failed=played.folder)
        expect(f"only the failed step is played again, not {found}", found == {"paste": {"K2"}})
        played = run("fourth", "paste", clean=True, only=found)
        passes("the failed step must pass alone", played)
        expect(f"nothing else is played again: {played.names}", "K2" in played.names and not [step for step in played.names if step.startswith(("K1", "K3", "K4"))])
        # A step that no part has
        for number, missing in enumerate(({"K2", "K9"}, {"K4-nothing"})):
            played = run(f"missing-{number}", "paste", clean=True, only={"paste": missing})
            expect(f"a step that does not exist must be told: {missing}", played.verdict == UNCLEAR and "paste-steps" in played.names)
        # The steps that were asked for stay the ones that are played
        chosen = run("chosen", "paste", clean=True, cut="K3", only={"paste": {"K2", "K3"}}).folder
        expect("a run that goes on plays the steps that were asked for", asked(resume=chosen) == {"paste": {"K2", "K3"}})
        # Cut off after the last section, before the files were compared
        ended = run("ended", "paste", clean=True, cut="end-files").folder
        verdict = json.loads((ended / "results.json").read_text())["verdict"]
        expect(f"a run without its last comparison is not {verdict}", verdict == UNCLEAR)
        expect("only the end is left to play", asked(resume=ended) == {})
        at.other.write_bytes(b"damaged")
        expect("damage must be found when only the end is played", run("ended-damaged", "", resume=ended).verdict == FAIL)
        at.other.write_bytes(b"other")
        played = run("ended-well", "", resume=ended)
        passes("the end must pass alone", played)
        expect(f"the end has the results from before: {played.names}", played.names.count("K2") == 1 and "end-files" in played.names)
        # A step outside the sections fails
        route = run("route", "servers", fault="the route does not go down")
        expect("the route must fail", route.verdict != PASS)
        expect("a failed step outside a section is played again", asked(failed=route.folder) == {})
        played = run("route-again", "", failed=route.folder, clean=True)
        passes("the route must pass then", played)
        expect(f"the route is played again: {played.names}", "end-route" in played.names)
        spoilt = run("spoilt", "transfers", fault="another file on the phone changes", only={"transfers": {"M1-phone"}})
        expect("the changed file must be found", spoilt.verdict == FAIL)
        expect("it must fail until the file is as before", run("spoilt-again", "", failed=spoilt.folder, clean=True).verdict == FAIL)
        at.other.write_bytes(b"other")
        passes("then it must pass", run("spoilt-well", "", failed=spoilt.folder, clean=True))
        # Killed while the app may not read all files
        killed = run("killed", "folders", cut=NO_ACCESS).folder
        expect("the app must be without its access now", "access" not in app.trusted)
        run("killed-again", "folders", resume=killed, cut="start-clean")
        expect("the next run must first give the access back", "access" in app.trusted)
        # A folder that another section left on a server without a program of its own
        played = run("left", "archives,transfers", clean=True, only={"archives": {"B1-smb-in"}, "transfers": {"M-folder-smb"}})
        passes("the app must make the folder itself", played)
        expect("the folder must be deleted with the app first", "deleted with the app" in played.note("M-start"))
        played = run("route-other-app", "", failed=route.folder, apk="2")
        expect(f"--failed must refuse another APK, and take nothing for passed: {played.names}", played.verdict != PASS and "start-same" in played.names)
        # What cannot be put back keeps nothing else from it, and is told
        stuck = run("stuck", "folders", cut=NO_ACCESS).folder
        (stuck / "remote-route").mkdir()
        (stuck / "logcat-folders.pid").write_text("1 1\n")
        app.tidied.clear()
        given, runner.give_access = runner.give_access, no_switch
        try:
            said = run("no-switch", "folders", resume=stuck).note("start-again")
        finally:
            runner.give_access = given
        expect(f"a switch that is not found keeps nothing else from being put back: {said}, {app.tidied}", "all-files access: the switch" in said
               and {("logcat.sh", "stop", "folders"), ("remote-route-down.sh",)} <= app.tidied)
        app.cannot_undo = {("remote-route-down.sh",): "some reverse entries may still be on the phone", ("logcat.sh", "stop", "folders"): "STOP: process 1 did not stop"}
        played = run("stuck-again", "folders", resume=stuck)
        said = played.note("start-again")
        expect("the access must come back although the route stays", "access" in app.trusted)
        expect(f"both failures must be told: {said}", played.verdict != PASS and "did not stop" in said and "reverse entries" in said)
        app.cannot_undo = {("logcat.sh", "stop", "folders"): "STOP: the capture had already ended, so the log may have a gap"}
        passes("a capture that ended by itself is no failure", run("stuck-well", "folders", resume=stuck))
        app.cannot_undo = {}
        # Stopped by a signal in the middle of a copy
        one = {"transfers": {"M1-sftp"}}
        played = run("stopped", "transfers", clean=True, stop="M1-sftp", only=one)
        expect(f"a run that was stopped cleans up, and stays unclear: {at.left()[:3]}, {played.not_passed}", not at.left() and played.verdict == UNCLEAR and "end-clean" in played.names)
        passes("the next run needs no --clean", run("after-stopped", "transfers", only={"transfers": {"M1-phone"}}))
        played = run("stopped-lost", "transfers", fault="another file is lost at the stop", stop="M1-sftp", only=one)
        expect(f"when a file was lost, everything stays: {played.verdict}, {played.facts}", at.left() and played.verdict == FAIL and runner.LOST in played.facts)
        played = run("stopped-kept", "transfers,paste", clean=True, fault="one byte is wrong", stop="paste-log", only=one)
        expect(f"the files of a failed step stay: {played.verdict}, {played.names[-5:]}",
               at.left() and played.verdict == FAIL and "stopped" in played.names and "end-clean" not in played.names)
        passes("and the run after it passes", run("stopped-end", "transfers", clean=True, only={"transfers": {"M1-phone"}}))
        expect("and it cleans up", not at.left())
        # Cut off while the results are written
        at.wrong += half_written(first)
        # A run that lost a file is not to be continued by itself
        (first / "results.json").write_text(json.dumps(old | {"facts": {runner.LOST: "yes"}}))
        expect("a run that lost a file goes on without a word", "lost a file" in asked(resume=first))
    with stage() as new:
        # A run of update-before that was cut off after its section leaves what update-after needs, also when it goes on
        new.app.old = True                # filled in version 0.2.x
        first = new.run("first", "update-before", cut="end-files").folder
        new.passes("the end of update-before must pass alone", new.run("ended", "", resume=first))
        new.app.update()
        new.passes("update-after must pass then", new.run("after", "update-after", before=first))
    return at.wrong + new.wrong


def kept_problems():
    """What the runner must not delete: the files of a part that failed, a Replace that lost both files, and what update-after needs."""
    with stage() as at:
        played = at.run("part", "cut-off", fault="the old and the new file have each other's hidden name", goes_on=True, only={"cut-off": {"M11-sftp-lost", "M11-sftp-stop"}})
        steps, left = played.results, at.left()
        at.expect(f"one part fails, and the next one passes: {steps}", steps.get("M11-sftp-lost") == FAIL and steps.get("M11-sftp-stop") == PASS)
        at.expect(f"what the app said about the attempt that failed is looked at too: {steps}", steps.get("M11-sftp-lost-text") == FAIL)
        at.expect(f"nothing counts as lost: {played.facts}", runner.LOST not in played.facts)
        at.expect(f"the files of the part that failed stay, and only those: {left}", any("/cut-sftp-lost/aside/.fx-backup-" in path for path in left)
                  and not any(path.startswith("check/") and "cut-sftp-stop" in path for path in left))
        played = at.run("aside", "cut-off", fault="an old file stays after a restart", clean=True, goes_on=True, only={"cut-off": {"M11-sftp-stop"}})
        at.passes("an old file that stays after a restart is fine when the result tells how to see it", played)
        at.expect("the words about it must be looked at", "M11-sftp-stop-text" in played.names)
        one = {"cut-off": {"M11-sftp-lost"}}
        played = at.run("replace", "cut-off", clean=True, stop="M11-sftp-lost", only=one)
        at.expect(f"a run that is stopped in the middle of a Replace cleans up: {played.results}, {at.left()[:3]}",
                  played.verdict == UNCLEAR and played.results.get("end-clean") == PASS and not at.left())
        at.expect("the route must not stand still", not at.app.stalled)
        played = at.run("replace-lost", "cut-off", fault="both files of a Replace are lost at the stop", stop="M11-sftp-lost", only=one)
        at.expect(f"when neither file is there, the run says so and keeps everything: {played.results}, {played.facts}",
                  played.results.get("end-clean") == FAIL and runner.LOST in played.facts and any("/cut-sftp-lost/" in path for path in at.left()))
    with stage() as new:
        new.app.old = True                # filled in version 0.2.x
        first = new.run("before", "update-before")
        new.passes("update-before must pass", first)
        new.app.update()
        there = [path for path in new.left() if "/update/" in path]
        played = new.run("after", "update-after", before=first.folder, stop="update-after-log")
        new.expect(f"update-after was stopped, and all that update-before made stays: {played.names}, {len(there)}",
                   "stopped" in played.names and "end-clean" not in played.names and there and [path for path in new.left() if "/update/" in path] == there)
    with stage() as last:
        first = last.run("before", "restart-before")
        last.passes("restart-before must pass", first)
        last.app.running = True           # somebody else uses the app
        played = last.run("held", "restart-last", before=first.folder, held=True)
        last.expect(f"when somebody else has the phone, restart-last touches nothing and says so: {played.results}",
                    last.app.running and played.results == {"start-session": FAIL} and (played.folder / "results.json").exists())
        played = last.run("halted", "restart-last", before=first.folder, stop="T-running")
        last.expect(f"restart-last was stopped: the app is closed, and the results say so: {played.results}",
                    not last.app.running and played.results.get("stopped") == UNCLEAR and (played.folder / "results.json").exists())
    return at.wrong + new.wrong + last.wrong


def half_written(folder):
    """The machine goes off when half of the new results is written. The ones before must still be there, whole."""
    report, before = Report(folder), (folder / "results.json").read_text()

    class Half(io.TextIOWrapper):
        def write(self, text):
            super().write(text[:len(text) // 2])
            self.flush()
            raise Cut
    half = lambda path, mode="r", *_, **__: Half(io.FileIO(path, "w")) if mode == "w" else io.open(path, mode)
    with mock.patch.object(Path, "open", half), contextlib.suppress(Cut):
        report.write()
    return [] if (folder / "results.json").read_text() == before else ["half of the results is written over the ones before"]


def bookmark_problems():
    """The tabs list goes by in three looks. The heading of the bookmarks is not on the last one."""
    def look(*rows):
        labels = [(label, x, number) for number, row in enumerate(rows) for label, x in ((row, 0), (f"New tab in {row.partition(',')[0]}", 900))[:2 if ", /" in row else 1]]
        return Screen([Node(index, -1, "text", label, frozenset((label,)), (x, number * 100, 100, 90), True, None, False, False, f"e{index}", False)
                       for index, (label, x, number) in enumerate(labels)])
    rows, found = bookmark_rows(), []
    for each in (look("Places", "Phone, /sdcard", "Home, /home"), look("Home, /home", "Bookmarks", "one, /1", "two, /2"), look("two, /2", "last, /3", "Tabs", "+ New tab")):
        found += [name for name, _ in rows(each) if name not in found]
    return [] if found == ["one", "two", "last"] else [f"the bookmarks are {found}"]


def leave_behind(app, root):
    """What a failed run leaves: a tab on a server that nobody trusted, two jobs, and unsaved text."""
    work, sftp, sftpgo = "FileXplorerFixtures/test-work/auto", app.servers["sftp"], app.servers["sftpgo"]
    app.tabs, app.connections, app.came = [sftp.address], {"auto-old": ("sftp", True)}, {0: "auto-old"}
    where = f"{LOCAL}/{work}/old"
    app.new_job("Copy", ALIEN, status="Paused", results=[("Done", "a.txt", None)])
    app.new_job("Copy", f"Copy 3 items → {sftp.address}/auto/old", status="Paused")
    app.new_job("Copy", f'Copy "x.txt" → {where}', status="Waiting for your choice", question=("x.txt", f"{where}/x.txt", False))
    app.unsaved = {str(root / "check" / sftpgo.key / "phone-test/auto/in/tree/note.txt"): "old text",
                   str(root / "sdcard" / work / "answers/list/row05.txt"): "old text"}


NO_ACCESS = "while the app may not read all files"


class Cut(BaseException):
    """The machine went off in the middle of a run."""


def off(*_, **__):
    raise Cut


def cut_at(fake, step):
    """From the start of [step] on, or from NO_ACCESS on, nothing works any more, not even the end of the run, and nothing is written."""
    real, restart = fake.step, fake.app.restart

    def cut():
        for thing, names in ((fake, ("helper",)), (fake.device, ("run",)), (fake.phone, ("adb",)), (fake.checker, ("ssh", "tree", "exists", "clean"))):
            for each in names:
                setattr(thing, each, off)
        fake.report.write = lambda: None
        fake.step = off
        raise Cut

    def before(name, *args, **more):
        return cut() if name == step else real(name, *args, **more)

    def without_access():
        return cut() if step == NO_ACCESS and fake.prepared and "access" not in fake.device.app.trusted else restart()
    fake.step, fake.app.restart = before, without_access


def stop_at(fake, step):
    """The runner gets SIGTERM while the first job of [step] still copies, or, when it cuts off a Replace, in the middle of that."""
    real, stall_at = fake.step, fake.stall_at

    def stop_stalled(*args):
        stall_at(*args)
        raise runner.Stopped("the runner was asked to stop")

    def stop(title, *_, **__):
        fake.app.page("Jobs")
        fake.app.until_status(title, "Running")
        raise runner.Stopped("the runner was asked to stop")

    def watched(name, *args, **more):
        if name == step and name.endswith(("-log", "T-running")):
            raise runner.Stopped("the runner was asked to stop")       # between two sections, or with the app open
        if name == step and name.startswith("M11"):
            fake.stall_at = stop_stalled
        elif name == step:
            fake.app.finish = stop
        return real(name, *args, **more)
    fake.step = watched


def gone_at(fake, step, seconds, also=lambda: None):
    """The test servers go away when [step] begins, for so many [seconds]."""
    real, clock = fake.step, fake.device.clock

    def watched(name, *args, **more):
        if name == step:
            until = clock() + seconds
            fake.app.device.app.gone = lambda: clock() < until
            also()
        return real(name, *args, **more)
    fake.step = watched


def gone_problems():
    """Servers that don't answer any more: for good, for a minute, and only at the end."""
    one, two, ever, wrong = {"transfers": {"M1-sftp"}}, {"transfers": {"M1-sftp", "M1-smb"}}, 1e9, []

    def check(what, right, step, seconds, also=lambda at: None, sections="transfers", only=one, **more):
        """One run on a new stand-in, whose servers go at [step]. [also] happens then too. [right] judges what was played, and the files that are left."""
        with stage() as at:
            played = at.run("run", sections, gone=(step, seconds, lambda: also(at)), only=only, **more)
            left = at.left()
            if not right(played, played.results, left):
                wrong.append(f"{what}: {played.results}, {played.facts}, {left[:3]}")

    def failed(steps):
        return {name: result for name, result in steps.items() if result != PASS}
    check("one step and the end of the run are unclear, and nothing else is played", lambda played, steps, left:
          failed(steps) == {"M1-sftp": UNCLEAR, "stopped": UNCLEAR} and "paste-log" not in steps and played.verdict == UNCLEAR
          and runner.NOT_COMPARED in played.facts and runner.LOST not in played.facts                   # the results say what was not compared
          and steps.get("end-phone-files") == PASS and "end-files" not in steps                         # the other files on the phone are
          and {path.partition("/")[0] for path in left} == {"sdcard", "check"},                         # everything stays
          "M1-sftp", ever, sections="transfers,paste", only=two)
    check("damage on the phone is seen without the servers too", lambda played, steps, left:
          steps.get("end-phone-files") == FAIL and played.verdict == FAIL,
          "M1-sftp", ever, lambda at: at.other.write_bytes(b"damaged"), only=two)
    check("when they come back, the run goes on, and the files are compared", lambda played, steps, left:
          steps.get("M1-smb") == PASS and runner.NOT_COMPARED not in played.facts and failed(steps) == {"M1-sftp": steps["M1-sftp"]},
          "M1-sftp", 100, only=two)
    check("a file that was lost meanwhile is found by the step itself, once they are back", lambda played, steps, left:
          steps.get("M1-sftp") == FAIL and runner.LOST in played.facts and "M1-smb" not in steps and not any(step.startswith("restart-") for step in steps),
          "M1-sftp", 100, lambda at: [path.unlink() for path in at.work.rglob("*") if path.is_file()], only=two)
    check("servers that go away at the end", lambda played, steps, left:
          failed(steps) == {"end-files": UNCLEAR} and steps.get("end-phone-files") == PASS and "already deleted" in played.facts.get(runner.NOT_COMPARED, ""),
          "end-files", ever)
    # In the teardown, with a step of it that fails, so that the runner looks at the servers there
    for helper in (("app-processes.sh", "end"), ("remote-route-down.sh",)):
        check("every step of the teardown is played", lambda played, steps, left:
              {"end-app", "end-phone-files", "end-route"} <= steps.keys() and played.report.over and runner.NOT_COMPARED in played.facts
              and steps["end-phone-files"] == PASS and left,
              "end-app", ever, lambda at, helper=helper: at.app.no_helper.add(helper), stop="M1-sftp")
    check("a lost file stays the first reason", lambda played, steps, left:
          steps.get("cut-off-crashes") == UNCLEAR and runner.LOST in played.facts and played.verdict == FAIL and "--resume" not in played.facts[runner.NOT_COMPARED],
          "cut-off-crashes", ever, lambda at: at.app.no_helper.add(("crash-scan.sh", "cut-off")),
          sections="cut-off", only={"cut-off": {"M11-sftp-lost"}}, fault="a cut-off Replace loses both files")
    check("the results say that the runner was deleting its own folders, and not that nothing was deleted", lambda played, steps, left:
          steps.get("end-clean") == UNCLEAR and "was deleting its own folders" in (told := played.facts.get(runner.NOT_COMPARED, "")) and "Nothing was deleted" not in told,
          "end-clean", 0, lambda at: setattr(at.app, "leaves", True), stop="M1-sftp")
    return wrong


# Steps that only --short leaves out, and their section
REPEATED = {"M2-smb": "transfers", "M4-webdav": "transfers", "B1-smb-create": "archives", "DF-delete-5": "smoke", "M4-smb-release": "release"}


def fish_problems(lines):
    """The app's shell can be fish, which refuses much of what sh takes. Every line that the runner types must be right in both, and sh -c
    must get the same text from both."""
    wrong = []
    for line in sorted(lines):
        for shell, more in (("fish", ("--no-config", "--no-execute")), ("sh", ("-n",))):
            done = subprocess.run([shell, *more, "-c", line], capture_output=True, text=True, check=False)
            if done.returncode or done.stderr:
                wrong.append(f"{shell} refuses {line!r}: {done.stderr.strip()[:200]}")
        if line.startswith("sh -c "):
            shown = [subprocess.run([*shell, "-c", "printf %s " + line.removeprefix("sh -c ")], capture_output=True, check=False).stdout for shell in (("fish", "--no-config"), ("sh",))]
            if shown[0] != shown[1]:
                wrong.append(f"fish and sh read this differently: {line!r}")
    return wrong


def stand_in_problems():
    """What the stand-in itself must do right, and no run of the runner would notice."""
    with stage() as at:
        app = at.app
        Clock(app)
        app.move_to(f"{app.servers['sftp'].address}/arch/small.zip!/")
        app.draw()
        at.expect("an archive on a server is unpacked before anybody allowed the copy", not (at.root / "opened").exists())
        job = {"container": "", "failed": 1, "skipped": 0, "members": 3, "place": "out", "results": [("Failed", "a.txt", "broken")]}
        app.end_extraction(job)
        at.expect(f"a file that failed in an extraction is not counted: {job}", job["failed"] == 1 and job["results"][-1][2].startswith("2 extracted, 1 failed"))
        app.shells = {name: SimpleNamespace(far=name == "far", ended=None) for name in ("near", "far")}
        app.end_shells()
        at.expect("End local shells must end the local shell, and not the one on a server", [app.shells[name].ended for name in ("near", "far")] == ["closed", None])
    return at.wrong


def refused_by_fish():
    """The check of the lines finds what fish does not take."""
    bad = ["(ls) > /tmp/x", "MARK=x", "cd / && B=x && ls $B", "echo $?", "for i in 1 2; do echo $i; done", "if true; then ls; fi", "sh -c 'echo \\\\'"]
    return [f"not found: {line}" for line in bad if not fish_problems([line])] + [f"wrong: {each}" for each in fish_problems(["export B=x && ls $B", "sh -c '(ls) > x; echo $?'"])]


def good_run(sections, answer="text", short=False):
    """Nothing is wrong: every step must pass, the runner's folders must be gone, and no secret written."""
    clean = sections not in (["restore"], ["lan"]) and any(runner.SECTIONS[name][2] for name in sections)      # the others clean nothing up
    with stage() as at:
        at.app.lan_answer = answer
        played, written = play(at, ",".join(sections), clean=clean, short=short)
        problems = played.not_passed + at.wrong
        problems += [f"{step} is {'played with' if short else 'missing without'} --short" for step, section in REPEATED.items() if section in sections and (step in played.names) == short]
        if sections[0] not in (*runner.FIRSTS, "restart-last"):         # which leaves its files for the second of the pair
            problems += [f"left: {path}" for path in at.left()[:5]]
        if sections == ["datacopy"] and not played.facts["Data copy"].startswith(SAFE):
            problems.append("the results do not say that the data copy is complete")
        problems += [f"{secret} was written" for secret in ("pw-secret", "phrase-secret", "key-secret", LAN) if secret in written]
        if shutil.which("fish"):
            problems += fish_problems(at.app.lines)
    if sections == ["lan"] and answer == "text":
        problems += [f"when the server shows its key: {each}" for each in good_run(sections, "key")[0]]
    return problems, len(played.names)


def looks_kept(names):
    """Files that a section without pictures and screens must not leave."""
    return [name for name in names if re.search(r"(^|/)at-|\.png$", name)]


def rounds_problem(fault, report):
    """After a failure the other rounds go on, and the results count them and name what failed."""
    results = {step["step"]: step for step in report.steps if step["step"].startswith("DF-delete-")}
    if len(results) != 5:
        return f"only {len(results)} of 5 rounds have a result"
    wanted = {"folders inside folders stay": "0 of 5; failed: 5;", "only the third round leaves folders": "4 of 5; failed: 1;",
              "a copied tree misses a file": "4 of 5; failed: 0;"}.get(fault)
    said = report.facts.get("WebDAV folders deleted at the first try", "")
    if wanted and not said.startswith(wanted):
        return f"the results say {said!r}"
    if wanted and "failed: 0" not in wanted and "Failed round-3/level2/level3/level4 Folder changed before deletion: " not in results["DF-delete-3"]["note"]:
        return f"the words of a failed item are missing: {results['DF-delete-3']['note'][:600]}"
    return None


def with_fine(what):
    """Something that a good app or phone does only sometimes. Every step must pass."""
    with stage() as at:
        played, _ = play(at, FINE[what], what)
        return played.not_passed + at.wrong + ([] if at.app.used else ["it never happened"]) + [f"left: {path}" for path in at.left()[:5]]


def with_fault(fault):
    def hangs(*_):
        raise TimeoutError("the runner hangs")
    signal.signal(signal.SIGALRM, hangs)
    signal.alarm(LIMIT)
    try:
        with stage() as at:
            return fault_problem(at, fault)
    except TimeoutError:
        return f"not finished in {LIMIT} s: the runner hangs, or this machine is very busy"
    finally:
        signal.alarm(0)


def fault_problem(at, fault):
    """Why the run with this fault did not end as it must, or None."""
    sections, step, stops, *what = FAULTS[fault]
    played, _ = play(at, sections, what[0] if what and isinstance(what[0], str) else fault)
    app, left = at.app, at.left()
    failed = [name for name in played.names if played.results[name] != PASS]
    wrong = {
        "the screen was left off": app.dark,
        "the fault never happened": not app.used and "in the log" not in fault,
        f"expected {step} to fail first, but got {played.not_passed or 'no failure'}": failed[:1] != [step],
        f"the verdict is {played.verdict}": played.verdict != FAIL and not played.results.get(step) == played.verdict == UNCLEAR,
        "the results do not say that the app must not be uninstalled": sections == "datacopy" and played.facts.get("Data copy") != UNSAFE,
        "what was there before the run is gone": fault in THERE and not any(path.endswith(THERE[fault]) for path in left),
        f"the copy of the app's data is still on the phone: {left[:5]}": sections == "datacopy" and fault not in THERE and left,
        "the runner resumed a job on files that are not its own": fault.startswith(("the paused job is", "the paused job copies"))
            and not any(" → " in job["title"] and job["status"] == "Paused" for job in app.jobs),
        "the terminal listed or copied another folder": app.copied_elsewhere,
        "the results do not say which forwards may be left": fault == "the route does not go down" and "22224" not in played.facts.get("Forwards that may be left", ""),
        "the run " + ("went on after a lost file" if stops else "stopped, although no file was lost"): (runner.LOST in played.facts) != stops,
    }
    found = [*at.wrong, *(what for what, is_so in wrong.items() if is_so)]
    return found[0] if found else rounds_problem(fault, played.report) if sections == "dav-folders" and not stops else None


def guard_problems():
    """Commands the runner must refuse, whatever a section asks for, and places it must not write to."""
    refused = [("kill-server",), ("reconnect",), ("root",), ("reboot",), ("uninstall", PACKAGE), ("install", "x.apk"), ("reverse", "--remove-all"),
               ("shell", "reboot"), ("shell", f"pm clear {PACKAGE}"), ("shell", f"pm uninstall {PACKAGE}"), ("shell", "pkill app"),
               ("shell", "settings put global adb_enabled 0"), ("shell", "settings delete system volume_music"),
               ("shell", "wm size 1080x2400"), ("shell", "wm density 640; reboot"), ("shell", "wm density 1"),
               ("shell", "cat /sdcard/Download/filexplorer-backup.tar"), ("pull", "/sdcard/Download/x", "x"), ("push", "x", f"{WORK}/x")]
    found = []
    for args in refused:
        with contextlib.suppress(Refused):
            check_command(args)
            found.append(f"not refused: adb {' '.join(args)}")
    for path in ("/sdcard/Download/x", "/sdcard/FileXplorerFixtures", f"{WORK}/../x", f"{WORK}2/x", "/sdcard"):
        with contextlib.suppress(Refused):
            check_write(path)
            found.append(f"not refused: writing to {path}")
    for path in ("arch/small.zip", "auto/../arch/small.zip"):
        with contextlib.suppress(Unclear):
            server_write(None, path, b"")
            found.append(f"not refused: writing to {path} on the server")
    for said, answered in (("The server did not accept the user name or password.", True), ("Cannot reach [hidden] on port 22. The server may be off or blocked.", False),
                           ("Could not connect to [hidden]. Check the address and that the server is running.", False)):
        if bool(NO_ANSWER.search(said)) == answered:
            found.append(f"taken for the wrong kind of answer: {said}")
    with tempfile.TemporaryDirectory() as folder:
        file = Path(folder) / "restored.json"
        for name, right in (("test-home", True), ("my files", True), ("..", False), ("a/b", False), ("a'; rm x; '", False), ("a\nb", False), ("$(x)", False), ("", False)):
            file.write_text(json.dumps(dict.fromkeys(NEEDED, 0) | {"home folder": name}))
            try:
                read_expected(file)
            except ValueError:
                accepted = False
            else:
                accepted = True
            if accepted != right:
                found.append(f"{'refused' if right else 'not refused'}: the home folder {name!r}")
    try:
        runner.settings(runner.options([]))
        found.append("a run on a phone starts without --test-app")
    except SystemExit as said:
        if runner.APP_CHANGES not in str(said):
            found.append(f"without --test-app the runner says only: {said}")
    check_command(("shell", "ls"))
    for allowed in ("settings put system font_scale 2.0", "wm density", "wm density 640", "wm density reset"):
        check_command(("shell", allowed))
    check_write(f"{WORK}/x")
    return found


def stall_problems():
    """The real command and the real script: a process stands still when the phase comes, and only then."""
    wrong = []
    with tempfile.TemporaryDirectory() as temporary:
        place, state = Path(temporary) / "check/ssh/phone-test/auto/cut", Path(temporary) / "remote-route"
        place.mkdir(parents=True)
        state.mkdir()
        os.environ.update(EVIDENCE_DIR=temporary, ANDROID_SERIAL="FAKE", FX_PACKAGE=PACKAGE)
        checker = Checker(temporary, 1)
        checker.start = lambda command: subprocess.Popen(["sh", "-c", command.replace("/check/", f"{temporary}/check/").replace("+ 90)", "+ 2)")],
                                                         stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, bufsize=0)
        run = SimpleNamespace(checker=checker, helpers=HELPERS)
        run.helper = lambda *args: Run.helper(run, *args)
        stage, backup, goal = place / ".fx-stage-1", place / ".fx-backup-1", place / "big.bin"

        def begin():
            for each in place.iterdir():
                each.unlink()
            goal.write_bytes(b"old")
            stage.write_bytes(b"half")

        def whole():
            stage.write_bytes(b"all of it")

        def aside():
            whole()
            goal.rename(backup)

        def installed():
            aside()
            stage.rename(goal)
        with subprocess.Popen(["sleep", "60"]) as process:
            try:
                subprocess.run(["bash", "-c", '. "$1/lib.sh"; . "$1/route.sh"; record_process "$2" "$route_pid"', "-", str(HELPERS), str(process.pid)], check=True)
                state_of = lambda: Path(f"/proc/{process.pid}/stat").read_text().rpartition(")")[2].split()[0]
                for phase, act, right in (("writing", whole, True), ("writing", lambda: None, False), ("whole", whole, True), ("aside", aside, True), ("installed", installed, True),
                                          ("whole", lambda: None, False), ("aside", whole, False), ("installed", aside, False)):
                    begin()
                    if phase == "writing":
                        stage.unlink()
                    try:
                        came = Run.stall_at(run, checker.moment(SimpleNamespace(key="ssh"), "auto/cut", phase, 9), act)
                    except Unclear as problem:
                        came = problem
                    if came is not right or (state_of() == "T") is not right:
                        wrong.append(f"{phase} after {act.__name__}: {came}, and the process is in the state {state_of()}")
                    process.send_signal(signal.SIGCONT)

                def stopped_late():
                    installed()
                    end = time.monotonic() + 10
                    while state_of() != "T" and time.monotonic() < end:
                        time.sleep(0.01)
                    if state_of() != "T":
                        wrong.append("the process did not stand still before the signal")
                    raise runner.Stopped("the runner was asked to stop")
                begin()
                try:
                    Run.stall_at(run, checker.moment(SimpleNamespace(key="ssh"), "auto/cut", "installed", 9), stopped_late)
                    wrong.append("the signal got lost")
                except runner.Stopped:
                    pass
                if state_of() == "T":
                    wrong.append("after a signal the route still stands still")
                process.send_signal(signal.SIGCONT)
                # A server that never answers
                checker.start = lambda command: subprocess.Popen(["sleep", "8"], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, bufsize=0)
                began, frame.READY = time.monotonic(), 1
                try:
                    Run.stall_at(run, "", lambda: wrong.append("the Replace started, although nobody watches the server"))
                    wrong.append("a server that never answers is taken for one that does")
                except Unclear:
                    pass
                if time.monotonic() - began > 5:
                    wrong.append("the runner waits without end for a server that never answers")
            finally:
                process.send_signal(signal.SIGCONT)
                process.kill()
    return wrong


def picture_problems():
    """A changed clock counts as the same picture, and any other change as a changed one. The list has all that a person must see."""
    def draw(path, clock, text, private=False):
        subprocess.run(["convert", "-size", "300x600", "xc:black", "-fill", "white", "-draw", f"rectangle 10,10 {clock},40",
                        "-draw", f"rectangle 50,300 {text},330", str(path)], check=True)
        path.with_suffix(".json").write_text(json.dumps({"name": path.stem, "shows": "a test", "ignore": [[0, 0, 100000, 84]], "private": private}))
    problems = []
    with tempfile.TemporaryDirectory() as folder:
        folder = Path(folder)
        old, new = folder / "old", folder / "new"
        old.mkdir()
        new.mkdir()
        for name, clock, text in (("clock", 80, 200), ("text", 40, 203), ("equal", 40, 200)):
            draw(old / f"{name}.png", 40, 200)
            draw(new / f"{name}.png", clock, text)
        draw(old / "gone.png", 40, 200)
        draw(new / "added.png", 40, 200)
        (folder / "results.json").write_text(json.dumps({"facts": {"Error text, a test": "Not found."}, "look_at": [{"what": "a judgement", "evidence": ["pictures/equal.png"]}]}))
        found, gone = pictures.compare(old, new)
        if (found, gone) != ({"clock": "same", "text": "changed", "equal": "same", "added": "new"}, ["gone"]):
            problems.append(f"{found}, gone {gone}")

        def listed():
            with contextlib.redirect_stdout(io.StringIO()):
                pictures.main(["--accepted", str(old), "--new", str(new), "--out", f"{folder}/out"])
            told = json.loads((folder / "out/pictures.json").read_text())
            return {each["picture"]: each["why"] for each in told["look"]}, told["private"]

        wanted = {"equal": "always looked at", "added": "new", "text": "changed", "gone": "no longer taken"}
        for private in (False, True):
            draw(new / "text.png", 40, 203, private)
            if (told := listed()) != (wanted, ["text"] if private else []):
                problems.append(f"the list is {told}")
        if "a test: Not found." not in (folder / "out/pictures.md").read_text():
            problems.append("the words of an error text are not on the list")
        # A part of a picture must be that part, and nothing else.
        subprocess.run(["convert", "-size", "120x200", "plasma:red-blue", "-depth", "8", "-define", "png:color-type=6", f"{folder}/whole.png"], check=True)
        subprocess.run(["convert", f"{folder}/whole.png", "-crop", "40x50+30+90", "+repage", f"{folder}/right.png"], check=True)
        (folder / "part.png").write_bytes(crop((folder / "whole.png").read_bytes(), 30, 90, 40, 50))
        if pictures.pixels_changed(folder / "right.png", folder / "part.png", []) != 0:
            problems.append("a part cut out of a picture is another part")
    return problems


def chosen_faults(sections):
    return [fault for fault, (section, *_) in FAULTS.items() if section in sections]


def prove(helpers=None, sections=None, names=None, jobs=4):
    """Prove everything, or only the checks of some sections, or only some faults."""
    global HELPERS
    HELPERS = Path(helpers or HELPERS).resolve()
    if missing := runner.missing_helpers(HELPERS):
        sys.exit(missing)
    sections, whole = sections or list(runner.SECTIONS), not sections
    results = []

    def tell(what, problems):
        results.append(bool(problems))
        word = f"SKIPPED ({'no fish' if 'fish' in what else 'no ImageMagick'})" if problems is None else "FAIL" if problems else "PASS"
        print(f"{word}: {what}" + "".join(f"\n      {each}" for each in problems or []), flush=True)
    if whole and not names:
        with contextlib.redirect_stdout(io.StringIO()):
            guards, pictures_wrong = guard_problems(), picture_problems() if shutil.which("convert") else None
        tell("the restore section finds a bookmark whose heading has gone by", bookmark_problems())
        tell("the phone rules refuse what they must", guards)
        tell("the route stands still when a Replace comes to the phase that was asked for, and only then", stall_problems())
        tell("the stand-in itself: archives that wait, files that failed, and shells on a server", stand_in_problems())
        tell("the lines typed in the terminal are looked at with fish", refused_by_fish() if shutil.which("fish") else None)
        tell("pictures: only real changes count, and the list names them all", pictures_wrong)
    faults = names or chosen_faults(sections)
    # Most of the time goes into waiting for small commands, so a few runs at once cost little.
    pool = ProcessPoolExecutor(jobs, initializer=use_helpers, initargs=(HELPERS,))
    signal.signal(signal.SIGTERM, lambda *_: sys.exit("the proof was asked to stop"))
    try:
        alone = (*runner.ALONE, *runner.RELEASE)
        together = [name for name in sections if name not in alone]
        groups = [] if names else [group for group in (together, *([name] for name in sections if name in alone), whole * ["smoke", "servers"]) if group]
        more = [pool.submit(each) for each in (again_problems, kept_problems, gone_problems)] if whole and not names else []
        good = [(group, pool.submit(good_run, group)) for group in groups]
        repeated = [] if names else [name for name in sections if name in REPEATED.values()]
        fewer = [(group, pool.submit(good_run, group, short=True)) for group in ([name for name in repeated if name != "release"], [name for name in repeated if name == "release"]) if group]
        fine = [] if names else [(what, pool.submit(with_fine, what)) for what, section in FINE.items() if section in sections]
        waiting = [(fault, pool.submit(with_fault, fault)) for fault in faults]
        for group, result in good:
            problems, steps = result.result()
            tell(f"a good app passes all {steps} steps of {', '.join(group)}", problems)
        for group, result in fewer:
            problems, steps = result.result()
            tell(f"a good app passes all {steps} steps of {', '.join(group)} with --short", problems)
        for what, result in zip(("a run that was cut off goes on, and failed steps are played again alone",
                                 "the runner keeps what somebody still needs",
                                 "a run ends with one reason when the test servers are gone for good"), more):
            tell(what, result.result())
        for what, result in fine:
            tell(f"a good app passes when {what}", result.result())
        for fault, result in waiting:
            tell(f"{fault} -> {FAULTS[fault][1]}", [problem] if (problem := result.result()) else [])
    finally:
        pool.shutdown(cancel_futures=True)      # or the workers would outlive a proof that was stopped
    print(json.dumps({"checked": len(results), "failed": sum(results)}))
    return 1 if any(results) else 0


def use_helpers(folder):
    global HELPERS
    signal.signal(signal.SIGTERM, signal.SIG_DFL)
    HELPERS = folder


if __name__ == "__main__":
    sys.exit(prove(names=sys.argv[1:]))
