#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import argparse,os,signal,sys,tempfile,time,shlex
from pathlib import Path
sys.dont_write_bytecode=True
from client import Shell
from lifecycle import Context,Held
from saga import Saga

def final(s,i):return s.wait('RETAIN_RESULT',i)[3].split(',')
def ack(s,i):s.acknowledge(i);s.wait('RETAIN_CONSUMED',i)
def op(s,kind,i,to):s.operation(kind,i,s.retain_body(to));r=final(s,i);assert r[0]=='COMMITTED',r;return r

def blocked(fn):
 try:fn()
 except Held:return
 raise AssertionError('unsafe lifecycle action accepted')
def until(fn):
 end=time.monotonic()+5
 while not fn():
  assert time.monotonic()<end,'timed out';time.sleep(.01)

def main():
 p=argparse.ArgumentParser();p.add_argument('--zsh',type=Path,required=True);p.add_argument('--scratch',type=Path,required=True);a=p.parse_args();n=0
 with tempfile.TemporaryDirectory(dir=a.scratch) as temp:
  def run(name,test,fail=''):
   nonlocal n
   base=Path(temp)/name;base.mkdir();ss=[];contexts=[]
   try:
    for key in ['source','target']:
     r=base/key;r.mkdir();s=Shell(a.zsh.resolve(),r,fail=fail if key=='target' else '');ss.append(s)
    def context(s,input_owner=None):
     c=Context(s,input_owner);contexts.append(c);return c
    test(*ss,context);n+=1;print('PASS',name,flush=True)
   finally:
    for s in ss:
     c=next((x for x in contexts if x.shell is s),None)
     if not c or not c.closed:
      s.close()
      if c:os.close(c.parent_pidfd)
  def cycles(s,t,ctx):
   # Completed local reference/routing switches, including an ATTACHED source.
   c=Saga(s,t);c.begin();final(s,1);c.attach();final(t,1);assert c.commit_references()=='REFERENCES_COMMITTED_LAST_OBSERVED';ack(s,1);ack(t,1)
   op(t,'RETAIN_CONTEXT',2,89);ack(t,2)
   op(s,'REJOIN_CONTEXT',2,78);ack(s,2);op(s,'ATTACH_CONTEXT',3,79);ack(s,3)
   c.references=('source',s.snapshot(),'source');c.visible='source';c.write_current('print -r -- CYCLE_TWO\n');s.expect(b'CYCLE_TWO\r\n')
   op(s,'RETAIN_CONTEXT',4,80);ack(s,4);op(t,'REJOIN_CONTEXT',3,90);ack(t,3);op(t,'ATTACH_CONTEXT',4,91);ack(t,4)
   c.references=('target',t.snapshot(),'probed_target');c.visible='target';c.write_current('print -r -- CYCLE_THREE\n');t.expect(b'CYCLE_THREE\r\n')
   assert (s.role,t.role)==('RETAINED','ATTACHED')
  run('three-navigation-cycles-attached-context-can-be-next-source',cycles)
  def conflict(s,t,ctx):
   c=Saga(s,t);c.begin();final(s,1);c.attach();final(t,1)
   s.send('print -r -- CONFLICT\n');s.expect(b'CONFLICT\r\n');assert c.commit_references()=='INPUT_CONFLICT_KEEP_SOURCE_NO_REJOIN'
   ack(t,1);r=op(t,'DETACH_CONTEXT',2,89);assert r[1]=='TARGET_DETACHED';ack(t,2)
   assert c.visible=='source' and t.role=='RETAINED';c.view_retained_source();assert s.role=='RETAINED'
   ack(s,1);op(s,'REJOIN_CONTEXT',2,78);ack(s,2)
  run('source-input-conflict-after-attach-explicit-compensation-then-rejoin',conflict)
  def busy(s,t,ctx):
   op(t,'ATTACH_CONTEXT',1,88);ack(t,1)
   t.send('print -r -- HOLD:');t.expect(b'HOLD:')
   body=t.retain_body(89);t.operation('DETACH_CONTEXT',2,body);t.wait('RETAIN_QUEUED',2)
   assert t.role=='ATTACHED';t.control('RETAIN_CANCEL',2);assert final(t,2)[0]=='CANCELLED';ack(t,2)
   t.send('live\n');t.expect(b'HOLD:live\r\n');op(t,'DETACH_CONTEXT',3,89);ack(t,3)
  run('busy-compensation-pending-cancel-and-live-input',busy)
  def stale(s,t,ctx):
   op(t,'ATTACH_CONTEXT',1,88);ack(t,1);body=t.retain_body(89);t.line('print -r -- NEW_INPUT')
   t.operation('DETACH_CONTEXT',2,body);assert final(t,2)[1]=='STALE_EPOCH';assert t.role=='ATTACHED'
  run('compensation-revalidates-input-epoch',stale)
  def loss(s,t,ctx):
   op(t,'ATTACH_CONTEXT',1,88);ack(t,1);c=ctx(t)
   t.operation('DETACH_CONTEXT',2,t.retain_body(89));t.audit_wait(2,'RETAIN_FRAME_QUEUED',control=False);t.disconnect()
   assert t.ownership[2]=='UNKNOWN_CONNECTION_LOST'
   blocked(c.release);blocked(c.close_exited);blocked(lambda:c.terminate(True))
   t.line('print -r -- LIVE_UNKNOWN_COMPENSATION');assert not c.poll_parent()
  run('lost-compensation-receipt-holds-references-no-kill',loss)
  def close_live(s,t,ctx):
   c=ctx(t);op(t,'ATTACH_CONTEXT',1,88);ack(t,1);blocked(c.release)
   op(t,'DETACH_CONTEXT',2,89);blocked(c.release);ack(t,2);c.release()
   blocked(c.close_exited);blocked(c.terminate)
   assert c.terminate(True)=='USER_TERMINATION_REQUESTED_NOT_DETACH_SUCCESS'
   until(c.poll_parent);until(lambda:not c.live_members());assert c.close_exited()=='CLOSED_REAPED_NO_LIVE_SESSION_MEMBERS';assert c.user_terminated
   blocked(c.close_exited)
  run('actual-explicit-release-user-termination-reap-and-close',close_live)
  def eof(s,t,ctx):
   c=ctx(t);op(t,'RETAIN_CONTEXT',1,88);ack(t,1);t.disconnect();c.release()
   blocked(c.close_exited);assert not c.poll_parent()
   t.line('print -r -- EOF_NOT_DEATH');c.terminate(True);until(c.poll_parent);until(lambda:not c.live_members());c.close_exited()
  run('channel-EOF-is-not-process-death-or-successful-close',eof)
  def natural(s,t,ctx):
   c=ctx(t);op(t,'RETAIN_CONTEXT',1,88);ack(t,1)
   flag=t.root/'parent-exit'
   script=t.root/'survivor.py';script.write_text("""import signal,time,os,sys
from pathlib import Path
child=os.fork()
if child==0:
 signal.signal(signal.SIGHUP,signal.SIG_IGN);signal.signal(signal.SIGTTOU,signal.SIG_IGN)
 os.setpgid(0,0);os.tcsetpgrp(0,os.getpid())
 print('FOREGROUND_SURVIVOR',flush=True)
 while True:time.sleep(1)
while not Path(sys.argv[1]).exists():time.sleep(.01)
os._exit(0)
""")
   # Explicit test-user exec: channel retires while the actual parent PID lives.
   # Its helper later exits naturally with status 0, leaving a real foreground child.
   t.send('exec python3 '+shlex.quote(str(script))+' '+shlex.quote(str(flag))+'\n');t.expect(b'FOREGROUND_SURVIVOR')
   assert os.tcgetpgrp(t.fd)!=t.pid and not c.poll_parent()
   flag.touch();until(c.poll_parent);assert os.waitstatus_to_exitcode(c.exit_status)==0
   c.release();assert c.live_members();blocked(c.close_exited)
   c.terminate(True);until(lambda:not c.live_members());c.close_exited()
  run('natural-parent-exit-does-not-close-live-foreground-descendant',natural)
  def exited(s,t,ctx):
   c=ctx(t);t.send('exit 0\n');until(c.poll_parent);assert os.waitstatus_to_exitcode(c.exit_status)==0
   c.release();assert c.close_exited()=='CLOSED_REAPED_NO_LIVE_SESSION_MEMBERS';assert not c.user_terminated
  run('natural-exit-reap-release-close-without-termination',exited)
  def identity(s,t,ctx):
   op(t,'ATTACH_CONTEXT',1,88);ack(t,1);body=t.retain_body(89)
   t.operation('DETACH_CONTEXT',2,body);r=final(t,2)
   t.operation('DETACH_CONTEXT',2,body);assert final(t,2)==r
   t.operation('RETAIN_CONTEXT',2,body);t.wait('RETAIN_CONFLICT',2)
   t.operation('REJOIN_CONTEXT',3,t.retain_body(90));t.wait('RETAIN_SLOT_BUSY',3)
   assert t.generation==3
  run('detach-duplicate-kind-identity-and-unconsumed-slot-pressure',identity)
  def queued(s,t,ctx):
   c=Saga(s,t);c.begin();final(s,1);ack(s,1)
   record=c.inputs['source'].enqueue('print -r -- REGISTERED_QUEUE_LIVE\n','ime')
   resource=ctx(s,c.inputs['source']);blocked(resource.release)
   c.inputs['source'].flush();s.expect(b'REGISTERED_QUEUE_LIVE\r\n');resource.release()
   assert record['owner']=='source';blocked(resource.close_exited)
   resource.terminate(True);until(resource.poll_parent);until(lambda:not resource.live_members());resource.close_exited()
  run('registered-queued-input-prevents-release-and-stays-source-owned',queued)
  def no_auto_death(s,t,ctx):
   op(t,'ATTACH_CONTEXT',1,88);ack(t,1);c=ctx(t)
   t.operation('DETACH_CONTEXT',2,t.retain_body(89));t.audit_wait(2,'RETAIN_FRAME_QUEUED',control=False);t.disconnect()
   t.send('exit 0\n');until(c.poll_parent)
   assert t.ownership[2]=='UNKNOWN_CONNECTION_LOST';blocked(c.release);blocked(c.close_exited)
  run('actual-parent-death-does-not-fabricate-unknown-compensation-outcome',no_auto_death)
 print(f'RESULT: {n} native6 lifecycle host cases passed; test-only lifecycle, no production adoption')
if __name__=='__main__':main()
