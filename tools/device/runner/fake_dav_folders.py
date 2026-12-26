# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app, deleting folders inside folders on WebDAV."""
import shutil

from fake_idle_dark import DarkApp

PLACE = "/phone-test/auto/dav"


class DavFoldersApp(DarkApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.unseen = None

    def advance(self, job):
        top = job["plan"][0][0] if job["plan"] and job["plan"][0] else None
        if job["verb"] == "Copy" and top and top.name == "four.txt" and "round-1" in str(top) and self.bad("a copied tree misses a file"):
            return self.next(job, job["plan"][0][2])
        if job["verb"] != "Delete" or not top or not top.name.startswith("round-") or PLACE not in str(top):
            return super().advance(job)
        if self.bad("folders inside folders stay") or top.name == "round-3" and not self.used and self.bad("only the third round leaves folders"):
            return self.weak(job, top)
        if self.bad("a folder is gone only in the app"):
            self.unseen = f"{top.name}/"
            return self.next(job, top.name)
        if self.bad("an empty folder stays silently"):
            for path in top.iterdir():
                shutil.rmtree(path) if path.is_dir() else path.unlink()
            return self.next(job, top.name)
        if self.bad("a hidden folder stays"):
            top.with_name(f".{top.name}.0a1b2c.filexplorer-delete-00000000-0000-4000-8000-000000000000").mkdir()
        if self.bad("a folder is deleted, but with problems"):
            job["failed"] = 1
        if self.bad("a file beside the folder goes too"):
            (top.parent / "stays/level2/file1.txt").unlink()
        return super().advance(job)

    def weak(self, job, top):
        """All files go, but of the folders only those without a folder inside. Then every folder above is kept."""
        for path in [path for path in top.rglob("*") if path.is_file()]:
            path.unlink()
        inner = [path for path in [top, *top.rglob("*")] if not any(path.iterdir())]
        for path in inner:
            path.rmdir()
        if top.exists():
            for path in [top, *sorted(top.rglob("*"))]:
                name = str(path.relative_to(top.parent))
                job["results"].append(("Skipped", name, "Kept because a child could not be deleted") if any(path.iterdir()) else
                                      ("Failed", name, f"Folder changed before deletion: {PLACE}/{name}"))
            job["failed"] = 1
            return self.next(job, None)
        return self.next(job, top.name)

    def draw_explore(self):
        super().draw_explore()
        self.nodes = [node for node in self.nodes if not self.unseen or node["label"] != self.unseen]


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
