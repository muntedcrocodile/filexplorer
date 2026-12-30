# SPDX-License-Identifier: AGPL-3.0-or-later
"""The phone's font size, rotation and display size: changed for one check, and put back straight after it, even when it fails."""
import re
from contextlib import contextmanager

from checks import Unclear
from phone import SETTINGS
from world import StepFailed


def read(phone, name):
    return phone.shell(f"settings get system {name}").strip()


def write(phone, name, value):
    """Android says "null" for a setting that was never set."""
    phone.shell(f"settings delete system {name}" if value == "null" else f"settings put system {name} {value}")


@contextmanager
def changed(run, **wanted):
    """The old values also go into a file of the evidence, for the case that the runner itself is killed."""
    phone, before = run.phone, {}
    for name in wanted:
        if name not in SETTINGS or not re.fullmatch(r"null|\d+(\.\d+)?", value := read(phone, name)):
            raise Unclear(f"the setting {name} cannot be read")
        before[name] = value
    with (run.folder / "settings-before.txt").open("a") as kept:
        kept.write("".join(f"system {name} {value}\n" for name, value in before.items()))
    wrong = []
    try:
        for name, value in wanted.items():
            write(phone, name, value)
        yield
    finally:
        for name, value in reversed(before.items()):
            try:
                write(phone, name, value)
                if read(phone, name) != value:
                    wrong.append(f"{name} is not back at {value}")
            except Unclear as problem:
                wrong.append(f"{name} should go back to {value}: {problem}")
        run.device.last = None
        if wrong:
            raise StepFailed("; ".join(wrong))


def screen_size(phone):
    """The phone's own screen. Another display, such as a copy of the screen for a viewer, has a size of its own and may be listed first."""
    text = phone.shell("dumpsys window displays", check=False)
    parts = re.split(r"(?m)^\s*Display: mDisplayId=(\d+)", text)
    own = dict(zip(parts[1::2], parts[2::2])).get("0", "") if len(parts) > 1 else text
    found = re.search(r"\bcur=(\d+)x(\d+)", own)
    if not found:
        raise Unclear("the phone does not tell the size of its screen")
    return int(found[1]), int(found[2])


def is_wide(phone):
    width, height = screen_size(phone)
    return width > height


@contextmanager
def turned(run, wide, **more):
    """The phone upright or on its side, whichever way it lies, with other settings changed for the same time."""
    d = run.device
    with changed(run, **more, accelerometer_rotation="0", user_rotation="1" if wide else "0"):
        end = d.clock() + 15
        while is_wide(run.phone) != wide:
            if d.clock() > end:
                raise Unclear("the screen did not turn")
            d.pause(0.5)
        d.pause(2)
        yield


def big_font(run, wide):
    """Text at twice its size, with the phone upright or on its side."""
    return turned(run, wide, font_scale="2.0")


def densities(phone):
    """The density that the phone was made with, and the one that somebody chose instead, or None."""
    told = phone.shell("wm density")
    own, chosen = (re.search(rf"{word} density: (\d+)", told) for word in ("Physical", "Override"))
    if not own:
        raise Unclear("the phone does not tell its screen density")
    return int(own[1]), int(chosen[1]) if chosen else None


@contextmanager
def width_in_dp(run, dp):
    """The screen as if it were [dp] wide. Android draws the app anew."""
    phone, d = run.phone, run.device
    before = densities(phone)
    wanted = round(min(screen_size(phone)) * 160 / dp)
    with (run.folder / "settings-before.txt").open("a") as kept:
        kept.write(f"wm density {before[1] or 'reset'}\n")
    try:
        phone.shell(f"wm density {wanted}")
        d.last = d.density = None
        d.pause(5)
        yield
    finally:
        phone.shell(f"wm density {before[1] or 'reset'}")
        d.last = d.density = None
        d.pause(5)
        if densities(phone) != before:
            raise StepFailed(f"the screen density is not back at {before}")
