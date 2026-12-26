# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "folders": folders that cannot be listed, error texts, and files that Android hides from the app."""
import re
from contextlib import contextmanager

from checks import Unclear, quote
from datacopy import type_command
from editor import settled_words, words
from phone import SHOWN_WORK, WORK
from steps_archives import SFTP_HOME, server_write
from steps_connections import add, connection, ensure
from steps_transfers import Side, hashes, put
from world import FilesLost, StepFailed

EMPTY = "Empty folder"
SWITCH = "Allow access to manage all files"
GRANTED, NOT_GRANTED = "Manage all-files access", "Grant all-files access"
HOME = "/data/user/0/{}/files/home"
HIDDEN = {"a.jpg": b"picture a", "b.txt": b"text b", "sub/c.pdf": b"document c", "sub": None}


# Android's permission for all files

def access(run, on):
    """Turn the permission on or off on Android's own page. Android may end the app when it is taken away."""
    app, d = run.app, run.device
    app.restart()
    app.locations()
    d.seek(re.compile(f"{GRANTED}|{NOT_GRANTED}"))
    if d.look().has(GRANTED) != on:
        d.tap(NOT_GRANTED if on else GRANTED, leaves=True)
        d.wait(SWITCH)
        d.tap(SWITCH, leaves=True)
        d.until(lambda screen: bool(screen.control(screen.find(SWITCH)).checked) == on, "the switch to change", 5)
        app.restart()
        app.locations()
        d.seek(GRANTED if on else NOT_GRANTED)
    app.restart()


@contextmanager
def without_access(run):
    """The old state goes into the evidence, for the case that the runner itself is killed. It comes back in any case."""
    state = lambda: run.phone.shell(f"appops get {run.phone.package} MANAGE_EXTERNAL_STORAGE", check=False).strip()
    before = state()
    with (run.folder / "settings-before.txt").open("a") as kept:
        kept.write(f"all-files access {before}\n")
    access(run, False)
    try:
        yield
    finally:
        access(run, True)
        run.report.fact("All-files access of the app", f"before: {before}; at the end: {state()}")


def says(run, *wanted, seconds=30):
    """Wait for these texts in the list, which must not say that the folder is empty."""
    d = run.device
    screen = d.until(lambda screen: (screen.has(EMPTY) or all(screen.has(each) for each in wanted)) and screen, f"{' and '.join(wanted)}", seconds)
    if screen.has(EMPTY):
        raise StepFailed("the app says that the folder is empty")


def said(d, before):
    """The app's new words, without the addresses."""
    return " / ".join(part for part in settled_words(d, before).split(" / ") if not part.startswith(("Location ", "Parent folder ")))


def not_listed(run):
    app, d = run.app, run.device
    with run.step("C7-empty", "Only a folder without files is called an empty folder"):
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/folders/nothing")
        d.wait(EMPTY)
    with run.step("C7-server", "A folder on a server that may not be listed gives a reason and Retry, and Retry lists it later") as notes:
        server_write(run, "auto/folders/closed/inside.txt", b"inside\n")
        place = quote(f"{SFTP_HOME}/auto/folders/closed")
        run.checker.ssh(f"chmod 000 {place}")
        try:
            Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto").show("folders")
            before = words(d.look())
            d.tap("closed/")
            says(run, "Retry")
            text = said(d, before)
            notes.append(text)
            run.words("a folder on a server that may not be listed", text, "folders-closed")
        finally:
            run.checker.ssh(f"chmod 755 {place}")
        d.tap("Retry")
        d.wait("inside.txt")


def error_texts(run):
    app, d, sftp = run.app, run.device, run.servers["sftp"]
    base = f"{SFTP_HOME}/auto/folders"

    def after(act, what, picture):
        before = words(d.look())
        act()
        text = said(d, before)
        if not text:
            raise StepFailed(f"{what}: the app says nothing")
        run.words(what, text, picture)
        return text
    with run.step("Q3-files", "A file that may not be read, and a link to nothing, on a server: the exact words") as notes:
        server_write(run, "auto/folders/texts/secret.txt", b"secret\n")
        run.checker.ssh(f"chmod 000 {quote(base)}/texts/secret.txt; ln -sfn nowhere.txt {quote(base)}/texts/broken-link.txt")
        try:
            for name, what in (("secret.txt", "a file that may not be read"), ("broken-link.txt", "a link to a file that does not exist")):
                Side(run, 2, "sftp", f"{sftp.address}/auto").show("folders/texts")
                d.seek(name)
                notes.append(after(lambda name=name: d.tap(name), what, f"folders-{name.partition('.')[0]}"))
                app.restart()
        finally:
            run.checker.ssh(f"chmod 644 {quote(base)}/texts/secret.txt")
    with run.step("Q3-gone", "A folder that was deleted meanwhile: the exact words, and a way to the folder above") as notes:
        put(run, "folders/gone", {"x.txt": b"x\n"})
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/folders/gone")
        run.phone.remove(f"{WORK}/folders/gone")
        run.world.drop("phone", "folders/gone")
        notes.append(after(lambda: d.tap("Refresh"), "a folder that no longer exists", "folders-gone"))
        says(run, "Go to parent")
        d.tap("Go to parent")
        app.at(f"{SHOWN_WORK}/folders")
        run.world.check("the deleted folder")
    with run.step("Q3-password", "A wrong password: the exact words, after one attempt") as notes:
        name, right = connection("wrong"), app.secrets
        app.connections()
        if d.look().has(f"Delete {name}"):
            app.delete_connection(name)
        app.secrets = {**right, "password": "wrong-on-purpose"}
        try:
            add(run, "wrong", sftp)
        finally:
            app.secrets = right
        app.fingerprints = run.checker.fingerprints(sftp.port)
        d.seek(f"Edit {name}")
        d.tap(name)
        d.wait("Trust and connect", 30)
        if not any(d.last.containing(each) for each in app.fingerprints):
            raise StepFailed("the fingerprint on the screen is not the server's")
        d.pause(1)
        before = words(d.last)
        d.tap("Trust and connect")
        d.until(lambda screen: any(screen.has(each) for each in ("Sign in", "Dismiss", "Retry")), "the answer to the wrong password", 60)
        text = " / ".join(sorted(words(d.last) - before))
        notes.append(text)
        run.words("a wrong password", text, "folders-password")
        app.restart()
        app.connections()
        app.delete_connection(name)
        d.back()
        app.file_list()


# Files that Android hides

def hidden_files(run):
    """Four jobs on folders with files of another app, while this app may not see them. No original may disappear."""
    app, d, phone = run.app, run.device, run.phone
    home, shown = HOME.format(phone.package), f"{SHOWN_WORK}/hidden"
    wanted = {path: value for path, value in hashes(HIDDEN).items() if HIDDEN[path] is not None}
    jobs = (("auto-copy", "home", False), ("auto-zip", None, False), ("auto-move", "shared", True), ("auto-home", "home", True))
    with run.step("F", "Without all-files access: copy, archive and move folders with files that Android hides. Every original is still somewhere") as notes:
        run.world = None                    # files go to the app's home, where the comparison does not look
        for name, _, _ in jobs:
            phone.put(f"{WORK}/hidden/{name}", HIDDEN)
        phone.make_folder(f"{WORK}/hidden/target")
        for path in ("hidden/auto-copy", "hidden/target"):
            if not phone.exists(f"{WORK}/{path}"):
                raise Unclear("the files for the test are not there")
        with without_access(run):
            for name, goal, move in jobs:
                notes.append(f"{name}: {one_hidden(run, name, goal, move, home, shown)}")
                app.restart()
        listing, done = f"{WORK}/hidden/home.txt", f"{WORK}/hidden/home-done.txt"
        app.tab(1)
        app.go_phone(shown)
        app.page("Terminal")
        d.pause(5)
        type_command(run, f"cd ~ && {{ find auto-copy auto-home -type f -exec sha256sum {{}} \\; > {listing} 2>/dev/null; rm -rf auto-copy auto-home; }}; cd ~; echo done > {done}", done, 60)
        app.page("Explore")
        at_home = {path: value for value, _, path in (line.partition("  ") for line in phone.shell(f"cat {quote(listing)}", check=False).splitlines())}
        now = phone.tree(f"{WORK}/hidden")
        gone, left_out = [], []
        for name, goal, _ in jobs:
            for path, value in wanted.items():
                there = now.get(f"{name}/{path}") == value
                arrived = goal == "shared" and now.get(f"target/{name}/{path}") == value or goal == "home" and at_home.get(f"{name}/{path}") == value
                if not there and not arrived:
                    gone.append(f"{name}/{path}")
                if goal and not arrived:
                    left_out.append(f"{name}/{path}")
        notes.append(f"not brought to the destination: {', '.join(left_out) or 'none'}")
        if gone:
            raise FilesLost(f"gone from the source without a copy at the destination: {', '.join(gone)}")
        phone.remove(f"{WORK}/hidden")
        run.watch()


def one_hidden(run, name, goal, move, home, shown):
    """Start one job on the folder [name], and give what the app says about it."""
    app, d = run.app, run.device
    app.clear_jobs()
    if goal:
        app.tab(2)
        app.go_phone(home if goal == "home" else f"{shown}/target")
    app.tab(1)
    app.go_phone(shown)
    if not d.look().has(f"{name}/"):
        return "the app does not show the folder"
    app.select([f"{name}/"])
    if goal:
        title = app.transfer([f"{name}/"], home if goal == "home" else f"{shown}/target", move)
    else:
        d.tap("More", which=-1)
        d.tap("Create archive…")
        d.wait("Create")
        d.fill("File name", "hidden.zip")
        d.tap("Create")
        d.gone("Create")
        app.allow_notifications()
        title = app.start_of("Create archive hidden.zip")
    line = app.finish(title)
    return f"{line} ({'; '.join(app.results())})" if d.look().matching(r"Tap for \d+ item results?") else line


def folders(run):
    with run.step("C7-start", "Folders on the phone, and a connection"):
        ensure(run, "sftp")
        run.phone.make_folder(WORK)
        run.watch()
        put(run, "folders/nothing", {})
        run.world.check("fixtures")
    run.part(lambda: not_listed(run))
    run.part(lambda: error_texts(run))
    run.part(lambda: no_access(run))
    run.part(lambda: hidden_files(run))


def no_access(run):
    app = run.app
    with run.step("C7-access", "Without all-files access a folder with hidden files is not called empty, and the page offers the permission"):
        put(run, "folders/full", {"b.txt": b"text\n"})
        with without_access(run):
            app.tab(1)
            app.go_phone(f"{SHOWN_WORK}/folders/full")
            says(run, "Nothing is visible without all-files access.", "Grant")
            run.picture("folders-no-access", "A folder without visible files, with the note that all-files access is off and a button to grant it")
        run.world.check("the time without all-files access")
