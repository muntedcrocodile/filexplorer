# SPDX-License-Identifier: AGPL-3.0-or-later
"""One results page: results.json for scripts, results.md for people. Written after every step."""
import json
import os
import time
from pathlib import Path

PASS, FAIL, UNCLEAR, SKIPPED = "pass", "fail", "unclear", "not run"


def write_whole(path, text):
    """Another run reads these files when this one is cut off, so there is always a whole one: the one before, or the new one."""
    new = path.with_name(path.name + ".new")
    with new.open("w") as file:
        file.write(text)
        file.flush()
        os.fsync(file.fileno())
    new.replace(path)


class Report:
    def __init__(self, folder, redact=lambda text: text):
        self.folder, self.redact = Path(folder), redact
        self.steps, self.facts, self.look_at, self.left_out = [], {}, [], {}
        self.section, self.part = "", False       # where the next step belongs
        self.sections = {}                        # every section of this run: "to do", "started" or "done"
        self.over = False                         # the clean-up and the last comparison are done too

    def add(self, name, what, result, note="", seconds=0.0, evidence=()):
        self.steps.append({"step": name, "section": self.section, "part": self.part, "what": what, "result": result, "note": self.redact(str(note)),
                           "seconds": round(seconds, 1), "evidence": list(evidence)})
        print(f"{result.upper():8} {name}  {what}" + (f"\n         {self.redact(str(note))}" if note else ""), flush=True)
        self.write()

    def mark(self, section, state):
        self.sections[section] = state
        self.section = section if state == "started" else ""
        self.write()

    def take_over(self, old, name):
        """The results of a run that was cut off, whose folder has the [name]. Sections that were done count as they are. Of the
        section in the middle only the failures stay, because it is played again."""
        for step in old["steps"]:
            over = old["sections"].get(step["section"]) == "done"
            if over or step["result"] == FAIL:
                self.steps.append({**step, "step": step["step"] + ("" if over else " (cut off)"), "evidence": [f"{name}/{each}" for each in step["evidence"]]})
        self.facts |= old["facts"]
        self.look_at += [{**each, "evidence": [f"{name}/{path}" for path in each["evidence"]]} for each in old["look_at"]]
        self.sections = {section: state if state == "done" else "to do" for section, state in old["sections"].items()}

    def fact(self, name, value):
        self.facts[name] = self.redact(str(value))

    def by_hand(self, what, evidence):
        """Something a person has to look at after the run."""
        self.look_at.append({"what": what, "evidence": list(evidence)})

    def not_tested(self, what, why):
        """Something that belongs to a full round, and that no run of this runner covers. It does not change the verdict."""
        self.left_out[what] = why

    def count(self, result):
        return sum(step["result"] == result for step in self.steps)

    @property
    def verdict(self):
        if self.count(FAIL):
            return FAIL
        if not self.over or any(state != "done" for state in self.sections.values()):
            return UNCLEAR
        return UNCLEAR if self.count(UNCLEAR) or self.count(SKIPPED) or not self.steps else PASS

    def write(self):
        data = {"verdict": self.verdict, "facts": self.facts, "steps": self.steps, "look_at": self.look_at, "not_tested": self.left_out, "sections": self.sections, "over": self.over,
                "written": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        write_whole(self.folder / "results.json", json.dumps(data, indent=1, ensure_ascii=False) + "\n")
        lines = [f"# Phone test: {self.verdict}", "",
                 ", ".join(f"{self.count(each)} {each}" for each in (PASS, FAIL, UNCLEAR, SKIPPED)), ""]
        lines += [f"- {name}: {value}" for name, value in self.facts.items()]
        lines += ["", "| Step | What | Result | Time | Notes and evidence |", "|---|---|---|---|---|"]
        for step in self.steps:
            note = " ".join(filter(None, [step["note"].replace("\n", " ").replace("|", "\\|"), ", ".join(step["evidence"])]))
            lines.append(f"| {step['step']} | {step['what']} | {step['result']} | {step['seconds']:.0f} s | {note} |")
        if self.look_at:
            lines += ["", "## For a person to look at", ""]
            lines += [f"- {each['what']} ({', '.join(each['evidence'])})" for each in self.look_at]
        if self.left_out:
            lines += ["", "## Not tested", ""]
            lines += [f"- {what}: {why}" for what, why in self.left_out.items()]
        write_whole(self.folder / "results.md", "\n".join(lines) + "\n")
