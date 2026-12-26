# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "servers": SFTPGo, rclone, links and a hidden direction character. And the cleanup at the end."""
import hashlib

from app import Refusal
from checks import Unclear, differences, without
from editor import NEW_NAME, open_text, save, settled_words, words, write
from phone import SHOWN_WORK, WORK
from steps_connections import HELLO, connection, ensure, server_folder
from steps_transfers import Side, answers_of, delete_again, hashes, in_turn, judge, make_tree, put, transfer, world_check_first
from world import StepFailed, after_transfer

NOTE = {"note.txt": b"A note for the test.\n"}
SPOKEN = "photo\\u202egpj.apk"       # how the app must show the name
HIDDEN = "\u202e"


def rename(run, old, new):
    """Try to rename in the active tab. Gives the message when the app refuses, or None."""
    d = run.device
    run.app.select([old])
    d.tap("More", which=-1)
    d.tap("Rename…")
    d.fill("New name", new)
    before = words(d.look())
    d.tap("Rename", which=-1)
    d.until(lambda screen: not screen.has("New name") or words(screen) - before, "an answer to the new name", 30)
    if not d.last.has("New name"):
        d.pause(2)                # one snapshot can miss the question while the keyboard moves
        if not d.look().has("New name"):
            return None
    message = settled_words(d, before)
    leave(d)
    d.gone("New name")
    run.app.clear_selection()
    return message


def leave(d):
    d.tap("Cancel" if d.look().has("Cancel") else "Close", which=-1)


def edit(run, name, text):
    """Change a text file in the editor and save it. Gives the words that appeared after Save."""
    open_text(run, name)
    write(run.device, text)
    return save(run.device, name)


def sftpgo(run):
    world, app, name = run.world, run.app, "sftpgo"
    near = Side(run, 1, "phone", SHOWN_WORK)
    far = Side(run, 2, name, f"{run.servers[name].address}/auto")
    tree, tree2 = {**make_tree("go 1"), **NOTE}, make_tree("go 2", empty=False)
    with run.step("N1-copy", "SFTPGo: copy a folder there") as notes:
        put(run, "go/tree", tree)
        put(run, "go/tree2", tree2)
        far.make("in")
        line = transfer(run, near, "go", ["tree/"], far, "in")
        world.put(name, "in/tree", hashes(tree))
        world_check_first(run, line, notes, 0, "copy to SFTPGo")
    with run.step("N1-replace", "SFTPGo: copy other files over it with Replace") as notes:
        line = transfer(run, near, "go/tree2", None, far, "in/tree", everything=5, answer=in_turn("Replace"))
        given, rest = answers_of(app, far.address("in/tree"))
        result, skipped = after_transfer(world.part(name, "in/tree"), hashes(tree2), given, rest)
        world.put(name, "in/tree", result)
        world_check_first(run, line, notes, skipped, "Replace on SFTPGo")
    with run.step("N1-rename", "SFTPGo: a rename to a name that exists is refused") as notes:
        far.show("in/tree")
        message = rename(run, "a.txt", "b.bin")
        world.check("a refused rename")
        if message is None:
            raise StepFailed("the app closed the question as if it had renamed the file")
        notes.append(message)
        run.report.by_hand("Is this message clear? " + message, [])
    with run.step("N1-edit", "SFTPGo: save a change in the editor") as notes:
        far.show("in/tree")
        said = edit(run, "note.txt", "Changed by the test.")
        if said:
            notes.append(said)
        run.device.tap("Close")
        run.device.wait("Refresh")
        world.put(name, "in/tree", {"note.txt": hashlib.sha256(b"Changed by the test.").hexdigest()})
        world.check("saving in the editor")


def rclone(run):
    server, app, d = run.servers["rclone"], run.app, run.device
    before = run.checker.tree(server)

    def unchanged(what):
        if wrong := differences(before, run.checker.tree(server)):
            raise StepFailed(f"{what} changed the server: " + "; ".join(wrong))

    def show(folder=None):
        app.tab(2)
        app.open_connection(connection("rclone"), server)
        if folder:
            app.enter(server.address, folder)

    with run.step("N2-copy", "rclone: copying a file there is refused", alone=True) as notes:
        put(run, "rc", NOTE)
        run.world.check("fixtures")
        app.clear_jobs()
        show("in")
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/rc")
        app.select(["note.txt"])
        try:
            line = app.finish(app.transfer(["note.txt"], f"{server.address}/in"))
            notes += [line, *app.results()]
            if line.startswith("Completed ·"):
                raise StepFailed("the job says it copied the file")
        except Refusal as refusal:
            notes.append(str(refusal))
        unchanged("the copy")
        run.world.check("a refused copy")
        run.report.by_hand("Is the refusal clear? " + " / ".join(notes), [])
    with run.step("N2-rename", "rclone: a rename is refused", alone=True) as notes:
        show()
        message = rename(run, HELLO, "hello-renamed.txt")
        unchanged("the rename")
        if message is None:
            raise StepFailed("the app closed the question as if it had renamed the file")
        notes.append(message)
        run.report.by_hand("Is this message clear? " + message, [])
    with run.step("N2-edit", "rclone: saving in the editor is refused", alone=True) as notes:
        show()
        message = edit(run, HELLO, "Changed by the test.")
        other_name = d.last.has(NEW_NAME)
        app.restart()                    # the change stays in the app as a draft
        unchanged("saving in the editor")
        if not message:
            raise StepFailed("the app gave no message")
        if not other_name:
            raise StepFailed(f"the app does not offer to save a new file: {message}")
        notes.append(message)
        run.report.by_hand("Is this message clear? " + message, [])
    with run.step("N2-out", "rclone: copying from it to the phone works", alone=True) as notes:
        app.clear_jobs()
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/rc")
        show()
        app.select([HELLO])
        line = app.finish(app.transfer([HELLO], f"{SHOWN_WORK}/rc"))
        run.world.put("phone", "rc", {HELLO: before[HELLO]})
        world_check_first(run, line, notes, 0, "copy from rclone")
        unchanged("copying from it")


def link_state(run):
    return run.checker.ssh("cd /check/ssh/phone-test/linktest && stat -c '%n %a %Y %s %F' *", again=True)


def links(run):
    server, app, d = run.servers["sftp"], run.app, run.device

    def show():
        app.tab(2)
        app.open_connection(connection("sftp"), server)
        app.enter(server.address, "linktest")

    with run.step("N3", "SFTP: changing the permissions of a link is refused, and its target stays as it is", alone=True) as notes:
        before = link_state(run)
        if "target.txt 644 " not in before:
            raise Unclear("target.txt does not have the mode 0644 to start with")
        show()
        app.select(["link.txt"])
        d.tap("More", which=-1)
        d.tap("Permissions (chmod)…")
        d.fill("Octal", "0600")
        seen = words(d.look())
        d.tap("Apply")
        message = settled_words(d, seen)
        run.picture("servers-link-refused", "The Permissions question with the message that nothing was changed for a link")
        if d.last.has("Octal"):
            leave(d)
        if link_state(run) != before:
            raise StepFailed("the link or its target changed")
        notes.append(message)
        if "nothing was changed" not in message:
            raise StepFailed("the app did not say that nothing was changed")
    with run.step("N4", "A name with a hidden direction character is shown with \\u202e", alone=True):
        before = link_state(run)
        show()

        def honest(where):
            screen = d.last
            if any(HIDDEN in word for node in screen.nodes for word in node.words):
                raise StepFailed(f"{where} has the hidden character itself")
            if not screen.containing(SPOKEN):
                raise StepFailed(f"{where} does not show {SPOKEN}")
        d.seek(SPOKEN)
        honest("the list")
        run.picture("servers-direction-list", f"A folder whose list has the file name {SPOKEN}")
        d.tap(f"Details and actions for {SPOKEN}")
        d.wait("Rename…")
        honest("Details")
        d.back()
        d.gone("Rename…")
        app.select([SPOKEN])
        app.delete([SPOKEN], f"{server.address}/linktest", answer=False, picture=lambda: honest("the Delete question"))
        if link_state(run) != before:
            raise StepFailed("a file in linktest changed")


def servers(run):
    with run.step("N-start", "The connections, and a folder on SFTPGo"):
        ensure(run, "sftp", "sftpgo", "rclone")
        server_folder(run, "sftpgo")
        run.watch("sftpgo")
    run.part(lambda: sftpgo(run), "N1*")
    run.part(lambda: rclone(run), "N2*")
    run.part(lambda: links(run), "N3", "N4")


def clean_servers(run):
    """Delete phone-test/auto on every server, over the servers' own protocols. Gives the names of those where it is still there."""
    left = []
    for name, server in run.servers.items():
        if not run.checker.exists(server, "auto"):
            continue
        before = run.checker.tree(server)
        if not run.checker.clean(name, server, run.app.secrets["password"]):
            left.append(name)
        if wrong := differences(without(before, "auto"), without(run.checker.tree(server), "auto")):
            raise StepFailed(f"{name}: " + "; ".join(wrong))
    return left


def between(run):
    """Before a section: nothing of the one before it is left, on the phone or on the servers."""
    run.world = None
    left = clean_servers(run)
    run.phone.remove(WORK)
    return left


def cleanup(run):
    """Delete what the runner made: phone-test/auto on each server, and its folder on the phone. The app is only used where
    nothing else works. That it deletes the right things is tested in the section "transfers"."""
    app, run.world = run.app, None
    with run.step("Z", "Delete the runner's own folders, and nothing else") as notes:
        for name in clean_servers(run):
            server = run.servers[name]
            notes.append(f"{name}: deleted with the app")
            ensure(run, name)
            before = run.checker.tree(server)
            app.clear_jobs()
            app.tab(2)
            app.open_connection(connection(name), server)
            delete_again(run, name, "auto", lambda: app.finish(app.delete(["auto"], server.address), seconds=900), notes,
                         lambda: (app.tab(2), app.open_connection(connection(name), server)))
            if wrong := differences(without(before, "auto"), run.checker.tree(server)):
                raise StepFailed(f"{name}: " + "; ".join(wrong))
        run.phone.remove(WORK)
