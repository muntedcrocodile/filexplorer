#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Real-host native source retention proof. No target attach or full transaction."""
from contextlib import contextmanager
import argparse
import os
from pathlib import Path
import shlex
import signal
import sys
import tempfile
import time

sys.dont_write_bytecode = True
from client import Shell
from controller import Retainer


def paused_expect(s, token):
    end = time.monotonic()+5
    while token not in s.output:
        assert time.monotonic()<end, (token, s.output[-200:])
        s.pump(.01, control=False)
    del s.output[:s.output.index(token)+len(token)]


def final(s, ident=1):
    message = s.wait('RETAIN_RESULT', ident)
    fields = message[3].split(',')
    assert len(fields)==10
    return fields


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--zsh', type=Path, required=True)
    parser.add_argument('--scratch', type=Path, required=True)
    args = parser.parse_args()
    executable = args.zsh.resolve(strict=True)
    args.scratch.mkdir(parents=True, exist_ok=True)
    count=0
    with tempfile.TemporaryDirectory(prefix='proof-', dir=args.scratch) as temp:
        root=Path(temp)
        @contextmanager
        def fixture(name, mode='emacs', **options):
            folder=root/name;folder.mkdir();shells=[]
            try:
                for key in ('source','target'):
                    path=folder/key;path.mkdir()
                    shells.append(Shell(executable,path,mode=mode,**(options if key=='source' else {})))
                yield shells
            finally:
                for shell in shells:shell.close()
        def run(name,test,**options):
            nonlocal count
            with fixture(name,**options) as pair:test(*pair)
            count+=1;print('PASS',name,flush=True)

        def unchanged(c,s,t):
            assert c.visible=='source' and len(c.contexts)==2
            os.kill(t.pid,0);os.kill(s.pid,0)

        def linearization(s,t):
            c=Retainer(s,t);before=s.snapshot();pid=s.pid;fd=s.fd
            body=c.begin();receipt=final(s)
            assert receipt[:6]==['COMMITTED','OWNER_TRANSFERRED','1','1','77','2']
            assert bytes.fromhex(receipt[8]).decode()==before['logical']
            assert bytes.fromhex(receipt[9]).decode()==before['physical']
            event=next(e for e in s.events if e['kind']=='RETAIN_RESULT')
            assert event['seq']==int(receipt[7])+1 and event['epoch']==int(receipt[6])
            assert (event['context'],event['generation'],event['role'])==(77,2,'RETAINED')
            assert s.pid==pid and s.fd==fd and os.readlink(f'/proc/{pid}/cwd')==str(s.initial)
            assert not c.inputs['source'].records and not c.inputs['probed_target'].records
            assert c.update()=='SOURCE_RETAINED_TARGET_UNATTACHED'
            s.audit_wait(1,'RETAIN_COMMITTED');s.audit_wait(1,'RETAIN_FRAME_QUEUED')
            assert sum(x[2:4]==(1,'RETAIN_COMMITTED') for x in s.audit_events)==1
            unchanged(c,s,t)
        run('native-owner-effect-receipt-linearization-no-cd-or-tty-replacement',linearization)

        def logical(s,t):
            alias=s.root/'logical 日本語';alias.symlink_to(s.target,target_is_directory=True)
            s.line('builtin cd -L -- '+shlex.quote(str(alias)))
            c=Retainer(s,t);c.begin();receipt=final(s)
            assert receipt[0]=='COMMITTED'
            assert bytes.fromhex(receipt[8]).decode()==str(alias)
            assert bytes.fromhex(receipt[9]).decode()==str(s.target)
            assert os.readlink(f'/proc/{s.pid}/cwd')==str(s.target)
            unchanged(c,s,t)
        run('logical-symlink-and-unusual-physical-mapping-retained-without-cd',logical)

        def duplicate(s,t):
            c=Retainer(s,t);body=c.begin();receipt=final(s);raw=','.join(receipt)
            s.line('builtin cd -- '+shlex.quote(str(s.target)))
            s.retain(1,body);assert ','.join(final(s))==raw
            assert s.snapshot()['physical']==str(s.target)
            conflict=body.split(',');conflict[4]='88'
            s.retain(1,','.join(conflict));s.wait('RETAIN_CONFLICT',1)
            assert s.ownership[1]=='COMMITTED'
            s.control('RETAIN_QUERY',1);assert ','.join(final(s))==raw
            assert s.generation==2 and sum(x[2:4]==(1,'RETAIN_COMMITTED') for x in s.audit_events)==1
            s.acknowledge(1);s.wait('RETAIN_CONSUMED',1)
            s.control('RETAIN_QUERY',1);s.wait('RETAIN_UNKNOWN',1)
            s.retain(1,body);s.wait('RETAIN_STALE',1)
            assert s.ownership[1]=='COMMITTED' and s.generation==2
            unchanged(c,s,t)
        run('exact-duplicate-historical-conflict-and-postconsume-stale-never-remutate',duplicate)

        def cancel_drain(s,t):
            c=Retainer(s,t);body=s.retain_body()
            os.kill(s.pid,signal.SIGSTOP)
            try:
                c.begin(body=body)
                for ident in range(2,72):s.control('STATE',ident)
                s.control('RETAIN_CANCEL',1)
            finally:os.kill(s.pid,signal.SIGCONT)
            assert final(s)[0]=='CANCELLED'
            assert s.role=='ACTIVE' and s.generation==1
            assert not any(x[2:4]==(1,'RETAIN_COMMITTED') for x in s.audit_events)
            s.line('print -r -- AFTER_CANCEL_LIVE')
            unchanged(c,s,t)
        run('cancel-behind-more-than-one-drain-batch-prevents-effect',cancel_drain)

        def slot(s,t):
            c=Retainer(s,t)
            s.send('print -r -- HOLD:');s.expect(b'HOLD:')
            body=c.begin();s.wait('RETAIN_QUEUED',1)
            s.retain(1,body);s.wait('RETAIN_QUEUED',1)
            assert sum(x[2:4]==(1,'RETAIN_QUEUED') for x in s.audit_events)==1
            s.control('RETAIN_ACK',1,'');s.wait('RETAIN_NOT_FINAL',1)
            s.control('RETAIN_CANCEL',1);assert final(s)[0]=='CANCELLED'
            s.retain(2,body);s.wait('RETAIN_SLOT_BUSY',2)
            s.control('RETAIN_QUERY',1);assert final(s)[0]=='CANCELLED'
            s.control('RETAIN_ACK',1,'wrong');s.wait('RETAIN_CONFLICT',1)
            s.acknowledge(1);s.wait('RETAIN_CONSUMED',1)
            s.send('user-completes\n');s.expect(b'HOLD:user-completes\r\n')
            s.retain(3,s.retain_body());assert final(s,3)[0]=='COMMITTED'
            assert s.generation==2
            unchanged(c,s,t)
        run('non-evicting-slot-before-effect-final-pressure-and-explicit-consume',slot)

        def too_late(s,t):
            c=Retainer(s,t);body=c.begin();receipt=final(s)
            s.control('RETAIN_CANCEL',1);late=s.wait('RETAIN_TOO_LATE',1)
            assert late[3]==','.join(receipt) and s.role=='RETAINED'
            s.acknowledge(1);s.wait('RETAIN_CONSUMED',1)
            fields=body.split(',');fields[1]='77';fields[2]='2';fields[4]='99'
            fields[3]=s.snapshot()['token'].split(',')[1]
            s.retain(2,','.join(fields));assert final(s,2)[1]=='STALE_OWNER'
            assert s.context==77 and s.generation==2
            unchanged(c,s,t)
        run('cancel-after-effect-cannot-rollback-or-rejoin-retained-owner',too_late)

        def rejected_fields(s,t,index,value,reason):
            c=Retainer(s,t);fields=s.retain_body().split(',');fields[index]=value
            c.begin(body=','.join(fields));receipt=final(s)
            assert receipt[0:2]==['REJECTED',reason] and s.role=='ACTIVE' and s.generation==1
            assert receipt[8:]==['','']
            unchanged(c,s,t)
        run('wrong-session-rejected-at-effect',lambda s,t:rejected_fields(s,t,0,'0'*16,'STALE_SESSION'))
        run('wrong-owner-context-rejected-at-effect',lambda s,t:rejected_fields(s,t,1,'8','STALE_OWNER'))
        run('wrong-owner-generation-rejected-at-effect',lambda s,t:rejected_fields(s,t,2,'8','STALE_OWNER'))
        run('wrong-physical-mapping-rejected-at-effect',lambda s,t:rejected_fields(s,t,6,os.fsencode(t.initial).hex(),'MAPPING_UNKNOWN_OR_CHANGED'))
        run('retained-id-cannot-equal-active-source',lambda s,t:rejected_fields(s,t,4,'1','STALE_OWNER'))

        def stale_input(s,t):
            c=Retainer(s,t);body=s.retain_body()
            s.line('print -r -- PRE_EFFECT_USER_INPUT')
            c.begin(body=body);assert final(s)[1]=='STALE_EPOCH'
            assert c.update()=='REJECTED_SOURCE_VISIBLE'
            unchanged(c,s,t)
        run('user-input-before-effect-invalidates-expected-epoch',stale_input)

        def unknown_mapping(s,t):
            c=Retainer(s,t);fields=s.retain_body().split(',')
            s.initial.rmdir();state=s.snapshot();assert state['quality']=='UNKNOWN'
            fields[3]=state['token'].split(',')[1]
            c.begin(body=','.join(fields));assert final(s)[1]=='MAPPING_UNKNOWN_OR_CHANGED'
            assert s.role=='ACTIVE'
            s.line('builtin cd -- '+shlex.quote(str(s.target)))
        run('unknown-source-cwd-cannot-authorize-ownership-effect',unknown_mapping)

        def before_loss(s,t):
            c=Retainer(s,t);c.begin();s.wait_lost();s.audit_wait(1,'RETAIN_NOT_ATTEMPTED_LOST')
            assert s.ownership[1]=='UNKNOWN_CONNECTION_LOST'
            assert c.update()=='UNKNOWN_BOTH_RETAINED'
            s.line('print -r -- LIVE_AFTER_PRE_EFFECT_LOSS')
            unchanged(c,s,t)
        run('queued-report-loss-before-effect-keeps-client-unknown',before_loss,fail='RETAIN_QUEUED')

        def cancel_lost(s,t):
            c=Retainer(s,t);s.send('print -r -- HOLD:');s.expect(b'HOLD:')
            c.begin();s.wait('RETAIN_QUEUED',1)
            s.control('RETAIN_CANCEL',1);s.wait_lost();s.audit_wait(1,'RETAIN_CANCELLED')
            assert s.ownership[1]=='UNKNOWN_CONNECTION_LOST'
            assert c.update()=='UNKNOWN_BOTH_RETAINED'
            assert not any(x[3]=='RETAIN_COMMITTED' for x in s.audit_events)
            s.send('cancel-loss-user\n');s.expect(b'HOLD:cancel-loss-user\r\n')
            unchanged(c,s,t)
        run('lost-cancellation-result-is-unknown-not-fabricated-cancel-ack',cancel_lost,fail='RETAIN_RESULT')

        def pressure_before(s,t):
            c=Retainer(s,t)
            s.send('print -r -- HOLD:');s.expect(b'HOLD:')
            c.begin();s.wait('RETAIN_QUEUED',1)
            for ident in range(2,35):
                try:s.control('STATE',ident)
                except ConnectionError:break
            end=time.monotonic()+3
            while not any(x[3]=='CHANNEL_LOST' for x in s.audit_events):
                assert time.monotonic()<end,'send buffer did not saturate'
                s.pump(.01,control=False)
            s.wait_lost();s.audit_wait(1,'RETAIN_NOT_ATTEMPTED_LOST')
            assert any(x[3]=='SEND_EAGAIN' for x in s.audit_events)
            assert not any(x[3]=='RETAIN_COMMITTED' for x in s.audit_events)
            assert c.update()=='UNKNOWN_BOTH_RETAINED'
            s.send('pressure-user-input\n');s.expect(b'HOLD:pressure-user-input\r\n')
            unchanged(c,s,t)
        run('actual-kernel-backpressure-before-effect-does-not-mutate-owner',pressure_before,small_buffer=True)

        def after_loss(s,t):
            c=Retainer(s,t);c.begin();s.wait_lost();s.audit_wait(1,'RETAIN_COMMITTED_UNREPORTED')
            assert s.ownership[1]=='UNKNOWN_CONNECTION_LOST'
            assert c.update()=='UNKNOWN_BOTH_RETAINED'
            assert os.readlink(f'/proc/{s.pid}/cwd')==str(s.initial)
            for action in [lambda:s.control('RETAIN_QUERY',1),lambda:s.control('RETAIN_CONTEXT',1,'')]:
                try:action();raise AssertionError('closed-channel action permitted')
                except ConnectionError:pass
            for name in c.contexts:
                try:c.close_context(name);raise AssertionError('uncertain context closed')
                except RuntimeError:pass
            s.line('print -r -- LIVE_AFTER_COMMIT_LOSS')
            if s.root.parent.name.startswith('actual-kernel'):
                assert any(x[3]=='SEND_EAGAIN' for x in s.audit_events)
            unchanged(c,s,t)
        run('lost-commit-receipt-native-COMMITTED-client-UNKNOWN-no-retry',after_loss,fail='RETAIN_RESULT')
        run('actual-kernel-backpressure-after-effect-preserves-unknown',after_loss,small_buffer=True,pressure_after=True)

        def queued_unread(s,t):
            c=Retainer(s,t);c.begin();s.audit_wait(1,'RETAIN_FRAME_QUEUED',control=False)
            assert s.ownership[1]=='SENT'
            s.disconnect();assert s.ownership[1]=='UNKNOWN_CONNECTION_LOST'
            assert c.update()=='UNKNOWN_BOTH_RETAINED'
            s.line('print -r -- KERNEL_QUEUE_NOT_CONSUMPTION')
            unchanged(c,s,t)
        run('queued-receipt-discarded-before-consumer-is-unknown',queued_unread)

        def delivered(s,t):
            c=Retainer(s,t);c.begin();final(s);s.disconnect()
            assert s.ownership[1]=='COMMITTED'
            assert c.update()=='SOURCE_RETAINED_TARGET_UNATTACHED'
            s.line('print -r -- DELIVERED_RETAIN_RESULT_KEPT')
            unchanged(c,s,t)
        run('delivered-ownership-outcome-stays-known-after-loss',delivered)

        def input_after(s,t,mode):
            c=Retainer(s,t);c.begin();s.audit_wait(1,'RETAIN_COMMITTED',control=False)
            c.inputs['source'].enqueue(b'print -r -- AFTER_EFFECT_OWNER\n','ime')
            assert not any(e['kind']=='RETAIN_RESULT' for e in s.events)
            c.inputs['source'].flush();paused_expect(s,b'AFTER_EFFECT_OWNER\r\n')
            final(s);assert c.update()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
            assert all(item['owner']=='source' for item in c.inputs['source'].records)
            assert not c.inputs['probed_target'].records
            assert s.role=='RETAINED' and s.generation==2
            unchanged(c,s,t)
        run('queued-IME-after-native-effect-before-receipt-stays-source-owned',lambda s,t:input_after(s,t,'emacs'))
        run('vi-input-after-native-effect-before-receipt-stays-source-owned',lambda s,t:input_after(s,t,'vi'),mode='vi')

        def prequeued(s,t):
            c=Retainer(s,t)
            item=c.inputs['source'].enqueue('print -r -- PREQUEUED_OLD_INPUT\n','key')
            c.begin();final(s)
            assert c.update()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
            c.inputs['source'].flush();s.expect(b'PREQUEUED_OLD_INPUT\r\n')
            assert item['owner']=='source' and item['status']=='WRITTEN'
            unchanged(c,s,t)
        run('unsent-source-intent-before-request-remains-source-owned-conflict',prequeued)

        def unicode_paste(s,t):
            c=Retainer(s,t);c.begin();s.audit_wait(1,'RETAIN_COMMITTED',control=False)
            s.send('print -r -- N4_UTF8:')
            data='日'.encode()
            c.inputs['source'].write(data[:1],'ime');c.inputs['source'].write(data[1:],'ime')
            s.send('\n');paused_expect(s,'N4_UTF8:日\r\n'.encode())
            c.inputs['source'].write(b'\x1b[200~print -r -- N4_PASTE\x1b[201~','paste')
            s.send('\n');paused_expect(s,b'N4_PASTE\r\n')
            final(s);assert c.update()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
            assert all(x['owner']=='source' for x in c.inputs['source'].records)
            unchanged(c,s,t)
        run('split-multibyte-and-paste-after-effect-before-receipt-live',unicode_paste)

        def protocol_response(s,t):
            script=s.root/'query.py'
            script.write_text("""import os,termios
old=termios.tcgetattr(0);new=termios.tcgetattr(0)
new[3]&=~(termios.ICANON|termios.ECHO);new[6][termios.VMIN]=1;new[6][termios.VTIME]=0
termios.tcsetattr(0,termios.TCSANOW,new)
try:
 os.write(1,b'\\x1b[6n');data=b''
 while not data.endswith(b'R'):data+=os.read(0,1)
 print('N4_RESPONSE:'+data.hex(),flush=True)
finally:termios.tcsetattr(0,termios.TCSANOW,old)
""")
            c=Retainer(s,t);c.begin();s.audit_wait(1,'RETAIN_COMMITTED',control=False)
            s.send('python3 '+shlex.quote(str(script))+'; print -r -- N4_FOREGROUND_DONE\n')
            paused_expect(s,b'\x1b[6n')
            reply=b'\x1b[1;1R';c.inputs['source'].write(reply,'terminal_response')
            paused_expect(s,b'N4_RESPONSE:'+reply.hex().encode()+b'\r\n')
            paused_expect(s,b'N4_FOREGROUND_DONE\r\n')
            final(s);assert c.update()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
            assert c.inputs['source'].records[-1]['origin']=='terminal_response'
            unchanged(c,s,t)
        run('foreground-terminal-response-after-effect-before-delivery-live',protocol_response)

        def trap_after(s,t):
            s.line('chpwd() { print -r -- NATIVE4_CHPWD; }; TRAPUSR1() { builtin cd -- '+shlex.quote(str(s.target))+'; print -r -- POST_EFFECT_SIGNAL_CD; }')
            c=Retainer(s,t);c.begin();s.audit_wait(1,'RETAIN_COMMITTED',control=False)
            os.kill(s.pid,signal.SIGUSR1);paused_expect(s,b'POST_EFFECT_SIGNAL_CD\r\n')
            assert os.readlink(f'/proc/{s.pid}/cwd')==str(s.target)
            receipt=final(s)
            state=s.snapshot();assert state['physical']==str(s.target)
            assert bytes.fromhex(receipt[9]).decode()==str(s.initial)
            changes=[e for e in s.events if e['kind']=='CWD' and e['body'].startswith('shell_cd,')]
            assert changes and all((e['context'],e['generation'],e['role'])==(77,2,'RETAINED') for e in changes)
            assert c.update()=='SOURCE_RETAINED_TARGET_UNATTACHED'
            unchanged(c,s,t)
        run('TRAP-chpwd-after-effect-before-delivery-reports-retained-owner',trap_after)

        def busy_cwd(s,t):
            c=Retainer(s,t);c.begin();final(s)
            s.send('builtin cd -- '+shlex.quote(str(s.target))+'; print -r -- BUSY_RETAINED_READY; IFS= read -r answer; print -r -- "BUSY_RETAINED:$answer"\n')
            s.expect(b'BUSY_RETAINED_READY\r\n')
            end=time.monotonic()+.05
            while time.monotonic()<end:s.pump(.005)
            event=next(e for e in reversed(s.events) if e['kind']=='CWD' and e['body'].startswith('shell_cd,'))
            assert (event['context'],event['generation'],event['role'])==(77,2,'RETAINED')
            assert not any(e['kind'] in ('BOUNDARY','VALID') for e in s.events)
            s.send('still-live\n');s.expect(b'BUSY_RETAINED:still-live\r\n')
            unchanged(c,s,t)
        run('context-tagged-CWD-while-builtin-read-busy-is-not-SAFE',busy_cwd)

        def unknown_readiness(s,t):
            c=Retainer(s,t);c.begin();s.wait('UNKNOWN',1)
            assert s.role=='ACTIVE' and s.ownership[1]=='QUEUED'
            s.line('print -r -- UNKNOWN_READINESS_INPUT_LIVE')
            s.control('RETAIN_CANCEL',1);assert final(s)[0]=='CANCELLED'
            unchanged(c,s,t)
        run('explicit-unknown-tty-readiness-never-authorizes-retain',unknown_readiness,unknown=True)

        def owner_token(s,t):
            c=Retainer(s,t);old=s.snapshot()['token'];c.begin();final(s)
            s.control('CHECK',2,old);event=s.wait('STALE_OWNER',2)
            assert event[2].split(',')[3:]==['77','2','RETAINED']
            unchanged(c,s,t)
        run('old-active-owner-CHECK-cannot-authorize-retained-context',owner_token)

        def security(s,t):
            c=Retainer(s,t);body=c.begin();receipt=final(s)
            helper=s.root/'fds.py'
            helper.write_text('import os\nwanted='+repr({'socket:['+str(s.inode)+']','pipe:['+str(s.audit_inode)+']'})+"\nfor f in os.listdir('/proc/self/fd'):\n try: assert os.readlink('/proc/self/fd/'+f) not in wanted\n except FileNotFoundError: pass\nprint('N4_CHILD_NO_CHANNEL',flush=True)\n")
            s.send('python3 '+shlex.quote(str(helper))+'\n');s.expect(b'N4_CHILD_NO_CHANNEL\r\n')
            s.send('value=$(python3 '+shlex.quote(str(helper))+'); print -r -- "$value"\n');s.expect(b'N4_CHILD_NO_CHANNEL\r\n')
            s.line("for n in {10..48}; do syswrite -o $n 'RETAIN_RESULT|999|forged|COMMITTED' 2>/dev/null; print -u $n -r -- 'RETAIN_RESULT|999|forged|COMMITTED' 2>/dev/null; done")
            assert not any(e['id']==999 for e in s.events)
            attacker=os.fork()
            if not attacker:
                try:s.sock.send(b'RETAIN_CONTEXT|999|'+body.encode())
                finally:os._exit(0)
            os.waitpid(attacker,0);s.wait('UNTRUSTED',0)
            s.control('RETAIN_QUERY',1);assert final(s)==receipt
            assert s.generation==2
            unchanged(c,s,t)
        run('retained-child-fd-lifecycle-reserved-IO-and-kernel-peer-forgery',security)

        def target_race(s,t):
            t.line('TRAPUSR1() { builtin cd -- '+shlex.quote(str(t.target))+'; print -r -- TARGET_CHANGED; }')
            c=Retainer(s,t);c.begin();final(s)
            os.kill(t.pid,signal.SIGUSR1);paused_expect(t,b'TARGET_CHANGED\r\n')
            assert os.readlink(f'/proc/{t.pid}/cwd')==str(t.target)
            assert c.visible=='source' and c.update()=='SOURCE_RETAINED_TARGET_UNATTACHED'
            unchanged(c,s,t)
        run('retention-does-not-solve-target-event-unread-or-attach',target_race)

    print(f'RESULT: {count} native4 host scenarios passed; source retention only, no target attach/rejoin/full synchronization')


if __name__=='__main__':main()
