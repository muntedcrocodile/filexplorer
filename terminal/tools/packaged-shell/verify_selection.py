#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate generated source/notice/ARM64 selection without target execution or APK rebuild."""
import hashlib,io,json,os,struct,subprocess,tarfile
from pathlib import Path
R=Path(__file__).resolve().parents[3];OUT=R/'shell-runtime/build/generated-shell'
def sha(data):return hashlib.sha256(data).hexdigest()
def main():
 a=OUT/'assets/filexplorer-shell';inv=json.loads((a/'inventory.json').read_text());binary=(OUT/'jniLibs/arm64-v8a/libfilexplorer_zsh.so').read_bytes()
 expected={'zsh/main','zsh/zle','zsh/zleparameter','zsh/parameter','zsh/system','zsh/complete','zsh/compctl'}
 assert set(inv['modules'])==expected and not inv['upstream_functions']
 assert inv['binary_sha256']==sha(binary) and len(inv['compiled_zsh_inputs'])==56
 assert inv['terminfo_entries']==['filexplorer-candidate'] and inv['excluded_original_entries']==65 and not inv['use_database']
 host=json.loads((R/'docs/research/zsh-completion-evidence/host-inputs.json').read_text())
 assert inv['compiled_zsh_inputs']==host['inputs'],'compiled source selection/hash differs between host and ARM64'
 manifest=json.loads((a/'selected-source-manifest.json').read_text());archive=(a/'selected-source.tar').read_bytes();assert sha(archive)==inv['source_archive_sha256']
 with tarfile.open(fileobj=io.BytesIO(archive)) as tf:
  for name,digest in manifest.items():assert sha(tf.extractfile(name).read())==digest,name
  assert not any('/Functions/' in p or p.startswith('Functions/') for p in manifest)
  for name,digest in inv['compiled_zsh_inputs'].items():assert manifest['zsh/'+name]==digest
  for tree in ['terminal/src/main','core/src/main']:
   for p in (R/tree).rglob('*'):
    if p.is_file() and p.suffix in ('.c','.h','.kt','.java','.xml'):assert manifest['production/'+str(p.relative_to(R))]==sha(p.read_bytes())
  assert tf.extractfile('ncurses/misc/terminfo.src').read()==(a/'notices/candidate.terminfo').read_bytes()
 notices=(a/'notices/SELECTED-SOURCE-NOTICES.txt').read_text()
 audit=json.loads((R/'docs/research/zsh-completion-evidence/source-audit.json').read_text())
 for item in audit['inputs']:
  assert manifest['zsh/'+item['path']]==item['sha256']
  if item['path'].endswith(('.c','.h')):assert '===== zsh/'+item['path']+' =====' in notices
 roots=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())['entry_closure']
 assert all(not any(n.encode()+suffix in binary for suffix in (b'\0',b'|')) for n in roots)
 assert binary[:6]==b'\x7fELF\x02\x01' and struct.unpack_from('<H',binary,18)[0]==183
 off=struct.unpack_from('<Q',binary,32)[0];size,count=struct.unpack_from('<HH',binary,54);loads=[]
 for i in range(count):
  p=struct.unpack_from('<IIQQQQQQ',binary,off+i*size)
  if p[0]==1:assert p[7]>=16384 and p[2]%16384==p[3]%16384;loads.append({'offset':p[2],'vaddr':p[3],'alignment':p[7]})
 assert len(loads)==4
 llvm=Path(os.environ['ANDROID_HOME'])/'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf'
 elf=subprocess.check_output([str(llvm),'-h','-l','-d',str(OUT/'jniLibs/arm64-v8a/libfilexplorer_zsh.so')],text=True)
 result=dict(inventory=inv,source_files=len(manifest),source_manifest_sha256=sha((a/'selected-source-manifest.json').read_bytes()),notice_bundle_sha256=sha((a/'notices/SELECTED-SOURCE-NOTICES.txt').read_bytes()),android_loads=loads,android_execution=False,apk='NOT rebuilt in worker; parent owns final package/integration validation')
 evidence=R/'docs/research/zsh-completion-evidence';(evidence/'arm64-selection.json').write_text(json.dumps(result,indent=2)+'\n');(evidence/'arm64-elf.txt').write_text(elf)
 print('PASS56 same compiled C hashes host/ARM64,7modules,full source/notices,authored-only data,16KiB ELF; Android unrun; APK refresh parent-owned')
if __name__=='__main__':main()
