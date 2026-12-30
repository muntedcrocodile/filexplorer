# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "thumbnails": broken pictures on servers, and the memory that 10,000 files need."""
import re

from checks import Unclear, quote
from gestures import Hand
from phone import SHOWN_WORK, WORK
from screen import ScreenError
from steps_archives import received
from steps_connections import PASSWORD_SERVERS, connection, ensure
from steps_transfers import put
from world import StepFailed

BROKEN = 2                # broken.jpg and broken.mp4 in phone-test/types; big-noise.png is over the limit, which is no failure
QUIET = 100_000           # so many bytes may still come in during 20 s without any use
MANY = 10_000
PEAK = 600                # MB, the total PSS while scrolling
GRID, LIST = "Switch to grid view", "Switch to list view"
ROW = r"Details and actions for (f\d{5}\.txt)"


def status_line(screen):
    """The line below the address, such as "7 shown · listed 12:00:00 · 2 thumbnails failed"."""
    return next((match[0] for match in screen.matching(r"\d+ shown( · .*)?")), "")


def failed(line):
    found = re.search(r"(\d+) thumbnails? failed", line)
    return int(found[1]) if found else 0


def show_as(run, wanted):
    """Turn the active tab to the grid or the list. [wanted] is the button that turns it back."""
    d = run.device
    other = GRID if wanted == LIST else LIST
    if d.until(lambda screen: screen.has(GRID) or screen.has(LIST), "the button for grid and list") and d.last.has(other):
        d.tap(other)
        d.wait(wanted)


def loaded(run, what, broken=BROKEN, seconds=120):
    """Wait until no thumbnail is loading any more, and [broken] of them failed."""
    d = run.device
    try:
        d.until(lambda screen: "loading" not in (line := status_line(screen)) and failed(line) == broken, "the thumbnails", seconds, look=1)
        d.pause(5)
        line = status_line(d.look())
    except ScreenError:
        line = status_line(d.last)
    if "loading" in line or failed(line) != broken:
        raise StepFailed(f"{what}: the line should say that {broken} thumbnails failed, and says {line!r}")
    return line


def broken(run, name):
    app, server = run.app, run.servers[name]
    with run.step(f"C2-{name}", f"Broken pictures on {name} are counted, and not fetched again and again") as notes:
        app.tab(1)
        app.open_connection(connection(name), server)
        app.enter(server.address, "types")
        show_as(run, LIST)
        notes.append(loaded(run, "at first"))
        run.picture(f"thumbnails-types-{name}", f"A grid with a file of each type on {name}: two broken ones with an exclamation mark, "
                                                "an icon for sound and for a picture that is too large, and pictures of the others")
        for attempt in ("the first Refresh", "the second Refresh"):
            app.refresh()
            loaded(run, f"after {attempt}")
            before = received(run)
            run.device.pause(20)
            grown = received(run) - before
            notes.append(f"{grown} bytes in the 20 s after {attempt}")
            if grown > QUIET:
                raise StepFailed(f"after {attempt} the app went on fetching: {grown} bytes in 20 s")
        show_as(run, GRID)
        app.climb(server.address)


# 10,000 files

class Memory:
    """The memory of the app, read again and again. Every reading is kept."""

    def __init__(self, run):
        self.run, self.start, self.readings = run, run.device.clock(), []

    def read(self, when):
        text = self.run.phone.shell(f"dumpsys meminfo {self.run.phone.package}", timeout=60)
        total = re.search(r"TOTAL PSS:\s*([\d,]+)", text) or re.search(r"^\s*TOTAL\s+([\d,]+)", text, re.M)
        native = re.search(r"^\s*Native Heap:?\s+([\d,]+)", text, re.M)
        if not total or not native:
            raise Unclear("the phone does not tell how much memory the app uses")
        total, native = (int(found[1].replace(",", "")) / 1000 for found in (total, native))
        self.readings.append((round(self.run.device.clock() - self.start), when, total, native))
        return total

    def peak(self):
        return max(self.readings, key=lambda reading: reading[2])

    def tell(self):
        """All readings, in order, for the results page."""
        self.run.report.fact(f"Memory with {MANY} files, total PSS and native heap in MB", "; ".join(
            f"{when} ({seconds} s): {total:.0f}, {native:.0f}" for seconds, when, total, native in self.readings))


def process(run):
    pid = run.phone.shell(f"pidof {run.phone.package}", check=False).strip()
    if not pid:
        raise StepFailed("the app no longer runs")
    return pid


def frames(run):
    text = run.phone.shell(f"dumpsys gfxinfo {run.phone.package}", timeout=60, check=False)
    found = [re.search(pattern, text) for pattern in (r"Total frames rendered: (\d+)", r"Janky frames: (\d+ \([\d.]+%\))", r"50th percentile: (\d+)ms",
                                                      r"90th percentile: (\d+)ms", r"99th percentile: (\d+)ms")]
    if not all(found):
        return "not told by the phone"
    total, late, half, most, worst = (each[1] for each in found)
    return f"{total} frames, {late} late, 50/90/99 % within {half}/{most}/{worst} ms"


def fling(run, memory, what, goal, down=True, limit=15 * 60):
    """Fling through the folder until the file [goal] is on the screen, and read the memory every 5 s."""
    d, phone = run.device, run.phone
    phone.shell(f"dumpsys gfxinfo {phone.package} reset", timeout=60, check=False)
    hand = Hand(run)
    start, next_reading, places = d.clock(), d.clock(), []
    while True:
        hand.fling(down, 4)
        if d.clock() >= next_reading:
            memory.read(what)
            next_reading = d.clock() + 5
        shown = [match[1] for match in d.look().matching(ROW)]
        if goal in shown:
            break
        places.append(shown[:1])
        if d.clock() - start > limit or (len(places) > 5 and places[-1] and all(place == places[-1] for place in places[-6:])):
            raise ScreenError(f"{what}: the scrolling stopped at {shown[:1]}, before {goal}")
    seconds = round(d.clock() - start)
    run.report.fact(f"Frames, {what}", f"{seconds} s, {frames(run)}")
    return seconds


def many(run):
    app, d, phone = run.app, run.device, run.phone
    first, last, place = "f00001.txt", f"f{MANY:05}.txt", f"{WORK}/many"
    with run.step("C3-files", f"{MANY} small text files, and no thumbnail kept from before") as notes:
        put(run, "many", {f"f{number:05}.txt": f"File {number}\n".encode() * 12 for number in range(1, MANY + 1)})
        count = phone.shell(f"ls {quote(place)} | wc -l", timeout=120).strip()
        if count != str(MANY):
            raise Unclear(f"there are {count} files, not {MANY}")
        app.settings("Cache")
        d.seek("Clear cache")
        d.until(lambda screen: screen.matching(r"Thumbnails: [\d.,]+.*"), "the size of the kept thumbnails", 30)
        d.tap("Clear cache")
        d.until(lambda screen: screen.matching(r"Thumbnails: 0( .*)?"), "no kept thumbnails", 60)
        notes.append(d.last.matching(r"Thumbnails: .*")[0][0])
        app.page("Explore")
    with run.step("C3", f"Scroll through {MANY} files as a list and twice as a grid: no crash, and below {PEAK} MB") as notes:
        app.tab(1)
        app.go_phone(SHOWN_WORK)
        memory, pid = Memory(run), process(run)
        try:
            memory.read("before")
            app.enter(SHOWN_WORK, "many")
            show_as(run, GRID)
            d.wait(f"Details and actions for {first}", 120)
            fling(run, memory, "list pass", last)
            memory.read("after the list pass")
            show_as(run, LIST)
            if not d.look().has(f"Details and actions for {first}"):
                fling(run, memory, "back to the top", first, down=False)
            d.wait(f"Details and actions for {first}", 60)
            fling(run, memory, "first grid pass, down", last)
            memory.read("after the first grid pass")
            fling(run, memory, "second grid pass, up", first, down=False)
            memory.read("after the second grid pass")
            show_as(run, GRID)
            app.climb(SHOWN_WORK)
            d.pause(25)
            memory.read("25 s after leaving the folder")
        finally:
            memory.tell()
        seconds, when, total, native = memory.peak()
        notes.append(f"peak {total:.0f} MB, native heap {native:.0f} MB, {when}; {len(memory.readings)} readings are listed above")
        if process(run) != pid:
            raise StepFailed("the app ended and started again")
        if total >= PEAK:
            raise StepFailed(f"the app used {total:.0f} MB in all (native heap {native:.0f} MB), {when}; the limit is {PEAK} MB")
    with run.step("C3-clean", "Delete the many files, and nothing else"):
        phone.remove(place)
        run.world.drop("phone", "many")
        run.world.check("scrolling")


def thumbnails(run):
    with run.step("C2-start", "The connections to three servers"):
        ensure(run, *PASSWORD_SERVERS)
        run.phone.make_folder(WORK)
        run.watch()
    for name in PASSWORD_SERVERS:
        run.part(lambda name=name: broken(run, name), f"C2-{name}*")
    run.part(lambda: many(run), "C3*")
