#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import argparse,os,signal,shlex,sys,tempfile,time
from pathlib import Path
sys.dont_write_bytecode=True
from client import Shell
from saga import Saga

def result(s,i=1):return s.wait('RETAIN_RESULT',i)[3].split(',')
def paused(s,mark):
 end=time.monotonic()+5
 while mark not in s.output:
  assert time.monotonic()<end,(mark,s.output[-100:]);s.pump(.01,control=False)
 del s.output[:s.output.index(mark)+len(mark)]
def consume(s,i=1):s.acknowledge(i);s.wait('RETAIN_CONSUMED',i)

def main():
 p=argparse.ArgumentParser();p.add_argument('--zsh',type=Path,required=True);p.add_argument('--scratch',type=Path,required=True);a=p.parse_args();n=0
 with tempfile.TemporaryDirectory(dir=a.scratch) as tmp:
  def run(name,test,fail_source='',fail_target=''):
   nonlocal n
   folder=Path(tmp)/name;folder.mkdir();ss=[]
   try:
    for key,fail in [('source',fail_source),('target',fail_target)]:
     r=folder/key;r.mkdir();ss.append(Shell(a.zsh.resolve(),r,fail=fail))
    test(*ss);n+=1;print('PASS',name,flush=True)
   finally:
    for s in ss:s.close()
  def retained(s,t):
   c=Saga(s,t);c.begin();assert result(s)[0]=='COMMITTED';return c
  def success(s,t):
   c=retained(s,t);c.attach();assert result(t)[1]=='TARGET_ATTACHED'
   assert c.commit_references()=='REFERENCES_COMMITTED_LAST_OBSERVED'
   assert c.references[0::2]==('target','probed_target')
   assert s.role=='RETAINED' and t.role=='ATTACHED'
   c.write_current('print -r -- TARGET_ROUTED\n');t.expect(b'TARGET_ROUTED\r\n')
   assert c.inputs['probed_target'].records[-1]['owner']=='probed_target'
   c.view_retained_source();assert s.role=='RETAINED'
   consume(s);s.operation('REJOIN_CONTEXT',2,s.retain_body(99));assert result(s,2)[1]=='SOURCE_REJOINED'
   assert s.role=='ACTIVE' and s.generation==3
  run('attach-saga-and-genuine-idle-rejoin',success)
  def pre(s,t):
   c=retained(s,t);body=t.retain_body(88)
   t.line('builtin cd -- '+shlex.quote(str(t.target)))
   c.attach(body=body);assert result(t)[1]=='STALE_EPOCH'
   assert c.commit_references()=='UNKNOWN_OR_REJECTED_KEEP_SOURCE' and c.visible=='source'
  run('target-change-before-native-attach-rejects',pre)
  def post(s,t):
   t.line('TRAPUSR1() { builtin cd -- '+shlex.quote(str(t.target))+'; print -r -- TARGET_POST; }')
   c=retained(s,t);c.attach();t.audit_wait(1,'RETAIN_COMMITTED',control=False)
   os.kill(t.pid,signal.SIGUSR1);paused(t,b'TARGET_POST\r\n')
   assert os.readlink(f'/proc/{t.pid}/cwd')==str(t.target)
   assert result(t)[1]=='TARGET_ATTACHED'
   assert c.commit_references()=='REFERENCES_COMMITTED_LAST_OBSERVED'
   assert c.references[1]['physical']==str(t.initial) # explicit last receipt, unread CWD
   state=t.snapshot();assert state['physical']==str(t.target)
   change=[e for e in t.events if e['kind']=='CWD' and e['body'].startswith('shell_cd,')][-1]
   assert (change['context'],change['generation'],change['role'])==(88,2,'ATTACHED')
  run('post-attach-unread-signal-is-attached-owner-observation-not-fake-currentness',post)
  def conflict(s,t):
   c=retained(s,t);c.attach();s.send('print -r -- SOURCE_INTENT\n');s.expect(b'SOURCE_INTENT\r\n');result(t)
   assert c.commit_references()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN' and c.visible=='source'
   assert all(x['owner']=='source' for x in c.inputs['source'].records)
  run('source-intent-during-target-attach-blocks-reference-switch',conflict)
  def busy(s,t):
   c=retained(s,t);consume(s)
   s.send('print -r -- BUSY_READY; IFS= read -r answer; print -r -- "LIVE:$answer"\n');s.expect(b'BUSY_READY\r\n')
   assert c.view_retained_source()=='VIEW_EXISTING_CONTEXT_NOT_NATIVE_REJOIN' and s.role=='RETAINED'
   # Known last observation used while foreground read cannot service query.
   old=s.events[-1];body=','.join([s.session,str(s.context),str(s.generation),str(old['epoch']),'99',str(s.initial).encode().hex(),str(s.initial).encode().hex()])
   s.operation('REJOIN_CONTEXT',2,body)
   s.send('busy-input\n');s.expect(b'LIVE:busy-input\r\n');assert result(s,2)[1]=='STALE_EPOCH'
   assert s.role=='RETAINED'
   consume(s,2);s.operation('REJOIN_CONTEXT',3,s.retain_body(99));assert result(s,3)[1]=='SOURCE_REJOINED'
  run('busy-view-is-not-rejoin-input-live-stale-then-fresh-idle-rejoin',busy)
  def pending(s,t):
   c=retained(s,t);consume(s)
   s.send('print -r -- HOLD:');s.expect(b'HOLD:')
   s.operation('REJOIN_CONTEXT',2,s.retain_body(99));s.wait('RETAIN_QUEUED',2)
   assert s.role=='RETAINED';s.control('RETAIN_CANCEL',2);assert result(s,2)[0]=='CANCELLED'
   s.send('live\n');s.expect(b'HOLD:live\r\n')
  run('rejoin-busy-pending-cancel-does-not-freeze-input',pending)
  def lost(s,t):
   c=retained(s,t);c.attach();t.wait_lost();t.audit_wait(1,'RETAIN_COMMITTED_UNREPORTED')
   assert t.ownership[1]=='UNKNOWN_CONNECTION_LOST'
   assert c.commit_references()=='UNKNOWN_OR_REJECTED_KEEP_SOURCE' and len(c.contexts)==2
   for k in c.contexts:
    try:c.close_context(k);raise AssertionError()
    except RuntimeError:pass
   t.line('print -r -- TARGET_AFTER_LOSS')
  run('lost-target-attach-receipt-both-contexts-retained-unknown',lost,fail_target='RETAIN_RESULT')
  def source_loss(s,t):
   c=Saga(s,t);c.begin();s.wait_lost();assert s.ownership[1]=='UNKNOWN_CONNECTION_LOST'
   try:c.attach();raise AssertionError()
   except RuntimeError:pass
   assert c.visible=='source' and len(c.contexts)==2
  run('lost-source-receipt-blocks-target-attach',source_loss,fail_source='RETAIN_RESULT')
  def ack_loss(s,t):
   c=retained(s,t);c.attach();result(t);t.acknowledge(1);t.wait_lost()
   assert t.ownership[1]=='COMMITTED'
   # Receipt remains known but channel availability is independently unavailable.
   assert not t.connected and len(c.contexts)==2
  run('lost-consume-ack-does-not-erase-delivered-attach-outcome',ack_loss,fail_target='RETAIN_CONSUMED')
  def duplicates(s,t):
   c=retained(s,t);body=t.retain_body(88);c.attach(body=body);first=result(t)
   t.operation('ATTACH_CONTEXT',1,body);assert result(t)==first
   t.operation('REJOIN_CONTEXT',1,body);t.wait('RETAIN_CONFLICT',1)
   t.operation('ATTACH_CONTEXT',2,body);t.wait('RETAIN_SLOT_BUSY',2)
   assert t.generation==2
  run('cross-operation-duplicate-conflict-and-non-evicting-slot',duplicates)
  def writes(s,t):
   c=retained(s,t);c.attach()
   c.inputs['source'].enqueue(b'\x1b[200~print -r -- PINNED\x1b[201~','paste');c.inputs['source'].flush();s.send('\n');s.expect(b'PINNED\r\n')
   s.send('print -r -- UTF:');c.inputs['source'].write('日'.encode()[:1],'ime');c.inputs['source'].write('日'.encode()[1:],'ime');s.send('\n');s.expect('UTF:日\r\n'.encode())
   result(t);assert c.commit_references()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
   assert not c.inputs['probed_target'].records
  run('queued-paste-and-multibyte-intents-never-split-across-owners',writes)
  def consumed_change(s,t):
   c=retained(s,t);c.attach();result(t)
   t.line('builtin cd -- '+shlex.quote(str(t.target)));t.snapshot()
   assert c.commit_references()=='REFERENCES_COMMITTED_LAST_OBSERVED'
   assert c.references[1]['physical']==str(t.target) and 'observation_sequence' in c.references[1]
  run('consumed-newer-target-CWD-not-overwritten-by-historical-attach',consumed_change)
  def known_loss(s,t):
   c=retained(s,t);c.attach();result(t);t.disconnect()
   assert c.commit_references()=='CHANNEL_UNAVAILABLE_KEEP_BOTH' and c.visible=='source'
  run('known-attach-but-unavailable-target-cannot-switch-route',known_loss)
  def rejoin_lost(s,t):
   c=retained(s,t);consume(s)
   # Real queued rejoin receipt is discarded, never promoted from owner metadata.
   s.operation('REJOIN_CONTEXT',2,s.retain_body(99));s.audit_wait(2,'RETAIN_FRAME_QUEUED',control=False);s.disconnect()
   assert s.ownership[2]=='UNKNOWN_CONNECTION_LOST' and len(c.contexts)==2
   assert c.view_retained_source()=='VIEW_EXISTING_CONTEXT_NOT_NATIVE_REJOIN'
   s.line('print -r -- SOURCE_INPUT_AFTER_UNKNOWN_REJOIN')
  run('lost-rejoin-receipt-keeps-both-and-no-fake-active-rejoin',rejoin_lost)
 print(f'RESULT: {n} native5 host cases passed; bounded saga, not production synchronization')
if __name__=='__main__':main()
