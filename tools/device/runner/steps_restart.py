# SPDX-License-Identifier: AGPL-3.0-or-later
"""Sections "restart-before" and "restart-after": two paused jobs over a restart of the phone.

Android can show an earlier change time for a file that was just written, and the right one only after a restart. A job
that was planned before it must still take the file. Somebody restarts the phone between the two sections. The runner never does.
"""
import json
import random
import re
from datetime import datetime

from checks import DIR, Unclear, below, leftovers, quote
from phone import SHOWN_WORK, WORK
from steps_connections import ensure, server_folder
from steps_release import done_of
from steps_restore import terminal_text
from steps_transfers import Side, hashes, put, world_check_first
from world import FilesLost, StepFailed

FILES = 300
LARGE = {"copy": 3_000_000, "move": 100_000}     # bytes of every third file, so that the job can be paused in the middle
SETTLE = 10                    # seconds between the last write and the job. The app refuses files that are younger than about 3 s
STATE = "restart.json"
RESTART_FILES = (STATE,)
TIMES = "restart-times.txt"
BOOT = "cat /proc/sys/kernel/random/boot_id"
RECORDS = 'for f in ~/../jobs/*.json; do cat "$f"; echo; done'
WHAT = {"copy": "copy on the phone", "move": "move to SFTP"}


def files_of(kind):
    source = random.Random(f"restart-{kind}")
    return {f"file{number:03}.bin": source.randbytes(LARGE[kind] if number % 3 == 0 else 660) for number in range(FILES)}


def target_of(run, kind):
    """(the place, the folder there, its address in the app)"""
    if kind == "copy":
        return "phone", "restart/copied", f"{SHOWN_WORK}/restart/copied"
    return "sftp", "moved", f"{run.servers['sftp'].address}/auto/moved"


def title_of(run, kind):
    return f"{kind.capitalize()} {FILES} items → {target_of(run, kind)[2]}"


def change_times(run, kind):
    """{name: change time in ms} of the files that are still at the source, as the phone tells it now."""
    text = run.phone.shell(f"cd {quote(f'{WORK}/restart/{kind}')} && stat -c '%z|%n' *", timeout=120)
    found = {}
    for line in filter(None, text.splitlines()):
        match = re.fullmatch(r"(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\.(\d{3})\d* ([+-]\d{4})\|(.+)", line.strip())
        if not match:
            raise Unclear(f"unexpected answer about a change time: {line[:120]}")
        found[match[4]] = int(datetime.strptime(f"{match[1]} {match[3]}", "%Y-%m-%d %H:%M:%S %z").timestamp()) * 1000 + int(match[2])
    return found


def planned(text, title, folder):
    """(when the job was made, {name: the change time it noted}) for the job [title], from the app's records. Times are in ms."""
    created, times, inside = None, {}, False

    def collect(value):
        if isinstance(value, dict):
            path = (value.get("location") or {}).get("path", "") if isinstance(value.get("location"), dict) else ""
            if value.get("type") == "FILE" and path.rpartition("/")[0].endswith(folder) and isinstance(value.get("changed"), int):
                times.setdefault(path.rpartition("/")[2], value["changed"])
            for each in value.values():
                collect(each)
        elif isinstance(value, list):
            for each in value:
                collect(each)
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
                created = entry.get("created") if inside else created
            if inside:
                collect(entry)
    if not created or len(times) != FILES:
        raise Unclear(f"the app's record of {title!r} has {len(times)} of {FILES} change times")
    return created, times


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


def restart_before(run):
    state = {"files": FILES, "jobs": {}}
    with run.step("T-files", f"{FILES} new files for a copy and for a move, and {SETTLE} s without a change"):
        ensure(run, "sftp")
        server_folder(run, "sftp")
        run.watch("sftp")
        put(run, "restart/copied", {})
        for kind in WHAT:
            put(run, f"restart/{kind}", files_of(kind))
        run.world.check("fixtures")
        run.device.pause(SETTLE)
    for kind in WHAT:
        with run.step(f"T-{kind}", f"Pause a {WHAT[kind]} of {FILES} files after some of them") as notes:
            start_and_pause(run, kind, notes)
    with run.step("T-record", "The change times that the jobs noted, from the app's own record") as notes:
        run.app.page("Explore")
        text = terminal_text(run, RECORDS, "jobs")
        for kind in WHAT:
            created, times = planned(text, title_of(run, kind), f"/restart/{kind}")
            shown = change_times(run, kind)
            state["jobs"][kind] = {"created": created, "planned": times, "line": run_line(run, kind)}
            notes.append(f"{WHAT[kind]}: planned {(created - max(times.values())) / 1000:.1f} s after the last change; "
                         f"{sum(times[name] != now for name, now in shown.items())} of {len(shown)} change times differ already now")
        state["boot"] = run.phone.shell(BOOT).strip()
        run.phone.force_stop()
        (run.folder / STATE).write_text(json.dumps(state))
        run.report.fact("Restart", "Now restart the phone and unlock it, don't open the app, then run restart-after with --before and this folder.")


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


def halves(run, kind):
    """What a paused job may have at both ends: each file is whole, and a moved one is at least at one of them."""
    want = hashes(files_of(kind))
    place, folder, _ = target_of(run, kind)
    source, target = run.world.part("phone", f"restart/{kind}"), run.world.part(place, folder)
    if wrong := sorted(name for name, value in [*source.items(), *target.items()] if name not in leftovers({name: value}) and want.get(name) != value):
        raise FilesLost(f"changed while the job was paused: {', '.join(wrong[:20])}")
    if gone := sorted(name for name in want if name not in source and (kind == "copy" or name not in target)):
        raise FilesLost(f"gone while the job was paused: {', '.join(gone[:20])}")
    return want, target


def restart_after(run):
    app, state = run.app, json.loads((run.before / STATE).read_text())
    with run.step("T-restarted", "The phone was restarted, and every file is whole"):
        if run.phone.shell(BOOT).strip() == state["boot"]:
            raise Unclear("not tested: the phone was not restarted")
        run.watch("sftp")
        done = {kind: halves(run, kind)[1] for kind in WHAT}
        for place, tree in run.world.expected.items():       # the unfinished parts of the paused jobs go when they go on
            for path in leftovers(tree):
                del tree[path]
    with run.step("T-times", "Before Resume: at least one file has another change time than the job noted, or the test proves nothing", alone=True) as notes:
        count, lines = 0, []
        for kind in WHAT:
            old, now = state["jobs"][kind]["planned"], change_times(run, kind)
            other = {name: now[name] - old[name] for name in sorted(now) if now[name] != old[name]}
            waiting = [name for name in other if name not in done[kind]]
            count += len(waiting)
            notes.append(f"{WHAT[kind]}: {len(other)} of {len(now)} differ, {len(waiting)} of them not yet {'moved' if kind == 'move' else 'copied'}"
                         + (f", by {min(other.values())} to {max(other.values())} ms" if other else ""))
            lines += [f"{kind} {name} planned {old[name]} now {now[name]} {'waiting' if name in waiting else 'done'}" for name in other]
        (run.folder / TIMES).write_text("\n".join([f"differ {count}", *lines]) + "\n")
        if not count:
            raise Unclear("not tested: no file that was left had another change time. Do it again with new files")
    app.start(relaunch=True)
    for kind in WHAT:
        with run.step(f"T-{kind}-resumed", f"Resume: all {FILES} files of the {WHAT[kind]} are there, and none was refused", alone=True) as notes:
            title = title_of(run, kind)
            place, folder, address = target_of(run, kind)
            line = run_line(run, kind)
            if not line.startswith("Paused") or done_of(line) != done_of(state["jobs"][kind]["line"]):
                raise StepFailed(f"the paused job did not wait: {state['jobs'][kind]['line']}, then {line}")
            app.asked, app.destination, app.deleting = [], address, []
            app.start_of(title)
            want = hashes(files_of(kind))
            resume(run, title)
            line = app.finish(title, seconds=1800)
            run.world.put(place, folder, want)
            if kind == "move":
                run.world.drop("phone", f"restart/{kind}")
                if run.phone.exists(f"{WORK}/restart/{kind}"):      # only its files were moved
                    run.world.expected["phone"][f"restart/{kind}"] = DIR
            world_check_first(run, line, notes, 0, f"the resumed {WHAT[kind]}")
            if done_of(line) != (FILES, FILES) or len(below(run.world.expected[place], folder)) != FILES:
                raise StepFailed(f"not all {FILES} files: {line}")
