# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app on a WebDAV server that closes a connection after 5 idle seconds."""
from fake_restore import RestoreApp

CLOSED, FORGOTTEN = 5, 10    # seconds: the server closes the connection; the app stops using it
SAID = "The connection to 127.0.0.1 failed while working on /phone-test/auto."


class IdleApp(RestoreApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.clock, self.asked_at = lambda: 0.0, 0.0

    def idles(self, address):
        return self.server_of(address) == "webdav" and "/auto/idle" in address

    def request(self):
        self.asked_at = self.clock()

    def broken(self, kind):
        """Whether a change of this [kind] goes over a connection that the server has closed."""
        age = self.clock() - self.asked_at
        self.request()
        if CLOSED < age < FORGOTTEN:
            return self.bad(f"an idle connection fails: {kind}") or age > 8 and self.bad(f"an idle connection fails late: {kind}")
        return False

    # What asks the server

    def move_to(self, address):
        super().move_to(address)
        self.request()

    def note(self, verb):
        super().note(verb)
        self.request()

    def switch(self, number):
        super().switch(number)
        self.request()

    def draw_selection(self):
        super().draw_selection()
        self.request()

    def show(self, *top):
        super().show(*top)
        if top and top[0] in ("delete", "saving"):
            self.request()

    # What changes something there

    def draw_new(self):
        super().draw_new()
        if self.idles(self.here):
            next(node for node in self.nodes if node["label"] == "Create")["act"] = self.create_folder
            if self.text.get("said"):
                self.node(self.text["said"])

    def open_new(self):
        self.text.pop("said", None)
        super().open_new()

    def create_folder(self):
        name = self.text["Name"]
        made = self.real(self.under(name))
        if self.broken("folder"):
            self.text["said"] = SAID
        elif made.exists():
            self.text["said"] = f'"{name}" already exists.'
        else:
            made.mkdir()
            if self.bad("a folder is made twice"):
                made.with_name(f"{name} (1)").mkdir()
            self.show()

    def rename(self):
        if self.idles(self.here) and self.broken("rename"):
            return self.show("rename", SAID)
        return super().rename()

    def advance(self, job):
        source, target, name = job["plan"][0] if job["plan"] and job["plan"][0] else (None, None, None)
        here = target or (self.here if job["verb"] == "Delete" else None)
        if not here or not self.idles(here) or source.is_dir():
            return super().advance(job)
        goal, answered = self.real(target) if target else None, job.get("answer")
        kind = "delete" if job["verb"] == "Delete" else "replace" if answered else "move" if job["verb"] == "Move" else "upload"
        if goal and goal.exists() and not answered:
            self.request()
            return super().advance(job)
        if kind == "replace":
            for fault, other in (("Replace loses the old file", None), ("Replace hides the old file", ""), ("Replace names where the old file is", ".fx-backup-1")):
                if self.bad(fault):
                    goal.unlink() if other is None else goal.rename(goal.with_name(".fx-backup-1"))
                    return self.fail(job, name, SAID + (f" Check {other}" if other else ""))
        if self.broken(kind):
            return self.fail(job, name, SAID)
        super().advance(job)
        if kind == "upload" and name.startswith("upload") and self.bad("an upload arrives wrong"):
            goal.write_bytes(b"wrong")
        return None

    def fail(self, job, name, reason):
        job.update(status="Failed", plan=[], failed=1, results=[("Failed", name, reason)])

    # The editor

    def write_text(self, path):
        if self.idles(self.here):
            return self.show("editor", path, self.replace_text(path))
        return super().write_text(path)

    def replace_text(self, path):
        if self.broken("save"):
            return SAID
        if not self.bad("the editor only says that it saved"):
            path.write_text(self.text["editor"])
        return f"Saved {path.name}"

    # agent-device

    def command(self, *args, stdin=None):
        if args[0] == "fill" and self.top and self.top[0] == "new" and self.idles(self.here) and self.bad("agent-device is too slow"):
            self.clock.now += 11
        return super().command(*args, stdin=stdin)
