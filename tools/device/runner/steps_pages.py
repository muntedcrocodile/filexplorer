# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "pages": the page Jobs, Settings, tabs, notifications, shortcuts, licences, and the file list with large text."""
import contextlib
import re

from app import DRAWER, LICENCES
from checks import Unclear, quote
from datacopy import type_command
from gestures import Hand
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from settings import changed, screen_size
from steps_archives import SFTP_HOME, server_write
from steps_connections import ensure
from steps_transfers import Side, hashes, judge, put
from world import StepFailed

CONFLICT = r'"(.+)" already exists'
WAITING, CHOICE = "Waiting for your choice", "File job needs your choice"
TARGET_SDK = 36
COMPONENTS = ("SSHJ", "Sora Editor", "zip4j", "Bouncy Castle")
SORT_UP, SORT_DOWN = "Sort by Name, ascending", "Sort by Name, descending"
CTRL, SHIFT, DIGIT = 113, 59, 7          # Android's key codes; the digit 1 is DIGIT + 1
PRESET = "auto-view"


def job_results(run):
    """A copy from a server with one file that cannot be read, and one that is skipped."""
    app, d, folder = run.app, run.device, f"{SFTP_HOME}/auto/results"
    files = {name: f"{name}\n".encode() for name in ("a-fine.txt", "b-locked.txt", "c-there.txt", "d-fine.txt")}
    with run.step("D1", "A job with failed and skipped items: the failed one first, right counts, and a question before the results go") as notes:
        for name, data in files.items():
            server_write(run, f"auto/results/{name}", data)
        run.checker.ssh(f"chmod 000 {quote(folder)}/b-locked.txt")
        try:
            put(run, "pages/results", {"c-there.txt": b"already there\n"})
            app.clear_jobs()
            Side(run, 1, "phone", SHOWN_WORK).show("pages/results")
            Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto").show("results")
            app.select(list(files))
            title = app.transfer(list(files), f"{SHOWN_WORK}/pages/results")
            line = app.finish(title, lambda path: ("Skip", False))
            notes.append(line)
            run.world.put("phone", "pages/results", hashes({name: files[name] for name in ("a-fine.txt", "d-fine.txt")}))
            run.world.check("the copy with a file that cannot be read")
            if not line.startswith("Completed with problems") or " · 1 failed" not in line or " · 1 skipped" not in line:
                raise StepFailed(f"the counts are wrong: {line}")
            results = app.results()
            kinds = [(each.split()[0], each.split()[1]) for each in results]
            if kinds[:2] != [("Failed", "b-locked.txt"), ("Skipped", "c-there.txt")] or sorted(kinds[2:]) != [("Done", "a-fine.txt"), ("Done", "d-fine.txt")]:
                raise StepFailed(f"the results are wrong, or in the wrong order: {'; '.join(results)}")
            run.words("a file on a server that may not be read, in a job", results[0], "pages-results")
            d.tap("Clear finished")
            d.wait("Clear finished jobs?")
            d.pause(1)
            d.tap("Cancel")
            d.gone("Clear finished jobs?")
            if not d.look().has(title):
                raise StepFailed("Cancel did not keep the job")
            d.tap("Clear finished")
            d.wait("Clear finished jobs?")
            d.pause(1)
            d.tap("Clear")
            d.gone(title)
            run.world.check("clearing the jobs")
        finally:
            run.checker.ssh(f"chmod 644 {quote(folder)}/b-locked.txt && rm -r {quote(folder)}", check=False)


BAR = ("Refresh", "Search here", "New file or folder", "Back", "Forward", "Selection 1", "Copy", "Cut", "Paste", "Delete", "Info", "Details and actions for one.txt")


def list_with_large_text(run):
    app, d, phone = run.app, run.device, run.phone

    def outside(screen, width, height):
        found = []
        for label in (*BAR, "More"):
            nodes = screen.all(label) or [node for node in screen.nodes if node.label.startswith(f"{label}, ")]      # "Paste, 4 waiting"
            good = [node for node in nodes if node.box[0] >= 0 and node.box[0] + node.box[2] <= width and node.box[1] + node.box[3] <= height
                    and min(node.box[2:]) >= d.pixels(12)]
            if len(good) < (2 if label == "More" else 1):
                found.append(label)
        return found
    for size in ("1.0", "1.3", "2.0"):
        with run.step(f"D2-{size.replace('.', '-')}", f"With text at {size} times its size, every button of the file list and of the bar below it can be used") as notes:
            app.tab(1)
            app.go_phone(f"{SHOWN_WORK}/pages/list")
            app.select(["one.txt"])
            with changed(run, font_scale=size):
                d.pause(2)
                screen = d.until(lambda screen: app.chosen(screen) == 1 and screen, "the selected file")
                if missing := outside(screen, *screen_size(phone)):
                    raise StepFailed(f"not on the screen, or cut off: {', '.join(missing)}")
                run.picture(f"pages-list-{size.replace('.', '-')}", f"The file list with one selected file and the bar below it, with text at {size} times its size")
                d.tap("More", which=-1)
                d.wait("Create archive…")
                d.back()
                app.clear_selection()
            notes.append(f"{len(BAR) + 2} buttons")


def notified(run, text):
    """Whether a notification with this text is there. Nothing about other notifications leaves the phone."""
    return run.phone.shell(f"dumpsys notification --noredact | grep -c -F {quote(text)}", check=False).strip() not in ("", "0")


def one_name(run):
    app, d = run.app, run.device
    with run.step("D3", 'The menu, the dialog, the job and the notification all say "Create archive"') as notes:
        run.phone.make_folder(f"{WORK}/pages/zip")
        run.phone.make_big(f"{WORK}/pages/zip/big.bin", 60)
        app.clear_jobs()
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/pages/zip")
        app.select(["big.bin"])
        d.tap("More", which=-1)
        d.tap("Create archive…")
        d.wait("Create")
        if not d.last.has("Create archive"):
            raise StepFailed("the dialog has another name than the menu")
        name = "one-name.zip"
        d.fill("File name", name)
        d.tap("Create")
        d.gone("Create")
        app.allow_notifications()
        app.start_of(f"Create archive {name}")
        end, seen = d.clock() + 30, False
        while not seen and d.clock() < end:
            seen = notified(run, f"Create archive {name}")
            d.pause(0.3)
        line = app.finish(f"Create archive {name}")
        judge(line, notes)
        if not seen:
            raise StepFailed("no notification about the running job said Create archive")
        run.phone.remove(f"{WORK}/pages/zip")
        run.world.check("the archive")


# Settings

def to_settings(run, group, label=None):
    run.app.settings(group)
    if label:
        run.device.seek(label)


def view_page(run):
    app, d = run.app, run.device

    def shown(*names):
        """Whether the list shows the files in this order."""
        app.page("Explore")
        app.at(f"{SHOWN_WORK}/pages/list")
        places = d.until(lambda screen: all(screen.has(name) for name in names) and [screen.find(name, which=0).box[1] for name in names], "the files")
        return places == sorted(places)

    def sort(wanted):
        to_settings(run, "View", re.compile(r"Sort by Name, .*"))
        if not d.look().has(wanted):
            d.tap(SORT_DOWN if wanted == SORT_UP else SORT_UP)
            d.wait(wanted)

    def ask(button, question, which=None):
        d.seek(button)
        d.tap(button, which=which)
        d.wait(question)
        d.pause(1)

    def save_preset():
        d.seek("New preset name")
        d.fill("New preset name", PRESET)
        d.tap("Save current")
    with run.step("D4-sort", "The sort button turns the order round, and says which way it goes"):
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/pages/list")
        to_settings(run, "View", SORT_UP)
        if not shown("one.txt", "three.txt", "two.txt"):
            raise StepFailed("the files are not in the order of their names")
        try:
            sort(SORT_DOWN)
            if not shown("two.txt", "three.txt", "one.txt"):
                raise StepFailed("the order did not turn round")
        finally:
            sort(SORT_UP)
    with run.step("D4-preset", "Replacing and deleting a preset asks first, and Cancel changes nothing"):
        to_settings(run, "View")
        save_preset()
        d.wait(PRESET)
        try:
            sort(SORT_DOWN)
            save_preset()
            d.wait(f'Replace preset "{PRESET}"?')
            d.pause(1)
            d.tap("Cancel")
            d.seek("New preset name")
            save_preset()
            d.wait(f'Replace preset "{PRESET}"?')
            d.pause(1)
            d.tap("Replace")
            d.gone(f'Replace preset "{PRESET}"?')
        finally:
            sort(SORT_UP)
        d.seek(PRESET)
        row = d.look().find(PRESET, which=-1).middle[1]

        def beside(label):
            return min(d.look().all(label), key=lambda node: abs(node.middle[1] - row)).middle
        for answer in ("Cancel", "Delete"):
            d.press_at(*beside("Delete"))
            d.wait(f'Delete preset "{PRESET}"?')
            d.pause(1)
            d.tap(answer, which=-1)
            d.gone(f'Delete preset "{PRESET}"?')
            if d.look().has(PRESET) != (answer == "Cancel"):
                raise StepFailed(f"after {answer} the preset is {'gone' if answer == 'Cancel' else 'still there'}")
    with run.step("D4-limit", "The edit limit refuses a number that is too large, and keeps a good one"):
        to_settings(run, "Editor", limit := re.compile(r"Edit limit \(MiB, .*"))
        label = d.look().matching(r"Edit limit \(MiB, up to (\d+)\)")[0]
        field = d.last.field(label[0])
        old = next(word for node in d.last.nodes if node is field or node.parent == field.index for word in node.words if word.isdigit())
        button = lambda screen: min(screen.all("Apply"), key=lambda node: abs(node.middle[1] - screen.field(label[0]).middle[1]))
        try:
            d.fill(label[0], str(int(label[1]) + 1))
            if not d.until(lambda screen: screen.has(f"The largest edit limit is {label[1]} MiB."), "the refusal") or button(d.last).enabled:
                raise StepFailed("a limit that is too large can be applied")
            d.fill(label[0], "7")
            d.press_at(*d.steady(button, "Apply").middle)
            d.pause(1)
            app.page("Explore")
            to_settings(run, "Editor", limit)
            kept = d.look().field(label[0])
            if not any("7" in node.words for node in d.last.nodes if node is kept or node.parent == kept.index):
                raise StepFailed("the new limit was not kept")
        finally:
            d.fill(label[0], old)
            d.press_at(*d.steady(button, "Apply").middle)
    with run.step("D4-clear", "Clear cache says what it did") as notes:
        to_settings(run, "Cache")
        for wanted in (r"Cleared .+|Nothing to clear yet\.", r"Nothing to clear yet\..*"):
            d.seek("Clear cache")
            d.until(lambda screen: screen.find("Clear cache").enabled, "the size of the cache", 30)
            d.tap("Clear cache")
            said = d.until(lambda screen: screen.matching(r"(Cleared|Nothing to clear|Could not clear).*"), "what was cleared", 20, look=0.1)[0][0]
            notes.append(said)
            if not re.fullmatch(wanted, said):
                raise StepFailed(f"the page says {said!r}")
            d.until(lambda screen: not screen.containing(said), "the message to go", 20)


# Tabs, waiting jobs and notifications

def running(run, mark):
    return run.phone.shell(f"ps -A -o ARGS | grep -c '[s]leep {mark}'", check=False).strip() not in ("", "0")


def close_tab(run):
    app, d, mark = run.app, run.device, "61735"
    with run.step("Q1-close", "Closing a tab with a running shell asks first; Cancel keeps the tab and its shell"):
        count = app.tab_count(d.look())
        app.new_tab()
        app.go_phone(f"{SHOWN_WORK}/pages/close-me")
        app.page("Terminal")
        d.pause(5)
        app.allow_notifications()
        d.run("type", f"sleep {mark}")
        d.run("keyboard", "enter")
        d.pause(2)
        if not running(run, mark):
            raise Unclear("the command in the terminal does not run")
        d.hide_keyboard()
        for answer, stays in (("Cancel", True), ("Close tab", False)):
            app.drawer()
            close = r"Close tab \d+, close-me"
            d.seek(re.compile(close))
            d.tap(d.last.matching(close)[0][0])
            d.wait("Close tab and end its shell?")
            d.pause(1)
            d.tap(answer, which=-1)
            d.gone("Close tab and end its shell?")
            d.pause(2)
            if d.look().matching(DRAWER):
                d.back()
                app.closed_drawer()
            now = app.tab_count(d.look())
            if now != count + stays or running(run, mark) != stays:
                raise StepFailed(f"after {answer} there are {now} tabs, and the shell {'runs' if running(run, mark) else 'has ended'}")


def typed_format(run):
    app, d, label, typed = run.app, run.device, "strftime format", "%H auto"
    with run.step("Q1-format", "A time format that was typed and not applied is still there after a look at another page"):
        to_settings(run, "View", label)
        old = next((word for node in d.last.nodes if node is d.last.field(label) or node.parent == d.last.field(label).index for word in node.words if "%" in word), None)
        d.fill(label, typed)
        app.page("Jobs")
        d.wait("Clear finished")
        to_settings(run, "View", label)
        if not d.look().containing(typed):
            raise StepFailed("the typed format is gone")
        if old:
            d.fill(label, old)


def waiting_job(run, number):
    """A copy that needs a choice, with its question on the screen."""
    app, d = run.app, run.device
    app.tab(1)
    app.go_phone(f"{SHOWN_WORK}/pages/ask{number}")
    app.select([f"ask{number}.txt"])
    title = app.transfer([f"ask{number}.txt"], f"{SHOWN_WORK}/pages/asked")
    d.wait(f'"ask{number}.txt" already exists')
    d.pause(1)
    return title


def put_off_again(run, names):
    """A tap on Jobs asks every question again that was put off, one after the other. Put them off once more."""
    app, d = run.app, run.device
    app.page("Jobs")
    while names:
        name = d.until(lambda screen: next((found[1] for found in screen.matching(CONFLICT) if found[1] in names), None),
                       f"Jobs to ask again about {' and '.join(sorted(names))}")
        d.pause(1)
        d.tap("Decide later")
        names = names - {name}
    d.gone("Decide later")


def decide_later(run):
    app, d = run.app, run.device
    for number in (1, 2, 3):
        put(run, f"pages/ask{number}", {f"ask{number}.txt": f"new {number}\n".encode()})
    put(run, "pages/asked", {f"ask{number}.txt": f"old {number}\n".encode() for number in (1, 2, 3)})
    Side(run, 2, "phone", SHOWN_WORK).show("pages/asked")
    with run.step("Q1-later", "Decide later on two jobs: Jobs in the bottom bar asks both again, both wait on the Jobs page, and both can be answered") as notes:
        app.clear_jobs()
        titles = []
        for number in (1, 2):
            titles.append(waiting_job(run, number))
            d.tap("Decide later")
            d.gone("Decide later")
        put_off_again(run, {"ask1.txt", "ask2.txt"})
        d.until(lambda screen: len(screen.all("Answer…")) == 2 and all((app.job(screen, title) or "").startswith(WAITING) for title in titles),
                "two jobs that wait for an answer")
        for left in (1, 0):
            d.tap("Answer…", which=0)
            d.until(lambda screen: screen.matching(CONFLICT), "the question")
            d.pause(1)
            d.tap("Skip")
            d.until(lambda screen: len(screen.all("Answer…")) == left and not screen.matching(CONFLICT), "the answer to count")
        for title in titles:
            judge(app.finish(title), notes, skipped=1)
        run.world.check("both answers")
    # The home screen and the notifications of other apps are nobody's business.
    with d.nothing_kept(), run.step("Q1-notice", "A copy that needs a choice shows a notification, and a tap on it opens the question") as notes:
        app.clear_jobs()
        title = waiting_job(run, 3)
        run.phone.key(3)
        d.pause(2)
        try:
            if not notified(run, CHOICE):
                raise StepFailed("there is no notification about the question")
            run.phone.shell("cmd statusbar expand-notifications")
            d.pause(2)
            d.last = None
            d.run("press", f'text="{CHOICE}"')
            d.until(lambda screen: screen.has('"ask3.txt" already exists'), "the question in the app", 20)
        finally:
            run.phone.shell("cmd statusbar collapse", check=False)
        d.pause(1)
        d.tap("Skip")
        judge(app.finish(title), notes, skipped=1)
        run.world.check("the answer after the notification")


# Keys and licences

SIGNS = {"Tabs": ("Places", "+ New tab"), "Explore": ("Refresh",), "Jobs": ("Clear finished",),
         "Settings": ("Local time", "New preset name", "Cache", "Remote", "About", "Storage access")}      # one for each place it may be scrolled to
PAGES = ("Tabs", "Explore", "Terminal", "Jobs", "Settings")


def page_shown(screen):
    """The terminal has no text to know it by, so it is the page without any of the others' signs."""
    return next((name for name, signs in SIGNS.items() if any(screen.has(sign) for sign in signs)), "Terminal")


def shortcuts(run):
    app, d, hand = run.app, run.device, Hand(run)

    def press(number):
        name = PAGES[number]
        hand.keys(CTRL, SHIFT, DIGIT + number + 1)
        d.until(lambda screen: page_shown(screen) == name, f"{name} after Ctrl+Shift+{number + 1}", 10)
        if number == 0:
            d.back()
            app.closed_drawer()
    with run.step("Q4", "Ctrl+Shift+1 to 5 open the pages, also from the terminal, and write nothing there"):
        app.tab(1)
        app.go_phone(f"{SHOWN_WORK}/pages/list")
        for number in (3, 1, 4, 2, 0):
            press(number)
        app.page("Terminal")
        d.pause(5)
        for number in (3, 2, 1, 2, 4, 2):
            press(number)
            d.pause(1)
        try:
            text = type_command(run, f"echo typed > {WORK}/pages/typed.txt", f"{WORK}/pages/typed.txt", 20)
        except Unclear:
            raise StepFailed("after the shortcuts a command in the terminal does nothing, so something else was typed too") from None
        run.phone.remove(f"{WORK}/pages/typed.txt")
        if text != "typed":
            raise StepFailed(f"the terminal wrote {text!r}")
        app.page("Explore")


def licences(run):
    app, d, hand = run.app, run.device, Hand(run)
    with run.step("Q7", "About has the copyright and all licences, and the AGPL can be read to its end") as notes:
        to_settings(run, "About", "About & licences")
        d.tap("About & licences")
        d.wait(LICENCES)
        if not d.last.containing("Copyright ©"):
            raise StepFailed("About has no copyright line")
        for name in COMPONENTS:
            with contextlib.suppress(ScreenError):
                d.seek(name)
                continue
            raise StepFailed(f"About does not list {name}")
        d.seek("FileXplorer")
        d.tap("FileXplorer")
        d.until(lambda screen: screen.containing("GNU AFFERO GENERAL PUBLIC LICENSE"), "the start of the AGPL")
        end = d.clock() + 300
        while not d.look().containing("how to apply and follow the GNU AGPL"):
            if d.clock() > end:
                raise StepFailed("the end of the AGPL cannot be reached")
            hand.fling(True, 3)
        d.back()
        d.seek(LICENCES)         # the page keeps its place
        app.to_files()
        found = re.search(r"\btargetSdk=(\d+)", run.phone.shell(f"dumpsys package {run.phone.package}", check=False))
        notes.append(f"targetSdk {found[1] if found else 'not told by the phone'}")
        if found and int(found[1]) != TARGET_SDK:
            raise StepFailed(f"targetSdk is {found[1]}, not {TARGET_SDK}")


def pages(run):
    with run.step("D-start", "Files on the phone, and a connection"):
        ensure(run, "sftp")
        run.phone.make_folder(WORK)
        run.watch()
        put(run, "pages/list", {f"{name}.txt": f"{name}\n".encode() for name in ("one", "two", "three")})
        put(run, "pages/close-me", {"x.txt": b"x\n"})
        run.world.check("fixtures")
    parts = {job_results: ["D1"], list_with_large_text: ["D2-*"], one_name: ["D3"], view_page: ["D4-*"], close_tab: ["Q1-close"], typed_format: ["Q1-format"],
             decide_later: ["Q1-later", "Q1-notice"], shortcuts: ["Q4"], licences: ["Q7"]}
    for part, steps in parts.items():
        run.part(lambda part=part: part(run), *steps)
