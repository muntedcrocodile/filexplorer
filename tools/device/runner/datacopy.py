# SPDX-License-Identifier: AGPL-3.0-or-later
"""The full copy of the app's own data, which must exist before anybody uninstalls the app.

Only the app can read that data, so its own terminal makes the copy. The copy is private. It never goes
into the evidence, and only names and sizes in it are looked at.
"""
import hashlib
import re
import tarfile

from checks import Unclear, quote
from phone import WORK
from steps_connections import allow_files
from world import StepFailed

PLACE = f"{WORK}/appdata"
LINE = re.compile(r"([-dlpscb])\S+ +\d+ +\S+ +\S+ +(\d+(?:, *\d+)?) +\d{4}-\d\d-\d\d \d\d:\d\d(?::\d\d\S*(?: [+-]\d{4})?)? (.*)", re.S)
KINDS = {"-": "file", "d": "folder", "l": "link"}
CACHES = ("cache", "code_cache")
TEMPORARY = re.compile(r"(^|/)[^/]*(\.tmp|\.temp|~|-journal|-wal|-shm|\.lock)$|(^|/)\.fx-[^/]*$")
SAFE = "The data copy is complete. Uninstall only after the files below, with their SHA-256, are stored on another machine. "\
       "Saved passwords and private keys of connections will not come back: Android deletes the key that encrypts them together with the app."
UNSAFE = "The data copy is NOT complete. Do NOT uninstall the app. Stop and ask."


def parse_list(text):
    """Read `ls -laR .`: a dict from a path to (kind, size), with size None for all but files."""
    found, folder = {}, None
    for line in text.replace("\r\n", "\n").split("\n"):
        if match := LINE.fullmatch(line):
            kind, size, name = KINDS.get(match[1], "special file"), match[2], match[3]
            if name in (".", ".."):
                continue
            if folder is None:
                raise Unclear("the list of the app's files starts without a folder")
            if kind == "link":
                name = name.split(" -> ")[0]
            path = f"{folder}/{name}".removeprefix("./")
            if path in found:
                raise Unclear("the list of the app's files has a name twice")
            found[path] = (kind, int(size) if kind == "file" else None)
        elif line == ".:" or line.startswith("./") and line.endswith(":"):
            folder = line[:-1]
        elif line.strip() and not re.fullmatch(r"total \d+\S*", line):
            raise Unclear("the list of the app's files has a line that cannot be read")
    if folder is None:
        raise Unclear("the list of the app's files is empty")
    return found


def read_tar(path):
    """The same from the tar file. Every file is read to its end, so a cut-off copy fails here."""
    found = {}
    try:
        with tarfile.open(path) as opened:
            for member in opened:
                name = member.name.removeprefix("./")
                if name in (".", ""):
                    continue
                kind = "folder" if member.isdir() else "link" if member.issym() else "file" if member.isfile() or member.islnk() else "special file"
                size = None
                if kind == "file":
                    size, data = 0, opened.extractfile(member)
                    while part := data.read(1 << 20):
                        size += len(part)
                found[name] = (kind, size)
    except (tarfile.TarError, EOFError, OSError) as problem:
        raise StepFailed(f"the tar file cannot be read to its end: {problem}") from None
    return found


def may_differ(path):
    """Caches, and temporary files, may come and go while the copy is made."""
    return path.split("/")[0] in CACHES or bool(TEMPORARY.search(path))


def compare(listed, copied, errors):
    """What makes the copy incomplete, and what is allowed but must be told."""
    wrong, allowed = [], []
    for path in sorted(listed.keys() | copied.keys()):
        if path not in copied:
            what = f"not in the copy: {path}"
        elif path not in listed:
            what = f"only in the copy: {path}"
        elif listed[path] != copied[path]:
            what = f"another size or kind: {path}"
        else:
            continue
        (allowed if may_differ(path) else wrong).append(what)
    for line in filter(None, map(str.strip, errors.splitlines())):
        named = re.search(r"(?:tar: )?'?\./([^':]+)", line)
        (allowed if named and may_differ(named[1]) else wrong).append(f"tar said: {line}")
    if not any(kind == "file" for kind, _ in copied.values()):
        allowed.append("the copy holds no file")
    return wrong, allowed


def type_command(run, command, finished, seconds=900):
    """Run [command] in the app's terminal, and wait until it has written the file [finished]. Gives that file's text."""
    d = run.device
    d.run("type", command)
    d.run("keyboard", "enter")
    end = d.clock() + seconds
    while d.clock() < end:
        d.pause(1)
        if text := run.phone.shell(f"cat {quote(finished)} 2>/dev/null", check=False).strip():
            return text
    raise Unclear("the command in the app's terminal did not end")


def local_terminal(run):
    """The phone's own shell, in a new tab, so that no tab of the user's changes."""
    app, d = run.app, run.device
    app.restart()
    app.drawer()
    d.tap("+ New tab")
    d.gone("+ New tab")
    app.go_phone("/storage/emulated/0")
    app.page("Terminal")
    d.pause(5)
    app.allow_notifications()


def data_copy(run):
    phone, home = run.phone, run.folder.with_name(run.folder.name + "-appdata")
    parts = (("appdata", "cd ~/../..", "the app's data"), ("appdata-de", f"cd /data/user_de/0/{phone.package}", "its device-protected data"))
    run.report.fact("Data copy", UNSAFE)
    with run.step("DC-app", "The app opens and may write to the shared storage"):
        run.app.start(relaunch=True)
        run.app.allow_notifications()
        run.app.page("Explore")
        allow_files(run)
        if phone.exists(PLACE):
            raise Unclear("an earlier data copy is still on the phone; look at it first")
        home.mkdir(mode=0o700)
        run.made += [PLACE] if phone.exists(WORK) else [WORK, PLACE]      # the teardown removes these, however the run ends
        phone.make_folder(PLACE)
    with run.step("DC-copy", "The app's terminal copies both folders of the app") as notes:
        local_terminal(run)
        for name, enter, _ in parts:
            # One line, because the shell may write to its history, which is in the copy, between two lines.
            place = f"{PLACE}/{name}"
            status = type_command(run, f"if {enter}; then ls -laR . > {place}-list.txt; L=$?; tar -cf {place}.tar . 2> {place}-errors.txt; "
                                       f"echo $L $? > {place}-status.txt; else echo not entered > {place}-status.txt; fi", f"{place}-status.txt").split()
            if status == ["not", "entered"]:
                raise StepFailed(f"the terminal could not enter the folder of {name}, so nothing was copied")
            notes.append(f"{name}: exit status {status[0]} for the list and {status[-1]} for the copy")
            if status[0] != "0":
                raise StepFailed(f"the terminal could not list {name}")
    sums = []
    with run.step("DC-fetch", "The copy is off the phone, with the same bytes") as notes:
        for name, _, _ in parts:
            for file in (f"{name}.tar", f"{name}-list.txt", f"{name}-errors.txt"):
                phone.fetch(f"{PLACE}/{file}", home / file)
                there = phone.shell(f"sha256sum {quote(f'{PLACE}/{file}')}", timeout=300).split()[0]
                here = hashlib.sha256((home / file).read_bytes()).hexdigest()
                if there != here:
                    raise StepFailed(f"{file} changed on its way")
                sums.append(f"{here}  {file}")
        (home / "SHA256SUMS").write_text("\n".join(sums) + "\n")
        notes.append(f"{len(sums)} files")
    with run.step("DC-compare", "The copy holds every file and folder that the list has, with its size") as notes:
        for name, _, what in parts:
            listed = parse_list((home / f"{name}-list.txt").read_text(errors="surrogateescape"))
            copied = read_tar(home / f"{name}.tar")
            wrong, allowed = compare(listed, copied, (home / f"{name}-errors.txt").read_text(errors="replace"))
            notes.append(f"{what}: {len(listed)} in the list, {len(copied)} in the copy" + (f"; allowed: {'; '.join(allowed)}" if allowed else ""))
            if name == "appdata" and not any(kind == "file" for kind, _ in copied.values()):
                raise StepFailed("the copy of the app's data is empty")
            if wrong:
                raise StepFailed(f"{what}: " + "; ".join(wrong[:40]))
    with run.step("DC-clean", "The copy is no longer on the phone's shared storage"):
        run.remove_made()
    run.report.fact("Data copy", f"{SAFE} Folder: {home.name}, beside the evidence. " + "; ".join(sums))
