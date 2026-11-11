#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Real controlling-PTY completion/history + native7 interleaving. HOST only."""
import argparse,importlib.util,os,pty,shlex,socket,sys,tempfile,time
from pathlib import Path
sys.dont_write_bytecode=True
R=Path(__file__).resolve().parents[3]
sys.path.insert(0,str(R/'terminal/tools/zsh-proof/native7'))
from client import Shell as Native7
class Shell(Native7):
 def __init__(self,executable,root,mode='emacs'):
  self.cd_entries={};self.cd_high=0;self.cd_seen=0;self.cwd_observation=None
  self.root=root;self.initial=root/'initial';self.target=root/'target'
  self.initial.mkdir();self.target.mkdir()
  self.sock,child=socket.socketpair(socket.AF_UNIX,socket.SOCK_SEQPACKET)
  self.sock.setsockopt(socket.SOL_SOCKET,socket.SO_PASSCRED,1)
  self.inode=os.fstat(child.fileno()).st_ino
  self.audit,self.audit_write=os.pipe2(os.O_NONBLOCK|os.O_CLOEXEC)
  self.audit_inode=os.fstat(self.audit_write).st_ino
  self.messages=[];self.rejected=[];self.output=bytearray();self.events=[];self.audit_events=[];self.audit_buffer=bytearray()
  self.session=None;self.sequence=0;self.connected=True;self.ledger={}
  self.context=1;self.generation=1;self.role='ACTIVE';self.ownership={};self.receipts={}
  self.pid,self.fd=pty.fork()
  if not self.pid:
   try:
    self.sock.close();os.close(self.audit);descriptor=child.fileno()
    os.set_inheritable(descriptor,True);os.set_inheritable(self.audit_write,True)
    os.chdir(self.initial)
    env=dict(PATH='/usr/bin:/bin',HOME=str(root),ZDOTDIR=str(root),TERM='filexplorer-candidate',LC_ALL='C.UTF-8',FX_NATIVE_FD=str(descriptor),FX_TEST_AUDIT_FD=str(self.audit_write))
    os.execve(executable,[str(executable),'-d','-f','-i'],env)
   finally:os._exit(127)
  child.close();os.close(self.audit_write)
  try:
   assert self.wait('READY',0)[3]=='5.9.2-native7'
   self.send("PROMPT='ZPROOF> '; RPROMPT=; bindkey -"+('v' if mode=='vi' else 'e')+"\n")
   self.expect(b'ZPROOF> ')
   self.line("print -r -- MODULES:$+builtins[compctl]:$+builtins[compadd]")
  except BaseException:self.close();raise

def pending(s):
 end=time.monotonic()+.12
 while time.monotonic()<end:s.pump(.01)
 assert s.cd_entries[1]['stage'] in ('SENT','QUEUED'),s.cd_entries[1]
def final(s):
 s.wait('CD_RESULT',1);assert s.cd_receipt(1).stage=='APPLIED'
 s.consume_cd(1);s.wait('CD_CONSUMED',1)
def main():
 p=argparse.ArgumentParser();p.add_argument('--zsh',type=Path,required=True);p.add_argument('--scratch',type=Path,required=True);a=p.parse_args();a.scratch.mkdir(parents=True,exist_ok=True)
 count=0
 with tempfile.TemporaryDirectory(dir=a.scratch) as tmp:
  def run(name,test,mode='emacs'):
   nonlocal count
   root=Path(tmp)/name;root.mkdir();s=Shell(a.zsh.resolve(),root,mode)
   try:test(s);count+=1;print('PASS',name,flush=True)
   except BaseException:
    print('FAIL',name,repr(bytes(s.output[-3000:])),s.messages[-8:],flush=True);raise
   finally:s.close()
  def files(s):
   for name in ['completion-proof.txt','日本語-😀-proof.txt','space name-proof.txt']:(s.initial/name).write_text('test')
   for prefix,name in [('completion-pro','completion-proof.txt'),('日本','日本語-😀-proof.txt'),('space','space name-proof.txt')]:
    s.send('print -r -- '+prefix+'\t\n');s.expect(name.encode()+b'\r\n');s.expect(b'ZPROOF> ')
   assert b'failed to load module' not in s.output
  run('default-filename-space-and-unicode-completion-emacs',files)
  run('default-filename-space-and-unicode-completion-vi',files,'vi')
  def command(s):
   bin=s.root/'bin';bin.mkdir();exe=bin/'fxcompletion-command';exe.write_text('#!/bin/sh\nprintf "COMMAND_COMPLETE:%s\\n" "$1"\n');exe.chmod(0o755)
   s.line('path=('+shlex.quote(str(bin))+' $path)')
   s.send('fxcompletion-c\t literal\n');s.expect(b'COMMAND_COMPLETE:literal\r\n');s.expect(b'ZPROOF> ')
   s.send('pri\t -r -- BUILTIN_COMPLETE\n');s.expect(b'BUILTIN_COMPLETE\r\n');s.expect(b'ZPROOF> ')
  run('path-command-and-builtin-completion',command)
  def history(s):
   s.send("print -r -- HISTORY:$((++FX_HISTORY))\n");s.expect(b'HISTORY:1\r\n');s.expect(b'ZPROOF> ')
   s.send('\x1b[A\n');s.expect(b'HISTORY:2\r\n');s.expect(b'ZPROOF> ')
   s.send("print -r -- HISTSIZE:$HISTSIZE\n");s.expect(b'HISTSIZE:30\r\n')
  run('default-history-emacs',history)
  run('default-history-vi',history,'vi')
  def navigation(s):
   (s.initial/'completion-proof.txt').write_text('x');r=s.prepare_cd(1)
   s.send('print -r -- completion-pro\t');time.sleep(.03);s.submit_cd(r);pending(s)
   s.send('; print -r -- OLD:$PWD\n');s.expect(('OLD:'+str(s.initial)).encode()+b'\r\n');final(s)
  run('completed-buffer-navigation-pending-until-user-enter',navigation)
  def callback(s):
   # Existing FOSS compctl callback; read -k uses the real controlling tty.
   s.line("fxcb(){ print -r -- CALLBACK_READY; read -k 1 answer; print -r -- CALLBACK:$answer:$PWD; reply=(callback-result); }; compctl -K fxcb print")
   r=s.prepare_cd(1);s.send('print \t');s.expect(b'CALLBACK_READY\r\n');s.submit_cd(r);pending(s)
   s.send('Q');s.expect(('CALLBACK:Q:'+str(s.initial)).encode()+b'\r\n');pending(s)
   s.send('; print -r -- CB_OLD:$PWD\n');s.expect(('CB_OLD:'+str(s.initial)).encode()+b'\r\n');final(s)
  run('compctl-callback-read-keeps-input-live-and-navigation-pending',callback)
  def newcallback(s):
   s.line("fxcb(){ print -r -- NEW_CALLBACK_READY; read -k 1 answer; print -r -- NEW_CALLBACK:$answer:$PWD; compadd completion; }; zle -C fxcomplete complete-word fxcb; bindkey '^X' fxcomplete")
   r=s.prepare_cd(1);s.send('\x18');s.expect(b'NEW_CALLBACK_READY\r\n');s.submit_cd(r);pending(s)
   s.send('R');s.expect(('NEW_CALLBACK:R:'+str(s.initial)).encode()+b'\r\n')
   # Callback's edit cannot self-authorize an effect while it is executing.
   # After it returns, clear any generated text with genuine user bytes.
   s.send('\x15\n');final(s)
  run('complete-callback-empty-buffer-native-gate',newcallback)
  def callbackchild(s):
   script=s.root/'child.py'
   script.write_text("import os\nlinks=[]\nfor fd in os.listdir('/proc/self/fd'):\n try:links.append(os.readlink('/proc/self/fd/'+fd))\n except OSError:pass\nassert 'socket:["+str(s.inode)+"]' not in links, links\nprint('CALLBACK_CHILD_FD_CLEAN',flush=True)\n")
   s.line("fxcb(){ python3 "+shlex.quote(str(script))+"; reply=(child-result); }; compctl -K fxcb print")
   s.send('print \t');s.expect(b'CALLBACK_CHILD_FD_CLEAN\r\n');s.send('\n');s.expect(b'child-result\r\n')
  run('completion-callback-exec-child-does-not-inherit-request-channel',callbackchild)
 print(f'PASS {count} completion/history production-startup HOST cases; Android unrun')
if __name__=='__main__':main()
