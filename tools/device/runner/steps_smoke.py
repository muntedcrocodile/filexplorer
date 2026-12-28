# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "smoke": a short test of the signed release build, right after a fresh installation.

Small files only, and the parts of the other sections where they fit. A failed part does not stop the others.
"""
import base64
import hashlib
import re
import time

from checks import Unclear, quote
from gestures import Grid
from painted import numbered
from phone import SHOWN_WORK, WORK
from steps_archives import Bench
from steps_connections import PASSWORD_SERVERS, close_file, connection, ensure, prepare_app, server_folder
from steps_dav_folders import ROUNDS, dav_folders
from steps_grid import kept_files
from steps_idle import idle
from steps_release import terminal_line, there_and_back
from steps_servers import edit
from steps_terminal import on_phone
from steps_thumbnails import loaded
from steps_transfers import KEPT, Side, answers_of, hashes, judge, put, transfer, world_check_first
from world import StepFailed

PICTURES = ("Harbour lights.jpg", "Coral waves.webp", "Soft confetti.gif", "Mountain portrait.jpg")   # in phone-test/thumbs on the server


def bytes_of(seed, size):
    return (hashlib.sha256(seed.encode()).digest() * (size // 32 + 1))[:size]


def small_tree(place):
    return {"a.txt": bytes_of(f"{place} a", 900), "b.bin": bytes_of(f"{place} b", 200_000), "empty.txt": b"", "café 雪.txt": bytes_of(f"{place} c", 1200),
            "sub": None, "sub/d.txt": bytes_of(f"{place} d", 700), "sub/none": None}


def installed(run):
    with run.step("SM-apk", "The installed APK is the given one, byte by byte", alone=True) as notes:
        told = (run.folder / "identity-auto.txt").read_text()
        value = lambda pattern: (found := re.search(rf"^{pattern}", told, re.M)) and found[1]
        there, wanted = value(r"installed base\.apk sha256: (\S+)"), value(r"apk sha256: (\S+)")
        version, code, debuggable = value(r"versionName=(\S+)"), value(r"versionCode=(\S+)"), value(r"debuggable: (\S+)")
        notes.append(f"version {version} ({code}), debuggable: {debuggable}, SHA-256 {there}")
        if not there or not wanted:
            raise Unclear("not compared: give the APK with --apk")
        if there != wanted or not re.fullmatch("[0-9a-f]{64}", there):
            raise StepFailed(f"another APK is installed; the given one has {wanted}")


def start(run):
    app = run.app
    with run.step("SM-start", "The app starts, gets all-files access, and after a force-stop starts again and lists a folder"):
        prepare_app(run)
        run.watch(*PASSWORD_SERVERS)
        put(run, "smoke/edit", {"note.txt": b"Before the change.\n"})
        run.phone.force_stop()
        app.start()
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/smoke/edit")
        run.device.wait("note.txt")


class Ends:
    """The phone, and one other place: a server, or another folder of the phone."""

    def __init__(self, run, name):
        self.run, self.name, self.server = run, name, name != "phone"
        self.near = Side(run, 1, "phone", SHOWN_WORK)
        self.far = Side(run, 2, name, f"{run.servers[name].address}/auto") if self.server else Side(run, 2, "phone", SHOWN_WORK)
        self.here, self.there = f"smoke/{name}", "smoke" if self.server else "smoke/phone/there"

    def step(self, act, what):
        return self.run.step(f"SM-{act}-{self.name}", what)

    def hash(self, side, path):
        """The SHA-256 now, read from the phone or from the server."""
        tree = self.run.phone.tree() if side.place == "phone" else self.run.server_tree(side.place)
        return tree.get(side.path(path))


def everything(run, name):
    """Move, move with Replace, copy with Replace, copy back, delete."""
    ends = Ends(run, name)
    world, near, far, here, there = run.world, ends.near, ends.far, ends.here, ends.there
    tree, new = small_tree(name), {"a.txt": bytes_of(f"{name} new", 1500)}
    with ends.step("folder", "Files on the phone" + (f", the connection to {name}, and a folder there" if ends.server else "")):
        if ends.server:
            ensure(run, name)
            server_folder(run, name)
        put(run, f"{here}/first", {"a.txt": bytes_of(f"{name} old", 1100), "m.bin": bytes_of(f"{name} moved", 100_000)})
        put(run, f"{here}/next", new | {"tree": None} | {f"tree/{path}": data for path, data in tree.items()})
        put(run, f"{here}/over", {"m.bin": bytes_of(f"{name} under", 90_000)})
        put(run, f"{here}/back", {})
        far.make(there)
        world.check("fixtures")

    with ends.step("move", f"Move two files to {name}") as notes:
        line = transfer(run, near, f"{here}/first", ["a.txt", "m.bin"], far, there, move=True)
        for file in ("a.txt", "m.bin"):
            world.put(far.place, far.path(there), {file: world.expected["phone"].pop(f"{here}/first/{file}")})
        world_check_first(run, line, notes, 0, "move")

    if name in ("phone", "sftp"):
        move_with_replace(run, ends)

    with ends.step("copy", f"Copy a folder and a file to {name}, the file with Replace") as notes:
        line = transfer(run, near, f"{here}/next", ["tree/", "a.txt"], far, there, answer=lambda path: ("Replace", False))
        only_asked(run, far.address(there), "a.txt")
        world.put(far.place, far.path(there), hashes(new))
        world.put(far.place, far.path(f"{there}/tree"), hashes(tree))
        world_check_first(run, line, notes, 0, "copy with Replace")

    with ends.step("back", f"Copy the folder back from {name}") as notes:
        line = transfer(run, far, there, ["tree/"], near, f"{here}/back")
        world.put("phone", f"{here}/back/tree", hashes(tree))
        world_check_first(run, line, notes, 0, "copy back")

    with ends.step("delete", f"Delete the folder on {name}, at the first try") as notes:
        run.app.clear_jobs()
        far.show(there)
        run.app.select(["tree/"])
        line = run.app.finish(run.app.delete(["tree"], far.address(there)))
        world.drop(far.place, far.path(f"{there}/tree"))
        if job_said := [] if line.startswith("Completed ·") else run.app.results():
            notes += [" ".join(each.split()) for each in job_said]
        world_check_first(run, line, notes, 0, "delete")


def only_asked(run, folder, name):
    """Before the files are compared: a file that was replaced without a question is a lost one, and stops the run."""
    given, _ = answers_of(run.app, folder)
    if given != {name: "Replace"}:
        raise StepFailed(f"the app asked about {', '.join(given) or 'nothing'}, not only about {name}")


def move_with_replace(run, ends):
    """The source goes on the phone, and stays on a server. The target has the source's contents in both cases."""
    world, near, far, source, folder = run.world, ends.near, ends.far, f"{ends.there}/m.bin", f"{ends.here}/over"
    target = f"{folder}/m.bin"
    with ends.step("replace", f"Move a file from {ends.name} with Replace: the target has its contents, and the source "
                              + ("stays, as the job says" if ends.server else "is gone")) as notes:
        value, old = ends.hash(far, source), ends.hash(near, target)
        notes.append(f"before: source {value}, target {old}")
        if not value or not old or value == old:
            raise Unclear("the two files are not there, or are the same")
        line = transfer(run, far, ends.there, ["m.bin"], near, folder, move=True, answer=lambda path: ("Replace", False))
        only_asked(run, near.address(folder), "m.bin")
        notes.append(f"after: source {ends.hash(far, source) or 'gone'}, target {ends.hash(near, target) or 'gone'}")
        world.put("phone", folder, {"m.bin": value})
        if not ends.server:
            world.drop("phone", source)
        world_check_first(run, line, notes, 0, "move with Replace")
        said = run.app.results()
        notes += [" ".join(each.split()) for each in said]
        if ends.server and not any(KEPT in each for each in said):
            raise StepFailed("the job does not say that the source was kept")


def editor(run):
    with run.step("SM-edit", "Open a text file, change it and save it") as notes:
        text = "Changed by the smoke test."
        run.app.tab(1)
        run.app.go_phone(f"{SHOWN_WORK}/smoke/edit")
        notes.append(edit(run, "note.txt", text) or "no message")
        now = run.phone.tree(f"{WORK}/smoke/edit").get("note.txt")
        right = [hashes({"": f"{text}{end}".encode()})[""] for end in ("", "\n")]      # the app may end the text with a line break
        run.world.put("phone", "smoke/edit", {"note.txt": now if now in right else right[0]})
        run.world.check("saving a text")
        close_file(run)


def terminal(run):
    with run.step("SM-terminal", "The terminal on the phone runs commands, and ends with exit") as notes:
        mark, shell = hashlib.sha256(str(time.time()).encode()).hexdigest()[:12], on_phone(run)
        run.app.tab(1)
        run.app.go_phone(f"{SHOWN_WORK}/smoke/edit")
        shell.open()
        told = shell.ask(f"echo {mark}; ls {WORK}/smoke/edit").split()
        if told != [mark, "note.txt"]:
            raise StepFailed(f"the commands wrote {told}")
        terminal_line(run, "exit")
        run.app.page("Explore")
        notes.append(run.helper("app-processes.sh", "after-exit", "app-only").splitlines()[-1])
        shell.open()                          # the tab keeps the shell that has ended, until somebody taps Restart
        run.device.wait("Shell exited with status 0")
        run.device.tap("Restart")
        run.device.pause(5)
        if shell.ask(f"echo {mark}") != mark:
            raise StepFailed("no new shell starts after Restart")
        run.app.page("Explore")


def thumbnails(run):
    app, tiles = run.app, Grid(run)
    with run.step("SM-grid", "The grid shows a thumbnail for each of 8 pictures: PNG, JPEG, WebP and GIF") as notes:
        files = numbered(8 - len(PICTURES))
        for name in PICTURES:
            files[name] = base64.b64decode(run.checker.ssh(f"base64 {quote(f'/check/ssh/phone-test/thumbs/{name}')}", again=True))
        put(run, "grid-smoke", files)
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/grid-smoke")
        tiles.show()
        if missing := set(files) - set(tiles.tiles()):
            raise StepFailed(f"no tile for {', '.join(sorted(missing))}")
        notes.append(loaded(run, "eight pictures", 0))
        run.picture("smoke-grid", "A grid with eight pictures", look="Grid: do all eight tiles show their own picture, the right way up?")
        shell = on_phone(run)
        shell.open()
        kept = kept_files(shell)
        notes.append(f"{len(kept)} thumbnails in the app's cache")
        if len(kept) < len(files):
            raise StepFailed(f"the app made only {len(kept)} thumbnails for {len(files)} pictures")
        terminal_line(run, "exit")
        app.page("Explore")
        tiles.show_list()
        run.world.check("the grid")


def smoke(run):
    installed(run)
    start(run)
    for name in ("phone", *PASSWORD_SERVERS):
        run.part(lambda name=name: everything(run, name), f"SM-*-{name}")
    run.part(lambda: there_and_back(run, Bench(run), "SM-zip"), "SM-zip")
    for part, step in ((editor, "SM-edit"), (terminal, "SM-terminal"), (thumbnails, "SM-grid")):
        run.part(lambda part=part: part(run), step)
    run.part(lambda: idle(run, ("folder", "rename")), "I-*")
    run.part(lambda: dav_folders(run, 2 if run.short else ROUNDS), "DF-*")
