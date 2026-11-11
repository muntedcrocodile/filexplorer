#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exact reviewed-name exception, selected source/notices and ARM64 ELF; NO target exec."""
import hashlib,io,json,os,struct,subprocess,sys,tarfile
from pathlib import Path
sys.dont_write_bytecode=True
R=Path(__file__).resolve().parents[3];OUT=R/'shell-runtime/build/generated-interop-shell'
def sha(data):return hashlib.sha256(data).hexdigest()
def validate_data(inv,binary,read):
 lock=json.loads((R/'shell-runtime/terminfo/selection.json').read_text())
 assert lock['source_sha256']=='f8fcf41e57f88fd09e115aafdb97d704b60019e64a6c84e0e1b87a2f279da911'
 assert lock['compiled_sha256']=='8958dfd2e04f5f819ff72977469f5149a642e4b40c9037267bc6d92525ae1084'
 assert lock['expected_fallback_count']==1 and lock['term']=='xterm-256color'
 assert inv['terminfo_entries']==[lock['term']] and inv['excluded_original_entries']==65 and not inv['use_database']
 assert inv['terminfo_sha256']==lock['source_sha256'] and inv['terminfo_compiled_sha256']==lock['compiled_sha256'] and inv['terminfo_manifest_sha256']==lock['manifest_sha256']
 assert sha(read('notices/authored.terminfo'))==lock['source_sha256']
 assert sha(read('terminfo/x/xterm-256color'))==lock['compiled_sha256']
 assert sha(read('terminfo/manifest.txt'))==lock['manifest_sha256'] and json.loads(read('terminfo/selection.json'))==lock
 dossier=json.loads(read('terminfo-exclusion.json'));assert dossier['selection']=='ALL65_ORIGINAL_DATA_EXCLUDED_NOT_CLEARED'
 assert dossier['same_name_exception']==dict(name=lock['term'],source_sha256=lock['source_sha256'],compiled_sha256=lock['compiled_sha256'],fallback_count=1)
 original=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())['entry_closure']
 assert all(not any(n.encode()+suffix in binary for suffix in (b'\0',b'|')) for n in original if n!=lock['term'])
 assert b'xterm-256color|FileXplorer supported VT subset with 256 indexed colors' in binary
 assert b'filexplorer-candidate|' not in binary
 return lock

def main():
 a=OUT/'assets/filexplorer-shell';inv=json.loads((a/'inventory.json').read_text());binary=(OUT/'jniLibs/arm64-v8a/libfilexplorer_zsh.so').read_bytes()
 selection=validate_data(inv,binary,lambda name:(a/name).read_bytes())
 assert set(inv['modules'])=={'zsh/main','zsh/zle','zsh/zleparameter','zsh/parameter','zsh/system','zsh/complete','zsh/compctl'} and not inv['upstream_functions']
 assert inv['binary_sha256']==sha(binary) and len(inv['compiled_zsh_inputs'])==56
 hosts=list((R/'shell-runtime/build/interop-host').glob('*/inventory.json'));hosts=[p for p in hosts if json.loads(p.read_text())['selection']==selection];assert len(hosts)==1,hosts
 host=json.loads(hosts[0].read_text());assert inv['compiled_zsh_inputs']==host['inputs']
 manifest=json.loads((a/'selected-source-manifest.json').read_text());archive=(a/'selected-source.tar').read_bytes();assert sha(archive)==inv['source_archive_sha256']
 with tarfile.open(fileobj=io.BytesIO(archive)) as tf:
  for name,digest in manifest.items():assert sha(tf.extractfile(name).read())==digest,name
  assert not any('/Functions/' in p or p.startswith('Functions/') for p in manifest)
  for name,digest in inv['compiled_zsh_inputs'].items():assert manifest['zsh/'+name]==digest
  for tree in ['terminal/src/main','core/src/main']:
   for p in (R/tree).rglob('*'):
    if p.is_file() and p.suffix in ('.c','.h','.kt','.java','.xml'):assert manifest['production/'+str(p.relative_to(R))]==sha(p.read_bytes())
  assert tf.extractfile('ncurses/misc/terminfo.src').read()==(a/'notices/authored.terminfo').read_bytes()
  fallback=tf.extractfile('ncurses-generated/ncurses/fallback.c').read().decode()
  assert '/* fallback entries for: xterm-256color */' in fallback and 'static const TERMTYPE2 fallbacks[1]' in fallback
  assert tf.extractfile('recipe/authored-capability-matrix.json').read()==(a/'notices/authored-capability-matrix.json').read_bytes()
 notices=(a/'notices/SELECTED-SOURCE-NOTICES.txt').read_text()
 for name in inv['compiled_zsh_inputs']:assert '===== zsh/'+name+' =====' in notices
 assert b'#define NCURSES_USE_DATABASE 0' in (OUT/'work/ncurses-build/include/term.h').read_bytes()
 # Inspect generated source AND compiled fallback object/archive, not only final ELF.
 original=json.loads((R/'docs/research/zsh-native-terminfo-inputs.json').read_text())['entry_closure']
 archives=[OUT/'work/prefix/lib/libtinfow.a',OUT/'work/ncurses-build/objects/fallback.o']
 object_evidence={}
 for artifact in archives:
  contents=artifact.read_bytes()
  assert all(not any(n.encode()+suffix in contents for suffix in (b'\0',b'|')) for n in original if n!='xterm-256color'),str(artifact)
  assert b'xterm-256color|FileXplorer supported VT subset with 256 indexed colors' in contents
  object_evidence[str(artifact.relative_to(OUT))]=sha(contents)
 assert sorted(str(p.relative_to(a/'terminfo')) for p in (a/'terminfo').rglob('*') if p.is_file())==['manifest.txt','selection.json','x/xterm-256color']
 assert binary[:6]==b'\x7fELF\x02\x01' and struct.unpack_from('<H',binary,18)[0]==183
 off=struct.unpack_from('<Q',binary,32)[0];size,count=struct.unpack_from('<HH',binary,54);loads=[]
 for i in range(count):
  p=struct.unpack_from('<IIQQQQQQ',binary,off+i*size)
  if p[0]==1:assert p[7]>=16384 and p[2]%16384==p[3]%16384;loads.append(dict(offset=p[2],vaddr=p[3],alignment=p[7]))
 assert len(loads)==4
 llvm=Path(os.environ['ANDROID_HOME'])/'ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf'
 elf=subprocess.check_output([str(llvm),'-h','-l','-d',str(OUT/'jniLibs/arm64-v8a/libfilexplorer_zsh.so')],text=True)
 assert 'Requesting program interpreter: /system/bin/linker64' in elf
 assert set(__import__('re').findall(r'Shared library: \[(.*?)\]',elf))=={'libc.so','libm.so','libdl.so'}
 result=dict(inventory=inv,source_files=len(manifest),source_manifest_sha256=sha((a/'selected-source-manifest.json').read_bytes()),notice_bundle_sha256=sha((a/'notices/SELECTED-SOURCE-NOTICES.txt').read_bytes()),android_loads=loads,reviewed_data_objects=object_evidence,android_execution=False,apk='Parent owns final app/package validation; worker did NOT rebuild APK')
 evidence=R/'terminal/terminfo-evidence';(evidence/'arm64-selection.json').write_text(json.dumps(result,indent=2)+'\n');(evidence/'arm64-elf.txt').write_text('\n'.join(line.rstrip() for line in elf.splitlines())+'\n')
 print('PASS56 identical compiled zsh C host/ARM64,7modules,full selected source/notices,reviewed original-only data/fallback1,16KiBELF; Android unrun; APK parent-owned')
if __name__=='__main__':main()
