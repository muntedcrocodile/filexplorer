#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual independently supervised local AF_UNIX/PTY cases. No TCP/sshd/device."""
import argparse,ctypes,hashlib,importlib.util,json,os,select,signal,subprocess,sys,time
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent;ROOT=HERE.parents[2]
spec=importlib.util.spec_from_file_location('original_s5_oracle',HERE.parent/'ssh-custodian-s5-retirement/protocol_oracle.py');s5=importlib.util.module_from_spec(spec);spec.loader.exec_module(s5)
def line(stream,deadline):
 data=bytearray()
 while not data.endswith(b'\n'):
  left=deadline-time.monotonic();assert left>0 and select.select([stream],[],[],left)[0],'Bounded actual supervisor observation'
  b=os.read(stream.fileno(),1);assert b,'Actual supervisor stream EOF';data+=b;assert len(data)<=128
 return data.decode('ascii').rstrip('\n').split('|')
class ActualChildReference:
 # Test resource handle resolved from the ACTUAL captured parent's kernel child
 # relation before any source effect, not an authority/adoption API.
 def __init__(self,pid,start):self.pid=pid;self.start=start
 def poll(self):
  value=s5.identity(self.pid)
  return None if value and value[0]==self.start and value[2]!='Z' else 0
 def wait(self,timeout):
  end=time.monotonic()+timeout
  while True:
   try:
    if os.waitpid(self.pid,os.WNOHANG)[0]==self.pid:return 0 # Actual adopted child only after supervisor loss.
   except ChildProcessError:pass # The still-live actual supervisor must reap its own child.
   value=s5.identity(self.pid)
   if value is None or value[0]!=self.start:return 0
   assert time.monotonic()<end,'Exact owned keeper did not retire/reap'
   time.sleep(.005)
class Fixture(s5.Fixture):
 def __init__(self,binaries,shell,fault=None):self.close_fault=fault;self.supervisor=None;self.supervisor_identity=None;super().__init__(binaries,shell)
 def start(self):
  self.supervisor=subprocess.Popen([str(self.binary/('supervisor-close-fault' if self.close_fault else 'supervisor')),str(self.binary/'custodian'),str(self.state),str(self.sock),str(self.shell),str(self.cwd),str(self.home),str(self.ti),'0123456789abcdef0123456789abcdef'],stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,start_new_session=True,bufsize=0,env={'PATH':'/usr/bin:/bin','LC_ALL':'C.UTF-8',**({'FXS6_TEST_CLOSE_INDEX':str(self.close_fault[0]),'FXS6_TEST_CLOSE_AFTER':str(self.close_fault[1]),'FXS6_TEST_CLOSE_MARKER':str(self.root/'supervisor-close-marker')} if self.close_fault else {})})
  own=s5.identity(self.supervisor.pid);assert own and own[1]==os.getpid()
  self.supervisor_identity={'pid':self.supervisor.pid,'startTicks':own[0],'parent':own[1],'session':own[3]}
  report=line(self.supervisor.stdout,time.monotonic()+3);assert report[:2]==['FXS6','CHILD_CAPTURED'];pid=int(report[2]);end=time.monotonic()+3
  while True:
   actual=s5.identity(pid)
   assert actual and actual[1]==self.supervisor.pid,'No adopted/PID-file child membership'
   if actual[3]==pid and Path(f'/proc/{pid}/exe').resolve()==(self.binary/'custodian').resolve():break
   assert time.monotonic()<end;time.sleep(.005)
  self.remember(pid);self.daemon=ActualChildReference(pid,actual[0]);self.keeper_identity={'pid':pid,'startTicks':actual[0],'parent':actual[1],'session':actual[3]}
  while not self.sock.exists():
   assert self.daemon.poll() is None and self.supervisor.poll() is None;assert time.monotonic()<end;time.sleep(.005)
 def supervisor_fact(self,state):
  end=time.monotonic()+3
  for _ in range(8):
   report=line(self.supervisor.stdout,end);assert report[0]=='FXS6'
   if report[1]==state:return report
  raise AssertionError('Bounded lifecycle observation count')
 def signal_supervisor(self,sig):
  actual=s5.identity(self.supervisor.pid);assert actual and actual[0]==self.supervisor_identity['startTicks']
  os.kill(self.supervisor.pid,sig)
 def close(self):
  try:super().close()
  finally:
   if self.supervisor:
    if self.supervisor.poll() is None:
     try:self.supervisor.wait(timeout=2)
     except subprocess.TimeoutExpired:self.signal_supervisor(signal.SIGKILL);self.supervisor.wait(timeout=2) # Deliberate exact-owned fixture termination only.
    if self.supervisor.stdout:self.supervisor.stdout.close()
    value=s5.identity(self.supervisor_identity['pid']);assert not value or value[0]!=self.supervisor_identity['startTicks']
    self.identities.append(self.supervisor_identity)

def supervisor_loss(f):
 c=f.bridge();c.open();s5.snapshot(c);pid,start=f.source();keeper=f.keeper_identity
 key,value=c.input_bytes(b"surviving_supervisor='original'; print -r -- SUPERVISOR_READ_READY; read -r supervisor_value; print -r -- SUPERVISOR_READ:$supervisor_value:$surviving_supervisor\n");c.ack(key,value);c.data_contains(b'\r\nSUPERVISOR_READ_READY\r\n')
 f.signal_supervisor(signal.SIGKILL);assert f.supervisor.wait(timeout=2)==-signal.SIGKILL
 assert s5.identity(keeper['pid'])[0]==keeper['startTicks'] and s5.identity(pid)[0]==start
 assert s5.identity(pid)[1]==keeper['pid'],'Native original parent must remain actual keeper'
 new=s5.replace_bridge(f,c);s5.attach(new)
 key,value=new.input_bytes('actual-supervisor-loss界\n'.encode());new.ack(key,value);new.data_contains('SUPERVISOR_READ:actual-supervisor-loss界:original'.encode())
 assert s5.identity(pid)[0]==start and s5.identity(pid)[1]==keeper['pid']
 return 'actual original supervisor SIGKILL/reap while independent SAME keeper/PTY/nativeparent/shell/read/vars survive; actual oldbridge loss +committed freshcontroller restores original input, no replacement/PIDadoption'
def supervisor_stop_held(f):
 c=f.bridge();c.open();s5.snapshot(c);pid,start=f.source()
 key,value=c.input_bytes(b'print -r -- SUPERVISOR_STOP_READY; read -r stop_value; print -r -- SUPERVISOR_STOP:$stop_value\n');c.ack(key,value);c.data_contains(b'\r\nSUPERVISOR_STOP_READY\r\n')
 f.signal_supervisor(signal.SIGTERM);observed=f.supervisor_fact('STOP_HELD');assert int(observed[2])==f.daemon.pid
 assert f.supervisor.poll() is None and f.daemon.poll() is None and s5.identity(pid)[0]==start
 key,value=c.input_bytes(b'original-live-input\n');c.ack(key,value);c.data_contains(b'\r\nSUPERVISOR_STOP:original-live-input\r\n')
 f.signal_supervisor(signal.SIGHUP);assert f.supervisor.poll() is None and s5.identity(pid)[0]==start
 return 'actual supervisor TERM request emitsHELD/keeps actualchildreference and doesnot signal/close source/foreground; subsequent HUP no escalation, same source real input stillworks'
def keeper_loss_unknown(f):
 c=f.bridge();c.open();s5.snapshot(c)
 command=b"/usr/bin/python3 -c 'import os,signal,time; signal.signal(signal.SIGHUP,signal.SIG_IGN); open(\"supervisor-escaped-ready\",\"w\").write(str(os.getpid())); time.sleep(30)'\n"
 key,value=c.input_bytes(command);c.ack(key,value);ready=f.cwd/'supervisor-escaped-ready';end=time.monotonic()+3
 while not ready.exists():assert time.monotonic()<end;time.sleep(.005)
 f.collect();escaped=int(ready.read_text());assert escaped in f.known and s5.identity(escaped)[0]==f.known[escaped]
 before=(f.state/'state').read_bytes();f.signal(f.daemon.pid,signal.SIGKILL)
 observed=f.supervisor_fact('CHILD_EXIT_SOURCE_UNKNOWN');assert int(observed[2])==f.daemon.pid and f.supervisor.wait(timeout=2)==70
 assert s5.identity(escaped) and s5.identity(escaped)[0]==f.known[escaped],'Actual escaped foreground work must not be claimed retired'
 assert (f.state/'state').read_bytes()==before
 assert s5.identity(f.daemon.pid) is None # Actual supervisor reaped its OWN original child, not source/escaped-work closure.
 return 'actual keeper SIGKILL is reaped as original supervisor child, SOURCE_UNKNOWN/no autorestart; real owned foreground Python remainslive and original durableepochunchanged, no process-death/EOF=>allworkclosed fiction'

def supervisor_close_unknown(f):
 c=f.bridge();c.open();s5.snapshot(c);pid,start=f.source()
 observed=f.supervisor_fact('LOCAL_REFERENCE_HELD');assert int(observed[2])==f.daemon.pid
 marker=f.root/'supervisor-close-marker';fields=marker.read_text().split(':');assert int(fields[0])==f.supervisor.pid and fields[2]=='1'
 key,value=c.input_bytes(b'print -r -- CLOSE_UNKNOWN_READY; read -r close_value; print -r -- CLOSE_UNKNOWN:$close_value\n');c.ack(key,value);c.data_contains(b'\r\nCLOSE_UNKNOWN_READY\r\n')
 f.signal_supervisor(signal.SIGTERM);f.supervisor_fact('STOP_HELD')
 assert f.supervisor.poll() is None and s5.identity(pid)[0]==start
 key,value=c.input_bytes(b'same-original-source\n');c.ack(key,value);c.data_contains(b'\r\nCLOSE_UNKNOWN:same-original-source\r\n')
 f.signal_supervisor(signal.SIGHUP);assert marker.read_text().split(':')[2]=='1' and f.supervisor.poll() is None
 return 'actual supervisor original close'+str(f.close_fault[0])+('after' if f.close_fault[1] else 'before')+'nativeeffect remains SAMEreference HELD/once-only; stop/HUP neverretry orkill; same keeper/PTY/sourceinput remainsgenuine'

def main():
 p=argparse.ArgumentParser();p.add_argument('--binaries',type=Path,required=True);p.add_argument('--shell',type=Path,required=True);p.add_argument('--result',type=Path,required=True);p.add_argument('--case',choices=['supervisor_loss','supervisor_stop_held','keeper_loss_unknown']);a=p.parse_args()
 assert hashlib.sha256(a.shell.read_bytes()).hexdigest()==s5.EXPECTED
 libc=ctypes.CDLL(None,use_errno=True);old=ctypes.c_int();assert libc.prctl(37,ctypes.byref(old),0,0,0)==0 and libc.prctl(36,1,0,0,0)==0
 cases=[]
 try:
  for test,fault in [(supervisor_loss,None),(supervisor_stop_held,None),(keeper_loss_unknown,None)]+[(supervisor_close_unknown,(index,after)) for index in range(1,5) for after in range(2)]:
   if a.case and a.case!=test.__name__:continue
   f=Fixture(a.binaries.resolve(),a.shell.resolve(),fault)
   try:detail=test(f)
   finally:f.close()
   cases.append({'name':test.__name__+(':'+str(fault) if fault else ''),'result':'PASS','detail':detail,'exactOwnedProcesses':f.identities,'actualKeeperIdentity':f.keeper_identity,'actualSupervisorIdentity':f.supervisor_identity,'cleanup':'explicit exact owned termination/reap/all original PID+start identities absent; no production retirement claim'})
 finally:assert libc.prctl(36,old.value,0,0,0)==0
 a.result.parent.mkdir(parents=True,exist_ok=True);a.result.write_text(json.dumps({'cases':cases,'shell_sha256':s5.EXPECTED,'host_only':True,'network_docker_device_sshd_or_install':False,'productionCustodianAuthority':False,'systemd_cgroup_logout_reboot_or_keeper_crash_recovery':False},indent=2)+'\n');print(f'PASS{len(cases)} actual independent-supervisor/keeper/AF_UNIX/PTY lifetime cases; exactownedcleanup, no deployment/mapped authority')
if __name__=='__main__':main()
