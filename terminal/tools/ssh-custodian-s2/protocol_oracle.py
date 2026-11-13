#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Owned AF_UNIX/child HOST tests, no TCP/Docker/SSH/device or production admission."""
import argparse,ctypes,hashlib,json,os,select,shutil,signal,socket,struct,subprocess,sys,tempfile,time
from pathlib import Path
sys.dont_write_bytecode=True
ROOT=Path(__file__).resolve().parents[3]
HEADER=struct.Struct('!4sHHIQ'); ENV=struct.Struct('!32s32s32sQQQ'); LIMIT=999999999
EXPECTED='7d434d8b84082edbb06945551445cb322d879ba1e159945051e4793e2d5540c6'
class Frame:
 def __init__(self,kind,body):
  self.kind=kind;self.service,self.source,self.attachment,self.generation,self.id,self.cursor=ENV.unpack(body[:120]);self.body=body[120:]
class Client:
 def __init__(self,process):
  self.process=process;self.input=process.stdin;self.output=process.stdout;self.in_serial=0;self.out_serial=0;self.id=0;self.position=None;self.native=None;self.native_seq=0;self.data=bytearray();self.pending=[];self.frames=0
 def send(self,kind,body):
  self.in_serial+=1;packet=HEADER.pack(b'FXC2',2,kind,len(body),self.in_serial)+body
  self.input.write(packet);self.input.flush()
 def read_exact(self,n,deadline):
  out=bytearray()
  while len(out)<n:
   left=deadline-time.monotonic()
   if left<=0 or not select.select([self.output],[],[],left)[0]:raise TimeoutError('Bounded bridge delivery deadline')
   piece=os.read(self.output.fileno(),n-len(out))
   if not piece:raise EOFError('Actual bridge closed')
   out.extend(piece)
  return bytes(out)
 def read(self,timeout=3):
  end=time.monotonic()+timeout;header=self.read_exact(20,end);magic,version,kind,n,seq=HEADER.unpack(header)
  assert magic==b'FXC2' and version==2 and 101<=kind<=113 and 120<=n<=32768 and seq==self.out_serial+1
  self.out_serial=seq;f=Frame(kind,self.read_exact(n,end));self.frames+=1;assert self.frames<8192
  if f.generation:
   assert f.generation==1 and 0<f.cursor<=LIMIT
   if self.position:assert f.cursor>self.position.cursor and f.service==self.position.service and f.source==self.position.source and f.attachment==self.position.attachment
   self.position=f
  if kind==107:
   text=f.body.decode('ascii');parts=text.split('|',3);fields=parts[2].split(',');sid=fields[0];seq=int(fields[2]);assert seq==self.native_seq+1
   if self.native is None:assert parts[0]=='READY' and seq==1 and parts[3]=='5.9.2-native7';self.native=sid
   assert sid==self.native;self.native_seq=seq
  if kind==109:
   assert len(f.body)>8;self.data.extend(f.body[8:]);assert len(self.data)<=2*1024*1024
  return f
 def wait(self,kind,predicate=lambda f:True,timeout=3):
  end=time.monotonic()+timeout
  for i,f in enumerate(self.pending):
   if f.kind==kind and predicate(f):return self.pending.pop(i)
  while time.monotonic()<end:
   f=self.read(max(.001,end-time.monotonic()))
   if f.kind==kind and predicate(f):return f
   self.pending.append(f);assert len(self.pending)<=2048
  raise TimeoutError('Expected actual correlated frame')
 def data_contains(self,needle,timeout=3):
  end=time.monotonic()+timeout
  while needle not in self.data:
   assert time.monotonic()<end, 'Expected genuine PTY bytes'
   try:f=self.read(max(.001,end-time.monotonic()));self.pending.append(f)
   except TimeoutError as error:raise AssertionError('Own fixture PTY tail: '+repr(bytes(self.data[-2048:]))) from error
  return True
 def envelope(self,id,zero=False):
  p=self.position
  return ENV.pack(self.service,b'\0'*32 if zero else p.source,b'\0'*32 if zero else p.attachment,0 if zero else p.generation,id,0 if zero else p.cursor)
 def hello(self):
  challenge=os.urandom(32);self.send(1,challenge);f=self.wait(101);assert f.body[:32]==challenge and f.source==b'\0'*32 and f.generation==0 and f.cursor==0
  assert struct.unpack('!QQ',f.body[48:])==(1,19);self.service=f.service
 def open(self):
  self.id+=1;self.send(2,self.envelope(self.id,True)+struct.pack('!HHHH',24,80,0,0)+os.urandom(16));f=self.wait(102)
  assert f.id==self.id and f.body[0]==1 and len(f.body)==17;self.wait(107,lambda f:f.body.startswith(b'READY|'));return f
 def input_bytes(self,body,origin=0,id=None):
  if id is None:self.id+=1;id=self.id
  self.send(3,self.envelope(id)+bytes([origin])+struct.pack('!Q',id)+body)
  f=self.wait(103,lambda f:f.id==id);state,n,generation=struct.unpack('!BIQ',f.body);assert n==len(body) and state in (1,2)
  return id,f
 def ack(self,id,f):
  self.send(4,self.envelope(id)+f.body);return self.wait(104,lambda x:x.id==id)
 def resize(self,rows,cols):
  self.id+=1;self.send(5,self.envelope(self.id)+struct.pack('!HHHH',rows,cols,0,0));f=self.wait(105,lambda x:x.id==self.id);assert f.body==b'\x01'

def identity(pid):
 try:
  data=Path(f'/proc/{pid}/stat').read_text();end=data.rindex(')');fields=data[end+2:].split();return (int(fields[19]),int(fields[1]),fields[0],int(fields[3]))
 except (FileNotFoundError,ProcessLookupError):return None
class Fixture:
 def __init__(self,binary,shell):
  self.root=Path(tempfile.mkdtemp(prefix='fx-custodian-s2-'));self.binary=binary;self.shell=shell;self.known={};self.identities=[];self.bridges=[];self.client=None;self.daemon=None
  self.state=self.root/'state';self.state.mkdir(mode=0o700);self.cwd=self.root/'cwd 界\nline';self.cwd.mkdir(mode=0o700);self.home=self.root/'home 界\nline';self.home.mkdir(mode=0o700)
  self.ti=self.root/'terminfo';(self.ti/'x').mkdir(parents=True,mode=0o700)
  asset=ROOT/'shell-runtime/build/generated-interop-shell/assets/filexplorer-shell/terminfo/x/xterm-256color'
  assert hashlib.sha256(asset.read_bytes()).hexdigest()=='8958dfd2e04f5f819ff72977469f5149a642e4b40c9037267bc6d92525ae1084'
  shutil.copyfile(asset,self.ti/'x/xterm-256color');self.sock=self.root/'control.sock'
  subprocess.run([str(binary/'custodian'),'--initialize',str(self.state)],check=True,timeout=3,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  self.start()
 def remember(self,pid):
  value=identity(pid)
  if value:
   assert len(self.identities)<128
   if self.known.get(pid)!=value[0]:self.identities.append({'pid':pid,'startTicks':value[0],'parent':value[1],'session':value[3]})
   self.known[pid]=value[0]
 def start(self):
  self.daemon=subprocess.Popen([str(self.binary/'custodian'),str(self.state),str(self.sock),str(self.shell),str(self.cwd),str(self.home),str(self.ti),'0123456789abcdef0123456789abcdef'],stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True)
  self.remember(self.daemon.pid);end=time.monotonic()+3
  while not self.sock.exists():
   assert self.daemon.poll() is None, 'Daemon startup refused';assert time.monotonic()<end;time.sleep(.01)
 def bridge(self):
  p=subprocess.Popen([str(self.binary/'bridge'),str(self.sock)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,bufsize=0)
  self.bridges.append(p);self.remember(p.pid);self.client=Client(p);self.client.hello();return self.client
 def collect(self):
  if not self.daemon:return
  queue=[self.daemon.pid]
  while queue:
   parent=queue.pop();value=identity(parent)
   if not value or self.known.get(parent)!=value[0]:continue
   try:children=[int(s) for s in Path(f'/proc/{parent}/task/{parent}/children').read_text().split()]
   except FileNotFoundError:continue
   for pid in children:
    fact=identity(pid)
    if fact and fact[1]==parent:self.remember(pid);queue.append(pid)
 def source(self):
  self.collect();children=[p for p in self.known if p!=self.daemon.pid and identity(p) and identity(p)[1]==self.daemon.pid and Path(f'/proc/{p}/exe').resolve()==self.shell.resolve()]
  assert len(children)==1 and identity(children[0])[3]==children[0];return children[0],identity(children[0])[0]
 def signal(self,pid,sig):
  value=identity(pid)
  if value and value[0]==self.known.get(pid):
   try:os.kill(pid,sig)
   except ProcessLookupError:pass
 def stop(self):
  self.collect()
  # Ordinary exit first, then deliberate EXACT fixture termination; not production close.
  if self.client and self.client.position and self.client.process.poll() is None:
   try:self.client.input_bytes(b'exit\n')
   except (BrokenPipeError,EOFError,TimeoutError,AssertionError):pass
  bridge_ids={p.pid for p in self.bridges}
  source_ids=[pid for pid in self.known if (not self.daemon or pid!=self.daemon.pid) and pid not in bridge_ids]
  for sig,wait in ((signal.SIGHUP,.3),(signal.SIGTERM,.3),(signal.SIGKILL,.3)):
   self.collect()
   source_ids=[pid for pid in self.known if (not self.daemon or pid!=self.daemon.pid) and pid not in bridge_ids]
   for pid in source_ids:self.signal(pid,sig)
   end=time.monotonic()+wait
   while time.monotonic()<end:
    for pid in source_ids:
     try:os.waitpid(pid,os.WNOHANG)
     except ChildProcessError:pass
    if all(identity(pid) is None for pid in source_ids):break
    time.sleep(.01)
  for p in self.bridges:
   if p.poll() is None:self.signal(p.pid,signal.SIGTERM)
   try:p.wait(timeout=2)
   except subprocess.TimeoutExpired:self.signal(p.pid,signal.SIGKILL);p.wait(timeout=2)
   if p.stdin:p.stdin.close()
   if p.stdout:p.stdout.close()
  if self.daemon:
   if self.daemon.poll() is None:self.signal(self.daemon.pid,signal.SIGTERM)
   self.daemon.wait(timeout=2)
  for pid in self.known:
   try:os.waitpid(pid,os.WNOHANG)
   except ChildProcessError:pass
  survivors=[pid for pid,start in self.known.items() if identity(pid) and identity(pid)[0]==start]
  assert not survivors, 'Exact owned survivor retained; private tree not removed'
  self.client=None;self.bridges=[];self.daemon=None
 def close(self):self.stop();shutil.rmtree(self.root)

def continuity(f):
 c=f.bridge();c.open();pid,start=f.source()
 sockets=[(fd.name,os.readlink(fd)) for fd in Path(f'/proc/{pid}/fd').iterdir() if os.readlink(fd).startswith('socket:[')]
 assert len(sockets)==1;native_fd,before=sockets[0] # pinned native7 movefd relocates inherited fd3
 for fd in Path(f'/proc/{pid}/fd').iterdir():
  try:target=os.readlink(fd)
  except FileNotFoundError:continue
  assert str(f.state) not in target and str(f.sock) not in target, 'Source inherited daemon private FD'
 id,r=c.input_bytes(b'H3S_KEEP=kept; print -r -- READ_READY; read -r H3S_VALUE; print -r -- H3S_READ:${H3S_VALUE}:${H3S_KEEP}\n');assert r.body[0]==1;c.ack(id,r);c.data_contains(b'\r\nREAD_READY\r\n')
 id,r=c.input_bytes('value界\n'.encode(),origin=2);assert r.body[0]==1;c.ack(id,r);c.data_contains('H3S_READ:value界:kept'.encode())
 c.resize(37,101);id,r=c.input_bytes(b'stty size\n');c.ack(id,r);c.data_contains(b'37 101')
 id,r=c.input_bytes(b'( sleep 0.2; print -r -- detached-ok > detached-done ) & wait; read -r H3S_STOP\n');assert r.body[0]==1
 f.collect();c.process.kill();c.process.wait(timeout=2)
 end=time.monotonic()+3
 while not (f.cwd/'detached-done').exists():assert time.monotonic()<end;time.sleep(.01)
 assert (f.cwd/'detached-done').read_text()=='detached-ok\n';assert f.daemon.poll() is None and identity(pid)[0]==start
 assert os.readlink(f'/proc/{pid}/fd/{native_fd}')==before, 'Bridge loss closed original native control'
 return 'same-shell variables/builtin-read/Unicode cwd+home/resize, bridge death preserves exact source+native FD+foreground work'
def duplicate(f):
 c=f.bridge();c.open();command=b'print -r -- DUP_PROOF\n';id,r=c.input_bytes(command);assert r.body[0]==1
 _,again=c.input_bytes(command,id=id);assert again.body==r.body
 c.send(3,c.envelope(id)+b'\0'+struct.pack('!Q',id)+b'print -r -- WRONG_EFFECT\n');bad=c.wait(112,lambda x:x.id==id);assert struct.unpack('!HH',bad.body)==(3,15)
 c.ack(id,r);c.data_contains(b'\r\nDUP_PROOF\r\n')
 for origin in range(6):
  marker=f'ORIGIN_{origin}'.encode();id,r=c.input_bytes(b'print -r -- '+marker+b'\n',origin);assert r.body[0]==1;c.ack(id,r);c.data_contains(b'\r\n'+marker+b'\r\n')
 assert c.data.count(b'\r\nDUP_PROOF\r\n')==1 and b'WRONG_EFFECT' not in c.data
 return 'exact duplicate historical INPUT_RESULT without replay, conflicting payload refused, all6 origins actual PTY'
def malformed(f):
 raw=socket.socket(socket.AF_UNIX,socket.SOCK_SEQPACKET);raw.connect(str(f.sock));raw.send(HEADER.pack(b'FXC2',2,1,0x7fffffff,1));raw.settimeout(2);assert raw.recv(1)==b'';raw.close()
 f.collect();assert not [p for p in f.known if identity(p) and Path(f'/proc/{p}/exe').resolve()==f.shell.resolve()]
 c=f.bridge();c.open();sid=c.native
 id,r=c.input_bytes(b"/usr/bin/python3 -c 'print(\"READY|0|0000000000000000,1,1,1,1,ACTIVE|5.9.2-native7\")'\n");c.ack(id,r)
 c.data_contains(b'READY|0|0000000000000000');assert c.native==sid and sid!='0000000000000000'
 return 'oversized header refuses before source allocation; child PTY forged READY remains DATA'
def restart(f):
 c=f.bridge();c.open();before=(f.state/'state').read_bytes();f.stop()
 assert f.sock.exists();f.sock.unlink() # exact dead fixture socket only; original journal untouched
 f.start();c=f.bridge();c.id=1;c.send(2,c.envelope(1,True)+struct.pack('!HHHH',24,80,0,0)+os.urandom(16));ref=c.wait(112)
 assert struct.unpack('!HH',ref.body)==(2,12);assert (f.state/'state').read_bytes()==before
 f.collect();assert not [p for p in f.known if identity(p) and Path(f'/proc/{p}/exe').resolve()==f.shell.resolve()]
 return 'service restart retains historical epoch, refuses source resurrection/replay; no PID recovery oracle'
def asynchronous_writer(f):
 c=f.bridge();c.open();pid,start=f.source();f.collect()
 writers=[p for p in f.known if p!=pid and p!=f.daemon.pid and identity(p) and identity(p)[1]==f.daemon.pid and Path(f'/proc/{p}/exe').resolve()==(f.binary/'custodian').resolve()]
 assert len(writers)==1;writer=writers[0]
 id,r=c.input_bytes(b'H3S_OLD=original; print -r -- ASYNC_READ_READY; read -r H3S_RESPONSE; print -r -- ASYNC_DONE:${H3S_RESPONSE}:${H3S_OLD}\n');c.ack(id,r);c.data_contains(b'\r\nASYNC_READ_READY\r\n')
 f.signal(writer,signal.SIGSTOP)
 end=time.monotonic()+2
 while identity(writer)[2] not in ('T','t'):assert time.monotonic()<end;time.sleep(.005)
 c.id+=1;request=c.id;c.send(6,c.envelope(request)+b'\x01')
 id,r=c.input_bytes(b'old-cwd-live\n',origin=2);assert r.body[0]==1;c.ack(id,r);c.data_contains(b'ASYNC_DONE:old-cwd-live:original')
 assert not [x for x in c.pending if x.kind==106 and x.id==request], 'CONTROL_ID cannot precede writer ACK'
 f.signal(writer,signal.SIGCONT);receipt=c.wait(106,lambda x:x.id==request);native=struct.unpack('!Q',receipt.body)[0];assert native==1
 assert (f.state/'control-000000001').stat().st_size==256
 c.send(6,c.envelope(request)+b'\x01');assert c.wait(106,lambda x:x.id==request).body==receipt.body
 f.signal(writer,signal.SIGSTOP)
 end=time.monotonic()+2
 while identity(writer)[2] not in ('T','t'):assert time.monotonic()<end;time.sleep(.005)
 c.id+=1;uncertain=c.id;c.send(6,c.envelope(uncertain)+b'\x01')
 # Give the actor a complete ordered receive turn, but no fsync completion/ACK.
 id,r=c.input_bytes(b'print -r -- WRITER_STOP_INPUT_LIVE\n');c.ack(id,r);c.data_contains(b'\r\nWRITER_STOP_INPUT_LIVE\r\n')
 f.signal(writer,signal.SIGKILL);unknown=c.wait(113,lambda x:x.id==uncertain);assert struct.unpack('!HH',unknown.body)==(6,11)
 id,r=c.input_bytes(b'print -r -- WRITER_LOSS_INPUT_LIVE:${H3S_OLD}\n');c.ack(id,r);c.data_contains(b'\r\nWRITER_LOSS_INPUT_LIVE:original\r\n')
 assert identity(pid)[0]==start and f.daemon.poll() is None
 return 'actual metadata child stopped during pending admission: builtin-read/input/6origins source live, ID only after actual durable ACK, later writer loss UNKNOWN without input freeze/replay'

def main():
 p=argparse.ArgumentParser();p.add_argument('--binaries',type=Path,required=True);p.add_argument('--shell',type=Path,required=True);p.add_argument('--result',type=Path,required=True);a=p.parse_args()
 assert hashlib.sha256(a.shell.read_bytes()).hexdigest()==EXPECTED
 libc=ctypes.CDLL(None,use_errno=True);old=ctypes.c_int();assert libc.prctl(37,ctypes.byref(old),0,0,0)==0;assert libc.prctl(36,1,0,0,0)==0
 cases=[]
 try:
  for test in (continuity,duplicate,malformed,restart,asynchronous_writer):
   f=Fixture(a.binaries.resolve(),a.shell.resolve())
   try:detail=test(f)
   finally:f.close()
   cases.append({'name':test.__name__,'result':'PASS','detail':detail,'exactOwnedProcesses':f.identities,'cleanup':'all captured PID/start identities absent after explicit owned teardown/reap'})
 finally:assert libc.prctl(36,old.value,0,0,0)==0
 a.result.parent.mkdir(parents=True,exist_ok=True);a.result.write_text(json.dumps({'cases':cases,'shell_sha256':EXPECTED,'source_inputs':{str(x.relative_to(ROOT)):hashlib.sha256(x.read_bytes()).hexdigest() for x in Path(__file__).parent.glob('*') if x.is_file()},'host_only':True,'ssh_tcp_docker_device':False,'custodian_v2_admission':False,'cleanup':'exact owned children reaped/absent, fresh private trees removed'},indent=2)+'\n')
 print(f'PASS{len(cases)} actual AF_UNIX/bridge/PTY/private-journal host cases; exact cleanup; no production admission')
if __name__=='__main__':main()
