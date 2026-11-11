#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Native7 typed CD host actor; real credential-checked PTY boundary, memory-only."""
from dataclasses import dataclass
import importlib.util,os,pty,socket,sys
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent.parent/'native6'
spec=importlib.util.spec_from_file_location('native6_preserved',HERE/'client.py')
base=importlib.util.module_from_spec(spec);spec.loader.exec_module(base)
native1=base.native1
@dataclass(frozen=True)
class Request:
    ident:int
    session:str
    context:int
    generation:int
    observed_epoch:int
    observed_sequence:int
    logical:str
    physical:str
    target:str
    payload:str
@dataclass(frozen=True)
class Receipt:
    request:Request
    stage:str
    reason:str
    admission_epoch:int
    admission_sequence:int
    effect_before_epoch:int
    effect_epoch:int
    effect_sequence:int
    result:int
    quality:str
    logical:str
    physical:str
    body:str
class Shell(base.Shell):
    def __init__(self,executable,root,mode='emacs',unknown=False,fail='',eagain=False,small_buffer=False,pressure_after=False):
        self.cd_entries={};self.cd_high=0;self.cd_seen=0;self.cwd_observation=None
        self.root=root;self.initial=root/'initial';self.target=root/"target 'quoted' 日本語\nline;$(false)|tail"
        self.initial.mkdir();self.target.mkdir()
        self.sock,child=socket.socketpair(socket.AF_UNIX,socket.SOCK_SEQPACKET)
        self.sock.setsockopt(socket.SOL_SOCKET,socket.SO_PASSCRED,1)
        if small_buffer:child.setsockopt(socket.SOL_SOCKET,socket.SO_SNDBUF,2048)
        self.inode=os.fstat(child.fileno()).st_ino
        self.audit,self.audit_write=os.pipe2(os.O_NONBLOCK|os.O_CLOEXEC)
        self.audit_inode=os.fstat(self.audit_write).st_ino
        self.messages=[];self.rejected=[];self.output=bytearray();self.events=[];self.audit_events=[];self.audit_buffer=bytearray()
        self.session=None;self.sequence=0;self.connected=True;self.ledger={}
        self.context=1;self.generation=1;self.role="ACTIVE";self.ownership={};self.receipts={}
        (root/'.zshrc').write_text((HERE/'integration.zsh').read_text())
        self.pid,self.fd=pty.fork()
        if not self.pid:
            try:
                self.sock.close();os.close(self.audit)
                descriptor=child.fileno();os.set_inheritable(descriptor,True);os.set_inheritable(self.audit_write,True)
                os.chdir(self.initial)
                env=dict(PATH='/usr/bin:/bin',HOME=str(root),ZDOTDIR=str(root),TERM='filexplorer-candidate',LC_ALL='C.UTF-8',FX_MODE=mode,FX_NATIVE_FD=str(descriptor),FX_TEST_AUDIT_FD=str(self.audit_write))
                if unknown:env['FX_TEST_TTY_UNKNOWN']='1'
                if fail:env['FX_TEST_FAIL_REPORT']=fail
                if eagain:env['FX_TEST_FAIL_EAGAIN']='1'
                if pressure_after:env['FX_TEST_PRESSURE_AFTER_MUTATION']='1'
                os.execve(executable,[str(executable),'-d','-i'],env)
            finally:os._exit(127)
        child.close();os.close(self.audit_write)
        try:
            ready=self.wait('READY',0);assert ready[3]=='5.9.2-native7'
            self.expect(b'ZPROOF> ')
        except BaseException:self.close();raise

    def mark_lost(self):
        super().mark_lost()
        for e in self.cd_entries.values():
            if e['stage'] in ('SENT','QUEUED'):e['stage']='UNKNOWN'
    def pump(self,duration=.01,control=True):
        assert len(self.events)<4096 and len(self.messages)<4096 and len(self.audit_events)<4096,'bounded proof ingress exhausted'
        super().pump(duration,control)
        try:
            while self.cd_seen<len(self.events):
                event=self.events[self.cd_seen];self.cd_seen+=1
                self.accept(event)
        except BaseException:
            self.mark_lost();raise
    @staticmethod
    def path(hexadecimal,empty=False):
        assert len(hexadecimal)<=4096 and len(hexadecimal)%2==0
        if not hexadecimal and empty:return None
        assert hexadecimal and all(c in '0123456789abcdef' for c in hexadecimal)
        raw=bytes.fromhex(hexadecimal);assert b'\0' not in raw and raw.startswith(b'/')
        return raw.decode('utf-8','strict')
    def accept(self,event):
        kind,ident,body=event['kind'],event['id'],event['body']
        if kind in ('CWD','CWD_QUERY'):
            reason,quality,logical,physical=body.split(',');assert quality in ('KNOWN','PHYSICAL_ONLY','UNKNOWN','TOO_LONG','UNREPRESENTABLE')
            l=self.path(logical,quality!='KNOWN');p=self.path(physical,quality!='KNOWN')
            assert quality=='KNOWN' or l is None
            self.cwd_observation=(event.copy(),quality,l,p) # observation only, no effect outcome
        if not kind.startswith('CD_'):return
        entry=self.cd_entries.get(ident);assert entry is not None,('unadmitted CD report',kind,ident)
        request=entry['request'];assert event['session']==request.session
        if kind in ('CD_QUEUED','CD_RESULT','CD_TOO_LATE','CD_CONSUMED'):
            fields=body.split(',');assert len(fields)==16
            stage,reason=fields[:2];assert stage in ('QUEUED','APPLIED','FAILED','CANCELLED','REJECTED')
            assert all(x.isdecimal() and len(x)<=9 for x in fields[2:12]);n=list(map(int,fields[2:12]))
            context,generation,observed_epoch,observed_seq,admission_epoch,admission_seq,before,after,after_seq,result=n
            assert (context,generation,observed_epoch,observed_seq)==(request.context,request.generation,request.observed_epoch,request.observed_sequence)
            assert admission_epoch>=observed_epoch and admission_seq>=observed_seq and admission_seq<event['seq']
            assert fields[15]==request.target.encode().hex(),'original target/payload identity'
            quality=fields[12];assert quality in ('KNOWN','PHYSICAL_ONLY','UNKNOWN','TOO_LONG','UNREPRESENTABLE')
            logical=self.path(fields[13],quality!='KNOWN');physical=self.path(fields[14],quality!='KNOWN')
            assert quality=='KNOWN' or logical is None
            effected=stage in ('APPLIED','FAILED')
            if effected:
                assert before>=admission_epoch and after>before and after_seq>=admission_seq and after_seq<event['seq']
                assert (stage=='APPLIED' and reason=='CD_APPLIED' and result==0) or (stage=='FAILED' and reason=='CD_FAILED' and result!=0)
                if entry['stage'] in ('SENT','QUEUED'):
                    assert (event['context'],event['generation'])==(context,generation) and event['epoch']==after and event['seq']==after_seq+1
            else:
                assert (before,after,after_seq,result)==(0,0,0,0) and quality=='UNKNOWN' and logical is None and physical is None
                assert (stage,reason) in (('QUEUED','NO_EFFECT'),('CANCELLED','CANCELLED_BEFORE_EFFECT'),('REJECTED','STALE_OWNER'),('REJECTED','SOURCE_CWD_CHANGED'))
            previous=entry.get('receipt')
            if previous and previous.stage!='QUEUED':assert previous.body==body,'historical final cannot change'
            if kind=='CD_QUEUED':assert stage=='QUEUED' and entry['stage'] in ('SENT','QUEUED')
            else:assert stage!='QUEUED'
            if kind=='CD_TOO_LATE':assert effected
            if kind=='CD_CONSUMED':
                assert entry.get('ack_sent') and previous and previous.body==body
                entry['consumed']=True
            receipt=Receipt(request,stage,reason,admission_epoch,admission_seq,before,after,after_seq,result,quality,logical,physical,body)
            if not previous or previous.stage=='QUEUED':entry['stage']=stage;entry['receipt']=receipt
        elif kind in ('CD_INVALID','CD_STALE','CD_SLOT_BUSY','CD_BUSY','CD_STALE_ADMISSION','CD_MAPPING_CHANGED','CD_CONFLICT'):
            assert not body
            if kind=='CD_CONFLICT' and entry['stage']!='SENT':return # diagnostic to deliberately forged duplicate, no authority
            assert entry['stage']=='SENT'
            entry.update(stage='REJECTED_PROTOCOL',refusal=kind,consumed=True)
        elif kind in ('CD_NOT_FINAL','CD_UNKNOWN'):pass # diagnostics, never effect authority
        else:raise AssertionError(('unsupported CD event',kind))
    def prepare_cd(self,ident,target=None,snapshot=None):
        assert self.connected and 0<ident<900000000 and ident>self.cd_high and len(self.cd_entries)<16
        target=str(self.target if target is None else target);assert len(target)<=2048
        raw=target.encode('utf-8','strict')
        assert raw.startswith(b'/') and b'\0' not in raw and len(raw)<=2048
        snap=self.snapshot() if snapshot is None else snapshot
        assert snap['quality']=='KNOWN'
        sid,epoch,seq,context,generation,_=snap['token'].split(',')
        payload=','.join([sid,context,generation,epoch,seq,snap['logical'].encode().hex(),snap['physical'].encode().hex(),raw.hex()])
        assert len(payload)<14000 and len(payload)+32<=16384
        return Request(ident,sid,int(context),int(generation),int(epoch),int(seq),snap['logical'],snap['physical'],target,payload)
    def submit_cd(self,request):
        assert self.connected and request.session==self.session and request.ident>self.cd_high and len(self.cd_entries)<16
        self.cd_entries[request.ident]=dict(request=request,stage='SENT');self.cd_high=request.ident
        try:self.control('CD_REQUEST',request.ident,request.payload)
        except BaseException:self.mark_lost();raise
    def consume_cd(self,ident):
        e=self.cd_entries[ident];assert self.connected and e.get('receipt') and e['stage'] in ('APPLIED','FAILED','CANCELLED','REJECTED') and not e.get('ack_sent')
        e['ack_sent']=True;self.control('CD_ACK',ident,e['receipt'].body)
    def retire_cd(self,ident):
        e=self.cd_entries[ident];assert e.get('consumed') and e['stage'] not in ('SENT','QUEUED','UNKNOWN')
        del self.cd_entries[ident];return e # immutable receipt/final knowledge handed to caller
    def cd_receipt(self,ident):return self.cd_entries[ident].get('receipt')
