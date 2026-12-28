# SPDX-License-Identifier: AGPL-3.0-or-later
"""The screens of version 0.2.x that are different now. Only the section "update-before" sees them: it fills an older release,
and "update-after" looks at the new one that was installed over it."""

LOCATIONS = ("Remote", "Storage access", "Editor")       # what was on the page "Locations & access…"; the rest was on View


def settings(app, group):
    """The old page that had what is in the [group] of Settings now."""
    if group not in LOCATIONS:
        return app.page("Settings")
    app.drawer()
    app.device.tap("Locations & access…")
    return app.device.wait("Locations & access")          # bookmarks and document folders push its end below the edge of the screen


def screen_has(choice, d):
    d.pause(0.5)
    return choice(d.look())


def transfer(app, names, destination, move):
    """The question with the destination, which opened from the file list."""
    d, verb = app.device, "Move" if move else "Copy"
    title = app.title(names, destination, move).partition(" → ")[0]
    d.tap(verb, which=-1)
    top = d.wait(title)[0].box[1]
    choice = lambda screen: screen.find(destination, which=0, below=top)
    for direction in ("down",) * 6 + ("up",) * 6:         # tabs and bookmarks can be more than the question has room for
        if screen_has(choice, d):
            break
        d.run("scroll", direction, "0.3", check=False)
        d.pause(0.5)
    node = d.steady(choice, "the destination")
    if not d.last.control(node).checked:
        d.press_at(*node.middle)
    # Not the first tab's folder, which the question offers by itself.
    d.until(lambda screen: (node := choice(screen)) and screen.control(node).checked and not screen.has("Checking destination…"), "the right destination", 30)
    d.tap(verb, which=0, below=top + 1)
    d.gone(title)
    app.allow_notifications()
