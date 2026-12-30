# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "idle": changes on WebDAV after a pause in which the server may have closed the connection.

Apache closes a connection after 5 idle seconds. A change that the app sends over it after that fails, unless
the app notices. So each kind of change is made about 6 and about 9 seconds after the app's last request.
"""
import re

from checks import Unclear
from editor import open_text, save_question, words, write
from phone import SHOWN_WORK, WORK
from screen import Node, ScreenError
from steps_connections import connection, ensure
from steps_transfers import Side, hashes, judge, put
from world import FilesLost, StepFailed

LEAST, MOST = 5.5, 9.8    # seconds; a try counts only when the whole pause surely lies between them
FRESH = 12                # after so long the app itself no longer uses the old connection
KINDS = ("folder", "upload", "rename", "delete", "replace", "move", "save")
PAUSES, TRIES = (6, 9), (1, 2)
TAP = re.compile(r"^\d\d-\d\d \d\d:(\d\d):(\d\d\.\d+) .*\binput_interaction: Interaction with: ", re.M)


class Pause:
    """Waits between the app's last request and the last tap, and tells how long that was, as (at least, at most)."""

    def __init__(self, run, seconds, notes):
        self.run, self.d, self.seconds, self.notes = run, run.device, seconds, notes
        self.reached, self.request = None, None
        before = self.d.clock()
        text = run.phone.shell("date +%s.%N").strip()
        self.unsure = (self.d.clock() - before) / 2
        self.offset = float(text) - before - self.unsure      # the phone's clock, and how exactly it is known

    def mark(self):
        """The app's last request was after the last press, and before the look that showed its result."""
        self.request = (self.d.pressed, self.d.looked)

    def final(self, label, which=None, below=0):
        """The last tap on the button [label], or on the button itself, at the right moment. No look comes before it, because a look takes long."""
        d = self.d
        if self.request is None:
            self.mark()
        node = label if isinstance(label, Node) else d.last and d.last.find(label, which, below)
        if not node or not node.enabled:
            raise ScreenError(f"{label!r} cannot be tapped")
        first, last = self.request
        start = last + LEAST + 0.2 if self.seconds < 8 else first + MOST - 0.2 - d.took
        d.pause(max(0, start - d.clock()))
        d.press_at(*node.middle)
        begin, end = self.exact() or (d.pressed, d.pressed + d.took)
        self.reached = (begin - last, end - first)
        self.notes.append(f"pause {self.reached[0]:.1f} to {self.reached[1]:.1f} s")

    def exact(self):
        """The time of the tap in the phone's own log, if it is there."""
        log = self.run.folder / f"logcat-{self.run.section}.log"
        start, end = self.d.pressed, self.d.pressed + self.d.took
        for match in reversed(list(TAP.finditer(log.read_text(errors="replace")[-200_000:] if log.exists() else ""))):
            at = seconds_near(start + self.offset, int(match[1]) * 60 + float(match[2])) - self.offset
            if start - self.unsure <= at <= end + self.unsure:
                return max(start, at - self.unsure), min(end, at + self.unsure)
            if at < start:
                break
        return None

    @property
    def right(self):
        return self.reached is not None and LEAST <= self.reached[0] and self.reached[1] <= MOST


def seconds_near(now, clock):
    """The time nearest to [now] at which a clock shows [clock] seconds past the hour, in any time zone."""
    return now + (clock - now + 450) % 900 - 450


def name_of(kind, seconds, number):
    return f"{kind}-{seconds}-{number}" + ("" if kind == "folder" else ".txt")


def content(where, name):
    return f"{where} {name}\n".encode() * 50


# Every change gets (run, far, name, pause). It does all of it, and tells the world what the files must be.

def refused_first(run, label, field, taken, name, pause):
    """In a question for a name: first a name that is taken, which the server refuses. Then only the name and one tap are left."""
    d = run.device
    d.fill(field, taken)
    before = words(d.look())
    d.pause(FRESH)
    d.tap(label, which=-1)
    d.until(lambda screen: screen.has(field) and words(screen) - before and not screen.containing("Working…"), "the server to refuse the name", 60)
    pause.mark()
    if said := [word for word in words(d.last) - before if "failed while working" in word]:
        raise StepFailed(f"even after {FRESH} s: {said[0]}")
    # The keyboard comes back after the refusal and moves the question. A tap beside it would close it.
    node = d.steady(lambda screen: screen.field(field), f"the field {field!r}")
    d.run("fill", f"@{node.ref}", name)
    d.hide_keyboard()
    screen = d.look()
    if not any(name in word for word in screen.field(field).words):
        raise ScreenError(f"{name!r} is not in the field {field!r}")
    before = words(screen)
    pause.final(label, which=-1)
    d.until(lambda screen: not screen.has(field) or words(screen) - before and not screen.containing("Working…"), "an answer", 60)
    if d.last.has(field):
        raise StepFailed("the app says: " + " / ".join(sorted(words(d.last) - before)))


def folder(run, far, name, pause):
    d = run.device
    far.show("idle")
    d.tap("New file or folder")
    d.set_check("Folder", True)
    refused_first(run, "Create", "Name", "taken", name, pause)
    run.world.put(far.place, f"idle/{name}", {})


def rename(run, far, name, pause):
    d = run.device
    far.show("idle")
    run.app.select([name])
    d.tap("More", which=-1)
    d.tap("Rename…")
    refused_first(run, "Rename", "New name", "taken.txt", f"new-{name}", pause)
    run.world.expected[far.place][f"idle/new-{name}"] = run.world.expected[far.place].pop(f"idle/{name}")


def job(run, title, notes, answer=None):
    line = run.app.finish(title, answer)
    if not line.startswith("Completed") or "failed" in line or "problems" in line:
        raise StepFailed(f"{line}; {' / '.join(run.app.results())}")
    judge(line, notes)


def delete(run, far, name, pause):
    run.app.clear_jobs()
    far.show("idle")
    run.app.select([name])
    job(run, run.app.delete([name], far.address("idle"), final=pause.final), pause.notes)
    run.world.drop(far.place, f"idle/{name}")


def send(run, far, name, pause, move=False, final=None):
    app = run.app
    app.clear_jobs()
    far.show("idle")
    Side(run, 1, "phone", SHOWN_WORK).show("idle-here")
    app.select([name])

    def go():
        app.tab_at(far.address("idle"))
        app.refresh()              # so that the last request to the server is surely this one
        pause.mark()
    return app.transfer([name], far.address("idle"), move, final=final or pause.final, go=go)


def upload(run, far, name, pause, move=False):
    title = send(run, far, name, pause, move)
    job(run, title, pause.notes)
    run.world.expected[far.place][f"idle/{name}"] = run.world.expected["phone"][f"idle-here/{name}"]
    if move:
        run.world.drop("phone", f"idle-here/{name}")


def later(run):
    """A last tap that is of no interest: it waits until the app no longer uses the old connection."""
    def final(button):
        run.device.pause(FRESH)
        run.device.press_at(*button.middle)
    return final


def replace(run, far, name, pause):
    app, d = run.app, run.device
    path, old = f"idle/{name}", run.world.expected[far.place][f"idle/{name}"]
    title = send(run, far, name, pause, final=later(run))
    d.until(lambda screen: screen.matching(rf'"{re.escape(name)}" already exists'), "the question about the existing file", 60)
    pause.mark()
    app.asked.append((far.address(path), "Replace", False))
    pause.final("Replace", which=-1)
    try:
        job(run, title, pause.notes)
    except (StepFailed, ScreenError) as problem:
        old_file_kept(run, far, path, old, problem)
        raise
    run.world.expected[far.place][path] = run.world.expected["phone"][f"idle-here/{name}"]


def old_file_kept(run, far, path, old, problem):
    """After a failed Replace: the old file is under its name, or under a name that the job's result gives."""
    now = run.server_tree(far.place)
    if now.get(path) == old:
        return
    named = [other for other, value in now.items() if value == old and other.rpartition("/")[2] in str(problem)]
    if not named:
        raise FilesLost(f"{problem}; the old {path} is not under its name, and the job's result names no place where it is")


def save(run, far, name, pause):
    d, text = run.device, f"changed after a pause, {name}"
    far.show("idle")
    open_text(run, name)
    editor = words(d.look())      # what the editor shows of an unchanged text, as after saving
    write(d, text)
    editor |= words(d.look())     # and of a changed one; the question hides a part of both
    d.pause(FRESH)
    d.tap("Save")
    question = save_question(name)
    d.until(lambda screen: screen.has(question) or any(word.startswith("Saved ") for word in words(screen)), "the question before saving", 60)
    if not d.last.has(question):
        raise Unclear("the app saved without a question, so there was no last tap to wait with")
    pause.mark()
    before = editor | words(d.last)
    pause.final("Save", which=-1)
    d.pause(5)
    if said := [word for word in words(d.look()) - before if "Saved" not in word and text not in word]:
        raise StepFailed("the app says: " + " / ".join(sorted(said)))
    d.tap("Close")
    d.wait("Refresh")
    run.world.expected[far.place].update({f"idle/{name}": hashes({"": text.encode()})[""]})


ACTS = {"folder": folder, "upload": upload, "rename": rename, "delete": delete, "replace": replace,
        "move": lambda *all_of_it: upload(*all_of_it, move=True), "save": save}
WHAT = {"folder": "a new folder", "upload": "an upload", "rename": "a new name", "delete": "deleting a file", "replace": "Replace",
        "move": "a move to the server", "save": "saving in the editor"}


def change(run, far, kind, seconds):
    with run.step(f"I-{kind}-{seconds}", f"WebDAV, {WHAT[kind]} about {seconds} s after the last request: done once, and no error") as notes:
        for number in TRIES:
            pause = Pause(run, seconds, notes)
            ACTS[kind](run, far, name_of(kind, seconds, number), pause)
            if kind == "save":
                # The app may end the text with a line break of its own.
                accept_line_break(run, far, f"idle/{name_of(kind, seconds, number)}")
            run.world.check(f"{WHAT[kind]} after a pause")
            if said := [node.label for node in run.device.look().containing("failed while working")]:
                raise StepFailed(f"the change was made, but the app says: {said[0]}")
            if pause.right:
                return
        raise Unclear(f"the last tap did not come between {LEAST} and {MOST} s after the last request, in {len(TRIES)} tries")


def accept_line_break(run, far, path):
    name = path.rpartition("/")[2]
    with_break = hashes({"": f"changed after a pause, {name}\n".encode()})[""]
    if run.server_tree(far.place).get(path) == with_break:
        run.world.expected[far.place][path] = with_break


def idle(run, kinds=KINDS):
    app, d, server = run.app, run.device, run.servers["webdav"]
    far = Side(run, 2, "webdav", f"{server.address}/auto")
    names = {kind: [name_of(kind, seconds, number) for seconds in PAUSES for number in TRIES] if kind in kinds else [] for kind in KINDS}
    with run.step("I-start", "Files on the phone and on WebDAV, made with long pauses"):
        ensure(run, "webdav")
        run.phone.make_folder(WORK)
        app.tab(2)
        app.open_connection(connection("webdav"), server)
        if not run.checker.exists(server, "auto"):
            d.tap("New file or folder")
            d.set_check("Folder", True)
            d.fill("Name", "auto")
            d.pause(FRESH)
            d.tap("Create")
            d.gone("Create")
            d.wait("auto/")
        run.watch("webdav")
        there = {"taken": None, "taken.txt": b"taken\n"} | {name: content("old", name) for kind in ("rename", "delete", "replace", "save") for name in names[kind]}
        put(run, "idle-up/idle", there)
        put(run, "idle-here", {name: content("new", name) for kind in ("upload", "replace", "move") for name in names[kind]})
        app.clear_jobs()
        far.show_on_server_root()
        Side(run, 1, "phone", SHOWN_WORK).show("idle-up")
        app.select(["idle/"])
        line = app.finish(app.transfer(["idle/"], far.base, final=later(run)))
        run.world.put("webdav", "idle", hashes(there))
        run.world.check("fixtures")
        judge(line, [])
    for kind in kinds:
        for seconds in PAUSES:
            run.part(lambda kind=kind, seconds=seconds: change(run, far, kind, seconds), f"I-{kind}-{seconds}")
