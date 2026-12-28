#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build the small Linux system for the Linux terminal: the programs of Alpine Linux's base system for
arm64, compiled from pinned sources with the Android NDK's clang.

No program from Alpine's servers is used. From Alpine's package recipes come only texts: patches, the
settings of busybox, base files such as /etc/profile, and the public keys of the package servers. The
packages keep Alpine's names and versions, so that "apk add" can install more from Alpine's servers.

  build_image.py            build build/image/image.tar if missing or out of date. build_linux.py does this itself.
  build_image.py --fetch    download the sources only

An interrupted build goes on with the step that was cut off.
Needs gcc, make, perl, patch, bash and fakeroot on this machine.
"""
import glob, hashlib, http.client, io, json, os, re, shutil, subprocess, sys, tarfile, time, urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))
import authored_terminfo as authored  # noqa: E402
import common as base  # noqa: E402

ALPINE = '3.25.1'
BRANCH = 'v' + ALPINE.rpartition('.')[0]
MUSL, ZLIB, OPENSSL, BUSYBOX, APK = '1.2.6', '1.4', '3.5.10', '1.38.0', '3.0.15'
CERTIFICATES = '2026-12-03'
TARGET = 'aarch64-linux-musl'
DATE = 1766700000  # of every file, and what programs see as their build time
JOBS = str(min(4, os.cpu_count() or 1))

# Alpine keeps the archives of others that it builds. Used when their own site is down.
DISTFILES = f'https://distfiles.alpinelinux.org/distfiles/{BRANCH}'
ARCHIVES = {
    f'musl-{MUSL}.tar.gz': ((f'https://musl.libc.org/releases/musl-{MUSL}.tar.gz',
                             f'{DISTFILES}/musl-{MUSL}.tar.gz'),
                            'd585fd3b613c66151fc3249e8ed44f77020cb5e6c1e635a616d3f9f82460512a'),
    f'zlib-{ZLIB}.tar.gz': ((f'https://zlib.net/zlib-{ZLIB}.tar.gz', f'{DISTFILES}/zlib-{ZLIB}.tar.gz'),
                            '02dd159783677a749c04adbdd02b55b8a2bcc7e054f51b76b549199a916ad584'),
    f'openssl-{OPENSSL}.tar.gz': ((f'https://www.openssl.org/source/openssl-{OPENSSL}.tar.gz',
                                   f'https://github.com/openssl/openssl/releases/download/openssl-{OPENSSL}/openssl-{OPENSSL}.tar.gz'),
                                  '809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03'),
    f'busybox-{BUSYBOX}.tar.bz2': ((f'https://busybox.net/downloads/busybox-{BUSYBOX}.tar.bz2',
                                    f'{DISTFILES}/busybox-{BUSYBOX}.tar.bz2'),
                                   '34f9ea6ff8636f2c9241153b9114eefa9e65674a45318ae1ef95bb5f31c53bb2'),
    f'apk-tools-v{APK}.tar.gz': ((f'https://gitlab.alpinelinux.org/alpine/apk-tools/-/archive/v{APK}/apk-tools-v{APK}.tar.gz',
                                  f'{DISTFILES}/apk-tools-v{APK}.tar.gz'),
                                 '98dc1c6b1dc502e720e8e083e55ec12729e72e218873f0fb1c586b94e6170fa5'),
    f'cacert-{CERTIFICATES}.pem': ((f'https://curl.se/ca/cacert-{CERTIFICATES}.pem',),
                                   'e356a5219f234da64b8589947e3a6f1ed9fc0906358c8d354d804bf3c0ff2f12'),
    'ncurses-6.6.tar.gz': base.ARCHIVES['ncurses-6.6.tar.gz'],
}
# Two lists that Alpine's recipe for the base files takes from Debian.
NETBASE = '6.4'
for _name, _digest in (('protocols', '4959498abbadaa1e50894a266f8d0d94500101cfe5b5f09dcad82e9d5bdfab46'),
                       ('services', 'f6183055fd949f9c53d49ee620f85d0150123ea691d25ed1bba0c641b4ee2f48')):
    ARCHIVES[f'netbase-{NETBASE}-{_name}'] = ((f'https://salsa.debian.org/md/netbase/-/raw/v{NETBASE}/etc/{_name}',), _digest)
# The kernel's own interface as header files, text only. Those of the NDK are changed for Android's libc.
KERNEL_HEADERS = 'linux-libc-dev-arm64-cross_6.12.38-1cross1_all.deb'
ARCHIVES[KERNEL_HEADERS] = (
    (f'https://deb.debian.org/debian/pool/main/c/cross-toolchain-base/{KERNEL_HEADERS}',
     f'https://snapshot.debian.org/archive/debian/20250801T000000Z/pool/main/c/cross-toolchain-base/{KERNEL_HEADERS}'),
    'fd77c13fedf057038732ef1c4fc06edd753d08092fd5f92c4629551f1f69870f')
# Alpine's package recipes at this commit. The server packs an archive for each request, so the pinned
# value is that of the names and contents of the files, see recipe_files().
APORTS = '62d3348bd861a4c1b712799a830d485b33657803'
RECIPES = {
    'alpine-base': 'af165446ec3911cc8c92b3b611d5a281fa86e4a82714bdcae4055386217b0523',
    'alpine-baselayout': 'c0ca9b683da093aab0a59489eaa694b425b5d54fe310dce491eb5a87736fd524',
    'alpine-keys': 'e63d2f62d42ab993ed47769a08fa6c590d613b0003d6cb1ac9258d3be51f4864',
    'apk-tools': '5b0a68bdec905073f63cc396f1f78035a73c6fa6d1c45fef890d8119e759f395',
    'busybox': 'd8897448ac88d9cb125a057abf2cd60b17e3230aa3f00cc1f3e5553aa186da70',
    'musl': '9811ac7404cdca8eab1f4e0c7c9f74582e2a51ba4dbf7648ece2b44c14abe420',
    'openssl': 'f8cbb8ba7a96bd91a3add4453a48c5de307d2225d655981f581edb0ea595164f',
}
INSTALLED = ['alpine-baselayout', 'alpine-keys', 'alpine-release', 'apk-tools', 'busybox', 'busybox-binsh',
             'ssl_client', 'ncurses-terminfo-base']
TERMINALS = 'ansi,dumb,linux,screen,screen-256color,tmux,tmux-256color,vt100,vt220,xterm,xterm-color,xterm-256color'
CFLAGS = '-Os -fstack-protector-strong -D_FORTIFY_SOURCE=2 -Wformat -fno-ident'
LDFLAGS = '-Wl,--as-needed,-O1,-z,relro,-z,now,-z,max-page-size=16384'


def recipe_path(name):
    return base.CACHE / f'aports-{APORTS[:12]}-{name}.tar.gz'


def recipe_files(name):
    """The files of Alpine's recipe for a package: names and contents."""
    path = recipe_path(name)
    urls = (f'https://gitlab.alpinelinux.org/alpine/aports/-/archive/{APORTS}/aports-{APORTS}.tar.gz?path=main/{name}',
            f'https://codeload.github.com/alpinelinux/aports/tar.gz/{APORTS}')  # the mirror packs all recipes
    for attempt in range(4):
        url = urls[attempt % 2]
        if not path.is_file():
            base.CACHE.mkdir(parents=True, exist_ok=True)
            try:
                with urllib.request.urlopen(url, timeout=60) as source:
                    content = source.read()
            except (OSError, http.client.HTTPException) as error:  # the server is sometimes too slow
                print(f'{url}: {error!r}', file=sys.stderr)
                time.sleep(20 * attempt)
                continue
            part = path.with_name(path.name + '.part')
            part.write_bytes(content)
            part.replace(path)
        files = {}
        try:
            with tarfile.open(path) as archive:
                for member in archive:
                    if member.isfile() and member.name.split('/', 1)[1].startswith(f'main/{name}/'):
                        files[member.name.split('/', 3)[3]] = archive.extractfile(member).read()
        except (tarfile.TarError, EOFError, IndexError):
            files = {}
        digests = {file: hashlib.sha256(content).hexdigest() for file, content in files.items()}
        if hashlib.sha256(json.dumps(digests, sort_keys=True).encode()).hexdigest() == RECIPES[name]:
            break
        path.unlink()
    else:
        raise SystemExit(f'Alpine\'s recipe for {name} could not be downloaded with the pinned contents')
    return files


def fetch_all():
    for name in ARCHIVES:
        base.fetch(name, ARCHIVES)
    for name in RECIPES:
        recipe_files(name)


class Build:
    def __init__(self, work):
        self.work = work
        self.sysroot, self.tools, self.host = work / 'sysroot', work / 'tools', work / 'host'
        self.aports, self.packages, self.repository = work / 'aports', work / 'packages', work / 'repository'
        env = {k: v for k, v in os.environ.items() if k in ('PATH', 'HOME', 'TMPDIR', 'LD_LIBRARY_PATH', 'LD_PRELOAD')
               or k.startswith('FAKEROOT')}
        self.env = dict(env, LC_ALL='C.UTF-8', TZ='UTC', SOURCE_DATE_EPOCH=str(DATE),
                        PATH=f'{self.tools}/bin:{os.environ["PATH"]}')
        self.cross = dict(CC=f'{TARGET}-cc', AR=f'{TARGET}-ar', RANLIB=f'{TARGET}-ranlib')

    def run(self, args, folder=None, **env):
        base.run(args, folder or self.work, dict(self.env, **env))

    def source(self, name, folder=None):
        folder = self.work / (folder or name.split('-')[0])
        if folder.exists():
            shutil.rmtree(folder)
        base.unpack(base.fetch(name, ARCHIVES), folder)
        return folder

    def patch(self, folder, *patches):
        for patch in patches:
            self.run(['patch', '-p1', '-N', '-i', patch], folder)

    # ---- steps, in this order

    def step_toolchain(self):
        """The NDK's clang with a small folder of its own, because the NDK has none for musl."""
        for folder in (self.sysroot, self.tools, self.aports):
            if folder.exists():
                shutil.rmtree(folder)
        clang = Path(sorted(glob.glob(str(base.LLVM / 'lib/clang/*')))[-1])
        resources, include = self.tools / 'resources', self.sysroot / 'usr/include'
        for folder in (self.tools / 'bin', resources / 'include/sys', resources / 'lib/linux', include, self.sysroot / 'lib'):
            folder.mkdir(parents=True)
        for header in (clang / 'include').iterdir():
            (resources / 'include' / header.name).symlink_to(header)
        # clang's stdatomic.h in the NDK expects this header of Android's libc.
        (resources / 'include/sys/cdefs.h').write_text(
            '#pragma once\n#ifdef __cplusplus\n#define __BEGIN_DECLS extern "C" {\n#define __END_DECLS }\n'
            '#else\n#define __BEGIN_DECLS\n#define __END_DECLS\n#endif\n')
        # The helper library for arm64 calls no libc, so it serves here too. musl starts programs
        # through init_array and needs nothing in crtbegin and crtend.
        shutil.copyfile(clang / 'lib/linux/libclang_rt.builtins-aarch64-android.a',
                        resources / 'lib/linux/libclang_rt.builtins-aarch64.a')
        (self.tools / 'empty.c').write_text('')
        for part in ('crtbegin', 'crtend'):
            self.run([base.LLVM / 'bin/clang', f'--target={TARGET}', '-c', '-o',
                      resources / f'lib/linux/clang_rt.{part}-aarch64.o', self.tools / 'empty.c'])
        # All paths of this machine are in this script and not in the options, which some programs keep.
        compiler = self.tools / f'bin/{TARGET}-cc'
        compiler.write_text(
            f'#!/bin/sh\nexec "{base.LLVM}/bin/clang" --target={TARGET} --sysroot="{self.sysroot}" -mno-outline-atomics '
            f'-resource-dir "{resources}" -rtlib=compiler-rt -unwindlib=none -fuse-ld=lld -Wno-unused-command-line-argument '
            f'-ffile-prefix-map="{self.work}"=/build -ffile-prefix-map="{base.LLVM}"=/ndk "$@"\n')
        compiler.chmod(0o755)
        for tool in ('ar', 'nm', 'ranlib', 'strip', 'objcopy', 'objdump', 'readelf'):
            (self.tools / f'bin/{TARGET}-{tool}').symlink_to(base.LLVM / f'bin/llvm-{tool}')
        (self.tools / f'bin/{TARGET}-ld').symlink_to(base.LLVM / 'bin/ld.lld')
        # A Debian package is an ar archive: names and sizes in lines of 60 bytes, then the contents.
        package, at = base.fetch(KERNEL_HEADERS, ARCHIVES).read_bytes(), 8
        while not package[at:].startswith(b'data.tar.xz'):
            size = int(package[at + 48:at + 58])
            at += 60 + size + size % 2
        prefix = './usr/aarch64-linux-gnu/include/'
        with tarfile.open(fileobj=io.BytesIO(package[at + 60:at + 60 + int(package[at + 48:at + 58])])) as headers:
            for member in headers:
                if member.isfile() and member.name.startswith(prefix):
                    member.name = member.name.removeprefix(prefix)
                    headers.extract(member, include, filter='data')
        for name in RECIPES:
            (self.aports / name).mkdir(parents=True)
            for file, content in recipe_files(name).items():
                if '/' in file or file in ('.', '..'):
                    raise SystemExit(f'{name}: unexpected file {file}')
                (self.aports / name / file).write_bytes(content)

    def step_musl(self):
        source, recipe = self.source(f'musl-{MUSL}.tar.gz'), self.aports / 'musl'
        listed = re.search(r'^source="(.*?)"', (recipe / 'APKBUILD').read_text(), re.S | re.M)[1].split()
        self.patch(source, *(recipe / name for name in listed if name.endswith('.patch')))
        self.run(['./configure', f'--target={TARGET}', '--prefix=/usr', '--sysconfdir=/etc'], source, **self.cross,
                 CFLAGS='-fno-ident', LDFLAGS='-Wl,-soname,libc.musl-aarch64.so.1 -Wl,-z,max-page-size=16384')
        self.run(['make', f'-j{JOBS}'], source)
        self.run(['make', f'DESTDIR={self.sysroot}', 'install'], source)
        library = self.sysroot / 'lib/ld-musl-aarch64.so.1'
        (self.sysroot / 'usr/lib/libc.so').replace(library)
        (self.sysroot / 'lib/libc.musl-aarch64.so.1').unlink(missing_ok=True)
        (self.sysroot / 'lib/libc.musl-aarch64.so.1').symlink_to(library.name)
        (self.sysroot / 'usr/lib/libc.so').symlink_to('../../lib/' + library.name)

    def step_zlib(self):
        source = self.source(f'zlib-{ZLIB}.tar.gz')
        self.run(['./configure', '--prefix=/usr', '--shared', '--disable-crcvx'], source, **self.cross, CHOST=TARGET,
                 CFLAGS=CFLAGS + ' -O2', LDFLAGS=LDFLAGS)
        self.run(['make', f'-j{JOBS}'], source)
        self.run(['make', f'DESTDIR={self.sysroot}', 'install'], source)

    def step_openssl(self):
        source = self.source(f'openssl-{OPENSSL}.tar.gz')
        self.patch(source, self.aports / 'openssl/auxv.patch')
        self.run(['perl', './Configure', 'linux-aarch64', '--prefix=/usr', '--libdir=lib', '--openssldir=/etc/ssl',
                  'enable-ktls', 'shared', *'no-zlib no-async no-comp no-idea no-mdc2 no-rc5 no-ec2m no-ssl3 no-seed '
                  'no-weak-ssl-ciphers no-tests no-docs'.split(), *CFLAGS.split(), '-O2', LDFLAGS, '-Wa,--noexecstack'],
                 source, **self.cross)
        self.run(['make', f'-j{JOBS}'], source)
        self.run(['make', f'DESTDIR={self.sysroot}', 'install_sw', 'install_ssldirs'], source)

    def step_busybox(self):
        source, recipe = self.source(f'busybox-{BUSYBOX}.tar.bz2'), self.aports / 'busybox'
        self.patch(source, *sorted(recipe.glob('00*.patch')))
        # Alpine's settings without login records, which need two more libraries, and without tc, which
        # does not compile with recent kernel headers.
        config = (recipe / 'busyboxconfig').read_text()
        config = re.sub(r'^CONFIG_CROSS_COMPILER_PREFIX=.*', 'CONFIG_CROSS_COMPILER_PREFIX=""', config, flags=re.M)
        for option in ('CONFIG_FEATURE_UTMP', 'CONFIG_FEATURE_WTMP', 'CONFIG_TC'):
            config = re.sub(f'^{option}=y$', f'# {option} is not set', config, flags=re.M)
        (source / '.config').write_text(config)
        make = ['make', *(f'{name}={TARGET}-{tool}' for name, tool in
                          (('CC', 'cc'), ('AR', 'ar'), ('NM', 'nm'), ('STRIP', 'strip'), ('OBJCOPY', 'objcopy'))),
                f'LD={TARGET}-ld -m aarch64linux', 'HOSTCC=gcc', 'ARCH=arm64', f'CONFIG_EXTRA_CFLAGS={CFLAGS}',
                f'CONFIG_EXTRA_LDFLAGS={LDFLAGS}', 'SKIP_STRIP=y']
        # "yes" to nothing: every new option keeps its default.
        self.run(['sh', '-c', 'yes "" | "$@"', 'sh', *make, 'oldconfig'], source)
        self.run([*make, f'-j{JOBS}', 'busybox', 'busybox.links'], source)
        self.run([f'{TARGET}-cc', *CFLAGS.split(), LDFLAGS, '-o', 'ssl_client', recipe / 'ssl_client.c', '-lssl', '-lcrypto'],
                 source)

    def step_hosttools(self):
        """apk for this machine, which writes the packages and the package database, with its libraries, and tic."""
        if self.host.exists():
            shutil.rmtree(self.host)
        prefix = self.host / 'prefix'
        prefix.mkdir(parents=True)
        zlib = self.source(f'zlib-{ZLIB}.tar.gz', 'zlib-host')
        self.run(['./configure', f'--prefix={prefix}', '--static'], zlib, CC='gcc', CFLAGS='-O2 -fPIC')
        self.run(['make', f'-j{JOBS}', 'install'], zlib)
        ssl = self.source(f'openssl-{OPENSSL}.tar.gz', 'openssl-host')
        self.run(['perl', './Configure', 'linux-x86_64', f'--prefix={prefix}', '--libdir=lib', '--openssldir=/nonexistent',
                  *'no-shared no-module no-apps no-tests no-docs no-comp no-async no-legacy'.split(), '-O1'], ssl, CC='gcc')
        self.run(['make', f'-j{JOBS}', 'build_libs'], ssl)
        self.run(['make', 'install_dev'], ssl)
        authored.host_tools(base.fetch('ncurses-6.6.tar.gz'), self.host)

    def step_apk(self):
        prefix = self.host / 'prefix'
        script = '#!/bin/sh\ncase "$*" in\n*--cflags*openssl*|*--cflags*zlib*) echo "{0}";;\n*--libs*openssl*) echo "{1}";;\n*--libs*zlib*) echo "{2}";;\nesac\n'
        kinds = {
            'host': (script.format(f'-I{prefix}/include', f'{prefix}/lib/libssl.a {prefix}/lib/libcrypto.a -ldl -lpthread',
                                   f'{prefix}/lib/libz.a'), ['CC=gcc']),
            'arm64': (script.format('', '-lssl -lcrypto', '-lz'),
                      [f'CC={TARGET}-cc', f'AR={TARGET}-ar', f'LD={TARGET}-ld', f'CFLAGS={CFLAGS}', f'LDFLAGS={LDFLAGS}', 'ARCH=aarch64']),
        }
        for kind, (text, options) in kinds.items():
            source = self.source(f'apk-tools-v{APK}.tar.gz', f'apk-{kind}')
            self.patch(source, self.aports / 'apk-tools/repo-hash-sha1.patch')
            config = self.host / f'pkg-config-{kind}'
            config.write_text(text)
            config.chmod(0o755)
            self.run(['make', f'-j{JOBS}', 'LUA=no', 'ZSTD=no', 'SCDOC=true', f'PKG_CONFIG={config}', f'FULL_VERSION={APK}-r0',
                      'LIBDIR=/usr/lib', *options, 'compile'], source)

    def step_assemble(self):
        # Packages note the owner of each file, which has to be root.
        self.run(['fakeroot', sys.executable, '-B', Path(__file__).resolve(), '--assemble', self.work], FX_SHELL_BUILD=str(base.BUILD),
                 ANDROID_HOME=str(base.SDK))

    # ---- inside fakeroot

    def apk(self, *args):
        self.run([self.work / 'apk-host/src/apk', *args], LD_LIBRARY_PATH=':'.join(
            [str(self.work / 'apk-host/src'), *filter(None, [self.env.get('LD_LIBRARY_PATH')])]))

    def package(self, name, version, licence, origin, depends='', provides='', options=()):
        root = self.packages / name
        root.mkdir(parents=True, exist_ok=True)
        info = dict(name=name, version=version, arch='aarch64', license=licence, origin=origin,
                    description=f'{name}, built from source by FileXplorer',
                    url='https://github.com/muntedcrocodile/filexplorer', depends=depends, provides=provides)
        self.apk('mkpkg', '--compat', '3.0.0', '-F', root, '-o', self.repository / f'{name}-{version}.apk',
                 *(word for key, value in info.items() if value for word in ('-I', f'{key}:{value}')), *options)

    def add(self, package, source, path, mode=0o644, strip=False):
        target = self.packages / package / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        target.chmod(mode)
        if strip:
            self.run([f'{TARGET}-strip', '--strip-unneeded', target])

    def link(self, package, path, to):
        target = self.packages / package / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.symlink_to(to)

    def variable(self, name, key):
        """A fixed value in one of Alpine's recipes."""
        return re.search(rf'^{key}=(\S+)$', (self.aports / name / 'APKBUILD').read_text(), re.M)[1]

    def assemble(self):
        os.umask(0o022)
        for folder in (self.packages, self.repository):
            if folder.exists():
                shutil.rmtree(folder)
            folder.mkdir()
        libc, lib, busybox = 'so:libc.musl-aarch64.so.1', self.sysroot / 'usr/lib', self.aports / 'busybox'
        release = lambda name: 'r' + self.variable(name, 'pkgrel')  # noqa: E731

        self.add('musl', self.sysroot / 'lib/ld-musl-aarch64.so.1', 'lib/ld-musl-aarch64.so.1', 0o755, strip=True)
        self.link('musl', 'lib/libc.musl-aarch64.so.1', 'ld-musl-aarch64.so.1')
        self.package('musl', f'{MUSL}-{release("musl")}', 'MIT', 'musl', provides=f'{libc}=1')

        self.add('zlib', lib / f'libz.so.{ZLIB}', f'usr/lib/libz.so.{ZLIB}', 0o755, strip=True)
        self.link('zlib', 'usr/lib/libz.so.1', f'libz.so.{ZLIB}')
        self.package('zlib', f'{ZLIB}-r0', 'Zlib', 'zlib', libc, f'so:libz.so.1={ZLIB}')

        self.add('libcrypto3', lib / 'libcrypto.so.3', 'usr/lib/libcrypto.so.3', 0o755, strip=True)
        for module in sorted((lib / 'ossl-modules').glob('*.so')):
            self.add('libcrypto3', module, f'usr/lib/ossl-modules/{module.name}', 0o755, strip=True)
        self.add('libcrypto3', self.sysroot / 'etc/ssl/openssl.cnf', 'etc/ssl/openssl.cnf')
        (self.packages / 'libcrypto3/etc/ssl/certs').mkdir()
        self.package('libcrypto3', f'{OPENSSL}-r0', 'Apache-2.0', 'openssl', libc, 'so:libcrypto.so.3=3')
        self.add('libssl3', lib / 'libssl.so.3', 'usr/lib/libssl.so.3', 0o755, strip=True)
        self.package('libssl3', f'{OPENSSL}-r0', 'Apache-2.0', 'openssl',
                     f'libcrypto3={OPENSSL}-r0 {libc} so:libcrypto.so.3', 'so:libssl.so.3=3')

        version, built = f'{BUSYBOX}-{release("busybox")}', self.work / 'busybox'
        links = [line for line in (built / 'busybox.links').read_text().split('\n') if line]
        self.add('busybox', built / 'busybox', 'bin/busybox', 0o755, strip=True)
        self.add('busybox', busybox / 'securetty', 'etc/securetty')
        listed = self.packages / 'busybox/etc/busybox-paths.d/busybox'
        listed.parent.mkdir()
        listed.write_text(''.join(line.removeprefix('/') + '\n' for line in links))
        self.package('busybox', version, 'GPL-2.0-only', 'busybox', libc, f'cmd:busybox={version}',
                     [*(word for kind in ('post-install', 'post-upgrade', 'trigger')
                        for word in ('-s', f'{kind}:{busybox}/busybox.{kind}')),
                      '-t', '/bin /usr/bin /sbin /usr/sbin /lib/modules/* /usr/lib/modules/*'])
        self.link('busybox-binsh', 'bin/sh', '/bin/busybox')
        self.package('busybox-binsh', version, 'GPL-2.0-only', 'busybox', f'busybox={version}', f'/bin/sh cmd:sh={version}')
        self.add('ssl_client', built / 'ssl_client', 'usr/bin/ssl_client', 0o755, strip=True)
        self.package('ssl_client', version, 'GPL-2.0-only', 'busybox', f'{libc} so:libcrypto.so.3 so:libssl.so.3',
                     f'cmd:ssl_client={version}')

        apk = self.work / 'apk-arm64/src'
        self.add('libapk', apk / f'libapk.so.{APK[0]}.0.0', 'usr/lib/libapk.so.3.0.0', 0o755, strip=True)
        self.package('libapk', f'{APK}-r0', 'GPL-2.0-only', 'apk-tools', f'{libc} so:libcrypto.so.3 so:libssl.so.3 so:libz.so.1',
                     f'libapk2={APK}-r0 so:libapk.so.3.0.0=3.0.0')
        self.add('apk-tools', apk / 'apk', 'sbin/apk', 0o755, strip=True)
        for folder in ('lib/apk/db', 'lib/apk/exec', 'etc/apk/keys', 'etc/apk/protected_paths.d', 'var/cache/apk'):
            (self.packages / 'apk-tools' / folder).mkdir(parents=True)
        self.package('apk-tools', f'{APK}-r0', 'GPL-2.0-only', 'apk-tools',
                     f'musl>=1.2.3_git20230424 libcrypto3>=3.5 libapk={APK}-r0 ca-certificates-bundle so:libapk.so.3.0.0 {libc}',
                     f'apk-tools3={APK}-r0 cmd:apk={APK}-r0')

        self.add('ca-certificates-bundle', base.fetch(f'cacert-{CERTIFICATES}.pem', ARCHIVES), 'etc/ssl/certs/ca-certificates.crt')
        self.link('ca-certificates-bundle', 'etc/ssl/cert.pem', 'certs/ca-certificates.crt')
        # Not newer than Alpine's package, so that "apk upgrade" replaces it.
        self.package('ca-certificates-bundle', '20261020-r0', 'MPL-2.0 AND MIT', 'ca-certificates')

        terminfo, source = self.packages / 'ncurses-terminfo-base/etc/terminfo', self.source('ncurses-6.6.tar.gz')
        terminfo.mkdir(parents=True)
        self.run([self.host / 'terminfo-tools/prefix/bin/tic', '-x', '-o', terminfo, '-e', TERMINALS,
                  source / 'misc/terminfo.src'], TERMINFO=str(terminfo))
        # tic writes other names of a terminal as hard links, which the app doesn't unpack.
        for path in sorted(terminfo.rglob('*')):
            if path.is_file() and path.stat().st_nlink > 1:
                content = path.read_bytes()
                path.unlink()
                path.write_bytes(content)
        self.package('ncurses-terminfo-base', '6.6_p20260101-r0', 'X11', 'ncurses')

        self.base_files()
        self.apk('mkndx', '--allow-untrusted', '-o', self.repository / 'Packages.adb', *sorted(self.repository.glob('*.apk')))
        self.root_folder(links)

    def base_files(self):
        """/etc and the empty folders, by the package() function of Alpine's own recipe."""
        recipe, sources = self.aports / 'alpine-baselayout', self.work / 'baselayout'
        if sources.exists():
            shutil.rmtree(sources)
        shutil.copytree(recipe, sources)
        for name in ('protocols', 'services'):
            shutil.copy(base.fetch(f'netbase-{NETBASE}-{name}', ARCHIVES), sources / name)
        whole, data = self.packages / 'alpine-baselayout', self.packages / 'alpine-baselayout-data'
        self.run(['bash', '-euc', '. "$1/APKBUILD" >/dev/null; cd "$srcdir"; build; cd "$srcdir"; package', 'bash', sources],
                 pkgname='alpine-baselayout', srcdir=str(sources), pkgdir=str(whole))
        for extra in ('lib/apk', 'usr/share/man/man7'):
            shutil.rmtree(whole / extra)
        (data / 'etc').mkdir(parents=True)
        for name in ('fstab group hostname hosts inittab nsswitch.conf modules mtab passwd profile protocols services shadow '
                     'shells sysctl.conf').split():
            (whole / 'etc' / name).rename(data / 'etc' / name)
        version = f'{self.variable("alpine-baselayout", "pkgver")}-r{self.variable("alpine-baselayout", "pkgrel")}'
        self.package(data.name, version, 'GPL-2.0-only', whole.name)
        self.package(whole.name, version, 'GPL-2.0-only', whole.name, f'{data.name}={version} /bin/sh')

        for key in sorted((self.aports / 'alpine-keys').glob('*.rsa.pub')):
            self.add('alpine-keys', key, f'usr/share/apk/keys/{key.name}')
            if key.name.endswith(('-58199dcc.rsa.pub', '-616ae350.rsa.pub')):  # those for arm64
                self.add('alpine-keys', key, f'etc/apk/keys/{key.name}')
        version = f'{self.variable("alpine-keys", "pkgver")}-r{self.variable("alpine-keys", "pkgrel")}'
        self.package('alpine-keys', version, 'MIT', 'alpine-keys')
        etc, name = self.packages / 'alpine-release/etc', self.packages / 'alpine-release/usr/lib/os-release'
        etc.mkdir(parents=True)
        name.parent.mkdir(parents=True)
        if self.variable('alpine-base', 'pkgver') != ALPINE:
            raise SystemExit(f'The recipes are not those of Alpine {ALPINE}')
        (etc / 'alpine-release').write_text(ALPINE + '\n')
        name.write_text(f'NAME="Alpine Linux"\nID=alpine\nVERSION_ID={ALPINE}\n'
                        'PRETTY_NAME="Alpine-compatible base built by FileXplorer"\nHOME_URL="https://alpinelinux.org/"\n')
        (etc / 'os-release').symlink_to('../usr/lib/os-release')
        self.package('alpine-release', f'{ALPINE}-r0', 'MIT', 'alpine-base', 'alpine-keys')

    def root_folder(self, links):
        root = self.work / 'root'
        if root.exists():
            shutil.rmtree(root)
        # apk looks up the owners of the files here, before it installs the same two files.
        (root / 'etc').mkdir(parents=True)
        for name in ('passwd', 'group'):
            shutil.copy(self.packages / 'alpine-baselayout-data/etc' / name, root / 'etc' / name)
        self.apk('--root', root, '--arch', 'aarch64', '--initdb', '--allow-untrusted', '--no-scripts', '--no-cache',
                 '--no-logfile', '--repositories-file', '/dev/null', '-X', self.repository / 'Packages.adb', 'add', *INSTALLED)
        # What busybox's own install script does. It cannot run here, because it is for arm64.
        for line in links:
            target = root / line.removeprefix('/')
            if not os.path.lexists(target):
                target.parent.mkdir(parents=True, exist_ok=True)
                target.symlink_to('/bin/busybox')
        (root / 'etc/apk/repositories').write_text(
            ''.join(f'https://cdn.alpinelinux.org/{BRANCH}/{part}\n' for part in ('main', 'community')))
        private = [os.fsencode(p) for p in (self.work, base.BUILD, base.ROOT, base.SDK)]
        for path in root.rglob('*'):
            if path.is_file() and not path.is_symlink() and any(p in path.read_bytes() for p in private):
                raise SystemExit(f'A path of this machine is in {path.relative_to(root)}')
        part = self.work / 'image.part'
        with tarfile.open(part, 'w', format=tarfile.USTAR_FORMAT) as archive:
            for path in sorted(root.rglob('*')):
                entry = archive.gettarinfo(path, str(path.relative_to(root)))
                entry.uid = entry.gid = 0
                entry.uname = entry.gname = ''
                entry.mtime = DATE
                archive.addfile(entry, io.BytesIO(path.read_bytes()) if entry.isfile() else None)
        part.replace(self.work / 'image.tar')


STEPS = ['toolchain', 'musl', 'zlib', 'openssl', 'busybox', 'hosttools', 'apk', 'assemble']


def recipe():
    files = [Path(__file__), Path(base.__file__), Path(authored.__file__), authored.verify_source(), authored.LOCK, base.NDK / 'source.properties']
    return hashlib.sha256(json.dumps([base.sha(p) for p in files]).encode()).hexdigest()


def build():
    """Returns the image, a tar archive, and builds it only if the recipe has changed."""
    out, work, stamp = base.BUILD / 'image', base.BUILD / 'image-work', recipe()
    try:
        if json.loads((out / 'complete.json').read_text()) == dict(recipe=stamp, image=base.sha(out / 'image.tar')):
            return out / 'image.tar'
    except (OSError, ValueError):
        pass
    missing = [tool for tool in ('gcc', 'make', 'perl', 'patch', 'bash', 'fakeroot') if not shutil.which(tool)]
    if missing:
        raise SystemExit('Not installed: ' + ', '.join(missing))
    prepared = work / 'prepared'
    if not prepared.is_file() or prepared.read_text() != stamp:
        if work.exists():
            shutil.rmtree(work)
        work.mkdir(parents=True)
        prepared.write_text(stamp)
    steps = Build(work)
    for step in STEPS:
        done = work / f'done-{step}'
        if not done.is_file():
            getattr(steps, f'step_{step}')()
            done.touch()
    if out.exists():
        shutil.rmtree(out)
    out.mkdir()
    (work / 'image.tar').replace(out / 'image.tar')
    (out / 'complete.json').write_text(json.dumps(dict(recipe=stamp, image=base.sha(out / 'image.tar'))) + '\n')
    shutil.rmtree(work)
    print('Built the Linux image', base.sha(out / 'image.tar'))
    return out / 'image.tar'


def source_lines():
    """Where everything in the image comes from, for the licence page."""
    lines = [f'{urls[0]} sha256 {digest}' for urls, digest in ARCHIVES.values()]
    lines += ['Patches, settings, base files and keys of Alpine Linux, folders ' + ', '.join(RECIPES) + ' in:',
              f'https://gitlab.alpinelinux.org/alpine/aports/-/tree/{APORTS}/main']
    return lines


if __name__ == '__main__':
    if sys.argv[1:2] == ['--assemble']:
        Build(Path(sys.argv[2])).assemble()
    elif sys.argv[1:] == ['--fetch']:
        fetch_all()
    elif not sys.argv[1:]:
        build()
    else:
        raise SystemExit(__doc__)
