# SPDX-License-Identifier: AGPL-3.0-or-later
"""The phone over adb. Everything that must never happen to the phone is refused here."""
import io
import re
import subprocess
import tarfile
import time

from checks import Unclear, parse_tree, quote, tree_command

FIXTURES = "/sdcard/FileXplorerFixtures"
WORK = f"{FIXTURES}/test-work/auto"          # the only folder the runner writes in
SHOWN_WORK = WORK.replace("/sdcard", "/storage/emulated/0", 1)   # as the app shows it

ALLOWED = {"shell", "get-state", "pull"}   # so no kill-server, reconnect, root, reboot, install or uninstall
FORBIDDEN = re.compile(
    r"\b(reboot|uninstall|svc|setprop|killall|pkill|wipe|mkfs)\b|\bpm\s+(clear|disable|hide|suspend)|"
    r"\bcmd\s+package\s+(clear|uninstall)|filexplorer-backup")
SETTINGS = ("font_scale", "accelerometer_rotation", "user_rotation")   # the only ones it may change; see settings.py
CHANGES_SETTING = re.compile(r"\bsettings\s+(?!get\b|list\b)(?!(put|delete)\s+system\s+(" + "|".join(SETTINGS) + r")\b)|"
                             r"\bwm\s+(?!density(\s+(\d{3}|reset))?\s*$|dismiss-keyguard\s*$)")


class Refused(Exception):
    """The runner tried something it must never do."""


def check_command(args):
    if not args or args[0] not in ALLOWED:
        raise Refused(f"adb {args[0] if args else ''}")
    if match := FORBIDDEN.search(" ".join(args)) or CHANGES_SETTING.search(" ".join(args)):
        raise Refused(f"{match[0]!r} in an adb command")
    if args[0] == "pull" and (len(args) != 3 or not is_work(args[1])):
        raise Refused("fetching a file that is not in the work folder")


def is_work(path):
    return (path == WORK or path.startswith(WORK + "/")) and ".." not in path.split("/")


def check_write(path):
    if not is_work(path):
        raise Refused(f"writing to {path}")
    return path


class Phone:
    def __init__(self, serial, package, pause=time.sleep):
        self.serial, self.package, self.pause = serial, package, pause

    def adb(self, *args, stdin=None, timeout=60):
        check_command(args)
        try:
            done = subprocess.run(["adb", "-s", self.serial, *args], input=stdin if stdin is not None else b"",
                                  capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise Unclear(f"adb did not answer in {timeout} s") from None
        return done.returncode, (done.stdout + done.stderr).decode("utf-8", "replace").replace("\r\n", "\n")

    def shell(self, command, timeout=60, check=True, stdin=None):
        code, output = self.adb("shell", "-T", command, timeout=timeout, stdin=stdin)
        if check and code:
            raise Unclear(f"the phone answered {code}: {output.strip()[-300:]}")
        return output

    def check_ready(self):
        code, output = self.adb("get-state")
        if code or output.strip() != "device":
            raise Unclear("the phone is not ready")

    # Files

    def exists(self, path):
        answer = self.shell(f"if [ -e {quote(path)} ]; then echo yes; else echo no; fi").strip()
        if answer not in ("yes", "no"):
            raise Unclear("cannot tell whether a file exists")
        return answer == "yes"

    def tree(self, path=WORK, timeout=300, apart=None):
        return parse_tree(self.shell(tree_command(path, apart), timeout=timeout, check=False))

    def make_folder(self, path):
        self.shell(f"mkdir -p {quote(check_write(path))}")

    def put(self, path, files, when=1_600_000_000):
        """Write [files], a dict from a relative path to bytes, or to None for a folder. Dates are in the past."""
        self.make_folder(path)
        if not files:
            return                # Android's tar refuses an empty archive
        packed = io.BytesIO()
        with tarfile.open(fileobj=packed, mode="w", format=tarfile.GNU_FORMAT) as tar:
            for i, (name, data) in enumerate(sorted(files.items())):
                info = tarfile.TarInfo(name)
                info.mtime, info.mode = when + 60 * i, 0o755 if data is None else 0o644
                if data is None:
                    info.type = tarfile.DIRTYPE
                else:
                    info.size = len(data)
                tar.addfile(info, None if data is None else io.BytesIO(data))
        self.shell(f"tar -xf - -C {quote(path)}", stdin=packed.getvalue(), timeout=300)

    def make_big(self, path, megabytes):
        # `head` writes 4 kB at a time, and needed more than a second for each MB on a phone.
        self.shell(f"dd if=/dev/urandom of={quote(check_write(path))} bs=262144 count={megabytes * 4} 2>/dev/null", timeout=900)

    def fetch(self, path, file):
        """Copy one file of the work folder off the phone."""
        code, output = self.adb("pull", check_write(path), str(file), timeout=900)
        if code:
            raise Unclear(f"cannot fetch {path}: {output.strip()[-300:]}")

    def remove(self, path):
        self.shell(f"rm -rf {quote(check_write(path))}", timeout=120)

    # The app

    def force_stop(self):
        self.shell(f"am force-stop {self.package}")
        self.pause(5)

    def running(self):
        return bool(self.shell(f"pidof {self.package}", check=False).strip())

    def keyboard_shown(self):
        return "mInputShown=true" in self.shell("dumpsys input_method", check=False)

    def key(self, code):
        self.shell(f"input keyevent {int(code)}")

    def instrument(self, timeout=1500):
        return self.shell(f"am instrument -w -r {self.package}.test/androidx.test.runner.AndroidJUnitRunner",
                          timeout=timeout, check=False)
