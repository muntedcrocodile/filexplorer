#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Install the Rust that build_fish.py needs, from pinned archives of the Rust project, without rustup.

  fetch_rust.py             install into build/rust and print the folder. build_fish.py does this itself.
"""
import json, shutil, subprocess, sys, tempfile
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import common as base  # noqa: E402

VERSION, DATE = '1.100.1', '2026-11-27'
HOST = 'x86_64-unknown-linux-gnu'
# From https://static.rust-lang.org/dist/channel-rust-1.100.1.toml
HASHES = {
    f'rustc-{VERSION}-{HOST}': 'e8e8f0a79da23a7526aea34f2da59e96ea8f51e4ef5e5a3831f71f41e63a495e',
    f'cargo-{VERSION}-{HOST}': 'f0a81f7ea2e3238e85fadb3b9f5bc03111ed368697a04dd350567f6ed836d638',
    f'rust-std-{VERSION}-{HOST}': '27c6ff8ce7d6a968dc98c74e0c214a92a1e7b61d7c2b027189040bc649a4bdc1',
    f'rust-std-{VERSION}-{base.TARGET}': {
        'aarch64-linux-android': 'd9daf1a486f35c2fa586ec6404c523bdbb45fc5de4bb491a7e5f8c0f6b798e64',
        'x86_64-linux-android': '2d102317b894f02d8624bec3905b17d7b6025e689b1cd8f697fa1eaedd7e84b5'}[base.TARGET],
}
ARCHIVES = {f'{name}.tar.xz': ((f'https://static.rust-lang.org/dist/{DATE}/{name}.tar.xz',), digest)
            for name, digest in HASHES.items()}


def install():
    """Returns the folder of the installed toolchain."""
    out, stamp = base.BUILD / 'rust', json.dumps(HASHES, sort_keys=True)
    if not (out / 'complete').is_file() or (out / 'complete').read_text() != stamp:
        if out.exists():
            shutil.rmtree(out)
        base.BUILD.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=base.BUILD) as temp:
            for archive in ARCHIVES:
                source = Path(temp) / archive.removesuffix('.tar.xz')
                base.unpack(base.fetch(archive, ARCHIVES), source)
                subprocess.run([source / 'install.sh', f'--prefix={out}', '--disable-ldconfig'],
                               check=True, stdout=subprocess.DEVNULL)
                shutil.rmtree(source)
        found = subprocess.check_output([out / 'bin/rustc', '--version'], text=True).split()[1]
        if found != VERSION:
            raise SystemExit(f'Rust {VERSION} is needed, this is {found}')
        (out / 'complete').write_text(stamp)
    return out


if __name__ == '__main__':
    print(install())
