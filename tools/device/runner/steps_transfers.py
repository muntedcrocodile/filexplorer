# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "transfers": copy, move and replace, to and from each server, and inside the phone.

After every step both ends are compared by SHA-256 with what the step must have done.
"""
import hashlib
import random
import re

from checks import DIR, Unclear, below, differences, job_problems, leftovers, without
from phone import SHOWN_WORK, WORK
from steps_connections import connection, ensure, server_folder
from world import FilesLost, StepFailed, after_transfer

PATHS = {"a.txt": 900, "b.bin": 3 * 1024 * 1024, "empty.txt": 0, "café 雪.txt": 1200,
         "sub/c.txt": 700, "sub/deep/d.bin": 1024 * 1024}
BIG = 30                  # MB: over the route to the servers long enough to be stopped in the middle
KEPT = "Source kept, because it may be the same file under another address"


def make_tree(seed, empty=True):
    """The same files in every run, so the pictures can be compared. Every seed has other contents."""
    source, files = random.Random(seed), {"sub": None, "sub/deep": None, "sub/none": None}
    for path, size in PATHS.items():
        files[path] = source.randbytes(size if size or empty else 300)
    return files


def hashes(files):
    return {path: DIR if data is None else hashlib.sha256(data).hexdigest() for path, data in files.items()}


class Side:
    """One end of a transfer: a tab, and a folder in it. [root] is the end's place in the world."""

    def __init__(self, run, tab, place, base, inside=""):
        self.run, self.tab, self.place, self.base, self.inside = run, tab, place, base, inside
        self.now = None

    def address(self, folder):
        return f"{self.base}/{folder}"

    def path(self, folder):
        return f"{self.inside}{folder}"

    def show(self, folder):
        app = self.run.app
        app.tab(self.tab)
        if self.place == "phone":
            app.go_phone(self.address(folder))
        else:
            self.show_on_server(folder)
        app.refresh()

    def show_on_server(self, folder):
        app, wanted = self.run.app, folder.split("/")
        if self.now is None:
            server = self.run.servers[self.place]
            app.open_connection(connection(self.place), server)
            app.enter(server.address, "auto")
            self.now = []
        common = 0
        while common < min(len(self.now), len(wanted)) and self.now[common] == wanted[common]:
            common += 1
        if common < len(self.now):
            app.climb("/".join([self.base, *self.now[:common]]))
        for i in range(common, len(wanted)):
            app.enter("/".join([self.base, *wanted[:i]]), wanted[i])
        self.now = wanted

    def make(self, folder):
        """A new folder, made with the app on a server and over adb on the phone."""
        if self.place == "phone":
            self.run.phone.make_folder(f"{WORK}/{self.path(folder)}")
        else:
            self.show_on_server_root()
            self.run.app.new_folder(folder)
        self.run.world.put(self.place, self.path(folder), {})

    def show_on_server_root(self):
        app, server = self.run.app, self.run.servers[self.place]
        app.tab(self.tab)
        app.open_connection(connection(self.place), server)
        app.enter(server.address, "auto")
        self.now = []


def put(run, folder, files):
    run.phone.put(f"{WORK}/{folder}", files)
    run.world.put("phone", folder, hashes(files))


def transfer(run, source, folder, names, target, into, *, move=False, answer=None, everything=0, picture=None, seconds=300):
    """Do one copy or move through the app. Gives (status line, answers, answer for the rest)."""
    app = run.app
    app.clear_jobs()
    target.show(into)
    source.show(folder)
    if everything:
        app.select_all(everything)
        names = [str(number) for number in range(everything)]
    else:
        app.select(names)
    shot = picture and (lambda: run.picture(f"{picture}-waiting", f"The other folder, and the line about the items that wait to be {'moved' if move else 'copied'}"))
    title = app.transfer(names, target.address(into), move, shot)
    asked = picture and answer and once(lambda merge: run.picture(f"{picture}-conflict", "The question about a file that already exists"))
    line = app.finish(title, answer, seconds, asked)
    if picture:
        run.picture(f"{picture}-job", "The Jobs page with the finished job")
    return line


def once(act):
    done = []

    def first(merge):
        if not merge and not done:
            done.append(True)
            act(merge)
    return first


def answers_of(app, base):
    """The recorded answers, by path below [base], and the answer for the rest."""
    given, rest = {}, None
    for path, choice, for_all in app.asked:
        if choice == "Merge":
            continue
        if not path.startswith(base + "/"):
            raise StepFailed(f"the question named {path}, which is not at the destination")
        given[path[len(base) + 1:]] = choice
        rest = choice if for_all else rest
    return given, rest


def in_turn(*choices):
    """Answer the questions in this order. The last answer is for all further ones."""
    left = list(choices)
    return lambda path: (left[0], True) if len(left) == 1 else (left.pop(0), False)


def judge(line, notes, status="Completed", skipped=0):
    notes.append(line)
    if wrong := job_problems(line, status, skipped=skipped):
        raise StepFailed("; ".join(wrong))


SHORT = ("smb", "webdav")


def full_round(run, name, code):
    """The steps M1 to M7 and M10 between the phone and [name], a server or "phone". With --short the servers in SHORT don't get
    M2, M4 and the part of M10 on the phone."""
    world, server, short = run.world, name != "phone", run.short and name in SHORT
    near = Side(run, 1, "phone", SHOWN_WORK)
    far = Side(run, 2, name, f"{run.servers[name].address}/auto") if server else Side(run, 2, "phone", SHOWN_WORK, "")
    src, back, over, box = f"{name}/src", f"{name}/back", f"{name}/over", f"{name}/box"
    there = "in" if server else f"{name}/in"
    tree, tree2 = make_tree(f"{name} 1"), make_tree(f"{name} 2", empty=False)
    step = lambda number, what: run.step(f"M{number}-{code}", what)

    with step(0, f"Fixtures on the phone, folders on {name}"):
        put(run, f"{src}/tree", tree)
        put(run, f"{src}/tree2", tree2)
        put(run, f"{src}/mv", make_tree(f"{name} 3"))
        put(run, over, {path: data for path, data in make_tree(f"{name} 4").items() if path in ("a.txt", "b.bin")})
        put(run, back, {})
        put(run, box, {})
        far.make(there)
        world.check("fixtures")

    with step(1, f"Copy two folders to {name}") as notes:
        line = transfer(run, near, src, ["tree/", "tree2/"], far, there, picture=f"transfers-{name}-copy")
        for folder, files in (("tree", tree), ("tree2", tree2)):
            world.put(far.place, far.path(f"{there}/{folder}"), hashes(files))
        judge(line, notes)
        world.check("copy to")

    if not short:
        with step(2, f"Copy a folder back from {name}") as notes:
            line = transfer(run, far, there, ["tree/"], near, back)
            world.put("phone", f"{back}/tree", hashes(tree))
            judge(line, notes)
            world.check("copy back")

    for number, source, folder, target, into in ((3, near, f"{src}/tree2", far, f"{there}/tree"),
                                                 (4, far, f"{there}/tree2", near, f"{back}/tree"))[:1 if short else 2]:
        way = f"to {name}" if number == 3 else f"from {name}"
        with step(number, f"Copy {way} onto existing files: Replace, Keep both, Skip, then Replace for all") as notes:
            line = transfer(run, source, folder, None, target, into, everything=5,
                            answer=in_turn("Replace", "Keep both", "Skip", "Replace"),
                            picture=f"transfers-{name}-onto" if number == 3 else None)
            given, rest = answers_of(run.app, target.address(into))
            notes.append(", ".join(f"{path}: {choice}" for path, choice in given.items()))
            if list(given.values()) != ["Replace", "Keep both", "Skip", "Replace"] or rest != "Replace":
                raise StepFailed("the four questions did not come as expected")
            result, skipped = after_transfer(world.part(target.place, target.path(into)),
                                             world.part(source.place, source.path(folder)), given, rest)
            world.drop(target.place, target.path(into))
            world.put(target.place, target.path(into), result)
            world_check_first(run, line, notes, skipped, "copy onto existing files")

    with step(5, f"Move a folder to {name}") as notes:
        line = transfer(run, near, src, ["mv/"], far, there, move=True)
        world.put(far.place, far.path(f"{there}/mv"), world.part("phone", f"{src}/mv"))
        world.drop("phone", f"{src}/mv")
        world_check_first(run, line, notes, 0, "move to")

    with step(6, f"Move the folder back from {name}, into an empty folder") as notes:
        line = transfer(run, far, there, ["mv/"], near, box, move=True)
        world.put("phone", f"{box}/mv", world.part(far.place, far.path(f"{there}/mv")))
        moved = world.part(far.place, far.path(f"{there}/mv"))
        world.drop(far.place, far.path(f"{there}/mv"))
        if name == "webdav":
            stays_empty(run, far.place, f"{there}/mv", moved, notes)
        world_check_first(run, line, notes, 0, "move back")

    with step(7, f"Move from {name} with Replace: " + ("the source stays, and the job says so" if server else "the source goes")) as notes:
        line = transfer(run, far, f"{there}/tree2", ["a.txt", "b.bin"], near, over, move=True, answer=lambda path: ("Replace", False))
        given, rest = answers_of(run.app, near.address(over))
        for path in ("a.txt", "b.bin"):
            if given.get(path) != "Replace":
                raise StepFailed(f"no question about {path}")
            world.put("phone", over, {path: world.part(far.place, far.path(f"{there}/tree2"))[path]})
            if not server:
                world.drop(far.place, far.path(f"{there}/tree2/{path}"))
        world_check_first(run, line, notes, 0, "move with Replace")
        results = run.app.results()
        notes += results
        if server and sum(KEPT in each for each in results) != 2:
            raise StepFailed("the job does not say that both sources were kept")

    victims = [(near, box, "mv", None), (far, there, "tree2", f"transfers-{name}-delete")]
    with step(10, f"Delete one folder on {name}" + ("" if short else " and one on the phone")) as notes:
        for side, folder, victim, shot in victims[short:]:
            run.app.clear_jobs()
            side.show(folder)
            shots = [lambda: run.picture(shot, "The question before a folder is deleted for good")] if shot else []

            def delete():
                return run.app.finish(run.app.delete([victim], side.address(folder), picture=shots.pop() if shots else None))
            tries = delete_again(run, side.place, f"auto/{side.path(folder)}/{victim}", delete, notes, lambda: side.show(folder))
            world.drop(side.place, side.path(f"{folder}/{victim}"))
            world.check(f"delete {victim}")
            if tries > 1:
                raise StepFailed(f"the folder went only after {tries} deletes")


def not_done(run):
    """The words of the newest job about every item that it did not do. The next clean start clears that job."""
    d, found = run.device, dict.fromkeys(run.app.results())
    for _ in range(8):
        d.run("scroll", "down", "0.5", check=False)
        found |= dict.fromkeys(match[0] for match in d.look().matching(r"(Done|Skipped|Failed)  .*"))
    return [" ".join(each.split()) for each in found if not each.startswith("Done")]


CHANGED = "Folder changed before deletion"
MOST_TRIES = 8


def delete_again(run, name, path, delete, notes, show):
    """Delete the selected folder phone-test/[path]. On WebDAV the app refuses a folder whose version tag changed when its last
    entry went. That is a known fault: there the delete is repeated, but only while nothing but empty folders is left
    and the job says so about every folder. Gives the number of tries, which the notes tell with the exact words."""
    app = run.app
    for number in range(1, MOST_TRIES + 1):
        app.select([f"{path.rpartition('/')[2]}/"])
        line = delete()
        if name != "webdav" or not line.startswith("Completed with problems"):
            judge(line, notes)
            if number > 1:
                notes.append(f"{number} tries")
                app.tidy(f"WebDAV, known fault: {path} went only after {number} deletes")
            return number
        words = not_done(run)
        notes += [f"try {number}: {line}", *words]
        left = below(run.checker.tree(run.servers[name]), path)
        if files := [each for each, value in left.items() if value != DIR]:
            raise StepFailed(f"files are left after the delete: {', '.join(files)}")
        if odd := [each for each in words if each.startswith("Failed") and CHANGED not in each]:
            raise StepFailed(f"not the known fault: {'; '.join(odd)}")
        app.clear_jobs()
        show()
    raise StepFailed(f"{path} is still there after {MOST_TRIES} deletes")


def delete_auto(run, name, notes):
    """Delete the runner's folder on the server [name] with the app, and nothing else there."""
    app, server = run.app, run.servers[name]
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


def stays_empty(run, place, folder, moved, notes, must=False):
    """The README says that a move from WebDAV or a document folder leaves the empty source folders. So exactly these may stay, and
    no file. With [must] every one of them has to: ADR 0013 forbids the app to delete them."""
    now = run.phone.tree() if place == "phone" else run.server_tree(place)
    left = [path for path in now if path == folder or path.startswith(folder + "/")]
    allowed = {folder, *(f"{folder}/{path}" for path, value in moved.items() if value == DIR)}
    run.world.expected[place].update({path: DIR for path in (allowed if must else allowed.intersection(left))})     # a file, or another name, still fails
    notes.append(f"empty source folders that stay, as the README says: {', '.join(left) or 'none'}")
    return left


def world_check_first(run, line, notes, skipped, what):
    """The files first: a lost file matters more than what the job says."""
    run.world.check(what)
    judge(line, notes, skipped=skipped)


def amounts(line):
    """The part done and the total of "12 MB of 150 MB", as text."""
    found = re.search(r"([\d.,]+ \w+) of ([\d.,]+ \w+)", line)
    return found and found.groups()


def in_bytes(amount):
    """About how many bytes "4.2 MB" are."""
    number, unit = amount.replace(",", "").split()
    return float(number) * {"": 1, "k": 1e3, "K": 1e3, "M": 1e6, "G": 1e9}[unit.rstrip("iB")]


def pause_and_resume(run):
    """M8: pause a big copy in the middle of its big file, wait, and go on."""
    app, d, world = run.app, run.device, run.world
    near, far = Side(run, 1, "phone", SHOWN_WORK), Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto")
    with run.step("M8", f"Pause a copy of {BIG} MB in the middle of the big file, wait 10 s, Resume") as notes:
        small = make_tree("pause")
        put(run, "pause/src/tree", small)
        run.phone.make_big(f"{WORK}/pause/src/big.bin", BIG)
        world.expected["phone"].update(only_new(world.expected["phone"], run.phone.tree(), "pause/src/big.bin"))
        far.make("pause")
        world.check("fixtures")
        app.clear_jobs()
        far.show("pause")
        near.show("pause/src")
        app.select(["tree/", "big.bin"])
        title = app.transfer(["tree", "big.bin"], far.address("pause"))
        app.page("Jobs")
        others = sum(len(data) for data in small.values() if data)
        moving(run, title, "big.bin", others)
        d.tap("Pause", which=0)
        before = app.until_status(title, "Paused")
        inside = app.current(d.last, title) == "big.bin" and in_the_middle(before, others)
        run.picture("transfers-paused", "The Jobs page with a paused copy", hide=(before,))
        d.pause(10)
        after = app.until_status(title, "Paused", 5)
        notes.append(f"paused at {before}")
        if amounts(before) != amounts(after):
            raise StepFailed(f"the paused job went on: {before}, then {after}")
        d.tap("Resume", which=0)
        line = app.finish(title, seconds=900)
        world.put("sftp", "pause", world.part("phone", "pause/src"))
        world_check_first(run, line, notes, 0, "copy after a pause")
        if not inside:
            raise Unclear("not tested: the job was not paused in the middle of big.bin")


def in_the_middle(line, others=0):
    """Whether the job is past [others] bytes of small files, and has written a part of the big one."""
    done, total = map(in_bytes, amounts(line) or ("0 B", "0 B"))
    return others * 1.05 < done < total


def moving(run, title, name=None, others=0):
    """Wait until the job has written a part of its data, but not all. With [name], a part of this file."""
    def partly(screen):
        line = run.app.job(screen, title)
        if line and line.startswith(("Completed", "Failed")):
            raise Unclear("not tested: the job was over before it could be stopped in the middle")
        return line and line.startswith("Running") and in_the_middle(line, others) and (not name or run.app.current(screen, title) == name) and line
    return run.device.until(partly, "the job to be in the middle", 120, look=0.1)


def only_new(expected, now, path):
    if path not in now or path in expected:
        raise Unclear(f"{path} was not made")
    return {path: now[path]}


# A job that a force-stop cut off

def goes_on(run, title, notes, seconds=900):
    """After a force-stop the app goes on by itself with a job that was running. Nobody taps Resume. Gives how it ended."""
    app = run.app
    app.start()
    app.page("Jobs")
    first = run.device.until(lambda screen: app.job(screen, title), "the job after the restart", 30)
    notes.append(f"after the restart: {first}")
    return app.finish(title, seconds=seconds)


def whole_or_named(run, line, folder, value, notes, source=None, known=None):
    """The two right ends of a job that was cut off while it wrote big.bin into [folder] on the phone.

    Either the job completed, and the file is whole. Then this gives None. Or it stopped at the part that it cannot
    know to be its own: the source stays, and the job names the exact file that lies in the folder. Then this gives that name.
    With [source], a function that reads the source, the job is a move. [known] is a part that lay there before the job.
    """
    there, left = run.phone.tree(f"{WORK}/{folder}"), source and source()
    if source and value not in (there.get("big.bin"), left):
        run.world.check("a move that was cut off")       # raises, and stops the run
        raise FilesLost("the whole file is at neither end")
    if there.get("big.bin") not in (None, value):
        raise StepFailed("a part of the file is on the phone under its final name")
    stay, results = [path for path in leftovers(there) if path != known], run.app.results()
    notes += [line, *(each.replace("\n", " ") for each in results)]
    if "big.bin" in there:
        judge(line, [])
        if stay:
            raise StepFailed(f"the job completed, but {', '.join(stay)} is left over")
        if source and left is not None:
            raise StepFailed("the job says Completed, but the source is still there")
        return None
    failed = [each for each in results if re.match(r"Failed  (.*/)?big\.bin", each)]
    if job_problems(line, "Completed with problems", failed=1) or len(failed) != 1:
        raise StepFailed(f"the file did not arrive, and the job does not say that it failed: {line}")
    if "Source kept" not in failed[0]:
        raise StepFailed(f"the job does not say that the source was kept: {failed[0]}")
    named = re.findall(r"\.fx-stage-[0-9A-Za-z-]+", failed[0])
    if stay != named or len(named) != 1:
        raise StepFailed(f"left in the folder: {', '.join(stay) or 'nothing'}; named by the job: {', '.join(named) or 'nothing'}")
    return named[0]


def remove_left(run, folder, name):
    """Delete the part that the job named. The app leaves that to the user."""
    now = leftovers(run.phone.tree(f"{WORK}/{folder}"))
    if now != [name]:
        raise StepFailed(f"left over after the second try: {', '.join(now) or 'nothing'}, not only {name}")
    run.phone.remove(f"{WORK}/{folder}/{name}")


def stop_a_move(run, paused):
    """M9: force-stop a big move from the server in the middle. At no moment may both ends lack the file."""
    app, d, world, server = run.app, run.device, run.world, run.servers["sftp"]
    near, far = Side(run, 1, "phone", SHOWN_WORK), Side(run, 2, "sftp", f"{server.address}/auto")
    step, folder, what = ("M9-paused", "stop-paused", f"Pause a move of {BIG} MB from the server, force-stop, reopen: it still waits. Then Resume") if paused else \
                         ("M9", "stop", f"Force-stop a move of {BIG} MB from the server, reopen: it goes on by itself")
    on_server = lambda: run.server_tree("sftp").get(f"{folder}/big.bin")

    def move():
        app.clear_jobs()
        near.show(folder)
        far.show(folder)
        app.select(["big.bin"])
        return app.transfer(["big.bin"], near.address(folder), move=True)
    with run.step(step, what) as notes:
        put(run, folder, {})
        far.make(folder)
        run.checker.make_big(f"auto/{folder}/big.bin", BIG)
        value = run.server_tree("sftp")[f"{folder}/big.bin"]
        world.put("sftp", folder, {"big.bin": value})
        world.check("fixtures")

        title = move()
        app.page("Jobs")
        moving(run, title)
        if paused:
            d.tap("Pause", which=0)
            before = app.until_status(title, "Paused")
            if not in_the_middle(before):
                raise Unclear("not tested: the job was not paused in the middle of big.bin")
        run.phone.force_stop()
        one_copy(run, folder, value)
        if paused:
            app.start()
            app.page("Jobs")
            d.until(lambda screen: app.job(screen, title), "the job after the restart", 30)
            d.pause(10)
            line = d.until(lambda screen: app.job(screen, title), "the job after the restart")
            notes.append(f"after the restart: {line}")
            if not line.startswith("Paused"):
                raise StepFailed(f"the paused job did not wait after the restart: {line}")
            one_copy(run, folder, value)
            run.picture("transfers-restarted", "The Jobs page with a paused job after a restart", hide=(line,))
            d.tap("Resume", which=0)
            line = app.finish(title, seconds=900)
        else:
            line = goes_on(run, title, notes)
        if left := whole_or_named(run, line, folder, value, notes, on_server):
            line = app.finish(move(), seconds=900)
            if whole_or_named(run, line, folder, value, notes, on_server, left):
                raise StepFailed("the second move did not complete either")
            remove_left(run, folder, left)
        world.drop("sftp", f"{folder}/big.bin")
        world.put("phone", folder, {"big.bin": value})
        world.check("a move that was cut off")


def one_copy(run, folder, value):
    """The whole file is at the server or at the phone, also in the middle of the move."""
    ends = [run.server_tree("sftp").get(f"{folder}/big.bin"), run.phone.tree(f"{WORK}/{folder}").get("big.bin")]
    if value not in ends:
        run.world.check("in the middle of a move")    # raises, and stops the run
    if ends[1] not in (None, value):
        raise StepFailed("a part of the file is on the phone under its final name")


# A Replace on a server that is cut off. The runner looks at the server itself, and does not believe the app.

CUT = 20                          # MB of the new file: long enough to be cut off while it is written, and while it is read back
WRITING, WHOLE, ASIDE, INSTALLED = PHASES = ("writing", "whole", "aside", "installed")
SHOWN = {WRITING: "while the new file is written", WHOLE: "after it is written, and before the older file moves",
         ASIDE: "while the older file is moved aside", INSTALLED: "with the new file in place, and the older one still aside"}
HIDDEN = re.compile(r"\.fx-(?:stage|backup)-[0-9A-Za-z-]+")
RESTORED = re.compile(r"Restored big\.bin|The original should be back")


def phase_of(there, old, new):
    """How far the Replace had come when it was cut off, judged by the files that the server has. None: it was over."""
    aside = any(path.startswith(".fx-backup-") for path in there)
    if there.get("big.bin") == new:
        return INSTALLED if aside else None
    if aside:
        return ASIDE
    return WHOLE if new in there.values() else WRITING


def still_there(there, old, new):
    """At every moment one of the two files is complete, and nothing else has the final name."""
    if old not in there.values() and new not in there.values():
        raise FilesLost("neither the original nor the new file is complete on the server")
    if there.get("big.bin") not in (None, old, new):
        raise StepFailed("a file that is neither the original nor the new one has the final name")


def told_right(line, results, there, old, new):
    """Whether what the job says is what the server has: a complete file under a name that it gives, and every hidden file named."""
    still_there(there, old, new)
    failed, named = [each for each in results if each.startswith("Failed")], {"big.bin", *HIDDEN.findall(" ".join(results))}
    if strange := sorted(path for path in there if path != "big.bin" and not HIDDEN.fullmatch(path)):
        raise StepFailed(f"nobody made these files: {', '.join(strange)}")
    if unnamed := sorted(there.keys() - named):
        raise StepFailed(f"left on the server, and not named by the job: {', '.join(unnamed)}")
    if line.startswith("Completed ·"):
        judge(line, [])
        if there != {"big.bin": new} or failed or len(results) != 1:
            raise StepFailed(f"the job says Completed, but the server has {', '.join(sorted(there))}"
                             f"{'' if there.get('big.bin') == new else ', and not the new file under its name'}")
    elif not line.startswith(("Completed with problems", "Failed")) or len(failed) != 1 or "big.bin" not in failed[0]:
        raise StepFailed(f"the job does not say that big.bin failed: {line}")
    elif RESTORED.search(failed[0]) and there.get("big.bin") != old:
        raise StepFailed("the job says that the original is back, but it is not")


def settled(run, name, folder):
    """What the server has in this folder, once two looks agree: it may still have been busy with the last request."""
    before = None
    for _ in range(8):
        now = below(run.server_tree(name), folder)
        if now == before:
            return now
        before = now
        run.device.pause(2)
    raise Unclear("the files on the server do not come to rest")


def cut_off_replace(run, name, how, folder, aim, notes):
    """Replace big.bin in [folder] on the server, and cut the job off in the phase [aim]. Gives the phase that was hit, or None."""
    app, d, world, source = run.app, run.device, run.world, "cut/new"
    size = int(run.phone.shell(f"stat -c %s {WORK}/{source}/big.bin"))
    new, old = world.part("phone", source)["big.bin"], world.part(name, folder)["big.bin"]
    far, near = Side(run, 2, name, f"{run.servers[name].address}/auto"), Side(run, 1, "phone", SHOWN_WORK)
    app.clear_jobs()
    far.show(folder)
    near.show(source)
    app.select(["big.bin"])
    title = app.transfer(["big.bin"], far.address(folder))
    d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older file", 60)
    start = lambda: app.answer_conflict(d.last, lambda path: ("Replace", False))
    still = down = False
    try:
        if aim == WRITING:
            start()
            app.page("Jobs")
            try:
                moving(run, title)
            except Unclear:
                pass                  # it was over already
            else:
                run.helper("remote-route-stall.sh", "start")
                still = True
        else:
            still = run.stall_at(run.checker.moment(run.servers[name], f"auto/{folder}", aim, size), start)
        # Now no byte moves. The runner's own look at the server has to wait too.
        if still and how == "stop":
            run.phone.force_stop()
            run.helper("remote-route-stall.sh", "end")
            still = False
            there = settled(run, name, folder)
            still_there(there, old, new)
            line = goes_on(run, title, [])
        elif still:
            down = True
            run.helper("remote-route-down.sh")      # ends the connections, and what was on its way is lost
            still = False
            line = app.finish(title, seconds=180)
            run.helper("remote-route-up.sh")
            down = False
            there = settled(run, name, folder)
        else:
            there, line = {"big.bin": new}, app.finish(title, seconds=300)
    finally:
        if still and not down:
            run.helper("remote-route-stall.sh", "end")
        elif down:
            run.helper("remote-route-down.sh")      # safe to repeat, also when only a part of the route is up
            run.helper("remote-route-up.sh")
    results = app.results()
    end = settled(run, name, folder)
    hit = phase_of(there, old, new)
    kinds = {old: "the original", new: "the new file"}
    left = ", ".join(f"{path} ({kinds.get(value, 'incomplete')})" for path, value in sorted(end.items()))
    said = " / ".join(" ".join(each.split()) for each in results)
    notes.append(f"{SHOWN[hit] if hit else 'not cut off in time'}: {line}; {said}; on the server: {left}")
    told_right(line, results, end, old, new)
    # The files that the job named may stay for now.
    world.drop(name, folder)
    world.put(name, folder, end)
    world.known |= {(name, f"{folder}/{path}") for path in leftovers(end)}
    world.check("a Replace that was cut off")
    return hit


def cut_replaces(run, name, how):
    """M11: cut a Replace off in each of its phases, by a lost connection or by a force-stop."""
    what = "a lost connection" if how == "lost" else "a force-stop"
    with run.step(f"M11-{name}-{how}", f"A Replace on {name}, cut off by {what} in each phase: the original or the new file is complete, and named") as notes:
        top, world, random_bytes = f"cut-{name}-{how}", run.world, random.Random(f"{name} {how}")
        folders = [f"{phase}{more}" for more in ("", "-2") for phase in PHASES]
        if "cut/new/big.bin" not in world.expected["phone"]:
            put(run, "cut/new", {})
            run.phone.make_big(f"{WORK}/cut/new/big.bin", CUT)
            world.expected["phone"].update(only_new(world.expected["phone"], run.phone.tree(), "cut/new/big.bin"))
        old = {path: data for folder in folders for path, data in ((folder, None), (f"{folder}/big.bin", random_bytes.randbytes(200_000)))}
        put(run, f"cut/old/{top}", old)
        world.check("fixtures")
        far, near = Side(run, 2, name, f"{run.servers[name].address}/auto"), Side(run, 1, "phone", SHOWN_WORK)
        run.app.clear_jobs()
        far.show_on_server_root()
        near.show("cut/old")
        run.app.select([f"{top}/"])
        line = run.app.finish(run.app.transfer([top], far.base))
        world.put(name, top, hashes(old))
        world.check("the older files on the server")
        judge(line, [])
        hit = set()
        for more in ("", "-2"):
            for phase in PHASES:
                if phase not in hit:
                    hit.add(cut_off_replace(run, name, how, f"{top}/{phase}{more}", phase, notes))
        # All that the jobs named has been looked at. The next section must not find it.
        run.app.clear_jobs()
        far.show_on_server_root()
        delete_again(run, name, f"auto/{top}", lambda: run.app.finish(run.app.delete([top], far.base)), [], far.show_on_server_root)
        world.drop(name, top)
        world.check("the delete of what was left")
        if missed := [SHOWN[phase] for phase in PHASES if phase not in hit]:
            raise Unclear(f"not tested: cut off {'; '.join(missed)}")


def transfers(run):
    names = ("sftp", "smb", "webdav")
    with run.step("M-start", "The connections to the servers") as notes:
        ensure(run, *names)
        for name in names:        # the app has to make this folder itself, so none may be left of another section
            if run.checker.exists(run.servers[name], "auto"):
                delete_auto(run, name, notes)
        run.watch(*names)

    def with_folder(name):
        with run.step(f"M-folder-{name}", f"A folder on {name}, made with the app"):
            server_folder(run, name, with_app=True)
        full_round(run, name, name)
    for name in names:            # one server's failure must not stop the others
        run.part(lambda name=name: with_folder(name), f"M*-{name}")
    run.part(lambda: full_round(run, "phone", "phone"), "M*-phone")
    run.part(lambda: pause_and_resume(run), "M8")
    for paused in (False, True):
        run.part(lambda paused=paused: stop_a_move(run, paused), "M9-paused" if paused else "M9")
    for name in names:
        for how in ("lost", "stop"):
            run.part(lambda name=name, how=how: cut_replaces(run, name, how), f"M11-{name}-{how}")
