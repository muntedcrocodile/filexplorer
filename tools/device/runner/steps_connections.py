# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "tests" (the app's own test package) and section "connections"."""
import hashlib
import re
import time

from app import REMOVED
from checks import Unclear, test_problems
from editor import open_text
from phone import WORK
from screen import ScreenError
from world import StepFailed

PASSWORD_SERVERS = ("sftp", "smb", "webdav")
KEY_SERVERS = ("sftpgo", "rclone")
HELLO = "hello-phone.txt"
OTHER_APP = "com.android.settings"     # holds the phone while the test package needs an app that nobody opened yet


def connection(name):
    return f"auto-{name}"


def tests(run):
    with run.step("S1", "The whole test package passes, and the required tests ran by name") as notes:
        run.phone.force_stop()
        run.device.run("close")   # its helper on the phone must end: only one UiAutomation client can run at a time
        try:
            output = run.phone.instrument()
        finally:
            run.device.run("open", OTHER_APP)      # `close` ended agent-device's session, so open one again at once
        (run.folder / "instrument.txt").write_text(run.report.redact(output))
        results, wrong = test_problems(output, run.required_tests)
        notes.append(f"{len(results)} tests: " + ", ".join(f"{name} {code}" for name, code in results.items()))
        if not results:
            raise Unclear("no test reported a result; is the test package installed?")
        if wrong:
            raise StepFailed("; ".join(wrong))


def prepare_app(run):
    """The app is open, has two tabs and may read all files."""
    run.app.start(relaunch=True)
    run.app.old = run.device.look().has("View") and not run.device.last.has("Settings")      # version 0.2.x, for "update-before"
    run.app.allow_notifications()
    run.app.page("Explore")
    if run.prepared and not run.unsettled:
        return run.app.two_tabs()
    allow_files(run)
    run.app.two_tabs()
    run.app.cancel_left()
    run.prepared = True
    return None


ACCESS_SWITCH = "Allow access to manage all files"


def to_access(run):
    """The group "Storage access" of Settings. Gives whether all-files access is on."""
    d = run.device
    run.app.settings("Storage access")
    d.seek(re.compile("(Grant|Manage) all-files access"))
    return d.last.has("Manage all-files access")


def open_access(run, button, which=None):
    """Android's page with the switch. One that is still open from an app that was uninstalled would come up again, and its switch does nothing."""
    run.phone.shell(f"am force-stop {OTHER_APP}")
    run.device.tap(button, which, leaves=True)
    run.device.wait(ACCESS_SWITCH)


def allow_files(run):
    d = run.device
    if not to_access(run):
        open_access(run, "Grant all-files access")
        d.tap(ACCESS_SWITCH, leaves=True)
        d.until(lambda screen: screen.control(screen.find(ACCESS_SWITCH)).checked, "the switch to be on", 5)
        d.back()
        d.wait("Manage all-files access")
    run.app.to_files()


def picker(run):
    """Gives load(button, file name): pick a file of the work folder in Android's file picker."""
    d = run.device

    def load(button, name):
        folder, path = f"{WORK}/load", run.bundle / name
        run.made.append(folder)
        try:
            run.phone.put(folder, {name: path.read_bytes()})
            d.tap(button, leaves=True)
            d.until(lambda screen: screen.has("Show roots") or screen.has(name), "Android's file picker")
            if not d.last.has(name):
                d.tap("Show roots", leaves=True)
                model = run.phone.shell("getprop ro.product.model").strip()
                d.tap(model, which=-1, leaves=True)
                for part in f"{folder[len('/sdcard/'):]}".split("/"):
                    d.seek(part)
                    d.tap(part, which=0, leaves=True)
                d.seek(name)
            d.tap(name, which=0, leaves=True)
            d.wait("New connection")
        finally:
            run.remove_made()                   # a key never stays on shared storage
    return load


def add(run, name, server=None, picture=None, **more):
    server = server or run.servers[name]
    run.app.add_connection(connection(name), server, run.ports, picture, picker(run), **more)


def add_anew(run, name, server, **more):
    """Add a connection for one step. One that an earlier run left goes first."""
    run.app.connections()
    if run.device.look().has(f"Delete {connection(name)}"):
        run.app.delete_connection(connection(name))
    add(run, name, server, **more)


def key_question(run, name, server):
    """Open a new connection to an SFTP server, up to the question about its key. That must be the right one."""
    d, title = run.device, connection(name)
    run.app.fingerprints = run.checker.fingerprints(server.port)
    d.seek(f"Edit {title}")
    d.tap(title)
    d.wait("Trust and connect", 30)
    if not any(d.last.containing(each) for each in run.app.fingerprints):
        raise StepFailed("the fingerprint on the screen is not the server's")


def open_server(run, name, folder=None, tab=2):
    """Show a server, or a [folder] on it, in a tab."""
    server = run.servers[name]
    run.app.tab(tab)
    run.app.open_connection(connection(name), server)
    if folder:
        run.app.enter(server.address, folder)


def open_first_time(run, name, server=None):
    """Connect for the first time. An SFTP server's key must be asked about, and be the right one."""
    server = server or run.servers[name]
    ssh = server.kind.startswith("SFTP")
    run.app.fingerprints = run.checker.fingerprints(server.port) if ssh else set()
    run.app.open_connection(connection(name), server, expect_question=ssh)


def ensure(run, *names):
    """Connections that a section needs. Made by the section "connections", or here."""
    missing = [name for name in names if name not in run.connected]
    if not missing:
        return
    run.app.connections()
    there = [name for name in missing if run.device.look().has(f"Edit {connection(name)}")]
    run.connected.update(there)
    for name in missing:
        if name not in there:
            add(run, name)
            open_first_time(run, name)
            run.connected.add(name)
            run.app.connections()
    run.app.to_files()


def server_folder(run, name, with_app=False):
    """The folder phone-test/auto on the server. It is made with the app if it has to be, or if that is what is tested."""
    server = run.servers[name]
    if with_app and run.checker.exists(server, "auto"):
        raise Unclear("not tested: the folder is there already, so the app cannot make it")
    if not with_app and run.checker.make_auto(name, server, run.app.secrets["password"]):
        return
    if not run.checker.exists(server, "auto"):
        run.app.open_connection(connection(name), server)
        run.app.new_folder("auto")
    if not run.checker.exists(server, "auto"):
        raise StepFailed(f"the app shows the new folder, but {name} does not have it")


def read_file(run, server):
    """Open the server's text file in the app, and compare the text with the server's."""
    d = run.device
    text = run.checker.ssh(f"cat /check/{server.key}/phone-test/{HELLO}", again=True)
    open_text(run, HELLO)
    d.until(lambda screen: any(node.editable and text.strip() in word for node in screen.nodes for word in node.words),
            f"the text of {HELLO}")


def close_file(run):
    run.device.tap("Close")
    run.device.wait("Refresh")


def connections(run):
    d, app = run.device, run.app
    with run.step("S2-start", "The app opens and may read all files"):
        prepare_app(run)
        app.connections()
        for match in {node.label for node in d.look().containing("Delete auto-")}:
            app.delete_connection(match[len("Delete "):])
        run.connected.clear()

    for name in PASSWORD_SERVERS + KEY_SERVERS:
        server = run.servers[name]
        with run.step(f"S2-{name}", f"New connection to {name}: right server key, folder, text file", alone=True) as notes:
            app.restart()
            app.connections()
            add(run, name, picture=lambda: run.picture(f"connections-form-{name}", f"The form for a new {server.kind} connection, before the password"))
            run.picture(f"connections-list-{name}", "The list of saved connections")
            d.back()
            open_first_time(run, name)
            run.picture(f"connections-folder-{name}", f"The folder {server.address} with the text file {HELLO}")
            if name == "sftp":
                notes.append("fingerprint matched known_hosts")
            read_file(run, server)
            run.picture(f"connections-text-{name}", f"The text file {HELLO} in the editor")
            close_file(run)
            run.connected.add(name)

    with run.step("S2-key", "SFTP with an encrypted private key and its passphrase", alone=True):
        from dataclasses import replace
        locked = replace(run.servers["sftp"], sign_in="locked key")
        app.restart()
        app.connections()
        add(run, "key", locked)
        d.back()
        open_first_time(run, "key", locked)
        app.remove_connection(connection("key"))
        d.wait(REMOVED)

    if "sftp" in run.connected:
        with run.step("S2-terminal", "A terminal on the SFTP server runs a command, and ends with exit", alone=True) as notes:
            terminal(run, notes)

    with run.step("S2-restart", "After a force-stop the tabs with servers connect again by themselves", alone=True):
        restart(run)

    with run.step("S2-log", "Nothing about a missing key store in the log", alone=True):
        log = (run.folder / "logcat-connections.log").read_text(errors="replace")
        if "BKS not found" in log:
            raise StepFailed('"BKS not found" is in the log')


def terminal(run, notes):
    d, app, server = run.device, run.app, run.servers["sftp"]
    mark = hashlib.sha256(str(time.time()).encode()).hexdigest()[:12]
    path = f"{server.folder}/auto-terminal.txt"
    if run.checker.exists(server, "auto-terminal.txt"):
        raise Unclear("the file for this check is already on the server")
    app.restart()
    app.tab(1)
    app.open_connection(connection("sftp"), server)
    app.terminal()
    d.type_line(f"echo {mark} > {path}")
    d.pause(3)
    try:
        found = run.checker.ssh(f"cat /check/{server.key}/phone-test/auto-terminal.txt", check=False).strip()
        if found != mark:
            raise StepFailed("the command typed in the terminal did not write its file")
    finally:
        d.type_line(f"rm -f {path}; exit")
        d.pause(3)
    if run.checker.exists(server, "auto-terminal.txt"):
        raise StepFailed("the file is still there after rm in the terminal")
    app.page("Explore")
    notes.append(run.helper("app-processes.sh", "after-exit", "app-only").splitlines()[-1])


def restart(run):
    app = run.app
    servers = [run.servers[name] for name in PASSWORD_SERVERS if name in run.connected][:2]
    if not servers:
        raise Unclear("no connection to try this with")
    app.restart()
    for number, server in enumerate(servers, 1):
        app.tab(number)
        app.open_connection(connection(next(name for name in run.connected if run.servers[name] is server)), server)
    run.phone.force_stop()
    app.start()
    for number, server in enumerate(servers, 1):
        app.tab(number)
        app.at(server.address, 60)
        run.device.wait(HELLO, 60)
        if run.device.last.has("Trust and connect"):
            raise ScreenError("the app asked about the server's key again")


