"""Convert lengths and temperatures from the command line."""
import json
import sys
from pathlib import Path

UNITS_FILE = Path(__file__).resolve().parent.parent / "config" / "units.json"


def load_units(path: Path = UNITS_FILE) -> dict[str, float]:
    """Return the size of each length unit in metres."""
    return json.loads(path.read_text(encoding="utf-8"))["length"]


def convert_length(value: float, source: str, target: str) -> float:
    units = load_units()
    return value * units[source] / units[target]


def celsius_to_fahrenheit(value: float) -> float:
    return value * 9 / 5 + 32


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit("usage: converter.py VALUE FROM TO")
    amount, start, end = float(sys.argv[1]), sys.argv[2], sys.argv[3]
    if (start, end) == ("C", "F"):
        result = celsius_to_fahrenheit(amount)
    else:
        result = convert_length(amount, start, end)
    print(f"{amount:g} {start} = {result:.3f} {end}")
