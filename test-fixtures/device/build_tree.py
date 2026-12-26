# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build the FileXplorerFixtures tree. Run through generate.sh, which checks the tools.

Everything is deterministic: seeded randomness, fixed times, sorted members and
fixed salts. The archive encryption is only suitable for public test data.
"""
import gzip
import hashlib
import hmac
import io
import lzma
import math
import os
import random
import shutil
import struct
import subprocess
import sys
import tarfile
import wave
import zipfile
import zlib
from datetime import datetime, timedelta, timezone
from pathlib import Path

PASSWORD = "fixture-password"  # public test password, documented in README.md
EPOCH = datetime(2025, 1, 6, 8, 0, tzinfo=timezone.utc)
MAGICK = os.environ["FIXTURE_MAGICK"]
FFMPEG = os.environ.get("FIXTURE_FFMPEG", "")
QUOTED = "Folder with spaces 'and quotes'"


def rng(name):
    return random.Random("filexplorer-fixtures:" + name)


def mtime(relative):
    """A fixed but varied time per path, so sorting by date is meaningful."""
    minutes = int.from_bytes(hashlib.sha256(relative.encode()).digest()[:4], "big") % (300 * 24 * 60)
    return EPOCH + timedelta(minutes=minutes)


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data.encode("utf-8") if isinstance(data, str) else data)


# --- Documents ---------------------------------------------------------------

def sensor_log(target_bytes):
    r = rng("sensor-log")
    places = ("greenhouse", "north bed", "herb corner", "cold frame")
    skies = ("clear", "light cloud", "overcast", "drizzle", "bright spells")
    lines, size, when, temperature = ["Garden sensor log, one reading every ten minutes"], 0, EPOCH, 9.0
    while size < target_bytes:
        temperature += r.uniform(-0.4, 0.4) + (11 - temperature) * 0.01
        lines.append(
            f"{when:%Y-%m-%d %H:%M}  {r.choice(places):<12} temperature {temperature:5.1f} C"
            f"  humidity {r.randint(45, 95)} %  soil {r.randint(18, 60)} %  {r.choice(skies)}")
        size += len(lines[-1]) + 1
        when += timedelta(minutes=10)
    return "\n".join(lines) + "\n"


def trail_guide_pdf():
    text = ["BT /F1 30 Tf 1 1 1 rg 60 740 Td (Lakeside trail guide) Tj ET",
            "BT /F1 14 Tf 0.15 0.2 0.25 rg 60 640 Td 22 TL"]
    for line in ("Distance: 8 km, mostly level", "Allow about two and a half hours", "",
                 "1. Start at the wooden footbridge.", "2. Keep the water on your left.",
                 "3. Rest at the stone shelter, halfway round.",
                 "4. Return through the birch wood."):
        text.append(f"({line}) Tj T*")
    text.append("ET")
    shapes = ["0.10 0.42 0.45 rg 0 700 595 142 re f", "0.55 0.76 0.72 rg 0 0 595 180 re f",
              "0.20 0.50 0.42 rg 0 180 m 150 330 l 300 180 l f", "0.14 0.38 0.36 rg 180 180 m 380 380 l 595 180 l f"]
    stream = "\n".join(shapes + text).encode()
    objects = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R"
        b" /Resources << /Font << /F1 5 0 R >> >> >>",
        b"<< /Length %d >>\nstream\n%s\nendstream" % (len(stream), stream),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out, offsets = bytearray(b"%PDF-1.4\n"), []
    for number, body in enumerate(objects, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n%s\nendobj\n" % (number, body)
    start = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1)
    out += b"".join(b"%010d 00000 n \n" % offset for offset in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, start)
    return bytes(out)


# --- Pictures ----------------------------------------------------------------

def circle(x, y, radius):
    return f"circle {x:.1f},{y:.1f} {x + radius:.1f},{y:.1f}"


def wedge(x, y, radius, start, end):
    """A pie slice, pulled slightly away from the centre."""
    middle = math.radians((start + end) / 2)
    points = [(x + 0.1 * radius * math.cos(middle), y + 0.1 * radius * math.sin(middle))]
    points += [(x + radius * math.cos(math.radians(a)), y + radius * math.sin(math.radians(a)))
               for a in range(start, end + 1, 2)]
    return "polygon " + " ".join(f"{px:.1f},{py:.1f}" for px, py in points)


def wave_band(w, h, base, height, cycles, phase):
    """A filled shape from a wavy top edge down to the bottom of the image."""
    points = [f"0,{h}"]
    for i in range(121):
        t = i / 120
        y = base + height * (math.sin(2 * math.pi * cycles * t + phase)
                             + 0.4 * math.sin(2 * math.pi * cycles * 2.3 * t + 2 * phase))
        points.append(f"{t * w:.1f},{y:.1f}")
    points.append(f"{w},{h}")
    return "polygon " + " ".join(points)


def layers(w, h, colours, top=0.45, height=0.05, cycles=1.4):
    step = (1 - top) / len(colours)
    return [f"fill {c} " + wave_band(w, h, h * (top + i * step), h * height, cycles + i * 0.35, 0.9 + i * 1.7)
            for i, c in enumerate(colours)]


def rings(w, h, colours, x=0.5, y=0.5):
    biggest = 0.46 * min(w, h)
    return [f"fill {c} " + circle(w * x, h * y, biggest * (1 - i / len(colours))) for i, c in enumerate(colours)]


def bubbles(name, w, h, colours, count, small, large):
    r = rng(name)
    side = min(w, h)
    return [f"fill {r.choice(colours)} " + circle(r.uniform(0, w), r.uniform(0, h), side * r.uniform(small, large))
            for _ in range(count)]


def tiles(name, w, h, colours, across):
    r = rng(name)
    size = w / across
    shapes = []
    for row in range(math.ceil(h / size)):
        for column in range(across):
            x, y = column * size, row * size
            shapes.append(f"fill {r.choice(colours)} rectangle {x:.1f},{y:.1f} {x + size:.1f},{y + size:.1f}")
            corner = r.choice(((x, y), (x + size, y), (x, y + size), (x + size, y + size)))
            other = (2 * x + size - corner[0], corner[1])
            third = (corner[0], 2 * y + size - corner[1])
            shapes.append(f"fill {r.choice(colours)} polygon " + " ".join(
                f"{px:.1f},{py:.1f}" for px, py in (corner, other, third)))
    return shapes


def render(path, w, h, background, shapes=(), quality=88, extra=()):
    path.parent.mkdir(parents=True, exist_ok=True)
    command = [MAGICK, "-size", f"{w}x{h}", background, "-colorspace", "sRGB", "-depth", "8"]
    if shapes:
        command += ["-stroke", "none", "-draw", " ".join(shapes)]
    command += [*extra, "-strip", "-define", "png:exclude-chunks=date,time",
                "-define", "webp:thread-level=0", "-quality", "95" if path.suffix == ".png" else str(quality),
                str(path)]
    subprocess.run(command, check=True)


def set_exif_orientation(path, orientation):
    """Insert a minimal big-endian EXIF block holding only the orientation tag."""
    data = path.read_bytes()
    assert data[:2] == b"\xff\xd8"
    tiff = b"MM\0\x2a" + struct.pack(">IHHHIHHI", 8, 1, 0x0112, 3, 1, orientation, 0, 0)
    body = b"Exif\0\0" + tiff
    path.write_bytes(data[:2] + b"\xff\xe1" + struct.pack(">H", len(body) + 2) + body + data[2:])


def pictures(folder):
    sun = "#ffe9a8"
    hills = ["#7fa3a8", "#5b858c", "#3d6870", "#244c55", "#12333b"]

    def picture(name, w, h, background, shapes=(), **options):
        render(folder / name, w, h, background, shapes, **options)

    picture("Sunrise bands.jpg", 1600, 1200, "gradient:#ffb36b-#7a3f78",
            [f"fill {sun} " + circle(800, 560, 170),
             *layers(1600, 1200, ["#c65f6e", "#933f66", "#5f2b58", "#331b40"], top=0.52)])
    picture("Teal rings.png", 1200, 1200, "gradient:#0c3b45-#0a2229",
            rings(1200, 1200, ["#11616b", "#1a8791", "#46adb0", "#8fd0c9", "#e4f3e6", "#f2b35e"]))
    picture("Desert dunes.webp", 1600, 900, "gradient:#f7d9a6-#e79b62",
            [f"fill #fff3d6 {circle(1210, 230, 80)}",
             *layers(1600, 900, ["#dc8d52", "#c37143", "#9f5638", "#74402f"], height=0.07, cycles=0.9)])
    r = rng("stars")
    picture("Night sky.jpg", 1920, 1080, "gradient:#0b1033-#3a2f6b",
            ["fill #f4f1ff " + circle(r.uniform(0, 1920), r.uniform(0, 760), r.uniform(0.8, 3.2)) for _ in range(260)]
            + [f"fill #f7efcf {circle(1480, 260, 90)}"]
            + layers(1920, 1080, ["#262452", "#17173a", "#0b0c20"], top=0.7, height=0.03))
    picture("Paper lanterns.png", 900, 1200, "gradient:#2a1f3d-#6b3452",
            bubbles("lanterns", 900, 1200, ["#ffb65ccc", "#ff8a5bcc", "#ffd98acc", "#f0657acc"], 26, 0.04, 0.13))
    picture("Misty hills.jpg", 2400, 1350, "gradient:#dfe9e6-#9dbcc0", layers(2400, 1350, hills))
    picture("Citrus slices.png", 1000, 1000, "xc:#fff4d8",
            [shape for x, y, c in ((0.27, 0.27, "#f39a2d"), (0.73, 0.27, "#e8c832"),
                                   (0.27, 0.73, "#9fc33b"), (0.73, 0.73, "#ee6b4d"))
             for shape in (f"fill {c} {circle(1000 * x, 1000 * y, 205)}",
                           f"fill #fffaf0 {circle(1000 * x, 1000 * y, 178)}",
                           *(f"fill {c} " + wedge(1000 * x, 1000 * y, 164, a + 4, a + 56)
                             for a in range(0, 360, 60)))])
    picture("Mosaic tiles.png", 1024, 768, "xc:#f3ece0",
            tiles("mosaic", 1024, 768, ["#1f5f6b", "#e2a33d", "#c9553f", "#f3ece0", "#7fae9f", "#2b3a4a"], 8))
    picture("Coral waves.webp", 1080, 1920, "gradient:#ffe3d3-#ff9e88",
            layers(1080, 1920, ["#ff8a7a", "#f26d6d", "#d6506a", "#a63a66", "#6d2a59"], top=0.25, height=0.035))
    r = rng("harbour")
    picture("Harbour lights.jpg", 1280, 1920, "gradient:#142850-#e08a5b",
            ["fill #0d1b36 rectangle 0,1240 1280,1920"]
            + [f"fill {r.choice(['#ffd27f', '#ffb35c', '#fff0c4'])} {circle(x, 1230, 9)} "
               f"fill #ffc97a55 rectangle {x - 5},1260 {x + 5},{1260 + r.randint(120, 520)}"
               for x in range(50, 1280, 74)])
    picture("Wide ridge panorama.jpg", 3600, 900, "gradient:#cfe3ef-#f3d9c0",
            layers(3600, 900, ["#94a8bd", "#6d86a0", "#4a6480", "#2b425c"], height=0.08, cycles=3.1))
    picture("Tall ribbon.png", 600, 2400, "gradient:#f6f1ff-#b9a4e6",
            [f"fill {c} polygon " + " ".join(
                [f"{x + 110 * math.sin(i / 60 * 4 * math.pi + x / 90):.1f},{i * 40}" for i in range(61)]
                + [f"{x + 90 + 110 * math.sin(i / 60 * 4 * math.pi + x / 90):.1f},{i * 40}" for i in range(60, -1, -1)])
             for x, c in ((110, "#8c6fd1"), (230, "#5f4bb0"), (350, "#e28bb5"))])
    picture("Leaf badge.png", 256, 256, "xc:none",
            [f"fill #2f7d5b {circle(128, 128, 120)}",
             "fill #d8f0c8 path 'M 72,184 C 60,96 120,64 190,66 C 194,140 160,196 72,184 Z'",
             "fill none stroke #2f7d5b stroke-width 6 line 72,184 160,98"])
    picture("Soft confetti.gif", 640, 480, "xc:#fbf7ef",
            bubbles("confetti", 640, 480, ["#f2a65a", "#5aa9a3", "#d9626b", "#4a6fa5", "#f4d35e"], 70, 0.01, 0.045))
    # Stored sideways. Orientation 6 asks the reader to turn it 90 degrees clockwise.
    portrait = folder / "Mountain portrait.jpg"
    render(portrait, 1200, 1600, "gradient:#8ec5dc-#f4e6c8",
           [f"fill #fff6d2 {circle(860, 330, 110)}", "fill #60788a polygon 120,1150 600,430 1080,1150",
            "fill #f7fafa polygon 480,610 600,430 720,610 640,580 600,640 550,585",
            *layers(1200, 1600, ["#4f8a6b", "#35694f", "#1f4637"], top=0.68, height=0.025)],
           extra=("-rotate", "-90"))
    set_exif_orientation(portrait, 6)
    picture("Highland poster.jpg", 6000, 4000, "gradient:#f8e2b8-#c98f8a",
            [f"fill #fff5da {circle(4300, 1000, 380)}",
             *layers(6000, 4000, ["#a7808f", "#7d6484", "#574a72", "#37325a", "#1f1d3d"], top=0.4, height=0.06)])


# --- Music and video ---------------------------------------------------------

def tone(path, notes, seconds):
    rate = 22050
    frames = bytearray()
    for i in range(int(rate * seconds)):
        t, value = i / rate, 0.0
        for start, frequency in notes:
            if t >= start:
                age = t - start
                value += math.sin(2 * math.pi * frequency * age) * math.exp(-2.2 * age) * min(1.0, age * 200)
        frames += struct.pack("<h", round(32767 * 0.8 * value / len(notes)))
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(rate)
        out.writeframes(bytes(frames))


def video(path, scratch):
    """Four seconds of drifting waves: VP9 in WebM, from JPEG frames."""
    w, h, count = 640, 360, 60
    frames = bytearray()
    for i in range(count):
        turn = 2 * math.pi * i / count
        shapes = [f"fill #ffe9a8 {circle(470, 120 + 25 * math.sin(turn), 38)}"]
        shapes += [f"fill {c} " + wave_band(w, h, h * (0.5 + 0.14 * n), 14, 1 + n, turn + n)
                   for n, c in enumerate(["#3f8f9b", "#256a78", "#123f4d"])]
        frame = scratch / "frame.jpg"
        render(frame, w, h, "gradient:#f6b98a-#8f5a86", shapes)
        frames += frame.read_bytes()
        frame.unlink()
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run([FFMPEG, "-nostdin", "-v", "error", "-f", "image2pipe", "-c:v", "mjpeg", "-framerate", "15",
                    "-i", "pipe:0", "-an", "-c:v", "libvpx-vp9", "-b:v", "700k", "-threads", "1",
                    "-map_metadata", "-1", "-fflags", "+bitexact", "-flags:v", "+bitexact",
                    "-f", "webm", "-y", str(path)], input=bytes(frames), check=True)


# --- Archives ----------------------------------------------------------------

def zip_bytes(members, stored=False):
    """members: (name, datetime, data) in the order to store them."""
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as archive:
        for name, when, data in members:
            info = zipfile.ZipInfo(name, when.timetuple()[:6])
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            info.compress_type = zipfile.ZIP_STORED if stored else zipfile.ZIP_DEFLATED
            archive.writestr(info, data, compresslevel=None if stored else 9)
    return out.getvalue()


def aes_zip_bytes(members):
    """WinZip AES-256, version 2. Neither zip nor zipfile can write it, and real tools use a
    random salt, so the container is written here and openssl supplies the AES blocks."""
    out, directory = bytearray(), bytearray()
    for name, when, data in members:
        deflate = zlib.compressobj(9, zlib.DEFLATED, -15)
        plain = deflate.compress(data) + deflate.flush()
        salt = hashlib.sha256(b"fixture-salt:" + name.encode()).digest()[:16]
        keys = hashlib.pbkdf2_hmac("sha1", PASSWORD.encode(), salt, 1000, 66)
        # WinZip counts blocks from 1 in little-endian order, unlike standard CTR mode.
        counters = b"".join(n.to_bytes(16, "little") for n in range(1, (len(plain) + 15) // 16 + 1))
        stream = subprocess.run(["openssl", "enc", "-aes-256-ecb", "-nopad", "-K", keys[:32].hex()],
                                input=counters, stdout=subprocess.PIPE, check=True).stdout
        cipher = bytes(a ^ b for a, b in zip(plain, stream))
        payload = salt + keys[64:] + cipher + hmac.new(keys[32:64], cipher, "sha1").digest()[:10]
        encoded = name.encode()
        extra = struct.pack("<HHH2sBH", 0x9901, 7, 2, b"AE", 3, 8)
        clock = when.hour << 11 | when.minute << 5 | when.second // 2
        date = (when.year - 1980) << 9 | when.month << 5 | when.day
        # Version 5.1, flags: encrypted and UTF-8 names. Version 2 leaves the CRC at zero.
        common = struct.pack("<HHHHHIIIHH", 51, 0x801, 99, clock, date, 0, len(payload), len(data),
                             len(encoded), len(extra))
        directory += (b"PK\1\2" + struct.pack("<H", 3 << 8 | 51) + common
                      + struct.pack("<HHHII", 0, 0, 0, 0o100644 << 16, len(out)) + encoded + extra)
        out += b"PK\3\4" + common + encoded + extra + payload
    end = struct.pack("<4sHHHHIIH", b"PK\5\6", 0, 0, len(members), len(members), len(directory), len(out), 0)
    return bytes(out + directory + end)


def seven_zip_bytes(members):
    """A solid LZMA2 7z with a plain header, so no 7z binary is needed."""
    def number(n):
        for extra in range(8):
            if n < 1 << (7 * (extra + 1)):
                lead = (0xFF00 >> extra) & 0xFF
                return bytes([lead | n >> (8 * extra)]) + (n & ((1 << 8 * extra) - 1)).to_bytes(extra, "little")
        raise ValueError(n)

    def prop(tag, body):
        return bytes([tag]) + number(len(body)) + body

    count, data = len(members), b"".join(m[2] for m in members)
    packed = lzma.compress(data, lzma.FORMAT_RAW, filters=[{"id": lzma.FILTER_LZMA2, "dict_size": 1 << 20}])
    names = b"\0" + b"".join(name.encode("utf-16-le") + b"\0\0" for name, _, _ in members)
    times = b"\1\0" + b"".join(struct.pack("<Q", (int(when.timestamp()) + 11644473600) * 10**7)
                               for _, when, _ in members)
    # 0x8000 marks POSIX mode bits in the high half; 0x20 is the archive attribute.
    attributes = b"\1\0" + struct.pack("<I", 0o100644 << 16 | 0x8020) * count
    header = b"".join((
        b"\x01\x04",
        b"\x06", number(0), number(1), b"\x09", number(len(packed)), b"\0",
        b"\x07\x0b", number(1), b"\0", number(1), b"\x21\x21\x01\x10",  # LZMA2, 1 MiB dictionary
        b"\x0c", number(len(data)), b"\0",
        b"\x08\x0d", number(count), b"\x09", *(number(len(m[2])) for m in members[:-1]),
        b"\x0a\x01", *(struct.pack("<I", zlib.crc32(m[2])) for m in members), b"\0\0",
        b"\x05", number(count), prop(0x11, names), prop(0x14, times), prop(0x15, attributes), b"\0\0"))
    start = struct.pack("<QQI", len(packed), len(header), zlib.crc32(header))
    return b"7z\xbc\xaf\x27\x1c\0\4" + struct.pack("<I", zlib.crc32(start)) + start + packed + header


def tar_bytes(members):
    out = io.BytesIO()
    with tarfile.open(fileobj=out, mode="w", format=tarfile.GNU_FORMAT) as archive:
        for name, when, data in members:
            info = tarfile.TarInfo(name)
            info.size, info.mtime, info.mode = len(data), int(when.timestamp()), 0o644
            archive.addfile(info, io.BytesIO(data))
    return out.getvalue()


def archives(root):
    def pick(folder, names=None, prefix=""):
        base = root / folder
        paths = [base / n for n in names] if names else sorted(p for p in base.rglob("*") if p.is_file())
        return [(prefix + p.relative_to(base).as_posix(), mtime(p.relative_to(root).as_posix()), p.read_bytes())
                for p in paths]

    out = root / "Archives"
    photos = pick("Pictures", ["Desert dunes.webp", "Misty hills.jpg", "Night sky.jpg", "Sunrise bands.jpg",
                               "Teal rings.png"], "photos/")
    notes = pick("Documents", ["Meeting agenda.md", "Packing list.txt", "Reading notes.txt", "Tomato soup.md"],
                 "notes/")
    photos_zip = zip_bytes(photos, stored=True)
    write(out / "photos.zip", photos_zip)
    # Cut in the middle of the data: there is no central directory to read.
    write(out / "photos-incomplete.zip", photos_zip[:len(photos_zip) * 2 // 5])
    write(out / "notes.tar.gz", gzip.compress(tar_bytes(notes), 9, mtime=0))
    write(out / "readings.tar.xz", lzma.compress(tar_bytes(pick("Workspace/readings", prefix="readings/"))))
    write(out / "project.7z", seven_zip_bytes(pick("Projects/unit-converter", prefix="unit-converter/")))
    write(out / "private.zip", aes_zip_bytes(pick("Documents", ["Household budget.csv", "Packing list.txt"])))
    when = mtime("Archives/travel-bundle.zip")
    write(out / "travel-bundle.zip", zip_bytes([
        ("Read me first.txt", when, b"The notes are in inner/notes.zip.\n"),
        ("inner/notes.zip", when, zip_bytes(notes))]))


# --- Workspace ---------------------------------------------------------------

def workspace(folder):
    (folder / "copy-target").mkdir(parents=True)
    deep = folder / "deep"
    for level in range(1, 9):
        deep /= f"level-{level}"
    write(deep / "End of the path.txt", "This note sits eight folders down.\n")
    r = rng("readings")
    for i in range(1, 501):
        write(folder / "readings" / f"reading-{i:03}.txt",
              f"Reading {i}\nRainfall: {r.randint(0, 180) / 10:.1f} mm\nWind: {r.randint(0, 45)} km/h\n")
    names = folder / "Unusual names"
    write(names / "café menu.txt", "Soup of the day\nCheese toastie\nPot of tea\n")
    write(names / '"quoted" name.txt', "The file name has double quotes.\n")
    write(names / "it's a note.txt", "The file name has an apostrophe.\n")
    write(names / "two  spaces.txt", "The file name has two spaces in a row.\n")
    write(names / "雪の日 🦎.txt", "The file name has Japanese text and an emoji.\n")
    write(names / ".hidden note.txt", "Shown only when hidden files are on.\n")
    write(names / "empty note.txt", "")
    stem = "a long file name that keeps going " * 8
    write(names / (stem[:246].rstrip().ljust(246, "x") + ".txt"), "The file name is 250 bytes long.\n")


def main():
    content, root = Path(sys.argv[1]), Path(sys.argv[2])
    shutil.copytree(content, root)
    write(root / "Documents" / "Garden sensor log.txt", sensor_log(2_000_000))
    write(root / "Documents" / "Trail guide.pdf", trail_guide_pdf())
    pictures(root / "Pictures")
    tone(root / "Music" / "Soft chime.wav", [(0, 523.25), (0.25, 659.25), (0.5, 783.99)], 3)
    tone(root / "Music" / "Two-note bell.wav", [(0, 659.25), (0.6, 523.25)], 2.5)
    if FFMPEG:
        video(root / "Videos" / "Drifting waves.webm", root)
    workspace(root / "Workspace")
    archives(root)
    assert (root / QUOTED).is_dir()
    for path in sorted(root.rglob("*"), reverse=True) + [root]:
        path.chmod(0o755 if path.is_dir() else 0o644)
        stamp = int(mtime(path.relative_to(root).as_posix()).timestamp())
        os.utime(path, (stamp, stamp))


if __name__ == "__main__":
    main()
