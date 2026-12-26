# SPDX-License-Identifier: AGPL-3.0-or-later
"""FileXplorer's own screens, as steps that the sections share."""
import re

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
WAITS = 20                # seconds after which a paused job surely waits for somebody


class Refusal(ScreenError):
    """The copy or move question says that the destination cannot be used."""


def quoted(names):
    return f'"{names[0].rstrip("/")}"' if len(names) == 1 else f"{len(names)} items"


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
            d.pause(1)            # the question ignores taps at first
            d.tap(answer, leaves=pattern == questions[3])
            d.gone(question)
            if pattern == questions[3]:
                d.run("open", d.package)      # the question was all that was left of the app
            self.tidy(what)

    def restart(self):
        """Start again from the file list, whatever was open."""
        self.start(relaunch=True)
        self.page("Explore")

    def allow_notifications(self):
        """Android asks once, when the first terminal or job starts."""
        if self.device.look().has("Allow") and self.device.last.containing("notifications"):
            self.device.tap("Allow", leaves=True)
            self.device.gone("Allow")

    @staticmethod
    def tab_count(screen):
        found = screen.matching(r"Tabs \((\d+)\)")
        return int(found[-1][1]) if found else None

    def page(self, name):
        """Tap a button of the bottom bar."""
        pattern = {"Tabs": r"Tabs \(\d+\)", "Jobs": r"Jobs( \d+)?"}.get(name, re.escape(name))
        found = self.device.until(lambda screen: screen.matching(pattern), f"{name} in the bottom bar")
        self.device.tap(found[-1][0], which=-1)

    def drawer(self):
        self.page("Tabs")
        self.device.wait("+ New tab")

    def two_tabs(self):
        for _ in range(3):
            if self.tab_count(self.device.look()) >= 2:
                return
            self.drawer()
            self.device.tap("+ New tab")
            self.device.gone("+ New tab")
        raise ScreenError("no second tab")

    def tab(self, number):
        self.drawer()
        found = self.device.until(lambda screen: screen.matching(rf"{number}\. [^,]*"), f"tab {number}")
        self.device.tap(found[0][0], which=0)
        self.device.gone("+ New tab")

    def locations(self):
        self.drawer()
        self.device.tap("Locations & access…")
        self.device.wait("Connections (SFTP, SMB, WebDAV)…")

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
        if not d.last.has("More"):            # the tab's connection is gone, and the menu with it
            self.locations()
            d.tap("Shared storage")
            self.at("/storage/emulated/0")
        d.tap("More", which=0)
        d.tap(d.until(lambda screen: screen.matching(r"Go to (local )?path…"), "the menu")[0][0])   # version 0.2.0 has no "local"
        d.fill("Absolute path", path)
        d.tap("Go")
        if listed:
            return self.at(path)
        d.until(lambda screen: self.names(screen, path) and screen.has(NOT_LISTED), f"{path} and that it cannot be listed", 30)

    def climb(self, address):
        """Go up to [address], a folder above the present one, by its name in the address line."""
        self.device.tap(address.rpartition("/")[2], which=0)
        self.at(address)

    def enter(self, address, name):
        self.device.seek(f"{name}/")
        self.device.tap(f"{name}/")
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
        self.locations()
        self.device.tap("Connections (SFTP, SMB, WebDAV)…")
        self.device.wait("Add")

    @staticmethod
    def on_connections(screen):
        return screen.has("Connections") and screen.has("Add")

    def add_connection(self, name, server, ports, picture=None, load=None, host="127.0.0.1"):
        """[load] picks a file in Android's file picker: load(file name)."""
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
        d.seek(f"Edit {name}")
        d.tap(f"Edit {name}")
        d.wait("Server address")
        act()
        d.tap("Save")
        d.gone("Server address")
        d.wait(name)

    def delete_connection(self, name):
        d = self.device
        d.seek(f"Delete {name}")
        d.tap(f"Delete {name}")
        d.wait(f'Delete "{name}"?')
        d.pause(1)
        d.tap("Delete", which=-1)
        d.gone(f'Delete "{name}"?')
        d.gone(f"Edit {name}")
        self.trusted.discard(name)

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

    def select(self, names):
        d = self.device
        for count, name in enumerate(names, 1):
            d.seek(name)
            node = d.steady(lambda screen: screen.find(name, which=-1), repr(name))
            # The check box has no label of its own. It is at the left edge, beside the name.
            d.press_at(d.pixels(16), node.middle[1])
            d.wait(f"{count} selected", 5)

    def select_all(self, count):
        d = self.device
        d.tap("More", which=0)
        d.tap("Select all")
        d.wait(f"{count} selected")

    def clear_jobs(self):
        d = self.device
        self.page("Jobs")
        d.wait("Clear finished")
        if d.last.find("Clear finished").enabled:
            d.tap("Clear finished")
            d.pause(1)
            if d.look().has("Clear finished jobs?"):
                d.pause(1)
                d.tap("Clear")
                d.gone("Clear finished jobs?")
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

    def transfer(self, names, destination, move=False, picture=None, final=None):
        """Start a copy or move of the selected items. Gives the job's title. [final] makes the last tap instead of `tap`."""
        d, verb = self.device, "Move" if move else "Copy"
        title = f"{verb} {quoted(names)}"
        self.asked, self.destination, self.deleting = [], destination, []
        d.tap(verb, which=-1)
        top = d.wait(title)[0].box[1]
        choice = lambda screen: screen.find(destination, which=0, below=top)
        node = d.steady(choice, "the destination")
        if not d.last.control(node).checked:
            d.press_at(*node.middle)
        # Not the first tab's folder, which the dialog offers by itself.
        d.until(lambda screen: (node := choice(screen)) and screen.control(node).checked
                and not screen.has("Checking destination…"), "the right destination", 30)
        if d.last.has("Retry"):
            reason = " / ".join(node.label for node in d.last.nodes if node.kind == "text" and node.box[1] > top)
            d.tap("Cancel", which=0, below=top)
            raise Refusal(reason)
        if picture:
            picture()
        (final or d.tap)(verb, which=0, below=top + 1)
        d.gone(title)
        self.allow_notifications()
        return self.start_of(f"{title} → {destination}")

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
            self.device.press_at(*screen.find(found[-1][0], which=-1).middle)

    def finish(self, title, answer=None, seconds=300, picture=None):
        """Follow a job on the Jobs page until it ends. Gives its status line. A job that waits never ends."""
        d, offered, paused = self.device, None, None

        def ended(screen):
            nonlocal offered, paused
            if screen.matching(r'"(.+)" already exists'):
                if answer is None:
                    raise ScreenError("the job asks about a file that should not exist yet")
                self.answer_conflict(screen, answer, picture)
                return None
            if not screen.has("Clear finished"):
                self.to_jobs(screen)
                return None
            if screen.has("Answer…"):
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
                raise ScreenError(f"nobody paused the job, but it waits: {line}")
            return line if line and line.startswith(FINISHED) else None
        return d.until(ended, f"the job {title!r} to end", seconds)

    def until_status(self, title, status, seconds=60):
        return self.device.until(lambda screen: (line := self.job(screen, title)) and line.startswith(status) and line,
                                 f"{status} for {title!r}", seconds, look=0.1)

    def results(self):
        """The text of every result of the newest job, which is the first on the page."""
        d, closed = self.device, r"Tap for (\d+) item results?"
        found = d.until(lambda screen: screen.matching(closed), "the job's results")
        d.tap(found[0][0], which=0)
        d.until(lambda screen: len(screen.matching(closed)) < len(found), "the results to open")
        return [match[0] for match in d.last.matching(r"(Done|Skipped|Failed)  .*")]
