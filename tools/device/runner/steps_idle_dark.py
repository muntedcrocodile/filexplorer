# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "idle-dark": a new folder on WebDAV, made with one tap after the screen was off for a minute.

The app opens a new connection when the last one was idle for more than a second. It must also notice the time
that the phone slept. This belongs to the section "idle", but runs on its own.
"""
import re

from checks import Unclear
from editor import words
from screen import ScreenError
from steps_connections import ensure, server_folder
from steps_transfers import Side
from steps_trouble import SLEEP, WAKE
from world import StepFailed

DARK, ENOUGH = 60, 50     # seconds with the screen off, and how many the phone itself must have counted
NAME = "idle-dark"
# The first clock goes on while the phone sleeps. The one behind Android's last wake time stops.
CLOCKS = "cat /proc/uptime; dumpsys power | grep -E 'mWakefulness=|mLast(Global)?WakeTime='"


def clocks(run):
    """(What Android calls its state, seconds since the start, the last wake time, seconds since the start without sleep).

    The last two are None when the phone doesn't tell them.
    """
    text = run.phone.shell(CLOCKS)
    since, state = re.match(r"\s*(\d+\.\d+) ", text), re.search(r"mWakefulness=(\w+)", text)
    if not since or not state:
        raise Unclear("not tested: the phone does not tell its time or whether the screen is on")
    woke = re.search(r"WakeTime=(\d+) \((?:(\d+) ms ago|now)\)", text)
    return state[1], float(since[1]), woke and int(woke[1]), woke and (int(woke[1]) + int(woke[2] or 0)) / 1000


def wake(run):
    """Switch the screen on. Tries again, because it must never stay off."""
    for _ in range(5):
        try:
            run.phone.key(WAKE)
            run.phone.shell("wm dismiss-keyguard", check=False)
            run.device.pause(2)
            if "Awake" in run.phone.shell("dumpsys power | grep mWakefulness=", check=False):
                return
        except Unclear:
            run.device.pause(2)
    raise Unclear("the screen did not come on again; switch it on by hand")


def minute_in_the_dark(run, notes):
    try:
        run.phone.key(SLEEP)
        run.device.pause(3)
        first, start, woke, awake = clocks(run)
        if first not in ("Asleep", "Dozing"):
            raise Unclear(f"not tested: the screen did not go off, the phone is {first}")
        run.device.pause(DARK)
        last, end, woke_later, awake_later = clocks(run)
    finally:
        wake(run)
    notes.append(f"the screen was off for at least {end - start:.1f} s by the phone's clock ({first}, then {last})")
    if awake is None or awake_later is None:
        notes.append("whether the phone really slept cannot be read")
    else:
        slept = max(0, (end - start) - (awake_later - awake))
        notes.append(f"the phone really slept for {slept:.1f} s of it" if slept >= 1 else
                     "THE PHONE DID NOT REALLY SLEEP, only its screen was off (USB power can keep it awake)")
    if last not in ("Asleep", "Dozing") or woke != woke_later:
        raise Unclear("not tested: the screen came on by itself in between")
    if end - start < ENOUGH:
        raise Unclear(f"not tested: the screen was off for less than {ENOUGH} s")


def process(run):
    return run.phone.shell(f"pidof {run.phone.package}", check=False).strip()


def idle_dark(run):
    app, d, server = run.app, run.device, run.servers["webdav"]
    far = Side(run, 2, "webdav", f"{server.address}/auto")
    with run.step("I-dark-start", "The test folder on WebDAV"):
        ensure(run, "webdav")
        app.tab(2)
        server_folder(run, "webdav")
        run.watch("webdav")
    with run.step("I-dark", f"WebDAV, a new folder: the name is typed, the screen is off for {DARK} s, and then one tap on Create makes it") as notes:
        far.show_on_server_root()
        app.refresh()
        d.tap("New file or folder")
        d.set_check("Folder", True)
        d.fill("Name", NAME)
        before = process(run)
        minute_in_the_dark(run, notes)
        try:
            d.wait("Create")
            typed = d.last.field("Name")
        except ScreenError:
            typed = None
        if not typed or not any(NAME in word for word in typed.words):
            raise Unclear("not tested: the dialog or its text is gone after the screen was off")
        if process(run) != before:
            raise Unclear("not tested: Android ended the app while the screen was off")
        said = words(d.last)
        d.tap("Create", which=-1)      # the only tap
        d.until(lambda screen: not screen.has("Name") or words(screen) - said and not screen.containing("Working…"), "an answer", 90)
        if d.last.has("Name"):
            raise StepFailed("the first tap did not make the folder; the app says: " + " / ".join(sorted(words(d.last) - said)))
        try:
            shown = bool(d.wait(f"{NAME}/"))
        except ScreenError:
            shown = False
        if not run.checker.exists(server, f"auto/{NAME}"):
            raise StepFailed("the folder is not on the server" + (", only the app shows it" if shown else ", and the app does not show it"))
        if not shown:
            raise StepFailed("the folder is on the server, but the app does not show it")
        run.world.put("webdav", NAME, {})
        run.world.check("the new folder")
        if wrong := [node.label for node in d.look().containing("failed while working")]:
            raise StepFailed(f"the folder was made, but the app says: {wrong[0]}")
        notes.append("one tap; the folder is on the server")
