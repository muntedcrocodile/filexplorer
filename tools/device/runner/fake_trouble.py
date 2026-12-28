# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with a dead server, a stalled one, the form for a connection, and the screen off."""
from fake_folders import FoldersApp

PATIENCE = 20            # seconds until the app gives up on a server
NOBODY = "192.0.2.1"


class TroubleApp(FoldersApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.hosts, self.start_at, self.connecting, self.problem = {}, {}, None, None
        self.stalled = self.dark = False
        self.tested, self.asked_key = False, 0.0

    # Connections

    def save_connection(self):
        self.hosts[self.text["Name"]] = self.text.get("Server address")
        self.start_at[self.text["Name"]] = self.text.get("Start folder (optional)")
        return super().save_connection()

    def connect(self, name):
        if self.hosts.get(name) == NOBODY and self.start_at.get(name):
            return self.show("listing")         # the tab opens first, and connects then
        if self.hosts.get(name) == NOBODY:
            self.connecting, self.problem = (name, self.clock()), None
            return None
        if self.connecting and self.bad("a dead server blocks the others"):
            return None
        self.connecting = self.problem = None
        self.asked_key = self.clock()
        return super().connect(name)

    def draw_connections(self):
        if self.connecting and self.clock() - self.connecting[1] > PATIENCE:
            self.problem, self.connecting = self.connecting[0], None
        super().draw_connections()
        for node in self.nodes:
            if node["label"].startswith("Edit auto-"):
                node["act"] = lambda name=node["label"][5:]: self.edit(name)
        if self.connecting:
            name = self.connecting[0]
            row = next(node for node in self.nodes if node["label"] == name)
            self.nodes = [node for node in self.nodes if node["label"] not in (f"Edit {name}", f"Delete {name}")]
            row["act"] = None
            self.node("Connecting…", x=600, y=row["rect"]["y"], width=300)
            self.node("Cancel", lambda: None if self.bad("Cancel does not free the row") else setattr(self, "connecting", None), x=1000, y=row["rect"]["y"], width=300)
        if self.problem:
            self.node(f"{self.problem}: Cannot reach 192.0.2.1. It may be off or blocked.")
            if not self.bad("no Retry for a dead server"):
                self.node("Retry", lambda: self.connect(self.problem))
            self.node("Dismiss", lambda: setattr(self, "problem", None))

    def draw_listing(self):
        self.node("Listing…")

    def edit(self, name):
        self.tested = False
        self.text.update({"form name": name, "form address": "127.0.0.1", "form password": ""})
        self.show("form2", name)

    def draw_form2(self, name):
        if self.text["form password"] and not self.bad("the result of a test stays"):
            self.tested = False
        self.node(f"Edit {name}")
        self.node("Save", lambda: None)
        self.field("form name", "Name")
        self.field("form address", "Server address")
        self.field("form password", "Password", password=True)
        self.node("Test connection", lambda: setattr(self, "tested", True))
        if self.tested:
            self.node("Connection works")

    def draw_leave(self, name):
        def leave():
            if self.bad("a change is kept although it was thrown away"):
                self.connections[self.text["form name"]] = self.connections.pop(name)
            self.show("connections")
        self.node("Discard changes?")
        self.node("Keep editing", lambda: self.show("form2", name))
        self.node("Discard", leave)

    def arrive(self, name):
        if name == "auto-slow" and self.clock() - self.asked_key > 60 and self.bad("a late answer about the key fails"):
            return self.show("problem")
        return super().arrive(name)

    # Jobs without their server, and with the screen off

    def advance(self, job):
        away = job["remote"] or job["plan"] and job["plan"][0] and job["plan"][0][1] and self.server_of(job["plan"][0][1])
        if away and self.stalled:
            return None
        if self.dark and self.bad("the copy stops with the screen off"):
            return None
        if "small.txt" in job["title"] and self.bad("the connection is dead after a stall"):
            return None
        return super().advance(job)

    def cancel(self, job):
        if job["status"] != "Running":
            return super().cancel(job)
        if self.bad("a cancelled job waits for its server"):
            return None
        goal = self.real(job["plan"][0][1])
        stage = goal.with_name(job["stage"] or ".fx-stage-none")
        if self.bad("a left-over file is not named"):
            pass
        elif stage.exists():
            stage.unlink()
        if self.bad("Cancel loses the older file"):
            goal.unlink()
        return super().cancel(job)

    # agent-device and adb

    def command(self, *args, stdin=None):
        if args[0] == "back" and self.top and self.top[0] == "form2":
            changed = self.text["form name"] != self.top[1] or self.text["form password"]
            if changed or self.bad("the form asks without a change"):
                self.show("leave", self.top[1])
            else:
                self.show("connections")
            return ""
        return super().command(*args, stdin=stdin)

    def stop(self):
        super().stop()
        self.connecting = self.problem = None

    def shell(self, command, stdin=None):
        if command in ("input keyevent 223", "input keyevent 224"):
            self.dark = command.endswith("3")
        elif command.startswith("dumpsys power | grep mWakefulness"):
            return 0, f"  mWakefulness={'Asleep' if self.dark else 'Awake'}\n"
        elif command.startswith("dumpsys power | grep -E"):
            if "\\b" in command:
                return 0, "grep: bad regex: trailing backslash (\\)\n"
            busy = any(job["status"] == "Running" for job in self.jobs)
            held = not self.bad("a copy without a wake lock") if busy else self.bad("a wake lock stays")
            return 0, "  PARTIAL_WAKE_LOCK              'FileXplorer:jobs' ACQ=-1s231ms (uid=10001 pid=1)\n" if held else ""
        elif command.startswith("dumpsys package"):
            code, text = super().shell(command, stdin)
            return code, f"    userId=10001\n{text}"
        elif command != "wm dismiss-keyguard":
            return super().shell(command, stdin)
        return 0, ""
