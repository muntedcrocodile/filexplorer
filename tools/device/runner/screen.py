# SPDX-License-Identifier: AGPL-3.0-or-later
"""The phone's screen through the agent-device command.

Everything is found by its exact label in a fresh snapshot. A label that is there twice is an error,
unless the caller says which one it means.
"""
import json
import os
import re
import shlex
import subprocess
import time
from dataclasses import dataclass
from contextlib import contextmanager
from pathlib import Path

CHANGING = re.compile(r"\d{1,2}:\d{2}|\d{2}/\d{2}/\d{4}|\b\d+(\.\d+)? [kMG]?B/s")
STATUS_BAR = int(os.environ.get("FX_STATUS_BAR", 24))      # its height in dp; more on a phone with a camera in the screen
KEYBOARD = {"Float keyboard", "No suggestion", "Voice input"}      # buttons and words of one common keyboard; add those of yours
# Another address than the test servers', a name in a local network, or a key. Such a picture is marked private: never publish it.
PRIVATE = re.compile(r"\b(?!127\.0\.0\.1\b)\d{1,3}(\.\d{1,3}){3}\b|\.(?:lan|local|internal|home\.arpa)\b|PRIVATE KEY|\bSHA256:")


class ScreenError(Exception):
    """The screen did not show what the step needs."""


@dataclass
class Node:
    index: int
    parent: int
    kind: str
    label: str
    words: frozenset
    box: tuple            # x, y, width, height
    enabled: bool
    checked: bool | None
    editable: bool
    secret: bool
    ref: str
    control: bool         # can be switched on and off, whatever its kind

    @property
    def middle(self):
        x, y, width, height = self.box
        return round(x + width / 2), round(y + height / 2)


class Screen:
    def __init__(self, nodes):
        self.nodes = nodes

    @classmethod
    def read(cls, text):
        data = json.loads(text)
        if not data.get("success"):
            raise ScreenError(f"no snapshot: {str(data.get('error'))[:200]}")
        nodes = []
        for raw in data["data"]["nodes"]:
            if raw.get("bundleId") == "com.android.systemui" or raw.get("visibleToUser") is False:
                continue
            rect = raw.get("rect") or {}
            box = tuple(rect.get(name, 0) for name in ("x", "y", "width", "height"))
            if box[2] <= 0 or box[3] <= 0:
                continue
            secret = bool(raw.get("password"))
            words = [str(raw[name]) for name in ("label", "text", "value", "preview") if raw.get(name) and not secret]
            checked = raw.get("checked")
            nodes.append(Node(raw.get("index", len(nodes)), raw.get("parentIndex", -1), raw.get("kind") or raw.get("type") or "",
                              words[0] if words else "", frozenset(words), box, raw.get("enabled") is not False,
                              checked if checked is not None else raw.get("selected"),
                              bool(raw.get("editable")), secret, raw.get("ref", ""),
                              checked is not None or (raw.get("kind") or "") in ("checkbox", "radiobutton", "switch")))
        return cls(nodes)

    def without_keyboard(self):
        """The nodes that are not the keyboard's. It covers the bottom, and its row of suggestions is the top of it."""
        own = [node for node in self.nodes if node.kind != "key" and not node.words & KEYBOARD]
        tops = [node.box[1] for node in self.nodes if node.kind == "button" and "Float keyboard" in node.words]
        return [node for node in own if node.box[1] < min(tops)] if tops else own

    def all(self, label, below=0):
        """The places that show exactly [label], from the top. A row and its own text count once."""
        found = [node for node in self.nodes if label in node.words and node.box[1] >= below]
        parents = {node.parent for node in found}
        return sorted((node for node in found if node.index not in parents), key=lambda node: (node.box[1], node.box[0]))

    def find(self, label, which=None, below=0):
        """The one place that shows [label], or with [which] 0 for the first and -1 for the last."""
        found = self.all(label, below)
        if not found:
            return None
        if len(found) > 1 and which is None:
            raise ScreenError(f"{label!r} is on the screen {len(found)} times")
        return found[which or 0]

    def has(self, label):
        return bool(self.all(label))

    def containing(self, part):
        return [node for node in self.nodes if any(part in word for word in node.words)]

    def matching(self, pattern):
        """All matches of [pattern] with whole labels, from the top."""
        found = [(node.box[1], match) for node in self.nodes for word in node.words if (match := re.fullmatch(pattern, word, re.S))]
        return [match for _, match in sorted(found, key=lambda pair: pair[0])]

    def control(self, node):
        """The check box, radio button or switch that [node] is, or labels."""
        by_index, now = {each.index: each for each in self.nodes}, node
        for _ in range(4):
            if now is None:
                break
            if now.control:
                return now
            now = by_index.get(now.parent)
        x, y = node.middle
        beside = [each for each in self.nodes if each.control
                  and each.box[1] <= y <= each.box[1] + each.box[3]]
        if len(beside) != 1:
            raise ScreenError(f"no single control belongs to {node.label!r}")
        return beside[0]

    def choice(self, label):
        """The control or the words [label]. A text field may have the same label, such as "Private key"."""
        controls = [node for node in self.all(label) if node.control]
        return controls[0] if len(controls) == 1 else self.find(label)

    def field(self, label):
        """The text field with the label [label]. A choice may have the same label, such as "Password"."""
        by_index, found = {each.index: each for each in self.nodes}, self.all(label)
        inside = [parent for node in found if (parent := by_index.get(node.parent)) and parent.editable]
        if len(inside) == 1:
            return inside[0]
        node = self.find(label)
        if node is None or node.editable:
            return node
        before = [each for each in self.nodes if each.editable and each.index < node.index]
        if not before:
            raise ScreenError(f"{label!r} is not the label of a text field")
        return before[-1]

    def text(self):
        return "\n".join(f"[{node.kind}] {node.label!r} {node.box}"
                         + ("" if node.enabled else " disabled") + (" checked" if node.checked else "")
                         for node in self.nodes if node.label or node.editable)


class Device:
    """Drives the app. [command] is the agent-device command line for this phone."""

    def __init__(self, command, phone, package, folder, redact=lambda text: text, pause=time.sleep, clock=time.monotonic):
        self.command, self.phone, self.package = shlex.split(command), phone, package
        self.folder, self.redact, self.pause, self.clock = Path(folder), redact, pause, clock
        self.last = None
        self.pictures = []
        self.density = None
        self.looked, self.pressed, self.took = 0.0, 0.0, 0.5    # when the last look ended, when the last press began, how long it took
        self.quiet = False        # True keeps no picture and no text of any screen

    def run(self, *args, stdin=None, check=True, timeout=90):
        try:
            done = subprocess.run([*self.command, *args], input=(stdin or "").encode(), capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise ScreenError(f"agent-device {args[0]} did not answer in {timeout} s") from None
        output = done.stdout.decode("utf-8", "replace")
        if check and done.returncode:
            words = (output + done.stderr.decode("utf-8", "replace")).strip()
            raise ScreenError(f"agent-device {args[0]} failed: {self.redact(words)[-300:]}")
        return output

    def look(self):
        for attempt in range(3):
            try:
                self.last = Screen.read(self.run("snapshot", "--force-full", "--json"))
                self.looked = self.clock()
                return self.last
            except (ScreenError, ValueError, KeyError) as problem:
                failure = problem
                self.pause(1)
        raise ScreenError(f"no snapshot: {failure}")

    def until(self, wanted, what, seconds=15, look=0.3):
        """Look until [wanted], a function of the screen, gives something. Return that."""
        end = self.clock() + seconds
        while True:
            screen = self.look()
            if answer := wanted(screen):
                return answer
            if self.clock() >= end:
                raise ScreenError(f"waited {seconds} s for {what}")
            self.pause(look)

    def wait(self, label, seconds=15):
        return self.until(lambda screen: screen.all(label), repr(label), seconds)

    def gone(self, label, seconds=15):
        self.until(lambda screen: not screen.has(label), f"{label!r} to go away", seconds)

    def steady(self, find, what, seconds=15):
        """What [find] gives, once it is at the same place in two looks and can be used."""
        before, box = self.last and find(self.last), None
        if before:
            box = before.box

        def same(screen):
            nonlocal box
            node = find(screen)
            still, box = node is not None and node.enabled and node.box == box, node and node.box
            return node if still else None
        return self.until(same, what, seconds)

    def press_at(self, x, y, leaves=False):
        self.last = None
        self.pressed = self.clock()
        self.run("press", str(x), str(y), check=not leaves)
        self.took = self.clock() - self.pressed

    def tap(self, label, which=None, below=0, seconds=15, leaves=False):
        node = self.steady(lambda screen: screen.find(label, which, below), f"{label!r} to tap", seconds)
        self.press_at(*node.middle, leaves=leaves)

    def fill(self, label, text, secret=False):
        self.seek(label)
        node = self.steady(lambda screen: screen.field(label), f"the field {label!r}")
        self.last = None
        if secret:
            self.run("fill", f"@{node.ref}", "--text-stdin", stdin=text)
        else:
            self.run("fill", f"@{node.ref}", text)
            self.until(lambda screen: text in screen.field(label).words if screen.has(label) else False,
                       f"{text!r} in the field {label!r}", 5)
        self.hide_keyboard()

    def set_check(self, label, wanted):
        self.seek(label)
        node = self.steady(lambda screen: screen.choice(label), f"{label!r}")
        if bool(self.last.control(node).checked) != wanted:
            self.press_at(*node.middle)
            self.until(lambda screen: (node := screen.choice(label)) and bool(screen.control(node).checked) == wanted,
                       f"{label!r} to change", 5)

    def seek(self, label, tries=12, patience=1):
        """Bring [label], or a label that matches a compiled pattern, onto the screen, scrolling down and then up. The end of
        the page is where [patience] scrolls change nothing. While a text that is taller than its room goes by, nothing changes either."""
        def there(screen):
            return screen.has(label) if isinstance(label, str) else bool(screen.matching(label.pattern))
        end = self.clock() + 3        # a list may still be loading
        while not there(screen := self.look()) and self.clock() < end:
            self.pause(0.3)
        for direction in ("down", "up"):
            same = 0
            for _ in range(tries):
                if there(screen):
                    return
                before = [(node.label, node.box) for node in screen.nodes]
                self.run("scroll", direction, "0.5", check=False)
                self.pause(0.5)
                screen = self.look()
                same = same + 1 if [(node.label, node.box) for node in screen.nodes] == before else 0
                if same == patience:
                    break
        if not there(screen):
            raise ScreenError(f"{label!r} is not on this screen, not even after scrolling")

    def seek_tap(self, label, **more):
        """Bring [label] onto the screen and tap it."""
        self.seek(label, **more)
        self.tap(label)

    def answer(self, question, button, which=None, leaves=False):
        """Tap [button] of a [question], which then goes away. A question ignores taps at first."""
        self.wait(question)
        self.pause(1)
        self.tap(button, which, leaves=leaves)
        self.gone(question)

    def type_line(self, text):
        self.run("type", text)
        self.run("keyboard", "enter")

    def hide_keyboard(self):
        # Back closes the keyboard first, but only while it is there. Otherwise it would leave the screen.
        if self.phone.keyboard_shown():
            self.phone.key(4)
            self.last = None
            self.pause(0.5)

    def back(self):
        self.last = None
        self.run("back", "--system")

    def pixels(self, dp):
        if self.density is None:
            found = re.findall(r"density: (\d+)", self.phone.shell("wm density"))
            if not found:
                raise ScreenError("the phone does not tell its screen density")
            self.density = int(found[-1]) / 160
        return round(dp * self.density)

    def picture(self, name, description, hide=(), look=None, private=False):
        """Keep a picture for the comparison. [hide] are labels whose place changes from run to run.

        [look] is what a person has to judge on it in every round. A [private] picture shows more than this app.
        """
        if self.quiet:
            raise ScreenError("no picture may be taken here")
        if not re.fullmatch(r"[a-z0-9-]+", name):
            raise ValueError(name)
        if any(each["name"] == name for each in self.pictures):
            raise ValueError(f"two pictures with the name {name}")
        screen = self.look()
        if any(node.secret for node in screen.nodes) and any(self.redact(word) != word for node in screen.nodes for word in node.words):
            raise ScreenError("a secret is on the screen; no picture taken")
        areas = [[0, 0, 100000, self.pixels(STATUS_BAR)]]
        areas += [list(node.box) for node in screen.nodes if any(CHANGING.search(word) for word in node.words) or node.words & set(hide)]
        path = self.folder / f"{name}.png"
        self.run("screenshot", str(path))
        private = private or any(PRIVATE.search(word) for node in screen.nodes for word in node.words)
        entry = {"name": name, "shows": description, "ignore": areas, "private": private}
        entry |= {"look": look} if look else {}
        (self.folder / f"{name}.json").write_text(json.dumps(entry, indent=1, ensure_ascii=False) + "\n")
        self.pictures.append(entry)

    def keep(self, name, data, description):
        """Keep a part of a picture. It is private."""
        (self.folder / f"{name}.png").write_bytes(data)
        entry = {"name": name, "shows": description, "ignore": [], "private": True}
        (self.folder / f"{name}.json").write_text(json.dumps(entry, indent=1, ensure_ascii=False) + "\n")
        self.pictures.append(entry)

    @contextmanager
    def nothing_kept(self):
        """No picture and no text of the screen is kept, also not after a failure. So this goes around a step, not into it."""
        before, self.quiet = self.quiet, True
        try:
            yield
        finally:
            self.quiet = before

    def evidence(self, path):
        """Keep the screen after a failure. These files are private and never compared."""
        kept = []
        if self.quiet:
            return kept
        for suffix, act in ((".txt", lambda file: Path(file).write_text(self.redact(self.look().text()) + "\n")),
                            (".png", lambda file: self.run("screenshot", file))):
            try:
                act(f"{path}{suffix}")
                kept.append(Path(f"{path}{suffix}").name)
            except (ScreenError, OSError):
                pass
        return kept
