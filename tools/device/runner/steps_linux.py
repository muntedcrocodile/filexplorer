# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "linux": fish and the small Linux in the local terminal. The history, programs from Alpine Linux, removing it, the clipboard, and ending
shells from the notification. It downloads one program of about 30 kB, and at its end the Linux system is removed again."""
import base64
import datetime
import hashlib
import io
import random
import re
import time
import zipfile
from contextlib import contextmanager

from app import DRAWER
from archives import with_folders
from checks import Unclear, in_sh, quote
from gestures import Hand
from phone import SHOWN_WORK, WORK
from settings import screen_size
from steps_pages import notified, running
from steps_release import terminal_line
from steps_terminal import following, on_phone
from steps_transfers import hashes, put
from world import FilesLost, StepFailed

UP, SPACE, HOME = 19, 62, 3                 # Android's key codes
PASTE = (113, 59, 50)                       # Ctrl+Shift+V
PROGRAM = "/usr/bin/pv"                     # from the Alpine package "pv". The app's Linux has no command of this name, also not from BusyBox
KEPT = "auto-linux.txt"                     # in the terminal's home
IN_USE = "Close the Linux terminals first."
QUESTION = "Remove the Linux system?"
CHANGED = "A program in the terminal changed the clipboard"
END = "End local shells"
MANY, TOO_MANY = 60_000, "Stopped: archive exceeds the index memory limit"
CLOSING = "Close tab and end its shell?"
OUT, ONCE = f"{WORK}/linux-out.txt", f"{WORK}/linux-once.txt"


def choose(run, kind):
    run.app.choose_shell(kind)


def swipe(run, dp, slow=False):
    """A swipe on the folder line, to the right by [dp], or to the left if that is negative. It begins far from the edges."""
    d = run.device
    sign = d.look().matching(r"(?:Android|Linux) shell")[0][0]
    y, middle, half = d.last.find(sign, which=0).middle[1], screen_size(run.phone)[0] // 2, d.pixels(dp) // 2
    if slow:
        Hand(run).drag((middle - half, y), (middle + half, y), step=1000)
    else:
        d.last = None
        d.run("swipe", str(middle - half), str(y), str(middle + half), str(y))
    d.pause(3)


def nothing_left(run):
    """What the app writes while Linux starts must be gone once the shell runs."""
    screen = run.device.look()
    for text in ("Preparing Linux", "Starting Linux"):
        if screen.containing(text):
            raise StepFailed(f"{text!r} is still in the terminal, although the shell runs")


def lines(run, path=OUT):
    return run.phone.shell(f"cat {quote(path)} 2>/dev/null", check=False).splitlines()


@contextmanager
def outputs(run):
    """The commands write into these files. They go also after a failure, before the runner compares all files."""
    try:
        yield
    finally:
        for path in (OUT, ONCE):
            run.phone.remove(path)


def alpine(shell, seconds=20):
    """Whether this shell runs in Linux."""
    return bool(re.fullmatch(r"\d+\.\d+\.\d+\S*", shell.ask("cat /etc/alpine-release 2>/dev/null", seconds)))


def both(run, shell, folder):
    app, d = run.app, run.device
    with run.step("L1-fish", "The shell on the phone is fish") as notes, outputs(run):
        app.tab(1)
        app.go_phone(folder)
        shell.open()
        choose(run, "Android")
        terminal_line(run, f'echo "$version" > {OUT}')
        told = lines(run)
        if len(told) != 1 or not re.fullmatch(r"\d+\.\d+\.\d+\S*", told[0]):
            raise StepFailed(f"the shell does not give the version of fish: {told[:3]}")
        notes.append(f"fish {told[0]}")
    with run.step("L2-linux", "Linux starts beside it, sees the same files, and the first shell keeps running") as notes:
        terminal_line(run, "export MARK=first", wait=1)
        start = d.clock()
        choose(run, "Linux")
        if not alpine(shell, 90):
            raise StepFailed("the shell does not run in Linux")
        nothing_left(run)
        notes.append(f"the first command was answered {d.clock() - start:.0f} s after the tap, with the runner's own waits")
        if (names := shell.ask(f"ls {folder}").split()) != ["a.txt", "close-me", "sub"]:
            raise StepFailed(f"ls prints {names} in Linux")
        if mark := shell.ask("echo $MARK"):
            raise StepFailed(f"Linux has the variable of the other shell: {mark[:100]}")
        run.picture("terminal-linux", "The terminal with Linux", look="Terminal: a red penguin at the end of the line with the folder, below that line a thin mark on its right half, a red Terminal button, and the prompt on the last line")
        choose(run, "Android")
        if alpine(shell) or shell.ask("echo $MARK") != "first":
            raise StepFailed("the shell on the phone is another one after a look at Linux")
        choose(run, "Linux")
    with run.step("L2-menu", "The Terminal button opens a menu that says which shell is on the screen, and Back changes nothing"):
        app.page("Terminal", again=True)
        d.until(lambda screen: screen.has("On screen") and screen.has("Still running"), "the menu with both shells")
        rows = {word: d.last.find(word, which=0).middle[1] for word in ("Android", "Linux", "On screen", "Still running")}
        run.picture("terminal-menu", "The menu of the Terminal button", look="Terminal: the menu above the button has a green robot and a red penguin, and the tick is at Linux")
        if abs(rows["On screen"] - rows["Linux"]) > abs(rows["On screen"] - rows["Android"]):
            raise StepFailed("the menu says that Android is on the screen, but it is Linux")
        d.back()
        d.gone("On screen")
        if app.shell_kind(d.look()) != "Linux" or not alpine(shell):
            raise StepFailed("closing the menu changed the shell")
    with run.step("L2-swipe", "A swipe on the folder line to the right goes to Android, one to the left to Linux, and a short slow one nowhere"):
        for dp, slow, kind in ((160, False, "Android"), (-40, True, "Android"), (-160, False, "Linux")):
            swipe(run, dp, slow)
            if app.shell_kind(d.look()) != kind:
                raise StepFailed(f"after a swipe by {dp} dp the picture does not say {kind}")
            if alpine(shell) != (kind == "Linux"):
                raise StepFailed(f"after a swipe by {dp} dp another shell than {kind} runs")
    following(run, shell, folder, "L2-cd", "The file list follows cd in Linux, and Linux follows the list")


def history(run, shell):
    d = run.device
    mark = hashlib.sha256(str(time.time()).encode()).hexdigest()[:12]

    def from_history(kind, count):
        """Up and Enter put the last command on the line, and only the next Enter runs it."""
        run.phone.key(UP)
        d.pause(3)
        for ran, wait in ((count, 2), (count + 1, 3)):
            d.run("keyboard", "enter")
            d.pause(wait)
            if (told := lines(run)) != [mark] * ran:
                raise StepFailed(f"{kind}: the command from the history has run {len(told)} times, not {ran}")
    with run.step("L3-history", "The last command is still in the history after a force-stop, also in Linux. Enter does not run it at once, and a command after a space is not kept"), outputs(run):
        run.app.tab(1)
        shell.open()
        choose(run, "Android")
        terminal_line(run, f"echo {mark} >> {OUT}")
        run.phone.key(SPACE)
        terminal_line(run, f"echo {mark} >> {ONCE}")
        if lines(run) != [mark] or lines(run, ONCE) != [mark]:
            raise StepFailed("the commands did not run")
        run.app.restart()
        shell.open()
        from_history("Android", 1)
        choose(run, "Linux")
        from_history("Linux", 2)
        nothing_left(run)
        if lines(run, ONCE) != [mark]:
            raise StepFailed("the command after a space came from the history")


class OneWay(io.RawIOBase):
    """A file that cannot go back. Python then writes a ZIP as the app does, with the sizes after each file."""

    def __init__(self):
        super().__init__()
        self.parts = []

    def writable(self):
        return True

    def write(self, data):
        self.parts.append(bytes(data))
        return len(data)


def many_files():
    """60,000 small files in 50 folders, each with contents of its own, and a ZIP of them."""
    source, out = random.Random("many"), OneWay()
    files = {f"box {number % 50:02}/n\u00f6te {number:05}.txt": f"{number}\n".encode() + source.randbytes(source.randrange(300)) for number in range(MANY)}
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as made:
        for path, data in files.items():
            made.writestr(zipfile.ZipInfo(path, (2024, 1, 1, 0, 0, 0)), data, zipfile.ZIP_DEFLATED)
    return files, b"".join(out.parts)


def unzip(run, shell):
    """The way out for a ZIP with too many files for the app. It comes before apk, so unzip is the one that the app brings."""
    app, d = run.app, run.device
    with run.step("L4-unzip", f"The app says that it can't open a ZIP with {MANY:,} files, and unzip in Linux extracts all of them") as notes:
        files, packed = many_files()
        put(run, "linux/many", {"many.zip": packed})
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/linux/many")
        d.seek("many.zip")
        d.tap("many.zip", which=0)
        d.until(lambda screen: screen.containing(TOO_MANY), f"the message {TOO_MANY!r}", 60)
        app.go_phone(f"{SHOWN_WORK}/linux")        # no shell may stand in the folder that goes at the end
        shell.open()
        choose(run, "Linux")
        if not alpine(shell, 90):
            raise StepFailed("the shell does not run in Linux")
        # Not "date +%s": Android's "input text" types a space for %s.
        told = shell.ask(f"date +%T; unzip -q {SHOWN_WORK}/linux/many/many.zip -d {SHOWN_WORK}/linux/many/out; echo code $?; date +%T", 900)
        run.world.put("phone", "linux/many/out", with_folders(hashes(files)))
        run.world.check("unzip in Linux")
        if not (found := re.fullmatch(r"(\d\d:\d\d:\d\d)\ncode 0\n(\d\d:\d\d:\d\d)", told)):
            raise StepFailed(f"unzip says: {told[-200:]}")
        start, end = (datetime.datetime.strptime(each, "%H:%M:%S") for each in found.groups())
        notes.append(f"{MANY:,} files in {(end - start).seconds} s")
        run.phone.remove(f"{WORK}/linux/many")
        run.world.drop("phone", "linux/many")
        run.world.check("after the 60,000 files were deleted")


def programs(run, shell):
    app = run.app
    with run.step("L4-scripts", "recommended-install downloads nothing without a yes, and restore-programs misses nothing"):
        app.tab(1)
        shell.open()
        choose(run, "Linux")
        for command, says in (("printf 'n\\nn\\n' | sh ~/recommended-install", "Nothing was downloaded."), ("restore-programs", "No programs are missing.")):
            if not (told := shell.ask(command, 30)).endswith(says):
                raise StepFailed(f"{command}: {told[-200:]}")
    with run.step("L4-apk", "apk add installs a small program, which is still there after a force-stop") as notes:
        told = shell.ask("apk add pv", 180)
        if re.search(r"temporary error|network|DNS|timed out", told):
            raise Unclear(f"the phone does not reach the servers of Alpine Linux: {told[-200:]}")
        for when in ("", " after a force-stop"):
            if when:
                app.restart()
                shell.open()
            if not (version := shell.ask(f"{PROGRAM} --version", 60)).startswith("pv "):
                raise StepFailed(f"the program does not run{when}: {version[:200]}; apk said: {told[-200:]}")
        notes.append(version.splitlines()[0][:40])


def button(run):
    """Settings, Cache, "Remove" for Linux."""
    run.app.settings("Cache")
    run.device.seek("Remove")
    run.device.tap("Remove")


def removed(run, shell):
    app, d = run.app, run.device
    with run.step("L5-in-use", "Linux cannot be removed while a shell runs in it"):
        app.tab(1)
        shell.open()
        choose(run, "Linux")
        if (told := shell.ask(f"echo kept > ~/{KEPT}; echo $HOME", 60)) != shell.ask("echo $HOME"):
            raise StepFailed(f"cannot write in the home folder: {told[:200]}")
        button(run)
        d.wait(IN_USE)
        app.to_files()
        app.page("Terminal")
        d.pause(2)
        if not alpine(shell):
            raise StepFailed("Linux is gone, although its shell runs")
        terminal_line(run, "exit")
        d.wait("Shell exited with status 0")
    with run.step("L6-remove", "Remove asks first, and Cancel keeps Linux. Then the programs are gone, and the home folder stays") as notes:
        button(run)
        d.wait(QUESTION)
        d.tap("Cancel")
        d.gone(QUESTION)
        d.seek("Remove")
        if not d.last.find("Remove").enabled:
            raise StepFailed("Cancel removed Linux")
        d.tap("Remove")
        d.wait(QUESTION)
        if not d.last.containing("Files in your home folder stay"):
            raise StepFailed("the question does not say that the home folder stays")
        d.pause(1)
        d.tap("Remove", which=-1)
        notes.append(d.until(lambda screen: screen.matching(r"(Removed the Linux system and freed .*|Couldn't remove all of the Linux system.*|Close the Linux terminals first\.)"),
                             "an answer to Remove", 60)[0][0])
        if not notes[-1].startswith("Removed"):
            raise StepFailed("Linux was not removed")
        app.to_files()
        shell.open()
        d.tap("Restart")
        d.pause(8)
        if not alpine(shell, 90):
            raise StepFailed("Linux does not start again after it was removed")
        nothing_left(run)
        if (told := shell.ask(f"cat ~/{KEPT}")) != "kept":
            raise FilesLost(f"a file in the terminal's home is gone or changed after Linux was removed: {told[:200]}")
        if told := shell.ask(f"ls {PROGRAM} 2>/dev/null"):
            raise StepFailed(f"a program is still there after Linux was removed: {told[:100]}")
        shell.ask(f"rm ~/{KEPT}")
        choose(run, "Android")


def clipboard(run, shell):
    app, d, hand = run.app, run.device, Hand(run)

    def copy(text, wait):
        """A program that puts [text] on the clipboard, as tmux and vim do it."""
        packed = base64.b64encode(text.encode()).decode()
        terminal_line(run, in_sh(f"sleep {wait}; printf '\\033]52;c;{packed}\\007'; echo ran > {ONCE}"), wait=0)

    def pasted(want):
        run.phone.remove(OUT)
        hand.keys(*PASTE)
        d.pause(1)
        d.run("keyboard", "enter")
        d.pause(3)
        return lines(run) == [want]
    with run.step("L7-clipboard", "The app says when a program changes the clipboard, and a terminal that is not on the screen can't"), outputs(run):
        app.tab(1)
        shell.open()
        choose(run, "Android")
        copy(f"echo seen >> {OUT}", 1)
        d.wait(CHANGED, 10)
        if not pasted("seen"):
            raise StepFailed("what the program copied is not on the clipboard")
        copy(f"echo hidden >> {OUT}", 8)
        app.page("Explore")
        run.phone.remove(ONCE)
        d.pause(12)
        told = d.look().has(CHANGED)
        if lines(run, ONCE) != ["ran"]:
            raise Unclear("the program behind the other page did not get to the clipboard, so nothing was tested")
        if told:
            raise StepFailed("a terminal that is not on the screen changed the clipboard")
        app.page("Terminal")
        d.pause(2)
        if not pasted("seen"):
            raise StepFailed(f"the clipboard has another text now: the pasted command wrote {lines(run)[:3]}")


def shade_is_open(run):
    return "NotificationShade" in run.phone.shell("dumpsys window | grep mCurrentFocus", check=False)


def treated(run):
    """How Android treats the app's own notification. "Do not disturb" can hide one from the list. Nothing about other apps."""
    record = f"dumpsys notification --noredact | grep -A 90 'NotificationRecord(.*pkg={run.phone.package} ' | grep -o -E '(mIntercept|mHidden|mSuppressedVisualEffects)=[ a-z0-9]+' | sort -u"
    return ", ".join(run.phone.shell(record, check=False).split("\n")).strip(", ") or "no record of it"


def tap_in_shade(run):
    """The button of the app's own notification. Silent ones are at the end of the list, and a folded one has no buttons: drawing it down unfolds it."""
    d = run.device
    title, unfolded, before, seen = r"\d+ terminal sessions? running", 0, None, False
    for _ in range(12):
        d.last = None
        if d.look().has(END):              # Android does not always name the list as the window in front, so the button counts first
            return d.tap(END, leaves=True)
        if not d.last.matching(title) and not shade_is_open(run):
            raise Unclear(f"the list of notifications is not open; the notification: {treated(run)}")
        if (found := d.last.matching(title)) and unfolded < 3:
            seen, unfolded = True, unfolded + 1
            x, y = d.last.find(found[0][0], which=0).middle
            run.phone.shell(f"input swipe {x} {y} {x} {y + d.pixels(150)} 200")
        else:
            now = [(node.label, node.box) for node in d.last.nodes]
            if now == before:
                break
            before, (x, y) = now, (each // 2 for each in screen_size(run.phone))
            run.phone.shell(f"input swipe {x} {y} {x} {y - d.pixels(200)} 400")
        d.pause(1)
    raise Unclear(f"the button \"{END}\" was not found in the list of notifications; "
                  f"the app's title was {'there' if seen else 'not there'}; the notification: {treated(run)}")


def ended_outside(run, shell):
    app, d, mark = run.app, run.device, "61736"
    # The home screen and the notifications of other apps are nobody's business.
    with d.nothing_kept(), run.step("L8-end", "\"End local shells\" in the notification ends the shell, and then its tab closes without a question"):
        count = app.tab_count(d.look())
        app.new_tab()
        app.go_phone(f"{SHOWN_WORK}/linux/close-me")
        shell.open()
        choose(run, "Android")
        terminal_line(run, f"sleep {mark}")
        if not running(run, mark):
            raise Unclear("the command in the terminal does not run")
        d.hide_keyboard()
        run.phone.key(HOME)
        d.pause(2)
        try:
            if not notified(run, END):
                raise StepFailed("there is no notification about the shells")
            run.phone.shell("cmd statusbar expand-notifications")
            d.pause(2)
            tap_in_shade(run)
            d.pause(5)
        finally:
            run.phone.shell("cmd statusbar collapse", check=False)
        if running(run, mark):
            raise StepFailed("the shell still runs")
        app.start()
        app.page("Terminal")
        d.wait("Shell closed")
        app.drawer()
        close = r"Close tab \d+, close-me"
        d.seek(re.compile(close))
        d.tap(d.last.matching(close)[0][0])
        d.pause(2)
        if d.look().has(CLOSING):
            raise StepFailed("the app asks about a shell that has ended")
        if d.last.matching(DRAWER):
            d.back()
            app.closed_drawer()
        if (now := app.tab_count(d.look())) != count:
            raise StepFailed(f"there are {now} tabs, not {count}")


def linux(run):
    app, folder = run.app, f"{SHOWN_WORK}/linux"
    shell = on_phone(run)
    with run.step("L-start", "Files for the terminal"):
        run.phone.make_folder(WORK)
        run.watch()
        put(run, "linux", {"a.txt": b"a\n", "close-me": None, "sub": None, "sub/b.txt": b"b\n"})
    run.part(lambda: both(run, shell, folder), "L1-fish", "L2-*")
    run.part(lambda: history(run, shell), "L3-history")
    run.part(lambda: unzip(run, shell), "L4-unzip")
    run.part(lambda: programs(run, shell), "L4-scripts", "L4-apk")
    run.part(lambda: removed(run, shell), "L5-in-use", "L6-remove")
    run.part(lambda: clipboard(run, shell), "L7-clipboard")
    run.part(lambda: ended_outside(run, shell), "L8-end")
    with run.step("L-files", "No file changed, and no process of a shell is left") as notes:
        run.world.check("the terminal with Linux")
        app.restart()
        notes.append(run.helper("app-processes.sh", "after-linux", "app-only").splitlines()[-1])
