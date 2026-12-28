#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Host test of restore-programs: whatever goes wrong, no name of a program that is not back leaves the list.

    python3 shell-runtime/tools/build_linux.py --host FOLDER
    python3 terminal/tools/restore_programs_host_test.py --linux FOLDER

The real script runs in the small Linux system under PRoot, with stand-ins for apk and
recommended-install that need no network. At each of their calls the script is made to fail or is
killed. Then it runs again without trouble and must finish the work.
"""
import argparse, os, shutil, subprocess, sys, tempfile
from pathlib import Path

ASSETS = Path(__file__).resolve().parents[1] / 'src/main/assets/filexplorer-terminal'
# Each call adds a line to "calls". At call number TROUBLE it fails or kills the script.
TROUBLE = '''#!/bin/sh
echo "${0##*/} $*" >>"$WORK/calls"
if [ "$(wc -l <"$WORK/calls")" = "$TROUBLE" ]; then
    [ "$HOW" = kill ] && kill -9 $PPID
    exit 1
fi
'''
APK = TROUBLE + '''case "$*" in
    *gone*) echo "  gone (no such package):"; exit 1 ;;
    *--simulate* | *--interactive*) ;;
    add*) shift; for name; do touch "$WORK/installed-$name"; done ;;
esac
'''
BUN = TROUBLE + 'mkdir -p /usr/local/bin; cp /bin/busybox /usr/local/bin/bun\n'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--linux', required=True, type=Path)
    linux = parser.parse_args().linux.resolve()
    with tempfile.TemporaryDirectory(prefix='fxrestore-', ignore_cleanup_errors=True) as folder:
        root = Path(folder).resolve()
        system, work, bin_ = root / 'system', root / 'work', root / 'bin'
        for path in (system, work, bin_):
            path.mkdir()
        subprocess.run(['tar', 'xf', linux / 'system.tar', '-C', system], check=True)
        shutil.copy(ASSETS / 'restore-programs', bin_)
        (bin_ / 'apk').write_text(APK)
        (bin_ / 'recommended-install').write_text(BUN)
        for path in bin_.iterdir():
            path.chmod(0o755)
        names = work / 'list'

        def run(answers, trouble=0, how='fail', arguments=()):
            (work / 'calls').unlink(missing_ok=True)
            command = [linux / 'proot', '-0', '--link2symlink', '--kill-on-exit', '-r', system, '-b', '/dev', '-b', '/proc',
                       '-b', root, '-w', '/', bin_ / 'restore-programs', *arguments]
            done = subprocess.run(command, input=answers, capture_output=True, text=True, timeout=60, env={
                'PROOT_LOADER': str(linux / 'proot_loader'), 'PROOT_TMP_DIR': str(root), 'WORK': str(work), 'HOW': how,
                'TROUBLE': str(trouble), 'FILEXPLORER_PROGRAMS': str(names), 'PATH': f'{bin_}:/usr/bin:/bin'})
            calls = (work / 'calls').read_text().splitlines() if (work / 'calls').exists() else []
            return done.returncode, done.stdout + done.stderr, calls

        def fresh():
            names.write_text('git\ngone\njq\n+bun\n')
            (system / 'usr/local/bin/bun').unlink(missing_ok=True)
            for path in work.glob('installed-*'):
                path.unlink()

        def back(name):
            return (system / 'usr/local/bin/bun').exists() if name == '+bun' else (work / f'installed-{name}').exists()

        # Without an answer, or with a no, nothing is asked of apk and nothing is lost.
        for answers in ('', 'n\n', 'what\n'):
            fresh()
            code, text, calls = run(answers)
            assert (code, calls, names.read_text()) == (0, [], 'git\ngone\njq\n+bun\n'), (text, calls)
        code, text, calls = run('y\n')
        assert not any(c.startswith('apk add git') for c in calls) and {'git', 'jq', '+bun'} <= set(names.read_text().split()), text

        fresh()
        code, text, calls = run('y\ny\n')
        assert code == 0 and not names.exists() and all(map(back, ('git', 'jq', '+bun'))), text
        assert 'no longer has gone' in text, text
        assert 'To install again: git gone jq and Bun\n' in text.split('[y/N]')[0], text
        tried = 0
        for how in ('fail', 'kill'):
            for trouble in range(1, len(calls) + 1):
                fresh()
                _, text, _ = run('y\ny\n', trouble, how)
                left = names.read_text().split() if names.exists() else []
                for name in ('git', 'jq', '+bun'):
                    assert back(name) or name in left, (how, trouble, name, left, text)
                code, text, _ = run('y\ny\n')
                assert code == 0 and not names.exists(), (how, trouble, text)
                assert all(back(n) for n in ('git', 'jq', '+bun')), (how, trouble, text)
                tried += 1

        fresh()
        code, text, calls = run('', arguments=['--forget'])
        assert code == 0 and not names.exists() and not calls, text
        code, text, calls = run('')
        assert code == 0 and 'No programs are missing' in text and not calls, text
    print(f'PASS  restore-programs, {tried} times interrupted')


if __name__ == '__main__':
    main()
