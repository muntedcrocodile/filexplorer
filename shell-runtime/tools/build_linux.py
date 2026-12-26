#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build PRoot from pinned sources and package the small Linux system.

Outputs (ignored by Git, consumed by the :shell-runtime Gradle module):
  build/linux/jniLibs/arm64-v8a/libfilexplorer_proot.so         PRoot, with talloc inside
  build/linux/jniLibs/arm64-v8a/libfilexplorer_proot_loader.so  the program that PRoot starts others with
  build/linux/assets/filexplorer-linux/system.tar               the Linux system, the only place that holds it
  build/linux/assets/filexplorer-linux/version                  a new text here replaces the system on the phone
  build/linux/assets/filexplorer-linux/notices/*                licence texts, versions and sources

  build_linux.py                 build if missing or out of date
  build_linux.py --fetch         download the sources only
  build_linux.py --host FOLDER   the same for this machine, for the tests in terminal/tools. There the system is
                                 Alpine's own base system for x86_64, which is never packaged.
"""
import hashlib, io, json, os, shutil, subprocess, sys, tarfile
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_image  # noqa: E402
import build_zsh as base  # noqa: E402

NATIVE = base.ROOT / 'shell-runtime/native'
PATCH = base.ROOT / 'shell-runtime/patches/proot-5.1.107.105-job-control.patch'
ALPINE = build_image.ALPINE
PROOT_VERSION, PROOT_COMMIT = '5.1.107.105', '313522956f1b189a231ae26e06b345c323eb8f44'
PROOT, TALLOC = f'proot-{PROOT_VERSION}.tar.gz', 'talloc-2.6.0.tar.gz'
HOST_IMAGE = f'alpine-minirootfs-{ALPINE}-x86_64.tar.gz'
ARCHIVES = {
    PROOT: ((f'https://github.com/termux/proot/archive/{PROOT_COMMIT}.tar.gz',),
            '06910966d9435c7ca8b4e12d17f7064adedb8128f693249a3e5cf83d7f28f130'),
    TALLOC: (('https://www.samba.org/ftp/talloc/talloc-2.6.0.tar.gz',),
             '26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d'),
    HOST_IMAGE: ((f'https://dl-cdn.alpinelinux.org/alpine/{build_image.BRANCH}/releases/x86_64/{HOST_IMAGE}',),
                 'b1382140c8e6c1b83d2aa7a1e2f1ea96d049110e9e75f79ea64af63ec0fa5a53'),
}
LEFT_OUT = {'musl-utils', 'scanelf'}  # in HOST_IMAGE, but not in ours
CREATED = ['dev', 'proc', 'sys', 'tmp', 'storage', 'system', 'apex', 'linkerconfig', 'usr/local/bin', 'usr/share/filexplorer']

# Files on shared storage belong to another user than the one that Linux shows, so git refuses them.
GIT_CONFIG = b'''# Written by FileXplorer. git trusts repositories on shared storage, whose owner Android decides.
[safe]
\tdirectory = /storage/*
\tdirectory = /sdcard
\tdirectory = /sdcard/*
'''


def make_system(image, out, left_out=frozenset()):
    """The image without the packages in left_out, and always the same bytes. Runs nothing."""
    with tarfile.open(image) as source:
        members = {}
        for member in source.getmembers():
            name = member.name.removeprefix('./').rstrip('/')
            if name and name != '.':
                members[name] = (member, source.extractfile(member).read() if member.isfile() else None)
    database = 'lib/apk/db/installed'
    kept, packages, removed = [], [], set()
    for block in members[database][1].decode().strip().split('\n\n'):
        lines = block.split('\n')
        fields = {line[0]: line[2:] for line in lines if line[1:2] == ':' and line[0] in 'PVLo'}
        folder, files = '', set()
        for line in lines:
            if line.startswith('F:'):
                folder = line[2:]
            elif line.startswith('R:'):
                files.add(f'{folder}/{line[2:]}'.lstrip('/'))
        if fields['P'] in left_out:
            removed |= files
        else:
            kept.append(block)
            packages.append(fields)
    needs = {word.rstrip('=').split('=')[0].split('>')[0] for block in kept for line in block.split('\n')
             if line.startswith('D:') for word in line[2:].split()}
    if len(packages) + len(left_out) != len(members[database][1].decode().strip().split('\n\n')) or needs & left_out:
        raise SystemExit('The packages to leave out are not there, or something needs them')
    for name in removed:
        del members[name]
    members[database] = (members[database][0], ('\n\n'.join(kept) + '\n\n').encode())
    world = members['etc/apk/world']
    lines = [name for name in world[1].decode().split() if name not in left_out]
    members['etc/apk/world'] = (world[0], ('\n'.join(lines) + '\n').encode())
    for name in CREATED:
        if name not in members:
            folder = tarfile.TarInfo(name)
            folder.type, folder.mode = tarfile.DIRTYPE, 0o755
            members[name] = (folder, None)
    config = tarfile.TarInfo('etc/gitconfig')
    config.mode = 0o644
    members[config.name] = (config, GIT_CONFIG)
    # What the app compares the user's packages with, once a newer system replaces this one.
    original = tarfile.TarInfo('usr/share/filexplorer/world')
    original.mode = 0o644
    members[original.name] = (original, members['etc/apk/world'][1])
    with tarfile.open(out, 'w', format=tarfile.USTAR_FORMAT) as target:
        for name, (member, content) in sorted(members.items()):
            if not (member.isfile() or member.isdir() or member.issym()):
                raise SystemExit(f'{name}: neither a file, a folder nor a symbolic link')
            entry = tarfile.TarInfo(name)
            entry.type, entry.linkname, entry.mtime = member.type, member.linkname, 1766700000
            entry.mode = member.mode & 0o777 | (0o700 if member.isdir() else 0o600)
            entry.size = len(content or b'')
            target.addfile(entry, io.BytesIO(content) if content else None)
    return packages


def compile_proot(work, target):
    """Returns the built programs by name."""
    for archive, name in ((PROOT, 'proot'), (TALLOC, 'talloc')):
        base.unpack(base.fetch(archive, ARCHIVES), work / name)
    base.run(['patch', '-p1', '--fuzz=0', '-i', PATCH], work / 'proot')
    talloc = work / 'talloc'
    prefix = f'-ffile-prefix-map={work}=/build -ffile-prefix-map={base.ROOT}=/source'
    if target == 'arm64':
        tool = lambda name: base.LLVM / f'bin/llvm-{name}'  # noqa: E731
        cc = f'{base.LLVM}/bin/aarch64-linux-android{base.API}-clang'
        link = '-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--build-id=none'
    else:
        tool, cc, link = (lambda name: name), 'gcc', '-Wl,--build-id=none'
    base.run([*cc.split(), '-O2', '-fPIC', *prefix.split(), f'-I{NATIVE}', f'-I{talloc}', '-c', talloc / 'talloc.c',
              '-o', work / 'talloc.o'], work)
    base.run([tool('ar'), 'rcs', work / 'libtalloc.a', work / 'talloc.o'], work)
    env = dict(os.environ, CPPFLAGS=f'-I{talloc} -DVERSION=\\"{PROOT_VERSION}\\" -DARG_MAX=131072',
               CFLAGS=f'-O2 {prefix} -Wno-error=implicit-function-declaration', LDFLAGS=f'-L{work} {link}')
    # GIT=false: the makefile would otherwise put the version of the surrounding repository into PRoot.
    base.run(['make', '-C', work / 'proot/src', f'CC={cc}', f'LD={cc}', f'STRIP={tool("strip")}', 'GIT=false',
              f'OBJCOPY={tool("objcopy")}', f'OBJDUMP={tool("objdump")}', 'PROOT_UNBUNDLE_LOADER=/nonexistent',
              'proot', 'loader/loader'], work, env)
    programs = {'proot': work / 'proot/src/proot', 'proot_loader': work / 'proot/src/loader/loader'}
    for program in programs.values():
        base.run([tool('strip'), program], work)
        if os.fsencode(base.ROOT) in program.read_bytes():
            raise SystemExit(f'The path {base.ROOT} is compiled into {program.name}')
    return programs


def system_licences():
    """The licence texts in the sources that the Linux system is built from."""
    blocks, wanted = [], {'COPYRIGHT', 'COPYING', 'LICENSE', 'LICENSE.txt', 'AUTHORS', 'AUTHORS.md'}
    for name in sorted(build_image.ARCHIVES):
        if '.tar.' not in name:
            continue
        with tarfile.open(base.fetch(name, build_image.ARCHIVES)) as source:
            found = sorted((m for m in source if m.isfile() and m.name.count('/') == 1 and m.name.split('/')[1] in wanted),
                           key=lambda m: m.name)
            if not found:
                raise SystemExit(f'No licence in {name}')
            blocks += [f'==== {m.name}\n\n' + source.extractfile(m).read().decode('utf-8', 'replace').strip() for m in found]
    return '\n\n'.join(blocks) + '\n'


def notices(folder, work, packages):
    folder.mkdir(parents=True)
    shutil.copyfile(work / 'proot/COPYING', folder / 'proot-COPYING.txt')
    shutil.copyfile(work / 'talloc/LICENSE', folder / 'talloc-LICENSE.txt')
    (folder / 'system-licences.txt').write_text(system_licences())
    lines = [f'PRoot {PROOT_VERSION}, GPL 2.0 or later. Build recipe: shell-runtime/tools/build_linux.py.',
             f'Changed for FileXplorer: shell-runtime/patches/{PATCH.name} sha256 {base.sha(PATCH)}',
             'talloc 2.6.0, LGPL 3.0 or later, linked into PRoot.', '']
    lines += [f'Source: {urls[0]} sha256 {digest}' for urls, digest in (ARCHIVES[PROOT], ARCHIVES[TALLOC])]
    lines += ['', f'Linux system: the base system of Alpine Linux {ALPINE}, built from source.',
              'Build recipe: shell-runtime/tools/build_image.py.', '', *build_image.source_lines(), '', 'Packages and their licences:']
    lines += [f'{p["P"]} {p["V"]}: {p["L"]}' for p in packages]
    (folder / 'SOURCES.txt').write_text('\n'.join(lines) + '\n')


def recipe():
    files = [Path(__file__), Path(base.__file__), Path(build_image.__file__), PATCH, *sorted(NATIVE.iterdir())]
    return hashlib.sha256(json.dumps([base.sha(p) for p in files]).encode()).hexdigest()


def inventory(folder):
    return {str(p.relative_to(folder)): base.sha(p) for p in sorted(folder.rglob('*'))
            if p.is_file() and p.name != 'complete.json'}


def current(folder, stamp):
    try:
        return json.loads((folder / 'complete.json').read_text()) == dict(recipe=stamp, files=inventory(folder))
    except (OSError, ValueError):
        return False


def build():
    out, work, stamp = base.BUILD / 'linux', base.BUILD / 'linux-work', recipe()
    if current(out, stamp):
        print('Packaged Linux is up to date')
        return
    image = build_image.build()
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    stage = work / 'bundle'
    libraries, assets = stage / 'jniLibs/arm64-v8a', stage / 'assets/filexplorer-linux'
    libraries.mkdir(parents=True)
    assets.mkdir(parents=True)
    for name, program in compile_proot(work, 'arm64').items():
        shutil.copyfile(program, libraries / f'libfilexplorer_{name}.so')
    packages = make_system(image, assets / 'system.tar')
    (assets / 'version').write_text(f'{ALPINE}-{base.sha(assets / "system.tar")[:12]}')
    notices(assets / 'notices', work, packages)
    (stage / 'complete.json').write_text(json.dumps(dict(recipe=stamp, files=inventory(stage)), indent=2) + '\n')
    if out.exists():
        shutil.rmtree(out)
    stage.rename(out)
    shutil.rmtree(work)
    print('Built packaged Linux', (out / 'assets/filexplorer-linux/version').read_text())


def build_host(folder):
    work = base.BUILD / 'linux-host-work'
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    folder.mkdir(parents=True, exist_ok=True)
    for name, program in compile_proot(work, 'host').items():
        (folder / name).unlink(missing_ok=True)  # it may be in use
        shutil.copy(program, folder / name)
    make_system(base.fetch(HOST_IMAGE, ARCHIVES), folder / 'system.tar', LEFT_OUT)
    shutil.rmtree(work)
    print('Built', folder)


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == '--host':
        build_host(Path(sys.argv[2]).resolve())
    elif sys.argv[1:] == ['--fetch']:
        build_image.fetch_all()
        for name in (PROOT, TALLOC):
            base.fetch(name, ARCHIVES)
    elif sys.argv[1:]:
        raise SystemExit(__doc__)
    elif not base.NDK.is_dir():
        raise SystemExit(f'Android NDK {base.NDK_VERSION} not found at {base.NDK}')
    else:
        build()
