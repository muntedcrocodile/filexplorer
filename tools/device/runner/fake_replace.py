# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with a Replace on a server that goes phase by phase, and that a lost route or a force-stop cuts off."""
import uuid

from fake_app import CHUNK
from fake_smoke import SmokeApp

LOST = "Connection lost"
WAITING = "Connection lost. Trying to put the old big.bin back."
OFFER = "big.bin may be missing on the server. When the server can be reached, choose Resume to try to restore the old file. Check the job result."
PATIENCE = 30                     # looks until the job pauses


# With these the older file is not put back, so that the runner has to notice what the app says or leaves.
STAYS = {"a cut-off Replace stays aside when the server is back", "a cut-off Replace loses both files", "a cut-off Replace loses both files on SMB",
         "a cut-off Replace leaves an incomplete file under the final name", "a cut-off Replace does not name the older file",
         "a cut-off Replace names another backup", "a cut-off Replace cuts the new file short", "the old and the new file have each other's hidden name"}


class ReplaceApp(SmokeApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.away = False             # the route to the servers is down

    def route(self, up):
        self.away = not up
        self.stalled = False
        if self.away and self.running:
            for job in self.jobs:
                if job["status"] == "Running" and job.get("phase"):
                    if job["phase"] in ("whole", "aside") and not self.gives_up(job):
                        if not self.bad("a cut-off Replace never ends"):
                            job.update(waits=0, working=WAITING)
                    else:
                        self.lost(job)

    def stays(self, job):
        return self.fault in STAYS and (not self.fault.endswith("on SMB") or self.server_of(job["plan"][0][1]) == "smb")

    def gives_up(self, job):
        return job["phase"] == "aside" and self.bad("a cut-off Replace gives up without the server")

    def wait_for_server(self, job):
        """The job tries again and again, and then pauses. When the server is back, it puts the older file back."""
        if self.away:
            job["waits"] += 1
            if job["waits"] > PATIENCE and not self.bad("a cut-off Replace never pauses"):
                silent = self.bad("a cut-off Replace pauses without a word")
                backup = self.files(job)[3]
                message = f"{OFFER} The old file may be hidden as {backup.name} in {backup.parent.name}."
                job.update(status="Paused", waits=0, late=True, working="" if silent else message)
            return
        late = job.pop("late", False)
        del job["waits"]
        if job["phase"] == "whole" or self.stays(job) or late and self.bad("Resume does not put the older file back"):
            return self.lost(job)
        source, goal, stage, backup, name = self.files(job)
        backup.rename(goal)
        self.over(job, name, f"Restored big.bin after interrupted publication. Source kept. Check {stage.name}.")

    def advance(self, job):
        if job.get("recovered") and job["plan"] and job["plan"][0] and job["plan"][0][1] and not job["plan"][0][0].exists():
            job.update(plan=[], phase=None, failed=1, results=[("Failed", job["plan"][0][2], "Not found")])      # the clean-up took it while the app was closed
            return self.end(job)
        if job["plan"] and job["plan"][0] and "/cut-" in str(job["plan"][0][1]) and "big" in job["plan"][0][2] and (job.get("phase") or job.get("answer") == "Replace"):
            if "waits" in job:
                return self.wait_for_server(job)
            if self.stalled or self.away:
                return None
            return self.goes_back(job) if job.pop("stopped", False) else self.replace_on_server(job)
        return super().advance(job)

    def files(self, job):
        """The new file on the phone, and the three names on the server."""
        source, target, name = job["plan"][0]
        goal = self.real(target)
        return source, goal, goal.with_name(job["ids"][0]), goal.with_name(job["ids"][1]), name

    def replace_on_server(self, job):
        if not job.get("phase"):
            self.stages += 1
            job.update(phase="writing", got=0, answer=None, ids=[f".fx-{kind}-{uuid.UUID(int=self.stages)}" for kind in ("stage", "backup")])
        source, goal, stage, backup, name = self.files(job)
        if job["phase"] == "writing":
            job["got"] += CHUNK
            data = source.read_bytes()
            stage.write_bytes(data[:job["got"]])
            job["bytes"] = min(job["got"], len(data) - 1)
            if job["got"] >= len(data):
                job["phase"] = "whole"
        elif job["phase"] == "whole":
            goal.rename(backup)
            job["phase"] = "aside"
            if self.bad("the older file is never seen aside"):
                self.replace_on_server(job)
        elif job["phase"] == "aside":
            stage.rename(goal)
            job["phase"] = "installed"
        else:
            backup.unlink()
            self.over(job, name)
        return None

    def over(self, job, name, failure=None):
        """The file is done, or it failed with these words."""
        job.update(phase=None, bytes=job["total"])
        if failure:
            job["failed"] = 1
            job["results"].append(("Failed", name, failure))
        self.next(job, None if failure else name)

    def lost(self, job):
        """No answer comes any more. The app can only say what may be there."""
        source, goal, stage, backup, name = self.files(job)
        where = self.server_of(job["plan"][0][1])
        words = {"writing": [stage.name], "whole": ["big.bin", backup.name, stage.name], "aside": ["big.bin", backup.name, stage.name], "installed": ["big.bin", backup.name]}[job["phase"]]
        if self.bad("a cut-off Replace never ends"):
            return
        if self.bad("a cut-off Replace makes another file"):
            goal.with_name("big (1).bin").write_bytes(source.read_bytes())
        if job["phase"] == "writing" and self.bad("a cut-off Replace takes the source"):
            source.unlink()
        if job["phase"] == "whole" and self.bad("a cut-off Replace does not name the new file"):
            return self.over(job, name, f"{LOST}. Check big.bin. Source kept.")
        if job["phase"] == "aside":
            self.bad("a cut-off Replace stays aside when the server is back")
            if where == "sftp" and self.bad("a cut-off Replace loses both files") or where == "smb" and self.bad("a cut-off Replace loses both files on SMB"):
                backup.unlink()
                stage.unlink()
            if self.bad("a cut-off Replace leaves an incomplete file under the final name"):
                goal.write_bytes(stage.read_bytes()[:1000])
            if self.bad("a cut-off Replace does not name the older file"):
                words.remove(backup.name)
            if self.bad("a cut-off Replace names another backup"):
                words[1] = ".fx-backup-" + "0" * 36
            if self.bad("a cut-off Replace cuts the new file short"):
                stage.write_bytes(stage.read_bytes()[:1000])
            if self.bad("the old and the new file have each other's hidden name"):
                spare = stage.with_name("spare")
                stage.rename(spare), backup.rename(stage), spare.rename(backup)
        older = next((word for word in words if word.startswith(".fx-backup-")), "gone")
        advice = self.advice(older, stage.name) if job["phase"] in ("whole", "aside") else self.left_over(older) if job["phase"] == "installed" else self.unfinished()
        if job["phase"] == "installed" and self.bad("a cut-off Replace takes the name away again"):
            goal.rename(stage)
            words, advice = [*words, stage.name], self.advice(backup.name, stage.name)
        self.over(job, name, f"{LOST}. Check {' and '.join(words)}. Source kept.{advice}")

    def advice(self, older, newer):
        """The app's words when neither file has its own name."""
        if self.bad("a result mixes up the old and the new file"):
            older, newer = newer, older
        return self.told(("which file is which", f"The old file may be {older}, the new one {newer}."), ("that both are hidden", "Both are hidden."),
                         ("how to see both", "To see them, turn on Show hidden entries in Settings."),
                         ("how to get the name back", "If big.bin is missing, rename one of them to big.bin."))

    def left_over(self, older):
        """The new file is in place."""
        return self.told(("that the old file is left", f"The old file may still be {older}."), ("that the old file is hidden", "It is hidden."),
                         ("how to see the old file", "To see it, turn on Show hidden entries in Settings."))

    def unfinished(self):
        """The old file still has its name."""
        return self.told(("that the new file may be unfinished", "It may be unfinished and is hidden."), ("how to see the new file", "To see it, turn on Show hidden entries in Settings."),
                         ("that nothing was replaced", "big.bin was not replaced."))

    def told(self, *said):
        return "".join(f" {words}" for what, words in said if not self.bad(f"a result does not tell {what}"))

    def stop(self):
        cut = [job for job in self.jobs if job["status"] == "Running" and job.get("phase")]
        super().stop()
        files = sorted((self.root / "sdcard/FileXplorerFixtures/test-work/auto").rglob("d.bin"))
        if files and self.bad("another file is lost at the stop"):
            for path in files:
                path.unlink()
        if cut and self.bad("both files of a Replace are lost at the stop"):
            for path in self.files(cut[0])[1:4]:
                path.unlink(missing_ok=True)
        for job in cut:
            job["stopped"] = True

    def goes_back(self, job):
        """After a force-stop: what the app does with the files that it finds."""
        source, goal, stage, backup, name = self.files(job)
        if job["phase"] == "writing":
            return self.over(job, name, f"Interrupted write. Check {stage.name}. Source kept.{self.unfinished()}")
        if job["phase"] == "whole":
            if self.bad("a cut-off Replace says Completed with the older file"):
                stage.unlink()
                return self.over(job, name)
            return None                                # its own complete file: it goes on
        if job["phase"] == "aside":
            if self.server_of(job["plan"][0][1]) == "webdav" and self.bad("a cut-off Replace loses both files on WebDAV"):
                backup.unlink()
                stage.unlink()
            elif self.bad("a cut-off Replace has no name after a restart"):
                return self.over(job, name, f"Restore unconfirmed. Check big.bin and {backup.name}. Source kept. Check {stage.name}.")
            elif not self.bad("a cut-off Replace says that the original is back"):
                backup.rename(goal)
            return self.over(job, name, f"Restored big.bin after interrupted publication. Source kept. Check {stage.name}"
                             + (f" and {backup.name}." if backup.exists() else "."))
        if self.bad("a cut-off Replace damages the new file"):
            goal.write_bytes(goal.read_bytes()[:-1])
        if self.fault in ("an old file that stays after a restart is hidden, and the result does not say so", "an old file stays after a restart"):
            words = "" if self.bad("an old file that stays after a restart is hidden, and the result does not say so") else self.left_over(backup.name)
            return self.over(job, name, f"Interrupted publication. Check big.bin, {backup.name}.{words} Source kept.")
        if not self.bad("a cut-off Replace says Completed and leaves the backup"):
            backup.unlink()
        return self.over(job, name)
