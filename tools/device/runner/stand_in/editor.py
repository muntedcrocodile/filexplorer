# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's text editor: saving, what happens to text that was not saved, and Find."""
import os
import re

from stand_in.jobs import SAID


class Editor:
    def begin(self):
        self.unsaved, self.drafts = {}, {}         # path: text; and name: text, of the restored app

    def end_app(self):
        if self.running and self.top and self.top[0] == "editor" and self.dirty(self.top[1]) and not self.bad("unsaved text is lost"):
            self.unsaved[str(self.top[1])] = self.text["editor"]
        self.coming, self.bar, self.accepted, self.opened_as = None, None, False, None       # a question that comes a moment later; the bar for Find; whether the file may be replaced; its bytes when it was opened

    def open(self, path):
        container = self.container_of(self.under(path.name))
        if re.search(r"\.(zip|tar|tar\.gz|7z)$", path.name):
            return self.open_archive(path)
        if container and self.locked(container):
            return self.show("password", container, path)
        if "/folders/" in str(path) and not (path.exists() and os.access(path, os.R_OK)):
            silent = self.bad("the app is silent about a file it may not read")
            return self.show("message", "" if silent else f"{path.name} no longer exists." if path.is_symlink() else f"FileXplorer isn't allowed to read {path.name}.", "")
        self.text["editor"] = "something else" if self.bad("another text is shown") else path.read_text(errors="replace").rstrip("\n")
        self.accepted, self.bar, self.opened_as = False, None, path.read_bytes()
        for each in ("find", "replace"):
            self.text.pop(each, None)
        self.coming = [2, path] if str(path) in self.unsaved and "/update/" not in str(path) else None          # the question comes a moment after the text
        return self.show("editor", path)

    def dirty(self, path):
        return self.text.get("editor") != path.read_text(errors="replace").rstrip("\n") and not self.container_of(self.here)

    def draw_editor(self, path, said=None):
        leaves = self.dirty(path) and path.read_bytes() == self.opened_as
        for x, label, act in ((0, "Close", lambda: self.show("leaving", path) if leaves else self.show()), (300, "Undo", None), (600, "Find", lambda: setattr(self, "bar", {"on": set(), "at": None, "replace": False})),
                              (900, "Save", lambda: self.save(path)), (1200, "More", lambda: self.show("line", path))):
            self.node(label, act, x=x, y=210, width=100)
        self.y = 210
        self.node(self.text["editor"], kind="text-field", editable=True, key="editor")
        if said:
            self.node(said)
        if self.bar is not None:
            self.draw_find()

    def save(self, path):
        """The first save of an opened file asks."""
        if path.read_bytes() != self.opened_as:
            return self.write_text(path) if self.bad("Save replaces a changed file without asking") else self.show("changed", path)
        return self.write_text(path) if self.accepted else self.show("saving", path)

    def draw_saving(self, path):
        def agreed():
            self.accepted = True
            if self.server_of(self.here) == "rclone" and self.bad("after the question whether to save nothing happens"):
                return self.show("editor", path)
            return None if self.server_of(self.here) == "rclone" and self.bad("the question whether to save stays") else self.write_text(path)
        self.ask(f"Save {path.name}?", "The original will move to a backup before the new file takes its place. A concurrent change may escape the final check. "
                 "An interruption can leave both files for recovery.", {"Cancel": lambda: self.show("editor", path), "Save": agreed})

    def write_text(self, path):
        if self.server_of(self.here) == "rclone" and not self.bad("the editor writes on rclone"):
            return self.show("saveas", path)
        if self.idles(self.here) and self.broken("save"):
            return self.show("editor", path, SAID)
        if not (self.bad("the editor does not save") or self.idles(self.here) and self.bad("the editor only says that it saved") or path.name == "find.txt" and self.bad("Replace is not saved")):
            path.write_text(self.text["editor"] + "\n" * (path.name == "find.txt"))
        self.opened_as = path.read_bytes()
        return self.show("editor", path, f"Saved {path.name}")

    def draw_saveas(self, path):
        self.node("Save as…")
        self.field("New file name")
        self.node(f"Safe replacement is unavailable. The original stays unchanged. Save a new file in {self.here}.")
        self.keyboard()
        self.ask({"Cancel": lambda: self.show("editor", path), "Save": None})

    def draw_leaving(self, path):
        self.ask("Save changes?", {"Cancel": lambda: self.show("editor", path), "Discard": self.show})

    def draw_changed(self, path):
        def reload():
            self.text["editor"], self.opened_as = path.read_text().rstrip("\n"), path.read_bytes()
            if self.bad("Reload writes the file"):
                path.write_text("my first text")
            self.show("editor", path)

        def overwrite():
            self.opened_as = path.read_bytes()
            self.save(path)
        self.ask("File changed elsewhere", {"Cancel": lambda: self.show("editor", path), "Reload": reload, "Overwrite": overwrite})

    def draw_line(self, path):
        self.node("Go to line…", lambda: self.show("number", path))

    def draw_number(self, path):
        self.node("Go to line")
        self.field("Line number")
        self.node("Go", lambda: self.show("editor", path))

    # Text that was not saved

    def after_text_opened(self):
        if self.coming:
            self.coming[0] -= 1
            if self.coming[0] <= 0:
                path, self.coming = self.coming[1], None
                if self.top == ("editor", path):
                    self.show("restore", path)

    def draw_restore(self, path):
        def answer(choice):
            if choice == "Discard" and self.bad("Discard takes all unsaved text"):
                self.unsaved = {str(path): ""}
            if choice == "Restore":
                text = self.unsaved[str(path)]
                self.text["editor"] = text[:5] if self.bad("Restore cuts the text") else text
            if choice != "Not now" or self.bad("Not now throws the text away"):
                self.unsaved.pop(str(path))
            self.show("editor", path)
        self.ask("Restore unsaved changes?", f"Changes to {path.name} from 12:00 were not saved before the editor closed.",
                 {choice: lambda choice=choice: answer(choice) for choice in ("Discard", "Not now", "Restore")})

    def draw_drafts(self):
        self.node("Unsaved changes")
        for path, text in {**self.drafts, **self.unsaved}.items():
            self.ask(path.rpartition("/")[2], f"Saved 12:00 · {len(text)} characters · UTF-8")

    # Find

    def draw_find(self):
        number, problem = self.look_for()
        y = self.y = self.y + 110
        self.node(self.text.get("find", ""), kind="text-field", editable=True, key="find", x=0, y=y, width=600)
        if self.text.get("find"):
            self.node(f"{self.bar['at']}/{number}" if self.bar["at"] else str(number), x=620, y=y, width=80)
        for x, line, label, act in ((800, 0, "Previous match", None), (900, 0, "Next match", lambda: self.bar.update(at=1)), (1000, 0, "Close find", lambda: setattr(self, "bar", None)),
                                    *((x, 110, label, lambda label=label: self.bar.update(on=self.bar["on"] ^ {label})) for x, label in ((0, "Aa"), (100, ".*"))),
                                    (900, 110, "Replace…", lambda: self.bar.update(replace=True))):
            self.node(label, act, x=x, y=y + line, width=90)
        self.y = y + 110
        if problem:
            self.node(problem)
        if self.bar["replace"]:
            self.node(self.text.get("replace", ""), kind="text-field", editable=True, key="replace", x=0, width=600)
            self.node("Replace", lambda: self.replace(1), x=700, y=self.y, width=200)
            self.node("All", lambda: self.replace(0), x=1000, y=self.y, width=200)

    def look_for(self):
        """(number, problem) for the text in the field."""
        text, case, regex = self.text.get("find", ""), "Aa" in self.bar["on"], ".*" in self.bar["on"]
        if regex and "{1000}){1000}" in text:
            return 0, None if self.bad("the editor hangs on a large pattern") else "This pattern is too large. Use fewer groups or smaller repeat counts."
        if regex and "À-힣" in text and not case:
            return 0, "This pattern can't ignore case. Turn on Match case."
        flags = 0 if case and not self.bad("Match case has no effect") else re.I
        return len(re.findall(text if regex else re.escape(text), self.text["editor"], flags)) if text else 0, None

    def replace(self, count):
        text, by = self.text["find"], self.text["replace"]
        if ".*" not in self.bar["on"]:
            text = re.escape(text)
        elif not self.bad("Replace leaves the group out"):
            by = by.replace("$1", r"\1")
        self.text["editor"] = re.sub(text, by, self.text["editor"], count=count)
        self.bar["at"] = None
