# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's jobs. They copy, move and delete real files a little at every look, and somebody can pause, cut off and resume them."""
import os
import shutil
import uuid

from app import UNREACHABLE
from stand_in.places import LOCAL, ZEROS

CHUNK = 400_000
ORDER = {"Failed": 0, "Skipped": 1, "Done": 2}
CLOSED, FORGOTTEN = 5, 10    # seconds: an idle server closes the connection; the app stops using it
SAID = "The connection to 127.0.0.1 failed while working on /phone-test/auto."
LOST = "Connection lost"
WAITING = "Connection lost. Trying to put the old big.bin back."
OFFER = "big.bin may be missing on the server. When the server can be reached, choose Resume to try to restore the old file. Check the job result."
PATIENCE = 30                     # looks until a job pauses that waits for its server
HOLDS = 12                        # looks for which the app reads a large file back
LATE = 11                         # so many files have another change time after a restart of the phone
KEPT = "Replaced. Source kept, because it may be the same file under another address"
REFUSES = {"copy": "a copy refuses files with a later change time", "move": "a move refuses files with a later change time", "kept": "the newer version refuses files with a later change time"}
PAUSES = {"upload": "the job that goes on at once pauses again", "move": "a move pauses again after the restart",
          "copy": "a copy waits for ever when the number of the storage changed", "kept": "the paused copy pauses again after the update"}


class Job(dict):
    """What was never set is None."""
    def __missing__(self, key):
        return None


def advice(older, newer, phase):
    """The app's words about hidden files that are left."""
    if phase == "writing":
        return " It may be unfinished and is hidden. To see it, turn on Show hidden entries in Settings. big.bin was not replaced."
    if phase == "installed":
        return f" The old file may still be {older}. It is hidden. To see it, turn on Show hidden entries in Settings."
    return f" The old file may be {older}, the new one {newer}. Both are hidden. To see them, turn on Show hidden entries in Settings. If big.bin is missing, rename one of them to big.bin."


class Jobs:
    def begin(self):
        self.jobs, self.count, self.stages, self.cuts = [], 0, 0, 0
        self.away = self.stalled = False             # the route to the servers is down, or stands still
        self.asked_at, self.next_fault, self.late_paths = 0.0, None, set()        # when the app last asked a server; the fault that begins only with the second run

    def end_app(self):
        replaced = [job for job in self.jobs if job["status"] == "Running" and job["phase"]]
        if replaced and self.bad("both files of a Replace are lost at the stop"):
            for path in self.parts(replaced[0])[1:4]:
                path.unlink(missing_ok=True)
        others = list(self.real(f"{LOCAL}/FileXplorerFixtures/test-work/auto").rglob("d.bin"))
        if others and self.bad("another file is lost at the stop"):
            for path in others:
                path.unlink()
        for job in self.jobs:
            if job["status"] not in ("Running", "Paused"):
                continue
            running = job["status"] == "Running"
            if job["phase"] and (running or "/big/cut-" in job["title"]):
                job["stopped"] = True
            if job["part"] and job["verb"] in ("Copy", "Move", "Extract"):
                job.update(cut=job["stage"], stage=None, bytes=max(0, job["bytes"] - job["part"]), part=None)
            job.update(recovered=running, resumed=True)
            if job["container"] and self.secret_of(job["container"]):
                job.update(asks=job["container"], wrong=False)
            if running and self.bad("a job that was running waits after a restart") or not running and self.bad("a paused job goes on after a restart"):
                job["status"] = "Paused" if running else "Running"

    # A new job

    def new_job(self, verb, title, **more):
        self.jobs.insert(0, Job({"verb": verb, "title": title, "status": "Running", "plan": [(None, None, None)], "results": [], "folders": [], "done": 0, "items": 1,
                                 "bytes": 0, "total": 0, "failed": 0, "skipped": 0, "looks": 0} | more))
        self.selected = []
        return self.jobs[0]

    def start_job(self, verb, names, target=None):
        source, container, far, plan = self.here, self.container_of(self.here), self.server_of(self.here), []
        tops = [(self.real(self.under(name)), name) for name in names]
        if verb == "Delete":
            plan = [(top, None, name) for top, name in tops]
        else:
            for top, _ in tops:
                plan += [(path, f"{target}/{path.relative_to(self.real(source))}", str(path.relative_to(self.real(source)))) for path in [top, *(sorted(top.rglob("*")) if top.is_dir() else [])]]
        files = [(path, name) for path, goal, name in plan if goal and path.is_file()]
        hidden = [path for path, _ in files if "/hidden" in source and self.blind(path)]
        plan = [each for each in plan if each[0] not in hidden]
        options = self.noted["options"] if self.noted else {}
        what = f'"{names[0]}"' if len(names) == 1 else f"{len(names)} items"
        job = self.new_job(verb, f"{verb} {what}" + (f" → {target}" if target else ""), plan=plan, items=len(plan), total=sum(path.stat().st_size for path, _ in files),
                           folders=[top for top, _ in tops if verb == "Move" and top.is_dir() and not hidden], hidden=hidden, source=source, remote=far is not None,
                           keeps=far == "webdav" or source.startswith("content://"),        # the app never deletes these source folders
                           times=options.get("Keep modification times where supported", True) or self.bad("an option for one paste has no effect"),
                           noted=[(name, path.stat().st_ctime_ns // 1_000_000) for path, name in files],
                           accepted={str(path): self.identity(path) for path, _ in files} if not container else {})      # the archive can change, and not the files in it
        if container:
            job.update(container=container, mark=self.mark(container))
            if self.secret_of(container) and (self.locked(container) or self.bad("a job asks for a password that the tab has")) and not self.bad("a job needs no password"):
                job["asks"] = container
            if self.server_of(container) and self.bad("the archive is downloaded again"):
                self.stage(container)
        if target and self.server_of(target) == "rclone" and not self.bad("rclone writes"):
            self.give_up(job, names[0], "This server cannot take files safely.")
        return job

    @staticmethod
    def identity(path):
        """How a job knows a file again."""
        now = path.stat()
        return now.st_size, now.st_mtime_ns, now.st_ino

    @staticmethod
    def reads(job):
        """The name of the folder that the job reads."""
        return (job["source"] or "").rpartition("/")[2]

    # A little work at every look

    def tick(self):
        for job in self.jobs if self.running else ():
            self.before_work(job)
            if job["status"] == "Running" or job["status"] == "Paused" and (self.bad("a paused job goes on") or job["verb"] == "Extract" and self.bad("a paused extraction goes on")):
                self.advance(job)
        self.passes()

    def before_work(self, job):
        """What a pause or a restart of the phone does to a job. See phone.py."""
        kind = self.reads(job)
        if job["status"] == "Paused" and kind == "replace" and job["rescanned"] is None and job["aside"] is None and job["plan"]:
            self.pause_cuts_off(job)
        if job["status"] == "Running" and job["rescanned"] is not None and (
                kind == "copy" and any(each["question"] for each in self.jobs) and self.bad("the plain copy waits for the question of the other job") or self.bad(PAUSES.get(kind))):
            job["status"] = "Paused"

    def advance(self, job):
        if not job["plan"]:
            return self.end(job)
        source, target, name = job["plan"][0]
        job["looks"] += 1
        if job["asks"] or self.stands_still(job, target, name):
            return None
        if job["verb"] in ("Create", "SHA-256"):
            return self.at_once(job)
        job["working"] = name if job["waits"] is None else job["working"]
        if job["container"] and not self.archive_still_there(job, source):
            return None
        if job["recovered"] and not source.exists():           # the clean-up took it while the app was closed
            return self.give_up(job, name, "Not found")
        if job["verb"] == "Delete":
            return self.delete_next(job, source, name)
        goal = self.real(target)
        if source.is_dir():
            return self.make_folder(job, source, target, name)
        if not os.access(source, os.R_OK):
            return self.fail(job, name, "java.io.IOException: EACCES" if self.bad("an error text names an exception") else "Your account on the server is not allowed to do this with this item.")
        if job["rescanned"] is not None and (done := self.after_phone_restart(job, source, goal, name)):
            return done
        if self.other_now(job, source):
            return self.refuse(job, source, goal, name)
        if "/cut-" in target and "big" in name and (job["phase"] or job["answer"] == "Replace"):
            return self.replace_by_phases(job)
        if job["cut"] and self.cut_off(job, name, goal):
            return None
        if self.cuts == 1 and not job["recovered"] and job["verb"] == "Move" and "big" in name and self.bad("the second move does not arrive"):
            return self.fail(job, name, "No space left. Source kept.")
        return self.write(job, source, target, goal, name)

    def stands_still(self, job, target, name):
        """Whether nothing happens now: the job waits for its server, or reads a large file."""
        target = target or ""
        if job["resumed_then"] or job["holds"]:
            job["holds"] = max(0, (job["holds"] or 0) - 1)
            return self.after_resume(job)
        far = job["remote"] or self.server_of(target)
        if far and (self.stalled or self.away) and job["waits"] is None:
            return True
        if "/out07/" in target and "again" in job["title"] and self.bad("one round stands still"):
            job["until"] = job["until"] or self.clock() + 60
            return self.clock() < job["until"]
        return (self.dark and self.bad("the copy stops with the screen off") or "small.txt" in job["title"] and self.bad("the connection is dead after a stall")
                or "seed-src" in job["title"] and self.bad("the paused job does not go on")
                or "many.zip" in job["title"] and job["done"] > 5 and self.bad("an extraction takes too long")
                or "one-name.zip" in job["title"] and job["looks"] < 5                       # these are large, so they take a while
                or target.endswith("/auto/wait/big.bin") and job["looks"] < 30
                or target.endswith("/grid/pics/big.bin") and job["remote"] and self.clock() < job.setdefault("begun", self.clock()) + 25)

    def make_folder(self, job, source, target, name):
        goal = self.real(target)
        if goal.is_dir() and not job["rest"] and not job["answer"]:
            return self.wait_for_answer(job, goal.name, target, True)
        if not (source.name == "none" and self.bad("an empty folder is lost")):
            goal.mkdir(exist_ok=True)
        job["answer"] = None
        kept = job["verb"] == "Move" and job["keeps"] and not self.bad("a move out of a document folder leaves a folder silently")
        return self.next(job, name, "Source folder kept" if kept else None)

    def wait_for_answer(self, job, name, target, folder=False):
        job.update(question=(name, target, folder), status="Waiting for your choice")
        self.request()

    def write(self, job, source, target, goal, name):
        """A piece of one file. The last one brings it under its name."""
        half, kind = "big" in name and "half a" in str(self.fault), "move" if job["verb"] == "Move" else "upload"
        answer = (job["answer"] or job["rest"]) if goal.exists() and not (half and job["part"]) else None
        if goal.exists() and not answer and not (half and job["part"]):
            if not self.bad("replaces without asking"):
                return self.wait_for_answer(job, goal.name, target)
            answer = "Replace"
        chosen, job["answer"] = answer, None
        if answer == "Skip" and not self.bad("Skip replaces"):
            job["skipped"] += 1
            job["results"].append(("Skipped", name, None))
            return self.next(job, None)
        if answer == "Keep both" and not self.bad("Keep both replaces"):
            goal = next(free for number in range(1, 99) if not (free := goal.with_name(f"{goal.stem} ({number}){goal.suffix}")).exists())
            answer = None
        if answer and self.bad_move(job, source, goal, name):
            return None
        if self.idles(target) and self.idle_failed(job, goal, name, "replace" if answer else kind):
            return None
        job["part"] = (job["part"] or 0) + CHUNK
        job["stage"] = job["stage"] or self.new_stage()
        stage, size = goal.with_name(job["stage"]), source.stat().st_size
        if job["part"] < size:
            job.update(answer=chosen, bytes=job["bytes"] + CHUNK)
            (goal if half and self.bad("half a file under its name") else stage).write_bytes(source.read_bytes()[:job["part"]])
            if size > 2_000_000 and "big" in name and job["verb"] == "Move" and self.bad("both ends lack the file"):
                source.unlink()
                job["plan"] = []
            return None
        job.update(bytes=job["bytes"] + size - (job["part"] - CHUNK), stage=None)
        stage.unlink(missing_ok=True)
        goal.write_bytes(source.read_bytes())
        if job["times"]:
            os.utime(goal, ns=(source.stat().st_atime_ns, source.stat().st_mtime_ns))
        self.count += 1
        self.happens(f"file {self.count}", goal)
        self.happens("any file", job, source, goal, name)
        return self.next(job, name, self.take_source(job, source, goal, answer) if job["verb"] == "Move" else None)

    def take_source(self, job, source, goal, replaced):
        """The end of a move. Gives what the job says about the source."""
        if replaced and job["remote"] and not self.bad("the source goes after Replace"):
            return KEPT
        if replaced and not job["remote"] and self.bad("Replace leaves the source on the phone"):
            return None
        if not self.bad("a moved file stays") and not ("from-document" in job["title"] and source.name == "single.txt" and self.bad("a move out of a document folder leaves a file")):
            source.unlink()
            if self.count > 20 and self.bad("a moved file is lost"):
                goal.unlink()
        return None

    def bad_move(self, job, source, goal, name):
        """A move that replaces a file, and is called done without having done it."""
        if job["verb"] != "Move" or name != "m.bin":
            return False
        loses = not job["remote"] and self.bad("Replace loses both on the phone")
        if not loses and not self.bad("Replace from the server leaves the old contents" if job["remote"] else "Replace changes nothing on the phone"):
            return False
        for path in (source, goal) if loses else ():
            path.unlink()
        return self.next(job, name, KEPT if job["remote"] else None)

    def new_stage(self, kind="stage"):
        self.stages += kind == "stage"
        return f".fx-{kind}-{uuid.UUID(int=self.stages)}"

    def next(self, job, name, note=None):
        job["plan"].pop(0)
        job.update(part=None, phase=None, done=job["done"] + 1)
        if name and job["verb"] != "Extract":
            job["results"].append(("Done", name, note))
        if not job["plan"]:
            self.end(job)
        return True

    def fail(self, job, name, words):
        """This file failed, and the job goes on."""
        job["failed"] += 1
        job["results"].append(("Failed", name, words))
        return self.next(job, None)

    def give_up(self, job, name, words):
        """The job ends here."""
        job.update(status="Failed", plan=[], phase=None, failed=1, results=[("Failed", name, words)])

    def end(self, job):
        if job["status"] == "Failed":
            return
        if job["hidden"] and job["verb"] == "Move" and self.bad("a move deletes files that Android hides"):
            shutil.rmtree(job["hidden"][0].parent)
        keeps = job["keeps"] and not ("from-document" in job["title"] and self.bad("a move out of a document folder deletes the folders"))
        for folder in job["folders"] if not keeps and self.fault != "a moved file stays" else ():
            if folder.exists() and not any(path.is_file() for path in folder.rglob("*")):
                shutil.rmtree(folder)
        if job["verb"] == "Extract":
            self.end_extraction(job)
        if self.bad("the job has a problem"):
            job["failed"] = 1
        job["status"] = "Completed with problems" if job["failed"] else "Completed"

    def delete_next(self, job, source, name):
        if name.startswith("round-") and "/phone-test/auto/dav" in str(source) and self.bad_delete(job, source):
            return None
        if self.idles(self.here) and self.idle_failed(job, None, name, "delete"):
            return None
        shutil.rmtree(source) if source.is_dir() else source.unlink()
        neighbours = [path for path in sorted(source.parent.rglob("*")) if path.is_file()]
        if neighbours and self.bad("delete takes a neighbour"):
            neighbours[0].unlink()
        return self.next(job, name)

    def bad_delete(self, job, top):
        """Folders inside folders on WebDAV. Gives True when the folder itself stays."""
        if self.bad("folders inside folders stay") or top.name == "round-3" and not self.used and self.bad("only the third round leaves folders"):
            # All files go, but of the folders only those without a folder inside. Then every folder above is kept.
            for path in [path for path in top.rglob("*") if path.is_file()]:
                path.unlink()
            for path in [path for path in top.rglob("*") if not any(path.iterdir())]:
                path.rmdir()
            for path in [top, *sorted(top.rglob("*"))]:
                name = str(path.relative_to(top.parent))
                job["results"].append(("Skipped", name, "Kept because a child could not be deleted") if any(path.iterdir()) else
                                      ("Failed", name, f"Folder changed before deletion: /phone-test/auto/dav/{name}"))
            job["failed"] = 1
            return self.next(job, None)
        if self.bad("a folder is gone only in the app"):
            self.unseen = top
            return self.next(job, top.name)
        self.happens("round", job, top)
        return False

    # Files that are not what the job accepted

    def other_now(self, job, path):
        """Whether the file is not the one that the job accepted, so that it must stay."""
        if "/folders/resume/" in str(path) and self.blind(path):
            if self.bad("a job deletes files that Android hides now"):
                path.unlink()
            return True
        if path.name in (job["rescanned"] or ()) and self.bad(REFUSES.get(self.reads(job))):
            return True
        if job["rescanned"] is not None and self.reads(job) == "upload" and path.stat().st_ctime_ns // 1_000_000 != dict(job["noted"])[path.name] \
                and self.bad("a file is refused because its time changed while the job ran"):
            return True
        return self.identity(path) != (job["accepted"] or {}).get(str(path), self.identity(path)) and not self.bad("a job takes a document that was replaced")

    def refuse(self, job, source, goal, name):
        if job["cut"]:
            goal.with_name(job.pop("cut")).unlink(missing_ok=True)
        silent = "a job is silent about files that Android hides now" if "/folders/resume/" in str(source) else "a job is silent about a replaced document"
        return self.next(job, None) if self.bad(silent) else self.fail(job, name, "Source changed before copying. Source kept.")

    # A server that closes an idle connection

    def idles(self, address):
        return self.server_of(address) == "webdav" and "/auto/idle" in address

    def request(self):
        self.asked_at = self.clock()

    def broken(self, kind):
        """Whether a change of this [kind] in the active tab goes over a connection that the server has closed."""
        age = self.clock() - self.asked_at
        self.request()
        return CLOSED < age < FORGOTTEN and (self.bad(f"an idle connection fails: {kind}") or age > 8 and self.bad(f"an idle connection fails late: {kind}"))

    def idle_failed(self, job, goal, name, kind):
        if kind == "replace":
            for fault, hides, words in (("Replace loses the old file", False, ""), ("Replace hides the old file", True, ""), ("Replace names where the old file is", True, " Check .fx-backup-1")):
                if self.bad(fault):
                    goal.rename(goal.with_name(".fx-backup-1")) if hides else goal.unlink()
                    self.give_up(job, name, SAID + words)
                    return True
        if not self.broken(kind):
            return False
        self.give_up(job, name, SAID)
        return True

    # A file that was being written when the app was stopped

    def cut_off(self, job, name, goal):
        """The app never writes over a part that it cannot know to be its own, so mostly the job ends there.
        Every second time the stand-in finds that nothing was in the way, and goes on."""
        stage = goal.with_name(job.pop("cut"))
        if job["verb"] == "Extract":            # knows its own parts
            stage.unlink(missing_ok=True)
            return False
        self.cuts += 1
        if self.cuts % 2 == 0:
            if not self.bad("a part stays after the job went on"):
                stage.unlink(missing_ok=True)
            return False
        if self.bad("a job says Completed without the file"):
            stage.unlink()
            return self.next(job, name)
        if job["verb"] == "Move" and self.bad("the source goes although the move stopped"):
            job["plan"][0][0].unlink()
        return self.fail(job, name, f"Interrupted write. Check {stage.name}. Source kept.")

    # A Replace that goes phase by phase, and that a lost route or a force-stop cuts off

    def route(self, up):
        self.away, self.stalled = not up, False
        for job in self.jobs if self.away and self.running else ():
            if job["status"] == "Running" and job["phase"]:
                if job["phase"] in ("whole", "aside") and not (job["phase"] == "aside" and self.bad("a cut-off Replace gives up without the server")):
                    if not self.bad("a cut-off Replace never ends"):
                        job.update(waits=0, working=WAITING)
                else:
                    self.lost(job)

    def parts(self, job):
        """The new file on the phone, and the three names at the target."""
        source, target, name = job["plan"][0]
        goal = self.real(target)
        return source, goal, *(goal.with_name(each) for each in job["ids"]), name

    def replace_by_phases(self, job):
        if job["waits"] is not None:
            return self.wait_for_server(job)
        if job.pop("stopped", False):
            return self.back_after_stop(job)
        if not job["phase"]:
            job.update(phase="writing", got=0, answer=None, ids=[self.new_stage(), self.new_stage("backup")])
        source, goal, stage, backup, name = self.parts(job)
        on_phone = "/test-work/" in job["title"]
        if job["phase"] == "writing":
            job["got"] += CHUNK
            data = source.read_bytes()
            stage.write_bytes(data[:job["got"]])
            job.update(bytes=min(job["got"], len(data) - 1), phase="whole" if job["got"] >= len(data) else "writing")
        elif job["phase"] == "whole":
            goal.rename(backup)
            job["phase"] = "aside"
            if on_phone or self.bad("the older file is never seen aside"):       # on the phone both renames follow at once
                self.replace_by_phases(job)
        elif job["phase"] == "aside":
            stage.rename(goal)
            job.update(phase="installed", holds=HOLDS * on_phone)                # on the phone the app reads the new file back now, and that takes a while
            if on_phone and self.bad("the older file is never seen aside, before the restart"):
                job["holds"] = 0
                self.replace_by_phases(job)
        else:
            backup.unlink()
            self.finish(job, name)

    def finish(self, job, name, failure=None):
        """The file is done, or it failed with these words."""
        job["bytes"] = job["total"]
        self.happens("a Replace ends", self.parts(job)[0])
        return self.fail(job, name, failure) if failure else self.next(job, name)

    def wait_for_server(self, job):
        """The job tries again and again, and then pauses. When the server is back, it puts the older file back."""
        _, goal, stage, backup, name = self.parts(job)
        if not self.away and self.dark and self.bad("a cut-off Replace goes on only when the screen is on"):
            return None
        if self.away:
            job["waits"] += 1
            if job["waits"] > PATIENCE and not self.bad("a cut-off Replace never pauses"):
                message = "" if self.bad("a cut-off Replace pauses without a word") else f"{OFFER} The old file may be hidden as {backup.name} in {backup.parent.name}."
                job.update(status="Paused", waits=0, late=True, working=message)
            return None
        late = job.pop("late", False)
        job["waits"] = None
        damage = self.change("when")
        if job["phase"] == "whole" or damage and damage[0] == f"lost on {self.server_of(job['plan'][0][1])}" or self.bad("a cut-off Replace stays aside when the server is back") \
                or late and self.bad("Resume does not put the older file back") or self.dark and self.bad("a cut-off Replace stays aside in the dark"):
            return self.lost(job)
        backup.rename(goal)
        return self.finish(job, name, f"Restored big.bin after interrupted publication. Source kept. Check {stage.name}.")

    def lost(self, job):
        """No answer comes any more. The app can only say what may be there."""
        if self.bad("a cut-off Replace never ends"):
            return None
        source, goal, stage, backup, name = self.parts(job)
        phase = job["phase"]
        self.happens(f"lost while {phase}", source, goal, stage, backup)
        if phase == "aside":
            self.happens(f"lost on {self.server_of(job['plan'][0][1])}", goal, stage, backup)
        words = {"writing": [stage.name], "installed": ["big.bin", backup.name]}.get(phase, ["big.bin", backup.name, stage.name])
        said = advice(backup.name, stage.name, phase)
        if phase == "installed" and self.bad("a cut-off Replace takes the name away again"):
            goal.rename(stage)
            words, said = [*words, stage.name], advice(backup.name, stage.name, "aside")
        return self.finish(job, name, f"{LOST}. Check {' and '.join(words)}. Source kept.{said}")

    def back_after_stop(self, job):
        """After a force-stop: what the app does with the files that it finds."""
        _, goal, stage, backup, name = self.parts(job)
        if job["phase"] == "writing":
            return self.finish(job, name, f"Interrupted write. Check {stage.name}. Source kept.{advice('', '', 'writing')}")
        if job["phase"] == "whole":
            if self.bad("a cut-off Replace says Completed with the older file"):
                stage.unlink()
                return self.finish(job, name)
            return None                                # its own complete file: it goes on
        if job["phase"] == "aside":
            if self.server_of(job["plan"][0][1]) == "webdav" and self.bad("a cut-off Replace loses both files on WebDAV"):
                backup.unlink()
                stage.unlink()
            elif not self.bad("a cut-off Replace says that the original is back"):
                backup.rename(goal)
            return self.finish(job, name, f"Restored big.bin after interrupted publication. Source kept. Check {stage.name}" + (f" and {backup.name}." if backup.exists() else "."))
        if "/test-work/" in job["title"]:
            self.happens("large goes on", goal, backup)
            return self.next(job, name) if self.bad("a large Replace is silent about the older file") else self.interrupted(job, name, stage.name, backup.name)
        if self.bad("a cut-off Replace damages the new file"):
            goal.write_bytes(goal.read_bytes()[:-1])
        silent = self.bad("an old file that stays after a restart is hidden, and the result does not say so")
        if silent or self.bad("an old file stays after a restart"):
            return self.finish(job, name, f"Interrupted publication. Check big.bin, {backup.name}.{'' if silent else advice(backup.name, '', 'installed')} Source kept.")
        if not self.bad("a cut-off Replace says Completed and leaves the backup"):
            backup.unlink()
        return self.finish(job, name)

    def interrupted(self, job, name, stage, backup):
        return self.fail(job, name, f"Interrupted publication. Check {name}, {stage}, {backup}. The old file may still be {backup}. It is hidden. "
                         f"To see it, turn on Show hidden entries in Settings. If {name} is missing, rename it to {name}. Source kept.")

    # Jobs over a restart of the phone, and over an update

    def pause_cuts_off(self, job):
        """The pause comes while the older version of the first file that waits is aside."""
        source, target, name = job["plan"][0]
        goal, job["part"], job["aside"] = self.real(target), None, ()
        if self.next_fault == "a pause cuts no file off":
            return
        if job["stage"]:
            goal.with_name(job["stage"]).unlink(missing_ok=True)
        job["aside"] = name, self.new_stage(), self.new_stage("backup")
        goal.rename(goal.with_name(job["aside"][2]))
        goal.write_bytes(source.read_bytes())

    def after_resume(self, job):
        """A Replace that waited until somebody tapped Resume. Gives whether the job still stands still."""
        then = job["resumed_then"]
        if then == "pauses":
            job["status"] = "Paused"
        elif then:
            for path in self.parts(job)[2:4]:
                path.unlink()
            job["resumed_then"] = None
            self.finish(job, "big.bin", "Restored big.bin after interrupted publication. Source kept.")
        return bool(then or job["holds"])

    def after_phone_restart(self, job, source, goal, name):
        """A file of a job that waited while the phone restarted. Gives True if the job is done with it, or asks about it."""
        replaces, aside = self.reads(job) == "replace", job["aside"] and job["aside"][0] == name
        if aside:
            _, stage, backup = job.pop("aside")
            job["aside"] = ()
            self.happens("aside goes on", goal.with_name(backup))
            return self.next(job, name) if self.bad("a cut-off file ends as if nothing was left over") else self.interrupted(job, name, stage, backup)
        if replaces and not job["rest"] and not job["answer"] and goal.exists():
            self.wait_for_answer(job, name, job["plan"][0][1])
            return True
        if replaces and job["rest"] and job["done"] > 60 and not job["answers"]:
            job["answers"] = 1
            if self.bad("the job asks a second time after an answer for all"):
                job["rest"] = None
            elif self.bad("a file that was not cut off says that it was"):
                return self.interrupted(job, name, f".fx-stage-{ZEROS}", f".fx-backup-{ZEROS}")
        if name not in job["rescanned"] or job["part"]:
            return False
        if self.reads(job) == "copy" and self.bad("a file is lost when a job goes on"):
            source.unlink()
            return self.next(job, name)
        if replaces and not self.bad("a Replace takes files with a later change time"):
            self.happens("older file changed", goal)
            return self.next(job, name) if self.bad("a Replace keeps an older file silently") else self.fail(
                job, name, f"{name} may have changed since you chose Replace, so it was not replaced. Start this item again. Source kept.")
        return False

    def over_restart(self, job):
        """What a restart of the phone does to a job that waits. The media scan comes after the first job was resumed."""
        job.update(rescanned=set(), rest=None, answers=0)           # the answer for all conflicts was only in memory
        if job["phase"]:
            self.happens("restart while aside", job)
        kind, files = self.reads(job), [path for path, *_ in job["plan"] if path and path.is_file()]
        if kind in ("copy", "replace", "move", "kept") and not self.bad("no change time differs after the restart"):
            job["rescanned"] = {path.name for path in files[-LATE:]}
            self.late_paths |= {f"{folder}/{name}" for name in job["rescanned"] for folder in (kind, *["replaced"] * (kind == "replace"))}
            if kind == "replace" and self.bad("a Replace keeps an older file that did not change"):
                job["rescanned"].add(files[1].name)

    def over_update(self, job):
        """A newer version finds a job that the older one left."""
        if job["status"] == "Paused" and self.bad("the newer version starts the paused copy by itself"):
            job["status"] = "Running"
        if job["status"] == "Paused" and self.bad("the newer version forgets a file of the paused copy"):
            job["plan"].pop()
            job["done"] += 1
        if not job["phase"]:
            return
        self.happens("update while aside", job)
        if self.bad("the cut-off Replace pauses with other words"):
            job.update(status="Paused", working="The file changed. Choose Resume to go on.")
        for fault, then in (("the cut-off Replace waits for the server until Resume", None), ("the cut-off Replace pauses again after Resume", "pauses"),
                            ("the cut-off Replace loses both files after Resume", "loses")):
            if self.bad(fault):            # the app tried before the network was there
                job.update(status="Paused", working=UNREACHABLE, resumed_then=then)

    def done_without_a_word(self, job):
        job.update(phase=None, plan=[], done=1, status="Completed", results=[("Done", "big.bin", None)])

    # The page Jobs, and a job's question

    def job_that_asks(self):
        return next((job for job in self.jobs if job["question"] and not job["later"] or job["asks"] and job["status"] == "Running"), None)

    def draw_question(self, job):
        name, target, folder = job["question"]
        sizes = [path.stat().st_size if path.exists() else 0 for path in (self.real(target), job["plan"][0][0])] if not folder and job["plan"][0][0] else (9, 9)

        def answer(choice):
            if choice == "Decide later":
                job["later"] = True
                if self.reads(job) == "replace" and self.bad("Decide later answers the question of a resumed copy"):
                    job["rest"], choice = "Replace", "Replace"
                elif job["title"].startswith('Copy "ask2') and self.bad("Decide later answers the question"):
                    return job.update(question=None, status="Completed", plan=[], skipped=1)
                else:
                    return None
            if choice == "Cancel job":
                return self.cancel(job)
            return job.update(question=None, status="Running", answer=choice, rest=choice if self.text.pop("all", None) else job["rest"])
        self.ask(f'"{name}" already exists', target)
        self.choice("Do this for all conflicts in this job", bool(self.text.get("all")), lambda: self.text.update(all=True), "checkbox")
        for choice in ("Skip", "Keep both", "Merge" if folder else "Replace", *(f"{word}: {size} B · modified today" for word, size in zip(("Existing", "Incoming"), sizes)), "Cancel job", "Decide later"):
            self.node(choice, None if "modified" in choice else lambda choice=choice: answer(choice))

    def cancel(self, job):
        running = job["status"] == "Running"
        if running and self.bad("a cancelled job waits for its server"):
            return
        if job["verb"] == "Extract" and "large.zip" in job["title"]:
            self.happens("cancel", next(self.real(goal) for path, goal, _ in job["plan"] if path.is_file()))
        if running and job["plan"] and (target := job["plan"][0][1]):
            goal = self.real(target)
            if job["stage"] and not self.bad("a left-over file is not named"):
                goal.with_name(job["stage"]).unlink(missing_ok=True)
            if self.bad("Cancel loses the older file"):
                goal.unlink()
        job.update(status="Cancelled", plan=[], question=None, asks=None)

    @staticmethod
    def line(job):
        """A job's status line."""
        parts = [job["status"], f"{job['done']}/{job['items']} item{'s' * (job['items'] != 1)}"]
        parts += [f"{job['bytes'] / 1e6:.1f} MB of {job['total'] / 1e6:.1f} MB"] if job["total"] else []
        parts += [f"{job[what]} {what}" for what in ("failed", "skipped") if job[what]]
        return " · ".join(parts + ["resumed after restart"] * bool(job["recovered"]))

    def draw_jobs(self):
        over = [job for job in self.jobs if job["status"] not in ("Running", "Paused")]
        clear = lambda: (setattr(self, "jobs", [job for job in self.jobs if job not in over]), self.show())
        problems = any(job["failed"] for job in self.jobs) and not self.bad("the results go without a question")
        self.node("Jobs")
        self.node("Clear finished", lambda: self.show("clearing", clear) if problems else clear(), x=1000, y=self.y, width=300, enabled=bool(over))
        for job in self.jobs:
            going = job["status"] in ("Running", "Paused")
            working = job["working"] if going else None
            if working and job["status"] == "Paused" and "big.bin" in working and self.bad("the pause comes before the big file"):
                working = "tree/a.txt"
            self.ask(job["title"], self.line(job), *[working] * bool(working))
            if going:
                self.node(*("Pause", lambda job=job: job.update(status="Paused")) if job["status"] == "Running" else ("Resume", lambda job=job: job.update(status="Running")))
            if going or job["question"]:
                self.node("Cancel", lambda job=job: self.cancel(job), x=600, width=300)
            results = job["results"] if self.bad("failed items come last") else sorted(job["results"], key=lambda each: ORDER[each[0]])
            if job["open"]:
                self.ask(*(f"{outcome}  {name}" + (f"\n    {note}" if note else "") for outcome, name, note in results))
            elif results or not going:
                self.node(f"Tap for {len(results)} item result{'s' * (len(results) != 1)}", lambda job=job: job.update(open=True))
            if job["question"]:
                self.node("Answer…", lambda job=job: job.update(later=False))
            if job["error"]:
                self.node(job["error"])

    def draw_clearing(self, clear):
        self.ask("Clear finished jobs?", {"Cancel": self.show, "Clear": clear})

    def passes(self):
        """What time brings besides the jobs."""
        for part in (self.after_text_opened, self.after_archive_read, self.after_program):
            part()
        if self.as_grid and self.here.endswith("/types") and self.server_of(self.here) and self.bad("broken pictures are fetched again and again"):
            self.received += 50_000
