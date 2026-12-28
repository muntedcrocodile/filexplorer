# SPDX-License-Identifier: AGPL-3.0-or-later
"""Section "zip-repeats": the same small ZIP again and again on the phone's own storage. Writing a file from an archive once stood still for minutes
in some rounds only, so one good round says nothing."""
import random

from archives import with_folders
from phone import WORK
from steps_archives import Bench, status
from steps_transfers import hashes, put
from world import StepFailed

ROUNDS, NEW_EVERY = 20, 4        # a new ZIP is made for every fourth round
SLOW = 20                        # seconds. Such a ZIP takes 2 or 3


def zip_repeats(run):
    app, d, bench = run.app, run.device, Bench(run)
    arc, source = bench.arc, random.Random("again")
    files = {f"part{number:02}.bin": source.randbytes(1_000_000) for number in range(10)}
    want = with_folders({f"tree/{path}": value for path, value in hashes(files).items()})
    times = []
    with run.step("ZR-start", "Ten files of 1 MB on the phone"):
        run.phone.make_folder(WORK)
        run.watch()
        put(run, "repeat/tree", files)
    with run.step("ZR", f"Extract a small ZIP on the phone {ROUNDS} times, each time in less than {SLOW} s, and every file is right") as notes:
        for number in range(ROUNDS):
            app.clear_jobs()
            bench.near.show("repeat")
            name, folder = f"again{number // NEW_EVERY}.zip", f"out{number:02}"
            if number % NEW_EVERY == 0:
                app.select(["tree/"])
                status(app.finish(arc.create(name)))
                made = run.phone.tree()
                if f"repeat/{name}" not in made:
                    raise StepFailed(f"the job made no {name}")
                run.world.expected["phone"][f"repeat/{name}"] = made[f"repeat/{name}"]
                app.clear_jobs()
            title = arc.extract(name, folder)
            start = d.clock()
            line = app.finish(title)
            times.append(d.clock() - start)
            run.world.put("phone", f"repeat/{folder}", want)
            run.world.check(f"round {number + 1}")
            status(line)
            run.phone.remove(f"{WORK}/repeat/{folder}")
            run.world.drop("phone", f"repeat/{folder}")
        notes.append("seconds: " + " ".join(f"{each:.0f}" for each in times))
        if slow := sum(each >= SLOW for each in times):
            raise StepFailed(f"{slow} of {ROUNDS} rounds took {SLOW} s or longer")
