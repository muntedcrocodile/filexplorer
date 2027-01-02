# SPDX-License-Identifier: AGPL-3.0-or-later
"""The hard checks. Pure functions: they judge what was read, and never read anything themselves.

A tree is a dict from a relative path to its SHA-256, or to DIR or OTHER for something else.
"""
import re

DIR = "folder"
OTHER = "link or special file"


class Unclear(Exception):
    """The answer could not be read. Never a pass."""


def parse_tree(text):
    """Read the output of [tree_command]."""
    tree, lines = {}, text.replace("\r\n", "\n").split("\n")
    if "END 0" not in lines:
        raise Unclear("the file list is incomplete")
    for line in lines[:lines.index("END 0")]:
        if match := re.fullmatch(r"([0-9a-f]{64}) [ *]\./(.+)", line):
            tree[match[2]] = match[1]
        elif match := re.fullmatch(r"([do]) \./(.+)", line):
            tree[match[2]] = DIR if match[1] == "d" else OTHER
        elif line.strip():
            raise Unclear(f"unexpected line in the file list: {line[:120]}")
    return tree


def tree_command(folder, apart=None):
    """A shell command that lists everything below [folder], without the folder [apart] in it. It works on Android and on Linux."""
    here = f"find . -path {quote('./' + apart)} -prune -o" if apart else "find ."
    # Every part must succeed, or END 0 is not printed and the list counts as unreadable.
    return (f"cd {quote(folder)} && {here} -type f -exec sha256sum {{}} + && "
            f"{here} ! -name . -type d -exec printf 'd %s\\n' {{}} + && "
            f"{here} ! -type f ! -type d -exec printf 'o %s\\n' {{}} + ; code=$?; echo; echo \"END $code\"")


def quote(text):
    return "'" + text.replace("'", "'\\''") + "'"


def in_sh(command):
    """The line to type in the app's terminal, where fish or a shell like sh runs. Both take a quoted text the same way, and sh does the rest."""
    return f"sh -c {quote(command)}"


def below(tree, folder):
    """The part of [tree] inside [folder], with paths relative to it."""
    return {path[len(folder) + 1:]: value for path, value in tree.items() if path.startswith(folder + "/")}


def under(folder, tree):
    """[tree] placed at [folder], with the folder itself and its parents."""
    placed, parts = {}, folder.split("/")
    for i in range(len(parts)):
        placed["/".join(parts[:i + 1])] = DIR
    placed.update({f"{folder}/{path}": value for path, value in tree.items()})
    return placed


def without(tree, folder):
    return {path: value for path, value in tree.items() if path != folder and not path.startswith(folder + "/")}


def differences(expected, actual, optional=()):
    """What is wrong in [actual], one line each. [optional] paths may be missing."""
    found = []
    for path in sorted(expected.keys() | actual.keys()):
        if path not in actual:
            if path not in optional:
                found.append(f"missing: {path}")
        elif path not in expected:
            found.append(f"extra: {path}")
        elif expected[path] != actual[path]:
            found.append(f"changed: {path}")
    return found


def losses(before, expected, actual):
    """Files that were there, should still be there, and are not. Each argument maps a place to a tree."""
    found = []
    for place, tree in before.items():
        for path, value in tree.items():
            if value not in (DIR, OTHER) and not temporary(path) and expected[place].get(path) == value and actual[place].get(path) != value:
                found.append(f"{place}: {path}")
    now = {value for tree in actual.values() for value in tree.values()}
    wanted = {value for tree in expected.values() for value in tree.values()}
    for place, tree in before.items():
        for path, value in tree.items():
            if value not in (DIR, OTHER) and not temporary(path) and value in wanted and value not in now:
                found.append(f"{place}: the contents of {path} are nowhere any more")
    return sorted(set(found))


def job_problems(line, status="Completed", failed=0, skipped=0):
    """Judge a job's status line, such as "Completed · 7/8 items · 4 MB of 4 MB · 1 skipped"."""
    parts = line.split(" · ")
    counts = {word: int(number) for number, word in re.findall(r"(\d+) (failed|skipped)(?= ·|$)", line)}
    found = []
    if parts[0] != status:
        found.append(f"status is {parts[0]!r}, not {status!r}")
    for word, want in (("failed", failed), ("skipped", skipped)):
        if counts.get(word, 0) != want:
            found.append(f"{counts.get(word, 0)} {word}, not {want}")
    if status == "Completed":
        done = re.search(r"(\d+)/(\d+) items?", line)
        if not done:
            found.append("no item count")
        elif int(done[1]) + counts.get("skipped", 0) < int(done[2]):
            found.append(f"only {done[1]} of {done[2]} items")
    return found


def temporary(path):
    """Whether this is one of the app's own temporary files."""
    return path.rsplit("/", 1)[-1].startswith((".fx-", ".fxpart-"))


def leftovers(tree):
    """Temporary files of the app that nothing cleaned up."""
    return sorted(filter(temporary, tree))


def test_problems(output, required):
    """Judge `am instrument -r` output: every test passed, and the required ones ran by name."""
    results, now = {}, {}
    for line in output.replace("\r", "").split("\n"):
        if match := re.fullmatch(r"INSTRUMENTATION_STATUS: (class|test|numtests)=(.*)", line):
            now[match[1]] = match[2]
        elif match := re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line):
            if match[1] != "1":
                results[f"{now.get('class', '?').rsplit('.', 1)[-1]}/{now.get('test', '?')}"] = int(match[1])
    found = [f"{name}: code {code}" for name, code in results.items() if code != 0]
    found += [f"{name} did not run" for name in required if name not in results]
    if now.get("numtests") != str(len(results)):
        found.append(f"{len(results)} results for {now.get('numtests', 'an unknown number of')} tests")
    if not re.search(r"^INSTRUMENTATION_CODE: -1\r?$", output, re.M):
        found.append("the test run did not end normally")
    return results, found
