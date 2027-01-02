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
from fake_app import LOCAL, SUGGESTION, Clock, quick_tree
from fake_archives import lock
from fake_restore import looks_kept
from fake_update import UpdateApp
from fake_dav_folders import rounds_problem
from fake_look import OTHERS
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


def play(sections, fault=None, clean=False, answer="text", short=False):
    """One whole run against the stand-in. Gives (report, the app, what is left, everything written)."""
    with tempfile.TemporaryDirectory() as temporary:
        root, keys = Path(temporary) / "world", Path(temporary) / "bundle"
        everything = servers(runner.PORTS)
        fixtures(root, everything)
        fingerprint = bundle(keys, runner.PORTS)
        if clean:
            old = root / "sdcard/FileXplorerFixtures/test-work/auto"
            old.mkdir(parents=True)
            (old / "old.txt").write_text("old")
        failed_before = clean and not set(sections.split(",")) & {*runner.ALONE, *runner.RELEASE}
        app, before = UpdateApp(root, everything, {fingerprint}), None
        app.lan, app.lan_answer = Target(LAN, 22), answer
        if failed_before:
            leave_behind(app, root)
        if sections == "restore":
            app.install(Path(temporary) / "restored.json")
            app.unasked = False           # the restored app has asked before
        app.old = sections in ("update-before", "update-after")        # filled in version 0.2.x
        app.next_fault = fault
        three = ("restart-before", "restart-last", "restart-after")
        for chosen in three if sections == three[2] else (runner.PAIRS[sections][0], sections) if sections in runner.PAIRS else (sections,):
            folder = Path(temporary) / chosen.partition(",")[0]
            (folder / "pictures").mkdir(parents=True)
            if chosen == sections:
                app.fault = fault
            if fault in THERE and app.bad(fault):
                earlier = root / "sdcard/FileXplorerFixtures/test-work/auto" / THERE[fault]
                earlier.parent.mkdir(parents=True)
                earlier.write_text("earlier")
            if chosen in runner.PAIRS and chosen != "restart-last":            # what somebody does between the two
                {"update-after": app.update, "restart-after": app.restart_phone, "unfinished-after": app.newer}[chosen]()
            report = one_run(app, keys, folder, everything, chosen, clean and not before, before, short=short)
            if chosen == "restart-last":
                (folder / "running.json").exists() and shutil.copy(folder / "running.json", before)
                app.used |= {fault} if fault == "a pause cuts no file off" else set()
            else:
                before = folder
        left = sorted(str(path.relative_to(root)) for path in root.rglob("*") if "auto" in path.parts)
        files = [path for path in folder.rglob("*") if path.is_file()]
        written = "\n".join(path.read_text(errors="replace") for path in files)
        if sections in runner.QUIET and (kept := looks_kept(str(path.relative_to(folder)) for path in files)):
            report.add("quiet", "No picture and no screen is kept", UNCLEAR, ", ".join(kept))
        if failed_before and [job["title"] for job in app.jobs if job["status"] == "Paused"] != [ALIEN]:
            report.add("tidy", "The runner cancels its own old jobs, and no other", FAIL, "")
        if any(word in (folder / "results.json").read_text() for word in ("Float keyboard", "No suggestion", SUGGESTION)):
            report.add("quiet", "The words of the keyboard are in no result", FAIL, "")
        if named := [name for name in OTHERS if name in written]:
            report.add("quiet", "Nothing of the home screen is kept", UNCLEAR, ", ".join(named))
        return report, app, left, written


def no_switch(*_):
    raise ScreenError("the switch is not on the screen")


def again_problems():
    """A run that was cut off goes on, and what failed can be played again alone."""
    wrong = []

    def expect(what, right):
        if not right:
            wrong.append(what)

    def asked(**given):
        try:
            return runner.what_to_play(SimpleNamespace(**{"sections": None, "steps": None, "failed": None, "resume": None, "prove": False, **given}))
        except SystemExit as refused:
            return str(refused)

    with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        root, keys = Path(temporary) / "world", Path(temporary) / "bundle"
        everything = servers(runner.PORTS)
        fixtures(root, everything)
        app = UpdateApp(root, everything, {bundle(keys, runner.PORTS)})
        app.lan, app.lan_answer = Target(LAN, 22), "text"

        def run(name, sections, fault=None, cut=None, clean=False, apk_now="0", **parsed):
            folder, app.apk = Path(temporary) / name, apk_now
            (folder / "pictures").mkdir(parents=True)
            app.fault, app.used, app.count = fault, set(), 0
            report = one_run(app, keys, folder, everything, sections, clean, None, cut, **parsed)
            return folder, report, [step["step"] for step in report.steps]
        # Cut off in the middle of the second section
        first, _, _ = run("first", "answers,paste,servers", cut="K2")
        old = json.loads((first / "results.json").read_text())
        expect("the results of a run that was cut off must be written as they come", any(step["step"] == "K1-cut" for step in old["steps"]))
        expect(f"a run that was cut off is not {old['verdict']}", old["verdict"] == UNCLEAR)
        expect("only the sections that were not finished are played again", list(asked(resume=first)) == ["paste", "servers"])
        # Another app, or a file that was damaged just before the cut
        _, report, steps = run("other", "paste,servers", resume=first, apk_now="2")
        expect(f"another APK must be refused, and nothing played with it: {steps}", report.verdict != PASS and "start-same" in steps and "K1-copy" not in steps)
        beside = root / "sdcard/FileXplorerFixtures/other.txt"
        beside.write_bytes(b"damaged")
        _, report, steps = run("damaged", "paste,servers", resume=first)
        expect(f"damage from before the cut must stop the run: {steps}", report.verdict == FAIL and runner.LOST in report.facts and "K1-copy" not in steps)
        beside.write_bytes(b"other")
        (first / "logcat-paste.pid").write_text("1 1\n")
        app.tidied.clear()
        second, report, steps = run("second", "paste,servers", resume=first)
        expect("the capture of the log must be stopped", ("logcat.sh", "stop", "paste") in app.tidied)
        expect(f"the run that goes on must pass: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS)
        expect("it must have the results of the section that was done, once", steps.count("C4-paste") == 1 and steps.count("K1-cut") == 1 and "K2" in steps and "N3" in steps)
        expect("a run that went on must leave nothing", not [path for path in root.rglob("*") if "auto" in path.parts])
        # One step fails, and is played again alone
        third, report, _ = run("third", "paste", fault="the cut files outlive the app")
        expect("the fault must be found", report.verdict == FAIL)
        found = asked(failed=third)
        expect(f"only the failed step is played again, not {found}", found == {"paste": {"K2"}})
        fourth, report, steps = run("fourth", "paste", clean=True, only=found)
        expect(f"the failed step must pass alone: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS)
        expect(f"nothing else is played again: {steps}", "K2" in steps and not [step for step in steps if step.startswith(("K1", "K3", "K4"))])
        # A step that no part has
        _, report, steps = run("fifth", "paste", only={"paste": {"K2", "K9"}})
        expect("a step that does not exist must be told", report.verdict == UNCLEAR and "paste-steps" in steps)
        _, report, steps = run("sixth", "paste", clean=True, only={"paste": {"K4-nothing"}})
        expect("a step that only looks like the others must be told", report.verdict == UNCLEAR and "paste-steps" in steps)
        # The steps that were asked for stay the ones that are played
        chosen, _, _ = run("chosen", "paste", clean=True, cut="K3", only={"paste": {"K2", "K3"}})
        expect("a run that goes on plays the steps that were asked for", asked(resume=chosen) == {"paste": {"K2", "K3"}})
        # Cut off after the last section, before the files were compared
        ended, _, _ = run("ended", "paste", clean=True, cut="end-files")
        verdict = json.loads((ended / "results.json").read_text())["verdict"]
        expect(f"a run without its last comparison is not {verdict}", verdict == UNCLEAR)
        expect("only the end is left to play", asked(resume=ended) == {})
        beside.write_bytes(b"damaged")
        _, report, _ = run("ended-damaged", "", resume=ended)
        expect("damage must be found when only the end is played", report.verdict == FAIL)
        beside.write_bytes(b"other")
        _, report, steps = run("ended-well", "", resume=ended)
        expect(f"the end must pass alone: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS and steps.count("K2") == 1 and "end-files" in steps)
        # A step outside the sections fails
        route, report, _ = run("route", "servers", fault="the route does not go down")
        expect("the route must fail", report.verdict != PASS)
        expect("a failed step outside a section is played again", asked(failed=route) == {})
        _, report, steps = run("route-again", "", failed=route, clean=True)
        expect(f"it must pass: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS and "end-route" in steps)
        spoilt, report, _ = run("spoilt", "transfers", fault="another file on the phone changes", only={"transfers": {"M1-phone"}})
        expect("the changed file must be found", report.verdict == FAIL)
        _, report, _ = run("spoilt-again", "", failed=spoilt, clean=True)
        expect("it must fail until the file is as before", report.verdict == FAIL)
        beside.write_bytes(b"other")
        _, report, _ = run("spoilt-well", "", failed=spoilt, clean=True)
        expect("then it must pass", report.verdict == PASS)
        # Killed while the app may not read all files
        killed, _, _ = run("killed", "folders", cut=NO_ACCESS)
        expect("the app must be without its access now", "access" not in app.trusted)
        run("killed-again", "folders", resume=killed, cut="start-clean")
        expect("the next run must first give the access back", "access" in app.trusted)
        # A folder that another section left on a server without a program of its own
        _, report, _ = run("left", "archives,transfers", clean=True, only={"archives": {"B1-smb-in"}, "transfers": {"M-folder-smb"}})
        expect(f"the app must make the folder itself: {[step for step in report.steps if step['result'] != PASS]}",
               report.verdict == PASS and any(step["step"] == "M-start" and "deleted with the app" in step["note"] for step in report.steps))
        _, report, steps = run("route-other-app", "", failed=route, apk_now="2")
        expect(f"--failed must refuse another APK, and take nothing for passed: {steps}", report.verdict != PASS and "start-same" in steps)
        # What cannot be put back keeps nothing else from it, and is told
        stuck, _, _ = run("stuck", "folders", cut=NO_ACCESS)
        (stuck / "remote-route").mkdir()
        (stuck / "logcat-folders.pid").write_text("1 1\n")
        # The app does not give the access back: the rest is still put back
        app.tidied.clear()
        given, runner.give_access = runner.give_access, no_switch
        try:
            _, report, _ = run("no-switch", "folders", resume=stuck)
        finally:
            runner.give_access = given
        said = next(step["note"] for step in report.steps if step["step"] == "start-again")
        expect(f"a switch that is not found keeps nothing else from being put back: {said}, {app.tidied}", "all-files access: the switch" in said
               and {("logcat.sh", "stop", "folders"), ("remote-route-down.sh",)} <= app.tidied)
        app.cannot_undo = {("remote-route-down.sh",): "some reverse entries may still be on the phone", ("logcat.sh", "stop", "folders"): "STOP: process 1 did not stop"}
        _, report, _ = run("stuck-again", "folders", resume=stuck)
        said = next(step["note"] for step in report.steps if step["step"] == "start-again")
        expect("the access must come back although the route stays", "access" in app.trusted)
        expect(f"both failures must be told: {said}", report.verdict != PASS and "did not stop" in said and "reverse entries" in said)
        app.cannot_undo = {("logcat.sh", "stop", "folders"): "STOP: the capture had already ended, so the log may have a gap"}
        _, report, _ = run("stuck-well", "folders", resume=stuck)
        expect(f"a capture that ended by itself is no failure: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS)
        app.cannot_undo = {}
        # Stopped by a signal in the middle of a copy
        ours = lambda: [str(path.relative_to(root)) for path in root.rglob("*") if "auto" in path.parts]
        _, report, steps = run("stopped", "transfers", clean=True, stop="M1-sftp", only={"transfers": {"M1-sftp"}})
        expect(f"a run that was stopped cleans up, and stays unclear: {ours()[:3]}, {[step for step in report.steps if step['result'] != PASS]}", not ours() and report.verdict == UNCLEAR and "end-clean" in steps)
        _, report, steps = run("after-stopped", "transfers", only={"transfers": {"M1-phone"}})
        expect(f"the next run needs no --clean: {[step for step in report.steps if step['result'] != PASS]}", report.verdict == PASS)
        _, report, steps = run("stopped-lost", "transfers", fault="another file is lost at the stop", stop="M1-sftp", only={"transfers": {"M1-sftp"}})
        expect(f"when a file was lost, everything stays: {report.verdict}, {report.facts}", ours() and report.verdict == FAIL and runner.LOST in report.facts)
        _, report, steps = run("stopped-kept", "transfers,paste", clean=True, fault="one byte is wrong", stop="paste-log", only={"transfers": {"M1-sftp"}})
        expect(f"the files of a failed step stay: {report.verdict}, {steps[-5:]}", ours() and report.verdict == FAIL and "stopped" in steps and "end-clean" not in steps)
        _, report, _ = run("stopped-end", "transfers", clean=True, only={"transfers": {"M1-phone"}})
        expect("and the run after it cleans up", report.verdict == PASS and not ours())
        # Cut off while the results are written
        wrong.extend(half_written(first))
        # A run that lost a file is not to be continued by itself
        (first / "results.json").write_text(json.dumps(old | {"facts": {runner.LOST: "yes"}}))
        expect("a run that lost a file goes on without a word", "lost a file" in asked(resume=first))
    return wrong


@contextlib.contextmanager
def one_world():
    """A function that plays one run after the other against the same stand-in. Gives (that function, the app, what is left of the runner's own)."""
    with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        root, keys = Path(temporary) / "world", Path(temporary) / "bundle"
        everything = servers(runner.PORTS)
        fixtures(root, everything)
        app = UpdateApp(root, everything, {bundle(keys, runner.PORTS)})
        app.lan, app.lan_answer = Target(LAN, 22), "text"

        def run(name, sections, fault=None, clean=False, before=None, **more):
            folder = Path(temporary) / name
            (folder / "pictures").mkdir(parents=True)
            app.fault, app.used, app.count = fault, set(), 0
            report = one_run(app, keys, folder, everything, sections, clean, before, **more)
            return folder, report, {step["step"]: step["result"] for step in report.steps}
        yield run, app, lambda: [str(path.relative_to(root)) for path in sorted(root.rglob("*")) if "auto" in path.parts]


def kept_problems():
    """What the runner must not delete: the files of a part that failed, a Replace that lost both files, and what update-after needs."""
    wrong = []

    def expect(what, right):
        if not right:
            wrong.append(what)
    with one_world() as (run, app, ours):
        both = {"cut-off": {"M11-sftp-lost", "M11-sftp-stop"}}
        _, report, steps = run("part", "cut-off", fault="a cut-off Replace does not name the older file", goes_on=True, only=both)
        expect(f"one part fails, and the next one passes: {steps}", steps.get("M11-sftp-lost") == FAIL and steps.get("M11-sftp-stop") == PASS)
        expect(f"what the app said about the attempt that failed is looked at too: {steps}", steps.get("M11-sftp-lost-text") == FAIL)
        expect(f"nothing counts as lost: {report.facts}", runner.LOST not in report.facts)
        expect(f"the files of the part that failed stay, and only those: {ours()}", any("/cut-sftp-lost/aside/.fx-backup-" in path for path in ours())
               and not any(path.startswith("check/") and "cut-sftp-stop" in path for path in ours()))
    with one_world() as (run, app, ours):
        _, report, steps = run("aside", "cut-off", fault="an old file stays after a restart", goes_on=True, only={"cut-off": {"M11-sftp-stop"}})
        expect(f"an old file that stays after a restart is fine when the result tells how to see it: {steps}", steps.get("M11-sftp-stop-text") == PASS and report.verdict == PASS)
    one = {"cut-off": {"M11-sftp-lost"}}
    with one_world() as (run, app, ours):
        _, report, steps = run("replace", "cut-off", stop="M11-sftp-lost", only=one)
        expect(f"a run that is stopped in the middle of a Replace cleans up: {steps}, {ours()[:3]}", report.verdict == UNCLEAR and steps.get("end-clean") == PASS and not ours())
        expect("the route must not stand still", not app.stalled)
        _, report, steps = run("replace-lost", "cut-off", fault="both files of a Replace are lost at the stop", stop="M11-sftp-lost", only=one)
        expect(f"when neither file is there, the run says so and keeps everything: {steps}, {report.facts}",
               steps.get("end-clean") == FAIL and runner.LOST in report.facts and any("/cut-sftp-lost/" in path for path in ours()))
    with one_world() as (run, app, ours):
        app.old = True                # filled in version 0.2.x
        first, report, _ = run("before", "update-before")
        expect(f"update-before must pass: {report.verdict}", report.verdict == PASS)
        app.update()
        there = [path for path in ours() if "/update/" in path]
        _, report, steps = run("after", "update-after", before=first, stop="update-after-log")
        expect(f"update-after was stopped, and all that update-before made stays: {steps}, {len(there)}",
               "stopped" in steps and "end-clean" not in steps and there and [path for path in ours() if "/update/" in path] == there)
    with one_world() as (run, app, ours):
        first, report, _ = run("before", "restart-before")
        expect(f"restart-before must pass: {report.verdict}", report.verdict == PASS)
        app.running = True            # somebody else uses the app
        folder, report, steps = run("held", "restart-last", before=first, held=True)
        expect(f"when somebody else has the phone, restart-last touches nothing and says so: {steps}", app.running and steps == {"start-session": FAIL} and (folder / "results.json").exists())
        folder, report, steps = run("halted", "restart-last", before=first, stop="T-running")
        expect(f"restart-last was stopped: the app is closed, and the results say so: {steps}", not app.running and steps.get("stopped") == UNCLEAR and (folder / "results.json").exists())
    return wrong


def half_written(folder):
    """The machine goes off when half of the new results is written. The ones before must still be there, whole."""
    report, before = Report(folder), (folder / "results.json").read_text()

    class Half(io.TextIOWrapper):
        def write(self, text):
            super().write(text[:len(text) // 2])
            self.flush()
            raise Cut
    real = Path.open
    Path.open = lambda path, mode="r", *_, **__: Half(io.FileIO(path, "w")) if mode == "w" else real(path, mode)
    try:
        with contextlib.suppress(Cut):
            report.write()
    finally:
        Path.open = real
    return [] if (folder / "results.json").read_text() == before else ["half of the results is written over the ones before"]


def update_again_problems():
    """A run of update-before that was cut off after its section leaves what update-after needs, also when it goes on."""
    with tempfile.TemporaryDirectory() as temporary, contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        root, keys = Path(temporary) / "world", Path(temporary) / "bundle"
        everything = servers(runner.PORTS)
        fixtures(root, everything)
        app = UpdateApp(root, everything, {bundle(keys, runner.PORTS)})
        app.old = True

        def run(name, sections, before=None, cut=None, **parsed):
            folder = Path(temporary) / name
            (folder / "pictures").mkdir(parents=True)
            return folder, one_run(app, keys, folder, everything, sections, False, before, cut, **parsed)
        first, _ = run("first", "update-before", cut="end-files")
        _, ended = run("ended", "", resume=first)
        app.update()
        _, after = run("after", "update-after", before=first)
        return [f"{what}: {[(step['step'], step['note'][:200]) for step in report.steps if step['result'] != PASS]}"
                for what, report in (("the end of update-before alone", ended), ("update-after then", after)) if report.verdict != PASS]


def bookmark_problems():
    """The tabs list goes by in three looks. The heading of the bookmarks is not on the last one."""
    def look(*rows):
        nodes = []
        for number, row in enumerate(rows):
            for label, x in ((row, 0), (f"New tab in {row.partition(',')[0]}", 900))[:2 if ", /" in row else 1]:
                nodes.append(Node(len(nodes), -1, "text", label, frozenset((label,)), (x, number * 100, 100, 90), True, None, False, False, f"e{len(nodes)}", False))
        return Screen(nodes)
    rows, found = bookmark_rows(), []
    for each in (look("Places", "Phone, /sdcard", "Home, /home"), look("Home, /home", "Bookmarks", "one, /1", "two, /2"), look("two, /2", "last, /3", "Tabs", "+ New tab")):
        found += [name for name, _ in rows(each) if name not in found]
    return [] if found == ["one", "two", "last"] else [f"the bookmarks are {found}"]


def leave_behind(app, root):
    """What a failed run leaves: a tab on a server that nobody trusted, two jobs, and unsaved text."""
    work, sftp, sftpgo = "FileXplorerFixtures/test-work/auto", app.servers["sftp"], app.servers["sftpgo"]
    app.tabs, app.connections, app.came = [sftp.address], {"auto-old": ("sftp", True)}, {0: "auto-old"}
    blank = {"verb": "Copy", "plan": [None], "done": 0, "bytes": 0, "skipped": 0, "results": [], "question": None, "rest": None, "open": False,
             "folders": [], "total": 0, "part": None, "working": None, "items": 3, "remote": False}
    where = f"{LOCAL}/{work}/old"
    app.jobs = [blank | {"title": f'Copy "x.txt" → {where}', "status": "Waiting for your choice", "question": ("x.txt", f"{where}/x.txt", False)},
                blank | {"title": f"Copy 3 items → {sftp.address}/auto/old", "status": "Paused"}, blank | {"title": ALIEN, "status": "Paused", "results": [("Done", "a.txt", None)]}]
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
    wrong, one = [], {"transfers": {"M1-sftp", "M1-smb"}}

    def expect(what, right):
        if not right:
            wrong.append(what)

    def not_passed(report):
        return {step["step"]: step["result"] for step in report.steps if step["result"] != PASS}
    with one_world() as (run, app, ours):
        _, report, steps = run("good", "transfers,paste", gone=("M1-sftp", 1e9), only=one)
        expect(f"one step and the end of the run are unclear, and nothing else is played: {not_passed(report)}",
               not_passed(report) == {"M1-sftp": UNCLEAR, "stopped": UNCLEAR} and "paste-log" not in steps and report.verdict == UNCLEAR)
        expect(f"the results say what was not compared: {report.facts}", runner.NOT_COMPARED in report.facts and runner.LOST not in report.facts)
        expect("the other files on the phone are compared", steps.get("end-phone-files") == PASS and "end-files" not in steps)
        expect(f"everything stays: {ours()[:3]}", any(path.startswith("sdcard/") for path in ours()) and any(path.startswith("check/") for path in ours()))
    with one_world() as (run, app, ours):
        beside = app.root / "sdcard/FileXplorerFixtures/other.txt"
        _, report, steps = run("damaged", "transfers", gone=("M1-sftp", 1e9, lambda: beside.write_bytes(b"damaged")), only=one)
        expect(f"damage on the phone is seen without the servers too: {steps}", steps.get("end-phone-files") == FAIL and report.verdict == FAIL)
    with one_world() as (run, app, ours):
        _, report, steps = run("back", "transfers", gone=("M1-sftp", 100), only=one)
        expect(f"when they come back, the run goes on, and the files are compared: {not_passed(report)}",
               steps.get("M1-smb") == PASS and runner.NOT_COMPARED not in report.facts and set(not_passed(report)) == {"M1-sftp"})
    with one_world() as (run, app, ours):
        def lose():
            for path in (app.root / "sdcard/FileXplorerFixtures/test-work/auto").rglob("*"):
                if path.is_file():
                    path.unlink()
        _, report, steps = run("back-lost", "transfers", gone=("M1-sftp", 100, lose), only=one)
        expect(f"a file that was lost meanwhile is found by the step itself, once they are back: {not_passed(report)}, {report.facts}",
               steps.get("M1-sftp") == FAIL and runner.LOST in report.facts and "M1-smb" not in steps and not any(step.startswith("restart-") for step in steps))
    with one_world() as (run, app, ours):
        _, report, steps = run("end", "transfers", gone=("end-files", 1e9), only={"transfers": {"M1-sftp"}})
        expect(f"servers that go away at the end: {not_passed(report)}", not_passed(report) == {"end-files": UNCLEAR} and steps.get("end-phone-files") == PASS
               and "already deleted" in report.facts.get(runner.NOT_COMPARED, ""))
    # In the teardown, with a step of it that fails, so that the runner looks at the servers there
    for step, helper in (("end-app", ("app-processes.sh", "end")), ("end-app", ("remote-route-down.sh",))):
        with one_world() as (run, app, ours):
            _, report, steps = run("teardown", "transfers", stop="M1-sftp", gone=(step, 1e9, lambda helper=helper: app.no_helper.add(helper)), only={"transfers": {"M1-sftp"}})
            expect(f"every step of the teardown is played: {steps}, {report.facts}", {"end-app", "end-phone-files", "end-route"} <= steps.keys() and report.over
                   and runner.NOT_COMPARED in report.facts and steps["end-phone-files"] == PASS and ours())
    # After a lost file
    with one_world() as (run, app, ours):
        _, report, steps = run("lost", "cut-off", fault="a cut-off Replace loses both files", only={"cut-off": {"M11-sftp-lost"}},
                               gone=("cut-off-crashes", 1e9, lambda: app.no_helper.add(("crash-scan.sh", "cut-off"))))
        expect(f"a lost file stays the first reason: {steps}, {report.facts}", steps.get("cut-off-crashes") == UNCLEAR and runner.LOST in report.facts and report.verdict == FAIL
               and "--resume" not in report.facts[runner.NOT_COMPARED])
    # While the runner deletes its own folders
    with one_world() as (run, app, ours):
        _, report, steps = run("partly", "transfers", stop="M1-sftp", gone=("end-clean", 0, lambda: setattr(app, "leaves", True)), only={"transfers": {"M1-sftp"}})
        told = report.facts.get(runner.NOT_COMPARED, "")
        expect(f"the results don't say that nothing was deleted: {steps}, {told}", steps.get("end-clean") == UNCLEAR and "was deleting its own folders" in told and "Nothing was deleted" not in told)
    return wrong


def not_ours(*_, **__):
    raise ScreenError("another session holds the phone")


def one_run(app, keys, folder, everything, sections, clean, before, cut=None, stop=None, short=False, goes_on=False, gone=None, held=False, **parsed):
    clock, fault, app.busy, app.gone = Clock(app), app.fault, 0.0, lambda: False
    app.leaves = False
    secrets = {"password": "pw-secret", "passphrase": "phrase-secret"}
    redact = runner.redactor(secrets, app.lan.private if sections == "lan" else [])
    phone = FakePhone(app, clock.pause)
    device = FakeDevice(app, clock, phone, folder / "pictures", redact)
    fake = FakeRun(phone=phone, device=device, app=App(device, secrets), servers=everything, ports=runner.PORTS,
                   checker=FakeChecker(keys, runner.PORTS["SSH"], app, bool(fault)), report=Report(folder, redact), folder=folder,
                   helpers=HELPERS, bundle=keys, required_tests=runner.REQUIRED, before=before)
    fake.fault, fake.lan, fake.restored = fault, app.lan if sections == "lan" else None, keys.parent / "restored.json"
    fake.short, fake.goes_on = short, goes_on
    if cut:
        cut_at(fake, cut)
    if stop:
        stop_at(fake, stop)
    if gone:
        gone_at(fake, *gone)
    if held:
        device.run = not_ours
    with contextlib.suppress(Cut):
        runner.play(fake, SimpleNamespace(apk=None, clean=clean, keep=False, **parsed), [each for each in sections.split(",") if each])
    for each in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(each, signal.SIG_DFL)      # the runner's teardown ignores them
    return fake.report


def quietly(*args, **more):
    with contextlib.redirect_stdout(io.StringIO()) as said, contextlib.redirect_stderr(io.StringIO()):
        result = play(*args, **more)
    return (*result, said.getvalue())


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


def refused_by_fish():
    """The check of the lines finds what fish does not take."""
    bad = ["(ls) > /tmp/x", "MARK=x", "cd / && B=x && ls $B", "echo $?", "for i in 1 2; do echo $i; done", "if true; then ls; fi", "sh -c 'echo \\\\'"]
    return [f"not found: {line}" for line in bad if not fish_problems([line])] + [f"wrong: {each}" for each in fish_problems(["export B=x && ls $B", "sh -c '(ls) > x; echo $?'"])]


def good_run(sections, answer="text", short=False):
    """Nothing is wrong: every step must pass, the runner's folders must be gone, and no secret written."""
    clean = sections not in (["restore"], ["lan"]) and any(runner.SECTIONS[name][2] for name in sections)      # the others clean nothing up
    report, app, left, written, said = quietly(",".join(sections), clean=clean, answer=answer, short=short)
    problems = [f"{step['step']}: {step['result']}: {step['note']}" for step in report.steps if step["result"] != PASS]
    played = {step["step"] for step in report.steps}
    problems += [f"{step} is {'played with' if short else 'missing without'} --short" for step, section in REPEATED.items() if section in sections and (step in played) == short]
    if sections[0] not in (*runner.FIRSTS, "restart-last"):         # which leaves its files for the second of the pair
        problems += [f"left: {path}" for path in left[:5]]
    if sections == ["datacopy"] and not report.facts["Data copy"].startswith(SAFE):
        problems.append("the results do not say that the data copy is complete")
    problems += [f"{secret} was written" for secret in ("pw-secret", "phrase-secret", "key-secret", LAN) if secret in written + said]
    if shutil.which("fish"):
        problems += fish_problems(app.lines)
    if sections == ["lan"] and answer == "text":
        again, steps = good_run(sections, "key")
        problems += [f"when the server shows its key: {each}" for each in again]
    return problems, len(report.steps)


def with_fine(what):
    """Something that a good app or phone does only sometimes. Every step must pass."""
    report, app, left, _, _ = quietly(FINE[what], what)
    return [f"{step['step']}: {step['result']}: {step['note'][:300]}" for step in report.steps if step["result"] != PASS] \
        + ([] if app.used else ["it never happened"]) + [f"left: {path}" for path in left[:5]]


def with_fault(fault):
    sections, step, stops, *same = FAULTS[fault]

    def hangs(*_):
        raise TimeoutError("the runner hangs")
    signal.signal(signal.SIGALRM, hangs)
    signal.alarm(LIMIT)
    try:
        report, app, left, _, _ = quietly(sections, same[0] if same else fault)
    except TimeoutError:
        return f"not finished in {LIMIT} s: the runner hangs, or this machine is very busy"
    finally:
        signal.alarm(0)
    if app.dark:
        return "the screen was left off"
    if report.steps[-1]["step"] == "quiet":
        return f"a picture or a screen was kept: {report.steps[-1]['note']}"
    failed = [each["step"] for each in report.steps if each["result"] in (FAIL, UNCLEAR)]
    if not app.used and "in the log" not in fault:
        return "the fault never happened"
    if not failed or failed[0] != step:
        notes = [each["note"][:300] for each in report.steps if each["step"] in failed[:1]]
        return f"expected {step} to fail first, but got {failed or 'no failure'} {notes}"
    if report.verdict != FAIL and not next(each for each in report.steps if each["step"] == step)["result"] == report.verdict == UNCLEAR:
        return f"the verdict is {report.verdict}"
    if sections == "datacopy" and report.facts.get("Data copy") != UNSAFE:
        return "the results do not say that the app must not be uninstalled"
    if fault in THERE and not any(path.endswith(THERE[fault]) for path in left):
        return "what was there before the run is gone"
    if sections == "datacopy" and fault not in THERE and left:
        return f"the copy of the app's data is still on the phone: {left[:5]}"
    if fault.startswith(("the paused job is", "the paused job copies")) and not any(" → " in job["title"] and job["status"] == "Paused" for job in app.jobs):
        return "the runner resumed a job on files that are not its own"
    if app.copied_elsewhere:
        return "the terminal listed or copied another folder"
    if fault == "the route does not go down" and "22224" not in report.facts.get("Forwards that may be left", ""):
        return "the results do not say which forwards may be left"
    if ("Files lost or changed" in report.facts) != stops:
        return "the run " + ("went on after a lost file" if stops else "stopped, although no file was lost")
    if sections == "dav-folders" and not stops:
        return rounds_problem(fault, report)
    return None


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
        more = [pool.submit(each) for each in (again_problems, update_again_problems, kept_problems, gone_problems)] if whole and not names else []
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
                                 "the end of update-before alone leaves what update-after needs", "the runner keeps what somebody still needs",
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
