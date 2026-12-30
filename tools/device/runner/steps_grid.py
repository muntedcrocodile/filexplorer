# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "grid": tiles, their sizes, thumbnails, selecting and moving around, with files on the phone."""
import base64
import re

from checks import Unclear, quote
from gestures import TO_GRID, TO_LIST, Grid
from painted import numbered
from phone import SHOWN_WORK, WORK
from settings import screen_size, width_in_dp
from steps_archives import SEVEN
from steps_connections import connection, ensure
from steps_find import Search
from steps_terminal import on_phone
from steps_thumbnails import loaded, status_line
from steps_transfers import hashes, judge, put
from world import StepFailed

COLUMNS, GAP = 4, 2             # the grid's own measures: columns, and dp between tiles and around them
COUNT = 120
BASE = f"{SHOWN_WORK}/grid"
PRESET = "auto-grid"
LONG = "a-very-long-name-that-cannot-fit-below-its-own-tile-at-all.txt"
KEPT = re.compile(r"[0-9a-f]{64}/[0-9a-f]{64}\.(png|webp|jpg)")


def number(name):
    return int(name[1:4])


def names(first, last):
    return [f"n{each:03}.png" for each in range(first, last + 1)]


def kept_files(shell):
    """The files of the app's memory of thumbnails, and their numbers in the file system, told by the app's own terminal."""
    lines = shell.ask("cd ~/../../cache/thumbs && find . -type f -exec stat -c '%i %n' {} +", seconds=30).splitlines()
    return {found[2]: found[1] for line in lines if (found := re.fullmatch(r"(\d+) \./(.+)", line))}


# Sizes

def layout(run, grid, notes):
    """Four columns of equal tiles, 2 dp apart and from the edges. Everything is measured on the screen."""
    d = run.device
    grid.hand.top()
    tiles = [tile for tile in grid.tiles().values() if re.fullmatch(r"n\d{3}\.png", tile.name)]
    across, gap = screen_size(run.phone)[0], d.pixels(GAP)
    lefts = sorted({tile.box[0] for tile in tiles})
    first = [tile for tile in tiles if tile.box[1] == tiles[0].box[1]]
    second = [tile for tile in tiles if tile.box[1] > tiles[0].box[1]][:1]
    if len(first) != COLUMNS or len(lefts) != COLUMNS or not second:
        raise StepFailed(f"{len(first)} tiles in the first row, and {len(lefts)} columns")
    widths = {tile.box[2] for tile in tiles}
    spaces = [right.box[0] - left.box[0] - left.box[2] for left, right in zip(first, first[1:])]
    spaces.append(second[0].box[1] - max(tile.box[1] + tile.box[3] for tile in first))
    edges = [first[0].box[0], across - first[-1].box[0] - first[-1].box[2]]
    notes.append(f"{across} px wide, {across / d.pixels(100) * 100:.0f} dp: tiles {'/'.join(map(str, sorted(widths)))} px, gaps {spaces}, edges {edges}")
    if max(widths) - min(widths) > 1 or any(abs(space - gap) > 2 for space in spaces + edges):
        raise StepFailed(f"the tiles are not equal, or not {GAP} dp ({gap} px) apart")
    if any(tile.box[3] <= tile.box[2] for tile in first):
        raise StepFailed("a tile has no room for its name below the picture")
    if [tile.name for tile in first] != names(1, COLUMNS):
        raise StepFailed(f"the first row has {', '.join(tile.name for tile in first)}")


def sizes(run, grid):
    app = run.app
    with run.step("G1-layout", "The grid has four columns of equal tiles, 2 dp apart") as notes:
        app.tab(1)
        app.go_phone(f"{BASE}/pics")
        grid.show()
        layout(run, grid, notes)
        loaded(run, "numbered pictures", 0)
        run.picture("grid-pictures", "A grid of numbered pictures")
    with run.step("G1-360", "The same on a screen that is 360 dp wide") as notes:
        with width_in_dp(run, 360):
            layout(run, grid, notes)
            loaded(run, "numbered pictures", 0)
            run.picture("grid-pictures-narrow", "A grid of numbered pictures, on a screen that is 360 dp wide")
    with run.step("G1-tab", "The grid is for this tab only, also after a force-stop"):
        def right(when):
            app.tab(2)
            if not run.device.until(lambda screen: screen.has(TO_GRID) or screen.has(TO_LIST), "the button for grid and list") or not run.device.last.has(TO_GRID):
                raise StepFailed(f"{when}: the other tab shows the grid too")
            app.tab(1)
            if not run.device.until(lambda screen: screen.has(TO_GRID) or screen.has(TO_LIST), "the button for grid and list") or not run.device.last.has(TO_LIST):
                raise StepFailed(f"{when}: this tab shows the list")
        app.tab(2)
        app.go_phone(f"{BASE}/pics")
        right("after switching")
        run.phone.force_stop()
        app.start()
        right("after a force-stop")


def presets(run, grid):
    app, d = run.app, run.device

    def shows(wanted, what):
        app.page("Explore")
        d.until(lambda screen: screen.has(TO_GRID) or screen.has(TO_LIST), "the button for grid and list")
        if not d.last.has(wanted):
            raise StepFailed(f"{what} turned the grid into the list, or the other way round")

    def beside(button):
        d.seek(PRESET)
        d.tap(button, which=0, below=d.look().find(PRESET).box[1] - d.pixels(12))
    with run.step("G1-preset", "A preset changes neither grid nor list"):
        app.tab(1)
        app.settings("View")
        d.seek("New preset name")
        d.fill("New preset name", PRESET)
        d.tap("Save current")
        beside("Apply")
        shows(TO_LIST, "the preset")
        app.tab(2)
        app.settings("View")
        beside("Apply")
        shows(TO_GRID, "the preset")
        app.settings("View")
        beside("Delete")
        d.wait(f'Delete preset "{PRESET}"?')
        d.pause(1)
        d.tap("Delete", which=-1)
        d.gone(f'Delete preset "{PRESET}"?')
    with run.step("G1-reset", "\"Reset tab to defaults\" brings the list back, also when the grid is the tab's only change"):
        app.tab(1)
        grid.show_list()
        app.settings("View")
        d.seek("New preset name")
        if d.look().has("Reset tab to defaults"):
            d.tap("Reset tab to defaults")
            d.gone("Reset tab to defaults")
        app.page("Explore")
        grid.show()
        app.settings("View")
        d.seek("Reset tab to defaults")
        d.tap("Reset tab to defaults")
        d.pause(1)
        shows(TO_GRID, "Reset")


def list_rows(run, grid):
    app, d = run.app, run.device
    with run.step("G1-rows", "The rows of the list stay where they are while their thumbnails load") as notes:
        clear_kept(run)
        app.tab(1)
        app.go_phone(BASE)
        grid.show_list()
        app.enter(BASE, "pics")
        places, seen = [], 0
        for _ in range(20):
            screen = d.look()
            places.append({match[0]: node.box[1] for node in screen.nodes if (match := re.fullmatch(r"n\d{3}\.png", node.label))})
            seen += "loading" in status_line(screen)
            d.pause(0.1)
        notes.append(f"{seen} of {len(places)} looks while thumbnails were loading")
        moved = {name for before, now in zip(places, places[1:]) for name in before.keys() & now.keys() if before[name] != now[name]}
        if not places[0]:
            raise Unclear("no row at the first look")
        if moved:
            raise StepFailed(f"rows moved while thumbnails loaded: {', '.join(sorted(moved))}")


# Thumbnails

def clear_kept(run):
    d = run.device
    run.app.settings("Cache")
    d.seek("Clear cache")
    d.until(lambda screen: screen.matching(r"Thumbnails: [\d.,]+.*"), "the size of the kept thumbnails", 30)
    d.tap("Clear cache")
    d.until(lambda screen: screen.matching(r"Thumbnails: 0( .*)?"), "no kept thumbnails", 60)


def thumbnails(run, grid):
    app, d, shell = run.app, run.device, on_phone(run)
    with run.step("G2-types", "Pictures, documents, video, sound, app and text as tiles, and the count of broken ones") as notes:
        app.tab(1)
        app.go_phone(f"{BASE}/types")
        grid.show()
        notes.append(loaded(run, "each type of file"))
        for part in ("top", "bottom"):
            grid.hand.top() if part == "top" else [grid.hand.scroll(True, 0.9) for _ in range(4)]
            loaded(run, "each type of file")
            run.picture(f"grid-types-{part}", f"One file of each type, {part} of the folder",
                        look="Grid with one file of each type: pictures, PDF, video and app show their own content, the right way up; folders, text, sound, "
                             "empty and binary files an icon; the two broken ones an \"!\". Names at most two lines, cut in the middle, the ending kept")
    with run.step("G2-replaced", "A broken picture that was replaced by a good one appears after Refresh") as notes:
        put(run, "grid/types", {"broken.jpg": numbered(1)["n001.png"]})
        run.world.check("the replacement")
        app.refresh()
        notes.append(loaded(run, "after the replacement", 1))
    with run.step("G2-kept", "Thumbnails are there again soon after a relaunch, and are kept under hashed names only") as notes:
        app.go_phone(f"{BASE}/pics")
        loaded(run, "numbered pictures", 0)
        shell.open()
        before = kept_files(shell)
        if wrong := [name for name in before if not KEPT.fullmatch(name)]:
            raise StepFailed(f"{len(wrong)} kept files have other names: {wrong[0]}")
        if not before:
            raise StepFailed("no thumbnail is kept")
        run.phone.force_stop()
        app.start()
        app.tab(1)
        app.at(f"{BASE}/pics")
        start = d.clock()
        loaded(run, "after a relaunch", 0, 15)
        notes.append(f"{len(before)} kept; all shown {d.clock() - start:.0f} s after the relaunch, 5 s of them to be sure")
        shell.open()
        now = kept_files(shell)
        if new := [name for name in now if now[name] != before.get(name)]:
            raise StepFailed(f"{len(new)} thumbnails were made again after the relaunch")
    with run.step("G2-clear", "\"Clear cache\" removes every kept thumbnail"):
        clear_kept(run)
        app.page("Terminal")
        d.pause(2)
        if left := kept_files(shell):
            raise StepFailed(f"{len(left)} thumbnails are still kept")
        app.page("Explore")
    with run.step("G2-fast", "Fast scrolling: afterwards every tile has its picture (the picture is for a person)") as notes:
        app.at(f"{BASE}/pics")
        for down in (True, False, True):
            grid.hand.fling(down, 6)
        notes.append(loaded(run, "after fast scrolling", 0, 60))
        run.picture("grid-fast", "Numbered pictures after fast scrolling", look="Grid: the number on every tile is the number in the name below it. No tile is empty")


# Selecting

def details(run, grid, name):
    d = run.device
    d.press_at(*grid.find(name).details.middle)
    d.wait("Rename…")
    shown = {found[0] for found in re.findall(r"(n\d{3}\.png)()", d.last.text())}
    if shown != {name}:
        raise StepFailed(f"Details of {name} shows {', '.join(sorted(shown)) or 'no name'}")
    d.back()
    d.gone("Rename…")


def selecting(run, grid):
    app, hand = run.app, grid.hand
    with run.step("G3-tap", "A hold selects a tile, taps change others, and check boxes are there only meanwhile"):
        app.tab(1)
        app.go_phone(f"{BASE}/pics")
        grid.show()
        hand.top()
        if grid.boxes():
            raise StepFailed("check boxes although nothing is selected")
        grid.hold("n005.png")
        app.until_chosen(1, 5)
        if not grid.boxes():
            raise StepFailed("no check boxes while selecting")
        run.picture("grid-selecting", "One tile of a grid is selected")
        for name in ("n006.png", "n007.png", "n006.png"):
            grid.tap(name)
        grid.expect(["n005.png", "n007.png"], "after a hold and three taps")
        grid.clear()
        if grid.boxes():
            raise StepFailed("check boxes although nothing is selected any more")
    with run.step("G3-details", "The button on a tile opens Details of that file"):
        for name in ("n002.png", "n011.png"):
            details(run, grid, name)
    with run.step("G3-drag", "Hold and drag: always one range, and what was selected before stays"):
        def drawn(what, wanted, *tiles, before=()):
            hand.top()
            for name in before:
                (grid.tap if grid.count() else grid.hold)(name)
            hand.top()
            grid.drag(*tiles)
            grid.expect([*before, *(name for name in wanted if name not in before)], what)
            grid.clear()
        drawn("forward", names(6, 13), "n006.png", "n013.png")
        drawn("backward", names(3, 10), "n010.png", "n003.png")
        drawn("forward and back past the first tile", names(2, 7), "n007.png", "n012.png", "n002.png")
        drawn("with a tile selected before", names(6, 9), "n006.png", "n009.png", before=("n001.png",))
    with run.step("G3-edges", "At the edges the grid scrolls by itself, and the range goes on") as notes:
        hand.top()
        last = max(number(name) for name in grid.tiles() if re.fullmatch(r"n\d{3}\.png", name))
        grid.drag("n006.png", edge="bottom", stay=2500)
        chosen = sorted(map(number, grid.chosen()))
        notes.append(f"downwards from 6 to {chosen[-1] if chosen else 'nothing'}, where {last} was the last on the screen")
        if not chosen or chosen != list(range(6, chosen[-1] + 1)) or chosen[-1] <= last or grid.count() != len(chosen):
            raise StepFailed(f"not one range that goes on below the screen: {chosen}")
        grid.clear()
        hand.top()
        grid.find("n060.png")
        shown = sorted(number(name) for name in grid.tiles())
        start = shown[len(shown) // 2]
        grid.drag(f"n{start:03}.png", edge="top", stay=2500)
        chosen = sorted(map(number, grid.chosen()))
        notes.append(f"upwards from {start} to {chosen[0] if chosen else 'nothing'}, where {shown[0]} was the first on the screen")
        if not chosen or chosen != list(range(chosen[0], start + 1)) or chosen[0] >= shown[0]:
            raise StepFailed(f"not one range that goes on above the screen: {chosen}")
        grid.clear()


def jobs(run, grid):
    app, d = run.app, run.device
    five = names(3, 4) + names(9, 11)
    with run.step("G3-copy", "Copy five tiles to a new folder and delete the copies: exactly those files") as notes:
        app.clear_jobs()
        app.tab(2)
        app.go_phone(f"{BASE}/copied")
        app.tab(1)
        app.go_phone(f"{BASE}/pics")
        grid.show()
        grid.hand.top()
        for name in five:
            (grid.tap if grid.count() else grid.hold)(name)
        judge(app.finish(app.transfer(five, f"{BASE}/copied")), notes)
        run.world.put("phone", "grid/copied", {name: run.world.expected["phone"][f"grid/pics/{name}"] for name in five})
        run.world.check("the copy")
        app.clear_jobs()
        app.tab(2)
        app.go_phone(f"{BASE}/copied")
        grid.show()
        for name in five[1:]:
            (grid.tap if grid.count() else grid.hold)(name)
        judge(app.finish(app.delete(five[1:], f"{BASE}/copied")), notes)
        for name in five[1:]:
            run.world.drop("phone", f"grid/copied/{name}")
        run.world.check("deleting the copies")
        app.clear_jobs()
        grid.show_list()
    with run.step("G3-during", "Drag over tiles while a copy into the same folder ends: only those tiles are selected") as notes:
        during(run, grid, notes)


def during(run, grid, notes):
    """The first copy tells how long one takes. The next ones end while the finger is down, or it is tried again."""
    app, d, server, name = run.app, run.device, run.servers["sftp"], "big.bin"
    value = run.checker.ssh(f"sha256sum /check/ssh/phone-test/stall-src/{name}", again=True).split()[0]

    def begin():
        app.clear_jobs()
        app.tab(2)
        app.open_connection(connection("sftp"), server)
        app.enter(server.address, "stall-src")
        app.select([name])
        title, start = app.transfer([name], f"{BASE}/pics"), d.clock()
        app.tab(1)
        return title, start

    def end(title):
        """Gives the time at which the copy was over."""
        line, over = app.finish(title), d.clock()
        judge(line, notes)
        run.world.put("phone", "grid/pics", {name: value})
        run.world.check("the copy into the folder of the grid")
        run.phone.remove(f"{WORK}/grid/pics/{name}")
        run.world.drop("phone", f"grid/pics/{name}")
        run.world.check("removing it again")
        app.page("Explore")
        app.refresh()
        return over
    title, start = begin()
    takes = end(title) - start
    for _ in range(3):
        title, start = begin()
        grid.hand.top()
        while d.clock() - start < takes - 6:
            d.pause(1)
        before = name in grid.tiles()
        if not before:
            grid.drag("n006.png", "n013.png", stay=8000)
            if name in grid.tiles():
                chosen = grid.chosen()
                place = sorted([name, *names(1, COUNT)].index(each) for each in chosen)
                notes.append(f"selected: {', '.join(sorted(chosen))}")
                if "n006.png" not in chosen or name in chosen or place != list(range(place[0], place[-1] + 1)) or not chosen <= set(names(6, 13)):
                    raise StepFailed("another selection than the drag")
                grid.clear()
                end(title)
                return
            grid.clear()
        end(title)
        takes = takes - 3 if before else takes + 3
    raise Unclear("no copy ended during a drag")


# Moving around

def across(run, node, label):
    """A message must have the width of the screen, not that of one tile."""
    d = run.device
    if node.box[2] < screen_size(run.phone)[0] * 0.9 and node.box[3] > d.pixels(24) and node.box[2] <= d.pixels(130):
        raise StepFailed(f"{label!r} is squeezed into one tile")


def places(run, grid):
    app, d = run.app, run.device
    with run.step("G4-messages", "Parent row, top of the phone, empty folder, refused folder and locked archive: each over the full width") as notes:
        app.tab(1)
        app.go_phone(BASE)
        grid.show()

        def message(label, name):
            node = d.until(lambda screen: next((node for node in screen.nodes if re.fullmatch(label, node.label)), None), f"the message {label}", 20)
            across(run, node, node.label)
            notes.append(node.label)
            run.picture(f"grid-{name}", f"The message in a grid: {name}")
        app.go_phone(f"{BASE}/empty")
        parent = d.wait(f"Parent folder {BASE}")[0]
        if parent.box[2] < screen_size(run.phone)[0] * 0.9:
            raise StepFailed("the row of the parent folder is not as wide as the screen")
        message("Empty folder", "empty")
        d.tap(f"Parent folder {BASE}")
        app.at(BASE)
        app.go_phone("/", listed=False)
        message("/ is the top of the filesystem", "top")
        message("Android does not allow this app to list /", "refused-top")
        app.go_phone("/storage/emulated/0/Android/data", listed=False)
        message(r"Android does not allow this app to list .*", "refused")
        app.go_phone(BASE)
        grid.tap("hidden.7z")
        message("This archive is encrypted", "locked")
        if not d.last.has("Enter password"):
            raise StepFailed("the locked archive does not ask for its password")
    with run.step("G4-reveal", "A file found by the search is selected in the grid, and on the screen"):
        app.go_phone(f"{BASE}/pics")
        search = Search(run, f"{BASE}/pics")
        search.start("n097")
        d.seek("n097.png")
        d.tap("n097.png", which=0)
        app.at(f"{BASE}/pics")
        app.until_chosen(1, 10)
        tile = grid.tiles().get("n097.png")
        if not tile or not tile.selected:
            raise StepFailed("the grid does not show the file, or did not select it")
        grid.expect(["n097.png"], "after the search")
        grid.clear()
    with run.step("G4-back", "Back from a folder the grid and the list are where they were, each on its own"):
        def there():
            return [name for name in grid.read(d.look())] or [match[1] for match in d.last.matching(r"(d\d{3})/")]

        def visit(opened):
            before = there()
            opened()
            d.wait("Empty folder")
            d.tap("Back")
            app.at(f"{BASE}/many")
            d.pause(1)
            if (now := there()) != before:
                raise StepFailed(f"the first item was {before[0]}, and after going back {now[0] if now else 'nothing'}")
            return before
        app.go_phone(f"{BASE}/many")
        grid.show()
        grid.find("d120")
        tiles = visit(lambda: grid.tap("d120"))
        grid.show_list()
        d.seek("d040/")
        d.pause(1)
        rows = visit(lambda: d.tap("d040/"))
        if rows == tiles:
            raise Unclear("the list and the grid cannot be told apart")
        grid.show()
        d.pause(1)
        if there() != tiles:
            raise StepFailed(f"the grid begins with {there()[:1]} after the list was scrolled, and before with {tiles[0]}")
        grid.show_list()


def types_of_files(run):
    """Files from the test server, and a few made here."""
    files = {LONG: b"text\n", "empty.txt": b"", "binary.txt": bytes(range(256)) * 8, "folder": None}
    for folder, wanted in (("types", ""), ("thumbs", r"(Harbour lights\.jpg|Coral waves\.webp|Soft confetti\.gif|Mountain portrait\.jpg)")):
        for name in run.checker.ssh(f"ls /check/ssh/phone-test/{folder}", again=True).splitlines():
            if name != "big-noise.png" and re.fullmatch(wanted or ".*", name):
                files[name] = base64.b64decode(run.checker.ssh(f"base64 {quote(f'/check/ssh/phone-test/{folder}/{name}')}"))
    return files


def grid(run):
    phone, tiles = run.phone, Grid(run)
    with run.step("G-start", f"{COUNT} numbered pictures, a file of each type, and some folders"):
        ensure(run, "sftp")
        phone.make_folder(WORK)
        run.watch()
        put(run, "grid", {"empty": None, "copied": None, "hidden.7z": SEVEN})
        put(run, "grid/pics", numbered(COUNT))
        put(run, "grid/many", {f"d{each:03}": None for each in range(1, 161)})
        put(run, "grid/types", types_of_files(run))
        phone.shell(f"cp \"$(pm path {phone.package} | head -n 1 | cut -d: -f2)\" {WORK}/grid/types/app.apk", timeout=120)
        now = phone.tree()
        if "grid/types/app.apk" not in now:
            raise Unclear("the app's own file could not be copied")
        run.world.expected["phone"]["grid/types/app.apk"] = now["grid/types/app.apk"]
        run.world.check("the fixtures")
        run.app.two_tabs()
    parts = {sizes: ["G1-layout", "G1-360", "G1-tab"], presets: ["G1-preset", "G1-reset"], list_rows: ["G1-rows"], thumbnails: ["G2-*"],
             selecting: ["G3-tap", "G3-details", "G3-drag", "G3-edges"], jobs: ["G3-copy", "G3-during"], places: ["G4-*"]}
    for part, steps in parts.items():
        run.part(lambda part=part: part(run, tiles), *steps)
    with run.step("G-files", "No file changed"):
        run.world.check("the grid")
