# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "look": what only eyes can judge. Every step takes a picture for the person who looks at the results."""
import tempfile
from pathlib import Path

from checks import Unclear
from editor import open_text
from gestures import Hand
from painted import crop, numbered
from phone import SHOWN_WORK, WORK
from steps_transfers import put
from world import StepFailed

LINES = 1200
TURNED = "photo\u202egpj.png"          # the character makes "gpj.png" read backwards
SPOKEN = TURNED.replace("\u202e", "\\u202e")
APP_NAME = "FileXplorer"


def line_numbers(run):
    app, d = run.app, run.device
    with run.step("Q5-numbers", "Line numbers in the editor around 10, 100 and 1000 (pictures for a person)"):
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/look")
        open_text(run, "lines.txt")
        for number in (10, 100, 1000):
            d.tap("More", which=0)
            d.tap("Go to line…")
            d.wait("Line number")
            d.fill("Line number", str(number))
            d.tap("Go")
            d.gone("Line number")
            d.hide_keyboard()
            d.pause(1)
            run.picture(f"look-lines-{number}", f"The editor at line {number} of {LINES}",
                        look=f"Editor: every line says its own number. Do the line numbers beside {number - 1} to {number + 1} say the same, "
                             "whole, none cut off, all right-aligned in their column?")
        d.tap("Close")
        d.wait("Refresh")


def other_apps(run):
    """Android's page to choose an app. It is opened, pictured and closed. No app on it is touched."""
    app, d = run.app, run.device
    for name, button, title in (("open", "Open with…", f"Open {SPOKEN} with"), ("share", "Share…", f"Share {SPOKEN}")):
        with run.step(f"N4-{name}", f"The page of \"{button}\" for a name with a hidden direction character (a picture for a person)", alone=True) as notes:
            app.restart()
            app.tab(1)
            app.go_phone(f"{SHOWN_WORK}/look")
            d.tap(f"Details and actions for {SPOKEN}")
            d.seek(button)
            d.tap(button, leaves=True)
            d.pause(4)
            screen = d.look()
            if any(node.label == "Rename…" for node in screen.nodes):
                raise StepFailed("Android's page did not open")
            shown = [word for node in screen.nodes for word in node.words if "photo" in word]
            run.picture(f"look-{name}-with", f"Android's page after \"{button}\" for {SPOKEN}", private=True,
                        look=f"Android's page to choose an app: the title names the file as \"{SPOKEN}\", with the six characters \\u202e written out. "
                             f"Wanted: \"{title}\"")
            d.back()
            d.pause(1)
            notes.append(f"named as {', '.join(shown) or 'nothing that agent-device can read'}")
            if any("\u202e" in word for word in shown):
                raise StepFailed("the hidden character itself is in the title")


# The home screen shows the other apps on the phone, so nothing of it is kept but the part with this app's icon.

def launcher_icon(run):
    app, d = run.app, run.device
    with d.nothing_kept(), run.step("Q7-icon", "The app's icon in the list of all apps (a picture of the icon alone, for a person)"):
        try:
            run.phone.key(3)
            d.pause(2)
            Hand(run).all_apps()
            d.seek(APP_NAME)
            icon = max((node for node in d.look().all(APP_NAME) if not node.editable), key=lambda node: node.box[2] * node.box[3], default=None)
            if icon is None:
                raise Unclear("the app is not in the list of all apps")
            with tempfile.TemporaryDirectory(dir=run.folder) as folder:
                whole = Path(folder) / "whole.png"
                d.run("screenshot", str(whole))
                part = crop(whole.read_bytes(), *icon.box)
            d.keep("look-icon", part, "The app's icon in the list of all apps")
            run.report.by_hand("The app's icon and name in the list of all apps: is the drawing centred, whole and sharp? Is nothing else on the picture?",
                               ["pictures/look-icon.png"])
        finally:
            run.phone.key(3)             # closes the list of all apps
            app.start()


def look(run):
    with run.step("look-start", "A text with many lines, and a file with a hidden direction character in its name"):
        run.phone.make_folder(WORK)
        run.watch()
        put(run, "look", {"lines.txt": "".join(f"This is line {number}\n" for number in range(1, LINES + 1)).encode(), TURNED: numbered(1)["n001.png"]})
    for part, steps in ((line_numbers, "Q5-numbers"), (other_apps, "N4-*"), (launcher_icon, "Q7-icon")):
        run.part(lambda part=part: part(run), steps)
    with run.step("look-files", "No file changed"):
        run.world.check("looking")
