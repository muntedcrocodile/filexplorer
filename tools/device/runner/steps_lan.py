# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "lan": one connection from the app to one server in the local network, with an account that does not exist.

Any answer of the server is enough. The address is private: it goes into no picture, no kept screen, no log and
no report. There is one attempt, the connection is deleted straight after it, and nothing else on the network is touched.
"""
import ipaddress
import re
import secrets as random_words
from dataclasses import dataclass, field

from checks import Unclear
from screen import ScreenError
from world import StepFailed

NAME = "auto-lan"
SECONDS = 60
PERMISSION = ("Allow", "Don’t allow", "Don't allow", "While using the app", "Only this time")
NO_ANSWER = re.compile(r"Cannot reach|Could not connect|interrupted|timed out|did not answer|Check the address|may be off", re.I)


@dataclass
class Target:
    address: str
    port: int
    user: str = field(default_factory=lambda: "fx-" + random_words.token_hex(4))
    password: str = field(default_factory=lambda: random_words.token_urlsafe(18))

    @property
    def private(self):
        return [self.address, self.user, self.password]


def read_target(path):
    """The first line starts with the address and the port, such as "192.0.2.7 port 22"."""
    found = re.match(r"\s*(\d{1,3}(?:\.\d{1,3}){3})(?:\s*:\s*|\s+(?:port\s+)?)(\d{1,5})\b", path.read_text())
    try:
        right = found and ipaddress.ip_address(found[1]).is_private
    except ValueError:
        right = False                 # and without the address in the message
    if not right:
        raise ValueError("it must hold an address of a local network and a port")
    return Target(found[1], int(found[2]))


def same_network(run):
    """Whether the phone's Wi-Fi is on the network of the server. The addresses stay inside this function."""
    text = run.phone.shell("ip -4 -o addr show wlan0", check=False)
    own = re.findall(r"inet (\d+\.\d+\.\d+\.\d+/\d+)", text)
    return any(ipaddress.ip_address(run.lan.address) in ipaddress.ip_interface(each).network for each in own)


def fill_private(d, label, text):
    """Fill without the text in a command line or in a message."""
    try:
        d.fill(label, text, secret=True)
        ok = any(text in word for node in d.look().nodes for word in node.words) or label == "Password"
    except ScreenError:
        ok = False
    if not ok:
        raise ScreenError(f"the field {label!r} could not be filled")


def new_connection(run):
    app, d = run.app, run.device
    app.connections()
    d.tap("Add")
    d.wait("New connection")
    d.set_check("SFTP (SSH)", True)
    d.fill("Name", NAME)
    fill_private(d, "Server address", run.lan.address)
    d.fill("Port", str(run.lan.port))
    fill_private(d, "User name", run.lan.user)
    fill_private(d, "Password", run.lan.password)
    d.tap("Save")
    d.gone("New connection")
    d.wait(NAME)


def connect_once(run):
    """Tap the connection once. Gives what the app said, without the address."""
    d = run.device
    d.seek(f"Edit {NAME}")
    d.tap(NAME)

    def answer(screen):
        if any(screen.has(word) for word in PERMISSION):
            raise StepFailed("Android asked for a permission")
        if screen.has("Trust and connect"):
            return "key"
        if screen.has("Sign in"):
            return "password"
        return "text" if screen.has("Dismiss") else None
    kind = d.until(answer, "any answer of the server", SECONDS)
    if kind == "key":
        d.pause(1)
        d.tap("Don't connect")
        return "the question whether to trust the server's key"
    if kind == "password":
        d.pause(1)
        d.tap("Cancel", which=-1)
        return "the question for another password"
    said = run.device.redact(" / ".join(node.label for node in d.last.nodes if NAME in node.label and ":" in node.label))
    d.tap("Dismiss")
    if not said or NO_ANSWER.search(said):
        raise StepFailed(f"the server gave no answer: {said!r}")
    return said


def forget(run):
    """Delete the connection, whatever happened. It must never connect again by itself."""
    app, d = run.app, run.device
    app.restart()
    app.connections()
    if d.look().has(f"Edit {NAME}"):
        app.delete_connection(NAME)
    if d.look().has(f"Edit {NAME}"):
        raise StepFailed("the connection is still there")
    d.back()
    app.file_list()


def clean_logs(run):
    """Take the address out of every file of the evidence. Gives the names of the changed files."""
    changed = []
    for path in sorted(run.folder.rglob("*")):
        if path.is_file():
            data = path.read_bytes()
            kept = data
            for value in run.lan.private:
                kept = kept.replace(value.encode(), b"[hidden]")
            if kept != data:
                path.write_bytes(kept)
                changed.append(path.name)
    return changed


def lan(run):
    phone = run.phone
    with run.step("L-network", "The phone's Wi-Fi is on the same network as the server") as notes:
        notes.append("kernel " + phone.shell("uname -r").strip())
        target = re.search(r"targetSdk=(\d+)", phone.shell(f"dumpsys package {phone.package}", check=False))
        notes.append(f"targetSdk {target[1] if target else 'not told'}")
        if not same_network(run):
            raise Unclear("the phone's Wi-Fi is on another network, so nothing was tried")
    try:
        with run.step("L-connect", "One connection to a server in the local network gets an answer, and Android asks for nothing") as notes:
            new_connection(run)
            notes.append(f"the app said: {connect_once(run)}")
    finally:
        with run.step("L-forget", "The connection is deleted, so nothing connects again", alone=True):
            forget(run)


def finish_lan(run):
    """After the log of the section was closed."""
    with run.step("L-private", "The address is in no file of the evidence", alone=True) as notes:
        notes.append("taken out of: " + (", ".join(clean_logs(run)) or "nothing"))
        if left := clean_logs(run):
            raise StepFailed(f"the address could not be taken out of {', '.join(left)}")
