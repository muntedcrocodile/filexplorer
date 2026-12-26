# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "restore": bring the app's data back from a backup, exactly as the written steps say, and compare it.

What must be there is read from a private file (see README.md). This section works by text and state only:
no picture is taken and no screen is kept, because the data may be somebody's own.
"""
import json
import posixpath
import re
from contextlib import contextmanager

from app import FINISHED, STATUS
from checks import DIR, OTHER, Unclear, losses, quote, without
from datacopy import type_command
from phone import FIXTURES, WORK
from screen import ScreenError
from steps_release import to_drafts
from world import FilesLost, StepFailed

# The step as it is written for the user. It names the backup, so it can only be typed in the app, never sent over adb.
RESTORE = "cd ~/../.. && B=/sdcard/Download/filexplorer-backup.tar && tar -xpf $B ./files && tar -xpf $B ./shared_prefs && tar -xpf $B ./no_backup"
ACCESS = "Allow access to manage all files"
SETTINGS_APP = "com.android.settings"
FAMILY = "dev.muntedcrocodile.filexplorer"
NEEDED = ("tabs", "bookmarks", "view", "time format", "presets", "edit limit", "connections", "host keys", "draft characters", "finished jobs", "paused", "home folder", "home")
TIME = "strftime format"
MINUTE = 60
# The app's own record of each job: the first line that has "{" is the whole job, and the last one has its newest state.
RECORDS = "for f in ~/../jobs/*.json; do head -n 2 \"$f\"; echo; tail -n 1 \"$f\"; echo; echo --; done"
TEST_FOLDERS = tuple(f"{top}/{FIXTURES.rpartition('/')[2]}/" for top in ("/sdcard", "/storage/emulated/0"))
PLAIN_NAME = re.compile(r"[A-Za-z0-9_.-][A-Za-z0-9_. -]*")


def read_expected(path):
    """What the restored app must hold. A missing entry is refused, so that nothing is silently left out."""
    data = json.loads(path.read_text())
    if missing := [name for name in NEEDED if name not in data]:
        raise ValueError(f"{path.name} has no {', '.join(missing)}")
    folder = data["home folder"]              # it becomes a part of a shell line
    if not isinstance(folder, str) or not PLAIN_NAME.fullmatch(folder) or folder in (".", ".."):
        raise ValueError("\"home folder\" must be the name of one folder, with only letters, digits, spaces, dots, dashes and underscores")
    return data


def joined(seen, now):
    """Add the rows of the next look at a scrolled list to those [seen] before. The two looks overlap."""
    for overlap in range(min(len(seen), len(now)), 0, -1):
        if seen[-overlap:] == now[:overlap]:
            return seen + now[overlap:]
    return seen + now


def scroll_through(d, rows):
    """Everything that [rows], a function of the screen, gives while the page is scrolled from its top to its end."""
    for _ in range(40):
        before = [(node.label, node.box) for node in d.look().nodes]
        d.run("scroll", "up", "0.5", check=False)
        d.pause(0.5)
        if [(node.label, node.box) for node in d.look().nodes] == before:
            break
    found = rows(d.last)
    for _ in range(80):
        before = [(node.label, node.box) for node in d.last.nodes]
        d.run("scroll", "down", "0.3", check=False)
        d.pause(0.5)
        if [(node.label, node.box) for node in d.look().nodes] == before:
            break
        found = joined(found, rows(d.last))
    return found


def bookmark_rows(screen):
    """(name, the whole row) of the bookmarks in the open tabs list, between the headings "Bookmarks" and "Tabs". Every place and
    bookmark has a button "New tab in" its name, and nothing else there has one, so no name can hide a bookmark."""
    heading = lambda name: next((node.box[1] for node in screen.nodes if re.fullmatch(rf"{name}(, \d+ tabs?( with the active one)?)?", node.label)), None)
    first, last = heading("Bookmarks"), heading("Tabs")
    if first is None and (last is not None or heading("Places") is not None):
        return []
    found = []
    for y, name in sorted((node.middle[1], match[1]) for node in screen.nodes if (match := re.fullmatch(r"New tab in (.+)", node.label))):
        if (first is None or y > first) and (last is None or y < last):
            rows = [(abs(node.middle[1] - y), node.label) for node in screen.nodes if node.label.startswith(f"{name}, ")]
            found.append((name, min(rows)[1] if rows else ""))
    return found


def job_rows(screen):
    """(title, status line) of every job whose title and status are both on the screen, from the top."""
    lines = sorted((node.box[1], node.label) for node in screen.nodes if re.fullmatch(STATUS, node.label))
    titles = sorted((node.box[1], node.label) for node in screen.nodes
                    if re.match(r"(Copy|Move|Delete|Extract|Create|SHA-)", node.label) and not re.search(rf", {STATUS}", node.label))
    found = []
    for y, line in lines:
        above = [title for at, title in titles if at < y]
        if above:
            found.append((above[-1], line))
    return found


def open_first(run):
    """Step 3: open the new app, and allow all files with the yellow bar."""
    app, d = run.app, run.device
    if app.tab_count(d.look()) != 1 or not d.last.has("Grant"):
        raise Unclear("this is not a freshly installed app: it should have one tab and ask for all-files access")
    d.tap("Grant", which=0, leaves=True)
    d.wait(ACCESS)
    if not d.last.control(d.last.find(ACCESS)).checked:
        d.tap(ACCESS, leaves=True)
        d.until(lambda screen: screen.control(screen.find(ACCESS)).checked, "the switch to be on", 5)
    d.back()
    app.page("Explore")
    d.until(lambda screen: screen.has("Refresh") and not screen.has("Grant"), "the app without the yellow bar")


def restore(run):
    """Step 4: the one line in the terminal, then Force stop in Android's settings, which list the app by its name."""
    app, d = run.app, run.device
    if others := set(run.phone.shell(f"pm list packages {FAMILY}").split()) - {f"package:{run.phone.package}"}:
        raise Unclear(f"another FileXplorer is installed, and Android's settings show the same name for both: {', '.join(sorted(others))}")
    app.page("Terminal")
    d.pause(5)
    app.allow_notifications()
    d.run("type", RESTORE)
    d.run("keyboard", "enter")
    d.pause(30)                   # what the terminal prints is drawn, not text, so the comparison tells whether it worked
    d.last = None
    d.run("open", SETTINGS_APP, "--relaunch")
    d.pause(2)
    d.seek("Apps")
    d.tap("Apps", which=0)
    d.pause(2)
    if not d.look().has("FileXplorer"):
        everything = d.until(lambda screen: screen.matching(r"See all \d+ apps"), "the list of all apps")
        d.tap(everything[0][0])
        d.pause(2)
    d.seek("FileXplorer", tries=60)
    d.tap("FileXplorer", which=0)
    d.wait("Force stop")
    d.tap("Force stop", which=0)
    d.wait("OK")
    d.tap("OK")
    d.pause(5)
    if run.phone.running():
        raise StepFailed("the app still runs after Force stop in Android's settings")


# The comparison

@contextmanager
def own_terminal(run):
    """The phone's own shell in a new tab, which is closed again so that the number of tabs is as before."""
    app, d = run.app, run.device
    app.new_tab()
    app.go_phone("/storage/emulated/0")
    app.page("Terminal")
    d.pause(5)
    app.allow_notifications()
    yield
    d.run("type", "exit")
    d.run("keyboard", "enter")
    d.pause(3)
    app.page("Explore")
    close_last_tab(run)


def terminal_text(run, command, name):
    """What [command] prints in the app's own terminal. It is private, so it is on shared storage only for a moment."""
    place, done = f"{WORK}/{name}.txt", f"{WORK}/{name}-done.txt"
    run.made += [place, done] if run.phone.exists(WORK) else [WORK, place, done]
    for old in (place, done):                 # of a run that was cut off; it would count as the answer to this command
        run.phone.remove(old)
    run.phone.make_folder(WORK)
    with own_terminal(run):
        type_command(run, f"{command} > {place}; echo $? > {done}", done, 60)
        text = run.phone.shell(f"cat {place}")
        run.remove_made()
    return text


def home_command(folder):
    return (f"cd ~/{quote(folder)} && {{ find . -exec stat -c '%a|%F|%Y|%n' {{}} \\; ; "
            f"find . -type l | while read -r l; do echo \"link|$(readlink \"$l\")|$l\"; done; "
            f"find . -type f -exec sha256sum {{}} \\; ; }}")


def home_state(run, folder):
    """Every file, folder and link below ~/[folder], read by the app's own terminal."""
    return parse_home(terminal_text(run, home_command(folder), "home"))


def check_only_test_files(run, title):
    """The one unfinished job must be the job [title], a copy from and to the test folders. The page Jobs does not
    show the folder that a job copies from, but the app's own record of it does."""
    unfinished = []
    try:
        for each in terminal_text(run, RECORDS, "jobs").split("\n--\n"):
            if entries := [json.loads(line[line.index("{"):]) for line in each.split("\n") if "{" in line]:
                if not entries[-1]["status"].startswith(tuple(word.upper() for word in FINISHED)):
                    unfinished.append(entries[0])
        if [job["title"] for job in unfinished] != [title]:
            raise Unclear("not resumed: the app's records do not have this paused job as the only unfinished one")
        kind, spec = unfinished[0]["kind"], unfinished[0]["spec"]
        copies = kind == "ops.transfer" and spec["move"] is False
        places = [*spec["sources"], spec["dest"]] if copies else []
        inside = [place["k"] == "local" and posixpath.normpath(place["path"]).startswith(TEST_FOLDERS) for place in places]
    except (ValueError, KeyError, TypeError, AttributeError) as problem:
        raise Unclear(f"not resumed: the app's record of a job cannot be read: {type(problem).__name__}") from None
    if not copies:
        raise Unclear("not resumed: the paused job is not a copy")
    if len(inside) < 2 or not all(inside):
        raise Unclear("not resumed: the paused job copies from or to a place outside the test folders")


def close_last_tab(run):
    """Close the tab that was opened for the terminal, so that the number of tabs is as before."""
    app, d = run.app, run.device
    count = app.tab_count(d.look())
    app.drawer()
    last = lambda screen: screen.matching(rf"{count}\. .*")
    for _ in range(40):
        if last(d.look()):
            break
        d.run("scroll", "down", "0.5", check=False)
        d.pause(0.5)
    row = d.steady(lambda screen: last(screen) and screen.find(last(screen)[0][0], which=-1), "the last tab")
    beside = [node for node in d.last.nodes if node.label.startswith("Close tab ") and node.box[1] <= row.middle[1] <= node.box[1] + node.box[3]]
    if not beside:
        raise ScreenError("the last tab has no button to close it")
    d.press_at(*beside[-1].middle)
    d.until(lambda screen: not last(screen), "the last tab to be closed")
    d.back()
    d.until(lambda screen: app.tab_count(screen) == count - 1, "one tab less")


def parse_home(text):
    """{path: [mode, kind, time or None, contents]}: the SHA-256 of a file, the target of a link, None for a folder."""
    found = {}
    for line in text.splitlines():
        if match := re.fullmatch(r"(\d+)\|([^|]+)\|(\d+)\|\./(.*)", line):
            kind = "folder" if match[2] == "directory" else "link" if match[2] == "symbolic link" else "file"
            found[match[4]] = [match[1], kind, int(match[3]) if kind == "file" else None, None]
        elif match := re.fullmatch(r"link\|(.*)\|\./(.*)", line):
            found[match[2]][3] = match[1]
        elif match := re.fullmatch(r"([0-9a-f]{64})  \./(.*)", line):
            found[match[2]][3] = match[1]
        elif not re.fullmatch(r"\d+\|directory\|\d+\|\.", line):
            raise Unclear("the list of the terminal's home has a line that cannot be read")
    return found


def compared(what, wanted, found, wrong, notes):
    if wanted != found:
        wrong.append(f"{what}: {found!r}, not {wanted!r}")
    else:
        notes.append(f"{what} right")


def view_state(run, wanted, limit):
    """What Settings says about each of [wanted]: check boxes, radio buttons, presets and the edit limit."""
    d = run.device
    run.app.settings("View")
    found = {}
    for label in wanted["view"]:
        d.seek(label)
        found[label] = bool(d.last.control(d.last.find(label)).checked)
    d.seek(TIME)
    time = next((word for word in d.last.field(TIME).words if "%" in word), None)
    presets = []
    for name in wanted["presets"]:
        try:
            d.seek(name)
            presets.append(name)
        except ScreenError:
            pass
    run.app.settings("Editor")
    d.until(lambda screen: scroll_to(d, screen, limit), "the edit limit")
    words = d.last.field(d.last.matching(limit)[0][0]).words
    run.app.page("Explore")
    return found, time, presets, next((int(word) for word in words if word.isdigit()), None)


def scroll_to(d, screen, pattern):
    if screen.matching(pattern):
        return True
    d.run("scroll", "down", "0.4", check=False)
    return False


def connection_state(run):
    """The names of the saved connections, and those of them that know their server's key."""
    app, d = run.app, run.device
    app.connections()
    found = scroll_through(d, lambda screen: [match[1] for match in screen.matching(r"Edit (.+)")])
    known = []
    for name in found:
        d.seek(f"Edit {name}")
        d.tap(f"Edit {name}")
        d.wait("Server address")
        try:
            d.seek("Server identity")
            d.run("scroll", "down", "0.2", check=False)
            d.pause(0.5)
            if d.look().containing("SHA256:"):
                known.append(name)
        except ScreenError:
            pass                  # only SFTP has this part
        d.tap("Close")
        d.wait("Add")
    run.app.to_files()
    return sorted(found), sorted(known)


def jobs_state(run):
    run.app.page("Jobs")
    run.device.wait("Clear finished")
    rows = scroll_through(run.device, job_rows)
    paused = [(title, line) for title, line in rows if line.startswith("Paused")]
    return sum(line.startswith(FINISHED) for _, line in rows), paused


def progress(line):
    found = re.search(r"(\d+)/(\d+) items?", line)
    if not found:
        raise Unclear("the job does not say how far it is")
    return {"done": int(found[1]), "total": int(found[2])}


def everything(run, wanted, paused, notes, home=True):
    """Compare all that the app shows with what must be there. [paused] is how far the paused job must be."""
    app, d, wrong = run.app, run.device, []

    def part(what, act):
        try:
            act()
        except (ScreenError, Unclear) as problem:
            wrong.append(f"{what}: {problem}")
            app.restart()

    def tabs():
        compared("tabs", wanted["tabs"], app.tab_count(d.look()), wrong, notes)

    def bookmarks():
        app.drawer()
        d.run("scroll", "top", check=False, timeout=60)
        d.look()
        compared("bookmarks", sorted(wanted["bookmarks"]), sorted(name for name, _ in scroll_through(d, bookmark_rows)), wrong, notes)
        d.back()
        app.closed_drawer()

    def view():
        found, time, presets, limit = view_state(run, wanted, r"Edit limit \(MiB.*\)")
        compared("view", wanted["view"], found, wrong, notes)
        compared("time format", wanted["time format"], time, wrong, notes)
        compared("presets", wanted["presets"], presets, wrong, notes)
        compared("edit limit", wanted["edit limit"], limit, wrong, notes)

    def connections():
        names, known = connection_state(run)
        compared("connections", sorted(wanted["connections"]), names, wrong, notes)
        compared("connections with a server key", sorted(wanted["host keys"]), known, wrong, notes)

    def draft():
        to_drafts(run)
        sizes = [int(match[1]) for match in d.look().matching(r"Saved .* · (\d+) characters · .*")]
        compared("characters of the drafts", [wanted["draft characters"]], sizes, wrong, notes)
        app.to_files()

    def jobs():
        finished, waiting = jobs_state(run)
        compared("finished jobs", wanted["finished jobs"], finished, wrong, notes)
        compared("paused jobs", [paused], [progress(line) for _, line in waiting], wrong, notes)
        app.page("Explore")

    def files():
        found = home_state(run, wanted["home folder"])
        lost = [f"{path}: {found.get(path)}, not {value}" for path, value in sorted(wanted["home"].items()) if found.get(path) != value]
        lost += [f"{path}: is new" for path in sorted(found.keys() - wanted["home"].keys())]
        compared("files in the terminal's home", [], lost, wrong, notes)
    parts = [("tabs", tabs), ("bookmarks", bookmarks), ("view", view), ("connections", connections), ("draft", draft), ("jobs", jobs)]
    for what, act in parts + ([("home", files)] if home else []):
        part(what, act)
    if wrong:
        raise StepFailed("; ".join(wrong))


def go_on_for_a_minute(run, notes):
    """Resume the paused job, and pause it again after a minute. Gives whether it is paused, and how far it is then."""
    app, d = run.app, run.device
    _, waiting = jobs_state(run)
    if len(waiting) != 1:
        raise Unclear(f"not resumed: there are {len(waiting)} paused jobs, not one")
    title, line = waiting[0]
    app.page("Explore")
    check_only_test_files(run, title)
    jobs_state(run)
    before = progress(line)
    app.asked, app.destination, app.deleting = [], title.rpartition(" → ")[2], []
    d.seek("Resume")
    d.tap("Resume", which=0)
    end = d.clock() + MINUTE
    ended = None
    while d.clock() < end and not ended:
        screen = d.look()
        if screen.matching(r'"(.+)" already exists'):
            app.answer_conflict(screen, lambda path: ("Skip", True))
            notes.append("it asked about files that exist, and Skip for all was the answer")
        elif screen.has("Answer…"):
            d.tap("Answer…")
        elif (now := app.job(screen, title)) and now.startswith(FINISHED):
            ended = now
        d.pause(1)
    if not ended:
        d.tap("Pause", which=0)
        ended = app.until_status(title, "Paused")
    now = progress(ended)
    notes.append(f"{before['done']} of {before['total']} before, then {ended}")
    if now["done"] <= before["done"]:
        raise StepFailed("the job did not go on")
    app.page("Explore")
    return ended.startswith("Paused"), now


def phone_files(run):
    found = without(run.phone.tree(FIXTURES, timeout=900), WORK[len(FIXTURES) + 1:])
    found.pop("test-work", None)
    return found


def changed_files(before, now):
    """Files that are gone or have other contents. New files are fine, because the job makes some."""
    return losses(*({"phone": tree} for tree in (before, before, now))) + [path for path, value in before.items() if value in (DIR, OTHER) and path not in now]


def bring_back(run):
    app = run.app
    with run.step("W1", "The other files on the phone are listed") as notes:
        wanted, before = read_expected(run.restored), phone_files(run)
        notes.append(f"{len(before)} files and folders that must stay as they are")
    with run.step("W2-open", "Step 3: the new app opens, and gets access to all files with the yellow bar"):
        open_first(run)
    with run.step("W2-restore", "Step 4: the one line in the terminal, then Force stop in Android's settings"):
        restore(run)
    with run.step("W3", "Step 5: tabs, bookmark, view, preset, limit, connections, draft, jobs and home are as they were", alone=True) as notes:
        app.start()
        app.page("Explore")
        everything(run, wanted, wanted["paused"], notes)
    far = wanted["paused"]
    with run.step("W4-resume", "The paused job goes on for a minute and is paused again; no file is lost or changed") as notes:
        app.restart()
        try:
            still, far = go_on_for_a_minute(run, notes)
        finally:
            now = phone_files(run)
            if lost := changed_files(before, now):
                raise FilesLost("while the job went on: " + "; ".join(lost[:40]))
        notes.append(f"{len(now) - len(before)} new files")
        if not still:
            raise Unclear("the job came to its end within the minute, so it could not be paused again")
    with run.step("W4-again", "After closing and opening the app everything is still there") as notes:
        run.phone.force_stop()
        app.start()
        app.page("Explore")
        everything(run, wanted, far, notes, home=False)
        if lost := changed_files(now, phone_files(run)):
            raise FilesLost("after the app was opened again: " + "; ".join(lost[:40]))
