#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""S8 exact selection host proof only; no SSH/network/device or App admission."""
import argparse,ctypes,hashlib,importlib.util,json,os,select,struct,subprocess,sys,time
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('original_s7_oracle',HERE.parent/'ssh-custodian-s7-snapshot/protocol_oracle.py');s7=importlib.util.module_from_spec(spec);spec.loader.exec_module(s7)
base=s7.base;HEADER,ENV=base.HEADER,base.ENV
SELECTION=b'FXC3-S8-20261114';CAPS=255;ROOT_WITNESS=1<<8;REFERENCE_RELEASE=1<<9
class Client(base.Client):
 def __init__(self,p):super().__init__(p);self.anchored=True
 def read(self,timeout=3):
  end=time.monotonic()+timeout;h=self.read_exact(20,end);magic,version,kind,n,serial=HEADER.unpack(h)
  assert magic==b'FXC3' and version==3 and kind in (101,102,103,104,105,106,107,108,109,110,111,112,113,116,118,119,120,121,122,123,124,125,126,127,128,129,130,131,133,134,135,136) and 120<=n<=32768 and serial==self.out_serial+1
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
 def send(self,kind,body):
  self.in_serial+=1;self.input.write(HEADER.pack(b'FXC3',3,kind,len(body),self.in_serial)+body);self.input.flush()
 def hello(self):
  challenge=os.urandom(32);self.send(1,challenge+SELECTION+struct.pack('!Q',CAPS));f=self.wait(101)
  assert f.body[:32]==challenge and f.body[32:48]==bytes.fromhex('0123456789abcdef'*2) and f.source==bytes(32) and f.generation==0 and f.cursor==0
  assert len(f.body)==80 and f.body[48:64]==SELECTION and struct.unpack('!QQ',f.body[64:])==(1,CAPS)
  assert not CAPS&(ROOT_WITNESS|REFERENCE_RELEASE);self.service=f.service

base.Client=Client

def selected_actual(f):
 c=f.bridge();c.open();pid,start=f.source();row=s7.snapshot(c);assert s7.fields(row)['raw'].startswith(b'CWD_QUERY|1|');s7.ack(c,row)
 ident,result=c.input_bytes('v=original; print -r -- FXC3_READ_READY; read -r x; print -r -- FXC3_VALUE:$x:$v\n'.encode());c.ack(ident,result);c.data_contains(b'\r\nFXC3_READ_READY\r\n')
 ident,result=c.input_bytes('界-value\n'.encode());c.ack(ident,result);c.data_contains('FXC3_VALUE:界-value:original'.encode())
 c.id+=1;c.send(9,c.envelope(c.id)+bytes(8));status=c.wait(119,lambda x:x.id==c.id);assert struct.unpack('!H',status.body[:2])[0]==3
 c.id+=1;c.send(12,c.envelope(c.id)+struct.pack('!Q',999999999));refused=c.wait(112,lambda x:x.id==c.id);assert struct.unpack('!HH',refused.body)==(12,17)
 assert base.identity(pid)[0]==start
 return 'exact FXC3/S8 HELLO and policy, actual original native/PTY/Unicode read;9SOURCE_QUERY and12ATTACH_QUERY exact S8 table, no witness/reference-release'

def wrong_selections(f):
 requests=[(b'FXC2',2,os.urandom(32)),(b'FXC3',2,os.urandom(32)+SELECTION+struct.pack('!Q',CAPS)),(b'FXC3',3,os.urandom(32)+b'WRONG-PROFILE-00'+struct.pack('!Q',CAPS))]
 for cap in (1015,CAPS|ROOT_WITNESS,CAPS|REFERENCE_RELEASE):requests.append((b'FXC3',3,os.urandom(32)+SELECTION+struct.pack('!Q',cap)))
 for magic,version,body in requests:
  assert len(body) in (32,56)
  p=subprocess.Popen([str(f.binary/'bridge'),str(f.sock)],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,bufsize=0);f.bridges.append(p);f.remember(p.pid)
  p.stdin.write(HEADER.pack(magic,version,1,len(body),1)+body);p.stdin.flush()
  assert select.select([p.stdout],[],[],3)[0] and os.read(p.stdout.fileno(),1)==b'', 'Wrong selection must be refused before effects, never implicit fallback'
  assert p.wait(timeout=2)==70
 c=f.bridge();c.open();row=s7.snapshot(c);s7.ack(c,row)
 return 'old FXC2/magic-compatible version2/foreign namespace/old1015/root-witness/reference-release requests actually disconnect; same original keeper then genuine exact profile works'
CASES={'selected-actual':selected_actual,'wrong-selections':wrong_selections}
def main():
 p=argparse.ArgumentParser();p.add_argument('--binaries',type=Path,required=True);p.add_argument('--shell',type=Path,required=True);p.add_argument('--result',type=Path,required=True);p.add_argument('--case',choices=CASES);a=p.parse_args();a.binaries=a.binaries.resolve();a.shell=a.shell.resolve()
 assert hashlib.sha256(a.shell.read_bytes()).hexdigest()==base.EXPECTED
 libc=ctypes.CDLL(None,use_errno=True);old=ctypes.c_int();assert libc.prctl(37,ctypes.byref(old),0,0,0)==0;assert libc.prctl(36,1,0,0,0)==0
 results=[];identities=[]
 try:
  for name,fn in CASES.items():
   if a.case and name!=a.case:continue
   f=s7.Fixture(a.binaries,a.shell)
   try:result=fn(f);print(name+': '+result,flush=True);results.append({'case':name,'result':result})
   finally:f.close();identities+=f.identities
 finally:assert libc.prctl(36,old.value,0,0,0)==0
 assert all(base.identity(x['pid']) is None or base.identity(x['pid'])[0]!=x['startTicks'] for x in identities)
 a.result.write_text(json.dumps({'checks':results,'identities':identities,'allExactIdentitiesAbsent':True,'actualAFUnixPty':True,'networkDeviceOrAppAdmission':False},indent=2)+'\n')
 print(str(len(results))+' actual S8 cases PASS; '+str(len(identities))+' exact identities absent')
if __name__=='__main__':main()
