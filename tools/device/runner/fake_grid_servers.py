# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with thumbnails from servers: they wait for copies, need a sign-in, and belong to a connection."""
import hashlib
import shutil

from fake_grid import GridApp

RIGHT = "pw-secret"


class GridServersApp(GridApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.opened, self.users, self.unkept, self.shut_out, self.cancelled = {}, {}, set(), set(), set()
        self.forget, self.keep, self.asked_here = False, True, False

    @property
    def tiled(self):
        return super().tiled or self.server_of(self.here) is not None and self.here.endswith(("/pics200", "/phone-test/thumbs"))

    @property
    def name(self):
        """The connection of the active tab."""
        return self.opened.get(self.active) if self.server_of(self.here) else None

    def usable(self):
        name = self.name
        if not name or name not in self.connections:
            return True
        ssh = self.servers[self.connections[name][0]].kind.startswith("SFTP")
        return self.connections[name][1] and name not in self.shut_out and (name in self.trusted or not ssh)

    # Thumbnails

    def has_picture(self, path):
        return GridApp.pictured(path) and self.usable()

    def scope(self):
        return hashlib.sha256(f"{self.name}{self.users.get(self.name)}".encode()).hexdigest()

    def key(self, path):
        return f"{self.scope()}{super().key(path)}"

    def think(self):
        name = self.name
        if name and not self.usable():
            if not self.connections[name][1] and self.bad("thumbnails ask for the password") or \
                    name in self.cancelled and self.bad("thumbnails ask again after Cancel"):
                self.show("ask", name)
            elif name not in self.trusted and self.bad("thumbnails ask about the server's key"):
                self.show("trust", name)
            return
        if name and any(job["status"] == "Running" and job["remote"] for job in self.jobs) and not self.bad("thumbnails do not wait for a copy"):
            return
        super().think()

    def draw_explore(self):
        if self.name in self.shut_out and self.name not in self.cancelled:
            return self.draw_ask(self.name)
        return super().draw_explore()

    def draw_ask(self, name):
        self.node(f"Password for {name}")
        self.node("Cancel", lambda: (self.cancelled.add(name), self.show()))
        self.node("Sign in", lambda: None)

    def items(self):
        return [] if self.name in self.shut_out else super().items()

    def look_again(self):
        super().look_again()
        name = self.name
        if name and self.connections[name][1] and not self.usable() and not self.bad("Refresh does not ask about the server's key"):
            self.asked_here = True
            self.show("trust", name)

    def draw_app(self):
        super().draw_app()
        running = sum(1 for job in self.jobs if job["status"] == "Running")
        for node in self.nodes:
            if running and node["label"] == "Jobs" and node["rect"]["y"] == 2800:
                node["label"] = f"Jobs {running}"

    def advance(self, job):
        """A copy of the large file lasts for a few looks."""
        if job["plan"] and job["plan"][0] and str(job["plan"][0][1]).endswith("/auto/wait/big.bin") and job.setdefault("looks", 0) < 30:
            job["looks"] += 1
            return None
        return super().advance(job)

    # Connections

    def arrive(self, name):
        if self.asked_here:
            self.asked_here = False
            self.trusted.add(name)
            return self.show()
        self.opened[self.active] = name
        return super().arrive(name)

    def edit(self, name):
        super().edit(name)
        self.text.update({"form user": self.users.get(name, "fixture")})
        self.forget, self.keep = False, name not in self.unkept

    def draw_form2(self, name):
        super().draw_form2(name)
        next(node for node in self.nodes if node["label"] == "Save")["act"] = lambda: self.save_changes(name)
        self.field("form user", "User name")
        self.node("Forget this server key", lambda: setattr(self, "forget", True))
        self.choice("Remember password and key on this device (encrypted)", self.keep, lambda: setattr(self, "keep", not self.keep), "checkbox")

    def save_changes(self, name):
        if password := self.text["form password"]:
            self.connections[name] = (self.connections[name][0], password == RIGHT)
        if self.text["form user"] != self.users.get(name, "fixture"):
            if not self.bad("thumbnails stay after another user name"):
                self.drop(name)
            self.users[name] = self.text["form user"]
        if self.forget:
            self.trusted.discard(name)
        (self.unkept.discard if self.keep else self.unkept.add)(name)
        self.show("connections")

    def drop(self, name):
        """Remove the kept thumbnails of a connection."""
        scope = hashlib.sha256(f"{name}{self.users.get(name)}".encode()).hexdigest()
        everything = self.bad("changing one connection removes every thumbnail")
        for place in self.cache.iterdir() if self.cache.is_dir() else ():
            if everything or place.name == scope:
                shutil.rmtree(place)
                self.made = {key: file for key, file in self.made.items() if file.parent != place}

    def draw_forget(self, name):
        super().draw_forget(name)
        delete = self.nodes[-1]["act"]

        def act():
            if not ("smb" in name and self.bad("thumbnails stay after a connection was deleted")
                    or "webdav" in name and self.bad("a force-stop saves the thumbnails of a deleted connection")):
                self.drop(name)
            self.users.pop(name, None)
            delete()
        self.nodes[-1]["act"] = act

    def stop(self):
        super().stop()
        self.shut_out, self.cancelled = set(self.unkept), set()
