#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build the packaged interactive shell: upstream zsh 5.9.2 linked statically
against upstream ncurses 6.6 (terminfo library only) for Android arm64.

Outputs (ignored by Git, consumed by the :shell-runtime Gradle module):
  build/zsh/jniLibs/arm64-v8a/libfilexplorer_zsh.so   the zsh executable
  build/zsh/assets/filexplorer-shell/terminfo/x/xterm-256color
  build/zsh/assets/filexplorer-shell/notices/*          licence texts

No zsh patches are applied. Directory synchronisation is done by the app's
generated zshrc using standard zsh features (chpwd hook and `zle -F`).
"""
import hashlib, json, os, re, shutil, subprocess, sys, tarfile, urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import authored_terminfo as authored  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'shell-runtime/build/zsh'
CACHE = ROOT / 'shell-runtime/build/downloads'
WORK = OUT / 'work'
SDK = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home() / 'android-sdk')
NDK_VERSION = '29.0.14206865'
NDK = SDK / 'ndk' / NDK_VERSION
LLVM = NDK / 'toolchains/llvm/prebuilt/linux-x86_64'
API = 35

ARCHIVES = {
    'zsh-5.9.2.tar.xz': ('https://www.zsh.org/pub/old/zsh-5.9.2.tar.xz',
                         '36fa734374b44783582cec09bcd67822e2f992c779ec1624ab5596df078d2f81'),
    'ncurses-6.6.tar.gz': ('https://invisible-island.net/archives/ncurses/ncurses-6.6.tar.gz',
                           '355b4cbbed880b0381a04c46617b7656e362585d52e9cf84a67e2009b749ff11'),
}
MODULES = {'zsh/main', 'zsh/zle', 'zsh/zleparameter', 'zsh/parameter', 'zsh/system',
           'zsh/complete', 'zsh/compctl', 'zsh/datetime', 'zsh/stat', 'zsh/files'}


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def fetch(name):
    url, digest = ARCHIVES[name]
    path = CACHE / name
    if not path.exists() or sha(path) != digest:
        # Older checkouts kept verified copies here.
        for old in [ROOT / 'shell-runtime/build/generated-interop-shell/downloads' / name,
                    ROOT / 'shell-runtime/build/generated-shell/downloads' / name]:
            if old.is_file() and sha(old) == digest:
                shutil.copyfile(old, path)
                break
        else:
            urllib.request.urlretrieve(url, path)
    if sha(path) != digest:
        raise SystemExit(f'{name}: checksum mismatch')
    return path


def unpack(archive, dest):
    dest.mkdir()
    with tarfile.open(archive) as tf:
        for member in tf.getmembers():
            parts = Path(member.name).parts[1:]
            if parts:
                member.name = str(Path(*parts))
                tf.extract(member, dest, filter='data')


def run(args, cwd, env=None):
    with (OUT / 'build.log').open('a') as log:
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


def main():
    if not NDK.is_dir():
        raise SystemExit(f'Android NDK {NDK_VERSION} not found at {NDK}')
    OUT.mkdir(parents=True, exist_ok=True)
    CACHE.mkdir(parents=True, exist_ok=True)
    ztar, ntar = fetch('zsh-5.9.2.tar.xz'), fetch('ncurses-6.6.tar.gz')
    recipe_inputs = [Path(__file__), Path(authored.__file__), authored.SOURCE]
    stamp = hashlib.sha256((''.join(sha(p) for p in recipe_inputs) + NDK_VERSION
                            + ''.join(d for _, d in ARCHIVES.values())).encode()).hexdigest()
    marker = OUT / 'complete.json'
    lib = OUT / 'jniLibs/arm64-v8a/libfilexplorer_zsh.so'
    if marker.exists() and lib.exists():
        done = json.loads(marker.read_text())
        if done.get('recipe') == stamp and sha(lib) == done.get('zsh_sha256'):
            print('Packaged zsh is up to date')
            return
    if WORK.exists():
        shutil.rmtree(WORK)
    WORK.mkdir()
    (OUT / 'build.log').write_text('')

    tools = authored.host_tools(ntar)  # host tic + compiled authored terminfo
    zs, ns, nb, prefix = WORK / 'zsh', WORK / 'ncurses', WORK / 'ncurses-build', WORK / 'prefix'
    unpack(ztar, zs)
    unpack(ntar, ns)
    nb.mkdir()
    # Only the authored entry (which matches the bundled emulator) is compiled in as fallback.
    shutil.copyfile(authored.verify_source(), ns / 'misc/terminfo.src')
    env = dict(os.environ, CC=str(LLVM / f'bin/aarch64-linux-android{API}-clang'),
               AR=str(LLVM / 'bin/llvm-ar'), RANLIB=str(LLVM / 'bin/llvm-ranlib'))
    run([ns / 'configure', f'--srcdir={ns}', f'--prefix={prefix}', '--host=aarch64-linux-android',
         '--build=x86_64-pc-linux-gnu', '--with-termlib', '--without-shared', '--without-debug',
         '--without-progs', '--without-tests', '--without-ada', '--without-cxx', '--without-cxx-binding',
         '--without-manpages', '--disable-db-install', '--enable-widec',
         '--with-default-terminfo-dir=/system/etc/terminfo', '--with-fallbacks=xterm-256color',
         f'--with-tic-path={tools}/prefix/bin/tic', f'--with-infocmp-path={tools}/prefix/bin/infocmp',
         'CFLAGS=-O2 -fPIC'], nb, env)
    run(['make', '-j4'], nb, env)
    run(['make', 'install.libs', 'install.includes'], nb, env)
    ldflags = '-pie -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384'
    run([zs / 'configure', '--host=aarch64-linux-android', '--build=x86_64-pc-linux-gnu',
         '--disable-dynamic', '--disable-dynamic-nss', '--disable-gdbm', '--disable-pcre',
         '--enable-multibyte', '--enable-etcdir=/nonexistent', '--enable-fndir=/nonexistent/functions',
         f'CPPFLAGS=-I{prefix}/include -I{prefix}/include/ncursesw', f'LIBS={prefix}/lib/libtinfow.a',
         'CFLAGS=-O2 -fPIE', f'LDFLAGS={ldflags}'], zs, env)
    select_modules(zs / 'config.modules')
    run(['make', '-j4'], zs, env)

    lib.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(zs / 'Src/zsh', lib)
    assets = OUT / 'assets/filexplorer-shell'
    if assets.exists():
        shutil.rmtree(assets)
    (assets / 'notices').mkdir(parents=True)
    shutil.copytree(tools / 'compiled', assets / 'terminfo')
    shutil.copyfile(zs / 'LICENCE', assets / 'notices/zsh-LICENCE.txt')
    shutil.copyfile(ns / 'COPYING', assets / 'notices/ncurses-COPYING.txt')
    (assets / 'notices/SOURCES.txt').write_text(
        'Packaged shell: zsh 5.9.2 (unmodified) statically linked with ncurses 6.6 libtinfo.\n'
        f'zsh source: {ARCHIVES["zsh-5.9.2.tar.xz"][0]} sha256 {ARCHIVES["zsh-5.9.2.tar.xz"][1]}\n'
        f'ncurses source: {ARCHIVES["ncurses-6.6.tar.gz"][0]} sha256 {ARCHIVES["ncurses-6.6.tar.gz"][1]}\n'
        'Build recipe: shell-runtime/tools/build_zsh.py in the FileXplorer repository.\n'
        f'Static modules: {", ".join(sorted(MODULES))}\n')
    marker.write_text(json.dumps(dict(recipe=stamp, zsh_sha256=sha(lib)), indent=2) + '\n')
    shutil.rmtree(WORK)
    print('Built packaged zsh', sha(lib))


if __name__ == '__main__':
    main()
