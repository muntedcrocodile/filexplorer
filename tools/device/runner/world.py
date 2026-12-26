# SPDX-License-Identifier: AGPL-3.0-or-later
"""What every file at every place must be, and the comparison with what is really there."""
from concurrent.futures import ThreadPoolExecutor

from checks import DIR, OTHER, Unclear, below, differences, leftovers, losses, temporary, under, without


class StepFailed(Exception):
    """A check failed. The rest of the section is skipped."""


class FilesLost(Exception):
    """A file is lost or changed that should not be. The whole run stops and keeps everything."""


def read_all(readers):
    """What each of [readers] gives, by its place. They read other machines, so all of them at once take no longer than the slowest."""
    with ThreadPoolExecutor(max(1, len(readers))) as pool:
        return dict(zip(readers, pool.map(lambda read: read(), readers.values())))


class World:
    """[readers] maps a place, such as "phone" or "smb", to a function that reads its tree now."""

    def __init__(self, readers):
        self.readers = readers
        self.expected = read_all(readers)
        self.actual = {place: dict(tree) for place, tree in self.expected.items()}
        self.known = set()        # the app's own files that a failed step left: that step told of them

    def put(self, place, folder, tree):
        self.expected[place].update(under(folder, tree))

    def drop(self, place, folder):
        self.expected[place] = without(self.expected[place], folder)

    def part(self, place, folder):
        return below(self.expected[place], folder)

    def check(self, step, optional=()):
        """Compare all places with what is expected. [optional] are (place, path) that may be missing."""
        now = read_all(self.readers)
        for place, path in optional:
            if path not in now[place]:
                self.expected[place].pop(path, None)
        wrong = [f"{place}: {line}" for place in now for line in differences(self.expected[place], now[place])]
        if lost := losses(self.actual, self.expected, now):
            raise FilesLost(f"{step}: " + "; ".join(lost + wrong))
        self.actual = now
        wrong += [f"{place}: left over: {path}" for place in now for path in leftovers(now[place]) if (place, path) not in self.known]
        if wrong:
            # The next section starts from what is really there.
            self.remember(now)
            self.expected = {place: dict(tree) for place, tree in now.items()}
            raise StepFailed(f"{step}: " + "; ".join(wrong))
        return sum(value not in (DIR, OTHER) for tree in now.values() for value in tree.values())


    def after_failure(self, may_go):
        """After a failed step: is a file replaced, or are its contents nowhere any more, without permission?
        If not, go on from what is there.

        [may_go] tells for a place and a path whether an answer allowed it.
        """
        now = read_all(self.readers)
        there = {value for tree in now.values() for value in tree.values()}
        lost = sorted(f"{place}: {path}" for place, tree in self.actual.items() for path, value in tree.items()
                      if value not in (DIR, OTHER) and not temporary(path)
                      and (value not in there or now[place].get(path, value) != value) and not may_go(place, path))
        if lost:
            raise FilesLost("these files were lost or replaced without permission: " + "; ".join(lost))
        self.actual = now
        self.expected = {place: dict(tree) for place, tree in now.items()}
        self.remember(now)

    def remember(self, now):
        self.known = {(place, path) for place in now for path in leftovers(now[place])}


def numbered(name, taken):
    """The name that "Keep both" gives, as the app does it."""
    dot = name.rfind(".")
    stem, end = (name[:dot], name[dot:]) if dot > 0 else (name, "")
    number = 1
    while f"{stem} ({number}){end}" in taken:
        number += 1
    return f"{stem} ({number}){end}"


def after_transfer(target, incoming, answers, rest=None):
    """What [target] must hold after [incoming] was copied into it.

    [answers] maps the path of each file that was asked about to "Skip", "Keep both" or "Replace".
    [rest] is the answer given for all further ones. Without it, every file that is at both ends
    must have been asked about, or the copy replaced something silently.
    """
    result, skipped, asked = dict(target), 0, set()
    for path, value in incoming.items():
        there = target.get(path)
        if there is None or (there == DIR and value == DIR):
            result[path] = value
            continue
        if path not in answers and rest is None:
            raise StepFailed(f"{path} exists at the destination, and the app never asked about it")
        asked.add(path)
        answer = answers.get(path, rest)
        if answer == "Replace":
            result[path] = value
        elif answer == "Keep both":
            folder, _, name = path.rpartition("/")
            names = {each.rpartition("/")[2] for each in {**target, **result} if each.rpartition("/")[0] == folder}
            result[f"{folder}/{numbered(name, names)}" if folder else numbered(name, names)] = value
        elif answer == "Skip":
            skipped += 1
        else:
            raise Unclear(f"unknown answer {answer!r}")
    if extra := answers.keys() - asked:
        raise StepFailed(f"the app asked about {', '.join(sorted(extra))}, which did not exist at the destination")
    return result, skipped
