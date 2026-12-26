#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compare a run's pictures with the accepted ones, and list what a person has to look at.

Pictures never decide whether files are right. This part runs after the phone is free, on a machine
with ImageMagick. It sends nothing anywhere. pictures.md is the one list to look at after a round:
what the runner wants to be looked at, and every picture that is new, changed or gone.

    pictures.py --accepted FOLDER --new FOLDER --out FOLDER [--results results.json]
"""
import argparse
import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path


def pixels_changed(old, new, areas):
    """The number of pixels that differ outside [areas]."""
    draw = []
    for x, y, width, height in areas:
        draw += ["-draw", f"rectangle {x},{y} {x + width},{y + height}"]
    with tempfile.TemporaryDirectory() as folder:
        sides = []
        for name, path in (("old", old), ("new", new)):
            sides.append(f"{folder}/{name}.png")
            subprocess.run(["convert", str(path), "-alpha", "off", "-fill", "black", *draw, sides[-1]], check=True)
        done = subprocess.run(["compare", "-metric", "AE", "-fuzz", "2%", *sides, "null:"], capture_output=True, text=True)
    if done.returncode > 1:
        return None            # another size, or not a picture
    return int(float(re.match(r"[\d.e+]+", done.stderr)[0]))


def read(folder):
    return {path.stem: json.loads(path.read_text()) for path in sorted(Path(folder).glob("*.json"))}


def compare(accepted, new):
    """Gives name: "same", "changed" or "new", and the names that are gone."""
    old, now, found = read(accepted), read(new), {}
    for name, entry in now.items():
        if name not in old:
            found[name] = "new"
            continue
        areas = entry["ignore"] + old[name]["ignore"]
        changed = pixels_changed(Path(accepted) / f"{name}.png", Path(new) / f"{name}.png", areas)
        found[name] = "same" if changed == 0 else "changed"
    return found, sorted(old.keys() - now.keys())


def looking_list(states, gone, wanted):
    """Everything a person has to look at: (picture, why, what to judge). [wanted] is the runner's own list."""
    found = [(Path(name).stem, "always looked at", each["what"]) for each in wanted for name in each["evidence"] or ["(words only)"]]
    named = {name for name, *_ in found}
    found += [(name, state, "compare it with the accepted picture" if state == "changed" else "is it right? There is no accepted picture yet")
              for name, state in states.items() if state != "same" and not (name in named and state == "new")]
    return found + [(name, "no longer taken", "why is it missing?") for name in gone]


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    for name in ("accepted", "new", "out"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    parser.add_argument("--results", type=Path, help="the runner's results.json (default: beside the folder --new)")
    parsed = parser.parse_args(arguments)
    results_file = parsed.results or parsed.new.resolve().parent / "results.json"
    if not results_file.is_file():
        sys.exit("the runner's results.json is missing; name it with --results")
    run = json.loads(results_file.read_text())
    states, gone = compare(parsed.accepted, parsed.new)
    private = sorted(name for name, entry in read(parsed.new).items() if entry.get("private", True))
    look = looking_list(states, gone, run["look_at"])
    parsed.out.mkdir(parents=True, exist_ok=True)
    (parsed.out / "pictures.json").write_text(json.dumps(
        {"pictures": states, "gone": gone, "private": private, "look": [dict(zip(("picture", "why", "judge"), each)) for each in look]},
        indent=1, ensure_ascii=False) + "\n")
    lines = [f"# Pictures: {sum(state == 'same' for state in states.values())} of {len(states)} are the same", "",
             f"## To look at: {len(look)}", "",
             "| Picture | Why | What to judge |", "|---|---|---|", *("| " + " | ".join(cell.replace("|", "\\|") for cell in each) + " |" for each in look)]
    if private:
        lines += ["", "## Never publish these", "", "They show an address, a key or other apps: " + ", ".join(private)]
    if texts := {name: value for name, value in run["facts"].items() if name.startswith("Error text")}:
        lines += ["", "## The exact words of the error texts", "", *(f"- {name.removeprefix('Error text, ')}: {value}" for name, value in texts.items())]
    (parsed.out / "pictures.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))
    return 1 if look else 0


if __name__ == "__main__":
    sys.exit(main())
