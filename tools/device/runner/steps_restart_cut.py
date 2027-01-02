# SPDX-License-Identifier: AGPL-3.0-or-later
"""Two copies on the phone that replace one large file each, cut off while the older file has only its hidden backup name.

The app reads the new file back before it deletes the older one. With a large file that takes some seconds. One job is paused in them, and
then the phone is restarted. The other one still runs when the phone restarts. The runner never restarts the phone: it says when, and who started it does it.
"""
import json
import random
import re

from app import FINISHED
from checks import Unclear, quote
from phone import SHOWN_WORK, WORK
from steps_large import free_gib
from steps_transfers import Side
from world import FilesLost, StepFailed

BIG = "big"                    # the folder of these files. The other steps don't read it, because that takes minutes
NAME = "big.bin"
SIZES = {"paused": 6144, "running": 8192}      # MB. The restart takes seconds to stop the app, so that file is larger
NEEDS = 32                     # GiB of free space
TRIES = 3
WAIT = 900                     # seconds until the older file is aside
RUNNING = "running.json"
SIGNAL = "RESTART THE PHONE NOW"
INTERRUPTED = re.compile(r"Interrupted publication\. Check .*Source kept\.")


def folder_of(kind, number):
    return f"{BIG}/cut-{kind}-{number}"


def title_of(kind, number):
    return f'Copy "{NAME}" → {SHOWN_WORK}/{folder_of(kind, number)}'


def tree(run, folder):
    return run.phone.tree(f"{WORK}/{folder}", timeout=900)


def make_sources(run):
    """The two new files. Gives their hashes."""
    free = free_gib(run)
    if free < NEEDS:
        raise Unclear(f"not tested: the phone has {free:.0f} GiB of free space, and the large files need {NEEDS}")
    for kind, size in SIZES.items():
        run.phone.make_folder(f"{WORK}/{BIG}/{kind}")
        run.phone.make_big(f"{WORK}/{BIG}/{kind}/{NAME}", size)
    return {kind: tree(run, f"{BIG}/{kind}")[NAME] for kind in SIZES}


def start(run, kind, number):
    """Put an older file there, and start the copy that replaces it. Gives the older file's hash."""
    app, d, folder = run.app, run.device, folder_of(kind, number)
    run.phone.put(f"{WORK}/{folder}", {NAME: random.Random(folder).randbytes(500_000)})
    old = tree(run, folder)[NAME]
    app.clear_jobs()
    Side(run, 2, "phone", SHOWN_WORK).show(folder)
    Side(run, 1, "phone", SHOWN_WORK).show(f"{BIG}/{kind}")
    app.select([NAME])
    app.transfer([NAME], f"{SHOWN_WORK}/{folder}")
    d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older file", 60)
    app.answer_conflict(d.last, lambda path: ("Replace", False))
    return old


def wait_until_aside(run, folder):
    """{name: size} at the moment when the older file has its backup name, or None. It looks on the phone itself, without a pause."""
    text = run.phone.shell(f"cd {quote(f'{WORK}/{folder}')} && end=$(($(date +%s) + {WAIT})); while [ $(date +%s) -lt $end ]; do "
                           "for each in .fx-backup-*; do [ -e \"$each\" ] && { find . -type f -exec stat -c '%s|%n' {} + ; exit 0; }; done; done; echo over", timeout=WAIT + 60)
    found = {name.removeprefix("./"): int(size) for size, _, name in (line.partition("|") for line in text.splitlines()) if name}
    return found if any(name.startswith(".fx-backup-") for name in found) else None


def pause_while_aside(run, new, notes):
    """The first job. Gives what the second run has to know."""
    app, d = run.app, run.device
    for number in range(1, TRIES + 1):
        folder, title = folder_of("paused", number), title_of("paused", number)
        old = start(run, "paused", number)
        app.page("Jobs")
        d.until(lambda screen: (app.job(screen, title) or "").startswith("Running") and screen.has("Pause"), "the job to run", 60)
        button = d.steady(lambda screen: screen.find("Pause", which=0), "Pause").middle
        seen = wait_until_aside(run, folder)
        d.press_at(*button)
        line = d.until(lambda screen: (now := app.job(screen, title)) and now.startswith(("Paused", *FINISHED)) and now, "the job to pause or to end", 300)
        files = record(run, "paused", folder, old, new)
        if seen and line.startswith("Paused") and any(name.startswith(".fx-backup-") for name in files):
            notes += [f"try {number}: {line}", *told("before the restart", files, old, new)]
            return {"folder": folder, "title": title, "old": old, "new": new, "before": told("before the restart", files, old, new)}
        notes.append(f"try {number} missed the moment: {line}, {', '.join(sorted(files))}")
        if line.startswith("Paused"):
            resume_top(run, title)
            app.finish(title, seconds=900)
        if tree(run, folder).get(NAME) != new:
            raise StepFailed("the Replace ended without the new file under its name")
        run.phone.remove(f"{WORK}/{folder}")
    raise Unclear(f"not tested: the moment was missed {TRIES} times")


def resume_top(run, title):
    d = run.device
    screen = d.look()
    d.press_at(*screen.find("Resume", which=0, below=min(node.box[1] for node in screen.all(title))).middle)


def last_before_restart(run, new):
    """The second job. When the older file is aside, it says so on the standard output, and nothing touches the phone after that."""
    app, tried = run.app, []
    while run.phone.exists(f"{WORK}/{folder_of('running', len(tried) + 1)}"):
        tried.append(len(tried) + 1)
    number = len(tried) + 1
    with run.step("T-running", "A large Replace runs, and the older file is aside. Now the phone must restart") as notes:
        for earlier in tried:             # a try that the restart missed. Its job goes on by itself now, and ends
            app.page("Jobs")
            if app.job(run.device.look(), title_of("running", earlier)):
                notes.append(f"try {earlier} ended now: {app.finish(title_of('running', earlier), lambda path: ('Replace', False), 1800)}")
            missed = f"{WORK}/{folder_of('running', earlier)}"
            for each in run.phone.shell(f"ls -A {quote(missed)}").split():
                run.phone.remove(f"{missed}/{each}")      # room for the next one. The empty folder counts the tries
        old, folder = start(run, "running", number), folder_of("running", number)
        seen = wait_until_aside(run, folder)
        if not seen:
            raise Unclear(f"not tested: try {number} ended, and the older file was not seen aside")
        print(SIGNAL, flush=True)
        shown = [f"{name}, {size} bytes" for name, size in sorted(seen.items())]
        notes.append(f"try {number}: {'; '.join(shown)}. There is no time to hash them now")
        (run.folder / RUNNING).write_text(json.dumps({"folder": folder, "title": title_of("running", number), "old": old, "new": new, "before": [f"at the restart: {each}" for each in shown]}))


def record(run, kind, folder, old, new):
    """{name: (size, hash)} of every file there, and of the source."""
    sizes = run.phone.shell(f"cd {quote(f'{WORK}/{folder}')} && find . -type f -exec stat -c '%s|%n' {{}} +", timeout=120)
    size = {name.removeprefix("./"): int(number) for number, _, name in (line.partition("|") for line in sizes.splitlines()) if name}
    return {name: (size.get(name), value) for name, value in tree(run, folder).items()}


def told(when, files, old, new):
    return [f"{when}: {name}, {size} bytes, {value[:16]}…: {'the older file' if value == old else 'the new file' if value == new else 'INCOMPLETE'}" for name, (size, value) in sorted(files.items())]


def after_restart(run, jobs, notes):
    """Every file as the restart left it, before the app is opened. The app goes on by itself with a job that was running.
    That one can also have come to its end during the restart. The paused one can't."""
    for kind, job in jobs.items():
        files = record(run, kind, job["folder"], job["old"], job["new"])
        job["after"] = told("after the restart", files, job["old"], job["new"])
        job["aside"] = any(name.startswith(".fx-backup-") for name in files)
        notes += [f"{kind}: {each}" for each in [*job["before"], *job["after"]]]
        if job["old"] not in [value for _, value in files.values()] and (kind == "paused" or job["aside"] or files.get(NAME, ("", ""))[1] != job["new"]):
            raise FilesLost(f"the older file of the {kind} Replace is not complete any more: {'; '.join(job['after'])}")


def judge_cut(run, kind, job, words, notes):
    """The older file, the new one and the source are complete, and the job's words name the places."""
    files = record(run, kind, job["folder"], job["old"], job["new"])
    by = {what: [name for name, (_, value) in files.items() if value == job[what]] for what in ("old", "new")}
    rows = told("after Resume", files, job["old"], job["new"])
    source = tree(run, f"{BIG}/{kind}").get(NAME)
    notes += [*job["before"], *job["after"], *rows, f"the source is {'complete' if source == job['new'] else 'NOT COMPLETE'}", f"the job says: {words or 'nothing'}"]
    write = "\n".join([*job["before"], *job["after"], *rows, f"the job says: {words}"])
    (run.folder / f"cut-{kind}.txt").write_text(write + "\n")
    if not by["old"] or source != job["new"]:
        raise FilesLost(f"{'the older file' if not by['old'] else 'the source'} is not complete anywhere: {'; '.join(rows)}")
    if not by["new"]:
        raise StepFailed("the new file is not complete at the destination")
    if len(files) != 2:
        raise StepFailed(f"only the older file and the new one may be at the destination: {'; '.join(rows)}")
    if not words or not INTERRUPTED.search(words):
        raise StepFailed(f"the job does not say that the file was interrupted: {words}")
    if missing := [names[0] for names in by.values() if not any(name in words for name in names)]:
        raise StepFailed(f"the job does not name {', '.join(missing)}: {words}")
    hidden = [name for name in (by["old"][0], by["new"][0]) if name.startswith(".")]
    notes.append(f"to get both files, a user has to turn on Show hidden entries in Settings, and rename {' and '.join(hidden)}" if hidden else "both files can be seen")
