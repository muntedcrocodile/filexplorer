# SPDX-License-Identifier: AGPL-3.0-or-later
"""A stand-in for the phone, the app and the servers, for the proofs and the tests.

It copies, moves and deletes real files in a temporary folder, and answers in agent-device's format.
A fault makes it do one thing wrong, and the runner must notice. It says nothing about the real app.
Every part of it is in a file of its own. This one has what they share: the screen, the taps and the state.
"""
import json
import re
from pathlib import Path

from stand_in.archives import Archives
from stand_in.connections import Connections
from stand_in.editor import Editor
from stand_in.files import Files
from stand_in.jobs import Jobs
from stand_in.old_look import OldLook
from stand_in.phone import AndroidPages
from stand_in.settings import Settings
from stand_in.shells import Shells
from faults import FAULTS
from stand_in.places import PACKAGE

# Questions that ignore an answer in the first half second, as the real ones do
GUARDED = {"trust", "delete", "forget", "saving", "changed", "leaving", "leave", "restore", "closing", "revoke", "pasting"}
QUESTIONS = ("new", "rename", "waiting", "pasting", "chmod", "delete")          # the ones that are looked at with large text


class Clock:
    def __init__(self, app):
        self.now, self.app = 0.0, app
        app.clock = self

    def __call__(self):
        return self.now

    def pause(self, seconds):
        self.now += seconds
        for _ in range(min(int(seconds), 10)):
            self.app.tick()


class FakeApp(Files, Jobs, Archives, Editor, Settings, Connections, Shells, AndroidPages, OldLook):
    apk = "0"                 # stands for the SHA-256 of the installed APK
    room, looks_at_room = 200, 0      # GiB that the phone has free

    def __init__(self, root, servers, fingerprints, fault=None):
        self.root, self.servers, self.fingerprints, self.fault = Path(root), servers, fingerprints, fault
        self.used, self.tidied, self.no_helper, self.cannot_undo = set(), set(), set(), {}     # the fault, once it happened; and what the runner's own scripts do
        self.old, self.version, self.installed = False, ("0.2.0", "200000"), "first"           # [old]: this is version 0.2.x
        self.text, self.trusted, self.running, self.pid = {}, set(), False, 4242
        self.slide = 0                # how far a question with large text is scrolled
        for part in FakeApp.__bases__:
            part.begin(self)
        self.stop()

    def stop(self):
        """The app ends. What is only in its memory is gone."""
        for part in FakeApp.__bases__:
            part.end_app(self)
        self.running, self.top, self.page = False, None, "Explore"
        self.over = None              # a page that is not the app's: see phone.py
        self.asking, self.since = None, 0.0           # the question on the screen, and when it came there

    # Faults

    def bad(self, name):
        if name and self.fault == name:
            self.used.add(name)
            return True
        return False

    def change(self, kind):
        """What the fault changes, if it is of this [kind]. See faults.py."""
        what = FAULTS.get(self.fault, ("", "", False))[3:]
        return what[0][1:] if what and what[0][0] == kind else None

    def happens(self, event, *given):
        """Something at which a fault can do its damage."""
        if (found := self.change("when")) and found[0] == event:
            if found[1](self, *given) is not False:
                self.used.add(self.fault)

    def words(self, text):
        """What the fault makes of a text of the app."""
        found = self.change("shows")
        other = re.sub(found[0], found[1] or "", text) if found else text
        self.used |= {self.fault} if other != text else set()
        return other

    def faulty(self, node):
        """What the fault makes of a node on the screen. None if it leaves it out."""
        if (words := self.words(node["label"])) != node["label"]:
            return {**node, "label": words} if words else None
        if (found := self.change("dead")) and re.fullmatch(found[0], node["label"]):
            return {**node, "act": lambda: self.used.add(self.fault)}
        return node

    # The screen

    def draw(self):
        self.nodes, self.y = [], 100
        getattr(self, f"over_{self.over}")() if self.over else self.draw_app()
        if self.old:
            self.cut_old()
        elif self.big:
            self.cut_large()
        self.nodes = [node for node in map(self.faulty, self.nodes) if node]
        return self.nodes

    def node(self, label, act=None, x=200, y=None, kind="text", width=900, hidden=False, enabled=True, height=90, **more):
        """One thing on the screen, below the one before when [y] is not given. [act] is what a tap on it does."""
        if y is None:
            self.y += 110
            y = self.y
        self.nodes.append({"index": len(self.nodes), "parentIndex": more.pop("parent", -1), "label": label, "kind": kind, "enabled": enabled,
                           "ref": f"e{len(self.nodes)}", "rect": {"x": x, "y": y, "width": width, "height": height},
                           "bundleId": PACKAGE, "act": act, "hidden": hidden, **more})
        return len(self.nodes) - 1

    def ask(self, *parts):
        """A page or a question: its words, and for a dict the buttons with what each does."""
        for part in parts:
            for label, act in part.items() if isinstance(part, dict) else ((part, None),):
                self.node(label, act)

    def field(self, key, label=None, password=False):
        # As on the phone: the label is a text of its own, inside the field.
        inside = self.node(self.text.get(key, ""), kind="text-field", editable=True, password=password, key=key)
        self.node(label or key, y=self.y, parent=inside, key=key)

    def choice(self, label, on, act, kind="radiobutton"):
        """A radio button has its words itself. A switch is a group without words, and a text beside it."""
        if kind == "radiobutton":
            return self.node(label, act, kind=kind, checked=on)
        row = self.node("", act, kind="group", checked=on)
        return self.node(label, act, y=self.y, parent=row)

    def draw_app(self):
        self.node("12:34", x=0, y=0, width=100)
        self.nodes[0]["bundleId"] = "com.android.systemui"
        waiting = self.job_that_asks()
        if self.top:
            return getattr(self, f"draw_{self.top[0]}")(*self.top[1:])
        if waiting:
            return self.draw_question(waiting) if waiting["question"] else self.draw_job_password(waiting)
        getattr(self, f"draw_{self.page.lower()}")()
        if self.toast and self.clock.now < self.toast[1]:
            self.node(self.toast[0], x=0, y=2500 if self.page == "Explore" else None, width=1400)
        active = sum(job["status"] in ("Running", "Paused", "Waiting for your choice") for job in self.jobs)
        for i, name in enumerate((f"Tabs ({len(self.tabs)})", "Explore", "Terminal", f"Jobs {active}" if active else "Jobs", "View" if self.old else "Settings")):
            no_shell = name == "Terminal" and self.server_of(self.here) in ("smb", "webdav")
            button = self.node(name + ", unavailable: only SFTP servers have one" * no_shell, lambda name=name: self.go(name), x=i * 280, y=2800, width=270, kind="group")
            self.node(name, x=i * 280, y=2800, width=270, parent=button)
        return None

    def cut_large(self):
        """With large text only a few lines of a question are on the screen at once."""
        if not (self.top and self.top[0] in QUESTIONS or not self.top and any(job["question"] for job in self.jobs)) or self.over:
            self.slide = 0
            return
        out_of_reach = self.change("out of reach") if self.wide else None
        cut = {node["rect"]["y"] for node in self.nodes if out_of_reach and re.fullmatch(out_of_reach[0], node["label"]) and (not out_of_reach[1:] or self.top and self.top[0] == out_of_reach[1])}
        self.used |= {self.fault} if cut else set()
        lines = sorted({node["rect"]["y"] for node in self.nodes if node["rect"]["y"] >= 100} - ({max(cut)} if cut else set()))
        # On its side, a text can be taller than its room. Then only every third scroll changes what is seen.
        slow, window = (3, 4) if self.wide else (1, 6)
        last = max(0, len(lines) - window)
        self.slide = min(self.slide, (last + 1) // 2 * slow)
        first = min(self.slide // slow * 2, last)
        for node in self.nodes:
            node["hidden"] |= node["rect"]["y"] >= 100 and node["rect"]["y"] not in lines[first:first + window]

    def say(self, text):
        """A message that goes away by itself."""
        self.toast = text, self.clock.now + 4

    def show(self, *top):
        self.top = top or None
        if top and top[0] in ("delete", "saving"):           # these questions ask the server first
            self.request()

    def go(self, name):
        """A tap on the bottom bar."""
        before, name = self.page, name.split()[0]           # "Jobs 1"
        if name == "Tabs":
            return self.show("drawer")
        if name == "Terminal" and self.inside and not self.bad("the Terminal button opens no menu"):
            self.kind_menu = True
            return None
        self.kind_menu, self.page = False, name
        return self.turned_to(before, name)

    def keyboard(self):
        """The phone's keyboard comes back over the bottom of a question. Its words are not the app's."""
        for x, (kind, label) in enumerate((("button", "Float keyboard"), ("text", "No suggestion"), ("text", SUGGESTION), ("button", "Voice input"))):
            self.node(label, x=x * 300, y=2900, width=290, kind=kind)
        self.node("q", x=0, y=3000, width=90, kind="key")

    def visible(self, name):
        return name if self.bad("a hidden character is shown raw") else name.replace("\u202e", "\\u202e")

    # agent-device

    def command(self, *args, stdin=None):
        self.escaped = False
        act = getattr(self, f"do_{args[0]}", None)
        return (act(*args[1:], stdin=stdin) if act else None) or ""

    def do_snapshot(self, *_, stdin=None):
        self.tick()
        if self.question() != self.asking:
            self.asking, self.since = self.question(), self.clock.now
        nodes = [{key: value for key, value in node.items() if key not in ("act", "hidden", "key")} for node in self.draw() if not node["hidden"]]
        return json.dumps({"success": True, "data": {"nodes": nodes}}, default=str)

    def question(self):
        """What the app asks at the moment, if it is one of the questions that ignore a tap at first."""
        if self.top or self.over:
            return self.top if self.top and self.top[0] in GUARDED and not self.over else None
        waiting = self.job_that_asks()
        return waiting and (waiting["title"], waiting["question"])

    def do_press(self, x, y=None, *more, stdin=None):
        if x.startswith("text="):
            return self.notification_tapped()
        if "--double-tap" in more or "--count" in more:
            return self.twice(int(x), int(y))
        if self.question() is None or self.question() == self.asking and self.clock.now - self.since >= 0.5:
            self.press(int(x), int(y))
        return None

    def press(self, x, y):
        for node in reversed(self.draw()):
            box = node["rect"]
            if node["act"] and node["enabled"] and box["x"] <= x < box["x"] + box["width"] and box["y"] <= y < box["y"] + box["height"]:
                node["act"]()
                return

    def twice(self, x, y):
        """A double tap. A real app ignores the second tap, because it comes before anybody can have read what is on the screen."""
        before, waited, asked = self.top and self.top[0], self.noted and not self.top, self.job_that_asks()
        self.press(x, y)
        if asked and not self.top:
            if self.bad("the second tap answers the next question"):
                for _ in range(5):
                    self.tick()
                self.press(x, y)
        elif waited and self.noted and self.noted["pastes"] and self.bad("a second tap on Paste copies again"):
            self.busy = 0.0
            self.paste()
        elif before == "delete" and self.bad("a second tap starts a second job"):
            self.new_job("Delete", self.jobs[0]["title"], status="Completed")
        elif before == "changed" and self.bad("the second tap answers the question whether to save"):
            self.write_text(self.top[1])
        elif self.bad({"delete": "the second tap reaches the list behind Delete", "leaving": "the second tap reaches the list behind Discard",
                       "changed": "the second tap leaves the editor", "trust": "the second tap reaches the server's folder"}.get(before)):
            self.page = "Explore"
            self.press(x, y) if before != "changed" else self.show()

    def do_fill(self, ref, text="", *_, stdin=None):
        key = next(node["key"] for node in self.draw() if node["ref"] == ref[1:])
        self.text[key] = stdin if text == "--text-stdin" else text
        if self.top and self.top[0] == "new" and self.bad("agent-device is too slow"):
            self.clock.now += 11

    def do_screenshot(self, path, *_, stdin=None):
        Path(path).write_bytes(self.photo())

    def do_open(self, *args, stdin=None):
        """After a stop the tab on the screen connects again, and asks about a server that nobody trusted yet."""
        if "--relaunch" in args:
            self.stop()
        started, self.running = not self.running, True
        self.over = None
        name = self.came.get(self.active)
        if started and name in self.connections and self.is_ssh(name) and (name not in self.trusted or self.bad("the app asks about a known server again")):
            self.show("trust", name)
        self.happens("opened")
        for job in self.jobs:
            if job["status"] == "Paused" and self.bad("the paused copy starts by itself"):
                job["status"] = "Running"

    def do_back(self, *_, stdin=None):
        if self.kind_menu:
            self.kind_menu = False
        elif self.over:
            self.over = None
        elif self.top:
            self.leave_question()
        elif self.listing:
            if self.bad("Back does nothing while an archive opens"):
                self.listing[1] = 200
            else:
                self.move_to(self.listing[0])
        elif self.page != "Explore":
            self.page = "Explore"
        elif self.selected:
            self.selected = []
        else:
            self.go_back()

    def leave_question(self):
        kind, *about = self.top
        if kind == "form2" and (self.text["form name"] != about[0] or self.text["form password"] or self.bad("the form asks without a change")):
            return self.show("leave", *about)
        return self.show(*{"form2": ("connections",), "licence": ("about",)}.get(kind, ()))


SUGGESTION = "congratulations"       # a word that the keyboard offers
