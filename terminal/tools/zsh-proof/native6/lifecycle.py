# SPDX-License-Identifier: Apache-2.0
"""Linux TEST PTY ownership executor; never equates EOF with process death."""
import os,signal
from pathlib import Path

class Held(RuntimeError):pass

class Context:
 def __init__(self,shell,input_owner=None):
  self.input_owner=input_owner
  self.shell=shell;self.refs={'tab','route'};self.parent_pidfd=os.pidfd_open(shell.pid)
  self.reaped=False;self.exit_status=None;self.closed=False;self.user_terminated=False
 def unresolved(self):
  s=self.shell
  if self.input_owner and (self.input_owner.queue or any(r['status']=='WRITE_OUTCOME_UNKNOWN' for r in self.input_owner.records)):return True
  for ident,outcome in s.ownership.items():
   if outcome in ('SENT','QUEUED','UNKNOWN_CONNECTION_LOST'):return True
   if outcome in ('COMMITTED','CANCELLED','REJECTED') and not any(e['kind']=='RETAIN_CONSUMED' and e['id']==ident for e in s.events):return True
  return False
 def release(self):
  if self.unresolved():raise Held('pending/unknown/unconsumed operation retains references')
  # Natural parent exit may release display refs explicitly, never implicitly.
  self.poll_parent()
  if not self.reaped and self.shell.role!='RETAINED':raise Held('live attached/active owner must detach/retain first')
  self.refs.clear()
 def poll_parent(self):
  if not self.reaped:
   pid,status=os.waitpid(self.shell.pid,os.WNOHANG)
   if pid:self.reaped=True;self.exit_status=status
  return self.reaped
 def live_members(self):
  result=[]
  for p in Path('/proc').iterdir():
   if not p.name.isdecimal():continue
   try:
    fields=(p/'stat').read_text().rsplit(')',1)[1].split()
    if int(fields[3])==self.shell.pid and fields[0]!='Z':result.append(int(p.name))
   except (FileNotFoundError,ProcessLookupError,PermissionError):pass
  return result
 def close_exited(self):
  if self.closed:raise Held('already closed')
  if self.refs or self.unresolved():raise Held('still referenced or uncertain')
  if not self.poll_parent():raise Held('control EOF/detach is not parent death')
  if self.live_members():raise Held('live session work survives parent exit')
  os.close(self.shell.fd);self.shell.sock.close();os.close(self.shell.audit);os.close(self.parent_pidfd)
  self.closed=True
  return 'CLOSED_REAPED_NO_LIVE_SESSION_MEMBERS'
 def terminate(self,user_confirmed=False):
  if not user_confirmed:raise Held('deliberate user confirmation required for termination')
  if self.refs or self.unresolved():raise Held('release references and settle operations first')
  # Pin observed members before signalling, avoiding PID reuse between scan/kill.
  pinned=[]
  try:
   for pid in self.live_members():
    try:
     fd=os.pidfd_open(pid)
     if os.getsid(pid)!=self.shell.pid:os.close(fd);continue
     pinned.append(fd)
    except ProcessLookupError:pass
   for fd in pinned:signal.pidfd_send_signal(fd,signal.SIGKILL)
  finally:
   for fd in pinned:os.close(fd)
  self.user_terminated=True
  return 'USER_TERMINATION_REQUESTED_NOT_DETACH_SUCCESS'
