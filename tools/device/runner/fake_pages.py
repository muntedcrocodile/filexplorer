# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app's Jobs and Settings pages, tabs with a shell, notifications, shortcuts and licences."""
import os
import re

from fake_answers import AnswersApp
from fake_restore import LIMIT

SORTED = ("Sort by Name, ascending", "Sort by Name, descending")
ORDER = {"Failed": 0, "Skipped": 1, "Done": 2}


class PagesApp(AnswersApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.down, self.views, self.said, self.sleeping, self.left = False, {}, None, None, False
        self.stray, self.read = "", 0

    # Jobs

    def advance(self, job):
        source, target, name = job["plan"][0] if job["plan"] and job["plan"][0] else (None, None, None)
        job["ticks"] = job.get("ticks", 0) + 1
        if "one-name.zip" in job["title"] and job["ticks"] < 5:
            return None              # it is large, so it takes a while
        if target and source.is_file() and not os.access(source, os.R_OK):
            job["failed"] = 1
            job["results"].append(("Failed", name, "Your account on the server is not allowed to do this with this item."
                                   if not self.bad("an error text names an exception") else "java.io.IOException: EACCES"))
            return self.next(job, None)
        return super().advance(job)

    def end(self, job):
        super().end(job)
        if job.get("failed") and job["status"] == "Completed":
            job["status"] = "Completed with problems"

    def draw_jobs(self):
        for job in self.jobs:
            if not self.bad("failed items come last"):
                job["results"].sort(key=lambda each: ORDER[each[0]])
        super().draw_jobs()
        for job in self.jobs:
            if job["question"]:
                self.node("Answer…", lambda job=job: job.update(later=False))
        if any(job.get("failed") for job in self.jobs) and not self.bad("the results go without a question"):
            node = next(node for node in self.nodes if node["label"] == "Clear finished")
            clear = node["act"]
            node["act"] = lambda: self.show("clearing", clear)

    def draw_clearing(self, clear):
        self.node("Clear finished jobs?")
        self.node("Cancel", self.show)
        self.node("Clear", lambda: (clear(), self.show()))

    def draw_question(self, job):
        super().draw_question(job)

        def later():
            job["later"] = True
            if job["title"].startswith('Copy "ask2') and self.bad("Decide later answers the question"):
                job.update(question=None, status="Completed", plan=[], skipped=1)
        next(node for node in self.nodes if node["label"] == "Decide later")["act"] = later

    # The list

    def order(self, paths):
        paths = super().order(paths)
        return paths[::-1] if self.down and not self.bad("the sort button does nothing") else paths

    def draw_explore(self):
        super().draw_explore()
        self.node("Back", x=0, y=100, width=90)
        self.node("Forward", x=100, y=100, width=90)
        if self.big and self.bad("a button is cut off with large text"):
            for node in self.nodes:
                if node["label"] == "Info":
                    node["rect"]["x"] = 1400

    # Settings

    def draw_group(self, group):
        self.text.setdefault(LIMIT, "10")
        super().draw_group(group)
        at = lambda label: next(node for node in self.nodes if node["label"] == label)
        if group == "View":
            self.node("Local time")
            self.node(SORTED[self.down], lambda: setattr(self, "down", not self.down))
            at("Save current")["act"] = self.save_view
            for name in self.views:
                self.node(name, width=300)
                self.node("Delete", lambda name=name: self.show("unview", name), x=1200, y=self.y, width=200)
        elif group == "Cache":
            at("Clear cache")["act"] = self.clear_cache
            if self.said:
                self.node(self.said)
                self.said = None
        elif group == "Editor":
            limit = next(node for node in self.nodes if node.get("key") == LIMIT and node.get("editable"))
            self.node("Apply", lambda: None, x=1200, y=limit["rect"]["y"], width=200)
            high = int(re.search(r"up to (\d+)", LIMIT)[1])
            if int(self.text.get(LIMIT) or 0) > high:
                self.nodes[-1]["enabled"] = self.bad("a limit that is too large is taken")
                self.node(f"The largest edit limit is {high} MiB.")

    def go(self, name):
        if self.page == "Settings" and self.bad("the typed format is forgotten"):
            self.text["strftime format"] = ""
        if self.page == "Settings" and self.text.get(LIMIT) == "7" and self.bad("the edit limit is forgotten"):
            self.text[LIMIT] = "10"
        super().go(name)
        if name.startswith("Jobs") and not self.bad("Jobs does not ask again"):
            for job in self.jobs:
                job["later"] = False

    def clear_cache(self):
        self.said = "Cleared 1.6 MB." if self.kept else "Nothing to clear yet."
        if self.bad("Clear cache says nothing"):
            self.said = None
        self.kept = False

    def save_view(self):
        name = self.text.pop("New preset name", "")
        if name != "auto-view":
            self.presets.append(name)
        elif self.views.get(name, self.down) != self.down and not self.bad("a preset is replaced without a question"):
            self.show("review", name)
        else:
            self.views[name] = self.down

    def draw_review(self, name):
        self.node(f'Replace preset "{name}"?')
        self.node("Cancel", self.show)
        self.node("Replace", lambda: (self.views.update({name: self.down}), self.show()))

    def draw_unview(self, name):
        self.node(f'Delete preset "{name}"?')
        self.node("Cancel", lambda: (self.views.clear() if self.bad("Cancel deletes the preset") else None, self.show()))
        self.node("Delete", lambda: (self.views.pop(name), self.show()))

    # Tabs, the terminal and notifications

    def ask_close(self, number):
        if number == self.sleeping and not self.bad("a tab closes without a question"):
            return self.show("closing", number)
        return super().ask_close(number)

    def draw_closing(self, number):
        def answer(close):
            if close or self.bad("Cancel ends the shell"):
                self.sleeping = None
            self.show("drawer")
            if close:
                self.close_tab(number)
        self.node("Close tab and end its shell?")
        self.node("Cancel", lambda: answer(False))
        self.node("Close tab", lambda: answer(True))

    def run_typed(self):
        if self.typed.startswith("sleep "):
            self.sleeping = self.active
            return None
        self.typed, self.stray = self.stray + self.typed, ""
        return super().run_typed()

    def draw(self):
        if self.left:
            self.nodes, self.y = [], 100
            self.node("Home")
            return self.nodes
        return super().draw()

    def notices(self):
        asked = any(job["question"] for job in self.jobs) and not self.bad("no notification about a question")
        zipped = ["Compress one-name.zip" if self.bad("the notification has another name for the job") else job["title"]
                  for job in self.jobs if job["title"].startswith("Create") and job["status"] == "Running"]
        return zipped + (["File job needs your choice"] if asked else [])

    def shortcut(self, number):
        if self.page == "Terminal" and self.bad("a shortcut writes into the terminal"):
            self.stray += "x"
        if number == 0:
            return self.show("drawer")
        self.page = ("Explore", "Terminal", "Jobs", "Settings")[number - 1 if not self.bad("a shortcut opens another page") else 3]
        return None

    # Licences

    def draw_about(self):
        super().draw_about()
        for name in ("SSHJ", "Sora Editor", "zip4j"):
            if not (name == "zip4j" and self.bad("a licence is not listed")):
                self.node(name)

    def draw_licence(self, name):
        if name != "FileXplorer" or self.read < 3:
            super().draw_licence(name)
        elif not self.bad("the licence text stops early"):
            self.node("For more information on this, and how to apply and follow the GNU AGPL, see x")
        else:
            self.node("more text")

    # agent-device and adb

    def command(self, *args, stdin=None):
        if args[0] == "press" and args[1].startswith("text="):
            self.left, self.page = self.bad("the notification opens nothing"), "Jobs"
            return ""
        if args[0] == "open":
            self.left = False
        if args[0] == "swipe" and self.top and self.top[0] == "licence":
            self.read += 1
            return ""
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if command.startswith("input keycombination 113 59 "):
            self.shortcut(int(command.split()[-1]) - 8)
        elif command == "input keyevent 3":
            self.left = True
        elif command.startswith("dumpsys notification"):
            text = command.rpartition("-F ")[2].strip("'")
            return 0, f"{sum(text in each for each in self.notices())}\n"
        elif command.startswith("ps -A -o ARGS"):
            return 0, f"{int(self.sleeping is not None)}\n"
        elif command.startswith("dumpsys package"):
            code, text = super().shell(command, stdin)
            return code, text.replace("targetSdk=36", "targetSdk=35") if self.bad("the app targets an old Android") else text
        elif not command.startswith("cmd statusbar"):
            return super().shell(command, stdin)
        return 0, ""
