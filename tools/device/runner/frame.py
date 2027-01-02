# SPDX-License-Identifier: AGPL-3.0-or-later
"""What every section shares: the step frame, the helper scripts, and the state of the run."""
import contextlib
import fnmatch
import os
import re
import select
import subprocess
import time
from contextlib import contextmanager

from checks import Unclear, differences, without
from phone import FIXTURES, SHOWN_WORK, WORK, Refused
from report import FAIL, PASS, UNCLEAR
from screen import ScreenError
from world import FilesLost, StepFailed, World, read_all


CODE_WORDS = re.compile(r"\b\w+(Exception|Error)\b|\bE[A-Z]{4,}\b|\berrno\b|\b(java|javax|kotlin|android)\.\w+|\bnull\b|\bSTATUS_\w+")


AWAY = 300                        # seconds without any answer from the test servers, after which the run gives up


class ServersGone(Exception):
    """The test servers don't answer for good. No later step could compare a file, so the run ends."""


class SectionOver(Exception):
    """A step failed, and the rest of the section builds on it."""


NOT_STALLED = "nothing was stalled"       # the script's words when the moment did not come


IDENTITY = "identity-auto.txt"


def installed_apk(folder):
    """The SHA-256 of the APK that was installed during a run, as identity.sh wrote it into its evidence [folder]."""
    found = re.search(r"^installed base\.apk sha256: ([0-9a-f]{64})$", (folder / IDENTITY).read_text(), re.M)
    return found and found[1]


READY = 30                    # seconds in which the command on the server must say that it watches


def first_line(stream, seconds):
    """The first line of a pipe without a buffer, or what came of it in this time."""
    end, line = time.monotonic() + seconds, b""
    while not line.endswith(b"\n") and select.select([stream], [], [], max(0, end - time.monotonic()))[0]:
        if not (more := stream.read(1)):
            break
        line += more
    return line.strip()


def end_processes(*processes):
    for each in processes:
        if each and each.poll() is None:
            each.kill()
            each.wait()


class Run:
    def __init__(self, *, phone, device, app, checker, servers, ports, report, folder, helpers, bundle, required_tests, before=None):
        self.phone, self.device, self.app, self.checker = phone, device, app, checker
        self.servers, self.ports, self.report, self.folder = servers, ports, report, folder
        self.helpers, self.bundle, self.required_tests = helpers, bundle, required_tests
        self.before = before      # the evidence folder of the run before an update
        self.restored = None      # the file that tells what the restore must bring back
        self.lan = None           # the one address outside the test route: see steps_lan.py
        self.apart = None         # a folder in the work folder that is not compared, because its files are too large to read each time
        self.cut_jobs, self.ended = {}, set()     # for the sections about a restart of the phone
        self.world = None
        self.section = None       # the name of the one that runs now, which its log has too
        self.connected = set()
        self.folders = "there"    # the runner's own ones on the servers and the phone: "there", "partly" while they are deleted, or "deleted"
        self.made = []            # what this run made on the phone and must not stay there: a key, or a copy of the app's data
        self.replacing = None     # while a Replace is cut off: a look at the server that fails when neither file is complete there
        self.needs_servers = False      # once the run has looked at the files there
        self.lost = False         # a step found a lost file. No later reason to end the run may hide that
        self.unsettled = False    # a step failed, so a job may still have changed files after the look
        self.short = False        # --short: some steps are not repeated on every server
        self.no_access = False    # all-files access was taken from the app, and did not come back yet
        self.prepared = False     # prepare_app has looked at everything once
        self.only = ()            # with --steps: the steps to play again; only the parts that have them are played
        self.found = set()        # those of them that a part had

    @contextmanager
    def step(self, name, what, alone=False):
        """One line of the report. A failure ends the section, unless the step stands [alone]."""
        started, notes = time.monotonic(), []
        try:
            yield notes
        except (StepFailed, ScreenError, Unclear, FilesLost, Refused, OSError, subprocess.SubprocessError, ValueError, KeyError, IndexError) as problem:
            kept = self.device.evidence(self.folder / f"at-{name}")
            problem = self.after_failure(problem)
            result = UNCLEAR if isinstance(problem, (Unclear, ServersGone)) else FAIL
            text = str(problem) if isinstance(problem, (StepFailed, ScreenError, Unclear, FilesLost, ServersGone)) else repr(problem)
            self.unsettled = True
            self.lost = self.lost or isinstance(problem, FilesLost)
            self.report.add(name, what, result, "; ".join([*notes, text]), time.monotonic() - started, kept)
            if isinstance(problem, (FilesLost, Refused, ServersGone)):
                raise problem
            if not alone:
                raise SectionOver(name) from problem
        else:
            self.report.add(name, what, PASS, "; ".join(notes), time.monotonic() - started)

    def after_failure(self, problem):
        """The problem itself, or a lost file or servers that are gone, which is worse."""
        if isinstance(problem, (FilesLost, Refused)):
            return problem
        if self.world is None:
            return problem if not isinstance(problem, Unclear) or self.servers_answer() else self.gone(problem)
        for last in (False, True):
            try:
                self.settle()
                return problem
            except FilesLost as lost:
                return FilesLost(f"{problem}; {lost}")
            except (StepFailed, Unclear, OSError, subprocess.SubprocessError) as unread:
                if not self.servers_answer():
                    return self.gone(problem)
                if last or isinstance(unread, StepFailed):       # otherwise they may just have come back, so look once more
                    return StepFailed(f"{problem}; and the files could not be compared: {unread}")

    def servers_answer(self):
        """Whether the test servers answer, now or within [AWAY] seconds. Yes for a run that doesn't use them."""
        end = self.device.clock() + AWAY
        while self.needs_servers:
            try:
                self.checker.ssh("true", timeout=30)
                break
            except (Unclear, OSError):
                if self.device.clock() > end:
                    return False
                self.device.pause(10)
        return True

    def gone(self, problem):
        """From here on nothing asks the servers again."""
        self.needs_servers, self.world = False, None
        return ServersGone(f"the test servers did not answer for {AWAY // 60} minutes, so the run stopped in this step. It had: {problem}")

    def settle(self):
        """Look for lost files, and go on from the files that are there."""
        # The answer "Replace" allows that the older file is gone, so only this look tells when the new one is not there either.
        look, self.replacing = self.replacing, None
        try:
            if look:
                look()
        except Unclear:
            self.replacing = look        # the server could not be read, so the next look still has to answer this
            raise
        base = {name: f"{server.address}/auto" for name, server in self.servers.items()} | {"phone": SHOWN_WORK}
        known = self.world.known
        self.world.after_failure(lambda place, path: self.app.may_go(f"{base[place]}/{path}"))
        self.app.tidied += [f"left over, and not deleted: {place}: {path}" for place, path in sorted(self.world.known - known)]

    def wanted(self, steps):
        """Whether a part with these [steps] is played. "M*-sftp" stands for all steps that match it."""
        return not self.only or any(fnmatch.fnmatchcase(each, pattern) for each in self.only for pattern in steps)

    def part(self, act, *steps):
        """A part of a section that doesn't need the others. [steps] are the names of its steps.
        After a failure the app starts again, and the next part goes on."""
        if not self.wanted(steps):
            return
        self.report.part = True
        try:
            if self.unsettled or not self.app.at_ease():
                with self.step(f"restart-{len(self.report.steps)}", "The app starts again, and no file was lost"):
                    self.app.restart()
                    if self.unsettled and self.world:
                        self.app.cancel_left()    # the app goes on with some jobs by itself after a restart
                        self.settle()
                    self.unsettled = False
            act()
        except SectionOver:
            pass
        finally:
            self.report.part = False

    def helper(self, script, *args, timeout=180, folder=None):
        """Run one of the helper scripts next to this folder. They print their own reason. [folder] is another run's evidence folder."""
        done = subprocess.run(["bash", str(self.helpers / script), *args], capture_output=True, timeout=timeout,
                              stdin=subprocess.DEVNULL, env={**os.environ, **({"EVIDENCE_DIR": str(folder)} if folder else {})})
        words = (done.stdout + done.stderr).decode("utf-8", "replace").strip()
        if done.returncode == 1:
            raise StepFailed(f"{script}: {words[-400:]}")
        if done.returncode:
            raise Unclear(f"{script}: {words[-400:]}")
        return words

    def stall_at(self, command, act):
        """Do [act], and stall the route as soon as [command], from Checker.moment, sees what it waits for on the server.
        Gives whether that came. The word goes straight to the script, because a phase can last only milliseconds."""
        watcher = self.checker.start(command)
        stall = None
        try:
            if first_line(watcher.stdout, READY) != b"ready":
                raise Unclear("cannot watch the folder on the server")
            stall = subprocess.Popen(["bash", str(self.helpers / "remote-route-stall.sh"), "start", "--when-told"],
                                     stdin=watcher.stdout, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            act()
            words = stall.communicate(timeout=180)[0].decode("utf-8", "replace").strip()
            if stall.returncode and NOT_STALLED not in words:
                raise Unclear(f"remote-route-stall.sh: {words[-400:]}")
            return stall.returncode == 0
        except BaseException:                    # also a signal: the route must not stand still when nobody knows of it
            end_processes(stall)                 # first the script, or it could still stop the route after this
            if stall:
                with contextlib.suppress(StepFailed, Unclear, OSError, subprocess.SubprocessError):
                    self.helper("remote-route-stall.sh", "end")
            raise
        finally:
            end_processes(watcher)               # it can't end by itself while the route stands still

    def remove_made(self):
        """Remove [made] from the phone, and nothing that was there before."""
        left = []
        for path in reversed(self.made):
            try:
                if path == WORK:
                    if not left:
                        self.phone.shell(f"rmdir {WORK} 2>/dev/null", check=False)      # only when nothing else is in it
                    continue
                self.phone.remove(path)
                if self.phone.exists(path):
                    left.append(path)
            except (Unclear, OSError, subprocess.SubprocessError):
                left.append(path)
        self.made = [path for path in self.made if left and path in (*left, WORK)]
        if left:
            raise StepFailed(f"still on the phone, and private; delete by hand: {', '.join(left)}")

    # Trees

    def server_tree(self, name):
        """What phone-test/auto on this server holds."""
        server = self.servers[name]
        return self.checker.tree(server, "auto") if self.checker.exists(server, "auto") else {}

    def watch(self, *names):
        """Start comparing the phone's work folder and these servers after every step."""
        self.phone.make_folder(WORK)       # the cleanup deletes it, and a missing folder can't be listed
        readers = {"phone": lambda: self.phone.tree(apart=self.apart)}
        for name in names:
            readers[name] = lambda name=name: self.server_tree(name)
        self.world, self.folders = World(readers), "there"

    def outside(self, servers=True):
        """Everything the run must not change: the other fixtures on the phone and, with [servers], on the servers."""
        found = read_all({"phone": lambda: self.phone.tree(FIXTURES, timeout=900, apart=f"test-work/auto/{self.apart}" if self.apart else None)} | {name: lambda server=server: self.checker.tree(server) for name, server in self.servers.items() if servers})
        found = {place: without(tree, "auto" if place != "phone" else WORK[len(FIXTURES) + 1:]) for place, tree in found.items()}
        found["phone"].pop("test-work", None)
        return found

    @staticmethod
    def outside_problems(before, now):
        return [f"{place}: {line}" for place in before for line in differences(before[place], now[place])]

    def picture(self, name, description, hide=(), look=None, private=False):
        self.device.picture(name, description, hide, look, private)
        if look:
            self.report.by_hand(look, [f"pictures/{name}.png"])

    def words(self, what, text, picture=None):
        """An error text of the app. It must not name an exception or an error code. Whether it is clear is for a person to say."""
        self.report.fact(f"Error text, {what}", " ".join(text.split()))
        if picture:
            self.picture(picture, f"An error text: {what}", look=f"Are the words plain, and do they say what can be done? {what}")
        if found := CODE_WORDS.search(text):
            raise StepFailed(f"{what}: the text has {found[0]!r}, which is for programmers: {text}")
