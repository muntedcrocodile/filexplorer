#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Pack the complete source of the packaged programs into one file, for a release.

  collect_sources.py FILE.tar

The file holds the pinned original archives, the files of Alpine's package recipes that the build uses and
checks, every Rust crate for Android that the lock files of fish and atuin name, the source of Rust's
standard library, Mozilla's certificate file with the script that makes our list of certificates from it,
and shell-runtime with our patches and build scripts, as it is in the commit that is
checked out. Two runs give the same bytes. The Android SDK is not needed.
The compilers are not in it: they are tools, pinned in fetch_rust.py and by the version of the Android NDK.
The helper functions that clang adds to C programs (compiler-rt) come with the NDK. Their licence, Apache
2.0 with the LLVM exception, asks for neither their source nor a notice in compiled programs.
"""
import io, os, shutil, subprocess, sys, tarfile
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_fish, build_image, build_linux, fetch_rust  # noqa: E401,E402
import common as base  # noqa: E402

# The Linux system has the certificates as curl converts them. These are what they are made from:
#   perl mk-ca-bundle.pl -n FILE.pem     beside certdata.txt. Only the date at the top differs.
# Its first lines name the SHA-256 of certdata.txt and the version of the script. Change all three together.
CERTIFICATES = {
    f'certdata-{build_image.CERTIFICATES}.txt': (
        ('https://raw.githubusercontent.com/mozilla-firefox/firefox/6fa1b15d2bfca8e1bef7516890dec7ae48f4c756/'
         'security/nss/lib/ckfw/builtins/certdata.txt',),
        '6d177e33ab54b338edfee24dc3868585833636716a320a725137ab4a15927292'),
    'mk-ca-bundle-1.35.pl': (
        ('https://raw.githubusercontent.com/curl/curl/cd47e92fdbfb09515fc6c0c1a0f8ad42a1b9e4f4/scripts/mk-ca-bundle.pl',),
        '47e4d1ecaf71c6737cdd16c4aa967644e3de1e29a0a9c005b60ba4dd9dd51e0c'),
}


def committed(root, folder):
    """The files of a folder in the commit that is checked out: names, contents and whether they can be run."""
    def git(*args):
        return subprocess.check_output(['git', '-C', root, *args])
    if git('status', '--porcelain', '--', folder):
        raise SystemExit(f'{folder} is not as in the commit. Commit or remove the changes first.')
    found = {}
    for line in git('ls-tree', '-r', '-z', 'HEAD', '--', folder).decode().split('\0')[:-1]:
        (mode, _, blob), name = line.split('\t')[0].split(), line.split('\t', 1)[1]
        if mode not in ('100644', '100755'):
            raise SystemExit(f'{name} is a link or no file')
        found[name] = git('cat-file', 'blob', blob), mode == '100755'
    return found


def crates(work):
    """Downloads the locked crates into a folder of their own. Returns names and files."""
    found = {}
    for name in build_fish.PROGRAMS:
        source = work / name / 'source'
        source.parent.mkdir()
        build_fish.unpack_source(name, source)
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
    own = committed(base.ROOT, 'shell-runtime')
    build_image.fetch_all()
    files = {}
    pem = base.fetch(f'cacert-{build_image.CERTIFICATES}.pem', build_image.ARCHIVES).read_text()
    if f'## SHA256: {CERTIFICATES[f"certdata-{build_image.CERTIFICATES}.txt"][1]}\n' not in pem:
        raise SystemExit('The certificates are made from another certdata.txt. Update CERTIFICATES.')
    for archives in (base.ARCHIVES, CERTIFICATES, build_fish.ARCHIVES, fetch_rust.SOURCES, build_image.ARCHIVES, build_linux.ARCHIVES):
        for name in archives:
            if name != build_linux.HOST_IMAGE:  # only for tests
                files[f'archives/{name}'] = base.fetch(name, archives)
    for name in build_image.RECIPES:
        # Not the archive as it was downloaded: only the contents of these files are checked.
        for file, content in build_image.recipe_files(name).items():
            own[f'aports-{build_image.APORTS[:12]}/main/{name}/{file}'] = content, False
    work = base.BUILD / 'sources-work'
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    files.update(crates(work))
    packed = {name: (path, os.access(path, os.X_OK)) for name, path in files.items()} | own
    part = target.with_name(target.name + '.part')
    with tarfile.open(part, 'w', format=tarfile.PAX_FORMAT) as archive:
        for name, (content, runs) in sorted(packed.items()):
            content = content if isinstance(content, bytes) else content.read_bytes()
            entry = tarfile.TarInfo(name)
            entry.size, entry.mtime, entry.mode = len(content), build_image.DATE, 0o755 if runs else 0o644
            archive.addfile(entry, io.BytesIO(content))
    part.replace(target)
    shutil.rmtree(work)
    print(f'Packed {len(packed)} files, {target.stat().st_size} bytes, sha256 {base.sha(target)}')


if __name__ == '__main__':
    if len(sys.argv) != 2 or sys.argv[1].startswith('-'):
        raise SystemExit(__doc__)
    main(Path(sys.argv[1]).resolve())
