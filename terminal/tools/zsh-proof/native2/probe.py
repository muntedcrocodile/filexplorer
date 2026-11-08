#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Native2 host observation/outcome proof. No production adoption or target execution."""
import argparse
import os
from pathlib import Path
import shlex
import socket
import sys
import tempfile
import time
sys.dont_write_bytecode=True
from client import Shell

def cd(s,path,flags=''):
    s.line('builtin cd '+flags+' -- '+shlex.quote(str(path)))

def cwd_events(s):return [e for e in s.events if e['kind']=='CWD']
def drain(s):
    end=time.monotonic()+.05
    while time.monotonic()<end:s.pump(.005)

def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--zsh',type=Path,required=True)
    executable=parser.parse_args().zsh.resolve(strict=True);count=0
    with tempfile.TemporaryDirectory(prefix='filexplorer-native2-') as temporary:
        root=Path(temporary)
        def run(name,test,**options):
            nonlocal count
            path=root/name;path.mkdir();s=Shell(executable,path,**options)
            try:test(s);count+=1;print('PASS',name,flush=True)
            finally:s.close()

        def mapping(s):
            link=s.root/'logical';link.symlink_to(s.target,target_is_directory=True)
            cd(s,link,'-L');state=s.snapshot();assert state['quality']=='KNOWN' and state['logical']==str(link) and state['physical']==str(s.target),state
            cd(s,s.initial);cd(s,link,'-P');state=s.snapshot();assert state['logical']==str(s.target) and state['physical']==str(s.target),state
            s.line('builtin chdir -- '+shlex.quote(str(s.initial)));assert s.snapshot()['logical']==str(s.initial)
        run('native-cd-L-P-chdir-validates-logical-physical',mapping)

        def fake_pwd(s):
            s.line('PWD=/fabricated/path');state=s.snapshot();assert state['logical']==str(s.initial) and state['physical']==str(s.initial)
            other=s.root/'other';other.mkdir();link=s.root/'alias';link.symlink_to(s.target,target_is_directory=True)
            cd(s,link,'-L');link.unlink();link.symlink_to(other,target_is_directory=True)
            state=s.snapshot();assert state['quality']=='PHYSICAL_ONLY' and state['logical'] is None and state['physical']==str(s.target),state
        run('fake-PWD-and-retargeted-alias-never-authenticate-mapping',fake_pwd)

        def builtin_read(s):
            s.send('cd -L -- '+shlex.quote(str(s.target))+'; print -r -- CWD_READ_READY; IFS= read -r value; print -r -- "READ:$value:$PWD"\n')
            s.expect(b'CWD_READ_READY\r\n');drain(s)
            observations=[e for e in cwd_events(s) if e['body'].startswith('shell_cd,')]
            assert observations and bytes.fromhex(observations[-1]['body'].split(',')[3]).decode()==str(s.target)
            assert not any(e['kind'] in ('BOUNDARY','VALID') for e in s.events)
            s.sock.send(b'BOUNDARY|1|');s.no_apply(1);assert not any(e['kind']=='BOUNDARY' for e in s.events)
            s.send('foreground-user\n');s.expect(os.fsencode('READ:foreground-user:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
            boundary=s.wait('BOUNDARY',1);assert int(boundary[2].split(',')[1])>=observations[-1]['epoch']
        run('cwd-observation-before-builtin-read-is-not-SAFE',builtin_read)

        def foreground(s):
            reader=s.root/'reader.py';reader.write_text("import sys\nprint('LONG_READY',flush=True)\nvalue=sys.stdin.readline().strip()\nprint('LONG:'+value,flush=True)\n")
            s.send('cd -- '+shlex.quote(str(s.target))+'; python3 '+shlex.quote(str(reader))+'; print -r -- "TRAILING:$PWD"\n')
            s.expect(b'LONG_READY\r\n');drain(s);assert any(e['body'].startswith('shell_cd,') for e in cwd_events(s))
            s.request(1,s.initial);s.no_apply(1);s.send('still-interactive\n');s.expect(b'LONG:still-interactive\r\n')
            s.expect(os.fsencode('TRAILING:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n');s.wait('APPLIED',1)
        run('cd-long-foreground-trailing-list-observed-before-idle',foreground)

        def hooks(s):
            other=s.root/'hook-target';other.mkdir()
            s.line('integer hooks=0; chpwd() { (( hooks++ )); if (( hooks == 1 )); then builtin cd -- '+shlex.quote(str(other))+'; fi; }')
            cd(s,s.target);state=s.snapshot();assert state['physical']==str(other)
            changes=[e for e in cwd_events(s) if e['body'].startswith('shell_cd,')]
            paths=[bytes.fromhex(e['body'].split(',')[3]).decode() for e in changes]
            assert paths[-2:]==[str(s.target),str(other)],paths
            s.send('print -r -- "HOOK_COUNT:$hooks"\n');s.expect(b'HOOK_COUNT:2\r\n')
            s.request(1,s.initial);s.wait('APPLIED',1)
            s.send('print -r -- "QUIET_COUNT:$hooks"\n');s.expect(b'QUIET_COUNT:2\r\n')
        run('native-reports-precede-real-hooks-and-automatic-cd-remains-quiet',hooks)

        def temporary_function(s):
            s.line('temporary() { local old=$PWD; builtin cd -- '+shlex.quote(str(s.target))+'; print -r -- TEMP_READY; IFS= read -r value; builtin cd -- "$old"; }')
            s.send('temporary\n');s.expect(b'TEMP_READY\r\n');drain(s)
            changes=[e for e in cwd_events(s) if e['body'].startswith('shell_cd,')];assert changes
            assert not any(e['kind'] in ('BOUNDARY','VALID') for e in s.events)
            s.send('user\n');s.expect(b'ZPROOF> ');assert s.snapshot()['physical']==str(s.initial)
            paths=[bytes.fromhex(e['body'].split(',')[3]).decode() for e in cwd_events(s) if e['body'].startswith('shell_cd,')]
            assert paths[-2:]==[str(s.target),str(s.initial)],paths
        run('temporary-parent-function-cwd-and-restoration-are-observations',temporary_function)

        def subshell(s):
            before=len([e for e in cwd_events(s) if e['body'].startswith('shell_cd,')])
            s.send('(cd -- '+shlex.quote(str(s.target))+'; print -r -- CHILD_READY; IFS= read -r answer; print -r -- CHILD_DONE)\n')
            s.expect(b'CHILD_READY\r\n');s.send('child-input\n');s.expect(b'CHILD_DONE\r\n');s.expect(b'ZPROOF> ')
            assert s.snapshot()['physical']==str(s.initial)
            assert len([e for e in cwd_events(s) if e['body'].startswith('shell_cd,')])==before
        run('subshell-cwd-never-reported-as-parent-cwd',subshell)

        def failed(s):
            before=len(cwd_events(s));cd(s,s.root/'missing');assert s.snapshot()['physical']==str(s.initial)
            assert not any(e['body'].startswith('shell_cd,') for e in cwd_events(s)[before:])
            s.request(1);s.wait('APPLIED',1);state=s.reconcile(1);assert state=='APPLIED_LOCAL' and s.ledger[1]=='APPLIED_RECONCILED'
            cd(s,s.initial);result=s.query('RESULT',1);assert bytes.fromhex(result[3].split(',')[3]).decode()==str(s.target)
            assert s.snapshot()['physical']==str(s.initial)
            assert s.reconcile(900)=='OUTCOME_UNKNOWN'
        run('failed-user-cd-no-transition-and-live-query-is-historical-not-replay',failed)

        def long_path(s):
            cursor=s.root/'long';cursor.mkdir()
            while len(str(cursor))<=2100:
                cursor=cursor/('x'*100);cursor.mkdir()
            cd(s,cursor);state=s.snapshot();assert state['quality']=='TOO_LONG' and state['physical'] is None and state['logical'] is None,state
            s.send('print -r -- LONG_INPUT_STILL_LIVE\n');s.expect(b'LONG_INPUT_STILL_LIVE\r\n');cd(s,s.initial)
            restored=s.snapshot();assert restored['quality']=='KNOWN',restored
        run('long-observation-is-explicit-unknown-not-truncated-or-stale',long_path)

        def unknown_final_mapping(s):
            cursor=s.root/'long';cursor.mkdir()
            while len(str(cursor))<=2100:
                cursor=cursor/('y'*100);cursor.mkdir()
            alias=s.root/'bounded-alias';alias.symlink_to(cursor,target_is_directory=True)
            s.request(1,alias);reply=s.wait('APPLIED',1)
            assert reply[3]=='' and s.ledger[1]=='APPLIED'
            assert s.snapshot()['quality']=='TOO_LONG'
            assert s.reconcile(1)=='APPLIED_LOCAL'
            s.request(2,s.root/'missing');reply=s.wait('FAILED',2)
            assert reply[3]=='' and s.ledger[2]=='FAILED'
            assert s.snapshot()['quality']=='TOO_LONG'
            cd(s,s.initial);assert s.snapshot()['quality']=='KNOWN'
        run('live-local-outcomes-are-explicit-even-when-address-is-unknown',unknown_final_mapping)

        def unrepresentable(s):
            path=os.fsencode(s.root)+b'/raw-\xff';os.mkdir(path)
            s.line("builtin cd -- $'"+str(s.root)+"/raw-\\xff'")
            state=s.snapshot();assert state['quality']=='UNREPRESENTABLE' and state['physical'] is None and state['logical'] is None,state
            cd(s,s.initial);assert s.snapshot()['quality']=='KNOWN'
        run('unrepresentable-cwd-never-fabricated-as-UTF8',unrepresentable)

        def stale_session(s):
            s.sock.send(b'BOUNDARY|1|');old=s.wait('BOUNDARY',1)[2]
            sid,epoch,sequence=old.split(',');wrong=('0'*16 if sid!='0'*16 else '1'*16)+','+epoch+','+sequence
            s.sock.send(f'CHECK|2|{wrong}'.encode());s.wait('STALE_SESSION',2)
            cd(s,s.target);s.sock.send(f'CHECK|3|{old}'.encode());s.wait('STALE_EPOCH',3)
            assert all(e['session']==s.session for e in s.events)
            assert [e['seq'] for e in s.events]==list(range(1,s.sequence+1))
        run('session-sequence-and-user-cd-epoch-invalidation',stale_session)

        def fail_before(s):
            s.request(1);s.wait_lost();s.audit_wait(1,'NOT_ATTEMPTED_LOST')
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('print -r -- "UNCHANGED:$PWD"\n');s.expect(os.fsencode('UNCHANGED:'+str(s.initial))+b'\r\n')
            try:s.snapshot();raise AssertionError('closed query permitted')
            except ConnectionError:pass
            assert not any(e[2]==1 and e[3]=='MUTATING' for e in s.audit_events)
        run('failed-queued-report-prevents-mutation-but-client-remains-unknown',fail_before,fail='QUEUED')

        def fail_after(s):
            s.request(1);s.wait_lost();s.audit_wait(1,'APPLIED_UNREPORTED')
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('print -r -- "MOVED:$PWD"\n');s.expect(os.fsencode('MOVED:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
            assert sum(e[2:4]==(1,'MUTATING') for e in s.audit_events)==1
            try:s.reconcile(1);raise AssertionError('fake reconciliation')
            except ConnectionError:pass
        run('failed-final-report-after-cd-is-not-failure-or-rollback',fail_after,fail='APPLIED')
        run('injected-EAGAIN-after-mutation-retains-unknown',fail_after,fail='APPLIED',eagain=True)
        run('failed-cwd-observation-during-mutation-retains-unknown',fail_after,fail='CWD')

        def failed_failed(s):
            s.request(1,s.root/'missing');s.wait_lost();s.audit_wait(1,'FAILED_UNREPORTED')
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('print -r -- "ACTUAL:$PWD"\n');s.expect(os.fsencode('ACTUAL:'+str(s.initial))+b'\r\n')
        run('lost-failed-chdir-report-does-not-invent-known-failure',failed_failed,fail='FAILED')

        def disconnect_pending(s):
            s.send('print -r -- HOLD:');s.expect(b'HOLD:');s.request(1);s.wait('QUEUED',1);s.disconnect()
            s.send('user-input\n');s.expect(b'HOLD:user-input\r\n');s.audit_wait(1,'NOT_ATTEMPTED_LOST')
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
        run('disconnect-pending-keeps-input-live-no-replay',disconnect_pending)

        def discarded_ack(s):
            s.request(1);s.audit_wait(1,'APPLIED_FRAME_QUEUED',control=False);s.disconnect()
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('print -r -- "QUEUED_IS_NOT_DELIVERED:$PWD"\n')
            s.expect(os.fsencode('QUEUED_IS_NOT_DELIVERED:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
            assert sum(e[2:4]==(1,'MUTATING') for e in s.audit_events)==1
        run('kernel-queued-ack-discarded-by-client-is-still-unknown',discarded_ack)

        def backpressure(s):
            s.send('print -r -- HOLD:');s.expect(b'HOLD:');s.request(1);s.wait('QUEUED',1)
            for seq in range(2,35):
                try:s.sock.send(f'STATE|{seq}|'.encode())
                except (BrokenPipeError,ConnectionResetError):break
            end=time.monotonic()+3
            while not any(e[2:4]==(0,'CHANNEL_LOST') for e in s.audit_events):
                assert time.monotonic()<end,'kernel send buffer did not saturate'
                s.pump(.01,control=False)
            s.wait_lost();s.audit_wait(1,'NOT_ATTEMPTED_LOST');assert any(e[3]=='SEND_EAGAIN' for e in s.audit_events);assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('not-buffered-by-app\n');s.expect(b'HOLD:not-buffered-by-app\r\n')
        run('actual-kernel-backpressure-with-pending-nav-preserves-input',backpressure,small_buffer=True)

        def delivered(s):
            s.request(1);s.wait('APPLIED',1);s.disconnect();assert s.ledger[1]=='APPLIED'
            s.send('print -r -- DELIVERED_RESULT_RETAINED\n');s.expect(b'DELIVERED_RESULT_RETAINED\r\n')
        run('delivered-authenticated-result-remains-known-after-disconnect',delivered)

        def deleted(s):
            cd(s,s.target);s.target.rmdir();state=s.snapshot()
            assert state['quality']=='UNKNOWN' and state['logical'] is None and state['physical'] is None
            s.sock.send(b'BOUNDARY|1|');s.wait('CWD_UNKNOWN',1)
            cd(s,s.initial);assert s.snapshot()['quality']=='KNOWN'
        run('unlinked-cwd-reports-unknown-not-old-path-or-boundary',deleted)

        def reject_control(s):
            raw=os.fsencode(s.root)+b'/raw-\xff';os.mkdir(raw)
            s.sock.send(b'NAV|1|'+raw.hex().encode());s.wait('INVALID',1)
            assert s.snapshot()['physical']==str(s.initial)
        run('unrepresentable-control-target-rejected-before-mutation',reject_control)

        def audit_lifecycle(s):
            helper=s.root/'fds.py';helper.write_text('import os\nwanted='+repr({'socket:['+str(s.inode)+']','pipe:['+str(s.audit_inode)+']'})+"\nfor f in os.listdir('/proc/self/fd'):\n try: assert os.readlink('/proc/self/fd/'+f) not in wanted\n except FileNotFoundError: pass\nprint('NO_PRIVATE_ENDPOINT',flush=True)\n")
            s.send('python3 '+shlex.quote(str(helper))+'\n');s.expect(b'NO_PRIVATE_ENDPOINT\r\n')
            s.send('value=$(python3 '+shlex.quote(str(helper))+'); print -r -- "$value"\n');s.expect(b'NO_PRIVATE_ENDPOINT\r\n')
        run('child-code-inherits-neither-control-nor-test-oracle',audit_lifecycle)

        def eviction(s):
            for ident in range(1,19):s.request(ident,s.initial);s.wait('APPLIED',ident)
            assert s.reconcile(1)=='OUTCOME_UNKNOWN' and s.ledger[1]=='APPLIED'
            s.request(1,s.target);s.wait('STALE',1);assert s.snapshot()['physical']==str(s.initial)
        run('bounded-outcome-eviction-never-authorizes-replay',eviction)

        def pressure_after(s):
            s.request(1)
            end=time.monotonic()+3
            while not any(e[2:4]==(0,'CHANNEL_LOST') for e in s.audit_events):
                assert time.monotonic()<end,'post-mutation kernel buffer did not saturate'
                s.pump(.01,control=False)
            s.wait_lost();s.audit_wait(1,'APPLIED_UNREPORTED')
            assert any(e[3]=='SEND_EAGAIN' for e in s.audit_events) and s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            assert sum(e[2:4]==(1,'MUTATING') for e in s.audit_events)==1
            s.send('print -r -- "AFTER_REAL_PRESSURE:$PWD"\n')
            s.expect(os.fsencode('AFTER_REAL_PRESSURE:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
        run('actual-kernel-backpressure-after-mutation-keeps-unknown',pressure_after,small_buffer=True,pressure_after=True)

        def supersede_loss(s):
            s.send('print -r -- HOLD:');s.expect(b'HOLD:');s.request(1);s.wait('QUEUED',1)
            s.request(2,s.initial);s.wait_lost()
            s.audit_wait(1,'NOT_ATTEMPTED_LOST');s.audit_wait(2,'NOT_ATTEMPTED_LOST')
            assert s.ledger[1]==s.ledger[2]=='UNKNOWN_CONNECTION_LOST'
            s.send('input-still-live\n');s.expect(b'HOLD:input-still-live\r\n')
            assert not any(e[3]=='MUTATING' for e in s.audit_events)
        run('loss-while-superseding-preserves-both-unknown-outcomes',supersede_loss,fail='SUPERSEDED')

        def cancel_loss(s):
            s.send('print -r -- HOLD:');s.expect(b'HOLD:');s.request(1);s.wait('QUEUED',1)
            s.sock.send(b'CANCEL|1|');s.wait_lost();s.audit_wait(1,'CANCELLED_LOCAL')
            assert s.ledger[1]=='UNKNOWN_CONNECTION_LOST'
            s.send('after-cancel-loss\n');s.expect(b'HOLD:after-cancel-loss\r\n')
            assert not any(e[3]=='MUTATING' for e in s.audit_events)
        run('lost-cancel-report-is-unknown-to-client-not-a-delivered-cancel',cancel_loss,fail='CANCELLED')

        def delivered_cancel(s):
            s.send('print -r -- HOLD:');s.expect(b'HOLD:');s.request(1);s.wait('QUEUED',1)
            s.sock.send(b'CANCEL|1|');s.wait('CANCELLED',1)
            assert s.reconcile(1)=='CANCELLED_LOCAL'
            s.disconnect();assert s.ledger[1]=='CANCELLED_RECONCILED'
            s.send('after-known-cancel\n');s.expect(b'HOLD:after-known-cancel\r\n')
            assert not any(e[3]=='MUTATING' for e in s.audit_events)
        run('delivered-cancellation-and-live-journal-remain-known-after-loss',delivered_cancel)
    print(f'RESULT: {count} native2 observation/outcome scenarios passed; host only, no SAFE inference or reattachment')
if __name__=='__main__':main()
