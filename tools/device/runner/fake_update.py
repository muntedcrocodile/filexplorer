# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app and phone for a restart of the phone, an update over unfinished jobs, large archives, and a server that comes back in the dark."""
import json
import re

import steps_large
import uuid

from app import UNREACHABLE
from fake_app import LOCAL
from fake_linux import LinuxApp

STAT = "stat -c '%z|%n' *"
LATE = 11                      # so many files have another change time after a restart
SLOW = 40                      # looks until the app has read the large TAR


class UpdateApp(LinuxApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.boot, self.late_paths = "boot-1", set()
        self.next_fault = None        # the fault that begins only with the second of a pair
        self.reading, self.listing, self.spent, self.limit_told, self.asked_room = 0, None, 0, False, 0

    # A restart of the phone, and an update

    def start_job(self, verb, names, target=None):
        super().start_job(verb, names, target)
        self.jobs[0]["noted"] = [(name, path.stat().st_ctime_ns // 1_000_000) for path, _, name in self.jobs[0]["plan"] if verb != "Delete" and path.is_file()]
        self.jobs[0]["from"] = self.here

    def stop(self):
        super().stop()
        for job in self.jobs:
            if job["status"] == "Paused" and job.get("phase") and "/big/cut-" in job["title"]:
                job["stopped"] = True

    def restart_phone(self):
        self.stop()
        if not self.bad("nobody restarts the phone"):
            self.boot = "boot-2"
        same = self.bad("no change time differs after the restart")
        for job in self.jobs:
            job["rescanned"], job["rest"], job["answers"] = set(), None, 0      # the answer for all conflicts was only in memory
            if job.get("phase") == "installed" and "/cut-running-" in job["title"] and self.bad("the phone restarts too late for the running Replace"):
                self.files(job)[3].unlink()
                job.update(phase=None, plan=[], done=1, status="Completed", results=[("Done", "big.bin", None)])
            elif job.get("phase") and self.bad("the older large file is lost at the restart"):
                self.files(job)[3].unlink()
            if self.reads(job) in ("copy", "replace", "move", "kept") and not same:         # the scan comes after the first job was resumed
                job["rescanned"] = {path.name for path, *_ in [each for each in job["plan"] if each and each[0].is_file()][-LATE:]}
                self.late_paths |= {f"{folder}/{name}" for name in job["rescanned"] for folder in (self.reads(job), *["replaced"] * (self.reads(job) == "replace"))}
                if self.reads(job) == "replace" and self.bad("a Replace keeps an older file that did not change"):
                    job["rescanned"].add(job["plan"][1][0].name)
        self.at_the_break("restart/move", "a file is lost at the restart")

    @staticmethod
    def reads(job):
        """The last part of the folder that the job reads."""
        return job.get("from", "").rpartition("/")[2]

    def tick(self):
        super().tick()
        for job in self.jobs:
            if job["status"] == "Paused" and self.running and "rescanned" not in job and "aside" not in job and self.reads(job) == "replace" and job["plan"]:
                self.cuts_off(job)
            if job["status"] == "Running" and "rescanned" in job:
                if self.reads(job) == "copy" and any(each["status"].startswith("Waiting") for each in self.jobs) and self.bad("the plain copy waits for the question of the other job"):
                    job["status"] = "Paused"
                for kind, fault in (("upload", "the job that goes on at once pauses again"), ("move", "a move pauses again after the restart"), ("copy", "a copy waits for ever when the number of the storage changed"), ("kept", "the paused copy pauses again after the update")):
                    if self.reads(job) == kind and self.bad(fault):
                        job["status"] = "Paused"
        if self.reading:
            self.reading -= 1
        if self.listing:
            self.listing[1] -= 1
            if self.listing[1] <= 0:
                self.listing = None

    REFUSES = {"copy": "a copy refuses files with a later change time", "move": "a move refuses files with a later change time", "kept": "the newer version refuses files with a later change time"}

    def new_tab(self):
        super().new_tab()
        self.dead.discard(len(self.tabs) - 1)

    def cuts_off(self, job):
        """The pause comes while the older version of the first file that waits is aside."""
        source, target, name = job["plan"][0]
        goal, ids = self.real(target), [f".fx-{kind}-{uuid.UUID(int=900)}" for kind in ("stage", "backup")]
        job["aside"] = (name, *ids)
        job["part"] = None
        if self.next_fault == "a pause cuts no file off":
            job["aside"] = None
            return
        if job.get("stage"):
            goal.with_name(job["stage"]).unlink(missing_ok=True)
        goal.rename(goal.with_name(ids[1]))
        goal.write_bytes(source.read_bytes())

    def interrupted(self, job, name, stage, backup):
        named = "" if self.bad("the job does not name the older version of a cut-off file") else f", {backup}"
        old = "" if not named else f" The old file may still be {backup}. It is hidden. To see it, turn on Show hidden entries in Settings. If {name} is missing, rename it to {name}."
        job["results"].append(("Failed", name, f"Interrupted publication. Check {name}, {stage}{named}.{old} Source kept."))
        job["failed"] = job.get("failed", 0) + 1
        self.next(job, None)

    def replace_on_server(self, job):
        super().replace_on_server(job)
        if job.get("phase") == "aside" and "/test-work/" in job["title"]:          # on the phone both renames follow at once
            super().replace_on_server(job)
            if self.bad("the older file is never seen aside, before the restart"):
                return super().replace_on_server(job)
        if job.get("phase") == "installed" and "/test-work/" in job["title"]:       # on the phone the app reads the new file back now, and that takes a while
            job["reads"] = job.get("reads", 0) + 1
            if job["reads"] == 1 and job["plan"]:
                job["holds"] = 12

    def goes_back(self, job):
        if job["phase"] != "installed" or "/test-work/" not in job["title"]:
            return super().goes_back(job)
        source, goal, stage, backup, name = self.files(job)
        job["phase"] = None
        if self.bad("the app deletes the older large file when it goes on"):
            backup.unlink()
        if self.bad("the app cuts the new large file short"):
            goal.write_bytes(goal.read_bytes()[:-1])
        if self.bad("a large Replace makes another file"):
            goal.with_name("big (1).bin").write_bytes(b"part")
        if self.bad("a large Replace is silent about the older file"):
            return self.next(job, name)
        return self.interrupted(job, name, stage.name, backup.name)

    def draw_question(self, job):
        super().draw_question(job)
        if self.reads(job) != "replace":
            return
        if self.bad("Decide later answers the question of a resumed copy"):
            next(node for node in self.nodes if node["label"] == "Decide later")["act"] = lambda: job.update(question=None, status="Running", answer="Replace", rest="Replace")
        source, target, _ = job["plan"][0]
        for node in self.nodes:
            if node["label"].startswith("Existing:"):
                node["label"] = f"Existing: {self.real(target).stat().st_size} B · modified today"
            elif node["label"].startswith("Incoming:"):
                node["label"] = f"Incoming: {0 if self.bad('the question tells a wrong size') else source.stat().st_size} B · modified today"

    def other_now(self, job, path):
        if path.name in job.get("rescanned", ()) and self.reads(job) in self.REFUSES and self.bad(self.REFUSES[self.reads(job)]):
            return True
        changed = "rescanned" in job and self.reads(job) == "upload" and path.stat().st_ctime_ns // 1_000_000 != dict(job["noted"])[path.name]
        return changed and self.bad("a file is refused because its time changed while the job ran") or super().other_now(job, path)

    def advance(self, job):
        """A copy on the phone needs no route to the servers."""
        kept = self.stalled, self.away
        if "/test-work/" in job["title"] and "/big/cut-" in job["title"]:
            self.stalled = self.away = False
        try:
            return self.step(job)
        finally:
            self.stalled, self.away = kept

    def step(self, job):
        if job.get("resumed_then") == "pauses":
            job["status"] = "Paused"
            return None
        if job.pop("resumed_then", None) == "loses":
            for path in self.files(job)[2:4]:
                path.unlink()
            return self.over(job, "big.bin", "Restored big.bin after interrupted publication. Source kept.")
        if job.get("holds") and job["plan"]:
            job["holds"] -= 1
            return None
        source, target, name = job["plan"][0] if job.get("rescanned") and job["plan"] else (None, None, None)
        if name and self.reads(job) == "replace" and not job["rest"] and job.get("answer") is None and self.real(target).exists() and not (job.get("aside") and name == job["aside"][0]):
            job.update(question=(name, target, False), status="Waiting for your choice")
            return None
        if job.get("aside") and name == job["aside"][0] and "rescanned" in job:
            _, stage, backup = job["aside"]
            if self.bad("the older version of a cut-off file is lost when the job goes on"):
                self.real(target).with_name(backup).unlink()
            job["aside"] = None
            if self.bad("a cut-off file ends as if nothing was left over"):
                return self.next(job, name)
            return self.interrupted(job, name, stage, backup)
        if name and self.reads(job) == "replace" and job["rest"] and job["done"] > 60 and not job["answers"]:
            job["answers"] = 1
            if self.bad("the job asks a second time after an answer for all"):
                job["rest"] = None
            elif self.bad("a file that was not cut off says that it was"):
                return self.interrupted(job, name, ".fx-stage-" + "0" * 36, ".fx-backup-" + "0" * 36)
        if name in job.get("rescanned", ()) and not job["part"]:
            if self.reads(job) == "copy" and self.bad("a file is lost when a job goes on"):
                source.unlink()
                return self.next(job, name)
            if self.reads(job) == "replace" and not self.bad("a Replace takes files with a later change time"):
                if self.bad("a Replace loses an older file"):
                    self.real(target).unlink()
                if self.bad("a Replace keeps an older file silently"):
                    return self.next(job, name)
                job["failed"] = job.get("failed", 0) + 1
                advice = "" if self.bad("a Replace does not say how to go on") else " Start this item again."
                job["results"].append(("Failed", name, f"{name} may have changed since you chose Replace, so it was not replaced.{advice} Source kept."))
                return self.next(job, None)
        return super().advance(job)

    def newer(self):
        """The newer version is installed over an older one that left jobs."""
        self.stop()
        self.apk = "0" if self.bad("nobody installs the newer version") else "1"
        for fault, files in (("the update takes a file that was already copied", "check/ssh/phone-test/auto/kept/[!.]*"), ("the update takes the source of the cut-off Replace", "sdcard/FileXplorerFixtures/test-work/auto/cut/new/big.bin")):
            if self.bad(fault):
                next(path for path in self.root.glob(files) if path.is_file()).unlink()
        if self.bad("the update removes the app's data"):
            self.installed = "again"
        for job in self.jobs:
            if job["status"] == "Paused" and self.bad("the newer version starts the paused copy by itself"):
                job["status"] = "Running"
            if job["status"] == "Paused" and self.bad("the newer version forgets a file of the paused copy"):
                job["plan"].pop()
                job["done"] += 1
            if job.get("phase") and self.bad("the newer version forgets the cut-off Replace"):
                job.update(phase=None, plan=[], status="Completed", results=[("Done", "big.bin", None)])
            if job.get("phase") and self.bad("the newer version deletes both files of the Replace"):
                for path in self.files(job)[1:4]:
                    path.unlink(missing_ok=True)
            if job.get("phase"):
                self.unreachable(job)
        if not self.bad("the phone is not restarted after the update"):
            self.restart_phone()

    def unreachable(self, job):
        """The app tried before the network was there. The job waits until somebody taps Resume."""
        if self.bad("the cut-off Replace pauses with other words"):
            job.update(status="Paused", working="The file changed. Choose Resume to go on.")
        for fault, then in (("the cut-off Replace waits for the server until Resume", None), ("the cut-off Replace pauses again after Resume", "pauses"),
                            ("the cut-off Replace loses both files after Resume", "loses")):
            if self.bad(fault):
                job.update(status="Paused", working=UNREACHABLE, resumed_then=then)

    def at_the_break(self, folder, fault):
        files = sorted((self.root / "sdcard/FileXplorerFixtures/test-work/auto" / folder).glob("*"))
        if files and self.bad(fault):
            files[-1].unlink()

    def run_typed(self):
        if "/../jobs/*.json" in self.typed and "cat " in self.typed and any("noted" in job for job in self.jobs):
            folder = self.home.parent / "jobs"
            for old in folder.glob("noted-*.json"):
                old.unlink()
            for number, job in enumerate(job for job in self.jobs if "noted" in job):
                plan = [{"location": {"k": "local", "path": f"{job['from']}/{name}"}, "name": name, "type": "FILE", "device": 113, "changed": changed} for name, changed in job["noted"]]
                if self.bad("the record of a job misses files"):
                    plan.pop()
                first = {"status": "QUEUED", "title": job["title"], "created": max(changed for _, changed in job["noted"]) + 12_000,
                         "results": [{"name": name, "outcome": outcome.upper(), "message": note} for outcome, name, note in job["results"]]}
                lines = ['["FXJ",3]', *(f"00000000 00000000 {json.dumps(each)}" for each in (first, {"changes": [[["plan"], plan]]}, {"status": "PAUSED"}))]
                (folder / f"noted-{number}.json").write_text("\n".join(lines) + "\n")
        return super().run_typed()

    def over(self, job, name, failure=None):
        if "/cut-left-" in job["title"] and self.bad("the newer version takes the source when it ends the Replace"):
            self.files(job)[0].unlink()
        super().over(job, name, failure)

    # The dark

    def wait_for_server(self, job):
        if not self.away and self.dark and self.bad("a cut-off Replace goes on only when the screen is on"):
            return None
        if not self.away and self.dark and self.bad("a cut-off Replace stays aside in the dark"):
            job.pop("late", None), job.pop("waits", None)
            return self.lost(job)
        return super().wait_for_server(job)

    # Large archives

    def is_large(self, address):
        return address.rpartition("/")[2].startswith("large.") or address.endswith("large.tar.gz!/")

    def open(self, path, folder):
        if path.name == "large.tar.gz" and not self.selected and self.bad("a tap on a large archive does nothing"):
            return None
        if not self.selected and not folder and path.name.endswith(".tar.gz"):
            before = self.here
            self.move_to(self.under(path.name) + "!/")
            if path.name.startswith("large."):
                self.listing = [before, SLOW]
            return None
        return super().open(path, folder)

    def draw_explore(self):
        if self.listing:
            self.node("Refresh", lambda: None, x=700, y=100, width=90)
            self.node(f"Location {self.here}", x=0, y=200, width=1400)
            return self.node("Listing…")
        super().draw_explore()
        if self.here.endswith("large.tar.gz!/") and self.bad("a large archive does not show one of its files"):
            self.nodes = [node for node in self.nodes if "part5.bin" not in node["label"]]
        if self.here.endswith("many.zip!/") and self.bad("an archive with many files shows fewer"):
            self.nodes = [node | {"label": re.sub(r"^\d+ shown", "3 shown", node["label"])} for node in self.nodes]
        return None

    def draw_extract(self, name):
        if self.reading:
            self.node(f"Extract {name}")
            self.node(steps_large.READING)
            return self.node("Cancel", self.leave_reading)
        super().draw_extract(name)
        if "GiB" not in self.text:
            self.text["GiB"] = "8"
        self.field("GiB")
        if self.limit_told and not self.bad("the limit is not explained"):
            self.node("This archive expands to 9.0 GB, more than the limit of 8.0 GB. Raise the limit to extract it.")
        return None

    def show(self, *top):
        if top and top[0] == "extract" and "large.tar.gz" in str(top):
            self.reading = SLOW
        elif not top:
            self.limit_told = False
            self.text.pop("GiB", None)
        super().show(*top)

    def leave_reading(self):
        self.reading = 0
        if self.bad("the app reads on after Cancel"):
            self.spent = 1
        if self.bad("Cancel waits until the archive is read"):
            self.clock.now += 30
        self.show()

    def extract(self, address, copy):
        name = address.rpartition("/")[2]
        if self.is_large(name) and int(self.text.get("GiB", 8)) * steps_large.GIB < steps_large.PARTS * steps_large.GIB:
            self.limit_told = True
            return None
        super().extract(address, copy)
        job = self.jobs[0]
        self.appeared_files(job, name)
        return None

    def appeared_files(self, job, name):
        files = [each for each in job["plan"] if each[0].is_file()]
        if name.startswith("many.") and self.bad("one of many files is wrong"):
            files[-1][0].write_bytes(b"wrong")
        if name.startswith("many.") and self.bad("one of many files is missing"):
            job["plan"].remove(files[-1])
        if name.startswith("large.") and "/whole" in job["place"] and self.bad("a large file is cut short"):
            files[-1][0].write_bytes(files[-1][0].read_bytes()[:-1])
        if name.startswith("many.") and self.bad("the app is killed by its memory"):
            self.pid += 1

    def cancel(self, job):
        if job["verb"] == "Extract" and "large.zip" in job["title"]:
            part = next(self.real(goal) for path, goal, _ in job["plan"] if path.is_file())
            stage = part.with_name(job["stage"]) if job.get("stage") else None
            if self.bad("Cancel leaves a hidden part"):
                part.with_name(".fx-stage-left").write_bytes(b"part")
            elif self.bad("Cancel leaves half a file under its name"):
                part.write_bytes(b"part")
            if stage:
                stage.unlink(missing_ok=True)
            if self.bad("a cancelled extraction takes long to stop"):
                self.clock.now += 30
            if self.bad("a cancelled extraction works on"):
                self.spent = 1
            job.update(status="Cancelled", question=None, part=None)
            return None
        return super().cancel(job)

    # agent-device and adb

    def command(self, *args, stdin=None):
        if args[0] == "back" and self.listing:
            before = self.listing[0]
            self.listing = None
            if self.bad("Back does nothing while an archive opens"):
                self.listing = [before, 200]
                return ""
            self.move_to(before)
            return ""
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if command == "cat /proc/sys/kernel/random/boot_id":
            return 0, f"{self.boot}\n"
        if "for each in .fx-backup-*; do [ -e" in command:
            folder = self.real(LOCAL + command.split("'")[1].removeprefix("/sdcard"))
            for _ in range(400):
                self.tick()
                if any(folder.glob(".fx-backup-*")):
                    return 0, "".join(f"{path.stat().st_size}|./{path.name}\n" for path in folder.iterdir())
            return 0, "over\n"
        if command == "stat -c %d /storage/emulated/0":
            return 0, "113\n" if self.boot == "boot-1" or self.bad("the number of the storage stays") else "108\n"
        if command.startswith("df -k"):
            self.asked_room += 1
            free = 6 if self.bad("the phone has little room") or self.asked_room == 2 and self.bad("the archives take the last room") or self.asked_room == 3 and self.bad("a cancelled extraction takes the last room") else 200
            return 0, f"Filesystem 1K-blocks Used Available Use% Mounted on\n/dev/fuse 999999999 1 {free * 1024 * 1024} 1% /storage/emulated\n"
        if command.startswith("cat /proc/") and command.endswith("/stat"):
            ticks = int(self.clock() * (90 if self.spent else 2))
            return 0, f"{self.pid} (d.e filexplorer) S {' '.join(['1'] * 10)} {ticks} 0 0 0\n"
        if command in steps_large.OTHERS or command.startswith("grep -E 'MemTotal"):
            return 0, "MemTotal: 8000000 kB\nMemAvailable: 3000000 kB\n90\n"
        if command.startswith("dumpsys meminfo") and self.bad("the phone does not tell the memory"):
            return 1, ""
        code, output = super().shell(command, stdin)
        if command.endswith(STAT):
            folder = command.partition(" && ")[0].rpartition("/")[2].rstrip("'")
            late = set(self.late_paths)
            if folder == "upload" and self.boot != "boot-1" and self.running and (job := next(each for each in self.jobs if self.reads(each) == folder))["plan"] and self.bad("the media scan comes while the job runs"):
                late |= {f"{folder}/{name}" for name, _ in job["noted"]} if job["done"] > 30 else set()
            lines = []
            for line in output.splitlines():
                time, _, name = line.partition("|")
                if f"{folder}/{name}" in late:
                    time = re.sub(r"\.(\d{3})", lambda found: f".{(int(found[1]) + 10) % 1000:03}", time)
                lines.append(f"{time}|{name}")
            output = "\n".join(lines) + "\n"
        return code, output
