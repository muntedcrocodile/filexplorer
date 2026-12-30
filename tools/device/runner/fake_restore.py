# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app as it is freshly installed, a backup to bring back, Android's settings, and a server in the local network."""
import hashlib
import json
import os
import re
import shutil

from checks import in_sh
from fake_app import LOCAL
from fake_screens import ScreensApp
from steps_lan import NAME
from steps_restore import RESTORE, home_command

PACKAGE = "dev.muntedcrocodile.filexplorer"
LIMIT = "Edit limit (MiB, up to 100)"
SEED = "FileXplorerFixtures/test-work"
FILES, COPIED = 400, 50
FOLDER = "test-home"
OLD_LIST = "the list of the home is one of an earlier run"


class RestoreApp(ScreensApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.fresh, self.brought, self.level, self.keys, self.utc, self.starts = False, False, 0, set(), False, 0
        self.text[LIMIT] = "10"
        self.lan, self.lan_answer, self.page_of = None, "text", None

    # The backup

    def install(self, note):
        """A new installation, the files of the paused job, and the file that tells what the backup holds."""
        self.fresh = True
        base = self.root / "sdcard" / SEED
        for number in range(FILES):
            for folder in ("seed-src", "seed-dst/seed-src")[:2 if number < COPIED else 1]:
                (base / folder).mkdir(parents=True, exist_ok=True)
                (base / folder / f"f{number:03}.txt").write_text(f"{number}\n")
        note.write_text(json.dumps({
            "tabs": 12, "bookmarks": ["test bookmark"], "view": {"UTC": True, "Show hidden entries (names starting with .)": True}, "time format": "%H.%M", "presets": ["test preset"],
            "edit limit": 23, "connections": ["one", "two", "three"], "host keys": ["one", "two"], "draft characters": 42, "finished jobs": 8,
            "paused": {"done": COPIED + 1, "total": FILES + 1}, "home folder": FOLDER,
            "home": {"run.sh": ["700", "file", 1_000_000_000, hashlib.sha256(b"echo\n").hexdigest()], "sub": ["700", "folder", None, None],
                     "sub/a b.txt": ["600", "file", 1_000_000_000, hashlib.sha256(b"text\n").hexdigest()], "link": ["777", "link", None, "run.sh"]}}))

    def marks(self):
        more = {"the restore adds a bookmark that is named like the tabs": "Tabs, to read", "the restore adds a bookmark that is named like a tab": "3. Trip"}
        return super().marks() + [(f"{LOCAL}/more", name) for fault, name in more.items() if self.bookmarks and self.bad(fault)]

    def unpack(self):
        """What the app has when it starts after the restore."""
        self.tabs = [LOCAL] * (11 if self.bad("the restore loses a tab") else 12)
        self.bookmarks, self.bookmark = ([] if self.bad("the restore loses the bookmark") else [LOCAL]), "test bookmark"
        self.utc = self.hidden = not self.bad("the restore resets the view")
        self.text["strftime format"] = "%Y" if self.bad("the restore loses the time format") else "%H.%M"
        self.presets = [] if self.bad("the restore loses the preset") else ["test preset"]
        self.text[LIMIT] = "10" if self.bad("the restore loses the edit limit") else "23"
        self.connections = {name: ("sftp", False) for name in ("one", "two", "three")[1 if self.bad("the restore loses a connection") else 0:]}
        self.keys = {"one"} if self.bad("the restore loses a server's key") else {"one", "two"}
        self.drafts = {"draft.txt": "x" * (41 if self.bad("the restore cuts the draft") else 42)}
        self.selected = []
        self.tabs[0] = f"{LOCAL}/{SEED}"
        self.start_job("Copy", ["seed-src"], f"{LOCAL}/{SEED}/seed-dst")
        self.tabs[0], paused = LOCAL, self.jobs[0]
        paused["done"] = 0 if self.bad("the restore forgets how far the job was") else COPIED + 1
        paused.update(status="Paused", plan=paused["plan"][COPIED + 1:], results=[("Done", f"f{number:03}.txt", None) for number in range(COPIED)])
        for number in range(7 if self.bad("the restore loses a finished job") else 8):
            self.jobs.append({**paused, "title": f'Copy "file{number}.txt" → {LOCAL}/x', "status": "Completed", "plan": [], "done": 1, "items": 1, "total": 0})
        self.write_records(paused)
        home = self.home / FOLDER
        (home / "sub").mkdir(parents=True)
        for path, text, mode in (("run.sh", "echo\n", 0o700), ("sub/a b.txt", "text\n", 0o600)):
            (home / path).write_text(text)
            (home / path).chmod(0o644 if self.bad("the restore changes a mode") else mode)
            os.utime(home / path, (1_000_000_000, 1_000_000_000))
        (home / "sub").chmod(0o700)
        if self.bad("the restore loses a link"):
            (home / "link").write_text("echo\n")
        else:
            (home / "link").symlink_to("run.sh")

        if self.bad(OLD_LIST):
            work = "/sdcard/FileXplorerFixtures/test-work/auto"
            self.typed = in_sh(f"mkdir -p {work}; {home_command(FOLDER)} > {work}/home.txt; echo 0 > {work}/home-done.txt")
            super().run_typed()

    def write_records(self, paused):
        """The app's own record of each job. What the page Jobs shows is the same for a job on other files."""
        tests = f"{LOCAL}/{SEED}"
        if self.bad("the paused job is a move"):
            paused["title"] = paused["title"].replace("Copy", "Move", 1)
        source = f"{LOCAL}/Documents" if self.bad("the paused job copies from another folder") else tests
        if self.bad("the paused job copies to another folder"):
            paused["title"] = paused["title"].replace(f"→ {tests}", f"→ {tests}/../../Documents")
        folder = self.home.parent / "jobs"
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir()
        for number, job in enumerate(self.jobs):
            what, _, target = job["title"].partition(" → ")
            path = f"{source}/seed-src" if job is paused else f"{LOCAL}/x/file.txt"
            record = {"status": "RUNNING", "kind": "ops.transfer", "title": job["title"],
                      "spec": {"sources": [{"k": "local", "path": path}], "dest": {"k": "local", "path": target}, "move": what.startswith("Move")}}
            lines = ['["FXJ",3]', f"00000000 00000000 {json.dumps(record)}", f"00000000 00000000 {json.dumps({'status': job['status'].upper()})}"]
            (folder / f"{number}.json").write_text("\n".join(lines) + "\n")

    def run_typed(self):
        if "home-done.txt" in self.typed and self.bad(OLD_LIST):
            return None                       # the new command does not finish
        if self.typed != RESTORE:
            return super().run_typed()
        self.brought = not self.bad("the restore does nothing")
        return None

    def stop(self):
        super().stop()
        if self.brought:
            self.brought, self.fresh = False, False
            self.unpack()
        elif self.connections and not self.fresh:
            self.starts += 1
            if self.starts >= 2 and "one" in self.connections and self.bad("a connection is gone at the next start"):
                self.connections.pop("one")

    def advance(self, job):
        if "seed-src" in job["title"]:
            if self.fault == "the paused job does not go on" and self.bad(self.fault):
                return None
            old = self.root / "sdcard" / SEED / "seed-dst/seed-src/f003.txt"
            if self.bad("the resumed job empties a finished file"):
                old.write_text("")
        return super().advance(job)

    # Screens

    def draw(self):
        if self.page != "Android":
            return super().draw()
        self.nodes, self.y = [], 100

        for label, act in ((("FileXplorer", None), ("Open", None), ("Force stop", lambda: setattr(self, "level", 1))),
                           (("Force stop?", None), ("Cancel", None), ("OK", self.forced)))[self.level]:
            self.node(label, act)
        return self.nodes

    def forced(self):
        self.level = 0
        if self.page_of == PACKAGE and not self.bad("Force stop does nothing"):
            self.stop()
            self.page = "Android"

    def draw_explore(self):
        super().draw_explore()
        if self.fresh and "access" not in self.trusted:
            self.node("All-files access is off: shared storage listings may be incomplete.", x=0, y=2550, width=1000)
            self.node("Grant", lambda: setattr(self, "page", "Access"), x=1100, y=2550, width=200)

    def draw_access(self):
        if "access" in self.trusted and self.bad("the switch for all files has no effect"):
            self.trusted.discard("access")
        super().draw_access()

    def draw_group(self, group):
        super().draw_group(group)
        if group == "View":
            self.choice("UTC", self.utc, lambda: None)
            self.field("strftime format")
        elif group == "Editor":
            self.field(LIMIT)

    def draw_connections(self):
        super().draw_connections()
        for node in self.nodes:
            if node["label"].startswith("Edit "):
                node["act"] = lambda name=node["label"][5:]: self.show("profile", name)

    def draw_profile(self, name):
        self.node(f"Edit {name}")
        self.node("Close", lambda: self.show("connections"))
        self.field("Server address")
        self.node("Server identity")
        self.node("ssh-ed25519\nSHA256:abc" if name in self.keys else "Not yet trusted.")

    # The local network

    def save_connection(self):
        if self.text["Name"] != NAME:
            return super().save_connection()
        self.connections[NAME] = ("lan", True)
        self.show("connections")
        return None

    def connect(self, name):
        if name != NAME:
            return super().connect(name)
        return self.show("lan")

    def draw_lan(self):
        answer = "permission" if self.bad("Android asks for a permission") else self.lan_answer
        if self.bad("the server in the local network does not answer"):
            answer = "none"
        if answer == "permission":
            self.node("Allow FileXplorer to find devices on the local network?")
            self.node("Allow")
        elif answer == "key":
            self.node(f"New server: {NAME}")
            self.node("SHA256:other")
            self.node("Trust and connect")
            self.node("Don't connect", lambda: self.show("connections"))
        else:
            said = f"Cannot reach {self.lan.address} on port {self.lan.port}. The server may be off or blocked."
            self.node(f"{NAME}: " + (said if answer == "none" else "The server did not accept the user name or password."))
            self.node("Dismiss", lambda: self.show("connections"))

    def draw_forget(self, name):
        super().draw_forget(name)
        if name == NAME and self.bad("the connection to the local network stays"):
            self.nodes[-1]["act"] = lambda: self.show("connections")

    # agent-device and adb

    def command(self, *args, stdin=None):
        if args[0] == "open" and self.page == "Android":
            self.page = "Explore"
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if command.startswith("ip -4"):
            net = "198.51.100" if self.bad("the phone is on another network") else "192.0.2"
            return 0, f"30: wlan0    inet {net}.20/24 brd {net}.255 scope global wlan0\n"
        if command.startswith("am start -a android.settings.APPLICATION_DETAILS_SETTINGS "):
            self.page, self.level, self.page_of = "Android", 0, command.rpartition(" -d package:")[2]
            return 0, ""
        if command == "uname -r":
            return 0, "6.1\n"
        code, text = super().shell(command, stdin)
        return code, text + "    versionCode=1 minSdk=26 targetSdk=36\n" if command.startswith("dumpsys package") else text


def looks_kept(names):
    """Files that a section without pictures and screens must not leave."""
    return [name for name in names if re.search(r"(^|/)at-|\.png$", name)]
