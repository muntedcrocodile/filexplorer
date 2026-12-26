# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app and phone, with the screen off while the question for a new folder is open."""
from fake_idle import SAID
from fake_look import LookApp
from steps_idle_dark import CLOCKS


class DarkApp(LookApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.off_at, self.slept, self.woke, self.only_shown = 0.0, 0.0, 0.0, None

    def asks(self):
        return bool(self.top) and self.top[0] == "new" and self.server_of(self.here) == "webdav" and self.text.get("Name") == "idle-dark"

    def shell(self, command, stdin=None):
        if command == CLOCKS:
            return self.clocks()
        if command == "input keyevent 223":
            self.off_at = self.clock()
        elif command == "input keyevent 224" and self.dark:
            self.slept += (self.clock() - self.off_at) / 2
            self.woke = self.clock() - self.slept
            if self.asks():
                self.after_dark()
        return super().shell(command, stdin)

    def clocks(self):
        now, gone = self.clock(), self.clock() - self.off_at
        slept = self.slept + (gone / 2 if self.dark else 0)
        state, woke = "Asleep" if self.dark else "Awake", self.woke
        if gone > 30:
            if self.bad("the phone does not answer in the dark"):
                return 1, "error"
            if self.bad("the screen comes on in the dark"):
                woke = now - slept - 5
            if self.bad("the screen is off too briefly"):
                now -= 20
        return 0, f"{now:.2f} 1.00\n  mWakefulness={state}\n  mLastWakeTime={int(woke * 1000)} ({int((now - slept - woke) * 1000)} ms ago)\n"

    def after_dark(self):
        if self.bad("the question is gone after the dark"):
            self.show()
        elif self.bad("the typed name is gone after the dark"):
            self.text["Name"] = ""
        elif self.bad("Android ends the app in the dark"):
            self.pid += 1

    def draw_new(self):
        super().draw_new()
        if self.asks():
            next(node for node in self.nodes if node["label"] == "Create")["act"] = self.create_after_dark
            if self.text.get("said"):
                self.node(self.text["said"])

    def create_after_dark(self):
        if self.bad("Create fails after the dark"):
            self.text["said"] = SAID
            return
        if self.bad("a new folder is only in the app"):
            self.only_shown = self.here
        else:
            self.real(self.under(self.text["Name"])).mkdir()
        self.show()

    def draw_explore(self):
        super().draw_explore()
        if self.only_shown == self.here:
            self.node("idle-dark/")
