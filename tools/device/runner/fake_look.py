# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with Go to line, and two pages of Android: the choice of another app, and the home screen."""
from pathlib import Path

from fake_grid_servers import GridServersApp
from painted import picture

OTHERS = ("Private diary", "Somebody's bank")      # other apps, which no kept file may name


class LookApp(GridServersApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.outside, self.drawer = None, False

    def draw_details(self, name):
        super().draw_details(name)
        for button, title in (("Open with…", "Open {} with"), ("Share…", "Share {}")):
            shown = name if "Share" in button and self.bad("the title of Share has the hidden character") else self.visible(name)
            self.node(button, lambda text=title.format(shown): None if self.bad("no page of other apps opens") else setattr(self, "outside", text))

    def draw_editor(self, path, message=None):
        super().draw_editor(path, message)
        self.node("More", lambda: self.show("line", path), x=1200, y=100, width=100)

    def draw_line(self, path):
        self.node("Go to line…", lambda: self.show("number", path))

    def draw_number(self, path):
        self.node("Go to line")
        self.field("Line number")
        self.node("Go", lambda: self.show("editor", path))

    def draw(self):
        if self.outside is None:
            return super().draw()
        self.nodes, self.y = [], 100
        if self.outside == "home":
            for number, name in enumerate(OTHERS if not self.drawer or self.bad("the app has no icon") else (OTHERS[0], "FileXplorer", OTHERS[1])):
                self.node(name, x=80 * number, y=40, width=80)
        else:
            self.node(self.outside)
            self.node("Gallery")
        return self.nodes

    def command(self, *args, stdin=None):
        if args[0] == "press" and args[1].startswith("text="):
            self.outside = "home" if self.bad("the notification opens nothing") else None
            return super().command(*args, stdin=stdin)
        if args[0] == "open":
            self.outside, self.drawer = None, False
        if self.outside:
            if args[0] == "swipe":
                self.drawer = True
            elif args[0] == "back":
                self.outside = None
            elif args[0] == "screenshot":
                Path(args[1]).write_bytes(picture("017", (20, 90, 140)))
            if args[0] != "snapshot":
                return ""
        return super().command(*args, stdin=stdin)

    def shell(self, command, stdin=None):
        if command == "input keyevent 3":
            self.outside, self.drawer = "home", False
            return 0, ""
        return super().shell(command, stdin)
