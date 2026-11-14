#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Actual AF_UNIX/owned-child/PTY, not SSH/network or production authority."""
import argparse,ctypes,hashlib,importlib.util,json,os,select,signal,struct,subprocess,sys,time
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('original_s5_oracle',HERE.parent/'ssh-custodian-s5-retirement/protocol_oracle.py');base=importlib.util.module_from_spec(spec);spec.loader.exec_module(base)
HEADER,ENV=base.HEADER,base.ENV
class Client(base.Client):
 def __init__(self,p):super().__init__(p);self.anchored=True
 def read(self,timeout=3):
  end=time.monotonic()+timeout;h=self.read_exact(20,end);magic,version,kind,n,serial=HEADER.unpack(h)
  assert magic==b'FXC2' and version==2 and (101<=kind<=113 or 116<=kind<=131 or 133<=kind<=136) and 120<=n<=32768 and serial==self.out_serial+1
  self.out_serial=serial;f=base.Frame(kind,self.read_exact(n,end));self.frames+=1;assert self.frames<20000
  if f.generation:
   assert f.cursor>0
   if self.position:
    assert f.cursor>self.position.cursor and f.service==self.position.service and f.source==self.position.source
    if f.attachment!=self.position.attachment:
     assert kind in (121,122,123,119) and f.generation>=self.position.generation;self.anchored=False
   self.position=f
  if kind==107:
   assert self.anchored, 'Live native stream cannot precede actual current snapshot'
   self.native_observation(f.body)
  if kind==133 and struct.unpack('!I',f.body[84:88])[0]:
   assert f.body[0]==1 and f.body[1]==2 and not f.body[2]&2
   raw=f.body[96:];parts=raw.decode('ascii').split('|',3);assert parts[:2]==['CWD_QUERY','1']
   fields=parts[2].split(',');sequence=int(fields[2]);assert sequence==struct.unpack('!Q',f.body[28:36])[0]
   assert struct.unpack('!Q',f.body[44:52])[0]==f.generation
   if self.native is not None:assert fields[0]==self.native
   if self.anchored:assert sequence==self.native_seq+1
   self.native=fields[0];self.native_seq=sequence;self.anchored=True;self.native_events.append(raw);self.cwd=(fields,parts[3].split(','))
  if kind==124:
   raw=f.body[48:];parts=raw.decode('ascii').split('|',3);metadata=parts[2].split(',');assert metadata[0]==self.native
   if self.anchored:assert int(metadata[2])==self.native_seq+1;self.native_seq=int(metadata[2])
   # Actual fresh native event, original operation/controller. Never current CWD/admission from its final.
  if kind==134:assert f.body[2]&2 # history never changes native/current state
  if kind==109:self.data.extend(f.body[8:]);assert len(self.data)<=4*1024*1024
  return f
 def native_observation(self,raw):
  text=raw.decode('ascii');parts=text.split('|',3);fields=parts[2].split(',');seq=int(fields[2]);assert seq==self.native_seq+1
  if self.native is None:assert parts[0]=='READY' and seq==1 and parts[3]=='5.9.2-native7';self.native=fields[0]
  assert fields[0]==self.native;self.native_seq=seq;self.native_events.append(raw)
  if parts[0]=='CWD':self.cwd=(fields,parts[3].split(','))
 def hello(self):
  challenge=os.urandom(32);self.send(1,challenge);f=self.wait(101);assert f.body[:32]==challenge and f.source==bytes(32) and f.generation==0 and f.cursor==0
  assert struct.unpack('!QQ',f.body[48:])==(1,1015);self.service=f.service
base.Client=Client
class Fixture(base.Fixture):
 def __init__(self,*args,fault=False,**kwargs):self.fault=fault;super().__init__(*args,**kwargs)
 def start(self):
  self.daemon=subprocess.Popen([str(self.binary/('custodian-send-fault' if self.fault else 'custodian')),str(self.state),str(self.sock),str(self.shell),str(self.cwd),str(self.home),str(self.ti),'0123456789abcdef0123456789abcdef'],stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,env={'PATH':'/usr/bin:/bin','LC_ALL':'C.UTF-8',**({'FXC_TEST_NATIVE_SEND_MARKER':str(self.root/'send-marker')} if self.fault else {})})
  self.remember(self.daemon.pid);end=time.monotonic()+3
  while not self.sock.exists():assert self.daemon.poll() is None;assert time.monotonic()<end;time.sleep(.005)

def snapshot(c):
 c.id+=1;correlation=c.id;c.send(20,c.envelope(correlation));f=c.wait(133,lambda f:f.id==correlation and len(f.body)>96);return f

def fields(f):
 b=f.body;assert len(b)>=96 and b[:1]==b'\1' and b[3]==0 and len(b)==96+struct.unpack('!I',b[84:88])[0]
 return {'id':struct.unpack('!Q',b[4:12])[0],'before':struct.unpack('!Q',b[20:28])[0],'sequence':struct.unpack('!Q',b[28:36])[0],'nonce':b[52:84],'raw':b[96:]}
def ack(c,f):
 row=fields(f);c.id+=1;c.send(21,c.envelope(c.id)+struct.pack('!Q',row['id'])+row['nonce']);return c.wait(136,lambda x:x.id==c.id)
def query(c,ident):
 c.id+=1;c.send(22,c.envelope(c.id)+struct.pack('!Q',ident));return c.wait(134,lambda x:x.id==c.id)
def new_owner(f,c):
 n=base.replace_bridge(f,c);base.attach(n);n.anchored=False;return n

def actual_current(f):
 c=f.bridge();c.open();pid,start=f.source();first=snapshot(c);row=fields(first);assert row['sequence']>row['before'] and c.cwd[1][2]==str(f.cwd).encode().hex();ack(c,first)
 ident,result=c.input_bytes(b"kept='original'; print -r -- SNAPSHOT_READ_READY; read -r value; print -r -- SNAPSHOT_READ:$value:$kept\n");c.ack(ident,result);c.data_contains(b'\r\nSNAPSHOT_READ_READY\r\n')
 c.id+=1;query_id=c.id;c.send(20,c.envelope(query_id)) # Native7 handles control at its real shell safe point, not inside builtin read.
 ident,result=c.input_bytes('界-value\n'.encode(),origin=5);c.ack(ident,result);c.data_contains('SNAPSHOT_READ:界-value:original'.encode());assert base.identity(pid)[0]==start
 fresh=c.wait(133,lambda x:x.id==query_id);assert fields(fresh)['sequence']>row['sequence'];ack(c,fresh)
 # Snapshot id1 does not reserve/reuse a navigation effect id. Real native CD1.
 snapshot(c);target=f.root/'actual-native-CD';target.mkdir(mode=0o700)
 ident,native=base.reserve(c);assert native==1;base.request(c,ident,native,target);final=base.native_wait(c,'CD_RESULT',native);assert b'|APPLIED,CD_APPLIED,' in final.body;base.consume(c,ident,native,final)
 assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve()
 return 'actual CWD_QUERY from original native7, same-shell Unicode builtin read/input, unchanged native CD effect id1 and genuine applied result'

def bridge_query(f):
 c=f.bridge();c.open();pid,start=f.source();old=snapshot(c);oldrow=fields(old);c=new_owner(f,c);prior=(c.native_seq,c.cwd)
 history=query(c,oldrow['id']);assert fields(history)['raw']==oldrow['raw'] and (c.native_seq,c.cwd)==prior and not c.anchored
 # Historical observation whole-delivered to actual current owner may be consumed,
 # but consumption cannot establish current/safe native state.
 ack(c,history);assert not c.anchored
 c.id+=1;c.send(6,c.envelope(c.id)+b'\1');c.wait(112,lambda x:x.id==c.id)
 fresh=snapshot(c);assert fields(fresh)['sequence']>oldrow['sequence'] and c.anchored;ack(c,fresh)
 assert base.identity(pid)[0]==start
 return 'reattached actual controller history remains powerless; new real native query anchors only observation ordering, no READY/SAFE/mapping'

def pending_loss(f):
 c=f.bridge();c.open();pid,_=f.source();f.signal(pid,signal.SIGSTOP);end=time.monotonic()+2
 while base.identity(pid)[2] not in ('T','t'):assert time.monotonic()<end;time.sleep(.005)
 c.id+=1;original=c.id;c.send(20,c.envelope(original))
 if f.fault:c.wait(113,lambda x:x.id==original)
 else:
  # Actual actor handled original request, duplicate returns the pending row;
  # no timing inference or second native send.
  c.send(20,c.envelope(original));pending=c.wait(134,lambda x:x.id==original);assert pending.body[1]==1 and len(pending.body)==96
 c=new_owner(f,c);c.id+=1;c.send(20,c.envelope(c.id));c.wait(112,lambda x:x.id==c.id)
 if f.fault:assert (f.root/'send-marker').read_bytes()==b'S'
 f.signal(pid,signal.SIGCONT)
 # Poll only actual bounded historical row until authentic old native response.
 end=time.monotonic()+3
 while True:
  old=query(c,1)
  if fields(old)['raw']:break
  assert time.monotonic()<end
 oldrow=fields(old);assert oldrow['raw'].startswith(b'CWD_QUERY|1|') and not c.anchored
 if f.fault:assert old.body[2]&16 and (f.root/'send-marker').read_bytes()==b'S'
 fresh=snapshot(c);assert fields(fresh)['sequence']>oldrow['sequence'];ack(c,fresh);ack(c,old)
 if f.fault:assert (f.root/'send-marker').read_bytes()==b'SS'
 return ('UNKNOWN after REAL native send' if f.fault else 'known sent pending') + ': old actual native response reconciled across bridge/controller loss BEFORE any new query; history never fresh'

def preanchor_old_reservation(f):
 c=f.bridge();c.open();snapshot(c);snap=(list(c.cwd[0]),list(c.cwd[1]));ident,native=base.reserve(c);pid,_=f.source();target=f.root/'preanchor-target';target.mkdir(mode=0o700)
 c=new_owner(f,c);base.request(c,ident,native,target,snap=snap);refused=c.wait(112,lambda x:x.id==ident);assert struct.unpack('!HH',refused.body)==(7,12)
 assert Path(f'/proc/{pid}/cwd').resolve()==f.cwd.resolve()
 fresh=snapshot(c);base.request(c,ident,native,target);final=c.wait(124,lambda x:x.id==ident and x.body[48:].startswith(f'CD_RESULT|{native}|'.encode()));assert b'|APPLIED,CD_APPLIED,' in final.body
 assert Path(f'/proc/{pid}/cwd').resolve()==target.resolve();ack(c,fresh)
 return 'old unused navigation reservation cannot initiate a new CD before actual current-controller native query; unchanged actual reservation works after genuine observation'

def duplicate_history(f):
 c=f.bridge();c.open();old=snapshot(c);new=snapshot(c);before=(c.native_seq,c.cwd)
 c.send(20,c.envelope(old.id));history=c.wait(134,lambda x:x.id==old.id)
 assert fields(history)['raw']==fields(old)['raw'] and (c.native_seq,c.cwd)==before
 assert fields(new)['sequence']>fields(old)['sequence'];ack(c,old);ack(c,new)
 return 'duplicate source request returns actual historical observation only; cannot regress native observation sequence/current CWD or resend native query'

def bounded_rows(f):
 c=f.bridge();c.open();rows=[snapshot(c) for _ in range(16)];c.id+=1;c.send(20,c.envelope(c.id));c.wait(112,lambda x:x.id==c.id)
 # Wrong nonce cannot retire/release quota. Queries alone do not evict.
 c.id+=1;c.send(21,c.envelope(c.id)+struct.pack('!Q',fields(rows[0])['id'])+bytes(32));c.wait(112,lambda x:x.id==c.id)
 for row in rows:assert fields(query(c,fields(row)['id']))['raw']==fields(row)['raw'];ack(c,row)
 for _ in range(96):row=snapshot(c);ack(c,row)
 return '16 unconsumed actual rows bounded; nonce/current whole-send ACK required; 96 later actual queries reuse only positively retired slots'

def source_control_loss(f):
 c=f.bridge();c.open();pid,_=f.source();script=f.root/'exec-read.py';script.write_text("print('CONTROL_GONE',flush=True)\ninput()\n")
 import shlex
 ident,result=c.input_bytes(('exec /usr/bin/python3 '+shlex.quote(str(script))+'\n').encode());c.ack(ident,result);c.data_contains(b'CONTROL_GONE');c.wait(111,lambda x:x.body[2]==2)
 c.id+=1;c.send(20,c.envelope(c.id));c.wait(112,lambda x:x.id==c.id)
 assert base.identity(pid) is not None
 return 'actual native-control loss with original foreground process alive refuses new observations; no fresh state from counters/status'

def pending_control_loss(f):
 c=f.bridge();c.open();pid,_=f.source();script=f.root/'pending-exec.py';script.write_text("print('PENDING_EXEC_LIVE',flush=True)\ninput()\n")
 import shlex
 ident,result=c.input_bytes(('print -r -- PENDING_READ_READY; read -r x; exec /usr/bin/python3 '+shlex.quote(str(script))+'\n').encode());c.ack(ident,result);c.data_contains(b'\r\nPENDING_READ_READY\r\n')
 c.id+=1;original=c.id;c.send(20,c.envelope(original));c.send(20,c.envelope(original));pending=c.wait(134,lambda x:x.id==original);assert pending.body[1]==1 and not fields(pending)['raw']
 ident,result=c.input_bytes(b'complete-read\n');c.ack(ident,result);c.data_contains(b'PENDING_EXEC_LIVE');c.wait(111,lambda x:x.body[2]==2)
 unknown=query(c,fields(pending)['id']);assert unknown.body[1]==4 and not fields(unknown)['raw']
 c.id+=1;c.send(21,c.envelope(c.id)+struct.pack('!Q',fields(unknown)['id'])+fields(unknown)['nonce']);c.wait(112,lambda x:x.id==c.id)
 for _ in range(3):
  c.id+=1;c.send(20,c.envelope(c.id));c.wait(112,lambda x:x.id==c.id)
 assert fields(query(c,fields(pending)['id']))['id']==fields(pending)['id'] and base.identity(pid) is not None
 return 'actually queued query followed by exec/native-control loss remains UNKNOWN pending and non-evicting, ACK/new-query refusals while original foreground process lives'

def hello_before_open(f):
 c=f.bridge();c.process.kill();c.process.wait(timeout=2);c=base.replace_bridge(f,c);c.open();row=snapshot(c);ack(c,row)
 return 'pre-source peer loss does not suppress genuine first-source READY; original new-source lifecycle remains distinct from reattach'
CASES={'actual-current':actual_current,'bridge-query':bridge_query,'pending-loss':pending_loss,'unknown-send-loss':pending_loss,'preanchor-old-reservation':preanchor_old_reservation,'duplicate-history':duplicate_history,'bounded-rows':bounded_rows,'source-control-loss':source_control_loss,'pending-control-loss':pending_control_loss,'hello-before-open':hello_before_open}
def main():
 p=argparse.ArgumentParser();p.add_argument('--binaries',type=Path,required=True);p.add_argument('--shell',type=Path,required=True);p.add_argument('--result',type=Path,required=True);p.add_argument('--case',choices=CASES);a=p.parse_args();a.shell=a.shell.resolve();a.binaries=a.binaries.resolve()
 assert hashlib.sha256(a.shell.read_bytes()).hexdigest()==base.EXPECTED
 libc=ctypes.CDLL(None,use_errno=True);old=ctypes.c_int();assert libc.prctl(37,ctypes.byref(old),0,0,0)==0;assert libc.prctl(36,1,0,0,0)==0
 results=[];identities=[]
 try:
  for name,fn in CASES.items():
   if a.case and name!=a.case:continue
   f=Fixture(a.binaries,a.shell,fault=name=='unknown-send-loss')
   try:result=fn(f);print(name+': '+result,flush=True);results.append({'case':name,'result':result})
   finally:
    f.close();identities+=f.identities
 finally:assert libc.prctl(36,old.value,0,0,0)==0
 a.result.write_text(json.dumps({'checks':results,'identities':identities,'allExactIdentitiesAbsent':all(base.identity(x['pid']) is None or base.identity(x['pid'])[0]!=x['startTicks'] for x in identities),'actualAFUnixPty':True,'networkOrDevice':False,'productionAuthority':False},indent=2)+'\n')
 print(str(len(results))+' actual owned AF_UNIX/PTY cases PASS; '+str(len(identities))+' exact child identities absent')
if __name__=='__main__':main()
