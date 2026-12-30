# SPDX-License-Identifier: AGPL-3.0-or-later
"""Everything that depends on how fingers move: double taps, holds, drags, flings. And the grid, where they are used.

All sections use these functions, so what a real phone teaches about gestures needs changing only here.
"""
import json
import re

from screen import ScreenError
from settings import screen_size

HOLD = 800                 # ms until the app takes a press as a hold
TILE = re.compile(r"(?P<name>.+?)(?P<kind>, folder|, link)?(?P<selected>, selected)?")
DETAILS = "Details and actions for "
TO_GRID, TO_LIST = "Switch to grid view", "Switch to list view"


class Hand:
    def __init__(self, run):
        self.run, self.d, self.phone, self.height = run, run.device, run.phone, None

    # Taps

    def twice(self, label, gap=100, which=None, below=0):
        """Two taps at the place of [label], about [gap] ms apart. Gives what the phone says about the time between them."""
        d = self.d
        node = d.steady(lambda screen: screen.find(label, which, below), f"{label!r} to tap twice")
        d.last = None
        x, y = map(str, node.middle)
        # One gesture on the phone is quick and even. Two commands need some time of their own between the taps.
        d.run("press", x, y, *(("--double-tap",) if gap <= 100 else ("--count", "2", "--interval-ms", str(gap - 100))))
        return self.gap()

    def gap(self):
        """The time between the last two touches, from the phone's own list of the latest input."""
        text = self.phone.shell("dumpsys input", check=False)
        ages = [int(age) for age in re.findall(r"MotionEvent\(.*?action=DOWN.*?age=(\d+)ms", text)]
        return f"{abs(ages[-2] - ages[-1])} ms apart" if len(ages) > 1 else "time between the taps not told by the phone"

    def hold(self, x, y):
        self.d.last = None
        self.d.run("longpress", str(x), str(y), str(HOLD))

    # Moves

    def drag(self, *points, stay=0, step=500):
        """Hold the first point, then move to the others, [step] ms each, and stay at the last one for [stay] ms."""
        samples, at = [(0, points[0]), (HOLD, points[0])], HOLD
        for before, after in zip(points, points[1:]):
            for part in range(1, 11):           # small steps, as a finger makes
                at += step // 10
                samples.append((at, tuple(round(a + (b - a) * part / 10) for a, b in zip(before, after))))
        if stay:
            at += stay
            samples.append((at, points[-1]))
        path = {"durationMs": at, "samples": [{"offsetMs": when, "point": {"x": x, "y": y}} for when, (x, y) in samples]}
        self.d.last = None
        self.d.run("gesture", "path", json.dumps(path, separators=(",", ":")))

    def fling(self, down=True, times=1):
        """Fast scrolling, in the middle of the left half, where no button is."""
        d = self.d
        x, low, high = d.pixels(180), d.pixels(560), d.pixels(200)
        for _ in range(times):
            d.last = None
            d.run("swipe", str(x), str(low if down else high), str(x), str(high if down else low), "--no-post-gesture-stabilization", check=False)
            d.pause(0.5)

    def scroll(self, down=True, part=0.5):
        """Move by about [part] of the screen. agent-device's own "scroll" does not move a grid. A swipe coasts, so the finger goes half the way."""
        d = self.d
        self.height = self.height or screen_size(self.phone)[1]
        x, middle, half = d.pixels(180), self.height // 2, round(self.height * part / 4)
        d.last = None
        d.run("swipe", str(x), str(middle + half if down else middle - half), str(x), str(middle - half if down else middle + half))
        d.pause(0.5)

    def top(self, tries=60):
        """Fling up until nothing changes any more."""
        shown = lambda: [(node.label, node.box) for node in self.d.look().nodes]
        before = shown()
        for _ in range(tries):
            self.fling(False, 2)
            self.d.pause(0.5)
            if (now := shown()) == before:
                return
            before = now
        raise ScreenError("the list does not come to its top")

    def all_apps(self):
        """From the home screen, open the list of all apps."""
        d = self.d
        d.last = None
        x, low, high = d.pixels(180), d.pixels(600), d.pixels(150)
        d.run("swipe", str(x), str(low), str(x), str(high))
        d.pause(2)

    # Keys

    def keys(self, *codes):
        """Keys pressed together, as on a keyboard."""
        self.d.last = None
        self.phone.shell("input keycombination " + " ".join(str(int(code)) for code in codes))


class Tile:
    def __init__(self, name, node, selected, details):
        self.name, self.box, self.middle, self.selected, self.details = name, node.box, node.middle, selected, details


class Grid:
    """The tiles on the screen. A tile's label is "<name>[, folder|, link][, selected]"."""

    def __init__(self, run):
        self.run, self.d, self.hand = run, run.device, Hand(run)

    def show(self):
        """Turn the active tab to the grid."""
        self.turn(TO_LIST)

    def show_list(self):
        self.turn(TO_GRID)

    def turn(self, wanted):
        d = self.d
        other = TO_GRID if wanted == TO_LIST else TO_LIST
        d.until(lambda screen: screen.has(TO_GRID) or screen.has(TO_LIST), "the button for grid and list")
        if d.last.has(other):
            d.tap(other)
            d.wait(wanted)

    @staticmethod
    def read(screen):
        """Name: tile, in the order of the screen."""
        found = {}
        for details in screen.nodes:
            if not details.label.startswith(DETAILS):
                continue
            name = details.label[len(DETAILS):]
            for node in screen.nodes:
                if node.label.startswith(name) and (match := TILE.fullmatch(node.label)) and match["name"] == name and node.box[2] > details.box[2]:
                    if name not in found or node.box[2] * node.box[3] > found[name].box[2] * found[name].box[3]:
                        found[name] = Tile(name, node, bool(match["selected"]), details)
        return dict(sorted(found.items(), key=lambda pair: (pair[1].box[1], pair[1].box[0])))

    def tiles(self):
        return self.d.until(self.read, "tiles")

    def tile(self, name):
        return self.d.until(lambda screen: self.read(screen).get(name), f"the tile {name}")

    def move(self, down, part):
        """Scroll, but so that a tile of before is still there. A swipe can go further than it should, and tiles would never be seen."""
        before = set(self.tiles())
        self.hand.scroll(down, part)
        for _ in range(4):
            if before & set(self.tiles()):
                return
            self.hand.scroll(not down, 0.15)
        raise ScreenError("the grid moves too far with each swipe")

    def find(self, name, tries=40):
        """Bring the tile [name] onto the screen, away from the edges."""
        low, high = self.d.pixels(150), self.d.pixels(620)
        for down in (True, False):
            before = None
            for _ in range(tries):
                tiles = self.tiles()
                if name in tiles and low < tiles[name].middle[1] < high:
                    return tiles[name]
                if (now := [(tile.name, tile.box) for tile in tiles.values()]) == before:
                    if name in tiles:
                        return tiles[name]
                    break
                before = now
                self.move(down, 0.4)
        raise ScreenError(f"the tile {name} is not in this folder's grid")

    def chosen(self):
        """The names of all selected tiles, from the top of the folder to its end."""
        self.hand.top()
        found, before = set(), None
        for _ in range(60):
            tiles = self.tiles()
            found |= {tile.name for tile in tiles.values() if tile.selected}
            if (now := list(tiles)) == before:
                return found
            before = now
            self.move(True, 0.5)
        return found

    def count(self):
        """The number in the bar below the files."""
        return self.run.app.chosen(self.d.look())

    # Selecting

    def hold(self, name):
        self.hand.hold(*self.find(name).middle)

    def tap(self, name):
        self.d.press_at(*self.find(name).middle)

    def drag(self, *names, edge=None, stay=0):
        """Hold the first tile and draw over the others, all on the screen now. Then go to the [edge], "top" or "bottom", and [stay] there."""
        tiles = self.tiles()
        if missing := [name for name in names if name not in tiles]:
            raise ScreenError(f"not on the screen: {', '.join(missing)}")
        points = [tiles[name].middle for name in names]
        if edge:
            bar = self.d.last.find("Explore", which=-1) if edge == "bottom" else self.d.last.find("Refresh")
            points.append((points[-1][0], bar.middle[1]))
        self.hand.drag(*points, stay=stay)

    def boxes(self):
        """How many check boxes the tiles show."""
        return len(self.d.look().matching(r"(Select|Deselect) \S.*"))

    def expect(self, names, what):
        """Exactly [names] are selected, and the bar has the same number."""
        number, found = self.count(), self.chosen()
        if found != set(names) or number != len(names):
            raise ScreenError(f"{what}: {number} selected: {', '.join(sorted(found))}; wanted {len(names)}: {', '.join(sorted(names))}")

    def clear(self):
        self.run.app.clear_selection()
