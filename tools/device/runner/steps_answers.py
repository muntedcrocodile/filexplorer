# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "answers": a double tap answers one question only, unsaved text survives, and a changed file is not overwritten silently."""
from app import ALL_CONFLICTS
from editor import CONFLICT as CHANGED, DRAFT, agree, open_text, save, save_question, words, write
from gestures import Hand
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_connections import add, connection
from steps_release import to_drafts
from steps_transfers import Side, hashes, judge, put
from world import StepFailed

LIST = "answers/list"
NAMES = [f"row{number:02}.txt" for number in range(60)]      # enough rows to lie behind every question
CONFLICT = r'"(.+)" already exists'


def only_the_list(run, address, seconds=2):
    """After a double tap: the folder's list, and nothing that the second tap opened, selected or asked."""
    d = run.device
    d.pause(seconds)
    screen = d.look()
    if not run.app.shows(screen, address) or screen.has("Undo") or screen.has("Cancel") or run.app.chosen(screen):
        raise StepFailed(f"after the double tap the screen is not the list any more: {' / '.join(sorted(words(screen)))[:300]}")


def one_job(run, title):
    """The Jobs page has this job once. Gives its status line."""
    line = run.app.finish(title)
    if (count := len(run.device.last.all(title))) != 1:
        raise StepFailed(f"there are {count} jobs instead of one")
    return line


def delete(run):
    app, address, name = run.app, f"{SHOWN_WORK}/{LIST}", NAMES[4]
    with run.step("C4-delete", "Two quick taps on Delete permanently: one job, one file, and nothing behind it opened") as notes:
        app.clear_jobs()
        app.tab(1)
        app.go_phone(address)
        app.select([name])
        title = app.delete([name], address, final=lambda label: notes.append(Hand(run).twice(label)))
        only_the_list(run, address)
        run.world.drop("phone", f"{LIST}/{name}")
        judge(one_job(run, title), notes)
        run.world.check("the double tap")


def discard(run):
    app, d, address = run.app, run.device, f"{SHOWN_WORK}/{LIST}"
    with run.step("C4-discard", "Two quick taps on Discard: the editor closes, the file is as before, and nothing behind it opened") as notes:
        app.tab(1)
        app.go_phone(address)
        open_text(run, NAMES[5])
        write(d, "not to be saved")
        d.tap("Close")
        d.wait("Save changes?")
        d.pause(1)
        notes.append(Hand(run).twice("Discard"))
        only_the_list(run, address)
        run.world.check("the double tap")


def overwrite(run):
    app, d, address, name = run.app, run.device, f"{SHOWN_WORK}/{LIST}", NAMES[6]
    path = f"{LIST}/{name}"

    def elsewhere(text):
        run.phone.put(f"{WORK}/{LIST}", {name: text}, when=1_700_000_000 + len(text))
        run.world.expected["phone"][path] = run.world.actual["phone"][path] = hashes({"": text})[""]     # by the runner, so not a loss

    def save_it():
        d.tap("Save")
        d.wait(CHANGED)
        d.pause(1)
    with run.step("Q5-overwrite", "A file that changed elsewhere: Save asks. Cancel and Reload keep the other text, two quick taps on Overwrite answer one question only, and the next one saves") as notes:
        app.tab(1)
        app.go_phone(address)
        open_text(run, name)
        write(d, "my first text")
        elsewhere(b"another text\n")
        save_it()
        d.tap("Cancel")
        d.gone(CHANGED)
        run.world.check("Cancel")
        save_it()
        d.tap("Reload")
        d.until(lambda screen: any(each.editable and "another text" in " ".join(each.words) for each in screen.nodes), "the text from elsewhere")
        run.world.check("Reload")
        write(d, "my second text")
        elsewhere(b"a third text\n")
        save_it()
        notes.append(Hand(run).twice("Overwrite"))
        d.gone(CHANGED)
        d.pause(2)
        if not d.look().has(save_question(name)):
            raise StepFailed("the second tap on Overwrite answered the next question, whether to save")
        run.world.check("the question whether to save")
        app.asked = [(f"{address}/{name}", "Replace", False)]
        agree(d, name)
        d.pause(2)
        if not d.look().has("Undo") or d.last.has("Cancel"):
            raise StepFailed("after the double tap the editor is not in front")
        now = run.phone.tree()
        mine = [hashes({"": text})[""] for text in (b"my second text", b"my second text\n")]
        if now.get(path) not in mine:
            raise StepFailed("Overwrite did not save the text of the editor")
        run.world.expected["phone"][path] = now[path]
        run.world.check("Overwrite")
        d.tap("Close")
        app.at(address)


def trust(run):
    app, d, server = run.app, run.device, run.servers["sftp"]
    name = connection("twice")
    with run.step("C4-trust", "Two quick taps on Trust and connect: the server's folder, and nothing in it opened") as notes:
        app.connections()
        if d.look().has(f"Delete {name}"):
            app.delete_connection(name)
        add(run, "twice", server)
        app.fingerprints = run.checker.fingerprints(server.port)
        d.seek(f"Edit {name}")
        d.tap(name)
        d.wait("Trust and connect", 30)
        if not any(d.last.containing(each) for each in app.fingerprints):
            raise ScreenError("the fingerprint on the screen is not the server's")
        d.pause(1)
        notes.append(Hand(run).twice("Trust and connect"))
        app.at(server.address)
        only_the_list(run, server.address)
        app.connections()
        app.delete_connection(name)
        app.to_files()


def paste(run):
    """Copied items still wait after a Paste, so only the app's own guard keeps a second tap from copying them again."""
    app, d, hand = run.app, run.device, Hand(run)
    with run.step("C4-paste", "Two quick taps on Paste, and two slower ones: one job each, and nothing copied twice") as notes:
        put(run, "answers/once", {})
        app.clear_jobs()
        Side(run, 2, "phone", SHOWN_WORK).show("answers/once")
        Side(run, 1, "phone", SHOWN_WORK).show(LIST)
        for name, gap in ((NAMES[10], 100), (NAMES[11], 250)):
            app.tab(1)
            app.select([name])
            title = app.transfer([name], f"{SHOWN_WORK}/answers/once", final=lambda button, gap=gap: notes.append(hand.twice(button.label, gap)))
            d.pause(3)
            run.world.put("phone", "answers/once", hashes({name: f"{name}\n".encode()}))
            judge(one_job(run, title), notes)
            run.world.check("the double tap on Paste")


def conflicts(run):
    app, d, hand = run.app, run.device, Hand(run)
    into, names = f"{SHOWN_WORK}/answers/into", [f"file{number}.txt" for number in range(5)]
    taps = (("Skip", 100), ("Skip", 200), ("Replace", 100), ("Replace", 200), ("Replace", None))
    with run.step("P2", "Questions about files that exist: two quick taps answer one question, and the next one waits") as notes:
        put(run, "answers/from", {name: f"new {name}\n".encode() for name in names})
        put(run, "answers/into", {name: f"old {name}\n".encode() for name in names})
        app.clear_jobs()
        Side(run, 2, "phone", SHOWN_WORK).show("answers/into")
        Side(run, 1, "phone", SHOWN_WORK).show("answers/from")
        app.select(names)
        title, seen = app.transfer(names, into), []
        for choice, gap in taps:
            name = d.until(lambda screen: next((match[1] for match in screen.matching(CONFLICT) if match[1] not in seen), None), "the next question", 20)
            if seen:            # it must still be there after 3 s, without any tap
                end = d.clock() + 3
                while d.clock() < end:
                    if not d.look().has(f'"{name}" already exists'):
                        raise StepFailed(f"the question about {name} was answered by the second tap on {choice}")
                    d.pause(0.5)
            else:
                d.pause(2)
            if d.last.control(d.last.find(ALL_CONFLICTS)).checked:
                raise StepFailed("the answer would count for all files")
            seen.append(name)
            app.asked.append((f"{into}/{name}", choice, False))
            if gap:
                notes.append(f"{choice}: {hand.twice(choice, gap)}")
            else:
                d.tap(choice)
        line = app.finish(title)
        for name, (choice, _) in zip(seen, taps):
            if choice == "Replace":
                run.world.expected["phone"][f"answers/into/{name}"] = run.world.expected["phone"][f"answers/from/{name}"]
        run.world.check("the answers")
        judge(line, notes, skipped=2)


# Unsaved text

def drafts(run):
    app, d, phone = run.app, run.device, run.phone
    folder, texts = f"{SHOWN_WORK}/answers/drafts", {"one.txt": "an unsaved line in one", "two.txt": "a longer unsaved line in two"}

    def listed(name):
        return lambda screen: screen.has(name) and screen.containing(f" · {len(texts[name])} characters · ")

    def kept(*names):
        to_drafts(run)
        d.pause(1)
        screen = d.look()
        if wrong := [name for name in texts if bool(listed(name)(screen)) != (name in names)]:
            raise StepFailed(f"Recovery drafts is wrong about {', '.join(wrong)}")
        app.restart()

    def reopen(name, answer):
        app.go_phone(folder)
        d.seek(name)
        d.tap(name)
        d.wait(DRAFT)
        d.pause(1)
        d.tap(answer)
        d.gone(DRAFT)
    with run.step("P1", "Unsaved text survives a force-stop; Not now keeps it, Discard removes only that one, Restore brings it back") as notes:
        put(run, "answers/drafts", {name: f"{name} as saved\n".encode() for name in texts})
        for name, text in texts.items():
            app.start()
            app.tab(1)
            app.go_phone(folder)
            open_text(run, name)
            write(d, text)
            d.pause(15)
            phone.force_stop()
        app.restart()
        kept(*texts)
        reopen("one.txt", "Not now")
        app.restart()
        kept(*texts)
        notes.append("Not now keeps the draft")
        reopen("one.txt", "Discard")
        app.restart()
        kept("two.txt")
        notes.append("Discard removes only this draft")
        run.world.check("the files are unchanged until something is saved")
        reopen("two.txt", "Restore")
        d.until(lambda screen: any(each.editable and texts["two.txt"] in each.words for each in screen.nodes), "the restored text")
        run.picture("answers-restored", "The text editor with one line of restored text that is not saved yet")
        save(d, "two.txt")
        d.tap("Close")
        app.at(folder)
        now = phone.tree().get("answers/drafts/two.txt")
        if now not in [hashes({"": f"{texts['two.txt']}{end}".encode()})[""] for end in ("", "\n")]:
            raise StepFailed("the restored text was not saved")
        run.world.expected["phone"]["answers/drafts/two.txt"] = now
        run.world.check("saving the restored text")
        kept()


def answers(run):
    with run.step("C4-start", "A folder with many files, so that one lies behind every question"):
        run.phone.make_folder(WORK)
        run.watch()
        put(run, LIST, {name: f"{name}\n".encode() for name in NAMES})
        run.world.check("fixtures")
    for part, step in ((delete, "C4-delete"), (discard, "C4-discard"), (overwrite, "Q5-overwrite"), (paste, "C4-paste"), (trust, "C4-trust"),
                       (conflicts, "P2"), (drafts, "P1")):
        run.part(lambda part=part: part(run), step)
