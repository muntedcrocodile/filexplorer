#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build the packaged interactive shell: upstream zsh 5.9.2 linked statically
against upstream ncurses 6.6 (terminfo library only) for Android arm64 or the x86_64 emulator.

Outputs (ignored by Git, consumed by the :shell-runtime Gradle module):
  build/zsh/jniLibs/arm64-v8a/libfilexplorer_zsh.so   the zsh executable
  build/zsh/assets/filexplorer-shell/terminfo/x/xterm-256color
  build/zsh/assets/filexplorer-shell/notices/*          licence texts

No zsh patches are applied. Directory synchronisation is done by the app's
generated zshrc using standard zsh features (chpwd hook and `zle -F`).
"""
import hashlib, json, os, re, shutil, subprocess, sys, tarfile, tempfile, urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import authored_terminfo as authored  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
BUILD = Path(os.environ.get('FX_SHELL_BUILD', ROOT / 'shell-runtime/build'))
OUT = BUILD / 'zsh'
CACHE = BUILD / 'downloads'
WORK = BUILD / 'zsh-work'
ABI = os.environ.get('FX_SHELL_ABI', 'arm64-v8a')
TARGET = {'arm64-v8a': 'aarch64-linux-android', 'x86_64': 'x86_64-linux-android'}[ABI]
LIB = f'jniLibs/{ABI}/libfilexplorer_zsh.so'
ASSETS = 'assets/filexplorer-shell'
ENTRY = f'{ASSETS}/terminfo/x/{authored.NAME}'
FILES = {LIB, ENTRY, 'manifest.txt', 'fallback.c',
         *(f'{ASSETS}/notices/{name}.txt' for name in ['zsh-LICENCE', 'ncurses-COPYING', 'SOURCES'])}
SDK = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home() / 'android-sdk')
NDK_VERSION = '29.0.14206865'
NDK = SDK / 'ndk' / NDK_VERSION
LLVM = NDK / 'toolchains/llvm/prebuilt/linux-x86_64'
API = 35
# ncurses compiles its prefix into the library as a terminfo search path. Keep it fixed so the
# build directory stays out of the binary. The app sets TERMINFO, so nothing needs to exist here.
PREFIX = '/nonexistent/filexplorer'

ARCHIVES = {
    'zsh-5.9.2.tar.xz': (('https://www.zsh.org/pub/old/zsh-5.9.2.tar.xz',
                          'https://www.zsh.org/pub/zsh-5.9.2.tar.xz'),
                         '36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81'),
    'ncurses-6.6.tar.gz': (('https://invisible-island.net/archives/ncurses/ncurses-6.6.tar.gz',),
                           '355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11'),
}
MODULES = {'zsh/main', 'zsh/zle', 'zsh/zleparameter', 'zsh/parameter', 'zsh/system',
           'zsh/complete', 'zsh/compctl', 'zsh/datetime', 'zsh/stat', 'zsh/files'}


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
        for url in urls:
            try:
                with urllib.request.urlopen(url, timeout=60) as src, candidate.open('wb') as dest:
                    shutil.copyfileobj(src, dest)
            except OSError:
                continue
            if sha(candidate) == digest:
                candidate.replace(path)
                return path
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


def select_modules(config):
    lines = config.read_text().splitlines()
    found = set()
    for i, line in enumerate(lines):
        if not line.startswith('name='):
            continue
        name = line.split()[0][5:]
        keep = name in MODULES
        if keep:
            found.add(name)
        line = re.sub(r'link=\w+', 'link=' + ('static' if keep else 'no'), line)
        line = re.sub(r'auto=\w+', 'auto=no', line)
        line = re.sub(r'functions=.*', 'functions=no', line)
        lines[i] = line
    missing = MODULES - found
    if missing:
        raise SystemExit(f'zsh module list changed, missing: {sorted(missing)}')
    config.write_text('\n'.join(lines) + '\n')


def recipe():
    inputs = [Path(__file__), Path(authored.__file__), authored.verify_source(), authored.LOCK,
              NDK / 'source.properties', LLVM / f'bin/{TARGET}{API}-clang']
    versions = [subprocess.check_output([tool, '--version'], text=True).splitlines()[0]
                for tool in ['gcc', LLVM / 'bin/clang']]
    data = [ABI, NDK_VERSION, *versions, *(sha(p) for p in inputs)]
    return hashlib.sha256(json.dumps(data).encode()).hexdigest()


def inventory(folder):
    paths = list(folder.rglob('*'))
    files = {p.relative_to(folder).as_posix() for p in paths if not p.is_dir()}
    if folder.is_symlink() or any(p.is_symlink() for p in paths) or files != FILES | {'complete.json'}:
        raise ValueError('Unexpected or missing bundle member')
    if any(not (folder / p).is_file() or not (folder / p).stat().st_size for p in FILES):
        raise ValueError('Missing or empty bundle member')
    authored.verify_lock(folder / ENTRY, folder / 'manifest.txt')
    authored.verify_fallback(folder / 'fallback.c')
    return {p: sha(folder / p) for p in sorted(FILES)}


def current(folder, stamp):
    try:
        marker = json.loads((folder / 'complete.json').read_text())
        return marker == dict(recipe=stamp, files=inventory(folder))
    except (OSError, ValueError):
        return False


def main():
    if not NDK.is_dir():
        raise SystemExit(f'Android NDK {NDK_VERSION} not found at {NDK}')
    stamp = recipe()
    if current(OUT, stamp):
        print('Packaged zsh is up to date')
        return
    ztar, ntar = fetch('zsh-5.9.2.tar.xz'), fetch('ncurses-6.6.tar.gz')
    if WORK.exists():
        shutil.rmtree(WORK)
    WORK.mkdir()
    (BUILD / 'build.log').write_text('')

    tools = authored.host_tools(ntar, WORK)  # host tic + compiled authored terminfo
    zs, ns, nb, dest = WORK / 'zsh', WORK / 'ncurses', WORK / 'ncurses-build', WORK / 'install'
    installed = f'{dest}{PREFIX}'
    unpack(ztar, zs)
    unpack(ntar, ns)
    nb.mkdir()
    # Only the authored entry (which matches the bundled emulator) is compiled in as fallback.
    shutil.copyfile(authored.verify_source(), ns / 'misc/terminfo.src')
    env = authored.build_environment(
        CC=str(LLVM / f'bin/{TARGET}{API}-clang'),
        AR=str(LLVM / 'bin/llvm-ar'), RANLIB=str(LLVM / 'bin/llvm-ranlib'))
    run([ns / 'configure', f'--srcdir={ns}', f'--prefix={PREFIX}', f'--host={TARGET}',
         '--build=x86_64-pc-linux-gnu', '--with-termlib', '--without-shared', '--without-debug',
         '--without-progs', '--without-tests', '--without-ada', '--without-cxx', '--without-cxx-binding',
         '--without-manpages', '--disable-db-install', '--enable-widec',
         '--with-default-terminfo-dir=/system/etc/terminfo', '--with-fallbacks=xterm-256color',
         f'--with-tic-path={tools}/prefix/bin/tic', f'--with-infocmp-path={tools}/prefix/bin/infocmp',
         'CFLAGS=-O2 -fPIC'], nb, env)
    run(['make', '-j4'], nb, env)
    run(['make', f'DESTDIR={dest}', 'install.libs', 'install.includes'], nb, env)
    ldflags = '-pie -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384'
    run([zs / 'configure', f'--host={TARGET}', '--build=x86_64-pc-linux-gnu',
         '--disable-dynamic', '--disable-dynamic-nss', '--disable-gdbm', '--disable-pcre',
         '--enable-multibyte', '--enable-etcdir=/nonexistent', '--enable-fndir=/nonexistent/functions',
         f'CPPFLAGS=-I{installed}/include -I{installed}/include/ncursesw', f'LIBS={installed}/lib/libtinfow.a',
         'CFLAGS=-O2 -fPIE', f'LDFLAGS={ldflags}'], zs, env)
    select_modules(zs / 'config.modules')
    run(['make', '-j4'], zs, env)

    if os.fsencode(WORK) in (zs / 'Src/zsh').read_bytes():
        raise SystemExit(f'The build path {WORK} is compiled into zsh')
    stage = WORK / 'bundle'
    lib = stage / LIB
    lib.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(zs / 'Src/zsh', lib)
    assets = stage / ASSETS
    shutil.copyfile(tools / 'manifest.txt', stage / 'manifest.txt')
    shutil.copyfile(nb / 'ncurses/fallback.c', stage / 'fallback.c')
    (assets / 'notices').mkdir(parents=True)
    shutil.copytree(tools / 'compiled', assets / 'terminfo')
    shutil.copyfile(zs / 'LICENCE', assets / 'notices/zsh-LICENCE.txt')
    shutil.copyfile(ns / 'COPYING', assets / 'notices/ncurses-COPYING.txt')
    (assets / 'notices/SOURCES.txt').write_text(
        'Packaged shell: zsh 5.9.2 (unmodified) statically linked with ncurses 6.6 libtinfo.\n'
        f'zsh source: {ARCHIVES["zsh-5.9.2.tar.xz"][0][0]} sha256 {ARCHIVES["zsh-5.9.2.tar.xz"][1]}\n'
        f'ncurses source: {ARCHIVES["ncurses-6.6.tar.gz"][0][0]} sha256 {ARCHIVES["ncurses-6.6.tar.gz"][1]}\n'
        f'Authored terminfo: shell-runtime/terminfo/{authored.SOURCE.name} sha256 {authored.SOURCE_SHA}\n'
        'Copyright 2026 FileXplorer contributors, SPDX-License-Identifier: Apache-2.0\n'
        'Build recipe: shell-runtime/tools/build_zsh.py in the FileXplorer repository.\n'
        f'Static modules: {", ".join(sorted(MODULES))}\n')
    marker = stage / 'complete.json'
    marker.touch()
    marker.write_text(json.dumps(dict(recipe=stamp, files=inventory(stage)), indent=2) + '\n')
    if OUT.is_symlink() or OUT.is_file():
        OUT.unlink()
    elif OUT.exists():
        shutil.rmtree(OUT)
    stage.rename(OUT)
    shutil.rmtree(WORK)
    print('Built packaged zsh', sha(OUT / LIB))


if __name__ == '__main__':
    if sys.argv[1:] == ['--fetch']:
        for name in ARCHIVES:
            fetch(name)
    else:
        main()
