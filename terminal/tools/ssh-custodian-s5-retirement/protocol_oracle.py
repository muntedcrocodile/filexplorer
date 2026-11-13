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
  self.process=process;self.input=process.stdin;self.output=process.stdout;self.in_serial=0;self.out_serial=0;self.id=0;self.position=None;self.native=None;self.native_seq=0;self.data=bytearray();self.pending=[];self.frames=0;self.native_events=[];self.input_generation=0;self.cwd=None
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
  assert magic==b'FXC2' and version==2 and (101<=kind<=113 or kind in (116,118,119,120,121,122,123,124,125,126,127,128,129,130,131)) and 120<=n<=32768 and seq==self.out_serial+1
  self.out_serial=seq;f=Frame(kind,self.read_exact(n,end));self.frames+=1;assert self.frames<8192
  if f.generation:
   assert f.generation>=1 and 0<f.cursor<=LIMIT
   if self.position:
    assert f.cursor>self.position.cursor and f.service==self.position.service and f.source==self.position.source
    if f.attachment!=self.position.attachment:assert f.kind in (121,122,123,119) and f.generation>=self.position.generation
   self.position=f
  if kind==107:
   text=f.body.decode('ascii');parts=text.split('|',3);fields=parts[2].split(',');sid=fields[0];seq=int(fields[2]);assert seq==self.native_seq+1
   if self.native is None:assert parts[0]=='READY' and seq==1 and parts[3]=='5.9.2-native7';self.native=sid
   assert sid==self.native;self.native_seq=seq
   self.native_events.append(f.body);assert len(self.native_events)<4096
   if parts[0]=='CWD':self.cwd=(fields,parts[3].split(','))
  if kind==109:
   assert len(f.body)>8;self.data.extend(f.body[8:]);assert len(self.data)<=4*1024*1024
  return f
 def wait(self,kind,predicate=lambda f:True,timeout=3):
  end=time.monotonic()+timeout
  for i,f in enumerate(self.pending):
   if f.kind==kind and predicate(f):return self.pending.pop(i)
  while time.monotonic()<end:
   try:f=self.read(max(.001,end-time.monotonic()))
   except TimeoutError as error:raise AssertionError('Expected kind '+str(kind)+'; pending '+repr([(x.kind,x.id,x.body[:300]) for x in self.pending if x.kind!=109])) from error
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
  assert struct.unpack('!QQ',f.body[48:])==(1,503);self.service=f.service
 def open(self):
  self.id+=1;self.send(2,self.envelope(self.id,True)+struct.pack('!HHHH',24,80,0,0)+os.urandom(16));f=self.wait(102)
  assert f.id==self.id and f.body[0]==1 and len(f.body)==17;self.wait(107,lambda f:f.body.startswith(b'READY|'));return f
 def input_bytes(self,body,origin=0,id=None):
  if id is None:self.id+=1;id=self.id
  self.send(3,self.envelope(id)+bytes([origin])+struct.pack('!Q',id)+body)
  f=self.wait(103,lambda f:f.id==id);state,n,generation=struct.unpack('!BIQ',f.body);assert n==len(body) and state in (1,2)
  self.input_generation=generation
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
 def __init__(self,binary,shell,peer_fault=None):
  self.root=Path(tempfile.mkdtemp(prefix='fx-custodian-s5-retirement-'));self.binary=binary;self.shell=shell;self.known={};self.identities=[];self.bridges=[];self.client=None;self.daemon=None
  self.peer_fault=peer_fault;self.peer_close_marker=self.root/'peer-close-marker'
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
  self.daemon=subprocess.Popen([str(self.binary/('custodian-retire-queue-fault' if hasattr(self,'queue_fault') else 'custodian-attach-fault' if hasattr(self,'attach_fault_ticket') else 'custodian-peer-fault' if self.peer_fault else 'custodian')),str(self.state),str(self.sock),str(self.shell),str(self.cwd),str(self.home),str(self.ti),'0123456789abcdef0123456789abcdef'],stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,env={'PATH':'/usr/bin:/bin','LC_ALL':'C.UTF-8',**({'FXC_TEST_PEER_CLOSE':self.peer_fault,'FXC_TEST_CLOSE_MARKER':str(self.peer_close_marker)} if self.peer_fault else {}),**({'FXC_TEST_RETIRE_QUEUE_ROOT':str(self.root)} if hasattr(self,'queue_fault') else {}),**({'FXC_TEST_ATTACHMENT_TICKET':str(self.attach_fault_ticket),'FXC_TEST_ATTACHMENT_MARKER':str(self.root/'attachment-ack-marker')} if hasattr(self,'attach_fault_ticket') else {})})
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

def writer_pid(f):
 f.collect();ids=[p for p in f.known if p!=f.daemon.pid and identity(p) and identity(p)[1]==f.daemon.pid and Path(f'/proc/{p}/exe').resolve()==(f.binary/'custodian').resolve()]
 assert len(ids)==1;return ids[0]
def wait_stopped(f,pid):
 f.signal(pid,signal.SIGSTOP);end=time.monotonic()+2
 while identity(pid)[2] not in ('T','t'):assert time.monotonic()<end;time.sleep(.005)
def reserve(c):
 c.id+=1;correlation=c.id;c.send(6,c.envelope(correlation)+b'\x01');receipt=c.wait(106,lambda x:x.id==correlation)
 return correlation,struct.unpack('!Q',receipt.body)[0]
def snapshot(c):
 if c.cwd is None:c.wait(107,lambda x:x.body.startswith(b'CWD|'))
 fields,body=c.cwd;assert body[1]=='KNOWN' and len(body)==4
 return fields.copy(),body.copy()
def request(c,ident,native,target,snap=None):
 fields,body=snapshot(c) if snap is None else snap
 sid,epoch,seq,context,generation,_=fields
 payload=','.join((sid,context,generation,epoch,seq,body[2],body[3],str(target).encode().hex()))
 actual=f'CD_REQUEST|{native}|{payload}'.encode()
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+actual);return actual,c.input_generation

def native_wait(c,kind,native):return c.wait(107,lambda f:f.body.startswith(f'{kind}|{native}|'.encode()))
def journal_step(f,native,kind,payload=None):
 import zlib
 raw=(f.state/f'control-{native:09d}-{kind}').read_bytes();assert raw[:8]==b'FXC2STEP'
 assert struct.unpack('!IQI',raw[8:24])==(kind,native,len(raw)-68)
 assert struct.unpack('!I',raw[-4:])[0]==zlib.crc32(raw[:-4])
 if payload is not None:assert raw[64:-4]==payload
 return raw[64:-4]
def consume(c,ident,native,final):
 c.send(8,c.envelope(ident)+final.body);receipt=c.wait(108,lambda x:x.id==ident)
 assert receipt.body==struct.pack('!Q',native)+final.body
 return receipt

def native_cd(f):
 c=f.bridge();c.open();pid,start=f.source();snap=snapshot(c)
 target=f.root/"target 界 'quoted'\nline;$(false)|tail";target.mkdir(mode=0o700)
 id,r=c.input_bytes(b'H3S_VAR=preserved; print -r -- CD_READ_READY; read -r H3S_VALUE; print -r -- CD_OLD:${H3S_VALUE}:${PWD}\n');c.ack(id,r);c.data_contains(b'\r\nCD_READ_READY\r\n')
 ident,native=reserve(c);actual,barrier=request(c,ident,native,target,snap)
 poison=actual[:-len(str(target).encode().hex())]+str(target/'conflicting').encode().hex().encode()
 c.send(7,c.envelope(ident)+struct.pack('!Q',barrier)+poison);refusal=c.wait(112,lambda x:x.id==ident);assert struct.unpack('!HH',refusal.body)==(7,15)
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 id,r=c.input_bytes(b'old-bytes\n',origin=3);c.ack(id,r);c.data_contains(b'CD_OLD:old-bytes:'+str(f.cwd).encode().replace(b'\n',b'\r\n'))
 final=native_wait(c,'CD_RESULT',native);journal_step(f,native,3,struct.pack('!Q',barrier)+actual);journal_step(f,native,4,final.body);values=final.body.decode().split('|',3)[3].split(',')
 assert values[:2]==['APPLIED','CD_APPLIED'] and values[15]==str(target).encode().hex() and Path(f'/proc/{pid}/cwd').resolve()==target.resolve()
 c.send(7,c.envelope(ident)+struct.pack('!Q',barrier)+actual);history=c.wait(116,lambda x:x.id==ident);assert history.body[50:]==final.body
 consume(c,ident,native,final);journal_step(f,native,5,final.body);assert journal_step(f,native,6).startswith(f'CD_CONSUMED|{native}|'.encode())
 id,r=c.input_bytes(b'print -r -- CD_STATE:${H3S_VAR}:${PWD}\n');c.ack(id,r);c.data_contains(b'CD_STATE:preserved:'+str(target).encode().replace(b'\n',b'\r\n'))
 # A genuine failed quiet CD has a native return code/outcome, never errno/rollback.
 ident,native=reserve(c);request(c,ident,native,target/'missing');final=native_wait(c,'CD_RESULT',native)
 values=final.body.decode().split('|',3)[3].split(',');assert values[:2]==['FAILED','CD_FAILED'] and int(values[11])!=0
 consume(c,ident,native,final);assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve()
 # Third actual cycle uses same shell/variables and no PTY replacement.
 ident,native=reserve(c);request(c,ident,native,f.cwd);final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body;consume(c,ident,native,final)
 assert identity(pid)[0]==start and Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'actual native7 same-shell quietCD after builtin-read bytes underoldcwd; Unicode/metachar target, exacthistorical/consume, failedreturncode and3cycles/state/PIDpreserved'

def local_cancel(f):
 c=f.bridge();c.open();pid,_=f.source();snapshot(c);target=f.root/'cancel-target';target.mkdir(mode=0o700)
 ident,native=reserve(c);writer=writer_pid(f);wait_stopped(f,writer)
 actual,barrier=request(c,ident,native,target)
 c.send(7,c.envelope(ident)+struct.pack('!Q',barrier)+f'CD_CANCEL|{native}|'.encode())
 id,r=c.input_bytes(b'print -r -- LOCAL_CANCEL_INPUT_LIVE\n');c.ack(id,r);c.data_contains(b'\r\nLOCAL_CANCEL_INPUT_LIVE\r\n')
 f.signal(writer,signal.SIGCONT);refused=c.wait(112,lambda x:x.id==ident);assert struct.unpack('!HH',refused.body)==(7,18)
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve() and not [x for x in c.native_events if x.startswith(f'CD_QUEUED|{native}|'.encode())]
 c.send(7,c.envelope(ident)+struct.pack('!Q',barrier)+actual);history=c.wait(116,lambda x:x.id==ident);assert history.body[50:]==b'LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL'
 local=type('LocalReceipt',(),{'body':history.body[50:]})();consume(c,ident,native,local)
 return 'actual stopped-writer pre-native cancel persists LOCAL_NO_SEND, no nativeREQUEST/CANCEL before request, originalrawinput remainslive, exactlocalreceipt consume'

def native_cancel(f):
 c=f.bridge();c.open();pid,_=f.source();snapshot(c);target=f.root/'native-cancel-target';target.mkdir(mode=0o700)
 id,r=c.input_bytes(b'print -r -- NATIVE_CANCEL_PARTIAL:');c.ack(id,r);c.data_contains(b'NATIVE_CANCEL_PARTIAL:')
 ident,native=reserve(c);request(c,ident,native,target);native_wait(c,'CD_QUEUED',native)
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+f'CD_CANCEL|{native}|'.encode());final=native_wait(c,'CD_RESULT',native)
 assert b'|CANCELLED,CANCELLED_BEFORE_EFFECT,' in final.body;consume(c,ident,native,final)
 id,r=c.input_bytes(b'still-old\n',origin=5);c.ack(id,r);c.data_contains(b'\r\nNATIVE_CANCEL_PARTIAL:still-old\r\n');assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'actual queued nativeCD cancel final+durableconsume while builtinread remainsinteractive, no injectednewline/interrupt'

def applied_lost_final(f):
 c=f.bridge();c.open();pid,_=f.source();snapshot(c);target=f.root/'unknown-target';target.mkdir(mode=0o700)
 id,r=c.input_bytes(b'H3S_KEEP=keep; print -r -- LOSS_READ_READY; read -r H3S_REPLY; print -r -- LOSS_OLD:${H3S_REPLY}:${PWD}\n');c.ack(id,r);c.data_contains(b'\r\nLOSS_READ_READY\r\n')
 ident,native=reserve(c);request(c,ident,native,target);c.wait(118,lambda x:x.id==ident);writer=writer_pid(f);wait_stopped(f,writer)
 id,r=c.input_bytes(b'prior-bytes\n',origin=4);c.ack(id,r);c.data_contains(b'LOSS_OLD:prior-bytes:'+str(f.cwd).encode().replace(b'\n',b'\r\n'))
 c.wait(107,lambda x:x.body.startswith(f'CWD|{native}|'.encode()))
 assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve() and not [x for x in c.native_events if x.startswith(f'CD_RESULT|{native}|'.encode())]
 f.signal(writer,signal.SIGKILL);unknown=c.wait(113,lambda x:x.id==ident);assert struct.unpack('!HH',unknown.body)==(7,11)
 id,r=c.input_bytes(b'print -r -- UNKNOWN_RAW_LIVE:${H3S_KEEP}:${PWD}\n');c.ack(id,r);c.data_contains(b'UNKNOWN_RAW_LIVE:keep:'+str(target).encode().replace(b'\n',b'\r\n'))
 return 'actual nativeCD APPLIED/CWD observed then metadatawriterlost beforefinalreceipt: clientUNKNOWN, no rollback/replay, originalrawbytes/state live inactualnewcwd'

def historical_after_loss(f):
 c=f.bridge();c.open();snapshot(c);target=f.root/'historical-target';target.mkdir(mode=0o700)
 ident,native=reserve(c);request(c,ident,native,target);final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body
 # Genuine USER cd; no automated navigation text goes to stdin. Its observation
 # must remain newer than a historical outcome, even when the writer later dies.
 import shlex
 id,r=c.input_bytes(('cd '+shlex.quote(str(f.home))+'; print -r -- USER_CWD_READY\n').encode());c.ack(id,r);c.data_contains(b'\r\nUSER_CWD_READY\r\n')
 c.wait(107,lambda x:x.body.startswith(b'CWD|') and x.body.decode().split('|',3)[3].split(',')[2]==str(f.home).encode().hex())
 current=(c.native_seq,c.cwd)
 writer=writer_pid(f);f.signal(writer,signal.SIGKILL)
 end=time.monotonic()+2
 while identity(writer) is not None:assert time.monotonic()<end;time.sleep(.005)
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+f'CD_QUERY|{native}|'.encode())
 history=c.wait(116,lambda x:x.id==ident);assert history.body[50:]==final.body and (c.native_seq,c.cwd)==current
 return 'delivered durable nativefinal remainsknown afterwriterloss; exactcachedhistorical query never replaces newer genuineuserCWD/currentnativecursor or claimsSAFE'

def prior_unknown_input(f):
 c=f.bridge();c.open();snapshot(c);pid,_=f.source();target=f.root/'blocked-by-input';target.mkdir(mode=0o700)
 id,r=c.input_bytes(b'print -r -- UNKNOWN_READ_READY; read -r value; print -r -- UNKNOWN_READ_COMPLETED\n');c.ack(id,r);c.data_contains(b'\r\nUNKNOWN_READ_READY\r\n')
 f.signal(pid,signal.SIGSTOP);end=time.monotonic()+2
 while identity(pid)[2] not in ('T','t'):assert time.monotonic()<end;time.sleep(.005)
 unknown=None
 for _ in range(8):
  id,r=c.input_bytes(b'X'*16384,origin=3)
  if r.body[0]==2:unknown=(id,r);break
  c.ack(id,r) # FULL confirms syscall only; kernel canonical processing may differ
 assert unknown is not None, 'Real stopped-PTY short/error write must be observed'
 ident,native=reserve(c);request(c,ident,native,target);outcome=c.wait(113,lambda x:x.id==ident);assert struct.unpack('!HH',outcome.body)==(7,14)
 assert not [x for x in c.native_events if x.startswith(f'CD_QUEUED|{native}|'.encode())]
 f.signal(pid,signal.SIGCONT)
 id,r=c.input_bytes(b'\n',origin=0);assert r.body[0]==1;c.ack(id,r);c.data_contains(b'\r\nUNKNOWN_READ_COMPLETED\r\n')
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'actual stoppedPTY short/error inputUNKNOWN blocks nativeCD despite clearedFULLtickets, no replay/discard/ack ofunknown; freshordinarynewline completes oldcwdread'

def raw_foreground(f):
 c=f.bridge();c.open();snapshot(c);pid,_=f.source();target=f.root/'raw-target';target.mkdir(mode=0o700)
 payload=b'Q\0\x1b[12;34RZ'
 script=f.root/'raw.py';script.write_text("import os,termios,tty\nold=termios.tcgetattr(0)\ntry:\n tty.setraw(0)\n os.write(1,b'RAW_PHASE_READY\\n')\n data=b''\n while len(data)<"+str(len(payload))+":data+=os.read(0,"+str(len(payload))+"-len(data))\n os.write(1,b'RAW_BYTES:'+data.hex().encode()+b'\\n')\nfinally:termios.tcsetattr(0,termios.TCSANOW,old)\n")
 import shlex
 id,r=c.input_bytes(('/usr/bin/python3 '+shlex.quote(str(script))+'; print -r -- RAW_TRAILING:${PWD}\n').encode());c.ack(id,r);c.data_contains(b'RAW_PHASE_READY\n')
 ident,native=reserve(c);request(c,ident,native,target);c.wait(118,lambda x:x.id==ident)
 id,r=c.input_bytes(payload[:3],origin=2);c.ack(id,r);assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 id,r=c.input_bytes(payload[3:],origin=5);c.ack(id,r);c.data_contains(b'RAW_BYTES:'+payload.hex().encode()+b'\n');c.data_contains(b'RAW_TRAILING:'+str(f.cwd).encode().replace(b'\n',b'\r\n'))
 final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body;consume(c,ident,native,final);assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve()
 return 'actual rawforeground NUL/escape/responsebytes exactonce through2inputorigins; trailingcommandlist underoldcwd before genuine safephaseCD, raw and source state retained'

def empty_unsafe_states(f):
 c=f.bridge();c.open();snapshot(c);pid,_=f.source()
 variants=[(b"bindkey -e; bindkey '^Xa' self-insert",b'\x18',b'a\x7f','consumed-prefix'),(b'bindkey -v',b'\x1bd',b'w','vi-delete-operator'),(b'bindkey -e',b'\x12',b'\x07','empty-emacs-search')]
 for number,(mode,begin,finish,name) in enumerate(variants):
  marker=f'KEY_MODE_{number}'.encode();id,r=c.input_bytes(mode+b'; print -r -- '+marker+b'\n');c.ack(id,r);c.data_contains(b'\r\n'+marker+b'\r\n')
  before=Path(f'/proc/{pid}/cwd').resolve();id,r=c.input_bytes(begin,origin=1);c.ack(id,r)
  target=f.root/f'key-target-{number}';target.mkdir(mode=0o700);ident,native=reserve(c);request(c,ident,native,target)
  native_wait(c,'CD_QUEUED',native);assert Path(f'/proc/{pid}/cwd').resolve()==before, name+' must exclude empty-but-not-idle state'
  id,r=c.input_bytes(finish,origin=4);c.ack(id,r);final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body;consume(c,ident,native,final)
  assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve()
  if name=='vi-delete-operator':
   id,r=c.input_bytes(b'i',origin=1);c.ack(id,r) # genuine vi insert-mode key before next typed command
 return 'actual nativegate preserves all3 rejected-heuristic regressions through real custodian: consumedprefix, emptyvi deleteoperator, emptyemacs search remain oldcwd until genuine user completion'

def native_loss_program_live(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();target=f.root/'lost-native-target';target.mkdir(mode=0o700)
 script=f.root/'exec-program.py';script.write_text("print('EXEC_PROGRAM_READY',flush=True)\nfor i in range(2):\n value=input()\n print('EXEC_PROGRAM_READ:'+value,flush=True)\n")
 id,r=c.input_bytes(b'exec ');c.ack(id,r)
 ident,native=reserve(c);request(c,ident,native,target);native_wait(c,'CD_QUEUED',native)
 import shlex
 id,r=c.input_bytes(('/usr/bin/python3 '+shlex.quote(str(script))+'\n').encode());c.ack(id,r);c.data_contains(b'\r\nEXEC_PROGRAM_READY\r\n')
 c.wait(111,lambda x:x.body[2]==2);unknown=c.wait(113,lambda x:x.id==ident);assert struct.unpack('!HH',unknown.body)==(7,13)
 assert identity(pid)[0]==start and Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 id,r=c.input_bytes(b'still-interactive\n',origin=2);c.ack(id,r);c.data_contains(b'\r\nEXEC_PROGRAM_READ:still-interactive\r\n')
 return 'actual parentexec loses nativecontrol without parentprocessdeath: queuedCDUNKNOWN, same originalPID/PTY foregroundinputlive, no shellreplacement/replay/SAFEclaim'

def consume_lost_keeps_final(f):
 c=f.bridge();c.open();snapshot(c);target=f.root/'consume-loss-target';target.mkdir(mode=0o700)
 ident,native=reserve(c);request(c,ident,native,target);final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body
 writer=writer_pid(f);wait_stopped(f,writer);c.send(8,c.envelope(ident)+final.body)
 id,r=c.input_bytes(b'print -r -- CONSUME_WAIT_INPUT_LIVE\n');c.ack(id,r);c.data_contains(b'\r\nCONSUME_WAIT_INPUT_LIVE\r\n')
 f.signal(writer,signal.SIGKILL);unknown=c.wait(113,lambda x:x.id==ident);assert struct.unpack('!HH',unknown.body)==(8,11)
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+f'CD_QUERY|{native}|'.encode());history=c.wait(116,lambda x:x.id==ident);assert history.body[50:]==final.body
 c.send(8,c.envelope(ident)+final.body);refusal=c.wait(112,lambda x:x.id==ident);assert struct.unpack('!HH',refusal.body)==(8,12)
 return 'actual consume-intent writerloss UNKNOWN appliesonlyconsume, previouslydeliveredAPPLIEDfinal remainsknown/cached, no nativeACK/retry/retirement invented, rawinputlive'

def peer_close_uncertain(f):
 c=f.bridge();c.open();pid,start=f.source()
 id,r=c.input_bytes(b'print -r -- PEER_HOLD_READY; read -r value\n');c.ack(id,r);c.data_contains(b'\r\nPEER_HOLD_READY\r\n')
 c.process.kill();c.process.wait(timeout=2)
 end=time.monotonic()+2
 while not f.peer_close_marker.exists() or not f.peer_close_marker.read_text().endswith(':'+f.peer_fault):assert time.monotonic()<end;time.sleep(.005)
 number,stage=f.peer_close_marker.read_text().split(':');assert stage==f.peer_fault
 held=Path(f'/proc/{f.daemon.pid}/fd/{int(number)}')
 assert held.exists()==(stage=='before'), 'actual test rawclose distinction, NOT retirement authority'
 # New connections can enter the kernel backlog, but are never accepted/read as an
 # owner while original peer close is uncertain. No no-op/raw-close retry can upgrade.
 for _ in range(2):
  raw=socket.socket(socket.AF_UNIX,socket.SOCK_SEQPACKET);raw.settimeout(.1)
  try:
   raw.connect(str(f.sock));raw.send(HEADER.pack(b'FXC2',2,1,32,1)+bytes(32))
   try:raw.recv(1);raise AssertionError('Unknown peer close cannot admit a replacement')
   except socket.timeout:pass
  finally:raw.close()
 assert f.peer_close_marker.read_text()==number+':'+stage
 assert identity(pid)[0]==start and f.daemon.poll() is None
 return 'actual peer rawclose '+stage+' fault remains logicalheld: singleattempt, newcontrollerrefused evenafteractualclose, originalsource/PTYretained'
def peer_close_before(f):return peer_close_uncertain(f)
def peer_close_after(f):return peer_close_uncertain(f)

def query(c,native=0):
 c.id+=1
 envelope=ENV.pack(c.service,bytes(32),bytes(32),0,c.id,0)
 c.send(9,envelope+struct.pack('!Q',native))
 return c.wait(120 if native else 119,lambda f:f.id==c.id)
def status(f):
 assert len(f.body)>=100 and len(f.body)<=100+16*28
 version,flags=struct.unpack('!HH',f.body[:4]);assert version==3 and flags<1024
 count=struct.unpack('!H',f.body[88:90])[0];assert count<=16 and f.body[90:92]==bytes(2) and len(f.body)==100+28*count
 return flags,f.body[4:20],struct.unpack('!Q',f.body[20:28])[0],count

def query_absent(f):
 c=f.bridge();answer=query(c);flags,sid,seq,count=status(answer)
 assert flags==0 and sid==bytes(16) and seq==0 and count==0 and answer.source==bytes(32) and answer.generation==0
 # Query did not START or reserve a source; ordinary explicit OPEN still works.
 assert not any(p.name.startswith('control-') for p in f.state.iterdir())
 c.open();snapshot(c);pid,start=f.source();assert identity(pid)[0]==start
 return 'actual absent query has no source/READY/mapping, creates no shell/controlrecord; explicitOPEN remains separate'

def query_busy(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source()
 ident,result=c.input_bytes(b"kept='original-state'; print -r -- QUERY_READ_READY; read -r answer; print -r -- QUERY_READ:$answer:$kept\n");c.ack(ident,result);c.data_contains(b'\r\nQUERY_READ_READY\r\n')
 answer=query(c);flags,sid,seq,count=status(answer)
 assert flags&257==257 and not flags&14 and sid.decode()==c.native and seq>=c.native_seq and count==0
 ident,result=c.input_bytes(b'normal-user-input\n',origin=2);c.ack(ident,result);c.data_contains(b'\r\nQUERY_READ:normal-user-input:original-state\r\n')
 assert identity(pid)[0]==start
 return 'actual query while builtinread busy leaves exact originalPTY/input/state live; READY report is not SAFE'

def query_original_after_loss(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();service=c.service;source=c.position.source;attachment=c.position.attachment
 ident,result=c.input_bytes(b'print -r -- ORIGINAL_QUERY_HELD; read -r held\n');c.ack(ident,result);c.data_contains(b'\r\nORIGINAL_QUERY_HELD\r\n')
 c.process.kill();c.process.wait(timeout=2)
 # Bridge death is observed by the actor before a new socket is admitted. Retry
 # connects only while no HELLO was accepted; never resend an effect/request.
 end=time.monotonic()+3
 while True:
  try:new=f.bridge();break
  except EOFError:
   assert time.monotonic()<end;time.sleep(.01)
 answer=query(new);flags,sid,seq,count=status(answer)
 assert answer.service==service and answer.source==source and answer.attachment==attachment and answer.generation==1
 assert flags&257==257 and not flags&14 and identity(pid)[0]==start
 assert len([p for p in f.known if identity(p) and identity(p)[1]==f.daemon.pid and Path(f'/proc/{p}/exe').resolve()==f.shell.resolve()])==1
 assert not any(p.name.startswith('control-') for p in f.state.iterdir())
 return 'new actual authenticated bridge queries SAMEdaemon/source/nativeSession/attachment after outerloss; no restart/attach/replay/inputauthority'

def query_historical_final(f):
 c=f.bridge();c.open();snapshot(c);target=f.root/'query-final-target';target.mkdir(mode=0o700)
 ident,native=reserve(c);request(c,ident,native,target);final=native_wait(c,'CD_RESULT',native)
 old_attachment=c.position.attachment;pid,start=f.source()
 newer=f.root/'query-user-newer';newer.mkdir(mode=0o700)
 import shlex
 key,result=c.input_bytes(('cd '+shlex.quote(str(newer))+'; print -r -- QUERY_NEWER_USER_CWD\n').encode());c.ack(key,result);c.data_contains(b'\r\nQUERY_NEWER_USER_CWD\r\n')
 history=query(c,native)
 assert history.body[:32]==old_attachment and struct.unpack('!QQQ',history.body[32:56])==(1,native,ident)
 flags,stage,n=struct.unpack('!HHI',history.body[56:64]);assert flags&1 and not flags&2 and n==len(final.body) and history.body[64:]==final.body
 assert Path(f'/proc/{pid}/cwd').resolve()==newer.resolve() and identity(pid)[0]==start
 # No query consumed the sole native result slot or repeats CD.
 again=query(c,native);assert again.body==history.body
 consume(c,ident,native,final)
 consumed=query(c,native);assert struct.unpack('!H',consumed.body[56:58])[0]&3==3 and consumed.body[64:]==final.body
 return 'retained exact original-kind/generation/nativeID final is historical, cannot overwrite neweractualcwd; repeatedquery no CD/ACK, explicitconsume stillseparate'

def query_unknown(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();target=f.root/'query-unknown-target';target.mkdir(mode=0o700)
 ident,result=c.input_bytes(b'print -r -- QUERY_UNKNOWN_READ; read -r held\n');c.ack(ident,result);c.data_contains(b'\r\nQUERY_UNKNOWN_READ\r\n')
 ident,native=reserve(c);writer=writer_pid(f);wait_stopped(f,writer);request(c,ident,native,target)
 f.signal(writer,signal.SIGKILL);c.wait(113,lambda x:x.id==ident)
 record=query(c,native);flags,stage,n=struct.unpack('!HHI',record.body[56:64]);assert flags==4 and n==0 and len(record.body)==64
 answer=query(c);state,_,_,count=status(answer);assert state&32 and count==1
 key,result=c.input_bytes(b'still-genuine-input\n');c.ack(key,result)
 assert identity(pid)[0]==start and Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'actual writerloss keeps pending outcomeUNKNOWN/no final or no-effectguess; bounded read-only query remainsavailable and genuinePTYinputlive'

def query_reject_facts(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();before=f.source();c.process.kill();c.process.wait(timeout=2)
 end=time.monotonic()+3
 while True:
  try:new=f.bridge();break
  except EOFError:assert time.monotonic()<end;time.sleep(.01)
 answer=query(new);status(answer)
 # Copying the genuine status envelope does not register this peer as controller.
 new.id+=1;new.send(3,new.envelope(new.id)+bytes([0])+struct.pack('!Q',new.id)+b'print -r -- NEVER_FROM_QUERY\n')
 try:new.read(.5);raise AssertionError('Queried facts cannot grant INPUT')
 except EOFError:pass
 assert identity(pid)[0]==start and f.source()==before and Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'copied actual query source/attachment/generation rejected as INPUTauthority; oldsourcePID/cwd untouched, no implicitcontrollerreattach'

def replace_bridge(f,old):
 old.process.kill();old.process.wait(timeout=2);end=time.monotonic()+3
 while True:
  try:return f.bridge()
  except EOFError:assert time.monotonic()<end;time.sleep(.01)
def attach(c):
 current=query(c);flags,sid,seq,count=status(current)
 c.id=max(c.id,struct.unpack('!Q',current.body[92:100])[0])+1
 old=current.attachment;generation=current.generation;nonce=os.urandom(32);operation=c.id
 c.send(10,c.envelope(operation)+nonce);reply=c.wait(121,lambda x:x.id==operation)
 assert reply.body[0]==3 and len(reply.body)==257
 record=reply.body[1:];assert record[:32]==c.service and record[32:64]==current.source and record[64:96]==old
 assert record[96:128]==reply.attachment and record[96:128]!=old
 assert struct.unpack('!QQ',record[128:144])==(generation,generation+1) and record[144:176]==nonce and struct.unpack('!Q',record[176:184])[0]==operation
 assert reply.generation==generation+1
 c.native=sid.decode();c.native_seq=struct.unpack('!Q',record[224:232])[0]
 return operation,record

def attach_busy_original(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();original_native=c.native
 operation,result=c.input_bytes(b"kept='same-shell'; print -r -- ATTACH_READ_READY; read -r resumed; print -r -- ATTACH_READ:$resumed:$kept\n");c.data_contains(b'\r\nATTACH_READ_READY\r\n')
 # FULL result deliberately not consumed: original ticket stays discoverable.
 new=replace_bridge(f,c);ident,record=attach(new)
 old=new.wait(125,lambda x:struct.unpack('!Q',x.body[40:48])[0]==operation)
 assert old.body[:32]==record[64:96] and struct.unpack('!Q',old.body[32:40])[0]==1 and old.body[48:]==result.body
 assert new.native==original_native and identity(pid)[0]==start
 key,value=new.input_bytes(b'actual-user-key\n',origin=4);new.ack(key,value);new.data_contains(b'\r\nATTACH_READ:actual-user-key:same-shell\r\n')
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 new.send(11,new.envelope(ident)+record);ack=new.wait(123,lambda x:x.id==ident);assert ack.body==bytes([5])+record
 return 'durable intent->SAMEactualsource controller generation2->durable receipt; originalbusyread/variables/NativeSession/PID remain, oldFULL ticket taggedoldowner, newinputgenuine and separateconsume'

def attach_lost_receipt(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();new=replace_bridge(f,c);ident,record=attach(new)
 # Actual native effect/final is committed. Discard the consumer connection without
 # claiming its UI or journal saw the receipt; a third socket has no controller lease.
 third=replace_bridge(f,new);current=query(third);status(current);third.id=max(third.id,ident)+1
 third.send(12,third.envelope(third.id)+struct.pack('!Q',ident));history=third.wait(122,lambda x:x.id==third.id)
 assert history.body==bytes([3])+record and current.generation==2 and identity(pid)[0]==start
 # Exact duplicate is historical only, not replay or authority acquisition.
 env=ENV.pack(third.service,current.source,record[64:96],1,ident,0)
 third.send(10,env+record[144:176]);same=third.wait(122,lambda x:x.id==ident);assert same.body==history.body
 # Before explicit consume this unconsumed result cannot evict for another mutation.
 third.id=max(third.id,ident)+1;third.send(10,third.envelope(third.id)+os.urandom(32));refused=third.wait(112,lambda x:x.id==third.id);assert struct.unpack('!HH',refused.body)==(10,6)
 third.send(11,third.envelope(ident)+record);ack=third.wait(123,lambda x:x.id==ident);assert ack.body==bytes([5])+record
 # Metadata acknowledgment alone still is not this socket's input membership.
 third.id+=1;third.send(3,third.envelope(third.id)+bytes([0])+struct.pack('!Q',third.id)+b'NEVER_BY_METADATA\n')
 try:third.read(.5);raise AssertionError('Historical receipt cannot attach a different socket')
 except EOFError:pass
 return 'committed receipt loss keepsactualsource/newcontroller identity+non-evicting historical outcome; duplicate/ACK nevergrantslater socketinputauthority or repeatsgenerationchange'

def attach_two_generations(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();second=replace_bridge(f,c);ident,first=attach(second)
 second.send(11,second.envelope(ident)+first);second.wait(123,lambda x:x.id==ident)
 third=replace_bridge(f,second);ident2,last=attach(third)
 assert struct.unpack('!QQ',last[128:144])==(2,3) and last[64:96]==first[96:128]
 assert third.position.generation==3 and identity(pid)[0]==start
 key,result=third.input_bytes(b'print -r -- THIRD_ORIGINAL_SOURCE\n');third.ack(key,result);third.data_contains(b'\r\nTHIRD_ORIGINAL_SOURCE\r\n')
 assert len(list(f.state.glob('attachment-*')))==5 # firstintent/final/consume +secondintent/final
 third.send(11,third.envelope(ident2)+last);third.wait(123,lambda x:x.id==ident2)
 return 'twoexplicitcontroller transfers gen1->2->3 retainSAMEoriginalPTY/source, distinctnonreusedattachmentidentities and forcedmetadata records, normalinput/outputlive'

def attach_writer_loss(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();new=replace_bridge(f,c);current=query(new);status(current)
 new.id=max(new.id,struct.unpack('!Q',current.body[92:100])[0])+1;ident=new.id;nonce=os.urandom(32)
 writer=writer_pid(f);wait_stopped(f,writer);new.send(10,new.envelope(ident)+nonce)
 # Writer cannot acknowledge intent, so no controller change or input becomes live.
 end=time.monotonic()+.1
 while time.monotonic()<end:assert identity(pid)[0]==start;time.sleep(.005)
 f.signal(writer,signal.SIGKILL);unknown=new.wait(121,lambda x:x.id==ident)
 assert unknown.body[0]==6 and unknown.generation==1
 again=query(new);flags,_,_,_=status(again);assert flags&32 and again.generation==1
 new.id+=1;new.send(12,new.envelope(new.id)+struct.pack('!Q',ident));history=new.wait(122,lambda x:x.id==new.id);assert history.body==unknown.body
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 return 'actual stopped/killedmetadatawriter makesattachUNKNOWN, nevernativeCANCELLED/no-effectclaim or eviction; originalsource held, no controller admission withoutforcedreceipt'

def cut_attachment_ack(f):
 marker=f.root/'attachment-ack-marker';end=time.monotonic()+3
 while not marker.exists():assert time.monotonic()<end;time.sleep(.005)
 pid,ticket=map(int,marker.read_text().split(':'));f.collect();assert pid in f.known and identity(pid)[1]==f.daemon.pid
 assert identity(pid)[2]=='T' and ticket==f.attach_fault_ticket
 return pid

def attach_wire_final_lost(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();new=replace_bridge(f,c);current=query(new);status(current)
 new.id=max(new.id,struct.unpack('!Q',current.body[92:100])[0])+1;ident=new.id
 new.send(10,new.envelope(ident)+os.urandom(32));metadata=cut_attachment_ack(f)
 # Receipt file is forced with real effect fields, while the original daemon still
 # lacks its writer ACK. No bridge has received a final or input membership.
 assert len(list(f.state.glob('attachment-*-10')))==1 and identity(pid)[0]==start
 third=replace_bridge(f,new);pending=query(third);assert pending.generation==2
 third.id=max(third.id,ident)+1;third.send(12,third.envelope(third.id)+struct.pack('!Q',ident));held=third.wait(122,lambda x:x.id==third.id);assert held.body[0]==2
 f.signal(metadata,signal.SIGCONT)
 end=time.monotonic()+3
 while True:
  third.id+=1;third.send(12,third.envelope(third.id)+struct.pack('!Q',ident));actual=third.wait(122,lambda x:x.id==third.id)
  if actual.body[0]==3:break
  assert time.monotonic()<end
 record=actual.body[1:]
 assert struct.unpack('!QQ',record[128:144])==(1,2) and actual.attachment==record[96:128]
 # Explicit historical consume is separate from becoming a controller. Next
 # admitted generation3 is what permits this actual new bridge's input.
 third.send(11,third.envelope(ident)+record);third.wait(123,lambda x:x.id==ident)
 ident3,record3=attach(third);assert struct.unpack('!QQ',record3[128:144])==(2,3)
 key,value=third.input_bytes(b'print -r -- ACTUAL_WIRE_RECOVERY\n');third.ack(key,value);third.data_contains(b'\r\nACTUAL_WIRE_RECOVERY\r\n')
 assert identity(pid)[0]==start
 return 'real forcedeffectreceipt existsbeforewriterACK; originalbridgekilledBEFOREfinalwire sends, pendingnotknownuntilactualACK, newpeerquery+explicitconsume+newgen3 recoverSAMEsource/input withoutreplayingattach'

def attach_wire_consume_lost(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();new=replace_bridge(f,c);ident,record=attach(new)
 new.send(11,new.envelope(ident)+record);metadata=cut_attachment_ack(f)
 assert len(list(f.state.glob('attachment-*-11')))==1
 third=replace_bridge(f,new);current=query(third);third.id=max(third.id,ident)+1
 third.send(12,third.envelope(third.id)+struct.pack('!Q',ident));pending=third.wait(122,lambda x:x.id==third.id);assert pending.body[0]==4
 f.signal(metadata,signal.SIGCONT);end=time.monotonic()+3
 while True:
  third.id+=1;third.send(12,third.envelope(third.id)+struct.pack('!Q',ident));known=third.wait(122,lambda x:x.id==third.id)
  if known.body[0]==5:break
  assert time.monotonic()<end
 assert known.body[1:]==record and identity(pid)[0]==start
 # No resend of consume or old input: this is retained historical knowledge.
 assert len(list(f.state.glob('attachment-*-11')))==1
 return 'real consumedrecord forcedbeforeACK thenactualbridgekilled; daemonwaitsactualwriterACK andqueriesknownCONSUMED withoutresend/no-opupgrade; sameoriginalsourceheld'

def output_state(c,receipt=0):
 c.id+=1;c.send(16,c.envelope(c.id)+struct.pack('!Q',receipt));return c.wait(129,lambda x:x.id==c.id)
def range_fields(f):
 assert len(f.body)>=92 and f.body[0]==1 and f.body[3]==0
 ident,start,end,base,next,admitted,current=struct.unpack('!7Q',f.body[4:60])
 return {'status':f.body[1],'flags':f.body[2],'id':ident,'start':start,'end':end,'base':base,'next':next,'admitted':admitted,'generation':current,'nonce':f.body[60:92],'data':f.body[92:]}
def output_range(c,start,limit=16384):
 c.id+=1;c.send(13,c.envelope(c.id)+struct.pack('!QI',start,limit));return c.wait(126,lambda x:x.id==c.id)
def output_consume(c,r):
 c.id+=1;c.send(14,c.envelope(c.id)+struct.pack('!Q',r['id'])+r['nonce']);return c.wait(127,lambda x:x.id==c.id)
def output_retire(c,receipt):
 c.id+=1;c.send(15,c.envelope(c.id)+receipt.body);return c.wait(128,lambda x:x.id==c.id)
def discard_retained(c):
 for _ in range(256):
  state=range_fields(output_state(c))
  if state['base']==state['next']:return state
  r=range_fields(output_range(c,state['base']))
  assert r['status']==1 and r['flags']&2 and len(r['data'])==r['end']-r['start']
  output_retire(c,output_consume(c,r))
 raise AssertionError('Bounded explicit output retirement budget')
def output_exact(f):
 c=f.bridge();c.open();snapshot(c)
 key,value=c.input_bytes(b"print -r -- OUTPUT_RAW_READY; read -r held_output; print -r -- OUTPUT_RESUMED:$held_output\n");c.ack(key,value)
 c.data_contains(b'\r\nOUTPUT_RAW_READY\r\n')
 r=range_fields(output_range(c,1))
 assert r['status']==1 and r['start']==1 and r['data']==bytes(c.data[:len(r['data'])]) and r['flags']&2
 c.id+=1;c.send(14,c.envelope(c.id)+struct.pack('!Q',r['id'])+b'X'*32);c.wait(112,lambda x:x.id==c.id)
 assert range_fields(output_state(c))['base']==1
 receipt=output_consume(c,r);same=output_consume(c,r);assert receipt.body==same.body
 assert range_fields(output_state(c))['base']==r['end']
 # Empty tail queries truthfully return WAIT. Produce actual later bytes before
 # checking that the prior known consume row blocks another scoped delivery.
 key,value=c.input_bytes(b'exact-user-input\n');c.ack(key,value);c.data_contains(b'\r\nOUTPUT_RESUMED:exact-user-input\r\n')
 c.id+=1;c.send(13,c.envelope(c.id)+struct.pack('!QI',r['end'],16384));refused=c.wait(112,lambda x:x.id==c.id);assert refused.body[:2]==struct.pack('!H',13)
 output_retire(c,receipt)
 gap=range_fields(output_range(c,1));assert gap['status']==4 and not gap['data'] and gap['base']==r['end'] and not gap['flags']&2
 later=range_fields(output_range(c,r['end']));assert later['id']==r['id']+1 and later['flags']&2
 historical=range_fields(output_state(c,r['id']))
 assert historical['status']==4 and historical['id']==r['id'] and historical['nonce']==bytes(32) and historical['generation']==0
 absent=range_fields(output_state(c,LIMIT));assert absent['status']==0 and absent['id']==LIMIT and absent['nonce']==bytes(32)
 assert range_fields(output_state(c))['id']==later['id']
 return 'actual raw PTY-read prefix equals retained bytes; wrong nonce no consume; known consume idempotent; exact outcomeACK before next row; gap explicit; builtin read/input remainslive'
def output_lost_pending(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source()
 key,value=c.input_bytes(b"held_output_var='same-source'; print -r -- OUTPUT_ATTACH_READY; read -r held_output; print -r -- OUTPUT_ATTACH:$held_output:$held_output_var\n");c.ack(key,value);c.data_contains(b'\r\nOUTPUT_ATTACH_READY\r\n')
 old=range_fields(output_range(c,1));new=replace_bridge(f,c)
 query(new);observer=range_fields(output_range(new,1))
 assert observer['flags']&4 and observer['nonce']==b'\0'*32 and not observer['flags']&2
 new.id+=1;new.send(14,new.envelope(new.id)+struct.pack('!Q',old['id'])+old['nonce']);new.wait(112,lambda x:x.id==new.id)
 assert range_fields(output_state(new))['base']==1
 operation,attachment=attach(new)
 redelivered=range_fields(output_range(new,1))
 assert redelivered['id']==old['id'] and redelivered['data']==old['data'] and redelivered['nonce']!=old['nonce']
 assert redelivered['admitted']==1 and redelivered['generation']==2
 new.id+=1;new.send(14,new.envelope(new.id)+struct.pack('!Q',old['id'])+old['nonce']);new.wait(112,lambda x:x.id==new.id)
 output_retire(new,output_consume(new,redelivered))
 key,value=new.input_bytes(b'actual-new-key\n');new.ack(key,value);new.data_contains(b'\r\nOUTPUT_ATTACH:actual-new-key:same-source\r\n')
 assert identity(pid)[0]==start
 return 'bridge loss retains SAME raw prefix and pending row; copied query facts/old nonce do not consume; explicit committed attach+new receipt delivers identical bytes without replaying input; sameparent vars/read survive'
def output_lost_consume(f):
 c=f.bridge();c.open();snapshot(c)
 key,value=c.input_bytes(b'print -r -- OUTPUT_CONSUME_READY; read -r consume_hold\n');c.ack(key,value);c.data_contains(b'\r\nOUTPUT_CONSUME_READY\r\n')
 r=range_fields(output_range(c,1));receipt=output_consume(c,r)
 new=replace_bridge(f,c);attach(new)
 known=range_fields(output_state(new,r['id']));assert known['status']==3 and known['base']==r['end']
 # Actual newly admitted controller may acknowledge the exact historical consumed
 # outcome; it does NOT repeat a byte consume or gain membership from these facts.
 output_retire(new,receipt)
 retired=range_fields(output_state(new,r['id']));assert retired['status']==4 and retired['base']==r['end']
 gap=range_fields(output_range(new,1));assert gap['status']==4
 return 'actual consume survives bridge loss as RAM-known historical outcome; genuine new controller ACK retires exact record with no second byte consume; retired range remains explicit gap'
def output_full(f):
 c=f.bridge();c.open();snapshot(c);discard_retained(c)
 command=b"/usr/bin/python3 -c 'import os; os.write(1,b\"W\"*(2*1024*1024)); print(\"OUTPUT_FULL_DONE\",flush=True)'\n"
 key,value=c.input_bytes(command);c.ack(key,value)
 end=time.monotonic()+5
 while True:
  state=range_fields(output_state(c))
  if state['next']-state['base']==1024*1024:break
  assert time.monotonic()<end,'Actual retention window did not fill'
 assert not state['flags']&1 and b'OUTPUT_FULL_DONE\r\n' not in c.data[-128:]
 base,next=state['base'],state['next']
 r=range_fields(output_range(c,base));assert r['status']==1
 # Memory remains exactly full until actual authenticated receipt consumption.
 still=range_fields(output_state(c));assert still['base']==base and still['next']==next
 output_retire(c,output_consume(c,r));assert range_fields(output_state(c))['base']==r['end']
 end=time.monotonic()+8
 while b'OUTPUT_FULL_DONE\r\n' not in c.data:
  assert time.monotonic()<end,'Explicit retirement did not restore actual source progress'
  discard_retained(c)
  try:frame=c.read(.1);c.pending.append(frame)
  except TimeoutError:pass
 assert len(c.data)<4*1024*1024
 return 'actual foreground output fills exactly1MiB raw retention; no overwrite/false EOF, kernel reads stop; explicit prefix receipts+ACKs free room and SAME foreground program completes'
def output_eof(f):
 c=f.bridge();c.open();snapshot(c)
 key,value=c.input_bytes(b'print -r -- OUTPUT_EOF_HOLD; read -r eof_hold; print -r -- OUTPUT_EOF_LAST\n');c.ack(key,value);c.data_contains(b'\r\nOUTPUT_EOF_HOLD\r\n')
 state=discard_retained(c);tail=range_fields(output_range(c,state['next']))
 assert tail['status']==2 and not tail['flags']&1 and not tail['data']
 key,value=c.input_bytes(b'finish\n');c.ack(key,value);c.data_contains(b'\r\nOUTPUT_EOF_LAST\r\n')
 key,value=c.input_bytes(b'exit\n');c.ack(key,value)
 end=time.monotonic()+5
 while True:
  state=range_fields(output_state(c))
  if state['flags']&1:break
  assert time.monotonic()<end
 state=discard_retained(c);tail=range_fields(output_range(c,state['next']))
 assert tail['status']==3 and tail['flags']&1 and tail['data']==b''
 return 'quiet builtin-read tail is WAIT notEOF; actual final PTY-read0/EIO after explicit own exit gives EOF only at actual retained end, no decoded-character or unobserved-kernel-output claim'

def retirement_fields(f):
 assert len(f.body)==36 and f.body[0]==1 and f.body[3]==0
 ident,through,holes,issued=struct.unpack('!4Q',f.body[4:36]);assert through<=issued<=LIMIT and issued-through<=64
 return {'kind':f.body[1],'status':f.body[2],'id':ident,'through':through,'holes':holes,'issued':issued}
def retirement_query(c,kind,ident):
 c.id+=1;c.send(19,c.envelope(c.id)+bytes([kind])+struct.pack('!Q',ident));return retirement_fields(c.wait(131,lambda x:x.id==c.id))
def control_retire(c,native,final):
 c.id+=1;c.send(17,c.envelope(c.id)+struct.pack('!Q',native)+final.body);return retirement_fields(c.wait(130,lambda x:x.id==c.id))
def local_consumed(c):
 ident,native=reserve(c)
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+f'CD_CANCEL|{native}|'.encode());refused=c.wait(112,lambda x:x.id==ident);assert struct.unpack('!HH',refused.body)==(7,18)
 c.send(7,c.envelope(ident)+struct.pack('!Q',c.input_generation)+f'CD_QUERY|{native}|'.encode());known=c.wait(116,lambda x:x.id==ident)
 final=type('ActualLocalOutcome',(),{'body':known.body[50:]})();assert final.body==b'LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL'
 consume(c,ident,native,final);return ident,native,final
def retirement_cycles(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source()
 key,value=c.input_bytes(b"kept_retirement='original'; print -r -- RETIRE_CYCLES_READY\n");c.ack(key,value);c.data_contains(b'\r\nRETIRE_CYCLES_READY\r\n')
 target=f.root/'retire actual 界';target.mkdir(mode=0o700)
 for count in range(1,97):
  ident,native=reserve(c);assert native==count
  request(c,ident,native,target if count%2 else f.cwd);final=native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body
  if count==1:
   c.id+=1;c.send(17,c.envelope(c.id)+struct.pack('!Q',native)+final.body);c.wait(112,lambda x:x.id==c.id)
   assert not (f.state/'retired-control').exists(),'Final alone cannot retire metadata'
  consume(c,ident,native,final);known=control_retire(c,native,final);assert known['status']==2 and known['through']==count
  assert not list(f.state.glob('control-*'))
  assert retirement_query(c,1,native)['status']==2
  if count==1:
   c.send(6,c.envelope(ident)+b'\x01');c.wait(112,lambda x:x.id==ident) # No alias by recycled old correlation.
 assert identity(pid)[0]==start
 key,value=c.input_bytes(b'print -r -- RETIRE_CYCLES_KEEP:$kept_retirement\n');c.ack(key,value);c.data_contains(b'\r\nRETIRE_CYCLES_KEEP:original\r\n')
 return '96actual native7 same-shell APPLIED/CONSUMED cycles beyond old64; source/PID/vars retained; actualdurablemetadata+packet/native/writer jointACK before indexedslot reuse; final-only/stalecorrelation refuses; no compacted final reconstructed'
def retirement_holes(f):
 c=f.bridge();c.open();snapshot(c)
 ident,first,final=local_consumed(c);assert first==1
 for expected in range(2,65):
  _,native,known=local_consumed(c);assert native==expected
  reply=control_retire(c,native,known);assert reply['through']==0 and reply['holes']&(1<<(native-1))
 before={p.name:p.read_bytes() for p in f.state.iterdir() if p.is_file()}
 c.id+=1;c.send(6,c.envelope(c.id)+b'\x01');c.wait(112,lambda x:x.id==c.id)
 assert {p.name:p.read_bytes() for p in f.state.iterdir() if p.is_file()}==before,'Full unresolvedwindow changed actual metadata'
 assert retirement_query(c,1,first)['status']==0 and retirement_query(c,1,64)['status']==2
 reply=control_retire(c,first,final);assert reply['through']==64 and reply['holes']==0
 _,native,known=local_consumed(c);assert native==65 and control_retire(c,native,known)['through']==65
 assert not list(f.state.glob('control-*'))
 return 'actual unresolved first consumed row prevents false highwater through63 later exact retirements;64window refusal beforejournalallocation; retiring SAMEfirst folds holes,65 works without nativeIDreuse/reset'
def retirement_generations(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source()
 key,value=c.input_bytes(b"retire_kept='original'; print -r -- RETIRE_ATTACH_READY; read -r resumed; print -r -- RETIRE_ATTACH:$resumed:$retire_kept\n");c.ack(key,value);c.data_contains(b'\r\nRETIRE_ATTACH_READY\r\n')
 for serial in range(1,33):
  c=replace_bridge(f,c);ident,record=attach(c)
  c.send(11,c.envelope(ident)+record);c.wait(123,lambda x:x.id==ident)
  c.id+=1;c.send(18,c.envelope(c.id)+record);ack=retirement_fields(c.wait(130,lambda x:x.id==c.id));assert ack['kind']==2 and ack['through']==serial
  assert not list(f.state.glob('attachment-*'))
  assert retirement_query(c,2,serial)['status']==2
 key,value=c.input_bytes(b'actual-current-input\n');c.ack(key,value);c.data_contains(b'\r\nRETIRE_ATTACH:actual-current-input:original\r\n')
 assert identity(pid)[0]==start and c.position.generation==33
 return '32actual committed controller transfers/consumes/metadataretirements beyond original16 on SAMEbuiltinread/vars/PTY/PID; actualcurrentpeer remains sole inputcontroller and files/slots bounded'
def retirement_queued_reference(f):
 c=f.bridge();c.open();snapshot(c);ident,native,final=local_consumed(c)
 c.id+=1;query_id=c.id
 c.send(9,ENV.pack(c.service,bytes(32),bytes(32),0,query_id,0)+struct.pack('!Q',native))
 end=time.monotonic()+3
 while not (f.root/'blocked').exists():assert time.monotonic()<end;time.sleep(.005)
 c.id+=1;retire_id=c.id;c.send(17,c.envelope(retire_id)+struct.pack('!Q',native)+final.body)
 # An actual later user command reaches the same source while its already captured
 # response packet cannot send. No actor wait/registry lock spans this condition.
 c.id+=1;line=b'print -r -- actual-input > queue-reference-input\n';c.send(3,c.envelope(c.id)+bytes([0])+struct.pack('!Q',c.id)+line)
 end=time.monotonic()+3
 while not (f.cwd/'queue-reference-input').exists():assert time.monotonic()<end;time.sleep(.005)
 assert not (f.state/'retired-control').exists() and (f.state/'control-000000001').exists()
 (f.root/'release').write_bytes(b'actual-test-send-release')
 assert c.wait(120,lambda x:x.id==query_id).body[64:]==final.body
 retired=retirement_fields(c.wait(130,lambda x:x.id==retire_id));assert retired['through']==1
 assert (f.cwd/'queue-reference-input').read_text()=='actual-input\n'
 return 'actualcaptured queued control-status reference holds metadata beforewriter/start; SAMEactor staysresponsive and rawinput executes; actualwholepacketsend thenwriter+allrefsACK permits retirement, no empty-map shortcut'
def retirement_wire_loss(f):
 c=f.bridge();c.open();snapshot(c);pid,start=f.source();ident,native,final=local_consumed(c)
 c.id+=1;c.send(17,c.envelope(c.id)+struct.pack('!Q',native)+final.body)
 marker=f.root/'attachment-ack-marker';end=time.monotonic()+3
 while not marker.exists():assert time.monotonic()<end;time.sleep(.005)
 writer=int(marker.read_text().split(':')[0]);f.collect();assert writer in f.known
 assert (f.state/'retired-control').exists() and not list(f.state.glob('control-*'))
 new=replace_bridge(f,c);query(new)
 pending=retirement_query(new,1,native);assert pending['status']==1 and pending['through']==0,'Files cannot manufacture original writer ACK/joint retirement'
 historical=query(new,native);assert historical.body[64:]==final.body
 f.signal(writer,signal.SIGCONT)
 end=time.monotonic()+3
 while retirement_query(new,1,native)['status']!=2:assert time.monotonic()<end
 attach(new);key,value=new.input_bytes(b'print -r -- RETIRE_LOSS_SAME_SOURCE\n');new.ack(key,value);new.data_contains(b'\r\nRETIRE_LOSS_SAME_SOURCE\r\n');assert identity(pid)[0]==start
 return 'actualcheckpoint/unlink/dirACK thenbridge killed BEFORErealwriterACK; copied files remainpending/originalfinalretained until actual childACK, then historicalretired facts only; explicitattach+sameactualsourceinput survives'
def retirement_writer_unknown(f):
 c=f.bridge();c.open();snapshot(c);ident,native,final=local_consumed(c)
 c.id+=1;c.send(17,c.envelope(c.id)+struct.pack('!Q',native)+final.body)
 marker=f.root/'attachment-ack-marker';end=time.monotonic()+3
 while not marker.exists():assert time.monotonic()<end;time.sleep(.005)
 writer=int(marker.read_text().split(':')[0]);f.collect();f.signal(writer,signal.SIGKILL)
 end=time.monotonic()+3
 while retirement_query(c,1,native)['status']!=3:assert time.monotonic()<end
 historical=query(c,native);assert historical.body[64:]==final.body and struct.unpack('!H',historical.body[56:58])[0]&3==3
 before=(f.state/'retired-control').stat()
 c.id+=1;c.send(17,c.envelope(c.id)+struct.pack('!Q',native)+final.body);actual=retirement_fields(c.wait(131,lambda x:x.id==c.id));assert actual['status']==3 and actual['through']==0
 after=(f.state/'retired-control').stat();assert (before.st_ino,before.st_mtime_ns)==(after.st_ino,after.st_mtime_ns)
 key,value=c.input_bytes(b'print -r -- RETIRE_UNKNOWN_INPUT_LIVE\n');c.ack(key,value);c.data_contains(b'\r\nRETIRE_UNKNOWN_INPUT_LIVE\r\n')
 return 'actualwriter killed afterphysicalmetadataretirement beforeACK; SAMErow/final/consumedknowledge retained UNKNOWN withzero highwater/no retry/no absent-file upgrade; rawinput remainsindependent'

def main():
 p=argparse.ArgumentParser();p.add_argument('--binaries',type=Path,required=True);p.add_argument('--shell',type=Path,required=True);p.add_argument('--result',type=Path,required=True);p.add_argument('--case',choices=['retirement_cycles','retirement_holes','retirement_generations','retirement_queued_reference','retirement_wire_loss','retirement_writer_unknown','output_exact','output_lost_pending','output_lost_consume','output_full','output_eof','continuity','duplicate','malformed','restart','asynchronous_writer','native_cd','local_cancel','native_cancel','applied_lost_final','historical_after_loss','prior_unknown_input','raw_foreground','empty_unsafe_states','native_loss_program_live','consume_lost_keeps_final','peer_close_before','peer_close_after','query_absent','query_busy','query_original_after_loss','query_historical_final','query_unknown','query_reject_facts','attach_busy_original','attach_lost_receipt','attach_two_generations','attach_writer_loss','attach_wire_final_lost','attach_wire_consume_lost']);a=p.parse_args()
 assert hashlib.sha256(a.shell.read_bytes()).hexdigest()==EXPECTED
 libc=ctypes.CDLL(None,use_errno=True);old=ctypes.c_int();assert libc.prctl(37,ctypes.byref(old),0,0,0)==0;assert libc.prctl(36,1,0,0,0)==0
 cases=[]
 try:
  for test in (retirement_cycles,retirement_holes,retirement_generations,retirement_queued_reference,retirement_wire_loss,retirement_writer_unknown,output_exact,output_lost_pending,output_lost_consume,output_full,output_eof,continuity,duplicate,malformed,restart,asynchronous_writer,native_cd,local_cancel,native_cancel,applied_lost_final,historical_after_loss,prior_unknown_input,raw_foreground,empty_unsafe_states,native_loss_program_live,consume_lost_keeps_final,peer_close_before,peer_close_after,query_absent,query_busy,query_original_after_loss,query_historical_final,query_unknown,query_reject_facts,attach_busy_original,attach_lost_receipt,attach_two_generations,attach_writer_loss,attach_wire_final_lost,attach_wire_consume_lost):
   if a.case and a.case!=test.__name__:continue
   if test.__name__=='retirement_queued_reference':
    class QueueFaultFixture(Fixture):
     def __init__(self,binaries,shell):
      self.queue_fault=True;super().__init__(binaries,shell)
    f=QueueFaultFixture(a.binaries.resolve(),a.shell.resolve())
   elif test.__name__ in ('attach_wire_final_lost','attach_wire_consume_lost','retirement_wire_loss','retirement_writer_unknown'):
    class AckFaultFixture(Fixture):
     def __init__(self,binaries,shell):
      self.attach_fault_ticket=6 if test.__name__.startswith('retirement_') else 3 if test.__name__=='attach_wire_final_lost' else 4
      super().__init__(binaries,shell)
    f=AckFaultFixture(a.binaries.resolve(),a.shell.resolve())
   else:f=Fixture(a.binaries.resolve(),a.shell.resolve(),test.__name__.removeprefix("peer_close_") if test.__name__.startswith("peer_close_") else None)
   try:detail=test(f)
   finally:f.close()
   cases.append({'name':test.__name__,'result':'PASS','detail':detail,'exactOwnedProcesses':f.identities,'cleanup':'all captured PID/start identities absent after explicit owned teardown/reap'})
 finally:assert libc.prctl(36,old.value,0,0,0)==0
 a.result.parent.mkdir(parents=True,exist_ok=True);a.result.write_text(json.dumps({'cases':cases,'shell_sha256':EXPECTED,'source_inputs':{str(x.relative_to(ROOT)):hashlib.sha256(x.read_bytes()).hexdigest() for x in Path(__file__).parent.glob('*') if x.is_file()},'host_only':True,'ssh_tcp_docker_device':False,'custodian_v2_admission':False,'cleanup':'exact owned children reaped/absent, fresh private trees removed'},indent=2)+'\n')
 print(f'PASS{len(cases)} actual AF_UNIX/bridge/PTY/private-journal host cases; exact cleanup; no production admission')
if __name__=='__main__':main()
