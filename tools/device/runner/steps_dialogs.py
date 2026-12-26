# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "dialogs": with text at twice its size, every part of the questions can be brought onto the screen."""
import contextlib
import re

from app import ALL_CONFLICTS
from checks import Unclear
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from settings import SETTINGS, big_font, read
from steps_transfers import Side, judge, put
from world import StepFailed

FROM, INTO = "big-font/from", "big-font/into"
NAMES = ("one.txt", "two.txt")
UPRIGHT, WIDE = ("upright", False), ("on its side", True)


def quoted(text):
    return re.escape(text)


# Each part is a pattern for a whole label. "Rename" is both the title and the button, so it must be there twice.
CONFLICT = [r"Existing: .+", r"Incoming: .+", rf"{quoted(f'{SHOWN_WORK}/{INTO}')}/(one|two)\.txt", quoted(ALL_CONFLICTS),
            "Skip", "Keep both", "Replace", "Cancel job", "Decide later"]
DIALOGS = {
    "new": ("New file or folder", ["Folder", "Empty file", "Name", "Create", "Cancel"]),
    "rename": ("Rename…", ["New name", ("Rename", 2), "Cancel"]),
    "copy": ("Copy", ["Destination", quoted("Keep permissions where possible"), quoted("Verify copies by SHA-256 read-back"),
                      r"Existing items are never silently replaced.*", "Cancel", ("Copy", 1)]),
    "permissions": ("Permissions (chmod)…", ["Owner read", "Group write", "Others execute", "Octal", "Apply", "Cancel"]),
    "delete": ("Delete", [r"This cannot be undone.*", r"Checked \d+ item\(s\)", r"• .*one\.txt", "Delete permanently", "Cancel"]),
}


def reachable(d, pattern, count=1, tries=12):
    """Scroll until [count] whole labels that match [pattern] are on the screen, none of them cut to less than a line."""
    def seen(screen):
        labels = {word for node in screen.nodes for word in node.words if re.fullmatch(pattern, word, re.S)}
        return sum(node.box[3] >= d.pixels(12) for label in labels for node in screen.all(label)) >= count
    screen = d.look()
    for direction in ("down", "up"):
        for _ in range(tries):
            if seen(screen):
                return True
            before = [(node.label, node.box) for node in screen.nodes]
            d.run("scroll", direction, "0.4", check=False)
            d.pause(0.5)
            screen = d.look()
            if [(node.label, node.box) for node in screen.nodes] == before:
                break
    return seen(screen)


def missing_parts(d, parts):
    pairs = [part if isinstance(part, tuple) else (part, 1) for part in parts]
    return [pattern.replace("\\", "") for pattern, count in pairs if not reachable(d, pattern, count)]


def one_dialog(run, name):
    app, d = run.app, run.device
    button, parts = DIALOGS[name]
    with run.step(f"C1-{name}", f"With text at twice its size, all of the question {button!r} can be brought onto the screen") as notes:
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/{FROM}")
        if name != "new":
            app.select(["one.txt"])
        if name in ("rename", "permissions"):
            d.tap("More", which=-1)
        d.tap(button, which=-1)
        d.wait("Cancel")
        for way, wide in (UPRIGHT, WIDE):
            with big_font(run, wide):
                d.hide_keyboard()
                if missing := missing_parts(d, parts):
                    d.evidence(run.folder / f"unreached-{name}-{'wide' if wide else 'upright'}")     # the way it looks now
                    raise StepFailed(f"{way}: cannot be reached: {', '.join(missing)}")
                run.picture(f"dialogs-{name}-{'wide' if wide else 'upright'}",
                            f"The question {button!r} with very large text, with the phone {way}. It may be scrolled")
            notes.append(f"{way}: {len(parts)} parts reached")
        d.tap("Cancel")
        d.gone("Cancel")
        run.world.check(f"looking at the question {button!r}")


def conflict(run):
    """The question of a job about files that exist already. It is also answered with the large text."""
    app, d = run.app, run.device
    with run.step("C1-conflict", "With text at twice its size, all of the question about an existing file can be reached and used") as notes:
        app.clear_jobs()
        here = Side(run, 1, "phone", SHOWN_WORK)
        Side(run, 2, "phone", SHOWN_WORK).show(INTO)
        here.show(FROM)
        app.select(list(NAMES))
        title = app.transfer(list(NAMES), f"{SHOWN_WORK}/{INTO}")
        try:
            d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about an existing file")
            for way, wide in (UPRIGHT, WIDE):
                with big_font(run, wide):
                    if missing := missing_parts(d, CONFLICT):
                        d.evidence(run.folder / f"unreached-conflict-{'wide' if wide else 'upright'}")
                        raise StepFailed(f"{way}: cannot be reached: {', '.join(missing)}")
                    run.picture(f"dialogs-conflict-{'wide' if wide else 'upright'}",
                                f"The question about an existing file, with very large text and the phone {way}. It may be scrolled")
                    notes.append(f"{way}: {len(CONFLICT)} parts reached")
                    if wide:
                        d.set_check(ALL_CONFLICTS, True)
                        d.seek("Skip")
                        d.tap("Skip")
                        d.until(lambda screen: not screen.matching(r'"(.+)" already exists'), "the question to go away")
        except (StepFailed, ScreenError, Unclear):
            give_up(d)
            raise
        line = app.finish(title)
        run.world.check("Skip for both files")
        judge(line, notes, skipped=len(NAMES))


def give_up(d):
    """An open question would stand in the way of everything that follows."""
    with contextlib.suppress(ScreenError, Unclear):
        if d.look().matching(r'"(.+)" already exists'):
            d.pause(1)
            d.seek("Cancel job")
            d.tap("Cancel job")


def dialogs(run):
    with run.step("C1-start", "Two files for the test, and the same names at another place"):
        run.phone.make_folder(WORK)
        run.watch()
        before = {name: read(run.phone, name) for name in SETTINGS}
        put(run, FROM, {name: f"new {name}\n".encode() for name in NAMES})
        put(run, INTO, {name: f"old {name}\n".encode() for name in NAMES})
        run.world.check("fixtures")
    for name in DIALOGS:
        run.part(lambda name=name: one_dialog(run, name))
    run.part(lambda: conflict(run))
    with run.step("C1-settings", "Font size and rotation are as before", alone=True) as notes:
        now = {name: read(run.phone, name) for name in SETTINGS}
        notes += [f"{name} {value}" for name, value in now.items()]
        if now != before:
            raise StepFailed("; ".join(f"{name} was {before[name]} and is {now[name]}" for name in now if now[name] != before[name]))
