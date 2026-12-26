# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "dav-folders": folders inside folders on WebDAV, deleted with the app in one go, five times.

For about a second after a change Apache gives a folder a weak version tag, and then the same tag without `W/`. An app that
takes this for a change by somebody else leaves empty folders behind.
"""
import re

from checks import Unclear, below, job_problems
from frame import SectionOver
from phone import SHOWN_WORK
from report import FAIL, PASS, SKIPPED
from screen import ScreenError
from steps_connections import ensure, server_folder
from steps_transfers import Side, hashes, judge, put
from world import StepFailed

ROUNDS = 5
TRIES = 8                 # to clean up after a failure: an app with the fault loses about one level each time
HIDDEN = ".filexplorer-delete-"
STAYS = "stays"           # the tree beside it, which nobody deletes
NOT_DONE = re.compile(r"(Failed|Skipped)  .*", re.S)
GONE = "WebDAV folders deleted at the first try"


def tree(name):
    """Five folders deep with [name] itself. Every tree has contents of its own."""
    files, folder = {}, ""
    for level in range(1, 6):
        if level > 1:
            folder += f"level{level}"
            files[folder] = None
            folder += "/"
        for number in range(2 + level % 2):
            files[f"{folder}file{number + 1}.txt"] = f"{name} level {level} file {number + 1}\n".encode() * 20
        if level % 2 == 0:
            files[f"{folder}empty"] = None
    files |= {"branch": None, "branch/inner": None}
    return files | {f"branch/{path}": f"{name} branch/{path}\n".encode() * 20 for path in ("one.txt", "two.txt", "inner/three.txt", "inner/four.txt")}


def copy(run, far, name, notes):
    app = run.app
    app.clear_jobs()
    far.show("dav")
    Side(run, 1, "phone", SHOWN_WORK).show("dav-here")
    app.select([f"{name}/"])
    line = app.finish(app.transfer([f"{name}/"], far.address("dav")))
    run.world.put(far.place, f"dav/{name}", hashes(tree(name)))
    run.world.check(f"the copy of {name}")
    judge(line, notes)


def delete(run, far, name):
    app = run.app
    app.clear_jobs()
    far.show("dav")
    app.select([f"{name}/"])
    return app.finish(app.delete([name], far.address("dav")))


def not_done(run):
    """The exact words of every result of the newest job that is not "Done". The app shows these first."""
    d, found = run.device, {}
    try:
        run.app.results()
    except ScreenError:
        return ["the job shows no results"]
    for _ in range(20):
        before = [(node.label, node.box) for node in d.last.nodes]
        found |= {" ".join(node.label.split()): None for node in d.last.nodes if NOT_DONE.fullmatch(node.label)}
        d.run("scroll", "down", "0.5", check=False)
        d.pause(0.5)
        if [(node.label, node.box) for node in d.look().nodes] == before:
            break
    return list(found)


def delete_once(run, far, name, notes):
    line = delete(run, far, name)
    notes.append(line)
    if wrong := job_problems(line):
        wrong += not_done(run)
        notes += wrong            # also when the next check finds a lost file
    known = run.world.expected[far.place]
    now = run.server_tree(far.place)
    left = [f"dav/{name}"] * (f"dav/{name}" in now) + [f"dav/{name}/{path}" for path in below(now, f"dav/{name}")]
    hidden = [path for path in now if HIDDEN in path and path not in known]
    run.world.drop(far.place, f"dav/{name}")
    try:
        run.world.check("after the first try")       # every other file by SHA-256
    except StepFailed as problem:
        notes += [f"{len(left)} files and folders stayed on the server"] * bool(left) + [f"hidden folder left: {path}" for path in hidden]
        raise StepFailed(str(problem)) from None
    if wrong:
        raise StepFailed("everything is gone from the server, but the job does not say so")
    far.show("dav")
    if run.device.look().has(f"{name}/"):
        raise StepFailed("the folder is gone from the server, but the app still shows it")
    notes.append("gone from the server at the first try; all files beside it are unchanged")


def clean(run, far, name):
    """After a failure: delete the rest with the app, so that the next round starts as the first one did."""
    app, server = run.app, run.servers[far.place]
    with run.step(f"DF-clean-{name[-1]}", "What the failure left is deleted with the app, before the next round") as notes:
        app.restart()
        app.cancel_left()
        run.settle()
        run.unsettled, far.now = False, None
        tries = 0
        while run.checker.exists(server, f"auto/dav/{name}"):
            if tries == TRIES:
                raise Unclear(f"it is still there after {TRIES} more tries; the next round does not need its name")
            tries += 1
            delete(run, far, name)
        run.settle()
        notes.append(f"gone after {tries} more tries")
        notes += [f"stays, because the app does not show it: {path}" for path in run.world.expected[far.place] if HIDDEN in path and name in path]


def one_round(run, far, number):
    name = f"round-{number}"
    try:
        with run.step(f"DF-copy-{number}", f"Round {number}: a tree five folders deep is copied to WebDAV") as notes:
            copy(run, far, name, notes)
    except SectionOver:
        run.report.add(f"DF-delete-{number}", f"Round {number}: the app deletes it", SKIPPED, "the copy failed")
        raise
    with run.step(f"DF-delete-{number}", f"Round {number}: the app deletes it at the first try, and nothing else") as notes:
        delete_once(run, far, name, notes)


def dav_folders(run, rounds=ROUNDS):
    far = Side(run, 2, "webdav", f"{run.servers['webdav'].address}/auto")
    with run.step("DF-start", "The trees on the phone, and on WebDAV one that stays") as notes:
        ensure(run, "webdav")
        run.app.tab(2)
        server_folder(run, "webdav")
        run.watch("webdav")
        far.make("dav")
        put(run, "dav-here", {})
        for name in (STAYS, *(f"round-{number}" for number in range(1, rounds + 1))):
            put(run, f"dav-here/{name}", tree(name))
        copy(run, far, STAYS, notes)
    for number in range(1, rounds + 1):
        try:
            one_round(run, far, number)
        except SectionOver:
            try:
                clean(run, far, f"round-{number}")
            except SectionOver:
                far.now = None
    results = [step["result"] for step in run.report.steps if step["step"].startswith("DF-delete-")]
    run.report.fact(GONE, f"{results.count(PASS)} of {rounds}; failed: {results.count(FAIL)}; not judged: {rounds - results.count(PASS) - results.count(FAIL)}")
