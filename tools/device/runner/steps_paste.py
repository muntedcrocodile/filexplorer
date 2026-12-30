# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "paste": what happens between Copy or Cut and Paste, and with document folders.

The runner changes the noted files itself, over adb. A file "with the same size and time" is another file that was
put in the place of the first one, so only its identity in the file system tells them apart.
"""
import re

from app import CHECKED, WAITING
from checks import Unclear, quote
from phone import SHOWN_WORK, WORK
from steps_archives import add_folder, remove_folder
from steps_connections import ensure, server_folder
from steps_transfers import BIG, Side, hashes, in_the_middle, judge, make_tree, moving, only_new, put, stays_empty
from world import FilesLost, StepFailed

KEEP_TIMES = "Keep modification times where supported"
CHANGED, GONE = "Changed since {}. The present version is pasted.", "No longer exists. It is left out."


def note_of(run, change):
    """Tell the world of a [change] that the runner itself makes, so that it does not count as a lost file."""
    world = run.world
    change(world.expected["phone"])
    change(world.actual["phone"])


def edit(run, path, data):
    """Other contents, with another size and time."""
    folder, _, name = path.rpartition("/")
    run.phone.put(f"{WORK}/{folder}", {name: data}, when=1_650_000_000)
    note_of(run, lambda tree: tree.update({path: hashes({name: data})[name]}))


def swap(run, path, data):
    """Another file under the same name, with the same size and time."""
    place, other = f"{WORK}/{path}", f"{WORK}/{path}.new"
    folder, _, name = path.rpartition("/")
    before = stat(run, place)
    run.phone.put(f"{WORK}/{folder}", {f"{name}.new": data})
    run.phone.shell(f"touch -r {quote(place)} {quote(other)} && mv -f {quote(other)} {quote(place)}")
    after = stat(run, place)
    if before[1:] != after[1:] or before[0] == after[0]:
        raise Unclear("the phone did not put another file with the same size and time there")
    note_of(run, lambda tree: tree.update({path: hashes({name: data})[name]}))


def delete(run, path):
    run.phone.remove(f"{WORK}/{path}")
    note_of(run, lambda tree: tree.pop(path, None))


def stat(run, path):
    """(number in the file system, size, time) of a file on the phone."""
    return tuple(run.phone.shell(f"stat -c '%i %s %Y' {quote(path)}").split())


def notes_in(screen, names):
    """{name: what the question at Paste says about it}. Each note is below its name."""
    rows = sorted((node.box[1], node.label) for node in screen.nodes if node.kind == "text" and node.label)
    found, name = {}, None
    for _, label in rows:
        if label in names:
            name = label
        elif name and re.match(r"No longer exists|Changed since", label):
            found[name] = label
    return found


def waits(screen):
    """Whether items wait to be pasted."""
    return bool(screen.matching(WAITING) or screen.matching(r"Paste, \d+ waiting.*"))


def changed_before(run, cut):
    """Four noted files: one is edited, one replaced, one deleted, and one stays."""
    app, d, world = run.app, run.device, run.world
    verb, folder = ("Cut", "paste/cut") if cut else ("Copy", "paste/copy")
    names = ["a-edited.txt", "b-replaced.txt", "c-deleted.txt", "d-same.txt"]
    with run.step("K1-cut" if cut else "K1-copy", f"After {verb} one file is edited, one replaced and one deleted: Paste names all three and asks. "
                  f"Cancel changes nothing, and then it {'moves' if cut else 'copies'} what is there now") as notes:
        app.clear_jobs()
        put(run, folder, {name: f"{name}, first\n".encode() for name in names})
        put(run, f"{folder}-to", {})
        there = Side(run, 2, "phone", SHOWN_WORK)
        there.show(f"{folder}-to")
        Side(run, 1, "phone", SHOWN_WORK).show(folder)
        app.select(names)
        app.note(names, cut)
        edit(run, f"{folder}/a-edited.txt", b"edited after it was noted\n")
        swap(run, f"{folder}/b-replaced.txt", b"b-replaced.txt, other\n")
        delete(run, f"{folder}/c-deleted.txt")
        app.tab_at(there.address(f"{folder}-to"))
        app.asked, app.destination, app.deleting = [], there.address(f"{folder}-to"), []

        def right(screen):
            said = notes_in(screen, names)
            notes.append("; ".join(f"{name}: {what}" for name, what in said.items()) or "the question names no file")
            wanted = {"a-edited.txt": CHANGED.format(verb), "b-replaced.txt": CHANGED.format(verb), "c-deleted.txt": GONE}
            if said != wanted:
                raise StepFailed(f"the question says {said}, not {wanted}")
        d.press_at(*d.steady(app.paste_button, "Paste, ready to be used", 30).middle)
        d.until(lambda screen: any(screen.has(each) for each in CHECKED) or not waits(screen), "the question about the changed files", 60)
        if not d.last.has(f"Some items are different since {verb}"):
            raise StepFailed("Paste did not ask, although the files are not as they were")
        right(d.last)
        run.picture(f"paste-{verb.lower()}-changed", f"The question at Paste after noted files changed ({verb})",
                    look="Paste, changed files: is it clear which file is which, and what will happen to it?" if not cut else None)
        d.pause(1)
        d.tap("Cancel")
        d.gone(f"Some items are different since {verb}")
        world.check("Cancel at the question")
        if not waits(d.look()):
            raise StepFailed("after Cancel the files no longer wait to be pasted")

        def answer(screen):
            right(screen)
            d.tap("Paste 3 items")
        title = app.title(names[:2] + names[3:], app.destination, cut)
        app.paste(checked=answer)
        line = app.finish(app.start_of(title))
        now = {name: world.expected["phone"][f"{folder}/{name}"] for name in (names[0], names[1], names[3])}
        world.put("phone", f"{folder}-to", now)
        if cut:
            for name in now:
                world.drop("phone", f"{folder}/{name}")
        world.check(f"Paste after {verb}")
        judge(line, notes)


def all_gone(run):
    app, d = run.app, run.device
    with run.step("K1-gone", "All noted files are deleted: Paste says so, starts no job, and nothing waits any more"):
        app.clear_jobs()
        put(run, "paste/gone", {"x.txt": b"x\n"})
        put(run, "paste/gone-to", {})
        there = Side(run, 2, "phone", SHOWN_WORK)
        there.show("paste/gone-to")
        Side(run, 1, "phone", SHOWN_WORK).show("paste/gone")
        app.select(["x.txt"])
        app.note(["x.txt"])
        delete(run, "paste/gone/x.txt")
        app.tab_at(there.address("paste/gone-to"))
        d.press_at(*d.steady(app.paste_button, "Paste, ready to be used", 30).middle)
        d.until(lambda screen: screen.has("The items no longer exist") or not waits(screen), "the message that the file is gone", 60)
        if not d.last.has("The items no longer exist"):
            raise StepFailed("the app does not say that the file is gone")
        run.picture("paste-gone", "The message at Paste when no noted file is left")
        d.pause(1)
        d.tap("Close")
        d.gone("The items no longer exist")
        if waits(d.look()):
            raise StepFailed("the deleted file still waits to be pasted")
        app.page("Jobs")
        d.wait("Clear finished")
        if d.last.containing("x.txt"):
            raise StepFailed("a job was started for a file that is gone")
        app.page("Explore")
        run.world.check("Paste without any file")


def closed(run):
    """An old Cut must not move files after a restart."""
    app, d = run.app, run.device
    with run.step("K2", "After Cut the app is closed and opened again: nothing waits, and no file moved"):
        app.clear_jobs()
        put(run, "paste/closed", {"one.txt": b"one\n", "two.txt": b"two\n"})
        put(run, "paste/closed-to", {})
        Side(run, 2, "phone", SHOWN_WORK).show("paste/closed-to")
        Side(run, 1, "phone", SHOWN_WORK).show("paste/closed")
        app.select(["one.txt", "two.txt"])
        app.note(["one.txt", "two.txt"], True)
        run.phone.force_stop()
        app.start()
        app.page("Explore")
        app.tab(2)
        app.at(f"{SHOWN_WORK}/paste/closed-to")
        d.pause(2)
        if waits(d.look()) or app.paste_button(d.last):
            raise StepFailed("the cut files still wait to be pasted after the app was closed")
        run.world.check("closing the app after Cut")


def one_option(run):
    """The options for one paste change this paste, and nothing after it."""
    app, d = run.app, run.device
    old = 1_500_000_000
    with run.step("K3", "\"Keep modification times\" changed for one paste: it counts for that paste only") as notes:
        app.clear_jobs()
        run.phone.put(f"{WORK}/paste/times", {"time.txt": b"time\n"}, when=old)
        run.world.put("phone", "paste/times", hashes({"time.txt": b"time\n"}))
        put(run, "paste/first", {})
        put(run, "paste/second", {})
        near = Side(run, 1, "phone", SHOWN_WORK)

        def paste(into, change):
            """Copy the file into the folder [into]. Gives how the option was, and whether the copy has the old time."""
            Side(run, 2, "phone", SHOWN_WORK).show(into)
            near.show("paste/times")
            app.select(["time.txt"])
            was = []

            def look():
                app.tab_at(near.address(into))
                d.tap(d.look().matching(WAITING)[-1][0])
                d.wait("For these items only. Settings has the defaults.")
                d.seek(KEEP_TIMES)
                was.append(bool(d.last.control(d.last.find(KEEP_TIMES)).checked))
                if change:
                    d.set_check(KEEP_TIMES, not was[0])
                d.seek("Close")
                d.tap("Close")
                d.gone("For these items only. Settings has the defaults.")
            line = app.finish(app.transfer(["time.txt"], near.address(into), go=look))
            run.world.put("phone", into, run.world.part("phone", "paste/times"))
            run.world.check(f"the copy into {into}")
            judge(line, notes)
            return was[0], abs(int(stat(run, f"{WORK}/{into}/time.txt")[2]) - old) <= 2
        default, kept = paste("paste/first", True)
        notes.append(f"the default is {'on' if default else 'off'}; changed for one paste, the time was {'kept' if kept else 'not kept'}")
        if kept == default:
            raise StepFailed("the option for one paste had no effect")
        again, kept = paste("paste/second", False)
        if again != default:
            raise StepFailed("the option of the earlier paste is still set for the next items")
        if kept != default:
            raise StepFailed("the next paste did not follow the default from Settings")


# Document folders: the same files, reached through Android's own storage provider

def address_here(run):
    """The address of the document folder in the active tab, as the app writes it in the job."""
    found = [node.label for node in run.device.look().nodes if node.label.startswith("Location content://")]
    if not found:
        raise Unclear("the tab does not show a document folder")
    return found[0].removeprefix("Location ")


def documents(run):
    app, d, world = run.app, run.device, run.world
    near, server = Side(run, 1, "phone", SHOWN_WORK), run.servers["sftp"]
    far = Side(run, 2, "sftp", f"{server.address}/auto")
    tree = make_tree("document", empty=False)

    def in_document(address):
        """Tab 3 shows the document folder [address]."""
        app.tab(3)
        d.until(lambda screen: screen.has(f"Location {address}"), "the document folder", 30)
        app.refresh()

    with run.step("K4-start", "A document folder in a tab of its own"):
        put(run, "paste/document", {"inside.txt": b"inside\n"})
        while app.tab_count(d.look()) < 3:
            app.new_tab()
        app.tab(3)
        add_folder(run, "paste/document")
        address = address_here(run)
    try:
        with run.step("K4-into", "Copy a folder and a file from the phone into the document folder") as notes:
            app.clear_jobs()
            put(run, "paste/for-document", {"tree": None, "single.txt": b"single\n"} | {f"tree/{path}": data for path, data in tree.items()})
            near.show("paste/for-document")
            app.select(["tree/", "single.txt"])
            line = app.finish(app.transfer(["tree/", "single.txt"], address, go=lambda: in_document(address)))
            world.put("phone", "paste/document", world.part("phone", "paste/for-document"))
            world.check("the copy into the document folder")
            judge(line, notes)
        with run.step("K4-out", "Cut them in the document folder, and paste them on the phone") as notes:
            app.clear_jobs()
            put(run, "paste/from-document", {})
            near.show("paste/from-document")
            in_document(address)
            app.select(["tree/", "single.txt"])
            line = app.finish(app.transfer(["tree/", "single.txt"], near.address("paste/from-document"), move=True))
            world.put("phone", "paste/from-document", world.part("phone", "paste/for-document"))
            moved = world.part("phone", "paste/document/tree")
            for name in ("tree", "single.txt"):
                world.drop("phone", f"paste/document/{name}")
            left = stays_empty(run, "phone", "paste/document/tree", moved, notes, must=True)
            world.check("the move out of the document folder")
            judge(line, notes)
            told = "\n".join(app.results())
            if silent := [path for path in left if not re.search(
                    rf"Done  {re.escape(path.removeprefix('paste/document/'))}\n\s*Source folder kept", told)]:
                raise StepFailed(f"the job does not say that it left these folders: {', '.join(silent)}")
        with run.step("K4-replaced", "A document is replaced after Paste by one of the same size and time: the move leaves the new one where it is") as notes:
            replaced_document(run, address, in_document, far, notes)
    finally:
        with run.step("K4-end", "The app gives the document folder back", alone=True):
            app.restart()
            remove_folder(run, "paste/document")


def replaced_document(run, address, show, far, notes):
    """The move is paused in its first, large file. The second, small one is replaced then."""
    app, d, world = run.app, run.device, run.world
    big, small = "a-big.bin", "b-small.txt"
    app.clear_jobs()
    put(run, "paste/document", {small: b"the first text\n"})
    run.phone.make_big(f"{WORK}/paste/document/{big}", BIG)
    world.expected["phone"].update(only_new(world.expected["phone"], run.phone.tree(), f"paste/document/{big}"))
    far.make("from-document")
    world.check("fixtures")
    far.show("from-document")
    show(address)
    app.select([big, small])
    title = app.transfer([big, small], far.address("from-document"), move=True)
    app.page("Jobs")
    moving(run, title, big)
    d.tap("Pause", which=0)
    before = app.until_status(title, "Paused")
    if not in_the_middle(before):
        raise Unclear("not tested: the job was not paused in the middle of the large file")
    swap(run, f"paste/document/{small}", b"the other text\n")
    d.tap("Resume", which=0)
    line = app.finish(title, seconds=900)
    results = app.results()
    notes += [line, *(" ".join(each.split()) for each in results)]
    now = run.server_tree("sftp")
    new = world.expected["phone"][f"paste/document/{small}"]
    if run.phone.tree().get(f"paste/document/{small}") != new and now.get(f"from-document/{small}") != new:
        raise FilesLost("the text that was put there after Paste is nowhere any more")
    world.put("sftp", "from-document", {big: world.expected["phone"][f"paste/document/{big}"]})
    world.drop("phone", f"paste/document/{big}")
    world.check("the move with a replaced document")
    if not line.startswith("Completed with problems") or not any(re.match(rf"Failed  (.*/)?{re.escape(small)}", each) and "changed" in each for each in results):
        raise StepFailed(f"the job does not say that {small} changed and stayed: {line}")


def paste(run):
    with run.step("K-start", "A connection, and a folder on the server"):
        ensure(run, "sftp")
        run.phone.make_folder(WORK)
        server_folder(run, "sftp")
        run.watch("sftp")
        run.app.two_tabs()
    for cut in (False, True):
        run.part(lambda cut=cut: changed_before(run, cut), "K1-cut" if cut else "K1-copy")
    run.part(lambda: all_gone(run), "K1-gone")
    run.part(lambda: closed(run), "K2")
    run.part(lambda: one_option(run), "K3")
    run.part(lambda: documents(run), "K4-*")
