# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app, moving a file with Replace, and the grid without thumbnails."""
from fake_dav_folders import DavFoldersApp

# Fault: (the source is on a server, the source goes, what is at the target: the new contents, the old ones, or nothing)
FAULTS = {
    "Replace changes nothing on the phone": (False, False, "old"),
    "Replace leaves the old contents and takes the source": (False, True, "old"),
    "Replace loses both on the phone": (False, True, None),
    "Replace leaves the source on the phone": (False, False, "new"),
    "Replace from the server leaves the old contents": (True, False, "old"),
    "Replace from the server loses both": (True, True, None),
}


class SmokeApp(DavFoldersApp):
    def advance(self, job):
        source, target, name = job["plan"][0] if job["plan"] and job["plan"][0] else (None, None, None)
        remote, goes, left = FAULTS.get(self.fault, (None, None, None))
        if job["verb"] == "Move" and name == "m.bin" and job.get("answer") == "Replace" and job["remote"] == remote and self.bad(self.fault):
            goal, data = self.real(target), source.read_bytes()
            if goes:
                source.unlink()
            if left == "new":
                goal.write_bytes(data)
            elif left is None:
                goal.unlink()
            return self.next(job, name, "Replaced. Source kept, because it may be the same file under another address" if remote else None)
        return super().advance(job)

    def has_picture(self, path):
        return super().has_picture(path) and not self.bad("the grid shows icons only")
