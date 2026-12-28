# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "grid-servers": thumbnails from servers wait for copies, never ask or sign in again and again, and go with their connection."""
import re
from contextlib import contextmanager, suppress
from datetime import datetime, timezone

from checks import Unclear
from gestures import Grid
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_connections import add, connection, ensure, open_first_time
from steps_grid import clear_kept, kept_files
from steps_terminal import on_phone
from steps_thumbnails import loaded, status_line
from steps_transfers import Side, judge, put
from world import StepFailed

FLINGS = 20               # seconds of fast scrolling with a password that is wrong
QUESTION = re.compile(r"Password for .*|Sign in|Trust and connect|Connection failed.*")
REMEMBER = "Remember password and key on this device (encrypted)"
PICTURES = {"sftp": "pics200", "webdav": "thumbs"}


def loading(screen):
    found = re.search(r"(\d+) thumbnails? loading", status_line(screen))
    return int(found[1]) if found else 0


def folder(run, name, inside):
    """The folder [inside] on a server, in the second tab, as a grid."""
    app, server = run.app, run.servers[name]
    app.tab(2)
    app.open_connection(connection(name), server)
    app.enter(server.address, inside)


def unfinished(screen):
    """The number at Jobs in the bottom bar. Paused jobs count too."""
    return max((int(match[1]) for match in screen.matching(r"Jobs (\d+)")), default=0)


def wait_for_a_copy(run, grid):
    app, d = run.app, run.device
    with run.step("R1", "Thumbnails from a server wait while a copy from it runs, and load afterwards") as notes:
        clear_kept(run)
        app.clear_jobs()
        put(run, "wait", {})
        others = unfinished(d.look())
        Side(run, 1, "phone", SHOWN_WORK).show("wait")
        folder(run, "sftp", "stall-src")
        app.select(["big.bin"])
        title = app.transfer(["big.bin"], f"{SHOWN_WORK}/wait")
        app.tab(2)
        app.climb(run.servers["sftp"].address)
        app.enter(run.servers["sftp"].address, "pics200")
        grid.show()
        seen, end = [], d.clock() + 60
        while d.clock() < end:
            screen = d.look()
            if unfinished(screen) <= others:
                break
            seen.append(loading(screen))
            d.pause(1)
        notes.append(f"thumbnails still loading, at {len(seen)} looks during the copy: {' '.join(map(str, seen))}")
        if len(seen) < 2:
            raise Unclear("the copy was over too soon")
        if not max(seen):
            raise StepFailed("no thumbnail waited for the copy")
        after = seen[seen.index(max(seen)):]           # the first looks may come before every tile is there
        if min(after) < max(after):
            raise StepFailed("thumbnails were loaded while the copy ran")
        judge(app.finish(title), notes)
        value = run.checker.ssh("sha256sum /check/ssh/phone-test/stall-src/big.bin", again=True).split()[0]
        run.world.put("phone", "wait", {"big.bin": value})
        run.world.check("the copy")
        app.page("Explore")
        notes.append(loaded(run, "after the copy", 0, 180))
    with run.step("R1-fast", "Fast scrolling on the server: every tile has its picture (the picture is for a person)") as notes:
        for down in (True, True, False):
            grid.hand.fling(down, 4)
        notes.append(loaded(run, "after fast scrolling", 0, 180))
        run.picture("grid-server-fast", "Pictures from a server after fast scrolling",
                    look="Grid of p001.jpg and so on: the same seven pictures come again and again in the same order, so p001, p008 and p015 are equal. "
                         "Does every tile follow this? No tile is empty")


# Signing in

def now():
    return datetime.now(timezone.utc).strftime("%H:%M:%S")


@contextmanager
def calm(run):
    """A question may cover the page at any moment here. Then it is the reason, not what could not be tapped."""
    try:
        yield
    except ScreenError:
        if asked := questions(run.device.look()):
            raise StepFailed(f"thumbnails led to a question: {asked}") from None
        raise


def questions(screen):
    return ", ".join(sorted({node.label for node in screen.nodes if QUESTION.fullmatch(node.label)}))


def nothing_asked(run, grid, what, expected):
    """Scroll fast for a while. No question may come. The server's log tells how many sign-ins failed."""
    d = run.device
    start, begin = now(), d.clock()
    asked = ""
    while d.clock() - begin < FLINGS:
        for down in (True, False):
            grid.hand.fling(down, 2)
        asked = asked or questions(d.look())
    run.report.fact(f"Failed sign-ins, {what}", f"count them in the server's log from {start} to {now()} UTC: exactly {expected} expected")
    if asked:
        raise StepFailed(f"thumbnails led to a question: {asked}")


def wrong_password(run, grid, name):
    app, d, right = run.app, run.device, run.app.secrets["password"]
    with run.step(f"R2-{name}", f"A wrong saved password on {name}, with the folder open: no question comes from thumbnails (count the failed sign-ins in the server's log)"):
        folder(run, name, PICTURES[name])
        grid.show()
        loaded(run, "with the right password", 0, 180)

        def password(text):
            d.fill("Password", text, secret=True)
            d.set_check(REMEMBER, True)

        def put_back():
            if d.look().has("Cancel"):          # a question that should not be there
                d.tap("Cancel", which=0)
            app.edit_connection(connection(name), lambda: password(right))
            app.to_files()
        app.edit_connection(connection(name), lambda: password("wrong-on-purpose"))
        try:
            with calm(run):
                app.to_files()
                clear_kept(run)
                app.page("Explore")
                d.wait("Switch to list view")
                nothing_asked(run, grid, f"wrong saved password on {name}", "one")
        except StepFailed:
            with suppress(ScreenError):
                put_back()
            raise
        put_back()
        app.tab(2)
        app.refresh()
        loaded(run, "with the right password again", 0, 180)


def nothing_saved(run, grid):
    """The folder itself asks once after a start. Once that is cancelled, nothing else may ask."""
    app, d, name, server = run.app, run.device, connection("asks"), run.servers["sftp"]
    with run.step("R2-unsaved", "Without a saved password, after a relaunch: one question from the folder, and none from thumbnails") as notes:
        app.connections()
        add(run, "asks", server)
        app.to_files()
        app.tab(2)
        open_first_time(run, "asks", server)
        app.enter(server.address, "pics200")
        grid.show()

        def forget():
            d.fill("Password", app.secrets["password"], secret=True)
            d.set_check(REMEMBER, False)
        app.edit_connection(name, forget)
        app.start(relaunch=True, asks=r"Password for .*")
        d.pause(1)
        d.tap("Cancel")
        d.pause(1)
        nothing_asked(run, grid, "no saved password", "none")
        notes.append("the folder asked once, and was cancelled")
        app.tab(2)
        app.go_phone(SHOWN_WORK)
        app.connections()
        app.delete_connection(name)
        app.to_files()


def forgotten_key(run, grid):
    app, d, server = run.app, run.device, run.servers["sftp"]
    with run.step("R2-key", "After \"Forget this server key\": no question from thumbnails, and one from Refresh"):
        folder(run, "sftp", "pics200")
        grid.show()

        def forget():
            d.seek("Forget this server key")
            d.tap("Forget this server key")
            app.trusted.discard(connection("sftp"))
        app.edit_connection(connection("sftp"), forget)
        with calm(run):
            app.to_files()
            clear_kept(run)
            app.page("Explore")
            nothing_asked(run, grid, "server key forgotten", "none")
        app.fingerprints = run.checker.fingerprints(server.port)
        app.refresh()
        d.until(lambda screen: screen.has("Trust and connect"), "the question about the server's key", 30)
        d.pause(1)
        if not any(d.last.containing(each) for each in app.fingerprints):
            raise StepFailed("the fingerprint on the screen is not the server's")
        d.tap("Trust and connect")
        d.gone("Trust and connect")
        loaded(run, "with the key trusted again", 0, 180)


# Thumbnails go with their connection

def gone_with_it(run, grid):
    app, d, shell = run.app, run.device, on_phone(run)
    places = {}

    def scopes():
        app.tab(1)
        shell.open()
        found = {path.partition("/")[0] for path in kept_files(shell)}
        app.page("Explore")
        return found

    def check(name, what):
        left = scopes()
        if places[name] in left:
            raise StepFailed(f"{what}: the thumbnails are still there")
        if lost := [other for other in places if other != name and places[other] not in left]:
            raise StepFailed(f"{what}: the thumbnails of {', '.join(lost)} are gone too")
        places.pop(name)
    with run.step("R3-start", "Three connections with kept thumbnails, each in a folder of its own"):
        clear_kept(run)
        app.tab(1)
        app.go_phone(SHOWN_WORK)
        for name in ("sftp", "smb", "webdav"):
            before = set(places.values()) | scopes()
            folder(run, name, "thumbs")
            grid.show()
            loaded(run, f"pictures on {name}", 0, 180)
            new = scopes() - before
            if len(new) != 1:
                raise Unclear(f"{len(new)} new folders with thumbnails after opening {name}")
            places[name] = new.pop()
        app.tab(2)
        grid.show_list()
        app.go_phone(SHOWN_WORK)
    with run.step("R3-user", "Another user name for a connection removes its thumbnails"):
        app.edit_connection(connection("sftp"), lambda: d.fill("User name", "another"))
        app.to_files()
        check("sftp", "another user name")
    with run.step("R3-delete", "Deleting a connection removes its thumbnails"):
        app.connections()
        app.delete_connection(connection("smb"))
        app.to_files()
        check("smb", "a deleted connection")
    with run.step("R3-stop", "Deleting a connection with a force-stop straight after it removes them too"):
        app.connections()
        app.delete_connection(connection("webdav"))
        run.phone.force_stop()
        app.start()
        d.pause(5)
        check("webdav", "deleted, then a force-stop")
    with run.step("R3-end", "The connection with the changed name is gone too; other sections make their own again"):
        app.connections()
        app.delete_connection(connection("sftp"))
        app.to_files()


def grid_servers(run):
    grid = Grid(run)
    with run.step("R-start", "The connections"):
        ensure(run, "sftp", "smb", "webdav")
        run.phone.make_folder(WORK)
        run.watch()
        run.app.two_tabs()
    run.part(lambda: wait_for_a_copy(run, grid), "R1", "R1-fast")
    for name in PICTURES:
        run.part(lambda name=name: wrong_password(run, grid, name), f"R2-{name}")
    run.part(lambda: nothing_saved(run, grid), "R2-unsaved")
    run.part(lambda: forgotten_key(run, grid), "R2-key")
    try:
        run.part(lambda: gone_with_it(run, grid), "R3-*")
    finally:
        run.connected -= {"sftp", "smb", "webdav"}
    with run.step("R-files", "No file changed"):
        run.world.check("the grid over the servers")
