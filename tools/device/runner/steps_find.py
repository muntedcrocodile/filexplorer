# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "find": Find and Replace in the editor, and the search for files."""
import re

from editor import open_text, save
from phone import SHOWN_WORK, WORK
from checks import Unclear, in_sh, quote
from steps_release import terminal_line
from steps_transfers import hashes, put
from world import StepFailed

SOON = 10                 # seconds until the editor must answer
NEEDS_CASE, TOO_LARGE = "Turn on Match case", "too large"
FILE = "editor/find.txt"
TEXT = """The cat sat. A Cat and a cat.
concat 1.5 and 1x5
id-10 and id-20, id-30.
한글 text with 가나, café
END of the text
"""


class FindBar:
    """The bar of the editor. Its fields have no label once they hold text, so they are found by what is beside them."""

    def __init__(self, run):
        self.d = run.device
        self.d.tap("Find", which=0)
        self.d.wait("Previous match")
        self.on = set()

    @staticmethod
    def beside(screen, label):
        anchor = screen.find(label, which=-1)
        if anchor is None:
            return []
        y = anchor.middle[1]
        return [node for node in screen.nodes if node.box[1] <= y <= node.box[1] + node.box[3] and node.box[0] < anchor.box[0]]

    def field(self, screen, label):
        return next((node for node in self.beside(screen, label) if node.editable), None)

    def type(self, label, text):
        """Fill the field beside the button [label]."""
        d = self.d
        node = d.steady(lambda screen: self.field(screen, label), f"the field beside {label!r}")
        d.last = None
        d.run("fill", f"@{node.ref}", text)
        d.until(lambda screen: (field := self.field(screen, label)) and any(text in each.words for each in screen.nodes
                                                                           if each is field or each.parent == field.index),
                f"{text!r} in the field", 5, look=0.1)

    def switch(self, label, on):
        """The buttons "Aa" (match case) and ".*" (regular expression) don't tell whether they are on."""
        if (label in self.on) != on:
            self.d.tap(label, which=-1)
            self.on ^= {label}

    def count(self, screen):
        found = [re.fullmatch(r"(?:\d+/)?(\d+)\+?", node.label) for node in self.beside(screen, "Previous match") if not node.editable]
        return next((int(match[1]) for match in found if match), None)

    def answer(self, text, wanted, *, case=False, regex=False):
        """Look for [text], and wait at most [SOON] seconds until [wanted], a function of the number of matches and the
        message, is true. Gives (number, message, seconds) in any case."""
        d = self.d
        self.switch("Aa", case)
        self.switch(".*", regex)
        self.type("Previous match", text)
        start = d.clock()
        while True:
            screen = d.look()
            message = next((node.label for node in screen.nodes if "pattern" in node.label.lower() and not node.editable), None)
            number, seconds = self.count(screen), d.clock() - start
            if wanted(number, message) or seconds > SOON:
                return number, message, seconds
            d.pause(0.5)


def right_number(text, case, regex):
    return len(re.findall(text if regex else re.escape(text), TEXT, 0 if case else re.I))


def editor(run):
    app, d = run.app, run.device
    folder, _, name = FILE.rpartition("/")
    with run.step("C5-find", "Find in the editor counts the right matches, and refuses two bad patterns soon and in words") as notes:
        put(run, folder, {name: TEXT.encode()})
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/{folder}")
        open_text(run, name)
        bar = FindBar(run)

        def count(text, case, regex):
            want = right_number(text, case, regex)
            number, message, _ = bar.answer(text, lambda number, message: number == want and not message, case=case, regex=regex)
            if number != want or message:
                raise StepFailed(f"{text!r} (match case {case}, regular expression {regex}): {number} matches, not {want}" + (f"; {message}" if message else ""))
        # Each number differs from the one before it, so an old number on the screen can't pass.
        for text, case, regex in (("cat", False, False), ("cat", True, False), ("1.5", False, False), ("1.5", False, True), (r"id-\d+", True, True)):
            count(text, case, regex)
        for text, words in (("[À-힣]", NEEDS_CASE), ("((a{1000}){1000}){1000}", TOO_LARGE)):
            number, message, seconds = bar.answer(text, lambda number, message: not number and words in (message or ""), regex=True)
            notes.append(f"{text}: {message!r} after {seconds:.0f} s")
            if number or words not in (message or "") or seconds > SOON:
                raise StepFailed(f"{text}: {number} matches and the message {message!r}, which should say {words!r}")
            run.picture(f"find-refused-{'case' if words == NEEDS_CASE else 'large'}", "The editor's Find with a message why the pattern is refused")
        count("[À-힣]", True, True)
    with run.step("C5-replace", "Replace, with and without a regular expression, and the right text is saved") as notes:
        d.tap("Replace…")
        count(r"id-(\d+)", True, True)
        bar.type("All", "no. $1")
        d.tap("All")
        d.until(lambda screen: bar.count(screen) == 0, "all three to be replaced")
        count("Cat", True, False)
        bar.type("All", "dog")
        d.tap("Next match")
        d.until(lambda screen: "1/1" in {node.label for node in bar.beside(screen, "Previous match")}, "the match to be selected")
        d.tap("Replace", which=-1)
        d.until(lambda screen: bar.count(screen) == 0, "the match to be replaced")
        d.hide_keyboard()
        d.tap("Close find")
        save(d, name)
        d.tap("Close")
        d.wait("Refresh")
        want = re.sub(r"id-(\d+)", r"no. \1", TEXT).replace("Cat", "dog")
        run.world.put("phone", folder, hashes({name: want.encode()}))
        found = run.phone.shell(f"cat {quote(f'{WORK}/{FILE}')}")
        if found != want:
            raise StepFailed(f"the saved text is not right: {found!r}")
        run.world.check("Replace")
        notes.append("3 matches with a group of the pattern, and 1 plain match")


# The search for files

LATE = "found only by reading on"
NAMES = {"a/n1.txt": 1, "a/n22.md": 2, "a/n3.TXT": 3, "a/note.txt": 4, "b/deep/n4.txt": 5, "b/nx.txt": 6, "b/readme.tst": 7, "b/other.bin": 8}
GLOB, REGEX = "n*.t?t", r"^n[0-9]+\.(txt|md)$"
HOME = "auto-search"
SIZE_HINT = "Use a size such as"


class Search:
    """The page "Search" for the folder of the active tab."""

    def __init__(self, run, base):
        self.run, self.d, self.base = run, run.device, base
        self.open()

    def open(self):
        self.d.tap("Search here")
        self.d.wait(f"In {self.base} (recursive; links and archives are not followed)")

    def close(self):
        self.d.tap("Close")
        self.d.wait("Search here")

    def start(self, name=None, mode=None, content=None):
        """Fill the form and search. Gives the status line."""
        d = self.d
        if name is not None:
            d.fill("Name", name)
        if mode:
            d.set_check(mode, True)
        if content is not None:
            d.fill("Containing text (optional)", content)
        d.press_at(*d.steady(self.button, "the button Search").middle)
        return d.until(self.status, "the end of the search", 120)

    @staticmethod
    def button(screen):
        """The title of the page has the same word. The button is the one at the right edge, whichever is higher."""
        return max(screen.all("Search"), key=lambda node: node.box[0], default=None)

    @staticmethod
    def status(screen):
        found = screen.matching(r"(Finished: |Stopped: |Search stopped|Could not search).*")
        return found[0][0] if found else None

    def results(self):
        """The paths of all results, below the folder that was searched."""
        d, found = self.d, []
        while True:
            screen = d.look()
            for node in screen.nodes:
                if node.label.startswith(f"{self.base}/") and (path := node.label[len(self.base) + 1:]) not in found:
                    found.append(path)
            before = [(node.label, node.box) for node in screen.nodes]
            d.run("scroll", "down", "0.5", check=False)
            d.pause(0.5)
            if [(node.label, node.box) for node in d.look().nodes] == before:
                break
        for _ in range(12):
            if d.last.has("Name"):
                break
            d.run("scroll", "up", "0.5", check=False)
            d.pause(0.5)
            d.look()
        return sorted(found)

    def expect(self, what, status, wanted):
        """[status] is what the app said, and [wanted] are the paths it must have found."""
        found, number = self.results(), re.search(r"(\d+) found", status)
        if found != sorted(wanted) or not status.startswith("Finished") or not number or int(number[1]) != len(wanted):
            raise StepFailed(f"{what}: {status!r} with {', '.join(found) or 'nothing'}, not {', '.join(sorted(wanted)) or 'nothing'}")


def by_shell(run, folder, *, glob=None, regex=None):
    """The same question to `find` and `grep -E`."""
    place = quote(f"{WORK}/{folder}")
    if glob:
        lines = run.phone.shell(f"cd {place} && find . -mindepth 1 -iname {quote(glob)}")
    else:
        lines = run.phone.shell(f"cd {place} && find . -mindepth 1 | while read -r p; do echo \"${{p##*/}}\" | grep -iqE {quote(regex)} && echo \"$p\"; done; true")
    found = [line.removeprefix("./") for line in lines.splitlines()]
    if not found:
        raise Unclear("the phone's own tools found nothing, so there is nothing to compare")
    return found


def names(run):
    app, d, base = run.app, run.device, f"{SHOWN_WORK}/search"
    with run.step("C6-names", "Glob and regex find the same as find and grep -E") as notes:
        files = {path: f"{number}\n".encode() for path, number in NAMES.items()}
        files["b/nx.txt"] = f"{LATE}\n".encode()
        files["big.txt"] = b"Nothing of interest here.\n" * (9 * 1024 * 1024 // 26) + LATE.encode() + b"\n"
        put(run, "search", files | {"a": None, "b": None, "b/deep": None})
        app.tab(1)
        app.go_phone(base)
        search = Search(run, base)
        for pattern, mode, wanted in ((GLOB, "Glob (*, ?)", by_shell(run, "search", glob=GLOB)), (REGEX, "Regex", by_shell(run, "search", regex=REGEX))):
            search.expect(f"{mode} {pattern}", search.start(pattern, mode), wanted)
            notes.append(f"{pattern}: {len(wanted)} found")
        run.picture("find-search", "The page Search with a regular expression and what it found")
        search.close()
    with run.step("C6-limit", "The search says that it read only the first 8 MiB of a large file") as notes:
        app.restart()
        app.tab(1)
        app.go_phone(base)
        search = Search(run, base)
        status = search.start(content=LATE)
        search.expect("the text after 8 MiB", status, ["b/nx.txt"])
        notes.append(status)
        if "1 large file searched only in its first 8 MiB" not in status:
            raise StepFailed(f"it does not say that the large file was read only in part: {status!r}")
        search.close()
    with run.step("C6-size", "A size that is none is refused in words"):
        app.restart()
        app.tab(1)
        app.go_phone(base)
        search = Search(run, base)
        d.fill("Min size", "abc")
        screen = d.until(lambda screen: screen.containing(SIZE_HINT) and screen, "the reason why abc is no size", 5)
        button = search.button(screen)
        around = next((node for node in screen.nodes if node.index == button.parent), button)
        if button.enabled and around.enabled:
            raise StepFailed("it can still be searched with the size abc")
        search.close()
        run.world.check("searching")


def unreadable(run):
    app, d, base = run.app, run.device, None
    with run.step("C6-locked", "The search goes on after a folder that cannot be read, finds the rest, and lists that folder") as notes:
        app.tab(1)
        app.go_phone(SHOWN_WORK)
        shell(run, in_sh(f"mkdir -p ~/{HOME}/open ~/{HOME}/locked; for f in open/here last locked/inside; do echo x > ~/{HOME}/$f.txt; done; chmod 000 ~/{HOME}/locked"))
        app.place("App home (shell home)")
        home = f"/data/user/0/{run.phone.package}/files/home"
        app.at(home)
        base = f"{home}/{HOME}"
        app.enter(home, HOME)
        search = Search(run, base)
        status = search.start("txt")
        notes.append(status)
        search.expect("beside a folder that cannot be read", re.sub(r" · 1 place could not be searched$", "", status), ["last.txt", "open/here.txt"])
        if "1 place could not be searched" not in status:
            raise StepFailed(f"it does not say that one place could not be searched: {status!r}")
        d.tap(status)
        d.wait(f"{base}/locked")
        around = [node.label for node in d.last.nodes if node.kind == "text" and node.label not in ("", "Close", f"{base}/locked")]
        notes.append("the list says: " + " / ".join(dict.fromkeys(around)))
        run.picture("find-unsearched", "The list of places that could not be searched, with one folder and the reason")
        d.tap("Close", which=-1)
        d.gone(f"{base}/locked")
    with run.step("C6-back", "After a result was opened, the page Search still has all results") as notes:
        d.seek("here.txt")
        d.tap("here.txt")
        app.at(f"{base}/open")
        d.wait("here.txt")
        d.evidence(run.folder / "result-opened")
        d.back()
        d.pause(2)
        if app.shows(d.look(), f"{base}/open"):       # told in the results, because a user would wonder too
            d.evidence(run.folder / "result-after-back")
            notes.append("the first Back did not leave the folder of the result; a second one was needed")
            d.back()
        app.at(base)
        search.open()
        search.expect("after a result was opened", (Search.status(d.last) or "nothing").removesuffix(" · 1 place could not be searched"),
                      ["last.txt", "open/here.txt"])
        search.close()


def shell(run, command):
    """One line in the app's own terminal, for the app's own folder."""
    run.app.page("Terminal")
    run.device.pause(5)
    run.app.allow_notifications()
    if run.device.look().has("Shell exited with status 0"):          # by the "exit" below, the time before
        run.device.tap("Restart")
        run.device.pause(5)
    terminal_line(run, command)
    terminal_line(run, "exit")
    run.app.page("Explore")


def remove_home(run):
    with run.step("C6-clean", "The test folder is gone from the app's home"):
        run.app.tab(1)
        run.app.go_phone(SHOWN_WORK)
        shell(run, f"chmod 700 ~/{HOME}/locked; rm -rf ~/{HOME}; ls -d ~/{HOME} > {WORK}/left.txt 2>&1; echo end >> {WORK}/left.txt")
        left = run.phone.shell(f"cat {WORK}/left.txt", check=False).strip().splitlines()
        run.phone.remove(f"{WORK}/left.txt")
        if len(left) != 2 or "No such file" not in left[0]:
            raise StepFailed("the test folder is still in the app's home")


def find(run):
    with run.step("C5-start", "The files of the test"):
        run.phone.make_folder(WORK)
        run.watch()
    run.part(lambda: editor(run), "C5", "C5-[!s]*")
    run.part(lambda: names(run), "C6-names", "C6-limit", "C6-size")
    run.part(lambda: unreadable(run), "C6-locked", "C6-back", "C6-clean")
    run.part(lambda: remove_home(run), "C6-locked", "C6-back", "C6-clean")
