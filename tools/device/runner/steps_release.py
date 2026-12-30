# SPDX-License-Identifier: AGPL-3.0-or-later
"""Sections "update-before", "update-after" and "release": the signed release build, and an update over an older one.

Somebody has to install and uninstall between the sections. The runner itself never does.
"""
import hashlib
import re
import shutil
import time

from app import LICENCES
from checks import DIR, Unclear
from editor import open_text, write
from gestures import Grid
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_archives import Bench, add_folder, on_a_server, prepare, status
from steps_connections import HELLO, close_file, connection, ensure, read_file, server_folder
from steps_transfers import Side, full_round, hashes, make_tree, put, world_check_first
from world import StepFailed

# What update-before gives the app, and update-after looks for.
BOOKMARK, PRESET = "auto-bookmark", "auto-preset"
HIDDEN = "Show hidden entries (names starting with .)"
DRAFT_TEXT = "This change was never saved."
DRAFT_FILE = b"The text on the storage.\n"
HOME_FILE, HOME_TEXT = "auto-home.txt", "kept in the terminal home"
SMALL_FILES = 300
COPIED = "paused-at.txt"       # how far the paused copy was, for update-after
BEFORE_FILES = ("app-state-before.txt", COPIED)
TABS = 3


def small_files():
    return {f"small{number:03}.txt": f"File {number} of many small files.\n".encode() * 20 for number in range(SMALL_FILES)}


def places(run):
    """The addresses of the three tabs."""
    return [f"{SHOWN_WORK}/update/one", f"{run.servers['sftp'].address}/auto/kept", f"{SHOWN_WORK}/update/many"]


def terminal_line(run, command, wait=3):
    d = run.device
    d.run("type", command)
    d.run("keyboard", "enter")
    d.pause(wait)


def to_drafts(run):
    d = run.device
    run.app.settings("Editor")
    d.seek("Recovery drafts…")
    d.tap("Recovery drafts…")
    d.wait("Unsaved changes")


def update_before(run):
    app, d = run.app, run.device
    sftp = run.servers["sftp"]
    with run.step("U2-connections", "Two connections with saved passwords, SFTP and WebDAV") as notes:
        shown = run.phone.shell(f"dumpsys package {run.phone.package}", check=False)
        notes.append("version " + (re.findall(r"versionName=(\S+)", shown) or ["unknown"])[0])
        run.connected.clear()
        app.connections()
        if d.look().containing("Edit "):
            raise Unclear("this app already has connections; it must be a fresh installation")
        app.to_files()
        ensure(run, "sftp", "webdav")
        server_folder(run, "sftp")
    with run.step("U2-files", "Files for the test") as notes:
        run.watch("sftp")
        put(run, "update/one", {"note.txt": DRAFT_FILE, "done.bin": make_tree("update")["sub/deep/d.bin"]})
        put(run, "update/many", small_files())
        put(run, "update/picked", {"in-the-folder.txt": b"picked"})
        put(run, "update/copied", {})
        Side(run, 2, "sftp", f"{sftp.address}/auto").make("kept")
        run.world.check("fixtures")
    with run.step("U2-finished", "One finished job") as notes:
        app.clear_jobs()
        app.tab(2)
        app.go_phone(f"{SHOWN_WORK}/update/copied")
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/update/one")
        app.select(["done.bin"])
        line = app.finish(app.transfer(["done.bin"], f"{SHOWN_WORK}/update/copied"))
        run.world.put("phone", "update/copied", {"done.bin": run.world.part("phone", "update/one")["done.bin"]})
        world_check_first(run, line, notes, 0, "a small copy")
        app.page("Explore")
    with run.step("U2-tabs", "A bookmark, a document folder, and three tabs, one of them on SFTP"):
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/update/one")
        d.tap("Bookmark")
        d.fill("Name", BOOKMARK)
        d.tap("Save")
        d.wait("Remove bookmark")
        app.new_tab()
        if app.tab_count(d.look()) != TABS:
            raise Unclear(f"there are {app.tab_count(d.last)} tabs, not {TABS}")
        add_folder(run, "update/picked")
        app.go_phone(f"{SHOWN_WORK}/update/many")
        app.tab(2)
        app.open_connection(connection("sftp"), sftp)
        app.enter(sftp.address, "auto")
        app.enter(f"{sftp.address}/auto", "kept")
    with run.step("U2-view", "A changed default of the view, and a saved preset"):
        app.settings("View")
        d.set_check(HIDDEN, True)
        d.fill("New preset name", PRESET)
        d.seek("Save current")
        d.tap("Save current")
        d.seek(PRESET)
        app.page("Explore")
    with run.step("U2-home", "A file in the terminal's home"):
        app.tab(1)
        app.page("Terminal")
        d.pause(5)
        app.allow_notifications()
        check_home(run, f"echo '{HOME_TEXT}' > ~/{HOME_FILE}; ")
        terminal_line(run, "exit")
    with run.step("U2-draft", "A change in the editor that is not saved"):
        app.restart()
        app.tab(1)
        open_text(run, "note.txt")
        write(d, DRAFT_TEXT)
        d.pause(12)                 # the app keeps a draft every 5 s
        app.restart()
        draft_there(run)
        run.world.check("a change that was not saved")
    with run.step("U2-paused", f"A paused copy of {SMALL_FILES} small files to SFTP") as notes:
        app.tab(3)
        app.at(places(run)[2], 60)
        app.select_all(SMALL_FILES)
        title = app.transfer([str(number) for number in range(SMALL_FILES)], places(run)[1])
        app.page("Jobs")
        d.until(lambda screen: (line := app.job(screen, title)) and done_of(line) and 0 < done_of(line)[0] < SMALL_FILES, "the copy to be in the middle", 120, look=0.1)
        d.tap("Pause", which=0)
        line = app.until_status(title, "Paused")
        notes.append(line)
        if done_of(line)[0] >= SMALL_FILES:
            raise Unclear("the copy was over before it could be paused")
    with run.step("U2-snapshot", "The state before the update is written down") as notes:
        everything(run, title, done_of(line)[0])
        (run.folder / COPIED).write_text(str(done_of(line)[0]))
        run.phone.force_stop()
        notes.append(run.helper("app-state.sh", "snapshot", "before").splitlines()[-1])
        run.report.fact("Update", "Now install the new build over this one with `adb install -r`, then run update-after with --before and this folder.")


def done_of(line):
    """(done, total) from "3/300 items". Version 0.2.0 writes it the same way."""
    found = re.search(r"(\d+)/(\d+) items?", line)
    return found and (int(found[1]), int(found[2]))


def check_home(run, first=""):
    """Whether the file in the terminal's home is right, seen by the terminal itself."""
    path = f"{WORK}/home-check.txt"
    run.phone.make_folder(WORK)
    terminal_line(run, f"{first}cat ~/{HOME_FILE} > {path}")
    found = run.phone.shell(f"cat {path}", check=False).strip()
    run.phone.remove(path)
    if found != HOME_TEXT:
        raise StepFailed("the terminal does not find its file in the home folder")


def draft_there(run):
    d = run.device
    to_drafts(run)
    d.until(lambda screen: screen.has("note.txt") and screen.containing(f" · {len(DRAFT_TEXT)} characters · "), "the unsaved change in the list")
    run.app.to_files()


def everything(run, title, copied):
    """All that update-before gave the app is there. The paused copy still has [copied] of its files."""
    app, d, wrong = run.app, run.device, []

    def expect(what, act):
        try:
            act()
        except ScreenError as problem:
            wrong.append(f"{what}: {problem}")
            app.restart()

    def tabs():
        count = app.tab_count(d.look())
        if count != TABS:
            raise ScreenError(f"{count} tabs, not {TABS}")
        for number, address in enumerate(places(run), 1):
            app.tab(number)
            asks = lambda screen: [each for each in ("Sign in", "Trust and connect") if screen.has(each)]
            d.until(lambda screen: app.shows(screen, address) or asks(screen), f"tab {number} with its folder", 60)
            if asks(d.last):
                raise ScreenError(f"tab {number} asks: {asks(d.last)[0]}")

    def bookmark():
        app.tab(1)
        if app.old:
            app.settings("Storage access")
            d.seek(BOOKMARK)
            app.to_files()
        else:
            app.place(BOOKMARK)
            app.at(places(run)[0])

    def document_folder():
        app.settings("Storage access")
        d.seek(f"primary:{WORK}/update/picked".replace("/sdcard/", "", 1))
        app.to_files()

    def view():
        app.settings("View")
        d.seek(HIDDEN)
        if not d.last.control(d.last.find(HIDDEN)).checked:
            raise ScreenError(f"{HIDDEN!r} is off again")
        d.seek(PRESET)
        app.page("Explore")

    def connections():
        app.connections()
        for name in ("sftp", "webdav"):
            d.seek(f"Edit {connection(name)}")
        app.to_files()

    def jobs():
        app.page("Jobs")
        d.until(lambda screen: (app.job(screen, finished_title()) or "").startswith("Completed"), "the finished job")
        first = d.until(lambda screen: app.job(screen, title), "the paused copy")
        d.pause(10)
        second = d.until(lambda screen: app.job(screen, title), "the paused copy")
        if not second.startswith("Paused") or not done_of(first) == done_of(second) == (copied, SMALL_FILES):
            raise ScreenError(f"the paused copy did not wait at {copied} files: {first}, then {second}")
        app.page("Explore")
    for what, act in (("tabs", tabs), ("bookmark", bookmark), ("document folder", document_folder), ("view and preset", view), ("connections", connections),
                      ("draft", lambda: draft_there(run)), ("jobs", jobs)):
        expect(what, act)
    if wrong:
        raise StepFailed("; ".join(wrong))


def finished_title():
    return f'Copy "done.bin" → {SHOWN_WORK}/update/copied'


def update_after(run):
    app, d = run.app, run.device
    title = f"Copy {SMALL_FILES} items → {places(run)[1]}"
    copied = int((run.before / COPIED).read_text())
    with run.step("U3-state", "The same installation, with a newer version", alone=True) as notes:
        shutil.copy(run.before / "app-state-before.txt", run.folder)
        run.helper("app-state.sh", "snapshot", "after")
        notes += run.helper("app-state.sh", "compare", "before", "after").splitlines()[-2:]
    run.watch("sftp")
    with run.step("U3-first", "At the first start everything is there, and the paused copy does not start by itself", alone=True):
        app.start(relaunch=True)
        app.page("Explore")
        everything(run, title, copied)
    with run.step("U3-again", "The same after it was closed and opened again", alone=True):
        run.phone.force_stop()
        app.start()
        app.page("Explore")
        everything(run, title, copied)
    with run.step("U3-home", "The file in the terminal's home is there", alone=True):
        app.restart()
        app.tab(1)
        app.page("Terminal")
        d.pause(5)
        app.allow_notifications()
        check_home(run)
        terminal_line(run, "exit")
        app.page("Explore")
    with run.step("U3-connect", "SFTP and WebDAV connect without asking for a password", alone=True):
        app.restart()
        app.tab(1)
        for name in ("sftp", "webdav"):
            app.open_connection(connection(name), run.servers[name], expect_question=False)
            d.wait(HELLO, 60)
        app.go_phone(places(run)[0])
        run.connected.update(("sftp", "webdav"))
    with run.step("U3-resume", "Resume finishes the paused copy") as notes:
        app.page("Jobs")
        app.until_status(title, "Paused")
        d.tap("Resume", which=0)
        app.asked, app.destination, app.deleting = [], places(run)[1], []
        line = app.finish(title, seconds=900)
        run.world.put("sftp", "kept", hashes(small_files()))
        world_check_first(run, line, notes, 0, "the resumed copy")
    with run.step("U3-hashes", "No other file changed") as notes:
        want = hashes({"note.txt": DRAFT_FILE, "done.bin": make_tree("update")["sub/deep/d.bin"]})
        for folder, files in (("one", want), ("many", hashes(small_files())), ("copied", {"done.bin": want["done.bin"]})):
            if run.phone.tree(f"{WORK}/update/{folder}") != files:
                raise StepFailed(f"{folder} on the phone is not as before the update")


# The release build itself

def release(run):
    app, d = run.app, run.device
    with run.step("V1-identity", "The installed build: its version, its signer, and not debuggable") as notes:
        told = dict(re.findall(r"^([\w .]+): (.*)$", (run.folder / "identity-auto.txt").read_text(), re.M))
        version, code = (re.search(rf"{name}=(\S+)", (run.folder / "identity-auto.txt").read_text()) for name in ("versionName", "versionCode"))
        if not version or not code:
            raise Unclear("the phone does not tell the version")
        notes.append(f"version {version[1]} ({code[1]}), SHA-256 {told.get('installed base.apk sha256', 'unreadable')}")
        if "apk sha256" not in told:
            raise Unclear("give the APK with --apk")
        if told.get("debuggable") != "no":
            raise StepFailed("the build is debuggable")
        if "signatures" not in told and "signatures=" not in (run.folder / "identity-auto.txt").read_text():
            raise Unclear("the phone does not tell the signer")
    with run.step("V1-about", "About shows the version, the copyright and the licences", alone=True):
        app.settings("About")
        d.seek("About & licences")
        d.tap("About & licences")
        d.wait(f"FileXplorer {version[1]} ({code[1]})")
        for part in ("GNU Affero General Public License v3.0 or later", "Copyright ©"):
            if not d.look().containing(part):
                raise StepFailed(f"About does not show {part!r}")
        run.picture("release-about", "The About page")
        for name, part in (("FileXplorer", "GNU AFFERO GENERAL PUBLIC LICENSE"), ("Bouncy Castle", "Legion of the Bouncy Castle")):
            d.seek(name)
            d.tap(name)
            d.until(lambda screen: screen.containing(part), f"the licence text of {name}")
            d.back()
            d.seek(LICENCES)
        app.to_files()
    with run.step("V2-terminal", "The terminal runs echo and ls, and ends with exit", alone=True) as notes:
        app.restart()
        app.tab(1)
        app.go_phone("/storage/emulated/0")
        app.page("Terminal")
        d.pause(5)
        app.allow_notifications()
        mark, path = hashlib.sha256(str(time.time()).encode()).hexdigest()[:12], f"{WORK}/terminal.txt"
        run.phone.make_folder(WORK)
        terminal_line(run, f"echo {mark} > {path}; ls /sdcard >> {path}")
        found = run.phone.shell(f"cat {path}", check=False).splitlines()
        terminal_line(run, "exit")
        run.phone.remove(path)
        if not found or found[0] != mark or "FileXplorerFixtures" not in found:
            raise StepFailed("the commands typed in the terminal did not write what they should")
        app.page("Explore")
        notes.append(run.helper("app-processes.sh", "after-exit", "app-only").splitlines()[-1])
    with run.step("V2-linux", "Linux starts in the terminal", alone=True):
        app.restart()
        app.tab(1)
        run.phone.make_folder(f"{WORK}/linux")
        app.go_phone(f"{SHOWN_WORK}/linux")
        app.page("Terminal")
        d.pause(5)
        app.choose_shell("Linux")
        path = f"{WORK}/linux.txt"
        terminal_line(run, f"cat /etc/alpine-release > {path}")
        found = run.phone.shell(f"cat {path}", check=False).strip()
        run.phone.remove(path)
        terminal_line(run, "exit")
        app.choose_shell("Android")
        terminal_line(run, "exit")
        app.page("Explore")
        app.go_phone("/storage/emulated/0")
        run.phone.remove(f"{WORK}/linux")
        if not re.fullmatch(r"\d+\.\d+\.\d+\S*", found):
            raise StepFailed("no shell runs in Linux")
    names = ("sftp", "smb", "webdav")
    with run.step("V-start", "The connections, a folder on each server, and the archives"):
        app.restart()
        ensure(run, *names)
        for name in names:
            server_folder(run, name)
        run.watch(*names)
        bench = Bench(run)
        prepare(run, bench)
        run.world.check("fixtures")
    with run.step("V2-smb", "A text file on SMB opens", alone=True):
        app.tab(2)
        app.open_connection(connection("smb"), run.servers["smb"])
        read_file(run, run.servers["smb"])
        close_file(run)
    for name in names:
        run.part(lambda name=name: full_round(run, name, f"{name}-release"), f"*-{name}-release")
    run.part(lambda: there_and_back(run, bench), "V4-create")
    run.part(lambda: from_a_locked_archive(run, bench), "V4-locked")
    run.part(lambda: on_a_server(run, bench, "webdav"), "B1-webdav-*")
    run.part(lambda: many_tiles(run), "V5")


def from_a_locked_archive(run, bench):
    app, arc = run.app, bench.arc
    server = run.servers["sftp"]
    with run.step("V4-locked", "Copy out of a ZIP with a password on SFTP") as notes:
        app.clear_jobs()
        put(run, "out/locked", {})
        bench.near.show("out/locked")
        app.tab(2)
        app.open_connection(connection("sftp"), server)
        app.enter(server.address, "arch")
        arc.open(f"{server.address}/arch/locked.zip", seconds=300)
        title = bench.copy_out(["f12.bin", "f16.bin"], "out/locked")
        arc.job_password("locked.zip", "test1234")
        line = app.finish(title)
        run.world.put("phone", "out/locked", {name: bench.small[name] for name in ("f12.bin", "f16.bin")})
        world_check_first(run, line, notes, 0, "copy out of locked.zip")


def there_and_back(run, bench, step="V4-create"):
    app, arc = run.app, bench.arc
    files = make_tree("unpack")
    with run.step(step, "Create a ZIP on the phone, and unpack it again") as notes:
        put(run, "zip/tree", files)
        app.clear_jobs()
        bench.near.show("zip")
        app.select(["tree/"])
        line = app.finish(arc.create("tree.zip"))
        now = run.phone.tree()
        if "zip/tree.zip" not in now:
            raise StepFailed("the job made no archive")
        run.world.expected["phone"]["zip/tree.zip"] = now["zip/tree.zip"]
        run.world.check("create an archive")
        notes.append(line)
        status(line)
        app.clear_jobs()
        line = app.finish(arc.extract("tree.zip", "again"))
        run.world.put("phone", "zip/again", {"tree": DIR, **{f"tree/{path}": value for path, value in hashes(files).items()}})
        run.world.check("unpack it")
        status(line)


def many_tiles(run):
    app, d = run.app, run.device
    with run.step("V5", "Scroll through 2,000 files in the grid; after a force-stop the tabs are there") as notes:
        put(run, "tiles", {f"tile{number:04}.txt": f"{number}\n".encode() for number in range(2000)})
        app.tab(2)
        app.open_connection(connection("sftp"), run.servers["sftp"])
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/tiles")
        d.wait("Details and actions for tile0000.txt", 60)
        grid = Grid(run)
        grid.show()                           # it may be on already: the app keeps the view
        grid.hand.fling(True, 20)
        tile = r"Details and actions for (tile\d{4}\.txt)"
        shown = [match[1] for match in d.until(lambda screen: screen.matching(tile), "files after the scrolling")]
        notes.append(f"scrolled to {shown[-1]}")
        if "tile0000.txt" in shown:
            raise StepFailed("the grid did not scroll")
        run.picture("release-grid", "A grid of file tiles after fast scrolling")
        run.phone.force_stop()
        app.start()
        app.tab(1)
        app.at(f"{SHOWN_WORK}/tiles", 60)
        if d.look().has("Switch to list view"):
            d.tap("Switch to list view")
        app.tab(2)
        app.at(run.servers["sftp"].address, 60)
        run.phone.remove(f"{WORK}/tiles")
        run.world.drop("phone", "tiles")
        run.world.check("scrolling")
