# SPDX-License-Identifier: AGPL-3.0-or-later
"""The app's text editor, as steps that the sections share, and the words that the app says after something."""
from screen import ScreenError

DRAFT = "Restore unsaved changes?"
CONFLICT = "File changed elsewhere"
NEW_NAME = "New file name"       # the app cannot replace the file, and offers to save a new one


def words(screen):
    """The longer texts on the screen. The phone's keyboard says nothing about the app."""
    return {word for node in screen.without_keyboard() for word in node.words if len(word) > 12}


def settled_words(d, before):
    """The words that appeared since [before], once they no longer change, such as after "Working…"."""
    d.pause(3)
    return " / ".join(sorted(words(d.look()) - before))


def save_question(name):
    return f"Save {name}?"


def open_text(run, name):
    """Open a text file. A draft that an earlier run left of it is thrown away, and the results say so."""
    d = run.device
    d.seek(name)
    d.tap(name)
    d.until(lambda screen: screen.has(DRAFT) or screen.has("Undo"), "the editor")
    d.pause(1)                    # the question comes after the text, and ignores taps at first
    if d.look().has(DRAFT):
        d.pause(1)
        d.tap("Discard")
        d.gone(DRAFT)
        run.app.tidy(f"discarded old unsaved changes to {name}")
    d.wait("Undo")


def text_field(d):
    return d.steady(lambda screen: next((each for each in screen.nodes if each.editable), None), "the text")


def write(d, text):
    """Replace the whole text in the editor."""
    d.run("fill", f"@{text_field(d).ref}", text)
    d.last = None
    d.hide_keyboard()
    d.until(lambda screen: any(each.editable and text in each.words for each in screen.nodes), "the new text")


def agree(d, name, seconds=15):
    """Answer the question before the first save of an opened file. It is a question, never an answer to Save."""
    question = save_question(name)
    top = d.wait(question, seconds)[0].box[1]
    before = words(d.last)
    d.pause(1)                    # the question ignores taps at first
    d.tap("Save", which=-1, below=top)
    d.until(lambda screen: not screen.has(question), "the question before saving to go away", 30)
    return before


def save(d, name):
    """Save the text, and give the words that appeared after that. None of them is a question that still waits."""
    before = words(d.look())
    d.tap("Save")
    before |= agree(d, name)
    d.until(lambda screen: not screen.containing("Saving…"), "the end of saving", 60)
    said = settled_words(d, before)
    if d.last.has(save_question(name)):
        raise ScreenError("the app asks again before saving")
    return said
