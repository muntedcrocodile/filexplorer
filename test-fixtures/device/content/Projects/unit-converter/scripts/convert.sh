#!/bin/sh
# Run the converter from any directory.
set -eu

if [ "$#" -ne 3 ]; then
    echo "usage: $0 VALUE FROM TO" >&2
    exit 2
fi

root=$(cd "$(dirname "$0")/.." && pwd)
exec python3 "$root/src/converter.py" "$1" "$2" "$3"
