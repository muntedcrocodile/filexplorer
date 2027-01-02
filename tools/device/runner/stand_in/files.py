# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in's file page: the list and the grid, their gestures, Copy, Cut and Paste, the tabs, and the search."""
import fnmatch
import hashlib
import json
import os
import re
from pathlib import Path
from urllib.parse import unquote

from stand_in.jobs import SAID
from stand_in.places import HOME, LOCAL, PLACES, STORAGE, TREE

KEEP_TIMES = "Keep modification times where supported"
# What the app may not list, and what it says there
REFUSED = {"/": ("/ is the top of the filesystem", "Android does not allow this app to list /"),
           f"{LOCAL}/Android/data": (f"Android does not allow this app to list {LOCAL}/Android/data",)}
PICTURES = (".png", ".jpg", ".webp", ".gif", ".pdf", ".mp4", ".apk")
WIDTH, TOP, ROW = 1440, 440, 130
ASKED = 5                # looks until a visible thumbnail is made
LARGE = 8 * 1024 * 1024  # bytes of a file that the search looks at


class Files:
    def begin(self):
        self.tabs, self.active, self.came, self.behind = [LOCAL], 0, {}, {}       # [came] has the connection of a tab, [behind] where it was on the phone before
        self.grids, self.places, self.made, self.waiting = set(), {}, {}, 0       # the tabs with a grid; how far a folder is scrolled; the thumbnails
        self.bookmarks, self.down, self.busy, self.density = {}, False, 0.0, None
        self.kept_options, self.kept = None, True                # an option of the paste before; whether there is something to clear in the cache
        self.only_shown = self.unseen = None                     # a folder that is not there, but in the list; and the other way round
        self.flings = 0

    def end_app(self):
        self.selected, self.source, self.back, self.stale, self.listing = [], None, None, None, None       # [source]: where a job starts from
        self.noted = self.noted if self.running and self.noted and self.bad("the cut files outlive the app") else None      # what Copy or Cut noted
        self.found, self.search, self.show_problems = "ok", {}, False
        for each in ("search name", "mode", "Min size", "Containing text (optional)"):
            self.text.pop(each, None)
        if self.bad("the tabs are lost"):
            self.tabs = [LOCAL] * len(self.tabs)
        if self.bad("the grid is lost after a force-stop"):
            self.grids = set()

    # Where

    def real(self, address):
        """The file or folder on this machine that stands for [address]."""
        if "!/" in address:
            container, inside = address.rsplit("!/", 1)
            return self.unpacked(container) / inside
        if address.startswith(TREE):
            return self.root / "sdcard" / unquote(address.split(f"/document/{STORAGE}", 1)[1])
        for start, place in ((HOME, self.home), (LOCAL, self.root / "sdcard")):
            if address.startswith(start):
                return place / address[len(start):].lstrip("/")
        server = self.servers[self.server_of(address)]
        return self.root / "check" / server.key / address[len(server.display):].removeprefix("/data").lstrip("/")

    def server_of(self, address):
        return next((name for name, server in self.servers.items() if address.startswith(server.display)), None)

    @property
    def here(self):
        return self.source or self.tabs[self.active]

    def under(self, name):
        """The address of an item in the active tab's folder."""
        return f"{self.here.removesuffix('/')}/{name}" if not self.here.endswith("!/") else f"{self.here}{name}"

    def move_to(self, address):
        if self.server_of(self.here) is None:
            self.behind[self.active] = self.here
        self.tabs[self.active], self.selected, self.listing = address, [], None
        if self.server_of(address) is None:
            self.came.pop(self.active, None)
        self.found = self.state()
        self.request()
        self.shell_follows(address)

    def go_back(self):
        if self.back:
            if self.bad("the place is forgotten"):
                self.places.clear()
            self.move_to(self.back)
            self.back = None

    def removed(self):
        """Whether the connection of the active tab was deleted."""
        return self.server_of(self.here) is not None and self.came.get(self.active, "") not in ("", *self.connections)

    def blind(self, path):
        """Whether Android hides [path] from the app: a file that another app made, while all-files access is off."""
        return ("access" not in self.trusted and not self.fresh and str(path).startswith(str(self.root / "sdcard")) and path.is_file()
                and path.parent.name != "target" and "auto/" in str(path))

    def state(self):
        """What a folder is like. The app finds it out when it opens the folder, and again after Refresh or Retry."""
        folder = self.real(self.here) if "/folders" in self.here else None
        return "ok" if folder is None or folder.is_dir() and os.access(folder, os.R_OK) else "closed" if folder.is_dir() else "gone"

    def look_again(self):
        self.found = self.state() if self.found == "ok" or not self.bad("Retry does nothing") else self.found
        if self.tab_name_of_connection() and not self.usable() and self.connections[self.came[self.active]][1]:
            self.ask_key_again()

    def items(self):
        """What the active tab's folder shows, in its order."""
        folder = self.real(self.here) if self.here not in REFUSED else None
        if self.tab_name_of_connection() in self.shut_out or not (folder and folder.is_dir() and os.access(folder, os.R_OK)):
            return []
        shown = [path for path in folder.iterdir() if not self.blind(path) and self.stale != (self.here, path.name) and path != self.unseen]
        ordered = sorted(shown, key=lambda path: (not path.is_dir() or path.is_symlink(), path.name))
        return ordered[::-1] if self.down and not self.bad("the sort button does nothing") else ordered

    # How large, and what is on the screen

    @property
    def as_grid(self):
        return self.active in self.grids

    @property
    def tile(self):
        """The width and the height of a tile, and the gap between two."""
        dp = lambda value: round(value * (self.density or 560) / 160)
        gap = dp(3 if self.bad("the gaps are too wide") else 2)
        return (WIDTH - 5 * gap) // 4, (WIDTH - 5 * gap) // 4 + dp(42), gap

    @property
    def bottom(self):
        return 2530 if self.noted and not self.noted["pastes"] else 2640

    @property
    def place(self):
        """The grid and the list are scrolled on their own."""
        return self.here, self.as_grid and not self.bad("the grid and the list share their place")

    def slide_by(self, pixels):
        number = len(self.items())
        high = -(-number // 4) * (self.tile[1] + self.tile[2]) if self.as_grid else number * ROW
        self.places[self.place] = min(max(self.places.get(self.place, 0) + pixels, 0), max(0, high + 110 - (self.bottom - TOP)))

    def spots(self):
        """(path, left, top, width, height) of everything on the screen."""
        base = TOP + 110 - self.places.get(self.place, 0)
        width, height, gap = self.tile if self.as_grid else (WIDTH, ROW - 4, 4)
        for number, path in enumerate(self.items()):
            row, column = divmod(number, 4 if self.as_grid else 1)
            spot = (gap + column * (width + gap) if self.as_grid else 0, base + row * (height + gap), width, height)
            if spot[1] + spot[3] > TOP and spot[1] < self.bottom:
                yield path, *spot

    # Drawing

    def draw_explore(self):
        if self.removed():
            return self.draw_removed()
        if (name := self.tab_name_of_connection()) in self.shut_out and name not in self.cancelled:
            return self.draw_sign_in(name)
        here, grid, container = self.here, self.as_grid, self.container_of(self.here)
        for i, (label, act) in enumerate((("Back", self.go_back), ("Forward", None), ("Switch to list view" if grid else "Switch to grid view", self.turn),
                                          ("Search here", self.open_search), ("Refresh", self.look_again), ("Remove bookmark" if here in self.bookmarks else "Bookmark", lambda: self.show("bookmark")),
                                          ("New file or folder", self.open_new), ("More", lambda: self.show("menu")))):
            self.node(label, act, x=i * 100, y=100, width=90)
        self.node(f"Location {here}", x=0, y=200, width=1400)
        climb = here.split("/") if "!/" not in here else []
        for i in range(len(climb) - 1, 2, -1):
            self.node(climb[i], lambda i=i: self.move_to("/".join(climb[:i + 1])), x=100 * i, y=210, width=90)
        above = container.rpartition("/")[0] if container and here.endswith("!/") else here.rpartition("/")[0]
        if not self.places.get(self.place) and here != "/":
            self.node("Top of the archive · tap to show it in its folder" if container and here.endswith("!/") else f"Parent folder {above}", lambda: self.move_to(above), x=5, y=TOP,
                      width=351 if self.bad("the parent row is as narrow as a tile") else 1430)
        self.y = TOP
        words, buttons = self.instead()
        for text in words:
            narrow = here in REFUSED and self.bad("a message is as narrow as a tile")
            self.node(text, x=40, width=300 if narrow else 1200, height=400 if narrow else 60)
        for label, act in buttons.items():
            self.node(label, act)
        if not words:
            self.think()
        spots = list(self.spots()) if not words else []
        if words and not self.listing and not (container and self.real(container).is_file()):
            self.node("Could not list this folder", x=0, y=255, width=1400)
        elif not words:
            self.draw_status(spots)
        jump = 84 if not grid and self.loading(spots) and self.bad("the rows move while thumbnails load") else 0
        for path, *box in spots:
            self.draw_tile(path, *box) if grid else self.draw_row(path, box[1] + jump)
        if self.only_shown and self.only_shown.parent == self.real(here):
            self.node(f"{self.only_shown.name}/")
        if not words and not self.items():          # an archive that waits for an answer is not unpacked
            self.draw_empty()
        if self.fresh and "access" not in self.trusted:
            self.node("All-files access is off: shared storage listings may be incomplete.", x=0, y=2550, width=1000)
            self.node("Grant", lambda: setattr(self, "over", "access"), x=1100, y=2550, width=200)
        self.draw_bar()
        return None

    def instead(self):
        """What the page says instead of a list, and the buttons below that."""
        here, container = self.here, self.container_of(self.here)
        if self.listing:
            return ("Listing…",), {}
        if here in REFUSED:
            return REFUSED[here], {}
        if self.found == "closed":
            return ("Empty folder" if self.bad("a closed folder is called empty") else 'Your account on 127.0.0.1 is not allowed to do this with "closed".',), {"Retry": self.look_again}
        if self.found == "gone":
            return ('"gone" no longer exists. Refresh to update the list.',), {"Go to parent": lambda: self.move_to(here.rpartition("/")[0])}
        if not (self.real(container).is_file() if container else self.real(here).is_dir()):
            return ("This folder no longer exists.",), {}
        return self.closed_archive(container) if container and here.endswith("!/") else ((), {})

    def draw_empty(self):
        off = "access" not in self.trusted and self.real(self.here).is_dir() and any(self.real(self.here).iterdir())
        self.node("Nothing is visible without all-files access." if off and not self.bad("a folder with hidden files is called empty") else "Empty folder", width=1200, height=60)
        if off:
            self.node("Grant")

    def draw_status(self, spots):
        """The line above the list."""
        loading, number = self.loading(spots), len(self.items())
        broken = sum(path.name.startswith("broken") and path.suffix in PICTURES and b"PNG" not in path.read_bytes()[:9] for path in self.items())
        allocated = " · 1.0 MB allocated" if self.here.startswith(LOCAL) else ""
        self.node(f"{number} shown{allocated} · listed 12:34:56" + (f" · {loading} thumbnails loading" if loading else "")
                  + (f" · {broken} thumbnail{'s' * (broken != 1)} failed" if broken else ""), x=0, y=255, width=1400)

    def draw_tile(self, path, x, y, width, height):
        chosen, folder = path.name in self.selected, path.is_dir()
        check = (f"{'Deselect' if chosen else 'Select'} {path.name}", lambda: self.toggle(path.name), x + 14, 63, 63)
        details = self.items()[0].name if self.bad("Details of another file") else path.name
        for label, act, left, size, tall in ((path.name + ", folder" * folder + ", selected" * chosen, lambda: self.touch(path), x, width, height), *([check] if self.selected else []),
                                             (f"Details and actions for {path.name}", lambda: self.show("details", details), x + width - 112, 112, 112)):
            top = max(y, TOP)
            if top < self.bottom:
                self.node(label, act, x=left, y=top, width=size, height=min(y + tall, self.bottom) - top)

    def draw_row(self, path, y):
        folder = path.is_dir() and not path.is_symlink()
        row = self.node("", lambda: self.touch(path), kind="group", x=0, y=y, width=1400)
        self.node(self.visible(path.name) + "/" * folder, y=y, parent=row)
        self.node("", lambda: self.toggle(path.name), x=0, y=y, width=112, hidden=True)
        self.node(f"Details and actions for {self.visible(path.name)}", lambda: self.show("details", path.name), x=1300, y=y, width=90)

    def draw_removed(self):
        self.ask(self.here, "Remote location unavailable", "The saved connection was removed.", {"Connection settings…": lambda: self.show("connections")})
        if self.active in self.behind:
            self.node("Back", lambda: self.move_to(self.behind.pop(self.active)))
        for i, name in enumerate(("Copy", "Cut", "Paste", "Delete", "More", "Info") if not self.old else ()):      # the bar is there, and nothing in it can be used
            self.node(name, x=i * 180, y=2650, width=170, kind="button", enabled=False)

    def draw_bar(self):
        """The bar below the files, and above it the line about the items that wait."""
        if self.old:
            return self.draw_old_bar()
        number, noted = len(self.selected), self.noted
        reason = self.grey() if noted else None
        paste = "Paste" + (f", {len(noted['names'])} waiting" if noted and noted["pastes"] else "") + (", unavailable" if reason else "")
        for i, (label, act, on) in enumerate((
                (f"Selection {number}", lambda: self.show("chosen"), number), ("Copy", lambda: self.note("Copy"), number), ("Cut", lambda: self.note("Cut"), number),
                (paste, None if reason else self.paste, noted), ("Delete", lambda: self.show("delete"), number),
                ("More", lambda: self.show("selection"), True), ("Info", lambda: self.show("details", self.selected[0]), number == 1))):
            cut_off = label == "Info" and self.big and self.bad("a button is cut off with large text")
            self.node(label, act, x=1400 if cut_off else 200 * i, y=2650, width=190, enabled=bool(on))
        if noted and not noted["pastes"]:
            self.node(self.waiting_line(), lambda: self.show("waiting"), x=0, y=2540, width=1200)
            if reason:
                self.node(reason, x=0, y=2590, width=1200)
            self.node("Cancel cut" if noted["cut"] else "Cancel copy", self.forget_noted, x=1250, y=2540, width=100)
        return None

    # Touching the files

    def toggle(self, name):
        self.selected.remove(name) if name in self.selected else self.selected.append(name)

    def touch(self, path):
        if self.selected:
            return None if path.name in self.selected and self.as_grid and self.bad("a tap does not take a tile out") else self.toggle(path.name)
        if path.is_dir() and not path.is_symlink():
            self.back = self.here
            return self.move_to(self.under(path.name))
        return self.open(path)

    def turn(self):
        self.grids ^= {self.active, 0, 1} if self.bad("the grid is for every tab") else {self.active}
        self.flings = 0

    def finger(self, points):
        """A finger goes along [points], which are (milliseconds, x, y). The first one is held."""
        at = lambda x, y: next((path.name for path, left, top, width, height in self.spots() if left <= x < left + width and top <= y < top + height), None)
        anchor, base = at(*points[0][1:]), list(self.selected)
        if anchor is None:
            return
        self.selected = base + [anchor] * (anchor not in base)
        for (before, *_), (now, x, y) in zip(points, points[1:]):
            for _ in range(now // 1000 - before // 1000):
                self.tick()
            self.clock.now += (now - before) / 1000
            if (y >= self.bottom or y <= TOP) and not self.bad("the edges do not scroll"):
                self.slide_by((1 if y > TOP else -1) * (now - before) * 2)
            y = min(max(y, TOP + 5), self.bottom - 5)
            if under := at(x, y) or at(x - 10, y - 10):
                order = [path.name for path in self.items()]
                first, last = sorted((order.index(anchor), order.index(under)))
                chosen = order[first + (last - first > 3 and self.bad("a drag forgets the first tile")):last + 1]
                chosen += self.selected if self.bad("a drag never gets smaller") else [] if self.bad("a drag drops the earlier selection") else base
                self.selected = [name for name in order if name in chosen]
        order = [path.name for path in self.items()]
        if order[0] == "big.bin" and self.bad("the copy ends and the selection moves"):
            self.selected = [order[order.index(each) - 1] for each in self.selected]

    def do_longpress(self, x, y, *_, stdin=None):
        self.finger([(0, int(x), int(y))])

    def do_gesture(self, _, path, *more, stdin=None):
        points = [(each["offsetMs"], each["point"]["x"], each["point"]["y"]) for each in json.loads(path)["samples"]]
        if self.page == "Terminal":
            return self.swiped(points[-1][1] - points[0][1], points[-1][0], points[0][2])
        return self.finger(points)

    def do_swipe(self, x, y, to_x, to_y, *_, stdin=None):
        x, y, to_x, to_y = map(int, (x, y, to_x, to_y))
        self.flings += 1
        if self.over:
            self.drawer_up = True
        elif self.top:
            self.read += 1                      # of a licence
        elif self.page == "Terminal":
            self.swiped(to_x - x, 250, y)
        elif not (self.bad("the grid does not scroll") if self.as_grid else self.bad("the list does not scroll")):
            self.slide_by((y - to_y) * 3)
            if self.flings == 30 and self.bad("the app dies while scrolling"):
                self.pid += 1

    def do_scroll(self, way, amount="0.5", *_, stdin=None):
        step = 1 if way == "down" else -1
        if self.old and (self.top or self.page == "View"):
            self.lower = max(0, self.lower + step)
        elif self.top or self.page != "Explore" or self.job_that_asks():
            self.slide = max(0, self.slide + step)
        elif not self.as_grid:                  # as on a phone: only a swipe moves a grid
            self.places[self.place] = 0 if way == "top" else self.places.get(self.place, 0)
            self.slide_by(0 if way == "top" else round(step * float(amount) * (self.bottom - TOP)))

    # Copy, Cut and Paste

    def waiting_line(self):
        names = self.noted["names"]
        what = self.visible(names[0]) if len(names) == 1 else f"{len(names)} items"
        return f"{'Cut' if self.noted['cut'] else 'Copied'} {what} from {self.noted['source'].removesuffix('!/').rpartition('/')[2]}"

    def grey(self):
        """Why the noted items cannot be pasted in the folder on the screen, or None."""
        if "!/" in self.here:
            return "The inside of an archive can't be changed."
        return "The cut items are already in this folder." if self.noted["cut"] and self.noted["source"] == self.here else None

    def look_of(self, name, cut):
        """How Paste knows an item again. A copied folder may get other contents, a cut one may not."""
        path = self.real(self.under(name))
        if not path.exists():
            return None
        if not path.is_dir():
            return self.identity(path)[:2 if self.bad("Paste takes another file of the same size and time") else 3]
        return [(str(each), each.stat().st_mtime_ns) for each in sorted(path.rglob("*")) if each.is_file()] if cut else "folder"

    def note(self, verb):
        cut, self.kept_options = verb == "Cut", self.noted["options"] if self.noted else self.kept_options
        self.noted = {"cut": cut, "names": list(self.selected), "source": self.here, "pastes": 0, "looks": {name: self.look_of(name, cut) for name in self.selected},
                      "options": self.kept_options if self.kept_options and self.bad("an option for one paste stays") else {},
                      "passwords": {container for tab, container in self.passwords if tab == self.active}}
        self.selected = []
        self.request()

    def forget_noted(self):
        self.noted = None
        self.show()

    def paste(self):
        if self.clock() < self.busy:
            return
        self.busy, target, noted = self.clock() + 0.5, self.here, self.noted
        if self.server_of(target) == "rclone" and not self.bad("rclone writes"):
            self.show("message", "Nothing was pasted", "This server cannot take files safely.")
            return
        self.source = noted["source"]
        looks = {name: self.look_of(name, noted["cut"]) for name in noted["names"]}
        self.source = None
        gone = [name for name, look in looks.items() if look is None]
        changed = [name for name, look in looks.items() if look and look != noted["looks"][name]]
        if len(gone) == len(looks) and self.bad("Paste says nothing when no file is left"):
            self.noted = None
            return
        if changed and (self.bad("Paste is silent about changed files") or noted["cut"] and self.bad("Paste is silent about changed files after Cut")):
            changed = []
        if gone and self.bad("Paste is silent about a deleted file"):
            noted["names"], gone = [name for name in noted["names"] if name not in gone], []
        if gone or changed:
            self.show("pasting", target, gone, changed)
        else:
            self.paste_now(target, noted["names"])

    def paste_now(self, target, names):
        noted = self.noted
        self.source = noted["source"]
        try:
            self.start_job("Move" if noted["cut"] else "Copy", names, target)
        finally:
            self.source = None
        noted["pastes"] += 1
        self.show()
        if noted["cut"]:
            self.noted = None

    def draw_message(self, title, text):
        self.ask(title, text, {"OK": self.show})

    def draw_pasting(self, target, gone, changed):
        word, left = "Cut" if self.noted["cut"] else "Copy", [name for name in self.noted["names"] if name not in gone]

        def not_now():
            if self.bad("Cancel at the question pastes"):
                return self.paste_now(target, left)
            return self.forget_noted() if self.bad("Cancel at the question forgets the files") else self.show()
        if not left:
            return self.ask("The items no longer exist", "Nothing was pasted, and nothing is waiting any more.", {"Close": self.forget_noted})
        self.ask(f"Some items are different since {word}", f"Paste into {target}")
        for name in self.noted["names"]:
            self.node(self.visible(name))
            if name in gone or name in changed:
                self.node("No longer exists. It is left out." if name in gone else f"Changed since {word}. The present version is pasted.")
        return self.ask({"Cancel": not_now, f"Paste {len(left)} item{'s' * (len(left) != 1)}": lambda: self.paste_now(target, left)})

    def draw_waiting(self):
        cut, number, options = self.noted["cut"], len(self.noted["names"]), self.noted["options"]
        self.ask(f"{'Cut' if cut else 'Copied'}: {number} item{'s' * (number != 1)} waiting", "Nothing has moved yet. " * cut + "Open the folder where these should go and tap Paste.")
        if reason := self.grey():
            self.node(f"In the folder on screen: {reason}")
        for label in (KEEP_TIMES, "Keep permissions where possible", "Verify by SHA-256: a move always verifies what it copies" if cut else "Verify copies by SHA-256 read-back"):
            self.choice(label, options.get(label, True), lambda label=label: options.update({label: not options.get(label, True)}), "checkbox")
        self.ask("For these items only. Settings has the defaults.", *map(self.visible, self.noted["names"]),
                 {"Cancel cut" if cut else "Cancel copy": self.forget_noted, "Close": self.show})

    def draw_chosen(self):
        self.ask(f"Selection {len(self.selected)}", *map(self.visible, self.selected), {"Deselect all": lambda: (self.selected.clear(), self.show()), "Close": self.show})

    # The menus and the questions about files

    def draw_menu(self):
        self.ask({"Go to local path…": lambda: self.show("goto"), "Select all": self.select_everything})

    def select_everything(self):
        self.selected = [path.name for path in self.real(self.here).iterdir()]
        self.show()

    def draw_goto(self):
        self.field("Absolute path")
        self.node("Go", lambda: (self.move_to(self.text["Absolute path"]), self.show()))

    def draw_bookmark(self):
        self.node("Bookmark")
        self.field("Name")
        self.node("Save", lambda: (self.bookmarks.update({self.here: self.text["Name"]}), self.show()))

    def draw_selection(self):
        self.ask({"Select all": self.select_everything, "Rename…": lambda: (self.text.update({"New name": self.selected[0]}), self.show("rename")), "Permissions (chmod)…": lambda: self.show("chmod")})
        if "!/" not in self.here:
            self.node("Create archive…", self.ask_create)

    def draw_details(self, name):
        address = self.under(name)
        self.ask(self.visible(address), self.visible(name), {"Rename…": None})
        if re.search(r"\.(zip|tar|tar\.gz|7z)$", name):
            self.node("Extract…", lambda: self.ask_extract(name))
        self.ask({"SHA-256 checksum": lambda: self.checksum(name), "Close": self.show, "Open with…": lambda: self.other_apps("Open {} with", name), "Share…": lambda: self.other_apps("Share {}", name)})

    def open_new(self):
        self.show("new")

    def draw_new(self, said=None):
        self.choice("Folder", True, lambda: None)
        self.choice("Empty file", False, lambda: None)
        self.field("Name")
        self.ask({"Create": self.create_folder, "Cancel": self.show}, *([said] if said else []))

    def create_folder(self):
        made = self.real(self.under(self.text["Name"]))
        dark = made.name == "idle-dark"
        if dark and self.bad("Create fails after the dark") or not dark and self.broken("folder"):
            return self.show("new", SAID)
        if made.exists():
            return self.show("new", f'"{made.name}" already exists.')
        if dark and self.bad("a new folder is only in the app"):
            self.only_shown = made
        else:
            made.mkdir()
        if self.idles(self.here) and self.bad("a folder is made twice"):
            made.with_name(f"{made.name} (1)").mkdir()
        return self.show()

    def draw_rename(self, said=None):
        self.node("Rename")
        self.field("New name")
        if said:
            self.node(said)
            self.keyboard()
        self.ask({"Cancel": self.show, "Rename": self.rename})

    def rename(self):
        if self.broken("rename"):
            return self.show("rename", SAID)
        old, new = (self.real(self.under(name)) for name in (self.selected[0], self.text["New name"]))
        if (new.exists() or self.server_of(self.here) == "rclone") and not self.bad("a rename replaces a file"):
            return self.show("rename", f'"{new.name}" already exists or the server cannot say so. Nothing was renamed.')
        old.rename(new)
        self.selected = []
        return self.show()

    def draw_chmod(self, said=None):
        self.node('Permissions: "x"')
        self.field("Octal")
        if said:
            self.node(said)
            self.keyboard()
        self.ask({"Cancel": self.show, "Apply": self.chmod}, "Owner read", "Group write", "Others execute")

    def chmod(self):
        if self.bad("chmod follows a link"):
            self.real(self.under(self.selected[0])).chmod(int(self.text["Octal"], 8))
            return self.show()
        return self.show("chmod", f'"{self.selected[0]}" is a link. The change would go to the file it points to, so nothing was changed.')

    def draw_delete(self):
        what = f'"{self.visible(self.selected[0])}"' if len(self.selected) == 1 else f"{len(self.selected)} items"
        self.ask(f"Permanently delete {what}?", "Checked 3 item(s)", {"Cancel": self.show, "Delete permanently": lambda: (self.show(), self.start_job("Delete", list(self.selected)))},
                 "This cannot be undone: there is no trash.", f"• {self.visible(self.under(self.selected[0]))}")

    # The tabs

    def draw_drawer(self):
        """Every tab is listed once: below the place or bookmark with exactly its address, or under Tabs."""
        if self.old:
            return self.draw_old_drawer()
        left = dict(enumerate(self.tabs))
        for heading, folders in (("Places", PLACES), ("Bookmarks", {name: address for address, name in self.bookmarks.items()})):
            self.node(heading)
            for name, address in folders.items():
                inside = [number for number, at in left.items() if at == address]
                self.node(f"{name}, {address}" + (f", {len(inside)} tab{'s' * (len(inside) != 1)}" if inside else ""), lambda address=address: self.go_place(address))
                self.node(f"New tab in {name}", lambda address=address: self.new_tab(address), x=1250, y=self.y, width=100)
                for number in inside:
                    left.pop(number)
                    self.draw_tab(number)
        self.node("Tabs")
        for number in left:
            self.draw_tab(number)
        self.node("+ New tab", lambda: self.new_tab(self.here))
        return None

    def draw_tab(self, number):
        address = self.tabs[number]
        name = address.removesuffix("!/").rpartition("/")[2]
        self.node(f"{number + 1}. {name}, {address}", lambda: self.switch(number))
        self.node(f"Close tab {number + 1}, {name}", lambda: self.ask_close(number), x=1250, y=self.y, width=100)

    def go_place(self, address):
        there = [number for number, at in enumerate(self.tabs) if at == address]
        if len(there) < 2:
            self.switch(there[0]) if there else self.new_tab(address)

    def new_tab(self, address):
        name = self.came.get(self.active) if address == self.here else None
        self.tabs.append(address)
        self.came |= {len(self.tabs) - 1: name} if name else {}
        self.switch(len(self.tabs) - 1)

    def switch(self, number):
        self.active, self.page, self.selected = number, "Explore", []
        self.request()
        self.show()

    def ask_close(self, number):
        if number == self.sleeping and not self.bad("a tab closes without a question") or number in self.exited:
            return self.show("closing", number)
        return self.close_tab(number)

    def draw_closing(self, number):
        def answer(close):
            if close or self.bad("Cancel ends the shell"):
                self.sleeping = None
            self.show("drawer")
            if close:
                self.close_tab(number)
        self.ask("Close tab and end its shell?", {"Cancel": lambda: answer(False), "Close tab": lambda: answer(True)})

    def close_tab(self, number):
        for job in self.jobs:
            if job["status"] == "Running" and self.bad("closing the tab stops its job"):
                job.update(status="Failed", plan=[])
        self.tabs.pop(number)
        moved = lambda tab: tab - (tab > number)
        self.came, self.kinds = ({moved(tab): each for tab, each in by_tab.items() if tab != number} for by_tab in (self.came, self.kinds))
        self.shells = {(moved(tab), kind): shell for (tab, kind), shell in self.shells.items() if tab != number}
        self.grids = {moved(tab) for tab in self.grids if tab != number}
        self.active = min(self.active, len(self.tabs) - 1)

    # Thumbnails. They come from a cache, which has a folder for each connection

    @property
    def cache(self):
        return self.home.parents[1] / "cache/thumbs"

    def scope(self, name):
        return hashlib.sha256(f"{name}{self.users.get(name)}".encode()).hexdigest()

    def thumbnail_of(self, path):
        """Where the thumbnail of this file is kept. None if it has none."""
        if path.suffix not in PICTURES or path.name.startswith("broken") or not self.usable():
            return None
        name = hashlib.sha256(f"{path}{path.stat().st_size}".encode()).hexdigest() + ".webp"
        return self.cache / self.scope(self.tab_name_of_connection()) / (path.name if self.bad("a thumbnail is kept under its name") else name)

    def loading(self, spots):
        return sum((kept := self.thumbnail_of(path)) is not None and kept not in self.made for path, *_ in spots)

    def think(self):
        """Every look brings the visible thumbnails nearer. A copy from the same server goes first."""
        name = self.tab_name_of_connection()
        if name and not self.usable():
            self.ask_for_thumbnails(name)
        elif not (name and any(job["status"] == "Running" and job["remote"] for job in self.jobs) and not self.bad("thumbnails do not wait for a copy")):
            missing = [path for path, *_ in self.spots() if (kept := self.thumbnail_of(path)) and kept not in self.made]
            self.waiting = self.waiting + 1 if missing else 0
            if self.waiting >= ASKED and not self.bad("a tile loads for ever"):
                for kept in map(self.thumbnail_of, missing):
                    kept.parent.mkdir(parents=True, exist_ok=True)
                    kept.write_bytes(b"thumbnail")
                    self.made[kept] = True

    # The search

    def open_search(self):
        """The form has what was searched last in this tab. What was only typed is gone."""
        for name in ("Min size", *(("search name", "mode", "Containing text (optional)") if self.search.get("tab") != self.active else ())):
            self.text.pop(name, None)
        self.show("search")

    def draw_search(self):
        state, size = self.search if self.search.get("tab") == self.active else {}, self.text.get("Min size", "")
        if self.show_problems:
            return self.ask(f"{self.here}/locked", "Permission denied", {"Close": lambda: setattr(self, "show_problems", False)})
        wrong = bool(size) and not re.fullmatch(r"\d+( ?[kMG]?i?B)?", size)
        self.node("Search", x=0, y=100, width=300)
        self.node("Close", self.show, x=400, y=100, width=100)
        self.node("Search", self.look_up, x=1000, y=101, width=300, enabled=not wrong or self.bad("a wrong size is taken"))
        if state:
            self.node(state["status"], lambda: setattr(self, "show_problems", "place" in state["status"]))
        self.node(f"In {self.here} (recursive; links and archives are not followed)")
        self.field("search name", "Name")
        for mode in ("Contains", "Glob (*, ?)", "Regex"):
            self.choice(mode, self.text.get("mode", "Contains") == mode, lambda mode=mode: self.text.update(mode=mode))
        self.field("Min size")
        if wrong:
            self.node("Use a size such as 500 kB, 10 MB or 4 GiB")
        self.field("Containing text (optional)")
        for path in state.get("results", ()):
            row = self.node("", lambda path=path: self.go_to(path))
            self.node(Path(path).name, y=self.y, parent=row)
            self.node(path)
        return None

    def go_to(self, path):
        """Show a result in its folder."""
        folder, _, name = path.rpartition("/")
        before = self.here
        self.move_to(folder)
        self.back = before
        self.show()
        if self.as_grid and not self.bad("the search shows another part of the grid"):
            self.places[self.place] = 0
            self.slide_by([each.name for each in self.items()].index(name) // 4 * (self.tile[1] + self.tile[2]))
        if self.as_grid and not self.bad("the search does not select the file"):
            self.selected = [name]
        if self.bad("the results are gone after one was opened"):
            self.search = {}

    def look_up(self):
        name, mode, inside = self.text.get("search name", ""), self.text.get("mode", "Contains"), self.text.get("Containing text (optional)", "")
        base, found, large, locked = self.real(self.here), [], 0, 0
        for path in sorted(base.rglob("*")):
            relative = path.relative_to(base)
            if relative.parts[0] == "locked":
                locked = 1
                if self.bad("the search stops at a locked folder"):
                    break
                if len(relative.parts) > 1:
                    continue
            if mode == "Regex":
                right = re.search(name, path.name, re.I)
            elif mode.startswith("Glob") and not self.bad("glob finds too little"):
                right = fnmatch.fnmatch(path.name.lower(), name.lower())
            else:
                right = (name.strip("*") if mode != "Contains" else name).lower() in path.name.lower()
            if right and inside:
                data = path.read_bytes() if path.is_file() else b""
                large += len(data) > LARGE
                right = inside.encode() in data[:LARGE]
            if right:
                found.append(f"{self.here}/{relative}")
        status = f"Finished: 9 checked, {len(found)} found" + ", 1 large file searched only in its first 8 MiB" * bool(large) + " · 1 place could not be searched" * locked
        self.search = {"tab": self.active, "status": status, "results": found}
