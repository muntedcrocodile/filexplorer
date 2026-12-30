# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "trouble": a server that does not answer, one that stalls, the form for a connection, and a copy with the screen off."""
import re

from checks import Unclear, leftovers, quote
from phone import SHOWN_WORK, WORK
from steps_connections import add, connection, ensure, server_folder
from steps_transfers import Side, hashes, judge, put
from world import FilesLost, StepFailed

NOBODY = "192.0.2.1"              # an address for examples, where nobody answers
BIG = "stall-src/big.bin"         # 60 MB, on the SFTP server
ENDS = 40                         # seconds in which a cancelled job must end without its server
SLEEP, WAKE = 223, 224            # Android's key codes
MOVING = r"Running · \d+/\d+ items? · (?!0(\.0+)? )[\d.,]+ [kMG]?B of .*"
DARK = 120                        # seconds with the screen off


def dead_server(run):
    app, d, name, other = run.app, run.device, connection("dead"), connection("sftp")

    def tap(row):
        d.seek(f"Edit {row}")
        d.tap(row, which=0)
    with run.step("Q2-dead", "A server that does not answer: Cancel frees its row at once, Retry tries again, and another connection opens meanwhile") as notes:
        app.connections()
        if d.look().has(f"Delete {name}"):
            app.delete_connection(name)
        add(run, "dead", run.servers["sftp"], host=NOBODY, start=False)     # with a start folder the app opens the tab before it connects
        tap(name)
        d.wait("Connecting…", 5)
        start = d.clock()
        d.tap("Cancel")
        d.until(lambda screen: screen.has(f"Edit {name}") and not screen.has("Connecting…"), "the row to be free again", 5)
        notes.append(f"free {d.clock() - start:.1f} s after Cancel")
        tap(name)
        d.wait("Retry", 120)
        said = " / ".join(sorted(node.label for node in d.last.nodes if node.label.startswith(f"{name}: ")))
        notes.append(said)
        run.words("a server that does not answer", said, "trouble-dead")
        d.tap("Retry")
        d.wait("Connecting…", 5)
        tap(other)
        app.at(run.servers["sftp"].address, 30)
        app.connections()
        app.delete_connection(name)
        app.to_files()


def form(run):
    app, d, name = run.app, run.device, connection("sftp")

    def edit():
        d.seek(f"Edit {name}")
        d.tap(f"Edit {name}")
        d.wait("Server address")

    def discard():
        d.back()
        d.wait("Discard changes?")
        d.pause(1)
        d.tap("Discard")
        d.wait("Add")
    with run.step("Q2-back", "Leaving the form for a connection asks only when something was changed"):
        app.connections()
        edit()
        d.back()
        d.until(lambda screen: app.on_connections(screen) or screen.has("Discard changes?"), "the list of connections")
        if d.last.has("Discard changes?"):
            raise StepFailed("the form asks although nothing was changed")
        edit()
        d.fill("Name", "auto-other-name")
        d.back()
        d.wait("Discard changes?")
        d.pause(1)
        d.tap("Keep editing")
        d.gone("Discard changes?")
        if not d.look().containing("auto-other-name"):
            raise StepFailed("Keep editing lost the change")
        discard()
        if not d.look().has(name) or d.last.has("auto-other-name"):
            raise StepFailed("the change that was thrown away is in the list")
    with run.step("Q2-test", "The result of a test goes away when the password is changed after it"):
        edit()
        d.seek("Test connection")
        d.tap("Test connection")
        d.wait("Connection works", 60)
        d.fill("Password", "another-password", secret=True)
        d.seek("Test connection")
        if d.look().containing("Connection works"):
            raise StepFailed("the page still says that the connection works")
        discard()
        app.to_files()


def slow_answer(run):
    app, d, name, server = run.app, run.device, connection("slow"), run.servers["sftp"]
    with run.step("Q2-key", "The question about a server's key can be answered after 90 seconds"):
        app.connections()
        if d.look().has(f"Delete {name}"):
            app.delete_connection(name)
        add(run, "slow", server)
        app.fingerprints = run.checker.fingerprints(server.port)
        d.seek(f"Edit {name}")
        d.tap(name)
        d.wait("Trust and connect", 30)
        d.pause(90)
        app.answer_host_key(server, 10)
        d.until(lambda screen: app.shows(screen, server.address) and not app.on_connections(screen), "the server's folder", 60)
        app.connections()
        app.delete_connection(name)
        app.to_files()


# A server that stalls: the forwarder of this run stands still, and no data moves

def cancel_while_stalled(run, title, notes):
    """Stall, cancel, and see that the job ends before the server comes back. Gives all that the app says about the job."""
    d, app = run.device, run.app
    if d.look().has("Refresh"):
        app.page("Jobs")
    d.until(lambda screen: any(re.fullmatch(MOVING, node.label) for node in screen.nodes), "the first bytes of the copy", 60, look=0.1)
    try:
        run.helper("remote-route-stall.sh", "start")
        d.pause(5)
        start = d.clock()
        d.tap("Cancel", which=0)
        d.until(lambda screen: (line := app.job(screen, title)) and line.startswith(("Cancelled", "Failed", "Completed")), "the cancelled job to end", ENDS)
        notes.append(f"ended {d.clock() - start:.0f} s after Cancel: {app.job(d.last, title)}")
        if d.last.matching(r"Tap for \d+ item results?"):
            d.tap(d.last.matching(r"Tap for \d+ item results?")[0][0], which=0)
            d.pause(1)
        return " / ".join(node.label for node in d.look().nodes)
    finally:
        run.helper("remote-route-stall.sh", "end")


def replace(path):
    return "Replace", False


def stalled(run):
    app, d, phone, sftp = run.app, run.device, run.phone, run.servers["sftp"]
    far = Side(run, 2, "sftp", f"{sftp.address}/auto")
    old = {"big.bin": b"older text, must survive\n"}

    def left(place, tree, folder, said):
        """The app's own files that stayed. Each must be named in what the app says about the job."""
        found = [path for path in leftovers(tree) if path.startswith(folder)]
        if unnamed := [path for path in found if path.rpartition("/")[2] not in said]:
            raise StepFailed(f"{place}: left over, and not named in the job's result: {', '.join(unnamed)}")
        return found

    def start():
        d.until(lambda screen: screen.matching(r'"(.+)" already exists'), "the question about the older file", 60)
        app.answer_conflict(d.last, replace)
    with run.step("P3-down", "Cancel a download from a server that stalls: it ends soon, and the older file is there") as notes:
        put(run, "stall/down", old)
        app.clear_jobs()
        Side(run, 1, "phone", SHOWN_WORK).show("stall/down")
        app.tab(2)
        app.open_connection(connection("sftp"), sftp)
        app.enter(sftp.address, "stall-src")
        app.select(["big.bin"])
        title = app.transfer(["big.bin"], f"{SHOWN_WORK}/stall/down")
        start()
        said = cancel_while_stalled(run, title, notes)
        tree = phone.tree()
        if tree.get("stall/down/big.bin") != hashes(old)["big.bin"]:
            raise FilesLost("the older file on the phone is gone or changed")
        for path in left("phone", tree, "stall/", said):
            notes.append(f"left and named: {path}")
            phone.remove(f"{WORK}/{path}")
        run.world.check("the cancelled download")
    with run.step("P3-up", "Cancel an upload to a server that stalls: it ends soon, and the older file is there") as notes:
        put(run, "stall/start/up", old)
        put(run, "stall/from", {})
        phone.make_big(f"{WORK}/stall/from/big.bin", 60)
        run.world.expected["phone"]["stall/from/big.bin"] = phone.tree()["stall/from/big.bin"]
        run.world.check("the fixtures")
        app.clear_jobs()
        far.show_on_server_root()
        near = Side(run, 1, "phone", SHOWN_WORK)
        near.show("stall/start")
        app.select(["up/"])
        judge(app.finish(app.transfer(["up/"], far.base)), notes)
        run.world.put("sftp", "up", hashes(old))
        run.world.check("the older file on the server")
        app.clear_jobs()
        far.show("up")
        near.show("stall/from")
        app.select(["big.bin"])
        title = app.transfer(["big.bin"], far.address("up"))
        start()
        said = cancel_while_stalled(run, title, notes)
        d.pause(5)
        tree = run.server_tree("sftp")
        if tree.get("up/big.bin") != hashes(old)["big.bin"]:
            raise FilesLost("the older file on the server is gone or changed")
        for path in left("sftp", tree, "up/", said):
            notes.append(f"left and named: {path}")
            run.checker.ssh(f"rm {quote(f'/data/phone-test/auto/{path}')}")
        run.world.check("the cancelled upload")
    with run.step("P3-after", "After the stall a small copy over the same connection works") as notes:
        put(run, "stall/small", {"small.txt": b"small\n"})
        app.clear_jobs()
        far.show("up")
        Side(run, 1, "phone", SHOWN_WORK).show("stall/small")
        app.select(["small.txt"])
        line = app.finish(app.transfer(["small.txt"], far.address("up")), seconds=60)
        run.world.put("sftp", "up", {"small.txt": run.world.expected["phone"]["stall/small/small.txt"]})
        run.world.check("the small copy")
        judge(line, notes)


# The screen off

def wake_locks(run):
    """Android's list of what keeps the phone awake, only the lines of this app."""
    found = re.search(r"\b(?:userId|appId|uid)=(\d+)", run.phone.shell(f"dumpsys package {run.phone.package}", check=False))
    if not found:
        raise Unclear("the phone does not tell the app's number")
    # Android's grep does not know \b.
    lines = run.phone.shell(f"dumpsys power | grep -E 'WAKE_LOCK.*uid={found[1]}([^0-9]|$)'", check=False).splitlines()
    if wrong := [line for line in lines if line.startswith("grep:")]:
        raise Unclear(f"the phone cannot search its list: {wrong[0]}")
    return [line.strip() for line in lines if line.strip()]


def dark(run):
    app, d, phone = run.app, run.device, run.phone
    far = Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto")
    names = ["dark1.bin", "dark2.bin"]

    def moved(line):
        found = re.search(r"· ([\d.,]+) ([kMG]?)B of", line or "")
        return float(found[1].replace(",", "")) * {"": 1e-6, "k": 1e-3, "M": 1, "G": 1e3}[found[2]] if found else 0.0
    with run.step("D7", f"A copy to a server goes on for {DARK} s with the screen off, and afterwards nothing keeps the phone awake") as notes:
        put(run, "dark", {})
        for name in names:
            phone.make_big(f"{WORK}/dark/{name}", 300)
            run.world.expected["phone"][f"dark/{name}"] = phone.tree()[f"dark/{name}"]
        run.world.check("the fixtures")
        app.clear_jobs()
        far.show_on_server_root()
        Side(run, 1, "phone", SHOWN_WORK).show("dark")
        app.select(names)
        title = app.transfer(names, far.base)
        app.page("Jobs")
        before = app.until_status(title, "Running")
        phone.key(SLEEP)
        try:
            d.pause(3)
            if "Awake" in phone.shell("dumpsys power | grep mWakefulness=", check=False):
                raise Unclear("the screen did not go off")
            d.pause(DARK)
        finally:
            phone.key(WAKE)
            phone.shell("wm dismiss-keyguard", check=False)
            d.pause(2)
        now = d.until(lambda screen: app.job(screen, title), "the job after the screen came back", 20)
        notes.append(f"before: {before}; after {DARK} s: {now}")
        if not now.startswith(("Completed", "Running")) or moved(now) - moved(before) < 5:
            raise StepFailed(f"the copy did not go on with the screen off: {now}")
        line = app.finish(title, seconds=1800)
        for name in names:
            run.world.expected["sftp"][name] = run.world.expected["phone"][f"dark/{name}"]
        run.world.check("the copy with the screen off")
        judge(line, notes)
        d.pause(5)
        if kept := wake_locks(run):
            raise StepFailed(f"the app still keeps the phone awake: {'; '.join(kept)}")


def awake(run):
    app, phone = run.app, run.phone
    far = Side(run, 2, "sftp", f"{run.servers['sftp'].address}/auto")
    with run.step("D7-awake", "The app keeps the phone awake during a copy, and no longer than that") as notes:
        put(run, "awake", {})
        phone.make_big(f"{WORK}/awake/awake.bin", 20)
        run.world.expected["phone"]["awake/awake.bin"] = phone.tree()["awake/awake.bin"]
        run.world.check("the fixtures")
        app.clear_jobs()
        far.show_on_server_root()
        Side(run, 1, "phone", SHOWN_WORK).show("awake")
        app.select(["awake.bin"])
        title = app.transfer(["awake.bin"], far.base)
        app.page("Jobs")
        app.until_status(title, "Running")
        during = wake_locks(run)
        still = app.job(run.device.look(), title)
        line = app.finish(title)
        run.world.expected["sftp"]["awake.bin"] = run.world.expected["phone"]["awake/awake.bin"]
        run.world.check("the copy")
        judge(line, notes)
        if not still.startswith("Running"):
            raise Unclear("the copy was over before the phone was asked")
        if not during:
            raise StepFailed("nothing kept the phone awake during the copy")
        run.device.pause(5)
        if kept := wake_locks(run):
            raise StepFailed(f"the app still keeps the phone awake: {'; '.join(kept)}")
        notes.append(f"during the copy: {'; '.join(during)}")


def trouble(run):
    with run.step("Q2-start", "A connection, and a folder on the server"):
        ensure(run, "sftp")
        run.phone.make_folder(WORK)
        run.app.tab(2)
        server_folder(run, "sftp")
        run.watch("sftp")
    parts = {dead_server: ["Q2-dead"], form: ["Q2-back", "Q2-test"], slow_answer: ["Q2-key"], stalled: ["P3-*"], dark: ["D7"], awake: ["D7-awake"]}
    for part, steps in parts.items():
        run.part(lambda part=part: part(run), *steps)
