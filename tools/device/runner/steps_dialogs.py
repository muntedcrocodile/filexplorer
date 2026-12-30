# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "dialogs": with text at twice its size, every part of the questions can be brought onto the screen."""
import contextlib
import re

from app import ALL_CONFLICTS, WAITING
from checks import Unclear
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from settings import SETTINGS, big_font, read
from steps_paste import edit
from steps_transfers import Side, judge, put
from world import StepFailed

FROM, INTO = "big-font/from", "big-font/into"
NAMES = ("one.txt", "two.txt")
UPRIGHT, WIDE = ("upright", False), ("on its side", True)


def quoted(text):
    return re.escape(text)


# Each part is a pattern for a whole label. "Rename" is both the title and the button. The two need not be on the screen together,
# because the whole question can scroll, so each is told by its side of the field.
CONFLICT = [r"Existing: .+", r"Incoming: .+", rf"{quoted(f'{SHOWN_WORK}/{INTO}')}/(one|two)\.txt", quoted(ALL_CONFLICTS),
            "Skip", "Keep both", "Replace", "Cancel job", "Decide later"]
DIFFERENT = ["Some items are different since Copy", r"Paste into .+", r"one\.txt", r"Changed since Copy\. The present version is pasted\.", "Paste 2 items", "Cancel"]
DIALOGS = {
    "new": ("New file or folder", ["Folder", "Empty file", "Name", "Create", "Cancel"]),
    "rename": ("Rename…", ["New name", ("Rename", "above", "New name"), ("Rename", "below", "New name"), "Cancel"]),
    "waiting": ("Copy", [r"Copied: 1 item waiting", quoted("Keep modification times where supported"), quoted("Keep permissions where possible"),
                         quoted("Verify copies by SHA-256 read-back"), r"For these items only\..*", "Cancel copy", "Close"]),
    "permissions": ("Permissions (chmod)…", ["Owner read", "Group write", "Others execute", "Octal", "Apply", "Cancel"]),
    "delete": ("Delete", [r"This cannot be undone.*", r"Checked \d+ item\(s\)", r"• .*one\.txt", "Delete permanently", "Cancel"]),
}


def missing_parts(d, parts, tries=20):
    """The patterns in [parts] of which no whole label comes onto the screen, not even cut to one line, while everything is scrolled
    down and then up. It does not stop where a scroll changes nothing: a text that is taller than its room looks the same all the
    time that it goes by, and the next part comes after it."""
    left = [part if isinstance(part, tuple) else (part, None, None) for part in parts]

    def seen(screen, pattern, side, other):
        labels = {word for node in screen.nodes for word in node.words if re.fullmatch(pattern, word, re.S)}
        found = [node.box[1] for label in labels for node in screen.all(label) if node.box[3] >= d.pixels(12)]
        if side is None:
            return bool(found)
        lines = [node.box[1] for node in screen.all(other)]
        return any(y < line if side == "above" else y > line for y in found for line in lines)
    for direction in ("down",) * tries + ("up",) * tries:
        screen = d.look()
        left = [part for part in left if not seen(screen, *part)]
        if not left:
            return []
        d.run("scroll", direction, "0.4", check=False)
        d.pause(0.5)
    screen = d.look()
    return [pattern.replace("\\", "") + (f" {side} {other}" if side else "") for pattern, side, other in left if not seen(screen, pattern, side, other)]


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
        end = "Cancel"
        if name == "waiting":
            app.note(["one.txt"])
            d.tap(d.last.matching(WAITING)[-1][0])
            end = "Close"
        else:
            d.tap(button, which=-1)
        d.wait(end)
        for way, wide in (UPRIGHT, WIDE):
            with big_font(run, wide):
                d.hide_keyboard()
                if missing := missing_parts(d, parts):
                    d.evidence(run.folder / f"unreached-{name}-{'wide' if wide else 'upright'}")     # the way it looks now
                    raise StepFailed(f"{way}: cannot be reached: {', '.join(missing)}")
                run.picture(f"dialogs-{name}-{'wide' if wide else 'upright'}",
                            f"The question {button!r} with very large text, with the phone {way}. It may be scrolled")
            notes.append(f"{way}: {len(parts)} parts reached")
        d.seek(end, patience=5)
        d.tap(end)
        d.gone(parts[0] if name == "waiting" else end)
        app.drop_waiting()
        run.world.check(f"looking at the question {button!r}")


def different(run):
    """The question at Paste about items that are not as they were."""
    app, d = run.app, run.device
    with run.step("C1-different", "With text at twice its size, all of the question about items that changed since Copy can be reached and used") as notes:
        app.clear_jobs()
        Side(run, 2, "phone", SHOWN_WORK).show("big-font/new")
        Side(run, 1, "phone", SHOWN_WORK).show("big-font/changing")
        app.select(list(NAMES))

        def go():
            edit(run, "big-font/changing/one.txt", b"another text since Copy\n")
            app.tab_at(f"{SHOWN_WORK}/big-font/new")

        def question(_):
            for way, wide in (UPRIGHT, WIDE):
                with big_font(run, wide):
                    if missing := missing_parts(d, DIFFERENT):
                        d.evidence(run.folder / f"unreached-different-{'wide' if wide else 'upright'}")
                        raise StepFailed(f"{way}: cannot be reached: {', '.join(missing)}")
                    run.picture(f"dialogs-different-{'wide' if wide else 'upright'}",
                                f"The question about items that changed since Copy, with very large text and the phone {way}. It may be scrolled")
                    notes.append(f"{way}: {len(DIFFERENT)} parts reached")
                    if wide:
                        d.seek("Paste 2 items", patience=5)
                        d.tap("Paste 2 items")
                        d.gone("Paste 2 items")
        line = app.finish(app.transfer(list(NAMES), f"{SHOWN_WORK}/big-font/new", go=go, checked=question))
        run.world.put("phone", "big-font/new", run.world.part("phone", "big-font/changing"))
        run.world.check("Paste with the present version")
        judge(line, notes)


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
                        d.seek(ALL_CONFLICTS, patience=5)
                        d.set_check(ALL_CONFLICTS, True)
                        d.seek("Skip", patience=5)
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
        put(run, "big-font/changing", {name: f"{name}\n".encode() for name in NAMES})
        put(run, "big-font/new", {})
        run.world.check("fixtures")
    for name in DIALOGS:
        run.part(lambda name=name: one_dialog(run, name), f"C1-{name}")
    run.part(lambda: different(run), "C1-different")
    run.part(lambda: conflict(run), "C1-conflict")
    with run.step("C1-settings", "Font size and rotation are as before", alone=True) as notes:
        now = {name: read(run.phone, name) for name in SETTINGS}
        notes += [f"{name} {value}" for name, value in now.items()]
        if now != before:
            raise StepFailed("; ".join(f"{name} was {before[name]} and is {now[name]}" for name in now if now[name] != before[name]))
