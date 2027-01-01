# SPDX-License-Identifier: AGPL-3.0-or-later
"""FileXplorer's own screens, as steps that the sections share."""
import re

import old_screens
from screen import ScreenError

STATUS = (r"(Queued|Running|Paused|Waiting for your choice|Completed with problems|Completed|Failed|Cancelled|Cancelling…)"
          r"( · .*)?")
FINISHED = ("Completed", "Failed", "Cancelled")
LISTED = r"\d+ shown · (.* · )?listed .*"
OWN = re.compile(r"/FileXplorerFixtures/test-work/auto/|/phone-test/auto/")    # the runner's folders
OWN_ARCHIVES = ("locked.zip", "big.zip")                             # the ones whose jobs need a password
ALL_CONFLICTS = "Do this for all conflicts in this job"
JOB_ASKS = "An unfinished job needs this password to continue."
UNAVAILABLE = "Remote location unavailable"       # a tab whose connection was deleted, or leads elsewhere now
REMOVED = "The saved connection was removed."
NOT_LISTED = "Could not list this folder"
WAITS_FOR_SERVER = "Connection lost. Trying to put the old"
WAITS = 20                # seconds after which a paused job surely waits for somebody
UNREACHABLE = "The server can't be reached. Choose Resume when it can be reached again."
DRAWER = r"(Places|Bookmarks)(, .*)?|\+ New tab|\d+\. .+"       # one of these is always there while the tabs list is open
PASTE = r"Paste(, \d+ waiting)?"        # the button while it can be used
WAITING = r"(Copied|Cut) (.+) from (.+)"             # the line above the bar, until the first Paste
CHECKED = ("Some items are different since Copy", "Some items are different since Cut", "The items no longer exist", "The items can't be read now")
LICENCES = "OPEN-SOURCE LICENCES"          # the app shows the headings in its pages in capitals
NOT_PASTED = "Nothing was pasted"
# The groups of the page Settings, with the words below the heading of a closed one
# How the line under the heading of a closed group begins. An open group doesn't have it. The rest of the line names what is in the group, and grows with it.
GROUPS = {"View": r"Sizes, .*", "Editor": r"Edit limit, .*", "Copy and move": r"Modification times, .*", "Cache": r"Copies for other apps, .*",
          "Remote": r"Servers: .*", "About": r"Version and .*",
          "Storage access": r"All-files access (not )?granted · .*"}


class Refusal(ScreenError):
    """The app says that nothing can be pasted here."""


def quoted(names):
    return f'"{names[0].rstrip("/")}"' if len(names) == 1 else f"{len(names)} items"


class JobWaits(ScreenError):
    """A job stands at Paused, and nobody paused it. [words] is what the app says below the status line."""
    def __init__(self, line, words):
        super().__init__(f"nobody paused the job, but it waits: {line}; {words or 'without a word'}")
        self.words = " ".join((words or "").split())


class App:
    def __init__(self, device, secrets):
        self.device, self.secrets = device, secrets
        self.asked = []           # every question of the current job: (path, answer, for all)
        self.destination = None   # the folder the current job writes to
        self.started = set()      # the titles of all jobs of this run
        self.deleting = []        # what the current job deletes
        self.fingerprints = set() # what the current server may show
        self.trusted = set()      # the connections whose server key is known to be accepted
        self.tidied = []          # what the runner did to go on after an earlier failure: for the results
        self.number = None        # of the active tab, if the runner chose it by its number or address
        self.old = False          # the installed version is 0.2.x, whose screens are in old_screens.py

    def tidy(self, what):
        if what not in self.tidied:
            self.tidied.append(what)

    def may_go(self, address):
        """Whether the answers of the current job allow that the file at [address] is gone or replaced."""
        if any(address == each or address.startswith(each + "/") for each in self.deleting):
            return True
        return any(choice == "Replace" and (address == path or (for_all and address.startswith(self.destination + "/")))
                   for path, choice, for_all in self.asked)

    # Start, tabs and places

    def start(self, relaunch=False, asks=None):
        """Open the app. With [asks], a pattern, it must come up with this question, which stays open."""
        d = self.device
        d.last = None
        if relaunch:
            self.leave_picker()
        d.run("open", d.package, *(["--relaunch"] if relaunch else []))
        if asks:
            d.until(lambda screen: screen.matching(asks), "the question of the app", 30)
            return
        if relaunch:
            self.clear_questions()

        def there(screen):
            if screen.matching(r"New server: (.*)"):
                raise ScreenError("the app asks about a server's key at its start")
            return self.tab_count(screen) is not None
        d.until(there, "the app", 30)

    def leave_picker(self):
        """Android's file picker, which an earlier failure left open, stays on top of the app also after a relaunch."""
        phone = self.device.phone
        for _ in range(12):
            if "documentsui" not in phone.shell("dumpsys activity activities | grep topResumedActivity", check=False):
                return
            phone.key(4)
            self.device.pause(1)
            self.tidy("closed Android's file picker with Back")
        raise ScreenError("Android's file picker does not close")

    def clear_questions(self):
        """What an earlier failure left asks again after a relaunch, over the whole app: a tab on a server that
        nobody trusted yet, a sign-in, or the runner's own job. Everything that is cleared away goes into the results."""
        d = self.device
        questions = (r"New server: (.*)", r'"(.+)" already exists', r"(?:Password|Key passphrase) for (.+)",
                     r"Allow (.+) to send you notifications\?")     # Android's own, still open after a failure
        end = d.clock() + 30

        def settled(screen):
            for pattern in questions:
                if found := screen.matching(pattern):
                    return pattern, found[0]
            # A server that does not answer can keep its tab listing for longer. That is no reason to wait.
            return self.tab_count(screen) is not None and (not screen.has("Listing…") or d.clock() > end) and (None, None)
        count = 0
        while (found := d.until(settled, "the app", 40))[0]:
            if (count := count + 1) > 10:
                raise ScreenError(f"the app asks again and again: {found[1][0]}")
            (pattern, match), screen = found, d.last
            question, name = match[0], match[1]
            shown = name if name.startswith("auto-") else "another one"
            if pattern == questions[3]:
                answer, what = "Allow", "answered Android's question about notifications"
            elif pattern == questions[0]:
                if name in self.trusted:
                    raise ScreenError("the app asked about the server's key again")
                answer, what = "Don't connect", f"asked about the key of the server of {shown}: not connected"
            elif pattern == questions[1]:
                if not any(node.label.endswith(f"/{name}") and OWN.search(node.label) for node in screen.nodes):
                    raise ScreenError("a job that is not the runner's waits for a choice")
                answer, what = "Cancel job", f"cancelled a job that waited for a choice about {name}"
            elif screen.has(JOB_ASKS):
                if name not in OWN_ARCHIVES:
                    raise ScreenError("a job that is not the runner's waits for a password")
                answer, what = "Cancel job", f"cancelled a job that waited for the password of {name}"
            else:
                answer, what = "Cancel", f"asked for the password of {shown}: cancelled"
            d.answer(question, answer, leaves=pattern == questions[3])
            if pattern == questions[3]:
                d.run("open", d.package)      # the question was all that was left of the app
            self.tidy(what)

    def restart(self):
        """Start again from the file list, whatever was open."""
        self.start(relaunch=True)
        self.page("Explore")

    def at_ease(self):
        """Bring the app to its file list without a restart: nothing is open, selected or waiting. False if that does not work."""
        d = self.device
        try:
            for _ in range(4):
                screen = d.look()
                if screen.matching(r'"(.+)" already exists') or screen.containing("Password for "):
                    return False
                if self.tab_count(screen) is not None and not screen.matching(DRAWER) and not screen.has("Cancel"):
                    self.page("Explore")
                    d.until(lambda screen: screen.has("Refresh") or screen.has(UNAVAILABLE), "the file list")
                    self.clear_selection()
                    self.drop_waiting()
                    return True
                d.back()
                d.pause(1)
        except ScreenError:
            pass
        return False

    def allow_notifications(self):
        """Android asks once, when the first terminal or job starts."""
        if self.device.look().has("Allow") and self.device.last.containing("notifications"):
            self.device.tap("Allow", leaves=True)
            self.device.gone("Allow")

    def terminal(self):
        """Show the page Terminal, with a shell that had time to start."""
        self.page("Terminal")
        self.device.pause(5)
        self.allow_notifications()

    @staticmethod
    def tab_count(screen):
        found = screen.matching(r"Tabs \((\d+)\)")
        return int(found[-1][1]) if found else None

    def shell_kind(self, screen):
        """Android or Linux if the page of a local terminal is on the screen: the picture at the end of its folder line says it."""
        found = screen.matching(r"(Android|Linux) shell")
        return found[0][1] if found else None

    def choose_shell(self, kind):
        """The menu of the Terminal button. A new tab begins with the kind that was chosen last."""
        self.page("Terminal")
        self.device.until(self.shell_kind, "the picture that says which shell runs")
        self.page("Terminal", again=True)
        self.device.tap(kind, which=0)
        self.device.until(lambda screen: self.shell_kind(screen) == kind, f"the picture for {kind}")
        self.device.pause(8)

    def page(self, name, again=False):
        """Tap a button of the bottom bar. In a local terminal a tap on Terminal opens a menu, so only [again] taps there."""
        if name == "Terminal" and not again and self.shell_kind(self.device.look()):
            return
        name = "View" if self.old and name == "Settings" else name
        pattern = {"Tabs": r"Tabs \(\d+\)", "Jobs": r"Jobs( \d+)?"}.get(name, re.escape(name))

        def button(screen):
            # The number of jobs can go between two looks, so each look reads the words again.
            found = screen.matching(pattern)
            return screen.find(found[-1][0], which=-1) if found else None
        # Android's question about notifications can come up as Jobs opens. It is not the app, and agent-device calls that a failed tap.
        self.device.press_at(*self.device.steady(button, f"{name} in the bottom bar").middle, leaves=name == "Jobs")

    def drawer(self):
        """Open the tabs list. It scrolls to the active tab by itself."""
        self.page("Tabs")
        self.device.until(lambda screen: screen.matching(DRAWER), "the tabs list")

    def closed_drawer(self):
        self.device.until(lambda screen: not screen.has("Places") and not screen.has("+ New tab"), "the tabs list to close")

    def new_tab(self):
        """One more tab, at the folder of the active one."""
        self.drawer()
        self.device.seek_tap("+ New tab")
        self.number = None
        self.closed_drawer()

    def two_tabs(self):
        for _ in range(3):
            if self.tab_count(self.device.look()) >= 2:
                return
            self.new_tab()
        raise ScreenError("no second tab")

    def tab(self, number):
        """Go to a tab by its number. A tab that is exactly at a place or a bookmark is listed below that."""
        self.to_tab(rf"{number}\. .+", f"tab {number}")

    def to_tab(self, pattern, what):
        d = self.device
        self.drawer()
        if not d.last.matching(pattern):
            try:
                d.seek(re.compile(pattern))
            except ScreenError:
                raise ScreenError(f"{what} is not in the tabs list") from None
        label = d.until(lambda screen: screen.matching(pattern), what)[0][0]
        d.tap(label, which=0)
        self.number = int(label.partition(".")[0])
        self.closed_drawer()

    def tab_at(self, address):
        """Go to the open tab that shows the folder [address]."""
        self.to_tab(rf"\d+\. .+, {re.escape(address)}(, .*)?", f"the tab of {address}")
        self.at(address)

    def place(self, name):
        """Tap a place or a bookmark in the tabs list. That opens a tab there, or goes to the one that is there already."""
        d, pattern = self.device, rf"{re.escape(name)}, .+"
        self.drawer()
        d.seek(re.compile(pattern))
        d.tap(d.last.matching(pattern)[0][0], which=0)
        self.number = None
        self.closed_drawer()

    def settings(self, group):
        """The page Settings, with [group] open. The app remembers which groups are open until it ends."""
        d = self.device
        if self.old:
            return old_screens.settings(self, group)
        self.page("Settings")
        d.wait("Settings")
        d.seek(group)
        if d.last.matching(GROUPS[group]):
            d.tap(group, which=0)
            d.until(lambda screen: not screen.matching(GROUPS[group]), f"the group {group} to open")
        return None

    def to_files(self):
        """Back to the file list, from Settings or from a page that Settings opened."""
        d = self.device
        if self.tab_count(d.look()) is None:
            d.back()
            d.until(lambda screen: self.tab_count(screen) is not None, "the bottom bar")
        self.page("Explore")
        self.file_list()

    def at(self, address, seconds=30):
        """Wait until the active tab shows the folder [address]."""
        name = address.rpartition("/")[2]
        try:
            self.device.until(lambda screen: self.shows(screen, address), f"the folder {name}", seconds)
        except ScreenError as problem:
            if self.device.last and self.device.last.has(NOT_LISTED):
                raise ScreenError(f"the app could not list the folder {name}") from problem
            raise

    def file_list(self, seconds=15):
        """Wait for the page of the active tab, also when the tab's connection was deleted or changed."""
        self.device.until(lambda screen: screen.has("Refresh") or screen.has(UNAVAILABLE), "the file list", seconds)

    @staticmethod
    def shows(screen, address):
        # Not while it says "Listing…" or "Could not list this folder".
        return bool(screen.matching(LISTED)) and App.names(screen, address)

    @staticmethod
    def names(screen, address):
        """Whether the active tab is on the folder [address], listed or not."""
        parent, _, name = address.rpartition("/")
        return screen.has(f"Location {address}") or (screen.has(f"Parent folder {parent}") and screen.has(name))

    def go_phone(self, path, listed=True):
        """Show a folder on the phone. With [listed] False, one that cannot be listed."""
        d = self.device
        d.until(lambda screen: screen.has("More") or screen.has(UNAVAILABLE), "the file list")
        while d.last.has(UNAVAILABLE):        # the tab's connection is gone. "More" is there, and does nothing
            if not d.last.has("Back"):
                self.leave_gone()
                return self.go_phone(path, listed)
            d.tap("Back")
            d.pause(1)
            d.until(lambda screen: screen.has("More") or screen.has(UNAVAILABLE), "the file list")
        d.tap("More", which=0)
        d.tap(d.until(lambda screen: screen.matching(r"Go to (local )?path…"), "the menu")[0][0])   # version 0.2.0 has no "local"
        d.fill("Absolute path", path)
        d.tap("Go")
        if listed:
            return self.at(path)
        d.until(lambda screen: self.names(screen, path) and screen.has(NOT_LISTED), f"{path} and that it cannot be listed", 30)

    def on_phone(self, path):
        """Show a folder on the phone in the first tab."""
        self.tab(1)
        self.go_phone(path)

    def leave_gone(self):
        """A tab whose connection is gone, and that was nowhere before, cannot go anywhere else.
        So close it, and give its number to a tab that can."""
        number = self.number
        if self.old:
            old_screens.settings(self, "Storage access")
            self.device.tap("Shared storage")
            return self.at("/storage/emulated/0")
        self.place("Shared storage")
        self.at("/storage/emulated/0")
        if number:
            self.close_tab(number)
            for _ in range(number):
                if self.tab_count(self.device.look()) >= number:
                    break
                self.new_tab()
            self.tab(number)
        return None

    def close_tab(self, number):
        d, button = self.device, rf"Close tab {number}, .*"
        self.drawer()
        d.seek(re.compile(button))
        d.tap(d.last.matching(button)[0][0])
        d.pause(1)
        if d.look().has("Close tab and end its shell?"):
            d.tap("Close tab", which=-1)
            d.gone("Close tab and end its shell?")
        if d.look().matching(DRAWER):
            d.back()
        self.closed_drawer()

    def climb(self, address):
        """Go up to [address], a folder above the present one, by its name in the address line."""
        self.device.tap(address.rpartition("/")[2], which=0)
        self.at(address)

    def enter(self, address, name):
        row = f"{name}, folder" if self.device.look().has("Switch to list view") else f"{name}/"       # the grid of a tab stays from folder to folder
        self.device.seek_tap(row)
        self.at(f"{address}/{name}")

    def refresh(self):
        self.device.tap("Refresh")
        self.device.pause(1)

    def new_folder(self, name):
        d = self.device
        d.tap("New file or folder")
        d.set_check("Folder", True)
        d.fill("Name", name)
        d.tap("Create")
        d.gone("Create")
        d.wait(f"{name}/")

    # Connections

    def connections(self):
        if self.on_connections(self.device.look()):
            return
        self.settings("Remote")
        self.device.seek_tap("Connections (SFTP, SMB, WebDAV)…")
        self.device.wait("Add")

    @staticmethod
    def on_connections(screen):
        return screen.has("Connections") and screen.has("Add")

    def add_connection(self, name, server, ports, picture=None, load=None, host="127.0.0.1", start=True):
        """[load] picks a file in Android's file picker: load(file name). Without [start] the form names no start folder."""
        d = self.device
        d.tap("Add")
        d.wait("New connection")
        d.set_check(server.kind, True)
        d.fill("Name", name)
        d.fill("Server address", host)
        d.fill("Port", str(server.port))
        d.fill("User name", "fixture")
        if server.kind.startswith("SMB"):
            d.fill("Share name", "files")
            d.fill("Domain or workgroup (optional)", "FIXTURE")
        if start:
            d.fill("Start folder (optional)", server.folder)
        if server.kind.startswith("WebDAV"):
            d.seek("Load certificate from a file")
            load("Load certificate from a file", "ca.crt")
        if server.sign_in != "password":
            d.seek("Private key")
            d.set_check("Private key", True)
        if picture:
            picture()             # before any secret is on the screen
        if server.sign_in == "password":
            d.fill("Password", self.secrets["password"], secret=True)
        else:
            d.seek("Load key from a file")
            load("Load key from a file", "client_key_encrypted" if server.sign_in == "locked key" else "client_key")
            if server.sign_in == "locked key":
                d.fill("Key passphrase (if any)", self.secrets["passphrase"], secret=True)
        d.set_check("Remember password and key on this device (encrypted)", True)
        d.tap("Save")
        d.gone("New connection")
        d.wait(name)

    def edit_connection(self, name, act):
        """Change a saved connection. [act] fills the form in."""
        d = self.device
        self.connections()
        d.seek_tap(f"Edit {name}")
        d.wait("Server address")
        act()
        d.tap("Save")
        d.gone("Server address")
        d.wait(name)

    def delete_connection(self, name):
        d = self.device
        d.seek_tap(f"Delete {name}")
        d.answer(f'Delete "{name}"?', "Delete", which=-1)
        d.gone(f"Edit {name}")
        self.trusted.discard(name)

    def remove_connection(self, name):
        self.connections()
        self.delete_connection(name)
        self.to_files()

    def open_connection(self, name, server, expect_question=None):
        """Open a saved connection in the active tab. Gives True if it asked about the server's key."""
        d = self.device
        self.connections()
        d.seek(f"Edit {name}")
        d.tap(name)
        trusted = self.answer_host_key(server, seconds=30)
        if expect_question is not None and trusted != expect_question:
            raise ScreenError(f"the question about the server's key {'came again' if trusted else 'did not come'}")
        self.at(server.address)
        self.trusted.add(name)
        return trusted

    def answer_host_key(self, server, seconds):
        """Trust the server only if the question shows a fingerprint from known_hosts."""
        d = self.device

        def seen(screen):
            if screen.has("Trust and connect"):
                return "question"
            for bad in ("Sign in", "Dismiss"):
                if screen.has(bad):
                    raise ScreenError(f"the connection did not open: {bad} is on the screen")
            return "open" if self.shows(screen, server.address) and not self.on_connections(screen) else None
        if d.until(seen, "the server's folder", seconds) == "open":
            return False
        if not any(d.last.containing(each) for each in self.fingerprints):
            raise ScreenError("the fingerprint on the screen is not the server's")
        d.pause(1)                # the question ignores taps at first
        d.tap("Trust and connect")
        d.gone("Trust and connect")
        return True

    # Selecting and jobs

    def chosen(self, screen):
        """How many items the bar below the files says are selected."""
        found = screen.matching(r"(\d+) selected" if self.old else r"Selection (\d+)")
        return int(found[-1][1]) if found else 0

    def until_chosen(self, count, seconds=15):
        self.device.until(lambda screen: self.chosen(screen) == count, f"{count} selected items", seconds)

    def select(self, names):
        d = self.device
        for count, name in enumerate(names, 1):
            d.seek(name)
            node = d.steady(lambda screen: screen.find(name, which=-1), repr(name))
            # The check box has no label of its own. It is at the left edge, beside the name.
            d.press_at(d.pixels(16), node.middle[1])
            self.until_chosen(count, 5)

    def select_all(self, count):
        d = self.device
        d.tap("More", which=0)
        d.tap("Select all")
        self.until_chosen(count)

    def clear_selection(self):
        """Back ends a selection. Without one it would leave the folder."""
        if self.chosen(self.device.look()):
            self.device.back()
            self.until_chosen(0)

    def clear_jobs(self):
        d = self.device
        self.page("Jobs")
        d.wait("Clear finished")
        if d.last.find("Clear finished").enabled:
            d.tap("Clear finished")
            d.pause(1)
            if d.look().has("Clear finished jobs?"):
                d.answer("Clear finished jobs?", "Clear")
        self.page("Explore")

    def cancel_left(self):
        """Cancel the runner's own jobs that an earlier failure left unfinished. They would go on, or offer a
        second "Resume". Another job is never touched."""
        d = self.device

        def left(screen):
            found = []
            for node in screen.nodes:
                if node.label in self.started or " → " in node.label and OWN.search(node.label + "/"):
                    after = [each for each in screen.nodes if each.box[1] > node.box[1] and re.fullmatch(STATUS, each.label)]
                    if after and not (status := min(after, key=lambda each: each.box[1])).label.startswith(FINISHED):
                        found.append(status)
            return found
        self.page("Jobs")
        # On a fresh installation Android asks about notifications when this page opens for the first time.
        d.until(lambda screen: screen.has("Clear finished") or screen.containing("notifications?"), "the page Jobs")
        d.pause(2)
        self.allow_notifications()
        d.wait("Clear finished")
        while jobs := left(d.look()):
            self.tidy(f"cancelled a job that was not finished: {jobs[0].label}")
            d.press_at(*d.last.find("Cancel", which=0, below=jobs[0].box[1]).middle)
            began = d.clock()
            d.until(lambda screen: screen.has("Clear finished") and len(left(screen)) < len(jobs), "the old job to be cancelled", 180)
            if d.clock() - began > 30:
                self.tidy(f"the job took {d.clock() - began:.0f} s to be cancelled")
        self.page("Explore")

    # Copy, Cut and Paste

    def note(self, names, move=False):
        """Tap Copy or Cut for the selected items [names]. Nothing is copied before Paste."""
        d = self.device
        d.tap("Cut" if move else "Copy", which=-1)
        what = names[0].rstrip("/") if len(names) == 1 else f"{len(names)} items"
        line = d.until(lambda screen: screen.matching(WAITING) or screen.has("Nothing was " + ("cut" if move else "copied")), "the line about the waiting items", 60)
        if line is True or (line[-1][1], line[-1][2]) != ("Cut" if move else "Copied", what):
            raise ScreenError(f"{what} should wait to be pasted, but the app says: {line[-1][0] if line is not True else 'nothing'}")

    @staticmethod
    def paste_button(screen):
        found = screen.matching(PASTE)
        node = found and screen.find(found[-1][0], which=-1)
        return node if node and node.enabled else None

    def refused(self):
        """Why Paste cannot be used in this folder. The line above the bar says it, and so does the list of the waiting items."""
        d = self.device
        line = d.last.matching(WAITING)
        if not line:
            return "no reason"
        near = d.last.find(line[-1][0], which=-1).middle[1]
        below = [node.label for node in d.last.nodes if node.kind == "text" and 0 < node.middle[1] - near < d.pixels(40) and node.label != line[-1][0]]
        return below[0] if below else "no reason"

    def paste(self, tap=None, checked=None, seconds=180):
        """Tap Paste in the folder on the screen, with [tap] instead of an ordinary tap. The app looks at the items first, and
        asks when some are not as they were. [checked] gets the screen with this question, and answers it.
        Without it the question is an error, and with it no question is one."""
        d = self.device
        try:
            button = d.steady(self.paste_button, "Paste, ready to be used", 30)
        except ScreenError as problem:
            if d.look().containing("unavailable") and d.last.matching(r"Paste.*, unavailable"):
                raise Refusal(self.refused()) from problem
            raise
        if tap:
            tap(button)
        else:
            d.press_at(*button.middle)
        asked = False

        def over(screen):
            nonlocal asked
            if screen.has(NOT_PASTED):
                raise Refusal(self.say_no(screen))
            if found := [each for each in CHECKED if screen.has(each)]:
                if not checked:
                    raise ScreenError(f"Paste asks although nothing changed: {found[0]}")
                asked = True
                d.pause(1)                # the question ignores taps at first
                checked(screen)
                d.gone(found[0])
                return None
            return not screen.matching(WAITING)
        d.until(over, "the job to start", seconds)
        self.allow_notifications()
        if checked and not asked:
            raise ScreenError("Paste did not ask, although items are not as they were")

    def say_no(self, screen):
        """Close the message that nothing was pasted. Gives its words."""
        top = screen.find(NOT_PASTED, which=0).box[1]
        reason = " / ".join(node.label for node in screen.nodes if node.kind == "text" and node.box[1] > top and node.label not in ("Close", "OK"))
        self.device.answer(NOT_PASTED, "Close" if screen.has("Close") else "OK")
        return reason

    def drop_waiting(self):
        """Tap the button that forgets the waiting items, if some wait."""
        d = self.device
        for label in ("Cancel copy", "Cancel cut"):
            if d.look().has(label):
                d.tap(label)
                d.gone(label)

    def transfer(self, names, destination, move=False, picture=None, final=None, go=None, checked=None):
        """Copy or move the selected items: Copy or Cut, go to the folder [destination], Paste. Gives the job's title.
        [go] goes there; without it a tab must show the folder already. That tab stays on the screen.
        [final] makes the tap on Paste, and gets the button."""
        title = self.title(names, destination, move)
        self.asked, self.destination, self.deleting = [], destination, []
        if self.old:
            old_screens.transfer(self, names, destination, move)
            return self.start_of(title)
        self.note(names, move)
        (go or (lambda: self.tab_at(destination)))()
        if picture:
            picture()
        self.paste(final, checked)
        return self.start_of(title)

    @staticmethod
    def title(names, destination, move=False):
        return f"{'Move' if move else 'Copy'} {quoted(names)} → {destination}"

    def start_of(self, title):
        """Remember that the runner started the job [title]."""
        self.started.add(title)
        return title

    def delete(self, names, folder, answer=True, picture=None, final=None):
        """Delete the selected items of the folder [folder], or with [answer] False, cancel at the question."""
        d = self.device
        self.asked, self.deleting = [], [f"{folder}/{name}" for name in names] if answer else []
        d.tap("Delete", which=-1)
        title = f"Permanently delete {quoted(names)}?"
        d.wait(title)
        d.until(lambda screen: screen.matching(r"Checked \d+ item\(s\)"), "the count of items", 180)     # over a server, hundreds of items take longer than a minute
        if picture:
            picture()
        d.pause(1)
        (final or d.tap)("Delete permanently" if answer else "Cancel")
        d.gone(title)
        return self.start_of(f"Delete {quoted(names)}") if answer else None

    @staticmethod
    def job(screen, title):
        """The status line of the newest job with [title]."""
        for node in screen.all(title):
            after = [each for each in screen.nodes if each.box[1] > node.box[1] and re.fullmatch(STATUS, each.label)]
            if after:
                return min(after, key=lambda each: each.box[1]).label
        return None

    @staticmethod
    def current(screen, title):
        """What the newest job with [title] is working on: the words below its status line, or None."""
        line = App.job(screen, title)
        if not line:
            return None
        status = min((each for each in screen.all(line)), key=lambda each: each.box[1])
        below = [each for each in screen.nodes if each.box[1] > status.box[1] and each.label]
        found = min(below, key=lambda each: each.box[1], default=None)
        return found.label if found and found.kind == "text" and found.label not in ("Pause", "Resume", "Cancel") else None

    def answer_conflict(self, screen, answer, picture=None):
        """Answer the question on [screen]. [answer] gets the full path, and gives the choice and whether it is for all."""
        d = self.device
        found = screen.matching(r'"(.+)" already exists')
        if not found:
            return False
        question, name = found[0][0], found[0][1]
        paths = [node.label for node in screen.nodes if node.label.endswith(f"/{name}") and not node.label.startswith("Parent folder")]
        merge = screen.has("Merge")
        d.pause(1)                # the question ignores taps at first
        if len(set(paths)) != 1:
            raise ScreenError("the question does not say which file it is about")
        if picture:
            picture(merge)
        choice, for_all = ("Merge", False) if merge else answer(paths[0])
        if for_all:
            d.set_check(ALL_CONFLICTS, True)
        d.tap(choice)
        self.asked.append((paths[0], choice, for_all))
        # The next question may already be there. It is another one when its path differs.
        d.until(lambda now: not now.has(question) or not now.has(paths[0]), "the question to go away", 10)
        return True

    def to_jobs(self, screen):
        """One tap on the way to the Jobs page. No waiting: a question can come up at any moment and hide the bar."""
        if not screen.has("Clear finished") and (found := screen.matching(r"Jobs( \d+)?")):
            self.device.press_at(*screen.find(found[-1][0], which=-1).middle, leaves=True)      # see page()

    def finish(self, title, answer=None, seconds=300, picture=None, later=False):
        """Follow a job on the Jobs page until it ends. Gives its status line. A job that waits never ends.
        With [later], the question of another job waits, and stays unanswered."""
        d, offered, paused = self.device, None, None

        def ended(screen):
            nonlocal offered, paused
            if later and screen.matching(r'"(.+)" already exists'):
                d.pause(1)
                d.tap("Decide later")
                return None
            if screen.matching(r'"(.+)" already exists'):
                if answer is None:
                    raise ScreenError("the job asks about a file that should not exist yet")
                self.answer_conflict(screen, answer, picture)
                return None
            if not screen.has("Clear finished"):
                self.to_jobs(screen)
                return None
            if screen.has("Answer…") and not later:
                # The question mostly opens by itself a moment later, over this button.
                offered = offered or d.clock()
                if d.clock() - offered > 3:
                    self.tidy(f"the question of a job did not open by itself: {title}")
                    d.press_at(*screen.find("Answer…", which=0).middle)
                    offered = None
                return None
            offered = None
            line = self.job(screen, title)
            if not line or not line.startswith("Paused"):
                paused = None     # it can say Paused for a moment after a tap on Resume
            elif d.clock() - (paused := paused or d.clock()) > WAITS:
                raise JobWaits(line, self.current(screen, title))
            return line if line and line.startswith(FINISHED) else None
        return d.until(ended, f"the job {title!r} to end", seconds)

    def without_server(self, title, until_paused=False, seconds=240):
        """Follow a job whose server is gone, until it ends or pauses, or until it says that it waits for the server.
        Gives its status line and the words below."""
        def seen(screen):
            if not screen.has("Clear finished"):
                self.to_jobs(screen)
                return None
            line, words = self.job(screen, title), self.current(screen, title) or ""
            if not line:
                return None
            return (line, words) if line.startswith((*FINISHED, "Paused")) or (WAITS_FOR_SERVER in words and not until_paused) else None
        return self.device.until(seen, f"the job {title!r} to {'pause' if until_paused else 'wait for the server'}", seconds)

    def until_status(self, title, status, seconds=60):
        return self.device.until(lambda screen: (line := self.job(screen, title)) and line.startswith(status) and line,
                                 f"{status} for {title!r}", seconds, look=0.1)

    def resume(self, title):
        """Tap Resume of this job. Another one can be paused too."""
        screen = self.device.look()
        top = min(node.box[1] for node in screen.all(title))
        self.device.press_at(*screen.find("Resume", which=0, below=top).middle)

    def results(self):
        """The text of every result of the newest job, which is the first on the page."""
        d, closed = self.device, r"Tap for (\d+) item results?"
        found = d.until(lambda screen: screen.matching(closed), "the job's results")
        d.tap(found[0][0], which=0)
        d.until(lambda screen: len(screen.matching(closed)) < len(found), "the results to open")
        return [match[0] for match in d.last.matching(r"(Done|Skipped|Failed)  .*")]
