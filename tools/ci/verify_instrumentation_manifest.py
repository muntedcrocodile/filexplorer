"""Read the actual aapt2 xmltree instrumentation attributes, never app labels."""
import re


def read_instrumentation(text):
    blocks = []
    current = None
    indent = None
    for line in text.splitlines():
        stripped = line.lstrip(' ')
        depth = len(line) - len(stripped)
        if current is not None and depth <= indent:
            current = None
        if re.fullmatch(r'E: instrumentation \(line=\d+\)', stripped):
            current = {}
            blocks.append(current)
            indent = depth
        elif current is not None and depth == indent + 2:
            match = re.fullmatch(
                r'A: http://schemas.android.com/apk/res/android:(name|targetPackage)'
                r'\(0x[0-9a-fA-F]+\)="([^"\r\n]+)"(?: \(Raw: "[^"\r\n]*"\))?', stripped)
            if match:
                if match.group(1) in current:
                    raise ValueError('Duplicate instrumentation attribute')
                current[match.group(1)] = match.group(2)
    if len(blocks) != 1 or set(blocks[0]) != {'name', 'targetPackage'}:
        raise ValueError('Expected one complete actual instrumentation element')
    return blocks[0]['name'], blocks[0]['targetPackage']
