# SPDX-License-Identifier: AGPL-3.0-or-later
"""Sections "restart-before" and "restart-after": four paused jobs over a restart of the phone.

At the first start after a file was made, Android's media scan gives the file a new change time, half a minute or more after the start.
At some restarts the number of the storage changes too. Neither says that somebody changed a file, so every job must come to its end.
Somebody restarts the phone between the two sections. The runner never does.
"""
import json
import random
import re
from datetime import datetime

from app import WAITS
from checks import DIR, Unclear, leftovers, quote
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_connections import ensure, server_folder
from steps_release import done_of
from steps_restore import terminal_text
from steps_transfers import Side, hashes, put, world_check_first
from world import FilesLost, StepFailed

FILES = 100
# In the order in which they start, so the last is the first on the page. Each has its own files, and the place and the folder of its target.
WHAT = {"copy": "copy on the phone", "replace": "copy on the phone that replaces files", "move": "move to SFTP", "upload": "copy to SFTP"}
TARGET = {"copy": ("phone", "restart/copied"), "replace": ("phone", "restart/replaced"), "move": ("sftp", "moved"), "upload": ("sftp", "uploaded")}
# Bytes of every third file, so that the pause hits the middle. The copy to the server takes long enough for a change while it runs.
LARGE = {"copy": 6_000_000, "replace": 6_000_000, "move": 1_000_000, "upload": 3_000_000}
AT_ONCE = "upload"             # goes on at once after the restart
LATER = [kind for kind in reversed(WHAT) if kind != AT_ONCE]
SETTLE = 10                    # seconds between the last write and the first job. The app refuses files that are younger than about 3 s
SCAN = 180                     # seconds to wait for the media scan
TOUCHED = 20                   # so many files get another change time from the runner when the scan does not come while the job runs
STATE = "restart.json"
RESTART_FILES = (STATE,)
TIMES = "restart-times.txt"
BOOT = "cat /proc/sys/kernel/random/boot_id"
STORAGE = "stat -c %d /storage/emulated/0"
RECORDS = 'for f in ~/../jobs/*.json; do cat "$f"; echo; done'
# What the app says about a file that it did not replace, because it can't know whether somebody changed it. Both versions stay.
AGAIN = re.compile(r"[Ss]tart (this|the) \w+ again")
REFUSED = re.compile(r"Source changed|Item changed|Recovery uncertain|Damaged job")


def files_of(kind):
    source = random.Random(f"restart-{kind}")
    return {f"file{number:03}.bin": source.randbytes(LARGE[kind] if number % 3 == 0 else 660) for number in range(FILES)}


def older_files_of(kind):
    """What the target has before the job, for the one that replaces."""
    source = random.Random(f"restart-older-{kind}")
    return {f"file{number:03}.bin": source.randbytes(500) for number in range(FILES)} if kind == "replace" else {}


def target_of(run, kind):
    """(the place, the folder there, its address in the app)"""
    place, folder = TARGET[kind]
    return place, folder, f"{SHOWN_WORK if place == 'phone' else run.servers[place].address + '/auto'}/{folder}"


def title_of(run, kind):
    return f"{'Move' if kind == 'move' else 'Copy'} {FILES} items → {target_of(run, kind)[2]}"


# Change times, and the app's own record

def change_times(run, folder):
    """{name: change time in ms} of the files in [folder], as the phone tells it now."""
    text = run.phone.shell(f"cd {quote(f'{WORK}/{folder}')} && stat -c '%z|%n' *", timeout=120)
    found = {}
    for line in filter(None, text.splitlines()):
        match = re.fullmatch(r"(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\.(\d{3})\d* ([+-]\d{4})\|(.+)", line.strip())
        if not match:
            raise Unclear(f"unexpected answer about a change time: {line[:120]}")
        found[match[4]] = int(datetime.strptime(f"{match[1]} {match[3]}", "%Y-%m-%d %H:%M:%S %z").timestamp()) * 1000 + int(match[2])
    return found


def differing(old, now):
    """The files of [now] whose change time is another one than in [old]."""
    return sorted(name for name, time in now.items() if old[name] != time)


def entries(text, title):
    """The lines of the app's record of the job [title], from RECORDS."""
    inside = False
    for line in text.splitlines():
        if line.startswith('["FXJ"'):
            inside = False
        elif "{" in line:
            try:
                entry = json.loads(line[line.index("{"):])
            except ValueError:
                raise Unclear("the app's record of a job cannot be read") from None
            if "title" in entry:
                inside = entry["title"] == title
            if inside:
                yield entry


def planned(text, title, folder, count):
    """(when the job was made, {name: the change time it noted}, the numbers of the storage it noted), from the app's record. Times are in ms."""
    created, times, numbers = None, {}, set()

    def collect(value):
        if isinstance(value, dict):
            path = (value.get("location") or {}).get("path", "") if isinstance(value.get("location"), dict) else ""
            if value.get("type") == "FILE" and path.rpartition("/")[0].endswith(folder) and isinstance(value.get("changed"), int):
                times.setdefault(path.rpartition("/")[2], value["changed"])
                numbers.add(str(value.get("device")))
            for each in value.values():
                collect(each)
        elif isinstance(value, list):
            for each in value:
                collect(each)
    for entry in entries(text, title):
        created = entry.get("created", created)
        collect(entry)
    if not created or len(times) != count:
        raise Unclear(f"the app's record of {title!r} has {len(times)} of {count} change times")
    return created, times, sorted(numbers)


def failures(run, title):
    """{name: what the job says} for each file that failed, from the app's own record. The page shows only some of them."""
    run.app.page("Explore")
    found = {}
    for entry in entries(terminal_text(run, RECORDS, "jobs"), title):
        for each in [*entry.get("results", []), entry.get("result")]:
            if each and each["outcome"] == "FAILED":
                found[each["name"]] = each.get("message") or ""
            elif each:
                found.pop(each["name"], None)
    return found


def restarted(run, state):
    """What the phone tells after its restart. [state] has what it told before."""
    if run.phone.shell(BOOT).strip() == state["boot"]:
        raise Unclear("not tested: the phone was not restarted")
    now = run.phone.shell(STORAGE).strip()
    told = f"before {state['storage']}, now {now}" + (". This restart did not change it" if now == state["storage"] else "")
    run.report.fact("Number of the storage", told)
    return f"number of the storage: {told}"


# Before the restart

def start_and_pause(run, kind, notes):
    """The job over all files of one folder, paused after some of them."""
    app, d = run.app, run.device
    place, folder, address = target_of(run, kind)
    app.clear_jobs()
    if place == "phone":
        Side(run, 2, "phone", SHOWN_WORK).show(folder)
    else:
        far = Side(run, 2, place, f"{run.servers[place].address}/auto")
        far.make(folder)
        far.show(folder)
    Side(run, 1, "phone", SHOWN_WORK).show(f"restart/{kind}")
    app.select_all(FILES)
    title = app.transfer([str(number) for number in range(FILES)], address, move=kind == "move")
    if kind == "replace":
        d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older files", 60)
        app.answer_conflict(d.last, lambda path: ("Replace", True))
    app.page("Jobs")

    def partly(screen):
        line = app.job(screen, title)
        if line and line.startswith(("Completed", "Failed")):
            raise Unclear(f"not tested: the {WHAT[kind]} was over before it could be paused")
        return line and done_of(line) and 0 < done_of(line)[0] < FILES
    d.until(partly, "the job to be in the middle", 180, look=0.1)
    d.tap("Pause", which=0)
    line = app.until_status(title, "Paused")
    notes.append(line)
    if done_of(line)[0] >= FILES:
        raise Unclear(f"not tested: the {WHAT[kind]} was over before it could be paused")
    run.settle()              # the older files that it replaced so far may be gone. Only this job's answer allows that


def restart_before(run):
    state = {"files": FILES, "jobs": {}}
    with run.step("T-files", f"{FILES} new files for each of {len(WHAT)} jobs, and {SETTLE} s without a change"):
        ensure(run, "sftp")
        server_folder(run, "sftp")
        run.watch("sftp")
        for kind in WHAT:
            put(run, f"restart/{kind}", files_of(kind))
            if TARGET[kind][0] == "phone":
                put(run, TARGET[kind][1], older_files_of(kind))
        run.world.check("fixtures")
        run.device.pause(SETTLE)
    for kind in WHAT:
        with run.step(f"T-{kind}", f"Pause a {WHAT[kind]} of {FILES} files after some of them") as notes:
            start_and_pause(run, kind, notes)
    with run.step("T-record", "The change times and the number of the storage that the jobs noted, from the app's own record") as notes:
        run.app.page("Explore")
        text = terminal_text(run, RECORDS, "jobs")
        for kind in WHAT:
            created, times, numbers = planned(text, title_of(run, kind), f"/restart/{kind}", FILES)
            shown = change_times(run, f"restart/{kind}")
            state["jobs"][kind] = {"created": created, "planned": times, "line": run_line(run, kind)}
            notes.append(f"{WHAT[kind]}: storage {', '.join(numbers)}, planned {(created - max(times.values())) / 1000:.1f} s after the last change; "
                         f"{len(differing(times, shown))} of {len(shown)} change times differ already now")
        state["older"] = change_times(run, TARGET["replace"][1])       # the job never read these, so their times decide whether it may replace them
        state |= {"boot": run.phone.shell(BOOT).strip(), "storage": run.phone.shell(STORAGE).strip()}
        run.phone.force_stop()
        (run.folder / STATE).write_text(json.dumps(state))
        run.report.fact("Restart", "Now restart the phone, don't open the app, and run restart-after with --before and this folder as soon as the phone answers.")


# After the restart

def run_line_of(run, title):
    """The status line of this job on the Jobs page."""
    run.app.page("Jobs")
    return run.device.until(lambda screen: run.app.job(screen, title), f"the job {title!r}", 30)


def run_line(run, kind):
    return run_line_of(run, title_of(run, kind))


def resume(run, title):
    """Tap Resume of this job. Another one can be paused too."""
    d = run.device
    screen = d.look()
    top = min(node.box[1] for node in screen.all(title))
    d.press_at(*screen.find("Resume", which=0, below=top).middle)


def resume_kind(run, kind, state):
    """Resume a job that must still be as it was before the restart, with the answers that it got then."""
    app, address = run.app, target_of(run, kind)[2]
    line, before = run_line(run, kind), state["jobs"][kind]["line"]
    if not line.startswith("Paused") or done_of(line) != done_of(before):
        raise StepFailed(f"the paused job did not wait: {before}, then {line}")
    app.asked = [(f"{address}/file000.bin", "Replace", True)] if kind == "replace" else []
    app.destination, app.deleting = address, []
    app.start_of(title_of(run, kind))
    resume(run, title_of(run, kind))


def resume_at_once(run):
    """The first thing after the restart, so that the media scan can come while the job runs. If it does not, the runner gives some files
    that still wait another change time. Their contents and dates stay as they are."""
    state, kind, resumed = json.loads((run.before / STATE).read_text()), AT_ONCE, False
    with run.step("T-at-once", f"Resume the {WHAT[kind]} at once, and change times differ while it runs", alone=True) as notes:
        notes.append(restarted(run, state))
        folder, d = f"restart/{kind}", run.device
        run.app.start()
        old = change_times(run, folder)
        before = differing(state["jobs"][kind]["planned"], old)
        resume_kind(run, kind, state)
        resumed = True
        notes.append(f"{uptime(run):.0f} s after the start of the phone, Resume; {len(before)} of {len(old)} change times differed before it")
        paused = None
        while True:
            line = run_line(run, kind)
            done = done_of(line)[0]
            if waiting := [name for name in differing(old, change_times(run, folder)) if name >= f"file{done + 1:03}.bin"]:
                notes.append(f"while it ran, at {line}, {uptime(run):.0f} s after the start, the phone changed the times of {len(waiting)} files that waited")
                break
            if line.startswith(("Completed", "Failed", "Cancelled")):
                raise Unclear(f"not tested: no change time differed while the job ran: {line}")
            if not line.startswith("Paused"):
                paused = None                       # it can say Paused for a moment after a tap on Resume
            elif d.clock() - (paused := paused or d.clock()) > WAITS:
                raise StepFailed(f"nobody paused the job again, but it waits: {line}; {run.app.current(d.look(), title_of(run, kind))}")
            if done >= (FILES // 5 if before else FILES // 2) and not line.startswith("Paused"):
                touch(run, kind, old, notes)
                break
            d.pause(0.5)
    if resumed:
        with run.step("T-at-once-over", "That job ends, before anything lists the files. A file that goes meanwhile would spoil a list", alone=True) as notes:
            run.app.page("Jobs")
            notes.append(run.app.finish(title_of(run, kind), seconds=900))


def touch(run, kind, old, notes):
    names, folder = sorted(old)[-TOUCHED:], f"restart/{kind}"
    run.phone.shell(f"cd {quote(f'{WORK}/{folder}')} && for f in {' '.join(names)}; do touch -r $f $f || exit 1; done")
    changed, line = differing(old, change_times(run, folder)), run_line(run, kind)
    notes.append(f"the media scan did not come while it ran, so the runner changed the times of {len(changed)} files that waited; then the job was at {line}")
    if not set(names) <= set(changed) or not line.startswith("Running") or done_of(line)[0] > FILES - TOUCHED:
        raise Unclear("not tested: the change times did not differ in time")


def uptime(run):
    return float(run.phone.shell("cat /proc/uptime").split()[0])


def whole(run, kind, source, target):
    """No file of this job is lost, whatever it did so far: each one is whole at the source, or a moved one at the target, and
    the target has nothing else than the new or the older files. Gives the names of the older ones that are still there."""
    want, older = hashes(files_of(kind)), hashes(older_files_of(kind))
    parts = leftovers(target)
    hidden = {target[path] for path in parts}
    if wrong := sorted({name for name, value in source.items() if want.get(name) != value}
                       | {name for name, value in target.items() if name not in parts and value not in (want.get(name), older.get(name))}):
        raise FilesLost(f"{WHAT[kind]}: changed: {', '.join(wrong[:20])}")
    gone = {name for name in want if name not in source and (kind != "move" or target.get(name) != want[name])}
    gone |= {name for name in older if name not in target and not hidden & {older[name], want[name]}}
    if gone:
        raise FilesLost(f"{WHAT[kind]}: gone: {', '.join(sorted(gone)[:20])}")
    return [name for name in older if target.get(name) == older[name]]


def ends(run, kind, state, notes):
    """Follow the job to its end, and compare every file at both ends."""
    app, title = run.app, title_of(run, kind)
    place, folder, address = target_of(run, kind)
    want, older = hashes(files_of(kind)), hashes(older_files_of(kind))
    forget_parts(run, kind)
    try:
        line = app.finish(title, seconds=1800)
    except ScreenError as problem:
        raise StepFailed(f"{problem}") from None
    notes.append(line)
    source, target = tree_of(run, "phone", f"restart/{kind}"), tree_of(run, place, folder)
    kept = whole(run, kind, source, target)
    failed = {} if line.startswith("Completed ·") else failures(run, title)
    if kind == "replace" and failed and set(failed) == set(kept) and all(AGAIN.search(words) for words in failed.values()):
        now = change_times(run, folder)
        if same := sorted(set(kept) - set(differing(state["older"], {name: now[name] for name in kept}))):
            raise StepFailed(f"{line}: not replaced, although nothing about them changed: {', '.join(same[:20])}")
        notes.append(f"{len(failed)} files were not replaced and have both versions. The job says: {failed[min(failed)]}")
        run.world.put(place, folder, {**want, **{name: older[name] for name in kept}})
        run.world.check(f"the resumed {WHAT[kind]}")
        return start_again(run, kind, notes)
    if refused := sorted(name for name, words in failed.items() if REFUSED.search(words)):
        raise StepFailed(f"{line}: {len(refused)} files were refused as changed, such as {refused[0]}: {failed[refused[0]]}")
    if kept:
        silent = sorted(set(kept) - set(failed))
        raise StepFailed(f"{line}: {len(kept)} files were not replaced" + (f", and the job does not say so for {', '.join(silent[:20])}" if silent else f", such as {kept[0]}: {failed[kept[0]]}"))
    run.world.put(place, folder, want)
    if kind == "move":
        run.world.drop("phone", f"restart/{kind}")
        if run.phone.exists(f"{WORK}/restart/{kind}"):      # only its files were moved
            run.world.expected["phone"][f"restart/{kind}"] = DIR
    world_check_first(run, line, notes, 0, f"the resumed {WHAT[kind]}")
    if done_of(line) != (FILES, FILES):
        raise StepFailed(f"not all {FILES} files: {line}")


def tree_of(run, place, folder):
    """What this folder holds now."""
    if place == "phone":
        return run.phone.tree(f"{WORK}/{folder}") if run.phone.exists(f"{WORK}/{folder}") else {}
    return {path.removeprefix(f"{folder}/"): value for path, value in run.server_tree(place).items() if path.startswith(f"{folder}/")}


def forget_parts(run, kind):
    """The unfinished part of a paused job goes when the job goes on."""
    place, folder, _ = target_of(run, kind)
    for path in leftovers(run.world.expected[place]):
        if path.startswith(f"{folder}/"):
            del run.world.expected[place][path]
            run.world.known.discard((place, path))


def start_again(run, kind, notes):
    """What the job's words tell the user to do. Then every file must be the new one."""
    app = run.app
    _, folder, address = target_of(run, kind)
    app.clear_jobs()
    Side(run, 2, "phone", SHOWN_WORK).show(folder)
    Side(run, 1, "phone", SHOWN_WORK).show(f"restart/{kind}")
    app.select_all(FILES)
    title = app.transfer([str(number) for number in range(FILES)], address)
    line = app.finish(title, lambda path: ("Replace", True), 900)
    run.world.put("phone", folder, hashes(files_of(kind)))
    world_check_first(run, line, notes, 0, "the same copy again")
    if done_of(line) != (FILES, FILES):
        raise StepFailed(f"the same copy again did not take all {FILES} files: {line}")


def restart_after(run):
    app, state = run.app, json.loads((run.before / STATE).read_text())
    with run.step("T-restarted", "The phone was restarted, and every file of the jobs that wait is whole"):
        restarted(run, state)
        run.watch("sftp")
        run.world.remember(run.world.actual)          # the parts of the paused jobs
        for kind in LATER:                            # the other job is over
            whole(run, kind, run.world.part("phone", f"restart/{kind}"), run.world.part(*TARGET[kind]))
    with run.step(f"T-{AT_ONCE}-ended", f"All {FILES} files of the {WHAT[AT_ONCE]} are there, and none was refused", alone=True) as notes:
        app.start()
        if run_line(run, AT_ONCE).startswith("Paused"):
            resume(run, title_of(run, AT_ONCE))
        ends(run, AT_ONCE, state, notes)
    with run.step("T-times", "After the media scan: files of each job that waits have another change time than before, or the test proves nothing", alone=True) as notes:
        wait_for_scan(run, state, notes)
    for kind in LATER:
        with run.step(f"T-{kind}-resumed", f"Resume: all {FILES} files of the {WHAT[kind]} are there, and none was refused", alone=True) as notes:
            app.clear_jobs()
            resume_kind(run, kind, state)
            ends(run, kind, state, notes)


def wait_for_scan(run, state, notes):
    """Wait until every job that waits has files with another change time that it did not take yet. All that differ go into the evidence."""
    end = run.device.clock() + SCAN
    while True:
        lines, waiting, found = [], {}, {}
        for kind in WHAT:
            # Of the job that replaces files, the older ones count.
            old, now = (state["older"], change_times(run, TARGET[kind][1])) if kind == "replace" else (state["jobs"][kind]["planned"], change_times(run, f"restart/{kind}"))
            there, want = run.world.part(*TARGET[kind]), hashes(files_of(kind)) if kind == "replace" else {}
            done = {name for name in there if kind != "replace" or there[name] == want.get(name)}
            found[kind] = differing(old, now)
            waiting[kind] = [name for name in found[kind] if name not in done]
            lines += [f"{kind} {name} planned {old[name]} now {now[name]} {'done' if name in done else 'waiting'}" for name in found[kind]]
        missing = [WHAT[kind] for kind in LATER if not waiting[kind]]
        if not missing or run.device.clock() > end:
            break
        run.device.pause(5)
    notes += [f"{what}: {len(found[kind])} files differ, {len(waiting[kind])} of them still wait" for kind, what in WHAT.items()]
    notes.append(f"{uptime(run):.0f} s after the start of the phone")
    (run.folder / TIMES).write_text("\n".join([f"differ {min(len(waiting[kind]) for kind in LATER)}", *lines]) + "\n")
    if missing:
        raise Unclear(f"not tested: no file that waits for the {', '.join(missing)} had another change time. Do it again with new files")
