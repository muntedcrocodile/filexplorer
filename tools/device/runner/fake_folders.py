# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with folders that it may not list, files that it may not read, and no access to all files."""
import os
import shutil

from fake_app import LOCAL
from fake_pages import PagesApp


class FoldersApp(PagesApp):
    found = "ok"

    def blind(self, path):
        """Whether Android hides [path] from the app: a file that another app made, while all-files access is off."""
        return ("access" not in self.trusted and not self.fresh and str(path).startswith(str(self.root / "sdcard")) and path.is_file()
                and path.parent.name != "target" and "auto/" in str(path))

    def order(self, paths):
        return [path for path in super().order(paths) if not self.blind(path)]

    # What a folder is like is found out when it is opened, and again after Refresh or Retry

    def state(self):
        folder = self.real(self.here) if "/folders" in self.here else None
        return "ok" if folder is None or folder.is_dir() and os.access(folder, os.R_OK) else "closed" if folder.is_dir() else "gone"

    def move_to(self, address):
        super().move_to(address)
        self.found = self.state()

    def look_again(self):
        self.found = self.state() if self.found == "ok" or not self.bad("Retry does nothing") else self.found

    def draw_explore(self):
        folder = self.real(self.here) if "!/" not in self.here else None
        if self.found == "ok" and self.state() == "ok":
            super().draw_explore()
            for node in self.nodes:
                if node["label"] == "Refresh":
                    node["act"] = self.look_again
            if folder and folder.is_dir() and self.here.startswith(LOCAL) and not self.order(folder.iterdir()):
                off = "access" not in self.trusted
                self.node("Nothing is visible without all-files access." if off and not self.bad("a folder with hidden files is called empty") else "Empty folder")
                if off:
                    self.node("Grant", lambda: None)
            return
        self.node("Refresh", self.look_again, x=700, y=100, width=90)
        self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
        self.not_listed()
        self.node(f"Location {self.here}", x=0, y=200, width=1400)
        if self.found == "closed":
            self.node('Your account on 127.0.0.1 is not allowed to do this with "closed".' if not self.bad("a closed folder is called empty") else "Empty folder")
            self.node("Retry", self.look_again)
        elif self.found == "gone":
            self.node('"gone" no longer exists. Refresh to update the list.')
            if not self.bad("no way out of a deleted folder"):
                self.node("Go to parent", lambda: self.move_to(self.here.rpartition("/")[0]))

    def draw_settings(self):
        super().draw_settings()
        if "access" in self.trusted:
            self.nodes[-1]["act"] = lambda: self.trusted.discard("access")

    def draw_locations(self):
        super().draw_locations()
        for node in self.nodes:
            if node["label"] == "Manage all-files access":
                node["act"] = lambda: setattr(self, "page", "Settings")

    def start_job(self, verb, names, target=None):
        job = super().start_job(verb, names, target)
        if "/hidden" in self.here:
            kept = [each for each in job["plan"] if each is None or not self.blind(each[0])]
            job["blind"] = [each[0] for each in job["plan"] if each and self.blind(each[0])]
            job.update(plan=kept, items=len(kept))
        return job

    def end(self, job):
        if job["verb"] == "Move" and job.get("blind"):
            job["folders"] = []
            if self.bad("a move deletes files that Android hides"):
                shutil.rmtree(job["blind"][0].parent)
        super().end(job)

    # Opening files on a server

    def open(self, path, folder):
        if "/folders/" in str(path) and not folder and not (path.exists() and os.access(path, os.R_OK)):
            if self.bad("the app is silent about a file it may not read"):
                return self.show("said", "")
            return self.show("said", f"{path.name} no longer exists." if path.is_symlink() else f"FileXplorer isn't allowed to read {path.name}.")
        return super().open(path, folder)

    def draw_said(self, text):
        self.node(text)

    # A wrong password shows only after the server's key was accepted

    def connect(self, name):
        if name == "auto-wrong" and name not in self.trusted:
            return self.show("trust", name)
        return super().connect(name)

    def arrive(self, name):
        if name == "auto-wrong" and not self.connections[name][1]:
            self.trusted.add(name)
            return self.show("problem")
        return super().arrive(name)

    def draw_problem(self):
        super().draw_problem()
        if self.bad("the app names an exception after a wrong password"):
            self.node("net.schmizz.sshj.userauth.UserAuthException: Exhausted available authentication methods")

    def shell(self, command, stdin=None):
        if command.startswith("appops get"):
            return 0, f"MANAGE_EXTERNAL_STORAGE: {'allow' if 'access' in self.trusted else 'default'}\n"
        return super().shell(command, stdin)
