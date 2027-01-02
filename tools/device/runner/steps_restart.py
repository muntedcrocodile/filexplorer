# SPDX-License-Identifier: AGPL-3.0-or-later
"""Sections "restart-before", "restart-last" and "restart-after": four paused jobs over a restart of the phone, and two large ones that it cuts off.

At the first start after a file was made, Android's media scan gives the file a new change time, half a minute or more after the start.
At some restarts the number of the storage changes too. Neither says that somebody changed a file, so every job must come to its end.
Somebody restarts the phone before "restart-after". The runner never does.
"""
import json
import random
import re
from datetime import datetime

from app import FINISHED, WAITS
from checks import DIR, Unclear, leftovers, quote
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_connections import ensure, server_folder
from steps_release import done_of
from steps_restart_cut import BIG, INTERRUPTED, NAME, RUNNING, after_restart, judge_cut, last_before_restart, make_sources, pause_while_aside
from steps_restore import terminal_text
from steps_transfers import Side, hashes, in_bytes, put, world_check_first
from world import FilesLost, StepFailed

FILES = 100
# In the order in which they start, so the last is the first on the page. Each has its own files, and the place and the folder of its target.
WHAT = {"copy": "copy on the phone", "replace": "copy on the phone that replaces files", "move": "move to SFTP", "upload": "copy to SFTP"}
TARGET = {"copy": ("phone", "restart/copied"), "replace": ("phone", "restart/replaced"), "move": ("sftp", "moved"), "upload": ("sftp", "uploaded")}
# Bytes of every third file, so that the pause hits the middle. The copy to the server takes long enough for a change while it runs.
LARGE = {"copy": 6_000_000, "replace": 6_000_000, "move": 1_000_000, "upload": 3_000_000}
AT_ONCE = "upload"             # goes on at once after the restart
LATER = ["move", "copy", "replace"]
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
ASKS = r'"(.+)" already exists'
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
    state, run.apart = {"files": FILES, "jobs": {}, "aside": []}, BIG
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
        there, older = tree_of(run, "phone", TARGET["replace"][1]), hashes(older_files_of("replace"))
        state["aside"] = [name for name in older if any(there[path] == older[name] for path in leftovers(there))]
        notes.append(f"the pause cut off {', '.join(state['aside']) or 'no file'} of the {WHAT['replace']}")
        notes += [f"before the restart: {each}" for each in around(run, state["aside"], there)]
        state |= {"boot": run.phone.shell(BOOT).strip(), "storage": run.phone.shell(STORAGE).strip()}
        (run.folder / STATE).write_text(json.dumps(state))
    with run.step("T-large", "Two large files, for two copies that are cut off while the older file is aside", alone=True):
        state["large"] = make_sources(run)
    if "large" in state:
        with run.step("T-paused", "Pause a Replace of a large file while the older file is aside", alone=True) as notes:
            state["paused"] = pause_while_aside(run, state["large"]["paused"], notes)
    run.phone.force_stop()
    (run.folder / STATE).write_text(json.dumps(state))
    run.report.fact("Restart", "Now run restart-last with --before and this folder, restart the phone when it says so, and don't open the app. Then run restart-after "
                    "with --before and this folder, to which running.json of restart-last was copied, as soon as the phone answers.")


def restart_last(run):
    """The last thing before the restart: a Replace that still runs then."""
    state = json.loads((run.before / STATE).read_text())
    if "large" not in state:
        raise Unclear("not tested: restart-before did not make the large files")
    last_before_restart(run, state["large"]["running"])


# After the restart

def run_line_of(run, title):
    """The status line of this job on the Jobs page. A tap on Jobs asks every question again that was put off, so there is none on the page itself."""
    screen = run.device.look()
    if not (screen.has("Clear finished") and run.app.job(screen, title)):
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
    line, before = run_line(run, kind), state["jobs"][kind]["line"]
    if not line.startswith("Paused") or done_of(line) != done_of(before):
        raise StepFailed(f"the paused job did not wait: {before}, then {line}")
    allow(run, kind)
    resume(run, title_of(run, kind))


def allow(run, kind):
    """What the answers allow that were given before the restart. The step before may have been about another job, and the one that
    replaces files can go on by mistake while the plain copy runs."""
    app = run.app
    app.asked = [(f"{target_of(run, 'replace')[2]}/{name}", "Replace", False) for name in older_files_of("replace")] if kind in ("replace", "copy") else []
    app.destination, app.deleting = target_of(run, kind)[2], []
    app.start_of(title_of(run, kind))


def resume_at_once(run):
    """The first thing after the restart, so that the media scan can come while the job runs. If it does not, the runner gives some files
    that still wait another change time. Their contents and dates stay as they are."""
    state, kind, resumed = json.loads((run.before / STATE).read_text()), AT_ONCE, False
    run.apart, run.cut_jobs = BIG, cut_jobs(run)
    with run.step("T-cut-files", "The large files as the restart left them, before the app is opened. No older file is lost", alone=True) as notes:
        after_restart(run, run.cut_jobs, notes)
    with run.step("T-at-once", f"Resume the {WHAT[kind]} at once, and change times differ while it runs", alone=True) as notes:
        notes.append(restarted(run, state))
        folder, d = f"restart/{kind}", run.device
        run.app.start(relaunch=any(not job.get("aside") for job in run.cut_jobs.values()))      # a Replace that was not cut off can ask again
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
            notes.append(run.app.finish(title_of(run, kind), seconds=1800))


def touch(run, kind, old, notes):
    names, folder = sorted(old)[-TOUCHED:], f"restart/{kind}"
    run.phone.shell(f"cd {quote(f'{WORK}/{folder}')} && for f in {' '.join(map(quote, names))}; do touch -r \"$f\" \"$f\" || exit 1; done")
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


def ends(run, kind, state, notes, answer=None, later=False):
    """Follow the job to its end, and compare every file at both ends. With [later], the question of another job waits meanwhile."""
    app, title = run.app, title_of(run, kind)
    place, folder, address = target_of(run, kind)
    want, older = hashes(files_of(kind)), hashes(older_files_of(kind))
    forget_parts(run, kind)
    try:
        line = app.finish(title, answer, seconds=1800, later=later)
    except ScreenError as problem:
        raise StepFailed(f"{problem}") from None
    notes.append(line)
    source, target = tree_of(run, "phone", f"restart/{kind}"), tree_of(run, place, folder)
    kept = whole(run, kind, source, target)
    failed = {} if line.startswith("Completed ·") else failures(run, title)
    if kind == "replace":
        cut = cut_file(run, state, source, target, failed, notes)
        if failed and cut is not None:
            return some_kept(run, state, target, failed, kept, cut, line, notes)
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
    if kind != "replace" and done_of(line) != (FILES, FILES):
        raise StepFailed(f"not all {FILES} files: {line}")


def cut_file(run, state, source, target, failed, notes):
    """The file that the pause cut off while its older version was aside: its name, "" when there is none. The job keeps every version of it and
    says where they are. Gives None when the words don't fit any kept file, and the caller tells it."""
    want, older = hashes(files_of("replace")), hashes(older_files_of("replace"))
    for name, words in sorted(failed.items()):          # what somebody needs who reads the results
        there = {path: value for path, value in target.items() if path == name or path in words}
        notes.append(f"{name}: {words} Source {source.get(name, 'gone')[:16]}…; " + "; ".join(
            f"{path} {value[:16]}… is {'the older file' if value == older[name] else 'the new file' if value == want[name] else 'INCOMPLETE'}" for path, value in sorted(there.items())))
    if failed:
        (run.folder / "restart-not-replaced.txt").write_text("\n".join(f"{name}: {words}\n  source {source.get(name)}\n" + "".join(
            f"  {path} {value}\n" for path, value in sorted(target.items()) if path == name or path in words) for name, words in sorted(failed.items())))
    aside = state["aside"]
    if lost := [name for name in aside if older[name] not in target.values()]:
        raise FilesLost(f"the older {lost[0]}, which was aside at the pause, is not complete anywhere: {failed.get(lost[0], 'the job says nothing')}")
    said = [name for name, words in failed.items() if INTERRUPTED.search(words)]
    if wrong := [name for name in said if name not in aside]:
        raise StepFailed(f"the pause did not cut off {', '.join(wrong)}, but the job says: {failed[wrong[0]]}")
    if len(aside) > 1:
        raise StepFailed(f"one pause cut off {len(aside)} files: {', '.join(aside)}")
    for name in aside:
        words = failed.get(name, "")
        backup = next(path for path, value in target.items() if value == older[name])
        new = [path for path, value in target.items() if value == want[name]]
        if name not in said or backup not in words:
            raise StepFailed(f"the older {name} is {backup}, and the job does not say so: {words or 'nothing'}")
        if not any(path == name or path in words for path in new):
            raise StepFailed(f"the new {name} is not where the job says: {words}")
    return next(iter(aside), "")


def some_kept(run, state, target, failed, kept, cut, line, notes):
    """Some files were not replaced, and the job says so. Then the same copy again must take all others."""
    want, older = hashes(files_of("replace")), hashes(older_files_of("replace"))
    folder, rest = TARGET["replace"][1], {name: words for name, words in failed.items() if name != cut}
    if odd := sorted(name for name, words in rest.items() if not AGAIN.search(words)):
        kind = "were refused as changed" if any(REFUSED.search(rest[name]) for name in odd) else "failed"
        raise StepFailed(f"{line}: {len(odd)} files {kind}, such as {odd[0]}: {rest[odd[0]]}")
    if silent := sorted(set(kept) ^ set(rest)):
        raise StepFailed(f"{line}: the job and the files differ about {', '.join(silent[:20])}")
    now = change_times(run, folder) if rest else {}
    if same := sorted(set(rest) - set(differing(state["older"], {name: now[name] for name in rest if name in state["older"]}))):
        raise StepFailed(f"{line}: not replaced, although nothing about them changed: {', '.join(same[:20])}")
    hidden = {path: value for path, value in target.items() if cut and path in failed[cut] and path in leftovers(target)}
    names = {**want, **{name: older[name] for name in kept}}
    if cut and cut not in target:
        del names[cut]
    notes.append(f"{len(rest)} files were not replaced and have both versions; {'1 file was' if cut else 'no file was'} cut off by the pause")
    run.world.drop("phone", folder)
    run.world.put("phone", folder, names | hidden)
    run.world.known |= {("phone", f"{folder}/{path}") for path in hidden}
    run.world.check("the resumed copy that replaces files")
    if rest or cut and cut not in target:
        start_again(run, "replace", notes)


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


def close_question(run):
    """Put a question off that a step before left open. Nothing is answered."""
    d = run.device
    if d.look().matching(ASKS):
        d.pause(1)
        d.tap("Decide later")
        d.until(lambda screen: not screen.matching(ASKS), "the question to go away")


def look_at_question(run, state, notes):
    """The answer for all conflicts does not outlive the app, so the job asks again at the first file that waits. Put it off."""
    app, d, kind = run.app, run.device, "replace"
    title, address = title_of(run, kind), target_of(run, kind)[2]
    resume_kind(run, kind, state)

    def asked(screen):
        if found := screen.matching(ASKS):
            return found
        line = app.job(screen, title)
        if line and line.startswith(FINISHED):
            raise StepFailed(f"the job ended without the question: {line}")
        return None
    name = d.until(asked, "the question about the next older file", 60)[0][1]
    run.picture("restart-question", "The question that a copy asks again when it goes on after a restart of the phone")
    words = "\n".join(node.label for node in d.look().nodes)
    notes.append(f"it asks about {name}")
    if run.world.part("phone", TARGET[kind][1]).get(name) != hashes(older_files_of(kind)).get(name):
        raise StepFailed(f"it asks about {name}, which is not an older file that waits")
    if f"{address}/{name}" not in words:
        raise StepFailed(f"the question does not name the path {address}/{name}")
    for word, size in (("Existing", len(older_files_of(kind)[name])), ("Incoming", len(files_of(kind)[name]))):
        shown = re.search(rf"{word}: ([\d.,]+ \w+)", words)
        if not shown or abs(in_bytes(shown[1]) - size) > size / 20:
            raise StepFailed(f"{word} has {size} bytes, and the question says: {shown and shown[1]}")
    # Before the question the job came to the file that the pause cut off.
    target = tree_of(run, "phone", TARGET[kind][1])
    if lost := [each for each in state["aside"] if hashes(older_files_of(kind))[each] not in target.values()]:
        raise FilesLost(f"the older {lost[0]}, which was aside at the pause, is not complete anywhere")
    d.pause(1)                # the question ignores taps at first
    d.tap("Decide later")
    d.until(lambda screen: not screen.matching(ASKS), "the question to go away")
    notes.append(still_asks(run))


def still_asks(run):
    """The Jobs page shows the job that waits for an answer. Gives its line; its numbers are old until the job goes on."""
    title = title_of(run, "replace")
    return run.device.until(lambda screen: screen.has("Answer…") and (line := run.app.job(screen, title)) and line.startswith("Waiting for your choice") and line,
                            "the job that waits for an answer on the Jobs page")


def answer_all(run, state, notes):
    """Answer the question that was put off, for all files. The job must not ask a second time."""
    app, d = run.app, run.device
    close_question(run)
    line = run_line(run, "replace")
    if line.startswith("Paused"):               # the step before did not come to the question
        resume_kind(run, "replace", state)
    elif not d.look().matching(ASKS):
        d.tap("Answer…", which=0)
    allow(run, "replace")
    d.until(lambda screen: screen.matching(ASKS), "the question", 60)
    app.answer_conflict(d.last, lambda path: ("Replace", True))

    def again(path):
        raise StepFailed(f"the job asks a second time, about {path}, although the answer was for all")
    ends(run, "replace", state, notes, again)


def cut_jobs(run):
    """The two jobs over one large file each, as the runs before the restart wrote them down."""
    state = json.loads((run.before / STATE).read_text())
    jobs = {"paused": state["paused"]} if state.get("paused") else {}
    if (run.before / RUNNING).is_file():
        jobs["running"] = json.loads((run.before / RUNNING).read_text())
    return jobs


def restart_after(run):
    app, state = run.app, json.loads((run.before / STATE).read_text())
    run.apart, jobs = BIG, run.cut_jobs or cut_jobs(run)
    with run.step("T-restarted", "The phone was restarted, and every file of the jobs that wait is whole") as notes:
        restarted(run, state)
        run.watch("sftp")
        run.world.remember(run.world.actual)          # the parts of the paused jobs
        for kind in LATER:                            # the other job is over
            whole(run, kind, run.world.part("phone", f"restart/{kind}"), run.world.part(*TARGET[kind]))
        notes += [f"after the restart: {each}" for each in around(run, state["aside"], run.world.part(*TARGET["replace"]))]
    with run.step(f"T-{AT_ONCE}-ended", f"All {FILES} files of the {WHAT[AT_ONCE]} are there, and none was refused", alone=True) as notes:
        app.start()
        if run_line(run, AT_ONCE).startswith("Paused"):
            resume(run, title_of(run, AT_ONCE))
        ends(run, AT_ONCE, state, notes)
        run.ended.add(AT_ONCE)
    for kind, what in (("running", "still ran when the phone restarted"), ("paused", "was paused before the restart")):
        with run.step(f"T-cut-{kind}", f"A large Replace that {what} while the older file was aside: both files are complete, and the job says where", alone=True) as notes:
            if not (job := jobs.get(kind)) or not job.get("aside"):
                raise Unclear("not tested: the moment was missed. " + ("; ".join([*job["before"], *job.get("after", ())]) if job else "Nothing was cut off"))
            close_question(run)
            line = run_line_of(run, job["title"])
            if line.startswith("Paused"):
                if kind == "running":
                    raise StepFailed(f"the job that ran does not go on: {line}")
                resume(run, job["title"])
            notes.append(app.finish(job["title"], seconds=900))
            judge_cut(run, kind, job, failures(run, job["title"]).get(NAME), notes)
    with run.step("T-times", "After the media scan: files of each job that waits have another change time than before, or the test proves nothing", alone=True) as notes:
        wait_for_scan(run, state, notes)
    with run.step("T-move-resumed", f"Resume: all {FILES} files of the {WHAT['move']} are there, and none was refused", alone=True) as notes:
        close_question(run)
        app.clear_jobs()
        resume_kind(run, "move", state)
        ends(run, "move", state, notes)
        run.ended.add("move")
    with run.step("T-question", "Resume of the copy that replaces files asks again. The question names the file, its path and both sizes, and Decide later leaves it waiting", alone=True) as notes:
        close_question(run)
        app.clear_jobs()
        look_at_question(run, state, notes)
    with run.step("T-copy-resumed", f"Resume while that question waits: all {FILES} files of the {WHAT['copy']} are there, and none was refused", alone=True) as notes:
        close_question(run)
        resume_kind(run, "copy", state)
        ends(run, "copy", state, notes, later=True)
        run.ended.add("copy")
        close_question(run)
        notes.append(f"the other job: {still_asks(run)}")
    with run.step("T-replace-resumed", "One answer for all: the copy that replaces files takes all that it may, and says where both versions of the others are", alone=True) as notes:
        answer_all(run, state, notes)
        run.ended.add("replace")
    with run.step("T-all-files", "At the end: every source, copy and original of all four jobs by its SHA-256", alone=True) as notes:
        all_files(run, state, notes)


def all_files(run, state, notes):
    """The phone and the server are read once more, whatever the steps before found."""
    problems = []
    for kind in WHAT:
        place, folder, _ = target_of(run, kind)
        source, target, want, older = tree_of(run, "phone", f"restart/{kind}"), tree_of(run, place, folder), hashes(files_of(kind)), hashes(older_files_of(kind))
        kept = whole(run, kind, source, target)
        new = [name for name in want if target.get(name) == want[name]]
        parts = {path: value for path, value in target.items() if path in leftovers(target)}
        originals = [path for path, value in parts.items() if value in older.values()]
        notes.append(f"{WHAT[kind]}: {len(source)} sources, {len(new)} copies" + (f", {len(kept) + len(originals)} older files" if older else "") + " are complete")
        if lost := [name for name in state["aside"] if kind == "replace" and older[name] not in target.values()]:
            raise FilesLost(f"the older {lost[0]} is not complete anywhere")
        if kind not in run.ended:
            notes.append(f"the {WHAT[kind]} did not come to its good end, so it only counts that nothing is lost")
        elif len(new) != FILES or source and kind == "move":
            problems.append(f"{WHAT[kind]}: {len(new)} of {FILES} copies are complete, and {len(source)} sources are left")
    if problems:
        raise StepFailed("; ".join(problems))


def around(run, names, target):
    """What lies in the folder for each of [names] that was cut off: under its name, and every hidden file."""
    want, older = hashes(files_of("replace")), hashes(older_files_of("replace"))
    sizes = {name: len(data) for name, data in files_of("replace").items()}
    return [f"{name}: {path} {value[:16]}… is " + (f"the older file, {len(older_files_of('replace')[name])} bytes" if value == older[name] else f"the new file, {sizes[name]} bytes" if value == want[name] else "INCOMPLETE")
            for name in names for path, value in sorted(target.items()) if path == name or path in leftovers(target)]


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
