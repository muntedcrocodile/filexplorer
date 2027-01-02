# SPDX-License-Identifier: AGPL-3.0-or-later
"""Sections "unfinished-before" and "unfinished-after": jobs that an older version left unfinished, over an update.

The older version leaves a paused copy, and a Replace on a server that a force-stop cut off while the older file was aside.
Somebody installs the newer version over it, which then has to read both jobs and bring them to an end.
Somebody can also restart the phone after that. Then the change times of the files differ from those that the older version noted.
"""
import contextlib
import json
import shutil

from app import UNREACHABLE, JobWaits
from checks import Unclear, leftovers
from frame import IDENTITY, installed_apk
from phone import SHOWN_WORK, WORK
from steps_connections import ensure, server_folder
from steps_cut_off import ASIDE, CUT, HIDDEN, RESTORED, older_files, phase_of, settled, still_there, told_right
from steps_release import SMALL_FILES, done_of, small_files
from steps_restart import BOOT, RECORDS, SCAN, STORAGE, change_times, differing, planned, restarted, resume, run_line_of, uptime
from steps_restore import terminal_text
from steps_transfers import Side, goes_on, hashes, only_new, put, world_check_first
from world import FilesLost, StepFailed

STATE = "unfinished.json"
APP_STATE = "app-state-before.txt"
TIMES = "unfinished-times.txt"
UNFINISHED_FILES = (STATE, APP_STATE, IDENTITY)
SAME = ("uid", "firstInstallTime", "dataDir", "signer", "allFilesAccess")
TRIES = 3                      # the phase can last only milliseconds


def copy_title(run):
    return f"Copy {SMALL_FILES} items → {run.servers['sftp'].address}/auto/kept"


def replace_title(run, folder):
    return f'Copy "big.bin" → {run.servers["sftp"].address}/auto/{folder}'


def leave_replace(run, notes):
    """Cut a Replace off while the older file is aside, and leave the app closed. Gives the folder on the server."""
    app, d, world = run.app, run.device, run.world
    put(run, "cut/new", {})
    run.phone.make_big(f"{WORK}/cut/new/big.bin", CUT)
    world.expected["phone"].update(only_new(world.expected["phone"], run.phone.tree(), "cut/new/big.bin"))
    size = int(run.phone.shell(f"stat -c %s {WORK}/cut/new/big.bin"))
    new = world.part("phone", "cut/new")["big.bin"]
    for number in range(1, TRIES + 1):
        top = f"cut-left-{number}"
        folder = f"{top}/{ASIDE}"
        older_files(run, "sftp", top, (ASIDE,))
        old = world.part("sftp", folder)["big.bin"]
        app.clear_jobs()
        far = Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto")
        far.show(folder)
        Side(run, 1, "phone", SHOWN_WORK).show("cut/new")
        app.select(["big.bin"])
        title = app.transfer(["big.bin"], far.address(folder))
        d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older file", 60)
        run.replacing = lambda folder=folder, old=old: still_there(settled(run, "sftp", folder), old, new)
        still = True
        try:
            still = run.stall_at(run.checker.moment(run.servers["sftp"], f"auto/{folder}", ASIDE, size),
                                 lambda: app.answer_conflict(d.last, lambda path: ("Replace", False)))
            if still:
                run.phone.force_stop()
        finally:
            if still:
                run.helper("remote-route-stall.sh", "end")
        if still:
            there = settled(run, "sftp", folder)
            still_there(there, old, new)
            if phase_of(there, old, new) == ASIDE:
                run.replacing = None
                notes.append(f"try {number}: on the server: {', '.join(sorted(there))}")
                return {"folder": folder, "old": old, "new": new, "there": there}
            line = goes_on(run, title, notes)
        else:
            line = app.finish(title, seconds=300)
        there = settled(run, "sftp", folder)
        still_there(there, old, new)
        run.replacing = None
        notes.append(f"try {number} missed the moment: {line}")
        world.put("sftp", folder, there)
        world.known |= {("sftp", f"{folder}/{path}") for path in leftovers(there)}
        world.check("a Replace that was cut off too early or too late")
    raise Unclear(f"not tested: the older file was not seen aside in {TRIES} tries")


def unfinished_before(run):
    app, d = run.app, run.device
    with run.step("J-start", "A connection, a folder on the server, and the files"):
        ensure(run, "sftp")
        server_folder(run, "sftp")
        run.watch("sftp")
        put(run, "kept", small_files())
        run.world.check("fixtures")
        far = Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto")
        far.make("kept")
    with run.step("J-copy", f"A paused copy of {SMALL_FILES} files to SFTP") as notes:
        app.clear_jobs()
        far.show("kept")
        Side(run, 1, "phone", SHOWN_WORK).show("kept")
        app.select_all(SMALL_FILES)
        title = app.transfer([str(number) for number in range(SMALL_FILES)], far.address("kept"))
        app.page("Jobs")
        d.until(lambda screen: (line := app.job(screen, title)) and done_of(line) and 0 < done_of(line)[0] < SMALL_FILES, "the copy to be in the middle", 120, look=0.1)
        d.tap("Pause", which=0)
        line = app.until_status(title, "Paused")
        notes.append(line)
        if done_of(line)[0] >= SMALL_FILES:
            raise Unclear("not tested: the copy was over before it could be paused")
        now = run.server_tree("sftp")                 # what it has copied so far
        run.world.put("sftp", "kept", {name: value for name, value in hashes(small_files()).items() if f"kept/{name}" in now})
        run.world.known |= {("sftp", path) for path in leftovers(now)}
        run.world.expected["sftp"].update({path: now[path] for path in leftovers(now)})
        run.world.check("the paused copy")
    with run.step("J-record", "The change times and the number of the storage that the copy noted, from the app's own record") as notes:
        app.page("Explore")
        _, times, numbers = planned(terminal_text(run, RECORDS, "jobs"), title, "/kept", SMALL_FILES)
        notes.append(f"storage {', '.join(numbers)}")
    with run.step("J-replace", "A Replace on SFTP, cut off by a force-stop while the older file is aside. The app stays closed") as notes:
        state = leave_replace(run, notes)
        notes.append(run.helper("app-state.sh", "snapshot", "before").splitlines()[-1])
        (run.folder / STATE).write_text(json.dumps({"copy": line, "kept": settled(run, "sftp", "kept"), "replace": state, "planned": times, "boot": run.phone.shell(BOOT).strip(), "storage": run.phone.shell(STORAGE).strip()}))
        run.report.fact("Unfinished jobs", "Now install the new build over this one with `adb install -r`, don't open the app, restart the phone if the test asks for it, then run unfinished-after with --before and this folder.")


def read_state(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines() if "=" in line)


def wait_for_other_times(run, old, copied, notes):
    end = run.device.clock() + SCAN
    while True:
        now = change_times(run, "kept")
        other = differing(old, now)
        waiting = [name for name in other if name not in copied]
        if waiting or run.device.clock() > end:
            break
        run.device.pause(5)
    notes.append(f"{len(other)} of {len(now)} files differ, {len(waiting)} of them still wait, {uptime(run):.0f} s after the start of the phone")
    (run.folder / TIMES).write_text("\n".join([f"differ {len(waiting)}", *(f"{name} planned {old[name]} now {now[name]}" for name in other)]) + "\n")
    if not waiting:
        raise Unclear("not tested: no file that waits had another change time. Do it again with new files")


def on_server(run, there, folder, old, new):
    """Every file in this folder: its name, its size, and which file it is."""
    which = {old: "the old file", new: "the new file"}
    size = lambda name: run.checker.size(run.servers["sftp"], f"auto/{folder}/{name}")
    return "; ".join(f"{name}, {size(name)} bytes, {which.get(value, 'neither file')}" for name, value in sorted(there.items())) or "nothing"


def source_is_whole(run, new, when):
    source = run.phone.tree().get("cut/new/big.bin", "missing")
    if source != new:
        raise FilesLost(f"the source of the Replace on the phone is not complete {when}: {source}")


def ends_replace(run, title, notes):
    """The Replace goes on by itself. Only when the app says that the server can't be reached, Resume is tapped, once: the script saw the server before."""
    try:
        line = goes_on(run, title, notes)
        notes.append("it went on by itself")
        return line
    except JobWaits as waits:
        if waits.words != UNREACHABLE:
            raise
        notes.append(f'it stood at "{waits.words}", and Resume was tapped once')
    resume(run, title)
    return run.app.finish(title, seconds=900)


def unfinished_after(run):
    app = run.app
    state = json.loads((run.before / STATE).read_text())
    left, title = state["replace"], copy_title(run)
    folder, old, new = left["folder"], left["old"], left["new"]
    with run.step("J-same", "Another APK than before, in the same installation, with its data", alone=True) as notes:
        shutil.copy(run.before / APP_STATE, run.folder)
        run.helper("app-state.sh", "snapshot", "after")
        before, after = (read_state(run.folder / f"app-state-{label}.txt") for label in ("before", "after"))
        notes.append(f"version code {before.get('versionCode')}, then {after.get('versionCode')}")
        if missing := [name for name in SAME if not before.get(name) or not after.get(name)]:
            raise Unclear(f"not told by the phone: {', '.join(missing)}")
        if changed := [name for name in SAME if before[name] != after[name]]:
            raise StepFailed(f"not the same installation: {', '.join(changed)}")
        if installed_apk(run.before) == installed_apk(run.folder):
            raise Unclear("not tested: the APK is the one from before, so nobody installed the newer version")
    with run.step("J-there", "The files are as the older version left them"):
        run.watch("sftp")
        want, copied = hashes(small_files()), run.world.part("sftp", "kept")
        if run.world.part("phone", "kept") != want or any(want.get(name) != value for name, value in copied.items() if name not in leftovers(copied)):
            raise FilesLost("a file of the paused copy is not as before")
        if lost := sorted(name for name, value in state["kept"].items() if name not in leftovers(state["kept"]) and copied.get(name) != value):
            raise FilesLost(f"the server had these files of the paused copy before the update: {', '.join(lost[:20])}")
        if copied != state["kept"]:
            raise Unclear("the paused copy has other files on the server than before the update")
        there = settled(run, "sftp", folder)
        still_there(there, old, new)
        if there != left["there"]:
            raise Unclear(f"the server has other files than before the update: {', '.join(sorted(there))}")
        for path in leftovers(run.world.expected["sftp"]):
            if path.startswith("kept/"):
                del run.world.expected["sftp"][path]       # its unfinished part goes when the copy goes on
    if run.phone.shell(BOOT).strip() == state["boot"]:
        run.report.fact("Restart", "the phone was not restarted between the update and Resume")
    else:
        with run.step("J-times", "The phone was restarted too: files that the paused copy did not take yet have another change time than it noted", alone=True) as notes:
            notes.append(restarted(run, state))
            wait_for_other_times(run, state["planned"], copied, notes)
    with run.step("J-replaced", "The newer version ends the Replace: the original or the new file is complete under its name", alone=True) as notes:
        source_is_whole(run, new, "before the Replace went on")
        run.replacing = lambda: still_there(settled(run, "sftp", folder), old, new)
        notes += [f"SHA-256 of the old file {old}, of the new file {new} and its source on the phone", f"on the server before: {on_server(run, there, folder, old, new)}"]
        try:
            line = ends_replace(run, replace_title(run, folder), notes)
            results = app.results()
            notes += [line, " / ".join(" ".join(each.split()) for each in results)]
        finally:
            with contextlib.suppress(Exception):          # what went wrong before is the news
                there = settled(run, "sftp", folder)
                notes.append(f"on the server after: {on_server(run, there, folder, old, new)}")
        there = settled(run, "sftp", folder)
        told_right(line, results, there, old, new)
        run.replacing = None
        source_is_whole(run, new, "after the Replace")
        if not (there["big.bin"] == new or any(RESTORED.search(each) for each in results)):
            raise StepFailed("the original is back, but the job does not say so")
        run.world.drop("sftp", folder)
        run.world.put("sftp", folder, there)
        run.world.known |= {("sftp", f"{folder}/{path}") for path in there if HIDDEN.fullmatch(path)}
    with run.step("J-waited", "The paused copy did not start by itself", alone=True):
        now = run_line_of(run, title)
        if not now.startswith("Paused") or done_of(now) != done_of(state["copy"]):
            raise StepFailed(f"it was {state['copy']}, and is {now}")
    with run.step("J-resumed", f"Resume finishes it: {SMALL_FILES} files, and none was refused", alone=True) as notes:
        app.asked, app.destination, app.deleting = [], title.partition(" → ")[2], []
        app.start_of(title)
        run_line_of(run, title)
        resume(run, title)
        line = app.finish(title, seconds=1800)
        run.world.put("sftp", "kept", want)
        world_check_first(run, line, notes, 0, "the resumed copy")
        if done_of(line) != (SMALL_FILES, SMALL_FILES):
            raise StepFailed(f"not all {SMALL_FILES} files: {line}")
