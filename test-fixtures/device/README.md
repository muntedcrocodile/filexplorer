# Device fixtures

`generate.sh` builds the local file tree used for tests on a real phone
and for the app's public screenshots. All names and content are invented and
neutral. Repeated runs with the same tool versions give byte-identical output;
a different ImageMagick, libjpeg, libwebp, zlib or ffmpeg version may change
some bytes. Generate once per test run and record the manifest.

## Generate

```bash
./generate.sh doctor   # check the tools
./generate.sh out      # out/ is ignored by Git
```

Required: Bash, Python 3.9+ (standard library only), ImageMagick with JPEG, PNG
and WebP, OpenSSL, GNU tar, GNU coreutils, findutils and awk. No `7z` or `zip`
is needed. `ffmpeg` with `libvpx-vp9` is optional: without it `Videos/` is
omitted. Set `FFMPEG=/path/to/ffmpeg` to use one that is not on `PATH`.

| Output in `out/` | Use |
|---|---|
| `FileXplorerFixtures/` | The tree. An existing copy is replaced. |
| `FileXplorerFixtures.manifest.sha256` | SHA-256 of every file, with paths relative to the tree |
| `FileXplorerFixtures.tar` | The same tree as one file, for copying to the device host |

The tree is about 3.5 MB in 549 files, plus about 0.2 MB when the video is included.

## Archive password

`Archives/private.zip` uses the public test password `fixture-password`.
Never use it for anything real.

## Contents and checks

| Path | Check |
|---|---|
| `Documents/*.txt`, `*.md`, `*.csv`, `*.json` | Text viewing, editing and text thumbnails |
| `Documents/Garden sensor log.txt` | 2 MB, about 23,000 lines. Opens in the editor at the default limit. Lower the edit limit below 2 MB to check the bounded read-only viewer. |
| `Documents/Trail guide.pdf` | PDF thumbnail |
| `Pictures/` | 16 images in JPEG, PNG, WebP and GIF for the grid, cropping and image thumbnails |
| `Pictures/Mountain portrait.jpg` | Stored sideways with EXIF orientation 6. It must show upright: peak and sun at the top. |
| `Pictures/Highland poster.jpg` | 6000×4000, for thumbnail memory bounds |
| `Pictures/Wide ridge panorama.jpg`, `Tall ribbon.png` | 4:1 and 1:4 images, for cropping |
| `Pictures/Leaf badge.png` | Transparency |
| `Videos/Drifting waves.webm` | Video frame thumbnail (only if generated with ffmpeg) |
| `Music/*.wav` | Audio files without embedded artwork |
| `Projects/unit-converter/` | Syntax highlighting for Kotlin, Python, shell, JSON, YAML and Markdown |
| `Archives/photos.zip`, `notes.tar.gz`, `readings.tar.xz`, `project.7z` | Browsing and extraction for each format. `readings.tar.xz` has 500 members. |
| `Archives/private.zip` | AES-256 ZIP in the WinZip format: password prompt, wrong password and extraction |
| `Archives/travel-bundle.zip` | Nested archive: open `inner/notes.zip` inside it |
| `Archives/photos-incomplete.zip` | Truncated on purpose: must show a clear error and extract nothing |
| `Workspace/copy-target/` | Empty folder, as the target for copy, move and extract |
| `Workspace/deep/` | Eight nested folders: path bar and recursive operations |
| `Workspace/readings/` | 500 small files: listing speed, selection and bulk copy |
| `Workspace/Unusual names/café menu.txt`, `雪の日 🦎.txt` | Accents, other scripts and emoji |
| `Workspace/Unusual names/"quoted" name.txt`, `it's a note.txt`, `two  spaces.txt` | Quoting and repeated spaces |
| `Workspace/Unusual names/.hidden note.txt` | Hidden-file setting |
| `Workspace/Unusual names/empty note.txt` | Zero-byte file |
| `Workspace/Unusual names/a long file name….txt` | 250-byte name, close to the 255-byte limit: wrapping, and copies that need a longer temporary name |
| `Folder with spaces 'and quotes'/` | Starting a shell in a folder that needs quoting. The protocol fixtures seed a folder with the same name in `Shared files/` for SSH. |

File times are fixed but vary across 2025, so sorting by date is meaningful.

Take public screenshots of `Documents`, `Pictures`, `Music` and `Projects`.
`Workspace` and the broken archive are test cases.

## On the phone

Unpack, check and delete the tree as the testing procedure says:
[Start a session](../../docs/device-testing/procedure.md#start-a-session),
[Check the fixtures](../../docs/device-testing/procedure.md#check-the-fixtures) and
[End a session](../../docs/device-testing/procedure.md#end-a-session). Android's shared
storage refuses `"quoted" name.txt`, so that one file is always missing there.
