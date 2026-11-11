#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual native7 host PTYs. No Android execution or production transaction claim."""
import argparse,os,shlex,signal,sys,tempfile,time
from pathlib import Path
sys.dont_write_bytecode=True
from client import Shell

def final(s,i=1):
    s.wait('CD_RESULT',i);return s.cd_receipt(i)
def ack(s,i=1):s.consume_cd(i);s.wait('CD_CONSUMED',i)
def pending(s,i=1):
    end=time.monotonic()+.08
    while time.monotonic()<end:s.pump(.01)
    assert s.cd_entries[i]['stage'] in ('SENT','QUEUED'),s.cd_entries[i]
def refused(fn):
    try:fn()
    except (AssertionError,ConnectionError,ValueError):return
    raise AssertionError('operation not refused')
def main():
    p=argparse.ArgumentParser();p.add_argument('--zsh',type=Path,required=True);p.add_argument('--scratch',type=Path,required=True);a=p.parse_args();a.scratch.mkdir(parents=True,exist_ok=True);count=0
    with tempfile.TemporaryDirectory(dir=a.scratch) as temp:
        def run(name,test,**options):
            nonlocal count
            root=Path(temp)/name;root.mkdir();s=Shell(a.zsh.resolve(),root,**options)
            try:test(s);count+=1;print('PASS',name,flush=True)
            finally:s.close()
        def idle(s):
            s.line("FX_KEEP=alive; fx_keep(){ print -r -- FUNCTION_ALIVE; }; chpwd(){ print -r -- HOOK_RAN; }; sleep 30 & FX_JOB=$!")
            r=s.prepare_cd(1);s.submit_cd(r);receipt=final(s);assert receipt.stage=='APPLIED' and receipt.logical==str(s.target) and receipt.physical==str(s.target)
            s.send('print -r -- "STATE:$FX_KEEP:$PWD"; fx_keep; kill -0 $FX_JOB && print JOB_ALIVE; kill $FX_JOB; wait $FX_JOB\n')
            observed=s.expect(os.fsencode('STATE:alive:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')+s.expect(b'FUNCTION_ALIVE\r\n')+s.expect(b'JOB_ALIVE\r\n')
            assert b'HOOK_RAN\r\n' not in observed,'automatic quiet cd called user hook'
            ack(s);knowledge=s.retire_cd(1);assert knowledge['receipt'].stage=='APPLIED'
        run('quiet-data-cd-preserves-shell-variables-functions-and-background-job',idle)
        def read(s):
            r=s.prepare_cd(1)
            s.send('print -r -- READ_READY; IFS= read -r value; print -r -- "READ:$value:$PWD"\n');s.expect(b'READ_READY\r\n')
            s.submit_cd(r);pending(s);s.send("literal $(text) 'quotes' 日本語\n")
            s.expect(os.fsencode("READ:literal $(text) 'quotes' 日本語:"+str(s.initial))+b'\r\n')
            receipt=final(s);assert receipt.stage=='APPLIED' and receipt.effect_before_epoch>receipt.request.observed_epoch
            assert s.pid>0;ack(s)
        run('builtin-read-input-live-queued-cd-allows-advanced-epoch',read)
        def raw(s):
            script=s.root/'raw.py';script.write_text("""import os,termios
old=termios.tcgetattr(0);new=termios.tcgetattr(0);new[3]&=~(termios.ICANON|termios.ECHO);new[6][termios.VMIN]=1;new[6][termios.VTIME]=0
termios.tcsetattr(0,termios.TCSANOW,new)
try:
 print('RAW_READY',flush=True);data=b''
 while len(data)<3:data+=os.read(0,3-len(data))
 print('RAW:'+data.hex(),flush=True)
finally:termios.tcsetattr(0,termios.TCSANOW,old)
""")
            r=s.prepare_cd(1);s.send('python3 '+shlex.quote(str(script))+'; print -r -- "AFTER:$PWD"\n');s.expect(b'RAW_READY\r\n')
            s.submit_cd(r);pending(s);s.send(b'Q\x1b');pending(s);s.send(b'Z');s.expect(b'RAW:511b5a\r\n');s.expect(os.fsencode('AFTER:'+str(s.initial))+b'\r\n')
            assert final(s).stage=='APPLIED';ack(s)
        run('foreground-raw-exact-bytes-and-trailing-list-old-cwd',raw)
        def partial(s):
            r=s.prepare_cd(1);s.send('print -r -- USER:');s.expect(b'USER:');s.submit_cd(r);s.wait('CD_QUEUED',1);pending(s)
            s.send('"$PWD"\n');s.expect(os.fsencode('USER:'+str(s.initial))+b'\r\n');assert final(s).stage=='APPLIED';ack(s)
        run('partial-emacs-foreground-input-before-navigation',partial)
        run('partial-vi-foreground-input-before-navigation',partial,mode='vi')
        def prefix(s):
            s.line("bindkey '^Xa' self-insert");r=s.prepare_cd(1);s.send(b'\x18');time.sleep(.02);s.submit_cd(r);s.wait('CD_QUEUED',1);pending(s)
            s.send(b'a\x7f');assert final(s).stage=='APPLIED'
        run('consumed-prefix-remains-pending-until-binding-completes',prefix)
        def vi(s):
            r=s.prepare_cd(1);s.send(b'\x1bd');time.sleep(.02);s.submit_cd(r);s.wait('CD_QUEUED',1);pending(s);s.send(b'w');assert final(s).stage=='APPLIED'
        run('vi-delete-operator-awaits-motion',vi,mode='vi')
        def search(s):
            r=s.prepare_cd(1);s.send(b'\x12');time.sleep(.02);s.submit_cd(r);s.wait('CD_QUEUED',1);pending(s);s.send(b'\x07');assert final(s).stage=='APPLIED'
        run('empty-emacs-search-remains-pending',search)
        def parser(s):
            r=s.prepare_cd(1);s.send('if true; then\n');s.expect(b'ZCONT> ');s.submit_cd(r);pending(s)
            s.send('print -r -- "PS2:$PWD"; fi\n');s.expect(os.fsencode('PS2:'+str(s.initial))+b'\r\n');assert final(s).stage=='APPLIED'
        run('ps2-parser-remains-pending',parser)
        def heredoc(s):
            r=s.prepare_cd(1);s.send("cat <<'END_MARKER'\n");s.expect(b'ZCONT> ');s.submit_cd(r);pending(s)
            s.send("$(literal) 'quotes'\nEND_MARKER\n");s.expect(b"$(literal) 'quotes'\r\n");assert final(s).stage=='APPLIED'
        run('heredoc-input-is-literal-and-navigation-pending',heredoc)
        def cancel(s):
            r=s.prepare_cd(1);s.send('print -r -- PARTIAL');s.submit_cd(r);s.wait('CD_QUEUED',1);s.control('CD_CANCEL',1);assert final(s).stage=='CANCELLED'
            s.send('\n');s.expect(b'PARTIAL\r\n');assert s.snapshot()['physical']==str(s.initial);ack(s);s.retire_cd(1);refused(lambda:s.submit_cd(r))
        run('cancel-before-effect-consume-retire-no-reused-id',cancel)
        def changed(s):
            r=s.prepare_cd(1);s.send('cd ');s.submit_cd(r);s.wait('CD_QUEUED',1);s.send('/\n')
            assert final(s).reason=='SOURCE_CWD_CHANGED';assert s.snapshot()['physical']=='/'
        run('source-user-cd-after-admission-rejects-pending-effect',changed)
        def content(s):
            r=s.prepare_cd(1);s.send('cd .; ');s.submit_cd(r);s.wait('CD_QUEUED',1)
            s.send('mkdir created-child; print -r -- CONTENT_DONE\n');s.expect(b'CONTENT_DONE\r\n')
            assert (s.initial/'created-child').is_dir() and final(s).stage=='APPLIED'
        run('directory-content-ctime-and-same-mapping-cd-do-not-invalidate-admission',content)
        def restoredBeforeAdmission(s):
            r=s.prepare_cd(1)
            s.send('print -r -- RESTORE_READY; IFS= read -r x; cd /; cd '+shlex.quote(str(s.initial))+'; print -r -- RESTORE_DONE\n')
            s.expect(b'RESTORE_READY\r\n');s.submit_cd(r);pending(s);s.send('finish\n');s.expect(b'RESTORE_DONE\r\n')
            s.wait('CD_STALE_ADMISSION',1);assert s.cd_entries[1]['stage']=='REJECTED_PROTOCOL'
            assert s.snapshot()['physical']==str(s.initial)
        run('unread-cwd-change-and-restore-before-admission-rejects-old-observation',restoredBeforeAdmission)
        def ordering(s):
            for ident in range(1,7):
                snap=s.snapshot();old=snap['physical'];target=s.target if old==str(s.initial) else s.initial
                r=s.prepare_cd(ident,target,snap);os.kill(s.pid,signal.SIGSTOP)
                try:
                    if ident%2:s.submit_cd(r);s.send('print -r -- "RACE:$PWD"\n')
                    else:s.send('print -r -- "RACE:$PWD"\n');s.submit_cd(r)
                finally:os.kill(s.pid,signal.SIGCONT)
                s.expect(os.fsencode('RACE:'+old).replace(b'\n',b'\r\n')+b'\r\n')
                assert final(s,ident).stage=='APPLIED';ack(s,ident);s.retire_cd(ident)
        run('paused-native-both-tty-control-orders-ready-user-bytes-win-before-effect',ordering)
        def paste(s):
            r=s.prepare_cd(1);s.send(b'\x1b[200~print -r -- "PASTE:$PWD"');s.submit_cd(r);pending(s)
            s.send(b'\x1b[201~\n');s.expect(os.fsencode('PASTE:'+str(s.initial))+b'\r\n');assert final(s).stage=='APPLIED'
        run('bracketed-paste-input-remains-in-original-cwd',paste)
        def slot(s):
            r=s.prepare_cd(1);s.submit_cd(r);receipt=final(s);s.control('CD_REQUEST',1,r.payload);assert final(s).body==receipt.body
            s.control('CD_REQUEST',1,r.payload+'00');s.wait('CD_CONFLICT',1);assert s.cd_receipt(1).body==receipt.body
            r2=s.prepare_cd(2,s.initial);s.submit_cd(r2);s.wait('CD_SLOT_BUSY',2);assert s.cd_entries[2]['stage']=='REJECTED_PROTOCOL'
            # Ownership slot cannot supersede an unconsumed CD outcome either.
            s.operation('RETAIN_CONTEXT',3,s.retain_body(77));s.wait('RETAIN_SLOT_BUSY',3)
            s.control('CD_ACK',1,'wrong');s.wait('CD_CONFLICT',1);s.control('CD_QUERY',1);assert final(s).body==receipt.body
            ack(s);s.retire_cd(1);s.retire_cd(2);s.submit_cd(s.prepare_cd(4,s.initial));assert final(s,4).stage=='APPLIED'
        run('non-evicting-slot-duplicate-conflict-pressure-exact-consume',slot)
        def fail(s):
            s.submit_cd(s.prepare_cd(1,s.root/'missing'));r=final(s);assert r.stage=='FAILED' and r.result!=0 and r.physical==str(s.initial)
            s.control('CD_CANCEL',1);s.wait('CD_TOO_LATE',1);assert s.cd_receipt(1).body==r.body;ack(s)
        run('failed-chdir-actual-mapping-delivered-final-not-rollback',fail)
        def history(s):
            s.submit_cd(s.prepare_cd(1));old=final(s);s.line('cd /');s.snapshot();latest=s.cwd_observation
            s.control('CD_QUERY',1);assert final(s).body==old.body;assert s.cwd_observation==latest and latest[3]=='/'
        run('historical-result-never-overwrites-newer-native-cwd',history)
        def loss(s):
            s.submit_cd(s.prepare_cd(1));s.wait_lost();assert s.cd_entries[1]['stage']=='UNKNOWN'
            assert s.cwd_observation[3]==str(s.target),'CWD can be observed without an applicable CD outcome'
            # Oracle can distinguish native effect in this test; it is never used to settle client.
            s.audit_wait(1,'CD_EFFECT_UNREPORTED');refused(lambda:s.control('CD_QUERY',1));refused(lambda:s.retire_cd(1))
            s.send('print -r -- "LIVE:$PWD"\n');s.expect(os.fsencode('LIVE:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
        run('lost-effect-receipt-native-applied-client-unknown-input-live',loss,fail='CD_RESULT')
        def pressure(s):
            s.submit_cd(s.prepare_cd(1));s.audit_wait(1,'APPLIED',control=False);s.wait_lost()
            assert s.cd_entries[1]['stage']=='UNKNOWN';s.audit_wait(1,'CD_EFFECT_UNREPORTED')
            s.send('print -r -- "PRESSURE:$PWD"\n');s.expect(os.fsencode('PRESSURE:'+str(s.target)).replace(b'\n',b'\r\n')+b'\r\n')
        run('actual-kernel-backpressure-after-effect-leaves-client-unknown',pressure,small_buffer=True,pressure_after=True)
        def before(s):
            s.submit_cd(s.prepare_cd(1));s.wait_lost();assert s.cd_entries[1]['stage']=='UNKNOWN'
            s.send('print -r -- "BEFORE:$PWD"\n');s.expect(os.fsencode('BEFORE:'+str(s.initial))+b'\r\n')
        run('lost-queued-report-prevents-effect-client-still-unknown',before,fail='CD_QUEUED')
        def acklost(s):
            s.submit_cd(s.prepare_cd(1));receipt=final(s);s.consume_cd(1);s.wait_lost();assert s.cd_receipt(1).body==receipt.body and s.cd_entries[1]['stage']=='APPLIED'
            refused(lambda:s.retire_cd(1))
        run('lost-consume-report-keeps-delivered-final-and-unconsumed-hold',acklost,fail='CD_CONSUMED')
        def unknown(s):
            s.submit_cd(s.prepare_cd(1));s.wait('CD_QUEUED',1);s.wait('UNKNOWN',1);pending(s);s.control('CD_CANCEL',1);assert final(s).stage=='CANCELLED'
        run('unknown-tty-readiness-never-safe',unknown,unknown=True)
        def symlink(s):
            link=s.root/'symlink';link.symlink_to(s.target,target_is_directory=True);s.submit_cd(s.prepare_cd(1,link));r=final(s)
            assert r.stage=='APPLIED' and r.logical==str(link) and r.physical==str(s.target)
        run('symlink-logical-physical-addresses-native-validated',symlink)
        def finite(s):
            for ident in range(1,17):
                s.submit_cd(s.prepare_cd(ident,s.initial));assert final(s,ident).stage=='APPLIED';ack(s,ident)
            refused(lambda:s.prepare_cd(17));knowledge=s.retire_cd(1);assert knowledge['receipt'].stage=='APPLIED'
            refused(lambda:s.submit_cd(knowledge['request']))
            s.send('exec /usr/bin/cat\n');s.wait_lost();assert s.cd_entries[2]['stage']=='APPLIED'
            s.send('CD_FINAL_KNOWN_INPUT_LIVE\n');s.expect(b'CD_FINAL_KNOWN_INPUT_LIVE\r\n')
        run('finite-actor-finals-consume-retire-tombstone-and-delivered-knowledge-after-loss',finite)
    print(f'RESULT: {count} native7 actual host CD cases passed; no Android execution or full production sync')
if __name__=='__main__':main()
