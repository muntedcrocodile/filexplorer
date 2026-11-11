#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Native6 host client. Wire v4 owner tags are observations, not a UI handoff."""
import importlib.util
import os
from pathlib import Path
import pty
import select
import socket
import struct
import sys
import time

sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('native1_preserved',HERE.parent/'native/probe.py')
native1=importlib.util.module_from_spec(spec);spec.loader.exec_module(native1)

class Shell(native1.Shell):
    def __init__(self,executable,root,mode='emacs',unknown=False,fail='',eagain=False,small_buffer=False,pressure_after=False):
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
                env=dict(PATH='/usr/bin:/bin',HOME=str(root),ZDOTDIR=str(root),TERM='xterm-256color',LC_ALL='C.UTF-8',FX_MODE=mode,FX_NATIVE_FD=str(descriptor),FX_TEST_AUDIT_FD=str(self.audit_write))
                if unknown:env['FX_TEST_TTY_UNKNOWN']='1'
                if fail:env['FX_TEST_FAIL_REPORT']=fail
                if eagain:env['FX_TEST_FAIL_EAGAIN']='1'
                if pressure_after:env['FX_TEST_PRESSURE_AFTER_MUTATION']='1'
                os.execve(executable,[str(executable),'-d','-i'],env)
            finally:os._exit(127)
        child.close();os.close(self.audit_write)
        try:
            ready=self.wait('READY',0);assert ready[3]=='5.9.2-native6'
            self.expect(b'ZPROOF> ')
        except BaseException:self.close();raise

    def line(self,text):
        # Explicit TEST-USER completion marker, not a navigation/control action.
        # Observations can arrive during a typed command; a displayed prompt is
        # not evidence that a later user command completed.
        self._fixture_command=getattr(self,'_fixture_command',0)+1
        marker=f'FX_USER_DONE_{self._fixture_command}'
        self.send(text+"; fx_fixture_status=$?; printf '\\n"+marker+"\\n'; (exit $fx_fixture_status)\n")
        self.expect(b'\r\n'+marker.encode()+b'\r\n')

    def mark_lost(self):
        self.connected=False
        for key,value in self.ownership.items():
            if value in ('SENT','QUEUED'):self.ownership[key]='UNKNOWN_CONNECTION_LOST'
        for key,value in self.ledger.items():
            if value not in ('APPLIED','FAILED','CANCELLED','APPLIED_RECONCILED','FAILED_RECONCILED','SUPERSEDED','CANCELLED_RECONCILED','SUPERSEDED_RECONCILED'):
                self.ledger[key]='UNKNOWN_CONNECTION_LOST'

    def disconnect(self):
        self.sock.close();self.mark_lost()

    def pump(self,duration=.01,control=True):
        fds=[self.fd,self.audit]
        if self.connected and control:fds.append(self.sock)
        ready,_,_=select.select(fds,[],[],duration)
        for fd in ready:
            if fd==self.audit:
                data=os.read(self.audit,4096);self.audit_buffer.extend(data)
                while b'\n' in self.audit_buffer:
                    line,_,tail=self.audit_buffer.partition(b'\n');self.audit_buffer=bytearray(tail)
                    sid,seq,ident,state,epoch=line.decode().split(',')
                    assert sid==self.session,'test oracle belongs to another incarnation'
                    self.audit_events.append((sid,int(seq),int(ident),state,int(epoch)))
            elif fd==self.fd:
                try:self.output.extend(os.read(self.fd,8192))
                except OSError as e:
                    if e.errno!=5:raise
                assert len(self.output)<2*1024*1024
            else:
                try:data,ancillary,flags,_=self.sock.recvmsg(24000,socket.CMSG_SPACE(12))
                except ConnectionResetError:self.mark_lost();continue
                if not data:self.mark_lost();continue
                assert not flags&(socket.MSG_TRUNC|socket.MSG_CTRUNC)
                creds=[struct.unpack('3i',item) for level,kind,item in ancillary if level==socket.SOL_SOCKET and kind==socket.SCM_CREDENTIALS]
                if len(creds)!=1 or creds[0][0]!=self.pid or creds[0][1]!=os.getuid():self.rejected.append(data);continue
                kind,ident,token,body=data.decode().split('|',3);ident=int(ident)
                sid,epoch,seq,context,generation,role=token.split(',');epoch=int(epoch);seq=int(seq)
                context=int(context);generation=int(generation)
                assert 1<=context<=999999999 and 1<=generation<=999999999 and role in ('ACTIVE','RETAINED','ATTACHED')
                if generation==self.generation:
                    assert (context,role)==(self.context,self.role),'owner changed without generation'
                else:
                    assert generation==self.generation+1 and context!=self.context and (((self.role=='ACTIVE' and role in ('RETAINED','ATTACHED')) or (self.role=='ATTACHED' and role=='RETAINED')) or (self.role=='RETAINED' and role=='ACTIVE'))
                self.context,self.generation,self.role=context,generation,role
                if self.session is None:self.session=sid
                assert sid==self.session and seq==self.sequence+1,('session/sequence violation',kind,seq,self.sequence)
                self.sequence=seq
                message=(kind,ident,token,body);self.messages.append(message)
                self.events.append(dict(kind=kind,id=ident,session=sid,epoch=epoch,seq=seq,body=body,context=context,generation=generation,role=role))
                if ident in self.ownership:
                    if kind=='RETAIN_QUEUED':self.ownership[ident]='QUEUED'
                    elif kind in ('RETAIN_RESULT','RETAIN_TOO_LATE'):
                        stage=body.split(',')[0]
                        assert stage in ('COMMITTED','CANCELLED','REJECTED','NOT_ATTEMPTED_LOST')
                        self.ownership[ident]=stage;self.receipts[ident]=body
                    elif kind in ('RETAIN_INVALID','RETAIN_STALE','RETAIN_BUSY','RETAIN_SLOT_BUSY','RETAIN_CONFLICT') and self.ownership[ident]=='SENT':
                        self.ownership[ident]='REJECTED_'+kind
                if ident in self.ledger:
                    if kind in ('APPLIED','FAILED','CANCELLED','SUPERSEDED'):self.ledger[ident]=kind
                    elif kind=='QUEUED':self.ledger[ident]='QUEUED'
                    # CWD and CWD_UNKNOWN never settle a mutation result.

    def request(self,seq,target=None):
        if not self.connected:raise ConnectionError('no authenticated request channel')
        self.ledger.setdefault(seq,'SENT')
        try:super().request(seq,target)
        except (BrokenPipeError,ConnectionResetError):self.mark_lost()

    def audit_wait(self,ident,state,timeout=6,control=True):
        end=time.monotonic()+timeout
        while True:
            for event in self.audit_events:
                if event[2:4]==(ident,state):return event
            assert time.monotonic()<end,('missing test-oracle stage',ident,state,self.audit_events[-12:])
            self.pump(.02,control=control)

    def wait_lost(self,timeout=6):
        end=time.monotonic()+timeout
        while self.connected:
            assert time.monotonic()<end,'channel did not close'
            self.pump(.02)

    def query(self,kind,ident):
        if not self.connected:raise ConnectionError('no authenticated channel; no query or reattachment')
        try:self.sock.send(f'{kind}|{ident}|'.encode())
        except (BrokenPipeError,ConnectionResetError):
            self.mark_lost();raise ConnectionError('authenticated channel lost')
        expected=('CWD_QUERY',) if kind=='SNAPSHOT' else ('RESULT','OUTCOME_UNKNOWN')
        end=time.monotonic()+6
        while True:
            for index,message in enumerate(self.messages):
                if message[0] in expected and message[1]==ident:return self.messages.pop(index)
            if not self.connected:raise ConnectionError('query outcome unknown; channel closed')
            assert time.monotonic()<end,('query not answered',kind,ident)
            self.pump(.02)

    def snapshot(self,ident=900000000):
        reply=self.query('SNAPSHOT',ident)
        reason,quality,logical,physical=reply[3].split(',')
        return dict(reason=reason,quality=quality,logical=bytes.fromhex(logical).decode() if logical else None,physical=bytes.fromhex(physical).decode() if physical else None,token=reply[2])

    def reconcile(self,ident):
        reply=self.query('RESULT',ident)
        if reply[0]=='OUTCOME_UNKNOWN':return 'OUTCOME_UNKNOWN'
        state=reply[3].split(',')[0]
        if state.startswith('APPLIED_'):self.ledger[ident]='APPLIED_RECONCILED'
        elif state.startswith('FAILED_'):self.ledger[ident]='FAILED_RECONCILED'
        elif state=='CANCELLED_LOCAL':self.ledger[ident]='CANCELLED_RECONCILED'
        elif state=='SUPERSEDED_LOCAL':self.ledger[ident]='SUPERSEDED_RECONCILED'
        return state

    def close(self):
        try:super().close()
        finally:
            try:os.close(self.audit)
            except OSError:pass

    def control(self,kind,ident,body=''):
        if not self.connected:raise ConnectionError('no live authenticated channel; no reattach')
        try:self.sock.send(f'{kind}|{ident}|{body}'.encode())
        except (BrokenPipeError,ConnectionResetError):self.mark_lost();raise ConnectionError('request outcome unknown')

    def retain_body(self,to=77,snapshot=None):
        snapshot=self.snapshot() if snapshot is None else snapshot
        if snapshot['quality']!='KNOWN':raise ValueError('unknown mapping cannot authorize retain')
        sid,epoch,seq,context,generation,role=snapshot['token'].split(',')
        return ','.join([sid,context,generation,epoch,str(to),snapshot['logical'].encode().hex(),snapshot['physical'].encode().hex()])

    def retain(self,ident,body):
        self.ownership.setdefault(ident,'SENT')
        self.control('RETAIN_CONTEXT',ident,body)

    def acknowledge(self,ident):
        if self.ownership.get(ident) not in ('COMMITTED','CANCELLED','REJECTED'):
            raise ValueError('no consumed authenticated final ownership result')
        self.control('RETAIN_ACK',ident,self.receipts[ident])

    def operation(self,kind,ident,body):
        self.ownership.setdefault(ident,'SENT')
        self.control(kind,ident,body)
