# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app under a double tap, and with text that was not saved."""
from fake_idle import IdleApp


class AnswersApp(IdleApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.coming, self.unsaved, self.opened_as = None, {}, None     # path: text; and the file as it was when the editor opened it

    def edits(self, path):
        return "/update/" not in str(path) and self.root / "opened" not in path.parents

    # A real app ignores the second tap, because it comes before anybody can have read what is on the screen

    def twice(self, x, y):
        before, waited = self.top and self.top[0], self.noted and not self.top
        asked = next((job for job in self.jobs if job["question"]), None)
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
            self.jobs.append(dict(self.jobs[0], plan=[], status="Completed"))
        elif before == "changed" and self.bad("the second tap answers the question whether to save"):
            self.write_text(self.top[1])
        elif self.bad({"delete": "the second tap reaches the list behind Delete", "leaving": "the second tap reaches the list behind Discard",
                       "changed": "the second tap leaves the editor", "trust": "the second tap reaches the server's folder"}.get(before)):
            self.page = "Explore"
            self.press(x, y) if before != "changed" else self.show()

    # The editor

    def open(self, path, folder):
        super().open(path, folder)
        if self.top and self.top[0] == "editor" and self.edits(path):
            self.opened_as = path.read_bytes()
            if str(path) in self.unsaved:
                self.coming = [2, path]          # the question comes a moment after the text

    def tick(self):
        super().tick()
        if self.coming:
            self.coming[0] -= 1
            if self.coming[0] <= 0:
                path, self.coming = self.coming[1], None
                if self.top == ("editor", path):
                    self.show("restore", path)

    def draw_restore(self, path):
        def answer(choice):
            if choice == "Discard":
                self.unsaved.clear() if self.bad("Discard takes all unsaved text") else self.unsaved.pop(str(path))
            if choice == "Not now" and self.bad("Not now throws the text away"):
                self.unsaved.pop(str(path))
            if choice == "Restore":
                text = self.unsaved.pop(str(path))
                self.text["editor"] = text[:5] if self.bad("Restore cuts the text") else text
            self.show("editor", path)
        self.node("Restore unsaved changes?")
        self.node(f"Changes to {path.name} from 12:00 were not saved before the editor closed.")
        for choice in ("Discard", "Not now", "Restore"):
            self.node(choice, lambda choice=choice: answer(choice))

    def dirty(self, path):
        return self.text.get("editor") != path.read_text(errors="replace").rstrip("\n")

    def draw_editor(self, path, message=None):
        super().draw_editor(path, message)
        if self.edits(path) and self.dirty(path) and path.read_bytes() == self.opened_as:
            next(node for node in self.nodes if node["label"] == "Close")["act"] = lambda: self.show("leaving", path)

    def draw_leaving(self, path):
        self.node("Save changes?")
        self.node("Cancel", lambda: self.show("editor", path))
        self.node("Discard", self.show)

    def save(self, path):
        if self.edits(path) and path.read_bytes() != self.opened_as:
            return self.write_text(path) if self.bad("Save replaces a changed file without asking") else self.show("changed", path)
        return super().save(path)

    def write_text(self, path):
        super().write_text(path)
        if self.edits(path):
            self.opened_as = path.read_bytes()

    def draw_changed(self, path):
        def overwrite():
            self.opened_as = path.read_bytes()
            self.save(path)

        def reload():
            self.text["editor"], self.opened_as = path.read_text().rstrip("\n"), path.read_bytes()
            if self.bad("Reload writes the file"):
                path.write_text("my first text")
            self.show("editor", path)
        self.node("File changed elsewhere")
        self.node("Cancel", lambda: self.show("editor", path))
        self.node("Reload", reload)
        self.node("Overwrite", overwrite)

    def draw_drafts(self):
        super().draw_drafts()
        for path, text in self.unsaved.items():
            self.node(path.rpartition("/")[2])
            self.node(f"Saved 12:00 · {len(text)} characters · UTF-8")

    def stop(self):
        if self.top and self.top[0] == "editor" and self.edits(self.top[1]) and self.dirty(self.top[1]):
            if not self.bad("unsaved text is lost"):
                self.unsaved[str(self.top[1])] = self.text["editor"]
        super().stop()

    # agent-device and adb

    def command(self, *args, stdin=None):
        if args[0] == "press" and ("--double-tap" in args or "--count" in args):
            self.twice(int(args[1]), int(args[2]))
            return ""
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if command == "dumpsys input":
            return 0, "".join(f"  MotionEvent(deviceId=1, action={action}, x), age={age}ms\n" for action, age in
                              (("DOWN", 190), ("UP", 150), ("DOWN", 90), ("UP", 50)))
        return super().shell(command, stdin)
