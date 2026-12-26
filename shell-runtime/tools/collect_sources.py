#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Pack the complete source of the packaged programs into one file, for a release.

  collect_sources.py FILE.tar

The file holds the pinned original archives, Alpine's package recipes, every Rust crate for Android that
the lock files of fish and atuin name, and shell-runtime with our patches and build scripts. Two runs
give the same bytes. The Rust compiler is not in it: it is a tool, and its own archives are pinned in
fetch_rust.py.
"""
import io, os, shutil, sys, tarfile
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_fish, build_image, build_linux  # noqa: E401,E402
import build_zsh as base  # noqa: E402


def crates(work):
    """Downloads the locked crates into a folder of their own. Returns names and files."""
    found = {}
    for name in build_fish.PROGRAMS:
        source = build_fish.prepare(name, work / name)
        env, _ = build_fish.environment(work / name, build_fish.ANDROID)
        env['CARGO_HOME'] = str(work / 'cargo')
        base.run(['cargo', 'fetch', '--locked', '--target', build_fish.ANDROID], source, env)
    for path in sorted((work / 'cargo/registry/cache').glob('*/*.crate')):
        found[f'crates/{path.name}'] = path
    checkouts = work / 'cargo/git/checkouts'
    for path in sorted(checkouts.rglob('*')) if checkouts.is_dir() else []:
        inside = path.relative_to(checkouts)
        if path.is_file() and not path.is_symlink() and '.git' not in inside.parts and path.name != '.cargo-ok':
            found[f'crates-from-git/{inside}'] = path
    return found


def main(target):
    build_image.fetch_all()
    files = {}
    for archives in (base.ARCHIVES, build_fish.ARCHIVES, build_image.ARCHIVES, build_linux.ARCHIVES):
        for name in archives:
            if name != build_linux.HOST_IMAGE:  # only for tests
                files[f'archives/{name}'] = base.fetch(name, archives)
    for name in build_image.RECIPES:
        path = build_image.recipe_path(name)
        files[f'archives/{path.name}'] = path
    own = base.ROOT / 'shell-runtime'
    for path in sorted(own.rglob('*')):
        inside = path.relative_to(base.ROOT)
        if path.is_file() and inside.parts[1] != 'build' and '__pycache__' not in inside.parts:
            files[str(inside)] = path
    work = base.BUILD / 'sources-work'
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    files.update(crates(work))
    part = target.with_name(target.name + '.part')
    with tarfile.open(part, 'w', format=tarfile.PAX_FORMAT) as archive:
        for name, path in sorted(files.items()):
            entry = tarfile.TarInfo(name)
            entry.size, entry.mtime = path.stat().st_size, build_image.DATE
            entry.mode = 0o755 if os.access(path, os.X_OK) else 0o644
            archive.addfile(entry, io.BytesIO(path.read_bytes()))
    part.replace(target)
    shutil.rmtree(work)
    print(f'Packed {len(files)} files, {target.stat().st_size} bytes, sha256 {base.sha(target)}')


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1].startswith('-'):
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]).resolve())
