#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Play the phone tests, and write one results page. See README.md.

Run it only while you have the phone to yourself. It never takes a phone that somebody else uses.
"""
import argparse
import contextlib
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from app import App                                      # noqa: E402
from checks import Unclear                               # noqa: E402
from frame import Run, SectionOver, ServersGone, installed_apk  # noqa: E402
from phone import SETTINGS, WORK, Phone, Refused         # noqa: E402
from report import FAIL, PASS, SKIPPED, UNCLEAR, Report, write_whole  # noqa: E402
from screen import Device, ScreenError                   # noqa: E402
from servers import Checker, servers                     # noqa: E402
from datacopy import data_copy                          # noqa: E402
from settings import write as write_setting              # noqa: E402
from steps_answers import answers                        # noqa: E402
from steps_archives import archives                      # noqa: E402
from steps_connections import OTHER_APP, connections, prepare_app, tests  # noqa: E402
from steps_dav_folders import dav_folders                # noqa: E402
from steps_dialogs import dialogs                       # noqa: E402
from steps_find import find                              # noqa: E402
from steps_folders import folders, give_access           # noqa: E402
from steps_idle import idle                              # noqa: E402
from steps_idle_dark import idle_dark                    # noqa: E402
from steps_large import large                            # noqa: E402
from steps_lan import finish_lan, lan, read_target       # noqa: E402
from steps_paste import paste                            # noqa: E402
from steps_pages import pages                            # noqa: E402
from steps_release import BEFORE_FILES, release, update_after, update_before  # noqa: E402
from steps_restore import bring_back, read_expected      # noqa: E402
from steps_servers import between, cleanup, servers as other_servers    # noqa: E402
from steps_thumbnails import thumbnails                 # noqa: E402
from steps_cut_off import cut_off                        # noqa: E402
from steps_transfers import transfers                    # noqa: E402
from steps_grid import grid                              # noqa: E402
from steps_grid_servers import grid_servers              # noqa: E402
from steps_linux import linux                            # noqa: E402
from steps_look import look                              # noqa: E402
from steps_restart import RESTART_FILES, restart_after, restart_before, restart_last, resume_at_once  # noqa: E402
from steps_unfinished import UNFINISHED_FILES, unfinished_after, unfinished_before  # noqa: E402
from steps_smoke import smoke                            # noqa: E402
from steps_terminal import terminal                      # noqa: E402
from steps_trouble import trouble                        # noqa: E402
from steps_zip_repeats import zip_repeats                # noqa: E402
from world import FilesLost, StepFailed                  # noqa: E402

# Name: (function, what it covers, needs the servers, needs the app prepared)
SECTIONS = {
    "tests": (tests, "the app's own test package", False, False),
    "connections": (connections, "one connection to each server, terminal, restart", True, False),
    "transfers": (transfers, "copy, move, replace, pause, force-stop, resume, delete", True, True),
    "cut-off": (cut_off, "a Replace on SFTP, SMB and WebDAV that a lost connection or a force-stop cuts off in each phase", True, True),
    "paste": (paste, "files that change between Copy or Cut and Paste, options for one paste, and document folders", True, True),
    "archives": (archives, "copy out of archives, extract and create, on the phone and three servers", True, True),
    "zip-repeats": (zip_repeats, "one small ZIP extracted 20 times on the phone, each time quickly", True, True),
    "servers": (other_servers, "SFTPGo, rclone, links, hidden direction character", True, True),
    "dialogs": (dialogs, "every part of the questions with text at twice its size, upright and on its side", True, True),
    "find": (find, "Find and Replace in the editor, and the search for files", True, True),
    "thumbnails": (thumbnails, "broken pictures on three servers, and the memory that 10,000 files need", True, True),
    "idle": (idle, "changes on WebDAV about 6 and 9 seconds after the last request", True, True),
    "idle-dark": (idle_dark, "a new folder on WebDAV after the screen was off for a minute", True, True),
    "dav-folders": (dav_folders, "folders inside folders on WebDAV, deleted at the first try, five times", True, True),
    "answers": (answers, "double taps on questions, unsaved text, and a file that changed elsewhere", True, True),
    "pages": (pages, "Jobs, Settings, tabs, notifications, shortcuts, licences, and the list with large text", True, True),
    "folders": (folders, "folders that cannot be listed, error texts, and files that Android hides", True, True),
    "trouble": (trouble, "a dead and a stalled server, the form for a connection, and a copy with the screen off", True, True),
    "terminal": (terminal, "the shells on the phone and over SSH: output, turning, cd, hostile output, exit", True, True),
    "linux": (linux, "fish and the Linux system in the local terminal: history, apk, Remove, clipboard, ending shells from the notification", True, True),
    "grid": (grid, "tiles, their sizes, thumbnails, selecting and moving around, with files on the phone", True, True),
    "grid-servers": (grid_servers, "thumbnails from servers: they wait for copies, never ask, and go with their connection", True, True),
    "look": (look, "pictures that only eyes can judge: line numbers, the pages of Open with and Share, the icon", True, True),
    "datacopy": (data_copy, "a full copy of the app's own data, which must exist before the app is uninstalled", False, False),
    "update-before": (update_before, "fill a fresh installation of the older release with things to keep", True, True),
    "update-after": (update_after, "after the newer release was installed over it: everything is still there", True, False),
    "restart-before": (restart_before, "three copies and a move of 100 files each, paused, before somebody restarts the phone", True, True),
    "restart-last": (restart_last, "the last thing before that restart: a large Replace runs, and the runner says when to restart", False, False),
    "restart-after": (restart_after, "after the restart: Resume finishes all four jobs, although change times differ", True, False),
    "unfinished-before": (unfinished_before, "on an older version: a paused copy, and a Replace on a server that is cut off and left", True, True),
    "unfinished-after": (unfinished_after, "after the newer version was installed over it: both jobs come to their end, and no file is lost", True, False),
    "large": (large, "archives with 10,000 files, and with more than 8 GiB of contents: open, extract, cancel, memory", True, True),
    "release": (release, "the release build itself: identity, About, terminal, transfers, archives, grid", True, True),
    "smoke": (smoke, "a short test of the release build right after a fresh installation, in about 46 minutes", True, False),
    "restore": (bring_back, "bring the app's data back from a backup, by the written steps, and compare it", False, False),
    "lan": (lan, "one connection to one server in the local network", False, True),
}
QUIET = ("restore", "lan")     # no picture is taken and no screen is kept
# After somebody did something in between: (the section before, the files of its evidence that the second one needs)
PAIRS = {"restart-last": ("restart-before", RESTART_FILES), "update-after": ("update-before", BEFORE_FILES), "restart-after": ("restart-before", RESTART_FILES),
         "unfinished-after": ("unfinished-before", UNFINISHED_FILES)}
FIRSTS = list(dict.fromkeys(first for first, _ in PAIRS.values()))
CLOSED = ("tests", "restart-after", "unfinished-after")   # the app must not be opened before the section does it
ALONE = ("datacopy", *PAIRS, *FIRSTS, "large", *QUIET)   # each needs its own installation, a break after it, or much room
RELEASE = ("smoke", "release")   # only for the release build. They may be together with others, but nobody gets them without asking
PORTS = {"SSH": 22222, "SFTP": 22223, "SMB": 24445, "WEBDAV": 24443, "SFTPGO": 22224, "RCLONE": 22225}
HELPERS = ("lib.sh", "identity.sh", "app-processes.sh", "app-state.sh", "logcat.sh", "crash-scan.sh",
           "remote-route-up.sh", "remote-route-check.sh", "remote-route-down.sh", "remote-route-stall.sh")
REQUIRED = ["MinifiedCryptoTest/cryptoProviderStarts", "MinifiedSmokeTest/listOpenSearchAndStartShell",
            "MinifiedSmokeTest/fixedPatternsCompileOnAndroid"]


class Stopped(Exception):
    """Somebody asked the runner to stop."""


NOT_TESTED = {
    "Speech of TalkBack": "the runner cannot hear; the labels it would read are used by every step",
    "Themed icons of the home screen": "they need a setting of the home screen, which the runner must not change",
    "A document folder that its provider lists only in part": "it needs a provider that does that",
}


NOT_COMPARED = "Not compared"
LOST = "Files lost or changed"
CAPTURE_ENDED = "the capture had already ended"          # what logcat.sh says then
CUT_OFF = " (cut off)"
STATE, OUTSIDE = "run.json", "outside-before.json"      # what a run that goes on needs to know of the one before
ONLY_AFTER_FAILURE = ("DF-clean-",)
LEFT_OUT = "M2, M4 and the part of M10 on the phone for SMB and WebDAV; the 200 MB archive on SMB and WebDAV; creating a ZIP on SMB; three of the five WebDAV rounds in smoke"
APP_CHANGES = """A run changes the data of the FileXplorer app on the phone:
- it clears all finished jobs, and the app's kept thumbnails and copies
- it deletes the connections whose names start with "auto-", and adds its own
- it changes the first two tabs, and adds others
- it writes auto-search, auto-copy, auto-home and auto-home.txt in the terminal's home folder, and removes the first three
- the section "linux" removes the Linux system of the terminal with all programs in it, adds commands to the terminal's history, and changes the phone's clipboard
- it changes the app's all-files access, and saves a view preset with the name auto-view
- the section "restore" overwrites the app's files, settings and connections with those of a backup"""


def options(arguments):
    here = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--list", action="store_true", help="show the sections and stop")
    parser.add_argument("--prove", action="store_true", help="show that every check fails on a wrong result; needs no phone. With --sections, only the checks of those sections")
    parser.add_argument("--test-app", action="store_true", help="required for a run on a phone: you confirm that this FileXplorer installation holds nothing you want to keep")
    parser.add_argument("--sections", help="which sections to run, with commas (default: those that need no other build; see --list)")
    parser.add_argument("--steps", help="only the parts of --sections that have these steps, with commas, such as M9,M8; what the section needs first is always played")
    parser.add_argument("--failed", type=Path, help="the evidence folder of an earlier run: play again what did not pass there, and nothing else")
    parser.add_argument("--resume", type=Path, help="the evidence folder of a run that was cut off: play the sections that it did not finish, and take its results over")
    parser.add_argument("--bundle", type=Path, help="folder with password, key-passphrase, client_key, client_key_encrypted, ca.crt and known_hosts")
    parser.add_argument("--helpers", type=Path, default=here.parent, help="folder with the helper scripts (default: the one above this)")
    parser.add_argument("--apk", type=Path, help="the APK that must be installed; its bytes are compared")
    parser.add_argument("--before", type=Path, help="for update-after, restart-after and unfinished-after: the evidence folder of the section before it")
    parser.add_argument("--restored", type=Path, help="for restore: a private JSON file that tells what must be back, see README.md")
    parser.add_argument("--lan-target", type=Path, help="for lan: a private file with the address and the port")
    parser.add_argument("--short", action="store_true", help=f"leave out what repeats a check on another server: {LEFT_OUT}")
    parser.add_argument("--clean", action="store_true", help="first delete the folders that an earlier run of this runner left")
    parser.add_argument("--keep", action="store_true", help="don't delete the runner's folders at the end")
    parser.add_argument("--required-test", action="append", help="Class/test that must run and pass; repeat for more (default: three)")
    return parser.parse_args(arguments)


def chosen_sections(parsed):
    chosen = parsed.sections.split(",") if parsed.sections else [name for name in SECTIONS if name not in (*ALONE, *RELEASE)]
    if unknown := [name for name in chosen if name not in SECTIONS]:
        sys.exit("no such section: " + ", ".join(unknown))
    if len(chosen) > 1 and not parsed.prove and (alone := [name for name in chosen if name in ALONE]):
        sys.exit(f"{alone[0]} must run on its own")
    return chosen


def earlier(folder):
    try:
        return json.loads((folder / "results.json").read_text())
    except (OSError, ValueError):
        sys.exit(f"{folder} has no results of an earlier run")


def not_passed(old, kept):
    """{section: the steps to play again}. All of the section if one of them is not in a part that can be played alone. A section
    that was not finished is played as it was asked for."""
    found = {}
    for step in old["steps"]:
        if step["section"] and step["result"] != PASS and step["result"] != SKIPPED:
            found.setdefault(step["section"], []).append(step)
    # The steps of a clean-up come only after a failure, which is in the list too.
    again = {section: {step["step"].removesuffix(CUT_OFF) for step in steps if not step["step"].startswith(ONLY_AFTER_FAILURE)}
             if all(step["part"] and not step["step"].startswith("restart-") for step in steps) else set(kept["only"].get(section, ()))
             for section, steps in found.items()}
    return again | {section: set(kept["only"].get(section, ())) for section, state in old["sections"].items() if state != "done"}


def frame_failed(old):
    """The steps before and after the sections that did not pass. Every run plays them."""
    return {step["step"] for step in old["steps"] if not step["section"] and step["result"] != PASS}


def what_to_play(parsed):
    """{section: the only steps to play in it, or nothing for all of them}."""
    if sum(map(bool, (parsed.sections, parsed.failed, parsed.resume))) > 1:
        sys.exit("give only one of --sections, --failed and --resume")
    if parsed.steps and not parsed.sections:
        sys.exit("--steps needs --sections")
    if parsed.failed:
        old = earlier(parsed.failed)
        found = not_passed(old, kept_state(parsed.failed))
        whole = frame_failed(old)
    elif parsed.resume:
        old = earlier(parsed.resume)
        if LOST in old["facts"]:
            sys.exit(f"that run lost a file. Look at it first: {old['facts'][LOST]}")
        kept = kept_state(parsed.resume)
        found = {section: set(kept["only"].get(section, ())) for section, state in old["sections"].items() if state != "done"}
        whole = not old.get("over", True)
    else:
        return {name: set(parsed.steps.split(",")) if parsed.steps else set() for name in chosen_sections(parsed)}
    if not found and not whole:
        sys.exit("nothing is left to play")
    return found


def kept_state(folder):
    """What an earlier run wrote down about itself: the hash of the installed APK, the steps that were asked for, and --short."""
    try:
        return {"apk": None, "only": {}, "short": False} | json.loads((folder / STATE).read_text())
    except (OSError, ValueError):
        return {"apk": None, "only": {}, "short": False}


def missing_helpers(folder):
    """What to tell when the helper scripts are not where they should be, or None."""
    missing = [name for name in HELPERS if not (folder / name).is_file()]
    if missing:
        return f"{folder} has no {', '.join(missing)}. Name the folder with the helper scripts with --helpers."
    return None


def settings(parsed):
    """Read the environment and the bundle. Nothing here touches the phone."""
    if not parsed.test_app:
        sys.exit(f"{APP_CHANGES}\nIf this installation holds nothing that you want to keep, say so with --test-app.")
    need = {name: os.environ.get(name) for name in ("ANDROID_SERIAL", "EVIDENCE_DIR", "FX_AGENT_DEVICE")}
    if missing := [name for name, value in need.items() if not value]:
        sys.exit("set " + ", ".join(missing) + "; FX_AGENT_DEVICE is the whole agent-device command line for this phone")
    parsed.only = what_to_play(parsed)
    chosen = list(parsed.only)
    if missing := missing_helpers(parsed.helpers):
        sys.exit(missing)
    for after, (first, files) in PAIRS.items():
        if chosen == [after] and not (parsed.before and all((parsed.before / name).is_file() for name in files)):
            sys.exit(f"--before must name the evidence folder of a finished {first}")
    if chosen == ["release"] and not parsed.apk:
        sys.exit("release needs the APK that is installed: --apk")
    for name, given, read in (("restore", parsed.restored, read_expected), ("lan", parsed.lan_target, read_target)):
        if chosen == [name]:
            try:
                setattr(parsed, name, read(given))
            except (AttributeError, OSError, ValueError) as problem:
                sys.exit(f"{name} needs a private file, --{'restored' if name == 'restore' else 'lan-target'}: {problem if given else 'not given'}")
    folder = Path(need["EVIDENCE_DIR"]).resolve()
    if Path(__file__).resolve().parents[3] in [folder, *folder.parents]:
        sys.exit("EVIDENCE_DIR must be outside the repository")
    if (folder / "results.json").exists():
        sys.exit("EVIDENCE_DIR already has results; use a new folder")
    if not parsed.bundle or not (parsed.bundle / "known_hosts").is_file():
        sys.exit("--bundle must name the folder with the test keys")
    secrets = {"password": (parsed.bundle / "password").read_text().strip(),
               "passphrase": (parsed.bundle / "key-passphrase").read_text().strip()}
    if not all(secrets.values()):
        sys.exit("the password or the passphrase is empty")
    os.umask(0o077)
    folder.mkdir(parents=True, exist_ok=True)
    return need, chosen, folder, secrets


def redactor(secrets, private):
    hidden = sorted({value for value in [*secrets.values(), *private] if value}, key=len, reverse=True)

    def redact(text):
        for value in hidden:
            text = text.replace(value, "[hidden]")
        return text
    return redact


def build(parsed, need, folder, secrets):
    package = os.environ.get("FX_PACKAGE", "dev.muntedcrocodile.filexplorer")
    ports = {name: int(os.environ.get(f"FX_PORT_{name}", port)) for name, port in PORTS.items()}
    lan_target = getattr(parsed, "lan", None)
    redact = redactor(secrets, [need["ANDROID_SERIAL"], os.environ.get("FX_FIXTURE_HOST"), *(lan_target.private if lan_target else [])])
    pictures = folder / "pictures"
    pictures.mkdir(exist_ok=True)
    phone = Phone(need["ANDROID_SERIAL"], package)
    device = Device(need["FX_AGENT_DEVICE"], phone, package, pictures, redact)
    run = Run(phone=phone, device=device, app=App(device, secrets), servers=servers(ports), ports=ports,
               checker=Checker(parsed.bundle, ports["SSH"]), report=Report(folder, redact), folder=folder,
               helpers=parsed.helpers, bundle=parsed.bundle, required_tests=parsed.required_test or REQUIRED, before=parsed.before)
    run.restored, run.lan = parsed.restored, lan_target
    run.short = parsed.short or bool(parsed.resume) and kept_state(parsed.resume)["short"]
    return run


def play(run, parsed, chosen):
    """Everything between the first look at the phone and the teardown."""
    report, undo = run.report, []
    before = None
    lost = stopped = gone = False
    old, failed, asked = getattr(parsed, "resume", None), getattr(parsed, "failed", None), getattr(parsed, "only", {})
    covers, baseline, first = list(chosen), None, None
    if old:
        results = earlier(old)
        report.take_over(results, old.name)
        covers, baseline = [*covers, *results["sections"]], old
    elif failed and (wrong := frame_failed(earlier(failed))):
        covers += earlier(failed)["sections"]
        baseline = failed if "end-files" in wrong else None
    if baseline and (baseline / OUTSIDE).is_file():
        first = json.loads((baseline / OUTSIDE).read_text())
        write_whole(run.folder / OUTSIDE, json.dumps(first))
    report.sections |= {name: "to do" for name in chosen}
    if chosen == ["restart-last"]:
        return last_before_restart(run)
    if run.short:
        report.fact("Left out with --short", LEFT_OUT)
    same = kept_state(old or failed)["apk"] if old or failed else None        # the APK that this run must have too
    write_state(run, same, asked)
    run.device.quiet = any(name in QUIET for name in chosen)
    try:
        # First of all, and through agent-device: it refuses when another session of it holds the phone.
        with run.step("start-session", "agent-device drives the phone"):
            if len(chosen) == 1 and chosen[0] in CLOSED:       # such as a test that needs an app without any data
                run.device.run("open", OTHER_APP)
            else:
                run.app.start(relaunch=True)
    except SectionOver:
        report.over = True
        report.write()
        return                    # not our phone, so not even a teardown
    try:
        early = chosen == ["restart-after"] and not old and not failed      # its first job goes on before the media scan comes
        if early:
            undo.append("route")
            with run.step("start-early", "The route to the test servers is up at once"):
                run.helper("remote-route-up.sh")
            resume_at_once(run)
        with run.step("start-identity", "The phone, its OS and the installed app") as notes:
            run.phone.check_ready()
            notes.append(run.helper("identity.sh", "auto", *([str(parsed.apk)] if parsed.apk else [])).splitlines()[-1])
            if chosen != ["restore"] and not early:            # whose written steps say when the app is closed
                run.phone.force_stop()
                run.helper("app-processes.sh", "start", "none")
        apk = installed_apk(run.folder)
        if old:
            with run.step("start-again", "What the run before could not put back is as it was"):
                put_back(run, old)
        if old or failed:
            with run.step("start-same", "The app is the one that the run before had"):
                if not apk or apk != same:
                    raise Unclear("another APK is installed, or the run before did not note its own. Its results don't count for this one; start a new run, with --sections and --steps")
        write_state(run, apk, asked)
        needs_servers = any(SECTIONS[name][2] for name in covers)
        if needs_servers:
            if not early:
                undo.append("route")
            with run.step("start-route", "The route to the test servers is up"):
                if not early:
                    run.helper("remote-route-up.sh")
                run.helper("remote-route-check.sh", "up")
            with run.step("start-clean", "Nothing of an earlier run is left, and all other files are listed") as notes:
                left = [name for name, server in run.servers.items() if run.checker.exists(server, "auto")]
                on_phone = run.phone.exists(WORK)
                # What the first of a pair left is for the second, also when only the end of the first is played again.
                follows = len(chosen) == 1 and chosen[0] in PAIRS or not chosen and bool({*FIRSTS} & {*covers})
                if (left or on_phone) and not parsed.clean and not old and not follows:
                    raise Unclear("folders of an earlier run are still there; look at them, then use --clean")
                now = run.outside()
                before = first or now
                if not first:
                    write_whole(run.folder / OUTSIDE, json.dumps(before))
                elif wrong := run.outside_problems(before, now):
                    raise FilesLost("changed since the start of the run before: " + "; ".join(wrong[:40]))
                run.needs_servers = True
                notes.append(f"{sum(map(len, before.values()))} files and folders that must stay as they are")
            if (left or on_phone) and not follows:
                with run.step("start-app", "The app opens"):
                    prepare_app(run)
                cleanup(run)
        for number, name in enumerate(chosen):
            section(run, name, getattr(parsed, "only", {}).get(name, ()), clean=number > 0 and needs_servers)
        # The test package leaves nothing in these folders, so its result doesn't matter here.
        if needs_servers and not parsed.keep and not {*FIRSTS} & {*chosen} and not (follows and not chosen) and all(each["result"] == PASS for each in report.steps if each["step"] != "S1"):
            prepare_app(run)
            cleanup(run)
    except (FilesLost, Refused):
        lost = True
        print("Stopped. Everything on the phone and the servers stays as it is.", file=sys.stderr)
    except ServersGone as reason:
        gone = True
        report.add("stopped", "The run ended early", UNCLEAR, reason)
    except (SectionOver, Stopped, KeyboardInterrupt) as reason:
        report.add("stopped", "The run ended early", UNCLEAR, reason if isinstance(reason, Stopped) else "")
        # A step that failed keeps its files, so that somebody can look at them. The second of a pair needs those of the first, also a second time.
        stopped = not isinstance(reason, SectionOver) and before is not None and not parsed.keep and not {*PAIRS, *FIRSTS} & {*covers} \
            and not any(each["result"] == FAIL for each in report.steps)
    except Exception as problem:                # a mistake in the runner itself; the teardown must still run
        report.add("runner", "The runner itself failed", UNCLEAR, repr(problem))
    finally:
        for each in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(each, signal.SIG_IGN)      # the teardown is short, and must finish
        teardown(run, undo, before, lost or run.lost, stopped, gone)


def last_before_restart(run):
    """No teardown: the job has to run while the phone restarts, and the phone is gone after that. Only when the moment does not come, or
    somebody stops the runner, the app is stopped."""
    report = run.report
    report.mark("restart-last", "started")
    try:
        with run.step("start-session", "agent-device drives the phone"):
            run.app.start(relaunch=True)
    except SectionOver:
        report.over = True
        report.write()
        return                    # not our phone, so the app there is not stopped either
    try:
        restart_last(run)
    except BaseException as reason:
        for each in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(each, signal.SIG_IGN)      # the app must be stopped, and the results written
        with contextlib.suppress(Unclear, OSError, subprocess.SubprocessError):
            run.phone.force_stop()
        if isinstance(reason, Unclear):
            report.add("T-running", "A large Replace that still runs at the restart", UNCLEAR, reason)
        elif isinstance(reason, (Stopped, KeyboardInterrupt)):
            report.add("stopped", "The run ended early", UNCLEAR, reason if isinstance(reason, Stopped) else "")
        elif not isinstance(reason, (SectionOver, FilesLost, Refused)):
            report.add("runner", "The runner itself failed", UNCLEAR, repr(reason))
    report.mark("restart-last", "done")
    report.over = True
    report.write()


def write_state(run, apk, asked):
    state = {"apk": apk, "only": {name: sorted(steps) for name, steps in asked.items()}, "short": run.short}
    write_whole(run.folder / STATE, json.dumps(state, indent=1) + "\n")


def put_back(run, old):
    """After a run that was cut off: the app's access to files, the phone's settings, its captures of the log and its route.
    All are written down in its folder. One that fails does not keep the others from being put back."""
    kept = old / "settings-before.txt"
    lines = kept.read_text().splitlines() if kept.is_file() else []
    problems = []

    def one(what, act, *args, **more):
        try:
            act(*args, **more)
        except (StepFailed, ScreenError, Unclear, OSError, subprocess.SubprocessError) as problem:
            problems.append(f"{what}: {problem}")

    def access():
        run.no_access = True         # until it is given; the teardown tries once more
        give_access(run)
        run.phone.force_stop()

    def stop(label):
        try:
            run.helper("logcat.sh", "stop", label, folder=old)
        except Unclear as problem:
            if CAPTURE_ENDED not in str(problem):
                raise
    if any(re.match(r"all-files access .*\ballow\b", line) for line in lines):
        one("all-files access", access)
    first = {}
    for line in lines:
        if match := re.fullmatch(r"(system (\w+)|wm density) (null|reset|\d+(\.\d+)?)", line):
            first.setdefault(match[2] or "density", match[3])
    for name, value in first.items():
        if name == "density":
            one(name, run.phone.shell, f"wm density {value}")
        elif name in SETTINGS:
            one(name, write_setting, run.phone, name, value)
    for capture in sorted(old.glob("logcat-*.pid")):
        one("the log", stop, capture.stem.removeprefix("logcat-"))
    if (old / "remote-route").is_dir():
        one("the route", run.helper, "remote-route-down.sh", folder=old)
    if problems:
        raise Unclear("; ".join(problems))


def section(run, name, only=(), clean=False):
    """[only] are the steps to play again. With [clean], first delete what the section before left."""
    act, what, _, prepared = SECTIONS[name]
    run.section, run.only, first = name, only, len(run.report.steps)
    run.report.mark(name, "started")
    with run.step(f"{name}-log", "The log is being captured"):
        run.helper("logcat.sh", "start", name)
    try:
        if prepared or clean:
            with run.step(f"{name}-app", "The app opens"):
                prepare_app(run)
        if clean:
            with run.step(f"{name}-clean", "Nothing of the section before is left") as notes:
                if left := between(run):
                    notes.append(f"stays until the end: {', '.join(left)}")
        act(run)
        if missing := sorted(set(only) - {step["step"] for step in run.report.steps[first:]}):
            run.report.add(f"{name}-steps", "The steps that were asked for", UNCLEAR, f"not played: {', '.join(missing)}. Either there is no such step, or one before it failed")
    except SectionOver:
        run.report.add(name, f"The rest of the section: {what}", SKIPPED, "a step before it failed")
    finally:
        # The capture and its scan belong to the section also when files were lost.
        with run.step(f"{name}-crashes", "No crash and no freeze of the app in the log", alone=True) as notes:
            run.helper("logcat.sh", "stop", name)
            notes.append(run.helper("crash-scan.sh", name).splitlines()[-1])
        if name == "lan":
            finish_lan(run)
    run.report.mark(name, "done")


def route_down(run):
    """Take the route down, with a second try. After that, say what may be left."""
    for _ in range(2):
        try:
            run.helper("remote-route-down.sh")
            run.helper("remote-route-check.sh", "down")
            return
        except (StepFailed, Unclear, OSError, subprocess.SubprocessError) as reason:
            problem = reason
    try:
        ports = (run.folder / "remote-route/reversed-ports").read_text().split()
    except OSError:
        ports = []                 # remote-route-down.sh deletes its record when none of our entries is left
    entries = f"adb reverse entries for the ports {', '.join(ports)}" if ports else "no adb reverse entry that is recorded as ours"
    by_hand = "; ".join(f'adb -s "$ANDROID_SERIAL" reverse --remove tcp:{port}' for port in ports)
    run.report.fact("Forwards that may be left", f"on the phone, {entries}; on this machine, the forwarder that remote-route-up.sh started. "
                    "While you still have the phone to yourself, run remote-route-down.sh again with the same ANDROID_SERIAL and EVIDENCE_DIR. "
                    "It removes both" + (f". The entries by hand: {by_hand}" if by_hand else ""))
    raise StepFailed(f"two tries failed, see \"Forwards that may be left\": {problem}")


def clean_stopped(run):
    """After somebody or a time limit stopped the run: no file may be lost, and then the runner's own folders go. The app is not used:
    it would go on with the job that was cut off."""
    if run.world:
        run.settle()
    if left := between(run):
        raise Unclear(f"phone-test/auto is still on {', '.join(left)}; the next run needs --clean")


def compare_outside(run, before):
    """[before] has the phone alone when the servers are gone."""
    if wrong := run.outside_problems(before, run.outside(servers=len(before) > 1)):
        raise StepFailed("; ".join(wrong[:40]))


# What is true of the runner's own folders when the servers are gone, by Run.folders
FOLDERS = {"there": "Nothing was deleted: phone-test/auto on the servers and test-work/auto on the phone stay. Look at them when the servers are back. "
                    "The next run needs --clean, or --resume to go on with this one",
           "partly": "The runner was deleting its own folders: phone-test/auto can be gone from some servers and still be on others, and test-work/auto can still be on "
                     "the phone. Look at what is left when the servers are back. The next run needs --clean",
           "deleted": "The runner had already deleted its own folders"}


def teardown(run, undo, before, lost, stopped=False, gone=False):
    """Every step is played, whatever the ones before it found."""
    def end(name, what, act, *args):
        nonlocal lost, gone
        try:
            with run.step(name, what, alone=True):
                act(*args)
        except FilesLost:
            lost = True               # then every file stays as it is
        except ServersGone:
            gone = True
        except Refused:
            pass                      # the step says what the runner must not do

    def stop_app():
        run.phone.force_stop()
        run.helper("app-processes.sh", "end", "none")

    if run.no_access and lost:    # the app must not start again now, because it goes on with its jobs
        run.report.fact("All-files access", "it is still off for the app. Switch it on by hand")
    elif run.no_access:
        end("end-access", "The app may read all files again", give_access, run)
    end("end-app", "The app is stopped and nothing of it runs", stop_app)
    if stopped and not lost and not gone:
        end("end-clean", "No file was lost when the run was stopped, and the runner's own folders are gone", clean_stopped, run)
    if run.made:                  # after the app, whose terminal may still be writing there
        end("end-private", "No key and no copy of the app's data is left on the phone's shared storage", run.remove_made)
    if before is not None:
        if not gone:
            end("end-files", "All other files on the phone and the servers are as before", compare_outside, run, before)
        if gone:
            end("end-phone-files", "All other files on the phone are as before", compare_outside, run, {"phone": before["phone"]})
            unknown = "the files on the test servers, because they did not answer any more. " if run.folders == "deleted" else \
                "the files on the test servers, and those of the test on the phone, because the servers did not answer any more. " \
                "Whether the step that ran then lost a file is not known. "
            run.report.fact(NOT_COMPARED, unknown + (FOLDERS[run.folders].partition(" The next run")[0] if lost else FOLDERS[run.folders]))      # a run that lost a file is not continued
    if "route" in undo:
        end("end-route", "The route is down and nothing of it is left", route_down, run)
    if run.app.tidied:
        run.report.fact("Done to go on after a failure", "; ".join(run.app.tidied))
    if lost:
        run.report.fact(LOST, "yes, see the failed step; nothing was deleted")
    run.report.over = True
    run.report.write()


def main(arguments=None):
    parsed = options(arguments)
    if parsed.list:
        for name, (_, what, _, _) in SECTIONS.items():
            print(f"{name:14} {what}" + (" (on its own)" if name in ALONE else " (release build)" if name in RELEASE else ""))
        return 0
    if parsed.prove:
        from prove import prove
        return prove(parsed.helpers, chosen_sections(parsed) if parsed.sections else None)
    need, chosen, folder, secrets = settings(parsed)
    for program in ("adb", "ssh", "bash"):
        if not shutil.which(program):
            sys.exit(f"{program} is not on PATH")

    def stop(*_):
        raise Stopped("the runner was asked to stop")
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGHUP, stop)
    run = build(parsed, need, folder, secrets)
    started = time.monotonic()
    play(run, parsed, chosen)
    for what, why in NOT_TESTED.items():
        run.report.not_tested(what, why)
    run.report.fact("Time", f"{(time.monotonic() - started) / 60:.0f} min")
    run.report.write()
    print(f"{run.report.verdict.upper()}: {folder / 'results.md'}")
    return {PASS: 0, FAIL: 1}.get(run.report.verdict, 2)


if __name__ == "__main__":
    sys.exit(main())
