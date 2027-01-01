# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's saved connections: the list, the form, the server's key, the password, and servers that do not answer."""
import shutil

from steps_lan import NAME as LAN

PATIENCE = 20            # seconds until the app gives up on a server
NOBODY = "192.0.2.1"
RIGHT = "pw-secret"
KINDS = ("SFTP (SSH)", "SMB (Windows file share)", "WebDAV (HTTPS)")
REMEMBER = "Remember password and key on this device (encrypted)"


class Connections:
    def begin(self):
        self.connections, self.hosts, self.users = {}, {}, {}           # name: (server, whether the sign-in is right); (address, start folder); user name
        self.unkept, self.asked_key = set(), 0.0                        # the connections whose password is not saved
        self.lan, self.lan_answer = None, "text"

    def end_app(self):
        self.connecting = self.problem = None           # (name, since when); the name of the server that did not answer
        self.shut_out, self.cancelled, self.asked_here = set(self.unkept), set(), False

    def is_ssh(self, name):
        return self.connections[name][0] in self.servers and self.servers[self.connections[name][0]].kind.startswith("SFTP")

    def tab_name_of_connection(self):
        return self.came.get(self.active) if self.server_of(self.here) else None

    def usable(self):
        """Whether the app can use the connection of the active tab without a question."""
        name = self.tab_name_of_connection()
        return name not in self.connections or self.connections[name][1] and name not in self.shut_out and (name in self.trusted or not self.is_ssh(name))

    def connect(self, name):
        address, start = self.hosts.get(name, (None, None))
        if name == LAN:
            return self.show("lan")
        if address == NOBODY and start:
            return self.show("listing")         # the tab opens first, and connects then
        if address == NOBODY:
            self.connecting, self.problem = (name, self.clock()), None
            return None
        if self.connecting and self.bad("a dead server blocks the others"):
            return None
        self.connecting = self.problem = None
        self.asked_key = self.clock()
        return self.show("trust", name) if self.is_ssh(name) and name not in self.trusted else self.arrive(name)

    def arrive(self, name):
        if name == "auto-slow" and self.clock() - self.asked_key > 60 and self.bad("a late answer about the key fails"):
            return self.show("problem")
        self.trusted.add(name)
        if not self.connections[name][1]:           # a wrong password shows only after the server's key was accepted
            return self.show("problem")
        if not self.asked_here:
            self.move_to(self.servers[self.connections[name][0]].address)
            self.came[self.active], self.page = name, "Explore"
        self.asked_here = False
        return self.show()

    def draw_trust(self, name):
        self.ask(f"New server: {name}", next(iter(self.fingerprints)), {"Trust and connect": lambda: self.arrive(name), "Don't connect": self.show})

    def draw_problem(self):
        self.ask("The server refused the sign-in.", {"Dismiss": lambda: self.show("connections")})

    def draw_listing(self):
        self.node("Listing…")

    # The list

    def draw_connections(self):
        if self.connecting and self.clock() - self.connecting[1] > PATIENCE:
            self.problem, self.connecting = self.connecting[0], None
        self.node("Connections")
        self.node("Add", lambda: (self.text.update(dict.fromkeys(("Name", "secret", "ca", "key", "pasted key", "Start folder (optional)"), ""), kind=KINDS[0], sign="Password"), self.show("form")))
        for name in sorted(self.connections):
            waits = bool(self.connecting) and self.connecting[0] == name
            self.node(name, None if waits else lambda name=name: self.connect(name), width=600)
            if waits:
                self.node("Connecting…", x=600, y=self.y, width=300)
                self.node("Cancel", lambda: setattr(self, "connecting", None), x=1000, y=self.y, width=300)
            else:
                self.node(f"Edit {name}", lambda name=name: self.edit(name), x=1000, y=self.y, width=100)
                self.node(f"Delete {name}", lambda name=name: self.show("forget", name), x=1200, y=self.y, width=100)
        if self.problem:
            self.ask(f"{self.problem}: Cannot reach 192.0.2.1. It may be off or blocked.", {"Retry": lambda: self.connect(self.problem), "Dismiss": lambda: setattr(self, "problem", None)})

    def draw_forget(self, name):
        def delete():
            if not ("smb" in name and self.bad("thumbnails stay after a connection was deleted") or "webdav" in name and self.bad("a force-stop saves the thumbnails of a deleted connection")):
                self.drop(name)
            self.users.pop(name, None)
            self.connections.pop(name)
            self.trusted.discard(name)
            self.show("connections")
        self.ask(f'Delete "{name}"?', {"Cancel": lambda: self.show("connections"), "Delete": delete})

    def drop(self, name):
        """Remove the kept thumbnails of a connection."""
        everything = self.bad("changing one connection removes every thumbnail")
        for place in self.cache.iterdir() if self.cache.is_dir() else ():
            if everything or place.name == self.scope(name):
                shutil.rmtree(place)
                self.made = {file: made for file, made in self.made.items() if file.parent != place}

    # The forms

    def draw_form(self):
        self.node("Close", lambda: self.show("connections"), x=0, width=100)
        self.node("New connection", y=self.y, width=400)
        self.node("Save", self.save_connection)
        kind, sign = self.text["kind"], self.text["sign"]
        for each in KINDS:
            self.choice(each, kind == each, lambda each=each: self.text.update(kind=each))
        for label in ("Name", "Server address", "Port", "User name", *(("Share name", "Domain or workgroup (optional)") if kind.startswith("SMB") else ())):
            self.field(label)
        for each in ("Password", "Private key") if kind.startswith("SFTP") else ():
            self.choice(each, sign == each, lambda each=each: self.text.update(sign=each))
        self.field("Start folder (optional)")
        if kind.startswith("WebDAV"):
            self.node("Load certificate from a file", lambda: self.pick("ca"))
        if sign == "Private key":
            self.field("pasted key", "Private key")
            self.node("Load key from a file", lambda: self.pick("key"))
            self.field("Key passphrase (if any)", password=True)
        else:
            self.field("secret", "Password", password=True)
        self.choice(REMEMBER, True, lambda: None, "checkbox")

    def save_connection(self):
        server = next((key for key, server in self.servers.items() if server.port == int(self.text["Port"])), "lan") if self.text["Name"] != LAN else "lan"
        good = self.text["secret"] == RIGHT or bool(self.text["key"])
        self.connections[self.text["Name"]] = server, good and (server != "webdav" or bool(self.text["ca"]))
        self.hosts[self.text["Name"]] = self.text["Server address"], self.text["Start folder (optional)"]
        self.show("connections")

    def edit(self, name):
        self.tested = self.forget = False
        self.text.update({"form name": name, "form address": "127.0.0.1", "form password": "", "form user": self.users.get(name, "fixture"), "form keep": name not in self.unkept})
        self.show("form2", name)

    def draw_form2(self, name):
        if self.text["form password"] and not self.bad("the result of a test stays"):
            self.tested = False
        self.ask(f"Edit {name}", {"Close": lambda: self.show("connections"), "Save": lambda: self.save_changes(name)})
        for key, label in (("name", "Name"), ("address", "Server address"), ("password", "Password"), ("user", "User name")):
            self.field(f"form {key}", label, password=key == "password")
        self.ask("Server identity", "ssh-ed25519\nSHA256:abc" if name in self.trusted else "Not yet trusted.",
                 {"Forget this server key": lambda: setattr(self, "forget", True), "Test connection": lambda: setattr(self, "tested", True)}, *["Connection works"] * self.tested)
        self.choice(REMEMBER, self.text["form keep"], lambda: self.text.update({"form keep": not self.text["form keep"]}), "checkbox")

    def save_changes(self, name):
        if password := self.text["form password"]:
            self.connections[name] = self.connections[name][0], password == RIGHT
        if self.text["form user"] != self.users.get(name, "fixture"):
            if not self.bad("thumbnails stay after another user name"):
                self.drop(name)
            self.users[name] = self.text["form user"]
        if self.forget:
            self.trusted.discard(name)
        (self.unkept.discard if self.text["form keep"] else self.unkept.add)(name)
        self.show("connections")

    def draw_leave(self, name):
        def leave():
            if self.bad("a change is kept although it was thrown away"):
                self.connections[self.text["form name"]] = self.connections.pop(name)
            self.show("connections")
        self.ask("Discard changes?", {"Keep editing": lambda: self.show("form2", name), "Discard": leave})

    # A tab whose connection needs an answer first

    def draw_sign_in(self, name):
        self.ask(f"Password for {name}", {"Cancel": lambda: (self.cancelled.add(name), self.show()), "Sign in": None})

    def ask_for_thumbnails(self, name):
        if not self.connections[name][1] and self.bad("thumbnails ask for the password") or name in self.cancelled and self.bad("thumbnails ask again after Cancel"):
            self.show("sign_in", name)
        elif name not in self.trusted and self.bad("thumbnails ask about the server's key"):
            self.show("trust", name)

    def ask_key_again(self):
        if not self.bad("Refresh does not ask about the server's key"):
            self.asked_here = True
            self.show("trust", self.tab_name_of_connection())

    # The server in the local network

    def draw_lan(self):
        back = lambda: self.show("connections")
        answer = "permission" if self.bad("Android asks for a permission") else "none" if self.bad("the server in the local network does not answer") else self.lan_answer
        if answer == "permission":
            self.ask("Allow FileXplorer to find devices on the local network?", "Allow")
        elif answer == "key":
            self.ask(f"New server: {LAN}", "SHA256:other", "Trust and connect", {"Don't connect": back})
        else:
            self.ask(f"{LAN}: " + (f"Cannot reach {self.lan.address} on port {self.lan.port}. The server may be off or blocked." if answer == "none" else
                                   "The server did not accept the user name or password."), {"Dismiss": back})
