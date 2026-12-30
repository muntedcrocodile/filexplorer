# SPDX-License-Identifier: AGPL-3.0-or-later
"""What the build scripts of the terminal's programs share: places, pinned downloads, the log and the check
whether a finished folder is still the one that a recipe made."""
import hashlib, http.client, json, os, shutil, subprocess, sys, tarfile, tempfile, time, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BUILD = Path(os.environ.get('FX_SHELL_BUILD', ROOT / 'shell-runtime/build'))
CACHE = BUILD / 'downloads'
ABI = os.environ.get('FX_SHELL_ABI', 'arm64-v8a')
TARGET = {'arm64-v8a': 'aarch64-linux-android', 'x86_64': 'x86_64-linux-android'}[ABI]
SDK = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home() / 'android-sdk')
NDK_VERSION = '29.0.14206865'
NDK = SDK / 'ndk' / NDK_VERSION
LLVM = NDK / 'toolchains/llvm/prebuilt/linux-x86_64'
API = 35
# Used by the terminfo build and by the Linux system.
ARCHIVES = {
    'ncurses-6.6.tar.gz': (('https://invisible-island.net/archives/ncurses/ncurses-6.6.tar.gz',),
                           '355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11'),
}


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def fetch(name, archives=ARCHIVES):
    urls, digest = archives[name]
    CACHE.mkdir(parents=True, exist_ok=True)
    path = CACHE / name
    if path.is_file() and sha(path) == digest:
        return path
    with tempfile.TemporaryDirectory(dir=CACHE) as temp:
        candidate = Path(temp) / name
        for attempt in range(3):
            time.sleep(20 * attempt)
            for url in urls:
                try:
                    with urllib.request.urlopen(url, timeout=60) as src, candidate.open('wb') as dest:
                        shutil.copyfileobj(src, dest)
                except (OSError, http.client.HTTPException) as error:
                    print(f'{url}: {error!r}', file=sys.stderr)
                    continue
                if (found := sha(candidate)) == digest:
                    candidate.replace(path)
                    return path
                print(f'{url}: wrong SHA-256 {found}', file=sys.stderr)
    raise SystemExit(f'{name}: no mirror provided the pinned SHA-256')


def unpack(archive, dest):
    dest.mkdir()
    with tarfile.open(archive) as tf:
        for member in tf.getmembers():
            parts = Path(member.name).parts[1:]
            if parts:
                member.name = str(Path(*parts))
                tf.extract(member, dest, filter='data')


def run(args, cwd, env=None):
    with (BUILD / 'build.log').open('a') as log:
        log.write('\n$ ' + ' '.join(str(a) for a in args) + '\n')
        log.flush()
        subprocess.run([str(a) for a in args], cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)


def environment(**settings):
    """The environment for a compiler. Settings of this machine, such as RUSTFLAGS or CC, must not change a program."""
    kept = ('PATH', 'HOME', 'TMPDIR', 'http_proxy', 'https_proxy', 'HTTP_PROXY', 'HTTPS_PROXY', 'no_proxy', 'NO_PROXY',
            'SSL_CERT_FILE', 'SSL_CERT_DIR')
    return {**{name: os.environ[name] for name in kept if name in os.environ}, 'LC_ALL': 'C.UTF-8', 'TZ': 'UTC', **settings}


def inventory(folder):
    """The checksum of every file. A link is an error: the app and Gradle would follow it."""
    found = {}
    for path in sorted(folder.rglob('*')):
        if path.is_symlink():
            raise ValueError(f'Unexpected link {path.name}')
        if path.is_file() and path != folder / 'complete.json':
            found[path.relative_to(folder).as_posix()] = sha(path)
    return found


def current(folder, stamp):
    """True if nothing in a finished folder is missing, changed or added, and the recipe is the same."""
    try:
        return json.loads((folder / 'complete.json').read_text()) == dict(recipe=stamp, files=inventory(folder))
    except (OSError, ValueError):
        return False


def finish(stage, out, stamp):
    """Puts a finished folder into its place."""
    (stage / 'complete.json').write_text(json.dumps(dict(recipe=stamp, files=inventory(stage)), indent=2) + '\n')
    if out.exists():
        shutil.rmtree(out)
    stage.rename(out)
