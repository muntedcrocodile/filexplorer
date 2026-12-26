# SPDX-License-Identifier: AGPL-3.0-or-later
"""Small pictures that show the number in their own name, so that a wrong picture on a tile is seen at once."""
import struct
import zlib

ROWS = {"0": "111101101101111", "1": "010110010010111", "2": "111001111100111", "3": "111001111001111", "4": "101101111001001",
        "5": "111100111001111", "6": "111100111101111", "7": "111001010010010", "8": "111101111101111", "9": "111101111001111"}
SIDE, DOT = 240, 18


def chunk(kind, body):
    return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))


def picture(text, colour):
    """A PNG with [text], digits only, in white on [colour]."""
    left, top = (SIDE - DOT * (4 * len(text) - 1)) // 2, (SIDE - 5 * DOT) // 2
    lines = []
    for y in range(SIDE):
        row, line = (y - top) // DOT, bytearray([0])
        for x in range(SIDE):
            place, column = divmod((x - left) // DOT, 4)
            on = 0 <= row < 5 and 0 <= place < len(text) and column < 3 and ROWS[text[place]][3 * row + column] == "1"
            line += b"\xff\xff\xff" if on else bytes(colour)
        lines.append(bytes(line))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", SIDE, SIDE, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"".join(lines), 9)) + chunk(b"IEND", b""))


def numbered(count):
    """n001.png and so on, each with its number on it, in colours that change from one to the next."""
    return {f"n{number:03}.png": picture(f"{number:03}", (number * 53 % 160, number * 97 % 160, number * 29 % 160)) for number in range(1, count + 1)}


def crop(data, left, top, width, height):
    """A part of a PNG as phones make them: 8 bits, with or without transparency, not interlaced. Nothing else of it is kept."""
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    at, packed, head = 8, b"", None
    while at < len(data):
        size, kind = struct.unpack(">I4s", data[at:at + 8])
        body = data[at + 8:at + 8 + size]
        if kind == b"IHDR":
            head = struct.unpack(">IIBBBBB", body)
        elif kind == b"IDAT":
            packed += body
        at += size + 12
    across, down, bits, colours, _, _, laced = head
    if bits != 8 or colours not in (2, 6) or laced:
        raise ValueError("a PNG of another kind")
    left, top = max(left, 0), max(top, 0)
    width, height = min(width, across - left), min(height, down - top)
    step = 3 if colours == 2 else 4
    raw, line, above, lines = zlib.decompress(packed), across * step, bytearray(across * step), []
    for y in range(top + height):
        start = y * (line + 1)
        rule, row = raw[start], bytearray(raw[start + 1:start + 1 + line])
        for x in range(line if rule else 0):
            a, b, c = row[x - step] if x >= step else 0, above[x], above[x - step] if x >= step else 0
            if rule == 4:
                p = a + b - c
                guess = min((abs(p - a), 0, a), (abs(p - b), 1, b), (abs(p - c), 2, c))[2]
            else:
                guess = (0, a, b, (a + b) // 2)[rule]
            row[x] = (row[x] + guess) & 255
        above = row
        if y >= top:
            lines.append(b"\0" + bytes(row[left * step:(left + width) * step]))
    return (data[:8] + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, colours, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(b"".join(lines), 9)) + chunk(b"IEND", b""))
