# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "cut-off": a Replace on a server that a lost connection or a force-stop cuts off in each of its phases.

The runner looks at the server itself, and does not believe the app.
"""
import random
import re

from checks import Unclear, below, leftovers
from frame import SectionOver
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_connections import ensure, server_folder
from steps_idle_dark import clocks, wake
from steps_trouble import SLEEP
from steps_transfers import Side, delete_again, delete_auto, goes_on, hashes, judge, only_new, put
from world import FilesLost, StepFailed

CUT = 6                           # MB of the new file. The runner stops the route itself, so it needs no long time
WRITING, WHOLE, ASIDE, INSTALLED = PHASES = ("writing", "whole", "aside", "installed")
SHOWN = {WRITING: "while the new file is written", WHOLE: "after it is written, and before the older file moves",
         ASIDE: "while the older file is moved aside", INSTALLED: "with the new file in place, and the older one still aside"}
HIDDEN = re.compile(r"\.fx-(?:stage|backup)-[0-9A-Za-z-]+")
RESTORED = re.compile(r"Restored big\.bin|The original should be back")
LOST, PAUSED, DARK, STOPPED = HOWS = ("lost", "paused", "dark", "stop")
HOW = {LOST: "a lost connection that comes back while the job waits", PAUSED: "a lost connection that comes back only after the job has paused", STOPPED: "a force-stop",
       DARK: "a lost connection that comes back while the screen is off"}
ONLY_SFTP = (DARK,)                # one server is enough for what the phone does by itself
DARK_FIRST, DARK_LATER = 20, 60    # seconds with the screen off before and after the server is back
OFFER = "choose Resume to try to restore the old file"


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


OLD_ONE, NEW_ONE = re.compile(rf"The old file may (?:still )?be ({HIDDEN.pattern})"), re.compile(rf"the new one ({HIDDEN.pattern})")
# What the app says about hidden files, sentence by sentence, and what somebody does not learn without it.
BETWEEN = {"which hidden file is the old one, and which the new one": rf"The old file may be {HIDDEN.pattern}, the new one {HIDDEN.pattern}\.",
           "that both are hidden": r"Both are hidden\.",
           "how to see them": r"To see them, turn on Show hidden entries in Settings\.",
           "how to get big.bin back": r"If big\.bin is missing, rename one of them to big\.bin\."}
LEFT_OVER = {"which hidden file is the old one": rf"The old file may still be {HIDDEN.pattern}\.",
             "that it is hidden": r"It is hidden\.",
             "how to see it": r"To see it, turn on Show hidden entries in Settings\."}
UNFINISHED = {"that the new file may be unfinished and is hidden": r"It may be unfinished and is hidden\.",
              "how to see it": r"To see it, turn on Show hidden entries in Settings\.",
              "that big.bin was not replaced": r"big\.bin was not replaced\."}


def wrong_advice(results, there, old, new):
    """What the result does not say about the hidden files that are left, or says wrongly. The checksums tell which file is which, not the names."""
    said, wrong = " ".join(" ".join(results).split()), []
    # The app can't always know how far the server came. Then it may speak of both files, with "If big.bin is missing".
    texts = [BETWEEN] if "big.bin" not in there else [LEFT_OVER, BETWEEN] if there["big.bin"] == new else [UNFINISHED, BETWEEN]
    missing = min(([what for what, words in text.items() if not re.search(words, said)] for text in texts), key=len)
    if missing:
        wrong.append(f"it does not say {', '.join(missing)}")
    for which, pattern, value in (("old", OLD_ONE, old), ("new", NEW_ONE, new)):
        for path in pattern.findall(said):
            if path in there and there[path] != value:
                wrong.append(f"it calls {path} the {which} file, but by its checksum that is {'the new file' if there[path] == new else 'the old file' if there[path] == old else 'neither'}")
            elif path not in there and "big.bin" not in there:
                wrong.append(f"it calls {path} the {which} file, but the server has no such file")
    return wrong


def told_right(line, results, there, old, new):
    """Whether what the job says is what the server has: a complete file under its own name, and every hidden file named."""
    still_there(there, old, new)
    if "big.bin" not in there:
        if gone := [what for what, value in (("the original", old), ("the new file", new)) if value not in there.values()]:
            raise StepFailed(f"big.bin is missing, and {gone[0]} is not complete on the server")
        raise StepFailed("neither file has its own name big.bin, although the server could be reached again")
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


def cut_off_replace(run, name, how, far, folder, aim, notes, advice):
    """Replace big.bin in [folder] on the server, and cut the job off in the phase [aim]. Gives the phase that was hit, or None.
    [advice] gets what the result does not say, or says wrongly, about hidden files that are left."""
    app, d, world, source = run.app, run.device, run.world, "cut/new"
    size = int(run.phone.shell(f"stat -c %s {WORK}/{source}/big.bin"))
    new, old = world.part("phone", source)["big.bin"], world.part(name, folder)["big.bin"]
    near = Side(run, 1, "phone", SHOWN_WORK)
    app.clear_jobs()
    try:
        far.show(folder)
    except ScreenError:
        if far.now is None:
            raise
        app.tidy(f"the tab did not go to {folder} after a cut, and its connection was opened again")
        far.now = None
        far.show(folder)
    near.show(source)
    app.select(["big.bin"])
    title = app.transfer(["big.bin"], far.address(folder))
    d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older file", 60)
    replace = lambda: app.answer_conflict(d.last, lambda path: ("Replace", False))
    run.replacing = lambda: still_there(settled(run, name, folder), old, new)
    down, still = False, True                       # a signal can come before stall_at gives its answer
    try:
        still = run.stall_at(run.checker.moment(run.servers[name], f"auto/{folder}", aim, size), replace)
        # Now no byte moves. The runner's own look at the server has to wait too.
        if still and how == STOPPED:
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
            line, words = app.without_server(title, until_paused=how == PAUSED)
            notes.append(f"without the server: {line}; {words}")
            if line.startswith("Paused") and OFFER not in words:
                raise StepFailed(f"the job paused without telling what Resume does: {words}")
            if how == DARK:
                back_in_the_dark(run, name, folder, line, old, new, notes)
            else:
                run.helper("remote-route-up.sh")
            down = False
            far.now, there = None, None             # the tab lost its connection, and the runner could not look either
            if line.startswith("Paused"):
                d.tap("Resume", which=0)
            line = app.finish(title, seconds=300)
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
    restored = any(RESTORED.search(each) for each in results)
    # Once the app has put the older file back, only its words tell that it was aside. The files must fit them, see told_right.
    hit = phase_of(there, old, new) if there is not None else ASIDE if restored else phase_of(end, old, new)
    kinds = {old: "the original", new: "the new file"}
    left = ", ".join(f"{path} ({kinds.get(value, 'incomplete')})" for path, value in sorted(end.items()))
    said = " / ".join(" ".join(each.split()) for each in results)
    notes.append(f"{SHOWN[hit] if hit else 'not cut off in time'}: {line}; {said}; on the server: {left}")
    # Once the app has put the old file back, only the new one is left, under the name that the result gives.
    unsure = there is None and not restored
    if leftovers(end) and (unsure or hit == WRITING or any(path.startswith(".fx-backup-") for path in end)):
        advice.append((SHOWN[hit], wrong_advice(results, end, old, new), said))        # also when the files are not right
    told_right(line, results, end, old, new)
    run.replacing = None
    # The files that the job named may stay for now.
    world.drop(name, folder)
    world.put(name, folder, end)
    world.known |= {(name, f"{folder}/{path}") for path in leftovers(end)}
    world.check("a Replace that was cut off")
    return hit


def back_in_the_dark(run, name, folder, line, old, new, notes):
    """Bring the route back while the screen is off. The job must go on without anybody looking, so the server is read before the screen comes on."""
    if line.startswith("Paused"):
        raise Unclear("not tested: the job had paused before the screen went off")
    try:
        run.phone.key(SLEEP)
        run.device.pause(3)
        first, start, woke, _ = clocks(run)
        if first not in ("Asleep", "Dozing"):
            raise Unclear(f"not tested: the screen did not go off, the phone is {first}")
        run.device.pause(DARK_FIRST)
        run.helper("remote-route-up.sh")
        run.device.pause(DARK_LATER)
        there = settled(run, name, folder)
        last, end, woke_later, _ = clocks(run)
    finally:
        wake(run)
    notes.append(f"the screen was off for {end - start:.0f} s, and the server came back after about {DARK_FIRST} s of it")
    if last not in ("Asleep", "Dozing") or woke != woke_later:
        raise Unclear("not tested: the screen came on by itself in between")
    if there.get("big.bin") not in (old, new):
        raise StepFailed(f"the job did not go on while the screen was off. {DARK_LATER} s after the server came back it had {', '.join(sorted(there)) or 'nothing'}")


def older_files(run, name, top, phases):
    """A folder [top] on the server for each of the [phases], with the file that is to be replaced. The app copies them there."""
    source, world, far, near = random.Random(top), run.world, Side(run, 2, name, f"{run.servers[name].address}/auto"), Side(run, 1, "phone", SHOWN_WORK)
    old = {path: data for phase in phases for path, data in ((phase, None), (f"{phase}/big.bin", source.randbytes(200_000)))}
    put(run, f"cut/old/{top}", old)
    world.check("fixtures")
    run.app.clear_jobs()
    far.show_on_server_root()
    near.show("cut/old")
    run.app.select([f"{top}/"])
    line = run.app.finish(run.app.transfer([top], far.base))
    world.put(name, top, hashes(old))
    world.check("the older files on the server")
    judge(line, [])


def cut_replaces(run, name, how):
    """M11: cut a Replace off in each of its phases, and then look at what the job told about the hidden files that are left."""
    advice = []
    try:
        cut_each_phase(run, name, how, advice)
    except SectionOver:
        tell_advice(run, name, how, advice)
        raise
    tell_advice(run, name, how, advice)


def tell_advice(run, name, how, advice):
    """A step of its own: the files are safe, but does the result also help to find them?"""
    if advice:
        with run.step(f"M11-{name}-{how}-text", "What the job says about the hidden files that are left is right, and helps to find them", alone=True) as notes:
            notes += [f"{when}: {said}" for when, _, said in advice]
            if wrong := [f"the result of the Replace cut off {when} is not right: {'; '.join(each)}" for when, each, _ in advice if each]:
                raise StepFailed("; ".join(wrong))


def cut_each_phase(run, name, how, advice):
    """By a lost connection or by a force-stop. The wait until the job pauses is long, so that is done only while the older file is aside."""
    what, world, server, phases = HOW[how], run.world, run.servers[name], (ASIDE,) if how in (PAUSED, DARK) else PHASES
    with run.step(f"M11-{name}-{how}", f"A Replace on {name}, cut off by {what} {'while the older file is aside' if how in (PAUSED, DARK) else 'in each phase'}: the original or the new file is complete under its name") as notes:
        server_folder(run, name)
        if "cut/new/big.bin" not in world.expected["phone"]:
            put(run, "cut/new", {})
            run.phone.make_big(f"{WORK}/cut/new/big.bin", CUT)
            world.expected["phone"].update(only_new(world.expected["phone"], run.phone.tree(), "cut/new/big.bin"))
        far, missed, tops = Side(run, 2, name, f"{server.address}/auto"), phases, []
        for more in ("", "-2"):               # a phase that was missed gets a second try, with files of its own
            if missed:
                tops.append(f"cut-{name}-{how}{more}")
                older_files(run, name, tops[-1], missed)
                far.now = None
                hit = {cut_off_replace(run, name, how, far, f"{tops[-1]}/{phase}", phase, notes, advice) for phase in missed}
                missed = [phase for phase in missed if phase not in hit]
        # All that the jobs named has been looked at. The next section must not find it. What another part kept after a failure stays.
        for top in tops:
            if not run.checker.clean(name, server, run.app.secrets["password"], f"auto/{top}"):
                run.app.clear_jobs()
                far.show_on_server_root()
                delete_again(run, name, f"auto/{top}", lambda: run.app.finish(run.app.delete([top], far.base)), [], far.show_on_server_root)
            world.drop(name, top)
        world.check("the delete of what was left")
        if missed:
            raise Unclear(f"not tested: cut off {'; '.join(SHOWN[phase] for phase in missed)}")


def cut_off(run):
    names = ("sftp", "smb", "webdav")
    with run.step("M11-start", "The connections to the servers") as notes:
        ensure(run, *names)
        for name in names:
            if run.checker.exists(run.servers[name], "auto"):       # left of another section
                delete_auto(run, name, notes)
        run.watch(*names)
    for name in names:            # each is a part of its own, so that one that fails, or a run that is cut off, costs no other
        for how in HOWS:
            if how in ONLY_SFTP and name != "sftp":
                continue
            run.part(lambda name=name, how=how: cut_replaces(run, name, how), f"M11-{name}-{how}", f"M11-{name}-{how}-text")
