# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's page Settings, and the pages behind it. Every group has a heading, and what is in it only shows while it is open."""
import shutil

GROUPS = {"View": "Sizes, time, sorting, listing, presets", "Editor": "Edit limit, recovery drafts", "Copy and move": "Modification times, permissions, verifying copies",
          "Cache": "Copies for other apps, thumbnails, archives", "Remote": "Servers: SFTP, SMB, WebDAV", "About": "Version and licences",
          "Storage access": "All-files access granted · 0 document folders"}
HIDDEN = "Show hidden entries (names starting with .)"
LARGEST = 100
LIMIT = f"Edit limit (MiB, up to {LARGEST})"
SORTED = ("Sort by Name, ascending", "Sort by Name, descending")
LICENCES = {"FileXplorer": "GNU AFFERO GENERAL PUBLIC LICENSE", "Bouncy Castle": "Copyright (c) The Legion of the Bouncy Castle Inc.", "SSHJ": "", "Sora Editor": "", "zip4j": ""}


class Settings:
    def begin(self):
        self.presets, self.hidden, self.utc, self.grants = {}, False, False, []        # a preset, and whether it sorts downwards
        self.text[LIMIT] = "10"

    def end_app(self):
        self.groups, self.read = {"View"}, 0          # the open groups; how far a licence is scrolled

    def draw_settings(self):
        self.node("Settings")
        for group, about in GROUPS.items():
            self.node(group, lambda group=group: self.groups.symmetric_difference_update({group}))
            if group in self.groups:
                self.draw_group(group)
            else:
                self.node(f"{about}, and more")          # a later version can have more in a group, and then says so here

    def draw_group(self, group):
        getattr(self, f"group_{group.partition(' ')[0].lower()}")()

    def group_view(self):
        self.choice(HIDDEN, self.hidden, lambda: setattr(self, "hidden", not self.hidden), "checkbox")
        self.choice("UTC", self.utc, lambda: None)
        self.ask("Local time", {SORTED[self.down]: lambda: setattr(self, "down", not self.down)})
        self.field("strftime format")
        for name in self.presets:
            self.node(name, width=300)
            self.node("Apply", lambda: self.grids.symmetric_difference_update({self.active}) if self.bad("a preset changes grid and list") else None, x=900, y=self.y, width=200)
            self.node("Delete", lambda name=name: self.show("unview", name), x=1200, y=self.y, width=200)
        self.field("New preset name")
        self.node("Save current", self.save_view)
        if self.as_grid:
            self.node("Reset tab to defaults", lambda: self.grids.discard(self.active))

    def save_view(self):
        name = self.text.pop("New preset name", "")
        if self.presets.get(name, self.down) != self.down and not self.bad("a preset is replaced without a question"):
            self.show("review", name)
        else:
            self.presets[name] = self.down

    def draw_review(self, name):
        self.ask(f'Replace preset "{name}"?', {"Cancel": self.show, "Replace": lambda: (self.presets.update({name: self.down}), self.show())})

    def draw_unview(self, name):
        def answer(delete):
            if delete or self.bad("Cancel deletes the preset"):
                self.presets.pop(name)
            self.show()
        self.ask(f'Delete preset "{name}"?', {"Cancel": lambda: answer(False), "Delete": lambda: answer(True)})

    def group_editor(self):
        self.field(LIMIT)
        high = int(self.text[LIMIT] or 0) > LARGEST
        self.node("Apply", x=1200, y=self.y, width=200, enabled=not high or self.bad("a limit that is too large is taken"))
        if high:
            self.node(f"The largest edit limit is {LARGEST} MiB.")
        self.node("Recovery drafts…", lambda: self.show("drafts"))

    def group_copy(self):
        pass

    def group_cache(self):
        self.ask("Copies made for other apps: 0 B. Copies less than an hour old are kept.", "Thumbnails: 1.6 MB" if self.kept else "Thumbnails: 0 B",
                 {"Clear cache": self.clear_cache, "Clear": self.clear_copies})
        self.node("Remove", self.ask_remove, enabled=self.alpine.exists())

    def clear_cache(self):
        self.say("Cleared 1.6 MB." if self.kept else "Nothing to clear yet.")
        self.kept = False
        for file in self.made if not self.bad("Clear cache leaves thumbnails") else ():
            file.unlink(missing_ok=True)
        self.made = {}

    def ask_remove(self):
        in_use = any(kind == "Linux" and shell.ended is None for (_, kind), shell in self.shells.items())
        if not in_use:
            return self.show("remove")
        self.say("Close the Linux terminals first.")
        return shutil.rmtree(self.alpine) if self.bad("Linux is removed while a shell runs in it") else None

    def draw_remove(self):
        def answer(sure):
            if sure or self.bad("Cancel removes Linux"):
                if not self.bad("Remove leaves the programs"):
                    shutil.rmtree(self.alpine)
                self.happens("Linux is removed")
            self.show()
            if sure:
                self.say("Removed the Linux system and freed 9.1 MB.")
        self.ask("Remove the Linux system?", "Files in your home folder stay, also your settings and the command history.", {"Cancel": lambda: answer(False), "Remove": lambda: answer(True)})

    def group_remote(self):
        self.node("Connections (SFTP, SMB, WebDAV)…", lambda: self.show("connections"))

    def group_storage(self):
        self.ask({("Manage" if "access" in self.trusted else "Grant") + " all-files access": lambda: setattr(self, "over", "access"), "Add document folder…": lambda: self.pick("tree")})
        for path in self.grants:
            self.node(f"primary:{path}", width=600)
            self.node("Revoke", lambda path=path: self.show("revoke", path), x=1200, y=self.y, width=100)

    def draw_revoke(self, path):
        def revoke():
            if not self.bad("a folder stays with the app"):
                self.grants.remove(path)
            self.show(*["locations"] * self.old)
        self.ask(f'Revoke access to "primary:{path}"?', {"Cancel": self.show, "Revoke": revoke})

    def group_about(self):
        self.node("About & licences", lambda: self.show("about"))

    def draw_about(self):
        self.ask(f"FileXplorer {self.version[0]} ({self.version[1]})", "Free software under the GNU Affero General Public License v3.0 or later. Source: x",
                 "Copyright © 2026 FileXplorer contributors", "OPEN-SOURCE LICENCES", {name: lambda name=name: self.show("licence", name) for name in LICENCES})

    def draw_licence(self, name):
        self.node("For more information on this, and how to apply and follow the GNU AGPL, see x" if self.read >= 3 else LICENCES[name])

    def turned_to(self, before, name):
        """The bottom bar brought another page."""
        if before == "Settings" and self.bad("the typed format is forgotten"):
            self.text["strftime format"] = ""
        if before == "Settings" and self.text[LIMIT] == "7" and self.bad("the edit limit is forgotten"):
            self.text[LIMIT] = "10"
        if name == "Jobs":
            for job in self.jobs if not self.bad("Jobs does not ask again") else ():
                job["later"] = False
            if self.unasked:
                self.escaped = True
                self.show("notify")
