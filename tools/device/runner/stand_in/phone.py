# SPDX-License-Identifier: AGPL-3.0-or-later
"""The stand-in for Android: what adb answers, the pages that are not the app's, notifications, a restart, and another version of the app."""
import hashlib
import json
import os
import re
import shlex
import subprocess
import urllib.parse
from pathlib import Path

import steps_large
from checks import in_sh
from stand_in.settings import LIMIT
from stand_in.shells import OLD_LIST
from painted import picture
from steps_idle_dark import CLOCKS
from steps_restore import home_command
from stand_in.places import LOCAL, PACKAGE, STORAGE, TREE

OTHERS = ("Private diary", "Somebody's bank")      # other apps, which no kept file may name
WORK = "FileXplorerFixtures/test-work"
STAT = "stat -c '%z|%n' *"
TESTS = (("MinifiedCryptoTest", "cryptoProviderStarts"), ("MinifiedSmokeTest", "listOpenSearchAndStartShell"), ("MinifiedSmokeTest", "fixedPatternsCompileOnAndroid"))
FILES, COPIED, FOLDER = 400, 50, "test-home"          # of the backup: the files of its paused job, how many are copied, and a folder in the terminal's home


def quick_tree(command):
    """The same answer as the command of checks.tree_command, without a new process. None for other commands."""
    found = re.match(r"cd '([^']*)' && find \.(?: -path '\./([^']*)' -prune -o)? -type f -exec sha256sum", command)
    if not found:
        return None
    folder, lines = Path(found[1]), []
    if not folder.is_dir():
        return "\nEND 1\n"
    for path in folder.rglob("*"):
        name = path.relative_to(folder)
        if found[2] and Path(found[2]) in (name, *name.parents):
            continue
        if path.is_symlink() or not (path.is_dir() or path.is_file()):
            lines.append(f"o ./{name}")
        else:
            lines.append(f"d ./{name}" if path.is_dir() else f"{hashlib.sha256(path.read_bytes()).hexdigest()}  ./{name}")
    return "\n".join([*lines, "", "END 0", ""])


class AndroidPages:
    def begin(self):
        self.system = {"font_scale": "1.0", "accelerometer_rotation": "1", "user_rotation": "null"}
        self.boot, self.old_access, self.unasked, self.escaped = 1, True, True, False         # [old_access]: the page for all-files access is still open, from an app that is gone; [unasked]: Android will ask about notifications
        self.dark, self.off_at, self.slept, self.woke = False, 0.0, 0.0, 0.0
        self.fresh = self.brought = False                # a new installation without data; the backup is unpacked and waits for the next start
        self.starts, self.spent, self.drawer_up = 0, 0, False

    def end_app(self):
        """What the app finds at its next start."""
        if self.brought:
            self.brought = self.fresh = False
            self.unpack_backup()
        self.starts += 1
        self.happens("start", self.starts)

    @property
    def big(self):
        return self.system["font_scale"] == "2.0"

    @property
    def wide(self):
        return self.system["user_rotation"] == "1"

    # Pages that are not the app's

    def over_access(self):
        on = lambda: None if self.old_access else self.trusted.symmetric_difference_update({"access"})
        self.node("Allow access to manage all files", on, kind="switch", checked="access" in self.trusted)

    def pick(self, what):
        self.picking, self.over = (what, None), "picker"

    def over_picker(self):
        what, folder = self.picking
        if folder is None:
            return self.node("Show roots", lambda: setattr(self, "picking", (what, "roots")))
        if folder == "roots":
            return self.node("Test Phone", lambda: setattr(self, "picking", (what, self.root / "sdcard")))
        for path in sorted(folder.iterdir()):
            self.node(path.name, lambda path=path: self.picked(what, path))
        return self.node("Use this folder", lambda: setattr(self, "over", "grant")) if what == "tree" else None

    def picked(self, what, path):
        if path.is_dir():
            self.picking = what, path
        elif what != "tree":
            self.text[what], self.over = path.read_text(), None

    def over_grant(self):
        def granted():
            path = str(self.picking[1].relative_to(self.root / "sdcard"))
            self.grants.append(path)
            self.over, self.page, where = None, "Explore", STORAGE + urllib.parse.quote(path, safe="")
            self.show()
            self.move_to(f"{TREE}{where}/document/{where}")
        self.node("Allow", granted)

    def over_details(self):
        """The app's page in Android's settings."""
        def force():
            if not self.bad("Force stop does nothing"):
                self.stop()
            self.over, self.sure = "details", False
        if self.sure:
            self.ask("Force stop?", "Cancel", {"OK": force})
        else:
            self.ask("FileXplorer", "Open", {"Force stop": lambda: setattr(self, "sure", True)})

    def over_home(self):
        for number, name in enumerate((OTHERS[0], "FileXplorer", OTHERS[1]) if self.drawer_up else OTHERS):
            self.node(name, x=80 * number, y=40, width=80)

    def other_apps(self, title, name):
        shown = name if "Share" in title and self.bad("the title of Share has the hidden character") else self.visible(name)
        self.over, self.outside = "apps", title.format(shown)

    def over_apps(self):
        self.ask(self.outside, "Gallery")

    def photo(self):
        return picture("017", (20, 90, 140)) if self.over in ("home", "apps") else b"picture"

    def draw_notify(self):
        self.ask("Allow FileXplorer to send you notifications?", {"Allow": lambda: (setattr(self, "unasked", False), self.show()), "Don't allow": self.show})

    # Notifications

    def notices(self):
        return ([job["title"] for job in self.jobs if job["title"].startswith("Create") and job["status"] == "Running"]
                + ["File job needs your choice"] * any(job["question"] for job in self.jobs) + ["End local shells"] * (self.sleeping is not None))

    def notification_tapped(self):
        self.over, self.drawer_up, self.page = "home" if self.bad("the notification opens nothing") else None, False, "Jobs"

    def over_shade(self):
        """Above the notification, with the notification folded, or open."""
        self.node("Another notification" if self.shade == "above" else "1 terminal session running")
        if self.shade == "open":
            self.node("End local shells", self.end_shells)

    def end_shells(self):
        if self.bad("End local shells does nothing"):
            return
        number, self.sleeping = self.sleeping, None
        for shell in self.shells.values():
            if not shell.far:
                shell.ended = "closed"
        if self.bad("the app asks about a shell that has ended"):
            self.exited.add(number)

    # adb

    def shell(self, command, stdin=None):
        """(the exit code, the output). What no method here answers really runs, on the stand-in's folders."""
        for start, answer in self.ANSWERS:
            if command.startswith(start) and (said := answer(self, command) if callable(answer) else answer) is not None:
                if (found := self.change("told")) and found[0] in command and (other := re.sub(found[1], found[2], said, flags=re.S)) != said:
                    self.used.add(self.fault)
                    said = other
                return 0, said
        if command.startswith("pidof"):
            return (0, f"{self.pid}\n") if self.running else (1, "")
        command = re.sub(r"(?<![\w/])/sdcard", str(self.root / "sdcard"), command)
        if self.fault and (tree := quick_tree(command)):
            return 0, tree
        done = subprocess.run(["sh", "-c", command], input=stdin or b"", capture_output=True, check=False)
        said = (done.stdout + done.stderr).decode()
        return done.returncode, self.with_later_times(command, said) if command.endswith(STAT) else said

    def adb_force_stop(self, command):
        if command.endswith("com.android.settings"):
            self.old_access = False
        else:
            self.stop()
        return ""

    def adb_density(self, command):
        if command == "wm density":
            return "Physical density: 560\n" + (f"Override density: {self.density}\n" if self.density else "")
        number = command.split()[-1]
        if number != "reset" or not self.bad("the screen density is not put back"):
            self.density = None if number == "reset" else int(number)
        return ""

    def adb_settings(self, command):
        verb, _, name, *value = shlex.split(command)[1:]
        if verb == "get":
            return self.system[name] + "\n"
        if not (name == "font_scale" and value == ["1.0"] and self.bad("the font stays large")):
            self.system[name] = value[0] if verb == "put" else "null"
        return ""

    def adb_displays(self, _):
        """A copy of the screen for a viewer comes first here. It is no part of the phone."""
        own = "3200x1440" if self.wide else "1440x3200"
        return "".join(f"  Display: mDisplayId={number}\n    init={size} 560dpi cur={size} app={size}\n" for number, size in ((7, "622x1280"), (0, own)))

    def adb_memory(self, _):
        total = 790_000 if self.as_grid and self.flings > 10 and self.bad("the grid needs too much memory") else 100_000 + min(self.flings, 50) * 1000
        return f"   Native Heap    {total // 2}    1    1\n        TOTAL   {total}  1 1\n App Summary\n           TOTAL PSS:   {total}   TOTAL RSS:   1\n"

    def adb_tests(self, _):
        lines = []
        for group, test in TESTS:
            for status in (1, 0):
                lines += [f"INSTRUMENTATION_STATUS: class=x.{group}", f"INSTRUMENTATION_STATUS: numtests={len(TESTS)}", f"INSTRUMENTATION_STATUS: test={test}", f"INSTRUMENTATION_STATUS_CODE: {status}"]
        return "\n".join([*lines, "INSTRUMENTATION_CODE: -1", ""])

    def adb_app_page(self, command):
        if command.startswith("am start -a android.settings.APPLICATION_DETAILS_SETTINGS "):
            self.over, self.sure = "details", False
        return "" if self.over == "details" or command in steps_large.OTHERS else None

    def adb_home(self, _):
        self.over, self.drawer_up = "home", False
        return ""

    def adb_shortcut(self, command):
        keys = command.split()[2:]
        if keys == ["113", "59", "50"]:
            self.typed += self.clip
            return ""
        if keys[:2] != ["113", "59"]:
            return ""
        number = int(keys[2]) - 8
        if self.page == "Terminal" and self.bad("a shortcut writes into the terminal"):
            self.typed += "x"
        if number == 0:
            self.show("drawer")
        else:
            self.page = ("Explore", "Terminal", "Jobs", "Settings")[number - 1 if not self.bad("a shortcut opens another page") else 3]
        return ""

    def adb_key(self, command):
        key = command.split()[-1]
        if key == "19":
            self.offered = self.commands[-1] if self.commands else None
        elif key == "62":
            self.typed += " "
        elif key in ("223", "224"):
            self.screen(key == "223")
        return ""

    def adb_swipe(self, command):
        _, y, _, to_y = map(int, command.split()[2:6])
        if self.over == "shade" and not self.bad("do-not-disturb hides the notification"):
            self.shade = "folded" if self.shade == "above" else "open" if to_y > y else self.shade
        return ""

    def adb_shade(self, command):
        if self.sleeping is not None or self.over == "shade":
            self.over, self.shade = ("shade", "above") if "expand" in command else (None, None)
        return ""

    def adb_notices(self, command):
        if "mIntercept" in command:
            return "mIntercept=true\n"
        text = command.rpartition("-F ")[2].strip("'")
        return f"{sum(text in each for each in self.notices())}\n"

    def adb_wake_lock(self, command):
        if "\\b" in command:
            return "grep: bad regex: trailing backslash (\\)\n"
        held = not self.bad("a copy without a wake lock") if any(job["status"] == "Running" for job in self.jobs) else self.bad("a wake lock stays")
        return "  PARTIAL_WAKE_LOCK              'FileXplorer:jobs' ACQ=-1s231ms (uid=10001 pid=1)\n" if held else ""

    def adb_apk(self, _):
        (self.root / "sdcard" / WORK / "auto/grid/types/app.apk").write_bytes(b"apk")
        return ""

    def adb_backup_seen(self, command):
        """The command waits until the older version of a file is aside."""
        folder = self.real(LOCAL + command.split("'")[1].removeprefix("/sdcard")) if "for each in .fx-backup-*; do [ -e" in command else None
        for _ in range(400) if folder else ():
            self.tick()
            if any(folder.glob(".fx-backup-*")):
                return "".join(f"{path.stat().st_size}|./{path.name}\n" for path in folder.iterdir())
        return "over\n" if folder else None

    def adb_room(self, _):
        self.looks_at_room += 1
        self.happens(f"look {self.looks_at_room} at the room")
        return f"Filesystem 1K-blocks Used Available Use% Mounted on\n/dev/fuse 999999999 1 {self.room * 1024 * 1024} 1% /storage/emulated\n"

    def adb_times(self, command):
        return f"{self.pid} (d.e filexplorer) S {' '.join(['1'] * 10)} {int(self.clock() * (90 if self.spent else 2))} 0 0 0\n" if command.endswith("/stat") else None

    def adb_clocks(self, _):
        now, gone = self.clock(), self.clock() - self.off_at
        slept, woke = self.slept + (gone / 2 if self.dark else 0), self.woke
        if gone > 30:
            if self.bad("the phone does not answer in the dark"):
                return "error"
            if self.bad("the screen comes on in the dark"):
                woke = now - slept - 5
            if self.bad("the screen is off too briefly"):
                now -= 20
        return f"{now:.2f} 1.00\n  mWakefulness={'Asleep' if self.dark else 'Awake'}\n  mLastWakeTime={int(woke * 1000)} ({int((now - slept - woke) * 1000)} ms ago)\n"

    ANSWERS = (
        ("am force-stop", adb_force_stop), ("am instrument", adb_tests), ("am start", adb_app_page), ("wm density", adb_density), ("wm dismiss-keyguard", ""), ("settings ", adb_settings),
        ("getprop", "Test Phone"), ("pm list packages", f"package:{PACKAGE}"), ("uname -r", "6.1\n"), ("dumpsys input_method", "mInputShown=false"), ("ps -A -o ARGS", lambda app, _: f"{int(app.sleeping is not None)}\n"),
        ("ps -A", "PID NAME\n1 init"), ("dumpsys input", "".join(f"  MotionEvent(deviceId=1, action={action}, x), age={age}ms\n" for action, age in (("DOWN", 190), ("UP", 150), ("DOWN", 90), ("UP", 50)))),
        ("dumpsys window displays", adb_displays), ("dumpsys window | grep mCurrentFocus", lambda app, _: f"mCurrentFocus=Window{{1 u0 {'NotificationShade' if app.over == 'shade' and app.shade != 'open' else 'app'}}}"),
        ("dumpsys meminfo", adb_memory), ("dumpsys gfxinfo", "Total frames rendered: 100\nJanky frames: 3 (3.00%)\n50th percentile: 9ms\n90th percentile: 12ms\n99th percentile: 40ms\n"),
        ("dumpsys package", lambda app, _: f"    userId=10001\n    versionName={app.version[0]}\n    versionCode=1 minSdk=26 targetSdk=36\n"), ("dumpsys notification", adb_notices), ("cmd statusbar", adb_shade),
        ("dumpsys power | grep mWakefulness", lambda app, _: f"  mWakefulness={'Asleep' if app.dark else 'Awake'}\n"), ("dumpsys power | grep -E", adb_wake_lock), (CLOCKS, adb_clocks),
        ("input keyevent 3", lambda app, command: app.adb_home(command) if command == "input keyevent 3" else None), ("input keyevent", adb_key), ("input keycombination", adb_shortcut), ("input swipe", adb_swipe), ("input", ""),
        ("ip -4", "30: wlan0    inet 192.0.2.20/24 brd 192.0.2.255 scope global wlan0\n"), ("appops get", lambda app, _: f"MANAGE_EXTERNAL_STORAGE: {'allow' if 'access' in app.trusted else 'default'}\n"),
        ("cat /proc/net/dev", lambda app, _: f"Inter-| Receive\n face |bytes\n    lo: {app.received} 1 0 0\n wlan0: 5 1 0\n"), ("cat /proc/sys/kernel/random/boot_id", lambda app, _: f"boot-{app.boot}\n"), ("cat /proc/", adb_times),
        ("stat -c %d /storage/emulated/0", lambda app, _: "113\n" if app.boot == 1 or app.bad("the number of the storage stays") else "108\n"), ("df -k", adb_room),
        ("grep -E 'MemTotal", "MemTotal: 8000000 kB\nMemAvailable: 3000000 kB\n90\n"), ('cp "$(pm path', adb_apk), ("", adb_backup_seen))

    def with_later_times(self, command, said):
        """The change times of files, some of them as they are after a restart of the phone."""
        folder, late = command.partition(" && ")[0].rpartition("/")[2].rstrip("'"), set(self.late_paths)
        if folder == "upload" and self.boot > 1 and self.running:
            job = next(each for each in self.jobs if self.reads(each) == folder)
            if job["plan"] and self.bad("the media scan comes while the job runs") and job["done"] > 30:
                late |= {f"{folder}/{name}" for name, _ in job["noted"]}
        lines = []
        for line in said.splitlines():
            time, _, name = line.partition("|")
            if f"{folder}/{name}" in late:
                time = re.sub(r"\.(\d{3})", lambda found: f".{(int(found[1]) + 10) % 1000:03}", time)
            lines.append(f"{time}|{name}")
        return "\n".join(lines) + "\n"

    # The dark

    def screen(self, off):
        if off:
            self.off_at = self.clock()
        elif self.dark:
            self.slept += (self.clock() - self.off_at) / 2
            self.woke = self.clock() - self.slept
            if self.top == ("new",) and self.text["Name"] == "idle-dark":
                self.happens("the dark ends")
        self.dark = off

    # Another version, and a restart

    def update(self):
        """A newer version is installed over this one."""
        self.stop()
        self.starts = 0
        self.version, self.old = ("1.0.0", "1000000"), False
        self.happens("update")

    def restart_phone(self):
        self.stop()
        self.boot += not self.bad("nobody restarts the phone")
        for job in self.jobs:
            self.over_restart(job)
        self.happens("restart")

    def newer(self):
        """The newer version is installed over an older one that left jobs."""
        self.stop()
        self.installed = "again" if self.bad("the update removes the app's data") else self.installed
        self.apk = "0" if self.bad("nobody installs the newer version") else "1"
        for job in self.jobs:
            self.over_update(job)
        if not self.bad("the phone is not restarted after the update"):
            self.restart_phone()

    # The backup

    def install(self, note):
        """A new installation, the files of the paused job, and the file that tells what the backup holds."""
        self.fresh = True
        base = self.root / "sdcard" / WORK
        for number in range(FILES):
            for folder in ("seed-src", "seed-dst/seed-src")[:2 if number < COPIED else 1]:
                (base / folder).mkdir(parents=True, exist_ok=True)
                (base / folder / f"f{number:03}.txt").write_text(f"{number}\n")
        sha = lambda data: hashlib.sha256(data).hexdigest()
        note.write_text(json.dumps({
            "tabs": 12, "bookmarks": ["test bookmark"], "view": {"UTC": True, "Show hidden entries (names starting with .)": True}, "time format": "%H.%M", "presets": ["test preset"],
            "edit limit": 23, "connections": ["one", "two", "three"], "host keys": ["one", "two"], "draft characters": 42, "finished jobs": 8,
            "paused": {"done": COPIED + 1, "total": FILES + 1}, "home folder": FOLDER,
            "home": {"run.sh": ["700", "file", 1_000_000_000, sha(b"echo\n")], "sub": ["700", "folder", None, None],
                     "sub/a b.txt": ["600", "file", 1_000_000_000, sha(b"text\n")], "link": ["777", "link", None, "run.sh"]}}))

    def unpack_backup(self):
        """What the app has when it starts after the restore."""
        self.tabs, self.bookmarks, self.presets = [f"{LOCAL}/{WORK}"] * 12, {LOCAL: "test bookmark"}, {"test preset": False}
        self.utc = self.hidden = True
        self.text.update({"strftime format": "%H.%M", LIMIT: "23"})
        self.connections, self.drafts = {name: ("sftp", False) for name in ("one", "two", "three")}, {"draft.txt": "x" * 42}
        self.trusted |= {"one", "two"}
        paused = self.start_job("Copy", ["seed-src"], f"{LOCAL}/{WORK}/seed-dst")
        paused.update(status="Paused", plan=paused["plan"][COPIED + 1:], done=COPIED + 1, results=[("Done", f"f{number:03}.txt", None) for number in range(COPIED)])
        self.tabs = [LOCAL] * 12
        for number in range(8):
            self.new_job("Copy", f'Copy "file{number}.txt" → {LOCAL}/x', source=f"{LOCAL}/x", status="Completed", plan=[], done=1)
        self.jobs.sort(key=lambda job: job["status"] != "Paused")
        home = self.home / FOLDER
        (home / "sub").mkdir(parents=True)
        for path, text, mode in (("run.sh", "echo\n", 0o700), ("sub/a b.txt", "text\n", 0o600)):
            (home / path).write_text(text)
            (home / path).chmod(mode)
            os.utime(home / path, (1_000_000_000, 1_000_000_000))
        (home / "sub").chmod(0o700)
        (home / "link").symlink_to("run.sh")
        self.happens("restored", home, paused)
        if self.fault == OLD_LIST:
            work = f"/sdcard/{WORK}/auto"
            self.run_line(in_sh(f"mkdir -p {work}; {home_command(FOLDER)} > {work}/home.txt; echo 0 > {work}/home-done.txt"))
