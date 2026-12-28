#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build fish 4.10.0 and atuin 18.29.0 for Android, from pinned sources and locked crates.

Outputs (ignored by Git, consumed by the :shell-runtime Gradle module):
  build/fish/jniLibs/arm64-v8a/libfilexplorer_fish.so      fish, with its functions built in
  build/atuin/jniLibs/arm64-v8a/libfilexplorer_atuin.so    atuin, without sync, daemon and TLS
  build/atuin/assets/filexplorer-atuin/atuin.fish          atuin's own hooks for fish
  build/*/assets/filexplorer-*/notices/*                   licence texts and sources

Both are separate programs that the app starts. The patches in shell-runtime/patches say what they change.

  build_fish.py [fish|atuin]    build what is missing or out of date, for arm64 or for FX_SHELL_ABI=x86_64
  build_fish.py --fetch         download the sources and Rust only; cargo still loads the locked crates later
  build_fish.py --host FOLDER [fish|atuin]
                                build the same sources for this machine, for terminal/tools/fish_sync_host_test.py
"""
import hashlib, json, os, shutil, subprocess, sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import common as base  # noqa: E402
import fetch_rust  # noqa: E402

PATCHES = base.ROOT / 'shell-runtime/patches'
ABI = base.ABI
RUST, HOST, ANDROID = fetch_rust.VERSION, fetch_rust.HOST, base.TARGET
PREFIX = '/nonexistent/filexplorer'  # compiled into fish as the place of an installation; never exists

FISH, PCRE2 = 'fish-4.10.0.tar.xz', 'rust-pcre2-0.2.9.tar.gz'
ATUIN, RATATUI = 'atuin-18.29.0.tar.gz', 'ratatui-image-12.0.0.crate'
ARCHIVES = {
    FISH: (('https://github.com/fish-shell/fish-shell/releases/download/4.10.0/fish-4.10.0.tar.xz',),
           'bb9e3147840f6160f0e45c495981ae78409e699df1f99df81f93f0b408482e98'),
    # The commit of the tag 0.2.9-utf32, which the lock file of fish names.
    PCRE2: (('https://github.com/fish-shell/rust-pcre2/archive/85b7afba1a9d9bd445779800e5bcafeb732e4421.tar.gz',),
            'b5bb6d49f8e779d6a54778229d45c4213d56bfabb264481744d8e1b42dbb4dec'),
    ATUIN: (('https://github.com/atuinsh/atuin/archive/refs/tags/v18.29.0.tar.gz',),
            '8688193356c2651dde7985453f0bcb6fa7969750454977264ee1976dedbd85a0'),
    RATATUI: (('https://static.crates.io/crates/ratatui-image/ratatui-image-12.0.0.crate',),
              '0be0d5b279af3c6d1b269feeaa9a8faddb36a85944c6881b0b509a103e6953d7'),
}
PROGRAMS = {
    'fish': dict(
        archives=[FISH, PCRE2], patches={'.': ['fish-4.10.0-android.patch', 'fish-4.10.0-input-idle.patch',
                                               'fish-4.10.0-build-order.patch'],
                                         'vendor/rust-pcre2': ['rust-pcre2-0.2.9-build-order.patch']},
        cargo=['-p', 'fish', '--no-default-features'], profile='release', licence='COPYING'),
    'atuin': dict(
        archives=[ATUIN, RATATUI], patches={'.': ['atuin-18.29.0-filexplorer.patch'],
                                            'vendor/ratatui-image': ['ratatui-image-12.0.0-android.patch']},
        cargo=['-p', 'atuin', '--no-default-features', '--features', 'client'], profile='dist', licence='LICENSE'),
}
# What "atuin init fish" adds to atuin.fish for fish 4. Written at build time, so that starting a
# shell doesn't have to run atuin for it.
BINDINGS = '''
bind ctrl-r _atuin_search
bind up _atuin_bind_up
bind -M insert ctrl-r _atuin_search
bind -M insert up _atuin_bind_up
'''


def output(args, **options):
    return subprocess.check_output([str(a) for a in args], text=True, **options)


def environment(work, target):
    # Only the pinned Rust, and nothing from the cargo settings of this machine.
    sysroot, cargo_home = fetch_rust.install(), base.BUILD / 'cargo'
    env = base.environment(
        PATH=f'{sysroot}/bin:{os.environ["PATH"]}', CARGO_HOME=str(cargo_home), CARGO_NET_GIT_FETCH_WITH_CLI='true',
        CARGO_TARGET_DIR=str(work / 'target'), PREFIX=PREFIX, SYSCONFDIR=f'{PREFIX}/etc',
        # Else atuin contains the commit of the repository around it and changes with every commit.
        GIT_CEILING_DIRECTORIES=str(base.BUILD))
    paths = {work: '/build', cargo_home: '/cargo', sysroot: '/rust'}
    flags = [f'--remap-path-prefix={old}={new}' for old, new in paths.items()]
    cflags = ' '.join(f'-ffile-prefix-map={old}={new}' for old, new in paths.items())
    if target == ANDROID:
        clang, name = base.LLVM / f'bin/{ANDROID}{base.API}-clang', ANDROID.replace('-', '_')
        env.update({f'CARGO_TARGET_{name.upper()}_LINKER': str(clang), f'CC_{name}': str(clang),
                    f'CXX_{name}': f'{clang}++', f'AR_{name}': str(base.LLVM / 'bin/llvm-ar'),
                    f'RANLIB_{name}': str(base.LLVM / 'bin/llvm-ranlib'), f'CFLAGS_{name}': cflags,
                    f'CXXFLAGS_{name}': cflags, 'ANDROID_NDK_ROOT': str(base.NDK)})
        for option in ['max-page-size=16384', 'common-page-size=16384']:
            flags += ['-C', f'link-arg=-Wl,-z,{option}']
        flags += ['-C', 'link-arg=-Wl,--build-id=none']
    env['CARGO_ENCODED_RUSTFLAGS'] = '\x1f'.join(flags)
    return env, [os.fsencode(p) for p in [base.ROOT, cargo_home, sysroot]]


def crate_notices(source, env, spec, target):
    """Licence of every crate in the program, each licence text once."""
    tree = output(['cargo', 'tree', '--locked', '--target', target, '-e', 'normal', '--prefix', 'none',
                   '-f', '{p}', *spec['cargo']], cwd=source, env=env)
    used = {tuple(line.split()[:2]) for line in tree.splitlines() if line.strip()}
    metadata = json.loads(output(['cargo', 'metadata', '--locked', '--format-version', '1'], cwd=source, env=env))
    names, texts = [], {}
    for package in sorted(metadata['packages'], key=lambda p: (p['name'], p['version'])):
        if (package['name'], 'v' + package['version']) not in used:
            continue
        label = f'{package["name"]} {package["version"]}'
        names.append(f'{label}: {package["license"] or "see its licence file"}')
        for path in sorted(Path(package['manifest_path']).parent.iterdir()):
            if path.is_file() and path.name.upper().startswith(('LICENSE', 'LICENCE', 'COPYING', 'NOTICE')):
                texts.setdefault(path.read_text(errors='replace').strip(), []).append(label)
    names.append(f'Rust standard library {RUST}: MIT OR Apache-2.0, and the licences of its packages below')
    for label, text in fetch_rust.library_notices(target):
        texts.setdefault(text, []).append(label)
    blocks = [f'{"=" * 78}\n{", ".join(sorted(set(users)))}\n\n{text}\n' for text, users in texts.items()]
    return 'Rust crates in this program\n\n' + '\n'.join(names) + '\n\n' + '\n'.join(blocks)


def unpack_source(name, source):
    """Unpacks and patches the source of a program."""
    spec = PROGRAMS[name]
    base.unpack(base.fetch(spec['archives'][0], ARCHIVES), source)
    for archive in spec['archives'][1:]:
        (source / 'vendor').mkdir(exist_ok=True)
        base.unpack(base.fetch(archive, ARCHIVES), source / 'vendor' / archive.rsplit('-', 1)[0])
    for folder, patches in spec['patches'].items():
        for patch in patches:
            base.run(['patch', '-p1', '--fuzz=0', '-i', PATCHES / patch], source / folder)


def prepare(name, work):
    """The source of a program below work, ready to be compiled. Returns the folder."""
    source, prepared = work / 'source', work / 'prepared'
    # Go on where an interrupted build of the same recipe stopped. Compiling takes long.
    if not prepared.is_file() or prepared.read_text() != recipe(name):
        if work.exists():
            shutil.rmtree(work)
        work.mkdir(parents=True)
        unpack_source(name, source)
        prepared.write_text(recipe(name))
    return source


def compile_program(name, work, target):
    """Builds one program below work. Returns its source folder, the program and its cargo environment."""
    spec, source = PROGRAMS[name], prepare(name, work)
    env, private = environment(work, target)
    profile = spec['profile']
    if target == HOST:
        # Only for tests, so no slow link-time optimisation.
        env.update({f'CARGO_PROFILE_{profile.upper()}_LTO': 'off', f'CARGO_PROFILE_{profile.upper()}_CODEGEN_UNITS': '16'})
    base.run(['cargo', 'build', '--locked', '--profile', profile, '--target', target, '--bin', name, *spec['cargo']],
             source, env)
    program = work / 'target' / target / profile / name
    if target == ANDROID:
        base.run([base.LLVM / 'bin/llvm-strip', '--strip-all', program], work)
        content = program.read_bytes()
        for path in private:
            if path in content:
                raise SystemExit(f'The path {os.fsdecode(path)} is compiled into {name}')
    return source, program, env


def recipe(name):
    spec = PROGRAMS[name]
    files = [Path(__file__), Path(base.__file__), base.NDK / 'source.properties',
             Path(fetch_rust.__file__), *(PATCHES / p for patches in spec['patches'].values() for p in patches)]
    return hashlib.sha256(json.dumps([ABI, RUST, *(base.sha(p) for p in files)]).encode()).hexdigest()


def build(name):
    out, work, stamp = base.BUILD / name, base.BUILD / f'{name}-work', recipe(name)
    if base.current(out, stamp):
        print(f'Packaged {name} is up to date')
        return
    source, program, env = compile_program(name, work, ANDROID)
    stage, spec = work / 'bundle', PROGRAMS[name]
    if stage.exists():
        shutil.rmtree(stage)
    library = stage / f'jniLibs/{ABI}/libfilexplorer_{name}.so'
    library.parent.mkdir(parents=True)
    shutil.copyfile(program, library)
    assets = stage / f'assets/filexplorer-{name}'
    (assets / 'notices').mkdir(parents=True)
    shutil.copyfile(source / spec['licence'], assets / f'notices/{name}-licence.txt')
    (assets / f'notices/{name}-crates.txt').write_text(crate_notices(source, env, spec, ANDROID))
    lines = [f'Packaged {name}, changed for FileXplorer. Build recipe: shell-runtime/tools/build_fish.py, Rust {RUST}.']
    lines += [f'Source: {ARCHIVES[a][0][0]} sha256 {ARCHIVES[a][1]}' for a in spec['archives']]
    lines += [f'Source: {urls[0]} sha256 {digest}' for urls, digest in fetch_rust.SOURCES.values()]
    lines += [f'Patch: shell-runtime/patches/{p} sha256 {base.sha(PATCHES / p)}'
              for patches in spec['patches'].values() for p in patches]
    (assets / f'notices/{name}-sources.txt').write_text('\n'.join(lines) + '\n')
    if name == 'atuin':
        (assets / 'atuin.fish').write_text((source / 'crates/atuin/src/shell/atuin.fish').read_text() + BINDINGS)
    base.finish(stage, out, stamp)
    shutil.rmtree(work)
    print(f'Built packaged {name}', base.sha(out / library.relative_to(stage)))


def build_host(folder, names):
    folder.mkdir(parents=True, exist_ok=True)
    for name in names:
        work = base.BUILD / f'{name}-host-work'
        source, program, _ = compile_program(name, work, HOST)
        shutil.copy(program, folder / name)
        if name == 'atuin':
            (folder / 'atuin.fish').write_text((source / 'crates/atuin/src/shell/atuin.fish').read_text() + BINDINGS)
        shutil.rmtree(work)
        print(f'Built {folder / name}')


def main(args):
    if args == ['--fetch']:
        for archives in (ARCHIVES, fetch_rust.ARCHIVES, fetch_rust.SOURCES):
            for name in archives:
                base.fetch(name, archives)
    elif len(args) >= 2 and args[0] == '--host' and set(args[2:]) <= set(PROGRAMS):
        build_host(Path(args[1]).resolve(), args[2:] or PROGRAMS)
    elif not set(args) <= set(PROGRAMS):
        raise SystemExit(__doc__)
    elif not base.NDK.is_dir():
        raise SystemExit(f'Android NDK {base.NDK_VERSION} not found at {base.NDK}')
    else:
        for name in args or PROGRAMS:
            build(name)


if __name__ == '__main__':
    main(sys.argv[1:])
