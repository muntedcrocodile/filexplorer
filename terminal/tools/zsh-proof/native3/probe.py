#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual PTY native2 controller evidence; expected conclusion: HANDOFF UNSOLVED."""
import argparse
from contextlib import contextmanager
import importlib.util
import os
from pathlib import Path
import shlex
import signal
import sys
import tempfile
import time

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('preserved_native2', HERE.parent/'native2/client.py')
native2 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(native2)
from controller import Controller, Rejected


def rejected(call):
    try:
        call()
    except Rejected:
        return
    raise AssertionError('operation should have been rejected')


def paused_expect(shell, needle, timeout=5):
    """Really leave control socket unread, not just delay a reducer callback."""
    deadline = time.monotonic() + timeout
    while needle not in shell.output:
        assert time.monotonic() < deadline, (needle, shell.output[-200:])
        shell.pump(.01, control=False)
    position = shell.output.index(needle) + len(needle)
    del shell.output[:position]


def settle(shell, controller, key):
    deadline = time.monotonic() + .05
    while time.monotonic() < deadline:
        shell.pump(.005)
    controller.drain(key)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--zsh', type=Path, required=True)
    parser.add_argument('--scratch', type=Path, required=True)
    args = parser.parse_args()
    executable = args.zsh.resolve(strict=True)
    args.scratch.mkdir(parents=True, exist_ok=True)
    counts = dict(cases=0, counterexamples=0)
    with tempfile.TemporaryDirectory(prefix='native3-', dir=args.scratch) as temporary:
        root = Path(temporary)

        @contextmanager
        def fixture(name, source_options=None, mode='emacs'):
            folder = root/name
            folder.mkdir()
            shells = {}
            try:
                for key in ('source', 'target'):
                    path = folder/key
                    path.mkdir()
                    shells[key] = native2.Shell(executable, path, mode=mode,
                                               **(source_options or {} if key == 'source' else {}))
                allowed = {key: (lambda a, p=str(s.root): a.logical.startswith(p+'/') and a.physical.startswith(p+'/'))
                           for key, s in shells.items()}
                c = Controller(shells, allowed)
                yield c, shells['source'], shells['target']
            finally:
                for key, shell in shells.items():
                    if 'c' not in locals() or not c.streams[key].closed:
                        shell.close()

        def run(name, test, counterexample=False, **options):
            with fixture(name, **options) as objects:
                test(*objects)
            counts['cases'] += 1
            if counterexample:
                counts['counterexamples'] += 1
                print('COUNTEREXAMPLE', name, flush=True)
            else:
                print('PASS', name, flush=True)

        def prepare(c, source, target):
            c.bootstrap('source')
            c.stage('target', target.initial)
            c.validate_source()
            assert c.owner == c.tab == 'source'
            assert c.explorer.physical == str(source.initial)
            assert c.retained == {'source', 'target'}
            assert c.naive_local_cas_would_accept()

        def ready(c, s, t):
            # Real READY has reached transport, but has not been accepted by this
            # controller. No request is allowed before version validation.
            rejected(lambda: c.command('source', 'NAV', 1, str(s.target).encode().hex()))
            c.streams['target'].version = 'unsupported-test-version'
            rejected(lambda: c.drain('target'))
            assert c.streams['target'].lost and not c.streams['target'].ready
            c.bootstrap('source')
            assert c.streams['source'].session == s.session
        run('supported-READY-required-before-request-and-binding', ready)

        def safe_refusal(c, s, t):
            prepare(c, s, t)
            rejected(c.commit)
            assert c.pending.state == 'BLOCKED_NATIVE_OWNERSHIP_OPERATION_MISSING'
            assert c.owner == c.tab == 'source' and len(c.retained) == 2
            s.line('print -r -- USER_STILL_LIVE')
        run('VALID-does-not-authorize-controller-handoff', safe_refusal)

        def user_race(c, s, t):
            prepare(c, s, t)
            epoch = c.pending.valid['epoch']
            s.send('print -r -- POST_VALID:')
            paused_expect(s, b'POST_VALID:')
            assert c.streams['source'].epoch == epoch  # controller has no new native event
            assert not c.naive_local_cas_would_accept()  # local write tracking helps here
            rejected(c.commit)
            s.send('"$PWD"\n')
            s.expect(os.fsencode('POST_VALID:'+str(s.initial))+b'\r\n')
            assert c.owner == 'source'
        run('input-after-VALID-invalidates-local-generation-and-remains-old-owned', user_race)

        def signal_race(c, s, t):
            s.line('TRAPUSR1() { builtin cd -- '+shlex.quote(str(s.target))+'; print -r -- SIGNAL_CD_DONE; }')
            prepare(c, s, t)
            epoch, generation = c.pending.valid['epoch'], c.pending.input_generation
            os.kill(s.pid, signal.SIGUSR1)
            paused_expect(s, b'SIGNAL_CD_DONE\r\n')
            assert os.readlink(f'/proc/{s.pid}/cwd') == str(s.target)
            assert c.inputs['source'].generation == generation
            assert c.streams['source'].epoch == epoch
            assert c.naive_local_cas_would_accept(), 'this is the actual counterexample'
            rejected(c.commit)
            settle(s, c, 'source')
            assert c.streams['source'].observation.physical == str(s.target)
            assert not c.naive_local_cas_would_accept()
        run('signal-cd-after-VALID-unread-CWD-defeats-local-CAS', signal_race, counterexample=True)

        def second_check(c, s, t):
            s.line('chpwd() { print -r -- CHPWD_EXECUTED; }; TRAPUSR1() { builtin cd -- '+shlex.quote(str(s.target))+'; }')
            prepare(c, s, t)
            # validate_source already did the second control round trip CHECK.
            assert c.pending.valid['kind'] == 'VALID'
            os.kill(s.pid, signal.SIGUSR1)
            paused_expect(s, b'CHPWD_EXECUTED\r\n')
            assert c.naive_local_cas_would_accept()
            assert os.readlink(f'/proc/{s.pid}/cwd') != c.explorer.physical
            rejected(c.commit)
        run('second-CHECK-does-not-close-signal-chpwd-commit-window', second_check, counterexample=True)

        def signal_read(c, s, t):
            s.line('TRAPUSR1() { print -r -- SIGNAL_READ_READY; IFS= read -r answer; print -r -- "SIGNAL_READ:$answer"; }')
            prepare(c, s, t)
            os.kill(s.pid, signal.SIGUSR1)
            paused_expect(s, b'SIGNAL_READ_READY\r\n')
            # HOST SCHEDULING ORACLE ONLY: output precedes read's tty setup.
            # Wait for the actual blocked read rather than race its setup flush.
            deadline = time.monotonic() + 3
            while True:
                syscall = Path(f'/proc/{s.pid}/syscall').read_text().split()
                if len(syscall) > 1 and syscall[0] == '0' and int(syscall[1], 0) == 0:
                    break
                assert time.monotonic() < deadline, 'trap did not reach blocked stdin read'
                s.pump(.005, control=False)
            assert c.naive_local_cas_would_accept()
            rejected(c.commit)
            s.send(b'live-after-VALID\r')  # actual terminal Enter while ZLE is active
            s.expect(b'SIGNAL_READ:live-after-VALID')
            assert c.owner == 'source'
        run('signal-started-read-after-VALID-is-live-with-unchanged-local-generation', signal_read, counterexample=True)

        def target_race(c, s, t):
            t.line('TRAPUSR1() { builtin cd -- '+shlex.quote(str(t.target))+'; print -r -- TARGET_CHANGED; }')
            prepare(c, s, t)
            os.kill(t.pid, signal.SIGUSR1)
            paused_expect(t, b'TARGET_CHANGED\r\n')
            assert os.readlink(f'/proc/{t.pid}/cwd') == str(t.target)
            assert c.naive_local_cas_would_accept()
            rejected(c.commit)
            settle(t, c, 'target')
            assert not c.naive_local_cas_would_accept()
        run('target-probe-can-change-before-unread-event-and-local-commit', target_race, counterexample=True)

        def queued(c, s, t):
            prepare(c, s, t)
            item = c.inputs['source'].enqueue('print -r -- QUEUED_OLD_OWNER\n', 'ime')
            assert item['owner'] == 'source' and not c.naive_local_cas_would_accept()
            rejected(c.commit)
            c.inputs['source'].flush()
            s.expect(b'QUEUED_OLD_OWNER\r\n')
            assert item['status'] == 'WRITTEN' and item['owner'] == 'source'
            assert not any(x['data'] == item['data'] for x in c.inputs['target'].records)
        run('queued-tty-intent-invalidates-before-write-and-never-reroutes', queued)

        def partial_write(c, s, t):
            prepare(c, s, t)
            original = os.write
            calls = 0
            def fail_after_prefix(fd, data):
                nonlocal calls
                if fd != s.fd:
                    return original(fd, data)
                calls += 1
                if calls == 1:
                    return original(fd, data[:2])  # real PTY received this prefix
                raise OSError(5, 'test-only write failure after actual partial write')
            os.write = fail_after_prefix
            try:
                try:
                    s.send('print -r -- MUST_NOT_REPLAY\n')
                    raise AssertionError('write failure not injected')
                except OSError:
                    pass
            finally:
                os.write = original
            assert c.inputs['source'].records[-1]['status'] == 'WRITE_OUTCOME_UNKNOWN'
            assert not c.inputs['source'].queue
            assert not c.naive_local_cas_would_accept()
            # Explicit TEST USER clears the received 'pr'; NAV sends no key.
            s.send(b'\x15')
            s.line('print -r -- FRESH_INPUT_AFTER_PARTIAL')
            assert sum(x['data'].startswith(b'print -r -- MUST_NOT_REPLAY') for x in c.inputs['source'].records) == 1
        run('partial-actual-tty-write-is-unknown-never-replayed-and-new-input-live', partial_write)

        def multibyte(c, s, t):
            prepare(c, s, t)
            s.send('print -r -- MULTIBYTE:')
            paused_expect(s, b'MULTIBYTE:')
            data = '日'.encode()
            c.inputs['source'].write(data[:1], 'ime')
            assert not c.naive_local_cas_would_accept()
            c.inputs['source'].write(data[1:], 'ime')
            s.send('\n')
            s.expect('MULTIBYTE:日\r\n'.encode())
            assert all(item['owner'] == 'source' for item in c.inputs['source'].records)
        run('split-multibyte-input-stays-live-and-source-owned', multibyte)
        run('vi-split-multibyte-input-stays-source-owned', multibyte, mode='vi')

        def paste(c, s, t):
            prepare(c, s, t)
            c.inputs['source'].write(b'\x1b[200~print -r -- PASTED_OLD_OWNER\x1b[201~', 'paste')
            assert not c.naive_local_cas_would_accept()
            s.send('\n')
            s.expect(b'PASTED_OLD_OWNER\r\n')
            rejected(c.commit)
        run('bracketed-paste-is-ordinary-owned-input', paste)

        def response(c, s, t):
            script = s.root/'terminal-query.py'
            script.write_text("""import os,termios
old=termios.tcgetattr(0);new=termios.tcgetattr(0)
new[3]&=~(termios.ICANON|termios.ECHO);new[6][termios.VMIN]=1;new[6][termios.VTIME]=0
termios.tcsetattr(0,termios.TCSANOW,new)
try:
 os.write(1,b'\\x1b[6n');data=b''
 while not data.endswith(b'R'):data+=os.read(0,1)
 print('RESPONSE:'+data.hex(),flush=True)
finally:termios.tcsetattr(0,termios.TCSANOW,old)
""")
            prepare(c, s, t)
            s.send('python3 '+shlex.quote(str(script))+'; print -r -- "RESPONSE_CWD:$PWD"\n')
            s.expect(b'\x1b[6n')
            reply = b'\x1b[1;1R'
            c.inputs['source'].write(reply, 'terminal_response')
            s.expect(b'RESPONSE:'+reply.hex().encode()+b'\r\n')
            s.expect(os.fsencode('RESPONSE_CWD:'+str(s.initial))+b'\r\n')
            assert not c.naive_local_cas_would_accept()
            assert c.inputs['source'].records[-1]['origin'] == 'terminal_response'
        run('actual-foreground-terminal-response-uses-same-owned-write-journal', response)

        def historical(c, s, t):
            c.bootstrap('source')
            ident = c.nav('source', s.target)
            s.wait('APPLIED', ident)
            c.drain('source')
            assert c.streams['source'].outcomes[ident] == 'APPLIED'
            s.line('builtin cd -- '+shlex.quote(str(s.initial)))
            current = c.snapshot('source')
            c.result('source', ident)
            assert c.streams['source'].observation == current
            assert c.streams['source'].outcomes[ident] == 'APPLIED_RECONCILED'
            assert bytes.fromhex(c.streams['source'].history[ident].split(',')[3]).decode() == str(s.target)
            assert current.physical == str(s.initial)
        run('historical-RESULT-never-replaces-current-CWD-or-mints-SAFE', historical)

        def busy_cwd(c, s, t):
            c.bootstrap('source')
            s.send('builtin cd -- '+shlex.quote(str(s.target))+'; print -r -- BUSY_CWD_READY; IFS= read -r answer; print -r -- "BUSY:$answer"\n')
            s.expect(b'BUSY_CWD_READY\r\n')
            settle(s, c, 'source')
            stream = c.streams['source']
            assert stream.observation.physical == str(s.target)
            assert not any(kind in ('BOUNDARY', 'VALID') for kind, ident in stream.reports)
            assert c.explorer.physical == str(s.initial) and c.owner == 'source'
            s.send('cwd-is-not-safe\n')
            s.expect(b'BUSY:cwd-is-not-safe\r\n')
        run('native-CWD-while-builtin-read-busy-is-observation-without-SAFE', busy_cwd)

        def lost(c, s, t):
            c.bootstrap('source')
            c.stage('target', t.initial)
            ident = c.nav('source', s.target)
            s.wait_lost()
            s.audit_wait(ident, 'APPLIED_UNREPORTED')  # TEST ORACLE; not controller input
            c.drain('source')
            assert c.streams['source'].outcomes[ident] == 'UNKNOWN_CONNECTION_LOST'
            assert c.pending.state == 'UNKNOWN_CHANNEL_LOSS'
            assert c.retained == {'source', 'target'} and c.owner == 'source'
            rejected(c.commit)
            assert c.pending.state == 'UNKNOWN_CHANNEL_LOSS'
            rejected(lambda: c.result('source', ident))
            rejected(lambda: c.close_context('source', explicit=True))
            rejected(lambda: c.close_context('target', explicit=True))
            rejected(c.cancel_stage)
            s.line('print -r -- INPUT_AFTER_LOSS')
            assert os.readlink(f'/proc/{s.pid}/cwd') == str(s.target)
        run('lost-native-NAV-result-retains-both-contexts-and-unknown-outcome', lost,
            source_options={'fail': 'APPLIED'})

        def pending_loss(c, s, t):
            prepare(c, s, t)
            s.send('print -r -- READ_READY; IFS= read -r answer; print -r -- "READ:$answer"\n')
            s.expect(b'READ_READY\r\n')
            ident = c.nav('source', s.target)
            s.disconnect()
            c.drain('source')
            assert c.streams['source'].outcomes[ident] == 'UNKNOWN_CONNECTION_LOST'
            rejected(c.commit)
            s.send('foreground-live\n')
            s.expect(b'READ:foreground-live\r\n')
            assert c.retained == {'source', 'target'}
        run('loss-with-pending-native-request-keeps-builtin-read-live', pending_loss)

        def cancellation(c, s, t):
            prepare(c, s, t)
            s.send('print -r -- HOLD:')
            s.expect(b'HOLD:')
            ident = c.nav('source', s.target)
            s.wait('QUEUED', ident)
            c.drain('source')
            c.command('source', 'CANCEL', ident)
            s.wait('CANCELLED', ident)
            c.drain('source')
            assert c.streams['source'].outcomes[ident] == 'CANCELLED'
            c.command('source', 'NAV', ident, os.fsencode(s.target).hex())
            s.wait('STALE', ident)
            c.drain('source')
            # A rejection of a repeated command is not the original request's outcome.
            assert c.streams['source'].outcomes[ident] == 'CANCELLED'
            assert os.readlink(f'/proc/{s.pid}/cwd') == str(s.initial)
            c.cancel_stage()
            rejected(lambda: c.close_context('source', explicit=True))
            s.send('complete\n')
            s.expect(b'HOLD:complete\r\n')
        run('cancelled-proposal-and-native-request-never-detach-source', cancellation)

        def mapping_denied(c, s, t):
            c.bootstrap('source')
            c.streams['target'].allowed = lambda address: False
            rejected(lambda: c.stage('target', t.initial))
            assert c.owner == 'source' and c.pending is None
        run('denied-target-mapping-does-not-mint-binding', mapping_denied)

        def unknown_mapping(c, s, t):
            c.bootstrap('source')
            t.target.rmdir()
            t.line('builtin cd -- '+shlex.quote(str(t.initial)))
            t.initial.rmdir()
            address = c.snapshot('target')
            assert address.quality == 'UNKNOWN'
            rejected(lambda: c.stage('target', t.initial))
            assert c.pending is None and c.owner == 'source'
        run('unknown-target-cwd-cannot-mint-binding', unknown_mapping)

        def physical_only(c, s, t):
            c.bootstrap('source')
            alias = t.root/'alias'
            alias.symlink_to(t.target, target_is_directory=True)
            t.line('builtin cd -L -- '+shlex.quote(str(alias)))
            alias.unlink()
            alias.symlink_to(t.initial, target_is_directory=True)
            address = c.snapshot('target')
            assert address.quality == 'PHYSICAL_ONLY'
            rejected(lambda: c.stage('target', alias))
        run('physical-only-target-cannot-invent-logical-binding', physical_only)

        def probe_failure(c, s, t):
            c.bootstrap('source')
            t.disconnect()
            rejected(lambda: c.stage('target', t.initial))
            assert c.owner == 'source' and c.retained == {'source', 'target'}
        run('target-probe-channel-failure-retains-source', probe_failure)

        def unexpected(c, s, t):
            c.bootstrap('source')
            s.line('builtin cd -- '+shlex.quote(str(s.target)))
            rejected(lambda: c.stage('target', t.initial))
            assert c.owner == 'source' and c.pending is None
        run('unexpected-source-cwd-blocks-proposal', unexpected)

        def close_ownership(c, s, t):
            prepare(c, s, t)
            rejected(lambda: c.close_context('target', explicit=True))
            rejected(lambda: c.close_context('source', explicit=True))
            c.cancel_stage()
            rejected(lambda: c.close_context('target'))
            c.close_context('target', explicit=True)
            assert c.retained == {'source'} and c.streams['target'].closed
            s.line('print -r -- SOURCE_RETAINED')
        run('context-close-requires-unreferenced-explicit-disposition', close_ownership)

        def reordered(c, s, t):
            c.bootstrap('source')
            stream = c.streams['source']
            ident = c.nav('source', s.target)
            s.wait('APPLIED', ident)
            # The queue contains REAL authenticated reports. Deliberately reorder
            # delivery to the controller, not manufacture a convenient trace.
            remaining = s.events[stream.cursor:]
            assert len(remaining) >= 2
            remaining[0], remaining[1] = remaining[1], remaining[0]
            s.events[stream.cursor:] = remaining
            rejected(lambda: c.drain('source'))
            assert stream.lost and stream.outcomes[ident] == 'UNKNOWN_CONNECTION_LOST'
            assert c.owner == 'source'
        run('reordered-real-report-delivery-retires-stream-with-unknown-outcome', reordered)

        def duplicate(c, s, t):
            c.bootstrap('source')
            s.events.append(s.events[-1].copy())  # actual report delivered twice
            rejected(lambda: c.drain('source'))
            assert c.streams['source'].lost
        run('duplicate-real-native-report-retires-controller-stream', duplicate)

        def wrong_session(c, s, t):
            c.bootstrap('source')
            c.snapshot('target')
            source = c.streams['source']
            event = t.events[-1].copy()  # actual report, incorrectly routed by adapter
            event['seq'] = source.sequence + 1  # still cannot cross session identity
            s.events.append(event)
            rejected(lambda: c.drain('source'))
            assert source.lost
        run('foreign-session-report-cannot-rebind-source', wrong_session)

    print('RESULT:', counts['cases'], 'host controller cases;', counts['counterexamples'],
          'actual counterexamples; native2 ownership handoff UNSOLVED; no native3 C patch')


if __name__ == '__main__':
    main()
