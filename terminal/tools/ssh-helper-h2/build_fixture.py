#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""HOST ONLY; exact local H1 OCI content + unchanged signed-snapshot closure."""
import gzip, hashlib, json, re, shutil, subprocess, sys, tarfile
from pathlib import Path
sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
H1='sha256:aff533720f66dbdd821d8c1aff702783ddf5b3ec9fc9cdc0aeb396e8b53310bd'
MANIFEST='sha256:3404a5453b428e6c0ec98dc3a4fefa2fc7404c6c1f5ebd9f87a891c6a3e7d7fe'
CONFIG='sha256:98b24ee40ddf772dab201133cdbdacbe7dc8770d8c5ee435b9ff3566770fc8e2'
SERVER='ea91e7a3ecdddc55aa3e4ad3b5b3a9710620a77a11e73d1d20f57a7c3931edd0'
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def run(args,**kw):return subprocess.run([str(a) for a in args],check=True,**kw)
def out(args):return subprocess.check_output(args,text=True)
def dump(p,value):Path(p).write_text(json.dumps(value,sort_keys=True,indent=2)+'\n')
def local_oci(root):
 root.mkdir(parents=True,exist_ok=True);saved=root/'h1.tar';layout=root/'oci';layout.mkdir(exist_ok=True)
 before=json.loads(out(['docker','image','inspect',H1]))[0];assert before['Id']==H1
 if not saved.exists():run(['docker','image','save','-o',saved,H1])
 with tarfile.open(saved) as archive:
  def blob(d):
   assert re.fullmatch('sha256:[0-9a-f]{64}',d['digest']);b=archive.extractfile('blobs/sha256/'+d['digest'][7:]).read()
   assert len(b)==d['size'] and hashlib.sha256(b).hexdigest()==d['digest'][7:];return b
  top=json.loads(archive.extractfile('index.json').read());idx=next(d for d in top['manifests'] if d['digest']==H1)
  actual=json.loads(blob(idx));d=next(d for d in actual['manifests'] if d.get('platform')==dict(architecture='amd64',os='linux'))
  assert d['digest']==MANIFEST;m=json.loads(blob(d));assert m['config']['digest']==CONFIG;c=json.loads(blob(m['config']))
  layers=[]
  for i,l in enumerate(m['layers']):
   b=blob(l);diff='sha256:'+hashlib.sha256(gzip.decompress(b)).hexdigest();assert diff==c['rootfs']['diff_ids'][i]
   layers.append(dict(digest=l['digest'],size=l['size'],diff_id=diff))
  assert before['RootFS']['Layers']==c['rootfs']['diff_ids']
  for member in archive.getmembers():
   if member.isfile() and re.fullmatch('blobs/sha256/[0-9a-f]{64}',member.name):
    b=archive.extractfile(member).read();assert hashlib.sha256(b).hexdigest()==member.name.split('/')[-1]
    p=layout/member.name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes(b)
  (layout/'oci-layout').write_text('{"imageLayoutVersion":"1.0.0"}')
  dump(layout/'index.json',dict(schemaVersion=2,mediaType='application/vnd.oci.image.index.v1+json',manifests=[d]))
 evidence=dict(index=H1,manifest=MANIFEST,config=CONFIG,layers=layers,archive_sha256=sha(saved),no_pull=True)
 dump(root/'verified.json',evidence);return str(layout)+'@'+MANIFEST,evidence
def compile_inside():
 p=Path('/inputs');r=Path('/runtime');old=json.loads((p/'h1-closure.json').read_text());new=json.loads((r/'provenance/toolchain-closure.json').read_text())
 assert old['packages']==new['packages'] and old['sources']==new['sources'],'Compiler closure drift'
 assert sha('/usr/lib/openssh/sftp-server')==SERVER
 assert sha('/opt/filexplorer-h1/bin/helper')=='e35a06e4d499a32746d16c9abdcf8b39110cd40994fba58b835e992051779375'
 assert sha('/opt/filexplorer-h1/bin/zsh')=='71e2df03ca0a45eac216cab41b2582e12fa762b307af21100bd93c2aae66a5ca'
 (r/'bin').mkdir();sources=r/'selected-source';sources.mkdir()
 for name in ['sftp-proxy','helper-envelope']:
  run(['gcc-12','-std=c11','-O2','-Wall','-Wextra','-Werror','-fPIE','-pie','-Wl,-z,relro,-z,now',p/(name+'.c'),p/'namespace.c','-o',r/'bin'/name])
  dynamic=out(['readelf','-d',r/'bin'/name]);versions=out(['readelf','--version-info',r/'bin'/name])
  assert re.findall(r'Shared library: \[([^]]+)\]',dynamic)==['libc.so.6']
  assert all((int(a),int(b))<=(2,36) for a,b in re.findall(r'GLIBC_(\d+)\.(\d+)',versions))
  (r/'provenance'/(name+'.dynamic.txt')).write_text(dynamic);(r/'provenance'/(name+'.versions.txt')).write_text(versions)
 (r/'tests').mkdir()
 run(['gcc-12','-std=c11','-O2','-Wall','-Wextra','-Werror',p/'sampler-fault-test.c','-o',r/'tests/sampler-fault-test'])
 for f in p.iterdir():
  if f.is_file():shutil.copyfile(f,sources/f.name)
 for name in ['sshd.conf','sftp-only-proxy.conf','run-fixture.sh']:shutil.copyfile(p/name,r/name)
 # New authored opaque fixture policy, not a username hash or mapping authority.
 policy=b'FXP2'+bytes.fromhex('f117e011ee5e4337b0460542c613a6c1')+(1).to_bytes(8,'big')+(1000).to_bytes(4,'big')+(1).to_bytes(4,'big')+(1).to_bytes(4,'big')
 assert len(policy)==40;(r/'policy.bin').write_bytes(policy)
 shutil.copyfile(p/'openssh.copyright',r/'notices/openssh.copyright');shutil.copyfile(p/'Apache-2.0.txt',r/'notices/Apache-2.0.txt')
 dump(r/'provenance/runtime.json',dict(host_proof_only=True,method='PINNED_EXEC_FORK_INHERITANCE',h1_index=H1,h1_manifest=MANIFEST,h1_config=CONFIG,unchanged_sftp_server_sha256=SERVER,compiler_packages=len(new['packages']),compiler_sources=len(new['sources']),policy_sha256=sha(r/'policy.bin'),binaries={f.name:sha(f) for f in (r/'bin').iterdir()},sources={f.name:sha(f) for f in sources.iterdir()}))
def host():
 repo=HERE.parents[2];root=repo/'terminal/build/ssh-helper-h2';root.mkdir(parents=True,exist_ok=True)
 base,evidence=local_oci(root/'base-export');ctx=root/'context';ctx.mkdir(exist_ok=True);inputs=ctx/'inputs';inputs.mkdir(exist_ok=True)
 for f in HERE.iterdir():
  if f.is_file() and f.name!='fixture.Dockerfile':shutil.copyfile(f,inputs/f.name)
 shutil.copyfile(HERE/'fixture.Dockerfile',ctx/'Dockerfile')
 shutil.copyfile(repo/'terminal/tools/ssh-helper-h1/build_fixture.py',inputs/'h1_audit.py')
 shutil.copyfile(repo/'terminal/tools/ssh-helper-h1/evidence/toolchain-closure.json',inputs/'h1-closure.json')
 audit=json.loads((repo/'terminal/ssh/h2-source-audit.json').read_text())
 ref=Path('/work/reference/openssh--debian-9.2p1-2+deb12u5')
 for f in audit['source_origin']['files']:
  source=ref/f['name'];assert sha(source)==f['sha256'];shutil.copyfile(source,inputs/f['name'])
 copyright=ref/'pinned-image/openssh.copyright';assert sha(copyright)=='b6be93136b065505bf4fa315914a8c31c2a07865e7b5152dc1cbca324d86c860';shutil.copyfile(copyright,inputs/'openssh.copyright')
 shutil.copyfile(repo/'shell-candidate/tools/Apache-2.0.txt',inputs/'Apache-2.0.txt')
 recipe=hashlib.sha256(''.join(sha(f) for f in sorted(ctx.rglob('*')) if f.is_file()).encode()).hexdigest();image='local/filexplorer-h2:'+recipe[:16]
 run(['timeout','600','docker','build','--build-context','fxh1=oci-layout://'+base,'--pull=false','-t',image,ctx])
 after=json.loads(out(['docker','image','inspect',H1]))[0];assert after['Id']==H1 and after['RootFS']['Layers']==[l['diff_id'] for l in evidence['layers']]
 dest=root/('runtime-'+recipe[:16]);dest.mkdir(exist_ok=True);container=out(['docker','create',image]).strip()
 try:run(['docker','cp',container+':/opt/filexplorer-h2/.',dest])
 finally:run(['docker','rm',container],stdout=subprocess.DEVNULL)
 dump(root/'image.json',dict(image=image,id=out(['docker','image','inspect',image,'--format','{{.Id}}']).strip(),recipe=recipe,base=evidence,runtime_dir=str(dest)))
 print('FILEXPLORER_H2_IMAGE='+image)
if __name__=='__main__':
 if sys.argv[1:]==['--compile']:compile_inside()
 else:host()
