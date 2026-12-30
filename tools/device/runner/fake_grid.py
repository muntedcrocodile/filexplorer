# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in app with a grid that has real measures, scrolls, and is touched by gestures; and the memory of thumbnails."""
import hashlib
import json
import re

from fake_terminal import TerminalApp

WIDTH, TOP = 1440, 440
SCOPE = "/test-work/auto/grid"
PICTURES = (".png", ".jpg", ".webp", ".gif", ".pdf", ".mp4", ".apk")
ASKED = 5                # ticks until a visible thumbnail is made


REFUSED = ("/", "/storage/emulated/0/Android/data")


class GridApp(TerminalApp):
    def __init__(self, *args):
        super().__init__(*args)
        self.grids, self.places, self.made, self.waiting = set(), {}, {}, 0
        self.density = None

    # Where, and how large

    @property
    def tiled(self):
        """Whether this file draws the active tab's folder."""
        return SCOPE in self.here and "!/" not in self.here or self.here in ("/", "/storage/emulated/0/Android/data")

    @property
    def as_grid(self):
        return self.active in self.grids

    def dp(self, value):
        return round(value * (self.density or 560) / 160)

    @property
    def tile(self):
        gap = self.dp(3 if self.bad("the gaps are too wide") else 2)
        return (WIDTH - 5 * gap) // 4, (WIDTH - 5 * gap) // 4 + self.dp(42), gap

    def items(self):
        if self.here in ("/", "/storage/emulated/0/Android/data"):
            return []
        folder = self.real(self.here)
        return self.order(folder.iterdir()) if folder.is_dir() else []       # the clean-up may have deleted it

    @property
    def place(self):
        """How far the folder is scrolled, for the grid and the list on their own."""
        return (self.here, self.as_grid and not self.bad("the grid and the list share their place"))

    def far(self):
        rows = -(-len(self.items()) // 4) * (self.tile[1] + self.tile[2]) if self.as_grid else len(self.items()) * 130
        return max(0, rows + 110 - (self.bottom - TOP))

    @property
    def bottom(self):
        return 2530 if self.noted and not self.noted["pastes"] else 2640

    def slide_by(self, pixels):
        self.places[self.place] = min(max(self.places.get(self.place, 0) + pixels, 0), self.far())

    def spots(self):
        """(path, left, top, width, height) of everything on the screen."""
        base = TOP + 110 - self.places.get(self.place, 0)
        width, height, gap = self.tile
        for number, path in enumerate(self.items()):
            row, column = divmod(number, 4)
            spot = (gap + column * (width + gap), base + row * (height + gap), width, height) if self.as_grid else (0, base + number * 130, WIDTH, 126)
            if spot[1] + spot[3] > TOP and spot[1] < self.bottom:
                yield path, *spot

    # Drawing

    def draw_explore(self):
        if not self.tiled:
            return super().draw_explore()
        here, grid = self.here, self.as_grid
        above = here.rpartition("/")[0]
        self.node("Refresh", self.look_again, x=700, y=100, width=90)
        self.node("Back", self.go_back, x=0, y=100, width=90)
        self.node("Search here", lambda: self.show("search"), x=550, y=100, width=90)
        self.node("Switch to list view" if grid else "Switch to grid view", self.turn, x=400, y=100, width=90)
        self.node("More", lambda: self.show("menu"), x=1200, y=100, width=90)
        self.node(f"Location {here}", x=0, y=200, width=1400)
        self.think()
        spots = list(self.spots())
        loading = sum(1 for path, *_ in spots if self.has_picture(path) and self.key(path) not in self.made)
        broken = sum(1 for path in self.items() if path.name.startswith("broken") and b"PNG" not in path.read_bytes()[:9])
        if broken and self.bad("a broken picture stays broken"):
            broken = 2
        if here in REFUSED:
            self.not_listed()
        else:
            self.status(len(self.items()), (f" · {loading} thumbnails loading" if loading else "")
                        + (f" · {broken} thumbnail{'s' * (broken != 1)} failed" if broken else ""))
        first = TOP - self.places.get(self.place, 0)
        if first >= TOP and here != "/":
            narrow = 351 if self.bad("the parent row is as narrow as a tile") else 1430
            self.node(f"Parent folder {above}", lambda: self.move_to(above), x=5, y=first, width=narrow)
        for text in {"/": ("/ is the top of the filesystem", "Android does not allow this app to list /"),
                     "/storage/emulated/0/Android/data": ("Android does not allow this app to list /storage/emulated/0/Android/data",)}.get(here, ()) \
                or (("Empty folder",) if not self.items() else ()):
            squeezed = self.bad("a message is as narrow as a tile")
            self.node(text, x=40, width=300 if squeezed else 1200)
            self.nodes[-1]["rect"]["height"] = 400 if squeezed else 60
        jump = 84 if not grid and loading and self.bad("the rows move while thumbnails load") else 0
        for path, x, y, width, height in spots:
            self.draw_tile(path, x, y, width, height) if grid else self.draw_row(path, y + jump)
        self.nodes = [node for node in self.nodes if not node.get("inside") or node["rect"]["y"] < self.bottom]
        self.draw_selected()
        return None

    def draw_tile(self, path, x, y, width, height):
        chosen, folder = path.name in self.selected, path.is_dir()
        marks = (", folder" if folder else "") + (", selected" if chosen else "")
        for label, act, left, size, tall in ((path.name + marks, lambda: self.touch(path), x, width, height),
                                             *([(f"{'Deselect' if chosen else 'Select'} {path.name}", lambda: self.toggle(path.name), x + 14, 63, 63)]
                                               if self.selected and not self.bad("no check boxes while selecting") else []),
                                             (f"Details and actions for {path.name}", lambda: self.show("details", self.shown(path)), x + width - 112, 112, 112)):
            top = max(y, TOP)
            self.node(label, act, x=left, y=top, width=size, inside=True)
            self.nodes[-1]["rect"]["height"] = min(y + tall, self.bottom) - top

    def draw_row(self, path, y):
        folder = path.is_dir()
        row = self.node("", lambda: self.touch(path), kind="group", x=0, y=y, width=1400, inside=True)
        self.node(path.name + ("/" if folder else ""), None, y=y, parent=row, inside=True)
        self.node("", lambda: self.toggle(path.name), x=0, y=y, width=112, hidden=True, inside=True)
        self.node(f"Details and actions for {path.name}", lambda: self.show("details", path.name), x=1300, y=y, width=90, inside=True)

    def shown(self, path):
        return self.items()[0].name if self.bad("Details of another file") else path.name

    def touch(self, path):
        if self.selected:
            return None if path.name in self.selected and self.bad("a tap does not take a tile out") else self.toggle(path.name)
        if path.is_dir():
            self.back = self.here
        return self.open(path, path.is_dir())

    def go_back(self):
        if self.back:
            place = self.back
            if self.bad("the place is forgotten"):
                self.places.clear()
            self.move_to(place)
            self.back = None

    def turn(self):
        if not self.tiled:
            return super().turn()
        self.grids ^= {self.active, 0, 1} if self.bad("the grid is for every tab") else {self.active}
        return None

    # Presets and Reset

    def draw_group(self, group):
        super().draw_group(group)
        if group != "View":
            return
        here = [node for node in self.nodes if node["label"] == "auto-grid"]
        if here:
            self.node("Apply", lambda: self.grids.symmetric_difference_update({self.active}) if self.bad("a preset changes grid and list") else None,
                      x=900, y=here[-1]["rect"]["y"], width=200)
            if not any(node["label"] == "Delete" for node in self.nodes):
                self.node("Delete", lambda: self.show("unview", "auto-grid"), x=1200, y=here[-1]["rect"]["y"], width=200)
        if self.as_grid and not self.bad("no Reset when only the grid was chosen"):
            self.node("Reset tab to defaults", lambda: self.grids.discard(self.active))

    def draw_unview(self, name):
        super().draw_unview(name)
        if name == "auto-grid":
            self.nodes[-1]["act"] = lambda: (self.presets.remove(name), self.show())

    # Search

    def go_to(self, path):
        super().go_to(path)
        if self.tiled:
            names = [each.name for each in self.items()]
            row = names.index(path.rpartition("/")[2]) // 4
            if not self.bad("the search shows another part of the grid"):
                self.places[self.place] = min(row * (self.tile[1] + self.tile[2]), self.far())
            if not self.bad("the search does not select the file"):
                self.selected = [path.rpartition("/")[2]]

    # Thumbnails

    @staticmethod
    def pictured(path):
        return path.suffix in PICTURES and not path.name.startswith("broken")

    def has_picture(self, path):
        return self.pictured(path)

    def key(self, path):
        return f"{path}{path.stat().st_size}"

    @property
    def cache(self):
        return self.home.parents[1] / "cache/thumbs"

    def scope(self):
        return hashlib.sha256((self.server_of(self.here) or "phone").encode()).hexdigest()

    def think(self):
        """Every look brings the visible thumbnails nearer."""
        missing = [path for path, *_ in self.spots() if self.has_picture(path) and self.key(path) not in self.made]
        self.waiting = self.waiting + 1 if missing else 0
        if self.waiting < ASKED or self.bad("a tile loads for ever"):
            return
        self.waiting = 0
        for path in missing:
            key = self.key(path)
            name = f"{hashlib.sha256(key.encode()).hexdigest()}.webp" if not self.bad("a thumbnail is kept under its name") else path.name
            self.made[key] = self.cache / self.scope() / name
            self.made[key].parent.mkdir(parents=True, exist_ok=True)
            self.made[key].write_bytes(b"thumbnail")

    def clear_cache(self):
        super().clear_cache()
        if not self.bad("Clear cache leaves thumbnails"):
            for file in self.made.values():
                file.unlink(missing_ok=True)
        self.made = {}

    def advance(self, job):
        """A large file from a server into the folder of the grid takes 25 s."""
        if job["plan"] and job["plan"][0] and job["remote"] and str(job["plan"][0][1]).endswith(f"{SCOPE}/pics/big.bin") \
                and self.clock() < job.setdefault("begun", self.clock()) + 25:
            return None
        return super().advance(job)

    # Fingers

    def at(self, x, y):
        return next((path for path, left, top, width, height in self.spots() if left <= x < left + width and top <= y < top + height), None)

    def finger(self, points):
        """[points] are (milliseconds, x, y). The first one is held."""
        names = lambda: [path.name for path in self.items()]
        held = self.at(*points[0][1:])
        if held is None or self.page != "Explore" or self.top:
            return
        base, last = set(self.selected), 0
        anchor = held.name
        self.selected = [*self.selected, *([] if held.name in base else [held.name])]
        for (before, *_), (now, x, y) in zip(points, points[1:]):
            for _ in range((now - before) // 1000 + (now // 1000 > last // 1000)):
                self.tick()
            last = now
            self.clock.now += (now - before) / 1000
            if y >= self.bottom - 168 or y <= TOP + 168:
                if y >= self.bottom or y <= TOP:
                    if not self.bad("the edges do not scroll"):
                        self.slide_by((1 if y > TOP + 168 else -1) * (now - before) * 2)
                y = min(max(y, TOP + 5), self.bottom - 5)
            under = self.at(x, y) or self.at(x - 10, y - 10)
            if under is None:
                continue
            order = names()
            first, other = sorted((order.index(anchor), order.index(under.name)))
            if self.bad("a drag forgets the first tile") and other - first > 3:
                first += 1
            chosen = order[first:other + 1]
            if self.bad("a drag never gets smaller"):
                chosen = [*self.selected, *chosen]
            kept = [] if self.bad("a drag drops the earlier selection") else base
            self.selected = [name for name in order if name in kept or name in chosen]
        if (order := names())[0] == "big.bin" and self.bad("the copy ends and the selection moves"):
            self.selected = [order[order.index(each) - 1] for each in self.selected]

    # agent-device and adb

    def command(self, *args, stdin=None):
        moving = self.tiled and self.page == "Explore" and not self.top
        if moving and args[0] == "scroll" and self.as_grid:
            return ""                   # as on a phone: only a swipe moves a grid
        if moving and args[0] == "scroll":
            self.places[self.place] = 0 if args[1] == "top" else self.places.get(self.place, 0)
            if args[1] in ("down", "up"):
                self.slide_by(round((1 if args[1] == "down" else -1) * float(args[2]) * (self.bottom - TOP)))
            return ""
        if moving and args[0] == "swipe":
            self.slide_by((int(args[2]) - int(args[4])) * 3)
            return ""
        if moving and args[0] == "longpress" and self.as_grid:
            self.finger([(0, int(args[1]), int(args[2]))])
            return ""
        if args[:2] == ("gesture", "path"):
            self.finger([(each["offsetMs"], each["point"]["x"], each["point"]["y"]) for each in json.loads(args[2])["samples"]])
            return ""
        return super().command(*args, stdin=stdin)

    def stop(self):
        super().stop()
        self.back = None
        if self.bad("the grid is lost after a force-stop"):
            self.grids = set()
        if self.bad("thumbnails are made again after a start"):
            self.made = {}
            for file in self.cache.rglob("*.webp"):
                file.unlink()

    def shell(self, command, stdin=None):
        if found := re.match(r"wm density( \w+)?$", command):
            if found[1]:
                self.density = None if found[1] == " reset" and not self.bad("the screen density is not put back") else int(found[1]) if found[1] != " reset" else self.density
                return 0, ""
            return 0, "Physical density: 560\n" + (f"Override density: {self.density}\n" if self.density else "")
        if command.startswith("cp \"$(pm path"):
            (self.root / "sdcard/FileXplorerFixtures/test-work/auto/grid/types/app.apk").write_bytes(b"apk")
            return 0, ""
        return super().shell(command, stdin)
