# SPDX-License-Identifier: AGPL-3.0-or-later
"""One results page: results.json for scripts, results.md for people. Written after every step."""
import json
import time
from pathlib import Path

PASS, FAIL, UNCLEAR, SKIPPED = "pass", "fail", "unclear", "not run"


class Report:
    def __init__(self, folder, redact=lambda text: text):
        self.folder, self.redact = Path(folder), redact
        self.steps, self.facts, self.look_at, self.left_out = [], {}, [], {}

    def add(self, name, what, result, note="", seconds=0.0, evidence=()):
        self.steps.append({"step": name, "what": what, "result": result, "note": self.redact(str(note)),
                           "seconds": round(seconds, 1), "evidence": list(evidence)})
        print(f"{result.upper():8} {name}  {what}" + (f"\n         {self.redact(str(note))}" if note else ""), flush=True)
        self.write()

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
        return UNCLEAR if self.count(UNCLEAR) or self.count(SKIPPED) or not self.steps else PASS

    def write(self):
        data = {"verdict": self.verdict, "facts": self.facts, "steps": self.steps, "look_at": self.look_at, "not_tested": self.left_out,
                "written": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
        (self.folder / "results.json").write_text(json.dumps(data, indent=1, ensure_ascii=False) + "\n")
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
        (self.folder / "results.md").write_text("\n".join(lines) + "\n")
