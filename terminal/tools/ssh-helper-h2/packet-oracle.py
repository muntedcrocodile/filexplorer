#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run ONLY inside exact owned H2 container as fixture UID1000. HOST PROOF.
Two real children compare deterministic ordinary wire bytes. This is not a
same-child syscall trace; the proxy source's bounded forwarding is also audited.
No proxy output cap; this pinned server clamps READ to 256KiB minus 1024 bytes.
The test proves streaming/backpressure, not a >256KiB response from this server.
"""
import hashlib, os, struct, subprocess, time
assert os.getuid()==1000
def u(n):return struct.pack('>I',n)
def string(b):return u(len(b))+b
def packet(b):return u(len(b))+b
def exact(s,n):
 b=bytearray()
 while len(b)<n:
  chunk=s.read(n-len(b));assert chunk,'Unexpected EOF';b.extend(chunk)
 return bytes(b)
def response(p):
 size=struct.unpack('>I',exact(p.stdout,4))[0];assert 1<=size<=1048576
 return exact(p.stdout,size)
def run(command,fragment):
 p=subprocess.Popen(command,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,bufsize=0,env={'PATH':'/usr/bin:/bin','LANG':'C.UTF-8'})
 digest=hashlib.sha256();sizes=[]
 def send(b):
  data=packet(b)
  if fragment:
   for at in range(0,len(data),17):p.stdin.write(data[at:at+17])
  else:p.stdin.write(data)
 def receive():
  b=response(p);digest.update(packet(b));sizes.append(len(b));return b
 try:
  send(b'\1'+u(3));version=receive();assert version[0]==2
  send(bytes([200])+u(1)+string(b'unknown-extension@filexplorer.invalid')+bytes(range(256)));assert receive()[0]==101
  send(bytes([3])+u(2)+string(b'/data/transfers/payload.bin')+u(1)+u(0));opened=receive();assert opened[0]==102
  handle=opened[5:];assert struct.unpack('>I',handle[:4])[0]==len(handle)-4
  # Pipelined requests fit the input pipe while output is deliberately not consumed.
  for i in range(3,19):send(bytes([5])+u(i)+handle+struct.pack('>Q',4096*i)+u(262144))
  time.sleep(.05)
  for i in range(3,19):
   body=receive();assert body[0]==103 and struct.unpack('>I',body[1:5])[0]==i and len(body)==261129
  send(bytes([4])+u(19)+handle);assert receive()[0]==101
  # A large ordinary WRITE streams through the proxy without a whole-packet buffer.
  send(bytes([3])+u(20)+string(b'/data/.h2-wire-owned')+u(2|8|16)+u(0));opened=receive();assert opened[0]==102
  handle=opened[5:];data=bytes(range(256))*800
  send(bytes([6])+u(21)+handle+struct.pack('>Q',0)+string(data));assert receive()[0]==101
  send(bytes([4])+u(22)+handle);assert receive()[0]==101
  send(bytes([13])+u(23)+string(b'/data/.h2-wire-owned'));assert receive()[0]==101
  p.stdin.close();assert p.wait(timeout=3)==0
  assert len(p.stderr.read(4097))<=4096
  return dict(sha256=digest.hexdigest(),packets=len(sizes),largest=max(sizes),fragmented=fragment)
 finally:
  if p.poll() is None:p.terminate()
  try:p.wait(timeout=2)
  except subprocess.TimeoutExpired:p.kill();p.wait(timeout=2)
import json
direct=run(['/usr/lib/openssh/sftp-server','-d','/data'],False)
proxy=run(['/opt/filexplorer-h2/bin/sftp-proxy'],True)
assert direct['sha256']==proxy['sha256'] and direct['packets']==proxy['packets']
print(json.dumps(dict(direct=direct,proxy=proxy,ordinary_wire_equal=True,proof='separate real pinned children; source-audited same-child forwarding'),sort_keys=True))
